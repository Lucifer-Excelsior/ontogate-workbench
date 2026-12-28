// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static io.ontogate.ontology.materialization.MaterializationModels.*;
import static io.ontogate.ontology.materialization.MaterializationSourceReader.*;
import static io.ontogate.ontology.solution.SolutionModels.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.jena.query.ARQ;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.QuerySolution;
import org.apache.jena.query.Syntax;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.sparql.expr.E_Regex;
import org.apache.jena.sparql.expr.Expr;
import org.apache.jena.sparql.expr.ExprAggregator;
import org.apache.jena.sparql.expr.ExprFunction;
import org.apache.jena.sparql.expr.ExprFunctionOp;
import org.apache.jena.sparql.syntax.Element;
import org.apache.jena.sparql.syntax.ElementAssign;
import org.apache.jena.sparql.syntax.ElementBind;
import org.apache.jena.sparql.syntax.ElementFilter;
import org.apache.jena.sparql.syntax.ElementService;
import org.apache.jena.sparql.syntax.ElementSubQuery;
import org.apache.jena.sparql.syntax.ElementVisitorBase;
import org.apache.jena.sparql.syntax.ElementWalker;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.connector.ConnectorHttpClient;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.project.IriSyntax;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.ConnectorSecretResolver;
import io.ontogate.ontology.solution.DatabaseConnectorService;
import io.ontogate.ontology.solution.ResourceDiscoveryService;
import io.ontogate.ontology.solution.SolutionService;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import io.ontogate.ontology.validation.ValidationService;

