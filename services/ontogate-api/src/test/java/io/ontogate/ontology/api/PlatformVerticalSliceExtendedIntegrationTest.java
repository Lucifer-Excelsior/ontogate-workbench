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
class PlatformVerticalSliceExtendedIntegrationTest {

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
    void preflightsAiOperationsWithoutMutatingTheOntology() throws Exception {
        String actor = "urn:user:ai-preflight-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"AI \u9884\u68c0\u9a8c\u6536\",\"baseIri\":\"https://example.org/ai-preflight#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        String revision = project.get("revision").asText();

        mvc.perform(post("/api/v1/projects/{projectId}/ai-change-proposals/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/ai-preflight#CandidateConcept"}
                    ]}
                    """.formatted(revision)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.operationCount").value(1))
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.candidateRevision").value(org.hamcrest.Matchers.startsWith("sha256:")))
            .andExpect(jsonPath("$.shaclImpact.introducedCount").value(0))
            .andExpect(jsonPath("$.shaclImpact.existingCount").value(0))
            .andExpect(jsonPath("$.operationImpacts[0].introducedShaclCount").value(0))
            .andExpect(jsonPath("$.operationImpacts[0].resolvedShaclCount").value(0))
            .andExpect(jsonPath("$.blockers.length()").value(0));

        mvc.perform(post("/api/v1/projects/{projectId}/ai-change-proposals/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","operations":[
                      {"op":"addShape","shape":{"id":"https://example.org/ai-preflight#OntologyShape","targetClass":"http://www.w3.org/2002/07/owl#Ontology","path":"https://example.org/ai-preflight#requiredValue","minCount":1,"message":"Required ontology value"}}
                    ]}
                    """.formatted(revision)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.shaclConforms").value(false))
            .andExpect(jsonPath("$.shaclImpact.baselineViolationCount").value(0))
            .andExpect(jsonPath("$.shaclImpact.candidateViolationCount").value(1))
            .andExpect(jsonPath("$.shaclImpact.introducedCount").value(1))
            .andExpect(jsonPath("$.shaclImpact.existingCount").value(0))
            .andExpect(jsonPath("$.shaclImpact.resolvedCount").value(0))
            .andExpect(jsonPath("$.operationImpacts[0].operation").value("addShape"))
            .andExpect(jsonPath("$.operationImpacts[0].introducedShaclCount").value(1))
            .andExpect(jsonPath("$.unattributedIntroducedCount").value(0))
            .andExpect(jsonPath("$.blockers[0].code").value("NEW_SHACL_VIOLATION"));

