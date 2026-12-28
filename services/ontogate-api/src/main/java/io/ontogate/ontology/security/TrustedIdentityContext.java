// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

final class TrustedIdentityContext {
    private static final ThreadLocal<VerifiedIdentity> CURRENT = new ThreadLocal<>();

    private TrustedIdentityContext() {}
    static VerifiedIdentity current() { return CURRENT.get(); }
    static void set(VerifiedIdentity identity) { CURRENT.set(identity); }
    static void clear() { CURRENT.remove(); }
}
