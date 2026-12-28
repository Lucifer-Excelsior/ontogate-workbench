// SPDX-License-Identifier: Apache-2.0
import { KeyboardEvent, useRef } from "react";
import styles from "./ontology-workspace-navigation.module.css";

export type OntologyView = "MODEL" | "ANALYTICS" | "TIMELINE" | "SOURCE" | "PROPOSALS";

export const ONTOLOGY_VIEWS: Array<{
  view: OntologyView;
  step: string;
  label: string;
  detail: string;
}> = [
  {
    view: "MODEL",
    step: "01",
    label: "TBox/ABox Studio",
    detail: "Author classes, properties, ABox, SHACL & revisions",
  },
  {
    view: "ANALYTICS",
    step: "02",
    label: "TBox Graph Analytics",
    detail: "Degree centrality, communities & Adamic-Adar links",
  },
  {
    view: "TIMELINE",
    step: "03",
    label: "Bi-Temporal ABox",
    detail: "Valid/recorded windows, conflicts & state-at queries",
  },
  {
    view: "SOURCE",
    step: "04",
    label: "OWL Source & Diff",
    detail: "Export RDF formats, preflight imports & semantic diff",
  },
  {
    view: "PROPOSALS",
    step: "05",
    label: "AI Proposals",
    detail: "Review evidence-bound AI items before atomic commit",
  },
];

export function OntologyWorkspaceNavigation({
  view,
  onViewChange,
}: {
  view: OntologyView;
  onViewChange: (view: OntologyView) => void;
}) {
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([]);

  function handleKeyDown(event: KeyboardEvent<HTMLButtonElement>, index: number) {
    let nextIndex = -1;
    if (event.key === "ArrowRight") nextIndex = (index + 1) % ONTOLOGY_VIEWS.length;
    else if (event.key === "ArrowLeft") nextIndex = (index - 1 + ONTOLOGY_VIEWS.length) % ONTOLOGY_VIEWS.length;
    else if (event.key === "Home") nextIndex = 0;
    else if (event.key === "End") nextIndex = ONTOLOGY_VIEWS.length - 1;
    if (nextIndex >= 0) {
      event.preventDefault();
      const target = ONTOLOGY_VIEWS[nextIndex];
      onViewChange(target.view);
      tabRefs.current[nextIndex]?.focus();
    }
  }

  return (
    <div className={styles.navigation}>
      <div className={styles.recommended} role="tablist" aria-label="Ontology Studio Views">
        {ONTOLOGY_VIEWS.map((item, idx) => {
          const selected = view === item.view;
          return (
            <button
              key={item.view}
              ref={(el) => {
                tabRefs.current[idx] = el;
              }}
              id={`ontology-tab-${item.view}`}
              type="button"
              role="tab"
              aria-selected={selected}
              aria-controls={selected ? `ontology-panel-${item.view}` : undefined}
              tabIndex={selected ? 0 : -1}
              className={selected ? styles.active : ""}
              onClick={() => onViewChange(item.view)}
              onKeyDown={(event) => handleKeyDown(event, idx)}
            >
              <span className={styles.topRow}>
                <span className={styles.stepBadge}>{item.step}</span>
                <b>{item.label}</b>
              </span>
              <small>{item.detail}</small>
            </button>
          );
        })}
      </div>
    </div>
  );
}
