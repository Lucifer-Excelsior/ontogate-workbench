// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { compactIri, humanizeEnum, platformApi, projectCapabilities, withProjectContext } from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, ProjectRecord, SolutionSummary } from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";

type BoundResource = { id: string; name: string; resourceType: string; connectionMode?: string; endpoint?: string };
type DiscoveryRecord = {
  id: string;
  resourceId: string;
  documentTitle?: string;
  fields?: Array<{ selector: string; name: string; dataType?: string }>;
  operations?: Array<{ responseFields?: Array<{ selector: string; name: string; dataType?: string }> }>;
};
type SemanticMapping = {
  id: string;
  resourceId: string;
  sourceSelector: string;
  targetIri: string;
  mappingKind?: string;
  targetClassIri?: string | null;
  lookupSelector?: string | null;
  transformExpression?: string | null;
};
type SolutionWorkspace = {
  solution: SolutionSummary;
  resources: BoundResource[];
  mappings: SemanticMapping[];
};
type GraphNode = { id: string; label: string; kind: string };
type CatalogPage = { items?: Array<{ id: string; label: string; kind: string }> };

// Exact transformExpression tokens evaluated by MaterializationService#transform(...)
const SCALAR_TRANSFORMS: Array<{ value: string; label: string }> = [
  { value: "", label: "Identity / Property rdfs:range (default)" },
  { value: "toInteger", label: "Integer (toInteger · xsd:integer)" },
  { value: "toDecimal", label: "Decimal (toDecimal · xsd:decimal)" },
  { value: "toBoolean", label: "Boolean (toBoolean · xsd:boolean)" },
  { value: "toDateTime", label: "ISO-8601 UTC DateTime (toDateTime · xsd:dateTime)" },
  { value: "toString", label: "Lexical String (toString · xsd:string)" },
  { value: "trim", label: "Trim Whitespace (trim)" },
  { value: "toLowerCase", label: "Lowercase Normalization (toLowerCase)" },
];

