// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static io.ontogate.ontology.materialization.ProductionMaterializationModels.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.HexFormat;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.collaboration.CollaborationService;
import io.ontogate.ontology.materialization.MaterializationModels.MaterializationPlan;
import io.ontogate.ontology.materialization.MaterializationModels.MaterializationRun;
import io.ontogate.ontology.materialization.MaterializationModels.ProductionExecutionProfile;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.SolutionService;

@Service
public class ProductionMaterializationService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ProductionMaterializationService.class);
    private static final Set<String> SCHEDULE_KINDS = Set.of("MANUAL", "INTERVAL");
    private static final Set<String> INCREMENTAL_MODES = Set.of("FULL", "WATERMARK");
    private static final Set<String> CURSOR_STRATEGIES = Set.of("WATERMARK", "UPDATED_AT", "PRIMARY_KEY");
    private static final Set<String> DELETION_POLICIES = Set.of("IGNORE", "SOFT_DELETE", "TOMBSTONE");
    private static final Set<String> PAGINATION_MODES = Set.of("SINGLE", "OFFSET");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MaterializationService materializations;
    private final ProjectAccessService access;
    private final SolutionService solutions;
    private final AuditService audit;
    private final GraphStoreService graphStores;
    private final CollaborationService collaboration;
    private final boolean schedulerEnabled;
    private final ScheduledExecutorService leaseScheduler;
    private final Duration lockLease;
    private final Duration lockHeartbeat;

    public ProductionMaterializationService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        MaterializationService materializations,
        ProjectAccessService access,
        SolutionService solutions,
        AuditService audit,
        GraphStoreService graphStores,
        CollaborationService collaboration,
        @Value("${ontology.platform.materialization.scheduler-enabled:true}") boolean schedulerEnabled,
        @Qualifier("materializationLeaseExecutor") ScheduledExecutorService leaseScheduler,
        @Value("${ontology.platform.materialization.lock-lease-seconds:120}") long lockLeaseSeconds,
        @Value("${ontology.platform.materialization.lock-heartbeat-seconds:30}") long lockHeartbeatSeconds
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.materializations = materializations;
        this.access = access;
        this.solutions = solutions;
        this.audit = audit;
        this.graphStores = graphStores;
        this.collaboration = collaboration;
        this.schedulerEnabled = schedulerEnabled;
        this.leaseScheduler = leaseScheduler;
        this.lockLease = Duration.ofSeconds(Math.max(30, lockLeaseSeconds));
        this.lockHeartbeat = Duration.ofSeconds(Math.max(5, Math.min(lockHeartbeatSeconds, Math.max(5, lockLeaseSeconds / 2))));
    }

    @Transactional
    public RunPolicy configure(
        String planId,
        String scheduleKind,
        Integer intervalMinutes,
        String incrementalMode,
        String cursorStrategy,
        String deletionPolicy,
        String watermarkSelector,
        String watermarkParameter,
        String paginationMode,
        String pageParameter,
        String pageSizeParameter,
        int pageSize,
        int maxPages,
        int batchSize,
        int rateLimitPerMinute,
        int executionTimeoutSeconds,
        double quarantineRateThreshold,
        int failureStreakThreshold,
        Actor actor
    ) {
        MaterializationPlan plan = materializations.plan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.OPERATOR);
        jdbc.queryForList("SELECT id FROM materialization_plans WHERE id = ? FOR UPDATE", String.class, planId);
        String schedule = allowed(scheduleKind, SCHEDULE_KINDS, "schedule kind");
        String incremental = allowed(incrementalMode, INCREMENTAL_MODES, "incremental mode");
        String cursor = allowed(cursorStrategy == null || cursorStrategy.isBlank() ? "WATERMARK" : cursorStrategy, CURSOR_STRATEGIES, "cursor strategy");
        String deletion = allowed(deletionPolicy == null || deletionPolicy.isBlank() ? "IGNORE" : deletionPolicy, DELETION_POLICIES, "deletion policy");
        String pagination = allowed(paginationMode, PAGINATION_MODES, "pagination mode");
        if ("INTERVAL".equals(schedule) && (intervalMinutes == null || intervalMinutes < 1 || intervalMinutes > 43_200)) {
            throw invalid("Interval minutes must be between 1 and 43200");
        }
        if ("WATERMARK".equals(incremental) && text(watermarkSelector).isBlank()) {
            throw invalid("Watermark selector is required for incremental execution");
        }
        if ("WATERMARK".equals(incremental)) materializations.validateSourceSelector(planId, watermarkSelector, actor);
        if ("DATABASE".equals(plan.resourceType()) && !"SINGLE".equals(pagination)) throw invalid("Database sources use governed keyset/offset paging and require pagination mode SINGLE");
        if ("API".equals(plan.resourceType()) && "WATERMARK".equals(incremental) && text(watermarkParameter).isBlank()) {
            throw invalid("API incremental execution requires a watermark query parameter");
        }
        if ("OFFSET".equals(pagination) && (text(pageParameter).isBlank() || text(pageSizeParameter).isBlank())) {
            throw invalid("Page and page-size parameters are required for API offset pagination");
        }
        range(pageSize, 1, 500, "Page size");
        range(maxPages, 1, 10_000, "Maximum pages");
        range(batchSize, 1, 5_000, "Batch size");
        range(rateLimitPerMinute, 1, 60_000, "Rate limit");
        range(executionTimeoutSeconds, 5, 86_400, "Execution timeout");
        if (quarantineRateThreshold < 0 || quarantineRateThreshold > 1) throw invalid("Quarantine threshold must be between 0 and 1");
        range(failureStreakThreshold, 1, 100, "Failure streak threshold");

        Instant now = Instant.now();
        List<String> existingStatuses = jdbc.queryForList(
            "SELECT status FROM materialization_run_policies WHERE plan_id = ?", String.class, planId);
        boolean exists = !existingStatuses.isEmpty();
        boolean paused = exists && "PAUSED".equalsIgnoreCase(existingStatuses.getFirst());
        Instant next = (!paused && "INTERVAL".equals(schedule)) ? now.plus(Duration.ofMinutes(intervalMinutes)) : null;
        if (exists) {
            jdbc.update(
                "UPDATE materialization_run_policies SET schedule_kind=?, interval_minutes=?, incremental_mode=?, cursor_strategy=?, deletion_policy=?, watermark_selector=?, " +
                "watermark_parameter=?, pagination_mode=?, page_parameter=?, page_size_parameter=?, page_size=?, max_pages=?, batch_size=?, " +
                "rate_limit_per_minute=?, execution_timeout_seconds=?, quarantine_rate_threshold=?, failure_streak_threshold=?, next_run_at=?, " +
                "tenant_id=?, organization_id=?, updated_by=?, updated_at=? WHERE plan_id=?",
                schedule, intervalMinutes, incremental, cursor, deletion, blank(watermarkSelector), blank(watermarkParameter), pagination, blank(pageParameter),
                blank(pageSizeParameter), pageSize, maxPages, batchSize, rateLimitPerMinute, executionTimeoutSeconds,
                quarantineRateThreshold, failureStreakThreshold, offset(next), actor.tenantId(), actor.organizationId(), actor.id(), offset(now), planId
            );
        } else {
            jdbc.update(
                "INSERT INTO materialization_run_policies (plan_id,schedule_kind,interval_minutes,incremental_mode,cursor_strategy,deletion_policy,watermark_selector,watermark_parameter," +
                "pagination_mode,page_parameter,page_size_parameter,page_size,max_pages,batch_size,rate_limit_per_minute,execution_timeout_seconds," +
                "quarantine_rate_threshold,failure_streak_threshold,status,next_run_at,last_successful_watermark,checkpoint_json,consecutive_failures," +
                "lock_token,locked_until,created_by,created_at,updated_by,updated_at,tenant_id,organization_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                planId, schedule, intervalMinutes, incremental, cursor, deletion, blank(watermarkSelector), blank(watermarkParameter), pagination,
                blank(pageParameter), blank(pageSizeParameter), pageSize, maxPages, batchSize, rateLimitPerMinute, executionTimeoutSeconds,
                quarantineRateThreshold, failureStreakThreshold, "ACTIVE", offset(next), null, "{}", 0, null, null,
                actor.id(), offset(now), actor.id(), offset(now), actor.tenantId(), actor.organizationId()
            );
        }
        audit.record(plan.projectId(), "materialization.policy.configured", actor.id(), planId, plan.ontologyRevision(),
            "Configured production execution policy " + schedule + "/" + incremental + "/" + cursor + "/" + deletion + "/" + pagination);
        return policy(planId, actor);
    }

    public RunPolicy policy(String planId, Actor actor) {
        MaterializationPlan plan = materializations.plan(planId, actor);
        access.requireMember(plan.projectId(), actor);
        return requiredPolicy(planId);
    }

    public List<RunPolicy> policies(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(policySelect() + " JOIN materialization_plans p ON p.id=mp.plan_id WHERE p.solution_id=? ORDER BY mp.updated_at DESC",
            this::mapPolicy, solutionId);
    }

    @Transactional
    public RunPolicy pause(String planId, Actor actor) {
        MaterializationPlan plan = materializations.plan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.OPERATOR);
        requiredPolicy(planId);
        jdbc.update("UPDATE materialization_run_policies SET status='PAUSED', next_run_at=NULL, updated_by=?, updated_at=? WHERE plan_id=?",
            actor.id(), offset(Instant.now()), planId);
        audit.record(plan.projectId(), "materialization.policy.paused", actor.id(), planId, plan.ontologyRevision(), "Paused automatic materialization execution");
        return requiredPolicy(planId);
    }

    @Transactional
    public RunPolicy resume(String planId, Actor actor) {
        MaterializationPlan plan = materializations.plan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.OPERATOR);
        RunPolicy policy = requiredPolicy(planId);
        Instant next = "INTERVAL".equals(policy.scheduleKind()) ? Instant.now() : null;
        jdbc.update("UPDATE materialization_run_policies SET status='ACTIVE', next_run_at=?, updated_by=?, updated_at=? WHERE plan_id=?",
            offset(next), actor.id(), offset(Instant.now()), planId);
        audit.record(plan.projectId(), "materialization.policy.resumed", actor.id(), planId, plan.ontologyRevision(), "Resumed automatic materialization execution");
        return requiredPolicy(planId);
    }

    public MaterializationRun runNow(String planId, Actor actor) {
        MaterializationPlan plan = materializations.plan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.OPERATOR);
        return executeClaimed(planId, actor, "MANUAL");
    }

    @Scheduled(fixedDelayString = "${ontology.platform.materialization.scheduler-poll-ms:5000}")
    public void executeDuePolicies() {
        if (!schedulerEnabled) return;
        executeDuePoliciesOnce();
    }

    public void executeDuePoliciesOnce() {
        List<Map<String, Object>> due = jdbc.queryForList(
            "SELECT plan_id, updated_by, tenant_id, organization_id FROM materialization_run_policies WHERE status='ACTIVE' AND schedule_kind='INTERVAL' " +
            "AND next_run_at IS NOT NULL AND next_run_at <= ? AND (locked_until IS NULL OR locked_until < ?) ORDER BY next_run_at LIMIT 10",
            offset(Instant.now()), offset(Instant.now()));
        for (Map<String, Object> item : due) {
            String duePlanId = String.valueOf(item.get("plan_id"));
            try {
                executeClaimed(duePlanId, scheduledActor(item), "SCHEDULED");
            } catch (RuntimeException error) {
                LOG.warn("Scheduled materialization execution failed for plan {}: {}", duePlanId, safe(error));
            }
        }
    }

    static Actor scheduledActor(Map<String, Object> policy) {
        return new Actor(String.valueOf(policy.get("updated_by")), "Materialization scheduler",
            String.valueOf(policy.get("organization_id")), String.valueOf(policy.get("tenant_id")));
    }

    private MaterializationRun executeClaimed(String planId, Actor actor, String triggerKind) {
        String token = "urn:materialization-lock:" + UUID.randomUUID();
        Instant now = Instant.now();
        int claimed = jdbc.update(
            "UPDATE materialization_run_policies SET lock_recovery_count=lock_recovery_count+CASE WHEN lock_token IS NULL THEN 0 ELSE 1 END,lock_token=?,locked_until=?,lock_heartbeat_at=? WHERE plan_id=? AND status='ACTIVE' AND (locked_until IS NULL OR locked_until < ?)",
            token, offset(now.plus(lockLease)), offset(now), planId, offset(now));
        if (claimed != 1) throw new AccessDeniedException(409, "Materialization plan is already running or paused");
        RunPolicy policy = null;
        ScheduledFuture<?> heartbeat = null;
        try {
            policy = requiredPolicy(planId);
            heartbeat = leaseScheduler.scheduleAtFixedRate(
                () -> renewLock(planId, token), lockHeartbeat.toMillis(), lockHeartbeat.toMillis(), TimeUnit.MILLISECONDS
            );
            if ("SCHEDULED".equals(triggerKind)) {
                requireActiveScheduledOperator(planId, actor);
            }
            String resumedFrom = policy.checkpoint().get("runId") == null ? null : String.valueOf(policy.checkpoint().get("runId"));
            ProductionExecutionProfile profile = new ProductionExecutionProfile(triggerKind, policy.incrementalMode(),
                policy.cursorStrategy(), policy.deletionPolicy(), policy.watermarkSelector(),
                policy.lastSuccessfulWatermark(), policy.watermarkParameter(), policy.paginationMode(), policy.pageParameter(), policy.pageSizeParameter(),
                policy.pageSize(), policy.maxPages(), policy.batchSize(), policy.rateLimitPerMinute(), policy.executionTimeoutSeconds(), policy.checkpoint(), resumedFrom);
            MaterializationRun run = materializations.executeProduction(planId, profile, actor);
            recordRunEvidence(run, policy, triggerKind);
            if (!Set.of("FAILED", "UNCHANGED").contains(run.status())) {
                GraphStoreModels.GraphStoreSync graphSync = graphStores.synchronizeIfConfigured(run.id(), actor);
                if (graphSync != null && "FAILED".equals(graphSync.status())) alert(planId, run.id(), "GRAPH_STORE_SYNC", "CRITICAL",
                    "External graph store sync failed", graphSync.errorCategory() + ": " + graphSync.errorSummary());
            }
            completePolicy(policy, run, token);
            return run;
        } catch (RuntimeException error) {
            if (policy != null) {
                PlanMetadata planMeta = loadPlanMetadataInternal(planId);
                Failure failure = classify(error);
                String failureRunId = recordFailedRun(planMeta, policy, triggerKind, actor, error, failure);
                failPolicy(planId, policy, failureRunId, safe(error), triggerKind, failure, token);
            }
            throw error;
        } finally {
            if (heartbeat != null) heartbeat.cancel(false);
            jdbc.update("UPDATE materialization_run_policies SET lock_token=NULL,locked_until=NULL,lock_heartbeat_at=NULL WHERE plan_id=? AND lock_token=?", planId, token);
        }
    }

    private void requireActiveScheduledOperator(String planId, Actor actor) {
        MaterializationPlan plan = materializations.plan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.OPERATOR);
        Boolean userExists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM identity_users WHERE id = ?)", Boolean.class, actor.id());
        if (Boolean.TRUE.equals(userExists)) {
            Boolean activeIdentity = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM identity_users u " +
                "JOIN identity_organization_memberships m ON m.user_id = u.id AND m.organization_id = ? " +
                "JOIN identity_organizations o ON o.id = m.organization_id AND o.tenant_id = ? " +
                "JOIN identity_tenants t ON t.id = o.tenant_id " +
                "WHERE u.id = ? AND u.status = 'ACTIVE' AND m.status = 'ACTIVE' AND o.status = 'ACTIVE' AND t.status = 'ACTIVE')",
                Boolean.class, actor.organizationId(), actor.tenantId(), actor.id()
            );
            if (!Boolean.TRUE.equals(activeIdentity)) {
                throw new AccessDeniedException(403, "Scheduled materialization operator account or organization membership is no longer active");
            }
        }
    }

    private void renewLock(String planId, String token) {
        try {
            Instant now = Instant.now();
            jdbc.update("UPDATE materialization_run_policies SET locked_until=?,lock_heartbeat_at=? WHERE plan_id=? AND lock_token=?",
                offset(now.plus(lockLease)), offset(now), planId, token);
        } catch (RuntimeException error) {
            LOG.warn("Materialization lease heartbeat renewal failed for plan {}: {}", planId, safe(error));
        }
    }

    void recordManualPolicyRunOutcome(String planId, String lockToken, MaterializationRun run) {
        if (lockToken == null || run == null) return;
        RunPolicy policy = jdbc.query(policySelect() + " WHERE mp.plan_id=?", this::mapPolicy, planId)
            .stream().findFirst().orElse(null);
        if (policy == null) return;
        recordRunEvidence(run, policy, "MANUAL");
        int failures = "FAILED".equals(run.status()) ? policy.consecutiveFailures() + 1 : 0;
        int updated = jdbc.update(
            "UPDATE materialization_run_policies SET consecutive_failures=?, updated_at=? WHERE plan_id=? AND lock_token=?",
            failures, offset(Instant.now()), planId, lockToken
        );
        if (updated > 0 && failures >= policy.failureStreakThreshold()) {
            alert(policy.planId(), run.id(), "FAILURE_STREAK", "CRITICAL",
                "Consecutive run failures", failures + " consecutive failures reached the alert threshold");
        }
    }

    void recordManualPolicyRunFailure(String planId, String lockToken, Actor actor, RuntimeException error) {
        if (lockToken == null || error == null) return;
        RunPolicy policy = jdbc.query(policySelect() + " WHERE mp.plan_id=?", this::mapPolicy, planId)
            .stream().findFirst().orElse(null);
        if (policy == null) return;
        PlanMetadata planMeta = loadPlanMetadataInternal(planId);
        Failure failure = classify(error);
        String failureRunId = recordFailedRun(planMeta, policy, "MANUAL", actor, error, failure);
        int failures = policy.consecutiveFailures() + 1;
        int updated = jdbc.update(
            "UPDATE materialization_run_policies SET consecutive_failures=?, updated_at=? WHERE plan_id=? AND lock_token=?",
            failures, offset(Instant.now()), planId, lockToken
        );
        if (updated > 0 && failures >= policy.failureStreakThreshold()) {
            alert(planId, failureRunId, "EXECUTION_FAILURE", "CRITICAL", "Materialization run failed", safe(error));
        }
    }

    private void recordRunEvidence(MaterializationRun run, RunPolicy policy, String triggerKind) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("processed", run.processedCount()); metrics.put("accepted", run.acceptedCount());
        metrics.put("quarantined", run.quarantinedCount()); metrics.put("durationMs", run.durationMs());
        jdbc.update("INSERT INTO materialization_run_logs (id,run_id,plan_id,stage,level,event_code,message,metrics_json,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            "urn:materialization-log:" + UUID.randomUUID(), run.id(), run.planId(), "COMPLETE",
            Set.of("FAILED").contains(run.status()) ? "ERROR" : run.quarantinedCount() > 0 ? "WARN" : "INFO",
            "MATERIALIZATION_RUN_COMPLETED", "Run completed; source values and credentials are excluded", json(metrics), offset(Instant.now()));
        double quarantineRate = run.processedCount() == 0 ? 0 : (double) run.quarantinedCount() / run.processedCount();
        if (quarantineRate > policy.quarantineRateThreshold()) {
            alert(run.planId(), run.id(), "QUARANTINE_RATE", "WARNING", "Quarantine rate exceeded threshold",
                "Quarantine rate " + round(quarantineRate) + " exceeded policy threshold " + round(policy.quarantineRateThreshold()));
        }
    }

    private void completePolicy(RunPolicy policy, MaterializationRun run, String lockToken) {
        Instant next = "INTERVAL".equals(policy.scheduleKind()) ? Instant.now().plus(Duration.ofMinutes(policy.intervalMinutes())) : null;
        int failures = "FAILED".equals(run.status()) ? policy.consecutiveFailures() + 1 : 0;
        Map<String,Object> checkpoint = new LinkedHashMap<>(run.checkpoint());
        if (!checkpoint.isEmpty()) checkpoint.put("runId", run.id());
        String nextWatermark = ("FAILED".equals(run.status()) || text(run.watermarkAfter()).isBlank())
            ? policy.lastSuccessfulWatermark()
            : run.watermarkAfter();
        int updated;
        if (next == null) {
            updated = jdbc.update("UPDATE materialization_run_policies SET next_run_at=NULL, consecutive_failures=?, last_successful_watermark=?, checkpoint_json=?, updated_at=? WHERE plan_id=? AND lock_token=?",
                failures, blank(nextWatermark), json(checkpoint), offset(Instant.now()), policy.planId(), lockToken);
        } else {
            updated = jdbc.update("UPDATE materialization_run_policies SET next_run_at=CASE WHEN status='PAUSED' THEN NULL ELSE ? END, consecutive_failures=?, last_successful_watermark=?, checkpoint_json=?, updated_at=? WHERE plan_id=? AND lock_token=?",
                offset(next), failures, blank(nextWatermark), json(checkpoint), offset(Instant.now()), policy.planId(), lockToken);
        }
        if (updated > 0 && failures >= policy.failureStreakThreshold()) alert(policy.planId(), run.id(), "FAILURE_STREAK", "CRITICAL",
            "Consecutive run failures", failures + " consecutive failures reached the alert threshold");
    }

    private void failPolicy(String planId, RunPolicy policy, String runId, String message, String triggerKind, Failure failure, String lockToken) {
        int failures = policy.consecutiveFailures() + 1;
        boolean autoPause = "SCHEDULED".equals(triggerKind)
            && "AUTHORIZATION".equals(failure.category())
            && failures >= policy.failureStreakThreshold();
        Instant next = (!autoPause && "INTERVAL".equals(policy.scheduleKind()))
            ? Instant.now().plus(Duration.ofMinutes(policy.intervalMinutes()))
            : null;
        int updated;
        if (autoPause) {
            updated = jdbc.update("UPDATE materialization_run_policies SET status='PAUSED', consecutive_failures=?, next_run_at=NULL, updated_at=? WHERE plan_id=? AND lock_token=?",
                failures, offset(Instant.now()), planId, lockToken);
        } else if (next == null) {
            updated = jdbc.update("UPDATE materialization_run_policies SET consecutive_failures=?, next_run_at=NULL, updated_at=? WHERE plan_id=? AND lock_token=?",
                failures, offset(Instant.now()), planId, lockToken);
        } else {
            updated = jdbc.update("UPDATE materialization_run_policies SET consecutive_failures=?, next_run_at=CASE WHEN status='PAUSED' THEN NULL ELSE ? END, updated_at=? WHERE plan_id=? AND lock_token=?",
                failures, offset(next), offset(Instant.now()), planId, lockToken);
        }
        if (updated > 0 && failures >= policy.failureStreakThreshold()) {
            alert(planId, runId, "EXECUTION_FAILURE", "CRITICAL", "Materialization run failed", message);
        }
    }

    private PlanMetadata loadPlanMetadataInternal(String planId) {
        return jdbc.query(
            "SELECT id, solution_id, resource_id, discovery_id, project_id, ontology_revision, mapping_revision " +
            "FROM materialization_plans WHERE id = ?",
            (rs, row) -> new PlanMetadata(
                rs.getString("id"),
                rs.getString("solution_id"),
                rs.getString("resource_id"),
                rs.getString("discovery_id"),
                rs.getString("project_id"),
                rs.getString("ontology_revision"),
                rs.getString("mapping_revision")
            ),
            planId
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Materialization plan not found"));
    }

    private String recordFailedRun(PlanMetadata plan, RunPolicy policy, String triggerKind, Actor actor, RuntimeException error, Failure failure) {
        Instant now=Instant.now(); String id="urn:materialization-run:"+UUID.randomUUID(); String message=safe(error);
        List<Map<String,Object>> stages=List.of(Map.of("name","Production Execution","status","FAILED","detail",message,"durationMs",1));
        jdbc.update("INSERT INTO materialization_runs (id,plan_id,solution_id,resource_id,discovery_id,project_id,ontology_revision,mapping_revision,source_batch_sha256,status,processed_count,accepted_count,quarantined_count,statement_count,reused_count,duration_ms,stages_json,error_summary,retry_of_run_id,executed_by,executed_at,completed_at,trigger_kind,checkpoint_json,watermark_before,watermark_after,page_count,batch_count,resumed_from_run_id,error_category,retryable) VALUES (?,?,?,?,?,?,?,?,?,'FAILED',0,0,0,0,0,1,?,?,?,?,?,?,?,?,?,?,0,0,?,?,?)",
            id,plan.id(),plan.solutionId(),plan.resourceId(),plan.discoveryId(),plan.projectId(),plan.ontologyRevision(),plan.mappingRevision(),fingerprint(id),
            json(stages),message,null,actor.id(),offset(now),offset(now),triggerKind,json(policy.checkpoint()),blank(policy.lastSuccessfulWatermark()),blank(policy.lastSuccessfulWatermark()),
            policy.checkpoint().get("runId")==null?null:String.valueOf(policy.checkpoint().get("runId")),failure.category(),failure.retryable());
        jdbc.update("INSERT INTO materialization_run_logs (id,run_id,plan_id,stage,level,event_code,message,metrics_json,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            "urn:materialization-log:"+UUID.randomUUID(),id,plan.id(),"FAILED","ERROR","MATERIALIZATION_RUN_FAILED",message,"{}",offset(now));
        audit.record(plan.projectId(),"materialization.run.failed",actor.id(),id,plan.ontologyRevision(),"Production materialization failed category="+failure.category()+", retryable="+failure.retryable());
        return id;
    }

    private static Failure classify(Throwable error){
        if (error instanceof AccessDeniedException denied && (denied.status() == 401 || denied.status() == 403)) {
            return new Failure("AUTHORIZATION", false);
        }
        String value=safe(error).toLowerCase();
        if(value.contains("revision")||value.contains("mapping")||value.contains("discovery"))return new Failure("VERSION_DRIFT",false);
        if(value.contains("401")||value.contains("403")||value.contains("credential")||value.contains("auth"))return new Failure("AUTHORIZATION",false);
        if(value.contains("timeout")||value.contains("timed out")||value.contains("connect")||value.contains("interrupted")||value.contains("http 5"))return new Failure("SOURCE_TRANSIENT",true);
        return new Failure("SOURCE_REJECTED",false);
    }

    public List<RunLog> logs(String runId, Actor actor) {
        MaterializationRun run = materializations.run(runId, actor);
        access.requireMember(run.projectId(), actor);
        return jdbc.query("SELECT id,run_id,plan_id,stage,level,event_code,message,metrics_json,created_at FROM materialization_run_logs WHERE run_id=? ORDER BY created_at,id",
            this::mapLog, runId);
    }

    public List<MaterializationAlert> alerts(String solutionId, String status, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        String normalized = text(status).isBlank() ? "" : allowed(status, Set.of("OPEN", "ACKNOWLEDGED"), "alert status");
        return jdbc.query("SELECT a.id,a.plan_id,a.run_id,a.alert_type,a.severity,a.status,a.title,a.detail,a.created_at,a.acknowledged_by,a.acknowledged_at " +
            "FROM materialization_alerts a JOIN materialization_plans p ON p.id=a.plan_id WHERE p.solution_id=? AND (? = '' OR a.status = ?) ORDER BY a.created_at DESC,a.id",
            this::mapAlert, solutionId, normalized, normalized);
    }

    @Transactional
    public MaterializationAlert acknowledge(String alertId, Actor actor) {
        List<MaterializationAlert> found = jdbc.query("SELECT id,plan_id,run_id,alert_type,severity,status,title,detail,created_at,acknowledged_by,acknowledged_at FROM materialization_alerts WHERE id=?",
            this::mapAlert, alertId);
        if (found.isEmpty()) throw new AccessDeniedException(404, "Materialization alert not found");
        MaterializationPlan plan = materializations.plan(found.getFirst().planId(), actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.OPERATOR);
        jdbc.update("UPDATE materialization_alerts SET status='ACKNOWLEDGED',acknowledged_by=?,acknowledged_at=? WHERE id=?",
            actor.id(), offset(Instant.now()), alertId);
        return jdbc.query("SELECT id,plan_id,run_id,alert_type,severity,status,title,detail,created_at,acknowledged_by,acknowledged_at FROM materialization_alerts WHERE id=?",
            this::mapAlert, alertId).getFirst();
    }

    public OperationsMetrics metrics(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT status,processed_count,accepted_count,quarantined_count,statement_count,duration_ms FROM materialization_runs WHERE solution_id=?", solutionId);
        int runs = rows.size(); int success = 0; int failed = 0; int rolledBack = 0; long processed = 0; long accepted = 0; long quarantined = 0; long statements = 0;
        List<Long> durations = new ArrayList<>();
        for (Map<String,Object> row : rows) {
            String status = String.valueOf(row.get("status"));
            if (Set.of("SUCCEEDED","PARTIAL","UNCHANGED").contains(status)) success++;
            if ("FAILED".equals(status)) failed++;
            if ("ROLLED_BACK".equals(status)) rolledBack++;
            processed += number(row.get("processed_count")); accepted += number(row.get("accepted_count")); quarantined += number(row.get("quarantined_count"));
            statements += number(row.get("statement_count")); durations.add(number(row.get("duration_ms")));
        }
        durations.sort(Long::compareTo); long p95 = durations.isEmpty() ? 0 : durations.get(Math.min(durations.size()-1, (int)Math.ceil(durations.size()*0.95)-1));
        Integer alerts = jdbc.queryForObject("SELECT COUNT(*) FROM materialization_alerts a JOIN materialization_plans p ON p.id=a.plan_id WHERE p.solution_id=? AND a.status='OPEN'", Integer.class, solutionId);
        List<PlanHealth> health = jdbc.query("SELECT p.id,p.name,COALESCE(mp.status,'UNCONFIGURED') policy_status,mp.next_run_at,mp.consecutive_failures,mp.last_successful_watermark," +
            "(SELECT MAX(r.executed_at) FROM materialization_runs r WHERE r.plan_id=p.id) last_run_at," +
            "(SELECT r2.status FROM materialization_runs r2 WHERE r2.plan_id=p.id ORDER BY r2.executed_at DESC,r2.id DESC LIMIT 1) last_run_status " +
            "FROM materialization_plans p LEFT JOIN materialization_run_policies mp ON mp.plan_id=p.id WHERE p.solution_id=? ORDER BY p.name",
            (rs,n)->new PlanHealth(rs.getString("id"),rs.getString("name"),rs.getString("policy_status"),instant(rs,"next_run_at"),instant(rs,"last_run_at"),
                rs.getString("last_run_status"),rs.getInt("consecutive_failures"),rs.getString("last_successful_watermark")), solutionId);
        double seconds = rows.stream().mapToLong(row->number(row.get("duration_ms"))).sum()/1000.0;
        int nonRolledBack = Math.max(0, runs - rolledBack);
        double successRate = nonRolledBack == 0 ? 1.0 : (double) success / nonRolledBack;
        return new OperationsMetrics(solutionId,runs,success,failed,processed,accepted,quarantined,statements,
            successRate,processed==0?0:(double)quarantined/processed,seconds<=0?0:processed/seconds,p95,alerts==null?0:alerts,List.copyOf(health));
    }

    private void alert(String planId, String runId, String type, String severity, String title, String detail) {
        jdbc.update("INSERT INTO materialization_alerts (id,plan_id,run_id,alert_type,severity,status,title,detail,created_at) VALUES (?,?,?,?,?,'OPEN',?,?,?)",
            "urn:materialization-alert:"+UUID.randomUUID(),planId,runId,type,severity,title,detail,offset(Instant.now()));
        Map<String,Object> context=jdbc.queryForMap("SELECT p.project_id,p.name,mp.updated_by FROM materialization_plans p JOIN materialization_run_policies mp ON mp.plan_id=p.id WHERE p.id=?",planId);
        String projectId=String.valueOf(context.get("project_id"));
        String assigned=collaboration.firstMemberWithRole(projectId,ProjectRole.OPERATOR);
        String eventActor=String.valueOf(context.get("updated_by"));
        collaboration.upsertAutomated(projectId,"materialization-alert:"+planId+":"+type,title,detail,"MATERIALIZATION_RUN",runId,String.valueOf(context.get("name")),"/materializations?plan="+encoded(planId)+"&run="+encoded(runId),"CRITICAL".equals(severity)?"CRITICAL":"HIGH",assigned,eventActor);
    }

    private RunPolicy requiredPolicy(String planId) {
        return jdbc.query(policySelect()+" WHERE mp.plan_id=?",this::mapPolicy,planId).stream().findFirst()
            .orElseThrow(()->new AccessDeniedException(404,"Materialization run policy not found"));
    }

    private RunPolicy mapPolicy(ResultSet rs, int row) throws SQLException {
        return new RunPolicy(rs.getString("plan_id"),rs.getString("schedule_kind"),(Integer)rs.getObject("interval_minutes"),rs.getString("incremental_mode"),
            rs.getString("cursor_strategy"),rs.getString("deletion_policy"),
            rs.getString("watermark_selector"),rs.getString("watermark_parameter"),rs.getString("pagination_mode"),rs.getString("page_parameter"),
            rs.getString("page_size_parameter"),rs.getInt("page_size"),rs.getInt("max_pages"),rs.getInt("batch_size"),rs.getInt("rate_limit_per_minute"),
            rs.getInt("execution_timeout_seconds"),rs.getDouble("quarantine_rate_threshold"),rs.getInt("failure_streak_threshold"),rs.getString("status"),
            instant(rs,"next_run_at"),rs.getString("last_successful_watermark"),map(rs.getString("checkpoint_json")),rs.getInt("consecutive_failures"),
            rs.getString("lock_token")!=null,rs.getString("created_by"),instant(rs,"created_at"),rs.getString("updated_by"),instant(rs,"updated_at"));
    }

    private RunLog mapLog(ResultSet rs,int row)throws SQLException{return new RunLog(rs.getString("id"),rs.getString("run_id"),rs.getString("plan_id"),rs.getString("stage"),rs.getString("level"),rs.getString("event_code"),rs.getString("message"),map(rs.getString("metrics_json")),instant(rs,"created_at"));}
    private MaterializationAlert mapAlert(ResultSet rs,int row)throws SQLException{return new MaterializationAlert(rs.getString("id"),rs.getString("plan_id"),rs.getString("run_id"),rs.getString("alert_type"),rs.getString("severity"),rs.getString("status"),rs.getString("title"),rs.getString("detail"),instant(rs,"created_at"),rs.getString("acknowledged_by"),instant(rs,"acknowledged_at"));}
    private String policySelect(){return "SELECT mp.plan_id,mp.schedule_kind,mp.interval_minutes,mp.incremental_mode,mp.cursor_strategy,mp.deletion_policy,mp.watermark_selector,mp.watermark_parameter,mp.pagination_mode,mp.page_parameter,mp.page_size_parameter,mp.page_size,mp.max_pages,mp.batch_size,mp.rate_limit_per_minute,mp.execution_timeout_seconds,mp.quarantine_rate_threshold,mp.failure_streak_threshold,mp.status,mp.next_run_at,mp.last_successful_watermark,mp.checkpoint_json,mp.consecutive_failures,mp.lock_token,mp.created_by,mp.created_at,mp.updated_by,mp.updated_at FROM materialization_run_policies mp";}
    private Map<String,Object> map(String value){try{return json.readValue(value,new TypeReference<Map<String,Object>>(){});}catch(Exception e){LOG.warn("Failed to deserialize materialization JSON map: {}",e.getMessage());return Map.of();}}
    private String json(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    private static String allowed(String value,Set<String> allowed,String label){String normalized=text(value).toUpperCase();if(!allowed.contains(normalized))throw invalid("Unsupported "+label+": "+value);return normalized;}
    private static void range(int value,int min,int max,String label){if(value<min||value>max)throw invalid(label+" must be between "+min+" and "+max);}
    private static AccessDeniedException invalid(String message){return new AccessDeniedException(422,message);}
    private static String text(String value){return value==null?"":value.trim();}
    private static String blank(String value){String normalized=text(value);return normalized.isBlank()?null:normalized;}
    private static String encoded(String value){return java.net.URLEncoder.encode(value,java.nio.charset.StandardCharsets.UTF_8);}
    private static OffsetDateTime offset(Instant value){return value==null?null:value.atOffset(ZoneOffset.UTC);}
    private static Instant instant(ResultSet rs,String column)throws SQLException{OffsetDateTime value=rs.getObject(column,OffsetDateTime.class);return value==null?null:value.toInstant();}
    private static long number(Object value){return value instanceof Number number?number.longValue():0;}
    private static String safe(Throwable error){String message=error.getMessage();return message==null?error.getClass().getSimpleName():message.replaceAll("(?i)(password|token|secret|authorization)\\s*[:=]\\s*[^,;\\s]+","$1=[REDACTED]");}
    private static double round(double value){return Math.round(value*10_000.0)/10_000.0;}
    private static String fingerprint(String value){try{return"sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private record Failure(String category,boolean retryable){}
    private record PlanMetadata(String id, String solutionId, String resourceId, String discoveryId, String projectId, String ontologyRevision, String mappingRevision) {}
}
