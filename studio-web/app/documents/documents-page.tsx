// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { ChangeEvent, FormEvent, useCallback, useEffect, useRef, useState } from "react";
import {
  compactIri,
  downloadPlatformBlob,
  humanizeEnum,
  parsePlatformErrorResponse,
  platformApi,
  platformFetch,
  projectCapabilities,
  withProjectContext,
} from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import {
  loadActiveWorkspaceContext,
  notifyWorkspaceContextChanged,
  ProjectRecord,
} from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";
import { FilePicker } from "../components/file-picker";

type DocumentAsset = {
  id: string;
  title: string;
  fileName: string;
  mediaType: string;
  byteSize: number;
  status: string;
  language: string;
  blockCount?: number;
};

type DocumentBlock = {
  id: string;
  ordinal: number;
  pageNumber?: number | null;
  text: string;
  textSha256?: string;
};

type DocumentDetail = {
  asset: DocumentAsset;
  blocks: DocumentBlock[];
};

type Candidate = {
  id: string;
  candidateType?: string;
  kind?: string;
  entityType?: string;
  label: string;
  proposedIri?: string;
  decision?: string;
  status?: string;
  confidence?: number;
  rationale?: string;
  sourceQuote?: string;
};

type ExtractionBatchSummary = {
  id: string;
  status: string;
  engine?: string;
  candidateCount?: number;
  createdAt?: string;
};

type ExtractionBatchResponse = {
  id?: string;
  status?: string;
  engine?: string;
  candidateCount?: number;
  createdAt?: string;
  batch?: ExtractionBatchSummary;
  candidates?: Candidate[];
};

type ExtractionBatch = {
  id: string;
  status: string;
  engine?: string;
  candidateCount?: number;
  createdAt?: string;
  candidates: Candidate[];
};

type ModelConnectionSummary = {
  id: string;
  name: string;
  providerKind: string;
  modelName: string;
  status: string;
};

type BatchPreflight = {
  applicable?: boolean;
  valid?: boolean;
  blockers?: string[];
  detail?: string;
  error?: string;
};

function normalizeBatch(raw: ExtractionBatchResponse): ExtractionBatch {
  return {
    id: raw.batch?.id || raw.id || "",
    status: raw.batch?.status || raw.status || "PENDING",
    engine: raw.batch?.engine || raw.engine,
    candidateCount: raw.batch?.candidateCount ?? raw.candidateCount ?? raw.candidates?.length ?? 0,
    createdAt: raw.batch?.createdAt || raw.createdAt,
    candidates: raw.candidates ?? [],
  };
}

function shortBatchCode(batchId: string): string {
  return batchId.replace(/^urn:document-extraction(?:-batch)?:/i, "").slice(0, 8);
}

function formatBatchLabel(batch: ExtractionBatch, index: number, total: number): string {
  const num = total - index;
  const eng = batch.engine || "DETERMINISTIC";
  const ts = batch.createdAt ? `${batch.createdAt.slice(0, 16).replace("T", " ")} UTC` : shortBatchCode(batch.id);
  return `Batch #${num} · ${eng} · ${batch.status} (${ts})`;
}

function candidateDisplayRank(cand: Candidate): number {
  const kind = (cand.candidateType || cand.kind || cand.entityType || "").toUpperCase();
  if (
    kind === "CLASS" ||
    kind === "OBJECT_PROPERTY" ||
    kind === "DATATYPE_PROPERTY" ||
    kind === "ANNOTATION_PROPERTY" ||
    kind === "PROPERTY" ||
    kind === "INDIVIDUAL" ||
    kind === "NAMED_INDIVIDUAL"
  ) {
    return 0;
  }
  if (kind === "LABEL" || kind === "DEFINITION") return 1;
  if (kind === "SUBCLASS_OF" || kind === "SUBCLASS" || kind === "DOMAIN_RANGE" || kind === "RELATION") return 2;
  if (kind === "SHACL" || kind === "SHACL_SHAPE" || kind === "CONSTRAINT") return 3;
  return 4;
}

