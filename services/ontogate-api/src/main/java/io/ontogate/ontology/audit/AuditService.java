// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.audit;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    private static final String COLUMNS =
        "id, project_id, event_type, actor_id, subject_id, revision, detail, cause_id, occurred_at";

    private final JdbcTemplate jdbc;

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public AuditEvent record(String projectId, String eventType, String actorId, String subjectId, String revision, String detail) {
        return recordCaused(projectId, eventType, actorId, subjectId, revision, detail, null);
    }

    /** Records an event with an explicit causal predecessor; causeId must exist in the same project. */
    public AuditEvent recordCaused(String projectId, String eventType, String actorId, String subjectId, String revision, String detail, String causeId) {
        if (causeId != null && find(projectId, causeId).isEmpty()) {
            throw new IllegalArgumentException("Audit cause event not found in project: " + causeId);
        }
        AuditEvent event = new AuditEvent(
            "urn:audit:" + UUID.randomUUID(), projectId, eventType, actorId, subjectId, revision, detail, causeId, Instant.now()
        );
        jdbc.update(
            "INSERT INTO audit_events (id, project_id, event_type, actor_id, subject_id, revision, detail, cause_id, occurred_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            event.id(), event.projectId(), event.eventType(), event.actorId(), event.subjectId(), event.revision(), event.detail(), event.causeId(),
            event.occurredAt().atOffset(ZoneOffset.UTC)
        );
        return event;
    }

    public List<AuditEvent> list(String projectId) {
        return list(projectId, 200);
    }

    public List<AuditEvent> list(String projectId, int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, 500));
        return jdbc.query(
            "SELECT " + COLUMNS + " FROM (" +
                "SELECT " + COLUMNS + " FROM audit_events WHERE project_id = ? ORDER BY occurred_at DESC, id DESC LIMIT ?" +
                ") recent_events ORDER BY occurred_at, id",
            this::map,
            projectId, limit
        );
    }

    public Optional<AuditEvent> find(String projectId, String id) {
        return jdbc.query(
            "SELECT " + COLUMNS + " FROM audit_events WHERE project_id = ? AND id = ?",
            this::map,
            projectId, id
        ).stream().findFirst();
    }

    /** Latest event on the same subject strictly preceding the given event in (occurred_at, id) order. */
    public Optional<AuditEvent> latestBefore(String projectId, String subjectId, AuditEvent event) {
        return jdbc.query(
            "SELECT " + COLUMNS + " FROM audit_events WHERE project_id = ? AND subject_id = ?" +
                " AND (occurred_at < ? OR (occurred_at = ? AND id < ?))" +
                " ORDER BY occurred_at DESC, id DESC LIMIT 1",
            this::map,
            projectId, subjectId, atUtc(event), atUtc(event), event.id()
        ).stream().findFirst();
    }

    /** All events on the same subject strictly following the given event in ascending order. */
    public List<AuditEvent> laterSubjectEvents(String projectId, String subjectId, AuditEvent event) {
        return jdbc.query(
            "SELECT " + COLUMNS + " FROM audit_events WHERE project_id = ? AND subject_id = ?" +
                " AND (occurred_at > ? OR (occurred_at = ? AND id > ?))" +
                " ORDER BY occurred_at ASC, id ASC",
            this::map,
            projectId, subjectId, atUtc(event), atUtc(event), event.id()
        );
    }

    /** Direct causal successors referencing the given event as causeId in ascending order. */
    public List<AuditEvent> childrenOf(String projectId, String causeId) {
        return jdbc.query(
            "SELECT " + COLUMNS + " FROM audit_events WHERE project_id = ? AND cause_id = ? ORDER BY occurred_at ASC, id ASC",
            this::map,
            projectId, causeId
        );
    }

    /** Latest event ID of the specified type on the same subject, or null if none exists. */
    public String latestEventIdOfSubject(String projectId, String subjectId, String eventType) {
        List<String> ids = jdbc.query(
            "SELECT id FROM audit_events WHERE project_id = ? AND subject_id = ? AND event_type = ?" +
                " ORDER BY occurred_at DESC, id DESC LIMIT 1",
            (result, rowNumber) -> result.getString(1),
            projectId, subjectId, eventType
        );
        return ids.isEmpty() ? null : ids.get(0);
    }

    public List<AuditEvent> recent(String projectId, int limit) {
        return jdbc.query(
            "SELECT " + COLUMNS + " FROM audit_events WHERE project_id = ? ORDER BY occurred_at DESC, id DESC LIMIT ?",
            this::map,
            projectId, limit
        );
    }

    private static java.time.OffsetDateTime atUtc(AuditEvent event) {
        return event.occurredAt().atOffset(ZoneOffset.UTC);
    }

    private AuditEvent map(ResultSet result, int rowNumber) throws SQLException {
        return new AuditEvent(
            result.getString("id"),
            result.getString("project_id"),
            result.getString("event_type"),
            result.getString("actor_id"),
            result.getString("subject_id"),
            result.getString("revision"),
            result.getString("detail"),
            result.getString("cause_id"),
            result.getObject("occurred_at", java.time.OffsetDateTime.class).toInstant()
        );
    }
}
