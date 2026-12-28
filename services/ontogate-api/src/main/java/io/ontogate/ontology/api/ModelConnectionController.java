// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.semantic.ModelConnectionModels.*;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import io.ontogate.ontology.security.ActorResolver;
import io.ontogate.ontology.semantic.ModelConnectionService;

@RestController
@RequestMapping("/api/v1")
public class ModelConnectionController {
    private final ModelConnectionService connections;
    private final ActorResolver actors;

    public ModelConnectionController(ModelConnectionService connections, ActorResolver actors) {
        this.connections = connections;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/model-connections")
    public List<ModelConnection> list(
        @PathVariable String projectId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return connections.list(projectId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/projects/{projectId}/model-connections")
    public ResponseEntity<ModelConnection> create(
        @PathVariable String projectId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName,
        @Valid @RequestBody SaveModelConnectionRequest request
    ) {
        return ResponseEntity.status(201).body(connections.create(
            projectId, request.name(), request.providerKind(), request.endpoint(), request.modelName(),
            request.credentialAlias(), request.timeoutSeconds(), request.temperature(), request.maxOutputTokens(),
            request.retryCount(), request.fallbackConnectionId(), request.environmentScope(),
            actors.resolve(actorId, actorName)
        ));
    }

    @PutMapping("/model-connections/{connectionId}")
    public ModelConnection update(
        @PathVariable String connectionId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName,
        @Valid @RequestBody SaveModelConnectionRequest request
    ) {
        return connections.update(
            connectionId, request.name(), request.providerKind(), request.endpoint(), request.modelName(),
            request.credentialAlias(), request.timeoutSeconds(), request.temperature(), request.maxOutputTokens(),
            request.retryCount(), request.fallbackConnectionId(), request.environmentScope(), request.status(),
            actors.resolve(actorId, actorName)
        );
    }

    @PostMapping("/model-connections/{connectionId}/archive")
    public ModelConnection archive(
        @PathVariable String connectionId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return connections.archive(connectionId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/model-connections/{connectionId}/connection-tests")
    public ResponseEntity<ModelConnectionTest> test(
        @PathVariable String connectionId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(connections.test(connectionId, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/model-connections/{connectionId}/connection-tests")
    public List<ModelConnectionTest> tests(
        @PathVariable String connectionId,
        @RequestParam(defaultValue = "50") int limit,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return connections.tests(connectionId, limit, actors.resolve(actorId, actorName));
    }

    public record SaveModelConnectionRequest(
        @NotBlank String name,
        @NotBlank String providerKind,
        String endpoint,
        @NotBlank String modelName,
        String credentialAlias,
        @Min(1) @Max(300) int timeoutSeconds,
        double temperature,
        int maxOutputTokens,
        int retryCount,
        String fallbackConnectionId,
        String environmentScope,
        String status
    ) {
        public SaveModelConnectionRequest {
            if (status == null || status.isBlank()) status = "ACTIVE";
            if (environmentScope == null || environmentScope.isBlank()) environmentScope = "PRODUCTION_ELIGIBLE";
            if (maxOutputTokens == 0) maxOutputTokens = 600;
        }
    }
}
