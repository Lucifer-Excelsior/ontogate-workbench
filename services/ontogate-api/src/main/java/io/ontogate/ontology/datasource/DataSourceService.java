// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.datasource;

import static io.ontogate.ontology.datasource.DataSourceModels.DataSource;
import static io.ontogate.ontology.datasource.DataSourceModels.DataSourceBinding;
import static io.ontogate.ontology.datasource.DataSourceModels.DataSourceEvent;
import static io.ontogate.ontology.datasource.DataSourceModels.DataSourceMember;
import static io.ontogate.ontology.datasource.DataSourceModels.DataSourceTestRun;
import static io.ontogate.ontology.datasource.DataSourceModels.DataSourceDiscovery;
import static io.ontogate.ontology.datasource.DataSourceModels.ConnectionProfile;
import static io.ontogate.ontology.datasource.DataSourceModels.ConnectionTestStage;
import static io.ontogate.ontology.datasource.DataSourceModels.CredentialReference;
import static io.ontogate.ontology.datasource.DataSourceModels.SparqlEndpointDiscovery;
import static io.ontogate.ontology.datasource.DataSourceModels.SparqlQueryResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.apache.jena.query.Query;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.Syntax;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.connector.ConnectorRegistryService;
import io.ontogate.ontology.connector.ConnectorHttpClient;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.SolutionModels.SolutionResource;
import io.ontogate.ontology.solution.ConnectorSecretResolver;

