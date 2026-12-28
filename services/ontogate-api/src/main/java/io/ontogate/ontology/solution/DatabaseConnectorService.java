// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.ConnectorModels.ConnectorConfiguration;
import static io.ontogate.ontology.solution.ConnectorModels.DatabaseInspection;
import static io.ontogate.ontology.solution.ConnectorModels.QueryColumn;
import static io.ontogate.ontology.solution.ConnectorModels.QueryParameterDefinition;
import static io.ontogate.ontology.solution.ConnectorModels.QueryResult;
import static io.ontogate.ontology.solution.ConnectorModels.QueryRunSummary;
import static io.ontogate.ontology.solution.ConnectorModels.QueryTemplate;
import static io.ontogate.ontology.solution.ConnectorModels.SourceReadResult;
import static io.ontogate.ontology.solution.ConnectorModels.MaskingRule;
import static io.ontogate.ontology.solution.ConnectorModels.ToolDescriptor;
import static io.ontogate.ontology.solution.ConnectorModels.ToolParameter;
import static io.ontogate.ontology.solution.ConnectorModels.ToolUsage;
import static io.ontogate.ontology.solution.ConnectorModels.TemplateRevisionDiff;
import static io.ontogate.ontology.solution.SolutionModels.DiscoveredField;
import static io.ontogate.ontology.solution.SolutionModels.DiscoveredOperation;
import static io.ontogate.ontology.solution.SolutionModels.Solution;
import static io.ontogate.ontology.solution.SolutionModels.SolutionResource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.connector.ConnectorRegistryService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.SqlMaskingFirewall.CompiledSql;

