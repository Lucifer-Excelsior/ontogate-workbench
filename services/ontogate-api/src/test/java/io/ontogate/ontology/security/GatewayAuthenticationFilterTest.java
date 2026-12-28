// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class GatewayAuthenticationFilterTest {
    private static final String TOKEN = "gateway-token-with-at-least-32-characters";

    @Test void trustedGatewayRejectsAClientThatOnlyForgesActorHeaders() throws Exception {
        GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter(TOKEN, "TRUSTED_GATEWAY", List.of());
        MockHttpServletRequest request = request();
        request.addHeader("X-Actor-Id", "urn:user:attacker");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> { throw new AssertionError("must not reach application"); });
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test void trustedGatewayCannotAuthenticateWithAnEmptyConfiguredSecret() throws Exception {
        GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter("", "TRUSTED_GATEWAY", List.of());
        MockHttpServletRequest request = request();
        request.addHeader("X-Platform-Gateway-Token", "");
        request.addHeader("X-Actor-Id", "urn:user:attacker");
        request.addHeader("X-Organization-Id", "urn:organization:local");
        request.addHeader("X-Tenant-Id", "urn:tenant:local");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> { throw new AssertionError("must not reach application"); });
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test void trustedGatewayCarriesTenantClaimsIntoTheActorContext() throws Exception {
        GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter(TOKEN, "TRUSTED_GATEWAY", List.of());
        MockHttpServletRequest request = request();
        request.addHeader("X-Platform-Gateway-Token", TOKEN);
        request.addHeader("X-Actor-Id", "urn:user:alice");
        request.addHeader("X-Actor-Name", "Alice%20Chen");
        request.addHeader("X-Organization-Id", "urn:organization:ontogate");
        request.addHeader("X-Tenant-Id", "urn:tenant:lab");
        AtomicReference<Actor> seen = new AtomicReference<>();
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) ->
            seen.set(new ActorResolver(true).resolve("urn:user:forged", "Forged")));
        assertThat(seen.get()).isEqualTo(new Actor("urn:user:alice", "Alice Chen", "urn:organization:ontogate", "urn:tenant:lab"));
        assertThat(TrustedIdentityContext.current()).isNull();
    }

    @Test void trustedGatewayRejectsMissingTenantOrOrganizationInsteadOfUsingADefaultScope() throws Exception {
        GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter(TOKEN, "TRUSTED_GATEWAY", List.of());
        MockHttpServletRequest request = request();
        request.addHeader("X-Platform-Gateway-Token", TOKEN);
        request.addHeader("X-Actor-Id", "urn:user:alice");
        request.addHeader("X-Actor-Name", "Alice");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> { throw new AssertionError("must not reach application"); });
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("identity claims are invalid");
    }

    @Test void oidcModeUsesOnlyVerifiedClaimsAndFailsClosed() throws Exception {
        IdentityAssertionVerifier verifier = new IdentityAssertionVerifier() {
            public String providerName() { return "TEST"; }
            public Optional<VerifiedIdentity> verify(String token) {
                return "valid".equals(token) ? Optional.of(new VerifiedIdentity("urn:user:oidc", "OIDC User",
                    "urn:organization:ontogate", "urn:tenant:main")) : Optional.empty();
            }
        };
        GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter("", "OIDC", List.of(verifier));
        MockHttpServletRequest request = request();
        request.addHeader("Authorization", "Bearer valid");
        request.addHeader("X-Actor-Id", "urn:user:forged");
        AtomicReference<Actor> seen = new AtomicReference<>();
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) ->
            seen.set(new ActorResolver(true).resolve("urn:user:forged", "Forged")));
        assertThat(seen.get().id()).isEqualTo("urn:user:oidc");
    }

    @Test void trustedGatewayRejectsAWellFormedButUnregisteredScope() throws Exception {
        IdentityAccessService identityAccess = mock(IdentityAccessService.class);
        when(identityAccess.isRegisteredScope("urn:tenant:unknown", "urn:organization:unknown")).thenReturn(false);
        GatewayAuthenticationFilter filter = new GatewayAuthenticationFilter(TOKEN, "TRUSTED_GATEWAY", List.of(), identityAccess);
        MockHttpServletRequest request = request();
        request.addHeader("X-Platform-Gateway-Token", TOKEN);
        request.addHeader("X-Actor-Id", "urn:user:external");
        request.addHeader("X-Actor-Name", "External User");
        request.addHeader("X-Organization-Id", "urn:organization:unknown");
        request.addHeader("X-Tenant-Id", "urn:tenant:unknown");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> {
            throw new AssertionError("request must be rejected");
        });

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("scope is not registered");
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/projects");
        request.setRequestURI("/api/v1/projects");
        return request;
    }
}
