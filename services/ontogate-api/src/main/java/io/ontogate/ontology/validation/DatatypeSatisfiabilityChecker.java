// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.ontogate.ontology.validation.ShaclEntailmentEngine.FacetConstraint;
import io.ontogate.ontology.validation.ShaclEntailmentEngine.ResolvedDatatype;

/**
 * Satisfiability checker for OWL 2 complex data ranges (intersections, unions, complements,
 * enumerations, and XSD facet restrictions) plus structural validation of OWL 2 RDF lists and
 * {@code owl:Restriction} expressions.
 */
final class DatatypeSatisfiabilityChecker {
    private static final Logger LOG = LoggerFactory.getLogger(DatatypeSatisfiabilityChecker.class);
    private static final int MAX_DEPTH = 8;
    private static final BigInteger MAX_FINITE_INT_ENUM = BigInteger.valueOf(256);

    private static final Literal BOOL_TRUE = ResourceFactory.createTypedLiteral("true", XSDDatatype.XSDboolean);
    private static final Literal BOOL_FALSE = ResourceFactory.createTypedLiteral("false", XSDDatatype.XSDboolean);

    private static final List<Property> OWL_RDF_LIST_PREDICATES = List.of(
        OWL2.intersectionOf,
        OWL2.unionOf,
        OWL2.disjointUnionOf,
        OWL2.oneOf,
        OWL2.members,
        OWL2.distinctMembers,
        OWL2.hasKey,
        OWL2.propertyChainAxiom,
        OWL2.withRestrictions
    );

    private static final List<Property> SINGLE_FILLER_RESTRICTION_PREDICATES = List.of(
        OWL2.someValuesFrom,
        OWL2.allValuesFrom,
        OWL2.hasValue,
        OWL2.hasSelf,
        OWL2.onClass,
        OWL2.onDataRange
    );

    private static final List<Property> PRIMARY_RESTRICTION_CONSTRAINTS = List.of(
        OWL2.someValuesFrom,
        OWL2.allValuesFrom,
        OWL2.hasValue,
        OWL2.hasSelf,
        OWL2.cardinality,
        OWL2.minCardinality,
        OWL2.maxCardinality,
        OWL2.qualifiedCardinality,
        OWL2.minQualifiedCardinality,
        OWL2.maxQualifiedCardinality
    );

    private DatatypeSatisfiabilityChecker() {}

    static boolean hasUnsatisfiableRanges(List<ResolvedDatatype> ranges) {
        if (ranges == null || ranges.isEmpty()) return false;
        return isUnsatisfiableDatatype(ResolvedDatatype.merge(ranges));
    }

    static boolean isUnsatisfiableDatatype(ResolvedDatatype merged) {
        return isUnsatisfiableDatatype(merged, 0);
    }