export function DocumentsPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [documents, setDocuments] = useState<DocumentAsset[]>([]);
  const [connections, setConnections] = useState<ModelConnectionSummary[]>([]);
  const [selectedConnectionId, setSelectedConnectionId] = useState("");
  const [expandedBlockIds, setExpandedBlockIds] = useState<Record<string, boolean>>({});
  const [selectedId, setSelectedId] = useState("");
  const [detail, setDetail] = useState<DocumentDetail | null>(null);
  const [batches, setBatches] = useState<ExtractionBatch[]>([]);
  const [activeBatch, setActiveBatch] = useState<ExtractionBatch | null>(null);
  const [provenanceTtl, setProvenanceTtl] = useState("");
  const [copiedProv, setCopiedProv] = useState(false);

  const [uploadFile, setUploadFile] = useState<File | null>(null);
  const [uploadTitle, setUploadTitle] = useState("");
  const [uploadLang, setUploadLang] = useState("en");
  const [filePickerKey, setFilePickerKey] = useState(0);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const contextVersion = useWorkspaceContextVersion();

  const selectedIdRef = useRef("");
  const prevProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  useEffect(() => {
    selectedIdRef.current = selectedId;
  }, [selectedId]);
  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

  const loadBatchDetail = useCallback(async (batchId: string, fallback?: ExtractionBatch) => {
    const fullRaw = await platformApi<ExtractionBatchResponse>(
      `/document-extraction-batches/${encodeURIComponent(batchId)}`,
    ).catch(() => fallback ?? { id: batchId });
    setActiveBatch(normalizeBatch(fullRaw));
  }, []);

  const loadDocumentDetail = useCallback(async (docId: string, preferredBatchId?: string) => {
    if (!docId) {
      setDetail(null);
      setBatches([]);
      setActiveBatch(null);
      return;
    }
    try {
      const [d, rawList] = await Promise.all([
        platformApi<DocumentDetail>(`/documents/${encodeURIComponent(docId)}`),
        platformApi<ExtractionBatchResponse[]>(`/documents/${encodeURIComponent(docId)}/extraction-batches`).catch(() => []),
      ]);
      const bList = rawList.map(normalizeBatch).filter((b) => Boolean(b.id));
      setDetail(d);
      setBatches(bList);
      if (bList.length > 0) {
        const chosen = (preferredBatchId && bList.find((b) => b.id === preferredBatchId)) || bList[0];
        await loadBatchDetail(chosen.id, chosen);
      } else {
        setActiveBatch(null);
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load document details.");
    }
  }, [loadBatchDetail]);

  const loadAll = useCallback(async (preferredId?: string, options?: { preserveError?: boolean }) => {
    setLoading(true);
    if (!options?.preserveError) {
      setError("");
    }
    try {
      const ctx = await loadActiveWorkspaceContext();
      const nextProjectId = ctx.project?.id ?? null;
      const projectChanged = nextProjectId !== prevProjectIdRef.current;
      if (projectChanged) {
        const hadPriorProject = prevProjectIdRef.current !== null;
        prevProjectIdRef.current = nextProjectId;
        selectedIdRef.current = "";
        setSelectedConnectionId("");
        setSelectedId("");
        setDetail(null);
        setBatches([]);
        setActiveBatch(null);
        setProvenanceTtl("");
        setExpandedBlockIds({});
        setUploadLang(
          ctx.project?.defaultLanguage?.toLowerCase().startsWith("zh") ? "zh-CN" : "en",
        );
        if (hadPriorProject) {
          setUploadFile(null);
          setUploadTitle("");
          setNotice("");
          setError("");
          setFilePickerKey((k) => k + 1);
        }
      }
      setProject(ctx.project);
      if (!ctx.project) {
        setDocuments([]);
        setConnections([]);
        setDetail(null);
        setBatches([]);
        setActiveBatch(null);
        return;
      }
      const pid = encodeURIComponent(ctx.project.id);
      const [list, conns] = await Promise.all([
        platformApi<DocumentAsset[]>(`/projects/${pid}/documents`),
        platformApi<ModelConnectionSummary[]>(`/projects/${pid}/model-connections`).catch(() => []),
      ]);
      setDocuments(list);
      const activeConns = conns.filter((c) => c.status !== "ARCHIVED");
      setConnections(activeConns);
      const preferredRemote = activeConns.find((c) => c.providerKind !== "LOCAL_DETERMINISTIC");
      setSelectedConnectionId((prev) => {
        if (!projectChanged && prev && activeConns.some((c) => c.id === prev)) return prev;
        return preferredRemote?.id || "";
      });
      const currentSelected = projectChanged ? preferredId || "" : preferredId ?? selectedIdRef.current;
      const nextId = currentSelected && list.some((d) => d.id === currentSelected) ? currentSelected : list[0]?.id || "";
      setSelectedId(nextId);
      if (nextId) await loadDocumentDetail(nextId);
      else {
        setDetail(null);
        setBatches([]);
        setActiveBatch(null);
      }
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load documents.");
    } finally {
      setLoading(false);
    }
  }, [loadDocumentDetail]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setProvenanceTtl("");
      void loadAll("");
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  function onFileChange(event: ChangeEvent<HTMLInputElement>) {
    const f = event.target.files?.[0] || null;
    setUploadFile(f);
    setError("");
    if (f) {
      setUploadTitle((prev) => prev || f.name.replace(/\.[^.]+$/, ""));
    }
  }

  async function handleUpload(event: FormEvent) {
    event.preventDefault();
    if (!project || !uploadFile) {
      setError("Choose a PDF, DOCX, HTML, Markdown, or text document first.");
      return;
    }
    setBusy("upload");
    setError("");
    setNotice("");
    try {
      const form = new FormData();
      form.append("file", uploadFile);
      form.append("title", uploadTitle.trim() || uploadFile.name);
      form.append("language", uploadLang);
      const res = await platformFetch(`/projects/${encodeURIComponent(project.id)}/documents`, {
        method: "POST",
        body: form,
      });
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "Document upload failed"));
      const created = (await res.json()) as DocumentDetail;
      setNotice(`Uploaded "${created.asset.title}" (${created.asset.byteSize} bytes). Click "Parse Blocks" on the right to segment evidence chunks.`);
      setUploadFile(null);
      setUploadTitle("");
      setFilePickerKey((k) => k + 1);
      setProvenanceTtl("");
      setSelectedId(created.asset.id);
      await loadAll(created.asset.id);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Upload failed.");
    } finally {
      setBusy("");
    }
  }

  async function runParse() {
    if (!detail) return;
    setBusy("parse");
    setError("");
    setNotice("");
    try {
      const updated = await platformApi<DocumentDetail>(
        `/documents/${encodeURIComponent(detail.asset.id)}/parse-runs`,
        { method: "POST" },
      );
      setDetail(updated);
      const parsedCount = updated.blocks?.length ?? 0;
      if (parsedCount === 0) {
        setNotice("");
        setError(
          "Parsed 0 extractable text blocks from this document. Upload a document containing non-empty text before extracting candidates.",
        );
      } else {
        setNotice(
          `Parsed ${parsedCount} traceable evidence block(s). Click "Extract Candidates" to generate non-writing ontology candidates.`,
        );
      }
      await loadAll(detail.asset.id, { preserveError: parsedCount === 0 });
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Document parsing failed.");
    } finally {
      setBusy("");
    }
  }

  async function runExtraction() {
    if (!detail) return;
    setBusy("extract");
    setError("");
    setNotice("");
    try {
      const activeConn = connections.find((c) => c.id === selectedConnectionId) ?? null;
      const rawBatch = await platformApi<ExtractionBatchResponse>(
        `/documents/${encodeURIComponent(detail.asset.id)}/extraction-batches`,
        {
          method: "POST",
          body: JSON.stringify({
            configuration: {
              model: activeConn?.modelName || "local-deterministic",
              ...(activeConn ? { connectionId: activeConn.id } : {}),
            },
          }),
        },
      );
      const batch = normalizeBatch(rawBatch);
      setProvenanceTtl("");
      setNotice(`Extracted candidate batch #${batches.length + 1} (${shortBatchCode(batch.id)}). Review and accept candidates below before applying.`);
      await loadDocumentDetail(detail.asset.id, batch.id);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Candidate extraction failed.");
    } finally {
      setBusy("");
    }
  }

  async function decideCandidate(candidateId: string, decision: "ACCEPTED" | "REJECTED") {
    if (!activeBatch || !detail) return;
    setBusy(candidateId);
    setError("");
    try {
      await platformApi(`/document-candidates/${encodeURIComponent(candidateId)}/decision`, {
        method: "PATCH",
        body: JSON.stringify({ decision, reason: decision === "ACCEPTED" ? "Verified against source block" : "Excluded in review" }),
      });
      await loadDocumentDetail(detail.asset.id, activeBatch.id);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Decision failed.");
    } finally {
      setBusy("");
    }
  }

  async function applyBatch() {
    if (!activeBatch || !detail || !project) return;
    setBusy("apply");
    setError("");
    setNotice("");
    try {
      const preflight = await platformApi<BatchPreflight>(
        `/document-extraction-batches/${encodeURIComponent(activeBatch.id)}/preflight`,
        { method: "POST" },
      );
      if (preflight?.applicable === false || preflight?.valid === false) {
        const blockerText =
          Array.isArray(preflight.blockers) && preflight.blockers.length > 0
            ? preflight.blockers.join("; ")
            : "";
        setError(
          blockerText ||
            preflight.detail ||
            preflight.error ||
            "Extraction batch preflight blocked application. Review accepted candidates and conflicts.",
        );
        return;
      }
      await platformApi(`/document-extraction-batches/${encodeURIComponent(activeBatch.id)}/apply`, { method: "POST" });
      setNotice("Applied accepted document candidates atomically into the active ontology revision with PROV-O provenance.");
      notifyWorkspaceContextChanged({ projectId: project.id });
      await loadDocumentDetail(detail.asset.id, activeBatch.id);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to apply extraction batch.");
    } finally {
      setBusy("");
    }
  }

  async function loadProvenance() {
    if (!activeBatch) return;
    setBusy("prov");
    setError("");
    try {
      const res = await platformFetch(`/document-extraction-batches/${encodeURIComponent(activeBatch.id)}/provenance`);
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "Failed to load PROV-O provenance"));
      setProvenanceTtl(await res.text());
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load PROV-O provenance.");
    } finally {
      setBusy("");
    }
  }

  function copyProvenance() {
    if (!provenanceTtl || typeof navigator === "undefined" || !navigator.clipboard) return;
    void navigator.clipboard.writeText(provenanceTtl).then(() => {
      setCopiedProv(true);
      setTimeout(() => setCopiedProv(false), 1800);
    });
  }

  async function downloadProvenance() {
    if (!activeBatch) return;
    setBusy("dl-prov");
    setError("");
    try {
      await downloadPlatformBlob(
        `/document-extraction-batches/${encodeURIComponent(activeBatch.id)}/provenance`,
        `provenance-${shortBatchCode(activeBatch.id)}.ttl`,
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to download PROV-O provenance.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(project?.roles);
  const acceptedCount = (activeBatch?.candidates ?? []).filter(
    (c) => (c.decision || c.status || "PENDING").toUpperCase() === "ACCEPTED",
  ).length;
  const isBatchApplied = (activeBatch?.status || "").toUpperCase() === "APPLIED";

  return (
    <ProductShell active="documents" title="Document Evidence & PROV-O Extraction">
      <div className="og-page">
        {loading && !project ? (
          <ProductPageState kind="loading" title="Loading Document Evidence" detail="Fetching source documents and extraction batches." compact />
        ) : !project ? (
          <ProductPageState kind="empty" title="No Workspace Selected" detail="Create a governed workspace from Workspace first." actionLabel="Open Workspace" actionHref="/" compact />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">01</span><h2>Upload Evidence Document</h2></div>
                  <small>Supports PDF, DOCX, HTML, Markdown, and plain text</small>
                </header>
                <form onSubmit={(e) => void handleUpload(e)} className="og-stack-md">
                  <fieldset className="og-fieldset-clean" disabled={!caps.canModel}>
                    <legend className="og-sr-only">Document upload controls</legend>
                    <FilePicker
                      key={filePickerKey}
                      accept=".pdf,.docx,.html,.htm,.md,.txt"
                      buttonLabel="Choose Document"
                      emptyHint="PDF, DOCX, HTML, Markdown, or plain text"
                      fileName={uploadFile?.name}
                      fileSize={uploadFile?.size}
                      disabled={!caps.canModel}
                      onChange={onFileChange}
                    />
                    <div className="og-grid-2">
                      <div className="og-field">
                        <label htmlFor="doc-upload-title">Document Title</label>
                        <input
                          id="doc-upload-title"
                          value={uploadTitle}
                          onChange={(e) => setUploadTitle(e.target.value)}
                          placeholder="e.g. IEC Battery Specification"
                          dir="auto"
                        />
                      </div>
                      <div className="og-field">
                        <label htmlFor="doc-upload-lang">Language</label>
                        <select id="doc-upload-lang" value={uploadLang} onChange={(e) => setUploadLang(e.target.value)}>
                          <option value="en">English (en)</option>
                          <option value="zh-CN">Chinese (zh-CN)</option>
                        </select>
                      </div>
                    </div>
                    <button type="submit" className={uploadFile ? "btn primary" : "btn secondary"} disabled={!uploadFile || Boolean(busy) || !caps.canModel}>
                      {busy === "upload" ? "Uploading..." : uploadFile ? `Upload "${uploadFile.name}"` : "Choose a File Above to Upload"}
                    </button>
                  </fieldset>
                </form>

                <div className="collab-list">
                  {documents.length === 0 ? (
                    <p className="empty">No documents uploaded yet. Upload a specification or text document above.</p>
                  ) : (
                    documents.map((doc) => {
                      const selectDocument = () => {
                        setSelectedId(doc.id);
                        setProvenanceTtl("");
                        void loadDocumentDetail(doc.id).catch((reason) => {
                          setError(reason instanceof Error ? reason.message : "Failed to load document details.");
                        });
                      };
                      const isSelected = doc.id === selectedId;
                      return (
                        <div
                          key={doc.id}
                          role="button"
                          tabIndex={0}
                          aria-pressed={isSelected}
                          className={isSelected ? "selected" : ""}
                          onClick={selectDocument}
                          onKeyDown={(event) => {
                            if (event.key === "Enter" || event.key === " ") {
                              event.preventDefault();
                              selectDocument();
                            }
                          }}
                        >
                          <div><b>{doc.title}</b><code>{doc.status}</code></div>
                          <footer><span>{doc.fileName}</span><span>{doc.byteSize} bytes</span></footer>
                        </div>
                      );
                    })
                  )}
                </div>
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Evidence Blocks &amp; Extraction</h2></div>
                  <div className="og-row-wrap">
                    <button type="button" className="btn secondary sm" disabled={!detail || Boolean(busy) || !caps.canModel} onClick={() => void runParse()}>
                      {busy === "parse" ? "Parsing..." : "Parse Blocks"}
                    </button>
                    <button type="button" className="btn primary sm" disabled={!detail || (detail.blocks?.length ?? 0) === 0 || Boolean(busy) || !caps.canModel} onClick={() => void runExtraction()}>
                      {busy === "extract" ? "Extracting..." : "Extract Candidates"}
                    </button>
                  </div>
                </header>
                {!detail ? (
                  <p className="empty">Select a document on the left to inspect parsed text chunks and run candidate extraction.</p>
                ) : (
                  <div className="og-stack-md">
                    <div className="og-text-sm og-secondary-ink">
                      Document: <strong>{detail.asset.title}</strong> · Status: <code>{detail.asset.status}</code> · Blocks: <strong>{detail.blocks.length}</strong>
                    </div>

                    <div className="og-field">
                      <div className="og-row-between">
                        <label htmlFor="doc-extraction-engine">Extraction Engine</label>
                        <Link prefetch={false} href={withProjectContext("/model-connections", project.id)} className="og-inline-link">
                          Manage Model Connections →
                        </Link>
                      </div>
                      <select
                        id="doc-extraction-engine"
                        value={selectedConnectionId}
                        disabled={!caps.canModel}
                        onChange={(e) => setSelectedConnectionId(e.target.value)}
                      >
                        <option value="">Local Deterministic Rule Engine (Zero API Key)</option>
                        {connections.map((c) => (
                          <option key={c.id} value={c.id}>
                            {c.name} ({humanizeEnum(c.providerKind)} · {c.modelName})
                          </option>
                        ))}
                      </select>
                    </div>

                    {batches.length > 1 && activeBatch ? (
                      <div className="og-field">
                        <label htmlFor="doc-active-batch">Active Extraction Batch ({batches.length})</label>
                        <select
                          id="doc-active-batch"
                          value={activeBatch.id}
                          onChange={(e) => {
                            setProvenanceTtl("");
                            void loadBatchDetail(e.target.value);
                          }}
                        >
                          {batches.map((b, idx) => (
                            <option key={b.id} value={b.id}>
                              {formatBatchLabel(b, idx, batches.length)}
                            </option>
                          ))}
                        </select>
                      </div>
                    ) : null}

                    <div
                      className="collab-list og-scroll-box-sm"
                      tabIndex={0}
                      role="region"
                      aria-label="Parsed document evidence blocks"
                    >
                      {detail.blocks.length === 0 ? (
                        <p className="empty">
                          {detail.asset.status === "PARSED"
                            ? "Document was parsed with 0 extractable text blocks."
                            : 'Click "Parse Blocks" to segment this document into hash-verified evidence chunks.'}
                        </p>
                      ) : (
                        detail.blocks.slice(0, 20).map((b) => {
                          const isLong = b.text.length > 220;
                          const isExpanded = Boolean(expandedBlockIds[b.id]);
                          return (
                            <article key={b.id}>
                              <div>
                                <b>Block #{b.ordinal}</b>
                                <code>{b.textSha256?.slice(0, 14) || "chunk"}</code>
                              </div>
                              <p className="og-text-sm">
                                {!isLong || isExpanded ? b.text : `${b.text.slice(0, 220)}…`}{" "}
                                {isLong ? (
                                  <button
                                    type="button"
                                    className="og-rev-copy"
                                    aria-expanded={isExpanded}
                                    aria-label={isExpanded ? `Collapse Block #${b.ordinal}` : `Show full block #${b.ordinal}`}
                                    onClick={() => setExpandedBlockIds((prev) => ({ ...prev, [b.id]: !isExpanded }))}
                                  >
                                    {isExpanded ? "Collapse" : "Show full block"}
                                  </button>
                                ) : null}
                              </p>
                            </article>
                          );
                        })
                      )}
                    </div>
                  </div>
                )}
              </section>
            </div>

            {activeBatch ? (
              <section className="collab-card full">
                <header>
                  <div>
                    <span className="step">03</span>
                    <h2>
                      Candidate Review &amp; PROV-O Promotion ({activeBatch.candidates?.length ?? 0} candidates ·{" "}
                      <span title={activeBatch.id}>Batch {shortBatchCode(activeBatch.id)}</span> · <code>{activeBatch.status}</code>)
                    </h2>
                  </div>
                  <div className="og-row-wrap">
                    <button type="button" className="btn secondary sm" disabled={Boolean(busy)} onClick={() => void loadProvenance()}>
                      {busy === "prov" ? "Loading..." : "Inspect PROV-O"}
                    </button>
                    <button type="button" className="btn secondary sm" disabled={Boolean(busy)} onClick={() => void downloadProvenance()}>
                      {busy === "dl-prov" ? "Downloading..." : "Download .ttl"}
                    </button>
                    <button
                      type="button"
                      className="btn primary sm"
                      disabled={Boolean(busy) || isBatchApplied || acceptedCount === 0 || !caps.canModel}
                      onClick={() => void applyBatch()}
                    >
                      {busy === "apply"
                        ? "Applying..."
                        : isBatchApplied
                          ? "Batch Applied ✓"
                          : acceptedCount === 0
                            ? "Accept ≥ 1 Candidate to Apply"
                            : `Preflight & Apply (${acceptedCount} Accepted)`}
                    </button>
                  </div>
                </header>
                <div className="collab-list">
                  {(activeBatch.candidates ?? []).length === 0 ? (
                    <p className="empty">No candidates extracted in this batch.</p>
                  ) : (
                    [...(activeBatch.candidates ?? [])]
                      .sort((a, b) => candidateDisplayRank(a) - candidateDisplayRank(b))
                      .map((cand) => {
                      const candType = cand.candidateType || cand.kind || cand.entityType || "TERM";
                      const candStatus = (cand.decision || cand.status || "PENDING").toUpperCase();
                      const candQuote = cand.rationale || cand.sourceQuote || "";
                      return (
                        <article key={cand.id}>
                          <div className="og-row-between">
                            <span className="og-row-wrap">
                              <b>{cand.label}</b>
                              {cand.proposedIri ? (
                                <code title={cand.proposedIri}>{compactIri(cand.proposedIri, project.baseIri)}</code>
                              ) : null}
                              <code>{candType}</code>
                              <code>{candStatus}</code>
                            </span>
                            {!isBatchApplied ? (
                              <div className="og-row-xs">
                                <button
                                  type="button"
                                  className={candStatus === "ACCEPTED" ? "btn primary sm" : "btn secondary sm"}
                                  aria-pressed={candStatus === "ACCEPTED"}
                                  aria-label={`Accept candidate ${cand.label}`}
                                  disabled={Boolean(busy) || !caps.canModel}
                                  onClick={() => void decideCandidate(cand.id, "ACCEPTED")}
                                >
                                  Accept
                                </button>
                                <button
                                  type="button"
                                  className={candStatus === "REJECTED" ? "btn primary sm" : "btn secondary sm"}
                                  aria-pressed={candStatus === "REJECTED"}
                                  aria-label={`Reject candidate ${cand.label}`}
                                  disabled={Boolean(busy) || !caps.canModel}
                                  onClick={() => void decideCandidate(cand.id, "REJECTED")}
                                >
                                  Reject
                                </button>
                              </div>
                            ) : null}
                          </div>
                          {candQuote ? <p className="og-text-sm og-secondary-ink">&ldquo;{candQuote}&rdquo;</p> : null}
                        </article>
                      );
                    })
                  )}
                </div>
                {provenanceTtl ? (
                  <div className="og-stack-sm">
                    <div className="og-row-between">
                      <label htmlFor="doc-provo-textarea" className="og-strong-label">
                        W3C PROV-O Turtle Serialization
                      </label>
                      <button type="button" className="btn secondary sm" onClick={copyProvenance}>
                        {copiedProv ? "Copied ✓" : "Copy PROV-O"}
                      </button>
                    </div>
                    <textarea
                      id="doc-provo-textarea"
                      className="og-mono-editor"
                      readOnly
                      rows={8}
                      value={provenanceTtl}
                    />
                  </div>
                ) : null}
              </section>
            ) : null}
          </>
        )}
      </div>
    </ProductShell>
  );
}
