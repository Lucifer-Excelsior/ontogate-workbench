// SPDX-License-Identifier: Apache-2.0
"use client";

import { useRouter } from "next/navigation";
import { FormEvent, KeyboardEvent, lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  compactIri,
  humanizeEnum,
  localIdentity,
  platformApi,
  PlatformApiError,
  projectCapabilities,
} from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import {
  loadActiveWorkspaceContext,
  notifyWorkspaceContextChanged,
  ProjectRecord,
} from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";
import { OntologyView, OntologyWorkspaceNavigation } from "./ontology-workspace-navigation";
import { OntologyEntityInspector, EntityDetail } from "./ontology-entity-inspector";
import { OntologyGraph, OntologyNeighborhood, OntologyTopologyCanvas } from "./ontology-topology-canvas";

const GraphAnalyticsPanel = lazy(() =>
  import("./graph-analytics-panel").then((m) => ({ default: m.GraphAnalyticsPanel })),
);
const BiTemporalTimelinePanel = lazy(() =>
  import("./bitemporal-timeline-panel").then((m) => ({ default: m.BiTemporalTimelinePanel })),
);
const OntologySourceDiffPanel = lazy(() =>
  import("./ontology-source-diff-panel").then((m) => ({ default: m.OntologySourceDiffPanel })),
);
const OntologyAiProposalsPanel = lazy(() =>
  import("./ontology-ai-proposals-panel").then((m) => ({ default: m.OntologyAiProposalsPanel })),
);

type DraftResponse = {
  projectId: string;
  name: string;
  baseIri: string;
  defaultLanguage: string;
  revision: string;
  ontologyStatementCount: number;
  shapeStatementCount: number;
  turtle: string;
  roles: string[];
  governanceTier?: string;
};

type CatalogItem = {
  id: string;
  label: string;
  kind: string;
  statementCount: number;
};

type EntityCatalogResponse = {
  projectId: string;
  revision: string;
  kind: string;
  query: string;
  offset: number;
  limit: number;
  total: number;
  hasMore: boolean;
  items: CatalogItem[];
};

type ChangeSetSummary = {
  id: string;
  baseRevision?: string;
  resultRevision?: string;
  resultingRevision?: string;
  revision?: string;
  message?: string;
  createdAt?: string;
};

type PreflightResponse = {
  applicable: boolean;
  operationCount: number;
  owlConsistent?: boolean;
  owlCoherent?: boolean;
  owlReasoningStatus?: string;
  owlDiagnostics?: string[];
  owlProfileViolationTotalCount?: number;
  owlProfileViolations?: string[];
  shaclConforms?: boolean;
  shaclViolationCount?: number;
  conflicts?: Array<{ type: string; severity: string; subject: string; predicate?: string; existingValue?: string; incomingValue?: string; resolution?: string }>;
  shaclIssues?: Array<{ layer?: string; severity?: string; code?: string; message?: string; focusNode?: string; resultPath?: string }>;
};

type StagedBatchItem = {
  id: string;
  summary: string;
  operations: Array<Record<string, unknown>>;
};

type AuthoringMode = "ENTITY" | "ABOX" | "SHACL";
const AUTHORING_MODES: AuthoringMode[] = ["ENTITY", "ABOX", "SHACL"];
const CATALOG_PAGE_SIZE = 50;

const RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
const RDFS_COMMENT = "http://www.w3.org/2000/01/rdf-schema#comment";

const XSD_TYPES = [
  { label: "xsd:string", iri: "http://www.w3.org/2001/XMLSchema#string" },
  { label: "xsd:integer", iri: "http://www.w3.org/2001/XMLSchema#integer" },
  { label: "xsd:decimal", iri: "http://www.w3.org/2001/XMLSchema#decimal" },
  { label: "xsd:double", iri: "http://www.w3.org/2001/XMLSchema#double" },
  { label: "xsd:boolean", iri: "http://www.w3.org/2001/XMLSchema#boolean" },
  { label: "xsd:date", iri: "http://www.w3.org/2001/XMLSchema#date" },
  { label: "xsd:dateTime", iri: "http://www.w3.org/2001/XMLSchema#dateTime" },
  { label: "xsd:anyURI", iri: "http://www.w3.org/2001/XMLSchema#anyURI" },
];

