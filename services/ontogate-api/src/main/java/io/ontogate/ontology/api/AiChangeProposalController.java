// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.changes.AiChangeProposalModels.AppliedProposal;
import io.ontogate.ontology.changes.AiChangeProposalModels.Proposal;
import io.ontogate.ontology.changes.AiChangeProposalService;
import io.ontogate.ontology.changes.AiChangeProposalService.ProposalPreflight;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class AiChangeProposalController {
    private final AiChangeProposalService proposals;
    private final ActorResolver actors;

    public AiChangeProposalController(AiChangeProposalService proposals, ActorResolver actors) {
        this.proposals = proposals;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/ai-change-proposals")
    public List<Proposal> list(@PathVariable String projectId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName) {
        return proposals.list(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/ai-change-proposals")
    public ResponseEntity<Proposal> create(@PathVariable String projectId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName, @Valid @RequestBody CreateProposalRequest request) {
        return ResponseEntity.status(201).body(proposals.create(
            projectId, request.baseRevision(), request.title(), request.instruction(),
            request.model(), request.evidence(), request.operations(), request.connectionId(),
            actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/projects/{projectId}/ai-change-proposals/preflight")
    public ProposalPreflight preflight(@PathVariable String projectId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName, @Valid @RequestBody PreflightProposalRequest request) {
        return proposals.preflight(projectId, request.baseRevision(), request.operations(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/ai-change-proposal-items/{itemId}/decision")
    public Proposal decide(@PathVariable String itemId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName, @Valid @RequestBody DecideItemRequest request) {
        return proposals.decide(itemId, request.accepted(), request.reason(), actors.resolve(actorId, actorName));
    }

    @PutMapping("/ai-change-proposal-items/{itemId}")
    public Proposal edit(@PathVariable String itemId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName, @Valid @RequestBody EditItemRequest request) {
        return proposals.edit(itemId, request.operation(), request.rationale(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/ai-change-proposals/{proposalId}/decisions")
    public Proposal decideBatch(@PathVariable String proposalId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName, @Valid @RequestBody BatchDecisionRequest request) {
        return proposals.decideBatch(proposalId, request.itemIds(), request.accepted(), request.reason(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/ai-change-proposals/{proposalId}/apply")
    public AppliedProposal apply(@PathVariable String proposalId, @RequestHeader(value = "X-Actor-Id", required = false) String actorId, @RequestHeader(value = "X-Actor-Name", required = false) String actorName) {
        return proposals.apply(proposalId, actors.resolve(actorId, actorName));
    }

    public record CreateProposalRequest(
        @NotBlank String baseRevision,
        @NotBlank String title,
        @NotBlank String instruction,
        @NotBlank String model,
        @NotEmpty List<@NotBlank String> evidence,
        List<JsonNode> operations,
        String connectionId
    ) {
        public CreateProposalRequest(String baseRevision, String title, String instruction, String model, List<String> evidence, List<JsonNode> operations) {
            this(baseRevision, title, instruction, model, evidence, operations, null);
        }
    }
    public record PreflightProposalRequest(@NotBlank String baseRevision, @NotEmpty List<JsonNode> operations) {}
    public record DecideItemRequest(@NotNull Boolean accepted, String reason) {}
    public record BatchDecisionRequest(List<String> itemIds, @NotNull Boolean accepted, String reason) {}
    public record EditItemRequest(JsonNode operation, @NotBlank String rationale) {}
}
