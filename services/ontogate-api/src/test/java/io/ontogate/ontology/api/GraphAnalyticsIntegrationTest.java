// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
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
 * Deterministic TBox graph analytics integration suite: verifies degree centrality,
 * weakly connected components, and Adamic-Adar link suggestions.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GraphAnalyticsIntegrationTest {
    private static final String OWNER = "urn:user:graph-analytics-owner";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void analyticsReportsCentralityCommunitiesAndLinkSuggestions() throws Exception {
        String namespace = "https://example.org/analytics-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Graph Analytics Verification\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\"}".formatted(namespace)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = project.at("/id").asText();
        String revision = project.at("/revision").asText();
        String changeSet = """
            {
              "specVersion":"0.1",
              "id":"urn:changeset:analytics-%s",
              "projectId":"%s",
              "baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},
              "createdAt":"2026-08-26T08:00:00Z",
              "message":"Graph analytics baseline",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"ObjectProperty","iri":"%s"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyDomain","property":"%s","domain":"%s"}},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyRange","property":"%s","range":"%s"}},
                {"op":"createEntity","entityType":"ObjectProperty","iri":"%s"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyDomain","property":"%s","domain":"%s"}},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyRange","property":"%s","range":"%s"}},
                {"op":"createEntity","entityType":"ObjectProperty","iri":"%s"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyDomain","property":"%s","domain":"%s"}},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyRange","property":"%s","range":"%s"}},
                {"op":"createEntity","entityType":"ObjectProperty","iri":"%s"},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyDomain","property":"%s","domain":"%s"}},
                {"op":"addAxiom","axiom":{"type":"ObjectPropertyRange","property":"%s","range":"%s"}},
                {"op":"setAnnotation","iri":"%s","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Contract Entity","language":"en"}
              ]
            }
            """.formatted(UUID.randomUUID(), projectId, revision, OWNER,
                namespace + "Organization", namespace + "Person", namespace + "Contract",
                namespace + "Invoice", namespace + "Project",
                namespace + "employs", namespace + "employs", namespace + "Organization", namespace + "employs", namespace + "Person",
                namespace + "signs", namespace + "signs", namespace + "Person", namespace + "signs", namespace + "Contract",
                namespace + "issuedBy", namespace + "issuedBy", namespace + "Contract", namespace + "issuedBy", namespace + "Organization",
                namespace + "references", namespace + "references", namespace + "Invoice", namespace + "references", namespace + "Contract",
                namespace + "Contract");
        mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(changeSet))
            .andExpect(status().isCreated());

        String body = mvc.perform(get("/api/v1/projects/{projectId}/graph-analytics", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodeCount").value(5))
            .andExpect(jsonPath("$.edgeCount").value(4))
            .andExpect(jsonPath("$.communities.length()").value(2))
            .andExpect(jsonPath("$.communities[0].size").value(4))
            .andExpect(jsonPath("$.communities[1].size").value(1))
            .andExpect(jsonPath("$.communities[1].members[0]").value(namespace + "Project"))
            .andReturn().getResponse().getContentAsString();
        JsonNode view = json.readTree(body);

        JsonNode top = view.at("/centrality/0");
        assertThat(top.at("/iri").asText()).isEqualTo(namespace + "Contract");
        assertThat(top.at("/label").asText()).isEqualTo("Contract Entity");
        assertThat(top.at("/degree").asInt()).isEqualTo(3);
        assertThat(top.at("/normalizedCentrality").asDouble()).isCloseTo(3.0 / 4.0, within(1e-9));
        assertThat(view.at("/centrality").size()).isEqualTo(5);
        assertThat(view.at("/centrality/4/degree").asInt()).isZero();

        JsonNode suggestion = view.at("/linkSuggestions/0");
        assertThat(suggestion.at("/fromIri").asText()).isEqualTo(namespace + "Invoice");
        assertThat(suggestion.at("/toIri").asText()).isEqualTo(namespace + "Organization");
        assertThat(suggestion.at("/sharedNeighbors").asInt()).isEqualTo(1);
        assertThat(suggestion.at("/score").asDouble()).isCloseTo(1.0 / Math.log(4.0), within(1e-9));
    }

    @Test
    void analyticsRejectsUnknownProject() throws Exception {
        mvc.perform(get("/api/v1/projects/{projectId}/graph-analytics", "urn:project:missing")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isNotFound());
    }

    @Test
    void emptyOntologyYieldsEmptyAnalytics() throws Exception {
        String namespace = "https://example.org/analytics-empty-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Empty Graph Analytics\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\"}".formatted(namespace)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/v1/projects/{projectId}/graph-analytics", project.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodeCount").value(0))
            .andExpect(jsonPath("$.edgeCount").value(0))
            .andExpect(jsonPath("$.centrality.length()").value(0))
            .andExpect(jsonPath("$.communities.length()").value(0))
            .andExpect(jsonPath("$.linkSuggestions.length()").value(0));
    }
}
