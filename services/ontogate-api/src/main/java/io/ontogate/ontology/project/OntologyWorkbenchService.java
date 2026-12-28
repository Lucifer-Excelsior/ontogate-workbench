// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;

@Service
public class OntologyWorkbenchService {
    private static final Logger LOG = LoggerFactory.getLogger(OntologyWorkbenchService.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectAccessService access;
    private final ProjectService projects;
    private final AuditService audit;

    public OntologyWorkbenchService(JdbcTemplate jdbc, ObjectMapper json, ProjectAccessService access, ProjectService projects, AuditService audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.access = access;
        this.projects = projects;
        this.audit = audit;
    }

    public WorkbenchSession get(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        projects.get(projectId);
        return jdbc.query(
            "SELECT draft_json, redo_revisions_json, updated_at FROM ontology_workbench_sessions WHERE project_id=? AND actor_id=?",
            result -> {
                if (!result.next()) return new WorkbenchSession(projectId, actor.id(), json.createObjectNode(), List.of(), null);
                return new WorkbenchSession(
                    projectId,
                    actor.id(),
                    readTree(result.getString("draft_json")),
                    readList(result.getString("redo_revisions_json")),
                    result.getObject("updated_at", OffsetDateTime.class)
                );
            },
            projectId,
            actor.id()
        );
    }

    @Transactional
    public WorkbenchSession save(String projectId, JsonNode draft, List<String> redoRevisions, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        projects.lockAndGet(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        JsonNode safeDraft = draft == null || !draft.isObject() ? json.createObjectNode() : draft;
        List<String> safeRedo = redoRevisions == null ? List.of() : redoRevisions.stream()
            .filter(value -> value != null && value.matches("sha256:[0-9a-f]{64}"))
            .distinct()
            .limit(50)
            .toList();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String draftText = write(safeDraft);
        String redoText = write(safeRedo);
        int inserted;
        if (io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)) {
            inserted = jdbc.update(
                "INSERT INTO ontology_workbench_sessions(project_id,actor_id,draft_json,redo_revisions_json,updated_at) VALUES (?,?,?,?,?) " +
                "ON CONFLICT (project_id, actor_id) DO NOTHING",
                projectId, actor.id(), draftText, redoText, now
            );
        } else {
            inserted = jdbc.update(
                "INSERT INTO ontology_workbench_sessions(project_id,actor_id,draft_json,redo_revisions_json,updated_at) " +
                "SELECT ?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM ontology_workbench_sessions WHERE project_id=? AND actor_id=?)",
                projectId, actor.id(), draftText, redoText, now, projectId, actor.id()
            );
        }
        if (inserted == 0) {
            jdbc.update(
                "UPDATE ontology_workbench_sessions SET draft_json=?,redo_revisions_json=?,updated_at=? WHERE project_id=? AND actor_id=?",
                draftText, redoText, now, projectId, actor.id()
            );
        }
        return new WorkbenchSession(projectId, actor.id(), safeDraft, safeRedo, now);
    }

    @Transactional
    public void clear(String projectId, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        ProjectState locked = projects.lockAndGet(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        jdbc.update("DELETE FROM ontology_workbench_sessions WHERE project_id=? AND actor_id=?", projectId, actor.id());
        audit.record(projectId, "ontology.workbench-session.cleared", actor.id(), projectId, locked.revision(), "Cleared saved ontology workbench session");
    }

    private JsonNode readTree(String value) {
        try {
            JsonNode result = json.readTree(value);
            return result != null && result.isObject() ? result : json.createObjectNode();
        } catch (Exception error) {
            LOG.warn("Failed to deserialize ontology workbench draft JSON: {}", error.getMessage());
            return json.createObjectNode();
        }
    }

    private List<String> readList(String value) {
        try {
            return json.readValue(value, new TypeReference<List<String>>() {});
        } catch (Exception error) {
            LOG.warn("Failed to deserialize ontology workbench redo revision list JSON: {}", error.getMessage());
            return List.of();
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception error) {
            throw new ChangeSetRejectedException("Unable to persist ontology workbench session");
        }
    }

    public record WorkbenchSession(String projectId, String actorId, JsonNode draft, List<String> redoRevisions, OffsetDateTime updatedAt) {}
}
