// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

public final class SolutionModels {
    private SolutionModels() {}

    public record Solution(
        String id,
        String ontologyProjectId,
        String name,
        String summary,
        String businessGoal,
        String category,
        String targetUsers,
        String ownerActorId,
        String status,
        String createdBy,
        Instant createdAt,
        Instant updatedAt,
        long requirementsRevision,
        List<AcceptanceTarget> acceptanceTargets
    ) {
        public Solution {
            if (requirementsRevision == 0) requirementsRevision = 1;
            acceptanceTargets = acceptanceTargets == null ? List.of() : List.copyOf(acceptanceTargets);
        }
        public Solution(String id, String ontologyProjectId, String name, String summary, String businessGoal, String category,
                        String targetUsers, String ownerActorId, String status, String createdBy, Instant createdAt, Instant updatedAt) {
            this(id, ontologyProjectId, name, summary, businessGoal, category, targetUsers, ownerActorId, status, createdBy, createdAt, updatedAt, 1, List.of());
        }
    }

    public record CapabilityQuestion(
        String id,
        String solutionId,
        String question,
        String acceptanceCriteria,
        String status,
        int sortOrder,
        Instant createdAt,
        QuestionTraceability traceability
    ) {
        public CapabilityQuestion { if (traceability == null) traceability = QuestionTraceability.empty(); }
        public CapabilityQuestion(String id, String solutionId, String question, String acceptanceCriteria, String status, int sortOrder, Instant createdAt) {
            this(id, solutionId, question, acceptanceCriteria, status, sortOrder, createdAt, QuestionTraceability.empty());
        }
    }

    public record AcceptanceTarget(String key, String metric, String comparator, BigDecimal target, String unit,
                                   String description, boolean critical) {}
    public record ResourceReference(String resourceId, String discoveryId) {}
    public record DocumentReference(String documentId, String parseRunId, List<String> blockIds) {}
    public record DataRequirement(String key, String description, Boolean required, List<ResourceReference> resourceRefs,
                                  List<DocumentReference> documentRefs, List<String> mappingRevisionIds) {}
    public record ApplicationTarget(String applicationId, String applicationVersionId, String scenarioBindingId) {}
    public record SemanticCaseReference(String applicationId, String suiteId, String caseId) {}
    public record QuestionTraceability(int schemaVersion, List<DataRequirement> dataRequirements,
                                      List<ApplicationTarget> applicationTargets, List<String> capabilityTestIds,
                                      List<SemanticCaseReference> semanticCaseRefs) {
        public static QuestionTraceability empty() { return new QuestionTraceability(1, List.of(), List.of(), List.of(), List.of()); }
    }
    public record RequirementsGap(String code, String path, String message) {}
    public record EntityCoverage(String entityIri, String coverageKind, String rationale) {}
    public record QuestionRequirements(CapabilityQuestion question, List<EntityCoverage> entityCoverage,
                                       List<RequirementsGap> gaps, String evidenceStatus) {}
    public record SourceReference(String kind, String id, String status, Map<String,Object> version) {}
    public record RequirementsCapture(String solutionId, String ontologyProjectId, long requirementsRevision,
                                      String requirementsSha256, String snapshotSha256, List<String> questionIds,
                                      String currentOntologyRevision, List<AcceptanceTarget> acceptanceTargets,
                                      List<QuestionRequirements> questions, List<SourceReference> sources,
                                      Map<String,String> snapshotDimensions, String evidenceStatus, Instant generatedAt) {}

    // Package 0.7/0.8/0.9 DTOs are intentionally fixed; domain extensions are not added to old payloads.
    public static Map<String,Object> legacySolution(Solution value) {
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("id", value.id()); out.put("ontologyProjectId", value.ontologyProjectId()); out.put("name", value.name());
        out.put("summary", value.summary()); out.put("businessGoal", value.businessGoal()); out.put("category", value.category());
        out.put("targetUsers", value.targetUsers()); out.put("ownerActorId", value.ownerActorId()); out.put("status", value.status());
        out.put("createdBy", value.createdBy()); out.put("createdAt", value.createdAt()); out.put("updatedAt", value.updatedAt());
        return out;
    }
    public static Map<String,Object> legacyQuestion(CapabilityQuestion value) {
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("id", value.id()); out.put("solutionId", value.solutionId()); out.put("question", value.question());
        out.put("acceptanceCriteria", value.acceptanceCriteria()); out.put("status", value.status());
        out.put("sortOrder", value.sortOrder()); out.put("createdAt", value.createdAt()); return out;
    }

