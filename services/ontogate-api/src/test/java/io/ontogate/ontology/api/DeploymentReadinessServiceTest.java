// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import io.ontogate.ontology.project.RdfDatasetStore;

class DeploymentReadinessServiceTest {
    @TempDir Path releaseRoot;

    @Test void checksPostgresqlTdb2AndWritableReleaseStorage() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdfDatasetStore rdfDataset = mock(RdfDatasetStore.class);
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);

        var report = new DeploymentReadinessService(jdbc, rdfDataset, releaseRoot.toString(), 0).check();

        assertThat(report.status()).isEqualTo("READY");
        assertThat(report.components()).allSatisfy((name, component) -> assertThat(component.status()).isEqualTo("UP"));
        assertThat(report.components().get("releaseStorage").metrics().get("usableBytes")).isPositive();
        verify(rdfDataset).verifyReadable();
    }

    @Test void evaluatesEveryComponentAndFailsClosedWhenDependenciesAreDown() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdfDatasetStore rdfDataset = mock(RdfDatasetStore.class);
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenThrow(new IllegalStateException("database unavailable"));
        doThrow(new IllegalStateException("dataset unavailable")).when(rdfDataset).verifyReadable();

        var report = new DeploymentReadinessService(jdbc, rdfDataset, releaseRoot.toString(), Long.MAX_VALUE).check();

        assertThat(report.status()).isEqualTo("NOT_READY");
        assertThat(report.components().get("postgresql").status()).isEqualTo("DOWN");
        assertThat(report.components().get("tdb2").status()).isEqualTo("DOWN");
        assertThat(report.components().get("releaseStorage").status()).isEqualTo("DOWN");
        assertThat(report.components().get("releaseStorage").metrics())
            .containsEntry("minimumRequiredBytes", Long.MAX_VALUE);
    }
}
