// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, Fragment, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { compactIri, humanizeEnum, platformApi, projectCapabilities, withProjectContext } from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, ProjectRecord, SolutionSummary } from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";

type BoundResource = { id: string; name: string; resourceType: string };
type DiscoveredField = { selector: string; name: string; dataType?: string; required?: boolean };
type DiscoveredOperation = {
  method: string;
  path: string;
  summary?: string;
  responseFields?: DiscoveredField[];
};
type DiscoveryRecord = {
  id: string;
  resourceId: string;
  documentTitle?: string;
  discoveredAt?: string;
  createdAt?: string;
  operations?: DiscoveredOperation[];
  fields?: DiscoveredField[];
};
type GraphNode = { id: string; label: string; kind: string };

type MaterializationPlan = {
  id: string;
  name: string;
  sourceScope: string;
  recordClassIri: string;
  rowLimit: number;
  status?: string;
};

type MaterializationRun = {
  id: string;
  planId: string;
  status: string;
  processedCount?: number;
  acceptedCount?: number;
  materializedCount?: number;
  quarantinedCount?: number;
  statementCount?: number;
  durationMs?: number;
  errorSummary?: string | null;
  executedAt?: string;
  startedAt?: string;
  rollbackAvailable?: boolean;
  triggerKind?: string;
};

type QuarantineIssue = {
  severity?: string;
  message?: string;
  focusNode?: string;
  resultPath?: string;
  sourceShape?: string;
};

type QuarantineRecord = {
  sourceRecordSha256: string;
  issues: QuarantineIssue[];
};

type RunLog = {
  id: string;
  runId: string;
  planId: string;
  stage: string;
  level: string;
  eventCode: string;
  message: string;
  createdAt?: string;
};

type MaterializedInstance = {
  iri: string;
  classIris?: string[];
  ontologyRevision?: string;
};

type SparqlResult = {
  variables?: string[];
  rows?: Array<Record<string, string>>;
  rowCount?: number;
};

type RunPolicy = {
  planId: string;
  scheduleKind: string;
  intervalMinutes?: number | null;
  incrementalMode: string;
  cursorStrategy?: string | null;
  deletionPolicy?: string | null;
  watermarkSelector?: string | null;
  watermarkParameter?: string | null;
  paginationMode: string;
  pageParameter?: string | null;
  pageSizeParameter?: string | null;
  pageSize: number;
  maxPages: number;
  batchSize: number;
  rateLimitPerMinute: number;
  executionTimeoutSeconds: number;
  quarantineRateThreshold: number;
  failureStreakThreshold: number;
  status: string;
  nextRunAt?: string | null;
  lastSuccessfulWatermark?: string | null;
  consecutiveFailures?: number;
  locked?: boolean;
};

type PlanHealth = {
  planId: string;
  planName: string;
  policyStatus: string;
  nextRunAt?: string | null;
  lastRunAt?: string | null;
  lastRunStatus?: string | null;
  consecutiveFailures: number;
  lastSuccessfulWatermark?: string | null;
};

type OperationsMetrics = {
  solutionId?: string | null;
  runCount: number;
  successfulRunCount: number;
  failedRunCount: number;
  processedCount: number;
  acceptedCount: number;
  quarantinedCount: number;
  statementCount: number;
  successRate: number;
  quarantineRate: number;
  throughputRecordsPerSecond: number;
  p95DurationMs: number;
  openAlertCount: number;
  plans?: PlanHealth[];
};

type MaterializationAlert = {
  id: string;
  planId: string;
  runId?: string | null;
  alertType: string;
  severity: string;
  status: string;
  title: string;
  detail: string;
  createdAt?: string;
  acknowledgedBy?: string | null;
};

type GraphStoreConfiguration = {
  projectId: string;
  storeKind: string;
  endpoint?: string | null;
  graphIri?: string | null;
  authType: string;
  username?: string | null;
  credentialAlias?: string | null;
  secretConfigured?: boolean;
  status?: string;
  lastSyncedRunId?: string | null;
  lastSyncStatus?: string | null;
  lastSyncAt?: string | null;
};

type GraphStoreSync = {
  id: string;
  runId: string;
  storeKind: string;
  graphIri?: string | null;
  statementCount: number;
  status: string;
  httpStatus?: number | null;
  errorSummary?: string | null;
  durationMs: number;
  executedAt?: string;
};

type GraphStoreStatus = {
  configuration: GraphStoreConfiguration;
  recentSyncs: GraphStoreSync[];
};

const DEFAULT_SPARQL_QUERY = "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 25";

function formatDiscoveryOptionLabel(d: DiscoveryRecord, index: number, total: number): string {
  const shortId = d.id.replace(/^urn:(?:resource-)?discovery:/i, "").slice(0, 8);
  const ts = d.discoveredAt || d.createdAt || "";
  const timeTag = ts ? `${ts.slice(0, 16).replace("T", " ")} UTC` : `snapshot #${total - index}`;
  return `${d.documentTitle || "Discovery"} · ${timeTag} (${shortId})`;
}

