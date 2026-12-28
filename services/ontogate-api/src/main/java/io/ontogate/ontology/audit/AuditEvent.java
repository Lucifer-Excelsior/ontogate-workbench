// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.audit;

import java.time.Instant;

public record AuditEvent(
    String id,
    String projectId,
    String eventType,
    String actorId,
    String subjectId,
    String revision,
    String detail,
    String causeId,
    Instant occurredAt
) {}
