// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.benchmark;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFList;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;

import io.ontogate.ontology.validation.ValidationService;
import io.ontogate.ontology.validation.ValidationService.ValidationIssue;

/**
 * Deterministic, offline evaluator for the official W3C SHACL Core Test Suite
 * ({@code w3c/data-shapes}, {@code data-shapes-test-suite/tests/core/manifest.ttl}).
 *
 * <p>Evaluates every approved {@code sht:Validate} test case under two transparent modes using
 * OntoGate's production Layer-4 SHACL components:
 * <ol>
 *   <li><b>Pure SHACL Core mode</b> ({@code parseSparqlCompliantShapes} +
 *       {@code validateShaclShapeSyntax} + Apache Jena {@link ShaclValidator} over the raw
 *       {@code sht:dataGraph}), measuring direct W3C SHACL Core specification conformance;</li>
 *   <li><b>Full Layer-4 Pre-Closure mode</b> (adding OntoGate's
 *       {@link ValidationService#materializeShaclEntailments(Model)} monotonic positive Horn
 *       RDFS/OWL&nbsp;2&nbsp;EL/OWL-RL pre-closure before validation), quantifying exact parity
 *       and transparently surfacing any W3C Core test affected by OWL/RDFS pre-closure.</li>
 * </ol>
 */
public final class W3cShaclCoreEvaluatorCli {

    public static final String W3C_REPO = "https://github.com/w3c/data-shapes";
    public static final String W3C_PINNED_COMMIT = "1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439";

    private static final String MF_NS = "http://www.w3.org/2001/sw/DataAccess/tests/test-manifest#";
    private static final String SHT_NS = "http://www.w3.org/ns/shacl-test#";
    private static final String SH_NS = "http://www.w3.org/ns/shacl#";

    private static final Property MF_INCLUDE = ResourceFactory.createProperty(MF_NS, "include");
    private static final Property MF_ENTRIES = ResourceFactory.createProperty(MF_NS, "entries");
    private static final Property MF_ACTION = ResourceFactory.createProperty(MF_NS, "action");
    private static final Property MF_RESULT = ResourceFactory.createProperty(MF_NS, "result");
    private static final Property MF_STATUS = ResourceFactory.createProperty(MF_NS, "status");

    private static final Resource SHT_VALIDATE = ResourceFactory.createResource(SHT_NS + "Validate");
    private static final Resource SHT_APPROVED = ResourceFactory.createResource(SHT_NS + "approved");
    private static final Resource SHT_FAILURE = ResourceFactory.createResource(SHT_NS + "Failure");
    private static final Property SHT_DATA_GRAPH = ResourceFactory.createProperty(SHT_NS, "dataGraph");
    private static final Property SHT_SHAPES_GRAPH = ResourceFactory.createProperty(SHT_NS, "shapesGraph");

    private static final Resource SH_VALIDATION_REPORT = ResourceFactory.createResource(SH_NS + "ValidationReport");
    private static final Property SH_CONFORMS = ResourceFactory.createProperty(SH_NS, "conforms");
    private static final Property SH_RESULT = ResourceFactory.createProperty(SH_NS, "result");
    private static final Property SH_RESULT_MESSAGE = ResourceFactory.createProperty(SH_NS, "resultMessage");
    private static final Property SH_RESULT_PATH = ResourceFactory.createProperty(SH_NS, "resultPath");
    private static final Property SH_DETAIL = ResourceFactory.createProperty(SH_NS, "detail");
    private static final Property SH_SHAPES_WELL_FORMED = ResourceFactory.createProperty(SH_NS, "shapesGraphWellFormed");

    private W3cShaclCoreEvaluatorCli() {}

    public record TestCaseSpec(
        String id,
        String category,
        String relativePath,
        String label,
        Path dataGraphPath,
        Path shapesGraphPath,
        boolean expectFailure,
        boolean expectedConforms,
        int expectedResultCount,
        Model expectedReportModel
    ) {}

