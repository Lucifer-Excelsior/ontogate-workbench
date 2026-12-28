// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.XSD;

import io.ontogate.ontology.validation.ValidationService.ValidationIssue;

/**
 * Validates W3C SHACL shape-graph syntax constraints (well-formed {@code rdf:List}s, non-cyclic
 * property paths, logical combinator lists, {@code sh:languageIn}, and {@code sh:ignoredProperties}).
 */
final class ShaclSyntaxValidator {
    static final String SHACL_NS = "http://www.w3.org/ns/shacl#";
    static final String SHACL_SYNTAX_CONSTRAINT = SHACL_NS + "ShapeSyntaxConstraint";

    private static final Property SH_PATH = ResourceFactory.createProperty(SHACL_NS, "path");
    private static final Property SH_ALTERNATIVE_PATH = ResourceFactory.createProperty(SHACL_NS, "alternativePath");
    private static final Property SH_INVERSE_PATH = ResourceFactory.createProperty(SHACL_NS, "inversePath");
    private static final Property SH_ZERO_OR_MORE_PATH = ResourceFactory.createProperty(SHACL_NS, "zeroOrMorePath");
    private static final Property SH_ONE_OR_MORE_PATH = ResourceFactory.createProperty(SHACL_NS, "oneOrMorePath");
    private static final Property SH_ZERO_OR_ONE_PATH = ResourceFactory.createProperty(SHACL_NS, "zeroOrOnePath");
    private static final Property SH_OR = ResourceFactory.createProperty(SHACL_NS, "or");
    private static final Property SH_AND = ResourceFactory.createProperty(SHACL_NS, "and");
    private static final Property SH_XONE = ResourceFactory.createProperty(SHACL_NS, "xone");
    private static final Property SH_IN = ResourceFactory.createProperty(SHACL_NS, "in");
    private static final Property SH_LANGUAGE_IN = ResourceFactory.createProperty(SHACL_NS, "languageIn");
    private static final Property SH_IGNORED_PROPERTIES = ResourceFactory.createProperty(SHACL_NS, "ignoredProperties");

    private ShaclSyntaxValidator() {}

    record ShaclSyntaxCheck(List<ValidationIssue> issues, boolean hasCycle) {}
    private record RdfListCheck(boolean valid, boolean cyclic, List<RDFNode> elements, String error) {}

