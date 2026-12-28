// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

class NimbusOidcIdentityAssertionVerifierTest {
    private static final Instant NOW = Instant.parse("2026-07-29T10:00:00Z");

    @Test void mapsVerifiedClaimsAndRejectsARepeatedJtiNoncePair() {
        JwtDecoder decoder = mock(JwtDecoder.class);
        when(decoder.decode("valid")).thenReturn(assertion(NOW.minusSeconds(5), NOW.minusSeconds(5), NOW.plusSeconds(60)));
        NimbusOidcIdentityAssertionVerifier verifier = verifier(decoder);

        assertThat(verifier.verify("valid")).contains(new VerifiedIdentity(
            "urn:user:signed", "Signed User", "urn:organization:local", "urn:tenant:local"));
        assertThat(verifier.verify("valid")).isEmpty();
    }

    @Test void rejectsMissingTimesAndAssertionsOlderThanTheConfiguredMaximum() {
        JwtDecoder decoder = mock(JwtDecoder.class);
        Jwt missingNotBefore = Jwt.withTokenValue("missing-nbf").header("alg", "RS256")
            .claim("iss", "https://issuer.example").claim("sub", "urn:user:signed").claim("name", "Signed User")
            .claim("tenant_id", "urn:tenant:local").claim("organization_id", "urn:organization:local")
            .claim("jti", "missing-nbf").claim("nonce", "nonce").issuedAt(NOW).expiresAt(NOW.plusSeconds(60)).build();
        when(decoder.decode("missing-nbf")).thenReturn(missingNotBefore);
        when(decoder.decode("old")).thenReturn(assertion(NOW.minusSeconds(400), NOW.minusSeconds(400), NOW.plusSeconds(60)));
        NimbusOidcIdentityAssertionVerifier verifier = verifier(decoder);

        assertThat(verifier.verify("missing-nbf")).isEmpty();
        assertThat(verifier.verify("old")).isEmpty();
    }

    private static NimbusOidcIdentityAssertionVerifier verifier(JwtDecoder decoder) {
        return new NimbusOidcIdentityAssertionVerifier(decoder, "sub", "name", "tenant_id", "organization_id",
            Duration.ofSeconds(5), Duration.ofMinutes(5), 100, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Jwt assertion(Instant issuedAt, Instant notBefore, Instant expiresAt) {
        return Jwt.withTokenValue("valid").header("alg", "RS256")
            .claim("iss", "https://issuer.example").claim("sub", "urn:user:signed").claim("name", "Signed User")
            .claim("tenant_id", "urn:tenant:local").claim("organization_id", "urn:organization:local")
            .claim("jti", "assertion-1").claim("nonce", "nonce-1")
            .issuedAt(issuedAt).notBefore(notBefore).expiresAt(expiresAt).build();
    }
}
