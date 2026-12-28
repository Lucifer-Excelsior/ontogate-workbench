// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.PlatformApiApplication;
import io.ontogate.ontology.changes.ChangeSetRequest;
import io.ontogate.ontology.changes.ChangeSetService;
import io.ontogate.ontology.collaboration.OntologyCollaborationException;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.BranchCommit;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.BranchCommitInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.BranchInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.EditLeaseInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.MergeConflictResolutionInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.MergeDecisionInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.MergeRequest;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.MergeRequestInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.OntologyBranch;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.TermDecisionInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.TermReviewBatch;
import io.ontogate.ontology.collaboration.OntologyCollaborationModels.TermReviewBatchInput;
import io.ontogate.ontology.collaboration.OntologyCollaborationService;
import io.ontogate.ontology.collaboration.OntologyCollaborationV2Service;
import io.ontogate.ontology.datasource.DataSourceModels.DataSource;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.document.DocumentCandidateService;
import io.ontogate.ontology.document.DocumentEvidenceService;
import io.ontogate.ontology.document.DocumentModels.ExtractionBatchDetail;
import io.ontogate.ontology.document.DocumentModels.SemanticCandidate;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.IdentityAccessService;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.security.VerifiedIdentity;

class OntoGateConcurrencyAndBaselineSchemaPostgresTest {
    @TempDir static Path tempDir;

    private static String baseUrl;
    private static String dbUser;
    private static String dbPassword;
    private static String schemaName;
    private static ConfigurableApplicationContext context;

