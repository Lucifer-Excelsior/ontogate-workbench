// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

import static io.ontogate.ontology.collaboration.OntologyCollaborationModels.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.shacl.vocabulary.SHACLM;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.changes.ChangeSetRequest;
import io.ontogate.ontology.changes.ChangeSetService;
import io.ontogate.ontology.governance.ReviewService;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.quality.QualityGovernanceService;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import io.ontogate.ontology.validation.ValidationService;

@Service
public class OntologyCollaborationV2Service {
    private static final Logger LOG = LoggerFactory.getLogger(OntologyCollaborationV2Service.class);
    private static final Set<String> COMPONENTS = Set.of("TERM", "ANNOTATIONS", "AXIOMS", "SHAPES");
    private static final Set<String> ENTITY_TYPES = Set.of(
        OWL2.Class.getURI(), OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(),
        OWL2.AnnotationProperty.getURI(), OWL2.NamedIndividual.getURI()
    );
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectService projects;
    private final ProjectAccessService access;
    private final ChangeSetService changes;
    private final ValidationService validation;
    private final QualityGovernanceService quality;
    private final AuditService audit;
    private final TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public OntologyCollaborationV2Service(JdbcTemplate jdbc, ObjectMapper json, ProjectService projects,
                                          ProjectAccessService access, ChangeSetService changes,
                                          ValidationService validation, QualityGovernanceService quality,
                                          AuditService audit, PlatformTransactionManager txManager) {
        this.jdbc = jdbc; this.json = json; this.projects = projects; this.access = access;
        this.changes = changes; this.validation = validation; this.quality = quality; this.audit = audit;
        this.txTemplate = txManager == null ? null : new TransactionTemplate(txManager);
    }

    public OntologyCollaborationV2Service(JdbcTemplate jdbc, ObjectMapper json, ProjectService projects,
                                          ProjectAccessService access, ChangeSetService changes,
                                          ValidationService validation, QualityGovernanceService quality,
                                          AuditService audit) {
        this(jdbc, json, projects, access, changes, validation, quality, audit, null);
    }

