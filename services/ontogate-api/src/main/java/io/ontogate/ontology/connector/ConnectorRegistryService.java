// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import static io.ontogate.ontology.connector.ConnectorRegistryModels.CapabilityDeclaration;
import static io.ontogate.ontology.connector.ConnectorRegistryModels.ConnectorCatalog;
import static io.ontogate.ontology.connector.ConnectorRegistryModels.ConnectorManifest;

import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.security.AccessDeniedException;

/**
 * Registry projection loaded from the single connector capability fact source.
 * Connector instances still belong to the existing data-source subsystem and
 * secrets remain external references.
 */
@Service
public class ConnectorRegistryService {
    public static final String MANIFEST_VERSION = "1.1";
    public static final String MANIFEST_RESOURCE = "connector-capabilities-v1.json";

    private final ConnectorCatalog catalog;
    private final Map<String, ConnectorManifest> manifests;

    public ConnectorRegistryService(ObjectMapper objectMapper) {
        try (InputStream input = new ClassPathResource(MANIFEST_RESOURCE).getInputStream()) {
            this.catalog = objectMapper.readValue(input, ConnectorCatalog.class);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to load connector capability manifest", error);
        }
        if (!MANIFEST_VERSION.equals(catalog.schemaVersion()) || !catalog.evidenceVocabulary().equals(List.of("LIVE", "CONTRACT_ONLY", "PLANNED"))) {
            throw new IllegalStateException("Unsupported connector capability manifest schema or evidence vocabulary");
        }
        this.manifests = catalog.connectors().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
            ConnectorManifest::connectorKind, value -> value
        ));
    }

    public ConnectorCatalog catalog() {
        return catalog;
    }

    public List<ConnectorManifest> list(String family, String resourceType, String capability) {
        String normalizedFamily = normalize(family);
        String normalizedResource = normalize(resourceType);
        String normalizedCapability = normalize(capability);
        return manifests.values().stream()
            .filter(item -> normalizedFamily.isBlank() || item.family().equals(normalizedFamily))
            .filter(item -> normalizedResource.isBlank() || item.resourceTypes().contains(normalizedResource))
            .filter(item -> normalizedCapability.isBlank() || supports(item.capabilities(), normalizedCapability))
            .sorted(java.util.Comparator.comparing(ConnectorManifest::connectorKind))
            .toList();
    }

    public ConnectorManifest get(String connectorKind) {
        ConnectorManifest manifest = manifests.get(normalize(connectorKind));
        if (manifest == null) throw new AccessDeniedException(404, "Connector manifest not found");
        return manifest;
    }

    public ConnectorManifest validateProfile(String connectorKind, String resourceType, String authType, String credentialAlias) {
        ConnectorManifest manifest = get(connectorKind);
        if (!"LIVE".equals(manifest.executionLevel())) {
            throw new AccessDeniedException(422, manifest.connectorKind() + " is " + manifest.executionLevel() + " and cannot be configured for live execution");
        }
        String resource = normalize(resourceType);
        String auth = normalize(authType);
        if (!manifest.resourceTypes().contains(resource)) {
            throw new AccessDeniedException(422, manifest.connectorKind() + " does not support resource type " + resource);
        }
        if (!manifest.credentialPolicy().supportedAuthTypes().contains(auth)) {
            throw new AccessDeniedException(422, manifest.connectorKind() + " does not support authentication type " + auth);
        }
        if (manifest.credentialPolicy().required() && normalize(credentialAlias).isBlank()) {
            throw new AccessDeniedException(422, "Active credential reference is required");
        }
        return manifest;
    }

    private static boolean supports(CapabilityDeclaration capabilities, String capability) {
        return switch (capability) {
            case "TEST" -> capabilities.test();
            case "DISCOVER" -> capabilities.discover();
            case "HEALTH" -> capabilities.health();
            case "DRIFT" -> capabilities.drift();
            case "PAGINATION" -> !capabilities.paginationStrategies().isEmpty();
            case "RATE_LIMIT" -> capabilities.rateLimit().supported();
            default -> false;
        };
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
    }
}
