// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.materialization.MaterializationModels.*;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.materialization.MaterializationService;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class MaterializationController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";

    private final MaterializationService materializations;
    private final ActorResolver actors;

    public MaterializationController(MaterializationService materializations, ActorResolver actors) {
        this.materializations = materializations;
        this.actors = actors;
    }

    @GetMapping("/solutions/{solutionId}/materialization-plans")
    public List<MaterializationPlan> plans(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.plans(solutionId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/solutions/{solutionId}/materialization-plans")
    public ResponseEntity<MaterializationPlan> createPlan(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateMaterializationPlanRequest request
    ) {
        return ResponseEntity.status(201).body(materializations.createPlan(
            solutionId, request.name(), request.resourceId(), request.discoveryId(), request.sourceScope(), request.recordClassIri(),
            request.identitySelector(), request.identitySelectors(), request.entityIriPrefix(), request.rowLimit(), request.nullPolicy(), request.supersedesPlanId(),
            actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/materialization-plans/{planId}")
    public MaterializationPlan plan(
        @PathVariable String planId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.plan(planId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-plans/{planId}/previews")
    public MaterializationPreview preview(
        @PathVariable String planId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.preview(planId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-plans/{planId}/runs")
    public ResponseEntity<MaterializationRun> execute(
        @PathVariable String planId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(materializations.execute(planId, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/solutions/{solutionId}/materialization-runs")
    public List<MaterializationRun> runs(
        @PathVariable String solutionId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.runs(solutionId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-runs/{runId}/retries")
    public ResponseEntity<MaterializationRun> retry(
        @PathVariable String runId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(materializations.retry(runId, actors.resolve(actorId, actorName)));
    }

    @PostMapping("/materialization-runs/{runId}/rollbacks")
    public MaterializationRun rollback(
        @PathVariable String runId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.rollback(runId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/materialization-runs/{runId}/quarantine")
    public List<QuarantinePreview> quarantine(
        @PathVariable String runId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.quarantine(runId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/materialized-instances")
    public InstanceCatalog instances(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "") String query,
        @Min(0) @RequestParam(defaultValue = "0") int offset,
        @Min(1) @Max(100) @RequestParam(defaultValue = "50") int limit,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.instances(projectId, query, offset, limit, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/materialized-instances/detail")
    public MaterializedInstance instance(
        @PathVariable String projectId,
        @RequestParam @NotBlank String iri,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return materializations.instance(projectId, iri, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/abox-queries")
    public ABoxQueryResult query(
        @PathVariable String projectId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody ABoxQueryRequest request
    ) {
        return materializations.query(projectId, request.sparql(), actors.resolve(actorId, actorName));
    }

    public record CreateMaterializationPlanRequest(
        @NotBlank String name,
        @NotBlank String resourceId,
        @NotBlank String discoveryId,
        @NotBlank String sourceScope,
        @NotBlank String recordClassIri,
        String identitySelector,
        List<String> identitySelectors,
        @NotBlank String entityIriPrefix,
        @Min(1) @Max(500) int rowLimit,
        String nullPolicy,
        String supersedesPlanId
    ) {}

    public record ABoxQueryRequest(@NotBlank String sparql) {}
}
