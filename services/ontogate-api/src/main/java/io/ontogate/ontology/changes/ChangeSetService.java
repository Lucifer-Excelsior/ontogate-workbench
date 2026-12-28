// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import static io.ontogate.ontology.changes.ChangeSetModelMutator.ENTITY_DECLARATION_TYPES;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.OBJECT_PROPERTY_CHARACTERISTICS;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.iriText;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.literal;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.optionalLanguage;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.optionalText;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.parseRdfModuleGraphs;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.removeAxiom;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.require;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.requiredNode;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.rewriteResource;
import static io.ontogate.ontology.changes.ChangeSetModelMutator.text;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.project.IriSyntax;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.OntologyReferenceRewriteService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import io.ontogate.ontology.temporal.FactValidityWindow;

@Service
public class ChangeSetService {
    private static final Logger LOG = LoggerFactory.getLogger(ChangeSetService.class);
    private final ProjectService projects;
    private final ChangeSetJournal journal;
    private final AuditService audit;
    private final OntologyReferenceRewriteService referenceRewrites;
    private final ABoxTimelineService timeline;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final ProjectAccessService access;

    @org.springframework.beans.factory.annotation.Autowired
    public ChangeSetService(ProjectService projects, ChangeSetJournal journal, AuditService audit,
                            OntologyReferenceRewriteService referenceRewrites,
                            ABoxTimelineService timeline,
                            org.springframework.jdbc.core.JdbcTemplate jdbc,
                            ProjectAccessService access) {
        this.projects = projects;
        this.journal = journal;
        this.audit = audit;
        this.referenceRewrites = referenceRewrites;
        this.timeline = timeline;
        this.jdbc = jdbc;
        this.access = access;
    }

    public ChangeSetService(ProjectService projects, ChangeSetJournal journal, AuditService audit,
                            OntologyReferenceRewriteService referenceRewrites,
                            ABoxTimelineService timeline,
                            org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this(projects, journal, audit, referenceRewrites, timeline, jdbc, null);
    }

    public ChangeSetService(ProjectService projects, ChangeSetJournal journal, AuditService audit,
                            OntologyReferenceRewriteService referenceRewrites,
                            ABoxTimelineService timeline) {
        this(projects, journal, audit, referenceRewrites, timeline, null, null);
    }

    public static OntologyImportService.ImportedGraphs parseRdfModule(JsonNode operation) {
        return parseRdfModuleGraphs(operation);
    }

    private static boolean isSystemActor(String actorId) {
        return "system".equalsIgnoreCase(actorId) || actorId.startsWith("urn:system:");
    }

    /** Java-only guarded execution. Acquires the PostgreSQL FOR UPDATE row lock before running the guard and applying. */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ProjectState apply(String projectId, ChangeSetRequest incoming, String actorId, Runnable beforeWrite) {
        java.util.Objects.requireNonNull(beforeWrite, "An execution guard is required");
        projects.lockAndGet(projectId);
        beforeWrite.run();
        return apply(projectId, incoming, actorId, false);
    }

    @Transactional
    public ProjectState apply(String projectId, ChangeSetRequest incoming, String actorId) {
        return apply(projectId, incoming, actorId, false);
    }

    @Transactional
    public ProjectState apply(String projectId, ChangeSetRequest incoming, String actorId, boolean enforceGate) {
        require(incoming != null, "ChangeSet request is required");
        require(incoming.id() != null && !incoming.id().isBlank(), "ChangeSet id is required");
        String normalizedId = incoming.id().trim();
        require(normalizedId.length() <= 255, "ChangeSet id must not exceed 255 characters");
        IriSyntax.requireValidAbsoluteIri(normalizedId, "ChangeSet.id");
        require(incoming.createdAt() != null, "ChangeSet createdAt is required");
        var source = incoming.source() != null && incoming.source().isObject()
            ? incoming.source().deepCopy()
            : JsonNodeFactory.instance.objectNode();
        if (!source.hasNonNull("kind")) ((com.fasterxml.jackson.databind.node.ObjectNode) source).put("kind", "human");
        ((com.fasterxml.jackson.databind.node.ObjectNode) source).put("actorId", actorId);
        ChangeSetRequest changeSet = new ChangeSetRequest(
            incoming.specVersion(), normalizedId, incoming.projectId(), incoming.baseRevision(), source,
            incoming.createdAt(), incoming.message(), incoming.operations()
        );
        require("0.1".equals(changeSet.specVersion()), "Unsupported ChangeSet version");
        require(projectId.equals(changeSet.projectId()), "ChangeSet projectId does not match the route");
        require(changeSet.operations() != null && !changeSet.operations().isEmpty(), "ChangeSet operations cannot be empty");
        ChangeSetModelMutator.validateOperationKeys(changeSet.operations());
        ProjectState before = projects.lockAndGet(projectId);
        if (access != null && actorId != null && !actorId.isBlank() && !isSystemActor(actorId)) {
            Set<ProjectRole> roles = access.roles(projectId, actorId);
            if (!roles.contains(ProjectRole.OWNER) && !roles.contains(ProjectRole.MODELER)) {
                throw new AccessDeniedException(403, "Project role required: " + List.of(ProjectRole.MODELER));
            }
        }
        io.ontogate.ontology.collaboration.OntologyCollaborationV2Service.verifyNoConflictingEditLeases(
            jdbc, projectId, null, changeSet.operations(), actorId
        );
        require(before.revision().equals(changeSet.baseRevision()), "Base revision conflict");
        if (journal.existsById(changeSet.id())) {
            throw new ChangeSetRejectedException("ChangeSet id already exists: " + changeSet.id());
        }
        Instant commitAt = ABoxTimelineService.normalizeMicros(Instant.now());
        TrackedWindows tracked = extractTrackedWindows(before.ontology(), before.defaultLanguage(), changeSet.operations(), commitAt);
        List<FactValidityWindow> windows = tracked.added();
        List<ResolvedRetractedWindow> resolvedRetracted = resolveMatchedRetractedWindows(projectId, before.ontology(), tracked.retracted());
        List<FactValidityWindow> retractedWindows = new ArrayList<>();
        for (ResolvedRetractedWindow rr : resolvedRetracted) {
            retractedWindows.addAll(rr.matchedPreOps());
        }
        Set<String> declaredFunctional = new HashSet<>();
        List<ABoxTimelineService.RetractedFact> retractedFacts = extractRetractedFacts(
            before.ontology(), before.defaultLanguage(), changeSet.operations(), declaredFunctional
        );
        List<ABoxTimelineService.EntityRewrite> entityRewrites = extractEntityRewrites(changeSet.operations());
        ProjectState updated = simulateOn(before, changeSet.operations());
        // Keep triple in current flat snapshot only if it was present before removal and another disjoint occurrence remains active.
        boolean snapshotAdjusted = false;
        Model adjustedOntology = updated.ontology();
        for (ResolvedRetractedWindow rr : resolvedRetracted) {
            boolean keepInSnapshot = false;
            for (FactValidityWindow preOp : rr.matchedPreOps()) {
                Statement preStmt = statementForWindow(before.ontology(), preOp);
                if (preStmt != null
                    && before.ontology().contains(preStmt)
                    && timeline.hasOtherActiveOccurrence(projectId, preOp, ABoxTimelineService.isFunctionalPredicate(before.ontology(), preOp.predicate()))) {
                    keepInSnapshot = true;
                    break;
                }
            }
            if (keepInSnapshot) {
                Statement restored = statementForWindow(adjustedOntology, rr.postOp());
                if (restored != null && !ABoxTimelineService.modelContainsRdfTerm(adjustedOntology, restored)) {
                    adjustedOntology.add(restored);
                    snapshotAdjusted = true;
                }
            }
        }
        Set<ABoxTimelineService.FactKey> preserveInTimeline =
            adjustFunctionalSnapshot(projectId, adjustedOntology, windows, retractedFacts,
                ABoxTimelineService.composeEntityRewrites(entityRewrites));
        if (!preserveInTimeline.isEmpty()) {
            snapshotAdjusted = true;
        }
        if (snapshotAdjusted) {
            updated = projects.copyWithModels(before, adjustedOntology, updated.shapes());
        }
        List<String> importCycles = OntologyImportService.findCircularOwlImports(updated.ontology());
        if (!importCycles.isEmpty()) {
            throw new ChangeSetRejectedException("OntoGate strict preflight blocked commit: " + String.join("; ", importCycles));
        }
        if (enforceGate) {
            // Re-verify all temporal and OWL property-characteristic conflict checks directly against locked PG17 state
            List<ChangeSetPreflightConflict> lockedConflicts = evaluateGateConflicts(
                projectId, before, updated, changeSet.operations(), declaredFunctional, retractedFacts, tracked, entityRewrites
            );
            List<String> blockers = new ArrayList<>();
            for (var c : lockedConflicts) {
                if ("ERROR".equals(c.severity())) {
                    blockers.add(c.type() + " conflict on " + c.subject() + " (" + c.existingValue() + " vs " + c.incomingValue() + ")");
                }
            }
            if (!blockers.isEmpty()) {
                throw new ChangeSetRejectedException("OntoGate strict preflight blocked commit: " + String.join("; ", blockers));
            }
        }
        io.ontogate.ontology.collaboration.OntologyCollaborationV2Service.verifyNoConflictingGraphEditLeases(
            jdbc, projectId, before, updated, actorId
        );
        projects.replace(changeSet.baseRevision(), updated, commitAt);
        referenceRewrites.apply(projectId, changeSet.id(), changeSet.baseRevision(), updated.revision(), changeSet.operations(), actorId);
        journal.append(changeSet, updated.revision());
        audit.record(
            projectId, "changeset.applied", sourceActor(changeSet), changeSet.id(), updated.revision(),
            changeSet.message() == null ? "Semantic ChangeSet applied" : changeSet.message()
        );
        timeline.record(projectId, changeSet.id(), updated.revision(), before.ontology(), updated.ontology(),
            windows, retractedWindows, preserveInTimeline, entityRewrites, retractedFacts, commitAt);
        return updated;
    }

