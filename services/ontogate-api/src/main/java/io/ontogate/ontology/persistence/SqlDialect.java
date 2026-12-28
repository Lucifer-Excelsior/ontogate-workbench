// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.persistence;

import java.sql.Connection;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Lightweight cached dialect detector so PostgreSQL 17 uses native {@code ON CONFLICT}
 * upserts while H2 test fixtures use H2-compatible idempotent inserts.
 */
public final class SqlDialect {
    private static final Logger LOG = LoggerFactory.getLogger(SqlDialect.class);
    private static final Map<DataSource, Boolean> POSTGRES_BY_DS =
        Collections.synchronizedMap(new WeakHashMap<>());

    private SqlDialect() {}

    public static boolean isPostgres(JdbcTemplate jdbc) {
        if (jdbc == null) return false;
        DataSource ds = jdbc.getDataSource();
        if (ds == null) return false;
        Boolean cached = POSTGRES_BY_DS.get(ds);
        if (cached != null) return cached;
        try (Connection conn = ds.getConnection()) {
            String name = conn.getMetaData().getDatabaseProductName();
            boolean postgres = name != null && name.toLowerCase(Locale.ROOT).contains("postgres");
            POSTGRES_BY_DS.put(ds, postgres);
            return postgres;
        } catch (Exception error) {
            LOG.warn("Unable to inspect JDBC metadata for dialect detection; defaulting without caching: {}", error.getMessage());
            return false;
        }
    }
}
