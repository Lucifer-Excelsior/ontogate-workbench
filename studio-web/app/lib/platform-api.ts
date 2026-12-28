// SPDX-License-Identifier: Apache-2.0
export type Identity = {
  actorId: string;
  displayName: string;
  organizationId?: string;
  tenantId?: string;
};

export class PlatformApiError extends Error {
  constructor(
    public readonly status: number,
    message: string,
    public readonly code?: string,
  ) {
    super(message);
    this.name = "PlatformApiError";
  }
}

const API = "/api/platform";
const GET_CACHE_TTL_MS = 8_000;
const responseCache = new Map<string, { expiresAt: number; value: unknown }>();
const inFlightGets = new Map<string, Promise<unknown>>();
const LOCAL_IDENTITY_KEY = "ontology-studio.local-identity";
export const DEFAULT_LOCAL_IDENTITY: Identity = {
  actorId: "urn:user:local-owner",
  displayName: "Local Owner",
  organizationId: "urn:organization:local",
  tenantId: "urn:tenant:local",
};

const STANDARD_PREFIXES: Array<[string, string]> = [
  ["http://www.w3.org/1999/02/22-rdf-syntax-ns#", "rdf:"],
  ["http://www.w3.org/2000/01/rdf-schema#", "rdfs:"],
  ["http://www.w3.org/2002/07/owl#", "owl:"],
  ["http://www.w3.org/2001/XMLSchema#", "xsd:"],
  ["http://www.w3.org/ns/shacl#", "sh:"],
  ["http://www.w3.org/ns/prov#", "prov:"],
  ["http://www.w3.org/ns/sosa/", "sosa:"],
  ["http://www.w3.org/ns/ssn/", "ssn:"],
  ["http://purl.obolibrary.org/obo/", "obo:"],
  ["http://purl.org/dc/terms/", "dcterms:"],
  ["http://www.w3.org/2004/02/skos/core#", "skos:"],
  ["http://xmlns.com/foaf/0.1/", "foaf:"],
  ["http://www.w3.org/ns/dcat#", "dcat:"],
  ["https://schema.org/", "schema:"],
  ["http://schema.org/", "schema:"],
  ["http://www.w3.org/2006/time#", "time:"],
  ["https://w3id.org/ontogate-workbench/ns/bitemporal#", "ontogate:"],
];

