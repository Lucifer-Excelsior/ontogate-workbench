// SPDX-License-Identifier: Apache-2.0
"use client";

import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { compactIri, downloadPlatformBlob, localIdentity, platformApi, PlatformApiError } from "../lib/platform-api";
import { hasStrongRtlLead, middleElideVisualUnits, visualCharUnits } from "../lib/svg-text-metrics";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";

type TimelineFact = {
  id?: string | null;
  subject: string;
  predicate: string;
  objectKind: string;
  objectValue: string;
  objectDatatype?: string | null;
  validFrom?: string | null;
  validUntil?: string | null;
  recordedAt?: string | null;
  recordedUntil?: string | null;
  revision?: string | null;
  sourceChangeset?: string | null;
};

function factRowKey(fact: TimelineFact, index?: number): string {
  if (typeof fact.id === "string" && fact.id.trim().length > 0) {
    return fact.id;
  }
  const composite = [
    fact.subject,
    fact.predicate,
    fact.objectKind,
    fact.objectValue,
    fact.objectDatatype ?? "",
    fact.validFrom ?? "",
    fact.validUntil ?? "",
    fact.recordedAt ?? "",
    fact.recordedUntil ?? "",
    fact.revision ?? "",
    fact.sourceChangeset ?? "",
  ].join("|");
  return index === undefined ? composite : `${composite}#${index}`;
}

type TimelineResponse = {
  projectId: string;
  facts: TimelineFact[];
};

type PreflightConflict = {
  type: string;
  severity: string;
  subject: string;
  predicate?: string | null;
  existingValue?: string | null;
  incomingValue?: string | null;
  resolution?: string | null;
};

type PreflightResult = {
  applicable: boolean;
  conflicts?: PreflightConflict[];
};

type EntityProbe = {
  annotations?: unknown[];
  outgoing?: unknown[];
  incoming?: unknown[];
};

const XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";

