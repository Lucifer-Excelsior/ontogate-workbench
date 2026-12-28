// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

class ConnectorOpenApiContractTest {
    @Test
    void publishesRegistryAndAcceptsTheRealDataSourceUrnAcrossDependentSchemas() throws Exception {
        String contract = Files.readString(Path.of("../../contracts/platform-api.openapi.yaml"));
        var parsed = new ObjectMapper(new YAMLFactory()).readTree(contract);
        assertThat(parsed.path("openapi").asText()).isEqualTo("3.1.0");
        assertThat(parsed.path("paths").path("/connector-registry/manifests").path("get").path("operationId").asText())
            .isEqualTo("listConnectorManifests");
        assertThat(parsed.path("paths").path("/connector-registry/manifests/{connectorKind}").path("get").path("operationId").asText())
            .isEqualTo("getConnectorManifest");

        JsonNode schemas = parsed.path("components").path("schemas");
        JsonNode manifestSchema = schemas.path("ConnectorManifest");
        assertThat(manifestSchema.path("properties").path("connectorKind").path("$ref").asText())
            .isEqualTo("#/components/schemas/ConnectorKind");
        assertThat(enumValues(schemas.path("ConnectorKind").path("enum")))
            .containsExactly("POSTGRESQL", "HTTP_OPENAPI", "MYSQL", "FILE_CSV", "DOCUMENT_IMPORT", "RDF_FILE",
                "SPARQL_ENDPOINT", "OBJECT_STORAGE_S3", "APACHE_KAFKA", "MICROSOFT_SQL_SERVER", "ORACLE_DATABASE", "ELASTICSEARCH");
        assertThat(enumValues(manifestSchema.path("properties").path("executionLevel").path("enum")))
            .containsExactly("LIVE", "CONTRACT_ONLY", "PLANNED");
        assertThat(manifestSchema.path("properties").path("manifestVersion").path("const").asText()).isEqualTo("1.1");

        JsonNode saveProfileReq = schemas.path("SaveConnectionProfileRequest");
        assertThat(enumValues(saveProfileReq.path("properties").path("connectorKind").path("enum")))
            .containsExactly("POSTGRESQL", "MYSQL", "HTTP_OPENAPI", "SPARQL_ENDPOINT");
        assertThat(saveProfileReq.path("properties").path("connectorKind").path("description").asText())
            .contains("Only LIVE manifests are accepted");

        assertThat(contract).contains("referenceOnly").contains("const: true");

        for (String schema : new String[] {"DataSourceBinding", "ConnectionProfile", "DataSourceConnectionTestRun", "DataSourceDiscovery", "DataSourceMember"}) {
            JsonNode schemaNode = schemas.path(schema);
            assertThat(schemaNode.isMissingNode()).as(schema).isFalse();
            assertThat(schemaNode.toString()).as(schema).contains("^urn:(data-source|resource):");
        }
    }

    private static List<String> enumValues(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            arr.forEach(n -> out.add(n.asText()));
        }
        return out;
    }
}
