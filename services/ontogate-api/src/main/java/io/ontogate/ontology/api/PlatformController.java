// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.rdf.model.Model;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.audit.AuditEvent;
import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.changes.ChangeSetRequest;
import io.ontogate.ontology.changes.ChangeSetService;
import io.ontogate.ontology.changes.OntologyDiffService;
import io.ontogate.ontology.changes.OntologyDiffService.SemanticDiff;
import io.ontogate.ontology.changes.ChangeSetJournal.ChangeSetSummary;
import io.ontogate.ontology.governance.ReviewService;
import io.ontogate.ontology.governance.ReviewState;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.ProjectNamespaceService;
import io.ontogate.ontology.project.ProjectNamespaceService.NamespaceBinding;
import io.ontogate.ontology.project.ProjectNamespaceService.NamespaceInput;
import io.ontogate.ontology.project.OntologyRelationshipService;
import io.ontogate.ontology.project.OntologyRelationshipService.RelationshipView;
import io.ontogate.ontology.project.OntologyGraphService;
import io.ontogate.ontology.project.OntologyGraphService.OntologyGraph;
import io.ontogate.ontology.project.OntologyGraphService.OntologyNeighborhood;
import io.ontogate.ontology.project.OntologyGraphService.EntityDetail;
import io.ontogate.ontology.project.OntologyGraphService.EntityCatalog;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.OntologyImportService.ImportResult;
import io.ontogate.ontology.project.OntologyImportService.ImportPreflight;
import io.ontogate.ontology.project.OntologyImpactService;
import io.ontogate.ontology.project.OntologyImpactService.EntityImpact;
import io.ontogate.ontology.publishing.ReleaseService;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ActorResolver;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectMember;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.ConnectorModels.MaskingRule;
import io.ontogate.ontology.solution.ConnectorModels.QueryParameterDefinition;
import io.ontogate.ontology.validation.ValidationService;

