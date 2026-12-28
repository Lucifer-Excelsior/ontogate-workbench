// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;

import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;

/**
 * Shared credential-alias authorization and syntax guard.
 * Prevents cross-tenant secret alias confused-deputy exfiltration, provider-prefix smuggling
 * (e.g. ENVIRONMENT:key), and platform environment secret binding.
 */
public final class CredentialAliasPolicy {
    private static final Pattern ALIAS_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]{2,63}");
    private static final List<String> FORBIDDEN_PLATFORM_PREFIXES = List.of(
        "ONTOLOGY_", "SPRING_", "POSTGRES_", "DATABASE_", "JDBC_",
        "MCP_", "AWS_", "GOOGLE_", "JAVA_", "KUBERNETES_"
    );
    private static final List<String> FORBIDDEN_EXACT = List.of("PATH", "HOME", "USER", "PWD", "SHELL", "SECRET_KEY");

    private CredentialAliasPolicy() {}

    public static String normalizeAndValidateFormat(String rawAlias) {
        if (rawAlias == null || rawAlias.isBlank()) {
            throw new AccessDeniedException(422, "Credential alias is required");
        }
        String alias = rawAlias.trim().toUpperCase(Locale.ROOT);
        if (!ALIAS_PATTERN.matcher(alias).matches()) {
            throw new AccessDeniedException(422, "Credential alias must contain 3-64 uppercase letters, digits or underscores");
        }
        for (String prefix : FORBIDDEN_PLATFORM_PREFIXES) {
            if (alias.startsWith(prefix)) {
                throw new AccessDeniedException(422, "Credential alias uses a reserved platform prefix");
            }
        }
        if (FORBIDDEN_EXACT.contains(alias)) {
            throw new AccessDeniedException(422, "Credential alias uses a reserved environment variable name");
        }
        return alias;
    }

    /**
     * Verifies that {@code alias} is registered and ACTIVE within the caller's
     * {@code (tenant_id, organization_id)} scope. Unregistered alias fallback is
     * restricted strictly to the single-tenant local sandbox ({@code urn:tenant:local}
     * / {@code urn:organization:local}) in non-PRODUCTION mode when no other tenant
     * has registered {@code alias}.
     */
    public static String requireAuthorized(JdbcTemplate jdbc, String rawAlias, Actor actor, String deploymentMode) {
        String alias = normalizeAndValidateFormat(rawAlias);
        if (jdbc == null) {
            if ("PRODUCTION".equalsIgnoreCase(deploymentMode) || !isLocalDefaultScope(actor.tenantId(), actor.organizationId())) {
                throw new AccessDeniedException(422, "Credential reference registry unavailable");
            }
            return alias;
        }
        List<String> scopedStatuses;
        Integer foreignCount;
        try {
            scopedStatuses = jdbc.query(
                "SELECT status FROM credential_references WHERE tenant_id = ? AND organization_id = ? AND alias = ?",
                (rs, n) -> rs.getString("status"),
                actor.tenantId(), actor.organizationId(), alias
            );
            foreignCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM credential_references WHERE alias = ? AND (tenant_id <> ? OR organization_id <> ?)",
                Integer.class, alias, actor.tenantId(), actor.organizationId()
            );
        } catch (org.springframework.dao.DataAccessException error) {
            throw new AccessDeniedException(422, "Credential reference registry unavailable");
        }
        if (scopedStatuses.isEmpty()) {
            // Unify missing and foreign-tenant credential alias rejections to HTTP 422 (no cross-tenant alias oracle)
            if ((foreignCount != null && foreignCount > 0)
                || "PRODUCTION".equalsIgnoreCase(deploymentMode)
                || !isLocalDefaultScope(actor.tenantId(), actor.organizationId())) {
                throw new AccessDeniedException(422, "Active credential reference must be registered in this organization: " + alias);
            }
            return alias;
        }
        if (!"ACTIVE".equalsIgnoreCase(scopedStatuses.get(0))) {
            throw new AccessDeniedException(422, "Credential reference is disabled");
        }
        return alias;
    }

    public static boolean isLocalDefaultScope(String tenantId, String organizationId) {
        return (tenantId == null || tenantId.isBlank() || "urn:tenant:local".equals(tenantId))
            && (organizationId == null || organizationId.isBlank() || "urn:organization:local".equals(organizationId));
    }

    public static String scopedSecretKey(String tenantId, String organizationId, String key) {
        if (isLocalDefaultScope(tenantId, organizationId)) {
            return key;
        }
        String rawT = stripPrefix(tenantId, "urn:tenant:");
        String rawO = stripPrefix(organizationId, "urn:organization:");
        String t = rawT.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
        String o = rawO.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
        if (rawT.matches("[a-z0-9]+") && rawO.matches("[a-z0-9]+")) {
            return t + "__" + o + "__" + key;
        }
        return t + "__" + o + "_" + scopeHash12(tenantId, organizationId) + "__" + key;
    }

    private static String scopeHash12(String tenantId, String organizationId) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(((tenantId == null ? "" : tenantId) + "\0" + (organizationId == null ? "" : organizationId))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 6).toUpperCase(Locale.ROOT);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String stripPrefix(String value, String prefix) {
        if (value == null) return "UNKNOWN";
        return value.startsWith(prefix) ? value.substring(prefix.length()) : value;
    }
}
