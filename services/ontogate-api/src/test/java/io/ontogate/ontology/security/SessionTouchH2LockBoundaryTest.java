// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real H2/JDBC concurrency candidate; direct service path, no servlet or HTTP. */
class SessionTouchH2LockBoundaryTest {
    private static final Instant BASE = Instant.parse("2030-01-01T00:00:00Z");
    private static final String TOKEN = "synthetic-h2-lock-only";
    private static final String SID = "synthetic-session";
    enum Scenario { IDLE, ABSOLUTE, REVOKE, VALID }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {
        @Bean DataSourceTransactionManager transactionManager(DataSource source) {
            var tx = new DataSourceTransactionManager(source);
            tx.setDefaultTimeout(10);
            return tx;
        }
    }
    record Frame(Object holder, Connection physical, int engineId, int isolation, long thread) {}
    record State(Instant seen, Instant absolute, Instant idle, Instant revoked) {}

    static class FailureCapture implements TestExecutionExceptionHandler {
        Throwable testFailure;
        @Override public void handleTestExecutionException(ExtensionContext context, Throwable failure) throws Throwable {
            testFailure = failure;
            throw failure;
        }
    }
    @RegisterExtension final FailureCapture failures = new FailureCapture();

    DataSource source;
    Connection anchor;
    AnnotationConfigApplicationContext context;
    ProbeJdbc jdbc;
    ClockedService service;
    DataSourceTransactionManager manager;
    ExecutorService pool;
    final CountDownLatch writerLocked = new CountDownLatch(1);
    final CountDownLatch lockAttempt = new CountDownLatch(1);
    final CountDownLatch releaseWriter = new CountDownLatch(1);
    final AtomicReference<Frame> authFrame = new AtomicReference<>();
    final AtomicReference<Frame> lockFrame = new AtomicReference<>();
    final AtomicReference<Frame> writerFrame = new AtomicReference<>();
    final AtomicReference<Instant> lockAfterClock = new AtomicReference<>(BASE.plusSeconds(5));
    final AtomicInteger clockCount = new AtomicInteger();
    final AtomicInteger updateCount = new AtomicInteger();
    volatile Thread authThread;

    @BeforeEach void setup() throws Exception {
        var raw = new DriverManagerDataSource("jdbc:h2:mem:touch_lock_" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=0;LOCK_TIMEOUT=7000", "sa", "");
        raw.setDriverClassName("org.h2.Driver");
        source = raw;
        anchor = source.getConnection();
        jdbc = new ProbeJdbc(source);
        jdbc.setQueryTimeout(5);
        var migration = new ClassPathResource("db/migration/V1__ontogate_baseline_schema.sql");
        new ResourceDatabasePopulator(migration).execute(source);
        context = new AnnotationConfigApplicationContext();
        context.register(Transactions.class);
        context.registerBean(DataSource.class, () -> source);
        context.registerBean(ClockedService.class, () -> new ClockedService(jdbc));
        context.refresh();
        manager = context.getBean(DataSourceTransactionManager.class);
        service = context.getBean(ClockedService.class);
        assertTrue(AopUtils.isCglibProxy(service));
        assertSame(source, manager.getDataSource());
        assertSame(source, jdbc.getDataSource());
        pool = Executors.newFixedThreadPool(2);
    }

    @Test void idleExpiresDuringRealRowLockWait() throws Exception { scenario(Scenario.IDLE); }
    @Test void absoluteExpiresDuringRealRowLockWait() throws Exception { scenario(Scenario.ABSOLUTE); }
    @Test void committedRevokeDuringRealRowLockWait() throws Exception { scenario(Scenario.REVOKE); }
    @Test void unexpiredTouchAfterRealRowLockWait() throws Exception { scenario(Scenario.VALID); }

    void scenario(Scenario scenario) throws Exception {
        seed(scenario);
        State before = state();
        Future<?> writer = pool.submit(() -> {
            var tx = new TransactionTemplate(manager);
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            tx.setTimeout(10);
            tx.executeWithoutResult(status -> {
                writerFrame.set(frame());
                int rows = scenario == Scenario.REVOKE
                    ? jdbc.update("UPDATE identity_sessions SET revoked_at=? WHERE id=?", at(BASE.plusSeconds(1)), SID)
                    : jdbc.update("UPDATE identity_sessions SET last_seen_at=last_seen_at WHERE id=?", SID);
                assertEquals(1, rows);
                writerLocked.countDown();
                await(releaseWriter);
            });
        });
        Future<IdentityAccessService.AuthenticatedSession> owner = null;
        try {
            await(writerLocked);
            owner = pool.submit(() -> { authThread = Thread.currentThread(); return service.authenticateSessionRequest(TOKEN); });
            await(lockAttempt);
            requireExactH2Blocker(lockFrame.get(), writerFrame.get());
            lockAfterClock.set(scenario == Scenario.IDLE || scenario == Scenario.ABSOLUTE
                ? BASE.plusSeconds(20) : BASE.plusSeconds(5));
            releaseWriter.countDown();
            writer.get(8, TimeUnit.SECONDS); // TransactionTemplate returns only after its commit.
            var receipt = owner.get(8, TimeUnit.SECONDS); // Proxy exceptions/commit failure are errors, not denials.
            assertEquals(3, clockCount.get()); // Both pre-query samples and the post-lock sample were used.
            Frame initial = authFrame.get(), locked = lockFrame.get(), held = writerFrame.get();
            assertSame(initial.holder(), locked.holder());
            assertSame(initial.physical(), locked.physical());
            assertEquals(initial.engineId(), locked.engineId());
            assertEquals(initial.thread(), locked.thread());
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, initial.isolation());
            assertNotEquals(held.engineId(), locked.engineId());
            assertNotSame(held.physical(), locked.physical());
            State after = state();
            assertEquals(before.absolute(), after.absolute());
            if (scenario == Scenario.VALID) {
                assertNotNull(receipt);
                assertEquals("synthetic-user", receipt.identity().actorId());
                assertEquals(1, updateCount.get());
                assertEquals(BASE.plusSeconds(5), after.seen());
                assertEquals(BASE.plusSeconds(1805), after.idle());
                assertNull(after.revoked());
            } else {
                assertNull(receipt);
                assertEquals(0, updateCount.get());
                assertEquals(before.seen(), after.seen());
                assertEquals(before.idle(), after.idle());
                if (scenario == Scenario.REVOKE) assertNotNull(after.revoked());
                else assertNull(after.revoked());
            }
        } finally {
            releaseWriter.countDown();
            if (owner != null && !owner.isDone()) owner.cancel(true);
            if (!writer.isDone()) writer.cancel(true);
        }
    }

