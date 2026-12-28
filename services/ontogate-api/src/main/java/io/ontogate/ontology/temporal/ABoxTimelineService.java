// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.project.ProjectNotFoundException;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;

/**
 * Bi-temporal ABox fact timeline derived automatically from atomic ChangeSet commits and RDF imports.
 *
 * <p>Tracks both transaction time ({@code recorded_at} / {@code recorded_until}) and domain
 * validity time ({@code valid_from} / {@code valid_until}), supporting recurring occurrence identity
 * (the same triple holding over disjoint validity intervals), {@code superseded_by} lineage linking,
 * entity IRI rewrites preserving bounded validity windows, O(N) batched JDBC persistence, point-in-time
 * {@code state-at} reconstruction, W3C RDF 1.1 value-space temporal-overlap detection, and portable
 * W3C Turtle serialization ({@code timeline.ttl}).
 */
@Service
public class ABoxTimelineService {
    private static final Instant FAR_FUTURE = ABoxTimelineSupport.FAR_FUTURE;
    private static final int BATCH_SIZE = 500;
    private static final String COLUMNS = ABoxTimelineSupport.COLUMNS;
    private static final String CLOSE_BY_ID_SQL =
        "UPDATE abox_fact_timeline SET recorded_until = ?, superseded_by = COALESCE(?, superseded_by)"
            + " WHERE id = ? AND recorded_until IS NULL";
    private static final String INSERT_SQL =
        "INSERT INTO abox_fact_timeline (id, project_id, subject, predicate, object_kind, object_value, object_datatype, object_lang,"
            + " valid_from, valid_until, recorded_at, recorded_until, revision, source_changeset, superseded_by)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL)";

    private static final String SHACL_NS = "http://www.w3.org/ns/shacl#";
    private static final Set<String> METACLASS_TYPES = Set.of(
        OWL2.Class.getURI(), RDFS.Class.getURI(), OWL2.Restriction.getURI(), OWL2.Ontology.getURI(),
        OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(), OWL2.AnnotationProperty.getURI(),
        OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
        OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(), OWL2.AsymmetricProperty.getURI(),
        OWL2.ReflexiveProperty.getURI(), OWL2.IrreflexiveProperty.getURI(), OWL2.AllDisjointClasses.getURI(),
        OWL2.AllDifferent.getURI(), RDF.Property.getURI(), RDFS.Datatype.getURI()
    );
    private static final Set<String> TBOX_AXIOM_PREDICATES = Set.of(
        RDFS.subClassOf.getURI(), RDFS.subPropertyOf.getURI(), RDFS.domain.getURI(), RDFS.range.getURI(),
        OWL2.equivalentClass.getURI(), OWL2.disjointWith.getURI(), OWL2.disjointUnionOf.getURI(),
        OWL2.equivalentProperty.getURI(), OWL2.inverseOf.getURI(), OWL2.hasKey.getURI(),
        OWL2.intersectionOf.getURI(), OWL2.unionOf.getURI(), OWL2.oneOf.getURI(), OWL2.propertyChainAxiom.getURI()
    );

    /** Annotations on individuals are metadata rather than domain assertions. */
    private static final Set<String> ANNOTATION_PREDICATES = Set.of(
        RDFS.label.getURI(),
        RDFS.comment.getURI(),
        OWL2.deprecated.getURI(),
        DCTerms.isReplacedBy.getURI(),
        DCTerms.title.getURI(),
        DCTerms.description.getURI(),
        "http://www.w3.org/2004/02/skos/core#definition",
        "http://www.w3.org/2004/02/skos/core#prefLabel",
        ABoxTimelineSupport.PROV_NS + "wasGeneratedBy",
        ABoxTimelineSupport.PROV_NS + "wasDerivedFrom"
    );

    public record EntityRewrite(String oldIri, String newIri) {}

    public record RetractedFact(
        String subject, String predicate, Node node, Instant validFrom, Instant validUntil, boolean windowScoped
    ) {
        public RetractedFact(String subject, String predicate, Node node) {
            this(subject, predicate, node, null, null, false);
        }

        public boolean matchesWindow(Instant rowValidFrom, Instant rowValidUntil) {
            if (!windowScoped) return true;
            if (validFrom != null && !Objects.equals(normalizeMicros(validFrom), normalizeMicros(rowValidFrom))) return false;
            return Objects.equals(normalizeMicros(validUntil), normalizeMicros(rowValidUntil));
        }
    }

    private final JdbcTemplate jdbc;
    private final ProjectAccessService access;

