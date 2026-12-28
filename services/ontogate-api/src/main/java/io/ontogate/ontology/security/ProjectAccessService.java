// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.ontogate.ontology.audit.AuditService;

@Service
public class ProjectAccessService {
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    public ProjectAccessService(JdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional
    public void addCreator(String projectId, Actor actor) {
        insertMember(projectId, actor.id(), actor.displayName(), actor.id(), Set.of(ProjectRole.OWNER));
    }

    @Transactional
    public ProjectMember addMember(String projectId, Actor addedBy, String actorId, String displayName, Set<ProjectRole> roles) {
        requireMember(projectId, addedBy);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", projectId);
        requireRole(projectId, addedBy, ProjectRole.OWNER);
        if (actorId == null || actorId.isBlank()) throw new AccessDeniedException(422, "Member actorId is required");
        if (roles == null || roles.isEmpty()) throw new AccessDeniedException(422, "At least one project role is required");
        String name = displayName == null || displayName.isBlank() ? actorId : displayName.trim();
        try {
            insertMember(projectId, actorId.trim(), name, addedBy.id(), roles);
        } catch (DuplicateKeyException error) {
            throw new AccessDeniedException(409, "Project member already exists: " + actorId);
        }
        audit.record(projectId, "member.added", addedBy.id(), actorId, null, "Added project member with roles " + roles);
        return getMember(projectId, actorId);
    }

    @Transactional
    public ProjectMember updateMember(String projectId, Actor updatedBy, String actorId, String displayName, Set<ProjectRole> roles) {
        requireMember(projectId, updatedBy);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", projectId);
        requireRole(projectId, updatedBy, ProjectRole.OWNER);
        if (actorId == null || actorId.isBlank()) throw new AccessDeniedException(422, "Member actorId is required");
        if (roles == null || roles.isEmpty()) throw new AccessDeniedException(422, "At least one project role is required");
        String normalizedActorId = actorId.trim();
        ProjectMember current = getMember(projectId, normalizedActorId);
        ensureOwnerRemains(projectId, current, roles);
        String name = displayName == null || displayName.isBlank() ? current.displayName() : displayName.trim();
        jdbc.update(
            "UPDATE project_members SET display_name = ? WHERE project_id = ? AND actor_id = ?",
            name, projectId, normalizedActorId
        );
        jdbc.update("DELETE FROM project_member_roles WHERE project_id = ? AND actor_id = ?", projectId, normalizedActorId);
        for (ProjectRole role : roles) jdbc.update(
            "INSERT INTO project_member_roles (project_id, actor_id, role) VALUES (?, ?, ?)",
            projectId, normalizedActorId, role.name()
        );
        audit.record(projectId, "member.updated", updatedBy.id(), normalizedActorId, null, "Updated project member roles to " + roles);
        return getMember(projectId, normalizedActorId);
    }

    @Transactional
    public void removeMember(String projectId, Actor removedBy, String actorId) {
        requireMember(projectId, removedBy);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", projectId);
        requireRole(projectId, removedBy, ProjectRole.OWNER);
        if (actorId == null || actorId.isBlank()) throw new AccessDeniedException(422, "Member actorId is required");
        String normalizedActorId = actorId.trim();
        if (removedBy.id().equals(normalizedActorId)) {
            throw new AccessDeniedException(422, "Current actor cannot remove themselves from the project");
        }
        ProjectMember current = getMember(projectId, normalizedActorId);
        ensureOwnerRemains(projectId, current, Set.of());
        jdbc.update("UPDATE collaboration_work_items SET assignee_actor_id = NULL WHERE project_id = ? AND assignee_actor_id = ?", projectId, normalizedActorId);
        jdbc.update(
            "DELETE FROM collaboration_work_item_watchers WHERE actor_id = ? AND work_item_id IN (SELECT id FROM collaboration_work_items WHERE project_id = ?)",
            normalizedActorId, projectId
        );
        jdbc.update("DELETE FROM collaboration_notifications WHERE project_id = ? AND recipient_actor_id = ?", projectId, normalizedActorId);
        jdbc.update("DELETE FROM ontology_edit_leases WHERE project_id = ? AND owner_id = ?", projectId, normalizedActorId);
        jdbc.update("DELETE FROM ontology_workbench_sessions WHERE project_id = ? AND actor_id = ?", projectId, normalizedActorId);
        jdbc.update(
            "DELETE FROM collaboration_comment_mentions WHERE actor_id = ? AND comment_id IN (" +
            "SELECT c.id FROM collaboration_comments c JOIN collaboration_work_items wi ON wi.id = c.work_item_id WHERE wi.project_id = ?)",
            normalizedActorId, projectId
        );
        jdbc.update(
            "UPDATE solutions SET owner_actor_id = ? WHERE ontology_project_id = ? AND owner_actor_id = ?",
            removedBy.id(), projectId, normalizedActorId
        );
        jdbc.update("DELETE FROM project_member_roles WHERE project_id = ? AND actor_id = ?", projectId, normalizedActorId);
        jdbc.update("DELETE FROM project_members WHERE project_id = ? AND actor_id = ?", projectId, normalizedActorId);
        audit.record(projectId, "member.removed", removedBy.id(), normalizedActorId, null, "Removed project member " + current.displayName());
    }

    public List<ProjectMember> listMembers(String projectId, Actor actor) {
        requireMember(projectId, actor);
        return jdbc.query(
            "SELECT project_id, actor_id, display_name, added_by, created_at FROM project_members WHERE project_id = ? ORDER BY created_at, actor_id",
            this::mapMember,
            projectId
        );
    }

    public void requireMember(String projectId, Actor actor) {
        Boolean inScope = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM projects p WHERE p.id = ? AND p.tenant_id = ? AND p.organization_id = ?)",
            Boolean.class,
            projectId, actor.tenantId(), actor.organizationId()
        );
        if (!Boolean.TRUE.equals(inScope)) {
            throw new AccessDeniedException(404, "Resource not found");
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM project_members m WHERE m.project_id = ? AND m.actor_id = ?)",
            Boolean.class,
            projectId, actor.id()
        ))) throw new AccessDeniedException(403, "Actor is not a member of this project");
    }

    public void requireRole(String projectId, Actor actor, ProjectRole... accepted) {
        requireMember(projectId, actor);
        Set<ProjectRole> roles = roles(projectId, actor.id());
        if (roles.contains(ProjectRole.OWNER)) return;
        for (ProjectRole role : accepted) if (roles.contains(role)) return;
        throw new AccessDeniedException(403, "Project role required: " + List.of(accepted));
    }

    /** Locks one sufficient existing role for the lifetime of the caller's control transaction. */
    public void lockVerificationRole(String projectId,List<String> roles,Actor actor){
        var dataSource=jdbc.getDataSource();
        if(dataSource==null || !TransactionSynchronizationManager.isActualTransactionActive()
            || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            throw new AccessDeniedException(409,"Verification role fence requires a control transaction");
        Connection connection=DataSourceUtils.getConnection(dataSource);
        try {
            if(!DataSourceUtils.isConnectionTransactional(connection,dataSource) || connection.getAutoCommit()
                || connection.getTransactionIsolation()!=Connection.TRANSACTION_READ_COMMITTED)
                throw new AccessDeniedException(409,"Verification role fence requires a read-committed control transaction");
        } catch(SQLException failure) {throw new AccessDeniedException(409,"Verification role fence transaction unavailable");}
        finally {DataSourceUtils.releaseConnection(connection,dataSource);}
        Set<ProjectRole> sufficient=new LinkedHashSet<>();sufficient.add(ProjectRole.OWNER);
        for(String role:roles)sufficient.add(ProjectRole.valueOf(role));
        for(ProjectRole role:sufficient){
            var locked=jdbc.query("SELECT role FROM project_member_roles WHERE project_id=? AND actor_id=? AND role=? FOR UPDATE",
                (rs,row)->rs.getString(1),projectId,actor.id(),role.name());
            if(locked.isEmpty())continue;
            if(locked.size()!=1 || !role.name().equals(locked.getFirst()))
                throw new AccessDeniedException(409,"Verification role fence unavailable");
            // The held child-role row prevents a member deletion through the existing immediate FK.
            // This ordinary read preserves tenant/organization checks; it is not a second lock or the fence.
            requireMember(projectId,actor);
            return;
        }
        throw new AccessDeniedException(403,"Project role required for evidence verification");
    }

    public Set<ProjectRole> roles(String projectId, String actorId) {
        List<String> values = jdbc.queryForList(
            "SELECT role FROM project_member_roles WHERE project_id = ? AND actor_id = ? ORDER BY role",
            String.class,
            projectId, actorId
        );
        if (values.isEmpty()) throw new AccessDeniedException(403, "Actor is not a member of this project");
        EnumSet<ProjectRole> roles = EnumSet.noneOf(ProjectRole.class);
        values.forEach(value -> roles.add(ProjectRole.valueOf(value)));
        return Set.copyOf(roles);
    }

    private void ensureOwnerRemains(String projectId, ProjectMember current, Set<ProjectRole> nextRoles) {
        if (!current.roles().contains(ProjectRole.OWNER) || nextRoles.contains(ProjectRole.OWNER)) return;
        Integer owners = jdbc.queryForObject(
            "SELECT COUNT(*) FROM project_member_roles WHERE project_id = ? AND role = 'OWNER'",
            Integer.class,
            projectId
        );
        if (owners == null || owners <= 1) throw new AccessDeniedException(422, "Project must retain at least one OWNER");
    }

    private void insertMember(String projectId, String actorId, String displayName, String addedBy, Set<ProjectRole> roles) {
        Instant now = Instant.now();
        jdbc.update(
            "INSERT INTO project_members (project_id, actor_id, display_name, added_by, created_at) VALUES (?, ?, ?, ?, ?)",
            projectId, actorId, displayName, addedBy, now.atOffset(ZoneOffset.UTC)
        );
        for (ProjectRole role : roles) jdbc.update(
            "INSERT INTO project_member_roles (project_id, actor_id, role) VALUES (?, ?, ?)",
            projectId, actorId, role.name()
        );
    }

    private ProjectMember getMember(String projectId, String actorId) {
        return jdbc.query(
            "SELECT project_id, actor_id, display_name, added_by, created_at FROM project_members WHERE project_id = ? AND actor_id = ?",
            this::mapMember,
            projectId, actorId
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Project member not found"));
    }

    private ProjectMember mapMember(ResultSet result, int rowNumber) throws SQLException {
        String projectId = result.getString("project_id");
        String actorId = result.getString("actor_id");
        return new ProjectMember(
            projectId,
            actorId,
            result.getString("display_name"),
            roles(projectId, actorId),
            result.getString("added_by"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
        );
    }
}
