// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.ontogate.ontology.security.Actor;

class ProductionMaterializationScopeTest {
    @Test void restoresThePersistedEnterpriseScopeForScheduledExecution() {
        Actor actor = ProductionMaterializationService.scheduledActor(Map.of(
            "updated_by", "urn:user:operator",
            "tenant_id", "urn:tenant:enterprise",
            "organization_id", "urn:organization:research"
        ));

        assertThat(actor).isEqualTo(new Actor(
            "urn:user:operator", "Materialization scheduler",
            "urn:organization:research", "urn:tenant:enterprise"));
    }
}