    public ABoxTimelineService(JdbcTemplate jdbc, ProjectAccessService access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    public void record(String projectId, String changesetId, String revision, Model before, Model after,
                       List<FactValidityWindow> windows, Instant at) {
        record(projectId, changesetId, revision, before, after, windows, List.of(), Set.of(), List.of(), List.of(), at);
    }

    public void record(String projectId, String changesetId, String revision, Model before, Model after,
                       List<FactValidityWindow> windows, List<FactValidityWindow> retractedWindows,
                       Set<FactKey> preserveInTimeline, Instant at) {
        record(projectId, changesetId, revision, before, after, windows, retractedWindows, preserveInTimeline, List.of(), List.of(), at);
    }

    public void record(String projectId, String changesetId, String revision, Model before, Model after,
                       List<FactValidityWindow> windows, List<FactValidityWindow> retractedWindows,
                       Set<FactKey> preserveInTimeline, List<EntityRewrite> entityRewrites, Instant at) {
        record(projectId, changesetId, revision, before, after, windows, retractedWindows, preserveInTimeline, entityRewrites, List.of(), at);
    }

    public void record(String projectId, String changesetId, String revision, Model before, Model after,
                       List<FactValidityWindow> windows, List<FactValidityWindow> retractedWindows,
                       Set<FactKey> preserveInTimeline, List<EntityRewrite> entityRewrites,
                       List<RetractedFact> retractedFacts, Instant rawAt) {
        Instant at = normalizeMicros(rawAt);
        Set<FactKey> preserved = preserveInTimeline == null ? Set.of() : preserveInTimeline;
        List<FactValidityWindow> scopedRetractions = retractedWindows == null ? List.of() : retractedWindows;
        List<EntityRewrite> rewrites = entityRewrites == null ? List.of() : entityRewrites;
        List<RetractedFact> explicitRetractions = retractedFacts == null ? List.of() : retractedFacts;
        Set<FactKey> scopedKeys = new HashSet<>();
        for (FactValidityWindow rw : scopedRetractions) scopedKeys.add(FactKey.of(rw));

        OffsetDateTime atUtc = atUtc(at);
        List<Object[]> closeByIdBatch = new ArrayList<>();
        Set<String> closingIds = new HashSet<>();
        List<Object[]> insertBatch = new ArrayList<>();
        Set<FactKey> rewrittenSourceKeys = new HashSet<>();
        Set<FactKey> rewrittenTargetKeys = new HashSet<>();
        Set<String> rewrittenSourceTripleKeys = new HashSet<>();
        Set<String> rewrittenTargetTripleKeys = new HashSet<>();
        Set<String> seenOpenEndedTargetKeys = new HashSet<>();
        Set<String> seenInserts = new HashSet<>();

        // Preserve bounded validity windows and superseded_by lineage across renameIri / mergeEntity rewrites
        Map<String, String> composedRewrites = composeEntityRewrites(rewrites);
        if (!composedRewrites.isEmpty()) {
            Set<String> oldIris = composedRewrites.keySet();
            record ActiveTimelineRow(
                String id, String subj, String pred, String kind, String val, String dt, String lang,
                Node origNode, OffsetDateTime vf, OffsetDateTime vu, Instant vfInst, Instant vuInst, boolean touched
            ) {}
            List<ActiveTimelineRow> activeRows = new ArrayList<>();
            jdbc.query(
                "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL",
                rs -> {
                    String oldSubj = rs.getString("subject");
                    String oldPred = rs.getString("predicate");
                    String kind = rs.getString("object_kind");
                    String oldVal = rs.getString("object_value");
                    String dt = rs.getString("object_datatype");
                    String lang = rs.getString("object_lang");
                    OffsetDateTime vf = rs.getObject("valid_from", OffsetDateTime.class);
                    OffsetDateTime vu = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                    Instant vfInst = normalizeMicros(vf.toInstant());
                    Instant vuInst = vu == null ? null : normalizeMicros(vu.toInstant());
                    Node origNode = RdfCanonicalizer.canonicalizeNode(toRdfNode(kind, oldVal, dt, lang));
                    boolean touched = oldIris.contains(oldSubj)
                        || oldIris.contains(oldPred)
                        || ("RESOURCE".equals(kind) && oldIris.contains(oldVal));
                    activeRows.add(new ActiveTimelineRow(
                        rs.getString("id"), oldSubj, oldPred, kind, oldVal, dt, lang,
                        origNode, vf, vu, vfInst, vuInst, touched
                    ));
                },
                projectId
            );

            Map<String, List<ActiveTimelineRow>> untouchedByTripleKey = new HashMap<>();
            for (ActiveTimelineRow row : activeRows) {
                if (row.touched()) continue;
                boolean retractedUntouched = explicitRetractions.stream().anyMatch(rf ->
                    rf.subject().equals(row.subj())
                        && rf.predicate().equals(row.pred())
                        && nodesValueEqual(rf.node(), row.origNode())
                        && rf.matchesWindow(row.vfInst(), row.vuInst()));
                if (retractedUntouched) continue;
                untouchedByTripleKey
                    .computeIfAbsent(tripleKey(row.subj(), row.pred(), row.origNode()), k -> new ArrayList<>())
                    .add(row);
            }

            for (ActiveTimelineRow row : activeRows) {
                if (!row.touched()) continue;
                String oldSubj = row.subj();
                String oldPred = row.pred();
                String kind = row.kind();
                String oldVal = row.val();

                String newSubj = applyIriRewrite(oldSubj, composedRewrites);
                String newPred = applyIriRewrite(oldPred, composedRewrites);
                String newVal = "RESOURCE".equals(kind) ? applyIriRewrite(oldVal, composedRewrites) : oldVal;
                if (newSubj.equals(oldSubj) && newPred.equals(oldPred) && newVal.equals(oldVal)) continue;

                String dt = row.dt();
                String lang = row.lang();
                OffsetDateTime vf = row.vf();
                OffsetDateTime vu = row.vu();
                FactKey oldKey = new FactKey(oldSubj, oldPred, kind, oldVal, dt, lang == null ? "" : lang);
                FactKey newKey = new FactKey(newSubj, newPred, kind, newVal, dt, lang == null ? "" : lang);
                rewrittenSourceKeys.add(oldKey);
                rewrittenSourceTripleKeys.add(tripleKey(oldSubj, oldPred, row.origNode()));

                Statement candidateTarget = toStatement(after, new FactValidityWindow(
                    newSubj, newPred, kind, newVal, dt, lang, null, null));
                String newId = null;
                final String targetSubjIri = newSubj;
                final String targetPredIri = newPred;
                Node origObjNode = row.origNode();
                Node targetObjNode = candidateTarget != null
                    ? RdfCanonicalizer.canonicalizeNode(candidateTarget.getObject().asNode())
                    : origObjNode;
                Instant rowVfInst = row.vfInst();
                Instant rowVuInst = row.vuInst();
                boolean retracted = explicitRetractions.stream().anyMatch(rf ->
                    (rf.subject().equals(oldSubj) || rf.subject().equals(targetSubjIri))
                        && (rf.predicate().equals(oldPred) || rf.predicate().equals(targetPredIri))
                        && (nodesValueEqual(rf.node(), targetObjNode) || nodesValueEqual(rf.node(), origObjNode))
                        && rf.matchesWindow(rowVfInst, rowVuInst));
                boolean carryCurrentFact = !retracted
                    && candidateTarget != null
                    && after.contains(candidateTarget)
                    && isFact(after, candidateTarget);
                // Bounded historical windows (e.g. superseded FunctionalProperty / InverseFunctionalProperty
                // intervals) are intentionally absent from flat `after`, yet remain active in transaction time
                // and must migrate to the renamed/merged entity unless explicitly retracted.
                boolean carryBoundedHistoricalFact = false;
                if (!retracted && !carryCurrentFact && vu != null && candidateTarget != null) {
                    Resource targetSubjRes = after.createResource(newSubj);
                    Property targetPredRes = after.createProperty(newPred);
                    boolean targetEntityActive = isIndividualSubject(after, targetSubjRes);
                    boolean validFactPred = !isAnnotationOrTBoxPredicate(after, targetPredRes)
                        && (!RDF.type.equals(targetPredRes)
                            || (!OWL2.NamedIndividual.getURI().equals(newVal) && !OWL2.Thing.getURI().equals(newVal)));
                    carryBoundedHistoricalFact = targetEntityActive && validFactPred;
                }
                if (carryCurrentFact || carryBoundedHistoricalFact) {
                    String targetTripleKey = tripleKey(newSubj, newPred, targetObjNode);
                    rewrittenTargetKeys.add(newKey);
                    rewrittenTargetTripleKeys.add(targetTripleKey);
                    ActiveTimelineRow existingTarget = null;
                    for (ActiveTimelineRow candidateExisting : untouchedByTripleKey.getOrDefault(targetTripleKey, List.of())) {
                        boolean bothOpenEnded = rowVuInst == null && candidateExisting.vuInst() == null;
                        boolean identicalWindow = Objects.equals(rowVfInst, candidateExisting.vfInst())
                            && Objects.equals(rowVuInst, candidateExisting.vuInst());
                        if (bothOpenEnded || identicalWindow) {
                            existingTarget = candidateExisting;
                            break;
                        }
                    }
                    if (existingTarget != null) {
                        newId = existingTarget.id();
                    } else if (rowVuInst == null && !seenOpenEndedTargetKeys.add(targetTripleKey)) {
                        // Another merged source already migrated an open-ended row for this target triple
                    } else {
                        String dedupKey = targetTripleKey + "|" + rowVfInst + "|" + rowVuInst;
                        if (seenInserts.add(dedupKey)) {
                            newId = "urn:timeline:fact:" + UUID.randomUUID();
                            insertBatch.add(new Object[]{
                                newId, projectId, newSubj, newPred, kind, newVal, dt, lang == null ? "" : lang,
                                vf, vu, atUtc, revision, changesetId
                            });
                        }
                    }
                }
                if (closingIds.add(row.id())) {
                    closeByIdBatch.add(new Object[]{atUtc, newId, row.id()});
                }
            }
        }

        // Close stale-revision materialized timeline rows whenever a non-materialization mutation advances revision (R1 -> R2)
        if (revision != null && !revision.isBlank()
            && changesetId != null && !changesetId.startsWith("urn:materialization-")) {
            jdbc.query(
                "SELECT id, subject, predicate, object_kind, object_value, object_datatype, object_lang"
                    + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL"
                    + " AND source_changeset LIKE 'urn:materialization-run:%' AND revision <> ?",
                rs -> {
                    String rowId = rs.getString("id");
                    if (closingIds.contains(rowId)) return;
                    String subj = rs.getString("subject");
                    String pred = rs.getString("predicate");
                    String kind = rs.getString("object_kind");
                    String val = rs.getString("object_value");
                    String dt = rs.getString("object_datatype");
                    String lang = rs.getString("object_lang");
                    Statement st = toStatement(after, new FactValidityWindow(subj, pred, kind, val, dt, lang, null, null));
                    boolean presentInAfter = false;
                    if (st != null && isFact(after, st) && modelContainsRdfTerm(after, st)) {
                        presentInAfter = true;
                    }
                    if (!presentInAfter && closingIds.add(rowId)) {
                        closeByIdBatch.add(new Object[]{atUtc, null, rowId});
                    }
                },
                projectId, revision
            );
        }

        List<Statement> added = new ArrayList<>();
        List<Statement> removed = new ArrayList<>();
        StmtIterator additions = after.listStatements();
        while (additions.hasNext()) {
            Statement statement = additions.next();
            if (!isFact(after, statement)) continue;
            String stmtTripleKey = tripleKey(
                statement.getSubject().getURI(),
                statement.getPredicate().getURI(),
                RdfCanonicalizer.canonicalizeNode(statement.getObject().asNode())
            );
            boolean newlyAsserted = !modelContainsRdfTerm(before, statement)
                || !isFact(before, statement)
                || rewrittenSourceTripleKeys.contains(stmtTripleKey);
            if (newlyAsserted) {
                if (!rewrittenTargetKeys.contains(FactKey.of(statement))
                    && !rewrittenTargetTripleKeys.contains(stmtTripleKey)) {
                    added.add(statement);
                }
            }
        }
        StmtIterator removals = before.listStatements();
        while (removals.hasNext()) {
            Statement statement = removals.next();
            if (isFact(before, statement) && (!modelContainsRdfTerm(after, statement) || !isFact(after, statement))) {
                String stmtTripleKey = tripleKey(
                    statement.getSubject().getURI(),
                    statement.getPredicate().getURI(),
                    RdfCanonicalizer.canonicalizeNode(statement.getObject().asNode())
                );
                if (!rewrittenSourceKeys.contains(FactKey.of(statement))
                    && !rewrittenSourceTripleKeys.contains(stmtTripleKey)) {
                    removed.add(statement);
                }
            }
        }

        Map<FactKey, Deque<FactValidityWindow>> pendingByKey = new HashMap<>();
        if (windows != null) {
            for (FactValidityWindow window : windows) {
                pendingByKey.computeIfAbsent(FactKey.of(window), ignored -> new ArrayDeque<>()).addLast(window);
            }
        }

        List<String> addedIds = new ArrayList<>(added.size());
        Map<String, List<String>> addedIdsBySp = new HashMap<>();
        for (Statement statement : added) {
            String id = "urn:timeline:fact:" + UUID.randomUUID();
            addedIds.add(id);
            String spKey = statement.getSubject().getURI() + "|" + statement.getPredicate().getURI();
            addedIdsBySp.computeIfAbsent(spKey, ignored -> new ArrayList<>()).add(id);
        }

        // Close explicitly retracted unscoped facts (e.g. open-to-bounded transition [removeAxiom(V1), addAxiom(V1, [Jan..Jun)), addAxiom(V2, [Jun..inf))])
        // via value-space literal equality even when V1 is also in preserved.
        for (RetractedFact rf : explicitRetractions) {
            if (rf.windowScoped()) continue;
            String spKey = rf.subject() + "|" + rf.predicate();
            List<String> replacements = addedIdsBySp.get(spKey);
            String supersededBy = replacements != null && replacements.size() == 1 ? replacements.get(0) : null;
            boolean functional = isFunctionalPredicate(before, rf.predicate()) || isFunctionalPredicate(after, rf.predicate());
            enqueueValueSpaceCloses(
                projectId, rf.subject(), rf.predicate(), rf.node(), null, null, false,
                functional, atUtc, supersededBy, closingIds, closeByIdBatch
            );
        }

        for (FactValidityWindow rw : scopedRetractions) {
            String spKey = rw.subject() + "|" + rw.predicate();
            List<String> replacements = addedIdsBySp.get(spKey);
            String supersededBy = replacements != null && replacements.size() == 1 ? replacements.get(0) : null;
            Node targetNode = toRdfNode(rw.objectKind(), rw.objectValue(), rw.objectDatatype(), rw.objectLang());
            boolean functional = isFunctionalPredicate(before, rw.predicate()) || isFunctionalPredicate(after, rw.predicate());
            enqueueValueSpaceCloses(
                projectId, rw.subject(), rw.predicate(), targetNode,
                normalizeMicros(rw.validFrom()), normalizeMicros(rw.validUntil()), true,
                functional, atUtc, supersededBy, closingIds, closeByIdBatch
            );
        }

        for (Statement statement : removed) {
            FactKey key = FactKey.of(statement);
            if (preserved.contains(key) || scopedKeys.contains(key)) continue;
            String spKey = statement.getSubject().getURI() + "|" + statement.getPredicate().getURI();
            List<String> replacements = addedIdsBySp.get(spKey);
            String supersededBy = replacements != null && replacements.size() == 1 ? replacements.get(0) : null;
            String predUri = statement.getPredicate().getURI();
            boolean functional = isFunctionalPredicate(before, predUri) || isFunctionalPredicate(after, predUri);
            enqueueValueSpaceCloses(
                projectId, statement.getSubject().getURI(), predUri,
                statement.getObject().asNode(), null, null, false,
                functional, atUtc, supersededBy, closingIds, closeByIdBatch
            );
        }

        for (int i = 0; i < added.size(); i++) {
            Statement statement = added.get(i);
            String id = addedIds.get(i);
            FactKey key = FactKey.of(statement);
            Deque<FactValidityWindow> queue = pendingByKey.get(key);
            FactValidityWindow window = queue != null && !queue.isEmpty() ? queue.removeFirst() : null;
            Instant validFrom = window != null && window.validFrom() != null ? window.validFrom() : at;
            OffsetDateTime validFromUtc = atUtc(validFrom);
            OffsetDateTime validUntilUtc = window != null && window.validUntil() != null ? atUtc(window.validUntil()) : null;
            if (window != null || !scopedKeys.contains(key)) {
                String predUri = statement.getPredicate().getURI();
                boolean functional = isFunctionalPredicate(before, predUri) || isFunctionalPredicate(after, predUri);
                enqueueValueSpaceOverlappingCloses(
                    projectId, statement.getSubject().getURI(), predUri,
                    statement.getObject().asNode(),
                    window != null, validFrom, window != null ? window.validUntil() : null,
                    functional, atUtc, id, closingIds, closeByIdBatch
                );
            }
            String dedupKey = key + "|" + validFromUtc + "|" + validUntilUtc;
            if (seenInserts.add(dedupKey)) {
                insertBatch.add(insertParams(projectId, changesetId, revision, statement, validFromUtc, validUntilUtc, atUtc, id));
            }
        }

        // Record explicit recurring or historical-backfilled occurrences (including functional backfills preserved in timeline)
        for (Deque<FactValidityWindow> remaining : pendingByKey.values()) {
            while (!remaining.isEmpty()) {
                FactValidityWindow window = remaining.removeFirst();
                Statement matching = toStatement(after, window);
                if (matching == null) continue;
                boolean inGraph = modelContainsRdfTerm(after, matching) && isFact(after, matching);
                boolean backfilledFunctional = preserved.contains(FactKey.of(window));
                if (!inGraph && !backfilledFunctional) continue;
                Instant validFrom = window.validFrom() != null ? window.validFrom() : at;
                OffsetDateTime validFromUtc = atUtc(validFrom);
                OffsetDateTime validUntilUtc = window.validUntil() != null ? atUtc(window.validUntil()) : null;
                String dedupKey = FactKey.of(window) + "|" + validFromUtc + "|" + validUntilUtc;
                if (!seenInserts.add(dedupKey)) continue;
                if (exactActiveOccurrenceExists(projectId, window, validFromUtc, validUntilUtc, closingIds)) continue;
                String id = "urn:timeline:fact:" + UUID.randomUUID();
                boolean functional = isFunctionalPredicate(before, window.predicate()) || isFunctionalPredicate(after, window.predicate());
                enqueueValueSpaceOverlappingCloses(
                    projectId, window.subject(), window.predicate(),
                    matching.getObject().asNode(),
                    true, validFrom, window.validUntil(),
                    functional, atUtc, id, closingIds, closeByIdBatch
                );
                insertBatch.add(insertParams(projectId, changesetId, revision, matching, validFromUtc, validUntilUtc, atUtc, id));
            }
        }

        executeBatched(CLOSE_BY_ID_SQL, closeByIdBatch);
        executeBatched(INSERT_SQL, insertBatch);
    }

    private void enqueueValueSpaceOverlappingCloses(
        String projectId, String subject, String predicate, Node targetNode,
        boolean overlapOnly, Instant incomingValidFrom, Instant incomingValidUntil,
        boolean crossDatatypeValueSpace, OffsetDateTime atUtc, String supersededBy,
        Set<String> closingIds, List<Object[]> closeByIdBatch
    ) {
        jdbc.query(
            "SELECT id, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                String rowId = rs.getString("id");
                if (closingIds.contains(rowId)) return;
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                boolean matched = crossDatatypeValueSpace
                    ? nodesValueEqual(existingNode, targetNode)
                    : sameRdfTermOrCanonicalValue(existingNode, targetNode);
                if (!matched) return;
                if (overlapOnly) {
                    Instant rowFrom = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                    OffsetDateTime rawUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                    Instant rowUntil = rawUntil == null ? null : normalizeMicros(rawUntil.toInstant());
                    if (!validityIntervalsOverlap(rowFrom, rowUntil, incomingValidFrom, incomingValidUntil)) return;
                }
                if (closingIds.add(rowId)) {
                    closeByIdBatch.add(new Object[]{atUtc, supersededBy, rowId});
                }
            },
            projectId, subject, predicate
        );
    }

