// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import java.time.Instant;
import java.util.List;

public final class GraphStoreModels {
    private GraphStoreModels() {}

    public record GraphStoreConfiguration(
        String projectId,
        String storeKind,
        String endpoint,
        String graphIri,
        String authType,
        String username,
        String credentialAlias,
        boolean secretConfigured,
        String status,
        String lastSyncedRunId,
        String lastSyncStatus,
        Instant lastSyncAt,
        String createdBy,
        Instant createdAt,
        String updatedBy,
        Instant updatedAt
    ) {}

    public record GraphStoreSync(
        String id,
        String projectId,
        String runId,
        String storeKind,
        String graphIri,
        String payloadSha256,
        int statementCount,
        String status,
        Integer httpStatus,
        String errorCategory,
        String errorSummary,
        long durationMs,
        String executedBy,
        Instant executedAt
    ) {}

    public record GraphStoreStatus(GraphStoreConfiguration configuration, List<GraphStoreSync> recentSyncs) {}
}
