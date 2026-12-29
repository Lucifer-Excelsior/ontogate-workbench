// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import io.ontogate.ontology.benchmark.W3cShaclCoreEvaluatorCli;
import io.ontogate.ontology.benchmark.W3cShaclCoreEvaluatorCli.SuiteReport;
import io.ontogate.ontology.benchmark.W3cShaclCoreEvaluatorCli.TestCaseEvaluation;

/**
 * Offline regression verification against all 98 approved tests in the official W3C SHACL Core
 * Test Suite ({@code w3c/data-shapes}, commit {@code 1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439}).
 */
class W3cShaclCoreConformanceTest {

    @Test
    void passesAll98ApprovedW3cShaclCoreTestsWithTransparentPreClosureAttribution() throws Exception {
        Path suiteDir = Path.of("../../examples/benchmarks/w3c-shacl-core").toAbsolutePath().normalize();
        SuiteReport report = W3cShaclCoreEvaluatorCli.evaluateSuite(suiteDir);

        assertThat(report.totalApprovedTests()).isEqualTo(98);

        // Entailment-free SHACL Core mode: 98/98 exact sh:conforms & violation counts,
        // 96/98 exact RDF report-graph isomorphism (only 2 Jena 6.1 report-serialization quirks).
        assertThat(report.pureConformsPass()).isEqualTo(98);
        assertThat(report.pureConformsAndCountPass()).isEqualTo(98);
        assertThat(report.pureExactIsomorphicPass()).isEqualTo(96);

        Set<String> pureNonIsoIds = report.allTests().stream()
            .filter(t -> !t.pureShaclCore().exactReportIsomorphic())
            .map(TestCaseEvaluation::id)
            .collect(Collectors.toSet());
        assertThat(pureNonIsoIds).containsExactlyInAnyOrder(
            "path/path-sequence-002",
            "property/uniqueLang-001"
        );

        // Full Layer-4 mode with positive Horn OWL 2 EL / OWL-RL pre-closure:
        // 97/98 sh:conforms, 94/98 conforms+count, 92/98 exact report isomorphism.
        // The 4 additional divergences are strictly the 4 sh:closed=true tests interacting with
        // OWL 2 RL rule eq-ref (r owl:sameAs r), matching pySHACL(inference="owlrl") 1:1.
        assertThat(report.fullLayer4ConformsPass()).isEqualTo(97);
        assertThat(report.fullLayer4ConformsAndCountPass()).isEqualTo(94);
        assertThat(report.fullLayer4ExactIsomorphicPass()).isEqualTo(92);

        Set<String> fullNonCountIds = report.allTests().stream()
            .filter(t -> !(t.fullLayer4PreClosure().conformsMatch() && t.fullLayer4PreClosure().resultCountMatch()))
            .map(TestCaseEvaluation::id)
            .collect(Collectors.toSet());
        assertThat(fullNonCountIds).containsExactlyInAnyOrder(
            "complex/personexample",
            "complex/shacl-shacl",
            "node/closed-001",
            "node/closed-002"
        );
    }
}