    void seed(Scenario scenario) throws Exception {
        OffsetDateTime created = at(BASE.minusSeconds(300));
        jdbc.update("INSERT INTO identity_tenants(id,name,slug,status,created_at) VALUES('synthetic-tenant','Synthetic','synthetic','ACTIVE',?)", created);
        jdbc.update("INSERT INTO identity_organizations(id,tenant_id,name,slug,status,created_at) VALUES('synthetic-org','synthetic-tenant','Synthetic','synthetic','ACTIVE',?)", created);
        jdbc.update("INSERT INTO identity_users(id,email,display_name,auth_source,status,created_at,updated_at) VALUES('synthetic-user','synthetic@example.invalid','Synthetic','LOCAL','ACTIVE',?,?)", created, created);
        jdbc.update("INSERT INTO identity_organization_memberships(organization_id,user_id,status,joined_at) VALUES('synthetic-org','synthetic-user','ACTIVE',?)", created);
        Instant absolute = BASE.plusSeconds(scenario == Scenario.ABSOLUTE ? 10 : 300);
        Instant idle = BASE.plusSeconds(scenario == Scenario.IDLE ? 10 : 300);
        jdbc.update("INSERT INTO identity_sessions(id,user_id,organization_id,tenant_id,token_sha256,created_at,last_seen_at,expires_at,idle_expires_at,revoked_at) VALUES(?,?,?,?,?,?,?,?,?,NULL)",
            SID,"synthetic-user","synthetic-org","synthetic-tenant",digest(TOKEN.getBytes(StandardCharsets.UTF_8)),created,at(BASE.minusSeconds(120)),at(absolute),at(idle));
    }