    public ProjectState simulate(String projectId, String baseRevision, List<JsonNode> operations) {
        ProjectState current = projects.get(projectId);
        require(current.revision().equals(baseRevision), "Base revision conflict");
        return simulateRevision(projectId, baseRevision, operations);
    }

    /** Simulates operations against any immutable revision, including a detached branch head. */
    public ProjectState simulateRevision(String projectId, String baseRevision, List<JsonNode> operations) {
        ProjectState current = projects.getRevision(projectId, baseRevision);
        require(operations != null && !operations.isEmpty(), "ChangeSet operations cannot be empty");
        ChangeSetModelMutator.validateOperationKeys(operations);
        return simulateOn(current, operations);
    }

    /** Preflight simulation with deterministic VALUE / TYPE / TEMPORAL conflict detection (cross-revision, intra-ChangeSet & importRdfModule). */
    public PreflightReport preflight(String projectId, String baseRevision, List<JsonNode> operations) {
        require(baseRevision != null && !baseRevision.isBlank(), "Base revision is required");
        require(projects.hasRevision(projectId, baseRevision), "Base revision not found: " + baseRevision);
        ProjectState current = projects.getRevision(projectId, baseRevision);
        require(operations != null && !operations.isEmpty(), "ChangeSet operations cannot be empty");
        ChangeSetModelMutator.validateOperationKeys(operations);
        Instant now = ABoxTimelineService.normalizeMicros(Instant.now());
        TrackedWindows tracked = extractTrackedWindows(current.ontology(), current.defaultLanguage(), operations, now);
        List<FactValidityWindow> windows = tracked.added();
        List<ResolvedRetractedWindow> resolvedRetracted = resolveMatchedRetractedWindows(projectId, current.ontology(), tracked.retracted());
        Set<String> declaredFunctional = new HashSet<>();
        List<ABoxTimelineService.RetractedFact> retractedFacts = extractRetractedFacts(
            current.ontology(), current.defaultLanguage(), operations, declaredFunctional
        );
        List<ABoxTimelineService.EntityRewrite> entityRewrites = extractEntityRewrites(operations);
        ProjectState candidate = simulateOn(current, operations);
        boolean candidateAdjusted = false;
        Model candidateOntology = candidate.ontology();
        for (ResolvedRetractedWindow rr : resolvedRetracted) {
            boolean keepInSnapshot = false;
            for (FactValidityWindow preOp : rr.matchedPreOps()) {
                Statement preStmt = statementForWindow(current.ontology(), preOp);
                if (preStmt != null
                    && current.ontology().contains(preStmt)
                    && timeline.hasOtherActiveOccurrence(projectId, preOp, ABoxTimelineService.isFunctionalPredicate(current.ontology(), preOp.predicate()))) {
                    keepInSnapshot = true;
                    break;
                }
            }
            if (keepInSnapshot) {
                Statement restored = statementForWindow(candidateOntology, rr.postOp());
                if (restored != null && !ABoxTimelineService.modelContainsRdfTerm(candidateOntology, restored)) {
                    candidateOntology.add(restored);
                    candidateAdjusted = true;
                }
            }
        }
        if (!adjustFunctionalSnapshot(projectId, candidateOntology, windows, retractedFacts,
                ABoxTimelineService.composeEntityRewrites(entityRewrites)).isEmpty()) {
            candidateAdjusted = true;
        }
        if (candidateAdjusted) {
            candidate = projects.copyWithModels(current, candidateOntology, candidate.shapes());
        }
        List<ChangeSetPreflightConflict> conflicts = evaluateGateConflicts(
            projectId, current, candidate, operations, declaredFunctional, retractedFacts, tracked, entityRewrites
        );
        return new PreflightReport(candidate, List.copyOf(conflicts));
    }

    private List<ChangeSetPreflightConflict> evaluateGateConflicts(
        String projectId,
        ProjectState before,
        ProjectState candidate,
        List<JsonNode> operations,
        Set<String> declaredFunctional,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        TrackedWindows tracked,
        List<ABoxTimelineService.EntityRewrite> entityRewrites
    ) {
        List<FactValidityWindow> windows = tracked.added();
        Map<String, String> rewriteMap = ABoxTimelineService.composeEntityRewrites(entityRewrites);
        List<ChangeSetPreflightConflict> conflicts = new ArrayList<>(
            detectConflicts(before, operations, declaredFunctional, retractedFacts)
        );
        RdfCanonicalizer.PropertyRelationClosure candidatePropRel = RdfCanonicalizer.computePropertyRelationClosure(candidate.ontology());
        Set<String> candidateFunctional = new HashSet<>(declaredFunctional);
        Set<String> candidateInverseFunctional = new HashSet<>();
        Set<String> candidateIrreflexive = new HashSet<>();
        Set<String> candidateAsymmetric = new HashSet<>();
        collectPropertyCharacteristics(
            candidate.ontology(), candidateFunctional, candidateInverseFunctional, candidateIrreflexive, candidateAsymmetric
        );
        propagateCharacteristicsToSubproperties(
            candidatePropRel, candidateFunctional, candidateInverseFunctional, candidateIrreflexive, candidateAsymmetric
        );
        Map<String, String> sameAsRep = OntologyImportService.buildUriSameAsRepresentatives(candidate.ontology());
        for (ABoxTimelineService.TemporalOverlap overlap : timeline.temporalOverlaps(projectId, windows, retractedFacts, rewriteMap, sameAsRep)) {
            boolean functional = candidateFunctional.contains(overlap.predicate());
            conflicts.add(new ChangeSetPreflightConflict("TEMPORAL", functional ? "ERROR" : "WARNING",
                overlap.subject(), overlap.predicate(), overlap.existingValue(), overlap.incomingValue(),
                "SEPARATE_VALIDITY_PERIODS"));
        }
        for (ABoxTimelineService.TemporalOverlap charOverlap : timeline.temporalCharacteristicOverlaps(
                projectId, windows, candidateInverseFunctional, candidateAsymmetric, retractedFacts, rewriteMap, sameAsRep)) {
            conflicts.add(new ChangeSetPreflightConflict("TEMPORAL", "ERROR",
                charOverlap.subject(), charOverlap.predicate(), charOverlap.existingValue(), charOverlap.incomingValue(),
                "SEPARATE_VALIDITY_PERIODS"));
        }
        // Verify ALL flat OWL property characteristics (including super-property / owl:inverseOf closure,
        // non-simple property §11.1 restrictions, transitive cycles, and mergeEntity/renameIri collisions).
        for (String msg : OntologyImportService.findPropertyCharacteristicViolations(candidate.ontology())) {
            boolean nonSimple = msg.contains("non-simple property");
            boolean alreadyReported = !nonSimple && conflicts.stream().anyMatch(c ->
                "ERROR".equals(c.severity()) && c.predicate() != null && msg.contains(c.predicate())
            );
            if (!alreadyReported) {
                conflicts.add(new ChangeSetPreflightConflict(
                    "VALUE", "ERROR", before.baseIri(), OWL2.FunctionalProperty.getURI(),
                    nonSimple ? "OWL2_DL_SIMPLE_PROPERTY" : "EXISTING_ABOX", msg, "REMOVE_PRIOR_VALUE"
                ));
            }
        }
        // Enforce acyclic owl:imports graph across ChangeSets (setOntologyImports & importRdfModule).
        for (String cycle : OntologyImportService.findCircularOwlImports(candidate.ontology())) {
            conflicts.add(new ChangeSetPreflightConflict(
                "VALUE", "ERROR", before.baseIri(), OWL2.imports.getURI(),
                "ACYCLIC_OWL_IMPORTS", cycle, "REMOVE_CIRCULAR_IMPORT"
            ));
        }
        // Simulate mergeEntity / renameIri rewrites & super-property/symmetric closure across active + bounded historical timeline rows.
        for (ABoxTimelineService.CharacteristicOverlap co :
            timeline.verifyModelCharacteristicOverlaps(projectId, candidate.ontology(), rewriteMap, retractedFacts, windows, tracked.unwindowed())) {
            boolean alreadyReported = conflicts.stream().anyMatch(c ->
                "ERROR".equals(c.severity())
                    && co.subject().equals(c.subject())
                    && co.predicate().equals(c.predicate())
            );
            if (!alreadyReported) {
                conflicts.add(new ChangeSetPreflightConflict(
                    "TEMPORAL", "ERROR", co.subject(), co.predicate(),
                    co.existingValue(), co.incomingValue(), "SEPARATE_VALIDITY_PERIODS"
                ));
            }
        }
        return conflicts;
    }

    public static void verifyPropertyCharacteristics(Model ontology, String errorPrefix) {
        OntologyImportService.verifyPropertyCharacteristics(ontology, errorPrefix);
    }

