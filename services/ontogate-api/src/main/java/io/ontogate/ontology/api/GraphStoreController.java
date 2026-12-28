// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.materialization.GraphStoreModels.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import io.ontogate.ontology.materialization.GraphStoreService;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class GraphStoreController {
    private final GraphStoreService stores; private final ActorResolver actors;
    public GraphStoreController(GraphStoreService stores,ActorResolver actors){this.stores=stores;this.actors=actors;}
    @PutMapping("/projects/{projectId}/materialization-graph-store")
    public GraphStoreConfiguration configure(@PathVariable String projectId,@RequestHeader(value="X-Actor-Id",required=false)String actorId,@RequestHeader(value="X-Actor-Name",required=false)String actorName,@Valid @RequestBody ConfigureGraphStoreRequest request){return stores.configure(projectId,request.storeKind(),request.endpoint(),request.graphIri(),request.authType(),request.username(),request.credentialAlias(),actors.resolve(actorId,actorName));}
    @GetMapping("/projects/{projectId}/materialization-graph-store")
    public ResponseEntity<GraphStoreStatus> status(@PathVariable String projectId,@RequestHeader(value="X-Actor-Id",required=false)String actorId,@RequestHeader(value="X-Actor-Name",required=false)String actorName){GraphStoreStatus status=stores.status(projectId,actors.resolve(actorId,actorName));return status==null?ResponseEntity.noContent().build():ResponseEntity.ok(status);}
    @PostMapping("/materialization-runs/{runId}/graph-store-syncs")
    public ResponseEntity<GraphStoreSync> sync(@PathVariable String runId,@RequestHeader(value="X-Actor-Id",required=false)String actorId,@RequestHeader(value="X-Actor-Name",required=false)String actorName){return ResponseEntity.status(201).body(stores.synchronize(runId,actors.resolve(actorId,actorName)));}
    public record ConfigureGraphStoreRequest(@NotBlank String storeKind,String endpoint,String graphIri,@NotBlank String authType,String username,String credentialAlias){}
}
