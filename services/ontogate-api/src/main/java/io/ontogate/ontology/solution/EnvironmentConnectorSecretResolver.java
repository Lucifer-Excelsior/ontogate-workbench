// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import io.ontogate.ontology.security.AccessDeniedException;

@Component
public class EnvironmentConnectorSecretResolver implements SecretProvider {
    private static final Logger LOG = LoggerFactory.getLogger(EnvironmentConnectorSecretResolver.class);
    private static final String FLAGSHIP_ALIAS_PREFIX = "FLAGSHIP_SANDBOX_";
    private final Environment environment;

    public EnvironmentConnectorSecretResolver(Environment environment) {
        this.environment = environment;
    }

    @Override
    public String resolve(String credentialAlias) {
        String property = environment.getProperty("ontology.platform.connectors.secrets." + credentialAlias);
        if (property != null) return property;
        String fromEnvironment = System.getenv("ONTOLOGY_CONNECTOR_SECRET_" + credentialAlias);
        if (fromEnvironment != null && !fromEnvironment.isBlank()) return fromEnvironment;
        if (credentialAlias != null && credentialAlias.startsWith(FLAGSHIP_ALIAS_PREFIX)) {
            String sandbox = environment.getProperty("ontology.platform.flagship-demo.sandbox-password");
            if (sandbox != null && !sandbox.isBlank()) return sandbox;
        }
        LOG.warn("Connector credential alias '{}' is not configured in the runtime environment", credentialAlias);
        throw new AccessDeniedException(422, "Configured connector credential alias is not available in the runtime environment");
    }

    @Override
    public boolean isConfigured(String credentialAlias) {
        String property = environment.getProperty("ontology.platform.connectors.secrets." + credentialAlias);
        String fromEnvironment = System.getenv("ONTOLOGY_CONNECTOR_SECRET_" + credentialAlias);
        String sandbox = credentialAlias != null && credentialAlias.startsWith(FLAGSHIP_ALIAS_PREFIX)
            ? environment.getProperty("ontology.platform.flagship-demo.sandbox-password") : null;
        return property != null || fromEnvironment != null && !fromEnvironment.isBlank() || sandbox != null && !sandbox.isBlank();
    }

    @Override public String providerName() { return "ENVIRONMENT"; }
}
