// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

import static io.ontogate.ontology.collaboration.OntologyCollaborationModels.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StreamDocumentSource;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.profiles.OWL2DLProfile;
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
import io.ontogate.ontology.changes.OntologyDiffService;
import io.ontogate.ontology.changes.OntologyDiffService.SemanticDiff;
import io.ontogate.ontology.governance.ReviewService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import io.ontogate.ontology.validation.ValidationService;
import io.ontogate.ontology.validation.ValidationService.ValidationResult;

@Service
public class OntologyCollaborationService {
    private static final Logger LOG = LoggerFactory.getLogger(OntologyCollaborationService.class);
    private static final Set<String> ENTITY_TYPES = OntologyThreeWayMergeHelper.ENTITY_TYPES;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectService projects;
    private final ProjectAccessService access;
    private final ChangeSetService changes;
    private final OntologyDiffService diffs;
    private final ValidationService validation;
    private final AuditService audit;
    private final OntologyCollaborationV2Service v2;
    private final TransactionTemplate txTemplate;
    private final OntologyThreeWayMergeHelper mergeHelper;

    @org.springframework.beans.factory.annotation.Autowired
    public OntologyCollaborationService(JdbcTemplate jdbc, ObjectMapper json, ProjectService projects,
                                        ProjectAccessService access, ChangeSetService changes,
                                        OntologyDiffService diffs, ValidationService validation, AuditService audit,
                                        OntologyCollaborationV2Service v2, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.json = json;
        this.projects = projects;
        this.access = access;
        this.changes = changes;
        this.diffs = diffs;
        this.validation = validation;
        this.audit = audit;
        this.v2 = v2;
        this.txTemplate = txManager == null ? null : new TransactionTemplate(txManager);
        this.mergeHelper = new OntologyThreeWayMergeHelper(jdbc, changes);
    }

