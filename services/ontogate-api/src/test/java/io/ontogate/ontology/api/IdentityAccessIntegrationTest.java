// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.hamcrest.Matchers.containsString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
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

@SpringBootTest(properties = {
    "ontology.platform.security.identity-mode=SESSION",
    "ontology.platform.security.deployment-mode=LOCAL",
    "ontology.platform.dataset-directory=target/test-data/identity-access-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/identity-access-${random.uuid}"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class IdentityAccessIntegrationTest {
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
    void repeatedPasswordFailuresAreThrottledWithoutRevealingAccountExistence() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
        String body="{\"email\":\"unknown-" + tag + "@ontogate.example\",\"password\":\"wrong password value\"}";
        for(int attempt=0;attempt<5;attempt++) mvc.perform(post("/api/v1/auth/login").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/login").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isTooManyRequests());
    }

    @Test
    void repeatedInvitationAcceptFailuresPersistThrottleAndAuditAcrossRollbacks() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
        String badTokenBody = "{\"token\":\"nonexistent-invitation-token-" + tag + "\",\"displayName\":\"Attacker\",\"password\":\"valid length password 123\"}";
        for (int attempt = 0; attempt < 5; attempt++) {
            mvc.perform(post("/api/v1/auth/invitations/accept")
                    .with(r -> { r.setRemoteAddr("198.51.100.77"); return r; })
                    .header("Origin", ORIGIN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badTokenBody))
                .andExpect(status().isNotFound());
        }
        mvc.perform(post("/api/v1/auth/invitations/accept")
                .with(r -> { r.setRemoteAddr("198.51.100.77"); return r; })
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(badTokenBody))
            .andExpect(status().isTooManyRequests());
    }

    @Test
    void bootstrapLoginInvitationRoleAndSessionRevocationFormAClosedLoop() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
        String orgSlug = "ontogate-lab-" + tag;
        String adminEmail = "admin-" + tag + "@ontogate.example";
        String modelerEmail = "modeler-" + tag + "@ontogate.example";
        String viewerEmail = "viewer-" + tag + "@ontogate.example";
        String expiredEmail = "expired-" + tag + "@ontogate.example";

        mvc.perform(get("/api/v1/auth/status"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.bootstrapAvailable").value(true))
            .andExpect(jsonPath("$.identityMode").value("SESSION"));

        var bootstrap = mvc.perform(post("/api/v1/auth/bootstrap").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content("""
            {"organizationName":"Semantic Engineering Lab","organizationSlug":"%s","displayName":"Platform Administrator",
             "email":"%s","password":"correct horse battery staple"}
            """.formatted(orgSlug, adminEmail)))
            .andExpect(status().isOk()).andExpect(cookie().httpOnly("ontogate_session", true))
            .andExpect(jsonPath("$.tenantId", containsString("urn:tenant:"))).andReturn();
        Cookie admin = bootstrap.getResponse().getCookie("ontogate_session");

        mvc.perform(get("/api/v1/auth/me").cookie(admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$.email").value(adminEmail))
            .andExpect(jsonPath("$.organizationRoles[0]").exists());

        var invitationResult = mvc.perform(post("/api/v1/auth/organization/invitations").header("Origin", ORIGIN).cookie(admin)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"email":"%s","displayName":"Ontology Modeler","roles":["MEMBER"]}
                """.formatted(modelerEmail)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.token").isNotEmpty()).andReturn();
        JsonNode invitation = json.readTree(invitationResult.getResponse().getContentAsString());

        mvc.perform(get("/api/v1/auth/organization/invitations").cookie(admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("ACTIVE"))
            .andExpect(jsonPath("$[0].email").value(modelerEmail));

        var accepted = mvc.perform(post("/api/v1/auth/invitations/accept").header("Origin", ORIGIN)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"token":"%s","displayName":"Ontology Modeler","password":"another correct long password"}
                """.formatted(invitation.get("token").asText())))
            .andExpect(status().isOk()).andExpect(cookie().httpOnly("ontogate_session", true)).andReturn();
        Cookie member = accepted.getResponse().getCookie("ontogate_session");

        mvc.perform(get("/api/v1/auth/organization/invitations").cookie(admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("ACCEPTED"));

        var secondInviteRes = mvc.perform(post("/api/v1/auth/organization/invitations").header("Origin", ORIGIN).cookie(admin)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"email":"%s","displayName":"Ontology Modeler Reinvite","roles":["MEMBER"]}
                """.formatted(modelerEmail)))
            .andExpect(status().isCreated()).andReturn();
        JsonNode secondInvite = json.readTree(secondInviteRes.getResponse().getContentAsString());
        String secondInviteId = secondInvite.get("id").asText();
        String secondInviteToken = secondInvite.get("token").asText();
        String wrongPwBody = """
            {"token":"%s","displayName":"Ontology Modeler","password":"wrong password for existing user"}
            """.formatted(secondInviteToken);
        for (int attempt = 0; attempt < 5; attempt++) {
            mvc.perform(post("/api/v1/auth/invitations/accept")
                    .with(r -> { r.setRemoteAddr("198.51.100.88"); return r; })
                    .header("Origin", ORIGIN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(wrongPwBody))
                .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/v1/auth/invitations/accept")
                .with(r -> { r.setRemoteAddr("198.51.100.88"); return r; })
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(wrongPwBody))
            .andExpect(status().isTooManyRequests());
        Integer deniedAudits = jdbc.queryForObject(
            "SELECT COUNT(*) FROM identity_audit_events WHERE event_type='identity.invitation.accept-failed' AND outcome='DENIED' AND subject_id=?",
            Integer.class, secondInviteId
        );
        assertThat(deniedAudits).isEqualTo(5);
        var revocable = mvc.perform(post("/api/v1/auth/organization/invitations").header("Origin", ORIGIN).cookie(admin)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"email":"%s","displayName":"Pending Viewer","roles":["MEMBER"]}
                """.formatted(viewerEmail)))
            .andExpect(status().isCreated()).andReturn();
        String revocableId = json.readTree(revocable.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                "/api/v1/auth/organization/invitations/{invitationId}", revocableId)
                .header("Origin", ORIGIN).cookie(admin))
            .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/auth/organization/invitations").cookie(admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("REVOKED"));
        var expiring = mvc.perform(post("/api/v1/auth/organization/invitations").header("Origin", ORIGIN).cookie(admin)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"email":"%s","displayName":"Expired Invitee","roles":["MEMBER"]}
                """.formatted(expiredEmail)))
            .andExpect(status().isCreated()).andReturn();
        String expiredId = json.readTree(expiring.getResponse().getContentAsString()).get("id").asText();
        jdbc.update("UPDATE identity_invitations SET expires_at=? WHERE id=?", java.time.OffsetDateTime.now().minusMinutes(1), expiredId);
        JsonNode invitationList = json.readTree(mvc.perform(get("/api/v1/auth/organization/invitations").cookie(admin))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(invitationList.valueStream().filter(item -> expiredId.equals(item.get("id").asText()))
            .findFirst().orElseThrow().get("status").asText()).isEqualTo("EXPIRED");

        mvc.perform(get("/api/v1/projects").cookie(member)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/v1/projects").header("X-Actor-Id", "mailto:" + adminEmail))
            .andExpect(status().isUnauthorized());

        mvc.perform(patch("/api/v1/auth/organization/members/{userId}", "mailto:" + modelerEmail).header("Origin", ORIGIN).cookie(admin)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"status":"SUSPENDED","roles":["MEMBER"]}
                """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUSPENDED"));
        mvc.perform(get("/api/v1/auth/me").cookie(member)).andExpect(status().isUnauthorized());
    }
}
