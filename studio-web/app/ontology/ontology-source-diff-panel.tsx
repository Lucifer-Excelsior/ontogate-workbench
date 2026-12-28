// SPDX-License-Identifier: Apache-2.0
"use client";

import { ChangeEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { compactIri, humanizeEnum, parsePlatformErrorResponse, platformApi, PlatformApiError, platformFetch } from "../lib/platform-api";
import { FilePicker } from "../components/file-picker";

type ImportConflictItem = {
  subject: string;
  predicate: string;
  severity?: string;
  currentValues?: string[];
  incomingValues?: string[];
};

type ImportPreflight = {
  valid: boolean;
  parsedStatementCount: number;
  ontologyStatementCount: number;
  shapeStatementCount: number;
  newStatementCount: number;
  duplicateStatementCount: number;
  conflictCount: number;
  conflicts?: ImportConflictItem[];
  owlConsistent?: boolean;
  owlCoherent?: boolean;
  shaclConforms?: boolean;
  shaclViolationCount?: number;
  owlDiagnostics?: string[];
  shaclIssues?: Array<{ focusNode?: string; resultPath?: string; message?: string }>;
  warnings?: string[];
  error?: string | null;
  line?: number | null;
  column?: number | null;
};

type SemanticDiffEntry = {
  change: string;
  category: string;
  subject: string;
  predicate: string;
  object: string;
  objectType?: string;
};

type SemanticDiff = {
  projectId?: string;
  fromRevision?: string;
  toRevision?: string;
  added?: SemanticDiffEntry[];
  removed?: SemanticDiffEntry[];
  categoryCounts?: Record<string, number>;
  addedCount?: number;
  removedCount?: number;
  changes?: SemanticDiffEntry[];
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

function isBlankNodeTriple(entry: SemanticDiffEntry): boolean {
  return (
    entry.subject.startsWith("_:") ||
    entry.object.startsWith("_:") ||
    entry.predicate.endsWith("#first") ||
    entry.predicate.endsWith("#rest")
  );
}

export function OntologySourceDiffPanel({
  projectId,
  baseIri,
  currentRevision,
  turtle,
  changeSets,
  canModel = true,
  onImported,
}: {
  projectId: string;
  baseIri?: string;
  currentRevision: string;
  turtle: string;
  changeSets: ChangeSetSummary[];
  canModel?: boolean;
  onImported: () => Promise<void>;
}) {
  const [exportFormat, setExportFormat] = useState("TURTLE");
  const [customExport, setCustomExport] = useState<{ format: string; revision: string; text: string } | null>(null);
  const [copiedSource, setCopiedSource] = useState(false);
  const [importFormat, setImportFormat] = useState("TURTLE");
  const [importText, setImportText] = useState("");
  const [conflictPolicy, setConflictPolicy] = useState("MERGE");
  const [enforceImportGate, setEnforceImportGate] = useState(true);
  const [preflight, setPreflight] = useState<ImportPreflight | null>(null);
  const [diffBase, setDiffBase] = useState("");
  const [diffTarget, setDiffTarget] = useState("");
  const [diff, setDiff] = useState<SemanticDiff | null>(null);
  const [hideBlankNodes, setHideBlankNodes] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [revisionConflict, setRevisionConflict] = useState(false);
  const [notice, setNotice] = useState("");
  const errorBannerRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error, revisionConflict]);

  const exportedText =
    customExport && customExport.format === exportFormat && customExport.revision === currentRevision
      ? customExport.text
      : turtle;
  const effectiveDiffTarget = diffTarget || currentRevision;

  const loadExport = useCallback(async (format: string) => {
    setBusy("export");
    setError("");
    try {
      const res = await platformFetch(
        `/projects/${encodeURIComponent(projectId)}/exports?format=${encodeURIComponent(format)}&revision=${encodeURIComponent(currentRevision)}`,
      );
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "RDF export failed"));
      const text = await res.text();
      setCustomExport({ format, revision: currentRevision, text });
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Export failed.");
    } finally {
      setBusy("");
    }
  }, [projectId, currentRevision]);

  function copyExport() {
    if (typeof navigator === "undefined" || !navigator.clipboard || !exportedText) return;
    void navigator.clipboard.writeText(exportedText).then(() => {
      setCopiedSource(true);
      setTimeout(() => setCopiedSource(false), 1800);
    });
  }

  function handleFile(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    if (!file) return;
    const lower = file.name.toLowerCase();
    if (lower.endsWith(".jsonld") || lower.endsWith(".json")) setImportFormat("JSON_LD");
    else if (lower.endsWith(".rdf") || lower.endsWith(".owl") || lower.endsWith(".xml")) setImportFormat("RDF_XML");
    else if (lower.endsWith(".nt")) setImportFormat("N_TRIPLES");
    else setImportFormat("TURTLE");
    const reader = new FileReader();
    reader.onload = () => {
      setImportText(typeof reader.result === "string" ? reader.result : "");
      setPreflight(null);
    };
    reader.readAsText(file, "utf-8");
  }

  async function runPreflight() {
    if (!importText.trim()) return;
    setBusy("preflight");
    setError("");
    setRevisionConflict(false);
    try {
      const res = await platformApi<ImportPreflight>(
        `/projects/${encodeURIComponent(projectId)}/imports/preflight`,
        {
          method: "POST",
          body: JSON.stringify({
            format: importFormat,
            content: importText,
            baseRevision: currentRevision,
            conflictPolicy,
          }),
        },
      );
      setPreflight(res);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Import preflight failed.");
    } finally {
      setBusy("");
    }
  }

  async function applyImport() {
    if (!importText.trim()) return;
    setBusy("import");
    setError("");
    setRevisionConflict(false);
    setNotice("");
    try {
      const res = await platformApi<{ revision: string; addedStatementCount: number }>(
        `/projects/${encodeURIComponent(projectId)}/imports?enforceGate=${enforceImportGate}`,
        {
          method: "POST",
          body: JSON.stringify({
            format: importFormat,
            content: importText,
            baseRevision: currentRevision,
            conflictPolicy,
          }),
        },
      );
      setNotice(`Imported ${res.addedStatementCount} RDF statements → revision ${res.revision.slice(0, 17)}.`);
      setPreflight(null);
      await onImported();
    } catch (reason) {
      const msg = reason instanceof Error ? reason.message : "Import failed.";
      setError(msg);
      const isConflict =
        (reason instanceof PlatformApiError && reason.status === 409) ||
        /revision conflict|optimistic lock|\b409\b/i.test(msg);
      if (isConflict) {
        setPreflight(null);
        setRevisionConflict(true);
      }
    } finally {
      setBusy("");
    }
  }

  async function runDiff() {
    if (!diffBase || !effectiveDiffTarget) return;
    setBusy("diff");
    setError("");
    try {
      const res = await platformApi<SemanticDiff>(
        `/projects/${encodeURIComponent(projectId)}/semantic-diff?fromRevision=${encodeURIComponent(diffBase)}&toRevision=${encodeURIComponent(effectiveDiffTarget)}`,
      );
      setDiff(res);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Semantic diff failed.");
    } finally {
      setBusy("");
    }
  }

  function downloadExport() {
    const ext =
      exportFormat === "JSON_LD"
        ? "jsonld"
        : exportFormat === "RDF_XML"
          ? "rdf"
          : exportFormat === "N_TRIPLES"
            ? "nt"
            : "ttl";
    const blob = new Blob([exportedText], { type: "text/plain;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `ontology-${currentRevision.slice(7, 15)}.${ext}`;
    a.click();
    URL.revokeObjectURL(url);
  }

  const revisionLabels = useMemo(() => {
    const map = new Map<string, string>();
    for (const cs of changeSets) {
      const rev = cs.resultRevision || cs.resultingRevision || cs.revision || "";
      if (rev && cs.message && !map.has(rev)) {
        map.set(rev, cs.message);
      }
    }
    return map;
  }, [changeSets]);

  const revisions = useMemo(
    () =>
      Array.from(
        new Set(
          [
            currentRevision,
            ...changeSets.flatMap((cs) => [
              cs.resultRevision || cs.resultingRevision || cs.revision || "",
              cs.baseRevision || "",
            ]),
          ].filter(Boolean),
        ),
      ),
    [currentRevision, changeSets],
  );

  function formatRevisionOption(rev: string): string {
    const msg = revisionLabels.get(rev);
    const shortRev = rev.slice(0, 19);
    if (!msg) return rev === currentRevision ? `${shortRev} (HEAD)` : `${shortRev} (Initial / Base)`;
    const clipped = msg.length > 36 ? `${msg.slice(0, 35)}…` : msg;
    return `${shortRev} — ${clipped}`;
  }

  const preflightHasSemanticBlock = Boolean(
    preflight &&
      (preflight.owlConsistent === false ||
        preflight.owlCoherent === false ||
        preflight.shaclConforms === false ||
        (preflight.shaclViolationCount ?? 0) > 0 ||
        (preflight.owlDiagnostics?.length ?? 0) > 0 ||
        (preflight.shaclIssues?.length ?? 0) > 0 ||
        (preflight.conflicts ?? []).some(
          (c) =>
            c.severity?.toUpperCase() === "ERROR" ||
            /^OWL_|^SHACL_/i.test(c.predicate || "") ||
            (c.currentValues ?? []).some(
              (v) => v === "CONSISTENT" || v === "COHERENT" || v === "CONFORMS",
            ),
        )),
  );
  const commitImportBlocked = enforceImportGate && preflightHasSemanticBlock;

  return (
    <section className="ontology-collaboration">
      <header className="collab-hero">
        <div>
          <span className="eyebrow blue">W3C RDF INTEROPERABILITY &amp; DIFF</span>
          <h2>OWL / Turtle Source, Import Preflight &amp; Semantic Diff</h2>
          <p>Export lossless W3C serializations, validate incoming RDF/OWL/SHACL graphs before merging, and inspect statement-level semantic diffs across revisions.</p>
        </div>
      </header>

      {error ? (
        <div ref={errorBannerRef} className="collab-feedback error" role="alert">
          <span>{error}</span>
          <div className="og-row-xs">
            {revisionConflict ? (
              <button
                type="button"
                className="btn secondary sm"
                disabled={Boolean(busy)}
                onClick={() => {
                  setRevisionConflict(false);
                  setError("");
                  setPreflight(null);
                  void onImported();
                }}
              >
                Reload Latest Revision
              </button>
            ) : null}
            <button type="button" aria-label="Dismiss error" onClick={() => { setError(""); setRevisionConflict(false); }}>×</button>
          </div>
        </div>
      ) : null}
      {notice ? (
        <div className="collab-feedback success" role="status">
          <span>{notice}</span>
          <button type="button" aria-label="Dismiss notice" onClick={() => setNotice("")}>×</button>
        </div>
      ) : null}

      <div className="collab-grid">
        <section className="collab-card">
          <header>
            <div><span className="step">01</span><h3>Active RDF Serialization</h3></div>
            <div className="og-row-wrap">
              <label htmlFor="og-export-rdf-format" className="og-sr-only">Export RDF format</label>
              <select
                id="og-export-rdf-format"
                className="og-inline-select"
                value={exportFormat}
                onChange={(e) => {
                  setExportFormat(e.target.value);
                  void loadExport(e.target.value);
                }}
              >
                <option value="TURTLE">Turtle (.ttl)</option>
                <option value="RDF_XML">RDF/XML (.rdf)</option>
                <option value="JSON_LD">JSON-LD (.jsonld)</option>
                <option value="N_TRIPLES">N-Triples (.nt)</option>
              </select>
              <button
                type="button"
                className="btn secondary sm"
                aria-label={copiedSource ? `Copied ${humanizeEnum(exportFormat)} serialization` : `Copy ${humanizeEnum(exportFormat)} serialization`}
                onClick={copyExport}
              >
                {copiedSource ? "Copied ✓" : "Copy"}
              </button>
              <button
                type="button"
                className="btn secondary sm"
                aria-label={`Download ${humanizeEnum(exportFormat)} serialization`}
                onClick={downloadExport}
              >
                Download
              </button>
            </div>
          </header>
          <label htmlFor="og-active-rdf-textarea" className="og-sr-only">Active RDF serialization</label>
          <textarea
            id="og-active-rdf-textarea"
            className="og-mono-editor"
            readOnly
            value={exportedText}
            rows={16}
          />
        </section>

        <section className="collab-card">
          <header>
            <div><span className="step">02</span><h3>Governed RDF / OWL Import</h3></div>
            <small>Preflight validates syntax &amp; detects conflicts before writing</small>
          </header>
          <fieldset className="og-fieldset-clean" disabled={!canModel}>
            <legend className="og-sr-only">RDF import controls</legend>
            <FilePicker
              accept=".ttl,.owl,.rdf,.xml,.jsonld,.nt,.txt"
              buttonLabel="Choose RDF File"
              emptyHint="Load .ttl, .owl, .rdf, .jsonld, or .nt into editor below"
              fileName={importText ? `${humanizeEnum(importFormat)} payload` : undefined}
              fileSize={importText ? importText.length : undefined}
              disabled={!canModel}
              onChange={handleFile}
            />
            <div className="og-grid-2">
              <div className="og-field">
                <label htmlFor="og-import-rdf-format">RDF Format</label>
                <select id="og-import-rdf-format" value={importFormat} onChange={(e) => setImportFormat(e.target.value)}>
                  <option value="TURTLE">Turtle (.ttl)</option>
                  <option value="RDF_XML">RDF/XML (.rdf)</option>
                  <option value="JSON_LD">JSON-LD (.jsonld)</option>
                  <option value="N_TRIPLES">N-Triples (.nt)</option>
                </select>
              </div>
              <div className="og-field">
                <label htmlFor="og-import-conflict-policy">Conflict Policy</label>
                <select id="og-import-conflict-policy" value={conflictPolicy} onChange={(e) => setConflictPolicy(e.target.value)}>
                  <option value="MERGE">Merge Non-Conflicting Triples</option>
                  <option value="KEEP_CURRENT">Keep Current Triples</option>
                  <option value="USE_INCOMING">Overwrite With Incoming</option>
                </select>
              </div>
            </div>
            <div className="og-field">
              <label htmlFor="og-import-rdf-payload">RDF / OWL Import Payload</label>
              <textarea
                id="og-import-rdf-payload"
                className="og-mono-editor"
                value={importText}
                onChange={(e) => {
                  setImportText(e.target.value);
                  setPreflight(null);
                }}
                rows={10}
                placeholder="Paste Turtle / OWL / SHACL / JSON-LD statements or upload a file above..."
              />
            </div>
            <label htmlFor="og-enforce-import-gate" className="og-check-row">
              <input
                id="og-enforce-import-gate"
                type="checkbox"
                checked={enforceImportGate}
                onChange={(e) => setEnforceImportGate(e.target.checked)}
              />
              <span>Enforce OWL 2 EL + SHACL gate on commit</span>
            </label>
            <div className="og-row-wrap">
              <button type="button" className="btn secondary" disabled={Boolean(busy) || !importText.trim() || !canModel} onClick={() => void runPreflight()}>
                {busy === "preflight" ? "Validating..." : "Run Import Preflight"}
              </button>
              <button
                type="button"
                className="btn primary"
                disabled={Boolean(busy) || !preflight?.valid || commitImportBlocked || !canModel}
                onClick={() => void applyImport()}
              >
                {busy === "import" ? "Importing..." : "Commit Import"}
              </button>
            </div>
          </fieldset>
          {preflight ? (
            <div
              className={`og-callout ${!preflight.valid || preflightHasSemanticBlock ? "og-callout-danger" : preflight.conflictCount > 0 || (preflight.warnings?.length ?? 0) > 0 ? "og-callout-warn" : "og-callout-success"}`}
              role={preflight.valid && !preflightHasSemanticBlock ? "status" : "alert"}
            >
              <div>
                {preflight.valid
                  ? `Valid RDF: ${preflight.parsedStatementCount} parsed (${preflight.newStatementCount} new, ${preflight.duplicateStatementCount} duplicate, ${preflight.conflictCount} conflicts).${enforceImportGate ? " OWL 2 EL + SHACL conformance gate will verify merged semantics on commit." : ""}`
                  : `Syntax / validation error${preflight.line ? ` (line ${preflight.line}${preflight.column ? `, col ${preflight.column}` : ""})` : ""}: ${preflight.error || "Invalid RDF payload"}`}
              </div>
              {(preflight.owlDiagnostics?.length ?? 0) > 0 ? (
                <ul className="og-list-compact">
                  {(preflight.owlDiagnostics ?? []).slice(0, 5).map((diag, idx) => (
                    <li key={`owl-${idx}`}><code>[OWL 2 EL]</code> {diag}</li>
                  ))}
                </ul>
              ) : null}
              {(preflight.shaclIssues?.length ?? 0) > 0 ? (
                <ul className="og-list-compact">
                  {(preflight.shaclIssues ?? []).slice(0, 5).map((iss, idx) => (
                    <li key={`shacl-${idx}`}>
                      <code>[SHACL]</code> {compactIri(iss.focusNode, baseIri)}
                      {iss.resultPath ? ` (${compactIri(iss.resultPath, baseIri)})` : ""}: {iss.message || "Constraint violation"}
                    </li>
                  ))}
                </ul>
              ) : null}
              {(preflight.warnings?.length ?? 0) > 0 ? (
                <ul className="og-list-compact">
                  {(preflight.warnings ?? []).slice(0, 5).map((w, idx) => (
                    <li key={`warn-${idx}`}>{w}</li>
                  ))}
                </ul>
              ) : null}
              {(preflight.conflicts?.length ?? 0) > 0 ? (
                <ul className="og-list-compact">
                  {(preflight.conflicts ?? []).slice(0, 6).map((c, idx) => (
                    <li key={`conf-${idx}`}>
                      <b>{compactIri(c.subject, baseIri)}</b> · <code>{compactIri(c.predicate, baseIri)}</code>
                      {c.currentValues?.length ? <> (current: <code>{c.currentValues.slice(0, 2).join(", ")}</code>)</> : null}
                      {c.incomingValues?.length ? <> → incoming: <code>{c.incomingValues.slice(0, 2).join(", ")}</code></> : null}
                    </li>
                  ))}
                </ul>
              ) : null}
            </div>
          ) : null}
        </section>
      </div>

      <section className="collab-card full">
        <header>
          <div><span className="step">03</span><h3>Revision Semantic Diff</h3></div>
          <small>Compare any two immutable ontology revisions</small>
        </header>
        <div className="og-diff-bar">
          <label htmlFor="og-diff-base-rev" className="og-sr-only">Base revision for semantic diff</label>
          <select id="og-diff-base-rev" value={diffBase} onChange={(e) => setDiffBase(e.target.value)}>
            <option value="">Select base revision...</option>
            {revisions.map((r) => (
              <option key={r} value={r}>{formatRevisionOption(r)}</option>
            ))}
          </select>
          <span aria-hidden="true">→</span>
          <label htmlFor="og-diff-target-rev" className="og-sr-only">Target revision for semantic diff</label>
          <select id="og-diff-target-rev" value={effectiveDiffTarget} onChange={(e) => setDiffTarget(e.target.value)}>
            {revisions.map((r) => (
              <option key={r} value={r}>{formatRevisionOption(r)}</option>
            ))}
          </select>
          <button type="button" className="btn secondary" disabled={!diffBase || !effectiveDiffTarget || Boolean(busy)} onClick={() => void runDiff()}>
            {busy === "diff" ? "Comparing..." : "Compute Semantic Diff"}
          </button>
        </div>
        {diff ? (() => {
          const addedList = (diff.added ?? []).map((item) => ({ ...item, change: item.change || "ADDED" }));
          const removedList = (diff.removed ?? []).map((item) => ({ ...item, change: item.change || "REMOVED" }));
          const allChanges = addedList.length > 0 || removedList.length > 0
            ? [...addedList, ...removedList]
            : (diff.changes ?? []);
          const blankCount = allChanges.filter(isBlankNodeTriple).length;
          const visibleChanges = hideBlankNodes && blankCount < allChanges.length
            ? allChanges.filter((c) => !isBlankNodeTriple(c))
            : allChanges;
          const addedTotal = diff.added ? diff.added.length : (diff.addedCount ?? 0);
          const removedTotal = diff.removed ? diff.removed.length : (diff.removedCount ?? 0);
          return (
            <div className="og-stack-sm">
              <div className="og-row-between">
                <div className="og-row-wrap">
                  <span className="og-metric-chip pass">+ Added: {addedTotal}</span>
                  <span className="og-metric-chip fail">− Removed: {removedTotal}</span>
                </div>
                {blankCount > 0 && blankCount < allChanges.length ? (
                  <label htmlFor="og-diff-hide-bnode" className="og-check-row">
                    <input
                      id="og-diff-hide-bnode"
                      type="checkbox"
                      checked={hideBlankNodes}
                      onChange={(e) => setHideBlankNodes(e.target.checked)}
                    />
                    <span>Hide internal blank-node RDF list triples ({blankCount})</span>
                  </label>
                ) : null}
              </div>
              <div className="collab-list">
                {visibleChanges.length === 0 ? (
                  <p className="empty">No RDF statement differences between selected revisions.</p>
                ) : (
                  visibleChanges.slice(0, 50).map((c, i) => {
                    const isAdded = c.change.toUpperCase().includes("ADD");
                    return (
                      <article key={i} className={isAdded ? "og-diff-added" : "og-diff-removed"}>
                        <div>
                          <span className={`og-metric-chip ${isAdded ? "pass" : "fail"}`}>{c.change}</span>
                          <b>{humanizeEnum(c.category)}</b>
                        </div>
                        <p className="og-iri-text">
                          <span title={c.subject}>{compactIri(c.subject, baseIri)}</span> ·{" "}
                          <span title={c.predicate}>{compactIri(c.predicate, baseIri)}</span> ·{" "}
                          <span title={c.object}>{compactIri(c.object, baseIri)}</span>
                        </p>
                      </article>
                    );
                  })
                )}
              </div>
            </div>
          );
        })() : null}
      </section>
    </section>
  );
}