@Service
public class DatabaseConnectorService {
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseConnectorService.class);
    private static final Pattern ALIAS = Pattern.compile("[A-Z][A-Z0-9_]{2,63}");
    private static final Pattern PARAMETER_NAME = SqlMaskingFirewall.PARAMETER_NAME;
    private static final Set<String> PARAMETER_TYPES = Set.of("STRING", "INTEGER", "DECIMAL", "BOOLEAN", "DATE", "DATETIME");
    private static final Set<String> MASKING_STRATEGIES = Set.of("REDACT", "PARTIAL", "HASH");
    private static final Set<String> PROJECT_ROLES = Set.of("OWNER", "MODELER", "REVIEWER", "PUBLISHER", "OPERATOR", "VIEWER");
    private static final List<String> DEFAULT_TOOL_ROLES = List.of("OWNER", "MODELER", "REVIEWER", "PUBLISHER", "OPERATOR", "VIEWER");
    // Enterprise schemas regularly exceed 100 tables. Keep discovery bounded,
    // but do not silently hide ordinary business tables after IAM metadata is added.
    private static final int MAXIMUM_TABLES = 250;
    private static final int MAXIMUM_FIELDS = 5_000;

    private final JdbcTemplate jdbc;
    private final SolutionService solutions;
    private final AuditService audit;
    private final ConnectorSecretResolver secretResolver;
    private final ObjectMapper objectMapper;
    private final ProjectAccessService access;
    private final ConnectorRegistryService connectorRegistry;
    private final io.ontogate.ontology.datasource.DataSourceService sources;
    private final TransactionTemplate txTemplate;
    private final boolean allowEmbedded;
    private final boolean allowPrivateNetwork;
    private final String deploymentMode;

    @org.springframework.beans.factory.annotation.Autowired
    public DatabaseConnectorService(
        JdbcTemplate jdbc,
        SolutionService solutions,
        AuditService audit,
        ConnectorSecretResolver secretResolver,
        ObjectMapper objectMapper,
        ProjectAccessService access,
        ConnectorRegistryService connectorRegistry,
        io.ontogate.ontology.datasource.DataSourceService sources,
        PlatformTransactionManager transactionManager,
        @Value("${ontology.platform.connectors.allow-embedded:false}") boolean allowEmbedded,
        @Value("${ontology.platform.connectors.allow-private-network:false}") boolean allowPrivateNetwork,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode
    ) {
        this.jdbc = jdbc;
        this.solutions = solutions;
        this.audit = audit;
        this.secretResolver = secretResolver;
        this.objectMapper = objectMapper;
        this.access = access;
        this.connectorRegistry = connectorRegistry;
        this.sources = sources;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.allowEmbedded = allowEmbedded;
        this.allowPrivateNetwork = allowPrivateNetwork;
        this.deploymentMode = deploymentMode;
    }

    public DatabaseConnectorService(
        JdbcTemplate jdbc,
        SolutionService solutions,
        AuditService audit,
        ConnectorSecretResolver secretResolver,
        ObjectMapper objectMapper,
        ProjectAccessService access,
        ConnectorRegistryService connectorRegistry,
        io.ontogate.ontology.datasource.DataSourceService sources,
        boolean allowEmbedded,
        boolean allowPrivateNetwork,
        String deploymentMode
    ) {
        this(jdbc, solutions, audit, secretResolver, objectMapper, access, connectorRegistry, sources, null, allowEmbedded, allowPrivateNetwork, deploymentMode);
    }

    public DatabaseConnectorService(
        JdbcTemplate jdbc,
        SolutionService solutions,
        AuditService audit,
        ConnectorSecretResolver secretResolver,
        ObjectMapper objectMapper,
        ProjectAccessService access,
        ConnectorRegistryService connectorRegistry,
        io.ontogate.ontology.datasource.DataSourceService sources,
        boolean allowEmbedded
    ) {
        this(jdbc, solutions, audit, secretResolver, objectMapper, access, connectorRegistry, sources, null, allowEmbedded, false, "LOCAL");
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public ConnectorConfiguration configure(
        String solutionId,
        String resourceId,
        String connectorKind,
        String username,
        String credentialAlias,
        String catalogName,
        String schemaName,
        int queryTimeoutSeconds,
        int rowLimit,
        Actor actor
    ) {
        SolutionResource resource = solutions.writableResource(solutionId, resourceId, actor);
        require("DATABASE".equals(resource.resourceType()), "Connector configuration requires a DATABASE resource");
        require("READ_ONLY".equals(resource.connectionMode()), "Database connectors must use READ_ONLY mode");
        String verifiedEndpoint = resource.endpoint();
        String kind = normalizeKind(connectorKind, verifiedEndpoint);
        require(!text(username).isBlank(), "Database username is required");
        require(queryTimeoutSeconds >= 1 && queryTimeoutSeconds <= 30, "Query timeout must be between 1 and 30 seconds");
        require(rowLimit >= 1 && rowLimit <= 500, "Row limit must be between 1 and 500");

        return inTx(() -> {
            jdbc.queryForList("SELECT id FROM solution_resources WHERE id = ? FOR UPDATE", String.class, resourceId);
            SolutionResource locked = solutions.writableResource(solutionId, resourceId, actor);
            require("DATABASE".equals(locked.resourceType()), "Connector configuration requires a DATABASE resource");
            require("READ_ONLY".equals(locked.connectionMode()), "Database connectors must use READ_ONLY mode");
            require(java.util.Objects.equals(verifiedEndpoint, locked.endpoint()), 409,
                "Resource endpoint changed concurrently; retry connector configuration");
            String alias = io.ontogate.ontology.connector.CredentialAliasPolicy.requireAuthorized(jdbc, credentialAlias, actor, deploymentMode);
            if (!"H2".equals(kind)) connectorRegistry.validateProfile(kind, "DATABASE", "NONE", alias);
            require(ALIAS.matcher(alias).matches(), "Credential alias must contain 3-64 uppercase letters, digits or underscores");

            Instant now = Instant.now();
            ConnectorConfiguration existing = findByResource(resourceId);
            String id = existing == null ? "urn:connector-config:" + UUID.randomUUID() : existing.id();
            if (existing == null) {
                jdbc.update(
                    "INSERT INTO resource_connector_configs (id, solution_id, resource_id, connector_kind, username, credential_alias, catalog_name, schema_name, " +
                    "query_timeout_seconds, row_limit, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, solutionId, resourceId, kind, text(username), alias, text(catalogName), text(schemaName), queryTimeoutSeconds, rowLimit,
                    actor.id(), offset(now), offset(now)
                );
            } else {
                jdbc.update(
                    "UPDATE resource_connector_configs SET connector_kind = ?, username = ?, credential_alias = ?, catalog_name = ?, schema_name = ?, " +
                    "query_timeout_seconds = ?, row_limit = ?, updated_at = ? WHERE resource_id = ?",
                    kind, text(username), alias, text(catalogName), text(schemaName), queryTimeoutSeconds, rowLimit, offset(now), resourceId
                );
            }
            Solution solution = solutions.memberSolution(solutionId, actor);
            audit.record(
                solution.ontologyProjectId(), "solution.connector.configured", actor.id(), resourceId, null,
                "Configured " + kind + " connector; credential alias configured"
            );
            return requiredConfiguration(solutionId, resourceId, actor);
        });
    }

    public List<ConnectorConfiguration> list(String solutionId, Actor actor) {
        Solution solution = solutions.memberSolution(solutionId, actor);
        Set<ProjectRole> roles = access.roles(solution.ontologyProjectId(), actor.id());
        boolean privileged = roles.contains(ProjectRole.OWNER) || roles.contains(ProjectRole.MODELER) || roles.contains(ProjectRole.OPERATOR);
        return jdbc.query(
            "SELECT id, solution_id, resource_id, connector_kind, username, credential_alias, catalog_name, schema_name, query_timeout_seconds, " +
            "row_limit, created_by, created_at, updated_at FROM resource_connector_configs WHERE solution_id = ? ORDER BY created_at, id",
            (rs, row) -> mapConfiguration(rs, row, actor.tenantId(), actor.organizationId()),
            solutionId
        ).stream().map(cfg -> privileged ? cfg : redactConfiguration(cfg)).toList();
    }

    private static ConnectorConfiguration redactConfiguration(ConnectorConfiguration cfg) {
        return new ConnectorConfiguration(
            cfg.id(), cfg.solutionId(), cfg.resourceId(), cfg.connectorKind(),
            "", null, cfg.catalogName(), cfg.schemaName(),
            cfg.queryTimeoutSeconds(), cfg.rowLimit(), false, cfg.createdBy(),
            cfg.createdAt(), cfg.updatedAt()
        );
    }

    public ConnectorConfiguration requiredConfiguration(String solutionId, String resourceId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        ConnectorConfiguration configuration = findByResource(resourceId, actor.tenantId(), actor.organizationId());
        if (configuration == null || !configuration.solutionId().equals(solutionId)) {
            throw new SolutionNotFoundException("connector configuration for resource " + resourceId);
        }
        return configuration;
    }

    public DatabaseInspection inspect(String solutionId, SolutionResource resource, Actor actor) {
        ConnectorConfiguration configuration = requiredConfiguration(solutionId, resource.id(), actor);
        try (Connection connection = open(resource, configuration, actor)) {
            DatabaseMetaData metadata = connection.getMetaData();
            List<DiscoveredOperation> operations = new ArrayList<>();
            List<DiscoveredField> allFields = new ArrayList<>();
            String catalog = configuration.catalogName().isBlank() ? null : configuration.catalogName();
            String schema = configuration.schemaName().isBlank() ? null : configuration.schemaName();
            try (ResultSet tables = metadata.getTables(catalog, schema, "%", new String[] {"TABLE", "VIEW"})) {
                while (tables.next() && operations.size() < MAXIMUM_TABLES && allFields.size() < MAXIMUM_FIELDS) {
                    String tableCatalog = value(tables, "TABLE_CAT");
                    String tableSchema = value(tables, "TABLE_SCHEM");
                    String tableName = tables.getString("TABLE_NAME");
                    if (isSystemSchema(tableSchema)) continue;
                    List<DiscoveredField> fields = new ArrayList<>();
                    try (ResultSet columns = metadata.getColumns(tableCatalog, tableSchema, tableName, "%")) {
                        while (columns.next() && allFields.size() < MAXIMUM_FIELDS) {
                            String column = columns.getString("COLUMN_NAME");
                            String selector = "db://" + path(tableSchema) + "/" + path(tableName) + "/" + path(column);
                            DiscoveredField field = new DiscoveredField(
                                selector, column, sqlType(columns.getInt("DATA_TYPE")), columns.getInt("NULLABLE") == DatabaseMetaData.columnNoNulls
                            );
                            fields.add(field);
                            allFields.add(field);
                        }
                    }
                    String qualified = tableSchema == null || tableSchema.isBlank() ? tableName : tableSchema + "." + tableName;
                    operations.add(new DiscoveredOperation("SELECT", qualified, "select-" + localName(qualified), "Read-only table or view", fields));
                }
            }
            return new DatabaseInspection(
                metadata.getDatabaseProductName() + (catalog == null ? "" : " · " + catalog),
                metadata.getDatabaseProductVersion(), operations, allFields
            );
        } catch (SQLException error) {
            throw databaseError("Unable to inspect database metadata", error);
        }
    }

    /**
     * Internal materialization read path. The table name must come from an
     * immutable discovery snapshot; identifiers are quoted and the connection
     * remains read-only. Returned rows are ephemeral and are never persisted by
     * this connector service.
     */
    public SourceReadResult readTable(
        String solutionId,
        SolutionResource resource,
        String discoveredTable,
        int requestedRowLimit,
        Actor actor
    ) {
        require("DATABASE".equals(resource.resourceType()) && "READ_ONLY".equals(resource.connectionMode()),
            "Materialization requires a READ_ONLY DATABASE resource");
        ConnectorConfiguration configuration = requiredConfiguration(solutionId, resource.id(), actor);
        int limit = Math.max(1, Math.min(Math.min(requestedRowLimit, configuration.rowLimit()), 500));
        long started = System.nanoTime();
        try (Connection connection = open(resource, configuration, actor)) {
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            String quote = connection.getMetaData().getIdentifierQuoteString();
            if (quote == null || quote.isBlank()) quote = "\"";
            String table = quoteQualifiedIdentifier(discoveredTable, quote);
            try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + table)) {
                statement.setQueryTimeout(configuration.queryTimeoutSeconds());
                statement.setMaxRows(limit + 1);
                statement.setFetchSize(Math.min(limit + 1, 100));
                try (ResultSet result = statement.executeQuery()) {
                    ResultSetMetaData metadata = result.getMetaData();
                    List<String> labels = SqlMaskingFirewall.uniqueLabels(metadata);
                    List<Map<String, Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (result.next()) {
                        if (rows.size() >= limit) { truncated = true; break; }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int index = 1; index <= metadata.getColumnCount(); index++) {
                            row.put(labels.get(index - 1), safeValue(result.getObject(index), metadata.getColumnType(index)));
                        }
                        rows.add(row);
                    }
                    connection.rollback();
                    return new SourceReadResult(List.copyOf(rows), truncated, (System.nanoTime() - started) / 1_000_000);
                }
            }
        } catch (SQLException error) {
            throw databaseError("Unable to read discovered table for materialization", error);
        }
    }

    public SourceReadResult readTablePage(
        String solutionId,
        SolutionResource resource,
        String discoveredTable,
        List<String> identityColumns,
        String watermarkColumn,
        String watermarkExclusive,
        int requestedOffset,
        int requestedPageSize,
        int executionTimeoutSeconds,
        Actor actor
    ) {
        require("DATABASE".equals(resource.resourceType()) && "READ_ONLY".equals(resource.connectionMode()),
            "Materialization requires a READ_ONLY DATABASE resource");
        ConnectorConfiguration configuration = requiredConfiguration(solutionId, resource.id(), actor);
        int pageSize = Math.max(1, Math.min(Math.min(requestedPageSize, configuration.rowLimit()), 500));
        int pageOffset = Math.max(0, requestedOffset);
        long started = System.nanoTime();
        try (Connection connection = open(resource, configuration, actor)) {
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            String quote = connection.getMetaData().getIdentifierQuoteString();
            if (quote == null || quote.isBlank()) quote = "\"";
            final String quoteMark = quote;
            String table = quoteQualifiedIdentifier(discoveredTable, quote);
            String watermark = text(watermarkColumn);
            String where = "";
            if (!text(watermarkExclusive).isBlank()) {
                String typeName = columnTypeName(connection, table, watermark);
                require(typeName.matches("[A-Za-z0-9_ (),]+"), "Watermark column type is not supported for incremental reads");
                where = " WHERE " + quoteSimpleIdentifier(watermark, quote) + " > CAST(? AS " + typeName + ")";
            }
            List<String> orderColumns = new ArrayList<>();
            if (!watermark.isBlank()) orderColumns.add(watermark);
            for (String identity : identityColumns == null ? List.<String>of() : identityColumns) if (!orderColumns.contains(identity)) orderColumns.add(identity);
            require(!orderColumns.isEmpty(), "At least one stable ordering column is required");
            String order = orderColumns.stream().map(column -> quoteSimpleIdentifier(column, quoteMark)).collect(java.util.stream.Collectors.joining(", "));
            try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + table + where + " ORDER BY " + order)) {
                if (!where.isBlank()) statement.setString(1, watermarkExclusive);
                statement.setQueryTimeout(Math.min(configuration.queryTimeoutSeconds(), Math.max(5, executionTimeoutSeconds)));
                statement.setMaxRows(pageOffset + pageSize + 1);
                statement.setFetchSize(Math.min(pageSize + 1, 100));
                try (ResultSet result = statement.executeQuery()) {
                    ResultSetMetaData metadata = result.getMetaData();
                    List<String> labels = SqlMaskingFirewall.uniqueLabels(metadata);
                    List<Map<String, Object>> rows = new ArrayList<>();
                    int seen = 0;
                    boolean truncated = false;
                    while (result.next()) {
                        if (seen++ < pageOffset) continue;
                        if (rows.size() >= pageSize) { truncated = true; break; }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int index = 1; index <= metadata.getColumnCount(); index++) {
                            row.put(labels.get(index - 1), safeValue(result.getObject(index), metadata.getColumnType(index)));
                        }
                        rows.add(row);
                    }
                    connection.rollback();
                    return new SourceReadResult(List.copyOf(rows), truncated, (System.nanoTime() - started) / 1_000_000);
                }
            }
        } catch (SQLException error) {
            throw databaseError("Unable to read incremental materialization page", error);
        }
    }

    private static String columnTypeName(Connection connection, String table, String column) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + table + " WHERE 1=0"); ResultSet result = statement.executeQuery()) {
            ResultSetMetaData metadata = result.getMetaData();
            for (int index=1; index<=metadata.getColumnCount(); index++) {
                if (metadata.getColumnLabel(index).equalsIgnoreCase(column) || metadata.getColumnName(index).equalsIgnoreCase(column)) return metadata.getColumnTypeName(index);
            }
        }
        throw new AccessDeniedException(422, "Watermark column is not present in the discovered table");
    }

    public List<MaskingRule> activeMaskingRulesForResource(String resourceId) {
        if (resourceId == null || resourceId.isBlank()) {
            return List.of();
        }
        List<String> payloads = new ArrayList<>();
        payloads.addAll(jdbc.queryForList(
            "SELECT masking_rules_json FROM connector_query_templates WHERE resource_id = ? AND status = 'ACTIVE'",
            String.class,
            resourceId
        ));
        payloads.addAll(jdbc.queryForList(
            "SELECT r.masking_rules_json FROM connector_query_template_revisions r " +
            "JOIN connector_query_templates t ON t.id = r.template_id " +
            "WHERE t.resource_id = ? AND r.status IN ('DRAFT', 'PENDING_REVIEW', 'APPROVED', 'PUBLISHED')",
            String.class,
            resourceId
        ));
        Map<String, String> columnNames = new LinkedHashMap<>();
        Map<String, String> strategies = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> unmaskedRolesByCol = new LinkedHashMap<>();
        for (String payload : payloads) {
            if (payload == null || payload.isBlank()) continue;
            for (MaskingRule rule : readMasks(payload)) {
                String col = text(rule.column());
                if (col.isBlank()) continue;
                String colLower = col.toLowerCase(Locale.ROOT);
                String strategy = text(rule.strategy()).toUpperCase(Locale.ROOT);
                LinkedHashSet<String> roles = new LinkedHashSet<>();
                if (rule.unmaskedRoles() != null) {
                    for (String role : rule.unmaskedRoles()) {
                        String normalizedRole = text(role).toUpperCase(Locale.ROOT);
                        if (!normalizedRole.isBlank()) roles.add(normalizedRole);
                    }
                }
                if (!strategies.containsKey(colLower)) {
                    columnNames.put(colLower, col);
                    strategies.put(colLower, strategy);
                    unmaskedRolesByCol.put(colLower, roles);
                } else {
                    if (SqlMaskingFirewall.strategyRank(strategy) > SqlMaskingFirewall.strategyRankOf(strategies, colLower)) {
                        strategies.put(colLower, strategy);
                    }
                    unmaskedRolesByCol.get(colLower).retainAll(roles);
                }
            }
        }
        List<MaskingRule> merged = new ArrayList<>(strategies.size());
        for (String colLower : strategies.keySet()) {
            merged.add(new MaskingRule(
                columnNames.get(colLower),
                strategies.get(colLower),
                List.copyOf(unmaskedRolesByCol.get(colLower))
            ));
        }
        return List.copyOf(merged);
    }

    public QueryResult query(String solutionId, String resourceId, String sql, Actor actor) {
        SolutionResource resource = solutions.writableResource(solutionId, resourceId, actor);
        require("DATABASE".equals(resource.resourceType()) && "READ_ONLY".equals(resource.connectionMode()), "Query execution requires a READ_ONLY DATABASE resource");
        ConnectorConfiguration configuration = requiredConfiguration(solutionId, resourceId, actor);
        String normalized = validateSql(sql);
        Solution solution = solutions.memberSolution(solutionId, actor);
        Set<String> actorRoles = access.roles(solution.ontologyProjectId(), actor.id()).stream()
            .map(ProjectRole::name)
            .collect(java.util.stream.Collectors.toSet());
        List<MaskingRule> activeRules = activeMaskingRulesForResource(resourceId);
        return execute(resource, configuration, null, normalized, new CompiledSql(normalized, List.of()), Map.of(), activeRules, actorRoles, null, actor);
    }

    @Transactional
    public QueryTemplate configureTemplate(
        String solutionId, String resourceId, String name, String description, String statementTemplate,
        List<QueryParameterDefinition> parameters, List<MaskingRule> maskingRules, List<String> allowedRoles,
        int hourlyQuotaPerActor, Actor actor
    ) {
        return configureTemplate(solutionId, resourceId, name, description, statementTemplate, parameters,
            maskingRules, allowedRoles, hourlyQuotaPerActor, null, actor);
    }

    @Transactional
    public QueryTemplate configureTemplate(
        String solutionId, String resourceId, String name, String description, String statementTemplate,
        List<QueryParameterDefinition> parameters, List<MaskingRule> maskingRules, List<String> allowedRoles,
        int hourlyQuotaPerActor, QueryOutputModels.OutputProjection outputProjection, Actor actor
    ) {
        SolutionResource resource = solutions.writableResource(solutionId, resourceId, actor);
        require("DATABASE".equals(resource.resourceType()) && "READ_ONLY".equals(resource.connectionMode()), "Query templates require a READ_ONLY DATABASE resource");
        requiredConfiguration(solutionId, resourceId, actor);
        var draft=normalizeDraft(name,description,statementTemplate,parameters,maskingRules,allowedRoles,
            hourlyQuotaPerActor,outputProjection);
        rejectSystemParameter(draft.parameters());
        return storeDraft(solutionId,resourceId,draft,actor);
    }

    private record TemplateDraft(String name,String description,String statement,
        List<QueryParameterDefinition> parameters,List<MaskingRule> masks,List<String> roles,int quota,
        QueryOutputModels.OutputProjection projection) {}

    private TemplateDraft normalizeDraft(String name,String description,String statementTemplate,
        List<QueryParameterDefinition> parameters,List<MaskingRule> maskingRules,List<String> allowedRoles,
        int hourlyQuotaPerActor,QueryOutputModels.OutputProjection outputProjection) {
        String normalizedName = text(name);
        require(!normalizedName.isBlank() && normalizedName.length() <= 160, "Template name is required and must not exceed 160 characters");
        String normalizedStatement = validateSql(statementTemplate);
        CompiledSql compiled = SqlMaskingFirewall.compileParameters(normalizedStatement);
        List<QueryParameterDefinition> normalizedParameters = normalizeParameters(parameters);
        validateParameterContract(compiled.parameterNames(), normalizedParameters);
        List<MaskingRule> normalizedMasks = normalizeMasks(maskingRules);
        if (!normalizedMasks.isEmpty()) {
            SqlMaskingFirewall.verifySqlProjectionMaskSafety(
                compiled.sql(),
                List.of(),
                SqlMaskingFirewall.allActiveMasksMap(normalizedMasks),
                SqlMaskingFirewall.allMaskingRulesMap(normalizedMasks)
            );
        }
        QueryOutputModels.OutputProjection normalizedProjection = QueryOutputProjectionValidator.normalize(
            outputProjection, QueryOutputProjectionValidator.SourceKind.DATABASE, normalizedMasks);
        List<String> normalizedRoles = normalizeAllowedRoles(allowedRoles);
        int normalizedQuota = hourlyQuotaPerActor == 0 ? 100 : hourlyQuotaPerActor;
        require(normalizedQuota >= 1 && normalizedQuota <= 10_000, "Hourly quota must be between 1 and 10,000 calls per actor");

        return new TemplateDraft(normalizedName,text(description),normalizedStatement,normalizedParameters,
            normalizedMasks,normalizedRoles,normalizedQuota,normalizedProjection);
    }

    private static void rejectSystemParameter(List<QueryParameterDefinition> parameters) {
        if(parameters.stream().anyMatch(p->"runtimeAuthorization".equalsIgnoreCase(p.name())))
            throw new AccessDeniedException(409,"SOURCE_AUTHORIZATION_REQUIRED");
    }

    private static AccessDeniedException definitionChanged() {
        return new AccessDeniedException(409,"SOURCE_AUTHORITY_DEFINITION_CHANGED");
    }

    private QueryTemplate storeDraft(String solutionId,String resourceId,TemplateDraft draft,Actor actor) {
        String normalizedName=draft.name(),normalizedStatement=draft.statement(),description=draft.description();
        var normalizedParameters=draft.parameters();
        var normalizedMasks=draft.masks();
        var normalizedRoles=draft.roles();
        var normalizedQuota=draft.quota();
        var normalizedProjection=draft.projection();
        String existingId = findTemplateIdByResourceAndName(resourceId, normalizedName);
        Instant now = Instant.now();
        String id = existingId == null ? "urn:query-template:" + UUID.randomUUID() : existingId;
        if (existingId == null) {
            jdbc.update(
                "INSERT INTO connector_query_templates (id, solution_id, resource_id, name, description, statement_template, parameter_definitions_json, " +
                "masking_rules_json, status, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, solutionId, resourceId, normalizedName, text(description), normalizedStatement, json(normalizedParameters), json(normalizedMasks),
                "ACTIVE", actor.id(), offset(now), offset(now)
            );
        } else {
            jdbc.update(
                "UPDATE connector_query_templates SET description = ?, statement_template = ?, parameter_definitions_json = ?, masking_rules_json = ?, " +
                "status = ?, updated_at = ? WHERE id = ?",
                text(description), normalizedStatement, json(normalizedParameters), json(normalizedMasks), "ACTIVE", offset(now), id
            );
        }
        Integer previous = jdbc.queryForObject(
            "SELECT COALESCE(MAX(revision_number), 0) FROM connector_query_template_revisions WHERE template_id = ?",
            Integer.class,
            id
        );
        int revisionNumber = (previous == null ? 0 : previous) + 1;
        String revisionId = id + ":revision:" + revisionNumber;
        jdbc.update(
            "INSERT INTO connector_query_template_revisions (id, template_id, revision_number, statement_template, parameter_definitions_json, masking_rules_json, " +
            "allowed_roles_json, hourly_quota_per_actor, statement_sha256, status, created_by, created_at, output_projection_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            revisionId, id, revisionNumber, normalizedStatement, json(normalizedParameters), json(normalizedMasks),
            json(normalizedRoles), normalizedQuota, fingerprint(normalizedStatement), "DRAFT", actor.id(), offset(now),
            normalizedProjection == null ? null : json(normalizedProjection)
        );
        Solution solution = solutions.memberSolution(solutionId, actor);
        audit.record(
            solution.ontologyProjectId(), "solution.connector.query-template-version-created", actor.id(), revisionId, null,
            "Created immutable query template revision " + normalizedName + " v" + revisionNumber + " with " + normalizedParameters.size() +
            " parameters, " + normalizedMasks.size() + " masking rules, roles " + normalizedRoles + " and hourly quota " + normalizedQuota
        );
        return requiredRevision(revisionId, actor);
    }

    public List<QueryTemplate> queryTemplates(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(
            templateSelect() + " WHERE t.solution_id = ? AND r.revision_number = COALESCE(" +
            "(SELECT MAX(p.revision_number) FROM connector_query_template_revisions p WHERE p.template_id = t.id AND p.status = 'PUBLISHED'), " +
            "(SELECT MAX(a.revision_number) FROM connector_query_template_revisions a WHERE a.template_id = t.id)) ORDER BY t.created_at, t.id",
            this::mapTemplate,
            solutionId
        );
    }

    public List<QueryTemplate> queryTemplateRevisions(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(
            templateSelect() + " WHERE t.solution_id = ? ORDER BY t.created_at, t.id, r.revision_number DESC",
            this::mapTemplate,
            solutionId
        );
    }

    public TemplateRevisionDiff templateRevisionDiff(String revisionId, String againstRevisionId, Actor actor) {
        QueryTemplate target = requiredRevision(revisionId, actor);
        QueryTemplate source;
        if (text(againstRevisionId).isBlank()) {
            require(target.revisionNumber() > 1, "The first query template revision has no previous revision to compare");
            source = jdbc.query(
                templateSelect() + " WHERE t.id = ? AND r.revision_number = ?",
                this::mapTemplate,
                target.id(), target.revisionNumber() - 1
            ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("previous query template revision"));
        } else {
            source = requiredRevision(againstRevisionId, actor);
        }
        require(source.id().equals(target.id()), "Query template revisions can only be compared within the same logical template");
        Map<String, QueryParameterDefinition> beforeParameters = parameterMap(source.parameters());
        Map<String, QueryParameterDefinition> afterParameters = parameterMap(target.parameters());
        Map<String, MaskingRule> beforeMasks = maskingRuleMap(source.maskingRules());
        Map<String, MaskingRule> afterMasks = maskingRuleMap(target.maskingRules());
        return new TemplateRevisionDiff(
            target.id(), source.revisionId(), source.revisionNumber(), target.revisionId(), target.revisionNumber(),
            !source.statementTemplate().equals(target.statementTemplate()),
            addedKeys(beforeParameters, afterParameters), removedKeys(beforeParameters, afterParameters), changedKeys(beforeParameters, afterParameters),
            addedKeys(beforeMasks, afterMasks), removedKeys(beforeMasks, afterMasks), changedKeys(beforeMasks, afterMasks),
            !source.allowedRoles().equals(target.allowedRoles()), source.hourlyQuotaPerActor() != target.hourlyQuotaPerActor()
        );
    }

    @Transactional
    public QueryTemplate submitTemplateRevision(String revisionId, Actor actor) {
        QueryTemplate revision = requiredRevision(revisionId, actor);
        Solution solution = solutions.memberSolution(revision.solutionId(), actor);
        access.requireRole(solution.ontologyProjectId(), actor, ProjectRole.MODELER);
        RuntimeTemplateExecutionMode.requireLegacyDatabase(jdbc,revisionId);
        require("DRAFT".equals(revision.status()), "Only DRAFT query template revisions can be submitted for review");
        Instant now = Instant.now();
        jdbc.update(
            "UPDATE connector_query_template_revisions SET status = 'PENDING_REVIEW', submitted_by = ?, submitted_at = ? WHERE id = ? AND status = 'DRAFT' AND execution_mode = 'LEGACY'",
            actor.id(), offset(now), revisionId
        );
        audit.record(solution.ontologyProjectId(), "solution.connector.query-template-review-submitted", actor.id(), revisionId, null,
            "Submitted query template " + revision.name() + " v" + revision.revisionNumber() + " for independent review");
        return requiredRevision(revisionId, actor);
    }

    @Transactional
    public QueryTemplate decideTemplateRevision(String revisionId, String decision, String reason, Actor actor) {
        QueryTemplate revision = requiredRevision(revisionId, actor);
        Solution solution = solutions.memberSolution(revision.solutionId(), actor);
        access.requireRole(solution.ontologyProjectId(), actor, ProjectRole.REVIEWER);
        RuntimeTemplateExecutionMode.requireLegacyDatabase(jdbc,revisionId);
        require("PENDING_REVIEW".equals(revision.status()), "Only PENDING_REVIEW query template revisions can be decided");
        if (actor.id().equals(revision.createdBy()) || actor.id().equals(revision.submittedBy())) {
            String tier = "STANDARD";
            try {
                tier = jdbc.query(
                    "SELECT governance_tier FROM projects WHERE id = ?",
                    rs -> rs.next() ? rs.getString(1) : "STANDARD",
                    solution.ontologyProjectId()
                );
            } catch (org.springframework.dao.DataAccessException ignored) {
                // Fail closed to STANDARD two-person separation if projects table is absent in isolated unit fixtures.
            }
            require("PRACTICE".equalsIgnoreCase(tier), "Query template authors or submitters cannot review their own revision");
        }
        String normalizedDecision = text(decision).toUpperCase(Locale.ROOT);
        require(Set.of("APPROVE", "REJECT").contains(normalizedDecision), "Decision must be APPROVE or REJECT");
        String status = "APPROVE".equals(normalizedDecision) ? "APPROVED" : "REJECTED";
        Instant now = Instant.now();
        jdbc.update(
            "UPDATE connector_query_template_revisions SET status = ?, reviewed_by = ?, reviewed_at = ?, decision_reason = ? WHERE id = ? AND status = 'PENDING_REVIEW' AND execution_mode = 'LEGACY'",
            status, actor.id(), offset(now), text(reason), revisionId
        );
        audit.record(solution.ontologyProjectId(), "solution.connector.query-template-review-" + status.toLowerCase(Locale.ROOT), actor.id(), revisionId, null,
            "Query template " + revision.name() + " v" + revision.revisionNumber() + " review " + status.toLowerCase(Locale.ROOT));
        return requiredRevision(revisionId, actor);
    }

    @Transactional
    public QueryTemplate publishTemplateRevision(String revisionId, Actor actor) {
        QueryTemplate revision = requiredRevision(revisionId, actor);
        Solution solution = solutions.memberSolution(revision.solutionId(), actor);
        access.requireRole(solution.ontologyProjectId(), actor, ProjectRole.PUBLISHER);
        RuntimeTemplateExecutionMode.requireLegacyDatabase(jdbc,revisionId);
        require("APPROVED".equals(revision.status()), "Only APPROVED query template revisions can be published");
        lockTemplate(revision.id());
        if(jdbc.queryForList("""
            SELECT id FROM connector_query_template_revisions
             WHERE template_id=? AND status='PUBLISHED' AND execution_mode='RUNTIME_AUTHORIZED_V2'
            """,String.class,revision.id()).size()!=0)throw definitionChanged();
        Instant now = Instant.now();
        jdbc.update("UPDATE connector_query_template_revisions SET status = 'SUPERSEDED' WHERE template_id = ? AND status = 'PUBLISHED' AND execution_mode = 'LEGACY'", revision.id());
        int published=jdbc.update(
            "UPDATE connector_query_template_revisions SET status = 'PUBLISHED', published_by = ?, published_at = ? WHERE id = ? AND status = 'APPROVED' AND execution_mode = 'LEGACY'",
            actor.id(), offset(now), revisionId
        );
        if(published!=1)throw definitionChanged();
        audit.record(solution.ontologyProjectId(), "solution.connector.query-template-published", actor.id(), revisionId, null,
            "Published query template " + revision.name() + " v" + revision.revisionNumber());
        return requiredRevision(revisionId, actor);
    }

    private void lockTemplate(String templateId) {
        if(jdbc.queryForList("SELECT id FROM connector_query_templates WHERE id=? FOR UPDATE",String.class,templateId)
            .size()!=1)throw definitionChanged();
    }

    public QueryResult executeTemplate(String templateId, Map<String, Object> suppliedParameters, Actor actor) {
        QueryTemplate template = requiredPublishedTemplate(templateId, actor);
        return executeTemplateRevision(template, suppliedParameters, actor);
    }

    public QueryResult executeTemplateRevision(String revisionId, Map<String, Object> suppliedParameters, Actor actor) {
        QueryTemplate template = requiredRevision(revisionId, actor);
        require("PUBLISHED".equals(template.status()), "Only PUBLISHED query template revisions can be executed");
        return executeTemplateRevision(template, suppliedParameters, actor);
    }

    /** Snapshot contains no raw credentials in its externally returned fingerprint. */
    public String frozenExecutionSha256(String revisionId,Map<String,Object> parameters,Actor actor) {
        return frozenSnapshot(requiredRevision(revisionId,actor),parameters,actor).sha256();
    }

    public QueryResult executeFrozenRevision(String revisionId,Map<String,Object> parameters,String expectedSha256,Actor actor,Runnable beforeSend) {
        record ClaimedFrozen(FrozenSnapshot snapshot, ToolUsage usage) {}
        ClaimedFrozen claimed = inTx(() -> {
            jdbc.queryForList("SELECT id FROM connector_query_template_revisions WHERE id=? FOR UPDATE",revisionId);
            QueryTemplate template=requiredRevision(revisionId,actor);
            jdbc.queryForList("SELECT id FROM resource_connector_configs WHERE resource_id=? FOR UPDATE",template.resourceId());
            FrozenSnapshot snap=frozenSnapshot(requiredRevision(revisionId,actor),parameters,actor);
            if(!snap.sha256().equals(expectedSha256))throw new AccessDeniedException(409,"DATABASE_FROZEN_EXECUTION_CHANGED");
            ToolUsage reserved=reserveUsage(snap.template(),actor);
            return new ClaimedFrozen(snap, reserved);
        });
        FrozenSnapshot snapshot = claimed.snapshot();
        ToolUsage usage = claimed.usage();
        beforeSend.run();
        CompiledSql compiled=SqlMaskingFirewall.compileParameters(validateSql(snapshot.template().statementTemplate()));
        Map<String,Object> resolved=resolveParameters(snapshot.template().parameters(),parameters);
        Instant attemptedAt=Instant.now();long started=System.nanoTime();
        try {
            return execute(snapshot.resource(),snapshot.configuration(),snapshot.template(),snapshot.template().statementTemplate(),compiled,resolved,snapshot.template().maskingRules(),snapshot.roles(),usage,actor);
        } catch(AccessDeniedException failed) {
            if(failed.status()!=422)throw failed;
            String run="urn:connector-query-run:"+UUID.randomUUID();long duration=Math.max(1,(System.nanoTime()-started)/1_000_000);
            inTx(() -> {
                jdbc.update("INSERT INTO connector_query_runs (id,solution_id,resource_id,template_id,template_revision_id,statement_sha256,parameter_sha256,column_count,row_count,truncated,duration_ms,status,executed_by,executed_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    run,snapshot.template().solutionId(),snapshot.resource().id(),snapshot.template().id(),revisionId,fingerprint(snapshot.template().statementTemplate()),fingerprint(canonicalParameters(resolved)),0,0,false,duration,"FAILED",actor.id(),offset(attemptedAt));
                audit.record(solutions.memberSolution(snapshot.template().solutionId(),actor).ontologyProjectId(),"solution.connector.query-failed",actor.id(),run,null,"Controlled read failed; executionSnapshotSha256="+expectedSha256);
                return null;
            });
            return new QueryResult(run,snapshot.template().solutionId(),snapshot.resource().id(),snapshot.template().id(),revisionId,fingerprint(snapshot.template().statementTemplate()),List.of(),List.of(),0,false,duration,"FAILED",usage,attemptedAt);
        }
    }
    private FrozenSnapshot frozenSnapshot(QueryTemplate template,Map<String,Object> parameters,Actor actor) {
        RuntimeTemplateExecutionMode.requireLegacyDatabase(jdbc,template.revisionId());
        rejectSystemParameter(template.parameters());
        require("PUBLISHED".equals(template.status()) && template.reviewedBy()!=null
            && !template.createdBy().equals(template.reviewedBy())
            && !java.util.Objects.equals(template.submittedBy(), template.reviewedBy()),409,"DATABASE_TEMPLATE_NOT_CURRENTLY_APPROVED");
        SolutionResource resource=solutions.memberResource(template.solutionId(),template.resourceId(),actor);
        require("DATABASE".equals(resource.resourceType()) && "READ_ONLY".equals(resource.connectionMode()),409,"DATABASE_TARGET_NOT_READ_ONLY");
        require(resource.dataSourceId()!=null,422,"DATABASE_SOURCE_MEMBERSHIP_REQUIRED");
        var source=sources.get(resource.dataSourceId(),actor);
        require("ACTIVE".equals(source.status()) && "READ_ONLY".equals(source.connectionMode()) && resource.endpoint().equals(source.endpoint()),409,"DATABASE_SOURCE_TARGET_CHANGED");
        ConnectorConfiguration configuration=requiredConfiguration(template.solutionId(),template.resourceId(),actor);
        Solution solution=solutions.memberSolution(template.solutionId(),actor);
        Set<String> roles=access.roles(solution.ontologyProjectId(),actor.id()).stream().map(ProjectRole::name).collect(java.util.stream.Collectors.toSet());
        require(template.allowedRoles().stream().anyMatch(roles::contains),403,"Actor roles are not allowed to execute this published tool");
        var resolved=resolveParameters(template.parameters(),parameters);
        String sha=fingerprint(json(List.of(resource,configuration,template,source.status(),source.updatedAt(),new java.util.TreeMap<>(resolved))));
        return new FrozenSnapshot(resource,configuration,template,roles,sha);
    }
    private record FrozenSnapshot(SolutionResource resource,ConnectorConfiguration configuration,QueryTemplate template,Set<String> roles,String sha256){}

    private QueryResult executeTemplateRevision(QueryTemplate template, Map<String, Object> suppliedParameters, Actor actor) {
        RuntimeTemplateExecutionMode.requireLegacyDatabase(jdbc,template.revisionId());
        rejectSystemParameter(template.parameters());
        SolutionResource resource = solutions.memberResource(template.solutionId(), template.resourceId(), actor);
        ConnectorConfiguration configuration = requiredConfiguration(template.solutionId(), template.resourceId(), actor);
        Solution solution = solutions.memberSolution(template.solutionId(), actor);
        Set<String> actorRoles = access.roles(solution.ontologyProjectId(), actor.id()).stream().map(ProjectRole::name).collect(java.util.stream.Collectors.toSet());
        require(template.allowedRoles().stream().anyMatch(actorRoles::contains), 403, "Actor roles are not allowed to execute this published tool");
        CompiledSql compiled = SqlMaskingFirewall.compileParameters(validateSql(template.statementTemplate()));
        Map<String, Object> resolved = resolveParameters(template.parameters(), suppliedParameters);
        ToolUsage usage = inTx(() -> reserveUsage(template, actor));
        return execute(resource, configuration, template, template.statementTemplate(), compiled, resolved, template.maskingRules(), actorRoles, usage, actor);
    }

    public List<ToolDescriptor> toolCatalog(String solutionId, Actor actor) {
        Solution solution = solutions.memberSolution(solutionId, actor);
        Set<String> actorRoles = access.roles(solution.ontologyProjectId(), actor.id()).stream().map(ProjectRole::name).collect(java.util.stream.Collectors.toSet());
        return publishedToolCatalog(solutionId, actor).stream()
            .filter(tool -> tool.allowedRoles().stream().anyMatch(actorRoles::contains))
            .toList();
    }

    public List<ToolDescriptor> publishedToolCatalog(String solutionId, Actor actor) {
        return queryTemplates(solutionId, actor).stream().filter(template -> "PUBLISHED".equals(template.status())).map(this::toolDescriptor).toList();
    }

    private ToolDescriptor toolDescriptor(QueryTemplate template) {
        Map<String, ToolParameter> parameters = new LinkedHashMap<>();
        template.parameters().forEach(parameter -> parameters.put(
            parameter.name(), new ToolParameter(parameter.type(), parameter.required(), parameter.defaultValue())
        ));
        boolean sourceAuthorized="RUNTIME_AUTHORIZED_V2".equals(template.executionMode());
        String description=sourceAuthorized?template.description()+" [Source authorization required; legacy invocation disabled]":template.description();
        String invocation=sourceAuthorized?"":"/api/v1/query-template-revisions/"+template.revisionId()+"/runs";
        return new ToolDescriptor(
            toolName(template), template.name(), description, template.id(), template.revisionId(), template.revisionNumber(),
            template.resourceId(), invocation, parameters, template.maskingRules(),
            template.allowedRoles(), template.hourlyQuotaPerActor()
        );
    }

    private QueryResult execute(
        SolutionResource resource,
        ConnectorConfiguration configuration,
        QueryTemplate template,
        String statementForHash,
        CompiledSql compiled,
        Map<String, Object> parameters,
        List<MaskingRule> maskingRules,
        Set<String> actorRoles,
        ToolUsage usage,
        Actor actor
    ) {
        String statementHash = fingerprint(statementForHash);
        String parameterHash = parameters.isEmpty() ? null : fingerprint(canonicalParameters(parameters));
        Instant executedAt = Instant.now();
        long started = System.nanoTime();
        List<QueryColumn> columns;
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean truncated = false;
        Map<String, String> masks = SqlMaskingFirewall.maskingMap(maskingRules, actorRoles);
        Map<String, MaskingRule> fullRules = SqlMaskingFirewall.allMaskingRulesMap(maskingRules);
        if (!masks.isEmpty()) {
            SqlMaskingFirewall.verifySqlProjectionMaskSafety(compiled.sql(), List.of(), masks, fullRules);
        }
        try (Connection connection = open(resource, configuration, actor)) {
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            if (!masks.isEmpty()) {
                SqlMaskingFirewall.verifyQualifiedRelationAttributesExist(connection, compiled.sql(), configuration.schemaName(), masks);
            }
            try (PreparedStatement statement = connection.prepareStatement(compiled.sql())) {
                statement.setQueryTimeout(configuration.queryTimeoutSeconds());
                statement.setMaxRows(configuration.rowLimit() + 1);
                statement.setFetchSize(Math.min(configuration.rowLimit() + 1, 100));
                bind(statement, compiled.parameterNames(), parameters, template == null ? List.of() : template.parameters());
                try (ResultSet result = statement.executeQuery()) {
                    ResultSetMetaData metadata = result.getMetaData();
                    List<String> labels = SqlMaskingFirewall.uniqueLabels(metadata);
                    List<String> baseColumns = SqlMaskingFirewall.baseColumnNames(metadata);
                    SqlMaskingFirewall.verifyNoUnmaskedColumnAliases(labels, baseColumns, masks);
                    SqlMaskingFirewall.verifyNoDerivedCompositeMaskBypass(metadata, labels, baseColumns, masks);
                    SqlMaskingFirewall.verifySqlProjectionMaskSafety(compiled.sql(), labels, masks, fullRules);
                    columns = SqlMaskingFirewall.columns(metadata, labels, baseColumns, masks);
                    if (template != null) {
                        Set<String> returnedColumns = new HashSet<>();
                        for (int index = 0; index < labels.size(); index++) {
                            returnedColumns.add(labels.get(index).toLowerCase(Locale.ROOT));
                            String baseCol = baseColumns.get(index);
                            if (!baseCol.isBlank()) returnedColumns.add(baseCol.toLowerCase(Locale.ROOT));
                        }
                        Set<String> missingMasks = new LinkedHashSet<>();
                        maskingRules.forEach(rule -> missingMasks.add(rule.column().toLowerCase(Locale.ROOT)));
                        missingMasks.removeAll(returnedColumns);
                        require(missingMasks.isEmpty(), "Masking rules reference columns not returned by the query: " + missingMasks);
                    }
                    while (result.next()) {
                        if (rows.size() >= configuration.rowLimit()) { truncated = true; break; }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int index = 1; index <= metadata.getColumnCount(); index++) {
                            String label = labels.get(index - 1);
                            String baseCol = baseColumns.get(index - 1);
                            Object value = safeValue(result.getObject(index), metadata.getColumnType(index));
                            row.put(label, SqlMaskingFirewall.mask(value, SqlMaskingFirewall.effectiveMaskStrategy(masks, label, baseCol)));
                        }
                        rows.add(row);
                    }
                    connection.rollback();
                }
            }
        } catch (SQLException error) {
            throw databaseError("Read-only query failed", error, !masks.isEmpty());
        }
        long durationMs = (System.nanoTime() - started) / 1_000_000;
        String runId = "urn:connector-query-run:" + UUID.randomUUID();
        boolean finalTruncated = truncated;
        inTx(() -> {
            jdbc.update(
                "INSERT INTO connector_query_runs (id, solution_id, resource_id, template_id, template_revision_id, statement_sha256, parameter_sha256, column_count, row_count, truncated, duration_ms, status, executed_by, executed_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                runId, configuration.solutionId(), resource.id(), template == null ? null : template.id(), template == null ? null : template.revisionId(), statementHash, parameterHash,
                columns.size(), rows.size(), finalTruncated, durationMs, "SUCCEEDED", actor.id(), offset(executedAt)
            );
            Solution solution = solutions.memberSolution(configuration.solutionId(), actor);
            audit.record(
                solution.ontologyProjectId(), "solution.connector.query-executed", actor.id(), runId, null,
                "Executed " + (template == null ? "read-only query " + statementHash.substring(0, 19) : "published query template " + template.name() + " v" + template.revisionNumber()) +
                " returning " + rows.size() + " rows"
            );
            return null;
        });
        return new QueryResult(
            runId, configuration.solutionId(), resource.id(), template == null ? null : template.id(), template == null ? null : template.revisionId(), statementHash,
            columns, rows, rows.size(), truncated, durationMs, "SUCCEEDED", usage, executedAt
        );
    }

    public List<QueryRunSummary> queryRuns(String solutionId, String resourceId, Actor actor) {
        requiredConfiguration(solutionId, resourceId, actor);
        return jdbc.query(
            "SELECT id, solution_id, resource_id, template_id, template_revision_id, statement_sha256, parameter_sha256, column_count, row_count, truncated, duration_ms, status, executed_by, executed_at " +
            "FROM connector_query_runs WHERE solution_id = ? AND resource_id = ? AND authorization_receipt_json IS NULL ORDER BY executed_at DESC, id",
            (result, row) -> new QueryRunSummary(
                result.getString("id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("template_id"), result.getString("template_revision_id"),
                result.getString("statement_sha256"), result.getString("parameter_sha256"),
                result.getInt("column_count"), result.getInt("row_count"), result.getBoolean("truncated"), result.getLong("duration_ms"),
                result.getString("status"), result.getString("executed_by"), result.getObject("executed_at", java.time.OffsetDateTime.class).toInstant()
            ),
            solutionId, resourceId
        );
    }

    public QueryRunSummary queryRun(String runId, Actor actor) {
        QueryRunSummary run = jdbc.query(
            "SELECT id, solution_id, resource_id, template_id, template_revision_id, statement_sha256, parameter_sha256, column_count, row_count, truncated, duration_ms, status, executed_by, executed_at " +
            "FROM connector_query_runs WHERE id = ? AND authorization_receipt_json IS NULL",
            (result, row) -> new QueryRunSummary(
                result.getString("id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("template_id"), result.getString("template_revision_id"),
                result.getString("statement_sha256"), result.getString("parameter_sha256"), result.getInt("column_count"), result.getInt("row_count"),
                result.getBoolean("truncated"), result.getLong("duration_ms"), result.getString("status"), result.getString("executed_by"),
                result.getObject("executed_at", java.time.OffsetDateTime.class).toInstant()
            ),
            runId
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("query run " + runId));
        solutions.memberSolution(run.solutionId(), actor);
        return run;
    }

    private QueryTemplate requiredRevision(String revisionId, Actor actor) {
        QueryTemplate template = jdbc.query(
            templateSelect() + " WHERE r.id = ?",
            this::mapTemplate,
            revisionId
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("query template revision " + revisionId));
        solutions.memberSolution(template.solutionId(), actor);
        return template;
    }

    private QueryTemplate requiredPublishedTemplate(String templateId, Actor actor) {
        QueryTemplate template = jdbc.query(
            templateSelect() + " WHERE t.id = ? AND r.status = 'PUBLISHED' ORDER BY r.revision_number DESC FETCH FIRST 1 ROW ONLY",
            this::mapTemplate,
            templateId
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("published query template " + templateId));
        solutions.memberSolution(template.solutionId(), actor);
        return template;
    }

    private String findTemplateIdByResourceAndName(String resourceId, String name) {
        return jdbc.query(
            "SELECT id FROM connector_query_templates WHERE resource_id = ? AND name = ?",
            (result, row) -> result.getString("id"),
            resourceId, name
        ).stream().findFirst().orElse(null);
    }

    private static String templateSelect() {
        return "SELECT t.id, r.id AS revision_id, r.revision_number, t.solution_id, t.resource_id, t.name, t.description, " +
            "r.statement_template, r.parameter_definitions_json, r.masking_rules_json, r.allowed_roles_json, r.hourly_quota_per_actor, r.status, r.created_by, r.created_at, t.updated_at, " +
            "r.submitted_by, r.submitted_at, r.reviewed_by, r.reviewed_at, r.decision_reason, r.published_by, r.published_at, r.output_projection_json, r.execution_mode " +
            "FROM connector_query_templates t JOIN connector_query_template_revisions r ON r.template_id = t.id";
    }

    private QueryTemplate mapTemplate(ResultSet result, int row) throws SQLException {
        List<MaskingRule> masks = readMasks(result.getString("masking_rules_json"));
        return new QueryTemplate(
            result.getString("id"), result.getString("revision_id"), result.getInt("revision_number"), result.getString("solution_id"),
            result.getString("resource_id"), result.getString("name"), result.getString("description"), result.getString("statement_template"),
            readJson(result.getString("parameter_definitions_json"), new TypeReference<List<QueryParameterDefinition>>() {}), masks,
            readJson(result.getString("allowed_roles_json"), new TypeReference<List<String>>() {}), result.getInt("hourly_quota_per_actor"),
            result.getString("status"), result.getString("created_by"), instant(result, "created_at"), instant(result, "updated_at"),
            result.getString("submitted_by"), instant(result, "submitted_at"), result.getString("reviewed_by"), instant(result, "reviewed_at"),
            result.getString("decision_reason"), result.getString("published_by"), instant(result, "published_at"),
            QueryOutputProjectionValidator.read(result.getString("output_projection_json"), QueryOutputProjectionValidator.SourceKind.DATABASE, masks),
            "LEGACY".equals(result.getString("execution_mode"))?null:result.getString("execution_mode")
        );
    }

    private static Instant instant(ResultSet result, String column) throws SQLException {
        OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static String toolName(QueryTemplate template) {
        return "database_query_" + fingerprint(template.id()).substring(7, 19);
    }

    private List<QueryParameterDefinition> normalizeParameters(List<QueryParameterDefinition> parameters) {
        List<QueryParameterDefinition> normalized = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (QueryParameterDefinition parameter : parameters == null ? List.<QueryParameterDefinition>of() : parameters) {
            String name = text(parameter.name());
            String type = text(parameter.type()).toUpperCase(Locale.ROOT);
            require(PARAMETER_NAME.matcher(name).matches(), "Parameter names must start with a letter and contain at most 64 letters, digits or underscores");
            require(names.add(name), "Duplicate query parameter: " + name);
            require(PARAMETER_TYPES.contains(type), "Unsupported parameter type: " + type);
            normalized.add(new QueryParameterDefinition(name, type, parameter.required(), text(parameter.defaultValue())));
        }
        return List.copyOf(normalized);
    }

    private List<MaskingRule> normalizeMasks(List<MaskingRule> maskingRules) {
        List<MaskingRule> normalized = new ArrayList<>();
        Set<String> columns = new HashSet<>();
        for (MaskingRule rule : maskingRules == null ? List.<MaskingRule>of() : maskingRules) {
            String column = text(rule.column());
            String strategy = text(rule.strategy()).toUpperCase(Locale.ROOT);
            require(!column.isBlank() && column.length() <= 128, "Masking rule column is required and must not exceed 128 characters");
            require(columns.add(column.toLowerCase(Locale.ROOT)), "Duplicate masking rule for column: " + column);
            require(MASKING_STRATEGIES.contains(strategy), "Unsupported masking strategy: " + strategy);
            List<String> unmaskedRoles = normalizeRoleSubset(rule.unmaskedRoles());
            normalized.add(new MaskingRule(column, strategy, unmaskedRoles));
        }
        return List.copyOf(normalized);
    }

    private static List<String> normalizeAllowedRoles(List<String> roles) {
        if (roles == null) return DEFAULT_TOOL_ROLES;
        require(!roles.isEmpty(), "At least one project role must be allowed to execute the tool");
        return normalizeRoleSubset(roles);
    }

    private static List<String> normalizeRoleSubset(List<String> roles) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String role : roles == null ? List.<String>of() : roles) {
            String value = text(role).toUpperCase(Locale.ROOT);
            require(PROJECT_ROLES.contains(value), "Unsupported project role: " + value);
            normalized.add(value);
        }
        return List.copyOf(normalized);
    }

    private static void validateParameterContract(List<String> placeholders, List<QueryParameterDefinition> definitions) {
        Set<String> expected = new LinkedHashSet<>(placeholders);
        Set<String> declared = new LinkedHashSet<>();
        definitions.forEach(parameter -> declared.add(parameter.name()));
        require(expected.equals(declared), "SQL placeholders and parameter definitions must match exactly; placeholders=" + expected + ", definitions=" + declared);
    }

    private static Map<String, Object> resolveParameters(List<QueryParameterDefinition> definitions, Map<String, Object> supplied) {
        Map<String, Object> input = supplied == null ? Map.of() : supplied;
        Set<String> allowed = new HashSet<>();
        definitions.forEach(item -> allowed.add(item.name()));
        Set<String> extras = new LinkedHashSet<>(input.keySet());
        extras.removeAll(allowed);
        require(extras.isEmpty(), "Unknown query parameters: " + extras);
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (QueryParameterDefinition definition : definitions) {
            Object value = input.get(definition.name());
            if (value == null && !definition.defaultValue().isBlank()) value = definition.defaultValue();
            require(value != null || !definition.required(), "Required query parameter is missing: " + definition.name());
            resolved.put(definition.name(), coerce(value, definition.type(), definition.name()));
        }
        return resolved;
    }

    private static Object coerce(Object value, String type, String name) {
        if (value == null) return null;
        try {
            return switch (type) {
                case "STRING" -> value.toString();
                case "INTEGER" -> value instanceof Number number ? number.longValue() : Long.valueOf(value.toString());
                case "DECIMAL" -> value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString());
                case "BOOLEAN" -> {
                    String normalized = value.toString().toLowerCase(Locale.ROOT);
                    require(Set.of("true", "false").contains(normalized), "Boolean parameter must be true or false: " + name);
                    yield Boolean.valueOf(normalized);
                }
                case "DATE" -> LocalDate.parse(value.toString());
                case "DATETIME" -> OffsetDateTime.parse(value.toString());
                default -> throw new IllegalArgumentException("Unsupported parameter type");
            };
        } catch (RuntimeException error) {
            if (error instanceof AccessDeniedException denied) throw denied;
            throw new AccessDeniedException(422, "Invalid " + type + " value for query parameter: " + name);
        }
    }

    private static void bind(
        PreparedStatement statement,
        List<String> orderedNames,
        Map<String, Object> values,
        List<QueryParameterDefinition> definitions
    ) throws SQLException {
        Map<String, QueryParameterDefinition> byName = new LinkedHashMap<>();
        definitions.forEach(item -> byName.put(item.name(), item));
        for (int index = 0; index < orderedNames.size(); index++) {
            String name = orderedNames.get(index);
            Object value = values.get(name);
            if (value == null) statement.setNull(index + 1, jdbcType(byName.get(name).type()));
            else statement.setObject(index + 1, value);
        }
    }

    private static int jdbcType(String type) {
        return switch (type) {
            case "INTEGER" -> Types.BIGINT;
            case "DECIMAL" -> Types.DECIMAL;
            case "BOOLEAN" -> Types.BOOLEAN;
            case "DATE" -> Types.DATE;
            case "DATETIME" -> Types.TIMESTAMP_WITH_TIMEZONE;
            default -> Types.VARCHAR;
        };
    }

    private ToolUsage reserveUsage(QueryTemplate template, Actor actor) {
        Instant bucket = Instant.now().truncatedTo(ChronoUnit.HOURS);
        jdbc.queryForObject(
            "SELECT id FROM connector_query_template_revisions WHERE id = ? FOR UPDATE",
            String.class, template.revisionId()
        );
        jdbc.update(
            "INSERT INTO connector_query_tool_usage (template_revision_id, actor_id, bucket_started_at, invocation_count) " +
            "SELECT ?, ?, ?, 0 WHERE NOT EXISTS (SELECT 1 FROM connector_query_tool_usage WHERE template_revision_id = ? AND actor_id = ? AND bucket_started_at = ?)",
            template.revisionId(), actor.id(), offset(bucket), template.revisionId(), actor.id(), offset(bucket)
        );
        int updated = jdbc.update(
            "UPDATE connector_query_tool_usage SET invocation_count = invocation_count + 1 " +
            "WHERE template_revision_id = ? AND actor_id = ? AND bucket_started_at = ? AND invocation_count < ?",
            template.revisionId(), actor.id(), offset(bucket), template.hourlyQuotaPerActor()
        );
        require(updated == 1, 429, "Hourly tool quota exceeded; retry after " + bucket.plus(1, ChronoUnit.HOURS));
        Integer used = jdbc.queryForObject(
            "SELECT invocation_count FROM connector_query_tool_usage WHERE template_revision_id = ? AND actor_id = ? AND bucket_started_at = ?",
            Integer.class, template.revisionId(), actor.id(), offset(bucket)
        );
        int count = used == null ? 0 : used;
        return new ToolUsage(actor.id(), template.hourlyQuotaPerActor(), count, Math.max(0, template.hourlyQuotaPerActor() - count), bucket.plus(1, ChronoUnit.HOURS));
    }

    private List<MaskingRule> readMasks(String value) {
        List<MaskingRule> rules = readJson(value, new TypeReference<List<MaskingRule>>() {});
        return rules.stream().map(rule -> new MaskingRule(
            rule.column(), rule.strategy(), rule.unmaskedRoles() == null ? List.of() : List.copyOf(rule.unmaskedRoles())
        )).toList();
    }

    private static Map<String, QueryParameterDefinition> parameterMap(List<QueryParameterDefinition> values) {
        Map<String, QueryParameterDefinition> mapped = new LinkedHashMap<>();
        values.forEach(value -> mapped.put(value.name(), value));
        return mapped;
    }

    private static Map<String, MaskingRule> maskingRuleMap(List<MaskingRule> values) {
        Map<String, MaskingRule> mapped = new LinkedHashMap<>();
        values.forEach(value -> mapped.put(value.column().toLowerCase(Locale.ROOT), value));
        return mapped;
    }

    private static <T> List<String> addedKeys(Map<String, T> before, Map<String, T> after) {
        return after.keySet().stream().filter(key -> !before.containsKey(key)).sorted().toList();
    }

    private static <T> List<String> removedKeys(Map<String, T> before, Map<String, T> after) {
        return before.keySet().stream().filter(key -> !after.containsKey(key)).sorted().toList();
    }

    private static <T> List<String> changedKeys(Map<String, T> before, Map<String, T> after) {
        return after.keySet().stream().filter(before::containsKey).filter(key -> !after.get(key).equals(before.get(key))).sorted().toList();
    }

    private static String canonicalParameters(Map<String, Object> parameters) {
        return parameters.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(entry -> entry.getKey() + "=" + String.valueOf(entry.getValue()))
            .reduce((left, right) -> left + "\n" + right).orElse("");
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to serialize query template configuration", error);
        }
    }

    private <T> T readJson(String value, TypeReference<T> type) {
        try {
            return objectMapper.readValue(value, type);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to read query template configuration", error);
        }
    }

    private Connection open(SolutionResource resource, ConnectorConfiguration configuration, Actor actor) throws SQLException {
        if (resource.dataSourceId() != null && !resource.dataSourceId().isBlank()) {
            List<String> statuses = jdbc.query(
                "SELECT status FROM data_sources WHERE id = ?",
                (rs, row) -> rs.getString(1),
                resource.dataSourceId()
            );
            if (!statuses.isEmpty() && !"ACTIVE".equalsIgnoreCase(statuses.getFirst())) {
                throw new AccessDeniedException(409, "Bound data source is archived and cannot execute queries");
            }
        }
        String connectUrl = io.ontogate.ontology.connector.NetworkAddressGuard.pinJdbcEndpointIfNeeded(
            configuration.connectorKind(), resource.endpoint(), allowPrivateNetwork, allowEmbedded
        );
        Properties properties = new Properties();
        properties.setProperty("user", configuration.username());
        String resolvedPassword;
        try {
            resolvedPassword = secretResolver.resolve(actor.tenantId(), actor.organizationId(), configuration.credentialAlias());
        } catch (AccessDeniedException error) {
            String alias = configuration.credentialAlias();
            String msg = error.getMessage();
            if (alias != null && !alias.isBlank() && msg != null && msg.contains(alias)) {
                LOG.warn("Connector credential resolution failed for alias '{}' on resource {}: {}", alias, resource.id(), msg);
                throw new AccessDeniedException(error.status(), "Configured connector credential alias is not available in the runtime environment");
            }
            throw error;
        }
        properties.setProperty("password", resolvedPassword);
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", Integer.toString(configuration.queryTimeoutSeconds() + 2));
        if (!allowPrivateNetwork && "POSTGRESQL".equalsIgnoreCase(configuration.connectorKind())) {
            properties.setProperty("socketFactory", io.ontogate.ontology.connector.PinnedGuardSocketFactory.class.getName());
        }
        Connection connection;
        try (var ignored = io.ontogate.ontology.connector.NetworkAddressGuard.enterPublicOnlyScope(!allowPrivateNetwork)) {
            connection = DriverManager.getConnection(connectUrl, properties);
        }
        if ("MYSQL".equalsIgnoreCase(configuration.connectorKind())) {
            try (var stmt = connection.createStatement()) {
                stmt.execute("SET SESSION sql_mode = 'NO_BACKSLASH_ESCAPES,ANSI_QUOTES,STRICT_TRANS_TABLES'");
            }
        }
        connection.setReadOnly(true);
        return connection;
    }

    private ConnectorConfiguration findByResource(String resourceId) {
        return findByResource(resourceId, "urn:tenant:local", "urn:organization:local");
    }

    private ConnectorConfiguration findByResource(String resourceId, String tenantId, String organizationId) {
        return jdbc.query(
            "SELECT id, solution_id, resource_id, connector_kind, username, credential_alias, catalog_name, schema_name, query_timeout_seconds, " +
            "row_limit, created_by, created_at, updated_at FROM resource_connector_configs WHERE resource_id = ?",
            (rs, row) -> mapConfiguration(rs, row, tenantId, organizationId),
            resourceId
        ).stream().findFirst().orElse(null);
    }

    private ConnectorConfiguration mapConfiguration(ResultSet result, int row, String tenantId, String organizationId) throws SQLException {
        String alias = result.getString("credential_alias");
        return new ConnectorConfiguration(
            result.getString("id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("connector_kind"),
            result.getString("username"), alias, result.getString("catalog_name"), result.getString("schema_name"),
            result.getInt("query_timeout_seconds"), result.getInt("row_limit"), secretResolver.isConfigured(tenantId, organizationId, alias), result.getString("created_by"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(),
            result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private String normalizeKind(String requested, String endpoint) {
        String kind = text(requested).toUpperCase(Locale.ROOT);
        require(Set.of("POSTGRESQL", "MYSQL", "H2").contains(kind), "Supported database connector kinds are POSTGRESQL, MYSQL and H2");
        if ("H2".equals(kind)) require(allowEmbedded, "Embedded database connectors are disabled");
        validateEndpoint(kind, endpoint);
        return kind;
    }

    private void validateEndpoint(String kind, String endpoint) {
        io.ontogate.ontology.connector.NetworkAddressGuard.verifyJdbcEndpoint(kind, endpoint, allowPrivateNetwork, allowEmbedded);
    }

    private static String validateSql(String sql) {
        return SqlMaskingFirewall.validateSql(sql);
    }

    static Object safeValue(Object value, int jdbcType) {
        return SqlMaskingFirewall.safeValue(value, jdbcType);
    }

    private static String sqlType(int type) {
        return switch (type) {
            case java.sql.Types.BOOLEAN, java.sql.Types.BIT -> "boolean";
            case java.sql.Types.TINYINT, java.sql.Types.SMALLINT, java.sql.Types.INTEGER, java.sql.Types.BIGINT -> "integer";
            case java.sql.Types.NUMERIC, java.sql.Types.DECIMAL, java.sql.Types.FLOAT, java.sql.Types.REAL, java.sql.Types.DOUBLE -> "number";
            case java.sql.Types.DATE -> "string:date";
            case java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE -> "string:date-time";
            case java.sql.Types.BINARY, java.sql.Types.VARBINARY, java.sql.Types.LONGVARBINARY, java.sql.Types.BLOB -> "string:binary";
            default -> "string";
        };
    }

    private static String value(ResultSet result, String column) throws SQLException {
        String value = result.getString(column);
        return value == null ? "" : value;
    }

    private static String quoteQualifiedIdentifier(String value, String quote) {
        String normalized = text(value);
        require(!normalized.isBlank(), "Discovered table is required");
        List<String> parts = java.util.Arrays.stream(normalized.split("\\."))
            .map(String::trim).toList();
        require(!parts.isEmpty() && parts.stream().allMatch(part -> part.matches("[A-Za-z_][A-Za-z0-9_$]*")),
            "Discovered table contains an unsafe identifier");
        return parts.stream().map(part -> quote + part.replace(quote, quote + quote) + quote)
            .collect(java.util.stream.Collectors.joining("."));
    }

    private static String quoteSimpleIdentifier(String value, String quote) {
        String normalized = text(value);
        require(normalized.matches("[A-Za-z_][A-Za-z0-9_$]*"), "Source column contains an unsafe identifier");
        return quote + normalized.replace(quote, quote + quote) + quote;
    }

    private static boolean isSystemSchema(String schema) {
        if (schema == null) return false;
        String value = schema.toLowerCase(Locale.ROOT);
        return value.equals("information_schema") || value.equals("performance_schema")
            || value.equals("mysql") || value.startsWith("pg_") || value.equals("sys");
    }

    private static String path(String value) {
        return value == null || value.isBlank() ? "default" : value.replace("/", "%2F");
    }

    private static String localName(String value) {
        return value.replaceAll("[^A-Za-z0-9]+", "-").replaceAll("^-|-$", "").toLowerCase(Locale.ROOT);
    }

    private static String fingerprint(String value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("Unable to fingerprint SQL statement", error);
        }
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static java.time.OffsetDateTime offset(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private static AccessDeniedException databaseError(String message, SQLException error) {
        return databaseError(message, error, false);
    }

    private static AccessDeniedException databaseError(String message, SQLException error, boolean masksActive) {
        LOG.warn("{}: sqlState={} vendorCode={}", message, error.getSQLState(), error.getErrorCode());
        if (masksActive) {
            return new AccessDeniedException(422, "Governed SQL query failed during execution");
        }
        String state = error.getSQLState();
        String detail = (state == null || state.isBlank()) ? "SQLSTATE UNKNOWN" : "SQLSTATE " + state;
        return new AccessDeniedException(422, message + ": " + detail);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AccessDeniedException(422, message);
    }

    private static void require(boolean condition, int status, String message) {
        if (!condition) throw new AccessDeniedException(status, message);
    }
}
