// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { FormEvent, KeyboardEvent, useCallback, useEffect, useRef, useState } from "react";
import {
  compactIri,
  humanizeAuditEvent,
  localizedDiagnostic,
  parsePlatformErrorResponse,
  platformFetch,
  withProjectContext,
} from "../lib/platform-api";
import { ACTIVE_PROJECT_KEY } from "../lib/workspace-context";

type DemoAuthStatus = {
  enabled: boolean;
  authenticated: boolean;
  usernameHint: string | null;
  credentialHint: string | null;
  currentUsername: string | null;
  displayName: string | null;
};

type PlatformAuthStatus = {
  identityMode: string;
  bootstrapAvailable: boolean;
  passwordLoginAvailable: boolean;
  oidcAvailable: boolean;
};

type OrgRole = "ORGANIZATION_ADMIN" | "SECURITY_AUDITOR" | "MEMBER";

type IdentityProfile = {
  id: string;
  email: string;
  displayName: string;
  status: string;
  authSource: string;
  organizationId: string;
  organizationName: string;
  tenantId: string;
  organizationRoles: OrgRole[];
};

type SessionView = {
  id: string;
  createdAt?: string | null;
  lastSeenAt?: string | null;
  expiresAt?: string | null;
  revokedAt?: string | null;
  ipAddress?: string | null;
  userAgent?: string | null;
};

type OrganizationMember = {
  id: string;
  email: string;
  displayName: string;
  status: "ACTIVE" | "SUSPENDED";
  authSource?: string;
  roles: OrgRole[];
  lastLoginAt?: string | null;
  joinedAt?: string | null;
};

type InvitationView = {
  id: string;
  email: string;
  displayName: string;
  roles: OrgRole[];
  status: string;
  invitedBy?: string | null;
  createdAt?: string | null;
  expiresAt?: string | null;
  acceptedAt?: string | null;
  revokedAt?: string | null;
};

type InvitationResult = {
  id: string;
  token: string;
  expiresAt?: string | null;
};

type IdentityAuditEvent = {
  id: string;
  eventType: string;
  actorId?: string | null;
  subjectId?: string | null;
  outcome: string;
  detail?: string | null;
  occurredAt?: string | null;
};

type OrgTab = "SESSIONS" | "MEMBERS" | "INVITATIONS" | "AUDIT";

function sanitizeRelativePath(raw?: string | null): string {
  const candidate = (raw || "").trim();
  if (!candidate || !candidate.startsWith("/") || candidate.startsWith("//") || /[\x00-\x1f\\]/.test(candidate)) {
    return "";
  }
  return candidate;
}

function resolveReturnPath(): string {
  if (typeof window === "undefined") return "/";
  const params = new URLSearchParams(window.location.search);
  const explicitTarget =
    sanitizeRelativePath(params.get("returnTo")) ||
    sanitizeRelativePath(params.get("next"));
  const urlProject = params.get("project") || "";
  let storedProject = "";
  try {
    storedProject = window.localStorage.getItem(ACTIVE_PROJECT_KEY) || "";
  } catch {
    storedProject = "";
  }
  const effectiveProject = urlProject || storedProject;
  const baseTarget = explicitTarget || "/";
  if (!effectiveProject) return baseTarget;
  try {
    const parsed = new URL(baseTarget, "http://ontology-studio.local");
    if (!parsed.searchParams.get("project")) {
      return withProjectContext(baseTarget, effectiveProject);
    }
  } catch {
    return baseTarget;
  }
  return baseTarget;
}

function formatUtc(iso?: string | null): string {
  if (!iso) return "—";
  return `${iso.slice(0, 16).replace("T", " ")} UTC`;
}