export function compactIri(value?: string | null, baseIri?: string | null): string {
  const raw = value?.trim() || "";
  if (!raw) return "—";
  if (baseIri) {
    const cleanBase = baseIri.trim();
    const normalizedBase = cleanBase.endsWith("#") || cleanBase.endsWith("/")
      ? cleanBase
      : `${cleanBase}#`;
    if (raw.startsWith(normalizedBase) && raw.length > normalizedBase.length) {
      return `:${raw.slice(normalizedBase.length)}`;
    }
    if (raw.startsWith(cleanBase) && raw.length > cleanBase.length) {
      const tail = raw.slice(cleanBase.length).replace(/^[#/]+/, "");
      if (tail) return `:${tail}`;
    }
  }
  for (const [ns, prefix] of STANDARD_PREFIXES) {
    if (raw.startsWith(ns) && raw.length > ns.length) {
      const local = raw.slice(ns.length);
      if (prefix === "obo:" && /^[A-Za-z]+_\d+$/.test(local)) {
        return local.replace("_", ":");
      }
      return `${prefix}${local}`;
    }
  }
  if (/^https?:\/\//i.test(raw)) {
    const idx = Math.max(raw.lastIndexOf("#"), raw.lastIndexOf("/"));
    if (idx > 8 && idx < raw.length - 1) {
      const host = (raw.replace(/^https?:\/\//i, "").split("/")[0] || "").replace(/^www\./i, "");
      const local = raw.slice(idx + 1);
      if (/^[A-Za-z]+_\d+$/.test(local)) {
        return local.replace("_", ":");
      }
      const trimmedLocal = local.length <= 40 ? local : `${local.slice(0, 36)}…`;
      return host ? `${host}/${trimmedLocal}` : trimmedLocal;
    }
  }
  const urnUuid = raw.match(
    /^urn:([a-z0-9-]+):([0-9a-f]{8})-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
  );
  if (urnUuid) {
    return `${urnUuid[1]}:${urnUuid[2]}`;
  }
  return raw;
}

const ENUM_LABELS: Record<string, string> = {
  TURTLE: "Turtle (.ttl)",
  RDF_XML: "RDF/XML (.rdf)",
  JSON_LD: "JSON-LD (.jsonld)",
  N_TRIPLES: "N-Triples (.nt)",
  KEEP_CURRENT: "Keep Current Triples",
  USE_INCOMING: "Overwrite With Incoming",
  SKIP_NULL: "Skip Null Values",
  QUARANTINE: "Quarantine Null Records",
  READ_ONLY: "Read-Only",
  READ_WRITE: "Read / Write",
  MOCK: "Mock Fixture",
  API: "REST / HTTP API",
  DATABASE: "Relational Database (JDBC)",
  FILE: "Structured File",
  DOCUMENT: "Document Corpus",
  KNOWLEDGE_BASE: "Knowledge Base",
  BUSINESS_SYSTEM: "Business System",
  SCALAR: "Scalar Literal Property",
  RELATIONSHIP: "Object Property Relationship",
  CLASS: "OWL Class",
  OBJECT_PROPERTY: "Object Property",
  DATATYPE_PROPERTY: "Datatype Property",
  INDIVIDUAL: "Named Individual",
  COHERENT_INCOMPLETE: "Coherent (OWL 2 EL Subset)",
  COHERENT: "Coherent",
  INCOHERENT: "Incoherent",
  LOCAL_DETERMINISTIC: "Local Deterministic",
  OPENAI: "OpenAI",
  ANTHROPIC: "Anthropic",
  OPENAI_COMPATIBLE: "OpenAI-Compatible",
  DASHSCOPE_COMPATIBLE: "DashScope-Compatible",
  OLLAMA_COMPATIBLE: "Ollama-Compatible",
  SPARQL_GSP: "W3C SPARQL 1.1 Graph Store (GSP)",
  LOCAL: "Embedded Apache Jena TDB2",
  MANUAL: "Manual Trigger Only",
  INTERVAL: "Recurring Interval Schedule",
  FULL: "Full Snapshot Replacement",
  WATERMARK: "Incremental Watermark",
  SINGLE: "Single Batch Fetch",
  OFFSET: "Offset / Limit Pagination",
};

export function humanizeEnum(value?: string | null): string {
  const raw = value?.trim() || "";
  if (!raw) return "—";
  if (ENUM_LABELS[raw]) return ENUM_LABELS[raw];
  if (/^[A-Z0-9_]+$/.test(raw)) {
    return raw
      .toLowerCase()
      .split("_")
      .filter(Boolean)
      .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
      .join(" ");
  }
  const urnUuid = raw.match(
    /^urn:([a-z0-9-]+):([0-9a-f]{8})-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
  );
  if (urnUuid) {
    return `${urnUuid[1]}:${urnUuid[2]}`;
  }
  return raw;
}

const AUDIT_EVENT_LABELS: Record<string, string> = {
  "release.created": "Release Package Published",
  "review.submitted": "Revision Submitted for Review",
  "review.approved": "Independent Review Approved",
  "review.rejected": "Review Changes Requested",
  "quality.policy.created": "Quality Governance Policy Initialized",
  "quality.policy.updated": "Quality Governance Policy Updated",
  "quality.run.completed": "Quality Governance Run Completed",
  "quality.waiver.requested": "Quality Rule Waiver Requested",
  "quality.waiver.decided": "Quality Rule Waiver Decided",
  "quality.repairs.applied": "Automated Quality Repairs Applied",
  "materialization.plan.created": "Materialization Plan Created",
  "materialization.run.succeeded": "Materialization Run Succeeded",
  "materialization.run.partial": "Materialization Run Partial (Quarantined Rows)",
  "materialization.run.failed": "Materialization Run Failed",
  "materialization.run.unchanged": "Materialization Run Unchanged (Idempotent)",
  "materialization.run.rolled-back": "Materialization Run Rolled Back",
  "materialization.graph-store.configured": "External Graph Store Configured",
  "materialization.graph-store.synced": "External Graph Store Synchronized",
  "solution.mapping.created": "Semantic Mapping Created",
  "solution.mapping.deleted": "Semantic Mapping Removed",
};

export function humanizeAuditEvent(
  eventType?: string | null,
  detail?: string | null,
  governanceTier?: string | null,
): string {
  const raw = eventType?.trim() || "";
  if (!raw) return "Governance Event";
  if (raw === "review.approved") {
    const isPracticeSolo =
      governanceTier === "PRACTICE" ||
      /practice tier solo|solo sign-off/i.test(detail || "");
    return isPracticeSolo ? "Practice Self-Review Approved" : "Independent Review Approved";
  }
  if (AUDIT_EVENT_LABELS[raw]) return AUDIT_EVENT_LABELS[raw];
  return raw
    .split(/[._-]+/)
    .filter(Boolean)
    .map((part) => (part.toLowerCase() === "rdf" || part.toLowerCase() === "owl" || part.toLowerCase() === "shacl" || part.toLowerCase() === "mcp"
      ? part.toUpperCase()
      : part.charAt(0).toUpperCase() + part.slice(1)))
    .join(" ");
}

export function formatOwlProfileViolation(
  raw: string,
  baseIri?: string | null,
): { kind: string; summary: string } {
  const trimmed = raw.trim();
  const cleaned = trimmed.replace(/\s+in\s+OntologyID\([\s\S]*?\)\s*\]?$/i, "]");
  const colonIdx = cleaned.indexOf(":");
  const rawKind = colonIdx > 0 ? cleaned.slice(0, colonIdx).trim() : "OWL2ELProfileNotice";
  const kind = rawKind.replace(/([a-z])([A-Z])/g, "$1 $2");
  let body = colonIdx > 0 ? cleaned.slice(colonIdx + 1).trim() : cleaned;
  body = body.replace(/<([^<>]+)>/g, (_m, iri: string) => compactIri(iri, baseIri));
  return { kind, summary: body };
}

export type ProjectCapabilities = {
  loaded: boolean;
  isOwner: boolean;
  canModel: boolean;
  canReview: boolean;
  canPublish: boolean;
  canOperate: boolean;
  isViewerOnly: boolean;
};

export function projectCapabilities(roles?: string[] | null): ProjectCapabilities {
  if (!Array.isArray(roles) || roles.length === 0) {
    return {
      loaded: false,
      isOwner: false,
      canModel: true,
      canReview: true,
      canPublish: true,
      canOperate: true,
      isViewerOnly: false,
    };
  }
  const upper = new Set(roles.map((r) => String(r).toUpperCase()));
  const isOwner = upper.has("OWNER");
  const canModel = isOwner || upper.has("MODELER");
  const canReview = isOwner || upper.has("REVIEWER");
  const canPublish = isOwner || upper.has("PUBLISHER");
  const canOperate = isOwner || upper.has("OPERATOR");
  const isViewerOnly = !isOwner && !canModel && !canReview && !canPublish && !canOperate;
  return { loaded: true, isOwner, canModel, canReview, canPublish, canOperate, isViewerOnly };
}

export function localizedDiagnostic(
  value?: string | null,
  fallback = "Action could not be completed. Check the configuration and try again.",
  status?: number,
): string {
  const technical = value?.trim() || "";
  if (/submitter cannot|author cannot|independent review is required/i.test(technical)) {
    return `Separation of Duties (SoD) policy blocked this action: an independent reviewer is required in STANDARD tier. (${technical})`;
  }
  if (status === 403) {
    const suffix = technical ? ` (${technical})` : "";
    return `Permission denied (HTTP 403): the current actor does not hold the required role for this operation.${suffix}`;
  }
  if (status === 422) {
    return technical || fallback;
  }
  if (!technical) return fallback;
  const allowTlsDiagnostic =
    status === undefined || status === 0 || status === 502 || status === 503 || status === 504;
  const rules: Array<[RegExp, string]> = [
    [
      /failed to fetch|network\s*error|networkerror|load failed/i,
      "Unable to reach the OntoGate API. Confirm the backend service is running and reachable.",
    ],
    [
      /connection refused|econnrefused|connectexception/i,
      "Target service refused the connection. Verify host, port, and service status.",
    ],
    [
      /timed?\s*out|timeout/i,
      "Request timed out. Verify network connectivity, endpoint latency, and timeout settings.",
    ],
    [
      /unknown host|name or service not known|dns/i,
      "Unable to resolve target host. Verify the configured hostname or URL.",
    ],
    ...(allowTlsDiagnostic
      ? ([
          [
            /certificate|handshake|ssl|tls/i,
            "TLS verification failed. Check certificates and transport security settings.",
          ],
        ] as Array<[RegExp, string]>)
      : []),
    [
      /unauthori[sz]ed|authentication|invalid credential|password authentication failed|\b401\b/i,
      "Authentication failed. Verify credential alias, actor identity, and auth configuration.",
    ],
    [
      /forbidden|access denied|permission denied|role required|privileges|not a member|cannot (?:review|approve|reject|decide|delete|edit|update)|\b403\b/i,
      "Permission denied: the current actor does not hold the required role for this operation.",
    ],
    [
      /base revision conflict|revision conflict|optimistic lock|\b409\b/i,
      "The resource was updated by another operation. Refresh to the latest revision and retry.",
    ],
    [
      /not found|does not exist|\b404\b/i,
      "Target resource was not found or is not visible to the current actor.",
    ],
    [
      /missing required|must not be (?:blank|null)|cannot be blank|\bis required\b/i,
      "Required fields are missing. Complete the required inputs and try again.",
    ],
    [
      /unsupported|not supported/i,
      "The selected configuration or operation is not supported.",
    ],
    [
      /unable to read api source|cannot read api source/i,
      "Unable to read API data source. Check endpoint URL, network reachability, and credentials.",
    ],
    [
      /mock payload validated|mock validation passed/i,
      "Mock payload validation succeeded.",
    ],
    [
      /connection (?:test )?(?:passed|validated|successful)|connected successfully/i,
      "Connection test succeeded.",
    ],
    [
      /metadata (?:probe|discovery) (?:passed|succeeded)|metadata available/i,
      "Metadata discovery succeeded.",
    ],
  ];
  const summary = rules.find(([pattern]) => pattern.test(technical))?.[1];
  return summary ? `${summary} (${technical})` : technical;
}

export function projectIdFromLocation(): string {
  return typeof window === "undefined"
    ? ""
    : new URLSearchParams(window.location.search).get("project") || "";
}

export function withProjectContext(href: string, projectId: string): string {
  if (!projectId || !href.startsWith("/")) return href;
  const url = new URL(href, "http://ontology-studio.local");
  url.searchParams.set("project", projectId);
  return `${url.pathname}${url.search}${url.hash}`;
}

export function localIdentity(): Identity {
  if (typeof window === "undefined") return DEFAULT_LOCAL_IDENTITY;
  try {
    return JSON.parse(localStorage.getItem(LOCAL_IDENTITY_KEY) || "null") || DEFAULT_LOCAL_IDENTITY;
  } catch {
    return DEFAULT_LOCAL_IDENTITY;
  }
}

export function setLocalIdentity(identity: Identity) {
  if (typeof window === "undefined") return;
  responseCache.clear();
  inFlightGets.clear();
  localStorage.setItem(LOCAL_IDENTITY_KEY, JSON.stringify(identity));
  window.dispatchEvent(new CustomEvent("ontology-studio:identity-change", { detail: identity }));
}

function actorHeaders(): Record<string, string> {
  if (typeof window === "undefined" || !["localhost", "127.0.0.1"].includes(window.location.hostname)) return {};
  const actor = localIdentity();
  return {
    "x-studio-actor-id": actor.actorId,
    "x-studio-actor-name": encodeURIComponent(actor.displayName),
    "x-studio-organization-id": actor.organizationId || "urn:organization:local",
    "x-studio-tenant-id": actor.tenantId || "urn:tenant:local",
  };
}

export async function platformFetch(path: string, init?: RequestInit): Promise<Response> {
  const isBrowser = typeof window !== "undefined";
  const method = (init?.method || "GET").toUpperCase();
  if (isBrowser && method !== "GET") {
    responseCache.clear();
  }
  const isFormData =
    typeof FormData !== "undefined" && init?.body instanceof FormData;
  try {
    return await fetch(`${API}${path}`, {
      ...init,
      headers: {
        ...actorHeaders(),
        ...(init?.body && !isFormData ? { "content-type": "application/json" } : {}),
        ...init?.headers,
      },
    });
  } finally {
    if (isBrowser && method !== "GET") {
      responseCache.clear();
    }
  }
}

export async function parsePlatformErrorResponse(
  response: Response,
  fallbackPrefix = "Request failed",
): Promise<string> {
  const contentType = response.headers.get("content-type") || "";
  const rawText = await response.text().catch(() => "");
  if (rawText && (contentType.includes("json") || rawText.trim().startsWith("{"))) {
    try {
      const problem = JSON.parse(rawText) as {
        detail?: string;
        title?: string;
        message?: string;
        error?: string;
      };
      const detail = problem.detail || problem.title || problem.message || problem.error;
      if (detail) {
        return localizedDiagnostic(detail, `${fallbackPrefix} (${response.status})`, response.status);
      }
    } catch {
      // Fall through to plain-text diagnostic
    }
  }
  const detail = rawText.trim() || `${fallbackPrefix} (${response.status})`;
  return localizedDiagnostic(detail, `${fallbackPrefix} (${response.status})`, response.status);
}

export async function downloadPlatformBlob(path: string, fallbackFilename: string): Promise<void> {
  const response = await platformFetch(path);
  if (!response.ok) {
    const problem = (await response.json().catch(() => ({}))) as { detail?: string; title?: string; code?: string };
    const detail = problem.detail || problem.title || `Download failed (${response.status})`;
    throw new PlatformApiError(response.status, localizedDiagnostic(detail, detail, response.status), problem.code);
  }
  const disposition = response.headers.get("content-disposition") || "";
  const matched = disposition.match(/filename\*?=(?:UTF-8''|")?([^";]+)/i);
  const fileName = matched?.[1] ? decodeURIComponent(matched[1].trim()) : fallbackFilename;
  const blob = await response.blob();
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  URL.revokeObjectURL(url);
}

export async function platformApi<T>(path: string, init?: RequestInit): Promise<T> {
  const isBrowser = typeof window !== "undefined";
  const method = (init?.method || "GET").toUpperCase();
  const cacheable = isBrowser && method === "GET" && !init?.signal && init?.cache !== "no-store";
  const identity = localIdentity();
  const cacheKey = cacheable
    ? `${identity.tenantId || ""}:${identity.organizationId || ""}:${identity.actorId}:${path}`
    : "";
  if (cacheable) {
    const cached = responseCache.get(cacheKey);
    if (cached && cached.expiresAt > Date.now()) return cached.value as T;
    const pending = inFlightGets.get(cacheKey);
    if (pending) return pending as Promise<T>;
  } else if (isBrowser && method !== "GET") {
    responseCache.clear();
  }
  const request = requestJson<T>(path, init);
  if (!cacheable) {
    try {
      return await request;
    } finally {
      if (isBrowser && method !== "GET") {
        responseCache.clear();
      }
    }
  }
  inFlightGets.set(cacheKey, request);
  try {
    const value = await request;
    if (isBrowser) {
      responseCache.set(cacheKey, { expiresAt: Date.now() + GET_CACHE_TTL_MS, value });
    }
    return value;
  } finally {
    inFlightGets.delete(cacheKey);
  }
}

export const AUTH_REQUIRED_EVENT = "ontogate:auth-required";

async function requestJson<T>(path: string, init?: RequestInit, onHeaders?: (headers: Headers) => void): Promise<T> {
  const response = await platformFetch(path, init);
  if (!response.ok) {
    const problem = (await response.json().catch(() => ({}))) as {
      detail?: string;
      title?: string;
      code?: string;
      issues?: Array<{ focusNode?: string; resultPath?: string; message?: string }>;
      violations?: string[];
    };
    let detail =
      problem.detail || problem.title || `Request failed (${response.status})`;
    if (Array.isArray(problem.issues) && problem.issues.length > 0) {
      const extra = problem.issues
        .slice(0, 3)
        .map((it) => `${compactIri(it.focusNode)}${it.resultPath ? ` (${compactIri(it.resultPath)})` : ""}: ${it.message || "violation"}`)
        .join("; ");
      if (!detail.includes(extra)) detail = `${detail} — ${extra}`;
    } else if (Array.isArray(problem.violations) && problem.violations.length > 0) {
      const extra = problem.violations.slice(0, 3).join("; ");
      if (!detail.includes(extra)) detail = `${detail} — ${extra}`;
    }
    const message = response.status === 401
      ? `Authentication required (HTTP 401). Check your Local Actor selection or server gateway authentication settings. (${detail})`
      : localizedDiagnostic(detail, `Request failed (${response.status}). Please retry.`, response.status);
    if (response.status === 401 && typeof window !== "undefined") {
      window.dispatchEvent(new CustomEvent(AUTH_REQUIRED_EVENT, { detail: { message, path } }));
    }
    throw new PlatformApiError(response.status, message, problem.code);
  }
  onHeaders?.(response.headers);
  if (response.status === 204) return undefined as T;
  return response.json() as Promise<T>;
}
