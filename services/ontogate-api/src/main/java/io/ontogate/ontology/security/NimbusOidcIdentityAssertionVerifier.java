// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.stereotype.Component;

/**
 * RS256/JWKS verifier for short-lived, single-use infrastructure assertions.
 * It intentionally requires jti and nonce so a captured assertion cannot be replayed.
 */
@Component
@ConditionalOnProperty(name = "ontology.platform.security.oidc.enabled", havingValue = "true")
public class NimbusOidcIdentityAssertionVerifier implements IdentityAssertionVerifier {
    private final JwtDecoder decoder;
    private final String actorClaim;
    private final String displayNameClaim;
    private final String tenantClaim;
    private final String organizationClaim;
    private final Duration clockSkew;
    private final Duration maximumTokenAge;
    private final int maximumReplayEntries;
    private final Clock clock;
    private final ConcurrentHashMap<String, Instant> consumedAssertions = new ConcurrentHashMap<>();

    @Autowired
    public NimbusOidcIdentityAssertionVerifier(
        @Value("${ontology.platform.security.oidc.jwks-uri}") String jwksUri,
        @Value("${ontology.platform.security.oidc.issuer}") String issuer,
        @Value("${ontology.platform.security.oidc.audience}") String audience,
        @Value("${ontology.platform.security.oidc.actor-id-claim:sub}") String actorClaim,
        @Value("${ontology.platform.security.oidc.display-name-claim:name}") String displayNameClaim,
        @Value("${ontology.platform.security.oidc.tenant-id-claim:tenant_id}") String tenantClaim,
        @Value("${ontology.platform.security.oidc.organization-id-claim:organization_id}") String organizationClaim,
        @Value("${ontology.platform.security.oidc.clock-skew-seconds:30}") long clockSkewSeconds,
        @Value("${ontology.platform.security.oidc.maximum-token-age-seconds:300}") long maximumTokenAgeSeconds,
        @Value("${ontology.platform.security.oidc.replay-cache-entries:10000}") int maximumReplayEntries,
        @Value("${ontology.platform.security.oidc.allow-insecure-jwks-uri:false}") boolean allowInsecureJwksUri
    ) {
        this(buildDecoder(jwksUri, issuer, audience, allowInsecureJwksUri), actorClaim, displayNameClaim,
            tenantClaim, organizationClaim, Duration.ofSeconds(clockSkewSeconds),
            Duration.ofSeconds(maximumTokenAgeSeconds), maximumReplayEntries, Clock.systemUTC());
    }

    NimbusOidcIdentityAssertionVerifier(JwtDecoder decoder, String actorClaim, String displayNameClaim,
        String tenantClaim, String organizationClaim, Duration clockSkew, Duration maximumTokenAge,
        int maximumReplayEntries, Clock clock) {
        this.decoder = decoder;
        this.actorClaim = required(actorClaim, "actor claim");
        this.displayNameClaim = required(displayNameClaim, "display-name claim");
        this.tenantClaim = required(tenantClaim, "tenant claim");
        this.organizationClaim = required(organizationClaim, "organization claim");
        if (clockSkew.isNegative() || maximumTokenAge.isNegative() || maximumTokenAge.isZero())
            throw new IllegalStateException("OIDC time boundaries must be positive");
        if (maximumReplayEntries < 100 || maximumReplayEntries > 1_000_000)
            throw new IllegalStateException("OIDC replay cache entries must be between 100 and 1000000");
        this.clockSkew = clockSkew;
        this.maximumTokenAge = maximumTokenAge;
        this.maximumReplayEntries = maximumReplayEntries;
        this.clock = clock;
    }

    @Override public String providerName() { return "NIMBUS_RS256_JWKS"; }

    @Override public Optional<VerifiedIdentity> verify(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) return Optional.empty();
        try {
            Jwt jwt = decoder.decode(bearerToken);
            Instant now = clock.instant();
            Instant issuedAt = jwt.getIssuedAt();
            Instant notBefore = jwt.getClaimAsInstant("nbf");
            Instant expiresAt = jwt.getExpiresAt();
            if (issuedAt == null || notBefore == null || expiresAt == null
                || issuedAt.isAfter(now.plus(clockSkew))
                || issuedAt.isBefore(now.minus(maximumTokenAge).minus(clockSkew))
                || notBefore.isAfter(now.plus(clockSkew))
                || !expiresAt.isAfter(now.minus(clockSkew))) return Optional.empty();
            String jti = requiredClaim(jwt, "jti");
            String nonce = requiredClaim(jwt, "nonce");
            VerifiedIdentity identity = new VerifiedIdentity(requiredClaim(jwt, actorClaim),
                requiredClaim(jwt, displayNameClaim), requiredClaim(jwt, organizationClaim), requiredClaim(jwt, tenantClaim));
            if (!consume(jwt.getIssuer() + "|" + jti + "|" + nonce, expiresAt.plus(clockSkew), now)) return Optional.empty();
            return Optional.of(identity);
        } catch (JwtException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private boolean consume(String key, Instant retainUntil, Instant now) {
        if (consumedAssertions.size() >= maximumReplayEntries) {
            consumedAssertions.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
            if (consumedAssertions.size() >= maximumReplayEntries) return false;
        }
        while (true) {
            Instant existing = consumedAssertions.putIfAbsent(key, retainUntil);
            if (existing == null) return true;
            if (existing.isAfter(now)) return false;
            if (consumedAssertions.replace(key, existing, retainUntil)) return true;
        }
    }

    private static JwtDecoder buildDecoder(String jwksUri, String issuer, String audience, boolean allowInsecure) {
        String uriValue = required(jwksUri, "JWKS URI");
        String issuerValue = required(issuer, "issuer");
        String audienceValue = required(audience, "audience");
        URI uri = URI.create(uriValue);
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !(allowInsecure && "http".equalsIgnoreCase(uri.getScheme())))
            throw new IllegalStateException("OIDC JWKS URI must use HTTPS unless the local insecure-JWKS exception is explicit");
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(uriValue).jwsAlgorithm(SignatureAlgorithm.RS256).build();
        OAuth2TokenValidator<Jwt> audienceValidator = new JwtClaimValidator<>("aud", claim ->
            claim instanceof Collection<?> values ? values.contains(audienceValue) : audienceValue.equals(claim));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer(issuerValue), audienceValidator));
        return decoder;
    }

    private static String requiredClaim(Jwt jwt, String name) {
        Object value = jwt.getClaims().get(name);
        if (value == null || value.toString().isBlank()) throw new IllegalArgumentException("Missing JWT claim " + name);
        return value.toString().trim();
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalStateException("OIDC " + label + " is required");
        return value.trim();
    }
}