    private static boolean isUnsatisfiableDatatype(ResolvedDatatype merged, int depth) {
        if (merged == null || depth > MAX_DEPTH) return false;

        // 1. Explicit enumerations: satisfiable iff at least one lexically valid literal satisfies all constraints
        if (!merged.enumerations().isEmpty()) {
            List<Literal> candidates = merged.enumerations().getFirst();
            if (candidates.isEmpty()) return true;
            for (Literal cand : candidates) {
                if (!OwlDatatypeSemantics.isLiteralLexicallyValid(cand)) continue;
                String candDt = !cand.getLanguage().isBlank()
                    ? RDF.dtLangString.getURI()
                    : (cand.getDatatypeURI() != null ? cand.getDatatypeURI() : XSD.xstring.getURI());
                if (ShaclEntailmentEngine.satisfiesResolvedDatatype(cand, candDt, merged)) {
                    return false;
                }
            }
            return true;
        }

        // 2. Distribute outer constraints across the first owl:unionOf
        if (!merged.unions().isEmpty()) {
            List<ResolvedDatatype> firstUnion = merged.unions().getFirst();
            if (firstUnion.isEmpty()) return true;
            List<List<ResolvedDatatype>> remainingUnions = merged.unions().subList(1, merged.unions().size());
            ResolvedDatatype outerWithoutFirst = new ResolvedDatatype(
                merged.baseDatatypeUris(), merged.facets(), merged.enumerations(), merged.complements(), remainingUnions
            );
            for (ResolvedDatatype branch : firstUnion) {
                if (!isUnsatisfiableDatatype(ResolvedDatatype.merge(List.of(outerWithoutFirst, branch)), depth + 1)) {
                    return false;
                }
            }
            return true;
        }

        List<String> bases = merged.baseDatatypeUris();

        // 3. Pairwise disjoint datatype bases
        for (int i = 0; i < bases.size(); i++) {
            for (int j = i + 1; j < bases.size(); j++) {
                if (OwlDatatypeSemantics.areDisjointDatatypes(bases.get(i), bases.get(j))) {
                    return true;
                }
            }
        }

        // 4. Facet & langRange & integer-bound contradictions
        List<String> facetUris = new ArrayList<>(merged.facets().size());
        List<Literal> facetVals = new ArrayList<>(merged.facets().size());
        for (FacetConstraint fc : merged.facets()) {
            facetUris.add(fc.facetUri());
            facetVals.add(fc.value());
        }
        if (OwlDatatypeSemantics.hasContradictoryLangRanges(bases, facetUris, facetVals)) {
            return true;
        }
        BigInteger[] intBounds = bases.isEmpty()
            ? null
            : OwlDatatypeSemantics.computeIntegerBounds(bases, facetUris, facetVals);
        if (intBounds != null && intBounds[0] != null && intBounds[1] != null && intBounds[0].compareTo(intBounds[1]) > 0) {
            return true;
        }
        if (hasContradictoryFacets(bases, merged.facets())) {
            return true;
        }

        // 5. Finite-domain exact witness search (xsd:boolean and small bounded integer intervals [lo..hi])
        if (bases.contains(XSD.xboolean.getURI())) {
            boolean trueOk = ShaclEntailmentEngine.satisfiesResolvedDatatype(BOOL_TRUE, XSD.xboolean.getURI(), merged);
            boolean falseOk = ShaclEntailmentEngine.satisfiesResolvedDatatype(BOOL_FALSE, XSD.xboolean.getURI(), merged);
            return !trueOk && !falseOk;
        }
        if (intBounds != null && intBounds[0] != null && intBounds[1] != null) {
            BigInteger span = intBounds[1].subtract(intBounds[0]);
            if (span.compareTo(MAX_FINITE_INT_ENUM) <= 0) {
                for (BigInteger v = intBounds[0]; v.compareTo(intBounds[1]) <= 0; v = v.add(BigInteger.ONE)) {
                    Literal lit = ResourceFactory.createTypedLiteral(v.toString(), XSDDatatype.XSDinteger);
                    if (ShaclEntailmentEngine.satisfiesResolvedDatatype(lit, XSD.integer.getURI(), merged)) {
                        return false;
                    }
                }
                return true;
            }
        }

        // 6. Simplify & evaluate owl:datatypeComplementOf entries
        if (!merged.complements().isEmpty()) {
            return evaluateComplements(merged, depth);
        }
        return false;
    }

