// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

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
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ChangeSetConflictPreflightIntegrationTest {
    private static final String OWNER = "urn:user:conflict-preflight-owner";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private String namespace;
    private String projectId;
    private String baseRevision;

    @Test
    void valueConflictFlagsDivergentDataPropertyAssertion() throws Exception {
        setUpProject(true);

        preflight("""
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-002","datatype":"%s"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.conflicts.length()").value(1))
            .andExpect(jsonPath("$.conflicts[0].type").value("VALUE"))
            .andExpect(jsonPath("$.conflicts[0].severity").value("WARNING"))
            .andExpect(jsonPath("$.conflicts[0].subject").value(iri("contract-001")))
            .andExpect(jsonPath("$.conflicts[0].existingValue").value("HT-001"))
            .andExpect(jsonPath("$.conflicts[0].incomingValue").value("HT-002"))
            .andExpect(jsonPath("$.conflicts[0].resolution").value("CONFIRM_MULTI_VALUE"));
    }

    @Test
    void valueOverrideWithinSameChangeSetIsNotAConflict() throws Exception {
        setUpProject(true);

        preflight("""
            {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s"}},
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-002","datatype":"%s"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING,
                iri("contract-001"), iri("contractNo"), XSD_STRING))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflicts.length()").value(0));
    }

    @Test
    void reassertingTheSameValueIsNotAConflict() throws Exception {
        setUpProject(true);

        preflight("""
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflicts.length()").value(0));
    }

    @Test
    void typeConflictFlagsDisjointClassAssertion() throws Exception {
        setUpProject(true);

        preflight("""
            {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}}
            """.formatted(iri("contract-001"), iri("Party")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflicts.length()").value(1))
            .andExpect(jsonPath("$.conflicts[0].type").value("TYPE"))
            .andExpect(jsonPath("$.conflicts[0].severity").value("ERROR"))
            .andExpect(jsonPath("$.conflicts[0].subject").value(iri("contract-001")))
            .andExpect(jsonPath("$.conflicts[0].existingValue").value(iri("Contract")))
            .andExpect(jsonPath("$.conflicts[0].incomingValue").value(iri("Party")))
            .andExpect(jsonPath("$.conflicts[0].resolution").value("CHOOSE_PRIMARY_TYPE"));
    }

    @Test
    void multiClassificationWithoutDisjointnessIsNotAConflict() throws Exception {
        setUpProject(false);

        preflight("""
            {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}}
            """.formatted(iri("contract-001"), iri("ArchivedRecord")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conflicts.length()").value(0));
    }

    @Test
    void temporalConflictFlagsOverlappingBackdatedValues() throws Exception {
        setUpProject(true);

        String body = preflight("""
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-002","datatype":"%s","validFrom":"2026-01-01T00:00:00Z"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        JsonNode temporal = findByType(body, "TEMPORAL");
        org.assertj.core.api.Assertions.assertThat(temporal).isNotNull();
        org.assertj.core.api.Assertions.assertThat(temporal.at("/severity").asText()).isEqualTo("WARNING");
        org.assertj.core.api.Assertions.assertThat(temporal.at("/existingValue").asText()).isEqualTo("HT-001");
        org.assertj.core.api.Assertions.assertThat(temporal.at("/incomingValue").asText()).isEqualTo("HT-002");
        org.assertj.core.api.Assertions.assertThat(temporal.at("/resolution").asText()).isEqualTo("SEPARATE_VALIDITY_PERIODS");
    }

    @Test
    void closedWindowBeforeCurrentFactAndSameValueDoNotConflictTemporally() throws Exception {
        setUpProject(true);

        String closed = preflight("""
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-002","datatype":"%s","validFrom":"2025-01-01T00:00:00Z","validUntil":"2025-12-31T00:00:00Z"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(findByType(closed, "TEMPORAL")).isNull();

        String sameValue = preflight("""
            {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s","validFrom":"2025-01-01T00:00:00Z","validUntil":"2025-12-31T00:00:00Z"}}
            """.formatted(iri("contract-001"), iri("contractNo"), XSD_STRING))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(findByType(sameValue, "TEMPORAL")).isNull();
        org.assertj.core.api.Assertions.assertThat(findByType(sameValue, "VALUE")).isNull();
    }

    private JsonNode findByType(String body, String conflictType) throws Exception {
        for (JsonNode conflict : json.readTree(body).at("/conflicts")) {
            if (conflictType.equals(conflict.at("/type").asText())) return conflict;
        }
        return null;
    }

    private String iri(String localName) {
        return namespace + localName;
    }

    private org.springframework.test.web.servlet.ResultActions preflight(String operationsJson) throws Exception {
        return mvc.perform(post("/api/v1/projects/{projectId}/changesets/preflight", projectId)
            .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
            .content("{\"baseRevision\":\"%s\",\"operations\":[%s]}".formatted(baseRevision, operationsJson.strip())));
    }

    /** Creates Party disjoint with Contract when withDisjointness=true, or non-disjoint ArchivedRecord otherwise. */
    private void setUpProject(boolean withDisjointness) throws Exception {
        String suffix = "conflict-" + UUID.randomUUID().toString().substring(0, 6);
        namespace = "https://example.org/" + suffix + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\u51b2\u7a81\u9884\u68c0\u9a8c\u6536\",\"baseIri\":\"%s\",\"defaultLanguage\":\"zh\"}".formatted(namespace)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        projectId = project.at("/id").asText();
        baseRevision = project.at("/revision").asText();

        String extra = withDisjointness
            ? "{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%s\"},{\"op\":\"addAxiom\",\"axiom\":{\"type\":\"DisjointClasses\",\"classIri\":\"%s\",\"disjointClass\":\"%s\"}}"
                .formatted(iri("Party"), iri("Contract"), iri("Party"))
            : "{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%s\"}".formatted(iri("ArchivedRecord"));
        String changeSet = """
            {
              "specVersion":"0.1",
              "id":"urn:changeset:conflict-base-%s",
              "projectId":"%s",
              "baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},
              "createdAt":"2026-08-24T08:00:00Z",
              "message":"\u51b2\u7a81\u68c0\u6d4b\u57fa\u7ebf",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%s"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"HT-001","datatype":"%s"}},
                {"op":"addShape","shape":{"id":"%s","targetClass":"%s","path":"%s","minCount":1,"message":"\u5408\u540c\u5fc5\u987b\u6709\u7f16\u53f7","language":"zh-CN"}},
                %s
              ]
            }
            """.formatted(UUID.randomUUID(), projectId, baseRevision, OWNER,
                iri("Contract"), iri("contractNo"), iri("contract-001"),
                iri("contract-001"), iri("Contract"),
                iri("contract-001"), iri("contractNo"), XSD_STRING,
                iri("ContractShape"), iri("Contract"), iri("contractNo"),
                extra);
        baseRevision = json.readTree(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(changeSet))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .at("/revision").asText();
    }
}
