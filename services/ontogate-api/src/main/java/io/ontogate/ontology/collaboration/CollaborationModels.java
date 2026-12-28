// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

import java.time.Instant;
import java.util.List;

public final class CollaborationModels {
    private CollaborationModels() {}

    public record WorkItem(
        String id,
        String projectId,
        String title,
        String description,
        String objectType,
        String objectId,
        String objectLabel,
        String objectHref,
        String sourceType,
        String sourceKey,
        String priority,
        String status,
        String assigneeActorId,
        Instant dueAt,
        String createdBy,
        Instant createdAt,
        String updatedBy,
        Instant updatedAt,
        String resolvedBy,
        Instant resolvedAt,
        boolean watching,
        int commentCount
    ) {}

    public record WorkItemComment(
        String id,
        String workItemId,
        String body,
        String createdBy,
        Instant createdAt,
        Instant updatedAt,
        String resolvedBy,
        Instant resolvedAt,
        List<String> mentionActorIds
    ) {}

    public record CollaborationNotification(
        String id,
        String projectId,
        String recipientActorId,
        String notificationType,
        String title,
        String detail,
        String workItemId,
        String objectHref,
        Instant createdAt,
        Instant readAt
    ) {}

    public record WorkCenterSummary(
        int assignedOpen,
        int createdOpen,
        int watchingOpen,
        int overdue,
        int unreadNotifications
    ) {}
}
