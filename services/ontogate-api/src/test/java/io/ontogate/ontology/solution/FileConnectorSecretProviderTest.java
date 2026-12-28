// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileConnectorSecretProviderTest {
    @TempDir Path directory;

    @Test void resolvesAFileSecretAndTrimsOnlyItsLineEnding() throws Exception {
        Files.writeString(directory.resolve("DB_PASSWORD"), "s3cret value\n");
        FileConnectorSecretProvider provider = new FileConnectorSecretProvider(directory.toString());

        assertThat(provider.providerName()).isEqualTo("FILE");
        assertThat(provider.isConfigured("DB_PASSWORD")).isTrue();
        assertThat(provider.resolve("DB_PASSWORD")).isEqualTo("s3cret value");
    }

    @Test void rejectsTraversalMissingAndEmptyReferences() throws Exception {
        Files.writeString(directory.resolve("EMPTY"), "");
        FileConnectorSecretProvider provider = new FileConnectorSecretProvider(directory.toString());

        assertThat(provider.isConfigured("../outside")).isFalse();
        assertThat(provider.isConfigured("EMPTY")).isFalse();
        assertThatThrownBy(() -> provider.resolve("../outside")).hasMessageContaining("not configured");
        assertThatThrownBy(() -> provider.resolve("MISSING")).hasMessageContaining("not configured");
    }
}
