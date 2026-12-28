// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { ChangeEvent, FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  compactIri,
  humanizeEnum,
  localIdentity,
  localizedDiagnostic,
  platformApi,
  platformFetch,
  projectCapabilities,
  withProjectContext,
} from "./lib/platform-api";
import { useWorkspaceContextVersion } from "./lib/use-workspace-context-version";
import {
  ActiveWorkspaceContext,
  loadActiveWorkspaceContext,
  notifyWorkspaceContextChanged,
  rememberProjectId,
} from "./lib/workspace-context";
import { ProductShell } from "./product-shell";
import { FilePicker } from "./components/file-picker";

type Health = { status: string; service: string };

type ComponentHealth = {
  status: string;
  critical?: boolean;
  detail?: string;
  metrics?: Record<string, number>;
};

type ReadinessProbe = {
  status: string;
  checkedAt?: string;
  components?: {
    postgresql?: ComponentHealth;
    tdb2?: ComponentHealth;
    releaseStorage?: ComponentHealth;
    jvm?: ComponentHealth;
    storageReconciliation?: ComponentHealth;
  };
};

type ReconciliationRecord = {
  id?: string;
  status: string;
  projectCount?: number;
  missingTdbRevisionCount?: number;
  releaseCount?: number;
  invalidReleaseCount?: number;
  orphanReleaseArtifactCount?: number;
  namedGraphCount?: number;
  orphanTdbGraphCount?: number;
  issues?: string[];
  startedAt?: string;
  completedAt?: string;
};

type DraftSummary = {
  projectId: string;
  revision: string;
  ontologyStatementCount: number;
  shapeStatementCount: number;
  governanceTier?: string;
  roles?: string[];
};

type ImportConflict = {
  subject: string;
  predicate: string;
  currentValues?: string[];
  incomingValues?: string[];
};

type ImportIssue = {
  layer?: string;
  severity?: string;
  focusNode?: string;
  resultPath?: string;
  message?: string;
};

type ImportPreflight = {
  valid: boolean;
  parsedStatementCount: number;
  ontologyStatementCount: number;
  shapeStatementCount: number;
  newStatementCount: number;
  duplicateStatementCount?: number;
  conflictCount: number;
  conflicts?: ImportConflict[];
  owlConsistent?: boolean;
  owlCoherent?: boolean;
  shaclConforms?: boolean;
  shaclViolationCount?: number;
  warnings?: string[];
  owlDiagnostics?: string[];
  issues?: ImportIssue[];
  error?: string | null;
  line?: number | null;
  column?: number | null;
};

type ImportRejectionDetail = {
  title: string;
  summary: string;
  issues: ImportIssue[];
  diagnostics: string[];
  isConflict?: boolean;
};

type ProjectMember = {
  projectId: string;
  actorId: string;
  displayName?: string | null;
  roles: string[];
  addedBy?: string;
  createdAt?: string;
};

const ASSIGNABLE_ROLES = ["REVIEWER", "MODELER", "PUBLISHER", "OPERATOR", "VIEWER"] as const;

const PIPELINE_STAGES = [
  {
    step: "01",
    title: "Workspace & Quickstart",
    href: "/",
    summary:
      "Create a unified workspace (binding OWL Project + Competency Questions + Runtime Solution), manage collaborator roles, or import standard W3C RDF/OWL/SHACL files.",
  },
  {
    step: "02",
    title: "Ontology Studio & Bi-Temporal Timeline",
    href: "/ontology",
    summary:
      "Author OWL 2 classes, properties, individuals, and SHACL shapes; run preflight conflict checks, deterministic TBox graph analytics, and bi-temporal ABox state-at time travel.",
  },
  {
    step: "03",
    title: "Document Evidence & PROV-O Extraction",
    href: "/documents",
    summary:
      "Upload PDF, DOCX, HTML, Markdown, or text documents, parse traceable blocks, extract non-writing candidates, deduplicate with PROV-O provenance, and apply atomically.",
  },
  {
    step: "04",
    title: "Data Sources, Mappings & Materialization",
    href: "/data-sources",
    summary:
      "Register governed data sources, discover schemas, author semantic mappings, materialize ABox instances into Apache Jena TDB2, and query with SPARQL 1.1.",
  },
  {
    step: "05",
    title: "Quality Gate, Reviews & Ontology Releases",
    href: "/quality",
    summary:
      "Run RDF syntax, OWL 2 EL (ELK), and SHACL verification alongside Competency Question (CQ) tests, approve revisions, and publish SHA-256 verified Ontology Packages.",
  },
  {
    step: "06",
    title: "Read-Only SPARQL, Tools & MCP Runtime",
    href: "/runtime",
    summary:
      "Publish parameterized read-only query templates with role/column masking, connect external or local LLM endpoints, and expose frozen tools over MCP.",
  },
];

function inferFormat(filename: string): string {
  const lower = filename.toLowerCase();
  if (lower.endsWith(".jsonld") || lower.endsWith(".json")) return "JSON_LD";
  if (lower.endsWith(".rdf") || lower.endsWith(".owl") || lower.endsWith(".xml")) return "RDF_XML";
  if (lower.endsWith(".nt")) return "N_TRIPLES";
  return "TURTLE";
}

function formatStorageBytes(bytes?: number): string {
  if (typeof bytes !== "number" || !Number.isFinite(bytes) || bytes < 0) return "—";
  const gib = bytes / (1024 * 1024 * 1024);
  if (gib >= 1) return `${gib.toFixed(1)} GiB free`;
  const mib = bytes / (1024 * 1024);
  return `${mib.toFixed(0)} MiB free`;
}

function formatUptime(seconds?: number): string {
  if (typeof seconds !== "number" || !Number.isFinite(seconds) || seconds < 0) return "";
  const total = Math.floor(seconds);
  if (total >= 86400) {
    return `${Math.floor(total / 86400)}d ${Math.floor((total % 86400) / 3600)}h`;
  }
  if (total >= 3600) {
    return `${Math.floor(total / 3600)}h ${Math.floor((total % 3600) / 60)}m`;
  }
  if (total >= 60) {
    return `${Math.floor(total / 60)}m ${total % 60}s`;
  }
  return `${total}s`;
}

