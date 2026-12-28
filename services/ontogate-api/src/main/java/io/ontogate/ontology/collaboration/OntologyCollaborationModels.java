// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;

public final class OntologyCollaborationModels {
    private OntologyCollaborationModels() {}

    public record ModuleInput(String moduleKey, String name, String description, String ontologyIri,
                              String namespaceIri, List<String> importModuleIds) {}
    public record OntologyModule(String id, String projectId, String moduleKey, String name, String description,
                                 String ontologyIri, String namespaceIri, List<String> importModuleIds,
                                 List<String> importClosureModuleIds, List<String> diagnostics, int entityCount,
                                 String status, String createdBy, Instant createdAt, Instant updatedAt) {}

    public record BranchInput(String name, String description, String baseRevision) {}
    public record OntologyBranch(String id, String projectId, String name, String description, String baseRevision,
                                 String headRevision, String status, int commitCount, String createdBy,
                                 Instant createdAt, Instant updatedAt, Instant mergedAt) {}
    public record BranchCommitInput(String baseRevision, String message, List<JsonNode> operations) {}
    public record BranchCommit(String id, String branchId, String parentRevision, String resultRevision,
                               String message, List<JsonNode> operations, String createdBy, Instant createdAt) {}

    public record MergeRequestInput(String title, String description) {}
    public record MergeDecisionInput(@NotNull Boolean approved, String note) {}
    public record EditLeaseInput(String termIri, String component, String branchId,
                                 String expectedRevision, Integer ttlSeconds) {}
    public record EditLease(String id, String projectId, String branchId, String termIri, String component,
                            String expectedRevision, String ownerId, String ownerName, String status,
                            Instant acquiredAt, Instant expiresAt, Instant releasedAt, boolean ownedByRequester) {}

    public record ConflictSuggestion(String strategy, List<String> selectedValues, double confidence,
                                     String explanation, boolean safeForAutomaticApplication) {}
    public record MergeConflictResolutionInput(String conflictKey, String strategy,
                                               List<String> selectedValues, String rationale) {}
    public record MergeConflictResolution(String id, String mergeRequestId, String conflictKey, String strategy,
                                          List<String> selectedValues, String rationale,
                                          ConflictSuggestion suggestion, String confirmedBy, Instant confirmedAt) {}
    public record MergeConflict(String component, String subject, String predicate,
                                List<String> branchValues, List<String> targetValues, String guidance,
                                String conflictKey, List<ConflictSuggestion> suggestions,
                                MergeConflictResolution resolution) {}
    public record MergeEvidence(int branchAdded, int branchRemoved, int targetAdded, int targetRemoved,
                                Map<String,Integer> categoryCounts, List<MergeConflict> conflicts,
                                boolean targetAdvanced, String validationStatus, List<String> diagnostics) {}
    public record MergeRequest(String id, String projectId, String branchId, String branchName, String title,
                               String description, String sourceRevision, String targetRevision, String status,
                               MergeEvidence evidence, String evidenceSha256, String submittedBy, Instant submittedAt,
                               String reviewedBy, Instant reviewedAt, String reviewNote, String mergedBy,
                               Instant mergedAt, String resultRevision, String createdBy, Instant createdAt,
                               Instant updatedAt) {}

    public record TermReviewBatchInput(String moduleId, String name, String description, String revision,
                                       List<String> termIris) {}
    public record TermDecisionInput(@NotNull Boolean approved, String note) {}
    public record TermSnapshot(String iri, String label, String entityType, String moduleId, boolean deprecated) {}
    public record TermReviewBatch(String id, String projectId, String moduleId, String name, String description,
                                  String revision, String status, List<TermSnapshot> terms, String evidenceSha256,
                                  String submittedBy, Instant submittedAt, String reviewedBy, Instant reviewedAt,
                                  String reviewNote, String createdBy, Instant createdAt, Instant updatedAt) {}

    public record ModuleReleaseInput(String version, String releaseNote) {}
    public record ModulePackageManifest(String specVersion, String moduleKey, String moduleName, String version,
                                        String ontologyIri, String namespaceIri, List<String> importedOntologyIris,
                                        String sourceRevision, int statementCount, String contentSha256,
                                        String releaseNote) {}
    public record OntologyModuleRelease(String id, String projectId, String moduleId, String version,
                                        String sourceRevision, String status, ModulePackageManifest manifest,
                                        String packageSha256, int statementCount, String publishedBy,
                                        Instant publishedAt) {}
    public record ModulePackageDownload(OntologyModuleRelease release, String mediaType, String ontologyTurtle) {}
    public record ModuleInstallInput(String expectedRevision) {}
    public record OntologyModuleInstallation(String id, String releaseId, String targetProjectId,
                                             String baseRevision, String resultRevision, String status,
                                             String installedBy, Instant installedAt) {}

    public record OwlExpertProfile(String projectId, String revision, int ontologyStatementCount,
                                   int shapeStatementCount, int classCount, int objectPropertyCount,
                                   int datatypePropertyCount, int annotationPropertyCount, int individualCount,
                                   int importCount, int anonymousNodeCount, Map<String,Integer> axiomCounts,
                                   List<String> ontologyIris, List<String> importedOntologyIris,
                                   List<String> profileSignals, List<String> diagnostics,
                                   Boolean owl2DlCompliant, int owl2DlViolationCount,
                                   List<String> owl2DlViolations, String owl2DlAssessmentMode,
                                   String complexityTier) {}

    public record CollaborationOverview(String projectId, String currentRevision, List<OntologyModule> modules,
                                        List<OntologyBranch> branches, List<MergeRequest> mergeRequests,
                                        List<TermReviewBatch> termReviewBatches, OwlExpertProfile owlExpertProfile,
                                        List<EditLease> editLeases, List<OntologyModuleRelease> moduleReleases,
                                        Map<String,Integer> counts) {}
}
