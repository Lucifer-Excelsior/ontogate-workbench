// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import io.ontogate.ontology.security.AccessDeniedException;

class EnvironmentConnectorSecretResolverTest {
    @Test
    void resolvesActorScopedFlagshipAliasesFromOneRuntimeOnlySandboxSecret() {
        MockEnvironment environment=new MockEnvironment()
            .withProperty("ontology.platform.flagship-demo.sandbox-password","fixture-sandbox-password-never-persisted");
        EnvironmentConnectorSecretResolver resolver=new EnvironmentConnectorSecretResolver(environment);

        assertThat(resolver.isConfigured("FLAGSHIP_SANDBOX_ABC123")).isTrue();
        assertThat(resolver.resolve("FLAGSHIP_SANDBOX_ABC123")).isEqualTo("fixture-sandbox-password-never-persisted");
        assertThat(resolver.isConfigured("CUSTOMER_DATABASE_ABC123")).isFalse();
        assertThatThrownBy(() -> resolver.resolve("SECRET_ALIAS_DO_NOT_ECHO"))
            .isInstanceOf(AccessDeniedException.class)
            .satisfies(err -> assertThat(err.getMessage()).doesNotContain("SECRET_ALIAS_DO_NOT_ECHO"));
    }
}
