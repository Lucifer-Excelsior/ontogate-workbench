// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

class VersionedJsonCodecTest {
    private static final String VERSION = "identity-invitation-roles/v1";
    private static final TypeReference<List<String>> ROLES = new TypeReference<>() {};
    private final VersionedJsonCodec codec = new VersionedJsonCodec(new ObjectMapper());

    @Test
    void writesVersionedEnvelopeAndReadsCurrentVersion() {
        String encoded = codec.write(VERSION, List.of("MEMBER"));
        var decoded = codec.read(encoded, VERSION, ROLES);
        assertThat(encoded).contains("\"schemaVersion\":\"" + VERSION + "\"");
        assertThat(decoded.payload()).containsExactly("MEMBER");
        assertThat(decoded.legacyUnversioned()).isFalse();
    }

    @Test
    void upgradesUnversionedV0ThroughAnExplicitLegacyAdapter() {
        var decoded = codec.read("[\"MEMBER\"]", VERSION, ROLES);
        assertThat(decoded.payload()).containsExactly("MEMBER");
        assertThat(decoded.legacyUnversioned()).isTrue();
        assertThat(codec.write(VERSION, decoded.payload())).contains("\"schemaVersion\":\"" + VERSION + "\"");
    }

    @Test
    void rejectsFutureVersionAndMalformedValues() {
        assertThatThrownBy(() -> codec.read("{\"schemaVersion\":\"identity-invitation-roles/v2\",\"payload\":[\"MEMBER\"]}", VERSION, ROLES))
            .isInstanceOf(PersistedJsonSchemaException.class).hasMessageContaining("Unsupported");
        assertThatThrownBy(() -> codec.read("{\"schemaVersion\":\"identity-invitation-roles/v1\"}", VERSION, ROLES))
            .isInstanceOf(PersistedJsonSchemaException.class).hasMessageContaining("no payload");
        assertThatThrownBy(() -> codec.read("{broken", VERSION, ROLES))
            .isInstanceOf(PersistedJsonSchemaException.class).hasMessageContaining("malformed");
        assertThatThrownBy(() -> codec.read("{\"payload\":[\"MEMBER\"]}", VERSION, ROLES))
            .isInstanceOf(PersistedJsonSchemaException.class).hasMessageContaining("missing schemaVersion");
    }
}
