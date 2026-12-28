// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

/**
 * Runtime extension point for resolving connector credentials without persisting
 * secret values in platform data or release packages.
 */
public interface ConnectorSecretResolver {
    String resolve(String credentialAlias);

    default String resolve(String tenantId, String organizationId, String credentialAlias) {
        return resolve(credentialAlias);
    }

    boolean isConfigured(String credentialAlias);

    default boolean isConfigured(String tenantId, String organizationId, String credentialAlias) {
        return isConfigured(credentialAlias);
    }

    String providerName();
}
