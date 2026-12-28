// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Direct method and in-memory substitutes only: no Spring proxy, SQL engine or servlet. */
final class SessionTouchTwoSampleUnitTest {
    private static final Instant BASE = Instant.parse("2030-01-01T00:00:00Z");
    private static Instant time(long seconds) { return BASE.plusSeconds(seconds); }

    @Test void validationBeforeInitialSampleDeniesWithoutTouch() {
        FakeJdbc jdbc = new FakeJdbc(time(90), time(300), time(300));
        var receipt = service(jdbc, 100, 99).authenticateSessionRequest("synthetic-token");
        assertNull(receipt);
        assertEquals(1, jdbc.queries);
        assertEquals(0, jdbc.updates);
    }

    @Test void validationBeforeReadLastSeenDeniesWithoutTouch() {
        FakeJdbc jdbc = new FakeJdbc(time(101), time(300), time(300));
        var receipt = service(jdbc, 99, 100).authenticateSessionRequest("synthetic-token");
        assertNull(receipt);
        assertEquals(1, jdbc.queries);
        assertEquals(0, jdbc.updates);
    }

    @Test void absoluteExpiryCrossedDuringQueryDenies() {
        FakeJdbc jdbc = new FakeJdbc(time(80), time(100), time(300));
        var receipt = service(jdbc, 99, 100).authenticateSessionRequest("synthetic-token");
        assertNull(receipt);
        assertEquals(1, jdbc.queries);
        assertEquals(0, jdbc.updates);
    }

    @Test void idleExpiryCrossedDuringQueryDenies() {
        FakeJdbc jdbc = new FakeJdbc(time(80), time(300), time(100));
        var receipt = service(jdbc, 99, 100).authenticateSessionRequest("synthetic-token");
        assertNull(receipt);
        assertEquals(1, jdbc.queries);
        assertEquals(0, jdbc.updates);
    }

    @Test void noTouchReturnsIdentityAndOriginalReceiptSample() {
        FakeJdbc jdbc = new FakeJdbc(time(105), time(300), time(300));
        var receipt = service(jdbc, 100, 110).authenticateSessionRequest("synthetic-token");
        assertNotNull(receipt);
        assertEquals("synthetic-user", receipt.identity().actorId());
        assertEquals(time(100), receipt.authenticationSampledAt());
        assertEquals(1, jdbc.queries);
        assertEquals(0, jdbc.updates);
    }

    @Test void dueTouchUpdatesWithFixedIdleAndReturnsIdentity() {
        FakeJdbc jdbc = new FakeJdbc(time(10), time(300), time(300));
        var receipt = service(jdbc, 100, 101, 102).authenticateSessionRequest("synthetic-token");
        assertNotNull(receipt);
        assertEquals("synthetic-user", receipt.identity().actorId());
        assertEquals(time(100), receipt.authenticationSampledAt());
        assertEquals(3, jdbc.queries);
        assertEquals(1, jdbc.updates);
        assertEquals(time(102), jdbc.lastSeenWritten);
        assertEquals(time(102).plusSeconds(1800), jdbc.idleWritten);
    }

    @Test void postLockSampleBeforeValidationDeniesWithoutUpdate() {
        FakeJdbc jdbc = new FakeJdbc(time(10), time(300), time(300));
        var receipt = service(jdbc, 100, 101, 100).authenticateSessionRequest("synthetic-token");
        assertNull(receipt);
        assertEquals(3, jdbc.queries);
        assertEquals(0, jdbc.updates);
    }

    private static TestService service(FakeJdbc jdbc, long... seconds) {
        return new TestService(jdbc, seconds);
    }

    private static final class TestService extends IdentityAccessService {
        private final ArrayDeque<Instant> samples = new ArrayDeque<>();
        TestService(FakeJdbc jdbc, long... seconds) {
            super(jdbc, null, "SESSION", false, "ontology_session");
            for (long second : seconds) samples.add(time(second));
        }
        @Override Instant authenticationNow() { return samples.removeFirst(); }
    }

    /** Returns rows through the real RowMapper; recognizes query shape, never evaluates SQL. */
    private static final class FakeJdbc extends JdbcTemplate {
        private final Map<String, Object> row = new HashMap<>();
        int queries;
        int updates;
        Instant lastSeenWritten;
        Instant idleWritten;

        FakeJdbc(Instant lastSeen, Instant absolute, Instant idle) {
            row.put("id", "synthetic-session");
            row.put("user_id", "synthetic-user");
            row.put("organization_id", "synthetic-org");
            row.put("tenant_id", "synthetic-tenant");
            row.put("display_name", "Synthetic User");
            row.put("user_status", "ACTIVE");
            row.put("membership_status", "ACTIVE");
            row.put("organization_status", "ACTIVE");
            row.put("tenant_status", "ACTIVE");
            row.put("auth_source", "LOCAL");
            row.put("organization_tenant_id", "synthetic-tenant");
            row.put("created_at", time(0).atOffset(ZoneOffset.UTC));
            row.put("last_seen_at", lastSeen.atOffset(ZoneOffset.UTC));
            row.put("expires_at", absolute.atOffset(ZoneOffset.UTC));
            row.put("idle_expires_at", idle.atOffset(ZoneOffset.UTC));
        }

        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            queries++;
            if (!sql.startsWith("SELECT s.id,") && !sql.startsWith("SELECT last_seen_at,"))
                throw new AssertionError("Unexpected query shape");
            ResultSet result = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[] {ResultSet.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("getString") && arguments.length == 1)
                        return (String) row.get((String) arguments[0]);
                    if (method.getName().equals("getObject") && arguments.length == 2
                        && arguments[1] == OffsetDateTime.class)
                        return (OffsetDateTime) row.get((String) arguments[0]);
                    throw new UnsupportedOperationException("Unexpected result accessor: " + method.getName());
                });
            try {
                return List.of(mapper.mapRow(result, 0));
            } catch (SQLException error) {
                throw new IllegalStateException("Synthetic mapping failure", error);
            }
        }

        @Override public int update(String sql, Object... args) {
            if (!sql.startsWith("UPDATE identity_sessions SET last_seen_at=?"))
                throw new AssertionError("Unexpected update shape");
            updates++;
            lastSeenWritten = ((OffsetDateTime) args[0]).toInstant();
            idleWritten = ((OffsetDateTime) args[1]).toInstant();
            return 1;
        }
    }
}
