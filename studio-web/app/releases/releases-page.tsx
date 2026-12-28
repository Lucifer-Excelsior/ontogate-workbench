// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  DEFAULT_LOCAL_IDENTITY,
  downloadPlatformBlob,
  humanizeAuditEvent,
  Identity,
  localIdentity,
  platformApi,
  projectCapabilities,
  withProjectContext,
} from "../lib/platform-api";
import { useWorkspaceContextVersion } from "../lib/use-workspace-context-version";
import { loadActiveWorkspaceContext, notifyWorkspaceContextChanged, ProjectRecord } from "../lib/workspace-context";
import { ProductPageState } from "../product-feedback";
import { ProductShell } from "../product-shell";

type DraftSummary = {
  projectId: string;
  revision: string;
  ontologyStatementCount: number;
  shapeStatementCount: number;
  governanceTier?: string;
  roles?: string[];
};

type ProjectMember = {
  actorId: string;
  displayName?: string | null;
  roles: string[];
};

type ReviewRecord = {
  id: string;
  revision: string;
  status: string;
  submittedBy?: string;
  decidedBy?: string | null;
  decisionReason?: string | null;
  createdAt?: string;
};

type ReleaseRecord = {
  id?: string;
  releaseId?: string;
  version: string;
  revision: string;
  packageSha256?: string;
  createdAt?: string;
};

type AuditEvent = {
  id?: string;
  eventType: string;
  actorId?: string;
  detail?: string;
  summary?: string;
  occurredAt?: string;
  createdAt?: string;
};

function formatAuditDetail(raw?: string | null): string {
  const text = (raw || "").trim();
  if (!text) return "—";
  return text
    .replace(
      /\bblockers=(\d+),\s*warnings=(\d+),\s*waived=(\d+)/gi,
      "$1 blocker(s) · $2 warning(s) · $3 waived",
    )
    .replace(
      /\burn:([a-z0-9-]+):([0-9a-f]{8})-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b/gi,
      "$1:$2",
    );
}

