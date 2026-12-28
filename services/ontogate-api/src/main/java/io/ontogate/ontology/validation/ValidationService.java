// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.shacl.validation.ReportEntry;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.semanticweb.elk.owlapi.ElkReasoner;
import org.semanticweb.elk.owlapi.ElkReasonerFactory;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StreamDocumentSource;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.ClassExpressionType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.profiles.OWL2ELProfile;
import org.semanticweb.owlapi.profiles.OWLProfileReport;
import org.semanticweb.owlapi.reasoner.InferenceType;
import org.semanticweb.owlapi.vocab.OWL2Datatype;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.project.IriSyntax;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.validation.ShaclEntailmentEngine.ResolvedDatatype;

@Service
public class ValidationService {
    private static final Logger LOG = LoggerFactory.getLogger(ValidationService.class);
    private static final int MAX_PROFILE_VIOLATIONS = 50;
    public static final int MAX_SHACL_ENTAILED_TRIPLES = 500_000;

    private static final Set<AxiomType<?>> ELK_COMPLETE_AXIOM_TYPES = Set.of(
        AxiomType.DECLARATION,
        AxiomType.ANNOTATION_ASSERTION,
        AxiomType.SUB_ANNOTATION_PROPERTY_OF,
        AxiomType.ANNOTATION_PROPERTY_DOMAIN,
        AxiomType.ANNOTATION_PROPERTY_RANGE,
        AxiomType.SUBCLASS_OF,
        AxiomType.EQUIVALENT_CLASSES,
        AxiomType.DISJOINT_CLASSES,
        AxiomType.SUB_OBJECT_PROPERTY,
        AxiomType.EQUIVALENT_OBJECT_PROPERTIES,
        AxiomType.SUB_PROPERTY_CHAIN_OF,
        AxiomType.TRANSITIVE_OBJECT_PROPERTY,
        AxiomType.REFLEXIVE_OBJECT_PROPERTY,
        AxiomType.OBJECT_PROPERTY_DOMAIN,
        AxiomType.OBJECT_PROPERTY_RANGE,
        AxiomType.CLASS_ASSERTION,
        AxiomType.OBJECT_PROPERTY_ASSERTION,
        AxiomType.SAME_INDIVIDUAL,
        AxiomType.DIFFERENT_INDIVIDUALS
    );

    private static final Set<ClassExpressionType> ELK_COMPLETE_CLASS_EXPRESSIONS = Set.of(
        ClassExpressionType.OWL_CLASS,
        ClassExpressionType.OBJECT_INTERSECTION_OF,
        ClassExpressionType.OBJECT_SOME_VALUES_FROM,
        ClassExpressionType.OBJECT_HAS_SELF
    );

    private static final Set<String> BUILTIN_ANNOTATION_PROPERTIES = Set.of(
        RDFS.label.getURI(), RDFS.comment.getURI(), RDFS.seeAlso.getURI(), RDFS.isDefinedBy.getURI(),
        OWL2.versionInfo.getURI(), OWL2.deprecated.getURI(), OWL2.priorVersion.getURI(),
        OWL2.backwardCompatibleWith.getURI(), OWL2.incompatibleWith.getURI()
    );
    private static final Set<String> ONTOLOGY_HEADER_PREDICATES = Set.of(
        OWL2.versionIRI.getURI(), OWL2.versionInfo.getURI(), OWL2.priorVersion.getURI(),
        OWL2.backwardCompatibleWith.getURI(), OWL2.incompatibleWith.getURI()
    );

    public ValidationResult validate(ProjectState project) {
        long allocBefore = currentThreadAllocatedBytes();
        IriSyntax.validateModelShaclPatterns(project.shapes());
        long shaclStart = System.nanoTime();
        double shaclEntailmentDurationMs = 0.0;
        double shaclValidatorDurationMs = 0.0;
        List<ValidationIssue> issues;
        if (project.shapes().isEmpty()) {
            issues = List.of();
        } else {
            long entailStart = System.nanoTime();
            Model shaclDataGraph = materializeShaclEntailments(project.ontology());
            shaclEntailmentDurationMs = roundMs(System.nanoTime() - entailStart);
            long shaclValStart = System.nanoTime();
            ShaclSyntaxValidator.ShaclSyntaxCheck syntaxCheck =
                ShaclSyntaxValidator.checkShaclShapeSyntax(project.shapes(), project.baseIri());
            if (syntaxCheck.hasCycle()) {
                issues = syntaxCheck.issues();
            } else {
                List<ValidationIssue> combined = new ArrayList<>(syntaxCheck.issues());
                try {
                    ValidationReport shaclReport = ShaclValidator.get().validate(
                        parseSparqlCompliantShapes(project.shapes()),
                        shaclDataGraph.getGraph()
                    );
                    shaclReport.getEntries().stream().map(this::issue).forEach(combined::add);
                } catch (org.apache.jena.shared.JenaException | IllegalArgumentException | ClassCastException | NullPointerException ex) {
                    if (combined.isEmpty()) {
                        String detail = ex.getMessage() == null || ex.getMessage().isBlank()
                            ? ex.getClass().getSimpleName()
                            : ex.getMessage();
                        combined.add(new ValidationIssue(
                            "SHACL",
                            "Violation",
                            "Invalid SHACL shape definition: " + detail,
                            project.baseIri(),
                            null,
                            ShaclSyntaxValidator.SHACL_SYNTAX_CONSTRAINT
                        ));
                    }
                }
                issues = List.copyOf(combined);
            }
            shaclValidatorDurationMs = roundMs(System.nanoTime() - shaclValStart);
        }
        double shaclDurationMs = roundMs(System.nanoTime() - shaclStart);
        long owlStart = System.nanoTime();
        OwlCheck owl = checkOwl(project);
        double owlDurationMs = roundMs(System.nanoTime() - owlStart);
        double usedHeapMiB = Math.round(
            (ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() / 1_048_576.0) * 100.0
        ) / 100.0;
        long allocDelta = Math.max(0L, currentThreadAllocatedBytes() - allocBefore);
        double allocatedMiB = Math.round((allocDelta / 1_048_576.0) * 100.0) / 100.0;
        int shaclBlockerCount = (int) issues.stream().filter(ValidationService::isShaclViolation).count();
        boolean shaclConforms = shaclBlockerCount == 0;
        boolean passed = shaclConforms && owl.consistent() && owl.coherent();
        return new ValidationResult(
            project.revision(),
            true,
            owl.consistent(),
            owl.coherent(),
            owl.reasoningStatus(),
            shaclConforms,
            shaclBlockerCount,
            passed ? "passed" : "failed",
            "OWL 2 EL",
            "ELK 0.6.0",
            "ELK 0.6.0 is certified COHERENT_COMPLETE only when ELK's native IncompletenessMonitor detects zero incompleteness (for both consistency and coherency), no external owl:imports were omitted, AND all axioms, nominal-free class expressions (including owl:hasSelf), and built-in properties fall within an explicit ELK 0.6.0-complete OWL 2 EL allowlist with zero profile violations; ontologies containing omitted owl:imports, nominals (owl:oneOf / owl:hasValue), owl:hasKey, NegativePropertyAssertion, owl:bottomObjectProperty/owl:topObjectProperty, data-property axioms, or out-of-profile OWL 2 DL constructs are honestly reported as COHERENT_INCOMPLETE.",
            owl.diagnostics(),
            owl.profileViolationTotalCount(),
            owl.profileViolations(),
            owl.undeclaredViolations(),
            shaclDurationMs,
            owlDurationMs,
            shaclEntailmentDurationMs,
            shaclValidatorDurationMs,
            owl.conversionDurationMs(),
            owl.elkReasonerDurationMs(),
            usedHeapMiB,
            allocatedMiB,
            issues
        );
    }

