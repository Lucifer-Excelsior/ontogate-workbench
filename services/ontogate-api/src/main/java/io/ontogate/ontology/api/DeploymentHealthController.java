// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.operations.StorageReconciliationService;
import io.ontogate.ontology.operations.StorageReconciliationService.ReconciliationResult;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1/health")
public class DeploymentHealthController {
    private final DeploymentReadinessService readiness;
    private final StorageReconciliationService reconciliation;
    private final ActorResolver actors;
    private final JdbcTemplate jdbc;
    private final String identityMode;

    @Autowired
    public DeploymentHealthController(
        DeploymentReadinessService readiness,
        StorageReconciliationService reconciliation,
        ActorResolver actors,
        JdbcTemplate jdbc,
        @Value("${ontology.platform.security.identity-mode:LOCAL}") String identityMode
    ) {
        this.readiness = readiness;
        this.reconciliation = reconciliation;
        this.actors = actors;
        this.jdbc = jdbc;
        this.identityMode = identityMode == null ? "LOCAL" : identityMode.trim().toUpperCase();
    }

    public DeploymentHealthController(DeploymentReadinessService readiness) {
        this(readiness, null, null, null, "LOCAL");
    }

    @GetMapping("/live")
    public HealthProbe live() {
        return new HealthProbe("LIVE", Instant.now(), Map.of(
            "process", new DeploymentReadinessService.ComponentHealth("UP", true, "API process is running", Map.of())
        ));
    }

    @GetMapping("/ready")
    public ResponseEntity<HealthProbe> ready() {
        var report = readiness.check();
        HealthProbe body = new HealthProbe(report.status(), Instant.now(), report.components());
        return "READY".equals(report.status())
            ? ResponseEntity.ok(body)
            : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    @GetMapping("/storage-reconciliations")
    public List<ReconciliationResult> storageReconciliations(
        @RequestParam(defaultValue = "10") int limit,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        requireOperationsPrivilege(actor);
        return reconciliation.recentForTenant(actor.tenantId(), actor.organizationId(), limit);
    }

    @PostMapping("/storage-reconciliations")
    @ResponseStatus(HttpStatus.CREATED)
    public ReconciliationResult triggerStorageReconciliation(
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        requireOperationsPrivilege(actor);
        return reconciliation.reconcileForTenant(actor.tenantId(), actor.organizationId());
    }

    private void requireOperationsPrivilege(Actor actor) {
        if (jdbc == null) return;
        Boolean isOrgAdmin = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM identity_organization_roles r " +
            "JOIN identity_organization_memberships m ON m.organization_id = r.organization_id AND m.user_id = r.user_id " +
            "JOIN identity_users u ON u.id = r.user_id " +
            "JOIN identity_organizations o ON o.id = r.organization_id " +
            "JOIN identity_tenants t ON t.id = o.tenant_id " +
            "WHERE r.organization_id = ? AND o.tenant_id = ? AND r.user_id = ? AND r.role = 'ORGANIZATION_ADMIN' " +
            "AND m.status = 'ACTIVE' AND u.status = 'ACTIVE' AND o.status = 'ACTIVE' AND t.status = 'ACTIVE')",
            Boolean.class, actor.organizationId(), actor.tenantId(), actor.id()
        );
        if (Boolean.TRUE.equals(isOrgAdmin)) return;
        Boolean hasProjectAdminOrOps = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM project_member_roles pmr JOIN projects p ON p.id = pmr.project_id " +
            "WHERE pmr.actor_id = ? AND pmr.role IN ('OWNER', 'OPERATOR') AND p.tenant_id = ? AND p.organization_id = ?)",
            Boolean.class, actor.id(), actor.tenantId(), actor.organizationId()
        );
        if (Boolean.TRUE.equals(hasProjectAdminOrOps)) return;
        if ("LOCAL".equals(identityMode)) {
            Integer orgProjectCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM projects WHERE tenant_id = ? AND organization_id = ?",
                Integer.class, actor.tenantId(), actor.organizationId()
            );
            if (orgProjectCount != null && orgProjectCount == 0) return;
        }
        throw new AccessDeniedException(403, "Storage reconciliation operations require organization administrator, project owner, or operator privileges");
    }

    public record HealthProbe(
        String status,
        Instant checkedAt,
        Map<String, DeploymentReadinessService.ComponentHealth> components
    ) {}
}
