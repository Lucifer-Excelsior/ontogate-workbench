// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.jena.query.QueryFactory;
import org.junit.jupiter.api.Test;

class MaterializationSparqlSafetyTest {
    @Test
    void acceptsReservedWordsInsideIrisWithoutAllowingRemoteGraphAccess() {
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT (COUNT(DISTINCT ?s) AS ?count) WHERE { ?s a <https://example.org/digital-service-operations#Service> } LIMIT 1"
        ))).isTrue();
        assertThat(MaterializationService.containsRemoteService(QueryFactory.create(
            "PREFIX ex: <http://example.org/ns#> SELECT ?s WHERE { ?s a ex:Service }"
        ))).isFalse();
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT ?s WHERE { SERVICE <https://remote.example/sparql> { ?s ?p ?o } }"
        ))).isFalse();
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT ?s FROM <https://remote.example/graph> WHERE { ?s ?p ?o }"
        ))).isFalse();
        // Nested subquery, FILTER EXISTS, BIND EXISTS, and single-line hash-prefixed SERVICE must all be rejected
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT * WHERE { { SELECT * WHERE { SERVICE <http://127.0.0.1:8080/api/v1/health/live> { ?s ?p ?o } } } }"
        ))).isFalse();
        assertThat(MaterializationService.containsRemoteService(QueryFactory.create(
            "PREFIX ex: <http://example.org/ns#> SELECT * WHERE { ?s a ex:A . SERVICE <http://169.254.169.254/> { ?x ?y ?z } }"
        ))).isTrue();
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT ?s WHERE { ?s ?p ?o . FILTER EXISTS { SERVICE <http://127.0.0.1:8080/> { ?x ?y ?z } } }"
        ))).isFalse();
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT ?s WHERE { ?s ?p ?o . BIND(EXISTS { SERVICE <http://127.0.0.1:8080/> { ?x ?y ?z } } AS ?flag) }"
        ))).isFalse();
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT (EXISTS { SERVICE <http://127.0.0.1:8080/> { ?x ?y ?z } } AS ?flag) WHERE { ?s ?p ?o }"
        ))).isFalse();
        assertThat(MaterializationService.isLocalSelect(QueryFactory.create(
            "SELECT ?s WHERE { ?s ?p ?o } GROUP BY ?s HAVING (EXISTS { SERVICE <http://127.0.0.1:8080/> { ?x ?y ?z } })"
        ))).isFalse();
    }
}
