// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.operations.StorageReconciliationService;
import io.ontogate.ontology.project.RdfDatasetStore;

@Service
public class DeploymentReadinessService {
    private static final Logger LOG = LoggerFactory.getLogger(DeploymentReadinessService.class);
    private static final long STORAGE_PROBE_CACHE_TTL_NANOS = 3_000_000_000L;

    private final JdbcTemplate jdbc;
    private final RdfDatasetStore rdfDataset;
    private final ObjectProvider<StorageReconciliationService> reconciliationProvider;
    private final Path releaseRoot;
    private final long minimumReleaseFreeBytes;
    private final long managementPort;
    private final AtomicReference<CachedStorageProbe> cachedStorageProbe = new AtomicReference<>();

    @Autowired
    public DeploymentReadinessService(
        JdbcTemplate jdbc,
        RdfDatasetStore rdfDataset,
        ObjectProvider<StorageReconciliationService> reconciliationProvider,
        @Value("${ontology.platform.release-directory}") String releaseDirectory,
        @Value("${ontology.platform.readiness.minimum-release-free-bytes:268435456}") long minimumReleaseFreeBytes,
        @Value("${management.server.port:9091}") long managementPort
    ) {
        this.jdbc = jdbc;
        this.rdfDataset = rdfDataset;
        this.reconciliationProvider = reconciliationProvider;
        this.releaseRoot = Path.of(releaseDirectory).toAbsolutePath().normalize();
        this.minimumReleaseFreeBytes = Math.max(0, minimumReleaseFreeBytes);
        this.managementPort = managementPort >= 0 ? managementPort : 9091L;
    }

    public DeploymentReadinessService(
        JdbcTemplate jdbc,
        RdfDatasetStore rdfDataset,
        String releaseDirectory,
        long minimumReleaseFreeBytes
    ) {
        this(jdbc, rdfDataset, null, releaseDirectory, minimumReleaseFreeBytes, 9091L);
    }

    public ReadinessReport check() {
        Map<String, ComponentHealth> components = new LinkedHashMap<>();
        components.put("postgresql", probePostgresql());
        components.put("tdb2", probeTdb2());
        components.put("releaseStorage", probeReleaseStorageCached());
        components.put("jvm", probeJvm());
        StorageReconciliationService reconciliation = reconciliationProvider == null ? null : reconciliationProvider.getIfAvailable();
        if (reconciliation != null) {
            components.put("storageReconciliation", probeStorageReconciliation(reconciliation));
        }
        boolean ready = components.values().stream()
            .filter(ComponentHealth::critical)
            .allMatch(component -> "UP".equals(component.status()));
        return new ReadinessReport(ready ? "READY" : "NOT_READY", components);
    }

    private ComponentHealth probePostgresql() {
        try {
            Integer result = jdbc.queryForObject("SELECT 1", Integer.class);
            if (result == null || result != 1) throw new IllegalStateException("Unexpected database probe result");
            Map<String, Long> metrics = new LinkedHashMap<>();
            if (jdbc.getDataSource() instanceof HikariDataSource hikari) {
                metrics.put("maxPoolSize", (long) hikari.getMaximumPoolSize());
                var poolBean = hikari.getHikariPoolMXBean();
                if (poolBean != null) {
                    metrics.put("activeConnections", (long) poolBean.getActiveConnections());
                    metrics.put("idleConnections", (long) poolBean.getIdleConnections());
                    metrics.put("totalConnections", (long) poolBean.getTotalConnections());
                }
            }
            populateFlywayMetrics(metrics);
            return up("PostgreSQL query succeeded", Map.copyOf(metrics));
        } catch (Exception error) {
            LOG.warn("PostgreSQL readiness probe failed: {}", error.getMessage(), error);
            return down("Critical dependency probe failed", Map.of());
        }
    }

