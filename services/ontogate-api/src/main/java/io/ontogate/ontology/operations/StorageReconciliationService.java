// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.operations;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.project.RdfDatasetStore;
import io.ontogate.ontology.publishing.ReleaseArtifact;
import io.ontogate.ontology.publishing.ReleaseRepository;
import io.ontogate.ontology.publishing.ReleaseService;

@Service
public class StorageReconciliationService {
    private static final Logger LOG = LoggerFactory.getLogger(StorageReconciliationService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RdfDatasetStore rdfDataset;
    private final ReleaseRepository releases;
    private final ReleaseService releaseService;
    private final Path releaseRoot;
    private final boolean schedulerEnabled;

    public StorageReconciliationService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        RdfDatasetStore rdfDataset,
        ReleaseRepository releases,
        ReleaseService releaseService,
        @Value("${ontology.platform.release-directory}") String releaseDirectory,
        @Value("${ontology.platform.reconciliation.scheduler-enabled:true}") boolean schedulerEnabled
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.rdfDataset = rdfDataset;
        this.releases = releases;
        this.releaseService = releaseService;
        this.releaseRoot = Path.of(releaseDirectory).toAbsolutePath().normalize();
        this.schedulerEnabled = schedulerEnabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileAfterStartup() {
        if (schedulerEnabled) reconcile();
    }

    @Scheduled(fixedDelayString = "${ontology.platform.reconciliation.poll-ms:3600000}")
    public void reconcilePeriodically() {
        if (schedulerEnabled) reconcile();
    }

    public ReconciliationResult reconcile() {
        return runReconciliation(null, null);
    }

    public ReconciliationResult reconcileForTenant(String tenantId, String organizationId) {
        if (tenantId == null || tenantId.isBlank() || organizationId == null || organizationId.isBlank()) {
            throw new IllegalArgumentException("Tenant and organization scope are required for tenant reconciliation");
        }
        return runReconciliation(tenantId, organizationId);
    }

    private ReconciliationResult runReconciliation(String tenantId, String organizationId) {
        boolean tenantScoped = tenantId != null && organizationId != null;
        String id = "urn:storage-reconciliation:" + UUID.randomUUID();
        Instant started = Instant.now();
        List<String> issues = new ArrayList<>();
        int projectCount = 0;
        int missingTdb = 0;
        int releaseCount = 0;
        int invalidReleases = 0;
        int orphanArtifacts = 0;
        int namedGraphCount = 0;
        int orphanTdbGraphs = 0;
        String status;
        try {
            // Snapshot TDB2 named graphs and release files BEFORE querying PostgreSQL so concurrent commits
            // (which write TDB2 before PostgreSQL commits) cannot cause false-positive orphan drift.
            List<String> snapshotGraphs = rdfDataset.listNamedGraphs();
            List<String> snapshotReleaseCandidates = tenantScoped ? List.of() : snapshotReleaseCandidates();

            Set<String> expectedGraphs = new LinkedHashSet<>();
            if (!tenantScoped) {
                expectedGraphs.add("urn:ontogate:readiness");
            }

            Set<String> missingTdbRevisions = new LinkedHashSet<>();
            Map<String, Boolean> tdbRevisionPresence = new HashMap<>();

            List<Map<String, Object>> projects = tenantScoped
                ? jdbc.queryForList("SELECT id,current_revision FROM projects WHERE tenant_id = ? AND organization_id = ? ORDER BY id", tenantId, organizationId)
                : jdbc.queryForList("SELECT id,current_revision FROM projects ORDER BY id");
            projectCount = projects.size();
            Set<String> scopedProjectIds = new LinkedHashSet<>();
            for (Map<String, Object> project : projects) {
                String projectId = String.valueOf(project.get("id"));
                scopedProjectIds.add(projectId);
                String revision = String.valueOf(project.get("current_revision"));
                registerExpectedGraphs(expectedGraphs, projectId, revision);
                checkTdbRevision(projectId, revision, "MISSING_TDB_CURRENT_REVISION:" + projectId + ":" + revision,
                    missingTdbRevisions, tdbRevisionPresence, issues);
            }

            List<Map<String, Object>> projectRevisions = tenantScoped
                ? jdbc.queryForList(
                    "SELECT pr.project_id,pr.revision FROM project_revisions pr JOIN projects p ON p.id = pr.project_id " +
                    "WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY pr.project_id,pr.recorded_at",
                    tenantId, organizationId)
                : jdbc.queryForList("SELECT project_id,revision FROM project_revisions ORDER BY project_id,recorded_at");
            for (Map<String, Object> revRow : projectRevisions) {
                String projectId = String.valueOf(revRow.get("project_id"));
                String revision = String.valueOf(revRow.get("revision"));
                registerExpectedGraphs(expectedGraphs, projectId, revision);
                checkTdbRevision(projectId, revision, "MISSING_TDB_PROJECT_REVISION:" + projectId + ":" + revision,
                    missingTdbRevisions, tdbRevisionPresence, issues);
            }

            List<Map<String, Object>> branches = tenantScoped
                ? jdbc.queryForList(
                    "SELECT b.project_id,b.id,b.base_revision,b.head_revision,b.status FROM ontology_branches b " +
                    "JOIN projects p ON p.id = b.project_id WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY b.project_id,b.id",
                    tenantId, organizationId)
                : jdbc.queryForList("SELECT project_id,id,base_revision,head_revision,status FROM ontology_branches ORDER BY project_id,id");
            for (Map<String, Object> branch : branches) {
                String projectId = String.valueOf(branch.get("project_id"));
                String branchId = String.valueOf(branch.get("id"));
                String baseRev = String.valueOf(branch.get("base_revision"));
                String headRev = String.valueOf(branch.get("head_revision"));
                String branchStatus = String.valueOf(branch.get("status"));
                registerExpectedGraphs(expectedGraphs, projectId, baseRev);
                registerExpectedGraphs(expectedGraphs, projectId, headRev);
                if (Set.of("OPEN", "ACTIVE").contains(branchStatus.toUpperCase(java.util.Locale.ROOT))) {
                    checkTdbRevision(projectId, headRev, "MISSING_TDB_BRANCH_HEAD_REVISION:" + projectId + ":" + branchId + ":" + headRev,
                        missingTdbRevisions, tdbRevisionPresence, issues);
                }
            }

            List<Map<String, Object>> branchCommits = tenantScoped
                ? jdbc.queryForList(
                    "SELECT b.project_id, c.id, c.parent_revision, c.result_revision FROM ontology_branch_commits c " +
                    "JOIN ontology_branches b ON b.id = c.branch_id JOIN projects p ON p.id = b.project_id " +
                    "WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY b.project_id, c.created_at",
                    tenantId, organizationId)
                : jdbc.queryForList(
                    "SELECT b.project_id, c.id, c.parent_revision, c.result_revision FROM ontology_branch_commits c " +
                    "JOIN ontology_branches b ON b.id = c.branch_id ORDER BY b.project_id, c.created_at");
            for (Map<String, Object> commit : branchCommits) {
                String projectId = String.valueOf(commit.get("project_id"));
                String commitId = String.valueOf(commit.get("id"));
                String parentRev = String.valueOf(commit.get("parent_revision"));
                String resultRev = String.valueOf(commit.get("result_revision"));
                registerExpectedGraphs(expectedGraphs, projectId, parentRev);
                registerExpectedGraphs(expectedGraphs, projectId, resultRev);
                checkTdbRevision(projectId, resultRev, "MISSING_TDB_BRANCH_COMMIT_REVISION:" + projectId + ":" + commitId + ":" + resultRev,
                    missingTdbRevisions, tdbRevisionPresence, issues);
            }

            List<Map<String, Object>> reviews = tenantScoped
                ? jdbc.queryForList(
                    "SELECT DISTINCT r.project_id,r.revision,UPPER(r.status) AS st FROM reviews r " +
                    "JOIN projects p ON p.id = r.project_id WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY r.project_id,r.revision",
                    tenantId, organizationId)
                : jdbc.queryForList("SELECT DISTINCT project_id,revision,UPPER(status) AS st FROM reviews ORDER BY project_id,revision");
            for (Map<String, Object> review : reviews) {
                String projectId = String.valueOf(review.get("project_id"));
                String revision = String.valueOf(review.get("revision"));
                String st = String.valueOf(review.get("st"));
                registerExpectedGraphs(expectedGraphs, projectId, revision);
                if (Set.of("PENDING", "APPROVED").contains(st)) {
                    checkTdbRevision(projectId, revision, "MISSING_TDB_REVIEW_REVISION:" + projectId + ":" + revision,
                        missingTdbRevisions, tdbRevisionPresence, issues);
                }
            }

            List<Map<String, Object>> changeSets = tenantScoped
                ? jdbc.queryForList(
                    "SELECT cs.id, cs.project_id, cs.base_revision, cs.result_revision FROM change_sets cs " +
                    "JOIN projects p ON p.id = cs.project_id WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY cs.project_id, cs.created_at, cs.id",
                    tenantId, organizationId)
                : jdbc.queryForList("SELECT id, project_id, base_revision, result_revision FROM change_sets ORDER BY project_id, created_at, id");
            for (Map<String, Object> cs : changeSets) {
                String csId = String.valueOf(cs.get("id"));
                String pid = String.valueOf(cs.get("project_id"));
                String baseRev = String.valueOf(cs.get("base_revision"));
                String resultRev = String.valueOf(cs.get("result_revision"));
                registerExpectedGraphs(expectedGraphs, pid, baseRev);
                registerExpectedGraphs(expectedGraphs, pid, resultRev);
                checkTdbRevision(pid, baseRev, "MISSING_TDB_CHANGESET_BASE_REVISION:" + pid + ":" + csId + ":" + baseRev,
                    missingTdbRevisions, tdbRevisionPresence, issues);
                checkTdbRevision(pid, resultRev, "MISSING_TDB_CHANGESET_RESULT_REVISION:" + pid + ":" + csId + ":" + resultRev,
                    missingTdbRevisions, tdbRevisionPresence, issues);
            }

            List<Map<String, Object>> rewrites = tenantScoped
                ? jdbc.queryForList(
                    "SELECT rw.id, rw.project_id, rw.base_revision, rw.result_revision FROM ontology_reference_rewrites rw " +
                    "JOIN projects p ON p.id = rw.project_id WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY rw.project_id, rw.applied_at, rw.id",
                    tenantId, organizationId)
                : jdbc.queryForList("SELECT id, project_id, base_revision, result_revision FROM ontology_reference_rewrites ORDER BY project_id, applied_at, id");
            for (Map<String, Object> rw : rewrites) {
                String rwId = String.valueOf(rw.get("id"));
                String pid = String.valueOf(rw.get("project_id"));
                String baseRev = String.valueOf(rw.get("base_revision"));
                String resultRev = String.valueOf(rw.get("result_revision"));
                registerExpectedGraphs(expectedGraphs, pid, baseRev);
                registerExpectedGraphs(expectedGraphs, pid, resultRev);
                checkTdbRevision(pid, baseRev, "MISSING_TDB_REWRITE_BASE_REVISION:" + pid + ":" + rwId + ":" + baseRev,
                    missingTdbRevisions, tdbRevisionPresence, issues);
                checkTdbRevision(pid, resultRev, "MISSING_TDB_REWRITE_RESULT_REVISION:" + pid + ":" + rwId + ":" + resultRev,
                    missingTdbRevisions, tdbRevisionPresence, issues);
            }
            missingTdb = missingTdbRevisions.size();

            List<ReleaseArtifact> artifacts = tenantScoped
                ? findReleasesForTenant(tenantId, organizationId)
                : releases.findAll();
            releaseCount = artifacts.size();
            Set<String> expectedIds = new LinkedHashSet<>();
            for (ReleaseArtifact artifact : artifacts) {
                expectedIds.add(artifact.id());
                registerExpectedGraphs(expectedGraphs, artifact.projectId(), artifact.revision());
                try {
                    releaseService.prepareDownload(artifact);
                } catch (RuntimeException invalid) {
                    invalidReleases++;
                    addBounded(issues, "INVALID_RELEASE_PACKAGE:" + artifact.id());
                }
            }

            List<String> actualGraphs = tenantScoped
                ? snapshotGraphs.stream()
                    .filter(graphName -> {
                        GraphRevisionRef ref = parseGraphRevisionRef(graphName);
                        return ref != null && scopedProjectIds.contains(ref.projectId());
                    })
                    .toList()
                : snapshotGraphs;
            namedGraphCount = actualGraphs.size();
            for (String graphName : actualGraphs) {
                if (!expectedGraphs.contains(graphName) && !isGraphReferencedInPostgres(graphName)) {
                    orphanTdbGraphs++;
                    addBounded(issues, "ORPHAN_TDB_NAMED_GRAPH:" + graphName);
                }
            }

            if (!tenantScoped) {
                Set<String> orphanIds = new LinkedHashSet<>();
                for (String candidate : snapshotReleaseCandidates) {
                    if (!expectedIds.contains(candidate) && !isReleasePresentInPostgres(candidate)) {
                        orphanIds.add(candidate);
                    }
                }
                orphanArtifacts = orphanIds.size();
                orphanIds.forEach(orphan -> addBounded(issues, "ORPHAN_RELEASE_ARTIFACT:" + orphan));
            }
            status = missingTdb == 0 && invalidReleases == 0 && orphanArtifacts == 0 && orphanTdbGraphs == 0
                ? "CONSISTENT" : "DRIFT_DETECTED";
        } catch (Exception error) {
            LOG.warn("Storage reconciliation {} failed (scope={}): {}", id, tenantScoped ? "TENANT" : "GLOBAL", error.getMessage(), error);
            status = "FAILED";
            addBounded(issues, "RECONCILIATION_FAILED:" + error.getClass().getSimpleName());
        }
        Instant completed = Instant.now();
        Map<String, Object> detailsMap = new java.util.LinkedHashMap<>();
        detailsMap.put("scope", tenantScoped ? "TENANT" : "GLOBAL");
        if (tenantScoped) {
            detailsMap.put("tenantId", tenantId);
            detailsMap.put("organizationId", organizationId);
        }
        detailsMap.put("issues", List.copyOf(issues));
        detailsMap.put("issueLimit", 100);
        detailsMap.put("namedGraphCount", namedGraphCount);
        detailsMap.put("orphanTdbGraphCount", orphanTdbGraphs);
        String details = write(detailsMap);
        jdbc.update("INSERT INTO storage_reconciliation_runs(id,status,project_count,missing_tdb_revision_count,release_count,invalid_release_count,orphan_release_artifact_count,details_json,started_at,completed_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            id, status, projectCount, missingTdb, releaseCount, invalidReleases, orphanArtifacts, details,
            started.atOffset(ZoneOffset.UTC), completed.atOffset(ZoneOffset.UTC));
        return new ReconciliationResult(id, status, projectCount, missingTdb, releaseCount, invalidReleases, orphanArtifacts, namedGraphCount, orphanTdbGraphs, List.copyOf(issues), started, completed);
    }

    private void checkTdbRevision(
        String projectId,
        String revision,
        String issue,
        Set<String> missingTdbRevisions,
        Map<String, Boolean> presenceCache,
        List<String> issues
    ) {
        if (projectId == null || revision == null) return;
        String pairKey = projectId + "|" + revision;
        boolean present = presenceCache.computeIfAbsent(pairKey, ignored -> rdfDataset.hasOntologyRevision(projectId, revision));
        if (!present && missingTdbRevisions.add(pairKey)) {
            addBounded(issues, issue);
        }
    }

    private List<String> snapshotReleaseCandidates() throws java.io.IOException {
        Files.createDirectories(releaseRoot);
        List<String> candidates = new ArrayList<>();
        try (var entries = Files.list(releaseRoot)) {
            entries.forEach(path -> {
                String name = path.getFileName().toString();
                if (name.startsWith(".")) return;
                candidates.add(name.endsWith(".zip") ? name.substring(0, name.length() - 4) : name);
            });
        }
        return candidates;
    }

    private boolean isGraphReferencedInPostgres(String graphName) {
        if ("urn:ontogate:readiness".equals(graphName)) return true;
        GraphRevisionRef ref = parseGraphRevisionRef(graphName);
        if (ref == null) return false;
        Boolean exists = jdbc.queryForObject(
            "SELECT (" +
                "EXISTS(SELECT 1 FROM projects WHERE id = ? AND current_revision = ?) " +
                "OR EXISTS(SELECT 1 FROM project_revisions WHERE project_id = ? AND revision = ?) " +
                "OR EXISTS(SELECT 1 FROM ontology_branches WHERE project_id = ? AND (base_revision = ? OR head_revision = ?)) " +
                "OR EXISTS(SELECT 1 FROM ontology_branch_commits c JOIN ontology_branches b ON b.id = c.branch_id WHERE b.project_id = ? AND (c.parent_revision = ? OR c.result_revision = ?)) " +
                "OR EXISTS(SELECT 1 FROM reviews WHERE project_id = ? AND revision = ?) " +
                "OR EXISTS(SELECT 1 FROM change_sets WHERE project_id = ? AND (base_revision = ? OR result_revision = ?)) " +
                "OR EXISTS(SELECT 1 FROM ontology_reference_rewrites WHERE project_id = ? AND (base_revision = ? OR result_revision = ?)) " +
                "OR EXISTS(SELECT 1 FROM releases WHERE project_id = ? AND revision = ?)" +
            ")",
            Boolean.class,
            ref.projectId(), ref.revision(),
            ref.projectId(), ref.revision(),
            ref.projectId(), ref.revision(), ref.revision(),
            ref.projectId(), ref.revision(), ref.revision(),
            ref.projectId(), ref.revision(),
            ref.projectId(), ref.revision(), ref.revision(),
            ref.projectId(), ref.revision(), ref.revision(),
            ref.projectId(), ref.revision()
        );
        return Boolean.TRUE.equals(exists);
    }

    private boolean isReleasePresentInPostgres(String releaseId) {
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM releases WHERE id = ?)",
            Boolean.class, releaseId
        );
        return Boolean.TRUE.equals(exists);
    }

    private static GraphRevisionRef parseGraphRevisionRef(String graphName) {
        if (graphName == null) return null;
        String base;
        if (graphName.endsWith(":ontology")) {
            base = graphName.substring(0, graphName.length() - ":ontology".length());
        } else if (graphName.endsWith(":shapes")) {
            base = graphName.substring(0, graphName.length() - ":shapes".length());
        } else {
            return null;
        }
        int marker = base.lastIndexOf(":revision:");
        if (marker <= 0) return null;
        String projectId = base.substring(0, marker);
        String hex = base.substring(marker + ":revision:".length());
        if (hex.isBlank()) return null;
        return new GraphRevisionRef(projectId, "sha256:" + hex);
    }

    private record GraphRevisionRef(String projectId, String revision) {}

    private static void registerExpectedGraphs(Set<String> expectedGraphs, String projectId, String revision) {
        if (projectId == null || revision == null || !revision.startsWith("sha256:")) return;
        String hex = revision.substring("sha256:".length());
        expectedGraphs.add(projectId + ":revision:" + hex + ":ontology");
        expectedGraphs.add(projectId + ":revision:" + hex + ":shapes");
    }

    public ReconciliationResult latestGlobal() {
        List<ReconciliationResult> list = recent(1);
        return list.isEmpty() ? null : list.getFirst();
    }

    public List<ReconciliationResult> recent(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        if (io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)) {
            return jdbc.query(
                "SELECT id,status,project_count,missing_tdb_revision_count,release_count,invalid_release_count,orphan_release_artifact_count,details_json,started_at,completed_at " +
                "FROM storage_reconciliation_runs " +
                "WHERE COALESCE(CAST(details_json AS jsonb)->>'scope', 'GLOBAL') <> 'TENANT' " +
                "ORDER BY started_at DESC, completed_at DESC, id DESC LIMIT ?",
                (rs, row) -> mapResult(rs),
                bounded
            );
        }
        return jdbc.query(
            "SELECT id,status,project_count,missing_tdb_revision_count,release_count,invalid_release_count,orphan_release_artifact_count,details_json,started_at,completed_at " +
            "FROM storage_reconciliation_runs " +
            "ORDER BY started_at DESC, completed_at DESC, id DESC",
            (rs, row) -> new ScopedReconciliationRow(rs.getString("details_json"), mapResult(rs))
        ).stream()
            .filter(entry -> isGlobalScope(entry.detailsJson()))
            .limit(bounded)
            .map(ScopedReconciliationRow::result)
            .toList();
    }

    public List<ReconciliationResult> recentForTenant(String tenantId, String organizationId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        if (tenantId == null || tenantId.isBlank() || organizationId == null || organizationId.isBlank()) {
            return List.of();
        }
        List<ScopedReconciliationRow> rows;
        if (io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)) {
            rows = jdbc.query(
                "SELECT id,status,project_count,missing_tdb_revision_count,release_count,invalid_release_count,orphan_release_artifact_count,details_json,started_at,completed_at " +
                "FROM storage_reconciliation_runs " +
                "WHERE COALESCE(CAST(details_json AS jsonb)->>'scope', 'GLOBAL') <> 'TENANT' " +
                "OR (CAST(details_json AS jsonb)->>'scope' = 'TENANT' " +
                "AND CAST(details_json AS jsonb)->>'tenantId' = ? " +
                "AND CAST(details_json AS jsonb)->>'organizationId' = ?) " +
                "ORDER BY started_at DESC, completed_at DESC, id DESC LIMIT ?",
                (rs, row) -> new ScopedReconciliationRow(rs.getString("details_json"), mapResult(rs)),
                tenantId, organizationId, bounded
            );
        } else {
            rows = jdbc.query(
                "SELECT id,status,project_count,missing_tdb_revision_count,release_count,invalid_release_count,orphan_release_artifact_count,details_json,started_at,completed_at " +
                "FROM storage_reconciliation_runs " +
                "ORDER BY started_at DESC, completed_at DESC, id DESC",
                (rs, row) -> new ScopedReconciliationRow(rs.getString("details_json"), mapResult(rs))
            ).stream()
                .filter(entry -> isGlobalScope(entry.detailsJson()) || matchesTenantScope(entry.detailsJson(), tenantId, organizationId))
                .limit(bounded)
                .toList();
        }
        return sanitizeScopedResultsForTenant(rows, tenantId, organizationId);
    }

    private List<ReconciliationResult> sanitizeScopedResultsForTenant(
        List<ScopedReconciliationRow> rows,
        String tenantId,
        String organizationId
    ) {
        boolean hasGlobalRows = rows.stream().anyMatch(entry -> isGlobalScope(entry.detailsJson()));
        Set<String> tenantProjectIds = Set.of();
        Set<String> tenantReleaseIds = Set.of();
        int tenantNamedGraphCount = 0;
        if (hasGlobalRows) {
            tenantProjectIds = new LinkedHashSet<>(jdbc.queryForList(
                "SELECT id FROM projects WHERE tenant_id = ? AND organization_id = ?",
                String.class, tenantId, organizationId
            ));
            tenantReleaseIds = new LinkedHashSet<>(jdbc.queryForList(
                "SELECT r.id FROM releases r JOIN projects p ON p.id = r.project_id WHERE p.tenant_id = ? AND p.organization_id = ?",
                String.class, tenantId, organizationId
            ));
            try {
                final Set<String> ownedProjects = tenantProjectIds;
                List<String> graphs = rdfDataset.listNamedGraphs();
                if (graphs != null) {
                    tenantNamedGraphCount = (int) graphs.stream()
                        .filter(graphName -> {
                            GraphRevisionRef ref = parseGraphRevisionRef(graphName);
                            return ref != null && ownedProjects.contains(ref.projectId());
                        })
                        .count();
                }
            } catch (RuntimeException ex) {
                LOG.warn("Unable to list TDB2 named graphs during tenant reconciliation scoping: {}", ex.getMessage(), ex);
                tenantNamedGraphCount = 0;
            }
        }
        List<ReconciliationResult> sanitized = new ArrayList<>(rows.size());
        for (ScopedReconciliationRow entry : rows) {
            ReconciliationResult res = entry.result();
            if (!isGlobalScope(entry.detailsJson())) {
                sanitized.add(res);
                continue;
            }
            List<String> filteredIssues = res.issues().isEmpty()
                ? List.of()
                : filterGlobalIssuesForTenant(res.issues(), tenantProjectIds, tenantReleaseIds);
            int scopedProjectCount = Math.min(res.projectCount(), tenantProjectIds.size());
            int scopedReleaseCount = Math.min(res.releaseCount(), tenantReleaseIds.size());
            int scopedNamedGraphs = Math.min(res.namedGraphCount(), tenantNamedGraphCount);
            int scopedMissingTdb = (int) filteredIssues.stream().filter(i -> i.startsWith("MISSING_TDB_")).count();
            int scopedInvalidReleases = (int) filteredIssues.stream().filter(i -> i.startsWith("INVALID_RELEASE_PACKAGE:")).count();
            int scopedOrphanTdb = (int) filteredIssues.stream().filter(i -> i.startsWith("ORPHAN_TDB_NAMED_GRAPH:")).count();
            sanitized.add(new ReconciliationResult(
                res.id(), res.status(), scopedProjectCount, scopedMissingTdb,
                scopedReleaseCount, scopedInvalidReleases, 0,
                scopedNamedGraphs, scopedOrphanTdb, filteredIssues,
                res.startedAt(), res.completedAt()
            ));
        }
        return List.copyOf(sanitized);
    }

    private static List<String> filterGlobalIssuesForTenant(
        List<String> issues,
        Set<String> tenantProjectIds,
        Set<String> tenantReleaseIds
    ) {
        List<String> filtered = new ArrayList<>();
        boolean hasForeignDrift = false;
        for (String issue : issues) {
            if (issue == null || issue.isBlank()) continue;
            if (issue.startsWith("RECONCILIATION_FAILED:") || "INVALID_RECONCILIATION_EVIDENCE".equals(issue)) {
                filtered.add(issue);
            } else if (issue.startsWith("MISSING_TDB_")) {
                int sep = issue.indexOf(':');
                String remainder = sep >= 0 ? issue.substring(sep + 1) : "";
                boolean owned = tenantProjectIds.stream().anyMatch(pid -> remainder.startsWith(pid + ":"));
                if (owned) filtered.add(issue);
                else hasForeignDrift = true;
            } else if (issue.startsWith("INVALID_RELEASE_PACKAGE:")) {
                String releaseId = issue.substring("INVALID_RELEASE_PACKAGE:".length());
                if (tenantReleaseIds.contains(releaseId)) filtered.add(issue);
                else hasForeignDrift = true;
            } else if (issue.startsWith("ORPHAN_TDB_NAMED_GRAPH:")) {
                String graphName = issue.substring("ORPHAN_TDB_NAMED_GRAPH:".length());
                GraphRevisionRef ref = parseGraphRevisionRef(graphName);
                if (ref != null && tenantProjectIds.contains(ref.projectId())) filtered.add(issue);
                else hasForeignDrift = true;
            } else {
                hasForeignDrift = true;
            }
        }
        if (hasForeignDrift) {
            filtered.add("GLOBAL_DRIFT_DETECTED");
        }
        return List.copyOf(filtered);
    }

    private List<ReleaseArtifact> findReleasesForTenant(String tenantId, String organizationId) {
        return jdbc.query(
            "SELECT r.id, r.project_id, r.review_id, r.version, r.revision, r.package_sha256, r.zip_path, r.created_at " +
            "FROM releases r JOIN projects p ON p.id = r.project_id " +
            "WHERE p.tenant_id = ? AND p.organization_id = ? ORDER BY r.created_at, r.id",
            (rs, row) -> new ReleaseArtifact(
                rs.getString("id"),
                rs.getString("project_id"),
                rs.getString("review_id"),
                rs.getString("version"),
                rs.getString("revision"),
                rs.getString("package_sha256"),
                Path.of(rs.getString("zip_path")),
                rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
            ),
            tenantId, organizationId
        );
    }

    private boolean isGlobalScope(String detailsJson) {
        try {
            return !"TENANT".equals(json.readTree(detailsJson).path("scope").asText("GLOBAL"));
        } catch (Exception error) {
            LOG.warn("Unable to parse storage reconciliation scope metadata: {}", error.getMessage());
            return true;
        }
    }

    private ReconciliationResult mapResult(java.sql.ResultSet rs) throws java.sql.SQLException {
        String detailsJson = rs.getString("details_json");
        return new ReconciliationResult(
            rs.getString("id"), rs.getString("status"), rs.getInt("project_count"),
            rs.getInt("missing_tdb_revision_count"), rs.getInt("release_count"), rs.getInt("invalid_release_count"),
            rs.getInt("orphan_release_artifact_count"), readIntDetail(detailsJson, "namedGraphCount"),
            readIntDetail(detailsJson, "orphanTdbGraphCount"), readIssues(detailsJson),
            rs.getObject("started_at", java.time.OffsetDateTime.class).toInstant(),
            rs.getObject("completed_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private boolean matchesTenantScope(String detailsJson, String tenantId, String organizationId) {
        try {
            var root = json.readTree(detailsJson);
            return "TENANT".equals(root.path("scope").asText(""))
                && java.util.Objects.equals(tenantId, root.path("tenantId").asText(null))
                && java.util.Objects.equals(organizationId, root.path("organizationId").asText(null));
        } catch (Exception error) {
            LOG.warn("Unable to parse storage reconciliation scope metadata: {}", error.getMessage());
            return false;
        }
    }

    private record ScopedReconciliationRow(String detailsJson, ReconciliationResult result) {}

    private int readIntDetail(String detailsJson, String field) {
        try {
            return json.readTree(detailsJson).path(field).asInt(0);
        } catch (Exception error) {
            LOG.warn("Unable to parse storage reconciliation integer field '{}': {}", field, error.getMessage());
            return 0;
        }
    }

    private List<String> readIssues(String value) {
        try {
            var node = json.readTree(value).path("issues");
            List<String> result = new ArrayList<>();
            node.forEach(item -> result.add(item.asText()));
            return List.copyOf(result);
        } catch (Exception error) {
            LOG.warn("Unable to parse storage reconciliation issues JSON: {}", error.getMessage());
            return List.of("INVALID_RECONCILIATION_EVIDENCE");
        }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalStateException("Unable to serialize reconciliation evidence", error); }
    }

    private static void addBounded(List<String> issues, String issue) {
        if (issues.size() < 100) issues.add(issue);
    }

    public record ReconciliationResult(
        String id,
        String status,
        int projectCount,
        int missingTdbRevisionCount,
        int releaseCount,
        int invalidReleaseCount,
        int orphanReleaseArtifactCount,
        int namedGraphCount,
        int orphanTdbGraphCount,
        List<String> issues,
        Instant startedAt,
        Instant completedAt
    ) {}
}
