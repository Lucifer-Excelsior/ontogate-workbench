// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.quality;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

public final class QualityModels {
    private QualityModels() {}

    public record RuleDefinition(
        String key,
        String name,
        String layer,
        String standard,
        String description,
        String remediation,
        boolean configurable,
        String defaultSeverity,
        int defaultThreshold
    ) {}

    public record RuleSetting(
        String ruleKey,
        boolean enabled,
        String severity,
        int threshold,
        String scopeJson,
        String updatedBy,
        Instant updatedAt
    ) {}

    public record QualityPolicy(
        String id,
        String projectId,
        String name,
        String description,
        int version,
        boolean active,
        List<RuleSetting> rules,
        String createdBy,
        Instant createdAt,
        String updatedBy,
        Instant updatedAt
    ) {}

    public record QualityFinding(
        String id,
        String runId,
        String fingerprint,
        String ruleKey,
        String layer,
        String severity,
        String status,
        String message,
        String explanation,
        String focusNode,
        String resultPath,
        String sourceShape,
        String repairKind,
        String repairPayloadJson,
        Instant createdAt
    ) {}

    public record QualityRun(
        String id,
        String projectId,
        String revision,
        String policyId,
        int policyVersion,
        String status,
        int blockerCount,
        int warningCount,
        int infoCount,
        int waivedCount,
        int newCount,
        int resolvedCount,
        int persistentCount,
        String findingsSha256,
        List<QualityFinding> findings,
        String executedBy,
        Instant executedAt
    ) {}

    public record QualityWaiver(
        String id,
        String projectId,
        String ruleKey,
        String findingFingerprint,
        String reason,
        String evidenceUri,
        Instant expiresAt,
        String status,
        String requestedBy,
        Instant requestedAt,
        String decidedBy,
        String decisionReason,
        Instant decidedAt
    ) {}

    public record QualityRepairPreflight(
        String projectId,
        String baseRevision,
        String candidateRevision,
        List<String> findingIds,
        List<JsonNode> operations,
        boolean applicable,
        List<String> blockers,
        List<String> warnings
    ) {}

    public record QualityRepairResult(
        String changeSetId,
        String previousRevision,
        String resultRevision,
        List<String> repairedFindingIds,
        QualityRun qualityRun
    ) {}

    public record PolicyRuleInput(String ruleKey, boolean enabled, String severity, int threshold, String scopeJson) {}
}