    private static boolean evaluateComplements(ResolvedDatatype merged, int depth) {
        List<String> bases = merged.baseDatatypeUris();
        List<ResolvedDatatype> comps = merged.complements();

        for (int idx = 0; idx < comps.size(); idx++) {
            ResolvedDatatype excluded = comps.get(idx);

            // 6a. Atomic base-only complement: ¬(B1 ∩ ... ∩ Bk)
            if (excluded.facets().isEmpty() && excluded.enumerations().isEmpty()
                && excluded.complements().isEmpty() && excluded.unions().isEmpty()) {
                List<String> exBases = excluded.baseDatatypeUris();
                if (!exBases.isEmpty() && exBases.stream().allMatch(exBase ->
                    RDFS.Literal.getURI().equals(exBase)
                        || bases.stream().anyMatch(b -> OwlDatatypeSemantics.isDatatypeSubsumed(b, exBase))
                )) {
                    return true;
                }
                continue;
            }

            // 6b. Complement of an empty range is vacuous (¬∅ = rdfs:Literal): drop it and re-check
            if (isUnsatisfiableDatatype(excluded, depth + 1)) {
                List<ResolvedDatatype> remaining = withoutIndex(comps, idx);
                ResolvedDatatype simplified = new ResolvedDatatype(
                    merged.baseDatatypeUris(), merged.facets(), merged.enumerations(), remaining, merged.unions()
                );
                return isUnsatisfiableDatatype(simplified, depth + 1);
            }

            // 6c. De Morgan on union inside complement: ¬(X ∩ (U1 ∪ ... ∪ Uk)) = ¬(X ∩ U1) ∩ ... ∩ ¬(X ∩ Uk)
            if (!excluded.unions().isEmpty()) {
                List<ResolvedDatatype> firstUnion = excluded.unions().getFirst();
                List<List<ResolvedDatatype>> restUnions = excluded.unions().subList(1, excluded.unions().size());
                ResolvedDatatype exOuter = new ResolvedDatatype(
                    excluded.baseDatatypeUris(), excluded.facets(), excluded.enumerations(), excluded.complements(), restUnions
                );
                List<ResolvedDatatype> nextComps = new ArrayList<>(withoutIndex(comps, idx));
                for (ResolvedDatatype branch : firstUnion) {
                    nextComps.add(ResolvedDatatype.merge(List.of(exOuter, branch)));
                }
                ResolvedDatatype rewritten = new ResolvedDatatype(
                    merged.baseDatatypeUris(), merged.facets(), merged.enumerations(), List.copyOf(nextComps), merged.unions()
                );
                return isUnsatisfiableDatatype(rewritten, depth + 1);
            }

            // 6d. Double negation: ¬(¬A1 ∩ ... ∩ ¬Ak) = A1 ∪ ... ∪ Ak (with optional bases B: ∪ ¬B)
            if (excluded.facets().isEmpty() && excluded.enumerations().isEmpty() && !excluded.complements().isEmpty()) {
                List<ResolvedDatatype> disjuncts = new ArrayList<>();
                for (String exBase : excluded.baseDatatypeUris()) {
                    if (!RDFS.Literal.getURI().equals(exBase)) {
                        disjuncts.add(new ResolvedDatatype(
                            List.of(), List.of(), List.of(),
                            List.of(new ResolvedDatatype(List.of(exBase), List.of(), List.of())),
                            List.of()
                        ));
                    }
                }
                disjuncts.addAll(excluded.complements());
                ResolvedDatatype withoutThis = new ResolvedDatatype(
                    merged.baseDatatypeUris(), merged.facets(), merged.enumerations(), withoutIndex(comps, idx), merged.unions()
                );
                for (ResolvedDatatype d : disjuncts) {
                    if (!isUnsatisfiableDatatype(ResolvedDatatype.merge(List.of(withoutThis, d)), depth + 1)) {
                        return false;
                    }
                }
                return true;
            }

            // 6e. Faceted complement splitting: ¬(B ∧ f1 ∧ ... ∧ fk) = (¬B) ∪ (B ∧ ¬f1) ∪ ... ∪ (B ∧ ¬fk)
            if (!excluded.facets().isEmpty() && excluded.enumerations().isEmpty() && excluded.complements().isEmpty()) {
                List<ResolvedDatatype> negatedBranches = splitFacetedComplement(excluded);
                if (negatedBranches != null) {
                    ResolvedDatatype withoutThis = new ResolvedDatatype(
                        merged.baseDatatypeUris(), merged.facets(), merged.enumerations(), withoutIndex(comps, idx), merged.unions()
                    );
                    for (ResolvedDatatype branch : negatedBranches) {
                        if (!isUnsatisfiableDatatype(ResolvedDatatype.merge(List.of(withoutThis, branch)), depth + 1)) {
                            return false;
                        }
                    }
                    return true;
                }
            }
        }
        return false;
    }

