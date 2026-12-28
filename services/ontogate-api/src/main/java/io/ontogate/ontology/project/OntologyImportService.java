// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RiotException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.changes.ChangeSetJournal;
import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.changes.ChangeSetRequest;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.PayloadTooLargeException;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.temporal.ABoxTimelineService;

@Service
public class OntologyImportService {
    private static final String SHACL_NS = "http://www.w3.org/ns/shacl#";
    private static final int DEFAULT_MAXIMUM_IMPORT_BYTES = 15 * 1024 * 1024;
    private static final Set<String> OWL_RDFS_ENTITY_TYPES = Set.of(
        org.apache.jena.vocabulary.OWL2.Class.getURI(),
        org.apache.jena.vocabulary.RDFS.Class.getURI(),
        org.apache.jena.vocabulary.OWL2.ObjectProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.DatatypeProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.AnnotationProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.NamedIndividual.getURI(),
        org.apache.jena.vocabulary.OWL2.Ontology.getURI(),
        org.apache.jena.vocabulary.RDF.Property.getURI(),
        org.apache.jena.vocabulary.OWL2.FunctionalProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.InverseFunctionalProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.TransitiveProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.SymmetricProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.AsymmetricProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.ReflexiveProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.IrreflexiveProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.Restriction.getURI(),
        org.apache.jena.vocabulary.RDFS.Datatype.getURI(),
        org.apache.jena.vocabulary.OWL2.AllDisjointClasses.getURI()
    );
    private static final Set<String> OWL_RDFS_AXIOM_PREDICATES = Set.of(
        org.apache.jena.vocabulary.RDFS.subClassOf.getURI(),
        org.apache.jena.vocabulary.RDFS.subPropertyOf.getURI(),
        org.apache.jena.vocabulary.RDFS.domain.getURI(),
        org.apache.jena.vocabulary.RDFS.range.getURI(),
        org.apache.jena.vocabulary.OWL2.equivalentClass.getURI(),
        org.apache.jena.vocabulary.OWL2.disjointWith.getURI(),
        org.apache.jena.vocabulary.OWL2.disjointUnionOf.getURI(),
        org.apache.jena.vocabulary.OWL2.equivalentProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.inverseOf.getURI(),
        org.apache.jena.vocabulary.OWL2.hasKey.getURI(),
        org.apache.jena.vocabulary.OWL2.intersectionOf.getURI(),
        org.apache.jena.vocabulary.OWL2.unionOf.getURI(),
        org.apache.jena.vocabulary.OWL2.propertyChainAxiom.getURI(),
        org.apache.jena.vocabulary.OWL2.oneOf.getURI(),
        org.apache.jena.vocabulary.OWL2.complementOf.getURI(),
        org.apache.jena.vocabulary.OWL2.propertyDisjointWith.getURI(),
        org.apache.jena.vocabulary.OWL2.onProperty.getURI(),
        org.apache.jena.vocabulary.OWL2.someValuesFrom.getURI(),
        org.apache.jena.vocabulary.OWL2.allValuesFrom.getURI(),
        org.apache.jena.vocabulary.OWL2.hasValue.getURI(),
        org.apache.jena.vocabulary.OWL2.NS + "hasSelf"
    );
    private static final Pattern LOCATION = Pattern.compile("(?i)(?:line[: ]+)(\\d+).*?(?:col(?:umn)?[: ]+)(\\d+)");
    private static final Pattern XML_DOCTYPE_RE = Pattern.compile("(?is)<!doctype\\b");
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private final ProjectService projects;
    private final ProjectAccessService access;
    private final AuditService audit;
    private final ABoxTimelineService timeline;
    private final io.ontogate.ontology.validation.ValidationService validation;
    private final ChangeSetJournal journal;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public OntologyImportService(ProjectService projects, ProjectAccessService access, AuditService audit,
                                 ABoxTimelineService timeline, io.ontogate.ontology.validation.ValidationService validation,
                                 ChangeSetJournal journal, org.springframework.jdbc.core.JdbcTemplate jdbc,
                                 PlatformTransactionManager transactionManager) {
        this.projects = projects;
        this.access = access;
        this.audit = audit;
        this.timeline = timeline;
        this.validation = validation;
        this.journal = journal;
        this.jdbc = jdbc;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    public OntologyImportService(ProjectService projects, ProjectAccessService access, AuditService audit,
                                 ABoxTimelineService timeline, io.ontogate.ontology.validation.ValidationService validation,
                                 ChangeSetJournal journal, org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this(projects, access, audit, timeline, validation, journal, jdbc, null);
    }

    public OntologyImportService(ProjectService projects, ProjectAccessService access, AuditService audit,
                                 ABoxTimelineService timeline, io.ontogate.ontology.validation.ValidationService validation) {
        this(projects, access, audit, timeline, validation, null, null, null);
    }

    public OntologyImportService(ProjectService projects, ProjectAccessService access, AuditService audit,
                                 ABoxTimelineService timeline) {
        this(projects, access, audit, timeline, null);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public ImportResult merge(String projectId, String format, String content, String baseRevision, String conflictPolicy, Actor actor) {
        return merge(projectId, format, content, baseRevision, conflictPolicy, false, actor);
    }

    public ImportResult merge(String projectId, String format, String content, String baseRevision, String conflictPolicy, boolean enforceGate, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        require(content != null && !content.isBlank(), "Ontology import content cannot be empty");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > DEFAULT_MAXIMUM_IMPORT_BYTES) {
            throw new PayloadTooLargeException("Ontology import exceeds the 15 MiB size limit");
        }
        ImportConflictPolicy policy = ImportConflictPolicy.parse(conflictPolicy);
        rejectRemoteJsonLdContexts(format, bytes);
        Model imported = parseAndValidateImportedModel(bytes, format);
        require(!imported.isEmpty(), "Ontology import did not contain RDF statements");
        long parsedCount = imported.size();
        imported = RdfCanonicalizer.canonicalizeModel(imported);
        // Perform RDF merge preparation and heavy ELK/SHACL validation completely outside the PostgreSQL write lock
        ProjectState snapshot = projects.get(projectId);
        require(snapshot.revision().equals(baseRevision), "Base revision conflict");
        Model currentOntCanon = RdfCanonicalizer.canonicalizeModel(snapshot.ontology());
        Model currentShapesCanon = RdfCanonicalizer.canonicalizeModel(snapshot.shapes());
        Model currentCombined = ProjectService.copy(currentOntCanon);
        currentCombined.add(currentShapesCanon);
        List<ImportConflict> conflicts = findConflicts(currentCombined, imported);
        Set<StatementKey> conflictKeys = conflictKeys(conflicts);
        if (policy == ImportConflictPolicy.KEEP_CURRENT) {
            List<Statement> removedFromImported = imported.listStatements().filterKeep(statement ->
                conflictKeys.contains(StatementKey.from(statement))).toList();
            imported.remove(removedFromImported);
            RdfCanonicalizer.gcOrphanedObjectBlankNodes(imported, removedFromImported);
        }
        ImportedGraphs graphs = splitImportedGraphs(imported);
        IriSyntax.validateModelShaclPatterns(graphs.shapes());
        Model mergedOntology = ProjectService.copy(currentOntCanon);
        Model mergedShapes = ProjectService.copy(currentShapesCanon);
        List<ABoxTimelineService.RetractedFact> importRetractions = new ArrayList<>();
        if (policy == ImportConflictPolicy.USE_INCOMING) {
            List<Statement> removedFromOnt = mergedOntology.listStatements().filterKeep(statement ->
                conflictKeys.contains(StatementKey.from(statement))
                    && !isPreservedOwlDeclaration(statement)).toList();
            for (Statement st : removedFromOnt) {
                if (st.getSubject().isURIResource() && (st.getObject().isURIResource() || st.getObject().isLiteral())) {
                    importRetractions.add(new ABoxTimelineService.RetractedFact(
                        st.getSubject().getURI(),
                        st.getPredicate().getURI(),
                        RdfCanonicalizer.canonicalizeNode(st.getObject().asNode())
                    ));
                }
            }
            mergedOntology.remove(removedFromOnt);
            RdfCanonicalizer.gcOrphanedObjectBlankNodes(mergedOntology, removedFromOnt);

            List<Statement> removedFromShapes = mergedShapes.listStatements().filterKeep(statement ->
                conflictKeys.contains(StatementKey.from(statement))
                    && !isPreservedShapeDeclaration(statement, graphs.shapes())).toList();
            mergedShapes.remove(removedFromShapes);
            RdfCanonicalizer.gcOrphanedObjectBlankNodes(mergedShapes, removedFromShapes);
        }
        List<Statement> redundantRdfsClasses = graphs.ontology()
            .listStatements(null, org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.RDFS.Class)
            .filterKeep(st -> mergedOntology.contains(st.getSubject(), org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.Class)
                && graphs.shapes().contains(st.getSubject(), org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.RDFS.Class))
            .toList();
        graphs.ontology().remove(redundantRdfsClasses);
        long before = mergedOntology.size() + mergedShapes.size();
        Map<Node, Node> bnodeRemap = new HashMap<>();
        mergedOntology.add(RdfCanonicalizer.standardizeBlankNodesApart(graphs.ontology(), bnodeRemap));
        mergedShapes.add(RdfCanonicalizer.standardizeBlankNodesApart(graphs.shapes(), bnodeRemap));
        ProjectState updated = projects.copyWithModels(snapshot, mergedOntology, mergedShapes);
        if (enforceGate && validation != null) {
            var beforeVal = validation.validate(snapshot);
            var afterVal = validation.validate(updated);
            if (!afterVal.owlConsistent()) {
                String detail = afterVal.owlDiagnostics().isEmpty() ? "OWL inconsistency detected" : String.join("; ", afterVal.owlDiagnostics());
                throw new ChangeSetRejectedException("Governance gate blocked RDF import: " + detail);
            }
            if (!afterVal.owlCoherent()) {
                throw new ChangeSetRejectedException("Governance gate blocked RDF import: unsatisfiable OWL class (" + String.join("; ", afterVal.owlDiagnostics()) + ")");
            }
            if (afterVal.shaclViolationCount() > beforeVal.shaclViolationCount()) {
                int delta = afterVal.shaclViolationCount() - beforeVal.shaclViolationCount();
                List<String> details = afterVal.issues().stream()
                    .limit(3)
                    .map(issue -> (issue.focusNode() != null ? issue.focusNode() + " " : "")
                        + (issue.resultPath() != null ? "(" + issue.resultPath() + "): " : "")
                        + issue.message())
                    .toList();
                String suffix = details.isEmpty() ? "" : " — " + String.join("; ", details);
                throw new ChangeSetRejectedException("Governance gate blocked RDF import: introduced " + delta + " SHACL violation(s)" + suffix);
            }
        }
        if (enforceGate) {
            verifyPropertyCharacteristics(mergedOntology, "Governance gate blocked RDF import: ");
            List<String> importCycles = findCircularOwlImports(mergedOntology);
            if (!importCycles.isEmpty()) {
                throw new ChangeSetRejectedException("Governance gate blocked RDF import: " + String.join("; ", importCycles));
            }
            if (timeline != null) {
                List<ABoxTimelineService.CharacteristicOverlap> btViolations =
                    timeline.verifyModelCharacteristicOverlaps(projectId, mergedOntology, Map.of(), importRetractions);
                if (!btViolations.isEmpty()) {
                    throw new ChangeSetRejectedException("Governance gate blocked RDF import: " + btViolations.get(0).message());
                }
            }
        }
        long added = mergedOntology.size() + mergedShapes.size() - before;
        return inTx(() -> {
            ProjectState locked = projects.lockAndGet(projectId);
            access.requireRole(projectId, actor, ProjectRole.MODELER);
            require(locked.revision().equals(baseRevision), "Base revision conflict");
            io.ontogate.ontology.collaboration.OntologyCollaborationV2Service.verifyNoConflictingGraphEditLeases(
                jdbc, projectId, locked, updated, actor.id()
            );
            if (enforceGate && timeline != null) {
                List<ABoxTimelineService.CharacteristicOverlap> btViolations =
                    timeline.verifyModelCharacteristicOverlaps(projectId, mergedOntology, Map.of(), importRetractions);
                if (!btViolations.isEmpty()) {
                    throw new ChangeSetRejectedException("Governance gate blocked RDF import: " + btViolations.get(0).message());
                }
            }
            Instant commitAt = ABoxTimelineService.normalizeMicros(Instant.now());
            projects.replace(locked.revision(), updated, commitAt);
            String importCsId = "urn:import:" + UUID.randomUUID();
            timeline.record(projectId, importCsId, updated.revision(), currentOntCanon, updated.ontology(), List.of(), commitAt);
            if (journal != null && !locked.revision().equals(updated.revision())) {
                var sourceNode = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("kind", "rdf_import")
                    .put("actorId", actor.id())
                    .put("format", format.toUpperCase(Locale.ROOT));
                var opSummary = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("op", "importRdf")
                    .put("format", format.toUpperCase(Locale.ROOT))
                    .put("parsedStatements", parsedCount)
                    .put("addedStatements", added);
                journal.append(
                    new ChangeSetRequest(
                        "0.1", importCsId, projectId, locked.revision(), sourceNode, commitAt,
                        "RDF import (" + format.toUpperCase(Locale.ROOT) + ", +" + added + " statements)",
                        List.of(opSummary)
                    ),
                    updated.revision()
                );
            }
            audit.record(
                projectId, "ontology.imported", actor.id(), projectId, updated.revision(),
                "Merged " + parsedCount + " RDF statements (" + added + " new; " +
                    graphs.shapes().size() + " SHACL; policy " + policy + ") from " + format.toUpperCase(Locale.ROOT)
            );
            return new ImportResult(updated.revision(), parsedCount, added, updated.ontology().size(), updated.shapes().size(), conflicts.size(), policy.name());
        });
    }

    public static void verifyPropertyCharacteristics(Model ontology, String errorPrefix) {
        List<String> violations = findPropertyCharacteristicViolations(ontology);
        if (!violations.isEmpty()) {
            throw new ChangeSetRejectedException(errorPrefix + violations.get(0));
        }
    }

    /**
     * Enforces W3C OWL 2 DL §11.1 non-simple property restrictions: any property declared
     * {@code owl:TransitiveProperty} or defined via {@code owl:propertyChainAxiom} (and any super-property
     * or inverse of it) is non-simple and cannot carry simple-only characteristics
     * ({@code FunctionalProperty}, {@code InverseFunctionalProperty}, {@code IrreflexiveProperty},
     * {@code AsymmetricProperty}).
     */
    public static List<String> findNonSimplePropertyViolations(Model ontology) {
        if (ontology == null) return List.of();
        return findNonSimplePropertyViolations(ontology, RdfCanonicalizer.computePropertyRelationClosure(ontology));
    }

    private static void collectPropertyExpressionUri(Model ontology, RDFNode propExpr, Set<String> target) {
        if (propExpr == null || !propExpr.isResource()) return;
        Resource res = propExpr.asResource();
        if (res.isURIResource()) {
            target.add(res.getURI());
            return;
        }
        ontology.listStatements(res, org.apache.jena.vocabulary.OWL2.inverseOf, (RDFNode) null)
            .forEachRemaining(st -> {
                if (st.getObject().isURIResource()) target.add(st.getObject().asResource().getURI());
            });
    }

    private static List<String> findNonSimplePropertyViolations(
        Model ontology,
        RdfCanonicalizer.PropertyRelationClosure rel
    ) {
        Set<String> constrainedSupers = new java.util.LinkedHashSet<>();
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.FunctionalProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) constrainedSupers.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.InverseFunctionalProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) constrainedSupers.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.IrreflexiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) constrainedSupers.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.AsymmetricProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) constrainedSupers.add(r.getURI()); });
        // OWL 2 DL §11.1: cardinality restrictions, owl:hasSelf, and disjoint properties also require simple properties
        org.apache.jena.rdf.model.Property[] simpleOnlyRestrictionPreds = {
            org.apache.jena.vocabulary.OWL2.maxCardinality,
            org.apache.jena.vocabulary.OWL2.minCardinality,
            org.apache.jena.vocabulary.OWL2.cardinality,
            org.apache.jena.vocabulary.OWL2.maxQualifiedCardinality,
            org.apache.jena.vocabulary.OWL2.minQualifiedCardinality,
            org.apache.jena.vocabulary.OWL2.qualifiedCardinality
        };
        ontology.listStatements(null, org.apache.jena.vocabulary.OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            Resource restriction = st.getSubject();
            boolean requiresSimple = false;
            for (var pred : simpleOnlyRestrictionPreds) {
                if (ontology.contains(restriction, pred, (RDFNode) null)) {
                    requiresSimple = true;
                    break;
                }
            }
            if (!requiresSimple) {
                var hsIt = ontology.listObjectsOfProperty(restriction, org.apache.jena.vocabulary.OWL2.hasSelf);
                while (hsIt.hasNext()) {
                    RDFNode v = hsIt.next();
                    if (v.isLiteral()) {
                        String lex = v.asLiteral().getLexicalForm().trim();
                        if ("true".equalsIgnoreCase(lex) || "1".equals(lex)) {
                            requiresSimple = true;
                            break;
                        }
                    }
                }
            }
            if (requiresSimple) {
                collectPropertyExpressionUri(ontology, st.getObject(), constrainedSupers);
            }
        });
        ontology.listStatements(null, org.apache.jena.vocabulary.OWL2.propertyDisjointWith, (RDFNode) null)
            .forEachRemaining(st -> {
                collectPropertyExpressionUri(ontology, st.getSubject(), constrainedSupers);
                collectPropertyExpressionUri(ontology, st.getObject(), constrainedSupers);
            });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.AllDisjointProperties)
            .forEachRemaining(adp -> ontology.listObjectsOfProperty(adp, org.apache.jena.vocabulary.OWL2.members)
                .forEachRemaining(listHead -> {
                    Set<Resource> visited = new HashSet<>();
                    RDFNode cur = listHead;
                    while (cur != null && cur.isResource() && !org.apache.jena.vocabulary.RDF.nil.equals(cur)
                        && visited.add(cur.asResource())) {
                        Resource node = cur.asResource();
                        Statement first = node.getProperty(org.apache.jena.vocabulary.RDF.first);
                        if (first != null) collectPropertyExpressionUri(ontology, first.getObject(), constrainedSupers);
                        Statement rest = node.getProperty(org.apache.jena.vocabulary.RDF.rest);
                        cur = rest == null ? null : rest.getObject();
                    }
                }));
        if (constrainedSupers.isEmpty()) return List.of();

        Set<String> nonSimpleSeeds = new java.util.LinkedHashSet<>();
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.TransitiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) nonSimpleSeeds.add(r.getURI()); });
        ontology.listStatements(null, org.apache.jena.vocabulary.OWL2.propertyChainAxiom, (RDFNode) null)
            .forEachRemaining(st -> { if (st.getSubject().isURIResource()) nonSimpleSeeds.add(st.getSubject().getURI()); });
        if (nonSimpleSeeds.isEmpty()) return List.of();

        Set<String> violations = new java.util.LinkedHashSet<>();
        for (String seed : nonSimpleSeeds) {
            Set<String> nonSimpleTargets = new java.util.LinkedHashSet<>(rel.forwardOf(seed));
            nonSimpleTargets.addAll(rel.inverseOf(seed));
            for (String p : nonSimpleTargets) {
                if (constrainedSupers.contains(p)) {
                    violations.add(
                        "non-simple property <" + p + "> cannot combine owl:TransitiveProperty / owl:propertyChainAxiom"
                            + " with simple-property characteristics, cardinality, owl:hasSelf, or disjoint-property restrictions"
                    );
                }
            }
        }
        return List.copyOf(violations);
    }

    public static Map<String, String> buildUriSameAsRepresentatives(Model ontology) {
        Map<String, Set<String>> adj = new java.util.HashMap<>();
        ontology.listStatements(null, org.apache.jena.vocabulary.OWL2.sameAs, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getSubject().isURIResource() || !st.getObject().isURIResource()) return;
            String a = st.getSubject().getURI();
            String b = st.getObject().asResource().getURI();
            if (a.equals(b)) return;
            adj.computeIfAbsent(a, k -> new HashSet<>()).add(b);
            adj.computeIfAbsent(b, k -> new HashSet<>()).add(a);
        });
        if (adj.isEmpty()) return Map.of();
        Map<String, String> rep = new java.util.HashMap<>();
        Set<String> visited = new HashSet<>();
        for (String start : adj.keySet()) {
            if (!visited.add(start)) continue;
            List<String> component = new ArrayList<>();
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
            queue.addLast(start);
            String minUri = start;
            while (!queue.isEmpty()) {
                String cur = queue.removeFirst();
                component.add(cur);
                if (cur.compareTo(minUri) < 0) minUri = cur;
                for (String next : adj.getOrDefault(cur, Set.of())) {
                    if (visited.add(next)) queue.addLast(next);
                }
            }
            for (String member : component) {
                rep.put(member, minUri);
            }
        }
        return rep;
    }

    public static List<String> findPropertyCharacteristicViolations(Model ontology) {
        RdfCanonicalizer.PropertyRelationClosure rel = RdfCanonicalizer.computePropertyRelationClosure(ontology);
        Set<String> functional = new java.util.LinkedHashSet<>();
        Set<String> inverseFunctional = new java.util.LinkedHashSet<>();
        Set<String> irreflexive = new java.util.LinkedHashSet<>();
        Set<String> asymmetric = new java.util.LinkedHashSet<>();
        Set<String> transitive = new java.util.LinkedHashSet<>();
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.FunctionalProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) functional.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.InverseFunctionalProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) inverseFunctional.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.IrreflexiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) irreflexive.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.AsymmetricProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) asymmetric.add(r.getURI()); });
        ontology.listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.TransitiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) transitive.add(r.getURI()); });

        if (functional.isEmpty() && inverseFunctional.isEmpty() && irreflexive.isEmpty() && asymmetric.isEmpty()) {
            return List.of();
        }

        Set<String> violations = new java.util.LinkedHashSet<>(findNonSimplePropertyViolations(ontology, rel));
        Set<String> constrainedSupers = new java.util.LinkedHashSet<>();
        constrainedSupers.addAll(functional);
        constrainedSupers.addAll(inverseFunctional);
        constrainedSupers.addAll(irreflexive);
        constrainedSupers.addAll(asymmetric);

        Set<String> transitiveRelevant = new java.util.LinkedHashSet<>();
        for (String t : transitive) {
            boolean touchesConstrained = rel.forwardOf(t).stream().anyMatch(constrainedSupers::contains)
                || rel.inverseOf(t).stream().anyMatch(constrainedSupers::contains);
            if (touchesConstrained) {
                transitiveRelevant.add(t);
            }
        }

        Set<String> targetProps = new java.util.LinkedHashSet<>(constrainedSupers);
        targetProps.addAll(transitiveRelevant);

        Set<String> relevantPredicates = new HashSet<>(targetProps);
        for (String prop : rel.allKnownProperties()) {
            boolean matches = rel.forwardOf(prop).stream().anyMatch(targetProps::contains)
                || rel.inverseOf(prop).stream().anyMatch(targetProps::contains);
            if (matches) {
                relevantPredicates.add(prop);
            }
        }

        Map<String, String> sameAsRep = buildUriSameAsRepresentatives(ontology);

        record EntailedEdge(String subject, org.apache.jena.graph.Node object) {}
        Map<String, List<EntailedEdge>> entailedByProp = new java.util.HashMap<>();
        Map<String, Map<String, Set<String>>> transAdj = new java.util.HashMap<>();
        Set<String> seenEntailed = new HashSet<>();

        ontology.listStatements().forEachRemaining(st -> {
            if (!st.getSubject().isURIResource()) return;
            String predUri = st.getPredicate().getURI();
            if (!relevantPredicates.contains(predUri)) return;
            RDFNode obj = st.getObject();
            if (!obj.isURIResource() && !obj.isLiteral()) return;
            String rawSubjUri = st.getSubject().getURI();
            String subjUri = sameAsRep.getOrDefault(rawSubjUri, rawSubjUri);
            org.apache.jena.graph.Node objNode = RdfCanonicalizer.canonicalizeNode(obj.asNode());
            if (objNode.isURI()) {
                String mappedObjUri = sameAsRep.getOrDefault(objNode.getURI(), objNode.getURI());
                if (!mappedObjUri.equals(objNode.getURI())) {
                    objNode = org.apache.jena.graph.NodeFactory.createURI(mappedObjUri);
                }
            }

            for (String fwd : rel.forwardOf(predUri)) {
                if (constrainedSupers.contains(fwd) && seenEntailed.add(subjUri + "|" + fwd + "|" + objNode)) {
                    entailedByProp.computeIfAbsent(fwd, k -> new ArrayList<>()).add(new EntailedEdge(subjUri, objNode));
                }
                if (objNode.isURI() && transitiveRelevant.contains(fwd)) {
                    transAdj.computeIfAbsent(fwd, k -> new java.util.HashMap<>())
                        .computeIfAbsent(subjUri, k -> new HashSet<>())
                        .add(objNode.getURI());
                }
            }
            if (objNode.isURI()) {
                String revSubj = objNode.getURI();
                org.apache.jena.graph.Node revObj = org.apache.jena.graph.NodeFactory.createURI(subjUri);
                for (String inv : rel.inverseOf(predUri)) {
                    if (constrainedSupers.contains(inv) && seenEntailed.add(revSubj + "|" + inv + "|" + revObj)) {
                        entailedByProp.computeIfAbsent(inv, k -> new ArrayList<>()).add(new EntailedEdge(revSubj, revObj));
                    }
                    if (transitiveRelevant.contains(inv)) {
                        transAdj.computeIfAbsent(inv, k -> new java.util.HashMap<>())
                            .computeIfAbsent(revSubj, k -> new HashSet<>())
                            .add(subjUri);
                    }
                }
            }
        });

        // Expand transitive closure for transitive properties feeding irreflexive / asymmetric / functional constraints
        for (var entry : transAdj.entrySet()) {
            String transProp = entry.getKey();
            Map<String, Set<String>> adj = entry.getValue();
            for (String start : adj.keySet()) {
                Set<String> reachable = new HashSet<>();
                java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
                for (String next : adj.getOrDefault(start, Set.of())) {
                    if (reachable.add(next)) queue.addLast(next);
                }
                while (!queue.isEmpty()) {
                    String cur = queue.removeFirst();
                    for (String next : adj.getOrDefault(cur, Set.of())) {
                        if (reachable.add(next)) queue.addLast(next);
                    }
                }
                org.apache.jena.graph.Node startNode = org.apache.jena.graph.NodeFactory.createURI(start);
                for (String dest : reachable) {
                    org.apache.jena.graph.Node destNode = org.apache.jena.graph.NodeFactory.createURI(dest);
                    for (String fwd : rel.forwardOf(transProp)) {
                        if (constrainedSupers.contains(fwd) && seenEntailed.add(start + "|" + fwd + "|" + destNode)) {
                            entailedByProp.computeIfAbsent(fwd, k -> new ArrayList<>()).add(new EntailedEdge(start, destNode));
                        }
                    }
                    for (String inv : rel.inverseOf(transProp)) {
                        if (constrainedSupers.contains(inv) && seenEntailed.add(dest + "|" + inv + "|" + startNode)) {
                            entailedByProp.computeIfAbsent(inv, k -> new ArrayList<>()).add(new EntailedEdge(dest, startNode));
                        }
                    }
                }
            }
        }

        for (String fpUri : functional) {
            Map<String, org.apache.jena.graph.Node> seen = new java.util.HashMap<>();
            for (EntailedEdge edge : entailedByProp.getOrDefault(fpUri, List.of())) {
                org.apache.jena.graph.Node prev = seen.putIfAbsent(edge.subject(), edge.object());
                if (prev != null && !nodesValueEqual(prev, edge.object())) {
                    violations.add("conflicting functional property values on " + edge.subject() + " (<" + fpUri + ">)");
                }
            }
        }
        for (String ifpUri : inverseFunctional) {
            Map<org.apache.jena.graph.Node, String> seen = new java.util.HashMap<>();
            for (EntailedEdge edge : entailedByProp.getOrDefault(ifpUri, List.of())) {
                if (!edge.object().isURI()) continue;
                String prevSubj = seen.putIfAbsent(edge.object(), edge.subject());
                if (prevSubj != null && !prevSubj.equals(edge.subject())) {
                    violations.add("conflicting inverse-functional property subjects on <" + ifpUri + ">");
                }
            }
        }
        for (String irrUri : irreflexive) {
            for (EntailedEdge edge : entailedByProp.getOrDefault(irrUri, List.of())) {
                if (edge.object().isURI() && edge.subject().equals(edge.object().getURI())) {
                    violations.add("irreflexive property self-loop on " + edge.subject() + " (<" + irrUri + ">)");
                }
            }
        }
        for (String asymUri : asymmetric) {
            Set<String> directedPairs = new HashSet<>();
            for (EntailedEdge edge : entailedByProp.getOrDefault(asymUri, List.of())) {
                if (!edge.object().isURI()) continue;
                String objUri = edge.object().getURI();
                if (edge.subject().equals(objUri)) {
                    violations.add("asymmetric property self-loop on " + edge.subject() + " (<" + asymUri + ">)");
                }
                directedPairs.add(edge.subject() + "|" + objUri);
            }
            for (EntailedEdge edge : entailedByProp.getOrDefault(asymUri, List.of())) {
                if (!edge.object().isURI()) continue;
                if (directedPairs.contains(edge.object().getURI() + "|" + edge.subject())) {
                    violations.add("asymmetric property cycle on " + edge.subject() + " (<" + asymUri + ">)");
                }
            }
        }
        return List.copyOf(violations);
    }

    public static List<String> findCircularOwlImports(Model ontology) {
        return findCircularOwlImports(ontology, Map.of());
    }

    public static List<String> findCircularOwlImports(Model ontology, Map<String, Set<String>> extraEdges) {
        Map<String, Set<String>> adj = new LinkedHashMap<>();
        if (ontology != null) {
            ontology.listStatements(null, org.apache.jena.vocabulary.OWL2.imports, (RDFNode) null).forEachRemaining(st -> {
                if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                    adj.computeIfAbsent(st.getSubject().getURI(), k -> new java.util.LinkedHashSet<>())
                        .add(st.getObject().asResource().getURI());
                }
            });
        }
        if (extraEdges != null) {
            for (var entry : extraEdges.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) continue;
                for (String target : entry.getValue()) {
                    if (target != null && !target.isBlank()) {
                        adj.computeIfAbsent(entry.getKey().trim(), k -> new java.util.LinkedHashSet<>()).add(target.trim());
                    }
                }
            }
        }
        if (adj.isEmpty()) return List.of();
        List<String> nodes = adj.keySet().stream().sorted().toList();
        Map<String, Integer> color = new java.util.HashMap<>();
        List<String> stack = new ArrayList<>();
        Set<String> reportedCycles = new java.util.LinkedHashSet<>();
        for (String node : nodes) {
            if (color.getOrDefault(node, 0) == 0) {
                dfsOwlImports(node, adj, color, stack, reportedCycles);
            }
        }
        return List.copyOf(reportedCycles);
    }

    private static void dfsOwlImports(
        String node,
        Map<String, Set<String>> adj,
        Map<String, Integer> color,
        List<String> stack,
        Set<String> reportedCycles
    ) {
        color.put(node, 1);
        stack.add(node);
        List<String> neighbors = adj.getOrDefault(node, Set.of()).stream().sorted().toList();
        for (String next : neighbors) {
            int state = color.getOrDefault(next, 0);
            if (state == 1) {
                int start = stack.indexOf(next);
                if (start >= 0) {
                    List<String> cycle = new ArrayList<>(stack.subList(start, stack.size()));
                    cycle.add(next);
                    reportedCycles.add("CIRCULAR_OWL_IMPORTS: Circular owl:imports detected: " + String.join(" -> ", cycle));
                }
            } else if (state == 0 && adj.containsKey(next)) {
                dfsOwlImports(next, adj, color, stack, reportedCycles);
            }
        }
        stack.remove(stack.size() - 1);
        color.put(node, 2);
    }

    private static boolean nodesValueEqual(org.apache.jena.graph.Node a, org.apache.jena.graph.Node b) {
        if (a == null || b == null) return false;
        if (a.isLiteral() && b.isLiteral()) {
            return ABoxTimelineService.nodesValueEqual(a, b);
        }
        return a.sameValueAs(b);
    }

    /** Preserves implicit SHACL target / shape declarations in mergedShapes when incoming RDF does not redefine shape rdf:type. */
    private static boolean isPreservedShapeDeclaration(Statement statement, Model incomingShapes) {
        if (!org.apache.jena.vocabulary.RDF.type.equals(statement.getPredicate()) || !statement.getObject().isURIResource()) {
            return false;
        }
        Resource subj = statement.getSubject();
        if (incomingShapes.contains(subj, org.apache.jena.vocabulary.RDF.type, (RDFNode) null)) {
            return false;
        }
        String uri = statement.getObject().asResource().getURI();
        return (SHACL_NS + "NodeShape").equals(uri)
            || (SHACL_NS + "PropertyShape").equals(uri)
            || org.apache.jena.vocabulary.RDFS.Class.getURI().equals(uri)
            || org.apache.jena.vocabulary.OWL2.Class.getURI().equals(uri);
    }

    /** Preserves core OWL entity type declarations (e.g., owl:NamedIndividual) when rdf:type receives additional class assertions under USE_INCOMING. */
    private static boolean isPreservedOwlDeclaration(Statement statement) {
        if (!org.apache.jena.vocabulary.RDF.type.equals(statement.getPredicate()) || !statement.getObject().isURIResource()) return false;
        String uri = statement.getObject().asResource().getURI();
        return org.apache.jena.vocabulary.OWL2.NamedIndividual.getURI().equals(uri)
            || org.apache.jena.vocabulary.OWL2.Class.getURI().equals(uri)
            || org.apache.jena.vocabulary.OWL2.ObjectProperty.getURI().equals(uri)
            || org.apache.jena.vocabulary.OWL2.DatatypeProperty.getURI().equals(uri)
            || org.apache.jena.vocabulary.OWL2.AnnotationProperty.getURI().equals(uri)
            || org.apache.jena.vocabulary.OWL2.Ontology.getURI().equals(uri);
    }

    public ImportPreflight preflight(String projectId, String format, String content, Actor actor) {
        return preflight(projectId, format, content, null, actor);
    }

    public ImportPreflight preflight(String projectId, String format, String content, String conflictPolicy, Actor actor) {
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
        if (content == null || content.isBlank()) return invalidPreflight("Ontology import content cannot be empty", null, null);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > DEFAULT_MAXIMUM_IMPORT_BYTES) return invalidPreflight("Ontology import exceeds the 15 MiB size limit", null, null);
        try {
            ImportConflictPolicy policy = ImportConflictPolicy.parse(conflictPolicy);
            rejectRemoteJsonLdContexts(format, bytes);
            Model imported = parseAndValidateImportedModel(bytes, format);
            if (imported.isEmpty()) return invalidPreflight("Ontology import did not contain RDF statements", null, null);
            Model canonImported = RdfCanonicalizer.canonicalizeModel(imported);
            ProjectState current = projects.get(projectId);
            Model currentOntCanon = RdfCanonicalizer.canonicalizeModel(current.ontology());
            Model currentShapesCanon = RdfCanonicalizer.canonicalizeModel(current.shapes());
            Model currentCombined = ProjectService.copy(currentOntCanon);
            currentCombined.add(currentShapesCanon);
            long duplicates = canonImported.listStatements().filterKeep(currentCombined::contains).toList().size();
            List<ImportConflict> conflicts = new ArrayList<>(findConflicts(currentCombined, canonImported));
            Set<StatementKey> conflictKeys = conflictKeys(conflicts);

            Model effectiveImported = ProjectService.copy(canonImported);
            if (policy == ImportConflictPolicy.KEEP_CURRENT) {
                List<Statement> removedFromImported = effectiveImported.listStatements().filterKeep(statement ->
                    conflictKeys.contains(StatementKey.from(statement))).toList();
                effectiveImported.remove(removedFromImported);
                RdfCanonicalizer.gcOrphanedObjectBlankNodes(effectiveImported, removedFromImported);
            }
            ImportedGraphs graphs = splitImportedGraphs(effectiveImported);
            IriSyntax.validateModelShaclPatterns(graphs.shapes());

            Model candidateOntPreview = ProjectService.copy(currentOntCanon);
            Model candidateShapes = ProjectService.copy(currentShapesCanon);
            List<ABoxTimelineService.RetractedFact> importRetractions = new ArrayList<>();
            if (policy == ImportConflictPolicy.USE_INCOMING) {
                List<Statement> removedFromOnt = candidateOntPreview.listStatements().filterKeep(statement ->
                    conflictKeys.contains(StatementKey.from(statement))
                        && !isPreservedOwlDeclaration(statement)).toList();
                for (Statement st : removedFromOnt) {
                    if (st.getSubject().isURIResource() && (st.getObject().isURIResource() || st.getObject().isLiteral())) {
                        importRetractions.add(new ABoxTimelineService.RetractedFact(
                            st.getSubject().getURI(),
                            st.getPredicate().getURI(),
                            RdfCanonicalizer.canonicalizeNode(st.getObject().asNode())
                        ));
                    }
                }
                candidateOntPreview.remove(removedFromOnt);
                RdfCanonicalizer.gcOrphanedObjectBlankNodes(candidateOntPreview, removedFromOnt);

                List<Statement> removedFromShapes = candidateShapes.listStatements().filterKeep(statement ->
                    conflictKeys.contains(StatementKey.from(statement))
                        && !isPreservedShapeDeclaration(statement, graphs.shapes())).toList();
                candidateShapes.remove(removedFromShapes);
                RdfCanonicalizer.gcOrphanedObjectBlankNodes(candidateShapes, removedFromShapes);
            }
            List<Statement> redundantRdfsClasses = graphs.ontology()
                .listStatements(null, org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.RDFS.Class)
                .filterKeep(st -> candidateOntPreview.contains(st.getSubject(), org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.Class)
                    && graphs.shapes().contains(st.getSubject(), org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.RDFS.Class))
                .toList();
            graphs.ontology().remove(redundantRdfsClasses);
            Map<Node, Node> previewBnodeRemap = new HashMap<>();
            candidateOntPreview.add(RdfCanonicalizer.standardizeBlankNodesApart(graphs.ontology(), previewBnodeRemap));
            candidateShapes.add(RdfCanonicalizer.standardizeBlankNodesApart(graphs.shapes(), previewBnodeRemap));

            List<String> importCycles = findCircularOwlImports(candidateOntPreview);
            if (!importCycles.isEmpty()) {
                conflicts.add(new ImportConflict(
                    current.baseIri(), org.apache.jena.vocabulary.OWL2.imports.getURI(),
                    List.of("ACYCLIC_OWL_IMPORTS"),
                    importCycles
                ));
            }
            List<String> characteristicViolations = findPropertyCharacteristicViolations(candidateOntPreview);
            if (!characteristicViolations.isEmpty()) {
                conflicts.add(new ImportConflict(
                    current.baseIri(), org.apache.jena.vocabulary.OWL2.FunctionalProperty.getURI(),
                    List.of("PROPERTY_CHARACTERISTICS"),
                    characteristicViolations
                ));
            }
            if (timeline != null) {
                List<ABoxTimelineService.CharacteristicOverlap> btViolations =
                    timeline.verifyModelCharacteristicOverlaps(projectId, candidateOntPreview, Map.of(), importRetractions);
                for (ABoxTimelineService.CharacteristicOverlap overlap : btViolations) {
                    conflicts.add(new ImportConflict(
                        overlap.subject() != null ? overlap.subject() : current.baseIri(),
                        overlap.predicate() != null ? overlap.predicate() : "BITEMPORAL_CHARACTERISTIC_OVERLAP",
                        overlap.existingValue() != null ? List.of(overlap.existingValue()) : List.of("ACTIVE_TIMELINE"),
                        List.of(overlap.message())
                    ));
                }
            }
            if (validation != null) {
                ProjectState canonCurrent = projects.copyWithModels(current, currentOntCanon, currentShapesCanon);
                ProjectState candidate = projects.copyWithModels(current, candidateOntPreview, candidateShapes);
                var beforeVal = validation.validate(canonCurrent);
                var afterVal = validation.validate(candidate);
                if (!afterVal.owlConsistent()) {
                    conflicts.add(new ImportConflict(
                        current.baseIri(), "OWL_2_EL_CONSISTENCY",
                        List.of("CONSISTENT"),
                        afterVal.owlDiagnostics().isEmpty() ? List.of("OWL inconsistency detected") : afterVal.owlDiagnostics()
                    ));
                } else if (!afterVal.owlCoherent()) {
                    conflicts.add(new ImportConflict(
                        current.baseIri(), "OWL_2_EL_COHERENCY",
                        List.of("COHERENT"),
                        afterVal.owlDiagnostics()
                    ));
                }
                if (afterVal.shaclViolationCount() > beforeVal.shaclViolationCount()) {
                    afterVal.issues().stream().limit(10).forEach(issue -> conflicts.add(new ImportConflict(
                        issue.focusNode() != null ? issue.focusNode() : current.baseIri(),
                        issue.resultPath() != null ? issue.resultPath() : "SHACL_CONFORMANCE",
                        List.of("CONFORMS"),
                        List.of(issue.message())
                    )));
                }
            }
            List<ImportConflict> conflictPreview = conflicts.size() > 50 ? conflicts.subList(0, 50) : conflicts;
            return new ImportPreflight(
                true,
                imported.size(),
                graphs.ontology().size(),
                graphs.shapes().size(),
                canonImported.size() - duplicates,
                duplicates,
                conflicts.size(),
                conflictPreview,
                new LinkedHashMap<>(imported.getNsPrefixMap()),
                null,
                null,
                null
            );
        } catch (RuntimeException error) {
            String message = error.getMessage() == null ? "Ontology source cannot be parsed" : error.getMessage();
            var matcher = LOCATION.matcher(message);
            Integer line = matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
            Integer column = line == null ? null : Integer.valueOf(matcher.group(2));
            return invalidPreflight(message, line, column);
        }
    }

    private static ImportPreflight invalidPreflight(String message, Integer line, Integer column) {
        return new ImportPreflight(false, 0, 0, 0, 0, 0, 0, List.of(), Map.of(), message, line, column);
    }

    /**
     * Jena resolves remote JSON-LD contexts while parsing. Imports are supplied by
     * project members, so allowing that resolution would turn both preflight and
     * merge into an SSRF primitive. Inline contexts remain supported; callers
     * must vendor any remote context into the submitted document.
     */
    private static void rejectRemoteJsonLdContexts(String format, byte[] bytes) {
        if (!Lang.JSONLD.equals(language(format))) return;
        try {
            JsonNode document = STRICT_JSON.readTree(bytes);
            if (containsRemoteContext(document)) {
                throw new ChangeSetRejectedException(
                    "Remote JSON-LD @context and @import references (including file://, http(s)://, and relative paths) are disabled; use an inline context"
                );
            }
        } catch (ChangeSetRejectedException error) {
            throw error;
        } catch (Exception error) {
            throw new ChangeSetRejectedException("Ontology import is not valid JSON-LD: " + error.getMessage());
        }
    }

    private static boolean containsRemoteContext(JsonNode node) {
        if (node == null) return false;
        if (node.isArray()) {
            for (JsonNode value : node) if (containsRemoteContext(value)) return true;
            return false;
        }
        if (!node.isObject()) return false;
        var fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if ("@context".equals(field.getKey()) && remoteContextValue(field.getValue())) return true;
            if (containsRemoteContext(field.getValue())) return true;
        }
        return false;
    }

    private static boolean remoteContextValue(JsonNode context) {
        if (context == null || context.isNull()) return false;
        // Reject ANY external string context reference (http://, https://, file://, jar:, ftp:, relative path,
        // or empty/blank string) to eliminate SSRF, LFI, and downstream JSON-LD loader failures.
        if (context.isTextual()) return true;
        if (context.isArray()) {
            for (JsonNode value : context) if (remoteContextValue(value)) return true;
            return false;
        }
        if (!context.isObject()) return false;
        JsonNode imported = context.get("@import");
        if (imported != null && !imported.isNull()) return true;
        var fields = context.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if ("@context".equals(field.getKey()) && remoteContextValue(field.getValue())) return true;
            if (field.getValue().isObject() && containsRemoteContext(field.getValue())) return true;
        }
        return false;
    }

    private static List<ImportConflict> findConflicts(Model current, Model imported) {
        Map<StatementKey, List<RDFNode>> currentValues = new LinkedHashMap<>();
        Map<StatementKey, List<RDFNode>> incomingValues = new LinkedHashMap<>();
        current.listStatements().forEachRemaining(statement ->
            currentValues.computeIfAbsent(StatementKey.from(statement), ignored -> new ArrayList<>())
                .add(statement.getObject()));
        imported.listStatements().forEachRemaining(statement ->
            incomingValues.computeIfAbsent(StatementKey.from(statement), ignored -> new ArrayList<>())
                .add(statement.getObject()));
        List<ImportConflict> conflicts = new ArrayList<>();
        for (var entry : incomingValues.entrySet()) {
            List<RDFNode> existing = currentValues.get(entry.getKey());
            if (existing == null || existing.isEmpty()) continue;
            boolean differs = entry.getValue().stream().anyMatch(value -> !existing.contains(value));
            if (!differs) continue;
            conflicts.add(new ImportConflict(
                entry.getKey().subject(),
                entry.getKey().predicate(),
                existing.stream().map(OntologyImportService::displayNode).distinct().toList(),
                entry.getValue().stream().map(OntologyImportService::displayNode).distinct().toList()
            ));
        }
        return conflicts;
    }

    private static Set<StatementKey> conflictKeys(List<ImportConflict> conflicts) {
        Set<StatementKey> keys = new HashSet<>();
        conflicts.forEach(conflict -> keys.add(new StatementKey(conflict.subject(), conflict.predicate())));
        return keys;
    }

    private static String displayNode(RDFNode node) {
        if (node.isURIResource()) return node.asResource().getURI();
        if (node.isLiteral()) {
            var literal = node.asLiteral();
            if (!literal.getLanguage().isBlank()) return literal.getLexicalForm() + "@" + literal.getLanguage();
            if (literal.getDatatypeURI() != null) return literal.getLexicalForm() + "^^" + literal.getDatatypeURI();
            return literal.getLexicalForm();
        }
        return node.toString();
    }

    private static Lang language(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT).replace("-", "").replace("_", "");
        return switch (normalized) {
            case "TURTLE", "TTL" -> Lang.TURTLE;
            case "RDFXML", "RDF/XML" -> Lang.RDFXML;
            case "JSONLD", "JSON/LD" -> Lang.JSONLD;
            case "NTRIPLES", "NT" -> Lang.NTRIPLES;
            default -> throw new ChangeSetRejectedException("Unsupported ontology import format: " + value);
        };
    }

    public static Model parseAndValidateImportedModel(byte[] bytes, String format) {
        Lang lang = language(format);
        if (Lang.JSONLD.equals(lang)) {
            validateJsonLdLanguageTags(bytes, format);
        } else if (Lang.RDFXML.equals(lang)) {
            rejectRdfXmlDoctype(bytes);
        }
        Model imported = ModelFactory.createDefaultModel();
        try {
            RDFDataMgr.read(imported, new ByteArrayInputStream(bytes), lang);
        } catch (RiotException error) {
            throw new ChangeSetRejectedException("Ontology import is not valid " + format + ": " + error.getMessage());
        }
        validateModelIris(imported);
        return imported;
    }

    private static void rejectRdfXmlDoctype(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        java.nio.charset.Charset charset = StandardCharsets.UTF_8;
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0x00 && b1 == 0x3C)) {
                charset = StandardCharsets.UTF_16BE;
            } else if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0x3C && b1 == 0x00)) {
                charset = StandardCharsets.UTF_16LE;
            }
        }
        String decoded = new String(bytes, charset);
        if (XML_DOCTYPE_RE.matcher(decoded).find()) {
            throw new ChangeSetRejectedException("DOCTYPE declarations are not allowed in RDF/XML imports");
        }
    }

    private static void validateJsonLdLanguageTags(byte[] bytes, String format) {
        JsonNode root;
        try {
            root = STRICT_JSON.readTree(bytes);
        } catch (Exception error) {
            throw new ChangeSetRejectedException("Ontology import is not valid " + format + ": " + error.getMessage());
        }
        validateJsonLdNodeLanguages(root, Set.of(), Set.of("@language"));
    }

    private static void validateJsonLdNodeLanguages(JsonNode node, Set<String> langMapTerms, Set<String> langAliases) {
        if (node == null || node.isNull()) return;
        if (node.isArray()) {
            for (JsonNode elem : node) {
                validateJsonLdNodeLanguages(elem, langMapTerms, langAliases);
            }
            return;
        }
        if (!node.isObject()) return;

        Set<String> activeLangMaps = langMapTerms;
        Set<String> activeLangAliases = langAliases;
        JsonNode ctx = node.get("@context");
        if (ctx != null && !ctx.isNull()) {
            activeLangMaps = new HashSet<>(langMapTerms);
            activeLangAliases = new HashSet<>(langAliases);
            inspectJsonLdContextLanguages(ctx, activeLangMaps, activeLangAliases);
        }

        var fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            String key = field.getKey();
            JsonNode value = field.getValue();
            if ("@context".equals(key)) continue;
            if ("@language".equals(key) || activeLangAliases.contains(key)) {
                if (value != null && !value.isNull()) {
                    if (!value.isTextual()) {
                        throw new ChangeSetRejectedException("JSON-LD @language must be a string BCP-47 language tag");
                    }
                    IriSyntax.requireValidLanguageTag(value.textValue(), "JSON-LD @language");
                }
                continue;
            }
            if (activeLangMaps.contains(key) && value != null && value.isObject()) {
                var mapFields = value.fields();
                while (mapFields.hasNext()) {
                    var mapEntry = mapFields.next();
                    String langKey = mapEntry.getKey();
                    if (!langKey.startsWith("@")) {
                        IriSyntax.requireValidLanguageTag(langKey, "JSON-LD language map key");
                    }
                    validateJsonLdNodeLanguages(mapEntry.getValue(), activeLangMaps, activeLangAliases);
                }
                continue;
            }
            validateJsonLdNodeLanguages(value, activeLangMaps, activeLangAliases);
        }
    }

    private static void inspectJsonLdContextLanguages(JsonNode ctx, Set<String> langMapTerms, Set<String> langAliases) {
        if (ctx == null || ctx.isNull()) return;
        if (ctx.isArray()) {
            for (JsonNode item : ctx) {
                inspectJsonLdContextLanguages(item, langMapTerms, langAliases);
            }
            return;
        }
        if (!ctx.isObject()) return;
        var fields = ctx.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            String key = field.getKey();
            JsonNode value = field.getValue();
            if ("@language".equals(key)) {
                if (value != null && !value.isNull()) {
                    if (!value.isTextual()) {
                        throw new ChangeSetRejectedException("JSON-LD @language must be a string BCP-47 language tag");
                    }
                    IriSyntax.requireValidLanguageTag(value.textValue(), "JSON-LD @language");
                }
                continue;
            }
            if (key.startsWith("@")) continue;
            if (value == null || value.isNull()) {
                langMapTerms.remove(key);
                langAliases.remove(key);
                continue;
            }
            if (value.isTextual()) {
                if ("@language".equals(value.textValue())) {
                    langAliases.add(key);
                } else {
                    langAliases.remove(key);
                }
                langMapTerms.remove(key);
                continue;
            }
            if (value.isObject()) {
                if (hasLanguageContainer(value.get("@container"))) {
                    langMapTerms.add(key);
                } else {
                    langMapTerms.remove(key);
                }
                JsonNode termLang = value.get("@language");
                if (termLang != null && !termLang.isNull()) {
                    if (!termLang.isTextual()) {
                        throw new ChangeSetRejectedException("JSON-LD @language must be a string BCP-47 language tag");
                    }
                    IriSyntax.requireValidLanguageTag(termLang.textValue(), "JSON-LD @language");
                }
                JsonNode scopedCtx = value.get("@context");
                if (scopedCtx != null && !scopedCtx.isNull()) {
                    inspectJsonLdContextLanguages(scopedCtx, new HashSet<>(langMapTerms), new HashSet<>(langAliases));
                }
            }
        }
    }

    private static boolean hasLanguageContainer(JsonNode container) {
        if (container == null || container.isNull()) return false;
        if (container.isTextual()) return "@language".equals(container.textValue());
        if (container.isArray()) {
            for (JsonNode item : container) {
                if (item.isTextual() && "@language".equals(item.textValue())) return true;
            }
        }
        return false;
    }

    public static void validateModelIris(Model model) {
        model.listStatements().forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) {
                IriSyntax.requireValidAbsoluteIri(st.getSubject().getURI(), "RDF subject IRI");
            }
            IriSyntax.requireValidAbsoluteIri(st.getPredicate().getURI(), "RDF predicate IRI");
            if (st.getObject().isURIResource()) {
                IriSyntax.requireValidAbsoluteIri(st.getObject().asResource().getURI(), "RDF object IRI");
            } else if (st.getObject().isLiteral()) {
                var lit = st.getObject().asLiteral();
                String lang = lit.getLanguage();
                if (lang != null && !lang.isEmpty()) {
                    IriSyntax.requireValidLanguageTag(lang, "RDF literal language tag");
                }
                if (lit.getDatatypeURI() != null) {
                    IriSyntax.requireValidAbsoluteIri(lit.getDatatypeURI(), "RDF literal datatype IRI");
                    if (org.apache.jena.vocabulary.XSD.dateTimeStamp.getURI().equals(lit.getDatatypeURI())
                        && !io.ontogate.ontology.validation.OwlDatatypeSemantics.isValidDateTimeStampLexical(lit.getLexicalForm())) {
                        throw new ChangeSetRejectedException(
                            "Ill-typed xsd:dateTimeStamp literal (explicit timezone required): " + lit.getLexicalForm()
                        );
                    }
                }
            }
        });
    }

    public static ImportedGraphs splitImportedGraphs(Model imported) {
        Model ontology = ProjectService.copy(imported);
        Model shapes = ModelFactory.createDefaultModel();
        Set<Resource> shapeRoots = new HashSet<>();
        Set<Resource> dualOwlEntities = new HashSet<>();

        for (Statement statement : imported.listStatements().toList()) {
            Resource subj = statement.getSubject();
            String predicate = statement.getPredicate().getURI();
            if (predicate != null && predicate.startsWith(SHACL_NS)) {
                shapeRoots.add(subj);
            }
            if (statement.getObject().isURIResource()
                && statement.getObject().asResource().getURI().startsWith(SHACL_NS)) {
                shapeRoots.add(subj);
            }
            if (org.apache.jena.vocabulary.RDF.type.equals(statement.getPredicate())
                && statement.getObject().isURIResource()
                && OWL_RDFS_ENTITY_TYPES.contains(statement.getObject().asResource().getURI())) {
                dualOwlEntities.add(subj);
            }
            if (predicate != null && OWL_RDFS_AXIOM_PREDICATES.contains(predicate)) {
                dualOwlEntities.add(subj);
            }
        }
        if (shapeRoots.isEmpty()) {
            return new ImportedGraphs(ontology, shapes);
        }

        // Pure shape resources (no OWL/RDFS entity typing or TBox axioms) move completely;
        // dual-typed W3C SHACL §2.1.3.1 Implicit Class Targets (e.g. ex:Person a owl:Class, sh:NodeShape)
        // move ONLY their sh:* statements (+ rdf:type sh:*) to shapes while retaining all OWL/RDFS TBox
        // axioms in ontology AND copying class declarations into shapes so Jena implicit class targeting fires!
        Set<Resource> pureShapeSubgraph = new HashSet<>();
        for (Resource root : shapeRoots) {
            if (!dualOwlEntities.contains(root)) {
                pureShapeSubgraph.add(root);
            }
        }
        Set<Resource> mirroredListCarriers = new HashSet<>();
        for (Statement st : imported.listStatements().toList()) {
            if (!shapeRoots.contains(st.getSubject())) continue;
            boolean isShaclStmt = isShaclStatement(st);
            if (!(pureShapeSubgraph.contains(st.getSubject()) || isShaclStmt)) continue;
            if (!st.getObject().isResource()) continue;
            Resource objRes = st.getObject().asResource();
            if (objRes.isAnon()) {
                if (!dualOwlEntities.contains(objRes)) {
                    pureShapeSubgraph.add(objRes);
                }
            } else if (isRdfListCarrier(imported, objRes)) {
                if (!dualOwlEntities.contains(objRes)) {
                    pureShapeSubgraph.add(objRes);
                } else {
                    mirroredListCarriers.add(objRes);
                }
            }
        }
        boolean expanded;
        do {
            expanded = false;
            for (Statement statement : imported.listStatements().toList()) {
                boolean fromPure = pureShapeSubgraph.contains(statement.getSubject());
                boolean fromMirrored = mirroredListCarriers.contains(statement.getSubject())
                    && (org.apache.jena.vocabulary.RDF.first.equals(statement.getPredicate())
                        || org.apache.jena.vocabulary.RDF.rest.equals(statement.getPredicate()));
                if (!fromPure && !fromMirrored) continue;
                if (!statement.getObject().isResource()) continue;
                Resource objRes = statement.getObject().asResource();
                if (objRes.isAnon()) {
                    if (!dualOwlEntities.contains(objRes)) {
                        expanded |= pureShapeSubgraph.add(objRes);
                    }
                } else if (isRdfListCarrier(imported, objRes)) {
                    if (!dualOwlEntities.contains(objRes)) {
                        expanded |= pureShapeSubgraph.add(objRes);
                    } else {
                        expanded |= mirroredListCarriers.add(objRes);
                    }
                }
            }
        } while (expanded);

        for (Statement statement : imported.listStatements().toList()) {
            Resource subj = statement.getSubject();
            if (pureShapeSubgraph.contains(subj)) {
                shapes.add(statement);
                ontology.remove(statement);
            } else if (mirroredListCarriers.contains(subj)
                && (org.apache.jena.vocabulary.RDF.first.equals(statement.getPredicate())
                    || org.apache.jena.vocabulary.RDF.rest.equals(statement.getPredicate()))) {
                shapes.add(statement);
            } else if (shapeRoots.contains(subj)) {
                if (isShaclStatement(statement)) {
                    shapes.add(statement);
                    ontology.remove(statement);
                } else if (org.apache.jena.vocabulary.RDF.type.equals(statement.getPredicate())
                    && (org.apache.jena.vocabulary.OWL2.Class.equals(statement.getObject())
                        || org.apache.jena.vocabulary.RDFS.Class.equals(statement.getObject()))) {
                    // Keep in ontology AND mirror into shapes so W3C SHACL §2.1.3.1 implicit class targeting fires
                    shapes.add(statement);
                    if (org.apache.jena.vocabulary.OWL2.Class.equals(statement.getObject())) {
                        shapes.add(subj, org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.RDFS.Class);
                    }
                    if (org.apache.jena.vocabulary.RDFS.Class.equals(statement.getObject())
                        && imported.contains(subj, org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.OWL2.Class)) {
                        ontology.remove(statement);
                    }
                }
            }
        }
        return new ImportedGraphs(ontology, shapes);
    }

    private static boolean isRdfListCarrier(Model model, Resource resource) {
        if (model == null || resource == null || org.apache.jena.vocabulary.RDF.nil.equals(resource)) {
            return false;
        }
        return model.contains(resource, org.apache.jena.vocabulary.RDF.first, (RDFNode) null)
            || model.contains(resource, org.apache.jena.vocabulary.RDF.rest, (RDFNode) null);
    }

    private static boolean isShaclStatement(Statement statement) {
        String pred = statement.getPredicate().getURI();
        if (pred != null && pred.startsWith(SHACL_NS)) return true;
        return org.apache.jena.vocabulary.RDF.type.equals(statement.getPredicate())
            && statement.getObject().isURIResource()
            && statement.getObject().asResource().getURI().startsWith(SHACL_NS);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new ChangeSetRejectedException(message);
    }

    public record ImportResult(
        String revision,
        long parsedStatementCount,
        long addedStatementCount,
        long ontologyStatementCount,
        long shapeStatementCount,
        long conflictCount,
        String conflictPolicy
    ) {}

    public record ImportConflict(String subject, String predicate, List<String> currentValues, List<String> incomingValues) {}
    public record ImportPreflight(
        boolean valid,
        long parsedStatementCount,
        long ontologyStatementCount,
        long shapeStatementCount,
        long newStatementCount,
        long duplicateStatementCount,
        long conflictCount,
        List<ImportConflict> conflicts,
        Map<String, String> importedNamespaces,
        String error,
        Integer line,
        Integer column
    ) {}
    private record StatementKey(String subject, String predicate) {
        static StatementKey from(Statement statement) {
            return new StatementKey(statement.getSubject().toString(), statement.getPredicate().getURI());
        }
    }
    private enum ImportConflictPolicy {
        MERGE,
        KEEP_CURRENT,
        USE_INCOMING;

        static ImportConflictPolicy parse(String value) {
            if (value == null || value.isBlank()) return MERGE;
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException error) {
                throw new ChangeSetRejectedException("Unsupported import conflict policy: " + value);
            }
        }
    }
    public record ImportedGraphs(Model ontology, Model shapes) {}
}
