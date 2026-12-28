// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Locale;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Verifies OntoGate's multi-user production threat model under authenticated SESSION identity mode
 * and STANDARD two-person governance tier:
 * 1. Unauthenticated requests carrying forged X-Actor-Id headers are rejected with HTTP 401.
 * 2. Mutating requests without a valid same-origin Origin header are rejected by CSRF protection (HTTP 403).
 * 3. In STANDARD tier, an authenticated author cannot self-approve their own review (HTTP 422),
 *    even if they attempt to forge X-Actor-Id alongside their session cookie.
 * 4. A distinct invited and authenticated REVIEWER/PUBLISHER completes approval and release cleanly.
 */
@SpringBootTest(properties = {
    "ontology.platform.security.identity-mode=SESSION",
    "ontology.platform.security.deployment-mode=LOCAL",
    "ontology.platform.default-governance-tier=STANDARD",
    "ontology.platform.dataset-directory=target/test-data/session-threat-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/session-threat-${random.uuid}"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SessionGovernanceThreatModelIntegrationTest {
    private static final String ORIGIN = "http://localhost:3100";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetIdentityBootstrapBefore() {
        jdbc.update("UPDATE identity_platform_state SET bootstrapped = FALSE, bootstrapped_at = NULL WHERE singleton_id = 1");
        jdbc.update("DELETE FROM identity_login_throttles");
    }

    @AfterEach
    void resetIdentityBootstrapAfter() {
        jdbc.update("UPDATE identity_platform_state SET bootstrapped = FALSE, bootstrapped_at = NULL WHERE singleton_id = 1");
        jdbc.update("DELETE FROM identity_login_throttles");
    }

    @Test
    void enforcesAuthenticatedSessionIdentityCsrfAndTwoPersonStandardSeparationOfDuties() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
        String orgSlug = "threat-eval-" + tag;
        String authorEmail = "author-" + tag + "@ontogate.example";
        String reviewerEmail = "reviewer-" + tag + "@ontogate.example";
        String authorActorId = "mailto:" + authorEmail;
        String reviewerActorId = "mailto:" + reviewerEmail;

        // 1. Bootstrap organization + authenticated Author session
        var bootstrap = mvc.perform(post("/api/v1/auth/bootstrap")
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"organizationName":"OntoGate Threat Eval Lab","organizationSlug":"%s","displayName":"Lead Modeler",
                     "email":"%s","password":"correct horse battery staple"}
                    """.formatted(orgSlug, authorEmail)))
            .andExpect(status().isOk())
            .andReturn();
        Cookie authorCookie = bootstrap.getResponse().getCookie("ontogate_session");

        // 2. Invite & authenticate a distinct Reviewer/Publisher
        JsonNode invite = json.readTree(mvc.perform(post("/api/v1/auth/organization/invitations")
                .header("Origin", ORIGIN).cookie(authorCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"email":"%s","displayName":"Independent Reviewer","roles":["MEMBER"]}
                    """.formatted(reviewerEmail)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        Cookie reviewerCookie = mvc.perform(post("/api/v1/auth/invitations/accept")
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"token":"%s","displayName":"Independent Reviewer","password":"distinct strong reviewer passphrase"}
                    """.formatted(invite.at("/token").asText())))
            .andExpect(status().isOk()).andReturn().getResponse().getCookie("ontogate_session");

        // 3. Unauthenticated forged X-Actor-Id header MUST be rejected (HTTP 401)
        mvc.perform(get("/api/v1/projects")
                .header("X-Actor-Id", authorActorId))
            .andExpect(status().isUnauthorized());

        // 4. Cross-origin / missing-origin mutating request in SESSION mode MUST be rejected (HTTP 403)
        String ns = "https://example.org/standard-threat-" + tag + "#";
        mvc.perform(post("/api/v1/projects")
                .cookie(authorCookie)
                .header("Origin", "https://evil.example")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Blocked Cross Origin\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\"}".formatted(ns)))
            .andExpect(status().isForbidden());

        // 5. Authenticated Author creates a STANDARD-tier project (server default) & commits a ChangeSet
        JsonNode project = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("Origin", ORIGIN).cookie(authorCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Standard Governed Ontology\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"STANDARD\"}".formatted(ns)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // Grant distinct reviewer REVIEWER + PUBLISHER roles on the project
        mvc.perform(post("/api/v1/projects/{id}/members", pid)
                .header("Origin", ORIGIN).cookie(authorCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"actorId":"%s","displayName":"Independent Reviewer","roles":["REVIEWER","PUBLISHER"]}
                    """.formatted(reviewerActorId)))
            .andExpect(status().isCreated());

        // Commit a valid OWL 2 EL ChangeSet as Author
        String cs = """
            {
              "specVersion":"0.1","id":"urn:changeset:std-%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2026-12-09T00:00:00Z","message":"Governed class",
              "operations":[{"op":"createEntity","entityType":"Class","iri":"%sGovernedConcept"}]
            }
            """.formatted(UUID.randomUUID(), pid, rev0, authorActorId, ns);
        String rev1 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("Origin", ORIGIN).cookie(authorCookie)
                .contentType(MediaType.APPLICATION_JSON).content(cs))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Submit review as Author
        String reviewId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("Origin", ORIGIN).cookie(authorCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":\"%s\"}".formatted(rev1)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();

        // 6. Author self-approval MUST be blocked (HTTP 422), EVEN when attempting to spoof X-Actor-Id header!
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("Origin", ORIGIN).cookie(authorCookie)
                .header("X-Actor-Id", reviewerActorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"Attempted self-approval with spoofed header\"}"))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail", containsString("cannot approve or reject their own review")));

        // 7. Distinct authenticated Reviewer approves the review (HTTP 200) and publishes Release (HTTP 201)
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("Origin", ORIGIN).cookie(reviewerCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"reason\":\"Independent peer review passed\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("approved"));

        mvc.perform(post("/api/v1/projects/{id}/releases", pid)
                .header("Origin", ORIGIN).cookie(reviewerCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"1.0.0\",\"reviewId\":\"%s\"}".formatted(reviewId)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.version").value("1.0.0"));
    }
}
