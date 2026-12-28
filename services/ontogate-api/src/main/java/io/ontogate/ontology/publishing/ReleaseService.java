// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.collaboration.CollaborationService;
import io.ontogate.ontology.governance.ReviewService;
import io.ontogate.ontology.governance.ReviewStatus;
import io.ontogate.ontology.materialization.MaterializationService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.quality.QualityGovernanceService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.temporal.ABoxTimelineService;

@Service
public class ReleaseService {
    private static final Logger LOG = LoggerFactory.getLogger(ReleaseService.class);

    private final ProjectService projects;
    private final QualityGovernanceService quality;
    private final ReviewService reviews;
    private final ReleaseRepository repository;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final CollaborationService collaboration;
    private final ABoxTimelineService timeline;
    private final MaterializationService materializations;
    private final TransactionTemplate txTemplate;
    private final ProjectAccessService access;
    private final Path releaseRoot;

    @Autowired
    public ReleaseService(
        ProjectService projects,
        QualityGovernanceService quality,
        ReviewService reviews,
        ReleaseRepository repository,
        AuditService audit,
        ObjectMapper objectMapper,
        CollaborationService collaboration,
        ABoxTimelineService timeline,
        MaterializationService materializations,
        PlatformTransactionManager transactionManager,
        ProjectAccessService access,
        @Value("${ontology.platform.release-directory}") String releaseDirectory
    ) {
        this.projects = projects;
        this.quality = quality;
        this.reviews = reviews;
        this.repository = repository;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.collaboration = collaboration;
        this.timeline = timeline;
        this.materializations = materializations;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.access = access;
        this.releaseRoot = Path.of(releaseDirectory).toAbsolutePath().normalize();
    }

    public ReleaseService(
        ProjectService projects,
        QualityGovernanceService quality,
        ReviewService reviews,
        ReleaseRepository repository,
        AuditService audit,
        ObjectMapper objectMapper,
        CollaborationService collaboration,
        ABoxTimelineService timeline,
        MaterializationService materializations,
        PlatformTransactionManager transactionManager,
        String releaseDirectory
    ) {
        this(projects, quality, reviews, repository, audit, objectMapper, collaboration, timeline, materializations, transactionManager, null, releaseDirectory);
    }

    public ReleaseService(
        ProjectService projects,
        QualityGovernanceService quality,
        ReviewService reviews,
        ReleaseRepository repository,
        AuditService audit,
        ObjectMapper objectMapper,
        CollaborationService collaboration,
        ABoxTimelineService timeline,
        MaterializationService materializations,
        String releaseDirectory
    ) {
        this(projects, quality, reviews, repository, audit, objectMapper, collaboration, timeline, materializations, null, null, releaseDirectory);
    }

    public ReleaseService(
        ProjectService projects,
        QualityGovernanceService quality,
        ReviewService reviews,
        ReleaseRepository repository,
        AuditService audit,
        ObjectMapper objectMapper,
        CollaborationService collaboration,
        ABoxTimelineService timeline,
        String releaseDirectory
    ) {
        this(projects, quality, reviews, repository, audit, objectMapper, collaboration, timeline, null, null, null, releaseDirectory);
    }

    public ReleaseService(
        ProjectService projects,
        QualityGovernanceService quality,
        ReviewService reviews,
        ReleaseRepository repository,
        AuditService audit,
        ObjectMapper objectMapper,
        CollaborationService collaboration,
        String releaseDirectory
    ) {
        this(projects, quality, reviews, repository, audit, objectMapper, collaboration, null, null, null, null, releaseDirectory);
    }

