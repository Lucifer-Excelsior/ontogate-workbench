// SPDX-License-Identifier: Apache-2.0
"use client";

import { FormEvent, useCallback, useEffect, useRef, useState } from "react";
import { humanizeEnum, platformApi, projectCapabilities } from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, ProjectRecord } from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";
import { connectionTestSucceeded, providerPreset, PROVIDERS } from "./provider-presets";

type ModelConnection = {
  id: string;
  name: string;
  providerKind: string;
  endpoint?: string;
  modelName: string;
  credentialAlias?: string;
  status: string;
  secretConfigured?: boolean;
};

type ConnectionTest = {
  id: string;
  status: string;
  summary?: string;
  errorCategory?: string | null;
  errorSummary?: string | null;
  httpStatus?: number | null;
  latencyMs?: number | null;
  testedAt?: string;
};

export function ModelConnectionsPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [connections, setConnections] = useState<ModelConnection[]>([]);
  const [latestTest, setLatestTest] = useState<Record<string, ConnectionTest>>({});
  const [confirmArchiveId, setConfirmArchiveId] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingStatus, setEditingStatus] = useState("ACTIVE");
  const [name, setName] = useState("Local Deterministic Engine");
  const [providerKind, setProviderKind] = useState("LOCAL_DETERMINISTIC");
  const [endpoint, setEndpoint] = useState("");
  const [modelName, setModelName] = useState("local-deterministic");
  const [credentialAlias, setCredentialAlias] = useState("");
  const lastProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  const resetForm = useCallback(() => {
    setEditingId(null);
    setEditingStatus("ACTIVE");
    setName("Local Deterministic Engine");
    setProviderKind("LOCAL_DETERMINISTIC");
    setEndpoint("");
    setModelName("local-deterministic");
    setCredentialAlias("");
  }, []);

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
        setLatestTest({});
        setConfirmArchiveId("");
        resetForm();
      }
      setProject(ctx.project);
      if (!ctx.project) {
        setConnections([]);
        return;
      }
      const list = await platformApi<ModelConnection[]>(
        `/projects/${encodeURIComponent(ctx.project.id)}/model-connections`,
      );
      setConnections(list);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load model connections.");
    } finally {
      setLoading(false);
    }
  }, [resetForm]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setLatestTest({});
      setConfirmArchiveId("");
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  function onProviderChange(nextKind: string) {
    setProviderKind(nextKind);
    const preset = providerPreset(nextKind);
    if (preset) {
      setEndpoint(preset.endpoint);
      setCredentialAlias(preset.alias);
      setModelName(preset.model);
    }
  }

  function beginEdit(conn: ModelConnection) {
    setEditingId(conn.id);
    setEditingStatus(conn.status || "ACTIVE");
    setName(conn.name);
    setProviderKind(conn.providerKind);
    setEndpoint(conn.endpoint || "");
    setModelName(conn.modelName);
    setCredentialAlias(conn.credentialAlias || "");
    setError("");
    setNotice("");
  }

  async function saveConnection(event: FormEvent) {
    event.preventDefault();
    if (!project || !name.trim() || !modelName.trim()) return;
    setBusy(editingId ? "update" : "create");
    setError("");
    setNotice("");
    try {
      const payload = {
        name: name.trim(),
        providerKind,
        endpoint: endpoint.trim() || null,
        modelName: modelName.trim(),
        credentialAlias: credentialAlias.trim() || null,
        timeoutSeconds: 60,
        temperature: 0.2,
        maxOutputTokens: 600,
        retryCount: 1,
        environmentScope: "PRODUCTION_ELIGIBLE",
        status: editingId ? editingStatus : "ACTIVE",
      };
      if (editingId) {
        await platformApi(`/model-connections/${encodeURIComponent(editingId)}`, {
          method: "PUT",
          body: JSON.stringify(payload),
        });
        setNotice(`Updated model connection "${name.trim()}".`);
        resetForm();
      } else {
        await platformApi(`/projects/${encodeURIComponent(project.id)}/model-connections`, {
          method: "POST",
          body: JSON.stringify(payload),
        });
        setNotice(`Registered model connection "${name.trim()}".`);
      }
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : editingId ? "Failed to update model connection." : "Failed to register model connection.");
    } finally {
      setBusy("");
    }
  }

  async function testConnection(id: string) {
    setBusy(`test-${id}`);
    setError("");
    setNotice("");
    try {
      const res = await platformApi<ConnectionTest>(`/model-connections/${encodeURIComponent(id)}/connection-tests`, {
        method: "POST",
      });
      setLatestTest((prev) => ({ ...prev, [id]: res }));
      const latencyText = typeof res.latencyMs === "number" ? ` (${res.latencyMs} ms)` : "";
      const detailText = res.errorSummary || res.summary || "";
      if (connectionTestSucceeded(res.status)) {
        setNotice(`Connection test succeeded: ${res.status}${latencyText}${detailText ? ` — ${detailText}` : ""}`);
      } else {
        setError(`Connection test ${res.status}${latencyText}${detailText ? ` — ${detailText}` : ""}`);
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Connectivity probe failed.");
    } finally {
      setBusy("");
    }
  }

  async function archiveConnection(id: string) {
    setBusy(`archive-${id}`);
    setError("");
    try {
      await platformApi(`/model-connections/${encodeURIComponent(id)}/archive`, { method: "POST" });
      setConfirmArchiveId("");
      setNotice("Archived model connection.");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to archive connection.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(project?.roles);
  const activePreset = providerPreset(providerKind);

  return (
    <ProductShell active="model-connections" title="Model Connections">
      <div className="og-page">
        {loading && !project ? (
          <ProductPageState kind="loading" title="Loading Model Connections" detail="Fetching project LLM provider registrations." compact />
        ) : !project ? (
          <ProductPageState kind="empty" title="No Workspace Selected" detail="Create a governed workspace from Workspace first." actionLabel="Open Workspace" actionHref="/" compact />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}
            {!caps.isOwner ? (
              <div className="og-callout og-callout-info">
                <span>
                  <strong>Read-only view:</strong> Workspace <code>OWNER</code> role is required to register, edit, test, or archive model connections.
                </span>
              </div>
            ) : null}

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">01</span><h2>{editingId ? "Edit Model Connection" : "Register LLM / Deterministic Provider"}</h2></div>
                  <small>API keys are referenced by server-side env alias only</small>
                </header>
                <form onSubmit={(e) => void saveConnection(e)}>
                  <fieldset className="og-fieldset-clean" disabled={Boolean(busy) || !caps.isOwner}>
                    <div className="og-field">
                      <label htmlFor="og-mc-name">Connection Name *</label>
                      <input
                        id="og-mc-name"
                        dir="auto"
                        value={name}
                        onChange={(e) => setName(e.target.value)}
                        required
                      />
                    </div>
                    <div className="og-field">
                      <label htmlFor="og-mc-provider">Provider Protocol</label>
                      <select
                        id="og-mc-provider"
                        value={providerKind}
                        onChange={(e) => onProviderChange(e.target.value)}
                      >
                        {PROVIDERS.map((p) => (
                          <option key={p.value} value={p.value}>{p.label}</option>
                        ))}
                      </select>
                    </div>
                    {activePreset ? (
                      <p className="og-text-sm og-secondary-ink">{activePreset.protocol}</p>
                    ) : null}
                    <div className="og-grid-2">
                      <div className="og-field">
                        <label htmlFor="og-mc-model">Model ID *</label>
                        <input
                          id="og-mc-model"
                          className="og-mono-editor"
                          value={modelName}
                          onChange={(e) => setModelName(e.target.value)}
                          placeholder="e.g. gpt-4o-mini or llama3"
                          required
                        />
                      </div>
                      <div className="og-field">
                        <label htmlFor="og-mc-alias">Server Credential Alias</label>
                        <input
                          id="og-mc-alias"
                          className="og-mono-editor"
                          value={credentialAlias}
                          onChange={(e) => setCredentialAlias(e.target.value)}
                          placeholder="e.g. OPENAI_API_KEY"
                        />
                      </div>
                    </div>
                    <div className="og-field">
                      <label htmlFor="og-mc-endpoint">Endpoint URL (optional for Local Deterministic)</label>
                      <input
                        id="og-mc-endpoint"
                        className="og-mono-editor"
                        value={endpoint}
                        onChange={(e) => setEndpoint(e.target.value)}
                        placeholder="https://api.openai.com/v1"
                      />
                    </div>
                    <div className="og-row-wrap">
                      <button type="submit" className="btn primary">
                        {busy === "update"
                          ? "Updating..."
                          : busy === "create"
                            ? "Saving..."
                            : editingId
                              ? "Update Connection"
                              : "Register Connection"}
                      </button>
                      {editingId ? (
                        <button type="button" className="btn secondary" onClick={resetForm}>
                          Cancel Edit
                        </button>
                      ) : null}
                    </div>
                  </fieldset>
                </form>
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Registered Connections ({connections.length})</h2></div>
                  <small>Verify connectivity without sending project data</small>
                </header>
                <div className="collab-list">
                  {connections.length === 0 ? (
                    <p className="empty">No model connections registered yet.</p>
                  ) : (
                    connections.map((conn) => {
                      const test = latestTest[conn.id];
                      const confirming = confirmArchiveId === conn.id;
                      return (
                        <article key={conn.id}>
                          <div className="og-row-between">
                            <span className="og-row-xs">
                              <b>{conn.name}</b>
                              <code>{humanizeEnum(conn.providerKind)}</code>
                              <code>{humanizeEnum(conn.status)}</code>
                            </span>
                            <div className="og-row-xs">
                              {conn.status !== "ARCHIVED" ? (
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  aria-label={`Edit ${conn.name}`}
                                  disabled={Boolean(busy) || !caps.isOwner}
                                  onClick={() => beginEdit(conn)}
                                >
                                  Edit
                                </button>
                              ) : null}
                              <button
                                type="button"
                                className="btn secondary sm"
                                aria-label={`Test ${conn.name}`}
                                disabled={Boolean(busy) || !caps.isOwner}
                                onClick={() => void testConnection(conn.id)}
                              >
                                {busy === `test-${conn.id}` ? "Testing..." : "Test"}
                              </button>
                              {conn.status !== "ARCHIVED" ? (
                                confirming ? (
                                  <>
                                    <button
                                      type="button"
                                      className="btn danger-solid sm"
                                      aria-label={`Confirm Archive ${conn.name}`}
                                      disabled={Boolean(busy) || !caps.isOwner}
                                      onClick={() => void archiveConnection(conn.id)}
                                    >
                                      {busy === `archive-${conn.id}` ? "Archiving..." : "Confirm Archive?"}
                                    </button>
                                    <button
                                      type="button"
                                      className="btn secondary sm"
                                      aria-label={`Cancel archive ${conn.name}`}
                                      disabled={Boolean(busy)}
                                      onClick={() => setConfirmArchiveId("")}
                                    >
                                      Cancel
                                    </button>
                                  </>
                                ) : (
                                  <button
                                    type="button"
                                    className="btn secondary sm"
                                    aria-label={`Archive ${conn.name}`}
                                    disabled={Boolean(busy) || !caps.isOwner}
                                    onClick={() => setConfirmArchiveId(conn.id)}
                                  >
                                    Archive
                                  </button>
                                )
                              ) : null}
                            </div>
                          </div>
                          <footer>
                            <span>Model: <code>{conn.modelName}</code> · Secret: {conn.secretConfigured ? "Configured" : "None"}</span>
                            {test ? (
                              <span className={`og-metric-chip ${connectionTestSucceeded(test.status) ? "pass" : "fail"}`}>
                                Probe: {connectionTestSucceeded(test.status) ? "OK" : test.status}
                                {typeof test.latencyMs === "number" ? ` · ${test.latencyMs} ms` : ""}
                              </span>
                            ) : null}
                          </footer>
                          {test?.errorSummary ? (
                            <div className="og-callout og-callout-danger">
                              <span>{test.errorSummary}</span>
                            </div>
                          ) : null}
                        </article>
                      );
                    })
                  )}
                </div>
              </section>
            </div>
          </>
        )}
      </div>
    </ProductShell>
  );
}