    @BeforeAll
    static void startPostgresBackedContext() throws Exception {
        baseUrl = System.getenv().getOrDefault("ONTOLOGY_POSTGRES_TEST_URL", "jdbc:postgresql://127.0.0.1:5432/ontogate");
        dbUser = System.getenv().getOrDefault("ONTOLOGY_POSTGRES_TEST_USER", "ontogate");
        dbPassword = System.getenv().getOrDefault("ONTOLOGY_POSTGRES_TEST_PASSWORD", "ontogate-local-dev");
        schemaName = "og_pg_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        try (Connection conn = DriverManager.getConnection(baseUrl, dbUser, dbPassword);
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA \"" + schemaName + "\"");
        }

        String separator = baseUrl.contains("?") ? "&" : "?";
        String schemaScopedUrl = baseUrl + separator + "currentSchema=" + schemaName;

        context = new SpringApplicationBuilder(PlatformApiApplication.class)
            .run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=" + schemaScopedUrl,
                "--spring.datasource.username=" + dbUser,
                "--spring.datasource.password=" + dbPassword,
                "--spring.datasource.hikari.maximum-pool-size=8",
                "--spring.datasource.hikari.connection-timeout=5000",
                "--spring.flyway.enabled=true",
                "--spring.flyway.schemas=" + schemaName,
                "--spring.flyway.default-schema=" + schemaName,
                "--ontology.platform.dataset-directory=" + tempDir.resolve("tdb2").toAbsolutePath(),
                "--ontology.platform.release-directory=" + tempDir.resolve("releases").toAbsolutePath(),
                "--ontology.platform.materialization.scheduler-enabled=false",
                "--ontology.platform.reconciliation.scheduler-enabled=false"
            );
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (baseUrl != null && schemaName != null) {
            try (Connection conn = DriverManager.getConnection(baseUrl, dbUser, dbPassword);
                 Statement stmt = conn.createStatement()) {
                stmt.execute("DROP SCHEMA IF EXISTS \"" + schemaName + "\" CASCADE");
            }
        }
    }

    @Test
    void migratesSquashedV1BaselineCleanlyOnPostgreSql17AndSeparatesSchedulerPools() {
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        Integer migrations = jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success = TRUE", Integer.class);
        assertThat(migrations).isEqualTo(1);

        String version = jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE success = TRUE", String.class);
        assertThat(version).isEqualTo("1");

        Integer tableCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_type = 'BASE TABLE'",
            Integer.class, schemaName
        );
        assertThat(tableCount).isBetween(80, 95);

        // Every foreign-key constraint in the baseline schema must have a leading B-tree index
        List<String> unindexedFks = jdbc.queryForList(
            """
            SELECT c.conrelid::regclass::text || '(' || c.conname || ')'
            FROM pg_constraint c
            JOIN pg_namespace n ON n.oid = c.connamespace
            WHERE c.contype = 'f'
              AND n.nspname = ?
              AND NOT EXISTS (
                  SELECT 1
                  FROM pg_index i
                  WHERE i.indrelid = c.conrelid
                    AND i.indisvalid
                    AND i.indpred IS NULL
                    AND array_length(c.conkey, 1) <= i.indnkeyatts
                    AND (string_to_array(i.indkey::text, ' ')::smallint[])[1:array_length(c.conkey, 1)] = c.conkey
              )
            ORDER BY 1
            """,
            String.class, schemaName
        );
        assertThat(unindexedFks).as("All baseline foreign keys must have a leading B-tree index").isEmpty();

        // Verify primary @Scheduled TaskScheduler is decoupled from lease heartbeat ScheduledExecutorService
        TaskScheduler primaryScheduler = context.getBean(TaskScheduler.class);
        assertThat(primaryScheduler).isInstanceOf(ThreadPoolTaskScheduler.class);
        ThreadPoolTaskScheduler pool = (ThreadPoolTaskScheduler) primaryScheduler;
        assertThat(pool.getThreadNamePrefix()).isEqualTo("ontogate-scheduled-");

        ScheduledExecutorService leaseExecutor = context.getBean("materializationLeaseExecutor", ScheduledExecutorService.class);
        assertThat(leaseExecutor).isNotSameAs(primaryScheduler);
    }

    @Test
    void serializesConcurrentBranchCommitsWithoutOrphanRowsAndEnforcesActiveEditLeases() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        ProjectAccessService access = context.getBean(ProjectAccessService.class);
        OntologyCollaborationService collab = context.getBean(OntologyCollaborationService.class);
        OntologyCollaborationV2Service leases = context.getBean(OntologyCollaborationV2Service.class);
        ChangeSetService changes = context.getBean(ChangeSetService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        ObjectMapper json = context.getBean(ObjectMapper.class);

        Actor owner = new Actor("urn:user:pg-owner", "PG Owner", "urn:organization:local", "urn:tenant:local");
        Actor peer = new Actor("urn:user:pg-peer", "PG Peer", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-" + UUID.randomUUID().toString().substring(0, 6) + "#";

        ProjectState project = projects.create("PostgreSQL Concurrency Suite", ns, "en", owner, "PRACTICE");
        access.addMember(project.id(), owner, peer.id(), peer.displayName(), java.util.Set.of(ProjectRole.MODELER));

        OntologyBranch branch = collab.createBranch(project.id(), new BranchInput("feature-race", "Concurrent race check", project.revision()), owner);

        // Launch 2 concurrent commits against the same branch headRevision
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<String>> tasks = new ArrayList<>();
        for (int idx = 0; idx < 2; idx++) {
            final int workerIdx = idx;
            final Actor actor = workerIdx == 0 ? owner : peer;
            tasks.add(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                JsonNode op = json.readTree("""
                    {"op":"createEntity","entityType":"Class","iri":"%sConcurrentClass%d"}
                    """.formatted(ns, workerIdx));
                BranchCommit committed = collab.commit(
                    branch.id(),
                    new BranchCommitInput(project.revision(), "Concurrent commit " + workerIdx, List.of(op)),
                    actor
                );
                return committed.resultRevision();
            });
        }

        List<Future<String>> futures = tasks.stream().map(workers::submit).toList();
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        int successes = 0;
        int conflicts = 0;
        for (Future<String> f : futures) {
            try {
                assertThat(f.get(15, TimeUnit.SECONDS)).startsWith("sha256:");
                successes++;
            } catch (Exception ex) {
                Throwable cause = ex.getCause();
                assertThat(cause).isInstanceOf(OntologyCollaborationException.class);
                assertThat(((OntologyCollaborationException) cause).status()).isEqualTo(409);
                conflicts++;
            }
        }
        workers.shutdownNow();

        assertThat(successes).isEqualTo(1);
        assertThat(conflicts).isEqualTo(1);

        // Exactly 1 commit row must exist (zero orphan branch commits!)
        Integer commitRows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ontology_branch_commits WHERE branch_id = ?",
            Integer.class, branch.id()
        );
        assertThat(commitRows).isEqualTo(1);

        // Active edit lease held by owner must block peer's conflicting mainline ChangeSet with 409
        ProjectState head = projects.get(project.id());
        leases.acquireLease(project.id(), new EditLeaseInput(ns + "LeasedEntity", "TERM", null, head.revision(), 300), owner);

        JsonNode conflictingOp = json.readTree("""
            {"op":"createEntity","entityType":"Class","iri":"%sLeasedEntity"}
            """.formatted(ns));
        ChangeSetRequest peerCs = new ChangeSetRequest(
            "0.1", "urn:changeset:lease-conflict-" + UUID.randomUUID(), project.id(), head.revision(),
            json.createObjectNode().put("kind", "human"), java.time.Instant.now(), "Attempt leased write", List.of(conflictingOp)
        );
        assertThatThrownBy(() -> changes.apply(project.id(), peerCs, peer.id()))
            .isInstanceOf(OntologyCollaborationException.class)
            .extracting("status")
            .isEqualTo(409);

        // Bi-temporal open-ended & window-scoped updates execute cleanly on PostgreSQL TIMESTAMPTZ bindings
        List<JsonNode> btOps = List.of(
            json.readTree("""
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sriskTier"}
                """.formatted(ns)),
            json.readTree("""
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%ssupplier-1"}
                """.formatted(ns)),
            json.readTree("""
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","property":"%sriskTier","subject":"%ssupplier-1","value":"LOW","datatype":"http://www.w3.org/2001/XMLSchema#string","validFrom":"2026-01-01T00:00:00Z"}}
                """.formatted(ns, ns))
        );
        var appliedOpen = changes.apply(
            project.id(),
            new ChangeSetRequest(
                "0.1", "urn:changeset:pg-bt-open-" + UUID.randomUUID(), project.id(), head.revision(),
                json.createObjectNode().put("kind", "human"), java.time.Instant.now(), "Open-ended validity assertion", btOps
            ),
            owner.id()
        );
        assertThat(appliedOpen.revision()).startsWith("sha256:");

        // 12 concurrent review submissions (> Hikari pool size) must never self-deadlock
        // and must serialize under the project row lock so at most 1 PENDING review is created.
        var reviewService = context.getBean(io.ontogate.ontology.governance.ReviewService.class);
        int reviewThreads = 12;
        ExecutorService reviewPool = Executors.newFixedThreadPool(reviewThreads);
        CountDownLatch revReady = new CountDownLatch(reviewThreads);
        CountDownLatch revStart = new CountDownLatch(1);
        List<Future<Boolean>> revFutures = new java.util.ArrayList<>();
        for (int i = 0; i < reviewThreads; i++) {
            revFutures.add(reviewPool.submit(() -> {
                revReady.countDown();
                revStart.await();
                try {
                    reviewService.submit(project.id(), appliedOpen.revision(), owner.id());
                    return true;
                } catch (io.ontogate.ontology.governance.ReviewRejectedException rejected) {
                    return false;
                }
            }));
        }
        assertThat(revReady.await(10, TimeUnit.SECONDS)).isTrue();
        revStart.countDown();
        int createdReviews = 0;
        for (Future<Boolean> rf : revFutures) {
            if (Boolean.TRUE.equals(rf.get(20, TimeUnit.SECONDS))) createdReviews++;
        }
        reviewPool.shutdownNow();
        assertThat(createdReviews).isEqualTo(1);
        Integer pendingReviews = jdbc.queryForObject(
            "SELECT COUNT(*) FROM reviews WHERE project_id = ? AND revision = ? AND status = 'PENDING'",
            Integer.class, project.id(), appliedOpen.revision()
        );
        assertThat(pendingReviews).isEqualTo(1);

        // Two concurrent owners attempting mutual removal must serialize under FOR UPDATE so >= 1 OWNER remains.
        var accessService = context.getBean(io.ontogate.ontology.security.ProjectAccessService.class);
        Actor secondOwner = new Actor("urn:user:pg-owner-2-" + UUID.randomUUID(), "Second Owner");
        accessService.addMember(project.id(), owner, secondOwner.id(), secondOwner.displayName(),
            java.util.Set.of(io.ontogate.ontology.security.ProjectRole.OWNER));
        ExecutorService ownerPool = Executors.newFixedThreadPool(2);
        CountDownLatch ownReady = new CountDownLatch(2);
        CountDownLatch ownStart = new CountDownLatch(1);
        Future<Boolean> rem1 = ownerPool.submit(() -> {
            ownReady.countDown(); ownStart.await();
            try { accessService.removeMember(project.id(), owner, secondOwner.id()); return true; }
            catch (io.ontogate.ontology.security.AccessDeniedException e) { return false; }
        });
        Future<Boolean> rem2 = ownerPool.submit(() -> {
            ownReady.countDown(); ownStart.await();
            try { accessService.removeMember(project.id(), secondOwner, owner.id()); return true; }
            catch (io.ontogate.ontology.security.AccessDeniedException e) { return false; }
        });
        assertThat(ownReady.await(10, TimeUnit.SECONDS)).isTrue();
        ownStart.countDown();
        boolean r1Ok = rem1.get(15, TimeUnit.SECONDS);
        boolean r2Ok = rem2.get(15, TimeUnit.SECONDS);
        ownerPool.shutdownNow();
        assertThat(r1Ok && r2Ok).as("Mutual owner removal must never orphan project with 0 owners").isFalse();
        Integer remainingOwners = jdbc.queryForObject(
            "SELECT COUNT(*) FROM project_member_roles WHERE project_id = ? AND role = 'OWNER'",
            Integer.class, project.id()
        );
        assertThat(remainingOwners).isGreaterThanOrEqualTo(1);
    }

    @Test
    void serializesConcurrentMergeRequestCreationDecisionAndMergeWithoutStaleOverwrite() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        ProjectAccessService access = context.getBean(ProjectAccessService.class);
        OntologyCollaborationService collab = context.getBean(OntologyCollaborationService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        ObjectMapper json = context.getBean(ObjectMapper.class);

        Actor owner = new Actor("urn:user:pg-mr-owner-" + UUID.randomUUID(), "MR Owner", "urn:organization:local", "urn:tenant:local");
        Actor reviewer = new Actor("urn:user:pg-mr-reviewer-" + UUID.randomUUID(), "MR Reviewer", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-mr-" + UUID.randomUUID().toString().substring(0, 6) + "#";

        ProjectState project = projects.create("PostgreSQL MR Concurrency Suite", ns, "en", owner, "STANDARD");
        access.addMember(project.id(), owner, reviewer.id(), reviewer.displayName(), java.util.Set.of(ProjectRole.REVIEWER));

        OntologyBranch branch = collab.createBranch(project.id(), new BranchInput("feature-mr-race", "Concurrent MR lifecycle", project.revision()), owner);
        JsonNode branchOp = json.readTree("""
            {"op":"createEntity","entityType":"Class","iri":"%sMergedRaceClass"}
            """.formatted(ns));
        collab.commit(branch.id(), new BranchCommitInput(project.revision(), "Add class on branch", List.of(branchOp)), owner);

        int threads = 12;

        // Phase 1: 12 concurrent createMergeRequest calls on the same open branch -> exactly 1 open MR created
        ExecutorService createPool = Executors.newFixedThreadPool(threads);
        CountDownLatch createReady = new CountDownLatch(threads);
        CountDownLatch createStart = new CountDownLatch(1);
        List<Future<MergeRequest>> createFutures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            createFutures.add(createPool.submit(() -> {
                createReady.countDown();
                assertThat(createStart.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    return collab.createMergeRequest(branch.id(), new MergeRequestInput("Concurrent MR " + idx, "Race test"), owner);
                } catch (OntologyCollaborationException rejected) {
                    assertThat(rejected.status()).isIn(409, 422);
                    return null;
                }
            }));
        }
        assertThat(createReady.await(10, TimeUnit.SECONDS)).isTrue();
        createStart.countDown();
        List<MergeRequest> createdMrs = new ArrayList<>();
        for (Future<MergeRequest> f : createFutures) {
            MergeRequest mr = f.get(30, TimeUnit.SECONDS);
            if (mr != null) createdMrs.add(mr);
        }
        createPool.shutdownNow();

        assertThat(createdMrs).hasSize(1);
        Integer openMrRows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ontology_merge_requests WHERE branch_id = ? AND status NOT IN ('MERGED', 'REJECTED')",
            Integer.class, branch.id()
        );
        assertThat(openMrRows).isEqualTo(1);

        String mrId = createdMrs.getFirst().id();
        MergeRequest submitted = collab.submitMergeRequest(mrId, owner);
        assertThat(submitted.status()).isEqualTo("SUBMITTED");

        // Phase 2: 12 concurrent decideMergeRequest calls -> exactly 1 decision succeeds
        ExecutorService decidePool = Executors.newFixedThreadPool(threads);
        CountDownLatch decideReady = new CountDownLatch(threads);
        CountDownLatch decideStart = new CountDownLatch(1);
        List<Future<Boolean>> decideFutures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            decideFutures.add(decidePool.submit(() -> {
                decideReady.countDown();
                assertThat(decideStart.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    collab.decideMergeRequest(mrId, new MergeDecisionInput(true, "Approved " + idx), reviewer);
                    return true;
                } catch (OntologyCollaborationException rejected) {
                    assertThat(rejected.status()).isIn(409, 422);
                    return false;
                }
            }));
        }
        assertThat(decideReady.await(10, TimeUnit.SECONDS)).isTrue();
        decideStart.countDown();
        int decisionSuccesses = 0;
        for (Future<Boolean> f : decideFutures) {
            if (Boolean.TRUE.equals(f.get(30, TimeUnit.SECONDS))) decisionSuccesses++;
        }
        decidePool.shutdownNow();

        assertThat(decisionSuccesses).isEqualTo(1);
        String approvedStatus = jdbc.queryForObject(
            "SELECT status FROM ontology_merge_requests WHERE id = ?",
            String.class, mrId
        );
        assertThat(approvedStatus).isEqualTo("APPROVED");

        // Phase 3: 12 concurrent merge calls -> exactly 1 merge succeeds and final status stays MERGED (never STALE)
        ExecutorService mergePool = Executors.newFixedThreadPool(threads);
        CountDownLatch mergeReady = new CountDownLatch(threads);
        CountDownLatch mergeStart = new CountDownLatch(1);
        List<Future<Boolean>> mergeFutures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            mergeFutures.add(mergePool.submit(() -> {
                mergeReady.countDown();
                assertThat(mergeStart.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    collab.merge(mrId, owner);
                    return true;
                } catch (OntologyCollaborationException rejected) {
                    assertThat(rejected.status()).isIn(409, 422);
                    return false;
                }
            }));
        }
        assertThat(mergeReady.await(10, TimeUnit.SECONDS)).isTrue();
        mergeStart.countDown();
        int mergeSuccesses = 0;
        for (Future<Boolean> f : mergeFutures) {
            if (Boolean.TRUE.equals(f.get(30, TimeUnit.SECONDS))) mergeSuccesses++;
        }
        mergePool.shutdownNow();

        assertThat(mergeSuccesses).isEqualTo(1);
        String finalMrStatus = jdbc.queryForObject(
            "SELECT status FROM ontology_merge_requests WHERE id = ?",
            String.class, mrId
        );
        assertThat(finalMrStatus).isEqualTo("MERGED");
        String finalBranchStatus = jdbc.queryForObject(
            "SELECT status FROM ontology_branches WHERE id = ?",
            String.class, branch.id()
        );
        assertThat(finalBranchStatus).isEqualTo("MERGED");
    }

    @Test
    void serializesConcurrentTermReviewDecisionsAndCandidateMergesUnderPostgreSql17() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        ProjectAccessService access = context.getBean(ProjectAccessService.class);
        ChangeSetService changes = context.getBean(ChangeSetService.class);
        OntologyCollaborationService collab = context.getBean(OntologyCollaborationService.class);
        DocumentEvidenceService documents = context.getBean(DocumentEvidenceService.class);
        DocumentCandidateService documentCandidates = context.getBean(DocumentCandidateService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        ObjectMapper json = context.getBean(ObjectMapper.class);

        Actor owner = new Actor("urn:user:pg-term-owner-" + UUID.randomUUID(), "Term Owner", "urn:organization:local", "urn:tenant:local");
        Actor reviewer = new Actor("urn:user:pg-term-reviewer-" + UUID.randomUUID(), "Term Reviewer", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-term-" + UUID.randomUUID().toString().substring(0, 6) + "#";

        ProjectState project = projects.create("PostgreSQL Term And Candidate Concurrency", ns, "en", owner, "STANDARD");
        access.addMember(project.id(), owner, reviewer.id(), reviewer.displayName(), java.util.Set.of(ProjectRole.REVIEWER));

        JsonNode createClassOp = json.readTree("""
            {"op":"createEntity","entityType":"Class","iri":"%sConcurrentTerm"}
            """.formatted(ns));
        ProjectState updated = changes.apply(
            project.id(),
            new ChangeSetRequest(
                "0.1", "urn:changeset:pg-term-" + UUID.randomUUID(), project.id(), project.revision(),
                json.createObjectNode().put("kind", "human"), java.time.Instant.now(), "Add class for term review", List.of(createClassOp)
            ),
            owner.id()
        );

        TermReviewBatch batch = collab.createTermReviewBatch(
            project.id(),
            new TermReviewBatchInput(null, "Concurrent Term Batch", "Term concurrency check", updated.revision(), List.of(ns + "ConcurrentTerm")),
            owner
        );
        collab.submitTermReviewBatch(batch.id(), owner);

        int threads = 12;

        // Phase 1: 12 concurrent decideTermReviewBatch calls -> exactly 1 succeeds
        ExecutorService termPool = Executors.newFixedThreadPool(threads);
        CountDownLatch termReady = new CountDownLatch(threads);
        CountDownLatch termStart = new CountDownLatch(1);
        List<Future<Boolean>> termFutures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            termFutures.add(termPool.submit(() -> {
                termReady.countDown();
                assertThat(termStart.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    collab.decideTermReviewBatch(batch.id(), new TermDecisionInput(true, "Approved " + idx), reviewer);
                    return true;
                } catch (OntologyCollaborationException rejected) {
                    assertThat(rejected.status()).isIn(409, 422);
                    return false;
                }
            }));
        }
        assertThat(termReady.await(10, TimeUnit.SECONDS)).isTrue();
        termStart.countDown();
        int termDecisionSuccesses = 0;
        for (Future<Boolean> f : termFutures) {
            if (Boolean.TRUE.equals(f.get(30, TimeUnit.SECONDS))) termDecisionSuccesses++;
        }
        termPool.shutdownNow();

        assertThat(termDecisionSuccesses).isEqualTo(1);
        String finalTermStatus = jdbc.queryForObject(
            "SELECT status FROM ontology_term_review_batches WHERE id = ?",
            String.class, batch.id()
        );
        assertThat(finalTermStatus).isEqualTo("APPROVED");

        // Phase 2: 12 concurrent document candidate merges on the same source candidate -> exactly 1 succeeds
        MockMultipartFile specFile = new MockMultipartFile(
            "file", "spec.md", "text/markdown",
            "Package contains Module.\nModule contains Component.\n".getBytes(StandardCharsets.UTF_8)
        );
        String docId = documents.upload(project.id(), null, "Candidate Merge Spec", "en", specFile, owner).asset().id();
        documents.parse(docId, 0, owner);
        ExtractionBatchDetail extracted = documentCandidates.extract(docId, Map.of(), owner);
        List<SemanticCandidate> classCandidates = extracted.candidates().stream()
            .filter(c -> "CLASS".equals(c.candidateType()))
            .toList();
        assertThat(classCandidates.size()).isGreaterThanOrEqualTo(2);
        String sourceCandidateId = classCandidates.get(0).id();
        String targetCandidateId = classCandidates.get(1).id();

        ExecutorService mergePool = Executors.newFixedThreadPool(threads);
        CountDownLatch mergeReady = new CountDownLatch(threads);
        CountDownLatch mergeStart = new CountDownLatch(1);
        List<Future<Boolean>> mergeFutures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            mergeFutures.add(mergePool.submit(() -> {
                mergeReady.countDown();
                assertThat(mergeStart.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    documentCandidates.merge(sourceCandidateId, targetCandidateId, owner);
                    return true;
                } catch (AccessDeniedException rejected) {
                    assertThat(rejected.status()).isIn(409, 422);
                    return false;
                }
            }));
        }
        assertThat(mergeReady.await(10, TimeUnit.SECONDS)).isTrue();
        mergeStart.countDown();
        int candidateMergeSuccesses = 0;
        for (Future<Boolean> f : mergeFutures) {
            if (Boolean.TRUE.equals(f.get(30, TimeUnit.SECONDS))) candidateMergeSuccesses++;
        }
        mergePool.shutdownNow();

        assertThat(candidateMergeSuccesses).isEqualTo(1);
        Integer activeMerges = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_candidate_merges WHERE source_candidate_id = ? AND undone_at IS NULL",
            Integer.class, sourceCandidateId
        );
        assertThat(activeMerges).isEqualTo(1);
    }

    @Test
    void serializesRace8MergeConflictResolutionVsSubmissionAndRace9DataSourceDeleteVsDocumentUploadOnPg17() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        ChangeSetService changes = context.getBean(ChangeSetService.class);
        OntologyCollaborationService collab = context.getBean(OntologyCollaborationService.class);
        DataSourceService dataSources = context.getBean(DataSourceService.class);
        DocumentEvidenceService documents = context.getBean(DocumentEvidenceService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        ObjectMapper json = context.getBean(ObjectMapper.class);

        Actor owner = new Actor("urn:user:pg-race89-owner-" + UUID.randomUUID(), "Race89 Owner", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-race89-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        ProjectState project = projects.create("PostgreSQL Race 8 & 9 Suite", ns, "en", owner, "STANDARD");

        // Create base concept with rdfs:label so branch & mainline can diverge on the exact same semantic slot
        ProjectState rev1 = changes.apply(
            project.id(),
            new ChangeSetRequest(
                "0.1", "urn:changeset:race8-init-" + UUID.randomUUID(), project.id(), project.revision(),
                json.createObjectNode().put("kind", "human"), java.time.Instant.now(), "Create concept",
                List.of(
                    json.readTree("{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sRaceConcept\"}".formatted(ns)),
                    json.readTree("{\"op\":\"setAnnotation\",\"iri\":\"%sRaceConcept\",\"predicate\":\"http://www.w3.org/2000/01/rdf-schema#label\",\"value\":\"Initial\",\"language\":\"en\"}".formatted(ns))
                )
            ),
            owner.id()
        );

        OntologyBranch branch = collab.createBranch(project.id(), new BranchInput("race8-branch", "Race 8 branch", rev1.revision()), owner);
        collab.commit(
            branch.id(),
            new BranchCommitInput(
                rev1.revision(), "Branch label edit",
                List.of(json.readTree("{\"op\":\"setAnnotation\",\"iri\":\"%sRaceConcept\",\"predicate\":\"http://www.w3.org/2000/01/rdf-schema#label\",\"value\":\"Branch Value\",\"language\":\"en\"}".formatted(ns)))
            ),
            owner
        );
        changes.apply(
            project.id(),
            new ChangeSetRequest(
                "0.1", "urn:changeset:race8-main-" + UUID.randomUUID(), project.id(), rev1.revision(),
                json.createObjectNode().put("kind", "human"), java.time.Instant.now(), "Mainline label edit",
                List.of(json.readTree("{\"op\":\"setAnnotation\",\"iri\":\"%sRaceConcept\",\"predicate\":\"http://www.w3.org/2000/01/rdf-schema#label\",\"value\":\"Mainline Value\",\"language\":\"en\"}".formatted(ns)))
            ),
            owner.id()
        );

        MergeRequest blockedMr = collab.createMergeRequest(branch.id(), new MergeRequestInput("Race 8 Conflict MR", "Concurrent resolve vs submit"), owner);
        assertThat(blockedMr.status()).isEqualTo("BLOCKED");
        assertThat(blockedMr.evidence().conflicts()).hasSize(1);
        String conflictKey = blockedMr.evidence().conflicts().getFirst().conflictKey();

        // Pre-resolve once to DRAFT with KEEP_BRANCH, then race 6 submitMergeRequest threads vs 6 resolveMergeConflict (KEEP_TARGET) threads
        MergeRequest draftMr = collab.resolveMergeConflict(
            blockedMr.id(),
            new MergeConflictResolutionInput(conflictKey, "KEEP_BRANCH", null, "Baseline resolution"),
            owner
        );
        assertThat(draftMr.status()).isEqualTo("DRAFT");

        int threads = 12;
        ExecutorService race8Pool = Executors.newFixedThreadPool(threads);
        CountDownLatch race8Ready = new CountDownLatch(threads);
        CountDownLatch race8Start = new CountDownLatch(1);
        List<Future<String>> race8Futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            race8Futures.add(race8Pool.submit(() -> {
                race8Ready.countDown();
                assertThat(race8Start.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    if (idx % 2 == 0) {
                        collab.submitMergeRequest(blockedMr.id(), owner);
                        return "SUBMIT_OK";
                    }
                    collab.resolveMergeConflict(
                        blockedMr.id(),
                        new MergeConflictResolutionInput(conflictKey, "KEEP_TARGET", null, "Concurrent resolve " + idx),
                        owner
                    );
                    return "RESOLVE_OK";
                } catch (OntologyCollaborationException expected) {
                    assertThat(expected.status()).isIn(409, 422);
                    return "CONFLICT_" + expected.status();
                }
            }));
        }
        assertThat(race8Ready.await(10, TimeUnit.SECONDS)).isTrue();
        race8Start.countDown();

        int submitSuccesses = 0;
        int resolveSuccesses = 0;
        for (Future<String> f : race8Futures) {
            String outcome = f.get(30, TimeUnit.SECONDS);
            if ("SUBMIT_OK".equals(outcome)) submitSuccesses++;
            else if ("RESOLVE_OK".equals(outcome)) resolveSuccesses++;
        }
        race8Pool.shutdownNow();

        assertThat(submitSuccesses + resolveSuccesses).isGreaterThanOrEqualTo(1);
        assertThat(submitSuccesses).isLessThanOrEqualTo(1);

        // Zero leaked resolutions: persisted resolution row count is exactly 1 and matches the MR evidence snapshot
        var persistedResolutions = collab.mergeConflictResolutions(blockedMr.id(), owner);
        assertThat(persistedResolutions).hasSize(1);
        MergeRequest finalMr = collab.mergeRequests(project.id(), owner).stream()
            .filter(mr -> mr.id().equals(blockedMr.id()))
            .findFirst()
            .orElseThrow();
        assertThat(finalMr.evidence().conflicts()).hasSize(1);
        assertThat(finalMr.evidence().conflicts().getFirst().resolution()).isNotNull();
        assertThat(finalMr.evidence().conflicts().getFirst().resolution().strategy())
            .as("Persisted ontology_merge_resolutions row must never diverge from MR evidence snapshot")
            .isEqualTo(persistedResolutions.getFirst().strategy());

        // Race 9: 12-thread concurrent DELETE /data-sources vs POST /documents referencing the same dataSourceId
        Integer fkCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.table_constraints tc " +
            "JOIN information_schema.key_column_usage kcu ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema " +
            "WHERE tc.table_schema = ? AND tc.table_name = 'document_assets' AND tc.constraint_type = 'FOREIGN KEY' AND kcu.column_name = 'data_source_id'",
            Integer.class, schemaName
        );
        assertThat(fkCount).isGreaterThanOrEqualTo(1);

        DataSource raceDs = dataSources.create(
            "Race 9 DataSource " + UUID.randomUUID().toString().substring(0, 6),
            "DOCUMENT", "RESEARCH", List.of("race9"), "MOCK", null, "Race 9 target", "{}", owner
        );
        ExecutorService race9Pool = Executors.newFixedThreadPool(threads);
        CountDownLatch race9Ready = new CountDownLatch(threads);
        CountDownLatch race9Start = new CountDownLatch(1);
        List<Future<String>> race9Futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            race9Futures.add(race9Pool.submit(() -> {
                race9Ready.countDown();
                assertThat(race9Start.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    if (idx % 2 == 0) {
                        dataSources.delete(raceDs.id(), owner);
                        return "DELETE_OK";
                    }
                    MockMultipartFile docFile = new MockMultipartFile(
                        "file", "race9-" + idx + ".txt", "text/plain",
                        ("Race 9 evidence content unique payload " + idx).getBytes(StandardCharsets.UTF_8)
                    );
                    documents.upload(project.id(), raceDs.id(), "Race 9 Doc " + idx, "en", docFile, owner);
                    return "UPLOAD_OK";
                } catch (AccessDeniedException expected) {
                    assertThat(expected.status()).isIn(403, 404, 409);
                    return "REJECTED_" + expected.status();
                }
            }));
        }
        assertThat(race9Ready.await(10, TimeUnit.SECONDS)).isTrue();
        race9Start.countDown();

        int deleteSuccesses = 0;
        int uploadSuccesses = 0;
        for (Future<String> f : race9Futures) {
            String outcome = f.get(30, TimeUnit.SECONDS);
            if ("DELETE_OK".equals(outcome)) deleteSuccesses++;
            else if ("UPLOAD_OK".equals(outcome)) uploadSuccesses++;
        }
        race9Pool.shutdownNow();

        Integer dsRemaining = jdbc.queryForObject(
            "SELECT COUNT(*) FROM data_sources WHERE id = ?",
            Integer.class, raceDs.id()
        );
        Integer docsLinked = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_assets WHERE data_source_id = ?",
            Integer.class, raceDs.id()
        );
        Integer orphanDocs = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_assets d WHERE d.data_source_id IS NOT NULL " +
            "AND NOT EXISTS (SELECT 1 FROM data_sources s WHERE s.id = d.data_source_id)",
            Integer.class
        );
        assertThat(orphanDocs).isZero();
        if (deleteSuccesses == 1) {
            assertThat(dsRemaining).isZero();
            assertThat(docsLinked).isZero();
            assertThat(uploadSuccesses).isZero();
        } else {
            assertThat(deleteSuccesses).isZero();
            assertThat(dsRemaining).isEqualTo(1);
            assertThat(uploadSuccesses).isGreaterThanOrEqualTo(1);
            assertThat(docsLinked).isEqualTo(uploadSuccesses);
        }
    }

    @Test
    void preventsRemovedMemberFromCommittingInFlightWritesUnderPostgreSql17() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        ProjectAccessService access = context.getBean(ProjectAccessService.class);
        OntologyImportService imports = context.getBean(OntologyImportService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        ObjectMapper json = context.getBean(ObjectMapper.class);

        String port = context.getEnvironment().getProperty("local.server.port");
        assertThat(port).isNotBlank();
        String apiBase = "http://127.0.0.1:" + port + "/api/v1";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        Actor owner = new Actor("urn:user:pg-race5a-owner-" + UUID.randomUUID(), "Race5a Owner", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-race5a-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        ProjectState project = projects.create("PostgreSQL Race 5a Member Removal TOCTOU", ns, "en", owner, "PRACTICE");

        // Phase 1: Reproduce race5a across 5 trials (15-op gated ChangeSet POST vs DELETE /members/{victim})
        for (int trial = 0; trial < 5; trial++) {
            String victimId = "urn:user:pg-race5a-victim-" + trial + "-" + UUID.randomUUID();
            access.addMember(project.id(), owner, victimId, "Victim " + trial, java.util.Set.of(ProjectRole.MODELER));
            ProjectState head = projects.get(project.id());

            List<Map<String, Object>> ops = new ArrayList<>();
            for (int c = 0; c < 15; c++) {
                ops.add(Map.of("op", "createEntity", "entityType", "Class", "iri", ns + "Race5aT" + trial + "C" + c));
            }
            String body = json.writeValueAsString(Map.of(
                "specVersion", "0.1",
                "id", "urn:changeset:race5a-" + trial + "-" + UUID.randomUUID(),
                "projectId", project.id(),
                "baseRevision", head.revision(),
                "source", Map.of("kind", "human", "actorId", victimId),
                "createdAt", Instant.now().toString(),
                "message", "Race5a gated commit trial " + trial,
                "operations", ops
            ));

            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            final long delayMs = trial * 3L;
            Future<Integer> writeStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/changesets?enforceGate=true")
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", victimId)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            Future<Integer> removeStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                if (delayMs > 0) Thread.sleep(delayMs);
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8)
                            + "/members/" + URLEncoder.encode(victimId, StandardCharsets.UTF_8))
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", owner.id())
                    .DELETE()
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int ws = writeStatus.get(30, TimeUnit.SECONDS);
            int rs = removeStatus.get(30, TimeUnit.SECONDS);
            pair.shutdownNow();

            assertThat(rs).isEqualTo(204);
            assertThat(ws).isIn(201, 403, 409);
        }

        Integer postRemovalChangeSets = jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM audit_events cs
            JOIN audit_events rm ON rm.project_id = cs.project_id
              AND rm.event_type = 'member.removed'
              AND rm.subject_id = cs.actor_id
            WHERE cs.project_id = ?
              AND cs.event_type = 'changeset.applied'
              AND cs.occurred_at > rm.occurred_at
            """,
            Integer.class, project.id()
        );
        assertThat(postRemovalChangeSets)
            .as("Removed MODELER must NEVER commit a changeset after member.removed")
            .isZero();

        // Phase 2: Race gated OntologyImportService.merge vs ProjectAccessService.removeMember across 3 trials
        for (int trial = 0; trial < 3; trial++) {
            Actor importVictim = new Actor("urn:user:pg-race5a-imp-" + trial + "-" + UUID.randomUUID(), "Import Victim", "urn:organization:local", "urn:tenant:local");
            access.addMember(project.id(), owner, importVictim.id(), importVictim.displayName(), java.util.Set.of(ProjectRole.MODELER));
            ProjectState head = projects.get(project.id());
            StringBuilder ttl = new StringBuilder("@prefix ex: <" + ns + "> . @prefix owl: <http://www.w3.org/2002/07/owl#> .\n");
            for (int c = 0; c < 10; c++) {
                ttl.append("ex:ImpT").append(trial).append("C").append(c).append(" a owl:Class .\n");
            }
            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            final long delayMs = trial * 2L;
            Future<String> impFuture = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    imports.merge(project.id(), "TURTLE", ttl.toString(), head.revision(), "MERGE", true, importVictim);
                    return "IMPORT_OK";
                } catch (AccessDeniedException denied) {
                    assertThat(denied.status()).isEqualTo(403);
                    return "IMPORT_DENIED";
                }
            });
            Future<String> remFuture = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                if (delayMs > 0) Thread.sleep(delayMs);
                access.removeMember(project.id(), owner, importVictim.id());
                return "REMOVE_OK";
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(remFuture.get(30, TimeUnit.SECONDS)).isEqualTo("REMOVE_OK");
            assertThat(impFuture.get(30, TimeUnit.SECONDS)).isIn("IMPORT_OK", "IMPORT_DENIED");
            pair.shutdownNow();
        }

        Integer postRemovalImports = jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM audit_events imp
            JOIN audit_events rm ON rm.project_id = imp.project_id
              AND rm.event_type = 'member.removed'
              AND rm.subject_id = imp.actor_id
            WHERE imp.project_id = ?
              AND imp.event_type = 'ontology.imported'
              AND imp.occurred_at > rm.occurred_at
            """,
            Integer.class, project.id()
        );
        assertThat(postRemovalImports)
            .as("Removed MODELER must NEVER commit an RDF import after member.removed")
            .isZero();
    }

    @Test
    void serializesDocumentArchiveVsExtractionBatchCreationUnderPostgreSql17() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        DocumentEvidenceService documents = context.getBean(DocumentEvidenceService.class);
        DocumentCandidateService documentCandidates = context.getBean(DocumentCandidateService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

        Actor owner = new Actor("urn:user:pg-race7-owner-" + UUID.randomUUID(), "Race7 Owner", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-race7-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        ProjectState project = projects.create("PostgreSQL Race 7 Archive vs Extract", ns, "en", owner, "STANDARD");

        MockMultipartFile md = new MockMultipartFile(
            "file", "race7.md", "text/markdown",
            "# Equipment\n\nDevice contains Sensor.\nDevice must have SerialNumber.\n".getBytes(StandardCharsets.UTF_8)
        );
        String docId = documents.upload(project.id(), null, "Race 7 Document", "en", md, owner).asset().id();
        documents.parse(docId, 0, owner);

        // 10-thread barrier: 3 ARCHIVE + 7 EXTRACT
        int totalThreads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch ready = new CountDownLatch(totalThreads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < totalThreads; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                if (idx < 3) {
                    documents.archive(docId, owner);
                    return "ARCHIVE_OK";
                }
                try {
                    documentCandidates.extract(docId, Map.of(), owner);
                    return "EXTRACT_OK";
                } catch (AccessDeniedException expected) {
                    assertThat(expected.status()).isIn(409, 422);
                    return "EXTRACT_REJECTED_" + expected.status();
                }
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        int archiveSuccesses = 0;
        int extractSuccesses = 0;
        int extractRejections = 0;
        for (Future<String> f : futures) {
            String outcome = f.get(30, TimeUnit.SECONDS);
            if ("ARCHIVE_OK".equals(outcome)) archiveSuccesses++;
            else if ("EXTRACT_OK".equals(outcome)) extractSuccesses++;
            else if (outcome.startsWith("EXTRACT_REJECTED_")) extractRejections++;
        }
        pool.shutdownNow();

        assertThat(archiveSuccesses).isEqualTo(3);
        assertThat(extractSuccesses + extractRejections).isEqualTo(7);

        String finalDocStatus = jdbc.queryForObject(
            "SELECT status FROM document_assets WHERE id = ?",
            String.class, docId
        );
        assertThat(finalDocStatus).isEqualTo("ARCHIVED");

        OffsetDateTime firstArchiveAt = jdbc.queryForObject(
            "SELECT MIN(occurred_at) FROM audit_events WHERE project_id = ? AND subject_id = ? AND event_type = 'document.archived'",
            OffsetDateTime.class, project.id(), docId
        );
        assertThat(firstArchiveAt).isNotNull();

        Integer postArchiveBatches = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_extraction_batches WHERE document_id = ? AND created_at > ?",
            Integer.class, docId, firstArchiveAt
        );
        assertThat(postArchiveBatches)
            .as("Zero extraction batches may commit after document archival")
            .isZero();

        Integer postArchiveAuditExtracts = jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_events WHERE project_id = ? AND event_type = 'document.candidates-extracted' AND occurred_at > ?",
            Integer.class, project.id(), firstArchiveAt
        );
        assertThat(postArchiveAuditExtracts)
            .as("Zero document.candidates-extracted audit events may occur after document archival")
            .isZero();

        // Any subsequent extraction attempt on the ARCHIVED document must fail cleanly with 0 rows added
        Integer batchCountBefore = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_extraction_batches WHERE document_id = ?",
            Integer.class, docId
        );
        assertThatThrownBy(() -> documentCandidates.extract(docId, Map.of(), owner))
            .isInstanceOf(AccessDeniedException.class)
            .satisfies(err -> assertThat(((AccessDeniedException) err).status()).isIn(409, 422));
        Integer batchCountAfter = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_extraction_batches WHERE document_id = ?",
            Integer.class, docId
        );
        assertThat(batchCountAfter).isEqualTo(batchCountBefore);
    }

    @Test
    void enforcesSessionTouchRowLockBoundariesUnderPostgreSql17() throws Exception {
        IdentityAccessService identity = context.getBean(IdentityAccessService.class);
        PlatformTransactionManager txManager = context.getBean(PlatformTransactionManager.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String tenantId = "urn:tenant:pg-lock-" + suffix;
        String orgId = "urn:org:pg-lock-" + suffix;
        String userId = "urn:user:pg-lock-" + suffix;
        OffsetDateTime created = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);

        jdbc.update("INSERT INTO identity_tenants(id,name,slug,status,created_at) VALUES(?,?,?,'ACTIVE',?)",
            tenantId, "PG Lock Tenant", "pg-lock-" + suffix, created);
        jdbc.update("INSERT INTO identity_organizations(id,tenant_id,name,slug,status,created_at) VALUES(?,?,?,?,'ACTIVE',?)",
            orgId, tenantId, "PG Lock Org", "pg-lock-org-" + suffix, created);
        jdbc.update("INSERT INTO identity_users(id,email,display_name,auth_source,status,created_at,updated_at) VALUES(?,?,?,'LOCAL','ACTIVE',?,?)",
            userId, "pg-lock-" + suffix + "@example.invalid", "PG Lock User", created, created);
        jdbc.update("INSERT INTO identity_organization_memberships(organization_id,user_id,status,joined_at) VALUES(?,?,'ACTIVE',?)",
            orgId, userId, created);

        for (String scenario : List.of("REVOKE", "IDLE", "ABSOLUTE", "VALID")) {
            String sid = "urn:session:pg-lock-" + scenario.toLowerCase(java.util.Locale.ROOT) + "-" + suffix;
            String rawToken = "pg-lock-token-" + scenario + "-" + UUID.randomUUID();
            String tokenHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8))
            );
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Instant lastSeen = now.minusSeconds(120);
            Instant expiresAt = "ABSOLUTE".equals(scenario) ? now.plusMillis(1200) : now.plusSeconds(3600);
            Instant idleExpiresAt = "IDLE".equals(scenario) ? now.plusMillis(1200) : now.plusSeconds(300);

            jdbc.update(
                "INSERT INTO identity_sessions(id,user_id,organization_id,tenant_id,token_sha256,created_at,last_seen_at,expires_at,idle_expires_at,revoked_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,NULL)",
                sid, userId, orgId, tenantId, tokenHash, created,
                lastSeen.atOffset(ZoneOffset.UTC), expiresAt.atOffset(ZoneOffset.UTC), idleExpiresAt.atOffset(ZoneOffset.UTC)
            );

            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch writerLocked = new CountDownLatch(1);
            CountDownLatch releaseWriter = new CountDownLatch(1);
            AtomicInteger writerPid = new AtomicInteger(-1);
            Future<?> writer = null;
            Future<VerifiedIdentity> authFuture = null;
            try {
                writer = pair.submit(() -> {
                    TransactionTemplate tx = new TransactionTemplate(txManager);
                    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
                    tx.setTimeout(10);
                    tx.executeWithoutResult(status -> {
                        Integer pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                        writerPid.set(pid == null ? -1 : pid);
                        int updated = "REVOKE".equals(scenario)
                            ? jdbc.update("UPDATE identity_sessions SET revoked_at = ? WHERE id = ?",
                                Instant.now().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC), sid)
                            : jdbc.update("UPDATE identity_sessions SET last_seen_at = last_seen_at WHERE id = ?", sid);
                        assertThat(updated).isEqualTo(1);
                        writerLocked.countDown();
                        try {
                            assertThat(releaseWriter.await(10, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ie);
                        }
                    });
                });

                assertThat(writerLocked.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(writerPid.get()).isPositive();

                authFuture = pair.submit(() -> identity.authenticateSession(rawToken));

                // Prove on real PostgreSQL 17 that authenticateSession is blocked on writerPid's row lock
                long blockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean observedBlocked = false;
                while (System.nanoTime() < blockDeadline) {
                    Integer waiters = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))",
                        Integer.class, writerPid.get()
                    );
                    if (waiters != null && waiters > 0) {
                        observedBlocked = true;
                        break;
                    }
                    Thread.sleep(10);
                }
                assertThat(observedBlocked)
                    .as("Expected PG17 pg_blocking_pids to show authenticateSession waiting on writerPid for scenario %s", scenario)
                    .isTrue();

                if ("IDLE".equals(scenario) || "ABSOLUTE".equals(scenario)) {
                    Instant expiryTarget = ("IDLE".equals(scenario) ? idleExpiresAt : expiresAt).plusMillis(100);
                    while (Instant.now().isBefore(expiryTarget)) {
                        Thread.sleep(20);
                    }
                }

                releaseWriter.countDown();
                writer.get(10, TimeUnit.SECONDS);
                VerifiedIdentity result = authFuture.get(10, TimeUnit.SECONDS);

                record SessionRow(Instant lastSeen, Instant idleExpires, Instant revoked) {}
                SessionRow after = jdbc.queryForObject(
                    "SELECT last_seen_at, idle_expires_at, revoked_at FROM identity_sessions WHERE id = ?",
                    (rs, row) -> {
                        OffsetDateTime revoked = rs.getObject("revoked_at", OffsetDateTime.class);
                        return new SessionRow(
                            rs.getObject("last_seen_at", OffsetDateTime.class).toInstant(),
                            rs.getObject("idle_expires_at", OffsetDateTime.class).toInstant(),
                            revoked == null ? null : revoked.toInstant()
                        );
                    },
                    sid
                );
                assertThat(after).isNotNull();
                Instant afterLastSeen = after.lastSeen();
                Instant afterIdle = after.idleExpires();
                Instant afterRevoked = after.revoked();

                if ("VALID".equals(scenario)) {
                    assertThat(result).isNotNull();
                    assertThat(result.actorId()).isEqualTo(userId);
                    assertThat(afterLastSeen).isAfter(lastSeen);
                    assertThat(afterIdle).isAfter(idleExpiresAt);
                    assertThat(afterRevoked).isNull();
                } else {
                    assertThat(result)
                        .as("Session must be rejected after PG17 row lock wait in scenario %s", scenario)
                        .isNull();
                    assertThat(afterLastSeen).isEqualTo(lastSeen);
                    assertThat(afterIdle).isEqualTo(idleExpiresAt);
                    if ("REVOKE".equals(scenario)) {
                        assertThat(afterRevoked).isNotNull();
                    } else {
                        assertThat(afterRevoked).isNull();
                    }
                }
            } finally {
                releaseWriter.countDown();
                if (authFuture != null && !authFuture.isDone()) authFuture.cancel(true);
                if (writer != null && !writer.isDone()) writer.cancel(true);
                pair.shutdownNow();
            }
        }
    }

    @Test
    void preventsDeadlocksAndMemberRemovalToctouAcrossWorkbenchEditLeasesAndQualityUnderPostgreSql17() throws Exception {
        ProjectService projects = context.getBean(ProjectService.class);
        ProjectAccessService access = context.getBean(ProjectAccessService.class);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        ObjectMapper json = context.getBean(ObjectMapper.class);

        String port = context.getEnvironment().getProperty("local.server.port");
        assertThat(port).isNotBlank();
        String apiBase = "http://127.0.0.1:" + port + "/api/v1";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        String tag = UUID.randomUUID().toString().substring(0, 6);
        Actor owner = new Actor("urn:user:pg-member-race-owner-" + tag, "Member Race Owner", "urn:organization:local", "urn:tenant:local");
        String ns = "https://w3id.org/ontogate-workbench/test/pg-member-race-" + tag + "#";
        ProjectState project = projects.create("PostgreSQL Member Removal Lock Ordering", ns, "en", owner, "PRACTICE");

        // 1) DELETE /members/{victim} vs PUT /ontology-workbench-session (fresh insert + existing update rounds)
        // Must incur zero PG17 40P01 deadlocks (HTTP 500) and leave zero orphan workbench session rows.
        for (int round = 0; round < 12; round++) {
            String victimId = "urn:user:pg-wb-victim-" + round + "-" + tag;
            access.addMember(project.id(), owner, victimId, "WB Victim " + round, java.util.Set.of(ProjectRole.MODELER));
            if (round % 2 == 1) {
                String seedBody = json.writeValueAsString(Map.of(
                    "draft", Map.of("selectedTab", "classes", "seedRound", round),
                    "redoRevisions", List.of()
                ));
                HttpRequest seedReq = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/ontology-workbench-session")
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", victimId)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(seedBody, StandardCharsets.UTF_8))
                    .build();
                assertThat(http.send(seedReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode())
                    .isEqualTo(200);
            }

            String wbBody = json.writeValueAsString(Map.of(
                "draft", Map.of("selectedTab", "properties", "round", round),
                "redoRevisions", List.of()
            ));
            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> saveStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/ontology-workbench-session")
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", victimId)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(wbBody, StandardCharsets.UTF_8))
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            Future<Integer> deleteStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8)
                            + "/members/" + URLEncoder.encode(victimId, StandardCharsets.UTF_8))
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", owner.id())
                    .DELETE()
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int wbCode = saveStatus.get(30, TimeUnit.SECONDS);
            int delCode = deleteStatus.get(30, TimeUnit.SECONDS);
            pair.shutdownNow();

            assertThat(delCode)
                .as("DELETE /members must never fail with PG17 deadlock (500) in round %d", round)
                .isEqualTo(204);
            assertThat(wbCode)
                .as("PUT /ontology-workbench-session must serialize cleanly (200 or 403, never 500) in round %d", round)
                .isIn(200, 403);

            Integer orphanSessions = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ontology_workbench_sessions WHERE project_id = ? AND actor_id = ?",
                Integer.class, project.id(), victimId
            );
            assertThat(orphanSessions)
                .as("Zero orphan workbench session rows may remain for removed victim in round %d", round)
                .isZero();
        }

        // 2) DELETE /members/{victim} vs POST /ontology-edit-leases
        // Must leave zero orphan ACTIVE leases and never block subsequent OWNER ChangeSets with HTTP 409.
        for (int round = 0; round < 10; round++) {
            String victimId = "urn:user:pg-lease-victim-" + round + "-" + tag;
            access.addMember(project.id(), owner, victimId, "Lease Victim " + round, java.util.Set.of(ProjectRole.MODELER));
            ProjectState head = projects.get(project.id());
            String termIri = ns + "LeasedRaceClass" + round;
            String leaseBody = json.writeValueAsString(Map.of(
                "termIri", termIri,
                "component", "TERM",
                "expectedRevision", head.revision(),
                "ttlSeconds", 300
            ));

            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> leaseStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/ontology-edit-leases")
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", victimId)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(leaseBody, StandardCharsets.UTF_8))
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            Future<Integer> deleteStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8)
                            + "/members/" + URLEncoder.encode(victimId, StandardCharsets.UTF_8))
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", owner.id())
                    .DELETE()
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int leaseCode = leaseStatus.get(30, TimeUnit.SECONDS);
            int delCode = deleteStatus.get(30, TimeUnit.SECONDS);
            pair.shutdownNow();

            assertThat(delCode).isEqualTo(204);
            assertThat(leaseCode).isIn(201, 403);

            Integer orphanLeases = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ontology_edit_leases WHERE project_id = ? AND owner_id = ? AND status = 'ACTIVE'",
                Integer.class, project.id(), victimId
            );
            assertThat(orphanLeases)
                .as("Zero orphan ACTIVE edit leases may remain after member removal in round %d", round)
                .isZero();

            String ownerCsBody = json.writeValueAsString(Map.of(
                "specVersion", "0.1",
                "id", "urn:changeset:pg-lease-owner-ok-" + round + "-" + UUID.randomUUID(),
                "projectId", project.id(),
                "baseRevision", projects.get(project.id()).revision(),
                "source", Map.of("kind", "human", "actorId", owner.id()),
                "createdAt", Instant.now().toString(),
                "message", "Owner write on term after victim removal " + round,
                "operations", List.of(Map.of("op", "createEntity", "entityType", "Class", "iri", termIri))
            ));
            HttpRequest ownerCsReq = HttpRequest.newBuilder(
                    URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/changesets")
                )
                .timeout(Duration.ofSeconds(30))
                .header("X-Actor-Id", owner.id())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(ownerCsBody, StandardCharsets.UTF_8))
                .build();
            assertThat(http.send(ownerCsReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode())
                .as("Owner must not be blocked by removed member's lease in round %d", round)
                .isEqualTo(201);
        }

        // 3a) DELETE /members/{victim} vs POST /quality-waivers
        for (int round = 0; round < 8; round++) {
            jdbc.update("DELETE FROM quality_waivers WHERE project_id = ?", project.id());
            String victimId = "urn:user:pg-waiver-victim-" + round + "-" + tag;
            access.addMember(project.id(), owner, victimId, "Waiver Victim " + round, java.util.Set.of(ProjectRole.MODELER));
            String waiverBody = json.writeValueAsString(Map.of(
                "ruleKey", "NAMING.LABEL_REQUIRED",
                "reason", "Concurrent waiver request round " + round
            ));

            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> waiverStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/quality-waivers")
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", victimId)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(waiverBody, StandardCharsets.UTF_8))
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            Future<Integer> deleteStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8)
                            + "/members/" + URLEncoder.encode(victimId, StandardCharsets.UTF_8))
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", owner.id())
                    .DELETE()
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int waiverCode = waiverStatus.get(30, TimeUnit.SECONDS);
            int delCode = deleteStatus.get(30, TimeUnit.SECONDS);
            pair.shutdownNow();

            assertThat(delCode).isEqualTo(204);
            assertThat(waiverCode).isIn(201, 403);

            Integer postRemovalWaiverRows = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM quality_waivers w
                JOIN audit_events rm ON rm.project_id = w.project_id
                  AND rm.event_type = 'member.removed'
                  AND rm.subject_id = w.requested_by
                WHERE w.project_id = ?
                  AND w.requested_by = ?
                  AND w.requested_at > rm.occurred_at
                """,
                Integer.class, project.id(), victimId
            );
            assertThat(postRemovalWaiverRows)
                .as("Zero quality_waivers rows may be inserted after member.removed in round %d", round)
                .isZero();
        }

        Integer postRemovalWaivers = jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM audit_events wv
            JOIN audit_events rm ON rm.project_id = wv.project_id
              AND rm.event_type = 'member.removed'
              AND rm.subject_id = wv.actor_id
            WHERE wv.project_id = ?
              AND wv.event_type = 'quality.waiver.requested'
              AND wv.occurred_at > rm.occurred_at
            """,
            Integer.class, project.id()
        );
        assertThat(postRemovalWaivers)
            .as("Removed MODELER must never create a quality waiver after member.removed")
            .isZero();

        // 3b) DELETE /members/{victimOwner} vs PUT /quality-policy
        for (int round = 0; round < 8; round++) {
            String victimOwnerId = "urn:user:pg-policy-victim-" + round + "-" + tag;
            access.addMember(project.id(), owner, victimOwnerId, "Policy Victim " + round, java.util.Set.of(ProjectRole.OWNER));
            String policyBody = json.writeValueAsString(Map.of(
                "name", "Concurrent Policy " + round,
                "description", "Quality policy race round " + round,
                "rules", List.of(Map.of(
                    "ruleKey", "NAMING.LABEL_REQUIRED",
                    "enabled", true,
                    "severity", "WARNING",
                    "threshold", round,
                    "scopeJson", "{}"
                ))
            ));

            ExecutorService pair = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> policyStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8) + "/quality-policy")
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", victimOwnerId)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(policyBody, StandardCharsets.UTF_8))
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            Future<Integer> deleteStatus = pair.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                HttpRequest req = HttpRequest.newBuilder(
                        URI.create(apiBase + "/projects/" + URLEncoder.encode(project.id(), StandardCharsets.UTF_8)
                            + "/members/" + URLEncoder.encode(victimOwnerId, StandardCharsets.UTF_8))
                    )
                    .timeout(Duration.ofSeconds(30))
                    .header("X-Actor-Id", owner.id())
                    .DELETE()
                    .build();
                return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int policyCode = policyStatus.get(30, TimeUnit.SECONDS);
            int delCode = deleteStatus.get(30, TimeUnit.SECONDS);
            pair.shutdownNow();

            assertThat(delCode).isEqualTo(204);
            assertThat(policyCode).isIn(200, 403);
        }

        Integer postRemovalPolicyUpdates = jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM audit_events pol
            JOIN audit_events rm ON rm.project_id = pol.project_id
              AND rm.event_type = 'member.removed'
              AND rm.subject_id = pol.actor_id
            WHERE pol.project_id = ?
              AND pol.event_type = 'quality.policy.updated'
              AND pol.occurred_at > rm.occurred_at
            """,
            Integer.class, project.id()
        );
        assertThat(postRemovalPolicyUpdates)
            .as("Removed OWNER must never update quality policy after member.removed")
            .isZero();
    }
}
