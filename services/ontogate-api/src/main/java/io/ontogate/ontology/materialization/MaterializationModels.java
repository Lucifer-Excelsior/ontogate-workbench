// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class MaterializationModels {
    private MaterializationModels() {}

    public record MaterializationPlan(
        String id,
        String solutionId,
        String resourceId,
        String resourceName,
        String resourceType,
        String discoveryId,
        String projectId,
        String name,
        String sourceScope,
        String recordClassIri,
        String identitySelector,
        List<String> identitySelectors,
        String entityIriPrefix,
        int rowLimit,
        String nullPolicy,
        String ontologyRevision,
        String mappingRevision,
        int mappingCount,
        String status,
        String createdBy,
        Instant createdAt,
        String supersedesPlanId
    ) {}

    public record MaterializationStage(String name, String status, String detail, long durationMs) {}

    public record MaterializationIssue(
        String severity,
        String message,
        String focusNode,
        String resultPath,
        String sourceShape
    ) {}

    public record StatementValue(
        String predicateIri,
        String objectValue,
        String objectKind,
        String datatypeIri,
        String language
    ) {}

    public record InstancePreview(
        String iri,
        String classIri,
        String sourceRecordSha256,
        List<StatementValue> statements
    ) {}

    public record QuarantinePreview(String sourceRecordSha256, List<MaterializationIssue> issues) {}

    public record MaterializationPreview(
        String planId,
        String ontologyRevision,
        String mappingRevision,
        String sourceFingerprint,
        int processedCount,
        int acceptedCount,
        int quarantinedCount,
        int statementCount,
        int reusedCount,
        boolean truncated,
        List<MaterializationStage> stages,
        List<InstancePreview> instances,
        List<QuarantinePreview> quarantine
    ) {}

    public record MaterializationRun(
        String id,
        String planId,
        String solutionId,
        String resourceId,
        String discoveryId,
        String projectId,
        String ontologyRevision,
        String mappingRevision,
        String sourceBatchSha256,
        String status,
        int processedCount,
        int acceptedCount,
        int quarantinedCount,
        int statementCount,
        int reusedCount,
        long durationMs,
        List<MaterializationStage> stages,
        String errorSummary,
        String retryOfRunId,
        String executedBy,
        Instant executedAt,
        Instant completedAt,
        String rolledBackBy,
        Instant rolledBackAt,
        boolean rollbackAvailable,
        String triggerKind,
        Map<String, Object> checkpoint,
        String watermarkBefore,
        String watermarkAfter,
        int pageCount,
        int batchCount,
        String resumedFromRunId,
        String errorCategory,
        boolean retryable
    ) {}

    public record ProductionExecutionProfile(
        String triggerKind,
        String incrementalMode,
        String cursorStrategy,
        String deletionPolicy,
        String watermarkSelector,
        String watermarkBefore,
        String watermarkParameter,
        String paginationMode,
        String pageParameter,
        String pageSizeParameter,
        int pageSize,
        int maxPages,
        int batchSize,
        int rateLimitPerMinute,
        int executionTimeoutSeconds,
        Map<String, Object> checkpoint,
        String resumedFromRunId
    ) {
        public ProductionExecutionProfile(
            String triggerKind,
            String incrementalMode,
            String watermarkSelector,
            String watermarkBefore,
            String watermarkParameter,
            String paginationMode,
            String pageParameter,
            String pageSizeParameter,
            int pageSize,
            int maxPages,
            int batchSize,
            int rateLimitPerMinute,
            int executionTimeoutSeconds,
            Map<String, Object> checkpoint,
            String resumedFromRunId
        ) {
            this(triggerKind, incrementalMode, "WATERMARK", "SOFT_DELETE", watermarkSelector, watermarkBefore,
                watermarkParameter, paginationMode, pageParameter, pageSizeParameter, pageSize, maxPages, batchSize,
                rateLimitPerMinute, executionTimeoutSeconds, checkpoint, resumedFromRunId);
        }

        public static ProductionExecutionProfile manual(int rowLimit) {
            return new ProductionExecutionProfile("MANUAL", "FULL", "WATERMARK", "SOFT_DELETE", null, null, null, "SINGLE", null, null,
                rowLimit, 1, rowLimit, 60_000, 300, Map.of(), null);
        }
    }

    public record MaterializedInstance(
        String iri,
        List<String> classIris,
        Map<String, List<StatementValue>> properties,
        String planId,
        String runId,
        String discoveryId,
        String ontologyRevision,
        String mappingRevision,
        String sourceRecordSha256,
        Instant materializedAt
    ) {}

    public record InstanceCatalog(
        List<MaterializedInstance> items,
        int offset,
        int limit,
        int total
    ) {}

    public record ABoxQueryResult(
        List<String> variables,
        List<Map<String, String>> rows,
        int rowCount,
        boolean truncated
    ) {}
}
