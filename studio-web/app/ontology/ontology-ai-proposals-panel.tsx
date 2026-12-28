// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, useCallback, useEffect, useState } from "react";
import { compactIri, humanizeEnum, platformApi, withProjectContext } from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";

type ProposalItem = {
  id: string;
  sequence?: number;
  sortOrder?: number;
  decision?: string;
  status?: string;
  operation: Record<string, unknown>;
  decisionReason?: string | null;
};

type AiProposal = {
  id: string;
  title: string;
  instruction: string;
  model: string;
  status: string;
  baseRevision: string;
  evidence: string[];
  items: ProposalItem[];
};

type ModelConnectionSummary = {
  id: string;
  name: string;
  providerKind: string;
  modelName: string;
  status: string;
};

function describeProposalOperation(op: Record<string, unknown>, baseIri: string): string {
  const kind = String(op.op || "operation");
  if (kind === "createEntity") {
    return `createEntity (${String(op.entityType || "Entity")}) ${compactIri(String(op.iri || ""), baseIri)}`;
  }
  if (kind === "setAnnotation") {
    const target = compactIri(String(op.iri || ""), baseIri);
    const pred = compactIri(String(op.predicate || ""), baseIri);
    const val = String(op.value ?? "");
    const lang = op.language ? `@${String(op.language)}` : "";
    return `setAnnotation ${target} ${pred} "${val}"${lang}`;
  }
  if (kind === "addAxiom" && op.axiom && typeof op.axiom === "object") {
    const ax = op.axiom as Record<string, unknown>;
    const axType = String(ax.type || "Axiom");
    const parts = [ax.subClass, ax.superClass, ax.subject, ax.property, ax.object, ax.value, ax.domain, ax.range]
      .filter((v) => v != null && String(v).trim() !== "")
      .map((v) => compactIri(String(v), baseIri));
    return `addAxiom (${axType}) ${parts.join(" → ")}`;
  }
  if (kind === "addShape" && op.shape && typeof op.shape === "object") {
    const sh = op.shape as Record<string, unknown>;
    return `addShape ${compactIri(String(sh.id || ""), baseIri)} on ${compactIri(String(sh.targetClass || ""), baseIri)}`;
  }
  return `${kind} ${compactIri(String(op.iri || op.targetId || ""), baseIri)}`;
}

