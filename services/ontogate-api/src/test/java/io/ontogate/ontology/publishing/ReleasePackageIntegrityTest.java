// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReleasePackageIntegrityTest {
    @TempDir Path releaseRoot;

    @Test void validatesAndStreamsAnUntamperedPackage() throws Exception {
        byte[] content = "valid ontology release package".getBytes();
        ReleaseArtifact artifact = artifact("release-valid", content);
        Files.write(artifact.zipPath(), content);

        ReleasePackageDownload download = service().prepareDownload(artifact);

        assertThat(download.contentLength()).isEqualTo(content.length);
        assertThat(download.resource().getInputStream().readAllBytes()).isEqualTo(content);
    }

    @Test void rejectsMissingAndTamperedPackagesBeforeResponseCreation() throws Exception {
        byte[] original = "expected".getBytes();
        ReleaseArtifact missing = artifact("release-missing", original);
        assertThatThrownBy(() -> service().prepareDownload(missing))
            .isInstanceOf(ReleaseRejectedException.class)
            .hasMessageContaining("unavailable");

        ReleaseArtifact tampered = artifact("release-tampered", original);
        Files.write(tampered.zipPath(), "modified".getBytes());
        assertThatThrownBy(() -> service().prepareDownload(tampered))
            .isInstanceOf(ReleaseRejectedException.class)
            .hasMessageContaining("SHA-256");
    }

    @Test void detectsSameSizeMutationThatOccursAfterPreflightWhileStreaming() throws Exception {
        byte[] original = "original".getBytes();
        ReleaseArtifact artifact = artifact("release-race", original);
        Files.write(artifact.zipPath(), original);
        ReleasePackageDownload download = service().prepareDownload(artifact);
        Files.write(artifact.zipPath(), "mutated!".getBytes());

        assertThatThrownBy(() -> download.resource().getInputStream().readAllBytes())
            .isInstanceOf(java.io.IOException.class)
            .hasMessageContaining("changed while");
    }

    private ReleaseService service() {
        return new ReleaseService(null, null, null, null, null, null, null, releaseRoot.toString());
    }

    private ReleaseArtifact artifact(String id, byte[] expectedContent) throws Exception {
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expectedContent));
        return new ReleaseArtifact(
            id, "urn:project:test", "urn:review:test", "1.0.0", "sha256:" + "0".repeat(64),
            sha256, releaseRoot.resolve(id + ".zip"), Instant.now()
        );
    }
}