function short(value: string | null | undefined) {
  if (!value) return "—";
  const parts = value.split(/[\/#]/);
  return parts.at(-1) || value;
}

function formatTimelineRowLabel(subject: string, predicate: string, maxUnits = 36): string {
  const full = `${subject}.${predicate}`;
  if (visualCharUnits(full) <= maxUnits) return full;
  const subjUnits = visualCharUnits(subject);
  const predUnits = visualCharUnits(predicate);
  const minPredBudget = Math.min(predUnits, Math.max(16, Math.ceil(maxUnits * 0.56)));
  const subjBudget = Math.max(8, Math.min(subjUnits, maxUnits - 1 - minPredBudget));
  const predBudget = Math.max(8, maxUnits - 1 - subjBudget);
  return `${middleElideVisualUnits(subject, subjBudget)}.${middleElideVisualUnits(predicate, predBudget)}`;
}

function nextTimelineChangeSetEnvelope(prefix: string) {
  const now = new Date();
  return {
    id: `urn:changeset:${prefix}-${now.getTime()}`,
    createdAt: now.toISOString(),
  };
}

/** Bi-Temporal ABox Fact Ledger, interactive assertion authoring, preflight gate, and state-at time travel. */
export function BiTemporalTimelinePanel({
  projectId,
  baseIri,
  currentRevision,
  individuals,
  objectProperties = [],
  datatypeProperties,
  canModel = true,
  onCommitted,
}: {
  projectId: string;
  baseIri: string;
  currentRevision: string;
  individuals: Array<{ id: string; label: string }>;
  objectProperties?: Array<{ id: string; label: string }>;
  datatypeProperties: Array<{ id: string; label: string }>;
  canModel?: boolean;
  onCommitted?: () => Promise<void>;
}) {
  const [facts, setFacts] = useState<TimelineFact[]>([]);
  const [stateAtFacts, setStateAtFacts] = useState<TimelineFact[] | null>(null);
  const [asOf, setAsOf] = useState("");
  const [validAt, setValidAt] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [revisionConflict, setRevisionConflict] = useState(false);
  const [notice, setNotice] = useState("");

  // Interactive assertion authoring state (supports both DataPropertyAssertion & ObjectPropertyAssertion)
  const [assertionKind, setAssertionKind] = useState<"LITERAL" | "OBJECT">("LITERAL");
  const [subjectIri, setSubjectIri] = useState("");
  const [propertyIri, setPropertyIri] = useState("");
  const [targetValue, setTargetValue] = useState("");
  const [validFrom, setValidFrom] = useState("");
  const [validUntil, setValidUntil] = useState("");
  const [replaceExistingValue, setReplaceExistingValue] = useState("");
  const [preflightResult, setPreflightResult] = useState<PreflightResult | null>(null);
  const [confirmRetractId, setConfirmRetractId] = useState("");
  const timelineSvgRef = useRef<SVGSVGElement | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error, revisionConflict]);

  const loadCurrent = useCallback(async (advanceAsOf = false) => {
    if (!projectId) return;
    setLoading(true);
    try {
      const res = await platformApi<TimelineResponse>(`/projects/${encodeURIComponent(projectId)}/abox/facts?includeBounded=true`);
      setFacts(res.facts ?? []);
      const latestRecorded = (res.facts ?? []).reduce((latest, f) => {
        if (!f.recordedAt) return latest;
        if (!latest) return f.recordedAt;
        const diffMs = Date.parse(f.recordedAt) - Date.parse(latest);
        if (diffMs > 0 || (diffMs === 0 && f.recordedAt.localeCompare(latest) > 0)) {
          return f.recordedAt;
        }
        return latest;
      }, "");
      if (latestRecorded) {
        setAsOf((prev) => (advanceAsOf || !prev ? latestRecorded : prev));
      }
      setError("");
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load bi-temporal ABox timeline.");
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setStateAtFacts(null);
      setPreflightResult(null);
      setRevisionConflict(false);
      setConfirmRetractId("");
      void loadCurrent();
    });
    return () => {
      active = false;
    };
  }, [loadCurrent, contextVersion]);

  const effectiveSubjectIri = subjectIri || individuals[0]?.id || "";
  const effectivePropertyIri =
    propertyIri ||
    (assertionKind === "OBJECT" ? objectProperties[0]?.id : datatypeProperties[0]?.id) ||
    "";

  function resolveIri(raw: string): string {
    const trimmed = raw.trim();
    if (!trimmed) return "";
    if (/^https?:\/\/|^urn:/i.test(trimmed)) return trimmed;
    const prefix = baseIri.endsWith("#") || baseIri.endsWith("/") ? baseIri : `${baseIri}#`;
    return `${prefix}${trimmed}`;
  }

  async function entityExistsOnServer(iri: string): Promise<boolean> {
    if (
      individuals.some((item) => item.id === iri) ||
      objectProperties.some((item) => item.id === iri) ||
      datatypeProperties.some((item) => item.id === iri)
    ) {
      return true;
    }
    try {
      const detail = await platformApi<EntityProbe>(
        `/projects/${encodeURIComponent(projectId)}/entities?iri=${encodeURIComponent(iri)}`,
        { cache: "no-store" },
      );
      return (
        (detail.outgoing?.length ?? 0) === 0 &&
        (detail.annotations?.length ?? 0) === 0 &&
        (detail.incoming?.length ?? 0) === 0
      )
        ? false
        : true;
    } catch {
      return false;
    }
  }

  async function buildOperations() {
    const s = resolveIri(effectiveSubjectIri);
    const p = resolveIri(effectivePropertyIri);
    const v = targetValue.trim();
    if (!s || !p || !v) {
      throw new Error("Subject Individual, Property IRI, and Value / Target Individual are required.");
    }
    const ops: Array<Record<string, unknown>> = [];
    const [subjectExists, propertyExists] = await Promise.all([
      entityExistsOnServer(s),
      entityExistsOnServer(p),
    ]);

    if (!subjectExists) {
      ops.push({ op: "createEntity", entityType: "NamedIndividual", iri: s });
    }

    if (assertionKind === "OBJECT") {
      const objIri = resolveIri(v);
      const objectExists = objIri === s ? true : await entityExistsOnServer(objIri);
      if (!propertyExists) {
        ops.push({ op: "createEntity", entityType: "ObjectProperty", iri: p });
      }
      if (!objectExists && objIri !== s) {
        ops.push({ op: "createEntity", entityType: "NamedIndividual", iri: objIri });
      }
      if (replaceExistingValue.trim()) {
        ops.push({
          op: "removeAxiom",
          axiom: {
            type: "ObjectPropertyAssertion",
            subject: s,
            property: p,
            object: resolveIri(replaceExistingValue.trim()),
          },
        });
      }
      const axiom: Record<string, string> = {
        type: "ObjectPropertyAssertion",
        subject: s,
        property: p,
        object: objIri,
      };
      if (validFrom.trim()) axiom.validFrom = validFrom.trim();
      if (validUntil.trim()) axiom.validUntil = validUntil.trim();
      ops.push({ op: "addAxiom", axiom });
      return ops;
    }

    if (!propertyExists) {
      ops.push({ op: "createEntity", entityType: "DatatypeProperty", iri: p });
    }
    if (replaceExistingValue.trim()) {
      ops.push({
        op: "removeAxiom",
        axiom: {
          type: "DataPropertyAssertion",
          subject: s,
          property: p,
          value: replaceExistingValue.trim(),
          datatype: XSD_STRING,
        },
      });
    }
    const axiom: Record<string, string> = {
      type: "DataPropertyAssertion",
      subject: s,
      property: p,
      value: v,
      datatype: XSD_STRING,
    };
    if (validFrom.trim()) axiom.validFrom = validFrom.trim();
    if (validUntil.trim()) axiom.validUntil = validUntil.trim();
    ops.push({ op: "addAxiom", axiom });
    return ops;
  }

  async function runPreflight() {
    if (!currentRevision) return;
    setBusy("preflight");
    setError("");
    setRevisionConflict(false);
    setNotice("");
    try {
      const operations = await buildOperations();
      const res = await platformApi<PreflightResult>(
        `/projects/${encodeURIComponent(projectId)}/changesets/preflight`,
        {
          method: "POST",
          body: JSON.stringify({ baseRevision: currentRevision, operations }),
        },
      );
      setPreflightResult(res);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Preflight check failed.");
    } finally {
      setBusy("");
    }
  }

  async function commitAssertion(event: FormEvent) {
    event.preventDefault();
    if (!currentRevision) return;
    setBusy("commit");
    setError("");
    setRevisionConflict(false);
    setNotice("");
    try {
      const operations = await buildOperations();
      const actor = localIdentity();
      await platformApi(`/projects/${encodeURIComponent(projectId)}/changesets?enforceGate=true`, {
        method: "POST",
        body: JSON.stringify({
          specVersion: "0.1",
          id: `urn:changeset:bitemporal-${Date.now()}`,
          projectId,
          baseRevision: currentRevision,
          source: { kind: "human", actorId: actor.actorId },
          createdAt: new Date().toISOString(),
          message: replaceExistingValue.trim()
            ? `Override ${short(resolveIri(effectivePropertyIri))} on ${short(resolveIri(effectiveSubjectIri))}`
            : `Assert ${short(resolveIri(effectivePropertyIri))} on ${short(resolveIri(effectiveSubjectIri))}`,
          operations,
        }),
      });
      setNotice("Bi-temporal assertion committed into ABox timeline.");
      setPreflightResult(null);
      setTargetValue("");
      setReplaceExistingValue("");
      setStateAtFacts(null);
      await loadCurrent(true);
      if (onCommitted) await onCommitted();
    } catch (reason) {
      const msg = reason instanceof Error ? reason.message : "Failed to commit bi-temporal assertion.";
      setError(msg);
      const isConflict =
        (reason instanceof PlatformApiError && reason.status === 409) ||
        /revision conflict|optimistic lock|\b409\b/i.test(msg);
      if (isConflict) {
        setPreflightResult(null);
        setRevisionConflict(true);
      }
    } finally {
      setBusy("");
    }
  }

  async function runStateAt(event: FormEvent) {
    event.preventDefault();
    setBusy("state-at");
    setError("");
    try {
      const params = new URLSearchParams();
      if (asOf.trim()) params.set("asOf", asOf.trim());
      if (validAt.trim()) params.set("validAt", validAt.trim());
      const query = params.toString() ? `?${params.toString()}` : "";
      const res = await platformApi<TimelineResponse>(
        `/projects/${encodeURIComponent(projectId)}/abox/state-at${query}`,
      );
      setStateAtFacts(res.facts ?? []);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Time-travel query failed.");
    } finally {
      setBusy("");
    }
  }

  async function retractFact(fact: TimelineFact, rowKey: string) {
    if (!currentRevision || !canModel || fact.recordedUntil) return;
    if (!confirmRetractId || confirmRetractId !== rowKey) {
      setConfirmRetractId(rowKey);
      return;
    }
    setConfirmRetractId("");
    setBusy(`retract-${rowKey}`);
    setError("");
    setRevisionConflict(false);
    setNotice("");
    try {
      const actor = localIdentity();
      const meta = nextTimelineChangeSetEnvelope("bitemporal-retract");
      const axiom =
        fact.objectKind === "RESOURCE"
          ? {
              type: "ObjectPropertyAssertion",
              subject: fact.subject,
              property: fact.predicate,
              object: fact.objectValue,
            }
          : {
              type: "DataPropertyAssertion",
              subject: fact.subject,
              property: fact.predicate,
              value: fact.objectValue,
              datatype: fact.objectDatatype || XSD_STRING,
            };
      await platformApi(`/projects/${encodeURIComponent(projectId)}/changesets?enforceGate=true`, {
        method: "POST",
        body: JSON.stringify({
          specVersion: "0.1",
          id: meta.id,
          projectId,
          baseRevision: currentRevision,
          source: { kind: "human", actorId: actor.actorId },
          createdAt: meta.createdAt,
          message: `Retract ${short(fact.predicate)} on ${short(fact.subject)}`,
          operations: [{ op: "removeAxiom", axiom }],
        }),
      });
      setNotice(`Retracted ${short(fact.subject)} · ${short(fact.predicate)} from active ABox timeline.`);
      setStateAtFacts(null);
      await loadCurrent(true);
      if (onCommitted) await onCommitted();
    } catch (reason) {
      const msg = reason instanceof Error ? reason.message : "Failed to retract bi-temporal fact.";
      setError(msg);
      const isConflict =
        (reason instanceof PlatformApiError && reason.status === 409) ||
        /revision conflict|optimistic lock|\b409\b/i.test(msg);
      if (isConflict) {
        setPreflightResult(null);
        setRevisionConflict(true);
      }
    } finally {
      setBusy("");
    }
  }

  async function exportTimelineRdf() {
    setBusy("export-ttl");
    setError("");
    try {
      await downloadPlatformBlob(
        `/projects/${encodeURIComponent(projectId)}/abox/timeline/export`,
        `timeline-${currentRevision ? currentRevision.slice(7, 15) : "latest"}.ttl`,
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to export timeline.ttl.");
    } finally {
      setBusy("");
    }
  }

  const literalFacts = facts.filter((f) => f.objectKind === "LITERAL");
  const displayedFacts = stateAtFacts ?? facts;

  // Inline SVG valid-time interval track geometry across displayedFacts (100% pure & deterministic)
  const timelineChart = useMemo(() => {
    const sample = displayedFacts.slice(0, 10);
    if (sample.length === 0) return null;
    const candidateTimestamps = sample
      .flatMap((f) => [f.validUntil, f.validFrom, f.recordedAt])
      .map((ts) => (ts ? Date.parse(ts) : Number.NaN))
      .filter((ms) => Number.isFinite(ms));
    const anchorMs = candidateTimestamps.length > 0 ? Math.max(...candidateTimestamps) : 1_782_864_000_000;
    const parsed = sample.map((f) => {
      const startParsed = f.validFrom ? Date.parse(f.validFrom) : f.recordedAt ? Date.parse(f.recordedAt) : anchorMs - 86_400_000;
      const startMs = Number.isFinite(startParsed) ? startParsed : anchorMs - 86_400_000;
      const endParsed = f.validUntil ? Date.parse(f.validUntil) : Number.NaN;
      const openEnded = !Number.isFinite(endParsed);
      const endMs = openEnded ? Math.max(anchorMs + 86_400_000 * 30, startMs + 86_400_000 * 30) : Math.max(startMs + 60_000, endParsed);
      const superseded = Boolean(f.recordedUntil);
      return { fact: f, startMs, endMs, openEnded, superseded };
    });
    const minMs = Math.min(...parsed.map((p) => p.startMs));
    const maxMs = Math.max(minMs + 86_400_000, ...parsed.map((p) => p.endMs));
    const svgW = 760;
    const trackX = 276;
    const trackW = 352;
    const valX = trackX + trackW + 10;
    const rowH = 28;
    const totalFactCount = displayedFacts.length;
    const footnoteH = totalFactCount > 10 ? 20 : 0;
    const svgH = 40 + parsed.length * rowH + footnoteH;
    const rows = parsed.map((p, idx) => {
      const x1 = trackX + ((p.startMs - minMs) / (maxMs - minMs)) * trackW;
      const x2 = trackX + ((p.endMs - minMs) / (maxMs - minMs)) * trackW;
      const barW = Math.min(trackW, Math.max(14, x2 - x1));
      const clampedX1 = Math.max(trackX, Math.min(x1, trackX + trackW - barW));
      const y = 28 + idx * rowH;
      const subj = short(p.fact.subject);
      const pred = short(p.fact.predicate);
      const fullLabel = `${subj}.${pred}`;
      const clippedLabel = formatTimelineRowLabel(subj, pred, 36);
      const rawVal = p.fact.objectKind === "RESOURCE" ? short(p.fact.objectValue) : `"${p.fact.objectValue}"`;
      const shortVal = middleElideVisualUnits(rawVal, 16);
      return {
        id: factRowKey(p.fact, idx),
        y,
        x1: clampedX1,
        barW,
        openEnded: p.openEnded,
        superseded: p.superseded,
        fullLabel,
        label: clippedLabel,
        val: rawVal,
        shortVal,
      };
    });
    return {
      svgW,
      svgH,
      footnoteH,
      trackX,
      trackW,
      valX,
      minLabel: new Date(minMs).toISOString().slice(0, 10),
      maxLabel: new Date(maxMs).toISOString().slice(0, 10),
      totalFactCount,
      rows,
    };
  }, [displayedFacts]);

  function exportTimelineSvg() {
    if (!timelineSvgRef.current || !timelineChart || typeof window === "undefined") return;
    const svgNs = "http://www.w3.org/2000/svg";
    const rootStyle = window.getComputedStyle(document.documentElement);
    const clone = timelineSvgRef.current.cloneNode(true) as SVGSVGElement;
    // Strip the live-DOM inline truncation note so only the canonical .og-svg-provenance footer appears.
    clone.querySelectorAll(".og-svg-inline-subset-note").forEach((el) => el.remove());
    const baseH = timelineChart.svgH - timelineChart.footnoteH;
    clone.querySelectorAll("#og-bitemporal-label-clip rect, #og-bitemporal-val-clip rect").forEach((el) => {
      el.setAttribute("height", String(baseH));
    });
    const legendH = 32;
    const exportH = baseH + legendH;
    clone.removeAttribute("class");
    clone.setAttribute("xmlns", svgNs);
    clone.setAttribute("viewBox", `0 0 ${timelineChart.svgW} ${exportH}`);
    clone.setAttribute("width", String(timelineChart.svgW));
    clone.setAttribute("height", String(exportH));
    clone.setAttribute(
      "font-family",
      "Geist, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif",
    );
    const bgRect = document.createElementNS(svgNs, "rect");
    bgRect.setAttribute("width", String(timelineChart.svgW));
    bgRect.setAttribute("height", String(exportH));
    bgRect.setAttribute("fill", "var(--og-surface)");
    clone.insertBefore(bgRect, clone.firstChild);

    // Embed compact self-contained publication legend footer
    const legendGroup = document.createElementNS(svgNs, "g");
    legendGroup.setAttribute("class", "og-svg-legend");
    const legendBg = document.createElementNS(svgNs, "rect");
    legendBg.setAttribute("x", "0");
    legendBg.setAttribute("y", String(baseH));
    legendBg.setAttribute("width", String(timelineChart.svgW));
    legendBg.setAttribute("height", String(legendH));
    legendBg.setAttribute("fill", "var(--og-surface)");
    legendGroup.appendChild(legendBg);
    const legendRule = document.createElementNS(svgNs, "line");
    legendRule.setAttribute("x1", "0");
    legendRule.setAttribute("y1", String(baseH));
    legendRule.setAttribute("x2", String(timelineChart.svgW));
    legendRule.setAttribute("y2", String(baseH));
    legendRule.setAttribute("stroke", "var(--og-border)");
    legendRule.setAttribute("stroke-width", "1");
    legendGroup.appendChild(legendRule);
    const legendItems = [
      { x: 16, kind: "OPEN" as const, label: "Open Valid Window" },
      { x: 162, kind: "BOUNDED" as const, label: "Bounded Valid Window" },
      { x: 326, kind: "SUPERSEDED" as const, label: "Superseded" },
    ];
    for (const item of legendItems) {
      const sy = baseH + 11;
      if (item.kind === "OPEN") {
        const bar = document.createElementNS(svgNs, "rect");
        bar.setAttribute("x", String(item.x));
        bar.setAttribute("y", String(sy));
        bar.setAttribute("width", "12");
        bar.setAttribute("height", "10");
        bar.setAttribute("rx", "2");
        bar.setAttribute("fill", "var(--og-primary)");
        legendGroup.appendChild(bar);
        const tip = document.createElementNS(svgNs, "polygon");
        tip.setAttribute(
          "points",
          `${item.x + 11},${sy - 1} ${item.x + 18},${sy + 5} ${item.x + 11},${sy + 11}`,
        );
        tip.setAttribute("fill", "var(--og-primary)");
        legendGroup.appendChild(tip);
      } else if (item.kind === "BOUNDED") {
        const bar = document.createElementNS(svgNs, "rect");
        bar.setAttribute("x", String(item.x + 2));
        bar.setAttribute("y", String(sy));
        bar.setAttribute("width", "14");
        bar.setAttribute("height", "10");
        bar.setAttribute("rx", "1.5");
        bar.setAttribute("fill", "url(#og-hatch-bounded)");
        bar.setAttribute("stroke", "var(--og-success)");
        bar.setAttribute("stroke-width", "1.3");
        legendGroup.appendChild(bar);
        for (const tx of [item.x + 2, item.x + 16]) {
          const tick = document.createElementNS(svgNs, "path");
          tick.setAttribute("d", `M ${tx - 2} ${sy - 1.5} H ${tx + 2} M ${tx} ${sy - 1.5} V ${sy + 11.5} M ${tx - 2} ${sy + 11.5} H ${tx + 2}`);
          tick.setAttribute("stroke", "var(--og-success)");
          tick.setAttribute("stroke-width", "1.4");
          tick.setAttribute("fill", "none");
          legendGroup.appendChild(tick);
        }
      } else {
        const bar = document.createElementNS(svgNs, "rect");
        bar.setAttribute("x", String(item.x));
        bar.setAttribute("y", String(sy));
        bar.setAttribute("width", "16");
        bar.setAttribute("height", "10");
        bar.setAttribute("rx", "2");
        bar.setAttribute("fill", "url(#og-dots-superseded)");
        bar.setAttribute("stroke", "var(--og-edge-stroke)");
        bar.setAttribute("stroke-width", "1.2");
        bar.setAttribute("stroke-dasharray", "3 2");
        legendGroup.appendChild(bar);
      }
      const txt = document.createElementNS(svgNs, "text");
      txt.setAttribute("x", String(item.x + 24));
      txt.setAttribute("y", String(baseH + 20));
      txt.setAttribute("font-size", "11");
      txt.setAttribute("font-weight", "600");
      txt.setAttribute("fill", "var(--og-ink)");
      txt.textContent = item.label;
      legendGroup.appendChild(txt);
    }

    // Right-aligned subsetting & revision provenance footnote
    const shownFacts = timelineChart.rows.length;
    const totalFacts = timelineChart.totalFactCount;
    const revShort = currentRevision ? currentRevision.replace(/^sha256:/i, "").slice(0, 8) : "draft";
    const footnote = document.createElementNS(svgNs, "text");
    footnote.setAttribute("class", "og-svg-provenance");
    footnote.setAttribute("x", String(timelineChart.svgW - 12));
    footnote.setAttribute("y", String(baseH + 20));
    footnote.setAttribute("font-size", "10");
    footnote.setAttribute("font-weight", "500");
    footnote.setAttribute("fill", "var(--og-ink-muted)");
    footnote.setAttribute("text-anchor", "end");
    footnote.textContent =
      shownFacts < totalFacts
        ? `Showing ${shownFacts} of ${totalFacts} facts · rev ${revShort}`
        : `${shownFacts} ${shownFacts === 1 ? "fact" : "facts"} · rev ${revShort}`;
    legendGroup.appendChild(footnote);
    clone.appendChild(legendGroup);

    const serializer = new XMLSerializer();
    let svgMarkup = serializer.serializeToString(clone);
    svgMarkup = svgMarkup.replace(
      /var\((--og-[a-z0-9-]+)(?:\s*,\s*([^)]+))?\)/gi,
      (_m, varName: string, fallback?: string) => {
        if (varName === "--og-font-mono") {
          return "'Geist Mono', ui-monospace, monospace";
        }
        const resolved = rootStyle.getPropertyValue(varName).trim() || fallback?.trim() || "currentColor";
        return resolved.replace(/"/g, "'");
      },
    );
    if (!svgMarkup.includes('xmlns="http://www.w3.org/2000/svg"')) {
      svgMarkup = svgMarkup.replace("<svg", '<svg xmlns="http://www.w3.org/2000/svg"');
    }
    const blob = new Blob([`<?xml version="1.0" encoding="UTF-8"?>\n${svgMarkup}\n`], {
      type: "image/svg+xml;charset=utf-8",
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `bitemporal-timeline-${currentRevision ? currentRevision.slice(7, 15) : "figure"}.svg`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  }

  return (
    <section className="ontology-collaboration">
      <header className="collab-hero">
        <div>
          <span className="eyebrow blue">BI-TEMPORAL ABOX TIMELINE</span>
          <h2>Bi-Temporal Fact Ledger, Preflight Gate &amp; Time Travel</h2>
          <p>
            Every ABox assertion is tracked across valid time (<code>valid_from</code> / <code>valid_until</code>) and knowledge time (<code>recorded_at</code> / <code>recorded_until</code>). Preflight detects <code>VALUE</code>, <code>TYPE</code>, and <code>TEMPORAL</code> overlaps alongside ELK OWL 2 EL &amp; SHACL checks before any write.
          </p>
          <div className="og-mt-2">
            <button
              type="button"
              className="btn secondary sm"
              disabled={Boolean(busy)}
              onClick={() => void exportTimelineRdf()}
            >
              {busy === "export-ttl" ? "Exporting..." : "Export W3C Bi-Temporal RDF (timeline.ttl)"}
            </button>
          </div>
        </div>
        <div className="collab-revision">
          <span>Revision</span>
          <code>{currentRevision ? currentRevision.slice(7, 17) : "—"}</code>
          <button type="button" className="secondary" disabled={loading} onClick={() => { void loadCurrent(); onCommitted?.(); }}>
            {loading ? "Refreshing..." : "Refresh"}
          </button>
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
                disabled={Boolean(busy) || loading}
                onClick={() => {
                  setRevisionConflict(false);
                  setError("");
                  setPreflightResult(null);
                  void loadCurrent(false);
                  if (onCommitted) void onCommitted();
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

      <div className="collab-kpis">
        <article><span>Active Facts</span><b>{facts.length}</b><small>Open knowledge interval</small></article>
        <article><span>Literal / Object</span><b>{literalFacts.length} / {facts.length - literalFacts.length}</b><small>Data vs Object assertions</small></article>
        <article><span>Bounded Windows</span><b>{facts.filter((f) => Boolean(f.validUntil)).length}</b><small>Explicit valid_until</small></article>
        <article><span>Preflight Conflicts</span><b>{preflightResult?.conflicts?.length ?? 0}</b><small>Dry-run gate output</small></article>
      </div>

      <div className="collab-grid">
        <section className="collab-card">
          <header>
            <div><span className="step">01</span><h3>Assert or Override Bi-Temporal Fact</h3></div>
            <small>Run Preflight Check to verify VALUE / TEMPORAL conflicts before writing</small>
          </header>
          <form
            onChange={() => {
              if (preflightResult) setPreflightResult(null);
            }}
            onSubmit={(e) => void commitAssertion(e)}
            className="og-stack-md"
          >
            <fieldset className="og-fieldset-clean" disabled={!canModel}>
              <legend className="og-sr-only">Bi-temporal assertion authoring controls</legend>
              <div className="og-field">
                <label htmlFor="bt-assertion-kind">Assertion Kind</label>
                <select
                  id="bt-assertion-kind"
                  value={assertionKind}
                  onChange={(e) => {
                    setAssertionKind(e.target.value as "LITERAL" | "OBJECT");
                    setPropertyIri("");
                    setTargetValue("");
                    setReplaceExistingValue("");
                    setPreflightResult(null);
                  }}
                >
                  <option value="LITERAL">Literal Value (DataPropertyAssertion)</option>
                  <option value="OBJECT">Individual Relation (ObjectPropertyAssertion)</option>
                </select>
              </div>
              <div className="og-field">
                <label htmlFor="bt-subject-iri">Subject Individual (IRI or local name) *</label>
                <input
                  id="bt-subject-iri"
                  list="ontogate-individuals"
                  value={effectiveSubjectIri}
                  onChange={(e) => {
                    setSubjectIri(e.target.value);
                    setPreflightResult(null);
                  }}
                  placeholder="e.g. entity-001 or full IRI"
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  required
                />
                <datalist id="ontogate-individuals">
                  {individuals.map((ind) => (
                    <option key={ind.id} value={ind.id}>{ind.label}</option>
                  ))}
                </datalist>
              </div>
              <div className="og-field">
                <label htmlFor="bt-property-iri">
                  {assertionKind === "OBJECT" ? "Object Property (IRI or local name) *" : "Datatype Property (IRI or local name) *"}
                </label>
                <input
                  id="bt-property-iri"
                  list={assertionKind === "OBJECT" ? "ontogate-objprops" : "ontogate-dataprops"}
                  value={effectivePropertyIri}
                  onChange={(e) => {
                    setPropertyIri(e.target.value);
                    setPreflightResult(null);
                  }}
                  placeholder={assertionKind === "OBJECT" ? "e.g. assignedTo or full IRI" : "e.g. status or full IRI"}
                  autoCorrect="off"
                  autoCapitalize="none"
                  spellCheck={false}
                  required
                />
                <datalist id="ontogate-objprops">
                  {objectProperties.map((prop) => (
                    <option key={prop.id} value={prop.id}>{prop.label}</option>
                  ))}
                </datalist>
                <datalist id="ontogate-dataprops">
                  {datatypeProperties.map((prop) => (
                    <option key={prop.id} value={prop.id}>{prop.label}</option>
                  ))}
                </datalist>
              </div>
              <div className="og-field">
                <label htmlFor="bt-target-value">
                  {assertionKind === "OBJECT" ? "Target Individual (IRI or local name) *" : "Incoming Literal Value *"}
                </label>
                <input
                  id="bt-target-value"
                  list={assertionKind === "OBJECT" ? "ontogate-individuals" : undefined}
                  value={targetValue}
                  onChange={(e) => {
                    setTargetValue(e.target.value);
                    setPreflightResult(null);
                  }}
                  placeholder={assertionKind === "OBJECT" ? "e.g. unit-002 or full IRI" : "Enter assertion value"}
                  dir={assertionKind === "LITERAL" ? "auto" : undefined}
                  autoCorrect={assertionKind === "OBJECT" ? "off" : undefined}
                  autoCapitalize={assertionKind === "OBJECT" ? "none" : undefined}
                  spellCheck={assertionKind === "OBJECT" ? false : undefined}
                  required
                />
              </div>
              <div className="og-grid-2">
                <div className="og-field">
                  <label htmlFor="bt-valid-from">validFrom (ISO-8601, optional)</label>
                  <input
                    id="bt-valid-from"
                    value={validFrom}
                    onChange={(e) => {
                      setValidFrom(e.target.value);
                      setPreflightResult(null);
                    }}
                    placeholder="2026-01-01T00:00:00Z"
                    autoCorrect="off"
                    spellCheck={false}
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="bt-valid-until">validUntil (ISO-8601, optional)</label>
                  <input
                    id="bt-valid-until"
                    value={validUntil}
                    onChange={(e) => {
                      setValidUntil(e.target.value);
                      setPreflightResult(null);
                    }}
                    placeholder="2026-12-31T23:59:59Z"
                    autoCorrect="off"
                    spellCheck={false}
                  />
                </div>
              </div>
              <div className="og-field">
                <label htmlFor="bt-replace-existing">
                  Replace Existing {assertionKind === "OBJECT" ? "Target Individual" : "Value"} (optional — leave blank to test overlap conflict)
                </label>
                <input
                  id="bt-replace-existing"
                  value={replaceExistingValue}
                  onChange={(e) => {
                    setReplaceExistingValue(e.target.value);
                    setPreflightResult(null);
                  }}
                  dir={assertionKind === "LITERAL" ? "auto" : undefined}
                  placeholder={assertionKind === "OBJECT" ? "Existing target individual to retract atomically" : "Existing literal value to retract in the same atomic ChangeSet"}
                />
              </div>
              <div className="og-row-wrap">
                <button type="button" className="btn secondary" disabled={Boolean(busy) || !canModel} onClick={() => void runPreflight()}>
                  {busy === "preflight" ? "Checking..." : "Preflight Check (Dry Run)"}
                </button>
                <button type="submit" className="btn primary" disabled={Boolean(busy) || !canModel}>
                  {busy === "commit" ? "Committing..." : "Commit ChangeSet"}
                </button>
              </div>
            </fieldset>
          </form>

          {preflightResult ? (
            <div
              className={`og-callout ${!preflightResult.applicable ? "og-callout-danger" : (preflightResult.conflicts?.length ?? 0) > 0 ? "og-callout-warn" : "og-callout-success"}`}
              role={preflightResult.applicable ? "status" : "alert"}
            >
              <strong>
                Preflight Result: {preflightResult.applicable ? "Applicable" : "Blocked"} ·{" "}
                {preflightResult.conflicts?.length ?? 0} conflict(s) detected
              </strong>
              {(preflightResult.conflicts ?? []).length > 0 ? (
                <ul className="og-list-compact">
                  {(preflightResult.conflicts ?? []).map((c, idx) => (
                    <li key={idx}>
                      <code>[{c.type} · {c.severity}]</code> {compactIri(c.subject, baseIri)}.{compactIri(c.predicate, baseIri)}: existing=
                      <code>{c.existingValue}</code> vs incoming=<code>{c.incomingValue}</code> → <code>{c.resolution}</code>
                    </li>
                  ))}
                </ul>
              ) : null}
            </div>
          ) : null}
        </section>

        <section className="collab-card">
          <header>
            <div><span className="step">02</span><h3>Time-Travel Query (<code>state-at</code>) &amp; Valid-Time Track</h3></div>
            <small>Reconstruct exact ABox knowledge at any historical knowledge / valid timestamp</small>
          </header>
          <form onSubmit={(e) => void runStateAt(e)} className="og-stack-md">
            <div className="og-field">
              <label htmlFor="bt-as-of">Knowledge Time (<code>asOf</code>, ISO-8601)</label>
              <input
                id="bt-as-of"
                value={asOf}
                onChange={(e) => setAsOf(e.target.value)}
                placeholder="e.g. 2026-12-08T11:00:00Z"
                autoCorrect="off"
                spellCheck={false}
              />
            </div>
            <div className="og-field">
              <label htmlFor="bt-valid-at">Valid Time (<code>validAt</code>, optional ISO-8601)</label>
              <input
                id="bt-valid-at"
                value={validAt}
                onChange={(e) => setValidAt(e.target.value)}
                placeholder="e.g. 2026-06-01T00:00:00Z"
                autoCorrect="off"
                spellCheck={false}
              />
            </div>
            <div className="og-row-wrap">
              <button type="submit" className="btn primary" disabled={Boolean(busy)}>
                {busy === "state-at" ? "Querying..." : "Query state-at Snapshot"}
              </button>
              {stateAtFacts !== null ? (
                <button type="button" className="btn secondary" onClick={() => setStateAtFacts(null)}>
                  Show Live Facts ({facts.length})
                </button>
              ) : null}
            </div>
          </form>

          {timelineChart ? (
            <div className="og-stack-sm">
              <div className="og-row-between">
                <div className="og-legend">
                  <span>
                    <svg aria-hidden="true" width="22" height="14" viewBox="0 0 22 14">
                      <rect x="1" y="2" width="13" height="10" rx="2" fill="var(--og-primary)" />
                      <polygon points="13,1 21,7 13,13" fill="var(--og-primary)" />
                    </svg>
                    Open Valid Window
                  </span>
                  <span>
                    <svg aria-hidden="true" width="22" height="14" viewBox="0 0 22 14">
                      <rect x="3" y="2" width="16" height="10" rx="1.5" fill="var(--og-success-soft)" stroke="var(--og-success)" strokeWidth="1.3" />
                      <path d="M 6 12 L 12 2 M 11 12 L 17 2" stroke="var(--og-success)" strokeWidth="1.8" />
                      <path d="M 1 1 H 5 M 3 1 V 13 M 1 13 H 5 M 17 1 H 21 M 19 1 V 13 M 17 13 H 21" stroke="var(--og-success)" strokeWidth="1.4" fill="none" />
                    </svg>
                    Bounded Valid Window
                  </span>
                  <span>
                    <svg aria-hidden="true" width="20" height="14" viewBox="0 0 20 14">
                      <rect x="1" y="2" width="18" height="10" rx="2" fill="var(--og-surface-subtle)" stroke="var(--og-edge-stroke)" strokeWidth="1.2" strokeDasharray="3 2" />
                      <circle cx="6" cy="7" r="1.3" fill="var(--og-edge-stroke)" />
                      <circle cx="10" cy="7" r="1.3" fill="var(--og-edge-stroke)" />
                      <circle cx="14" cy="7" r="1.3" fill="var(--og-edge-stroke)" />
                    </svg>
                    Superseded
                  </span>
                </div>
                <button
                  type="button"
                  className="btn secondary sm og-no-print"
                  onClick={exportTimelineSvg}
                >
                  Export SVG
                </button>
              </div>
              <svg
                ref={timelineSvgRef}
                viewBox={`0 0 ${timelineChart.svgW} ${timelineChart.svgH}`}
                role="img"
                aria-label="Bi-temporal valid-time interval bars across active and historical assertions"
                className="og-timeline-svg"
              >
                <defs>
                  <pattern id="og-hatch-bounded" width="7" height="7" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
                    <rect width="7" height="7" fill="var(--og-success-soft)" />
                    <line x1="0" y1="0" x2="0" y2="7" stroke="var(--og-success)" strokeWidth="3.2" />
                  </pattern>
                  <pattern id="og-dots-superseded" width="6" height="6" patternUnits="userSpaceOnUse">
                    <rect width="6" height="6" fill="var(--og-surface-subtle)" />
                    <circle cx="3" cy="3" r="1.3" fill="var(--og-edge-stroke)" />
                  </pattern>
                  <clipPath id="og-bitemporal-label-clip">
                    <rect x={0} y={0} width={timelineChart.trackX - 10} height={timelineChart.svgH} />
                  </clipPath>
                  <clipPath id="og-bitemporal-val-clip">
                    <rect
                      x={timelineChart.valX}
                      y={0}
                      width={timelineChart.svgW - timelineChart.valX - 8}
                      height={timelineChart.svgH}
                    />
                  </clipPath>
                </defs>
                <text x={12} y={13} fill="var(--og-ink-muted)" fontSize="var(--og-text-xs)" fontWeight="600">
                  Subject · Property
                </text>
                <line
                  x1={timelineChart.trackX}
                  y1={18}
                  x2={timelineChart.trackX + timelineChart.trackW}
                  y2={18}
                  stroke="var(--og-edge-stroke)"
                  strokeWidth="1.25"
                />
                <text x={timelineChart.trackX} y={13} fill="var(--og-ink-muted)" fontSize="var(--og-text-xs)">
                  {timelineChart.minLabel}
                </text>
                <text
                  x={timelineChart.trackX + timelineChart.trackW}
                  y={13}
                  textAnchor="end"
                  fill="var(--og-ink-muted)"
                  fontSize="var(--og-text-xs)"
                >
                  {timelineChart.maxLabel} →
                </text>
                <text x={timelineChart.valX} y={13} fill="var(--og-ink-muted)" fontSize="var(--og-text-xs)" fontWeight="600">
                  Value
                </text>
                {timelineChart.rows.map((row) => {
                  const x2 = row.x1 + row.barW;
                  const labelIsRtl = hasStrongRtlLead(row.label);
                  const valIsRtl = hasStrongRtlLead(row.shortVal);
                  return (
                    <g key={`bar-${row.id}`}>
                      <title>{`${row.fullLabel} = ${row.val}${row.superseded ? " (superseded)" : row.openEnded ? " (open validUntil → ∞)" : " (bounded window)"}`}</title>
                      <text
                        x={12}
                        y={row.y + 11}
                        fill="var(--og-ink)"
                        fontSize="var(--og-text-xs)"
                        fontWeight="600"
                        textAnchor={labelIsRtl ? "end" : "start"}
                        direction={labelIsRtl ? "rtl" : "ltr"}
                        unicodeBidi="isolate"
                        clipPath="url(#og-bitemporal-label-clip)"
                      >
                        {row.label}
                      </text>
                      <rect
                        x={timelineChart.trackX}
                        y={row.y}
                        width={timelineChart.trackW}
                        height={14}
                        rx={6}
                        fill="var(--og-surface-subtle)"
                        stroke="var(--og-border-strong)"
                        strokeWidth="1"
                      />
                      {row.superseded ? (
                        <rect
                          x={row.x1}
                          y={row.y}
                          width={row.barW}
                          height={14}
                          rx={4}
                          fill="url(#og-dots-superseded)"
                          stroke="var(--og-edge-stroke)"
                          strokeWidth="1.2"
                          strokeDasharray="3 2"
                        />
                      ) : row.openEnded ? (
                        <>
                          <rect
                            x={row.x1}
                            y={row.y}
                            width={Math.max(7, row.barW - 7)}
                            height={14}
                            rx={3}
                            fill="var(--og-primary)"
                          />
                          <polygon
                            points={`${Math.max(row.x1 + 5, x2 - 8)},${row.y - 1} ${x2 + 1},${row.y + 7} ${Math.max(row.x1 + 5, x2 - 8)},${row.y + 15}`}
                            fill="var(--og-primary)"
                          />
                        </>
                      ) : (
                        <>
                          <rect
                            x={row.x1}
                            y={row.y}
                            width={row.barW}
                            height={14}
                            rx={2}
                            fill="url(#og-hatch-bounded)"
                            stroke="var(--og-success)"
                            strokeWidth="1.4"
                          />
                          <path
                            d={`M ${row.x1 - 2.5} ${row.y - 2} H ${row.x1 + 2.5} M ${row.x1} ${row.y - 2} V ${row.y + 16} M ${row.x1 - 2.5} ${row.y + 16} H ${row.x1 + 2.5}`}
                            stroke="var(--og-success)"
                            strokeWidth="1.6"
                            fill="none"
                          />
                          <path
                            d={`M ${x2 - 2.5} ${row.y - 2} H ${x2 + 2.5} M ${x2} ${row.y - 2} V ${row.y + 16} M ${x2 - 2.5} ${row.y + 16} H ${x2 + 2.5}`}
                            stroke="var(--og-success)"
                            strokeWidth="1.6"
                            fill="none"
                          />
                        </>
                      )}
                      <text
                        x={timelineChart.valX}
                        y={row.y + 11}
                        fill="var(--og-ink-secondary)"
                        fontSize="var(--og-text-xs)"
                        fontFamily="var(--og-font-mono, 'Geist Mono', ui-monospace, monospace)"
                        textAnchor={valIsRtl ? "end" : "start"}
                        direction={valIsRtl ? "rtl" : "ltr"}
                        unicodeBidi="isolate"
                        clipPath="url(#og-bitemporal-val-clip)"
                      >
                        {row.shortVal}
                      </text>
                    </g>
                  );
                })}
                {timelineChart.totalFactCount > 10 ? (
                  <text
                    className="og-svg-inline-subset-note"
                    x={12}
                    y={timelineChart.svgH - 7}
                    fill="var(--og-ink-muted)"
                    fontSize="var(--og-text-xs)"
                    fontStyle="italic"
                  >
                    Showing top 10 of {timelineChart.totalFactCount} facts
                  </text>
                ) : null}
              </svg>
            </div>
          ) : null}

          <div className="collab-list">
            {displayedFacts.length > 0 ? (
              displayedFacts.map((fact, idx) => {
                const isActiveFact = !fact.recordedUntil;
                const rowKey = factRowKey(fact, idx);
                const confirming = Boolean(confirmRetractId) && confirmRetractId === rowKey;
                const factDisplay = `${short(fact.subject)} · ${short(fact.predicate)}`;
                return (
                  <article key={rowKey}>
                    <div className="og-row-between">
                      <span className="og-row-xs">
                        <b>{factDisplay}</b>
                        <code dir="auto" className="og-bidi-isolate">
                          {fact.objectKind === "RESOURCE" ? short(fact.objectValue) : `"${fact.objectValue}"`}
                        </code>
                      </span>
                      {isActiveFact ? (
                        <div className="og-row-xs">
                          <button
                            type="button"
                            className={`btn ${confirming ? "danger" : "secondary"} sm`}
                            disabled={Boolean(busy) || !canModel || !currentRevision}
                            aria-label={
                              confirming
                                ? `Confirm Retract ${factDisplay}`
                                : `Retract ${factDisplay}`
                            }
                            onClick={() => void retractFact(fact, rowKey)}
                          >
                            {busy === `retract-${rowKey}`
                              ? "Retracting..."
                              : confirming
                                ? "Confirm Retract"
                                : "Retract"}
                          </button>
                          {confirming ? (
                            <button
                              type="button"
                              className="btn secondary sm"
                              disabled={Boolean(busy)}
                              aria-label={`Cancel retract ${factDisplay}`}
                              onClick={() => setConfirmRetractId("")}
                            >
                              Cancel
                            </button>
                          ) : null}
                        </div>
                      ) : (
                        <code>SUPERSEDED</code>
                      )}
                    </div>
                    <footer>
                      <span>valid: {fact.validFrom?.slice(0, 19) ?? "—"} → {fact.validUntil?.slice(0, 19) ?? "∞"}</span>
                      <span>recorded: {fact.recordedAt?.slice(0, 19) ?? "—"}</span>
                    </footer>
                  </article>
                );
              })
            ) : stateAtFacts !== null ? (
              <p className="empty">
                No facts matched the queried <code>asOf</code> / <code>validAt</code> window ({facts.length} active fact{facts.length === 1 ? "" : "s"} in live ledger). Click &quot;Show Live Facts&quot; to return to the active view.
              </p>
            ) : (
              <p className="empty">No bi-temporal ABox assertions recorded yet. Add an assertion on the left to start tracking history.</p>
            )}
          </div>
        </section>
      </div>
    </section>
  );
}
