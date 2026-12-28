// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.collaboration.CollaborationModels.*;

import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.collaboration.CollaborationService;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class CollaborationController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";
    private final CollaborationService collaboration;
    private final ActorResolver actors;

    public CollaborationController(CollaborationService collaboration, ActorResolver actors) {
        this.collaboration = collaboration;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/work-items")
    public List<WorkItem> list(@PathVariable String projectId, @RequestParam(defaultValue = "ALL") String scope,
        @RequestParam(defaultValue = "") String status, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.list(projectId, scope, status, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/work-center-summary")
    public WorkCenterSummary summary(@PathVariable String projectId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.summary(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/work-items")
    public ResponseEntity<WorkItem> create(@PathVariable String projectId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName, @Valid @RequestBody CreateWorkItemRequest request) {
        return ResponseEntity.status(201).body(collaboration.create(projectId, request.title(), request.description(), request.objectType(),
            request.objectId(), request.objectLabel(), request.objectHref(), request.priority(), request.assigneeActorId(), request.dueAt(), actors.resolve(actorId, actorName)));
    }

    @GetMapping("/work-items/{workItemId}")
    public WorkItem get(@PathVariable String workItemId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.get(workItemId, actors.resolve(actorId, actorName));
    }

    @PutMapping("/work-items/{workItemId}")
    public WorkItem update(@PathVariable String workItemId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName, @Valid @RequestBody UpdateWorkItemRequest request) {
        return collaboration.update(workItemId, request.title(), request.description(), request.priority(), request.status(),
            request.assigneeActorId(), request.dueAt(), actors.resolve(actorId, actorName));
    }

    @PutMapping("/work-items/{workItemId}/watch")
    public WorkItem follow(@PathVariable String workItemId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.follow(workItemId, true, actors.resolve(actorId, actorName));
    }

    @DeleteMapping("/work-items/{workItemId}/watch")
    public WorkItem unfollow(@PathVariable String workItemId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.follow(workItemId, false, actors.resolve(actorId, actorName));
    }

    @GetMapping("/work-items/{workItemId}/comments")
    public List<WorkItemComment> comments(@PathVariable String workItemId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.comments(workItemId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/work-items/{workItemId}/comments")
    public ResponseEntity<WorkItemComment> comment(@PathVariable String workItemId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName, @Valid @RequestBody SaveCommentRequest request) {
        return ResponseEntity.status(201).body(collaboration.comment(workItemId, request.body(), request.mentionActorIds(), actors.resolve(actorId, actorName)));
    }

    @PutMapping("/work-item-comments/{commentId}")
    public WorkItemComment updateComment(@PathVariable String commentId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName, @Valid @RequestBody UpdateCommentRequest request) {
        return collaboration.updateComment(commentId, request.body(), actors.resolve(actorId, actorName));
    }

    @DeleteMapping("/work-item-comments/{commentId}")
    public ResponseEntity<Void> deleteComment(@PathVariable String commentId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        collaboration.deleteComment(commentId, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/work-item-comments/{commentId}/resolution")
    public WorkItemComment resolveComment(@PathVariable String commentId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName, @Valid @RequestBody ResolveCommentRequest request) {
        return collaboration.resolveComment(commentId, request.resolved(), actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/notifications")
    public List<CollaborationNotification> notifications(@PathVariable String projectId, @RequestParam(defaultValue = "false") boolean unreadOnly,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId, @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.notifications(projectId, unreadOnly, actors.resolve(actorId, actorName));
    }

    @PatchMapping("/notifications/{notificationId}/read")
    public CollaborationNotification read(@PathVariable String notificationId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return collaboration.readNotification(notificationId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/notifications/read-all")
    public ReadAllResponse readAll(@PathVariable String projectId, @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return new ReadAllResponse(collaboration.readAllNotifications(projectId, actors.resolve(actorId, actorName)));
    }

    public record CreateWorkItemRequest(@NotBlank String title, String description, @NotBlank String objectType,
        @NotBlank String objectId, @NotBlank String objectLabel, @NotBlank String objectHref, @NotBlank String priority,
        String assigneeActorId, Instant dueAt) {}
    public record UpdateWorkItemRequest(@NotBlank String title, String description, @NotBlank String priority,
        @NotBlank String status, String assigneeActorId, Instant dueAt) {}
    public record SaveCommentRequest(@NotBlank String body, List<String> mentionActorIds) {}
    public record UpdateCommentRequest(@NotBlank String body) {}
    public record ResolveCommentRequest(@NotNull Boolean resolved) {}
    public record ReadAllResponse(int updatedCount) {}
}
