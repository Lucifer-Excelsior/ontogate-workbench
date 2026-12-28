// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.quality.QualityGovernanceService;
import io.ontogate.ontology.quality.QualityEvolutionService;
import io.ontogate.ontology.quality.QualityEvolutionModels.QualityEvolution;
import io.ontogate.ontology.quality.QualityModels.PolicyRuleInput;
import io.ontogate.ontology.quality.QualityModels.QualityPolicy;
import io.ontogate.ontology.quality.QualityModels.QualityRepairPreflight;
import io.ontogate.ontology.quality.QualityModels.QualityRepairResult;
import io.ontogate.ontology.quality.QualityModels.QualityRun;
import io.ontogate.ontology.quality.QualityModels.QualityWaiver;
import io.ontogate.ontology.quality.QualityModels.RuleDefinition;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class QualityGovernanceController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";
    private final QualityGovernanceService quality;
    private final ActorResolver actors;
    private final QualityEvolutionService evolution;

    public QualityGovernanceController(QualityGovernanceService quality, ActorResolver actors, QualityEvolutionService evolution) {
        this.quality = quality;
        this.actors = actors;
        this.evolution = evolution;
    }

    @GetMapping("/quality-rules")
    public List<RuleDefinition> rules(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        actors.resolve(actorId, actorName);
        return quality.rules();
    }

    @GetMapping("/projects/{projectId}/quality-policy")
    public QualityPolicy policy(@PathVariable String projectId,
                                @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return quality.policy(projectId, actors.resolve(actorId, actorName));
    }

    @PutMapping("/projects/{projectId}/quality-policy")
    public QualityPolicy updatePolicy(@PathVariable String projectId,
                                      @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                      @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
                                      @Valid @RequestBody UpdatePolicyRequest request) {
        return quality.updatePolicy(projectId, request.name(), request.description(), request.rules().stream().map(RuleInput::model).toList(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/quality-runs")
    public ResponseEntity<QualityRun> run(@PathVariable String projectId,
                                          @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                          @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return ResponseEntity.status(201).body(quality.run(projectId, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/projects/{projectId}/quality-runs")
    public List<QualityRun> runs(@PathVariable String projectId,
                                 @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                 @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return quality.runs(projectId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/quality-runs/{runId}")
    public QualityRun getRun(@PathVariable String runId,
                          @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                          @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return quality.getRun(runId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/quality-waivers")
    public List<QualityWaiver> waivers(@PathVariable String projectId,
                                       @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                       @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return quality.waivers(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/quality-waivers")
    public ResponseEntity<QualityWaiver> requestWaiver(@PathVariable String projectId,
                                                       @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                                       @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
                                                       @Valid @RequestBody WaiverRequest request) {
        return ResponseEntity.status(201).body(quality.requestWaiver(projectId, request.ruleKey(), request.findingFingerprint(), request.reason(), request.evidenceUri(), request.expiresAt(), actors.resolve(actorId, actorName)));
    }

    @PostMapping("/quality-waivers/{waiverId}/decision")
    public QualityWaiver decideWaiver(@PathVariable String waiverId,
                                       @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                       @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
                                       @Valid @RequestBody WaiverDecision request) {
        return quality.decideWaiver(waiverId, request.decision(), request.reason(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/quality-repairs/preflight")
    public QualityRepairPreflight preflightRepairs(@PathVariable String projectId,
                                                    @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                                    @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
                                                    @Valid @RequestBody RepairPreflightRequest request) {
        return quality.preflightRepairs(projectId, request.findingIds(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/quality-repairs")
    public QualityRepairResult applyRepairs(@PathVariable String projectId,
                                            @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                            @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
                                            @Valid @RequestBody ApplyRepairRequest request) {
        return quality.applyRepairs(projectId, request.expectedRevision(), request.findingIds(), actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/quality-evolution")
    public QualityEvolution evolution(@PathVariable String projectId,
                                      @RequestParam(required = false) String fromRevision,
                                      @RequestParam(required = false) String toRevision,
                                      @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                      @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return evolution.evolution(projectId, fromRevision, toRevision, actors.resolve(actorId, actorName));
    }

    @GetMapping(value = "/projects/{projectId}/quality-report", produces = "text/markdown;charset=UTF-8")
    public ResponseEntity<String> report(@PathVariable String projectId,
                                         @RequestParam(required = false) String fromRevision,
                                         @RequestParam(required = false) String toRevision,
                                         @RequestHeader(value = ACTOR_ID, required = false) String actorId,
                                         @RequestHeader(value = ACTOR_NAME, required = false) String actorName) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
            .header("Content-Disposition", "attachment; filename=ontology-quality-evolution-report.md")
            .body(evolution.markdown(projectId, fromRevision, toRevision, actors.resolve(actorId, actorName)));
    }

    public record UpdatePolicyRequest(@NotBlank String name, String description, @NotEmpty List<@Valid RuleInput> rules) {}
    public record RuleInput(@NotBlank String ruleKey, boolean enabled, @NotBlank String severity, @PositiveOrZero int threshold, String scopeJson) {
        PolicyRuleInput model() { return new PolicyRuleInput(ruleKey, enabled, severity, threshold, scopeJson); }
    }
    public record WaiverRequest(@NotBlank String ruleKey, String findingFingerprint, @NotBlank String reason, String evidenceUri, Instant expiresAt) {}
    public record WaiverDecision(@NotBlank String decision, String reason) {}
    public record RepairPreflightRequest(@NotEmpty List<@NotBlank String> findingIds) {}
    public record ApplyRepairRequest(@NotBlank String expectedRevision, @NotEmpty List<@NotBlank String> findingIds) {}
}
