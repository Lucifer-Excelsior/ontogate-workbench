// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, useCallback, useEffect, useRef, useState } from "react";
import {
  compactIri,
  DEFAULT_LOCAL_IDENTITY,
  humanizeEnum,
  Identity,
  localIdentity,
  platformApi,
  projectCapabilities,
  withProjectContext,
} from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, ProjectRecord, SolutionSummary } from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";

type BoundResource = {
  id: string;
  name: string;
  resourceType: string;
  connectionMode?: string;
};

type ToolDescriptor = {
  name: string;
  title?: string;
  description?: string;
  templateId?: string;
  revisionId?: string;
  revisionNumber?: number;
};

type QueryParameterDef = {
  name: string;
  type: "STRING" | "INTEGER" | "DECIMAL" | "BOOLEAN";
  required: boolean;
  defaultValue: string;
};

type MaskingRuleDef = {
  column: string;
  strategy: "REDACT" | "HASH" | "PARTIAL";
  unmaskedRoles: string[];
};

type QueryTemplateRevision = {
  id: string;
  revisionId: string;
  revisionNumber: number;
  name: string;
  status: string;
  statementTemplate?: string;
  createdBy?: string;
  submittedBy?: string | null;
  parameters?: QueryParameterDef[];
  maskingRules?: MaskingRuleDef[];
};

type QueryColumnMeta = string | { name?: string; jdbcType?: string; nullable?: boolean; masked?: boolean };

type QueryExecutionResult = {
  columns?: QueryColumnMeta[];
  rows?: Array<Record<string, unknown>>;
  rowCount?: number;
  maskedColumns?: string[];
  truncated?: boolean;
};

function formatQueryCell(val: unknown): string {
  if (val == null) return "—";
  if (typeof val === "object") return JSON.stringify(val);
  return String(val);
}

type SolutionWorkspace = {
  solution: SolutionSummary;
  resources: BoundResource[];
};

type SparqlResult = {
  variables?: string[];
  rows?: Array<Record<string, string>>;
  rowCount?: number;
};

type ProjectMember = {
  actorId: string;
  roles: string[];
};

const UNMASKABLE_ROLES = ["OWNER", "MODELER", "REVIEWER", "OPERATOR"] as const;

