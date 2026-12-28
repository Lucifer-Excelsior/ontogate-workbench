// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { ReactNode, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  AUTH_REQUIRED_EVENT,
  DEFAULT_LOCAL_IDENTITY,
  Identity,
  localIdentity,
  projectCapabilities,
  setLocalIdentity,
  withProjectContext,
} from "./lib/platform-api";
import {
  ActiveWorkspaceContext,
  clearPendingProjectId,
  loadActiveWorkspaceContext,
  notifyWorkspaceContextChanged,
  rememberProjectId,
  WORKSPACE_CONTEXT_EVENT,
  WORKSPACE_INACCESSIBLE_EVENT,
  WorkspaceContextChangeDetail,
  WorkspaceInaccessibleDetail,
} from "./lib/workspace-context";
import { ProductNavIcon } from "./components/icons";

export type ProductArea =
  | "workspace"
  | "ontology"
  | "documents"
  | "materializations"
  | "data-sources"
  | "mappings"
  | "quality"
  | "releases"
  | "runtime"
  | "model-connections";

type ProductShellProps = {
  active: ProductArea;
  title: string;
  children: ReactNode;
  actions?: ReactNode;
};

type StageId = "workspace" | "ontology" | "documents" | "materializations" | "quality" | "runtime";

type StageItem = {
  id: StageId;
  step: string;
  href: string;
  label: string;
  subtitle: string;
  areas: ProductArea[];
};

const GOLDEN_STAGES: StageItem[] = [
  {
    id: "workspace",
    step: "01",
    href: "/",
    label: "Workspace & Quickstart",
    subtitle: "Workspaces, RDF import & pipeline",
    areas: ["workspace"],
  },
  {
    id: "ontology",
    step: "02",
    href: "/ontology",
    label: "Ontology Studio",
    subtitle: "OWL/SHACL, analytics & timeline",
    areas: ["ontology"],
  },
  {
    id: "documents",
    step: "03",
    href: "/documents",
    label: "Document Evidence",
    subtitle: "Chunking, extraction & PROV-O",
    areas: ["documents"],
  },
  {
    id: "materializations",
    step: "04",
    href: "/data-sources",
    label: "Data Materialization",
    subtitle: "Sources, mappings & TDB2 runs",
    areas: ["data-sources", "mappings", "materializations"],
  },
  {
    id: "quality",
    step: "05",
    href: "/quality",
    label: "Quality & Releases",
    subtitle: "OWL 2 EL/SHACL, CQ & packages",
    areas: ["quality", "releases"],
  },
  {
    id: "runtime",
    step: "06",
    href: "/runtime",
    label: "SPARQL & MCP Runtime",
    subtitle: "Read-only tools & model links",
    areas: ["runtime", "model-connections"],
  },
];

const SUB_TABS: Partial<Record<StageId, Array<{ area: ProductArea; href: string; label: string }>>> = {
  materializations: [
    { area: "data-sources", href: "/data-sources", label: "01. Data Sources" },
    { area: "mappings", href: "/mappings", label: "02. Semantic Mappings" },
    { area: "materializations", href: "/materializations", label: "03. Materialization Runs" },
  ],
  quality: [
    { area: "quality", href: "/quality", label: "Verification & CQ Gate" },
    { area: "releases", href: "/releases", label: "Reviews & Ontology Packages" },
  ],
  runtime: [
    { area: "runtime", href: "/runtime", label: "SPARQL & MCP Tools" },
    { area: "model-connections", href: "/model-connections", label: "Model Connections" },
  ],
};

const LOCAL_PERSONAS: Identity[] = [
  DEFAULT_LOCAL_IDENTITY,
  { actorId: "urn:user:local-reviewer", displayName: "Local Reviewer" },
  { actorId: "urn:user:local-modeler", displayName: "Local Modeler" },
  { actorId: "urn:user:local-viewer", displayName: "Local Viewer" },
];

function stageForArea(area: ProductArea): StageItem {
  return GOLDEN_STAGES.find((stage) => stage.areas.includes(area)) ?? GOLDEN_STAGES[0];
}