    static ShaclSyntaxCheck checkShaclShapeSyntax(Model shapes, String defaultFocusIri) {
        if (shapes == null || shapes.isEmpty()) {
            return new ShaclSyntaxCheck(List.of(), false);
        }
        List<ValidationIssue> issues = new ArrayList<>();
        Set<String> dedup = new HashSet<>();
        boolean[] hasCycle = {false};
        Set<Resource> inspectedComplexPaths = new HashSet<>();

        shapes.listStatements(null, SH_PATH, (RDFNode) null).forEachRemaining(st ->
            validateShaclPathNode(
                shapes, st.getObject(), st.getSubject(), SH_PATH, defaultFocusIri,
                new HashSet<>(), inspectedComplexPaths, issues, dedup, hasCycle
            )
        );
        shapes.listStatements(null, SH_ALTERNATIVE_PATH, (RDFNode) null).forEachRemaining(st -> {
            if (inspectedComplexPaths.contains(st.getSubject())) return;
            validateShaclPathNode(
                shapes, st.getSubject(), st.getSubject(), SH_ALTERNATIVE_PATH, defaultFocusIri,
                new HashSet<>(), inspectedComplexPaths, issues, dedup, hasCycle
            );
        });
        for (Property unaryPathPred : List.of(SH_INVERSE_PATH, SH_ZERO_OR_MORE_PATH, SH_ONE_OR_MORE_PATH, SH_ZERO_OR_ONE_PATH)) {
            shapes.listStatements(null, unaryPathPred, (RDFNode) null).forEachRemaining(st -> {
                if (inspectedComplexPaths.contains(st.getSubject())) return;
                validateShaclPathNode(
                    shapes, st.getSubject(), st.getSubject(), unaryPathPred, defaultFocusIri,
                    new HashSet<>(), inspectedComplexPaths, issues, dedup, hasCycle
                );
            });
        }
        for (Property logicalListPred : List.of(SH_OR, SH_AND, SH_XONE)) {
            shapes.listStatements(null, logicalListPred, (RDFNode) null).forEachRemaining(st -> {
                RdfListCheck check = checkRdfList(shapes, st.getObject(), 1);
                if (check.cyclic()) hasCycle[0] = true;
                if (!check.valid()) {
                    addShaclSyntaxIssue(issues, dedup, st.getSubject(), logicalListPred, defaultFocusIri,
                        "Invalid SHACL sh:" + logicalListPred.getLocalName() + ": " + check.error());
                } else {
                    for (RDFNode elem : check.elements()) {
                        if (!elem.isResource()) {
                            addShaclSyntaxIssue(issues, dedup, st.getSubject(), logicalListPred, defaultFocusIri,
                                "Invalid SHACL sh:" + logicalListPred.getLocalName() + ": list member must be a shape resource");
                            break;
                        }
                    }
                }
            });
        }
        shapes.listStatements(null, SH_IN, (RDFNode) null).forEachRemaining(st -> {
            RdfListCheck check = checkRdfList(shapes, st.getObject(), 0);
            if (check.cyclic()) hasCycle[0] = true;
            if (!check.valid()) {
                addShaclSyntaxIssue(issues, dedup, st.getSubject(), SH_IN, defaultFocusIri,
                    "Invalid SHACL sh:in: " + check.error());
            }
        });
        shapes.listStatements(null, SH_LANGUAGE_IN, (RDFNode) null).forEachRemaining(st -> {
            RdfListCheck check = checkRdfList(shapes, st.getObject(), 0);
            if (check.cyclic()) hasCycle[0] = true;
            if (!check.valid()) {
                addShaclSyntaxIssue(issues, dedup, st.getSubject(), SH_LANGUAGE_IN, defaultFocusIri,
                    "Invalid SHACL sh:languageIn: " + check.error());
            } else {
                for (RDFNode elem : check.elements()) {
                    if (!elem.isLiteral()
                        || !elem.asLiteral().getLanguage().isBlank()
                        || (elem.asLiteral().getDatatypeURI() != null
                            && !XSD.xstring.getURI().equals(elem.asLiteral().getDatatypeURI()))) {
                        addShaclSyntaxIssue(issues, dedup, st.getSubject(), SH_LANGUAGE_IN, defaultFocusIri,
                            "Invalid SHACL sh:languageIn: list members must be xsd:string literals");
                        break;
                    }
                }
            }
        });
        shapes.listStatements(null, SH_IGNORED_PROPERTIES, (RDFNode) null).forEachRemaining(st -> {
            RdfListCheck check = checkRdfList(shapes, st.getObject(), 0);
            if (check.cyclic()) hasCycle[0] = true;
            if (!check.valid()) {
                addShaclSyntaxIssue(issues, dedup, st.getSubject(), SH_IGNORED_PROPERTIES, defaultFocusIri,
                    "Invalid SHACL sh:ignoredProperties: " + check.error());
            } else {
                for (RDFNode elem : check.elements()) {
                    if (!elem.isURIResource()) {
                        addShaclSyntaxIssue(issues, dedup, st.getSubject(), SH_IGNORED_PROPERTIES, defaultFocusIri,
                            "Invalid SHACL sh:ignoredProperties: list members must be IRIs");
                        break;
                    }
                }
            }
        });
        return new ShaclSyntaxCheck(List.copyOf(issues), hasCycle[0]);
    }

    private static final List<Property> COMPLEX_PATH_PREDICATES = List.of(
        SH_ALTERNATIVE_PATH, SH_INVERSE_PATH, SH_ZERO_OR_MORE_PATH, SH_ONE_OR_MORE_PATH, SH_ZERO_OR_ONE_PATH
    );

    private static RdfListCheck checkRdfList(Model model, RDFNode head, int minLength) {
        return checkRdfList(model, head, minLength, false);
    }

