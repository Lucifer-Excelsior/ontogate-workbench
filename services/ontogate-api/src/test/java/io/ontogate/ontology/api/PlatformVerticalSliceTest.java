// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipInputStream;

import com.sun.net.httpserver.HttpServer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;

import io.ontogate.ontology.materialization.ProductionMaterializationService;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PlatformVerticalSliceTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired ProductionMaterializationService productionMaterializations;
    @Autowired io.ontogate.ontology.project.ProjectService ruleProjects;

    private String testH2Endpoint() throws Exception {
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            String url = conn.getMetaData().getURL();
            int semi = url.indexOf(';');
            return semi > 0 ? url.substring(0, semi) : url;
        }
    }

    private boolean isPostgresDataSource() throws Exception {
        return testH2Endpoint().startsWith("jdbc:postgresql:");
    }

    private String testDbConnectorKind() throws Exception {
        return isPostgresDataSource() ? "POSTGRESQL" : "H2";
    }

    private String testDbUsername() throws Exception {
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            String user = conn.getMetaData().getUserName();
            return (user != null && !user.isBlank()) ? user : "sa";
        }
    }

    private String testDbCredentialAlias() throws Exception {
        return isPostgresDataSource() ? "TEST_PG" : "TEST_H2";
    }

    private String testH2DbName() throws Exception {
        String ep = testH2Endpoint();
        int idx = ep.lastIndexOf(':');
        return idx >= 0 ? ep.substring(idx + 1) : "ontology-platform";
    }

    @Test
    void completesTheCollaborationWorkItemCommentMentionNotificationAndAuditLifecycle() throws Exception {
        String owner = "urn:user:collaboration-owner";
        String operator = "urn:user:collaboration-operator";
        String viewer = "urn:user:collaboration-viewer";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u534f\u4f5c\u95ed\u73af\u65b9\u6848","summary":"\u9a8c\u8bc1\u4efb\u52a1\u548c\u901a\u77e5","businessGoal":"\u8ba9\u56e2\u961f\u534f\u540c\u5904\u7406\u8d28\u91cf\u95ee\u9898",
                     "baseIri":"https://example.org/collaboration#","defaultLanguage":"zh-CN",
                     "capabilityQuestions":[{"question":"\u5931\u8d25\u7531\u8c01\u5904\u7406\uff1f","acceptanceCriteria":"\u4efb\u52a1\u53ef\u6307\u6d3e\u5e76\u95ed\u73af"}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = workspace.at("/solution/ontologyProjectId").asText();

        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"urn:user:collaboration-operator\",\"displayName\":\"\u8fd0\u884c\u8d1f\u8d23\u4eba\",\"roles\":[\"OPERATOR\"]}"))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"urn:user:collaboration-viewer\",\"displayName\":\"\u53ea\u8bfb\u89c2\u5bdf\u5458\",\"roles\":[\"VIEWER\"]}"))
            .andExpect(status().isCreated());

        JsonNode item = json(mvc.perform(post("/api/v1/projects/{projectId}/work-items", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"title":"\u590d\u6838\u5b9e\u4f8b\u5316\u5931\u8d25","description":"\u786e\u8ba4\u6765\u6e90\u8fde\u63a5\u5e76\u91cd\u8bd5","objectType":"MATERIALIZATION_RUN",
                     "objectId":"urn:materialization-run:collaboration","objectLabel":"\u6807\u51c6\u5b9e\u4f8b\u5316\u8fd0\u884c",
                     "objectHref":"/materializations?run=collaboration","priority":"HIGH",
                     "assigneeActorId":"urn:user:collaboration-operator","dueAt":"2026-07-27T10:00:00Z"}
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.sourceType").value("MANUAL"))
            .andExpect(jsonPath("$.watching").value(true))
            .andReturn().getResponse().getContentAsString());
        String itemId = item.get("id").asText();

        mvc.perform(get("/api/v1/projects/{projectId}/work-center-summary", projectId).header("X-Actor-Id", operator))
            .andExpect(status().isOk()).andExpect(jsonPath("$.assignedOpen").value(1))
            .andExpect(jsonPath("$.unreadNotifications").value(1));
        mvc.perform(get("/api/v1/projects/{projectId}/work-items", projectId).param("scope", "ASSIGNED").header("X-Actor-Id", operator))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(itemId));

        JsonNode comment = json(mvc.perform(post("/api/v1/work-items/{workItemId}/comments", itemId).header("X-Actor-Id", operator)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"\u6765\u6e90\u8fde\u63a5\u5df2\u6062\u590d\uff0c\u8bf7\u9879\u76ee\u8d1f\u8d23\u4eba\u590d\u6838\u3002\",\"mentionActorIds\":[\"urn:user:collaboration-owner\"]}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.mentionActorIds[0]").value(owner))
            .andReturn().getResponse().getContentAsString());
        String commentId = comment.get("id").asText();
        mvc.perform(get("/api/v1/projects/{projectId}/notifications", projectId).param("unreadOnly", "true").header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].notificationType").value("MENTION"))
            .andExpect(jsonPath("$[0].workItemId").value(itemId));

        mvc.perform(patch("/api/v1/work-item-comments/{commentId}/resolution", commentId).header("X-Actor-Id", operator)
                .contentType(MediaType.APPLICATION_JSON).content("{\"resolved\":true}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.resolvedBy").value(operator));
        mvc.perform(put("/api/v1/work-items/{workItemId}", itemId).header("X-Actor-Id", operator)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"title":"\u590d\u6838\u5b9e\u4f8b\u5316\u5931\u8d25","description":"\u6765\u6e90\u6062\u590d\u5e76\u5b8c\u6210\u590d\u6838","priority":"HIGH","status":"CLOSED",
                     "assigneeActorId":"urn:user:collaboration-operator","dueAt":"2026-07-27T10:00:00Z"}
                    """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSED"))
            .andExpect(jsonPath("$.resolvedBy").value(operator));

        mvc.perform(post("/api/v1/work-items/{workItemId}/comments", itemId).header("X-Actor-Id", viewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"Viewer should not mutate\",\"mentionActorIds\":[]}"))
            .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/projects/{projectId}/notifications/read-all", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.updatedCount").value(2));
        mvc.perform(get("/api/v1/projects/{projectId}/audit-events", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].eventType", org.hamcrest.Matchers.hasItems(
                "collaboration.work-item.created", "collaboration.comment.created", "collaboration.comment.resolved", "collaboration.work-item.updated")));
    }

    @Test
    void managesSolutionDefinitionAndCapabilityQuestions() throws Exception {
        String actor = "urn:user:solution-owner";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u8bed\u4e49\u68c0\u7d22\u65b9\u6848",
                      "summary":"\u521d\u59cb\u6458\u8981",
                      "businessGoal":"\u5f62\u6210\u53ef\u8ffd\u6eaf\u7684\u8bed\u4e49\u68c0\u7d22\u80fd\u529b",
                      "baseIri":"https://example.org/solution-definition#",
                      "defaultLanguage":"zh-CN",
                      "capabilityQuestions":[{
                        "question":"\u54ea\u4e9b\u6807\u51c6\u9002\u7528\u4e8e\u76ee\u6807\u7cfb\u7edf\uff1f",
                        "acceptanceCriteria":"\u8fd4\u56de\u6807\u51c6\u6807\u8bc6\u7b26\u548c\u6765\u6e90"
                      }]
                    }
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String solutionId = workspace.at("/solution/id").asText();

        mvc.perform(patch("/api/v1/solutions/{solutionId}", solutionId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u6807\u51c6\u8bed\u4e49\u68c0\u7d22\u65b9\u6848",
                      "summary":"\u53ef\u590d\u7528\u7684\u65b9\u6848\u5b9a\u4e49",
                      "businessGoal":"\u5f62\u6210\u53ef\u8ffd\u6eaf\u3001\u53ef\u9a8c\u6536\u7684\u8bed\u4e49\u68c0\u7d22\u80fd\u529b",
                      "status":"READY"
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("\u6807\u51c6\u8bed\u4e49\u68c0\u7d22\u65b9\u6848"))
            .andExpect(jsonPath("$.status").value("READY"));

        JsonNode question = json(mvc.perform(post("/api/v1/solutions/{solutionId}/capability-questions", solutionId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "question":"\u7ed3\u679c\u5982\u4f55\u9a71\u52a8\u4e1a\u52a1\u7cfb\u7edf\u64cd\u4f5c\uff1f",
                      "acceptanceCriteria":"\u8f93\u51fa\u7ecf\u8fc7\u6cbb\u7406\u7684\u5de5\u5177\u540d\u79f0\u548c\u53c2\u6570"
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("OPEN"))
            .andExpect(jsonPath("$.sortOrder").value(1))
            .andReturn().getResponse().getContentAsString());
        String questionId = question.get("id").asText();

        mvc.perform(patch("/api/v1/solutions/{solutionId}/capability-questions/{questionId}", solutionId, questionId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "question":"\u7ed3\u679c\u5982\u4f55\u5b89\u5168\u9a71\u52a8\u4e1a\u52a1\u7cfb\u7edf\u64cd\u4f5c\uff1f",
                      "acceptanceCriteria":"\u8f93\u51fa\u7ecf\u8fc7\u5ba1\u6838\u3001\u6388\u6743\u548c\u5ba1\u8ba1\u7684\u5de5\u5177\u540d\u79f0\u4e0e\u53c2\u6570",
                      "status":"SATISFIED",
                      "sortOrder":1
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("SATISFIED"));

        mvc.perform(delete("/api/v1/solutions/{solutionId}/capability-questions/{questionId}", solutionId, questionId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/solutions/{solutionId}", solutionId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.solution.status").value("READY"))
            .andExpect(jsonPath("$.capabilityQuestions.length()").value(1));
    }

    @Test
    void returnsStructuredShaclAndOwlValidationEvidence() throws Exception {
        String actor = "urn:user:quality-owner";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u8d28\u91cf\u8bc1\u636e\u9a8c\u6536","summary":"\u9a8c\u8bc1\u7ed3\u6784\u5316\u8bca\u65ad","businessGoal":"\u5b9a\u4f4d\u4e0d\u5408\u683c\u6570\u636e",
                      "baseIri":"https://example.org/quality#","defaultLanguage":"zh-CN",
                      "capabilityQuestions":[{"question":"\u54ea\u4e2a\u7ec4\u7ec7\u7f3a\u5c11\u6807\u8bc6\u7b26\uff1f","acceptanceCriteria":"\u8fd4\u56de focus node\u3001path \u548c shape"}]
                    }
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String projectId = workspace.at("/solution/ontologyProjectId").asText();
        JsonNode draft = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
        String revision = draft.get("revision").asText();

        mvc.perform(post("/api/v1/projects/{projectId}/changesets?enforceGate=false", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:quality-violation","projectId":"%s","baseRevision":"%s","createdAt":"2026-07-25T00:00:00Z","message":"Create deliberate SHACL violation","source":{"kind":"human","actorId":"urn:user:quality-owner"},"operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/quality#Organization"},
                      {"op":"createEntity","entityType":"NamedIndividual","iri":"https://example.org/quality#missing-id"},
                      {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"https://example.org/quality#missing-id","classIri":"https://example.org/quality#Organization"}},
                      {"op":"addShape","shape":{"id":"https://example.org/quality#OrganizationShape","targetClass":"https://example.org/quality#Organization","path":"https://example.org/quality#identifier","minCount":1,"message":"\u7ec4\u7ec7\u5fc5\u987b\u5177\u6709\u6807\u8bc6\u7b26","language":"zh-CN"}}
                    ]}
                    """.formatted(projectId, revision)))
            .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/{projectId}/validation-runs", projectId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("failed"))
            .andExpect(jsonPath("$.owlProfile").value("OWL 2 EL"))
            .andExpect(jsonPath("$.owlReasoner").value("ELK 0.6.0"))
            .andExpect(jsonPath("$.owlLimitations").isNotEmpty())
            .andExpect(jsonPath("$.owlDiagnostics").isArray())
            .andExpect(jsonPath("$.issues[0].layer").value("SHACL"))
            .andExpect(jsonPath("$.issues[0].severity").value("http://www.w3.org/ns/shacl#Violation"))
            .andExpect(jsonPath("$.issues[0].message").value("\u7ec4\u7ec7\u5fc5\u987b\u5177\u6709\u6807\u8bc6\u7b26"))
            .andExpect(jsonPath("$.issues[0].focusNode").value("https://example.org/quality#missing-id"))
            .andExpect(jsonPath("$.issues[0].resultPath").value("https://example.org/quality#identifier"))
            .andExpect(jsonPath("$.issues[0].sourceShape").value(org.hamcrest.Matchers.containsString("OrganizationShape")));
    }

    @Test
    void managesReusableDataSourcesAsAProtectedCatalog() throws Exception {
        String actor = "urn:user:data-source-owner";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u6570\u636e\u6e90\u76ee\u5f55\u9a8c\u6536\u65b9\u6848",
                      "summary":"\u9a8c\u8bc1\u53ef\u590d\u7528\u6570\u636e\u6e90\u4e0e\u65b9\u6848\u7ed1\u5b9a",
                      "businessGoal":"\u7edf\u4e00\u7ba1\u7406\u6807\u51c6\u6570\u636e\u5e93",
                      "baseIri":"https://example.org/data-source-catalog#",
                      "defaultLanguage":"zh-CN",
                      "capabilityQuestions":[{
                        "question":"\u54ea\u4e9b\u6807\u51c6\u6570\u636e\u6e90\u53ef\u7528\u4e8e\u5f53\u524d\u65b9\u6848\uff1f",
                        "acceptanceCriteria":"\u8fd4\u56de\u5df2\u7ed1\u5b9a\u6570\u636e\u6e90\u53ca\u5176\u5206\u7c7b"
                      }]
                    }
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String solutionId = workspace.at("/solution/id").asText();

        JsonNode source = json(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u5168\u56fd\u6807\u51c6\u7d22\u5f15\u5e93",
                      "resourceType":"DATABASE",
                      "category":"STANDARD_DATA",
                      "tags":["\u56fd\u6807","\u751f\u4ea7"],
                      "connectionMode":"READ_ONLY",
                      "endpoint":"jdbc:postgresql://standards/catalog",
                      "description":"\u6807\u51c6\u7d22\u5f15\u4e3b\u6570\u636e",
                      "mockPayload":""
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("ACTIVE"))
            .andExpect(jsonPath("$.bindingCount").value(0))
            .andReturn().getResponse().getContentAsString());
        String dataSourceId = source.get("id").asText();

        JsonNode fileSource = json(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u6807\u51c6\u4ea4\u6362\u6587\u4ef6",
                      "resourceType":"FILE",
                      "category":"STANDARD_FILE",
                      "tags":["CSV"],
                      "connectionMode":"READ_ONLY",
                      "endpoint":"https://example.org/data/standards.csv",
                      "description":"\u7edf\u4e00\u76ee\u5f55\u4e2d\u7684\u6587\u4ef6\u8d44\u4ea7",
                      "mockPayload":""
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.resourceType").value("FILE"))
            .andReturn().getResponse().getContentAsString());
        mvc.perform(delete("/api/v1/data-sources/{dataSourceId}", fileSource.get("id").asText())
                .header("X-Actor-Id", actor))
            .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}/members", dataSourceId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].actorId").value(actor))
            .andExpect(jsonPath("$[0].role").value("OWNER"));

        mvc.perform(put("/api/v1/data-sources/{dataSourceId}/members/{memberActorId}", dataSourceId, "urn:user:data-source-editor")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"EDITOR\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("EDITOR"));

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}", dataSourceId)
                .header("X-Actor-Id", "urn:user:data-source-editor"))
            .andExpect(status().isOk());

        mvc.perform(put("/api/v1/data-sources/{dataSourceId}/members/{memberActorId}", dataSourceId, actor)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"VIEWER\"}"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(get("/api/v1/data-sources")
                .header("X-Actor-Id", actor)
                .param("query", "\u56fd\u6807")
                .param("resourceType", "DATABASE")
                .param("category", "STANDARD_DATA")
                .param("status", "ACTIVE"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].id").value(dataSourceId));

        mvc.perform(put("/api/v1/data-sources/{dataSourceId}", dataSourceId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u5168\u56fd\u6807\u51c6\u4e0e\u884c\u4e1a\u6807\u51c6\u7d22\u5f15\u5e93",
                      "resourceType":"DATABASE",
                      "category":"STANDARD_DATA",
                      "tags":["\u56fd\u6807","\u884c\u6807","\u751f\u4ea7"],
                      "status":"ACTIVE",
                      "connectionMode":"READ_ONLY",
                      "endpoint":"jdbc:postgresql://standards/catalog",
                      "description":"\u56fd\u5bb6\u6807\u51c6\u4e0e\u884c\u4e1a\u6807\u51c6\u7d22\u5f15\u4e3b\u6570\u636e",
                      "mockPayload":""
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("\u5168\u56fd\u6807\u51c6\u4e0e\u884c\u4e1a\u6807\u51c6\u7d22\u5f15\u5e93"))
            .andExpect(jsonPath("$.tags.length()").value(3));

        mvc.perform(post("/api/v1/data-sources/credentials")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "alias":"CATALOG_DB",
                      "displayName":"\u6807\u51c6\u76ee\u5f55\u6570\u636e\u5e93\u51ed\u636e",
                      "status":"ACTIVE",
                      "description":"\u7531\u6d4b\u8bd5\u8fd0\u884c\u73af\u5883\u6ce8\u5165"
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.provider").value("ENVIRONMENT"))
            .andExpect(jsonPath("$.secretConfigured").value(false));

        mvc.perform(put("/api/v1/data-sources/{dataSourceId}/connection-profile", dataSourceId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "connectorKind":"POSTGRESQL",
                      "username":"standards_reader",
                      "credentialAlias":"CATALOG_DB",
                      "databaseName":"catalog",
                      "schemaName":"public",
                      "authType":"NONE",
                      "openapiUrl":"",
                      "connectTimeoutSeconds":5
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.credentialAlias").value("CATALOG_DB"))
            .andExpect(jsonPath("$.schemaName").value("public"));

        mvc.perform(post("/api/v1/data-sources/{dataSourceId}/connection-tests", dataSourceId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("ACTION_REQUIRED"))
            .andExpect(jsonPath("$.testKind").value("LIVE_PROBE"))
            .andExpect(jsonPath("$.stages[0].name").value("Configuration"))
            .andExpect(jsonPath("$.stages[1].status").value("ACTION_REQUIRED"));

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}/connection-tests", dataSourceId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].executedBy").value(actor));

        mvc.perform(post("/api/v1/data-sources/{dataSourceId}/bindings", dataSourceId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"solutionId\":\"" + solutionId + "\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.solutionId").value(solutionId))
            .andExpect(jsonPath("$.dataSourceId").value(dataSourceId));

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}/bindings", dataSourceId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].solutionId").value(solutionId));

        mvc.perform(get("/api/v1/solutions/{solutionId}/connector-configurations", solutionId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].connectorKind").value("POSTGRESQL"))
            .andExpect(jsonPath("$[0].credentialAlias").value("CATALOG_DB"))
            .andExpect(jsonPath("$[0].schemaName").value("public"));

        mvc.perform(delete("/api/v1/data-sources/{dataSourceId}", dataSourceId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isConflict());

        mvc.perform(put("/api/v1/data-sources/{dataSourceId}", dataSourceId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u5168\u56fd\u6807\u51c6\u4e0e\u884c\u4e1a\u6807\u51c6\u7d22\u5f15\u5e93",
                      "resourceType":"DATABASE",
                      "category":"STANDARD_DATA",
                      "tags":["\u56fd\u6807","\u884c\u6807","\u751f\u4ea7"],
                      "status":"ARCHIVED",
                      "connectionMode":"READ_ONLY",
                      "endpoint":"jdbc:postgresql://standards/catalog",
                      "description":"\u56fd\u5bb6\u6807\u51c6\u4e0e\u884c\u4e1a\u6807\u51c6\u7d22\u5f15\u4e3b\u6570\u636e",
                      "mockPayload":""
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ARCHIVED"))
            .andExpect(jsonPath("$.archivedAt").isNotEmpty());

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}", dataSourceId)
                .header("X-Actor-Id", "urn:user:data-source-outsider"))
            .andExpect(status().isForbidden());

        JsonNode disposable = json(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u4e34\u65f6\u5bfc\u5165\u6587\u6863",
                      "resourceType":"DOCUMENT",
                      "category":"TEMPORARY",
                      "tags":["\u4e34\u65f6"],
                      "connectionMode":"MOCK",
                      "endpoint":"mock://temporary-document",
                      "description":"\u5f85\u5220\u9664\u6570\u636e\u6e90",
                      "mockPayload":"{}"
                    }
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        mvc.perform(delete("/api/v1/data-sources/{dataSourceId}", disposable.get("id").asText())
                .header("X-Actor-Id", actor))
            .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}/events", dataSourceId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].eventType").value("data-source.updated"))
            .andExpect(jsonPath("$[1].eventType").value("data-source.bound"));
    }

    @Test
    void createsChangesValidatesAndPublishesAnOntologyPackage() throws Exception {
        JsonNode project = json(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", "urn:user:engineer")
                .header("X-Actor-Name", "\u672c\u4f53\u5de5\u7a0b\u5e08")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u4ea7\u54c1\u9a8c\u6536\u6a21\u578b","baseIri":"https://example.org/acceptance#","defaultLanguage":"zh-CN"}
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.revision").value(org.hamcrest.Matchers.startsWith("sha256:")))
            .andReturn().getResponse().getContentAsString());

        String projectId = project.get("id").asText();
        String revision = project.get("revision").asText();
        String changeSet = """
            {
              "specVersion":"0.1",
              "id":"urn:changeset:first-slice",
              "projectId":"%s",
              "baseRevision":"%s",
              "source":{"kind":"human","actorId":"urn:user:engineer"},
              "createdAt":"2026-07-24T08:00:00Z",
              "message":"Create organization model and a conforming example",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"https://example.org/acceptance#Organization"},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"https://example.org/acceptance#identifier"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"https://example.org/acceptance#org-001"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"https://example.org/acceptance#org-001","classIri":"https://example.org/acceptance#Organization"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"https://example.org/acceptance#org-001","property":"https://example.org/acceptance#identifier","value":"ORG-001","datatype":"http://www.w3.org/2001/XMLSchema#string"}},
                {"op":"addShape","shape":{"id":"https://example.org/acceptance#OrganizationShape","targetClass":"https://example.org/acceptance#Organization","path":"https://example.org/acceptance#identifier","minCount":1,"message":"\u7ec4\u7ec7\u5fc5\u987b\u5177\u6709\u6807\u8bc6\u7b26","language":"zh-CN"}}
              ]
            }
            """.formatted(projectId, revision);

        JsonNode applied = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", "urn:user:engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(changeSet))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.ontologyStatementCount").value(org.hamcrest.Matchers.greaterThan(3)))
            .andExpect(jsonPath("$.shapeStatementCount").value(org.hamcrest.Matchers.greaterThan(3)))
            .andReturn().getResponse().getContentAsString());
        assertThat(applied.get("revision").asText()).isNotEqualTo(revision);

        mvc.perform(post("/api/v1/projects/{projectId}/validation-runs", projectId))
            .andDo(result -> {})
            .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/v1/projects/{projectId}/validation-runs", projectId)
                .header("X-Actor-Id", "urn:user:engineer"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("passed"))
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.shaclConforms").value(true));

        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId)
                .header("X-Actor-Id", "urn:user:engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"actorId":"urn:user:reviewer","displayName":"\u8d28\u91cf\u5ba1\u6838\u5458","roles":["REVIEWER","PUBLISHER"]}
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.roles.length()").value(2));

        JsonNode review = json(mvc.perform(post("/api/v1/projects/{projectId}/reviews", projectId)
                .header("X-Actor-Id", "urn:user:engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"" + applied.get("revision").asText() + "\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("pending"))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(post("/api/v1/reviews/{reviewId}/decisions", review.get("id").asText())
                .header("X-Actor-Id", "urn:user:reviewer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"\u8d28\u91cf\u95e8\u901a\u8fc7\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("approved"));

        JsonNode release = json(mvc.perform(post("/api/v1/projects/{projectId}/releases", projectId)
                .header("X-Actor-Id", "urn:user:reviewer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"0.1.0\",\"reviewId\":\"" + review.get("id").asText() + "\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.packageSha256").value(org.hamcrest.Matchers.matchesPattern("[a-f0-9]{64}")))
            .andReturn().getResponse().getContentAsString());

        byte[] zip = mvc.perform(get(release.get("downloadUrl").asText())
                .header("X-Actor-Id", "urn:user:reviewer"))
            .andExpect(status().isOk())
            .andExpect(content().contentType("application/zip"))
            .andReturn().getResponse().getContentAsByteArray();
        assertThat(zip.length).isGreaterThan(100);
        assertThat(zipEntries(zip)).contains("manifest.json", "ontology.ttl", "shapes.ttl", "provenance.ttl");

        mvc.perform(get("/api/v1/projects/{projectId}/audit-events", projectId)
                .header("X-Actor-Id", "urn:user:engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(9)))
            .andExpect(jsonPath("$[*].eventType", org.hamcrest.Matchers.hasItems(
                "quality.policy.created", "quality.run.completed", "review.submitted", "review.approved", "release.created")));
    }

    @Test
    void rejectsAChangeSetBasedOnAnOldRevision() throws Exception {
        JsonNode project = json(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", "urn:user:test")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u51b2\u7a81\u6d4b\u8bd5\",\"baseIri\":\"https://example.org/conflict#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String body = """
            {"specVersion":"0.1","id":"urn:changeset:stale","projectId":"%s",
             "baseRevision":"sha256:%s","source":{"kind":"human","actorId":"urn:user:test"},
             "createdAt":"2026-07-24T08:00:00Z","message":"stale",
             "operations":[{"op":"createEntity","entityType":"Class","iri":"https://example.org/conflict#Thing"}]}
            """.formatted(project.get("id").asText(), "0".repeat(64));
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", project.get("id").asText())
                .header("X-Actor-Id", "urn:user:test")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isConflict());
    }

    @Test
    void editsMultilingualOntologySemanticsAndExposesARevisionDiff() throws Exception {
        String actor = "urn:user:semantic-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u9ad8\u9891\u5efa\u6a21\u9a8c\u6536\",\"baseIri\":\"https://example.org/edit#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        String initialRevision = project.get("revision").asText();

        JsonNode first = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:rich-edit-1","projectId":"%s","baseRevision":"%s",
                     "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-25T09:00:00Z","message":"\u5efa\u7acb\u53ef\u7f16\u8f91\u8bed\u4e49\u6a21\u578b","operations":[
                       {"op":"createEntity","entityType":"Class","iri":"https://example.org/edit#Asset"},
                       {"op":"createEntity","entityType":"ObjectProperty","iri":"https://example.org/edit#partOf"},
                       {"op":"createEntity","entityType":"ObjectProperty","iri":"https://example.org/edit#hasPart"},
                       {"op":"createEntity","entityType":"DatatypeProperty","iri":"https://example.org/edit#code"},
                       {"op":"createEntity","entityType":"NamedIndividual","iri":"https://example.org/edit#asset-1"},
                       {"op":"createEntity","entityType":"NamedIndividual","iri":"https://example.org/edit#asset-2"},
                       {"op":"setAnnotation","iri":"https://example.org/edit#Asset","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u8d44\u4ea7","language":"zh-CN"},
                       {"op":"setAnnotation","iri":"https://example.org/edit#Asset","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Asset","language":"en"},
                       {"op":"addAxiom","axiom":{"type":"InverseObjectProperties","property":"https://example.org/edit#partOf","inverseProperty":"https://example.org/edit#hasPart"}},
                       {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"https://example.org/edit#asset-1","classIri":"https://example.org/edit#Asset"}},
                       {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"https://example.org/edit#asset-1","property":"https://example.org/edit#partOf","object":"https://example.org/edit#asset-2"}},
                       {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"https://example.org/edit#asset-1","property":"https://example.org/edit#code","value":"A-1","datatype":"http://www.w3.org/2001/XMLSchema#string"}},
                       {"op":"addShape","shape":{"id":"https://example.org/edit#AssetShape","targetClass":"https://example.org/edit#Asset","path":"https://example.org/edit#code","minCount":1,"maxCount":1,"message":"\u8d44\u4ea7\u7f16\u7801\u5fc5\u987b\u552f\u4e00\u5b58\u5728","language":"zh-CN"}}
                     ]}
                    """.formatted(projectId, initialRevision, actor)))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        mvc.perform(get("/api/v1/projects/{projectId}/semantic-diff", projectId)
                .header("X-Actor-Id", actor)
                .param("fromRevision", initialRevision)
                .param("toRevision", first.get("revision").asText()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.categoryCounts.ENTITY").value(6))
            .andExpect(jsonPath("$.categoryCounts.ANNOTATION").value(2))
            .andExpect(jsonPath("$.categoryCounts.PROPERTY_SEMANTICS").value(1))
            .andExpect(jsonPath("$.categoryCounts.ASSERTION").value(3))
            .andExpect(jsonPath("$.categoryCounts.SHAPE").value(org.hamcrest.Matchers.greaterThanOrEqualTo(7)));

        JsonNode second = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:rich-edit-2","projectId":"%s","baseRevision":"%s",
                     "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-25T09:05:00Z","message":"\u7ef4\u62a4\u4e0e\u64a4\u9500\u8bed\u4e49","operations":[
                       {"op":"setAnnotation","iri":"https://example.org/edit#Asset","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u53d7\u7ba1\u8d44\u4ea7","language":"zh-CN"},
                       {"op":"removeAnnotation","iri":"https://example.org/edit#Asset","predicate":"http://www.w3.org/2000/01/rdf-schema#label","language":"en"},
                       {"op":"deprecateEntity","iri":"https://example.org/edit#Asset","reason":"\u7531\u53d7\u7ba1\u8d44\u4ea7\u66ff\u4ee3"},
                       {"op":"removeAxiom","axiom":{"type":"InverseObjectProperties","property":"https://example.org/edit#partOf","inverseProperty":"https://example.org/edit#hasPart"}},
                       {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"https://example.org/edit#asset-1","property":"https://example.org/edit#code","value":"A-1","datatype":"http://www.w3.org/2001/XMLSchema#string"}},
                       {"op":"removeShape","targetId":"https://example.org/edit#AssetShape"}
                     ]}
                    """.formatted(projectId, first.get("revision").asText(), actor)))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        mvc.perform(get("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].id").value("urn:changeset:rich-edit-2"))
            .andExpect(jsonPath("$[0].actorId").value(actor))
            .andExpect(jsonPath("$[0].sourceKind").value("human"))
            .andExpect(jsonPath("$[0].operationCount").value(6));

        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:cycle","projectId":"%s","baseRevision":"%s",
                     "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-25T09:06:00Z","message":"\u975e\u6cd5\u5faa\u73af",
                     "operations":[{"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"https://example.org/edit#Asset","superClass":"https://example.org/edit#Asset"}}]}
                    """.formatted(projectId, second.get("revision").asText(), actor)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("axiom.superClass")));

        mvc.perform(get("/api/v1/projects/{projectId}/semantic-diff", projectId)
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.removed.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(10)))
            .andExpect(jsonPath("$.categoryCounts.ANNOTATION").value(org.hamcrest.Matchers.greaterThanOrEqualTo(4)))
            .andExpect(jsonPath("$.categoryCounts.SHAPE").value(org.hamcrest.Matchers.greaterThanOrEqualTo(7)));

        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:rename","projectId":"%s","baseRevision":"%s",
                     "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-25T09:07:00Z","message":"\u8fc1\u79fb\u5b9e\u4f53 IRI",
                     "operations":[{"op":"renameIri","iri":"https://example.org/edit#Asset","newIri":"https://example.org/edit#ManagedAsset"}]}
                    """.formatted(projectId, second.get("revision").asText(), actor)))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.containsString("\u53d7\u7ba1\u8d44\u4ea7")))
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.containsString("ManagedAsset")))
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("\"Asset\"@en"))))
            .andExpect(jsonPath("$.shapeStatementCount").value(0));
    }

    @Test
    void preflightsOntologySourceWithoutMutatingTheRevision() throws Exception {
        String actor = "urn:user:import-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5bfc\u5165\u9884\u68c0\",\"baseIri\":\"https://example.org/preflight#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        String revision = project.get("revision").asText();

        mvc.perform(post("/api/v1/projects/{projectId}/imports/preflight", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"format\":\"TURTLE\",\"content\":\"@prefix ex: <https://example.org/preflight#> . ex:Broken a\",\"baseRevision\":\"" + revision + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(false))
            .andExpect(jsonPath("$.error").isNotEmpty());

        mvc.perform(post("/api/v1/projects/{projectId}/imports/preflight", projectId)
                .header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"format\":\"TURTLE\",\"content\":\"@prefix owl: <http://www.w3.org/2002/07/owl#> . <https://example.org/preflight#Thing> a owl:Class .\",\"baseRevision\":\"" + revision + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(true))
            .andExpect(jsonPath("$.parsedStatementCount").value(1))
            .andExpect(jsonPath("$.ontologyStatementCount").value(1))
            .andExpect(jsonPath("$.shapeStatementCount").value(0))
            .andExpect(jsonPath("$.newStatementCount").value(1))
            .andExpect(jsonPath("$.conflictCount").value(0))
            .andExpect(jsonPath("$.importedNamespaces.owl").value("http://www.w3.org/2002/07/owl#"));

        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(revision));
    }

    @Test
    void blocksRemoteJsonLdContextsBeforeTheParserCanMakeANetworkRequest() throws Exception {
        String actor="urn:user:jsonld-security-modeler";
        JsonNode project=json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id",actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"JSON-LD \u5b89\u5168\u5bfc\u5165\",\"baseIri\":\"https://example.org/jsonld-security#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        AtomicInteger remoteHits=new AtomicInteger();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/context",exchange->{remoteHits.incrementAndGet();byte[] body="{\"@context\":{\"ex\":\"https://example.org/\"}}".getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().add("Content-Type","application/ld+json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});
        server.start();
        try {
            String remote="http://127.0.0.1:"+server.getAddress().getPort()+"/context";
            String content="{\"@context\":\""+remote+"\",\"@id\":\"https://example.org/item\",\"@type\":\"https://example.org/Thing\"}";
            byte[] request=objectMapper.writeValueAsBytes(Map.of("format","JSONLD","content",content,"baseRevision",project.get("revision").asText()));
            mvc.perform(post("/api/v1/projects/{projectId}/imports/preflight",project.get("id").asText()).header("X-Actor-Id",actor).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(false)).andExpect(jsonPath("$.error",org.hamcrest.Matchers.containsString("Remote JSON-LD")));
            mvc.perform(post("/api/v1/projects/{projectId}/imports",project.get("id").asText()).header("X-Actor-Id",actor).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isUnprocessableEntity());
            assertThat(remoteHits).hasValue(0);

            String inline="{\"@context\":{\"ex\":\"https://example.org/\"},\"@id\":\"ex:item\",\"@type\":\"ex:Thing\"}";
            mvc.perform(post("/api/v1/projects/{projectId}/imports/preflight",project.get("id").asText()).header("X-Actor-Id",actor).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of("format","JSONLD","content",inline,"baseRevision",project.get("revision").asText()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(true)).andExpect(jsonPath("$.parsedStatementCount").value(1));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void previewsAndAppliesGovernedImportConflictPolicies() throws Exception {
        String actor = "urn:user:import-conflict-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5bfc\u5165\u51b2\u7a81\u6cbb\u7406\",\"baseIri\":\"https://example.org/import-conflict#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        JsonNode changed = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:import-conflict","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T04:00:00Z","message":"\u5efa\u7acb\u5f53\u524d\u6807\u7b7e","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/import-conflict#Policy"},
                      {"op":"setAnnotation","iri":"https://example.org/import-conflict#Policy","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u5f53\u524d\u653f\u7b56","language":"zh-CN"}
                    ]}
                    """.formatted(projectId, project.get("revision").asText(), actor)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String incoming = "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> . <https://example.org/import-conflict#Policy> rdfs:label \"\u5bfc\u5165\u653f\u7b56\"@zh-CN .";
        var request = objectMapper.createObjectNode()
            .put("format", "TURTLE")
            .put("content", incoming)
            .put("baseRevision", changed.get("revision").asText());

        mvc.perform(post("/api/v1/projects/{projectId}/imports/preflight", projectId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(request)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflictCount").value(1))
            .andExpect(jsonPath("$.conflicts[0].subject").value("https://example.org/import-conflict#Policy"))
            .andExpect(jsonPath("$.conflicts[0].currentValues[0]").value(org.hamcrest.Matchers.containsString("\u5f53\u524d\u653f\u7b56")))
            .andExpect(jsonPath("$.conflicts[0].incomingValues[0]").value(org.hamcrest.Matchers.containsString("\u5bfc\u5165\u653f\u7b56")));

        request.put("conflictPolicy", "KEEP_CURRENT");
        mvc.perform(post("/api/v1/projects/{projectId}/imports", projectId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(request)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.conflictCount").value(1))
            .andExpect(jsonPath("$.conflictPolicy").value("KEEP_CURRENT"));
        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("\u5f53\u524d\u653f\u7b56")))
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("\u5bfc\u5165\u653f\u7b56"))));
    }

    @Test
    void requiresAnIndependentApprovalBeforeRelease() throws Exception {
        JsonNode project = json(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", "urn:user:author")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5ba1\u6838\u6d4b\u8bd5\",\"baseIri\":\"https://example.org/review#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        JsonNode review = json(mvc.perform(post("/api/v1/projects/{projectId}/reviews", project.get("id").asText())
                .header("X-Actor-Id", "urn:user:author")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"" + project.get("revision").asText() + "\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        mvc.perform(post("/api/v1/reviews/{reviewId}/decisions", review.get("id").asText())
                .header("X-Actor-Id", "urn:user:author")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\"}"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/v1/projects/{projectId}/releases", project.get("id").asText())
                .header("X-Actor-Id", "urn:user:author")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"0.1.0\",\"reviewId\":\"" + review.get("id").asText() + "\"}"))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void listsOnlyMemberProjectsAndEnforcesProjectRoles() throws Exception {
        JsonNode project = json(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", "mailto:owner@example.org")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u6743\u9650\u6d4b\u8bd5\",\"baseIri\":\"https://example.org/access#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        String projectId = project.get("id").asText();
        mvc.perform(get("/api/v1/projects").header("X-Actor-Id", "mailto:owner@example.org"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].id").value(projectId))
            .andExpect(jsonPath("$[0].roles[0]").value("OWNER"));

        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId)
                .header("X-Actor-Id", "mailto:outsider@example.org"))
            .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId)
                .header("X-Actor-Id", "mailto:owner@example.org")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"mailto:reviewer@example.org\",\"roles\":[\"REVIEWER\"]}"))
            .andExpect(status().isCreated());

        mvc.perform(patch("/api/v1/projects/{projectId}/members/{memberActorId}", projectId, "mailto:reviewer@example.org")
                .header("X-Actor-Id", "mailto:owner@example.org")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"\u53d1\u5e03\u5ba1\u6838\u5458\",\"roles\":[\"REVIEWER\",\"PUBLISHER\"]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.displayName").value("\u53d1\u5e03\u5ba1\u6838\u5458"))
            .andExpect(jsonPath("$.roles.length()").value(2));

        mvc.perform(patch("/api/v1/projects/{projectId}/members/{memberActorId}", projectId, "mailto:owner@example.org")
                .header("X-Actor-Id", "mailto:owner@example.org")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"Owner\",\"roles\":[\"VIEWER\"]}"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(delete("/api/v1/projects/{projectId}/members/{memberActorId}", projectId, "mailto:reviewer@example.org")
                .header("X-Actor-Id", "mailto:owner@example.org"))
            .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/projects/{projectId}/members", projectId)
                .header("X-Actor-Id", "mailto:owner@example.org"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1));

        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", "mailto:reviewer@example.org")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void discoversAnOpenApiResourcePreflightsAndCommitsGovernedSemanticMappings() throws Exception {
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u771f\u5b9e\u63a5\u53e3\u8bed\u4e49\u63a5\u5165",
                      "summary":"\u4ece\u53ea\u8bfb\u63a5\u53e3\u7ed3\u6784\u751f\u6210\u672c\u4f53\u8349\u6848",
                      "businessGoal":"\u628a\u6807\u51c6\u76ee\u5f55\u63a5\u53e3\u8f6c\u5316\u4e3a\u53ef\u6cbb\u7406\u8bed\u4e49\u6a21\u578b",
                      "baseIri":"https://example.org/connectors#",
                      "defaultLanguage":"zh-CN",
                      "capabilityQuestions":[{"question":"\u63a5\u53e3\u4e2d\u6709\u54ea\u4e9b\u6807\u51c6\u5b57\u6bb5\uff1f","acceptanceCriteria":"\u751f\u6210\u5b57\u6bb5\u6e05\u5355\u548c\u672c\u4f53\u8349\u6848"}]
                    }
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String solutionId = workspace.at("/solution/id").asText();
        String projectId = workspace.at("/solution/ontologyProjectId").asText();

        JsonNode resource = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources", solutionId)
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u6807\u51c6\u76ee\u5f55 API","resourceType":"API","connectionMode":"READ_ONLY","endpoint":"https://api.example.org/openapi.json","description":"\u53ea\u8bfb\u63a5\u53e3","mockPayload":""}
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.connectionMode").value("READ_ONLY"))
            .andReturn().getResponse().getContentAsString());

        String openApi = """
            {"openapi":"3.0.3","info":{"title":"\u6807\u51c6\u76ee\u5f55 API","version":"1.0.0"},"paths":{"/standards":{"get":{"operationId":"listStandards","responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"type":"array","items":{"type":"object","required":["standardId"],"properties":{"standardId":{"type":"string"},"title":{"type":"string"},"effective":{"type":"boolean"}}}}}}}}}}}}}
            """;
        String discoveryRequest = objectMapper.writeValueAsString(objectMapper.createObjectNode().put("inlineDocument", openApi));
        JsonNode discovery = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/discoveries", solutionId, resource.get("id").asText())
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(discoveryRequest))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.documentType").value("OPENAPI"))
            .andExpect(jsonPath("$.operationCount").value(1))
            .andExpect(jsonPath("$.fieldCount").value(3))
            .andExpect(jsonPath("$.fields[0].selector").value("$.standardId"))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(get("/api/v1/solutions/{solutionId}/discoveries", solutionId)
                .header("X-Actor-Id", "urn:user:connector-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].sourceFingerprint").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")));

        mvc.perform(get("/api/v1/data-sources/{dataSourceId}/discoveries", resource.get("dataSourceId").asText())
                .header("X-Actor-Id", "urn:user:connector-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].solutionName").value("\u771f\u5b9e\u63a5\u53e3\u8bed\u4e49\u63a5\u5165"))
            .andExpect(jsonPath("$[0].fieldCount").value(3))
            .andExpect(jsonPath("$[0].sourceFingerprint").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")));

        JsonNode draft = json(mvc.perform(post("/api/v1/resource-discoveries/{discoveryId}/ontology-drafts", discovery.get("id").asText())
                .header("X-Actor-Id", "urn:user:connector-engineer"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.format").value("TURTLE"))
            .andExpect(jsonPath("$.statementCount").value(org.hamcrest.Matchers.greaterThan(8)))
            .andExpect(jsonPath("$.shapeStatementCount").value(org.hamcrest.Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.operations.length()").value(org.hamcrest.Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.suggestedMappings.length()").value(3))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(post("/api/v1/projects/{projectId}/changesets/preflight", projectId)
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(objectMapper.createObjectNode()
                    .put("baseRevision", draft.get("baseRevision").asText())
                    .set("operations", draft.get("operations")))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.shapeStatementCount").value(org.hamcrest.Matchers.greaterThan(0)));

        var generatedChangeSet = objectMapper.createObjectNode();
        generatedChangeSet.put("specVersion", "0.1");
        generatedChangeSet.put("id", "urn:changeset:connector-generated-draft");
        generatedChangeSet.put("projectId", projectId);
        generatedChangeSet.put("baseRevision", draft.get("baseRevision").asText());
        generatedChangeSet.set("source", objectMapper.createObjectNode().put("kind", "human").put("actorId", "urn:user:connector-engineer"));
        generatedChangeSet.put("createdAt", "2026-07-26T06:00:00Z");
        generatedChangeSet.put("message", "Apply selected generated OWL and SHACL");
        generatedChangeSet.set("operations", draft.get("operations"));
        JsonNode committedDraft = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(generatedChangeSet)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.revision").value(org.hamcrest.Matchers.startsWith("sha256:")))
            .andReturn().getResponse().getContentAsString());

        String namespace = draft.get("namespace").asText();
        String targetClassIri = namespace + draft.get("recordClassName").asText();
        String relationshipIri = namespace + "relatedStandard";
        var relationshipChangeSet = objectMapper.createObjectNode();
        relationshipChangeSet.put("specVersion", "0.1");
        relationshipChangeSet.put("id", "urn:changeset:connector-relationship-property");
        relationshipChangeSet.put("projectId", projectId);
        relationshipChangeSet.put("baseRevision", committedDraft.get("revision").asText());
        relationshipChangeSet.set("source", objectMapper.createObjectNode().put("kind", "human").put("actorId", "urn:user:connector-engineer"));
        relationshipChangeSet.put("createdAt", "2026-07-26T06:01:00Z");
        relationshipChangeSet.put("message", "Add governed relationship target");
        relationshipChangeSet.set("operations", objectMapper.readTree("""
            [
              {"op":"createEntity","entityType":"ObjectProperty","iri":"%s"},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyDomain","property":"%s","domain":"%s"}},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyRange","property":"%s","range":"%s"}}
            ]
            """.formatted(relationshipIri, relationshipIri, targetClassIri, relationshipIri, targetClassIri)));
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(relationshipChangeSet)))
            .andExpect(status().isCreated());

        JsonNode governedMapping = json(mvc.perform(post("/api/v1/solutions/{solutionId}/mappings", solutionId)
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(objectMapper.createObjectNode()
                    .put("resourceId", resource.get("id").asText())
                    .put("sourceSelector", "$.standardId")
                    .put("targetIri", draft.at("/suggestedMappings/0/targetIri").asText())
                    .put("transformExpression", "identity"))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());

        JsonNode relationshipMapping = json(mvc.perform(post("/api/v1/solutions/{solutionId}/mappings", solutionId)
                .header("X-Actor-Id", "urn:user:connector-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(objectMapper.createObjectNode()
                    .put("resourceId", resource.get("id").asText())
                    .put("mappingKind", "RELATIONSHIP")
                    .put("sourceSelector", "$.title")
                    .put("targetIri", relationshipIri)
                    .put("targetClassIri", targetClassIri)
                    .put("lookupSelector", "$.standardId")
                    .put("transformExpression", "identity"))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.mappingKind").value("RELATIONSHIP"))
            .andExpect(jsonPath("$.targetClassIri").value(targetClassIri))
            .andExpect(jsonPath("$.lookupSelector").value("$.standardId"))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(delete("/api/v1/solutions/{solutionId}/mappings/{mappingId}", solutionId, governedMapping.get("id").asText())
                .header("X-Actor-Id", "urn:user:connector-engineer"))
            .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/solutions/{solutionId}/mappings/{mappingId}", solutionId, relationshipMapping.get("id").asText())
                .header("X-Actor-Id", "urn:user:connector-engineer"))
            .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/projects/{projectId}/graph", projectId)
                .header("X-Actor-Id", "urn:user:connector-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(4)))
            .andExpect(jsonPath("$.edges.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)));

        mvc.perform(get("/api/v1/solutions/{solutionId}/discoveries", solutionId)
                .header("X-Actor-Id", "urn:user:outsider"))
            .andExpect(status().isForbidden());
    }

    @Test
    void configuresDiscoversAndQueriesAReadOnlyDatabaseConnector() throws Exception {
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u6570\u636e\u5e93\u8bed\u4e49\u63a5\u5165\u6d4b\u8bd5",
                      "summary":"\u53ea\u8bfb\u53d1\u73b0\u6570\u636e\u5e93\u7ed3\u6784\u5e76\u6267\u884c\u53d7\u63a7\u67e5\u8be2",
                      "businessGoal":"\u5c06\u4e1a\u52a1\u5e93\u5b57\u6bb5\u6620\u5c04\u4e3a\u672c\u4f53\u6982\u5ff5",
                      "baseIri":"https://example.org/database#",
                      "defaultLanguage":"zh-CN",
                      "capabilityQuestions":[{"question":"\u6570\u636e\u5e93\u4e2d\u6709\u54ea\u4e9b\u9879\u76ee\uff1f","acceptanceCriteria":"\u53ea\u8bfb\u8fd4\u56de\u9879\u76ee\u6807\u8bc6\u548c\u540d\u79f0"}]
                    }
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String solutionId = workspace.at("/solution/id").asText();
        String ontologyProjectId = workspace.at("/solution/ontologyProjectId").asText();

        JsonNode resource = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources", solutionId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u5e73\u53f0\u5143\u6570\u636e\u5e93","resourceType":"DATABASE","connectionMode":"READ_ONLY","endpoint":"%s","description":"\u6d4b\u8bd5\u73af\u5883\u53ea\u8bfb\u6570\u636e\u5e93","mockPayload":""}
                    """.formatted(testH2Endpoint())))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String resourceId = resource.get("id").asText();

        String credentialAlias = testDbCredentialAlias();
        mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/connector-configurations", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"connectorKind":"%s","username":"%s","credentialAlias":"%s","catalogName":"","schemaName":"public","queryTimeoutSeconds":3,"rowLimit":5}
                    """.formatted(testDbConnectorKind(), testDbUsername(), credentialAlias)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.credentialAlias").value(credentialAlias))
            .andExpect(jsonPath("$.secretConfigured").value(true));

        mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/discoveries", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.documentType").value("DATABASE"))
            .andExpect(jsonPath("$.operationCount").value(org.hamcrest.Matchers.greaterThan(3)))
            .andExpect(jsonPath("$.fieldCount").value(org.hamcrest.Matchers.greaterThan(10)))
            .andExpect(jsonPath("$.fields[0].selector").value(org.hamcrest.Matchers.startsWith("db://")));

        mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/query-runs", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sql\":\"SELECT id, name FROM projects ORDER BY created_at DESC\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.columns.length()").value(2))
            .andExpect(jsonPath("$.rows[0].id").exists())
            .andExpect(jsonPath("$.statementSha256").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")));

        JsonNode template = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/query-templates", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u6309\u540d\u79f0\u68c0\u7d22\u9879\u76ee",
                      "description":"\u4f9b\u95ee\u7b54\u548c\u5de5\u5177\u8c03\u7528\u4f7f\u7528\u7684\u53d7\u6cbb\u7406\u67e5\u8be2",
                      "statementTemplate":"SELECT id, name FROM projects WHERE base_iri LIKE :baseIri ORDER BY created_at DESC",
                      "parameters":[{"name":"baseIri","type":"STRING","required":true,"defaultValue":""}],
                      "maskingRules":[
                        {"column":"id","strategy":"HASH","unmaskedRoles":["OWNER"]},
                        {"column":"name","strategy":"PARTIAL","unmaskedRoles":["OWNER"]}
                      ],
                      "allowedRoles":["OWNER","VIEWER"],
                      "hourlyQuotaPerActor":1
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("DRAFT"))
            .andExpect(jsonPath("$.revisionNumber").value(1))
            .andExpect(jsonPath("$.parameters[0].type").value("STRING"))
            .andExpect(jsonPath("$.maskingRules.length()").value(2))
            .andExpect(jsonPath("$.allowedRoles[0]").value("OWNER"))
            .andExpect(jsonPath("$.hourlyQuotaPerActor").value(1))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(post("/api/v1/projects/{projectId}/members", ontologyProjectId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"urn:user:query-consumer\",\"displayName\":\"\u95ee\u7b54\u5e94\u7528\",\"roles\":[\"VIEWER\"]}"))
            .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/{projectId}/members", ontologyProjectId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"urn:user:query-governor\",\"displayName\":\"\u67e5\u8be2\u6cbb\u7406\u5458\",\"roles\":[\"REVIEWER\",\"PUBLISHER\"]}"))
            .andExpect(status().isCreated());

        String revisionId = template.get("revisionId").asText();
        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/review-submissions", revisionId)
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/review-decisions", revisionId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\"}"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/review-decisions", revisionId)
                .header("X-Actor-Id", "urn:user:query-governor")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\",\"reason\":\"\u53c2\u6570\u548c\u8131\u654f\u7b56\u7565\u7b26\u5408\u8981\u6c42\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("APPROVED"));

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/publications", revisionId)
                .header("X-Actor-Id", "urn:user:query-governor"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PUBLISHED"));

        JsonNode toolCatalog = json(mvc.perform(get("/api/v1/solutions/{solutionId}/tool-catalog", solutionId)
                .header("X-Actor-Id", "urn:user:query-consumer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].templateId").value(template.get("id").asText()))
            .andExpect(jsonPath("$[0].revisionId").value(revisionId))
            .andExpect(jsonPath("$[0].resourceId").value(resourceId))
            .andExpect(jsonPath("$[0].parameters.baseIri.type").value("STRING"))
            .andExpect(jsonPath("$[0].allowedRoles.length()").value(2))
            .andExpect(jsonPath("$[0].hourlyQuotaPerActor").value(1))
            .andExpect(jsonPath("$[0].invocationPath").value(org.hamcrest.Matchers.containsString("query-template-revisions")))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(get("/api/v1/solutions/{solutionId}/tool-catalog", solutionId)
                .header("X-Actor-Id", "urn:user:query-governor"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(0));

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/runs", revisionId)
                .header("X-Actor-Id", "urn:user:query-consumer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parameters\":{\"baseIri\":\"%\"}}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.templateId").value(template.get("id").asText()))
            .andExpect(jsonPath("$.templateRevisionId").value(revisionId))
            .andExpect(jsonPath("$.columns[0].masked").value(true))
            .andExpect(jsonPath("$.columns[1].masked").value(true))
            .andExpect(jsonPath("$.rows[0].id").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")))
            .andExpect(jsonPath("$.rows[0].name").value(org.hamcrest.Matchers.containsString("****")))
            .andExpect(jsonPath("$.usage.hourlyLimit").value(1))
            .andExpect(jsonPath("$.usage.remaining").value(0));

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/runs", revisionId)
                .header("X-Actor-Id", "urn:user:query-consumer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parameters\":{\"baseIri\":\"%\"}}"))
            .andExpect(status().isTooManyRequests());

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/runs", revisionId)
                .header("X-Actor-Id", "urn:user:query-governor")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parameters\":{\"baseIri\":\"%\"}}"))
            .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/query-template-revisions/{revisionId}/runs", revisionId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parameters\":{}}"))
            .andExpect(status().isUnprocessableEntity());

        JsonNode toolTest = json(mvc.perform(post("/api/v1/solutions/{solutionId}/capability-tests", solutionId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "resourceId":"%s",
                      "name":"\u771f\u5b9e\u5de5\u5177\u9a8c\u6536",
                      "testMode":"TOOL",
                      "inputText":"\u901a\u8fc7\u5df2\u53d1\u5e03\u5de5\u5177\u68c0\u7d22\u9879\u76ee",
                      "expectedOutput":"\u81f3\u5c11\u8fd4\u56de\u4e00\u884c\u4e14\u5305\u542b id/name",
                      "toolName":"%s",
                      "toolArguments":{"baseIri":"%%"},
                      "assertions":{"minimumRowCount":1,"requiredColumns":["id","name"],"maskedColumns":[]}
                    }
                    """.formatted(resourceId, toolCatalog.get(0).get("name").asText())))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("NOT_RUN"))
            .andExpect(jsonPath("$.toolArguments.baseIri").value("%"))
            .andReturn().getResponse().getContentAsString());

        JsonNode completedToolTest = json(mvc.perform(post("/api/v1/capability-tests/{testId}/runs", toolTest.get("id").asText())
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PASSED"))
            .andExpect(jsonPath("$.lastEvidenceRunId").value(org.hamcrest.Matchers.startsWith("urn:capability-test-run:")))
            .andExpect(jsonPath("$.lastActualOutput").value(org.hamcrest.Matchers.containsString("queryRunId")))
            .andReturn().getResponse().getContentAsString());

        JsonNode evidenceRuns = json(mvc.perform(get("/api/v1/capability-tests/{testId}/runs", toolTest.get("id").asText())
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].id").value(completedToolTest.get("lastEvidenceRunId").asText()))
            .andExpect(jsonPath("$[0].templateRevisionId").value(revisionId))
            .andExpect(jsonPath("$[0].queryRunId").value(org.hamcrest.Matchers.startsWith("urn:connector-query-run:")))
            .andExpect(jsonPath("$[0].parameterSha256").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")))
            .andExpect(jsonPath("$[0].resultSha256").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")))
            .andExpect(jsonPath("$[0].evidenceSha256").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")))
            .andExpect(jsonPath("$[0].rowCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
            .andExpect(jsonPath("$[0].quotaUsed").value(1))
            .andExpect(jsonPath("$[0].assertionResults.length()").value(3))
            .andReturn().getResponse().getContentAsString());
        assertThat(evidenceRuns.get(0).get("evidenceSha256").asText()).isEqualTo(evidenceFingerprint(evidenceRuns.get(0)));

        JsonNode secondRevision = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/query-templates", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "name":"\u6309\u540d\u79f0\u68c0\u7d22\u9879\u76ee",
                      "description":"\u589e\u52a0\u57fa\u7840 IRI \u8f93\u51fa\u5e76\u8c03\u6574\u6d88\u8d39\u7b56\u7565",
                      "statementTemplate":"SELECT id, name, base_iri FROM projects WHERE name LIKE :name ORDER BY created_at DESC",
                      "parameters":[{"name":"name","type":"STRING","required":true,"defaultValue":""}],
                      "maskingRules":[{"column":"id","strategy":"HASH","unmaskedRoles":["OWNER"]}],
                      "allowedRoles":["VIEWER"],
                      "hourlyQuotaPerActor":2
                    }
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.revisionNumber").value(2))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(get("/api/v1/query-template-revisions/{revisionId}/diff", secondRevision.get("revisionId").asText())
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.fromRevisionNumber").value(1))
            .andExpect(jsonPath("$.toRevisionNumber").value(2))
            .andExpect(jsonPath("$.statementChanged").value(true))
            .andExpect(jsonPath("$.maskingRulesRemoved[0]").value("name"))
            .andExpect(jsonPath("$.accessPolicyChanged").value(true))
            .andExpect(jsonPath("$.quotaChanged").value(true));

        mvc.perform(get("/api/v1/solutions/{solutionId}/query-templates", solutionId)
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].name").value("\u6309\u540d\u79f0\u68c0\u7d22\u9879\u76ee"));

        mvc.perform(get("/api/v1/solutions/{solutionId}/query-template-revisions", solutionId)
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].status").value("DRAFT"))
            .andExpect(jsonPath("$[1].status").value("PUBLISHED"));

        mvc.perform(get("/api/v1/solutions/{solutionId}/resources/{resourceId}/query-runs", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].status").value("SUCCEEDED"))
            .andExpect(jsonPath("$[0].templateId").value(template.get("id").asText()))
            .andExpect(jsonPath("$[0].templateRevisionId").value(revisionId))
            .andExpect(jsonPath("$[0].parameterSha256").value(org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")))
            .andExpect(jsonPath("$[0].rowCount").value(org.hamcrest.Matchers.greaterThan(0)));

        mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/query-runs", solutionId, resourceId)
                .header("X-Actor-Id", "urn:user:database-engineer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sql\":\"DELETE FROM projects\"}"))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void completesPortableDeliveryForTwoDifferentDomains() throws Exception {
        var fixtures = java.util.List.of(
            new PortableDomain("industry-chain", "\u4ea7\u4e1a\u94fe\u5173\u7cfb\u4ea4\u4ed8\u6837\u4f8b", "https://example.org/industry-chain#", "Organization", "identifier", "\u7ec4\u7ec7\u5fc5\u987b\u5177\u6709\u6807\u8bc6\u7b26"),
            new PortableDomain("standard-compliance", "\u6807\u51c6\u5408\u89c4\u4ea4\u4ed8\u6837\u4f8b", "https://example.org/standard-compliance#", "Standard", "identifier", "\u6807\u51c6\u5fc5\u987b\u5177\u6709\u6807\u8bc6\u7b26")
        );
        for (PortableDomain fixture : fixtures) {
            String owner = "urn:user:" + fixture.slug() + "-owner";
            String reviewer = "urn:user:" + fixture.slug() + "-reviewer";
            JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"name":"%s","summary":"\u4e24\u9886\u57df\u53ef\u79fb\u690d\u6027\u9a8c\u6536","businessGoal":"\u5b8c\u6210\u6570\u636e\u3001\u5efa\u6a21\u3001\u9a8c\u8bc1\u3001\u5ba1\u6838\u3001\u53d1\u5e03\u548c\u5bfc\u51fa","baseIri":"%s","defaultLanguage":"zh-CN","capabilityQuestions":[{"question":"\u5982\u4f55\u68c0\u7d22\u53d7\u7ba1\u5bf9\u8c61\uff1f","acceptanceCriteria":"\u8fd4\u56de\u53ef\u8ffd\u6eaf\u6807\u8bc6\u7b26"}]}
                        """.formatted(fixture.name(), fixture.baseIri())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            String solutionId = workspace.at("/solution/id").asText();
            String projectId = workspace.at("/solution/ontologyProjectId").asText();
            JsonNode draft = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", owner))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

            JsonNode modeled = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"specVersion":"0.1","id":"urn:changeset:%s-portability","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-25T08:00:00Z","message":"Build portable domain model","operations":[
                          {"op":"createEntity","entityType":"Class","iri":"%s%s"},
                          {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s%s"},
                          {"op":"addAxiom","axiom":{"type":"DatatypePropertyDomain","property":"%s%s","domain":"%s%s"}},
                          {"op":"addAxiom","axiom":{"type":"DatatypePropertyRange","property":"%s%s","range":"http://www.w3.org/2001/XMLSchema#string"}},
                          {"op":"addShape","shape":{"id":"%s%sShape","targetClass":"%s%s","path":"%s%s","minCount":1,"message":"%s","language":"zh-CN"}}
                        ]}
                        """.formatted(fixture.slug(), projectId, draft.get("revision").asText(), owner,
                            fixture.baseIri(), fixture.className(), fixture.baseIri(), fixture.propertyName(),
                            fixture.baseIri(), fixture.propertyName(), fixture.baseIri(), fixture.className(),
                            fixture.baseIri(), fixture.propertyName(),
                            fixture.baseIri(), fixture.className(), fixture.baseIri(), fixture.className(),
                            fixture.baseIri(), fixture.propertyName(), fixture.shapeMessage())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            mvc.perform(post("/api/v1/projects/{projectId}/validation-runs", projectId).header("X-Actor-Id", owner))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("passed"));

            JsonNode resource = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources", solutionId)
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"name":"%s \u6837\u4f8b\u6570\u636e","resourceType":"API","connectionMode":"MOCK","endpoint":"mock://%s/catalog","description":"\u65e0\u51ed\u636e\u672c\u5730\u6837\u4f8b","mockPayload":"{\\"identifier\\":\\"%s-001\\"}"}
                        """.formatted(fixture.name(), fixture.slug(), fixture.slug())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            String resourceId = resource.get("id").asText();
            mvc.perform(post("/api/v1/solutions/{solutionId}/mappings", solutionId)
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"resourceId":"%s","sourceSelector":"$.identifier","targetIri":"%s%s","transformExpression":"identity"}
                        """.formatted(resourceId, fixture.baseIri(), fixture.propertyName())))
                .andExpect(status().isCreated());
            JsonNode capabilityTest = json(mvc.perform(post("/api/v1/solutions/{solutionId}/capability-tests", solutionId)
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"resourceId":"%s","name":"%s \u80fd\u529b\u9a8c\u6536","testMode":"QUERY","inputText":"\u67e5\u8be2\u6807\u8bc6\u7b26","expectedOutput":"%s-001","mockOutput":"\u547d\u4e2d %s-001"}
                        """.formatted(resourceId, fixture.name(), fixture.slug(), fixture.slug())))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            mvc.perform(post("/api/v1/capability-tests/{testId}/runs", capabilityTest.get("id").asText()).header("X-Actor-Id", owner))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PASSED"));

            mvc.perform(post("/api/v1/projects/{projectId}/members", projectId).header("X-Actor-Id", owner)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"actorId":"%s","displayName":"\u72ec\u7acb\u5ba1\u6838\u4eba","roles":["REVIEWER","PUBLISHER"]}
                        """.formatted(reviewer)))
                .andExpect(status().isCreated());
            JsonNode review = json(mvc.perform(post("/api/v1/projects/{projectId}/reviews", projectId).header("X-Actor-Id", owner)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":\"" + modeled.get("revision").asText() + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            mvc.perform(post("/api/v1/reviews/{reviewId}/decisions", review.get("id").asText()).header("X-Actor-Id", reviewer)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"approve\",\"reason\":\"\u9886\u57df\u6837\u4f8b\u901a\u8fc7\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("approved"));
            JsonNode release = json(mvc.perform(post("/api/v1/projects/{projectId}/releases", projectId).header("X-Actor-Id", reviewer)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"0.1.0\",\"reviewId\":\"" + review.get("id").asText() + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            byte[] releasePackage = mvc.perform(get(release.get("downloadUrl").asText()).header("X-Actor-Id", reviewer))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/zip"))
                .andReturn().getResponse().getContentAsByteArray();
            assertThat(zipEntries(releasePackage)).contains("manifest.json", "ontology.ttl", "shapes.ttl", "timeline.ttl", "provenance.ttl");
        }
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }

    private record PortableDomain(String slug, String name, String baseIri, String className, String propertyName, String shapeMessage) {}

    private String evidenceFingerprint(JsonNode run) throws Exception {
        var evidence = objectMapper.createObjectNode();
        for (String field : new String[] {
            "testId", "solutionId", "resourceId", "testMode", "status", "toolName", "templateRevisionId", "queryRunId",
            "parameterSha256", "resultSha256", "rowCount", "quotaUsed", "quotaRemaining", "maskedColumns"
        }) evidence.set(field, run.get(field));
        evidence.set("assertions", run.get("assertionResults"));
        evidence.set("executedBy", run.get("executedBy"));
        evidence.set("executedAt", run.get("executedAt"));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(objectMapper.writeValueAsBytes(evidence));
        return "sha256:" + HexFormat.of().formatHex(digest);
    }

    private static Set<String> zipEntries(byte[] zip) throws Exception {
        Set<String> names = new HashSet<>();
        try (ZipInputStream input = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) names.add(entry.getName());
        }
        return names;
    }
}
