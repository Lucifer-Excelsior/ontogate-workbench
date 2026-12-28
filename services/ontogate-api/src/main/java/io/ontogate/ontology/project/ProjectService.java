// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Optional;

@Service
public class ProjectService {
    private static final int MAXIMUM_REVISION_SAVE_EPOCHS = 4096;

    private final ProjectRepository repository;
    private final RdfDatasetStore datasetStore;
    private final AuditService audit;
    private final ProjectAccessService access;
    private final OntologyReferenceRewriteService referenceRewrites;
    private final ABoxTimelineService timeline;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> inFlightRevisionSaves = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> revisionSaveEpoch = new java.util.LinkedHashMap<>(256, 0.75f, true);
    private final Object tdbRevisionMonitor = new Object();

    private final String deploymentMode;

    @Autowired
    public ProjectService(ProjectRepository repository, RdfDatasetStore datasetStore, AuditService audit,
                          ProjectAccessService access, OntologyReferenceRewriteService referenceRewrites,
                          ABoxTimelineService timeline,
                          org.springframework.jdbc.core.JdbcTemplate jdbc,
                          @org.springframework.beans.factory.annotation.Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode) {
        this.repository = repository;
        this.datasetStore = datasetStore;
        this.audit = audit;
        this.access = access;
        this.referenceRewrites = referenceRewrites;
        this.timeline = timeline;
        this.jdbc = jdbc;
        this.deploymentMode = deploymentMode == null ? "LOCAL" : deploymentMode.trim().toUpperCase(java.util.Locale.ROOT);
    }

    public ProjectService(ProjectRepository repository, RdfDatasetStore datasetStore, AuditService audit,
                          ProjectAccessService access, OntologyReferenceRewriteService referenceRewrites,
                          ABoxTimelineService timeline, String deploymentMode) {
        this(repository, datasetStore, audit, access, referenceRewrites, timeline, null, deploymentMode);
    }

    public ProjectService(ProjectRepository repository, RdfDatasetStore datasetStore, AuditService audit,
                          ProjectAccessService access, OntologyReferenceRewriteService referenceRewrites,
                          ABoxTimelineService timeline) {
        this(repository, datasetStore, audit, access, referenceRewrites, timeline, "LOCAL");
    }

    public ProjectService(ProjectRepository repository, RdfDatasetStore datasetStore, AuditService audit,
                          ProjectAccessService access, OntologyReferenceRewriteService referenceRewrites) {
        this(repository, datasetStore, audit, access, referenceRewrites, null);
    }

    /** One invocation owns only the UUID allocated by createPackageImportTarget. */
    public enum ImportCompensation { NOT_REQUIRED, PENDING, CONFIRMED_ROLLBACK, REMOVED, UNKNOWN, FAILED }
    public static final class PackageImportTarget {
        private String projectId;
        private ImportCompensation compensation=ImportCompensation.NOT_REQUIRED;
        private int completion = org.springframework.transaction.support.TransactionSynchronization.STATUS_UNKNOWN;
        public String projectId() { return projectId; }
        public int completion() { return completion; }
        public ImportCompensation compensation() { return compensation; }
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ProjectState createPackageImportTarget(String name,String baseIri,String language,Actor actor,PackageImportTarget target) {
        if(target==null || target.projectId!=null) throw new IllegalArgumentException("New import ownership required");
        return createInternal(name,baseIri,language,actor,"STANDARD",target);
    }