    private static RdfListCheck checkRdfList(Model model, RDFNode head, int minLength, boolean pathList) {
        if (head == null || !head.isResource()) {
            return new RdfListCheck(false, false, List.of(), "must be a well-formed rdf:List");
        }
        List<RDFNode> elements = new ArrayList<>();
        Set<Resource> visited = new HashSet<>();
        Resource cur = head.asResource();
        while (!RDF.nil.equals(cur)) {
            if (!visited.add(cur)) {
                return new RdfListCheck(false, true, elements, "contains a cyclic rdf:List reference");
            }
            if (elements.size() >= 4096) {
                return new RdfListCheck(false, true, elements, "exceeds maximum supported rdf:List length");
            }
            if (pathList) {
                if (cur.isURIResource()) {
                    return new RdfListCheck(false, false, elements, "path rdf:List nodes must be blank nodes, not IRIs");
                }
                for (Property p : COMPLEX_PATH_PREDICATES) {
                    if (model.contains(cur, p, (RDFNode) null)) {
                        return new RdfListCheck(
                            false, false, elements,
                            "rdf:List cell cannot carry SHACL path constructor sh:" + p.getLocalName()
                        );
                    }
                }
            }
            List<Statement> firsts = model.listStatements(cur, RDF.first, (RDFNode) null).toList();
            List<Statement> rests = model.listStatements(cur, RDF.rest, (RDFNode) null).toList();
            if (firsts.size() != 1 || rests.size() != 1) {
                return new RdfListCheck(
                    false, false, elements,
                    "is not a well-formed rdf:List (each node must have exactly one rdf:first and one rdf:rest)"
                );
            }
            elements.add(firsts.getFirst().getObject());
            RDFNode next = rests.getFirst().getObject();
            if (!next.isResource()) {
                return new RdfListCheck(false, false, elements, "has a non-resource rdf:rest value");
            }
            cur = next.asResource();
        }
        if (elements.size() < minLength) {
            return new RdfListCheck(
                false, false, elements,
                "must contain at least " + minLength + (minLength == 1 ? " element" : " elements")
            );
        }
        return new RdfListCheck(true, false, elements, null);
    }

