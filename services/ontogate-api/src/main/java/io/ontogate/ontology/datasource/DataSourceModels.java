// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.datasource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class DataSourceModels {
    private DataSourceModels() {}

    public record DataSource(
        String id,
        String name,
        String resourceType,
        String category,
        List<String> tags,
        String status,
        String connectionMode,
        String endpoint,
        String description,
        String mockPayload,
        String createdBy,
        Instant createdAt,
        Instant updatedAt,
        Instant archivedAt,
        int bindingCount,
        String latestTestStatus,
        int discoveryCount
    ) {}

    public record DataSourceBinding(
        String resourceId,
        String dataSourceId,
        String solutionId,
        String solutionName,
        String ontologyProjectId,
        Instant createdAt
    ) {}

    public record DataSourceMember(
        String dataSourceId,
        String actorId,
        String role,
        String addedBy,
        Instant createdAt
    ) {}

    public record DataSourceEvent(
        String id,
        String dataSourceId,
        String eventType,
        String actorId,
        String detail,
        Instant occurredAt
    ) {}

    public record DataSourceTestRun(
        String id,
        String dataSourceId,
        String status,
        String testKind,
        long durationMs,
        String detail,
        List<ConnectionTestStage> stages,
        String executedBy,
        Instant executedAt
    ) {}

    public record ConnectionTestStage(String name, String status, String detail, long durationMs) {}

    public record CredentialReference(
        String alias,
        String displayName,
        String provider,
        String status,
        String description,
        boolean secretConfigured,
        String createdBy,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record ConnectionProfile(
        String dataSourceId,
        String connectorKind,
        String username,
        String credentialAlias,
        String databaseName,
        String schemaName,
        String authType,
        String openapiUrl,
        int connectTimeoutSeconds,
        boolean secretConfigured,
        String updatedBy,
        Instant updatedAt
    ) {}

    public record DataSourceDiscovery(
        String id,
        String dataSourceId,
        String resourceId,
        String solutionId,
        String solutionName,
        String documentType,
        String documentTitle,
        String documentVersion,
        String sourceFingerprint,
        int operationCount,
        int fieldCount,
        String changeKind,
        int operationDelta,
        int fieldDelta,
        String previousDiscoveryId,
        List<String> addedOperations,
        List<String> removedOperations,
        List<String> changedOperations,
        List<String> addedFields,
        List<String> removedFields,
        List<String> changedFields,
        String createdBy,
        Instant createdAt
    ) {}

    public record SparqlQueryResult(
        String queryForm,
        int rowLimit,
        boolean truncated,
        List<String> variables,
        List<Map<String, String>> rows,
        String rdfFormat,
        String rdf,
        int tripleCount
    ) {}

    public record SparqlEndpointDiscovery(
        String endpoint,
        boolean selectSupported,
        boolean constructSupported,
        boolean defaultGraphAccessible,
        List<String> namedGraphs,
        boolean truncated
    ) {}
}
