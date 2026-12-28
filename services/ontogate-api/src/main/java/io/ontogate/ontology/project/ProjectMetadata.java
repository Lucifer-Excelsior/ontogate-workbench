// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.time.Instant;

public record ProjectMetadata(
    String id,
    String name,
    String baseIri,
    String defaultLanguage,
    String currentRevision,
    Instant createdAt,
    Instant updatedAt
) {}
