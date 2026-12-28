// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Bi-temporal ABox timeline integration suite: verifies automatic model-diff timeline recording,
 * active facts queries, validAt/asOf time-travel queries, and exclusion of TBox/annotation statements.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ABoxTimelineIntegrationTest {
    private static final String OWNER = "urn:user:abox-timeline-owner";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
    private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private String namespace;
    private String projectId;
    private String currentRevision;

    @Test
    void applyRecordsAssertionFactsWithSourceChangeset() throws Exception {
        setUp();
        applyChangeSet("\u57fa\u7ebf", """
            {"op":"createEntity","entityType":"Class","iri":"%s"},
            {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s"},
            {"op":"createEntity","entityType":"NamedIndividual","iri":"%s"},
            {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}},
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s"}},
            {"op":"setAnnotation","iri":"%s","predicate":"%s","value":"Contract One","language":"en"}
            """.formatted(iri("Contract"), iri("contractNo"), iri("contract-001"),
                iri("contract-001"), iri("Contract"),
                iri("contract-001"), iri("contractNo"), XSD_STRING,
                iri("contract-001"), RDFS_LABEL));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(2))
            .andExpect(jsonPath("$.facts[0].subject").value(iri("contract-001")))
            .andExpect(jsonPath("$.facts[0].predicate").value("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"))
            .andExpect(jsonPath("$.facts[0].objectKind").value("RESOURCE"))
            .andExpect(jsonPath("$.facts[0].objectValue").value(iri("Contract")))
            .andExpect(jsonPath("$.facts[0].recordedAt").isNotEmpty())
            .andExpect(jsonPath("$.facts[0].sourceChangeset").isNotEmpty())
            .andExpect(jsonPath("$.facts[1].predicate").value(iri("contractNo")))
            .andExpect(jsonPath("$.facts[1].objectKind").value("LITERAL"))
            .andExpect(jsonPath("$.facts[1].objectValue").value("HT-001"))
            .andExpect(jsonPath("$.facts[1].validUntil").doesNotExist());
    }

    @Test
    void stateAtTravelsAcrossValueOverride() throws Exception {
        setUp();
        applyChangeSet("\u57fa\u7ebf", baseAssertions("HT-001"));
        String recordedAt1 = firstFactRecordedAt();
        applyChangeSet("\u6539\u503c", """
            {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s"}},
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-002","datatype":"%s"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING,
                iri("contract-001"), iri("contractNo"), XSD_STRING));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(2))
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-002')]").exists())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").doesNotExist());

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("asOf", recordedAt1).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").exists())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-002')]").doesNotExist());

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-002')]").exists())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").doesNotExist());
    }

    @Test
    void removalRetractsCurrentButHistoryRemainsQueryable() throws Exception {
        setUp();
        applyChangeSet("\u57fa\u7ebf", baseAssertions("HT-001"));
        String recordedAt1 = firstFactRecordedAt();
        applyChangeSet("\u64a4\u9500\u7c7b\u578b\u65ad\u8a00", """
            {"op":"removeAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}}
            """.formatted(iri("contract-001"), iri("Contract")));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(1))
            .andExpect(jsonPath("$.facts[0].objectValue").value("HT-001"));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("asOf", recordedAt1).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(2));
    }

    @Test
    void timelineRejectsUnknownProjectAndBadTimestamp() throws Exception {
        setUp();
        applyChangeSet("\u57fa\u7ebf", baseAssertions("HT-001"));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", "urn:project:missing").header("X-Actor-Id", OWNER))
            .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("asOf", "not-a-timestamp").header("X-Actor-Id", OWNER))
            .andExpect(status().isBadRequest());
    }

    @Test
    void backdatedAssertionHonorsDeclaredValidityWindow() throws Exception {
        setUp();
        applyChangeSet("\u56de\u6eaf\u65ad\u8a00", """
            {"op":"createEntity","entityType":"Class","iri":"%s"},
            {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s"},
            {"op":"createEntity","entityType":"NamedIndividual","iri":"%s"},
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-30T00:00:00Z"}}
            """.formatted(iri("Contract"), iri("contractNo"), iri("contract-001"),
                iri("contract-001"), iri("contractNo"), XSD_STRING));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("validAt", "2026-03-01T00:00:00Z").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").exists());

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("validAt", "2025-12-01T00:00:00Z").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").doesNotExist());

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("validAt", "2026-08-01T00:00:00Z").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").doesNotExist());

        mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.length()").value(0));
    }

    @Test
    void openEndedBackdatedAssertionIsCurrentFromDeclaredStart() throws Exception {
        setUp();
        applyChangeSet("\u5f00\u653e\u56de\u6eaf\u65ad\u8a00", """
            {"op":"createEntity","entityType":"Class","iri":"%s"},
            {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s"},
            {"op":"createEntity","entityType":"NamedIndividual","iri":"%s"},
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s","validFrom":"2026-01-01T00:00:00Z"}}
            """.formatted(iri("Contract"), iri("contractNo"), iri("contract-001"),
                iri("contract-001"), iri("contractNo"), XSD_STRING));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").exists())
            .andExpect(jsonPath("$.facts[0].validFrom").value("2026-01-01T00:00:00Z"));

        mvc.perform(get("/api/v1/projects/{projectId}/abox/state-at", projectId)
                .queryParam("validAt", "2025-06-01T00:00:00Z").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.objectValue=='HT-001')]").doesNotExist());
    }

    @Test
    void invalidValidityWindowIsRejected() throws Exception {
        setUp();
        applyChangeSet("\u57fa\u7ebf", baseAssertions("HT-001"));
        // validFrom after validUntil must return 422
        String operations = """
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-002","datatype":"%s","validFrom":"2026-06-01T00:00:00Z","validUntil":"2026-01-01T00:00:00Z"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING).strip();
        String changeSet = """
            {
              "specVersion":"0.1",
              "id":"urn:changeset:timeline-invalid-%s",
              "projectId":"%s",
              "baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},
              "createdAt":"2026-08-24T08:00:00Z",
              "message":"\u975e\u6cd5\u7a97\u53e3",
              "operations":[%s]
            }
            """.formatted(UUID.randomUUID(), projectId, currentRevision, OWNER, operations);
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(changeSet))
            .andExpect(status().isUnprocessableEntity());
    }

    private String firstFactRecordedAt() throws Exception {
        String body = mvc.perform(get("/api/v1/projects/{projectId}/abox/facts", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode facts = json.readTree(body).at("/facts");
        for (JsonNode fact : facts) {
            if ("HT-001".equals(fact.at("/objectValue").asText())) return fact.at("/recordedAt").asText();
        }
        throw new AssertionError("HT-001 fact not recorded");
    }

    private String baseAssertions(String value) {
        return """
            {"op":"createEntity","entityType":"Class","iri":"%s"},
            {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s"},
            {"op":"createEntity","entityType":"NamedIndividual","iri":"%s"},
            {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}},
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"%s","datatype":"%s"}}
            """.formatted(iri("Contract"), iri("contractNo"), iri("contract-001"),
                iri("contract-001"), iri("Contract"),
                iri("contract-001"), iri("contractNo"), value, XSD_STRING);
    }

    private void applyChangeSet(String label, String operations) throws Exception {
        String changeSet = """
            {
              "specVersion":"0.1",
              "id":"urn:changeset:timeline-%s",
              "projectId":"%s",
              "baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},
              "createdAt":"2026-08-24T08:00:00Z",
              "message":"%s",
              "operations":[%s]
            }
            """.formatted(UUID.randomUUID(), projectId, currentRevision, OWNER, label, operations.strip());
        currentRevision = json.readTree(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(changeSet))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .at("/revision").asText();
    }

    private void setUp() throws Exception {
        namespace = "https://example.org/timeline-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u53cc\u65f6\u95f4\u7ebf\u9a8c\u6536\",\"baseIri\":\"%s\",\"defaultLanguage\":\"zh\"}".formatted(namespace)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        projectId = project.at("/id").asText();
        currentRevision = project.at("/revision").asText();
    }

    private String iri(String localName) {
        return namespace + localName;
    }
}
