// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.time.Instant;
import java.util.Optional;
import java.util.List;
import io.ontogate.ontology.security.Actor;

public interface ProjectRepository {
    default void insert(ProjectMetadata project, Actor owner) {
        insert(project, owner, "STANDARD");
    }

    void insert(ProjectMetadata project, Actor owner, String governanceTier);

    /** Project governance tier (STANDARD or PRACTICE). */
    String governanceTier(String id);

    Optional<ProjectMetadata> findById(String id);

    default Optional<ProjectMetadata> lockById(String id) {
        return findById(id);
    }

    List<ProjectMetadata> findByActor(Actor actor);

    boolean updateRevision(String id, String expectedRevision, String newRevision, Instant updatedAt);

    default void recordRevision(String projectId, String revision, String sourceKind, Instant recordedAt) {
        // No-op default for lightweight unit test doubles without relational ledger
    }

    default boolean hasCommittedRevision(String projectId, String revision) {
        return true;
    }

    default Optional<Instant> findRevisionRecordedAt(String projectId, String revision) {
        return Optional.empty();
    }
}