function short(iri: string) {
  const parts = iri.split(/[\/#]/);
  return parts.at(-1) || iri;
}

function readViewFromLocation(): OntologyView {
  if (typeof window !== "undefined") {
    const requested = new URLSearchParams(window.location.search).get("view")?.toUpperCase();
    if (requested === "AI") return "PROPOSALS";
    if (requested && ["MODEL", "ANALYTICS", "TIMELINE", "SOURCE", "PROPOSALS"].includes(requested)) {
      return requested as OntologyView;
    }
  }
  return "MODEL";
}

function nextChangeSetEnvelope(prefix: string) {
  const now = new Date();
  return {
    id: `urn:changeset:${prefix}-${now.getTime()}`,
    createdAt: now.toISOString(),
  };
}

export function OntologyStudioPage() {
  const router = useRouter();
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [draft, setDraft] = useState<DraftResponse | null>(null);
  const [graph, setGraph] = useState<OntologyGraph | null>(null);
  const [catalogTotals, setCatalogTotals] = useState<{
    CLASS: number;
    OBJECT_PROPERTY: number;
    DATATYPE_PROPERTY: number;
    INDIVIDUAL: number;
  } | null>(null);
  const [catalogItems, setCatalogItems] = useState<CatalogItem[]>([]);
  const [catalogTotalMatching, setCatalogTotalMatching] = useState(0);
  const [catalogOffset, setCatalogOffset] = useState(0);
  const [catalogHasMore, setCatalogHasMore] = useState(false);

  const [changeSets, setChangeSets] = useState<ChangeSetSummary[]>([]);
  const [inspectedEntity, setInspectedEntity] = useState<EntityDetail | null>(null);
  const [inspectedKind, setInspectedKind] = useState("");
  const [focusNeighborhood, setFocusNeighborhood] = useState(false);
  const [neighborhood, setNeighborhood] = useState<OntologyNeighborhood | null>(null);

  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [errorScope, setErrorScope] = useState<"page" | "authoring" | "inspector">("page");
  const [revisionConflict, setRevisionConflict] = useState(false);
  const [notice, setNotice] = useState("");
  const contextVersion = useWorkspaceContextVersion();

  const inspectorRef = useRef<HTMLElement | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const authoringTabRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const prevProjectIdRef = useRef<string | null>(null);
  const effectProjectIdRef = useRef<string | null>(null);
  const loadSeqRef = useRef(0);

  const [view, setView] = useState<OntologyView>(readViewFromLocation);

  // Authoring tabs inside Tab 01
  const [authoringMode, setAuthoringMode] = useState<AuthoringMode>("ENTITY");

  // Mode 1: Entity & TBox declaration state
  const [entityType, setEntityType] = useState<"Class" | "ObjectProperty" | "DatatypeProperty" | "NamedIndividual">("Class");
  const [localName, setLocalName] = useState("");
  const [label, setLabel] = useState("");
  const [comment, setComment] = useState("");
  const [parentOrDomain, setParentOrDomain] = useState("");
  const [disjointClassIri, setDisjointClassIri] = useState("");
  const [rangeIri, setRangeIri] = useState("");
  const [datatypeRange, setDatatypeRange] = useState("http://www.w3.org/2001/XMLSchema#string");

  // Mode 2: ABox assertion state
  const [aboxKind, setAboxKind] = useState<"OBJECT" | "DATA">("OBJECT");
  const [aboxSubject, setAboxSubject] = useState("");
  const [aboxProperty, setAboxProperty] = useState("");
  const [aboxTarget, setAboxTarget] = useState("");
  const [aboxDatatype, setAboxDatatype] = useState("http://www.w3.org/2001/XMLSchema#string");

  // Mode 3: Guided SHACL Property Shape builder
  const [shapeId, setShapeId] = useState("");
  const [shapeTargetClass, setShapeTargetClass] = useState("");
  const [shapePath, setShapePath] = useState("");
  const [shapeConstraintKind, setShapeConstraintKind] = useState<"DATATYPE" | "CLASS" | "NONE">("DATATYPE");
  const [shapeDatatype, setShapeDatatype] = useState("http://www.w3.org/2001/XMLSchema#string");
  const [shapeClassIri, setShapeClassIri] = useState("");
  const [shapeMinCount, setShapeMinCount] = useState("1");
  const [shapeMaxCount, setShapeMaxCount] = useState("");
  const [shapePattern, setShapePattern] = useState("");
  const [shapeSeverity, setShapeSeverity] = useState("http://www.w3.org/ns/shacl#Violation");
  const [shapeMessage, setShapeMessage] = useState("");

  const [preflight, setPreflight] = useState<PreflightResponse | null>(null);
  const [stagedQueue, setStagedQueue] = useState<StagedBatchItem[]>([]);
  const [showAnnotationProps, setShowAnnotationProps] = useState(false);
  const [catalogQuery, setCatalogQuery] = useState("");
  const [catalogKind, setCatalogKind] = useState("ALL");

  useEffect(() => {
    if (typeof window === "undefined") return;
    const onPopState = () => {
      setView(readViewFromLocation());
    };
    window.addEventListener("popstate", onPopState);
    return () => window.removeEventListener("popstate", onPopState);
  }, []);

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error, errorScope, revisionConflict]);

  const resetWorkspaceScopedState = useCallback(() => {
    setInspectedEntity(null);
    setInspectedKind("");
    setNeighborhood(null);
    setFocusNeighborhood(false);
    setPreflight(null);
    setStagedQueue([]);
    setAuthoringMode("ENTITY");
    setEntityType("Class");
    setLocalName("");
    setLabel("");
    setComment("");
    setParentOrDomain("");
    setDisjointClassIri("");
    setRangeIri("");
    setDatatypeRange("http://www.w3.org/2001/XMLSchema#string");
    setAboxKind("OBJECT");
    setAboxSubject("");
    setAboxProperty("");
    setAboxTarget("");
    setAboxDatatype("http://www.w3.org/2001/XMLSchema#string");
    setShapeId("");
    setShapeTargetClass("");
    setShapePath("");
    setShapeConstraintKind("DATATYPE");
    setShapeDatatype("http://www.w3.org/2001/XMLSchema#string");
    setShapeClassIri("");
    setShapeMinCount("1");
    setShapeMaxCount("");
    setShapePattern("");
    setShapeSeverity("http://www.w3.org/ns/shacl#Violation");
    setShapeMessage("");
    setCatalogQuery("");
    setCatalogKind("ALL");
    setCatalogOffset(0);
    setRevisionConflict(false);
    setNotice("");
  }, []);

  const loadAll = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoading(true);
    setError("");
    setErrorScope("page");
    setRevisionConflict(false);
    try {
      const ctx = await loadActiveWorkspaceContext();
      if (seq !== loadSeqRef.current) return;
      const nextProjectId = ctx.project?.id ?? null;
      if (nextProjectId !== prevProjectIdRef.current) {
        prevProjectIdRef.current = nextProjectId;
        resetWorkspaceScopedState();
        setDraft(null);
        setGraph(null);
        setCatalogTotals(null);
        setCatalogItems([]);
        setChangeSets([]);
      }
      setProject(ctx.project);
      if (!ctx.project) {
        setDraft(null);
        setGraph(null);
        setCatalogTotals(null);
        setCatalogItems([]);
        setChangeSets([]);
        setInspectedEntity(null);
        setNeighborhood(null);
        return;
      }
      const id = encodeURIComponent(ctx.project.id);
      const [d, g, cs, clsCat, objCat, dataCat, indCat] = await Promise.all([
        platformApi<DraftResponse>(`/projects/${id}/draft`),
        platformApi<OntologyGraph>(`/projects/${id}/graph`).catch(() => ({ nodes: [], edges: [], totalNodeCount: 0, totalEdgeCount: 0 })),
        platformApi<ChangeSetSummary[]>(`/projects/${id}/changesets`).catch(() => []),
        platformApi<EntityCatalogResponse>(`/projects/${id}/entity-catalog?kind=CLASS&offset=0&limit=1`).catch(() => null),
        platformApi<EntityCatalogResponse>(`/projects/${id}/entity-catalog?kind=OBJECT_PROPERTY&offset=0&limit=1`).catch(() => null),
        platformApi<EntityCatalogResponse>(`/projects/${id}/entity-catalog?kind=DATATYPE_PROPERTY&offset=0&limit=1`).catch(() => null),
        platformApi<EntityCatalogResponse>(`/projects/${id}/entity-catalog?kind=INDIVIDUAL&offset=0&limit=1`).catch(() => null),
      ]);
      if (seq !== loadSeqRef.current || prevProjectIdRef.current !== ctx.project.id) return;
      setDraft(d);
      setGraph(g);
      setChangeSets(cs);
      if (clsCat && objCat && dataCat && indCat) {
        setCatalogTotals({
          CLASS: clsCat.total,
          OBJECT_PROPERTY: objCat.total,
          DATATYPE_PROPERTY: dataCat.total,
          INDIVIDUAL: indCat.total,
        });
      } else {
        setCatalogTotals(null);
      }
    } catch (reason) {
      if (seq !== loadSeqRef.current) return;
      if (reason instanceof PlatformApiError && reason.status === 401) {
        setError("");
      } else {
        setError(reason instanceof Error ? reason.message : "Failed to load ontology workspace.");
        setErrorScope("page");
      }
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [resetWorkspaceScopedState]);

  useEffect(() => {
    const currentId = project?.id ?? null;
    if (effectProjectIdRef.current === currentId) return;
    effectProjectIdRef.current = currentId;
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      if (prevProjectIdRef.current !== currentId) {
        prevProjectIdRef.current = currentId;
      }
      resetWorkspaceScopedState();
    });
    return () => {
      active = false;
    };
  }, [project?.id, resetWorkspaceScopedState]);

  const loadCatalogPage = useCallback(
    async (pid: string, rev: string, kind: string, query: string, offset: number) => {
      if (!pid || !rev) return;
      const encId = encodeURIComponent(pid);
      const encQ = encodeURIComponent(query.trim());
      try {
        if (kind !== "ALL") {
          const res = await platformApi<EntityCatalogResponse>(
            `/projects/${encId}/entity-catalog?kind=${encodeURIComponent(kind)}&query=${encQ}&offset=${offset}&limit=${CATALOG_PAGE_SIZE}`,
          );
          setCatalogItems(res.items ?? []);
          setCatalogTotalMatching(res.total ?? 0);
          setCatalogHasMore(Boolean(res.hasMore));
          return;
        }
        // ALL kinds: query CLASS, PROPERTY, INDIVIDUAL in parallel and paginate cleanly across the combined totals
        const kinds = ["CLASS", "OBJECT_PROPERTY", "DATATYPE_PROPERTY", "INDIVIDUAL"] as const;
        const counts = await Promise.all(
          kinds.map((k) =>
            platformApi<EntityCatalogResponse>(
              `/projects/${encId}/entity-catalog?kind=${k}&query=${encQ}&offset=0&limit=1`,
            ).catch(() => null),
          ),
        );
        if (counts.some((c) => c === null)) {
          return;
        }
        const totals = counts.map((c) => c?.total ?? 0);
        const grandTotal = totals.reduce((a, b) => a + b, 0);
        let remainingSkip = offset;
        let remainingTake = CATALOG_PAGE_SIZE;
        const sliceRequests: Array<Promise<CatalogItem[]>> = [];
        kinds.forEach((k, idx) => {
          const kindTotal = totals[idx];
          if (remainingTake <= 0 || kindTotal === 0) return;
          if (remainingSkip >= kindTotal) {
            remainingSkip -= kindTotal;
            return;
          }
          const subOffset = remainingSkip;
          const subLimit = Math.min(remainingTake, kindTotal - subOffset);
          remainingSkip = 0;
          remainingTake -= subLimit;
          sliceRequests.push(
            platformApi<EntityCatalogResponse>(
              `/projects/${encId}/entity-catalog?kind=${k}&query=${encQ}&offset=${subOffset}&limit=${subLimit}`,
            )
              .then((r) => r.items ?? [])
              .catch(() => []),
          );
        });
        const chunks = await Promise.all(sliceRequests);
        const combined = chunks.flat();
        setCatalogItems(combined);
        setCatalogTotalMatching(grandTotal);
        setCatalogHasMore(offset + combined.length < grandTotal);
      } catch {
        // Fallback to graph.nodes if catalog endpoint unreachable
      }
    },
    [],
  );

  useEffect(() => {
    if (!draft?.projectId || !draft?.revision) return;
    const handle = setTimeout(() => {
      void loadCatalogPage(draft.projectId, draft.revision, catalogKind, catalogQuery, catalogOffset);
    }, 120);
    return () => clearTimeout(handle);
  }, [draft?.projectId, draft?.revision, catalogKind, catalogQuery, catalogOffset, loadCatalogPage]);

  useEffect(() => {
    if (!focusNeighborhood || !draft?.projectId || !inspectedEntity?.iri) {
      return;
    }
    let active = true;
    void platformApi<OntologyNeighborhood>(
      `/projects/${encodeURIComponent(draft.projectId)}/graph/neighborhood?iri=${encodeURIComponent(inspectedEntity.iri)}&depth=1&limit=40`,
    )
      .then((res) => {
        if (active) setNeighborhood(res);
      })
      .catch(() => {
        if (active) setNeighborhood(null);
      });
    return () => {
      active = false;
    };
  }, [focusNeighborhood, draft?.projectId, draft?.revision, inspectedEntity?.iri]);

  const refreshAfterMutation = useCallback(async (mutatedProjectId?: string) => {
    await loadAll();
    const pid = mutatedProjectId || project?.id || draft?.projectId;
    if (pid) notifyWorkspaceContextChanged({ projectId: pid });
  }, [loadAll, project?.id, draft?.projectId]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setPreflight(null);
      setStagedQueue([]);
      setCatalogOffset(0);
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  function selectView(next: OntologyView) {
    const changed = next !== view;
    setView(next);
    setError("");
    setRevisionConflict(false);
    setNotice("");
    setPreflight(null);
    if (typeof window !== "undefined") {
      const url = new URL(window.location.href);
      url.searchParams.set("view", next);
      const targetHref = `${url.pathname}${url.search}${url.hash}`;
      if (changed) {
        router.push(targetHref, { scroll: false });
      } else {
        router.replace(targetHref, { scroll: false });
      }
    }
  }

  function handleAuthoringTabKeyDown(event: KeyboardEvent<HTMLButtonElement>, idx: number) {
    let nextIdx = -1;
    if (event.key === "ArrowRight") nextIdx = (idx + 1) % AUTHORING_MODES.length;
    else if (event.key === "ArrowLeft") nextIdx = (idx - 1 + AUTHORING_MODES.length) % AUTHORING_MODES.length;
    else if (event.key === "Home") nextIdx = 0;
    else if (event.key === "End") nextIdx = AUTHORING_MODES.length - 1;
    if (nextIdx >= 0) {
      event.preventDefault();
      const nextMode = AUTHORING_MODES[nextIdx];
      setAuthoringMode(nextMode);
      setPreflight(null);
      authoringTabRefs.current[nextIdx]?.focus();
    }
  }

  const caps = useMemo(() => projectCapabilities(draft?.roles ?? project?.roles), [draft?.roles, project?.roles]);
  const classes = useMemo(() => (graph?.nodes ?? []).filter((n) => n.kind === "CLASS" || n.kind === "Class"), [graph]);
  const objectProperties = useMemo(() => (graph?.nodes ?? []).filter((n) => n.kind === "OBJECT_PROPERTY" || n.kind === "ObjectProperty"), [graph]);
  const datatypeProperties = useMemo(() => (graph?.nodes ?? []).filter((n) => n.kind === "DATATYPE_PROPERTY" || n.kind === "DatatypeProperty"), [graph]);
  const annotationProperties = useMemo(() => (graph?.nodes ?? []).filter((n) => n.kind === "ANNOTATION_PROPERTY" || n.kind === "AnnotationProperty"), [graph]);
  const allProperties = useMemo(() => [...objectProperties, ...datatypeProperties], [objectProperties, datatypeProperties]);
  const individuals = useMemo(() => (graph?.nodes ?? []).filter((n) => n.kind === "INDIVIDUAL" || n.kind === "NamedIndividual"), [graph]);

  const classTotal = catalogTotals?.CLASS ?? classes.length;
  const objectPropTotal = catalogTotals?.OBJECT_PROPERTY ?? objectProperties.length;
  const dataPropTotal = catalogTotals?.DATATYPE_PROPERTY ?? datatypeProperties.length;
  const individualTotal = catalogTotals?.INDIVIDUAL ?? individuals.length;
  const allEntitiesTotal = catalogTotals
    ? catalogTotals.CLASS + catalogTotals.OBJECT_PROPERTY + catalogTotals.DATATYPE_PROPERTY + catalogTotals.INDIVIDUAL
    : (graph?.totalNodeCount ?? graph?.nodes.length ?? 0);

  const stagedDeclaredIris = useMemo(() => {
    const set = new Set<string>();
    for (const item of stagedQueue) {
      for (const op of item.operations) {
        if (op.op === "createEntity" && typeof op.iri === "string") {
          set.add(op.iri);
        }
      }
    }
    return set;
  }, [stagedQueue]);

  const checkDeclaredEntity = useCallback(
    async (iri: string): Promise<boolean> => {
      if (stagedDeclaredIris.has(iri)) return true;
      if ((graph?.nodes ?? []).some((n) => n.id === iri && n.kind !== "REFERENCE")) return true;
      if (!draft?.projectId) return false;
      try {
        const detail = await platformApi<EntityDetail>(
          `/projects/${encodeURIComponent(draft.projectId)}/entities?iri=${encodeURIComponent(iri)}`,
          { cache: "no-store" },
        );
        return (detail.outgoing?.length ?? 0) + (detail.annotations?.length ?? 0) + (detail.incoming?.length ?? 0) > 0;
      } catch {
        return false;
      }
    },
    [draft, graph, stagedDeclaredIris],
  );

  function resolveIri(raw: string): string {
    const trimmed = raw.trim();
    if (!trimmed) return "";
    if (/^https?:\/\/|^urn:/i.test(trimmed)) return trimmed;
    const base = draft?.baseIri || "https://example.org/ontology#";
    const prefix = base.endsWith("#") || base.endsWith("/") ? base : `${base}#`;
    return `${prefix}${trimmed}`;
  }

  async function buildAuthoringOperations(): Promise<{ operations: Array<Record<string, unknown>>; summary: string }> {
    if (authoringMode === "ENTITY") {
      const iri = resolveIri(localName);
      if (!iri) throw new Error("Entity local name or full IRI is required.");
      const alreadyExists = await checkDeclaredEntity(iri);
      const ops: Array<Record<string, unknown>> = alreadyExists ? [] : [{ op: "createEntity", entityType, iri }];
      if (label.trim()) {
        ops.push({ op: "setAnnotation", iri, predicate: RDFS_LABEL, value: label.trim(), language: draft?.defaultLanguage || "en" });
      }
      if (comment.trim()) {
        ops.push({ op: "setAnnotation", iri, predicate: RDFS_COMMENT, value: comment.trim(), language: draft?.defaultLanguage || "en" });
      }
      if (entityType === "Class") {
        if (parentOrDomain.trim()) {
          ops.push({ op: "addAxiom", axiom: { type: "SubClassOf", subClass: iri, superClass: resolveIri(parentOrDomain) } });
        }
        if (disjointClassIri.trim()) {
          ops.push({ op: "addAxiom", axiom: { type: "DisjointClasses", classIri: iri, disjointClass: resolveIri(disjointClassIri) } });
        }
      }
      if (entityType === "ObjectProperty") {
        if (parentOrDomain.trim()) {
          ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyDomain", property: iri, domain: resolveIri(parentOrDomain) } });
        }
        if (rangeIri.trim()) {
          ops.push({ op: "addAxiom", axiom: { type: "ObjectPropertyRange", property: iri, range: resolveIri(rangeIri) } });
        }
      }
      if (entityType === "DatatypeProperty") {
        if (parentOrDomain.trim()) {
          ops.push({ op: "addAxiom", axiom: { type: "DatatypePropertyDomain", property: iri, domain: resolveIri(parentOrDomain) } });
        }
        if (datatypeRange.trim()) {
          ops.push({ op: "addAxiom", axiom: { type: "DatatypePropertyRange", property: iri, range: datatypeRange.trim() } });
        }
      }
      if (entityType === "NamedIndividual" && parentOrDomain.trim()) {
        ops.push({ op: "addAxiom", axiom: { type: "ClassAssertion", individual: iri, classIri: resolveIri(parentOrDomain) } });
      }
      if (ops.length === 0) {
        throw new Error(`${short(iri)} already exists. Provide a label, comment, parent/domain/range, or disjoint class axiom to add.`);
      }
      return { operations: ops, summary: `${alreadyExists ? "Update" : "Author"} ${entityType} ${short(iri)}` };
    }

    if (authoringMode === "ABOX") {
      const s = resolveIri(aboxSubject || individuals[0]?.id || "");
      const p = resolveIri(aboxProperty || (aboxKind === "OBJECT" ? objectProperties[0]?.id : datatypeProperties[0]?.id) || "");
      if (!s || !p || !aboxTarget.trim()) {
        throw new Error("Subject Individual, Property, and Target Individual / Literal Value are required.");
      }
      const ops: Array<Record<string, unknown>> = [];
      const [sExists, pExists] = await Promise.all([checkDeclaredEntity(s), checkDeclaredEntity(p)]);
      if (!sExists) {
        ops.push({ op: "createEntity", entityType: "NamedIndividual", iri: s });
      }
      if (aboxKind === "OBJECT") {
        const o = resolveIri(aboxTarget);
        const oExists = o === s ? true : await checkDeclaredEntity(o);
        if (!pExists) {
          ops.push({ op: "createEntity", entityType: "ObjectProperty", iri: p });
        }
        if (!oExists && o !== s) {
          ops.push({ op: "createEntity", entityType: "NamedIndividual", iri: o });
        }
        ops.push({
          op: "addAxiom",
          axiom: { type: "ObjectPropertyAssertion", subject: s, property: p, object: o },
        });
        return { operations: ops, summary: `Assert ${short(s)} ${short(p)} ${short(o)}` };
      }
      if (!pExists) {
        ops.push({ op: "createEntity", entityType: "DatatypeProperty", iri: p });
      }
      ops.push({
        op: "addAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: s,
          property: p,
          value: aboxTarget.trim(),
          datatype: aboxDatatype,
        },
      });
      return { operations: ops, summary: `Assert ${short(s)} ${short(p)} "${aboxTarget.trim()}"` };
    }

    // Mode 3: SHACL Property Shape
    const targetCls = resolveIri(shapeTargetClass || classes[0]?.id || "");
    const pathIri = resolveIri(shapePath || allProperties[0]?.id || "");
    const resolvedShapeId = resolveIri(shapeId || `${short(targetCls)}_${short(pathIri)}_Shape`);
    if (!resolvedShapeId || !targetCls || !pathIri) {
      throw new Error("Target owl:Class and Property Path are required to author a SHACL shape.");
    }
    const shapePayload: Record<string, unknown> = {
      id: resolvedShapeId,
      targetClass: targetCls,
      path: pathIri,
      severity: shapeSeverity,
    };
    if (shapeMinCount.trim() !== "") shapePayload.minCount = Number(shapeMinCount);
    if (shapeMaxCount.trim() !== "") shapePayload.maxCount = Number(shapeMaxCount);
    if (shapeConstraintKind === "DATATYPE" && shapeDatatype) {
      shapePayload.datatype = shapeDatatype;
    } else if (shapeConstraintKind === "CLASS" && shapeClassIri.trim()) {
      shapePayload.classIri = resolveIri(shapeClassIri);
    }
    if (shapePattern.trim()) shapePayload.pattern = shapePattern.trim();
    if (shapeMessage.trim()) shapePayload.message = shapeMessage.trim();
    return {
      operations: [{ op: "addShape", shape: shapePayload }],
      summary: `Author SHACL shape ${short(resolvedShapeId)} on ${short(targetCls)}`,
    };
  }

  function clearCurrentAuthoringForm() {
    if (authoringMode === "ENTITY") {
      setLocalName("");
      setLabel("");
      setComment("");
      setParentOrDomain("");
      setDisjointClassIri("");
      setRangeIri("");
    } else if (authoringMode === "ABOX") {
      setAboxTarget("");
    } else {
      setShapeId("");
      setShapePattern("");
      setShapeMessage("");
    }
  }

  function hasPendingFormInput(): boolean {
    if (authoringMode === "ENTITY") return Boolean(localName.trim());
    if (authoringMode === "ABOX") return Boolean(aboxTarget.trim());
    return Boolean(shapeId.trim() || shapePattern.trim() || shapeMessage.trim() || stagedQueue.length === 0);
  }

  async function resolveBatchOperations(): Promise<{ operations: Array<Record<string, unknown>>; summary: string }> {
    if (stagedQueue.length === 0) {
      return buildAuthoringOperations();
    }
    const stagedOps = stagedQueue.flatMap((it) => it.operations);
    const summaries = stagedQueue.map((it) => it.summary);
    if (hasPendingFormInput()) {
      const extra = await buildAuthoringOperations();
      return {
        operations: [...stagedOps, ...extra.operations],
        summary: `${summaries.join("; ")}; ${extra.summary}`,
      };
    }
    return {
      operations: stagedOps,
      summary: summaries.length <= 2 ? summaries.join("; ") : `${summaries[0]} (+${summaries.length - 1} more)`,
    };
  }

  async function stageCurrentOperation() {
    setError("");
    setErrorScope("authoring");
    setNotice("");
    setBusy("stage");
    try {
      const built = await buildAuthoringOperations();
      setStagedQueue((prev) => [
        ...prev,
        { id: `stage-${Date.now()}-${prev.length}`, summary: built.summary, operations: built.operations },
      ]);
      clearCurrentAuthoringForm();
      setPreflight(null);
      setNotice(`Staged "${built.summary}". Add more steps or commit the atomic queue below.`);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Unable to stage operation.");
      setErrorScope("authoring");
    } finally {
      setBusy("");
    }
  }

  async function runPreflight(explicitOps?: Array<Record<string, unknown>>) {
    if (!draft || !project || draft.projectId !== project.id) return;
    setBusy("preflight");
    if (!explicitOps) {
      setError("");
      setErrorScope("authoring");
    }
    try {
      const operations = explicitOps ?? (await resolveBatchOperations()).operations;
      const res = await platformApi<PreflightResponse>(
        `/projects/${encodeURIComponent(draft.projectId)}/changesets/preflight`,
        { method: "POST", body: JSON.stringify({ baseRevision: draft.revision, operations }) },
      );
      setPreflight(res);
    } catch (reason) {
      if (!explicitOps) {
        setError(reason instanceof Error ? reason.message : "Preflight failed.");
        setErrorScope("authoring");
      }
    } finally {
      setBusy("");
    }
  }

  async function submitChangeSet(operations: Array<Record<string, unknown>>, summary: string) {
    if (!draft || !project || draft.projectId !== project.id) return;
    const actor = localIdentity();
    const meta = nextChangeSetEnvelope("studio");
    await platformApi(`/projects/${encodeURIComponent(draft.projectId)}/changesets?enforceGate=true`, {
      method: "POST",
      body: JSON.stringify({
        specVersion: "0.1",
        id: meta.id,
        projectId: draft.projectId,
        baseRevision: draft.revision,
        source: { kind: "human", actorId: actor.actorId },
        createdAt: meta.createdAt,
        message: summary,
        operations,
      }),
    });
  }

  function recordMutationError(reason: unknown, fallback: string, scope: "page" | "authoring" | "inspector" = "page") {
    const msg = reason instanceof Error ? reason.message : fallback;
    setError(msg);
    setErrorScope(scope);
    const isConflict =
      (reason instanceof PlatformApiError && reason.status === 409) ||
      /revision conflict|optimistic lock|\b409\b/i.test(msg);
    setRevisionConflict(isConflict);
  }

  async function commitBatch() {
    if (!draft || !project || draft.projectId !== project.id) return;
    if (inspectedEntity && inspectedEntity.projectId !== draft.projectId) {
      setInspectedEntity(null);
    }
    setBusy("commit");
    setPreflight(null);
    setError("");
    setErrorScope("authoring");
    setRevisionConflict(false);
    setNotice("");
    let attemptedOps: Array<Record<string, unknown>> | null = null;
    try {
      const { operations, summary } = await resolveBatchOperations();
      attemptedOps = operations;
      await submitChangeSet(operations, summary);
      setNotice(`Committed "${summary}" into a new ontology revision.`);
      clearCurrentAuthoringForm();
      setStagedQueue([]);
      setPreflight(null);
      await refreshAfterMutation(draft.projectId);
      if (inspectedEntity && inspectedEntity.projectId === draft.projectId) {
        void inspectNode(inspectedEntity.iri, inspectedKind, false);
      }
    } catch (reason) {
      recordMutationError(reason, "Commit failed.", "authoring");
      if (attemptedOps && reason instanceof PlatformApiError && reason.status === 422) {
        await runPreflight(attemptedOps);
      }
    } finally {
      setBusy("");
    }
  }

  async function commitAuthoring(event: FormEvent) {
    event.preventDefault();
    await commitBatch();
  }

  async function inspectNode(iri: string, kind: string, autoScroll = true) {
    if (!draft || !project || draft.projectId !== project.id) return;
    const targetProjectId = draft.projectId;
    setBusy(`inspect-${iri}`);
    setError("");
    setErrorScope("page");
    setRevisionConflict(false);
    try {
      const detail = await platformApi<EntityDetail>(
        `/projects/${encodeURIComponent(targetProjectId)}/entities?iri=${encodeURIComponent(iri)}`,
      );
      if (prevProjectIdRef.current !== targetProjectId) return;
      const scopedDetail: EntityDetail = { ...detail, projectId: targetProjectId };
      setInspectedEntity(scopedDetail);
      setInspectedKind(kind);
      if (autoScroll && typeof window !== "undefined") {
        window.requestAnimationFrame(() => {
          inspectorRef.current?.scrollIntoView({ behavior: "smooth", block: "nearest" });
        });
      }
    } catch (reason) {
      if (prevProjectIdRef.current !== targetProjectId) return;
      setError(reason instanceof Error ? reason.message : "Failed to inspect entity.");
      setErrorScope("page");
    } finally {
      setBusy("");
    }
  }

  const fallbackCatalogNodes = useMemo(() => {
    const q = catalogQuery.trim().toLowerCase();
    return (graph?.nodes ?? []).filter((n) => {
      if (catalogKind !== "ALL") {
        const upper = n.kind.toUpperCase().replace(/[^A-Z]/g, "");
        const target = catalogKind.toUpperCase().replace(/[^A-Z]/g, "");
        if (!upper.includes(target)) return false;
      }
      if (!q) return true;
      return (n.label || "").toLowerCase().includes(q) || n.id.toLowerCase().includes(q);
    });
  }, [graph?.nodes, catalogQuery, catalogKind]);

  const displayedCatalogItems = catalogTotals ? catalogItems : fallbackCatalogNodes;
  const displayedCatalogTotal = catalogTotals ? catalogTotalMatching : fallbackCatalogNodes.length;

  const showTopError = Boolean(error) && (view !== "MODEL" || errorScope === "page" || (errorScope === "inspector" && !inspectedEntity));

  function renderErrorAlert() {
    if (!error) return null;
    return (
      <div ref={errorBannerRef} className="alert error" role="alert">
        <span>{error}</span>
        {revisionConflict ? (
          <button
            type="button"
            className="btn secondary sm"
            disabled={Boolean(busy)}
            onClick={() => {
              setRevisionConflict(false);
              setError("");
              void loadAll();
            }}
          >
            Reload Latest Revision
          </button>
        ) : null}
      </div>
    );
  }

  return (
    <ProductShell active="ontology" title="Ontology Studio">
      <div className="og-page">
        {loading && !draft ? (
          <ProductPageState kind="loading" title="Loading Ontology Studio" detail="Fetching active OWL/SHACL revision, graph topology, and revision history." compact />
        ) : !draft || !project ? (
          <ProductPageState
            kind="empty"
            title="No Workspace Selected"
            detail="Create a governed workspace or import a standard RDF/OWL file from Workspace first."
            actionLabel="Open Workspace"
            actionHref="/"
            compact
          />
        ) : (
          <>
            <OntologyWorkspaceNavigation view={view} onViewChange={selectView} />

            {showTopError ? renderErrorAlert() : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div
              id={`ontology-panel-${view}`}
              role="tabpanel"
              aria-labelledby={`ontology-tab-${view}`}
              className="og-stack-lg"
            >
              {view === "MODEL" ? (
                <div className="og-stack-lg">
                  <div className="collab-kpis">
                    <article><span>OWL Classes</span><b>{classTotal}</b><small>owl:Class</small></article>
                    <article><span>Object Properties</span><b>{objectPropTotal}</b><small>owl:ObjectProperty</small></article>
                    <article><span>Datatype Properties</span><b>{dataPropTotal}</b><small>owl:DatatypeProperty</small></article>
                    <article><span>Individuals &amp; SHACL</span><b>{individualTotal}</b><small>{draft.ontologyStatementCount} OWL · {draft.shapeStatementCount} SHACL</small></article>
                  </div>

                  <div className="collab-grid">
                    <section className="collab-card">
                      <header>
                        <div><span className="step">01</span><h2>Governed OWL, ABox &amp; SHACL Authoring</h2></div>
                        <div className="og-segmented" role="tablist" aria-label="Ontology authoring mode">
                          {AUTHORING_MODES.map((mode, idx) => {
                            const selected = authoringMode === mode;
                            const tabLabel =
                              mode === "ENTITY"
                                ? "Entity & TBox"
                                : mode === "ABOX"
                                  ? "ABox Assertion"
                                  : "SHACL Shape";
                            return (
                              <button
                                key={mode}
                                ref={(el) => {
                                  authoringTabRefs.current[idx] = el;
                                }}
                                id={`authoring-tab-${mode}`}
                                type="button"
                                role="tab"
                                aria-selected={selected}
                                aria-controls={selected ? "ontology-authoring-panel" : undefined}
                                tabIndex={selected ? 0 : -1}
                                className={selected ? "active" : ""}
                                onClick={() => {
                                  setAuthoringMode(mode);
                                  setPreflight(null);
                                }}
                                onKeyDown={(e) => handleAuthoringTabKeyDown(e, idx)}
                              >
                                {tabLabel}
                              </button>
                            );
                          })}
                        </div>
                      </header>

                      <div
                        id="ontology-authoring-panel"
                        role="tabpanel"
                        aria-labelledby={`authoring-tab-${authoringMode}`}
                      >
                        <form
                          onChange={() => {
                            if (preflight) setPreflight(null);
                          }}
                          onSubmit={(e) => void commitAuthoring(e)}
                          className="og-stack-md"
                        >
                        <fieldset className="og-fieldset-clean" disabled={!caps.canModel}>
                          <legend className="og-sr-only">Ontology authoring inputs</legend>
                          <datalist id="ontogate-classes">
                            {classes.map((c) => <option key={c.id} value={c.id}>{c.label}</option>)}
                          </datalist>
                          {authoringMode === "ENTITY" ? (
                            <>
                              <div className="og-field">
                                <label htmlFor="ont-entity-kind">Entity Kind</label>
                                <select
                                  id="ont-entity-kind"
                                  value={entityType}
                                  onChange={(e) => setEntityType(e.target.value as typeof entityType)}
                                >
                                  <option value="Class">owl:Class</option>
                                  <option value="ObjectProperty">owl:ObjectProperty</option>
                                  <option value="DatatypeProperty">owl:DatatypeProperty</option>
                                  <option value="NamedIndividual">owl:NamedIndividual</option>
                                </select>
                              </div>
                              <div className="og-grid-2">
                                <div className="og-field">
                                  <label htmlFor="ont-local-name">Local Name or IRI *</label>
                                  <input
                                    id="ont-local-name"
                                    value={localName}
                                    onChange={(e) => setLocalName(e.target.value)}
                                    placeholder="e.g. DeviceComponent"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-entity-label">Label (rdfs:label)</label>
                                  <input
                                    id="ont-entity-label"
                                    value={label}
                                    onChange={(e) => setLabel(e.target.value)}
                                    placeholder="Human-readable label"
                                    dir="auto"
                                  />
                                </div>
                              </div>
                              <div className="og-field">
                                <label htmlFor="ont-entity-comment">Description (rdfs:comment)</label>
                                <input
                                  id="ont-entity-comment"
                                  value={comment}
                                  onChange={(e) => setComment(e.target.value)}
                                  placeholder="Optional definition"
                                  dir="auto"
                                />
                              </div>
                              <div className={entityType === "Class" ? "og-grid-2" : "og-stack-sm"}>
                                <div className="og-field">
                                  <label htmlFor="ont-parent-domain">
                                    {entityType === "Class"
                                      ? "Parent Class (rdfs:subClassOf, optional)"
                                      : entityType === "NamedIndividual"
                                        ? "rdf:type Class (optional)"
                                        : "Domain Class (rdfs:domain, optional)"}
                                  </label>
                                  <input
                                    id="ont-parent-domain"
                                    list="ontogate-classes"
                                    value={parentOrDomain}
                                    onChange={(e) => setParentOrDomain(e.target.value)}
                                    placeholder="Select or enter class IRI"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                  />
                                </div>
                                {entityType === "Class" ? (
                                  <div className="og-field">
                                    <label htmlFor="ont-disjoint-class">Disjoint Class (owl:disjointWith, optional)</label>
                                    <input
                                      id="ont-disjoint-class"
                                      list="ontogate-classes"
                                      value={disjointClassIri}
                                      onChange={(e) => setDisjointClassIri(e.target.value)}
                                      placeholder="Select or enter disjoint class IRI"
                                      autoCorrect="off"
                                      autoCapitalize="none"
                                      spellCheck={false}
                                    />
                                  </div>
                                ) : null}
                              </div>
                              {entityType === "ObjectProperty" ? (
                                <div className="og-field">
                                  <label htmlFor="ont-obj-range">Range Class (rdfs:range, optional)</label>
                                  <input
                                    id="ont-obj-range"
                                    list="ontogate-classes"
                                    value={rangeIri}
                                    onChange={(e) => setRangeIri(e.target.value)}
                                    placeholder="Select or enter class IRI"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                  />
                                </div>
                              ) : null}
                              {entityType === "DatatypeProperty" ? (
                                <div className="og-field">
                                  <label htmlFor="ont-data-range">XSD Datatype Range (rdfs:range)</label>
                                  <select id="ont-data-range" value={datatypeRange} onChange={(e) => setDatatypeRange(e.target.value)}>
                                    <option value="">Unspecified (any literal)</option>
                                    {XSD_TYPES.map((dt) => (
                                      <option key={dt.iri} value={dt.iri}>{dt.label}</option>
                                    ))}
                                  </select>
                                </div>
                              ) : null}
                            </>
                          ) : authoringMode === "ABOX" ? (
                            <>
                              <div className="og-field">
                                <label htmlFor="ont-abox-kind">ABox Assertion Kind</label>
                                <select id="ont-abox-kind" value={aboxKind} onChange={(e) => setAboxKind(e.target.value as "OBJECT" | "DATA")}>
                                  <option value="OBJECT">ObjectPropertyAssertion (Individual → Individual)</option>
                                  <option value="DATA">DataPropertyAssertion (Individual → Typed Literal)</option>
                                </select>
                              </div>
                              <div className="og-grid-2">
                                <div className="og-field">
                                  <label htmlFor="ont-abox-subject">Subject Individual *</label>
                                  <input
                                    id="ont-abox-subject"
                                    list="ontogate-studio-individuals"
                                    value={aboxSubject || individuals[0]?.id || ""}
                                    onChange={(e) => setAboxSubject(e.target.value)}
                                    placeholder="e.g. sensor-01"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                  <datalist id="ontogate-studio-individuals">
                                    {individuals.map((ind) => <option key={ind.id} value={ind.id}>{ind.label}</option>)}
                                  </datalist>
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-abox-property">{aboxKind === "OBJECT" ? "Object Property *" : "Datatype Property *"}</label>
                                  <input
                                    id="ont-abox-property"
                                    list={aboxKind === "OBJECT" ? "ontogate-studio-objprops" : "ontogate-studio-dataprops"}
                                    value={aboxProperty || (aboxKind === "OBJECT" ? objectProperties[0]?.id : datatypeProperties[0]?.id) || ""}
                                    onChange={(e) => setAboxProperty(e.target.value)}
                                    placeholder={aboxKind === "OBJECT" ? "e.g. monitors" : "e.g. serialCode"}
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                  <datalist id="ontogate-studio-objprops">
                                    {objectProperties.map((p) => <option key={p.id} value={p.id}>{p.label}</option>)}
                                  </datalist>
                                  <datalist id="ontogate-studio-dataprops">
                                    {datatypeProperties.map((p) => <option key={p.id} value={p.id}>{p.label}</option>)}
                                  </datalist>
                                </div>
                              </div>
                              {aboxKind === "OBJECT" ? (
                                <div className="og-field">
                                  <label htmlFor="ont-abox-target-ind">Target Individual *</label>
                                  <input
                                    id="ont-abox-target-ind"
                                    list="ontogate-studio-individuals"
                                    value={aboxTarget}
                                    onChange={(e) => setAboxTarget(e.target.value)}
                                    placeholder="e.g. reactor-01"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                </div>
                              ) : (
                                <div className="og-grid-2">
                                  <div className="og-field">
                                    <label htmlFor="ont-abox-target-lit">Literal Value *</label>
                                    <input
                                      id="ont-abox-target-lit"
                                      value={aboxTarget}
                                      onChange={(e) => setAboxTarget(e.target.value)}
                                      placeholder="e.g. SN-2026-01"
                                      dir="auto"
                                      required
                                    />
                                  </div>
                                  <div className="og-field">
                                    <label htmlFor="ont-abox-datatype">XSD Datatype</label>
                                    <select id="ont-abox-datatype" value={aboxDatatype} onChange={(e) => setAboxDatatype(e.target.value)}>
                                      {XSD_TYPES.map((dt) => <option key={dt.iri} value={dt.iri}>{dt.label}</option>)}
                                    </select>
                                  </div>
                                </div>
                              )}
                            </>
                          ) : (
                            <>
                              <div className="og-grid-2">
                                <div className="og-field">
                                  <label htmlFor="ont-shape-target-class">Target owl:Class *</label>
                                  <input
                                    id="ont-shape-target-class"
                                    list="ontogate-classes"
                                    value={shapeTargetClass || classes[0]?.id || ""}
                                    onChange={(e) => setShapeTargetClass(e.target.value)}
                                    placeholder="e.g. Sensor"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-shape-path">Property Path (sh:path) *</label>
                                  <input
                                    id="ont-shape-path"
                                    list="ontogate-all-props"
                                    value={shapePath || allProperties[0]?.id || ""}
                                    onChange={(e) => setShapePath(e.target.value)}
                                    placeholder="e.g. serialCode"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                  <datalist id="ontogate-all-props">
                                    {allProperties.map((p) => <option key={p.id} value={p.id}>{p.label} ({humanizeEnum(p.kind)})</option>)}
                                  </datalist>
                                </div>
                              </div>
                              <div className="og-grid-2">
                                <div className="og-field">
                                  <label htmlFor="ont-shape-id">Shape Local Name / IRI (optional)</label>
                                  <input
                                    id="ont-shape-id"
                                    value={shapeId}
                                    onChange={(e) => setShapeId(e.target.value)}
                                    placeholder="Auto-generated if blank"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                  />
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-shape-constraint-kind">Value Constraint</label>
                                  <select
                                    id="ont-shape-constraint-kind"
                                    value={shapeConstraintKind}
                                    onChange={(e) => setShapeConstraintKind(e.target.value as typeof shapeConstraintKind)}
                                  >
                                    <option value="DATATYPE">XSD Datatype (sh:datatype)</option>
                                    <option value="CLASS">Target Class (sh:class)</option>
                                    <option value="NONE">Cardinality / Regex Only</option>
                                  </select>
                                </div>
                              </div>
                              {shapeConstraintKind === "DATATYPE" ? (
                                <div className="og-field">
                                  <label htmlFor="ont-shape-datatype">Required XSD Datatype</label>
                                  <select id="ont-shape-datatype" value={shapeDatatype} onChange={(e) => setShapeDatatype(e.target.value)}>
                                    {XSD_TYPES.map((dt) => <option key={dt.iri} value={dt.iri}>{dt.label}</option>)}
                                  </select>
                                </div>
                              ) : shapeConstraintKind === "CLASS" ? (
                                <div className="og-field">
                                  <label htmlFor="ont-shape-class">Required Target Class (sh:class) *</label>
                                  <input
                                    id="ont-shape-class"
                                    list="ontogate-classes"
                                    value={shapeClassIri}
                                    onChange={(e) => setShapeClassIri(e.target.value)}
                                    placeholder="Select or enter class IRI"
                                    autoCorrect="off"
                                    autoCapitalize="none"
                                    spellCheck={false}
                                    required
                                  />
                                </div>
                              ) : null}
                              <div className="og-grid-3">
                                <div className="og-field">
                                  <label htmlFor="ont-shape-min">sh:minCount</label>
                                  <input id="ont-shape-min" type="number" min={0} value={shapeMinCount} onChange={(e) => setShapeMinCount(e.target.value)} placeholder="0" />
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-shape-max">sh:maxCount</label>
                                  <input id="ont-shape-max" type="number" min={0} value={shapeMaxCount} onChange={(e) => setShapeMaxCount(e.target.value)} placeholder="Unbounded" />
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-shape-severity">Severity</label>
                                  <select id="ont-shape-severity" value={shapeSeverity} onChange={(e) => setShapeSeverity(e.target.value)}>
                                    <option value="http://www.w3.org/ns/shacl#Violation">sh:Violation</option>
                                    <option value="http://www.w3.org/ns/shacl#Warning">sh:Warning</option>
                                    <option value="http://www.w3.org/ns/shacl#Info">sh:Info</option>
                                  </select>
                                </div>
                              </div>
                              <div className="og-grid-2">
                                <div className="og-field">
                                  <label htmlFor="ont-shape-pattern">Regex Pattern (sh:pattern, optional)</label>
                                  <input id="ont-shape-pattern" value={shapePattern} onChange={(e) => setShapePattern(e.target.value)} placeholder="e.g. ^SN-[0-9]{4}$" />
                                </div>
                                <div className="og-field">
                                  <label htmlFor="ont-shape-message">Violation Message (sh:message)</label>
                                  <input id="ont-shape-message" dir="auto" value={shapeMessage} onChange={(e) => setShapeMessage(e.target.value)} placeholder="Optional diagnostic message" />
                                </div>
                              </div>
                            </>
                          )}

                          <div className="og-row-wrap">
                            <button type="button" className="btn secondary" disabled={Boolean(busy) || !caps.canModel} onClick={() => void runPreflight()}>
                              {busy === "preflight" ? "Checking..." : "Preflight Check"}
                            </button>
                            <button type="button" className="btn secondary" disabled={Boolean(busy) || !caps.canModel} onClick={() => void stageCurrentOperation()}>
                              {busy === "stage" ? "Staging..." : "+ Stage Step"}
                            </button>
                            {stagedQueue.length > 0 ? (
                              <button type="button" className="btn primary" disabled={Boolean(busy) || !caps.canModel} onClick={() => void commitBatch()}>
                                {busy === "commit" ? "Committing..." : `Commit Atomic Queue (${stagedQueue.length})`}
                              </button>
                            ) : (
                              <button type="submit" className="btn primary" disabled={Boolean(busy) || !caps.canModel}>
                                {busy === "commit" ? "Committing..." : "Commit ChangeSet"}
                              </button>
                            )}
                          </div>
                        </fieldset>
                        </form>
                      </div>

                      {error && errorScope === "authoring" ? renderErrorAlert() : null}

                      {stagedQueue.length > 0 ? (
                        <div className="og-subpanel">
                          <div className="og-row-between">
                            <strong>Staged Atomic ChangeSet Queue ({stagedQueue.length} step{stagedQueue.length === 1 ? "" : "s"})</strong>
                            <button
                              type="button"
                              className="btn secondary sm"
                              disabled={Boolean(busy)}
                              onClick={() => {
                                setStagedQueue([]);
                                setPreflight(null);
                              }}
                            >
                              Clear Queue
                            </button>
                          </div>
                          <ul className="og-list-compact">
                            {stagedQueue.map((item) => (
                              <li key={item.id}>
                                <span>{item.summary} ({item.operations.length} op)</span>{" "}
                                <button
                                  type="button"
                                  className="og-rev-copy"
                                  aria-label={`Remove staged step ${item.summary}`}
                                  onClick={() => {
                                    setStagedQueue((prev) => prev.filter((it) => it.id !== item.id));
                                    setPreflight(null);
                                  }}
                                >
                                  Remove
                                </button>
                              </li>
                            ))}
                          </ul>
                        </div>
                      ) : null}

                      {preflight ? (
                        <div
                          className={`og-callout ${!preflight.applicable || preflight.owlConsistent === false || preflight.owlCoherent === false || preflight.shaclConforms === false ? "og-callout-danger" : (preflight.conflicts?.length ?? 0) > 0 ? "og-callout-warn" : "og-callout-success"}`}
                          role={preflight.applicable ? "status" : "alert"}
                        >
                          <span>
                            Preflight: <strong>{preflight.applicable ? "Applicable" : "Blocked"}</strong> · {preflight.operationCount} op(s) · {preflight.conflicts?.length ?? 0} conflict(s)
                            {typeof preflight.owlConsistent === "boolean"
                              ? ` · OWL: ${preflight.owlConsistent === false ? "Inconsistent" : preflight.owlCoherent === false ? "Incoherent" : humanizeEnum(preflight.owlReasoningStatus || "Consistent")}`
                              : ""}
                            {typeof preflight.shaclConforms === "boolean"
                              ? ` · SHACL: ${preflight.shaclConforms ? "Conforms" : `${preflight.shaclViolationCount ?? preflight.shaclIssues?.length ?? 1} Violation(s)`}`
                              : ""}
                          </span>
                          {(preflight.owlDiagnostics?.length ?? 0) > 0 ? (
                            <ul className="og-list-compact">
                              {(preflight.owlDiagnostics ?? []).slice(0, 6).map((diag, idx) => (
                                <li key={`owl-${idx}`}><code>[OWL 2 EL]</code> {diag}</li>
                              ))}
                            </ul>
                          ) : null}
                          {(preflight.shaclIssues?.length ?? 0) > 0 ? (
                            <ul className="og-list-compact">
                              {(preflight.shaclIssues ?? []).slice(0, 6).map((iss, idx) => (
                                <li key={`shacl-${idx}`}>
                                  <code>[{iss.layer || "SHACL"} · {compactIri(iss.severity || "Violation", draft.baseIri)}]</code>{" "}
                                  {iss.focusNode ? <><b>{compactIri(iss.focusNode, draft.baseIri)}</b> </> : null}
                                  {iss.resultPath ? <>({compactIri(iss.resultPath, draft.baseIri)}): </> : null}
                                  {iss.message || "Constraint violation"}
                                </li>
                              ))}
                            </ul>
                          ) : null}
                          {(preflight.conflicts?.length ?? 0) > 0 ? (
                            <ul className="og-list-compact">
                              {(preflight.conflicts ?? []).slice(0, 6).map((c, idx) => (
                                <li key={`conf-${idx}`}>
                                  <code>[{c.type} · {c.severity}]</code> {compactIri(c.subject, draft.baseIri)}
                                  {c.predicate ? `.${compactIri(c.predicate, draft.baseIri)}` : ""}:{" "}
                                  {c.existingValue ? <>existing=<code>{c.existingValue}</code> vs </> : null}
                                  {c.incomingValue ? <>incoming=<code>{c.incomingValue}</code></> : null}
                                </li>
                              ))}
                            </ul>
                          ) : null}
                        </div>
                      ) : null}
                    </section>

                    <OntologyTopologyCanvas
                      graph={graph}
                      neighborhood={neighborhood}
                      focusNeighborhood={focusNeighborhood}
                      onToggleFocusNeighborhood={() => setFocusNeighborhood((prev) => !prev)}
                      inspectedEntityIri={inspectedEntity?.iri ?? null}
                      allEntitiesTotal={allEntitiesTotal}
                      annotationPropertyCount={annotationProperties.length}
                      showAnnotationProps={showAnnotationProps}
                      onShowAnnotationPropsChange={setShowAnnotationProps}
                      revision={draft.revision}
                      onInspectNode={(iri, kind, autoScroll) => void inspectNode(iri, kind, autoScroll)}
                    >
                      {allEntitiesTotal > 0 ? (
                        <div className="og-row-wrap">
                          <label htmlFor="ont-catalog-search" className="og-sr-only">Filter ontology entities</label>
                          <input
                            id="ont-catalog-search"
                            type="search"
                            dir="auto"
                            className="og-flex-1"
                            value={catalogQuery}
                            onChange={(e) => {
                              setCatalogQuery(e.target.value);
                              setCatalogOffset(0);
                            }}
                            placeholder="Search all entities by label or IRI..."
                          />
                          <label htmlFor="ont-catalog-kind" className="og-sr-only">Filter entities by OWL kind</label>
                          <select
                            id="ont-catalog-kind"
                            className="og-inline-select"
                            value={catalogKind}
                            onChange={(e) => {
                              setCatalogKind(e.target.value);
                              setCatalogOffset(0);
                            }}
                          >
                            <option value="ALL">All Kinds ({allEntitiesTotal})</option>
                            <option value="CLASS">OWL Class ({classTotal})</option>
                            <option value="OBJECT_PROPERTY">Object Property ({objectPropTotal})</option>
                            <option value="DATATYPE_PROPERTY">Datatype Property ({dataPropTotal})</option>
                            <option value="INDIVIDUAL">Named Individual ({individualTotal})</option>
                          </select>
                        </div>
                      ) : null}

                      <div
                        className="collab-list og-scroll-box-catalog"
                        tabIndex={0}
                        role="region"
                        aria-label="Ontology entity catalog"
                      >
                        {displayedCatalogItems.length === 0 && allEntitiesTotal > 0 ? (
                          <p className="empty">No entities match the current search/kind filter.</p>
                        ) : (
                          displayedCatalogItems.map((node) => {
                            const isSelected = inspectedEntity?.iri === node.id;
                            const nodeLabel = node.label || short(node.id);
                            return (
                              <article key={node.id} className={isSelected ? "selected" : ""}>
                                <div>
                                  <span className="og-row-wrap">
                                    <b dir="auto" className="og-bidi-isolate">{nodeLabel}</b>
                                    <code>{humanizeEnum(node.kind)}</code>
                                  </span>
                                  <button
                                    type="button"
                                    className="btn secondary sm"
                                    disabled={Boolean(busy)}
                                    aria-label={
                                      busy === `inspect-${node.id}`
                                        ? `Loading ${nodeLabel}`
                                        : isSelected
                                          ? `Inspecting ${nodeLabel}`
                                          : `Inspect ${nodeLabel}`
                                    }
                                    onClick={() => void inspectNode(node.id, node.kind, true)}
                                  >
                                    {busy === `inspect-${node.id}` ? "Loading..." : isSelected ? "Inspecting" : "Inspect"}
                                  </button>
                                </div>
                                <p className="og-iri-text">{node.id}</p>
                              </article>
                            );
                          })
                        )}
                      </div>

                      {catalogTotals && displayedCatalogTotal > CATALOG_PAGE_SIZE ? (
                        <div className="og-row-between">
                          <span className="og-text-xs og-muted">
                            Showing {Math.min(displayedCatalogTotal, catalogOffset + 1)}–
                            {Math.min(displayedCatalogTotal, catalogOffset + displayedCatalogItems.length)} of {displayedCatalogTotal} entities
                          </span>
                          <div className="og-row-xs">
                            <button
                              type="button"
                              className="btn secondary sm"
                              disabled={catalogOffset <= 0}
                              onClick={() => setCatalogOffset((prev) => Math.max(0, prev - CATALOG_PAGE_SIZE))}
                            >
                              ← Prev
                            </button>
                            <button
                              type="button"
                              className="btn secondary sm"
                              disabled={!catalogHasMore}
                              onClick={() => setCatalogOffset((prev) => prev + CATALOG_PAGE_SIZE)}
                            >
                              Next →
                            </button>
                          </div>
                        </div>
                      ) : null}
                    </OntologyTopologyCanvas>
                  </div>

                  {inspectedEntity ? (
                    <OntologyEntityInspector
                      key={`${inspectedEntity.projectId}:${inspectedEntity.iri}`}
                      sectionRef={inspectorRef}
                      projectId={project.id}
                      draftProjectId={draft.projectId}
                      baseIri={draft.baseIri}
                      defaultLanguage={draft.defaultLanguage || "en"}
                      entity={inspectedEntity}
                      entityKind={inspectedKind}
                      canModel={caps.canModel}
                      busy={busy}
                      errorAlert={error && errorScope === "inspector" ? renderErrorAlert() : null}
                      onBusyChange={setBusy}
                      onNotice={setNotice}
                      onClearFeedback={() => {
                        setError("");
                        setErrorScope("inspector");
                        setRevisionConflict(false);
                        setNotice("");
                      }}
                      onMutationError={(reason, fallback) => recordMutationError(reason, fallback, "inspector")}
                      onWorkspaceMismatch={() => {
                        setInspectedEntity(null);
                        setError("Workspace changed before annotation update could be committed. Select an entity from the active workspace.");
                        setErrorScope("page");
                      }}
                      onSubmitChangeSet={submitChangeSet}
                      onRefreshAfterMutation={refreshAfterMutation}
                      onReloadEntity={(iri, kind) => inspectNode(iri, kind, false)}
                      onClose={() => {
                        setInspectedEntity(null);
                        setFocusNeighborhood(false);
                      }}
                    />
                  ) : null}

                  <section className="collab-card full">
                    <header>
                      <div><span className="step">{inspectedEntity ? "04" : "03"}</span><h2>ChangeSet Revision History ({changeSets.length})</h2></div>
                      <small>Immutable SHA-256 revision lineage</small>
                    </header>
                    <div className="collab-list">
                      {changeSets.length === 0 ? (
                        <p className="empty">Initial empty revision. Author entities or import RDF to record ChangeSets.</p>
                      ) : (
                        changeSets.slice(0, 12).map((cs) => {
                          const rev = cs.resultRevision || cs.resultingRevision || cs.revision || "";
                          return (
                            <article key={cs.id}>
                              <div><b>{cs.message || cs.id}</b><code>{rev ? rev.slice(0, 17) : "—"}</code></div>
                              <footer><span>{cs.createdAt ? `${cs.createdAt.slice(0, 16).replace("T", " ")} UTC` : "—"}</span></footer>
                            </article>
                          );
                        })
                      )}
                    </div>
                  </section>
                </div>
              ) : view === "ANALYTICS" ? (
                <Suspense fallback={<section className="collab-loading">Loading TBox Graph Analytics...</section>}>
                  <GraphAnalyticsPanel
                    key={project.id}
                    projectId={draft.projectId}
                    baseIri={draft.baseIri}
                    currentRevision={draft.revision}
                    canEdit={caps.canModel}
                    onDraftProperty={(fromIri, toIri) => {
                      setAuthoringMode("ENTITY");
                      setEntityType("ObjectProperty");
                      setParentOrDomain(fromIri);
                      setRangeIri(toIri);
                      setLocalName(`relates${short(fromIri)}To${short(toIri)}`);
                      setLabel(`relates ${short(fromIri)} to ${short(toIri)}`);
                      selectView("MODEL");
                      setNotice(`Pre-filled owl:ObjectProperty linking ${short(fromIri)} → ${short(toIri)}. Run Preflight Check or Commit ChangeSet.`);
                    }}
                  />
                </Suspense>
              ) : view === "TIMELINE" ? (
                <Suspense fallback={<section className="collab-loading">Loading Bi-Temporal ABox Timeline...</section>}>
                  <BiTemporalTimelinePanel
                    key={project.id}
                    projectId={draft.projectId}
                    baseIri={draft.baseIri}
                    currentRevision={draft.revision}
                    individuals={individuals.map((i) => ({ id: i.id, label: i.label || short(i.id) }))}
                    objectProperties={objectProperties.map((p) => ({ id: p.id, label: p.label || short(p.id) }))}
                    datatypeProperties={datatypeProperties.map((p) => ({ id: p.id, label: p.label || short(p.id) }))}
                    canModel={caps.canModel}
                    onCommitted={() => refreshAfterMutation(draft.projectId)}
                  />
                </Suspense>
              ) : view === "SOURCE" ? (
                <Suspense fallback={<section className="collab-loading">Loading OWL / Turtle Source...</section>}>
                  <OntologySourceDiffPanel
                    key={project.id}
                    projectId={draft.projectId}
                    baseIri={draft.baseIri}
                    currentRevision={draft.revision}
                    turtle={draft.turtle}
                    changeSets={changeSets}
                    canModel={caps.canModel}
                    onImported={() => refreshAfterMutation(draft.projectId)}
                  />
                </Suspense>
              ) : (
                <Suspense fallback={<section className="collab-loading">Loading AI Proposals...</section>}>
                  <OntologyAiProposalsPanel
                    key={project.id}
                    projectId={draft.projectId}
                    baseIri={draft.baseIri}
                    defaultLanguage={draft.defaultLanguage || "en"}
                    currentRevision={draft.revision}
                    canModel={caps.canModel}
                    onApplied={() => refreshAfterMutation(draft.projectId)}
                  />
                </Suspense>
              )}
            </div>
          </>
        )}
      </div>
    </ProductShell>
  );
}
