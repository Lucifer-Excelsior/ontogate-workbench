// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
 * Verifies PRACTICE vs STANDARD governance tier behavior: PRACTICE allows solo review sign-off
 * for single-researcher prototyping while STANDARD strictly enforces two-person separation of duties.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PracticeGovernanceTierIntegrationTest {
    private static final String OWNER = "urn:user:practice-tier-owner";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void practiceProjectPermitsSinglePersonReviewApproval() throws Exception {
        String projectId = createProject("Practice Tier Solo Sign-Off", "PRACTICE");
        String revision = applyBaselineChangeSet(projectId);

        String reviewId = json.readTree(mvc.perform(post("/api/v1/projects/{projectId}/reviews", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"" + revision + "\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .at("/id").asText();

        mvc.perform(post("/api/v1/reviews/{reviewId}/decisions", reviewId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"Practice workspace solo sign-off\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("approved"));
    }

    @Test
    void standardProjectStillRejectsSelfApproval() throws Exception {
        String projectId = createProject("Standard Tier SoD Enforcement", "STANDARD");
        String revision = applyBaselineChangeSet(projectId);

        String reviewId = json.readTree(mvc.perform(post("/api/v1/projects/{projectId}/reviews", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"" + revision + "\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .at("/id").asText();

        mvc.perform(post("/api/v1/reviews/{reviewId}/decisions", reviewId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"Attempt self-approval\"}"))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void governanceTierIsSurfacedAndValidated() throws Exception {
        String practiceId = createProject("Tier Exposure Check", "PRACTICE");

        mvc.perform(get("/api/v1/projects/{projectId}/draft", practiceId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.governanceTier").value("PRACTICE"));

        mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Invalid Tier\",\"baseIri\":\"https://example.org/bad-tier#\",\"defaultLanguage\":\"en\",\"governanceTier\":\"LAX\"}"))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void solutionEntrySupportsPracticeTier() throws Exception {
        String slug = "practice-solution-" + UUID.randomUUID().toString().substring(0, 6);
        String solution = mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u7ec3\u4e60\u65b9\u6848","summary":"\u5355\u4eba\u53ef\u8d70\u901a\u5168\u7a0b","businessGoal":"\u9a8c\u8bc1\u7ec3\u4e60\u7b49\u7ea7",
                     "baseIri":"https://example.org/%s#","defaultLanguage":"zh","governanceTier":"PRACTICE",
                     "capabilityQuestions":[{"question":"\u5408\u540c\u5230\u671f\u5982\u4f55\u5904\u7f6e\uff1f","acceptanceCriteria":"\u5355\u4eba\u7b7e\u53d1"}]}
                    """.formatted(slug)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String projectId = json.readTree(solution).at("/solution/ontologyProjectId").asText();

        mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.governanceTier").value("PRACTICE"));
    }

    private String createProject(String name, String tier) throws Exception {
        String slug = name.replaceAll("\\s+", "-").toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 6);
        return json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"%s\",\"baseIri\":\"https://example.org/%s#\",\"defaultLanguage\":\"zh\",\"governanceTier\":\"%s\"}"
                    .formatted(name, slug, tier)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .at("/id").asText();
    }

    private String applyBaselineChangeSet(String projectId) throws Exception {
        String namespace = "https://example.org/" + UUID.randomUUID().toString().substring(0, 8) + "#";
        String revision = json.readTree(mvc.perform(get("/api/v1/projects/{projectId}/draft", projectId)
                .header("X-Actor-Id", OWNER)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();
        String changeSet = """
            {
              "specVersion":"0.1",
              "id":"urn:changeset:practice-%s",
              "projectId":"%s",
              "baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},
              "createdAt":"2026-08-27T08:00:00Z",
              "message":"\u7ec3\u4e60\u7b49\u7ea7\u57fa\u7ebf",
              "operations":[
                {"op":"createEntity","entityType":"Class","iri":"%s"},
                {"op":"createEntity","entityType":"DatatypeProperty","iri":"%s"},
                {"op":"createEntity","entityType":"NamedIndividual","iri":"%s"},
                {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%s","classIri":"%s"}},
                {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%s","property":"%s","value":"PT-001","datatype":"%s"}},
                {"op":"addShape","shape":{"id":"%s","targetClass":"%s","path":"%s","minCount":1,"message":"\u5fc5\u987b\u6709\u7f16\u53f7","language":"zh-CN"}}
              ]
            }
            """.formatted(UUID.randomUUID(), projectId, revision, OWNER,
                namespace + "Contract", namespace + "contractNo", namespace + "contract-001",
                namespace + "contract-001", namespace + "Contract",
                namespace + "contract-001", namespace + "contractNo", XSD_STRING,
                namespace + "ContractShape", namespace + "Contract", namespace + "contractNo");
        return json.readTree(mvc.perform(post("/api/v1/projects/{projectId}/changesets", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(changeSet))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .at("/revision").asText();
    }
}
