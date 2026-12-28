// SPDX-License-Identifier: Apache-2.0
"use client";

import { useCallback, useEffect, useMemo, useState } from "react";
import { compactIri, platformApi } from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";

type Analytics = {
  nodeCount: number;
  edgeCount: number;
  truncated?: boolean;
  centrality: { iri: string; label: string; degree: number; normalizedCentrality: number }[];
  communities: { id: number; size: number; members: string[] }[];
  linkSuggestions: { fromIri: string; toIri: string; sharedNeighbors: number; score: number }[];
};

type CatalogPage = {
  total: number;
  items: Array<{ id: string; label: string }>;
};

const COMMUNITY_PREVIEW_LIMIT = 12;
const DEFAULT_COMMUNITY_CARD_CAP = 10;

function short(value: string) {
  if (!value) return "—";
  const parts = value.split(/[\/#]/);
  return parts.at(-1) || value;
}

/** Deterministic TBox graph analytics dashboard: degree centrality, connected communities, and Adamic-Adar link suggestions. */
export function GraphAnalyticsPanel({
  projectId,
  baseIri,
  currentRevision,
  canEdit = true,
  onDraftProperty,
}: {
  projectId: string;
  baseIri?: string;
  currentRevision: string;
  canEdit?: boolean;
  onDraftProperty?: (fromIri: string, toIri: string) => void;
}) {
  const [data, setData] = useState<Analytics | null>(null);
  const [labelMap, setLabelMap] = useState<Record<string, string>>({});
  const [expandedCommunities, setExpandedCommunities] = useState<Record<number, boolean>>({});
  const [showAllCommunities, setShowAllCommunities] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const contextVersion = useWorkspaceContextVersion();

  const load = useCallback(async () => {
    if (!projectId) return;
    setLoading(true);
    try {
      const encId = encodeURIComponent(projectId);
      const analytics = await platformApi<Analytics>(`/projects/${encId}/graph-analytics`);
      setData(analytics);
      setError("");

      const nextLabels: Record<string, string> = {};
      for (const item of analytics.centrality ?? []) {
        if (item.label) nextLabels[item.iri] = item.label;
      }

      // Fetch class catalog pages (up to 1,200 classes) to resolve human-readable @en labels for communities & link suggestions
      const firstPage = await platformApi<CatalogPage>(`/projects/${encId}/entity-catalog?kind=CLASS&offset=0&limit=100`).catch(() => null);
      if (firstPage) {
        for (const item of firstPage.items ?? []) {
          if (item.label) nextLabels[item.id] = item.label;
        }
        const total = Math.min(firstPage.total ?? 0, 1200);
        if (total > 100) {
          const offsets: number[] = [];
          for (let off = 100; off < total; off += 100) offsets.push(off);
          const pages = await Promise.all(
            offsets.map((off) =>
              platformApi<CatalogPage>(`/projects/${encId}/entity-catalog?kind=CLASS&offset=${off}&limit=100`).catch(() => null),
            ),
          );
          for (const page of pages) {
            for (const item of page?.items ?? []) {
              if (item.label) nextLabels[item.id] = item.label;
            }
          }
        }
      }
      setLabelMap(nextLabels);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load TBox graph analytics.");
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setExpandedCommunities({});
      setShowAllCommunities(false);
      void load();
    });
    return () => {
      active = false;
    };
  }, [load, contextVersion]);

  const resolveLabel = useCallback(
    (iri: string) => labelMap[iri] || compactIri(iri, baseIri) || short(iri),
    [labelMap, baseIri],
  );

  const maxCentrality = useMemo(() => {
    const vals = (data?.centrality ?? []).map((item) => item.normalizedCentrality);
    return Math.max(0.001, ...vals);
  }, [data?.centrality]);

  const maxScore = useMemo(() => {
    const vals = (data?.linkSuggestions ?? []).map((item) => item.score);
    return Math.max(0.001, ...vals);
  }, [data?.linkSuggestions]);

  if (loading && !data) return <section className="collab-loading">Computing deterministic TBox graph analytics...</section>;

  const allCommunities = data?.communities ?? [];
  const visibleCommunities = showAllCommunities
    ? allCommunities
    : allCommunities.slice(0, DEFAULT_COMMUNITY_CARD_CAP);
  const totalClassNodes = Math.max(1, data?.nodeCount ?? 1);

  return (
    <section className="ontology-collaboration">
      <header className="collab-hero">
        <div>
          <span className="eyebrow blue">DETERMINISTIC GRAPH ANALYTICS</span>
          <h2>TBox Graph Analytics Dashboard</h2>
          <p>Zero-randomness structural analysis over owl:Class nodes and domain×range / rdfs:subClassOf edges: degree centrality, weakly connected communities, and Adamic-Adar link suggestions.</p>
        </div>
        <div className="collab-revision">
          <span>Revision</span>
          <code>{currentRevision ? currentRevision.slice(7, 17) : "—"}</code>
          <button type="button" className="secondary" disabled={loading} onClick={() => void load()}>
            {loading ? "Computing..." : "Recompute"}
          </button>
        </div>
      </header>
      {error ? (
        <div className="collab-feedback error" role="alert">
          <span>{error}</span>
          <button type="button" aria-label="Dismiss error" onClick={() => setError("")}>×</button>
        </div>
      ) : null}
      <div className="collab-kpis">
        <article><span>Class Nodes</span><b>{data?.nodeCount ?? 0}</b><small>owl:Class</small></article>
        <article><span>Undirected Edges</span><b>{data?.edgeCount ?? 0}</b><small>domain×range &amp; subClassOf</small></article>
        <article><span>Communities</span><b>{allCommunities.length}</b><small>Weakly connected components</small></article>
        <article><span>Link Suggestions</span><b>{data?.linkSuggestions?.length ?? 0}</b><small>{data?.truncated ? "Bounded hub scan" : "Adamic-Adar shared neighbors"}</small></article>
      </div>

      <div className="collab-grid">
        <section className="collab-card">
          <header>
            <div><span className="step">01</span><h3>Top-10 Degree Centrality</h3></div>
            <small>degree / (n − 1), deterministic tie-break by IRI</small>
          </header>
          <div className="collab-list">
            {data?.centrality?.length ? data.centrality.map((item) => {
              const pct = Math.max(4, Math.min(100, Math.round((item.normalizedCentrality / maxCentrality) * 100)));
              const curie = compactIri(item.iri, baseIri);
              return (
                <article key={item.iri}>
                  <div>
                    <b>{item.label || short(item.iri)}</b>
                    {curie !== item.label ? <code title={item.iri}>{curie}</code> : null}
                  </div>
                  <div className="og-bar-track" aria-hidden="true">
                    <div className="og-bar-fill" style={{ width: `${pct}%` }} />
                  </div>
                  <footer>
                    <span>Degree {item.degree}</span>
                    <span>Centrality {item.normalizedCentrality.toFixed(3)}</span>
                  </footer>
                </article>
              );
            }) : <p className="empty">No owl:Class nodes yet. Add classes and object properties to compute centrality.</p>}
          </div>
        </section>

        <section className="collab-card">
          <header>
            <div><span className="step">02</span><h3>Communities (Connected Components)</h3></div>
            <small>Sorted by component size descending</small>
          </header>
          <div
            className={`collab-list ${showAllCommunities ? "og-scroll-box-lg" : ""}`}
            tabIndex={showAllCommunities ? 0 : undefined}
            role={showAllCommunities ? "region" : undefined}
            aria-label={showAllCommunities ? "Connected component communities" : undefined}
          >
            {visibleCommunities.length ? visibleCommunities.map((community) => {
              const sharePct = Math.max(3, Math.min(100, Math.round((community.size / totalClassNodes) * 100)));
              const isExpanded = Boolean(expandedCommunities[community.id]);
              const displayedMembers = isExpanded
                ? community.members
                : community.members.slice(0, COMMUNITY_PREVIEW_LIMIT);
              const hiddenCount = community.members.length - displayedMembers.length;
              return (
                <article key={community.id}>
                  <div>
                    <b>Community {community.id}</b>
                    <code>{community.size} class{community.size === 1 ? "" : "es"} ({ Math.round((community.size / totalClassNodes) * 100) }%)</code>
                  </div>
                  <div className="og-bar-track" aria-hidden="true">
                    <div className="og-bar-fill purple" style={{ width: `${sharePct}%` }} />
                  </div>
                  <p>
                    {displayedMembers.map(resolveLabel).join(" · ")}
                    {hiddenCount > 0 ? ` · +${hiddenCount} more` : ""}
                  </p>
                  {community.members.length > COMMUNITY_PREVIEW_LIMIT ? (
                    <div className="og-row-wrap">
                      <button
                        type="button"
                        className="btn secondary xs"
                        aria-expanded={isExpanded}
                        aria-label={
                          isExpanded
                            ? `Collapse Community ${community.id} members`
                            : `Expand all (${community.members.length}) members in Community ${community.id}`
                        }
                        onClick={() =>
                          setExpandedCommunities((prev) => ({
                            ...prev,
                            [community.id]: !isExpanded,
                          }))
                        }
                      >
                        {isExpanded ? "Collapse" : `Expand all (${community.members.length})`}
                      </button>
                    </div>
                  ) : null}
                </article>
              );
            }) : <p className="empty">No class nodes available.</p>}
          </div>
          {allCommunities.length > DEFAULT_COMMUNITY_CARD_CAP ? (
            <div className="og-row-between">
              <span className="og-text-xs og-muted">
                Showing {visibleCommunities.length} of {allCommunities.length} communities
              </span>
              <button
                type="button"
                className="btn secondary sm"
                aria-expanded={showAllCommunities}
                onClick={() => setShowAllCommunities((prev) => !prev)}
              >
                {showAllCommunities
                  ? `Show Top ${DEFAULT_COMMUNITY_CARD_CAP}`
                  : `Show all ${allCommunities.length} communities`}
              </button>
            </div>
          ) : null}
        </section>
      </div>

      <section className="collab-card full">
        <header>
          <div><span className="step">03</span><h3>Link Suggestions (Adamic-Adar)</h3></div>
          <small>Weighted shared-neighbor score for non-adjacent class pairs; adoption still requires a governed ChangeSet</small>
        </header>
        <div className="collab-list">
          {data?.linkSuggestions?.length ? data.linkSuggestions.map((suggestion) => {
            const fromLabel = resolveLabel(suggestion.fromIri);
            const toLabel = resolveLabel(suggestion.toIri);
            const scorePct = Math.max(5, Math.min(100, Math.round((suggestion.score / maxScore) * 100)));
            return (
              <article key={`${suggestion.fromIri}|${suggestion.toIri}`}>
                <div>
                  <span className="og-row-wrap">
                    <b>{fromLabel} ↔ {toLabel}</b>
                    <code>{suggestion.sharedNeighbors} shared neighbor{suggestion.sharedNeighbors === 1 ? "" : "s"}</code>
                  </span>
                  {onDraftProperty ? (
                    <button
                      type="button"
                      className="btn secondary sm"
                      disabled={!canEdit}
                      title={!canEdit ? "Editor or Owner access required" : undefined}
                      aria-label={`Draft Property linking ${fromLabel} to ${toLabel}`}
                      onClick={() => {
                        if (!canEdit) return;
                        onDraftProperty(suggestion.fromIri, suggestion.toIri);
                        if (typeof window !== "undefined") {
                          window.scrollTo({ top: 0, behavior: "smooth" });
                        }
                      }}
                    >
                      Draft Property →
                    </button>
                  ) : null}
                </div>
                <div className="og-bar-track" aria-hidden="true">
                  <div className="og-bar-fill success" style={{ width: `${scorePct}%` }} />
                </div>
                <footer>
                  <span>Adamic-Adar Score {suggestion.score.toFixed(3)}</span>
                  <span>{compactIri(suggestion.fromIri, baseIri)} → {compactIri(suggestion.toIri, baseIri)}</span>
                </footer>
              </article>
            );
          }) : <p className="empty">No suggestions: no non-adjacent class pairs share common neighbors.</p>}
        </div>
      </section>
    </section>
  );
}