export function OntologyAiProposalsPanel({
  projectId,
  baseIri,
  defaultLanguage = "en",
  currentRevision,
  canModel = true,
  onApplied,
}: {
  projectId: string;
  baseIri: string;
  defaultLanguage?: string;
  currentRevision: string;
  canModel?: boolean;
  onApplied: () => Promise<void>;
}) {
  const effectiveLanguage = defaultLanguage.trim() || "en";
  const [proposals, setProposals] = useState<AiProposal[]>([]);
  const [connections, setConnections] = useState<ModelConnectionSummary[]>([]);
  const [selectedConnectionId, setSelectedConnectionId] = useState("");
  const [title, setTitle] = useState("");
  const [instruction, setInstruction] = useState("");
  const [model, setModel] = useState("local-deterministic");
  const [evidence, setEvidence] = useState("");
  const [entityType, setEntityType] = useState("Class");
  const [localName, setLocalName] = useState("");
  const [label, setLabel] = useState("");
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const contextVersion = useWorkspaceContextVersion();

  const load = useCallback(async () => {
    try {
      const [list, conns] = await Promise.all([
        platformApi<AiProposal[]>(`/projects/${encodeURIComponent(projectId)}/ai-change-proposals`),
        platformApi<ModelConnectionSummary[]>(`/projects/${encodeURIComponent(projectId)}/model-connections`).catch(() => []),
      ]);
      setProposals(list);
      const activeConns = conns.filter((c) => c.status !== "ARCHIVED");
      setConnections(activeConns);
      const preferredRemote = activeConns.find((c) => c.providerKind !== "LOCAL_DETERMINISTIC");
      if (preferredRemote) {
        setSelectedConnectionId((prev) => prev || preferredRemote.id);
        setModel((prev) => (prev === "local-deterministic" ? preferredRemote.modelName : prev));
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load AI proposals.");
    }
  }, [projectId]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      void load();
    });
    return () => {
      active = false;
    };
  }, [load, contextVersion]);

  const activeConnection = connections.find((c) => c.id === selectedConnectionId) ?? null;
  const usesRemoteLlm = Boolean(activeConnection && activeConnection.providerKind !== "LOCAL_DETERMINISTIC");

  async function submitProposal(event: FormEvent) {
    event.preventDefault();
    if (!title.trim() || !instruction.trim() || !evidence.trim() || (!usesRemoteLlm && !localName.trim())) {
      setError(
        usesRemoteLlm
          ? "Title, Instruction, and Evidence citation are required."
          : "Title, Instruction, Evidence citation, and Proposed Entity name are required for the Local Deterministic Rule Engine.",
      );
      return;
    }
    setBusy("create");
    setError("");
    setNotice("");
    try {
      const operations: Array<Record<string, unknown>> = [];
      if (localName.trim()) {
        const ns = baseIri.endsWith("#") || baseIri.endsWith("/") ? baseIri : `${baseIri}#`;
        const iri = /^https?:\/\/|^urn:/i.test(localName.trim()) ? localName.trim() : `${ns}${localName.trim()}`;
        operations.push({ op: "createEntity", entityType, iri });
        if (label.trim()) {
          operations.push({
            op: "setAnnotation",
            iri,
            predicate: "http://www.w3.org/2000/01/rdf-schema#label",
            value: label.trim(),
            language: effectiveLanguage,
          });
        }
      }
      await platformApi(`/projects/${encodeURIComponent(projectId)}/ai-change-proposals`, {
        method: "POST",
        body: JSON.stringify({
          baseRevision: currentRevision,
          title: title.trim(),
          instruction: instruction.trim(),
          model: activeConnection?.modelName || model.trim() || "local-deterministic",
          connectionId: activeConnection?.id || null,
          evidence: [evidence.trim()],
          ...(operations.length > 0 ? { operations } : {}),
        }),
      });
      setNotice("Created non-writing AI proposal. Review items below before atomic commit.");
      setTitle("");
      setInstruction("");
      setEvidence("");
      setLocalName("");
      setLabel("");
      await load();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to create AI proposal.");
    } finally {
      setBusy("");
    }
  }

  async function decideItem(itemId: string, accepted: boolean) {
    setBusy(itemId);
    setError("");
    try {
      await platformApi(`/ai-change-proposal-items/${encodeURIComponent(itemId)}/decision`, {
        method: "POST",
        body: JSON.stringify({ accepted, reason: accepted ? "Verified against evidence" : "Rejected during review" }),
      });
      await load();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Decision failed.");
    } finally {
      setBusy("");
    }
  }

  async function applyProposal(proposalId: string) {
    setBusy(proposalId);
    setError("");
    setNotice("");
    try {
      await platformApi(`/ai-change-proposals/${encodeURIComponent(proposalId)}/apply`, {
        method: "POST",
      });
      setNotice("Atomically committed accepted proposal operations as a new ontology revision.");
      await load();
      await onApplied();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Apply failed.");
    } finally {
      setBusy("");
    }
  }

  return (
    <section className="ontology-collaboration">
      <header className="collab-hero">
        <div>
          <span className="eyebrow blue">NON-WRITING AI PROPOSALS</span>
          <h2>Evidence-Bound AI Proposal Review &amp; Atomic Commit</h2>
          <p>AI models cannot mutate the OWL graph directly. Every proposed operation is bound to model identity and evidence citations, reviewed item-by-item, and committed atomically.</p>
        </div>
      </header>

      {error ? (
        <div className="collab-feedback error" role="alert">
          <span>{error}</span>
          <button type="button" aria-label="Dismiss error" onClick={() => setError("")}>×</button>
        </div>
      ) : null}
      {notice ? (
        <div className="collab-feedback success" role="status">
          <span>{notice}</span>
          <button type="button" aria-label="Dismiss notice" onClick={() => setNotice("")}>×</button>
        </div>
      ) : null}

      <div className="collab-grid">
        <section className="collab-card">
          <header>
            <div><span className="step">01</span><h3>Stage Non-Writing AI Proposal</h3></div>
            <small>Requires explicit model ID and evidence reference</small>
          </header>
          <form onSubmit={(e) => void submitProposal(e)} className="og-stack-md">
            <fieldset className="og-fieldset-clean" disabled={!canModel}>
              <legend className="og-sr-only">AI proposal authoring controls</legend>
              <div className="og-field">
                <label htmlFor="ai-prop-title">Proposal Title *</label>
                <input
                  id="ai-prop-title"
                  value={title}
                  onChange={(e) => setTitle(e.target.value)}
                  placeholder="e.g. Add SensorCalibration concept"
                  dir="auto"
                  required
                />
              </div>
              <div className="og-field">
                <label htmlFor="ai-prop-instruction">Modeling Instruction *</label>
                <input
                  id="ai-prop-instruction"
                  value={instruction}
                  onChange={(e) => setInstruction(e.target.value)}
                  placeholder="Why this ontology change is proposed"
                  dir="auto"
                  required
                />
              </div>
              <div className="og-field">
                <div className="og-row-between">
                  <label htmlFor="ai-prop-engine">Proposal Generation Engine</label>
                  <Link prefetch={false} href={withProjectContext("/model-connections", projectId)} className="og-inline-link">
                    Manage Model Connections →
                  </Link>
                </div>
                <select
                  id="ai-prop-engine"
                  value={selectedConnectionId}
                  onChange={(e) => {
                    const nextId = e.target.value;
                    setSelectedConnectionId(nextId);
                    const chosen = connections.find((c) => c.id === nextId);
                    setModel(chosen ? chosen.modelName : "local-deterministic");
                  }}
                >
                  <option value="">Local Deterministic Rule Engine (Zero API Key)</option>
                  {connections.map((conn) => (
                    <option key={conn.id} value={conn.id}>
                      {conn.name} ({humanizeEnum(conn.providerKind)} · {conn.modelName})
                    </option>
                  ))}
                </select>
              </div>
              <div className="og-grid-2">
                <div className="og-field">
                  <label htmlFor="ai-prop-model">Model Identifier *</label>
                  <input
                    id="ai-prop-model"
                    value={model}
                    onChange={(e) => setModel(e.target.value)}
                    autoCorrect="off"
                    spellCheck={false}
                    required
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="ai-prop-entity-kind">Entity Kind</label>
                  <select id="ai-prop-entity-kind" value={entityType} onChange={(e) => setEntityType(e.target.value)}>
                    <option value="Class">owl:Class</option>
                    <option value="ObjectProperty">owl:ObjectProperty</option>
                    <option value="DatatypeProperty">owl:DatatypeProperty</option>
                    <option value="NamedIndividual">owl:NamedIndividual</option>
                  </select>
                </div>
              </div>
              <div className="og-grid-2">
                <div className="og-field">
                  <label htmlFor="ai-prop-local-name">
                    {usesRemoteLlm ? "Entity Local Name or IRI (optional — LLM synthesizes if blank)" : "Entity Local Name or IRI *"}
                  </label>
                  <input
                    id="ai-prop-local-name"
                    value={localName}
                    onChange={(e) => setLocalName(e.target.value)}
                    placeholder={usesRemoteLlm ? "Optional seed entity or leave blank for LLM generation" : "e.g. CalibrationRecord"}
                    autoCorrect="off"
                    spellCheck={false}
                    required={!usesRemoteLlm}
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="ai-prop-label">rdfs:label (@{effectiveLanguage})</label>
                  <input
                    id="ai-prop-label"
                    value={label}
                    onChange={(e) => setLabel(e.target.value)}
                    placeholder="e.g. Calibration Record"
                    dir="auto"
                  />
                </div>
              </div>
              <div className="og-field">
                <label htmlFor="ai-prop-evidence">Evidence Citation (Document URI / Section Quote) *</label>
                <input
                  id="ai-prop-evidence"
                  value={evidence}
                  onChange={(e) => setEvidence(e.target.value)}
                  placeholder="e.g. ISO-13485 Section 7.6 — Control of monitoring equipment"
                  dir="auto"
                  required
                />
              </div>
              <button type="submit" className="btn primary" disabled={Boolean(busy) || !canModel}>
                {busy === "create"
                  ? usesRemoteLlm
                    ? "Generating via Model Connection..."
                    : "Staging Proposal..."
                  : usesRemoteLlm && !localName.trim()
                    ? `Generate & Stage via ${activeConnection?.name}`
                    : "Stage Proposal (Non-Writing)"}
              </button>
            </fieldset>
          </form>
        </section>

        <section className="collab-card">
          <header>
            <div><span className="step">02</span><h3>Proposal Queue ({proposals.length})</h3></div>
            <small>Accept or reject operations individually, then apply atomically</small>
          </header>
          <div className="collab-list">
            {proposals.length === 0 ? (
              <p className="empty">No AI proposals staged yet for this project.</p>
            ) : (
              proposals.map((prop) => {
                const acceptedCount = prop.items.filter(
                  (i) => (i.decision ?? i.status ?? "PENDING").toUpperCase() === "ACCEPTED",
                ).length;
                return (
                  <article key={prop.id} className="og-stack-sm">
                    <div className="og-row-between">
                      <b>{prop.title}</b>
                      <code>{prop.status}</code>
                    </div>
                    <p className="og-text-sm og-secondary-ink">
                      Model: <code>{prop.model}</code> · Evidence: {prop.evidence.join("; ")}
                    </p>
                    <div className="og-stack-xs">
                      {prop.items.map((item) => {
                        const itemState = (item.decision ?? item.status ?? "PENDING").toUpperCase();
                        const desc = describeProposalOperation(item.operation, baseIri);
                        return (
                          <div key={item.id} className="og-subpanel">
                            <div className="og-row-between">
                              <code>{desc} [{itemState}]</code>
                              {prop.status !== "APPLIED" ? (
                                <div className="og-row-xs">
                                  <button
                                    type="button"
                                    className={`btn ${itemState === "ACCEPTED" ? "primary" : "secondary"} sm`}
                                    aria-pressed={itemState === "ACCEPTED"}
                                    aria-label={`Accept ${desc}`}
                                    disabled={Boolean(busy) || !canModel}
                                    onClick={() => void decideItem(item.id, true)}
                                  >
                                    Accept
                                  </button>
                                  <button
                                    type="button"
                                    className={`btn ${itemState === "REJECTED" ? "primary" : "secondary"} sm`}
                                    aria-pressed={itemState === "REJECTED"}
                                    aria-label={`Reject ${desc}`}
                                    disabled={Boolean(busy) || !canModel}
                                    onClick={() => void decideItem(item.id, false)}
                                  >
                                    Reject
                                  </button>
                                </div>
                              ) : null}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                    {prop.status !== "APPLIED" && acceptedCount > 0 ? (() => {
                      const pendingCount = prop.items.filter((item) => (item.decision ?? item.status ?? "PENDING").toUpperCase() === "PENDING").length;
                      return (
                        <button
                          type="button"
                          className="btn primary"
                          disabled={Boolean(busy) || pendingCount > 0 || !canModel}
                          onClick={() => void applyProposal(prop.id)}
                        >
                          {busy === prop.id
                            ? "Applying..."
                            : pendingCount > 0
                              ? `Decide ${pendingCount} Remaining Pending Item(s) Before Commit`
                              : `Atomically Commit ${acceptedCount} Accepted Item(s)`}
                        </button>
                      );
                    })() : null}
                  </article>
                );
              })
            )}
          </div>
        </section>
      </div>
    </section>
  );
}