export function RuntimePage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [workspace, setWorkspace] = useState<SolutionWorkspace | null>(null);
  const [revisions, setRevisions] = useState<QueryTemplateRevision[]>([]);
  const [tools, setTools] = useState<ToolDescriptor[]>([]);
  const [invokeResult, setInvokeResult] = useState<QueryExecutionResult | null>(null);
  const [invokeRawJson, setInvokeRawJson] = useState("");
  const [showRawJson, setShowRawJson] = useState(false);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  // Create read-only query template form
  const [resourceId, setResourceId] = useState("");
  const [tplName, setTplName] = useState("");
  const [tplDesc, setTplDesc] = useState("");
  const [sqlTemplate, setSqlTemplate] = useState("SELECT 1 AS ok");
  const [parameters, setParameters] = useState<QueryParameterDef[]>([]);
  const [maskingRules, setMaskingRules] = useState<MaskingRuleDef[]>([]);

  // Review rationale & runtime parameter bindings
  const [reviewNote, setReviewNote] = useState("Verified read-only query contract and masking policy");
  const [runArguments, setRunArguments] = useState<Record<string, Record<string, string>>>({});
  const [copiedMcp, setCopiedMcp] = useState(false);
  const [activeIdentity, setActiveIdentity] = useState<Identity>(DEFAULT_LOCAL_IDENTITY);
  const [members, setMembers] = useState<ProjectMember[]>([]);
  const [sparql, setSparql] = useState("SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 25");
  const [sparqlResult, setSparqlResult] = useState<SparqlResult | null>(null);
  const lastProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  const loadAll = useCallback(async () => {
    setLoading(true);
    setError("");
    try {
      const ctx = await loadActiveWorkspaceContext();
      const nextProjectId = ctx.project?.id ?? null;
      const projectChanged = lastProjectIdRef.current !== null && lastProjectIdRef.current !== nextProjectId;
      lastProjectIdRef.current = nextProjectId;
      if (projectChanged) {
        setNotice("");
        setError("");
        setTplName("");
        setTplDesc("");
        setSqlTemplate("SELECT 1 AS ok");
        setParameters([]);
        setMaskingRules([]);
        setReviewNote("Verified read-only query contract and masking policy");
        setRunArguments({});
        setInvokeResult(null);
        setInvokeRawJson("");
        setShowRawJson(false);
        setSparql("SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 25");
        setSparqlResult(null);
        setResourceId("");
      }
      setProject(ctx.project);
      if (!ctx.solution) {
        setWorkspace(null);
        setRevisions([]);
        setTools([]);
        setResourceId("");
        return;
      }
      const sid = encodeURIComponent(ctx.solution.id);
      const pid = ctx.project ? encodeURIComponent(ctx.project.id) : "";
      const [ws, revs, catalog, mem] = await Promise.all([
        platformApi<SolutionWorkspace>(`/solutions/${sid}`),
        platformApi<QueryTemplateRevision[]>(`/solutions/${sid}/query-template-revisions`).catch(() => []),
        platformApi<ToolDescriptor[]>(`/solutions/${sid}/tool-catalog`).catch(() => []),
        pid ? platformApi<ProjectMember[]>(`/projects/${pid}/members`).catch(() => []) : Promise.resolve([]),
      ]);
      setWorkspace(ws);
      setRevisions(revs);
      setTools(catalog);
      setMembers(mem);
      const readOnlyDbResources = ws.resources.filter(
        (r) => r.resourceType === "DATABASE" && r.connectionMode === "READ_ONLY",
      );
      setResourceId((prev) =>
        !projectChanged && prev && readOnlyDbResources.some((r) => r.id === prev)
          ? prev
          : readOnlyDbResources[0]?.id || "",
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load runtime workspace.");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setActiveIdentity(localIdentity());
      setInvokeResult(null);
      setInvokeRawJson("");
      setSparqlResult(null);
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  function addParameterRow() {
    setParameters((prev) => [
      ...prev,
      { name: `param_${prev.length + 1}`, type: "STRING", required: true, defaultValue: "" },
    ]);
  }

  function addMaskingRuleRow() {
    setMaskingRules((prev) => [
      ...prev,
      { column: "", strategy: "REDACT", unmaskedRoles: ["OWNER"] },
    ]);
  }

  function toggleMaskingRole(ruleIdx: number, role: string) {
    setMaskingRules((prev) =>
      prev.map((rule, idx) => {
        if (idx !== ruleIdx) return rule;
        const has = rule.unmaskedRoles.includes(role);
        const nextRoles = has
          ? rule.unmaskedRoles.filter((r) => r !== role)
          : [...rule.unmaskedRoles, role];
        return { ...rule, unmaskedRoles: nextRoles };
      }),
    );
  }

  async function createTemplate(event: FormEvent) {
    event.preventDefault();
    if (!workspace || !resourceId || !tplName.trim() || !sqlTemplate.trim()) return;
    setBusy("create");
    setError("");
    setNotice("");
    try {
      const cleanParams = parameters
        .filter((p) => p.name.trim() !== "")
        .map((p) => ({
          name: p.name.trim(),
          type: p.type,
          required: p.required,
          defaultValue: p.defaultValue.trim() || null,
        }));
      const cleanMasking = maskingRules
        .filter((m) => m.column.trim() !== "")
        .map((m) => ({
          column: m.column.trim(),
          strategy: m.strategy,
          unmaskedRoles: m.unmaskedRoles,
        }));
      await platformApi(
        `/solutions/${encodeURIComponent(workspace.solution.id)}/resources/${encodeURIComponent(resourceId)}/query-templates`,
        {
          method: "POST",
          body: JSON.stringify({
            name: tplName.trim(),
            description: tplDesc.trim() || "Governed read-only query tool",
            statementTemplate: sqlTemplate.trim(),
            parameters: cleanParams,
            maskingRules: cleanMasking,
            allowedRoles: ["OWNER", "MODELER", "OPERATOR", "VIEWER"],
            hourlyQuotaPerActor: 120,
          }),
        },
      );
      setNotice(`Created read-only query template "${tplName.trim()}".`);
      setTplName("");
      setTplDesc("");
      setParameters([]);
      setMaskingRules([]);
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to create query template.");
    } finally {
      setBusy("");
    }
  }

  async function advanceRevision(rev: QueryTemplateRevision, step: "submit" | "approve" | "reject" | "publish" | "run") {
    const revId = rev.revisionId || rev.id;
    setBusy(`${step}-${revId}`);
    setError("");
    setNotice("");
    try {
      if (step === "submit") {
        await platformApi(`/query-template-revisions/${encodeURIComponent(revId)}/review-submissions`, { method: "POST" });
        setNotice("Submitted query template revision for review.");
      } else if (step === "approve" || step === "reject") {
        const decision = step === "approve" ? "APPROVE" : "REJECT";
        await platformApi(`/query-template-revisions/${encodeURIComponent(revId)}/review-decisions`, {
          method: "POST",
          body: JSON.stringify({
            decision,
            reason: reviewNote.trim() || (step === "approve" ? "Verified read-only contract" : "Rejected during review"),
          }),
        });
        setNotice(`${step === "approve" ? "Approved" : "Rejected"} query template revision.`);
      } else if (step === "publish") {
        await platformApi(`/query-template-revisions/${encodeURIComponent(revId)}/publications`, { method: "POST" });
        setNotice("Published immutable read-only tool to MCP catalog.");
      } else {
        const boundParams: Record<string, unknown> = {};
        const entered = runArguments[revId] ?? {};
        for (const p of rev.parameters ?? []) {
          const val = entered[p.name] ?? p.defaultValue ?? "";
          if (val !== "") {
            boundParams[p.name] = p.type === "INTEGER" || p.type === "DECIMAL" ? Number(val) : p.type === "BOOLEAN" ? val === "true" : val;
          }
        }
        const res = await platformApi<QueryExecutionResult>(
          `/query-template-revisions/${encodeURIComponent(revId)}/runs`,
          {
            method: "POST",
            body: JSON.stringify({ parameters: boundParams }),
          },
        );
        setInvokeResult(res);
        setInvokeRawJson(JSON.stringify(res, null, 2));
        setNotice(`Executed governed read-only tool "${rev.name}" (${res.rows?.length ?? 0} row(s)).`);
      }
      await loadAll();
    } catch (reason) {
      const msg = reason instanceof Error ? reason.message : `Failed to ${step} revision.`;
      setError(step === "approve" ? `${msg} (Tip: Switch Local Actor in the sidebar to Local Reviewer if separation of duties applies.)` : msg);
    } finally {
      setBusy("");
    }
  }

  async function executeWorkspaceSparql(event: FormEvent) {
    event.preventDefault();
    if (!project || !sparql.trim()) return;
    setBusy("sparql");
    setError("");
    setNotice("");
    try {
      const res = await platformApi<SparqlResult>(
        `/projects/${encodeURIComponent(project.id)}/abox-queries`,
        { method: "POST", body: JSON.stringify({ sparql }) },
      );
      setSparqlResult(res);
      setNotice(`Executed read-only SPARQL 1.1 query against Apache Jena TDB2 (${res.rows?.length ?? 0} row(s)).`);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "SPARQL query failed.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(project?.roles);
  const hasLocalReviewerMember = members.some(
    (m) => m.actorId === "urn:user:local-reviewer" && (m.roles.includes("REVIEWER") || m.roles.includes("OWNER")),
  );
  const isStandardTier = project?.governanceTier !== "PRACTICE";
  const allBoundResources = workspace?.resources ?? [];
  const databaseResources = allBoundResources.filter(
    (r) => r.resourceType === "DATABASE" && r.connectionMode === "READ_ONLY",
  );
  const nonReadOnlyDatabaseResources = allBoundResources.filter(
    (r) => r.resourceType === "DATABASE" && r.connectionMode !== "READ_ONLY",
  );
  const sparqlCols = sparqlResult?.variables ?? (sparqlResult?.rows?.[0] ? Object.keys(sparqlResult.rows[0]) : []);
  const resultColumns: Array<{ name: string; masked: boolean }> =
    invokeResult?.columns && invokeResult.columns.length > 0
      ? invokeResult.columns
          .map((col) =>
            typeof col === "string"
              ? { name: col, masked: Boolean(invokeResult.maskedColumns?.includes(col)) }
              : {
                  name: String(col?.name ?? ""),
                  masked: Boolean(col?.masked || (col?.name && invokeResult.maskedColumns?.includes(col.name))),
                },
          )
          .filter((col) => col.name.length > 0)
      : invokeResult?.rows?.[0]
        ? Object.keys(invokeResult.rows[0]).map((name) => ({
            name,
            masked: Boolean(invokeResult.maskedColumns?.includes(name)),
          }))
        : [];

  const mcpSnippet = workspace
    ? JSON.stringify(
        {
          mcpServers: {
            ontogate: {
              command: "node",
              args: ["services/mcp-server/src/stdio.mjs"],
              env: {
                PLATFORM_API_URL: "http://127.0.0.1:8080/api/v1/",
                MCP_SOLUTION_ID: workspace.solution.id,
                MCP_ACTOR_ID: activeIdentity.actorId,
                MCP_ACTOR_NAME: activeIdentity.displayName,
              },
            },
          },
        },
        null,
        2,
      )
    : "";

  return (
    <ProductShell active="runtime" title="SPARQL & MCP Agent Runtime">
      <div className="og-page">
        {loading && !project ? (
          <ProductPageState kind="loading" title="Loading Runtime" detail="Fetching published tools and MCP descriptors." compact />
        ) : !workspace ? (
          <ProductPageState
            kind="empty"
            title="No Governed Workspace Bound"
            detail="Create a governed workspace from Workspace first to publish read-only SPARQL / SQL tools over MCP."
            actionLabel="Open Workspace"
            actionHref="/"
            compact
          />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div className="collab-kpis">
              <article>
                <span>Read-Only DB Sources</span>
                <b>{databaseResources.length}</b>
                <small>{workspace.resources.length} total bound resource(s)</small>
              </article>
              <article>
                <span>Template Revisions</span>
                <b>{revisions.length}</b>
                <small>Immutable snapshots</small>
              </article>
              <article>
                <span>Published MCP Tools</span>
                <b>{tools.length}</b>
                <small>Read-only agent catalog</small>
              </article>
              <article>
                <span>Write Boundary</span>
                <b>ENFORCED</b>
                <small>No arbitrary LLM mutations</small>
              </article>
            </div>

            {project ? (
              <section className="collab-card full">
                <header>
                  <div><span className="step">01</span><h2>Workspace Apache Jena TDB2 SPARQL 1.1 Console</h2></div>
                  <small>Zero-external-DB read-only SPARQL over active OWL 2 EL + materialized ABox graph</small>
                </header>
                <form onSubmit={(e) => void executeWorkspaceSparql(e)} className="og-stack-md">
                  <div className="og-field">
                    <label htmlFor="og-runtime-sparql">Read-Only SPARQL 1.1 Query</label>
                    <textarea
                      id="og-runtime-sparql"
                      className="og-mono-editor"
                      value={sparql}
                      onChange={(e) => setSparql(e.target.value)}
                      rows={3}
                    />
                  </div>
                  <div>
                    <button type="submit" className="btn primary" disabled={Boolean(busy)}>
                      {busy === "sparql" ? "Running SPARQL..." : "Execute TDB2 SPARQL"}
                    </button>
                  </div>
                </form>
                {sparqlResult ? (
                  (sparqlResult.rows ?? []).length === 0 ? (
                    <p className="empty">SPARQL query executed cleanly with 0 rows returned.</p>
                  ) : (
                    <div tabIndex={0} role="region" aria-label="Workspace SPARQL query results" className="og-table-wrap">
                      <table className="og-table">
                        <thead>
                          <tr>
                            {sparqlCols.map((c) => (
                              <th key={c} scope="col">?{c.replace(/^\?/, "")}</th>
                            ))}
                          </tr>
                        </thead>
                        <tbody>
                          {(sparqlResult.rows ?? []).slice(0, 30).map((row, idx) => (
                            <tr key={idx}>
                              {sparqlCols.map((c) => {
                                const rawVal = row[c] ?? "";
                                const isIri = /^https?:\/\/|^urn:/i.test(rawVal);
                                return (
                                  <td key={c} className={isIri ? "og-cell-iri" : undefined} title={rawVal}>
                                    {rawVal ? compactIri(rawVal, project.baseIri) : "—"}
                                  </td>
                                );
                              })}
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  )
                ) : null}
              </section>
            ) : null}

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Author Read-Only SQL Query Tool</h2></div>
                  <small>Parameterized read-only SQL over bound DATABASE sources with column masking</small>
                </header>

                {nonReadOnlyDatabaseResources.length > 0 ? (
                  <div className="og-callout og-callout-warn">
                    <strong>Read-Only JDBC Mode Required for SQL Query Templates</strong>
                    <p className="og-text-xs">
                      Excluded {nonReadOnlyDatabaseResources.length} bound DATABASE source(s) not in Read-Only mode:{" "}
                      {nonReadOnlyDatabaseResources
                        .map((r) => `${r.name} (${humanizeEnum(r.connectionMode || "MOCK")})`)
                        .join(", ")}
                      . Register or switch a relational database connector to <strong>Read-Only</strong> in Data Sources to bind parameterized SQL tools.
                    </p>
                  </div>
                ) : null}

                {databaseResources.length === 0 ? (
                  <div className="empty og-stack-sm">
                    <span>
                      {nonReadOnlyDatabaseResources.length > 0
                        ? "Only Mock Fixture or Read / Write DATABASE sources are currently bound. Bind a Read-Only DATABASE connector in Stage 04 to author live SQL query tools, or run RDF/OWL queries in the TDB2 SPARQL console above."
                        : workspace.resources.length > 0
                          ? `This workspace currently binds ${workspace.resources.length} non-DATABASE source(s) (${workspace.resources.map((r) => humanizeEnum(r.resourceType)).join(", ")}). Parameterized SQL query templates execute against Read-Only DATABASE connectors, while RDF/OWL queries run in the TDB2 SPARQL console above.`
                          : "Bind a Read-Only DATABASE connector in Stage 04 to author parameterized SQL query tools for MCP agents."}
                    </span>
                    {project ? (
                      <div className="og-row-wrap">
                        <Link prefetch={false} href={withProjectContext("/data-sources", project.id)} className="btn secondary sm">
                          01. Open Data Sources →
                        </Link>
                      </div>
                    ) : null}
                  </div>
                ) : (
                  <form onSubmit={(e) => void createTemplate(e)}>
                    <fieldset className="og-fieldset-clean" disabled={Boolean(busy) || !caps.canModel}>
                      <div className="og-field">
                        <label htmlFor="og-rt-db-source">Bound Read-Only DATABASE Source *</label>
                        <select
                          id="og-rt-db-source"
                          value={resourceId}
                          onChange={(e) => setResourceId(e.target.value)}
                          required
                        >
                          {databaseResources.map((r) => (
                            <option key={r.id} value={r.id}>
                              {r.name} ({humanizeEnum(r.resourceType)} · {humanizeEnum(r.connectionMode || "READ_ONLY")})
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-rt-tool-name">Tool Name *</label>
                        <input
                          id="og-rt-tool-name"
                          className="og-mono-editor"
                          value={tplName}
                          onChange={(e) => setTplName(e.target.value)}
                          placeholder="Tool name (e.g. list_active_records)"
                          autoCorrect="off"
                          spellCheck={false}
                          required
                        />
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-rt-tool-desc">MCP Tool Description</label>
                        <input
                          id="og-rt-tool-desc"
                          dir="auto"
                          value={tplDesc}
                          onChange={(e) => setTplDesc(e.target.value)}
                          placeholder="Description exposed to MCP agents"
                        />
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-rt-sql-template">Read-Only SQL Statement Template *</label>
                        <textarea
                          id="og-rt-sql-template"
                          className="og-mono-editor"
                          value={sqlTemplate}
                          onChange={(e) => setSqlTemplate(e.target.value)}
                          rows={4}
                          placeholder="SELECT id, name FROM records WHERE status = :status"
                          required
                        />
                      </div>

                      <div className="og-row-wrap">
                        <button type="button" className="btn secondary sm" onClick={addParameterRow}>
                          + Add Parameter ({parameters.length})
                        </button>
                        <button type="button" className="btn secondary sm" onClick={addMaskingRuleRow}>
                          + Add Masking Rule ({maskingRules.length})
                        </button>
                      </div>

                      {parameters.map((param, idx) => (
                        <div key={`p-${idx}`} className="og-subpanel">
                          <div className="og-grid-3">
                            <div className="og-field">
                              <label htmlFor={`og-rt-pname-${idx}`}>Param Name (:name)</label>
                              <input
                                id={`og-rt-pname-${idx}`}
                                className="og-mono-editor"
                                value={param.name}
                                onChange={(e) =>
                                  setParameters((prev) =>
                                    prev.map((it, i) => (i === idx ? { ...it, name: e.target.value } : it)),
                                  )
                                }
                                placeholder="status"
                                autoCorrect="off"
                                spellCheck={false}
                              />
                            </div>
                            <div className="og-field">
                              <label htmlFor={`og-rt-ptype-${idx}`}>Parameter Type</label>
                              <select
                                id={`og-rt-ptype-${idx}`}
                                value={param.type}
                                onChange={(e) =>
                                  setParameters((prev) =>
                                    prev.map((it, i) =>
                                      i === idx ? { ...it, type: e.target.value as QueryParameterDef["type"] } : it,
                                    ),
                                  )
                                }
                              >
                                <option value="STRING">String</option>
                                <option value="INTEGER">Integer</option>
                                <option value="DECIMAL">Decimal</option>
                                <option value="BOOLEAN">Boolean</option>
                              </select>
                            </div>
                            <div className="og-row-end">
                              <div className="og-field og-flex-1">
                                <label htmlFor={`og-rt-pdef-${idx}`}>Default Value</label>
                                <input
                                  id={`og-rt-pdef-${idx}`}
                                  dir="auto"
                                  value={param.defaultValue}
                                  onChange={(e) =>
                                    setParameters((prev) =>
                                      prev.map((it, i) => (i === idx ? { ...it, defaultValue: e.target.value } : it)),
                                    )
                                  }
                                  placeholder="Optional"
                                />
                              </div>
                              <button
                                type="button"
                                className="btn secondary sm"
                                aria-label={`Remove parameter ${param.name || idx + 1}`}
                                onClick={() => setParameters((prev) => prev.filter((_, i) => i !== idx))}
                              >
                                Remove
                              </button>
                            </div>
                          </div>
                        </div>
                      ))}

                      {maskingRules.map((rule, idx) => (
                        <div key={`m-${idx}`} className="og-subpanel">
                          <div className="og-grid-2">
                            <div className="og-field">
                              <label htmlFor={`og-rt-mcol-${idx}`}>Masked Column Name</label>
                              <input
                                id={`og-rt-mcol-${idx}`}
                                className="og-mono-editor"
                                value={rule.column}
                                onChange={(e) =>
                                  setMaskingRules((prev) =>
                                    prev.map((it, i) => (i === idx ? { ...it, column: e.target.value } : it)),
                                  )
                                }
                                placeholder="e.g. email or secret_token"
                                autoCorrect="off"
                                spellCheck={false}
                              />
                            </div>
                            <div className="og-row-end">
                              <div className="og-field og-flex-1">
                                <label htmlFor={`og-rt-mstrat-${idx}`}>Masking Strategy</label>
                                <select
                                  id={`og-rt-mstrat-${idx}`}
                                  value={rule.strategy}
                                  onChange={(e) =>
                                    setMaskingRules((prev) =>
                                      prev.map((it, i) =>
                                        i === idx ? { ...it, strategy: e.target.value as MaskingRuleDef["strategy"] } : it,
                                      ),
                                    )
                                  }
                                >
                                  <option value="REDACT">Redact (***)</option>
                                  <option value="HASH">SHA-256 Hash</option>
                                  <option value="PARTIAL">Partial Reveal</option>
                                </select>
                              </div>
                              <button
                                type="button"
                                className="btn secondary sm"
                                aria-label={`Remove masking rule ${rule.column || idx + 1}`}
                                onClick={() => setMaskingRules((prev) => prev.filter((_, i) => i !== idx))}
                              >
                                Remove
                              </button>
                            </div>
                          </div>
                          <div className="og-row-wrap" role="group" aria-label={`Unmasked roles for column ${rule.column || idx + 1}`}>
                            <span className="og-text-xs og-secondary-ink">Unmasked Roles:</span>
                            {UNMASKABLE_ROLES.map((role) => (
                              <label
                                key={role}
                                htmlFor={`og-rt-mrole-${idx}-${role}`}
                                className="og-row-xs og-text-xs"
                              >
                                <input
                                  id={`og-rt-mrole-${idx}-${role}`}
                                  type="checkbox"
                                  checked={rule.unmaskedRoles.includes(role)}
                                  onChange={() => toggleMaskingRole(idx, role)}
                                />
                                <span>{role}</span>
                              </label>
                            ))}
                          </div>
                        </div>
                      ))}

                      <button type="submit" className="btn primary">
                        {busy === "create" ? "Creating..." : "Create Read-Only Query Template"}
                      </button>
                    </fieldset>
                  </form>
                )}

                {revisions.some((r) => r.status === "PENDING_REVIEW") ? (
                  <div className="og-field">
                    <label htmlFor="og-rt-review-note">Review Decision Rationale</label>
                    <input
                      id="og-rt-review-note"
                      dir="auto"
                      value={reviewNote}
                      disabled={!caps.canReview}
                      onChange={(e) => setReviewNote(e.target.value)}
                      placeholder="Decision rationale for audit ledger"
                    />
                  </div>
                ) : null}

                {revisions.length > 0 ? (
                  <div className="collab-list">
                    {revisions.map((rev) => {
                      const rid = rev.revisionId || rev.id;
                      const sodBlocked = Boolean(
                        rev.status === "PENDING_REVIEW" &&
                          isStandardTier &&
                          (rev.createdBy === activeIdentity.actorId || rev.submittedBy === activeIdentity.actorId),
                      );
                      return (
                        <article key={rid}>
                          <div className="og-row-between">
                            <span className="og-row-xs">
                              <b>{rev.name}</b>
                              <span>v{rev.revisionNumber}</span>
                              <code>{rev.status}</code>
                              {(rev.parameters?.length ?? 0) > 0 ? <code>{rev.parameters!.length} param</code> : null}
                              {(rev.maskingRules?.length ?? 0) > 0 ? <code>{rev.maskingRules!.length} mask</code> : null}
                            </span>
                            <div className="og-row-xs">
                              {rev.status === "DRAFT" ? (
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  aria-label={`Submit ${rev.name} v${rev.revisionNumber}`}
                                  disabled={Boolean(busy) || !caps.canModel}
                                  onClick={() => void advanceRevision(rev, "submit")}
                                >
                                  Submit
                                </button>
                              ) : null}
                              {rev.status === "PENDING_REVIEW" ? (
                                <>
                                  <button
                                    type="button"
                                    className="btn primary sm"
                                    aria-label={`Approve ${rev.name} v${rev.revisionNumber}`}
                                    title={sodBlocked ? "Requires independent REVIEWER" : undefined}
                                    disabled={Boolean(busy) || sodBlocked || !caps.canReview}
                                    onClick={() => void advanceRevision(rev, "approve")}
                                  >
                                    Approve
                                  </button>
                                  <button
                                    type="button"
                                    className="btn secondary sm"
                                    aria-label={`Reject ${rev.name} v${rev.revisionNumber}`}
                                    title={sodBlocked ? "Requires independent REVIEWER" : undefined}
                                    disabled={Boolean(busy) || sodBlocked || !caps.canReview}
                                    onClick={() => void advanceRevision(rev, "reject")}
                                  >
                                    Reject
                                  </button>
                                </>
                              ) : null}
                              {rev.status === "APPROVED" ? (
                                <button
                                  type="button"
                                  className="btn primary sm"
                                  aria-label={`Publish ${rev.name} v${rev.revisionNumber}`}
                                  disabled={Boolean(busy) || !caps.canPublish}
                                  onClick={() => void advanceRevision(rev, "publish")}
                                >
                                  Publish
                                </button>
                              ) : null}
                              {rev.status === "PUBLISHED" ? (
                                <button
                                  type="button"
                                  className="btn primary sm"
                                  aria-label={`Invoke ${rev.name} v${rev.revisionNumber}`}
                                  disabled={Boolean(busy)}
                                  onClick={() => void advanceRevision(rev, "run")}
                                >
                                  Invoke
                                </button>
                              ) : null}
                            </div>
                          </div>
                          {sodBlocked ? (
                            <div className="og-sod-badge">
                              {hasLocalReviewerMember
                                ? "Requires independent REVIEWER — switch sidebar Local Actor to Local Reviewer."
                                : "Requires independent REVIEWER — grant REVIEWER access to Local Reviewer on Stage 01 Workspace first."}
                            </div>
                          ) : null}
                          {rev.status === "PUBLISHED" && (rev.parameters?.length ?? 0) > 0 ? (
                            <div className="og-grid-2">
                              {rev.parameters!.map((p) => {
                                const inputId = `og-rt-arg-${rid}-${p.name}`;
                                return (
                                  <div key={p.name} className="og-field">
                                    <label htmlFor={inputId}>:{p.name} ({p.type})</label>
                                    <input
                                      id={inputId}
                                      dir="auto"
                                      value={runArguments[rid]?.[p.name] ?? p.defaultValue ?? ""}
                                      onChange={(e) =>
                                        setRunArguments((prev) => ({
                                          ...prev,
                                          [rid]: { ...(prev[rid] ?? {}), [p.name]: e.target.value },
                                        }))
                                      }
                                      placeholder={p.defaultValue || `Enter ${p.name}`}
                                    />
                                  </div>
                                );
                              })}
                            </div>
                          ) : null}
                        </article>
                      );
                    })}
                  </div>
                ) : null}
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">03</span><h2>Published MCP Tool Catalog &amp; Client Config</h2></div>
                  <small>Ready for Claude Desktop, Cursor, or any MCP 1.0 client</small>
                </header>
                <div className="collab-list">
                  {tools.length === 0 ? (
                    <p className="empty">No tools published yet. Publish an approved query template revision on the left to expose it over MCP.</p>
                  ) : (
                    tools.map((tool) => (
                      <article key={tool.name}>
                        <div><b>{tool.title || tool.name}</b><code>v{tool.revisionNumber ?? 1}</code></div>
                        <p>{tool.description || "Read-only governed tool"}</p>
                      </article>
                    ))
                  )}
                </div>
                <div className="og-stack-sm">
                  <div className="og-row-between">
                    <span className="og-strong-label">
                      <code>@ontogate-workbench/mcp-server</code> Stdio Configuration
                    </span>
                    <button
                      type="button"
                      className="btn secondary sm"
                      onClick={() => {
                        if (typeof navigator !== "undefined" && navigator.clipboard && mcpSnippet) {
                          void navigator.clipboard.writeText(mcpSnippet).then(() => {
                            setCopiedMcp(true);
                            setTimeout(() => setCopiedMcp(false), 1800);
                          });
                        }
                      }}
                    >
                      {copiedMcp ? "Copied JSON" : "Copy MCP Config"}
                    </button>
                  </div>
                  <pre className="og-code-box">{mcpSnippet}</pre>
                </div>

                {invokeResult ? (
                  <div className="og-stack-sm">
                    <div className="og-row-between">
                      <span className="og-strong-label">
                        Tool Execution Output ({invokeResult.rows?.length ?? 0} row{(invokeResult.rows?.length ?? 0) === 1 ? "" : "s"}
                        {invokeResult.maskedColumns?.length ? ` · Masked: ${invokeResult.maskedColumns.join(", ")}` : ""})
                      </span>
                      <button
                        type="button"
                        className="btn secondary sm"
                        aria-pressed={showRawJson}
                        onClick={() => setShowRawJson((prev) => !prev)}
                      >
                        {showRawJson ? "Show Table" : "Raw JSON"}
                      </button>
                    </div>
                    {showRawJson ? (
                      <pre className="og-code-box">{invokeRawJson}</pre>
                    ) : (invokeResult.rows ?? []).length === 0 ? (
                      <p className="empty">Query executed cleanly with 0 rows returned.</p>
                    ) : (
                      <div tabIndex={0} role="region" aria-label="Query tool execution results" className="og-table-wrap">
                        <table className="og-table">
                          <thead>
                            <tr>
                              {resultColumns.map((col) => (
                                <th key={col.name} scope="col">
                                  {col.name}
                                  {col.masked ? " (masked)" : ""}
                                </th>
                              ))}
                            </tr>
                          </thead>
                          <tbody>
                            {(invokeResult.rows ?? []).slice(0, 50).map((row, idx) => (
                              <tr key={idx}>
                                {resultColumns.map((col) => (
                                  <td key={col.name}>{formatQueryCell(row[col.name])}</td>
                                ))}
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    )}
                  </div>
                ) : null}
              </section>
            </div>
          </>
        )}
      </div>
    </ProductShell>
  );
}
