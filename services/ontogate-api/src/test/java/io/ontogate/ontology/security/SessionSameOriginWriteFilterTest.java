// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SessionSameOriginWriteFilterTest {
    private final SessionSameOriginWriteFilter filter = new SessionSameOriginWriteFilter(
        "SESSION", "https://studio.example.cn,http://localhost:3100");

    @Test void allowsConfiguredOriginsForPublicAuthenticationWrites() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/v1/auth/login");
        request.addHeader("Origin", "https://studio.example.cn");
        request.addHeader("Sec-Fetch-Site", "same-origin");
        AtomicBoolean reached = new AtomicBoolean();
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> reached.set(true));
        assertThat(reached).isTrue();
    }

    @Test void rejectsCrossSiteAndMissingOriginWritesIncludingBootstrapAndInvitations() throws Exception {
        for (String path : new String[] { "/api/v1/auth/bootstrap", "/api/v1/auth/invitations/accept" }) {
            MockHttpServletRequest missing = request("POST", path);
            MockHttpServletResponse missingResponse = new MockHttpServletResponse();
            filter.doFilter(missing, missingResponse, (req, res) -> { throw new AssertionError("must not reach application"); });
            assertThat(missingResponse.getStatus()).isEqualTo(403);

            MockHttpServletRequest crossSite = request("POST", path);
            crossSite.addHeader("Origin", "https://attacker.example");
            crossSite.addHeader("Sec-Fetch-Site", "cross-site");
            MockHttpServletResponse crossSiteResponse = new MockHttpServletResponse();
            filter.doFilter(crossSite, crossSiteResponse, (req, res) -> { throw new AssertionError("must not reach application"); });
            assertThat(crossSiteResponse.getStatus()).isEqualTo(403);
        }
    }

    @Test void doesNotRequireAnOriginForSafeReadsOrNonSessionModes() throws Exception {
        AtomicBoolean safeReached = new AtomicBoolean();
        filter.doFilter(request("GET", "/api/v1/auth/status"), new MockHttpServletResponse(), (req, res) -> safeReached.set(true));
        assertThat(safeReached).isTrue();
        AtomicBoolean localReached = new AtomicBoolean();
        new SessionSameOriginWriteFilter("LOCAL", "").doFilter(request("POST", "/api/v1/projects"),
            new MockHttpServletResponse(), (req, res) -> localReached.set(true));
        assertThat(localReached).isTrue();
    }

    @Test void rejectsSpoofedHostOrForwardedOriginAndDisallowsRequestOriginFallbackInProduction() throws Exception {
        SessionSameOriginWriteFilter localFilter = new SessionSameOriginWriteFilter(
            "LOCAL", "http://localhost:3100,http://127.0.0.1:3100", IdentityAccessService.SESSION_COOKIE, "LOCAL");

        MockHttpServletRequest spoofed = new MockHttpServletRequest("POST", "/api/v1/projects");
        spoofed.setRequestURI("/api/v1/projects");
        spoofed.setScheme("http");
        spoofed.setServerName("evil.example");
        spoofed.setServerPort(80);
        spoofed.addHeader("Origin", "http://evil.example");
        MockHttpServletResponse spoofedResponse = new MockHttpServletResponse();
        localFilter.doFilter(spoofed, spoofedResponse, (req, res) -> { throw new AssertionError("spoofed Host/Origin must be rejected"); });
        assertThat(spoofedResponse.getStatus()).isEqualTo(403);

        MockHttpServletRequest spoofedReferer = new MockHttpServletRequest("POST", "/api/v1/projects");
        spoofedReferer.setRequestURI("/api/v1/projects");
        spoofedReferer.setScheme("http");
        spoofedReferer.setServerName("evil.example");
        spoofedReferer.setServerPort(80);
        spoofedReferer.addHeader("Referer", "http://evil.example/attack");
        MockHttpServletResponse spoofedRefResponse = new MockHttpServletResponse();
        localFilter.doFilter(spoofedReferer, spoofedRefResponse, (req, res) -> { throw new AssertionError("spoofed Referer must be rejected"); });
        assertThat(spoofedRefResponse.getStatus()).isEqualTo(403);

        // In PRODUCTION mode, even loopback requestOrigin is never trusted unless explicitly listed in allowedOrigins
        SessionSameOriginWriteFilter prodFilter = new SessionSameOriginWriteFilter(
            "SESSION", "https://studio.example.cn", IdentityAccessService.SESSION_COOKIE, "PRODUCTION");
        MockHttpServletRequest prodLoopback = request("POST", "/api/v1/projects");
        prodLoopback.addHeader("Origin", "http://localhost:8080");
        MockHttpServletResponse prodResponse = new MockHttpServletResponse();
        prodFilter.doFilter(prodLoopback, prodResponse, (req, res) -> { throw new AssertionError("PRODUCTION must only trust allowedOrigins"); });
        assertThat(prodResponse.getStatus()).isEqualTo(403);
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRequestURI(path);
        request.setScheme("http");
        request.setServerName("localhost");
        request.setServerPort(8080);
        return request;
    }
}
