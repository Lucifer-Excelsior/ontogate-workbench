// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

import java.nio.file.Path;
import java.time.Instant;

public record ReleaseArtifact(
    String id,
    String projectId,
    String reviewId,
    String version,
    String revision,
    String packageSha256,
    Path zipPath,
    Instant createdAt
) {}