    private List<ABoxTimelineService.RetractedFact> extractRetractedFacts(
        Model baseOntology, String defaultLanguage, List<JsonNode> operations, Set<String> declaredFunctional
    ) {
        List<ABoxTimelineService.RetractedFact> retractedFacts = new ArrayList<>();
        List<PriorRewriteStep> priorRewrites = new ArrayList<>();
        for (JsonNode operation : operations) {
            String op = text(operation, "op");
            if ("renameIri".equals(op) || "mergeEntity".equals(op)) {
                String oldIri = iriText(operation, "iri");
                String newIri = iriText(operation, "renameIri".equals(op) ? "newIri" : "targetIri");
                priorRewrites.add(new PriorRewriteStep(oldIri, newIri, "mergeEntity".equals(op)));
                continue;
            }
            if ("importRdfModule".equals(op)) {
                OntologyImportService.ImportedGraphs graphs = parseRdfModuleGraphs(operation);
                StmtIterator functionalDecls = graphs.ontology().listStatements(null, RDF.type, OWL2.FunctionalProperty);
                while (functionalDecls.hasNext()) {
                    Resource subject = functionalDecls.next().getSubject();
                    if (subject.isURIResource()) declaredFunctional.add(subject.getURI());
                }
                continue;
            }
            if ("removeAxiom".equals(op)) {
                JsonNode axiom = operation.get("axiom");
                if (axiom == null || !axiom.isObject()) continue;
                String type = text(axiom, "type");
                boolean scoped = axiom.hasNonNull("validFrom") || axiom.hasNonNull("validUntil");
                Instant vf = instantOrNull(axiom, "validFrom");
                Instant vu = instantOrNull(axiom, "validUntil");
                if ("DataPropertyAssertion".equals(type)) {
                    Literal literal = literal(baseOntology, requiredNode(axiom, "value"),
                        optionalLanguage(axiom, "language", defaultLanguage), optionalText(axiom, "datatype", null));
                    String subj = text(axiom, "subject");
                    String pred = text(axiom, "property");
                    retractedFacts.add(new ABoxTimelineService.RetractedFact(subj, pred, literal.asNode(), vf, vu, scoped));
                    for (String preSubj : expandPreOpIris(subj, priorRewrites)) {
                        for (String prePred : expandPreOpIris(pred, priorRewrites)) {
                            if (!preSubj.equals(subj) || !prePred.equals(pred)) {
                                retractedFacts.add(new ABoxTimelineService.RetractedFact(preSubj, prePred, literal.asNode(), vf, vu, scoped));
                            }
                        }
                    }
                } else if ("ObjectPropertyAssertion".equals(type)) {
                    String subj = text(axiom, "subject");
                    String pred = text(axiom, "property");
                    String obj = text(axiom, "object");
                    retractedFacts.add(new ABoxTimelineService.RetractedFact(subj, pred, NodeFactory.createURI(obj), vf, vu, scoped));
                    for (String preSubj : expandPreOpIris(subj, priorRewrites)) {
                        for (String prePred : expandPreOpIris(pred, priorRewrites)) {
                            for (String preObj : expandPreOpIris(obj, priorRewrites)) {
                                if (!preSubj.equals(subj) || !prePred.equals(pred) || !preObj.equals(obj)) {
                                    retractedFacts.add(new ABoxTimelineService.RetractedFact(preSubj, prePred, NodeFactory.createURI(preObj), vf, vu, scoped));
                                }
                            }
                        }
                    }
                } else if ("ClassAssertion".equals(type)) {
                    String ind = text(axiom, "individual");
                    String cls = text(axiom, "classIri");
                    retractedFacts.add(new ABoxTimelineService.RetractedFact(ind, RDF.type.getURI(), NodeFactory.createURI(cls), vf, vu, scoped));
                    for (String preInd : expandPreOpIris(ind, priorRewrites)) {
                        for (String preCls : expandPreOpIris(cls, priorRewrites)) {
                            if (!preInd.equals(ind) || !preCls.equals(cls)) {
                                retractedFacts.add(new ABoxTimelineService.RetractedFact(preInd, RDF.type.getURI(), NodeFactory.createURI(preCls), vf, vu, scoped));
                            }
                        }
                    }
                }
                continue;
            }
            if (!"addAxiom".equals(op)) continue;
            JsonNode axiom = operation.get("axiom");
            if (axiom == null || !axiom.isObject()) continue;
            String type = text(axiom, "type");
            if (("ObjectPropertyCharacteristic".equals(type) || "DatatypePropertyCharacteristic".equals(type))
                && OWL2.FunctionalProperty.getURI().equals(text(axiom, "characteristic"))) {
                declaredFunctional.add(text(axiom, "property"));
            }
        }
        return retractedFacts;
    }

    private static String reverseIri(String iri, List<ABoxTimelineService.EntityRewrite> priorRewrites) {
        String cur = iri;
        for (int i = priorRewrites.size() - 1; i >= 0; i--) {
            ABoxTimelineService.EntityRewrite rw = priorRewrites.get(i);
            if (rw.newIri().equals(cur)) cur = rw.oldIri();
        }
        return cur;
    }

    private static List<ABoxTimelineService.EntityRewrite> extractEntityRewrites(List<JsonNode> operations) {
        List<ABoxTimelineService.EntityRewrite> rewrites = new ArrayList<>();
        for (JsonNode operation : operations) {
            String op = text(operation, "op");
            if ("renameIri".equals(op)) {
                rewrites.add(new ABoxTimelineService.EntityRewrite(iriText(operation, "iri"), iriText(operation, "newIri")));
            } else if ("mergeEntity".equals(op)) {
                rewrites.add(new ABoxTimelineService.EntityRewrite(iriText(operation, "iri"), iriText(operation, "targetIri")));
            }
        }
        return rewrites;
    }

    private Set<ABoxTimelineService.FactKey> adjustFunctionalSnapshot(
        String projectId, Model ontology, List<FactValidityWindow> windows,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        Map<String, String> rewriteMap
    ) {
        return ChangeSetTemporalSnapshotSupport.adjustFunctionalSnapshot(
            timeline, projectId, ontology, windows, retractedFacts, rewriteMap
        );
    }

    public record PreflightReport(ProjectState candidate, List<ChangeSetPreflightConflict> conflicts) {}

    private ProjectState simulateOn(ProjectState current, List<JsonNode> operations) {
        Model ontology = ProjectService.copy(current.ontology());
        Model shapes = ProjectService.copy(current.shapes());
        for (JsonNode operation : operations) ChangeSetModelMutator.applyOperation(ontology, shapes, operation, current.defaultLanguage());
        require(!ontology.isEmpty(),
            "ChangeSet cannot leave ontology graph empty; primary owl:Ontology declaration or statements must remain");
        return projects.copyWithModels(current, ontology, shapes);
    }

    private record InBatchAssertion(String subject, Node node, String display, boolean windowed, Instant validFrom, Instant validUntil) {}

    List<ChangeSetPreflightConflict> detectConflicts(ProjectState base, List<JsonNode> operations) {
        Set<String> declaredFunctional = new HashSet<>();
        List<ABoxTimelineService.RetractedFact> retracted = extractRetractedFacts(
            base.ontology(), base.defaultLanguage(), operations, declaredFunctional
        );
        return detectConflicts(base, operations, declaredFunctional, retracted);
    }

