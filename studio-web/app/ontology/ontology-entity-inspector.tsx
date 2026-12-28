// SPDX-License-Identifier: Apache-2.0
"use client";

import { FormEvent, ReactNode, RefObject, useMemo, useState } from "react";
import { compactIri } from "../lib/platform-api";

export type AnnotationValue = {
  predicate: string;
  value: string;
  language?: string | null;
  datatype?: string | null;
};

export type EntityDetail = {
  projectId: string;
  revision: string;
  iri: string;
  deprecated: boolean;
  annotations: AnnotationValue[];
  outgoing: Array<{ direction: string; subject: string; predicate: string; object: string }>;
  incoming: Array<{ direction: string; subject: string; predicate: string; object: string }>;
  shapes: Array<{
    id: string;
    path: string;
    minCount?: number | null;
    maxCount?: number | null;
    datatype?: string | null;
    classIri?: string | null;
    pattern?: string | null;
    severity?: string | null;
    message?: string | null;
  }>;
};

const RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
const RDFS_COMMENT = "http://www.w3.org/2000/01/rdf-schema#comment";
const RDFS_SUBCLASS = "http://www.w3.org/2000/01/rdf-schema#subClassOf";
const RDFS_DOMAIN = "http://www.w3.org/2000/01/rdf-schema#domain";
const RDFS_RANGE = "http://www.w3.org/2000/01/rdf-schema#range";
const RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
const OWL_DISJOINT = "http://www.w3.org/2002/07/owl#disjointWith";
const SKOS_PREFLABEL = "http://www.w3.org/2004/02/skos/core#prefLabel";
const SKOS_ALTLABEL = "http://www.w3.org/2004/02/skos/core#altLabel";
const LABEL_PREDICATES = [RDFS_LABEL, SKOS_PREFLABEL, SKOS_ALTLABEL] as const;

const CORE_OWL_DECLARATIONS = new Set([
  "http://www.w3.org/2002/07/owl#Class",
  "http://www.w3.org/2002/07/owl#ObjectProperty",
  "http://www.w3.org/2002/07/owl#DatatypeProperty",
  "http://www.w3.org/2002/07/owl#AnnotationProperty",
  "http://www.w3.org/2002/07/owl#NamedIndividual",
]);

