// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.net.URLDecoder;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class GatewayAuthenticationFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayAuthenticationFilter.class);
    private static final String LOCAL_ORGANIZATION_ID = "urn:organization:local";
    private static final Pattern SAFE_ID = Pattern.compile("[\\p{L}\\p{N}._:@/+\\-]{1,256}");
    private final String gatewayToken;
    private final String identityMode;
    private final List<IdentityAssertionVerifier> verifiers;
    private final IdentityAccessService identityAccess;

    @Autowired
    public GatewayAuthenticationFilter(
        @Value("${ontology.platform.security.gateway-token:}") String gatewayToken,
        @Value("${ontology.platform.security.identity-mode:LOCAL}") String identityMode,
        List<IdentityAssertionVerifier> verifiers,
        IdentityAccessService identityAccess
    ) {
        this.gatewayToken = gatewayToken;
        this.identityMode = identityMode.trim().toUpperCase(Locale.ROOT);
        this.verifiers = List.copyOf(verifiers);
        this.identityAccess = identityAccess;
    }

    /** Compatibility constructor for focused filter tests and non-Spring embedders. */
    public GatewayAuthenticationFilter(String gatewayToken, String identityMode,
        List<IdentityAssertionVerifier> verifiers) {
        this.gatewayToken = gatewayToken;
        this.identityMode = identityMode.trim().toUpperCase(Locale.ROOT);
        this.verifiers = List.copyOf(verifiers);
        this.identityAccess = null;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/api/v1/health")
            || request.getRequestURI().equals("/api/v1/health/live")
            || request.getRequestURI().equals("/api/v1/health/ready")
            // Management traffic is isolated on a dedicated, non-published port.
            || path.equals("/actuator/health")
            || path.equals("/actuator/prometheus")
            || path.equals("/api/v1/auth/status")
            || path.equals("/api/v1/auth/bootstrap")
            || path.equals("/api/v1/auth/login")
            || path.equals("/api/v1/auth/invitations/accept");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        VerifiedIdentity identity = null;
        boolean externallyAssertedIdentity = false;
        if ("OIDC".equals(identityMode)) {
            identity = verifyBearer(request.getHeader("Authorization")).orElse(null);
            if (!valid(identity)) {
                reject(response, "A valid OIDC bearer assertion is required");
                return;
            }
            externallyAssertedIdentity = true;
        } else if ("SESSION".equals(identityMode)) {
            identity = identityAccess == null ? null : identityAccess.authenticateSession(
                sessionCookie(request, identityAccess.sessionCookieName()));
            if (!valid(identity)) {
                reject(response, "A valid platform session is required");
                return;
            }
        } else if ("TRUSTED_GATEWAY".equals(identityMode) || !gatewayToken.isBlank()) {
            if (gatewayToken.isBlank() || !matches(gatewayToken, request.getHeader("X-Platform-Gateway-Token"))) {
                reject(response, "Trusted platform gateway is required");
                return;
            }
            String actorId = request.getHeader("X-Actor-Id");
            String actorName = decode(request.getHeader("X-Actor-Name"), actorId);
            identity = new VerifiedIdentity(trim(actorId), actorName,
                trim(request.getHeader("X-Organization-Id")), trim(request.getHeader("X-Tenant-Id")));
            externallyAssertedIdentity = true;
        }
        if (identity != null && !valid(identity)) {
            reject(response, "Trusted identity claims are invalid");
            return;
        }
        if (externallyAssertedIdentity && identityAccess != null
            && !identityAccess.isRegisteredScope(identity.tenantId(), identity.organizationId())) {
            reject(response, "Trusted identity scope is not registered");
            return;
        }
        if (identityAccess != null) {
            String checkActorId = identity != null ? identity.actorId() : trim(request.getHeader("X-Actor-Id"));
            String checkOrgId = identity != null ? identity.organizationId() : LOCAL_ORGANIZATION_ID;
            if (checkActorId != null && !checkActorId.isBlank()
                && identityAccess.isSuspendedOrInactive(checkActorId, checkOrgId)) {
                reject(response, 403, "Forbidden", "Authenticated account or organization membership is suspended or inactive");
                return;
            }
        }
        try {
            if (identity != null) TrustedIdentityContext.set(identity);
            chain.doFilter(request, response);
        } finally {
            TrustedIdentityContext.clear();
        }
    }

    private static String sessionCookie(HttpServletRequest request, String cookieName) {
        if (request.getCookies() == null) return null;
        for (jakarta.servlet.http.Cookie cookie : request.getCookies())
            if (cookieName.equals(cookie.getName())) return cookie.getValue();
        return null;
    }

    private Optional<VerifiedIdentity> verifyBearer(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) return Optional.empty();
        String token = authorization.substring(7).trim();
        if (token.isBlank()) return Optional.empty();
        for (IdentityAssertionVerifier verifier : verifiers) {
            try {
                Optional<VerifiedIdentity> identity = verifier.verify(token);
                if (identity.isPresent()) return identity;
            } catch (RuntimeException ex) {
                // A verifier outage or malformed assertion is authentication failure, never bypass.
                LOG.debug("Bearer identity verifier {} rejected assertion: {}", verifier.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return Optional.empty();
    }

    private static void reject(HttpServletResponse response, String detail) throws IOException {
        reject(response, 401, "Unauthorized", detail);
    }

    private static void reject(HttpServletResponse response, int status, String title, String detail) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
            "{\"type\":\"about:blank\",\"status\":" + status + ",\"title\":\"" + title + "\",\"detail\":\"" + detail
                + "\",\"timestamp\":\"" + Instant.now() + "\"}"
        );
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    private static String decode(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback == null ? null : fallback.trim();
        try { return URLDecoder.decode(value.trim(), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException ignored) { return null; }
    }

    private static boolean valid(VerifiedIdentity identity) {
        return identity != null && safe(identity.actorId()) && safe(identity.organizationId()) && safe(identity.tenantId())
            && identity.displayName() != null && !identity.displayName().isBlank() && identity.displayName().length() <= 256
            && identity.displayName().chars().noneMatch(Character::isISOControl);
    }

    private static boolean safe(String value) {
        return value != null && SAFE_ID.matcher(value.trim()).matches();
    }

    private static boolean matches(String expected, String supplied) {
        if (supplied == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8));
    }
}
