// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

import static io.ontogate.ontology.collaboration.OntologyCollaborationModels.ConflictSuggestion;
import static io.ontogate.ontology.collaboration.OntologyCollaborationModels.MergeEvidence;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.shacl.vocabulary.SHACLM;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.changes.ChangeSetService;
import io.ontogate.ontology.changes.OntologyDiffService.SemanticDiff;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.temporal.ABoxTimelineService;

final class OntologyThreeWayMergeHelper {
    private static final Logger LOG = LoggerFactory.getLogger(OntologyThreeWayMergeHelper.class);
    static final Set<String> ENTITY_TYPES = Set.of(
        OWL2.Class.getURI(), OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(),
        OWL2.AnnotationProperty.getURI(), OWL2.NamedIndividual.getURI()
    );
    private static final Set<String> LIFECYCLE_ENTITY_TYPES = Set.of(
        OWL2.Class.getURI(), OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(),
        OWL2.AnnotationProperty.getURI(), OWL2.NamedIndividual.getURI(), RDFS.Datatype.getURI()
    );

    private static final String SLOT_COMPARE_ROOT = "urn:ontogate:merge-slot-root";
    private static final String SLOT_COMPARE_PRED = "urn:ontogate:merge-slot-pred";

    private final JdbcTemplate jdbc;
    private final ChangeSetService changes;

    OntologyThreeWayMergeHelper(JdbcTemplate jdbc, ChangeSetService changes) {
        this.jdbc = jdbc;
        this.changes = changes;
    }

    record LifecycleConflict(
        String entityIri, String slotKey, List<String> branchValues, List<String> targetValues,
        String branchRewrite, String targetRewrite, boolean branchRemoved, boolean targetRemoved
    ) {}

