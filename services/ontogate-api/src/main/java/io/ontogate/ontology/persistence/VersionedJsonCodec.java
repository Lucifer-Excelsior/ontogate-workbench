// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.persistence;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Version boundary for JSON values persisted in relational columns.
 *
 * <p>New writes always use {@code {"schemaVersion":".../v1","payload":...}}.
 * A value without an envelope is accepted only through the explicit legacy-v0
 * adapter. Unknown versions and malformed envelopes fail closed so a newer
 * writer cannot be silently interpreted with an older authorization or audit
 * schema.</p>
 */
@Component
public class VersionedJsonCodec {
    private final ObjectMapper json;

    public VersionedJsonCodec(ObjectMapper json) {
        this.json = json;
    }

    public String write(String schemaVersion, Object payload) {
        requireVersion(schemaVersion);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schemaVersion", schemaVersion);
        envelope.put("payload", payload);
        try {
            return json.writeValueAsString(envelope);
        } catch (Exception error) {
            throw new PersistedJsonSchemaException("Unable to encode persisted JSON for " + schemaVersion, error);
        }
    }

    public <T> Decoded<T> read(String value, String expectedSchemaVersion, TypeReference<T> type) {
        requireVersion(expectedSchemaVersion);
        if (value == null || value.isBlank()) {
            throw new PersistedJsonSchemaException("Persisted JSON for " + expectedSchemaVersion + " is empty");
        }
        final JsonNode root;
        try {
            root = json.readTree(value);
        } catch (Exception error) {
            throw new PersistedJsonSchemaException("Persisted JSON for " + expectedSchemaVersion + " is malformed", error);
        }
        if (root == null || root.isNull()) {
            throw new PersistedJsonSchemaException("Persisted JSON for " + expectedSchemaVersion + " is null");
        }

        boolean hasVersion = root.isObject() && root.has("schemaVersion");
        boolean looksLikeEnvelope = root.isObject() && root.has("payload");
        if (!hasVersion) {
            if (looksLikeEnvelope) {
                throw new PersistedJsonSchemaException("Persisted JSON envelope is missing schemaVersion");
            }
            return new Decoded<>(convert(root, expectedSchemaVersion, type), true);
        }

        JsonNode version = root.get("schemaVersion");
        if (!version.isTextual() || version.asText().isBlank()) {
            throw new PersistedJsonSchemaException("Persisted JSON schemaVersion must be a non-empty string");
        }
        if (!expectedSchemaVersion.equals(version.asText())) {
            throw new PersistedJsonSchemaException("Unsupported persisted JSON schemaVersion " + version.asText()
                + "; expected " + expectedSchemaVersion);
        }
        if (!root.has("payload") || root.get("payload").isNull()) {
            throw new PersistedJsonSchemaException("Persisted JSON " + expectedSchemaVersion + " envelope has no payload");
        }
        return new Decoded<>(convert(root.get("payload"), expectedSchemaVersion, type), false);
    }

    private <T> T convert(JsonNode node, String schemaVersion, TypeReference<T> type) {
        try {
            return json.convertValue(node, json.getTypeFactory().constructType(type));
        } catch (Exception error) {
            throw new PersistedJsonSchemaException("Persisted JSON payload does not conform to " + schemaVersion, error);
        }
    }

    private static void requireVersion(String value) {
        if (value == null || value.isBlank() || !value.endsWith("/v1")) {
            throw new IllegalArgumentException("A concrete /v1 schemaVersion is required");
        }
    }

    public record Decoded<T>(T payload, boolean legacyUnversioned) {}
}
