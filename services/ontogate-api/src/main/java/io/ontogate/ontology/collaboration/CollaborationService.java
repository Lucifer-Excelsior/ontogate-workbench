// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

import static io.ontogate.ontology.collaboration.CollaborationModels.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;

@Service
public class CollaborationService {
    private static final Set<String> OBJECT_TYPES = Set.of(
        "DATA_SOURCE", "ONTOLOGY_CHANGE", "QUALITY_RUN", "MATERIALIZATION_RUN", "RELEASE", "SEMANTIC_APPLICATION",
        "EXECUTION_GOVERNANCE", "BUSINESS_SCENARIO", "GENERAL"
    );
    private static final Set<String> PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final Set<String> STATUSES = Set.of("OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED");
    private static final Set<String> SCOPES = Set.of("ALL", "ASSIGNED", "CREATED", "WATCHING", "OVERDUE");

    private final JdbcTemplate jdbc;
    private final ProjectAccessService access;
    private final AuditService audit;

    public CollaborationService(JdbcTemplate jdbc, ProjectAccessService access, AuditService audit) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
    }

    public List<WorkItem> list(String projectId, String scope, String status, Actor actor) {
        access.requireMember(projectId, actor);
        String normalizedScope = allowed(scope == null || scope.isBlank() ? "ALL" : scope, SCOPES, "work item scope");
        String normalizedStatus = status == null || status.isBlank() ? "" : allowed(status, STATUSES, "work item status");
        Instant now = Instant.now();
        return jdbc.query(workItemSelect() + " WHERE wi.project_id=? ORDER BY " +
            "CASE wi.priority WHEN 'CRITICAL' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'MEDIUM' THEN 2 ELSE 3 END, wi.updated_at DESC, wi.id",
            (result, row) -> mapWorkItem(result, actor.id()), actor.id(), projectId).stream()
            .filter(item -> normalizedStatus.isBlank() || normalizedStatus.equals(item.status()))
            .filter(item -> switch (normalizedScope) {
                case "ASSIGNED" -> actor.id().equals(item.assigneeActorId());
                case "CREATED" -> actor.id().equals(item.createdBy());
                case "WATCHING" -> item.watching();
                case "OVERDUE" -> item.dueAt() != null && item.dueAt().isBefore(now) && isOpen(item.status());
                default -> true;
            }).toList();
    }

    public WorkCenterSummary summary(String projectId, Actor actor) {
        List<WorkItem> items = list(projectId, "ALL", "", actor);
        Instant now = Instant.now();
        return new WorkCenterSummary(
            (int) items.stream().filter(item -> isOpen(item.status()) && actor.id().equals(item.assigneeActorId())).count(),
            (int) items.stream().filter(item -> isOpen(item.status()) && actor.id().equals(item.createdBy())).count(),
            (int) items.stream().filter(item -> isOpen(item.status()) && item.watching()).count(),
            (int) items.stream().filter(item -> isOpen(item.status()) && item.dueAt() != null && item.dueAt().isBefore(now)).count(),
            count(jdbc.queryForObject("SELECT COUNT(*) FROM collaboration_notifications WHERE project_id=? AND recipient_actor_id=? AND read_at IS NULL", Integer.class, projectId, actor.id()))
        );
    }

    @Transactional
    public WorkItem create(String projectId, String title, String description, String objectType, String objectId,
        String objectLabel, String objectHref, String priority, String assigneeActorId, Instant dueAt, Actor actor) {
        requireContributor(projectId, actor);
        validateAssignee(projectId, assigneeActorId);
        Instant now = Instant.now();
        String id = "urn:work-item:" + UUID.randomUUID();
        jdbc.update("INSERT INTO collaboration_work_items (id,project_id,title,description,object_type,object_id,object_label,object_href,source_type,source_key,priority,status,assignee_actor_id,due_at,created_by,created_at,updated_by,updated_at,resolved_by,resolved_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            id, projectId, required(title, "Work item title"), text(description), allowed(objectType, OBJECT_TYPES, "object type"),
            required(objectId, "Object id"), required(objectLabel, "Object label"), href(objectHref), "MANUAL", null,
            allowed(priority, PRIORITIES, "priority"), "OPEN", blankToNull(assigneeActorId), offset(dueAt), actor.id(), offset(now), actor.id(), offset(now), null, null);
        watch(id, actor.id());
        if (assigneeActorId != null && !assigneeActorId.isBlank()) {
            watch(id, assigneeActorId);
            notify(projectId, assigneeActorId, "ASSIGNED", "You have a new work item assigned", required(title, "Work item title"), id, "/work-items?item=" + encodeId(id));
        }
        audit.record(projectId, "collaboration.work-item.created", actor.id(), id, null, "Created work item for " + objectType + " " + objectId);
        return requiredItem(id, actor);
    }

    @Transactional
    public WorkItem update(String id, String title, String description, String priority, String status,
        String assigneeActorId, Instant dueAt, Actor actor) {
        lockWorkItemOrNotFound(id);
        WorkItem current = requiredItem(id, actor);
        ensureCanManage(current, actor);
        validateAssignee(current.projectId(), assigneeActorId);
        String nextStatus = allowed(status, STATUSES, "work item status");
        Instant now = Instant.now();
        boolean completed = !isOpen(nextStatus);
        jdbc.update("UPDATE collaboration_work_items SET title=?,description=?,priority=?,status=?,assignee_actor_id=?,due_at=?,updated_by=?,updated_at=?,resolved_by=?,resolved_at=? WHERE id=?",
            required(title, "Work item title"), text(description), allowed(priority, PRIORITIES, "priority"), nextStatus,
            blankToNull(assigneeActorId), offset(dueAt), actor.id(), offset(now), completed ? actor.id() : null, completed ? offset(now) : null, id);
        if (assigneeActorId != null && !assigneeActorId.isBlank()) {
            watch(id, assigneeActorId);
            if (!assigneeActorId.equals(current.assigneeActorId()) && !assigneeActorId.equals(actor.id()))
                notify(current.projectId(), assigneeActorId, "ASSIGNED", "Work item assigned to you", title, id, "/work-items?item=" + encodeId(id));
        }
        notifyWatchers(current, actor.id(), "STATUS_CHANGED", "Work item status updated", title + " · " + nextStatus, Set.of());
        audit.record(current.projectId(), "collaboration.work-item.updated", actor.id(), id, null, "Updated work item status to " + nextStatus);
        return requiredItem(id, actor);
    }

    public WorkItem get(String id, Actor actor) {
        return requiredItem(id, actor);
    }

    @Transactional
    public WorkItem follow(String id, boolean following, Actor actor) {
        lockWorkItemOrNotFound(id);
        WorkItem item = requiredItem(id, actor);
        requireContributor(item.projectId(), actor);
        if (following) watch(id, actor.id());
        else jdbc.update("DELETE FROM collaboration_work_item_watchers WHERE work_item_id=? AND actor_id=?", id, actor.id());
        audit.record(item.projectId(), following ? "collaboration.work-item.followed" : "collaboration.work-item.unfollowed", actor.id(), id, null, following ? "Followed work item" : "Unfollowed work item");
        return requiredItem(id, actor);
    }

    public List<WorkItemComment> comments(String id, Actor actor) {
        requiredItem(id, actor);
        java.util.Map<String, List<String>> mentionsByComment = new java.util.LinkedHashMap<>();
        jdbc.query(
            "SELECT m.comment_id, m.actor_id FROM collaboration_comment_mentions m " +
            "JOIN collaboration_comments c ON c.id = m.comment_id " +
            "WHERE c.work_item_id = ? AND c.deleted_at IS NULL ORDER BY m.comment_id, m.actor_id",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                mentionsByComment.computeIfAbsent(rs.getString("comment_id"), k -> new java.util.ArrayList<>()).add(rs.getString("actor_id"));
            },
            id
        );
        return jdbc.query(
            commentSelect() + " WHERE c.work_item_id=? AND c.deleted_at IS NULL ORDER BY c.created_at,c.id",
            (rs, row) -> mapCommentWithMentions(rs, mentionsByComment.getOrDefault(rs.getString("id"), List.of())),
            id
        );
    }

    @Transactional
    public WorkItemComment comment(String id, String body, List<String> mentions, Actor actor) {
        lockWorkItemOrNotFound(id);
        WorkItem item = requiredItem(id, actor);
        requireContributor(item.projectId(), actor);
        List<String> normalizedMentions = mentions == null ? List.of() : mentions.stream().filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().toList();
        normalizedMentions.forEach(mention -> validateAssignee(item.projectId(), mention));
        String commentId = "urn:work-item-comment:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO collaboration_comments (id,work_item_id,body,created_by,created_at,updated_at,resolved_by,resolved_at,deleted_at) VALUES (?,?,?,?,?,?,?,?,?)",
            commentId, id, required(body, "Comment body"), actor.id(), offset(now), offset(now), null, null, null);
        for (String mention : normalizedMentions)
            jdbc.update("INSERT INTO collaboration_comment_mentions (comment_id,actor_id) VALUES (?,?)", commentId, mention);
        watch(id, actor.id());
        for (String mention : normalizedMentions) {
            watch(id, mention);
            if (!mention.equals(actor.id())) notify(item.projectId(), mention, "MENTION", "You were mentioned in a discussion", item.title(), id, "/work-items?item=" + encodeId(id));
        }
        notifyWatchers(item, actor.id(), "COMMENT", "New comment on work item", item.title(), new LinkedHashSet<>(normalizedMentions));
        audit.record(item.projectId(), "collaboration.comment.created", actor.id(), commentId, null, "Commented on work item " + id);
        return requiredComment(commentId, actor);
    }

    @Transactional
    public WorkItemComment updateComment(String commentId, String body, Actor actor) {
        lockCommentOrNotFound(commentId);
        WorkItemComment comment = requiredComment(commentId, actor);
        WorkItem item = requiredItem(comment.workItemId(), actor);
        requireContributor(item.projectId(), actor);
        if (!actor.id().equals(comment.createdBy())) throw new AccessDeniedException(403, "Only the comment author can edit it");
        jdbc.update("UPDATE collaboration_comments SET body=?,updated_at=? WHERE id=? AND deleted_at IS NULL", required(body, "Comment body"), offset(Instant.now()), commentId);
        return requiredComment(commentId, actor);
    }

    @Transactional
    public void deleteComment(String commentId, Actor actor) {
        lockCommentOrNotFound(commentId);
        WorkItemComment comment = requiredComment(commentId, actor);
        WorkItem item = requiredItem(comment.workItemId(), actor);
        requireContributor(item.projectId(), actor);
        boolean owner = access.roles(item.projectId(), actor.id()).contains(ProjectRole.OWNER);
        if (!owner && !actor.id().equals(comment.createdBy())) throw new AccessDeniedException(403, "Only the comment author or Owner can delete it");
        jdbc.update("UPDATE collaboration_comments SET deleted_at=?,updated_at=? WHERE id=?", offset(Instant.now()), offset(Instant.now()), commentId);
        audit.record(item.projectId(), "collaboration.comment.deleted", actor.id(), commentId, null, "Deleted comment from work item " + item.id());
    }

    @Transactional
    public WorkItemComment resolveComment(String commentId, boolean resolved, Actor actor) {
        lockCommentOrNotFound(commentId);
        WorkItemComment comment = requiredComment(commentId, actor);
        WorkItem item = requiredItem(comment.workItemId(), actor);
        requireContributor(item.projectId(), actor);
        boolean owner = access.roles(item.projectId(), actor.id()).contains(ProjectRole.OWNER);
        if (!owner && !actor.id().equals(comment.createdBy()) && !actor.id().equals(item.createdBy()) && !actor.id().equals(item.assigneeActorId()))
            throw new AccessDeniedException(403, "Only the discussion author, task owner, assignee or project Owner can resolve it");
        jdbc.update("UPDATE collaboration_comments SET resolved_by=?,resolved_at=?,updated_at=? WHERE id=?",
            resolved ? actor.id() : null, resolved ? offset(Instant.now()) : null, offset(Instant.now()), commentId);
        audit.record(item.projectId(), resolved ? "collaboration.comment.resolved" : "collaboration.comment.reopened", actor.id(), commentId, null, resolved ? "Resolved discussion" : "Reopened discussion");
        return requiredComment(commentId, actor);
    }

    public List<CollaborationNotification> notifications(String projectId, boolean unreadOnly, Actor actor) {
        access.requireMember(projectId, actor);
        String suffix = unreadOnly ? " AND read_at IS NULL" : "";
        return jdbc.query(notificationSelect() + " WHERE project_id=? AND recipient_actor_id=?" + suffix + " ORDER BY created_at DESC,id",
            this::mapNotification, projectId, actor.id());
    }

    @Transactional
    public CollaborationNotification readNotification(String id, Actor actor) {
        CollaborationNotification notification = requiredNotification(id, actor);
        jdbc.update("UPDATE collaboration_notifications SET read_at=COALESCE(read_at,?) WHERE id=?", offset(Instant.now()), id);
        return requiredNotification(id, actor);
    }

    @Transactional
    public int readAllNotifications(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.update("UPDATE collaboration_notifications SET read_at=? WHERE project_id=? AND recipient_actor_id=? AND read_at IS NULL", offset(Instant.now()), projectId, actor.id());
    }

    @Transactional
    public WorkItem upsertAutomated(String projectId, String sourceKey, String title, String description, String objectType,
        String objectId, String objectLabel, String objectHref, String priority, String assigneeActorId, String eventActorId) {
        return upsertAutomatedInternal(projectId,sourceKey,title,description,objectType,objectId,objectLabel,objectHref,priority,assigneeActorId,eventActorId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public WorkItem upsertAutomatedInCurrentTransaction(String projectId,String sourceKey,String title,String description,String objectType,
            String objectId,String objectLabel,String objectHref,String priority,String assigneeActorId,String eventActorId) {
        return upsertAutomatedInternal(projectId,sourceKey,title,description,objectType,objectId,objectLabel,objectHref,priority,assigneeActorId,eventActorId);
    }
    private WorkItem upsertAutomatedInternal(String projectId,String sourceKey,String title,String description,String objectType,
            String objectId,String objectLabel,String objectHref,String priority,String assigneeActorId,String eventActorId) {
        String effectiveAssignee = blankToNull(assigneeActorId);
        if (effectiveAssignee != null && !isProjectMember(projectId, effectiveAssignee)) {
            effectiveAssignee = null;
        }
        validateAssignee(projectId, effectiveAssignee);
        String normalizedSourceKey = required(sourceKey, "Automation source key");
        String nextTitle = required(title, "Work item title");
        String nextDescription = text(description);
        String nextObjectType = allowed(objectType, OBJECT_TYPES, "object type");
        String nextObjectId = required(objectId, "Object id");
        String nextObjectLabel = required(objectLabel, "Object label");
        String nextHref = href(objectHref);
        String nextPriority = allowed(priority, PRIORITIES, "priority");
        String nextAssignee = effectiveAssignee;
        boolean isPg = io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc);
        if (!isPg) {
            jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", String.class, projectId);
        }
        List<AutomationState> existing = jdbc.query(
            "SELECT id,title,description,priority,status,assignee_actor_id FROM collaboration_work_items WHERE project_id=? AND source_key=? FOR UPDATE",
            (rs,row)->new AutomationState(rs.getString("id"),rs.getString("title"),rs.getString("description"),rs.getString("priority"),rs.getString("status"),rs.getString("assignee_actor_id")),
            projectId, normalizedSourceKey
        );
        Instant now = Instant.now();
        String id = null;
        boolean notifyChange = false;
        if (existing.isEmpty()) {
            String candidateId = "urn:work-item:" + UUID.randomUUID();
            int inserted;
            if (isPg) {
                inserted = jdbc.update(
                    "INSERT INTO collaboration_work_items (id,project_id,title,description,object_type,object_id,object_label,object_href,source_type,source_key,priority,status,assignee_actor_id,due_at,created_by,created_at,updated_by,updated_at,resolved_by,resolved_at) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (project_id, source_key) DO NOTHING",
                    candidateId, projectId, nextTitle, nextDescription, nextObjectType, nextObjectId,
                    nextObjectLabel, nextHref, "AUTOMATION", normalizedSourceKey, nextPriority, "OPEN",
                    nextAssignee, null, eventActorId, offset(now), eventActorId, offset(now), null, null
                );
            } else {
                inserted = jdbc.update(
                    "INSERT INTO collaboration_work_items (id,project_id,title,description,object_type,object_id,object_label,object_href,source_type,source_key,priority,status,assignee_actor_id,due_at,created_by,created_at,updated_by,updated_at,resolved_by,resolved_at) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    candidateId, projectId, nextTitle, nextDescription, nextObjectType, nextObjectId,
                    nextObjectLabel, nextHref, "AUTOMATION", normalizedSourceKey, nextPriority, "OPEN",
                    nextAssignee, null, eventActorId, offset(now), eventActorId, offset(now), null, null
                );
            }
            if (inserted == 1) {
                id = candidateId;
                notifyChange = true;
            } else {
                existing = jdbc.query(
                    "SELECT id,title,description,priority,status,assignee_actor_id FROM collaboration_work_items WHERE project_id=? AND source_key=? FOR UPDATE",
                    (rs,row)->new AutomationState(rs.getString("id"),rs.getString("title"),rs.getString("description"),rs.getString("priority"),rs.getString("status"),rs.getString("assignee_actor_id")),
                    projectId, normalizedSourceKey
                );
            }
        }
        if (id == null) {
            AutomationState previous = existing.getFirst();
            id = previous.id();
            notifyChange = !isOpen(previous.status())
                || !Objects.equals(previous.title(), nextTitle)
                || !Objects.equals(previous.description(), nextDescription)
                || !Objects.equals(previous.priority(), nextPriority)
                || !Objects.equals(previous.assigneeActorId(), nextAssignee);
            if (notifyChange) {
                jdbc.update(
                    "UPDATE collaboration_work_items SET title=?,description=?,object_type=?,object_id=?,object_label=?,object_href=?,priority=?,status='OPEN',assignee_actor_id=?,updated_by=?,updated_at=?,resolved_by=NULL,resolved_at=NULL WHERE id=?",
                    nextTitle, nextDescription, nextObjectType, nextObjectId, nextObjectLabel, nextHref, nextPriority, nextAssignee, eventActorId, offset(now), id
                );
            }
        }
        if (effectiveAssignee != null) {
            watch(id, effectiveAssignee);
            if (notifyChange && !effectiveAssignee.equals(eventActorId)) notify(projectId, effectiveAssignee, "AUTOMATION", title, description, id, "/work-items?item=" + encodeId(id));
        }
        if(notifyChange)audit.record(projectId, "collaboration.work-item.automated", eventActorId, id, null, "Upserted automated work item " + normalizedSourceKey);
        return itemForSystem(id, effectiveAssignee == null ? eventActorId : effectiveAssignee);
    }

    @Transactional
    public void resolveAutomated(String projectId, String sourceKey, String eventActorId, String resolution) {
        List<String> ids = jdbc.queryForList(
            "SELECT id FROM collaboration_work_items WHERE project_id=? AND source_key=? AND source_type='AUTOMATION'",
            String.class, projectId, required(sourceKey, "Automation source key")
        );
        if (ids.isEmpty()) return;
        Instant now = Instant.now();
        jdbc.update("""
            UPDATE collaboration_work_items
            SET status='RESOLVED',description=?,updated_by=?,updated_at=?,resolved_by=?,resolved_at=?
            WHERE id=?
            """, text(resolution), eventActorId, offset(now), eventActorId, offset(now), ids.getFirst());
        audit.record(projectId, "collaboration.work-item.automated-resolved", eventActorId, ids.getFirst(), null,
            "Resolved automated work item " + sourceKey);
    }

    public String firstMemberWithRole(String projectId, ProjectRole preferred) {
        List<String> actors = jdbc.queryForList("SELECT actor_id FROM project_member_roles WHERE project_id=? AND role=? ORDER BY actor_id", String.class, projectId, preferred.name());
        if (!actors.isEmpty()) return actors.getFirst();
        return jdbc.queryForObject("SELECT actor_id FROM project_member_roles WHERE project_id=? AND role='OWNER' ORDER BY actor_id LIMIT 1", String.class, projectId);
    }

    private WorkItem requiredItem(String id, Actor actor) {
        List<WorkItem> items = jdbc.query(workItemSelect() + " WHERE wi.id=?", (result, row) -> mapWorkItem(result, actor.id()), actor.id(), id);
        if (items.isEmpty()) throw new AccessDeniedException(404, "Work item not found");
        access.requireMember(items.getFirst().projectId(), actor);
        return items.getFirst();
    }

    private WorkItem itemForSystem(String id, String perspectiveActorId) {
        return jdbc.query(workItemSelect() + " WHERE wi.id=?", (result, row) -> mapWorkItem(result, perspectiveActorId), perspectiveActorId, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Work item not found"));
    }

    private WorkItemComment requiredComment(String id, Actor actor) {
        List<WorkItemComment> comments = jdbc.query(commentSelect() + " WHERE c.id=? AND c.deleted_at IS NULL", this::mapComment, id);
        if (comments.isEmpty()) throw new AccessDeniedException(404, "Comment not found");
        requiredItem(comments.getFirst().workItemId(), actor);
        return comments.getFirst();
    }

    private CollaborationNotification requiredNotification(String id, Actor actor) {
        List<CollaborationNotification> values = jdbc.query(notificationSelect() + " WHERE id=? AND recipient_actor_id=?", this::mapNotification, id, actor.id());
        if (values.isEmpty()) throw new AccessDeniedException(404, "Notification not found");
        access.requireMember(values.getFirst().projectId(), actor);
        return values.getFirst();
    }

    private void requireContributor(String projectId, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER, ProjectRole.REVIEWER, ProjectRole.OPERATOR, ProjectRole.PUBLISHER);
    }

    private void ensureCanManage(WorkItem item, Actor actor) {
        requireContributor(item.projectId(), actor);
        boolean owner = access.roles(item.projectId(), actor.id()).contains(ProjectRole.OWNER);
        if (!owner && !actor.id().equals(item.createdBy()) && !actor.id().equals(item.assigneeActorId()))
            throw new AccessDeniedException(403, "Only the task creator, assignee or project Owner can update it");
    }

    private boolean isProjectMember(String projectId, String actorId) {
        if (actorId == null || actorId.isBlank()) return false;
        Boolean exists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM project_members WHERE project_id=? AND actor_id=?)", Boolean.class, projectId, actorId.trim());
        return Boolean.TRUE.equals(exists);
    }

    private void validateAssignee(String projectId, String actorId) {
        if (actorId == null || actorId.isBlank()) return;
        if (!isProjectMember(projectId, actorId)) throw new AccessDeniedException(422, "Assignee must be a project member");
    }

    private void watch(String workItemId, String actorId) {
        if (io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)) {
            jdbc.update(
                "INSERT INTO collaboration_work_item_watchers (work_item_id,actor_id,created_at) VALUES (?,?,?) ON CONFLICT (work_item_id, actor_id) DO NOTHING",
                workItemId, actorId, offset(Instant.now())
            );
        } else {
            jdbc.queryForList("SELECT id FROM collaboration_work_items WHERE id = ? FOR UPDATE", String.class, workItemId);
            jdbc.update(
                "INSERT INTO collaboration_work_item_watchers (work_item_id,actor_id,created_at) " +
                "SELECT ?,?,? WHERE NOT EXISTS (SELECT 1 FROM collaboration_work_item_watchers WHERE work_item_id=? AND actor_id=?)",
                workItemId, actorId, offset(Instant.now()), workItemId, actorId
            );
        }
    }

    private void lockWorkItemOrNotFound(String id) {
        if (jdbc.queryForList("SELECT id FROM collaboration_work_items WHERE id = ? FOR UPDATE", String.class, id).isEmpty()) {
            throw new AccessDeniedException(404, "Work item not found");
        }
    }

    private void lockCommentOrNotFound(String id) {
        if (jdbc.queryForList("SELECT id FROM collaboration_comments WHERE id = ? AND deleted_at IS NULL FOR UPDATE", String.class, id).isEmpty()) {
            throw new AccessDeniedException(404, "Comment not found");
        }
    }

    private void notifyWatchers(WorkItem item, String excludedActor, String type, String title, String detail, Set<String> alreadyNotified) {
        List<String> recipients = jdbc.queryForList(
            "SELECT w.actor_id FROM collaboration_work_item_watchers w " +
            "JOIN project_members pm ON pm.project_id = ? AND pm.actor_id = w.actor_id " +
            "WHERE w.work_item_id = ? ORDER BY w.actor_id",
            String.class, item.projectId(), item.id()
        );
        for (String recipient : recipients)
            if (!recipient.equals(excludedActor) && !alreadyNotified.contains(recipient)) notify(item.projectId(), recipient, type, title, detail, item.id(), "/work-items?item=" + encodeId(item.id()));
    }

    private void notify(String projectId, String recipient, String type, String title, String detail, String workItemId, String objectHref) {
        jdbc.update("INSERT INTO collaboration_notifications (id,project_id,recipient_actor_id,notification_type,title,detail,work_item_id,object_href,created_at,read_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            "urn:notification:" + UUID.randomUUID(), projectId, recipient, type, title, truncate(detail, 1000), workItemId, href(objectHref), offset(Instant.now()), null);
    }

    private WorkItem mapWorkItem(ResultSet result, String actorId) throws SQLException {
        return new WorkItem(result.getString("id"), result.getString("project_id"), result.getString("title"), result.getString("description"),
            result.getString("object_type"), result.getString("object_id"), result.getString("object_label"), result.getString("object_href"),
            result.getString("source_type"), result.getString("source_key"), result.getString("priority"), result.getString("status"),
            result.getString("assignee_actor_id"), instant(result, "due_at"), result.getString("created_by"), instant(result, "created_at"),
            result.getString("updated_by"), instant(result, "updated_at"), result.getString("resolved_by"), instant(result, "resolved_at"),
            result.getBoolean("watching"), result.getInt("comment_count"));
    }

    private WorkItemComment mapComment(ResultSet result, int row) throws SQLException {
        String id = result.getString("id");
        List<String> mentions = jdbc.queryForList("SELECT actor_id FROM collaboration_comment_mentions WHERE comment_id=? ORDER BY actor_id", String.class, id);
        return mapCommentWithMentions(result, mentions);
    }

    private WorkItemComment mapCommentWithMentions(ResultSet result, List<String> mentions) throws SQLException {
        return new WorkItemComment(result.getString("id"), result.getString("work_item_id"), result.getString("body"), result.getString("created_by"),
            instant(result, "created_at"), instant(result, "updated_at"), result.getString("resolved_by"), instant(result, "resolved_at"), mentions);
    }

    private CollaborationNotification mapNotification(ResultSet result, int row) throws SQLException {
        return new CollaborationNotification(result.getString("id"), result.getString("project_id"), result.getString("recipient_actor_id"),
            result.getString("notification_type"), result.getString("title"), result.getString("detail"), result.getString("work_item_id"),
            result.getString("object_href"), instant(result, "created_at"), instant(result, "read_at"));
    }

    private static String workItemSelect() {
        return "SELECT wi.*,EXISTS(SELECT 1 FROM collaboration_work_item_watchers w WHERE w.work_item_id=wi.id AND w.actor_id=?) AS watching," +
            "(SELECT COUNT(*) FROM collaboration_comments c WHERE c.work_item_id=wi.id AND c.deleted_at IS NULL) AS comment_count FROM collaboration_work_items wi";
    }

    private static String commentSelect() { return "SELECT c.* FROM collaboration_comments c"; }
    private static String notificationSelect() { return "SELECT * FROM collaboration_notifications"; }
    private static boolean isOpen(String status) { return "OPEN".equals(status) || "IN_PROGRESS".equals(status); }
    private static int count(Integer value) { return value == null ? 0 : value; }
    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value.trim(); }
    private static String required(String value, String label) { if (value == null || value.isBlank()) throw new AccessDeniedException(422, label + " is required"); return value.trim(); }
    private static String allowed(String value, Set<String> accepted, String label) { String normalized = required(value, label).toUpperCase(Locale.ROOT); if (!accepted.contains(normalized)) throw new AccessDeniedException(422, "Unsupported " + label + ": " + value); return normalized; }
    private static String href(String value) { String normalized = required(value, "Object href"); if (!normalized.startsWith("/") || normalized.startsWith("//")) throw new AccessDeniedException(422, "Object href must be an internal product path"); return normalized; }
    private static String encodeId(String value) { return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8); }
    private static String truncate(String value, int max) { String normalized = text(value); return normalized.length() <= max ? normalized : normalized.substring(0, max); }
    private static OffsetDateTime offset(Instant value) { return value == null ? null : value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet result, String column) throws SQLException { OffsetDateTime value = result.getObject(column, OffsetDateTime.class); return value == null ? null : value.toInstant(); }
    private record AutomationState(String id,String title,String description,String priority,String status,String assigneeActorId){}
}