    private static long currentThreadAllocatedBytes() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sunBean && sunBean.isThreadAllocatedMemorySupported()) {
            if (!sunBean.isThreadAllocatedMemoryEnabled()) {
                sunBean.setThreadAllocatedMemoryEnabled(true);
            }
            long bytes = sunBean.getThreadAllocatedBytes(Thread.currentThread().threadId());
            return Math.max(0L, bytes);
        }
        return 0L;
    }

    private static double roundMs(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }

    public static boolean isShaclViolation(ValidationIssue issue) {
        if (issue == null || issue.severity() == null || issue.severity().isBlank()) return true;
        String sev = issue.severity();
        return sev.endsWith("#Violation") || "Violation".equalsIgnoreCase(sev);
    }

    public static List<ValidationIssue> validateShaclShapeSyntax(Model shapes) {
        return ShaclSyntaxValidator.checkShaclShapeSyntax(shapes, null).issues();
    }

    public static Shapes parseSparqlCompliantShapes(Model shapes) {
        return ShaclOrderingNormalizer.parseSparqlCompliantShapes(shapes);
    }

    public static Model materializeShaclEntailments(Model source) {
        return ShaclEntailmentEngine.materializeShaclEntailments(source, true);
    }

    public static Model materializeEntailmentsWithoutTrivialSameAs(Model source) {
        return ShaclEntailmentEngine.materializeShaclEntailments(source, false);
    }

    public static Set<Resource> collectAboxIndividuals(Model graph) {
        return ShaclEntailmentEngine.collectAboxIndividuals(graph);
    }

    private ValidationIssue issue(ReportEntry entry) {
        return new ValidationIssue(
            "SHACL",
            entry.severity() == null ? null : node(entry.severity().level()),
            entry.message() == null ? "SHACL constraint violation" : entry.message(),
            node(entry.focusNode()),
            entry.resultPath() == null ? null : unwrapIri(entry.resultPath().toString()),
            node(entry.source())
        );
    }

    private static String unwrapIri(String value) {
        return value.startsWith("<") && value.endsWith(">")
            ? value.substring(1, value.length() - 1)
            : value;
    }

    private static String node(org.apache.jena.graph.Node value) {
        if (value == null) return null;
        if (value.isURI()) return value.getURI();
        if (value.isLiteral()) return value.getLiteralLexicalForm();
        return value.toString();
    }

    private static boolean isBuiltinAnnotationProperty(String uri) {
        if (uri == null) return false;
        return BUILTIN_ANNOTATION_PROPERTIES.contains(uri)
            || uri.startsWith(DCTerms.NS)
            || uri.startsWith("http://purl.org/dc/elements/1.1/")
            || uri.startsWith("http://www.w3.org/2004/02/skos/core#");
    }

    private static boolean isAnnotationOnlyProperty(Model model, String propUri, Map<String, Set<String>> superPropClosure) {
        Set<String> lineage = superPropClosure.getOrDefault(propUri, Set.of(propUri));
        for (String uri : lineage) {
            Resource res = model.createResource(uri);
            if (model.contains(res, RDF.type, OWL2.DatatypeProperty)
                || model.contains(res, RDF.type, OWL2.ObjectProperty)) {
                return false;
            }
        }
        if (isBuiltinAnnotationProperty(propUri)) return true;
        for (String uri : lineage) {
            if (isBuiltinAnnotationProperty(uri)
                || model.contains(model.createResource(uri), RDF.type, OWL2.AnnotationProperty)) {
                return true;
            }
        }
        return false;
    }

    private record DatatypeAndIntegrityScan(
        List<String> inconsistencyErrors,
        Set<String> unsatisfiableNamedClasses,
        Set<Resource> emptyRestrictions,
        Set<Resource> unsatisfiableNamedResources
    ) {}

    private static boolean isUnsatisfiableDatatype(ResolvedDatatype merged) {
        return DatatypeSatisfiabilityChecker.isUnsatisfiableDatatype(merged);
    }

    private static boolean hasUnsatisfiableRanges(List<ResolvedDatatype> ranges) {
        return DatatypeSatisfiabilityChecker.hasUnsatisfiableRanges(ranges);
    }

    private record FunctionalDataRestriction(
        Resource restriction,
        List<String> functionalSuperProps,
        ResolvedDatatype rangeSpec,
        Literal hasValueLiteral,
        List<ResolvedDatatype> propEffectiveRanges
    ) {}

    private static java.util.function.Function<String, List<ResolvedDatatype>> buildEffectiveDatatypeRanges(
        Model model,
        Map<String, Set<String>> superPropClosure
    ) {
        Map<String, List<ResolvedDatatype>> directDatatypeRanges = new HashMap<>();
        model.listStatements(null, RDFS.range, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getSubject().isURIResource() || !st.getObject().isResource()) return;
            Resource prop = st.getSubject();
            String propUri = prop.getURI();
            if (isAnnotationOnlyProperty(model, propUri, superPropClosure)) return;
            boolean propIsDataProp = model.contains(prop, RDF.type, OWL2.DatatypeProperty);
            ResolvedDatatype resolved = ShaclEntailmentEngine.resolveDatatypeRange(model, st.getObject().asResource(), new HashSet<>(), propIsDataProp);
            if (resolved != null) {
                directDatatypeRanges.computeIfAbsent(propUri, k -> new ArrayList<>()).add(resolved);
            }
        });
        Map<String, List<ResolvedDatatype>> effectiveRangesCache = new HashMap<>();
        return uri -> effectiveRangesCache.computeIfAbsent(uri, u -> {
            if (isAnnotationOnlyProperty(model, u, superPropClosure)) return List.of();
            List<ResolvedDatatype> inherited = new ArrayList<>();
            for (String sup : superPropClosure.getOrDefault(u, Set.of(u))) {
                inherited.addAll(directDatatypeRanges.getOrDefault(sup, List.of()));
            }
            return List.copyOf(inherited);
        });
    }

    private static void checkLiteralDatatypeRanges(
        Model model,
        java.util.function.Function<String, List<ResolvedDatatype>> effectiveRangesOf,
        Set<String> errors
    ) {
        model.listStatements().forEachRemaining(st -> {
            if (!st.getObject().isLiteral()) return;
            String predUri = st.getPredicate().getURI();
            List<ResolvedDatatype> expectedRanges = effectiveRangesOf.apply(predUri);
            if (expectedRanges.isEmpty()) return;
            Literal lit = st.getObject().asLiteral();
            RDFDatatype dt = lit.getDatatype();
            String actualDt = !lit.getLanguage().isBlank()
                ? RDF.dtLangString.getURI()
                : (dt != null && dt.getURI() != null ? dt.getURI() : XSD.xstring.getURI());
            for (ResolvedDatatype rangeSpec : expectedRanges) {
                if (!ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, actualDt, rangeSpec)) {
                    String facetNote = rangeSpec.facets().isEmpty() ? "" : " (or its facet restrictions)";
                    errors.add("Datatype range mismatch on <" + predUri
                        + ">: literal '" + lit.getLexicalForm() + "'^^<" + actualDt
                        + "> is incompatible with declared range " + rangeSpec.describe() + facetNote);
                }
            }
        });
    }

    private static void checkTboxDatatypeRestrictions(
        Model model,
        Map<String, Set<String>> superPropClosure,
        java.util.function.Function<String, List<ResolvedDatatype>> effectiveRangesOf,
        Set<Resource> emptyRestrictions
    ) {
        String botObjUri = OWL2.bottomObjectProperty.getURI();
        String botDataUri = OWL2.bottomDataProperty.getURI();
        model.listStatements(null, OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isResource()) return;
            Resource restriction = st.getSubject();
            Resource rawProp = st.getObject().asResource();
            Resource propRes = rawProp.isURIResource() ? rawProp : null;
            if (propRes == null && rawProp.isAnon()) {
                Statement invStmt = model.getProperty(rawProp, OWL2.inverseOf);
                if (invStmt != null && invStmt.getObject().isURIResource()) {
                    propRes = invStmt.getObject().asResource();
                }
            }
            if (propRes == null) return;
            String propUri = propRes.getURI();
            Set<String> propSupers = superPropClosure.getOrDefault(propUri, Set.of(propUri));
            if ((propSupers.contains(botObjUri) || propSupers.contains(botDataUri))
                && restrictionEntailsExistence(model, restriction)) {
                emptyRestrictions.add(restriction);
                return;
            }
            if (!rawProp.isURIResource()) return;
            List<ResolvedDatatype> expectedRanges = effectiveRangesOf.apply(propUri);
            boolean propHasUnsatRanges = hasUnsatisfiableRanges(expectedRanges);
            boolean dtCtx = model.contains(propRes, RDF.type, OWL2.DatatypeProperty) || !expectedRanges.isEmpty();
            model.listObjectsOfProperty(restriction, OWL2.someValuesFrom).forEachRemaining(filler -> {
                if (propHasUnsatRanges) {
                    emptyRestrictions.add(restriction);
                    return;
                }
                if (!filler.isResource()) return;
                ResolvedDatatype fillerDt = ShaclEntailmentEngine.resolveDatatypeRange(model, filler.asResource(), new HashSet<>(), dtCtx);
                if (fillerDt == null) return;
                List<ResolvedDatatype> combinedRanges = new ArrayList<>(expectedRanges.size() + 1);
                combinedRanges.add(fillerDt);
                combinedRanges.addAll(expectedRanges);
                if (hasUnsatisfiableRanges(combinedRanges)) {
                    emptyRestrictions.add(restriction);
                }
            });
            model.listObjectsOfProperty(restriction, OWL2.hasValue).forEachRemaining(val -> {
                if (propHasUnsatRanges) {
                    emptyRestrictions.add(restriction);
                    return;
                }
                if (!val.isLiteral() || expectedRanges.isEmpty()) return;
                Literal lit = val.asLiteral();
                String actualDt = !lit.getLanguage().isBlank()
                    ? RDF.dtLangString.getURI()
                    : (lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI());
                for (ResolvedDatatype rangeSpec : expectedRanges) {
                    if (!ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, actualDt, rangeSpec)) {
                        emptyRestrictions.add(restriction);
                        return;
                    }
                }
            });
            boolean hasPositiveCard = hasPositiveCardinality(model, restriction, OWL2.minCardinality, OWL2.cardinality);
            boolean hasPositiveQualCard = hasPositiveCardinality(model, restriction, OWL2.minQualifiedCardinality, OWL2.qualifiedCardinality);
            if ((hasPositiveCard || hasPositiveQualCard) && propHasUnsatRanges) {
                emptyRestrictions.add(restriction);
            }
            if (hasPositiveQualCard) {
                model.listObjectsOfProperty(restriction, OWL2.onDataRange).forEachRemaining(filler -> {
                    if (!filler.isResource()) return;
                    ResolvedDatatype fillerDt = ShaclEntailmentEngine.resolveDatatypeRange(model, filler.asResource(), new HashSet<>(), true);
                    if (fillerDt == null) return;
                    List<ResolvedDatatype> combinedRanges = new ArrayList<>(expectedRanges.size() + 1);
                    combinedRanges.add(fillerDt);
                    combinedRanges.addAll(expectedRanges);
                    if (hasUnsatisfiableRanges(combinedRanges)) {
                        emptyRestrictions.add(restriction);
                    }
                });
            }
        });
    }

    private static boolean hasPositiveCardinality(Model model, Resource restr, Property... cardProps) {
        for (Property cardProp : cardProps) {
            var cardIt = model.listObjectsOfProperty(restr, cardProp);
            while (cardIt.hasNext()) {
                if (ShaclEntailmentEngine.isPositiveIntegerLiteral(cardIt.next())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean restrictionEntailsExistence(Model model, Resource restr) {
        if (model.contains(restr, OWL2.someValuesFrom, (RDFNode) null)
            || model.contains(restr, OWL2.hasValue, (RDFNode) null)) {
            return true;
        }
        var selfIt = model.listObjectsOfProperty(restr, OWL2.hasSelf);
        while (selfIt.hasNext()) {
            RDFNode val = selfIt.next();
            if (val.isLiteral()) {
                String lex = val.asLiteral().getLexicalForm().trim();
                if ("true".equalsIgnoreCase(lex) || "1".equals(lex)) {
                    return true;
                }
            }
        }
        for (Property cardProp : List.of(
            OWL2.minCardinality, OWL2.cardinality, OWL2.minQualifiedCardinality, OWL2.qualifiedCardinality
        )) {
            var cardIt = model.listObjectsOfProperty(restr, cardProp);
            while (cardIt.hasNext()) {
                if (ShaclEntailmentEngine.isPositiveIntegerLiteral(cardIt.next())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void checkTboxFunctionalDataClashes(
        Model model,
        Map<String, Set<String>> superPropClosure,
        java.util.function.Function<String, List<ResolvedDatatype>> effectiveRangesOf,
        Set<Resource> emptyRestrictions
    ) {
        Set<String> functionalProps = new HashSet<>();
        model.listSubjectsWithProperty(RDF.type, OWL2.FunctionalProperty).forEachRemaining(r -> {
            if (r.isURIResource() && !isAnnotationOnlyProperty(model, r.getURI(), superPropClosure)) {
                functionalProps.add(r.getURI());
            }
        });
        if (functionalProps.isEmpty()) return;

        Map<Resource, List<FunctionalDataRestriction>> restrIndex = new HashMap<>();
        model.listStatements(null, OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isURIResource()) return;
            Resource restriction = st.getSubject();
            Resource propRes = st.getObject().asResource();
            String propUri = propRes.getURI();
            List<String> funcSupers = superPropClosure.getOrDefault(propUri, Set.of(propUri)).stream()
                .filter(functionalProps::contains)
                .toList();
            if (funcSupers.isEmpty()) return;
            List<ResolvedDatatype> expectedRanges = effectiveRangesOf.apply(propUri);
            boolean dtCtx = model.contains(propRes, RDF.type, OWL2.DatatypeProperty) || !expectedRanges.isEmpty();
            model.listObjectsOfProperty(restriction, OWL2.someValuesFrom).forEachRemaining(filler -> {
                if (!filler.isResource()) return;
                ResolvedDatatype fillerDt = ShaclEntailmentEngine.resolveDatatypeRange(model, filler.asResource(), new HashSet<>(), dtCtx);
                if (fillerDt != null) {
                    restrIndex.computeIfAbsent(restriction, k -> new ArrayList<>())
                        .add(new FunctionalDataRestriction(restriction, funcSupers, fillerDt, null, expectedRanges));
                }
            });
            model.listObjectsOfProperty(restriction, OWL2.hasValue).forEachRemaining(val -> {
                if (val.isLiteral()) {
                    restrIndex.computeIfAbsent(restriction, k -> new ArrayList<>())
                        .add(new FunctionalDataRestriction(restriction, funcSupers, null, val.asLiteral(), expectedRanges));
                }
            });
        });
        if (restrIndex.isEmpty()) return;

        Map<Resource, Set<Resource>> superClasses = new HashMap<>();
        Set<Resource> candidateClasses = new HashSet<>();
        model.listSubjectsWithProperty(RDF.type, OWL2.Class).forEachRemaining(candidateClasses::add);
        model.listStatements(null, RDFS.subClassOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                candidateClasses.add(st.getSubject());
                superClasses.computeIfAbsent(st.getSubject(), k -> new HashSet<>()).add(st.getObject().asResource());
            }
        });
        model.listStatements(null, OWL2.equivalentClass, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                Resource left = st.getSubject();
                Resource right = st.getObject().asResource();
                candidateClasses.add(left);
                candidateClasses.add(right);
                superClasses.computeIfAbsent(left, k -> new HashSet<>()).add(right);
                superClasses.computeIfAbsent(right, k -> new HashSet<>()).add(left);
            }
        });
        model.listStatements(null, OWL2.intersectionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = ShaclEntailmentEngine.safeResourceList(model, st.getObject());
            if (!members.isEmpty()) {
                candidateClasses.add(st.getSubject());
                superClasses.computeIfAbsent(st.getSubject(), k -> new HashSet<>()).addAll(members);
            }
        });
        for (Property unionPred : List.of(OWL2.unionOf, OWL2.disjointUnionOf)) {
            model.listStatements(null, unionPred, (RDFNode) null).forEachRemaining(st -> {
                List<Resource> members = ShaclEntailmentEngine.safeResourceList(model, st.getObject());
                for (Resource member : members) {
                    candidateClasses.add(member);
                    superClasses.computeIfAbsent(member, k -> new HashSet<>()).add(st.getSubject());
                }
            });
        }
        // Domain subsumption: any existence-entailing restriction on p is subsumed by rdfs:domain of p and its super-properties
        model.listStatements(null, OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isURIResource()) return;
            Resource restr = st.getSubject();
            if (!restrictionEntailsExistence(model, restr)) return;
            String pUri = st.getObject().asResource().getURI();
            for (String supP : superPropClosure.getOrDefault(pUri, Set.of(pUri))) {
                model.listObjectsOfProperty(model.createResource(supP), RDFS.domain).forEachRemaining(domNode -> {
                    if (domNode.isResource()) {
                        Resource dom = domNode.asResource();
                        candidateClasses.add(restr);
                        candidateClasses.add(dom);
                        superClasses.computeIfAbsent(restr, k -> new HashSet<>()).add(dom);
                    }
                });
            }
        });
        ShaclEntailmentEngine.closeTransitively(superClasses);

        for (Resource cls : candidateClasses) {
            if (OWL2.Nothing.equals(cls)) continue;
            Set<Resource> entailed = new HashSet<>(superClasses.getOrDefault(cls, Set.of()));
            entailed.add(cls);
            Map<String, List<ResolvedDatatype>> rangesByFp = new HashMap<>();
            Map<String, List<Literal>> valuesByFp = new HashMap<>();
            Map<String, Integer> constraintCountByFp = new HashMap<>();
            for (Resource sup : entailed) {
                List<FunctionalDataRestriction> fdrs = restrIndex.get(sup);
                if (fdrs == null) continue;
                for (FunctionalDataRestriction fdr : fdrs) {
                    for (String fp : fdr.functionalSuperProps()) {
                        constraintCountByFp.merge(fp, 1, Integer::sum);
                        List<ResolvedDatatype> fpRanges = rangesByFp.computeIfAbsent(fp, k -> new ArrayList<>());
                        if (fdr.rangeSpec() != null) fpRanges.add(fdr.rangeSpec());
                        if (!fdr.propEffectiveRanges().isEmpty()) fpRanges.addAll(fdr.propEffectiveRanges());
                        if (fdr.hasValueLiteral() != null) {
                            valuesByFp.computeIfAbsent(fp, k -> new ArrayList<>()).add(fdr.hasValueLiteral());
                        }
                    }
                }
            }
            for (var entry : constraintCountByFp.entrySet()) {
                if (entry.getValue() < 2) continue;
                String fp = entry.getKey();
                List<ResolvedDatatype> ranges = rangesByFp.getOrDefault(fp, List.of());
                List<Literal> values = valuesByFp.getOrDefault(fp, List.of());
                ResolvedDatatype merged = ranges.isEmpty() ? null : ResolvedDatatype.merge(ranges);
                boolean clash = merged != null && isUnsatisfiableDatatype(merged);
                if (!clash && values.size() >= 2) {
                    Literal first = values.getFirst();
                    for (int i = 1; i < values.size(); i++) {
                        if (!OwlDatatypeSemantics.areLiteralsValueEqual(first.asNode(), values.get(i).asNode())) {
                            clash = true;
                            break;
                        }
                    }
                }
                if (!clash && merged != null && !values.isEmpty()) {
                    for (Literal lit : values) {
                        String actualDt = !lit.getLanguage().isBlank()
                            ? RDF.dtLangString.getURI()
                            : (lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI());
                        if (!ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, actualDt, merged)) {
                            clash = true;
                            break;
                        }
                    }
                }
                if (clash) {
                    emptyRestrictions.add(cls);
                    break;
                }
            }
        }
    }

    private static Map<Resource, String> buildSameAsRepresentatives(Model closed) {
        Map<Resource, Set<Resource>> adj = new HashMap<>();
        closed.listStatements(null, OWL2.sameAs, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isResource()) return;
            Resource a = st.getSubject();
            Resource b = st.getObject().asResource();
            if (a.equals(b)) return;
            adj.computeIfAbsent(a, k -> new HashSet<>()).add(b);
            adj.computeIfAbsent(b, k -> new HashSet<>()).add(a);
        });
        Map<Resource, String> repMap = new HashMap<>();
        Set<Resource> visited = new HashSet<>();
        for (Resource start : adj.keySet()) {
            if (!visited.add(start)) continue;
            List<Resource> comp = new ArrayList<>();
            Deque<Resource> queue = new ArrayDeque<>();
            queue.add(start);
            String minLabel = resourceLabel(start);
            while (!queue.isEmpty()) {
                Resource cur = queue.removeFirst();
                comp.add(cur);
                String lbl = resourceLabel(cur);
                if (lbl.compareTo(minLabel) < 0) minLabel = lbl;
                for (Resource nxt : adj.getOrDefault(cur, Set.of())) {
                    if (visited.add(nxt)) queue.addLast(nxt);
                }
            }
            for (Resource member : comp) {
                repMap.put(member, minLabel);
            }
        }
        return repMap;
    }

    private static String resourceLabel(Resource res) {
        return res.isURIResource() ? res.getURI() : res.toString();
    }

    private static void checkAboxFunctionalDataClashes(
        Model closed,
        Map<String, Set<String>> closedSuperProps,
        Set<String> errors
    ) {
        Set<String> functionalProps = new HashSet<>();
        closed.listSubjectsWithProperty(RDF.type, OWL2.FunctionalProperty).forEachRemaining(r -> {
            if (r.isURIResource() && !isAnnotationOnlyProperty(closed, r.getURI(), closedSuperProps)) {
                functionalProps.add(r.getURI());
            }
        });
        if (functionalProps.isEmpty()) return;

        Map<Resource, String> repKeyByNode = buildSameAsRepresentatives(closed);
        Map<String, List<Literal>> valuesByRepAndProp = new HashMap<>();
        closed.listStatements().forEachRemaining(st -> {
            if (!st.getObject().isLiteral()) return;
            String predUri = st.getPredicate().getURI();
            Set<String> lineage = closedSuperProps.getOrDefault(predUri, Set.of(predUri));
            Literal lit = st.getObject().asLiteral();
            for (String sup : lineage) {
                if (!functionalProps.contains(sup)) continue;
                String rep = repKeyByNode.getOrDefault(st.getSubject(), resourceLabel(st.getSubject()));
                valuesByRepAndProp.computeIfAbsent(rep + "\0" + sup, k -> new ArrayList<>()).add(lit);
            }
        });

        for (var entry : valuesByRepAndProp.entrySet()) {
            List<Literal> literals = entry.getValue();
            if (literals.size() < 2) continue;
            Literal first = literals.getFirst();
            for (int i = 1; i < literals.size(); i++) {
                Literal other = literals.get(i);
                if (!OwlDatatypeSemantics.areLiteralsValueEqual(first.asNode(), other.asNode())) {
                    int sep = entry.getKey().indexOf('\0');
                    String rep = entry.getKey().substring(0, sep);
                    String fp = entry.getKey().substring(sep + 1);
                    errors.add("Functional datatype property violation on <" + fp + "> for individual <" + rep
                        + ">: conflicting values '" + first.getLexicalForm() + "' and '" + other.getLexicalForm() + "'");
                    break;
                }
            }
        }
    }

    private static void checkIrreflexiveAndAsymmetricIntegrity(Model closed, Set<String> errors) {
        Set<String> irreflexive = new LinkedHashSet<>();
        Set<String> asymmetric = new LinkedHashSet<>();
        Set<String> transitive = new LinkedHashSet<>();
        Set<String> reflexive = new LinkedHashSet<>();
        closed.listSubjectsWithProperty(RDF.type, OWL2.IrreflexiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) irreflexive.add(r.getURI()); });
        closed.listSubjectsWithProperty(RDF.type, OWL2.AsymmetricProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) asymmetric.add(r.getURI()); });
        if (irreflexive.isEmpty() && asymmetric.isEmpty()) return;
        closed.listSubjectsWithProperty(RDF.type, OWL2.TransitiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) transitive.add(r.getURI()); });
        closed.listSubjectsWithProperty(RDF.type, OWL2.ReflexiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) reflexive.add(r.getURI()); });

        RdfCanonicalizer.PropertyRelationClosure rel = RdfCanonicalizer.computePropertyRelationClosure(closed);
        Map<Resource, String> repMap = buildSameAsRepresentatives(closed);

        Set<String> constrainedSupers = new LinkedHashSet<>(irreflexive);
        constrainedSupers.addAll(asymmetric);

        // Under OWL 2 Direct Semantics (non-empty domain), ReflexiveProperty cannot subsume Irreflexive/Asymmetric
        for (String rp : reflexive) {
            Set<String> implied = new LinkedHashSet<>(rel.forwardOf(rp));
            implied.addAll(rel.inverseOf(rp));
            for (String target : implied) {
                if (constrainedSupers.contains(target)) {
                    errors.add("Reflexive property <" + rp + "> contradicts irreflexive/asymmetric property <" + target + ">");
                }
            }
        }

        Set<String> transitiveRelevant = new LinkedHashSet<>();
        for (String t : transitive) {
            if (rel.forwardOf(t).stream().anyMatch(constrainedSupers::contains)
                || rel.inverseOf(t).stream().anyMatch(constrainedSupers::contains)) {
                transitiveRelevant.add(t);
            }
        }

        Set<String> targetProps = new LinkedHashSet<>(constrainedSupers);
        targetProps.addAll(transitiveRelevant);

        Set<String> relevantPredicates = new HashSet<>(targetProps);
        for (String prop : rel.allKnownProperties()) {
            if (rel.forwardOf(prop).stream().anyMatch(targetProps::contains)
                || rel.inverseOf(prop).stream().anyMatch(targetProps::contains)) {
                relevantPredicates.add(prop);
            }
        }

        Map<String, Set<String>> edgesByProp = new HashMap<>();
        Map<String, Map<String, Set<String>>> transAdj = new HashMap<>();

        closed.listStatements().forEachRemaining(st -> {
            String predUri = st.getPredicate().getURI();
            if (!relevantPredicates.contains(predUri)) return;
            if (!st.getObject().isResource()) return;
            String sRep = repMap.getOrDefault(st.getSubject(), resourceLabel(st.getSubject()));
            Resource objRes = st.getObject().asResource();
            String oRep = repMap.getOrDefault(objRes, resourceLabel(objRes));

            for (String fwd : rel.forwardOf(predUri)) {
                if (constrainedSupers.contains(fwd)) {
                    edgesByProp.computeIfAbsent(fwd, k -> new LinkedHashSet<>()).add(sRep + "\0" + oRep);
                }
                if (transitiveRelevant.contains(fwd)) {
                    transAdj.computeIfAbsent(fwd, k -> new HashMap<>())
                        .computeIfAbsent(sRep, k -> new HashSet<>())
                        .add(oRep);
                }
            }
            for (String inv : rel.inverseOf(predUri)) {
                if (constrainedSupers.contains(inv)) {
                    edgesByProp.computeIfAbsent(inv, k -> new LinkedHashSet<>()).add(oRep + "\0" + sRep);
                }
                if (transitiveRelevant.contains(inv)) {
                    transAdj.computeIfAbsent(inv, k -> new HashMap<>())
                        .computeIfAbsent(oRep, k -> new HashSet<>())
                        .add(sRep);
                }
            }
        });

        for (var entry : transAdj.entrySet()) {
            String transProp = entry.getKey();
            Map<String, Set<String>> adj = entry.getValue();
            for (String start : adj.keySet()) {
                Set<String> reachable = new HashSet<>();
                Deque<String> queue = new ArrayDeque<>();
                for (String next : adj.getOrDefault(start, Set.of())) {
                    if (reachable.add(next)) queue.addLast(next);
                }
                while (!queue.isEmpty()) {
                    String cur = queue.removeFirst();
                    for (String next : adj.getOrDefault(cur, Set.of())) {
                        if (reachable.add(next)) queue.addLast(next);
                    }
                }
                for (String dest : reachable) {
                    for (String fwd : rel.forwardOf(transProp)) {
                        if (constrainedSupers.contains(fwd)) {
                            edgesByProp.computeIfAbsent(fwd, k -> new LinkedHashSet<>()).add(start + "\0" + dest);
                        }
                    }
                    for (String inv : rel.inverseOf(transProp)) {
                        if (constrainedSupers.contains(inv)) {
                            edgesByProp.computeIfAbsent(inv, k -> new LinkedHashSet<>()).add(dest + "\0" + start);
                        }
                    }
                }
            }
        }

        for (String irrUri : irreflexive) {
            for (String edge : edgesByProp.getOrDefault(irrUri, Set.of())) {
                int sep = edge.indexOf('\0');
                String sRep = edge.substring(0, sep);
                String oRep = edge.substring(sep + 1);
                if (sRep.equals(oRep)) {
                    errors.add("Irreflexive property self-loop on <" + sRep + "> (<" + irrUri + ">)");
                }
            }
        }
        for (String asymUri : asymmetric) {
            Set<String> directedPairs = edgesByProp.getOrDefault(asymUri, Set.of());
            for (String edge : directedPairs) {
                int sep = edge.indexOf('\0');
                String sRep = edge.substring(0, sep);
                String oRep = edge.substring(sep + 1);
                if (sRep.equals(oRep)) {
                    errors.add("Asymmetric property self-loop on <" + sRep + "> (<" + asymUri + ">)");
                } else if (directedPairs.contains(oRep + "\0" + sRep)) {
                    errors.add("Asymmetric property reciprocal assertion between <" + sRep + "> and <" + oRep + "> (<" + asymUri + ">)");
                }
            }
        }
    }

    private static void checkDataAllValuesFrom(Model closed, Set<String> errors) {
        closed.listStatements(null, OWL2.allValuesFrom, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isResource()) return;
            Resource restriction = st.getSubject();
            Statement onPropStmt = closed.getProperty(restriction, OWL2.onProperty);
            if (onPropStmt == null || !onPropStmt.getObject().isURIResource()) return;
            Resource propRes = onPropStmt.getObject().asResource();
            boolean dtCtx = closed.contains(propRes, RDF.type, OWL2.DatatypeProperty)
                || OwlDatatypeSemantics.isDatatypeResource(st.getObject().asResource())
                || closed.contains(st.getObject().asResource(), OWL2.onDatatype, (RDFNode) null)
                || closed.contains(st.getObject().asResource(), OWL2.datatypeComplementOf, (RDFNode) null);
            ResolvedDatatype fillerDt = ShaclEntailmentEngine.resolveDatatypeRange(closed, st.getObject().asResource(), new HashSet<>(), dtCtx);
            if (fillerDt == null) return;
            Property onProp = closed.createProperty(propRes.getURI());
            closed.listSubjectsWithProperty(RDF.type, restriction).forEachRemaining(ind ->
                closed.listObjectsOfProperty(ind, onProp).forEachRemaining(val -> {
                    if (!val.isLiteral()) return;
                    Literal lit = val.asLiteral();
                    String actualDt = !lit.getLanguage().isBlank()
                        ? RDF.dtLangString.getURI()
                        : (lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI());
                    if (!ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, actualDt, fillerDt)) {
                        String facetNote = fillerDt.facets().isEmpty() ? "" : " (or its facet restrictions)";
                        errors.add("DataAllValuesFrom mismatch on <" + onProp.getURI()
                            + ">: literal '" + lit.getLexicalForm() + "'^^<" + actualDt
                            + "> is incompatible with restriction range " + fillerDt.describe() + facetNote);
                    }
                })
            );
        });
    }

    private static boolean hasDatatypeAllValuesFrom(Model model) {
        var it = model.listStatements(null, OWL2.allValuesFrom, (RDFNode) null);
        while (it.hasNext()) {
            Statement st = it.next();
            if (!st.getObject().isResource()) continue;
            Resource obj = st.getObject().asResource();
            if (OwlDatatypeSemantics.isDatatypeResource(obj)
                || model.contains(obj, OWL2.onDatatype, (RDFNode) null)
                || model.contains(obj, OWL2.datatypeComplementOf, (RDFNode) null)
                || model.contains(obj, RDF.type, RDFS.Datatype)) {
                return true;
            }
            Statement onPropStmt = model.getProperty(st.getSubject(), OWL2.onProperty);
            if (onPropStmt != null && onPropStmt.getObject().isURIResource()
                && model.contains(onPropStmt.getObject().asResource(), RDF.type, OWL2.DatatypeProperty)) {
                return true;
            }
        }
        return false;
    }

    private static DatatypeAndIntegrityScan checkDatatypeAndElIntegrity(Model model) {
        Set<String> errors = new LinkedHashSet<>();
        DatatypeSatisfiabilityChecker.checkMalformedOwlRdfSyntax(model, errors);
        errors.addAll(OntologyImportService.findNonSimplePropertyViolations(model));
        Set<String> unsatisfiableNamedClasses = new TreeSet<>();
        Set<Resource> unsatisfiableNamedResources = new HashSet<>();
        Map<String, Set<String>> superPropClosure = RdfCanonicalizer.computeSuperPropertyClosure(model);
        var effectiveRangesOf = buildEffectiveDatatypeRanges(model, superPropClosure);

        String botObjUri = OWL2.bottomObjectProperty.getURI();
        String botDataUri = OWL2.bottomDataProperty.getURI();
        model.listStatements().forEachRemaining(st -> {
            String predUri = st.getPredicate().getURI();
            Set<String> predSupers = superPropClosure.getOrDefault(predUri, Set.of(predUri));
            if (predSupers.contains(botObjUri) || predSupers.contains(botDataUri)) {
                errors.add("Assertion on unsatisfiable bottom property <" + predUri + ">");
            }
            if (!st.getObject().isLiteral()) return;
            Literal lit = st.getObject().asLiteral();
            RDFDatatype dt = lit.getDatatype();
            if (dt != null && dt.getURI() != null) {
                String dtUri = dt.getURI();
                if (OwlDatatypeSemantics.OWL_REAL.equals(dtUri)) {
                    errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                        + "> on predicate <" + predUri + ">: owl:real has an empty lexical space");
                    return;
                } else if (OwlDatatypeSemantics.OWL_RATIONAL.equals(dtUri)) {
                    if (!OwlDatatypeSemantics.isValidOwlRationalLexical(lit.getLexicalForm())) {
                        errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                            + "> on predicate <" + predUri + ">");
                        return;
                    }
                } else if (OwlDatatypeSemantics.RDF_PLAIN_LITERAL.equals(dtUri)) {
                    if (!OwlDatatypeSemantics.isValidPlainLiteralLexical(lit.getLexicalForm())) {
                        errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                            + "> on predicate <" + predUri + ">");
                        return;
                    }
                } else if (RDF.dtXMLLiteral.getURI().equals(dtUri)) {
                    if (!OwlDatatypeSemantics.isValidXmlLiteralLexical(lit.getLexicalForm())) {
                        errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                            + "> on predicate <" + predUri + ">");
                        return;
                    }
                } else if (OwlDatatypeSemantics.XSD_DATE_TIME_STAMP.equals(dtUri)) {
                    if (!OwlDatatypeSemantics.isValidDateTimeStampLexical(lit.getLexicalForm())) {
                        errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                            + "> on predicate <" + predUri + ">");
                        return;
                    }
                } else if (XSD.time.getURI().equals(dtUri)) {
                    if (!OwlDatatypeSemantics.isValidXsdTimeLexical(lit.getLexicalForm())) {
                        errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                            + "> on predicate <" + predUri + ">");
                        return;
                    }
                } else if (dtUri.startsWith(XSD.NS)) {
                    if (!dt.isValid(lit.getLexicalForm())) {
                        errors.add("Ill-typed literal '" + lit.getLexicalForm() + "'^^<" + dtUri
                            + "> on predicate <" + predUri + ">");
                        return;
                    }
                }
            }
            List<ResolvedDatatype> expectedRanges = effectiveRangesOf.apply(predUri);
            if (!expectedRanges.isEmpty()) {
                String actualDt = !lit.getLanguage().isBlank()
                    ? RDF.dtLangString.getURI()
                    : (dt != null && dt.getURI() != null ? dt.getURI() : XSD.xstring.getURI());
                for (ResolvedDatatype rangeSpec : expectedRanges) {
                    if (!ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, actualDt, rangeSpec)) {
                        String facetNote = rangeSpec.facets().isEmpty() ? "" : " (or its facet restrictions)";
                        errors.add("Datatype range mismatch on <" + predUri
                            + ">: literal '" + lit.getLexicalForm() + "'^^<" + actualDt
                            + "> is incompatible with declared range " + rangeSpec.describe() + facetNote);
                    }
                }
            }
        });

        // Check TBox DataSomeValuesFrom / DataHasValue, FunctionalDataProperty clashes,
        // and duplicate members in owl:AllDifferent / owl:AllDisjointClasses / self-different / self-disjoint.
        Set<Resource> emptyRestrictions = new HashSet<>();
        checkTboxDatatypeRestrictions(model, superPropClosure, effectiveRangesOf, emptyRestrictions);
        checkTboxFunctionalDataClashes(model, superPropClosure, effectiveRangesOf, emptyRestrictions);
        checkSelfAndDuplicateDisjointness(model, emptyRestrictions, errors);

        boolean hasNegativeAssertions = model.contains(null, RDF.type, OWL2.NegativePropertyAssertion)
            || model.contains(null, OWL2.sourceIndividual, (RDFNode) null);
        boolean hasKeys = model.contains(null, OWL2.hasKey, (RDFNode) null);
        boolean hasSameAs = model.contains(null, OWL2.sameAs, (RDFNode) null);
        boolean hasFunctionalProps = model.contains(null, RDF.type, OWL2.FunctionalProperty);
        boolean hasInverseFunctionalProps = model.contains(null, RDF.type, OWL2.InverseFunctionalProperty);
        boolean hasIrreflexiveProps = model.contains(null, RDF.type, OWL2.IrreflexiveProperty);
        boolean hasAsymmetricProps = model.contains(null, RDF.type, OWL2.AsymmetricProperty);
        boolean hasDisjointProps = model.contains(null, OWL2.propertyDisjointWith, (RDFNode) null)
            || model.contains(null, RDF.type, OWL2.AllDisjointProperties);
        boolean hasBottomProps = model.contains(null, null, OWL2.bottomObjectProperty)
            || model.contains(OWL2.bottomObjectProperty, null, (RDFNode) null)
            || model.contains(null, null, OWL2.bottomDataProperty)
            || model.contains(OWL2.bottomDataProperty, null, (RDFNode) null);
        boolean hasMaxCardOne = model.contains(null, OWL2.maxCardinality, (RDFNode) null)
            || model.contains(null, OWL2.maxQualifiedCardinality, (RDFNode) null)
            || model.contains(null, OWL2.cardinality, (RDFNode) null)
            || model.contains(null, OWL2.qualifiedCardinality, (RDFNode) null);
        boolean hasDataAllValues = hasDatatypeAllValuesFrom(model);

        if (!emptyRestrictions.isEmpty() || hasNegativeAssertions || hasKeys || hasSameAs
            || hasFunctionalProps || hasInverseFunctionalProps || hasIrreflexiveProps
            || hasAsymmetricProps || hasDisjointProps || hasBottomProps || hasMaxCardOne || hasDataAllValues) {
            Model closed = materializeShaclEntailments(model);
            if (hasBottomProps) {
                if (closed.contains(null, OWL2.bottomObjectProperty, (RDFNode) null)) {
                    errors.add("Entailed assertion on unsatisfiable bottom property <" + botObjUri + ">");
                }
                if (closed.contains(null, OWL2.bottomDataProperty, (RDFNode) null)) {
                    errors.add("Entailed assertion on unsatisfiable bottom property <" + botDataUri + ">");
                }
            }
            Map<String, Set<String>> closedSuperProps = (hasSameAs || hasFunctionalProps || hasInverseFunctionalProps || hasMaxCardOne)
                ? RdfCanonicalizer.computeSuperPropertyClosure(closed)
                : superPropClosure;
            if (hasSameAs) {
                var closedEffectiveRangesOf = buildEffectiveDatatypeRanges(closed, closedSuperProps);
                checkLiteralDatatypeRanges(closed, closedEffectiveRangesOf, errors);
                checkTboxDatatypeRestrictions(closed, closedSuperProps, closedEffectiveRangesOf, emptyRestrictions);
                checkTboxFunctionalDataClashes(closed, closedSuperProps, closedEffectiveRangesOf, emptyRestrictions);
            } else if (hasKeys || hasFunctionalProps || hasInverseFunctionalProps || hasMaxCardOne) {
                checkLiteralDatatypeRanges(closed, effectiveRangesOf, errors);
            }
            if (hasDataAllValues) {
                checkDataAllValuesFrom(closed, errors);
            }
            if (hasFunctionalProps || closed.contains(null, RDF.type, OWL2.FunctionalProperty)) {
                checkAboxFunctionalDataClashes(closed, closedSuperProps, errors);
            }
            if (!emptyRestrictions.isEmpty()) {
                Set<Resource> unsatExprs = propagateUnsatExpressions(
                    hasSameAs ? closed : model, emptyRestrictions, closedSuperProps
                );
                for (Resource expr : unsatExprs) {
                    if (OWL2.Thing.equals(expr)) {
                        errors.add("owl:Thing is subsumed by an unsatisfiable datatype restriction.");
                    } else if (expr.isURIResource() && !OWL2.Nothing.equals(expr)) {
                        unsatisfiableNamedClasses.add("Unsatisfiable class: " + expr.getURI());
                        unsatisfiableNamedResources.add(expr);
                    } else if (expr.isAnon() && !emptyRestrictions.contains(expr)) {
                        emptyRestrictions.add(expr);
                    }
                }
                for (Resource expr : unsatExprs) {
                    if (closed.contains(null, RDF.type, expr)) {
                        errors.add("Instance asserted for unsatisfiable class " + expr);
                        break;
                    }
                }
            }
            if (hasNegativeAssertions) {
                checkNegativePropertyAssertions(closed, errors);
            }
            if (hasKeys || hasSameAs || hasFunctionalProps || hasInverseFunctionalProps || hasMaxCardOne
                || closed.contains(null, OWL2.sameAs, (RDFNode) null)) {
                checkHasKeyIntegrity(closed, errors);
            }
            if (hasIrreflexiveProps || hasAsymmetricProps
                || closed.contains(null, RDF.type, OWL2.IrreflexiveProperty)
                || closed.contains(null, RDF.type, OWL2.AsymmetricProperty)) {
                checkIrreflexiveAndAsymmetricIntegrity(closed, errors);
            }
            if (hasDisjointProps) {
                checkDisjointPropertyIntegrity(closed, errors);
            }
            if (hasMaxCardOne) {
                checkZeroCardinalityIntegrity(closed, errors);
            }
        }
        return new DatatypeAndIntegrityScan(
            List.copyOf(errors),
            unsatisfiableNamedClasses,
            Set.copyOf(emptyRestrictions),
            Set.copyOf(unsatisfiableNamedResources)
        );
    }

    private static Set<Resource> propagateUnsatExpressions(
        Model model, Set<Resource> seeds, Map<String, Set<String>> superPropClosure
    ) {
        if (seeds.isEmpty()) return Set.of();
        Map<Resource, Set<Resource>> subExprs = new HashMap<>();
        model.listStatements(null, RDFS.subClassOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                subExprs.computeIfAbsent(st.getObject().asResource(), k -> new HashSet<>()).add(st.getSubject());
            }
        });
        model.listStatements(null, OWL2.equivalentClass, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                subExprs.computeIfAbsent(st.getObject().asResource(), k -> new HashSet<>()).add(st.getSubject());
                subExprs.computeIfAbsent(st.getSubject(), k -> new HashSet<>()).add(st.getObject().asResource());
            }
        });
        model.listStatements(null, OWL2.intersectionOf, (RDFNode) null).forEachRemaining(st -> {
            for (Resource member : ShaclEntailmentEngine.safeResourceList(model, st.getObject())) {
                subExprs.computeIfAbsent(member, k -> new HashSet<>()).add(st.getSubject());
            }
        });
        // Nested ObjectSomeValuesFrom: if filler C <= owl:Nothing, then (exists r.C) <= owl:Nothing
        model.listStatements(null, OWL2.someValuesFrom, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                subExprs.computeIfAbsent(st.getObject().asResource(), k -> new HashSet<>()).add(st.getSubject());
            }
        });
        // Index restrictions per property (including super-properties) for domain/range propagation
        Map<String, Set<Resource>> existentialRestrByProp = new HashMap<>();
        model.listStatements(null, OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isURIResource()) return;
            Resource restr = st.getSubject();
            if (model.contains(restr, OWL2.someValuesFrom, (RDFNode) null)
                || model.contains(restr, OWL2.hasValue, (RDFNode) null)
                || model.contains(restr, OWL2.hasSelf, (RDFNode) null)) {
                String propUri = st.getObject().asResource().getURI();
                for (String sup : superPropClosure.getOrDefault(propUri, Set.of(propUri))) {
                    existentialRestrByProp.computeIfAbsent(sup, k -> new HashSet<>()).add(restr);
                }
            }
        });
        for (Property domOrRange : List.of(RDFS.domain, RDFS.range)) {
            model.listStatements(null, domOrRange, (RDFNode) null).forEachRemaining(st -> {
                if (!st.getSubject().isURIResource() || !st.getObject().isResource()) return;
                Set<Resource> restrs = existentialRestrByProp.get(st.getSubject().getURI());
                if (restrs != null && !restrs.isEmpty()) {
                    subExprs.computeIfAbsent(st.getObject().asResource(), k -> new HashSet<>()).addAll(restrs);
                }
            });
        }
        List<Map.Entry<Resource, List<Resource>>> unions = new ArrayList<>();
        for (Property unionPred : List.of(OWL2.unionOf, OWL2.disjointUnionOf)) {
            model.listStatements(null, unionPred, (RDFNode) null).forEachRemaining(st -> {
                List<Resource> members = ShaclEntailmentEngine.safeResourceList(model, st.getObject());
                if (!members.isEmpty()) unions.add(Map.entry(st.getSubject(), members));
            });
        }
        Set<Resource> unsat = new HashSet<>(seeds);
        Deque<Resource> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            for (Resource sub : subExprs.getOrDefault(cur, Set.of())) {
                if (unsat.add(sub)) queue.addLast(sub);
            }
            for (var union : unions) {
                if (!unsat.contains(union.getKey()) && unsat.containsAll(union.getValue())) {
                    if (unsat.add(union.getKey())) queue.addLast(union.getKey());
                }
            }
        }
        return unsat;
    }

    private static void checkNegativePropertyAssertions(Model closed, Set<String> errors) {
        Set<Resource> npas = new HashSet<>();
        closed.listSubjectsWithProperty(RDF.type, OWL2.NegativePropertyAssertion).forEachRemaining(npas::add);
        closed.listSubjectsWithProperty(OWL2.sourceIndividual).forEachRemaining(npas::add);
        if (npas.isEmpty()) return;

        RdfCanonicalizer.PropertyRelationClosure propRel = RdfCanonicalizer.computePropertyRelationClosure(closed);
        Set<String> effectiveReflexiveProps = new HashSet<>();
        closed.listSubjectsWithProperty(RDF.type, OWL2.ReflexiveProperty).forEachRemaining(r -> {
            if (r.isURIResource()) {
                effectiveReflexiveProps.addAll(propRel.forwardOf(r.getURI()));
                effectiveReflexiveProps.addAll(propRel.inverseOf(r.getURI()));
            }
        });
        Set<String> effectiveTopObjProps = new HashSet<>(propRel.forwardOf(OWL2.topObjectProperty.getURI()));
        effectiveTopObjProps.addAll(propRel.inverseOf(OWL2.topObjectProperty.getURI()));
        Set<String> effectiveTopDataProps = new HashSet<>(propRel.forwardOf(OWL2.topDataProperty.getURI()));

        for (Resource npa : npas) {
            Statement srcStmt = closed.getProperty(npa, OWL2.sourceIndividual);
            Statement propStmt = closed.getProperty(npa, OWL2.assertionProperty);
            if (srcStmt == null || !srcStmt.getObject().isResource() || propStmt == null || !propStmt.getObject().isURIResource()) {
                continue;
            }
            Resource src = srcStmt.getObject().asResource();
            Property prop = closed.createProperty(propStmt.getObject().asResource().getURI());
            Statement tgtIndStmt = closed.getProperty(npa, OWL2.targetIndividual);
            if (tgtIndStmt != null && tgtIndStmt.getObject().isResource()) {
                Resource tgt = tgtIndStmt.getObject().asResource();
                boolean topObjHit = effectiveTopObjProps.contains(prop.getURI());
                boolean reflexiveHit = effectiveReflexiveProps.contains(prop.getURI())
                    && (src.equals(tgt) || closed.contains(src, OWL2.sameAs, tgt));
                if (topObjHit || reflexiveHit || closed.contains(src, prop, tgt)) {
                    errors.add("NegativeObjectPropertyAssertion contradicted on <" + prop.getURI() + ">");
                }
            }
            Statement tgtValStmt = closed.getProperty(npa, OWL2.targetValue);
            if (tgtValStmt != null && tgtValStmt.getObject().isLiteral()) {
                RDFNode forbidden = tgtValStmt.getObject();
                if (effectiveTopDataProps.contains(prop.getURI())
                    && OwlDatatypeSemantics.isLiteralLexicallyValid(forbidden.asLiteral())) {
                    errors.add("NegativeDataPropertyAssertion contradicted on <" + prop.getURI() + ">");
                } else {
                    closed.listObjectsOfProperty(src, prop).forEachRemaining(actual -> {
                        if (actual.isLiteral() && ShaclEntailmentEngine.nodesValueEqual(actual.asNode(), forbidden.asNode())) {
                            errors.add("NegativeDataPropertyAssertion contradicted on <" + prop.getURI() + ">");
                        }
                    });
                }
            }
        }
    }

    private static void checkHasKeyIntegrity(Model closed, Set<String> errors) {
        closed.listStatements(null, OWL2.differentFrom, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource() && closed.contains(st.getSubject(), OWL2.sameAs, st.getObject().asResource())) {
                errors.add("Entailed owl:sameAs contradicts owl:differentFrom declaration");
            }
        });
        closed.listSubjectsWithProperty(RDF.type, OWL2.AllDifferent).forEachRemaining(ad -> {
            for (Property listPred : List.of(OWL2.distinctMembers, OWL2.members)) {
                Statement listStmt = closed.getProperty(ad, listPred);
                if (listStmt == null) continue;
                List<Resource> members = ShaclEntailmentEngine.safeResourceList(closed, listStmt.getObject());
                for (int i = 0; i < members.size(); i++) {
                    for (int j = i + 1; j < members.size(); j++) {
                        if (members.get(i).equals(members.get(j))
                            || closed.contains(members.get(i), OWL2.sameAs, members.get(j))) {
                            errors.add("Entailed owl:sameAs contradicts owl:AllDifferent declaration");
                            return;
                        }
                    }
                }
            }
        });
        List<Resource[]> disjointPairs = new ArrayList<>();
        closed.listStatements(null, OWL2.disjointWith, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                disjointPairs.add(new Resource[]{st.getSubject(), st.getObject().asResource()});
            }
        });
        closed.listStatements(null, OWL2.complementOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                disjointPairs.add(new Resource[]{st.getSubject(), st.getObject().asResource()});
            }
        });
        closed.listSubjectsWithProperty(RDF.type, OWL2.AllDisjointClasses).forEachRemaining(adc -> {
            Statement membersStmt = closed.getProperty(adc, OWL2.members);
            if (membersStmt == null) return;
            List<Resource> members = ShaclEntailmentEngine.safeResourceList(closed, membersStmt.getObject());
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    disjointPairs.add(new Resource[]{members.get(i), members.get(j)});
                }
            }
        });
        closed.listStatements(null, OWL2.disjointUnionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = ShaclEntailmentEngine.safeResourceList(closed, st.getObject());
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    disjointPairs.add(new Resource[]{members.get(i), members.get(j)});
                }
            }
        });
        for (Resource[] pair : disjointPairs) {
            Resource c1 = pair[0];
            Resource c2 = pair[1];
            closed.listSubjectsWithProperty(RDF.type, c1).forEachRemaining(ind -> {
                if (closed.contains(ind, RDF.type, c2)) {
                    errors.add("OWL identity closure merged individuals across disjoint classes");
                }
            });
        }
    }

    private static void checkSelfAndDuplicateDisjointness(Model model, Set<Resource> emptyRestrictions, Set<String> errors) {
        model.listStatements(null, OWL2.differentFrom, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource() && st.getSubject().equals(st.getObject().asResource())) {
                errors.add("Self-contradictory owl:differentFrom on " + st.getSubject());
            }
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.AllDifferent).forEachRemaining(ad -> {
            for (Property listPred : List.of(OWL2.distinctMembers, OWL2.members)) {
                Statement listStmt = model.getProperty(ad, listPred);
                if (listStmt == null) continue;
                List<Resource> members = ShaclEntailmentEngine.safeResourceList(model, listStmt.getObject());
                Set<Resource> seen = new HashSet<>();
                for (Resource m : members) {
                    if (!seen.add(m)) {
                        errors.add("Duplicate member in owl:AllDifferent implies individual is different from itself: " + m);
                    }
                }
            }
        });
        model.listStatements(null, OWL2.disjointWith, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource() && st.getSubject().equals(st.getObject().asResource())) {
                emptyRestrictions.add(st.getSubject());
            }
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.AllDisjointClasses).forEachRemaining(adc -> {
            Statement membersStmt = model.getProperty(adc, OWL2.members);
            if (membersStmt == null) return;
            List<Resource> members = ShaclEntailmentEngine.safeResourceList(model, membersStmt.getObject());
            Set<Resource> seen = new HashSet<>();
            for (Resource m : members) {
                if (!seen.add(m)) {
                    emptyRestrictions.add(m);
                }
            }
        });
        model.listStatements(null, OWL2.disjointUnionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = ShaclEntailmentEngine.safeResourceList(model, st.getObject());
            Set<Resource> seen = new HashSet<>();
            for (Resource m : members) {
                if (!seen.add(m)) {
                    emptyRestrictions.add(m);
                }
            }
        });
    }

    private static void checkDisjointPropertyIntegrity(Model closed, Set<String> errors) {
        List<String[]> disjointPairs = new ArrayList<>();
        closed.listStatements(null, OWL2.propertyDisjointWith, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                disjointPairs.add(new String[]{st.getSubject().getURI(), st.getObject().asResource().getURI()});
            }
        });
        closed.listSubjectsWithProperty(RDF.type, OWL2.AllDisjointProperties).forEachRemaining(adp -> {
            Statement membersStmt = closed.getProperty(adp, OWL2.members);
            if (membersStmt == null) return;
            List<Resource> members = ShaclEntailmentEngine.safeResourceList(closed, membersStmt.getObject());
            for (int i = 0; i < members.size(); i++) {
                if (!members.get(i).isURIResource()) continue;
                for (int j = i + 1; j < members.size(); j++) {
                    if (!members.get(j).isURIResource()) continue;
                    disjointPairs.add(new String[]{members.get(i).getURI(), members.get(j).getURI()});
                }
            }
        });
        if (disjointPairs.isEmpty()) return;
        Map<Resource, String> repMap = buildSameAsRepresentatives(closed);
        for (String[] pair : disjointPairs) {
            String p1Uri = pair[0];
            String p2Uri = pair[1];
            Property p1 = closed.createProperty(p1Uri);
            if (p1Uri.equals(p2Uri)) {
                if (closed.contains(null, p1, (RDFNode) null)) {
                    errors.add("Self-disjoint property <" + p1Uri + "> has an ABox assertion");
                }
                continue;
            }
            Property p2 = closed.createProperty(p2Uri);
            Map<String, List<RDFNode>> bySubjectP1 = new HashMap<>();
            closed.listStatements(null, p1, (RDFNode) null).forEachRemaining(st -> {
                String sRep = repMap.getOrDefault(st.getSubject(), resourceLabel(st.getSubject()));
                bySubjectP1.computeIfAbsent(sRep, k -> new ArrayList<>()).add(st.getObject());
            });
            if (bySubjectP1.isEmpty()) continue;
            closed.listStatements(null, p2, (RDFNode) null).forEachRemaining(st -> {
                String sRep = repMap.getOrDefault(st.getSubject(), resourceLabel(st.getSubject()));
                List<RDFNode> p1Objs = bySubjectP1.get(sRep);
                if (p1Objs == null) return;
                RDFNode o2 = st.getObject();
                for (RDFNode o1 : p1Objs) {
                    boolean match = (o1.isResource() && o2.isResource()
                        && repMap.getOrDefault(o1.asResource(), resourceLabel(o1.asResource()))
                            .equals(repMap.getOrDefault(o2.asResource(), resourceLabel(o2.asResource()))))
                        || (o1.isLiteral() && o2.isLiteral()
                            && OwlDatatypeSemantics.areLiteralsValueEqual(o1.asNode(), o2.asNode()));
                    if (match) {
                        errors.add("Disjoint properties <" + p1Uri + "> and <" + p2Uri
                            + "> share an ABox assertion on <" + sRep + ">");
                        return;
                    }
                }
            });
        }
    }

    private static boolean isIntegerZeroLiteral(RDFNode node) {
        if (node == null || !node.isLiteral()) return false;
        try {
            return new java.math.BigInteger(node.asLiteral().getLexicalForm().trim()).signum() == 0;
        } catch (RuntimeException ex) {
            LOG.debug("Non-integer cardinality literal '{}': {}", node.asLiteral().getLexicalForm(), ex.getMessage());
            return false;
        }
    }

    private static void checkZeroCardinalityIntegrity(Model closed, Set<String> errors) {
        closed.listStatements(null, OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isResource()) return;
            Resource restr = st.getSubject();
            Resource propNode = st.getObject().asResource();
            Property forwardProp = propNode.isURIResource() ? closed.createProperty(propNode.getURI()) : null;
            Property inverseProp = null;
            if (forwardProp == null && propNode.isAnon()) {
                Statement invStmt = closed.getProperty(propNode, OWL2.inverseOf);
                if (invStmt != null && invStmt.getObject().isURIResource()) {
                    inverseProp = closed.createProperty(invStmt.getObject().asResource().getURI());
                }
            }
            if (forwardProp == null && inverseProp == null) return;
            String propDesc = forwardProp != null ? "<" + forwardProp.getURI() + ">" : "^<" + inverseProp.getURI() + ">";

            boolean unqualZero = false;
            for (Property cardPred : List.of(OWL2.maxCardinality, OWL2.cardinality)) {
                var it = closed.listObjectsOfProperty(restr, cardPred);
                while (it.hasNext()) {
                    if (isIntegerZeroLiteral(it.next())) {
                        unqualZero = true;
                        break;
                    }
                }
            }
            boolean qualZero = false;
            for (Property cardPred : List.of(OWL2.maxQualifiedCardinality, OWL2.qualifiedCardinality)) {
                var it = closed.listObjectsOfProperty(restr, cardPred);
                while (it.hasNext()) {
                    if (isIntegerZeroLiteral(it.next())) {
                        qualZero = true;
                        break;
                    }
                }
            }
            if (!unqualZero && !qualZero) return;

            final Property fProp = forwardProp;
            final Property iProp = inverseProp;
            if (unqualZero) {
                closed.listSubjectsWithProperty(RDF.type, restr).forEachRemaining(ind -> {
                    boolean hasEdge = fProp != null
                        ? closed.contains(ind, fProp, (RDFNode) null)
                        : closed.contains(null, iProp, ind);
                    if (hasEdge) {
                        errors.add("Zero-cardinality restriction on " + propDesc + " violated by individual " + ind);
                    }
                });
            }
            if (qualZero) {
                Statement onClassStmt = closed.getProperty(restr, OWL2.onClass);
                if (onClassStmt != null && onClassStmt.getObject().isResource()) {
                    Resource onCls = onClassStmt.getObject().asResource();
                    closed.listSubjectsWithProperty(RDF.type, restr).forEachRemaining(ind -> {
                        List<RDFNode> targets = fProp != null
                            ? closed.listObjectsOfProperty(ind, fProp).toList()
                            : closed.listSubjectsWithProperty(iProp, ind).toList().stream().map(r -> (RDFNode) r).toList();
                        for (RDFNode target : targets) {
                            if (target.isResource()
                                && (OWL2.Thing.equals(onCls) || closed.contains(target.asResource(), RDF.type, onCls))) {
                                errors.add("Qualified zero-cardinality restriction on " + propDesc + " violated by individual " + ind);
                                return;
                            }
                        }
                    });
                }
                Statement onDataStmt = closed.getProperty(restr, OWL2.onDataRange);
                if (onDataStmt != null && onDataStmt.getObject().isResource() && fProp != null) {
                    Resource onDr = onDataStmt.getObject().asResource();
                    ResolvedDatatype resolvedDr = ShaclEntailmentEngine.resolveDatatypeRange(closed, onDr, new HashSet<>(), true);
                    closed.listSubjectsWithProperty(RDF.type, restr).forEachRemaining(ind -> {
                        closed.listObjectsOfProperty(ind, fProp).forEachRemaining(target -> {
                            if (!target.isLiteral()) return;
                            Literal lit = target.asLiteral();
                            String actualDt = !lit.getLanguage().isBlank()
                                ? RDF.dtLangString.getURI()
                                : (lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI());
                            boolean matches = resolvedDr != null
                                ? ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, actualDt, resolvedDr)
                                : (onDr.isURIResource() && RDFS.Literal.getURI().equals(onDr.getURI()));
                            if (matches) {
                                errors.add("Qualified zero-cardinality data restriction on " + propDesc + " violated by individual " + ind);
                            }
                        });
                    });
                }
            }
        });
    }

    private static boolean isBuiltInVocabularyIri(String uri) {
        if (uri == null) return true;
        return uri.startsWith(OWL2.NS)
            || uri.startsWith(RDF.uri)
            || uri.startsWith(RDFS.uri)
            || uri.startsWith(XSD.NS)
            || uri.startsWith(ShaclSyntaxValidator.SHACL_NS);
    }

    private static boolean matchesBaseOntologyIri(String candidateUri, String projectBaseIri) {
        if (candidateUri == null || projectBaseIri == null) return false;
        String normBase = stripTrailingSeparator(projectBaseIri);
        return stripTrailingSeparator(candidateUri).equals(normBase);
    }

    private static String stripTrailingSeparator(String iri) {
        if (iri.endsWith("#") || iri.endsWith("/")) return iri.substring(0, iri.length() - 1);
        return iri;
    }

    private static boolean isPureOntologyHeader(Model model, Resource header) {
        if (!header.isURIResource() || isBuiltInVocabularyIri(header.getURI())) return false;
        if (model.contains(null, null, header)) return false;
        List<Statement> outgoing = model.listStatements(header, null, (RDFNode) null).toList();
        for (Statement st : outgoing) {
            if (RDF.type.equals(st.getPredicate())) {
                if (!OWL2.Ontology.equals(st.getObject())) return false;
                continue;
            }
            String predUri = st.getPredicate().getURI();
            if (ONTOLOGY_HEADER_PREDICATES.contains(predUri)
                || isBuiltinAnnotationProperty(predUri)
                || model.contains(st.getPredicate(), RDF.type, OWL2.AnnotationProperty)) {
                continue;
            }
            return false;
        }
        return true;
    }

    /**
     * Ensures OWLAPI's Turtle parser encounters a single {@code owl:Ontology} declaration without
     * EVER transplanting TBox/ABox axioms or built-in vocabulary terms (such as {@code owl:Thing})
     * onto the ontology IRI.
     */
    private static void normalizeSingleOntologyHeader(Model model, String projectBaseIri) {
        List<Resource> headers = model.listSubjectsWithProperty(RDF.type, OWL2.Ontology).toList().stream()
            .filter(Resource::isURIResource)
            .sorted(Comparator
                .comparing((Resource r) -> isBuiltInVocabularyIri(r.getURI()))
                .thenComparing(r -> !matchesBaseOntologyIri(r.getURI(), projectBaseIri))
                .thenComparing(Resource::getURI))
            .toList();
        if (headers.size() <= 1 && (headers.isEmpty() || !isBuiltInVocabularyIri(headers.getFirst().getURI()))) {
            return;
        }
        Resource primary;
        int startIdx;
        if (!headers.isEmpty() && !isBuiltInVocabularyIri(headers.getFirst().getURI())) {
            primary = headers.getFirst();
            startIdx = 1;
        } else {
            String fallbackIri = (projectBaseIri == null || projectBaseIri.isBlank())
                ? "urn:ontogate:ontology"
                : stripTrailingSeparator(projectBaseIri);
            primary = model.createResource(fallbackIri);
            model.add(primary, RDF.type, OWL2.Ontology);
            startIdx = 0;
        }
        for (int i = startIdx; i < headers.size(); i++) {
            Resource extra = headers.get(i);
            boolean pureHeader = isPureOntologyHeader(model, extra);
            model.remove(extra, RDF.type, OWL2.Ontology);
            if (pureHeader) {
                List<Statement> headerAnnotations = model.listStatements(extra, null, (RDFNode) null).toList();
                model.remove(headerAnnotations);
                for (Statement st : headerAnnotations) {
                    model.add(primary, st.getPredicate(), st.getObject());
                }
            }
        }
    }

    /**
     * Rewrites {@code owl:onDatatype} facet restrictions on non-OWL2 built-in datatypes (such as {@code xsd:date})
     * in the disposable copy serialized to OWLAPI, since OWLAPI's {@code OWL2Profile} throws an unchecked
     * {@code OWLRuntimeException} on {@code OWLDatatypeRestriction} over non-{@code OWL2Datatype} IRIs.
     * Facet semantics are already evaluated directly by {@link #checkDatatypeAndElIntegrity(Model)}.
     */
    private static boolean sanitizeNonOwl2BuiltInDatatypeRestrictionsForOwlApi(Model model) {
        boolean stripped = false;
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 32) {
            changed = false;
            List<Statement> onDtStmts = model.listStatements(null, OWL2.onDatatype, (RDFNode) null).toList();
            for (Statement st : onDtStmts) {
                Resource dr = st.getSubject();
                RDFNode baseObj = st.getObject();
                boolean isBuiltIn = baseObj.isURIResource()
                    && OWL2Datatype.isBuiltIn(IRI.create(baseObj.asResource().getURI()));
                if (isBuiltIn) continue;
                stripped = true;
                changed = true;
                if (dr.isAnon() && baseObj.isResource() && !dr.equals(baseObj)) {
                    Resource replacement = baseObj.asResource();
                    List<Statement> incoming = model.listStatements(null, null, dr).toList();
                    model.remove(incoming);
                    for (Statement in : incoming) {
                        model.add(in.getSubject(), in.getPredicate(), replacement);
                    }
                    List<Statement> outgoing = model.listStatements(dr, null, (RDFNode) null).toList();
                    model.remove(outgoing);
                    RdfCanonicalizer.gcOrphanedObjectBlankNodes(model, outgoing);
                } else {
                    List<Statement> toRemove = new ArrayList<>();
                    model.listStatements(dr, OWL2.onDatatype, (RDFNode) null).forEachRemaining(toRemove::add);
                    model.listStatements(dr, OWL2.withRestrictions, (RDFNode) null).forEachRemaining(toRemove::add);
                    model.remove(toRemove);
                    RdfCanonicalizer.gcOrphanedObjectBlankNodes(model, toRemove);
                }
            }
        }
        return stripped;
    }

    private OwlCheck checkOwl(ProjectState project) {
        long convStart = System.nanoTime();
        double conversionMs = 0.0;
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Model localModuleClosure = ProjectService.copy(project.ontology());
            boolean hasOmittedExternalImports = localModuleClosure.contains(null, OWL2.imports, (RDFNode) null);
            localModuleClosure.removeAll(null, OWL2.imports, null);
            if (localModuleClosure.contains(null, DCTerms.title, (RDFNode) null)
                && !localModuleClosure.contains(DCTerms.title, RDF.type, OWL2.ObjectProperty)
                && !localModuleClosure.contains(DCTerms.title, RDF.type, OWL2.DatatypeProperty)) {
                localModuleClosure.add(DCTerms.title, RDF.type, OWL2.AnnotationProperty);
            }
            DatatypeAndIntegrityScan integrityScan = checkDatatypeAndElIntegrity(localModuleClosure);
            for (Resource emptyRestr : integrityScan.emptyRestrictions()) {
                localModuleClosure.add(emptyRestr, RDFS.subClassOf, OWL2.Nothing);
            }
            for (Resource unsatNamed : integrityScan.unsatisfiableNamedResources()) {
                localModuleClosure.add(unsatNamed, RDFS.subClassOf, OWL2.Nothing);
            }
            boolean strippedNonOwl2DatatypeRestrictions =
                sanitizeNonOwl2BuiltInDatatypeRestrictionsForOwlApi(localModuleClosure);
            normalizeSingleOntologyHeader(localModuleClosure, project.baseIri());
            RDFDataMgr.write(output, localModuleClosure, Lang.TURTLE);
            OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
            OWLOntologyLoaderConfiguration loader = new OWLOntologyLoaderConfiguration()
                .setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
            OWLOntology ontology;
            try {
                ontology = manager.loadOntologyFromOntologyDocument(
                    new StreamDocumentSource(new ByteArrayInputStream(output.toByteArray())), loader
                );
            } catch (IllegalArgumentException invalidOwlAxiom) {
                conversionMs = roundMs(System.nanoTime() - convStart);
                List<String> diagnostics = new ArrayList<>(integrityScan.inconsistencyErrors());
                diagnostics.addAll(integrityScan.unsatisfiableNamedClasses());
                String msg = invalidOwlAxiom.getMessage() == null || invalidOwlAxiom.getMessage().isBlank()
                    ? invalidOwlAxiom.getClass().getSimpleName()
                    : invalidOwlAxiom.getMessage();
                diagnostics.add("Invalid OWL 2 syntax or empty data range: " + msg);
                return new OwlCheck(false, false, "INCONSISTENT", List.copyOf(diagnostics), 1, List.of("InvalidOWLSyntax: " + msg), List.of(), conversionMs, 0.0);
            }
            OWLProfileReport profileReport = new OWL2ELProfile().checkOntology(ontology);
            boolean jenaLexicalClean = integrityScan.inconsistencyErrors().isEmpty();
            boolean hasOwlApiLexicalViolation = profileReport.getViolations().stream()
                .filter(v -> !isOwlApiXmlNameRegexFalsePositive(v, jenaLexicalClean))
                .anyMatch(v -> "LexicalNotInLexicalSpace".equals(v.getClass().getSimpleName()));
            List<String> allViolations = profileReport.getViolations().stream()
                .filter(v -> {
                    if (isOwlApiXmlNameRegexFalsePositive(v, jenaLexicalClean)) {
                        return false;
                    }
                    String kind = v.getClass().getSimpleName();
                    return !"OntologyIRINotAbsolute".equals(kind) && !"OntologyVersionIRINotAbsolute".equals(kind);
                })
                .map(v -> v.getClass().getSimpleName() + ": " + v.toString().replaceAll("\\s+", " ").trim())
                .distinct()
                .sorted(Comparator
                    .comparing((String s) -> !s.startsWith("UseOfUndeclared"))
                    .thenComparing(Comparator.naturalOrder()))
                .toList();
            int totalViolations = allViolations.size();
            List<String> profileViolations = allViolations.stream().limit(MAX_PROFILE_VIOLATIONS).toList();
            List<String> undeclaredViolations = allViolations.stream()
                .filter(s -> s.startsWith("UseOfUndeclared"))
                .toList();
            OWLDataFactory dataFactory = manager.getOWLDataFactory();
            boolean elkOnlySupportedAxioms = ontology.getAxioms().stream()
                .allMatch(ax -> ELK_COMPLETE_AXIOM_TYPES.contains(ax.getAxiomType()));
            boolean elkOnlySupportedExpressions = ontology.getNestedClassExpressions().stream()
                .allMatch(expr -> ELK_COMPLETE_CLASS_EXPRESSIONS.contains(expr.getClassExpressionType()));
            boolean elkNoDataProperties = ontology.getDataPropertiesInSignature().isEmpty();
            boolean elkNoUnsupportedBuiltinProperties =
                !ontology.getObjectPropertiesInSignature().contains(dataFactory.getOWLBottomObjectProperty())
                && !ontology.getObjectPropertiesInSignature().contains(dataFactory.getOWLTopObjectProperty());
            boolean staticElkComplete = totalViolations == 0
                && !hasOmittedExternalImports
                && !strippedNonOwl2DatatypeRestrictions
                && elkNoDataProperties
                && elkNoUnsupportedBuiltinProperties
                && elkOnlySupportedAxioms
                && elkOnlySupportedExpressions;
            conversionMs = roundMs(System.nanoTime() - convStart);
            if (!integrityScan.inconsistencyErrors().isEmpty() || hasOwlApiLexicalViolation) {
                List<String> diagnostics = !integrityScan.inconsistencyErrors().isEmpty()
                    ? integrityScan.inconsistencyErrors()
                    : List.of("The ontology contains a literal whose lexical form is outside its declared datatype lexical space.");
                return new OwlCheck(false, false, "INCONSISTENT", diagnostics, totalViolations, profileViolations, undeclaredViolations, conversionMs, 0.0);
            }
            long elkStart = System.nanoTime();
            ElkReasoner reasoner = new ElkReasonerFactory().createReasoner(ontology);
            boolean disposed = false;
            try {
                boolean consistent = reasoner.isConsistent();
                if (!consistent) {
                    reasoner.dispose();
                    disposed = true;
                    return new OwlCheck(
                        false,
                        false,
                        "INCONSISTENT",
                        List.of("The ontology is globally inconsistent within the supported OWL 2 EL profile."),
                        totalViolations,
                        profileViolations,
                        undeclaredViolations,
                        conversionMs,
                        roundMs(System.nanoTime() - elkStart)
                    );
                }
                reasoner.precomputeInferences(InferenceType.CLASS_HIERARCHY);
                boolean elkNativeIncomplete =
                    reasoner.checkIsConsistent().getIncompletenessMonitor().isIncompletenessDetected()
                    || reasoner.computeUnsatisfiableClasses().getIncompletenessMonitor().isIncompletenessDetected()
                    || reasoner.computeBottomClassNode().getIncompletenessMonitor().isIncompletenessDetected();
                Set<String> allUnsat = new TreeSet<>(integrityScan.unsatisfiableNamedClasses());
                reasoner.getUnsatisfiableClasses().getEntitiesMinusBottom().stream()
                    .map(entity -> "Unsatisfiable class: " + entity.getIRI())
                    .forEach(allUnsat::add);
                List<String> unsatisfiable = List.copyOf(allUnsat);
                reasoner.dispose();
                disposed = true;
                double elkMs = roundMs(System.nanoTime() - elkStart);
                boolean coherent = unsatisfiable.isEmpty();
                boolean elkComplete = staticElkComplete && !elkNativeIncomplete;
                String reasoningStatus = !coherent
                    ? "INCOHERENT"
                    : (elkComplete ? "COHERENT_COMPLETE" : "COHERENT_INCOMPLETE");
                return new OwlCheck(true, coherent, reasoningStatus, unsatisfiable, totalViolations, profileViolations, undeclaredViolations, conversionMs, elkMs);
            } catch (org.semanticweb.owlapi.reasoner.InconsistentOntologyException inconsistent) {
                reasoner.dispose();
                disposed = true;
                return new OwlCheck(
                    false,
                    false,
                    "INCONSISTENT",
                    List.of("The ontology is globally inconsistent within the supported OWL 2 EL profile."),
                    totalViolations,
                    profileViolations,
                    undeclaredViolations,
                    conversionMs,
                    roundMs(System.nanoTime() - elkStart)
                );
            } finally {
                if (!disposed) {
                    reasoner.dispose();
                }
            }
        } catch (org.semanticweb.owlapi.reasoner.InconsistentOntologyException inconsistent) {
            return new OwlCheck(
                false,
                false,
                "INCONSISTENT",
                List.of("The ontology is globally inconsistent within the supported OWL 2 EL profile."),
                0,
                List.of(),
                List.of(),
                conversionMs,
                0.0
            );
        } catch (Exception error) {
            throw new ValidationExecutionException("Unable to execute OWL 2 EL profile and consistency checks", error);
        }
    }

    @JsonIgnoreProperties({"owlUndeclaredViolations"})
    public record ValidationResult(
        String revision,
        boolean syntaxValid,
        boolean owlConsistent,
        boolean owlCoherent,
        String owlReasoningStatus,
        boolean shaclConforms,
        int shaclViolationCount,
        String status,
        String owlProfile,
        String owlReasoner,
        String owlLimitations,
        List<String> owlDiagnostics,
        int owlProfileViolationTotalCount,
        List<String> owlProfileViolations,
        @JsonIgnore List<String> owlUndeclaredViolations,
        double shaclDurationMs,
        double owlDurationMs,
        double shaclEntailmentDurationMs,
        double shaclValidatorDurationMs,
        double owlConversionDurationMs,
        double elkReasonerDurationMs,
        double usedHeapMiB,
        double allocatedMiB,
        List<ValidationIssue> issues
    ) {}

    public record ValidationIssue(
        String layer,
        String severity,
        String message,
        String focusNode,
        String resultPath,
        String sourceShape
    ) {}

    private static final Set<String> OWLAPI_BROKEN_XSD_NAME_REGEX_DATATYPES = Set.of(
        XSD.NCName.getURI(),
        XSD.Name.getURI(),
        XSD.NMTOKEN.getURI()
    );

    private static boolean isOwlApiXmlNameRegexFalsePositive(
        org.semanticweb.owlapi.profiles.OWLProfileViolation violation,
        boolean jenaXsdLexicalClean
    ) {
        if (!jenaXsdLexicalClean) {
            return false;
        }
        if (violation instanceof org.semanticweb.owlapi.profiles.violations.LexicalNotInLexicalSpace lex) {
            String dtIri = lex.getExpression().getDatatype().getIRI().toString();
            return OWLAPI_BROKEN_XSD_NAME_REGEX_DATATYPES.contains(dtIri);
        }
        return false;
    }

    private record OwlCheck(
        boolean consistent,
        boolean coherent,
        String reasoningStatus,
        List<String> diagnostics,
        int profileViolationTotalCount,
        List<String> profileViolations,
        List<String> undeclaredViolations,
        double conversionDurationMs,
        double elkReasonerDurationMs
    ) {}
}
