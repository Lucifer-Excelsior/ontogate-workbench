// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ProductionMaterializationModels {
    private ProductionMaterializationModels() {}

    public record RunPolicy(
        String planId,
        String scheduleKind,
        Integer intervalMinutes,
        String incrementalMode,
        String cursorStrategy,
        String deletionPolicy,
        String watermarkSelector,
        String watermarkParameter,
        String paginationMode,
        String pageParameter,
        String pageSizeParameter,
        int pageSize,
        int maxPages,
        int batchSize,
        int rateLimitPerMinute,
        int executionTimeoutSeconds,
        double quarantineRateThreshold,
        int failureStreakThreshold,
        String status,
        Instant nextRunAt,
        String lastSuccessfulWatermark,
        Map<String, Object> checkpoint,
        int consecutiveFailures,
        boolean locked,
        String createdBy,
        Instant createdAt,
        String updatedBy,
        Instant updatedAt
    ) {}

    public record RunLog(
        String id,
        String runId,
        String planId,
        String stage,
        String level,
        String eventCode,
        String message,
        Map<String, Object> metrics,
        Instant createdAt
    ) {}

    public record MaterializationAlert(
        String id,
        String planId,
        String runId,
        String alertType,
        String severity,
        String status,
        String title,
        String detail,
        Instant createdAt,
        String acknowledgedBy,
        Instant acknowledgedAt
    ) {}

    public record OperationsMetrics(
        String solutionId,
        int runCount,
        int successfulRunCount,
        int failedRunCount,
        long processedCount,
        long acceptedCount,
        long quarantinedCount,
        long statementCount,
        double successRate,
        double quarantineRate,
        double throughputRecordsPerSecond,
        long p95DurationMs,
        int openAlertCount,
        List<PlanHealth> plans
    ) {}

    public record PlanHealth(
        String planId,
        String planName,
        String policyStatus,
        Instant nextRunAt,
        Instant lastRunAt,
        String lastRunStatus,
        int consecutiveFailures,
        String lastSuccessfulWatermark
    ) {}
}