    List<ChangeSetPreflightConflict> detectConflicts(
        ProjectState base,
        List<JsonNode> operations,
        Set<String> declaredFunctional,
        List<ABoxTimelineService.RetractedFact> retractedFacts
    ) {
        Model workingOnt = ProjectService.copy(base.ontology());
        Model workingShapes = ProjectService.copy(base.shapes());
        String defaultLanguage = base.defaultLanguage();
        List<ChangeSetPreflightConflict> conflicts = new ArrayList<>();

        // Build combined TBox view (base + in-batch SubClassOf/EquivalentClasses/DisjointClasses/PropertyCharacteristics/importRdfModule/rewrites)
        Model combinedTBox = ProjectService.copy(base.ontology());
        Set<String> functionalProps = new HashSet<>(declaredFunctional);
        Set<String> inverseFunctionalProps = new HashSet<>();
        Set<String> irreflexiveProps = new HashSet<>();
        Set<String> asymmetricProps = new HashSet<>();
        collectPropertyCharacteristics(base.ontology(), functionalProps, inverseFunctionalProps, irreflexiveProps, asymmetricProps);

        for (JsonNode operation : operations) {
            String op = text(operation, "op");
            if ("renameIri".equals(op) || "mergeEntity".equals(op)) {
                String oldIri = iriText(operation, "iri");
                String newIri = iriText(operation, "renameIri".equals(op) ? "newIri" : "targetIri");
                if (!oldIri.equals(newIri)) {
                    rewriteResource(combinedTBox, oldIri, newIri, true);
                }
            } else if ("importRdfModule".equals(op)) {
                Model importedOnt = parseRdfModuleGraphs(operation).ontology();
                combinedTBox.add(importedOnt);
                collectPropertyCharacteristics(importedOnt, functionalProps, inverseFunctionalProps, irreflexiveProps, asymmetricProps);
            } else if ("addAxiom".equals(op)) {
                JsonNode ax = requiredNode(operation, "axiom");
                String t = text(ax, "type");
                if ("SubClassOf".equals(t)) {
                    combinedTBox.add(combinedTBox.createResource(text(ax, "subClass")), RDFS.subClassOf, combinedTBox.createResource(text(ax, "superClass")));
                } else if ("EquivalentClasses".equals(t)) {
                    combinedTBox.add(combinedTBox.createResource(text(ax, "classIri")), OWL2.equivalentClass, combinedTBox.createResource(text(ax, "equivalentClass")));
                } else if ("DisjointClasses".equals(t)) {
                    combinedTBox.add(combinedTBox.createResource(text(ax, "classIri")), OWL2.disjointWith, combinedTBox.createResource(text(ax, "disjointClass")));
                } else if ("SubObjectPropertyOf".equals(t) || "SubDataPropertyOf".equals(t)) {
                    combinedTBox.add(combinedTBox.createResource(text(ax, "subProperty")), RDFS.subPropertyOf, combinedTBox.createResource(text(ax, "superProperty")));
                } else if ("InverseObjectProperties".equals(t)) {
                    combinedTBox.add(combinedTBox.createResource(text(ax, "property")), OWL2.inverseOf, combinedTBox.createResource(text(ax, "inverseProperty")));
                } else if ("ObjectPropertyCharacteristic".equals(t) || "DatatypePropertyCharacteristic".equals(t)) {
                    String ch = text(ax, "characteristic");
                    String prop = text(ax, "property");
                    combinedTBox.add(combinedTBox.createResource(prop), RDF.type, combinedTBox.createResource(ch));
                    if (OWL2.FunctionalProperty.getURI().equals(ch)) functionalProps.add(prop);
                    if (OWL2.InverseFunctionalProperty.getURI().equals(ch)) inverseFunctionalProps.add(prop);
                    if (OWL2.IrreflexiveProperty.getURI().equals(ch)) irreflexiveProps.add(prop);
                    if (OWL2.AsymmetricProperty.getURI().equals(ch)) asymmetricProps.add(prop);
                }
            }
        }
        collectPropertyCharacteristics(combinedTBox, functionalProps, inverseFunctionalProps, irreflexiveProps, asymmetricProps);
        propagateCharacteristicsToSubproperties(
            RdfCanonicalizer.computePropertyRelationClosure(combinedTBox),
            functionalProps, inverseFunctionalProps, irreflexiveProps, asymmetricProps
        );
        Map<String, String> sameAsRep = OntologyImportService.buildUriSameAsRepresentatives(combinedTBox);
        Instant preflightNow = ABoxTimelineService.normalizeMicros(Instant.now());

        Map<String, List<InBatchAssertion>> inBatchDataValues = new HashMap<>();
        Map<String, List<InBatchAssertion>> inBatchObjectValues = new HashMap<>();
        Map<String, List<InBatchAssertion>> inBatchObjectByPropObj = new HashMap<>();
        Map<String, List<String>> inBatchTypes = new HashMap<>();
        List<ABoxTimelineService.EntityRewrite> appliedRewrites = new ArrayList<>();

        for (JsonNode operation : operations) {
            String op = text(operation, "op");
            if ("renameIri".equals(op) || "mergeEntity".equals(op)) {
                String oldIri = iriText(operation, "iri");
                String newIri = iriText(operation, "renameIri".equals(op) ? "newIri" : "targetIri");
                try {
                    ChangeSetModelMutator.applyOperation(workingOnt, workingShapes, operation, defaultLanguage);
                } catch (RuntimeException ex) {
                    LOG.debug("Deferring {} structural error during conflict preflight to simulateOn: {}", op, ex.getMessage());
                }
                if (!oldIri.equals(newIri)) {
                    appliedRewrites.add(new ABoxTimelineService.EntityRewrite(oldIri, newIri));
                    remapInBatchCollections(oldIri, newIri, inBatchDataValues, inBatchObjectValues, inBatchObjectByPropObj, inBatchTypes);
                }
                continue;
            }
            if ("createEntity".equals(op) || "copyEntity".equals(op) || "moveClass".equals(op)
                || "setAnnotation".equals(op) || "removeAnnotation".equals(op)
                || "deprecateEntity".equals(op) || "setOntologyImports".equals(op)) {
                try {
                    ChangeSetModelMutator.applyOperation(workingOnt, workingShapes, operation, defaultLanguage);
                } catch (RuntimeException ex) {
                    LOG.debug("Deferring {} structural error during conflict preflight to simulateOn: {}", op, ex.getMessage());
                }
                continue;
            }
            if ("importRdfModule".equals(op)) {
                Model imported = parseRdfModuleGraphs(operation).ontology();
                StmtIterator it = imported.listStatements();
                while (it.hasNext()) {
                    Statement stmt = it.next();
                    if (!stmt.getSubject().isURIResource()) continue;
                    String subject = stmt.getSubject().getURI();
                    String property = stmt.getPredicate().getURI();
                    String spKey = subject + "|" + property;
                    RDFNode obj = stmt.getObject();
                    if (RDF.type.equals(stmt.getPredicate()) && obj.isURIResource()) {
                        String classIri = obj.asResource().getURI();
                        if (!ENTITY_DECLARATION_TYPES.contains(classIri) && !OWL2.Ontology.getURI().equals(classIri)) {
                            checkDisjointClassAssertions(base.id(), workingOnt, combinedTBox, subject, classIri, inBatchTypes, retractedFacts, conflicts);
                            inBatchTypes.computeIfAbsent(subject, ignored -> new ArrayList<>()).add(classIri);
                        }
                        continue;
                    }
                    if (obj.isLiteral() && functionalProps.contains(property)) {
                        Literal lit = obj.asLiteral();
                        checkFunctionalDataAssertion(base.id(), workingOnt, subject, property, lit, false, null, null, true, inBatchDataValues, retractedFacts, appliedRewrites, conflicts);
                        inBatchDataValues.computeIfAbsent(spKey, ignored -> new ArrayList<>())
                            .add(new InBatchAssertion(subject, lit.asNode(), lit.getLexicalForm(), false, null, null));
                    } else if (obj.isURIResource()) {
                        String objIri = obj.asResource().getURI();
                        Node objNode = NodeFactory.createURI(objIri);
                        checkObjectPropertyCharacteristics(
                            base.id(), workingOnt, subject, property, objIri, objNode, false, null, null,
                            functionalProps.contains(property), inverseFunctionalProps.contains(property),
                            irreflexiveProps.contains(property), asymmetricProps.contains(property),
                            sameAsRep, inBatchObjectValues, inBatchObjectByPropObj, retractedFacts, appliedRewrites, conflicts
                        );
                        inBatchObjectValues.computeIfAbsent(spKey, ignored -> new ArrayList<>())
                            .add(new InBatchAssertion(subject, objNode, objIri, false, null, null));
                        inBatchObjectByPropObj.computeIfAbsent(property + "|" + objIri, ignored -> new ArrayList<>())
                            .add(new InBatchAssertion(subject, objNode, objIri, false, null, null));
                    }
                }
                // Re-verify surviving working-ontology ABox assertions when an imported module introduces new property characteristics
                Model combinedModuleCheck = ProjectService.copy(workingOnt).add(imported);
                try {
                    OntologyImportService.verifyPropertyCharacteristics(combinedModuleCheck, "");
                } catch (ChangeSetRejectedException characteristicViolation) {
                    conflicts.add(new ChangeSetPreflightConflict(
                        "VALUE", "ERROR", base.baseIri(), OWL2.FunctionalProperty.getURI(),
                        "EXISTING_ABOX", characteristicViolation.getMessage(), "REMOVE_PRIOR_VALUE"
                    ));
                }
                continue;
            }
            if (!"addAxiom".equals(op) && !"removeAxiom".equals(op)) continue;
            JsonNode axiom = requiredNode(operation, "axiom");
            String type = text(axiom, "type");
            if ("DataPropertyAssertion".equals(type)) {
                String subject = text(axiom, "subject");
                String property = text(axiom, "property");
                Literal literal = literal(workingOnt, requiredNode(axiom, "value"),
                    optionalLanguage(axiom, "language", defaultLanguage), optionalText(axiom, "datatype", null));
                String spKey = subject + "|" + property;
                boolean scoped = axiom.hasNonNull("validFrom") || axiom.hasNonNull("validUntil");
                Instant rawVf = instantOrNull(axiom, "validFrom");
                Instant vu = instantOrNull(axiom, "validUntil");
                Instant vf = (scoped && rawVf == null && vu != null) ? preflightNow : rawVf;
                if ("removeAxiom".equals(op)) {
                    List<InBatchAssertion> priorBatch = inBatchDataValues.get(spKey);
                    if (priorBatch != null) {
                        priorBatch.removeIf(item -> ABoxTimelineService.nodesValueEqual(item.node(), literal.asNode())
                            && (!scoped || ((java.util.Objects.equals(rawVf, item.validFrom()) || java.util.Objects.equals(vf, item.validFrom()))
                                && java.util.Objects.equals(vu, item.validUntil()))));
                    }
                    if (!scoped || timeline.isFullyRetracted(base.id(), subject, property, literal.asNode(), retractedFacts)) {
                        try {
                            removeAxiom(workingOnt, axiom, defaultLanguage);
                        } catch (RuntimeException ex) {
                            LOG.debug("Preflight removeAxiom(DataPropertyAssertion) skipped on working model: {}", ex.getMessage());
                        }
                    }
                    continue;
                }
                boolean functional = functionalProps.contains(property);
                checkFunctionalDataAssertion(base.id(), workingOnt, subject, property, literal, scoped, vf, vu, functional, inBatchDataValues, retractedFacts, appliedRewrites, conflicts);
                inBatchDataValues.computeIfAbsent(spKey, ignored -> new ArrayList<>())
                    .add(new InBatchAssertion(subject, literal.asNode(), literal.getLexicalForm(), scoped, vf, vu));
            } else if ("ObjectPropertyAssertion".equals(type)) {
                String subject = text(axiom, "subject");
                String property = text(axiom, "property");
                String object = text(axiom, "object");
                String spKey = subject + "|" + property;
                Node objectNode = NodeFactory.createURI(object);
                boolean scoped = axiom.hasNonNull("validFrom") || axiom.hasNonNull("validUntil");
                Instant rawVf = instantOrNull(axiom, "validFrom");
                Instant vu = instantOrNull(axiom, "validUntil");
                Instant vf = (scoped && rawVf == null && vu != null) ? preflightNow : rawVf;
                if ("removeAxiom".equals(op)) {
                    List<InBatchAssertion> priorBatch = inBatchObjectValues.get(spKey);
                    if (priorBatch != null) {
                        priorBatch.removeIf(item -> ABoxTimelineService.nodesValueEqual(item.node(), objectNode)
                            && (!scoped || ((java.util.Objects.equals(rawVf, item.validFrom()) || java.util.Objects.equals(vf, item.validFrom()))
                                && java.util.Objects.equals(vu, item.validUntil()))));
                    }
                    List<InBatchAssertion> invBatch = inBatchObjectByPropObj.get(property + "|" + object);
                    if (invBatch != null) {
                        invBatch.removeIf(item -> subject.equals(item.subject())
                            && (!scoped || ((java.util.Objects.equals(rawVf, item.validFrom()) || java.util.Objects.equals(vf, item.validFrom()))
                                && java.util.Objects.equals(vu, item.validUntil()))));
                    }
                    if (!scoped || timeline.isFullyRetracted(base.id(), subject, property, objectNode, retractedFacts)) {
                        try {
                            removeAxiom(workingOnt, axiom, defaultLanguage);
                        } catch (RuntimeException ex) {
                            LOG.debug("Preflight removeAxiom(ObjectPropertyAssertion) skipped on working model: {}", ex.getMessage());
                        }
                    }
                    continue;
                }
                checkObjectPropertyCharacteristics(
                    base.id(), workingOnt, subject, property, object, objectNode, scoped, vf, vu,
                    functionalProps.contains(property), inverseFunctionalProps.contains(property),
                    irreflexiveProps.contains(property), asymmetricProps.contains(property),
                    sameAsRep, inBatchObjectValues, inBatchObjectByPropObj, retractedFacts, appliedRewrites, conflicts
                );
                inBatchObjectValues.computeIfAbsent(spKey, ignored -> new ArrayList<>())
                    .add(new InBatchAssertion(subject, objectNode, object, scoped, vf, vu));
                inBatchObjectByPropObj.computeIfAbsent(property + "|" + object, ignored -> new ArrayList<>())
                    .add(new InBatchAssertion(subject, objectNode, object, scoped, vf, vu));
            } else if ("ClassAssertion".equals(type)) {
                String individual = text(axiom, "individual");
                String classIri = text(axiom, "classIri");
                if ("removeAxiom".equals(op)) {
                    List<String> priorBatch = inBatchTypes.get(individual);
                    if (priorBatch != null) priorBatch.remove(classIri);
                    boolean scoped = axiom.hasNonNull("validFrom") || axiom.hasNonNull("validUntil");
                    if (!scoped || timeline.isFullyRetracted(base.id(), individual, RDF.type.getURI(), NodeFactory.createURI(classIri), retractedFacts)) {
                        try {
                            removeAxiom(workingOnt, axiom, defaultLanguage);
                        } catch (RuntimeException ex) {
                            LOG.debug("Preflight removeAxiom(ClassAssertion) skipped on working model: {}", ex.getMessage());
                        }
                    }
                    continue;
                }
                checkDisjointClassAssertions(base.id(), workingOnt, combinedTBox, individual, classIri, inBatchTypes, retractedFacts, conflicts);
                inBatchTypes.computeIfAbsent(individual, ignored -> new ArrayList<>()).add(classIri);
            } else if ("removeAxiom".equals(op)) {
                try {
                    removeAxiom(workingOnt, axiom, defaultLanguage);
                } catch (RuntimeException ex) {
                    LOG.debug("Preflight removeAxiom({}) skipped on working model: {}", type, ex.getMessage());
                }
            }
        }
        return List.copyOf(conflicts);
    }