    public OntologyCollaborationV2Service(JdbcTemplate jdbc, ObjectMapper json, ProjectService projects,
                                          ProjectAccessService access, ChangeSetService changes,
                                          ValidationService validation, AuditService audit) {
        this(jdbc, json, projects, access, changes, validation, null, audit, null);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    @Transactional
    public EditLease acquireLease(String projectId, EditLeaseInput input, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        projects.lockAndGet(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        requireIri(input.termIri(), "termIri");
        String component = blank(input.component()) ? "TERM" : input.component().trim().toUpperCase();
        if (!COMPONENTS.contains(component)) throw problem(422, "component must be TERM, ANNOTATIONS, AXIOMS or SHAPES");
        String expected = expectedRevision(projectId, input.branchId());
        if (!expected.equals(input.expectedRevision())) throw problem(409, "Expected revision is stale; refresh before acquiring a lease");
        String branchId = blank(input.branchId()) ? null : input.branchId().trim();
        expireLeases(projectId);
        List<EditLease> occupied = activeLeaseRows(projectId, branchId, input.termIri().trim(), component, actor.id());
        for (EditLease existing : occupied) {
            if (!existing.ownerId().equals(actor.id())) {
                throw problem(409, "Term is being edited by " + existing.ownerName() + " until " + existing.expiresAt());
            }
        }
        for (EditLease existing : occupied) {
            if (existing.ownerId().equals(actor.id())
                && existing.component().equals(component)
                && Objects.equals(existing.branchId(), branchId)) {
                return renewLease(existing.id(), input.ttlSeconds(), actor);
            }
        }
        int ttl = ttl(input.ttlSeconds()); Instant now = Instant.now(); Instant expires = now.plus(ttl, ChronoUnit.SECONDS);
        String id = id("edit-lease");
        jdbc.update("INSERT INTO ontology_edit_leases (id,project_id,branch_id,term_iri,component,expected_revision,owner_id,owner_name,status,acquired_at,expires_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            id, projectId, branchId, input.termIri().trim(), component, expected,
            actor.id(), actor.displayName(), "ACTIVE", at(now), at(expires), at(now));
        audit.record(projectId, "ontology.edit-lease.acquired", actor.id(), id, expected, "Acquired " + component + " lease for " + input.termIri().trim());
        return lease(id, actor.id());
    }

    @Transactional
    public EditLease renewLease(String leaseId, Integer ttlSeconds, Actor actor) {
        EditLease lease = lease(leaseId, actor.id());
        access.requireRole(lease.projectId(), actor, ProjectRole.MODELER);
        projects.lockAndGet(lease.projectId());
        access.requireRole(lease.projectId(), actor, ProjectRole.MODELER);
        lease = lease(leaseId, actor.id());
        if (!lease.ownerId().equals(actor.id())) throw problem(403, "Only the lease owner can renew it");
        Instant now = Instant.now();
        if (!"ACTIVE".equals(lease.status()) || !lease.expiresAt().isAfter(now)) throw problem(409, "Lease has expired or been released");
        Instant expires = now.plus(ttl(ttlSeconds), ChronoUnit.SECONDS);
        int updated = jdbc.update(
            "UPDATE ontology_edit_leases SET expires_at=?,updated_at=? WHERE id=? AND status='ACTIVE' AND expires_at>?",
            at(expires), at(now), leaseId, at(now)
        );
        if (updated != 1) throw problem(409, "Lease has expired or been released");
        return lease(leaseId, actor.id());
    }

    @Transactional
    public EditLease releaseLease(String leaseId, Actor actor) {
        EditLease lease = lease(leaseId, actor.id());
        access.requireRole(lease.projectId(), actor, ProjectRole.MODELER);
        projects.lockAndGet(lease.projectId());
        access.requireRole(lease.projectId(), actor, ProjectRole.MODELER);
        lease = lease(leaseId, actor.id());
        boolean isProjectOwner = access.roles(lease.projectId(), actor.id()).contains(ProjectRole.OWNER);
        if (!lease.ownerId().equals(actor.id()) && !isProjectOwner) {
            throw problem(403, "Only the lease owner or a project owner can release it");
        }
        Instant now = Instant.now();
        int updated = jdbc.update(
            "UPDATE ontology_edit_leases SET status='RELEASED',released_at=?,updated_at=? WHERE id=? AND status='ACTIVE'",
            at(now), at(now), leaseId
        );
        if (updated != 1) throw problem(409, "Lease is no longer active");
        audit.record(lease.projectId(), "ontology.edit-lease.released", actor.id(), leaseId, lease.expectedRevision(), "Released edit lease");
        return lease(leaseId, actor.id());
    }

    public List<EditLease> leases(String projectId, Actor actor) {
        access.requireMember(projectId, actor); expireLeases(projectId);
        return jdbc.query("SELECT * FROM ontology_edit_leases WHERE project_id=? AND status='ACTIVE' ORDER BY expires_at", (rs,n) -> mapLease(rs, actor.id()), projectId);
    }

    public OntologyModuleRelease publishModule(String projectId, String moduleId, ModuleReleaseInput input, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.PUBLISHER);
        if (input == null || blank(input.version()) || !VERSION.matcher(input.version().trim()).matches()) throw problem(422, "version must use semantic versioning, for example 1.0.0");
        ModuleRow module = module(moduleId);
        if (!projectId.equals(module.projectId())) throw problem(404, "Ontology module not found in project");
        ProjectState state = projects.get(projectId);
        Model packaged = moduleModel(state.ontology(), state.shapes(), module);
        if (packaged.isEmpty()) throw problem(422, "Module namespace contains no publishable statements");
        if ("STANDARD".equalsIgnoreCase(projects.governanceTier(projectId))) {
            requireStandardModuleApproval(projectId, moduleId, state.revision(), packaged);
        }
        // Run quality gate in its own short committed transaction first (no nested JDBC connections!)
        if (quality != null) {
            var report = quality.runGate(projectId, state, actor.id());
            if (!"PASSED".equals(report.status())) {
                throw problem(422, "Module release blocked by quality policy v" + report.policyVersion() + " (" + report.blockerCount() + " blocker(s))");
            }
        } else {
            var vr = validation.validate(state);
            if (!"passed".equals(vr.status())) {
                throw problem(422, "Module release blocked by OWL/SHACL validation");
            }
        }
        try {
            OntologyImportService.verifyPropertyCharacteristics(state.ontology(), "Module release blocked: ");
        } catch (ChangeSetRejectedException ex) {
            throw problem(422, ex.getMessage());
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream(); RDFDataMgr.write(output, packaged, Lang.TURTLE);
        String turtle = output.toString(StandardCharsets.UTF_8); String contentHash = digest(turtle);
        List<String> imports = packaged.listObjectsOfProperty(OWL2.imports).toList().stream().filter(RDFNode::isURIResource)
            .map(node -> node.asResource().getURI()).distinct().sorted().toList();
        ModulePackageManifest manifest = new ModulePackageManifest("ontogate-module/1.0", module.moduleKey(), module.name(), input.version().trim(),
            module.ontologyIri(), module.namespaceIri(), imports, state.revision(), (int) packaged.size(), contentHash, text(input.releaseNote()));
        String manifestJson = write(manifest); String packageHash = digest(manifestJson + "\n" + turtle);
        String id = id("module-release"); Instant now = Instant.now();
        java.util.function.Supplier<OntologyModuleRelease> persist = () -> {
            ProjectState latest = projects.lockAndGet(projectId);
            access.requireRole(projectId, actor, ProjectRole.PUBLISHER);
            if (!latest.revision().equals(state.revision())) {
                throw problem(409, "Project revision changed during module release validation; retry publish");
            }
            try {
                jdbc.update("INSERT INTO ontology_module_releases (id,project_id,module_id,version,source_revision,status,manifest_json,ontology_turtle,package_sha256,statement_count,published_by,published_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    id, projectId, moduleId, input.version().trim(), state.revision(), "PUBLISHED", manifestJson, turtle, packageHash, packaged.size(), actor.id(), at(now));
            } catch (DuplicateKeyException error) { throw problem(409, "This module version already exists"); }
            audit.record(projectId, "ontology.module-package.published", actor.id(), id, state.revision(), "Published module " + module.name() + " " + input.version().trim());
            return release(id);
        };
        return txTemplate == null ? persist.get() : txTemplate.execute(status -> persist.get());
    }

    private void requireStandardModuleApproval(String projectId, String moduleId, String revision, Model packaged) {
        Integer approvedReviews = jdbc.queryForObject(
            "SELECT COUNT(*) FROM reviews WHERE project_id=? AND revision=? AND status='APPROVED'",
            Integer.class, projectId, revision
        );
        if (approvedReviews != null && approvedReviews > 0) {
            return;
        }
        Set<String> moduleEntities = new HashSet<>();
        boolean[] hasAnonymousRootAxiom = {false};
        packaged.listSubjects().forEachRemaining(subj -> {
            if (subj.isURIResource()) {
                moduleEntities.add(subj.getURI());
            } else if (subj.isAnon() && !packaged.contains(null, null, subj)) {
                hasAnonymousRootAxiom[0] = true;
            }
        });
        if (moduleEntities.isEmpty() || hasAnonymousRootAxiom[0]) {
            throw problem(422, "STANDARD governance tier requires an approved project-level review for current revision before publishing a module release containing anonymous root axioms or no named terms");
        }
        Set<String> coveredTerms = new HashSet<>();
        int independentBatchCount = jdbc.query(
            "SELECT created_by, submitted_by, reviewed_by, terms_json FROM ontology_term_review_batches WHERE project_id=? AND module_id=? AND revision=? AND status='APPROVED'",
            (rs, n) -> {
                String reviewer = rs.getString("reviewed_by");
                String createdBy = rs.getString("created_by");
                String submittedBy = rs.getString("submitted_by");
                if (reviewer == null || reviewer.isBlank()
                    || reviewer.equals(createdBy)
                    || reviewer.equals(submittedBy)
                    || ReviewService.hasAuthoredLineage(jdbc, projectId, revision, reviewer)) {
                    return 0;
                }
                List<TermSnapshot> terms = readList(rs.getString("terms_json"), new TypeReference<List<TermSnapshot>>() {});
                for (TermSnapshot term : terms) {
                    if (term != null && term.iri() != null) coveredTerms.add(term.iri());
                }
                return 1;
            },
            projectId, moduleId, revision
        ).stream().mapToInt(Integer::intValue).sum();
        if (independentBatchCount == 0 || !coveredTerms.containsAll(moduleEntities)) {
            throw problem(422, "STANDARD governance tier requires an approved review or independently approved module term-review batch covering all module entities for current revision before publishing a module release");
        }
    }

    public List<OntologyModuleRelease> releases(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query(
            "SELECT id, project_id, module_id, version, source_revision, status, manifest_json, package_sha256, statement_count, published_by, published_at " +
            "FROM ontology_module_releases WHERE project_id=? ORDER BY published_at DESC",
            this::mapRelease, projectId
        );
    }

    public static void verifyNoConflictingEditLeases(
        JdbcTemplate jdbc, String projectId, String branchId, List<JsonNode> operations, String actorId
    ) {
        if (jdbc == null || projectId == null || actorId == null || actorId.isBlank()
            || operations == null || operations.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        List<ActiveForeignLease> foreignLeases;
        if (branchId == null || branchId.isBlank()) {
            foreignLeases = jdbc.query(
                "SELECT l.term_iri, l.component, l.owner_id, l.owner_name, l.expires_at " +
                "FROM ontology_edit_leases l LEFT JOIN ontology_branches b ON b.id = l.branch_id " +
                "WHERE l.project_id=? AND (l.branch_id IS NULL OR b.status='OPEN') AND l.status='ACTIVE' AND l.expires_at>? AND l.owner_id<>? " +
                "AND EXISTS (SELECT 1 FROM project_members pm WHERE pm.project_id = l.project_id AND pm.actor_id = l.owner_id)",
                (rs, n) -> new ActiveForeignLease(
                    rs.getString("term_iri"), rs.getString("component"), rs.getString("owner_id"),
                    rs.getString("owner_name"), instant(rs, "expires_at")
                ),
                projectId, at(now), actorId
            );
        } else {
            foreignLeases = jdbc.query(
                "SELECT l.term_iri, l.component, l.owner_id, l.owner_name, l.expires_at FROM ontology_edit_leases l " +
                "WHERE l.project_id=? AND (l.branch_id=? OR l.branch_id IS NULL) AND l.status='ACTIVE' AND l.expires_at>? AND l.owner_id<>? " +
                "AND EXISTS (SELECT 1 FROM project_members pm WHERE pm.project_id = l.project_id AND pm.actor_id = l.owner_id)",
                (rs, n) -> new ActiveForeignLease(
                    rs.getString("term_iri"), rs.getString("component"), rs.getString("owner_id"),
                    rs.getString("owner_name"), instant(rs, "expires_at")
                ),
                projectId, branchId, at(now), actorId
            );
        }
        if (foreignLeases.isEmpty()) return;

        Map<String, Set<String>> touched = new LinkedHashMap<>();
        for (JsonNode op : operations) {
            if (op == null || !op.isObject()) continue;
            String kind = op.path("op").asText("");
            switch (kind) {
                case "createEntity", "deprecateEntity" -> recordTouch(touched, op.path("iri").asText(null), "TERM");
                case "moveClass" -> {
                    recordTouch(touched, op.path("iri").asText(null), "TERM");
                    recordTouch(touched, op.path("oldParentIri").asText(null), "AXIOMS");
                    recordTouch(touched, op.path("newParentIri").asText(null), "AXIOMS");
                }
                case "renameIri", "copyEntity" -> {
                    recordTouch(touched, op.path("iri").asText(null), "TERM");
                    recordTouch(touched, op.path("newIri").asText(null), "TERM");
                }
                case "mergeEntity" -> {
                    recordTouch(touched, op.path("iri").asText(null), "TERM");
                    recordTouch(touched, op.path("targetIri").asText(null), "TERM");
                }
                case "setAnnotation", "removeAnnotation" -> recordTouch(touched, op.path("iri").asText(null), "ANNOTATIONS");
                case "addShape" -> {
                    JsonNode shape = op.path("shape");
                    recordTouch(touched, shape.path("id").asText(null), "SHAPES");
                    recordTouch(touched, shape.path("targetClass").asText(null), "SHAPES");
                }
                case "removeShape" -> {
                    recordTouch(touched, op.path("targetId").asText(null), "SHAPES");
                    recordTouch(touched, op.path("shapeIri").asText(null), "SHAPES");
                    recordTouch(touched, op.path("shape").path("id").asText(null), "SHAPES");
                }
                case "addAxiom", "removeAxiom" -> {
                    JsonNode ax = op.path("axiom");
                    for (String field : List.of(
                        "subClass", "superClass", "classIri", "equivalentClass", "disjointClass",
                        "property", "subProperty", "superProperty", "inverseProperty",
                        "domain", "range", "individual", "subject", "object"
                    )) {
                        if (ax.hasNonNull(field)) {
                            JsonNode fn = ax.get(field);
                            if (fn.isTextual()) recordTouch(touched, fn.asText(), "AXIOMS");
                            else if (fn.isObject() && fn.hasNonNull("iri")) recordTouch(touched, fn.get("iri").asText(), "AXIOMS");
                        }
                    }
                    for (String arrField : List.of("classes", "properties", "individuals")) {
                        if (ax.has(arrField) && ax.get(arrField).isArray()) {
                            for (JsonNode item : ax.get(arrField)) {
                                if (item.isTextual()) recordTouch(touched, item.asText(), "AXIOMS");
                            }
                        }
                    }
                }
                case "importRdfModule" -> {
                    String ttl = op.path("turtle").asText("");
                    if (!ttl.isBlank()) {
                        try {
                            Model raw = ModelFactory.createDefaultModel();
                            RDFDataMgr.read(raw, new java.io.ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)), Lang.TURTLE);
                            var split = io.ontogate.ontology.project.OntologyImportService.splitImportedGraphs(raw);
                            split.ontology().listStatements().forEachRemaining(st -> {
                                boolean isAnnot = isAnnotationPredicate(split.ontology(), st.getPredicate());
                                if (st.getSubject().isURIResource()) {
                                    recordTouch(touched, st.getSubject().getURI(), isAnnot ? "ANNOTATIONS" : "AXIOMS");
                                    if (RDF.type.equals(st.getPredicate())) {
                                        recordTouch(touched, st.getSubject().getURI(), "TERM");
                                    }
                                }
                                if (st.getPredicate() != null && st.getPredicate().isURIResource()) {
                                    recordTouch(touched, st.getPredicate().getURI(), isAnnot ? "ANNOTATIONS" : "AXIOMS");
                                }
                                if (st.getObject().isURIResource()) {
                                    recordTouch(touched, st.getObject().asResource().getURI(), "AXIOMS");
                                }
                            });
                            split.shapes().listStatements().forEachRemaining(st -> {
                                if (st.getSubject().isURIResource()) {
                                    recordTouch(touched, st.getSubject().getURI(), "SHAPES");
                                }
                                if (st.getObject().isURIResource()) {
                                    recordTouch(touched, st.getObject().asResource().getURI(), "SHAPES");
                                }
                            });
                        } catch (RuntimeException ex) {
                            LOG.debug("Deferring malformed importRdfModule syntax check to ChangeSetService: {}", ex.getMessage());
                        }
                    }
                }
                default -> { }
            }
        }
        for (ActiveForeignLease lease : foreignLeases) {
            Set<String> comps = touched.get(lease.termIri());
            if (comps == null) continue;
            if ("TERM".equals(lease.component()) || comps.contains("TERM") || comps.contains(lease.component())) {
                throw problem(409, "Term " + lease.termIri() + " (" + lease.component() + ") is locked by an active edit lease owned by "
                    + lease.ownerName() + " until " + lease.expiresAt());
            }
        }
    }

    public static void verifyNoConflictingGraphEditLeases(
        JdbcTemplate jdbc, String projectId, ProjectState before, ProjectState after, String actorId
    ) {
        verifyNoConflictingGraphEditLeases(jdbc, projectId, null, before, after, actorId);
    }

    public static void verifyNoConflictingGraphEditLeases(
        JdbcTemplate jdbc, String projectId, String branchId, ProjectState before, ProjectState after, String actorId
    ) {
        if (jdbc == null || projectId == null || actorId == null || actorId.isBlank() || before == null || after == null) {
            return;
        }
        Instant now = Instant.now();
        List<ActiveForeignLease> foreignLeases;
        if (branchId == null || branchId.isBlank()) {
            foreignLeases = jdbc.query(
                "SELECT l.term_iri, l.component, l.owner_id, l.owner_name, l.expires_at " +
                "FROM ontology_edit_leases l LEFT JOIN ontology_branches b ON b.id = l.branch_id " +
                "WHERE l.project_id=? AND (l.branch_id IS NULL OR b.status='OPEN') AND l.status='ACTIVE' AND l.expires_at>? AND l.owner_id<>? " +
                "AND EXISTS (SELECT 1 FROM project_members pm WHERE pm.project_id = l.project_id AND pm.actor_id = l.owner_id)",
                (rs, n) -> new ActiveForeignLease(
                    rs.getString("term_iri"), rs.getString("component"), rs.getString("owner_id"),
                    rs.getString("owner_name"), instant(rs, "expires_at")
                ),
                projectId, at(now), actorId
            );
        } else {
            foreignLeases = jdbc.query(
                "SELECT l.term_iri, l.component, l.owner_id, l.owner_name, l.expires_at FROM ontology_edit_leases l " +
                "WHERE l.project_id=? AND (l.branch_id=? OR l.branch_id IS NULL) AND l.status='ACTIVE' AND l.expires_at>? AND l.owner_id<>? " +
                "AND EXISTS (SELECT 1 FROM project_members pm WHERE pm.project_id = l.project_id AND pm.actor_id = l.owner_id)",
                (rs, n) -> new ActiveForeignLease(
                    rs.getString("term_iri"), rs.getString("component"), rs.getString("owner_id"),
                    rs.getString("owner_name"), instant(rs, "expires_at")
                ),
                projectId, branchId, at(now), actorId
            );
        }
        if (foreignLeases.isEmpty()) return;

        Model bOnt = RdfCanonicalizer.canonicalizeModel(before.ontology());
        Model aOnt = RdfCanonicalizer.canonicalizeModel(after.ontology());
        Model bShapes = RdfCanonicalizer.canonicalizeModel(before.shapes());
        Model aShapes = RdfCanonicalizer.canonicalizeModel(after.shapes());

        Map<String, Set<String>> touched = new LinkedHashMap<>();
        Model ontDelta = aOnt.difference(bOnt).add(bOnt.difference(aOnt));
        ontDelta.listStatements().forEachRemaining(st -> {
            boolean isAnnot = isAnnotationPredicate(bOnt, st.getPredicate())
                || isAnnotationPredicate(aOnt, st.getPredicate());
            if (st.getSubject().isURIResource()) {
                recordTouch(touched, st.getSubject().getURI(), isAnnot ? "ANNOTATIONS" : "AXIOMS");
                if (RDF.type.equals(st.getPredicate())) {
                    recordTouch(touched, st.getSubject().getURI(), "TERM");
                }
            }
            if (st.getPredicate() != null && st.getPredicate().isURIResource()) {
                recordTouch(touched, st.getPredicate().getURI(), isAnnot ? "ANNOTATIONS" : "AXIOMS");
            }
            if (st.getObject().isURIResource()) {
                recordTouch(touched, st.getObject().asResource().getURI(), "AXIOMS");
            }
        });
        Model shapeDelta = aShapes.difference(bShapes).add(bShapes.difference(aShapes));
        Set<Resource> touchedShapeNodes = new HashSet<>();
        shapeDelta.listStatements().forEachRemaining(st -> {
            touchedShapeNodes.add(st.getSubject());
            if (st.getSubject().isURIResource()) recordTouch(touched, st.getSubject().getURI(), "SHAPES");
            if (st.getObject().isURIResource()) recordTouch(touched, st.getObject().asResource().getURI(), "SHAPES");
        });
        for (Model shapeModel : List.of(bShapes, aShapes)) {
            recordShapeTargetTouches(shapeModel, touchedShapeNodes, touched);
        }

        for (ActiveForeignLease lease : foreignLeases) {
            Set<String> comps = touched.get(lease.termIri());
            if (comps == null) continue;
            if ("TERM".equals(lease.component()) || comps.contains("TERM") || comps.contains(lease.component())) {
                throw problem(409, "Term " + lease.termIri() + " (" + lease.component() + ") is locked by an active edit lease owned by "
                    + lease.ownerName() + " until " + lease.expiresAt());
            }
        }
    }

    private static boolean isAnnotationPredicate(Model model, org.apache.jena.rdf.model.Property predicate) {
        if (predicate == null || predicate.getURI() == null) return false;
        String uri = predicate.getURI();
        if (RDFS.label.getURI().equals(uri)
            || RDFS.comment.getURI().equals(uri)
            || RDFS.seeAlso.getURI().equals(uri)
            || RDFS.isDefinedBy.getURI().equals(uri)
            || OWL2.versionInfo.getURI().equals(uri)
            || OWL2.deprecated.getURI().equals(uri)
            || uri.startsWith("http://purl.org/dc/")
            || uri.startsWith("http://www.w3.org/2004/02/skos/core#")) {
            return true;
        }
        return model != null && model.contains(predicate, RDF.type, OWL2.AnnotationProperty);
    }

    private static void recordShapeTargetTouches(
        Model shapeModel, Set<Resource> touchedShapeNodes, Map<String, Set<String>> touched
    ) {
        if (shapeModel == null || shapeModel.isEmpty() || touchedShapeNodes.isEmpty()) return;
        Set<Resource> owningShapes = new HashSet<>(touchedShapeNodes);
        ArrayDeque<Resource> queue = new ArrayDeque<>(touchedShapeNodes);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            for (String predUri : SHACL_TRAVERSAL_PREDICATES) {
                shapeModel.listSubjectsWithProperty(shapeModel.createProperty(predUri), cur).forEachRemaining(parent -> {
                    if (owningShapes.add(parent)) queue.addLast(parent);
                });
            }
            if (cur.isURIResource()) {
                String uri = cur.getURI();
                int idx = uri.indexOf("/property/");
                if (idx > 0) {
                    Resource root = shapeModel.createResource(uri.substring(0, idx));
                    if (owningShapes.add(root)) queue.addLast(root);
                }
            }
        }
        for (Resource owner : owningShapes) {
            if (owner.isURIResource()) recordTouch(touched, owner.getURI(), "SHAPES");
            for (var targetPred : List.of(SHACLM.targetClass, SHACLM.targetNode, SHACLM.targetSubjectsOf, SHACLM.targetObjectsOf)) {
                shapeModel.listObjectsOfProperty(owner, targetPred).forEachRemaining(obj -> {
                    if (obj.isURIResource()) recordTouch(touched, obj.asResource().getURI(), "SHAPES");
                });
            }
        }
    }

    private static void recordTouch(Map<String, Set<String>> touched, String iri, String component) {
        if (iri == null || iri.isBlank()) return;
        touched.computeIfAbsent(iri.trim(), k -> new HashSet<>()).add(component);
    }

    private record ActiveForeignLease(String termIri, String component, String ownerId, String ownerName, Instant expiresAt) {}

    public ModulePackageDownload download(String releaseId, Actor actor) {
        OntologyModuleRelease release = release(releaseId); access.requireMember(release.projectId(), actor);
        String turtle = jdbc.queryForObject("SELECT ontology_turtle FROM ontology_module_releases WHERE id=?", String.class, releaseId);
        verifyPackage(release, turtle);
        return new ModulePackageDownload(release, "text/turtle", turtle);
    }

    public OntologyModuleInstallation install(String releaseId, String targetProjectId, ModuleInstallInput input, Actor actor) {
        access.requireRole(targetProjectId, actor, ProjectRole.MODELER);
        OntologyModuleRelease release = release(releaseId);
        access.requireMember(release.projectId(), actor);
        ProjectState current = projects.get(targetProjectId);
        if (input == null || !current.revision().equals(input.expectedRevision())) throw problem(409, "Target project revision is stale");
        String turtle = jdbc.queryForObject("SELECT ontology_turtle FROM ontology_module_releases WHERE id=?", String.class, releaseId);
        verifyPackage(release, turtle);
        var operation = JsonNodeFactory.instance.objectNode().put("op", "importRdfModule").put("turtle", turtle).put("packageSha256", release.packageSha256());
        var preflight = changes.preflight(targetProjectId, current.revision(), List.of(operation));
        List<String> errorConflicts = preflight.conflicts().stream()
            .filter(c -> "ERROR".equalsIgnoreCase(c.severity()))
            .map(c -> c.type() + " on " + c.subject()
                + (c.incomingValue() != null && !c.incomingValue().isBlank() ? " (" + c.incomingValue() + ")" : ""))
            .toList();
        if (!errorConflicts.isEmpty()) throw problem(422, "Module package introduces semantic conflicts: " + String.join("; ", errorConflicts));
        ProjectState candidate = changes.simulateRevision(targetProjectId, current.revision(), List.of(operation));
        Map<String, Set<String>> importEdges = installedImportEdges(targetProjectId);
        if (release.manifest() != null && !blank(release.manifest().ontologyIri()) && release.manifest().importedOntologyIris() != null) {
            for (String imp : release.manifest().importedOntologyIris()) {
                if (!blank(imp)) {
                    importEdges.computeIfAbsent(release.manifest().ontologyIri().trim(), k -> new LinkedHashSet<>()).add(imp.trim());
                }
            }
        }
        List<String> importCycles = findCircularOwlImports(candidate.ontology(), importEdges);
        if (!importCycles.isEmpty()) {
            throw problem(422, "Module installation blocked: " + String.join("; ", importCycles));
        }
        var result = validation.validate(candidate);
        if (!"passed".equals(result.status())) throw problem(422, "Module package would violate OWL/SHACL validation: " + String.join("; ", result.owlDiagnostics()));
        try {
            ChangeSetService.verifyPropertyCharacteristics(candidate.ontology(), "Module installation blocked: ");
        } catch (ChangeSetRejectedException ex) {
            throw problem(422, ex.getMessage());
        }
        List<ABoxTimelineService.CharacteristicOverlap> timelineViolations =
            ABoxTimelineService.verifyModelCharacteristicOverlaps(
                jdbc, targetProjectId, candidate.ontology(), Map.of(), List.of(), List.of()
            );
        if (!timelineViolations.isEmpty()) {
            throw problem(422, "Module installation blocked: " + timelineViolations.get(0).message());
        }
        var source = JsonNodeFactory.instance.objectNode().put("kind", "ontology_module_package").put("releaseId", releaseId).put("packageSha256", release.packageSha256());
        ChangeSetRequest changeSetRequest = new ChangeSetRequest(
            "0.1", id("changeset"), targetProjectId, current.revision(), source,
            Instant.now(), "Install ontology module " + release.manifest().moduleName() + " " + release.version(),
            List.of(operation)
        );
        return inTx(() -> {
            ProjectState installed = changes.apply(targetProjectId, changeSetRequest, actor.id(), true);
            String id = id("module-install");
            Instant now = Instant.now();
            jdbc.update("INSERT INTO ontology_module_installations (id,release_id,target_project_id,base_revision,result_revision,status,installed_by,installed_at) VALUES (?,?,?,?,?,?,?,?)",
                id, releaseId, targetProjectId, current.revision(), installed.revision(), "INSTALLED", actor.id(), at(now));
            audit.record(targetProjectId, "ontology.module-package.installed", actor.id(), id, installed.revision(), "Installed verified package " + release.packageSha256());
            return new OntologyModuleInstallation(id, releaseId, targetProjectId, current.revision(), installed.revision(), "INSTALLED", actor.id(), now);
        });
    }

    private Model moduleModel(Model source, Model shapes, ModuleRow module) {
        Model result = ModelFactory.createDefaultModel();
        Set<Resource> blanks = new HashSet<>();
        ArrayDeque<Resource> queue = new ArrayDeque<>();
        String ns = module.namespaceIri();
        String ontIri = module.ontologyIri();

        for (Statement statement : source.listStatements().toList()) {
            boolean selected = statement.getSubject().isURIResource()
                && (inModuleNamespace(statement.getSubject().getURI(), ns) || statement.getSubject().getURI().equals(ontIri));
            if (selected) {
                result.add(statement);
                if (statement.getObject().isAnon() && blanks.add(statement.getResource())) {
                    queue.add(statement.getResource());
                }
            }
        }
        // Include top-level blank-node-rooted TBox axioms (owl:AllDisjointClasses, left-hand GCIs) referencing module namespace
        for (Statement statement : source.listStatements().toList()) {
            Resource subj = statement.getSubject();
            if (!subj.isAnon() || blanks.contains(subj) || source.contains(null, null, subj)) continue;
            if (blankSubgraphTouchesNamespace(source, subj, ns)) {
                if (blanks.add(subj)) queue.add(subj);
            }
        }
        while (!queue.isEmpty()) {
            for (Statement statement : source.listStatements(queue.removeFirst(), null, (RDFNode) null).toList()) {
                result.add(statement);
                if (statement.getObject().isAnon() && blanks.add(statement.getResource())) {
                    queue.add(statement.getResource());
                }
            }
        }

        // Package SHACL shapes declared in or targeting the module namespace (including linked property & composite shapes across namespaces)
        if (shapes != null && !shapes.isEmpty()) {
            Set<Resource> visited = new HashSet<>();
            ArrayDeque<Resource> shapeQueue = new ArrayDeque<>();
            Set<Resource> selectedShapes = new HashSet<>();
            for (Statement st : shapes.listStatements().toList()) {
                Resource subj = st.getSubject();
                if (subj.isURIResource() && inModuleNamespace(subj.getURI(), ns)) {
                    selectedShapes.add(subj);
                } else if ((SHACLM.targetClass.equals(st.getPredicate())
                    || SHACLM.targetNode.equals(st.getPredicate())
                    || SHACLM.targetSubjectsOf.equals(st.getPredicate())
                    || SHACLM.targetObjectsOf.equals(st.getPredicate()))
                    && st.getObject().isURIResource()
                    && inModuleNamespace(st.getObject().asResource().getURI(), ns)) {
                    selectedShapes.add(subj);
                }
            }
            for (Resource shapeRoot : selectedShapes) {
                if (visited.add(shapeRoot)) {
                    shapeQueue.add(shapeRoot);
                }
            }
            while (!shapeQueue.isEmpty()) {
                for (Statement st : shapes.listStatements(shapeQueue.removeFirst(), null, (RDFNode) null).toList()) {
                    result.add(st);
                    RDFNode obj = st.getObject();
                    if (obj.isAnon()) {
                        Resource next = obj.asResource();
                        if (visited.add(next)) {
                            shapeQueue.add(next);
                        }
                    } else if (obj.isURIResource()
                        && SHACL_TRAVERSAL_PREDICATES.contains(st.getPredicate().getURI())) {
                        Resource next = obj.asResource();
                        if (!RDF.nil.equals(next) && visited.add(next)) {
                            shapeQueue.add(next);
                        }
                    }
                }
            }
            result.setNsPrefixes(shapes.getNsPrefixMap());
        }

        result.setNsPrefixes(source.getNsPrefixMap());
        return result;
    }

    private static boolean blankSubgraphTouchesNamespace(Model model, Resource rootBlank, String namespaceIri) {
        Set<Resource> visited = new HashSet<>();
        ArrayDeque<Resource> queue = new ArrayDeque<>();
        visited.add(rootBlank);
        queue.add(rootBlank);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            for (Statement st : model.listStatements(cur, null, (RDFNode) null).toList()) {
                RDFNode obj = st.getObject();
                if (obj.isURIResource()) {
                    String uri = obj.asResource().getURI();
                    if (!uri.startsWith(RDF.uri) && !uri.startsWith(RDFS.uri)
                        && !uri.startsWith(OWL2.NS) && !uri.startsWith(XSD.NS)
                        && inModuleNamespace(uri, namespaceIri)) {
                        return true;
                    }
                } else if (obj.isAnon() && visited.add(obj.asResource())) {
                    queue.add(obj.asResource());
                }
            }
        }
        return false;
    }

