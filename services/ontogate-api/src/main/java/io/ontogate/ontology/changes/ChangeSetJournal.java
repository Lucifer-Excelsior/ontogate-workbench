// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ChangeSetJournal {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public ChangeSetJournal(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void append(ChangeSetRequest changeSet, String resultRevision) {
        try {
            jdbc.update(
                "INSERT INTO change_sets (id, project_id, base_revision, result_revision, source_kind, actor_id, payload, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                changeSet.id(), changeSet.projectId(), changeSet.baseRevision(), resultRevision,
                requiredSource(changeSet, "kind"), requiredSource(changeSet, "actorId"),
                objectMapper.writeValueAsString(changeSet), Instant.now().atOffset(ZoneOffset.UTC)
            );
        } catch (JsonProcessingException error) {
            throw new ChangeSetRejectedException("ChangeSet cannot be serialized", error);
        }
    }

    public Optional<String> previousRevision(String projectId, String resultRevision) {
        return jdbc.query(
            "SELECT base_revision FROM change_sets WHERE project_id = ? AND result_revision = ? ORDER BY commit_seq DESC, created_at DESC LIMIT 1",
            (result, row) -> result.getString("base_revision"), projectId, resultRevision
        ).stream().findFirst();
    }
    public boolean existsById(String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM change_sets WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    /** Immutable evidence for a caller-owned fixed commit ID. No append or replay is performed. */
    public Optional<Entry> find(String projectId,String id) {
        return jdbc.query("SELECT payload,base_revision,result_revision FROM change_sets WHERE project_id=? AND id=?",
            (rs,n)->{
                try {return new Entry(objectMapper.readValue(rs.getString(1),ChangeSetRequest.class),rs.getString(2),rs.getString(3));}
                catch(JsonProcessingException error){throw new ChangeSetRejectedException("Stored ChangeSet cannot be read",error);}
            },projectId,id).stream().findFirst();
    }
    public record Entry(ChangeSetRequest payload,String baseRevision,String resultRevision) {}

    public List<ChangeSetSummary> list(String projectId) {
        return jdbc.query(
            "SELECT id, base_revision, result_revision, source_kind, actor_id, payload, created_at FROM change_sets WHERE project_id = ? ORDER BY commit_seq DESC, created_at DESC, id",
            (result, row) -> {
                try {
                    var payload = objectMapper.readTree(result.getString("payload"));
                    return new ChangeSetSummary(
                        result.getString("id"), result.getString("base_revision"), result.getString("result_revision"),
                        result.getString("source_kind"), result.getString("actor_id"), payload.path("message").asText(""),
                        payload.path("operations").size(), result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
                    );
                } catch (JsonProcessingException error) {
                    throw new ChangeSetRejectedException("Stored ChangeSet cannot be read", error);
                }
            },
            projectId
        );
    }

    private static String requiredSource(ChangeSetRequest request, String field) {
        if (request.source() == null || !request.source().hasNonNull(field) || request.source().get(field).asText().isBlank()) {
            throw new ChangeSetRejectedException("Missing ChangeSet source field: " + field);
        }
        return request.source().get(field).asText();
    }

    public record ChangeSetSummary(
        String id,
        String baseRevision,
        String resultRevision,
        String sourceKind,
        String actorId,
        String message,
        int operationCount,
        Instant createdAt
    ) {}
}
