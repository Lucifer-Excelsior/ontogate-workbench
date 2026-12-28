// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ActorResolverTest {
    @Test void rejectsMalformedIdentityHeaders() {
        ActorResolver resolver = new ActorResolver(true);
        assertThatThrownBy(() -> resolver.resolve("actor with spaces", "Actor"))
            .isInstanceOf(AccessDeniedException.class).hasMessageContaining("actor id");
        assertThatThrownBy(() -> resolver.resolve("urn:user:valid", "%ZZ"))
            .isInstanceOf(AccessDeniedException.class).hasMessageContaining("actor name");
    }
}