        mvc.perform(post("/api/v1/projects/{projectId}/ai-change-proposals/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/ai-preflight"}
                    ]}
                    """.formatted(revision)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.blockers[0].code").value("OPERATION_REJECTED"));

        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(revision))
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("CandidateConcept"))));

        JsonNode shaped = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets?enforceGate=false", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:ai-preflight-shape","projectId":"%s","baseRevision":"%s","createdAt":"2026-07-26T00:00:00Z","message":"Add baseline shape","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"addShape","shape":{"id":"https://example.org/ai-preflight#OntologyShape","targetClass":"http://www.w3.org/2002/07/owl#Ontology","path":"https://example.org/ai-preflight#requiredValue","minCount":1,"message":"Required ontology value"}}
                    ]}
                    """.formatted(projectId, revision, actor)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String shapedRevision = shaped.get("revision").asText();

        mvc.perform(post("/api/v1/projects/{projectId}/ai-change-proposals/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","operations":[
                      {"op":"setAnnotation","iri":"https://example.org/ai-preflight","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Ontology","language":"en"}
                    ]}
                    """.formatted(shapedRevision)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shaclImpact.introducedCount").value(0))
            .andExpect(jsonPath("$.shaclImpact.existingCount").value(1))
            .andExpect(jsonPath("$.shaclImpact.resolvedCount").value(0))
            .andExpect(jsonPath("$.operationImpacts[0].introducedShaclCount").value(0))
            .andExpect(jsonPath("$.operationImpacts[0].resolvedShaclCount").value(0))
            .andExpect(jsonPath("$.warnings[0].code").value("EXISTING_SHACL_VIOLATION"));

        mvc.perform(post("/api/v1/projects/{projectId}/ai-change-proposals/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","operations":[
                      {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"https://example.org/ai-preflight","property":"https://example.org/ai-preflight#requiredValue","value":"complete"}}
                    ]}
                    """.formatted(shapedRevision)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shaclConforms").value(true))
            .andExpect(jsonPath("$.shaclImpact.introducedCount").value(0))
            .andExpect(jsonPath("$.shaclImpact.existingCount").value(0))
            .andExpect(jsonPath("$.shaclImpact.resolvedCount").value(1))
            .andExpect(jsonPath("$.operationImpacts[0].resolvedShaclCount").value(1));
    }

    @Test
    void previewsPartiallyAcceptsAndAtomicallyAppliesAnAiChangeProposal() throws Exception {
        String actor = "urn:user:ai-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"AI \u534f\u4f5c\u9a8c\u6536\",\"baseIri\":\"https://example.org/ai#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        JsonNode proposal = json(mvc.perform(post("/api/v1/projects/{projectId}/ai-change-proposals", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","title":"\u5efa\u8bae\u65b0\u589e\u4e24\u4e2a\u6982\u5ff5","instruction":"\u4ece\u53d7\u63a7\u8bc1\u636e\u4e2d\u63d0\u53d6\u6982\u5ff5","model":"local-review-fixture","evidence":["urn:evidence:ai-review-001"],"operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/ai#AcceptedConcept"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/ai#RejectedConcept"}
                    ]}
                    """.formatted(project.get("revision").asText())))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("REVIEWING"))
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.items[0].decision").value("PENDING"))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(post("/api/v1/ai-change-proposals/{proposalId}/apply", proposal.get("id").asText()).header("X-Actor-Id", actor))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/ai-change-proposal-items/{itemId}/decision", proposal.at("/items/0/id").asText()).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON).content("{\"accepted\":true,\"reason\":\"\u8bed\u4e49\u660e\u786e\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].decision").value("ACCEPTED"));
        mvc.perform(post("/api/v1/ai-change-proposal-items/{itemId}/decision", proposal.at("/items/1/id").asText()).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON).content("{\"accepted\":false,\"reason\":\"\u8bc1\u636e\u4e0d\u8db3\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[1].decision").value("REJECTED"));

        mvc.perform(post("/api/v1/ai-change-proposals/{proposalId}/apply", proposal.get("id").asText()).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.acceptedCount").value(1))
            .andExpect(jsonPath("$.rejectedCount").value(1))
            .andExpect(jsonPath("$.revision").value(org.hamcrest.Matchers.startsWith("sha256:")));
        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.containsString("AcceptedConcept")))
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("RejectedConcept"))));
        mvc.perform(get("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].sourceKind").value("ai"));
        mvc.perform(get("/api/v1/projects/{projectId}/ai-change-proposals", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("APPLIED"));
    }

    @Test
    void managesProjectNamespacesWithReservedBindingsValidationAndAudit() throws Exception {
        String actor = "urn:user:namespace-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u547d\u540d\u7a7a\u95f4\u9a8c\u6536\",\"baseIri\":\"https://example.org/ns#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();

        mvc.perform(get("/api/v1/projects/{projectId}/namespaces", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].prefix").value("base"))
            .andExpect(jsonPath("$[0].namespaceIri").value("https://example.org/ns#"))
            .andExpect(jsonPath("$[0].builtIn").value(true))
            .andExpect(jsonPath("$[5].prefix").value("sh"));

        mvc.perform(put("/api/v1/projects/{projectId}/namespaces", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"namespaces":[
                      {"prefix":"ontogate","namespaceIri":"https://w3id.org/ontogate-workbench/core#","label":"OntoGate Core Vocabulary"},
                      {"prefix":"schema","namespaceIri":"https://schema.org/","label":"Schema.org"}
                    ]}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[6].prefix").value("ontogate"))
            .andExpect(jsonPath("$[7].prefix").value("schema"));

        mvc.perform(put("/api/v1/projects/{projectId}/namespaces", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"namespaces\":[{\"prefix\":\"owl\",\"namespaceIri\":\"https://invalid.example/\",\"label\":\"\u51b2\u7a81\"}]}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/v1/projects/{projectId}/audit-events", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].eventType", org.hamcrest.Matchers.hasItem("project.namespaces.updated")));
    }

    @Test
    void pagesSearchesAndDiagnosesTheEntityCatalog() throws Exception {
        String actor = "urn:user:catalog-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5c42\u7ea7\u76ee\u5f55\u9a8c\u6536\",\"baseIri\":\"https://example.org/catalog#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        var importRequest = objectMapper.createObjectNode();
        importRequest.put("format", "TURTLE");
        importRequest.put("baseRevision", project.get("revision").asText());
        importRequest.put("content", """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            <https://example.org/catalog#Alpha> a owl:Class ; rdfs:subClassOf <https://example.org/catalog#Beta> .
            <https://example.org/catalog#Beta> a owl:Class ; rdfs:subClassOf <https://example.org/catalog#Alpha> .
            <https://example.org/catalog#Gamma> a owl:Class ; rdfs:subClassOf <https://external.example/Parent> .
            """);
        mvc.perform(post("/api/v1/projects/{projectId}/imports", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(importRequest)))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/projects/{projectId}/entity-catalog", projectId).header("X-Actor-Id", actor)
                .param("kind", "CLASS").param("offset", "0").param("limit", "2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(3))
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.hasMore").value(true))
            .andExpect(jsonPath("$.items[0].cyclic").value(true));
        mvc.perform(get("/api/v1/projects/{projectId}/entity-catalog", projectId).header("X-Actor-Id", actor)
                .param("kind", "CLASS").param("query", "Gamma"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].unresolvedParent").value(true))
            .andExpect(jsonPath("$.items[0].parentIds[0]").value("https://external.example/Parent"));
        mvc.perform(get("/api/v1/projects/{projectId}/entity-catalog", projectId).header("X-Actor-Id", actor)
                .param("kind", "NOT_A_KIND"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(get("/api/v1/projects/{projectId}/class-hierarchy", projectId).header("X-Actor-Id", actor)
                .param("offset", "0").param("limit", "2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(3))
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.hasMore").value(true));
        mvc.perform(get("/api/v1/projects/{projectId}/class-hierarchy", projectId).header("X-Actor-Id", actor)
                .param("parentIri", "https://example.org/catalog#Beta"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].id").value("https://example.org/catalog#Alpha"))
            .andExpect(jsonPath("$.items[0].parentIds[0]").value("https://example.org/catalog#Beta"));
    }

    @Test
    void boundsTheCanvasWhilePagingEveryEntityLayer() throws Exception {
        String actor = "urn:user:large-ontology-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u8f83\u5927\u672c\u4f53\u9a8c\u6536\",\"baseIri\":\"https://example.org/large#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        StringBuilder turtle = new StringBuilder("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n");
        for (int index = 0; index < 205; index++) turtle.append("<https://example.org/large#Class%03d> a owl:Class .\n".formatted(index));
        for (int index = 0; index < 60; index++) turtle.append("<https://example.org/large#objectProperty%03d> a owl:ObjectProperty .\n".formatted(index));
        for (int index = 0; index < 60; index++) turtle.append("<https://example.org/large#dataProperty%03d> a owl:DatatypeProperty .\n".formatted(index));
        for (int index = 0; index < 110; index++) turtle.append("<https://example.org/large#individual%03d> a owl:NamedIndividual .\n".formatted(index));
        var importRequest = objectMapper.createObjectNode();
        importRequest.put("format", "TURTLE");
        importRequest.put("baseRevision", project.get("revision").asText());
        importRequest.put("content", turtle.toString());
        mvc.perform(post("/api/v1/projects/{projectId}/imports", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(importRequest)))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/projects/{projectId}/graph", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.truncated").value(true))
            .andExpect(jsonPath("$.totalNodeCount").value(435))
            .andExpect(jsonPath("$.visibleNodeCount").value(200))
            .andExpect(jsonPath("$.truncationReason").value(org.hamcrest.Matchers.containsString("paginated entity catalog")));
        mvc.perform(get("/api/v1/projects/{projectId}/entity-catalog", projectId).header("X-Actor-Id", actor)
                .param("kind", "PROPERTY").param("offset", "0").param("limit", "50"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(120))
            .andExpect(jsonPath("$.items.length()").value(50))
            .andExpect(jsonPath("$.hasMore").value(true));
        mvc.perform(get("/api/v1/projects/{projectId}/entity-catalog", projectId).header("X-Actor-Id", actor)
                .param("kind", "INDIVIDUAL").param("query", "individual109"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].kind").value("INDIVIDUAL"));
    }

    @Test
    void separatesExplicitAndElkInferredNavigableRelationships() throws Exception {
        String actor = "urn:user:relationship-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5173\u7cfb\u5bfc\u822a\u9a8c\u6536\",\"baseIri\":\"https://example.org/relations#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:relationship-navigation","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T00:00:00Z","message":"\u5efa\u7acb\u4e09\u7ea7\u7c7b\u5c42\u7ea7","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/relations#Leaf"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/relations#Middle"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/relations#Root"},
                      {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"https://example.org/relations#Leaf","superClass":"https://example.org/relations#Middle"}},
                      {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"https://example.org/relations#Middle","superClass":"https://example.org/relations#Root"}}
                    ]}
                    """.formatted(projectId, project.get("revision").asText(), actor)))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/projects/{projectId}/entities/relationships", projectId).header("X-Actor-Id", actor)
                .param("iri", "https://example.org/relations#Leaf"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.owlProfile").value("OWL 2 EL"))
            .andExpect(jsonPath("$.reasoner").value("ELK 0.6.0"))
            .andExpect(jsonPath("$.explicitRelationshipCount").value(1))
            .andExpect(jsonPath("$.inferredRelationshipCount").value(1))
            .andExpect(jsonPath("$.truncated").value(false))
            .andExpect(jsonPath("$.explicitRelationships.length()").value(1))
            .andExpect(jsonPath("$.explicitRelationships[0].object").value("https://example.org/relations#Middle"))
            .andExpect(jsonPath("$.explicitRelationships[0].provenance").value("EXPLICIT"))
            .andExpect(jsonPath("$.inferredRelationships.length()").value(1))
            .andExpect(jsonPath("$.inferredRelationships[0].object").value("https://example.org/relations#Root"))
            .andExpect(jsonPath("$.inferredRelationships[0].provenance").value("INFERRED"))
            .andExpect(jsonPath("$.limitations").value(org.hamcrest.Matchers.containsString("does not claim full OWL 2 DL")));

        mvc.perform(get("/api/v1/projects/{projectId}/graph/neighborhood", projectId).header("X-Actor-Id", actor)
                .param("iri", "https://example.org/relations#Leaf").param("depth", "1").param("limit", "40"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.focusIri").value("https://example.org/relations#Leaf"))
            .andExpect(jsonPath("$.nodes.length()").value(2))
            .andExpect(jsonPath("$.edges.length()").value(1))
            .andExpect(jsonPath("$.distances['https://example.org/relations#Leaf']").value(0))
            .andExpect(jsonPath("$.distances['https://example.org/relations#Middle']").value(1))
            .andExpect(jsonPath("$.truncated").value(false));

        mvc.perform(get("/api/v1/projects/{projectId}/entity-context", projectId).header("X-Actor-Id", actor)
                .param("iri", "https://example.org/relations#Leaf"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.selectedIri").value("https://example.org/relations#Leaf"))
            .andExpect(jsonPath("$.detail.iri").value("https://example.org/relations#Leaf"))
            .andExpect(jsonPath("$.relationships.explicitRelationships.length()").value(1))
            .andExpect(jsonPath("$.relationships.inferredRelationships.length()").value(1))
            .andExpect(jsonPath("$.neighborhood.nodes.length()").value(2))
            .andExpect(jsonPath("$.impact.riskLevel").value("LOCAL_ONLY"))
            .andExpect(jsonPath("$.impact.outgoingStatementCount").value(2))
            .andExpect(jsonPath("$.impact.mappingCount").value(0))
            .andExpect(jsonPath("$.revision").isNotEmpty());
    }

    @Test
    void preflightsBatchOperationsWithoutMutationThenAppliesThemAtomically() throws Exception {
        String actor = "urn:user:batch-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u6279\u91cf\u64cd\u4f5c\u9a8c\u6536\",\"baseIri\":\"https://example.org/batch#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        JsonNode created = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:batch-fixture","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T00:00:00Z","message":"\u5efa\u7acb\u6279\u91cf\u6837\u4f8b","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/batch#Alpha"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/batch#Beta"}
                    ]}
                    """.formatted(projectId, project.get("revision").asText(), actor)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String baseRevision = created.get("revision").asText();
        String operations = """
            [{"op":"deprecateEntity","iri":"https://example.org/batch#Alpha","reason":"\u6279\u91cf\u6cbb\u7406"},
             {"op":"deprecateEntity","iri":"https://example.org/batch#Beta","reason":"\u6279\u91cf\u6cbb\u7406"}]
            """;
        JsonNode preflight = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(baseRevision, operations)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.operationCount").value(2))
            .andExpect(jsonPath("$.applicable").value(true))
            .andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(baseRevision))
            .andExpect(jsonPath("$.turtle").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("deprecated"))));
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:batch-apply","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T00:01:00Z","message":"\u6279\u91cf\u5e9f\u5f03\u5b9e\u4f53","operations":%s}
                    """.formatted(projectId, baseRevision, actor, operations)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.revision").value(preflight.get("candidateRevision").asText()));
        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("Alpha")))
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("Beta")))
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("deprecated")));
    }

    @Test
    void safelyCopiesMovesMergesAndRenamesEntitiesWithShapeReferences() throws Exception {
        String actor = "urn:user:safe-refactor-modeler";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5b89\u5168\u91cd\u6784\u9a8c\u6536\",\"summary\":\"\u9a8c\u8bc1\u672c\u4f53\u53ca\u4e0b\u6e38\u5f15\u7528\u7684\u4e00\u81f4\u91cd\u6784\",\"businessGoal\":\"\u5b89\u5168\u6f14\u8fdb\u751f\u4ea7\u672c\u4f53\",\"baseIri\":\"https://example.org/refactor#\",\"defaultLanguage\":\"zh-CN\",\"capabilityQuestions\":[{\"question\":\"\u6e90\u6982\u5ff5\u5982\u4f55\u88ab\u4f7f\u7528\uff1f\",\"acceptanceCriteria\":\"\u6620\u5c04\u4e0e\u80fd\u529b\u8986\u76d6\u4fdd\u6301\u6709\u6548\"}]}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String solutionId = workspace.at("/solution/id").asText();
        String projectId = workspace.at("/solution/ontologyProjectId").asText();
        String questionId = workspace.at("/capabilityQuestions/0/id").asText();
        JsonNode project = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode seeded = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:refactor-seed","projectId":"%s","baseRevision":"%s","source":{"kind":"human"},"createdAt":"2026-07-27T00:00:00Z","message":"\u5efa\u7acb\u5b89\u5168\u91cd\u6784\u6837\u4f8b","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/refactor#ParentA"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/refactor#ParentB"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/refactor#Source"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/refactor#Target"},
                      {"op":"createEntity","entityType":"DatatypeProperty","iri":"https://example.org/refactor#code"},
                      {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"https://example.org/refactor#Source","superClass":"https://example.org/refactor#ParentA"}},
                      {"op":"addAxiom","axiom":{"type":"DatatypePropertyDomain","property":"https://example.org/refactor#code","domain":"https://example.org/refactor#Source"}},
                      {"op":"addShape","shape":{"id":"https://example.org/refactor#SourceShape","targetClass":"https://example.org/refactor#Source","path":"https://example.org/refactor#code","minCount":1}}
                    ]}
                    """.formatted(projectId, project.get("revision").asText())))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        JsonNode resource = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources", solutionId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u5b89\u5168\u91cd\u6784\u6837\u4f8b\u6570\u636e\",\"resourceType\":\"API\",\"connectionMode\":\"MOCK\",\"endpoint\":\"mock://safe-refactor\",\"description\":\"\u9a8c\u8bc1\u5f53\u524d\u6620\u5c04\u5f15\u7528\u8fc1\u79fb\",\"mockPayload\":\"{\\\"source\\\":\\\"A\\\"}\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/solutions/{solutionId}/mappings", solutionId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"resourceId\":\"%s\",\"sourceSelector\":\"$.source\",\"targetIri\":\"https://example.org/refactor#Source\",\"mappingKind\":\"SCALAR\",\"transformExpression\":\"identity\"}".formatted(resource.get("id").asText())))
            .andExpect(status().isCreated());
        jdbcTemplate.update("INSERT INTO capability_question_entity_bindings(project_id,question_id,entity_iri,coverage_kind,rationale,updated_by,updated_at) VALUES (?,?,?,'CONFIRMED','Source concept covers competency question',?,CURRENT_TIMESTAMP)",
            projectId, questionId, "https://example.org/refactor#Source", actor);
        String operations = """
            [{"op":"moveClass","iri":"https://example.org/refactor#Source","oldParentIri":"https://example.org/refactor#ParentA","newParentIri":"https://example.org/refactor#ParentB"},
             {"op":"copyEntity","iri":"https://example.org/refactor#Source","newIri":"https://example.org/refactor#Copy"},
             {"op":"mergeEntity","iri":"https://example.org/refactor#Copy","targetIri":"https://example.org/refactor#Target","reason":"\u5408\u5e76\u91cd\u590d\u6982\u5ff5"},
             {"op":"renameIri","iri":"https://example.org/refactor#Source","newIri":"https://example.org/refactor#Renamed"}]
            """;
        JsonNode preflight = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(seeded.get("revision").asText(), operations)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.operationCount").value(4))
            .andExpect(jsonPath("$.applicable").value(true))
            .andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:safe-refactor","projectId":"%s","baseRevision":"%s","source":{"kind":"human"},"createdAt":"2026-07-27T00:01:00Z","message":"\u590d\u5236\u3001\u79fb\u52a8\u3001\u5408\u5e76\u5e76\u91cd\u547d\u540d","operations":%s}
                    """.formatted(projectId, seeded.get("revision").asText(), operations)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.revision").value(preflight.get("candidateRevision").asText()));
        assertThat(jdbcTemplate.queryForObject("SELECT target_iri FROM semantic_mappings WHERE solution_id=?", String.class, solutionId))
            .isEqualTo("https://example.org/refactor#Renamed");
        assertThat(jdbcTemplate.queryForObject("SELECT entity_iri FROM capability_question_entity_bindings WHERE project_id=? AND question_id=?", String.class, projectId, questionId))
            .isEqualTo("https://example.org/refactor#Renamed");
        mvc.perform(get("/api/v1/projects/{projectId}/reference-rewrites", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[*].operationKind", org.hamcrest.Matchers.hasItems("mergeEntity", "renameIri")))
            .andExpect(jsonPath("$[*].status", org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.is("ACTIVE"))));
        mvc.perform(get("/api/v1/projects/{projectId}/entity-context", projectId).header("X-Actor-Id", actor)
                .param("iri", "https://example.org/refactor#Renamed"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.detail.shapes.length()").value(1))
            .andExpect(jsonPath("$.relationships.explicitRelationships[*].otherIri",
                org.hamcrest.Matchers.hasItem("https://example.org/refactor#ParentB")));
        mvc.perform(get("/api/v1/projects/{projectId}/entities", projectId).header("X-Actor-Id", actor)
                .param("iri", "https://example.org/refactor#Copy"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.deprecated").value(true))
            .andExpect(jsonPath("$.outgoing[*].object", org.hamcrest.Matchers.hasItem("https://example.org/refactor#Target")));
        mvc.perform(post("/api/v1/projects/{projectId}/restores", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetRevision\":\"%s\",\"expectedRevision\":\"%s\",\"reason\":\"\u64a4\u9500\u5b89\u5168\u91cd\u6784\"}".formatted(seeded.get("revision").asText(), preflight.get("candidateRevision").asText())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(seeded.get("revision").asText()));
        assertThat(jdbcTemplate.queryForObject("SELECT target_iri FROM semantic_mappings WHERE solution_id=?", String.class, solutionId))
            .isEqualTo("https://example.org/refactor#Source");
        assertThat(jdbcTemplate.queryForObject("SELECT entity_iri FROM capability_question_entity_bindings WHERE project_id=? AND question_id=?", String.class, projectId, questionId))
            .isEqualTo("https://example.org/refactor#Source");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ontology_reference_rewrites WHERE project_id=? AND status='REVERTED'", Integer.class, projectId))
            .isEqualTo(2);
        mvc.perform(get("/api/v1/projects/{projectId}/reference-rewrites", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].status", org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.is("REVERTED"))));
        mvc.perform(post("/api/v1/projects/{projectId}/restores", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetRevision\":\"%s\",\"expectedRevision\":\"%s\",\"reason\":\"\u91cd\u505a\u5b89\u5168\u91cd\u6784\"}".formatted(preflight.get("candidateRevision").asText(), seeded.get("revision").asText())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(preflight.get("candidateRevision").asText()));
        assertThat(jdbcTemplate.queryForObject("SELECT target_iri FROM semantic_mappings WHERE solution_id=?", String.class, solutionId))
            .isEqualTo("https://example.org/refactor#Renamed");
        assertThat(jdbcTemplate.queryForObject("SELECT entity_iri FROM capability_question_entity_bindings WHERE project_id=? AND question_id=?", String.class, projectId, questionId))
            .isEqualTo("https://example.org/refactor#Renamed");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ontology_reference_rewrites WHERE project_id=? AND status='ACTIVE'", Integer.class, projectId))
            .isEqualTo(2);
    }

    @Test
    void appliesCommonOwlAndRichShaclConstraintsWithoutRawRdf() throws Exception {
        String actor = "urn:user:structured-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u7ed3\u6784\u5316\u8bed\u4e49\u9a8c\u6536\",\"baseIri\":\"https://example.org/structured#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:structured-owl-shacl","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T00:00:00Z","message":"\u7ed3\u6784\u5316 OWL \u4e0e SHACL","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/structured#Organization"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/structured#Institution"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/structured#Person"},
                      {"op":"createEntity","entityType":"ObjectProperty","iri":"https://example.org/structured#memberOf"},
                      {"op":"createEntity","entityType":"ObjectProperty","iri":"https://example.org/structured#affiliatedWith"},
                      {"op":"createEntity","entityType":"DatatypeProperty","iri":"https://example.org/structured#code"},
                      {"op":"addAxiom","axiom":{"type":"EquivalentClasses","classIri":"https://example.org/structured#Organization","equivalentClass":"https://example.org/structured#Institution"}},
                      {"op":"addAxiom","axiom":{"type":"DisjointClasses","classIri":"https://example.org/structured#Organization","disjointClass":"https://example.org/structured#Person"}},
                      {"op":"addAxiom","axiom":{"type":"SubObjectPropertyOf","subProperty":"https://example.org/structured#memberOf","superProperty":"https://example.org/structured#affiliatedWith"}},
                      {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"https://example.org/structured#affiliatedWith","characteristic":"http://www.w3.org/2002/07/owl#TransitiveProperty"}},
                      {"op":"addShape","shape":{"id":"https://example.org/structured#OrganizationCodeShape","targetClass":"https://example.org/structured#Organization","path":"https://example.org/structured#code","minCount":1,"maxCount":1,"datatype":"http://www.w3.org/2001/XMLSchema#string","nodeKind":"http://www.w3.org/ns/shacl#Literal","pattern":"^[A-Z]{2}-[0-9]{4}$","minLength":7,"maxLength":7,"severity":"http://www.w3.org/ns/shacl#Violation","message":"\u7f16\u7801\u683c\u5f0f\u9519\u8bef","language":"zh-CN"}}
                    ]}
                    """.formatted(projectId, project.get("revision").asText(), actor)))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/projects/{projectId}/entities", projectId).header("X-Actor-Id", actor)
                .param("iri", "https://example.org/structured#Organization"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shapes[0].datatype").value("http://www.w3.org/2001/XMLSchema#string"))
            .andExpect(jsonPath("$.shapes[0].nodeKind").value("http://www.w3.org/ns/shacl#Literal"))
            .andExpect(jsonPath("$.shapes[0].pattern").value("^[A-Z]{2}-[0-9]{4}$"))
            .andExpect(jsonPath("$.shapes[0].minLength").value(7))
            .andExpect(jsonPath("$.shapes[0].severity").value("http://www.w3.org/ns/shacl#Violation"));

        JsonNode draft = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("equivalentClass")))
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("disjointWith")))
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("subPropertyOf")))
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.containsString("TransitiveProperty")))
            .andReturn().getResponse().getContentAsString());
        String revision = draft.get("revision").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/changesets/preflight", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":[{\"op\":\"addShape\",\"shape\":{\"id\":\"https://example.org/structured#InvalidShape\",\"targetClass\":\"https://example.org/structured#Organization\",\"path\":\"https://example.org/structured#code\",\"minLength\":9,\"maxLength\":2}}]}".formatted(revision)))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void exportsStandardRdfFormatsAndRestoresAnImmutableRevision() throws Exception {
        String actor = "urn:user:revision-modeler";
        JsonNode project = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u4fee\u8ba2\u5f80\u8fd4\u9a8c\u6536\",\"baseIri\":\"https://example.org/roundtrip#\",\"defaultLanguage\":\"zh-CN\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.get("id").asText();
        String baseRevision = project.get("revision").asText();
        JsonNode changed = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:roundtrip-export","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T00:00:00Z","message":"\u5efa\u7acb\u5f80\u8fd4\u5b9e\u4f53","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/roundtrip#ExportedClass"},
                      {"op":"setAnnotation","iri":"https://example.org/roundtrip#ExportedClass","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u5f80\u8fd4\u7c7b","language":"zh-CN"},
                      {"op":"createEntity","entityType":"DatatypeProperty","iri":"https://example.org/roundtrip#code"},
                      {"op":"addShape","shape":{"id":"https://example.org/roundtrip#ExportedClassShape","targetClass":"https://example.org/roundtrip#ExportedClass","path":"https://example.org/roundtrip#code","minCount":1,"message":"\u9700\u8981\u7f16\u7801","language":"zh-CN"}}
                    ]}
                    """.formatted(projectId, baseRevision, actor)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String changedRevision = changed.get("revision").asText();

        Map<String, String> exports = new java.util.LinkedHashMap<>();
        for (String format : new String[] {"TURTLE", "RDFXML", "JSONLD", "NTRIPLES"}) {
            byte[] exported = mvc.perform(get("/api/v1/projects/{projectId}/exports", projectId)
                    .header("X-Actor-Id", actor).param("format", format).param("revision", changedRevision))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
            assertThat(new String(exported, StandardCharsets.UTF_8)).contains("ExportedClass");
            exports.put(format, new String(exported, StandardCharsets.UTF_8));
        }
        for (var exported : exports.entrySet()) {
            String suffix = exported.getKey().toLowerCase();
            JsonNode importTarget = json(mvc.perform(post("/api/v1/projects").header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"\u5f80\u8fd4\u5bfc\u5165-%s\",\"baseIri\":\"https://example.org/roundtrip-target/%s#\",\"defaultLanguage\":\"zh-CN\"}".formatted(exported.getKey(), suffix)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            var importRequest = objectMapper.createObjectNode()
                .put("format", exported.getKey())
                .put("content", exported.getValue())
                .put("baseRevision", importTarget.get("revision").asText());
            mvc.perform(post("/api/v1/projects/{projectId}/imports", importTarget.get("id").asText())
                    .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(importRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shapeStatementCount").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.ontologyStatementCount").value(org.hamcrest.Matchers.greaterThan(2)));
        }
        mvc.perform(get("/api/v1/projects/{projectId}/exports", projectId)
                .header("X-Actor-Id", actor).param("format", "CSV"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/v1/projects/{projectId}/restores", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetRevision\":\"%s\",\"expectedRevision\":\"%s\",\"reason\":\"\u6d4f\u89c8\u5668\u64a4\u9500\u9a8c\u6536\"}".formatted(baseRevision, changedRevision)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(baseRevision));
        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.turtle", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("ExportedClass"))));
        mvc.perform(get("/api/v1/projects/{projectId}/audit-events", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].eventType", org.hamcrest.Matchers.hasItem("project.revision.restored")));
    }

    @Test
    void materializesARealReadOnlyDatabaseIntoARevisionBoundABox() throws Exception {
        String actor = "urn:user:database-materialization-owner";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u6570\u636e\u5e93 ABox \u56de\u5f52","summary":"\u4ece\u771f\u5b9e H2 \u8868\u751f\u6210\u5b9e\u4f8b","businessGoal":"\u9a8c\u8bc1\u6570\u636e\u5e93\u5b9e\u4f8b\u5316","baseIri":"https://example.org/database-materialization#","defaultLanguage":"zh-CN","capabilityQuestions":[{"question":"\u5e73\u53f0\u6709\u54ea\u4e9b\u9879\u76ee\uff1f","acceptanceCriteria":"\u8fd4\u56de\u53ef\u8ffd\u6eaf\u9879\u76ee\u5b9e\u4f8b"}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String solutionId = workspace.at("/solution/id").asText();
        String projectId = workspace.at("/solution/ontologyProjectId").asText();
        JsonNode resource = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources", solutionId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u771f\u5b9e\u5e73\u53f0\u6570\u636e\u5e93","resourceType":"DATABASE","connectionMode":"READ_ONLY","endpoint":"%s","description":"\u6d4b\u8bd5\u73af\u5883\u771f\u5b9e JDBC \u6765\u6e90","mockPayload":""}
                    """.formatted(testH2Endpoint())))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String resourceId = resource.get("id").asText();
        mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/connector-configurations", solutionId, resourceId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"connectorKind":"%s","username":"%s","credentialAlias":"%s","catalogName":"","schemaName":"public","queryTimeoutSeconds":3,"rowLimit":20}
                    """.formatted(testDbConnectorKind(), testDbUsername(), testDbCredentialAlias())))
            .andExpect(status().isCreated());
        JsonNode discovery = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/discoveries", solutionId, resourceId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        JsonNode projectOperation = null;
        for (JsonNode operation : discovery.get("operations")) {
            if (operation.get("path").asText().toLowerCase().endsWith("projects")) { projectOperation = operation; break; }
        }
        assertThat(projectOperation).isNotNull();
        String idSelector = "";
        String nameSelector = "";
        String updatedSelector = "";
        for (JsonNode field : projectOperation.get("responseFields")) {
            if ("id".equalsIgnoreCase(field.get("name").asText())) idSelector = field.get("selector").asText();
            if ("name".equalsIgnoreCase(field.get("name").asText())) nameSelector = field.get("selector").asText();
            if ("updated_at".equalsIgnoreCase(field.get("name").asText())) updatedSelector = field.get("selector").asText();
        }
        assertThat(updatedSelector).isNotBlank();
        String scope = projectOperation.get("method").asText() + " " + projectOperation.get("path").asText();
        mvc.perform(post("/api/v1/resource-discoveries/{discoveryId}/profiles", discovery.get("id").asText())
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.createObjectNode().put("sourceScope", scope).put("sampleSize", 10).toString()))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.generationMode").value("DETERMINISTIC_STATISTICAL"))
            .andExpect(jsonPath("$.externalModelUsed").value(false))
            .andExpect(jsonPath("$.processedCount", org.hamcrest.Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.fields[*].name", org.hamcrest.Matchers.hasItem("id")))
            .andExpect(jsonPath("$.fields[*].semanticRole", org.hamcrest.Matchers.hasItem("IDENTIFIER")))
            .andExpect(jsonPath("$.fields[?(@.name == 'name')].semanticRole", org.hamcrest.Matchers.hasItem("ATTRIBUTE")))
            .andExpect(jsonPath("$.sampleRows", org.hamcrest.Matchers.hasSize(org.hamcrest.Matchers.greaterThan(0))));
        mvc.perform(get("/api/v1/resource-discoveries/{discoveryId}/profiles", discovery.get("id").asText())
                .header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].sourceScope").value(scope))
            .andExpect(jsonPath("$[0].sampleRows").isEmpty());
        var draftRequest = objectMapper.createObjectNode();
        draftRequest.set("selectedOperations", objectMapper.createArrayNode().add(scope));
        draftRequest.set("selectedFields", objectMapper.createArrayNode().add(idSelector).add(nameSelector).add(updatedSelector));
        draftRequest.put("namespace", "https://example.org/database-materialization#");
        draftRequest.put("generateShapes", true);
        JsonNode generated = json(mvc.perform(post("/api/v1/resource-discoveries/{discoveryId}/ontology-drafts", discovery.get("id").asText())
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(draftRequest)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        var changeset = objectMapper.createObjectNode();
        changeset.put("specVersion", "0.1"); changeset.put("id", "urn:changeset:database-materialization");
        changeset.put("projectId", projectId); changeset.put("baseRevision", generated.get("baseRevision").asText());
        changeset.set("source", objectMapper.createObjectNode().put("kind", "human").put("actorId", actor));
        changeset.put("createdAt", "2026-07-26T07:10:00Z"); changeset.put("message", "Create projects table ontology");
        changeset.set("operations", generated.get("operations"));
        JsonNode appliedOntology = json(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(changeset)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"specVersion":"0.1","id":"urn:changeset:semantic-ambiguity-fixture","projectId":"%s","baseRevision":"%s","source":{"kind":"human","actorId":"%s"},"createdAt":"2026-07-26T07:11:00Z","message":"Create two genuinely ambiguous concepts","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/database-materialization#AmbiguousAlpha"},
                      {"op":"setAnnotation","iri":"https://example.org/database-materialization#AmbiguousAlpha","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u6b67\u4e49\u6837\u672c","language":"zh-CN"},
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/database-materialization#AmbiguousBeta"},
                      {"op":"setAnnotation","iri":"https://example.org/database-materialization#AmbiguousBeta","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u6b67\u4e49\u6837\u672c","language":"zh-CN"}
                    ]}
                    """.formatted(projectId, appliedOntology.get("revision").asText(), actor)))
            .andExpect(status().isCreated());
        String classIri = "";
        for (JsonNode operation : generated.get("operations")) {
            if ("createEntity".equals(operation.get("op").asText()) && "Class".equals(operation.get("entityType").asText())) {
                classIri = operation.get("iri").asText(); break;
            }
        }
        String classLabel = classIri.substring(Math.max(classIri.lastIndexOf('#'), classIri.lastIndexOf('/')) + 1);
        for (JsonNode suggestion : generated.get("suggestedMappings")) {
            mvc.perform(post("/api/v1/solutions/{solutionId}/mappings", solutionId).header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"resourceId":"%s","sourceSelector":"%s","targetIri":"%s","mappingKind":"SCALAR","transformExpression":"identity"}
                        """.formatted(resourceId, suggestion.get("sourceSelector").asText(), suggestion.get("targetIri").asText())))
                .andExpect(status().isCreated());
        }
        JsonNode plan = json(mvc.perform(post("/api/v1/solutions/{solutionId}/materialization-plans", solutionId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u9879\u76ee\u8868\u5b9e\u4f8b\u5316 v1","resourceId":"%s","discoveryId":"%s","sourceScope":"%s","recordClassIri":"%s","identitySelector":"%s","entityIriPrefix":"https://example.org/instance/project/","rowLimit":5,"nullPolicy":"SKIP_NULL"}
                    """.formatted(resourceId, discovery.get("id").asText(), scope, classIri, idSelector)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/materialization-plans/{planId}/previews", plan.get("id").asText()).header("X-Actor-Id", actor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.processedCount").value(org.hamcrest.Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.acceptedCount").value(org.hamcrest.Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.quarantinedCount").value(0))
            .andExpect(jsonPath("$.stages[1].detail", org.hamcrest.Matchers.containsString("DATABASE")));
        mvc.perform(post("/api/v1/materialization-plans/{planId}/runs", plan.get("id").asText()).header("X-Actor-Id", actor))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        mvc.perform(get("/api/v1/projects/{projectId}/materialized-instances", projectId).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(org.hamcrest.Matchers.greaterThan(0)));

        String planId = plan.get("id").asText();
        mvc.perform(put("/api/v1/materialization-plans/{planId}/policy", planId).header("X-Actor-Id", actor)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"scheduleKind":"INTERVAL","intervalMinutes":30,"incrementalMode":"WATERMARK","cursorStrategy":"UPDATED_AT","deletionPolicy":"TOMBSTONE","watermarkSelector":"%s",
                     "paginationMode":"SINGLE","pageSize":2,"maxPages":1000,"batchSize":2,"rateLimitPerMinute":60000,
                     "executionTimeoutSeconds":30,"quarantineRateThreshold":0.1,"failureStreakThreshold":2}
                    """.formatted(updatedSelector)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"))
            .andExpect(jsonPath("$.incrementalMode").value("WATERMARK"))
            .andExpect(jsonPath("$.cursorStrategy").value("UPDATED_AT"))
            .andExpect(jsonPath("$.deletionPolicy").value("TOMBSTONE"));
        for (int index = 1; index <= 4; index++) {
            mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"\u5206\u9875\u57fa\u7ebf\u9879\u76ee %d","summary":"\u5206\u9875\u884c","businessGoal":"\u9a8c\u8bc1\u771f\u5b9e\u5206\u9875","baseIri":"https://example.org/page-%d#","defaultLanguage":"zh-CN","capabilityQuestions":[{"question":"\u5206\u9875\u95ee\u9898\uff1f","acceptanceCriteria":"\u53ef\u8bfb\u53d6"}]}
                """.formatted(index, index))).andExpect(status().isCreated());
        }
        JsonNode baselineRun = json(mvc.perform(post("/api/v1/materialization-plans/{planId}/production-runs", planId).header("X-Actor-Id", actor))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.pageCount").value(org.hamcrest.Matchers.greaterThan(1)))
            .andExpect(jsonPath("$.triggerKind").value("MANUAL")).andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/v1/materialization-runs/{runId}/logs", baselineRun.get("id").asText()).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].eventCode").value("MATERIALIZATION_RUN_COMPLETED"));

        mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON).content("""
            {"name":"\u6c34\u4f4d\u7ebf\u4e4b\u540e\u7684\u65b0\u9879\u76ee","summary":"\u589e\u91cf\u884c","businessGoal":"\u9a8c\u8bc1\u771f\u5b9e\u589e\u91cf","baseIri":"https://example.org/after-watermark#","defaultLanguage":"zh-CN","capabilityQuestions":[{"question":"\u589e\u91cf\u95ee\u9898\uff1f","acceptanceCriteria":"\u4ec5\u8bfb\u53d6\u65b0\u589e\u884c"}]}
            """))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/materialization-plans/{planId}/production-runs", planId).header("X-Actor-Id", actor))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.processedCount").value(1))
            .andExpect(jsonPath("$.watermarkBefore").isNotEmpty()).andExpect(jsonPath("$.watermarkAfter").isNotEmpty());
        mvc.perform(get("/api/v1/solutions/{solutionId}/materialization-metrics", solutionId).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andExpect(jsonPath("$.runCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)))
            .andExpect(jsonPath("$.plans[0].lastSuccessfulWatermark").isNotEmpty());
        jdbcTemplate.update("UPDATE materialization_run_policies SET next_run_at=? WHERE plan_id=?",
            java.time.OffsetDateTime.now().minusMinutes(1), planId);
        productionMaterializations.executeDuePoliciesOnce();
        mvc.perform(get("/api/v1/solutions/{solutionId}/materialization-runs", solutionId).header("X-Actor-Id", actor))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].triggerKind").value("SCHEDULED"));

        AtomicReference<String> graphMethod = new AtomicReference<>();
        AtomicReference<String> graphQuery = new AtomicReference<>();
        AtomicReference<String> graphPayload = new AtomicReference<>();
        HttpServer graphStore = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        graphStore.createContext("/rdf-graph", exchange -> {
            graphMethod.set(exchange.getRequestMethod()); graphQuery.set(exchange.getRequestURI().getQuery());
            graphPayload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1); exchange.close();
        });
        graphStore.start();
        try {
            mvc.perform(put("/api/v1/projects/{projectId}/materialization-graph-store", projectId).header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON).content("""
                        {"storeKind":"SPARQL_GSP","endpoint":"http://127.0.0.1:%d/rdf-graph","graphIri":"https://example.org/graphs/production-abox","authType":"NONE"}
                        """.formatted(graphStore.getAddress().getPort())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.storeKind").value("SPARQL_GSP"));
            mvc.perform(post("/api/v1/materialization-runs/{runId}/graph-store-syncs", baselineRun.get("id").asText()).header("X-Actor-Id", actor))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.statementCount").value(org.hamcrest.Matchers.greaterThan(0)));
            assertThat(graphMethod.get()).isEqualTo("PUT");
            assertThat(graphQuery.get()).contains("graph=");
            assertThat(graphPayload.get()).contains(classIri);
        } finally { graphStore.stop(0); }

        JsonNode modelConnection = json(mvc.perform(post("/api/v1/projects/{projectId}/model-connections", projectId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u672c\u5730\u8bc1\u636e\u56de\u7b54\u5668","providerKind":"LOCAL_DETERMINISTIC","endpoint":"","modelName":"evidence-template-v1","credentialAlias":"","timeoutSeconds":5}
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.providerKind").value("LOCAL_DETERMINISTIC"))
            .andExpect(jsonPath("$.secretConfigured").value(false))
            .andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/model-connections/{connectionId}/connection-tests", modelConnection.get("id").asText())
                .header("X-Actor-Id", actor))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.responseSha256", org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")));
        mvc.perform(get("/api/v1/model-connections/{connectionId}/connection-tests", modelConnection.get("id").asText())
                .header("X-Actor-Id", actor).param("limit", "20"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].status").value("SUCCEEDED"))
            .andExpect(jsonPath("$[0].connectionId").value(modelConnection.get("id").asText()))
            .andExpect(jsonPath("$[0].testedBy").value(actor));
    }

    @Test
    void materializesARealApiWithShaclQuarantineIdempotencyProvenanceAndRollback() throws Exception {
        String actor = "urn:user:materialization-owner";
        byte[] sourceRows = """
            [
              {"standardId":"STD-001","title":"\u53ef\u4fe1\u6570\u636e\u7a7a\u95f4"},
              {"standardId":"STD-002","title":"\u77e5\u8bc6\u56fe\u8c31\u5e73\u53f0"},
              {"standardId":"STD-INVALID"}
            ]
            """.getBytes(StandardCharsets.UTF_8);
        HttpServer source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        source.createContext("/standards", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, sourceRows.length);
            try (var body = exchange.getResponseBody()) { body.write(sourceRows); }
        });
        source.start();
        try {
            int port = source.getAddress().getPort();
            JsonNode workspace = json(mvc.perform(post("/api/v1/solutions")
                    .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"name":"ABox \u5b9e\u4f8b\u5316\u56de\u5f52","summary":"\u771f\u5b9e API \u5230\u53d7\u6cbb\u7406\u5b9e\u4f8b","businessGoal":"\u9a8c\u8bc1\u9694\u79bb\u3001\u5e42\u7b49\u3001\u6eaf\u6e90\u4e0e\u56de\u6eda","baseIri":"https://example.org/materialization#","defaultLanguage":"zh-CN","capabilityQuestions":[{"question":"\u6807\u51c6\u5b9e\u4f8b\u6765\u81ea\u54ea\u4e00\u6279\uff1f","acceptanceCriteria":"\u8fd4\u56de\u6765\u6e90\u54c8\u5e0c\u548c\u8fd0\u884c\u6279\u6b21"}]}
                        """))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            String solutionId = workspace.at("/solution/id").asText();
            String projectId = workspace.at("/solution/ontologyProjectId").asText();
            JsonNode resource = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources", solutionId)
                    .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"name":"\u771f\u5b9e\u6807\u51c6\u76ee\u5f55 API","resourceType":"API","connectionMode":"READ_ONLY","endpoint":"http://127.0.0.1:%d/openapi.json","description":"\u6d4b\u8bd5\u8fdb\u7a0b\u5185\u771f\u5b9e HTTP GET","mockPayload":""}
                        """.formatted(port)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            String resourceId = resource.get("id").asText();
            mvc.perform(put("/api/v1/data-sources/{dataSourceId}/connection-profile", resource.get("dataSourceId").asText())
                    .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"connectorKind":"HTTP_OPENAPI","username":"","credentialAlias":"","databaseName":"","schemaName":"","authType":"NONE","openapiUrl":"","connectTimeoutSeconds":3}
                        """))
                .andExpect(status().isOk());
            String openApi = """
                {"openapi":"3.0.3","info":{"title":"\u771f\u5b9e\u6807\u51c6\u76ee\u5f55","version":"1.0.0"},"paths":{"/standards":{"get":{"operationId":"listStandards","responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"type":"array","items":{"type":"object","required":["standardId","title"],"properties":{"standardId":{"type":"string"},"title":{"type":"string"}}}}}}}}}}}}}
                """;
            JsonNode discovery = json(mvc.perform(post("/api/v1/solutions/{solutionId}/resources/{resourceId}/discoveries", solutionId, resourceId)
                    .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(objectMapper.createObjectNode().put("inlineDocument", openApi))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            JsonNode generated = json(mvc.perform(post("/api/v1/resource-discoveries/{discoveryId}/ontology-drafts", discovery.get("id").asText())
                    .header("X-Actor-Id", actor))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
            var changeset = objectMapper.createObjectNode();
            changeset.put("specVersion", "0.1");
            changeset.put("id", "urn:changeset:real-api-materialization");
            changeset.put("projectId", projectId);
            changeset.put("baseRevision", generated.get("baseRevision").asText());
            changeset.set("source", objectMapper.createObjectNode().put("kind", "human").put("actorId", actor));
            changeset.put("createdAt", "2026-07-26T07:00:00Z");
            changeset.put("message", "Create API-bound class, properties and required shapes");
            changeset.set("operations", generated.get("operations"));
            mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(changeset)))
                .andExpect(status().isCreated());
            String standardIdIri = "";
            String titleIri = "";
            for (JsonNode mapping : generated.get("suggestedMappings")) {
                if ("$.standardId".equals(mapping.get("sourceSelector").asText())) standardIdIri = mapping.get("targetIri").asText();
                if ("$.title".equals(mapping.get("sourceSelector").asText())) titleIri = mapping.get("targetIri").asText();
            }
            for (String[] mapping : new String[][] {{"$.standardId", standardIdIri}, {"$.title", titleIri}}) {
                mvc.perform(post("/api/v1/solutions/{solutionId}/mappings", solutionId).header("X-Actor-Id", actor)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {"resourceId":"%s","sourceSelector":"%s","targetIri":"%s","mappingKind":"SCALAR","transformExpression":"identity"}
                            """.formatted(resourceId, mapping[0], mapping[1])))
                    .andExpect(status().isCreated());
            }
            String classIri = generated.get("namespace").asText() + generated.get("recordClassName").asText();
            JsonNode plan = json(mvc.perform(post("/api/v1/solutions/{solutionId}/materialization-plans", solutionId)
                    .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"name":"\u6807\u51c6\u76ee\u5f55\u5b9e\u4f8b\u5316 v1","resourceId":"%s","discoveryId":"%s","sourceScope":"GET /standards","recordClassIri":"%s","identitySelector":"$.standardId","entityIriPrefix":"https://example.org/instance/standard/","rowLimit":100,"nullPolicy":"SKIP_NULL"}
                        """.formatted(resourceId, discovery.get("id").asText(), classIri)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.mappingCount").value(2))
                .andReturn().getResponse().getContentAsString());
            String planId = plan.get("id").asText();
            mvc.perform(post("/api/v1/materialization-plans/{planId}/previews", planId).header("X-Actor-Id", actor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.processedCount").value(3))
                .andExpect(jsonPath("$.acceptedCount").value(2))
                .andExpect(jsonPath("$.quarantinedCount").value(1))
                .andExpect(jsonPath("$.statementCount").value(10))
                .andExpect(jsonPath("$.quarantine[0].sourceRecordSha256", org.hamcrest.Matchers.matchesPattern("sha256:[a-f0-9]{64}")))
                .andExpect(jsonPath("$.stages[*].name", org.hamcrest.Matchers.hasItems("Live Source Read", "SHACL Validation")));
            JsonNode run = json(mvc.perform(post("/api/v1/materialization-plans/{planId}/runs", planId).header("X-Actor-Id", actor))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PARTIAL"))
                .andExpect(jsonPath("$.acceptedCount").value(2))
                .andExpect(jsonPath("$.quarantinedCount").value(1))
                .andExpect(jsonPath("$.statementCount").value(10))
                .andExpect(jsonPath("$.rollbackAvailable").value(true))
                .andReturn().getResponse().getContentAsString());
            mvc.perform(get("/api/v1/projects/{projectId}/materialized-instances", projectId).header("X-Actor-Id", actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].runId").value(run.get("id").asText()))
                .andExpect(jsonPath("$.items[0].properties['http://www.w3.org/ns/prov#wasGeneratedBy'][0].objectValue").value(run.get("id").asText()));
            mvc.perform(post("/api/v1/projects/{projectId}/abox-queries", projectId).header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"sparql\":\"SELECT ?s ?p ?o WHERE { ?s ?p ?o . FILTER(STRSTARTS(STR(?s), 'https://example.org/instance/standard/')) } LIMIT 100\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rowCount").value(10));
            mvc.perform(post("/api/v1/projects/{projectId}/abox-queries", projectId).header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"sparql\":\"SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 100\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rowCount", org.hamcrest.Matchers.greaterThan(10)));
            mvc.perform(post("/api/v1/materialization-plans/{planId}/runs", planId).header("X-Actor-Id", actor))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("UNCHANGED"))
                .andExpect(jsonPath("$.statementCount").value(0));
            mvc.perform(post("/api/v1/materialization-runs/{runId}/rollbacks", run.get("id").asText()).header("X-Actor-Id", actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ROLLED_BACK"));
            mvc.perform(get("/api/v1/projects/{projectId}/materialized-instances", projectId).header("X-Actor-Id", actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            mvc.perform(put("/api/v1/materialization-plans/{planId}/policy", planId).header("X-Actor-Id", actor)
                    .contentType(MediaType.APPLICATION_JSON).content("""
                        {"scheduleKind":"MANUAL","incrementalMode":"FULL","paginationMode":"SINGLE","pageSize":50,"maxPages":1,
                         "batchSize":50,"rateLimitPerMinute":60000,"executionTimeoutSeconds":10,"quarantineRateThreshold":0.1,"failureStreakThreshold":1}
                        """))
                .andExpect(status().isOk());
            source.stop(0);
            mvc.perform(post("/api/v1/materialization-plans/{planId}/production-runs", planId).header("X-Actor-Id", actor))
                .andExpect(status().isUnprocessableEntity());
            mvc.perform(get("/api/v1/solutions/{solutionId}/materialization-runs", solutionId).header("X-Actor-Id", actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].errorCategory").value("SOURCE_TRANSIENT"))
                .andExpect(jsonPath("$[0].retryable").value(true));
            mvc.perform(get("/api/v1/solutions/{solutionId}/materialization-alerts", solutionId).header("X-Actor-Id", actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].alertType").value("EXECUTION_FAILURE"));
            mvc.perform(get("/api/v1/projects/{projectId}/work-items", projectId).header("X-Actor-Id", actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].sourceType").value("AUTOMATION"))
                .andExpect(jsonPath("$[0].objectType").value("MATERIALIZATION_RUN"))
                .andExpect(jsonPath("$[0].objectId", org.hamcrest.Matchers.startsWith("urn:materialization-run:")));
        } finally {
            source.stop(0);
        }
    }

    @Test
    void governsVersionedQualityPoliciesPersistentFindingsAndIndependentWaivers() throws Exception {
        String owner = "urn:user:quality-policy-owner";
        String reviewer = "urn:user:quality-policy-reviewer";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"name":"\u8d28\u91cf\u5de5\u7a0b\u65b9\u6848","summary":"\u9a8c\u8bc1\u89c4\u5219\u7b56\u7565\u548c\u8c41\u514d\u8bc1\u636e","businessGoal":"\u5f62\u6210\u53ef\u5ba1\u8ba1\u8d28\u91cf\u95e8",
                     "baseIri":"https://example.org/quality-engineering#","defaultLanguage":"zh-CN",
                     "capabilityQuestions":[{"question":"\u8d28\u91cf\u95ee\u9898\u80fd\u5426\u88ab\u6cbb\u7406\uff1f","acceptanceCriteria":"\u89c4\u5219\u3001\u95ee\u9898\u4e0e\u8c41\u514d\u5747\u53ef\u8ffd\u6eaf"}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = workspace.at("/solution/ontologyProjectId").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"" + reviewer + "\",\"displayName\":\"\u72ec\u7acb\u8d28\u91cf\u5ba1\u6838\u5458\",\"roles\":[\"REVIEWER\"]}"))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/quality-rules").header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(8))
            .andExpect(jsonPath("$[?(@.key == 'SHACL.CONFORMANCE')].standard").value("SHACL 1.0 Core"));
        mvc.perform(get("/api/v1/projects/{projectId}/quality-policy", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
            .andExpect(jsonPath("$.rules.length()").value(8));
        mvc.perform(put("/api/v1/projects/{projectId}/quality-policy", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"name":"\u4ea4\u4ed8\u963b\u65ad\u7b56\u7565","description":"\u80fd\u529b\u95ee\u9898\u672a\u8986\u76d6\u65f6\u963b\u65ad\u4ea4\u4ed8","rules":[
                      {"ruleKey":"CAPABILITY.CQ_BINDING","enabled":true,"severity":"BLOCKER","threshold":0,"scopeJson":"{}"}
                    ]}
                    """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2))
            .andExpect(jsonPath("$.rules[?(@.ruleKey == 'CAPABILITY.CQ_BINDING')].severity").value("BLOCKER"));
        String revision = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("revision").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"specVersion":"0.1","id":"urn:changeset:quality-unlabeled","projectId":"%s","baseRevision":"%s",
                     "source":{"kind":"human"},"createdAt":"2026-07-27T06:00:00Z","message":"Create an unlabeled class",
                     "operations":[{"op":"createEntity","entityType":"Class","iri":"https://example.org/quality-engineering#UnlabeledClass"}]}
                    """.formatted(projectId, revision)))
            .andExpect(status().isCreated());

        JsonNode failed = json(mvc.perform(post("/api/v1/projects/{projectId}/quality-runs", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("FAILED"))
            .andExpect(jsonPath("$.blockerCount").value(1))
            .andExpect(jsonPath("$.findings[?(@.ruleKey == 'CAPABILITY.CQ_BINDING')].status").value("OPEN"))
            .andReturn().getResponse().getContentAsString());
        JsonNode finding = failed.get("findings").get(0);
        assertThat(finding).isNotNull();
        String waiverId = json(mvc.perform(post("/api/v1/projects/{projectId}/quality-waivers", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(java.util.Map.of(
                    "ruleKey", "CAPABILITY.CQ_BINDING", "findingFingerprint", finding.get("fingerprint").asText(),
                    "reason", "\u8bd5\u70b9\u9636\u6bb5\u7531\u4eba\u5de5\u9a8c\u6536\u8bb0\u5f55\u8986\u76d6", "evidenceUri", "urn:evidence:quality-pilot"
                ))))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING"))
            .andReturn().getResponse().getContentAsString()).get("id").asText();
        mvc.perform(post("/api/v1/quality-waivers/{waiverId}/decision", waiverId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"approve\",\"reason\":\"\u81ea\u6279\"}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/quality-waivers/{waiverId}/decision", waiverId).header("X-Actor-Id", reviewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"approve\",\"reason\":\"\u8bc1\u636e\u5145\u5206\u4e14\u9650\u4e8e\u8bd5\u70b9\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        JsonNode waivedRun = json(mvc.perform(post("/api/v1/projects/{projectId}/quality-runs", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PASSED"))
            .andExpect(jsonPath("$.blockerCount").value(0)).andExpect(jsonPath("$.waivedCount").value(1))
            .andExpect(jsonPath("$.persistentCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
            .andReturn().getResponse().getContentAsString());
        JsonNode labelFinding = null;
        for (JsonNode candidate : waivedRun.get("findings")) if ("NAMING.LABEL_REQUIRED".equals(candidate.get("ruleKey").asText())) labelFinding = candidate;
        assertThat(labelFinding).isNotNull();
        String repairFindingId = labelFinding.get("id").asText();
        String repairRevision = waivedRun.get("revision").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/quality-repairs/preflight", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"findingIds\":[\"" + repairFindingId + "\"]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.operations[0].op").value("setAnnotation"));
        JsonNode repair = json(mvc.perform(post("/api/v1/projects/{projectId}/quality-repairs", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":\"" + repairRevision + "\",\"findingIds\":[\"" + repairFindingId + "\"]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.resultRevision").value(org.hamcrest.Matchers.not(repairRevision)))
            .andExpect(jsonPath("$.qualityRun.resolvedCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
            .andExpect(jsonPath("$.qualityRun.findings[?(@.ruleKey == 'NAMING.LABEL_REQUIRED')]").isEmpty())
            .andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/v1/projects/{projectId}/quality-evolution", projectId).header("X-Actor-Id", owner)
                .param("fromRevision", repairRevision).param("toRevision", repair.get("resultRevision").asText()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.decision").value("READY_FOR_REVIEW"))
            .andExpect(jsonPath("$.categories[?(@.category == 'ANNOTATION')].addedCount").value(1))
            .andExpect(jsonPath("$.resolvedFindingCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));
        mvc.perform(get("/api/v1/projects/{projectId}/quality-report", projectId).header("X-Actor-Id", owner)
                .param("fromRevision", repairRevision).param("toRevision", repair.get("resultRevision").asText()))
            .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("text/markdown"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("# Ontology Quality and Evolution Report")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("## Downstream Impact")));
        mvc.perform(get("/api/v1/projects/{projectId}/quality-runs", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        mvc.perform(get("/api/v1/projects/{projectId}/audit-events", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$[*].eventType", org.hamcrest.Matchers.hasItems(
                "quality.policy.updated", "quality.run.completed", "quality.waiver.requested", "quality.waiver.approved", "quality.repair.applied")));
    }

    @Test
    void managesOntologyModulesBranchesSemanticMergeAndIndependentTermReview() throws Exception {
        String owner = "urn:user:ontology-collab-owner";
        String reviewer = "urn:user:ontology-collab-reviewer";
        JsonNode workspace = json(mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"name":"\u5927\u578b\u672c\u4f53\u534f\u540c\u9a8c\u6536","summary":"\u6a21\u5757\u548c\u5206\u652f\u534f\u540c","businessGoal":"\u53d7\u63a7\u6f14\u8fdb\u5927\u578b\u672c\u4f53",
                     "baseIri":"https://example.org/large-ontology#","defaultLanguage":"zh-CN",
                     "capabilityQuestions":[{"question":"\u5206\u652f\u80fd\u5426\u5b89\u5168\u5408\u5e76\uff1f","acceptanceCriteria":"\u4e09\u65b9\u9884\u68c0\u4e14\u72ec\u7acb\u5ba1\u6838"}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = workspace.at("/solution/ontologyProjectId").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"" + reviewer + "\",\"displayName\":\"\u72ec\u7acb\u672f\u8bed\u5ba1\u6838\u5458\",\"roles\":[\"REVIEWER\"]}"))
            .andExpect(status().isCreated());

        JsonNode coreModule = json(mvc.perform(post("/api/v1/projects/{projectId}/ontology-modules", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"moduleKey":"core","name":"\u6838\u5fc3\u6982\u5ff5\u6a21\u5757","description":"\u53d7\u63a7\u6838\u5fc3\u672f\u8bed",
                     "ontologyIri":"https://example.org/large-ontology/core","namespaceIri":"https://example.org/large-ontology#","importModuleIds":[]}
                    """))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.importClosureModuleIds").isEmpty())
            .andReturn().getResponse().getContentAsString());
        String moduleId = coreModule.get("id").asText();
        JsonNode start = json(mvc.perform(get("/api/v1/projects/{projectId}/ontology-collaboration", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.counts.activeModules").value(1))
            .andExpect(jsonPath("$.owlExpertProfile.ontologyIris.length()").value(2))
            .andReturn().getResponse().getContentAsString());
        String baseRevision = start.get("currentRevision").asText();

        JsonNode branch = json(mvc.perform(post("/api/v1/projects/{projectId}/ontology-branches", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"feature/standard-term\",\"description\":\"\u589e\u52a0\u6807\u51c6\u672f\u8bed\",\"baseRevision\":\"" + baseRevision + "\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.headRevision").value(baseRevision))
            .andReturn().getResponse().getContentAsString());
        String branchId = branch.get("id").asText();
        JsonNode commit = json(mvc.perform(post("/api/v1/ontology-branches/{branchId}/commits", branchId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"baseRevision":"%s","message":"\u589e\u52a0\u6807\u51c6\u672f\u8bed","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"https://example.org/large-ontology#Standard"},
                      {"op":"setAnnotation","iri":"https://example.org/large-ontology#Standard","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u6807\u51c6","language":"zh-CN"}
                    ]}
                    """.formatted(baseRevision)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.resultRevision").value(org.hamcrest.Matchers.not(baseRevision)))
            .andReturn().getResponse().getContentAsString());
        String branchRevision = commit.get("resultRevision").asText();
        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(baseRevision));

        JsonNode mergeRequest = json(mvc.perform(post("/api/v1/ontology-branches/{branchId}/merge-requests", branchId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"\u5408\u5165\u6807\u51c6\u672f\u8bed\",\"description\":\"\u4e09\u65b9\u8bed\u4e49\u9884\u68c0\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("DRAFT"))
            .andExpect(jsonPath("$.evidence.conflicts").isEmpty()).andExpect(jsonPath("$.evidence.validationStatus").value("passed"))
            .andReturn().getResponse().getContentAsString());
        String mergeRequestId = mergeRequest.get("id").asText();
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mergeRequestId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mergeRequestId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true,\"note\":\"\u81ea\u5ba1\"}"))
            .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mergeRequestId).header("X-Actor-Id", reviewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true,\"note\":\"\u8bed\u4e49\u8fb9\u754c\u6e05\u6670\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        JsonNode merged = json(mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", mergeRequestId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"))
            .andReturn().getResponse().getContentAsString());
        String mergedRevision = merged.get("resultRevision").asText();

        JsonNode batch = json(mvc.perform(post("/api/v1/projects/{projectId}/term-review-batches", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"moduleId":"%s","name":"\u6838\u5fc3\u672f\u8bed\u9996\u6279\u5ba1\u6838","description":"\u72ec\u7acb\u672f\u8bed\u8bc4\u5ba1","revision":"%s",
                     "termIris":["https://example.org/large-ontology#Standard"]}
                    """.formatted(moduleId, mergedRevision)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.terms[0].label").value("\u6807\u51c6"))
            .andExpect(jsonPath("$.evidenceSha256").value(org.hamcrest.Matchers.startsWith("sha256:")))
            .andReturn().getResponse().getContentAsString());
        String batchId = batch.get("id").asText();
        mvc.perform(post("/api/v1/term-review-batches/{id}/submission", batchId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/term-review-batches/{id}/decision", batchId).header("X-Actor-Id", reviewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true,\"note\":\"\u672f\u8bed\u5b9a\u4e49\u4e00\u81f4\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));

        JsonNode conflictBranch = json(mvc.perform(post("/api/v1/projects/{projectId}/ontology-branches", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"feature/conflicting-label\",\"description\":\"\u9a8c\u8bc1\u540c\u69fd\u4f4d\u51b2\u7a81\",\"baseRevision\":\"" + mergedRevision + "\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String conflictBranchId = conflictBranch.get("id").asText();
        JsonNode conflictCommit = json(mvc.perform(post("/api/v1/ontology-branches/{branchId}/commits", conflictBranchId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"baseRevision":"%s","message":"\u5206\u652f\u6807\u7b7e\u4fee\u6539","operations":[
                      {"op":"setAnnotation","iri":"https://example.org/large-ontology#Standard","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u6807\u51c6\u89c4\u8303","language":"zh-CN"}]}
                    """.formatted(mergedRevision)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"specVersion":"0.1","id":"urn:changeset:main-conflicting-label","projectId":"%s","baseRevision":"%s",
                     "source":{"kind":"human"},"createdAt":"2026-07-28T10:00:00Z","message":"\u4e3b\u7ebf\u6807\u7b7e\u4fee\u6539","operations":[
                      {"op":"setAnnotation","iri":"https://example.org/large-ontology#Standard","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\u6280\u672f\u6807\u51c6","language":"zh-CN"}]}
                    """.formatted(projectId, mergedRevision)))
            .andExpect(status().isCreated());
        JsonNode conflictRequest = json(mvc.perform(post("/api/v1/ontology-branches/{branchId}/merge-requests", conflictBranchId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"\u51b2\u7a81\u6807\u7b7e\u5408\u5e76\",\"description\":\"\u5e94\u88ab\u4e09\u65b9\u9884\u68c0\u963b\u65ad\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("BLOCKED"))
            .andExpect(jsonPath("$.evidence.targetAdvanced").value(true))
            .andExpect(jsonPath("$.evidence.conflicts[0].predicate").value("http://www.w3.org/2000/01/rdf-schema#label"))
            .andExpect(jsonPath("$.evidence.conflicts[0].suggestions.length()").value(2))
            .andReturn().getResponse().getContentAsString());
        String conflictRequestId = conflictRequest.get("id").asText();
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", conflictRequestId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("BLOCKED"));
        String conflictKey = conflictRequest.at("/evidence/conflicts/0/conflictKey").asText();
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", conflictRequestId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"conflictKey\":\"" + conflictKey + "\",\"strategy\":\"KEEP_TARGET\",\"selectedValues\":[],\"rationale\":\"\u4e3b\u7ebf\u672f\u8bed\u5df2\u7ecf\u5b8c\u6210\u6cbb\u7406\uff0c\u4fdd\u7559\u4e3b\u7ebf\u6807\u7b7e\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRAFT"))
            .andExpect(jsonPath("$.evidence.conflicts[0].resolution.strategy").value("KEEP_TARGET"))
            .andExpect(jsonPath("$.evidence.validationStatus").value("passed"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", conflictRequestId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", conflictRequestId).header("X-Actor-Id", reviewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true,\"note\":\"\u786e\u8ba4\u4fdd\u7559\u4e3b\u7ebf\u6cbb\u7406\u6807\u7b7e\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", conflictRequestId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"));
        mvc.perform(get("/api/v1/projects/{projectId}/ontology-collaboration", projectId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.counts.openBranches").value(0))
            .andExpect(jsonPath("$.counts.mergeConflicts").value(1))
            .andExpect(jsonPath("$.mergeRequests[0].status").value("MERGED"))
            .andExpect(jsonPath("$.termReviewBatches[0].status").value("APPROVED"))
            .andExpect(jsonPath("$.owlExpertProfile.classCount").value(1))
            .andExpect(jsonPath("$.owlExpertProfile.owl2DlCompliant").value(true))
            .andExpect(jsonPath("$.owlExpertProfile.owl2DlViolationCount").value(0))
            .andExpect(jsonPath("$.owlExpertProfile.complexityTier").value("SMALL"));
    }

    @Test
    void governsEditLeasesAndPublishesVerifiedModulePackages() throws Exception {
        String owner = "urn:user:collab-v2-owner", peer = "urn:user:collab-v2-peer", targetOwner = "urn:user:collab-v2-target";
        JsonNode source = json(mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content("""
            {"name":"\u534f\u540c\u4e8c\u671f\u6e90\u9879\u76ee","summary":"\u79df\u7ea6\u548c\u6a21\u5757\u5305","businessGoal":"\u53d1\u5e03\u53ef\u590d\u7528\u6a21\u5757",
             "baseIri":"https://example.org/collab-v2#","defaultLanguage":"zh-CN",
             "capabilityQuestions":[{"question":"\u6a21\u5757\u80fd\u5426\u5b89\u5168\u590d\u7528\uff1f","acceptanceCriteria":"\u6458\u8981\u6821\u9a8c\u5e76\u5f62\u6210\u4e0d\u53ef\u53d8\u4fee\u8ba2"}]}
            """)) .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String sourceProject = source.at("/solution/ontologyProjectId").asText();
        mvc.perform(post("/api/v1/projects/{projectId}/members", sourceProject).header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"" + peer + "\",\"displayName\":\"\u5e76\u53d1\u5efa\u6a21\u5458\",\"roles\":[\"MODELER\",\"REVIEWER\"]}"))
            .andExpect(status().isCreated());
        JsonNode module = json(mvc.perform(post("/api/v1/projects/{projectId}/ontology-modules", sourceProject).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"moduleKey":"shared","name":"\u5171\u4eab\u6807\u51c6\u6a21\u5757","description":"\u8de8\u9879\u76ee\u590d\u7528",
                     "ontologyIri":"https://example.org/collab-v2/shared","namespaceIri":"https://example.org/collab-v2#","importModuleIds":[]}
                    """)) .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String moduleId = module.get("id").asText();
        String revision = json(mvc.perform(get("/api/v1/projects/{projectId}/ontology-collaboration", sourceProject).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("currentRevision").asText();
        JsonNode lease = json(mvc.perform(post("/api/v1/projects/{projectId}/ontology-edit-leases", sourceProject).header("X-Actor-Id", owner)
                .header("X-Actor-Name", "\u4e3b\u5efa\u6a21\u5458").contentType(MediaType.APPLICATION_JSON)
                .content("{\"termIri\":\"https://example.org/collab-v2#Standard\",\"component\":\"ANNOTATIONS\",\"expectedRevision\":\"" + revision + "\",\"ttlSeconds\":120}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.ownedByRequester").value(true)).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/projects/{projectId}/ontology-edit-leases", sourceProject).header("X-Actor-Id", peer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"termIri\":\"https://example.org/collab-v2#Standard\",\"component\":\"ANNOTATIONS\",\"expectedRevision\":\"" + revision + "\",\"ttlSeconds\":120}"))
            .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/ontology-edit-leases/{leaseId}/renewal", lease.get("id").asText()).header("X-Actor-Id", owner).param("ttlSeconds", "300"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        mvc.perform(post("/api/v1/ontology-edit-leases/{leaseId}/release", lease.get("id").asText()).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RELEASED"));
        mvc.perform(post("/api/v1/projects/{projectId}/ontology-edit-leases", sourceProject).header("X-Actor-Id", peer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"termIri\":\"https://example.org/collab-v2#Standard\",\"component\":\"ANNOTATIONS\",\"expectedRevision\":\"" + revision + "\",\"ttlSeconds\":120}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.ownerId").value(peer));

        // STANDARD governance tier blocks unreviewed module releases (422) until revision is approved
        mvc.perform(post("/api/v1/projects/{projectId}/ontology-modules/{moduleId}/releases", sourceProject, moduleId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"1.0.0\",\"releaseNote\":\"\u9996\u4e2a\u7a33\u5b9a\u6a21\u5757\u5305\"}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", sourceProject).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"specVersion":"0.1","id":"urn:changeset:collab-v2-mod-label","projectId":"%s","baseRevision":"%s",
                     "createdAt":"2026-12-10T00:00:00Z","message":"Label module header",
                     "operations":[
                       {"op":"setAnnotation","iri":"https://example.org/collab-v2","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Collab V2 Ontology","language":"zh-CN"},
                       {"op":"setAnnotation","iri":"https://example.org/collab-v2/shared","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Shared Module","language":"zh-CN"}
                     ]}
                    """.formatted(sourceProject, revision)))
            .andExpect(status().isCreated());
        String labeledRevision = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", sourceProject).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("revision").asText();
        JsonNode modReview = json(mvc.perform(post("/api/v1/projects/{projectId}/reviews", sourceProject).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":\"" + labeledRevision + "\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/reviews/{reviewId}/decisions", modReview.get("id").asText()).header("X-Actor-Id", peer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"approve\",\"reason\":\"Module verified\"}"))
            .andExpect(status().isOk());

        JsonNode release = json(mvc.perform(post("/api/v1/projects/{projectId}/ontology-modules/{moduleId}/releases", sourceProject, moduleId).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"1.0.0\",\"releaseNote\":\"\u9996\u4e2a\u7a33\u5b9a\u6a21\u5757\u5305\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.manifest.specVersion").value("ontogate-module/1.0"))
            .andExpect(jsonPath("$.packageSha256", org.hamcrest.Matchers.startsWith("sha256:")))
            .andReturn().getResponse().getContentAsString());
        String releaseId = release.get("id").asText();
        mvc.perform(get("/api/v1/ontology-module-releases/{releaseId}/package", releaseId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.mediaType").value("text/turtle"))
            .andExpect(jsonPath("$.ontologyTurtle", org.hamcrest.Matchers.containsString("owl:Ontology")));

        JsonNode target = json(mvc.perform(post("/api/v1/solutions").header("X-Actor-Id", targetOwner).contentType(MediaType.APPLICATION_JSON).content("""
            {"name":"\u534f\u540c\u4e8c\u671f\u76ee\u6807\u9879\u76ee","summary":"\u5b89\u88c5\u6a21\u5757\u5305","businessGoal":"\u590d\u7528\u5df2\u53d1\u5e03\u6a21\u5757",
             "baseIri":"https://example.org/collab-v2-target#","defaultLanguage":"zh-CN",
             "capabilityQuestions":[{"question":"\u5b89\u88c5\u662f\u5426\u53ef\u8ffd\u6eaf\uff1f","acceptanceCriteria":"\u8bb0\u5f55\u5305\u6458\u8981\u548c\u7ed3\u679c\u4fee\u8ba2"}]}
            """)) .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String targetProject = target.at("/solution/ontologyProjectId").asText();
        String targetRevision = json(mvc.perform(get("/api/v1/projects/{projectId}/draft", targetProject).header("X-Actor-Id", targetOwner))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("revision").asText();
        mvc.perform(post("/api/v1/ontology-module-releases/{releaseId}/installations", releaseId).param("targetProjectId", targetProject)
                .header("X-Actor-Id", targetOwner).contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":\"" + targetRevision + "\"}"))
            .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/projects/{projectId}/members", sourceProject).header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"" + targetOwner + "\",\"displayName\":\"\u6a21\u5757\u5305\u4f7f\u7528\u8005\",\"roles\":[\"VIEWER\"]}"))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/ontology-module-releases/{releaseId}/installations", releaseId).param("targetProjectId", targetProject)
                .header("X-Actor-Id", targetOwner).contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":\"" + targetRevision + "\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("INSTALLED"))
            .andExpect(jsonPath("$.resultRevision").value(org.hamcrest.Matchers.not(targetRevision)));
        mvc.perform(get("/api/v1/projects/{projectId}/audit-events", targetProject).header("X-Actor-Id", targetOwner))
            .andExpect(status().isOk()).andExpect(jsonPath("$[*].eventType", org.hamcrest.Matchers.hasItem("ontology.module-package.installed")));
    }

    @Test
    void exposesVersionedSecretFreeConnectorRegistryWithTruthfulMaturity() throws Exception {
        mvc.perform(get("/api/v1/connector-registry/manifests").header("X-Actor-Id", "urn:user:connector-reader"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.connectorKind == 'POSTGRESQL')].executionLevel").value("LIVE"))
            .andExpect(jsonPath("$[?(@.connectorKind == 'MYSQL')].executionLevel").value("LIVE"))
            .andExpect(jsonPath("$[?(@.connectorKind == 'MYSQL')].certificationLevel").value("LOCAL_RUNTIME_VERIFIED"))
            .andExpect(jsonPath("$[?(@.connectorKind == 'HTTP_OPENAPI')].capabilities.paginationStrategies[0]").value("SINGLE"))
            .andExpect(jsonPath("$[?(@.connectorKind == 'SPARQL_ENDPOINT')].executionLevel").value("LIVE"))
            .andExpect(jsonPath("$[?(@.connectorKind == 'SPARQL_ENDPOINT')].capabilities.test").value(true));
        mvc.perform(get("/api/v1/connector-registry/manifests").param("capability", "rate-limit")
                .header("X-Actor-Id", "urn:user:connector-reader"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        mvc.perform(get("/api/v1/connector-registry/manifests/{connectorKind}", "RDF_FILE")
                .header("X-Actor-Id", "urn:user:connector-reader"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.manifestVersion").value("1.1"))
            .andExpect(jsonPath("$.maturity").value("BETA"))
            .andExpect(jsonPath("$.credentialPolicy.referenceOnly").value(true))
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("password"))));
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