    boolean isDisjointBitemporalSlot(
        String subjectIri,
        String predicateIri,
        List<JsonNode> branchOps,
        List<JsonNode> mainlineOps
    ) {
        record WindowInterval(Instant start, Instant end) {}
        Instant now = ABoxTimelineService.normalizeMicros(Instant.now());
        List<WindowInterval> branchWindows = new ArrayList<>();
        for (JsonNode op : branchOps) {
            if (!operationTouchesSlot(op, subjectIri, predicateIri)) continue;
            String kind = op.path("op").asText("");
            if (!"addAxiom".equals(kind) && !"removeAxiom".equals(kind)) return false;
            JsonNode ax = op.path("axiom");
            if (!ax.hasNonNull("validFrom") && !ax.hasNonNull("validUntil")) return false;
            Instant vf = parseOptionalInstant(ax, "validFrom");
            Instant vu = parseOptionalInstant(ax, "validUntil");
            if ((ax.hasNonNull("validFrom") && vf == null) || (ax.hasNonNull("validUntil") && vu == null)) return false;
            branchWindows.add(new WindowInterval(vf != null ? vf : now, vu));
        }
        if (branchWindows.isEmpty()) return false;

        List<WindowInterval> mainlineWindows = new ArrayList<>();
        for (JsonNode op : mainlineOps) {
            if (!operationTouchesSlot(op, subjectIri, predicateIri)) continue;
            String kind = op.path("op").asText("");
            if (!"addAxiom".equals(kind) && !"removeAxiom".equals(kind)) return false;
            JsonNode ax = op.path("axiom");
            if (!ax.hasNonNull("validFrom") && !ax.hasNonNull("validUntil")) return false;
            Instant vf = parseOptionalInstant(ax, "validFrom");
            Instant vu = parseOptionalInstant(ax, "validUntil");
            if ((ax.hasNonNull("validFrom") && vf == null) || (ax.hasNonNull("validUntil") && vu == null)) return false;
            mainlineWindows.add(new WindowInterval(vf != null ? vf : now, vu));
        }
        if (mainlineWindows.isEmpty()) return false;

        for (WindowInterval bw : branchWindows) {
            for (WindowInterval mw : mainlineWindows) {
                if (ABoxTimelineService.validityIntervalsOverlap(bw.start(), bw.end(), mw.start(), mw.end())) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean operationTouchesSlot(JsonNode operation, String subjectIri, String predicateIri) {
        String slot = operationSlot(operation);
        if (("ONTOLOGY|" + subjectIri + "|" + predicateIri).equals(slot)) {
            return true;
        }
        String op = operation.path("op").asText("");
        return "importRdfModule".equals(op) || "renameIri".equals(op) || "mergeEntity".equals(op);
    }

    private static Instant parseOptionalInstant(JsonNode node, String field) {
        JsonNode raw = node.get(field);
        if (raw == null || raw.isNull() || raw.asText().isBlank()) return null;
        try {
            return ABoxTimelineService.normalizeMicros(OffsetDateTime.parse(raw.asText()).toInstant());
        } catch (RuntimeException ex) {
            LOG.debug("Ignoring unparseable optional instant for field {}: {}", field, ex.getMessage());
            return null;
        }
    }

    List<LifecycleConflict> detectLifecycleConflicts(
        String projectId,
        List<JsonNode> branchOps,
        ProjectState baseState,
        ProjectState branchState,
        ProjectState targetState,
        SemanticDiff branchDiff,
        SemanticDiff targetDiff
    ) {
        Model baseOnt = baseState.ontology();
        Model branchOnt = branchState.ontology();
        Model targetOnt = targetState.ontology();
        Set<String> baseDeclared = declaredEntities(baseOnt);
        Set<String> branchDeclared = declaredEntities(branchOnt);
        Set<String> targetDeclared = declaredEntities(targetOnt);

        List<String> activeBaseEntities = baseDeclared.stream()
            .filter(e -> !baseOnt.contains(baseOnt.createResource(e), DCTerms.isReplacedBy, (RDFNode) null))
            .sorted()
            .toList();
        if (activeBaseEntities.isEmpty()) return List.of();

        Map<String, String> directBranchRewrites = new LinkedHashMap<>();
        for (JsonNode op : branchOps) {
            String kind = op.path("op").asText("");
            if ("renameIri".equals(kind)) {
                String oldIri = op.path("iri").asText("");
                String newIri = op.path("newIri").asText("");
                if (!oldIri.isBlank() && !newIri.isBlank() && !oldIri.equals(newIri)) {
                    directBranchRewrites.put(oldIri, newIri);
                }
            } else if ("mergeEntity".equals(kind)) {
                String oldIri = op.path("iri").asText("");
                String newIri = op.path("targetIri").asText("");
                if (!oldIri.isBlank() && !newIri.isBlank() && !oldIri.equals(newIri)) {
                    directBranchRewrites.put(oldIri, newIri);
                }
            }
        }
        for (String e : activeBaseEntities) {
            String replaced = newlyReplacedBy(baseOnt, branchOnt, e);
            if (replaced != null) directBranchRewrites.putIfAbsent(e, replaced);
        }

        Map<String, String> directTargetRewrites = new LinkedHashMap<>();
        for (String e : activeBaseEntities) {
            String replaced = newlyReplacedBy(baseOnt, targetOnt, e);
            if (replaced != null) directTargetRewrites.put(e, replaced);
        }
        Map<String, String> dbTargetRewrites = new LinkedHashMap<>();
        jdbc.query(
            "SELECT old_iri, new_iri FROM ontology_reference_rewrites WHERE project_id=? AND status='ACTIVE' ORDER BY applied_at ASC, id ASC",
            rs -> {
                String oldIri = rs.getString("old_iri");
                String newIri = rs.getString("new_iri");
                if (!blank(oldIri) && !blank(newIri) && !oldIri.equals(newIri)) {
                    dbTargetRewrites.put(oldIri, newIri);
                }
            },
            projectId
        );

        List<LifecycleConflict> conflicts = new ArrayList<>();
        for (String e : activeBaseEntities) {
            String branchRewrite = resolveRewriteChain(e, directBranchRewrites, Map.of());
            if (branchRewrite != null && !branchDeclared.contains(branchRewrite)) branchRewrite = null;
            boolean branchRemoved = !branchDeclared.contains(e) || branchRewrite != null;

            String targetRewrite = null;
            boolean targetGainedReplaced = newlyReplacedBy(baseOnt, targetOnt, e) != null;
            if (!targetDeclared.contains(e) || targetGainedReplaced) {
                String candidateTarget = resolveRewriteChain(e, directTargetRewrites, dbTargetRewrites);
                if (candidateTarget != null && !candidateTarget.equals(e) && targetDeclared.contains(candidateTarget)) {
                    targetRewrite = candidateTarget;
                }
            }
            boolean targetRemoved = !targetDeclared.contains(e) || targetRewrite != null;
            String slotKey = "LIFECYCLE|" + e + "|ENTITY_LIFECYCLE";

            if (targetRewrite != null && branchRewrite != null && !targetRewrite.equals(branchRewrite)) {
                conflicts.add(new LifecycleConflict(
                    e, slotKey, List.of("REWRITE:" + branchRewrite), List.of("REWRITE:" + targetRewrite),
                    branchRewrite, targetRewrite, true, true
                ));
            } else if (targetRemoved && !branchRemoved && diffTouchesEntity(branchDiff, e)) {
                conflicts.add(new LifecycleConflict(
                    e, slotKey, List.of("MODIFIED"),
                    List.of(targetRewrite != null ? "REWRITE:" + targetRewrite : "REMOVED"),
                    null, targetRewrite, false, true
                ));
            } else if (branchRemoved && !targetRemoved && diffTouchesEntity(targetDiff, e)) {
                conflicts.add(new LifecycleConflict(
                    e, slotKey, List.of(branchRewrite != null ? "REWRITE:" + branchRewrite : "REMOVED"),
                    List.of("MODIFIED"),
                    branchRewrite, null, true, false
                ));
            } else if (targetRemoved && targetRewrite == null && branchRewrite != null) {
                conflicts.add(new LifecycleConflict(
                    e, slotKey, List.of("REWRITE:" + branchRewrite), List.of("REMOVED"),
                    branchRewrite, null, true, true
                ));
            } else if (branchRemoved && branchRewrite == null && targetRewrite != null) {
                conflicts.add(new LifecycleConflict(
                    e, slotKey, List.of("REMOVED"), List.of("REWRITE:" + targetRewrite),
                    null, targetRewrite, true, true
                ));
            }
        }
        return List.copyOf(conflicts);
    }

    void applyKeepBranchLifecyclePreOps(
        LifecycleConflict lc,
        Set<String> baseDeclared,
        Model baseOnt,
        Model simOntology,
        Model simShapes,
        Model branchOnt,
        SemanticDiff targetDiff,
        String defaultLang,
        Set<String> keepTargetDigests,
        List<JsonNode> filtered
    ) {
        String entityIri = lc.entityIri();
        var f = JsonNodeFactory.instance;
        if (lc.targetRemoved()) {
            String targetRewrite = lc.targetRewrite();
            if (targetRewrite != null
                && !baseDeclared.contains(targetRewrite)
                && simOntology.containsResource(simOntology.createResource(targetRewrite))
                && !simOntology.containsResource(simOntology.createResource(entityIri))) {
                JsonNode undoRename = f.objectNode().put("op", "renameIri").put("iri", targetRewrite).put("newIri", entityIri);
                try {
                    changes.applyOperationToModels(simOntology, simShapes, undoRename, defaultLang);
                    filtered.add(undoRename);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping undoRename pre-op for {} -> {}: {}", targetRewrite, entityIri, ex.getMessage());
                }
                String compareBranchEntity = lc.branchRewrite() != null ? lc.branchRewrite() : entityIri;
                retractNonBranchStatementsOnEntity(simOntology, simShapes, branchOnt, entityIri, compareBranchEntity, defaultLang, filtered);
            } else if (simOntology.contains(simOntology.createResource(entityIri), DCTerms.isReplacedBy, (RDFNode) null)) {
                var entityRes = simOntology.createResource(entityIri);
                String mergedInto = simOntology.listObjectsOfProperty(entityRes, DCTerms.isReplacedBy).toList().stream()
                    .filter(RDFNode::isURIResource)
                    .map(node -> node.asResource().getURI())
                    .filter(uri -> !entityIri.equals(uri))
                    .findFirst()
                    .orElse(targetRewrite);
                String compareBranchEntity = lc.branchRewrite() != null ? lc.branchRewrite() : entityIri;
                if (simOntology.contains(entityRes, OWL2.deprecated, (RDFNode) null)
                    && !branchOnt.contains(branchOnt.createResource(compareBranchEntity), OWL2.deprecated, (RDFNode) null)) {
                    JsonNode rmDep = f.objectNode().put("op", "removeAnnotation").put("iri", entityIri).put("predicate", OWL2.deprecated.getURI());
                    try {
                        changes.applyOperationToModels(simOntology, simShapes, rmDep, defaultLang);
                        filtered.add(rmDep);
                    } catch (RuntimeException ex) {
                        LOG.debug("Skipping owl:deprecated retraction on {}: {}", entityIri, ex.getMessage());
                    }
                }
                JsonNode rmRep = f.objectNode().put("op", "removeAnnotation").put("iri", entityIri).put("predicate", DCTerms.isReplacedBy.getURI());
                try {
                    changes.applyOperationToModels(simOntology, simShapes, rmRep, defaultLang);
                    filtered.add(rmRep);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping dct:isReplacedBy retraction on {}: {}", entityIri, ex.getMessage());
                }
                retractNonBranchStatementsOnEntity(simOntology, simShapes, branchOnt, entityIri, compareBranchEntity, defaultLang, filtered);
                if (mergedInto != null && !mergedInto.isBlank() && !mergedInto.equals(entityIri)) {
                    undoMergedTargetCopiedStatements(
                        baseOnt, simOntology, simShapes, branchOnt, entityIri, mergedInto, compareBranchEntity, defaultLang, keepTargetDigests, filtered
                    );
                }
            } else if (!declaredEntities(simOntology).contains(entityIri)) {
                var branchRes = branchOnt.createResource(entityIri);
                for (Statement st : branchOnt.listStatements(branchRes, RDF.type, (RDFNode) null).toList()) {
                    if (!st.getObject().isURIResource()) continue;
                    String entityType = entityTypeName(st.getObject().asResource().getURI());
                    if (entityType == null) continue;
                    JsonNode createOp = f.objectNode().put("op", "createEntity").put("entityType", entityType).put("iri", entityIri);
                    if (!isAlreadyConvergedOnSimulatedState(simOntology, simShapes, createOp, defaultLang)) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, createOp, defaultLang);
                            filtered.add(createOp);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping createEntity pre-op on {}: {}", entityIri, ex.getMessage());
                        }
                    }
                }
            }
            if (lc.branchRewrite() == null) {
                replayMissingBranchStatementsForRenamedEntity(
                    simOntology, simShapes, branchOnt, entityIri, defaultLang, keepTargetDigests, filtered
                );
            }
        } else if (lc.branchRemoved()) {
            String compareBranchEntity = lc.branchRewrite();
            if (compareBranchEntity != null) {
                retractNonBranchStatementsOnEntity(simOntology, simShapes, branchOnt, entityIri, compareBranchEntity, defaultLang, filtered);
            } else {
                // Branch removed entity directly while target modified it: retract target's added statements touching E
                Set<String> retractedAnnotationSlots = new HashSet<>();
                for (var addedChange : targetDiff.added()) {
                    boolean touches = entityIri.equals(addedChange.subject())
                        || ("IRI".equals(addedChange.objectType()) && entityIri.equals(addedChange.object()));
                    if (!touches || addedChange.subject().startsWith("_:")) continue;
                    var subj = simOntology.createResource(addedChange.subject());
                    var pred = simOntology.createProperty(addedChange.predicate());
                    for (Statement st : simOntology.listStatements(subj, pred, (RDFNode) null).toList()) {
                        if (entityIri.equals(addedChange.subject())
                            || (st.getObject().isURIResource() && entityIri.equals(st.getObject().asResource().getURI()))) {
                            JsonNode rmOp = buildRetractionOperation(simOntology, List.of(), addedChange.subject(), addedChange.predicate(), st.getObject(), retractedAnnotationSlots);
                            if (rmOp != null && !isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmOp, defaultLang)) {
                                try {
                                    changes.applyOperationToModels(simOntology, simShapes, rmOp, defaultLang);
                                    filtered.add(rmOp);
                                } catch (RuntimeException ex) {
                                    LOG.debug("Skipping target-diff retraction on {}: {}", addedChange.subject(), ex.getMessage());
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Undoes outgoing and incoming statements (including blank-node OWL class expressions) that mainline's
     * {@code mergeEntity(sourceIri -> mergedInto)} copied or rewrote onto {@code mergedInto}, preserving
     * statements already present on {@code mergedInto} in {@code baseOnt} and restoring incoming links to
     * {@code sourceIri} that survive on the branch (as {@code branchSourceIri}).
     */
    void undoMergedTargetCopiedStatements(
        Model baseOnt,
        Model simOntology,
        Model simShapes,
        Model branchOnt,
        String sourceIri,
        String mergedInto,
        String branchSourceIri,
        String defaultLang,
        Set<String> keepTargetDigests,
        List<JsonNode> filtered
    ) {
        var f = JsonNodeFactory.instance;
        var baseSourceRes = baseOnt.createResource(sourceIri);
        var baseTargetRes = baseOnt.createResource(mergedInto);
        var simTargetRes = simOntology.createResource(mergedInto);
        var simSourceRes = simOntology.createResource(sourceIri);
        var branchTargetRes = branchOnt.createResource(mergedInto);
        String effectiveBranchSource = (branchSourceIri != null && !branchSourceIri.isBlank()) ? branchSourceIri : sourceIri;

        // 1. Retract outgoing statements copied from sourceIri onto mergedInto
        Set<String> handledAnnotPreds = new HashSet<>();
        Set<String> handledBlankNodePreds = new HashSet<>();
        for (Statement st : simOntology.listStatements(simTargetRes, null, (RDFNode) null).toList()) {
            var pred = st.getPredicate();
            String predUri = pred.getURI();
            RDFNode obj = st.getObject();
            if (RDF.type.equals(pred) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) {
                continue;
            }
            boolean wasOnBaseSource = modelHasSlotValue(baseOnt, baseSourceRes, pred, simOntology, obj)
                || (obj.isURIResource() && mergedInto.equals(obj.asResource().getURI())
                    && baseOnt.contains(baseSourceRes, pred, baseSourceRes))
                || (obj.isAnon() && modelHasSlotValueWithRewrite(baseOnt, baseSourceRes, pred, simOntology, obj, sourceIri, mergedInto));
            if (!wasOnBaseSource) continue;
            if (modelHasSlotValue(baseOnt, baseTargetRes, pred, simOntology, obj)) continue;
            if (modelHasSlotValue(branchOnt, branchTargetRes, pred, simOntology, obj)) continue;

            if (obj.isAnon()) {
                if (handledBlankNodePreds.add(predUri)) {
                    List<JsonNode> restoreOps = new ArrayList<>();
                    for (Statement cur : simOntology.listStatements(simTargetRes, pred, (RDFNode) null).toList()) {
                        RDFNode curObj = cur.getObject();
                        boolean curOnBaseSrc = modelHasSlotValue(baseOnt, baseSourceRes, pred, simOntology, curObj)
                            || (curObj.isURIResource() && mergedInto.equals(curObj.asResource().getURI())
                                && baseOnt.contains(baseSourceRes, pred, baseSourceRes))
                            || (curObj.isAnon() && modelHasSlotValueWithRewrite(baseOnt, baseSourceRes, pred, simOntology, curObj, sourceIri, mergedInto));
                        boolean copiedFromSrc = curOnBaseSrc
                            && !modelHasSlotValue(baseOnt, baseTargetRes, pred, simOntology, curObj)
                            && !modelHasSlotValue(branchOnt, branchTargetRes, pred, simOntology, curObj);
                        if (!copiedFromSrc) {
                            JsonNode restoreOp = buildPreservedSlotRestoreOp(simOntology, mergedInto, pred, curObj);
                            if (restoreOp != null) restoreOps.add(restoreOp);
                        }
                    }
                    JsonNode rmSlot = f.objectNode()
                        .put("op", "removeAnnotation")
                        .put("iri", mergedInto)
                        .put("predicate", predUri);
                    if (!isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmSlot, defaultLang)) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, rmSlot, defaultLang);
                            filtered.add(rmSlot);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping blank-node slot retraction on {} {}: {}", mergedInto, predUri, ex.getMessage());
                        }
                    }
                    for (JsonNode restoreOp : restoreOps) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, restoreOp, defaultLang);
                            filtered.add(restoreOp);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping blank-node slot restore on {} {}: {}", mergedInto, predUri, ex.getMessage());
                        }
                    }
                }
                continue;
            }

            boolean isDataProp = simOntology.contains(simOntology.createResource(predUri), RDF.type, OWL2.DatatypeProperty);
            if (obj.isLiteral() && !isDataProp) {
                var lit = obj.asLiteral();
                String lang = lit.getLanguage();
                boolean hasLang = lang != null && !lang.isBlank();
                List<Statement> baseTargetAnnots = baseOnt.listStatements(baseTargetRes, pred, (RDFNode) null).toList();
                boolean baseTargetSharesLang = hasLang && baseTargetAnnots.stream()
                    .anyMatch(b -> b.getObject().isLiteral() && lang.equalsIgnoreCase(b.getObject().asLiteral().getLanguage()));
                if (hasLang && !baseTargetSharesLang) {
                    JsonNode rmAnnot = f.objectNode()
                        .put("op", "removeAnnotation")
                        .put("iri", mergedInto)
                        .put("predicate", predUri)
                        .put("language", lang);
                    if (!isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmAnnot, defaultLang)) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, rmAnnot, defaultLang);
                            filtered.add(rmAnnot);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping language annotation retraction on {} {}: {}", mergedInto, predUri, ex.getMessage());
                        }
                    }
                } else if (handledAnnotPreds.add(predUri)) {
                    List<Statement> preservedAnnots = simOntology.listStatements(simTargetRes, pred, (RDFNode) null).toList().stream()
                        .filter(cur -> {
                            RDFNode curObj = cur.getObject();
                            boolean copiedFromSrc = modelHasSlotValue(baseOnt, baseSourceRes, pred, simOntology, curObj)
                                && !modelHasSlotValue(baseOnt, baseTargetRes, pred, simOntology, curObj)
                                && !modelHasSlotValue(branchOnt, branchTargetRes, pred, simOntology, curObj);
                            return !copiedFromSrc;
                        })
                        .toList();
                    JsonNode rmAnnot = f.objectNode()
                        .put("op", "removeAnnotation")
                        .put("iri", mergedInto)
                        .put("predicate", predUri);
                    if (!isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmAnnot, defaultLang)) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, rmAnnot, defaultLang);
                            filtered.add(rmAnnot);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping annotation slot retraction on {} {}: {}", mergedInto, predUri, ex.getMessage());
                        }
                    }
                    // Restore mergedInto's own original and mainline-added annotations on this predicate
                    for (Statement kept : preservedAnnots) {
                        JsonNode restoreOp = buildAdditionOperation(simOntology, mergedInto, predUri, kept.getObject());
                        if (restoreOp != null) {
                            try {
                                changes.applyOperationToModels(simOntology, simShapes, restoreOp, defaultLang);
                                filtered.add(restoreOp);
                            } catch (RuntimeException ex) {
                                LOG.debug("Skipping annotation restore on {} {}: {}", mergedInto, predUri, ex.getMessage());
                            }
                        }
                    }
                }
                continue;
            }

            List<Statement> branchTargetPredStmts = branchOnt.listStatements(branchTargetRes, pred, (RDFNode) null).toList();
            JsonNode rmOp = buildRetractionOperation(simOntology, branchTargetPredStmts, mergedInto, predUri, obj, new HashSet<>());
            if (rmOp != null && !isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmOp, defaultLang)) {
                try {
                    changes.applyOperationToModels(simOntology, simShapes, rmOp, defaultLang);
                    filtered.add(rmOp);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping outgoing statement retraction on {} {}: {}", mergedInto, predUri, ex.getMessage());
                }
            }
        }

        // 2. Retract incoming URI-subject statements (s, p, mergedInto) copied from (s, p, sourceIri) and restore branch (s, p, sourceIri)
        var branchSourceRes = branchOnt.createResource(effectiveBranchSource);
        for (Statement st : simOntology.listStatements(null, null, simTargetRes).toList()) {
            if (!st.getSubject().isURIResource()) continue;
            String subjIri = st.getSubject().getURI();
            if (sourceIri.equals(subjIri) || mergedInto.equals(subjIri)) continue;
            var pred = st.getPredicate();
            String predUri = pred.getURI();
            if (keepTargetDigests != null && keepTargetDigests.contains(digest("ONTOLOGY|" + subjIri + "|" + predUri))) continue;
            var baseSubj = baseOnt.createResource(subjIri);
            if (!baseOnt.contains(baseSubj, pred, baseSourceRes)) continue;
            if (baseOnt.contains(baseSubj, pred, baseTargetRes)) continue;
            if (branchOnt.contains(branchOnt.createResource(subjIri), pred, branchTargetRes)) continue;

            JsonNode rmOp = buildRetractionOperation(simOntology, List.of(), subjIri, predUri, simTargetRes, new HashSet<>());
            if (rmOp != null && !isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmOp, defaultLang)) {
                try {
                    changes.applyOperationToModels(simOntology, simShapes, rmOp, defaultLang);
                    filtered.add(rmOp);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping incoming retraction on {} {}: {}", subjIri, predUri, ex.getMessage());
                }
            }
            var branchSubj = branchOnt.createResource(subjIri);
            if (branchOnt.contains(branchSubj, pred, branchSourceRes)
                && !simOntology.contains(simOntology.createResource(subjIri), pred, simSourceRes)) {
                JsonNode addOp = buildAdditionOperation(baseOnt, subjIri, predUri, baseSourceRes);
                if (addOp != null) {
                    try {
                        changes.applyOperationToModels(simOntology, simShapes, addOp, defaultLang);
                        filtered.add(addOp);
                    } catch (RuntimeException ex) {
                        LOG.debug("Skipping incoming restore on {} {}: {}", subjIri, predUri, ex.getMessage());
                    }
                }
            }
        }

        // 3. Undo mainline mergeEntity rewrites inside blank-node expressions (e.g. owl:Restriction, owl:intersectionOf)
        Deque<Resource> blankQueue = new ArrayDeque<>();
        Set<Resource> visitedBlanks = new HashSet<>();
        for (Statement st : simOntology.listStatements(null, null, simTargetRes).toList()) {
            if (st.getSubject().isAnon() && visitedBlanks.add(st.getSubject())) {
                blankQueue.addLast(st.getSubject());
            }
        }
        Property simTargetPred = simOntology.createProperty(mergedInto);
        for (Statement st : simOntology.listStatements(null, simTargetPred, (RDFNode) null).toList()) {
            if (st.getSubject().isAnon() && visitedBlanks.add(st.getSubject())) {
                blankQueue.addLast(st.getSubject());
            }
        }
        Map<String, Map.Entry<String, Property>> affectedRootSlots = new LinkedHashMap<>();
        while (!blankQueue.isEmpty() && visitedBlanks.size() < 1024) {
            Resource curBlank = blankQueue.removeFirst();
            for (Statement inStmt : simOntology.listStatements(null, null, curBlank).toList()) {
                Resource inSubj = inStmt.getSubject();
                if (inSubj.isAnon()) {
                    if (visitedBlanks.add(inSubj)) blankQueue.addLast(inSubj);
                    continue;
                }
                if (!inSubj.isURIResource()) continue;
                String uriSubj = inSubj.getURI();
                if (sourceIri.equals(uriSubj) || mergedInto.equals(uriSubj)) continue;
                Property rootPred = inStmt.getPredicate();
                String rootPredUri = rootPred.getURI();
                if (keepTargetDigests != null && keepTargetDigests.contains(digest("ONTOLOGY|" + uriSubj + "|" + rootPredUri))) {
                    continue;
                }
                Resource baseSubj = baseOnt.createResource(uriSubj);
                Resource branchSubj = branchOnt.createResource(uriSubj);
                if (!modelHasSlotValueWithRewrite(baseOnt, baseSubj, rootPred, simOntology, curBlank, sourceIri, mergedInto)) continue;
                if (modelHasSlotValue(baseOnt, baseSubj, rootPred, simOntology, curBlank)) continue;
                if (modelHasSlotValue(branchOnt, branchSubj, rootPred, simOntology, curBlank)) continue;
                affectedRootSlots.putIfAbsent(uriSubj + "|" + rootPredUri, Map.entry(uriSubj, rootPred));
            }
        }
        for (Map.Entry<String, Property> slotEntry : affectedRootSlots.values()) {
            String uriSubj = slotEntry.getKey();
            Property rootPred = slotEntry.getValue();
            String predUri = rootPred.getURI();
            Resource simSubj = simOntology.createResource(uriSubj);
            Resource baseSubj = baseOnt.createResource(uriSubj);
            Resource branchSubj = branchOnt.createResource(uriSubj);
            List<Statement> baseSlotStmts = baseOnt.listStatements(baseSubj, rootPred, (RDFNode) null).toList();
            List<Statement> branchSlotStmts = branchOnt.listStatements(branchSubj, rootPred, (RDFNode) null).toList();
            List<JsonNode> restoreOps = new ArrayList<>();
            for (Statement cur : simOntology.listStatements(simSubj, rootPred, (RDFNode) null).toList()) {
                RDFNode curObj = cur.getObject();
                boolean isRewrittenBlank = curObj.isAnon()
                    && modelHasSlotValueWithRewrite(baseOnt, baseSubj, rootPred, simOntology, curObj, sourceIri, mergedInto)
                    && !modelHasSlotValue(baseOnt, baseSubj, rootPred, simOntology, curObj)
                    && !modelHasSlotValue(branchOnt, branchSubj, rootPred, simOntology, curObj);
                if (!isRewrittenBlank) {
                    JsonNode keepOp = buildPreservedSlotRestoreOp(simOntology, uriSubj, rootPred, curObj);
                    if (keepOp != null) restoreOps.add(keepOp);
                    continue;
                }
                for (Statement baseSt : baseSlotStmts) {
                    if (!baseSt.getObject().isAnon()) continue;
                    if (!slotValueMatches(baseOnt, baseSt.getObject(), simOntology, curObj, sourceIri, mergedInto)) continue;
                    boolean presentOnBranch = branchSlotStmts.stream().anyMatch(b ->
                        b.getObject().isAnon()
                            && slotValueMatches(baseOnt, baseSt.getObject(), branchOnt, b.getObject(), sourceIri, effectiveBranchSource)
                    );
                    if (presentOnBranch) {
                        JsonNode restoreBaseOp = buildAdditionOperation(baseOnt, uriSubj, predUri, baseSt.getObject());
                        if (restoreBaseOp != null) restoreOps.add(restoreBaseOp);
                    }
                    break;
                }
            }
            JsonNode rmSlot = f.objectNode()
                .put("op", "removeAnnotation")
                .put("iri", uriSubj)
                .put("predicate", predUri);
            if (!isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmSlot, defaultLang)) {
                try {
                    changes.applyOperationToModels(simOntology, simShapes, rmSlot, defaultLang);
                    filtered.add(rmSlot);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping incoming blank-node slot retraction on {} {}: {}", uriSubj, predUri, ex.getMessage());
                }
            }
            for (JsonNode restoreOp : restoreOps) {
                try {
                    changes.applyOperationToModels(simOntology, simShapes, restoreOp, defaultLang);
                    filtered.add(restoreOp);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping incoming blank-node slot restore on {} {}: {}", uriSubj, predUri, ex.getMessage());
                }
            }
        }
    }

    private static JsonNode buildPreservedSlotRestoreOp(Model sourceModel, String subjectIri, Property predicate, RDFNode obj) {
        if (RDF.type.equals(predicate) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) {
            String ttl = "<" + subjectIri + "> <" + RDF.type.getURI() + "> <" + obj.asResource().getURI() + "> .\n";
            return JsonNodeFactory.instance.objectNode().put("op", "importRdfModule").put("turtle", ttl);
        }
        return buildAdditionOperation(sourceModel, subjectIri, predicate.getURI(), obj);
    }

    private static boolean modelHasSlotValue(Model model, Resource subject, Property predicate, Model valueModel, RDFNode value) {
        return model.listStatements(subject, predicate, (RDFNode) null).toList().stream()
            .anyMatch(st -> slotValueMatches(model, st.getObject(), valueModel, value));
    }

    private static boolean modelHasSlotValueWithRewrite(
        Model model, Resource subject, Property predicate, Model valueModel, RDFNode value,
        String rewriteFromIri, String rewriteToIri
    ) {
        return model.listStatements(subject, predicate, (RDFNode) null).toList().stream()
            .anyMatch(st -> slotValueMatches(model, st.getObject(), valueModel, value, rewriteFromIri, rewriteToIri));
    }

    static boolean slotValueMatches(Model leftModel, RDFNode leftObj, Model rightModel, RDFNode rightObj) {
        return slotValueMatches(leftModel, leftObj, rightModel, rightObj, null, null);
    }

    private static boolean slotValueMatches(
        Model leftModel, RDFNode leftObj, Model rightModel, RDFNode rightObj,
        String rewriteLeftFromIri, String rewriteLeftToIri
    ) {
        if (leftObj == null || rightObj == null) return false;
        if (!leftObj.isAnon() && !rightObj.isAnon()) {
            return ABoxTimelineService.nodesValueEqual(leftObj.asNode(), rightObj.asNode());
        }
        if (!leftObj.isAnon() || !rightObj.isAnon()) return false;
        Model mLeft = extractBlankNodeSubgraph(leftModel, SLOT_COMPARE_ROOT, SLOT_COMPARE_PRED, leftObj.asResource(), rewriteLeftFromIri, rewriteLeftToIri);
        Model mRight = extractBlankNodeSubgraph(rightModel, SLOT_COMPARE_ROOT, SLOT_COMPARE_PRED, rightObj.asResource(), null, null);
        return mLeft.isIsomorphicWith(mRight);
    }

    private static Model extractBlankNodeSubgraph(
        Model sourceModel, String rootSubjectIri, String rootPredicateIri, Resource rootAnon,
        String rewriteFromIri, String rewriteToIri
    ) {
        Model sub = ModelFactory.createDefaultModel();
        if (sourceModel == null || rootAnon == null || !rootAnon.isAnon()) return sub;
        sub.add(sub.createResource(rootSubjectIri), sub.createProperty(rootPredicateIri), rootAnon);
        Set<Resource> visited = new HashSet<>();
        Deque<Resource> queue = new ArrayDeque<>();
        visited.add(rootAnon);
        queue.addLast(rootAnon);
        while (!queue.isEmpty() && visited.size() < 256) {
            Resource cur = queue.removeFirst();
            for (Statement st : sourceModel.listStatements(cur, null, (RDFNode) null).toList()) {
                Property pred = st.getPredicate();
                if (rewriteFromIri != null && rewriteFromIri.equals(pred.getURI())) {
                    pred = sub.createProperty(rewriteToIri);
                }
                RDFNode obj = st.getObject();
                if (rewriteFromIri != null && obj.isURIResource() && rewriteFromIri.equals(obj.asResource().getURI())) {
                    obj = sub.createResource(rewriteToIri);
                }
                sub.add(cur, pred, obj);
                if (obj.isAnon() && visited.add(obj.asResource())) {
                    queue.addLast(obj.asResource());
                }
            }
        }
        return sub;
    }

    void retractNonBranchStatementsOnEntity(
        Model simOntology,
        Model simShapes,
        Model branchOnt,
        String simEntityIri,
        String branchEntityIri,
        String defaultLang,
        List<JsonNode> filtered
    ) {
        var f = JsonNodeFactory.instance;
        var simSubj = simOntology.createResource(simEntityIri);
        var branchSubj = branchOnt.createResource(branchEntityIri);
        List<Statement> simStmts = simOntology.listStatements(simSubj, null, (RDFNode) null).toList();
        Set<String> retractedAnnotationPreds = new HashSet<>();
        Set<String> retractedBlankNodePreds = new HashSet<>();
        for (Statement st : simStmts) {
            String predUri = st.getPredicate().getURI();
            RDFNode obj = st.getObject();
            if (RDF.type.equals(st.getPredicate()) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) {
                continue;
            }
            List<Statement> branchPredStmts = branchOnt.listStatements(branchSubj, st.getPredicate(), (RDFNode) null).toList();
            boolean presentOnBranch = branchPredStmts.stream()
                .anyMatch(b -> slotValueMatches(branchOnt, b.getObject(), simOntology, obj));
            if (presentOnBranch) continue;
            if (obj.isAnon()) {
                if (retractedBlankNodePreds.add(predUri)) {
                    List<JsonNode> restoreOps = new ArrayList<>();
                    for (Statement cur : simOntology.listStatements(simSubj, st.getPredicate(), (RDFNode) null).toList()) {
                        boolean keep = branchPredStmts.stream()
                            .anyMatch(b -> slotValueMatches(branchOnt, b.getObject(), simOntology, cur.getObject()));
                        if (keep) {
                            JsonNode restoreOp = buildAdditionOperation(simOntology, simEntityIri, predUri, cur.getObject());
                            if (restoreOp != null) restoreOps.add(restoreOp);
                        }
                    }
                    JsonNode rmSlot = f.objectNode()
                        .put("op", "removeAnnotation")
                        .put("iri", simEntityIri)
                        .put("predicate", predUri);
                    if (!isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmSlot, defaultLang)) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, rmSlot, defaultLang);
                            filtered.add(rmSlot);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping non-branch blank-node slot retraction on {} {}: {}", simEntityIri, predUri, ex.getMessage());
                        }
                    }
                    for (JsonNode restoreOp : restoreOps) {
                        try {
                            changes.applyOperationToModels(simOntology, simShapes, restoreOp, defaultLang);
                            filtered.add(restoreOp);
                        } catch (RuntimeException ex) {
                            LOG.debug("Skipping non-branch blank-node slot restore on {} {}: {}", simEntityIri, predUri, ex.getMessage());
                        }
                    }
                }
                continue;
            }
            Set<String> perPredMarker = new HashSet<>();
            if (retractedAnnotationPreds.contains(predUri)) perPredMarker.add("*");
            JsonNode rmOp = buildRetractionOperation(simOntology, branchPredStmts, simEntityIri, predUri, obj, perPredMarker);
            if (perPredMarker.contains("*")) retractedAnnotationPreds.add(predUri);
            if (rmOp != null && !isAlreadyConvergedOnSimulatedState(simOntology, simShapes, rmOp, defaultLang)) {
                try {
                    changes.applyOperationToModels(simOntology, simShapes, rmOp, defaultLang);
                    filtered.add(rmOp);
                } catch (RuntimeException ex) {
                    LOG.debug("Skipping non-branch statement retraction on {} {}: {}", simEntityIri, predUri, ex.getMessage());
                }
            }
        }
    }

    static Set<String> declaredEntities(Model model) {
        Set<String> entities = new LinkedHashSet<>();
        if (model == null) return entities;
        model.listStatements(null, RDF.type, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource()
                && st.getObject().isURIResource()
                && LIFECYCLE_ENTITY_TYPES.contains(st.getObject().asResource().getURI())) {
                entities.add(st.getSubject().getURI());
            }
        });
        return entities;
    }

    private static String newlyReplacedBy(Model baseOnt, Model sideOnt, String entityIri) {
        if (baseOnt.contains(baseOnt.createResource(entityIri), DCTerms.isReplacedBy, (RDFNode) null)) {
            return null;
        }
        return sideOnt.listObjectsOfProperty(sideOnt.createResource(entityIri), DCTerms.isReplacedBy).toList().stream()
            .filter(RDFNode::isURIResource)
            .map(node -> node.asResource().getURI())
            .filter(uri -> !entityIri.equals(uri))
            .findFirst()
            .orElse(null);
    }

    private static String resolveRewriteChain(String start, Map<String, String> primary, Map<String, String> secondary) {
        String cur = start;
        for (int hop = 0; hop < 16; hop++) {
            String next = primary.get(cur);
            if (next == null) next = secondary.get(cur);
            if (next == null || next.equals(cur)) break;
            cur = next;
        }
        return cur.equals(start) ? null : cur;
    }

    private static boolean diffTouchesEntity(SemanticDiff diff, String entityIri) {
        return Stream.concat(diff.added().stream(), diff.removed().stream()).anyMatch(ch ->
            entityIri.equals(ch.subject())
                || entityIri.equals(ch.predicate())
                || ("IRI".equals(ch.objectType()) && entityIri.equals(ch.object()))
        );
    }

    private static String entityTypeName(String typeUri) {
        if (OWL2.Class.getURI().equals(typeUri)) return "Class";
        if (OWL2.ObjectProperty.getURI().equals(typeUri)) return "ObjectProperty";
        if (OWL2.DatatypeProperty.getURI().equals(typeUri)) return "DatatypeProperty";
        if (OWL2.AnnotationProperty.getURI().equals(typeUri)) return "AnnotationProperty";
        if (OWL2.NamedIndividual.getURI().equals(typeUri)) return "NamedIndividual";
        return null;
    }

    static boolean referencesDroppedRenameTarget(
        JsonNode operation, Set<String> droppedRenameTargets, Set<String> keptCreatedIris, Model targetOntology
    ) {
        Set<String> refs = collectReferencedIris(operation);
        for (String ref : refs) {
            if (droppedRenameTargets.contains(ref)
                && !keptCreatedIris.contains(ref)
                && !targetOntology.containsResource(targetOntology.createResource(ref))) {
                return true;
            }
        }
        return false;
    }

    static Set<String> collectReferencedIris(JsonNode operation) {
        Set<String> refs = new HashSet<>();
        if (operation == null || !operation.isObject()) return refs;
        for (String f : List.of("iri", "newIri", "targetIri", "oldParentIri", "newParentIri", "ontologyIri", "targetId")) {
            if (operation.hasNonNull(f) && operation.get(f).isTextual()) {
                refs.add(operation.get(f).asText());
            }
        }
        JsonNode ax = operation.get("axiom");
        if (ax != null && ax.isObject()) {
            for (String f : List.of(
                "subClass", "superClass", "classIri", "equivalentClass", "disjointClass",
                "property", "subProperty", "superProperty", "inverseProperty",
                "domain", "range", "individual", "subject", "object"
            )) {
                if (ax.hasNonNull(f)) {
                    JsonNode fn = ax.get(f);
                    if (fn.isTextual()) refs.add(fn.asText());
                    else if (fn.isObject() && fn.hasNonNull("iri")) refs.add(fn.get("iri").asText());
                }
            }
            for (String arrField : List.of("classes", "properties", "individuals")) {
                if (ax.has(arrField) && ax.get(arrField).isArray()) {
                    for (JsonNode item : ax.get(arrField)) {
                        if (item.isTextual()) refs.add(item.asText());
                    }
                }
            }
        }
        JsonNode shape = operation.get("shape");
        if (shape != null && shape.isObject()) {
            for (String f : List.of("id", "targetClass", "path", "classIri", "datatype")) {
                if (shape.hasNonNull(f) && shape.get(f).isTextual()) {
                    refs.add(shape.get(f).asText());
                }
            }
            if (shape.has("properties") && shape.get("properties").isArray()) {
                for (JsonNode prop : shape.get("properties")) {
                    if (prop != null && prop.isObject()) {
                        for (String f : List.of("path", "classIri", "datatype")) {
                            if (prop.hasNonNull(f) && prop.get(f).isTextual()) refs.add(prop.get(f).asText());
                        }
                    }
                }
            }
        }
        return refs;
    }

    void replayMissingBranchStatementsForRenamedEntity(
        Model simOntology,
        Model simShapes,
        Model branchOntology,
        String newIri,
        String defaultLang,
        Set<String> keepTargetDigests,
        List<JsonNode> filtered
    ) {
        var branchSubj = branchOntology.createResource(newIri);
        var simSubj = simOntology.createResource(newIri);
        for (Statement st : branchOntology.listStatements(branchSubj, null, (RDFNode) null).toList()) {
            String predUri = st.getPredicate().getURI();
            RDFNode obj = st.getObject();
            if (RDF.type.equals(st.getPredicate()) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) {
                continue;
            }
            if (keepTargetDigests.contains(digest("ONTOLOGY|" + newIri + "|" + predUri))) {
                continue;
            }
            boolean alreadyPresent = simOntology.listStatements(simSubj, st.getPredicate(), (RDFNode) null).toList().stream()
                .anyMatch(existing -> slotValueMatches(simOntology, existing.getObject(), branchOntology, obj));
            if (alreadyPresent) continue;
            JsonNode addOp = buildAdditionOperation(branchOntology, newIri, predUri, obj);
            if (addOp == null) continue;
            try {
                changes.applyOperationToModels(simOntology, simShapes, addOp, defaultLang);
                filtered.add(addOp);
            } catch (RuntimeException ex) {
                LOG.debug("Skipping missing branch statement replay on {} {}: {}", newIri, predUri, ex.getMessage());
            }
        }
    }

    static JsonNode buildAdditionOperation(Model branchOnt, String subjectIri, String predicateIri, RDFNode obj) {
        var f = JsonNodeFactory.instance;
        var subjRes = branchOnt.createResource(subjectIri);
        var predRes = branchOnt.createResource(predicateIri);
        boolean isDataProp = branchOnt.contains(predRes, RDF.type, OWL2.DatatypeProperty);
        boolean isObjProp = branchOnt.contains(predRes, RDF.type, OWL2.ObjectProperty);
        boolean isSubjDataProp = branchOnt.contains(subjRes, RDF.type, OWL2.DatatypeProperty);

        if (obj.isLiteral()) {
            var lit = obj.asLiteral();
            String lang = lit.getLanguage();
            String dt = lit.getDatatypeURI();
            if (isDataProp) {
                var axiom = f.objectNode()
                    .put("type", "DataPropertyAssertion")
                    .put("subject", subjectIri)
                    .put("property", predicateIri)
                    .put("value", lit.getLexicalForm());
                if (lang != null && !lang.isBlank()) axiom.put("language", lang);
                else if (dt != null && !dt.isBlank()) axiom.put("datatype", dt);
                var op = f.objectNode();
                op.put("op", "addAxiom");
                op.set("axiom", axiom);
                return op;
            }
            var op = f.objectNode()
                .put("op", "setAnnotation")
                .put("iri", subjectIri)
                .put("predicate", predicateIri)
                .put("value", lit.getLexicalForm());
            if (lang != null && !lang.isBlank()) {
                op.put("language", lang);
            } else if (dt != null && !dt.isBlank() && !XSD.xstring.getURI().equals(dt)) {
                op.put("datatype", dt);
            } else {
                op.putNull("language");
            }
            return op;
        }
        if (obj.isURIResource()) {
            String objIri = obj.asResource().getURI();
            var axiom = f.objectNode();
            if (RDFS.subClassOf.getURI().equals(predicateIri)) {
                axiom.put("type", "SubClassOf").put("subClass", subjectIri).put("superClass", objIri);
            } else if (OWL2.equivalentClass.getURI().equals(predicateIri)) {
                axiom.put("type", "EquivalentClasses").put("classIri", subjectIri).put("equivalentClass", objIri);
            } else if (OWL2.disjointWith.getURI().equals(predicateIri)) {
                axiom.put("type", "DisjointClasses").put("classIri", subjectIri).put("disjointClass", objIri);
            } else if (RDFS.subPropertyOf.getURI().equals(predicateIri)) {
                axiom.put("type", isSubjDataProp ? "SubDataPropertyOf" : "SubObjectPropertyOf")
                    .put("subProperty", subjectIri).put("superProperty", objIri);
            } else if (RDFS.domain.getURI().equals(predicateIri)) {
                axiom.put("type", isSubjDataProp ? "DatatypePropertyDomain" : "ObjectPropertyDomain")
                    .put("property", subjectIri).put("domain", objIri);
            } else if (RDFS.range.getURI().equals(predicateIri)) {
                axiom.put("type", isSubjDataProp ? "DatatypePropertyRange" : "ObjectPropertyRange")
                    .put("property", subjectIri).put("range", objIri);
            } else if (OWL2.inverseOf.getURI().equals(predicateIri)) {
                axiom.put("type", "InverseObjectProperties").put("property", subjectIri).put("inverseProperty", objIri);
            } else if (RDF.type.getURI().equals(predicateIri)) {
                if (OWL2.FunctionalProperty.getURI().equals(objIri) && isSubjDataProp) {
                    axiom.put("type", "DatatypePropertyCharacteristic").put("property", subjectIri).put("characteristic", objIri);
                } else if (Set.of(
                    OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
                    OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(),
                    OWL2.AsymmetricProperty.getURI(), OWL2.ReflexiveProperty.getURI(),
                    OWL2.IrreflexiveProperty.getURI()
                ).contains(objIri)) {
                    axiom.put("type", "ObjectPropertyCharacteristic").put("property", subjectIri).put("characteristic", objIri);
                } else {
                    axiom.put("type", "ClassAssertion").put("individual", subjectIri).put("classIri", objIri);
                }
            } else if (isObjProp || branchOnt.contains(subjRes, RDF.type, OWL2.NamedIndividual)) {
                axiom.put("type", "ObjectPropertyAssertion").put("subject", subjectIri).put("property", predicateIri).put("object", objIri);
            } else {
                return null;
            }
            var op = f.objectNode();
            op.put("op", "addAxiom");
            op.set("axiom", axiom);
            return op;
        }
        if (obj.isAnon()) {
            Model sub = extractBlankNodeSubgraph(branchOnt, subjectIri, predicateIri, obj.asResource(), null, null);
            if (sub.isEmpty()) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RDFDataMgr.write(out, sub, Lang.TURTLE);
            String ttl = out.toString(StandardCharsets.UTF_8);
            if (ttl.isBlank()) return null;
            return f.objectNode().put("op", "importRdfModule").put("turtle", ttl);
        }
        return null;
    }

    static String rootShapeIri(String shapeSubject) {
        int idx = shapeSubject.indexOf("/property/");
        return idx > 0 ? shapeSubject.substring(0, idx) : shapeSubject;
    }

    List<JsonNode> synthesizeTargetSlotRetractions(Model targetOnt, Model branchOnt, String subjectIri, String predicateIri) {
        if (subjectIri.isBlank() || subjectIri.startsWith("_:") || predicateIri.isBlank()) return List.of();
        var subj = targetOnt.createResource(subjectIri);
        var pred = targetOnt.createProperty(predicateIri);
        var branchSubj = branchOnt.createResource(subjectIri);
        var branchPred = branchOnt.createProperty(predicateIri);
        List<Statement> targetStmts = targetOnt.listStatements(subj, pred, (RDFNode) null).toList();
        List<Statement> branchStmts = branchOnt.listStatements(branchSubj, branchPred, (RDFNode) null).toList();
        List<JsonNode> retractions = new ArrayList<>();
        boolean hasNonBranchBlankNode = targetStmts.stream().anyMatch(st ->
            st.getObject().isAnon()
                && branchStmts.stream().noneMatch(b -> slotValueMatches(branchOnt, b.getObject(), targetOnt, st.getObject()))
        );
        if (hasNonBranchBlankNode) {
            retractions.add(JsonNodeFactory.instance.objectNode()
                .put("op", "removeAnnotation")
                .put("iri", subjectIri)
                .put("predicate", predicateIri));
            for (Statement st : targetStmts) {
                RDFNode obj = st.getObject();
                if (RDF.type.equals(pred) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) {
                    retractions.add(buildPreservedSlotRestoreOp(targetOnt, subjectIri, pred, obj));
                } else if (!obj.isAnon()
                    && branchStmts.stream().anyMatch(b -> slotValueMatches(branchOnt, b.getObject(), targetOnt, obj))) {
                    JsonNode keepOp = buildAdditionOperation(targetOnt, subjectIri, predicateIri, obj);
                    if (keepOp != null) retractions.add(keepOp);
                }
            }
            return retractions;
        }
        Set<String> retractedAnnotationLangs = new HashSet<>();
        for (Statement st : targetStmts) {
            RDFNode obj = st.getObject();
            if (RDF.type.equals(pred) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) continue;
            boolean presentOnBranch = branchStmts.stream().anyMatch(b -> slotValueMatches(branchOnt, b.getObject(), targetOnt, obj));
            if (presentOnBranch) continue;
            JsonNode op = buildRetractionOperation(targetOnt, branchStmts, subjectIri, predicateIri, obj, retractedAnnotationLangs);
            if (op != null) retractions.add(op);
        }
        return retractions;
    }

    static JsonNode buildRetractionOperation(
        Model targetOnt,
        List<Statement> branchStmts,
        String subjectIri,
        String predicateIri,
        RDFNode obj,
        Set<String> retractedAnnotationLangs
    ) {
        var f = JsonNodeFactory.instance;
        var subjRes = targetOnt.createResource(subjectIri);
        var predRes = targetOnt.createResource(predicateIri);
        boolean isDataProp = targetOnt.contains(predRes, RDF.type, OWL2.DatatypeProperty);
        boolean isObjProp = targetOnt.contains(predRes, RDF.type, OWL2.ObjectProperty);
        boolean isSubjDataProp = targetOnt.contains(subjRes, RDF.type, OWL2.DatatypeProperty);

        if (obj.isURIResource()) {
            String objIri = obj.asResource().getURI();
            var axiom = f.objectNode();
            if (RDFS.subClassOf.getURI().equals(predicateIri)) {
                axiom.put("type", "SubClassOf").put("subClass", subjectIri).put("superClass", objIri);
            } else if (OWL2.equivalentClass.getURI().equals(predicateIri)) {
                axiom.put("type", "EquivalentClasses").put("classIri", subjectIri).put("equivalentClass", objIri);
            } else if (OWL2.disjointWith.getURI().equals(predicateIri)) {
                axiom.put("type", "DisjointClasses").put("classIri", subjectIri).put("disjointClass", objIri);
            } else if (RDFS.subPropertyOf.getURI().equals(predicateIri)) {
                axiom.put("type", isSubjDataProp ? "SubDataPropertyOf" : "SubObjectPropertyOf")
                    .put("subProperty", subjectIri).put("superProperty", objIri);
            } else if (RDFS.domain.getURI().equals(predicateIri)) {
                axiom.put("type", isSubjDataProp ? "DatatypePropertyDomain" : "ObjectPropertyDomain")
                    .put("property", subjectIri).put("domain", objIri);
            } else if (RDFS.range.getURI().equals(predicateIri)) {
                axiom.put("type", isSubjDataProp ? "DatatypePropertyRange" : "ObjectPropertyRange")
                    .put("property", subjectIri).put("range", objIri);
            } else if (OWL2.inverseOf.getURI().equals(predicateIri)) {
                axiom.put("type", "InverseObjectProperties").put("property", subjectIri).put("inverseProperty", objIri);
            } else if (RDF.type.getURI().equals(predicateIri)) {
                if (OWL2.FunctionalProperty.getURI().equals(objIri) && isSubjDataProp) {
                    axiom.put("type", "DatatypePropertyCharacteristic").put("property", subjectIri).put("characteristic", objIri);
                } else if (Set.of(
                    OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
                    OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(),
                    OWL2.AsymmetricProperty.getURI(), OWL2.ReflexiveProperty.getURI(),
                    OWL2.IrreflexiveProperty.getURI()
                ).contains(objIri)) {
                    axiom.put("type", "ObjectPropertyCharacteristic").put("property", subjectIri).put("characteristic", objIri);
                } else {
                    axiom.put("type", "ClassAssertion").put("individual", subjectIri).put("classIri", objIri);
                }
            } else if (isObjProp || targetOnt.contains(subjRes, RDF.type, OWL2.NamedIndividual)) {
                axiom.put("type", "ObjectPropertyAssertion").put("subject", subjectIri).put("property", predicateIri).put("object", objIri);
            } else {
                return null;
            }
            var op = f.objectNode();
            op.put("op", "removeAxiom");
            op.set("axiom", axiom);
            return op;
        }
        if (obj.isLiteral()) {
            var lit = obj.asLiteral();
            String lang = lit.getLanguage();
            String dt = lit.getDatatypeURI();
            if (isDataProp) {
                var axiom = f.objectNode()
                    .put("type", "DataPropertyAssertion")
                    .put("subject", subjectIri)
                    .put("property", predicateIri)
                    .put("value", lit.getLexicalForm());
                if (lang != null && !lang.isBlank()) {
                    axiom.put("language", lang);
                } else if (dt != null && !dt.isBlank()) {
                    axiom.put("datatype", dt);
                }
                var op = f.objectNode();
                op.put("op", "removeAxiom");
                op.set("axiom", axiom);
                return op;
            }
            // Retract all target statements on the conflicted annotation slot (including language-less and
            // datatype-tagged annotations) once per slot; branch values are replayed cleanly afterwards.
            if (retractedAnnotationLangs.add("*")) {
                return f.objectNode()
                    .put("op", "removeAnnotation")
                    .put("iri", subjectIri)
                    .put("predicate", predicateIri);
            }
        }
        return null;
    }

    JsonNode pruneKeepTargetFromModuleOp(
        JsonNode operation, Set<String> keepTargetDigests, Set<String> keepTargetShapeIds, Set<String> droppedEntities
    ) {
        String ttl = operation.path("turtle").asText("");
        if (ttl.isBlank()) return operation;
        try {
            var split = ChangeSetService.parseRdfModule(operation);
            BlankNodeRootIndex ontRootIdx = BlankNodeRootIndex.of(split.ontology());
            Set<Statement> remOnt = new LinkedHashSet<>();
            split.ontology().listStatements().forEachRemaining(st -> {
                String subj = st.getSubject().isURIResource() ? st.getSubject().getURI() : st.getSubject().toString();
                String pred = st.getPredicate().getURI();
                String objUri = st.getObject().isURIResource() ? st.getObject().asResource().getURI() : null;
                boolean touchesDropped = droppedEntities != null && !droppedEntities.isEmpty()
                    && (droppedEntities.contains(subj) || droppedEntities.contains(pred)
                        || (objUri != null && droppedEntities.contains(objUri)));
                if (touchesDropped) {
                    if (st.getSubject().isAnon()) {
                        ontRootIdx.collectEnclosingRootRemovals(st.getSubject(), remOnt);
                    } else {
                        remOnt.add(st);
                    }
                    return;
                }
                if (st.getSubject().isURIResource()) {
                    if (keepTargetDigests.contains(digest("ONTOLOGY|" + subj + "|" + pred))) {
                        remOnt.add(st);
                    }
                    return;
                }
                Set<String> rootSlots = ontRootIdx.resolveRootSlots(st.getSubject(), "ONTOLOGY");
                if (!rootSlots.isEmpty() && rootSlots.stream().allMatch(s -> keepTargetDigests.contains(digest(s)))) {
                    remOnt.add(st);
                }
            });
            split.ontology().remove(new ArrayList<>(remOnt));
            RdfCanonicalizer.gcOrphanedObjectBlankNodes(split.ontology(), remOnt);

            BlankNodeRootIndex shapeRootIdx = BlankNodeRootIndex.of(split.shapes());
            Set<Statement> remShapes = new LinkedHashSet<>();
            split.shapes().listStatements().forEachRemaining(st -> {
                String subj = st.getSubject().isURIResource() ? st.getSubject().getURI() : st.getSubject().toString();
                String pred = st.getPredicate().getURI();
                String objUri = st.getObject().isURIResource() ? st.getObject().asResource().getURI() : null;
                boolean touchesDropped = droppedEntities != null && !droppedEntities.isEmpty()
                    && (droppedEntities.contains(subj) || droppedEntities.contains(pred)
                        || (objUri != null && droppedEntities.contains(objUri)));
                if (touchesDropped) {
                    if (st.getSubject().isAnon()) {
                        shapeRootIdx.collectEnclosingRootRemovals(st.getSubject(), remShapes);
                    } else {
                        remShapes.add(st);
                    }
                    return;
                }
                if (st.getSubject().isURIResource()) {
                    if (keepTargetDigests.contains(digest("SHAPES|" + subj + "|" + pred))
                        || keepTargetShapeIds.contains(rootShapeIri(subj))) {
                        remShapes.add(st);
                    }
                    return;
                }
                Set<String> rootSlots = shapeRootIdx.resolveRootSlots(st.getSubject(), "SHAPES");
                if (!rootSlots.isEmpty() && rootSlots.stream().allMatch(s -> {
                    if (keepTargetDigests.contains(digest(s))) return true;
                    String[] pieces = s.split("\\|", 3);
                    return pieces.length >= 2 && keepTargetShapeIds.contains(rootShapeIri(pieces[1]));
                })) {
                    remShapes.add(st);
                }
            });
            split.shapes().remove(new ArrayList<>(remShapes));
            RdfCanonicalizer.gcOrphanedObjectBlankNodes(split.shapes(), remShapes);

            Model combined = ProjectService.copy(split.ontology()).add(split.shapes());
            if (combined.isEmpty()) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RDFDataMgr.write(out, combined, Lang.TURTLE);
            var copy = operation.deepCopy();
            if (copy.isObject()) {
                ObjectNode obj = (ObjectNode) copy;
                obj.put("turtle", out.toString(StandardCharsets.UTF_8));
                if (obj.has("format")) {
                    obj.put("format", "TURTLE");
                }
            }
            return copy;
        } catch (RuntimeException ex) {
            LOG.debug("Falling back to unpruned importRdfModule op after parse error: {}", ex.getMessage());
            return operation;
        }
    }

    boolean isAlreadyConvergedOnSimulatedState(Model simOntology, Model simShapes, JsonNode operation, String defaultLang) {
        String op = operation.path("op").asText("");
        switch (op) {
            case "createEntity" -> {
                String iri = operation.path("iri").asText("");
                var expected = switch (operation.path("entityType").asText("")) {
                    case "Class" -> OWL2.Class;
                    case "ObjectProperty" -> OWL2.ObjectProperty;
                    case "DatatypeProperty" -> OWL2.DatatypeProperty;
                    case "AnnotationProperty" -> OWL2.AnnotationProperty;
                    case "NamedIndividual" -> OWL2.NamedIndividual;
                    default -> null;
                };
                return expected != null && !iri.isBlank()
                    && simOntology.contains(simOntology.createResource(iri), RDF.type, expected);
            }
            case "removeShape" -> {
                String id = operation.hasNonNull("targetId")
                    ? operation.path("targetId").asText("")
                    : operation.path("shape").path("id").asText("");
                return !id.isBlank() && !simShapes.contains(
                    simShapes.createResource(id), RDF.type, SHACLM.NodeShape
                );
            }
            case "addShape" -> {
                String id = operation.path("shape").path("id").asText("");
                if (id.isBlank() || !simShapes.contains(simShapes.createResource(id), RDF.type, SHACLM.NodeShape)) {
                    return false;
                }
                try {
                    Model freshShapes = ModelFactory.createDefaultModel();
                    changes.applyOperationToModels(ProjectService.copy(simOntology), freshShapes, operation, defaultLang);
                    Model existingSubgraph = ModelFactory.createDefaultModel();
                    simShapes.listStatements().forEachRemaining(st -> {
                        if (st.getSubject().isURIResource() && id.equals(rootShapeIri(st.getSubject().getURI()))) {
                            existingSubgraph.add(st);
                        }
                    });
                    return existingSubgraph.isIsomorphicWith(freshShapes);
                } catch (RuntimeException error) {
                    LOG.debug("addShape convergence check failed for shape {}: {}", id, error.getMessage());
                    return false;
                }
            }
            case "removeAxiom", "removeAnnotation" -> {
                try {
                    changes.applyOperationToModels(ProjectService.copy(simOntology), ProjectService.copy(simShapes), operation, defaultLang);
                    return false;
                } catch (ChangeSetRejectedException missing) {
                    String msg = missing.getMessage() == null ? "" : missing.getMessage();
                    return msg.startsWith("Axiom not found:") || msg.startsWith("Annotation not found");
                }
            }
            case "addAxiom" -> {
                JsonNode axiom = operation.path("axiom");
                if (axiom.hasNonNull("validFrom") || axiom.hasNonNull("validUntil")) {
                    return false;
                }
                try {
                    Model probeOnt = ProjectService.copy(simOntology);
                    changes.applyOperationToModels(probeOnt, ProjectService.copy(simShapes), operation, defaultLang);
                    return probeOnt.size() == simOntology.size() && probeOnt.containsAll(simOntology);
                } catch (RuntimeException error) {
                    LOG.debug("addAxiom convergence check failed: {}", error.getMessage());
                    return false;
                }
            }
            default -> {
                return false;
            }
        }
    }

    List<String> operationSlots(JsonNode operation, Model baseOnt) {
        String op = operation.path("op").asText("");
        return switch (op) {
            case "deprecateEntity" -> {
                String iri = operation.path("iri").asText("");
                yield List.of(
                    "ONTOLOGY|" + iri + "|" + OWL2.deprecated.getURI(),
                    "ONTOLOGY|" + iri + "|" + RDFS.comment.getURI()
                );
            }
            case "renameIri", "copyEntity" -> {
                String iri = operation.path("iri").asText("");
                String newIri = operation.path("newIri").asText("");
                yield collectEntityTouchedSlots(baseOnt, iri, newIri);
            }
            case "mergeEntity" -> {
                String iri = operation.path("iri").asText("");
                String targetIri = operation.path("targetIri").asText("");
                yield collectEntityTouchedSlots(baseOnt, iri, targetIri);
            }
            default -> {
                String single = operationSlot(operation);
                yield single == null ? List.of() : List.of(single);
            }
        };
    }

    private static List<String> collectEntityTouchedSlots(Model baseOnt, String primaryIri, String secondaryIri) {
        LinkedHashSet<String> touched = new LinkedHashSet<>();
        if (!primaryIri.isBlank()) touched.add("ONTOLOGY|" + primaryIri + "|" + RDF.type.getURI());
        if (!secondaryIri.isBlank()) touched.add("ONTOLOGY|" + secondaryIri + "|" + RDF.type.getURI());
        if (baseOnt != null) {
            baseOnt.listStatements().forEachRemaining(st -> {
                if (!st.getSubject().isURIResource()) return;
                String subj = st.getSubject().getURI();
                String pred = st.getPredicate().getURI();
                boolean objMatches = st.getObject().isURIResource()
                    && (primaryIri.equals(st.getObject().asResource().getURI())
                        || secondaryIri.equals(st.getObject().asResource().getURI()));
                if (primaryIri.equals(subj) || secondaryIri.equals(subj)
                    || primaryIri.equals(pred) || secondaryIri.equals(pred)
                    || objMatches) {
                    touched.add("ONTOLOGY|" + subj + "|" + pred);
                }
            });
        }
        return List.copyOf(touched);
    }

    private String operationSlot(JsonNode operation) {
        String op = operation.path("op").asText();
        return switch (op) {
            case "createEntity" -> "ONTOLOGY|" + operation.path("iri").asText() + "|" + RDF.type.getURI();
            case "deprecateEntity" -> "ONTOLOGY|" + operation.path("iri").asText() + "|" + OWL2.deprecated.getURI();
            case "setAnnotation", "removeAnnotation" -> "ONTOLOGY|" + operation.path("iri").asText() + "|" + operation.path("predicate").asText();
            case "moveClass" -> "ONTOLOGY|" + operation.path("iri").asText() + "|" + RDFS.subClassOf.getURI();
            case "setOntologyImports" -> "ONTOLOGY|" + operation.path("ontologyIri").asText() + "|" + OWL2.imports.getURI();
            case "addShape" -> "SHAPES|" + operation.path("shape").path("id").asText() + "|" + RDF.type.getURI();
            case "removeShape" -> {
                String id = operation.hasNonNull("targetId") ? operation.path("targetId").asText() : operation.path("shape").path("id").asText();
                yield "SHAPES|" + id + "|" + RDF.type.getURI();
            }
            case "addAxiom", "removeAxiom" -> axiomSlot(operation.path("axiom"));
            default -> null;
        };
    }

    private static String axiomSlot(JsonNode axiom) {
        if (axiom == null || !axiom.isObject()) return null;
        return switch (axiom.path("type").asText("")) {
            case "SubClassOf" -> "ONTOLOGY|" + axiom.path("subClass").asText() + "|" + RDFS.subClassOf.getURI();
            case "EquivalentClasses" -> "ONTOLOGY|" + axiom.path("classIri").asText() + "|" + OWL2.equivalentClass.getURI();
            case "DisjointClasses" -> "ONTOLOGY|" + axiom.path("classIri").asText() + "|" + OWL2.disjointWith.getURI();
            case "SubObjectPropertyOf", "SubDataPropertyOf" -> "ONTOLOGY|" + axiom.path("subProperty").asText() + "|" + RDFS.subPropertyOf.getURI();
            case "ObjectPropertyCharacteristic", "DatatypePropertyCharacteristic" -> "ONTOLOGY|" + axiom.path("property").asText() + "|" + RDF.type.getURI();
            case "ObjectPropertyDomain", "DatatypePropertyDomain" -> "ONTOLOGY|" + axiom.path("property").asText() + "|" + RDFS.domain.getURI();
            case "ObjectPropertyRange", "DatatypePropertyRange" -> "ONTOLOGY|" + axiom.path("property").asText() + "|" + RDFS.range.getURI();
            case "InverseObjectProperties" -> "ONTOLOGY|" + axiom.path("property").asText() + "|" + OWL2.inverseOf.getURI();
            case "ClassAssertion" -> "ONTOLOGY|" + axiom.path("individual").asText() + "|" + RDF.type.getURI();
            case "ObjectPropertyAssertion", "DataPropertyAssertion" -> "ONTOLOGY|" + axiom.path("subject").asText() + "|" + axiom.path("property").asText();
            default -> null;
        };
    }

    static boolean mergePreflightBlocked(MergeEvidence evidence) {
        return evidence.conflicts().stream().anyMatch(value -> value.resolution() == null) || !"passed".equals(evidence.validationStatus());
    }

    static List<ConflictSuggestion> conflictSuggestions(String predicate, List<String> branch, List<String> target) {
        boolean annotation = Set.of(RDFS.label.getURI(), RDFS.comment.getURI()).contains(predicate);
        return List.of(
            new ConflictSuggestion("KEEP_BRANCH", branch, annotation ? 0.72 : 0.58,
                "Keep the explicit branch modification when the branch carries a reviewed terminology or semantic update.", annotation),
            new ConflictSuggestion("KEEP_TARGET", target, annotation ? 0.68 : 0.55,
                "Keep the current mainline and ignore the branch change for this slot when mainline holds a newer governance decision.", annotation)
        );
    }

    private record BlankNodeRootIndex(
        Map<String, Resource> anonByKey,
        Map<Resource, List<Statement>> incomingByAnon,
        Model model
    ) {
        static BlankNodeRootIndex of(Model model) {
            Map<String, Resource> anonByKey = new HashMap<>();
            Map<Resource, List<Statement>> incoming = new HashMap<>();
            if (model != null) {
                model.listStatements().forEachRemaining(st -> {
                    if (st.getSubject().isAnon()) {
                        indexAnon(anonByKey, st.getSubject());
                    }
                    if (st.getObject().isAnon()) {
                        Resource obj = st.getObject().asResource();
                        indexAnon(anonByKey, obj);
                        incoming.computeIfAbsent(obj, k -> new ArrayList<>()).add(st);
                    }
                });
            }
            return new BlankNodeRootIndex(anonByKey, incoming, model);
        }

        private static void indexAnon(Map<String, Resource> map, Resource r) {
            String label = r.getId().getLabelString();
            map.putIfAbsent(r.toString(), r);
            map.putIfAbsent(label, r);
            map.putIfAbsent("_:" + label, r);
        }

        Set<String> resolveRootSlots(Resource startAnon, String component) {
            Set<String> namedRootSlots = new LinkedHashSet<>();
            Set<Resource> topLevelAnons = new LinkedHashSet<>();
            Set<Resource> visited = new HashSet<>();
            Deque<Resource> queue = new ArrayDeque<>();
            if (startAnon != null && visited.add(startAnon)) {
                queue.addLast(startAnon);
            }
            while (!queue.isEmpty() && visited.size() <= 4096) {
                Resource cur = queue.removeFirst();
                List<Statement> inc = incomingByAnon.get(cur);
                if (inc == null || inc.isEmpty()) {
                    topLevelAnons.add(cur);
                    continue;
                }
                for (Statement inSt : inc) {
                    Resource subj = inSt.getSubject();
                    if (subj.isURIResource()) {
                        namedRootSlots.add(component + "|" + subj.getURI() + "|" + inSt.getPredicate().getURI());
                    } else if (subj.isAnon() && visited.add(subj)) {
                        queue.addLast(subj);
                    }
                }
            }
            if (!namedRootSlots.isEmpty()) {
                return namedRootSlots;
            }
            Set<String> synthetic = new LinkedHashSet<>();
            for (Resource top : topLevelAnons) {
                String axiomKind = "ANONYMOUS_AXIOM";
                if (model != null) {
                    for (Statement typeSt : model.listStatements(top, RDF.type, (RDFNode) null).toList()) {
                        if (typeSt.getObject().isURIResource()) {
                            axiomKind = typeSt.getObject().asResource().getURI();
                            break;
                        }
                    }
                }
                synthetic.add(component + "|_:axiom:" + top.getId().getLabelString() + "|" + axiomKind);
            }
            return synthetic;
        }

        /**
         * Traces upward from {@code startAnon} to collect every top-level URI-to-blank-node root edge
         * (or top-level anonymous axiom's outgoing statements) enclosing {@code startAnon}, so pruning
         * a dropped entity removes whole enclosing OWL/SHACL expression trees rather than leaving
         * broken {@code rdf:List} cells or headless {@code owl:Restriction} nodes.
         */
        void collectEnclosingRootRemovals(Resource startAnon, Set<Statement> outRemovals) {
            Set<Resource> visited = new HashSet<>();
            Deque<Resource> queue = new ArrayDeque<>();
            if (startAnon != null && visited.add(startAnon)) {
                queue.addLast(startAnon);
            }
            boolean foundRoot = false;
            while (!queue.isEmpty() && visited.size() <= 4096) {
                Resource cur = queue.removeFirst();
                List<Statement> inc = incomingByAnon.get(cur);
                if (inc == null || inc.isEmpty()) {
                    foundRoot = true;
                    if (model != null) {
                        model.listStatements(cur, null, (RDFNode) null).forEachRemaining(outRemovals::add);
                    }
                    continue;
                }
                for (Statement inSt : inc) {
                    Resource subj = inSt.getSubject();
                    if (subj.isURIResource()) {
                        foundRoot = true;
                        outRemovals.add(inSt);
                    } else if (subj.isAnon() && visited.add(subj)) {
                        queue.addLast(subj);
                    }
                }
            }
            if (!foundRoot && model != null) {
                for (Resource b : visited) {
                    model.listStatements(b, null, (RDFNode) null).forEachRemaining(outRemovals::add);
                }
            }
        }
    }

    static Map<String, List<String>> slots(SemanticDiff diff) {
        return slots(diff, null, null, null, null);
    }

    static Map<String, List<String>> slots(
        SemanticDiff diff,
        Model baseCanonOnt,
        Model sideCanonOnt,
        Model baseCanonShapes,
        Model sideCanonShapes
    ) {
        BlankNodeRootIndex baseOntIdx = BlankNodeRootIndex.of(baseCanonOnt);
        BlankNodeRootIndex sideOntIdx = BlankNodeRootIndex.of(sideCanonOnt);
        BlankNodeRootIndex baseShapesIdx = BlankNodeRootIndex.of(baseCanonShapes);
        BlankNodeRootIndex sideShapesIdx = BlankNodeRootIndex.of(sideCanonShapes);
        Map<String, List<String>> result = new LinkedHashMap<>();
        Stream.concat(diff.added().stream(), diff.removed().stream()).forEach(change -> {
            boolean isShape = "SHAPE".equals(change.category());
            String component = isShape ? "SHAPES" : "ONTOLOGY";
            boolean added = "ADDED".equals(change.change());
            BlankNodeRootIndex idx = isShape
                ? (added ? sideShapesIdx : baseShapesIdx)
                : (added ? sideOntIdx : baseOntIdx);

            StringBuilder encoded = new StringBuilder(change.change()).append(':').append(change.object());
            if ("LITERAL".equals(change.objectType())) {
                if (change.language() != null && !change.language().isBlank()) {
                    encoded.append('@').append(change.language().trim().toLowerCase(Locale.ROOT));
                } else if (change.datatype() != null && !change.datatype().isBlank()) {
                    encoded.append("^^").append(change.datatype().trim());
                }
            }

            Resource anonSubj = idx.anonByKey().get(change.subject());
            boolean isBlankSubj = anonSubj != null || change.subject().startsWith("_:");
            if (isBlankSubj && anonSubj != null) {
                Set<String> rootSlots = idx.resolveRootSlots(anonSubj, component);
                if (!rootSlots.isEmpty()) {
                    String liftedEncoded = "BNODE:" + change.predicate() + ":" + encoded;
                    for (String rootSlot : rootSlots) {
                        result.computeIfAbsent(rootSlot, ignored -> new ArrayList<>()).add(liftedEncoded);
                    }
                    return;
                }
            }
            String key = component + "|" + change.subject() + "|" + change.predicate();
            result.computeIfAbsent(key, ignored -> new ArrayList<>()).add(encoded.toString());
        });
        result.values().forEach(values -> values.sort(String::compareTo));
        return result;
    }

    static String digest(String value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
