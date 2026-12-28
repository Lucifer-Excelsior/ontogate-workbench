// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.benchmark;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.reasoner.ReasonerRegistry;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.ValidationReport;
import org.semanticweb.elk.owlapi.ElkReasoner;
import org.semanticweb.elk.owlapi.ElkReasonerFactory;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StreamDocumentSource;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.reasoner.InferenceType;

/**
 * Standalone, zero-Spring / zero-HTTP / zero-PG17 / zero-TDB2 same-JVM peer baseline CLI.
 *
 * <p>Reads separated {@code ontology.ttl} and {@code shapes.ttl} entries from a minted Ontology
 * Package Release ZIP (matching the external {@code pySHACL} baseline protocol), executes one
 * discarded warm-up pass, and then times {@code <repeats>} warm iterations of:
 * <ol>
 *   <li>Apache Jena Turtle parsing of {@code ontology.ttl} and {@code shapes.ttl};</li>
 *   <li>In-memory materialized RDFS entailment ({@link ReasonerRegistry#getRDFSSimpleReasoner()}) + Apache Jena
 *       {@link ShaclValidator};</li>
 *   <li>In-memory OWL API load + ELK 0.6.0 classification, consistency, and unsatisfiable-class
 *       coherency checks.</li>
 * </ol>
 */
public final class StandaloneJvmKrBaselineCli {

    private StandaloneJvmKrBaselineCli() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: StandaloneJvmKrBaselineCli <release.zip> <repeats>");
            System.exit(2);
            return;
        }
        Path zipPath = Path.of(args[0]);
        int repeats = Integer.parseInt(args[1]);
        if (repeats < 1) {
            throw new IllegalArgumentException("repeats must be >= 1, got: " + repeats);
        }

        PrintStream jsonOut = System.out;
        System.setOut(System.err);
        try {
            byte[] ontologyBytes = readZipEntry(zipPath, "ontology.ttl");
            byte[] shapesBytes = readZipEntry(zipPath, "shapes.ttl");

            // 1 discarded warm-up pass for JIT, Jena RIOT, Jena SHACL, OWL API, and ELK
            ParsedGraphs warm = parseGraphs(ontologyBytes, shapesBytes);
            runInMemoryJenaShacl(warm.ontology(), warm.shapes());
            runInMemoryElk(ontologyBytes);

            List<Double> parseSamples = new ArrayList<>(repeats);
            List<Double> jenaShaclSamples = new ArrayList<>(repeats);
            List<Double> elkSamples = new ArrayList<>(repeats);
            List<Double> combinedSamples = new ArrayList<>(repeats);
            List<Double> parseAndCombinedSamples = new ArrayList<>(repeats);

            for (int i = 0; i < repeats; i++) {
                ParsedGraphs parsed = parseGraphs(ontologyBytes, shapesBytes);
                double shaclMs = runInMemoryJenaShacl(parsed.ontology(), parsed.shapes());
                double elkMs = runInMemoryElk(ontologyBytes);
                double combinedMs = round2(shaclMs + elkMs);
                double parseAndCombinedMs = round2(parsed.parseMs() + combinedMs);

                parseSamples.add(parsed.parseMs());
                jenaShaclSamples.add(shaclMs);
                elkSamples.add(elkMs);
                combinedSamples.add(combinedMs);
                parseAndCombinedSamples.add(parseAndCombinedMs);
            }

            String runtime = "Java " + System.getProperty("java.version")
                + " (standalone in-JVM Jena SHACL + ELK 0.6.0, no HTTP/Spring/PG17/TDB2)";

            String json = "{"
                + "\"parseSamples\":" + formatDoubleArray(parseSamples) + ","
                + "\"inMemoryJenaShaclSamples\":" + formatDoubleArray(jenaShaclSamples) + ","
                + "\"inMemoryElkSamples\":" + formatDoubleArray(elkSamples) + ","
                + "\"inMemoryCombinedJvmSamples\":" + formatDoubleArray(combinedSamples) + ","
                + "\"parseAndCombinedJvmSamples\":" + formatDoubleArray(parseAndCombinedSamples) + ","
                + "\"separatedGraphs\":true,"
                + "\"runtime\":" + jsonString(runtime)
                + "}";
            jsonOut.println(json);
            jsonOut.flush();
        } finally {
            System.setOut(jsonOut);
        }
    }

    private static byte[] readZipEntry(Path zipPath, String fileName) throws IOException {
        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            ZipEntry entry = zipFile.getEntry(fileName);
            if (entry == null) {
                Enumeration<? extends ZipEntry> entries = zipFile.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry candidate = entries.nextElement();
                    if (!candidate.isDirectory() && candidate.getName().endsWith("/" + fileName)) {
                        entry = candidate;
                        break;
                    }
                }
            }
            if (entry == null) {
                throw new IllegalArgumentException("Release ZIP is missing required entry: " + fileName);
            }
            try (InputStream in = zipFile.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    private static ParsedGraphs parseGraphs(byte[] ontologyBytes, byte[] shapesBytes) {
        long start = System.nanoTime();
        Model ontModel = ModelFactory.createDefaultModel();
        RDFDataMgr.read(ontModel, new ByteArrayInputStream(ontologyBytes), Lang.TURTLE);
        Model shapesModel = ModelFactory.createDefaultModel();
        RDFDataMgr.read(shapesModel, new ByteArrayInputStream(shapesBytes), Lang.TURTLE);
        double parseMs = roundMs(System.nanoTime() - start);
        return new ParsedGraphs(ontModel, shapesModel, parseMs);
    }

    private static double runInMemoryJenaShacl(Model ontModel, Model shapesModel) {
        long start = System.nanoTime();
        Model entailedModel = ModelFactory.createDefaultModel();
        entailedModel.add(ModelFactory.createInfModel(ReasonerRegistry.getRDFSSimpleReasoner(), ontModel));
        ValidationReport report = ShaclValidator.get().validate(shapesModel.getGraph(), entailedModel.getGraph());
        if (!report.conforms()) {
            throw new IllegalStateException(
                "Standalone Jena SHACL baseline failed to conform (" + report.getEntries().size() + " violation(s))"
            );
        }
        return roundMs(System.nanoTime() - start);
    }

    private static double runInMemoryElk(byte[] ontologyBytes) throws OWLOntologyCreationException {
        long start = System.nanoTime();
        OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
        OWLOntologyLoaderConfiguration loader = new OWLOntologyLoaderConfiguration()
            .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
        OWLOntology ontology = manager.loadOntologyFromOntologyDocument(
            new StreamDocumentSource(new ByteArrayInputStream(ontologyBytes)), loader
        );
        ElkReasoner reasoner = new ElkReasonerFactory().createReasoner(ontology);
        boolean disposed = false;
        try {
            reasoner.precomputeInferences(InferenceType.CLASS_HIERARCHY);
            if (!reasoner.isConsistent()) {
                throw new IllegalStateException("Standalone ELK baseline reported inconsistent ontology");
            }
            int unsatCount = reasoner.getUnsatisfiableClasses().getEntitiesMinusBottom().size();
            if (unsatCount > 0) {
                throw new IllegalStateException(
                    "Standalone ELK baseline reported " + unsatCount + " unsatisfiable class(es)"
                );
            }
            reasoner.dispose();
            disposed = true;
        } finally {
            if (!disposed) {
                reasoner.dispose();
            }
        }
        return roundMs(System.nanoTime() - start);
    }

    private static double roundMs(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static String formatDoubleArray(List<Double> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(round2(values.get(i)));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private record ParsedGraphs(Model ontology, Model shapes, double parseMs) {}
}
