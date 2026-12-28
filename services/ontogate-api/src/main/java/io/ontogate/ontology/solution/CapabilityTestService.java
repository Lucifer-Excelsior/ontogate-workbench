// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.SolutionModels.AssertionResult;
import static io.ontogate.ontology.solution.SolutionModels.CapabilityTest;
import static io.ontogate.ontology.solution.SolutionModels.CapabilityTestRun;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;

@Service
public class CapabilityTestService {
    private final JdbcTemplate jdbc;
    private final SolutionService solutions;
    private final DatabaseConnectorService databaseConnectors;
    private final ObjectMapper objectMapper;
    private final org.springframework.transaction.support.TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public CapabilityTestService(
        JdbcTemplate jdbc,
        SolutionService solutions,
        DatabaseConnectorService databaseConnectors,
        ObjectMapper objectMapper,
        org.springframework.transaction.PlatformTransactionManager transactionManager
    ) {
        this.jdbc = jdbc;
        this.solutions = solutions;
        this.databaseConnectors = databaseConnectors;
        this.objectMapper = objectMapper;
        this.txTemplate = transactionManager == null ? null : new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    public CapabilityTestService(
        JdbcTemplate jdbc,
        SolutionService solutions,
        DatabaseConnectorService databaseConnectors,
        ObjectMapper objectMapper
    ) {
        this(jdbc, solutions, databaseConnectors, objectMapper, null);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public CapabilityTest run(String testId, Actor actor) {
        CapabilityTest test = solutions.requiredTest(testId, actor);
        solutions.writableSolution(test.solutionId(), actor);
        return "TOOL".equals(test.testMode()) ? runTool(test, actor) : inTx(() -> runQueryFixture(test, actor));
    }

    public List<CapabilityTestRun> list(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(runSelect() + "WHERE solution_id = ? ORDER BY executed_at DESC, id", this::mapRun, solutionId);
    }

    public List<CapabilityTestRun> listForTest(String testId, Actor actor) {
        CapabilityTest test = solutions.requiredTest(testId, actor);
        return jdbc.query(runSelect() + "WHERE test_id = ? ORDER BY executed_at DESC, id", this::mapRun, test.id());
    }

    private CapabilityTest runQueryFixture(CapabilityTest test, Actor actor) {
        List<AssertionResult> assertions = new ArrayList<>();
        int mappingCount = solutions.mappingCount(test.solutionId(), test.resourceId());
        assertions.add(new AssertionResult("semantic-mapping", mappingCount > 0, mappingCount + " semantic mappings available"));
        boolean outputMatches = test.mockOutput().toLowerCase(Locale.ROOT).contains(test.expectedOutput().toLowerCase(Locale.ROOT));
        assertions.add(new AssertionResult("expected-output", outputMatches, outputMatches ? "Expected text matched" : "Expected text was not found"));
        String status = assertions.stream().allMatch(AssertionResult::passed) ? "PASSED" : "FAILED";
        Instant executedAt = Instant.now();
        String resultHash = fingerprint(test.mockOutput());
        CapabilityTestRun run = persistRun(
            test, status, null, null, null, resultHash, 0, null, null, List.of(), assertions, actor, executedAt
        );
        return solutions.completeTest(test.id(), status, test.mockOutput(), run.id(), run.executedAt(), actor);
    }

    private CapabilityTest runTool(CapabilityTest test, Actor actor) {
        var tool = databaseConnectors.toolCatalog(test.solutionId(), actor).stream()
            .filter(candidate -> candidate.name().equals(test.toolName()))
            .findFirst()
            .orElseThrow(() -> new AccessDeniedException(403, "Configured tool is not published or unavailable to the current actor"));
        if (!tool.resourceId().equals(test.resourceId())) {
            throw new AccessDeniedException(422, "Configured tool does not belong to the capability test resource");
        }

        var result = databaseConnectors.executeTemplateRevision(tool.revisionId(), test.toolArguments(), actor);
        var queryRun = databaseConnectors.queryRun(result.runId(), actor);
        List<String> columns = result.columns().stream().map(ConnectorModels.QueryColumn::name).toList();
        List<String> maskedColumns = result.columns().stream().filter(ConnectorModels.QueryColumn::masked).map(ConnectorModels.QueryColumn::name).toList();
        List<AssertionResult> assertions = evaluate(test, result.rowCount(), columns, maskedColumns);
        String status = assertions.stream().allMatch(AssertionResult::passed) ? "PASSED" : "FAILED";
        String resultHash = fingerprint(json(result.rows()));
        Instant executedAt = result.executedAt();
        return inTx(() -> {
            CapabilityTestRun run = persistRun(
                test, status, tool.revisionId(), result.runId(), queryRun.parameterSha256(), resultHash, result.rowCount(),
                result.usage() == null ? null : result.usage().used(), result.usage() == null ? null : result.usage().remaining(),
                maskedColumns, assertions, actor, executedAt
            );

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("queryRunId", result.runId());
            summary.put("templateRevisionId", tool.revisionId());
            summary.put("rowCount", result.rowCount());
            summary.put("columns", columns);
            summary.put("maskedColumns", maskedColumns);
            summary.put("resultSha256", resultHash);
            summary.put("assertionsPassed", assertions.stream().filter(AssertionResult::passed).count());
            summary.put("assertionsTotal", assertions.size());
            return solutions.completeTest(test.id(), status, json(summary), run.id(), run.executedAt(), actor);
        });
    }

    private List<AssertionResult> evaluate(CapabilityTest test, int rowCount, List<String> columns, List<String> maskedColumns) {
        var expected = test.assertions();
        List<AssertionResult> results = new ArrayList<>();
        int minimum = expected.minimumRowCount() == null ? 0 : expected.minimumRowCount();
        results.add(new AssertionResult("minimum-row-count", rowCount >= minimum, rowCount + " >= " + minimum));
        if (expected.maximumRowCount() != null) {
            results.add(new AssertionResult("maximum-row-count", rowCount <= expected.maximumRowCount(), rowCount + " <= " + expected.maximumRowCount()));
        }
        Set<String> actualColumns = lower(columns);
        for (String required : expected.requiredColumns()) {
            boolean passed = actualColumns.contains(required.toLowerCase(Locale.ROOT));
            results.add(new AssertionResult("required-column:" + required, passed, passed ? "Column returned" : "Column missing"));
        }
        Set<String> actualMasked = lower(maskedColumns);
        for (String required : expected.maskedColumns()) {
            boolean passed = actualMasked.contains(required.toLowerCase(Locale.ROOT));
            results.add(new AssertionResult("masked-column:" + required, passed, passed ? "Column masked" : "Column was not masked"));
        }
        return List.copyOf(results);
    }

    private CapabilityTestRun persistRun(
        CapabilityTest test,
        String status,
        String templateRevisionId,
        String queryRunId,
        String parameterSha256,
        String resultSha256,
        int rowCount,
        Integer quotaUsed,
        Integer quotaRemaining,
        List<String> maskedColumns,
        List<AssertionResult> assertions,
        Actor actor,
        Instant executedAt
    ) {
        Instant canonicalExecutedAt = executedAt.truncatedTo(ChronoUnit.MICROS);
        String id = "urn:capability-test-run:" + UUID.randomUUID();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("testId", test.id());
        evidence.put("solutionId", test.solutionId());
        evidence.put("resourceId", test.resourceId());
        evidence.put("testMode", test.testMode());
        evidence.put("status", status);
        evidence.put("toolName", emptyToNull(test.toolName()));
        evidence.put("templateRevisionId", templateRevisionId);
        evidence.put("queryRunId", queryRunId);
        evidence.put("parameterSha256", parameterSha256);
        evidence.put("resultSha256", resultSha256);
        evidence.put("rowCount", rowCount);
        evidence.put("quotaUsed", quotaUsed);
        evidence.put("quotaRemaining", quotaRemaining);
        evidence.put("maskedColumns", maskedColumns);
        evidence.put("assertions", assertions);
        evidence.put("executedBy", actor.id());
        evidence.put("executedAt", canonicalExecutedAt);
        String evidenceSha256 = fingerprint(json(evidence));
        CapabilityTestRun run = new CapabilityTestRun(
            id, test.id(), test.solutionId(), test.resourceId(), test.testMode(), status, emptyToNull(test.toolName()),
            templateRevisionId, queryRunId, parameterSha256, resultSha256, evidenceSha256, rowCount, quotaUsed, quotaRemaining,
            List.copyOf(maskedColumns), List.copyOf(assertions), actor.id(), canonicalExecutedAt
        );
        jdbc.update(
            "INSERT INTO capability_test_runs (id, test_id, solution_id, resource_id, test_mode, status, tool_name, template_revision_id, query_run_id, parameter_sha256, result_sha256, evidence_sha256, row_count, quota_used, quota_remaining, masked_columns_json, assertion_results_json, executed_by, executed_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            run.id(), run.testId(), run.solutionId(), run.resourceId(), run.testMode(), run.status(), run.toolName(), run.templateRevisionId(),
            run.queryRunId(), run.parameterSha256(), run.resultSha256(), run.evidenceSha256(), run.rowCount(), run.quotaUsed(), run.quotaRemaining(),
            json(run.maskedColumns()), json(run.assertionResults()), run.executedBy(), offset(run.executedAt())
        );
        return run;
    }

    private CapabilityTestRun mapRun(ResultSet result, int row) throws SQLException {
        return new CapabilityTestRun(
            result.getString("id"), result.getString("test_id"), result.getString("solution_id"), result.getString("resource_id"),
            result.getString("test_mode"), result.getString("status"), result.getString("tool_name"), result.getString("template_revision_id"),
            result.getString("query_run_id"), result.getString("parameter_sha256"), result.getString("result_sha256"), result.getString("evidence_sha256"),
            result.getInt("row_count"), nullableInteger(result, "quota_used"), nullableInteger(result, "quota_remaining"),
            readJson(result.getString("masked_columns_json"), new TypeReference<List<String>>() {}),
            readJson(result.getString("assertion_results_json"), new TypeReference<List<AssertionResult>>() {}),
            result.getString("executed_by"), result.getObject("executed_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private static String runSelect() {
        return "SELECT id, test_id, solution_id, resource_id, test_mode, status, tool_name, template_revision_id, query_run_id, parameter_sha256, result_sha256, evidence_sha256, " +
            "row_count, quota_used, quota_remaining, masked_columns_json, assertion_results_json, executed_by, executed_at FROM capability_test_runs ";
    }

    private static Set<String> lower(List<String> values) {
        Set<String> result = new LinkedHashSet<>();
        values.forEach(value -> result.add(value.toLowerCase(Locale.ROOT)));
        return result;
    }

    private static Integer nullableInteger(ResultSet result, String column) throws SQLException {
        int value = result.getInt(column);
        return result.wasNull() ? null : value;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to serialize capability evidence", error);
        }
    }

    private <T> T readJson(String value, TypeReference<T> type) {
        try {
            return objectMapper.readValue(value, type);
        } catch (Exception error) {
            throw new IllegalStateException("Invalid capability evidence JSON", error);
        }
    }

    private static String fingerprint(String value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static java.time.OffsetDateTime offset(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }
}
