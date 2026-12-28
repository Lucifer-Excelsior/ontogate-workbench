// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.semantic;

import static io.ontogate.ontology.semantic.ModelConnectionModels.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.ConnectorSecretResolver;

@Service
public class ModelConnectionService {
    private static final Set<String> PROVIDERS = Set.of(
        "LOCAL_DETERMINISTIC", "OPENAI", "ANTHROPIC", "OPENAI_COMPATIBLE", "DASHSCOPE_COMPATIBLE", "OLLAMA_COMPATIBLE"
    );
    private static final Set<String> STATUSES = Set.of("ACTIVE", "DISABLED", "ARCHIVED");
    private static final Set<String> ENVIRONMENTS = Set.of("DEV_ONLY", "PRODUCTION_ELIGIBLE");

    private final JdbcTemplate jdbc;
    private final ProjectAccessService access;
    private final ConnectorSecretResolver secrets;
    private final AuditService audit;
    private final ObjectMapper json;
    private final TransactionTemplate txTemplate;
    private final boolean allowPrivateNetwork;
    private final String deploymentMode;
    private final java.util.concurrent.ExecutorService httpExecutor;
    private final HttpClient http;

    @org.springframework.beans.factory.annotation.Autowired
    public ModelConnectionService(
        JdbcTemplate jdbc,
        ProjectAccessService access,
        ConnectorSecretResolver secrets,
        AuditService audit,
        ObjectMapper json,
        PlatformTransactionManager transactionManager,
        @Value("${ontology.platform.connectors.allow-private-network:false}") boolean allowPrivateNetwork,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.secrets = secrets;
        this.audit = audit;
        this.json = json;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.allowPrivateNetwork = allowPrivateNetwork;
        this.deploymentMode = deploymentMode;
        this.httpExecutor = allowPrivateNetwork ? null : io.ontogate.ontology.connector.NetworkAddressGuard.newPublicOnlyHttpExecutor("model-connection-http");
        HttpClient.Builder builder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER);
        if (this.httpExecutor != null) builder.executor(this.httpExecutor);
        this.http = builder.build();
    }

    public ModelConnectionService(
        JdbcTemplate jdbc,
        ProjectAccessService access,
        ConnectorSecretResolver secrets,
        AuditService audit,
        ObjectMapper json,
        boolean allowPrivateNetwork,
        String deploymentMode
    ) {
        this(jdbc, access, secrets, audit, json, null, allowPrivateNetwork, deploymentMode);
    }

    public ModelConnectionService(
        JdbcTemplate jdbc,
        ProjectAccessService access,
        ConnectorSecretResolver secrets,
        AuditService audit,
        ObjectMapper json,
        boolean allowPrivateNetwork
    ) {
        this(jdbc, access, secrets, audit, json, null, allowPrivateNetwork, "LOCAL");
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    @PreDestroy
    void closeHttpClient() {
        http.close();
        if (httpExecutor != null) httpExecutor.shutdownNow();
    }

    public List<ModelConnection> list(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        boolean owner = access.roles(projectId, actor.id()).contains(ProjectRole.OWNER);
        return jdbc.query(select() + " WHERE project_id=? ORDER BY updated_at DESC,id",
                (rs, row) -> map(rs, row, actor), projectId)
            .stream()
            .map(value -> owner ? value : redact(value))
            .toList();
    }

    public ModelConnection connection(String id, Actor actor) {
        ModelConnection value = required(id, actor);
        access.requireMember(value.projectId(), actor);
        boolean owner = access.roles(value.projectId(), actor.id()).contains(ProjectRole.OWNER);
        return owner ? value : redact(value);
    }

    public ModelConnection create(
        String projectId, String name, String providerKind, String endpoint, String modelName, String credentialAlias,
        int timeoutSeconds, double temperature, int maxOutputTokens, int retryCount, String fallbackConnectionId,
        String environmentScope, Actor actor
    ) {
        access.requireRole(projectId, actor, ProjectRole.OWNER);
        Normalized pre = normalizePreTx(
            null, name, providerKind, endpoint, modelName, credentialAlias,
            timeoutSeconds, temperature, maxOutputTokens, retryCount, fallbackConnectionId,
            environmentScope, "ACTIVE"
        );
        return inTx(() -> {
            access.requireRole(projectId, actor, ProjectRole.OWNER);
            Normalized n = finalizeNormalizedInTx(projectId, null, pre, actor);
            String id = "urn:model-connection:" + UUID.randomUUID();
            Instant now = Instant.now();
            String hash = configHash(n);
            jdbc.update(
                "INSERT INTO ai_model_connections (id,project_id,name,provider_kind,endpoint,model_name,credential_alias,timeout_seconds,environment_scope,temperature,max_output_tokens,retry_count,fallback_connection_id,revision_number,capabilities_json,configuration_sha256,status,created_by,created_at,updated_by,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,1,'{}',?,?,?,?,?,?)",
                id, projectId, n.name(), n.provider(), n.endpoint(), n.modelName(), n.alias(), n.timeoutSeconds(),
                n.environmentScope(), n.temperature(), n.maxOutputTokens(), n.retryCount(), n.fallbackConnectionId(),
                hash, n.status(), actor.id(), offset(now), actor.id(), offset(now)
            );
            audit.record(projectId, "semantic.model-connection.created", actor.id(), id, null,
                "Created governed model connection " + n.provider() + " scope=" + n.environmentScope() + "; secret values were not persisted");
            return required(id, actor);
        });
    }

    public ModelConnection update(
        String id, String name, String providerKind, String endpoint, String modelName, String credentialAlias,
        int timeoutSeconds, double temperature, int maxOutputTokens, int retryCount, String fallbackConnectionId,
        String environmentScope, String status, Actor actor
    ) {
        ModelConnection initial = required(id, actor);
        access.requireRole(initial.projectId(), actor, ProjectRole.OWNER);
        Normalized pre = normalizePreTx(
            id, name, providerKind, endpoint, modelName, credentialAlias,
            timeoutSeconds, temperature, maxOutputTokens, retryCount, fallbackConnectionId,
            environmentScope, status
        );
        return inTx(() -> {
            ModelConnection current = required(id, actor);
            access.requireRole(current.projectId(), actor, ProjectRole.OWNER);
            Normalized n = finalizeNormalizedInTx(current.projectId(), id, pre, actor);
            String hash = configHash(n);
            jdbc.update(
                "UPDATE ai_model_connections SET name=?,provider_kind=?,endpoint=?,model_name=?,credential_alias=?,timeout_seconds=?,environment_scope=?,temperature=?,max_output_tokens=?,retry_count=?,fallback_connection_id=?,revision_number=revision_number+1,configuration_sha256=?,capabilities_json='{}',status=?,updated_by=?,updated_at=? WHERE id=?",
                n.name(), n.provider(), n.endpoint(), n.modelName(), n.alias(), n.timeoutSeconds(), n.environmentScope(),
                n.temperature(), n.maxOutputTokens(), n.retryCount(), n.fallbackConnectionId(), hash, n.status(),
                actor.id(), offset(Instant.now()), id
            );
            audit.record(current.projectId(), "semantic.model-connection.updated", actor.id(), id, null,
                "Created model connection configuration revision " + (current.revisionNumber() + 1));
            return required(id, actor);
        });
    }

    @Transactional
    public ModelConnection archive(String id, Actor actor) {
        ModelConnection current = required(id, actor);
        access.requireRole(current.projectId(), actor, ProjectRole.OWNER);
        jdbc.update("UPDATE ai_model_connections SET status='ARCHIVED',updated_by=?,updated_at=? WHERE id=?",
            actor.id(), offset(Instant.now()), id);
        audit.record(current.projectId(), "semantic.model-connection.archived", actor.id(), id, null,
            "Archived model connection");
        return required(id, actor);
    }

    public ModelConnectionTest test(String id, Actor actor) {
        ModelConnection connection = required(id, actor);
        access.requireRole(connection.projectId(), actor, ProjectRole.OWNER);
        if (!"ACTIVE".equals(connection.status())) throw invalid("Model connection must be active to test");
        long started = System.nanoTime();
        String status = "SUCCEEDED", category = null, error = "", sha = null, responseModel = null;
        Integer httpStatus = null;
        int input = 0, output = 0;
        Map<String, Object> capabilities = new LinkedHashMap<>();
        if ("LOCAL_DETERMINISTIC".equals(connection.providerKind())) {
            sha = fingerprint("local-deterministic|" + connection.modelName());
            responseModel = connection.modelName();
            capabilities = Map.of("chat", true, "usage", false, "deterministic", true);
        } else {
            try {
                ModelHttpResult result = invoke(currentBinding(connection), "You are a connection probe.", "Reply with exactly OK.", 256, 0, actor);
                httpStatus = result.httpStatus();
                sha = result.responseSha256();
                responseModel = result.responseModel();
                input = result.inputTokens();
                output = result.outputTokens();
                capabilities = protocolCapabilities(connection.providerKind(), true, input + output > 0);
            } catch (ModelCallFailure failure) {
                status = "FAILED";
                httpStatus = failure.httpStatus();
                category = failure.category();
                error = safe(failure);
                capabilities = protocolCapabilities(connection.providerKind(), false, false);
            }
        }
        long latency = elapsed(started);
        String testId = "urn:model-connection-test:" + UUID.randomUUID();
        Instant now = Instant.now();
        String capabilityJson = write(capabilities);
        jdbc.update(
            "INSERT INTO ai_model_connection_tests (id,connection_id,status,http_status,latency_ms,response_sha256,response_model,input_tokens,output_tokens,capabilities_json,error_category,error_summary,tested_by,tested_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            testId, id, status, httpStatus, latency, sha, responseModel, input, output, capabilityJson, category, error, actor.id(), offset(now)
        );
        jdbc.update("UPDATE ai_model_connections SET capabilities_json=?,updated_by=?,updated_at=? WHERE id=?",
            capabilityJson, actor.id(), offset(now), id);
        audit.record(connection.projectId(), "semantic.model-connection.tested", actor.id(), testId, null,
            "Model connection test " + status.toLowerCase(Locale.ROOT) + " model=" + text(responseModel) + "; prompts, responses and secrets were not persisted");
        return new ModelConnectionTest(testId, id, status, httpStatus, latency, sha, responseModel, input, output, capabilities, category, error, actor.id(), now);
    }

    public List<ModelConnectionTest> tests(String id, int limit, Actor actor) {
        ModelConnection connection = required(id, actor);
        access.requireRole(connection.projectId(), actor, ProjectRole.OWNER);
        if (limit < 1 || limit > 200) throw invalid("Model connection test history limit must be between 1 and 200");
        return jdbc.query(testSelect() + " WHERE connection_id=? ORDER BY tested_at DESC,id DESC LIMIT ?", this::mapTest, id, limit);
    }

    public ModelRuntimeBinding currentBinding(String id, Actor actor) {
        return currentBinding(connection(id, actor));
    }

    static ModelRuntimeBinding currentBinding(ModelConnection c) {
        return new ModelRuntimeBinding(
            c.id(), c.providerKind(), c.endpoint(), c.modelName(), c.credentialAlias(),
            c.environmentScope(), c.timeoutSeconds(), c.temperature(), c.maxOutputTokens(), c.retryCount()
        );
    }

    /** Executes a governed, project-scoped structured generation for ontology/document proposal drafting. */
    public StructuredGenerationResult generateStructured(String projectId, String connectionId, String system, String user, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        ModelConnection connection;
        if (!text(connectionId).isBlank()) {
            connection = required(connectionId, actor);
            if (!projectId.equals(connection.projectId())) throw invalid("Model connection belongs to another project");
        } else {
            connection = jdbc.query(
                    select() + " WHERE project_id=? AND status='ACTIVE' ORDER BY CASE WHEN provider_kind='LOCAL_DETERMINISTIC' THEN 1 ELSE 0 END,updated_at DESC,id",
                    (rs, row) -> map(rs, row, actor), projectId)
                .stream()
                .findFirst()
                .orElseThrow(() -> invalid("No active model connection is available; deterministic ontology suggestions will be used"));
        }
        if (!"ACTIVE".equals(connection.status())) throw invalid("Model connection must be active");
        if ("LOCAL_DETERMINISTIC".equals(connection.providerKind())) {
            throw invalid("Selected connection is deterministic; external generation was not attempted");
        }
        ModelRuntimeBinding binding = currentBinding(connection);
        RuntimeException finalFailure = null;
        for (int attempt = 1; attempt <= Math.max(1, binding.retryCount() + 1); attempt++) {
            long started = System.nanoTime();
            String requestHash = fingerprint(binding.modelName() + "|" + system + "|" + user);
            try {
                ModelHttpResult result = invoke(binding, system, user, binding.maxOutputTokens(), binding.temperature(), actor);
                return new StructuredGenerationResult(
                    result.answer(), binding.connectionId(), result.responseModel(), connection.configurationSha256(),
                    result.inputTokens(), result.outputTokens(), elapsed(started), requestHash, result.responseSha256(), attempt
                );
            } catch (ModelCallFailure failure) {
                finalFailure = invalid("Structured model generation failed: " + safe(failure));
                if (!failure.retryable()) break;
            }
        }
        throw finalFailure == null ? invalid("Structured model generation failed") : finalFailure;
    }

    private Map<String, Object> protocolCapabilities(String provider, boolean chat, boolean usage) {
        boolean anthropic = "ANTHROPIC".equals(provider);
        return Map.of("chat", chat, "usage", usage, "openaiCompatible", !anthropic,
            "protocol", anthropic ? "ANTHROPIC_MESSAGES" : "OPENAI_CHAT_COMPLETIONS");
    }

    private ModelHttpResult invoke(ModelRuntimeBinding binding, String system, String user, int maxTokens, double temperature, Actor actor)
        throws ModelCallFailure {
        try {
            URI uri = completionUri(binding.endpoint(), binding.providerKind());
            validateRemote(uri, !text(binding.credentialAlias()).isBlank());
            boolean anthropic = "ANTHROPIC".equals(binding.providerKind());
            boolean openai = "OPENAI".equals(binding.providerKind());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", binding.modelName());
            body.put("messages", anthropic
                ? List.of(Map.of("role", "user", "content", user))
                : List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
            body.put(openai ? "max_completion_tokens" : "max_tokens", maxTokens);
            if (anthropic) body.put("system", system);
            if (!openai && !anthropic) body.put("temperature", temperature);
            HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(binding.timeoutSeconds()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(write(body), StandardCharsets.UTF_8));
            if (anthropic) request.header("anthropic-version", "2023-06-01");
            if (!text(binding.credentialAlias()).isBlank()) {
                String secret = secrets.resolve(actor.tenantId(), actor.organizationId(), binding.credentialAlias());
                request.header(anthropic ? "x-api-key" : "Authorization", anthropic ? secret : "Bearer " + secret);
            }
            HttpResponse<java.io.InputStream> response;
            try (var ignored = io.ontogate.ontology.connector.NetworkAddressGuard.enterPublicOnlyScope(!allowPrivateNetwork)) {
                response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            }
            byte[] responseBytes;
            try (java.io.InputStream in = response.body()) {
                responseBytes = in.readNBytes(1_048_577);
            }
            if (responseBytes.length > 1_048_576) {
                throw new ModelCallFailure("RESPONSE_TOO_LARGE", "Model response exceeds the configured safety limit", response.statusCode(), false);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                boolean retryable = response.statusCode() >= 500 || response.statusCode() == 429;
                throw new ModelCallFailure(retryable ? "REMOTE_RETRYABLE" : "REMOTE_REJECTED",
                    "Model endpoint returned HTTP " + response.statusCode(), response.statusCode(), retryable);
            }
            JsonNode root;
            try {
                root = json.readTree(responseBytes);
            } catch (Exception malformed) {
                throw new ModelCallFailure("INVALID_RESPONSE", "Model response is not valid JSON", response.statusCode(), false);
            }
            String completion = root == null ? "" : root.at(anthropic ? "/stop_reason" : "/choices/0/finish_reason").asText("");
            if (Set.of("length", "max_tokens", "model_context_window_exceeded").contains(completion)) {
                throw new ModelCallFailure("OUTPUT_TRUNCATED", "Model output did not complete", response.statusCode(), false);
            }
            if (Set.of("tool_calls", "function_call", "tool_use", "content_filter", "refusal").contains(completion)) {
                throw new ModelCallFailure("UNSUPPORTED_OUTPUT", "Model response is not a completed text answer", response.statusCode(), false);
            }
            if (!completion.isBlank() && !(anthropic ? Set.of("end_turn", "stop_sequence") : Set.of("stop")).contains(completion)) {
                throw new ModelCallFailure("UNSUPPORTED_OUTPUT", "Model completion reason is not a completed text turn", response.statusCode(), false);
            }
            String answer = "";
            if (root != null && anthropic) {
                StringBuilder joined = new StringBuilder();
                for (JsonNode block : root.path("content")) {
                    if ("text".equals(block.path("type").asText()) && block.path("text").isTextual()) {
                        joined.append(block.path("text").asText());
                    }
                }
                answer = joined.toString().trim();
            } else if (root != null && root.at("/choices/0/message/content").isTextual()) {
                answer = root.at("/choices/0/message/content").asText().trim();
            }
            if (answer.isBlank()) {
                throw new ModelCallFailure("INVALID_RESPONSE", "Model response does not contain usable text content", response.statusCode(), false);
            }
            return new ModelHttpResult(
                answer,
                root.path("model").asText(binding.modelName()),
                root.at(anthropic ? "/usage/input_tokens" : "/usage/prompt_tokens").asInt(0),
                root.at(anthropic ? "/usage/output_tokens" : "/usage/completion_tokens").asInt(0),
                response.statusCode(),
                fingerprint(responseBytes)
            );
        } catch (ModelCallFailure failure) {
            throw failure;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new ModelCallFailure("INTERRUPTED", "Model request was interrupted", null, false);
        } catch (AccessDeniedException failure) {
            throw new ModelCallFailure("CONFIGURATION", failure.getMessage(), null, false);
        } catch (Exception failure) {
            throw new ModelCallFailure("NETWORK_OR_PROTOCOL", "Model network or protocol request failed", null, true);
        }
    }

    private Normalized normalizePreTx(
        String selfId, String name, String providerKind, String endpoint, String modelName,
        String alias, int timeout, double temperature, int maxTokens, int retries, String fallback,
        String environment, String status
    ) {
        String provider = allowed(providerKind, PROVIDERS, "model provider");
        String nextStatus = allowed(status, STATUSES, "model connection status");
        String scope = allowed(text(environment).isBlank() ? "PRODUCTION_ELIGIBLE" : environment, ENVIRONMENTS, "environment scope");
        String normalizedEndpoint = blank(endpoint);
        String normalizedAlias = blank(alias);
        String normalizedName = required(name, "Connection name");
        String normalizedModel = required(modelName, "Model name");
        if (timeout < 1 || timeout > 300) throw invalid("Model timeout must be between 1 and 300 seconds");
        if (temperature < 0 || temperature > 2) throw invalid("Temperature must be between 0 and 2");
        if (maxTokens == 0) maxTokens = 600;
        if (maxTokens < 1 || maxTokens > 32768) throw invalid("Maximum output tokens must be between 1 and 32768");
        if (retries < 0 || retries > 3) throw invalid("Retry count must be between 0 and 3");
        if (!"LOCAL_DETERMINISTIC".equals(provider)) {
            try {
                URI uri = completionUri(required(normalizedEndpoint, "Model endpoint"), provider);
                validateRemote(uri, normalizedAlias != null);
                if (Set.of("OPENAI", "ANTHROPIC").contains(provider)) normalizedEndpoint = uri.toString();
            } catch (IllegalArgumentException error) {
                throw invalid("Model endpoint must be a valid HTTP(S) URL");
            }
            if (!"OLLAMA_COMPATIBLE".equals(provider) && normalizedAlias == null) {
                throw invalid("Credential alias is required for an external model connection");
            }
        } else {
            normalizedEndpoint = null;
            normalizedAlias = null;
            scope = "DEV_ONLY";
        }
        String fallbackId = blank(fallback);
        if (fallbackId != null && fallbackId.equals(selfId)) {
            throw invalid("A model connection cannot fall back to itself");
        }
        return new Normalized(normalizedName, provider, normalizedEndpoint, normalizedModel, normalizedAlias,
            timeout, temperature, maxTokens, retries, fallbackId, scope, nextStatus);
    }

    private Normalized finalizeNormalizedInTx(String projectId, String selfId, Normalized pre, Actor actor) {
        String normalizedAlias = pre.alias();
        if (normalizedAlias != null) {
            normalizedAlias = io.ontogate.ontology.connector.CredentialAliasPolicy.requireAuthorized(
                jdbc, normalizedAlias, actor, deploymentMode
            );
        }
        String fallbackId = pre.fallbackConnectionId();
        if (fallbackId != null) {
            if (fallbackId.equals(selfId)) throw invalid("A model connection cannot fall back to itself");
            ModelConnection fallbackConnection = jdbc.query(
                select() + " WHERE id=? AND project_id=?", (rs, row) -> map(rs, row, actor), fallbackId, projectId
            ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Resource not found"));
            if (!"ACTIVE".equals(fallbackConnection.status())) throw invalid("Fallback model connection must be active");
        }
        return new Normalized(pre.name(), pre.provider(), pre.endpoint(), pre.modelName(), normalizedAlias,
            pre.timeoutSeconds(), pre.temperature(), pre.maxOutputTokens(), pre.retryCount(), fallbackId,
            pre.environmentScope(), pre.status());
    }

    private ModelConnection redact(ModelConnection v) {
        return new ModelConnection(
            v.id(), v.projectId(), v.name(), v.providerKind(), v.endpoint(), v.modelName(),
            null, false, v.timeoutSeconds(), v.temperature(), v.maxOutputTokens(), v.retryCount(),
            v.fallbackConnectionId(), v.environmentScope(), v.revisionNumber(), v.capabilities(),
            v.configurationSha256(), v.status(), v.createdBy(), v.createdAt(), v.updatedBy(), v.updatedAt()
        );
    }

    private ModelConnection required(String id, Actor actor) {
        return jdbc.query(select() + " WHERE id=?", (rs, row) -> map(rs, row, actor), id)
            .stream()
            .findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Resource not found"));
    }

    private ModelConnection map(ResultSet rs, int row, Actor actor) throws SQLException {
        String alias = rs.getString("credential_alias");
        boolean configured = alias != null && secrets.isConfigured(actor.tenantId(), actor.organizationId(), alias);
        return new ModelConnection(
            rs.getString("id"), rs.getString("project_id"), rs.getString("name"), rs.getString("provider_kind"),
            rs.getString("endpoint"), rs.getString("model_name"), alias, configured,
            rs.getInt("timeout_seconds"), rs.getDouble("temperature"), rs.getInt("max_output_tokens"),
            rs.getInt("retry_count"), rs.getString("fallback_connection_id"), rs.getString("environment_scope"),
            rs.getInt("revision_number"), readMap(rs.getString("capabilities_json")),
            rs.getString("configuration_sha256"), rs.getString("status"),
            rs.getString("created_by"), instant(rs, "created_at"), rs.getString("updated_by"), instant(rs, "updated_at")
        );
    }

    private ModelConnectionTest mapTest(ResultSet rs, int row) throws SQLException {
        return new ModelConnectionTest(
            rs.getString("id"), rs.getString("connection_id"), rs.getString("status"),
            (Integer) rs.getObject("http_status"), rs.getLong("latency_ms"), rs.getString("response_sha256"),
            rs.getString("response_model"), rs.getInt("input_tokens"), rs.getInt("output_tokens"),
            readMap(rs.getString("capabilities_json")), rs.getString("error_category"), rs.getString("error_summary"),
            rs.getString("tested_by"), instant(rs, "tested_at")
        );
    }

    private static String select() {
        return "SELECT id,project_id,name,provider_kind,endpoint,model_name,credential_alias,timeout_seconds,temperature,max_output_tokens,retry_count,fallback_connection_id,environment_scope,revision_number,capabilities_json,configuration_sha256,status,created_by,created_at,updated_by,updated_at FROM ai_model_connections";
    }

    private static String testSelect() {
        return "SELECT id,connection_id,status,http_status,latency_ms,response_sha256,response_model,input_tokens,output_tokens,capabilities_json,error_category,error_summary,tested_by,tested_at FROM ai_model_connection_tests";
    }

    private URI completionUri(String value, String provider) {
        URI uri = URI.create(required(value, "Model endpoint")).normalize();
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw invalid("Model endpoint must not contain query, fragment or user info");
        }
        String path = text(uri.getPath()).replaceAll("/+$", "");
        String target = "ANTHROPIC".equals(provider) ? "/messages" : "/chat/completions";
        if (path.endsWith(target)) return URI.create(uri.toString().replaceAll("/+$", ""));
        if (path.isBlank() && Set.of("OPENAI", "ANTHROPIC").contains(provider)) path = "/v1";
        try {
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), path + target, null, null);
        } catch (Exception e) {
            throw invalid("Model endpoint must be a valid HTTP(S) URL");
        }
    }

    private void validateRemote(URI uri, boolean hasCredentials) {
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalid("Model endpoint must be an HTTP(S) URL without query, fragment or user info");
        }
        boolean strictHttps = !allowPrivateNetwork || (hasCredentials && "PRODUCTION".equalsIgnoreCase(deploymentMode));
        io.ontogate.ontology.connector.NetworkAddressGuard.verifyHttpUri(uri, allowPrivateNetwork, strictHttps, "Model endpoint");
    }

    private String configHash(Normalized n) {
        return fingerprint(write(Map.of(
            "provider", n.provider(), "endpoint", text(n.endpoint()), "model", n.modelName(),
            "alias", text(n.alias()), "timeout", n.timeoutSeconds(), "temperature", n.temperature(),
            "maxOutputTokens", n.maxOutputTokens(), "retryCount", n.retryCount(),
            "fallback", text(n.fallbackConnectionId()), "environment", n.environmentScope()
        )));
    }

    private Map<String, Object> readMap(String value) {
        try {
            return text(value).isBlank() ? Map.of() : json.readValue(value, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String fingerprint(String value) {
        return fingerprint(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String fingerprint(byte[] value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String safe(Throwable error) {
        String value = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        value = value.replaceAll("(?i)(password|token|secret|authorization|credential|api[_ -]?key)\\s*[:=]\\s*[^,;\\s]+", "$1=[REDACTED]");
        return value.substring(0, Math.min(500, value.length()));
    }

    private static String allowed(String value, Set<String> allowed, String label) {
        String normalized = text(value).toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) throw invalid("Unsupported " + label + ": " + value);
        return normalized;
    }

    private static String required(String value, String label) {
        if (text(value).isBlank()) throw invalid(label + " is required");
        return text(value);
    }

    private static String blank(String value) {
        return text(value).isBlank() ? null : text(value);
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static long elapsed(long started) {
        return Math.max(1, (System.nanoTime() - started) / 1_000_000);
    }

    private static AccessDeniedException invalid(String value) {
        return new AccessDeniedException(422, value);
    }

    private static OffsetDateTime offset(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private record Normalized(
        String name, String provider, String endpoint, String modelName, String alias,
        int timeoutSeconds, double temperature, int maxOutputTokens, int retryCount,
        String fallbackConnectionId, String environmentScope, String status
    ) {}

    private record ModelHttpResult(
        String answer, String responseModel, int inputTokens, int outputTokens, int httpStatus, String responseSha256
    ) {}

    private static final class ModelCallFailure extends Exception {
        private final String category;
        private final Integer httpStatus;
        private final boolean retryable;

        ModelCallFailure(String category, String message, Integer httpStatus, boolean retryable) {
            super(message);
            this.category = category;
            this.httpStatus = httpStatus;
            this.retryable = retryable;
        }

        String category() { return category; }
        Integer httpStatus() { return httpStatus; }
        boolean retryable() { return retryable; }
    }

    public record StructuredGenerationResult(
        String answer, String connectionId, String modelName, String configurationSha256,
        int inputTokens, int outputTokens, long latencyMs, String requestSha256, String responseSha256, int attemptNumber
    ) {}
}