@RestController
@RequestMapping("/api/v1")
public class PlatformController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";

    private final ProjectService projects;
    private final ChangeSetService changes;
    private final OntologyDiffService ontologyDiffs;
    private final ValidationService validation;
    private final ReviewService reviews;
    private final ReleaseService releases;
    private final AuditService audit;
    private final ActorResolver actors;
    private final ProjectAccessService access;
    private final OntologyImportService ontologyImports;
    private final OntologyGraphService ontologyGraphs;
    private final io.ontogate.ontology.materialization.MaterializationService materializations;
    private final ProjectNamespaceService projectNamespaces;
    private final OntologyRelationshipService ontologyRelationships;
    private final OntologyImpactService ontologyImpact;
    private final String defaultGovernanceTier;
    private final String deploymentMode;

    public PlatformController(
        ProjectService projects,
        ChangeSetService changes,
        OntologyDiffService ontologyDiffs,
        ValidationService validation,
        ReviewService reviews,
        ReleaseService releases,
        AuditService audit,
        ActorResolver actors,
        ProjectAccessService access,
        OntologyImportService ontologyImports,
        OntologyGraphService ontologyGraphs,
        io.ontogate.ontology.materialization.MaterializationService materializations,
        ProjectNamespaceService projectNamespaces,
        OntologyRelationshipService ontologyRelationships,
        OntologyImpactService ontologyImpact,
        @org.springframework.beans.factory.annotation.Value("${ontology.platform.default-governance-tier:STANDARD}")
        String defaultGovernanceTier,
        @org.springframework.beans.factory.annotation.Value("${ontology.platform.security.deployment-mode:LOCAL}")
        String deploymentMode
    ) {
        this.projects = projects;
        this.changes = changes;
        this.ontologyDiffs = ontologyDiffs;
        this.validation = validation;
        this.reviews = reviews;
        this.releases = releases;
        this.audit = audit;
        this.actors = actors;
        this.access = access;
        this.ontologyImports = ontologyImports;
        this.ontologyGraphs = ontologyGraphs;
        this.materializations = materializations;
        this.projectNamespaces = projectNamespaces;
        this.ontologyRelationships = ontologyRelationships;
        this.ontologyImpact = ontologyImpact;
        this.defaultGovernanceTier = "PRACTICE".equalsIgnoreCase(defaultGovernanceTier) ? "PRACTICE" : "STANDARD";
        this.deploymentMode = deploymentMode == null ? "LOCAL" : deploymentMode.trim().toUpperCase(java.util.Locale.ROOT);
    }

    private String resolveGovernanceTier(String requested) {
        String tier = (requested == null || requested.isBlank())
            ? defaultGovernanceTier
            : requested.trim().toUpperCase(java.util.Locale.ROOT);
        if ("PRODUCTION".equals(deploymentMode) && "PRACTICE".equals(tier)) {
            throw new io.ontogate.ontology.security.AccessDeniedException(
                403, "PRACTICE governance tier is disabled in PRODUCTION deployment mode"
            );
        }
        return tier;
    }

    @GetMapping("/health")
    public HealthResponse health() {
        return new HealthResponse("ok", "ontogate-api");
    }

    @GetMapping("/identity")
    public IdentityResponse identity(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        return new IdentityResponse(actor.id(), actor.displayName(), actor.organizationId(), actor.tenantId());
    }

    @GetMapping("/projects")
    public List<ProjectResponse> listProjects(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        return projects.list(actor).stream().map(project -> ProjectResponse.from(project, access.roles(project.id(), actor.id()), projects.governanceTier(project.id()))).toList();
    }

    @PostMapping("/projects")
    public ResponseEntity<ProjectResponse> createProject(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateProjectRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        String tier = resolveGovernanceTier(request.governanceTier());
        ProjectState project = projects.create(request.name(), request.baseIri(), request.defaultLanguage(), actor, tier);
        return ResponseEntity.status(201).body(ProjectResponse.from(project, access.roles(project.id(), actor.id()), projects.governanceTier(project.id())));
    }

    @GetMapping("/projects/{projectId}/draft")
    public DraftResponse getDraft(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireMember(projectId, actor);
        ProjectState project = projects.get(projectId);
        return new DraftResponse(
            project.id(), project.name(), project.baseIri(), project.defaultLanguage(), project.revision(),
            project.ontology().size(), project.shapes().size(), turtle(project), roleNames(access.roles(projectId, actor.id())),
            projects.governanceTier(projectId)
        );
    }

    @GetMapping("/projects/{projectId}/exports")
    public ResponseEntity<byte[]> exportOntology(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "TURTLE") String format,
        @RequestParam(required = false) String revision,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireMember(projectId, actor);
        ProjectState project = revision == null || revision.isBlank() ? projects.get(projectId) : projects.getRevision(projectId, revision);
        String normalized = format.trim().toUpperCase(java.util.Locale.ROOT).replace("-", "").replace("_", "");
        Lang language = switch (normalized) {
            case "TURTLE", "TTL" -> Lang.TURTLE;
            case "RDFXML", "RDF/XML" -> Lang.RDFXML;
            case "JSONLD", "JSON/LD" -> Lang.JSONLD;
            case "NTRIPLES", "NT" -> Lang.NTRIPLES;
            default -> throw new io.ontogate.ontology.security.AccessDeniedException(422, "Unsupported ontology export format: " + format);
        };
        String extension = language == Lang.RDFXML ? "rdf" : language == Lang.JSONLD ? "jsonld" : language == Lang.NTRIPLES ? "nt" : "ttl";
        Model export = ProjectService.copy(project.ontology());
        export.add(project.shapes());
        Model materializedAbox = materializations.activeModelForRevision(projectId, project.revision());
        if (!materializedAbox.isEmpty()) {
            export.add(materializedAbox);
        }
        ProjectService.applyProjectBasePrefixIfUsed(export, project.baseIri());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            RDFDataMgr.write(output, export, language);
        } catch (org.apache.jena.shared.JenaException rdfXmlError) {
            if (language == Lang.RDFXML) {
                output.reset();
                try {
                    RDFDataMgr.write(output, export, org.apache.jena.riot.RDFFormat.RDFXML_PLAIN);
                } catch (org.apache.jena.shared.JenaException plainError) {
                    throw new io.ontogate.ontology.changes.ChangeSetRejectedException(
                        "Ontology cannot be serialized to W3C RDF/XML because a predicate IRI lacks a valid XML NCName local name (use TURTLE, N_TRIPLES, or JSON_LD): "
                            + plainError.getMessage()
                    );
                }
            } else {
                throw rdfXmlError;
            }
        }
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(language.getContentType().getContentTypeStr()))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("ontology." + extension, StandardCharsets.UTF_8).build().toString())
            .header("X-Ontology-Revision", project.revision())
            .body(output.toByteArray());
    }

    @PostMapping("/projects/{projectId}/restores")
    public ProjectResponse restoreProjectRevision(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody RestoreProjectRevisionRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        ProjectState restored = projects.restore(projectId, request.targetRevision(), request.expectedRevision(), actor, request.reason());
        return ProjectResponse.from(restored, access.roles(projectId, actor.id()), projects.governanceTier(projectId));
    }

    @GetMapping("/projects/{projectId}/namespaces")
    public List<NamespaceBinding> listProjectNamespaces(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireMember(projectId, actor);
        return projectNamespaces.list(projects.get(projectId));
    }

    @PutMapping("/projects/{projectId}/namespaces")
    public List<NamespaceBinding> replaceProjectNamespaces(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody ReplaceNamespacesRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        return projectNamespaces.replace(projects.get(projectId), request.namespaces(), actor.id());
    }

    @PostMapping("/projects/{projectId}/changesets")
    public ResponseEntity<ChangeSetResponse> applyChangeSet(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "true") boolean enforceGate,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody ChangeSetRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        if (enforceGate) {
            ProjectState current = projects.get(projectId);
            if (request.baseRevision() == null || !current.revision().equals(request.baseRevision())) {
                throw new io.ontogate.ontology.changes.ChangeSetRejectedException(
                    "Base revision conflict: expected " + current.revision() + " but received " + request.baseRevision()
                );
            }
            var report = changes.preflight(projectId, request.baseRevision(), request.operations());
            var vr = validation.validate(report.candidate());
            List<String> blockers = new java.util.ArrayList<>();
            for (var c : report.conflicts()) {
                if ("ERROR".equals(c.severity())) {
                    blockers.add(c.type() + " conflict on " + c.subject() + " (" + c.existingValue() + " vs " + c.incomingValue() + ")");
                }
            }
            if (!vr.owlConsistent()) blockers.add("OWL 2 EL inconsistency detected");
            if (!vr.owlCoherent()) blockers.addAll(vr.owlDiagnostics());
            if (!vr.shaclConforms()) {
                blockers.add("SHACL conformance failed with " + vr.shaclViolationCount() + " violation(s)");
                vr.issues().stream()
                    .limit(3)
                    .map(issue -> (issue.focusNode() != null ? issue.focusNode() + " " : "")
                        + (issue.resultPath() != null ? "(" + issue.resultPath() + "): " : "")
                        + issue.message())
                    .forEach(blockers::add);
            }
            if (!blockers.isEmpty()) {
                throw new io.ontogate.ontology.changes.ChangeSetRejectedException(
                    "OntoGate strict preflight blocked commit: " + String.join("; ", blockers)
                );
            }
        }
        ProjectState project = changes.apply(projectId, request, actor.id(), enforceGate);
        return ResponseEntity.status(201).body(new ChangeSetResponse(request.id(), project.revision(), project.ontology().size(), project.shapes().size()));
    }

    @PostMapping("/projects/{projectId}/changesets/preflight")
    public ChangeSetPreflightResponse preflightChangeSet(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody ChangeSetPreflightRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        var report = changes.preflight(projectId, request.baseRevision(), request.operations());
        var vr = validation.validate(report.candidate());
        boolean hasBlockingConflict = report.conflicts().stream().anyMatch(c -> "ERROR".equals(c.severity()));
        boolean applicable = !hasBlockingConflict && vr.owlConsistent() && vr.owlCoherent() && vr.shaclConforms();
        return new ChangeSetPreflightResponse(
            request.baseRevision(), report.candidate().revision(), request.operations().size(),
            report.candidate().ontology().size(), report.candidate().shapes().size(), applicable, report.conflicts(),
            vr.owlConsistent(), vr.owlCoherent(), vr.owlReasoningStatus(), vr.owlDiagnostics(),
            vr.owlProfileViolationTotalCount(), vr.owlProfileViolations(),
            vr.shaclConforms(), vr.shaclViolationCount(), vr.shaclDurationMs(), vr.owlDurationMs(), vr.issues()
        );
    }

    @GetMapping("/projects/{projectId}/changesets")
    public List<ChangeSetSummary> listChangeSets(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return changes.list(projectId);
    }

    @PostMapping("/projects/{projectId}/imports")
    public ResponseEntity<ImportResult> importOntology(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "true") boolean enforceGate,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody ImportOntologyRequest request
    ) {
        return ResponseEntity.status(201).body(ontologyImports.merge(
            projectId, request.format(), request.content(), request.baseRevision(), request.conflictPolicy(), enforceGate, actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/projects/{projectId}/imports/preflight")
    public ImportPreflight preflightOntologyImport(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody ImportOntologyRequest request
    ) {
        return ontologyImports.preflight(projectId, request.format(), request.content(), request.conflictPolicy(), actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/graph")
    public OntologyGraph ontologyGraph(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return ontologyGraphs.graph(projects.get(projectId));
    }

    @GetMapping("/projects/{projectId}/graph/neighborhood")
    public OntologyNeighborhood ontologyNeighborhood(
        @PathVariable String projectId,
        @RequestParam String iri,
        @RequestParam(defaultValue = "1") int depth,
        @RequestParam(defaultValue = "40") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return ontologyGraphs.neighborhood(projects.get(projectId), iri, depth, limit);
    }

    @GetMapping("/projects/{projectId}/entity-catalog")
    public EntityCatalog entityCatalog(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "CLASS") String kind,
        @RequestParam(defaultValue = "") String query,
        @RequestParam(defaultValue = "0") int offset,
        @RequestParam(defaultValue = "50") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        if (!Set.of("CLASS", "PROPERTY", "OBJECT_PROPERTY", "DATATYPE_PROPERTY", "INDIVIDUAL").contains(kind.toUpperCase())) {
            throw new io.ontogate.ontology.security.AccessDeniedException(422, "Unsupported entity catalog kind: " + kind);
        }
        return ontologyGraphs.catalog(projects.get(projectId), kind, query, offset, limit);
    }

    @GetMapping("/projects/{projectId}/class-hierarchy")
    public EntityCatalog classHierarchy(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "") String parentIri,
        @RequestParam(defaultValue = "0") int offset,
        @RequestParam(defaultValue = "50") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return ontologyGraphs.classHierarchy(projects.get(projectId), parentIri, offset, limit);
    }

    @GetMapping("/projects/{projectId}/semantic-diff")
    public SemanticDiff semanticDiff(
        @PathVariable String projectId,
        @RequestParam(required = false) String fromRevision,
        @RequestParam(required = false) String toRevision,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireMember(projectId, actor);
        return ontologyDiffs.diff(projectId, fromRevision, toRevision);
    }

    @GetMapping("/projects/{projectId}/entities")
    public EntityDetail ontologyEntity(
        @PathVariable String projectId,
        @RequestParam String iri,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return ontologyGraphs.entity(projects.get(projectId), iri);
    }

    @GetMapping("/projects/{projectId}/entities/relationships")
    public RelationshipView ontologyEntityRelationships(
        @PathVariable String projectId,
        @RequestParam String iri,
        @RequestParam(defaultValue = "50") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return ontologyRelationships.relationships(projects.get(projectId), iri, limit);
    }

    @GetMapping("/projects/{projectId}/entity-context")
    public EntityWorkbenchContext ontologyEntityContext(
        @PathVariable String projectId,
        @RequestParam String iri,
        @RequestParam(defaultValue = "1") int depth,
        @RequestParam(defaultValue = "40") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        ProjectState project = projects.get(projectId);
        EntityDetail detail = ontologyGraphs.entity(project, iri);
        RelationshipView relationships = ontologyRelationships.relationships(project, iri, limit);
        OntologyNeighborhood neighborhood = ontologyGraphs.neighborhood(project, iri, depth, limit);
        EntityImpact impact = ontologyImpact.entityImpact(projectId, iri, actors.resolve(actorId, actorName));
        return new EntityWorkbenchContext(projectId, project.revision(), iri, detail, relationships, neighborhood, impact);
    }

    @PostMapping("/projects/{projectId}/validation-runs")
    public ResponseEntity<ValidationService.ValidationResult> validate(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.MODELER, ProjectRole.REVIEWER);
        return ResponseEntity.status(201).body(validation.validate(projects.get(projectId)));
    }

    @PostMapping("/projects/{projectId}/reviews")
    public ResponseEntity<ReviewState> submitReview(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody SubmitReviewRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        return ResponseEntity.status(201).body(reviews.submit(projectId, request.revision(), actor.id()));
    }

    @GetMapping("/projects/{projectId}/reviews")
    public List<ReviewState> listReviews(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return reviews.list(projectId);
    }

    @GetMapping("/reviews/{reviewId}")
    public ReviewState getReview(
        @PathVariable String reviewId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        ReviewState review = reviews.get(reviewId);
        access.requireMember(review.projectId(), actor);
        return review;
    }

    @PostMapping("/reviews/{reviewId}/decisions")
    public ReviewState decideReview(
        @PathVariable String reviewId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody ReviewDecisionRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        ReviewState review = reviews.get(reviewId);
        access.requireRole(review.projectId(), actor, ProjectRole.REVIEWER);
        return reviews.decide(reviewId, request.decision(), actor.id(), request.reason());
    }

    @PostMapping("/projects/{projectId}/releases")
    public ResponseEntity<ReleaseResponse> release(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateReleaseRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireRole(projectId, actor, ProjectRole.PUBLISHER);
        var artifact = releases.release(projectId, request.version(), request.reviewId(), actor.id());
        return ResponseEntity.status(201).body(new ReleaseResponse(
            artifact.id(), artifact.version(), artifact.revision(), artifact.packageSha256(),
            "/api/v1/releases/" + artifact.id() + "/package"
        ));
    }

    @GetMapping("/projects/{projectId}/releases")
    public List<ReleaseResponse> listReleases(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.requireMember(projectId, actors.resolve(actorId, actorName));
        return releases.list(projectId).stream().map(artifact -> new ReleaseResponse(
            artifact.id(), artifact.version(), artifact.revision(), artifact.packageSha256(),
            "/api/v1/releases/" + artifact.id() + "/package"
        )).toList();
    }

    @GetMapping("/releases/{releaseId}/package")
    public ResponseEntity<Resource> download(
        @PathVariable String releaseId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        var artifact = releases.get(releaseId);
        access.requireMember(artifact.projectId(), actor);
        var download = releases.prepareDownload(artifact);
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/zip"))
            .contentLength(download.contentLength())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("ontology-package-" + artifact.version() + ".zip").build().toString())
            .header("X-Content-SHA256", artifact.packageSha256())
            .body(download.resource());
    }

    @GetMapping("/projects/{projectId}/audit-events")
    public List<AuditEvent> auditEvents(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "200") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        access.requireMember(projectId, actor);
        projects.get(projectId);
        return audit.list(projectId, limit);
    }

    @GetMapping("/projects/{projectId}/members")
    public List<ProjectMember> listMembers(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return access.listMembers(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/members")
    public ResponseEntity<ProjectMember> addMember(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody AddProjectMemberRequest request
    ) {
        ProjectMember member = access.addMember(
            projectId, actors.resolve(actorId, actorName), request.actorId(), request.displayName(), request.roles()
        );
        return ResponseEntity.status(201).body(member);
    }

    @PatchMapping("/projects/{projectId}/members/{memberActorId}")
    public ProjectMember updateMember(
        @PathVariable String projectId,
        @PathVariable String memberActorId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody UpdateProjectMemberRequest request
    ) {
        return access.updateMember(
            projectId, actors.resolve(actorId, actorName), memberActorId, request.displayName(), request.roles()
        );
    }

    @DeleteMapping("/projects/{projectId}/members/{memberActorId}")
    public ResponseEntity<Void> removeMember(
        @PathVariable String projectId,
        @PathVariable String memberActorId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        access.removeMember(projectId, actors.resolve(actorId, actorName), memberActorId);
        return ResponseEntity.noContent().build();
    }

    private static String turtle(ProjectState project) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RDFDataMgr.write(output, project.ontology(), Lang.TURTLE);
        return output.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static List<String> roleNames(Set<ProjectRole> roles) {
        return roles.stream().map(Enum::name).sorted().toList();
    }

    public record HealthResponse(String status, String service) {}
    public record IdentityResponse(String actorId, String displayName, String organizationId, String tenantId) {}

    public record CreateProjectRequest(
        @NotBlank String name,
        @NotBlank String baseIri,
        @NotBlank String defaultLanguage,
        @jakarta.validation.constraints.Pattern(regexp = "STANDARD|PRACTICE",
            message = "governanceTier must be STANDARD or PRACTICE") String governanceTier
    ) {}

    public record ProjectResponse(String id, String name, String baseIri, String defaultLanguage, String revision,
                                  List<String> roles, String governanceTier) {
        static ProjectResponse from(ProjectState project, Set<ProjectRole> roles, String governanceTier) {
            return new ProjectResponse(
                project.id(), project.name(), project.baseIri(), project.defaultLanguage(), project.revision(),
                roleNames(roles), governanceTier
            );
        }
    }

    public record DraftResponse(
        String projectId,
        String name,
        String baseIri,
        String defaultLanguage,
        String revision,
        long ontologyStatementCount,
        long shapeStatementCount,
        String turtle,
        List<String> roles,
        String governanceTier
    ) {}

    public record ReplaceNamespacesRequest(List<NamespaceInput> namespaces) {}

    public record ChangeSetResponse(String changeSetId, String revision, long ontologyStatementCount, long shapeStatementCount) {}
    public record ChangeSetPreflightRequest(@NotBlank String baseRevision, @NotEmpty List<JsonNode> operations) {}
    public record ChangeSetPreflightResponse(
        String baseRevision,
        String candidateRevision,
        int operationCount,
        long ontologyStatementCount,
        long shapeStatementCount,
        boolean applicable,
        List<io.ontogate.ontology.changes.ChangeSetPreflightConflict> conflicts,
        boolean owlConsistent,
        boolean owlCoherent,
        String owlReasoningStatus,
        List<String> owlDiagnostics,
        int owlProfileViolationTotalCount,
        List<String> owlProfileViolations,
        boolean shaclConforms,
        int shaclViolationCount,
        double shaclDurationMs,
        double owlDurationMs,
        List<ValidationService.ValidationIssue> shaclIssues
    ) {}
    public record ImportOntologyRequest(
        @NotBlank String format,
        @NotBlank String content,
        @NotBlank String baseRevision,
        String conflictPolicy
    ) {}
    public record RestoreProjectRevisionRequest(@NotBlank String targetRevision, @NotBlank String expectedRevision, String reason) {}
    public record SubmitReviewRequest(@NotBlank String revision) {}
    public record ReviewDecisionRequest(@NotBlank String decision, String reason) {}
    public record CreateReleaseRequest(@NotBlank String version, @NotBlank String reviewId) {}
    public record AddProjectMemberRequest(
        @NotBlank String actorId,
        String displayName,
        @NotEmpty Set<ProjectRole> roles
    ) {}
    public record UpdateProjectMemberRequest(
        String displayName,
        @NotEmpty Set<ProjectRole> roles
    ) {}
    public record ReleaseResponse(String releaseId, String version, String revision, String packageSha256, String downloadUrl) {}
    public record ConfigureQueryTemplateRequest(
        @NotBlank String name,
        String description,
        @NotBlank String statementTemplate,
        List<QueryParameterDefinition> parameters,
        List<MaskingRule> maskingRules,
        List<String> allowedRoles,
        int hourlyQuotaPerActor,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = io.ontogate.ontology.solution.QueryOutputProjectionValidator.StrictDeserializer.class)
        io.ontogate.ontology.solution.QueryOutputModels.OutputProjection outputProjection
    ) {}
    public record EntityWorkbenchContext(
        String projectId,
        String revision,
        String selectedIri,
        EntityDetail detail,
        RelationshipView relationships,
        OntologyNeighborhood neighborhood,
        EntityImpact impact
    ) {}
}