    private String expectedRevision(String projectId, String branchId) {
        if (blank(branchId)) return projects.get(projectId).revision();
        return jdbc.query("SELECT project_id,head_revision,status FROM ontology_branches WHERE id=?", (rs,n) -> {
            if (!projectId.equals(rs.getString(1))) throw problem(404, "Branch not found in project");
            if (!"OPEN".equals(rs.getString(3))) throw problem(422, "Branch is not open");
            return rs.getString(2);
        }, branchId).stream().findFirst().orElseThrow(() -> problem(404, "Branch not found"));
    }

    private static final String SHACL_NS_URI = "http://www.w3.org/ns/shacl#";
    private static final Set<String> SHACL_TRAVERSAL_PREDICATES = Set.of(
        SHACL_NS_URI + "property",
        SHACL_NS_URI + "node",
        SHACL_NS_URI + "not",
        SHACL_NS_URI + "or",
        SHACL_NS_URI + "and",
        SHACL_NS_URI + "xone",
        SHACL_NS_URI + "qualifiedValueShape",
        RDF.first.getURI(),
        RDF.rest.getURI()
    );

    private void expireLeases(String projectId) { jdbc.update("UPDATE ontology_edit_leases SET status='EXPIRED',updated_at=? WHERE project_id=? AND status='ACTIVE' AND expires_at<=?", at(Instant.now()), projectId, at(Instant.now())); }
    private List<EditLease> activeLeaseRows(String projectId, String branchId, String iri, String component, String requester) {
        if (blank(branchId)) {
            return jdbc.query(
                "SELECT l.* FROM ontology_edit_leases l LEFT JOIN ontology_branches b ON b.id = l.branch_id " +
                "WHERE l.project_id=? AND (l.branch_id IS NULL OR b.status='OPEN') AND l.term_iri=? " +
                "AND (l.component=? OR l.component='TERM' OR ?='TERM') AND l.status='ACTIVE' AND l.expires_at>? " +
                "AND EXISTS (SELECT 1 FROM project_members pm WHERE pm.project_id = l.project_id AND pm.actor_id = l.owner_id) " +
                "ORDER BY l.acquired_at",
                (rs,n) -> mapLease(rs, requester), projectId, iri, component, component, at(Instant.now())
            );
        }
        return jdbc.query(
            "SELECT l.* FROM ontology_edit_leases l WHERE l.project_id=? AND (l.branch_id=? OR l.branch_id IS NULL) AND l.term_iri=? " +
            "AND (l.component=? OR l.component='TERM' OR ?='TERM') AND l.status='ACTIVE' AND l.expires_at>? " +
            "AND EXISTS (SELECT 1 FROM project_members pm WHERE pm.project_id = l.project_id AND pm.actor_id = l.owner_id) " +
            "ORDER BY l.acquired_at",
            (rs,n) -> mapLease(rs, requester), projectId, branchId.trim(), iri, component, component, at(Instant.now())
        );
    }

