// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import java.util.List;

public final class ConnectorRegistryModels {
    private ConnectorRegistryModels() {}

    public record ConnectorManifest(
        String manifestVersion,
        String connectorKind,
        String displayName,
        String family,
        String executionLevel,
        String maturity,
        String certificationLevel,
        List<String> resourceTypes,
        List<String> endpointSchemes,
        CredentialPolicy credentialPolicy,
        CapabilityDeclaration capabilities,
        List<ConfigurationField> configurationFields,
        String implementation,
        List<String> evidenceRefs,
        List<String> limitations
    ) {}

    public record ConnectorCatalog(
        String schemaVersion,
        List<String> evidenceVocabulary,
        List<ConnectorManifest> connectors
    ) {}

    public record CredentialPolicy(
        boolean referenceOnly,
        boolean required,
        List<String> supportedAuthTypes
    ) {}

    public record CapabilityDeclaration(
        boolean test,
        boolean discover,
        boolean health,
        boolean drift,
        List<String> paginationStrategies,
        RateLimitDeclaration rateLimit
    ) {}

    public record RateLimitDeclaration(
        boolean supported,
        boolean configurable,
        boolean responseHeaderAware
    ) {}

    public record ConfigurationField(
        String name,
        String valueType,
        boolean required,
        boolean credentialReference,
        String description
    ) {}
}
