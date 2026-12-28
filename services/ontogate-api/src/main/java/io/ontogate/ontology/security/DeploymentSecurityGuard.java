// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Fails application startup when a production identity/secret boundary is incomplete. */
@Component
public class DeploymentSecurityGuard {
    @Autowired
    public DeploymentSecurityGuard(
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode,
        @Value("${ontology.platform.security.identity-mode:LOCAL}") String identityMode,
        @Value("${ontology.platform.security.gateway-token:}") String gatewayToken,
        @Value("${ontology.platform.security.require-actor-header:true}") boolean requireActorHeader,
        @Value("${ontology.platform.security.secret-provider:ENVIRONMENT}") String secretProvider,
        @Value("${ontology.platform.security.allow-environment-secrets-in-production:false}") boolean allowEnvironmentSecrets,
        @Value("${ontology.platform.connectors.allow-private-network:false}") boolean allowPrivateNetwork,
        @Value("${ontology.platform.connectors.allow-embedded:false}") boolean allowEmbedded,
        @Value("${ontology.platform.default-governance-tier:STANDARD}") String defaultGovernanceTier,
        @Value("${ontology.platform.security.oidc.allow-insecure-jwks-uri:false}") boolean allowInsecureJwksUri,
        @Value("${ontology.platform.security.bootstrap-enabled:true}") boolean bootstrapEnabled,
        @Value("${ontology.platform.security.allowed-origins:http://localhost:3100}") String allowedOrigins,
        @Value("${spring.datasource.password:ontogate}") String datasourcePassword,
        @Value("${server.forward-headers-strategy:none}") String forwardHeadersStrategy,
        List<IdentityAssertionVerifier> verifiers
    ) {
        validate(deploymentMode, identityMode, gatewayToken, requireActorHeader, secretProvider,
            allowEnvironmentSecrets, allowPrivateNetwork, allowEmbedded, defaultGovernanceTier,
            allowInsecureJwksUri, bootstrapEnabled, allowedOrigins, datasourcePassword, forwardHeadersStrategy, verifiers.size());
    }

    public DeploymentSecurityGuard(
        String deploymentMode,
        String identityMode,
        String gatewayToken,
        boolean requireActorHeader,
        String secretProvider,
        boolean allowEnvironmentSecrets,
        boolean allowPrivateNetwork,
        boolean allowEmbedded,
        String defaultGovernanceTier,
        boolean allowInsecureJwksUri,
        boolean bootstrapEnabled,
        String allowedOrigins,
        String datasourcePassword,
        List<IdentityAssertionVerifier> verifiers
    ) {
        this(deploymentMode, identityMode, gatewayToken, requireActorHeader, secretProvider,
            allowEnvironmentSecrets, allowPrivateNetwork, allowEmbedded, defaultGovernanceTier,
            allowInsecureJwksUri, bootstrapEnabled, allowedOrigins, datasourcePassword, "none", verifiers);
    }

    static void validate(String deploymentMode, String identityMode, String gatewayToken,
        boolean requireActorHeader, String secretProvider, boolean allowEnvironmentSecrets, int verifierCount) {
        validate(deploymentMode, identityMode, gatewayToken, requireActorHeader, secretProvider,
            allowEnvironmentSecrets, false, false, "STANDARD", false, false, "https://app.example.org", "strong-nondefault-secret", "none", verifierCount);
    }

    static void validate(String deploymentMode, String identityMode, String gatewayToken,
        boolean requireActorHeader, String secretProvider, boolean allowEnvironmentSecrets,
        boolean allowPrivateNetwork, boolean allowEmbedded, String defaultGovernanceTier,
        boolean allowInsecureJwksUri, boolean bootstrapEnabled, String allowedOrigins,
        String datasourcePassword, int verifierCount) {
        validate(deploymentMode, identityMode, gatewayToken, requireActorHeader, secretProvider,
            allowEnvironmentSecrets, allowPrivateNetwork, allowEmbedded, defaultGovernanceTier,
            allowInsecureJwksUri, bootstrapEnabled, allowedOrigins, datasourcePassword, "none", verifierCount);
    }

