// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Browser CSRF boundary for state-changing requests across SESSION and browser-initiated deployments. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class SessionSameOriginWriteFilter extends OncePerRequestFilter {
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    private final boolean sessionMode;
    private final boolean productionMode;
    private final String sessionCookieName;
    private final Set<String> allowedOrigins;

    @org.springframework.beans.factory.annotation.Autowired
    public SessionSameOriginWriteFilter(
        @Value("${ontology.platform.security.identity-mode:LOCAL}") String identityMode,
        @Value("${ontology.platform.security.allowed-origins:http://localhost:3100,http://127.0.0.1:3100}") String allowedOrigins,
        @Value("${ontology.platform.security.session-cookie-name:ontogate_session}") String sessionCookieName,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode
    ) {
        this.sessionMode = "SESSION".equals(identityMode.trim().toUpperCase(Locale.ROOT));
        this.productionMode = "PRODUCTION".equals(deploymentMode == null ? "" : deploymentMode.trim().toUpperCase(Locale.ROOT));
        this.sessionCookieName = sessionCookieName == null || sessionCookieName.isBlank()
            ? IdentityAccessService.SESSION_COOKIE : sessionCookieName.trim();
        this.allowedOrigins = Arrays.stream(allowedOrigins.split(","))
            .map(String::trim).filter(value -> !value.isBlank()).map(SessionSameOriginWriteFilter::normalizedOrigin)
            .filter(java.util.Objects::nonNull)
            .collect(Collectors.toUnmodifiableSet());
    }

    public SessionSameOriginWriteFilter(String identityMode, String allowedOrigins, String sessionCookieName) {
        this(identityMode, allowedOrigins, sessionCookieName, "LOCAL");
    }

    public SessionSameOriginWriteFilter(String identityMode, String allowedOrigins) {
        this(identityMode, allowedOrigins, IdentityAccessService.SESSION_COOKIE, "LOCAL");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if (fetchSite != null && "cross-site".equalsIgnoreCase(fetchSite.trim())) {
            reject(response, "Cross-site session write requests are not allowed");
            return;
        }
        String rawOrigin = request.getHeader("Origin");
        String rawReferer = request.getHeader("Referer");
        if (rawOrigin == null && rawReferer != null) {
            String refererOrigin = normalizedRefererOrigin(rawReferer);
            if (!isTrustedOrigin(refererOrigin, request)) {
                reject(response, "Cross-origin Referer is not allowed for write requests");
                return;
            }
        }
        boolean requireOrigin = sessionMode || rawOrigin != null || fetchSite != null || hasSessionCookie(request);
        if (requireOrigin) {
            String supplied = normalizedOrigin(rawOrigin);
            if (!isTrustedOrigin(supplied, request)) {
                reject(response, "A trusted same-origin request is required for session writes");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private boolean hasSessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return false;
        for (Cookie cookie : cookies) {
            if (sessionCookieName.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private boolean isTrustedOrigin(String candidateOrigin, HttpServletRequest request) {
        if (candidateOrigin == null) return false;
        if (allowedOrigins.contains(candidateOrigin)) return true;
        if (productionMode) return false;
        if (!isLoopbackServerName(request.getServerName())) return false;
        return candidateOrigin.equals(requestOrigin(request));
    }

    private static boolean isLoopbackServerName(String serverName) {
        if (serverName == null) return false;
        String host = serverName.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(host)
            || "127.0.0.1".equals(host)
            || "::1".equals(host)
            || "[::1]".equals(host)
            || "0:0:0:0:0:0:0:1".equals(host);
    }

    private static String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme().toLowerCase(Locale.ROOT);
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        return scheme + "://" + request.getServerName().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
    }

    private static String normalizedOrigin(String value) {
        if (value == null || value.isBlank() || "null".equalsIgnoreCase(value.trim())) return null;
        try {
            URI uri = URI.create(value.trim());
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) return null;
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = port == -1 || ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
            return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String normalizedRefererOrigin(String value) {
        if (value == null || value.isBlank() || "null".equalsIgnoreCase(value.trim())) return null;
        try {
            URI uri = URI.create(value.trim());
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null) return null;
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = port == -1 || ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
            return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static void reject(HttpServletResponse response, String detail) throws IOException {
        response.setStatus(403);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
            "{\"type\":\"about:blank\",\"status\":403,\"title\":\"Forbidden\",\"detail\":\"" + detail
                + "\",\"timestamp\":\"" + Instant.now() + "\"}"
        );
    }
}