@Service
public class DataSourceService {
    private static final Logger LOG = LoggerFactory.getLogger(DataSourceService.class);
    private static final Set<String> TYPES = Set.of("DATABASE", "API", "FILE", "DOCUMENT", "KNOWLEDGE_BASE", "BUSINESS_SYSTEM");
    private static final Set<String> MODES = Set.of("MOCK", "READ_ONLY", "READ_WRITE");
    private static final Set<String> STATUSES = Set.of("ACTIVE", "ARCHIVED");
    private static final Set<String> AUTH_TYPES = Set.of("NONE", "BASIC", "BEARER", "API_KEY");
    private static final Pattern CREDENTIAL_ALIAS = Pattern.compile("[A-Z][A-Z0-9_]{2,63}");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ProjectAccessService projectAccess;
    private final AuditService audit;
    private final ConnectorSecretResolver secretResolver;
    private final ConnectorRegistryService connectorRegistry;
    private final ConnectorHttpClient connectorHttp;
    private final boolean allowEmbedded;
    private final String identityMode;
    private final org.springframework.transaction.support.TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public DataSourceService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService projectAccess, AuditService audit,
        ConnectorSecretResolver secretResolver, ConnectorRegistryService connectorRegistry, ConnectorHttpClient connectorHttp,
        org.springframework.transaction.PlatformTransactionManager transactionManager,
        @org.springframework.beans.factory.annotation.Value("${ontology.platform.connectors.allow-embedded:false}") boolean allowEmbedded,
        @org.springframework.beans.factory.annotation.Value("${ontology.platform.security.identity-mode:LOCAL}") String identityMode) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.projectAccess = projectAccess;
        this.audit = audit;
        this.secretResolver = secretResolver;
        this.connectorRegistry = connectorRegistry;
        this.connectorHttp = connectorHttp;
        this.allowEmbedded = allowEmbedded;
        this.identityMode = identityMode == null ? "LOCAL" : identityMode.trim().toUpperCase(Locale.ROOT);
        this.txTemplate = transactionManager == null ? null : new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    public DataSourceService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService projectAccess, AuditService audit,
        ConnectorSecretResolver secretResolver, ConnectorRegistryService connectorRegistry, ConnectorHttpClient connectorHttp,
        boolean allowEmbedded, String identityMode) {
        this(jdbc, objectMapper, projectAccess, audit, secretResolver, connectorRegistry, connectorHttp, null, allowEmbedded, identityMode);
    }

    public DataSourceService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService projectAccess, AuditService audit,
        ConnectorSecretResolver secretResolver, ConnectorRegistryService connectorRegistry, ConnectorHttpClient connectorHttp,
        boolean allowEmbedded) {
        this(jdbc, objectMapper, projectAccess, audit, secretResolver, connectorRegistry, connectorHttp, null, allowEmbedded, "LOCAL");
    }

    public DataSourceService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService projectAccess, AuditService audit,
        ConnectorSecretResolver secretResolver, ConnectorRegistryService connectorRegistry, ConnectorHttpClient connectorHttp) {
        this(jdbc, objectMapper, projectAccess, audit, secretResolver, connectorRegistry, connectorHttp, null, false, "LOCAL");
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public List<CredentialReference> credentials(Actor actor) {
        requireCredentialRegistrationPrivilege(actor);
        return jdbc.query(
            "SELECT alias, display_name, provider, status, description, created_by, created_at, updated_at, tenant_id, organization_id FROM credential_references " +
            "WHERE tenant_id = ? AND organization_id = ? ORDER BY alias",
            this::mapCredential, actor.tenantId(), actor.organizationId()
        );
    }

    @Transactional
    public CredentialReference saveCredential(String alias, String displayName, String status, String description, Actor actor) {
        requireCredentialRegistrationPrivilege(actor);
        String normalizedAlias = io.ontogate.ontology.connector.CredentialAliasPolicy.normalizeAndValidateFormat(alias);
        String normalizedStatus = allowed(status, Set.of("ACTIVE", "DISABLED"), "credential status");
        String validName = required(displayName, "Credential display name");
        String cleanDescription = text(description);
        Instant now = Instant.now();
        int inserted;
        if (io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)) {
            inserted = jdbc.update(
                "INSERT INTO credential_references (alias, display_name, provider, status, description, created_by, created_at, updated_at, tenant_id, organization_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (tenant_id, organization_id, alias) DO NOTHING",
                normalizedAlias, validName, secretResolver.providerName(), normalizedStatus, cleanDescription,
                actor.id(), offset(now), offset(now), actor.tenantId(), actor.organizationId()
            );
        } else {
            inserted = jdbc.update(
                "INSERT INTO credential_references (alias, display_name, provider, status, description, created_by, created_at, updated_at, tenant_id, organization_id) " +
                "SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ? WHERE NOT EXISTS (" +
                "SELECT 1 FROM credential_references WHERE tenant_id = ? AND organization_id = ? AND alias = ?)",
                normalizedAlias, validName, secretResolver.providerName(), normalizedStatus, cleanDescription,
                actor.id(), offset(now), offset(now), actor.tenantId(), actor.organizationId(),
                actor.tenantId(), actor.organizationId(), normalizedAlias
            );
        }
        if (inserted == 0) {
            jdbc.update(
                "UPDATE credential_references SET display_name = ?, status = ?, description = ?, updated_at = ? " +
                "WHERE alias = ? AND tenant_id = ? AND organization_id = ?",
                validName, normalizedStatus, cleanDescription, offset(now), normalizedAlias, actor.tenantId(), actor.organizationId()
            );
        }
        return findCredential(normalizedAlias, actor);
    }

    public ConnectionProfile profile(String dataSourceId, Actor actor) {
        String role = memberRole(dataSourceId, actor);
        ConnectionProfile profile = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
        if (profile == null) throw new AccessDeniedException(404, "Connection profile not found");
        return "VIEWER".equals(role) ? redactProfile(profile) : profile;
    }

    public ConnectionProfile findProfileOrNull(String dataSourceId, Actor actor) {
        String role = memberRole(dataSourceId, actor);
        ConnectionProfile profile = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
        return profile == null ? null : ("VIEWER".equals(role) ? redactProfile(profile) : profile);
    }

    public ConnectionProfile internalExecutionProfile(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        ConnectionProfile profile = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
        if (profile == null) throw new AccessDeniedException(404, "Connection profile not found");
        return profile;
    }

    private static ConnectionProfile redactProfile(ConnectionProfile profile) {
        return new ConnectionProfile(
            profile.dataSourceId(), profile.connectorKind(), "", null,
            profile.databaseName(), profile.schemaName(), profile.authType(),
            profile.openapiUrl(), profile.connectTimeoutSeconds(), false,
            profile.updatedBy(), profile.updatedAt()
        );
    }

    public ConnectionProfile saveProfile(String dataSourceId, String connectorKind, String username, String credentialAlias,
        String databaseName, String schemaName, String authType, String openapiUrl, int connectTimeoutSeconds, Actor actor) {
        requireEditor(dataSourceId, actor);
        DataSource source = find(dataSourceId);
        String kind = required(connectorKind, "Connector kind").toUpperCase(Locale.ROOT);
        String normalizedAuth = allowed(authType, AUTH_TYPES, "authentication type");
        String requestedAlias = text(credentialAlias).trim().toUpperCase(Locale.ROOT);
        var manifest = connectorRegistry.validateProfile(kind, source.resourceType(), normalizedAuth, requestedAlias);
        boolean needsCredential = manifest.credentialPolicy().required() || !"NONE".equals(normalizedAuth);
        if (needsCredential && !CREDENTIAL_ALIAS.matcher(requestedAlias).matches()) {
            throw new AccessDeniedException(422, "Active credential reference is required");
        }
        if (connectTimeoutSeconds < 1 || connectTimeoutSeconds > 30) throw new AccessDeniedException(422, "Connect timeout must be between 1 and 30 seconds");
        String verifiedEndpoint = source.endpoint();
        if (Set.of("POSTGRESQL", "MYSQL", "H2").contains(kind) && verifiedEndpoint != null && !verifiedEndpoint.isBlank()) {
            io.ontogate.ontology.connector.NetworkAddressGuard.verifyJdbcEndpoint(kind, verifiedEndpoint, connectorHttp.isAllowPrivateNetwork(), allowEmbedded);
        }
        String normalizedOpenapiUrl = text(openapiUrl).trim();
        if (!normalizedOpenapiUrl.isBlank()) {
            validateHttpEndpoint(normalizedOpenapiUrl, "OpenAPI specification URL");
        }
        final String alias = needsCredential ? requestedAlias : null;
        return inTx(() -> {
            lockDataSourceOrNotFound(dataSourceId);
            requireEditor(dataSourceId, actor);
            DataSource locked = find(dataSourceId);
            if (!java.util.Objects.equals(verifiedEndpoint, locked.endpoint())) {
                throw new AccessDeniedException(409, "Data source endpoint changed concurrently; retry saving connection profile");
            }
            if (needsCredential) {
                CredentialReference credential = findCredential(alias, actor);
                if (!"ACTIVE".equals(credential.status())) throw new AccessDeniedException(422, "Credential reference is disabled");
            }
            Instant now = Instant.now();
            Object[] profileValues = {
                kind, text(username).trim(), alias, text(databaseName).trim(), text(schemaName).trim(), normalizedAuth,
                text(openapiUrl).trim(), connectTimeoutSeconds, actor.id(), offset(now), dataSourceId
            };
            int updated = jdbc.update(
                "UPDATE data_source_connection_profiles SET connector_kind = ?, username = ?, credential_alias = ?, database_name = ?, schema_name = ?, auth_type = ?, openapi_url = ?, connect_timeout_seconds = ?, updated_by = ?, updated_at = ? WHERE data_source_id = ?",
                profileValues
            );
            if (updated == 0) {
                jdbc.update(
                    "INSERT INTO data_source_connection_profiles (connector_kind, username, credential_alias, database_name, schema_name, auth_type, openapi_url, connect_timeout_seconds, updated_by, updated_at, data_source_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    profileValues
                );
            }
            event(dataSourceId, "data-source.connection-profile.updated", actor, "Updated connection profile; connector=" + kind + "; credential=" + (alias == null ? "NONE" : "CONFIGURED"), now);
            ConnectionProfile saved = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
            synchronizeBoundConnectorConfigurations(dataSourceId, saved, actor.id(), now);
            return saved;
        });
    }

    public List<DataSource> list(String query, String resourceType, String category, String status, Actor actor) {
        String normalizedQuery = text(query).toLowerCase(Locale.ROOT);
        String normalizedType = text(resourceType).toUpperCase(Locale.ROOT);
        String normalizedCategory = text(category).toUpperCase(Locale.ROOT);
        String normalizedStatus = text(status).toUpperCase(Locale.ROOT);
        return jdbc.query(dataSourceSelect() +
            "JOIN data_source_members dsm ON dsm.data_source_id = ds.id " +
            "WHERE dsm.actor_id = ? AND ds.tenant_id = ? AND ds.organization_id = ? ORDER BY ds.updated_at DESC, ds.id",
            this::mapDataSource, actor.id(), actor.tenantId(), actor.organizationId()
        ).stream().filter(source ->
            (normalizedQuery.isBlank() || searchable(source).contains(normalizedQuery)) &&
            (normalizedType.isBlank() || source.resourceType().equals(normalizedType)) &&
            (normalizedCategory.isBlank() || source.category().equalsIgnoreCase(normalizedCategory)) &&
            (normalizedStatus.isBlank() || source.status().equals(normalizedStatus))
        ).toList();
    }

    public DataSource get(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        return find(dataSourceId);
    }

    /** Metadata access only; never loads a connection, profile or credential. */
    public record SourceAccessMetadata(String id, String status) {}

    /** Role and lifecycle only; used before resolving an independently approved authority channel. */
    @Transactional(readOnly=true)
    public SourceAccessMetadata runtimeAuthorityMetadata(String id, Actor actor, boolean requireOwnerRole) {
        if(requireOwnerRole)requireOwner(id,actor);
        return memberMetadataInCurrentSnapshot(id,actor);
    }

    @Transactional(readOnly=true, propagation=org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor=AccessDeniedException.class)
    public SourceAccessMetadata memberMetadataInCurrentSnapshot(String id, Actor actor) {
        requireMember(id, actor);
        return jdbc.query("SELECT id,status FROM data_sources WHERE id=?",
            (rs,n)->new SourceAccessMetadata(rs.getString(1),rs.getString(2)),id).stream().findFirst()
            .orElseThrow(()->new AccessDeniedException(404,"Data source not found"));
    }

    public DataSource create(
        String name,
        String resourceType,
        String category,
        List<String> tags,
        String connectionMode,
        String endpoint,
        String description,
        String mockPayload,
        Actor actor
    ) {
        String normalizedName = required(name, "Data source name");
        String normalizedType = allowed(resourceType, TYPES, "resource type");
        String normalizedMode = allowed(connectionMode, MODES, "connection mode");
        String normalizedEndpoint = nullable(endpoint);
        validateEndpointIfPresent(normalizedType, normalizedMode, normalizedEndpoint);
        validateMockPayloadIfNeeded(normalizedMode, mockPayload);
        return inTx(() -> insertDataSourceInTx(
            normalizedName, normalizedType, normalizedCategory(category), normalizeTags(tags),
            normalizedMode, normalizedEndpoint, text(description), text(mockPayload), actor
        ));
    }

    private DataSource insertDataSourceInTx(
        String normalizedName,
        String normalizedType,
        String normalizedCategory,
        List<String> normalizedTags,
        String normalizedMode,
        String normalizedEndpoint,
        String normalizedDescription,
        String normalizedMock,
        Actor actor
    ) {
        String id = "urn:data-source:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update(
            "INSERT INTO data_sources (id, name, resource_type, category, tags_json, status, connection_mode, endpoint, description, mock_payload, created_by, created_at, updated_at, archived_at, tenant_id, organization_id) " +
            "VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)",
            id, normalizedName, normalizedType, normalizedCategory, json(normalizedTags),
            normalizedMode, normalizedEndpoint, normalizedDescription, normalizedMock, actor.id(), offset(now), offset(now),
            actor.tenantId(), actor.organizationId()
        );
        jdbc.update(
            "INSERT INTO data_source_members (data_source_id, actor_id, role, added_by, created_at) VALUES (?, ?, 'OWNER', ?, ?)",
            id, actor.id(), actor.id(), offset(now)
        );
        event(id, "data-source.created", actor, "Created data source \"" + normalizedName + "\"", now);
        return find(id);
    }

    public DataSource update(
        String dataSourceId,
        String name,
        String resourceType,
        String category,
        List<String> tags,
        String status,
        String connectionMode,
        String endpoint,
        String description,
        String mockPayload,
        Actor actor
    ) {
        requireEditor(dataSourceId, actor);
        String normalizedStatus = allowed(status, STATUSES, "data source status");
        String normalizedName = required(name, "Data source name");
        String normalizedType = allowed(resourceType, TYPES, "resource type");
        String normalizedMode = allowed(connectionMode, MODES, "connection mode");
        String normalizedEndpoint = nullable(endpoint);
        validateEndpointIfPresent(normalizedType, normalizedMode, normalizedEndpoint);
        validateMockPayloadIfNeeded(normalizedMode, mockPayload);
        String normalizedDescription = text(description);
        String normalizedMock = text(mockPayload);
        return inTx(() -> {
            lockDataSourceOrNotFound(dataSourceId);
            requireEditor(dataSourceId, actor);
            Instant now = Instant.now();
            Instant archivedAt = "ARCHIVED".equals(normalizedStatus) ? now : null;
            jdbc.update(
                "UPDATE data_sources SET name = ?, resource_type = ?, category = ?, tags_json = ?, status = ?, connection_mode = ?, endpoint = ?, description = ?, mock_payload = ?, updated_at = ?, archived_at = ? WHERE id = ?",
                normalizedName, normalizedType, normalizedCategory(category), json(normalizeTags(tags)), normalizedStatus, normalizedMode,
                normalizedEndpoint, normalizedDescription, normalizedMock, offset(now), archivedAt == null ? null : offset(archivedAt), dataSourceId
            );
            jdbc.update(
                "UPDATE solution_resources SET name = ?, resource_type = ?, connection_mode = ?, endpoint = ?, description = ?, mock_payload = ? WHERE data_source_id = ?",
                normalizedName, normalizedType, normalizedMode, normalizedEndpoint, normalizedDescription, normalizedMock, dataSourceId
            );
            event(dataSourceId, "data-source.updated", actor, "Updated data source; status=" + normalizedStatus, now);
            return find(dataSourceId);
        });
    }

    private void validateEndpointIfPresent(String resourceType, String connectionMode, String endpoint) {
        if (endpoint == null || endpoint.isBlank()) return;
        String trimmed = endpoint.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if ("MOCK".equals(connectionMode) && lower.startsWith("mock://")) {
            return;
        }
        boolean isJdbc = lower.startsWith("jdbc:");
        boolean isHttp = lower.startsWith("http://") || lower.startsWith("https://");
        if (!isJdbc && !isHttp) {
            throw new AccessDeniedException(422, "Unsupported data source endpoint scheme; expected http(s):// or jdbc:");
        }
        if ("DATABASE".equals(resourceType) && !isJdbc) {
            throw new AccessDeniedException(422, "DATABASE data source endpoint must use a supported jdbc: scheme");
        }
        if (Set.of("API", "KNOWLEDGE_BASE", "GRAPH_STORE").contains(resourceType) && !isHttp) {
            throw new AccessDeniedException(422, resourceType + " data source endpoint must use http:// or https://");
        }
        if (isJdbc) {
            String inferredKind;
            if (lower.startsWith("jdbc:postgresql://")) inferredKind = "POSTGRESQL";
            else if (lower.startsWith("jdbc:mysql://")) inferredKind = "MYSQL";
            else if (lower.startsWith("jdbc:h2:")) inferredKind = "H2";
            else throw new AccessDeniedException(422, "Unsupported JDBC endpoint scheme");
            io.ontogate.ontology.connector.NetworkAddressGuard.verifyJdbcEndpoint(
                inferredKind, trimmed, connectorHttp.isAllowPrivateNetwork(), allowEmbedded
            );
            return;
        }
        validateHttpEndpoint(trimmed, "Data source endpoint");
    }

    private void validateHttpEndpoint(String url, String label) {
        java.net.URI parsed;
        try {
            parsed = java.net.URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new AccessDeniedException(422, label + " is not a valid URL");
        }
        io.ontogate.ontology.connector.NetworkAddressGuard.verifyHttpUri(
            parsed, connectorHttp.isAllowPrivateNetwork(), false, label
        );
    }

    @Transactional
    public void delete(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        lockDataSourceOrNotFound(dataSourceId);
        requireOwner(dataSourceId, actor);
        Integer bindings = jdbc.queryForObject("SELECT COUNT(*) FROM solution_resources WHERE data_source_id = ?", Integer.class, dataSourceId);
        if (bindings != null && bindings > 0) {
            throw new AccessDeniedException(409, "Data source is bound to " + bindings + " solution(s) and cannot be deleted; archive it instead");
        }
        Integer docRefs = jdbc.queryForObject("SELECT COUNT(*) FROM document_assets WHERE data_source_id = ?", Integer.class, dataSourceId);
        if (docRefs != null && docRefs > 0) {
            throw new AccessDeniedException(409, "Data source is referenced by " + docRefs + " document asset(s) and cannot be deleted; archive it instead");
        }
        jdbc.update("DELETE FROM data_source_test_runs WHERE data_source_id = ?", dataSourceId);
        jdbc.update("DELETE FROM data_source_events WHERE data_source_id = ?", dataSourceId);
        jdbc.update("DELETE FROM data_source_members WHERE data_source_id = ?", dataSourceId);
        jdbc.update("DELETE FROM data_sources WHERE id = ?", dataSourceId);
    }

    public List<DataSourceBinding> bindings(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        return jdbc.query(
            "SELECT r.id AS resource_id, r.data_source_id, s.id AS solution_id, s.name AS solution_name, s.ontology_project_id, r.created_at " +
            "FROM solution_resources r JOIN solutions s ON s.id = r.solution_id WHERE r.data_source_id = ? ORDER BY r.created_at, r.id",
            this::mapBinding, dataSourceId
        ).stream().filter(binding -> isProjectMember(binding.ontologyProjectId(), actor)).toList();
    }

    public List<DataSourceMember> members(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        return jdbc.query(
            "SELECT data_source_id, actor_id, role, added_by, created_at FROM data_source_members WHERE data_source_id = ? ORDER BY CASE role WHEN 'OWNER' THEN 0 WHEN 'EDITOR' THEN 1 ELSE 2 END, created_at, actor_id",
            (result, row) -> new DataSourceMember(
                result.getString("data_source_id"), result.getString("actor_id"), result.getString("role"), result.getString("added_by"),
                result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
            ), dataSourceId
        );
    }

    @Transactional
    public DataSourceMember saveMember(String dataSourceId, String actorId, String role, Actor actor) {
        requireMember(dataSourceId, actor);
        lockDataSourceOrNotFound(dataSourceId);
        requireOwner(dataSourceId, actor);
        String normalizedActor = required(actorId, "Member actor ID");
        String normalizedRole = allowed(role, Set.of("OWNER", "EDITOR", "VIEWER"), "data source member role");
        String previousRole = jdbc.query(
            "SELECT role FROM data_source_members WHERE data_source_id = ? AND actor_id = ?",
            (result, row) -> result.getString("role"), dataSourceId, normalizedActor
        ).stream().findFirst().orElse(null);
        if ("OWNER".equals(previousRole) && !"OWNER".equals(normalizedRole)) requireAnotherOwner(dataSourceId, normalizedActor);
        Instant now = Instant.now();
        int updated = jdbc.update("UPDATE data_source_members SET role = ?, added_by = ? WHERE data_source_id = ? AND actor_id = ?",
            normalizedRole, actor.id(), dataSourceId, normalizedActor);
        if (updated == 0) jdbc.update(
            "INSERT INTO data_source_members (data_source_id, actor_id, role, added_by, created_at) VALUES (?, ?, ?, ?, ?)",
            dataSourceId, normalizedActor, normalizedRole, actor.id(), offset(now)
        );
        event(dataSourceId, "data-source.member.updated", actor, normalizedActor + " → " + normalizedRole, now);
        return members(dataSourceId, actor).stream().filter(member -> member.actorId().equals(normalizedActor)).findFirst().orElseThrow();
    }

    @Transactional
    public void removeMember(String dataSourceId, String actorId, Actor actor) {
        requireMember(dataSourceId, actor);
        lockDataSourceOrNotFound(dataSourceId);
        requireOwner(dataSourceId, actor);
        String previousRole = jdbc.query(
            "SELECT role FROM data_source_members WHERE data_source_id = ? AND actor_id = ?",
            (result, row) -> result.getString("role"), dataSourceId, actorId
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Data source member not found"));
        if ("OWNER".equals(previousRole)) requireAnotherOwner(dataSourceId, actorId);
        jdbc.update("DELETE FROM data_source_members WHERE data_source_id = ? AND actor_id = ?", dataSourceId, actorId);
        event(dataSourceId, "data-source.member.removed", actor, "Removed member " + actorId, Instant.now());
    }

    private void requireAnotherOwner(String dataSourceId, String excludedActorId) {
        Integer owners = jdbc.queryForObject(
            "SELECT COUNT(*) FROM data_source_members WHERE data_source_id = ? AND role = 'OWNER' AND actor_id <> ?",
            Integer.class, dataSourceId, excludedActorId
        );
        if (owners == null || owners == 0) throw new AccessDeniedException(422, "Data source must retain at least one owner");
    }

    public List<DataSourceEvent> events(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        return jdbc.query(
            "SELECT id, data_source_id, event_type, actor_id, detail, occurred_at FROM data_source_events WHERE data_source_id = ? ORDER BY occurred_at DESC, id",
            this::mapEvent, dataSourceId
        );
    }

    public List<DataSourceTestRun> testRuns(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        return jdbc.query(
            "SELECT id, data_source_id, status, test_kind, duration_ms, detail, stages_json, executed_by, executed_at " +
            "FROM data_source_test_runs WHERE data_source_id = ? ORDER BY executed_at DESC, id",
            this::mapTestRun, dataSourceId
        );
    }

    public List<DataSourceDiscovery> discoveries(String dataSourceId, Actor actor) {
        requireMember(dataSourceId, actor);
        return jdbc.query(
            "SELECT d.id, r.data_source_id, d.resource_id, d.solution_id, s.name AS solution_name, s.ontology_project_id, " +
            "d.document_type, d.document_title, d.document_version, d.source_fingerprint, d.operation_count, d.field_count, d.created_by, d.created_at, " +
            "d.discovery_json, " +
            "LAG(d.id) OVER (PARTITION BY r.data_source_id ORDER BY d.created_at, d.id) AS previous_discovery_id, " +
            "LAG(d.discovery_json) OVER (PARTITION BY r.data_source_id ORDER BY d.created_at, d.id) AS previous_discovery_json, " +
            "LAG(d.source_fingerprint) OVER (PARTITION BY r.data_source_id ORDER BY d.created_at, d.id) AS previous_fingerprint, " +
            "LAG(d.operation_count) OVER (PARTITION BY r.data_source_id ORDER BY d.created_at, d.id) AS previous_operation_count, " +
            "LAG(d.field_count) OVER (PARTITION BY r.data_source_id ORDER BY d.created_at, d.id) AS previous_field_count " +
            "FROM resource_discoveries d JOIN solution_resources r ON r.id = d.resource_id " +
            "JOIN solutions s ON s.id = d.solution_id WHERE r.data_source_id = ? ORDER BY d.created_at DESC, d.id",
            (result, row) -> {
                DiscoveryDrift drift = discoveryDrift(result.getString("discovery_json"), result.getString("previous_discovery_json"));
                String previousFingerprint = result.getString("previous_fingerprint");
                String changeKind = previousFingerprint == null ? "INITIAL"
                    : result.getString("source_fingerprint").equals(previousFingerprint) ? "UNCHANGED"
                    : drift.isEmpty() ? "DOCUMENT_CHANGED" : "CHANGED";
                return new DiscoveryRow(new DataSourceDiscovery(
                    result.getString("id"), result.getString("data_source_id"), result.getString("resource_id"),
                    result.getString("solution_id"), result.getString("solution_name"), result.getString("document_type"),
                    result.getString("document_title"), result.getString("document_version"), result.getString("source_fingerprint"),
                    result.getInt("operation_count"), result.getInt("field_count"), changeKind,
                    result.getInt("operation_count") - (result.getObject("previous_operation_count") == null ? result.getInt("operation_count") : result.getInt("previous_operation_count")),
                    result.getInt("field_count") - (result.getObject("previous_field_count") == null ? result.getInt("field_count") : result.getInt("previous_field_count")),
                    result.getString("previous_discovery_id"), drift.addedOperations(), drift.removedOperations(), drift.changedOperations(),
                    drift.addedFields(), drift.removedFields(), drift.changedFields(),
                    result.getString("created_by"),
                    result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
                ),
                result.getString("ontology_project_id")
                );
            },
            dataSourceId
        ).stream().filter(row -> isProjectMember(row.projectId(), actor)).map(DiscoveryRow::discovery).toList();
    }

    private DiscoveryDrift discoveryDrift(String currentJson, String previousJson) {
        if (previousJson == null || previousJson.isBlank()) return DiscoveryDrift.EMPTY;
        try {
            JsonNode current = objectMapper.readTree(currentJson);
            JsonNode previous = objectMapper.readTree(previousJson);
            java.util.Map<String, String> currentOperations = operationSignatures(current);
            java.util.Map<String, String> previousOperations = operationSignatures(previous);
            java.util.Map<String, String> currentFields = fieldSignatures(current);
            java.util.Map<String, String> previousFields = fieldSignatures(previous);
            return new DiscoveryDrift(
                difference(currentOperations.keySet(), previousOperations.keySet()),
                difference(previousOperations.keySet(), currentOperations.keySet()),
                currentOperations.keySet().stream().filter(previousOperations::containsKey)
                    .filter(key -> !currentOperations.get(key).equals(previousOperations.get(key)))
                    .map(key -> key + ": " + previousOperations.get(key) + " -> " + currentOperations.get(key)).sorted().toList(),
                difference(currentFields.keySet(), previousFields.keySet()),
                difference(previousFields.keySet(), currentFields.keySet()),
                currentFields.keySet().stream().filter(previousFields::containsKey)
                    .filter(key -> !currentFields.get(key).equals(previousFields.get(key)))
                    .map(key -> key + ": " + previousFields.get(key) + " -> " + currentFields.get(key)).sorted().toList()
            );
        } catch (Exception ex) {
            LOG.debug("Unable to compute discovery drift from persisted JSON: {}", ex.getMessage());
            return DiscoveryDrift.EMPTY;
        }
    }

    private static java.util.Map<String, String> operationSignatures(JsonNode payload) {
        java.util.Map<String, String> result = new java.util.TreeMap<>();
        payload.path("operations").forEach(operation -> {
            String key = operation.path("method").asText() + " " + operation.path("path").asText();
            result.put(key, operation.path("operationId").asText() + "|" + operation.path("summary").asText());
        });
        return result;
    }

    private static java.util.Map<String, String> fieldSignatures(JsonNode payload) {
        java.util.Map<String, String> result = new java.util.TreeMap<>();
        payload.path("fields").forEach(field -> result.put(
            field.path("selector").asText(),
            field.path("dataType").asText() + "|" + field.path("required").asBoolean()
        ));
        return result;
    }

    private static List<String> difference(Set<String> left, Set<String> right) {
        return left.stream().filter(item -> !right.contains(item)).sorted().toList();
    }

    public DataSourceTestRun testConnection(String dataSourceId, Actor actor) {
        requireEditor(dataSourceId, actor);
        DataSource source = find(dataSourceId);
        long started = System.nanoTime();
        List<ConnectionTestStage> stages = new ArrayList<>();
        String status;
        String kind;
        String detail;
        if ("ARCHIVED".equals(source.status())) {
            status = "FAILED";
            kind = "LIFECYCLE_CHECK";
            detail = "Data source is archived; restore it to ACTIVE before testing.";
            stages.add(new ConnectionTestStage("Lifecycle", "FAILED", detail, elapsed(started)));
        } else if ("MOCK".equals(source.connectionMode())) {
            kind = "MOCK_PAYLOAD";
            try {
                objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(required(source.mockPayload(), "Mock payload"));
                status = "PASSED";
                detail = "Mock JSON parsed successfully; data source is ready for local workspace testing.";
                stages.add(new ConnectionTestStage("Mock Payload", "PASSED", detail, elapsed(started)));
            } catch (Exception error) {
                status = "FAILED";
                detail = "Mock JSON could not be parsed: " + safeError(error);
                stages.add(new ConnectionTestStage("Mock Payload", "FAILED", detail, elapsed(started)));
            }
        } else if (source.endpoint() == null || source.endpoint().isBlank()) {
            status = "FAILED";
            kind = "CONFIGURATION_CHECK";
            detail = "Connection endpoint is not configured.";
            stages.add(new ConnectionTestStage("Configuration", "FAILED", detail, elapsed(started)));
        } else {
            ConnectionProfile profile = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
            if (profile == null) {
                status = "ACTION_REQUIRED";
                kind = "CONFIGURATION_CHECK";
                detail = "Save a database, SPARQL, or API connector profile first.";
                stages.add(new ConnectionTestStage("Configuration", "ACTION_REQUIRED", detail, elapsed(started)));
            } else {
                kind = "LIVE_PROBE";
                stages.add(new ConnectionTestStage("Configuration", "PASSED", "Connection profile complete", elapsed(started)));
                try {
                    if (profile.credentialAlias() != null && !profile.secretConfigured()) {
                        throw new AccessDeniedException(422, "Configured credential alias is not available in the server runtime environment");
                    }
                    stages.add(new ConnectionTestStage("Credentials", "PASSED", profile.credentialAlias() == null ? "No credentials required" : "Credential alias configured in runtime; raw secret never stored", elapsed(started)));
                    detail = "DATABASE".equals(source.resourceType())
                        ? probeDatabase(source, profile, actor, stages, started)
                        : "SPARQL_ENDPOINT".equals(profile.connectorKind())
                            ? probeSparql(source, profile, actor, stages, started)
                            : probeApi(source, profile, actor, stages, started);
                    status = "PASSED";
                } catch (Exception error) {
                    status = error instanceof AccessDeniedException ? "ACTION_REQUIRED" : "FAILED";
                    detail = safeError(error);
                    stages.add(new ConnectionTestStage("Live Connection", status, detail, elapsed(started)));
                }
            }
        }
        Instant now = Instant.now();
        long duration = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        DataSourceTestRun run = new DataSourceTestRun(
            "urn:data-source-test-run:" + UUID.randomUUID(), dataSourceId, status, kind, duration, detail, List.copyOf(stages), actor.id(), now
        );
        return inTx(() -> {
            lockDataSourceOrNotFound(dataSourceId);
            requireEditor(dataSourceId, actor);
            jdbc.update(
                "INSERT INTO data_source_test_runs (id, data_source_id, status, test_kind, duration_ms, detail, stages_json, executed_by, executed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                run.id(), run.dataSourceId(), run.status(), run.testKind(), run.durationMs(), run.detail(), json(run.stages()), run.executedBy(), offset(run.executedAt())
            );
            event(dataSourceId, "data-source.connection-tested", actor, run.status() + ": " + run.detail(), now);
            return run;
        });
    }

    public SparqlQueryResult querySparql(String dataSourceId, String queryText, int requestedRowLimit, Actor actor) {
        requireEditor(dataSourceId, actor);
        DataSource source = find(dataSourceId);
        ConnectionProfile profile = requiredSparqlProfile(dataSourceId, source, actor);
        int rowLimit = Math.max(1, Math.min(requestedRowLimit <= 0 ? 100 : requestedRowLimit, 500));
        String text = required(queryText, "SPARQL query");
        if (text.length() > 10_000) throw new AccessDeniedException(422, "SPARQL query exceeds 10,000 characters");
        Query parsed;
        try {
            parsed = QueryFactory.create(text, Syntax.syntaxSPARQL_11);
        } catch (Exception error) {
            throw new AccessDeniedException(422, "Invalid SPARQL 1.1 query");
        }
        if (!parsed.isSelectType() && !parsed.isConstructType()) {
            throw new AccessDeniedException(422, "Only read-only SELECT and CONSTRUCT queries are allowed");
        }
        if (!parsed.getGraphURIs().isEmpty() || !parsed.getNamedGraphURIs().isEmpty()) {
            throw new AccessDeniedException(422, "SPARQL FROM and FROM NAMED dataset clauses are disabled");
        }
        if (io.ontogate.ontology.materialization.MaterializationService.containsRemoteServiceOrDataset(parsed)) {
            throw new AccessDeniedException(422, "Federated SERVICE and dataset clauses are disabled");
        }
        io.ontogate.ontology.materialization.MaterializationService.validateSafeSparqlExpressions(parsed);
        Query bounded = parsed.cloneQuery();
        boolean boundedByPlatform = !bounded.hasLimit() || bounded.getLimit() > rowLimit;
        long maximumSolutions = bounded.isSelectType() ? (long) rowLimit + 1 : rowLimit;
        if (!bounded.hasLimit() || bounded.getLimit() > maximumSolutions) bounded.setLimit(maximumSolutions);
        if (bounded.isSelectType()) return readSelect(source, profile, bounded, rowLimit, actor);
        return readConstruct(source, profile, bounded, rowLimit, boundedByPlatform, actor);
    }

    public SparqlEndpointDiscovery discoverSparql(String dataSourceId, int requestedGraphLimit, Actor actor) {
        requireEditor(dataSourceId, actor);
        DataSource source = find(dataSourceId);
        ConnectionProfile profile = requiredSparqlProfile(dataSourceId, source, actor);
        int graphLimit = Math.max(1, Math.min(requestedGraphLimit <= 0 ? 100 : requestedGraphLimit, 500));
        Query namedGraphQuery = QueryFactory.create(
            "SELECT DISTINCT ?graph WHERE { GRAPH ?graph { ?s ?p ?o } } ORDER BY ?graph LIMIT " + (graphLimit + 1), Syntax.syntaxSPARQL_11);
        SparqlQueryResult named = readSelect(source, profile, namedGraphQuery, graphLimit, actor);
        Query ask = QueryFactory.create("ASK { ?s ?p ?o }", Syntax.syntaxSPARQL_11);
        JsonNode askPayload = readSparqlJson(source, profile, ask, actor);
        Query construct = QueryFactory.create("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o } LIMIT 1", Syntax.syntaxSPARQL_11);
        readConstruct(source, profile, construct, 1, false, actor);
        return new SparqlEndpointDiscovery(
            source.endpoint(), true, true, askPayload.path("boolean").asBoolean(false),
            named.rows().stream().map(row -> row.getOrDefault("graph", "")).filter(value -> !value.isBlank()).toList(), named.truncated()
        );
    }

    @Transactional
    public SolutionResource bind(String dataSourceId, String solutionId, Actor actor) {
        requireEditor(dataSourceId, actor);
        if (jdbc.queryForList("SELECT id FROM solutions WHERE id = ? FOR UPDATE", String.class, solutionId).isEmpty()) {
            throw new AccessDeniedException(404, "Solution not found");
        }
        lockDataSourceOrNotFound(dataSourceId);
        requireEditor(dataSourceId, actor);
        String projectId = solutionProject(solutionId);
        projectAccess.requireRole(projectId, actor, ProjectRole.MODELER);
        requireSameScope(dataSourceId, projectId, actor);
        DataSource source = find(dataSourceId);
        if ("ARCHIVED".equals(source.status())) throw new AccessDeniedException(422, "Archived data sources cannot be bound to a solution");
        if ("READ_ONLY".equals(source.connectionMode()) && Set.of("DATABASE", "API", "KNOWLEDGE_BASE").contains(source.resourceType())) {
            ConnectionProfile profile = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
            if (profile == null) {
                throw new AccessDeniedException(422, "Save a connector profile on this READ_ONLY data source before binding it to a workspace");
            }
        }
        try {
            SolutionResource resource = insertBinding(solutionId, source, actor, Instant.now());
            audit.record(projectId, "solution.resource.bound", actor.id(), resource.id(), null, "Bound shared data source " + source.name());
            event(dataSourceId, "data-source.bound", actor, "Bound to solution " + solutionId, resource.createdAt());
            return resource;
        } catch (DuplicateKeyException error) {
            throw new AccessDeniedException(409, "Data source is already bound to this solution");
        }
    }

    public SolutionResource createAndBindLegacy(
        String solutionId,
        String name,
        String resourceType,
        String connectionMode,
        String endpoint,
        String description,
        String mockPayload,
        Actor actor
    ) {
        String projectId = solutionProject(solutionId);
        projectAccess.requireRole(projectId, actor, ProjectRole.MODELER);
        String normalizedName = required(name, "Data source name");
        String normalizedType = allowed(resourceType, TYPES, "resource type");
        String normalizedMode = allowed(connectionMode, MODES, "connection mode");
        String normalizedEndpoint = nullable(endpoint);
        validateEndpointIfPresent(normalizedType, normalizedMode, normalizedEndpoint);
        validateMockPayloadIfNeeded(normalizedMode, mockPayload);
        return inTx(() -> {
            if (jdbc.queryForList("SELECT id FROM solutions WHERE id = ? FOR UPDATE", String.class, solutionId).isEmpty()) {
                throw new AccessDeniedException(404, "Solution not found");
            }
            projectAccess.requireRole(projectId, actor, ProjectRole.MODELER);
            DataSource source = insertDataSourceInTx(
                normalizedName, normalizedType, "UNCATEGORIZED", List.of(),
                normalizedMode, normalizedEndpoint, text(description), text(mockPayload), actor
            );
            requireSameScope(source.id(), projectId, actor);
            SolutionResource resource = insertBinding(solutionId, source, actor, source.createdAt());
            jdbc.update("UPDATE solutions SET updated_at = ? WHERE id = ?", offset(source.createdAt()), solutionId);
            audit.record(projectId, "solution.resource.registered", actor.id(), resource.id(), null, "Created and bound data source " + source.name());
            event(source.id(), "data-source.bound", actor, "Bound to solution " + solutionId, source.createdAt());
            return resource;
        });
    }

    private SolutionResource insertBinding(String solutionId, DataSource source, Actor actor, Instant now) {
        String resourceId = "urn:resource:" + UUID.randomUUID();
        jdbc.update(
            "INSERT INTO solution_resources (id, solution_id, data_source_id, name, resource_type, connection_mode, endpoint, description, mock_payload, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            resourceId, solutionId, source.id(), source.name(), source.resourceType(), source.connectionMode(), source.endpoint(),
            source.description(), source.mockPayload(), offset(now)
        );
        synchronizeResourceConnectorConfiguration(resourceId, solutionId, findProfile(source.id(), actor.tenantId(), actor.organizationId()), source.createdBy(), now);
        return new SolutionResource(
            resourceId, solutionId, source.name(), source.resourceType(), source.connectionMode(), source.endpoint(),
            source.description(), source.mockPayload(), now, source.id()
        );
    }

    private void synchronizeBoundConnectorConfigurations(String dataSourceId, ConnectionProfile profile, String actorId, Instant now) {
        if (profile == null || !Set.of("POSTGRESQL", "MYSQL").contains(profile.connectorKind()) || profile.credentialAlias() == null) return;
        jdbc.query(
            "SELECT id, solution_id FROM solution_resources WHERE data_source_id = ?",
            (result, row) -> new String[] { result.getString("id"), result.getString("solution_id") }, dataSourceId
        ).forEach(binding -> synchronizeResourceConnectorConfiguration(binding[0], binding[1], profile, actorId, now));
    }

    private void synchronizeResourceConnectorConfiguration(String resourceId, String solutionId, ConnectionProfile profile, String actorId, Instant now) {
        if (profile == null || !Set.of("POSTGRESQL", "MYSQL").contains(profile.connectorKind()) || profile.credentialAlias() == null) return;
        int updated = jdbc.update(
            "UPDATE resource_connector_configs SET connector_kind = ?, username = ?, credential_alias = ?, catalog_name = ?, schema_name = ?, query_timeout_seconds = ?, row_limit = ?, updated_at = ? WHERE resource_id = ?",
            profile.connectorKind(), profile.username(), profile.credentialAlias(), profile.databaseName(), profile.schemaName(),
            profile.connectTimeoutSeconds(), 100, offset(now), resourceId
        );
        if (updated == 0) jdbc.update(
            "INSERT INTO resource_connector_configs (id, solution_id, resource_id, connector_kind, username, credential_alias, catalog_name, schema_name, query_timeout_seconds, row_limit, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "urn:connector-config:" + UUID.randomUUID(), solutionId, resourceId, profile.connectorKind(), profile.username(),
            profile.credentialAlias(), profile.databaseName(), profile.schemaName(), profile.connectTimeoutSeconds(), 100,
            actorId, offset(now), offset(now)
        );
    }

    private DataSource find(String dataSourceId) {
        return jdbc.query(dataSourceSelect() + "WHERE ds.id = ?", this::mapDataSource, dataSourceId)
            .stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Data source not found"));
    }

    private void lockDataSourceOrNotFound(String dataSourceId) {
        if (jdbc.queryForList("SELECT id FROM data_sources WHERE id = ? FOR UPDATE", String.class, dataSourceId).isEmpty()) {
            throw new AccessDeniedException(404, "Data source not found");
        }
    }

    private void requireMember(String dataSourceId, Actor actor) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM data_source_members dsm JOIN data_sources ds ON ds.id=dsm.data_source_id " +
            "WHERE dsm.data_source_id = ? AND dsm.actor_id = ? AND ds.tenant_id = ? AND ds.organization_id = ?)",
            Boolean.class, dataSourceId, actor.id(), actor.tenantId(), actor.organizationId()
        ))) {
            // Return uniform 403 for missing, foreign-tenant, and non-member IDs to eliminate cross-tenant existence oracles
            throw new AccessDeniedException(403, "Actor is not a member of this data source");
        }
    }

    private void requireEditor(String dataSourceId, Actor actor) {
        String role = memberRole(dataSourceId, actor);
        if (!Set.of("OWNER", "EDITOR").contains(role)) throw new AccessDeniedException(403, "Data source editor role required");
    }

    private void requireOwner(String dataSourceId, Actor actor) {
        if (!"OWNER".equals(memberRole(dataSourceId, actor))) throw new AccessDeniedException(403, "Data source owner role required");
    }

    private String memberRole(String dataSourceId, Actor actor) {
        return jdbc.query(
            "SELECT dsm.role FROM data_source_members dsm JOIN data_sources ds ON ds.id=dsm.data_source_id " +
            "WHERE dsm.data_source_id = ? AND dsm.actor_id = ? AND ds.tenant_id = ? AND ds.organization_id = ?",
            (result, row) -> result.getString("role"), dataSourceId, actor.id(), actor.tenantId(), actor.organizationId()
        ).stream().findFirst().orElseThrow(() ->
            new AccessDeniedException(403, "Actor is not a member of this data source")
        );
    }

    private String solutionProject(String solutionId) {
        return jdbc.query(
            "SELECT ontology_project_id FROM solutions WHERE id = ?",
            (result, row) -> result.getString("ontology_project_id"), solutionId
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Solution not found"));
    }

    private boolean isProjectMember(String projectId, Actor actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM project_members pm JOIN projects p ON p.id=pm.project_id " +
            "WHERE pm.project_id = ? AND pm.actor_id = ? AND p.tenant_id = ? AND p.organization_id = ?)",
            Boolean.class, projectId, actor.id(), actor.tenantId(), actor.organizationId()
        ));
    }

    private void requireSameScope(String dataSourceId, String projectId, Actor actor) {
        Boolean sameScope = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM data_sources ds JOIN projects p ON p.id = ? " +
            "WHERE ds.id = ? AND ds.tenant_id = p.tenant_id AND ds.organization_id = p.organization_id " +
            "AND p.tenant_id = ? AND p.organization_id = ?)",
            Boolean.class, projectId, dataSourceId, actor.tenantId(), actor.organizationId());
        if (!Boolean.TRUE.equals(sameScope)) throw new AccessDeniedException(403, "Data source and solution must belong to the same organization");
    }

    private void event(String dataSourceId, String type, Actor actor, String detail, Instant occurredAt) {
        jdbc.update(
            "INSERT INTO data_source_events (id, data_source_id, event_type, actor_id, detail, occurred_at) VALUES (?, ?, ?, ?, ?, ?)",
            "urn:data-source-event:" + UUID.randomUUID(), dataSourceId, type, actor.id(), detail, offset(occurredAt)
        );
    }

    private void requireCredentialRegistrationPrivilege(Actor actor) {
        Boolean isOrgAdmin = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM identity_organization_roles r " +
            "JOIN identity_organization_memberships m ON m.organization_id = r.organization_id AND m.user_id = r.user_id " +
            "JOIN identity_users u ON u.id = r.user_id " +
            "JOIN identity_organizations o ON o.id = r.organization_id " +
            "JOIN identity_tenants t ON t.id = o.tenant_id " +
            "WHERE r.organization_id = ? AND o.tenant_id = ? AND r.user_id = ? AND r.role = 'ORGANIZATION_ADMIN' " +
            "AND m.status = 'ACTIVE' AND u.status = 'ACTIVE' AND o.status = 'ACTIVE' AND t.status = 'ACTIVE')",
            Boolean.class, actor.organizationId(), actor.tenantId(), actor.id()
        );
        if (Boolean.TRUE.equals(isOrgAdmin)) return;
        if (!"LOCAL".equals(identityMode)) {
            throw new AccessDeniedException(403, "Organization administrator role required to register credentials");
        }
        Boolean hasDataSourceScope = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM data_source_members dsm JOIN data_sources ds ON ds.id = dsm.data_source_id " +
                "WHERE dsm.actor_id = ? AND dsm.role IN ('OWNER', 'EDITOR') AND ds.tenant_id = ? AND ds.organization_id = ?)",
            Boolean.class, actor.id(), actor.tenantId(), actor.organizationId()
        );
        Boolean hasProjectScope = Boolean.TRUE.equals(hasDataSourceScope) ? Boolean.TRUE : jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM project_member_roles pmr JOIN projects p ON p.id = pmr.project_id " +
                "WHERE pmr.actor_id = ? AND pmr.role IN ('OWNER', 'MODELER', 'OPERATOR') AND p.tenant_id = ? AND p.organization_id = ?)",
            Boolean.class, actor.id(), actor.tenantId(), actor.organizationId()
        );
        if (!Boolean.TRUE.equals(hasDataSourceScope) && !Boolean.TRUE.equals(hasProjectScope)) {
            throw new AccessDeniedException(403, "Credential registration requires workspace owner, modeler, or data-source editor privileges");
        }
    }

    private String probeDatabase(DataSource source, ConnectionProfile profile, Actor actor, List<ConnectionTestStage> stages, long started) throws Exception {
        boolean allowPrivate = connectorHttp.isAllowPrivateNetwork();
        String endpoint = io.ontogate.ontology.connector.NetworkAddressGuard.pinJdbcEndpointIfNeeded(
            profile.connectorKind(), source.endpoint(), allowPrivate, false
        );
        Properties properties = new Properties();
        properties.setProperty("user", required(profile.username(), "Database username"));
        properties.setProperty("password", secretResolver.resolve(actor.tenantId(), actor.organizationId(), profile.credentialAlias()));
        properties.setProperty("connectTimeout", Integer.toString(profile.connectTimeoutSeconds()));
        if (!allowPrivate && "POSTGRESQL".equalsIgnoreCase(profile.connectorKind())) {
            properties.setProperty("socketFactory", io.ontogate.ontology.connector.PinnedGuardSocketFactory.class.getName());
        }
        try (var ignored = io.ontogate.ontology.connector.NetworkAddressGuard.enterPublicOnlyScope(!allowPrivate);
             Connection connection = DriverManager.getConnection(endpoint, properties)) {
            connection.setReadOnly(true);
            stages.add(new ConnectionTestStage("Network & Authentication", "PASSED", "Established read-only JDBC session", elapsed(started)));
            String product = connection.getMetaData().getDatabaseProductName();
            String version = connection.getMetaData().getDatabaseProductVersion();
            stages.add(new ConnectionTestStage("Metadata Access", "PASSED", "Readable " + product + " metadata", elapsed(started)));
            return "Live database connection verified: " + product + " " + version;
        }
    }

    private String probeApi(DataSource source, ConnectionProfile profile, Actor actor, List<ConnectionTestStage> stages, long started) throws Exception {
        String target = profile.openapiUrl().isBlank() ? source.endpoint() : profile.openapiUrl();
        Map<String, String> headers = new LinkedHashMap<>();
        String secret = profile.credentialAlias() == null ? "" : secretResolver.resolve(actor.tenantId(), actor.organizationId(), profile.credentialAlias());
        switch (profile.authType()) {
            case "BEARER" -> headers.put("Authorization", "Bearer " + secret);
            case "API_KEY" -> headers.put("X-API-Key", secret);
            case "BASIC" -> headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString((profile.username() + ":" + secret).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            default -> { }
        }
        headers.put("Accept", "application/json, application/yaml, text/yaml, */*;q=0.1");
        var response = connectorHttp.get(target, profile.connectTimeoutSeconds(), headers);
        stages.add(new ConnectionTestStage("Network & Authentication", response.statusCode() < 400 ? "PASSED" : "FAILED", "HTTP " + response.statusCode(), elapsed(started)));
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalStateException("API returned HTTP " + response.statusCode() + "; connector security policy does not follow redirects");
        if (!profile.openapiUrl().isBlank()) {
            objectMapper.readTree(response.body());
            stages.add(new ConnectionTestStage("OpenAPI Parsing", "PASSED", "Response parsed as valid JSON", elapsed(started)));
        }
        return "Live API connection verified: HTTP " + response.statusCode();
    }

    private String probeSparql(DataSource source, ConnectionProfile profile, Actor actor, List<ConnectionTestStage> stages, long started) {
        Query ask = QueryFactory.create("ASK { ?s ?p ?o }", Syntax.syntaxSPARQL_11);
        JsonNode result = readSparqlJson(source, profile, ask, actor);
        if (!result.has("boolean")) throw new AccessDeniedException(422, "SPARQL endpoint did not return an ASK result");
        stages.add(new ConnectionTestStage("SPARQL 1.1 Protocol", "PASSED", "Read-only ASK query returned standard JSON results", elapsed(started)));
        stages.add(new ConnectionTestStage("Query Policy", "PASSED", "Only SELECT/CONSTRUCT allowed; SERVICE and update operations are rejected", elapsed(started)));
        return "Live SPARQL endpoint verified; defaultGraphHasData=" + result.path("boolean").asBoolean(false);
    }

    private ConnectionProfile requiredSparqlProfile(String dataSourceId, DataSource source, Actor actor) {
        if (!Set.of("KNOWLEDGE_BASE", "API").contains(source.resourceType())) {
            throw new AccessDeniedException(422, "SPARQL connector requires a KNOWLEDGE_BASE or API data source");
        }
        ConnectionProfile profile = findProfile(dataSourceId, actor.tenantId(), actor.organizationId());
        if (profile == null || !"SPARQL_ENDPOINT".equals(profile.connectorKind())) {
            throw new AccessDeniedException(422, "SPARQL connection profile is required");
        }
        if (profile.credentialAlias() != null && !profile.secretConfigured()) {
            throw new AccessDeniedException(422, "SPARQL credential reference is not configured");
        }
        return profile;
    }

    private SparqlQueryResult readSelect(DataSource source, ConnectionProfile profile, Query query, int rowLimit, Actor actor) {
        JsonNode payload = readSparqlJson(source, profile, query, actor);
        List<String> variables = new ArrayList<>();
        payload.path("head").path("vars").forEach(node -> variables.add(node.asText()));
        List<Map<String, String>> collectedRows = new ArrayList<>();
        payload.path("results").path("bindings").forEach(binding -> {
            Map<String, String> row = new LinkedHashMap<>();
            variables.forEach(variable -> {
                JsonNode term = binding.path(variable);
                if (!term.isMissingNode()) row.put(variable, term.path("value").asText());
            });
            collectedRows.add(Map.copyOf(row));
        });
        boolean truncated = collectedRows.size() > rowLimit;
        List<Map<String, String>> rows = truncated
            ? List.copyOf(collectedRows.subList(0, rowLimit))
            : List.copyOf(collectedRows);
        return new SparqlQueryResult("SELECT", rowLimit, truncated, List.copyOf(variables), List.copyOf(rows), "", "", 0);
    }

    private SparqlQueryResult readConstruct(DataSource source, ConnectionProfile profile, Query query, int rowLimit, boolean boundedByPlatform, Actor actor) {
        var response = executeSparql(source, profile, query, "text/turtle", actor);
        requireSparqlSuccess(response.statusCode());
        var model = ModelFactory.createDefaultModel();
        try {
            RDFDataMgr.read(model, new ByteArrayInputStream(response.body()), Lang.TURTLE);
        } catch (Exception error) {
            throw new AccessDeniedException(422, "SPARQL CONSTRUCT response is not valid Turtle");
        }
        ByteArrayOutputStream canonical = new ByteArrayOutputStream();
        RDFDataMgr.write(canonical, model, Lang.TURTLE);
        return new SparqlQueryResult(
            "CONSTRUCT", rowLimit, boundedByPlatform, List.of(), List.of(), "TURTLE",
            canonical.toString(StandardCharsets.UTF_8), Math.toIntExact(model.size())
        );
    }

    private JsonNode readSparqlJson(DataSource source, ConnectionProfile profile, Query query, Actor actor) {
        var response = executeSparql(source, profile, query, "application/sparql-results+json", actor);
        requireSparqlSuccess(response.statusCode());
        try {
            return objectMapper.readTree(response.body());
        } catch (Exception error) {
            throw new AccessDeniedException(422, "SPARQL endpoint returned invalid result JSON");
        }
    }

    private ConnectorHttpClient.ConnectorHttpResponse executeSparql(DataSource source, ConnectionProfile profile, Query query, String accept, Actor actor) {
        Map<String, String> headers = connectorHeaders(profile, actor);
        headers.put("Accept", accept);
        return connectorHttp.post(
            source.endpoint(), profile.connectTimeoutSeconds(), headers, "application/sparql-query; charset=UTF-8",
            query.toString().getBytes(StandardCharsets.UTF_8)
        );
    }

    private static void requireSparqlSuccess(int statusCode) {
        if (statusCode < 200 || statusCode >= 300) {
            throw new AccessDeniedException(422, "SPARQL endpoint returned HTTP " + statusCode + "; redirects are not followed");
        }
    }

    private Map<String, String> connectorHeaders(ConnectionProfile profile, Actor actor) {
        Map<String, String> headers = new LinkedHashMap<>();
        String secret = profile.credentialAlias() == null ? "" : secretResolver.resolve(actor.tenantId(), actor.organizationId(), profile.credentialAlias());
        switch (profile.authType()) {
            case "BEARER" -> headers.put("Authorization", "Bearer " + secret);
            case "API_KEY" -> headers.put("X-API-Key", secret);
            case "BASIC" -> headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString((profile.username() + ":" + secret).getBytes(StandardCharsets.UTF_8)));
            default -> { }
        }
        return headers;
    }

    private CredentialReference findCredential(String alias, Actor actor) {
        return jdbc.query(
            "SELECT alias, display_name, provider, status, description, created_by, created_at, updated_at, tenant_id, organization_id FROM credential_references " +
            "WHERE alias = ? AND tenant_id = ? AND organization_id = ?",
            this::mapCredential, alias, actor.tenantId(), actor.organizationId()
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Credential reference not found"));
    }

    private CredentialReference mapCredential(ResultSet result, int row) throws SQLException {
        String alias = result.getString("alias");
        String tenantId = result.getString("tenant_id");
        String organizationId = result.getString("organization_id");
        return new CredentialReference(alias, result.getString("display_name"), result.getString("provider"), result.getString("status"),
            result.getString("description"), secretResolver.isConfigured(tenantId, organizationId, alias), result.getString("created_by"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(), result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant());
    }

    private ConnectionProfile findProfile(String dataSourceId, String tenantId, String organizationId) {
        return jdbc.query(
            "SELECT data_source_id, connector_kind, username, credential_alias, database_name, schema_name, auth_type, openapi_url, connect_timeout_seconds, updated_by, updated_at FROM data_source_connection_profiles WHERE data_source_id = ?",
            (result, row) -> {
                String alias = result.getString("credential_alias");
                return new ConnectionProfile(result.getString("data_source_id"), result.getString("connector_kind"), result.getString("username"), alias,
                    result.getString("database_name"), result.getString("schema_name"), result.getString("auth_type"), result.getString("openapi_url"),
                    result.getInt("connect_timeout_seconds"), alias != null && secretResolver.isConfigured(tenantId, organizationId, alias), result.getString("updated_by"),
                    result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant());
            }, dataSourceId
        ).stream().findFirst().orElse(null);
    }

    private List<ConnectionTestStage> readStages(String value) {
        try {
            return objectMapper.readValue(value, new TypeReference<List<ConnectionTestStage>>() {});
        } catch (Exception error) {
            throw new IllegalStateException("Invalid connection test stages JSON", error);
        }
    }

    private static long elapsed(long started) {
        return Math.max(1, (System.nanoTime() - started) / 1_000_000);
    }

    private void validateMockPayloadIfNeeded(String connectionMode, String mockPayload) {
        if (!"MOCK".equals(connectionMode)) return;
        String trimmed = text(mockPayload).trim();
        if (trimmed.isBlank()) {
            throw new AccessDeniedException(422, "Invalid JSON syntax in MOCK data source payload: payload is required");
        }
        JsonNode node;
        try {
            node = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(trimmed);
        } catch (JsonProcessingException error) {
            throw new AccessDeniedException(422, "Invalid JSON syntax in MOCK data source payload: " + cleanJsonError(error));
        }
        if (node == null || (!node.isObject() && !node.isArray())) {
            throw new AccessDeniedException(422, "MOCK data source payload must be a JSON object or array of records");
        }
    }

    private static String cleanJsonError(JsonProcessingException error) {
        String original = error.getOriginalMessage();
        String base = (original == null || original.isBlank()) ? "malformed JSON" : original.trim();
        var loc = error.getLocation();
        if (loc != null && loc.getLineNr() > 0 && loc.getColumnNr() > 0) {
            return base + " (line " + loc.getLineNr() + ", column " + loc.getColumnNr() + ")";
        }
        return base;
    }

    private static String safeError(Exception error) {
        String message;
        if (error instanceof JsonProcessingException jpe) {
            message = cleanJsonError(jpe);
        } else if (error.getCause() instanceof JsonProcessingException jpe) {
            message = cleanJsonError(jpe);
        } else {
            message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        }
        return message
            .replaceAll("(?i)(password|secret|token|credential)\\s*[=:]\\s*[^,;\\s]+", "$1=[REDACTED]")
            .replaceAll("(?i)(credential\\s+(?:alias|reference)(?:\\s+is\\s+not\\s+configured[^:]*)?)\\s*[:\\s]\\s*[A-Z][A-Z0-9_]{2,63}", "$1 [REDACTED]");
    }

    private DataSource mapDataSource(ResultSet result, int row) throws SQLException {
        var archived = result.getObject("archived_at", java.time.OffsetDateTime.class);
        return new DataSource(
            result.getString("id"), result.getString("name"), result.getString("resource_type"), result.getString("category"),
            readTags(result.getString("tags_json")), result.getString("status"), result.getString("connection_mode"), result.getString("endpoint"),
            result.getString("description"), result.getString("mock_payload"), result.getString("created_by"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(), result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant(),
            archived == null ? null : ((java.time.OffsetDateTime) archived).toInstant(), result.getInt("binding_count"),
            result.getString("latest_test_status"), result.getInt("discovery_count")
        );
    }

    private DataSourceBinding mapBinding(ResultSet result, int row) throws SQLException {
        return new DataSourceBinding(
            result.getString("resource_id"), result.getString("data_source_id"), result.getString("solution_id"),
            result.getString("solution_name"), result.getString("ontology_project_id"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private DataSourceEvent mapEvent(ResultSet result, int row) throws SQLException {
        return new DataSourceEvent(
            result.getString("id"), result.getString("data_source_id"), result.getString("event_type"),
            result.getString("actor_id"), result.getString("detail"), result.getObject("occurred_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private DataSourceTestRun mapTestRun(ResultSet result, int row) throws SQLException {
        return new DataSourceTestRun(
            result.getString("id"), result.getString("data_source_id"), result.getString("status"), result.getString("test_kind"),
            result.getLong("duration_ms"), result.getString("detail"), readStages(result.getString("stages_json")), result.getString("executed_by"),
            result.getObject("executed_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private static String dataSourceSelect() {
        return "SELECT ds.id, ds.name, ds.resource_type, ds.category, ds.tags_json, ds.status, ds.connection_mode, ds.endpoint, ds.description, ds.mock_payload, " +
            "ds.created_by, ds.created_at, ds.updated_at, ds.archived_at, " +
            "(SELECT COUNT(*) FROM solution_resources r WHERE r.data_source_id = ds.id) AS binding_count, " +
            "(SELECT t.status FROM data_source_test_runs t WHERE t.data_source_id = ds.id ORDER BY t.executed_at DESC, t.id DESC LIMIT 1) AS latest_test_status, " +
            "(SELECT COUNT(*) FROM resource_discoveries d JOIN solution_resources r ON r.id = d.resource_id WHERE r.data_source_id = ds.id) AS discovery_count " +
            "FROM data_sources ds ";
    }

    private static String searchable(DataSource source) {
        return (source.name() + " " + source.description() + " " + source.category() + " " + String.join(" ", source.tags())).toLowerCase(Locale.ROOT);
    }

    private static String allowed(String value, Set<String> allowed, String label) {
        String normalized = required(value, label).toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) throw new AccessDeniedException(422, "Unsupported " + label + ": " + value);
        return normalized;
    }

    private static String normalizedCategory(String value) {
        String normalized = text(value).trim();
        return normalized.isBlank() ? "UNCATEGORIZED" : normalized.toUpperCase(Locale.ROOT);
    }

    private static List<String> normalizeTags(List<String> values) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        if (values != null) values.stream().map(DataSourceService::text).map(String::trim).filter(value -> !value.isBlank()).forEach(tags::add);
        return List.copyOf(tags);
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new AccessDeniedException(422, label + " is required");
        return value.trim();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String nullable(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to serialize data source metadata", error);
        }
    }

    private List<String> readTags(String value) {
        try {
            return objectMapper.readValue(value, new TypeReference<List<String>>() {});
        } catch (Exception error) {
            throw new IllegalStateException("Invalid data source tags JSON", error);
        }
    }

    private static java.time.OffsetDateTime offset(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private record DiscoveryRow(DataSourceDiscovery discovery, String projectId) {}
    private record DiscoveryDrift(
        List<String> addedOperations,
        List<String> removedOperations,
        List<String> changedOperations,
        List<String> addedFields,
        List<String> removedFields,
        List<String> changedFields
    ) {
        private static final DiscoveryDrift EMPTY = new DiscoveryDrift(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        private boolean isEmpty() {
            return addedOperations.isEmpty() && removedOperations.isEmpty() && changedOperations.isEmpty()
                && addedFields.isEmpty() && removedFields.isEmpty() && changedFields.isEmpty();
        }
    }
}
