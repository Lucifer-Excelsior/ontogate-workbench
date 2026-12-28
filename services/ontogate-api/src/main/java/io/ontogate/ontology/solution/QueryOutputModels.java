// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class QueryOutputModels {
    private QueryOutputModels() {}

    public record OutputProjection(
        int contractVersion,
        List<OutputField> fields,
        OutputIdentity identity,
        ObjectVersionProjection objectVersion
    ) {}

    public record OutputField(
        String key,
        String source,
        String type,
        Boolean nullable,
        String propertyIri,
        List<String> purpose,
        Boolean sensitive
    ) {}

    public record OutputIdentity(String classIri, List<String> fieldKeys) {}

    public record ObjectVersionProjection(String fieldKey, String mode) {}

    public record TypedOutput(
        String outputId, int contractVersion, String projectionSha256, String outputSha256,
        String sourceRunId, String contextSha256, String authorizationSha256, int rowCount,
        boolean truncated, String completeness, Instant observedAt, Instant expiresAt, List<TypedRow> rows
    ) {}

    public record TypedRow(
        String rowKey, RowIdentity identity, Map<String, Object> display,
        Map<String, Object> values, RowObjectVersion objectVersion
    ) {}

    public record RowIdentity(
        String dataSourceId, String classIri, List<String> fieldKeys,
        Map<String, Object> values, String uniqueness
    ) {}

    public record RowObjectVersion(String status, String fieldKey, String value) {}

    public record TypedOutputRef(
        String outputId, String projectionSha256, String outputSha256, int rowCount,
        boolean truncated, String completeness, Instant observedAt, Instant expiresAt
    ) {}
}
