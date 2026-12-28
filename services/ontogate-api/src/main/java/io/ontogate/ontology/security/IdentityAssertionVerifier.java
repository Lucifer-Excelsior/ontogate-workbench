// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.util.Optional;

/**
 * Deployment extension point for OIDC/JWT validation. Implementations must
 * verify signature, issuer, audience, expiry and replay policy before returning
 * claims. The core deliberately ships without a permissive verifier.
 */
public interface IdentityAssertionVerifier {
    String providerName();
    Optional<VerifiedIdentity> verify(String bearerToken);
}