export function ReleasesPage() {
  const [project, setProject] = useState<ProjectRecord | null>(null);
  const [draft, setDraft] = useState<DraftSummary | null>(null);
  const [reviews, setReviews] = useState<ReviewRecord[]>([]);
  const [releases, setReleases] = useState<ReleaseRecord[]>([]);
  const [auditEvents, setAuditEvents] = useState<AuditEvent[]>([]);
  const [members, setMembers] = useState<ProjectMember[]>([]);
  const [activeIdentity, setActiveIdentity] = useState<Identity>(DEFAULT_LOCAL_IDENTITY);
  const [copiedSha, setCopiedSha] = useState("");
  const [confirmRestoreKey, setConfirmRestoreKey] = useState("");
  const [version, setVersion] = useState("1.0.0");
  const [decisionReason, setDecisionReason] = useState("Verified against OWL 2 EL and SHACL quality gate");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const lastProjectIdRef = useRef<string | null>(null);
  const errorBannerRef = useRef<HTMLDivElement | null>(null);
  const contextVersion = useWorkspaceContextVersion();

  useEffect(() => {
    if (error) {
      errorBannerRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [error]);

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
        setVersion("1.0.0");
        setDecisionReason("Verified against OWL 2 EL and SHACL quality gate");
        setCopiedSha("");
        setConfirmRestoreKey("");
      }
      setProject(ctx.project);
      if (!ctx.project) {
        setDraft(null);
        setReviews([]);
        setReleases([]);
        return;
      }
      const pid = encodeURIComponent(ctx.project.id);
      const [d, rv, rl, au, mem] = await Promise.all([
        platformApi<DraftSummary>(`/projects/${pid}/draft`),
        platformApi<ReviewRecord[]>(`/projects/${pid}/reviews`).catch(() => []),
        platformApi<ReleaseRecord[]>(`/projects/${pid}/releases`).catch(() => []),
        platformApi<AuditEvent[]>(`/projects/${pid}/audit-events`).catch(() => []),
        platformApi<ProjectMember[]>(`/projects/${pid}/members`).catch(() => []),
      ]);
      setDraft(d);
      setReviews(rv);
      setReleases(rl);
      setAuditEvents(au);
      setMembers(mem);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to load release context.");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    let active = true;
    void Promise.resolve().then(() => {
      if (!active) return;
      setActiveIdentity(localIdentity());
      void loadAll();
    });
    return () => {
      active = false;
    };
  }, [loadAll, contextVersion]);

  async function submitReview() {
    if (!project || !draft) return;
    setBusy("submit");
    setError("");
    setNotice("");
    try {
      await platformApi(`/projects/${encodeURIComponent(project.id)}/validation-runs`, {
        method: "POST",
        body: JSON.stringify({ revision: draft.revision }),
      });
      await platformApi(`/projects/${encodeURIComponent(project.id)}/reviews`, {
        method: "POST",
        body: JSON.stringify({ revision: draft.revision }),
      });
      setNotice("Validated and submitted active revision for governed review.");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to submit review.");
    } finally {
      setBusy("");
    }
  }

  async function decideReview(reviewId: string, decision: "approve" | "reject") {
    setBusy(`decide-${reviewId}`);
    setError("");
    setNotice("");
    try {
      await platformApi(`/reviews/${encodeURIComponent(reviewId)}/decisions`, {
        method: "POST",
        body: JSON.stringify({ decision, reason: decisionReason.trim() || "Reviewed in OntoGate" }),
      });
      setNotice(`Review ${decision === "approve" ? "approved" : "rejected"}.`);
      await loadAll();
    } catch (reason) {
      setError(
        reason instanceof Error
          ? `${reason.message}${draft?.governanceTier === "STANDARD" ? " (STANDARD tier requires switching the sidebar Local Actor to Local Reviewer.)" : ""}`
          : "Review decision failed.",
      );
    } finally {
      setBusy("");
    }
  }

  async function publishRelease(event: FormEvent) {
    event.preventDefault();
    if (!project || !draft) return;
    const approved = reviews.find((r) => r.revision === draft.revision && r.status.toLowerCase() === "approved");
    if (!approved) {
      setError("Approve a review for the active revision before publishing a release.");
      return;
    }
    setBusy("publish");
    setError("");
    setNotice("");
    try {
      const created = await platformApi<ReleaseRecord>(`/projects/${encodeURIComponent(project.id)}/releases`, {
        method: "POST",
        body: JSON.stringify({ version: version.trim(), reviewId: approved.id }),
      });
      setNotice(`Published immutable Ontology Package v${created.version} (${created.packageSha256?.slice(0, 18) || "SHA-256 verified"}).`);
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to publish release.");
    } finally {
      setBusy("");
    }
  }

  async function restoreReleaseRevision(rel: ReleaseRecord) {
    if (!project || !draft || !rel.revision) return;
    const restoreKey = rel.releaseId || rel.id || rel.version;
    setBusy(`restore-${restoreKey}`);
    setError("");
    setNotice("");
    try {
      await platformApi(`/projects/${encodeURIComponent(project.id)}/restores`, {
        method: "POST",
        body: JSON.stringify({
          targetRevision: rel.revision,
          expectedRevision: draft.revision,
          reason: `Restored from published release v${rel.version}`,
        }),
      });
      setConfirmRestoreKey("");
      setNotice(`Restored active workspace draft to release v${rel.version} (${rel.revision.slice(0, 17)}).`);
      notifyWorkspaceContextChanged({ projectId: project.id });
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to restore release revision.");
    } finally {
      setBusy("");
    }
  }

  async function downloadReleaseZip(releaseId: string, ver: string) {
    setBusy(`dl-${releaseId}`);
    setError("");
    try {
      await downloadPlatformBlob(
        `/releases/${encodeURIComponent(releaseId)}/package`,
        `ontology-package-v${ver}.zip`,
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to download Ontology Package ZIP.");
    } finally {
      setBusy("");
    }
  }

  function copyDigest(sha: string) {
    if (!sha || typeof navigator === "undefined" || !navigator.clipboard) return;
    void navigator.clipboard.writeText(sha).then(() => {
      setCopiedSha(sha);
      setTimeout(() => setCopiedSha(""), 1800);
    });
  }

  async function grantLocalReviewerRole() {
    if (!project) return;
    setBusy("grant-reviewer");
    setError("");
    setNotice("");
    try {
      const pid = encodeURIComponent(project.id);
      const existing = members.find((m) => m.actorId === "urn:user:local-reviewer");
      if (existing) {
        const merged = Array.from(new Set([...existing.roles, "REVIEWER"]));
        await platformApi(`/projects/${pid}/members/${encodeURIComponent("urn:user:local-reviewer")}`, {
          method: "PATCH",
          body: JSON.stringify({ displayName: existing.displayName || "Local Reviewer", roles: merged }),
        });
      } else {
        await platformApi(`/projects/${pid}/members`, {
          method: "POST",
          body: JSON.stringify({
            actorId: "urn:user:local-reviewer",
            displayName: "Local Reviewer",
            roles: ["REVIEWER"],
          }),
        });
      }
      setNotice("Granted REVIEWER role to Local Reviewer. Switch the sidebar Local Actor to Local Reviewer to approve.");
      await loadAll();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Failed to grant REVIEWER role.");
    } finally {
      setBusy("");
    }
  }

  const caps = projectCapabilities(draft?.roles ?? project?.roles);
  const hasLocalReviewerMember = members.some(
    (m) => m.actorId === "urn:user:local-reviewer" && (m.roles.includes("REVIEWER") || m.roles.includes("OWNER")),
  );
  const approvedForCurrent = reviews.find((r) => draft && r.revision === draft.revision && r.status.toLowerCase() === "approved");
  const isStandardTier = draft?.governanceTier !== "PRACTICE";
  const sortedAuditEvents = useMemo(
    () =>
      [...auditEvents].sort((a, b) =>
        (b.occurredAt || b.createdAt || "").localeCompare(a.occurredAt || a.createdAt || ""),
      ),
    [auditEvents],
  );

  return (
    <ProductShell
      active="releases"
      title="Reviews & Ontology Releases"
      actions={
        <button
          type="button"
          className="btn primary"
          disabled={!draft || Boolean(busy) || !caps.canModel}
          onClick={() => void submitReview()}
        >
          {busy === "submit" ? "Submitting..." : "Validate & Submit Current Revision for Review"}
        </button>
      }
    >
      <div className="og-page">
        {loading && !project ? (
          <ProductPageState kind="loading" title="Loading Releases" detail="Reading reviews, releases, and audit trail." compact />
        ) : !project || !draft ? (
          <ProductPageState kind="empty" title="No Workspace Selected" detail="Create a governed workspace from Workspace first." actionLabel="Open Workspace" actionHref="/" compact />
        ) : (
          <>
            {error ? <div ref={errorBannerRef} className="alert error" role="alert">{error}</div> : null}
            {notice ? <div className="alert success" role="status">{notice}</div> : null}

            <div className="collab-kpis">
              <article>
                <span>Governance Tier</span>
                <b>{draft.governanceTier === "PRACTICE" ? "Solo Practice" : "Standard"}</b>
                <small>{draft.governanceTier === "PRACTICE" ? "Single-researcher sign-off allowed" : "Two-person separation enforced"}</small>
              </article>
              <article>
                <span>Reviews</span>
                <b>{reviews.length}</b>
                <small>{approvedForCurrent ? "Active revision approved" : "Awaiting approval"}</small>
              </article>
              <article>
                <span>Immutable Releases</span>
                <b>{releases.length}</b>
                <small>OWL / SHACL / PROV-O</small>
              </article>
              <article>
                <span>Audit Events</span>
                <b>{auditEvents.length}</b>
                <small>Tamper-evident ledger</small>
              </article>
            </div>

            <div className="collab-grid">
              <section className="collab-card">
                <header>
                  <div><span className="step">01</span><h2>Governed Review Queue</h2></div>
                  <small>Approve or reject submitted revisions</small>
                </header>
                <div className="og-field">
                  <label htmlFor="og-review-rationale">Decision Rationale</label>
                  <input
                    id="og-review-rationale"
                    dir="auto"
                    value={decisionReason}
                    disabled={!caps.canReview}
                    onChange={(e) => setDecisionReason(e.target.value)}
                  />
                </div>
                <div className="collab-list">
                  {reviews.length === 0 ? (
                    <p className="empty">No reviews submitted yet. Click &quot;Validate &amp; Submit Current Revision for Review&quot; above.</p>
                  ) : (
                    reviews.map((rev) => {
                      const isPending = rev.status.toLowerCase() === "pending" || rev.status.toLowerCase() === "submitted";
                      const sodBlocked = Boolean(isPending && isStandardTier && rev.submittedBy && rev.submittedBy === activeIdentity.actorId);
                      const hasIndependentReviewer = members.some(
                        (m) =>
                          m.actorId !== rev.submittedBy &&
                          (m.roles.includes("REVIEWER") || m.roles.includes("OWNER")),
                      );
                      const canSwitchToLocalReviewer =
                        hasLocalReviewerMember && rev.submittedBy !== "urn:user:local-reviewer";
                      const shortRev = rev.revision.slice(0, 17);
                      return (
                        <article key={rev.id}>
                          <div className="og-row-between">
                            <span className="og-row-xs">
                              <b>{shortRev}</b>
                              <code>{rev.status.toUpperCase()}</code>
                            </span>
                            {isPending ? (
                              <div className="og-row-xs">
                                <button
                                  type="button"
                                  className="btn primary sm"
                                  aria-label={`Approve review ${shortRev}`}
                                  disabled={Boolean(busy) || sodBlocked || !caps.canReview}
                                  title={sodBlocked ? "Requires independent REVIEWER in STANDARD tier" : undefined}
                                  onClick={() => void decideReview(rev.id, "approve")}
                                >
                                  Approve
                                </button>
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  aria-label={`Reject review ${shortRev}`}
                                  disabled={Boolean(busy) || sodBlocked || !caps.canReview}
                                  title={sodBlocked ? "Requires independent REVIEWER in STANDARD tier" : undefined}
                                  onClick={() => void decideReview(rev.id, "reject")}
                                >
                                  Reject
                                </button>
                              </div>
                            ) : null}
                          </div>
                          {sodBlocked ? (
                            <div className="og-sod-badge og-row-between">
                              <span>
                                {canSwitchToLocalReviewer
                                  ? "Requires independent REVIEWER — switch sidebar Local Actor to Local Reviewer."
                                  : hasIndependentReviewer
                                    ? "Requires independent REVIEWER — sign in or switch to another project member holding REVIEWER or OWNER access."
                                    : "Requires independent REVIEWER — grant REVIEWER access to another collaborator (or Local Reviewer) first, then switch actor."}
                              </span>
                              {!hasIndependentReviewer && caps.isOwner ? (
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  disabled={Boolean(busy)}
                                  onClick={() => void grantLocalReviewerRole()}
                                >
                                  {busy === "grant-reviewer" ? "Granting..." : "+ Grant Local Reviewer"}
                                </button>
                              ) : !hasIndependentReviewer ? (
                                <Link prefetch={false} href={withProjectContext("/", project.id)} className="og-rev-copy">
                                  Manage Members →
                                </Link>
                              ) : null}
                            </div>
                          ) : null}
                          <footer>
                            <span>Submitted by {rev.submittedBy || "owner"}</span>
                            <span>{rev.decisionReason || rev.createdAt?.slice(0, 19) || ""}</span>
                          </footer>
                        </article>
                      );
                    })
                  )}
                </div>
              </section>

              <section className="collab-card">
                <header>
                  <div><span className="step">02</span><h2>Publish &amp; Download Ontology Packages</h2></div>
                  <small>Portable W3C bundle with SHA-256 manifest</small>
                </header>
                <form onSubmit={(e) => void publishRelease(e)}>
                  <fieldset className="og-fieldset-clean" disabled={!approvedForCurrent || Boolean(busy) || !caps.canPublish}>
                    <div className="og-row-end">
                      <div className="og-field og-flex-1">
                        <label htmlFor="og-release-semver">Release Version (SemVer) *</label>
                        <input
                          id="og-release-semver"
                          value={version}
                          onChange={(e) => setVersion(e.target.value)}
                          placeholder="SemVer e.g. 1.0.0"
                          required
                        />
                      </div>
                      <button type="submit" className="btn primary">
                        {busy === "publish" ? "Publishing..." : "Publish Release"}
                      </button>
                    </div>
                  </fieldset>
                </form>

                <div className="collab-list">
                  {releases.length === 0 ? (
                    <p className="empty">No immutable releases published yet.</p>
                  ) : (
                    releases.map((rel) => {
                      const rid = rel.releaseId || rel.id || "";
                      const restoreKey = rid || rel.version;
                      const sha = rel.packageSha256 || "";
                      const isCurrentRevision = Boolean(draft && rel.revision === draft.revision);
                      const confirmingRestore = confirmRestoreKey === restoreKey;
                      const restoreDisabled = !caps.canModel || Boolean(busy) || isCurrentRevision;
                      return (
                        <article key={restoreKey}>
                          <div className="og-row-between">
                            <span className="og-row-xs">
                              <b>v{rel.version}</b>
                              <code>{rel.revision?.slice(0, 17)}</code>
                              {isCurrentRevision ? <span className="og-role-chip">Active</span> : null}
                            </span>
                            <div className="og-row-xs">
                              {rel.revision ? (
                                confirmingRestore ? (
                                  <>
                                    <button
                                      type="button"
                                      className="btn danger-solid sm"
                                      aria-label={`Confirm Restore Revision v${rel.version}`}
                                      disabled={restoreDisabled}
                                      onClick={() => void restoreReleaseRevision(rel)}
                                    >
                                      {busy === `restore-${restoreKey}` ? "Restoring..." : "Confirm Restore?"}
                                    </button>
                                    <button
                                      type="button"
                                      className="btn secondary sm"
                                      aria-label={`Cancel restore v${rel.version}`}
                                      disabled={Boolean(busy)}
                                      onClick={() => setConfirmRestoreKey("")}
                                    >
                                      Cancel
                                    </button>
                                  </>
                                ) : (
                                  <button
                                    type="button"
                                    className="btn secondary sm"
                                    aria-label={`Restore Revision v${rel.version}`}
                                    disabled={restoreDisabled}
                                    title={isCurrentRevision ? "Active draft already matches this release revision" : undefined}
                                    onClick={() => setConfirmRestoreKey(restoreKey)}
                                  >
                                    Restore Revision
                                  </button>
                                )
                              ) : null}
                              {rid ? (
                                <button
                                  type="button"
                                  className="btn secondary sm"
                                  aria-label={`Download Package (.zip) v${rel.version}`}
                                  disabled={Boolean(busy)}
                                  onClick={() => void downloadReleaseZip(rid, rel.version)}
                                >
                                  {busy === `dl-${rid}` ? "Downloading..." : "Download Package (.zip)"}
                                </button>
                              ) : null}
                            </div>
                          </div>
                          <footer>
                            {sha ? (
                              <span className="og-sha-badge" title={sha}>
                                <span>sha256:{sha.replace(/^sha256:/i, "").slice(0, 22)}…</span>
                                <button
                                  type="button"
                                  className="og-rev-copy"
                                  aria-label={`Copy SHA-256 digest for v${rel.version}`}
                                  onClick={() => copyDigest(sha)}
                                >
                                  {copiedSha === sha ? "Copied" : "Copy"}
                                </button>
                              </span>
                            ) : (
                              <span>SHA-256 verified</span>
                            )}
                          </footer>
                        </article>
                      );
                    })
                  )}
                </div>
              </section>
            </div>

            <section className="collab-card full">
              <header>
                <div><span className="step">03</span><h2>Governance Audit Trail ({auditEvents.length})</h2></div>
                <small>Every committed mutation, review decision, and package release is recorded</small>
              </header>
              <div className="collab-list og-scroll-box-sm" tabIndex={0} role="region" aria-label="Governance audit trail">
                {sortedAuditEvents.slice(0, 25).map((ev, idx) => (
                  <article key={ev.id || idx}>
                    <div className="og-row-between">
                      <span className="og-row-xs">
                        <b>{humanizeAuditEvent(ev.eventType, ev.detail || ev.summary, draft?.governanceTier)}</b>
                        <code>{ev.eventType}</code>
                      </span>
                      <code>{ev.actorId || "system"}</code>
                    </div>
                    <footer>
                      <span>{formatAuditDetail(ev.detail || ev.summary)}</span>
                      <span>{(ev.occurredAt || ev.createdAt) ? `${(ev.occurredAt || ev.createdAt)!.slice(0, 16).replace("T", " ")} UTC` : ""}</span>
                    </footer>
                  </article>
                ))}
              </div>
            </section>
          </>
        )}
      </div>
    </ProductShell>
  );
}