export function MappingsPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [workspace, setWorkspace] = useState<SolutionWorkspace | null>(null);
  const [discoveries, setDiscoveries] = useState<DiscoveryRecord[]>([]);
  const [ontologyNodes, setOntologyNodes] = useState<GraphNode[]>([]);
  const [confirmDeleteId, setConfirmDeleteId] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  const [resourceId, setResourceId] = useState("");
  const [inlineSchemaDoc, setInlineSchemaDoc] = useState("");
  const [sourceSelector, setSourceSelector] = useState("");
  const [targetIri, setTargetIri] = useState("");
  const [targetClassIri, setTargetClassIri] = useState("");
  const [mappingKind, setMappingKind] = useState<"SCALAR" | "RELATIONSHIP">("SCALAR");
  const [lookupSelector, setLookupSelector] = useState("");
  const [transformExpression, setTransformExpression] = useState("");
  const [selectorFilter, setSelectorFilter] = useState("");
  const [pickedDiscoveredSelector, setPickedDiscoveredSelector] = useState("");
  const lastProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  const discoveredFields = useMemo(() => {
    const scopedDiscoveries = resourceId
      ? discoveries.filter((d) => d.resourceId === resourceId)
      : discoveries;
    const list = scopedDiscoveries.length > 0 ? scopedDiscoveries : discoveries;
    const seen = new Set<string>();
    const items: Array<{ key: string; selector: string; dataType?: string; label: string }> = [];
    for (const d of list) {
      const allFields = [
        ...(d.fields ?? []),
        ...(d.operations ?? []).flatMap((op) => op.responseFields ?? []),
      ];
      for (const f of allFields) {
        if (!f.selector || seen.has(f.selector)) continue;
        seen.add(f.selector);
        items.push({
          key: `${d.id}::${f.selector}`,
          selector: f.selector,
          dataType: f.dataType,
          label: f.dataType ? `${f.selector} (${f.dataType})` : f.selector,
        });
      }
    }
    return items;
  }, [discoveries, resourceId]);

  const filteredDiscoveredFields = useMemo(() => {
    const q = selectorFilter.trim().toLowerCase();
    if (!q) return discoveredFields;
    return discoveredFields.filter((f) => f.label.toLowerCase().includes(q));
  }, [discoveredFields, selectorFilter]);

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
        setInlineSchemaDoc("");
        setSourceSelector("");
        setTargetIri("");
        setTargetClassIri("");
        setMappingKind("SCALAR");
        setLookupSelector("");
        setTransformExpression("");
        setSelectorFilter("");
        setPickedDiscoveredSelector("");
        setConfirmDeleteId("");
        setResourceId("");
      }
      setProject(ctx.project);
      if (!ctx.solution || !ctx.project) {
        setWorkspace(null);
        return;
      }
      const sid = encodeURIComponent(ctx.solution.id);
      const pid = encodeURIComponent(ctx.project.id);
      const [ws, disc, graph, clsCat, objCat, dataCat] = await Promise.all([
        platformApi<SolutionWorkspace>(`/solutions/${sid}`),
        platformApi<DiscoveryRecord[]>(`/solutions/${sid}/discoveries`).catch(() => []),
        platformApi<{ nodes: GraphNode[] }>(`/projects/${pid}/graph`).catch(() => ({ nodes: [] })),
        platformApi<CatalogPage>(`/projects/${pid}/entity-catalog?kind=CLASS&offset=0&limit=100`).catch(() => ({ items: [] })),
        platformApi<CatalogPage>(`/projects/${pid}/entity-catalog?kind=OBJECT_PROPERTY&offset=0&limit=100`).catch(() => ({ items: [] })),
        platformApi<CatalogPage>(`/projects/${pid}/entity-catalog?kind=DATATYPE_PROPERTY&offset=0&limit=100`).catch(() => ({ items: [] })),
      ]);
      setWorkspace(ws);
      setDiscoveries(disc);
      const mergedNodes = new Map<string, GraphNode>();
      for (const n of [
        ...(graph.nodes ?? []),
        ...(clsCat.items ?? []),
        ...(objCat.items ?? []),
        ...(dataCat.items ?? []),
      ]) {
        if (n?.id && !mergedNodes.has(n.id)) {
          mergedNodes.set(n.id, { id: n.id, label: n.label || n.id, kind: n.kind });
        }
      }
      setOntologyNodes(Array.from(mergedNodes.values()));
      setResourceId((prev) =>
        !projectChanged && prev && ws.resources.some((r) => r.id === prev) ? prev : ws.resources[0]?.id || "",
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load semantic mappings.");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setSelectorFilter("");
      setPickedDiscoveredSelector("");
      setConfirmDeleteId("");
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  function inferTransformForField(selector: string) {
    const matched = discoveredFields.find((f) => f.selector === selector);
    const dt = (matched?.dataType || "").toLowerCase();
    if (dt === "integer" || dt === "int" || dt === "long" || dt === "int64") return "toInteger";
    if (dt === "number" || dt === "decimal" || dt === "float" || dt === "double" || dt === "numeric") return "toDecimal";
    if (dt === "boolean" || dt === "bool") return "toBoolean";
    if (dt.includes("datetime") || dt.includes("timestamp")) return "toDateTime";
    return "";
  }

  async function runDiscovery(rid: string) {
    if (!workspace) return;
    setBusy(`discover-${rid}`);
    setError("");
    setNotice("");
    try {
      await platformApi(`/solutions/${encodeURIComponent(workspace.solution.id)}/resources/${encodeURIComponent(rid)}/discoveries`, {
        method: "POST",
        body: JSON.stringify({ inlineDocument: inlineSchemaDoc }),
      });
      setResourceId(rid);
      setNotice("Schema discovery completed. Select discovered selectors below to map fields to OWL properties.");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Schema discovery failed.");
    } finally {
      setBusy("");
    }
  }

  async function createMapping(event: FormEvent) {
    event.preventDefault();
    if (!workspace || !resourceId || !sourceSelector.trim() || !targetIri.trim()) return;
    setBusy("create");
    setError("");
    setNotice("");
    try {
      const effectiveLookup =
        mappingKind === "RELATIONSHIP"
          ? (lookupSelector.trim() || sourceSelector.trim())
          : null;
      const effectiveTransform =
        mappingKind === "SCALAR"
          ? transformExpression.trim()
          : "";
      await platformApi(`/solutions/${encodeURIComponent(workspace.solution.id)}/mappings`, {
        method: "POST",
        body: JSON.stringify({
          resourceId,
          sourceSelector: sourceSelector.trim(),
          targetIri: targetIri.trim(),
          mappingKind,
          targetClassIri: targetClassIri.trim() || null,
          lookupSelector: effectiveLookup,
          transformExpression: effectiveTransform,
        }),
      });
      setNotice("Created semantic mapping. Continue to 03. Materialization Runs when ready.");
      setSourceSelector("");
      setTargetIri("");
      setLookupSelector("");
      setTransformExpression("");
      setPickedDiscoveredSelector("");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to create mapping.");
    } finally {
      setBusy("");
    }
  }

  async function deleteMapping(mappingId: string) {
    if (!workspace) return;
    if (confirmDeleteId !== mappingId) {
      setConfirmDeleteId(mappingId);
      return;
    }
    setConfirmDeleteId("");
    setBusy(mappingId);
    setError("");
    try {
      await platformApi(`/solutions/${encodeURIComponent(workspace.solution.id)}/mappings/${encodeURIComponent(mappingId)}`, {
        method: "DELETE",
      });
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to delete mapping.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(project?.roles);
  const classNodes = useMemo(
    () => ontologyNodes.filter((n) => n.kind === "CLASS" || n.kind === "Class"),
    [ontologyNodes],
  );
  const propertyTargetNodes = useMemo(() => {
    if (mappingKind === "RELATIONSHIP") {
      const objProps = ontologyNodes.filter((n) => n.kind === "OBJECT_PROPERTY" || n.kind === "ObjectProperty");
      return objProps.length > 0 ? objProps : ontologyNodes;
    }
    const dataProps = ontologyNodes.filter((n) => n.kind === "DATATYPE_PROPERTY" || n.kind === "DatatypeProperty");
    return dataProps.length > 0 ? dataProps : ontologyNodes;
  }, [ontologyNodes, mappingKind]);

  const activeBoundResource = workspace?.resources.find((r) => r.id === resourceId) ?? null;
  const requiresLiveTargetClass = mappingKind === "RELATIONSHIP" && activeBoundResource?.connectionMode !== "MOCK";

  return (
    <ProductShell
      active="mappings"
      title="Semantic Mappings"
      actions={
        workspace && workspace.mappings.length > 0 ? (
          <Link prefetch={false} href={withProjectContext("/materializations", project?.id || "")} className="btn secondary">
            03. Materialization Runs ({workspace.mappings.length} mapped) →
          </Link>
        ) : undefined
      }
    >
      <div className="og-page">
        {loading && !workspace ? (
          <ProductPageState kind="loading" title="Loading Mappings" detail="Synchronizing bound data sources, schema discoveries, and OWL targets." compact />
        ) : !workspace ? (
          <ProductPageState
            kind="empty"
            title="No Governed Workspace Bound"
            detail="Create a governed workspace from Workspace first to bind data sources and define semantic mappings."
            actionLabel="Open Workspace"
            actionHref="/"
            compact
          />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">01</span><h2>Bound Data Sources &amp; Schema Discovery</h2></div>
                  <small>{workspace.resources.length} bound · {discoveries.length} discoveries</small>
                </header>
                <div className="collab-list">
                  {workspace.resources.length === 0 ? (
                    <p className="empty">No data sources bound yet. Open &quot;01. Data Sources&quot; above to register and bind a source.</p>
                  ) : (
                    workspace.resources.map((res) => {
                      const discCount = discoveries.filter((d) => d.resourceId === res.id).length;
                      return (
                        <article key={res.id}>
                          <div className="og-row-between">
                            <span className="og-row-wrap">
                              <b>{res.name}</b>
                              <code>{humanizeEnum(res.resourceType)}{res.connectionMode ? ` · ${humanizeEnum(res.connectionMode)}` : ""}</code>
                              {discCount > 0 ? <span className="og-role-chip">{discCount} snapshot{discCount === 1 ? "" : "s"}</span> : null}
                            </span>
                            <button
                              type="button"
                              className="btn secondary sm"
                              aria-label={`Discover Schema for ${res.name}`}
                              disabled={Boolean(busy) || !caps.canModel}
                              onClick={() => void runDiscovery(res.id)}
                            >
                              {busy === `discover-${res.id}` ? "Discovering..." : "Discover Schema"}
                            </button>
                          </div>
                          <p className="og-iri-text">{res.endpoint || (res.connectionMode === "MOCK" ? "Inline Mock JSON payload" : res.id)}</p>
                        </article>
                      );
                    })
                  )}
                </div>
                {workspace.resources.length > 0 ? (
                  <div className="og-field">
                    <label htmlFor="map-inline-schema">Optional Inline Schema / Sample JSON or OpenAPI for Discovery</label>
                    <textarea
                      id="map-inline-schema"
                      className="og-mono-editor"
                      value={inlineSchemaDoc}
                      disabled={!caps.canModel}
                      onChange={(e) => setInlineSchemaDoc(e.target.value)}
                      rows={3}
                      placeholder="Leave blank to inspect live source or Mock payload automatically, or paste OpenAPI/JSON sample"
                    />
                  </div>
                ) : null}
                {discoveredFields.length > 0 ? (
                  <div className="og-stack-sm">
                    <search>
                      <div className="og-field">
                        <label htmlFor="map-selector-filter">
                          Filter Discovered Field Selectors ({filteredDiscoveredFields.length} of {discoveredFields.length})
                        </label>
                        <input
                          id="map-selector-filter"
                          type="search"
                          dir="auto"
                          value={selectorFilter}
                          onChange={(e) => setSelectorFilter(e.target.value)}
                          placeholder="Search discovered selectors..."
                        />
                      </div>
                    </search>
                    <div className="og-field">
                      <label htmlFor="map-picked-selector">Select Discovered Field to Populate Mapping</label>
                      <select
                        id="map-picked-selector"
                        value={pickedDiscoveredSelector}
                        onChange={(e) => {
                          const nextVal = e.target.value;
                          setPickedDiscoveredSelector(nextVal);
                          if (nextVal) {
                            setSourceSelector(nextVal);
                            if (mappingKind === "SCALAR") {
                              const inferred = inferTransformForField(nextVal);
                              if (inferred) setTransformExpression(inferred);
                            } else if (!lookupSelector.trim()) {
                              setLookupSelector(nextVal);
                            }
                          }
                        }}
                      >
                        <option value="">Choose a discovered field selector...</option>
                        {filteredDiscoveredFields.map((f) => (
                          <option key={f.key} value={f.selector}>
                            {f.label}
                          </option>
                        ))}
                      </select>
                    </div>
                  </div>
                ) : null}
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Create Semantic Mapping</h2></div>
                  <small>Map discovered source selectors to OWL properties &amp; transforms</small>
                </header>
                <form onSubmit={(e) => void createMapping(e)} className="og-stack-md">
                  <fieldset className="og-fieldset-clean" disabled={!caps.canModel}>
                    <legend className="og-sr-only">Create semantic mapping controls</legend>
                    <div className="og-grid-2">
                      <div className="og-field">
                        <label htmlFor="map-bound-source">Bound Source *</label>
                        <select id="map-bound-source" value={resourceId} onChange={(e) => setResourceId(e.target.value)} required>
                          <option value="">Select bound data source...</option>
                          {workspace.resources.map((r) => (
                            <option key={r.id} value={r.id}>{r.name}</option>
                          ))}
                        </select>
                      </div>
                      <div className="og-field">
                        <label htmlFor="map-kind">Mapping Kind</label>
                        <select
                          id="map-kind"
                          value={mappingKind}
                          onChange={(e) => setMappingKind(e.target.value as "SCALAR" | "RELATIONSHIP")}
                        >
                          <option value="SCALAR">Scalar Literal (DatatypeProperty)</option>
                          <option value="RELATIONSHIP">Object Relationship (ObjectProperty)</option>
                        </select>
                      </div>
                    </div>

                    <div className="og-field">
                      <label htmlFor="map-source-selector">Source Field Selector *</label>
                      <input
                        id="map-source-selector"
                        list="ontogate-discovered-selectors"
                        value={sourceSelector}
                        onChange={(e) => {
                          const nextVal = e.target.value;
                          setSourceSelector(nextVal);
                          if (mappingKind === "SCALAR" && !transformExpression) {
                            const inferred = inferTransformForField(nextVal);
                            if (inferred) setTransformExpression(inferred);
                          }
                        }}
                        placeholder="e.g. public.records.identifier or $.severity_score"
                        autoCorrect="off"
                        autoCapitalize="none"
                        spellCheck={false}
                        required
                      />
                      <datalist id="ontogate-discovered-selectors">
                        {discoveredFields.map((f) => <option key={f.key} value={f.selector}>{f.label}</option>)}
                      </datalist>
                    </div>

                    <div className="og-field">
                      <label htmlFor="map-target-iri">
                        {mappingKind === "RELATIONSHIP" ? "Target owl:ObjectProperty IRI *" : "Target owl:DatatypeProperty IRI *"}
                      </label>
                      <input
                        id="map-target-iri"
                        list="ontogate-mapping-targets"
                        value={targetIri}
                        onChange={(e) => setTargetIri(e.target.value)}
                        placeholder="Select or enter absolute OWL Property IRI"
                        autoCorrect="off"
                        autoCapitalize="none"
                        spellCheck={false}
                        required
                      />
                      <datalist id="ontogate-mapping-targets">
                        {propertyTargetNodes.map((n) => (
                          <option key={n.id} value={n.id}>
                            {n.label} ({humanizeEnum(n.kind)})
                          </option>
                        ))}
                      </datalist>
                    </div>

                    {mappingKind === "SCALAR" ? (
                      <div className="og-grid-2">
                        <div className="og-field">
                          <label htmlFor="map-transform-expr">XSD Datatype / Value Transform</label>
                          <select
                            id="map-transform-expr"
                            value={transformExpression}
                            onChange={(e) => setTransformExpression(e.target.value)}
                          >
                            {SCALAR_TRANSFORMS.map((opt) => (
                              <option key={opt.value || "identity"} value={opt.value}>
                                {opt.label}
                              </option>
                            ))}
                          </select>
                        </div>
                        <div className="og-field">
                          <label htmlFor="map-target-class-scalar">Owner owl:Class IRI (optional)</label>
                          <input
                            id="map-target-class-scalar"
                            list="ontogate-mapping-classes"
                            value={targetClassIri}
                            onChange={(e) => setTargetClassIri(e.target.value)}
                            placeholder="Optional domain owl:Class IRI"
                            autoCorrect="off"
                            autoCapitalize="none"
                            spellCheck={false}
                          />
                        </div>
                      </div>
                    ) : (
                      <div className="og-grid-2">
                        <div className="og-field">
                          <label htmlFor="map-lookup-selector">Lookup Target Field (Foreign Key Selector) *</label>
                          <input
                            id="map-lookup-selector"
                            list="ontogate-discovered-selectors"
                            value={lookupSelector}
                            onChange={(e) => setLookupSelector(e.target.value)}
                            placeholder={sourceSelector ? `Defaults to ${sourceSelector}` : "e.g. $.assessment_id or id"}
                            autoCorrect="off"
                            autoCapitalize="none"
                            spellCheck={false}
                          />
                        </div>
                        <div className="og-field">
                          <label htmlFor="map-target-class-rel">
                            Target owl:Class IRI {requiresLiveTargetClass ? "*" : "(recommended)"}
                          </label>
                          <input
                            id="map-target-class-rel"
                            list="ontogate-mapping-classes"
                            value={targetClassIri}
                            onChange={(e) => setTargetClassIri(e.target.value)}
                            placeholder="Referenced target owl:Class IRI"
                            autoCorrect="off"
                            autoCapitalize="none"
                            spellCheck={false}
                            required={requiresLiveTargetClass}
                          />
                        </div>
                      </div>
                    )}

                    <datalist id="ontogate-mapping-classes">
                      {classNodes.map((n) => (
                        <option key={n.id} value={n.id}>{n.label}</option>
                      ))}
                    </datalist>

                    <button type="submit" className="btn primary" disabled={!resourceId || Boolean(busy) || !caps.canModel}>
                      {busy === "create" ? "Saving..." : "Add Semantic Mapping"}
                    </button>
                  </fieldset>
                </form>
              </section>
            </div>

            <section className="collab-card full">
              <header>
                <div><span className="step">03</span><h2>Active Semantic Mappings ({workspace.mappings.length})</h2></div>
                <small>Used by immutable ABox Materialization plans</small>
              </header>
              <div className="collab-list">
                {workspace.mappings.length === 0 ? (
                  <p className="empty">No semantic mappings defined yet.</p>
                ) : (
                  workspace.mappings.map((m) => {
                    const isConfirming = confirmDeleteId === m.id;
                    return (
                      <article key={m.id}>
                        <div className="og-row-between">
                          <span className="og-row-wrap">
                            <code>{m.sourceSelector}</code> →{" "}
                            <b title={m.targetIri}>{compactIri(m.targetIri, project?.baseIri)}</b>
                            {m.mappingKind ? <code>{humanizeEnum(m.mappingKind)}</code> : null}
                            {m.transformExpression ? <code>transform: {m.transformExpression}</code> : null}
                            {m.lookupSelector ? <code>lookup: {m.lookupSelector}</code> : null}
                            {m.targetClassIri ? <code>class: {compactIri(m.targetClassIri, project?.baseIri)}</code> : null}
                          </span>
                          <div className="og-row-xs">
                            {isConfirming ? (
                              <button
                                type="button"
                                className="btn secondary sm"
                                onClick={() => setConfirmDeleteId("")}
                              >
                                Cancel
                              </button>
                            ) : null}
                            <button
                              type="button"
                              className={`btn ${isConfirming ? "danger" : "secondary"} sm`}
                              aria-label={
                                isConfirming
                                  ? `Confirm Delete mapping ${m.sourceSelector}`
                                  : `Delete mapping ${m.sourceSelector}`
                              }
                              disabled={Boolean(busy) || !caps.canModel}
                              onClick={() => void deleteMapping(m.id)}
                            >
                              {busy === m.id ? "Deleting..." : isConfirming ? "Confirm Delete?" : "Delete"}
                            </button>
                          </div>
                        </div>
                      </article>
                    );
                  })
                )}
              </div>
            </section>
          </>
        )}
      </div>
    </ProductShell>
  );
}
