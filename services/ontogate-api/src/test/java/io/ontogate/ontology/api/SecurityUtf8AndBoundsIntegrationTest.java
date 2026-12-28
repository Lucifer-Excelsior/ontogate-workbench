// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import io.ontogate.ontology.operations.StorageReconciliationService;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "management.server.port=0"
)
@ActiveProfiles("test")
class SecurityUtf8AndBoundsIntegrationTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired StorageReconciliationService reconciliationService;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private String baseUrl() {
        return "http://127.0.0.1:" + port + "/api/v1";
    }

    private HttpResponse<String> sendJson(String method, String path, String actorId, String body, Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + path))
            .timeout(Duration.ofSeconds(30));
        if (actorId != null) {
            builder.header("X-Actor-Id", actorId);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(builder::header);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void preservesChineseDocumentTitleInRawMultipartWithoutPerPartCharset() throws Exception {
        String owner = "urn:user:utf8-upload-" + UUID.randomUUID();
        String ns = "https://example.org/utf8-upload-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        HttpResponse<String> projResp = sendJson(
            "POST", "/projects", owner,
            json.writeValueAsString(Map.of("name", "中文规范项目", "baseIri", ns, "defaultLanguage", "zh-CN")),
            Map.of()
        );
        assertThat(projResp.statusCode()).isEqualTo(201);
        String projectId = json.readTree(projResp.body()).path("id").asText();

        // Build raw multipart/form-data body WITHOUT per-part Content-Type / charset=UTF-8 (mirrors browser FormData)
        String boundary = "----OntoGateUtf8Boundary" + UUID.randomUUID().toString().replace("-", "");
        String expectedTitle = "中文临床规范标题";
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Disposition: form-data; name=\"title\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write(expectedTitle.getBytes(StandardCharsets.UTF_8));
        payload.write(("\r\n--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Disposition: form-data; name=\"language\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write("zh-CN".getBytes(StandardCharsets.UTF_8));
        payload.write(("\r\n--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Disposition: form-data; name=\"file\"; filename=\"中文测试.md\"\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Type: text/markdown\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write("# 中文临床规范\n\n医疗设备包含序列号。\n".getBytes(StandardCharsets.UTF_8));
        payload.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest uploadReq = HttpRequest.newBuilder(URI.create(baseUrl() + "/projects/" + enc(projectId) + "/documents"))
            .timeout(Duration.ofSeconds(30))
            .header("X-Actor-Id", owner)
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload.toByteArray()))
            .build();
        HttpResponse<String> uploadResp = http.send(uploadReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(uploadResp.statusCode()).isEqualTo(201);
        JsonNode uploaded = json.readTree(uploadResp.body());
        assertThat(uploaded.at("/asset/title").asText()).isEqualTo(expectedTitle);
        assertThat(uploaded.at("/asset/fileName").asText()).isEqualTo("中文测试.md");

        String docId = uploaded.at("/asset/id").asText();
        HttpResponse<String> detailResp = sendJson("GET", "/documents/" + enc(docId), owner, null, Map.of());
        assertThat(detailResp.statusCode()).isEqualTo(200);
        assertThat(json.readTree(detailResp.body()).at("/asset/title").asText()).isEqualTo(expectedTitle);
    }

    @Test
    void preservesMultipleDomainAndRangeAxiomsAndBlocksUndeclaredClassesInDocumentCandidates() throws Exception {
        String owner = "urn:user:doc-multi-" + UUID.randomUUID();
        String ns = "https://example.org/doc-multi-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode proj = json.readTree(sendJson(
            "POST", "/projects", owner,
            json.writeValueAsString(Map.of("name", "Multi Domain Doc Test", "baseIri", ns, "defaultLanguage", "en")),
            Map.of()
        ).body());
        String projectId = proj.path("id").asText();

        String boundary = "----OntoGateMultiBoundary" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Disposition: form-data; name=\"title\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write("Multi Domain Spec".getBytes(StandardCharsets.UTF_8));
        payload.write(("\r\n--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Disposition: form-data; name=\"file\"; filename=\"spec.md\"\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write("Content-Type: text/markdown\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        payload.write("# Equipment\n\nDevice contains Sensor.\n".getBytes(StandardCharsets.UTF_8));
        payload.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpResponse<String> uploadResp = http.send(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/projects/" + enc(projectId) + "/documents"))
                .header("X-Actor-Id", owner)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload.toByteArray()))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        assertThat(uploadResp.statusCode()).isEqualTo(201);
        String docId = json.readTree(uploadResp.body()).at("/asset/id").asText();
        assertThat(sendJson("POST", "/documents/" + enc(docId) + "/parse-runs", owner, null, Map.of()).statusCode()).isEqualTo(200);

        HttpResponse<String> batchResp = sendJson("POST", "/documents/" + enc(docId) + "/extraction-batches", owner, "{}", Map.of());
        assertThat(batchResp.statusCode()).isEqualTo(201);
        JsonNode batch = json.readTree(batchResp.body());
        String batchId = batch.at("/batch/id").asText();

        // Accept all CLASS candidates and find the OBJECT_PROPERTY candidate
        String objPropCandId = null;
        String propIri = null;
        java.util.List<String> acceptedClassIris = new java.util.ArrayList<>();
        for (JsonNode cand : batch.path("candidates")) {
            String type = cand.path("candidateType").asText();
            if ("CLASS".equals(type)) {
                assertThat(sendJson(
                    "PATCH", "/document-candidates/" + enc(cand.path("id").asText()) + "/decision", owner,
                    json.writeValueAsString(Map.of("decision", "ACCEPTED", "reason", "accept class")),
                    Map.of()
                ).statusCode()).isEqualTo(200);
                acceptedClassIris.add(cand.path("proposedIri").asText());
            } else if ("OBJECT_PROPERTY".equals(type)) {
                objPropCandId = cand.path("id").asText();
                propIri = cand.path("proposedIri").asText();
            }
        }
        assertThat(objPropCandId).isNotNull();
        assertThat(acceptedClassIris.size()).isGreaterThanOrEqualTo(3);
        String classA = acceptedClassIris.get(0);
        String classB = acceptedClassIris.get(1);
        String rangeC = acceptedClassIris.get(2);

        // 1) Patch OBJECT_PROPERTY with 2 ObjectPropertyDomain axioms where the 2nd references an undeclared GhostClass -> MUST be blocked (NOT silently dropped!)
        List<Map<String, Object>> ghostOps = List.of(
            Map.of("op", "createEntity", "entityType", "ObjectProperty", "iri", propIri),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ObjectPropertyDomain", "property", propIri, "domain", classA)),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ObjectPropertyDomain", "property", propIri, "domain", ns + "GhostSecondDomain")),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ObjectPropertyRange", "property", propIri, "range", rangeC))
        );
        assertThat(sendJson(
            "PATCH", "/document-candidates/" + enc(objPropCandId) + "/decision", owner,
            json.writeValueAsString(Map.of("decision", "ACCEPTED", "reason", "ghost domain probe", "operations", ghostOps)),
            Map.of()
        ).statusCode()).isEqualTo(200);

        HttpResponse<String> ghostPre = sendJson("POST", "/document-extraction-batches/" + enc(batchId) + "/preflight", owner, null, Map.of());
        assertThat(ghostPre.statusCode()).isEqualTo(200);
        assertThat(json.readTree(ghostPre.body()).path("valid").asBoolean()).isFalse();
        assertThat(sendJson("POST", "/document-extraction-batches/" + enc(batchId) + "/apply", owner, null, Map.of()).statusCode()).isEqualTo(422);

        // 2) Patch OBJECT_PROPERTY with 2 declared ObjectPropertyDomain axioms -> MUST pass preflight and persist BOTH domains!
        List<Map<String, Object>> validMultiOps = List.of(
            Map.of("op", "createEntity", "entityType", "ObjectProperty", "iri", propIri),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ObjectPropertyDomain", "property", propIri, "domain", classA)),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ObjectPropertyDomain", "property", propIri, "domain", classB)),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ObjectPropertyRange", "property", propIri, "range", rangeC))
        );
        assertThat(sendJson(
            "PATCH", "/document-candidates/" + enc(objPropCandId) + "/decision", owner,
            json.writeValueAsString(Map.of("decision", "ACCEPTED", "reason", "valid dual domain", "operations", validMultiOps)),
            Map.of()
        ).statusCode()).isEqualTo(200);

        HttpResponse<String> validPre = sendJson("POST", "/document-extraction-batches/" + enc(batchId) + "/preflight", owner, null, Map.of());
        assertThat(validPre.statusCode()).isEqualTo(200);
        assertThat(json.readTree(validPre.body()).path("valid").asBoolean()).isTrue();
        assertThat(sendJson("POST", "/document-extraction-batches/" + enc(batchId) + "/apply", owner, null, Map.of()).statusCode()).isEqualTo(200);

        HttpResponse<String> exportResp = sendJson("GET", "/projects/" + enc(projectId) + "/exports?format=TURTLE", owner, null, Map.of());
        assertThat(exportResp.statusCode()).isEqualTo(200);
        String turtle = exportResp.body();
        assertThat(turtle).contains("rdfs:domain");
        assertThat(turtle).contains(classA.substring(ns.length())).contains(classB.substring(ns.length()));
    }

    @Test
    void enforcesUniform404CrossReferenceOraclesCsrfHeaderBoundaryActorEnforcementGspSmugglingAndMockPrimitives() throws Exception {
        String ownerA = "urn:user:sec-boundary-a-" + UUID.randomUUID();
        String ownerB = "urn:user:sec-boundary-b-" + UUID.randomUUID();
        String nsA = "https://example.org/sec-a-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String nsB = "https://example.org/sec-b-" + UUID.randomUUID().toString().substring(0, 6) + "#";

        // Static governance catalog endpoints require actor header when require-actor-header=true
        assertThat(sendJson("GET", "/connector-registry/manifests", null, null, Map.of()).statusCode()).isEqualTo(401);
        assertThat(sendJson("GET", "/connector-registry/manifests/POSTGRESQL", null, null, Map.of()).statusCode()).isEqualTo(401);
        assertThat(sendJson("GET", "/quality-rules", null, null, Map.of()).statusCode()).isEqualTo(401);
        assertThat(sendJson("GET", "/connector-registry/manifests", ownerA, null, Map.of()).statusCode()).isEqualTo(200);
        assertThat(sendJson("GET", "/quality-rules", ownerA, null, Map.of()).statusCode()).isEqualTo(200);

        // Spoofed Origin + X-Forwarded-Host must return 403
        HttpResponse<String> csrfResp = sendJson(
            "POST", "/projects", ownerA,
            json.writeValueAsString(Map.of("name", "Spoofed Origin Project", "baseIri", nsA, "defaultLanguage", "en")),
            Map.of("Origin", "http://evil.example", "X-Forwarded-Host", "evil.example", "X-Forwarded-Proto", "http")
        );
        assertThat(csrfResp.statusCode()).isEqualTo(403);

        JsonNode projA = json.readTree(sendJson(
            "POST", "/projects", ownerA,
            json.writeValueAsString(Map.of("name", "Project A", "baseIri", nsA, "defaultLanguage", "en")),
            Map.of()
        ).body());
        String pidA = projA.path("id").asText();

        JsonNode projB = json.readTree(sendJson(
            "POST", "/projects", ownerB,
            json.writeValueAsString(Map.of("name", "Project B", "baseIri", nsB, "defaultLanguage", "en")),
            Map.of()
        ).body());
        String pidB = projB.path("id").asText();
        String revB = projB.path("revision").asText();

        // Seed foreign project B with: (1) an unlabeled class -> quality finding, (2) a review, (3) a model connection
        HttpResponse<String> csB = sendJson(
            "POST", "/projects/" + enc(pidB) + "/changesets", ownerB,
            json.writeValueAsString(Map.of(
                "specVersion", "0.1",
                "id", "urn:changeset:sec-b-" + UUID.randomUUID(),
                "projectId", pidB,
                "baseRevision", revB,
                "source", Map.of("kind", "human", "actorId", ownerB),
                "createdAt", java.time.Instant.now().toString(),
                "message", "Add unlabeled class for quality finding",
                "operations", List.of(Map.of("op", "createEntity", "entityType", "Class", "iri", nsB + "UnlabeledClass"))
            )),
            Map.of()
        );
        assertThat(csB.statusCode()).isEqualTo(201);
        String revB2 = json.readTree(csB.body()).path("revision").asText();

        HttpResponse<String> qRunB = sendJson("POST", "/projects/" + enc(pidB) + "/quality-runs", ownerB, null, Map.of());
        assertThat(qRunB.statusCode()).isEqualTo(201);
        String foreignFindingId = json.readTree(qRunB.body()).at("/findings/0/id").asText();
        assertThat(foreignFindingId).isNotBlank();

        HttpResponse<String> revRespB = sendJson(
            "POST", "/projects/" + enc(pidB) + "/reviews", ownerB,
            json.writeValueAsString(Map.of("revision", revB2)),
            Map.of()
        );
        assertThat(revRespB.statusCode()).isEqualTo(201);
        String foreignReviewId = json.readTree(revRespB.body()).path("id").asText();

        HttpResponse<String> mcRespB = sendJson(
            "POST", "/projects/" + enc(pidB) + "/model-connections", ownerB,
            json.writeValueAsString(Map.of(
                "name", "Local Det B",
                "providerKind", "LOCAL_DETERMINISTIC",
                "modelName", "local-det",
                "timeoutSeconds", 30,
                "temperature", 0.0,
                "maxOutputTokens", 512,
                "retryCount", 0,
                "environmentScope", "DEV_ONLY"
            )),
            Map.of()
        );
        assertThat(mcRespB.statusCode()).isEqualTo(201);
        String foreignMcId = json.readTree(mcRespB.body()).path("id").asText();

        // Uniform 404 "Resource not found" across foreign-project vs nonexistent IDs
        HttpResponse<String> relForeign = sendJson(
            "POST", "/projects/" + enc(pidA) + "/releases", ownerA,
            json.writeValueAsString(Map.of("version", "1.0.0", "reviewId", foreignReviewId)),
            Map.of()
        );
        HttpResponse<String> relMissing = sendJson(
            "POST", "/projects/" + enc(pidA) + "/releases", ownerA,
            json.writeValueAsString(Map.of("version", "1.0.0", "reviewId", "urn:review:does-not-exist")),
            Map.of()
        );
        assertThat(relForeign.statusCode()).isEqualTo(404);
        assertThat(relMissing.statusCode()).isEqualTo(404);
        assertThat(json.readTree(relForeign.body()).path("detail").asText()).isEqualTo("Resource not found");
        assertThat(json.readTree(relMissing.body()).path("detail").asText()).isEqualTo("Resource not found");

        HttpResponse<String> mcForeign = sendJson(
            "POST", "/projects/" + enc(pidA) + "/model-connections", ownerA,
            json.writeValueAsString(Map.of(
                "name", "Conn A",
                "providerKind", "LOCAL_DETERMINISTIC",
                "modelName", "local-det",
                "timeoutSeconds", 30,
                "temperature", 0.0,
                "maxOutputTokens", 512,
                "retryCount", 0,
                "fallbackConnectionId", foreignMcId,
                "environmentScope", "DEV_ONLY"
            )),
            Map.of()
        );
        HttpResponse<String> mcMissing = sendJson(
            "POST", "/projects/" + enc(pidA) + "/model-connections", ownerA,
            json.writeValueAsString(Map.of(
                "name", "Conn A",
                "providerKind", "LOCAL_DETERMINISTIC",
                "modelName", "local-det",
                "timeoutSeconds", 30,
                "temperature", 0.0,
                "maxOutputTokens", 512,
                "retryCount", 0,
                "fallbackConnectionId", "urn:model-connection:does-not-exist",
                "environmentScope", "DEV_ONLY"
            )),
            Map.of()
        );
        assertThat(mcForeign.statusCode()).isEqualTo(404);
        assertThat(mcMissing.statusCode()).isEqualTo(404);
        assertThat(json.readTree(mcForeign.body()).path("detail").asText()).isEqualTo("Resource not found");
        assertThat(json.readTree(mcMissing.body()).path("detail").asText()).isEqualTo("Resource not found");

        HttpResponse<String> qfForeign = sendJson(
            "POST", "/projects/" + enc(pidA) + "/quality-repairs/preflight", ownerA,
            json.writeValueAsString(Map.of("findingIds", List.of(foreignFindingId))),
            Map.of()
        );
        HttpResponse<String> qfMissing = sendJson(
            "POST", "/projects/" + enc(pidA) + "/quality-repairs/preflight", ownerA,
            json.writeValueAsString(Map.of("findingIds", List.of("urn:quality-finding:does-not-exist"))),
            Map.of()
        );
        assertThat(qfForeign.statusCode()).isEqualTo(404);
        assertThat(qfMissing.statusCode()).isEqualTo(404);
        assertThat(json.readTree(qfForeign.body()).path("detail").asText()).isEqualTo("Resource not found");
        assertThat(json.readTree(qfMissing.body()).path("detail").asText()).isEqualTo("Resource not found");

        // GSP query parameter smuggling rejected with 422; clean param accepted with 200
        for (String badEndpoint : List.of(
            "http://127.0.0.1:9999/gsp?graph%3Dhttp://evil.example/g",
            "http://127.0.0.1:9999/gsp?foo=1%26graph=http://evil.example/g",
            "http://127.0.0.1:9999/gsp?foo=1%2526graph=http://evil.example/g",
            "http://127.0.0.1:9999/gsp?foo=1%3Bgraph=http://evil.example/g",
            "http://127.0.0.1:9999/gsp?+graph=http://evil.example/g",
            "http://127.0.0.1:9999/gsp?+default=true"
        )) {
            HttpResponse<String> gspResp = sendJson(
                "PUT", "/projects/" + enc(pidA) + "/materialization-graph-store", ownerA,
                json.writeValueAsString(Map.of(
                    "storeKind", "SPARQL_GSP",
                    "endpoint", badEndpoint,
                    "graphIri", "https://example.org/gsp-test/g",
                    "authType", "NONE"
                )),
                Map.of()
            );
            assertThat(gspResp.statusCode()).as("Expected 422 for smuggled GSP endpoint %s", badEndpoint).isEqualTo(422);
        }
        HttpResponse<String> gspGood = sendJson(
            "PUT", "/projects/" + enc(pidA) + "/materialization-graph-store", ownerA,
            json.writeValueAsString(Map.of(
                "storeKind", "SPARQL_GSP",
                "endpoint", "http://127.0.0.1:9999/gsp?dataset=clinical&timeout=30",
                "graphIri", "https://example.org/gsp-test/g",
                "authType", "NONE"
            )),
            Map.of()
        );
        assertThat(gspGood.statusCode()).isEqualTo(200);

        // MOCK data source bare JSON primitives rejected with 422 on POST & PUT
        for (String primitive : List.of("123", "42", "\"bare-string\"", "true", "null")) {
            HttpResponse<String> badMock = sendJson(
                "POST", "/data-sources", ownerA,
                json.writeValueAsString(Map.of(
                    "name", "Bad Mock " + UUID.randomUUID().toString().substring(0, 6),
                    "resourceType", "API",
                    "category", "TEST",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "primitive test",
                    "mockPayload", primitive
                )),
                Map.of()
            );
            assertThat(badMock.statusCode()).as("Expected 422 for MOCK primitive %s", primitive).isEqualTo(422);
            assertThat(json.readTree(badMock.body()).path("detail").asText())
                .isEqualTo("MOCK data source payload must be a JSON object or array of records");
        }
        HttpResponse<String> validMock = sendJson(
            "POST", "/data-sources", ownerA,
            json.writeValueAsString(Map.of(
                "name", "Good Mock " + UUID.randomUUID().toString().substring(0, 6),
                "resourceType", "API",
                "category", "TEST",
                "tags", List.of("mock"),
                "connectionMode", "MOCK",
                "endpoint", "",
                "description", "valid array",
                "mockPayload", "[{\"id\":1}]"
            )),
            Map.of()
        );
        assertThat(validMock.statusCode()).isEqualTo(201);
        String dsId = json.readTree(validMock.body()).path("id").asText();
        HttpResponse<String> badMockPut = sendJson(
            "PUT", "/data-sources/" + enc(dsId), ownerA,
            json.writeValueAsString(Map.of(
                "name", "Good Mock Updated",
                "resourceType", "API",
                "category", "TEST",
                "tags", List.of("mock"),
                "status", "ACTIVE",
                "connectionMode", "MOCK",
                "endpoint", "",
                "description", "primitive update",
                "mockPayload", "42"
            )),
            Map.of()
        );
        assertThat(badMockPut.statusCode()).isEqualTo(422);
        assertThat(json.readTree(badMockPut.body()).path("detail").asText())
            .isEqualTo("MOCK data source payload must be a JSON object or array of records");
    }

    @Test
    void enforcesStreaming413BodyBoundsAndSurfacesNewerTenantReconciliationInReadiness() throws Exception {
        String owner = "urn:user:bounds-test-" + UUID.randomUUID();
        String ns = "https://example.org/bounds-test-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode proj = json.readTree(sendJson(
            "POST", "/projects", owner,
            json.writeValueAsString(Map.of("name", "Bounds Project", "baseIri", ns, "defaultLanguage", "en")),
            Map.of()
        ).body());
        String pid = proj.path("id").asText();
        String rev = proj.path("revision").asText();

        // 1) 15.02 MiB RDF import returns HTTP 413 application/problem+json (not 422)
        String bigTurtle = "@prefix ex: <" + ns + "> . ex:Big a <http://www.w3.org/2002/07/owl#Class> . # "
            + "a".repeat(15 * 1024 * 1024 + 20_000);
        HttpResponse<String> bigImportResp = sendJson(
            "POST", "/projects/" + enc(pid) + "/imports", owner,
            json.writeValueAsString(Map.of("format", "TURTLE", "baseRevision", rev, "conflictPolicy", "MERGE", "content", bigTurtle)),
            Map.of()
        );
        assertThat(bigImportResp.statusCode()).isEqualTo(413);
        assertThat(bigImportResp.headers().firstValue("content-type").orElse("")).startsWith("application/problem+json");
        assertThat(json.readTree(bigImportResp.body()).path("status").asInt()).isEqualTo(413);

        // 2a) Content-Length >16 MiB JSON body rejected upfront with HTTP 413
        byte[] oversizedBytes = ("{\"name\":\"" + "b".repeat(16 * 1024 * 1024 + 4096) + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpRequest contentLengthReq = HttpRequest.newBuilder(URI.create(baseUrl() + "/projects"))
            .timeout(Duration.ofSeconds(30))
            .header("X-Actor-Id", owner)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(oversizedBytes))
            .build();
        HttpResponse<String> contentLengthResp = http.send(contentLengthReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(contentLengthResp.statusCode()).isEqualTo(413);
        assertThat(contentLengthResp.headers().firstValue("content-type").orElse("")).startsWith("application/problem+json");

        // 2b) Chunked >16 MiB JSON body (no Content-Length) aborted by JsonRequestSizeLimitFilter with HTTP 413
        HttpRequest chunkedReq = HttpRequest.newBuilder(URI.create(baseUrl() + "/projects"))
            .timeout(Duration.ofSeconds(30))
            .header("X-Actor-Id", owner)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(oversizedBytes)))
            .build();
        HttpResponse<String> chunkedResp = http.send(chunkedReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(chunkedResp.statusCode()).isEqualTo(413);
        assertThat(chunkedResp.headers().firstValue("content-type").orElse("")).startsWith("application/problem+json");

        // 3) Global reconciliation + newer tenant reconciliation both surfaced in /health/ready
        reconciliationService.reconcile();
        Thread.sleep(20);
        var tenantRec = reconciliationService.reconcileForTenant("urn:tenant:local", "urn:organization:local");

        HttpResponse<String> readyResp = sendJson("GET", "/health/ready", null, null, Map.of());
        assertThat(readyResp.statusCode()).isEqualTo(200);
        JsonNode reconMetrics = json.readTree(readyResp.body()).at("/components/storageReconciliation/metrics");
        assertThat(reconMetrics.has("projectCount")).isTrue();
        assertThat(reconMetrics.has("latestTenantReconciliationEpochSeconds")).isTrue();
        assertThat(reconMetrics.path("latestTenantReconciliationProjectCount").asLong()).isEqualTo(tenantRec.projectCount());
        assertThat(reconMetrics.path("latestTenantReconciliationConsistent").asLong())
            .isEqualTo("CONSISTENT".equals(tenantRec.status()) ? 1L : 0L);
    }

    @Test
    void localModeSuspendedOrganizationMemberCannotBypassViaClientOrganizationHeader() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String owner = "urn:user:local-susp-owner-" + tag;
        String suspendedUser = "urn:user:local-susp-member-" + tag;
        String ns = "https://example.org/local-susp-" + tag + "#";

        JsonNode proj = json.readTree(sendJson(
            "POST", "/projects", owner,
            json.writeValueAsString(Map.of("name", "Local Suspension Check", "baseIri", ns, "defaultLanguage", "en")),
            Map.of()
        ).body());
        String pid = proj.path("id").asText();

        assertThat(sendJson(
            "POST", "/projects/" + enc(pid) + "/members", owner,
            json.writeValueAsString(Map.of(
                "actorId", suspendedUser,
                "displayName", "Suspended Local Viewer",
                "roles", List.of("VIEWER")
            )),
            Map.of()
        ).statusCode()).isEqualTo(201);

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update(
            "INSERT INTO identity_users(id, email, display_name, auth_source, status, created_at, updated_at) VALUES (?, ?, ?, 'LOCAL', 'ACTIVE', ?, ?)",
            suspendedUser, "suspended-" + tag + "@example.invalid", "Suspended Local Viewer", now, now
        );
        jdbc.update(
            "INSERT INTO identity_organization_memberships(organization_id, user_id, status, joined_at) VALUES ('urn:organization:local', ?, 'SUSPENDED', ?)",
            suspendedUser, now
        );

        HttpResponse<String> withoutOverride = sendJson("GET", "/projects/" + enc(pid) + "/draft", suspendedUser, null, Map.of());
        assertThat(withoutOverride.statusCode()).isEqualTo(403);

        HttpResponse<String> withSpoofedOrgHeader = sendJson(
            "GET", "/projects/" + enc(pid) + "/draft", suspendedUser, null,
            Map.of("X-Organization-Id", "urn:organization:untrusted-override-" + tag)
        );
        assertThat(withSpoofedOrgHeader.statusCode())
            .as("LOCAL mode must bind suspension checks to urn:organization:local regardless of X-Organization-Id header")
            .isEqualTo(403);
        assertThat(json.readTree(withSpoofedOrgHeader.body()).path("detail").asText())
            .contains("suspended or inactive");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
