// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import io.ontogate.ontology.security.AccessDeniedException;

/** Resolves provider-qualified references without exposing values to persistence. */
@Component
public class ProviderBackedConnectorSecretResolver implements ConnectorSecretResolver {
    private static final Logger LOG = LoggerFactory.getLogger(ProviderBackedConnectorSecretResolver.class);
    private final List<SecretProvider> providers;
    private final String defaultProvider;
    private final String deploymentMode;
    private final ObjectProvider<JdbcTemplate> jdbcProvider;

    @org.springframework.beans.factory.annotation.Autowired
    public ProviderBackedConnectorSecretResolver(List<SecretProvider> providers,
        @Value("${ontology.platform.security.secret-provider:ENVIRONMENT}") String defaultProvider,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode,
        ObjectProvider<JdbcTemplate> jdbcProvider) {
        this.providers = List.copyOf(providers);
        this.defaultProvider = normalize(defaultProvider);
        this.deploymentMode = normalize(deploymentMode);
        this.jdbcProvider = jdbcProvider;
        provider(this.defaultProvider);
    }

    public ProviderBackedConnectorSecretResolver(List<SecretProvider> providers,
        String defaultProvider,
        String deploymentMode) {
        this(providers, defaultProvider, deploymentMode, null);
    }

    public ProviderBackedConnectorSecretResolver(List<SecretProvider> providers, String defaultProvider) {
        this(providers, defaultProvider, "LOCAL", null);
    }

    @Override public String resolve(String credentialAlias) {
        return resolve("urn:tenant:local", "urn:organization:local", credentialAlias);
    }

    @Override public String resolve(String tenantId, String organizationId, String credentialAlias) {
        Reference reference = reference(credentialAlias);
        requireActiveCredentialStatus(tenantId, organizationId, reference.key());
        SecretProvider secretProvider = provider(reference.provider());
        String scopedKey = io.ontogate.ontology.connector.CredentialAliasPolicy.scopedSecretKey(tenantId, organizationId, reference.key());
        if (!scopedKey.equals(reference.key())) {
            if (!secretProvider.isConfigured(scopedKey)) {
                throw missing(credentialAlias);
            }
            String value = resolveFromProvider(secretProvider, scopedKey, credentialAlias);
            if (value == null) throw missing(credentialAlias);
            return value;
        }
        String value = resolveFromProvider(secretProvider, reference.key(), credentialAlias);
        if (value == null) throw missing(credentialAlias);
        return value;
    }

    private static String resolveFromProvider(SecretProvider secretProvider, String key, String rawAlias) {
        try {
            return secretProvider.resolve(key);
        } catch (AccessDeniedException error) {
            LOG.warn("Secret provider '{}' failed to resolve credential alias '{}': {}",
                secretProvider.providerName(), rawAlias, error.getMessage());
            String provider = secretProvider.providerName() == null ? "" : secretProvider.providerName().trim().toUpperCase(Locale.ROOT);
            String detail = "FILE".equals(provider)
                ? "Configured connector credential file is unavailable"
                : "Configured connector credential alias is not available in the runtime environment";
            throw new AccessDeniedException(error.status(), detail);
        }
    }

    @Override public boolean isConfigured(String credentialAlias) {
        return isConfigured("urn:tenant:local", "urn:organization:local", credentialAlias);
    }

    @Override public boolean isConfigured(String tenantId, String organizationId, String credentialAlias) {
        try {
            Reference reference = reference(credentialAlias);
            if (!isCredentialStatusActiveOrUnregistered(tenantId, organizationId, reference.key())) return false;
            String scopedKey = io.ontogate.ontology.connector.CredentialAliasPolicy.scopedSecretKey(tenantId, organizationId, reference.key());
            return provider(reference.provider()).isConfigured(scopedKey);
        } catch (AccessDeniedException invalid) {
            return false;
        }
    }