    /** Called outside the write transaction; callbacks only record completion, never hide cleanup errors. */
    public void reconcileFailedPackageImport(PackageImportTarget target,javax.sql.DataSource dataSource) {
        if(target.projectId==null)return;
        boolean persisted;
        try(var connection=dataSource.getConnection()) {
            if(!connection.getAutoCommit())throw new IllegalStateException("Independent auto-commit connection required");
            try(var query=connection.prepareStatement("SELECT COUNT(*) FROM projects WHERE id=?")) {
                query.setString(1,target.projectId);
                try(var rows=query.executeQuery()) {rows.next();persisted=rows.getInt(1)>0;}
            }
        }catch(Exception error) {
            target.compensation=ImportCompensation.UNKNOWN;
            var failure=new io.ontogate.ontology.security.AccessDeniedException(500,"IMPORT_OUTCOME_UNKNOWN:"+target.projectId);
            failure.addSuppressed(error);throw failure;
        }
        if(persisted || target.completion!=org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK) {
            target.compensation=ImportCompensation.UNKNOWN;
            throw new io.ontogate.ontology.security.AccessDeniedException(500,"IMPORT_OUTCOME_UNKNOWN:"+target.projectId);
        }
        target.compensation=ImportCompensation.CONFIRMED_ROLLBACK;
        try {
            datasetStore.removeRolledBackImport(target);
            if(datasetStore.importGraphCount(target)!=0)throw new IllegalStateException("Import graph cleanup incomplete");
            target.compensation=ImportCompensation.REMOVED;
        }catch(Exception error) {
            target.compensation=ImportCompensation.FAILED;
            var failure=new io.ontogate.ontology.security.AccessDeniedException(500,"IMPORT_COMPENSATION_FAILED:"+target.projectId);
            failure.addSuppressed(error);throw failure;
        }
    }

    @Transactional
    public ProjectState create(String name, String baseIri, String defaultLanguage, Actor createdBy) {
        return create(name, baseIri, defaultLanguage, createdBy, "STANDARD");
    }

    /** Governance tier is immutable after creation: PRACTICE permits single-user sign-off; STANDARD enforces two-person review. */
    @Transactional
    public ProjectState create(String name, String baseIri, String defaultLanguage, Actor createdBy, String governanceTier) {
        return createInternal(name,baseIri,defaultLanguage,createdBy,governanceTier,null);
    }