export function MaterializationsPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [solution, setSolution] = useState<SolutionSummary | null>(null);
  const [resources, setResources] = useState<BoundResource[]>([]);
  const [discoveries, setDiscoveries] = useState<DiscoveryRecord[]>([]);
  const [classes, setClasses] = useState<GraphNode[]>([]);
  const [plans, setPlans] = useState<MaterializationPlan[]>([]);
  const [runs, setRuns] = useState<MaterializationRun[]>([]);
  const [instances, setInstances] = useState<MaterializedInstance[]>([]);
  const [quarantineByRun, setQuarantineByRun] = useState<Record<string, QuarantineRecord[]>>({});
  const [expandedRunId, setExpandedRunId] = useState("");
  const [logsByRun, setLogsByRun] = useState<Record<string, RunLog[]>>({});
  const [expandedLogsRunId, setExpandedLogsRunId] = useState("");
  const [confirmRollbackRunId, setConfirmRollbackRunId] = useState("");
  const [sparql, setSparql] = useState(DEFAULT_SPARQL_QUERY);
  const [sparqlResult, setSparqlResult] = useState<SparqlResult | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  // Create Materialization Plan form
  const [planName, setPlanName] = useState("");
  const [planResourceId, setPlanResourceId] = useState("");
  const [planDiscoveryId, setPlanDiscoveryId] = useState("");
  const [sourceScope, setSourceScope] = useState("");
  const [recordClassIri, setRecordClassIri] = useState("");
  const [identitySelector, setIdentitySelector] = useState("");
  const [entityIriPrefix, setEntityIriPrefix] = useState("");
  const [rowLimit, setRowLimit] = useState(100);
  const [nullPolicy, setNullPolicy] = useState("SKIP_NULL");

  // Production Policy & Alerts state
  const [policyPlanId, setPolicyPlanId] = useState("");
  const [activePolicy, setActivePolicy] = useState<RunPolicy | null>(null);
  const [scheduleKind, setScheduleKind] = useState("MANUAL");
  const [intervalMinutes, setIntervalMinutes] = useState(60);
  const [incrementalMode, setIncrementalMode] = useState("FULL");
  const [cursorStrategy, setCursorStrategy] = useState("WATERMARK");
  const [deletionPolicy, setDeletionPolicy] = useState("IGNORE");
  const [watermarkSelector, setWatermarkSelector] = useState("");
  const [watermarkParameter, setWatermarkParameter] = useState("updatedAfter");
  const [paginationMode, setPaginationMode] = useState("SINGLE");
  const [pageParameter, setPageParameter] = useState("offset");
  const [pageSizeParameter, setPageSizeParameter] = useState("limit");
  const [pageSize, setPageSize] = useState(100);
  const [maxPages, setMaxPages] = useState(10);
  const [batchSize, setBatchSize] = useState(100);
  const [rateLimitPerMinute, setRateLimitPerMinute] = useState(600);
  const [executionTimeoutSeconds, setExecutionTimeoutSeconds] = useState(60);
  const [quarantineRateThreshold, setQuarantineRateThreshold] = useState(0.25);
  const [failureStreakThreshold, setFailureStreakThreshold] = useState(3);
  const [alerts, setAlerts] = useState<MaterializationAlert[]>([]);
  const [operationsMetrics, setOperationsMetrics] = useState<OperationsMetrics | null>(null);
  const [activeLocksCount, setActiveLocksCount] = useState(0);

  // External SPARQL Graph Store Sync state
  const [graphStoreStatus, setGraphStoreStatus] = useState<GraphStoreStatus | null>(null);
  const [storeKind, setStoreKind] = useState("LOCAL");
  const [gspEndpoint, setGspEndpoint] = useState("");
  const [gspGraphIri, setGspGraphIri] = useState("");
  const [gspAuthType, setGspAuthType] = useState("NONE");
  const [gspUsername, setGspUsername] = useState("");
  const [gspCredentialAlias, setGspCredentialAlias] = useState("");
  const [syncRunId, setSyncRunId] = useState("");

  const policiesByPlanRef = useRef<Map<string, RunPolicy>>(new Map());
  const lastProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  const hydratePolicyForm = useCallback((pol: RunPolicy | null) => {
    setActivePolicy(pol);
    if (!pol) {
      setScheduleKind("MANUAL");
      setIntervalMinutes(60);
      setIncrementalMode("FULL");
      setCursorStrategy("WATERMARK");
      setDeletionPolicy("IGNORE");
      setWatermarkSelector("");
      setWatermarkParameter("updatedAfter");
      setPaginationMode("SINGLE");
      setPageParameter("offset");
      setPageSizeParameter("limit");
      setPageSize(100);
      setMaxPages(10);
      setBatchSize(100);
      setRateLimitPerMinute(600);
      setExecutionTimeoutSeconds(60);
      setQuarantineRateThreshold(0.25);
      setFailureStreakThreshold(3);
      return;
    }
    setScheduleKind(pol.scheduleKind || "MANUAL");
    setIntervalMinutes(pol.intervalMinutes ?? 60);
    setIncrementalMode(pol.incrementalMode || "FULL");
    setCursorStrategy(pol.cursorStrategy || "WATERMARK");
    setDeletionPolicy(pol.deletionPolicy || "IGNORE");
    setWatermarkSelector(pol.watermarkSelector || "");
    setWatermarkParameter(pol.watermarkParameter || "updatedAfter");
    setPaginationMode(pol.paginationMode || "SINGLE");
    setPageParameter(pol.pageParameter || "offset");
    setPageSizeParameter(pol.pageSizeParameter || "limit");
    setPageSize(pol.pageSize || 100);
    setMaxPages(pol.maxPages || 10);
    setBatchSize(pol.batchSize || 100);
    setRateLimitPerMinute(pol.rateLimitPerMinute || 600);
    setExecutionTimeoutSeconds(pol.executionTimeoutSeconds || 60);
    setQuarantineRateThreshold(typeof pol.quarantineRateThreshold === "number" ? pol.quarantineRateThreshold : 0.25);
    setFailureStreakThreshold(pol.failureStreakThreshold || 3);
  }, []);

  const loadPlanPolicy = useCallback((targetPlanId: string) => {
    if (!targetPlanId) {
      hydratePolicyForm(null);
      return;
    }
    hydratePolicyForm(policiesByPlanRef.current.get(targetPlanId) ?? null);
  }, [hydratePolicyForm]);

  const loadAll = useCallback(async (options?: { preserveError?: boolean }) => {
    setLoading(true);
    if (!options?.preserveError) {
      setError("");
    }
    try {
      const ctx = await loadActiveWorkspaceContext();
      const nextProjectId = ctx.project?.id ?? null;
      const projectChanged = lastProjectIdRef.current !== null && lastProjectIdRef.current !== nextProjectId;
      lastProjectIdRef.current = nextProjectId;
      if (projectChanged) {
        setNotice("");
        setError("");
        setSyncRunId("");
        setPlanName("");
        setPlanResourceId("");
        setPlanDiscoveryId("");
        setSourceScope("");
        setRecordClassIri("");
        setIdentitySelector("");
        setRowLimit(100);
        setNullPolicy("SKIP_NULL");
        setGspEndpoint("");
        setGspUsername("");
        setGspCredentialAlias("");
        setExpandedRunId("");
        setQuarantineByRun({});
        setExpandedLogsRunId("");
        setLogsByRun({});
        setConfirmRollbackRunId("");
        setSparql(DEFAULT_SPARQL_QUERY);
        setSparqlResult(null);
      }
      setProject(ctx.project);
      setSolution(ctx.solution);
      if (!ctx.project) {
        setInstances([]);
        setClasses([]);
        setResources([]);
        setDiscoveries([]);
        setPlans([]);
        setRuns([]);
        setAlerts([]);
        setOperationsMetrics(null);
        setActiveLocksCount(0);
        setGraphStoreStatus(null);
        setEntityIriPrefix("");
        setGspGraphIri("");
        return;
      }
      const pid = encodeURIComponent(ctx.project.id);
      const [instRes, graph, clsCat, gsStatus] = await Promise.all([
        platformApi<{ items?: MaterializedInstance[] } | MaterializedInstance[]>(
          `/projects/${pid}/materialized-instances?offset=0&limit=50`,
        ).catch(() => []),
        platformApi<{ nodes: GraphNode[] }>(`/projects/${pid}/graph`).catch(() => ({ nodes: [] })),
        platformApi<{ items?: GraphNode[] }>(`/projects/${pid}/entity-catalog?kind=CLASS&offset=0&limit=100`).catch(() => ({ items: [] })),
        platformApi<GraphStoreStatus | null>(`/projects/${pid}/materialization-graph-store`).catch(() => null),
      ]);
      setInstances(Array.isArray(instRes) ? instRes : instRes.items ?? []);
      const mergedClasses = new Map<string, GraphNode>();
      for (const n of [...(graph.nodes ?? []), ...(clsCat.items ?? [])]) {
        if (n && (n.kind === "CLASS" || n.kind === "Class") && !mergedClasses.has(n.id)) {
          mergedClasses.set(n.id, n);
        }
      }
      const classNodes = Array.from(mergedClasses.values());
      setClasses(classNodes);
      setRecordClassIri((prev) =>
        !projectChanged && prev && classNodes.some((c) => c.id === prev) ? prev : classNodes[0]?.id || "",
      );
      if (ctx.project.baseIri) {
        const defaultPrefix = ctx.project.baseIri.endsWith("#")
          ? `${ctx.project.baseIri}instance-`
          : ctx.project.baseIri.endsWith("/")
            ? `${ctx.project.baseIri}instance/`
            : `${ctx.project.baseIri}#instance-`;
        const defaultGraphIri = ctx.project.baseIri.replace(/#$/, "");
        setEntityIriPrefix((prev) => (projectChanged ? defaultPrefix : prev || defaultPrefix));
        setGspGraphIri((prev) => (projectChanged ? defaultGraphIri : prev || defaultGraphIri));
      } else if (projectChanged) {
        setEntityIriPrefix("");
        setGspGraphIri("");
      }

      setGraphStoreStatus(gsStatus);
      if (gsStatus?.configuration) {
        const cfg = gsStatus.configuration;
        setStoreKind(cfg.storeKind || "LOCAL");
        setGspEndpoint(cfg.endpoint || "");
        setGspGraphIri(cfg.graphIri || ctx.project.baseIri.replace(/#$/, ""));
        setGspAuthType(cfg.authType || "NONE");
        setGspUsername(cfg.username || "");
        setGspCredentialAlias(cfg.credentialAlias || "");
      } else if (projectChanged) {
        setStoreKind("LOCAL");
        setGspAuthType("NONE");
      }

      if (ctx.solution) {
        const sid = encodeURIComponent(ctx.solution.id);
        const [ws, disc, pList, rList, alertList, policyList, metricsData] = await Promise.all([
          platformApi<{ resources?: BoundResource[] }>(`/solutions/${sid}`).catch(() => ({ resources: [] })),
          platformApi<DiscoveryRecord[]>(`/solutions/${sid}/discoveries`).catch(() => []),
          platformApi<MaterializationPlan[]>(`/solutions/${sid}/materialization-plans`).catch(() => []),
          platformApi<MaterializationRun[]>(`/solutions/${sid}/materialization-runs`).catch(() => []),
          platformApi<MaterializationAlert[]>(`/solutions/${sid}/materialization-alerts`).catch(() => []),
          platformApi<RunPolicy[]>(`/solutions/${sid}/materialization-policies`).catch(() => []),
          platformApi<OperationsMetrics | null>(`/solutions/${sid}/materialization-metrics`).catch(() => null),
        ]);
        policiesByPlanRef.current = new Map(policyList.map((pol) => [pol.planId, pol]));
        setActiveLocksCount(policyList.filter((pol) => Boolean(pol.locked)).length);
        setOperationsMetrics(metricsData);
        const boundRes = ws.resources ?? [];
        setResources(boundRes);
        setDiscoveries(disc);
        setPlans(pList);
        setRuns(rList);
        setAlerts(alertList);
        const initialRes = boundRes[0]?.id || "";
        setPlanResourceId((prev) =>
          !projectChanged && prev && boundRes.some((r) => r.id === prev) ? prev : initialRes,
        );
        const chosenPlan = pList[0]?.id || "";
        setPolicyPlanId((prev) => {
          const resolved = !projectChanged && prev && pList.some((p) => p.id === prev) ? prev : chosenPlan;
          loadPlanPolicy(resolved);
          return resolved;
        });
        const latestSyncable = rList.find((r) => r.status === "SUCCEEDED" || r.status === "PARTIAL");
        if (latestSyncable) {
          setSyncRunId((prev) =>
            !projectChanged && prev && rList.some((r) => r.id === prev) ? prev : latestSyncable.id,
          );
        } else {
          setSyncRunId("");
        }
      } else {
        policiesByPlanRef.current = new Map();
        setResources([]);
        setDiscoveries([]);
        setPlans([]);
        setRuns([]);
        setAlerts([]);
        setOperationsMetrics(null);
        setActiveLocksCount(0);
        setPlanResourceId("");
        setPlanDiscoveryId("");
        setPolicyPlanId("");
        setSyncRunId("");
        hydratePolicyForm(null);
      }
    } catch (reason) {
      if (!options?.preserveError) {
        setError(reason instanceof Error ? reason.message : "Failed to load materialization workspace.");
      }
    } finally {
      setLoading(false);
    }
  }, [hydratePolicyForm, loadPlanPolicy]);

  const activeProjectId = project?.id ?? "";

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setSparql(DEFAULT_SPARQL_QUERY);
      setSparqlResult(null);
      setError("");
    });
    return () => {
      active = false;
    };
  }, [activeProjectId]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setSparqlResult(null);
      setExpandedRunId("");
      setExpandedLogsRunId("");
      setConfirmRollbackRunId("");
      setQuarantineByRun({});
      setLogsByRun({});
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  const resourceDiscoveries = useMemo(
    () => discoveries.filter((d) => !planResourceId || d.resourceId === planResourceId),
    [discoveries, planResourceId],
  );

  const effectiveDiscoveryId = useMemo(() => {
    if (planDiscoveryId && resourceDiscoveries.some((d) => d.id === planDiscoveryId)) {
      return planDiscoveryId;
    }
    return resourceDiscoveries[0]?.id || "";
  }, [planDiscoveryId, resourceDiscoveries]);

  const selectedDiscovery = useMemo(
    () => resourceDiscoveries.find((d) => d.id === effectiveDiscoveryId) ?? null,
    [resourceDiscoveries, effectiveDiscoveryId],
  );

  const availableScopes = useMemo(() => {
    const ops = selectedDiscovery?.operations ?? [];
    return ops.map((op) => {
      const value = `${op.method} ${op.path}`.trim();
      return {
        value,
        label: op.summary ? `${value} (${op.summary})` : value,
        fields: op.responseFields ?? [],
      };
    });
  }, [selectedDiscovery]);

  const effectiveSourceScope = useMemo(() => {
    if (availableScopes.length === 0) return sourceScope;
    if (sourceScope && availableScopes.some((s) => s.value === sourceScope)) return sourceScope;
    return availableScopes[0].value;
  }, [availableScopes, sourceScope]);

  const scopeFields = useMemo(() => {
    const matchedScope = availableScopes.find((s) => s.value === effectiveSourceScope);
    if (matchedScope && matchedScope.fields.length > 0) return matchedScope.fields;
    return selectedDiscovery?.fields ?? [];
  }, [availableScopes, effectiveSourceScope, selectedDiscovery]);

  const effectiveIdentitySelector = useMemo(() => {
    if (identitySelector && (scopeFields.length === 0 || scopeFields.some((f) => f.selector === identitySelector))) {
      return identitySelector;
    }
    const preferred =
      scopeFields.find((f) => /(?:^|[._])id$/i.test(f.selector) || /^id$/i.test(f.name)) ||
      scopeFields.find((f) => f.required) ||
      scopeFields[0];
    return preferred?.selector || "";
  }, [identitySelector, scopeFields]);

  async function createPlan(event: FormEvent) {
    event.preventDefault();
    if (!solution || !planName.trim() || !planResourceId || !effectiveDiscoveryId || !effectiveSourceScope.trim() || !recordClassIri.trim() || !entityIriPrefix.trim()) {
      setError("Complete Plan Name, Bound Data Source, Discovery Snapshot, Source Scope, Target owl:Class, and Entity IRI Prefix.");
      return;
    }
    setBusy("create-plan");
    setError("");
    setNotice("");
    try {
      const created = await platformApi<MaterializationPlan>(
        `/solutions/${encodeURIComponent(solution.id)}/materialization-plans`,
        {
          method: "POST",
          body: JSON.stringify({
            name: planName.trim(),
            resourceId: planResourceId,
            discoveryId: effectiveDiscoveryId,
            sourceScope: effectiveSourceScope.trim(),
            recordClassIri: recordClassIri.trim(),
            identitySelector: effectiveIdentitySelector.trim() || null,
            identitySelectors: effectiveIdentitySelector.trim() ? [effectiveIdentitySelector.trim()] : [],
            entityIriPrefix: entityIriPrefix.trim(),
            rowLimit: Number(rowLimit) || 100,
            nullPolicy,
          }),
        },
      );
      setNotice(`Created materialization plan "${created.name}" (${created.sourceScope}). Click "Run Now" to materialize triples into TDB2.`);
      setPlanName("");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to create materialization plan.");
    } finally {
      setBusy("");
    }
  }

  async function triggerRun(planId: string) {
    setBusy(planId);
    setError("");
    setNotice("");
    try {
      const run = await platformApi<MaterializationRun>(`/materialization-plans/${encodeURIComponent(planId)}/runs`, { method: "POST" });
      if (/^(FAILED|ERROR)$/i.test(run?.status || "")) {
        setError(`Materialization run failed: ${run.errorSummary || run.status}`);
        await loadAll({ preserveError: true }).catch(() => {});
      } else {
        setNotice(`Executed materialization run into Jena TDB2 (${run?.status || "COMPLETED"}, ${run.acceptedCount ?? 0} accepted, ${run.quarantinedCount ?? 0} quarantined).`);
        await loadAll();
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Materialization run failed.");
      await loadAll({ preserveError: true }).catch(() => {});
    } finally {
      setBusy("");
    }
  }

  async function rollbackRun(runId: string) {
    if (confirmRollbackRunId !== runId) {
      setConfirmRollbackRunId(runId);
      return;
    }
    setConfirmRollbackRunId("");
    setBusy(`rb-${runId}`);
    setError("");
    setNotice("");
    try {
      await platformApi<MaterializationRun>(`/materialization-runs/${encodeURIComponent(runId)}/rollbacks`, {
        method: "POST",
      });
      setNotice("Rolled back governed ABox batch and restored its superseded predecessor.");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Run rollback failed.");
    } finally {
      setBusy("");
    }
  }

  async function toggleQuarantine(runId: string) {
    if (expandedRunId === runId) {
      setExpandedRunId("");
      return;
    }
    setExpandedRunId(runId);
    if (quarantineByRun[runId]) return;
    setBusy(`q-${runId}`);
    try {
      const items = await platformApi<QuarantineRecord[]>(
        `/materialization-runs/${encodeURIComponent(runId)}/quarantine`,
      );
      setQuarantineByRun((prev) => ({ ...prev, [runId]: items }));
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load quarantined records.");
    } finally {
      setBusy("");
    }
  }

  async function retryRun(runId: string) {
    setBusy(`retry-${runId}`);
    setError("");
    setNotice("");
    try {
      const retried = await platformApi<MaterializationRun>(
        `/materialization-runs/${encodeURIComponent(runId)}/retries`,
        { method: "POST" },
      );
      if (/^(FAILED|ERROR)$/i.test(retried?.status || "")) {
        setError(`Retry run failed: ${retried.errorSummary || retried.status}`);
        await loadAll({ preserveError: true }).catch(() => {});
      } else {
        setNotice(
          `Retried materialization run (${retried?.status || "COMPLETED"}, ${retried.acceptedCount ?? 0} accepted, ${retried.quarantinedCount ?? 0} quarantined).`,
        );
        await loadAll();
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to retry materialization run.");
      await loadAll({ preserveError: true }).catch(() => {});
    } finally {
      setBusy("");
    }
  }

  async function toggleLogs(runId: string) {
    if (expandedLogsRunId === runId) {
      setExpandedLogsRunId("");
      return;
    }
    setExpandedLogsRunId(runId);
    if (logsByRun[runId]) return;
    setBusy(`logs-${runId}`);
    try {
      const entries = await platformApi<RunLog[]>(
        `/materialization-runs/${encodeURIComponent(runId)}/logs`,
      );
      setLogsByRun((prev) => ({ ...prev, [runId]: Array.isArray(entries) ? entries : [] }));
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load materialization run logs.");
    } finally {
      setBusy("");
    }
  }

  async function saveProductionPolicy(event: FormEvent) {
    event.preventDefault();
    if (!policyPlanId) return;
    setBusy("save-policy");
    setError("");
    setNotice("");
    try {
      const parsedQRate = Number(quarantineRateThreshold);
      const saved = await platformApi<RunPolicy>(
        `/materialization-plans/${encodeURIComponent(policyPlanId)}/policy`,
        {
          method: "PUT",
          body: JSON.stringify({
            scheduleKind,
            intervalMinutes: scheduleKind === "INTERVAL" ? Math.max(1, Number(intervalMinutes) || 60) : (activePolicy?.intervalMinutes ?? 60),
            incrementalMode,
            cursorStrategy: cursorStrategy || "WATERMARK",
            deletionPolicy: deletionPolicy || "IGNORE",
            watermarkSelector: incrementalMode === "WATERMARK" ? watermarkSelector.trim() : "",
            watermarkParameter: incrementalMode === "WATERMARK" ? watermarkParameter.trim() : "",
            paginationMode,
            pageParameter: pageParameter || "offset",
            pageSizeParameter: pageSizeParameter || "limit",
            pageSize: Math.max(1, Math.min(500, Number(pageSize) || 100)),
            maxPages: Math.max(1, Math.min(10000, Number(maxPages) || 10)),
            batchSize: Math.max(1, Math.min(5000, Number(batchSize) || 100)),
            rateLimitPerMinute: Math.max(1, Math.min(60000, Number(rateLimitPerMinute) || 600)),
            executionTimeoutSeconds: Math.max(5, Math.min(86400, Number(executionTimeoutSeconds) || 60)),
            quarantineRateThreshold: Math.max(0, Math.min(1, Number.isFinite(parsedQRate) ? parsedQRate : 0.25)),
            failureStreakThreshold: Math.max(1, Math.min(100, Number(failureStreakThreshold) || 3)),
          }),
        },
      );
      policiesByPlanRef.current.set(saved.planId, saved);
      hydratePolicyForm(saved);
      setNotice(`Saved production execution policy (${humanizeEnum(saved.scheduleKind)} · ${saved.status}).`);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to save production policy.");
    } finally {
      setBusy("");
    }
  }

  async function togglePolicyState(action: "pause" | "resume") {
    if (!policyPlanId) return;
    setBusy(`pol-${action}`);
    setError("");
    setNotice("");
    try {
      const updated = await platformApi<RunPolicy>(
        `/materialization-plans/${encodeURIComponent(policyPlanId)}/policy/${action}`,
        { method: "POST" },
      );
      policiesByPlanRef.current.set(updated.planId, updated);
      hydratePolicyForm(updated);
      setNotice(`Production schedule is now ${updated.status}.`);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : `Failed to ${action} production policy.`);
    } finally {
      setBusy("");
    }
  }

  async function triggerProductionRun() {
    if (!policyPlanId) return;
    setBusy("prod-run");
    setError("");
    setNotice("");
    try {
      const run = await platformApi<MaterializationRun>(
        `/materialization-plans/${encodeURIComponent(policyPlanId)}/production-runs`,
        { method: "POST" },
      );
      if (/^(FAILED|ERROR)$/i.test(run?.status || "")) {
        setError(`Production run failed: ${run.errorSummary || run.status}`);
        await loadAll({ preserveError: true }).catch(() => {});
      } else {
        setNotice(`Executed policy-governed production run (${run.status}, ${run.acceptedCount ?? 0} accepted).`);
        await loadAll();
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Production run failed.");
      await loadAll({ preserveError: true }).catch(() => {});
    } finally {
      setBusy("");
    }
  }

  async function acknowledgeAlert(alertId: string) {
    setBusy(`ack-${alertId}`);
    setError("");
    try {
      await platformApi(`/materialization-alerts/${encodeURIComponent(alertId)}/acknowledgements`, {
        method: "POST",
      });
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to acknowledge alert.");
    } finally {
      setBusy("");
    }
  }

  async function saveGraphStoreConfig(event: FormEvent) {
    event.preventDefault();
    if (!project) return;
    setBusy("save-gsp");
    setError("");
    setNotice("");
    try {
      const normalizedGspAlias =
        storeKind === "SPARQL_GSP" && gspAuthType !== "NONE"
          ? gspCredentialAlias.trim().toUpperCase()
          : "";
      await platformApi<GraphStoreConfiguration>(
        `/projects/${encodeURIComponent(project.id)}/materialization-graph-store`,
        {
          method: "PUT",
          body: JSON.stringify({
            storeKind,
            endpoint: storeKind === "SPARQL_GSP" ? gspEndpoint.trim() : "",
            graphIri: storeKind === "SPARQL_GSP" ? gspGraphIri.trim() : "",
            authType: storeKind === "SPARQL_GSP" ? gspAuthType : "NONE",
            username: storeKind === "SPARQL_GSP" ? gspUsername.trim() : "",
            ...(normalizedGspAlias ? { credentialAlias: normalizedGspAlias } : {}),
          }),
        },
      );
      setNotice(`Configured materialization graph store target (${humanizeEnum(storeKind)}).`);
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to configure graph store.");
    } finally {
      setBusy("");
    }
  }

  async function triggerGraphStoreSync(targetRunId?: string) {
    const rid = targetRunId || syncRunId;
    if (!rid) return;
    setBusy(`sync-${rid}`);
    setError("");
    setNotice("");
    try {
      const res = await platformApi<GraphStoreSync>(
        `/materialization-runs/${encodeURIComponent(rid)}/graph-store-syncs`,
        { method: "POST" },
      );
      setNotice(`Graph store sync ${res.status} (${res.statementCount} statements in ${res.durationMs} ms).`);
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Graph store synchronization failed.");
    } finally {
      setBusy("");
    }
  }

  async function executeSparql(event: FormEvent) {
    event.preventDefault();
    if (!project || !sparql.trim()) return;
    setBusy("sparql");
    setError("");
    try {
      const res = await platformApi<SparqlResult>(
        `/projects/${encodeURIComponent(project.id)}/abox-queries`,
        { method: "POST", body: JSON.stringify({ sparql }) },
      );
      setSparqlResult(res);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "SPARQL query failed.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(project?.roles);
  const cols = sparqlResult?.variables ?? (sparqlResult?.rows?.[0] ? Object.keys(sparqlResult.rows[0]) : []);
  const planNames = useMemo(() => new Map(plans.map((p) => [p.id, p.name])), [plans]);
  const sortedRuns = useMemo(
    () =>
      [...runs].sort((a, b) =>
        (b.executedAt || b.startedAt || "").localeCompare(a.executedAt || a.startedAt || ""),
      ),
    [runs],
  );
  const openAlerts = alerts.filter((a) => a.status !== "ACKNOWLEDGED");

  return (
    <ProductShell active="materializations" title="ABox Materialization & TDB2 SPARQL">
      <div className="og-page">
        {loading && !project ? (
          <ProductPageState kind="loading" title="Loading Materialization" detail="Reading TDB2 graph store, materialization plans, and runs." compact />
        ) : !project ? (
          <ProductPageState kind="empty" title="No Workspace Selected" detail="Create a governed workspace from Workspace first." actionLabel="Open Workspace" actionHref="/" compact />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div className="collab-kpis">
              <article><span>Materialization Plans</span><b>{plans.length}</b><small>{solution ? solution.name : "No solution bound"}</small></article>
              <article><span>Executed Runs</span><b>{runs.length}</b><small>{openAlerts.length > 0 ? `${openAlerts.length} open alert(s)` : "Governed TDB2 runs"}</small></article>
              <article><span>Materialized Instances</span><b>{instances.length}</b><small>ABox individuals</small></article>
              <article><span>SPARQL Rows</span><b>{sparqlResult?.rows?.length ?? 0}</b><small>Latest read-only query</small></article>
            </div>

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">01</span><h2>Create &amp; Run Materialization Plans</h2></div>
                  <small>Materialize mapped source records into Jena TDB2</small>
                </header>

                {solution && resources.length > 0 && resourceDiscoveries.length > 0 ? (
                  <form onSubmit={(e) => void createPlan(e)} className="og-stack-md">
                    <fieldset className="og-fieldset-clean" disabled={!caps.canModel}>
                      <legend className="og-sr-only">Create materialization plan controls</legend>
                      <div className="og-field">
                        <label htmlFor="mat-plan-name">Plan Name *</label>
                        <input
                          id="mat-plan-name"
                          dir="auto"
                          value={planName}
                          onChange={(e) => setPlanName(e.target.value)}
                          placeholder="e.g. Initial ABox Load"
                          required
                        />
                      </div>
                      <div className="og-grid-2">
                        <div className="og-field">
                          <label htmlFor="mat-plan-resource">Bound Data Source</label>
                          <select
                            id="mat-plan-resource"
                            value={planResourceId}
                            onChange={(e) => {
                              setPlanResourceId(e.target.value);
                              setPlanDiscoveryId("");
                              setSourceScope("");
                              setIdentitySelector("");
                            }}
                            required
                          >
                            {resources.map((r) => <option key={r.id} value={r.id}>{r.name}</option>)}
                          </select>
                        </div>
                        <div className="og-field">
                          <label htmlFor="mat-plan-discovery">Discovery Snapshot</label>
                          <select
                            id="mat-plan-discovery"
                            value={effectiveDiscoveryId}
                            onChange={(e) => {
                              setPlanDiscoveryId(e.target.value);
                              setSourceScope("");
                              setIdentitySelector("");
                            }}
                            required
                          >
                            {resourceDiscoveries.map((d, idx) => (
                              <option key={d.id} value={d.id}>
                                {formatDiscoveryOptionLabel(d, idx, resourceDiscoveries.length)}
                              </option>
                            ))}
                          </select>
                        </div>
                      </div>
                      <div className="og-grid-2">
                        <div className="og-field">
                          <label htmlFor="mat-plan-scope">Source Scope (Discovered Operation) *</label>
                          {availableScopes.length > 0 ? (
                            <select
                              id="mat-plan-scope"
                              value={effectiveSourceScope}
                              onChange={(e) => {
                                setSourceScope(e.target.value);
                                setIdentitySelector("");
                              }}
                              required
                            >
                              {availableScopes.map((sc) => (
                                <option key={sc.value} value={sc.value}>{sc.label}</option>
                              ))}
                            </select>
                          ) : (
                            <input
                              id="mat-plan-scope"
                              value={sourceScope}
                              onChange={(e) => setSourceScope(e.target.value)}
                              placeholder="e.g. SELECT public.projects or GET /items"
                              required
                            />
                          )}
                        </div>
                        <div className="og-field">
                          <label htmlFor="mat-plan-identity">Identity Selector (Primary Key Field)</label>
                          {scopeFields.length > 0 ? (
                            <select
                              id="mat-plan-identity"
                              value={effectiveIdentitySelector}
                              onChange={(e) => setIdentitySelector(e.target.value)}
                            >
                              {scopeFields.map((f) => (
                                <option key={f.selector} value={f.selector}>
                                  {f.selector}{f.dataType ? ` (${f.dataType})` : ""}
                                </option>
                              ))}
                            </select>
                          ) : (
                            <input
                              id="mat-plan-identity"
                              value={identitySelector}
                              onChange={(e) => setIdentitySelector(e.target.value)}
                              placeholder="e.g. public.projects.id or $.id"
                            />
                          )}
                        </div>
                      </div>
                      <div className="og-field">
                        <label htmlFor="mat-plan-class">Target owl:Class IRI *</label>
                        <input
                          id="mat-plan-class"
                          list="ontogate-mat-classes"
                          value={recordClassIri}
                          onChange={(e) => setRecordClassIri(e.target.value)}
                          placeholder="https://example.org/ontology#Asset"
                          autoCorrect="off"
                          autoCapitalize="none"
                          spellCheck={false}
                          required
                        />
                        <datalist id="ontogate-mat-classes">
                          {classes.map((c) => <option key={c.id} value={c.id}>{c.label}</option>)}
                        </datalist>
                      </div>
                      <div className="og-grid-2-1-1">
                        <div className="og-field">
                          <label htmlFor="mat-plan-prefix">Entity IRI Prefix *</label>
                          <input
                            id="mat-plan-prefix"
                            value={entityIriPrefix}
                            onChange={(e) => setEntityIriPrefix(e.target.value)}
                            placeholder="https://example.org/ontology/instance/"
                            autoCorrect="off"
                            autoCapitalize="none"
                            spellCheck={false}
                            required
                          />
                        </div>
                        <div className="og-field">
                          <label htmlFor="mat-plan-limit">Row Limit</label>
                          <input
                            id="mat-plan-limit"
                            type="number"
                            min={1}
                            max={500}
                            value={rowLimit}
                            onChange={(e) => setRowLimit(Number(e.target.value))}
                          />
                        </div>
                        <div className="og-field">
                          <label htmlFor="mat-plan-null-policy">Null Policy</label>
                          <select id="mat-plan-null-policy" value={nullPolicy} onChange={(e) => setNullPolicy(e.target.value)}>
                            <option value="SKIP_NULL">Skip Null Values</option>
                            <option value="QUARANTINE">Quarantine Null Records</option>
                          </select>
                        </div>
                      </div>
                      <button type="submit" className="btn secondary" disabled={Boolean(busy) || !caps.canModel}>
                        {busy === "create-plan" ? "Creating..." : "Create Materialization Plan"}
                      </button>
                    </fieldset>
                  </form>
                ) : (
                  <div className="og-callout">
                    <span>
                      Bind a data source in <strong>01. Data Sources</strong> and run <strong>Discover Schema</strong> in <strong>02. Semantic Mappings</strong> to author new materialization plans.
                    </span>
                    <div className="og-row-wrap">
                      <Link prefetch={false} href={withProjectContext("/data-sources", project.id)} className="btn secondary sm">
                        01. Open Data Sources
                      </Link>
                      <Link prefetch={false} href={withProjectContext("/mappings", project.id)} className="btn secondary sm">
                        02. Open Semantic Mappings
                      </Link>
                    </div>
                  </div>
                )}

                <div className="collab-list">
                  {plans.map((plan) => (
                    <article key={plan.id}>
                      <div className="og-row-between">
                        <b>{plan.name}</b>
                        <button
                          type="button"
                          className="btn primary sm"
                          aria-label={busy === plan.id ? `Running plan ${plan.name}` : `Run Now plan ${plan.name}`}
                          disabled={Boolean(busy) || !(caps.canOperate || caps.canModel)}
                          onClick={() => void triggerRun(plan.id)}
                        >
                          {busy === plan.id ? "Running..." : "Run Now"}
                        </button>
                      </div>
                      <footer>
                        <span><code>{plan.sourceScope}</code> → {compactIri(plan.recordClassIri, project.baseIri)}</span>
                        <span>limit {plan.rowLimit}</span>
                      </footer>
                    </article>
                  ))}
                </div>
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Materialized ABox Instances ({instances.length})</h2></div>
                  <small>Revision-tagged individuals projected into TBox/ABox graph</small>
                </header>
                {instances.length === 0 ? (
                  <p className="empty">No materialized ABox instances yet. Run a materialization plan or assert individuals in Ontology Studio.</p>
                ) : (
                  <div
                    className="collab-list og-scroll-box-md"
                    tabIndex={0}
                    role="region"
                    aria-label="Materialized ABox instances"
                  >
                    {instances.map((inst) => (
                      <article key={inst.iri}>
                        <div>
                          <b title={inst.iri}>{compactIri(inst.iri, project.baseIri)}</b>
                          <code>{(inst.classIris ?? []).map((c) => compactIri(c, project.baseIri)).join(", ") || "Instance"}</code>
                        </div>
                        <p className="og-iri-text">{inst.iri}</p>
                      </article>
                    ))}
                  </div>
                )}
              </section>
            </div>

            <section className="collab-card full">
              <header>
                <div><span className="step">03</span><h2>Read-Only SPARQL 1.1 ABox &amp; Entailed TBox Query</h2></div>
                <small>Executes against Apache Jena TDB2 + active revision entailments</small>
              </header>
              <form onSubmit={(e) => void executeSparql(e)} className="og-stack-md">
                <div className="og-field">
                  <label htmlFor="mat-sparql-query">SPARQL 1.1 Read-Only Query</label>
                  <textarea
                    id="mat-sparql-query"
                    className="og-mono-editor"
                    value={sparql}
                    onChange={(e) => setSparql(e.target.value)}
                    rows={4}
                  />
                </div>
                <div>
                  <button type="submit" className="btn primary" disabled={Boolean(busy)}>
                    {busy === "sparql" ? "Running SPARQL..." : "Execute Read-Only SPARQL"}
                  </button>
                </div>
              </form>

              {sparqlResult ? (
                (sparqlResult.rows ?? []).length === 0 ? (
                  <p className="empty">Query executed cleanly with 0 rows returned.</p>
                ) : (
                  <div tabIndex={0} role="region" aria-label="SPARQL query results" className="og-table-wrap">
                    <table className="og-table">
                      <thead>
                        <tr>
                          {cols.map((c) => (
                            <th key={c} scope="col">?{c.replace(/^\?/, "")}</th>
                          ))}
                        </tr>
                      </thead>
                      <tbody>
                        {(sparqlResult.rows ?? []).slice(0, 50).map((row, idx) => (
                          <tr key={idx}>
                            {cols.map((c) => {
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

            <section className="collab-card full">
              <header>
                <div><span className="step">04</span><h2>Materialization Run History, Rollback &amp; SHACL Quarantine ({sortedRuns.length})</h2></div>
                <small>Auditable runs with accepted, quarantined, rollback, and expandable SHACL violation details</small>
              </header>
              {sortedRuns.length === 0 ? (
                <p className="empty">No materialization runs executed yet. Trigger &quot;Run Now&quot; on a plan above to populate Jena TDB2.</p>
              ) : (
                <div tabIndex={0} role="region" aria-label="Materialization run history" className="og-table-wrap">
                  <table className="og-table">
                    <thead>
                      <tr>
                        <th scope="col">Run</th>
                        <th scope="col">Plan</th>
                        <th scope="col">Status</th>
                        <th scope="col">Accepted / Processed</th>
                        <th scope="col">Statements</th>
                        <th scope="col">Quarantined</th>
                        <th scope="col">Executed</th>
                        <th scope="col">Operations</th>
                      </tr>
                    </thead>
                    <tbody>
                      {sortedRuns.slice(0, 20).map((run) => {
                        const accepted = run.acceptedCount ?? run.materializedCount ?? 0;
                        const processed = run.processedCount ?? accepted;
                        const quarantined = run.quarantinedCount ?? 0;
                        const timestamp = run.executedAt || run.startedAt || "";
                        const shortRunId = run.id.replace(/^urn:materialization-run:/i, "").slice(0, 12);
                        const shortPlanId = run.planId.replace(/^urn:materialization-plan:/i, "").slice(0, 12);
                        const isExpanded = expandedRunId === run.id;
                        const isLogsExpanded = expandedLogsRunId === run.id;
                        const qRecords = quarantineByRun[run.id] ?? [];
                        const runLogs = logsByRun[run.id] ?? [];
                        const isFailedRun = /^(FAILED|ERROR)$/i.test(run.status || "");
                        const confirmingRb = confirmRollbackRunId === run.id;
                        return (
                          <Fragment key={run.id}>
                            <tr>
                              <td title={run.id}><code>{shortRunId}</code></td>
                              <td>{planNames.get(run.planId) || shortPlanId}</td>
                              <td>
                                {run.status}
                                {run.errorSummary ? ` — ${run.errorSummary}` : ""}
                              </td>
                              <td>{accepted} / {processed}</td>
                              <td>{run.statementCount ?? "—"}</td>
                              <td>
                                {quarantined > 0 ? (
                                  <button
                                    type="button"
                                    className="btn secondary sm"
                                    aria-expanded={isExpanded}
                                    aria-label={`${quarantined} quarantined in run ${shortRunId} · ${isExpanded ? "Hide" : "Inspect"}`}
                                    onClick={() => void toggleQuarantine(run.id)}
                                  >
                                    {busy === `q-${run.id}` ? "Loading..." : `${quarantined} · ${isExpanded ? "Hide" : "Inspect"}`}
                                  </button>
                                ) : (
                                  "0"
                                )}
                              </td>
                              <td>
                                {timestamp ? `${timestamp.slice(0, 16).replace("T", " ")} UTC` : "—"}
                                {typeof run.durationMs === "number" ? ` (${run.durationMs} ms)` : ""}
                              </td>
                              <td>
                                <div className="og-row-xs">
                                  {isFailedRun ? (
                                    <button
                                      type="button"
                                      className="btn primary sm"
                                      disabled={Boolean(busy) || !(caps.canOperate || caps.canModel)}
                                      aria-label={`Retry run ${shortRunId}`}
                                      onClick={() => void retryRun(run.id)}
                                    >
                                      {busy === `retry-${run.id}` ? "Retrying..." : "Retry"}
                                    </button>
                                  ) : null}
                                  <button
                                    type="button"
                                    className="btn secondary sm"
                                    aria-expanded={isLogsExpanded}
                                    aria-label={`${isLogsExpanded ? "Hide" : "View"} logs for run ${shortRunId}`}
                                    disabled={busy === `logs-${run.id}`}
                                    onClick={() => void toggleLogs(run.id)}
                                  >
                                    {busy === `logs-${run.id}` ? "Loading..." : isLogsExpanded ? "Hide Logs" : "Logs"}
                                  </button>
                                  {run.rollbackAvailable ? (
                                    <>
                                      <button
                                        type="button"
                                        className={`btn ${confirmingRb ? "danger" : "secondary"} sm`}
                                        disabled={Boolean(busy) || !caps.canOperate}
                                        aria-label={confirmingRb ? `Confirm Rollback run ${shortRunId}` : `Rollback run ${shortRunId}`}
                                        onClick={() => void rollbackRun(run.id)}
                                      >
                                        {busy === `rb-${run.id}` ? "Rolling Back..." : confirmingRb ? "Confirm Rollback?" : "Rollback"}
                                      </button>
                                      {confirmingRb ? (
                                        <button
                                          type="button"
                                          className="btn secondary sm"
                                          disabled={Boolean(busy)}
                                          aria-label={`Cancel rollback run ${shortRunId}`}
                                          onClick={() => setConfirmRollbackRunId("")}
                                        >
                                          Cancel
                                        </button>
                                      ) : null}
                                    </>
                                  ) : null}
                                  {graphStoreStatus?.configuration && (run.status === "SUCCEEDED" || run.status === "PARTIAL") ? (
                                    <button
                                      type="button"
                                      className="btn secondary sm"
                                      disabled={Boolean(busy) || !caps.canOperate}
                                      aria-label={`Sync Graph Store for run ${shortRunId}`}
                                      onClick={() => void triggerGraphStoreSync(run.id)}
                                    >
                                      {busy === `sync-${run.id}` ? "Syncing..." : "Sync GSP"}
                                    </button>
                                  ) : null}
                                </div>
                              </td>
                            </tr>
                            {isLogsExpanded ? (
                              <tr>
                                <td colSpan={8}>
                                  {runLogs.length === 0 ? (
                                    <span>No execution logs stored for this run.</span>
                                  ) : (
                                    <div className="og-stack-xs">
                                      {runLogs.map((entry) => (
                                        <div key={entry.id} className="og-text-xs">
                                          <code>[{entry.level || "INFO"} · {entry.stage || "RUN"}]</code>{" "}
                                          {entry.createdAt ? <span>{entry.createdAt.slice(0, 19).replace("T", " ")} UTC · </span> : null}
                                          {entry.eventCode ? <code>{entry.eventCode}</code> : null}{" "}
                                          <span>{entry.message}</span>
                                        </div>
                                      ))}
                                    </div>
                                  )}
                                </td>
                              </tr>
                            ) : null}
                            {isExpanded ? (
                              <tr>
                                <td colSpan={8}>
                                  {qRecords.length === 0 ? (
                                    <span>No quarantined diagnostics stored for this run.</span>
                                  ) : (
                                    <div className="og-stack-sm">
                                      {qRecords.map((qr) => (
                                        <div key={qr.sourceRecordSha256} className="og-callout og-callout-danger">
                                          <div>
                                            <strong>Record SHA-256:</strong> <code>{qr.sourceRecordSha256.slice(0, 20)}…</code>
                                          </div>
                                          <ul className="og-list-compact">
                                            {qr.issues.map((iss, idx) => (
                                              <li key={idx}>
                                                <code title={iss.severity}>[{compactIri(iss.severity || "Violation", project.baseIri)}]</code>{" "}
                                                {iss.focusNode ? <span title={iss.focusNode}>{compactIri(iss.focusNode, project.baseIri)}</span> : null}
                                                {iss.resultPath ? <> · path <code title={iss.resultPath}>{compactIri(iss.resultPath, project.baseIri)}</code></> : null}
                                                : {iss.message || "SHACL constraint violation"}
                                              </li>
                                            ))}
                                          </ul>
                                        </div>
                                      ))}
                                    </div>
                                  )}
                                </td>
                              </tr>
                            ) : null}
                          </Fragment>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}
            </section>

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">05</span><h2>Scheduled Production Policy &amp; Alerts</h2></div>
                  <small>Incremental watermark schedules, quarantine thresholds &amp; alerts</small>
                </header>
                {operationsMetrics ? (
                  <div className="og-row-wrap" role="group" aria-label="Materialization operations telemetry">
                    <span className="og-metric-chip">
                      Runs: {operationsMetrics.runCount}
                    </span>
                    <span className={`og-metric-chip ${operationsMetrics.runCount === 0 || operationsMetrics.successRate >= 0.9 ? "pass" : operationsMetrics.successRate >= 0.5 ? "warn" : "fail"}`}>
                      Success Rate: {Math.round((operationsMetrics.successRate ?? 0) * 100)}%
                    </span>
                    <span className={`og-metric-chip ${activeLocksCount > 0 ? "warn" : ""}`}>
                      Active Locks: {activeLocksCount}
                    </span>
                    <span className={`og-metric-chip ${operationsMetrics.openAlertCount > 0 ? "fail" : "pass"}`}>
                      Open Alerts: {operationsMetrics.openAlertCount}
                    </span>
                  </div>
                ) : null}
                {plans.length === 0 ? (
                  <p className="empty">Create a materialization plan in Step 01 to configure recurring schedules and alert thresholds.</p>
                ) : (
                  <div className="og-stack-md">
                    <form onSubmit={(e) => void saveProductionPolicy(e)} className="og-stack-sm">
                      <fieldset className="og-fieldset-clean" disabled={!caps.canOperate}>
                        <legend className="og-sr-only">Production policy configuration</legend>
                        <div className="og-field">
                          <label htmlFor="mat-pol-plan">Target Materialization Plan</label>
                          <select
                            id="mat-pol-plan"
                            value={policyPlanId}
                            onChange={(e) => {
                              setPolicyPlanId(e.target.value);
                              loadPlanPolicy(e.target.value);
                            }}
                          >
                            {plans.map((p) => (
                              <option key={p.id} value={p.id}>{p.name}</option>
                            ))}
                          </select>
                        </div>
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="mat-pol-schedule">Schedule Mode</label>
                            <select id="mat-pol-schedule" value={scheduleKind} onChange={(e) => setScheduleKind(e.target.value)}>
                              <option value="MANUAL">Manual Trigger Only</option>
                              <option value="INTERVAL">Recurring Interval Schedule</option>
                            </select>
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-pol-interval">Interval (Minutes)</label>
                            <input
                              id="mat-pol-interval"
                              type="number"
                              min={1}
                              max={43200}
                              value={intervalMinutes}
                              disabled={scheduleKind !== "INTERVAL"}
                              onChange={(e) => setIntervalMinutes(Number(e.target.value))}
                            />
                          </div>
                        </div>
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="mat-pol-incremental">Incremental Mode</label>
                            <select id="mat-pol-incremental" value={incrementalMode} onChange={(e) => setIncrementalMode(e.target.value)}>
                              <option value="FULL">Full Snapshot Replacement</option>
                              <option value="WATERMARK">Incremental Watermark</option>
                            </select>
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-pol-pagination">Pagination Mode</label>
                            <select id="mat-pol-pagination" value={paginationMode} onChange={(e) => setPaginationMode(e.target.value)}>
                              <option value="SINGLE">Single Batch Fetch</option>
                              <option value="OFFSET">Offset / Limit Pagination</option>
                            </select>
                          </div>
                        </div>
                        {incrementalMode === "WATERMARK" ? (
                          <div className="og-grid-2">
                            <div className="og-field">
                              <label htmlFor="mat-pol-wm-sel">Watermark Field Selector</label>
                              <input
                                id="mat-pol-wm-sel"
                                value={watermarkSelector}
                                onChange={(e) => setWatermarkSelector(e.target.value)}
                                placeholder="e.g. $.updated_at or updated_at"
                              />
                            </div>
                            <div className="og-field">
                              <label htmlFor="mat-pol-wm-param">API Query Parameter</label>
                              <input
                                id="mat-pol-wm-param"
                                value={watermarkParameter}
                                onChange={(e) => setWatermarkParameter(e.target.value)}
                                placeholder="updatedAfter"
                              />
                            </div>
                          </div>
                        ) : null}
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="mat-pol-cursor">Cursor Strategy</label>
                            <select id="mat-pol-cursor" value={cursorStrategy} onChange={(e) => setCursorStrategy(e.target.value)}>
                              <option value="WATERMARK">Watermark</option>
                              <option value="PRIMARY_KEY">Primary Key</option>
                              <option value="UPDATED_AT">Updated-At Timestamp</option>
                            </select>
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-pol-deletion">Deletion Policy</label>
                            <select id="mat-pol-deletion" value={deletionPolicy} onChange={(e) => setDeletionPolicy(e.target.value)}>
                              <option value="IGNORE">Ignore Missing Records</option>
                              <option value="SOFT_DELETE">Soft Delete</option>
                              <option value="TOMBSTONE">Tombstone Retraction</option>
                            </select>
                          </div>
                        </div>
                        <div className="og-grid-3">
                          <div className="og-field">
                            <label htmlFor="mat-pol-pagesize">Page Size</label>
                            <input
                              id="mat-pol-pagesize"
                              type="number"
                              min={1}
                              max={500}
                              value={pageSize}
                              onChange={(e) => setPageSize(Number(e.target.value))}
                            />
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-pol-maxpages">Max Pages</label>
                            <input
                              id="mat-pol-maxpages"
                              type="number"
                              min={1}
                              max={10000}
                              value={maxPages}
                              onChange={(e) => setMaxPages(Number(e.target.value))}
                            />
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-pol-batchsize">Batch Size</label>
                            <input
                              id="mat-pol-batchsize"
                              type="number"
                              min={1}
                              max={5000}
                              value={batchSize}
                              onChange={(e) => setBatchSize(Number(e.target.value))}
                            />
                          </div>
                        </div>
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="mat-pol-qrate">Max Quarantine Ratio</label>
                            <input
                              id="mat-pol-qrate"
                              type="number"
                              step="0.05"
                              min={0}
                              max={1}
                              value={quarantineRateThreshold}
                              onChange={(e) => setQuarantineRateThreshold(Number(e.target.value))}
                            />
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-pol-streak">Failure Streak Alert</label>
                            <input
                              id="mat-pol-streak"
                              type="number"
                              min={1}
                              max={100}
                              value={failureStreakThreshold}
                              onChange={(e) => setFailureStreakThreshold(Number(e.target.value))}
                            />
                          </div>
                        </div>
                        <div className="og-row-wrap">
                          <button type="submit" className="btn secondary sm" disabled={Boolean(busy) || !caps.canOperate}>
                            {busy === "save-policy" ? "Saving..." : activePolicy ? `Update Policy (${activePolicy.status})` : "Save Production Policy"}
                          </button>
                          {activePolicy ? (
                            activePolicy.status === "PAUSED" ? (
                              <button type="button" className="btn secondary sm" disabled={Boolean(busy) || !caps.canOperate} onClick={() => void togglePolicyState("resume")}>
                                {busy === "pol-resume" ? "Resuming..." : "Resume Schedule"}
                              </button>
                            ) : (
                              <button type="button" className="btn secondary sm" disabled={Boolean(busy) || !caps.canOperate} onClick={() => void togglePolicyState("pause")}>
                                {busy === "pol-pause" ? "Pausing..." : "Pause Schedule"}
                              </button>
                            )
                          ) : null}
                          <button type="button" className="btn primary sm" disabled={Boolean(busy) || !caps.canOperate} onClick={() => void triggerProductionRun()}>
                            {busy === "prod-run" ? "Executing..." : "Run Production Batch"}
                          </button>
                        </div>
                      </fieldset>
                    </form>

                    {alerts.length > 0 ? (
                      <div className="collab-list">
                        {alerts.slice(0, 6).map((al) => (
                          <article key={al.id}>
                            <div className="og-row-between">
                              <span className="og-row-wrap">
                                <b>{al.title}</b>
                                <code>{al.severity} · {al.status}</code>
                              </span>
                              {al.status !== "ACKNOWLEDGED" ? (
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  aria-label={`Acknowledge alert ${al.title}`}
                                  disabled={Boolean(busy) || !caps.canOperate}
                                  onClick={() => void acknowledgeAlert(al.id)}
                                >
                                  {busy === `ack-${al.id}` ? "Saving..." : "Acknowledge"}
                                </button>
                              ) : null}
                            </div>
                            <p>{al.detail}</p>
                          </article>
                        ))}
                      </div>
                    ) : (
                      <p className="og-text-xs og-muted">Zero open production materialization alerts.</p>
                    )}
                  </div>
                )}
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">06</span><h2>External SPARQL Graph Store Sync</h2></div>
                  <small>W3C SPARQL 1.1 Graph Store HTTP Protocol (GSP) synchronization</small>
                </header>
                <div className="og-stack-md">
                  <form onSubmit={(e) => void saveGraphStoreConfig(e)} className="og-stack-sm">
                    <fieldset className="og-fieldset-clean" disabled={!caps.isOwner}>
                      <legend className="og-sr-only">External graph store configuration</legend>
                      <div className="og-field">
                        <label htmlFor="mat-gsp-kind">Graph Store Target Adapter</label>
                        <select id="mat-gsp-kind" value={storeKind} onChange={(e) => setStoreKind(e.target.value)}>
                          <option value="LOCAL">Embedded Apache Jena TDB2 (Local Default)</option>
                          <option value="SPARQL_GSP">External W3C SPARQL 1.1 Graph Store (GSP)</option>
                        </select>
                      </div>
                      {storeKind === "SPARQL_GSP" ? (
                        <>
                          <div className="og-field">
                            <label htmlFor="mat-gsp-endpoint">Graph Store Endpoint URL *</label>
                            <input
                              id="mat-gsp-endpoint"
                              value={gspEndpoint}
                              onChange={(e) => setGspEndpoint(e.target.value)}
                              placeholder="https://fuseki.example.org/dataset/data"
                              autoCorrect="off"
                              autoCapitalize="none"
                              spellCheck={false}
                              required
                            />
                          </div>
                          <div className="og-field">
                            <label htmlFor="mat-gsp-graph">Target Named Graph IRI *</label>
                            <input
                              id="mat-gsp-graph"
                              value={gspGraphIri}
                              onChange={(e) => setGspGraphIri(e.target.value)}
                              placeholder="https://example.org/graphs/materialized"
                              autoCorrect="off"
                              autoCapitalize="none"
                              spellCheck={false}
                              required
                            />
                          </div>
                          <div className="og-grid-3">
                            <div className="og-field">
                              <label htmlFor="mat-gsp-auth">Auth Type</label>
                              <select id="mat-gsp-auth" value={gspAuthType} onChange={(e) => setGspAuthType(e.target.value)}>
                                <option value="NONE">None</option>
                                <option value="BEARER">Bearer Token</option>
                                <option value="BASIC">HTTP Basic</option>
                                <option value="API_KEY">API Key</option>
                              </select>
                            </div>
                            <div className="og-field">
                              <label htmlFor="mat-gsp-user">Username</label>
                              <input
                                id="mat-gsp-user"
                                value={gspUsername}
                                onChange={(e) => setGspUsername(e.target.value)}
                                placeholder="Optional"
                                disabled={gspAuthType !== "BASIC"}
                              />
                            </div>
                            <div className="og-field">
                              <label htmlFor="mat-gsp-alias">Credential Alias</label>
                              <input
                                id="mat-gsp-alias"
                                value={gspCredentialAlias}
                                onChange={(e) => setGspCredentialAlias(e.target.value)}
                                placeholder="GSP_TOKEN"
                                disabled={gspAuthType === "NONE"}
                                required={gspAuthType !== "NONE"}
                              />
                            </div>
                          </div>
                        </>
                      ) : null}
                      <div className="og-row-wrap">
                        <button type="submit" className="btn secondary sm" disabled={Boolean(busy) || !caps.isOwner}>
                          {busy === "save-gsp" ? "Saving..." : "Save Graph Store Target"}
                        </button>
                        {!caps.isOwner ? <span className="og-text-xs og-muted">Requires workspace OWNER role to reconfigure adapter.</span> : null}
                      </div>
                    </fieldset>
                  </form>

                  {graphStoreStatus?.configuration && sortedRuns.length > 0 ? (
                    <div className="og-subpanel">
                      <div className="og-row-between">
                        <span className="og-text-sm">
                          Adapter: <strong>{humanizeEnum(graphStoreStatus.configuration.storeKind)}</strong>
                          {graphStoreStatus.configuration.lastSyncStatus ? <> · Last Sync: <code>{graphStoreStatus.configuration.lastSyncStatus}</code></> : null}
                        </span>
                        <button
                          type="button"
                          className="btn primary sm"
                          disabled={Boolean(busy) || !syncRunId || !caps.canOperate}
                          onClick={() => void triggerGraphStoreSync()}
                        >
                          {busy.startsWith("sync-") ? "Syncing..." : "Sync Latest Run"}
                        </button>
                      </div>
                      {(graphStoreStatus.recentSyncs ?? []).slice(0, 3).map((s) => (
                        <div key={s.id} className="og-text-xs og-muted">
                          <code>{s.status}</code> · {s.statementCount} statements · {s.durationMs} ms
                          {s.errorSummary ? ` — ${s.errorSummary}` : ""}
                        </div>
                      ))}
                    </div>
                  ) : null}
                </div>
              </section>
            </div>
          </>
        )}
      </div>
    </ProductShell>
  );
}