export default function LoginPage() {
  const [demoStatus, setDemoStatus] = useState<DemoAuthStatus | null>(null);
  const [platformStatus, setPlatformStatus] = useState<PlatformAuthStatus | null>(null);
  const [profile, setProfile] = useState<IdentityProfile | null>(null);
  const [returnHref, setReturnHref] = useState("/");
  const [mode, setMode] = useState<"login" | "bootstrap">("login");
  const [usernameOrEmail, setUsernameOrEmail] = useState("");
  const [password, setPassword] = useState("");
  const [displayName, setDisplayName] = useState("Ontology Administrator");
  const [orgName, setOrgName] = useState("OntoGate Research Lab");
  const [orgSlug, setOrgSlug] = useState("ontogate-lab");
  const [busy, setBusy] = useState(false);
  const [orgBusy, setOrgBusy] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  // Authenticated Organization Identity, Sessions & Security Audit state
  const [orgPanelOpen, setOrgPanelOpen] = useState(false);
  const [orgTab, setOrgTab] = useState<OrgTab>("SESSIONS");
  const [confirmOrgAction, setConfirmOrgAction] = useState("");
  const orgTabRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const [sessions, setSessions] = useState<SessionView[]>([]);
  const [members, setMembers] = useState<OrganizationMember[]>([]);
  const [invitations, setInvitations] = useState<InvitationView[]>([]);
  const [auditEvents, setAuditEvents] = useState<IdentityAuditEvent[]>([]);
  const [inviteEmail, setInviteEmail] = useState("");
  const [inviteDisplayName, setInviteDisplayName] = useState("");
  const [inviteRole, setInviteRole] = useState<OrgRole>("MEMBER");
  const [issuedToken, setIssuedToken] = useState<InvitationResult | null>(null);
  const [copiedToken, setCopiedToken] = useState(false);
  const [acceptInviteOpen, setAcceptInviteOpen] = useState(false);
  const [acceptToken, setAcceptToken] = useState("");
  const [acceptDisplayName, setAcceptDisplayName] = useState("");
  const [acceptPassword, setAcceptPassword] = useState("");

  const loadOrgSecurityData = useCallback(async (me: IdentityProfile | null) => {
    if (!me) {
      setSessions([]);
      setMembers([]);
      setInvitations([]);
      setAuditEvents([]);
      return;
    }
    const roles = me.organizationRoles ?? [];
    const canReadOrg = roles.includes("ORGANIZATION_ADMIN") || roles.includes("SECURITY_AUDITOR");
    const [sessRes, memRes, invRes, audRes] = await Promise.all([
      platformFetch("/auth/sessions", { cache: "no-store" })
        .then(async (r) => (r.ok ? ((await r.json().catch(() => [])) as SessionView[]) : []))
        .catch(() => [] as SessionView[]),
      canReadOrg
        ? platformFetch("/auth/organization/members", { cache: "no-store" })
            .then(async (r) => (r.ok ? ((await r.json().catch(() => [])) as OrganizationMember[]) : []))
            .catch(() => [] as OrganizationMember[])
        : Promise.resolve([] as OrganizationMember[]),
      canReadOrg
        ? platformFetch("/auth/organization/invitations", { cache: "no-store" })
            .then(async (r) => (r.ok ? ((await r.json().catch(() => [])) as InvitationView[]) : []))
            .catch(() => [] as InvitationView[])
        : Promise.resolve([] as InvitationView[]),
      canReadOrg
        ? platformFetch("/auth/organization/audit-events?limit=50", { cache: "no-store" })
            .then(async (r) => (r.ok ? ((await r.json().catch(() => [])) as IdentityAuditEvent[]) : []))
            .catch(() => [] as IdentityAuditEvent[])
        : Promise.resolve([] as IdentityAuditEvent[]),
    ]);
    setSessions(Array.isArray(sessRes) ? sessRes : []);
    setMembers(Array.isArray(memRes) ? memRes : []);
    setInvitations(Array.isArray(invRes) ? invRes : []);
    setAuditEvents(Array.isArray(audRes) ? audRes : []);
  }, []);

  useEffect(() => {
    let active = true;
    void (async () => {
      const targetHref = resolveReturnPath();
      try {
        const [demoRes, platRes] = await Promise.all([
          fetch("/api/demo-auth/status", { cache: "no-store" }).catch(() => null),
          fetch("/api/platform/auth/status", { cache: "no-store" }).catch(() => null),
        ]);
        if (!active) return;
        setReturnHref(targetHref);
        if (demoRes?.ok) {
          const d = (await demoRes.json()) as DemoAuthStatus;
          setDemoStatus(d);
          if (d.enabled && d.usernameHint) setUsernameOrEmail(d.usernameHint);
        }
        let nextPlatformStatus: PlatformAuthStatus | null = null;
        if (platRes?.ok) {
          nextPlatformStatus = (await platRes.json()) as PlatformAuthStatus;
          setPlatformStatus(nextPlatformStatus);
          if (nextPlatformStatus.bootstrapAvailable) setMode("bootstrap");
        }
        const supportsSessionProfile =
          nextPlatformStatus &&
          nextPlatformStatus.identityMode !== "LOCAL" &&
          nextPlatformStatus.identityMode !== "LOCAL_DEV" &&
          !nextPlatformStatus.bootstrapAvailable;
        if (supportsSessionProfile) {
          const meRes = await platformFetch("/auth/me", { cache: "no-store" }).catch(() => null);
          if (!active) return;
          if (meRes?.ok) {
            const me = (await meRes.json().catch(() => null)) as IdentityProfile | null;
            if (me?.id) {
              setProfile(me);
              if (nextPlatformStatus?.identityMode === "SESSION") {
                setOrgPanelOpen(true);
              }
              await loadOrgSecurityData(me);
            }
          }
        }
      } catch {
        // Keep form interactive even if status probe fails
      }
    })();
    return () => {
      active = false;
    };
  }, [loadOrgSecurityData]);

  async function handleSubmit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError("");
    setNotice("");
    const destination = resolveReturnPath();
    try {
      if (demoStatus?.enabled) {
        const res = await fetch("/api/demo-auth/login", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ username: usernameOrEmail.trim(), password }),
        });
        if (!res.ok) {
          const body = (await res.json().catch(() => ({}))) as { detail?: string };
          throw new Error(localizedDiagnostic(body.detail || "Invalid credentials", undefined, res.status));
        }
        window.location.assign(destination);
        return;
      }

      if (mode === "bootstrap") {
        const res = await fetch("/api/platform/auth/bootstrap", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            organizationName: orgName.trim(),
            organizationSlug: orgSlug.trim().toLowerCase(),
            displayName: displayName.trim(),
            email: usernameOrEmail.trim(),
            password,
          }),
        });
        if (!res.ok) {
          const body = (await res.json().catch(() => ({}))) as { detail?: string };
          throw new Error(localizedDiagnostic(body.detail || "Bootstrap failed", undefined, res.status));
        }
        window.location.assign(destination);
        return;
      }

      const res = await fetch("/api/platform/auth/login", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ email: usernameOrEmail.trim(), password }),
      });
      if (!res.ok) {
        const body = (await res.json().catch(() => ({}))) as { detail?: string };
        throw new Error(localizedDiagnostic(body.detail || "Sign-in failed", undefined, res.status));
      }
      window.location.assign(destination);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Authentication failed");
    } finally {
      setBusy(false);
    }
  }

  async function handleAcceptInvitation(event: FormEvent) {
    event.preventDefault();
    if (!acceptToken.trim() || !acceptDisplayName.trim() || !acceptPassword) return;
    setBusy(true);
    setError("");
    setNotice("");
    const destination = resolveReturnPath();
    try {
      const res = await fetch("/api/platform/auth/invitations/accept", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({
          token: acceptToken.trim(),
          displayName: acceptDisplayName.trim(),
          password: acceptPassword,
        }),
      });
      if (!res.ok) {
        const body = (await res.json().catch(() => ({}))) as { detail?: string; title?: string };
        throw new Error(localizedDiagnostic(body.detail || body.title || "Invitation acceptance failed", undefined, res.status));
      }
      window.location.assign(destination);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to accept workspace invitation.");
    } finally {
      setBusy(false);
    }
  }

  async function handleLogout() {
    setBusy(true);
    setError("");
    try {
      if (demoStatus?.enabled) {
        await fetch("/api/demo-auth/logout", { method: "POST" });
      } else {
        await fetch("/api/platform/auth/logout", { method: "POST" });
      }
      setProfile(null);
      setSessions([]);
      setMembers([]);
      setInvitations([]);
      setAuditEvents([]);
      setIssuedToken(null);
      setOrgPanelOpen(false);
      setNotice("Session signed out.");
    } catch {
      setError("Unable to complete sign-out.");
    } finally {
      setBusy(false);
    }
  }

  async function revokeSession(sessionId: string) {
    setOrgBusy(`sess-${sessionId}`);
    setError("");
    setNotice("");
    try {
      const res = await platformFetch(`/auth/sessions/${encodeURIComponent(sessionId)}`, {
        method: "DELETE",
      });
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "Failed to revoke session"));
      setNotice(`Revoked session ${compactIri(sessionId)}.`);
      await loadOrgSecurityData(profile);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to revoke session.");
    } finally {
      setOrgBusy("");
    }
  }

  async function updateMember(member: OrganizationMember, nextStatus: "ACTIVE" | "SUSPENDED", nextRoles: OrgRole[]) {
    setOrgBusy(`mem-${member.id}`);
    setError("");
    setNotice("");
    try {
      const res = await platformFetch(`/auth/organization/members/${encodeURIComponent(member.id)}`, {
        method: "PATCH",
        body: JSON.stringify({ status: nextStatus, roles: nextRoles }),
      });
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "Failed to update organization member"));
      setNotice(`Updated ${member.displayName} (${nextStatus} · ${nextRoles.join(", ")}).`);
      await loadOrgSecurityData(profile);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to update organization member.");
    } finally {
      setOrgBusy("");
    }
  }

  async function createInvitation(event: FormEvent) {
    event.preventDefault();
    if (!inviteEmail.trim() || !inviteDisplayName.trim()) return;
    setOrgBusy("invite-create");
    setError("");
    setNotice("");
    setIssuedToken(null);
    try {
      const res = await platformFetch("/auth/organization/invitations", {
        method: "POST",
        body: JSON.stringify({
          email: inviteEmail.trim(),
          displayName: inviteDisplayName.trim(),
          roles: [inviteRole],
        }),
      });
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "Failed to create invitation"));
      const created = (await res.json()) as InvitationResult;
      setIssuedToken(created);
      setInviteEmail("");
      setInviteDisplayName("");
      setNotice(`Issued invitation for ${inviteEmail.trim()}. Share the one-time token securely.`);
      await loadOrgSecurityData(profile);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to create invitation.");
    } finally {
      setOrgBusy("");
    }
  }

  async function revokeInvitation(invitationId: string) {
    setOrgBusy(`inv-${invitationId}`);
    setError("");
    setNotice("");
    try {
      const res = await platformFetch(`/auth/organization/invitations/${encodeURIComponent(invitationId)}`, {
        method: "DELETE",
      });
      if (!res.ok) throw new Error(await parsePlatformErrorResponse(res, "Failed to revoke invitation"));
      setNotice(`Revoked invitation ${compactIri(invitationId)}.`);
      await loadOrgSecurityData(profile);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to revoke invitation.");
    } finally {
      setOrgBusy("");
    }
  }

  function copyInviteToken(token: string) {
    if (!token || typeof navigator === "undefined" || !navigator.clipboard) return;
    void navigator.clipboard.writeText(token).then(() => {
      setCopiedToken(true);
      setTimeout(() => setCopiedToken(false), 1800);
    });
  }

  const isDemo = Boolean(demoStatus?.enabled);
  const isSessionMode = platformStatus?.identityMode === "SESSION";
  const isLocalMode = !isDemo && platformStatus?.identityMode === "LOCAL";
  const orgRoles = profile?.organizationRoles ?? [];
  const isOrgAdmin = orgRoles.includes("ORGANIZATION_ADMIN");
  const canReadOrgSecurity = isOrgAdmin || orgRoles.includes("SECURITY_AUDITOR");

  return (
    <div className="product-shell og-login-shell">
      <nav className="og-skip-nav" aria-label="Skip navigation">
        <a href="#og-login-main" className="og-skip-link">
          Skip to main content
        </a>
      </nav>
      <main
        id="og-login-main"
        tabIndex={-1}
        className={`collab-card og-login-card${profile && orgPanelOpen ? " og-login-card-wide" : ""}`}
      >
        <header>
          <div>
            <span className="og-brand-badge" aria-hidden="true">
              OG
            </span>
            <div className="og-stack-xs">
              <h1 className="og-topbar-title">OntoGate Authentication</h1>
              <p className="og-text-xs og-muted">
                {isDemo
                  ? "Protected Demo Session"
                  : isSessionMode
                    ? "Governed Organization Session (HttpOnly · SameSite=Strict)"
                    : `Active Identity Mode: ${platformStatus?.identityMode || "LOCAL"}`}
              </p>
            </div>
          </div>
          {profile ? (
            <span className="og-role-chip" title={profile.id}>
              {profile.displayName}
            </span>
          ) : null}
        </header>

        {error ? (
          <div className="alert error" role="alert">
            <span>{error}</span>
          </div>
        ) : null}

        {notice ? (
          <div className="alert success" role="status">
            <span>{notice}</span>
          </div>
        ) : null}

        {isLocalMode ? (
          <div className="og-stack-md">
            <p className="og-text-base og-secondary-ink">
              This local evaluation stack is running in <code>LOCAL</code> persona mode. Use the <strong>Local Actor</strong> switcher in the left navigation rail to evaluate role-based permissions (<code>OWNER</code>, <code>MODELER</code>, <code>REVIEWER</code>, <code>VIEWER</code>), or start <code>ontogate-api</code> with <code>ONTOLOGY_IDENTITY_MODE=SESSION</code> for password-backed organization sessions.
            </p>
            <div className="og-row-wrap">
              <Link prefetch={false} href={returnHref} className="btn primary">
                Return to Workbench →
              </Link>
            </div>
          </div>
        ) : (
          <form onSubmit={handleSubmit} className="og-stack-md">
            {isSessionMode && platformStatus?.bootstrapAvailable ? (
              <div className="og-segmented" role="group" aria-label="Session authentication action">
                <button
                  type="button"
                  className={mode === "bootstrap" ? "active" : ""}
                  aria-pressed={mode === "bootstrap"}
                  onClick={() => setMode("bootstrap")}
                >
                  Initialize Organization
                </button>
                <button
                  type="button"
                  className={mode === "login" ? "active" : ""}
                  aria-pressed={mode === "login"}
                  onClick={() => setMode("login")}
                >
                  Sign In
                </button>
              </div>
            ) : null}

            {isDemo && demoStatus?.credentialHint ? (
              <div className="alert warning">
                <span>Demo credential hint: <code>{demoStatus.credentialHint}</code></span>
              </div>
            ) : null}

            {!isDemo && mode === "bootstrap" ? (
              <>
                <div className="og-field">
                  <label htmlFor="og-login-org-name">Organization Name</label>
                  <input
                    id="og-login-org-name"
                    dir="auto"
                    value={orgName}
                    onChange={(e) => setOrgName(e.target.value)}
                    autoComplete="organization"
                    required
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="og-login-org-slug">Organization Slug</label>
                  <input
                    id="og-login-org-slug"
                    className="og-mono-editor"
                    value={orgSlug}
                    onChange={(e) => setOrgSlug(e.target.value)}
                    pattern="^[a-z][a-z0-9-]{1,62}$"
                    required
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="og-login-display-name">Administrator Display Name</label>
                  <input
                    id="og-login-display-name"
                    dir="auto"
                    value={displayName}
                    onChange={(e) => setDisplayName(e.target.value)}
                    autoComplete="name"
                    required
                  />
                </div>
              </>
            ) : null}

            <div className="og-field">
              <label htmlFor="og-login-identity">{isDemo ? "Username" : "Email Address"}</label>
              <input
                id="og-login-identity"
                type={isDemo ? "text" : "email"}
                value={usernameOrEmail}
                onChange={(e) => setUsernameOrEmail(e.target.value)}
                autoComplete={isDemo ? "username" : "email"}
                placeholder={isDemo ? "admin" : "maintainer@example.org"}
                required
              />
            </div>

            <div className="og-field">
              <label htmlFor="og-login-password">Password</label>
              {!isDemo && mode === "bootstrap" ? (
                <small id="og-password-hint" className="og-muted">
                  Minimum 15 characters required for governed organization accounts.
                </small>
              ) : null}
              <input
                id="og-login-password"
                type="password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                aria-describedby={!isDemo && mode === "bootstrap" ? "og-password-hint" : undefined}
                autoComplete={!isDemo && mode === "bootstrap" ? "new-password" : "current-password"}
                minLength={!isDemo && mode === "bootstrap" ? 15 : 1}
                required
              />
            </div>

            <div className="og-row-between">
              <button type="submit" className="btn primary" disabled={busy}>
                {busy ? "Authenticating…" : mode === "bootstrap" && !isDemo ? "Bootstrap & Sign In" : "Sign In"}
              </button>
              <div className="og-row-wrap">
                <button type="button" className="btn secondary" disabled={busy} onClick={() => void handleLogout()}>
                  Sign Out
                </button>
                <Link prefetch={false} href={returnHref} className="btn secondary">
                  Return to Workbench →
                </Link>
              </div>
            </div>
          </form>
        )}

        {!isLocalMode && !isDemo ? (
          <section className="og-subpanel og-stack-sm">
            <div className="og-row-between">
              <span className="og-strong-label">Accept Workspace Invitation</span>
              <button
                type="button"
                className="btn secondary sm"
                aria-expanded={acceptInviteOpen}
                onClick={() => setAcceptInviteOpen((prev) => !prev)}
              >
                {acceptInviteOpen ? "Hide Form" : "Have an Invite Token?"}
              </button>
            </div>
            {acceptInviteOpen ? (
              <form onSubmit={(e) => void handleAcceptInvitation(e)} className="og-stack-sm">
                <div className="og-field">
                  <label htmlFor="og-accept-invite-token">One-Time Invitation Token *</label>
                  <input
                    id="og-accept-invite-token"
                    className="og-mono-editor"
                    value={acceptToken}
                    onChange={(e) => setAcceptToken(e.target.value)}
                    placeholder="Paste invitation token"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    required
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="og-accept-invite-name">Display Name *</label>
                  <input
                    id="og-accept-invite-name"
                    dir="auto"
                    value={acceptDisplayName}
                    onChange={(e) => setAcceptDisplayName(e.target.value)}
                    autoComplete="name"
                    placeholder="e.g. Dr. Ada Lovelace"
                    required
                  />
                </div>
                <div className="og-field">
                  <label htmlFor="og-accept-invite-password">New Password *</label>
                  <small id="og-accept-password-hint" className="og-muted">
                    Minimum 15 characters required for governed organization accounts.
                  </small>
                  <input
                    id="og-accept-invite-password"
                    type="password"
                    value={acceptPassword}
                    onChange={(e) => setAcceptPassword(e.target.value)}
                    aria-describedby="og-accept-password-hint"
                    autoComplete="new-password"
                    minLength={15}
                    required
                  />
                </div>
                <div>
                  <button type="submit" className="btn primary sm" disabled={busy}>
                    {busy ? "Accepting…" : "Accept Invitation & Sign In"}
                  </button>
                </div>
              </form>
            ) : null}
          </section>
        ) : null}

        {profile ? (
          <section className="og-subpanel og-stack-md" aria-label="Organization Identity, Sessions & Security Audit">
            <div className="og-row-between">
              <div className="og-stack-xs">
                <span className="og-strong-label">Organization Identity, Sessions &amp; Security Audit</span>
                <span className="og-text-xs og-muted">
                  {profile.organizationName || compactIri(profile.organizationId)} ·{" "}
                  {orgRoles.length > 0 ? orgRoles.join(", ") : `${profile.authSource} actor`}
                </span>
              </div>
              <div className="og-row-xs">
                {orgPanelOpen ? (
                  <button
                    type="button"
                    className="btn secondary sm"
                    disabled={Boolean(orgBusy)}
                    onClick={() => void loadOrgSecurityData(profile)}
                  >
                    Refresh
                  </button>
                ) : null}
                <button
                  type="button"
                  className="btn secondary sm"
                  aria-expanded={orgPanelOpen}
                  onClick={() => setOrgPanelOpen((prev) => !prev)}
                >
                  {orgPanelOpen ? "Hide Admin Panel" : "Manage Sessions & Org"}
                </button>
              </div>
            </div>

            {orgPanelOpen ? (
              <div className="og-stack-md">
                {(() => {
                  const orgTabs: Array<{ id: OrgTab; label: string }> = [
                    { id: "SESSIONS", label: `Sessions (${sessions.length})` },
                    { id: "MEMBERS", label: `Members (${members.length})` },
                    { id: "INVITATIONS", label: `Invitations (${invitations.length})` },
                    { id: "AUDIT", label: `Security Audit (${auditEvents.length})` },
                  ];
                  function handleOrgTabKeyDown(event: KeyboardEvent<HTMLButtonElement>, index: number) {
                    let next = -1;
                    if (event.key === "ArrowRight") next = (index + 1) % orgTabs.length;
                    else if (event.key === "ArrowLeft") next = (index - 1 + orgTabs.length) % orgTabs.length;
                    else if (event.key === "Home") next = 0;
                    else if (event.key === "End") next = orgTabs.length - 1;
                    if (next >= 0) {
                      event.preventDefault();
                      setConfirmOrgAction("");
                      setOrgTab(orgTabs[next].id);
                      orgTabRefs.current[next]?.focus();
                    }
                  }
                  return (
                    <div className="og-segmented" role="tablist" aria-label="Organization security sections">
                      {orgTabs.map((tab, idx) => {
                        const selected = orgTab === tab.id;
                        return (
                          <button
                            key={tab.id}
                            ref={(el) => {
                              orgTabRefs.current[idx] = el;
                            }}
                            id={`org-tab-${tab.id}`}
                            type="button"
                            role="tab"
                            aria-selected={selected}
                            aria-controls={selected ? `org-panel-${tab.id}` : undefined}
                            tabIndex={selected ? 0 : -1}
                            className={selected ? "active" : ""}
                            onClick={() => {
                              setConfirmOrgAction("");
                              setOrgTab(tab.id);
                            }}
                            onKeyDown={(event) => handleOrgTabKeyDown(event, idx)}
                          >
                            {tab.label}
                          </button>
                        );
                      })}
                    </div>
                  );
                })()}

                <div
                  id={`org-panel-${orgTab}`}
                  role="tabpanel"
                  aria-labelledby={`org-tab-${orgTab}`}
                >
                {orgTab === "SESSIONS" ? (
                  <div
                    className="collab-list og-scroll-box-sm"
                    tabIndex={0}
                    role="region"
                    aria-label="Active sessions"
                  >
                    {sessions.length === 0 ? (
                      <p className="empty">No active password-backed sessions recorded for this actor.</p>
                    ) : (
                      sessions.map((s) => {
                        const isRevoked = Boolean(s.revokedAt);
                        const actionKey = `revoke-sess:${s.id}`;
                        const confirming = confirmOrgAction === actionKey;
                        return (
                          <article key={s.id}>
                            <div className="og-row-between">
                              <span className="og-row-xs">
                                <b title={s.id}>{compactIri(s.id)}</b>
                                <span className={`og-metric-chip ${isRevoked ? "fail" : "pass"}`}>
                                  {isRevoked ? "REVOKED" : "ACTIVE"}
                                </span>
                              </span>
                              {!isRevoked ? (
                                <div className="og-row-xs">
                                  {confirming ? (
                                    <button
                                      type="button"
                                      className="btn secondary sm"
                                      disabled={Boolean(orgBusy)}
                                      onClick={() => setConfirmOrgAction("")}
                                    >
                                      Cancel
                                    </button>
                                  ) : null}
                                  <button
                                    type="button"
                                    className={`btn sm ${confirming ? "danger" : "secondary"}`}
                                    aria-label={confirming ? `Confirm revoke session ${compactIri(s.id)}` : `Revoke session ${compactIri(s.id)}`}
                                    disabled={Boolean(orgBusy)}
                                    onClick={() => {
                                      if (!confirming) {
                                        setConfirmOrgAction(actionKey);
                                        return;
                                      }
                                      setConfirmOrgAction("");
                                      void revokeSession(s.id);
                                    }}
                                  >
                                    {orgBusy === `sess-${s.id}` ? "Revoking..." : confirming ? "Confirm Revoke" : "Revoke"}
                                  </button>
                                </div>
                              ) : null}
                            </div>
                            <footer>
                              <span>
                                IP: {s.ipAddress || "—"} · Last seen: {formatUtc(s.lastSeenAt)}
                              </span>
                              <span>Expires: {formatUtc(s.expiresAt)}</span>
                            </footer>
                          </article>
                        );
                      })
                    )}
                  </div>
                ) : !canReadOrgSecurity ? (
                  <p className="empty">
                    Organization members, invitations, and security audit logs require{" "}
                    <code>ORGANIZATION_ADMIN</code> or <code>SECURITY_AUDITOR</code> privileges.
                  </p>
                ) : orgTab === "MEMBERS" ? (
                  <div
                    className="collab-list og-scroll-box-sm"
                    tabIndex={0}
                    role="region"
                    aria-label="Organization members"
                  >
                    {members.length === 0 ? (
                      <p className="empty">No organization members found.</p>
                    ) : (
                      members.map((m) => {
                        const isSelf = m.id === profile.id;
                        const primaryRole: OrgRole = m.roles.includes("ORGANIZATION_ADMIN")
                          ? "ORGANIZATION_ADMIN"
                          : m.roles.includes("SECURITY_AUDITOR")
                            ? "SECURITY_AUDITOR"
                            : "MEMBER";
                        const suspendKey = `suspend-mem:${m.id}`;
                        const confirmingSuspend = m.status === "ACTIVE" && confirmOrgAction === suspendKey;
                        return (
                          <article key={m.id}>
                            <div className="og-row-between">
                              <span className="og-row-xs">
                                <b>{m.displayName}</b>
                                <code>{m.email}</code>
                                <span className={`og-metric-chip ${m.status === "ACTIVE" ? "pass" : "fail"}`}>
                                  {m.status}
                                </span>
                              </span>
                              {isOrgAdmin && !isSelf ? (
                                <div className="og-row-xs">
                                  <label htmlFor={`org-role-${m.id}`} className="og-sr-only">
                                    Role for {m.displayName}
                                  </label>
                                  <select
                                    id={`org-role-${m.id}`}
                                    className="og-inline-select"
                                    value={primaryRole}
                                    disabled={Boolean(orgBusy)}
                                    onChange={(e) =>
                                      void updateMember(m, m.status, [e.target.value as OrgRole])
                                    }
                                  >
                                    <option value="MEMBER">MEMBER</option>
                                    <option value="SECURITY_AUDITOR">SECURITY_AUDITOR</option>
                                    <option value="ORGANIZATION_ADMIN">ORGANIZATION_ADMIN</option>
                                  </select>
                                  {confirmingSuspend ? (
                                    <button
                                      type="button"
                                      className="btn secondary sm"
                                      disabled={Boolean(orgBusy)}
                                      onClick={() => setConfirmOrgAction("")}
                                    >
                                      Cancel
                                    </button>
                                  ) : null}
                                  <button
                                    type="button"
                                    className={`btn sm ${confirmingSuspend ? "danger" : "secondary"}`}
                                    aria-label={
                                      m.status === "ACTIVE"
                                        ? confirmingSuspend
                                          ? `Confirm suspend ${m.displayName}`
                                          : `Suspend ${m.displayName}`
                                        : `Activate ${m.displayName}`
                                    }
                                    disabled={Boolean(orgBusy)}
                                    onClick={() => {
                                      if (m.status === "ACTIVE" && !confirmingSuspend) {
                                        setConfirmOrgAction(suspendKey);
                                        return;
                                      }
                                      setConfirmOrgAction("");
                                      void updateMember(
                                        m,
                                        m.status === "ACTIVE" ? "SUSPENDED" : "ACTIVE",
                                        m.roles.length > 0 ? m.roles : ["MEMBER"],
                                      );
                                    }}
                                  >
                                    {orgBusy === `mem-${m.id}`
                                      ? "Saving..."
                                      : m.status === "ACTIVE"
                                        ? confirmingSuspend
                                          ? "Confirm Suspend"
                                          : "Suspend"
                                        : "Activate"}
                                  </button>
                                </div>
                              ) : (
                                <span className="og-role-chip">{m.roles.join(", ") || "MEMBER"}</span>
                              )}
                            </div>
                            <footer>
                              <span>Joined: {formatUtc(m.joinedAt)}</span>
                              <span>Last login: {formatUtc(m.lastLoginAt)}</span>
                            </footer>
                          </article>
                        );
                      })
                    )}
                  </div>
                ) : orgTab === "INVITATIONS" ? (
                  <div className="og-stack-md">
                    {isOrgAdmin ? (
                      <form onSubmit={(e) => void createInvitation(e)} className="og-stack-sm">
                        <div className="og-grid-2">
                          <div className="og-field">
                            <label htmlFor="og-invite-email">Invitee Email *</label>
                            <input
                              id="og-invite-email"
                              type="email"
                              value={inviteEmail}
                              onChange={(e) => setInviteEmail(e.target.value)}
                              placeholder="researcher@example.org"
                              required
                            />
                          </div>
                          <div className="og-field">
                            <label htmlFor="og-invite-name">Display Name *</label>
                            <input
                              id="og-invite-name"
                              dir="auto"
                              value={inviteDisplayName}
                              onChange={(e) => setInviteDisplayName(e.target.value)}
                              placeholder="Dr. Ada Lovelace"
                              required
                            />
                          </div>
                        </div>
                        <div className="og-row-end">
                          <div className="og-field og-flex-1">
                            <label htmlFor="og-invite-role">Organization Role</label>
                            <select
                              id="og-invite-role"
                              value={inviteRole}
                              onChange={(e) => setInviteRole(e.target.value as OrgRole)}
                            >
                              <option value="MEMBER">MEMBER</option>
                              <option value="SECURITY_AUDITOR">SECURITY_AUDITOR</option>
                              <option value="ORGANIZATION_ADMIN">ORGANIZATION_ADMIN</option>
                            </select>
                          </div>
                          <button type="submit" className="btn secondary" disabled={Boolean(orgBusy)}>
                            {orgBusy === "invite-create" ? "Issuing..." : "Issue Invitation"}
                          </button>
                        </div>
                      </form>
                    ) : null}

                    {issuedToken ? (
                      <div className="og-callout og-callout-info" role="status">
                        <div className="og-row-between">
                          <strong>One-Time Invitation Token (expires {formatUtc(issuedToken.expiresAt)})</strong>
                          <button
                            type="button"
                            className="btn secondary sm"
                            onClick={() => copyInviteToken(issuedToken.token)}
                          >
                            {copiedToken ? "Copied ✓" : "Copy Token"}
                          </button>
                        </div>
                        <code className="og-iri-text">{issuedToken.token}</code>
                      </div>
                    ) : null}

                    <div
                      className="collab-list og-scroll-box-sm"
                      tabIndex={0}
                      role="region"
                      aria-label="Organization invitations"
                    >
                      {invitations.length === 0 ? (
                        <p className="empty">No organization invitations recorded.</p>
                      ) : (
                        invitations.map((inv) => {
                          const invKey = `revoke-inv:${inv.id}`;
                          const confirmingInv = confirmOrgAction === invKey;
                          return (
                            <article key={inv.id}>
                              <div className="og-row-between">
                                <span className="og-row-xs">
                                  <b>{inv.displayName}</b>
                                  <code>{inv.email}</code>
                                  <span
                                    className={`og-metric-chip ${
                                      inv.status === "ACTIVE"
                                        ? "pass"
                                        : inv.status === "ACCEPTED"
                                          ? ""
                                          : "fail"
                                    }`}
                                  >
                                    {inv.status}
                                  </span>
                                </span>
                                {isOrgAdmin && inv.status === "ACTIVE" ? (
                                  <div className="og-row-xs">
                                    {confirmingInv ? (
                                      <button
                                        type="button"
                                        className="btn secondary sm"
                                        disabled={Boolean(orgBusy)}
                                        onClick={() => setConfirmOrgAction("")}
                                      >
                                        Cancel
                                      </button>
                                    ) : null}
                                    <button
                                      type="button"
                                      className={`btn sm ${confirmingInv ? "danger" : "secondary"}`}
                                      aria-label={confirmingInv ? `Confirm revoke invitation for ${inv.email}` : `Revoke invitation for ${inv.email}`}
                                      disabled={Boolean(orgBusy)}
                                      onClick={() => {
                                        if (!confirmingInv) {
                                          setConfirmOrgAction(invKey);
                                          return;
                                        }
                                        setConfirmOrgAction("");
                                        void revokeInvitation(inv.id);
                                      }}
                                    >
                                      {orgBusy === `inv-${inv.id}` ? "Revoking..." : confirmingInv ? "Confirm Revoke" : "Revoke"}
                                    </button>
                                  </div>
                                ) : null}
                              </div>
                              <footer>
                                <span>Roles: {inv.roles.join(", ") || "MEMBER"}</span>
                                <span>Expires: {formatUtc(inv.expiresAt)}</span>
                              </footer>
                            </article>
                          );
                        })
                      )}
                    </div>
                  </div>
                ) : (
                  <div
                    className="collab-list og-scroll-box-sm"
                    tabIndex={0}
                    role="region"
                    aria-label="Organization security audit log"
                  >
                    {auditEvents.length === 0 ? (
                      <p className="empty">No organization security audit events recorded yet.</p>
                    ) : (
                      auditEvents.map((ev) => (
                        <article key={ev.id}>
                          <div className="og-row-between">
                            <span className="og-row-xs">
                              <b>{humanizeAuditEvent(ev.eventType)}</b>
                              <code>{ev.eventType}</code>
                            </span>
                            <span
                              className={`og-metric-chip ${
                                ev.outcome === "SUCCESS" ? "pass" : "fail"
                              }`}
                            >
                              {ev.outcome}
                            </span>
                          </div>
                          <footer>
                            <span>
                              {ev.detail || "—"}
                              {ev.actorId ? ` · by ${compactIri(ev.actorId)}` : ""}
                            </span>
                            <span>{formatUtc(ev.occurredAt)}</span>
                          </footer>
                        </article>
                      ))
                    )}
                  </div>
                )}
                </div>
              </div>
            ) : null}
          </section>
        ) : null}
      </main>
    </div>
  );
}
