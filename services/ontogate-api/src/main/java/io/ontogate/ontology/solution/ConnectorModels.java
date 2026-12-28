// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ConnectorModels {
    private ConnectorModels() {}

    public record ConnectorConfiguration(
        String id,
        String solutionId,
        String resourceId,
        String connectorKind,
        String username,
        String credentialAlias,
        String catalogName,
        String schemaName,
        int queryTimeoutSeconds,
        int rowLimit,
        boolean secretConfigured,
        String createdBy,
        Instant createdAt,
        Instant updatedAt
    ) {}

    public record DatabaseInspection(
        String title,
        String version,
        List<SolutionModels.DiscoveredOperation> operations,
        List<SolutionModels.DiscoveredField> fields
    ) {}

    public record QueryParameterDefinition(String name, String type, boolean required, String defaultValue) {}

    public record MaskingRule(String column, String strategy, List<String> unmaskedRoles) {
        public MaskingRule(String column, String strategy) {
            this(column, strategy, List.of());
        }
    }

    public record QueryTemplate(
        String id,
        String revisionId,
        int revisionNumber,
        String solutionId,
        String resourceId,
        String name,
        String description,
        String statementTemplate,
        List<QueryParameterDefinition> parameters,
        List<MaskingRule> maskingRules,
        List<String> allowedRoles,
        int hourlyQuotaPerActor,
        String status,
        String createdBy,
        Instant createdAt,
        Instant updatedAt,
        String submittedBy,
        Instant submittedAt,
        String reviewedBy,
        Instant reviewedAt,
        String decisionReason,
        String publishedBy,
        Instant publishedAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = QueryOutputProjectionValidator.StrictDeserializer.class)
        QueryOutputModels.OutputProjection outputProjection,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String executionMode
    ) {
        public QueryTemplate(
            String id, String revisionId, int revisionNumber, String solutionId, String resourceId, String name,
            String description, String statementTemplate, List<QueryParameterDefinition> parameters,
            List<MaskingRule> maskingRules, List<String> allowedRoles, int hourlyQuotaPerActor, String status,
            String createdBy, Instant createdAt, Instant updatedAt, String submittedBy, Instant submittedAt,
            String reviewedBy, Instant reviewedAt, String decisionReason, String publishedBy, Instant publishedAt,
            QueryOutputModels.OutputProjection outputProjection
        ) {
            this(id,revisionId,revisionNumber,solutionId,resourceId,name,description,statementTemplate,parameters,
                maskingRules,allowedRoles,hourlyQuotaPerActor,status,createdBy,createdAt,updatedAt,submittedBy,submittedAt,
                reviewedBy,reviewedAt,decisionReason,publishedBy,publishedAt,outputProjection,null);
        }

        public QueryTemplate(
            String id, String revisionId, int revisionNumber, String solutionId, String resourceId, String name,
            String description, String statementTemplate, List<QueryParameterDefinition> parameters,
            List<MaskingRule> maskingRules, List<String> allowedRoles, int hourlyQuotaPerActor, String status,
            String createdBy, Instant createdAt, Instant updatedAt, String submittedBy, Instant submittedAt,
            String reviewedBy, Instant reviewedAt, String decisionReason, String publishedBy, Instant publishedAt
        ) {
            this(id, revisionId, revisionNumber, solutionId, resourceId, name, description, statementTemplate,
                parameters, maskingRules, allowedRoles, hourlyQuotaPerActor, status, createdBy, createdAt, updatedAt,
                submittedBy, submittedAt, reviewedBy, reviewedAt, decisionReason, publishedBy, publishedAt, null);
        }
    }

    public record ToolParameter(String type, boolean required, String defaultValue) {}

    public record ToolDescriptor(
        String name,
        String title,
        String description,
        String templateId,
        String revisionId,
        int revisionNumber,
        String resourceId,
        String invocationPath,
        Map<String, ToolParameter> parameters,
        List<MaskingRule> outputPolicies,
        List<String> allowedRoles,
        int hourlyQuotaPerActor
    ) {}

    public record ToolUsage(
        String actorId,
        int hourlyLimit,
        int used,
        int remaining,
        Instant resetsAt
    ) {}

    public record TemplateRevisionDiff(
        String templateId,
        String fromRevisionId,
        int fromRevisionNumber,
        String toRevisionId,
        int toRevisionNumber,
        boolean statementChanged,
        List<String> parametersAdded,
        List<String> parametersRemoved,
        List<String> parametersChanged,
        List<String> maskingRulesAdded,
        List<String> maskingRulesRemoved,
        List<String> maskingRulesChanged,
        boolean accessPolicyChanged,
        boolean quotaChanged
    ) {}

    public record QueryColumn(String name, String jdbcType, boolean nullable, boolean masked) {}

    public record QueryResult(
        String runId,
        String solutionId,
        String resourceId,
        String templateId,
        String templateRevisionId,
        String statementSha256,
        List<QueryColumn> columns,
        List<Map<String, Object>> rows,
        int rowCount,
        boolean truncated,
        long durationMs,
        String status,
        ToolUsage usage,
        Instant executedAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        QueryOutputModels.TypedOutput typedOutput
    ) {
        public QueryResult(String runId,String solutionId,String resourceId,String templateId,String templateRevisionId,
            String statementSha256,List<QueryColumn> columns,List<Map<String,Object>> rows,int rowCount,boolean truncated,
            long durationMs,String status,ToolUsage usage,Instant executedAt) {
            this(runId,solutionId,resourceId,templateId,templateRevisionId,statementSha256,columns,rows,rowCount,
                truncated,durationMs,status,usage,executedAt,null);
        }
    }

    public record QueryRunSummary(
        String id,
        String solutionId,
        String resourceId,
        String templateId,
        String templateRevisionId,
        String statementSha256,
        String parameterSha256,
        int columnCount,
        int rowCount,
        boolean truncated,
        long durationMs,
        String status,
        String executedBy,
        Instant executedAt
    ) {}

    public record SourceReadResult(
        List<Map<String, Object>> rows,
        boolean truncated,
        long durationMs
    ) {}
}
