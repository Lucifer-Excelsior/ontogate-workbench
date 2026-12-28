// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { humanizeEnum, platformApi, projectCapabilities, withProjectContext } from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, ProjectRecord, SolutionSummary } from "../lib/workspace-context";
import { ProductShell } from "../product-shell";

type DataSource = {
  id: string;
  name: string;
  resourceType: string;
  category?: string;
  tags?: string[];
  connectionMode: string;
  endpoint?: string;
  status?: string;
  description?: string;
  mockPayload?: string;
};

type BoundResource = {
  id: string;
  dataSourceId?: string | null;
  name: string;
  resourceType: string;
};

type ConnectionTestResult = {
  id: string;
  status: string;
  detail?: string;
  summary?: string;
  executedAt?: string;
  testedAt?: string;
};

type CredentialReference = {
  alias: string;
  displayName: string;
  status: string;
};

type ConnectionProfile = {
  dataSourceId?: string;
  connectorKind?: string;
  username?: string;
  credentialAlias?: string;
  databaseName?: string;
  schemaName?: string;
  authType?: string;
  openapiUrl?: string;
  connectTimeoutSeconds?: number;
  secretConfigured?: boolean;
};

function validateMockJsonPayload(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) {
    return "Mock JSON payload is required (provide a JSON object or array of records).";
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch (parseErr) {
    return `Invalid MOCK JSON payload: ${parseErr instanceof Error ? parseErr.message : "check JSON syntax"}. Fix the payload and try again.`;
  }
  if (parsed === null || typeof parsed !== "object") {
    return "Invalid MOCK JSON payload: top-level value must be a JSON object or array of records (bare primitives such as numbers, strings, or booleans are not supported).";
  }
  return null;
}

