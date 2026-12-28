// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Verifies OntoGate's formal semantic guarantees:
 * 1. OWL 2 EL class-coherency gate catches unsatisfiable classes even when TBox has 0 individuals.
 * 2. Out-of-OWL-2-EL profile constructs are surfaced explicitly in owlProfileViolations (never silent).
 * 3. Server-enforced strict preflight gate (enforceGate=true) blocks incoherent / conflicting commits atomically.
 * 4. Portable W3C RDF bi-temporal export (timeline.ttl: RDF Reification + PROV-O + OWL-Time) is valid
 *    Turtle 1.1 and packaged with SHA-256 integrity inside immutable Release ZIP archives.
 * 5. GraphAnalyticsService selects multilingual rdfs:label deterministically (English priority).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GovernanceSoundnessIntegrationTest {
    private static final String OWNER = "urn:user:rigour-verifier";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void unsatisfiableClassFailsValidationAndIsBlockedByStrictGateAndAiPreflight() throws Exception {
        String ns = "https://example.org/incoherent-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Coherency Rigour\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // Commit valid disjoint base classes A and B
        String baseCs = """
            {
              "specVersion":"0.1","id":"urn:changeset:base-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-08T00:00:00Z","message":"Base disjoint classes",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%sA"},
                {"op":"createEntity","entityType":"Class","iri":"%sB"},
                {"op":"addAxiom","axiom":{"type":"DisjointClasses","classIri":"%sA","disjointClass":"%sB"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns, ns, ns);
        String rev1 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(baseCs))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Propose an unsatisfiable class C <= A, C <= B (NO individuals!)
        String incoherentOps = """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sC"},
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sC","superClass":"%sA"}},
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sC","superClass":"%sB"}}
            ]
            """.formatted(ns, ns, ns, ns, ns);

        // 1. Unified Preflight detects owlCoherent=false, owlReasoningStatus=INCOHERENT & applicable=false
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev1, incoherentOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.owlCoherent").value(false))
            .andExpect(jsonPath("$.owlReasoningStatus").value("INCOHERENT"))
            .andExpect(jsonPath("$.owlDiagnostics[0]").value("Unsatisfiable class: " + ns + "C"));

        // 2. AI Proposal Preflight ALSO blocks with OWL_INCOHERENT
        mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev1, incoherentOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.blockers[0].code").value("OWL_INCOHERENT"));

        // 3. Server-enforced strict Gate blocks commit atomically (422) without changing revision
        String badCommit = """
            {
              "specVersion":"0.1","id":"urn:changeset:bad-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-08T00:01:00Z","message":"Incoherent commit",
              "operations":%s
            }
            """.formatted(UUID.randomUUID(), pid, rev1, OWNER, incoherentOps);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(badCommit))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(rev1));

        // 4. Even if committed without enforceGate, ValidationService marks status=failed, owlCoherent=false & INCOHERENT
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=false", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(badCommit))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("failed"))
            .andExpect(jsonPath("$.owlCoherent").value(false))
            .andExpect(jsonPath("$.owlReasoningStatus").value("INCOHERENT"))
            .andExpect(jsonPath("$.owlDiagnostics[0]").value("Unsatisfiable class: " + ns + "C"));
    }

    @Test
    void outOfProfileConstructsAreReportedAndBiTemporalTimelineExportsAsValidW3cRdfInReleaseZip() throws Exception {
        String ns = "https://example.org/bitemporal-rdf-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Portable BiTemporal\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // Include SymmetricProperty (outside OWL 2 EL profile!) + multilingual labels + bi-temporal fact
        String cs = """
            {
              "specVersion":"0.1","id":"urn:changeset:bt-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-08T00:00:00Z","message":"Bi-temporal + profile test",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%sAsset"},
                {"op":"setAnnotation","iri":"%sAsset","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"\\u8d44\\u4ea7","language":"zh"},
                {"op":"setAnnotation","iri":"%sAsset","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Asset","language":"en"},
                {"op":"createEntity","entityType":"ObjectProperty","iri":"%speerOf"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%speerOf","characteristic":"http://www.w3.org/2002/07/owl#SymmetricProperty"}},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstate"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sasset-1"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sasset-1","classIri":"%sAsset"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sasset-1","property":"%sstate","value":"ACTIVE","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-30T23:59:59Z"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, XSD_STRING);
        String rev1 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(cs))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 1. Validation reports SymmetricProperty explicitly in owlProfileViolations + COHERENT_INCOMPLETE + uncapped count
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("passed"))
            .andExpect(jsonPath("$.owlCoherent").value(true))
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_INCOMPLETE"))
            .andExpect(jsonPath("$.owlProfileViolationTotalCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
            .andExpect(jsonPath("$.owlProfileViolations.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));

        // 2. Deterministic multilingual label picks English over Chinese
        mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.centrality[0].label").value("Asset"));

        // 3. Direct W3C Turtle bi-temporal export parses cleanly in Apache Jena AND carries prov:Entity + prov:Activity
        String timelineTtl = mvc.perform(get("/api/v1/projects/{id}/abox/timeline/export", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(timelineTtl).contains("BiTemporalFact", "prov:Entity", "prov:Activity", "generatedAtTime", "hasBeginning", "2026-01-01T00:00:00Z", "2026-06-30T23:59:59Z");
        Model parsedTimeline = ModelFactory.createDefaultModel();
        RDFDataMgr.read(parsedTimeline, new ByteArrayInputStream(timelineTtl.getBytes(StandardCharsets.UTF_8)), Lang.TURTLE);
        assertThat(parsedTimeline.size()).isGreaterThan(10);

        // 4. Immutable Release Package ZIP bundles timeline.ttl + SHA-256 entry in manifest.json
        String reviewId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"%s\"}".formatted(rev1)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"Practice sign-off\"}"))
            .andExpect(status().isOk());
        String releaseId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/releases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"1.0.0\",\"reviewId\":\"%s\"}".formatted(reviewId)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/releaseId").asText();
        byte[] zipBytes = mvc.perform(get("/api/v1/releases/{id}/package", releaseId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();

        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsKeys("manifest.json", "ontology.ttl", "shapes.ttl", "provenance.ttl", "timeline.ttl");
        JsonNode manifest = json.readTree(entries.get("manifest.json"));
        assertThat(manifest.at("/entrypoints/timeline").asText()).isEqualTo("timeline.ttl");
        assertThat(manifest.at("/integrity/timeline.ttl").asText()).matches("^[a-f0-9]{64}$");
        assertThat(entries.get("timeline.ttl")).contains("2026-01-01T00:00:00Z", "BiTemporalFact");
    }

    @Test
    void graphAnalyticsProjectsSchemaOrgDomainRangeAndOwlRestrictions() throws Exception {
        String ns = "https://example.org/sosa-ssn-proj-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"SOSA SSN Projection\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        String turtle = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix schema: <http://schema.org/> .
            @prefix ex: <%s> .
            ex:Sensor a owl:Class ; rdfs:label "Sensor"@en .
            ex:Observation a owl:Class ; rdfs:label "Observation"@en .
            ex:Deployment a owl:Class ; rdfs:label "Deployment"@en .
            ex:madeObservation a owl:ObjectProperty ;
              schema:domainIncludes ex:Sensor ;
              schema:rangeIncludes ex:Observation .
            ex:Sensor rdfs:subClassOf [
              a owl:Restriction ;
              owl:onProperty ex:hasDeployment ;
              owl:allValuesFrom ex:Deployment
            ] .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", turtle,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodeCount").value(3))
            .andExpect(jsonPath("$.edgeCount").value(2))
            .andExpect(jsonPath("$.centrality[0].iri").value(ns + "Sensor"))
            .andExpect(jsonPath("$.centrality[0].degree").value(2))
            .andExpect(jsonPath("$.linkSuggestions.length()").value(1));
    }

    @Test
    void preflightGateBlocksShaclViolationsSymmetricallyAndSupportsFunctionalDatatypeProperties() throws Exception {
        String ns = "https://example.org/formal-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String xsdString = "http://www.w3.org/2001/XMLSchema#string";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R3 Formal Gate\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // 1. SymmetricProperty on DatatypeProperty MUST still be rejected (HTTP 422) per OWL 2 specification
        String illegalSymmetricDataProp = """
            {
              "specVersion":"0.1","id":"urn:changeset:bad-sym-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:00:00Z","message":"Illegal symmetric datatype property",
              "operations":[
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%staxId"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%staxId","characteristic":"http://www.w3.org/2002/07/owl#SymmetricProperty"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(illegalSymmetricDataProp))
            .andExpect(status().isUnprocessableEntity());

        // 2. owl:FunctionalProperty on DatatypeProperty (DatatypePropertyCharacteristic) + SHACL minCount shape succeeds
        String baseSetup = """
            {
              "specVersion":"0.1","id":"urn:changeset:base-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:01:00Z","message":"Functional datatype property + SHACL shape",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%sCompany"},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%staxId"},
                {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%staxId","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
                {"op":"addShape","shape":{"id":"%sCompanyTaxShape","targetClass":"%sCompany","path":"%staxId","datatype":"%s","minCount":1,"message":"Company must declare taxId","language":"en"}},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sacme"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sacme","classIri":"%sCompany"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sacme","property":"%staxId","value":"TAX-001","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-30T23:59:59Z"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns, ns, ns, ns, ns, xsdString, ns, ns, ns, ns, ns, xsdString);
        JsonNode committed = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(baseSetup))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String rev1 = committed.at("/revision").asText();

        // 3. SHACL-violating ChangeSet returns applicable=false on /changesets/preflight AND HTTP 422 on enforceGate=true
        String shaclViolatingOps = """
            [
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sbad-corp"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sbad-corp","classIri":"%sCompany"}}
            ]
            """.formatted(ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev1, shaclViolatingOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.shaclConforms").value(false))
            .andExpect(jsonPath("$.applicable").value(false));

        // 4. Functional DatatypeProperty escalates overlapping bi-temporal DataPropertyAssertion to TEMPORAL ERROR
        String overlappingDataOps = """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sacme","property":"%staxId","value":"TAX-002","datatype":"%s","validFrom":"2026-03-01T00:00:00Z","validUntil":"2026-12-31T23:59:59Z"}}
            ]
            """.formatted(ns, ns, xsdString);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev1, overlappingDataOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.type == 'TEMPORAL')].severity").value("ERROR"));
    }

    @Test
    void biTemporalAndGraphAnalyticsResponsesMatchOpenApiSchemasFieldForField() throws Exception {
        Path contractPath = Path.of("../../contracts/platform-api.openapi.yaml");
        if (!Files.exists(contractPath)) contractPath = Path.of("contracts/platform-api.openapi.yaml");
        JsonNode schemas = new ObjectMapper(new YAMLFactory()).readTree(Files.readString(contractPath))
            .at("/components/schemas");

        String ns = "https://example.org/schema-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String xsdString = "http://www.w3.org/2001/XMLSchema#string";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R3 Schema Match\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        String setup = """
            {
              "specVersion":"0.1","id":"urn:changeset:schema-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:02:00Z","message":"Seed graph & timeline",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%sA"},
                {"op":"createEntity","entityType":"Class","iri":"%sB"},
                {"op":"createEntity","entityType":"Class","iri":"%sC"},
                {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sB","superClass":"%sA"}},
                {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sC","superClass":"%sA"}},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%scode"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%si1"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%si1","classIri":"%sB"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%si1","property":"%scode","value":"V1","datatype":"%s"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, xsdString);
        JsonNode committed = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(setup))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());

        JsonNode factsPayload = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/facts", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertMatchesOpenApiObjectSchema(factsPayload, schemas.get("BiTemporalTimelineView"));
        assertThat(factsPayload.get("facts")).isNotEmpty();
        assertMatchesOpenApiObjectSchema(factsPayload.get("facts").get(0), schemas.get("BiTemporalFactView"));

        JsonNode analyticsPayload = json.readTree(mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertMatchesOpenApiObjectSchema(analyticsPayload, schemas.get("GraphAnalyticsView"));
        assertMatchesOpenApiObjectSchema(analyticsPayload.get("centrality").get(0), schemas.at("/GraphAnalyticsView/properties/centrality/items"));
        assertMatchesOpenApiObjectSchema(analyticsPayload.get("communities").get(0), schemas.at("/GraphAnalyticsView/properties/communities/items"));
        assertMatchesOpenApiObjectSchema(analyticsPayload.get("linkSuggestions").get(0), schemas.at("/GraphAnalyticsView/properties/linkSuggestions/items"));

        JsonNode preflightPayload = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sD\"}]}".formatted(committed.at("/revision").asText(), ns)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertMatchesOpenApiObjectSchema(preflightPayload, schemas.get("ChangeSetPreflightResponse"));

        JsonNode validationPayload = json.readTree(mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        assertMatchesOpenApiObjectSchema(validationPayload, schemas.get("ValidationResult"));
    }

    @Test
    void pureOwl2ElReturnsCoherentCompleteAndRdfValueSpaceEqualityPreventsFalseTemporalConflicts() throws Exception {
        String ns = "https://example.org/semantics-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String xsdInteger = "http://www.w3.org/2001/XMLSchema#integer";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R4 Semantics\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // 1. Pure OWL 2 EL class/object-property ontology (0 DataProperties, 0 profile violations) -> COHERENT_COMPLETE
        String pureEl = """
            {
              "specVersion":"0.1","id":"urn:changeset:pure-el-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:00:00Z","message":"Pure OWL 2 EL",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%sDevice"},
                {"op":"createEntity","entityType":"Class","iri":"%sSensor"},
                {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sSensor","superClass":"%sDevice"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns, ns, ns);
        String rev1 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(pureEl))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_COMPLETE"))
            .andExpect(jsonPath("$.owlProfileViolationTotalCount").value(0));

        // 2. Add Functional DatatypeProperty assertion "1"^^xsd:integer; ELK switches to COHERENT_INCOMPLETE
        String dataPropCs = """
            {
              "specVersion":"0.1","id":"urn:changeset:dp-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:01:00Z","message":"Integer functional fact",
              "operations":[
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%spriority"},
                {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%spriority","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%ss1"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%ss1","classIri":"%sSensor"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%ss1","property":"%spriority","value":"1","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-30T23:59:59Z"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev1, OWNER, ns, ns, ns, ns, ns, ns, ns, xsdInteger);
        String rev2 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(dataPropCs))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 3. Incoming "01"^^xsd:integer is value-space equal to "1"^^xsd:integer -> 0 TEMPORAL conflicts!
        String sameValueOps = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%ss1","property":"%spriority","value":"01","datatype":"%s","validFrom":"2026-03-01T00:00:00Z","validUntil":"2026-09-30T23:59:59Z"}}]
            """.formatted(ns, ns, xsdInteger);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev2, sameValueOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_INCOMPLETE"))
            .andExpect(jsonPath("$.conflicts.length()").value(0));

        // 4. Incoming "2"^^xsd:integer over overlapping window -> TEMPORAL ERROR conflict!
        String diffValueOps = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%ss1","property":"%spriority","value":"2","datatype":"%s","validFrom":"2026-03-01T00:00:00Z","validUntil":"2026-09-30T23:59:59Z"}}]
            """.formatted(ns, ns, xsdInteger);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev2, diffValueOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.type == 'TEMPORAL')].severity").value("ERROR"));
    }

    @Test
    void elkAllowlistCatchesHasKeyAndBiTemporalSupportsRecurringOccurrencesDisjointFunctionalDataAndImports() throws Exception {
        String ns = "https://example.org/bitemporal-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String xsdInt = "http://www.w3.org/2001/XMLSchema#integer";

        // 1. owl:hasKey (valid OWL 2 EL, unsupported by ELK 0.6.0) MUST return COHERENT_INCOMPLETE
        JsonNode hasKeyProj = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R5 HasKey Allowlist\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String hkPid = hasKeyProj.at("/id").asText();
        String hasKeyClashTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <%s> .
            ex:Person a owl:Class ; owl:hasKey ( ex:hasPassport ) .
            ex:Passport a owl:Class .
            ex:hasPassport a owl:ObjectProperty .
            ex:p1 a owl:NamedIndividual , ex:Person ; ex:hasPassport ex:pass1 .
            ex:p2 a owl:NamedIndividual , ex:Person ; ex:hasPassport ex:pass1 .
            ex:pass1 a owl:NamedIndividual , ex:Passport .
            ex:p1 owl:differentFrom ex:p2 .
            """.formatted(ns);
        // Default enforceGate=true rejects hasKey + differentFrom clash as INCONSISTENT (422)
        mvc.perform(post("/api/v1/projects/{id}/imports", hkPid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", hasKeyClashTtl,
                    "baseRevision", hasKeyProj.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Consistent owl:hasKey ontology imports cleanly (201) and reports COHERENT_INCOMPLETE (outside ELK allowlist)
        String hasKeyConsistentTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <%s> .
            ex:Person a owl:Class ; owl:hasKey ( ex:hasPassport ) .
            ex:Passport a owl:Class .
            ex:hasPassport a owl:ObjectProperty .
            ex:p1 a owl:NamedIndividual , ex:Person ; ex:hasPassport ex:pass1 .
            ex:p2 a owl:NamedIndividual , ex:Person ; ex:hasPassport ex:pass2 .
            ex:pass1 a owl:NamedIndividual , ex:Passport .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", hkPid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", hasKeyConsistentTtl,
                    "baseRevision", hasKeyProj.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", hkPid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_INCOMPLETE"));
        // Imported NamedIndividual assertions are immediately visible in /abox/facts
        mvc.perform(get("/api/v1/projects/{id}/abox/facts", hkPid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)));

        // 2. + Recurring Q1+Q3 occurrence identity, superseded_by lineage, and disjoint Functional DatatypeProperty
        JsonNode btProj = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R5 BiTemporal\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = btProj.at("/id").asText();
        String rev0 = btProj.at("/revision").asText();

        String seed = """
            {
              "specVersion":"0.1","id":"urn:cs:bt-seed-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:00:00Z","message":"Q1 facts",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%sAsset"},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%srank"},
                {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%srank","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa1"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa1","classIri":"%sAsset"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"ACTIVE","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-03-31T23:59:59Z"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%srank","value":"1","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-30T23:59:59Z"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, OWNER, ns, ns, ns, ns, ns, ns, ns, ns, ns, XSD_STRING, ns, ns, xsdInt);
        String rev1 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(seed))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Re-assert SAME triple (a1, status, "ACTIVE") for disjoint Q3 [Jul-Sep]
        String q3Commit = """
            {
              "specVersion":"0.1","id":"urn:cs:bt-q3-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:01:00Z","message":"Q3 recurring occurrence",
              "operations":[
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"ACTIVE","datatype":"%s","validFrom":"2026-07-01T00:00:00Z","validUntil":"2026-09-30T23:59:59Z"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev1, OWNER, ns, ns, XSD_STRING);
        String rev2 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(q3Commit))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Both Q1 and Q3 must return status=ACTIVE; Q2 (May 15) must return 0 status facts
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at?validAt=2026-02-15T00:00:00Z", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.predicate == '%sstatus')].objectValue", ns).value("ACTIVE"));
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at?validAt=2026-08-15T00:00:00Z", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.predicate == '%sstatus')].objectValue", ns).value("ACTIVE"));
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at?validAt=2026-05-15T00:00:00Z", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.predicate == '%sstatus')]", ns).isEmpty());

        // Disjoint consecutive window on Functional DatatypeProperty (rank=2 in Jul-Dec) MUST be applicable=true with 0 conflicts
        String disjointRankOps = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%srank","value":"2","datatype":"%s","validFrom":"2026-07-01T00:00:00Z","validUntil":"2026-12-31T23:59:59Z"}}]
            """.formatted(ns, ns, xsdInt);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev2, disjointRankOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.conflicts.length()").value(0));

        // remove+add replacement on status populates ontogate:supersededBy in timeline.ttl
        String replaceCs = """
            {
              "specVersion":"0.1","id":"urn:cs:bt-rep-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:02:00Z","message":"Replace ACTIVE with SUSPENDED",
              "operations":[
                {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"ACTIVE","datatype":"%s"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"SUSPENDED","datatype":"%s","validFrom":"2026-10-01T00:00:00Z","validUntil":"2026-12-31T23:59:59Z"}}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev2, OWNER, ns, ns, XSD_STRING, ns, ns, XSD_STRING);
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(replaceCs))
            .andExpect(status().isCreated());
        String exportedTtl = mvc.perform(get("/api/v1/projects/{id}/abox/timeline/export", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(exportedTtl).contains("prov:invalidatedAtTime", "ontogate:supersededBy");
    }

    @Test
    void round6ForensicRegressionsElkNativeIncompletenessFunctionalGatesAndApiSafety() throws Exception {
        String ns = "https://example.org/functional-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String xsdInt = "http://www.w3.org/2001/XMLSchema#integer";

        // 1. owl:bottomObjectProperty ABox counterexample (valid OWL 2 EL, logically inconsistent) MUST be blocked by default gate and certified INCONSISTENT (never COHERENT_COMPLETE)
        JsonNode bpProj = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R6 BottomObjectProperty\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String bpPid = bpProj.at("/id").asText();
        String bottomPropTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <%s> .
            ex:p a owl:ObjectProperty ; rdfs:subPropertyOf owl:bottomObjectProperty .
            ex:a a owl:NamedIndividual ; ex:p ex:b .
            ex:b a owl:NamedIndividual .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", bpPid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", bottomPropTtl,
                    "baseRevision", bpProj.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=false", bpPid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", bottomPropTtl,
                    "baseRevision", bpProj.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", bpPid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlConsistent").value(false))
            .andExpect(jsonPath("$.owlReasoningStatus").value("INCONSISTENT"));

        // 1b. Non-contradictory owl:topObjectProperty TBox axiom (outside ELK's completeness allowlist) MUST still downgrade honestly to COHERENT_INCOMPLETE
        JsonNode tpProj = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R6 TopObjectProperty\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String tpPid = tpProj.at("/id").asText();
        String topPropTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <%s> .
            ex:q a owl:ObjectProperty ; rdfs:subPropertyOf owl:topObjectProperty .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", tpPid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", topPropTtl,
                    "baseRevision", tpProj.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", tpPid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_INCOMPLETE"));

        // 2. Export format normalization accepts RDF_XML and JSON_LD
        mvc.perform(get("/api/v1/projects/{id}/exports?format=RDF_XML", bpPid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.containsString("rdf:RDF")));
        mvc.perform(get("/api/v1/projects/{id}/exports?format=JSON_LD", bpPid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.containsString("@")));

        // 3. Missing/blank baseRevision returns clean 422 without NPE (500) or raw Java controller signature leak
        String badPreflightBody = mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", bpPid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"\",\"operations\":[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sC1\"}]}".formatted(ns)))
            .andExpect(status().isUnprocessableEntity())
            .andReturn().getResponse().getContentAsString();
        assertThat(badPreflightBody).doesNotContain("PlatformController", "ResponseEntity", "NullPointerException");

        // 4. & Intra-ChangeSet overlapping Functional DataProp/ObjProp + atemporal Functional ObjProp + ?includeBounded=true
        JsonNode fpProj = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R6 Functional Gates\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = fpProj.at("/id").asText();
        String rev = fpProj.at("/revision").asText();

        String setup = """
            {
              "specVersion":"0.1","id":"urn:cs:fn-setup-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:00:00Z","message":"R6 setup",
              "operations":[
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%srank"},
                {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%srank","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
                {"op":"createEntity","entityType":"ObjectProperty","iri":"%sinZone"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%sinZone","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sd1"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sd2"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sz1"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%sz2"}
              ]
            }
            """.formatted(UUID.randomUUID(), pid, rev, OWNER, ns, ns, ns, ns, ns, ns, ns, ns);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(setup))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 4a. Intra-ChangeSet overlapping Functional DatatypeProperty windows -> BLOCKED (TEMPORAL ERROR + 422)
        String intraDataOps = """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sd1","property":"%srank","value":"10","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sd1","property":"%srank","value":"20","datatype":"%s","validFrom":"2026-04-01T00:00:00Z","validUntil":"2026-10-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, xsdInt, ns, ns, xsdInt);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, intraDataOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.type == 'TEMPORAL' && @.severity == 'ERROR')]").isNotEmpty());
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:fn-intra-d-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"%s\"},\"createdAt\":\"2026-12-09T00:01:00Z\",\"message\":\"bad\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pid, rev, OWNER, intraDataOps)))
            .andExpect(status().isUnprocessableEntity());

        // 4b. Intra-ChangeSet overlapping Functional ObjectProperty windows -> BLOCKED (TEMPORAL ERROR + 422)
        String intraObjOps = """
            [
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sd1","property":"%sinZone","object":"%sz1","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sd1","property":"%sinZone","object":"%sz2","validFrom":"2026-04-01T00:00:00Z","validUntil":"2026-10-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, intraObjOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.type == 'TEMPORAL' && @.severity == 'ERROR')]").isNotEmpty());

        // 4c. Intra-ChangeSet DISJOINT Functional DatatypeProperty windows -> ALLOWED (201) and visible via ?includeBounded=true
        String disjointIntraOps = """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sd1","property":"%srank","value":"10","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-30T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sd1","property":"%srank","value":"20","datatype":"%s","validFrom":"2026-07-01T00:00:00Z","validUntil":"2026-12-31T00:00:00Z"}}
            ]
            """.formatted(ns, ns, xsdInt, ns, ns, xsdInt);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:fn-disjoint-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"%s\"},\"createdAt\":\"2026-12-09T00:02:00Z\",\"message\":\"ok disjoint\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pid, rev, OWNER, disjointIntraOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        mvc.perform(get("/api/v1/projects/{id}/abox/facts?includeBounded=true", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.validUntil != null)]").value(org.hamcrest.Matchers.hasSize(org.hamcrest.Matchers.greaterThanOrEqualTo(2))));

        // 4d. Atemporal Functional ObjectProperty conflict across commits -> BLOCKED (VALUE ERROR + 422)
        String obj1 = """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sd2","property":"%sinZone","object":"%sz1"}}]
            """.formatted(ns, ns, ns);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:fn-obj1-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"%s\"},\"createdAt\":\"2026-12-09T00:03:00Z\",\"message\":\"obj1\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pid, rev, OWNER, obj1)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        String obj2 = """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sd2","property":"%sinZone","object":"%sz2"}}]
            """.formatted(ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, obj2)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.type == 'VALUE' && @.severity == 'ERROR')]").isNotEmpty());
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:fn-obj2-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"%s\"},\"createdAt\":\"2026-12-09T00:04:00Z\",\"message\":\"obj2\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pid, rev, OWNER, obj2)))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void round7ForensicRegressionsLfiImportTruncationSnapshotIsolationAndGateSafety() throws Exception {
        String ns = "https://example.org/module-gate-" + UUID.randomUUID().toString().substring(0, 6) + "/";

        // 1. JSON-LD file:// LFI, relative path, and @import references MUST be rejected
        JsonNode p1 = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R7 Security & Imports\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid1 = p1.at("/id").asText();
        String rev1 = p1.at("/revision").asText();
        for (String badJsonLd : java.util.List.of(
            "{\"@context\":\"file:///etc/hostname\",\"@id\":\"" + ns + "X\",\"@type\":\"http://www.w3.org/2002/07/owl#Class\"}",
            "{\"@context\":\"../../etc/passwd\",\"@id\":\"" + ns + "X\",\"@type\":\"http://www.w3.org/2002/07/owl#Class\"}",
            "{\"@context\":{\"@import\":\"file:///etc/passwd\"},\"@id\":\"" + ns + "X\",\"@type\":\"http://www.w3.org/2002/07/owl#Class\"}"
        )) {
            mvc.perform(post("/api/v1/projects/{id}/imports/preflight", pid1)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("format", "JSON_LD", "content", badJsonLd, "baseRevision", rev1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.error", org.hamcrest.Matchers.containsString("Remote JSON-LD")));
            mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("format", "JSON_LD", "content", badJsonLd, "baseRevision", rev1, "conflictPolicy", "MERGE"))))
                .andExpect(status().isUnprocessableEntity());
        }

        // 2. 55-conflict RDF import preserves exact conflictCount=55 and enforces KEEP_CURRENT & USE_INCOMING past item 50
        StringBuilder baseTtl = new StringBuilder("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n@prefix ex: <" + ns + "> .\n");
        StringBuilder incTtl = new StringBuilder(baseTtl);
        for (int i = 1; i <= 55; i++) {
            baseTtl.append("ex:C").append(i).append(" a owl:Class ; rdfs:label \"Old").append(i).append("\"@en .\n");
            incTtl.append("ex:C").append(i).append(" a owl:Class ; rdfs:label \"New").append(i).append("\"@en .\n");
        }
        JsonNode seedImp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", baseTtl.toString(), "baseRevision", rev1, "conflictPolicy", "MERGE"))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String revAfterSeed = seedImp.at("/revision").asText();
        long baseCount = seedImp.at("/ontologyStatementCount").asLong();

        mvc.perform(post("/api/v1/projects/{id}/imports/preflight", pid1)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", incTtl.toString(), "baseRevision", revAfterSeed))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflictCount").value(55))
            .andExpect(jsonPath("$.conflicts.length()").value(50));

        JsonNode keepImp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", incTtl.toString(), "baseRevision", revAfterSeed, "conflictPolicy", "KEEP_CURRENT"))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.conflictCount").value(55))
            .andExpect(jsonPath("$.addedStatementCount").value(0))
            .andExpect(jsonPath("$.ontologyStatementCount").value(baseCount))
            .andReturn().getResponse().getContentAsString());

        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", incTtl.toString(), "baseRevision", keepImp.at("/revision").asText(), "conflictPolicy", "USE_INCOMING"))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.conflictCount").value(55))
            .andExpect(jsonPath("$.ontologyStatementCount").value(baseCount));

        // 3. Ontology with omitted external owl:imports MUST downgrade to COHERENT_INCOMPLETE
        JsonNode pImp = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R7 Stripped Import\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pidImp = pImp.at("/id").asText();
        String importDeclTtl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n<" + ns + "ont> a owl:Ontology ; owl:imports <https://example.org/unloaded.owl> .\n<" + ns + "A> a owl:Class .\n";
        mvc.perform(post("/api/v1/projects/{id}/imports", pidImp)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", importDeclTtl, "baseRevision", pImp.at("/revision").asText(), "conflictPolicy", "USE_INCOMING"))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pidImp).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_INCOMPLETE"));

        // 4. Nonexistent sha256 baseRevision returns clean 422 (never 500) & graph-analytics enforces auth before load (403)
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pidImp)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"sha256:0000000000000000000000000000000000000000000000000000000000000000\",\"operations\":[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sZ\"}]}".formatted(ns)))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pidImp).header("X-Actor-Id", "urn:user:outsider-probe"))
            .andExpect(status().isForbidden());

        // 5. & importRdfModule FunctionalProperty gate, atomic bounded correction under sh:maxCount 1, and Release snapshot timeline isolation
        JsonNode pGate = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R7 Gate & Release\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pidG = pGate.at("/id").asText();
        String revG = pGate.at("/revision").asText();

        // 5a. importRdfModule conflicting functional property MUST be blocked by enforceGate=true
        String badModuleTtl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix ex: <" + ns + "> .\nex:tier a owl:DatatypeProperty , owl:FunctionalProperty .\nex:s1 a owl:NamedIndividual ; ex:tier \"LOW\"@en , \"CRITICAL\"@en .\n";
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pidG)
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "specVersion", "0.1", "id", "urn:cs:mod-bad-" + UUID.randomUUID(), "projectId", pidG, "baseRevision", revG,
                    "source", Map.of("kind", "human", "actorId", "demo-researcher-gate"), "createdAt", "2026-12-09T01:00:00Z", "message", "bad module",
                    "operations", java.util.List.of(Map.of("op", "importRdfModule", "turtle", badModuleTtl))
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 5b. Setup functional property + sh:maxCount 1 + bounded Q1 assertion
        String setupOps = """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sSupplier"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%stier"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%stier","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
              {"op":"addShape","shape":{"id":"%sTierShape","targetClass":"%sSupplier","path":"%stier","maxCount":1}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%ss1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%ss1","classIri":"%sSupplier"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%ss1","property":"%stier","value":"LOW","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns);
        revG = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pidG)
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:mod-setup-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"demo-researcher-gate\"},\"createdAt\":\"2026-12-09T01:01:00Z\",\"message\":\"setup\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pidG, revG, setupOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 5c. Atomic correction (addAxiom BEFORE removeAxiom!) over SAME window under sh:maxCount 1 + enforceGate=true -> MUST SUCCEED (201)
        String corrOps = """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%ss1","property":"%stier","value":"HIGH","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}},
              {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%ss1","property":"%stier","value":"LOW"}}
            ]
            """.formatted(ns, ns, ns, ns);
        revG = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pidG)
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:mod-corr-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"demo-researcher-gate\"},\"createdAt\":\"2026-12-09T01:02:00Z\",\"message\":\"atomic corr\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pidG, revG, corrOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 5d. Approve v1 review, then commit future v2 fact, then release v1 -> timeline.ttl MUST NOT leak v2 fact, and provenance.ttl MUST use valid absolute actor IRI & single slash
        JsonNode review = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pidG)
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"%s\"}".formatted(revG)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/reviews/{id}/decisions", review.at("/id").asText())
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"verified\"}"))
            .andExpect(status().isOk());

        Thread.sleep(20);
        String futureOps = """
            [
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sfuture_v2_leak"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sfuture_v2_leak","classIri":"%sSupplier"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sfuture_v2_leak","property":"%stier","value":"FUTURE"}}
            ]
            """.formatted(ns, ns, ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pidG)
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:mod-future-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"demo-researcher-gate\"},\"createdAt\":\"2026-12-09T01:03:00Z\",\"message\":\"v2\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pidG, revG, futureOps)))
            .andExpect(status().isCreated());

        JsonNode rel = json.readTree(mvc.perform(post("/api/v1/projects/{id}/releases", pidG)
                .header("X-Actor-Id", "demo-researcher-gate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"1.0.0\",\"reviewId\":\"%s\"}".formatted(review.at("/id").asText())))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        byte[] zipBytes = mvc.perform(get("/api/v1/releases/{id}/package", rel.at("/releaseId").asText())
                .header("X-Actor-Id", "demo-researcher-gate"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();

        Map<String, String> entries = new HashMap<>();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zis.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        assertThat(entries.get("ontology.ttl")).doesNotContain("future_v2_leak");
        assertThat(entries.get("timeline.ttl")).doesNotContain("future_v2_leak");
        assertThat(entries.get("provenance.ttl")).contains("<urn:actor:demo-researcher-gate>");
        assertThat(entries.get("provenance.ttl")).doesNotContain("//1.0.0>");
        JsonNode manifestJson = json.readTree(entries.get("manifest.json"));
        assertThat(manifestJson.at("/provenance/approvedBy/0").asText()).isEqualTo("urn:actor:demo-researcher-gate");
    }

    @Test
    void round8ForensicRegressionsSparqlSubquerySsrfBypassGatesAndEnglishDocExtraction() throws Exception {
        String ns = "https://example.org/sparql-gate-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        String owner = "gate-modeler";
        JsonNode proj = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"R8 Gate Closure\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();

        // SPARQL subquery SERVICE and FILTER EXISTS SERVICE MUST return HTTP 422 (never 500 / outbound SSRF)
        for (String evilSparql : java.util.List.of(
            "SELECT * WHERE { { SELECT * WHERE { SERVICE <http://127.0.0.1:8080/api/v1/health/live> { ?s ?p ?o } } } }",
            "SELECT ?s WHERE { ?s ?p ?o . FILTER EXISTS { SERVICE <http://127.0.0.1:8080/> { ?x ?y ?z } } }",
            "SELECT * WHERE { { SELECT * FROM <file:///etc/hostname> WHERE { ?s ?p ?o } } }"
        )) {
            mvc.perform(post("/api/v1/projects/{id}/abox-queries", pid)
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("sparql", evilSparql))))
                .andExpect(status().isUnprocessableEntity());
        }

        // Seed DisjointClasses(A, B), FunctionalProperty(hasCode), item1:A with hasCode="CODE-1", SHACL AShape minCount=1
        String seedOps = """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sA"},
              {"op":"createEntity","entityType":"Class","iri":"%sB"},
              {"op":"createEntity","entityType":"Class","iri":"%sC"},
              {"op":"addAxiom","axiom":{"type":"DisjointClasses","classIri":"%sA","disjointClass":"%sB"}},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%shasCode"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%shasCode","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sitem1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sitem1","classIri":"%sA"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%shasCode","value":"CODE-1"}},
              {"op":"addShape","shape":{"id":"%sAShape","targetClass":"%sA","path":"%shasCode","minCount":1,"message":"A requires hasCode"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"specVersion\":\"0.1\",\"id\":\"urn:cs:gate-seed-%s\",\"projectId\":\"%s\",\"baseRevision\":\"%s\",\"source\":{\"kind\":\"human\",\"actorId\":\"%s\"},\"createdAt\":\"2026-12-09T02:00:00Z\",\"message\":\"gate seed\",\"operations\":%s}"
                    .formatted(UUID.randomUUID(), pid, rev, owner, seedOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // AI Proposal subset cherry-picking (accept add CODE-2, reject remove CODE-1) MUST be blocked on /apply (422)
        String subsetOps = """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%shasCode","value":"CODE-2"}},
              {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%shasCode","value":"CODE-1"}}
            ]
            """.formatted(ns, ns, ns, ns);
        JsonNode prop1 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"Subset attack\",\"instruction\":\"update\",\"model\":\"test\",\"evidence\":[\"urn:doc:1\"],\"operations\":%s}".formatted(rev, subsetOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", prop1.at("/items/0/id").asText())
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content("{\"accepted\":true,\"reason\":\"keep\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", prop1.at("/items/1/id").asText())
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content("{\"accepted\":false,\"reason\":\"drop\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", prop1.at("/id").asText()).header("X-Actor-Id", owner))
            .andExpect(status().isUnprocessableEntity());

        // AI Proposal introducing a NEW SHACL violation MUST be blocked on /apply (422)
        String shaclOps = """
            [
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sitem2"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sitem2","classIri":"%sA"}}
            ]
            """.formatted(ns, ns, ns);
        JsonNode prop2 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"SHACL attack\",\"instruction\":\"add item2\",\"model\":\"test\",\"evidence\":[\"urn:doc:2\"],\"operations\":%s}".formatted(rev, shaclOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        for (JsonNode item : prop2.path("items")) {
            mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", item.at("/id").asText())
                    .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content("{\"accepted\":true,\"reason\":\"accept\"}"))
                .andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", prop2.at("/id").asText()).header("X-Actor-Id", owner))
            .andExpect(status().isUnprocessableEntity());

        // & English document extraction produces @en labels & taxonomy/definition/SHACL candidates, AND /apply blocks INCOHERENT OWL edits
        String enMd = "# BatteryPack\n\nBatteryPack is defined as a rechargeable energy storage assembly.\n\nLithiumBattery is a subclass of BatteryPack.\n\nBatteryPack contains CellModule.\n\nBatteryPack must have serialNumber.\n";
        JsonNode doc = json.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart("/api/v1/projects/{id}/documents", pid)
                .file(new org.springframework.mock.web.MockMultipartFile("file", "spec.md", "text/markdown", enMd.getBytes(StandardCharsets.UTF_8)))
                .param("title", "English Battery Spec")
                .header("X-Actor-Id", owner))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.asset.language").value("en"))
            .andReturn().getResponse().getContentAsString());
        String docId = doc.at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId).header("X-Actor-Id", owner)).andExpect(status().isOk());
        JsonNode batch = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        Set<String> types = new HashSet<>();
        for (JsonNode c : batch.path("candidates")) {
            types.add(c.path("candidateType").asText());
            assertThat(c.path("operations").toString()).doesNotContain("\"zh-CN\"");
        }
        assertThat(types).contains("CLASS", "DEFINITION", "SUBCLASS_OF", "OBJECT_PROPERTY", "SHACL");

        String firstCandId = batch.at("/candidates/0/id").asText();
        String evilDocOps = """
            {"decision":"ACCEPTED","reason":"inject unsatisfiable C","operations":[
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sC","superClass":"%sA"}},
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sC","superClass":"%sB"}}
            ]}
            """.formatted(ns, ns, ns, ns);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .patch("/api/v1/document-candidates/{id}/decision", firstCandId)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content(evilDocOps))
            .andExpect(status().isOk());
        String batchId = batch.at("/batch/id").asText();
        mvc.perform(post("/api/v1/document-extraction-batches/{id}/preflight", batchId).header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(false));
        mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId).header("X-Actor-Id", owner))
            .andExpect(status().isUnprocessableEntity());

        // Branch merge introducing a FunctionalProperty conflict MUST be marked BLOCKED
        JsonNode branch = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"gate-conflict-branch\",\"description\":\"conflict\",\"baseRevision\":\"%s\"}".formatted(rev)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branch.at("/id").asText())
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"message\":\"conflicting functional value\",\"operations\":[{\"op\":\"addAxiom\",\"axiom\":{\"type\":\"DataPropertyAssertion\",\"subject\":\"%sitem1\",\"property\":\"%shasCode\",\"value\":\"CODE-999\"}}]}".formatted(rev, ns, ns)))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branch.at("/id").asText())
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Conflicting MR\",\"description\":\"should block\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andExpect(jsonPath("$.evidence.validationStatus").value("failed"));

        // Confirm zero dirty triples were committed to the base project draft
        mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value(rev));
    }

    private static void assertMatchesOpenApiObjectSchema(JsonNode payload, JsonNode schema) {
        assertThat(payload.isObject()).isTrue();
        Set<String> allowedProps = new HashSet<>();
        schema.path("properties").fieldNames().forEachRemaining(allowedProps::add);
        Set<String> actualProps = new HashSet<>();
        payload.fieldNames().forEachRemaining(actualProps::add);
        for (JsonNode req : schema.path("required")) {
            assertThat(actualProps).as("Missing OpenAPI required property: " + req.asText()).contains(req.asText());
        }
        if (schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").asBoolean()) {
            assertThat(allowedProps).as("Payload contains undocumented property outside OpenAPI schema").containsAll(actualProps);
        }
    }
}