    public record SolutionResource(
        String id,
        String solutionId,
        String name,
        String resourceType,
        String connectionMode,
        String endpoint,
        String description,
        String mockPayload,
        Instant createdAt,
        String dataSourceId
    ) {}

    public record SemanticMapping(
        String id,
        String solutionId,
        String resourceId,
        String sourceSelector,
        String targetIri,
        String mappingKind,
        String targetClassIri,
        String lookupSelector,
        String transformExpression,
        Instant createdAt
    ) {}

    public record CapabilityTest(
        String id,
        String solutionId,
        String resourceId,
        String name,
        String testMode,
        String inputText,
        String expectedOutput,
        String mockOutput,
        String toolName,
        Map<String, Object> toolArguments,
        ToolTestAssertions assertions,
        String status,
        String lastActualOutput,
        String lastEvidenceRunId,
        Instant lastRunAt,
        Instant createdAt
    ) {}

    public record ToolTestAssertions(
        Integer minimumRowCount,
        Integer maximumRowCount,
        List<String> requiredColumns,
        List<String> maskedColumns
    ) {}

    public record AssertionResult(String assertion, boolean passed, String detail) {}

    public record CapabilityTestRun(
        String id,
        String testId,
        String solutionId,
        String resourceId,
        String testMode,
        String status,
        String toolName,
        String templateRevisionId,
        String queryRunId,
        String parameterSha256,
        String resultSha256,
        String evidenceSha256,
        int rowCount,
        Integer quotaUsed,
        Integer quotaRemaining,
        List<String> maskedColumns,
        List<AssertionResult> assertionResults,
        String executedBy,
        Instant executedAt
    ) {}

    public record DiscoveredField(
        String selector,
        String name,
        String dataType,
        boolean required
    ) {}

    public record DiscoveredOperation(
        String method,
        String path,
        String operationId,
        String summary,
        List<DiscoveredField> responseFields
    ) {}

    public record ResourceDiscovery(
        String id,
        String solutionId,
        String resourceId,
        String documentType,
        String documentTitle,
        String documentVersion,
        String sourceFingerprint,
        int operationCount,
        int fieldCount,
        List<DiscoveredOperation> operations,
        List<DiscoveredField> fields,
        String createdBy,
        Instant createdAt
    ) {}

    public record FieldProfile(
        String selector,
        String name,
        String dataType,
        boolean required,
        int totalCount,
        int nullCount,
        int distinctCount,
        double uniqueRate,
        String minimumValue,
        String maximumValue,
        double averageLength,
        String semanticRole,
        boolean sensitive,
        double qualityScore,
        List<String> diagnostics
    ) {}

    public record DataProfileRun(
        String id,
        String discoveryId,
        String solutionId,
        String resourceId,
        String sourceScope,
        String sourceFingerprint,
        int sampleSize,
        int processedCount,
        boolean truncated,
        List<FieldProfile> fields,
        List<Map<String, Object>> sampleRows,
        String generationMode,
        boolean externalModelUsed,
        String disclosure,
        String createdBy,
        Instant createdAt
    ) {}

    public record SuggestedMapping(String sourceSelector, String targetIri, String dataType) {}

    public record DraftConflict(String category, String severity, String iri, String message) {}

    public record OntologyDraft(
        String discoveryId,
        String projectId,
        String baseRevision,
        String namespace,
        String recordClassName,
        String format,
        String turtle,
        String shaclTurtle,
        int statementCount,
        int ontologyStatementCount,
        int shapeStatementCount,
        int selectedFieldCount,
        List<JsonNode> operations,
        List<DraftConflict> conflicts,
        List<SuggestedMapping> suggestedMappings
    ) {}

    public record SolutionSummary(
        String id,
        String ontologyProjectId,
        String name,
        String summary,
        String businessGoal,
        String category,
        String targetUsers,
        String ownerActorId,
        String status,
        int capabilityQuestionCount,
        int resourceCount,
        int mappingCount,
        int passedTestCount,
        Instant updatedAt
    ) {}

    public record SolutionWorkspace(
        Solution solution,
        List<CapabilityQuestion> capabilityQuestions,
        List<SolutionResource> resources,
        List<SemanticMapping> mappings,
        List<CapabilityTest> tests
    ) {}
}