    class ClockedService extends IdentityAccessService {
        ClockedService(JdbcTemplate db) { super(db, null, "SESSION", false, "synthetic_cookie"); }
        @Override Instant authenticationNow() {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            int sample = clockCount.incrementAndGet();
            if (sample <= 2) return BASE;
            if (sample == 3) return lockAfterClock.get();
            throw new AssertionError("Unexpected authentication clock sample");
        }
    }
    class ProbeJdbc extends JdbcTemplate {
        ProbeJdbc(DataSource ds) { super(ds); }
        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (Thread.currentThread() == authThread && sql.startsWith("SELECT s.id,") && authFrame.get() == null)
                authFrame.set(frame());
            if (Thread.currentThread() == authThread && sql.startsWith("SELECT last_seen_at,") && sql.endsWith("FOR UPDATE")) {
                lockFrame.set(frame());
                lockAttempt.countDown();
            }
            return super.query(sql, mapper, args);
        }
        @Override public int update(String sql, Object... args) {
            int rows = super.update(sql, args);
            if (Thread.currentThread() == authThread && sql.startsWith("UPDATE identity_sessions SET last_seen_at=?,idle_expires_at=?"))
                updateCount.incrementAndGet();
            return rows;
        }
    }
    Frame frame() {
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        Object holder = TransactionSynchronizationManager.getResource(source);
        assertInstanceOf(ConnectionHolder.class, holder);
        Connection bound = DataSourceUtils.getConnection(source);
        try {
            assertFalse(bound.getAutoCommit());
            return new Frame(holder, DataSourceUtils.getTargetConnection(bound), engineId(bound), bound.getTransactionIsolation(), Thread.currentThread().getId());
        } catch (SQLException e) { throw new IllegalStateException(e); }
        finally { DataSourceUtils.releaseConnection(bound, source); }
    }
    static int engineId(Connection c) throws SQLException {
        try (var q = c.prepareStatement("SELECT SESSION_ID()")) {
            q.setQueryTimeout(1);
            try (var r = q.executeQuery()) { assertTrue(r.next()); return r.getInt(1); }
        }
    }
    void requireExactH2Blocker(Frame waiter, Frame writer) throws SQLException {
        assertNotNull(waiter); assertNotNull(writer);
        assertNotEquals(waiter.thread(), writer.thread());
        assertNotEquals(waiter.engineId(), writer.engineId());
        assertNotSame(waiter.physical(), writer.physical());
        assertNotSame(waiter.holder(), writer.holder());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        try (Connection monitor = source.getConnection();
             var q = monitor.prepareStatement("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID=? AND BLOCKER_ID=?")) {
            int monitorId = engineId(monitor);
            assertNotEquals(monitorId, waiter.engineId()); assertNotEquals(monitorId, writer.engineId());
            q.setQueryTimeout(1); q.setInt(1, waiter.engineId()); q.setInt(2, writer.engineId());
            do {
                try (var rows = q.executeQuery()) { assertTrue(rows.next()); if (rows.getInt(1) > 0) return; }
                Thread.onSpinWait();
            } while (System.nanoTime() < deadline);
        }
        fail("Exact H2 waiter/blocker not observed");
    }
    State state() {
        return jdbc.queryForObject("SELECT last_seen_at,expires_at,idle_expires_at,revoked_at FROM identity_sessions WHERE id=?", (rs,n) -> {
            var revoked = rs.getObject("revoked_at", OffsetDateTime.class);
            return new State(rs.getObject("last_seen_at", OffsetDateTime.class).toInstant(),rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("idle_expires_at", OffsetDateTime.class).toInstant(), revoked == null ? null : revoked.toInstant());
        }, SID);
    }
    static OffsetDateTime at(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    static String digest(byte[] input) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)); }
    static void await(CountDownLatch gate) {
        try { if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("Barrier timeout"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError("Interrupted", e); }
    }
    @AfterEach void cleanup() throws Throwable {
        releaseWriter.countDown();
        Throwable cleanupFailure = null;
        boolean workersStopped = pool == null;
        if (pool != null) {
            try {
                pool.shutdownNow();
                workersStopped = pool.awaitTermination(4, TimeUnit.SECONDS);
                if (!workersStopped) cleanupFailure = new AssertionError("Workers remain active; external owner must stop the isolated process");
            } catch (Throwable failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                cleanupFailure = failure;
            }
        }
        // Never close a connection graph while owned workers may still use it.
        if (workersStopped) {
            try { if (context != null) context.close(); }
            catch (Throwable failure) { cleanupFailure = failure; }
            try { if (anchor != null) anchor.close(); }
            catch (Throwable failure) {
                if (cleanupFailure == null) cleanupFailure = failure;
                else if (cleanupFailure != failure) cleanupFailure.addSuppressed(failure);
            }
        }
        if (cleanupFailure != null) {
            if (failures.testFailure == null) throw cleanupFailure;
            if (failures.testFailure != cleanupFailure) failures.testFailure.addSuppressed(cleanupFailure);
        }
    }
}