    private void populateFlywayMetrics(Map<String, Long> metrics) {
        try {
            Long applied = jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success = TRUE AND version IS NOT NULL",
                Long.class
            );
            String latestVersion = jdbc.query(
                "SELECT version FROM flyway_schema_history WHERE success = TRUE AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1",
                (rs, row) -> rs.getString(1)
            ).stream().findFirst().orElse(null);
            if (applied != null) {
                metrics.put("appliedMigrations", applied);
            }
            if (latestVersion != null && !latestVersion.isBlank()) {
                Long parsedVersion = parseSchemaVersion(latestVersion);
                if (parsedVersion != null) {
                    metrics.put("schemaVersion", parsedVersion);
                }
            }
        } catch (Exception ex) {
            // Gracefully omit Flyway schema metrics when running against mocked or non-Flyway H2 fixtures.
            LOG.debug("Flyway schema history unavailable for readiness metrics: {}", ex.getMessage());
        }
    }

    private static Long parseSchemaVersion(String rawVersion) {
        String trimmed = rawVersion.trim();
        String head = trimmed.contains(".") ? trimmed.substring(0, trimmed.indexOf('.')) : trimmed;
        try {
            return Long.parseLong(head);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private ComponentHealth probeTdb2() {
        try {
            rdfDataset.verifyReadable();
            var graphNames = rdfDataset.listNamedGraphs();
            long namedGraphCount = graphNames == null ? 0L : graphNames.size();
            return up("TDB2 read transaction succeeded", Map.of("namedGraphCount", namedGraphCount));
        } catch (Exception error) {
            LOG.warn("TDB2 readiness probe failed: {}", error.getMessage(), error);
            return down("Critical dependency probe failed", Map.of());
        }
    }

    private ComponentHealth probeJvm() {
        Runtime runtime = Runtime.getRuntime();
        long usedHeapMiB = Math.max(0L, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() / (1024L * 1024L));
        long maxHeapMiB = Math.max(1L, runtime.maxMemory() / (1024L * 1024L));
        long availableProcessors = runtime.availableProcessors();
        long uptimeSeconds = Math.max(0L, ManagementFactory.getRuntimeMXBean().getUptime() / 1000L);
        Map<String, Long> metrics = new LinkedHashMap<>();
        metrics.put("usedHeapMiB", usedHeapMiB);
        metrics.put("maxHeapMiB", maxHeapMiB);
        metrics.put("availableProcessors", availableProcessors);
        metrics.put("uptimeSeconds", uptimeSeconds);
        metrics.put("prometheusPort", managementPort);
        return new ComponentHealth(
            "UP",
            false,
            "JVM runtime telemetry available",
            Map.copyOf(metrics)
        );
    }

    private ComponentHealth probeStorageReconciliation(StorageReconciliationService reconciliation) {
        try {
            var latest = reconciliation.latestGlobal();
            TenantReconciliationSummary latestTenant = latestTenantReconciliation();
            if (latest == null) {
                Map<String, Long> metrics = new LinkedHashMap<>();
                if (latestTenant != null) {
                    putTenantReconciliationMetrics(metrics, latestTenant);
                }
                return new ComponentHealth("UP", false, "No storage reconciliation run recorded yet", Map.copyOf(metrics));
            }
            boolean consistent = "CONSISTENT".equals(latest.status());
            Map<String, Long> metrics = new LinkedHashMap<>();
            metrics.put("projectCount", (long) latest.projectCount());
            metrics.put("missingTdbRevisionCount", (long) latest.missingTdbRevisionCount());
            metrics.put("orphanTdbGraphCount", (long) latest.orphanTdbGraphCount());
            metrics.put("invalidReleaseCount", (long) latest.invalidReleaseCount());
            metrics.put("orphanReleaseArtifactCount", (long) latest.orphanReleaseArtifactCount());
            if (latest.completedAt() != null) {
                metrics.put("lastGlobalReconciliationEpochSeconds", latest.completedAt().getEpochSecond());
            }
            if (latestTenant != null
                && (latest.completedAt() == null
                    || (latestTenant.completedAt() != null && latestTenant.completedAt().isAfter(latest.completedAt())))) {
                putTenantReconciliationMetrics(metrics, latestTenant);
            }
            return new ComponentHealth(
                consistent ? "UP" : "DEGRADED",
                false,
                consistent ? "PostgreSQL, TDB2, and release storage are consistent" : "Storage reconciliation detected drift (" + latest.status() + ")",
                Map.copyOf(metrics)
            );
        } catch (Exception error) {
            LOG.warn("Storage reconciliation readiness probe failed: {}", error.getMessage(), error);
            return new ComponentHealth("DEGRADED", false, "Storage reconciliation status unavailable", Map.of());
        }
    }

    private TenantReconciliationSummary latestTenantReconciliation() {
        try {
            boolean postgres = io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc);
            String sql = postgres
                ? "SELECT status, project_count, missing_tdb_revision_count, completed_at " +
                  "FROM storage_reconciliation_runs " +
                  "WHERE CAST(details_json AS jsonb)->>'scope' = 'TENANT' " +
                  "ORDER BY completed_at DESC, started_at DESC, id DESC LIMIT 1"
                : "SELECT status, project_count, missing_tdb_revision_count, completed_at " +
                  "FROM storage_reconciliation_runs " +
                  "WHERE details_json LIKE '%\"scope\":\"TENANT\"%' OR details_json LIKE '%\"scope\": \"TENANT\"%' " +
                  "ORDER BY completed_at DESC, started_at DESC, id DESC LIMIT 1";
            List<TenantReconciliationSummary> rows = jdbc.query(
                sql,
                (rs, row) -> {
                    OffsetDateTime completed = rs.getObject("completed_at", OffsetDateTime.class);
                    return new TenantReconciliationSummary(
                        rs.getString("status"),
                        rs.getInt("project_count"),
                        rs.getInt("missing_tdb_revision_count"),
                        completed == null ? null : completed.toInstant()
                    );
                }
            );
            return rows.isEmpty() ? null : rows.getFirst();
        } catch (Exception error) {
            LOG.debug("Unable to query latest tenant-scoped storage reconciliation: {}", error.getMessage());
            return null;
        }
    }

    private static void putTenantReconciliationMetrics(Map<String, Long> metrics, TenantReconciliationSummary tenant) {
        if (tenant.completedAt() != null) {
            metrics.put("latestTenantReconciliationEpochSeconds", tenant.completedAt().getEpochSecond());
        }
        metrics.put("latestTenantReconciliationProjectCount", (long) tenant.projectCount());
        metrics.put("latestTenantReconciliationConsistent", "CONSISTENT".equals(tenant.status()) ? 1L : 0L);
        metrics.put("latestTenantReconciliationMissingTdbRevisionCount", (long) tenant.missingTdbRevisionCount());
    }

    private record TenantReconciliationSummary(String status, int projectCount, int missingTdbRevisionCount, Instant completedAt) {}

    private ComponentHealth probeReleaseStorageCached() {
        long now = System.nanoTime();
        CachedStorageProbe existing = cachedStorageProbe.get();
        if (existing != null && now - existing.checkedAtNanos() < STORAGE_PROBE_CACHE_TTL_NANOS) {
            return existing.health();
        }
        synchronized (cachedStorageProbe) {
            existing = cachedStorageProbe.get();
            now = System.nanoTime();
            if (existing != null && now - existing.checkedAtNanos() < STORAGE_PROBE_CACHE_TTL_NANOS) {
                return existing.health();
            }
            ComponentHealth fresh = probeReleaseStorage();
            cachedStorageProbe.set(new CachedStorageProbe(System.nanoTime(), fresh));
            return fresh;
        }
    }

    private record CachedStorageProbe(long checkedAtNanos, ComponentHealth health) {}

    private ComponentHealth probeReleaseStorage() {
        long usableBytes = -1;
        try {
            Files.createDirectories(releaseRoot);
            FileStore fileStore = Files.getFileStore(releaseRoot);
            usableBytes = fileStore.getUsableSpace();
            if (usableBytes < minimumReleaseFreeBytes) {
                return down(
                    "Release storage free space is below the configured minimum",
                    Map.of("usableBytes", usableBytes, "minimumRequiredBytes", minimumReleaseFreeBytes)
                );
            }
            Path marker = Files.createTempFile(releaseRoot, ".readiness-", ".tmp");
            try {
                try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.WRITE)) {
                    channel.write(StandardCharsets.UTF_8.encode("ontology-platform-readiness"));
                    channel.force(true);
                }
            } finally {
                Files.deleteIfExists(marker);
            }
            return up(
                "Release storage is writable and has sufficient free space",
                Map.of("usableBytes", usableBytes, "minimumRequiredBytes", minimumReleaseFreeBytes)
            );
        } catch (Exception error) {
            LOG.warn("Release storage readiness probe failed: {}", error.getMessage(), error);
            Map<String, Long> metrics = usableBytes < 0
                ? Map.of("minimumRequiredBytes", minimumReleaseFreeBytes)
                : Map.of("usableBytes", usableBytes, "minimumRequiredBytes", minimumReleaseFreeBytes);
            return down("Release storage probe failed", metrics);
        }
    }

    private static ComponentHealth up(String detail, Map<String, Long> metrics) {
        return new ComponentHealth("UP", true, detail, metrics);
    }

    private static ComponentHealth down(String detail, Map<String, Long> metrics) {
        return new ComponentHealth("DOWN", true, detail, metrics);
    }

    public record ReadinessReport(String status, Map<String, ComponentHealth> components) {}

    public record ComponentHealth(String status, boolean critical, String detail, Map<String, Long> metrics) {}
}