    private ProjectState createInternal(String name,String baseIri,String defaultLanguage,Actor createdBy,String governanceTier,PackageImportTarget target) {
        if (!"STANDARD".equals(governanceTier) && !"PRACTICE".equals(governanceTier)) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException(
                "governanceTier must be STANDARD or PRACTICE: " + governanceTier);
        }
        if ("PRODUCTION".equals(deploymentMode) && "PRACTICE".equals(governanceTier)) {
            throw new io.ontogate.ontology.security.AccessDeniedException(
                403, "PRACTICE governance tier is forbidden in PRODUCTION deployment mode");
        }
        IriSyntax.requireValidAbsoluteIri(baseIri, "baseIri");
        String normalizedLanguage = IriSyntax.requireValidLanguageTag(defaultLanguage, "defaultLanguage");
        String id = "urn:project:" + UUID.randomUUID();
        if(target!=null) {
            target.projectId=id;
            target.compensation=ImportCompensation.PENDING;
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { target.completion=status; }
                });
        }
        Model ontology = ModelFactory.createDefaultModel();
        String ontologyIri = baseIri.endsWith("#") ? baseIri.substring(0, baseIri.length() - 1) : baseIri;
        ontology.add(ontology.createResource(ontologyIri), RDF.type, OWL2.Ontology);
        ontology.add(ontology.createResource(ontologyIri), DCTerms.title, ontology.createLiteral(name, normalizedLanguage));
        ontology.add(DCTerms.title, RDF.type, OWL2.AnnotationProperty);
        Model shapes = ModelFactory.createDefaultModel();
        String revision = revisionOf(ontology, shapes);
        Instant now = Instant.now();
        ProjectState state = new ProjectState(id, name, baseIri, normalizedLanguage, ontology, shapes, revision, now);
        if (target == null) {
            persistTdbRevisionWithRefCountedRollback(state);
        } else {
            datasetStore.saveRevision(id, revision, ontology, shapes);
        }
        repository.insert(new ProjectMetadata(id, name, baseIri, normalizedLanguage, revision, now, now), createdBy, governanceTier);
        repository.recordRevision(id, revision, "INIT", now);
        access.addCreator(id, createdBy);
        if ("LOCAL".equalsIgnoreCase(deploymentMode) && "STANDARD".equalsIgnoreCase(governanceTier)
            && "urn:user:local-owner".equals(createdBy.id())
            && "urn:tenant:local".equals(createdBy.tenantId())
            && "urn:organization:local".equals(createdBy.organizationId())) {
            access.addMember(id, createdBy, "urn:user:local-reviewer", "Local Reviewer",
                java.util.Set.of(io.ontogate.ontology.security.ProjectRole.REVIEWER));
        }
        audit.record(id, "project.created", createdBy.id(), id, revision,
            "Project and initial semantic revision created (governance tier " + governanceTier + ")");
        return state;
    }

    public String governanceTier(String projectId) {
        return repository.governanceTier(projectId);
    }

    public List<ProjectState> list(Actor actor) {
        return repository.findByActor(actor).stream().map(metadata -> {
            try {
                return state(metadata, metadata.currentRevision());
            } catch (RuntimeException error) {
                org.slf4j.LoggerFactory.getLogger(ProjectService.class).warn(
                    "Falling back to metadata-only project summary for {} (revision {}): {}",
                    metadata.id(), metadata.currentRevision(), error.getMessage()
                );
                return new ProjectState(
                    metadata.id(), metadata.name(), metadata.baseIri(), metadata.defaultLanguage(),
                    ModelFactory.createDefaultModel(), ModelFactory.createDefaultModel(),
                    metadata.currentRevision(), metadata.createdAt()
                );
            }
        }).toList();
    }

    public ProjectState get(String id) {
        ProjectMetadata metadata = metadata(id);
        return state(metadata, metadata.currentRevision());
    }

    /** Acquires a PostgreSQL row-level FOR UPDATE lock on the project row and loads its current state. */
    public ProjectState lockAndGet(String id) {
        ProjectMetadata metadata = repository.lockById(id).orElseThrow(() -> new ProjectNotFoundException(id));
        return state(metadata, metadata.currentRevision());
    }

    public void requireExists(String id) {
        metadata(id);
    }

    public Optional<Instant> revisionRecordedAt(String id, String revision) {
        return repository.findRevisionRecordedAt(id, revision);
    }

    public boolean hasRevision(String id, String revision) {
        if (revision == null || revision.isBlank() || !revision.startsWith("sha256:")) return false;
        metadata(id);
        return repository.hasCommittedRevision(id, revision) && datasetStore.hasOntologyRevision(id, revision);
    }

    public ProjectState getRevision(String id, String revision) {
        if (revision == null || revision.isBlank() || !revision.startsWith("sha256:")) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Base revision is required and must be a valid sha256 revision");
        }
        ProjectMetadata metadata = metadata(id);
        if (!repository.hasCommittedRevision(id, revision)) {
            throw new RevisionNotFoundException("Semantic revision not found: " + revision);
        }
        return state(metadata, revision);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ProjectState replace(String expectedRevision, ProjectState state) {
        return replace(expectedRevision, state, Instant.now());
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ProjectState replace(String expectedRevision, ProjectState state, Instant commitAt) {
        ProjectMetadata locked = repository.lockById(state.id()).orElseThrow(() -> new ProjectNotFoundException(state.id()));
        if (!locked.currentRevision().equals(expectedRevision)) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Base revision conflict");
        }
        persistTdbRevisionWithRefCountedRollback(state);
        if (!repository.updateRevision(state.id(), expectedRevision, state.revision(), commitAt)) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Base revision conflict");
        }
        repository.recordRevision(state.id(), state.revision(), "COMMIT", commitAt);
        return state;
    }

    /**
     * Persists an immutable semantic revision without advancing the project's main pointer.
     * Ontology branches use this to keep real, addressable RDF revisions while remaining
     * isolated from the reviewed main line.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ProjectState saveDetachedRevision(ProjectState state) {
        metadata(state.id());
        persistTdbRevisionWithRefCountedRollback(state);
        repository.recordRevision(state.id(), state.revision(), "BRANCH", Instant.now());
        return state;
    }

    private void persistTdbRevisionWithRefCountedRollback(ProjectState state) {
        String key = state.id() + "|" + state.revision();
        boolean existedBeforeCommitted;
        boolean txActive = TransactionSynchronizationManager.isSynchronizationActive();
        synchronized (tdbRevisionMonitor) {
            existedBeforeCommitted = repository.hasCommittedRevision(state.id(), state.revision())
                && datasetStore.hasOntologyRevision(state.id(), state.revision());
            datasetStore.saveRevision(state.id(), state.revision(), state.ontology(), state.shapes());
            revisionSaveEpoch.merge(key, 1L, Long::sum);
            evictOldestIdleRevisionSaveEpochsLocked(key);
            if (txActive) {
                inFlightRevisionSaves.merge(key, 1, Integer::sum);
            }
        }
        if (txActive) {
            try {
                registerTdbRollbackCleanup(state.id(), state.revision(), key, existedBeforeCommitted);
            } catch (RuntimeException error) {
                synchronized (tdbRevisionMonitor) {
                    inFlightRevisionSaves.compute(key, (k, cur) -> (cur == null || cur <= 1) ? null : cur - 1);
                }
                throw error;
            }
        }
    }

    @Transactional
    public ProjectState restore(String id, String targetRevision, String expectedRevision, Actor actor, String reason) {
        ProjectMetadata locked = repository.lockById(id).orElseThrow(() -> new ProjectNotFoundException(id));
        if (access != null && actor != null) {
            access.requireRole(id, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
        }
        if (!locked.currentRevision().equals(expectedRevision)) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Base revision conflict");
        }
        if (locked.currentRevision().equals(targetRevision)) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Target revision is already current");
        }
        ProjectState target = getRevision(id, targetRevision);
        ProjectState current;
        try {
            current = state(locked, locked.currentRevision());
        } catch (RevisionNotFoundException missingCurrentGraph) {
            current = new ProjectState(
                locked.id(), locked.name(), locked.baseIri(), locked.defaultLanguage(),
                ModelFactory.createDefaultModel(), ModelFactory.createDefaultModel(),
                locked.currentRevision(), locked.createdAt()
            );
        }
        io.ontogate.ontology.collaboration.OntologyCollaborationV2Service.verifyNoConflictingGraphEditLeases(
            jdbc, id, current, target, actor.id()
        );
        Instant now = ABoxTimelineService.normalizeMicros(Instant.now());
        if (!repository.updateRevision(id, expectedRevision, targetRevision, now)) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Base revision conflict");
        }
        referenceRewrites.reconcileRestore(id, expectedRevision, targetRevision, actor.id());
        if (timeline != null) {
            timeline.restoreToRevision(id, "urn:restore:" + UUID.randomUUID(), targetRevision, target.ontology(), now);
        }
        repository.recordRevision(id, targetRevision, "RESTORE", now);
        audit.record(
            id, "project.revision.restored", actor.id(), id, targetRevision,
            "Restored semantic revision from " + expectedRevision + " to " + targetRevision +
                (reason == null || reason.isBlank() ? "" : "; reason=" + reason.trim())
        );
        return target;
    }

    private void evictOldestIdleRevisionSaveEpochsLocked(String activeKey) {
        if (revisionSaveEpoch.size() <= MAXIMUM_REVISION_SAVE_EPOCHS) return;
        var iterator = revisionSaveEpoch.entrySet().iterator();
        while (revisionSaveEpoch.size() > MAXIMUM_REVISION_SAVE_EPOCHS && iterator.hasNext()) {
            var entry = iterator.next();
            if (!entry.getKey().equals(activeKey) && !inFlightRevisionSaves.containsKey(entry.getKey())) {
                iterator.remove();
            }
        }
    }

    private void registerTdbRollbackCleanup(String projectId, String revision, String key, boolean existedBeforeCommitted) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                boolean shouldCheckRollback;
                long observedEpoch;
                synchronized (tdbRevisionMonitor) {
                    Integer next = inFlightRevisionSaves.compute(key, (k, cur) -> (cur == null || cur <= 1) ? null : cur - 1);
                    int remaining = next == null ? 0 : next;
                    observedEpoch = revisionSaveEpoch.getOrDefault(key, 0L);
                    shouldCheckRollback = (status == STATUS_ROLLED_BACK && remaining == 0 && !existedBeforeCommitted);
                }
                if (!shouldCheckRollback) {
                    return;
                }
                try {
                    boolean committed = isCommittedOnFreshConnection(projectId, revision);
                    if (!committed) {
                        synchronized (tdbRevisionMonitor) {
                            if (inFlightRevisionSaves.getOrDefault(key, 0) == 0
                                && revisionSaveEpoch.getOrDefault(key, 0L) == observedEpoch) {
                                datasetStore.removeRevisionIfPresent(projectId, revision);
                            }
                        }
                    }
                } catch (RuntimeException cleanupError) {
                    org.slf4j.LoggerFactory.getLogger(ProjectService.class).warn(
                        "Best-effort TDB2 rollback cleanup failed for {} {}: {}",
                        projectId, revision, cleanupError.getMessage()
                    );
                }
            }
        });
    }

    private boolean isCommittedOnFreshConnection(String projectId, String revision) {
        if (jdbc != null && jdbc.getDataSource() != null) {
            try (var conn = jdbc.getDataSource().getConnection();
                 var ps = conn.prepareStatement("SELECT COUNT(*) FROM project_revisions WHERE project_id = ? AND revision = ?")) {
                ps.setString(1, projectId);
                ps.setString(2, revision);
                try (var rs = ps.executeQuery()) {
                    return rs.next() && rs.getInt(1) > 0;
                }
            } catch (java.sql.SQLException dbUnavailable) {
                org.slf4j.LoggerFactory.getLogger(ProjectService.class).warn(
                    "Unable to verify committed revision {} for {} on fresh connection; failing closed to preserve TDB2 revision: {}",
                    revision, projectId, dbUnavailable.getMessage()
                );
                return true;
            }
        }
        return repository.hasCommittedRevision(projectId, revision);
    }

    public ProjectState copyWithModels(ProjectState source, Model ontology, Model shapes) {
        return new ProjectState(
            source.id(), source.name(), source.baseIri(), source.defaultLanguage(),
            ontology, shapes, revisionOf(ontology, shapes), source.createdAt()
        );
    }

    public static Model copy(Model source) {
        return ModelFactory.createDefaultModel().add(source);
    }

    public static String revisionOf(Model ontology, Model shapes) {
        try {
            String material = canonicalLines(ontology) + "\n--SHAPES--\n" + canonicalLines(shapes);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to calculate semantic revision", error);
        }
    }

    private static String canonicalLines(Model model) {
        Model canonical = RdfCanonicalizer.canonicalizeModel(model);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RDFDataMgr.write(output, canonical, Lang.NTRIPLES);
        // Joining once is linear. Repeated String concatenation here was quadratic and
        // exhausted the local API process while calculating revisions for large ontologies.
        return output.toString(StandardCharsets.UTF_8).lines().sorted().collect(Collectors.joining("\n", "", "\n"));
    }

    private ProjectMetadata metadata(String id) {
        return repository.findById(id).orElseThrow(() -> new ProjectNotFoundException(id));
    }

    private ProjectState state(ProjectMetadata metadata, String revision) {
        Model ontology = datasetStore.loadOntology(metadata.id(), revision);
        Model shapes = datasetStore.loadShapes(metadata.id(), revision);
        applyProjectBasePrefixIfUsed(ontology, metadata.baseIri());
        applyProjectBasePrefixIfUsed(shapes, metadata.baseIri());
        return new ProjectState(
            metadata.id(), metadata.name(), metadata.baseIri(), metadata.defaultLanguage(),
            ontology, shapes,
            revision, metadata.createdAt()
        );
    }

    public static void applyProjectBasePrefixIfUsed(Model model, String baseIri) {
        RdfDatasetStore.assignUsedStandardPrefixes(model);
        if (baseIri == null || baseIri.isBlank()) return;
        boolean usesBase = model.listStatements().toList().stream().anyMatch(st ->
            (st.getSubject().isURIResource() && st.getSubject().getURI().startsWith(baseIri))
                || st.getPredicate().getURI().startsWith(baseIri)
                || (st.getObject().isURIResource() && st.getObject().asResource().getURI().startsWith(baseIri))
        );
        if (usesBase && model.getNsURIPrefix(baseIri) == null && model.getNsPrefixURI("") == null) {
            model.setNsPrefix("", baseIri);
        }
    }
}