function shortIri(iri: string): string {
  const parts = iri.split(/[\/#]/);
  return parts.at(-1) || iri;
}

export function textDirectionForLang(lang?: string | null): "rtl" | "auto" {
  const norm = (lang || "").trim().toLowerCase();
  return /^(ar|he|fa|ur|ps|sd|yi)(-|$)/.test(norm) ? "rtl" : "auto";
}

function annotationPredicateRank(predicate: string): number {
  if (predicate === RDFS_LABEL) return 0;
  if (predicate === SKOS_PREFLABEL) return 1;
  if (predicate === SKOS_ALTLABEL) return 2;
  if (predicate === RDFS_COMMENT) return 3;
  return 4;
}

export function sortEntityAnnotations(
  annotations: AnnotationValue[],
  defaultLanguage = "en",
): AnnotationValue[] {
  const defLang = (defaultLanguage || "en").trim().toLowerCase();
  return [...annotations].sort((a, b) => {
    const langA = (a.language || "").trim().toLowerCase();
    const langB = (b.language || "").trim().toLowerCase();
    const defA = langA === defLang ? 0 : 1;
    const defB = langB === defLang ? 0 : 1;
    if (defA !== defB) return defA - defB;

    const predDiff = annotationPredicateRank(a.predicate) - annotationPredicateRank(b.predicate);
    if (predDiff !== 0) return predDiff;

    const sortLangA = langA || "\uffff";
    const sortLangB = langB || "\uffff";
    const langDiff = sortLangA.localeCompare(sortLangB);
    if (langDiff !== 0) return langDiff;

    const predNameDiff = a.predicate.localeCompare(b.predicate);
    if (predNameDiff !== 0) return predNameDiff;
    return (a.value || "").localeCompare(b.value || "");
  });
}

function pickPreferredAnnotation(
  annotations: AnnotationValue[],
  predicate: string,
  preferredLang = "en",
): AnnotationValue | undefined {
  const matches = annotations.filter((a) => a.predicate === predicate && a.value?.trim());
  if (matches.length === 0) return undefined;
  const pref = preferredLang.trim().toLowerCase() || "en";
  const rank = (lang?: string | null): number => {
    const l = (lang || "").trim().toLowerCase();
    if (l === pref) return 0;
    if (l === "en") return 1;
    if (l.startsWith("en-")) return 2;
    if (!l) return 3;
    return 4;
  };
  return [...matches].sort((a, b) => {
    const rDiff = rank(a.language) - rank(b.language);
    if (rDiff !== 0) return rDiff;
    const langDiff = (a.language || "").localeCompare(b.language || "");
    if (langDiff !== 0) return langDiff;
    return a.value.localeCompare(b.value);
  })[0];
}

function findExactLangAnnotation(
  annotations: AnnotationValue[],
  predicates: string[],
  langTag: string,
): AnnotationValue | undefined {
  const norm = langTag.trim().toLowerCase();
  return annotations.find(
    (a) =>
      predicates.includes(a.predicate) &&
      Boolean(a.value?.trim()) &&
      (a.language?.trim().toLowerCase() || "") === norm,
  );
}

function formatInspectorObject(value: string, baseIri?: string | null): string {
  const raw = value.trim();
  if (raw.startsWith("_:")) return "Anonymous OWL restriction";
  return compactIri(raw, baseIri);
}

function initialAnnotationEditorState(entity: EntityDetail, defaultLanguage: string) {
  const prefLang = defaultLanguage || "en";
  const bestLabel =
    pickPreferredAnnotation(entity.annotations, RDFS_LABEL, prefLang) ??
    pickPreferredAnnotation(entity.annotations, SKOS_PREFLABEL, prefLang) ??
    pickPreferredAnnotation(entity.annotations, SKOS_ALTLABEL, prefLang);
  const bestComment = pickPreferredAnnotation(entity.annotations, RDFS_COMMENT, prefLang);
  const lang = bestLabel?.language ?? bestComment?.language ?? prefLang;
  const predicate = bestLabel?.predicate ?? RDFS_LABEL;
  const exactLabel = findExactLangAnnotation(entity.annotations, [predicate], lang);
  const exactComment = findExactLangAnnotation(entity.annotations, [RDFS_COMMENT], lang);
  return {
    lang,
    predicate,
    label: exactLabel?.value || "",
    comment: exactComment?.value || "",
  };
}

type OntologyEntityInspectorProps = {
  sectionRef: RefObject<HTMLElement | null>;
  projectId: string;
  draftProjectId: string;
  baseIri: string;
  defaultLanguage: string;
  entity: EntityDetail;
  entityKind: string;
  canModel: boolean;
  busy: string;
  errorAlert: ReactNode;
  onBusyChange: (busy: string) => void;
  onNotice: (message: string) => void;
  onClearFeedback: () => void;
  onMutationError: (reason: unknown, fallback: string) => void;
  onWorkspaceMismatch: () => void;
  onSubmitChangeSet: (operations: Array<Record<string, unknown>>, summary: string) => Promise<void>;
  onRefreshAfterMutation: (projectId: string) => Promise<void>;
  onReloadEntity: (iri: string, kind: string) => Promise<void>;
  onClose: () => void;
};

export function OntologyEntityInspector({
  sectionRef,
  projectId,
  draftProjectId,
  baseIri,
  defaultLanguage,
  entity,
  entityKind,
  canModel,
  busy,
  errorAlert,
  onBusyChange,
  onNotice,
  onClearFeedback,
  onMutationError,
  onWorkspaceMismatch,
  onSubmitChangeSet,
  onRefreshAfterMutation,
  onReloadEntity,
  onClose,
}: OntologyEntityInspectorProps) {
  const [initial] = useState(() => initialAnnotationEditorState(entity, defaultLanguage));

  const [editAnnotationLabel, setEditAnnotationLabel] = useState(initial.label);
  const [editAnnotationComment, setEditAnnotationComment] = useState(initial.comment);
  const [editAnnotationLang, setEditAnnotationLang] = useState(initial.lang);
  const [selectedAnnotationPredicate, setSelectedAnnotationPredicate] = useState<string>(initial.predicate);
  const [labelDraftDirty, setLabelDraftDirty] = useState(false);
  const [commentDraftDirty, setCommentDraftDirty] = useState(false);
  const [confirmActionKey, setConfirmActionKey] = useState("");

  const sortedAnnotations = useMemo(
    () => sortEntityAnnotations(entity.annotations, defaultLanguage),
    [entity.annotations, defaultLanguage],
  );

  const customAnnotationPredicates = useMemo(() => {
    const standard = new Set<string>([...LABEL_PREDICATES, RDFS_COMMENT]);
    const extra = new Set<string>();
    for (const ann of entity.annotations) {
      if (ann.predicate && !standard.has(ann.predicate)) {
        extra.add(ann.predicate);
      }
    }
    if (selectedAnnotationPredicate && !standard.has(selectedAnnotationPredicate)) {
      extra.add(selectedAnnotationPredicate);
    }
    return Array.from(extra).sort();
  }, [entity.annotations, selectedAnnotationPredicate]);

  function hydrateAnnotationsForLang(langTag: string, predicate = selectedAnnotationPredicate) {
    const labelPred = predicate || RDFS_LABEL;
    const exactLabel = findExactLangAnnotation(entity.annotations, [labelPred], langTag);
    const exactComment = findExactLangAnnotation(entity.annotations, [RDFS_COMMENT], langTag);
    setEditAnnotationLang(langTag);
    setEditAnnotationLabel(exactLabel?.value || "");
    setEditAnnotationComment(exactComment?.value || "");
  }

  function buildRemoveAxiomPayload(stmt: { subject: string; predicate: string; object: string }): Record<string, unknown> | null {
    if (!/^https?:\/\/|^urn:/i.test(stmt.object)) return null;
    if (stmt.predicate === RDFS_SUBCLASS) {
      return { type: "SubClassOf", subClass: stmt.subject, superClass: stmt.object };
    }
    if (stmt.predicate === OWL_DISJOINT) {
      return { type: "DisjointClasses", classIri: stmt.subject, disjointClass: stmt.object };
    }
    if (stmt.predicate === RDFS_DOMAIN) {
      const isDataProp = entityKind.includes("DATATYPE") || entityKind === "DatatypeProperty";
      return { type: isDataProp ? "DatatypePropertyDomain" : "ObjectPropertyDomain", property: stmt.subject, domain: stmt.object };
    }
    if (stmt.predicate === RDFS_RANGE) {
      const isDataProp = entityKind.includes("DATATYPE") || entityKind === "DatatypeProperty";
      return { type: isDataProp ? "DatatypePropertyRange" : "ObjectPropertyRange", property: stmt.subject, range: stmt.object };
    }
    if (stmt.predicate === RDF_TYPE && !CORE_OWL_DECLARATIONS.has(stmt.object)) {
      return { type: "ClassAssertion", individual: stmt.subject, classIri: stmt.object };
    }
    if (stmt.predicate !== RDF_TYPE && (entityKind.includes("INDIVIDUAL") || entityKind === "NamedIndividual")) {
      return { type: "ObjectPropertyAssertion", subject: stmt.subject, property: stmt.predicate, object: stmt.object };
    }
    return null;
  }

  async function saveEntityAnnotations(event: FormEvent) {
    event.preventDefault();
    if (entity.projectId !== draftProjectId || draftProjectId !== projectId) {
      onWorkspaceMismatch();
      return;
    }
    const targetLang = editAnnotationLang.trim();
    const labelPred = selectedAnnotationPredicate || RDFS_LABEL;
    const existingLabel = (
      findExactLangAnnotation(entity.annotations, [labelPred], targetLang)?.value || ""
    ).trim();
    const existingComment = (
      findExactLangAnnotation(entity.annotations, [RDFS_COMMENT], targetLang)?.value || ""
    ).trim();
    const nextLabel = editAnnotationLabel.trim();
    const nextComment = editAnnotationComment.trim();
    const ops: Array<Record<string, unknown>> = [];
    if (labelDraftDirty && nextLabel !== existingLabel) {
      if (nextLabel) {
        ops.push({
          op: "setAnnotation",
          iri: entity.iri,
          predicate: labelPred,
          value: nextLabel,
          ...(targetLang ? { language: targetLang } : {}),
        });
      } else if (existingLabel) {
        ops.push({
          op: "removeAnnotation",
          iri: entity.iri,
          predicate: labelPred,
          ...(targetLang ? { language: targetLang } : {}),
        });
      }
    }
    if (commentDraftDirty && nextComment !== existingComment) {
      if (nextComment) {
        ops.push({
          op: "setAnnotation",
          iri: entity.iri,
          predicate: RDFS_COMMENT,
          value: nextComment,
          ...(targetLang ? { language: targetLang } : {}),
        });
      } else if (existingComment) {
        ops.push({
          op: "removeAnnotation",
          iri: entity.iri,
          predicate: RDFS_COMMENT,
          ...(targetLang ? { language: targetLang } : {}),
        });
      }
    }
    if (ops.length === 0) {
      onNotice(`No annotation changes to commit${targetLang ? ` for @${targetLang}` : ""}.`);
      return;
    }
    onBusyChange("edit-ann");
    onClearFeedback();
    try {
      await onSubmitChangeSet(ops, `Update annotations on ${shortIri(entity.iri)}`);
      setLabelDraftDirty(false);
      setCommentDraftDirty(false);
      onNotice(`Updated annotations on ${shortIri(entity.iri)}${targetLang ? ` (@${targetLang})` : ""}.`);
      await onRefreshAfterMutation(draftProjectId);
      await onReloadEntity(entity.iri, entityKind);
    } catch (reason) {
      onMutationError(reason, "Failed to update annotations.");
    } finally {
      onBusyChange("");
    }
  }

  async function deprecateInspectedEntity() {
    if (entity.projectId !== draftProjectId || draftProjectId !== projectId) {
      onWorkspaceMismatch();
      return;
    }
    const key = `deprecate-${entity.iri}`;
    if (confirmActionKey !== key) {
      setConfirmActionKey(key);
      return;
    }
    setConfirmActionKey("");
    onBusyChange("deprecate");
    onClearFeedback();
    try {
      await onSubmitChangeSet(
        [{ op: "deprecateEntity", iri: entity.iri, reason: "Deprecated via Ontology Studio inspector" }],
        `Deprecate ${shortIri(entity.iri)}`,
      );
      onNotice(`Marked ${shortIri(entity.iri)} as owl:deprecated.`);
      await onRefreshAfterMutation(draftProjectId);
      await onReloadEntity(entity.iri, entityKind);
    } catch (reason) {
      onMutationError(reason, "Failed to deprecate entity.");
    } finally {
      onBusyChange("");
    }
  }

  async function retractInspectedAxiom(stmt: { subject: string; predicate: string; object: string }) {
    if (entity.projectId !== draftProjectId || draftProjectId !== projectId) {
      onWorkspaceMismatch();
      return;
    }
    const axiom = buildRemoveAxiomPayload(stmt);
    if (!axiom) return;
    const key = `retract-${stmt.predicate}-${stmt.object}`;
    if (confirmActionKey !== key) {
      setConfirmActionKey(key);
      return;
    }
    setConfirmActionKey("");
    onBusyChange("retract");
    onClearFeedback();
    try {
      await onSubmitChangeSet(
        [{ op: "removeAxiom", axiom }],
        `Retract ${shortIri(stmt.predicate)} on ${shortIri(stmt.subject)}`,
      );
      onNotice(`Retracted ${shortIri(stmt.predicate)} → ${shortIri(stmt.object)}.`);
      await onRefreshAfterMutation(draftProjectId);
      await onReloadEntity(entity.iri, entityKind);
    } catch (reason) {
      onMutationError(reason, "Failed to retract axiom.");
    } finally {
      onBusyChange("");
    }
  }

  async function removeInspectedShape(targetShapeId: string) {
    if (entity.projectId !== draftProjectId || draftProjectId !== projectId) {
      onWorkspaceMismatch();
      return;
    }
    const key = `rm-shape-${targetShapeId}`;
    if (confirmActionKey !== key) {
      setConfirmActionKey(key);
      return;
    }
    setConfirmActionKey("");
    onBusyChange(`rm-shape-${targetShapeId}`);
    onClearFeedback();
    try {
      await onSubmitChangeSet(
        [{ op: "removeShape", targetId: targetShapeId }],
        `Remove SHACL shape ${shortIri(targetShapeId)}`,
      );
      onNotice(`Removed SHACL shape ${shortIri(targetShapeId)}.`);
      await onRefreshAfterMutation(draftProjectId);
      await onReloadEntity(entity.iri, entityKind);
    } catch (reason) {
      onMutationError(reason, "Failed to remove SHACL shape.");
    } finally {
      onBusyChange("");
    }
  }

  const normalizedEditLang = editAnnotationLang.trim().toLowerCase();
  const activeLabelPredicate = selectedAnnotationPredicate || RDFS_LABEL;
  const editorDir = textDirectionForLang(editAnnotationLang);

  return (
    <section ref={sectionRef} className="collab-card full">
      <header>
        <div>
          <span className="step">03</span>
          <h2>
            Entity Inspector: {compactIri(entity.iri, baseIri)}{" "}
            {entity.deprecated ? <span className="og-sod-badge">owl:deprecated</span> : null}
          </h2>
        </div>
        <div className="og-row-wrap">
          {!entity.deprecated ? (
            <div className="og-row-xs">
              <button
                type="button"
                className={`btn ${confirmActionKey === `deprecate-${entity.iri}` ? "danger" : "secondary"} sm`}
                disabled={Boolean(busy) || !canModel}
                onClick={() => void deprecateInspectedEntity()}
              >
                {busy === "deprecate"
                  ? "Deprecating..."
                  : confirmActionKey === `deprecate-${entity.iri}`
                    ? "Confirm Deprecate?"
                    : "Deprecate Entity"}
              </button>
              {confirmActionKey === `deprecate-${entity.iri}` ? (
                <button
                  type="button"
                  className="btn secondary sm"
                  disabled={Boolean(busy)}
                  onClick={() => setConfirmActionKey("")}
                >
                  Cancel
                </button>
              ) : null}
            </div>
          ) : null}
          <button type="button" className="btn secondary sm" onClick={onClose}>
            Close Inspector
          </button>
        </div>
      </header>

      {errorAlert}

      <div className="collab-grid">
        <div className="og-stack-md">
          {sortedAnnotations.length > 0 ? (
            <div className="og-subpanel">
              <span className="og-strong-label">
                Multilingual Annotations ({sortedAnnotations.length}) — click @lang to load into editor
              </span>
              <div className="og-stack-xs">
                {sortedAnnotations.map((ann, idx) => {
                  const langTag = ann.language?.trim() || "";
                  const isSelected =
                    langTag.toLowerCase() === normalizedEditLang &&
                    (ann.predicate === activeLabelPredicate || ann.predicate === RDFS_COMMENT);
                  return (
                    <div key={`${ann.predicate}-${langTag}-${idx}`} className="og-annotation-row">
                      <span className="og-annotation-copy og-text-sm">
                        <code>{compactIri(ann.predicate, baseIri)}</code>
                        <span
                          lang={langTag || undefined}
                          dir={textDirectionForLang(langTag)}
                          className="og-bidi-isolate"
                        >
                          {ann.value}
                        </span>
                      </span>
                      <button
                        type="button"
                        className={`og-lang-chip${isSelected ? " active" : ""}`}
                        aria-pressed={isSelected}
                        aria-label={`Edit @${langTag || "untagged"} ${compactIri(ann.predicate, baseIri)}`}
                        onClick={() => {
                          const isComment = ann.predicate === RDFS_COMMENT;
                          const nextPred = isComment ? selectedAnnotationPredicate : ann.predicate;
                          if (!isComment) {
                            setSelectedAnnotationPredicate(ann.predicate);
                          }
                          setLabelDraftDirty(false);
                          setCommentDraftDirty(false);
                          hydrateAnnotationsForLang(langTag, nextPred);
                          if (isComment) {
                            setEditAnnotationComment(ann.value);
                          } else {
                            setEditAnnotationLabel(ann.value);
                          }
                        }}
                      >
                        {langTag ? `@${langTag}` : "untagged"}
                      </button>
                    </div>
                  );
                })}
              </div>
            </div>
          ) : null}

          <form onSubmit={(e) => void saveEntityAnnotations(e)} className="og-stack-sm">
            <fieldset className="og-fieldset-clean" disabled={!canModel}>
              <legend className="og-sr-only">Entity annotation editor</legend>
              <div className="og-grid-2">
                <div className="og-field">
                  <label htmlFor="inspector-label-predicate">Label Predicate</label>
                  <select
                    id="inspector-label-predicate"
                    value={selectedAnnotationPredicate}
                    onChange={(e) => {
                      const nextPred = e.target.value;
                      setSelectedAnnotationPredicate(nextPred);
                      if (!labelDraftDirty) {
                        const exactLabel = findExactLangAnnotation(
                          entity.annotations,
                          [nextPred],
                          editAnnotationLang,
                        );
                        setEditAnnotationLabel(exactLabel?.value || "");
                      }
                    }}
                  >
                    <option value={RDFS_LABEL}>rdfs:label</option>
                    <option value={SKOS_PREFLABEL}>skos:prefLabel</option>
                    <option value={SKOS_ALTLABEL}>skos:altLabel</option>
                    {customAnnotationPredicates.map((pred) => (
                      <option key={pred} value={pred}>
                        {compactIri(pred, baseIri)}
                      </option>
                    ))}
                  </select>
                </div>
                <div className="og-field">
                  <label htmlFor="inspector-lang-tag">Language (@lang)</label>
                  <input
                    id="inspector-lang-tag"
                    value={editAnnotationLang}
                    onChange={(e) => {
                      const nextLang = e.target.value;
                      setEditAnnotationLang(nextLang);
                      if (!labelDraftDirty) {
                        const exactLabel = findExactLangAnnotation(
                          entity.annotations,
                          [selectedAnnotationPredicate || RDFS_LABEL],
                          nextLang,
                        );
                        setEditAnnotationLabel(exactLabel?.value || "");
                      }
                      if (!commentDraftDirty) {
                        const exactComment = findExactLangAnnotation(
                          entity.annotations,
                          [RDFS_COMMENT],
                          nextLang,
                        );
                        setEditAnnotationComment(exactComment?.value || "");
                      }
                    }}
                    placeholder="en"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                  />
                </div>
              </div>
              <div className="og-field">
                <label htmlFor="inspector-rdfs-label">{compactIri(selectedAnnotationPredicate, baseIri)}</label>
                <input
                  id="inspector-rdfs-label"
                  dir={editorDir}
                  value={editAnnotationLabel}
                  onChange={(e) => {
                    setEditAnnotationLabel(e.target.value);
                    setLabelDraftDirty(true);
                  }}
                  placeholder="Update human-readable label"
                />
              </div>
              <div className="og-field">
                <label htmlFor="inspector-rdfs-comment">rdfs:comment</label>
                <input
                  id="inspector-rdfs-comment"
                  dir={editorDir}
                  value={editAnnotationComment}
                  onChange={(e) => {
                    setEditAnnotationComment(e.target.value);
                    setCommentDraftDirty(true);
                  }}
                  placeholder="Update definition / comment"
                />
              </div>
              <div>
                <button type="submit" className="btn secondary sm" disabled={Boolean(busy) || !canModel}>
                  {busy === "edit-ann" ? "Saving..." : "Commit Annotation Update"}
                </button>
              </div>
            </fieldset>
          </form>
        </div>

        <div className="og-stack-sm">
          <div className="og-strong-label">
            Asserted Axioms ({entity.outgoing.length}) &amp; Attached SHACL Shapes ({entity.shapes.length})
          </div>
          <div
            className="collab-list og-scroll-box-sm"
            tabIndex={0}
            role="region"
            aria-label="Asserted axioms and attached SHACL shapes"
          >
            {entity.outgoing.map((stmt, idx) => {
              const removable = buildRemoveAxiomPayload(stmt);
              const retractKey = `retract-${stmt.predicate}-${stmt.object}`;
              const predLabel = compactIri(stmt.predicate, baseIri);
              const objLabel = formatInspectorObject(stmt.object, baseIri);
              return (
                <article key={`${stmt.predicate}-${stmt.object}-${idx}`}>
                  <div>
                    <span>
                      <code title={stmt.predicate}>{predLabel}</code> →{" "}
                      <b title={stmt.object}>{objLabel}</b>
                    </span>
                    {removable ? (
                      <div className="og-row-xs">
                        <button
                          type="button"
                          className={`btn ${confirmActionKey === retractKey ? "danger" : "secondary"} sm`}
                          disabled={Boolean(busy) || !canModel}
                          aria-label={
                            confirmActionKey === retractKey
                              ? `Confirm Retract ${predLabel} ${objLabel}`
                              : `Retract ${predLabel} ${objLabel}`
                          }
                          onClick={() => void retractInspectedAxiom(stmt)}
                        >
                          {confirmActionKey === retractKey ? "Confirm Retract?" : "Retract"}
                        </button>
                        {confirmActionKey === retractKey ? (
                          <button
                            type="button"
                            className="btn secondary sm"
                            disabled={Boolean(busy)}
                            aria-label={`Cancel retract ${predLabel} ${objLabel}`}
                            onClick={() => setConfirmActionKey("")}
                          >
                            Cancel
                          </button>
                        ) : null}
                      </div>
                    ) : null}
                  </div>
                </article>
              );
            })}
            {entity.shapes.map((sh) => {
              const rmKey = `rm-shape-${sh.id}`;
              const shLabel = compactIri(sh.id, baseIri);
              return (
                <article key={sh.id}>
                  <div>
                    <span>
                      <b>SHACL {shLabel}</b> · path{" "}
                      <code>{compactIri(sh.path, baseIri)}</code>
                      {sh.minCount != null ? ` [${sh.minCount}..${sh.maxCount ?? "*"}]` : ""}
                    </span>
                    <div className="og-row-xs">
                      <button
                        type="button"
                        className={`btn ${confirmActionKey === rmKey ? "danger" : "secondary"} sm`}
                        disabled={Boolean(busy) || !canModel}
                        aria-label={
                          confirmActionKey === rmKey
                            ? `Confirm Remove Shape ${shLabel}`
                            : `Remove Shape ${shLabel}`
                        }
                        onClick={() => void removeInspectedShape(sh.id)}
                      >
                        {confirmActionKey === rmKey ? "Confirm Remove?" : "Remove Shape"}
                      </button>
                      {confirmActionKey === rmKey ? (
                        <button
                          type="button"
                          className="btn secondary sm"
                          disabled={Boolean(busy)}
                          aria-label={`Cancel remove shape ${shLabel}`}
                          onClick={() => setConfirmActionKey("")}
                        >
                          Cancel
                        </button>
                      ) : null}
                    </div>
                  </div>
                </article>
              );
            })}
          </div>
        </div>
      </div>
    </section>
  );
}
