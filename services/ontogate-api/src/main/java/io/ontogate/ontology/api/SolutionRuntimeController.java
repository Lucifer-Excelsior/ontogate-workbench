// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.ActorResolver;
import io.ontogate.ontology.solution.CapabilityTestService;
import io.ontogate.ontology.solution.ConnectorModels.ConnectorConfiguration;
import io.ontogate.ontology.solution.ConnectorModels.QueryResult;
import io.ontogate.ontology.solution.ConnectorModels.QueryRunSummary;
import io.ontogate.ontology.solution.ConnectorModels.QueryTemplate;
import io.ontogate.ontology.solution.ConnectorModels.TemplateRevisionDiff;
import io.ontogate.ontology.solution.ConnectorModels.ToolDescriptor;
import io.ontogate.ontology.solution.DatabaseConnectorService;
import io.ontogate.ontology.solution.ResourceDiscoveryService;
import io.ontogate.ontology.solution.SolutionModels.CapabilityQuestion;
import io.ontogate.ontology.solution.SolutionModels.CapabilityTest;
import io.ontogate.ontology.solution.SolutionModels.CapabilityTestRun;
import io.ontogate.ontology.solution.SolutionModels.DataProfileRun;
import io.ontogate.ontology.solution.SolutionModels.OntologyDraft;
import io.ontogate.ontology.solution.SolutionModels.RequirementsCapture;
import io.ontogate.ontology.solution.SolutionModels.ResourceDiscovery;
import io.ontogate.ontology.solution.SolutionModels.SemanticMapping;
import io.ontogate.ontology.solution.SolutionModels.Solution;
import io.ontogate.ontology.solution.SolutionModels.SolutionResource;
import io.ontogate.ontology.solution.SolutionModels.SolutionSummary;
import io.ontogate.ontology.solution.SolutionModels.SolutionWorkspace;
import io.ontogate.ontology.solution.SolutionModels.ToolTestAssertions;
import io.ontogate.ontology.solution.SolutionService;
import io.ontogate.ontology.solution.SolutionService.NewCapabilityQuestion;

