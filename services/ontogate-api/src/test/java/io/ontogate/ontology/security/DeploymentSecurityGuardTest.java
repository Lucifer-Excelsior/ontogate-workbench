// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DeploymentSecurityGuardTest {
    @Test void localModeKeepsSingleTenantDeveloperCompatibility() {
        assertThatCode(() -> DeploymentSecurityGuard.validate("LOCAL", "LOCAL", "", true,
            "ENVIRONMENT", false, 0)).doesNotThrowAnyException();
    }

    @Test void productionRejectsForgeableLocalIdentity() {
        assertThatThrownBy(() -> DeploymentSecurityGuard.validate("PRODUCTION", "LOCAL", "", true,
            "VAULT", false, 0)).hasMessageContaining("cannot use LOCAL");
    }

    @Test void gatewayModeRequiresStrongSharedCredential() {
        assertThatThrownBy(() -> DeploymentSecurityGuard.validate("PRODUCTION", "TRUSTED_GATEWAY", "short", true,
            "VAULT", false, 0)).hasMessageContaining("at least 32");
    }

    @Test void productionAllowsRevocablePlatformSessionsWithoutGatewayHeaders() {
        assertThatCode(() -> DeploymentSecurityGuard.validate("PRODUCTION", "SESSION", "", true,
            "VAULT", false, 0)).doesNotThrowAnyException();
    }

    @Test void oidcModeRequiresAnInstalledVerifier() {
        assertThatThrownBy(() -> DeploymentSecurityGuard.validate("PRODUCTION", "OIDC", "", true,
            "KMS", false, 0)).hasMessageContaining("IdentityAssertionVerifier");
    }

    @Test void productionEnvironmentSecretsRequireExplicitException() {
        assertThatThrownBy(() -> DeploymentSecurityGuard.validate("PRODUCTION", "TRUSTED_GATEWAY", "a".repeat(32), true,
            "ENVIRONMENT", false, 0)).hasMessageContaining("external secret provider");
        assertThatCode(() -> DeploymentSecurityGuard.validate("PRODUCTION", "TRUSTED_GATEWAY", "a".repeat(32), true,
            "ENVIRONMENT", true, 0)).doesNotThrowAnyException();
    }

    @Test void productionAcceptsFileMountedSecretsWithoutEnvironmentException() {
        assertThatCode(() -> DeploymentSecurityGuard.validate("PRODUCTION", "TRUSTED_GATEWAY", "a".repeat(32), true,
            "FILE", false, 0)).doesNotThrowAnyException();
    }

    @Test void productionRejectsForwardedHeadersStrategyUnlessTrustedGateway() {
        assertThatThrownBy(() -> DeploymentSecurityGuard.validate(
            "PRODUCTION", "SESSION", "", true, "FILE", false,
            false, false, "STANDARD", false, false, "https://app.example.org", "strong-nondefault-secret", "native", 0))
            .hasMessageContaining("forward-headers-strategy");
        assertThatThrownBy(() -> DeploymentSecurityGuard.validate(
            "PRODUCTION", "OIDC", "", true, "FILE", false,
            false, false, "STANDARD", false, false, "https://app.example.org", "strong-nondefault-secret", "framework", 1))
            .hasMessageContaining("forward-headers-strategy");
        assertThatCode(() -> DeploymentSecurityGuard.validate(
            "PRODUCTION", "SESSION", "", true, "FILE", false,
            false, false, "STANDARD", false, false, "https://app.example.org", "strong-nondefault-secret", "none", 0))
            .doesNotThrowAnyException();
        assertThatCode(() -> DeploymentSecurityGuard.validate(
            "PRODUCTION", "TRUSTED_GATEWAY", "a".repeat(32), true, "FILE", false,
            false, false, "STANDARD", false, false, "https://app.example.org", "strong-nondefault-secret", "native", 0))
            .doesNotThrowAnyException();
    }
}