    public ReleaseArtifact release(String projectId, String version, String reviewId, String releasedBy) {
        if (version == null || !version.matches("^[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?$")) throw failed(projectId, version, releasedBy, "Version must use semantic version syntax", null);
        if (repository.existsByProjectAndVersion(projectId, version)) throw new ReleaseRejectedException("Release version already exists");
        var review = reviews.get(reviewId);
        if (!review.projectId().equals(projectId)) {
            throw new ReleaseRejectedException("Resource not found");
        }
        if (review.status() != ReviewStatus.APPROVED) throw failed(projectId, version, releasedBy, "Release requires an approved review", null);
        ProjectState project = projects.getRevision(projectId, review.revision());
        Instant reviewCutoff = ABoxTimelineService.normalizeMicros(
            review.decidedAt() != null ? review.decidedAt() : review.createdAt()
        );
        verifyTimelineUnmodifiedSinceReview(projectId, review.revision(), projects.get(projectId).revision(), reviewCutoff);
        Model materializedBeforeGate = materializations != null
            ? materializations.activeModelForRevision(projectId, project.revision())
            : org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
        Model candidateOntology = ProjectService.copy(project.ontology());
        if (!materializedBeforeGate.isEmpty()) {
            candidateOntology.add(materializedBeforeGate);
        }
        ProjectState releaseCandidate = new ProjectState(
            project.id(), project.name(), project.baseIri(), project.defaultLanguage(),
            candidateOntology, project.shapes(), project.revision(), project.createdAt()
        );
        // Run quality gate in its own short committed transaction so no outer connection is held while gating.
        var report = quality.runGate(projectId, releaseCandidate, releasedBy);
        if (!"PASSED".equals(report.status())) throw failed(projectId, version, releasedBy, "Quality policy v" + report.policyVersion() + " failed with " + report.blockerCount() + " blocker(s)", null);

        List<String> approvedBy = List.of(actorIri(review.decidedBy()));
        String releaseId = UUID.randomUUID().toString();
        Path stagingDirectory = releaseRoot.resolve(".staging-" + releaseId).normalize();
        Path stagingZip = releaseRoot.resolve(".staging-" + releaseId + ".zip").normalize();
        Path zip = releaseRoot.resolve(releaseId + ".zip").normalize();
        if (!stagingDirectory.startsWith(releaseRoot) || !stagingZip.startsWith(releaseRoot) || !zip.startsWith(releaseRoot)) {
            throw new ReleaseRejectedException("Unsafe release path");
        }
        try {
            Files.createDirectories(stagingDirectory);
            Model releasedOntology = ProjectService.copy(candidateOntology);
            ProjectService.applyProjectBasePrefixIfUsed(releasedOntology, project.baseIri());
            Model releasedShapes = ProjectService.copy(project.shapes());
            ProjectService.applyProjectBasePrefixIfUsed(releasedShapes, project.baseIri());
            writeModel(stagingDirectory.resolve("ontology.ttl"), releasedOntology);
            writeModel(stagingDirectory.resolve("shapes.ttl"), releasedShapes);
            Files.writeString(stagingDirectory.resolve("provenance.ttl"), provenance(project, version, approvedBy), StandardCharsets.UTF_8);

            Instant snapshotTimelineCutoff = resolveTimelineCutoff(projectId, project.revision(), review.createdAt());
            byte[] timelineBytes = timeline != null
                ? timeline.exportTimelineTurtle(projectId, snapshotTimelineCutoff)
                : "# No bi-temporal timeline configured.\n".getBytes(StandardCharsets.UTF_8);
            Files.write(stagingDirectory.resolve("timeline.ttl"), timelineBytes);

            Map<String, String> integrity = new LinkedHashMap<>();
            for (String file : List.of("ontology.ttl", "shapes.ttl", "provenance.ttl", "timeline.ttl")) {
                integrity.put(file, sha256(Files.readAllBytes(stagingDirectory.resolve(file))));
            }
            Map<String, Object> manifest = manifest(project, version, approvedBy, integrity, report);
            Files.writeString(
                stagingDirectory.resolve("manifest.json"),
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest) + "\n",
                StandardCharsets.UTF_8
            );
            zip(stagingDirectory, stagingZip);
            String packageSha256 = sha256(stagingZip);

            return inTx(() -> {
                ProjectState locked = projects.lockAndGet(projectId);
                requirePublisherRoleUnderLock(projectId, releasedBy);
                if (repository.existsByProjectAndVersion(projectId, version)) {
                    throw new ReleaseRejectedException("Release version already exists");
                }
                verifyTimelineUnmodifiedSinceReview(projectId, review.revision(), locked.revision(), reviewCutoff);
                Model materializedUnderLock = materializations != null
                    ? materializations.activeModelForRevision(projectId, project.revision())
                    : org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
                if (!materializedUnderLock.isIsomorphicWith(materializedBeforeGate)) {
                    throw new DeferredReleaseFailure("Materialized ABox statements changed concurrently during release gate verification; rerun release", null);
                }
                Instant lockedTimelineCutoff = resolveTimelineCutoff(projectId, project.revision(), review.createdAt());
                if (!java.util.Objects.equals(snapshotTimelineCutoff, lockedTimelineCutoff)) {
                    throw new DeferredReleaseFailure("Bi-temporal timeline changed concurrently during release packaging; rerun release", null);
                }
                try {
                    Files.move(stagingZip, zip, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCompletion(int status) {
                                    if (status == STATUS_ROLLED_BACK) {
                                        deleteQuietly(zip);
                                    }
                                }
                            }
                        );
                    }
                    ReleaseArtifact artifact = new ReleaseArtifact(releaseId, projectId, reviewId, version, project.revision(), packageSha256, zip, Instant.now());
                    repository.insert(artifact);
                    audit.record(projectId, "release.created", releasedBy, releaseId, project.revision(), "Published version " + version);
                    return artifact;
                } catch (IOException ioError) {
                    throw new DeferredReleaseFailure("Release package build failed", ioError);
                }
            });
        } catch (DeferredReleaseFailure deferred) {
            deleteQuietly(zip);
            throw failed(projectId, version, releasedBy, deferred.getMessage(), deferred.getCause());
        } catch (IOException error) {
            deleteQuietly(zip);
            throw failed(projectId, version, releasedBy, "Release package build failed", error);
        } catch (RuntimeException error) {
            deleteQuietly(zip);
            throw error;
        } finally {
            deleteQuietly(stagingZip);
            deleteRecursively(stagingDirectory);
        }
    }

    private Instant resolveTimelineCutoff(String projectId, String revision, Instant fallbackCreatedAt) {
        Instant revRecordedAt = projects.revisionRecordedAt(projectId, revision).orElse(null);
        Instant aboxRecordedAt = timeline != null
            ? timeline.latestRecordedAtForRevision(projectId, revision)
            : null;
        if (aboxRecordedAt != null && revRecordedAt != null) {
            return aboxRecordedAt.isAfter(revRecordedAt) ? aboxRecordedAt : revRecordedAt;
        }
        if (aboxRecordedAt != null) return aboxRecordedAt;
        if (revRecordedAt != null) return revRecordedAt;
        return fallbackCreatedAt;
    }

    private void verifyTimelineUnmodifiedSinceReview(
        String projectId, String reviewedRevision, String currentHeadRevision, Instant reviewCutoff
    ) {
        if (timeline == null || reviewCutoff == null) return;
        boolean modified = false;
        if (reviewedRevision != null && reviewedRevision.equals(currentHeadRevision)) {
            Instant latestMutation = timeline.latestMutationAt(projectId).orElse(null);
            if (latestMutation != null && latestMutation.isAfter(reviewCutoff)) {
                modified = true;
            }
        }
        Instant revAboxAt = timeline.latestRecordedAtForRevision(projectId, reviewedRevision);
        if (revAboxAt != null && ABoxTimelineService.normalizeMicros(revAboxAt).isAfter(reviewCutoff)) {
            modified = true;
        }
        Instant revRecordedAt = projects.revisionRecordedAt(projectId, reviewedRevision).orElse(null);
        if (revRecordedAt != null && ABoxTimelineService.normalizeMicros(revRecordedAt).isAfter(reviewCutoff)) {
            modified = true;
        }
        if (modified) {
            throw new ReleaseRejectedException(
                "Bi-temporal ABox timeline was modified after review approval; submit and approve a fresh review before releasing"
            );
        }
    }

    private <T> T inTx(Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    private static final class DeferredReleaseFailure extends RuntimeException {
        DeferredReleaseFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException cleanupError) {
            LOG.warn("Failed to clean up release artifact path {}", path, cleanupError);
        }
    }

    private static void deleteRecursively(Path directory) {
        if (directory == null || !Files.exists(directory)) return;
        try (var stream = Files.walk(directory)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(ReleaseService::deleteQuietly);
        } catch (IOException cleanupError) {
            LOG.warn("Failed to clean up temporary release directory {}", directory, cleanupError);
        }
    }

    private void requirePublisherRoleUnderLock(String projectId, String actorId) {
        if (access == null || actorId == null || actorId.isBlank()) return;
        java.util.Set<ProjectRole> roles = access.roles(projectId, actorId);
        if (roles.contains(ProjectRole.OWNER) || roles.contains(ProjectRole.PUBLISHER)) return;
        throw new AccessDeniedException(403, "Project role required: [PUBLISHER]");
    }

    public ReleaseArtifact get(String id) {
        return repository.findById(id).orElseThrow(() -> new ReleaseRejectedException("Release not found"));
    }

    public List<ReleaseArtifact> list(String projectId) {
        return repository.findByProject(projectId);
    }

    public ReleasePackageDownload prepareDownload(ReleaseArtifact artifact) {
        Path expectedPath = releaseRoot.resolve(artifact.id() + ".zip").normalize();
        Path packagePath = artifact.zipPath().toAbsolutePath().normalize();
        if (!expectedPath.startsWith(releaseRoot) || !packagePath.equals(expectedPath)) {
            throw new ReleaseRejectedException("Release package path failed integrity verification");
        }
        try {
            if (!Files.isRegularFile(packagePath, LinkOption.NOFOLLOW_LINKS)) {
                throw new ReleaseRejectedException("Release package is unavailable");
            }
            long size = Files.size(packagePath);
            if (size <= 0) throw new ReleaseRejectedException("Release package size failed integrity verification");
            String actualSha256 = sha256(packagePath);
            if (!actualSha256.equals(artifact.packageSha256())) {
                throw new ReleaseRejectedException("Release package SHA-256 failed integrity verification");
            }
            return new ReleasePackageDownload(
                artifact,
                new VerifiedReleasePackageResource(packagePath, size, artifact.packageSha256()),
                size
            );
        } catch (IOException error) {
            throw new ReleaseRejectedException("Release package could not be verified", error);
        }
    }

    private Map<String, Object> manifest(ProjectState project, String version, List<String> approvedBy, Map<String, String> integrity,
                                         io.ontogate.ontology.quality.QualityModels.QualityRun qualityRun) {
        Map<String, Object> entrypoints = new LinkedHashMap<>();
        entrypoints.put("ontology", "ontology.ttl");
        entrypoints.put("shapes", "shapes.ttl");
        entrypoints.put("provenance", "provenance.ttl");
        entrypoints.put("timeline", "timeline.ttl");
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("generatedBy", "urn:service:ontogate-api");
        provenance.put("changeSet", "urn:revision:" + project.revision().substring("sha256:".length()));
        provenance.put("approvedBy", approvedBy);
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("specVersion", "0.1");
        manifest.put("id", project.id() + ":package");
        manifest.put("name", Map.of(project.defaultLanguage(), project.name()));
        manifest.put("version", version);
        manifest.put("baseIri", project.baseIri());
        manifest.put("versionIri", ontologyIri(project.baseIri()) + "/" + version);
        manifest.put("createdAt", Instant.now().toString());
        manifest.put("languages", List.of(project.defaultLanguage()));
        manifest.put("profiles", List.of("RDF-1.1", "RDFS-1.1", "OWL-2-EL", "SHACL-1.0-Core", "SPARQL-1.1"));
        manifest.put("entrypoints", entrypoints);
        manifest.put("dependencies", List.of());
        manifest.put("integrity", integrity);
        manifest.put("provenance", provenance);
        manifest.put("qualityEvidence", Map.ofEntries(
            Map.entry("runId", qualityRun.id()),
            Map.entry("policyId", qualityRun.policyId()),
            Map.entry("policyVersion", qualityRun.policyVersion()),
            Map.entry("status", qualityRun.status()),
            Map.entry("blockerCount", qualityRun.blockerCount()),
            Map.entry("warningCount", qualityRun.warningCount()),
            Map.entry("waivedCount", qualityRun.waivedCount()),
            Map.entry("findingsSha256", qualityRun.findingsSha256())
        ));
        return manifest;
    }

    private static String ontologyIri(String baseIri) {
        String normalized = baseIri == null ? "" : baseIri.trim();
        while (normalized.endsWith("#") || normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String actorIri(String actorId) {
        String raw = actorId == null ? "unknown" : actorId.trim();
        if (raw.matches("^[A-Za-z][A-Za-z0-9+.-]*:[^\\s<>\"{}|\\\\^`]+$")) {
            return raw;
        }
        return "urn:actor:" + java.net.URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String provenance(ProjectState project, String version, List<String> approvedBy) {
        Model model = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
        model.setNsPrefix("dcterms", "http://purl.org/dc/terms/");
        model.setNsPrefix("prov", "http://www.w3.org/ns/prov#");
        var entity = model.createResource(ontologyIri(project.baseIri()) + "/" + version);
        var provEntity = model.createResource("http://www.w3.org/ns/prov#Entity");
        var wasGeneratedBy = model.createProperty("http://www.w3.org/ns/prov#", "wasGeneratedBy");
        var wasAttributedTo = model.createProperty("http://www.w3.org/ns/prov#", "wasAttributedTo");
        entity.addProperty(org.apache.jena.vocabulary.RDF.type, provEntity);
        entity.addProperty(org.apache.jena.vocabulary.DCTerms.title, project.name() == null ? "" : project.name());
        String revSuffix = project.revision().startsWith("sha256:")
            ? project.revision().substring("sha256:".length())
            : project.revision();
        entity.addProperty(wasGeneratedBy, model.createResource("urn:revision:" + revSuffix));
        for (String approver : approvedBy) {
            entity.addProperty(wasAttributedTo, model.createResource(actorIri(approver)));
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        RDFDataMgr.write(out, model, Lang.TURTLE);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void writeModel(Path path, Model model) throws IOException {
        try (var output = Files.newOutputStream(path)) {
            RDFDataMgr.write(output, model, Lang.TURTLE);
        }
    }

    private static void zip(Path directory, Path target) throws IOException {
        List<Path> files;
        try (var stream = Files.walk(directory)) {
            files = stream.filter(Files::isRegularFile).sorted(Comparator.comparing(Path::toString)).toList();
        }
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(target))) {
            for (Path file : files) {
                output.putNextEntry(new ZipEntry(directory.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, output);
                output.closeEntry();
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private ReleaseRejectedException failed(String projectId, String version, String actorId, String message, Throwable cause) {
        String safeVersion = version == null || version.isBlank() ? "invalid-version" : version;
        collaboration.upsertAutomated(projectId, "release-failed:" + safeVersion, "Release failed: " + safeVersion, message,
            "RELEASE", projectId + ":release:" + safeVersion, safeVersion, "/releases", "CRITICAL", actorId, actorId);
        return cause == null ? new ReleaseRejectedException(message) : new ReleaseRejectedException(message, cause);
    }

}
