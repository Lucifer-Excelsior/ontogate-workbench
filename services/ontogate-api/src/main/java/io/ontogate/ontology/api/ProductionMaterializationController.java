// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.materialization.ProductionMaterializationModels.*;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.materialization.MaterializationModels.MaterializationRun;
import io.ontogate.ontology.materialization.ProductionMaterializationService;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class ProductionMaterializationController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";

    private final ProductionMaterializationService operations;
    private final ActorResolver actors;

    public ProductionMaterializationController(ProductionMaterializationService operations, ActorResolver actors) {
        this.operations = operations;
        this.actors = actors;
    }

    @GetMapping("/solutions/{solutionId}/materialization-policies")
    public List<RunPolicy> policies(@PathVariable String solutionId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.policies(solutionId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/materialization-plans/{planId}/policy")
    public RunPolicy policy(@PathVariable String planId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.policy(planId, actors.resolve(actorId, actorName));
    }

    @PutMapping("/materialization-plans/{planId}/policy")
    public RunPolicy configure(@PathVariable String planId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName,
        @Valid @RequestBody ConfigurePolicyRequest request) {
        return operations.configure(planId, request.scheduleKind(), request.intervalMinutes(), request.incrementalMode(),
            request.cursorStrategy(), request.deletionPolicy(), request.watermarkSelector(), request.watermarkParameter(), request.paginationMode(), request.pageParameter(),
            request.pageSizeParameter(), request.pageSize(), request.maxPages(), request.batchSize(), request.rateLimitPerMinute(),
            request.executionTimeoutSeconds(), request.quarantineRateThreshold(), request.failureStreakThreshold(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-plans/{planId}/policy/pause")
    public RunPolicy pause(@PathVariable String planId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.pause(planId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-plans/{planId}/policy/resume")
    public RunPolicy resume(@PathVariable String planId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.resume(planId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-plans/{planId}/production-runs")
    public ResponseEntity<MaterializationRun> runNow(@PathVariable String planId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return ResponseEntity.status(201).body(operations.runNow(planId, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/materialization-runs/{runId}/logs")
    public List<RunLog> logs(@PathVariable String runId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.logs(runId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/solutions/{solutionId}/materialization-alerts")
    public List<MaterializationAlert> alerts(@PathVariable String solutionId,@RequestParam(defaultValue="") String status,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.alerts(solutionId, status, actors.resolve(actorId, actorName));
    }

    @PostMapping("/materialization-alerts/{alertId}/acknowledgements")
    public MaterializationAlert acknowledge(@PathVariable String alertId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.acknowledge(alertId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/solutions/{solutionId}/materialization-metrics")
    public OperationsMetrics metrics(@PathVariable String solutionId,
        @RequestHeader(value=ACTOR_ID,required=false) String actorId,@RequestHeader(value=ACTOR_NAME,required=false) String actorName) {
        return operations.metrics(solutionId, actors.resolve(actorId, actorName));
    }

    public record ConfigurePolicyRequest(
        @NotBlank String scheduleKind,
        @Min(1) @Max(43200) Integer intervalMinutes,
        @NotBlank String incrementalMode,
        String cursorStrategy,
        String deletionPolicy,
        String watermarkSelector,
        String watermarkParameter,
        @NotBlank String paginationMode,
        String pageParameter,
        String pageSizeParameter,
        @Min(1) @Max(500) int pageSize,
        @Min(1) @Max(10000) int maxPages,
        @Min(1) @Max(5000) int batchSize,
        @Min(1) @Max(60000) int rateLimitPerMinute,
        @Min(5) @Max(86400) int executionTimeoutSeconds,
        @DecimalMin("0.0") @DecimalMax("1.0") double quarantineRateThreshold,
        @Min(1) @Max(100) int failureStreakThreshold
    ) {}
}