export function DataSourcesPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [solution, setSolution] = useState<SolutionSummary | null>(null);
  const [boundResources, setBoundResources] = useState<BoundResource[]>([]);
  const [sources, setSources] = useState<DataSource[]>([]);
  const [credentials, setCredentials] = useState<CredentialReference[]>([]);
  const [selectedId, setSelectedId] = useState("");
  const [savedProfile, setSavedProfile] = useState<ConnectionProfile | null>(null);
  const [editMockPayload, setEditMockPayload] = useState("");
  const [tests, setTests] = useState<ConnectionTestResult[]>([]);
  const [catalogScope, setCatalogScope] = useState<"ALL" | "BOUND">("ALL");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const contextVersion = useWorkspaceContextVersion();
  const selectedIdRef = useRef("");
  const lastProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  useEffect(() => {
    selectedIdRef.current = selectedId;
  }, [selectedId]);
  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  // Create Data Source form
  const [name, setName] = useState("");
  const [resourceType, setResourceType] = useState("API");
  const [connectionMode, setConnectionMode] = useState("READ_ONLY");
  const [endpoint, setEndpoint] = useState("");
  const [description, setDescription] = useState("");
  const [mockPayload, setMockPayload] = useState('[{"id":"rec-01","name":"Sample Record"}]');

  // Connection profile form
  const [connectorKind, setConnectorKind] = useState("POSTGRESQL");
  const [authType, setAuthType] = useState("NONE");
  const [username, setUsername] = useState("");
  const [credentialAlias, setCredentialAlias] = useState("");
  const [databaseName, setDatabaseName] = useState("");
  const [schemaName, setSchemaName] = useState("public");

  const hydrateProfile = useCallback((profile: ConnectionProfile | null | undefined) => {
    const normalized = profile && profile.connectorKind ? profile : null;
    setSavedProfile(normalized);
    if (!normalized) {
      setConnectorKind("POSTGRESQL");
      setAuthType("NONE");
      setUsername("");
      setCredentialAlias("");
      setDatabaseName("");
      setSchemaName("public");
      return;
    }
    const kind = normalized.connectorKind || "POSTGRESQL";
    setConnectorKind(kind);
    setAuthType(kind === "POSTGRESQL" || kind === "MYSQL" ? "NONE" : (normalized.authType || "NONE"));
    setUsername(normalized.username || "");
    setCredentialAlias(normalized.credentialAlias || "");
    setDatabaseName(normalized.databaseName || "");
    setSchemaName(normalized.schemaName || "public");
  }, []);

  const loadSourceDetails = useCallback(async (sourceId: string) => {
    if (!sourceId) {
      setTests([]);
      setEditMockPayload("");
      hydrateProfile(null);
      return;
    }
    const [history, profile, fullSource] = await Promise.all([
      platformApi<ConnectionTestResult[]>(`/data-sources/${encodeURIComponent(sourceId)}/connection-tests`).catch(() => []),
      platformApi<ConnectionProfile | null>(`/data-sources/${encodeURIComponent(sourceId)}/connection-profile`).catch(() => null),
      platformApi<DataSource | null>(`/data-sources/${encodeURIComponent(sourceId)}`).catch(() => null),
    ]);
    setTests(history);
    if (fullSource?.connectionMode === "MOCK") {
      setEditMockPayload(fullSource.mockPayload || "");
    }
    hydrateProfile(profile);
  }, [hydrateProfile]);

  const loadAll = useCallback(async (preferredId?: string) => {
    setLoading(true);
    setError("");
    try {
      const [ctx, list] = await Promise.all([
        loadActiveWorkspaceContext(),
        platformApi<DataSource[]>("/data-sources"),
      ]);
      const nextProjectId = ctx.project?.id ?? null;
      const projectChanged = lastProjectIdRef.current !== null && lastProjectIdRef.current !== nextProjectId;
      lastProjectIdRef.current = nextProjectId;
      if (projectChanged) {
        setNotice("");
        setError("");
        setName("");
        setResourceType("API");
        setConnectionMode("READ_ONLY");
        setEndpoint("");
        setDescription("");
        setMockPayload('[{"id":"rec-01","name":"Sample Record"}]');
        setCatalogScope("ALL");
      }
      const loadedCaps = projectCapabilities(ctx.project?.roles);
      const creds = loadedCaps.loaded && loadedCaps.canModel
        ? await platformApi<CredentialReference[]>("/data-sources/credentials").catch(() => [])
        : [];
      setProject(ctx.project);
      setSolution(ctx.solution);
      setSources(list);
      setCredentials(creds);
      if (ctx.solution) {
        const ws = await platformApi<{ resources?: BoundResource[] }>(
          `/solutions/${encodeURIComponent(ctx.solution.id)}`,
        ).catch(() => ({ resources: [] }));
        setBoundResources(ws.resources ?? []);
      } else {
        setBoundResources([]);
      }
      const currentSelected = preferredId ?? selectedIdRef.current;
      const picked = currentSelected && list.some((s) => s.id === currentSelected) ? currentSelected : list[0]?.id || "";
      setSelectedId(picked);
      await loadSourceDetails(picked);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load data sources.");
    } finally {
      setLoading(false);
    }
  }, [loadSourceDetails]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      void loadAll("");
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  async function createSource(event: FormEvent) {
    event.preventDefault();
    if (!name.trim()) return;
    if (connectionMode === "MOCK") {
      const mockError = validateMockJsonPayload(mockPayload);
      if (mockError) {
        setNotice("");
        setError(mockError);
        return;
      }
    }
    setBusy("create");
    setError("");
    setNotice("");
    try {
      const created = await platformApi<DataSource>("/data-sources", {
        method: "POST",
        body: JSON.stringify({
          name: name.trim(),
          resourceType,
          category: "RESEARCH_DATA",
          tags: ["governed"],
          connectionMode,
          endpoint: endpoint.trim(),
          description: description.trim(),
          mockPayload: connectionMode === "MOCK" ? mockPayload : "",
        }),
      });
      setNotice(`Registered data source "${created.name}".`);
      setName("");
      setEndpoint("");
      setDescription("");
      setSelectedId(created.id);
      await loadAll(created.id);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to register data source.");
    } finally {
      setBusy("");
    }
  }

  async function saveMockPayloadUpdate() {
    const selectedSrc = sources.find((s) => s.id === selectedId);
    if (!selectedSrc) return;
    const mockError = validateMockJsonPayload(editMockPayload);
    if (mockError) {
      setNotice("");
      setError(mockError);
      return;
    }
    setBusy("update-mock");
    setError("");
    setNotice("");
    try {
      await platformApi<DataSource>(`/data-sources/${encodeURIComponent(selectedSrc.id)}`, {
        method: "PUT",
        body: JSON.stringify({
          name: selectedSrc.name,
          resourceType: selectedSrc.resourceType,
          category: selectedSrc.category || "RESEARCH_DATA",
          tags: selectedSrc.tags || ["governed"],
          status: selectedSrc.status || "ACTIVE",
          connectionMode: "MOCK",
          endpoint: selectedSrc.endpoint || "",
          description: selectedSrc.description || "",
          mockPayload: editMockPayload,
        }),
      });
      setNotice(`Updated MOCK JSON payload on "${selectedSrc.name}". Re-bind or re-run schema discovery if schema fields changed.`);
      await loadAll(selectedSrc.id);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to update MOCK payload.");
    } finally {
      setBusy("");
    }
  }

  const isDatabaseConnector = connectorKind === "POSTGRESQL" || connectorKind === "MYSQL";

  async function registerCredentialAlias() {
    const normalized = credentialAlias.trim().toUpperCase();
    if (!normalized) {
      setError("Enter an UPPER_SNAKE credential alias (e.g. LOCAL_DEMO) first.");
      return;
    }
    setBusy("credential");
    setError("");
    setNotice("");
    try {
      await platformApi("/data-sources/credentials", {
        method: "POST",
        body: JSON.stringify({
          alias: normalized,
          displayName: `Env Alias ${normalized}`,
          status: "ACTIVE",
          description: "Server-side environment secret reference",
        }),
      });
      setCredentialAlias(normalized);
      const creds = await platformApi<CredentialReference[]>("/data-sources/credentials").catch(() => []);
      setCredentials(creds);
      setNotice(`Registered credential alias "${normalized}". Now click "Save Profile" to persist connection settings.`);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to register credential alias.");
    } finally {
      setBusy("");
    }
  }

  async function saveProfile(event: FormEvent) {
    event.preventDefault();
    if (!selectedId) return;
    setBusy("profile");
    setError("");
    setNotice("");
    try {
      const effectiveAuthType = isDatabaseConnector ? "NONE" : authType;
      const normalizedAlias = credentialAlias.trim().toUpperCase();
      const effectiveAlias =
        (isDatabaseConnector || effectiveAuthType !== "NONE") && normalizedAlias
          ? normalizedAlias
          : undefined;
      const saved = await platformApi<ConnectionProfile>(`/data-sources/${encodeURIComponent(selectedId)}/connection-profile`, {
        method: "PUT",
        body: JSON.stringify({
          connectorKind,
          username: username.trim(),
          ...(effectiveAlias ? { credentialAlias: effectiveAlias } : {}),
          databaseName: databaseName.trim(),
          schemaName: schemaName.trim(),
          authType: effectiveAuthType,
          openapiUrl: "",
          connectTimeoutSeconds: 10,
        }),
      });
      hydrateProfile(saved);
      setNotice("Saved connection profile using server-side credential alias.");
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to save connection profile.");
    } finally {
      setBusy("");
    }
  }

  async function runConnectionTest() {
    if (!selectedId) return;
    const selectedSrc = sources.find((s) => s.id === selectedId);
    if (selectedSrc?.connectionMode === "MOCK") {
      const mockError = validateMockJsonPayload(editMockPayload);
      if (mockError) {
        setNotice("");
        setError(mockError);
        return;
      }
    }
    setBusy("test");
    setError("");
    setNotice("");
    try {
      const res = await platformApi<ConnectionTestResult>(`/data-sources/${encodeURIComponent(selectedId)}/connection-tests`, {
        method: "POST",
      });
      const detailText = res.detail || res.summary;
      const summaryMsg = `Connection test status: ${res.status}${detailText ? ` — ${detailText}` : ""}`;
      const passed = /^(PASSED|SUCCEEDED|SUCCESS|OK)$/i.test(res.status || "");
      if (passed) {
        setNotice(summaryMsg);
      } else {
        setError(summaryMsg);
      }
      const history = await platformApi<ConnectionTestResult[]>(
        `/data-sources/${encodeURIComponent(selectedId)}/connection-tests`,
      ).catch(() => []);
      setTests(history);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Connection test failed.");
    } finally {
      setBusy("");
    }
  }

  async function bindToWorkspace() {
    if (!selectedId || !solution) {
      setError("Create a governed workspace from Workspace first to bind a data source.");
      return;
    }
    setBusy("bind");
    setError("");
    setNotice("");
    try {
      await platformApi(`/data-sources/${encodeURIComponent(selectedId)}/bindings`, {
        method: "POST",
        body: JSON.stringify({ solutionId: solution.id }),
      });
      const ws = await platformApi<{ resources?: BoundResource[] }>(
        `/solutions/${encodeURIComponent(solution.id)}`,
      ).catch(() => ({ resources: [] }));
      setBoundResources(ws.resources ?? []);
      setNotice(`Bound data source to workspace "${solution.name}". Continue to 02. Semantic Mappings.`);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to bind data source.");
    } finally {
      setBusy("");
    }
  }

  const boundSourceIds = useMemo(() => {
    const ids = new Set<string>();
    for (const r of boundResources) {
      if (r.dataSourceId) ids.add(r.dataSourceId);
      const byName = sources.find((s) => s.name === r.name);
      if (byName) ids.add(byName.id);
    }
    return ids;
  }, [boundResources, sources]);

  const displayedSources = useMemo(
    () => (catalogScope === "BOUND" ? sources.filter((s) => boundSourceIds.has(s.id)) : sources),
    [sources, catalogScope, boundSourceIds],
  );

  const caps = projectCapabilities(project?.roles);
  const selected = sources.find((s) => s.id === selectedId) ?? null;
  const isSelectedMock = selected?.connectionMode === "MOCK";
  const isSelectedReadOnly = selected?.connectionMode === "READ_ONLY";
  const isSelectedBound = Boolean(selected && boundSourceIds.has(selected.id));
  const requiresProfileBeforeBind = Boolean(isSelectedReadOnly && !savedProfile);

  return (
    <ProductShell
      active="data-sources"
      title="Data Sources"
      actions={
        boundResources.length > 0 ? (
          <Link prefetch={false} href={withProjectContext("/mappings", project?.id || "")} className="btn secondary">
            02. Semantic Mappings ({boundResources.length} bound) →
          </Link>
        ) : undefined
      }
    >
      <div className="og-page">
        {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
        {notice ? <div className="alert success" role="status">{notice}</div> : null}

        <div className="collab-grid">
          <section className="collab-card">
            <header>
              <div><span className="step">01</span><h2>Register Governed Data Source</h2></div>
              <small>PostgreSQL, HTTP/OpenAPI, SPARQL, or offline Mock JSON</small>
            </header>
            <form onSubmit={(e) => void createSource(e)} className="og-stack-md">
              <fieldset className="og-fieldset-clean" disabled={!caps.canModel}>
                <legend className="og-sr-only">Register data source form</legend>
                <div className="og-field">
                  <label htmlFor="ds-name">Data Source Name *</label>
                  <input
                    id="ds-name"
                    dir="auto"
                    value={name}
                    onChange={(e) => setName(e.target.value)}
                    placeholder="e.g. Research PostgreSQL Catalog"
                    required
                  />
                </div>
                <div className="og-grid-2">
                  <div className="og-field">
                    <label htmlFor="ds-resource-type">Resource Type</label>
                    <select
                      id="ds-resource-type"
                      value={resourceType}
                      onChange={(e) => {
                        const next = e.target.value;
                        setResourceType(next);
                        if (next === "DATABASE") setConnectorKind("POSTGRESQL");
                        else if (next === "API") setConnectorKind("HTTP_OPENAPI");
                      }}
                    >
                      <option value="API">REST / HTTP API</option>
                      <option value="DATABASE">Relational Database (JDBC)</option>
                      <option value="FILE">Structured File</option>
                      <option value="DOCUMENT">Document Corpus</option>
                      <option value="KNOWLEDGE_BASE">Knowledge Base</option>
                      <option value="BUSINESS_SYSTEM">Business System</option>
                    </select>
                  </div>
                  <div className="og-field">
                    <label htmlFor="ds-connection-mode">Connection Mode</label>
                    <select id="ds-connection-mode" value={connectionMode} onChange={(e) => setConnectionMode(e.target.value)}>
                      <option value="READ_ONLY">Read-Only (Live Connector)</option>
                      <option value="MOCK">Mock Fixture (Offline JSON Payload)</option>
                      <option value="READ_WRITE">Read / Write</option>
                    </select>
                  </div>
                </div>
                {connectionMode !== "MOCK" ? (
                  <div className="og-field">
                    <label htmlFor="ds-endpoint">Endpoint URL / JDBC URI</label>
                    <input
                      id="ds-endpoint"
                      value={endpoint}
                      onChange={(e) => setEndpoint(e.target.value)}
                      placeholder="e.g. jdbc:postgresql://postgres:5432/ontogate"
                      autoCorrect="off"
                      autoCapitalize="none"
                      spellCheck={false}
                    />
                  </div>
                ) : null}
                <div className="og-field">
                  <label htmlFor="ds-description">Description</label>
                  <input
                    id="ds-description"
                    dir="auto"
                    value={description}
                    onChange={(e) => setDescription(e.target.value)}
                    placeholder="Optional dataset scope"
                  />
                </div>
                {connectionMode === "MOCK" ? (
                  <div className="og-field">
                    <label htmlFor="ds-mock-payload">Mock JSON Array / Object Payload *</label>
                    <textarea
                      id="ds-mock-payload"
                      className="og-mono-editor"
                      value={mockPayload}
                      onChange={(e) => setMockPayload(e.target.value)}
                      rows={4}
                      placeholder='[{"id":"r-1","name":"Record A"}]'
                      required
                    />
                  </div>
                ) : null}
                <button type="submit" className="btn primary" disabled={Boolean(busy) || !caps.canModel}>
                  {busy === "create" ? "Registering..." : "Register Data Source"}
                </button>
              </fieldset>
            </form>

            <div className="og-row-between">
              <span className="og-strong-label">
                Catalog ({displayedSources.length})
              </span>
              <div>
                <label htmlFor="ds-catalog-scope" className="og-sr-only">Filter data source catalog</label>
                <select
                  id="ds-catalog-scope"
                  className="og-inline-select"
                  value={catalogScope}
                  onChange={(e) => setCatalogScope(e.target.value as "ALL" | "BOUND")}
                >
                  <option value="ALL">All Catalog ({sources.length})</option>
                  <option value="BOUND">Bound to Workspace ({boundSourceIds.size})</option>
                </select>
              </div>
            </div>

            <div className="collab-list">
              {loading ? <p className="empty">Loading data sources...</p> : displayedSources.length === 0 ? (
                <p className="empty">
                  {catalogScope === "BOUND"
                    ? "No data sources bound to the active workspace yet."
                    : "No data sources registered yet."}
                </p>
              ) : (
                displayedSources.map((src) => {
                  const selectSource = () => {
                    setSelectedId(src.id);
                    void loadSourceDetails(src.id).catch((reason) => {
                      setError(reason instanceof Error ? reason.message : "Failed to load connection profile.");
                    });
                  };
                  const bound = boundSourceIds.has(src.id);
                  const isSelected = src.id === selectedId;
                  return (
                    <div
                      key={src.id}
                      role="button"
                      tabIndex={0}
                      aria-pressed={isSelected}
                      className={isSelected ? "selected" : ""}
                      onClick={selectSource}
                      onKeyDown={(event) => {
                        if (event.key === "Enter" || event.key === " ") {
                          event.preventDefault();
                          selectSource();
                        }
                      }}
                    >
                      <div>
                        <b>{src.name}</b>
                        <span className="og-row-xs">
                          {bound ? <span className="og-role-chip">Bound</span> : null}
                          <code>{humanizeEnum(src.resourceType)} · {humanizeEnum(src.connectionMode)}</code>
                        </span>
                      </div>
                      <p className="og-iri-text">{src.endpoint || (src.connectionMode === "MOCK" ? "Inline Mock JSON payload" : "No endpoint set")}</p>
                    </div>
                  );
                })
              )}
            </div>
          </section>

          <section className="collab-card">
            <header>
              <div><span className="step">02</span><h2>Connection Profile, Test &amp; Workspace Binding</h2></div>
              <small>Secrets are referenced by server-side alias only</small>
            </header>
            {!selected ? (
              <p className="empty">Select a data source on the left to configure its profile, test connectivity, and bind it to your active workspace.</p>
            ) : (
              <div className="og-stack-md">
                <div className="og-row-between">
                  <span>
                    Selected: <strong>{selected.name}</strong> (<code>{humanizeEnum(selected.connectionMode)}</code>)
                  </span>
                  {isSelectedBound ? <span className="og-role-chip">Bound to Active Workspace ✓</span> : null}
                </div>

                {isSelectedMock ? (
                  <div className="og-subpanel">
                    <div className="og-text-base og-secondary-ink">
                      <strong>Offline Mock Fixture Mode:</strong> No external database credentials or connection profiles are needed. Edit or validate the inline JSON payload and bind this source directly to your workspace for schema discovery and ABox materialization.
                    </div>
                    <div className="og-field">
                      <label htmlFor="ds-edit-mock-payload">Mock JSON Payload</label>
                      <textarea
                        id="ds-edit-mock-payload"
                        className="og-mono-editor"
                        rows={5}
                        value={editMockPayload}
                        disabled={!caps.canModel}
                        onChange={(e) => setEditMockPayload(e.target.value)}
                      />
                    </div>
                    <div className="og-row-wrap">
                      <button type="button" className="btn secondary" disabled={Boolean(busy) || !caps.canModel} onClick={() => void saveMockPayloadUpdate()}>
                        {busy === "update-mock" ? "Saving..." : "Save Mock Payload"}
                      </button>
                      <button type="button" className="btn secondary" disabled={Boolean(busy) || !caps.canModel} onClick={() => void runConnectionTest()}>
                        {busy === "test" ? "Validating..." : "Validate Mock Payload"}
                      </button>
                      <button type="button" className="btn primary" disabled={!solution || Boolean(busy) || !caps.canModel} onClick={() => void bindToWorkspace()}>
                        {busy === "bind" ? "Binding..." : solution ? `Bind to "${solution.name}"` : "No Workspace Bound"}
                      </button>
                    </div>
                  </div>
                ) : (
                  <form onSubmit={(e) => void saveProfile(e)} className="og-stack-sm">
                    <fieldset className="og-fieldset-clean" disabled={!caps.canModel}>
                      <legend className="og-sr-only">Connection profile configuration</legend>
                      <div className="og-grid-3">
                        <div className="og-field">
                          <label htmlFor="ds-connector-kind">Connector Kind (Live)</label>
                          <select
                            id="ds-connector-kind"
                            value={connectorKind}
                            onChange={(e) => {
                              const next = e.target.value;
                              setConnectorKind(next);
                              if (next === "POSTGRESQL" || next === "MYSQL") setAuthType("NONE");
                            }}
                          >
                            <option value="POSTGRESQL">PostgreSQL</option>
                            <option value="MYSQL">MySQL</option>
                            <option value="HTTP_OPENAPI">HTTP / OpenAPI</option>
                            <option value="SPARQL_ENDPOINT">SPARQL Endpoint</option>
                          </select>
                        </div>
                        <div className="og-field">
                          <label htmlFor="ds-auth-type">Auth Type</label>
                          <select
                            id="ds-auth-type"
                            value={isDatabaseConnector ? "NONE" : authType}
                            onChange={(e) => setAuthType(e.target.value)}
                            disabled={isDatabaseConnector}
                          >
                            <option value="NONE">None{isDatabaseConnector ? " (DB password via alias)" : ""}</option>
                            {!isDatabaseConnector ? <option value="BASIC">HTTP Basic</option> : null}
                            {!isDatabaseConnector ? <option value="BEARER">Bearer Token</option> : null}
                            {!isDatabaseConnector ? <option value="API_KEY">API Key Header</option> : null}
                          </select>
                        </div>
                        <div className="og-field">
                          <label htmlFor="ds-cred-alias">Credential Alias {isDatabaseConnector ? "*" : "(optional)"}</label>
                          <input
                            id="ds-cred-alias"
                            list="ontogate-cred-aliases"
                            value={credentialAlias}
                            onChange={(e) => setCredentialAlias(e.target.value)}
                            placeholder={isDatabaseConnector ? "e.g. LOCAL_DEMO" : "Optional (UPPER_SNAKE)"}
                            autoCorrect="off"
                            autoCapitalize="none"
                            spellCheck={false}
                            required={isDatabaseConnector}
                          />
                          <datalist id="ontogate-cred-aliases">
                            {credentials.map((c) => <option key={c.alias} value={c.alias}>{c.displayName}</option>)}
                          </datalist>
                        </div>
                      </div>
                      <div className="og-grid-3">
                        <div className="og-field">
                          <label htmlFor="ds-username">Username</label>
                          <input id="ds-username" value={username} onChange={(e) => setUsername(e.target.value)} placeholder="Username" autoCorrect="off" autoCapitalize="none" spellCheck={false} />
                        </div>
                        <div className="og-field">
                          <label htmlFor="ds-database">Database</label>
                          <input id="ds-database" value={databaseName} onChange={(e) => setDatabaseName(e.target.value)} placeholder="Database" autoCorrect="off" autoCapitalize="none" spellCheck={false} />
                        </div>
                        <div className="og-field">
                          <label htmlFor="ds-schema">Schema</label>
                          <input id="ds-schema" value={schemaName} onChange={(e) => setSchemaName(e.target.value)} placeholder="Schema" autoCorrect="off" autoCapitalize="none" spellCheck={false} />
                        </div>
                      </div>
                      {requiresProfileBeforeBind ? (
                        <div className="og-sod-badge">
                          Save a Connection Profile before binding this Read-Only source to the workspace.
                        </div>
                      ) : null}
                      <div className="og-row-wrap">
                        <button type="button" className="btn secondary" disabled={Boolean(busy) || !credentialAlias.trim() || !caps.canModel} onClick={() => void registerCredentialAlias()}>
                          {busy === "credential" ? "Registering Alias..." : "Register Alias"}
                        </button>
                        <button type="submit" className="btn secondary" disabled={Boolean(busy) || !caps.canModel}>
                          {busy === "profile" ? "Saving..." : savedProfile ? "Update Profile ✓" : "Save Profile"}
                        </button>
                        <button type="button" className="btn secondary" disabled={Boolean(busy) || requiresProfileBeforeBind || !caps.canModel} onClick={() => void runConnectionTest()}>
                          {busy === "test" ? "Testing..." : "Test Connection"}
                        </button>
                        <button
                          type="button"
                          className="btn primary"
                          disabled={!solution || Boolean(busy) || requiresProfileBeforeBind || !caps.canModel}
                          onClick={() => void bindToWorkspace()}
                        >
                          {busy === "bind" ? "Binding..." : solution ? `Bind to "${solution.name}"` : "No Workspace Bound"}
                        </button>
                      </div>
                    </fieldset>
                  </form>
                )}

                {tests.length > 0 ? (
                  <div className="collab-list">
                    {tests.slice(0, 5).map((t) => (
                      <article key={t.id}>
                        <div><b>Connectivity Check</b><code>{t.status}</code></div>
                        <footer><span>{t.detail || t.summary || "Completed"}</span><span>{(t.executedAt || t.testedAt)?.slice(0, 19) || ""}</span></footer>
                      </article>
                    ))}
                  </div>
                ) : null}
              </div>
            )}
          </section>
        </div>
      </div>
    </ProductShell>
  );
}