    private static List<ResolvedDatatype> splitFacetedComplement(ResolvedDatatype excluded) {
        List<String> nonLiteralBases = excluded.baseDatatypeUris().stream()
            .filter(b -> !RDFS.Literal.getURI().equals(b))
            .toList();
        boolean totalFiniteNumericBase = !nonLiteralBases.isEmpty()
            && nonLiteralBases.stream().anyMatch(OwlDatatypeSemantics::isFiniteOnlyNumericDatatype);
        List<ResolvedDatatype> branches = new ArrayList<>();
        for (String b : nonLiteralBases) {
            branches.add(new ResolvedDatatype(
                List.of(), List.of(), List.of(),
                List.of(new ResolvedDatatype(List.of(b), List.of(), List.of())),
                List.of()
            ));
        }
        for (FacetConstraint fc : excluded.facets()) {
            String uri = fc.facetUri();
            if ((XSD.NS + "minInclusive").equals(uri) || (XSD.NS + "minExclusive").equals(uri)
                || (XSD.NS + "maxInclusive").equals(uri) || (XSD.NS + "maxExclusive").equals(uri)) {
                if (!totalFiniteNumericBase) return null;
                String negatedFacet = switch (uri) {
                    case "http://www.w3.org/2001/XMLSchema#minInclusive" -> XSD.NS + "maxExclusive";
                    case "http://www.w3.org/2001/XMLSchema#minExclusive" -> XSD.NS + "maxInclusive";
                    case "http://www.w3.org/2001/XMLSchema#maxInclusive" -> XSD.NS + "minExclusive";
                    default -> XSD.NS + "minInclusive";
                };
                branches.add(new ResolvedDatatype(
                    nonLiteralBases, List.of(new FacetConstraint(negatedFacet, fc.value())), List.of()
                ));
            } else if ((XSD.NS + "minLength").equals(uri) || (XSD.NS + "maxLength").equals(uri)
                || (XSD.NS + "length").equals(uri)) {
                BigInteger k;
                try {
                    k = new BigInteger(fc.value().getLexicalForm().trim());
                } catch (RuntimeException ex) {
                    return null;
                }
                if (k.signum() < 0) return null;
                if ((XSD.NS + "minLength").equals(uri)) {
                    if (k.signum() > 0) {
                        Literal bound = ResourceFactory.createTypedLiteral(
                            k.subtract(BigInteger.ONE).toString(), XSDDatatype.XSDnonNegativeInteger
                        );
                        branches.add(new ResolvedDatatype(nonLiteralBases, List.of(new FacetConstraint(XSD.NS + "maxLength", bound)), List.of()));
                    }
                } else if ((XSD.NS + "maxLength").equals(uri)) {
                    Literal bound = ResourceFactory.createTypedLiteral(
                        k.add(BigInteger.ONE).toString(), XSDDatatype.XSDnonNegativeInteger
                    );
                    branches.add(new ResolvedDatatype(nonLiteralBases, List.of(new FacetConstraint(XSD.NS + "minLength", bound)), List.of()));
                } else {
                    if (k.signum() > 0) {
                        Literal lo = ResourceFactory.createTypedLiteral(
                            k.subtract(BigInteger.ONE).toString(), XSDDatatype.XSDnonNegativeInteger
                        );
                        branches.add(new ResolvedDatatype(nonLiteralBases, List.of(new FacetConstraint(XSD.NS + "maxLength", lo)), List.of()));
                    }
                    Literal hi = ResourceFactory.createTypedLiteral(
                        k.add(BigInteger.ONE).toString(), XSDDatatype.XSDnonNegativeInteger
                    );
                    branches.add(new ResolvedDatatype(nonLiteralBases, List.of(new FacetConstraint(XSD.NS + "minLength", hi)), List.of()));
                }
            } else {
                // Unknown/non-invertible facet (e.g. xsd:pattern, rdf:langRange): stay conservatively sound
                return null;
            }
        }
        return branches;
    }

    private static List<ResolvedDatatype> withoutIndex(List<ResolvedDatatype> items, int skipIdx) {
        List<ResolvedDatatype> res = new ArrayList<>(items.size() - 1);
        for (int i = 0; i < items.size(); i++) {
            if (i != skipIdx) res.add(items.get(i));
        }
        return res;
    }

