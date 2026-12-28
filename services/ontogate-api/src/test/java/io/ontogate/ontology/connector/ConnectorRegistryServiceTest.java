// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.security.AccessDeniedException;

class ConnectorRegistryServiceTest {
    private final ConnectorRegistryService registry = new ConnectorRegistryService(new ObjectMapper());

    @Test
    void declaresImplementedAndPlannedConnectorsWithoutOverstatingExecution() {
        assertThat(registry.list("", "", "")).hasSize(12);
        assertThat(registry.get("POSTGRESQL").executionLevel()).isEqualTo("LIVE");
        assertThat(registry.get("HTTP_OPENAPI").capabilities().discover()).isTrue();
        assertThat(registry.get("MYSQL").executionLevel()).isEqualTo("LIVE");
        assertThat(registry.get("DOCUMENT_IMPORT").executionLevel()).isEqualTo("CONTRACT_ONLY");
        assertThat(registry.get("RDF_FILE").maturity()).isEqualTo("BETA");
        assertThat(registry.get("SPARQL_ENDPOINT").executionLevel()).isEqualTo("LIVE");
        assertThat(registry.get("SPARQL_ENDPOINT").capabilities().test()).isTrue();
        assertThat(registry.catalog().evidenceVocabulary()).containsExactly("LIVE", "CONTRACT_ONLY", "PLANNED");
        assertThat(registry.list("", "", "")).filteredOn(item -> item.executionLevel().equals("LIVE"))
            .extracting(item -> item.connectorKind()).containsExactlyInAnyOrder("POSTGRESQL", "MYSQL", "HTTP_OPENAPI", "SPARQL_ENDPOINT");
        assertThat(registry.list("", "", "pagination"))
            .extracting(item -> item.connectorKind()).containsExactlyInAnyOrder("HTTP_OPENAPI", "MYSQL", "POSTGRESQL", "SPARQL_ENDPOINT");
    }

    @Test
    void configurationContractContainsCredentialReferencesButNeverSecretFields() {
        assertThat(registry.list("", "", "")).allSatisfy(manifest -> {
            assertThat(manifest.manifestVersion()).isEqualTo("1.1");
            assertThat(manifest.credentialPolicy().referenceOnly()).isTrue();
            assertThat(manifest.certificationLevel()).isNotBlank();
            assertThat(manifest.limitations()).isNotEmpty();
            assertThat(manifest.configurationFields()).noneMatch(field ->
                field.name().equalsIgnoreCase("password") || field.name().equalsIgnoreCase("secret") || field.name().equalsIgnoreCase("token"));
        });
    }

    @Test
    void validatesExistingProfilesAndRejectsNonExecutableOrMismatchedKinds() {
        assertThat(registry.validateProfile("POSTGRESQL", "DATABASE", "NONE", "CATALOG_DB").connectorKind()).isEqualTo("POSTGRESQL");
        assertThatThrownBy(() -> registry.validateProfile("POSTGRESQL", "API", "NONE", "CATALOG_DB"))
            .isInstanceOf(AccessDeniedException.class).hasMessageContaining("does not support resource type");
        assertThat(registry.validateProfile("SPARQL_ENDPOINT", "KNOWLEDGE_BASE", "NONE", "").connectorKind())
            .isEqualTo("SPARQL_ENDPOINT");
        assertThat(registry.validateProfile("MYSQL", "DATABASE", "NONE", "CATALOG_DB").connectorKind())
            .isEqualTo("MYSQL");
    }
}
