// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.governance;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.collaboration.CollaborationService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.quality.QualityGovernanceService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;

@Service
public class ReviewService {
    private final ReviewRepository repository;
    private final ProjectService projects;
    private final QualityGovernanceService quality;
    private final AuditService audit;
    private final CollaborationService collaboration;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final ProjectAccessService access;

    @Autowired
    public ReviewService(
        ReviewRepository repository,
        ProjectService projects,
        QualityGovernanceService quality,
        AuditService audit,
        CollaborationService collaboration,
        JdbcTemplate jdbc,
        PlatformTransactionManager transactionManager,
        ProjectAccessService access
    ) {
        this.repository = repository;
        this.projects = projects;
        this.quality = quality;
        this.audit = audit;
        this.collaboration = collaboration;
        this.jdbc = jdbc;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.access = access;
    }

    public ReviewService(
        ReviewRepository repository,
        ProjectService projects,
        QualityGovernanceService quality,
        AuditService audit,
        CollaborationService collaboration,
        JdbcTemplate jdbc,
        PlatformTransactionManager transactionManager
    ) {
        this(repository, projects, quality, audit, collaboration, jdbc, transactionManager, null);
    }

    public ReviewService(ReviewRepository repository, ProjectService projects, QualityGovernanceService quality, AuditService audit, CollaborationService collaboration, JdbcTemplate jdbc) {
        this(repository, projects, quality, audit, collaboration, jdbc, null, null);
    }

    public ReviewService(ReviewRepository repository, ProjectService projects, QualityGovernanceService quality, AuditService audit, CollaborationService collaboration) {
        this(repository, projects, quality, audit, collaboration, null, null, null);
    }

    public ReviewState submit(String projectId, String revision, String submittedBy) {
        var current = projects.get(projectId);
        if (!current.revision().equals(revision)) throw new ReviewRejectedException("Only the current revision can be submitted for review");
        if (repository.hasPending(projectId, revision)) throw new ReviewRejectedException("A pending review already exists for this revision");
        var report = quality.runGate(projectId, current, submittedBy);
        if (!"PASSED".equals(report.status())) throw new ReviewRejectedException("Revision does not pass quality policy v" + report.policyVersion() + "; blockers=" + report.blockerCount());

        return inTx(() -> {
            var locked = projects.lockAndGet(projectId);
            requireRoleUnderLock(projectId, submittedBy, ProjectRole.MODELER);
            if (!locked.revision().equals(revision)) {
                throw new ReviewRejectedException("Only the current revision can be submitted for review");
            }
            if (repository.hasPending(projectId, revision)) {
                throw new ReviewRejectedException("A pending review already exists for this revision");
            }
            ReviewState review = new ReviewState(
                "urn:review:" + UUID.randomUUID(), projectId, revision, ReviewStatus.PENDING,
                submittedBy, null, null, Instant.now(), null
            );
            repository.insert(review);
            audit.record(projectId, "review.submitted", submittedBy, review.id(), revision, "Revision submitted for review");
            return review;
        });
    }

