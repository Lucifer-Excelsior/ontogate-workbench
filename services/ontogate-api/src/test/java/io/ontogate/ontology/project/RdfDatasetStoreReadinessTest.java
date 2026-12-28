// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import static org.assertj.core.api.Assertions.assertThatCode;

import java.nio.file.Path;

import org.apache.jena.rdf.model.ModelFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RdfDatasetStoreReadinessTest {
    @TempDir Path datasetDirectory;

    @Test void verifiesTdb2CanBeReadWithoutWritingAProbeGraph() {
        RdfDatasetStore store = new RdfDatasetStore(datasetDirectory.toString());
        try {
            assertThatCode(store::verifyReadable).doesNotThrowAnyException();
            assertThatCode(store::verifyReadable).doesNotThrowAnyException();
        } finally {
            store.close();
        }
    }

    @Test void verifiesRealTdb2ReadWriteTransactionsWithoutPoisoningRevisionStorage() {
        RdfDatasetStore store = new RdfDatasetStore(datasetDirectory.toString());
        try {
            assertThatCode(store::verifyReadWrite).doesNotThrowAnyException();
            assertThatCode(store::verifyReadWrite).doesNotThrowAnyException();
            var ontology = ModelFactory.createDefaultModel();
            ontology.add(
                ontology.createResource("urn:test:subject"),
                ontology.createProperty("urn:test:predicate"),
                ontology.createLiteral("value")
            );
            assertThatCode(() -> store.saveRevision(
                "urn:project:readiness", "sha256:" + "0".repeat(64), ontology, ModelFactory.createDefaultModel()
            )).doesNotThrowAnyException();
        } finally {
            store.close();
        }
    }
}