    private void enqueueValueSpaceCloses(
        String projectId, String subject, String predicate, Node targetNode,
        Instant scopedValidFrom, Instant scopedValidUntil, boolean windowScoped,
        boolean crossDatatypeValueSpace, OffsetDateTime atUtc, String supersededBy,
        Set<String> closingIds, List<Object[]> closeByIdBatch
    ) {
        jdbc.query(
            "SELECT id, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                String rowId = rs.getString("id");
                if (closingIds.contains(rowId)) return;
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                boolean matched = crossDatatypeValueSpace
                    ? nodesValueEqual(existingNode, targetNode)
                    : sameRdfTermOrCanonicalValue(existingNode, targetNode);
                if (!matched) return;
                if (windowScoped) {
                    Instant rowFrom = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                    OffsetDateTime rawUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                    Instant rowUntil = rawUntil == null ? null : normalizeMicros(rawUntil.toInstant());
                    if (scopedValidFrom != null && !Objects.equals(scopedValidFrom, rowFrom)) return;
                    if (!Objects.equals(scopedValidUntil, rowUntil)) return;
                }
                if (closingIds.add(rowId)) {
                    closeByIdBatch.add(new Object[]{atUtc, supersededBy, rowId});
                }
            },
            projectId, subject, predicate
        );
    }

    /**
     * Restores active bi-temporal ABox occurrences to the exact point-in-time snapshot of {@code targetRevision},
     * preserving original bounded {@code [valid_from, valid_until)} windows and historical functional backfills
     * while maintaining append-only transaction time ({@code recorded_at} / {@code recorded_until}).
     */
    public void restoreToRevision(
        String projectId, String changesetId, String targetRevision, Model targetOntology, Instant rawRestoreAt
    ) {
        Instant restoreAt = normalizeMicros(rawRestoreAt);
        OffsetDateTime restoreAtUtc = atUtc(restoreAt);
        Instant snapshotCutoff = latestRecordedAtForRevision(projectId, targetRevision);

        record HistoricalOccurrence(
            String id, String subject, String predicate, String kind, String value,
            String datatype, String lang, Node node, Instant validFrom, Instant validUntil,
            String sourceChangeset
        ) {}

        List<HistoricalOccurrence> targetSnapshot = new ArrayList<>();
        if (snapshotCutoff != null) {
            OffsetDateTime cutoffUtc = atUtc(snapshotCutoff);
            jdbc.query(
                "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ?"
                    + " AND recorded_at <= ? AND (recorded_until IS NULL OR recorded_until > ?)"
                    + " ORDER BY recorded_at, id",
                rs -> {
                    String kind = rs.getString("object_kind");
                    String val = rs.getString("object_value");
                    String dt = rs.getString("object_datatype");
                    String lang = rs.getString("object_lang") == null ? "" : rs.getString("object_lang");
                    Node n = RdfCanonicalizer.canonicalizeNode(toRdfNode(kind, val, dt, lang));
                    String canonVal = n.isLiteral() ? n.getLiteralLexicalForm() : val;
                    Instant vf = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                    OffsetDateTime rawVu = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                    Instant vu = rawVu == null ? null : normalizeMicros(rawVu.toInstant());
                    targetSnapshot.add(new HistoricalOccurrence(
                        rs.getString("id"), rs.getString("subject"), rs.getString("predicate"),
                        kind, canonVal, dt, lang, n, vf, vu, rs.getString("source_changeset")
                    ));
                },
                projectId, cutoffUtc, cutoffUtc
            );
        }

        List<HistoricalOccurrence> currentActive = new ArrayList<>();
        jdbc.query(
            "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL",
            rs -> {
                String kind = rs.getString("object_kind");
                String val = rs.getString("object_value");
                String dt = rs.getString("object_datatype");
                String lang = rs.getString("object_lang") == null ? "" : rs.getString("object_lang");
                Node n = RdfCanonicalizer.canonicalizeNode(toRdfNode(kind, val, dt, lang));
                String canonVal = n.isLiteral() ? n.getLiteralLexicalForm() : val;
                Instant vf = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawVu = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant vu = rawVu == null ? null : normalizeMicros(rawVu.toInstant());
                currentActive.add(new HistoricalOccurrence(
                    rs.getString("id"), rs.getString("subject"), rs.getString("predicate"),
                    kind, canonVal, dt, lang, n, vf, vu, rs.getString("source_changeset")
                ));
            },
            projectId
        );

        List<Object[]> closeById = new ArrayList<>();
        Set<Integer> matchedTargetIndices = new HashSet<>();
        for (HistoricalOccurrence cur : currentActive) {
            int matchedIdx = -1;
            for (int i = 0; i < targetSnapshot.size(); i++) {
                if (matchedTargetIndices.contains(i)) continue;
                HistoricalOccurrence tgt = targetSnapshot.get(i);
                if (cur.subject().equals(tgt.subject())
                    && cur.predicate().equals(tgt.predicate())
                    && nodesValueEqual(cur.node(), tgt.node())
                    && Objects.equals(cur.validFrom(), tgt.validFrom())
                    && Objects.equals(cur.validUntil(), tgt.validUntil())) {
                    matchedIdx = i;
                    break;
                }
            }
            if (matchedIdx >= 0) {
                matchedTargetIndices.add(matchedIdx);
            } else {
                closeById.add(new Object[]{restoreAtUtc, null, cur.id()});
            }
        }

        List<Object[]> inserts = new ArrayList<>();
        for (int i = 0; i < targetSnapshot.size(); i++) {
            if (matchedTargetIndices.contains(i)) continue;
            HistoricalOccurrence tgt = targetSnapshot.get(i);
            String newId = "urn:timeline:fact:" + UUID.randomUUID();
            String restoredSource = tgt.sourceChangeset() != null && tgt.sourceChangeset().startsWith("urn:materialization-run:")
                ? tgt.sourceChangeset()
                : changesetId;
            inserts.add(new Object[]{
                newId, projectId, tgt.subject(), tgt.predicate(), tgt.kind(), tgt.value(), tgt.datatype(), tgt.lang(),
                atUtc(tgt.validFrom()), tgt.validUntil() == null ? null : atUtc(tgt.validUntil()),
                restoreAtUtc, targetRevision, restoredSource
            });
        }

        // Ensure every flat ABox fact in targetOntology is covered if no historical row existed (e.g. legacy revisions)
        StmtIterator targetStmts = targetOntology.listStatements();
        while (targetStmts.hasNext()) {
            Statement st = targetStmts.next();
            if (!isFact(targetOntology, st)) continue;
            Node stNode = RdfCanonicalizer.canonicalizeNode(st.getObject().asNode());
            boolean covered = targetSnapshot.stream().anyMatch(tgt ->
                tgt.subject().equals(st.getSubject().getURI())
                    && tgt.predicate().equals(st.getPredicate().getURI())
                    && nodesValueEqual(tgt.node(), stNode)
            );
            if (!covered) {
                String newId = "urn:timeline:fact:" + UUID.randomUUID();
                inserts.add(insertParams(projectId, changesetId, targetRevision, st, restoreAtUtc, null, restoreAtUtc, newId));
            }
        }

        executeBatched(CLOSE_BY_ID_SQL, closeById);
        executeBatched(INSERT_SQL, inserts);
    }

    public boolean hasExactActiveOccurrence(String projectId, FactValidityWindow scopedRetraction) {
        return hasExactActiveOccurrence(projectId, scopedRetraction, true);
    }

    public boolean hasExactActiveOccurrence(String projectId, FactValidityWindow scopedRetraction, boolean crossDatatypeValueSpace) {
        Node targetNode = toRdfNode(
            scopedRetraction.objectKind(), scopedRetraction.objectValue(),
            scopedRetraction.objectDatatype(), scopedRetraction.objectLang()
        );
        boolean[] matched = {false};
        jdbc.query(
            "SELECT object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                boolean eq = crossDatatypeValueSpace
                    ? nodesValueEqual(existingNode, targetNode)
                    : sameRdfTermOrCanonicalValue(existingNode, targetNode);
                if (!eq) return;
                Instant rowFrom = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant rowUntil = rawUntil == null ? null : normalizeMicros(rawUntil.toInstant());
                if (scopedRetraction.validFrom() != null && !Objects.equals(normalizeMicros(scopedRetraction.validFrom()), rowFrom)) return;
                if (!Objects.equals(normalizeMicros(scopedRetraction.validUntil()), rowUntil)) return;
                matched[0] = true;
            },
            projectId, scopedRetraction.subject(), scopedRetraction.predicate()
        );
        return matched[0];
    }

    public boolean hasOtherActiveOccurrence(String projectId, FactValidityWindow scopedRetraction) {
        return hasOtherActiveOccurrence(projectId, scopedRetraction, true);
    }

    public boolean hasOtherActiveOccurrence(String projectId, FactValidityWindow scopedRetraction, boolean crossDatatypeValueSpace) {
        Node targetNode = toRdfNode(
            scopedRetraction.objectKind(), scopedRetraction.objectValue(),
            scopedRetraction.objectDatatype(), scopedRetraction.objectLang()
        );
        boolean[] hasOther = {false};
        jdbc.query(
            "SELECT object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                boolean eq = crossDatatypeValueSpace
                    ? nodesValueEqual(existingNode, targetNode)
                    : sameRdfTermOrCanonicalValue(existingNode, targetNode);
                if (!eq) return;
                Instant rowFrom = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant rowUntil = rawUntil == null ? null : normalizeMicros(rawUntil.toInstant());
                boolean sameWindow = (scopedRetraction.validFrom() == null || Objects.equals(normalizeMicros(scopedRetraction.validFrom()), rowFrom))
                    && Objects.equals(normalizeMicros(scopedRetraction.validUntil()), rowUntil);
                if (!sameWindow) hasOther[0] = true;
            },
            projectId, scopedRetraction.subject(), scopedRetraction.predicate()
        );
        return hasOther[0];
    }

    /**
     * Returns {@code true} iff every active timeline occurrence of {@code (subject, predicate, priorNode)}
     * is retracted by {@code retractedFacts} (or an unscoped retraction covers the triple when no timeline rows exist).
     */
    public boolean isFullyRetracted(String projectId, String subject, String predicate, Node priorNode,
                                    List<RetractedFact> retractedFacts) {
        if (retractedFacts == null || retractedFacts.isEmpty()) return false;
        boolean hasUnscoped = retractedFacts.stream().anyMatch(r ->
            !r.windowScoped()
                && subject.equals(r.subject())
                && predicate.equals(r.predicate())
                && nodesValueEqual(r.node(), priorNode));
        if (hasUnscoped) return true;

        List<RetractedFact> matchingScoped = retractedFacts.stream()
            .filter(r -> r.windowScoped()
                && subject.equals(r.subject())
                && predicate.equals(r.predicate())
                && nodesValueEqual(r.node(), priorNode))
            .toList();
        if (matchingScoped.isEmpty()) return false;

        int[] totalActive = {0};
        int[] unretractedActive = {0};
        jdbc.query(
            "SELECT object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                if (!nodesValueEqual(existingNode, priorNode)) return;
                totalActive[0]++;
                Instant rowFrom = rs.getObject("valid_from", OffsetDateTime.class).toInstant();
                OffsetDateTime rawUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant rowUntil = rawUntil == null ? null : rawUntil.toInstant();
                boolean covered = matchingScoped.stream().anyMatch(r -> r.matchesWindow(rowFrom, rowUntil));
                if (!covered) unretractedActive[0]++;
            },
            projectId, subject, predicate
        );
        return totalActive[0] > 0 && unretractedActive[0] == 0;
    }

    public boolean hasExpiredDisjointPrior(String projectId, String subject, String predicate, Node priorNode,
                                           Instant incomingValidFrom) {
        if (incomingValidFrom == null) return false;
        boolean[] sawMatch = {false};
        boolean[] allExpiredBeforeIncoming = {true};
        jdbc.query(
            "SELECT object_kind, object_value, object_datatype, object_lang, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                if (!nodesValueEqual(existingNode, priorNode)) return;
                sawMatch[0] = true;
                OffsetDateTime rawEnd = rs.getObject("valid_until", OffsetDateTime.class);
                if (rawEnd == null || rawEnd.toInstant().isAfter(incomingValidFrom)) {
                    allExpiredBeforeIncoming[0] = false;
                }
            },
            projectId, subject, predicate
        );
        return sawMatch[0] && allExpiredBeforeIncoming[0];
    }

    /**
     * Returns {@code true} when an active different value on {@code (subject, predicate)} holds over a newer
     * validity interval starting at or after {@code incomingValidUntil}, allowing historical backfills on
     * {@code owl:FunctionalProperty} without polluting the flat current-snapshot graph.
     */
    public boolean hasNewerDisjointActiveFact(String projectId, String subject, String predicate, Node incomingNode,
                                              Instant incomingValidUntil) {
        return hasNewerDisjointActiveFact(projectId, subject, predicate, incomingNode, incomingValidUntil, List.of());
    }

    public boolean hasNewerDisjointActiveFact(String projectId, String subject, String predicate, Node incomingNode,
                                              Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        return hasNewerDisjointActiveFact(projectId, subject, predicate, Set.of(predicate), incomingNode, incomingValidUntil, retractedFacts);
    }

    public boolean hasNewerDisjointActiveFact(String projectId, String subject, String incomingPredicate, Set<String> predicateFamily,
                                              Node incomingNode, Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        if (incomingValidUntil == null || predicateFamily == null || predicateFamily.isEmpty()) return false;
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Instant normUntil = normalizeMicros(incomingValidUntil);
        boolean[] hasNewer = {false};
        jdbc.query(
            "SELECT predicate, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND recorded_until IS NULL",
            rs -> {
                String rowPred = rs.getString("predicate");
                if (!predicateFamily.contains(rowPred)) return;
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                if ((incomingPredicate == null || rowPred.equals(incomingPredicate)) && nodesValueEqual(existingNode, incomingNode)) return;
                Instant existingStart = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawEnd = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant existingEnd = rawEnd == null ? null : normalizeMicros(rawEnd.toInstant());
                boolean rowRetracted = retracted.stream().anyMatch(rf ->
                    rf.subject().equals(subject)
                        && rf.predicate().equals(rowPred)
                        && nodesValueEqual(rf.node(), existingNode)
                        && rf.matchesWindow(existingStart, existingEnd)
                );
                if (rowRetracted) return;
                if (!existingStart.isBefore(normUntil)) {
                    hasNewer[0] = true;
                }
            },
            projectId, subject
        );
        return hasNewer[0];
    }

    public boolean hasNewerDisjointActiveInverseFact(String projectId, String subject, String predicate, String objectIri,
                                                     Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        return hasNewerDisjointActiveInverseFact(projectId, subject, Set.of(predicate), objectIri, incomingValidUntil, retractedFacts);
    }

    public boolean hasNewerDisjointActiveInverseFact(String projectId, String subject, Set<String> predicateFamily, String objectIri,
                                                     Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        if (incomingValidUntil == null || objectIri == null || predicateFamily == null || predicateFamily.isEmpty()) return false;
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Instant normUntil = normalizeMicros(incomingValidUntil);
        Node objNode = NodeFactory.createURI(objectIri);
        boolean[] hasNewer = {false};
        jdbc.query(
            "SELECT subject, predicate, valid_from, valid_until FROM abox_fact_timeline"
                + " WHERE project_id = ? AND object_kind = 'RESOURCE' AND object_value = ? AND recorded_until IS NULL",
            rs -> {
                String rowPred = rs.getString("predicate");
                if (!predicateFamily.contains(rowPred)) return;
                String existingSubj = rs.getString("subject");
                if (subject.equals(existingSubj)) return;
                Instant existingStart = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawEnd = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant existingEnd = rawEnd == null ? null : normalizeMicros(rawEnd.toInstant());
                boolean rowRetracted = retracted.stream().anyMatch(rf ->
                    rf.subject().equals(existingSubj)
                        && rf.predicate().equals(rowPred)
                        && nodesValueEqual(rf.node(), objNode)
                        && rf.matchesWindow(existingStart, existingEnd)
                );
                if (rowRetracted) return;
                if (!existingStart.isBefore(normUntil)) {
                    hasNewer[0] = true;
                }
            },
            projectId, objectIri
        );
        return hasNewer[0];
    }

    public boolean hasNewerDisjointActiveMatchingFact(String projectId, String subject, Set<String> predicateFamily,
                                                      Node targetNode, Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        if (incomingValidUntil == null || targetNode == null || predicateFamily == null || predicateFamily.isEmpty()) return false;
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Instant normUntil = normalizeMicros(incomingValidUntil);
        boolean[] hasNewer = {false};
        jdbc.query(
            "SELECT predicate, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND recorded_until IS NULL",
            rs -> {
                String rowPred = rs.getString("predicate");
                if (!predicateFamily.contains(rowPred)) return;
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                if (!nodesValueEqual(existingNode, targetNode)) return;
                Instant existingStart = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawEnd = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant existingEnd = rawEnd == null ? null : normalizeMicros(rawEnd.toInstant());
                boolean rowRetracted = retracted.stream().anyMatch(rf ->
                    rf.subject().equals(subject)
                        && rf.predicate().equals(rowPred)
                        && nodesValueEqual(rf.node(), existingNode)
                        && rf.matchesWindow(existingStart, existingEnd)
                );
                if (rowRetracted) return;
                if (!existingStart.isBefore(normUntil)) {
                    hasNewer[0] = true;
                }
            },
            projectId, subject
        );
        return hasNewer[0];
    }

    public List<FactValidityWindow> listActiveTimelineFacts(String projectId) {
        if (jdbc == null || projectId == null || projectId.isBlank()) return List.of();
        List<FactValidityWindow> rows = new ArrayList<>();
        jdbc.query(
            "SELECT subject, predicate, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL",
            rs -> {
                Instant vf = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawVu = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant vu = rawVu == null ? null : normalizeMicros(rawVu.toInstant());
                rows.add(new FactValidityWindow(
                    rs.getString("subject"),
                    rs.getString("predicate"),
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang"),
                    vf,
                    vu
                ));
            },
            projectId
        );
        return List.copyOf(rows);
    }

    public boolean hasNewerDisjointActiveReverseFact(String projectId, String subject, String predicate, String objectIri,
                                                     Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        return hasNewerDisjointActiveReverseFact(projectId, subject, Set.of(predicate), objectIri, incomingValidUntil, retractedFacts);
    }

    public boolean hasNewerDisjointActiveReverseFact(String projectId, String subject, Set<String> predicateFamily, String objectIri,
                                                     Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        if (incomingValidUntil == null || objectIri == null || subject.equals(objectIri)
            || predicateFamily == null || predicateFamily.isEmpty()) return false;
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Instant normUntil = normalizeMicros(incomingValidUntil);
        Node subjNode = NodeFactory.createURI(subject);
        boolean[] hasNewer = {false};
        jdbc.query(
            "SELECT predicate, valid_from, valid_until FROM abox_fact_timeline"
                + " WHERE project_id = ? AND subject = ? AND object_kind = 'RESOURCE' AND object_value = ? AND recorded_until IS NULL",
            rs -> {
                String rowPred = rs.getString("predicate");
                if (!predicateFamily.contains(rowPred)) return;
                Instant existingStart = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawEnd = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant existingEnd = rawEnd == null ? null : normalizeMicros(rawEnd.toInstant());
                boolean rowRetracted = retracted.stream().anyMatch(rf ->
                    rf.subject().equals(objectIri)
                        && rf.predicate().equals(rowPred)
                        && nodesValueEqual(rf.node(), subjNode)
                        && rf.matchesWindow(existingStart, existingEnd)
                );
                if (rowRetracted) return;
                if (!existingStart.isBefore(normUntil)) {
                    hasNewer[0] = true;
                }
            },
            projectId, objectIri, subject
        );
        return hasNewer[0];
    }

    private void executeBatched(String sql, List<Object[]> params) {
        if (params.isEmpty()) return;
        for (int start = 0; start < params.size(); start += BATCH_SIZE) {
            int end = Math.min(params.size(), start + BATCH_SIZE);
            jdbc.batchUpdate(sql, params.subList(start, end));
        }
    }

    private boolean exactActiveOccurrenceExists(String projectId, FactValidityWindow window,
                                                OffsetDateTime validFromUtc, OffsetDateTime validUntilUtc,
                                                Set<String> closingIds) {
        Node targetNode = toRdfNode(window.objectKind(), window.objectValue(), window.objectDatatype(), window.objectLang());
        Instant targetFrom = validFromUtc.toInstant();
        Instant targetUntil = validUntilUtc == null ? null : validUntilUtc.toInstant();
        boolean[] exists = {false};
        jdbc.query(
            "SELECT id, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                String id = rs.getString("id");
                if (closingIds != null && closingIds.contains(id)) return;
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                if (!sameRdfTermOrCanonicalValue(existingNode, targetNode)) return;
                Instant rowFrom = normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                OffsetDateTime rawUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                Instant rowUntil = rawUntil == null ? null : normalizeMicros(rawUntil.toInstant());
                if (Objects.equals(targetFrom, rowFrom) && Objects.equals(targetUntil, rowUntil)) {
                    exists[0] = true;
                }
            },
            projectId, window.subject(), window.predicate()
        );
        return exists[0];
    }

    private static Statement toStatement(Model model, FactValidityWindow window) {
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

    public boolean hasDisjointActiveWindows(String projectId, String subject, String predicate, Literal prior,
                                            Instant incomingValidFrom, Instant incomingValidUntil) {
        return hasDisjointActiveWindows(projectId, subject, predicate, prior.asNode(), incomingValidFrom, incomingValidUntil, List.of());
    }

    public boolean hasDisjointActiveWindows(String projectId, String subject, String predicate, Literal prior,
                                            Instant incomingValidFrom, Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        return hasDisjointActiveWindows(projectId, subject, predicate, prior.asNode(), incomingValidFrom, incomingValidUntil, retractedFacts);
    }

    public boolean hasDisjointActiveWindows(String projectId, String subject, String predicate, Node priorNode,
                                            Instant incomingValidFrom, Instant incomingValidUntil) {
        return hasDisjointActiveWindows(projectId, subject, predicate, priorNode, incomingValidFrom, incomingValidUntil, List.of());
    }

    public Optional<Instant> latestMutationAt(String projectId) {
        OffsetDateTime latest = jdbc.queryForObject(
            "SELECT MAX(CASE WHEN recorded_until IS NOT NULL AND recorded_until > recorded_at THEN recorded_until ELSE recorded_at END)"
                + " FROM abox_fact_timeline WHERE project_id = ?",
            OffsetDateTime.class,
            projectId
        );
        return latest == null ? Optional.empty() : Optional.of(normalizeMicros(latest.toInstant()));
    }

    public boolean hasDisjointActiveWindows(String projectId, String subject, String predicate, Node priorNode,
                                            Instant incomingValidFrom, Instant incomingValidUntil, List<RetractedFact> retractedFacts) {
        if (incomingValidFrom == null && incomingValidUntil == null) return false;
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Instant inStart = incomingValidFrom != null
            ? incomingValidFrom
            : (incomingValidUntil != null ? normalizeMicros(Instant.now()) : Instant.EPOCH);
        Instant inEnd = incomingValidUntil != null ? incomingValidUntil : FAR_FUTURE;
        boolean[] sawMatch = {false};
        boolean[] hasOverlap = {false};
        jdbc.query(
            "SELECT object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                + " FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            rs -> {
                Node existingNode = toRdfNode(
                    rs.getString("object_kind"),
                    rs.getString("object_value"),
                    rs.getString("object_datatype"),
                    rs.getString("object_lang")
                );
                if (!nodesValueEqual(existingNode, priorNode)) return;
                Instant existingStart = rs.getObject("valid_from", OffsetDateTime.class).toInstant();
                OffsetDateTime rawEnd = rs.getObject("valid_until", OffsetDateTime.class);
                Instant rowUntil = rawEnd == null ? null : rawEnd.toInstant();
                boolean rowRetracted = retracted.stream().anyMatch(rf ->
                    rf.subject().equals(subject)
                        && rf.predicate().equals(predicate)
                        && nodesValueEqual(rf.node(), existingNode)
                        && rf.matchesWindow(existingStart, rowUntil)
                );
                if (rowRetracted) return;
                sawMatch[0] = true;
                Instant existingEnd = rowUntil == null ? FAR_FUTURE : rowUntil;
                if (existingStart.isBefore(inEnd) && existingEnd.isAfter(inStart)) {
                    hasOverlap[0] = true;
                }
            },
            projectId, subject, predicate
        );
        return sawMatch[0] && !hasOverlap[0];
    }

    public List<TemporalOverlap> temporalOverlaps(String projectId, List<FactValidityWindow> windows) {
        return temporalOverlaps(projectId, windows, List.of());
    }

    public List<TemporalOverlap> temporalOverlaps(String projectId, List<FactValidityWindow> windows,
                                                  List<RetractedFact> retractedFacts) {
        return temporalOverlaps(projectId, windows, retractedFacts, Map.of());
    }

    public List<TemporalOverlap> temporalOverlaps(String projectId, List<FactValidityWindow> windows,
                                                  List<RetractedFact> retractedFacts,
                                                  Map<String, String> iriRewrites) {
        return temporalOverlaps(projectId, windows, retractedFacts, iriRewrites, Map.of());
    }

    public List<TemporalOverlap> temporalOverlaps(String projectId, List<FactValidityWindow> windows,
                                                  List<RetractedFact> retractedFacts,
                                                  Map<String, String> iriRewrites,
                                                  Map<String, String> sameAsRepresentatives) {
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Map<String, String> rewrites = iriRewrites == null ? Map.of() : iriRewrites;
        Map<String, String> sameAsRep = sameAsRepresentatives == null ? Map.of() : sameAsRepresentatives;
        OffsetDateTime farFuture = atUtc(FAR_FUTURE);
        Instant preflightNow = normalizeMicros(Instant.now());
        List<TemporalOverlap> overlaps = new ArrayList<>();
        List<Node> incomingNodes = new ArrayList<>(windows.size());
        for (FactValidityWindow window : windows) {
            Instant startInstant = window.validFrom() != null
                ? window.validFrom()
                : (window.validUntil() != null ? preflightNow : Instant.EPOCH);
            OffsetDateTime start = atUtc(startInstant);
            OffsetDateTime end = window.validUntil() != null ? atUtc(window.validUntil()) : farFuture;
            Node incomingNode = toRdfNode(
                window.objectKind(), window.objectValue(), window.objectDatatype(), window.objectLang()
            );
            incomingNodes.add(incomingNode);
            boolean dbSubjectOrPredMoved = !applyIriRewrite(window.subject(), rewrites).equals(window.subject())
                || !applyIriRewrite(window.predicate(), rewrites).equals(window.predicate());
            if (!dbSubjectOrPredMoved) {
                jdbc.query(
                    "SELECT object_kind, object_value, object_datatype, object_lang, valid_from, valid_until FROM abox_fact_timeline"
                        + " WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL"
                        + " AND valid_from < ? AND (valid_until IS NULL OR valid_until > ?)",
                    result -> {
                        String existingKind = result.getString("object_kind");
                        String existingValue = result.getString("object_value");
                        if ("RESOURCE".equals(existingKind) && !applyIriRewrite(existingValue, rewrites).equals(existingValue)) {
                            return;
                        }
                        String existingDatatype = result.getString("object_datatype");
                        String existingLang = result.getString("object_lang");
                        Node existingNode = toRdfNode(
                            existingKind, existingValue, existingDatatype, existingLang
                        );
                        if (nodesValueOrSameAsEqual(existingNode, incomingNode, sameAsRep)) {
                            return;
                        }
                        Instant existingValidFrom = result.getObject("valid_from", OffsetDateTime.class).toInstant();
                        Instant existingValidUntil = result.getObject("valid_until") == null
                            ? null
                            : result.getObject("valid_until", OffsetDateTime.class).toInstant();
                        boolean explicitlyRetracted = retracted.stream().anyMatch(r ->
                            r.subject().equals(window.subject())
                                && r.predicate().equals(window.predicate())
                                && nodesValueEqual(existingNode, r.node())
                                && r.matchesWindow(existingValidFrom, existingValidUntil));
                        if (explicitlyRetracted) {
                            return;
                        }
                        overlaps.add(new TemporalOverlap(
                            window.subject(), window.predicate(),
                            existingValue, window.objectValue(),
                            existingValidFrom, existingValidUntil,
                            window.validFrom(), window.validUntil()
                        ));
                    },
                    projectId, window.subject(), window.predicate(), end, start
                );
            }
        }
        for (int i = 0; i < windows.size(); i++) {
            FactValidityWindow left = windows.get(i);
            Node leftNode = incomingNodes.get(i);
            Instant leftStart = left.validFrom() != null
                ? left.validFrom()
                : (left.validUntil() != null ? preflightNow : Instant.EPOCH);
            Instant leftEnd = left.validUntil() != null ? left.validUntil() : FAR_FUTURE;
            for (int j = i + 1; j < windows.size(); j++) {
                FactValidityWindow right = windows.get(j);
                if (!left.subject().equals(right.subject()) || !left.predicate().equals(right.predicate())) continue;
                Node rightNode = incomingNodes.get(j);
                if (nodesValueOrSameAsEqual(leftNode, rightNode, sameAsRep)) continue;
                Instant rightStart = right.validFrom() != null
                    ? right.validFrom()
                    : (right.validUntil() != null ? preflightNow : Instant.EPOCH);
                Instant rightEnd = right.validUntil() != null ? right.validUntil() : FAR_FUTURE;
                if (leftStart.isBefore(rightEnd) && leftEnd.isAfter(rightStart)) {
                    overlaps.add(new TemporalOverlap(
                        right.subject(), right.predicate(),
                        left.objectValue(), right.objectValue(),
                        left.validFrom(), left.validUntil(),
                        right.validFrom(), right.validUntil()
                    ));
                }
            }
        }
        return List.copyOf(overlaps);
    }

    public List<TemporalOverlap> temporalCharacteristicOverlaps(
        String projectId,
        List<FactValidityWindow> windows,
        Set<String> inverseFunctionalProps,
        Set<String> asymmetricProps,
        List<RetractedFact> retractedFacts
    ) {
        return temporalCharacteristicOverlaps(
            projectId, windows, inverseFunctionalProps, asymmetricProps, retractedFacts, Map.of(), Map.of()
        );
    }

    public List<TemporalOverlap> temporalCharacteristicOverlaps(
        String projectId,
        List<FactValidityWindow> windows,
        Set<String> inverseFunctionalProps,
        Set<String> asymmetricProps,
        List<RetractedFact> retractedFacts,
        Map<String, String> iriRewrites
    ) {
        return temporalCharacteristicOverlaps(
            projectId, windows, inverseFunctionalProps, asymmetricProps, retractedFacts, iriRewrites, Map.of()
        );
    }

    public List<TemporalOverlap> temporalCharacteristicOverlaps(
        String projectId,
        List<FactValidityWindow> windows,
        Set<String> inverseFunctionalProps,
        Set<String> asymmetricProps,
        List<RetractedFact> retractedFacts,
        Map<String, String> iriRewrites,
        Map<String, String> sameAsRepresentatives
    ) {
        if ((inverseFunctionalProps == null || inverseFunctionalProps.isEmpty())
            && (asymmetricProps == null || asymmetricProps.isEmpty())) {
            return List.of();
        }
        List<RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;
        Map<String, String> rewrites = iriRewrites == null ? Map.of() : iriRewrites;
        Map<String, String> sameAsRep = sameAsRepresentatives == null ? Map.of() : sameAsRepresentatives;
        OffsetDateTime farFuture = atUtc(FAR_FUTURE);
        Instant preflightNow = normalizeMicros(Instant.now());
        List<TemporalOverlap> overlaps = new ArrayList<>();
        for (FactValidityWindow window : windows) {
            if (!"RESOURCE".equals(window.objectKind())) continue;
            Instant startInstant = window.validFrom() != null
                ? window.validFrom()
                : (window.validUntil() != null ? preflightNow : Instant.EPOCH);
            OffsetDateTime start = atUtc(startInstant);
            OffsetDateTime end = window.validUntil() != null ? atUtc(window.validUntil()) : farFuture;
            boolean predMoved = !applyIriRewrite(window.predicate(), rewrites).equals(window.predicate());
            boolean objMoved = !applyIriRewrite(window.objectValue(), rewrites).equals(window.objectValue());
            boolean subjMoved = !applyIriRewrite(window.subject(), rewrites).equals(window.subject());
            if (!predMoved && !objMoved && inverseFunctionalProps != null && inverseFunctionalProps.contains(window.predicate())) {
                Node objNode = NodeFactory.createURI(window.objectValue());
                String winSubjRep = sameAsRep.getOrDefault(window.subject(), window.subject());
                jdbc.query(
                    "SELECT subject, valid_from, valid_until FROM abox_fact_timeline"
                        + " WHERE project_id = ? AND predicate = ? AND object_kind = 'RESOURCE' AND object_value = ?"
                        + " AND recorded_until IS NULL AND valid_from < ? AND (valid_until IS NULL OR valid_until > ?)",
                    rs -> {
                        String existingSubject = rs.getString("subject");
                        if (!applyIriRewrite(existingSubject, rewrites).equals(existingSubject)) return;
                        if (winSubjRep.equals(sameAsRep.getOrDefault(existingSubject, existingSubject))) return;
                        Instant existingVf = rs.getObject("valid_from", OffsetDateTime.class).toInstant();
                        Instant existingVu = rs.getObject("valid_until") == null
                            ? null : rs.getObject("valid_until", OffsetDateTime.class).toInstant();
                        boolean isRetracted = retracted.stream().anyMatch(r ->
                            r.subject().equals(existingSubject)
                                && r.predicate().equals(window.predicate())
                                && nodesValueEqual(r.node(), objNode)
                                && r.matchesWindow(existingVf, existingVu));
                        if (isRetracted) return;
                        overlaps.add(new TemporalOverlap(
                            window.subject(), window.predicate(),
                            existingSubject, window.subject(),
                            existingVf, existingVu,
                            window.validFrom(), window.validUntil()
                        ));
                    },
                    projectId, window.predicate(), window.objectValue(), end, start
                );
            }
            if (!predMoved && !objMoved && !subjMoved
                && asymmetricProps != null && asymmetricProps.contains(window.predicate())
                && !window.subject().equals(window.objectValue())) {
                Node subjNode = NodeFactory.createURI(window.subject());
                jdbc.query(
                    "SELECT valid_from, valid_until FROM abox_fact_timeline"
                        + " WHERE project_id = ? AND subject = ? AND predicate = ? AND object_kind = 'RESOURCE' AND object_value = ?"
                        + " AND recorded_until IS NULL AND valid_from < ? AND (valid_until IS NULL OR valid_until > ?)",
                    rs -> {
                        Instant existingVf = rs.getObject("valid_from", OffsetDateTime.class).toInstant();
                        Instant existingVu = rs.getObject("valid_until") == null
                            ? null : rs.getObject("valid_until", OffsetDateTime.class).toInstant();
                        boolean isRetracted = retracted.stream().anyMatch(r ->
                            r.subject().equals(window.objectValue())
                                && r.predicate().equals(window.predicate())
                                && nodesValueEqual(r.node(), subjNode)
                                && r.matchesWindow(existingVf, existingVu));
                        if (isRetracted) return;
                        overlaps.add(new TemporalOverlap(
                            window.subject(), window.predicate(),
                            window.objectValue() + " -> " + window.subject(),
                            window.subject() + " -> " + window.objectValue(),
                            existingVf, existingVu,
                            window.validFrom(), window.validUntil()
                        ));
                    },
                    projectId, window.objectValue(), window.predicate(), window.subject(), end, start
                );
            }
        }
        return List.copyOf(overlaps);
    }

    private static boolean nodesValueOrSameAsEqual(Node a, Node b, Map<String, String> sameAsRep) {
        if (nodesValueEqual(a, b)) return true;
        if (sameAsRep == null || sameAsRep.isEmpty()) return false;
        if (a != null && b != null && a.isURI() && b.isURI()) {
            return sameAsRep.getOrDefault(a.getURI(), a.getURI())
                .equals(sameAsRep.getOrDefault(b.getURI(), b.getURI()));
        }
        return false;
    }

    private static Node toRdfNode(String kind, String value, String datatype, String lang) {
        return ABoxTimelineSupport.toRdfNode(kind, value, datatype, lang);
    }

    public record CharacteristicOverlap(
        String kind,
        String subject,
        String predicate,
        String existingValue,
        String incomingValue,
        String message
    ) {}

    public List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        String projectId,
        Model candidateOntology,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions
    ) {
        return verifyModelCharacteristicOverlaps(
            this.jdbc, projectId, candidateOntology, iriRewrites, retractions, List.of()
        );
    }

    public List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        String projectId,
        Model candidateOntology,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions,
        List<FactValidityWindow> incomingWindows
    ) {
        return verifyModelCharacteristicOverlaps(
            this.jdbc, projectId, candidateOntology, iriRewrites, retractions, incomingWindows, List.of()
        );
    }

    public List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        String projectId,
        Model candidateOntology,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions,
        List<FactValidityWindow> incomingWindows,
        Collection<FactValidityWindow> explicitUnwindowedAssertions
    ) {
        return verifyModelCharacteristicOverlaps(
            this.jdbc, projectId, candidateOntology, iriRewrites, retractions, incomingWindows, explicitUnwindowedAssertions
        );
    }

    /**
     * Unified bi-temporal property characteristic overlap check over active + bounded historical
     * {@code abox_fact_timeline} rows combined with {@code incomingWindows} and unwindowed assertions
     * in {@code candidateOntology}, expanding every predicate across its {@code rdfs:subPropertyOf} /
     * {@code owl:equivalentProperty} super-property closure and {@code owl:SymmetricProperty} reciprocals,
     * and simulating {@code iriRewrites} ({@code mergeEntity} / {@code renameIri}) in memory.
     */
    public static List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        JdbcTemplate jdbc,
        String projectId,
        Model candidateOntology,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions,
        List<FactValidityWindow> incomingWindows
    ) {
        return verifyModelCharacteristicOverlaps(
            jdbc, projectId, candidateOntology, iriRewrites, retractions, incomingWindows, List.of()
        );
    }

    public static List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        JdbcTemplate jdbc,
        String projectId,
        Model candidateOntology,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions,
        List<FactValidityWindow> incomingWindows,
        Collection<FactValidityWindow> explicitUnwindowedAssertions
    ) {
        return verifyModelCharacteristicOverlaps(
            jdbc, projectId, candidateOntology, null, iriRewrites, retractions, incomingWindows, explicitUnwindowedAssertions
        );
    }

    public static List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        JdbcTemplate jdbc,
        String projectId,
        Model candidateOntology,
        Instant snapshotAsOf,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions,
        List<FactValidityWindow> incomingWindows,
        Collection<FactValidityWindow> explicitUnwindowedAssertions
    ) {
        return ABoxTimelineSupport.verifyModelCharacteristicOverlaps(
            jdbc, projectId, candidateOntology, snapshotAsOf, iriRewrites, retractions, incomingWindows, explicitUnwindowedAssertions
        );
    }

    public static boolean nodesValueEqual(Node a, Node b) {
        return ABoxTimelineSupport.nodesValueEqual(a, b);
    }

    public static String valueSpaceKey(Node raw) {
        return ABoxTimelineSupport.valueSpaceKey(raw);
    }

    public static boolean validityIntervalsOverlap(Instant s1, Instant e1, Instant s2, Instant e2) {
        return ABoxTimelineSupport.validityIntervalsOverlap(s1, e1, s2, e2);
    }

    /** Composes sequential entity rewrites into an exact single-hop pre-batch -> post-batch mapping (safe for 3-way swaps and chains). */
    public static Map<String, String> composeEntityRewrites(List<EntityRewrite> rewrites) {
        return ABoxTimelineSupport.composeEntityRewrites(rewrites);
    }

    private static String applyIriRewrite(String iri, Map<String, String> rewrites) {
        return ABoxTimelineSupport.applyIriRewrite(iri, rewrites);
    }

    private static String tripleKey(String subject, String predicate, Node canonicalObj) {
        return ABoxTimelineSupport.tripleKey(subject, predicate, canonicalObj);
    }

    public record TemporalOverlap(String subject, String predicate, String existingValue, String incomingValue,
                                  Instant existingValidFrom, Instant existingValidUntil,
                                  Instant incomingValidFrom, Instant incomingValidUntil) {}

    public TimelineView facts(String projectId, Actor actor) {
        return facts(projectId, false, actor);
    }

    public TimelineView facts(String projectId, boolean includeBounded, Actor actor) {
        requireProjectAndViewAccess(projectId, actor);
        String sql = includeBounded
            ? "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL "
                + "ORDER BY subject, predicate, valid_from, object_value"
            : "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL "
                + "AND valid_until IS NULL ORDER BY subject, predicate, object_value";
        List<FactView> facts = jdbc.query(sql, this::map, projectId);
        return new TimelineView(null, null, facts);
    }

    public TimelineView stateAt(String projectId, String asOfText, String validAtText, Actor actor) {
        requireProjectAndViewAccess(projectId, actor);
        Instant asOf = parseOrNull(asOfText, "asOf");
        Instant validAt = parseOrNull(validAtText, "validAt");
        Instant knowledgePoint = asOf != null ? asOf : Instant.now();
        Instant validityPoint = validAt != null ? validAt : knowledgePoint;
        List<FactView> rawFacts = jdbc.query(
            "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ?"
                + " AND recorded_at <= ? AND (recorded_until IS NULL OR recorded_until > ?)"
                + " AND valid_from <= ? AND (valid_until IS NULL OR valid_until > ?)"
                + " ORDER BY subject, predicate, object_value, object_datatype, object_lang, valid_from",
            this::map,
            projectId, atUtc(knowledgePoint), atUtc(knowledgePoint), atUtc(validityPoint), atUtc(validityPoint)
        );
        // Point-in-time RDF 1.1 ABox snapshot is a set of RDF terms (matching SPARQL 1.1 SELECT DISTINCT ?s ?p ?o):
        // collapse canonical lexical duplicates within the same datatype while preserving distinct cross-datatype terms.
        List<FactView> facts = new ArrayList<>(rawFacts.size());
        Set<String> seenSetFacts = new HashSet<>();
        for (FactView fv : rawFacts) {
            Node canonObj = RdfCanonicalizer.canonicalizeNode(
                toRdfNode(fv.objectKind(), fv.objectValue(), fv.objectDatatype(), fv.objectLang())
            );
            String setKey = rdfTermTripleKey(fv.subject(), fv.predicate(), canonObj);
            if (seenSetFacts.add(setKey)) {
                facts.add(fv);
            }
        }
        return new TimelineView(knowledgePoint, validityPoint, facts);
    }

    public static boolean isFunctionalPredicate(Model model, String predicateUri) {
        if (model == null || predicateUri == null || predicateUri.isBlank()) return false;
        Deque<Resource> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(model.createResource(predicateUri));
        visited.add(predicateUri);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            if (model.contains(cur, RDF.type, OWL2.FunctionalProperty)) {
                return true;
            }
            for (Property rel : List.of(RDFS.subPropertyOf, OWL2.equivalentProperty)) {
                StmtIterator sups = model.listStatements(cur, rel, (RDFNode) null);
                try {
                    while (sups.hasNext()) {
                        RDFNode obj = sups.next().getObject();
                        if (obj.isURIResource() && visited.add(obj.asResource().getURI())) {
                            queue.addLast(obj.asResource());
                        }
                    }
                } finally {
                    sups.close();
                }
            }
            StmtIterator eqRev = model.listStatements(null, OWL2.equivalentProperty, cur);
            try {
                while (eqRev.hasNext()) {
                    Resource subj = eqRev.next().getSubject();
                    if (subj.isURIResource() && visited.add(subj.getURI())) {
                        queue.addLast(subj);
                    }
                }
            } finally {
                eqRev.close();
            }
        }
        return false;
    }

    public static boolean sameRdfTermOrCanonicalValue(Node a, Node b) {
        if (a == null || b == null) return false;
        if (!a.isLiteral() || !b.isLiteral()) return a.equals(b);
        String langA = a.getLiteralLanguage();
        String langB = b.getLiteralLanguage();
        boolean hasLangA = langA != null && !langA.isBlank();
        boolean hasLangB = langB != null && !langB.isBlank();
        if (hasLangA || hasLangB) {
            return hasLangA && hasLangB
                && langA.equalsIgnoreCase(langB)
                && Objects.equals(a.getLiteralLexicalForm(), b.getLiteralLexicalForm());
        }
        String dtA = a.getLiteralDatatypeURI() != null ? a.getLiteralDatatypeURI() : XSD.xstring.getURI();
        String dtB = b.getLiteralDatatypeURI() != null ? b.getLiteralDatatypeURI() : XSD.xstring.getURI();
        if (!dtA.equals(dtB)) return false;
        return nodesValueEqual(a, b);
    }

    public static boolean modelContainsRdfTerm(Model model, Statement statement) {
        if (model == null || statement == null) return false;
        if (!statement.getObject().isLiteral()) {
            return model.contains(statement);
        }
        Node target = statement.getObject().asNode();
        StmtIterator it = model.listStatements(statement.getSubject(), statement.getPredicate(), (RDFNode) null);
        try {
            while (it.hasNext()) {
                if (sameRdfTermOrCanonicalValue(it.next().getObject().asNode(), target)) {
                    return true;
                }
            }
            return false;
        } finally {
            it.close();
        }
    }

    private static String rdfTermTripleKey(String subject, String predicate, Node canonObj) {
        if (canonObj == null) return subject + "|" + predicate + "|NULL";
        if (canonObj.isURI()) return subject + "|" + predicate + "|R|" + canonObj.getURI();
        if (canonObj.isLiteral()) {
            String lang = canonObj.getLiteralLanguage();
            if (lang != null && !lang.isBlank()) {
                return subject + "|" + predicate + "|L|" + canonObj.getLiteralLexicalForm() + "|@" + lang.toLowerCase(Locale.ROOT);
            }
            String dt = canonObj.getLiteralDatatypeURI() != null ? canonObj.getLiteralDatatypeURI() : XSD.xstring.getURI();
            return subject + "|" + predicate + "|L|" + canonObj.getLiteralLexicalForm() + "|^^" + dt;
        }
        return subject + "|" + predicate + "|N|" + canonObj;
    }

    /** Exports the project's full bi-temporal history as standard W3C Turtle (RDF Reification + PROV-O + OWL-Time). */
    public byte[] exportTimelineTurtle(String projectId, Actor actor) {
        requireProjectAndViewAccess(projectId, actor);
        return exportTimelineTurtle(projectId);
    }

    /** Returns the latest commit/timeline timestamp recorded for {@code revision}, or {@code null} if none. */
    public Instant latestRecordedAtForRevision(String projectId, String revision) {
        if (revision == null || revision.isBlank()) return null;
        OffsetDateTime latest = jdbc.queryForObject(
            "SELECT MAX(ts) FROM ("
                + "SELECT MAX(recorded_at) AS ts FROM abox_fact_timeline WHERE project_id = ? AND revision = ? "
                + "UNION ALL "
                + "SELECT MAX(recorded_at) AS ts FROM project_revisions WHERE project_id = ? AND revision = ? "
                + "UNION ALL "
                + "SELECT MAX(created_at) AS ts FROM change_sets WHERE project_id = ? AND result_revision = ?"
                + ") rev_ts",
            OffsetDateTime.class,
            projectId, revision, projectId, revision, projectId, revision
        );
        return latest == null ? null : normalizeMicros(latest.toInstant());
    }

    /** Internal export for immutable Release Package assembly (access already verified by ReleaseService). */
    public byte[] exportTimelineTurtle(String projectId) {
        return exportTimelineTurtle(projectId, (Instant) null);
    }

    /**
     * Snapshot-scoped W3C Turtle export for immutable Release Packages: when {@code snapshotCutoff} is
     * non-null, excludes all facts recorded after {@code snapshotCutoff} and omits post-cutoff invalidation
     * / supersession edges so {@code timeline.ttl} stays 100% consistent with the pinned {@code ontology.ttl}.
     */
    public byte[] exportTimelineTurtle(String projectId, Instant snapshotCutoff) {
        return ABoxTimelineSupport.exportTimelineTurtle(this.jdbc, projectId, snapshotCutoff);
    }

    public record TimelineView(Instant asOf, Instant validAt, List<FactView> facts) {}

    public record FactKey(
        String subject, String predicate, String objectKind, String objectValue, String objectDatatype, String objectLang
    ) {
        public FactKey {
            objectLang = objectLang == null ? "" : objectLang;
        }

        public static FactKey of(Statement s) {
            return new FactKey(
                s.getSubject().getURI(), s.getPredicate().getURI(),
                ABoxTimelineService.objectKind(s), ABoxTimelineService.objectValue(s),
                ABoxTimelineService.objectDatatype(s), ABoxTimelineService.objectLang(s)
            );
        }

        public static FactKey of(FactValidityWindow w) {
            return new FactKey(
                w.subject(), w.predicate(),
                w.objectKind(), w.objectValue(), w.objectDatatype(), w.objectLang()
            );
        }
    }

    private static Object[] insertParams(String projectId, String changesetId, String revision, Statement statement,
                                         OffsetDateTime validFromUtc, OffsetDateTime validUntilUtc,
                                         OffsetDateTime recordedAtUtc, String id) {
        return new Object[]{
            id, projectId, statement.getSubject().getURI(), statement.getPredicate().getURI(),
            objectKind(statement), objectValue(statement), objectDatatype(statement), objectLang(statement),
            validFromUtc, validUntilUtc, recordedAtUtc, revision, changesetId
        };
    }

    /** ABox fact filter: statements whose subject is an ABox individual (owl:NamedIndividual or class-typed instance). */
    private static boolean isFact(Model model, Statement statement) {
        Resource subject = statement.getSubject();
        if (!subject.isURIResource()) return false;
        RDFNode object = statement.getObject();
        if (!object.isURIResource() && !object.isLiteral()) return false;
        if (!isIndividualSubject(model, subject)) return false;
        if (RDF.type.equals(statement.getPredicate())) {
            if (!object.isURIResource()) return false;
            String objectUri = object.asResource().getURI();
            return !isMetaclassOrBuiltInType(objectUri) && !OWL2.NamedIndividual.getURI().equals(objectUri) && !OWL2.Thing.getURI().equals(objectUri);
        }
        return !isAnnotationOrTBoxPredicate(model, statement.getPredicate());
    }

    private static boolean isIndividualSubject(Model model, Resource subject) {
        if (!subject.isURIResource()) return false;
        if (model.contains(subject, RDF.type, OWL2.NamedIndividual)) return true;
        StmtIterator types = model.listStatements(subject, RDF.type, (RDFNode) null);
        while (types.hasNext()) {
            RDFNode obj = types.next().getObject();
            if (!obj.isURIResource()) continue;
            String typeUri = obj.asResource().getURI();
            if (!isMetaclassOrBuiltInType(typeUri)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMetaclassOrBuiltInType(String typeUri) {
        return METACLASS_TYPES.contains(typeUri)
            || typeUri.startsWith(SHACL_NS)
            || typeUri.startsWith(RDF.uri)
            || typeUri.startsWith(RDFS.uri)
            || (typeUri.startsWith(OWL2.NS) && !OWL2.Thing.getURI().equals(typeUri));
    }

    private static boolean isAnnotationOrTBoxPredicate(Model model, Property predicate) {
        String predUri = predicate.getURI();
        if (TBOX_AXIOM_PREDICATES.contains(predUri) || ANNOTATION_PREDICATES.contains(predUri)) return true;
        return model.contains(predicate, RDF.type, OWL2.AnnotationProperty);
    }

    private static String objectKind(Statement statement) {
        return statement.getObject().isLiteral() ? "LITERAL" : "RESOURCE";
    }

    private static String objectValue(Statement statement) {
        RDFNode object = statement.getObject();
        if (object.isLiteral()) {
            Node canon = RdfCanonicalizer.canonicalizeNode(object.asNode());
            return canon.getLiteralLexicalForm();
        }
        return object.asResource().getURI();
    }

    private static String objectDatatype(Statement statement) {
        return statement.getObject().isLiteral() ? statement.getObject().asLiteral().getDatatypeURI() : null;
    }

    private static String objectLang(Statement statement) {
        return statement.getObject().isLiteral() ? statement.getObject().asLiteral().getLanguage() : "";
    }

    public static Instant normalizeMicros(Instant instant) {
        if (instant == null) return null;
        long nanos = instant.getNano();
        long roundedMicros = (nanos + 500L) / 1000L;
        if (roundedMicros >= 1_000_000L) {
            return Instant.ofEpochSecond(instant.getEpochSecond() + 1L, 0L);
        }
        return Instant.ofEpochSecond(instant.getEpochSecond(), roundedMicros * 1000L);
    }

    private static OffsetDateTime atUtc(Instant instant) {
        return ABoxTimelineSupport.atUtc(instant);
    }

    private static Instant parseOrNull(String text, String field) {
        if (text == null || text.isBlank()) return null;
        try {
            return normalizeMicros(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeParseException exception) {
            throw new TemporalQueryRejectedException(400, field + " must be an ISO-8601 instant: " + text);
        }
    }

    private void requireProjectAndViewAccess(String projectId, Actor actor) {
        Boolean exists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM projects WHERE id = ?)", Boolean.class, projectId);
        if (!Boolean.TRUE.equals(exists)) throw new ProjectNotFoundException(projectId);
        access.requireMember(projectId, actor);
    }

    private FactView map(ResultSet result, int rowNumber) throws SQLException {
        return new FactView(
            result.getString("subject"),
            result.getString("predicate"),
            result.getString("object_kind"),
            result.getString("object_value"),
            result.getString("object_datatype"),
            result.getString("object_lang"),
            result.getObject("valid_from", OffsetDateTime.class).toInstant(),
            result.getObject("valid_until") == null ? null : result.getObject("valid_until", OffsetDateTime.class).toInstant(),
            result.getObject("recorded_at", OffsetDateTime.class).toInstant(),
            result.getObject("recorded_until") == null ? null : result.getObject("recorded_until", OffsetDateTime.class).toInstant(),
            result.getString("revision"),
            result.getString("source_changeset"),
            result.getString("superseded_by")
        );
    }
}