    private <T> T inTx(Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    @Transactional
    public ReviewState decide(String reviewId, String decision, String decidedBy, String reason) {
        ReviewState initial = get(reviewId);
        projects.lockAndGet(initial.projectId());
        requireRoleUnderLock(initial.projectId(), decidedBy, ProjectRole.REVIEWER);
        ReviewState current = get(reviewId);
        if (current.status() != ReviewStatus.PENDING) throw new ReviewRejectedException("Review has already been decided");
        boolean practiceTier = "PRACTICE".equals(projects.governanceTier(current.projectId()));
        boolean selfApproval = current.submittedBy().equals(decidedBy);
        if (!practiceTier && selfApproval) throw new ReviewRejectedException("Submitter cannot approve or reject their own review");
        if (!practiceTier && authoredRevision(current.projectId(), current.revision(), decidedBy)) {
            throw new ReviewRejectedException("Revision author cannot approve or reject their own changes in STANDARD governance tier");
        }
        ReviewStatus status = parseDecision(decision);
        if (status == ReviewStatus.REJECTED && (reason == null || reason.isBlank())) {
            throw new ReviewRejectedException("A rejection reason is required");
        }
        Instant decidedAt = Instant.now();
        if (!repository.decide(reviewId, status, decidedBy, reason, decidedAt)) {
            throw new ReviewRejectedException("Review decision conflict");
        }
        ReviewState decided = new ReviewState(
            current.id(), current.projectId(), current.revision(), status, current.submittedBy(),
            decidedBy, reason, current.createdAt(), decidedAt
        );
        String causeId = audit.latestEventIdOfSubject(current.projectId(), reviewId, "review.submitted");
        String decisionDetail = (reason == null ? "Review " + status.toString().toLowerCase(java.util.Locale.ROOT) : reason)
            + (practiceTier && selfApproval ? " (PRACTICE tier solo sign-off: weaker governance assurance than two-person STANDARD review)" : "");
        audit.recordCaused(
            current.projectId(), status == ReviewStatus.APPROVED ? "review.approved" : "review.rejected",
            decidedBy, reviewId, current.revision(), decisionDetail, causeId
        );
        if (status == ReviewStatus.REJECTED) collaboration.upsertAutomated(
            current.projectId(), "review-rejected:" + reviewId, "Address rejected ontology revision", reason,
            "ONTOLOGY_CHANGE", reviewId, "Review " + reviewId, "/releases?review=" + encoded(reviewId),
            "HIGH", current.submittedBy(), decidedBy
        );
        return decided;
    }

    private void requireRoleUnderLock(String projectId, String actorId, ProjectRole... accepted) {
        if (access == null || actorId == null || actorId.isBlank()) return;
        if (jdbc != null) {
            Boolean isMember = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM project_members WHERE project_id = ? AND actor_id = ?)",
                Boolean.class, projectId, actorId
            );
            if (!Boolean.TRUE.equals(isMember)) {
                throw new AccessDeniedException(403, "Actor is not a member of this project");
            }
        }
        Set<ProjectRole> roles = access.roles(projectId, actorId);
        if (roles.contains(ProjectRole.OWNER)) return;
        for (ProjectRole role : accepted) {
            if (roles.contains(role)) return;
        }
        throw new AccessDeniedException(403, "Project role required: " + List.of(accepted));
    }

    public ReviewState get(String id) {
        return repository.findById(id).orElseThrow(() -> new ReviewRejectedException("Review not found"));
    }

    public List<ReviewState> list(String projectId) {
        return repository.findByProject(projectId);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private boolean authoredRevision(String projectId, String revision, String actorId) {
        return hasAuthoredLineage(projectId, revision, actorId);
    }

    public boolean hasAuthoredLineage(String projectId, String revision, String actorId) {
        return hasAuthoredLineage(this.jdbc, projectId, revision, actorId);
    }

    public static boolean hasAuthoredLineage(JdbcTemplate jdbc, String projectId, String revision, String actorId) {
        if (jdbc == null || projectId == null || projectId.isBlank()
            || revision == null || revision.isBlank()
            || actorId == null || actorId.isBlank()) {
            return false;
        }
        String bareActor = actorId.startsWith("urn:actor:") ? actorId.substring("urn:actor:".length()) : actorId;
        String urnActor = "urn:actor:" + bareActor;

        // Post-approval activity check: even if revision is already in approvedBaseline,
        // a restore or historical backfill on that revision after its latest approval must NOT hide the actor from SoD.
        if (hasPostApprovalActivityByActor(jdbc, projectId, revision, bareActor, urnActor)) {
            return true;
        }

        Set<String> approvedBaseline = new HashSet<>(jdbc.queryForList(
            "SELECT revision FROM reviews WHERE project_id = ? AND status = 'APPROVED'",
            String.class, projectId
        ));
        approvedBaseline.addAll(jdbc.queryForList(
            "SELECT revision FROM releases WHERE project_id = ?",
            String.class, projectId
        ));

        Set<String> visited = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(revision);
        visited.add(revision);
        while (!queue.isEmpty() && visited.size() <= 500) {
            String rev = queue.removeFirst();
            Boolean authoredChangeSet = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM change_sets WHERE project_id = ? AND result_revision = ? AND (actor_id = ? OR actor_id = ?))",
                Boolean.class, projectId, rev, bareActor, urnActor
            );
            if (Boolean.TRUE.equals(authoredChangeSet)) return true;

            // Inspect ChangeSet payload source metadata for branch commits, merge resolutions, and AI proposals
            List<String> payloads = jdbc.queryForList(
                "SELECT payload FROM change_sets WHERE project_id = ? AND result_revision = ?",
                String.class, projectId, rev
            );
            for (String rawPayload : payloads) {
                if (authoredViaChangeSetSource(jdbc, projectId, rev, rawPayload, bareActor, urnActor)) {
                    return true;
                }
            }

            Boolean authoredRewrite = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ontology_reference_rewrites WHERE project_id = ? AND result_revision = ? AND (applied_by = ? OR applied_by = ?))",
                Boolean.class, projectId, rev, bareActor, urnActor
            );
            if (Boolean.TRUE.equals(authoredRewrite)) return true;

            Boolean authoredAudit = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM audit_events WHERE project_id = ? AND revision = ? AND (actor_id = ? OR actor_id = ?) " +
                "AND event_type IN ('changeset.applied', 'ontology.imported', 'project.revision.restored'))",
                Boolean.class, projectId, rev, bareActor, urnActor
            );
            if (Boolean.TRUE.equals(authoredAudit)) return true;

            List<String> parents = new ArrayList<>(jdbc.queryForList(
                "SELECT DISTINCT base_revision FROM change_sets WHERE project_id = ? AND result_revision = ?",
                String.class, projectId, rev
            ));
            parents.addAll(jdbc.queryForList(
                "SELECT DISTINCT base_revision FROM ontology_reference_rewrites WHERE project_id = ? AND result_revision = ?",
                String.class, projectId, rev
            ));
            for (String parent : parents) {
                if (parent == null || parent.isBlank()) continue;
                if (hasPostApprovalActivityByActor(jdbc, projectId, parent, bareActor, urnActor)) {
                    return true;
                }
                if (!approvedBaseline.contains(parent) && visited.add(parent)) {
                    queue.addLast(parent);
                }
            }
        }
        return false;
    }

    private static boolean hasPostApprovalActivityByActor(
        JdbcTemplate jdbc, String projectId, String revision, String bareActor, String urnActor
    ) {
        OffsetDateTime lastApprovedAt = jdbc.queryForObject(
            "SELECT MAX(decided_at) FROM reviews WHERE project_id = ? AND revision = ? AND status = 'APPROVED'",
            OffsetDateTime.class, projectId, revision
        );
        if (lastApprovedAt == null) {
            lastApprovedAt = jdbc.queryForObject(
                "SELECT MAX(created_at) FROM releases WHERE project_id = ? AND revision = ?",
                OffsetDateTime.class, projectId, revision
            );
        }
        if (lastApprovedAt != null) {
            Boolean restoredAfterApproval = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM audit_events WHERE project_id = ? AND revision = ? " +
                "AND event_type = 'project.revision.restored' AND (actor_id = ? OR actor_id = ?) AND occurred_at > ?)",
                Boolean.class, projectId, revision, bareActor, urnActor, lastApprovedAt
            );
            if (Boolean.TRUE.equals(restoredAfterApproval)) {
                return true;
            }
            Boolean backfilledAfterApproval = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM change_sets WHERE project_id = ? AND base_revision = ? AND result_revision = ? " +
                "AND (actor_id = ? OR actor_id = ?) AND created_at > ?)",
                Boolean.class, projectId, revision, revision, bareActor, urnActor, lastApprovedAt
            );
            if (Boolean.TRUE.equals(backfilledAfterApproval)) {
                return true;
            }
            List<String> backfillPayloads = jdbc.queryForList(
                "SELECT payload FROM change_sets WHERE project_id = ? AND base_revision = ? AND result_revision = ? AND created_at > ?",
                String.class, projectId, revision, revision, lastApprovedAt
            );
            for (String rawPayload : backfillPayloads) {
                if (authoredViaChangeSetSource(jdbc, projectId, revision, rawPayload, bareActor, urnActor)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean authoredViaChangeSetSource(
        JdbcTemplate jdbc, String projectId, String revision, String rawPayload, String bareActor, String urnActor
    ) {
        if (rawPayload == null || rawPayload.isBlank()) return false;
        JsonNode root;
        try {
            root = JSON.readTree(rawPayload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException corrupt) {
            // Fail closed on corrupt ChangeSet metadata so separation-of-duties checks cannot be bypassed.
            return true;
        }
        JsonNode source = root.path("source");
        if (!source.isObject()) return false;

        if (source.hasNonNull("branchId")) {
            String branchId = source.get("branchId").asText("");
            if (!branchId.isBlank()) {
                Boolean authoredCommit = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM ontology_branch_commits WHERE branch_id = ? AND (created_by = ? OR created_by = ?))",
                    Boolean.class, branchId, bareActor, urnActor
                );
                if (Boolean.TRUE.equals(authoredCommit)) return true;
            }
        }
        if (source.hasNonNull("mergeRequestId")) {
            String mrId = source.get("mergeRequestId").asText("");
            if (!mrId.isBlank()) {
                Boolean confirmedResolution = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM ontology_merge_resolutions WHERE merge_request_id = ? AND (confirmed_by = ? OR confirmed_by = ?))",
                    Boolean.class, mrId, bareActor, urnActor
                );
                if (Boolean.TRUE.equals(confirmedResolution)) return true;
            }
        }
        String proposalId = source.hasNonNull("proposalId") ? source.get("proposalId").asText("") : "";
        if (proposalId.isBlank() && "ai".equals(source.path("kind").asText(""))) {
            List<String> appliedProposals = jdbc.queryForList(
                "SELECT subject_id FROM audit_events WHERE project_id = ? AND revision = ? AND event_type = 'ai.proposal.applied'",
                String.class, projectId, revision
            );
            for (String pid : appliedProposals) {
                if (authoredAiProposal(jdbc, pid, bareActor, urnActor)) return true;
            }
        } else if (!proposalId.isBlank()) {
            if (authoredAiProposal(jdbc, proposalId, bareActor, urnActor)) return true;
        }
        String extractionBatchId = source.hasNonNull("extractionBatchId")
            ? source.get("extractionBatchId").asText("")
            : (source.hasNonNull("batchId") ? source.get("batchId").asText("") : "");
        String sourceKind = source.path("kind").asText("");
        if (extractionBatchId.isBlank()
            && ("document-evidence".equals(sourceKind) || "document_candidate".equals(sourceKind))) {
            List<String> appliedBatches = jdbc.queryForList(
                "SELECT subject_id FROM audit_events WHERE project_id = ? AND revision = ? AND event_type = 'document.extraction-batch-applied'",
                String.class, projectId, revision
            );
            for (String bid : appliedBatches) {
                if (authoredDocumentExtractionBatch(jdbc, bid, bareActor, urnActor)) return true;
            }
        } else if (!extractionBatchId.isBlank()) {
            if (authoredDocumentExtractionBatch(jdbc, extractionBatchId, bareActor, urnActor)) return true;
        }
        return false;
    }

    private static boolean authoredDocumentExtractionBatch(
        JdbcTemplate jdbc, String batchId, String bareActor, String urnActor
    ) {
        Boolean createdBatch = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM document_extraction_batches WHERE id = ? AND (created_by = ? OR created_by = ?))",
            Boolean.class, batchId, bareActor, urnActor
        );
        if (Boolean.TRUE.equals(createdBatch)) return true;
        Boolean decidedCandidate = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM document_semantic_candidates WHERE batch_id = ? AND (decided_by = ? OR decided_by = ?))",
            Boolean.class, batchId, bareActor, urnActor
        );
        if (Boolean.TRUE.equals(decidedCandidate)) return true;
        Boolean decidedHistory = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM document_candidate_decisions d " +
            "JOIN document_semantic_candidates c ON c.id = d.candidate_id " +
            "WHERE c.batch_id = ? AND (d.decided_by = ? OR d.decided_by = ?))",
            Boolean.class, batchId, bareActor, urnActor
        );
        return Boolean.TRUE.equals(decidedHistory);
    }

    private static boolean authoredAiProposal(JdbcTemplate jdbc, String proposalId, String bareActor, String urnActor) {
        Boolean createdProposal = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM ai_change_proposals WHERE id = ? AND (created_by = ? OR created_by = ?))",
            Boolean.class, proposalId, bareActor, urnActor
        );
        if (Boolean.TRUE.equals(createdProposal)) return true;
        Boolean decidedOrEditedItem = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM ai_change_proposal_items WHERE proposal_id = ? " +
            "AND (decided_by = ? OR decided_by = ? OR edited_by = ? OR edited_by = ?))",
            Boolean.class, proposalId, bareActor, urnActor, bareActor, urnActor
        );
        return Boolean.TRUE.equals(decidedOrEditedItem);
    }

    private static ReviewStatus parseDecision(String decision) {
        if (decision == null) throw new ReviewRejectedException("Decision is required");
        return switch (decision.toLowerCase(Locale.ROOT)) {
            case "approve" -> ReviewStatus.APPROVED;
            case "reject" -> ReviewStatus.REJECTED;
            default -> throw new ReviewRejectedException("Decision must be approve or reject");
        };
    }

    private static String encoded(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
