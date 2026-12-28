// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static io.ontogate.ontology.solution.ConnectorModels.*;
import static io.ontogate.ontology.solution.QueryOutputModels.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.connector.ConnectorRegistryService;
import io.ontogate.ontology.datasource.DataSourceModels;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.security.*;

class QueryOutputProjectionTest {
    final Actor author = new Actor("author", "Author");
    final Actor reviewer = new Actor("reviewer", "Reviewer");
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    final SolutionService solutions = mock(SolutionService.class);
    final DataSourceService sources = mock(DataSourceService.class);
    final ProjectAccessService access = mock(ProjectAccessService.class);
    final SolutionModels.Solution solution = new SolutionModels.Solution("solution", "project", "S", "", "", "", "", "author", "ACTIVE", "author", Instant.EPOCH, Instant.EPOCH);
    final SolutionModels.SolutionResource resource = new SolutionModels.SolutionResource("resource", "solution", "DB", "DATABASE", "READ_ONLY", "jdbc:h2:mem:business", "", "", Instant.EPOCH, "source");
    final DataSourceModels.DataSource source = new DataSourceModels.DataSource("source", "DB", "DATABASE", "GOVERNANCE", List.of(), "ACTIVE", "READ_ONLY", "jdbc:h2:mem:business", "", "", "author", Instant.EPOCH, Instant.EPOCH, null, 1, "", 1);
    JdbcTemplate jdbc;
    DatabaseConnectorService database;
    ConnectorConfiguration configuration;

    @BeforeEach
    void setup() {
        var db = new DriverManagerDataSource("jdbc:h2:mem:projection" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(db);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__ontogate_baseline_schema.sql")).execute(db);
        OffsetDateTime epoch = OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC);
        jdbc.update("INSERT INTO projects (id, name, base_iri, default_language, current_revision, created_at, updated_at, tenant_id, organization_id, governance_tier) VALUES ('project', 'Test Project', 'https://example.org/p#', 'en', 'rev-1', ?, ?, 'urn:tenant:local', 'urn:organization:local', 'STANDARD')", epoch, epoch);
        jdbc.update("INSERT INTO solutions (id, ontology_project_id, name, summary, business_goal, category, target_users, owner_actor_id, status, created_by, created_at, updated_at) VALUES ('solution', 'project', 'Test Solution', '', 'Goal', 'General', '', 'author', 'DRAFT', 'author', ?, ?)", epoch, epoch);
        jdbc.update("INSERT INTO data_sources (id, name, resource_type, category, tags_json, status, connection_mode, endpoint, description, mock_payload, created_by, created_at, updated_at, tenant_id, organization_id) VALUES ('source', 'Test Source', 'DATABASE', 'GENERAL', '[]', 'ACTIVE', 'READ_ONLY', 'jdbc:h2:mem:test', '', '', 'author', ?, ?, 'urn:tenant:local', 'urn:organization:local')", epoch, epoch);
        jdbc.update("INSERT INTO solution_resources (id, solution_id, data_source_id, name, resource_type, connection_mode, endpoint, description, mock_payload, created_at) VALUES ('resource', 'solution', 'source', 'Test DB', 'DATABASE', 'READ_ONLY', 'jdbc:h2:mem:test', '', '', ?)", epoch);
        configuration = new ConnectorConfiguration("configuration", "solution", "resource", "H2", "sa", "TEST_H2", "", "public", 3, 10, true, "author", Instant.EPOCH, Instant.EPOCH);
        jdbc.update("INSERT INTO resource_connector_configs (id, solution_id, resource_id, connector_kind, username, credential_alias, catalog_name, schema_name, query_timeout_seconds, row_limit, created_by, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", configuration.id(), "solution", "resource", "H2", "sa", "TEST_H2", "", "public", 3, 10, "author", epoch, epoch);
        when(solutions.writableResource("solution", "resource", author)).thenReturn(resource);
        when(solutions.memberResource(eq("solution"), eq("resource"), any())).thenReturn(resource);
        when(solutions.memberSolution(eq("solution"), any())).thenReturn(solution);
        when(sources.get(eq("source"), any())).thenReturn(source);
        when(access.roles("project", "author")).thenReturn(Set.of(ProjectRole.OWNER));
        database = new DatabaseConnectorService(jdbc, solutions, mock(AuditService.class), mock(ConnectorSecretResolver.class), json, access, mock(ConnectorRegistryService.class), sources, true);
    }

