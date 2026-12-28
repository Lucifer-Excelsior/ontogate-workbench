// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

import org.springframework.core.io.Resource;

public record ReleasePackageDownload(
    ReleaseArtifact artifact,
    Resource resource,
    long contentLength
) {}
