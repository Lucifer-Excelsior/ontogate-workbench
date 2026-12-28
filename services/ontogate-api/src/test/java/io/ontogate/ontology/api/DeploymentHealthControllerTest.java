// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class DeploymentHealthControllerTest {
    @Test void reportsReadyOnlyWhenEveryCriticalComponentIsUp() {
        DeploymentReadinessService readiness = mock(DeploymentReadinessService.class);
        var component = new DeploymentReadinessService.ComponentHealth("UP", true, "available", Map.of());
        when(readiness.check()).thenReturn(new DeploymentReadinessService.ReadinessReport(
            "READY", Map.of("postgresql", component, "tdb2", component, "releaseStorage", component)
        ));

        var response = new DeploymentHealthController(readiness).ready();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().status()).isEqualTo("READY");
        assertThat(response.getBody().components()).containsKeys("postgresql", "tdb2", "releaseStorage");
    }

    @Test void returnsServiceUnavailableWithStructuredComponentEvidence() {
        DeploymentReadinessService readiness = mock(DeploymentReadinessService.class);
        var down = new DeploymentReadinessService.ComponentHealth("DOWN", true, "probe failed", Map.of());
        when(readiness.check()).thenReturn(new DeploymentReadinessService.ReadinessReport(
            "NOT_READY", Map.of("postgresql", down)
        ));

        var response = new DeploymentHealthController(readiness).ready();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().status()).isEqualTo("NOT_READY");
        assertThat(response.getBody().components().get("postgresql").status()).isEqualTo("DOWN");
    }
}