    private static void validateShaclPathNode(
        Model shapes,
        RDFNode pathNode,
        Resource focus,
        Property contextPred,
        String defaultFocusIri,
        Set<Resource> visiting,
        Set<Resource> inspectedComplexPaths,
        List<ValidationIssue> issues,
        Set<String> dedup,
        boolean[] hasCycle
    ) {
        if (pathNode == null || !pathNode.isResource()) {
            addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                "Invalid SHACL path on sh:" + contextPred.getLocalName() + ": path cannot be a literal");
            return;
        }
        Resource res = pathNode.asResource();
        if (!visiting.add(res)) {
            hasCycle[0] = true;
            addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                "Invalid SHACL path on sh:" + contextPred.getLocalName() + ": cyclic SHACL property path");
            return;
        }
        try {
            boolean isSeq = RDF.nil.equals(res)
                || shapes.contains(res, RDF.first, (RDFNode) null)
                || shapes.contains(res, RDF.rest, (RDFNode) null);
            List<Statement> altStmts = shapes.listStatements(res, SH_ALTERNATIVE_PATH, (RDFNode) null).toList();
            List<Statement> invStmts = shapes.listStatements(res, SH_INVERSE_PATH, (RDFNode) null).toList();
            List<Statement> zomStmts = shapes.listStatements(res, SH_ZERO_OR_MORE_PATH, (RDFNode) null).toList();
            List<Statement> oomStmts = shapes.listStatements(res, SH_ONE_OR_MORE_PATH, (RDFNode) null).toList();
            List<Statement> zooStmts = shapes.listStatements(res, SH_ZERO_OR_ONE_PATH, (RDFNode) null).toList();
            int kinds = (isSeq ? 1 : 0)
                + (altStmts.isEmpty() ? 0 : 1)
                + (invStmts.isEmpty() ? 0 : 1)
                + (zomStmts.isEmpty() ? 0 : 1)
                + (oomStmts.isEmpty() ? 0 : 1)
                + (zooStmts.isEmpty() ? 0 : 1);

            if (res.isURIResource()) {
                if (RDF.nil.equals(res)) {
                    addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                        "Invalid SHACL sequence path: must contain at least 2 elements");
                } else if (kinds > 0) {
                    inspectedComplexPaths.add(res);
                    addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                        "Invalid SHACL path: complex SHACL property paths must be blank nodes, not IRIs");
                }
                return;
            }
            if (isSeq) {
                inspectedComplexPaths.add(res);
                if (kinds > 1) {
                    addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                        "Invalid SHACL sequence path: cannot combine rdf:List with other path constructors");
                }
                RdfListCheck check = checkRdfList(shapes, res, 2, true);
                if (check.cyclic()) hasCycle[0] = true;
                if (!check.valid()) {
                    addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                        "Invalid SHACL sequence path: " + check.error());
                } else {
                    for (RDFNode elem : check.elements()) {
                        validateShaclPathNode(
                            shapes, elem, focus, SH_PATH, defaultFocusIri,
                            visiting, inspectedComplexPaths, issues, dedup, hasCycle
                        );
                    }
                }
                return;
            }
            inspectedComplexPaths.add(res);
            if (kinds != 1) {
                addShaclSyntaxIssue(issues, dedup, focus, contextPred, defaultFocusIri,
                    "Invalid SHACL blank-node path: must specify exactly one SHACL path constructor");
                return;
            }
            if (!altStmts.isEmpty()) {
                if (altStmts.size() != 1) {
                    addShaclSyntaxIssue(issues, dedup, focus, SH_ALTERNATIVE_PATH, defaultFocusIri,
                        "Invalid SHACL sh:alternativePath: must have exactly one value");
                }
                for (Statement alt : altStmts) {
                    RdfListCheck check = checkRdfList(shapes, alt.getObject(), 2, true);
                    if (check.cyclic()) hasCycle[0] = true;
                    if (!check.valid()) {
                        addShaclSyntaxIssue(issues, dedup, focus, SH_ALTERNATIVE_PATH, defaultFocusIri,
                            "Invalid SHACL sh:alternativePath: " + check.error());
                    } else {
                        for (RDFNode elem : check.elements()) {
                            validateShaclPathNode(
                                shapes, elem, focus, SH_ALTERNATIVE_PATH, defaultFocusIri,
                                visiting, inspectedComplexPaths, issues, dedup, hasCycle
                            );
                        }
                    }
                }
                return;
            }
            List<Map.Entry<Property, List<Statement>>> unaryChecks = List.of(
                Map.entry(SH_INVERSE_PATH, invStmts),
                Map.entry(SH_ZERO_OR_MORE_PATH, zomStmts),
                Map.entry(SH_ONE_OR_MORE_PATH, oomStmts),
                Map.entry(SH_ZERO_OR_ONE_PATH, zooStmts)
            );
            for (var entry : unaryChecks) {
                List<Statement> stmts = entry.getValue();
                if (stmts.isEmpty()) continue;
                Property pred = entry.getKey();
                if (stmts.size() != 1) {
                    addShaclSyntaxIssue(issues, dedup, focus, pred, defaultFocusIri,
                        "Invalid SHACL sh:" + pred.getLocalName() + ": must have exactly one value");
                }
                for (Statement s : stmts) {
                    validateShaclPathNode(
                        shapes, s.getObject(), focus, pred, defaultFocusIri,
                        visiting, inspectedComplexPaths, issues, dedup, hasCycle
                    );
                }
            }
        } finally {
            visiting.remove(res);
        }
    }

    private static void addShaclSyntaxIssue(
        List<ValidationIssue> issues,
        Set<String> dedup,
        Resource focus,
        Property pathProp,
        String defaultFocusIri,
        String message
    ) {
        String focusStr = focus != null
            ? (focus.isURIResource() ? focus.getURI() : focus.toString())
            : defaultFocusIri;
        String pathStr = pathProp == null ? null : pathProp.getURI();
        String key = focusStr + "|" + pathStr + "|" + message;
        if (dedup.add(key)) {
            issues.add(new ValidationIssue(
                "SHACL",
                "Violation",
                message,
                focusStr,
                pathStr,
                SHACL_SYNTAX_CONSTRAINT
            ));
        }
    }
}