export function WorkspaceOverview() {
  const router = useRouter();
  const [health, setHealth] = useState<Health | null>(null);
  const [readiness, setReadiness] = useState<ReadinessProbe | null>(null);
  const [telemetryLoaded, setTelemetryLoaded] = useState(false);
  const [telemetryError, setTelemetryError] = useState("");
  const [reconciliations, setReconciliations] = useState<ReconciliationRecord[]>([]);
  const [ctx, setCtx] = useState<ActiveWorkspaceContext>({
    projects: [],
    solutions: [],
    project: null,
    solution: null,
  });
  const [draft, setDraft] = useState<DraftSummary | null>(null);
  const [members, setMembers] = useState<ProjectMember[]>([]);
  const [confirmRemoveActorId, setConfirmRemoveActorId] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [importNotice, setImportNotice] = useState("");
  const [importRejection, setImportRejection] = useState<ImportRejectionDetail | null>(null);

  // Workspace list search & expansion
  const [workspaceQuery, setWorkspaceQuery] = useState("");
  const [showAllWorkspaces, setShowAllWorkspaces] = useState(false);

  // Unified Workspace (Solution + Project) creation form
  const [wsName, setWsName] = useState("");
  const [wsSummary, setWsSummary] = useState("");
  const [wsGoal, setWsGoal] = useState("");
  const [wsBaseIri, setWsBaseIri] = useState("https://example.org/ontology#");
  const [wsLanguage, setWsLanguage] = useState("en");
  const [wsTier, setWsTier] = useState<"PRACTICE" | "STANDARD">("PRACTICE");
  const [wsCqQuestion, setWsCqQuestion] = useState("");
  const [wsCqCriteria, setWsCqCriteria] = useState("");

  // Workspace Member management form
  const [memberActorId, setMemberActorId] = useState("urn:user:local-reviewer");
  const [memberDisplayName, setMemberDisplayName] = useState("Local Reviewer");
  const [memberRole, setMemberRole] = useState<string>("REVIEWER");

  // Standard RDF / OWL file import state
  const [importFormat, setImportFormat] = useState("TURTLE");
  const [importContent, setImportContent] = useState("");
  const [importFileName, setImportFileName] = useState("");
  const [importPickerResetKey, setImportPickerResetKey] = useState(0);
  const [importPreflight, setImportPreflight] = useState<ImportPreflight | null>(null);
  const [conflictPolicy, setConflictPolicy] = useState("MERGE");
  const [enforceImportGate, setEnforceImportGate] = useState(true);
  const lastProjectIdRef = useRef<string>("");
  const canOperateRef = useRef<boolean>(false);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  const pollTelemetry = useCallback(async (canOperateOverride?: boolean) => {
    const canOp = canOperateOverride ?? canOperateRef.current;
    let readyFailed = false;
    const readyProbe = await platformFetch("/health/ready", { cache: "no-store" })
      .then(async (res) => {
        const body = (await res.json().catch(() => null)) as ReadinessProbe | null;
        if (!body || typeof body.status !== "string") {
          readyFailed = true;
          return null;
        }
        return body;
      })
      .catch(() => {
        readyFailed = true;
        return null;
      });
    const reconList = canOp
      ? await platformFetch("/health/storage-reconciliations", { cache: "no-store" })
          .then(async (res) => {
            if (!res.ok) return [] as ReconciliationRecord[];
            const data = (await res.json().catch(() => [])) as unknown;
            return Array.isArray(data) ? (data as ReconciliationRecord[]) : [];
          })
          .catch(() => [] as ReconciliationRecord[])
      : ([] as ReconciliationRecord[]);
    setTelemetryLoaded(true);
    if (readyProbe) {
      setReadiness(readyProbe);
      setTelemetryError("");
    } else {
      setReadiness(null);
      setTelemetryError(
        readyFailed
          ? "Readiness telemetry (/health/ready) is unavailable. Check API connectivity and storage health."
          : "Readiness telemetry returned an unexpected payload.",
      );
    }
    setReconciliations(reconList);
  }, []);

  async function runStorageReconciliation() {
    setBusy("reconcile");
    setError("");
    setNotice("");
    try {
      const created = await platformApi<ReconciliationRecord>("/health/storage-reconciliations", {
        method: "POST",
      });
      setReconciliations((prev) => [created, ...prev.filter((r) => r.id !== created.id)]);
      const issueCount = created.issues?.length ?? 0;
      setNotice(
        `Dual-store reconciliation completed (${created.status}): ${created.missingTdbRevisionCount ?? 0} missing TDB · ${created.orphanTdbGraphCount ?? 0} orphan TDB graph(s) · ${issueCount} issue(s).`,
      );
      await pollTelemetry(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to run storage reconciliation.");
    } finally {
      setBusy("");
    }
  }

  const refresh = useCallback(async () => {
    setLoading(true);
    setError("");
    try {
      const [h, loaded] = await Promise.all([
        platformApi<Health>("/health"),
        loadActiveWorkspaceContext(),
      ]);
      setHealth(h);
      setCtx(loaded);
      const nextProjectId = loaded.project?.id || "";
      if (lastProjectIdRef.current && lastProjectIdRef.current !== nextProjectId) {
        setNotice("");
        setError("");
        setWorkspaceQuery("");
        setShowAllWorkspaces(false);
        setImportFormat("TURTLE");
        setConflictPolicy("MERGE");
        setEnforceImportGate(true);
        setImportContent("");
        setImportFileName("");
        setImportPreflight(null);
        setImportNotice("");
        setImportRejection(null);
        setImportPickerResetKey((k) => k + 1);
        setMemberActorId("urn:user:local-reviewer");
        setMemberDisplayName("Local Reviewer");
        setMemberRole("REVIEWER");
        setConfirmRemoveActorId("");
      }
      lastProjectIdRef.current = nextProjectId;
      let resolvedRoles = loaded.project?.roles;
      if (loaded.project) {
        const pid = encodeURIComponent(loaded.project.id);
        const [d, m] = await Promise.all([
          platformApi<DraftSummary>(`/projects/${pid}/draft`),
          platformApi<ProjectMember[]>(`/projects/${pid}/members`).catch(() => []),
        ]);
        setDraft(d);
        setMembers(m);
        resolvedRoles = d.roles ?? resolvedRoles;
      } else {
        setDraft(null);
        setMembers([]);
      }
      const resolvedCaps = projectCapabilities(resolvedRoles);
      const canOp = resolvedCaps.loaded && resolvedCaps.canOperate;
      canOperateRef.current = canOp;
      await pollTelemetry(canOp);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Unable to connect to OntoGate API.");
      await pollTelemetry(false);
    } finally {
      setLoading(false);
    }
  }, [pollTelemetry]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setConfirmRemoveActorId("");
      void refresh();
    });
    return () => {
      active = false;
    };
  }, [refresh, contextVersion]);

  useEffect(() => {
    if (typeof window === "undefined") return;
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") {
        void pollTelemetry();
      }
    }, 30_000);
    return () => window.clearInterval(timer);
  }, [pollTelemetry]);

  async function createWorkspace(openStudio: boolean) {
    if (!wsName.trim() || !wsBaseIri.trim() || !wsGoal.trim() || !wsCqQuestion.trim()) {
      setError("Please fill in Workspace Name, Goal, Base Namespace IRI, and at least one Competency Question.");
      return;
    }
    setBusy(openStudio ? "create" : "create-stay");
    setError("");
    setNotice("");
    setImportNotice("");
    try {
      const created = await platformApi<{ solution: { id: string; ontologyProjectId: string; name: string } }>("/solutions", {
        method: "POST",
        body: JSON.stringify({
          name: wsName.trim(),
          summary: wsSummary.trim() || wsGoal.trim(),
          businessGoal: wsGoal.trim(),
          category: "Research",
          targetUsers: "Ontology Engineers & Researchers",
          baseIri: wsBaseIri.trim(),
          defaultLanguage: wsLanguage,
          governanceTier: wsTier,
          capabilityQuestions: [
            {
              question: wsCqQuestion.trim(),
              acceptanceCriteria: wsCqCriteria.trim() || "Verifiable via SPARQL 1.1 and SHACL quality gate.",
            },
          ],
        }),
      });
      const projectId = created.solution.ontologyProjectId;
      rememberProjectId(projectId);
      if (!openStudio) {
        router.replace(withProjectContext("/", projectId), { scroll: false });
      }
      notifyWorkspaceContextChanged({ projectId });
      setWsName("");
      setWsSummary("");
      setWsGoal("");
      setWsCqQuestion("");
      setWsCqCriteria("");
      await refresh();
      if (openStudio) {
        router.push(withProjectContext("/ontology", projectId));
      } else {
        setNotice(`Created governed workspace "${created.solution.name}" (tier: ${humanizeEnum(wsTier)}). Choose an RDF/OWL/SHACL file on the right to import.`);
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to create governed workspace.");
    } finally {
      setBusy("");
    }
  }

  async function handleCreateWorkspace(event: FormEvent) {
    event.preventDefault();
    await createWorkspace(true);
  }

  async function upsertMember(targetActorId: string, targetDisplayName: string, role: string) {
    if (!ctx.project || !targetActorId.trim()) return;
    setBusy("member");
    setError("");
    setNotice("");
    try {
      const pid = encodeURIComponent(ctx.project.id);
      const normalizedActor = targetActorId.trim();
      const existing = members.find((m) => m.actorId === normalizedActor);
      const mergedRoles = Array.from(new Set([...(existing?.roles ?? []), role]));
      if (existing) {
        await platformApi(`/projects/${pid}/members/${encodeURIComponent(normalizedActor)}`, {
          method: "PATCH",
          body: JSON.stringify({
            displayName: targetDisplayName.trim() || existing.displayName || normalizedActor,
            roles: mergedRoles,
          }),
        });
      } else {
        await platformApi(`/projects/${pid}/members`, {
          method: "POST",
          body: JSON.stringify({
            actorId: normalizedActor,
            displayName: targetDisplayName.trim() || normalizedActor,
            roles: [role],
          }),
        });
      }
      setNotice(`Granted ${role} access to ${targetDisplayName.trim() || normalizedActor} on "${ctx.project.name}".`);
      notifyWorkspaceContextChanged({ projectId: ctx.project.id });
      await refresh();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to update workspace member.");
    } finally {
      setBusy("");
    }
  }

  async function handleMemberSubmit(event: FormEvent) {
    event.preventDefault();
    await upsertMember(memberActorId, memberDisplayName, memberRole);
  }

  async function removeMember(actorId: string) {
    if (!ctx.project) return;
    setBusy(`rm-${actorId}`);
    setError("");
    setNotice("");
    try {
      await platformApi(
        `/projects/${encodeURIComponent(ctx.project.id)}/members/${encodeURIComponent(actorId)}`,
        { method: "DELETE" },
      );
      setConfirmRemoveActorId("");
      setNotice(`Removed ${actorId} from workspace "${ctx.project.name}".`);
      notifyWorkspaceContextChanged({ projectId: ctx.project.id });
      await refresh();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to remove workspace member.");
    } finally {
      setBusy("");
    }
  }

  function handleFileSelected(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    if (!file) return;
    setImportFileName(file.name);
    setImportFormat(inferFormat(file.name));
    setImportPreflight(null);
    setImportNotice("");
    setImportRejection(null);
    const reader = new FileReader();
    reader.onload = () => setImportContent(typeof reader.result === "string" ? reader.result : "");
    reader.readAsText(file, "utf-8");
  }

  async function handleImportPreflight() {
    if (!ctx.project || !draft || !importContent.trim()) return;
    setBusy("preflight");
    setError("");
    setImportNotice("");
    setImportRejection(null);
    try {
      const res = await platformApi<ImportPreflight>(
        `/projects/${encodeURIComponent(ctx.project.id)}/imports/preflight`,
        {
          method: "POST",
          body: JSON.stringify({
            format: importFormat,
            content: importContent,
            baseRevision: draft.revision,
            conflictPolicy,
          }),
        },
      );
      setImportPreflight(res);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Import preflight failed.");
    } finally {
      setBusy("");
    }
  }

  async function handleImportApply() {
    if (!ctx.project || !draft || !importContent.trim()) return;
    setBusy("import");
    setError("");
    setNotice("");
    setImportNotice("");
    setImportRejection(null);
    try {
      const response = await platformFetch(
        `/projects/${encodeURIComponent(ctx.project.id)}/imports?enforceGate=${enforceImportGate}`,
        {
          method: "POST",
          body: JSON.stringify({
            format: importFormat,
            content: importContent,
            baseRevision: draft.revision,
            conflictPolicy,
          }),
        },
      );
      if (!response.ok) {
        const problem = (await response.json().catch(() => ({}))) as {
          detail?: string;
          title?: string;
          issues?: ImportIssue[];
          violations?: string[];
          owlDiagnostics?: string[];
        };
        const rawSummary = problem.detail || problem.title || `Import rejected (HTTP ${response.status})`;
        const formatted = localizedDiagnostic(rawSummary, rawSummary, response.status);
        const isConflict = response.status === 409;
        if (isConflict) {
          setImportPreflight(null);
        }
        setImportRejection({
          title:
            isConflict
              ? "Base Revision Conflict (409)"
              : problem.issues?.length || problem.owlDiagnostics?.length || problem.violations?.length
                ? "OWL 2 EL / SHACL Gate Rejection"
                : problem.title || `RDF Import Rejected (HTTP ${response.status})`,
          summary: formatted,
          issues: Array.isArray(problem.issues) ? problem.issues : [],
          diagnostics: [
            ...(Array.isArray(problem.owlDiagnostics) ? problem.owlDiagnostics : []),
            ...(Array.isArray(problem.violations) ? problem.violations : []),
          ],
          isConflict,
        });
        return;
      }
      const res = (await response.json()) as { revision: string; addedStatementCount: number };
      const msg = `Imported ${res.addedStatementCount} RDF statements into "${ctx.project.name}" (${res.revision.slice(0, 17)}).`;
      setImportNotice(msg);
      setImportPreflight(null);
      setImportContent("");
      setImportFileName("");
      setImportPickerResetKey((k) => k + 1);
      notifyWorkspaceContextChanged({ projectId: ctx.project.id });
      await refresh();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Import failed.");
    } finally {
      setBusy("");
    }
  }

  const activeId = ctx.project?.id ?? "";
  const caps = projectCapabilities(draft?.roles ?? ctx.project?.roles);
  const currentActorId = localIdentity().actorId;
  const canManageMembers = Boolean(
    draft?.roles?.includes("OWNER") ||
      members.some((m) => m.actorId === currentActorId && m.roles.includes("OWNER")),
  );
  const hasLocalReviewer = members.some(
    (m) => m.actorId === "urn:user:local-reviewer" && m.roles.includes("REVIEWER"),
  );
  const hasBlockingImportPreflightViolations = Boolean(
    importPreflight &&
      (importPreflight.owlConsistent === false ||
        importPreflight.owlCoherent === false ||
        importPreflight.shaclConforms === false ||
        (importPreflight.shaclViolationCount ?? 0) > 0 ||
        (importPreflight.owlDiagnostics?.length ?? 0) > 0 ||
        (importPreflight.issues?.length ?? 0) > 0 ||
        (importPreflight.conflicts ?? []).some(
          (c) =>
            c.predicate === "OWL_2_EL_CONSISTENCY" ||
            c.predicate === "OWL_2_EL_COHERENCY" ||
            c.predicate === "SHACL_CONFORMANCE" ||
            (c.currentValues ?? []).some((v) => v === "CONSISTENT" || v === "COHERENT" || v === "CONFORMS"),
        )),
  );
  const commitImportBlockedByGate = enforceImportGate && hasBlockingImportPreflightViolations;

  const filteredProjects = useMemo(() => {
    const q = workspaceQuery.trim().toLowerCase();
    if (!q) return ctx.projects;
    return ctx.projects.filter(
      (p) =>
        p.name.toLowerCase().includes(q) ||
        p.baseIri.toLowerCase().includes(q) ||
        (p.governanceTier || "").toLowerCase().includes(q),
    );
  }, [ctx.projects, workspaceQuery]);

  const visibleProjects = showAllWorkspaces ? filteredProjects : filteredProjects.slice(0, 6);

  const pgHealth = readiness?.components?.postgresql;
  const tdbHealth = readiness?.components?.tdb2;
  const storageHealth = readiness?.components?.releaseStorage;
  const jvmHealth = readiness?.components?.jvm;
  const reconFromReady = readiness?.components?.storageReconciliation;
  const latestRecon = reconciliations[0] ?? null;
  const reconStatus =
    latestRecon?.status ||
    reconFromReady?.status ||
    (telemetryLoaded ? "UNAVAILABLE" : "CHECKING");
  const reconConsistent = reconStatus === "CONSISTENT" || reconStatus === "UP";
  const missingTdb = latestRecon?.missingTdbRevisionCount ?? reconFromReady?.metrics?.missingTdbRevisionCount ?? 0;
  const orphanTdbGraphs = latestRecon?.orphanTdbGraphCount ?? reconFromReady?.metrics?.orphanTdbGraphCount ?? 0;
  const invalidReleases = latestRecon?.invalidReleaseCount ?? reconFromReady?.metrics?.invalidReleaseCount ?? 0;
  const orphanReleases = latestRecon?.orphanReleaseArtifactCount ?? reconFromReady?.metrics?.orphanReleaseArtifactCount ?? 0;
  const reconProjectCount = latestRecon?.projectCount ?? reconFromReady?.metrics?.projectCount;
  const reconIssues = latestRecon?.issues ?? [];

  return (
    <ProductShell active="workspace" title="Workspace & Pipeline Overview">
      <div className="og-page">
        <section className="collab-card full">
          <div className="og-row-between">
            <div className="og-stack-xs">
              <h2>OntoGate Governed Ontology Engineering Workbench</h2>
              <p className="og-text-base og-secondary-ink">
                Create a unified workspace (binding OWL Project + Competency Questions + Runtime Solution) or import any W3C RDF/OWL/SHACL file to run the full 6-stage engineering loop.
              </p>
            </div>
            <div className="og-row-wrap">
              <span className={`og-metric-chip ${health?.status === "ok" ? "pass" : loading ? "" : "fail"}`}>
                API: {health?.status === "ok" ? "Healthy" : loading ? "Checking..." : "Offline"}
              </span>
              <span className="og-metric-chip">
                Workspaces: {ctx.projects.length}
              </span>
              {draft ? (
                <span className="og-role-chip">
                  Active Triples: {draft.ontologyStatementCount} OWL · {draft.shapeStatementCount} SHACL
                </span>
              ) : null}
            </div>
          </div>

          {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
          {notice ? <div className="alert success" role="status">{notice}</div> : null}
        </section>

        <section className="collab-card full">
          <header>
            <div><span className="step">OP</span><h2>Operational Readiness &amp; Dual-Store Reconciliation</h2></div>
            <div className="og-row-wrap">
              <span className={`og-metric-chip ${readiness?.status === "READY" ? "pass" : telemetryLoaded ? "fail" : ""}`}>
                Readiness: {readiness?.status || (telemetryLoaded ? "UNAVAILABLE" : "CHECKING")}
              </span>
              <small>Live PostgreSQL 17, Apache Jena TDB2, Release Storage, and JVM telemetry</small>
              {caps.loaded && caps.canOperate ? (
                <button
                  type="button"
                  className="btn secondary sm"
                  disabled={Boolean(busy)}
                  onClick={() => void runStorageReconciliation()}
                >
                  {busy === "reconcile" ? "Reconciling..." : "Run Reconciliation"}
                </button>
              ) : null}
              <button
                type="button"
                className="btn secondary sm"
                disabled={Boolean(busy)}
                onClick={() => void pollTelemetry(caps.loaded && caps.canOperate)}
              >
                Refresh Telemetry
              </button>
            </div>
          </header>
          {telemetryError ? (
            <div className="og-callout og-callout-danger" role="alert">
              <strong>Readiness Telemetry Unavailable</strong>
              <span>{telemetryError}</span>
            </div>
          ) : null}
          <div className="collab-kpis og-kpis-5">
            <article>
              <span>PostgreSQL 17</span>
              <b>{pgHealth?.status || (telemetryLoaded ? "UNAVAILABLE" : "CHECKING")}</b>
              <small>
                {(() => {
                  const parts: string[] = [];
                  if (typeof pgHealth?.metrics?.activeConnections === "number" && typeof pgHealth?.metrics?.maxPoolSize === "number") {
                    const idleText = typeof pgHealth.metrics.idleConnections === "number"
                      ? ` (${pgHealth.metrics.idleConnections} idle)`
                      : "";
                    parts.push(`Hikari ${pgHealth.metrics.activeConnections}/${pgHealth.metrics.maxPoolSize} active${idleText}`);
                  }
                  if (typeof pgHealth?.metrics?.schemaVersion === "number") {
                    const mig = typeof pgHealth.metrics.appliedMigrations === "number"
                      ? ` (${pgHealth.metrics.appliedMigrations} migrations)`
                      : "";
                    parts.push(`Flyway V${pgHealth.metrics.schemaVersion}${mig}`);
                  } else if (typeof pgHealth?.metrics?.appliedMigrations === "number") {
                    parts.push(`Flyway ${pgHealth.metrics.appliedMigrations} migrations`);
                  }
                  return parts.length > 0
                    ? parts.join(" · ")
                    : pgHealth?.detail || (telemetryLoaded ? "Telemetry unavailable" : "Probing metadata store...");
                })()}
              </small>
            </article>
            <article>
              <span>Apache Jena TDB2</span>
              <b>{tdbHealth?.status || (telemetryLoaded ? "UNAVAILABLE" : "CHECKING")}</b>
              <small>
                {typeof tdbHealth?.metrics?.namedGraphCount === "number"
                  ? `${tdbHealth.metrics.namedGraphCount} named RDF graph(s)`
                  : tdbHealth?.detail || (telemetryLoaded ? "Telemetry unavailable" : "Probing quad dataset...")}
              </small>
            </article>
            <article>
              <span>Release Storage</span>
              <b>{storageHealth ? formatStorageBytes(storageHealth.metrics?.usableBytes) : telemetryLoaded ? "UNAVAILABLE" : "CHECKING"}</b>
              <small>
                {storageHealth?.status === "UP"
                  ? `Writable (${formatStorageBytes(storageHealth?.metrics?.minimumRequiredBytes).replace(" free", " min")})`
                  : storageHealth?.detail || (telemetryLoaded ? "Telemetry unavailable" : "Probing package store...")}
              </small>
            </article>
            <article>
              <span>Dual-Store Reconciliation</span>
              <b>{reconConsistent ? "CONSISTENT" : reconStatus}</b>
              <small>
                {latestRecon || reconProjectCount !== undefined
                  ? `${typeof reconProjectCount === "number" ? `${reconProjectCount} workspace(s) · ` : ""}${missingTdb} missing TDB · ${orphanTdbGraphs} orphan TDB · ${invalidReleases + orphanReleases} release drift`
                  : reconFromReady?.detail || (telemetryLoaded ? "Telemetry unavailable" : "Probing reconciliation status...")}
              </small>
            </article>
            <article>
              <span>JVM &amp; Prometheus</span>
              <b>{jvmHealth?.status || (telemetryLoaded ? "UNAVAILABLE" : "CHECKING")}</b>
              <small>
                {(() => {
                  const parts: string[] = [];
                  const usedHeap = jvmHealth?.metrics?.usedHeapMiB;
                  const maxHeap = jvmHealth?.metrics?.maxHeapMiB;
                  const cpus = jvmHealth?.metrics?.availableProcessors;
                  const uptime = formatUptime(jvmHealth?.metrics?.uptimeSeconds);
                  if (typeof usedHeap === "number" && typeof maxHeap === "number") {
                    parts.push(`${usedHeap}/${maxHeap} MiB heap`);
                  } else if (typeof maxHeap === "number") {
                    parts.push(`${maxHeap} MiB max heap`);
                  }
                  if (typeof cpus === "number") {
                    parts.push(`${cpus} vCPU`);
                  }
                  if (uptime) {
                    parts.push(`up ${uptime}`);
                  }
                  if (parts.length > 0 || jvmHealth?.status === "UP") {
                    parts.push(`:${jvmHealth?.metrics?.prometheusPort ?? 9091}/actuator/prometheus`);
                  }
                  return parts.length > 0
                    ? parts.join(" · ")
                    : jvmHealth?.detail || (telemetryLoaded ? "Telemetry unavailable" : "Probing JVM runtime...");
                })()}
              </small>
            </article>
          </div>
          {reconIssues.length > 0 ? (
            <div className="og-callout og-callout-warn" role="alert">
              <strong>Storage Reconciliation Issues ({reconIssues.length})</strong>
              <ul className="og-list-compact">
                {reconIssues.slice(0, 8).map((issue, idx) => (
                  <li key={`recon-issue-${idx}`}>{issue}</li>
                ))}
              </ul>
            </div>
          ) : null}
        </section>

        <div className="collab-grid">
          <section className="collab-card">
            <header>
              <div><span className="step">01</span><h2>Create Governed Workspace</h2></div>
              <small>OWL Project + CQ Suite + Runtime Solution</small>
            </header>
            <p className="og-text-sm og-secondary-ink">
              Atomically creates an OWL/SHACL Project linked to a Solution context so all 6 stages (Studio, Documents, Materialization, Quality/CQ Gate, Releases, and MCP Runtime) operate on the same workspace.
            </p>
            <form onSubmit={(e) => void handleCreateWorkspace(e)} className="og-stack-md">
              <div className="og-field">
                <label htmlFor="og-ws-name">Workspace Name *</label>
                <input
                  id="og-ws-name"
                  dir="auto"
                  value={wsName}
                  onChange={(e) => setWsName(e.target.value)}
                  placeholder="e.g. Biomedical Device Ontology"
                  required
                />
              </div>
              <div className="og-field">
                <label htmlFor="og-ws-goal">Research / Domain Goal *</label>
                <input
                  id="og-ws-goal"
                  dir="auto"
                  value={wsGoal}
                  onChange={(e) => setWsGoal(e.target.value)}
                  placeholder="e.g. Track component lineage and regulatory compliance"
                  required
                />
              </div>
              <div className="og-field">
                <label htmlFor="og-ws-base-iri">Base Namespace IRI *</label>
                <input
                  id="og-ws-base-iri"
                  className="og-mono-editor"
                  value={wsBaseIri}
                  onChange={(e) => setWsBaseIri(e.target.value)}
                  placeholder="https://example.org/domain#"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  required
                />
              </div>
              <div className="og-grid-2">
                <div className="og-field">
                  <label htmlFor="og-ws-lang">Default Language (@lang)</label>
                  <select
                    id="og-ws-lang"
                    value={wsLanguage}
                    onChange={(e) => setWsLanguage(e.target.value)}
                  >
                    <option value="en">English (en)</option>
                    <option value="zh-CN">Chinese Simplified (zh-CN)</option>
                  </select>
                </div>
                <div className="og-field">
                  <label htmlFor="og-ws-tier">Governance Tier</label>
                  <select
                    id="og-ws-tier"
                    value={wsTier}
                    onChange={(e) => setWsTier(e.target.value as "PRACTICE" | "STANDARD")}
                  >
                    <option value="PRACTICE">Solo Practice (Single Researcher)</option>
                    <option value="STANDARD">Standard (Two-Person SoD)</option>
                  </select>
                </div>
              </div>
              <div className="og-field">
                <label htmlFor="og-ws-cq">Initial Competency Question (CQ) *</label>
                <input
                  id="og-ws-cq"
                  dir="auto"
                  value={wsCqQuestion}
                  onChange={(e) => setWsCqQuestion(e.target.value)}
                  placeholder="e.g. Which components are governed by a specific standard?"
                  required
                />
              </div>
              <div className="og-field">
                <label htmlFor="og-ws-cq-criteria">CQ Acceptance Criteria</label>
                <input
                  id="og-ws-cq-criteria"
                  dir="auto"
                  value={wsCqCriteria}
                  onChange={(e) => setWsCqCriteria(e.target.value)}
                  placeholder="e.g. SPARQL 1.1 query returns deterministic evidence rows"
                />
              </div>
              <div className="og-row-wrap">
                <button type="submit" className="btn primary og-flex-1" disabled={Boolean(busy)}>
                  {busy === "create" ? "Creating Workspace..." : "Create & Open Ontology Studio"}
                </button>
                <button
                  type="button"
                  className="btn secondary og-flex-1"
                  disabled={Boolean(busy)}
                  onClick={() => void createWorkspace(false)}
                >
                  {busy === "create-stay" ? "Creating..." : "Create & Stay to Import"}
                </button>
              </div>
            </form>
          </section>

          <div className="og-stack-lg">
            <section className="collab-card">
              <header>
                <div><span className="step">02</span><h2>Existing Workspaces ({filteredProjects.length})</h2></div>
                {filteredProjects.length > 6 ? (
                  <button
                    type="button"
                    className="btn secondary sm"
                    aria-expanded={showAllWorkspaces}
                    onClick={() => setShowAllWorkspaces((prev) => !prev)}
                  >
                    {showAllWorkspaces ? "Show Top 6" : `Show All (${filteredProjects.length})`}
                  </button>
                ) : (
                  <small>Switch active ontology workspace</small>
                )}
              </header>
              {ctx.projects.length > 3 ? (
                <search>
                  <div className="og-field">
                    <label htmlFor="og-ws-filter" className="og-sr-only">Filter existing workspaces</label>
                    <input
                      id="og-ws-filter"
                      type="search"
                      dir="auto"
                      value={workspaceQuery}
                      onChange={(e) => setWorkspaceQuery(e.target.value)}
                      placeholder="Filter workspaces by name, tier, or IRI..."
                    />
                  </div>
                </search>
              ) : null}
              {loading ? (
                <p className="og-text-base og-muted">Loading workspaces...</p>
              ) : ctx.projects.length === 0 ? (
                <p className="empty">No workspaces yet. Create your first governed workspace on the left.</p>
              ) : filteredProjects.length === 0 ? (
                <p className="empty">No workspaces matched &ldquo;{workspaceQuery}&rdquo;.</p>
              ) : (
                <div className="collab-list">
                  {visibleProjects.map((p) => {
                    const linkedSol = ctx.solutions.find((s) => s.ontologyProjectId === p.id);
                    const isActive = p.id === activeId;
                    return (
                      <article key={p.id} className={isActive ? "selected" : undefined}>
                        <div className="og-row-between">
                          <div className="og-stack-xs">
                            <span className="og-row-xs">
                              <b>{p.name}</b>
                              {isActive ? <span className="og-role-chip">Active</span> : null}
                            </span>
                            <span className="og-text-xs og-secondary-ink">
                              <code>{p.revision?.slice(0, 17)}</code> · {humanizeEnum(p.governanceTier ?? "STANDARD")} ·{" "}
                              {linkedSol ? "Full 6-Stage Solution Bound" : "Project-Only"}
                            </span>
                          </div>
                          <Link
                            prefetch={false}
                            href={withProjectContext("/ontology", p.id)}
                            aria-label={`Open → ${p.name}`}
                            className="btn secondary sm"
                          >
                            Open →
                          </Link>
                        </div>
                      </article>
                    );
                  })}
                </div>
              )}
            </section>

            <section className="collab-card">
              <header>
                <div><span className="step">03</span><h2>Import Standard RDF / OWL / SHACL File</h2></div>
                {ctx.project ? (
                  <span className="og-role-chip" title={ctx.project.id}>
                    Target: {ctx.project.name}
                  </span>
                ) : (
                  <small>Preflight before commit</small>
                )}
              </header>
              <p className="og-text-sm og-secondary-ink">
                Load any external <code>.ttl</code>, <code>.owl</code>, <code>.rdf</code>, <code>.jsonld</code>, or <code>.nt</code> file (for example from <code>examples/</code>) into the active workspace with non-writing preflight checks.
              </p>
              <fieldset className="og-fieldset-clean" disabled={!ctx.project || !caps.canModel || Boolean(busy)}>
                <FilePicker
                  key={importPickerResetKey}
                  accept=".ttl,.owl,.rdf,.xml,.jsonld,.nt,.txt"
                  buttonLabel="Choose RDF File"
                  emptyHint="Supports .ttl, .owl, .rdf, .jsonld, .nt"
                  fileName={importFileName}
                  fileSize={importContent ? importContent.length : undefined}
                  disabled={!ctx.project || !caps.canModel || Boolean(busy)}
                  onChange={handleFileSelected}
                />
                {importNotice ? (
                  <div className="alert success" role="status">
                    <span>{importNotice}</span>
                  </div>
                ) : null}
                {importFileName ? (
                  <div className="og-stack-sm">
                    <div className="og-text-sm">
                      Selected: <strong>{importFileName}</strong> ({humanizeEnum(importFormat)}, {importContent.length} bytes)
                    </div>
                    <div className="og-grid-2">
                      <div className="og-field">
                        <label htmlFor="og-ws-import-format">RDF Serialization</label>
                        <select
                          id="og-ws-import-format"
                          value={importFormat}
                          onChange={(e) => {
                            setImportFormat(e.target.value);
                            setImportPreflight(null);
                          }}
                        >
                          <option value="TURTLE">{humanizeEnum("TURTLE")}</option>
                          <option value="RDF_XML">{humanizeEnum("RDF_XML")}</option>
                          <option value="JSON_LD">{humanizeEnum("JSON_LD")}</option>
                          <option value="N_TRIPLES">{humanizeEnum("N_TRIPLES")}</option>
                        </select>
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-ws-conflict-policy">Conflict Policy</label>
                        <select
                          id="og-ws-conflict-policy"
                          value={conflictPolicy}
                          onChange={(e) => {
                            setConflictPolicy(e.target.value);
                            setImportPreflight(null);
                          }}
                        >
                          <option value="MERGE">Merge All Statements</option>
                          <option value="KEEP_CURRENT">{humanizeEnum("KEEP_CURRENT")}</option>
                          <option value="USE_INCOMING">{humanizeEnum("USE_INCOMING")}</option>
                        </select>
                      </div>
                    </div>
                    <label htmlFor="og-ws-enforce-gate" className="og-row og-text-sm">
                      <input
                        id="og-ws-enforce-gate"
                        type="checkbox"
                        checked={enforceImportGate}
                        onChange={(e) => setEnforceImportGate(e.target.checked)}
                      />
                      <span>Enforce OWL 2 EL + SHACL gate on commit (uncheck to diagnose incoherent external corpora in Stage 05)</span>
                    </label>
                    <div className="og-row-wrap">
                      <button
                        type="button"
                        className="btn secondary"
                        disabled={Boolean(busy) || !caps.canModel || !importContent.trim()}
                        onClick={() => void handleImportPreflight()}
                      >
                        {busy === "preflight" ? "Preflighting..." : "Run Import Preflight"}
                      </button>
                      <button
                        type="button"
                        className="btn primary"
                        disabled={Boolean(busy) || !importPreflight?.valid || commitImportBlockedByGate || !caps.canModel}
                        onClick={() => void handleImportApply()}
                      >
                        {busy === "import" ? "Importing..." : "Commit Import"}
                      </button>
                    </div>
                    {importPreflight ? (
                      <div
                        className={`og-callout ${
                          !importPreflight.valid || commitImportBlockedByGate
                            ? "og-callout-danger"
                            : importPreflight.conflictCount > 0 || (importPreflight.warnings?.length ?? 0) > 0
                              ? "og-callout-warn"
                              : "og-callout-success"
                        }`}
                        role={!importPreflight.valid || commitImportBlockedByGate ? "alert" : "status"}
                      >
                        {importPreflight.valid ? (
                          <>
                            <span>
                              Valid RDF: <strong>{importPreflight.parsedStatementCount}</strong> parsed ({importPreflight.ontologyStatementCount} OWL, {importPreflight.shapeStatementCount} SHACL, {importPreflight.newStatementCount} new, {importPreflight.conflictCount} conflict(s)).
                            </span>
                            {commitImportBlockedByGate ? (
                              <span className="og-text-xs">
                                Blocking OWL 2 EL / SHACL gate violation(s) detected. Resolve the issues below or uncheck &ldquo;Enforce OWL 2 EL + SHACL gate on commit&rdquo; to inspect in Stage 05.
                              </span>
                            ) : null}
                            {(importPreflight.conflicts?.length ?? 0) > 0 ? (
                              <div
                                className="collab-list og-scroll-box-sm"
                                tabIndex={0}
                                role="region"
                                aria-label="Import preflight conflicts"
                              >
                                {importPreflight.conflicts!.slice(0, 12).map((c, idx) => (
                                  <article key={`imp-c-${idx}`}>
                                    <div>
                                      <b title={c.subject}>{compactIri(c.subject, ctx.project?.baseIri)}</b>
                                      <code title={c.predicate}>{compactIri(c.predicate, ctx.project?.baseIri)}</code>
                                    </div>
                                    <p className="og-text-xs">
                                      Current: {(c.currentValues ?? []).map((v) => compactIri(v, ctx.project?.baseIri)).join(", ") || "—"} · Incoming: {(c.incomingValues ?? []).map((v) => compactIri(v, ctx.project?.baseIri)).join(", ") || "—"}
                                    </p>
                                  </article>
                                ))}
                              </div>
                            ) : null}
                            {((importPreflight.warnings?.length ?? 0) > 0 || (importPreflight.owlDiagnostics?.length ?? 0) > 0) ? (
                              <ul className="og-list-compact">
                                {[...(importPreflight.warnings ?? []), ...(importPreflight.owlDiagnostics ?? [])]
                                  .slice(0, 8)
                                  .map((w, idx) => (
                                    <li key={`imp-w-${idx}`}>{w}</li>
                                  ))}
                              </ul>
                            ) : null}
                          </>
                        ) : (
                          <span>
                            Preflight error{importPreflight.line ? ` (line ${importPreflight.line}${importPreflight.column ? `, col ${importPreflight.column}` : ""})` : ""}: {importPreflight.error || "Invalid RDF payload"}
                          </span>
                        )}
                      </div>
                    ) : null}

                    {importRejection ? (
                      <div className="og-callout og-callout-danger" role="alert">
                        <strong>{importRejection.title}</strong>
                        <p className="og-text-sm">{importRejection.summary}</p>
                        {importRejection.isConflict ? (
                          <div className="og-row-wrap">
                            <button
                              type="button"
                              className="btn secondary sm"
                              disabled={Boolean(busy)}
                              onClick={() => {
                                setImportRejection(null);
                                setImportPreflight(null);
                                void refresh();
                              }}
                            >
                              Reload Latest Revision
                            </button>
                          </div>
                        ) : null}
                        {importRejection.issues.length > 0 ? (
                          <div
                            className="collab-list og-scroll-box-sm"
                            tabIndex={0}
                            role="region"
                            aria-label="Import rejection validation issues"
                          >
                            {importRejection.issues.slice(0, 15).map((iss, idx) => (
                              <article key={`rej-iss-${idx}`}>
                                <div>
                                  <b>{iss.layer || "SHACL"}</b>
                                  <code>{iss.severity || "VIOLATION"}</code>
                                </div>
                                {(iss.focusNode || iss.resultPath) ? (
                                  <p className="og-text-xs">
                                    {iss.focusNode ? <>Focus: <code title={iss.focusNode}>{compactIri(iss.focusNode, ctx.project?.baseIri)}</code></> : null}
                                    {iss.resultPath ? <> · Path: <code title={iss.resultPath}>{compactIri(iss.resultPath, ctx.project?.baseIri)}</code></> : null}
                                  </p>
                                ) : null}
                                <p>{iss.message}</p>
                              </article>
                            ))}
                          </div>
                        ) : null}
                        {importRejection.diagnostics.length > 0 ? (
                          <ul className="og-list-compact">
                            {importRejection.diagnostics.slice(0, 10).map((diag, idx) => (
                              <li key={`rej-d-${idx}`}>{diag}</li>
                            ))}
                          </ul>
                        ) : null}
                      </div>
                    ) : null}
                  </div>
                ) : null}
              </fieldset>
            </section>
          </div>
        </div>

        {ctx.project ? (
          <section className="collab-card full">
            <header>
              <div>
                <span className="step">04</span>
                <h2>Workspace Members &amp; Role-Based Access ({members.length})</h2>
              </div>
              {canManageMembers && !hasLocalReviewer ? (
                <button
                  type="button"
                  className="btn secondary sm"
                  disabled={Boolean(busy)}
                  onClick={() => void upsertMember("urn:user:local-reviewer", "Local Reviewer", "REVIEWER")}
                >
                  + Grant Local Reviewer (REVIEWER)
                </button>
              ) : (
                <small>
                  Active workspace: {ctx.project.name} · Tier: {humanizeEnum(draft?.governanceTier ?? ctx.project.governanceTier ?? "STANDARD")}
                </small>
              )}
            </header>
            <p className="og-text-sm og-secondary-ink">
              {(draft?.governanceTier ?? ctx.project.governanceTier) === "STANDARD"
                ? "Standard tier enforces two-person separation of duties on Stage 05 reviews and Stage 06 query tools."
                : "Solo Practice tier allows single-researcher sign-off while supporting multi-actor roles."}
            </p>

            <div className="collab-list">
              {members.length === 0 ? (
                <p className="empty">No member records returned for this workspace.</p>
              ) : (
                members.map((m) => {
                  const isOwner = m.roles.includes("OWNER");
                  const confirming = confirmRemoveActorId === m.actorId;
                  const labelName = m.displayName || m.actorId;
                  return (
                    <article key={m.actorId}>
                      <div className="og-row-between">
                        <span className="og-row-wrap">
                          <b>{labelName}</b>
                          <code>{m.actorId}</code>
                          {m.roles.map((r) => (
                            <span key={r} className="og-role-chip">{r}</span>
                          ))}
                        </span>
                        {canManageMembers && !isOwner ? (
                          confirming ? (
                            <div className="og-row-xs">
                              <button
                                type="button"
                                className="btn danger-solid sm"
                                aria-label={`Confirm Remove ${labelName}`}
                                disabled={Boolean(busy)}
                                onClick={() => void removeMember(m.actorId)}
                              >
                                {busy === `rm-${m.actorId}` ? "Removing..." : "Confirm Remove?"}
                              </button>
                              <button
                                type="button"
                                className="btn secondary sm"
                                aria-label={`Cancel remove ${labelName}`}
                                disabled={Boolean(busy)}
                                onClick={() => setConfirmRemoveActorId("")}
                              >
                                Cancel
                              </button>
                            </div>
                          ) : (
                            <button
                              type="button"
                              className="btn secondary sm"
                              aria-label={`Remove ${labelName}`}
                              disabled={Boolean(busy)}
                              onClick={() => setConfirmRemoveActorId(m.actorId)}
                            >
                              Remove
                            </button>
                          )
                        ) : null}
                      </div>
                    </article>
                  );
                })
              )}
            </div>

            {canManageMembers ? (
              <form onSubmit={(e) => void handleMemberSubmit(e)} className="og-grid-3">
                <div className="og-field">
                  <label htmlFor="og-member-actor-id">Collaborator Actor ID *</label>
                  <input
                    id="og-member-actor-id"
                    className="og-mono-editor"
                    list="ontogate-local-actors"
                    value={memberActorId}
                    onChange={(e) => setMemberActorId(e.target.value)}
                    placeholder="urn:user:local-reviewer"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    required
                  />
                  <datalist id="ontogate-local-actors">
                    <option value="urn:user:local-reviewer">Local Reviewer</option>
                    <option value="urn:user:local-modeler">Local Modeler</option>
                    <option value="urn:user:local-viewer">Local Viewer</option>
                  </datalist>
                </div>
                <div className="og-field">
                  <label htmlFor="og-member-display-name">Display Name</label>
                  <input
                    id="og-member-display-name"
                    dir="auto"
                    value={memberDisplayName}
                    onChange={(e) => setMemberDisplayName(e.target.value)}
                    placeholder="Collaborator name"
                  />
                </div>
                <div className="og-row-end">
                  <div className="og-field og-flex-1">
                    <label htmlFor="og-member-role">Grant Role</label>
                    <select
                      id="og-member-role"
                      value={memberRole}
                      onChange={(e) => setMemberRole(e.target.value)}
                    >
                      {ASSIGNABLE_ROLES.map((r) => (
                        <option key={r} value={r}>{r}</option>
                      ))}
                    </select>
                  </div>
                  <button type="submit" className="btn secondary" disabled={Boolean(busy)}>
                    {busy === "member" ? "Saving..." : "Grant Role"}
                  </button>
                </div>
              </form>
            ) : null}
          </section>
        ) : null}

        <section className="og-stack-md">
          <h2>Six-Stage Closed-Loop Engineering Pipeline</h2>
          <div className="og-stage-grid">
            {PIPELINE_STAGES.map((item) => (
              <article key={item.step} className="card og-stage-card">
                <div className="og-stack-xs">
                  <span className="og-text-xs og-muted"><strong>STAGE {item.step}</strong></span>
                  <h3>{item.title}</h3>
                  <p className="og-text-base og-secondary-ink">{item.summary}</p>
                </div>
                <Link
                  prefetch={false}
                  href={withProjectContext(item.href, activeId)}
                  aria-label={`Open stage → ${item.title}`}
                  className="og-stage-link"
                >
                  Open stage →
                </Link>
              </article>
            ))}
          </div>
        </section>
      </div>
    </ProductShell>
  );
}
