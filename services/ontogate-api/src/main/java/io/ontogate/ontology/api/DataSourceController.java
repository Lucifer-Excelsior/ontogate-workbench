// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.datasource.DataSourceModels.DataSource;
import io.ontogate.ontology.datasource.DataSourceModels.DataSourceBinding;
import io.ontogate.ontology.datasource.DataSourceModels.DataSourceEvent;
import io.ontogate.ontology.datasource.DataSourceModels.DataSourceMember;
import io.ontogate.ontology.datasource.DataSourceModels.DataSourceTestRun;
import io.ontogate.ontology.datasource.DataSourceModels.DataSourceDiscovery;
import io.ontogate.ontology.datasource.DataSourceModels.ConnectionProfile;
import io.ontogate.ontology.datasource.DataSourceModels.CredentialReference;
import io.ontogate.ontology.datasource.DataSourceModels.SparqlEndpointDiscovery;
import io.ontogate.ontology.datasource.DataSourceModels.SparqlQueryResult;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.security.ActorResolver;
import io.ontogate.ontology.solution.SolutionModels.SolutionResource;

@RestController
@RequestMapping("/api/v1/data-sources")
public class DataSourceController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";

    private final DataSourceService dataSources;
    private final ActorResolver actors;

    public DataSourceController(DataSourceService dataSources, ActorResolver actors) {
        this.dataSources = dataSources;
        this.actors = actors;
    }

    @GetMapping("/credentials")
    public List<CredentialReference> credentials(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.credentials(actors.resolve(actorId, actorName));
    }

    @PostMapping("/credentials")
    public ResponseEntity<CredentialReference> saveCredential(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody SaveCredentialReferenceRequest request
    ) {
        return ResponseEntity.status(201).body(dataSources.saveCredential(request.alias(), request.displayName(), request.status(), request.description(), actors.resolve(actorId, actorName)));
    }

    @GetMapping
    public List<DataSource> list(
        @RequestParam(defaultValue = "") String query,
        @RequestParam(defaultValue = "") String resourceType,
        @RequestParam(defaultValue = "") String category,
        @RequestParam(defaultValue = "") String status,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.list(query, resourceType, category, status, actors.resolve(actorId, actorName));
    }

    @PostMapping
    public ResponseEntity<DataSource> create(
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody CreateDataSourceRequest request
    ) {
        return ResponseEntity.status(201).body(dataSources.create(
            request.name(), request.resourceType(), request.category(), request.tags(), request.connectionMode(),
            request.endpoint(), request.description(), request.mockPayload(), actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/{dataSourceId}")
    public DataSource get(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.get(dataSourceId, actors.resolve(actorId, actorName));
    }

    @PutMapping("/{dataSourceId}")
    public DataSource update(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody UpdateDataSourceRequest request
    ) {
        return dataSources.update(
            dataSourceId, request.name(), request.resourceType(), request.category(), request.tags(), request.status(), request.connectionMode(),
            request.endpoint(), request.description(), request.mockPayload(), actors.resolve(actorId, actorName)
        );
    }

    @DeleteMapping("/{dataSourceId}")
    public ResponseEntity<Void> delete(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        dataSources.delete(dataSourceId, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{dataSourceId}/bindings")
    public List<DataSourceBinding> bindings(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.bindings(dataSourceId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/{dataSourceId}/members")
    public List<DataSourceMember> members(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.members(dataSourceId, actors.resolve(actorId, actorName));
    }

    @PutMapping("/{dataSourceId}/members/{memberActorId}")
    public DataSourceMember saveMember(
        @PathVariable String dataSourceId,
        @PathVariable String memberActorId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody SaveDataSourceMemberRequest request
    ) {
        return dataSources.saveMember(dataSourceId, memberActorId, request.role(), actors.resolve(actorId, actorName));
    }

    @DeleteMapping("/{dataSourceId}/members/{memberActorId}")
    public ResponseEntity<Void> removeMember(
        @PathVariable String dataSourceId,
        @PathVariable String memberActorId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        dataSources.removeMember(dataSourceId, memberActorId, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{dataSourceId}/bindings")
    public ResponseEntity<SolutionResource> bind(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody BindDataSourceRequest request
    ) {
        return ResponseEntity.status(201).body(dataSources.bind(dataSourceId, request.solutionId(), actors.resolve(actorId, actorName)));
    }

    @GetMapping("/{dataSourceId}/events")
    public List<DataSourceEvent> events(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.events(dataSourceId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/{dataSourceId}/connection-tests")
    public List<DataSourceTestRun> connectionTests(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.testRuns(dataSourceId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/{dataSourceId}/connection-profile")
    public ResponseEntity<ConnectionProfile> connectionProfile(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        ConnectionProfile profile = dataSources.findProfileOrNull(dataSourceId, actors.resolve(actorId, actorName));
        return profile == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(profile);
    }

    @PutMapping("/{dataSourceId}/connection-profile")
    public ConnectionProfile saveConnectionProfile(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody SaveConnectionProfileRequest request
    ) {
        return dataSources.saveProfile(dataSourceId, request.connectorKind(), request.username(), request.credentialAlias(), request.databaseName(),
            request.schemaName(), request.authType(), request.openapiUrl(), request.connectTimeoutSeconds(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/{dataSourceId}/connection-tests")
    public ResponseEntity<DataSourceTestRun> testConnection(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(dataSources.testConnection(dataSourceId, actors.resolve(actorId, actorName)));
    }

    @GetMapping("/{dataSourceId}/discoveries")
    public List<DataSourceDiscovery> discoveries(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return dataSources.discoveries(dataSourceId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/{dataSourceId}/sparql-queries")
    public SparqlQueryResult querySparql(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody RunSparqlQueryRequest request
    ) {
        return dataSources.querySparql(dataSourceId, request.query(), request.rowLimit(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/{dataSourceId}/sparql-discoveries")
    public SparqlEndpointDiscovery discoverSparql(
        @PathVariable String dataSourceId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        @Valid @RequestBody DiscoverSparqlEndpointRequest request
    ) {
        return dataSources.discoverSparql(dataSourceId, request.graphLimit(), actors.resolve(actorId, actorName));
    }

    public record CreateDataSourceRequest(
        @NotBlank String name,
        @NotBlank String resourceType,
        String category,
        List<String> tags,
        @NotBlank String connectionMode,
        String endpoint,
        String description,
        String mockPayload
    ) {}

    public record UpdateDataSourceRequest(
        @NotBlank String name,
        @NotBlank String resourceType,
        String category,
        List<String> tags,
        @NotBlank String status,
        @NotBlank String connectionMode,
        String endpoint,
        String description,
        String mockPayload
    ) {}

    public record BindDataSourceRequest(@NotBlank String solutionId) {}
    public record SaveDataSourceMemberRequest(@NotBlank String role) {}
    public record SaveCredentialReferenceRequest(@NotBlank String alias, @NotBlank String displayName, @NotBlank String status, String description) {}
    public record SaveConnectionProfileRequest(
        @NotBlank String connectorKind,
        String username,
        String credentialAlias,
        String databaseName,
        String schemaName,
        @NotBlank String authType,
        String openapiUrl,
        int connectTimeoutSeconds
    ) {}
    public record RunSparqlQueryRequest(@NotBlank String query, int rowLimit) {}
    public record DiscoverSparqlEndpointRequest(int graphLimit) {}
}
