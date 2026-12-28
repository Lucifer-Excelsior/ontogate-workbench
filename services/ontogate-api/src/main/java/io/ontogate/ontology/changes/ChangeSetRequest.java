// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

public record ChangeSetRequest(
    String specVersion,
    String id,
    String projectId,
    String baseRevision,
    JsonNode source,
    Instant createdAt,
    String message,
    List<JsonNode> operations
) {}