    Map<String, Set<String>> installedImportEdges(String projectId) {
        Map<String, Set<String>> edges = new LinkedHashMap<>();
        jdbc.query(
            "SELECT r.manifest_json FROM ontology_module_installations i " +
            "JOIN ontology_module_releases r ON r.id = i.release_id " +
            "WHERE i.target_project_id = ? AND i.status = 'INSTALLED'",
            rs -> {
                try {
                    ModulePackageManifest manifest = read(rs.getString("manifest_json"), ModulePackageManifest.class);
                    if (manifest != null && !blank(manifest.ontologyIri()) && manifest.importedOntologyIris() != null) {
                        for (String imp : manifest.importedOntologyIris()) {
                            if (!blank(imp)) {
                                edges.computeIfAbsent(manifest.ontologyIri().trim(), k -> new LinkedHashSet<>()).add(imp.trim());
                            }
                        }
                    }
                } catch (RuntimeException error) {
                    LOG.warn("Ignoring malformed historical module manifest for project {}: {}", projectId, error.getMessage());
                }
            },
            projectId
        );
        return edges;
    }

    static List<String> findCircularOwlImports(Model ontology, Map<String, Set<String>> extraEdges) {
        return OntologyImportService.findCircularOwlImports(ontology, extraEdges);
    }
    private EditLease lease(String id, String requester) { return jdbc.query("SELECT * FROM ontology_edit_leases WHERE id=?", (rs,n) -> mapLease(rs, requester), id).stream().findFirst().orElseThrow(() -> problem(404, "Edit lease not found")); }
    private EditLease mapLease(ResultSet rs, String requester) throws SQLException {
        String owner = rs.getString("owner_id"); return new EditLease(rs.getString("id"), rs.getString("project_id"), rs.getString("branch_id"), rs.getString("term_iri"), rs.getString("component"), rs.getString("expected_revision"), owner, rs.getString("owner_name"), rs.getString("status"), instant(rs,"acquired_at"), instant(rs,"expires_at"), nullableInstant(rs,"released_at"), owner.equals(requester));
    }
    private OntologyModuleRelease release(String id) {
        return jdbc.query(
            "SELECT id, project_id, module_id, version, source_revision, status, manifest_json, package_sha256, statement_count, published_by, published_at " +
            "FROM ontology_module_releases WHERE id=?",
            this::mapRelease, id
        ).stream().findFirst().orElseThrow(() -> problem(404, "Module release not found"));
    }
    private OntologyModuleRelease mapRelease(ResultSet rs, int n) throws SQLException {
        return new OntologyModuleRelease(rs.getString("id"), rs.getString("project_id"), rs.getString("module_id"), rs.getString("version"), rs.getString("source_revision"), rs.getString("status"), read(rs.getString("manifest_json"), ModulePackageManifest.class), rs.getString("package_sha256"), rs.getInt("statement_count"), rs.getString("published_by"), instant(rs,"published_at"));
    }
    private ModuleRow module(String id) { return jdbc.query("SELECT project_id,module_key,name,ontology_iri,namespace_iri FROM ontology_modules WHERE id=?", (rs,n) -> new ModuleRow(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5)), id).stream().findFirst().orElseThrow(() -> problem(404, "Ontology module not found")); }
    private void verifyPackage(OntologyModuleRelease release, String turtle) { String actual = digest(write(release.manifest()) + "\n" + turtle); if (!release.packageSha256().equals(actual)) throw problem(409, "Module package integrity check failed"); }
    private int ttl(Integer value) { return value == null ? 300 : Math.max(60, Math.min(1800, value)); }
    private static String id(String prefix) { return "urn:" + prefix + ":" + UUID.randomUUID(); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static void requireIri(String value,String field) { if (blank(value) || !(value.startsWith("http://") || value.startsWith("https://") || value.startsWith("urn:"))) throw problem(422, field + " must be an absolute IRI"); }
    static boolean inModuleNamespace(String uri, String ns) {
        if (uri == null || ns == null || ns.isBlank()) return false;
        if (ns.endsWith("#") || ns.endsWith("/") || ns.endsWith(":")) {
            return uri.startsWith(ns);
        }
        return uri.equals(ns) || uri.startsWith(ns + "#") || uri.startsWith(ns + "/");
    }

    private <T> T readList(String value, TypeReference<T> type) {
        try { return json.readValue(value, type); } catch (Exception error) { throw new IllegalStateException(error); }
    }

    private String write(Object value) { try { return json.writeValueAsString(value); } catch (Exception error) { throw new IllegalStateException(error); } }
    private <T> T read(String value, Class<T> type) { try { return json.readValue(value, type); } catch (Exception error) { throw new IllegalStateException(error); } }
    private static String digest(String value) { try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch (Exception error) { throw new IllegalStateException(error); } }
    private static OffsetDateTime at(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet rs,String name) throws SQLException { return rs.getObject(name, OffsetDateTime.class).toInstant(); }
    private static Instant nullableInstant(ResultSet rs,String name) throws SQLException { OffsetDateTime value=rs.getObject(name,OffsetDateTime.class); return value==null?null:value.toInstant(); }
    private static OntologyCollaborationException problem(int status,String message) { return new OntologyCollaborationException(status,message); }
    private record ModuleRow(String projectId,String moduleKey,String name,String ontologyIri,String namespaceIri) {}
}
