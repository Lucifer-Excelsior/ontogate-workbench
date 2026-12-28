// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

public final class AiChangeProposalModels {
    private AiChangeProposalModels() {}

    public record ProposalItem(
        String id,
        int sortOrder,
        JsonNode operation,
        String category,
        String summary,
        String rationale,
        double confidence,
        List<String> sourceRefs,
        String impactSummary,
        String decision,
        String decisionReason,
        String decidedBy,
        Instant decidedAt,
        String editedBy,
        Instant editedAt,
        int editRevision
    ) {}

    public record Proposal(
        String id,
        String projectId,
        String baseRevision,
        String title,
        String instruction,
        String model,
        List<String> evidence,
        String copilotRunId,
        String generationMode,
        String status,
        List<ProposalItem> items,
        String createdBy,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record ProposalItemDraft(
        JsonNode operation,
        String category,
        String summary,
        String rationale,
        double confidence,
        List<String> sourceRefs,
        String impactSummary
    ) {}

    public record AppliedProposal(String proposalId, String changeSetId, String revision, int acceptedCount, int rejectedCount) {}
}
