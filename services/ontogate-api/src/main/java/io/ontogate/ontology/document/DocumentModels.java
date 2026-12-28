// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import java.time.Instant;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

public final class DocumentModels {
    private DocumentModels() {}

    public record DocumentAsset(
        String id,
        String projectId,
        String dataSourceId,
        String fileName,
        String title,
        String mediaType,
        String fileExtension,
        long byteSize,
        String contentSha256,
        String language,
        String status,
        String parserName,
        String parserVersion,
        String parseError,
        List<String> warnings,
        int pageCount,
        int blockCount,
        String createdBy,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record ParseRun(
        String id,
        String documentId,
        int attempt,
        String status,
        String parserName,
        String parserVersion,
        int resumedFromOrdinal,
        int processedBlocks,
        String errorCode,
        String errorDetail,
        String startedBy,
        Instant startedAt,
        Instant completedAt
    ) {}

    public record DocumentBlock(
        String id,
        String documentId,
        String parseRunId,
        int ordinal,
        String blockKind,
        Integer pageNumber,
        Integer headingLevel,
        Integer tableIndex,
        Integer rowIndex,
        Integer columnIndex,
        int charStart,
        int charEnd,
        String text,
        String textSha256,
        Map<String, Object> locator,
        Instant createdAt
    ) {}

    public record DocumentDetail(
        DocumentAsset asset,
        List<ParseRun> parseRuns,
        List<DocumentBlock> blocks,
        OcrCapability ocr
    ) {}

    public record OcrCapability(
        boolean configured,
        String adapter,
        List<String> supportedLanguages,
        String boundary
    ) {}

    public record ExtractionBatch(
        String id,
        String projectId,
        String documentId,
        String baseRevision,
        String method,
        String modelName,
        String modelVersion,
        Map<String, Object> configuration,
        String status,
        int candidateCount,
        int decidedCount,
        String createdBy,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record SemanticCandidate(
        String id,
        String batchId,
        String candidateType,
        String label,
        String proposedIri,
        JsonNode operations,
        List<String> evidenceBlockIds,
        double confidence,
        String rationale,
        String clusterKey,
        String decision,
        String decisionReason,
        String decidedBy,
        Instant decidedAt,
        Instant updatedAt
    ) {}

    public record CandidateDecision(
        String id,
        String candidateId,
        String previousDecision,
        String nextDecision,
        JsonNode previousOperations,
        JsonNode nextOperations,
        String reason,
        String decidedBy,
        Instant decidedAt
    ) {}

    public record CandidateMerge(
        String id,
        String batchId,
        String sourceCandidateId,
        String targetCandidateId,
        String createdBy,
        Instant createdAt,
        String undoneBy,
        Instant undoneAt
    ) {}

    public record SemanticProvenance(
        String candidateId,
        String changeSetId,
        String resultRevision,
        String semanticIri,
        String evidenceBlockId,
        String provRelation,
        Instant createdAt
    ) {}

    public record ExtractionBatchDetail(
        ExtractionBatch batch,
        List<SemanticCandidate> candidates,
        List<CandidateDecision> decisionHistory,
        List<CandidateMerge> merges,
        List<SemanticProvenance> provenance
    ) {}

    public record BatchPreflight(
        String batchId,
        String baseRevision,
        String candidateRevision,
        int acceptedCandidates,
        int operationCount,
        long ontologyStatementCount,
        long shapeStatementCount,
        boolean valid,
        List<String> blockers
    ) {
        public BatchPreflight(
            String batchId,
            String baseRevision,
            String candidateRevision,
            int acceptedCandidates,
            int operationCount,
            long ontologyStatementCount,
            long shapeStatementCount,
            boolean valid
        ) {
            this(batchId, baseRevision, candidateRevision, acceptedCandidates, operationCount,
                ontologyStatementCount, shapeStatementCount, valid, List.of());
        }
    }

    public record BatchApplyResult(
        String batchId,
        String changeSetId,
        String previousRevision,
        String resultRevision,
        int candidateCount,
        int operationCount,
        int provenanceCount
    ) {}
}
