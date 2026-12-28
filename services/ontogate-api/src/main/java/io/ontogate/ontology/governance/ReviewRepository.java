// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.governance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReviewRepository {
    private final JdbcTemplate jdbc;

    public ReviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(ReviewState review) {
        jdbc.update(
            "INSERT INTO reviews (id, project_id, revision, status, submitted_by, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            review.id(), review.projectId(), review.revision(), review.status().name(), review.submittedBy(),
            review.createdAt().atOffset(ZoneOffset.UTC)
        );
    }

    public Optional<ReviewState> findById(String id) {
        return jdbc.query(
            "SELECT id, project_id, revision, status, submitted_by, decided_by, decision_reason, created_at, decided_at FROM reviews WHERE id = ?",
            this::map,
            id
        ).stream().findFirst();
    }

    public List<ReviewState> findByProject(String projectId) {
        return jdbc.query(
            "SELECT id, project_id, revision, status, submitted_by, decided_by, decision_reason, created_at, decided_at " +
            "FROM reviews WHERE project_id = ? ORDER BY created_at DESC, id DESC",
            this::map,
            projectId
        );
    }

    public boolean hasPending(String projectId, String revision) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM reviews WHERE project_id = ? AND revision = ? AND status = 'PENDING'",
            Integer.class,
            projectId,
            revision
        );
        return count != null && count > 0;
    }

    public boolean decide(String id, ReviewStatus status, String decidedBy, String reason, Instant decidedAt) {
        return jdbc.update(
            "UPDATE reviews SET status = ?, decided_by = ?, decision_reason = ?, decided_at = ? WHERE id = ? AND status = 'PENDING'",
            status.name(), decidedBy, reason, decidedAt.atOffset(ZoneOffset.UTC), id
        ) == 1;
    }

    private ReviewState map(ResultSet result, int rowNumber) throws SQLException {
        OffsetDateTime decidedAt = result.getObject("decided_at", OffsetDateTime.class);
        return new ReviewState(
            result.getString("id"),
            result.getString("project_id"),
            result.getString("revision"),
            ReviewStatus.valueOf(result.getString("status")),
            result.getString("submitted_by"),
            result.getString("decided_by"),
            result.getString("decision_reason"),
            result.getObject("created_at", OffsetDateTime.class).toInstant(),
            decidedAt == null ? null : decidedAt.toInstant()
        );
    }
}