    static void validate(String deploymentMode, String identityMode, String gatewayToken,
        boolean requireActorHeader, String secretProvider, boolean allowEnvironmentSecrets,
        boolean allowPrivateNetwork, boolean allowEmbedded, String defaultGovernanceTier,
        boolean allowInsecureJwksUri, boolean bootstrapEnabled, String allowedOrigins,
        String datasourcePassword, String forwardHeadersStrategy, int verifierCount) {
        String deployment = normalized(deploymentMode);
        String identity = normalized(identityMode);
        String secrets = normalized(secretProvider);
        String tier = normalized(defaultGovernanceTier);
        if (!Set.of("LOCAL", "PRODUCTION").contains(deployment))
            throw new IllegalStateException("Unsupported security deployment mode: " + deployment);
        if (!Set.of("LOCAL", "SESSION", "TRUSTED_GATEWAY", "OIDC").contains(identity))
            throw new IllegalStateException("Unsupported identity mode: " + identity);
        if ("TRUSTED_GATEWAY".equals(identity) && gatewayToken.trim().length() < 32)
            throw new IllegalStateException("TRUSTED_GATEWAY requires a gateway token of at least 32 characters");
        if ("OIDC".equals(identity) && verifierCount < 1)
            throw new IllegalStateException("OIDC requires a deployed IdentityAssertionVerifier");
        if ("PRODUCTION".equals(deployment)) {
            if (!requireActorHeader) throw new IllegalStateException("Production requires authenticated actor headers");
            if ("LOCAL".equals(identity)) throw new IllegalStateException("Production cannot use LOCAL identity mode");
            if ("ENVIRONMENT".equals(secrets) && !allowEnvironmentSecrets)
                throw new IllegalStateException("Production requires an external secret provider or an explicit environment-secret exception");
            if (allowPrivateNetwork)
                throw new IllegalStateException("Production forbids ontology.platform.connectors.allow-private-network=true");
            if (!io.ontogate.ontology.connector.NetworkAddressGuard.isJvmResolverInstalled())
                throw new IllegalStateException("Production requires the guarded JVM InetAddressResolver SPI to be installed when allow-private-network=false");
            if (allowEmbedded)
                throw new IllegalStateException("Production forbids ontology.platform.connectors.allow-embedded=true");
            if (!"STANDARD".equals(tier))
                throw new IllegalStateException("Production requires default-governance-tier=STANDARD");
            if (allowInsecureJwksUri)
                throw new IllegalStateException("Production forbids insecure HTTP OIDC JWKS URIs");
            if (bootstrapEnabled)
                throw new IllegalStateException("Production requires ontology.platform.security.bootstrap-enabled=false");
            String origins = allowedOrigins == null ? "" : allowedOrigins.toLowerCase(Locale.ROOT);
            if (origins.isBlank() || origins.contains("*") || origins.contains("localhost")
                || origins.contains("127.0.0.1") || origins.contains("::1")) {
                throw new IllegalStateException("Production allowed-origins must not contain wildcards or loopback hosts");
            }
            String trimmedPassword = datasourcePassword == null ? "" : datasourcePassword.trim();
            if (trimmedPassword.isBlank() || trimmedPassword.length() < 8
                || Set.of("ontogate", "ontogate-local-dev", "postgres", "password", "changeme").contains(trimmedPassword.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException("Production requires a strong non-default database password");
            }
            String forwardStrategy = normalized(forwardHeadersStrategy);
            if (!forwardStrategy.isBlank() && !"NONE".equals(forwardStrategy)) {
                boolean trustedGateway = "TRUSTED_GATEWAY".equals(identity) && gatewayToken != null && !gatewayToken.isBlank();
                if (!trustedGateway) {
                    throw new IllegalStateException(
                        "Production forbids server.forward-headers-strategy=" + forwardStrategy
                            + " unless identity-mode=TRUSTED_GATEWAY with a configured gateway token"
                    );
                }
            }
        }
    }

    private static String normalized(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }
}
