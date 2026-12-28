// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.governance;

import java.time.Instant;

public record ReviewState(
    String id,
    String projectId,
    String revision,
    ReviewStatus status,
    String submittedBy,
    String decidedBy,
    String decisionReason,
    Instant createdAt,
    Instant decidedAt
) {}
