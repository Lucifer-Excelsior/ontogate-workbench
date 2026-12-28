// SPDX-License-Identifier: Apache-2.0
"use client";

import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  compactIri,
  DEFAULT_LOCAL_IDENTITY,
  downloadPlatformBlob,
  formatOwlProfileViolation,
  humanizeEnum,
  Identity,
  localIdentity,
  platformApi,
  PlatformApiError,
  projectCapabilities,
} from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, ProjectRecord, SolutionSummary } from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";

type DraftSummary = {
  projectId: string;
  revision: string;
  ontologyStatementCount: number;
  shapeStatementCount: number;
  governanceTier?: string;
  roles?: string[];
};

type ValidationIssue = {
  layer?: string;
  severity?: string;
  code?: string;
  message?: string;
  focusNode?: string;
  resultPath?: string;
  sourceShape?: string;
};

type ValidationResult = {
  id?: string;
  status: string;
  revision?: string;
  syntaxValid?: boolean;
  owlConsistent?: boolean;
  owlCoherent?: boolean;
  owlReasoningStatus?: string;
  shaclConforms?: boolean;
  shaclViolationCount?: number;
  owlProfile?: string;
  owlReasoner?: string;
  owlProfileViolationTotalCount?: number;
  shaclDurationMs?: number;
  owlDurationMs?: number;
  issues?: ValidationIssue[];
  owlDiagnostics?: string[];
  owlProfileViolations?: string[];
  owlLimitations?: string | string[];
};

type RuleDefinition = {
  key: string;
  name: string;
  layer: string;
  standard: string;
  description: string;
  remediation: string;
  configurable: boolean;
  defaultSeverity: string;
  defaultThreshold: number;
};

type RuleSetting = {
  ruleKey: string;
  enabled: boolean;
  severity: string;
  threshold: number;
  scopeJson?: string | null;
};

type QualityPolicy = {
  id: string;
  projectId: string;
  name: string;
  description?: string | null;
  version: number;
  active: boolean;
  rules: RuleSetting[];
};

type QualityFinding = {
  id: string;
  fingerprint: string;
  ruleKey: string;
  layer: string;
  severity: string;
  status: string;
  message: string;
  explanation?: string | null;
  focusNode?: string | null;
  resultPath?: string | null;
  sourceShape?: string | null;
  repairKind?: string | null;
};

type QualityRun = {
  id: string;
  revision: string;
  policyVersion: number;
  status: string;
  blockerCount: number;
  warningCount: number;
  infoCount: number;
  waivedCount: number;
  findings?: QualityFinding[];
  executedBy?: string;
  executedAt?: string;
};

type QualityWaiver = {
  id: string;
  ruleKey: string;
  findingFingerprint?: string | null;
  reason: string;
  evidenceUri?: string | null;
  expiresAt?: string | null;
  status: string;
  requestedBy: string;
  requestedAt?: string;
  decidedBy?: string | null;
  decisionReason?: string | null;
};

type QualityRepairPreflight = {
  baseRevision: string;
  findingIds: string[];
  operations: Array<Record<string, unknown>>;
  applicable: boolean;
  blockers: string[];
  warnings: string[];
};

type QualityRepairResult = {
  changeSetId: string;
  previousRevision: string;
  resultRevision: string;
  repairedFindingIds: string[];
  qualityRun?: QualityRun;
};

function validationCacheKey(projectId: string, revision: string): string {
  return `ontogate:validation:${projectId}:${revision}`;
}

type CapabilityQuestion = { id: string; question: string; acceptanceCriteria: string; status?: string };
type BoundResource = { id: string; name: string };
type CapabilityTest = { id: string; name: string; testMode: string; toolName?: string | null; inputText: string; expectedOutput: string };
type CapabilityTestRun = {
  id: string;
  testId: string;
  status: string;
  executedAt?: string;
  actualOutput?: string | null;
  detail?: string | null;
  errorSummary?: string | null;
};

type SolutionWorkspace = {
  solution: SolutionSummary;
  capabilityQuestions?: CapabilityQuestion[];
  resources?: BoundResource[];
  tests?: CapabilityTest[];
  capabilityTests?: CapabilityTest[];
};

const CORE_SEMANTIC_RULES = new Set([
  "RDF.SYNTAX",
  "OWL.CONSISTENCY",
  "OWL.UNSATISFIABLE_CLASS",
  "SHACL.CONFORMANCE",
]);

