// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class ProviderBackedConnectorSecretResolverTest {
    @Test void resolvesDefaultAndQualifiedReferencesWithoutPersistingValues() {
        SecretProvider environment = provider("ENVIRONMENT", "LOCAL_DB", "local-secret");
        SecretProvider vault = provider("VAULT", "PROD_DB", "vault-secret");
        ProviderBackedConnectorSecretResolver resolver = new ProviderBackedConnectorSecretResolver(List.of(environment, vault), "ENVIRONMENT");
        assertThat(resolver.resolve("LOCAL_DB")).isEqualTo("local-secret");
        assertThat(resolver.resolve("vault:PROD_DB")).isEqualTo("vault-secret");
        assertThat(resolver.isConfigured("vault:MISSING")).isFalse();
        assertThat(resolver.providerName()).isEqualTo("ENVIRONMENT");
    }

    @Test void refusesAConfiguredProviderThatHasNoDeploymentAdapter() {
        assertThatThrownBy(() -> new ProviderBackedConnectorSecretResolver(List.of(), "KMS"))
            .hasMessageContaining("not installed");
    }

    @Test void neverDisclosesRawCredentialAliasInErrorMessages() {
        SecretProvider failingFile = new SecretProvider() {
            public String providerName() { return "FILE"; }
            public boolean isConfigured(String key) { return false; }
            public String resolve(String key) {
                throw new io.ontogate.ontology.security.AccessDeniedException(422, "File credential reference is not configured: " + key);
            }
        };
        ProviderBackedConnectorSecretResolver resolver = new ProviderBackedConnectorSecretResolver(List.of(failingFile), "FILE");
        assertThatThrownBy(() -> resolver.resolve("SECRET_ALIAS_HIDDEN_99"))
            .isInstanceOf(io.ontogate.ontology.security.AccessDeniedException.class)
            .satisfies(err -> assertThat(err.getMessage()).doesNotContain("SECRET_ALIAS_HIDDEN_99"));
        assertThatThrownBy(() -> resolver.resolve("urn:tenant:a", "urn:org:a", "SECRET_ALIAS_HIDDEN_99"))
            .isInstanceOf(io.ontogate.ontology.security.AccessDeniedException.class)
            .satisfies(err -> assertThat(err.getMessage()).doesNotContain("SECRET_ALIAS_HIDDEN_99"));
    }

    private static SecretProvider provider(String name, String configuredKey, String value) {
        return new SecretProvider() {
            public String providerName() { return name; }
            public boolean isConfigured(String key) { return configuredKey.equals(key); }
            public String resolve(String key) { return isConfigured(key) ? value : null; }
        };
    }
}