    public OntologyCollaborationService(JdbcTemplate jdbc, ObjectMapper json, ProjectService projects,
                                        ProjectAccessService access, ChangeSetService changes,
                                        OntologyDiffService diffs, ValidationService validation, AuditService audit,
                                        OntologyCollaborationV2Service v2) {
        this(jdbc, json, projects, access, changes, diffs, validation, audit, v2, null);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public CollaborationOverview overview(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        ProjectState current = projects.get(projectId);
        List<OntologyModule> modules = modules(projectId, actor);
        List<OntologyBranch> branches = branches(projectId, actor);
        List<MergeRequest> mergeRequests = mergeRequests(projectId, actor);
        List<TermReviewBatch> batches = termReviewBatches(projectId, actor);
        Map<String,Integer> counts = new LinkedHashMap<>();
        counts.put("activeModules", (int) modules.stream().filter(value -> "ACTIVE".equals(value.status())).count());
        counts.put("openBranches", (int) branches.stream().filter(value -> "OPEN".equals(value.status())).count());
        counts.put("openMergeRequests", (int) mergeRequests.stream().filter(value -> !Set.of("MERGED", "REJECTED").contains(value.status())).count());
        counts.put("pendingTermReviews", (int) batches.stream().filter(value -> "SUBMITTED".equals(value.status())).count());
        counts.put("mergeConflicts", mergeRequests.stream().mapToInt(value -> value.evidence().conflicts().size()).sum());
        List<EditLease> leases = v2.leases(projectId, actor);
        List<OntologyModuleRelease> releases = v2.releases(projectId, actor);
        counts.put("activeEditLeases", leases.size()); counts.put("moduleReleases", releases.size());
        return new CollaborationOverview(projectId, current.revision(), modules, branches, mergeRequests, batches,
            owlExpertProfile(projectId, current.revision(), actor), leases, releases, counts);
    }

    @Transactional
    public OntologyModule createModule(String projectId, ModuleInput input, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        requireText(input.moduleKey(), "moduleKey"); requireText(input.name(), "name");
        requireIri(input.ontologyIri(), "ontologyIri"); requireIri(input.namespaceIri(), "namespaceIri");
        ProjectState current = projects.lockAndGet(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        String id = id("module"); Instant now = Instant.now();
        List<String> imports = clean(input.importModuleIds());
        ensureImports(projectId, id, imports);
        try {
            jdbc.update("INSERT INTO ontology_modules (id,project_id,module_key,name,description,ontology_iri,namespace_iri,import_module_ids_json,status,created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                id, projectId, input.moduleKey().trim(), input.name().trim(), text(input.description()), input.ontologyIri().trim(),
                input.namespaceIri().trim(), write(imports), "ACTIVE", actor.id(), at(now), at(now));
        } catch (DuplicateKeyException error) {
            throw problem(409, "Module key or ontology IRI already exists in this project");
        }
        ensureNoImportCycle(projectId);
        Map<String, ModuleRow> moduleRowsById = allModuleRows(projectId);
        List<String> importIris = imports.stream().map(importedId -> moduleRowsById.get(importedId).ontologyIri()).toList();
        JsonNode operation = JsonNodeFactory.instance.objectNode()
            .put("op", "setOntologyImports")
            .put("ontologyIri", input.ontologyIri().trim())
            .set("importIris", json.valueToTree(importIris));
        var source = JsonNodeFactory.instance.objectNode().put("kind", "ontology_module").put("moduleId", id);
        changes.apply(projectId, new ChangeSetRequest("0.1", id("changeset"), projectId, current.revision(), source, now,
            "Synchronize OWL ontology module " + input.name().trim(), List.of(operation)), actor.id());
        audit.record(projectId, "ontology.module.created", actor.id(), id, projects.get(projectId).revision(), "Created module " + input.name().trim());
        return module(id, projects.get(projectId), allModuleRows(projectId));
    }

    public List<OntologyModule> modules(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        ProjectState current = projects.get(projectId);
        Map<String,ModuleRow> rows = allModuleRows(projectId);
        return rows.keySet().stream().map(id -> module(id, current, rows)).sorted(Comparator.comparing(OntologyModule::name)).toList();
    }

    @Transactional
    public OntologyBranch createBranch(String projectId, BranchInput input, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        requireText(input.name(), "name");
        ProjectState current = projects.lockAndGet(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        String base = blank(input.baseRevision()) ? current.revision() : input.baseRevision().trim();
        projects.getRevision(projectId, base);
        String id = id("branch"); Instant now = Instant.now();
        try {
            jdbc.update("INSERT INTO ontology_branches (id,project_id,name,description,base_revision,head_revision,status,created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                id, projectId, input.name().trim(), text(input.description()), base, base, "OPEN", actor.id(), at(now), at(now));
        } catch (DuplicateKeyException error) {
            throw problem(409, "Branch name already exists in this project");
        }
        audit.record(projectId, "ontology.branch.created", actor.id(), id, base, "Created branch " + input.name().trim());
        return branch(id);
    }

    public List<OntologyBranch> branches(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query("SELECT b.*, (SELECT COUNT(*) FROM ontology_branch_commits c WHERE c.branch_id=b.id) commit_count FROM ontology_branches b WHERE project_id=? ORDER BY updated_at DESC", this::mapBranch, projectId);
    }

    @Transactional
    public BranchCommit commit(String branchId, BranchCommitInput input, Actor actor) {
        BranchRow initial = branchRow(branchId);
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        projects.lockAndGet(initial.projectId());
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        BranchRow branch = branchRowForUpdate(branchId);
        if (!"OPEN".equals(branch.status())) throw problem(422, "Only an open branch accepts commits");
        if (!branch.headRevision().equals(input.baseRevision())) throw problem(409, "Branch head revision conflict");
        requireText(input.message(), "message");
        OntologyCollaborationV2Service.verifyNoConflictingEditLeases(
            jdbc, branch.projectId(), branchId, input.operations(), actor.id()
        );
        ProjectState before = projects.getRevision(branch.projectId(), branch.headRevision());
        ProjectState updated = changes.simulateRevision(branch.projectId(), branch.headRevision(), input.operations());
        OntologyCollaborationV2Service.verifyNoConflictingGraphEditLeases(
            jdbc, branch.projectId(), branchId, before, updated, actor.id()
        );
        projects.saveDetachedRevision(updated);
        String id = id("branch-commit"); Instant now = Instant.now();
        int updatedRows = jdbc.update("UPDATE ontology_branches SET head_revision=?, updated_at=? WHERE id=? AND head_revision=?",
            updated.revision(), at(now), branchId, branch.headRevision());
        if (updatedRows != 1) {
            throw problem(409, "Branch head revision conflict");
        }
        jdbc.update("INSERT INTO ontology_branch_commits (id,branch_id,parent_revision,result_revision,message,operations_json,created_by,created_at) VALUES (?,?,?,?,?,?,?,?)",
            id, branchId, branch.headRevision(), updated.revision(), input.message().trim(), write(input.operations()), actor.id(), at(now));
        audit.record(branch.projectId(), "ontology.branch.committed", actor.id(), id, updated.revision(), input.message().trim());
        return new BranchCommit(id, branchId, branch.headRevision(), updated.revision(), input.message().trim(), input.operations(), actor.id(), now);
    }

    public List<BranchCommit> commits(String branchId, Actor actor) {
        BranchRow row = branchRow(branchId); access.requireMember(row.projectId(), actor);
        return jdbc.query("SELECT * FROM ontology_branch_commits WHERE branch_id=? ORDER BY created_at", this::mapCommit, branchId);
    }

    public MergeRequest createMergeRequest(String branchId, MergeRequestInput input, Actor actor) {
        BranchRow snapshot = branchRow(branchId);
        access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
        if (!"OPEN".equals(snapshot.status())) throw problem(422, "Only an open branch can be merged");
        if (snapshot.baseRevision().equals(snapshot.headRevision())) throw problem(422, "Branch has no semantic changes");
        requireText(input.title(), "title");
        // Compute semantic diff and heavy ELK/SHACL merge preflight outside any DB write lock
        ProjectState current = projects.get(snapshot.projectId());
        MergeEvidence evidence = mergeEvidence(snapshot, current.revision(), null);
        String status = OntologyThreeWayMergeHelper.mergePreflightBlocked(evidence) ? "BLOCKED" : "DRAFT";
        String encoded = write(evidence);
        String conflictsJson = write(evidence.conflicts());
        String evidenceSha = digest(encoded);
        return inTx(() -> {
            projects.lockAndGet(snapshot.projectId());
            access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
            BranchRow branch = branchRowForUpdate(branchId);
            if (!"OPEN".equals(branch.status())) throw problem(422, "Only an open branch can be merged");
            if (branch.baseRevision().equals(branch.headRevision())) throw problem(422, "Branch has no semantic changes");
            if (!branch.headRevision().equals(snapshot.headRevision())) {
                throw problem(409, "Branch head revision changed during merge preflight; retry");
            }
            if (!projects.get(branch.projectId()).revision().equals(current.revision())) {
                throw problem(409, "Target project revision changed during merge preflight; retry");
            }
            Integer openMrs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ontology_merge_requests WHERE branch_id=? AND status IN ('DRAFT','BLOCKED','CONFLICT','CONFLICTED','STALE','SUBMITTED','APPROVED')",
                Integer.class, branchId
            );
            if (openMrs != null && openMrs > 0) {
                throw problem(409, "An open merge request already exists for this branch");
            }
            String id = id("merge-request"); Instant now = Instant.now();
            jdbc.update("INSERT INTO ontology_merge_requests (id,project_id,branch_id,title,description,source_revision,target_revision,status,conflict_json,evidence_json,evidence_sha256,created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, branch.projectId(), branchId, input.title().trim(), text(input.description()), branch.headRevision(), current.revision(), status,
                conflictsJson, encoded, evidenceSha, actor.id(), at(now), at(now));
            audit.record(branch.projectId(), "ontology.merge-request.created", actor.id(), id, branch.headRevision(), "Created merge request; status=" + status);
            return mergeRequest(id);
        });
    }

    public MergeRequest submitMergeRequest(String mergeRequestId, Actor actor) {
        MergeRequest snapshot = mergeRequest(mergeRequestId);
        access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
        if (!Set.of("DRAFT", "BLOCKED", "CONFLICT", "CONFLICTED", "STALE").contains(snapshot.status())) {
            throw problem(422, "Merge request cannot be submitted from status " + snapshot.status());
        }
        BranchRow branchSnapshot = branchRow(snapshot.branchId());
        String target = projects.get(snapshot.projectId()).revision();
        List<MergeConflictResolution> snapshotResolutions = resolutionRows(mergeRequestId);
        Map<String, MergeConflictResolution> snapshotResolutionMap = new LinkedHashMap<>();
        for (MergeConflictResolution row : snapshotResolutions) {
            snapshotResolutionMap.put(row.conflictKey(), row);
        }
        // Run heavy ELK/SHACL merge evidence calculation outside any DB write lock
        MergeEvidence evidence = mergeEvidence(branchSnapshot, target, mergeRequestId, snapshotResolutionMap);
        String next = OntologyThreeWayMergeHelper.mergePreflightBlocked(evidence) ? "BLOCKED" : "SUBMITTED";
        String encoded = write(evidence);
        String conflictsJson = write(evidence.conflicts());
        String evidenceSha = digest(encoded);
        return inTx(() -> {
            // Strict global lock order: projects -> ontology_branches -> ontology_merge_requests
            projects.lockAndGet(snapshot.projectId());
            access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
            BranchRow lockedBranch = branchRowForUpdate(snapshot.branchId());
            MergeRequest current = mergeRequestForUpdate(mergeRequestId, lockedBranch.name());
            if (!"OPEN".equals(lockedBranch.status())) {
                throw problem(409, "Branch status changed concurrently to " + lockedBranch.status());
            }
            if (!Set.of("DRAFT", "BLOCKED", "CONFLICT", "CONFLICTED", "STALE").contains(current.status())) {
                throw problem(409, "Merge request status changed concurrently to " + current.status());
            }
            if (!lockedBranch.headRevision().equals(branchSnapshot.headRevision())) {
                throw problem(409, "Branch head revision changed during submission preflight; retry");
            }
            if (!projects.get(current.projectId()).revision().equals(target)) {
                throw problem(409, "Target project revision changed during submission preflight; retry");
            }
            if (!snapshotResolutions.equals(resolutionRows(mergeRequestId))) {
                throw problem(409, "Merge conflict resolutions changed during submission preflight; retry");
            }
            Instant now = Instant.now();
            jdbc.update("UPDATE ontology_merge_requests SET source_revision=?,target_revision=?,status=?,conflict_json=?,evidence_json=?,evidence_sha256=?,submitted_by=?,submitted_at=?,updated_at=? WHERE id=?",
                lockedBranch.headRevision(), target, next, conflictsJson, encoded, evidenceSha, actor.id(), at(now), at(now), mergeRequestId);
            audit.record(current.projectId(), "ontology.merge-request.submitted", actor.id(), mergeRequestId, lockedBranch.headRevision(), "Merge preflight completed; status=" + next);
            return mergeRequest(mergeRequestId);
        });
    }

    @Transactional
    public MergeRequest decideMergeRequest(String mergeRequestId, MergeDecisionInput input, Actor actor) {
        MergeRequest initial = mergeRequest(mergeRequestId);
        access.requireRole(initial.projectId(), actor, ProjectRole.REVIEWER);
        projects.lockAndGet(initial.projectId());
        access.requireRole(initial.projectId(), actor, ProjectRole.REVIEWER);
        MergeRequest current = mergeRequestForUpdate(mergeRequestId);
        if (!"SUBMITTED".equals(current.status())) throw problem(422, "Only a submitted merge request can be reviewed");
        if (input == null || input.approved() == null) throw problem(422, "approved is required");
        if (actor.id().equals(current.submittedBy()) || actor.id().equals(current.createdBy())) throw problem(403, "Independent review is required");
        if (!"PRACTICE".equalsIgnoreCase(projects.governanceTier(current.projectId()))) {
            Integer authoredCommits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ontology_branch_commits WHERE branch_id=? AND created_by=?",
                Integer.class, current.branchId(), actor.id()
            );
            Integer confirmedResolutions = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ontology_merge_resolutions WHERE merge_request_id=? AND confirmed_by=?",
                Integer.class, mergeRequestId, actor.id()
            );
            if ((authoredCommits != null && authoredCommits > 0) || (confirmedResolutions != null && confirmedResolutions > 0)) {
                throw problem(403, "Independent review is required; branch commit or conflict resolution author cannot decide merge request");
            }
        }
        Instant now = Instant.now(); String status = Boolean.TRUE.equals(input.approved()) ? "APPROVED" : "REJECTED";
        int updated = jdbc.update(
            "UPDATE ontology_merge_requests SET status=?,reviewed_by=?,reviewed_at=?,review_note=?,updated_at=? WHERE id=? AND status='SUBMITTED'",
            status, actor.id(), at(now), text(input.note()), at(now), mergeRequestId
        );
        if (updated == 0) throw problem(422, "Only a submitted merge request can be reviewed");
        audit.record(current.projectId(), "ontology.merge-request.reviewed", actor.id(), mergeRequestId, current.sourceRevision(), "Merge request " + status);
        return mergeRequest(mergeRequestId);
    }

    public MergeRequest merge(String mergeRequestId, Actor actor) {
        MergeRequest snapshot = mergeRequest(mergeRequestId);
        access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
        if ("MERGED".equals(snapshot.status())) throw problem(409, "Merge request is already merged");
        if (!"APPROVED".equals(snapshot.status())) throw problem(422, "Merge request must be independently approved");
        BranchRow branchSnapshot = branchRow(snapshot.branchId());
        ProjectState headSnapshot = projects.get(snapshot.projectId());
        if (!snapshot.targetRevision().equals(headSnapshot.revision())
            || !snapshot.sourceRevision().equals(branchSnapshot.headRevision())) {
            inTx(() -> {
                jdbc.update("UPDATE ontology_merge_requests SET status='STALE',updated_at=? WHERE id=? AND status='APPROVED'",
                    at(Instant.now()), mergeRequestId);
                return null;
            });
            throw problem(409, "Merge request is stale; rerun semantic preflight and review");
        }
        // Perform operation resolution, semantic preflight, and heavy ELK/SHACL validation completely outside DB locks
        List<JsonNode> operations = resolvedOperations(branchSnapshot.id(), snapshot.id(), headSnapshot.revision());
        if (!operations.isEmpty()) {
            var preflight = changes.preflight(snapshot.projectId(), headSnapshot.revision(), operations);
            List<String> mergeBlockers = new ArrayList<>();
            for (var conflict : preflight.conflicts()) {
                if ("ERROR".equals(conflict.severity())) {
                    mergeBlockers.add(conflict.type() + " conflict on " + conflict.subject() + " (" + conflict.existingValue() + " vs " + conflict.incomingValue() + ")");
                }
            }
            ValidationResult validationResult = validation.validate(preflight.candidate());
            if (!validationResult.owlConsistent() || !validationResult.owlCoherent()) {
                mergeBlockers.addAll(validationResult.owlDiagnostics().isEmpty()
                    ? List.of("OWL 2 EL consistency or coherency verification failed")
                    : validationResult.owlDiagnostics());
            }
            if (!validationResult.shaclConforms()) {
                mergeBlockers.add(validationResult.shaclViolationCount() + " SHACL violation(s) in merge candidate");
            }
            List<String> importCycles = OntologyCollaborationV2Service.findCircularOwlImports(
                preflight.candidate().ontology(), v2 == null ? Map.of() : v2.installedImportEdges(snapshot.projectId())
            );
            mergeBlockers.addAll(importCycles);
            if (!mergeBlockers.isEmpty()) {
                throw problem(422, "Branch merge blocked by semantic governance gate: " + String.join("; ", mergeBlockers));
            }
        } else {
            try {
                ChangeSetService.verifyPropertyCharacteristics(headSnapshot.ontology(), "Branch merge blocked: ");
            } catch (ChangeSetRejectedException ex) {
                throw problem(422, ex.getMessage());
            }
            List<ABoxTimelineService.CharacteristicOverlap> btViolations =
                ABoxTimelineService.verifyModelCharacteristicOverlaps(
                    jdbc, snapshot.projectId(), headSnapshot.ontology(), Map.of(), List.of(), List.of()
                );
            if (!btViolations.isEmpty()) {
                throw problem(422, "Branch merge blocked: " + btViolations.get(0).message());
            }
        }
        MergeRequest merged = inTx(() -> {
            ProjectState current = projects.lockAndGet(snapshot.projectId());
            access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
            BranchRow branch = branchRowForUpdate(snapshot.branchId());
            MergeRequest request = mergeRequestForUpdate(mergeRequestId, branch.name());
            if ("MERGED".equals(request.status())) throw problem(409, "Merge request is already merged");
            if (!"APPROVED".equals(request.status())) throw problem(422, "Merge request must be independently approved");
            if (!request.targetRevision().equals(current.revision()) || !request.sourceRevision().equals(branch.headRevision())) {
                jdbc.update("UPDATE ontology_merge_requests SET status='STALE',updated_at=? WHERE id=? AND status='APPROVED'",
                    at(Instant.now()), mergeRequestId);
                return null;
            }
            ProjectState result = current;
            if (!operations.isEmpty()) {
                var source = JsonNodeFactory.instance.objectNode().put("kind", "branch_merge").put("branchId", branch.id()).put("mergeRequestId", mergeRequestId);
                ChangeSetRequest changeSet = new ChangeSetRequest("0.1", id("changeset"), request.projectId(), current.revision(), source,
                    Instant.now(), "Merge branch " + branch.name() + ": " + request.title(), operations);
                try {
                    result = changes.apply(request.projectId(), changeSet, actor.id(), true);
                } catch (ChangeSetRejectedException ex) {
                    throw problem(422, "Branch merge blocked by semantic governance gate: " + ex.getMessage());
                }
            } else {
                List<ABoxTimelineService.CharacteristicOverlap> btViolations =
                    ABoxTimelineService.verifyModelCharacteristicOverlaps(
                        jdbc, request.projectId(), current.ontology(), Map.of(), List.of(), List.of()
                    );
                if (!btViolations.isEmpty()) {
                    throw problem(422, "Branch merge blocked: " + btViolations.get(0).message());
                }
            }
            Instant now = Instant.now();
            int mergedRows = jdbc.update(
                "UPDATE ontology_merge_requests SET status='MERGED',merged_by=?,merged_at=?,result_revision=?,updated_at=? WHERE id=? AND status='APPROVED'",
                actor.id(), at(now), result.revision(), at(now), mergeRequestId
            );
            if (mergedRows == 0) throw problem(409, "Merge request is already merged or no longer approved");
            jdbc.update("UPDATE ontology_branches SET status='MERGED',merged_at=?,updated_at=? WHERE id=?", at(now), at(now), branch.id());
            audit.record(request.projectId(), "ontology.merge-request.merged", actor.id(), mergeRequestId, result.revision(), "Merged branch " + branch.name());
            return mergeRequest(mergeRequestId);
        });
        if (merged == null) {
            throw problem(409, "Merge request is stale; rerun semantic preflight and review");
        }
        return merged;
    }

    public List<MergeRequest> mergeRequests(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query(
            "SELECT mr.*, b.name branch_name FROM ontology_merge_requests mr " +
            "JOIN ontology_branches b ON b.id=mr.branch_id WHERE mr.project_id=? ORDER BY mr.updated_at DESC",
            this::mapMergeRequest, projectId
        );
    }

    public MergeRequest resolveMergeConflict(String mergeRequestId, MergeConflictResolutionInput input, Actor actor) {
        requireText(input.conflictKey(), "conflictKey"); requireText(input.strategy(), "strategy"); requireText(input.rationale(), "rationale");
        String strategy = input.strategy().trim().toUpperCase();
        if (!Set.of("KEEP_BRANCH", "KEEP_TARGET").contains(strategy)) throw problem(422, "strategy must be KEEP_BRANCH or KEEP_TARGET");
        // Read-only pre-check & off-tx ELK/SHACL merge evidence calculation (zero DB writes before final atomic CAS tx)
        MergeRequest snapshot = mergeRequest(mergeRequestId);
        access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
        if (!Set.of("DRAFT", "BLOCKED", "CONFLICT", "CONFLICTED", "STALE").contains(snapshot.status())) {
            throw problem(422, "Conflict resolution is only allowed before review");
        }
        MergeConflict conflict = snapshot.evidence().conflicts().stream()
            .filter(value -> value.conflictKey().equals(input.conflictKey())).findFirst()
            .orElseThrow(() -> problem(404, "Conflict key is not present in the current merge evidence"));
        ConflictSuggestion suggestion = conflict.suggestions().stream()
            .filter(value -> value.strategy().equals(strategy)).findFirst()
            .orElseThrow(() -> problem(422, "Requested strategy has no explainable suggestion"));
        BranchRow branch = branchRow(snapshot.branchId());
        String initialBranchHead = branch.headRevision();
        String targetRevision = projects.get(branch.projectId()).revision();
        List<MergeConflictResolution> existingResolutions = resolutionRows(mergeRequestId);
        String resolutionId = id("merge-resolution");
        Instant candidateAt = Instant.now();
        MergeConflictResolution candidateResolution = new MergeConflictResolution(
            resolutionId, mergeRequestId, input.conflictKey(), strategy,
            suggestion.selectedValues(), input.rationale().trim(), suggestion, actor.id(), candidateAt
        );
        Map<String, MergeConflictResolution> effectiveResolutions = new LinkedHashMap<>();
        for (MergeConflictResolution row : existingResolutions) {
            effectiveResolutions.put(row.conflictKey(), row);
        }
        effectiveResolutions.put(input.conflictKey(), candidateResolution);
        // Recompute heavy ELK/SHACL merge evidence outside any DB write lock using the in-memory overlay
        MergeEvidence evidence = mergeEvidence(branch, targetRevision, mergeRequestId, effectiveResolutions);
        String status = OntologyThreeWayMergeHelper.mergePreflightBlocked(evidence) ? "BLOCKED" : "DRAFT";
        String encoded = write(evidence);
        String conflictsJson = write(evidence.conflicts());
        String evidenceSha = digest(encoded);
        return inTx(() -> {
            // Strict global lock order: projects -> ontology_branches -> ontology_merge_requests
            projects.lockAndGet(branch.projectId());
            access.requireRole(branch.projectId(), actor, ProjectRole.MODELER);
            BranchRow lockedBranch = branchRowForUpdate(branch.id());
            MergeRequest locked = mergeRequestForUpdate(mergeRequestId, lockedBranch.name());
            if (!"OPEN".equals(lockedBranch.status())) {
                throw problem(409, "Branch status changed concurrently to " + lockedBranch.status());
            }
            if (!Set.of("DRAFT", "BLOCKED", "CONFLICT", "CONFLICTED", "STALE").contains(locked.status())) {
                throw problem(409, "Merge request status changed concurrently to " + locked.status());
            }
            if (!initialBranchHead.equals(lockedBranch.headRevision())) {
                throw problem(409, "Branch head revision changed concurrently during conflict resolution");
            }
            if (!targetRevision.equals(projects.get(locked.projectId()).revision())) {
                throw problem(409, "Target project revision changed concurrently during conflict resolution");
            }
            if (!existingResolutions.equals(resolutionRows(mergeRequestId))) {
                throw problem(409, "Merge conflict resolutions changed concurrently; retry");
            }
            Instant now = Instant.now();
            jdbc.update("DELETE FROM ontology_merge_resolutions WHERE merge_request_id=? AND conflict_key=?", mergeRequestId, input.conflictKey());
            jdbc.update("INSERT INTO ontology_merge_resolutions (id,merge_request_id,conflict_key,strategy,selected_values_json,rationale,suggestion_json,confirmed_by,confirmed_at) VALUES (?,?,?,?,?,?,?,?,?)",
                resolutionId, mergeRequestId, input.conflictKey(), strategy, write(suggestion.selectedValues()), input.rationale().trim(), write(suggestion), actor.id(), at(candidateAt));
            jdbc.update("UPDATE ontology_merge_requests SET source_revision=?,target_revision=?,status=?,conflict_json=?,evidence_json=?,evidence_sha256=?,submitted_by=NULL,submitted_at=NULL,reviewed_by=NULL,reviewed_at=NULL,review_note=NULL,updated_at=? WHERE id=?",
                lockedBranch.headRevision(), targetRevision, status, conflictsJson, encoded, evidenceSha, at(now), mergeRequestId);
            audit.record(lockedBranch.projectId(), "ontology.merge-conflict.resolved", actor.id(), mergeRequestId, lockedBranch.headRevision(), "Confirmed " + strategy + " for conflict " + input.conflictKey());
            return mergeRequest(mergeRequestId);
        });
    }

    public List<MergeConflictResolution> mergeConflictResolutions(String mergeRequestId, Actor actor) {
        MergeRequest request = mergeRequest(mergeRequestId); access.requireMember(request.projectId(), actor);
        return resolutionRows(mergeRequestId);
    }

    @Transactional
    public TermReviewBatch createTermReviewBatch(String projectId, TermReviewBatchInput input, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        requireText(input.name(), "name");
        ProjectState current = projects.lockAndGet(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        String revision = blank(input.revision()) ? current.revision() : input.revision().trim();
        ProjectState snapshot = projects.getRevision(projectId, revision);
        if (!blank(input.moduleId()) && !allModuleRows(projectId).containsKey(input.moduleId().trim())) {
            throw problem(404, "Ontology module not found in this project");
        }
        List<String> iris = clean(input.termIris());
        if (iris.isEmpty()) throw problem(422, "At least one term IRI is required");
        List<TermSnapshot> terms = iris.stream().map(iri -> termSnapshot(snapshot, iri, input.moduleId())).toList();
        String encoded = write(terms); String id = id("term-review"); Instant now = Instant.now();
        jdbc.update("INSERT INTO ontology_term_review_batches (id,project_id,module_id,name,description,revision,status,terms_json,evidence_sha256,created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            id, projectId, blank(input.moduleId()) ? null : input.moduleId().trim(), input.name().trim(), text(input.description()), revision,
            "DRAFT", encoded, digest(encoded), actor.id(), at(now), at(now));
        audit.record(projectId, "ontology.term-review.created", actor.id(), id, revision, "Created term review batch with " + terms.size() + " terms");
        return termReviewBatch(id);
    }

    @Transactional
    public TermReviewBatch submitTermReviewBatch(String id, Actor actor) {
        TermReviewBatch initial = termReviewBatch(id);
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        projects.lockAndGet(initial.projectId());
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        jdbc.queryForList("SELECT id FROM ontology_term_review_batches WHERE id = ? FOR UPDATE", id);
        TermReviewBatch batch = termReviewBatch(id);
        if (!"DRAFT".equals(batch.status())) throw problem(409, "Only a draft term review batch can be submitted");
        Instant now = Instant.now();
        int updated = jdbc.update(
            "UPDATE ontology_term_review_batches SET status='SUBMITTED',submitted_by=?,submitted_at=?,updated_at=? WHERE id=? AND status='DRAFT'",
            actor.id(), at(now), at(now), id
        );
        if (updated != 1) throw problem(409, "Term review batch was modified concurrently");
        audit.record(batch.projectId(), "ontology.term-review.submitted", actor.id(), id, batch.revision(), "Submitted term review batch");
        return termReviewBatch(id);
    }

    @Transactional
    public TermReviewBatch decideTermReviewBatch(String id, TermDecisionInput input, Actor actor) {
        TermReviewBatch initial = termReviewBatch(id);
        access.requireRole(initial.projectId(), actor, ProjectRole.REVIEWER);
        if (input == null || input.approved() == null) throw problem(422, "approved is required");
        projects.lockAndGet(initial.projectId());
        access.requireRole(initial.projectId(), actor, ProjectRole.REVIEWER);
        jdbc.queryForList("SELECT id FROM ontology_term_review_batches WHERE id = ? FOR UPDATE", id);
        TermReviewBatch batch = termReviewBatch(id);
        if (!"SUBMITTED".equals(batch.status())) throw problem(409, "Only a submitted term review batch can be reviewed");
        if (actor.id().equals(batch.submittedBy()) || actor.id().equals(batch.createdBy())) throw problem(403, "Independent review is required");
        if (!"PRACTICE".equalsIgnoreCase(projects.governanceTier(batch.projectId()))) {
            if (ReviewService.hasAuthoredLineage(jdbc, batch.projectId(), batch.revision(), actor.id())) {
                throw problem(403, "Independent review is required; revision author cannot approve their own term review batch");
            }
        }
        Instant now = Instant.now(); String status = Boolean.TRUE.equals(input.approved()) ? "APPROVED" : "REJECTED";
        int updated = jdbc.update(
            "UPDATE ontology_term_review_batches SET status=?,reviewed_by=?,reviewed_at=?,review_note=?,updated_at=? WHERE id=? AND status='SUBMITTED'",
            status, actor.id(), at(now), text(input.note()), at(now), id
        );
        if (updated != 1) throw problem(409, "Term review batch was already decided concurrently");
        audit.record(batch.projectId(), "ontology.term-review.reviewed", actor.id(), id, batch.revision(), "Term review batch " + status);
        return termReviewBatch(id);
    }

    public List<TermReviewBatch> termReviewBatches(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query("SELECT * FROM ontology_term_review_batches WHERE project_id=? ORDER BY updated_at DESC, id", this::mapTermReviewBatch, projectId);
    }

    public OwlExpertProfile owlExpertProfile(String projectId, String requestedRevision, Actor actor) {
        access.requireMember(projectId, actor);
        ProjectState current = projects.get(projectId);
        String revision = blank(requestedRevision) ? current.revision() : requestedRevision;
        ProjectState state = projects.getRevision(projectId, revision);
        Model model = state.ontology(); Map<String,Integer> counts = new LinkedHashMap<>();
        counts.put("subClassOf", count(model, RDFS.subClassOf.getURI()));
        counts.put("equivalentClass", count(model, OWL2.equivalentClass.getURI()));
        counts.put("disjointWith", count(model, OWL2.disjointWith.getURI()));
        counts.put("domain", count(model, RDFS.domain.getURI())); counts.put("range", count(model, RDFS.range.getURI()));
        counts.put("inverseOf", count(model, OWL2.inverseOf.getURI()));
        counts.put("restrictions", (int) model.listStatements(null, RDF.type, OWL2.Restriction).toList().size());
        counts.put("propertyCharacteristics", (int) model.listStatements(null, RDF.type, (RDFNode)null).toList().stream()
            .filter(s -> s.getObject().isURIResource() && Set.of(OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
                OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(), OWL2.AsymmetricProperty.getURI(),
                OWL2.ReflexiveProperty.getURI(), OWL2.IrreflexiveProperty.getURI()).contains(s.getResource().getURI())).count());
        List<String> ontologyIris = model.listSubjectsWithProperty(RDF.type, OWL2.Ontology).toList().stream().filter(value -> value.isURIResource()).map(value -> value.getURI()).sorted().toList();
        List<String> imports = model.listObjectsOfProperty(OWL2.imports).toList().stream().filter(RDFNode::isURIResource).map(value -> value.asResource().getURI()).distinct().sorted().toList();
        int anonymous = (int) model.listStatements().toList().stream().flatMap(s -> java.util.stream.Stream.of(s.getSubject(), s.getObject())).filter(RDFNode::isAnon).distinct().count();
        List<String> signals = new ArrayList<>(); signals.add("RDF 1.1 graph"); signals.add("OWL 2 ontology header");
        if (counts.get("restrictions") > 0) signals.add("OWL class expressions");
        if (!imports.isEmpty()) signals.add("owl:imports closure");
        boolean largeGraph = model.size() >= 100_000;
        List<String> diagnostics = new ArrayList<>();
        if (largeGraph) diagnostics.add("Interactive OWL reasoning is deferred for graphs with at least 100,000 statements; run the governed offline validation job before release.");
        else diagnostics.addAll(validation.validate(state).owlDiagnostics());
        if (anonymous > 0) diagnostics.add("Contains " + anonymous + " anonymous RDF nodes; inspect OWL expressions in expert view.");
        if (ontologyIris.isEmpty()) diagnostics.add("No owl:Ontology header was detected.");
        List<String> importCycles = OntologyCollaborationV2Service.findCircularOwlImports(
            model, v2 == null ? Map.of() : v2.installedImportEdges(projectId)
        );
        diagnostics.addAll(importCycles);
        String complexity = model.size() >= 1_000_000 ? "MILLION_SCALE" : model.size() >= 100_000 ? "LARGE" : model.size() >= 10_000 ? "MEDIUM" : "SMALL";
        DlProfile dl = largeGraph ? new DlProfile(null, List.of("Full OWL 2 DL profile traversal deferred by the large-graph interactive budget.")) : dlProfile(state);
        if (Boolean.TRUE.equals(dl.compliant())) signals.add("OWL 2 DL profile");
        else if (dl.compliant() != null) diagnostics.add("OWL 2 DL profile has " + dl.violations().size() + " violation(s); see expert diagnostics.");
        String assessmentMode = largeGraph ? "DEFERRED_LARGE_GRAPH" : "FULL";
        return new OwlExpertProfile(projectId, revision, (int)model.size(), (int)state.shapes().size(),
            typed(model, OWL2.Class.getURI()), typed(model, OWL2.ObjectProperty.getURI()), typed(model, OWL2.DatatypeProperty.getURI()),
            typed(model, OWL2.AnnotationProperty.getURI()), typed(model, OWL2.NamedIndividual.getURI()), imports.size(), anonymous,
            counts, ontologyIris, imports, signals, diagnostics, dl.compliant(), largeGraph ? 0 : dl.violations().size(), dl.violations(), assessmentMode, complexity);
    }

    private DlProfile dlProfile(ProjectState state) {
        try {
            Model local = ProjectService.copy(state.ontology()); local.removeAll(null, OWL2.imports, null);
            // Declare standard Dublin Core / SKOS metadata predicates in the transient validation copy
            // when used as annotations and not typed as object/datatype properties so OWL 2 DL checks succeed cleanly.
            Set<org.apache.jena.rdf.model.Property> usedStandardAnnotations = new LinkedHashSet<>();
            local.listStatements().forEachRemaining(st -> {
                String pUri = st.getPredicate().getURI();
                if (pUri != null && (pUri.startsWith(org.apache.jena.vocabulary.DCTerms.NS)
                        || pUri.startsWith("http://purl.org/dc/elements/1.1/")
                        || pUri.startsWith("http://www.w3.org/2004/02/skos/core#"))) {
                    usedStandardAnnotations.add(st.getPredicate());
                }
            });
            for (org.apache.jena.rdf.model.Property prop : usedStandardAnnotations) {
                if (!local.contains(prop, RDF.type, OWL2.ObjectProperty)
                    && !local.contains(prop, RDF.type, OWL2.DatatypeProperty)) {
                    local.add(prop, RDF.type, OWL2.AnnotationProperty);
                }
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream(); RDFDataMgr.write(output, local, Lang.TURTLE);
            var manager = OWLManager.createOWLOntologyManager();
            var loader = new OWLOntologyLoaderConfiguration().setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
            var ontology = manager.loadOntologyFromOntologyDocument(new StreamDocumentSource(new ByteArrayInputStream(output.toByteArray())), loader);
            var report = new OWL2DLProfile().checkOntology(ontology);
            List<String> violations = report.getViolations().stream().map(Object::toString).sorted().limit(100).toList();
            return new DlProfile(report.isInProfile(), violations);
        } catch (Exception error) {
            return new DlProfile(false, List.of("OWL 2 DL profile check failed: " + error.getMessage()));
        }
    }

    private MergeEvidence mergeEvidence(BranchRow branch, String targetRevision, String mergeRequestId) {
        return mergeEvidence(branch, targetRevision, mergeRequestId, null);
    }

    private MergeEvidence mergeEvidence(
        BranchRow branch,
        String targetRevision,
        String mergeRequestId,
        Map<String, MergeConflictResolution> resolutionOverrides
    ) {
        ProjectState baseState = projects.getRevision(branch.projectId(), branch.baseRevision());
        ProjectState branchState = projects.getRevision(branch.projectId(), branch.headRevision());
        ProjectState targetState = projects.getRevision(branch.projectId(), targetRevision);
        SemanticDiff branchDiff = diffs.diff(branch.projectId(), branch.baseRevision(), branch.headRevision());
        SemanticDiff targetDiff = diffs.diff(branch.projectId(), branch.baseRevision(), targetRevision);
        List<JsonNode> branchOps = branchLineageOperations(branch);
        List<OntologyThreeWayMergeHelper.LifecycleConflict> lifecycleConflicts = mergeHelper.detectLifecycleConflicts(
            branch.projectId(), branchOps, baseState, branchState, targetState, branchDiff, targetDiff
        );
        Set<String> lifecycleEntities = lifecycleConflicts.stream()
            .map(OntologyThreeWayMergeHelper.LifecycleConflict::entityIri)
            .collect(java.util.stream.Collectors.toSet());
        Model baseCanonOnt = RdfCanonicalizer.canonicalizeModel(baseState.ontology());
        Model baseCanonShapes = RdfCanonicalizer.canonicalizeModel(baseState.shapes());
        Model branchCanonOnt = RdfCanonicalizer.canonicalizeModel(branchState.ontology());
        Model branchCanonShapes = RdfCanonicalizer.canonicalizeModel(branchState.shapes());
        Model targetCanonOnt = RdfCanonicalizer.canonicalizeModel(targetState.ontology());
        Model targetCanonShapes = RdfCanonicalizer.canonicalizeModel(targetState.shapes());
        Map<String,List<String>> branchSlots = OntologyThreeWayMergeHelper.slots(
            branchDiff, baseCanonOnt, branchCanonOnt, baseCanonShapes, branchCanonShapes
        );
        Map<String,List<String>> targetSlots = OntologyThreeWayMergeHelper.slots(
            targetDiff, baseCanonOnt, targetCanonOnt, baseCanonShapes, targetCanonShapes
        );
        Map<String,MergeConflictResolution> resolutions = resolutionOverrides != null
            ? resolutionOverrides
            : (mergeRequestId == null ? Map.of() : resolutionRows(mergeRequestId).stream()
                .collect(java.util.stream.Collectors.toMap(MergeConflictResolution::conflictKey, value -> value, (a, b) -> b)));
        List<MergeConflict> conflicts = new ArrayList<>();
        for (OntologyThreeWayMergeHelper.LifecycleConflict lc : lifecycleConflicts) {
            String conflictKey = digest(lc.slotKey());
            List<ConflictSuggestion> suggestions = OntologyThreeWayMergeHelper.conflictSuggestions("ENTITY_LIFECYCLE", lc.branchValues(), lc.targetValues());
            conflicts.add(new MergeConflict(
                "LIFECYCLE", lc.entityIri(), "ENTITY_LIFECYCLE", lc.branchValues(), lc.targetValues(),
                "Entity lifecycle diverged between branch and target revision (rename/merge/deletion vs modification); select KEEP_BRANCH or KEEP_TARGET and record a rationale.",
                conflictKey, suggestions, resolutions.get(conflictKey)
            ));
        }
        List<String> sharedDifferingSlots = branchSlots.keySet().stream()
            .filter(key -> targetSlots.containsKey(key) && !branchSlots.get(key).equals(targetSlots.get(key)))
            .sorted().toList();
        List<JsonNode> mainlineOps = sharedDifferingSlots.isEmpty() ? List.of() : mainlineLineageOperations(branch.projectId(), branch.baseRevision(), targetRevision);
        for (String key : sharedDifferingSlots) {
            String[] pieces = key.split("\\|", 3);
            if (pieces.length >= 2 && "ONTOLOGY".equals(pieces[0]) && lifecycleEntities.contains(pieces[1])) {
                continue;
            }
            if (pieces.length == 3 && "ONTOLOGY".equals(pieces[0])
                && mergeHelper.isDisjointBitemporalSlot(pieces[1], pieces[2], branchOps, mainlineOps)) {
                continue;
            }
            List<ConflictSuggestion> suggestions = OntologyThreeWayMergeHelper.conflictSuggestions(pieces[2], branchSlots.get(key), targetSlots.get(key));
            String conflictKey = digest(key);
            conflicts.add(new MergeConflict(pieces[0], pieces[1], pieces[2], branchSlots.get(key), targetSlots.get(key),
                "The same semantic slot changed in both the branch and target revision; select KEEP_BRANCH or KEEP_TARGET and record a rationale.",
                conflictKey, suggestions, resolutions.get(conflictKey)));
        }
        String validationStatus = "not-run"; List<String> diagnostics = new ArrayList<>();
        if (conflicts.stream().allMatch(value -> value.resolution() != null)) {
            try {
                List<JsonNode> operations = resolvedOperations(branch.id(), mergeRequestId, targetRevision, resolutions);
                ProjectState candidate;
                boolean hasBlockingConflict = false;
                if (operations.isEmpty()) {
                    candidate = projects.getRevision(branch.projectId(), targetRevision);
                    try {
                        ChangeSetService.verifyPropertyCharacteristics(candidate.ontology(), "");
                    } catch (ChangeSetRejectedException ex) {
                        diagnostics.add(ex.getMessage());
                        hasBlockingConflict = true;
                    }
                    for (var co : ABoxTimelineService.verifyModelCharacteristicOverlaps(
                        jdbc, branch.projectId(), candidate.ontology(), Map.of(), List.of(), List.of())) {
                        diagnostics.add(co.message());
                        hasBlockingConflict = true;
                    }
                } else {
                    var preflight = changes.preflight(branch.projectId(), targetRevision, operations);
                    candidate = preflight.candidate();
                    for (var conflict : preflight.conflicts()) {
                        String desc = conflict.type() + " conflict on " + conflict.subject() + " (" + conflict.existingValue() + " vs " + conflict.incomingValue() + "; resolution: " + conflict.resolution() + ")";
                        diagnostics.add(desc);
                        if ("ERROR".equals(conflict.severity())) {
                            hasBlockingConflict = true;
                        }
                    }
                }
                ValidationResult result = validation.validate(candidate);
                List<String> importCycles = OntologyCollaborationV2Service.findCircularOwlImports(
                    candidate.ontology(), v2 == null ? Map.of() : v2.installedImportEdges(branch.projectId())
                );
                if (!importCycles.isEmpty()) {
                    diagnostics.addAll(importCycles);
                    hasBlockingConflict = true;
                }
                validationStatus = hasBlockingConflict ? "failed" : result.status();
                diagnostics.addAll(result.owlDiagnostics());
                if (!result.shaclConforms()) diagnostics.add(result.shaclViolationCount() + " SHACL violation(s) in merge candidate");
            } catch (RuntimeException error) {
                validationStatus = "failed"; diagnostics.add(error.getMessage());
            }
        }
        return new MergeEvidence(branchDiff.added().size(), branchDiff.removed().size(), targetDiff.added().size(), targetDiff.removed().size(),
            branchDiff.categoryCounts(), conflicts, !branch.baseRevision().equals(targetRevision), validationStatus, diagnostics);
    }

    private List<JsonNode> branchLineageOperations(BranchRow branch) {
        List<BranchCommit> allCommits = jdbc.query(
            "SELECT * FROM ontology_branch_commits WHERE branch_id=? ORDER BY created_at, id",
            this::mapCommit, branch.id()
        );
        // Walk backwards along the exact result_revision -> parent_revision lineage from headRevision to baseRevision
        // so any orphan commit row not reachable from the active branch head is never replayed.
        Map<String, BranchCommit> byResultRevision = new LinkedHashMap<>();
        for (BranchCommit c : allCommits) {
            byResultRevision.put(c.resultRevision(), c);
        }
        List<BranchCommit> lineage = new ArrayList<>();
        Set<String> visitedRevisions = new HashSet<>();
        String cursor = branch.headRevision();
        while (cursor != null && !cursor.equals(branch.baseRevision()) && visitedRevisions.add(cursor)) {
            BranchCommit step = byResultRevision.get(cursor);
            if (step == null) break;
            lineage.add(step);
            cursor = step.parentRevision();
        }
        if (branch.baseRevision().equals(cursor)) {
            java.util.Collections.reverse(lineage);
            return lineage.stream().flatMap(c -> c.operations().stream()).toList();
        }
        return allCommits.stream().flatMap(c -> c.operations().stream()).toList();
    }

    private List<JsonNode> mainlineLineageOperations(String projectId, String baseRevision, String targetRevision) {
        if (blank(baseRevision) || blank(targetRevision) || baseRevision.equals(targetRevision)) {
            return List.of();
        }
        record MainlineCommit(String baseRevision, String resultRevision, List<JsonNode> operations) {}
        List<MainlineCommit> rows = jdbc.query(
            "SELECT base_revision, result_revision, payload FROM change_sets WHERE project_id=? ORDER BY commit_seq ASC, created_at ASC, id ASC",
            (rs, n) -> {
                List<JsonNode> ops = new ArrayList<>();
                try {
                    JsonNode root = json.readTree(rs.getString("payload"));
                    JsonNode arr = root.get("operations");
                    if (arr != null && arr.isArray()) {
                        arr.forEach(ops::add);
                    }
                } catch (Exception error) {
                    LOG.warn("Unable to parse change set operations payload for project {}: {}", projectId, error.getMessage());
                }
                return new MainlineCommit(rs.getString("base_revision"), rs.getString("result_revision"), ops);
            },
            projectId
        );
        int cursorIdx = -1;
        for (int i = rows.size() - 1; i >= 0; i--) {
            if (targetRevision.equals(rows.get(i).resultRevision())) {
                cursorIdx = i;
                break;
            }
        }
        if (cursorIdx < 0) return List.of();
        List<List<JsonNode>> reversedChunks = new ArrayList<>();
        String cursor = targetRevision;
        Set<String> visited = new HashSet<>();
        for (int i = cursorIdx; i >= 0 && !cursor.equals(baseRevision); i--) {
            MainlineCommit row = rows.get(i);
            if (!cursor.equals(row.resultRevision())) continue;
            reversedChunks.add(row.operations());
            if (!row.baseRevision().equals(cursor) && visited.add(cursor)) {
                cursor = row.baseRevision();
            }
        }
        if (!cursor.equals(baseRevision)) return List.of();
        java.util.Collections.reverse(reversedChunks);
        List<JsonNode> result = new ArrayList<>();
        for (List<JsonNode> chunk : reversedChunks) result.addAll(chunk);
        return result;
    }

    private List<JsonNode> resolvedOperations(String branchId, String mergeRequestId, String targetRevision) {
        return resolvedOperations(branchId, mergeRequestId, targetRevision, null);
    }

    private List<JsonNode> resolvedOperations(
        String branchId,
        String mergeRequestId,
        String targetRevision,
        Map<String, MergeConflictResolution> resolutionOverrides
    ) {
        BranchRow branch = branchRow(branchId);
        ProjectState targetState = projects.getRevision(branch.projectId(), targetRevision);
        List<JsonNode> operations = branchLineageOperations(branch);
        ProjectState baseState = projects.getRevision(branch.projectId(), branch.baseRevision());
        ProjectState branchState = projects.getRevision(branch.projectId(), branch.headRevision());
        Map<String, String> resolutionsByKey = resolutionOverrides != null
            ? resolutionOverrides.entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().strategy(), (a, b) -> b))
            : (mergeRequestId == null ? Map.of() : resolutionRows(mergeRequestId).stream()
                .collect(java.util.stream.Collectors.toMap(MergeConflictResolution::conflictKey, MergeConflictResolution::strategy, (a, b) -> b)));
        Set<String> keepTarget = resolutionsByKey.entrySet().stream()
            .filter(e -> "KEEP_TARGET".equals(e.getValue()))
            .map(Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet());
        Set<String> keepBranch = resolutionsByKey.entrySet().stream()
            .filter(e -> "KEEP_BRANCH".equals(e.getValue()))
            .map(Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet());

        SemanticDiff branchDiff = diffs.diff(branch.projectId(), branch.baseRevision(), branch.headRevision());
        SemanticDiff targetDiff = diffs.diff(branch.projectId(), branch.baseRevision(), targetRevision);
        List<OntologyThreeWayMergeHelper.LifecycleConflict> lifecycleConflicts = mergeHelper.detectLifecycleConflicts(
            branch.projectId(), operations, baseState, branchState, targetState, branchDiff, targetDiff
        );
        Set<String> lifecycleEntities = lifecycleConflicts.stream()
            .map(OntologyThreeWayMergeHelper.LifecycleConflict::entityIri)
            .collect(java.util.stream.Collectors.toSet());
        Model baseCanonOnt = RdfCanonicalizer.canonicalizeModel(baseState.ontology());
        Model baseCanonShapes = RdfCanonicalizer.canonicalizeModel(baseState.shapes());
        Model branchCanonOnt = RdfCanonicalizer.canonicalizeModel(branchState.ontology());
        Model branchCanonShapes = RdfCanonicalizer.canonicalizeModel(branchState.shapes());
        Model targetCanonOnt = RdfCanonicalizer.canonicalizeModel(targetState.ontology());
        Model targetCanonShapes = RdfCanonicalizer.canonicalizeModel(targetState.shapes());
        Map<String, List<String>> branchSlots = OntologyThreeWayMergeHelper.slots(
            branchDiff, baseCanonOnt, branchCanonOnt, baseCanonShapes, branchCanonShapes
        );
        Map<String, List<String>> targetSlots = OntologyThreeWayMergeHelper.slots(
            targetDiff, baseCanonOnt, targetCanonOnt, baseCanonShapes, targetCanonShapes
        );
        Set<String> keepTargetShapeIds = new LinkedHashSet<>();
        Set<String> keepBranchShapeIds = new LinkedHashSet<>();
        List<String> keepBranchOntologySlots = new ArrayList<>();
        List<JsonNode> mainlineOps = null;
        for (String slot : branchSlots.keySet()) {
            if (!targetSlots.containsKey(slot) || branchSlots.get(slot).equals(targetSlots.get(slot))) continue;
            String key = digest(slot);
            String[] pieces = slot.split("\\|", 3);
            if (pieces.length < 3) continue;
            if ("ONTOLOGY".equals(pieces[0]) && lifecycleEntities.contains(pieces[1])) continue;
            if ("ONTOLOGY".equals(pieces[0])) {
                if (mainlineOps == null) {
                    mainlineOps = mainlineLineageOperations(branch.projectId(), branch.baseRevision(), targetRevision);
                }
                if (mergeHelper.isDisjointBitemporalSlot(pieces[1], pieces[2], operations, mainlineOps)) continue;
            }
            if ("SHAPES".equals(pieces[0])) {
                String rootShape = OntologyThreeWayMergeHelper.rootShapeIri(pieces[1]);
                if (keepTarget.contains(key)) keepTargetShapeIds.add(rootShape);
                if (keepBranch.contains(key)) keepBranchShapeIds.add(rootShape);
            } else if ("ONTOLOGY".equals(pieces[0]) && keepBranch.contains(key)) {
                keepBranchOntologySlots.add(slot);
            }
        }
        keepBranchOntologySlots.sort(String::compareTo);

        Model simOntology = ProjectService.copy(targetState.ontology());
        Model simShapes = ProjectService.copy(targetState.shapes());
        String defaultLang = targetState.defaultLanguage();
        List<JsonNode> filtered = new ArrayList<>();

        Set<String> droppedLifecycleEntities = new HashSet<>();
        Set<String> droppedRenameTargets = new HashSet<>();
        Set<String> baseDeclared = OntologyThreeWayMergeHelper.declaredEntities(baseState.ontology());
        for (OntologyThreeWayMergeHelper.LifecycleConflict lc : lifecycleConflicts) {
            String key = digest(lc.slotKey());
            if (keepTarget.contains(key)) {
                droppedLifecycleEntities.add(lc.entityIri());
                if (lc.branchRewrite() != null
                    && !targetState.ontology().containsResource(targetState.ontology().createResource(lc.branchRewrite()))) {
                    droppedRenameTargets.add(lc.branchRewrite());
                }
            } else if (keepBranch.contains(key)) {
                mergeHelper.applyKeepBranchLifecyclePreOps(
                    lc, baseDeclared, baseState.ontology(), simOntology, simShapes, branchState.ontology(), targetDiff, defaultLang, keepTarget, filtered
                );
            }
        }

        for (String shapeId : keepBranchShapeIds) {
            if (simShapes.contains(simShapes.createResource(shapeId), RDF.type, org.apache.jena.shacl.vocabulary.SHACLM.NodeShape)) {
                JsonNode rmShape = JsonNodeFactory.instance.objectNode().put("op", "removeShape").put("targetId", shapeId);
                changes.applyOperationToModels(simOntology, simShapes, rmShape, defaultLang);
                filtered.add(rmShape);
            }
        }
        for (String slot : keepBranchOntologySlots) {
            String[] pieces = slot.split("\\|", 3);
            for (JsonNode retraction : mergeHelper.synthesizeTargetSlotRetractions(simOntology, branchState.ontology(), pieces[1], pieces[2])) {
                if (!mergeHelper.isAlreadyConvergedOnSimulatedState(simOntology, simShapes, retraction, defaultLang)) {
                    changes.applyOperationToModels(simOntology, simShapes, retraction, defaultLang);
                    filtered.add(retraction);
                }
            }
        }

        Set<String> keptCreatedIris = new HashSet<>();

        for (JsonNode operation : operations) {
            String opKind = operation.path("op").asText("");
            if ("importRdfModule".equals(opKind)
                && (!keepTarget.isEmpty() || !keepTargetShapeIds.isEmpty()
                    || !droppedLifecycleEntities.isEmpty() || !droppedRenameTargets.isEmpty())) {
                Set<String> prunedEntities = new HashSet<>(droppedLifecycleEntities);
                prunedEntities.addAll(droppedRenameTargets);
                JsonNode pruned = mergeHelper.pruneKeepTargetFromModuleOp(operation, keepTarget, keepTargetShapeIds, prunedEntities);
                if (pruned != null && !mergeHelper.isAlreadyConvergedOnSimulatedState(simOntology, simShapes, pruned, defaultLang)) {
                    try {
                        changes.applyOperationToModels(simOntology, simShapes, pruned, defaultLang);
                    } catch (RuntimeException ex) {
                        LOG.debug("Simulated pruned importRdfModule deferred to preflight: {}", ex.getMessage());
                    }
                    filtered.add(pruned);
                }
                continue;
            }
            if (!droppedLifecycleEntities.isEmpty()
                && OntologyThreeWayMergeHelper.collectReferencedIris(operation).stream().anyMatch(droppedLifecycleEntities::contains)) {
                if ("renameIri".equals(opKind)) {
                    String newIri = operation.path("newIri").asText("");
                    if (!newIri.isBlank()
                        && !targetState.ontology().containsResource(targetState.ontology().createResource(newIri))) {
                        droppedRenameTargets.add(newIri);
                    }
                }
                continue;
            }
            if ("addShape".equals(opKind) || "removeShape".equals(opKind)) {
                String shapeId = "addShape".equals(opKind)
                    ? operation.path("shape").path("id").asText("")
                    : (operation.hasNonNull("targetId") ? operation.path("targetId").asText("") : operation.path("shape").path("id").asText(""));
                if (!shapeId.isBlank() && keepTargetShapeIds.contains(OntologyThreeWayMergeHelper.rootShapeIri(shapeId))) continue;
            }
            List<String> opSlots = mergeHelper.operationSlots(operation, baseState.ontology());
            if (opSlots.stream().anyMatch(slot -> keepTarget.contains(digest(slot)))) {
                if ("renameIri".equals(opKind)) {
                    String newIri = operation.path("newIri").asText("");
                    if (!newIri.isBlank()
                        && !targetState.ontology().containsResource(targetState.ontology().createResource(newIri))) {
                        droppedRenameTargets.add(newIri);
                    }
                }
                continue;
            }
            if (!"createEntity".equals(opKind) && !droppedRenameTargets.isEmpty()
                && OntologyThreeWayMergeHelper.referencesDroppedRenameTarget(operation, droppedRenameTargets, keptCreatedIris, targetState.ontology())) {
                continue;
            }
            if (mergeHelper.isAlreadyConvergedOnSimulatedState(simOntology, simShapes, operation, defaultLang)) {
                if ("createEntity".equals(opKind)) {
                    String created = operation.path("iri").asText("");
                    if (!created.isBlank()) {
                        keptCreatedIris.add(created);
                        droppedRenameTargets.remove(created);
                    }
                }
                continue;
            }
            try {
                changes.applyOperationToModels(simOntology, simShapes, operation, defaultLang);
            } catch (RuntimeException ex) {
                LOG.debug("Simulated merge operation deferred to downstream preflight: {}", ex.getMessage());
            }
            filtered.add(operation);
            if ("createEntity".equals(opKind)) {
                String created = operation.path("iri").asText("");
                if (!created.isBlank()) {
                    keptCreatedIris.add(created);
                    droppedRenameTargets.remove(created);
                }
            } else if ("renameIri".equals(opKind)) {
                String newIri = operation.path("newIri").asText("");
                if (!newIri.isBlank()) {
                    mergeHelper.replayMissingBranchStatementsForRenamedEntity(
                        simOntology, simShapes, branchState.ontology(), newIri, defaultLang, keepTarget, filtered
                    );
                }
            } else if ("mergeEntity".equals(opKind)) {
                String mergedTarget = operation.path("targetIri").asText("");
                if (!mergedTarget.isBlank()) {
                    mergeHelper.replayMissingBranchStatementsForRenamedEntity(
                        simOntology, simShapes, branchState.ontology(), mergedTarget, defaultLang, keepTarget, filtered
                    );
                }
            }
        }
        // Replay any branch statements on KEEP_BRANCH slots that were cleared during slot-wide target retraction
        for (String slot : keepBranchOntologySlots) {
            String[] pieces = slot.split("\\|", 3);
            if (pieces.length < 3 || pieces[1].isBlank() || pieces[1].startsWith("_:") || pieces[2].isBlank()) continue;
            var branchSubj = branchState.ontology().createResource(pieces[1]);
            var branchPred = branchState.ontology().createProperty(pieces[2]);
            var simSubj = simOntology.createResource(pieces[1]);
            var simPred = simOntology.createProperty(pieces[2]);
            for (Statement st : branchState.ontology().listStatements(branchSubj, branchPred, (RDFNode) null).toList()) {
                RDFNode obj = st.getObject();
                if (RDF.type.equals(branchPred) && obj.isURIResource() && ENTITY_TYPES.contains(obj.asResource().getURI())) {
                    continue;
                }
                boolean alreadyPresent = simOntology.listStatements(simSubj, simPred, (RDFNode) null).toList().stream()
                    .anyMatch(existing -> OntologyThreeWayMergeHelper.slotValueMatches(simOntology, existing.getObject(), branchState.ontology(), obj));
                if (alreadyPresent) continue;
                JsonNode addOp = OntologyThreeWayMergeHelper.buildAdditionOperation(branchState.ontology(), pieces[1], pieces[2], obj);
                if (addOp == null) continue;
                try {
                    changes.applyOperationToModels(simOntology, simShapes, addOp, defaultLang);
                    filtered.add(addOp);
                } catch (RuntimeException ex) {
                    LOG.debug("Simulated KEEP_BRANCH replay deferred to downstream preflight: {}", ex.getMessage());
                }
            }
        }
        return List.copyOf(filtered);
    }

    private List<MergeConflictResolution> resolutionRows(String mergeRequestId) {
        return jdbc.query("SELECT * FROM ontology_merge_resolutions WHERE merge_request_id=? ORDER BY confirmed_at", (rs,n) ->
            new MergeConflictResolution(rs.getString("id"), rs.getString("merge_request_id"), rs.getString("conflict_key"), rs.getString("strategy"),
                readStrings(rs.getString("selected_values_json")), rs.getString("rationale"), read(rs.getString("suggestion_json"), ConflictSuggestion.class),
                rs.getString("confirmed_by"), instant(rs,"confirmed_at")), mergeRequestId);
    }

    private OntologyModule module(String id, ProjectState state, Map<String,ModuleRow> rows) {
        ModuleRow row = rows.get(id); if (row == null) throw problem(404, "Ontology module not found");
        List<String> closure = importClosure(id, rows); List<String> diagnostics = new ArrayList<>();
        for (String imported : row.importModuleIds()) if (!rows.containsKey(imported)) diagnostics.add("Missing imported module: " + imported);
        int entities = (int) state.ontology().listStatements(null, RDF.type, (RDFNode)null).toList().stream()
            .filter(s -> s.getSubject().isURIResource() && OntologyCollaborationV2Service.inModuleNamespace(s.getSubject().getURI(), row.namespaceIri()) && s.getObject().isURIResource() && ENTITY_TYPES.contains(s.getResource().getURI())).count();
        return new OntologyModule(row.id(), row.projectId(), row.moduleKey(), row.name(), row.description(), row.ontologyIri(), row.namespaceIri(),
            row.importModuleIds(), closure, diagnostics, entities, row.status(), row.createdBy(), row.createdAt(), row.updatedAt());
    }

    private List<String> importClosure(String id, Map<String,ModuleRow> rows) {
        LinkedHashSet<String> found = new LinkedHashSet<>(); ArrayDeque<String> queue = new ArrayDeque<>(rows.get(id).importModuleIds());
        while (!queue.isEmpty()) { String next = queue.removeFirst(); if (found.add(next) && rows.containsKey(next)) queue.addAll(rows.get(next).importModuleIds()); }
        found.remove(id); return List.copyOf(found);
    }

    private void ensureNoImportCycle(String projectId) {
        Map<String,ModuleRow> rows = allModuleRows(projectId);
        for (String id : rows.keySet()) if (reaches(id, id, rows, new HashSet<>(), true)) throw problem(422, "Module import graph contains a cycle");
    }

    private boolean reaches(String origin, String current, Map<String,ModuleRow> rows, Set<String> seen, boolean first) {
        if (!first && origin.equals(current)) return true; if (!seen.add(current) || !rows.containsKey(current)) return false;
        for (String next : rows.get(current).importModuleIds()) if (reaches(origin, next, rows, seen, false)) return true;
        return false;
    }

    private void ensureImports(String projectId, String self, List<String> imports) {
        Set<String> known = allModuleRows(projectId).keySet();
        for (String value : imports) if (self.equals(value) || !known.contains(value)) throw problem(422, "Imported module does not exist in this project: " + value);
    }

    private Map<String,ModuleRow> allModuleRows(String projectId) {
        Map<String,ModuleRow> result = new LinkedHashMap<>();
        jdbc.query("SELECT * FROM ontology_modules WHERE project_id=? ORDER BY created_at", this::mapModuleRow, projectId).forEach(row -> result.put(row.id(), row));
        return result;
    }

    private OntologyBranch branch(String id) {
        BranchRow row = branchRow(id); Integer commits = jdbc.queryForObject("SELECT COUNT(*) FROM ontology_branch_commits WHERE branch_id=?", Integer.class, id);
        return new OntologyBranch(row.id(), row.projectId(), row.name(), row.description(), row.baseRevision(), row.headRevision(), row.status(), commits == null ? 0 : commits,
            row.createdBy(), row.createdAt(), row.updatedAt(), row.mergedAt());
    }

    private BranchRow branchRow(String id) {
        return jdbc.query("SELECT * FROM ontology_branches WHERE id=?", this::mapBranchRow, id).stream().findFirst().orElseThrow(() -> problem(404, "Ontology branch not found"));
    }

    private BranchRow branchRowForUpdate(String id) {
        return jdbc.query("SELECT * FROM ontology_branches WHERE id=? FOR UPDATE", this::mapBranchRow, id).stream().findFirst().orElseThrow(() -> problem(404, "Ontology branch not found"));
    }

    private OntologyBranch mapBranch(ResultSet rs, int row) throws SQLException {
        BranchRow value = mapBranchRow(rs, row);
        return new OntologyBranch(value.id(), value.projectId(), value.name(), value.description(), value.baseRevision(), value.headRevision(), value.status(), rs.getInt("commit_count"),
            value.createdBy(), value.createdAt(), value.updatedAt(), value.mergedAt());
    }

    private BranchRow mapBranchRow(ResultSet rs, int row) throws SQLException {
        return new BranchRow(rs.getString("id"), rs.getString("project_id"), rs.getString("name"), rs.getString("description"), rs.getString("base_revision"),
            rs.getString("head_revision"), rs.getString("status"), rs.getString("created_by"), instant(rs,"created_at"), instant(rs,"updated_at"), nullableInstant(rs,"merged_at"));
    }

    private BranchCommit mapCommit(ResultSet rs, int row) throws SQLException {
        return new BranchCommit(rs.getString("id"), rs.getString("branch_id"), rs.getString("parent_revision"), rs.getString("result_revision"),
            rs.getString("message"), readNodes(rs.getString("operations_json")), rs.getString("created_by"), instant(rs,"created_at"));
    }

    private MergeRequest mergeRequest(String id) {
        return jdbc.query("SELECT mr.*, b.name branch_name FROM ontology_merge_requests mr JOIN ontology_branches b ON b.id=mr.branch_id WHERE mr.id=?",
                this::mapMergeRequest, id)
            .stream().findFirst().orElseThrow(() -> problem(404, "Merge request not found"));
    }

    private MergeRequest mergeRequestForUpdate(String id) {
        return mergeRequestForUpdate(id, null);
    }

    private MergeRequest mergeRequestForUpdate(String id, String knownBranchName) {
        // Lock ONLY ontology_merge_requests (never JOIN ontology_branches with FOR UPDATE) to preserve
        // the strict global lock order: projects -> ontology_branches -> ontology_merge_requests across H2 & PG17.
        MergeRequest locked = jdbc.query(
                "SELECT * FROM ontology_merge_requests WHERE id=? FOR UPDATE",
                (rs, row) -> mapMergeRequest(rs, knownBranchName == null ? "" : knownBranchName),
                id
            ).stream().findFirst().orElseThrow(() -> problem(404, "Merge request not found"));
        if (knownBranchName != null) {
            return locked;
        }
        String branchName = jdbc.queryForObject(
            "SELECT name FROM ontology_branches WHERE id=?",
            String.class, locked.branchId()
        );
        return new MergeRequest(
            locked.id(), locked.projectId(), locked.branchId(), branchName, locked.title(), locked.description(),
            locked.sourceRevision(), locked.targetRevision(), locked.status(), locked.evidence(), locked.evidenceSha256(),
            locked.submittedBy(), locked.submittedAt(), locked.reviewedBy(), locked.reviewedAt(), locked.reviewNote(),
            locked.mergedBy(), locked.mergedAt(), locked.resultRevision(), locked.createdBy(), locked.createdAt(), locked.updatedAt()
        );
    }

    private MergeRequest mapMergeRequest(ResultSet rs, int row) throws SQLException {
        return mapMergeRequest(rs, rs.getString("branch_name"));
    }

    private MergeRequest mapMergeRequest(ResultSet rs, String branchName) throws SQLException {
        return new MergeRequest(rs.getString("id"), rs.getString("project_id"), rs.getString("branch_id"), branchName, rs.getString("title"), rs.getString("description"),
            rs.getString("source_revision"), rs.getString("target_revision"), rs.getString("status"), read(rs.getString("evidence_json"), MergeEvidence.class), rs.getString("evidence_sha256"),
            rs.getString("submitted_by"), nullableInstant(rs,"submitted_at"), rs.getString("reviewed_by"), nullableInstant(rs,"reviewed_at"), rs.getString("review_note"),
            rs.getString("merged_by"), nullableInstant(rs,"merged_at"), rs.getString("result_revision"), rs.getString("created_by"), instant(rs,"created_at"), instant(rs,"updated_at"));
    }

    private TermReviewBatch termReviewBatch(String id) {
        return jdbc.query("SELECT * FROM ontology_term_review_batches WHERE id=?", this::mapTermReviewBatch, id)
            .stream().findFirst().orElseThrow(() -> problem(404, "Term review batch not found"));
    }

    private TermReviewBatch mapTermReviewBatch(ResultSet rs, int row) throws SQLException {
        return new TermReviewBatch(rs.getString("id"), rs.getString("project_id"), rs.getString("module_id"),
            rs.getString("name"), rs.getString("description"), rs.getString("revision"), rs.getString("status"), readTerms(rs.getString("terms_json")), rs.getString("evidence_sha256"),
            rs.getString("submitted_by"), nullableInstant(rs,"submitted_at"), rs.getString("reviewed_by"), nullableInstant(rs,"reviewed_at"), rs.getString("review_note"),
            rs.getString("created_by"), instant(rs,"created_at"), instant(rs,"updated_at"));
    }

    private TermSnapshot termSnapshot(ProjectState state, String iri, String moduleId) {
        var resource = state.ontology().createResource(iri); if (!state.ontology().containsResource(resource)) throw problem(422, "Term does not exist at review revision: " + iri);
        String label = state.ontology().listObjectsOfProperty(resource, RDFS.label).toList().stream().filter(RDFNode::isLiteral).map(value -> value.asLiteral().getLexicalForm()).findFirst().orElse(shortIri(iri));
        String type = state.ontology().listObjectsOfProperty(resource, RDF.type).toList().stream().filter(RDFNode::isURIResource).map(value -> value.asResource().getURI()).filter(ENTITY_TYPES::contains).findFirst().map(OntologyCollaborationService::shortIri).orElse("Resource");
        boolean deprecated = state.ontology().contains(resource, OWL2.deprecated, state.ontology().createTypedLiteral(true));
        return new TermSnapshot(iri, label, type, blank(moduleId) ? null : moduleId, deprecated);
    }

    private ModuleRow mapModuleRow(ResultSet rs, int row) throws SQLException {
        return new ModuleRow(rs.getString("id"), rs.getString("project_id"), rs.getString("module_key"), rs.getString("name"), rs.getString("description"),
            rs.getString("ontology_iri"), rs.getString("namespace_iri"), readStrings(rs.getString("import_module_ids_json")), rs.getString("status"),
            rs.getString("created_by"), instant(rs,"created_at"), instant(rs,"updated_at"));
    }

    private int count(Model model, String predicate) { return (int) model.listStatements(null, model.createProperty(predicate), (RDFNode)null).toList().size(); }
    private int typed(Model model, String type) { return (int) model.listStatements(null, RDF.type, model.createResource(type)).toList().size(); }
    private static String shortIri(String iri) { int split = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/')); return split >= 0 ? iri.substring(split + 1) : iri; }
    private static String id(String kind) { return "urn:" + kind + ":" + UUID.randomUUID(); }
    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static void requireText(String value, String field) { if (blank(value)) throw problem(422, field + " is required"); }
    private static void requireIri(String value, String field) { requireText(value, field); if (!(value.startsWith("http://") || value.startsWith("https://") || value.startsWith("urn:"))) throw problem(422, field + " must be an absolute IRI"); }
    private static List<String> clean(List<String> values) { return values == null ? List.of() : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).distinct().toList(); }
    private static OntologyCollaborationException problem(int status, String message) { return new OntologyCollaborationException(status, message); }
    private static OffsetDateTime at(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet rs, String name) throws SQLException { return rs.getObject(name, OffsetDateTime.class).toInstant(); }
    private static Instant nullableInstant(ResultSet rs, String name) throws SQLException { OffsetDateTime value = rs.getObject(name, OffsetDateTime.class); return value == null ? null : value.toInstant(); }
    private String write(Object value) { try { return json.writeValueAsString(value); } catch (Exception error) { throw new IllegalStateException(error); } }
    private <T> T read(String value, Class<T> type) { try { return json.readValue(value, type); } catch (Exception error) { throw new IllegalStateException(error); } }
    private List<String> readStrings(String value) { try { return json.readValue(value, new TypeReference<List<String>>() {}); } catch (Exception error) { throw new IllegalStateException(error); } }
    private List<JsonNode> readNodes(String value) { try { return json.readValue(value, new TypeReference<List<JsonNode>>() {}); } catch (Exception error) { throw new IllegalStateException(error); } }
    private List<TermSnapshot> readTerms(String value) { try { return json.readValue(value, new TypeReference<List<TermSnapshot>>() {}); } catch (Exception error) { throw new IllegalStateException(error); } }
    private static String digest(String value) { return OntologyThreeWayMergeHelper.digest(value); }

    private record ModuleRow(String id,String projectId,String moduleKey,String name,String description,String ontologyIri,String namespaceIri,List<String> importModuleIds,String status,String createdBy,Instant createdAt,Instant updatedAt) {}
    private record BranchRow(String id,String projectId,String name,String description,String baseRevision,String headRevision,String status,String createdBy,Instant createdAt,Instant updatedAt,Instant mergedAt) {}
    private record DlProfile(Boolean compliant,List<String> violations) {}
}