export function QualityPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [draft, setDraft] = useState<DraftSummary | null>(null);
  const [workspace, setWorkspace] = useState<SolutionWorkspace | null>(null);
  const [validation, setValidation] = useState<ValidationResult | null>(null);
  const [testRuns, setTestRuns] = useState<CapabilityTestRun[]>([]);
  const [activeIdentity, setActiveIdentity] = useState<Identity>(DEFAULT_LOCAL_IDENTITY);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  // Quality Governance state
  const [ruleCatalog, setRuleCatalog] = useState<RuleDefinition[]>([]);
  const [policy, setPolicy] = useState<QualityPolicy | null>(null);
  const [policyName, setPolicyName] = useState("Standard Quality Policy");
  const [policyDescription, setPolicyDescription] = useState("");
  const [policyRulesDraft, setPolicyRulesDraft] = useState<RuleSetting[]>([]);
  const [qualityRuns, setQualityRuns] = useState<QualityRun[]>([]);
  const [waivers, setWaivers] = useState<QualityWaiver[]>([]);
  const [waiverRuleKey, setWaiverRuleKey] = useState("NAMING.LABEL_REQUIRED");
  const [waiverFingerprint, setWaiverFingerprint] = useState("");
  const [waiverReason, setWaiverReason] = useState("");
  const [waiverEvidenceUri, setWaiverEvidenceUri] = useState("");
  const [waiverDecisionReason, setWaiverDecisionReason] = useState("Verified domain exception under governed review.");
  const [repairPreflight, setRepairPreflight] = useState<QualityRepairPreflight | null>(null);
  const [repairConflictError, setRepairConflictError] = useState("");

  // Competency Question & Capability Test forms
  const [cqQuestion, setCqQuestion] = useState("");
  const [cqCriteria, setCqCriteria] = useState("");
  const [testName, setTestName] = useState("");
  const [testResourceId, setTestResourceId] = useState("");
  const [testMode, setTestMode] = useState("QUERY");
  const [toolName, setToolName] = useState("");
  const [inputText, setInputText] = useState("");
  const [expectedOutput, setExpectedOutput] = useState("");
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
        setRepairPreflight(null);
        setRepairConflictError("");
        setWaiverRuleKey("NAMING.LABEL_REQUIRED");
        setWaiverFingerprint("");
        setWaiverReason("");
        setWaiverEvidenceUri("");
        setWaiverDecisionReason("Verified domain exception under governed review.");
        setNotice("");
        setError("");
        setCqQuestion("");
        setCqCriteria("");
        setTestName("");
        setToolName("");
        setInputText("");
        setExpectedOutput("");
      }
      setProject(ctx.project);
      if (!ctx.project) {
        setDraft(null);
        setWorkspace(null);
        return;
      }
      const pid = encodeURIComponent(ctx.project.id);
      const [d, rules, pol, qRuns, qWaivers] = await Promise.all([
        platformApi<DraftSummary>(`/projects/${pid}/draft`),
        platformApi<RuleDefinition[]>("/quality-rules").catch(() => []),
        platformApi<QualityPolicy>(`/projects/${pid}/quality-policy`).catch(() => null),
        platformApi<QualityRun[]>(`/projects/${pid}/quality-runs`).catch(() => []),
        platformApi<QualityWaiver[]>(`/projects/${pid}/quality-waivers`).catch(() => []),
      ]);
      setDraft(d);
      setRuleCatalog(rules);
      setPolicy(pol);
      if (pol) {
        setPolicyName(pol.name || "Standard Quality Policy");
        setPolicyDescription(pol.description || "");
        setPolicyRulesDraft(pol.rules ?? []);
      } else if (rules.length > 0) {
        setPolicyRulesDraft(
          rules.map((r) => ({
            ruleKey: r.key,
            enabled: true,
            severity: r.defaultSeverity,
            threshold: r.defaultThreshold,
            scopeJson: "{}",
          })),
        );
      }

      let hydratedRuns = qRuns;
      if (qRuns.length > 0 && (!qRuns[0].findings || qRuns[0].findings.length === 0)) {
        const latestTotal =
          (qRuns[0].blockerCount ?? 0) +
          (qRuns[0].warningCount ?? 0) +
          (qRuns[0].infoCount ?? 0) +
          (qRuns[0].waivedCount ?? 0);
        if (latestTotal > 0) {
          const full = await platformApi<QualityRun>(`/quality-runs/${encodeURIComponent(qRuns[0].id)}`).catch(() => null);
          if (full) {
            hydratedRuns = [full, ...qRuns.slice(1)];
          }
        }
      }
      setQualityRuns(hydratedRuns);
      setWaivers(qWaivers);

      if (typeof window !== "undefined") {
        try {
          const cached = window.sessionStorage.getItem(validationCacheKey(ctx.project.id, d.revision));
          setValidation(cached ? (JSON.parse(cached) as ValidationResult) : null);
        } catch {
          setValidation(null);
        }
      }
      if (ctx.solution) {
        const sid = encodeURIComponent(ctx.solution.id);
        const [ws, runs] = await Promise.all([
          platformApi<SolutionWorkspace>(`/solutions/${sid}`),
          platformApi<CapabilityTestRun[]>(`/solutions/${sid}/capability-test-runs`).catch(() => []),
        ]);
        setWorkspace(ws);
        setTestRuns(runs);
        const resList = ws.resources ?? [];
        setTestResourceId((prev) => (prev && resList.some((r) => r.id === prev) ? prev : resList[0]?.id || ""));
      } else {
        setWorkspace(null);
        setTestRuns([]);
        setTestResourceId("");
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load quality context.");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setActiveIdentity(localIdentity());
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  async function runValidation() {
    if (!project || !draft) return;
    setBusy("validate");
    setError("");
    setNotice("");
    try {
      const res = await platformApi<ValidationResult>(
        `/projects/${encodeURIComponent(project.id)}/validation-runs`,
        { method: "POST", body: JSON.stringify({ revision: draft.revision }) },
      );
      setValidation(res);
      if (typeof window !== "undefined") {
        try {
          window.sessionStorage.setItem(validationCacheKey(project.id, draft.revision), JSON.stringify(res));
        } catch {
          // ignore storage quota errors
        }
      }
      const passed =
        !/^(FAILED|INVALID|ERROR)$/i.test(res.status || "") &&
        res.syntaxValid !== false &&
        res.owlConsistent !== false &&
        res.owlCoherent !== false &&
        res.shaclConforms !== false;
      if (passed) {
        setNotice(`Layered verification gate passed (${humanizeEnum(res.status.toUpperCase())}).`);
      } else {
        setError(`Layered verification reported issues (${humanizeEnum(res.status.toUpperCase())}). Review diagnostics below.`);
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Validation run failed.");
    } finally {
      setBusy("");
    }
  }

  async function runQualityPolicyGate() {
    if (!project) return;
    setBusy("quality-run");
    setError("");
    setNotice("");
    setRepairPreflight(null);
    setRepairConflictError("");
    try {
      const run = await platformApi<QualityRun>(
        `/projects/${encodeURIComponent(project.id)}/quality-runs`,
        { method: "POST" },
      );
      setNotice(
        `Quality policy v${run.policyVersion} completed (${run.status}): ${run.blockerCount} blocker(s), ${run.warningCount} warning(s), ${run.waivedCount} waived.`,
      );
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Quality governance run failed.");
    } finally {
      setBusy("");
    }
  }

  async function saveQualityPolicy(event: FormEvent) {
    event.preventDefault();
    if (!project || policyRulesDraft.length === 0) return;
    setBusy("save-policy");
    setError("");
    setNotice("");
    try {
      const updated = await platformApi<QualityPolicy>(
        `/projects/${encodeURIComponent(project.id)}/quality-policy`,
        {
          method: "PUT",
          body: JSON.stringify({
            name: policyName.trim() || "Standard Quality Policy",
            description: policyDescription.trim(),
            rules: policyRulesDraft.map((r) => ({
              ruleKey: r.ruleKey,
              enabled: r.enabled,
              severity: r.severity,
              threshold: Number(r.threshold) || 0,
              scopeJson: r.scopeJson || "{}",
            })),
          }),
        },
      );
      setPolicy(updated);
      setNotice(`Saved Quality Governance Policy v${updated.version}.`);
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to save quality governance policy.");
    } finally {
      setBusy("");
    }
  }

  function updateDraftRule(ruleKey: string, patch: Partial<RuleSetting>) {
    setPolicyRulesDraft((prev) =>
      prev.map((r) => (r.ruleKey === ruleKey ? { ...r, ...patch } : r)),
    );
  }

  async function requestQualityWaiver(event: FormEvent) {
    event.preventDefault();
    if (!project || !waiverRuleKey || !waiverReason.trim()) return;
    setBusy("request-waiver");
    setError("");
    setNotice("");
    try {
      await platformApi<QualityWaiver>(
        `/projects/${encodeURIComponent(project.id)}/quality-waivers`,
        {
          method: "POST",
          body: JSON.stringify({
            ruleKey: waiverRuleKey,
            findingFingerprint: waiverFingerprint.trim() || null,
            reason: waiverReason.trim(),
            evidenceUri: waiverEvidenceUri.trim() || null,
            expiresAt: null,
          }),
        },
      );
      setNotice(`Submitted waiver request for ${waiverRuleKey}.`);
      setWaiverFingerprint("");
      setWaiverReason("");
      setWaiverEvidenceUri("");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to request quality waiver.");
    } finally {
      setBusy("");
    }
  }

  async function decideQualityWaiver(waiverId: string, decision: "APPROVED" | "REJECTED") {
    setBusy(`waiver-${waiverId}`);
    setError("");
    setNotice("");
    try {
      await platformApi<QualityWaiver>(
        `/quality-waivers/${encodeURIComponent(waiverId)}/decision`,
        {
          method: "POST",
          body: JSON.stringify({
            decision,
            reason: waiverDecisionReason.trim() || "Reviewed under quality governance policy.",
          }),
        },
      );
      setNotice(`Waiver ${decision === "APPROVED" ? "approved" : "rejected"}.`);
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to decide waiver.");
    } finally {
      setBusy("");
    }
  }

  async function preflightAutomatedRepairs(findingIds: string[]) {
    if (!project || findingIds.length === 0) return;
    setBusy("preflight-repairs");
    setError("");
    setNotice("");
    setRepairConflictError("");
    try {
      const pf = await platformApi<QualityRepairPreflight>(
        `/projects/${encodeURIComponent(project.id)}/quality-repairs/preflight`,
        {
          method: "POST",
          body: JSON.stringify({ findingIds }),
        },
      );
      setRepairPreflight(pf);
      if (pf.applicable) {
        setNotice(`Preflight ready: ${pf.operations.length} deterministic repair operation(s) prepared.`);
      } else {
        setError(`Repair preflight blocked: ${(pf.blockers ?? []).join("; ") || "No safe automatic repairs available."}`);
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to preflight automated repairs.");
    } finally {
      setBusy("");
    }
  }

  async function applyAutomatedRepairs(findingIds: string[]) {
    if (!project || !draft || findingIds.length === 0) return;
    setBusy("apply-repairs");
    setError("");
    setNotice("");
    setRepairConflictError("");
    const pid = encodeURIComponent(project.id);
    const body = JSON.stringify({
      expectedRevision: repairPreflight?.baseRevision || draft.revision,
      findingIds,
    });
    try {
      const result = await platformApi<QualityRepairResult>(`/projects/${pid}/quality-repairs`, {
        method: "POST",
        body,
      });
      setRepairPreflight(null);
      setNotice(
        `Applied ${result.repairedFindingIds.length} automated repair(s) -> revision ${result.resultRevision.slice(0, 17)}.`,
      );
      await loadAll();
    } catch (reason) {
      const msg = reason instanceof Error ? reason.message : "Failed to apply automated repairs.";
      const isConflict =
        (reason instanceof PlatformApiError && reason.status === 409) ||
        /revision conflict|optimistic lock|\b409\b/i.test(msg);
      if (isConflict) {
        setRepairPreflight(null);
        setRepairConflictError(msg);
      } else {
        setError(msg);
      }
    } finally {
      setBusy("");
    }
  }

  async function downloadQualityReport() {
    if (!project || !draft) return;
    setBusy("report");
    setError("");
    try {
      await downloadPlatformBlob(
        `/projects/${encodeURIComponent(project.id)}/quality-report`,
        `quality-report-${draft.revision.slice(7, 15)}.md`,
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to download quality report.");
    } finally {
      setBusy("");
    }
  }

  async function addCompetencyQuestion(event: FormEvent) {
    event.preventDefault();
    if (!workspace || !cqQuestion.trim()) return;
    setBusy("add-cq");
    setError("");
    setNotice("");
    try {
      await platformApi(`/solutions/${encodeURIComponent(workspace.solution.id)}/capability-questions`, {
        method: "POST",
        body: JSON.stringify({
          question: cqQuestion.trim(),
          acceptanceCriteria: cqCriteria.trim() || "Verifiable via SPARQL 1.1 and SHACL quality gate.",
        }),
      });
      setNotice(`Added Competency Question "${cqQuestion.trim()}".`);
      setCqQuestion("");
      setCqCriteria("");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to add Competency Question.");
    } finally {
      setBusy("");
    }
  }

  async function createCapabilityTest(event: FormEvent) {
    event.preventDefault();
    if (!workspace || !testResourceId || !testName.trim() || !inputText.trim() || !expectedOutput.trim()) return;
    if (testMode === "TOOL" && !toolName.trim()) {
      setError("Published Tool Name is required when evaluation mode is TOOL.");
      return;
    }
    setBusy("create-test");
    setError("");
    setNotice("");
    try {
      await platformApi(`/solutions/${encodeURIComponent(workspace.solution.id)}/capability-tests`, {
        method: "POST",
        body: JSON.stringify({
          resourceId: testResourceId,
          name: testName.trim(),
          testMode,
          toolName: testMode === "TOOL" ? toolName.trim() : null,
          inputText: inputText.trim(),
          expectedOutput: expectedOutput.trim(),
        }),
      });
      setNotice(`Added capability regression test "${testName.trim()}".`);
      setTestName("");
      setToolName("");
      setInputText("");
      setExpectedOutput("");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to create capability test.");
    } finally {
      setBusy("");
    }
  }

  async function executeCapabilityTest(testId: string) {
    setBusy(testId);
    setError("");
    setNotice("");
    try {
      const run = await platformApi<CapabilityTestRun>(`/capability-tests/${encodeURIComponent(testId)}/runs`, {
        method: "POST",
      });
      const detail = run.actualOutput || run.errorSummary || run.detail || "";
      if (/^(PASSED|SUCCEEDED|SUCCESS|OK)$/i.test(run.status || "")) {
        setNotice(`Capability test run finished (${humanizeEnum(run.status)})${detail ? ` — ${detail.slice(0, 140)}` : ""}`);
      } else {
        setError(`Capability test run ${humanizeEnum(run.status)}${detail ? `: ${detail.slice(0, 180)}` : " — inspect actual vs expected output below."}`);
      }
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Capability test execution failed.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(draft?.roles ?? project?.roles);
  const isStandardTier = draft?.governanceTier !== "PRACTICE";
  const totalDiagnostics = (validation?.issues?.length ?? 0) + (validation?.owlDiagnostics?.length ?? 0);
  const validationPassed = Boolean(
    validation &&
      !/^(FAILED|INVALID|ERROR)$/i.test(validation.status || "") &&
      validation.syntaxValid !== false &&
      validation.owlConsistent !== false &&
      validation.owlCoherent !== false &&
      validation.shaclConforms !== false &&
      totalDiagnostics === 0,
  );
  const capabilityQuestions = workspace?.capabilityQuestions ?? [];
  const boundResources = workspace?.resources ?? [];
  const capabilityTests = useMemo(
    () => workspace?.tests ?? workspace?.capabilityTests ?? [],
    [workspace],
  );
  const testById = useMemo(() => new Map(capabilityTests.map((t) => [t.id, t])), [capabilityTests]);
  const ruleDefByKey = useMemo(() => new Map(ruleCatalog.map((r) => [r.key, r])), [ruleCatalog]);
  const latestQualityRun = qualityRuns[0] ?? null;
  const latestFindings = useMemo(() => latestQualityRun?.findings ?? [], [latestQualityRun]);
  const repairableFindingIds = useMemo(
    () =>
      latestFindings
        .filter((f) => f.status === "OPEN" && Boolean(f.repairKind))
        .map((f) => f.id),
    [latestFindings],
  );

  const owlStatusRaw =
    validation?.owlReasoningStatus ||
    (validation?.owlConsistent === false
      ? "INCONSISTENT"
      : validation?.owlCoherent === false
        ? "INCOHERENT"
        : "COHERENT");

  return (
    <ProductShell
      active="quality"
      title="Verification & CQ Quality Gate"
      actions={
        <>
          <button
            type="button"
            className="btn secondary sm"
            disabled={!draft || Boolean(busy)}
            onClick={() => void downloadQualityReport()}
          >
            {busy === "report" ? "Exporting..." : "Export Quality Report (.md)"}
          </button>
          <button
            type="button"
            className="btn secondary sm"
            disabled={!draft || Boolean(busy) || !(caps.canModel || caps.canReview)}
            onClick={() => void runQualityPolicyGate()}
          >
            {busy === "quality-run" ? "Running Policy..." : "Run Quality Policy"}
          </button>
          <button
            type="button"
            className="btn primary sm"
            disabled={!draft || Boolean(busy) || !(caps.canModel || caps.canReview)}
            onClick={() => void runValidation()}
          >
            {busy === "validate" ? "Validating..." : "Run RDF / OWL 2 EL / SHACL Gate"}
          </button>
        </>
      }
    >
      <div className="og-page">
        {loading && !project ? (
          <ProductPageState kind="loading" title="Loading Quality Gate" detail="Fetching active revision, policy rules, diagnostics, and CQ suites." compact />
        ) : !project || !draft ? (
          <ProductPageState kind="empty" title="No Workspace Selected" detail="Create a governed workspace from Workspace first." actionLabel="Open Workspace" actionHref="/" compact />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div className="collab-kpis">
              <article>
                <span>Active Revision</span>
                <b>{draft.revision.slice(7, 15)}</b>
                <small>{draft.ontologyStatementCount} OWL · {draft.shapeStatementCount} SHACL</small>
              </article>
              <article>
                <span>Validation Gate</span>
                <b>{validation ? humanizeEnum(validation.status.toUpperCase()) : "Idle"}</b>
                <small>RDF + ELK OWL 2 EL + SHACL</small>
              </article>
              <article>
                <span>Policy Gate {policy ? `(v${policy.version})` : ""}</span>
                <b>{latestQualityRun ? latestQualityRun.status : "Ready"}</b>
                <small>
                  {latestQualityRun
                    ? `${latestQualityRun.blockerCount} blockers · ${latestQualityRun.warningCount} warnings`
                    : `${totalDiagnostics} direct diagnostics`}
                </small>
              </article>
              <article>
                <span>Competency Questions</span>
                <b>{capabilityQuestions.length}</b>
                <small>{capabilityTests.length} regression tests</small>
              </article>
            </div>

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">01</span><h2>Layered Verification Report</h2></div>
                  <small>Apache Jena RDF + ELK OWL 2 EL + Jena SHACL</small>
                </header>
                {!validation ? (
                  <p className="empty">Click &quot;Run RDF / OWL 2 EL / SHACL Gate&quot; in the header to verify the current revision.</p>
                ) : (
                  <div className="og-stack-md">
                    <div className={`og-callout ${validationPassed ? "og-callout-success" : "og-callout-danger"}`}>
                      <strong>
                        {validationPassed
                          ? validation.owlReasoningStatus === "COHERENT_INCOMPLETE"
                            ? (validation.owlProfileViolationTotalCount ?? validation.owlProfileViolations?.length ?? 0) > 0
                              ? "Passed within ELK OWL 2 EL subset (out-of-profile constructs noted below)."
                              : "Passed within ELK OWL 2 EL subset (ELK completeness scope noted below)."
                            : "All layers passed (0 errors, 0 unsatisfiable classes, 0 SHACL violations)."
                          : `Gate blocked (${humanizeEnum(validation.owlReasoningStatus || validation.status)}): ${totalDiagnostics} diagnostic(s) detected.`}
                      </strong>
                      <div className="og-row-wrap">
                        <span className={`og-metric-chip ${validation.syntaxValid !== false ? "pass" : "fail"}`}>
                          RDF Syntax: {validation.syntaxValid !== false ? "Valid" : "Failed"}
                        </span>
                        <span
                          className={`og-metric-chip ${
                            validation.owlConsistent === false || validation.owlCoherent === false
                              ? "fail"
                              : owlStatusRaw === "COHERENT_INCOMPLETE"
                                ? "warn"
                                : "pass"
                          }`}
                        >
                          {validation.owlProfile || "OWL 2 EL"} ({validation.owlReasoner || "ELK"}): {humanizeEnum(owlStatusRaw)}
                        </span>
                        <span className={`og-metric-chip ${validation.shaclConforms !== false ? "pass" : "fail"}`}>
                          SHACL: {validation.shaclConforms !== false ? "Conforms" : `${validation.shaclViolationCount ?? 0} Violations`}
                        </span>
                        <span
                          className={`og-metric-chip ${
                            (validation.owlProfileViolationTotalCount ?? validation.owlProfileViolations?.length ?? 0) > 0
                              ? "warn"
                              : "pass"
                          }`}
                        >
                          OWL 2 EL Notes: {validation.owlProfileViolationTotalCount ?? validation.owlProfileViolations?.length ?? 0}
                        </span>
                      </div>
                      <p className="og-text-sm">
                        {validationPassed ? (
                          <>Revision <code>{draft.revision.slice(0, 17)}</code> is eligible for governed review and release.</>
                        ) : (
                          <>Resolve the OWL / SHACL diagnostics below on Stage 02 before submitting revision <code>{draft.revision.slice(0, 17)}</code> for release.</>
                        )}
                      </p>
                    </div>

                    {totalDiagnostics > 0 ? (
                      <div
                        className="collab-list og-scroll-box-sm"
                        tabIndex={0}
                        role="region"
                        aria-label="OWL and SHACL validation diagnostics"
                      >
                        {(validation.owlDiagnostics ?? []).map((msg, i) => (
                          <article key={`owl-${i}`}>
                            <div>
                              <b>{validation.owlProfile || "OWL 2 EL"} · {validation.owlReasoner || "ELK"}</b>
                              <span className="og-metric-chip fail">OWL Diagnostic</span>
                            </div>
                            <p>{msg}</p>
                          </article>
                        ))}
                        {(validation.issues ?? []).map((iss, i) => (
                          <article key={`iss-${i}`}>
                            <div>
                              <b>{iss.layer || "SHACL"}</b>
                              <span className="og-metric-chip fail">{iss.severity || "ERROR"}</span>
                            </div>
                            {(iss.focusNode || iss.resultPath) ? (
                              <div className="og-row-wrap og-text-xs">
                                {iss.focusNode ? (
                                  <span>Focus: <code title={iss.focusNode}>{compactIri(iss.focusNode, project.baseIri)}</code></span>
                                ) : null}
                                {iss.resultPath ? (
                                  <span>Path: <code title={iss.resultPath}>{compactIri(iss.resultPath, project.baseIri)}</code></span>
                                ) : null}
                              </div>
                            ) : null}
                            <p>{iss.message}</p>
                          </article>
                        ))}
                      </div>
                    ) : null}

                    {(() => {
                      const lims = Array.isArray(validation.owlLimitations)
                        ? validation.owlLimitations.filter(Boolean)
                        : typeof validation.owlLimitations === "string" && validation.owlLimitations.trim()
                          ? [validation.owlLimitations.trim()]
                          : [];
                      return lims.length > 0 ? (
                        <div className="og-callout">
                          <strong>ELK Completeness &amp; Scope Note</strong>
                          {lims.length === 1 ? (
                            <p className="og-text-sm og-secondary-ink">{lims[0]}</p>
                          ) : (
                            <ul className="og-list-compact">
                              {lims.map((note, idx) => (
                                <li key={`lim-${idx}`}>{note}</li>
                              ))}
                            </ul>
                          )}
                        </div>
                      ) : null;
                    })()}
                  </div>
                )}

                {(validation?.owlProfileViolations?.length ?? 0) > 0 ? (
                  <div
                    className="og-callout og-callout-warn og-scroll-box-sm"
                    tabIndex={0}
                    role="region"
                    aria-label="Out-of-OWL-2-EL profile constructs"
                  >
                    <strong>
                      Out-of-OWL-2-EL Profile Constructs ({validation?.owlProfileViolationTotalCount ?? validation?.owlProfileViolations?.length} total; showing up to 10)
                    </strong>
                    <div className="collab-list">
                      {(validation?.owlProfileViolations ?? []).slice(0, 10).map((pv, i) => {
                        const formatted = formatOwlProfileViolation(pv, project.baseIri);
                        return (
                          <article key={`pv-${i}`}>
                            <div>
                              <b>{formatted.kind}</b>
                              <code>OWL 2 EL Profile</code>
                            </div>
                            <p className="og-mono-editor og-text-xs">{formatted.summary}</p>
                          </article>
                        );
                      })}
                    </div>
                  </div>
                ) : null}
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Competency Questions &amp; Capability Tests</h2></div>
                  <small>Repeatable regression checks bound to workspace goals</small>
                </header>
                {capabilityQuestions.length > 0 ? (
                  <div className="collab-list">
                    {capabilityQuestions.map((cq) => (
                      <article key={cq.id}>
                        <div><b>{cq.question}</b><code>{humanizeEnum(cq.status || "OPEN")}</code></div>
                        <p>{cq.acceptanceCriteria}</p>
                      </article>
                    ))}
                  </div>
                ) : null}

                {workspace ? (
                  <form onSubmit={(e) => void addCompetencyQuestion(e)} className="og-subpanel">
                    <fieldset className="og-fieldset-clean" disabled={Boolean(busy) || !caps.canModel}>
                      <div className="og-grid-2">
                        <div className="og-field">
                          <label htmlFor="og-cq-question">New Competency Question *</label>
                          <input
                            id="og-cq-question"
                            dir="auto"
                            value={cqQuestion}
                            onChange={(e) => setCqQuestion(e.target.value)}
                            placeholder="e.g. Which sensors lack a calibration date?"
                            required
                          />
                        </div>
                        <div className="og-field">
                          <label htmlFor="og-cq-criteria">Acceptance Criteria</label>
                          <input
                            id="og-cq-criteria"
                            dir="auto"
                            value={cqCriteria}
                            onChange={(e) => setCqCriteria(e.target.value)}
                            placeholder="e.g. SPARQL & SHACL gate pass"
                          />
                        </div>
                      </div>
                      <div>
                        <button type="submit" className="btn secondary sm">
                          {busy === "add-cq" ? "Adding..." : "+ Add Competency Question"}
                        </button>
                      </div>
                    </fieldset>
                  </form>
                ) : null}

                {boundResources.length > 0 ? (
                  <form onSubmit={(e) => void createCapabilityTest(e)} className="og-stack-sm">
                    <fieldset className="og-fieldset-clean" disabled={Boolean(busy) || !caps.canModel}>
                      <div className="og-grid-2">
                        <div className="og-field">
                          <label htmlFor="og-cap-test-name">Regression Test Name *</label>
                          <input
                            id="og-cap-test-name"
                            dir="auto"
                            value={testName}
                            onChange={(e) => setTestName(e.target.value)}
                            placeholder="Regression test name"
                            required
                          />
                        </div>
                        <div className="og-field">
                          <label htmlFor="og-cap-test-mode">Evaluation Mode</label>
                          <select
                            id="og-cap-test-mode"
                            value={testMode}
                            onChange={(e) => setTestMode(e.target.value)}
                          >
                            <option value="QUERY">SPARQL / SQL Query (QUERY)</option>
                            <option value="TOOL">Published MCP Tool (TOOL)</option>
                          </select>
                        </div>
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-cap-test-resource">Bound Data Source *</label>
                        <select
                          id="og-cap-test-resource"
                          value={testResourceId}
                          onChange={(e) => setTestResourceId(e.target.value)}
                          required
                        >
                          {boundResources.map((r) => (
                            <option key={r.id} value={r.id}>{r.name}</option>
                          ))}
                        </select>
                      </div>
                      {testMode === "TOOL" ? (
                        <div className="og-field">
                          <label htmlFor="og-cap-tool-name">Published Tool Name *</label>
                          <input
                            id="og-cap-tool-name"
                            className="og-mono-editor"
                            value={toolName}
                            onChange={(e) => setToolName(e.target.value)}
                            placeholder="e.g. list_active_records"
                            autoCorrect="off"
                            spellCheck={false}
                            required
                          />
                        </div>
                      ) : null}
                      <div className="og-field">
                        <label htmlFor="og-cap-input">Query / CQ Input Prompt *</label>
                        <input
                          id="og-cap-input"
                          dir="auto"
                          className="og-mono-editor"
                          value={inputText}
                          onChange={(e) => setInputText(e.target.value)}
                          placeholder="SELECT 1 AS ok or CQ prompt"
                          required
                        />
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-cap-expected">Expected Answer or Invariant *</label>
                        <input
                          id="og-cap-expected"
                          dir="auto"
                          value={expectedOutput}
                          onChange={(e) => setExpectedOutput(e.target.value)}
                          placeholder="Expected substring or invariant"
                          required
                        />
                      </div>
                      <button type="submit" className="btn secondary">
                        {busy === "create-test" ? "Adding..." : "Add Capability Regression Test"}
                      </button>
                    </fieldset>
                  </form>
                ) : (
                  <p className="empty">Bind a data source in Stage 04 to author resource-backed capability tests, or continue directly to Reviews &amp; Ontology Packages.</p>
                )}

                {capabilityTests.length > 0 ? (
                  <div className="collab-list">
                    {capabilityTests.map((ct) => (
                      <article key={ct.id}>
                        <div className="og-row-between">
                          <span className="og-row-xs">
                            <b>{ct.name}</b>
                            <code>{ct.testMode}</code>
                            {ct.toolName ? <code title="Published MCP Tool">{ct.toolName}</code> : null}
                          </span>
                          <button
                            type="button"
                            className="btn secondary sm"
                            aria-label={`Run test ${ct.name}`}
                            disabled={Boolean(busy) || !caps.canModel}
                            onClick={() => void executeCapabilityTest(ct.id)}
                          >
                            {busy === ct.id ? "Running..." : "Run"}
                          </button>
                        </div>
                        <footer>
                          <span>Expected: <code>{ct.expectedOutput}</code></span>
                        </footer>
                      </article>
                    ))}
                  </div>
                ) : null}

                {testRuns.length > 0 ? (
                  <div className="collab-list">
                    <div className="og-strong-label">
                      Recent Regression Run Diagnostics ({testRuns.length})
                    </div>
                    {testRuns.slice(0, 6).map((r) => {
                      const parent = testById.get(r.testId);
                      const passed = /^(PASSED|SUCCEEDED|SUCCESS|OK)$/i.test(r.status || "");
                      return (
                        <article key={r.id}>
                          <div>
                            <b>{parent?.name || r.testId.slice(0, 18)}</b>
                            <span className={`og-metric-chip ${passed ? "pass" : "fail"}`}>{r.status}</span>
                          </div>
                          <p className="og-mono-editor og-text-xs">
                            Actual: {(r.actualOutput || r.errorSummary || r.detail || "No output captured").slice(0, 180)}
                            {parent ? ` · Expected: "${parent.expectedOutput}"` : ""}
                          </p>
                          {r.executedAt ? <footer><span>{r.executedAt.slice(0, 16).replace("T", " ")} UTC</span></footer> : null}
                        </article>
                      );
                    })}
                  </div>
                ) : null}
              </section>
            </div>

            <section className="collab-card full">
              <header>
                <div><span className="step">03</span><h2>Quality Governance Policy, Runs, Waivers &amp; Automated Repairs</h2></div>
                <small>Versioned rule severities, independent waiver approvals, and deterministic label repairs</small>
              </header>

              <div className="collab-grid">
                <form onSubmit={(e) => void saveQualityPolicy(e)} className="og-subpanel">
                  <div className="og-row-between">
                    <span className="og-strong-label">
                      Active Policy {policy ? `v${policy.version}` : "v1"} ({policyRulesDraft.length} rules)
                    </span>
                    {!caps.isOwner ? (
                      <span className="og-sod-badge">OWNER role required to edit policy</span>
                    ) : null}
                  </div>
                  <div className="og-fieldset-clean">
                    <div className="og-grid-2">
                      <div className="og-field">
                        <label htmlFor="og-qpolicy-name">Policy Name *</label>
                        <input
                          id="og-qpolicy-name"
                          dir="auto"
                          value={policyName}
                          onChange={(e) => setPolicyName(e.target.value)}
                          disabled={Boolean(busy) || !caps.isOwner}
                          required
                        />
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-qpolicy-desc">Description</label>
                        <input
                          id="og-qpolicy-desc"
                          dir="auto"
                          value={policyDescription}
                          onChange={(e) => setPolicyDescription(e.target.value)}
                          placeholder="Project quality gate scope"
                          disabled={Boolean(busy) || !caps.isOwner}
                        />
                      </div>
                    </div>

                    <div
                      className="og-table-wrap og-policy-table-wrap og-scroll-box-sm"
                      tabIndex={0}
                      role="region"
                      aria-label="Quality policy rules"
                    >
                      <table className="og-table">
                        <thead>
                          <tr>
                            <th scope="col">Rule</th>
                            <th scope="col">Enabled</th>
                            <th scope="col">Severity</th>
                            <th scope="col">Threshold</th>
                          </tr>
                        </thead>
                        <tbody>
                          {policyRulesDraft.map((rule) => {
                            const def = ruleDefByKey.get(rule.ruleKey);
                            const lockedCore =
                              def?.configurable === false ||
                              (isStandardTier && CORE_SEMANTIC_RULES.has(rule.ruleKey));
                            const rowId = rule.ruleKey.replace(/[^A-Za-z0-9_-]/g, "-");
                            return (
                              <tr key={rule.ruleKey}>
                                <td data-label="Rule">
                                  <div><b>{def?.name || rule.ruleKey}</b></div>
                                  <div className="og-text-xs og-muted">{rule.ruleKey}</div>
                                </td>
                                <td data-label="Enabled">
                                  <label className="og-checkbox-target" htmlFor={`og-qrule-en-${rowId}`}>
                                    <span className="og-sr-only">Enable rule {def?.name || rule.ruleKey}</span>
                                    <input
                                      id={`og-qrule-en-${rowId}`}
                                      type="checkbox"
                                      aria-label={`Enable rule ${def?.name || rule.ruleKey}`}
                                      checked={rule.enabled}
                                      disabled={lockedCore || Boolean(busy) || !caps.isOwner}
                                      onChange={(e) => updateDraftRule(rule.ruleKey, { enabled: e.target.checked })}
                                    />
                                  </label>
                                </td>
                                <td data-label="Severity">
                                  <select
                                    id={`og-qrule-sev-${rowId}`}
                                    className="og-inline-select"
                                    aria-label={`Severity for ${def?.name || rule.ruleKey}`}
                                    value={rule.severity}
                                    disabled={lockedCore || Boolean(busy) || !caps.isOwner}
                                    onChange={(e) => updateDraftRule(rule.ruleKey, { severity: e.target.value })}
                                  >
                                    <option value="BLOCKER">BLOCKER</option>
                                    <option value="WARNING">WARNING</option>
                                    <option value="INFO">INFO</option>
                                  </select>
                                </td>
                                <td data-label="Threshold">
                                  <input
                                    id={`og-qrule-thr-${rowId}`}
                                    type="number"
                                    min={0}
                                    max={100000}
                                    aria-label={`Threshold for ${def?.name || rule.ruleKey}`}
                                    value={rule.threshold}
                                    disabled={lockedCore || Boolean(busy) || !caps.isOwner}
                                    onChange={(e) =>
                                      updateDraftRule(rule.ruleKey, { threshold: Math.max(0, Number(e.target.value) || 0) })
                                    }
                                  />
                                </td>
                              </tr>
                            );
                          })}
                        </tbody>
                      </table>
                    </div>

                    <div className="og-row-between">
                      <span className="og-text-xs og-muted">
                        {isStandardTier
                          ? "Core semantic gates (RDF.SYNTAX, OWL.CONSISTENCY, OWL.UNSATISFIABLE_CLASS, SHACL.CONFORMANCE) stay BLOCKER in STANDARD tier."
                          : "SOLO PRACTICE tier allows customizing non-syntax rule severities."}
                      </span>
                      <button type="submit" className="btn secondary sm" disabled={Boolean(busy) || !caps.isOwner}>
                        {busy === "save-policy" ? "Saving..." : "Save Quality Policy"}
                      </button>
                    </div>
                  </div>
                </form>

                <div className="og-stack-md">
                  <div className="og-subpanel">
                    <div className="og-row-between">
                      <span className="og-strong-label">
                        Policy Run Findings {latestQualityRun ? `(${latestFindings.length} finding(s) · ${latestQualityRun.status})` : ""}
                      </span>
                      <div className="og-row-wrap">
                        {repairableFindingIds.length > 0 ? (
                          <>
                            <button
                              type="button"
                              className="btn secondary sm"
                              disabled={Boolean(busy) || !caps.canModel}
                              onClick={() => void preflightAutomatedRepairs(repairableFindingIds)}
                            >
                              {busy === "preflight-repairs"
                                ? "Checking..."
                                : `Preflight Repairs (${repairableFindingIds.length})`}
                            </button>
                            <button
                              type="button"
                              className="btn primary sm"
                              disabled={Boolean(busy) || !caps.canModel}
                              onClick={() => void applyAutomatedRepairs(repairableFindingIds)}
                            >
                              {busy === "apply-repairs"
                                ? "Applying..."
                                : `Apply Automated Repairs (${repairableFindingIds.length})`}
                            </button>
                          </>
                        ) : null}
                        <button
                          type="button"
                          className="btn secondary sm"
                          disabled={Boolean(busy) || !(caps.canModel || caps.canReview)}
                          onClick={() => void runQualityPolicyGate()}
                        >
                          {busy === "quality-run" ? "Running..." : "Execute Policy Run"}
                        </button>
                      </div>
                    </div>

                    {repairConflictError ? (
                      <div className="og-callout og-callout-danger" role="alert">
                        <strong>Revision Conflict (HTTP 409)</strong>
                        <p className="og-text-sm">{repairConflictError}</p>
                        <div className="og-row-wrap">
                          <button
                            type="button"
                            className="btn secondary sm"
                            disabled={Boolean(busy)}
                            onClick={() => {
                              setRepairConflictError("");
                              setRepairPreflight(null);
                              void runQualityPolicyGate();
                            }}
                          >
                            Reload &amp; Re-run Quality Gate
                          </button>
                        </div>
                      </div>
                    ) : null}

                    {repairPreflight ? (
                      <div className={`og-callout ${repairPreflight.applicable ? "og-callout-info" : "og-callout-warn"}`}>
                        <strong>
                          Automated Repair Preflight: {repairPreflight.applicable ? "Applicable" : "Blocked"} ({repairPreflight.operations.length} operation(s))
                        </strong>
                        {repairPreflight.blockers.length > 0 ? (
                          <p className="og-text-xs">{repairPreflight.blockers.join(" · ")}</p>
                        ) : null}
                        {repairPreflight.warnings.length > 0 ? (
                          <p className="og-text-xs">{repairPreflight.warnings.join(" · ")}</p>
                        ) : null}
                      </div>
                    ) : null}

                    {!latestQualityRun ? (
                      <p className="empty">Click &quot;Execute Policy Run&quot; to evaluate all active policy rules and discover automated label repairs.</p>
                    ) : latestFindings.length === 0 ? (
                      <div className="og-callout og-callout-success">
                        <strong>0 findings across all enabled policy rules on revision {latestQualityRun.revision.slice(0, 17)}.</strong>
                      </div>
                    ) : (
                      <div
                        className="collab-list og-scroll-box-sm"
                        tabIndex={0}
                        role="region"
                        aria-label="Quality policy run findings"
                      >
                        {latestFindings.slice(0, 40).map((f) => (
                          <article key={f.id}>
                            <div className="og-row-between">
                              <span className="og-row-xs">
                                <b>{f.ruleKey}</b>
                                <span
                                  className={`og-metric-chip ${
                                    f.status === "WAIVED"
                                      ? "pass"
                                      : f.severity === "BLOCKER"
                                        ? "fail"
                                        : f.severity === "WARNING"
                                          ? "warn"
                                          : ""
                                  }`}
                                >
                                  {f.severity} · {f.status}
                                </span>
                                {f.repairKind ? <code>Repair: {f.repairKind}</code> : null}
                              </span>
                              {f.status === "OPEN" && caps.canModel ? (
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  aria-label={`Prefill waiver for ${f.ruleKey}`}
                                  onClick={() => {
                                    setWaiverRuleKey(f.ruleKey);
                                    setWaiverFingerprint(f.fingerprint);
                                  }}
                                >
                                  Prefill Waiver
                                </button>
                              ) : null}
                            </div>
                            {f.focusNode ? (
                              <p className="og-text-xs">
                                Focus: <code title={f.focusNode}>{compactIri(f.focusNode, project.baseIri)}</code>
                                {f.resultPath ? <> · Path: <code title={f.resultPath}>{compactIri(f.resultPath, project.baseIri)}</code></> : null}
                              </p>
                            ) : null}
                            <p>{f.message}</p>
                          </article>
                        ))}
                      </div>
                    )}
                  </div>

                  <div className="og-subpanel">
                    <span className="og-strong-label">Governed Rule Waivers ({waivers.length})</span>
                    <form onSubmit={(e) => void requestQualityWaiver(e)} className="og-stack-sm">
                      <fieldset className="og-fieldset-clean" disabled={Boolean(busy) || !caps.canModel}>
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="og-waiver-rule">Target Rule *</label>
                            <select
                              id="og-waiver-rule"
                              value={waiverRuleKey}
                              onChange={(e) => setWaiverRuleKey(e.target.value)}
                            >
                              {(ruleCatalog.length > 0
                                ? ruleCatalog.map((r) => ({ key: r.key, label: `${r.key} — ${r.name}` }))
                                : policyRulesDraft.map((r) => ({ key: r.ruleKey, label: r.ruleKey }))
                              ).map((opt) => (
                                <option key={opt.key} value={opt.key}>{opt.label}</option>
                              ))}
                            </select>
                          </div>
                          <div className="og-field">
                            <label htmlFor="og-waiver-fp">Finding Fingerprint (optional)</label>
                            <input
                              id="og-waiver-fp"
                              className="og-mono-editor"
                              value={waiverFingerprint}
                              onChange={(e) => setWaiverFingerprint(e.target.value)}
                              placeholder="Blank waives entire rule"
                            />
                          </div>
                        </div>
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="og-waiver-reason">Justification *</label>
                            <input
                              id="og-waiver-reason"
                              dir="auto"
                              value={waiverReason}
                              onChange={(e) => setWaiverReason(e.target.value)}
                              placeholder="Domain rationale for temporary exception"
                              required
                            />
                          </div>
                          <div className="og-field">
                            <label htmlFor="og-waiver-evidence">Evidence URI (optional)</label>
                            <input
                              id="og-waiver-evidence"
                              className="og-mono-editor"
                              value={waiverEvidenceUri}
                              onChange={(e) => setWaiverEvidenceUri(e.target.value)}
                              placeholder="https://..."
                            />
                          </div>
                        </div>
                        <div>
                          <button type="submit" className="btn secondary sm">
                            {busy === "request-waiver" ? "Submitting..." : "Request Quality Waiver"}
                          </button>
                        </div>
                      </fieldset>
                    </form>

                    {waivers.length > 0 ? (
                      <div className="og-stack-sm">
                        <div className="og-field">
                          <label htmlFor="og-waiver-decision-reason">Reviewer Decision Rationale</label>
                          <input
                            id="og-waiver-decision-reason"
                            dir="auto"
                            value={waiverDecisionReason}
                            onChange={(e) => setWaiverDecisionReason(e.target.value)}
                            disabled={!caps.canReview}
                          />
                        </div>
                        <div
                          className="collab-list og-scroll-box-sm"
                          tabIndex={0}
                          role="region"
                          aria-label="Governed quality rule waivers"
                        >
                          {waivers.map((w) => {
                            const isPending = w.status === "PENDING";
                            const selfRequested = w.requestedBy === activeIdentity.actorId;
                            return (
                              <article key={w.id}>
                                <div className="og-row-between">
                                  <span className="og-row-xs">
                                    <b>{w.ruleKey}</b>
                                    <span
                                      className={`og-metric-chip ${
                                        w.status === "APPROVED" ? "pass" : w.status === "REJECTED" ? "fail" : "warn"
                                      }`}
                                    >
                                      {w.status}
                                    </span>
                                  </span>
                                  {isPending ? (
                                    <div className="og-row-xs">
                                      <button
                                        type="button"
                                        className="btn primary sm"
                                        aria-label={`Approve waiver for ${w.ruleKey}`}
                                        disabled={Boolean(busy) || !caps.canReview || selfRequested}
                                        onClick={() => void decideQualityWaiver(w.id, "APPROVED")}
                                      >
                                        Approve
                                      </button>
                                      <button
                                        type="button"
                                        className="btn secondary sm"
                                        aria-label={`Reject waiver for ${w.ruleKey}`}
                                        disabled={Boolean(busy) || !caps.canReview || selfRequested}
                                        onClick={() => void decideQualityWaiver(w.id, "REJECTED")}
                                      >
                                        Reject
                                      </button>
                                    </div>
                                  ) : null}
                                </div>
                                <p>{w.reason}</p>
                                {isPending && selfRequested ? (
                                  <span className="og-sod-badge">
                                    Requires independent REVIEWER — requester cannot decide their own waiver.
                                  </span>
                                ) : null}
                                <footer>
                                  <span>Requested by {w.requestedBy}</span>
                                  <span>{w.decidedBy ? `Decided by ${w.decidedBy}` : w.findingFingerprint ? `fp:${w.findingFingerprint.slice(0, 12)}` : "Rule-wide"}</span>
                                </footer>
                              </article>
                            );
                          })}
                        </div>
                      </div>
                    ) : null}
                  </div>
                </div>
              </div>
            </section>
          </>
        )}
      </div>
    </ProductShell>
  );
}
