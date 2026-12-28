// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.semantic;

import java.time.Instant;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;

public final class ModelConnectionModels {
    private ModelConnectionModels() {}

    public record ModelConnection(
        String id, String projectId, String name, String providerKind, String endpoint, String modelName,
        String credentialAlias, boolean secretConfigured, int timeoutSeconds, double temperature,
        int maxOutputTokens, int retryCount, String fallbackConnectionId, String environmentScope,
        int revisionNumber, Map<String, Object> capabilities, String configurationSha256, String status,
        String createdBy, Instant createdAt, String updatedBy, Instant updatedAt
    ) {}

    public record ModelConnectionTest(
        String id, String connectionId, String status, Integer httpStatus, long latencyMs, String responseSha256,
        String responseModel, int inputTokens, int outputTokens, Map<String, Object> capabilities,
        String errorCategory, String errorSummary, String testedBy, Instant testedAt
    ) {}

    public record ModelRuntimeBinding(
        String connectionId, String providerKind, String endpoint, String modelName, @JsonIgnore String credentialAlias,
        String environmentScope, int timeoutSeconds, double temperature, int maxOutputTokens, int retryCount
    ) {}
}