    private static void remapInBatchCollections(
        String oldIri,
        String newIri,
        Map<String, List<InBatchAssertion>> inBatchDataValues,
        Map<String, List<InBatchAssertion>> inBatchObjectValues,
        Map<String, List<InBatchAssertion>> inBatchObjectByPropObj,
        Map<String, List<String>> inBatchTypes
    ) {
        Map<String, List<InBatchAssertion>> remappedData = new HashMap<>();
        for (var entry : inBatchDataValues.entrySet()) {
            String[] sp = entry.getKey().split("\\|", 2);
            String s = oldIri.equals(sp[0]) ? newIri : sp[0];
            String p = sp.length > 1 && oldIri.equals(sp[1]) ? newIri : (sp.length > 1 ? sp[1] : "");
            List<InBatchAssertion> bucket = remappedData.computeIfAbsent(s + "|" + p, k -> new ArrayList<>());
            for (InBatchAssertion a : entry.getValue()) {
                String ns = oldIri.equals(a.subject()) ? newIri : a.subject();
                bucket.add(new InBatchAssertion(ns, a.node(), a.display(), a.windowed(), a.validFrom(), a.validUntil()));
            }
        }
        inBatchDataValues.clear();
        inBatchDataValues.putAll(remappedData);

        Map<String, List<InBatchAssertion>> remappedObj = new HashMap<>();
        for (var entry : inBatchObjectValues.entrySet()) {
            String[] sp = entry.getKey().split("\\|", 2);
            String s = oldIri.equals(sp[0]) ? newIri : sp[0];
            String p = sp.length > 1 && oldIri.equals(sp[1]) ? newIri : (sp.length > 1 ? sp[1] : "");
            List<InBatchAssertion> bucket = remappedObj.computeIfAbsent(s + "|" + p, k -> new ArrayList<>());
            for (InBatchAssertion a : entry.getValue()) {
                String ns = oldIri.equals(a.subject()) ? newIri : a.subject();
                Node nn = a.node().isURI() && oldIri.equals(a.node().getURI()) ? NodeFactory.createURI(newIri) : a.node();
                String nd = oldIri.equals(a.display()) ? newIri : a.display();
                bucket.add(new InBatchAssertion(ns, nn, nd, a.windowed(), a.validFrom(), a.validUntil()));
            }
        }
        inBatchObjectValues.clear();
        inBatchObjectValues.putAll(remappedObj);

        Map<String, List<InBatchAssertion>> remappedInv = new HashMap<>();
        for (var entry : inBatchObjectByPropObj.entrySet()) {
            String[] po = entry.getKey().split("\\|", 2);
            String p = oldIri.equals(po[0]) ? newIri : po[0];
            String o = po.length > 1 && oldIri.equals(po[1]) ? newIri : (po.length > 1 ? po[1] : "");
            List<InBatchAssertion> bucket = remappedInv.computeIfAbsent(p + "|" + o, k -> new ArrayList<>());
            for (InBatchAssertion a : entry.getValue()) {
                String ns = oldIri.equals(a.subject()) ? newIri : a.subject();
                Node nn = a.node().isURI() && oldIri.equals(a.node().getURI()) ? NodeFactory.createURI(newIri) : a.node();
                String nd = oldIri.equals(a.display()) ? newIri : a.display();
                bucket.add(new InBatchAssertion(ns, nn, nd, a.windowed(), a.validFrom(), a.validUntil()));
            }
        }
        inBatchObjectByPropObj.clear();
        inBatchObjectByPropObj.putAll(remappedInv);

        Map<String, List<String>> remappedTypes = new HashMap<>();
        for (var entry : inBatchTypes.entrySet()) {
            String ind = oldIri.equals(entry.getKey()) ? newIri : entry.getKey();
            List<String> bucket = remappedTypes.computeIfAbsent(ind, k -> new ArrayList<>());
            for (String cls : entry.getValue()) {
                bucket.add(oldIri.equals(cls) ? newIri : cls);
            }
        }
        inBatchTypes.clear();
        inBatchTypes.putAll(remappedTypes);
    }

    static void propagateCharacteristicsToSubproperties(
        RdfCanonicalizer.PropertyRelationClosure propRel,
        Set<String> functional, Set<String> inverseFunctional,
        Set<String> irreflexive, Set<String> asymmetric
    ) {
        Set<String> origFunc = new HashSet<>(functional);
        Set<String> origIfp = new HashSet<>(inverseFunctional);
        Set<String> origIrr = new HashSet<>(irreflexive);
        Set<String> origAsym = new HashSet<>(asymmetric);
        for (String prop : propRel.allKnownProperties()) {
            for (String fwd : propRel.forwardOf(prop)) {
                if (origFunc.contains(fwd)) functional.add(prop);
                if (origIfp.contains(fwd)) inverseFunctional.add(prop);
                if (origIrr.contains(fwd)) irreflexive.add(prop);
                if (origAsym.contains(fwd)) asymmetric.add(prop);
            }
            for (String inv : propRel.inverseOf(prop)) {
                if (origFunc.contains(inv)) inverseFunctional.add(prop);
                if (origIfp.contains(inv)) functional.add(prop);
                if (origIrr.contains(inv)) irreflexive.add(prop);
                if (origAsym.contains(inv)) asymmetric.add(prop);
            }
        }
    }