@Service
public class MaterializationService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MaterializationService.class);
    private static final Set<String> NULL_POLICIES = Set.of("SKIP_NULL", "QUARANTINE");
    private static final int MAXIMUM_PREVIEW_INSTANCES = 5;
    private static final int MAXIMUM_QUERY_ROWS = 100;
    private static final int MAXIMUM_PLAN_EXECUTION_LOCKS = 2048;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SolutionService solutions;
    private final ResourceDiscoveryService discoveries;
    private final ProjectService projects;
    private final ProjectAccessService access;
    private final AuditService audit;
    private final ValidationService validation;
    private final ABoxTimelineService timeline;
    private final ObjectProvider<GraphStoreService> graphStores;
    private final ObjectProvider<ProductionMaterializationService> productionMaterializations;
    private final ScheduledExecutorService leaseScheduler;
    private final Duration lockLease;
    private final Duration lockHeartbeat;
    private final TransactionTemplate writeTransaction;
    private final MaterializationSourceReader sourceReader;
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> planExecutionLocks =
        new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    public MaterializationService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        SolutionService solutions,
        ResourceDiscoveryService discoveries,
        DatabaseConnectorService databaseConnectors,
        DataSourceService dataSources,
        ConnectorSecretResolver secretResolver,
        ProjectService projects,
        ProjectAccessService access,
        AuditService audit,
        ConnectorHttpClient connectorHttp,
        ValidationService validation,
        ABoxTimelineService timeline,
        ObjectProvider<GraphStoreService> graphStores,
        ObjectProvider<ProductionMaterializationService> productionMaterializations,
        @Qualifier("materializationLeaseExecutor") ScheduledExecutorService leaseScheduler,
        PlatformTransactionManager transactionManager,
        @Value("${ontology.platform.connectors.allow-private-network:false}") boolean allowPrivateNetwork,
        @Value("${ontology.platform.materialization.maximum-response-bytes:2097152}") int maximumResponseBytes,
        @Value("${ontology.platform.materialization.lock-lease-seconds:120}") long lockLeaseSeconds,
        @Value("${ontology.platform.materialization.lock-heartbeat-seconds:30}") long lockHeartbeatSeconds
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.solutions = solutions;
        this.discoveries = discoveries;
        this.projects = projects;
        this.access = access;
        this.audit = audit;
        this.validation = validation;
        this.timeline = timeline;
        this.graphStores = graphStores;
        this.productionMaterializations = productionMaterializations;
        this.leaseScheduler = leaseScheduler;
        this.lockLease = Duration.ofSeconds(Math.max(30, lockLeaseSeconds));
        this.lockHeartbeat = Duration.ofSeconds(Math.max(5, Math.min(lockHeartbeatSeconds, Math.max(5, lockLeaseSeconds / 2))));
        this.writeTransaction = new TransactionTemplate(transactionManager);
        this.sourceReader = new MaterializationSourceReader(
            jdbc, json, databaseConnectors, dataSources, secretResolver, connectorHttp, allowPrivateNetwork, maximumResponseBytes
        );
    }

    public MaterializationService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        SolutionService solutions,
        ResourceDiscoveryService discoveries,
        DatabaseConnectorService databaseConnectors,
        DataSourceService dataSources,
        ConnectorSecretResolver secretResolver,
        ProjectService projects,
        ProjectAccessService access,
        AuditService audit,
        ConnectorHttpClient connectorHttp,
        ValidationService validation,
        ABoxTimelineService timeline,
        ObjectProvider<GraphStoreService> graphStores,
        PlatformTransactionManager transactionManager,
        boolean allowPrivateNetwork,
        int maximumResponseBytes
    ) {
        this(
            jdbc, json, solutions, discoveries, databaseConnectors, dataSources, secretResolver,
            projects, access, audit, connectorHttp, validation, timeline, graphStores, null, null,
            transactionManager, allowPrivateNetwork, maximumResponseBytes, 120L, 30L
        );
    }

    public MaterializationService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        SolutionService solutions,
        ResourceDiscoveryService discoveries,
        DatabaseConnectorService databaseConnectors,
        DataSourceService dataSources,
        ConnectorSecretResolver secretResolver,
        ProjectService projects,
        ProjectAccessService access,
        AuditService audit,
        ConnectorHttpClient connectorHttp,
        PlatformTransactionManager transactionManager,
        boolean allowPrivateNetwork,
        int maximumResponseBytes
    ) {
        this(
            jdbc, json, solutions, discoveries, databaseConnectors, dataSources, secretResolver,
            projects, access, audit, connectorHttp, null, null, null, null, null, transactionManager,
            allowPrivateNetwork, maximumResponseBytes, 120L, 30L
        );
    }

    @Transactional
    public MaterializationPlan createPlan(
        String solutionId,
        String name,
        String resourceId,
        String discoveryId,
        String sourceScope,
        String recordClassIri,
        String identitySelector,
        List<String> identitySelectors,
        String entityIriPrefix,
        int rowLimit,
        String nullPolicy,
        String supersedesPlanId,
        Actor actor
    ) {
        SolutionResource resource = solutions.writableResource(solutionId, resourceId, actor);
        require("MOCK".equals(resource.connectionMode())
            || ("READ_ONLY".equals(resource.connectionMode()) && Set.of("API", "DATABASE").contains(resource.resourceType())),
            "Materialization plans require a READ_ONLY API/DATABASE or MOCK resource");
        ResourceDiscovery discovery = discoveries.get(discoveryId, actor);
        require(discovery.solutionId().equals(solutionId) && discovery.resourceId().equals(resourceId),
            "Discovery snapshot does not belong to the selected resource");
        DiscoveredOperation operation = operation(discovery, sourceScope);
        require("MOCK".equals(resource.connectionMode()) || "DATABASE".equals(resource.resourceType()) || "GET".equalsIgnoreCase(operation.method()),
            "API materialization currently supports GET operations only");
        Set<String> fields = operation.responseFields().stream().map(DiscoveredField::selector)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<String> identities = normalizeIdentitySelectors(identitySelector, identitySelectors);
        require(identities.stream().allMatch(fields::contains), "Every identity selector must exist in the selected source scope");
        Map<String, String> viewerMasks = sourceReader.activeViewerMasksForDatabaseResource(resource);
        if (!viewerMasks.isEmpty()) {
            for (String sel : identities) {
                require(!viewerMasks.containsKey(localSelectorName(sel).toLowerCase(Locale.ROOT)),
                    "Masked column cannot be used as a materialization identity selector");
            }
        }

        Solution solution = solutions.memberSolution(solutionId, actor);
        ProjectState project = projects.lockAndGet(solution.ontologyProjectId());
        access.requireRole(project.id(), actor, ProjectRole.MODELER);
        String classIri = absolute(recordClassIri, "Record class IRI");
        require(project.ontology().contains(project.ontology().createResource(classIri), RDF.type, OWL2.Class),
            "Record class must identify an OWL Class in the current project revision");
        String prefix = absolute(entityIriPrefix, "Entity IRI prefix");
        int limit = rowLimit == 0 ? 100 : rowLimit;
        require(limit >= 1 && limit <= 500, "Row limit must be between 1 and 500");
        String policy = text(nullPolicy).isBlank() ? "SKIP_NULL" : text(nullPolicy).toUpperCase(Locale.ROOT);
        require(NULL_POLICIES.contains(policy), "Null policy must be SKIP_NULL or QUARANTINE");

        if (supersedesPlanId != null && !supersedesPlanId.isBlank()) {
            MaterializationPlan previous = requiredPlan(supersedesPlanId, actor);
            require(previous.solutionId().equals(solutionId), "Superseded plan belongs to another solution");
        }
        List<SemanticMapping> mappings = mappings(solutionId, resourceId, fields, actor);
        validateMappingDomains(project, mappings, classIri);
        String mappingJson = json(mappings);
        String mappingRevision = fingerprint(mappingJson);
        Instant now = Instant.now();
        String id = "urn:materialization-plan:" + UUID.randomUUID();
        try {
            jdbc.update(
                "INSERT INTO materialization_plans (id, solution_id, resource_id, discovery_id, project_id, name, source_scope, record_class_iri, " +
                "identity_selector, identity_selectors_json, entity_iri_prefix, row_limit, null_policy, ontology_revision, mapping_revision, mapping_count, mapping_snapshot_json, status, " +
                "created_by, created_at, supersedes_plan_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, solutionId, resourceId, discoveryId, project.id(), required(name, "Plan name"), operationKey(operation), classIri,
                identities.getFirst(), json(identities), prefix, limit, policy, project.revision(), mappingRevision, mappings.size(), mappingJson, "ACTIVE", actor.id(), offset(now),
                blankToNull(supersedesPlanId)
            );
        } catch (DuplicateKeyException error) {
            throw new AccessDeniedException(409, "A materialization plan with this name already exists in the solution");
        }
        if (supersedesPlanId != null && !supersedesPlanId.isBlank()) {
            jdbc.update("UPDATE materialization_plans SET status = 'SUPERSEDED' WHERE id = ?", supersedesPlanId);
        }
        audit.record(project.id(), "materialization.plan.created", actor.id(), id, project.revision(),
            "Created immutable materialization plan with " + mappings.size() + " mappings at " + mappingRevision);
        return requiredPlan(id, actor);
    }

    public List<MaterializationPlan> plans(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(planSelect() + " WHERE p.solution_id = ? ORDER BY p.created_at DESC, p.id", this::mapPlan, solutionId);
    }

    public MaterializationPlan plan(String planId, Actor actor) {
        return requiredPlan(planId, actor);
    }

    public void validateSourceSelector(String planId, String selector, Actor actor) {
        MaterializationPlan plan = requiredPlan(planId, actor);
        ResourceDiscovery discovery = discoveries.get(plan.discoveryId(), actor);
        Set<String> fields = operation(discovery, plan.sourceScope()).responseFields().stream().map(DiscoveredField::selector).collect(java.util.stream.Collectors.toSet());
        require(fields.contains(text(selector)), "Source selector does not belong to the plan's immutable discovery scope");
    }

    public MaterializationPreview preview(String planId, Actor actor) {
        MaterializationPlan plan = requiredPlan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.MODELER, ProjectRole.OPERATOR);
        PreparedBatch prepared = prepare(plan, ProductionExecutionProfile.manual(plan.rowLimit()), "urn:materialization-run:preview", actor);
        return new MaterializationPreview(
            plan.id(), plan.ontologyRevision(), plan.mappingRevision(), prepared.sourceFingerprint(), prepared.processedCount(),
            prepared.accepted().size(), prepared.quarantine().size(), prepared.statementCount() + prepared.accepted().size(), prepared.reusedCount(), prepared.truncated(),
            prepared.stages(), prepared.accepted().stream().limit(MAXIMUM_PREVIEW_INSTANCES).map(PreparedRecord::preview).toList(),
            prepared.quarantine().stream().limit(MAXIMUM_PREVIEW_INSTANCES).toList()
        );
    }

    public MaterializationRun execute(String planId, Actor actor) {
        MaterializationPlan plan = requiredPlan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.MODELER, ProjectRole.OPERATOR);
        java.util.concurrent.locks.ReentrantLock lock = acquirePlanExecutionLock(planId);
        MaterializationRun run;
        try {
            PolicyLease policyLease = acquireConfiguredPolicyLease(plan, null);
            ScheduledFuture<?> heartbeat = null;
            try {
                heartbeat = startManualPolicyHeartbeat(plan.id(), policyLease.lockToken());
                run = execute(planId, null, policyLease.profile(), policyLease.lockToken(), actor);
                advancePolicyWatermarkAfterManualRun(plan.id(), policyLease.lockToken(), run);
                recordManualPolicyRunOutcome(plan.id(), policyLease.lockToken(), run);
            } catch (RuntimeException ex) {
                recordManualPolicyRunFailureSafely(plan.id(), policyLease.lockToken(), actor, ex);
                throw ex;
            } finally {
                if (heartbeat != null) heartbeat.cancel(false);
                releaseConfiguredPolicyLease(plan.id(), policyLease.lockToken());
            }
        } finally {
            lock.unlock();
        }
        return syncExternalGraphStoreIfMutated(run, actor);
    }

    public MaterializationRun executeProduction(String planId, ProductionExecutionProfile profile, Actor actor) {
        require(profile != null, "Production execution profile is required");
        String expectedLockToken = snapshotActivePolicyLockToken(planId, "SCHEDULED".equalsIgnoreCase(profile.triggerKind()));
        return execute(planId, null, profile, expectedLockToken, actor);
    }

    public MaterializationRun retry(String runId, Actor actor) {
        MaterializationRun failed = requiredRun(runId, actor);
        require(Set.of("FAILED", "PARTIAL").contains(failed.status()), "Only FAILED or PARTIAL runs can be retried");
        MaterializationPlan plan = requiredPlan(failed.planId(), actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.MODELER, ProjectRole.OPERATOR);
        java.util.concurrent.locks.ReentrantLock lock = acquirePlanExecutionLock(failed.planId());
        MaterializationRun run;
        try {
            PolicyLease policyLease = acquireConfiguredPolicyLease(plan, failed.id());
            ScheduledFuture<?> heartbeat = null;
            try {
                heartbeat = startManualPolicyHeartbeat(plan.id(), policyLease.lockToken());
                run = execute(failed.planId(), failed.id(), policyLease.profile(), policyLease.lockToken(), actor);
                advancePolicyWatermarkAfterManualRun(plan.id(), policyLease.lockToken(), run);
                recordManualPolicyRunOutcome(plan.id(), policyLease.lockToken(), run);
            } catch (RuntimeException ex) {
                recordManualPolicyRunFailureSafely(plan.id(), policyLease.lockToken(), actor, ex);
                throw ex;
            } finally {
                if (heartbeat != null) heartbeat.cancel(false);
                releaseConfiguredPolicyLease(plan.id(), policyLease.lockToken());
            }
        } finally {
            lock.unlock();
        }
        return syncExternalGraphStoreIfMutated(run, actor);
    }

    private ScheduledFuture<?> startManualPolicyHeartbeat(String planId, String lockToken) {
        if (lockToken == null || leaseScheduler == null) return null;
        return leaseScheduler.scheduleAtFixedRate(
            () -> renewManualPolicyLease(planId, lockToken),
            lockHeartbeat.toMillis(),
            lockHeartbeat.toMillis(),
            TimeUnit.MILLISECONDS
        );
    }

    private void renewManualPolicyLease(String planId, String lockToken) {
        try {
            Instant now = Instant.now();
            jdbc.update(
                "UPDATE materialization_run_policies SET locked_until = ?, lock_heartbeat_at = ? WHERE plan_id = ? AND lock_token = ?",
                offset(now.plus(lockLease)), offset(now), planId, lockToken
            );
        } catch (RuntimeException error) {
            LOG.warn("Manual materialization lease heartbeat renewal failed for plan {}: {}", planId, safe(error));
        }
    }

    private void recordManualPolicyRunOutcome(String planId, String lockToken, MaterializationRun run) {
        if (lockToken == null || run == null || productionMaterializations == null) return;
        ProductionMaterializationService prod = productionMaterializations.getIfAvailable();
        if (prod != null) {
            prod.recordManualPolicyRunOutcome(planId, lockToken, run);
        }
    }

    private void recordManualPolicyRunFailureSafely(String planId, String lockToken, Actor actor, RuntimeException failure) {
        if (lockToken == null || failure == null) return;
        try {
            ProductionMaterializationService prod = productionMaterializations == null ? null : productionMaterializations.getIfAvailable();
            if (prod != null) {
                prod.recordManualPolicyRunFailure(planId, lockToken, actor, failure);
            } else {
                jdbc.update(
                    "UPDATE materialization_run_policies SET consecutive_failures = consecutive_failures + 1, updated_at = ? WHERE plan_id = ? AND lock_token = ?",
                    offset(Instant.now()), planId, lockToken
                );
            }
        } catch (RuntimeException secondary) {
            failure.addSuppressed(secondary);
        }
    }

    private record PolicyLease(String lockToken, ProductionExecutionProfile profile) {}

    private PolicyLease acquireConfiguredPolicyLease(MaterializationPlan plan, String retryOfRunId) {
        List<Map<String, Object>> policies = jdbc.queryForList(
            "SELECT status FROM materialization_run_policies WHERE plan_id = ?",
            plan.id()
        );
        if (policies.isEmpty()) {
            return new PolicyLease(null, ProductionExecutionProfile.manual(plan.rowLimit()));
        }
        String initialStatus = text(policies.getFirst().get("status") == null ? "" : String.valueOf(policies.getFirst().get("status")));
        if ("PAUSED".equalsIgnoreCase(initialStatus)) {
            throw new AccessDeniedException(409, "Materialization run policy is PAUSED");
        }
        String lockToken = "urn:materialization-manual-lock:" + UUID.randomUUID();
        Instant now = Instant.now();
        int claimed = jdbc.update(
            "UPDATE materialization_run_policies " +
            "SET lock_recovery_count = lock_recovery_count + CASE WHEN lock_token IS NULL THEN 0 ELSE 1 END, " +
            "lock_token = ?, locked_until = ?, lock_heartbeat_at = ?, updated_at = ? " +
            "WHERE plan_id = ? AND status <> 'PAUSED' AND (lock_token IS NULL OR locked_until IS NULL OR locked_until < ?)",
            lockToken, offset(now.plus(lockLease)), offset(now), offset(now), plan.id(), offset(now)
        );
        if (claimed != 1) {
            List<String> currentStatuses = jdbc.queryForList(
                "SELECT status FROM materialization_run_policies WHERE plan_id = ?",
                String.class, plan.id()
            );
            if (!currentStatuses.isEmpty() && "PAUSED".equalsIgnoreCase(currentStatuses.getFirst())) {
                throw new AccessDeniedException(409, "Materialization run policy is PAUSED");
            }
            throw new AccessDeniedException(409, "Materialization plan is already running under an active policy lock");
        }
        try {
            Map<String, Object> row = jdbc.queryForList(
                "SELECT incremental_mode, cursor_strategy, deletion_policy, watermark_selector, last_successful_watermark, " +
                "watermark_parameter, pagination_mode, page_parameter, page_size_parameter, page_size, max_pages, batch_size, " +
                "rate_limit_per_minute, execution_timeout_seconds, checkpoint_json " +
                "FROM materialization_run_policies WHERE plan_id = ?",
                plan.id()
            ).getFirst();
            Map<String, Object> checkpoint = parsePolicyCheckpoint(row.get("checkpoint_json"));
            String resumedFrom = retryOfRunId != null
                ? retryOfRunId
                : (checkpoint.get("runId") == null ? null : String.valueOf(checkpoint.get("runId")));
            ProductionExecutionProfile profile = new ProductionExecutionProfile(
                "MANUAL",
                policyString(row.get("incremental_mode"), "FULL"),
                policyString(row.get("cursor_strategy"), "WATERMARK"),
                policyString(row.get("deletion_policy"), "SOFT_DELETE"),
                policyNullableString(row.get("watermark_selector")),
                policyNullableString(row.get("last_successful_watermark")),
                policyNullableString(row.get("watermark_parameter")),
                policyString(row.get("pagination_mode"), "SINGLE"),
                policyNullableString(row.get("page_parameter")),
                policyNullableString(row.get("page_size_parameter")),
                policyPositiveInt(row.get("page_size"), plan.rowLimit()),
                policyPositiveInt(row.get("max_pages"), 1),
                policyPositiveInt(row.get("batch_size"), plan.rowLimit()),
                policyPositiveInt(row.get("rate_limit_per_minute"), 60_000),
                policyPositiveInt(row.get("execution_timeout_seconds"), 300),
                checkpoint,
                resumedFrom
            );
            return new PolicyLease(lockToken, profile);
        } catch (RuntimeException error) {
            releaseConfiguredPolicyLease(plan.id(), lockToken);
            throw error;
        }
    }

    private void advancePolicyWatermarkAfterManualRun(String planId, String lockToken, MaterializationRun run) {
        if (lockToken == null || run == null || "FAILED".equals(run.status())) {
            return;
        }
        Map<String, Object> checkpoint = new LinkedHashMap<>(run.checkpoint() == null ? Map.of() : run.checkpoint());
        if (!checkpoint.isEmpty()) {
            checkpoint.put("runId", run.id());
        }
        String checkpointJson = json(checkpoint);
        String watermarkAfter = blankToNull(run.watermarkAfter());
        if (watermarkAfter != null) {
            jdbc.update(
                "UPDATE materialization_run_policies SET checkpoint_json = ?, last_successful_watermark = ?, updated_at = ? WHERE plan_id = ? AND lock_token = ?",
                checkpointJson, watermarkAfter, offset(Instant.now()), planId, lockToken
            );
        } else {
            jdbc.update(
                "UPDATE materialization_run_policies SET checkpoint_json = ?, updated_at = ? WHERE plan_id = ? AND lock_token = ?",
                checkpointJson, offset(Instant.now()), planId, lockToken
            );
        }
    }

    private void releaseConfiguredPolicyLease(String planId, String lockToken) {
        if (lockToken == null) return;
        jdbc.update(
            "UPDATE materialization_run_policies SET lock_token = NULL, locked_until = NULL, lock_heartbeat_at = NULL WHERE plan_id = ? AND lock_token = ?",
            planId, lockToken
        );
    }

    private Map<String, Object> parsePolicyCheckpoint(Object raw) {
        if (raw == null) return Map.of();
        String textValue = raw.toString().trim();
        if (textValue.isEmpty()) return Map.of();
        try {
            return json.readValue(textValue, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException error) {
            LOG.warn("Unable to parse materialization policy checkpoint JSON; defaulting to empty checkpoint: {}", error.getMessage());
            return Map.of();
        }
    }

    private String snapshotActivePolicyLockToken(String planId, boolean requireActiveLease) {
        record PolicyLeaseSnapshot(String token, Instant lockedUntil) {}
        List<PolicyLeaseSnapshot> rows = jdbc.query(
            "SELECT lock_token, locked_until FROM materialization_run_policies WHERE plan_id = ?",
            (rs, row) -> new PolicyLeaseSnapshot(rs.getString("lock_token"), instant(rs, "locked_until")),
            planId
        );
        if (rows.isEmpty()) {
            return null;
        }
        String token = blankToNull(rows.getFirst().token());
        Instant lockedUntil = rows.getFirst().lockedUntil();
        if (token == null || lockedUntil == null || !lockedUntil.isAfter(Instant.now())) {
            if (requireActiveLease) {
                throw new AccessDeniedException(409, "Materialization policy lease is missing or expired");
            }
            return null;
        }
        return token.trim();
    }

    private void verifyPolicyLeaseHeldForCommit(String planId, String expectedLockToken) {
        List<Boolean> leaseValid = jdbc.query(
            "SELECT lock_token, locked_until FROM materialization_run_policies WHERE plan_id = ? FOR UPDATE",
            (rs, row) -> {
                String currentToken = rs.getString("lock_token");
                Instant lockedUntil = instant(rs, "locked_until");
                return expectedLockToken.equals(currentToken)
                    && lockedUntil != null
                    && lockedUntil.isAfter(Instant.now());
            },
            planId
        );
        if (leaseValid.isEmpty() || !Boolean.TRUE.equals(leaseValid.getFirst())) {
            throw new AccessDeniedException(409, "Materialization policy lease expired or was reassigned before commit");
        }
    }

    private static String policyString(Object value, String fallback) {
        if (value == null) return fallback;
        String normalized = value.toString().trim();
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static String policyNullableString(Object value) {
        if (value == null) return null;
        String normalized = value.toString().trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private static int policyPositiveInt(Object value, int fallback) {
        if (value instanceof Number n && n.intValue() > 0) return n.intValue();
        try {
            int parsed = Integer.parseInt(value == null ? "" : value.toString().trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private java.util.concurrent.locks.ReentrantLock acquirePlanExecutionLock(String planId) {
        if (planExecutionLocks.size() > MAXIMUM_PLAN_EXECUTION_LOCKS) {
            for (String key : planExecutionLocks.keySet()) {
                if (key.equals(planId)) continue;
                planExecutionLocks.computeIfPresent(key, (k, existing) -> {
                    if (existing.tryLock()) {
                        try {
                            if (!existing.hasQueuedThreads()) {
                                return null;
                            }
                        } finally {
                            existing.unlock();
                        }
                    }
                    return existing;
                });
            }
        }
        while (true) {
            java.util.concurrent.locks.ReentrantLock lock =
                planExecutionLocks.computeIfAbsent(planId, k -> new java.util.concurrent.locks.ReentrantLock());
            lock.lock();
            if (planExecutionLocks.get(planId) == lock) {
                return lock;
            }
            lock.unlock();
        }
    }

    private MaterializationRun syncExternalGraphStoreIfMutated(MaterializationRun run, Actor actor) {
        if (run == null || Set.of("FAILED", "UNCHANGED").contains(run.status())) return run;
        return syncExternalGraphStore(run, actor, false);
    }

    private MaterializationRun syncExternalGraphStore(MaterializationRun run, Actor actor, boolean isRollback) {
        if (run == null || graphStores == null) return run;
        GraphStoreService svc = graphStores.getIfAvailable();
        if (svc == null) return run;
        String context = isRollback ? "rollback" : "manual run";
        String failureDetail = null;
        try {
            GraphStoreModels.GraphStoreSync sync = svc.synchronizeIfConfigured(run.id(), actor);
            if (sync != null && "FAILED".equals(sync.status())) {
                failureDetail = "Graph Store Sync failed after " + context + " (" + run.id() + "): "
                    + text(sync.errorCategory()) + ": " + text(sync.errorSummary());
                LOG.warn(failureDetail);
            }
        } catch (RuntimeException error) {
            failureDetail = "Graph Store Sync failed after " + context + " (" + run.id() + "): " + safe(error);
            LOG.warn(failureDetail, error);
        }
        if (failureDetail != null) {
            recordGraphStoreSyncWarning(run, actor, failureDetail);
            try {
                return requiredRun(run.id(), actor);
            } catch (RuntimeException ex) {
                LOG.debug("Unable to reload materialization run {} after graph store sync warning: {}", run.id(), ex.getMessage());
                return run;
            }
        }
        return run;
    }

    private void recordGraphStoreSyncWarning(MaterializationRun run, Actor actor, String detail) {
        try {
            audit.record(
                run.projectId(),
                "materialization.graph-store.sync.warning",
                actor.id(),
                run.id(),
                run.ontologyRevision(),
                detail
            );
        } catch (RuntimeException auditError) {
            LOG.warn("Unable to persist Graph Store Sync warning audit event for {}: {}", run.id(), safe(auditError));
        }
        try {
            List<MaterializationStage> updatedStages = new ArrayList<>(run.stages() == null ? List.of() : run.stages());
            updatedStages.add(new MaterializationStage("Graph Store Sync", "WARNING", detail, 0));
            jdbc.update(
                "UPDATE materialization_runs SET stages_json = ? WHERE id = ?",
                json(updatedStages), run.id()
            );
        } catch (RuntimeException stageError) {
            LOG.warn("Unable to append Graph Store Sync warning stage for {}: {}", run.id(), safe(stageError));
        }
    }

    private MaterializationRun execute(
        String planId,
        String retryOfRunId,
        ProductionExecutionProfile profile,
        String expectedLockToken,
        Actor actor
    ) {
        long started = System.nanoTime();
        MaterializationPlan plan = requiredPlan(planId, actor);
        access.requireRole(plan.projectId(), actor, ProjectRole.MODELER, ProjectRole.OPERATOR);
        solutions.memberResource(plan.solutionId(), plan.resourceId(), actor);
        String runId = "urn:materialization-run:" + UUID.randomUUID();
        // Perform external HTTP / JDBC source reads and OWL+SHACL batch validation outside any DB transaction
        PreparedBatch prepared = prepare(plan, profile, runId, actor);
        String sourceBatch = fingerprint(prepared.recordHashes().stream().sorted().reduce("", (left, right) -> left + "\n" + right));

        return writeTransaction.execute(txStatus -> {
            ProjectState lockedProject = projects.lockAndGet(plan.projectId());
            access.requireRole(plan.projectId(), actor, ProjectRole.MODELER, ProjectRole.OPERATOR);
            String currentPlanStatus = jdbc.query(
                "SELECT status FROM materialization_plans WHERE id = ? FOR UPDATE",
                (rs, n) -> rs.getString("status"), plan.id()
            ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Materialization plan not found"));
            require("ACTIVE".equals(currentPlanStatus), "Only ACTIVE materialization plans can run");
            if (expectedLockToken != null) {
                verifyPolicyLeaseHeldForCommit(plan.id(), expectedLockToken);
            }
            require(lockedProject.revision().equals(plan.ontologyRevision()),
                "Ontology revision changed while materialization was reading source records; create a new versioned plan");

            Model beforeMaterialized = timeline != null
                ? withMaterializedNamedIndividuals(lockedProject.ontology(), activeModelForRevision(plan.projectId(), plan.ontologyRevision()))
                : null;

            String deletionPolicy = profile.deletionPolicy() == null ? "SOFT_DELETE" : profile.deletionPolicy();
            boolean fullSnapshot = !"WATERMARK".equals(profile.incrementalMode()) && !prepared.truncated();
            Set<String> deletedSubjects = new LinkedHashSet<>();
            if (fullSnapshot && ("SOFT_DELETE".equals(deletionPolicy) || "TOMBSTONE".equals(deletionPolicy))) {
                List<String> previouslyLive = jdbc.query(
                    "SELECT DISTINCT ms.subject_iri FROM materialized_statements ms " +
                    "WHERE ms.plan_id = ? AND ms.active = TRUE AND ms.predicate_iri <> ? " +
                    "AND NOT EXISTS (SELECT 1 FROM materialized_statements t " +
                    "WHERE t.plan_id = ms.plan_id AND t.subject_iri = ms.subject_iri AND t.active = TRUE AND t.predicate_iri = ?)",
                    (rs, row) -> rs.getString("subject_iri"), plan.id(), TOMBSTONED_AT_IRI, TOMBSTONED_AT_IRI
                );
                for (String subj : previouslyLive) {
                    if (!prepared.seenCandidateSubjects().contains(subj)) {
                        deletedSubjects.add(subj);
                    }
                }
            }

            MaterializationRun existing = latestAppliedRun(plan.id(), actor);
            if (retryOfRunId == null && existing != null && existing.sourceBatchSha256().equals(sourceBatch)
                && !"ROLLED_BACK".equals(existing.status()) && deletedSubjects.isEmpty()) {
                return insertRun(runId, plan, sourceBatch, "UNCHANGED", prepared, prepared.accepted().size(), 0, retryOfRunId, profile, actor, started,
                    List.of(new MaterializationStage("Idempotency Check", "PASSED", "Source batch matches the latest successful run; ABox write skipped", elapsed(started))));
            }

            boolean hasDeletions = !deletedSubjects.isEmpty();
            String status = prepared.accepted().isEmpty()
                ? (hasDeletions && prepared.quarantine().isEmpty() ? "SUCCEEDED"
                    : (hasDeletions ? "PARTIAL"
                        : (prepared.processedCount() == 0 && prepared.quarantine().isEmpty() ? "UNCHANGED" : "FAILED")))
                : prepared.quarantine().isEmpty() ? "SUCCEEDED" : "PARTIAL";
            List<MaterializationStage> commitStages = new ArrayList<>();
            if (!prepared.accepted().isEmpty() || hasDeletions) {
                commitStages.add(new MaterializationStage("Atomic Batch", "PASSED", "Accepted records and deletion policy (" + deletionPolicy + ") updated the active ABox atomically", elapsed(started)));
            } else if ("UNCHANGED".equals(status)) {
                commitStages.add(new MaterializationStage("Atomic Batch", "SKIPPED", "Source returned zero records; existing ABox remains unchanged", elapsed(started)));
            } else {
                commitStages.add(new MaterializationStage("Atomic Batch", "SKIPPED", "No records passed validation; existing ABox remains unchanged", elapsed(started)));
            }
            int tombstoneStatementCount = ("TOMBSTONE".equals(deletionPolicy) && !deletedSubjects.isEmpty())
                ? deletedSubjects.size() * 2
                : 0;
            MaterializationRun run = insertRun(runId, plan, sourceBatch, status, prepared, 0, tombstoneStatementCount, retryOfRunId, profile, actor, started, commitStages);
            if (!prepared.accepted().isEmpty() || hasDeletions) {
                if ("WATERMARK".equals(profile.incrementalMode()) || "IGNORE".equals(deletionPolicy)) {
                    List<Object[]> deactivateArgs = prepared.accepted().stream()
                        .map(rec -> new Object[] { run.id(), plan.id(), rec.iri() })
                        .toList();
                    if (!deactivateArgs.isEmpty()) {
                        jdbc.batchUpdate(
                            "UPDATE materialized_statements SET active = FALSE, superseded_by_run_id = ? WHERE plan_id = ? AND subject_iri = ? AND active = TRUE",
                            deactivateArgs
                        );
                    }
                } else {
                    Set<String> subjectsToDeactivate = new LinkedHashSet<>(deletedSubjects);
                    prepared.accepted().forEach(rec -> subjectsToDeactivate.add(rec.iri()));
                    if ("SOFT_DELETE".equals(deletionPolicy) && prepared.quarantine().isEmpty() && fullSnapshot) {
                        jdbc.update("UPDATE materialized_statements SET active = FALSE, superseded_by_run_id = ? WHERE plan_id = ? AND active = TRUE",
                            run.id(), plan.id());
                    } else if (!subjectsToDeactivate.isEmpty()) {
                        List<Object[]> deactivateArgs = subjectsToDeactivate.stream()
                            .map(subj -> new Object[] { run.id(), plan.id(), subj })
                            .toList();
                        jdbc.batchUpdate(
                            "UPDATE materialized_statements SET active = FALSE, superseded_by_run_id = ? WHERE plan_id = ? AND subject_iri = ? AND active = TRUE",
                            deactivateArgs
                        );
                    }
                }
                var completedOffset = offset(run.completedAt());
                List<Object[]> statementArgs = new ArrayList<>();
                for (PreparedRecord record : prepared.accepted()) {
                    for (StoredStatement statement : record.statements()) {
                        statementArgs.add(new Object[] {
                            "urn:materialized-statement:" + UUID.randomUUID(), run.id(), plan.id(), plan.projectId(),
                            statement.subjectIri(), statement.predicateIri(), statement.objectValue(), statement.objectKind(),
                            statement.datatypeIri(), statement.language(), record.sourceRecordHash(), completedOffset
                        });
                    }
                    statementArgs.add(new Object[] {
                        "urn:materialized-statement:" + UUID.randomUUID(), run.id(), plan.id(), plan.projectId(),
                        record.iri(), PROV + "wasGeneratedBy", run.id(), "IRI", null, null, record.sourceRecordHash(), completedOffset
                    });
                }
                if ("TOMBSTONE".equals(deletionPolicy) && !deletedSubjects.isEmpty()) {
                    String tombstoneTimestamp = run.completedAt().toString();
                    for (String deletedSubj : deletedSubjects) {
                        String tombstoneHash = fingerprint("TOMBSTONE:" + deletedSubj + ":" + run.id());
                        statementArgs.add(new Object[] {
                            "urn:materialized-statement:" + UUID.randomUUID(), run.id(), plan.id(), plan.projectId(),
                            deletedSubj, TOMBSTONED_AT_IRI, tombstoneTimestamp, "LITERAL",
                            org.apache.jena.datatypes.xsd.XSDDatatype.XSDdateTimeStamp.getURI(), null, tombstoneHash, completedOffset
                        });
                        statementArgs.add(new Object[] {
                            "urn:materialized-statement:" + UUID.randomUUID(), run.id(), plan.id(), plan.projectId(),
                            deletedSubj, PROV + "wasGeneratedBy", run.id(), "IRI", null, null, tombstoneHash, completedOffset
                        });
                    }
                }
                if (!statementArgs.isEmpty()) {
                    jdbc.batchUpdate(
                        "INSERT INTO materialized_statements (id, run_id, plan_id, project_id, subject_iri, predicate_iri, object_value, object_kind, " +
                        "datatype_iri, language, source_record_sha256, active, superseded_by_run_id, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, NULL, ?)",
                        statementArgs
                    );
                }
                if (timeline != null && beforeMaterialized != null) {
                    Model afterMaterialized = withMaterializedNamedIndividuals(
                        lockedProject.ontology(),
                        activeModelForRevision(plan.projectId(), plan.ontologyRevision())
                    );
                    timeline.record(plan.projectId(), run.id(), plan.ontologyRevision(),
                        beforeMaterialized, afterMaterialized, List.of(), run.completedAt());
                }
            }
            if (!prepared.quarantine().isEmpty()) {
                var completedOffset = offset(run.completedAt());
                List<Object[]> quarantineArgs = prepared.quarantine().stream()
                    .map(item -> new Object[] {
                        "urn:materialization-quarantine:" + UUID.randomUUID(), run.id(), item.sourceRecordSha256(), json(item.issues()), completedOffset
                    })
                    .toList();
                jdbc.batchUpdate(
                    "INSERT INTO materialization_quarantine (id, run_id, source_record_sha256, issues_json, created_at) VALUES (?, ?, ?, ?, ?)",
                    quarantineArgs
                );
            }
            audit.record(plan.projectId(), "materialization.run." + status.toLowerCase(Locale.ROOT), actor.id(), run.id(), plan.ontologyRevision(),
                "Materialization batch processed=" + run.processedCount() + ", accepted=" + run.acceptedCount() +
                    ", quarantined=" + run.quarantinedCount() + ", statements=" + run.statementCount() + ", sourceBatch=" + sourceBatch);
            return requiredRun(run.id(), actor);
        });
    }

    public MaterializationRun rollback(String runId, Actor actor) {
        MaterializationRun rolledBack = writeTransaction.execute(txStatus -> {
            MaterializationRun initial = requiredRun(runId, actor);
            access.requireRole(initial.projectId(), actor, ProjectRole.OPERATOR);
            solutions.memberResource(initial.solutionId(), initial.resourceId(), actor);
            ProjectState lockedProject = projects.lockAndGet(initial.projectId());
            access.requireRole(initial.projectId(), actor, ProjectRole.OPERATOR);
            jdbc.queryForList("SELECT id FROM materialization_plans WHERE id = ? FOR UPDATE", String.class, initial.planId());
            List<Boolean> activePolicyLeases = jdbc.query(
                "SELECT lock_token, locked_until FROM materialization_run_policies WHERE plan_id = ? FOR UPDATE",
                (rs, row) -> {
                    String token = rs.getString("lock_token");
                    Instant lockedUntil = instant(rs, "locked_until");
                    return token != null && !token.isBlank() && lockedUntil != null && lockedUntil.isAfter(Instant.now());
                },
                initial.planId()
            );
            if (activePolicyLeases.contains(Boolean.TRUE)) {
                throw new AccessDeniedException(409, "Cannot roll back while a materialization run holds an active policy lease");
            }
            MaterializationRun run = requiredRun(runId, actor);
            require(run.rollbackAvailable(), "This run is not the active rollback point for its plan");
            boolean matchesCurrentRevision = lockedProject.revision().equals(run.ontologyRevision());
            Model beforeMaterialized = (timeline != null && matchesCurrentRevision)
                ? withMaterializedNamedIndividuals(lockedProject.ontology(), activeModelForRevision(run.projectId(), run.ontologyRevision()))
                : null;
            Instant now = Instant.now();
            jdbc.update("UPDATE materialized_statements SET active = FALSE WHERE run_id = ? AND active = TRUE", run.id());
            jdbc.update("UPDATE materialized_statements SET active = TRUE, superseded_by_run_id = NULL WHERE superseded_by_run_id = ?", run.id());
            jdbc.update("UPDATE materialization_runs SET status = 'ROLLED_BACK', rolled_back_by = ?, rolled_back_at = ? WHERE id = ?",
                actor.id(), offset(now), run.id());
            if (run.watermarkBefore() != null || run.watermarkAfter() != null) {
                jdbc.update(
                    "UPDATE materialization_run_policies SET last_successful_watermark = ?, updated_at = ? WHERE plan_id = ?",
                    blankToNull(run.watermarkBefore()), offset(now), run.planId()
                );
            }
            if (timeline != null && matchesCurrentRevision && beforeMaterialized != null) {
                Model afterMaterialized = withMaterializedNamedIndividuals(
                    lockedProject.ontology(),
                    activeModelForRevision(run.projectId(), run.ontologyRevision())
                );
                timeline.record(run.projectId(), "urn:materialization-rollback:" + run.id(), run.ontologyRevision(),
                    beforeMaterialized, afterMaterialized, List.of(), now);
            }
            audit.record(run.projectId(), "materialization.run.rolled-back", actor.id(), run.id(), run.ontologyRevision(),
                "Rolled back governed ABox batch and restored its superseded predecessor");
            return requiredRun(run.id(), actor);
        });
        return syncExternalGraphStore(rolledBack, actor, true);
    }

    public List<MaterializationRun> runs(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(runSelect() + " WHERE r.solution_id = ? ORDER BY r.executed_at DESC, r.id", this::mapRun, solutionId);
    }

    public MaterializationRun run(String runId, Actor actor) {
        return requiredRun(runId, actor);
    }

    public List<QuarantinePreview> quarantine(String runId, Actor actor) {
        requiredRun(runId, actor);
        return jdbc.query(
            "SELECT source_record_sha256, issues_json FROM materialization_quarantine WHERE run_id = ? ORDER BY id",
            (result, row) -> new QuarantinePreview(result.getString("source_record_sha256"), readIssues(result.getString("issues_json"))), runId
        );
    }

    public InstanceCatalog instances(String projectId, String query, int offset, int limit, Actor actor) {
        access.requireMember(projectId, actor);
        String currentRevision = projects.get(projectId).revision();
        int normalizedOffset = Math.max(0, offset);
        int normalizedLimit = Math.max(1, Math.min(limit == 0 ? 50 : limit, 100));
        String escapedQuery = text(query).toLowerCase(Locale.ROOT)
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_");
        String term = "%" + escapedQuery + "%";
        Integer total = jdbc.queryForObject(
            "SELECT COUNT(DISTINCT s.subject_iri) FROM materialized_statements s JOIN materialization_runs r ON r.id = s.run_id " +
                "WHERE s.project_id = ? AND s.active = TRUE AND r.ontology_revision = ? AND LOWER(s.subject_iri) LIKE ? ESCAPE '\\' " +
                "AND EXISTS (SELECT 1 FROM materialized_statements st WHERE st.project_id = s.project_id AND st.run_id = s.run_id AND st.subject_iri = s.subject_iri AND st.active = TRUE AND st.predicate_iri = 'http://www.w3.org/1999/02/22-rdf-syntax-ns#type')",
            Integer.class, projectId, currentRevision, term
        );
        List<String> iris = jdbc.query(
            "SELECT DISTINCT s.subject_iri FROM materialized_statements s JOIN materialization_runs r ON r.id = s.run_id " +
                "WHERE s.project_id = ? AND s.active = TRUE AND r.ontology_revision = ? AND LOWER(s.subject_iri) LIKE ? ESCAPE '\\' " +
                "AND EXISTS (SELECT 1 FROM materialized_statements st WHERE st.project_id = s.project_id AND st.run_id = s.run_id AND st.subject_iri = s.subject_iri AND st.active = TRUE AND st.predicate_iri = 'http://www.w3.org/1999/02/22-rdf-syntax-ns#type') " +
                "ORDER BY s.subject_iri LIMIT ? OFFSET ?",
            (result, row) -> result.getString("subject_iri"), projectId, currentRevision, term, normalizedLimit, normalizedOffset
        );
        if (iris.isEmpty()) {
            return new InstanceCatalog(List.of(), normalizedOffset, normalizedLimit, total == null ? 0 : total);
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(iris.size(), "?"));
        Object[] args = new Object[2 + iris.size()];
        args[0] = projectId;
        args[1] = currentRevision;
        for (int i = 0; i < iris.size(); i++) args[2 + i] = iris.get(i);
        Map<String, List<StatementRow>> rowsBySubject = new LinkedHashMap<>();
        for (String iri : iris) rowsBySubject.put(iri, new ArrayList<>());
        jdbc.query(
            "SELECT s.subject_iri, s.predicate_iri, s.object_value, s.object_kind, s.datatype_iri, s.language, s.source_record_sha256, s.plan_id, s.run_id, " +
                "r.discovery_id, r.ontology_revision, r.mapping_revision, r.completed_at FROM materialized_statements s " +
                "JOIN materialization_runs r ON r.id = s.run_id WHERE s.project_id = ? AND s.active = TRUE AND r.ontology_revision = ? " +
                "AND s.subject_iri IN (" + placeholders + ") ORDER BY s.subject_iri, s.predicate_iri, s.object_value",
            (org.springframework.jdbc.core.RowCallbackHandler) result -> {
                String subj = result.getString("subject_iri");
                rowsBySubject.computeIfAbsent(subj, ignored -> new ArrayList<>()).add(new StatementRow(
                    result.getString("predicate_iri"), result.getString("object_value"), result.getString("object_kind"),
                    result.getString("datatype_iri"), result.getString("language"), result.getString("source_record_sha256"),
                    result.getString("plan_id"), result.getString("run_id"), result.getString("discovery_id"),
                    result.getString("ontology_revision"), result.getString("mapping_revision"), instant(result, "completed_at")
                ));
            },
            args
        );
        List<MaterializedInstance> items = iris.stream()
            .filter(iri -> !rowsBySubject.getOrDefault(iri, List.of()).isEmpty())
            .map(iri -> toMaterializedInstance(iri, rowsBySubject.get(iri)))
            .toList();
        return new InstanceCatalog(items, normalizedOffset, normalizedLimit, total == null ? 0 : total);
    }

    public MaterializedInstance instance(String projectId, String iri, Actor actor) {
        access.requireMember(projectId, actor);
        return materializedInstance(projectId, iri);
    }

    public ABoxQueryResult query(String projectId, String sparql, Actor actor) {
        return query(projectId, sparql, MAXIMUM_QUERY_ROWS, 30, actor);
    }

    public ABoxQueryResult query(String projectId, String sparql, int maximumRows, int timeoutSeconds, Actor actor) {
        access.requireMember(projectId, actor);
        int rowLimit = Math.max(1, Math.min(maximumRows, MAXIMUM_QUERY_ROWS));
        int timeout = Math.max(1, Math.min(timeoutSeconds, 30));
        String statement = required(sparql, "SPARQL query");
        require(statement.length() <= 20_000, "SPARQL query is too large");
        Query query;
        try {
            query = QueryFactory.create(statement, Syntax.syntaxSPARQL_11);
        } catch (RuntimeException error) {
            String detail = safe(error);
            int javaCcTail = detail.indexOf("\nWas expecting");
            if (javaCcTail > 0) detail = detail.substring(0, javaCcTail).trim();
            throw new AccessDeniedException(422, "Invalid SPARQL query: " + detail);
        }
        require(isLocalSelect(query), "Only local read-only SPARQL SELECT queries are allowed");
        validateSafeSparqlExpressions(query);
        Model model = queryableAboxModel(projectId);
        List<Map<String, String>> rows = new ArrayList<>();
        List<String> variables;
        boolean truncated = false;
        try (QueryExecution execution = QueryExecution.model(model)
            .query(query)
            .set(ARQ.httpServiceAllowed, false)
            .set(ARQ.enablePropertyFunctions, false)
            .overallTimeout(timeout, java.util.concurrent.TimeUnit.SECONDS)
            .build()) {
            org.apache.jena.query.ResultSet results = execution.execSelect();
            variables = List.copyOf(results.getResultVars());
            while (results.hasNext()) {
                if (rows.size() >= rowLimit) { truncated = true; break; }
                QuerySolution solution = results.next();
                Map<String, String> row = new LinkedHashMap<>();
                for (String variable : variables) {
                    RDFNode value = solution.get(variable);
                    row.put(variable, value == null ? null : value.isURIResource() ? value.asResource().getURI() : value.isLiteral()
                        ? value.asLiteral().getLexicalForm() : value.toString());
                }
                rows.add(row);
            }
        }
        return new ABoxQueryResult(variables, List.copyOf(rows), rows.size(), truncated);
    }

    public static boolean isLocalSelect(Query query) {
        if (query == null || !query.isSelectType()) return false;
        return !hasRemoteGraphOrService(query, true);
    }

    public static boolean containsRemoteService(Query query) {
        if (query == null) return false;
        return hasRemoteGraphOrService(query, false);
    }

    public static boolean containsRemoteServiceOrDataset(Query query) {
        if (query == null) return false;
        return hasRemoteGraphOrService(query, true);
    }

    private static boolean hasRemoteGraphOrService(Query query, boolean rejectDatasetClauses) {
        if (rejectDatasetClauses && (!query.getGraphURIs().isEmpty() || !query.getNamedGraphURIs().isEmpty())) {
            return true;
        }
        if (query.getHavingExprs() != null) {
            for (Expr expr : query.getHavingExprs()) {
                if (exprHasDisallowedGraph(expr, rejectDatasetClauses)) return true;
            }
        }
        if (query.getProject() != null && query.getProject().getExprs() != null) {
            for (Expr expr : query.getProject().getExprs().values()) {
                if (exprHasDisallowedGraph(expr, rejectDatasetClauses)) return true;
            }
        }
        if (query.getGroupBy() != null && query.getGroupBy().getExprs() != null) {
            for (Expr expr : query.getGroupBy().getExprs().values()) {
                if (exprHasDisallowedGraph(expr, rejectDatasetClauses)) return true;
            }
        }
        if (query.getOrderBy() != null) {
            for (var cond : query.getOrderBy()) {
                if (cond.getExpression() != null && exprHasDisallowedGraph(cond.getExpression(), rejectDatasetClauses)) {
                    return true;
                }
            }
        }
        return elementHasDisallowedGraph(query.getQueryPattern(), rejectDatasetClauses);
    }

    private static boolean elementHasDisallowedGraph(Element pattern, boolean rejectDatasetClauses) {
        if (pattern == null) return false;
        AtomicBoolean disallowed = new AtomicBoolean(false);
        ElementWalker.walk(pattern, new ElementVisitorBase() {
            @Override public void visit(ElementService element) {
                disallowed.set(true);
            }

            @Override public void visit(ElementSubQuery element) {
                if (!disallowed.get() && element.getQuery() != null && hasRemoteGraphOrService(element.getQuery(), rejectDatasetClauses)) {
                    disallowed.set(true);
                }
            }

            @Override public void visit(ElementFilter element) {
                if (!disallowed.get() && exprHasDisallowedGraph(element.getExpr(), rejectDatasetClauses)) {
                    disallowed.set(true);
                }
            }

            @Override public void visit(ElementBind element) {
                if (!disallowed.get() && exprHasDisallowedGraph(element.getExpr(), rejectDatasetClauses)) {
                    disallowed.set(true);
                }
            }

            @Override public void visit(ElementAssign element) {
                if (!disallowed.get() && exprHasDisallowedGraph(element.getExpr(), rejectDatasetClauses)) {
                    disallowed.set(true);
                }
            }
        });
        return disallowed.get();
    }

    private static boolean exprHasDisallowedGraph(Expr expr, boolean rejectDatasetClauses) {
        if (expr == null) return false;
        if (expr instanceof ExprFunctionOp functionOp) {
            if (elementHasDisallowedGraph(functionOp.getElement(), rejectDatasetClauses)) return true;
        }
        if (expr instanceof ExprFunction function) {
            for (Expr arg : function.getArgs()) {
                if (exprHasDisallowedGraph(arg, rejectDatasetClauses)) return true;
            }
        }
        if (expr instanceof ExprAggregator aggregator && aggregator.getAggregator() != null && aggregator.getAggregator().getExprList() != null) {
            for (Expr arg : aggregator.getAggregator().getExprList().getList()) {
                if (exprHasDisallowedGraph(arg, rejectDatasetClauses)) return true;
            }
        }
        return false;
    }

    public static void validateSafeSparqlExpressions(Query query) {
        if (query == null) return;
        if (query.getHavingExprs() != null) {
            for (Expr expr : query.getHavingExprs()) validateExprRegexSafety(expr);
        }
        if (query.getProject() != null && query.getProject().getExprs() != null) {
            for (Expr expr : query.getProject().getExprs().values()) validateExprRegexSafety(expr);
        }
        if (query.getGroupBy() != null && query.getGroupBy().getExprs() != null) {
            for (Expr expr : query.getGroupBy().getExprs().values()) validateExprRegexSafety(expr);
        }
        if (query.getOrderBy() != null) {
            for (var cond : query.getOrderBy()) {
                if (cond.getExpression() != null) validateExprRegexSafety(cond.getExpression());
            }
        }
        validateElementRegexSafety(query.getQueryPattern());
    }

    private static void validateElementRegexSafety(Element pattern) {
        if (pattern == null) return;
        ElementWalker.walk(pattern, new ElementVisitorBase() {
            @Override public void visit(ElementSubQuery element) {
                if (element.getQuery() != null) validateSafeSparqlExpressions(element.getQuery());
            }
            @Override public void visit(ElementFilter element) {
                validateExprRegexSafety(element.getExpr());
            }
            @Override public void visit(ElementBind element) {
                validateExprRegexSafety(element.getExpr());
            }
            @Override public void visit(ElementAssign element) {
                validateExprRegexSafety(element.getExpr());
            }
            @Override public void visit(org.apache.jena.sparql.syntax.ElementPathBlock element) {
                element.patternElts().forEachRemaining(tp -> {
                    if (tp.isTriple()) {
                        rejectUnsafePropertyFunctionUri(tp.asTriple().getPredicate());
                    } else if (tp.getPath() != null) {
                        rejectUnsafePropertyPath(tp.getPath());
                    }
                });
            }
            @Override public void visit(org.apache.jena.sparql.syntax.ElementTriplesBlock element) {
                element.patternElts().forEachRemaining(triple -> rejectUnsafePropertyFunctionUri(triple.getPredicate()));
            }
        });
    }

    private static void rejectUnsafePropertyPath(org.apache.jena.sparql.path.Path path) {
        if (path == null) return;
        if (path instanceof org.apache.jena.sparql.path.P_Path0 p0) {
            rejectUnsafePropertyFunctionUri(p0.getNode());
        } else if (path instanceof org.apache.jena.sparql.path.P_NegPropSet neg) {
            for (org.apache.jena.sparql.path.P_Path0 item : neg.getNodes()) {
                rejectUnsafePropertyFunctionUri(item.getNode());
            }
        } else if (path instanceof org.apache.jena.sparql.path.P_Path1 p1) {
            rejectUnsafePropertyPath(p1.getSubPath());
        } else if (path instanceof org.apache.jena.sparql.path.P_Path2 p2) {
            rejectUnsafePropertyPath(p2.getLeft());
            rejectUnsafePropertyPath(p2.getRight());
        }
        String pathLower = path.toString().toLowerCase(Locale.ROOT);
        if (pathLower.contains("http://jena.apache.org/arq/")
            || pathLower.contains("http://jena.hpl.hp.com/arq/")
            || pathLower.contains("java:")) {
            throw new AccessDeniedException(422, "Jena ARQ property functions and Java URI predicates are not allowed in SPARQL queries");
        }
    }

    private static void rejectUnsafePropertyFunctionUri(org.apache.jena.graph.Node predicate) {
        if (predicate != null && predicate.isURI() && isDisallowedArqOrJavaUri(predicate.getURI())) {
            throw new AccessDeniedException(422, "Jena ARQ property functions and Java URI predicates are not allowed in SPARQL queries");
        }
    }

    private static boolean isDisallowedArqOrJavaUri(String uri) {
        if (uri == null || uri.isBlank()) return false;
        String lower = uri.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("http://jena.apache.org/arq/")
            || lower.startsWith("http://jena.hpl.hp.com/arq/")
            || lower.startsWith("java:");
    }

    private static void validateExprRegexSafety(Expr expr) {
        if (expr == null) return;
        if (expr instanceof E_Regex regexExpr) {
            List<Expr> args = regexExpr.getArgs();
            if (args.size() < 2 || !args.get(1).isConstant() || !args.get(1).getConstant().isString()) {
                throw new AccessDeniedException(422, "SPARQL REGEX pattern must be a bounded string literal");
            }
            IriSyntax.requireSafeRegexPattern(args.get(1).getConstant().getString(), "SPARQL REGEX");
        } else if (expr instanceof org.apache.jena.sparql.expr.E_StrReplace replaceExpr) {
            List<Expr> args = replaceExpr.getArgs();
            if (args.size() < 2 || !args.get(1).isConstant() || !args.get(1).getConstant().isString()) {
                throw new AccessDeniedException(422, "SPARQL REPLACE pattern must be a bounded string literal");
            }
            IriSyntax.requireSafeRegexPattern(args.get(1).getConstant().getString(), "SPARQL REPLACE");
        } else if (expr instanceof ExprFunction function) {
            String funcIri = function.getFunctionIRI();
            if (isDisallowedArqOrJavaUri(funcIri)) {
                throw new AccessDeniedException(422, "Jena ARQ extension functions and Java URI functions are not allowed in SPARQL queries");
            }
            String funcIriLower = funcIri == null ? "" : funcIri.toLowerCase(Locale.ROOT);
            String funcName = function.getOpName() == null
                ? (function.getFunctionSymbol() == null ? "" : function.getFunctionSymbol().getSymbol())
                : function.getOpName();
            String funcNameLower = funcName == null ? "" : funcName.toLowerCase(Locale.ROOT);
            if (funcIriLower.endsWith("matches") || funcIriLower.endsWith("regex")
                || funcIriLower.endsWith("replace") || funcIriLower.endsWith("tokenize")
                || "regex".equals(funcNameLower) || "replace".equals(funcNameLower) || "tokenize".equals(funcNameLower)
                || funcNameLower.endsWith("replace") || funcNameLower.endsWith("tokenize")) {
                List<Expr> args = function.getArgs();
                if (args.size() < 2 || !args.get(1).isConstant() || !args.get(1).getConstant().isString()) {
                    throw new AccessDeniedException(422, "SPARQL regex pattern must be a bounded string literal");
                }
                IriSyntax.requireSafeRegexPattern(args.get(1).getConstant().getString(), "SPARQL REGEX");
            }
        }
        if (expr instanceof ExprFunctionOp functionOp) {
            validateElementRegexSafety(functionOp.getElement());
        }
        if (expr instanceof ExprFunction function) {
            for (Expr arg : function.getArgs()) validateExprRegexSafety(arg);
        }
        if (expr instanceof ExprAggregator aggregator && aggregator.getAggregator() != null && aggregator.getAggregator().getExprList() != null) {
            for (Expr arg : aggregator.getAggregator().getExprList().getList()) validateExprRegexSafety(arg);
        }
    }

    private PreparedBatch prepare(
        MaterializationPlan plan,
        ProductionExecutionProfile profile,
        String validationRunIri,
        Actor actor
    ) {
        long started = System.nanoTime();
        require("ACTIVE".equals(plan.status()), "Only ACTIVE materialization plans can run");
        SolutionResource resource = solutions.memberResource(plan.solutionId(), plan.resourceId(), actor);
        ProjectState project = projects.get(plan.projectId());
        require(project.revision().equals(plan.ontologyRevision()),
            "Ontology revision changed after this plan was created; create a new versioned plan");
        List<SemanticMapping> mappings = readMappings(plan.id());
        ResourceDiscovery discovery = discoveries.get(plan.discoveryId(), actor);
        DiscoveredOperation operation = operation(discovery, plan.sourceScope());
        Set<String> scopeFields = operation.responseFields().stream().map(DiscoveredField::selector).collect(java.util.stream.Collectors.toSet());
        String currentMappingRevision = fingerprint(json(mappings(plan.solutionId(), plan.resourceId(), scopeFields, actor)));
        require(currentMappingRevision.equals(plan.mappingRevision()),
            "Semantic mappings changed after this plan was created; create a new versioned plan");
        List<MaterializationStage> stages = new ArrayList<>();
        stages.add(new MaterializationStage("Revision Binding", "PASSED", "Ontology, discovery snapshot, and mapping revisions match the plan", elapsed(started)));

        SourceRows source = sourceReader.readSource(resource, discovery, operation, plan, profile, actor);
        stages.add(new MaterializationStage("Live Source Read", "PASSED",
            resource.resourceType() + " read-only fetch of " + source.pageCount() + " page(s) returning " + source.rows().size() + " record(s); raw rows were not persisted", source.durationMs()));
        stages.add(new MaterializationStage("Mapping Compilation", "PASSED", "Compiled " + mappings.size() + " versioned scalar/relation mapping(s)", elapsed(started)));

        org.apache.jena.shacl.Shapes shapes;
        try {
            shapes = io.ontogate.ontology.validation.ValidationService.parseSparqlCompliantShapes(project.shapes());
        } catch (org.apache.jena.shared.JenaException | IllegalArgumentException | ClassCastException error) {
            throw new AccessDeniedException(422, "Invalid SHACL shapes graph in current ontology revision: " + safe(error));
        }
        List<PreparedRecord> mappedCandidates = new ArrayList<>();
        List<QuarantinePreview> quarantine = new ArrayList<>();
        List<String> quarantinedWatermarks = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        Set<String> seenCandidateSubjects = new LinkedHashSet<>();
        String wmSelector = effectiveWatermarkSelector(resource, plan, profile);
        for (Map<String, Object> row : source.rows()) {
            String recordHash = fingerprint(canonicalRow(row));
            hashes.add(recordHash);
            String candidateSubjectIri = resolveSubjectIriOrNull(plan, row);
            if (candidateSubjectIri != null) {
                seenCandidateSubjects.add(candidateSubjectIri);
            }
            String rowWatermark = extractRowWatermark(row, wmSelector);
            try {
                mappedCandidates.add(mapRecord(plan, project, mappings, row, recordHash, rowWatermark, validationRunIri));
            } catch (RecordRejected error) {
                quarantine.add(new QuarantinePreview(recordHash, List.of(new MaterializationIssue(
                    "Violation", error.getMessage(), candidateSubjectIri, error.selector(), null
                ))));
                quarantinedWatermarks.add(rowWatermark);
            }
        }
        String effectiveDeletionPolicy = profile.deletionPolicy() == null ? "SOFT_DELETE" : profile.deletionPolicy();
        boolean fullDeletionActive = !"WATERMARK".equals(profile.incrementalMode())
            && !source.truncated()
            && ("SOFT_DELETE".equals(effectiveDeletionPolicy) || "TOMBSTONE".equals(effectiveDeletionPolicy));
        ActiveRevisionStatements activeRevisionStatements = sourceReader.loadActiveRevisionStatements(project.id(), project.revision(), plan.id());
        List<PreparedRecord> surviving = mappedCandidates;
        int maxOuterPasses = surviving.size() + 2;
        for (int outerPass = 0; outerPass < maxOuterPasses && !surviving.isEmpty(); outerPass++) {
            Model retainedActiveMaterialized = buildRetainedActiveMaterialized(
                activeRevisionStatements, surviving, seenCandidateSubjects, fullDeletionActive
            );
            int maxShaclPasses = surviving.size() + 1;
            for (int pass = 0; pass < maxShaclPasses && !surviving.isEmpty(); pass++) {
                if (pass > 0) {
                    retainedActiveMaterialized = buildRetainedActiveMaterialized(
                        activeRevisionStatements, surviving, seenCandidateSubjects, fullDeletionActive
                    );
                }
                Model batchGraph = ModelFactory.createDefaultModel().add(project.ontology()).add(retainedActiveMaterialized);
                for (PreparedRecord candidate : surviving) {
                    batchGraph.add(candidate.validationModel());
                }
                Model entailedBatch = ValidationService.materializeShaclEntailments(batchGraph);
                ValidationReport report = ShaclValidator.get().validate(shapes, entailedBatch.getGraph());
                if (report.conforms()) break;
                Map<String, List<MaterializationIssue>> issuesByFocus = new LinkedHashMap<>();
                List<MaterializationIssue> allViolationIssues = new ArrayList<>();
                for (var entry : report.getEntries()) {
                    String sev = entry.severity() == null ? "Violation" : node(entry.severity().level());
                    if (sev != null && (sev.endsWith("Warning") || sev.endsWith("Info"))) continue;
                    String focus = node(entry.focusNode());
                    String resultPath = entry.resultPath() == null ? null : unwrap(entry.resultPath().toString());
                    MaterializationIssue issue = new MaterializationIssue(
                        sev, sanitizeShaclDiagnosticMessage(entry, resultPath),
                        focus, resultPath, node(entry.source())
                    );
                    allViolationIssues.add(issue);
                    if (focus != null) {
                        issuesByFocus.computeIfAbsent(focus, k -> new ArrayList<>()).add(issue);
                    }
                }
                if (allViolationIssues.isEmpty()) break;
                List<PreparedRecord> nextSurviving = new ArrayList<>();
                boolean removedAny = false;
                for (PreparedRecord candidate : surviving) {
                    List<MaterializationIssue> recordIssues = issuesByFocus.get(candidate.iri());
                    if (recordIssues != null && !recordIssues.isEmpty()) {
                        quarantine.add(new QuarantinePreview(candidate.sourceRecordHash(), List.copyOf(recordIssues)));
                        quarantinedWatermarks.add(candidate.watermark());
                        removedAny = true;
                    } else {
                        nextSurviving.add(candidate);
                    }
                }
                if (!removedAny && !issuesByFocus.isEmpty()) {
                    nextSurviving = new ArrayList<>();
                    for (PreparedRecord candidate : surviving) {
                        List<MaterializationIssue> referencedIssues = findIssuesReferencedByCandidate(candidate, issuesByFocus);
                        if (!referencedIssues.isEmpty()) {
                            quarantine.add(new QuarantinePreview(candidate.sourceRecordHash(), List.copyOf(referencedIssues)));
                            quarantinedWatermarks.add(candidate.watermark());
                            removedAny = true;
                        } else {
                            nextSurviving.add(candidate);
                        }
                    }
                }
                if (!removedAny) {
                    List<MaterializationIssue> fallbackIssues = List.copyOf(allViolationIssues);
                    for (PreparedRecord candidate : surviving) {
                        quarantine.add(new QuarantinePreview(candidate.sourceRecordHash(), fallbackIssues));
                        quarantinedWatermarks.add(candidate.watermark());
                    }
                    surviving = List.of();
                    break;
                }
                surviving = nextSurviving;
            }

            // Verify OWL 2 EL consistency, coherency, and property characteristics across retained + surviving materialized ABox
            boolean owlQuarantinedAny = false;
            if (!surviving.isEmpty()) {
                retainedActiveMaterialized = buildRetainedActiveMaterialized(
                    activeRevisionStatements, surviving, seenCandidateSubjects, fullDeletionActive
                );
                Model batchProbe = ModelFactory.createDefaultModel().add(project.ontology()).add(retainedActiveMaterialized);
                for (PreparedRecord candidate : surviving) {
                    batchProbe.add(candidate.validationModel());
                }
                if (checkOwlAndCharacteristics(project, batchProbe) != null) {
                    List<PreparedRecord> owlChecked = new ArrayList<>();
                    Model incrementalGraph = ModelFactory.createDefaultModel().add(project.ontology()).add(retainedActiveMaterialized);
                    for (PreparedRecord candidate : surviving) {
                        Model probeGraph = ProjectService.copy(incrementalGraph).add(candidate.validationModel());
                        String owlError = checkOwlAndCharacteristics(project, probeGraph);
                        if (owlError != null) {
                            quarantine.add(new QuarantinePreview(candidate.sourceRecordHash(), List.of(
                                new MaterializationIssue("Violation", owlError, candidate.iri(), null, null)
                            )));
                            quarantinedWatermarks.add(candidate.watermark());
                            owlQuarantinedAny = true;
                        } else {
                            incrementalGraph.add(candidate.validationModel());
                            owlChecked.add(candidate);
                        }
                    }
                    surviving = owlChecked;
                }
            }
            if (!owlQuarantinedAny) {
                break;
            }
        }

        List<PreparedRecord> accepted = List.copyOf(surviving);
        stages.add(new MaterializationStage("OWL Check", quarantine.isEmpty() ? "PASSED" : (accepted.isEmpty() ? "FAILED" : "WARNING"),
            "Verified OWL 2 EL consistency, coherency, and property characteristics against TBox and cross-plan ABox", elapsed(started)));
        stages.add(new MaterializationStage("SHACL Validation", quarantine.isEmpty() ? "PASSED" : "WARNING",
            accepted.size() + " accepted, " + quarantine.size() + " quarantined; quarantine evidence omits raw source values", elapsed(started)));
        int reused = reusedCount(plan.id(), accepted);
        int statements = accepted.stream().mapToInt(item -> item.statements().size()).sum();
        String watermarkAfter = computeSafeWatermarkAfter(profile, source.truncated(), accepted, quarantinedWatermarks);
        return new PreparedBatch(discovery.sourceFingerprint(), source.truncated(), source.rows().size(), List.copyOf(accepted),
            List.copyOf(quarantine), statements, reused, List.copyOf(hashes), List.copyOf(stages), source.pageCount(), watermarkAfter,
            Set.copyOf(seenCandidateSubjects));
    }

    private static String sanitizeShaclDiagnosticMessage(
        org.apache.jena.shacl.validation.ReportEntry entry,
        String resultPath
    ) {
        String constraintName = "ConstraintViolation";
        if (entry != null && entry.sourceConstraintComponent() != null) {
            String componentUri = node(entry.sourceConstraintComponent());
            if (componentUri != null && !componentUri.isBlank()) {
                int split = Math.max(componentUri.lastIndexOf('#'), componentUri.lastIndexOf('/'));
                String local = split >= 0 ? componentUri.substring(split + 1) : componentUri;
                if (!local.isBlank()) {
                    constraintName = local;
                }
            }
        }
        StringBuilder message = new StringBuilder("SHACL constraint violation (")
            .append(constraintName)
            .append(')');
        if (resultPath != null && !resultPath.isBlank()) {
            message.append(" on ").append(resultPath);
        }
        message.append(" [raw source value omitted]");
        return message.toString();
    }

    private MaterializationRun insertRun(
        String id,
        MaterializationPlan plan,
        String sourceBatch,
        String status,
        PreparedBatch prepared,
        int reusedOverride,
        int extraStatementCount,
        String retryOfRunId,
        ProductionExecutionProfile profile,
        Actor actor,
        long started,
        List<MaterializationStage> extraStages
    ) {
        Instant now = Instant.now();
        List<MaterializationStage> stages = new ArrayList<>(prepared.stages());
        stages.addAll(extraStages);
        int statements = "UNCHANGED".equals(status) ? 0 : prepared.statementCount() + prepared.accepted().size() + Math.max(0, extraStatementCount);
        int reused = reusedOverride > 0 ? reusedOverride : prepared.reusedCount();
        String error = prepared.quarantine().isEmpty() ? "" : prepared.quarantine().size() + " records quarantined; inspect hashed issue evidence";
        jdbc.update(
            "INSERT INTO materialization_runs (id, plan_id, solution_id, resource_id, discovery_id, project_id, ontology_revision, mapping_revision, " +
            "source_batch_sha256, status, processed_count, accepted_count, quarantined_count, statement_count, reused_count, duration_ms, stages_json, " +
            "error_summary, retry_of_run_id, executed_by, executed_at, completed_at, trigger_kind, checkpoint_json, watermark_before, watermark_after, page_count, batch_count, resumed_from_run_id, error_category, retryable) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, plan.id(), plan.solutionId(), plan.resourceId(), plan.discoveryId(), plan.projectId(), plan.ontologyRevision(), plan.mappingRevision(),
            sourceBatch, status, prepared.processedCount(), prepared.accepted().size(), prepared.quarantine().size(), statements, reused,
            Math.max(1, elapsed(started)), json(stages), error, blankToNull(retryOfRunId), actor.id(), offset(now), offset(now), profile.triggerKind(),
            json(nextCheckpoint(profile, prepared.processedCount(), prepared.truncated())), blankToNull(profile.watermarkBefore()), blankToNull(prepared.watermarkAfter()), prepared.pageCount(),
            Math.max(1, (int)Math.ceil((double)Math.max(1, prepared.processedCount()) / Math.max(1, profile.batchSize()))), blankToNull(profile.resumedFromRunId()), null, false
        );
        return requiredRun(id, actor);
    }

    private List<SemanticMapping> mappings(String solutionId, String resourceId, Set<String> scopeFields, Actor actor) {
        List<SemanticMapping> mappings = solutions.workspace(solutionId, actor).mappings().stream()
            .filter(mapping -> mapping.resourceId().equals(resourceId) && scopeFields.contains(mapping.sourceSelector()))
            .sorted(Comparator.comparing(SemanticMapping::sourceSelector).thenComparing(SemanticMapping::targetIri)).toList();
        require(!mappings.isEmpty(), "The selected source scope has no semantic mappings");
        return mappings;
    }

    private List<SemanticMapping> readMappings(String planId) {
        String payload = jdbc.queryForObject("SELECT mapping_snapshot_json FROM materialization_plans WHERE id = ?", String.class, planId);
        try {
            return json.readValue(payload, new TypeReference<List<SemanticMapping>>() {});
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Unable to read immutable mapping snapshot", error);
        }
    }

    private MaterializationPlan requiredPlan(String planId, Actor actor) {
        List<MaterializationPlan> plans = jdbc.query(planSelect() + " WHERE p.id = ?", this::mapPlan, planId);
        if (plans.isEmpty()) throw new AccessDeniedException(404, "Materialization plan not found");
        solutions.memberSolution(plans.getFirst().solutionId(), actor);
        return plans.getFirst();
    }

    private MaterializationRun requiredRun(String runId, Actor actor) {
        List<MaterializationRun> runs = jdbc.query(runSelect() + " WHERE r.id = ?", this::mapRun, runId);
        if (runs.isEmpty()) throw new AccessDeniedException(404, "Materialization run not found");
        solutions.memberSolution(runs.getFirst().solutionId(), actor);
        return runs.getFirst();
    }

    private MaterializationRun latestAppliedRun(String planId, Actor actor) {
        List<MaterializationRun> runs = jdbc.query(runSelect() +
            " WHERE r.plan_id = ? AND r.status IN ('SUCCEEDED','PARTIAL') ORDER BY r.executed_at DESC, r.id DESC LIMIT 1",
            this::mapRun, planId);
        if (runs.isEmpty()) return null;
        solutions.memberSolution(runs.getFirst().solutionId(), actor);
        return runs.getFirst();
    }

    private MaterializationPlan mapPlan(ResultSet result, int row) throws SQLException {
        return new MaterializationPlan(
            result.getString("id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("resource_name"),
            result.getString("resource_type"), result.getString("discovery_id"), result.getString("project_id"), result.getString("name"),
            result.getString("source_scope"), result.getString("record_class_iri"), result.getString("identity_selector"), readStrings(result.getString("identity_selectors_json")), result.getString("entity_iri_prefix"),
            result.getInt("row_limit"), result.getString("null_policy"), result.getString("ontology_revision"), result.getString("mapping_revision"),
            result.getInt("mapping_count"), result.getString("status"), result.getString("created_by"), instant(result, "created_at"),
            result.getString("supersedes_plan_id")
        );
    }

    private MaterializationRun mapRun(ResultSet result, int row) throws SQLException {
        String id = result.getString("id");
        String status = result.getString("status");
        boolean rollback = result.getBoolean("rollback_available");
        return new MaterializationRun(
            id, result.getString("plan_id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("discovery_id"),
            result.getString("project_id"), result.getString("ontology_revision"), result.getString("mapping_revision"), result.getString("source_batch_sha256"),
            status, result.getInt("processed_count"), result.getInt("accepted_count"), result.getInt("quarantined_count"), result.getInt("statement_count"),
            result.getInt("reused_count"), result.getLong("duration_ms"), readStages(result.getString("stages_json")), result.getString("error_summary"),
            result.getString("retry_of_run_id"), result.getString("executed_by"), instant(result, "executed_at"), instant(result, "completed_at"),
            result.getString("rolled_back_by"), instant(result, "rolled_back_at"), rollback, result.getString("trigger_kind"),
            readMap(result.getString("checkpoint_json")), result.getString("watermark_before"), result.getString("watermark_after"), result.getInt("page_count"),
            result.getInt("batch_count"), result.getString("resumed_from_run_id"), result.getString("error_category"), result.getBoolean("retryable")
        );
    }

    private MaterializedInstance materializedInstance(String projectId, String iri) {
        String currentRevision = projects.get(projectId).revision();
        List<StatementRow> rows = jdbc.query(
            "SELECT s.predicate_iri, s.object_value, s.object_kind, s.datatype_iri, s.language, s.source_record_sha256, s.plan_id, s.run_id, " +
            "r.discovery_id, r.ontology_revision, r.mapping_revision, r.completed_at FROM materialized_statements s " +
            "JOIN materialization_runs r ON r.id = s.run_id WHERE s.project_id = ? AND s.subject_iri = ? AND s.active = TRUE AND r.ontology_revision = ? " +
            "ORDER BY s.predicate_iri, s.object_value",
            (result, row) -> new StatementRow(result.getString("predicate_iri"), result.getString("object_value"), result.getString("object_kind"),
                result.getString("datatype_iri"), result.getString("language"), result.getString("source_record_sha256"), result.getString("plan_id"),
                result.getString("run_id"), result.getString("discovery_id"), result.getString("ontology_revision"), result.getString("mapping_revision"),
                instant(result, "completed_at")), projectId, iri, currentRevision
        );
        if (rows.isEmpty()) throw new AccessDeniedException(404, "Materialized instance not found");
        return toMaterializedInstance(iri, rows);
    }

    private String checkOwlAndCharacteristics(ProjectState project, Model candidateOntology) {
        try {
            OntologyImportService.verifyPropertyCharacteristics(candidateOntology, "OWL property characteristic violation: ");
        } catch (RuntimeException propError) {
            return propError.getMessage();
        }
        if (validation != null) {
            ProjectState probeState = new ProjectState(
                project.id(), project.name(), project.baseIri(), project.defaultLanguage(),
                candidateOntology, ModelFactory.createDefaultModel(), project.revision(), project.createdAt()
            );
            var vr = validation.validate(probeState);
            if (!vr.owlConsistent() || !vr.owlCoherent()) {
                return "Materialized record violates OWL 2 EL "
                    + (!vr.owlConsistent() ? "consistency" : "coherency")
                    + " [raw source value omitted]";
            }
        }
        return null;
    }

    public Model activeModelForRevision(String projectId, String ontologyRevision) {
        Model model = ModelFactory.createDefaultModel();
        if (projectId == null || ontologyRevision == null) return model;
        jdbc.query(
            "SELECT s.subject_iri, s.predicate_iri, s.object_value, s.object_kind, s.datatype_iri, s.language " +
            "FROM materialized_statements s JOIN materialization_runs r ON r.id = s.run_id " +
            "WHERE s.project_id = ? AND s.active = TRUE AND r.ontology_revision = ?",
            (org.springframework.jdbc.core.RowCallbackHandler) result -> { addStoredStatementToModel(model, result); },
            projectId, ontologyRevision
        );
        return model;
    }

    private Model queryableAboxModel(String projectId) {
        ProjectState project = projects.get(projectId);
        Model revisionMaterialized = activeModelForRevision(projectId, project.revision());
        Model union = ModelFactory.createDefaultModel().add(project.ontology()).add(revisionMaterialized);
        return ValidationService.materializeEntailmentsWithoutTrivialSameAs(union);
    }

    private int reusedCount(String planId, List<PreparedRecord> records) {
        if (records.isEmpty()) return 0;
        Set<String> activeHashes = new LinkedHashSet<>(jdbc.query(
            "SELECT DISTINCT source_record_sha256 FROM materialized_statements WHERE plan_id = ? AND active = TRUE",
            (result, row) -> result.getString("source_record_sha256"), planId
        ));
        return (int) records.stream().filter(record -> activeHashes.contains(record.sourceRecordHash())).count();
    }

    private static DiscoveredOperation operation(ResourceDiscovery discovery, String scope) {
        String normalized = text(scope);
        return discovery.operations().stream().filter(item -> operationKey(item).equals(normalized)).findFirst()
            .orElseThrow(() -> new AccessDeniedException(422, "Source scope is not present in the immutable discovery snapshot"));
    }

    private static String operationKey(DiscoveredOperation operation) {
        return operation.method().toUpperCase(Locale.ROOT) + " " + operation.path();
    }

    static String canonicalLexical(Object value, String datatype) {
        return MaterializationSourceReader.canonicalLexical(value, datatype);
    }

    private String json(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Unable to serialize materialization evidence", error); }
    }

    private List<MaterializationStage> readStages(String value) {
        try { return json.readValue(value, new TypeReference<List<MaterializationStage>>() {}); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Unable to read materialization stages", error); }
    }

    private List<MaterializationIssue> readIssues(String value) {
        try { return json.readValue(value, new TypeReference<List<MaterializationIssue>>() {}); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Unable to read quarantine evidence", error); }
    }

    private Map<String,Object> readMap(String value) {
        try { return json.readValue(value, new TypeReference<Map<String,Object>>() {}); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Unable to read materialization checkpoint", error); }
    }

    private List<String> readStrings(String value) {
        try {
            List<String> result = json.readValue(value, new TypeReference<List<String>>() {});
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } catch (JsonProcessingException error) { throw new IllegalStateException("Unable to read identity selectors", error); }
    }

    private static String absolute(String value, String label) {
        String normalized = required(value, label);
        try {
            return IriSyntax.requireValidAbsoluteIri(normalized, label);
        } catch (RuntimeException error) {
            throw new AccessDeniedException(
                422,
                error.getMessage() == null ? label + " must be a valid absolute IRI" : error.getMessage()
            );
        }
    }

    private static String required(String value, String label) {
        String normalized = text(value);
        require(!normalized.isBlank() && normalized.length() <= 2048, label + " is required and must not exceed 2048 characters");
        return normalized;
    }

    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }
    private static OffsetDateTime offset(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet result, String column) throws SQLException {
        OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
    private static long elapsed(long started) { return Math.max(0, (System.nanoTime() - started) / 1_000_000); }
    private static String safe(Throwable error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
    private static String node(org.apache.jena.graph.Node value) {
        if (value == null) return null;
        return value.isURI() ? value.getURI() : value.isLiteral() ? value.getLiteralLexicalForm() : value.toString();
    }
    private static String unwrap(String value) { return value.startsWith("<") && value.endsWith(">") ? value.substring(1, value.length() - 1) : value; }
    private static void require(boolean condition, String message) { if (!condition) throw new AccessDeniedException(422, message); }

    private static String planSelect() {
        return "SELECT p.id, p.solution_id, p.resource_id, r.name AS resource_name, r.resource_type, p.discovery_id, p.project_id, p.name, " +
            "p.source_scope, p.record_class_iri, p.identity_selector, p.identity_selectors_json, p.entity_iri_prefix, p.row_limit, p.null_policy, p.ontology_revision, " +
            "p.mapping_revision, p.mapping_count, p.status, p.created_by, p.created_at, p.supersedes_plan_id " +
            "FROM materialization_plans p JOIN solution_resources r ON r.id = p.resource_id";
    }

    private static String runSelect() {
        return "SELECT r.id, r.plan_id, r.solution_id, r.resource_id, r.discovery_id, r.project_id, r.ontology_revision, r.mapping_revision, " +
            "r.source_batch_sha256, r.status, r.processed_count, r.accepted_count, r.quarantined_count, r.statement_count, r.reused_count, " +
            "r.duration_ms, r.stages_json, r.error_summary, r.retry_of_run_id, r.executed_by, r.executed_at, r.completed_at, r.rolled_back_by, r.rolled_back_at, " +
            "r.trigger_kind, r.checkpoint_json, r.watermark_before, r.watermark_after, r.page_count, r.batch_count, r.resumed_from_run_id, r.error_category, r.retryable, " +
            "(r.status IN ('SUCCEEDED', 'PARTIAL') " +
                "AND (EXISTS(SELECT 1 FROM materialized_statements ms WHERE ms.run_id = r.id AND ms.active = TRUE) " +
                    "OR EXISTS(SELECT 1 FROM materialized_statements ms2 WHERE ms2.superseded_by_run_id = r.id)) " +
                "AND NOT EXISTS(SELECT 1 FROM materialization_runs r2 WHERE r2.plan_id = r.plan_id AND r2.id <> r.id " +
                    "AND r2.status IN ('SUCCEEDED', 'PARTIAL') " +
                    "AND (EXISTS(SELECT 1 FROM materialized_statements ms3 WHERE ms3.run_id = r2.id AND ms3.active = TRUE) " +
                        "OR EXISTS(SELECT 1 FROM materialized_statements ms4 WHERE ms4.superseded_by_run_id = r2.id)) " +
                    "AND (r2.executed_at > r.executed_at OR (r2.executed_at = r.executed_at AND r2.id > r.id)))" +
            ") AS rollback_available " +
            "FROM materialization_runs r";
    }

    private record PreparedBatch(
        String sourceFingerprint, boolean truncated, int processedCount, List<PreparedRecord> accepted,
        List<QuarantinePreview> quarantine, int statementCount, int reusedCount, List<String> recordHashes, List<MaterializationStage> stages,
        int pageCount, String watermarkAfter, Set<String> seenCandidateSubjects
    ) {}
}
