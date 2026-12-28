// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.connector.ConnectorRegistryModels.ConnectorManifest;
import io.ontogate.ontology.connector.ConnectorRegistryService;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1/connector-registry/manifests")
public class ConnectorRegistryController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";
    private final ConnectorRegistryService registry;
    private final ActorResolver actors;

    public ConnectorRegistryController(ConnectorRegistryService registry, ActorResolver actors) {
        this.registry = registry;
        this.actors = actors;
    }

    @GetMapping
    public List<ConnectorManifest> list(
        @RequestParam(defaultValue = "") String family,
        @RequestParam(defaultValue = "") String resourceType,
        @RequestParam(defaultValue = "") String capability,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        actors.resolve(actorId, actorName);
        return registry.list(family, resourceType, capability);
    }

    @GetMapping("/{connectorKind}")
    public ConnectorManifest get(
        @PathVariable String connectorKind,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        actors.resolve(actorId, actorName);
        return registry.get(connectorKind);
    }
}
