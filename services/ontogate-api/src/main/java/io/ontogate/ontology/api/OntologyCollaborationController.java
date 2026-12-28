// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.collaboration.OntologyCollaborationModels.*;

import java.util.List;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.collaboration.OntologyCollaborationService;
import io.ontogate.ontology.collaboration.OntologyCollaborationV2Service;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class OntologyCollaborationController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";
    private final OntologyCollaborationService collaboration;
    private final OntologyCollaborationV2Service collaborationV2;
    private final ActorResolver actors;

    public OntologyCollaborationController(OntologyCollaborationService collaboration, OntologyCollaborationV2Service collaborationV2, ActorResolver actors) {
        this.collaboration = collaboration;
        this.collaborationV2 = collaborationV2;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/ontology-collaboration")
    CollaborationOverview overview(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.overview(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/ontology-modules")
    ResponseEntity<OntologyModule> createModule(@PathVariable String projectId, @RequestBody ModuleInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaboration.createModule(projectId, input, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/projects/{projectId}/ontology-modules")
    List<OntologyModule> modules(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.modules(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/ontology-branches")
    ResponseEntity<OntologyBranch> createBranch(@PathVariable String projectId, @RequestBody BranchInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaboration.createBranch(projectId, input, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/projects/{projectId}/ontology-branches")
    List<OntologyBranch> branches(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.branches(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-branches/{branchId}/commits")
    ResponseEntity<BranchCommit> commit(@PathVariable String branchId, @RequestBody BranchCommitInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaboration.commit(branchId, input, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/ontology-branches/{branchId}/commits")
    List<BranchCommit> commits(@PathVariable String branchId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.commits(branchId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-branches/{branchId}/merge-requests")
    ResponseEntity<MergeRequest> createMergeRequest(@PathVariable String branchId, @RequestBody MergeRequestInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaboration.createMergeRequest(branchId, input, actors.resolve(actorId, actorName)));
    }

    @PostMapping("/ontology-merge-requests/{mergeRequestId}/submission")
    MergeRequest submit(@PathVariable String mergeRequestId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.submitMergeRequest(mergeRequestId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-merge-requests/{mergeRequestId}/decision")
    MergeRequest decide(@PathVariable String mergeRequestId, @Valid @RequestBody MergeDecisionInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.decideMergeRequest(mergeRequestId, input, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-merge-requests/{mergeRequestId}/merge")
    MergeRequest merge(@PathVariable String mergeRequestId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.merge(mergeRequestId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/ontology-merge-requests")
    List<MergeRequest> mergeRequests(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.mergeRequests(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/term-review-batches")
    ResponseEntity<TermReviewBatch> createTermReview(@PathVariable String projectId, @RequestBody TermReviewBatchInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaboration.createTermReviewBatch(projectId, input, actors.resolve(actorId, actorName)));
    }

    @PostMapping("/term-review-batches/{batchId}/submission")
    TermReviewBatch submitTermReview(@PathVariable String batchId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.submitTermReviewBatch(batchId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/term-review-batches/{batchId}/decision")
    TermReviewBatch decideTermReview(@PathVariable String batchId, @Valid @RequestBody TermDecisionInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.decideTermReviewBatch(batchId, input, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/term-review-batches")
    List<TermReviewBatch> termReviewBatches(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.termReviewBatches(projectId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/owl-expert-profile")
    OwlExpertProfile owlExpertProfile(@PathVariable String projectId, @RequestParam(required=false) String revision,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.owlExpertProfile(projectId, revision, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/ontology-edit-leases")
    ResponseEntity<EditLease> acquireLease(@PathVariable String projectId, @RequestBody EditLeaseInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaborationV2.acquireLease(projectId, input, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/projects/{projectId}/ontology-edit-leases")
    List<EditLease> leases(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaborationV2.leases(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-edit-leases/{leaseId}/renewal")
    EditLease renewLease(@PathVariable String leaseId, @RequestParam(required=false) Integer ttlSeconds,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaborationV2.renewLease(leaseId, ttlSeconds, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-edit-leases/{leaseId}/release")
    EditLease releaseLease(@PathVariable String leaseId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaborationV2.releaseLease(leaseId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-merge-requests/{mergeRequestId}/conflict-resolutions")
    MergeRequest resolveConflict(@PathVariable String mergeRequestId, @RequestBody MergeConflictResolutionInput input,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.resolveMergeConflict(mergeRequestId, input, actors.resolve(actorId, actorName));
    }

    @GetMapping("/ontology-merge-requests/{mergeRequestId}/conflict-resolutions")
    List<MergeConflictResolution> conflictResolutions(@PathVariable String mergeRequestId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaboration.mergeConflictResolutions(mergeRequestId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/ontology-modules/{moduleId}/releases")
    ResponseEntity<OntologyModuleRelease> publishModule(@PathVariable String projectId, @PathVariable String moduleId,
        @RequestBody ModuleReleaseInput input, @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaborationV2.publishModule(projectId, moduleId, input, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/projects/{projectId}/ontology-module-releases")
    List<OntologyModuleRelease> moduleReleases(@PathVariable String projectId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaborationV2.releases(projectId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/ontology-module-releases/{releaseId}/package")
    ModulePackageDownload modulePackage(@PathVariable String releaseId,
        @RequestHeader(name=ACTOR_ID, required=false) String actorId, @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return collaborationV2.download(releaseId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/ontology-module-releases/{releaseId}/installations")
    ResponseEntity<OntologyModuleInstallation> installModule(@PathVariable String releaseId, @RequestParam String targetProjectId,
        @RequestBody ModuleInstallInput input, @RequestHeader(name=ACTOR_ID, required=false) String actorId,
        @RequestHeader(name=ACTOR_NAME, required=false) String actorName) {
        return ResponseEntity.status(201).body(collaborationV2.install(releaseId, targetProjectId, input, actors.resolve(actorId, actorName)));
    }
}
