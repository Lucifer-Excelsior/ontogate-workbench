// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.quality;

import java.time.Instant;
import java.util.List;

import io.ontogate.ontology.project.OntologyImpactService.ImpactConsumer;

public final class QualityEvolutionModels {
    private QualityEvolutionModels() {}

    public record CategoryEvolution(String category, String label, int addedCount, int removedCount, String risk, String explanation) {}
    public record RevisionQuality(String revision, String status, int blockerCount, int warningCount, int infoCount, int waivedCount, String evidenceSha256) {}
    public record QualityEvolution(
        String projectId,
        String fromRevision,
        String toRevision,
        String decision,
        String summary,
        List<CategoryEvolution> categories,
        List<String> changedEntityIris,
        RevisionQuality beforeQuality,
        RevisionQuality afterQuality,
        int newFindingCount,
        int resolvedFindingCount,
        int persistentFindingCount,
        String downstreamRiskLevel,
        int requiresRevalidationCount,
        int staleConsumerCount,
        List<ImpactConsumer> consumers,
        List<String> guidance,
        Instant generatedAt
    ) {}
}
