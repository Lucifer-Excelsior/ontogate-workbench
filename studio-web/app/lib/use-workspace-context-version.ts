// SPDX-License-Identifier: Apache-2.0
"use client";

import { useEffect, useState } from "react";
import { clearPendingProjectId, WORKSPACE_CONTEXT_EVENT } from "./workspace-context";

/**
 * Increments whenever the sidebar switches Active Workspace or Local Actor, or
 * browser history changes via popstate, so every route immediately reloads its
 * workspace- and actor-scoped data.
 */
export function useWorkspaceContextVersion(): number {
  const [version, setVersion] = useState(0);

  useEffect(() => {
    const bump = () => setVersion((prev) => prev + 1);
    const onPopState = () => {
      clearPendingProjectId();
      bump();
    };
    window.addEventListener(WORKSPACE_CONTEXT_EVENT, bump);
    window.addEventListener("ontology-studio:identity-change", bump);
    window.addEventListener("popstate", onPopState);
    return () => {
      window.removeEventListener(WORKSPACE_CONTEXT_EVENT, bump);
      window.removeEventListener("ontology-studio:identity-change", bump);
      window.removeEventListener("popstate", onPopState);
    };
  }, []);

  return version;
}