export function ProductShell({ active, title, children, actions }: ProductShellProps) {
  const router = useRouter();
  const [identity, setIdentity] = useState<Identity>(DEFAULT_LOCAL_IDENTITY);
  const [ctx, setCtx] = useState<ActiveWorkspaceContext>({
    projects: [],
    solutions: [],
    project: null,
    solution: null,
  });
  const [menuOpen, setMenuOpen] = useState(false);
  const [isMobileViewport, setIsMobileViewport] = useState(false);
  const [copiedRev, setCopiedRev] = useState(false);
  const [authNotice, setAuthNotice] = useState("");
  const [workspaceNotice, setWorkspaceNotice] = useState("");
  const [politeAnnouncement, setPoliteAnnouncement] = useState("");
  const menuButtonRef = useRef<HTMLButtonElement | null>(null);
  const closeButtonRef = useRef<HTMLButtonElement | null>(null);
  const sidebarRef = useRef<HTMLDivElement | null>(null);
  const mainWrapperRef = useRef<HTMLDivElement | null>(null);

  const activeStage = stageForArea(active);
  const activeStageIndex = GOLDEN_STAGES.findIndex((s) => s.id === activeStage.id);
  const nextStage = activeStageIndex >= 0 && activeStageIndex < GOLDEN_STAGES.length - 1
    ? GOLDEN_STAGES[activeStageIndex + 1]
    : null;
  const subTabs = SUB_TABS[activeStage.id] ?? [];

  const actorOptions = useMemo(() => {
    if (LOCAL_PERSONAS.some((p) => p.actorId === identity.actorId)) {
      return LOCAL_PERSONAS;
    }
    return [
      ...LOCAL_PERSONAS,
      {
        actorId: identity.actorId,
        displayName: identity.displayName || identity.actorId,
        organizationId: identity.organizationId,
        tenantId: identity.tenantId,
      },
    ];
  }, [identity]);

  const closeMobileMenu = useCallback((restoreFocus = false) => {
    if (mainWrapperRef.current) {
      mainWrapperRef.current.inert = false;
    }
    if (sidebarRef.current && isMobileViewport) {
      sidebarRef.current.inert = true;
    }
    setMenuOpen(false);
    if (restoreFocus) {
      menuButtonRef.current?.focus({ preventScroll: true });
    }
  }, [isMobileViewport]);

  const formatInaccessibleNotice = useCallback(
    (requestedId: string, fallbackName?: string, fallbackId?: string) => {
      const target = fallbackName || fallbackId;
      return target
        ? `Requested workspace "${requestedId}" is not accessible or does not exist for the current actor. Switched to "${target}".`
        : `Requested workspace "${requestedId}" is not accessible or does not exist for the current actor.`;
    },
    [],
  );

  const loadProjects = useCallback(async (preferredProjectId?: string) => {
    try {
      const next = await loadActiveWorkspaceContext(preferredProjectId);
      setCtx(next);
      if (next.inaccessibleProjectId) {
        const msg = formatInaccessibleNotice(
          next.inaccessibleProjectId,
          next.project?.name,
          next.project?.id,
        );
        setWorkspaceNotice(msg);
        setPoliteAnnouncement(msg);
      }
    } catch {
      setCtx({ projects: [], solutions: [], project: null, solution: null });
    }
  }, [formatInaccessibleNotice]);

  useEffect(() => {
    let mounted = true;
    void Promise.resolve().then(() => {
      if (!mounted) return;
      setIdentity(localIdentity());
      void loadProjects();
    });
    return () => {
      mounted = false;
    };
  }, [loadProjects]);

  useEffect(() => {
    const onContextChanged = (event: Event) => {
      const detail = (event as CustomEvent<WorkspaceContextChangeDetail>).detail;
      setIdentity(localIdentity());
      void loadProjects(detail?.projectId);
    };
    const onPopState = () => {
      clearPendingProjectId();
      void loadProjects();
    };
    const onAuthRequired = (event: Event) => {
      const custom = event as CustomEvent<{ message?: string }>;
      setAuthNotice(
        custom.detail?.message
          || "Authentication required (HTTP 401). Verify Local Actor or server gateway authentication settings.",
      );
    };
    const onWorkspaceInaccessible = (event: Event) => {
      const detail = (event as CustomEvent<WorkspaceInaccessibleDetail>).detail;
      if (!detail?.requestedProjectId) return;
      const msg = formatInaccessibleNotice(
        detail.requestedProjectId,
        detail.fallbackProjectName,
        detail.fallbackProjectId,
      );
      setWorkspaceNotice(msg);
      setPoliteAnnouncement(msg);
    };
    window.addEventListener(WORKSPACE_CONTEXT_EVENT, onContextChanged);
    window.addEventListener(WORKSPACE_INACCESSIBLE_EVENT, onWorkspaceInaccessible);
    window.addEventListener("popstate", onPopState);
    window.addEventListener(AUTH_REQUIRED_EVENT, onAuthRequired);
    return () => {
      window.removeEventListener(WORKSPACE_CONTEXT_EVENT, onContextChanged);
      window.removeEventListener(WORKSPACE_INACCESSIBLE_EVENT, onWorkspaceInaccessible);
      window.removeEventListener("popstate", onPopState);
      window.removeEventListener(AUTH_REQUIRED_EVENT, onAuthRequired);
    };
  }, [loadProjects, formatInaccessibleNotice]);

  useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const mql = window.matchMedia("(max-width: 1024px)");
    const sync = () => {
      setIsMobileViewport(mql.matches);
      if (!mql.matches) {
        if (mainWrapperRef.current) mainWrapperRef.current.inert = false;
        if (sidebarRef.current) sidebarRef.current.inert = false;
        setMenuOpen(false);
      }
    };
    sync();
    mql.addEventListener("change", sync);
    return () => mql.removeEventListener("change", sync);
  }, []);

  useEffect(() => {
    const sidebarEl = sidebarRef.current;
    const mainEl = mainWrapperRef.current;
    if (sidebarEl) {
      sidebarEl.inert = isMobileViewport && !menuOpen;
    }
    if (mainEl) {
      mainEl.inert = isMobileViewport && menuOpen;
    }
    if (isMobileViewport && menuOpen) {
      closeButtonRef.current?.focus({ preventScroll: true });
    }
  }, [isMobileViewport, menuOpen]);

  useEffect(() => {
    if (!menuOpen) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        closeMobileMenu(true);
        return;
      }
      if (event.key === "Tab" && isMobileViewport && sidebarRef.current) {
        const focusables = Array.from(
          sidebarRef.current.querySelectorAll<HTMLElement>(
            'a[href], button:not([disabled]), select:not([disabled]), input:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
          ),
        ).filter((el) => el.offsetParent !== null);
        if (focusables.length === 0) return;
        const first = focusables[0];
        const last = focusables[focusables.length - 1];
        if (event.shiftKey && document.activeElement === first) {
          event.preventDefault();
          last.focus();
        } else if (!event.shiftKey && document.activeElement === last) {
          event.preventDefault();
          first.focus();
        }
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [menuOpen, isMobileViewport, closeMobileMenu]);

  const activeProject = ctx.project;
  const projectId = activeProject?.id || "";
  const capabilities = projectCapabilities(activeProject?.roles);

  function selectProject(nextId: string) {
    const changed = nextId !== projectId;
    rememberProjectId(nextId);
    const nextProject = ctx.projects.find((p) => p.id === nextId) ?? null;
    const nextSolution = nextProject
      ? ctx.solutions.find((s) => s.ontologyProjectId === nextProject.id) ?? null
      : null;
    setCtx((prev) => ({ ...prev, project: nextProject, solution: nextSolution }));
    setAuthNotice("");
    setWorkspaceNotice("");
    if (nextProject) {
      setPoliteAnnouncement(`Active workspace switched to ${nextProject.name}.`);
    }
    const baseHref = subTabs.find((t) => t.area === active)?.href ?? activeStage.href;
    const targetUrl = new URL(withProjectContext(baseHref, nextId), "http://ontology-studio.local");
    if (active === "ontology" && typeof window !== "undefined") {
      const currentView = new URLSearchParams(window.location.search).get("view");
      if (currentView) targetUrl.searchParams.set("view", currentView);
    }
    const targetHref = `${targetUrl.pathname}${targetUrl.search}${targetUrl.hash}`;
    closeMobileMenu(false);
    if (changed) {
      router.push(targetHref);
    } else {
      router.replace(targetHref);
    }
    notifyWorkspaceContextChanged({ projectId: nextId });
  }

  function switchIdentity(actorId: string) {
    const picked = actorOptions.find((p) => p.actorId === actorId) ?? DEFAULT_LOCAL_IDENTITY;
    setLocalIdentity(picked);
    setIdentity(picked);
    setAuthNotice("");
    setWorkspaceNotice("");
    setPoliteAnnouncement(`Local actor switched to ${picked.displayName}.`);
    void loadProjects(projectId);
    notifyWorkspaceContextChanged({ actorId: picked.actorId, projectId });
    closeMobileMenu(false);
    router.refresh();
  }

  function copyRevision() {
    if (!activeProject?.revision || typeof navigator === "undefined" || !navigator.clipboard) return;
    void navigator.clipboard.writeText(activeProject.revision).then(() => {
      setCopiedRev(true);
      setPoliteAnnouncement(`Copied active revision ${activeProject.revision.slice(0, 15)}.`);
      setTimeout(() => setCopiedRev(false), 1800);
    });
  }

  const loginHref = withProjectContext("/login", projectId);

  return (
    <div className={`app-shell product-shell og-shell ${menuOpen ? "menu-open" : ""}`}>
      <nav className="og-skip-nav" aria-label="Skip navigation">
        <a href="#og-main-content" className="og-skip-link">
          Skip to main content
        </a>
      </nav>
      {menuOpen ? (
        <div
          className="og-drawer-backdrop"
          aria-hidden="true"
          onClick={() => closeMobileMenu(true)}
        />
      ) : null}
      <div
        id="og-navigation-drawer"
        ref={sidebarRef}
        className="og-sidebar"
        role={isMobileViewport && menuOpen ? "dialog" : "complementary"}
        aria-modal={isMobileViewport && menuOpen ? "true" : undefined}
        aria-label="OntoGate Navigation"
      >
        <div className="og-sidebar-top">
          <Link
            prefetch={false}
            className="og-brand"
            href={withProjectContext("/", projectId)}
            aria-label="OntoGate Home"
            onClick={() => closeMobileMenu(false)}
          >
            <span className="og-brand-badge" aria-hidden="true">OG</span>
            <span className="og-brand-text">
              <strong>OntoGate</strong>
              <span>v1.0 · W3C Workbench</span>
            </span>
          </Link>
          <button
            ref={closeButtonRef}
            type="button"
            className="og-sidebar-close"
            aria-label="Close navigation"
            onClick={() => closeMobileMenu(true)}
          >
            ×
          </button>
        </div>

        <nav className="og-nav" aria-label="Golden-Path Pipeline">
          <div className="og-nav-group">
            <p className="og-nav-group-title">Engineering Pipeline</p>
            <ul>
              {GOLDEN_STAGES.map((stage) => {
                const isCurrent = stage.id === activeStage.id;
                return (
                  <li key={stage.id}>
                    <Link
                      prefetch={false}
                      href={withProjectContext(stage.href, projectId)}
                      className={`og-nav-link ${isCurrent ? "active" : ""}`}
                      aria-current={isCurrent ? "page" : undefined}
                      onClick={() => closeMobileMenu(false)}
                    >
                      <ProductNavIcon area={stage.id} />
                      <span className="og-nav-copy">
                        <span className="og-nav-label">{stage.step}. {stage.label}</span>
                        <span className="og-nav-sub">{stage.subtitle}</span>
                      </span>
                    </Link>
                  </li>
                );
              })}
            </ul>
          </div>
        </nav>

        <div className="og-sidebar-footer">
          <div className="og-sidebar-field">
            <label htmlFor="og-active-workspace-select">Active Workspace</label>
            <select
              id="og-active-workspace-select"
              value={projectId}
              onChange={(e) => selectProject(e.target.value)}
            >
              {ctx.projects.length === 0 ? (
                <option value="">No workspace yet</option>
              ) : (
                ctx.projects.map((p) => {
                  const linked = ctx.solutions.some((s) => s.ontologyProjectId === p.id);
                  return (
                    <option key={p.id} value={p.id}>
                      {p.name}{linked ? "" : " (project-only)"}
                    </option>
                  );
                })
              )}
            </select>
          </div>

          {activeProject ? (
            <div className="og-sidebar-meta">
              <div className="og-sidebar-meta-row">
                <span>Tier: <strong>{activeProject.governanceTier === "PRACTICE" ? "PRACTICE" : "STANDARD"}</strong></span>
                <span className={`og-link-badge ${ctx.solution ? "linked" : "unlinked"}`}>
                  {ctx.solution ? "Linked" : "Project only"}
                </span>
              </div>
              {activeProject.revision ? (
                <div className="og-rev-pill" title={activeProject.revision}>
                  <code>{activeProject.revision.slice(0, 15)}…</code>
                  <button
                    type="button"
                    className="og-rev-copy"
                    aria-label={
                      copiedRev
                        ? `Copied active revision ${activeProject.revision.slice(0, 15)}`
                        : `Copy active revision ${activeProject.revision.slice(0, 15)}`
                    }
                    onClick={copyRevision}
                  >
                    {copiedRev ? "Copied" : "Copy"}
                  </button>
                </div>
              ) : null}
            </div>
          ) : null}

          <div className="og-sidebar-field">
            <label htmlFor="og-local-actor-select">Local Actor</label>
            <select
              id="og-local-actor-select"
              value={identity.actorId}
              onChange={(e) => switchIdentity(e.target.value)}
            >
              {actorOptions.map((persona) => (
                <option key={persona.actorId} value={persona.actorId}>
                  {persona.displayName}
                </option>
              ))}
            </select>
          </div>
        </div>
      </div>

      <div ref={mainWrapperRef} className="og-main">
        <header className="og-topbar">
          <div className="og-topbar-left">
            <button
              ref={menuButtonRef}
              type="button"
              className="og-menu-toggle"
              aria-label="Toggle navigation"
              aria-expanded={menuOpen}
              aria-controls="og-navigation-drawer"
              onClick={() => setMenuOpen((prev) => !prev)}
            >
              ☰
            </button>
            <div className="og-topbar-heading">
              <div className="og-topbar-kicker">
                Step {activeStage.step} · {activeStage.label}
              </div>
              <h1 className="og-topbar-title">{title}</h1>
            </div>
          </div>

          <div className="og-topbar-actions">
            {actions}
            {nextStage ? (
              <Link
                prefetch={false}
                href={withProjectContext(nextStage.href, projectId)}
                className="btn secondary sm"
              >
                Next: {nextStage.label} →
              </Link>
            ) : null}
          </div>
        </header>

        {subTabs.length > 0 ? (
          <nav className="og-subtabs" aria-label={`${activeStage.label} Views`}>
            {subTabs.map((tab) => {
              const selected = tab.area === active;
              return (
                <Link
                  key={tab.area}
                  prefetch={false}
                  href={withProjectContext(tab.href, projectId)}
                  className={`og-subtab ${selected ? "active" : ""}`}
                  aria-current={selected ? "page" : undefined}
                >
                  {tab.label}
                </Link>
              );
            })}
          </nav>
        ) : null}

        <main id="og-main-content" tabIndex={-1} className="og-content">
          {authNotice ? (
            <div className="alert error og-mb-4" role="alert">
              <span>{authNotice}</span>
              <div className="og-row">
                <Link prefetch={false} href={loginHref} className="btn secondary sm">
                  Sign In
                </Link>
                <button
                  type="button"
                  className="btn secondary sm"
                  aria-label="Dismiss authentication notice"
                  onClick={() => setAuthNotice("")}
                >
                  ×
                </button>
              </div>
            </div>
          ) : null}
          {workspaceNotice ? (
            <div className="alert warning og-mb-4" role="status" aria-live="polite">
              <span>{workspaceNotice}</span>
              <button
                type="button"
                className="btn secondary sm"
                aria-label="Dismiss workspace notice"
                onClick={() => setWorkspaceNotice("")}
              >
                ×
              </button>
            </div>
          ) : null}
          {activeProject && capabilities.isViewerOnly ? (
            <div className="alert warning og-mb-4" role="status">
              <span>
                <strong>Read-Only Viewer Mode</strong> — <code>{identity.displayName}</code> holds <code>VIEWER</code> access on <strong>{activeProject.name}</strong>. Editing controls are disabled; switch <strong>Local Actor</strong> in the sidebar to author changes.
              </span>
            </div>
          ) : null}
          {children}
        </main>
      </div>
      <div className="og-sr-only" aria-live="polite" aria-atomic="true">
        {politeAnnouncement}
      </div>
      <div className="og-sr-only" aria-live="assertive" aria-atomic="true">
        {authNotice}
      </div>
    </div>
  );
}