    private void requireActiveCredentialStatus(String tenantId, String organizationId, String aliasKey) {
        JdbcTemplate jdbc = jdbcProvider == null ? null : jdbcProvider.getIfAvailable();
        if (jdbc == null) return;
        String t = (tenantId == null || tenantId.isBlank()) ? "urn:tenant:local" : tenantId;
        String o = (organizationId == null || organizationId.isBlank()) ? "urn:organization:local" : organizationId;
        List<String> statuses;
        try {
            statuses = jdbc.query(
                "SELECT status FROM credential_references WHERE tenant_id = ? AND organization_id = ? AND alias = ?",
                (rs, row) -> rs.getString("status"), t, o, aliasKey.toUpperCase(Locale.ROOT)
            );
        } catch (org.springframework.dao.DataAccessException error) {
            throw new AccessDeniedException(422, "Credential reference registry unavailable");
        }
        if (!statuses.isEmpty() && !"ACTIVE".equalsIgnoreCase(statuses.getFirst())) {
            LOG.warn("Connector credential reference '{}' is disabled in tenant={} organization={}", aliasKey, t, o);
            throw new AccessDeniedException(422, "Configured connector credential reference is disabled");
        }
        if (statuses.isEmpty() && ("PRODUCTION".equalsIgnoreCase(deploymentMode)
            || !io.ontogate.ontology.connector.CredentialAliasPolicy.isLocalDefaultScope(t, o))) {
            LOG.warn("Active connector credential reference '{}' is not registered in tenant={} organization={}", aliasKey, t, o);
            throw new AccessDeniedException(422, "Active connector credential reference must be registered in this organization");
        }
    }

    private boolean isCredentialStatusActiveOrUnregistered(String tenantId, String organizationId, String aliasKey) {
        JdbcTemplate jdbc = jdbcProvider == null ? null : jdbcProvider.getIfAvailable();
        if (jdbc == null) return true;
        String t = (tenantId == null || tenantId.isBlank()) ? "urn:tenant:local" : tenantId;
        String o = (organizationId == null || organizationId.isBlank()) ? "urn:organization:local" : organizationId;
        try {
            List<String> statuses = jdbc.query(
                "SELECT status FROM credential_references WHERE tenant_id = ? AND organization_id = ? AND alias = ?",
                (rs, row) -> rs.getString("status"), t, o, aliasKey.toUpperCase(Locale.ROOT)
            );
            return statuses.isEmpty() || "ACTIVE".equalsIgnoreCase(statuses.getFirst());
        } catch (RuntimeException error) {
            LOG.warn("Failed to query credential reference status in tenant={} organization={}: {}", t, o, error.getMessage());
            return false;
        }
    }

    @Override public String providerName() { return defaultProvider; }

    private SecretProvider provider(String name) {
        return providers.stream().filter(candidate -> normalize(candidate.providerName()).equals(name)).findFirst()
            .orElseThrow(() -> new IllegalStateException("Configured secret provider is not installed: " + name));
    }

    private Reference reference(String alias) {
        if (alias == null || alias.isBlank()) throw missing(alias);
        String value = alias.trim();
        int separator = value.indexOf(':');
        if (separator < 1) return new Reference(defaultProvider, value);
        String requestedProvider = normalize(value.substring(0, separator));
        // Disallow cross-provider prefix override (e.g., ENVIRONMENT:key when FILE is pinned) in PRODUCTION or non-ENVIRONMENT deployments
        if (!requestedProvider.equals(defaultProvider)
            && ("PRODUCTION".equals(deploymentMode) || !"ENVIRONMENT".equals(defaultProvider))) {
            throw new AccessDeniedException(422, "Cross-provider credential prefix override is forbidden");
        }
        return new Reference(requestedProvider, value.substring(separator + 1));
    }

    private static AccessDeniedException missing(String alias) {
        LOG.warn("Connector credential reference '{}' is not configured", alias);
        return new AccessDeniedException(422, "Configured connector credential alias is not available in the runtime environment");
    }
    private static String normalize(String value) { return value.trim().toUpperCase(Locale.ROOT); }
    private record Reference(String provider, String key) {}
}