@RestController
@RequestMapping("/api/v1")
public class SolutionRuntimeController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";

    private final ActorResolver actors;
    private final SolutionService solutions;
    private final ResourceDiscoveryService discoveries;
    private final DatabaseConnectorService databaseConnectors;
    private final CapabilityTestService capabilityTests;
    private final String defaultGovernanceTier;
    private final String deploymentMode;

    public SolutionRuntimeController(
        ActorResolver actors,
        SolutionService solutions,
        ResourceDiscoveryService discoveries,
        DatabaseConnectorService databaseConnectors,
        CapabilityTestService capabilityTests,
        @Value("${ontology.platform.default-governance-tier:STANDARD}") String defaultGovernanceTier,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode
    ) {
        this.actors = actors;
        this.solutions = solutions;
        this.discoveries = discoveries;
        this.databaseConnectors = databaseConnectors;
        this.capabilityTests = capabilityTests;
        this.defaultGovernanceTier = "PRACTICE".equalsIgnoreCase(defaultGovernanceTier) ? "PRACTICE" : "STANDARD";
        this.deploymentMode = deploymentMode == null ? "LOCAL" : deploymentMode.trim().toUpperCase(Locale.ROOT);
    }

    private String resolveGovernanceTier(String requested) {
        String tier = (requested == null || requested.isBlank())
            ? defaultGovernanceTier
            : requested.trim().toUpperCase(Locale.ROOT);
        if ("PRODUCTION".equals(deploymentMode) && "PRACTICE".equals(tier)) {
            throw new AccessDeniedException(403, "PRACTICE governance tier is disabled in PRODUCTION deployment mode");
        }
        return tier;
    }

    @GetMapping("/solutions")
    public List<SolutionSummary> listSolutions(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return solutions.list(actors.resolve(actorId, actorName));
    }

    @PostMapping("/solutions")
    public ResponseEntity<SolutionWorkspace> createSolution(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateSolutionRequest request
    ) {
        var questions = request.capabilityQuestions().stream()
            .map(question -> new NewCapabilityQuestion(question.question(), question.acceptanceCriteria(), question.traceability()))
            .toList();
        String tier = resolveGovernanceTier(request.governanceTier());
        return ResponseEntity.status(201).body(solutions.create(
            request.name(), request.summary(), request.businessGoal(), request.category(), request.targetUsers(),
            request.baseIri(), request.defaultLanguage(), tier, questions, request.acceptanceTargets(),
            actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/solutions/{solutionId}")
    public SolutionWorkspace getSolution(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return solutions.workspace(solutionId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/solutions/{solutionId}/requirements-workspace")
    public RequirementsCapture requirementsWorkspace(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return solutions.requirementsCapture(solutionId, null, actors.resolve(actorId, actorName));
    }

    @PatchMapping("/solutions/{solutionId}")
    public Solution updateSolution(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody UpdateSolutionRequest request
    ) {
        return solutions.update(
            solutionId, request.name(), request.summary(), request.businessGoal(), request.category(), request.targetUsers(),
            request.ownerActorId(), request.status(), request.acceptanceTargets(), request.expectedRequirementsRevision(),
            actors.resolve(actorId, actorName)
        );
    }

    @PostMapping("/solutions/{solutionId}/capability-questions")
    public ResponseEntity<CapabilityQuestion> addCapabilityQuestion(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CapabilityQuestionInput request
    ) {
        return ResponseEntity.status(201).body(solutions.addCapabilityQuestion(
            solutionId, request.question(), request.acceptanceCriteria(), request.traceability(), request.expectedRequirementsRevision(), actors.resolve(actorId, actorName)
        ));
    }

    @PatchMapping("/solutions/{solutionId}/capability-questions/{questionId}")
    public CapabilityQuestion updateCapabilityQuestion(
        @PathVariable String solutionId,
        @PathVariable String questionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody UpdateCapabilityQuestionRequest request
    ) {
        return solutions.updateCapabilityQuestion(
            solutionId, questionId, request.question(), request.acceptanceCriteria(), request.status(), request.sortOrder(), request.traceability(), request.expectedRequirementsRevision(),
            actors.resolve(actorId, actorName)
        );
    }

    @DeleteMapping("/solutions/{solutionId}/capability-questions/{questionId}")
    public ResponseEntity<Void> removeCapabilityQuestion(
        @PathVariable String solutionId,
        @PathVariable String questionId,
        @RequestParam(required = false) Long expectedRequirementsRevision,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        solutions.removeCapabilityQuestion(solutionId, questionId, expectedRequirementsRevision, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/solutions/{solutionId}/resources")
    public ResponseEntity<SolutionResource> addSolutionResource(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateSolutionResourceRequest request
    ) {
        return ResponseEntity.status(201).body(solutions.addResource(
            solutionId, request.name(), request.resourceType(), request.connectionMode(), request.endpoint(), request.description(),
            request.mockPayload(), actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/solutions/{solutionId}/mappings")
    public ResponseEntity<SemanticMapping> addSemanticMapping(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateSemanticMappingRequest request
    ) {
        return ResponseEntity.status(201).body(solutions.addMapping(
            solutionId, request.resourceId(), request.sourceSelector(), request.targetIri(), request.mappingKind(),
            request.targetClassIri(), request.lookupSelector(), request.transformExpression(),
            actors.resolve(actorId, actorName)
        ));
    }

    @DeleteMapping("/solutions/{solutionId}/mappings/{mappingId}")
    public ResponseEntity<Void> removeSemanticMapping(
        @PathVariable String solutionId,
        @PathVariable String mappingId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        solutions.removeMapping(solutionId, mappingId, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/solutions/{solutionId}/discoveries")
    public List<ResourceDiscovery> listResourceDiscoveries(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return discoveries.list(solutionId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/solutions/{solutionId}/connector-configurations")
    public List<ConnectorConfiguration> listConnectorConfigurations(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return databaseConnectors.list(solutionId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/solutions/{solutionId}/resources/{resourceId}/connector-configurations")
    public ResponseEntity<ConnectorConfiguration> configureDatabaseConnector(
        @PathVariable String solutionId,
        @PathVariable String resourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody ConfigureDatabaseConnectorRequest request
    ) {
        return ResponseEntity.status(201).body(databaseConnectors.configure(
            solutionId, resourceId, request.connectorKind(), request.username(), request.credentialAlias(), request.catalogName(),
            request.schemaName(), request.queryTimeoutSeconds(), request.rowLimit(), actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/solutions/{solutionId}/resources/{resourceId}/query-runs")
    public List<QueryRunSummary> listConnectorQueryRuns(
        @PathVariable String solutionId,
        @PathVariable String resourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return databaseConnectors.queryRuns(solutionId, resourceId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/solutions/{solutionId}/resources/{resourceId}/query-runs")
    public ResponseEntity<QueryResult> runConnectorQuery(
        @PathVariable String solutionId,
        @PathVariable String resourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody RunConnectorQueryRequest request
    ) {
        return ResponseEntity.status(201).body(databaseConnectors.query(
            solutionId, resourceId, request.sql(), actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/solutions/{solutionId}/query-templates")
    public List<QueryTemplate> listQueryTemplates(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return databaseConnectors.queryTemplates(solutionId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/solutions/{solutionId}/query-template-revisions")
    public List<QueryTemplate> listQueryTemplateRevisions(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return databaseConnectors.queryTemplateRevisions(solutionId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/solutions/{solutionId}/tool-catalog")
    public List<ToolDescriptor> getToolCatalog(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return databaseConnectors.toolCatalog(solutionId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/solutions/{solutionId}/resources/{resourceId}/query-templates")
    public ResponseEntity<QueryTemplate> configureQueryTemplate(
        @PathVariable String solutionId,
        @PathVariable String resourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody PlatformController.ConfigureQueryTemplateRequest request
    ) {
        var actor = actors.resolve(actorId, actorName);
        var template = databaseConnectors.configureTemplate(
            solutionId, resourceId, request.name(), request.description(),
            request.statementTemplate(), request.parameters(), request.maskingRules(), request.allowedRoles(),
            request.hourlyQuotaPerActor(), request.outputProjection(), actor
        );
        return ResponseEntity.status(201).body(template);
    }

    @GetMapping("/query-template-revisions/{revisionId}/diff")
    public TemplateRevisionDiff getQueryTemplateRevisionDiff(
        @PathVariable String revisionId,
        @RequestParam(required = false) String againstRevisionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return databaseConnectors.templateRevisionDiff(
            revisionId, againstRevisionId, actors.resolve(actorId, actorName)
        );
    }

    @PostMapping("/query-templates/{templateId}/runs")
    public ResponseEntity<QueryResult> runQueryTemplate(
        @PathVariable String templateId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody RunQueryTemplateRequest request
    ) {
        return ResponseEntity.status(201).body(databaseConnectors.executeTemplate(
            templateId, request.parameters(), actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/query-template-revisions/{revisionId}/review-submissions")
    public ResponseEntity<QueryTemplate> submitQueryTemplateRevision(
        @PathVariable String revisionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        var actor = actors.resolve(actorId, actorName);
        return ResponseEntity.status(201).body(databaseConnectors.submitTemplateRevision(revisionId, actor));
    }

    @PostMapping("/query-template-revisions/{revisionId}/review-decisions")
    public QueryTemplate decideQueryTemplateRevision(
        @PathVariable String revisionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody QueryTemplateReviewDecisionRequest request
    ) {
        var actor = actors.resolve(actorId, actorName);
        return databaseConnectors.decideTemplateRevision(revisionId, request.decision(), request.reason(), actor);
    }

    @PostMapping("/query-template-revisions/{revisionId}/publications")
    public ResponseEntity<QueryTemplate> publishQueryTemplateRevision(
        @PathVariable String revisionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        var actor = actors.resolve(actorId, actorName);
        return ResponseEntity.status(201).body(databaseConnectors.publishTemplateRevision(revisionId, actor));
    }

    @PostMapping("/query-template-revisions/{revisionId}/runs")
    public ResponseEntity<QueryResult> runQueryTemplateRevision(
        @PathVariable String revisionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody RunQueryTemplateRequest request
    ) {
        return ResponseEntity.status(201).body(databaseConnectors.executeTemplateRevision(
            revisionId, request.parameters(), actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/solutions/{solutionId}/resources/{resourceId}/discoveries")
    public ResponseEntity<ResourceDiscovery> discoverResource(
        @PathVariable String solutionId,
        @PathVariable String resourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody DiscoverResourceRequest request
    ) {
        return ResponseEntity.status(201).body(discoveries.discover(
            solutionId, resourceId, request.inlineDocument(), actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/resource-discoveries/{discoveryId}/ontology-drafts")
    public ResponseEntity<OntologyDraft> generateOntologyDraft(
        @PathVariable String discoveryId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody(required = false) GenerateOntologyDraftRequest request
    ) {
        GenerateOntologyDraftRequest input = request == null ? new GenerateOntologyDraftRequest(null, null, null, null, true) : request;
        return ResponseEntity.status(201).body(discoveries.ontologyDraft(
            discoveryId, input.selectedOperations(), input.selectedFields(), input.namespace(), input.recordClassName(),
            input.generateShapes(), actors.resolve(actorId, actorName)
        ));
    }

    @PostMapping("/resource-discoveries/{discoveryId}/profiles")
    public ResponseEntity<DataProfileRun> profileDiscovery(
        @PathVariable String discoveryId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @RequestBody(required = false) ProfileDiscoveryRequest request
    ) {
        ProfileDiscoveryRequest input = request == null ? new ProfileDiscoveryRequest(null, 50) : request;
        return ResponseEntity.status(201).body(discoveries.profile(
            discoveryId, input.sourceScope(), input.sampleSize(), actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/resource-discoveries/{discoveryId}/profiles")
    public List<DataProfileRun> discoveryProfiles(
        @PathVariable String discoveryId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return discoveries.profiles(discoveryId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/solutions/{solutionId}/capability-tests")
    public ResponseEntity<CapabilityTest> addCapabilityTest(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateCapabilityTestRequest request
    ) {
        return ResponseEntity.status(201).body(solutions.addTest(
            solutionId, request.resourceId(), request.name(), request.testMode(), request.inputText(), request.expectedOutput(),
            request.mockOutput(), request.toolName(), request.toolArguments(), request.assertions(), actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/solutions/{solutionId}/capability-test-runs")
    public List<CapabilityTestRun> capabilityTestRuns(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return capabilityTests.list(solutionId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/capability-tests/{testId}/runs")
    public List<CapabilityTestRun> capabilityTestRunsForTest(
        @PathVariable String testId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return capabilityTests.listForTest(testId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/capability-tests/{testId}/runs")
    public ResponseEntity<CapabilityTest> runCapabilityTest(
        @PathVariable String testId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(capabilityTests.run(testId, actors.resolve(actorId, actorName)));
    }

    public record CapabilityQuestionInput(@NotBlank String question, @NotBlank String acceptanceCriteria, JsonNode traceability, Long expectedRequirementsRevision) {}
    public record CreateSolutionRequest(
        @NotBlank String name,
        String summary,
        @NotBlank String businessGoal,
        String category,
        String targetUsers,
        @NotBlank String baseIri,
        @NotBlank String defaultLanguage,
        @jakarta.validation.constraints.Pattern(regexp = "STANDARD|PRACTICE",
            message = "governanceTier must be STANDARD or PRACTICE") String governanceTier,
        @NotEmpty List<@Valid CapabilityQuestionInput> capabilityQuestions,
        JsonNode acceptanceTargets
    ) {}
    public record UpdateSolutionRequest(
        @NotBlank String name,
        String summary,
        @NotBlank String businessGoal,
        String category,
        String targetUsers,
        String ownerActorId,
        @NotBlank String status,
        JsonNode acceptanceTargets,
        Long expectedRequirementsRevision
    ) {}
    public record UpdateCapabilityQuestionRequest(
        @NotBlank String question,
        @NotBlank String acceptanceCriteria,
        @NotBlank String status,
        int sortOrder,
        JsonNode traceability,
        Long expectedRequirementsRevision
    ) {}
    public record CreateSolutionResourceRequest(
        @NotBlank String name,
        @NotBlank String resourceType,
        @NotBlank String connectionMode,
        String endpoint,
        String description,
        String mockPayload
    ) {}
    public record DiscoverResourceRequest(String inlineDocument) {}
    public record ProfileDiscoveryRequest(String sourceScope, int sampleSize) {}
    public record GenerateOntologyDraftRequest(
        List<String> selectedOperations,
        List<String> selectedFields,
        String namespace,
        String recordClassName,
        Boolean generateShapes
    ) {}
    public record ConfigureDatabaseConnectorRequest(
        @NotBlank String connectorKind,
        @NotBlank String username,
        @NotBlank String credentialAlias,
        String catalogName,
        String schemaName,
        int queryTimeoutSeconds,
        int rowLimit
    ) {}
    public record RunConnectorQueryRequest(@NotBlank String sql) {}
    public record RunQueryTemplateRequest(Map<String, Object> parameters) {}
    public record QueryTemplateReviewDecisionRequest(@NotBlank String decision, String reason) {}
    public record CreateSemanticMappingRequest(
        @NotBlank String resourceId,
        @NotBlank String sourceSelector,
        @NotBlank String targetIri,
        String mappingKind,
        String targetClassIri,
        String lookupSelector,
        String transformExpression
    ) {}
    public record CreateCapabilityTestRequest(
        @NotBlank String resourceId,
        @NotBlank String name,
        @NotBlank String testMode,
        @NotBlank String inputText,
        @NotBlank String expectedOutput,
        String mockOutput,
        String toolName,
        Map<String, Object> toolArguments,
        ToolTestAssertions assertions
    ) {}
}