    static void collectPropertyCharacteristics(
        Model model, Set<String> functional, Set<String> inverseFunctional,
        Set<String> irreflexive, Set<String> asymmetric
    ) {
        model.listSubjectsWithProperty(RDF.type, OWL2.FunctionalProperty).forEachRemaining(r -> {
            if (r.isURIResource()) functional.add(r.getURI());
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.InverseFunctionalProperty).forEachRemaining(r -> {
            if (r.isURIResource()) inverseFunctional.add(r.getURI());
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.IrreflexiveProperty).forEachRemaining(r -> {
            if (r.isURIResource()) irreflexive.add(r.getURI());
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.AsymmetricProperty).forEachRemaining(r -> {
            if (r.isURIResource()) asymmetric.add(r.getURI());
        });
    }

    private void checkFunctionalDataAssertion(
        String projectId, Model ontology, String subject, String property, Literal literal,
        boolean windowed, Instant vf, Instant vu, boolean functional,
        Map<String, List<InBatchAssertion>> inBatchDataValues,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        List<ABoxTimelineService.EntityRewrite> appliedRewrites,
        List<ChangeSetPreflightConflict> conflicts
    ) {
        String spKey = subject + "|" + property;
        String origSubj = appliedRewrites.isEmpty() ? subject : reverseIri(subject, appliedRewrites);
        String origPred = appliedRewrites.isEmpty() ? property : reverseIri(property, appliedRewrites);
        StmtIterator existing = ontology.listStatements(
            ontology.createResource(subject), ontology.createProperty(property), (RDFNode) null);
        while (existing.hasNext()) {
            Statement statement = existing.next();
            if (!statement.getObject().isLiteral()) continue;
            Literal prior = statement.getLiteral();
            if (ABoxTimelineService.nodesValueEqual(prior.asNode(), literal.asNode())) continue;
            if (timeline.isFullyRetracted(projectId, subject, property, prior.asNode(), retractedFacts)) continue;
            if (windowed && (timeline.hasDisjointActiveWindows(projectId, subject, property, prior, vf, vu, retractedFacts)
                || ((!origSubj.equals(subject) || !origPred.equals(property))
                    && timeline.hasDisjointActiveWindows(projectId, origSubj, origPred, prior, vf, vu, retractedFacts)))) {
                continue;
            }
            conflicts.add(new ChangeSetPreflightConflict("VALUE", functional ? "ERROR" : "WARNING",
                subject, property, prior.getLexicalForm(), literal.getLexicalForm(),
                functional ? "REMOVE_PRIOR_VALUE" : "CONFIRM_MULTI_VALUE"));
        }
        for (InBatchAssertion prior : inBatchDataValues.getOrDefault(spKey, List.of())) {
            if (ABoxTimelineService.nodesValueEqual(prior.node(), literal.asNode())) continue;
            if (windowed && prior.windowed()) continue; // Pairwise windowed overlaps handled by temporalOverlaps()
            conflicts.add(new ChangeSetPreflightConflict("VALUE", functional ? "ERROR" : "WARNING",
                subject, property, prior.display(), literal.getLexicalForm(),
                functional ? "REMOVE_PRIOR_VALUE" : "CONFIRM_MULTI_VALUE"));
        }
    }

    private void checkObjectPropertyCharacteristics(
        String projectId, Model ontology, String subject, String property, String object, Node objectNode,
        boolean windowed, Instant vf, Instant vu,
        boolean functional, boolean inverseFunctional, boolean irreflexive, boolean asymmetric,
        Map<String, String> sameAsRep,
        Map<String, List<InBatchAssertion>> inBatchObjectValues,
        Map<String, List<InBatchAssertion>> inBatchObjectByPropObj,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        List<ABoxTimelineService.EntityRewrite> appliedRewrites,
        List<ChangeSetPreflightConflict> conflicts
    ) {
        String spKey = subject + "|" + property;
        String origSubj = appliedRewrites.isEmpty() ? subject : reverseIri(subject, appliedRewrites);
        String origPred = appliedRewrites.isEmpty() ? property : reverseIri(property, appliedRewrites);
        String origObj = appliedRewrites.isEmpty() ? object : reverseIri(object, appliedRewrites);
        String repSubj = sameAsRep.getOrDefault(subject, subject);
        String repObj = sameAsRep.getOrDefault(object, object);
        if ((irreflexive || asymmetric) && repSubj.equals(repObj)) {
            conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                subject, property, subject, object, "REMOVE_PRIOR_VALUE"));
        }
        if (asymmetric && !repSubj.equals(repObj)) {
            Resource objRes = ontology.createResource(object);
            Property prop = ontology.createProperty(property);
            Resource subjRes = ontology.createResource(subject);
            Node subjNode = NodeFactory.createURI(subject);
            Node origSubjNode = NodeFactory.createURI(origSubj);
            if (ontology.contains(objRes, prop, subjRes)
                && !timeline.isFullyRetracted(projectId, object, property, subjNode, retractedFacts)
                && !(windowed && (timeline.hasDisjointActiveWindows(projectId, object, property, subjNode, vf, vu, retractedFacts)
                    || ((!origObj.equals(object) || !origPred.equals(property) || !origSubj.equals(subject))
                        && timeline.hasDisjointActiveWindows(projectId, origObj, origPred, origSubjNode, vf, vu, retractedFacts))))) {
                conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                    subject, property, object + " -> " + subject, subject + " -> " + object, "REMOVE_PRIOR_VALUE"));
            }
            String reverseSpKey = object + "|" + property;
            for (InBatchAssertion rev : inBatchObjectValues.getOrDefault(reverseSpKey, List.of())) {
                if (ABoxTimelineService.nodesValueEqual(rev.node(), subjNode) && intervalsOverlap(vf, vu, windowed, rev.validFrom(), rev.validUntil(), rev.windowed())) {
                    conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                        subject, property, object + " -> " + subject, subject + " -> " + object, "REMOVE_PRIOR_VALUE"));
                }
            }
        }
        if (functional) {
            StmtIterator existing = ontology.listStatements(
                ontology.createResource(subject), ontology.createProperty(property), (RDFNode) null);
            while (existing.hasNext()) {
                Statement statement = existing.next();
                if (!statement.getObject().isURIResource()) continue;
                String priorIri = statement.getObject().asResource().getURI();
                if (priorIri == null || priorIri.equals(object) || sameAsRep.getOrDefault(priorIri, priorIri).equals(repObj)) continue;
                Node priorNode = NodeFactory.createURI(priorIri);
                String origPrior = appliedRewrites.isEmpty() ? priorIri : reverseIri(priorIri, appliedRewrites);
                if (timeline.isFullyRetracted(projectId, subject, property, priorNode, retractedFacts)) continue;
                if (windowed && (timeline.hasDisjointActiveWindows(projectId, subject, property, priorNode, vf, vu, retractedFacts)
                    || ((!origSubj.equals(subject) || !origPred.equals(property) || !origPrior.equals(priorIri))
                        && timeline.hasDisjointActiveWindows(projectId, origSubj, origPred, NodeFactory.createURI(origPrior), vf, vu, retractedFacts)))) {
                    continue;
                }
                conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                    subject, property, priorIri, object, "REMOVE_PRIOR_VALUE"));
            }
            for (InBatchAssertion prior : inBatchObjectValues.getOrDefault(spKey, List.of())) {
                if (ABoxTimelineService.nodesValueEqual(prior.node(), objectNode)) continue;
                if (prior.node().isURI() && sameAsRep.getOrDefault(prior.node().getURI(), prior.node().getURI()).equals(repObj)) continue;
                if (windowed && prior.windowed()) continue;
                conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                    subject, property, prior.display(), object, "REMOVE_PRIOR_VALUE"));
            }
        }
        if (inverseFunctional) {
            StmtIterator existingSubjects = ontology.listStatements(
                null, ontology.createProperty(property), ontology.createResource(object));
            while (existingSubjects.hasNext()) {
                Statement statement = existingSubjects.next();
                if (!statement.getSubject().isURIResource()) continue;
                String priorSubj = statement.getSubject().getURI();
                if (priorSubj == null || priorSubj.equals(subject) || sameAsRep.getOrDefault(priorSubj, priorSubj).equals(repSubj)) continue;
                String origPriorSubj = appliedRewrites.isEmpty() ? priorSubj : reverseIri(priorSubj, appliedRewrites);
                if (timeline.isFullyRetracted(projectId, priorSubj, property, objectNode, retractedFacts)) continue;
                if (windowed && (timeline.hasDisjointActiveWindows(projectId, priorSubj, property, objectNode, vf, vu, retractedFacts)
                    || ((!origPriorSubj.equals(priorSubj) || !origPred.equals(property) || !origObj.equals(object))
                        && timeline.hasDisjointActiveWindows(projectId, origPriorSubj, origPred, NodeFactory.createURI(origObj), vf, vu, retractedFacts)))) {
                    continue;
                }
                conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                    subject, property, priorSubj, subject, "REMOVE_PRIOR_VALUE"));
            }
            for (InBatchAssertion prior : inBatchObjectByPropObj.getOrDefault(property + "|" + object, List.of())) {
                if (subject.equals(prior.subject()) || sameAsRep.getOrDefault(prior.subject(), prior.subject()).equals(repSubj)) continue;
                if (!intervalsOverlap(vf, vu, windowed, prior.validFrom(), prior.validUntil(), prior.windowed())) continue;
                conflicts.add(new ChangeSetPreflightConflict("VALUE", "ERROR",
                    subject, property, prior.subject(), subject, "REMOVE_PRIOR_VALUE"));
            }
        }
    }

    private static boolean intervalsOverlap(Instant f1, Instant u1, boolean w1, Instant f2, Instant u2, boolean w2) {
        if (!w1 || !w2) return true;
        Instant s1 = f1 != null ? f1 : Instant.EPOCH;
        Instant e1 = u1 != null ? u1 : Instant.parse("9999-12-31T23:59:59Z");
        Instant s2 = f2 != null ? f2 : Instant.EPOCH;
        Instant e2 = u2 != null ? u2 : Instant.parse("9999-12-31T23:59:59Z");
        return s1.isBefore(e2) && e1.isAfter(s2);
    }

    private void checkDisjointClassAssertions(
        String projectId, Model baseOntology, Model combinedTBox, String individual, String classIri,
        Map<String, List<String>> inBatchTypes,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        List<ChangeSetPreflightConflict> conflicts
    ) {
        StmtIterator asserted = baseOntology.listStatements(baseOntology.createResource(individual), RDF.type, (RDFNode) null);
        while (asserted.hasNext()) {
            Statement statement = asserted.next();
            if (!statement.getObject().isURIResource()) continue;
            String prior = statement.getObject().asResource().getURI();
            if (prior == null || ENTITY_DECLARATION_TYPES.contains(prior)) continue;
            if (timeline.isFullyRetracted(projectId, individual, RDF.type.getURI(), NodeFactory.createURI(prior), retractedFacts)) continue;
            if (classesDisjoint(combinedTBox, classIri, prior)) {
                conflicts.add(new ChangeSetPreflightConflict("TYPE", "ERROR",
                    individual, RDF.type.getURI(), prior, classIri, "CHOOSE_PRIMARY_TYPE"));
            }
        }
        for (String prior : inBatchTypes.getOrDefault(individual, List.of())) {
            if (classesDisjoint(combinedTBox, classIri, prior)) {
                conflicts.add(new ChangeSetPreflightConflict("TYPE", "ERROR",
                    individual, RDF.type.getURI(), prior, classIri, "CHOOSE_PRIMARY_TYPE"));
            }
        }
    }

    private static boolean classesDisjoint(Model tbox, String leftIri, String rightIri) {
        Set<Resource> leftClosure = ancestorClasses(tbox, tbox.createResource(leftIri));
        Set<Resource> rightClosure = ancestorClasses(tbox, tbox.createResource(rightIri));
        for (Resource l : leftClosure) {
            for (Resource r : rightClosure) {
                if (tbox.contains(l, OWL2.disjointWith, r) || tbox.contains(r, OWL2.disjointWith, l)) {
                    return true;
                }
            }
        }
        // Check owl:AllDisjointClasses owl:members (...)
        StmtIterator allDisjoint = tbox.listStatements(null, RDF.type, OWL2.AllDisjointClasses);
        while (allDisjoint.hasNext()) {
            Resource node = allDisjoint.next().getSubject();
            Statement membersStmt = tbox.getProperty(node, OWL2.members);
            if (membersStmt == null) continue;
            List<Resource> members = readRdfList(tbox, membersStmt.getObject());
            Resource matchedLeft = null;
            Resource matchedRight = null;
            for (Resource member : members) {
                if (matchedLeft == null && leftClosure.contains(member)) matchedLeft = member;
                if (matchedRight == null && rightClosure.contains(member) && !member.equals(matchedLeft)) matchedRight = member;
            }
            if (matchedLeft != null && matchedRight != null && !matchedLeft.equals(matchedRight)) return true;
        }
        return false;
    }

    private static Set<Resource> ancestorClasses(Model tbox, Resource start) {
        Set<Resource> visited = new HashSet<>();
        Deque<Resource> queue = new ArrayDeque<>();
        visited.add(start);
        queue.add(start);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            tbox.listObjectsOfProperty(cur, RDFS.subClassOf).forEachRemaining(obj -> {
                if (obj.isResource() && visited.add(obj.asResource())) queue.addLast(obj.asResource());
            });
            tbox.listObjectsOfProperty(cur, OWL2.equivalentClass).forEachRemaining(obj -> {
                if (obj.isResource() && visited.add(obj.asResource())) queue.addLast(obj.asResource());
            });
            tbox.listSubjectsWithProperty(OWL2.equivalentClass, cur).forEachRemaining(subj -> {
                if (visited.add(subj)) queue.addLast(subj);
            });
            tbox.listObjectsOfProperty(cur, OWL2.intersectionOf).forEachRemaining(listHead -> {
                for (Resource member : readRdfResourceList(tbox, listHead)) {
                    if (visited.add(member)) queue.addLast(member);
                }
            });
        }
        return visited;
    }

    private static List<Resource> readRdfList(Model model, RDFNode head) {
        return readRdfResourceList(model, head).stream().filter(Resource::isURIResource).toList();
    }

    private static List<Resource> readRdfResourceList(Model model, RDFNode head) {
        List<Resource> items = new ArrayList<>();
        Set<Resource> seen = new HashSet<>();
        RDFNode cur = head;
        while (cur != null && cur.isResource() && items.size() < 4096) {
            Resource cell = cur.asResource();
            if (RDF.nil.equals(cell) || !seen.add(cell)) break;
            Statement first = model.getProperty(cell, RDF.first);
            if (first != null && first.getObject().isResource()) items.add(first.getObject().asResource());
            Statement rest = model.getProperty(cell, RDF.rest);
            cur = rest == null ? null : rest.getObject();
        }
        return items;
    }

    private record PriorRewriteStep(String oldIri, String newIri, boolean merge) {}
    private record TrackedRetractedWindow(List<FactValidityWindow> preOpCandidates, FactValidityWindow postOp) {}
    private record ResolvedRetractedWindow(List<FactValidityWindow> matchedPreOps, FactValidityWindow postOp) {}
    private record TrackedWindows(List<FactValidityWindow> added, List<TrackedRetractedWindow> retracted, List<FactValidityWindow> unwindowed) {}

    private List<ResolvedRetractedWindow> resolveMatchedRetractedWindows(
        String projectId, Model beforeOntology, List<TrackedRetractedWindow> trackedRetracted
    ) {
        List<ResolvedRetractedWindow> resolved = new ArrayList<>(trackedRetracted.size());
        for (TrackedRetractedWindow tr : trackedRetracted) {
            List<FactValidityWindow> matched = new ArrayList<>();
            for (FactValidityWindow cand : tr.preOpCandidates()) {
                boolean functional = ABoxTimelineService.isFunctionalPredicate(beforeOntology, cand.predicate());
                if (timeline.hasExactActiveOccurrence(projectId, cand, functional)) {
                    matched.add(cand);
                }
            }
            require(!matched.isEmpty(), "Window-scoped removeAxiom does not match any active timeline occurrence");
            resolved.add(new ResolvedRetractedWindow(matched, tr.postOp()));
        }
        return resolved;
    }

    private TrackedWindows extractTrackedWindows(
        Model scratch, String defaultLanguage, List<JsonNode> operations, Instant referenceNow
    ) {
        List<FactValidityWindow> added = new ArrayList<>();
        List<TrackedRetractedWindow> retracted = new ArrayList<>();
        List<FactValidityWindow> unwindowed = new ArrayList<>();
        List<PriorRewriteStep> priorRewrites = new ArrayList<>();
        for (JsonNode operation : operations) {
            String op = text(operation, "op");
            if ("renameIri".equals(op) || "mergeEntity".equals(op)) {
                String oldIri = iriText(operation, "iri");
                String newIri = iriText(operation, "renameIri".equals(op) ? "newIri" : "targetIri");
                priorRewrites.add(new PriorRewriteStep(oldIri, newIri, "mergeEntity".equals(op)));
                if (!oldIri.equals(newIri)) {
                    for (int i = 0; i < added.size(); i++) {
                        added.set(i, rewriteWindow(added.get(i), oldIri, newIri));
                    }
                    for (int i = 0; i < unwindowed.size(); i++) {
                        unwindowed.set(i, rewriteWindow(unwindowed.get(i), oldIri, newIri));
                    }
                    for (int i = 0; i < retracted.size(); i++) {
                        TrackedRetractedWindow tr = retracted.get(i);
                        retracted.set(i, new TrackedRetractedWindow(tr.preOpCandidates(), rewriteWindow(tr.postOp(), oldIri, newIri)));
                    }
                }
                continue;
            }
            if ("importRdfModule".equals(op)) {
                Model importedOnt = parseRdfModuleGraphs(operation).ontology();
                importedOnt.listStatements().forEachRemaining(st -> {
                    if (!st.getSubject().isURIResource()) return;
                    RDFNode obj = st.getObject();
                    if (!obj.isURIResource() && !obj.isLiteral()) return;
                    String predUri = st.getPredicate().getURI();
                    if (RDF.type.equals(st.getPredicate()) && obj.isURIResource()) {
                        String objUri = obj.asResource().getURI();
                        if (ENTITY_DECLARATION_TYPES.contains(objUri)
                            || OBJECT_PROPERTY_CHARACTERISTICS.contains(objUri)
                            || OWL2.Ontology.getURI().equals(objUri)
                            || RDFS.Datatype.getURI().equals(objUri)) {
                            return;
                        }
                    }
                    if (obj.isLiteral()) {
                        Literal lit = obj.asLiteral();
                        unwindowed.add(new FactValidityWindow(
                            st.getSubject().getURI(), predUri, "LITERAL",
                            lit.getLexicalForm(), lit.getDatatypeURI(), lit.getLanguage(),
                            referenceNow, null
                        ));
                    } else {
                        unwindowed.add(new FactValidityWindow(
                            st.getSubject().getURI(), predUri, "RESOURCE",
                            obj.asResource().getURI(), null, null,
                            referenceNow, null
                        ));
                    }
                });
                continue;
            }
            if (!"addAxiom".equals(op) && !"removeAxiom".equals(op)) continue;
            JsonNode axiom = operation.get("axiom");
            if (axiom == null || !axiom.isObject()) continue;
            String type = text(axiom, "type");
            if (!axiom.hasNonNull("validFrom") && !axiom.hasNonNull("validUntil")) {
                if ("ClassAssertion".equals(type) || "ObjectPropertyAssertion".equals(type) || "DataPropertyAssertion".equals(type)) {
                    if ("addAxiom".equals(op)) {
                        unwindowed.add(buildValidityWindow(scratch, defaultLanguage, axiom, type, referenceNow, null));
                    } else {
                        FactValidityWindow removed = buildValidityWindow(scratch, defaultLanguage, axiom, type, null, null);
                        Node removedNode = windowObjectNode(removed);
                        unwindowed.removeIf(item -> item.subject().equals(removed.subject())
                            && item.predicate().equals(removed.predicate())
                            && ABoxTimelineService.nodesValueEqual(windowObjectNode(item), removedNode));
                    }
                }
                continue;
            }
            Instant validFrom = instantOrNull(axiom, "validFrom");
            Instant validUntil = instantOrNull(axiom, "validUntil");
            if ("addAxiom".equals(op)) {
                Instant effectiveFrom = validFrom != null ? validFrom : referenceNow;
                if (validUntil != null && !effectiveFrom.isBefore(validUntil)) {
                    throw new ChangeSetRejectedException("Validity window requires validFrom < validUntil on " + type);
                }
                added.add(buildValidityWindow(scratch, defaultLanguage, axiom, type, effectiveFrom, validUntil));
            } else {
                if (validFrom != null && validUntil != null && !validFrom.isBefore(validUntil)) {
                    throw new ChangeSetRejectedException("Validity window requires validFrom < validUntil on " + type);
                }
                FactValidityWindow raw = buildValidityWindow(scratch, defaultLanguage, axiom, type, validFrom, validUntil);
                List<FactValidityWindow> preOpCandidates = expandPreOpWindows(raw, priorRewrites);
                retracted.add(new TrackedRetractedWindow(preOpCandidates, raw));
            }
        }
        return new TrackedWindows(added, retracted, unwindowed);
    }

    private static Node windowObjectNode(FactValidityWindow w) {
        if ("RESOURCE".equals(w.objectKind())) {
            return NodeFactory.createURI(w.objectValue());
        }
        if (w.objectLang() != null && !w.objectLang().isBlank()) {
            return NodeFactory.createLiteralLang(w.objectValue(), w.objectLang());
        }
        if (w.objectDatatype() != null && !w.objectDatatype().isBlank()) {
            return NodeFactory.createLiteralDT(w.objectValue(), TypeMapper.getInstance().getSafeTypeByName(w.objectDatatype()));
        }
        return NodeFactory.createLiteralString(w.objectValue());
    }

    private FactValidityWindow buildValidityWindow(
        Model scratch, String defaultLanguage, JsonNode axiom, String type, Instant validFrom, Instant validUntil
    ) {
        return switch (type) {
            case "ClassAssertion" -> new FactValidityWindow(
                iriText(axiom, "individual"), RDF.type.getURI(), "RESOURCE", iriText(axiom, "classIri"),
                null, null, validFrom, validUntil);
            case "ObjectPropertyAssertion" -> new FactValidityWindow(
                iriText(axiom, "subject"), iriText(axiom, "property"), "RESOURCE", iriText(axiom, "object"),
                null, null, validFrom, validUntil);
            case "DataPropertyAssertion" -> {
                Literal literal = literal(scratch, requiredNode(axiom, "value"),
                    optionalLanguage(axiom, "language", defaultLanguage), optionalText(axiom, "datatype", null));
                yield new FactValidityWindow(
                    iriText(axiom, "subject"), iriText(axiom, "property"), "LITERAL",
                    literal.getLexicalForm(), literal.getDatatypeURI(), literal.getLanguage(),
                    validFrom, validUntil);
            }
            default -> throw new ChangeSetRejectedException(
                "Validity windows only apply to assertion axioms, not: " + type);
        };
    }

    private static FactValidityWindow rewriteWindow(FactValidityWindow w, String oldIri, String newIri) {
        String s = oldIri.equals(w.subject()) ? newIri : w.subject();
        String p = oldIri.equals(w.predicate()) ? newIri : w.predicate();
        String o = "RESOURCE".equals(w.objectKind()) && oldIri.equals(w.objectValue()) ? newIri : w.objectValue();
        if (s.equals(w.subject()) && p.equals(w.predicate()) && o.equals(w.objectValue())) {
            return w;
        }
        return new FactValidityWindow(s, p, w.objectKind(), o, w.objectDatatype(), w.objectLang(), w.validFrom(), w.validUntil());
    }

    private static List<String> expandPreOpIris(String iri, List<PriorRewriteStep> priorRewrites) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        candidates.add(iri);
        for (int i = priorRewrites.size() - 1; i >= 0; i--) {
            PriorRewriteStep rw = priorRewrites.get(i);
            if (rw.oldIri().equals(rw.newIri()) || !candidates.contains(rw.newIri())) continue;
            if (rw.merge()) {
                candidates.add(rw.oldIri());
            } else {
                LinkedHashSet<String> replaced = new LinkedHashSet<>();
                for (String c : candidates) {
                    replaced.add(c.equals(rw.newIri()) ? rw.oldIri() : c);
                }
                candidates = replaced;
            }
        }
        return List.copyOf(candidates);
    }

    private static List<FactValidityWindow> expandPreOpWindows(
        FactValidityWindow raw, List<PriorRewriteStep> priorRewrites
    ) {
        if (priorRewrites.isEmpty()) return List.of(raw);
        List<String> subjs = expandPreOpIris(raw.subject(), priorRewrites);
        List<String> preds = expandPreOpIris(raw.predicate(), priorRewrites);
        List<String> objs = "RESOURCE".equals(raw.objectKind())
            ? expandPreOpIris(raw.objectValue(), priorRewrites)
            : List.of(raw.objectValue());
        List<FactValidityWindow> result = new ArrayList<>(subjs.size() * preds.size() * objs.size());
        for (String s : subjs) {
            for (String p : preds) {
                for (String o : objs) {
                    result.add(new FactValidityWindow(
                        s, p, raw.objectKind(), o, raw.objectDatatype(), raw.objectLang(),
                        raw.validFrom(), raw.validUntil()
                    ));
                }
            }
        }
        return result;
    }

    static Statement statementForWindow(Model model, FactValidityWindow window) {
        if (window.subject() == null || window.predicate() == null || window.objectValue() == null) return null;
        Resource subject = model.createResource(window.subject());
        Property predicate = model.createProperty(window.predicate());
        if ("RESOURCE".equals(window.objectKind())) {
            return model.createStatement(subject, predicate, model.createResource(window.objectValue()));
        }
        if (window.objectLang() != null && !window.objectLang().isBlank()) {
            return model.createStatement(subject, predicate, model.createLiteral(window.objectValue(), window.objectLang()));
        }
        if (window.objectDatatype() != null && !window.objectDatatype().isBlank()) {
            return model.createStatement(
                subject, predicate,
                model.createTypedLiteral(window.objectValue(), TypeMapper.getInstance().getSafeTypeByName(window.objectDatatype()))
            );
        }
        return model.createStatement(subject, predicate, model.createLiteral(window.objectValue()));
    }

    private static Instant instantOrNull(JsonNode axiom, String field) {
        JsonNode value = axiom.get(field);
        if (value == null || value.isNull() || value.asText().isBlank()) return null;
        try {
            return ABoxTimelineService.normalizeMicros(OffsetDateTime.parse(value.asText()).toInstant());
        } catch (java.time.format.DateTimeParseException exception) {
            throw new ChangeSetRejectedException(field + " must be an ISO-8601 instant: " + value.asText());
        }
    }

    public List<ChangeSetJournal.ChangeSetSummary> list(String projectId) {
        projects.get(projectId);
        return journal.list(projectId);
    }

    public void applyOperationToModels(Model ontology, Model shapes, JsonNode operation, String defaultLanguage) {
        ChangeSetModelMutator.applyOperation(ontology, shapes, operation, defaultLanguage);
    }

    private static String sourceActor(ChangeSetRequest request) {
        if (request.source() == null || !request.source().hasNonNull("actorId")) {
            throw new ChangeSetRejectedException("Missing ChangeSet source field: actorId");
        }
        return request.source().get("actorId").asText();
    }
}
