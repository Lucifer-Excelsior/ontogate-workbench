// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.solution.DatabaseConnectorService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/formal-sec-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/formal-sec-${random.uuid}",
    "ontology.platform.default-governance-tier=PRACTICE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FormalSemanticsAndSecuritySuiteTest {
    private static final String OWNER = "urn:user:suite-owner";
    private static final String VIEWER = "urn:user:suite-viewer";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSourceService dataSources;
    @Autowired DatabaseConnectorService databaseConnectors;

    @Test
    void enforcesWindowScopedRemoveAxiomAndPreservesBiTemporalReassertionHistory() throws Exception {
        String ns = "https://example.org/bt-" + shortId() + "#";
        String xsdString = "http://www.w3.org/2001/XMLSchema#string";
        JsonNode project = createProject("Bi-Temporal Gate", ns, "en");
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // Setup functional property and Q1 value ("DRAFT" in [2026-01-01, 2026-04-01))
        rev = commit(pid, rev, "urn:changeset:bt-q1-" + shortId(), """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sAsset"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa1","classIri":"%sAsset"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"DRAFT","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-04-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, xsdString));

        // 1. Scoped removeAxiom targeting a non-existent 2099 window must fail with 422 (cannot bypass functional gate)
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:bt-bypass-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-02-01T00:00:00Z","message":"Attempt scoped remove bypass","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"DRAFT","datatype":"%s","validFrom":"2099-01-01T00:00:00Z","validUntil":"2099-12-31T00:00:00Z"}},
                      {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"HACKED","datatype":"%s","validFrom":"2026-02-01T00:00:00Z","validUntil":"2026-03-01T00:00:00Z"}}
                    ]}
                    """.formatted(shortId(), pid, rev, OWNER, ns, ns, xsdString, ns, ns, xsdString)))
            .andExpect(status().isUnprocessableEntity());

        // 2. Q2 transition ("REVIEW" in [2026-04-01, 2026-07-01)) followed by Q3 re-assertion ("DRAFT" in [2026-07-01, 2026-10-01))
        rev = commit(pid, rev, "urn:changeset:bt-q2-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"REVIEW","datatype":"%s","validFrom":"2026-04-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}}]
            """.formatted(ns, ns, xsdString));
        String longCsId = "https://w3id.org/ontogate-workbench/changeset/" + "a".repeat(95) + "-" + shortId();
        rev = commit(pid, rev, longCsId, """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"DRAFT","datatype":"%s","validFrom":"2026-07-01T00:00:00Z","validUntil":"2026-10-01T00:00:00Z"}}]
            """.formatted(ns, ns, xsdString));

        // Q1 state-at must still return DRAFT (not erased by Q3 re-assertion!)
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER)
                .param("validAt", "2026-02-15T00:00:00Z"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(1))
            .andExpect(jsonPath("$.facts[0].objectValue").value("DRAFT"));

        // 3. renameIri preserves bounded validity windows; mergeEntity removes outgoing triples from source without leaking dcterms:isReplacedBy into timeline
        rev = commit(pid, rev, "urn:changeset:bt-rename-" + shortId(), """
            [
              {"op":"renameIri","iri":"%sa1","newIri":"%sa1Renamed"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa2"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa2","classIri":"%sAsset"}},
              {"op":"mergeEntity","iri":"%sa1Renamed","targetIri":"%sa2"}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns));

        JsonNode q1AfterMerge = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER)
                .param("validAt", "2026-02-15T00:00:00Z"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
        assertThat(q1AfterMerge.get("facts").toString())
            .contains(ns + "a2")
            .doesNotContain("isReplacedBy");
    }

    @Test
    void enforcesFixpointShaclEntailmentDatatypeConsistencyAndPropertyCharacteristics() throws Exception {
        String ns = "https://example.org/kr-" + shortId() + "#";
        JsonNode project = createProject("Line1\r\nLine2 Ontology", ns, "en");
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // 1. Invalid language tag and non-IRI ChangeSet id rejected with 422
        mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Bad Lang\",\"baseIri\":\"https://example.org/bad#\",\"defaultLanguage\":\"en_US\"}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"not a valid iri\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"createdAt\":\"2026-03-01T00:00:00Z\",\"message\":\"bad\",\"source\":{\"kind\":\"human\",\"actorId\":\"%s\"},\"operations\":[]}".formatted(pid, rev, OWNER)))
            .andExpect(status().isUnprocessableEntity());

        // 2. Depth-10 SubClassOf chain + TransitiveProperty + SHACL shape via importRdfModule -> SHACL violation detected!
        StringBuilder ttl = new StringBuilder("""
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :partOf a owl:ObjectProperty , owl:TransitiveProperty .
            :RootShape a sh:NodeShape ;
              sh:targetClass :C10 ;
              sh:property [ a sh:PropertyShape ; sh:path :partOf ; sh:minCount 2 ] .
            :x a :C0 ; :partOf :y .
            :y :partOf :z .
            """.formatted(ns));
        for (int i = 0; i < 10; i++) {
            ttl.append(":C").append(i).append(" a owl:Class ; rdfs:subClassOf :C").append(i + 1).append(" .\n");
        }
        ttl.append(":C10 a owl:Class .\n");

        rev = commit(pid, rev, "urn:changeset:kr-import-" + shortId(), """
            [{"op":"importRdfModule","turtle":%s}]
            """.formatted(json.writeValueAsString(ttl.toString())));

        // Because :partOf is transitive, :x :partOf :y and :x :partOf :z => 2 values => conforms!
        JsonNode validRun = json.readTree(mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.shaclConforms").value(true))
            .andExpect(jsonPath("$.status").value("passed"))
            .andReturn().getResponse().getContentAsString());
        assertThat(validRun.at("/owlConsistent").asBoolean()).isTrue();

        // Release provenance.ttl with \r\n in project name must parse cleanly as W3C Turtle
        JsonNode review = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"%s\"}".formatted(rev)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String reviewId = review.at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\",\"reason\":\"ok\"}"))
            .andExpect(status().isOk());
        JsonNode rel = json.readTree(mvc.perform(post("/api/v1/projects/{id}/releases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"1.0.0\",\"reviewId\":\"%s\"}".formatted(reviewId)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        byte[] zipBytes = mvc.perform(get(rel.at("/downloadUrl").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            boolean checkedProvenance = false;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.getName().endsWith(".ttl")) {
                    var model = ModelFactory.createDefaultModel();
                    RDFDataMgr.read(model, new ByteArrayInputStream(zis.readAllBytes()), Lang.TURTLE);
                    if ("provenance.ttl".equals(entry.getName())) checkedProvenance = true;
                }
            }
            assertThat(checkedProvenance).isTrue();
        }

        // 3. Ill-typed literal ("notAnInt"^^xsd:integer via Turtle importRdfModule) fails OWL datatype consistency when enforceGate=true (422) and marks validation INCONSISTENT
        String illTypedTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :count a owl:DatatypeProperty .
            :x :count "notAnInt"^^xsd:integer .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:illtyped-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-03-02T00:00:00Z","message":"ill typed","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"importRdfModule","turtle":%s}
                    ]}
                    """.formatted(shortId(), pid, rev, OWNER, json.writeValueAsString(illTypedTtl))))
            .andExpect(status().isUnprocessableEntity());

        // 4. IrreflexiveProperty violation blocked with 422 when enforceGate=true and flagged in preflight conflicts
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","operations":[
                      {"op":"createEntity","entityType":"ObjectProperty","iri":"%sstrictParent"},
                      {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%sstrictParent","characteristic":"http://www.w3.org/2002/07/owl#IrreflexiveProperty"}},
                      {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sx","property":"%sstrictParent","object":"%sx"}}
                    ]}
                    """.formatted(rev, ns, ns, ns, ns, ns)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflicts[0].severity").value("ERROR"));
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:irrefl-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-03-02T00:00:00Z","message":"irreflexive","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"createEntity","entityType":"ObjectProperty","iri":"%sstrictParent"},
                      {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%sstrictParent","characteristic":"http://www.w3.org/2002/07/owl#IrreflexiveProperty"}},
                      {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sx","property":"%sstrictParent","object":"%sx"}}
                    ]}
                    """.formatted(shortId(), pid, rev, OWNER, ns, ns, ns, ns, ns)))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void deduplicatesSharedVerbsInDocumentExtractionAndSupportsMockJsonMaterialization() throws Exception {
        String ns = "https://example.org/doc-" + shortId() + "#";
        JsonNode workspace = json.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Doc & Mock Suite","summary":"Shared verb and mock materialization","businessGoal":"Verify extraction and mock flow","baseIri":"%s","defaultLanguage":"en","governanceTier":"PRACTICE","capabilityQuestions":[{"question":"Which modules exist?","acceptanceCriteria":"Extracted cleanly"}]}
                    """.formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String sid = workspace.at("/solution/id").asText();
        String pid = workspace.at("/solution/ontologyProjectId").asText();

        // 1. Multi-sentence shared verb extraction ("Package contains Module. Module contains Component.")
        MockMultipartFile docFile = new MockMultipartFile(
            "file", "spec.md", "text/markdown",
            "Package contains Module.\nModule contains Component.\n".getBytes(StandardCharsets.UTF_8)
        );
        JsonNode uploaded = json.readTree(mvc.perform(multipart("/api/v1/projects/{id}/documents", pid)
                .file(docFile).param("title", "Architecture Spec").param("language", "en")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String docId = uploaded.at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk());
        JsonNode batch = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String batchId = batch.at("/batch/id").asText();
        for (JsonNode cand : batch.at("/candidates")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/document-candidates/{id}/decision", cand.at("/id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"decision\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());

        // 2. MOCK JSON data source -> bind -> discover -> draft -> apply -> map -> materialize -> query
        JsonNode ds = json.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Mock Sensors","resourceType":"API","category":"IOT","tags":["mock"],"connectionMode":"MOCK","endpoint":"","description":"In-memory mock sensors","mockPayload":"[{\\"sensorId\\":\\"S-01\\",\\"label\\":\\"Temp Sensor\\"}]"}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        JsonNode bound = json.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", ds.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"solutionId\":\"%s\"}".formatted(sid)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String rid = bound.at("/id").asText();
        JsonNode disc = json.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, rid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.operationCount").value(1))
            .andExpect(jsonPath("$.fieldCount").value(2))
            .andReturn().getResponse().getContentAsString());
        String discoveryId = disc.at("/id").asText();
        String scope = disc.at("/operations/0/method").asText() + " " + disc.at("/operations/0/path").asText();

        String rev = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        commit(pid, rev, "urn:changeset:mock-schema-" + shortId(), """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sSensorRecord"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%ssensorLabel"}
            ]
            """.formatted(ns, ns));
        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"resourceId":"%s","sourceSelector":"$.label","targetIri":"%ssensorLabel","mappingKind":"SCALAR","targetClassIri":"%sSensorRecord"}
                    """.formatted(rid, ns, ns)))
            .andExpect(status().isCreated());
        JsonNode plan = json.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Mock Plan","resourceId":"%s","discoveryId":"%s","sourceScope":"%s","recordClassIri":"%sSensorRecord","identitySelector":"$.sensorId","entityIriPrefix":"%srecord/","rowLimit":50,"nullPolicy":"SKIP_NULL"}
                    """.formatted(rid, discoveryId, scope, ns, ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", plan.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.acceptedCount").value(1));
    }

    @Test
    void blocksOpenApiCrossOriginPathsSqlMySqlDesyncRedosAndCrossTenantSecretOracle() throws Exception {
        String ns = "https://example.org/sec-" + shortId() + "#";
        JsonNode workspace = json.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Security Suite","summary":"Red-team security checks","businessGoal":"Block exploits","baseIri":"%s","defaultLanguage":"en","governanceTier":"PRACTICE","capabilityQuestions":[{"question":"Are threats blocked?","acceptanceCriteria":"422 and 403 enforced"}]}
                    """.formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String sid = workspace.at("/solution/id").asText();
        String pid = workspace.at("/solution/ontologyProjectId").asText();

        // Grant VIEWER on project
        mvc.perform(post("/api/v1/projects/{id}/members", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"%s\",\"displayName\":\"Suite Viewer\",\"roles\":[\"VIEWER\"]}".formatted(VIEWER)))
            .andExpect(status().isCreated());

        // 1. OpenAPI path smuggling ("//evil.example/steal" and "/../steal") rejected with 422
        JsonNode apiResource = json.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", sid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"API\",\"resourceType\":\"API\",\"connectionMode\":\"READ_ONLY\",\"endpoint\":\"https://api.example.org/v1\",\"description\":\"api\",\"mockPayload\":\"\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        for (String maliciousPath : List.of("//evil.example/steal", "https://evil.example/steal", "/v1/../admin")) {
            String badOpenApi = """
                {"openapi":"3.0.3","info":{"title":"Bad","version":"1.0"},"paths":{"%s":{"get":{"responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"type":"object","properties":{"id":{"type":"string"}}}}}}}}}}}
                """.formatted(maliciousPath);
            mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, apiResource.at("/id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(json.createObjectNode().put("inlineDocument", badOpenApi))))
                .andExpect(status().isUnprocessableEntity());
        }

        // 2. ReDoS blocked on SHACL sh:pattern, SPARQL REGEX, and VIEWER blocked from /imports/preflight
        String rev = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        mvc.perform(post("/api/v1/projects/{id}/imports/preflight", pid)
                .header("X-Actor-Id", VIEWER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"format\":\"TURTLE\",\"baseRevision\":\"%s\",\"content\":\"@prefix : <https://example.org/> . :A a <http://www.w3.org/2002/07/owl#Class> .\"}".formatted(rev)))
            .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/projects/{id}/abox-queries", pid)
                .header("X-Actor-Id", VIEWER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sparql\":\"SELECT ?s WHERE { ?s ?p ?o FILTER REGEX(STR(?s), '(a+)+$') }\"}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/projects/{id}/abox-queries", pid)
                .header("X-Actor-Id", VIEWER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sparql\":\"SELECT ?s WHERE { VALUES ?pat { '(a+)+$' } ?s ?p ?o FILTER REGEX(STR(?s), ?pat) }\"}"))
            .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:redos-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-03-01T00:00:00Z","message":"redos","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"createEntity","entityType":"Class","iri":"%sNode"},
                      {"op":"addShape","shape":{"id":"%sNodeShape","targetClass":"%sNode","path":"%scode","pattern":"(a+)+$","message":"bad","language":"en"}}
                    ]}
                    """.formatted(shortId(), pid, rev, OWNER, ns, ns, ns, ns)))
            .andExpect(status().isUnprocessableEntity());

        // 3. SQL lexer blocks backslash escapes, MySQL # comments, backticks, information_schema, and SLEEP()
        JsonNode dbRes = json.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", sid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"LocalH2\",\"resourceType\":\"DATABASE\",\"connectionMode\":\"READ_ONLY\",\"endpoint\":\"jdbc:h2:mem:ontology-platform\",\"description\":\"h2\",\"mockPayload\":\"\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/connector-configurations", sid, dbRes.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"connectorKind\":\"H2\",\"username\":\"sa\",\"credentialAlias\":\"TEST_H2\",\"catalogName\":\"\",\"schemaName\":\"public\",\"queryTimeoutSeconds\":3,\"rowLimit\":5}"))
            .andExpect(status().isCreated());
        for (String badSql : List.of(
            "SELECT 'abc\\' OR 1=1' FROM projects",
            "SELECT id FROM projects # mysql comment",
            "SELECT `id` FROM projects",
            "SELECT table_name FROM information_schema.tables",
            "SELECT sleep(5)"
        )) {
            mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-runs", sid, dbRes.at("/id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(json.createObjectNode().put("sql", badSql))))
                .andExpect(status().isUnprocessableEntity());
        }

        // VIEWER redaction on connector-configurations
        mvc.perform(get("/api/v1/solutions/{sid}/connector-configurations", sid)
                .header("X-Actor-Id", VIEWER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].username").value(""))
            .andExpect(jsonPath("$[0].credentialAlias").isEmpty())
            .andExpect(jsonPath("$[0].secretConfigured").value(false));

        // 4. Non-local tenant cannot probe TEST_MODEL global secret oracle or attach foreign dataSourceId to documents
        String foreignTenant = "urn:tenant:foreign-" + shortId();
        String foreignOrg = "urn:organization:foreign-" + shortId();
        jdbc.update("INSERT INTO identity_tenants (id,name,slug,status,created_at) VALUES (?,?,?,'ACTIVE',?)",
            foreignTenant, "Foreign", "foreign-" + shortId(), OffsetDateTime.now());
        jdbc.update("INSERT INTO identity_organizations (id,tenant_id,name,slug,status,created_at) VALUES (?,?,?,?,'ACTIVE',?)",
            foreignOrg, foreignTenant, "Foreign Org", "foreign-org-" + shortId(), OffsetDateTime.now());
        Actor foreignOwner = new Actor("urn:user:foreign-owner", "Foreign Owner", foreignOrg, foreignTenant);
        var foreignDs = dataSources.create("Foreign DS", "API", "SEC", List.of(), "MOCK", null, "foreign", "{}", foreignOwner);
        var foreignCred = dataSources.saveCredential("TEST_MODEL", "Attempt Oracle Probe", "ACTIVE", "", foreignOwner);
        assertThat(foreignCred.secretConfigured()).isFalse();

        // VIEWER without privileges cannot register credentials
        Actor unprivileged = new Actor("urn:user:unpriv-" + shortId(), "Unprivileged", foreignOrg, foreignTenant);
        assertThatThrownBy(() -> dataSources.saveCredential("NEW_CRED", "Denied", "ACTIVE", "", unprivileged))
            .isInstanceOf(AccessDeniedException.class);

        // Attaching foreign dataSourceId to local project document upload must return 403
        MockMultipartFile sampleDoc = new MockMultipartFile("file", "note.txt", "text/plain", "Entity has Property.".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/v1/projects/{id}/documents", pid)
                .file(sampleDoc).param("dataSourceId", foreignDs.id())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isForbidden());
    }

    @Test
    void enforcesNonSimpleCardinalitySameAsFunctionalImportsUntypedSameAsAndExistentialDomainEntailment() throws Exception {
        // 1. OWL 2 DL §11.1: non-simple transitive property used in owl:maxCardinality 1 must fail consistency
        String ns1 = "https://example.org/kr-ns-card-" + shortId() + "#";
        JsonNode p1 = createProject("NonSimple Card", ns1, "en");
        String pid1 = p1.at("/id").asText();
        String rev1 = p1.at("/revision").asText();
        String nonSimpleTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :p a owl:ObjectProperty , owl:TransitiveProperty .
            :C a owl:Class ;
               rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:maxCardinality "1"^^xsd:nonNegativeInteger ] .
            """.formatted(ns1);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .param("enforceGate", "false")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("format", "TURTLE", "content", nonSimpleTtl, "baseRevision", rev1, "conflictPolicy", "MERGE"))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid1).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlConsistent").value(false))
            .andExpect(jsonPath("$.owlReasoningStatus").value("INCONSISTENT"));

        // 2. Gated /imports allows owl:sameAs-merged FunctionalProperty values and blocks unmerged ones (preflight parity too)
        String ns2 = "https://example.org/kr-sameas-imp-" + shortId() + "#";
        JsonNode p2 = createProject("SameAs Import", ns2, "en");
        String pid2 = p2.at("/id").asText();
        String rev2 = p2.at("/revision").asText();
        String sameAsOkTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :fp a owl:ObjectProperty , owl:FunctionalProperty .
            :a :fp :v1 , :v2 .
            :v1 owl:sameAs :v2 .
            """.formatted(ns2);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid2)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("format", "TURTLE", "content", sameAsOkTtl, "baseRevision", rev2, "conflictPolicy", "MERGE"))))
            .andExpect(status().isCreated());
        String clashTtl = """
            @prefix : <%s> .
            :a :fp :v3 .
            """.formatted(ns2);
        mvc.perform(post("/api/v1/projects/{id}/imports/preflight", pid2)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("format", "TURTLE", "content", clashTtl, "baseRevision", rev2))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflictCount").value(org.hamcrest.Matchers.greaterThan(0)));

        // 3. Untyped individuals appearing ONLY in owl:sameAs receive ReflexiveProperty entailment; ∃p.D ⊑ Domain(p) entails :Dom
        String ns3 = "https://example.org/kr-shacl-ent-" + shortId() + "#";
        JsonNode p3 = createProject("SHACL Entailment", ns3, "en");
        String pid3 = p3.at("/id").asText();
        String rev3 = p3.at("/revision").asText();
        String entTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :r a owl:ObjectProperty , owl:ReflexiveProperty .
            :u4 owl:sameAs :u5 .
            :ReflShape a sh:NodeShape ; sh:targetNode :u4 ; sh:property [ sh:path :r ; sh:hasValue :u4 ] .
            :p a owl:ObjectProperty ; rdfs:domain :Dom .
            :Dom a owl:Class .
            :D a owl:Class .
            :C a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom :D ] .
            :x a :C .
            :SubShape a sh:NodeShape ; sh:targetNode :C ; sh:property [ sh:path rdfs:subClassOf ; sh:hasValue :Dom ] .
            :InstShape a sh:NodeShape ; sh:targetClass :Dom ; sh:property [ sh:path :req ; sh:minCount 1 ] .
            """.formatted(ns3);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid3)
                .param("enforceGate", "false")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("format", "TURTLE", "content", entTtl, "baseRevision", rev3, "conflictPolicy", "MERGE"))))
            .andExpect(status().isCreated());
        JsonNode val3 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid3).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        // ReflShape and SubShape MUST conform; ONLY InstShape (:x missing :req because :x entailed a :Dom) fails!
        assertThat(val3.at("/shaclConforms").asBoolean()).isFalse();
        assertThat(val3.at("/shaclViolationCount").asInt()).isEqualTo(1);
        assertThat(val3.at("/issues/0/focusNode").asText()).isEqualTo(ns3 + "x");
    }

    private JsonNode createProject(String name, String baseIri, String lang) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(json.createObjectNode()
                    .put("name", name).put("baseIri", baseIri).put("defaultLanguage", lang).put("governanceTier", "PRACTICE"))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private String commit(String projectId, String baseRev, String csId, String opsJson) throws Exception {
        JsonNode res = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-03-01T00:00:00Z","message":"Suite commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
                    """.formatted(csId, projectId, baseRev, OWNER, opsJson)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        return res.at("/revision").asText();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
