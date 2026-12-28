// SPDX-License-Identifier: Apache-2.0
import { platformApi, projectIdFromLocation, withProjectContext } from "./platform-api";

export type ProjectRecord = {
  id: string;
  name: string;
  baseIri: string;
  defaultLanguage: string;
  revision: string;
  roles?: string[];
  governanceTier?: string;
};

export type SolutionSummary = {
  id: string;
  ontologyProjectId: string;
  name: string;
  summary?: string;
  businessGoal?: string;
  status?: string;
  questionCount?: number;
  resourceCount?: number;
  mappingCount?: number;
};

export type ActiveWorkspaceContext = {
  projects: ProjectRecord[];
  solutions: SolutionSummary[];
  project: ProjectRecord | null;
  solution: SolutionSummary | null;
  inaccessibleProjectId?: string | null;
};

export const ACTIVE_PROJECT_KEY = "ontology-studio.project-id";
export const WORKSPACE_CONTEXT_EVENT = "ontogate:context-changed";
export const WORKSPACE_INACCESSIBLE_EVENT = "ontogate:workspace-inaccessible";

export type WorkspaceContextChangeDetail = {
  projectId?: string;
  actorId?: string;
};

export type WorkspaceInaccessibleDetail = {
  requestedProjectId: string;
  fallbackProjectId: string;
  fallbackProjectName: string;
};

let pendingProjectId = "";
let pendingProjectBaseSearch = "";
let pendingProjectSetAt = 0;

function stripProjectParam(href: string): string {
  const url = new URL(href, "http://ontology-studio.local");
  url.searchParams.delete("project");
  return `${url.pathname}${url.search}${url.hash}`;
}

export function clearPendingProjectId() {
  pendingProjectId = "";
  pendingProjectBaseSearch = "";
  pendingProjectSetAt = 0;
}

export function notifyWorkspaceContextChanged(detail: WorkspaceContextChangeDetail = {}) {
  if (typeof window === "undefined") return;
  if (detail.projectId && detail.projectId.trim()) {
    pendingProjectId = detail.projectId.trim();
    pendingProjectBaseSearch = window.location.search;
    pendingProjectSetAt = Date.now();
  }
  window.dispatchEvent(new CustomEvent<WorkspaceContextChangeDetail>(WORKSPACE_CONTEXT_EVENT, { detail }));
}

export function rememberProjectId(projectId: string) {
  if (typeof window === "undefined") return;
  if (projectId) window.localStorage.setItem(ACTIVE_PROJECT_KEY, projectId);
  else window.localStorage.removeItem(ACTIVE_PROJECT_KEY);
}

export async function loadActiveWorkspaceContext(preferredProjectId?: string): Promise<ActiveWorkspaceContext> {
  const urlProjectBeforeFetch = projectIdFromLocation();
  const [projects, solutions] = await Promise.all([
    platformApi<ProjectRecord[]>("/projects"),
    platformApi<SolutionSummary[]>("/solutions").catch(() => [] as SolutionSummary[]),
  ]);

  const urlProject = projectIdFromLocation();
  if (pendingProjectId) {
    const locationChangedExternally =
      typeof window !== "undefined" &&
      window.location.search !== pendingProjectBaseSearch &&
      Boolean(urlProject);
    const expired = Date.now() - pendingProjectSetAt > 5_000;
    if (urlProject === pendingProjectId || locationChangedExternally || expired) {
      clearPendingProjectId();
    }
  }

  const fromUrl = preferredProjectId || pendingProjectId || urlProject;
  const fromStorage = typeof window !== "undefined" ? window.localStorage.getItem(ACTIVE_PROJECT_KEY) ?? "" : "";

  // Prefer explicit URL project, then stored project, then first project that has a linked solution, then first project.
  const firstLinked = projects.find((p) => solutions.some((s) => s.ontologyProjectId === p.id));
  const chosenId =
    (fromUrl && projects.some((p) => p.id === fromUrl) ? fromUrl : "") ||
    (fromStorage && projects.some((p) => p.id === fromStorage) ? fromStorage : "") ||
    firstLinked?.id ||
    projects[0]?.id ||
    "";

  if (chosenId) rememberProjectId(chosenId);

  const project = projects.find((p) => p.id === chosenId) ?? null;
  const solution = project ? solutions.find((s) => s.ontologyProjectId === project.id) ?? null : null;

  let inaccessibleProjectId: string | null = null;
  if (typeof window !== "undefined" && !preferredProjectId && !pendingProjectId) {
    const requestedUrlProject = urlProject || urlProjectBeforeFetch;
    const isExplicitInaccessible =
      Boolean(requestedUrlProject) && !projects.some((p) => p.id === requestedUrlProject);
    const currentHref = `${window.location.pathname}${window.location.search}${window.location.hash}`;

    if (isExplicitInaccessible) {
      inaccessibleProjectId = requestedUrlProject;
      if (urlProject === requestedUrlProject) {
        const nextHref = chosenId ? withProjectContext(currentHref, chosenId) : stripProjectParam(currentHref);
        if (nextHref !== currentHref) {
          window.history.replaceState(window.history.state, "", nextHref);
        }
        window.dispatchEvent(
          new CustomEvent<WorkspaceInaccessibleDetail>(WORKSPACE_INACCESSIBLE_EVENT, {
            detail: {
              requestedProjectId: requestedUrlProject,
              fallbackProjectId: chosenId,
              fallbackProjectName: project?.name || "",
            },
          }),
        );
      }
    } else if (!urlProject && chosenId) {
      // Canonicalize bare routes (without ?project=) so history.back() after switching workspaces restores chosenId.
      const canonicalHref = withProjectContext(currentHref, chosenId);
      if (canonicalHref !== currentHref) {
        window.history.replaceState(window.history.state, "", canonicalHref);
      }
    }
  }

  return { projects, solutions, project, solution, inaccessibleProjectId };
}