    static OutputProjection projection(QueryOutputProjectionValidator.SourceKind kind) {
        String prefix = kind == QueryOutputProjectionValidator.SourceKind.HTTP ? "/" : "";
        return new OutputProjection(1, new ArrayList<>(List.of(
            new OutputField("businessId", prefix + "id", "STRING", false, "urn:example:orderId", List.of("BIND", "DISPLAY"), false),
            new OutputField("revision", prefix + "revision", "INTEGER", false, "urn:example:revision", List.of("BIND"), false))),
            new OutputIdentity("urn:example:Order", List.of("businessId")), new ObjectVersionProjection("revision", "SOURCE_VERSION"));
    }

    QueryTemplate draft(OutputProjection projection, List<MaskingRule> masks) {
        return database.configureTemplate("solution", "resource", "Orders", "", "SELECT \"id\", \"revision\" FROM \"public\".\"orders\"",
            List.of(), masks, List.of("OWNER"), 100, projection, author);
    }

    QueryTemplate publish(OutputProjection projection) {
        var draft = draft(projection, List.of());
        database.submitTemplateRevision(draft.revisionId(), author);
        database.decideTemplateRevision(draft.revisionId(), "APPROVE", "Independent projection review", reviewer);
        return database.publishTemplateRevision(draft.revisionId(), author);
    }

