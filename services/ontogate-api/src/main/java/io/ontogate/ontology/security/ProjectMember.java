// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.time.Instant;
import java.util.Set;

public record ProjectMember(
    String projectId,
    String actorId,
    String displayName,
    Set<ProjectRole> roles,
    String addedBy,
    Instant createdAt
) {}
