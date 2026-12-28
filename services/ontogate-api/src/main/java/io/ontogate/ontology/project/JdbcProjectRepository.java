// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import io.ontogate.ontology.security.Actor;

@Repository
public class JdbcProjectRepository implements ProjectRepository {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcProjectRepository.class);
    private final JdbcTemplate jdbc;
    private final boolean postgres;

    public JdbcProjectRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        boolean isPostgres = false;
        try {
            isPostgres = Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
                String product = connection.getMetaData().getDatabaseProductName();
                return product != null && product.toLowerCase(java.util.Locale.ROOT).contains("postgres");
            }));
        } catch (RuntimeException ex) {
            LOG.debug("Unable to detect database product name; defaulting to non-PostgreSQL dialect: {}", ex.getMessage());
            isPostgres = false;
        }
        this.postgres = isPostgres;
    }

    @Override
    public void insert(ProjectMetadata project, Actor owner, String governanceTier) {
        jdbc.update(
            "INSERT INTO projects (id, name, base_iri, default_language, current_revision, created_at, updated_at, tenant_id, organization_id, governance_tier) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            project.id(), project.name(), project.baseIri(), project.defaultLanguage(), project.currentRevision(),
            project.createdAt().atOffset(ZoneOffset.UTC), project.updatedAt().atOffset(ZoneOffset.UTC), owner.tenantId(), owner.organizationId(),
            governanceTier
        );
    }

    @Override
    public String governanceTier(String id) {
        List<String> tiers = jdbc.query(
            "SELECT governance_tier FROM projects WHERE id = ?",
            (result, rowNumber) -> result.getString(1),
            id
        );
        return tiers.isEmpty() ? "STANDARD" : tiers.get(0);
    }

    @Override
    public Optional<ProjectMetadata> findById(String id) {
        return jdbc.query(
            "SELECT id, name, base_iri, default_language, current_revision, created_at, updated_at FROM projects WHERE id = ?",
            this::map,
            id
        ).stream().findFirst();
    }

    @Override
    public Optional<ProjectMetadata> lockById(String id) {
        // PostgreSQL: FOR NO KEY UPDATE mutually excludes all concurrent mutations/locks on the project row
        // while still allowing child-table FK FOR KEY SHARE locks from REQUIRES_NEW transactions (e.g., quality_validation_runs).
        String lockClause = postgres ? " FOR NO KEY UPDATE" : " FOR UPDATE";
        return jdbc.query(
            "SELECT id, name, base_iri, default_language, current_revision, created_at, updated_at FROM projects WHERE id = ?" + lockClause,
            this::map,
            id
        ).stream().findFirst();
    }

    @Override
    public List<ProjectMetadata> findByActor(Actor actor) {
        return jdbc.query(
            "SELECT p.id, p.name, p.base_iri, p.default_language, p.current_revision, p.created_at, p.updated_at " +
            "FROM projects p JOIN project_members m ON m.project_id = p.id " +
            "WHERE m.actor_id = ? AND p.tenant_id = ? AND p.organization_id = ? ORDER BY p.updated_at DESC, p.id",
            this::map,
            actor.id(), actor.tenantId(), actor.organizationId()
        );
    }

    @Override
    public boolean updateRevision(String id, String expectedRevision, String newRevision, Instant updatedAt) {
        return jdbc.update(
            "UPDATE projects SET current_revision = ?, updated_at = ? WHERE id = ? AND current_revision = ?",
            newRevision, updatedAt.atOffset(ZoneOffset.UTC), id, expectedRevision
        ) == 1;
    }

    @Override
    public void recordRevision(String projectId, String revision, String sourceKind, Instant recordedAt) {
        var recordedUtc = recordedAt.atOffset(ZoneOffset.UTC);
        if (postgres) {
            jdbc.update(
                "INSERT INTO project_revisions (project_id, revision, source_kind, recorded_at) VALUES (?, ?, ?, ?) " +
                "ON CONFLICT (project_id, revision) DO UPDATE SET " +
                "recorded_at = GREATEST(project_revisions.recorded_at, EXCLUDED.recorded_at), " +
                "source_kind = CASE WHEN EXCLUDED.recorded_at >= project_revisions.recorded_at THEN EXCLUDED.source_kind ELSE project_revisions.source_kind END",
                projectId, revision, sourceKind, recordedUtc
            );
            return;
        }
        try {
            jdbc.update(
                "INSERT INTO project_revisions (project_id, revision, source_kind, recorded_at) VALUES (?, ?, ?, ?)",
                projectId, revision, sourceKind, recordedUtc
            );
        } catch (org.springframework.dao.DuplicateKeyException ignored) {
            jdbc.update(
                "UPDATE project_revisions SET recorded_at = ?, source_kind = ? WHERE project_id = ? AND revision = ? AND recorded_at < ?",
                recordedUtc, sourceKind, projectId, revision, recordedUtc
            );
        }
    }

    @Override
    public boolean hasCommittedRevision(String projectId, String revision) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM project_revisions WHERE project_id = ? AND revision = ?",
            Integer.class, projectId, revision
        );
        return count != null && count > 0;
    }

    @Override
    public Optional<Instant> findRevisionRecordedAt(String projectId, String revision) {
        return jdbc.query(
            "SELECT recorded_at FROM project_revisions WHERE project_id = ? AND revision = ?",
            (rs, rowNum) -> rs.getObject("recorded_at", java.time.OffsetDateTime.class).toInstant(),
            projectId, revision
        ).stream().findFirst();
    }

    private ProjectMetadata map(ResultSet result, int rowNumber) throws SQLException {
        return new ProjectMetadata(
            result.getString("id"),
            result.getString("name"),
            result.getString("base_iri"),
            result.getString("default_language"),
            result.getString("current_revision"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(),
            result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant()
        );
    }
}