    @Test
    void databaseProjectionPersistsThroughIndependentReviewAndChangesOnlyByNewRevision() {
        var draft = draft(projection(QueryOutputProjectionValidator.SourceKind.DATABASE), List.of());
        assertEquals("DRAFT", draft.status());
        assertEquals(draft.outputProjection(), jdbc.queryForObject("SELECT output_projection_json FROM connector_query_template_revisions WHERE id=?", String.class, draft.revisionId()) == null ? null : QueryOutputProjectionValidator.read(jdbc.queryForObject("SELECT output_projection_json FROM connector_query_template_revisions WHERE id=?", String.class, draft.revisionId()), QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
        database.submitTemplateRevision(draft.revisionId(), author);
        assertThrows(AccessDeniedException.class, () -> database.decideTemplateRevision(draft.revisionId(), "APPROVE", "self", author));
        assertThrows(AccessDeniedException.class, () -> database.frozenExecutionSha256(draft.revisionId(), Map.of(), author));
        database.decideTemplateRevision(draft.revisionId(), "APPROVE", "reviewed", reviewer);
        var published = database.publishTemplateRevision(draft.revisionId(), author);
        String firstHash = database.frozenExecutionSha256(published.revisionId(), Map.of(), author);
        var changedFields = new ArrayList<>(projection(QueryOutputProjectionValidator.SourceKind.DATABASE).fields());
        changedFields.add(new OutputField("name", "name", "STRING", true, "urn:example:name", List.of("DISPLAY"), false));
        var changed = new OutputProjection(1, changedFields, new OutputIdentity("urn:example:Order", List.of("businessId")), new ObjectVersionProjection("revision", "SOURCE_VERSION"));
        var next = publish(changed);
        assertNotEquals(published.revisionId(), next.revisionId());
        assertEquals("SUPERSEDED", database.queryTemplateRevisions("solution", author).stream().filter(t -> t.revisionId().equals(published.revisionId())).findFirst().orElseThrow().status());
        assertEquals(2, published.outputProjection().fields().size());
        assertEquals(3, next.outputProjection().fields().size());
        assertNotEquals(firstHash, database.frozenExecutionSha256(next.revisionId(), Map.of(), author));
        assertThrows(AccessDeniedException.class, () -> database.frozenExecutionSha256(published.revisionId(), Map.of(), author));
    }

    @Test
    void legacyDatabaseDtoAndFrozenFingerprintKeepTheirPreProjectionRepresentation() throws Exception {
        var published = publish(null);
        assertNull(published.outputProjection());
        String encoded = json.writeValueAsString(published);
        assertFalse(encoded.contains("outputProjection"));
        String actual = database.frozenExecutionSha256(published.revisionId(), Map.of(), author);
        String legacy = hash(json.writeValueAsString(List.of(resource, database.requiredConfiguration("solution", "resource", author), published, source.status(), source.updatedAt(), new TreeMap<>())));
        assertEquals(legacy, actual);

        var fixed = new QueryTemplate("urn:query-template:fixed", "urn:query-template:fixed:revision:1", 1, "solution", "resource", "Orders", "", "SELECT \"id\" FROM \"public\".\"orders\"", List.of(), List.of(), List.of("OWNER"), 100, "PUBLISHED", "author", Instant.EPOCH, Instant.EPOCH, "author", Instant.EPOCH, "reviewer", Instant.EPOCH, "reviewed", "publisher", Instant.EPOCH);
        String fixedJson = json.writeValueAsString(fixed);
        assertEquals("0598e190b092b13ad7e13e651e47af336ebcf2e1afb1be05eab57e1f55a9754f", sha256(fixedJson));
        assertFalse(fixedJson.contains("outputProjection"));
    }

    @Test
    void localStrictParserRejectsUnknownDuplicateAndTrailingInputWithoutChangingGlobalMapper() throws Exception {
        String valid = json.writeValueAsString(projection(QueryOutputProjectionValidator.SourceKind.HTTP));
        var mapper = new ObjectMapper().findAndRegisterModules();
        var parsed = mapper.readTree(valid);
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.read(valid.replaceFirst("\\{", "{\"unknown\":true,"), QueryOutputProjectionValidator.SourceKind.HTTP, List.of()));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.read(valid.replaceFirst("\\{", "{\"contractVersion\":2,"), QueryOutputProjectionValidator.SourceKind.HTTP, List.of()));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.read(valid + "{}", QueryOutputProjectionValidator.SourceKind.HTTP, List.of()));
        assertDoesNotThrow(() -> mapper.readTree("{\"contractVersion\":1,\"contractVersion\":2}"));
        assertNotNull(parsed);
    }

    @Test
    void projectionValidationRejectsUnsafeScopesPurposesIdentitiesAndMaskingContradictions() {
        var http = projection(QueryOutputProjectionValidator.SourceKind.HTTP);
        assertEquals(List.of("DISPLAY", "BIND"), QueryOutputProjectionValidator.normalize(http, QueryOutputProjectionValidator.SourceKind.HTTP, List.of()).fields().getFirst().purpose());
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(http, QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
        var sensitive = projection(QueryOutputProjectionValidator.SourceKind.DATABASE);
        sensitive.fields().set(0, new OutputField("businessId", "id", "STRING", false, "urn:example:orderId", List.of("BIND"), true));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(sensitive, QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(projection(QueryOutputProjectionValidator.SourceKind.DATABASE), QueryOutputProjectionValidator.SourceKind.DATABASE, List.of(new MaskingRule("id", "REDACT", List.of("OWNER")))));
        var nullableIdentity = projection(QueryOutputProjectionValidator.SourceKind.DATABASE);
        nullableIdentity.fields().set(0, new OutputField("businessId", "id", "STRING", true, "urn:example:orderId", List.of("BIND"), false));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(nullableIdentity, QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
        var badVersion = projection(QueryOutputProjectionValidator.SourceKind.DATABASE);
        badVersion.fields().set(1, new OutputField("revision", "revision", "BOOLEAN", false, "urn:example:revision", List.of("BIND"), false));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(badVersion, QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
        var duplicatePurpose = projection(QueryOutputProjectionValidator.SourceKind.DATABASE);
        duplicatePurpose.fields().set(0, new OutputField("businessId", "id", "STRING", false, "urn:example:orderId", List.of("BIND", "BIND"), false));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(duplicatePurpose, QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
        assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.normalize(new OutputProjection(1, List.of(), new OutputIdentity("urn:example:Order", List.of("id")), null), QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
    }

    @Test
    void nestedDatabaseRequestRejectsNonStrictTokensWithoutWritingAndAcceptsValidProjection() throws Exception {
        String projection = json.writeValueAsString(projection(QueryOutputProjectionValidator.SourceKind.DATABASE));
        String request = "{\"name\":\"Orders\",\"statementTemplate\":\"SELECT \\\"id\\\" FROM \\\"public\\\".\\\"orders\\\"\",\"allowedRoles\":[\"OWNER\"],\"hourlyQuotaPerActor\":100,\"outputProjection\":" + projection + "}";
        List<String> invalid = new ArrayList<>();
        for (String version : List.of("1.0", "1.9", "\"1\"")) invalid.add(request.replace("\"contractVersion\":1", "\"contractVersion\":" + version));
        invalid.add(request.replace("\"nullable\":false", "\"nullable\":\"false\""));
        invalid.add(request.replace("\"sensitive\":false", "\"sensitive\":\"false\""));
        invalid.add(request.replace("\"key\":\"businessId\"", "\"key\":42"));
        invalid.add(request.replace("\"purpose\":[\"BIND\",\"DISPLAY\"]", "\"purpose\":[null]"));
        invalid.add(request.replaceFirst("\"fields\":\\[.*\\],\"identity\":", "\"fields\":[null],\"identity\":"));
        invalid.add(request.replace(projection, projection.replaceFirst("\\{", "{\"unknown\":true,")));
        invalid.add(request.replace(projection, projection.replaceFirst("\\{", "{\"contractVersion\":2,")));
        for (String value : invalid) {
            var denied = assertThrows(AccessDeniedException.class, () -> QueryOutputProjectionValidator.read(value.substring(value.indexOf("\"outputProjection\":") + 19, value.length() - 1), QueryOutputProjectionValidator.SourceKind.DATABASE, List.of()));
            assertEquals(422, denied.status());
            invalidRequest(() -> json.readValue(value, io.ontogate.ontology.api.PlatformController.ConfigureQueryTemplateRequest.class));
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM connector_query_template_revisions", Integer.class));

        var nullPurpose = projection(QueryOutputProjectionValidator.SourceKind.DATABASE);
        nullPurpose.fields().set(0, new OutputField("businessId", "id", "STRING", false, "urn:example:orderId", Collections.singletonList(null), false));
        var denied = assertThrows(AccessDeniedException.class, () -> draft(nullPurpose, List.of()));
        assertEquals(422, denied.status());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM connector_query_template_revisions", Integer.class));

        var parsed = json.readValue(request, io.ontogate.ontology.api.PlatformController.ConfigureQueryTemplateRequest.class);
        assertNotNull(parsed.outputProjection());
        draft(parsed.outputProjection(), List.of());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM connector_query_template_revisions", Integer.class));
        String duplicateOuterName = request.substring(0, request.length() - 1) + ",\"name\":\"AfterProjection\"}";
        assertEquals("AfterProjection", json.readValue(duplicateOuterName, io.ontogate.ontology.api.PlatformController.ConfigureQueryTemplateRequest.class).name());
        String legacy = "{\"name\":\"Legacy\",\"statementTemplate\":\"SELECT \\\"id\\\" FROM \\\"public\\\".\\\"orders\\\"\"}";
        assertNull(json.readValue(legacy, io.ontogate.ontology.api.PlatformController.ConfigureQueryTemplateRequest.class).outputProjection());
    }

    static void invalidRequest(org.junit.jupiter.api.function.Executable executable) {
        Exception error = assertThrows(Exception.class, executable);
        if (error instanceof AccessDeniedException denied) assertEquals(422, denied.status());
        else assertInstanceOf(com.fasterxml.jackson.core.JsonProcessingException.class, error);
    }

    @Test
    void migrationAddsOnlyNullableRevisionProjectionColumn() {
        var columns = jdbc.queryForList("SELECT COLUMN_NAME, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS WHERE LOWER(TABLE_NAME)='connector_query_template_revisions' AND LOWER(COLUMN_NAME)='output_projection_json'");
        assertEquals(1, columns.size());
        assertEquals("YES", columns.getFirst().get("IS_NULLABLE"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME)='runtime_query_outputs'", Integer.class));
    }

    private static String hash(String value) { return "sha256:" + sha256(value); }
    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