    public record ModeOutcome(
        boolean exactReportIsomorphic,
        boolean conformsMatch,
        boolean resultCountMatch,
        boolean actualConforms,
        int actualResultCount,
        int syntaxIssueCount,
        String discrepancyReason
    ) {}

    public record TestCaseEvaluation(
        String id,
        String category,
        String relativePath,
        String label,
        boolean expectedConforms,
        int expectedResultCount,
        ModeOutcome pureShaclCore,
        ModeOutcome fullLayer4PreClosure
    ) {}

    public record CategorySummary(
        int total,
        int pureExactIsomorphicPass,
        int pureConformsAndCountPass,
        int pureConformsPass,
        int fullLayer4ExactIsomorphicPass,
        int fullLayer4ConformsAndCountPass,
        int fullLayer4ConformsPass
    ) {}

    public record SuiteReport(
        String evaluatedAt,
        String upstreamRepository,
        String upstreamCommit,
        String suitePath,
        String runtime,
        int totalApprovedTests,
        double pureShaclCoreDurationMs,
        double fullLayer4DurationMs,
        int pureExactIsomorphicPass,
        int pureConformsAndCountPass,
        int pureConformsPass,
        int fullLayer4ExactIsomorphicPass,
        int fullLayer4ConformsAndCountPass,
        int fullLayer4ConformsPass,
        Map<String, CategorySummary> byCategory,
        List<TestCaseEvaluation> discrepancies,
        List<TestCaseEvaluation> allTests
    ) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: W3cShaclCoreEvaluatorCli <w3c-shacl-core-dir> [output-json-path]");
            System.exit(2);
            return;
        }
        Path suiteDir = Path.of(args[0]).toAbsolutePath().normalize();
        SuiteReport report = evaluateSuite(suiteDir);
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        String json = mapper.writeValueAsString(report);
        if (args.length >= 2 && args[1] != null && !args[1].isBlank()) {
            Path outPath = Path.of(args[1]).toAbsolutePath().normalize();
            Files.createDirectories(outPath.getParent());
            Files.writeString(outPath, json + "\n");
        }
        System.out.println(json);
    }

    public static SuiteReport evaluateSuite(Path suiteDir) throws IOException {
        Path rootManifest = suiteDir.resolve("manifest.ttl").toAbsolutePath().normalize();
        if (!Files.isRegularFile(rootManifest)) {
            throw new IllegalArgumentException("W3C SHACL Core manifest.ttl not found at: " + rootManifest);
        }
        List<TestCaseSpec> specs = new ArrayList<>();
        Set<Path> visited = new HashSet<>();
        discoverManifest(rootManifest, suiteDir, null, visited, specs);
        specs.sort(Comparator.comparing(TestCaseSpec::category).thenComparing(TestCaseSpec::relativePath).thenComparing(TestCaseSpec::id));

        // 1 warm-up pass on the first test to amortize class loading
        if (!specs.isEmpty()) {
            evaluateSingle(specs.getFirst(), false);
            evaluateSingle(specs.getFirst(), true);
        }

        List<ModeOutcome> pureOutcomes = new ArrayList<>(specs.size());
        long pureStart = System.nanoTime();
        for (TestCaseSpec spec : specs) {
            pureOutcomes.add(evaluateSingle(spec, false));
        }
        double pureDurationMs = roundMs(System.nanoTime() - pureStart);

        List<ModeOutcome> fullOutcomes = new ArrayList<>(specs.size());
        long fullStart = System.nanoTime();
        for (TestCaseSpec spec : specs) {
            fullOutcomes.add(evaluateSingle(spec, true));
        }
        double fullDurationMs = roundMs(System.nanoTime() - fullStart);

        int pureExactPass = 0;
        int pureConformsAndCountPass = 0;
        int pureConformsPass = 0;
        int fullExactPass = 0;
        int fullConformsAndCountPass = 0;
        int fullConformsPass = 0;

        Map<String, int[]> catCounters = new TreeMap<>();
        List<TestCaseEvaluation> allEvaluations = new ArrayList<>(specs.size());
        List<TestCaseEvaluation> discrepancies = new ArrayList<>();

        for (int i = 0; i < specs.size(); i++) {
            TestCaseSpec spec = specs.get(i);
            ModeOutcome pure = pureOutcomes.get(i);
            ModeOutcome full = fullOutcomes.get(i);

            int[] c = catCounters.computeIfAbsent(spec.category(), k -> new int[7]);
            c[0]++;
            if (pure.exactReportIsomorphic()) {
                pureExactPass++;
                c[1]++;
            }
            if (pure.conformsMatch() && pure.resultCountMatch()) {
                pureConformsAndCountPass++;
                c[2]++;
            }
            if (pure.conformsMatch()) {
                pureConformsPass++;
                c[3]++;
            }
            if (full.exactReportIsomorphic()) {
                fullExactPass++;
                c[4]++;
            }
            if (full.conformsMatch() && full.resultCountMatch()) {
                fullConformsAndCountPass++;
                c[5]++;
            }
            if (full.conformsMatch()) {
                fullConformsPass++;
                c[6]++;
            }

            TestCaseEvaluation eval = new TestCaseEvaluation(
                spec.id(),
                spec.category(),
                spec.relativePath(),
                spec.label(),
                spec.expectedConforms(),
                spec.expectedResultCount(),
                pure,
                full
            );
            allEvaluations.add(eval);
            if (!pure.exactReportIsomorphic() || !full.exactReportIsomorphic()) {
                discrepancies.add(eval);
            }
        }

        Map<String, CategorySummary> byCategory = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> entry : catCounters.entrySet()) {
            int[] v = entry.getValue();
            byCategory.put(entry.getKey(), new CategorySummary(v[0], v[1], v[2], v[3], v[4], v[5], v[6]));
        }

        String runtime = "Java " + System.getProperty("java.version")
            + " / Apache Jena 6.1.0 ShaclValidator + OntoGate ValidationService Layer-4";

        return new SuiteReport(
            Instant.now().toString(),
            W3C_REPO,
            W3C_PINNED_COMMIT,
            "examples/benchmarks/w3c-shacl-core/manifest.ttl",
            runtime,
            specs.size(),
            pureDurationMs,
            fullDurationMs,
            pureExactPass,
            pureConformsAndCountPass,
            pureConformsPass,
            fullExactPass,
            fullConformsAndCountPass,
            fullConformsPass,
            byCategory,
            discrepancies,
            allEvaluations
        );
    }

    private static void discoverManifest(
        Path manifestPath,
        Path suiteRoot,
        String category,
        Set<Path> visited,
        List<TestCaseSpec> out
    ) throws IOException {
        Path normalized = manifestPath.toAbsolutePath().normalize();
        if (!visited.add(normalized)) {
            return;
        }
        Model manifestModel = readTurtle(normalized);

        List<Path> includes = new ArrayList<>();
        manifestModel.listObjectsOfProperty(MF_INCLUDE).forEachRemaining(obj -> {
            if (obj.isURIResource()) {
                includes.add(uriToPath(obj.asResource().getURI()));
            }
        });
        includes.sort(Comparator.naturalOrder());
        for (Path inc : includes) {
            String subCat = category != null ? category : inc.getParent().getFileName().toString();
            discoverManifest(inc, suiteRoot, subCat, visited, out);
        }

        manifestModel.listObjectsOfProperty(MF_ENTRIES).forEachRemaining(entriesObj -> {
            if (!entriesObj.isResource() || !entriesObj.canAs(RDFList.class)) {
                return;
            }
            RDFList list = entriesObj.as(RDFList.class);
            for (RDFNode node : list.asJavaList()) {
                if (!node.isResource()) continue;
                Resource testRes = node.asResource();
                if (!manifestModel.contains(testRes, RDF.type, SHT_VALIDATE)) continue;
                Statement statusStmt = testRes.getProperty(MF_STATUS);
                if (statusStmt != null && !SHT_APPROVED.equals(statusStmt.getObject())) continue;

                Statement actionStmt = testRes.getProperty(MF_ACTION);
                Statement resultStmt = testRes.getProperty(MF_RESULT);
                if (actionStmt == null || !actionStmt.getObject().isResource() || resultStmt == null) {
                    continue;
                }
                Resource actionRes = actionStmt.getObject().asResource();
                Path dataPath = uriToPath(actionRes.getRequiredProperty(SHT_DATA_GRAPH).getResource().getURI());
                Path shapesPath = uriToPath(actionRes.getRequiredProperty(SHT_SHAPES_GRAPH).getResource().getURI());

                boolean expectFailure = SHT_FAILURE.equals(resultStmt.getObject());
                boolean expectedConforms = false;
                int expectedResultCount = 0;
                Model expectedReportModel = ModelFactory.createDefaultModel();

                if (!expectFailure && resultStmt.getObject().isResource()) {
                    Resource reportRes = resultStmt.getObject().asResource();
                    Statement conformsStmt = reportRes.getProperty(SH_CONFORMS);
                    expectedConforms = conformsStmt != null && conformsStmt.getBoolean();
                    expectedReportModel = extractExpectedReportModel(manifestModel, reportRes);
                    expectedResultCount = manifestModel.listStatements(reportRes, SH_RESULT, (RDFNode) null).toList().size();
                }

                String relPath = suiteRoot.relativize(normalized).toString().replace('\\', '/');
                String testUri = testRes.isURIResource() ? testRes.getURI() : relPath;
                String id = testUri.contains("/") ? testUri.substring(testUri.lastIndexOf('/') + 1) : testUri;
                Statement labelStmt = testRes.getProperty(RDFS.label);
                String label = labelStmt != null && labelStmt.getObject().isLiteral()
                    ? labelStmt.getLiteral().getString()
                    : id;

                out.add(new TestCaseSpec(
                    (category == null ? "core" : category) + "/" + id,
                    category == null ? "core" : category,
                    relPath,
                    label,
                    dataPath,
                    shapesPath,
                    expectFailure,
                    expectedConforms,
                    expectedResultCount,
                    expectedReportModel
                ));
            }
        });
    }

    private static ModeOutcome evaluateSingle(TestCaseSpec spec, boolean withPreClosure) throws IOException {
        Model dataModel = readTurtle(spec.dataGraphPath());
        Model shapesModel = spec.shapesGraphPath().equals(spec.dataGraphPath())
            ? dataModel
            : readTurtle(spec.shapesGraphPath());

        try {
            List<ValidationIssue> syntaxIssues = ValidationService.validateShaclShapeSyntax(shapesModel);
            Shapes parsedShapes = ValidationService.parseSparqlCompliantShapes(shapesModel);
            Model effectiveData = withPreClosure
                ? ValidationService.materializeShaclEntailments(dataModel)
                : dataModel;
            ValidationReport actualReport = ShaclValidator.get().validate(parsedShapes, effectiveData.getGraph());

            if (spec.expectFailure()) {
                return new ModeOutcome(false, false, false, actualReport.conforms(),
                    actualReport.getEntries().size(), syntaxIssues.size(),
                    "Expected sht:Failure but validation returned a report");
            }

            Model normalizedActual = normalizeActualReport(actualReport.getModel(), spec.expectedReportModel());
            boolean exactIso = spec.expectedReportModel().isIsomorphicWith(normalizedActual);
            boolean conformsMatch = actualReport.conforms() == spec.expectedConforms();
            int actualCount = actualReport.getEntries().size();
            boolean countMatch = actualCount == spec.expectedResultCount();

            String reason = null;
            if (!exactIso) {
                reason = buildDiscrepancyReason(spec, actualReport, normalizedActual, syntaxIssues.size());
            }
            return new ModeOutcome(
                exactIso,
                conformsMatch,
                countMatch,
                actualReport.conforms(),
                actualCount,
                syntaxIssues.size(),
                reason
            );
        } catch (RuntimeException ex) {
            if (spec.expectFailure()) {
                return new ModeOutcome(true, true, true, false, 0, 0, null);
            }
            return new ModeOutcome(
                false, false, false, false, 0, 0,
                ex.getClass().getSimpleName() + ": " + ex.getMessage()
            );
        }
    }

    private static Model extractExpectedReportModel(Model source, Resource reportNode) {
        Model out = ModelFactory.createDefaultModel();
        out.add(reportNode, RDF.type, SH_VALIDATION_REPORT);
        source.listStatements(reportNode, SH_CONFORMS, (RDFNode) null).forEachRemaining(out::add);
        source.listStatements(reportNode, SH_RESULT, (RDFNode) null).forEachRemaining(resStmt -> {
            out.add(resStmt);
            if (resStmt.getObject().isResource()) {
                copyValidationResult(source, resStmt.getObject().asResource(), out);
            }
        });
        return out;
    }

    private static void copyValidationResult(Model source, Resource resultNode, Model out) {
        source.listStatements(resultNode, null, (RDFNode) null).forEachRemaining(st -> {
            out.add(st);
            Property pred = st.getPredicate();
            RDFNode obj = st.getObject();
            if (SH_DETAIL.equals(pred) && obj.isResource()) {
                copyValidationResult(source, obj.asResource(), out);
            } else if (SH_RESULT_PATH.equals(pred) && obj.isAnon()) {
                copyBlankNodeClosure(source, obj.asResource(), out);
            }
        });
    }

    private static void copyBlankNodeClosure(Model source, Resource root, Model out) {
        Set<Resource> seen = new HashSet<>();
        Deque<Resource> queue = new ArrayDeque<>();
        queue.add(root);
        seen.add(root);
        while (!queue.isEmpty()) {
            Resource cur = queue.poll();
            source.listStatements(cur, null, (RDFNode) null).forEachRemaining(st -> {
                out.add(st);
                if (st.getObject().isAnon()) {
                    Resource next = st.getObject().asResource();
                    if (seen.add(next)) {
                        queue.add(next);
                    }
                }
            });
        }
    }

    private static Model normalizeActualReport(Model rawActual, Model expected) {
        Model normalized = ModelFactory.createDefaultModel();
        normalized.add(rawActual);
        boolean expectMessage = expected.contains(null, SH_RESULT_MESSAGE, (RDFNode) null);
        if (!expectMessage) {
            normalized.removeAll(null, SH_RESULT_MESSAGE, null);
        }
        boolean expectDetail = expected.contains(null, SH_DETAIL, (RDFNode) null);
        if (!expectDetail) {
            List<Statement> detailStmts = normalized.listStatements(null, SH_DETAIL, (RDFNode) null).toList();
            Set<Resource> detailNodes = new HashSet<>();
            for (Statement st : detailStmts) {
                if (st.getObject().isResource()) {
                    detailNodes.add(st.getObject().asResource());
                }
                normalized.remove(st);
            }
            for (Resource dn : detailNodes) {
                normalized.removeAll(dn, null, null);
            }
        }
        if (!expected.contains(null, SH_SHAPES_WELL_FORMED, (RDFNode) null)) {
            normalized.removeAll(null, SH_SHAPES_WELL_FORMED, null);
        }
        return normalized;
    }

    private static String buildDiscrepancyReason(
        TestCaseSpec spec,
        ValidationReport actualReport,
        Model normalizedActual,
        int syntaxIssueCount
    ) {
        return "expectedConforms=" + spec.expectedConforms()
            + " actualConforms=" + actualReport.conforms()
            + ", expectedResults=" + spec.expectedResultCount()
            + " actualResults=" + actualReport.getEntries().size()
            + ", expectedTriples=" + spec.expectedReportModel().size()
            + " actualTriples=" + normalizedActual.size()
            + ", syntaxIssues=" + syntaxIssueCount;
    }

    private static Model readTurtle(Path path) throws IOException {
        Model m = ModelFactory.createDefaultModel();
        try (InputStream in = Files.newInputStream(path)) {
            RDFDataMgr.read(m, in, path.toUri().toString(), Lang.TURTLE);
        }
        return m;
    }

    private static Path uriToPath(String uri) {
        return Path.of(URI.create(uri)).toAbsolutePath().normalize();
    }

    private static double roundMs(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }
}