    static boolean hasContradictoryFacets(List<String> baseDatatypeUris, List<FacetConstraint> facets) {
        if (facets == null || facets.isEmpty()) return false;
        List<FacetConstraint> lowers = new ArrayList<>();
        List<FacetConstraint> uppers = new ArrayList<>();
        BigInteger minLen = null;
        BigInteger maxLen = null;
        for (FacetConstraint fc : facets) {
            String uri = fc.facetUri();
            if ((XSD.NS + "minInclusive").equals(uri) || (XSD.NS + "minExclusive").equals(uri)) {
                if (OwlDatatypeSemantics.isUnsatisfiableOrderingFacet(uri, fc.value(), baseDatatypeUris)) return true;
                lowers.add(fc);
            } else if ((XSD.NS + "maxInclusive").equals(uri) || (XSD.NS + "maxExclusive").equals(uri)) {
                if (OwlDatatypeSemantics.isUnsatisfiableOrderingFacet(uri, fc.value(), baseDatatypeUris)) return true;
                uppers.add(fc);
            } else if ((XSD.NS + "minLength").equals(uri) || (XSD.NS + "maxLength").equals(uri) || (XSD.NS + "length").equals(uri)) {
                try {
                    BigInteger v = new BigInteger(fc.value().getLexicalForm().trim());
                    if ((XSD.NS + "minLength").equals(uri) || (XSD.NS + "length").equals(uri)) {
                        minLen = minLen == null ? v : minLen.max(v);
                    }
                    if ((XSD.NS + "maxLength").equals(uri) || (XSD.NS + "length").equals(uri)) {
                        maxLen = maxLen == null ? v : maxLen.min(v);
                    }
                } catch (RuntimeException ex) {
                    LOG.debug("Invalid integer length facet '{}': {}", fc.value().getLexicalForm(), ex.getMessage());
                    return true;
                }
            }
        }
        if (maxLen != null && maxLen.signum() < 0) return true;
        if (minLen != null && maxLen != null && minLen.compareTo(maxLen) > 0) return true;
        for (FacetConstraint lo : lowers) {
            boolean loStrict = (XSD.NS + "minExclusive").equals(lo.facetUri());
            for (FacetConstraint hi : uppers) {
                boolean hiStrict = (XSD.NS + "maxExclusive").equals(hi.facetUri());
                Integer cmp = OwlDatatypeSemantics.compareOrderedLiterals(lo.value(), hi.value());
                if (cmp != null && (cmp > 0 || (cmp == 0 && (loStrict || hiStrict)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Defense-in-depth gate rejecting structurally malformed OWL 2 RDF lists (forked/unterminated/cyclic
     * {@code rdf:List} chains) and malformed {@code owl:Restriction} blank nodes (multiple or missing
     * {@code owl:onProperty}, duplicate fillers, or missing constraint predicate) so corrupted RDF syntax
     * never passes validation or reports {@code COHERENT_COMPLETE}.
     */
    static void checkMalformedOwlRdfSyntax(Model model, Set<String> errors) {
        if (model == null || model.isEmpty()) return;
        for (Property listPred : OWL_RDF_LIST_PREDICATES) {
            model.listStatements(null, listPred, (RDFNode) null).forEachRemaining(st -> {
                RDFNode cur = st.getObject();
                Set<Resource> visited = new HashSet<>();
                while (!RDF.nil.equals(cur)) {
                    if (!cur.isResource()) {
                        errors.add("Malformed OWL RDF list on <" + listPred.getURI() + ">: expected list cell resource");
                        return;
                    }
                    Resource cell = cur.asResource();
                    if (!visited.add(cell)) {
                        errors.add("Malformed OWL RDF list on <" + listPred.getURI() + ">: cyclic rdf:List detected");
                        return;
                    }
                    List<Statement> firsts = model.listStatements(cell, RDF.first, (RDFNode) null).toList();
                    List<Statement> rests = model.listStatements(cell, RDF.rest, (RDFNode) null).toList();
                    if (firsts.size() != 1 || rests.size() != 1) {
                        errors.add("Malformed OWL RDF list on <" + listPred.getURI()
                            + ">: expected 1 rdf:first and 1 rdf:rest, found first=" + firsts.size()
                            + ", rest=" + rests.size());
                        return;
                    }
                    cur = rests.getFirst().getObject();
                }
            });
        }

        Set<Resource> restrictions = new HashSet<>();
        model.listSubjectsWithProperty(RDF.type, OWL2.Restriction).forEachRemaining(restrictions::add);
        model.listSubjectsWithProperty(OWL2.onProperty).forEachRemaining(restrictions::add);
        for (Resource restr : restrictions) {
            int onPropCount = model.listStatements(restr, OWL2.onProperty, (RDFNode) null).toList().size();
            if (onPropCount != 1) {
                errors.add("Malformed owl:Restriction " + restr + ": expected exactly 1 owl:onProperty, found " + onPropCount);
                continue;
            }
            for (Property singlePred : SINGLE_FILLER_RESTRICTION_PREDICATES) {
                int count = model.listStatements(restr, singlePred, (RDFNode) null).toList().size();
                if (count > 1) {
                    errors.add("Malformed owl:Restriction " + restr + ": multiple <" + singlePred.getURI() + "> values (" + count + ")");
                }
            }
            int primaryCount = 0;
            for (Property primary : PRIMARY_RESTRICTION_CONSTRAINTS) {
                primaryCount += model.listStatements(restr, primary, (RDFNode) null).toList().size();
            }
            if (primaryCount == 0) {
                errors.add("Malformed owl:Restriction " + restr + ": missing restriction constraint filler");
            } else if (primaryCount > 1) {
                errors.add("Malformed owl:Restriction " + restr + ": multiple primary restriction constraints (" + primaryCount + ")");
            }
        }

        for (Property uniqueExprPred : List.of(OWL2.intersectionOf, OWL2.unionOf, OWL2.oneOf)) {
            Set<Resource> subjects = new HashSet<>();
            model.listSubjectsWithProperty(uniqueExprPred).forEachRemaining(subjects::add);
            for (Resource subj : subjects) {
                int count = model.listStatements(subj, uniqueExprPred, (RDFNode) null).toList().size();
                if (count > 1) {
                    errors.add("Malformed OWL class/datatype expression " + subj
                        + ": multiple <" + uniqueExprPred.getURI() + "> statements (" + count + ")");
                }
            }
        }
    }
}
