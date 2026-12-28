// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;

import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.RdfCanonicalizer;

/**
 * Materializes W3C OWL 2 RL + EL entailments for SHACL data-graph closure and semantic integrity verification,
 * matching independent Python {@code owlrl.OWLRL_Semantics} + EL expansion parity.
 */
final class ShaclEntailmentEngine {
    static final Set<String> METACLASS_TYPES = Set.of(
        OWL2.Class.getURI(), RDFS.Class.getURI(), OWL2.Restriction.getURI(), OWL2.Ontology.getURI(),
        OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(), OWL2.AnnotationProperty.getURI(),
        OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
        OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(), OWL2.AsymmetricProperty.getURI(),
        OWL2.ReflexiveProperty.getURI(), OWL2.IrreflexiveProperty.getURI(), OWL2.AllDisjointClasses.getURI(),
        OWL2.AllDifferent.getURI(), RDF.Property.getURI(), RDFS.Datatype.getURI()
    );

    private ShaclEntailmentEngine() {}

    record FacetConstraint(String facetUri, Literal value) {}

    record ResolvedDatatype(
        List<String> baseDatatypeUris,
        List<FacetConstraint> facets,
        List<List<Literal>> enumerations,
        List<ResolvedDatatype> complements,
        List<List<ResolvedDatatype>> unions
    ) {
        ResolvedDatatype(
            List<String> baseDatatypeUris,
            List<FacetConstraint> facets,
            List<List<Literal>> enumerations
        ) {
            this(baseDatatypeUris, facets, enumerations, List.of(), List.of());
        }

        static ResolvedDatatype merge(List<ResolvedDatatype> parts) {
            List<String> bases = new ArrayList<>();
            List<FacetConstraint> facets = new ArrayList<>();
            List<List<Literal>> enums = new ArrayList<>();
            List<ResolvedDatatype> complements = new ArrayList<>();
            List<List<ResolvedDatatype>> unions = new ArrayList<>();
            for (ResolvedDatatype part : parts) {
                if (part == null) continue;
                for (String b : part.baseDatatypeUris()) {
                    if (!bases.contains(b)) bases.add(b);
                }
                facets.addAll(part.facets());
                enums.addAll(part.enumerations());
                complements.addAll(part.complements());
                unions.addAll(part.unions());
            }
            return new ResolvedDatatype(
                List.copyOf(bases), List.copyOf(facets), List.copyOf(enums),
                List.copyOf(complements), List.copyOf(unions)
            );
        }

        String describe() {
            if (baseDatatypeUris.size() == 1 && enumerations.isEmpty() && complements.isEmpty() && unions.isEmpty()) {
                return "<" + baseDatatypeUris.getFirst() + ">";
            }
            List<String> parts = new ArrayList<>();
            for (String b : baseDatatypeUris) {
                parts.add("<" + b + ">");
            }
            if (!enumerations.isEmpty()) {
                parts.add("owl:oneOf");
            }
            for (ResolvedDatatype comp : complements) {
                parts.add("¬(" + comp.describe() + ")");
            }
            for (List<ResolvedDatatype> union : unions) {
                parts.add("(" + union.stream().map(ResolvedDatatype::describe).reduce((a, b) -> a + " ∪ " + b).orElse("") + ")");
            }
            return parts.isEmpty() ? "rdfs:Datatype" : String.join(" ∩ ", parts);
        }
    }

    private record IntersectionRule(Resource targetClass, List<Resource> members) {}
    private record SomeValuesRule(Resource restriction, Property onProperty, Resource filler, ResolvedDatatype datatypeFiller) {}
    private record AllValuesRule(Resource restriction, Property onProperty, Resource filler) {}
    private record HasValueRule(Resource restriction, Property onProperty, RDFNode value) {}
    private record HasSelfRule(Resource restriction, Property onProperty) {}
    private record MaxCardinalityOneRule(Resource restriction, Property onProperty, Resource onClass) {}
    private record HasKeyRule(Resource targetClass, List<Property> keyProperties) {}
    private record PropertyChainRule(Property targetProperty, List<Property> chain) {}

    static Model materializeShaclEntailments(Model source, boolean includeReflexiveSameAs) {
        Model graph = ProjectService.copy(source);
        Map<Resource, Set<Resource>> superClasses = new HashMap<>();
        Set<Resource> allClassExprs = new HashSet<>();
        Map<Property, Set<Resource>> domains = new HashMap<>();
        Map<Property, Set<Resource>> ranges = new HashMap<>();
        Map<Property, Set<Property>> superProps = new HashMap<>();
        Map<Property, Set<Property>> inverseProps = new HashMap<>();
        Set<Property> transitiveProps = new HashSet<>();
        Set<Property> symmetricProps = new HashSet<>();
        Set<Property> reflexiveProps = new HashSet<>();
        Set<Property> functionalProps = new HashSet<>();
        Set<Property> inverseFunctionalProps = new HashSet<>();
        List<IntersectionRule> intersections = new ArrayList<>();
        List<SomeValuesRule> someValuesRules = new ArrayList<>();
        List<AllValuesRule> allValuesRules = new ArrayList<>();
        List<HasValueRule> hasValueRules = new ArrayList<>();
        List<HasSelfRule> hasSelfRules = new ArrayList<>();
        List<MaxCardinalityOneRule> maxCardOneRules = new ArrayList<>();
        List<HasKeyRule> hasKeyRules = new ArrayList<>();
        List<PropertyChainRule> chainRules = new ArrayList<>();

        source.listSubjectsWithProperty(RDF.type, OWL2.Class).forEachRemaining(cls -> {
            allClassExprs.add(cls);
            if (includeReflexiveSameAs && !OWL2.Thing.equals(cls)) {
                superClasses.computeIfAbsent(cls, k -> new HashSet<>()).add(OWL2.Thing);
                graph.add(cls, RDFS.subClassOf, OWL2.Thing);
            }
        });
        source.listSubjectsWithProperty(RDF.type, RDFS.Class).forEachRemaining(allClassExprs::add);

        source.listStatements(null, OWL2.oneOf, (RDFNode) null).forEachRemaining(st -> {
            Resource cls = st.getSubject();
            allClassExprs.add(cls);
            for (Resource member : safeResourceList(source, st.getObject())) {
                graph.add(member, RDF.type, cls);
            }
        });

        source.listStatements(null, OWL2.intersectionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = safeResourceList(source, st.getObject());
            if (!members.isEmpty()) {
                Resource expr = st.getSubject();
                allClassExprs.add(expr);
                allClassExprs.addAll(members);
                intersections.add(new IntersectionRule(expr, members));
                for (Resource member : members) {
                    superClasses.computeIfAbsent(expr, k -> new HashSet<>()).add(member);
                }
            }
        });

        // scm-uni (owl:unionOf / owl:disjointUnionOf): every union member is a subclass of the union expression
        source.listStatements(null, OWL2.unionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = safeResourceList(source, st.getObject());
            if (!members.isEmpty()) {
                Resource expr = st.getSubject();
                allClassExprs.add(expr);
                allClassExprs.addAll(members);
                for (Resource member : members) {
                    superClasses.computeIfAbsent(member, k -> new HashSet<>()).add(expr);
                }
            }
        });
        source.listStatements(null, OWL2.disjointUnionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = safeResourceList(source, st.getObject());
            if (!members.isEmpty()) {
                Resource expr = st.getSubject();
                allClassExprs.add(expr);
                allClassExprs.addAll(members);
                for (Resource member : members) {
                    superClasses.computeIfAbsent(member, k -> new HashSet<>()).add(expr);
                }
            }
        });

        // Index owl:Restriction (owl:someValuesFrom, owl:allValuesFrom, owl:hasValue, owl:hasSelf, max/exact cardinality 1)
        source.listStatements(null, OWL2.onProperty, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getObject().isURIResource()) return;
            Resource restriction = st.getSubject();
            allClassExprs.add(restriction);
            Property onProp = graph.createProperty(st.getObject().asResource().getURI());
            boolean propIsDataProp = source.contains(st.getObject().asResource(), RDF.type, OWL2.DatatypeProperty);
            source.listObjectsOfProperty(restriction, OWL2.someValuesFrom).forEachRemaining(filler -> {
                if (filler.isResource()) {
                    Resource fillerRes = filler.asResource();
                    boolean dtContext = propIsDataProp
                        || OwlDatatypeSemantics.isDatatypeResource(fillerRes)
                        || source.contains(fillerRes, OWL2.onDatatype, (RDFNode) null)
                        || source.contains(fillerRes, OWL2.datatypeComplementOf, (RDFNode) null)
                        || source.contains(fillerRes, RDF.type, RDFS.Datatype);
                    ResolvedDatatype resolvedDt = resolveDatatypeRange(source, fillerRes, new HashSet<>(), dtContext);
                    if (resolvedDt == null && !OwlDatatypeSemantics.isDatatypeResource(fillerRes)) {
                        allClassExprs.add(fillerRes);
                    }
                    someValuesRules.add(new SomeValuesRule(restriction, onProp, fillerRes, resolvedDt));
                }
            });
            source.listObjectsOfProperty(restriction, OWL2.allValuesFrom).forEachRemaining(filler -> {
                if (filler.isResource() && !OwlDatatypeSemantics.isDatatypeResource(filler.asResource())) {
                    allClassExprs.add(filler.asResource());
                    allValuesRules.add(new AllValuesRule(restriction, onProp, filler.asResource()));
                }
            });
            source.listObjectsOfProperty(restriction, OWL2.hasValue).forEachRemaining(val ->
                hasValueRules.add(new HasValueRule(restriction, onProp, val))
            );
            source.listObjectsOfProperty(restriction, OWL2.hasSelf).forEachRemaining(val -> {
                if (val.isLiteral()) {
                    String lex = val.asLiteral().getLexicalForm().trim();
                    if ("true".equalsIgnoreCase(lex) || "1".equals(lex)) {
                        hasSelfRules.add(new HasSelfRule(restriction, onProp));
                    }
                }
            });
            for (Property unqualifiedCardPred : List.of(OWL2.maxCardinality, OWL2.cardinality)) {
                source.listObjectsOfProperty(restriction, unqualifiedCardPred).forEachRemaining(val -> {
                    if (isIntegerOneLiteral(val)) {
                        maxCardOneRules.add(new MaxCardinalityOneRule(restriction, onProp, null));
                    }
                });
            }
            for (Property qualifiedCardPred : List.of(OWL2.maxQualifiedCardinality, OWL2.qualifiedCardinality)) {
                source.listObjectsOfProperty(restriction, qualifiedCardPred).forEachRemaining(val -> {
                    if (isIntegerOneLiteral(val)) {
                        source.listObjectsOfProperty(restriction, OWL2.onClass).forEachRemaining(clsNode -> {
                            if (clsNode.isResource()) {
                                Resource clsRes = clsNode.asResource();
                                if (!OWL2.Thing.equals(clsRes)) {
                                    allClassExprs.add(clsRes);
                                }
                                maxCardOneRules.add(new MaxCardinalityOneRule(
                                    restriction, onProp, OWL2.Thing.equals(clsRes) ? null : clsRes
                                ));
                            }
                        });
                    }
                });
            }
        });

        // prp-key (owl:hasKey)
        source.listStatements(null, OWL2.hasKey, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> keyRes = safeResourceList(source, st.getObject());
            if (!keyRes.isEmpty() && keyRes.stream().allMatch(Resource::isURIResource)) {
                allClassExprs.add(st.getSubject());
                List<Property> props = keyRes.stream().map(r -> graph.createProperty(r.getURI())).toList();
                hasKeyRules.add(new HasKeyRule(st.getSubject(), props));
            }
        });

        source.listStatements(null, RDFS.subClassOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isResource() && st.getObject().isResource()) {
                allClassExprs.add(st.getSubject());
                allClassExprs.add(st.getObject().asResource());
                superClasses.computeIfAbsent(st.getSubject(), k -> new HashSet<>()).add(st.getObject().asResource());
            }
        });
        source.listStatements(null, OWL2.equivalentClass, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isResource() && st.getObject().isResource()) {
                Resource left = st.getSubject();
                Resource right = st.getObject().asResource();
                allClassExprs.add(left);
                allClassExprs.add(right);
                superClasses.computeIfAbsent(left, k -> new HashSet<>()).add(right);
                superClasses.computeIfAbsent(right, k -> new HashSet<>()).add(left);
            }
        });

        source.listStatements(null, RDFS.domain, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isResource()) {
                allClassExprs.add(st.getObject().asResource());
                domains.computeIfAbsent(graph.createProperty(st.getSubject().getURI()), k -> new HashSet<>())
                    .add(st.getObject().asResource());
            }
        });
        source.listStatements(null, RDFS.range, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isResource()) {
                if (!OwlDatatypeSemantics.isDatatypeResource(st.getObject().asResource())) {
                    allClassExprs.add(st.getObject().asResource());
                }
                ranges.computeIfAbsent(graph.createProperty(st.getSubject().getURI()), k -> new HashSet<>())
                    .add(st.getObject().asResource());
            }
        });
        source.listStatements(null, RDFS.subPropertyOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                superProps.computeIfAbsent(graph.createProperty(st.getSubject().getURI()), k -> new HashSet<>())
                    .add(graph.createProperty(st.getObject().asResource().getURI()));
            }
        });
        source.listStatements(null, OWL2.equivalentProperty, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                Property p1 = graph.createProperty(st.getSubject().getURI());
                Property p2 = graph.createProperty(st.getObject().asResource().getURI());
                superProps.computeIfAbsent(p1, k -> new HashSet<>()).add(p2);
                superProps.computeIfAbsent(p2, k -> new HashSet<>()).add(p1);
            }
        });
        source.listStatements(null, OWL2.inverseOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                Property p1 = graph.createProperty(st.getSubject().getURI());
                Property p2 = graph.createProperty(st.getObject().asResource().getURI());
                inverseProps.computeIfAbsent(p1, k -> new HashSet<>()).add(p2);
                inverseProps.computeIfAbsent(p2, k -> new HashSet<>()).add(p1);
            }
        });
        source.listSubjectsWithProperty(RDF.type, OWL2.TransitiveProperty).forEachRemaining(r -> {
            if (r.isURIResource()) transitiveProps.add(graph.createProperty(r.getURI()));
        });
        source.listSubjectsWithProperty(RDF.type, OWL2.SymmetricProperty).forEachRemaining(r -> {
            if (r.isURIResource()) symmetricProps.add(graph.createProperty(r.getURI()));
        });
        source.listSubjectsWithProperty(RDF.type, OWL2.ReflexiveProperty).forEachRemaining(r -> {
            if (r.isURIResource()) reflexiveProps.add(graph.createProperty(r.getURI()));
        });
        source.listSubjectsWithProperty(RDF.type, OWL2.FunctionalProperty).forEachRemaining(r -> {
            if (r.isURIResource()) functionalProps.add(graph.createProperty(r.getURI()));
        });
        source.listSubjectsWithProperty(RDF.type, OWL2.InverseFunctionalProperty).forEachRemaining(r -> {
            if (r.isURIResource()) inverseFunctionalProps.add(graph.createProperty(r.getURI()));
        });
        source.listStatements(null, OWL2.propertyChainAxiom, (RDFNode) null).forEachRemaining(st -> {
            if (!st.getSubject().isURIResource()) return;
            List<Resource> chainRes = safeResourceList(source, st.getObject());
            if (chainRes.isEmpty() || !chainRes.stream().allMatch(Resource::isURIResource)) return;
            List<Property> chainProps = chainRes.stream().map(r -> graph.createProperty(r.getURI())).toList();
            chainRules.add(new PropertyChainRule(graph.createProperty(st.getSubject().getURI()), chainProps));
        });

        closeTransitively(superProps);

        boolean sameAsInTBox = includeReflexiveSameAs && source.contains(null, null, OWL2.sameAs);
        if (sameAsInTBox) {
            materializeReflexiveSameAs(graph);
        }

        int maxFixpointIterations = 256;
        int totalEntailed = 0;
        for (int pass = 0; pass < maxFixpointIterations; pass++) {
            List<Statement> inferred = new ArrayList<>();
            Set<Triple> passSeen = new HashSet<>();
            boolean schemaExpanded = advanceSchemaSubsumption(
                superClasses, allClassExprs, superProps, domains, intersections,
                someValuesRules, allValuesRules, hasValueRules, hasSelfRules, graph
            );

            if (!reflexiveProps.isEmpty()) {
                Set<Resource> individuals = collectAboxIndividuals(graph);
                for (Property rp : reflexiveProps) {
                    for (Resource ind : individuals) {
                        enqueueInferred(graph, inferred, passSeen, ind, rp, ind);
                    }
                }
            }

            // OWL 2 EL ObjectHasSelf: (x, rdf:type, R) <=> (x, P, x)
            for (HasSelfRule hs : hasSelfRules) {
                graph.listSubjectsWithProperty(RDF.type, hs.restriction()).forEachRemaining(x ->
                    enqueueInferred(graph, inferred, passSeen, x, hs.onProperty(), x)
                );
                graph.listStatements(null, hs.onProperty(), (RDFNode) null).forEachRemaining(st -> {
                    if (st.getObject().isResource() && st.getSubject().equals(st.getObject().asResource())) {
                        enqueueInferred(graph, inferred, passSeen, st.getSubject(), RDF.type, hs.restriction());
                    }
                });
            }

            for (var entry : superProps.entrySet()) {
                Property subProp = entry.getKey();
                Set<Property> supers = entry.getValue();
                graph.listStatements(null, subProp, (RDFNode) null).forEachRemaining(st -> {
                    for (Property sp : supers) {
                        enqueueInferred(graph, inferred, passSeen, st.getSubject(), sp, st.getObject());
                    }
                });
            }

            for (var entry : inverseProps.entrySet()) {
                Property p = entry.getKey();
                Set<Property> invs = entry.getValue();
                graph.listStatements(null, p, (RDFNode) null).forEachRemaining(st -> {
                    if (!st.getObject().isResource()) return;
                    Resource objRes = st.getObject().asResource();
                    for (Property inv : invs) {
                        enqueueInferred(graph, inferred, passSeen, objRes, inv, st.getSubject());
                    }
                });
            }

            for (Property sym : symmetricProps) {
                graph.listStatements(null, sym, (RDFNode) null).forEachRemaining(st -> {
                    if (st.getObject().isResource()) {
                        enqueueInferred(graph, inferred, passSeen, st.getObject().asResource(), sym, st.getSubject());
                    }
                });
            }

            for (Property trp : transitiveProps) {
                Map<Resource, List<Resource>> edges = new HashMap<>();
                graph.listStatements(null, trp, (RDFNode) null).forEachRemaining(st -> {
                    if (st.getObject().isResource()) {
                        edges.computeIfAbsent(st.getSubject(), k -> new ArrayList<>()).add(st.getObject().asResource());
                    }
                });
                for (Resource sourceNode : edges.keySet()) {
                    Set<Resource> visited = new HashSet<>();
                    Deque<Resource> queue = new ArrayDeque<>(edges.get(sourceNode));
                    visited.addAll(edges.get(sourceNode));
                    while (!queue.isEmpty()) {
                        Resource mid = queue.removeFirst();
                        List<Resource> nexts = edges.get(mid);
                        if (nexts == null) continue;
                        for (Resource targetNode : nexts) {
                            if (visited.add(targetNode)) {
                                queue.addLast(targetNode);
                                enqueueInferred(graph, inferred, passSeen, sourceNode, trp, targetNode);
                                if (totalEntailed + inferred.size() > ValidationService.MAX_SHACL_ENTAILED_TRIPLES) {
                                    throw new ChangeSetRejectedException(
                                        "SHACL entailment closure exceeded the " + ValidationService.MAX_SHACL_ENTAILED_TRIPLES
                                            + "-triple safety ceiling; decompose unbounded transitive chains"
                                    );
                                }
                            }
                        }
                    }
                }
            }

            for (PropertyChainRule rule : chainRules) {
                Set<Map.Entry<Resource, Resource>> pairs = evaluateChain(graph, rule.chain());
                for (var pair : pairs) {
                    enqueueInferred(graph, inferred, passSeen, pair.getKey(), rule.targetProperty(), pair.getValue());
                }
            }

            for (Property fp : functionalProps) {
                Map<Resource, List<Resource>> bySubject = new HashMap<>();
                graph.listStatements(null, fp, (RDFNode) null).forEachRemaining(st -> {
                    if (st.getObject().isResource()) {
                        bySubject.computeIfAbsent(st.getSubject(), k -> new ArrayList<>()).add(st.getObject().asResource());
                    }
                });
                for (List<Resource> objs : bySubject.values()) {
                    if (objs.size() < 2) continue;
                    Resource first = objs.getFirst();
                    for (int i = 1; i < objs.size(); i++) {
                        Resource other = objs.get(i);
                        if (!first.equals(other)) {
                            enqueueInferred(graph, inferred, passSeen, first, OWL2.sameAs, other);
                            enqueueInferred(graph, inferred, passSeen, other, OWL2.sameAs, first);
                        }
                    }
                }
            }
            for (Property ifp : inverseFunctionalProps) {
                Map<Resource, List<Resource>> byResourceObj = new HashMap<>();
                List<Map.Entry<Node, List<Resource>>> literalBuckets = new ArrayList<>();
                graph.listStatements(null, ifp, (RDFNode) null).forEachRemaining(st -> {
                    RDFNode obj = st.getObject();
                    if (obj.isResource()) {
                        byResourceObj.computeIfAbsent(obj.asResource(), k -> new ArrayList<>()).add(st.getSubject());
                    } else if (obj.isLiteral()) {
                        Node canonObj = RdfCanonicalizer.canonicalizeNode(obj.asNode());
                        List<Resource> bucket = null;
                        for (var entry : literalBuckets) {
                            if (nodesValueEqual(entry.getKey(), canonObj)) {
                                bucket = entry.getValue();
                                break;
                            }
                        }
                        if (bucket == null) {
                            bucket = new ArrayList<>();
                            literalBuckets.add(Map.entry(canonObj, bucket));
                        }
                        bucket.add(st.getSubject());
                    }
                });
                for (List<Resource> subjs : byResourceObj.values()) {
                    entailSameAsClique(graph, inferred, passSeen, subjs);
                }
                for (var entry : literalBuckets) {
                    entailSameAsClique(graph, inferred, passSeen, entry.getValue());
                }
            }

            // prp-key (owl:hasKey)
            for (HasKeyRule hk : hasKeyRules) {
                List<Resource> candidates = graph.listSubjectsWithProperty(RDF.type, hk.targetClass()).toList();
                for (int i = 0; i < candidates.size(); i++) {
                    Resource x = candidates.get(i);
                    for (int j = i + 1; j < candidates.size(); j++) {
                        Resource y = candidates.get(j);
                        if (x.equals(y)) continue;
                        if (sharesAllKeyProperties(graph, x, y, hk.keyProperties())) {
                            enqueueInferred(graph, inferred, passSeen, x, OWL2.sameAs, y);
                            enqueueInferred(graph, inferred, passSeen, y, OWL2.sameAs, x);
                        }
                    }
                }
            }

            // cls-maxc2 / cls-maxqc3 / cls-maxqc4 (owl:maxCardinality 1, owl:cardinality 1 & qualified variants)
            for (MaxCardinalityOneRule mc : maxCardOneRules) {
                graph.listSubjectsWithProperty(RDF.type, mc.restriction()).forEachRemaining(u -> {
                    List<Resource> ys = new ArrayList<>();
                    graph.listObjectsOfProperty(u, mc.onProperty()).forEachRemaining(obj -> {
                        if (!obj.isResource()) return;
                        Resource y = obj.asResource();
                        if (mc.onClass() == null || graph.contains(y, RDF.type, mc.onClass())) {
                            ys.add(y);
                        }
                    });
                    if (ys.size() < 2) return;
                    Resource first = ys.getFirst();
                    for (int i = 1; i < ys.size(); i++) {
                        Resource other = ys.get(i);
                        if (!first.equals(other)) {
                            enqueueInferred(graph, inferred, passSeen, first, OWL2.sameAs, other);
                            enqueueInferred(graph, inferred, passSeen, other, OWL2.sameAs, first);
                        }
                    }
                });
            }

            // owl:sameAs (eq-sym, eq-trans, eq-rep-s, eq-rep-p, eq-rep-o), ignoring trivial reflexive self-pairs
            if (graph.contains(null, OWL2.sameAs, (RDFNode) null)) {
                List<Statement> sameTriples = graph.listStatements(null, OWL2.sameAs, (RDFNode) null).toList();
                Map<Resource, Set<Resource>> eqMap = new HashMap<>();
                for (Statement st : sameTriples) {
                    if (!st.getObject().isResource()) continue;
                    Resource a = st.getSubject();
                    Resource b = st.getObject().asResource();
                    if (a.equals(b)) continue;
                    eqMap.computeIfAbsent(a, k -> new HashSet<>()).add(b);
                    eqMap.computeIfAbsent(b, k -> new HashSet<>()).add(a);
                    enqueueInferred(graph, inferred, passSeen, b, OWL2.sameAs, a);
                }
                for (var entry : eqMap.entrySet()) {
                    Resource a = entry.getKey();
                    for (Resource mid : entry.getValue()) {
                        for (Resource c : eqMap.getOrDefault(mid, Set.of())) {
                            if (!a.equals(c)) {
                                enqueueInferred(graph, inferred, passSeen, a, OWL2.sameAs, c);
                            }
                        }
                    }
                }
                for (var entry : eqMap.entrySet()) {
                    Resource s1 = entry.getKey();
                    Set<Resource> eqPeers = entry.getValue();
                    graph.listStatements(s1, null, (RDFNode) null).forEachRemaining(st -> {
                        if (OWL2.sameAs.equals(st.getPredicate())) return;
                        for (Resource s2 : eqPeers) {
                            enqueueInferred(graph, inferred, passSeen, s2, st.getPredicate(), st.getObject());
                        }
                    });
                    if (s1.isURIResource()) {
                        Property p1 = graph.createProperty(s1.getURI());
                        graph.listStatements(null, p1, (RDFNode) null).forEachRemaining(st -> {
                            for (Resource p2Res : eqPeers) {
                                if (p2Res.isURIResource()) {
                                    enqueueInferred(graph, inferred, passSeen, st.getSubject(), graph.createProperty(p2Res.getURI()), st.getObject());
                                }
                            }
                        });
                    }
                    graph.listStatements(null, null, s1).forEachRemaining(st -> {
                        if (OWL2.sameAs.equals(st.getPredicate())) return;
                        for (Resource o2 : eqPeers) {
                            enqueueInferred(graph, inferred, passSeen, st.getSubject(), st.getPredicate(), o2);
                        }
                    });
                }
            }

            for (var entry : domains.entrySet()) {
                Property p = entry.getKey();
                List<Resource> validDomains = entry.getValue().stream().filter(dc -> !OwlDatatypeSemantics.isDatatypeResource(dc)).toList();
                if (validDomains.isEmpty()) continue;
                graph.listStatements(null, p, (RDFNode) null).forEachRemaining(st -> {
                    if (!st.getSubject().isResource()) return;
                    for (Resource dc : validDomains) {
                        enqueueInferred(graph, inferred, passSeen, st.getSubject(), RDF.type, dc);
                    }
                });
            }
            for (var entry : ranges.entrySet()) {
                Property p = entry.getKey();
                List<Resource> validRanges = entry.getValue().stream().filter(rc -> !OwlDatatypeSemantics.isDatatypeResource(rc)).toList();
                if (validRanges.isEmpty()) continue;
                graph.listStatements(null, p, (RDFNode) null).forEachRemaining(st -> {
                    if (!st.getObject().isResource()) return;
                    Resource objRes = st.getObject().asResource();
                    for (Resource rc : validRanges) {
                        enqueueInferred(graph, inferred, passSeen, objRes, RDF.type, rc);
                    }
                });
            }

            // cls-svf1 / cls-svf2 (supporting ObjectSomeValuesFrom and DataSomeValuesFrom including faceted owl:onDatatype)
            for (SomeValuesRule svf : someValuesRules) {
                boolean thingFiller = OWL2.Thing.equals(svf.filler());
                ResolvedDatatype datatypeFiller = svf.datatypeFiller();
                graph.listStatements(null, svf.onProperty(), (RDFNode) null).forEachRemaining(st -> {
                    RDFNode obj = st.getObject();
                    if (datatypeFiller != null) {
                        if (!obj.isLiteral()) return;
                        Literal lit = obj.asLiteral();
                        String actualDt = !lit.getLanguage().isBlank()
                            ? RDF.dtLangString.getURI()
                            : (lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI());
                        if (satisfiesResolvedDatatype(lit, actualDt, datatypeFiller)) {
                            enqueueInferred(graph, inferred, passSeen, st.getSubject(), RDF.type, svf.restriction());
                        }
                        return;
                    }
                    if (!obj.isResource()) return;
                    Resource y = obj.asResource();
                    if (thingFiller || graph.contains(y, RDF.type, svf.filler())) {
                        enqueueInferred(graph, inferred, passSeen, st.getSubject(), RDF.type, svf.restriction());
                    }
                });
            }

            // cls-avf (owl:allValuesFrom)
            for (AllValuesRule avf : allValuesRules) {
                graph.listSubjectsWithProperty(RDF.type, avf.restriction()).forEachRemaining(u ->
                    graph.listObjectsOfProperty(u, avf.onProperty()).forEachRemaining(v -> {
                        if (v.isResource()) {
                            enqueueInferred(graph, inferred, passSeen, v.asResource(), RDF.type, avf.filler());
                        }
                    })
                );
            }

            // cls-hv1 / cls-hv2 (owl:hasValue)
            for (HasValueRule hv : hasValueRules) {
                graph.listSubjectsWithProperty(RDF.type, hv.restriction()).forEachRemaining(x ->
                    enqueueInferred(graph, inferred, passSeen, x, hv.onProperty(), hv.value())
                );
                graph.listStatements(null, hv.onProperty(), (RDFNode) null).forEachRemaining(st -> {
                    if (nodesValueEqual(st.getObject().asNode(), hv.value().asNode())) {
                        enqueueInferred(graph, inferred, passSeen, st.getSubject(), RDF.type, hv.restriction());
                    }
                });
            }

            for (var entry : superClasses.entrySet()) {
                Resource subCls = entry.getKey();
                Set<Resource> supers = entry.getValue();
                graph.listSubjectsWithProperty(RDF.type, subCls).forEachRemaining(subj -> {
                    for (Resource sc : supers) {
                        enqueueInferred(graph, inferred, passSeen, subj, RDF.type, sc);
                    }
                });
            }

            for (IntersectionRule rule : intersections) {
                Resource anchor = rule.members().stream().filter(m -> !OWL2.Thing.equals(m)).findFirst().orElse(null);
                List<Resource> candidates = new ArrayList<>();
                if (anchor != null) {
                    graph.listSubjectsWithProperty(RDF.type, anchor).forEachRemaining(candidates::add);
                } else {
                    graph.listSubjectsWithProperty(RDF.type).forEachRemaining(candidates::add);
                }
                for (Resource subj : candidates) {
                    if (graph.contains(subj, RDF.type, rule.targetClass())) continue;
                    boolean allMatch = true;
                    for (Resource req : rule.members()) {
                        if (!OWL2.Thing.equals(req) && !req.equals(anchor) && !graph.contains(subj, RDF.type, req)) {
                            allMatch = false;
                            break;
                        }
                    }
                    if (allMatch) {
                        enqueueInferred(graph, inferred, passSeen, subj, RDF.type, rule.targetClass());
                    }
                }
            }

            if (inferred.isEmpty() && !schemaExpanded) break;
            totalEntailed += inferred.size();
            if (totalEntailed > ValidationService.MAX_SHACL_ENTAILED_TRIPLES) {
                throw new ChangeSetRejectedException(
                    "SHACL entailment closure exceeded the " + ValidationService.MAX_SHACL_ENTAILED_TRIPLES
                        + "-triple safety ceiling; decompose unbounded transitive chains"
                );
            }
            if (!inferred.isEmpty()) graph.add(inferred);
        }

        // Materialize OWL 2 RL cls-thing / cls-nothing1, scm-cls / scm-op / scm-dp / scm-spo / scm-eqp,
        // and eq-ref once at closure completion so SHACL shapes targeting owl:Class, rdfs:subClassOf,
        // owl:equivalentClass, rdfs:subPropertyOf, owl:equivalentProperty, or sh:closed match
        // owlrl.OWLRL_Semantics 1:1.
        if (includeReflexiveSameAs) {
            materializeNamedClassSubsumptions(graph, allClassExprs, superClasses, superProps, domains, ranges);
            materializeReflexiveSameAs(graph);
        }
        return graph;
    }

    static boolean isIntegerOneLiteral(RDFNode node) {
        if (node == null || !node.isLiteral()) return false;
        Literal lit = node.asLiteral();
        if (!lit.getLanguage().isBlank()) return false;
        String dt = lit.getDatatypeURI();
        if (dt != null && !OwlDatatypeSemantics.XSD_INTEGER_SUBTYPES.contains(dt)) return false;
        try {
            return new BigInteger(lit.getLexicalForm().trim()).equals(BigInteger.ONE);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    static boolean isPositiveIntegerLiteral(RDFNode node) {
        if (node == null || !node.isLiteral()) return false;
        Literal lit = node.asLiteral();
        if (!lit.getLanguage().isBlank()) return false;
        String dt = lit.getDatatypeURI();
        if (dt != null && !OwlDatatypeSemantics.XSD_INTEGER_SUBTYPES.contains(dt)) return false;
        try {
            return new BigInteger(lit.getLexicalForm().trim()).signum() > 0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static void materializeNamedClassSubsumptions(
        Model graph,
        Set<Resource> allClassExprs,
        Map<Resource, Set<Resource>> superClasses,
        Map<Property, Set<Property>> superProps,
        Map<Property, Set<Resource>> domains,
        Map<Property, Set<Resource>> ranges
    ) {
        graph.add(OWL2.Thing, RDF.type, OWL2.Class);
        graph.add(OWL2.Nothing, RDF.type, OWL2.Class);
        graph.listStatements(null, RDFS.subClassOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isResource() && st.getObject().isResource()) {
                superClasses.computeIfAbsent(st.getSubject(), k -> new HashSet<>()).add(st.getObject().asResource());
            }
        });
        graph.listStatements(null, OWL2.equivalentClass, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isResource() && st.getObject().isResource()) {
                Resource left = st.getSubject();
                Resource right = st.getObject().asResource();
                superClasses.computeIfAbsent(left, k -> new HashSet<>()).add(right);
                superClasses.computeIfAbsent(right, k -> new HashSet<>()).add(left);
            }
        });
        closeTransitively(superClasses);
        Set<Resource> namedClasses = new LinkedHashSet<>();
        namedClasses.add(OWL2.Thing);
        namedClasses.add(OWL2.Nothing);
        for (Resource expr : allClassExprs) {
            if (expr.isURIResource()) {
                namedClasses.add(expr);
            }
        }
        graph.listSubjectsWithProperty(RDF.type, OWL2.Class).forEachRemaining(cls -> {
            if (cls.isURIResource()) namedClasses.add(cls);
        });
        graph.listSubjectsWithProperty(RDF.type, RDFS.Class).forEachRemaining(cls -> {
            if (cls.isURIResource()) namedClasses.add(cls);
        });
        graph.listStatements(null, RDFS.subClassOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) namedClasses.add(st.getSubject());
            if (st.getObject().isURIResource()) namedClasses.add(st.getObject().asResource());
        });
        graph.listStatements(null, OWL2.equivalentClass, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) namedClasses.add(st.getSubject());
            if (st.getObject().isURIResource()) namedClasses.add(st.getObject().asResource());
        });
        for (Resource cls : namedClasses) {
            graph.add(cls, RDFS.subClassOf, cls);
            boolean isOwlClass = graph.contains(cls, RDF.type, OWL2.Class);
            boolean isRdfsClass = graph.contains(cls, RDF.type, RDFS.Class);
            if (isOwlClass || isRdfsClass) {
                graph.add(cls, OWL2.equivalentClass, cls);
            }
            if (isOwlClass) {
                graph.add(cls, RDFS.subClassOf, OWL2.Thing);
                graph.add(OWL2.Nothing, RDFS.subClassOf, cls);
                if (!OWL2.Thing.equals(cls)) {
                    superClasses.computeIfAbsent(cls, k -> new HashSet<>()).add(OWL2.Thing);
                }
            }
            for (Resource sup : superClasses.getOrDefault(cls, Set.of())) {
                if (sup.isURIResource()) {
                    graph.add(cls, RDFS.subClassOf, sup);
                    if (superClasses.getOrDefault(sup, Set.of()).contains(cls)) {
                        graph.add(cls, OWL2.equivalentClass, sup);
                        graph.add(cls, OWL2.equivalentClass, cls);
                    }
                }
            }
        }

        // Materialize OWL 2 RL scm-op, scm-dp, scm-spo, scm-eqp1, scm-eqp2 for named properties
        graph.listStatements(null, RDFS.subPropertyOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                superProps.computeIfAbsent(graph.createProperty(st.getSubject().getURI()), k -> new HashSet<>())
                    .add(graph.createProperty(st.getObject().asResource().getURI()));
            }
        });
        graph.listStatements(null, OWL2.equivalentProperty, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                Property p1 = graph.createProperty(st.getSubject().getURI());
                Property p2 = graph.createProperty(st.getObject().asResource().getURI());
                superProps.computeIfAbsent(p1, k -> new HashSet<>()).add(p2);
                superProps.computeIfAbsent(p2, k -> new HashSet<>()).add(p1);
            }
        });
        closeTransitively(superProps);
        Set<Property> namedProps = new LinkedHashSet<>();
        graph.listSubjectsWithProperty(RDF.type, OWL2.ObjectProperty).forEachRemaining(prop -> {
            if (prop.isURIResource()) namedProps.add(graph.createProperty(prop.getURI()));
        });
        graph.listSubjectsWithProperty(RDF.type, OWL2.DatatypeProperty).forEachRemaining(prop -> {
            if (prop.isURIResource()) namedProps.add(graph.createProperty(prop.getURI()));
        });
        for (Property prop : namedProps) {
            graph.add(prop, RDFS.subPropertyOf, prop);
            graph.add(prop, OWL2.equivalentProperty, prop);
        }
        for (var entry : superProps.entrySet()) {
            Property sub = entry.getKey();
            for (Property sup : entry.getValue()) {
                graph.add(sub, RDFS.subPropertyOf, sup);
                if (superProps.getOrDefault(sup, Set.of()).contains(sub)) {
                    graph.add(sub, OWL2.equivalentProperty, sup);
                    graph.add(sub, OWL2.equivalentProperty, sub);
                    graph.add(sub, RDFS.subPropertyOf, sub);
                }
            }
        }

        // Materialize OWL 2 RL scm-dom1, scm-dom2, scm-rng1, scm-rng2
        graph.listStatements(null, RDFS.domain, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isResource()) {
                domains.computeIfAbsent(graph.createProperty(st.getSubject().getURI()), k -> new HashSet<>())
                    .add(st.getObject().asResource());
            }
        });
        graph.listStatements(null, RDFS.range, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isResource()) {
                ranges.computeIfAbsent(graph.createProperty(st.getSubject().getURI()), k -> new HashSet<>())
                    .add(st.getObject().asResource());
            }
        });
        for (var entry : domains.entrySet()) {
            Property prop = entry.getKey();
            Set<Resource> doms = entry.getValue();
            List<Resource> snapshot = new ArrayList<>(doms);
            for (Resource c1 : snapshot) {
                for (Resource c2 : superClasses.getOrDefault(c1, Set.of())) {
                    if (c2.isURIResource()) {
                        graph.add(prop, RDFS.domain, c2);
                        doms.add(c2);
                    }
                }
            }
        }
        for (var entry : superProps.entrySet()) {
            Property sub = entry.getKey();
            for (Property sup : entry.getValue()) {
                for (Resource c : domains.getOrDefault(sup, Set.of())) {
                    graph.add(sub, RDFS.domain, c);
                    domains.computeIfAbsent(sub, k -> new HashSet<>()).add(c);
                }
            }
        }
        for (var entry : ranges.entrySet()) {
            Property prop = entry.getKey();
            Set<Resource> rngs = entry.getValue();
            List<Resource> snapshot = new ArrayList<>(rngs);
            for (Resource c1 : snapshot) {
                for (Resource c2 : superClasses.getOrDefault(c1, Set.of())) {
                    if (c2.isURIResource()) {
                        graph.add(prop, RDFS.range, c2);
                        rngs.add(c2);
                    }
                }
            }
        }
        for (var entry : superProps.entrySet()) {
            Property sub = entry.getKey();
            for (Property sup : entry.getValue()) {
                for (Resource c : ranges.getOrDefault(sup, Set.of())) {
                    graph.add(sub, RDFS.range, c);
                    ranges.computeIfAbsent(sub, k -> new HashSet<>()).add(c);
                }
            }
        }
    }

    static boolean nodesValueEqual(Node a, Node b) {
        if (a == null || b == null) return false;
        if (a.isLiteral() && b.isLiteral()) {
            return OwlDatatypeSemantics.areLiteralsValueEqual(a, b);
        }
        return a.sameValueAs(b);
    }

    private static void materializeReflexiveSameAs(Model graph) {
        Set<Resource> resources = new HashSet<>();
        graph.listStatements().forEachRemaining(st -> {
            resources.add(st.getSubject());
            resources.add(st.getPredicate());
            if (st.getObject().isResource()) {
                resources.add(st.getObject().asResource());
            }
        });
        for (Resource r : resources) {
            graph.add(r, OWL2.sameAs, r);
        }
    }

    private static boolean sharesAllKeyProperties(Model graph, Resource x, Resource y, List<Property> keyProps) {
        for (Property kp : keyProps) {
            List<RDFNode> xVals = graph.listObjectsOfProperty(x, kp).toList();
            if (xVals.isEmpty()) return false;
            List<RDFNode> yVals = graph.listObjectsOfProperty(y, kp).toList();
            if (yVals.isEmpty()) return false;
            boolean matched = false;
            for (RDFNode xv : xVals) {
                for (RDFNode yv : yVals) {
                    if (nodesValueEqual(xv.asNode(), yv.asNode())
                        || (xv.isResource() && yv.isResource() && graph.contains(xv.asResource(), OWL2.sameAs, yv.asResource()))) {
                        matched = true;
                        break;
                    }
                }
                if (matched) break;
            }
            if (!matched) return false;
        }
        return true;
    }

    static <T> void closeTransitively(Map<T, Set<T>> edges) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (T key : new ArrayList<>(edges.keySet())) {
                Set<T> targets = edges.get(key);
                List<T> snapshot = new ArrayList<>(targets);
                for (T mid : snapshot) {
                    Set<T> next = edges.get(mid);
                    if (next != null) {
                        for (T n : next) {
                            if (!key.equals(n) && targets.add(n)) changed = true;
                        }
                    }
                }
            }
        }
    }

    private static boolean advanceSchemaSubsumption(
        Map<Resource, Set<Resource>> superClasses,
        Set<Resource> allClassExprs,
        Map<Property, Set<Property>> superProps,
        Map<Property, Set<Resource>> domains,
        List<IntersectionRule> intersections,
        List<SomeValuesRule> someValuesRules,
        List<AllValuesRule> allValuesRules,
        List<HasValueRule> hasValueRules,
        List<HasSelfRule> hasSelfRules,
        Model graph
    ) {
        boolean changed = false;
        closeTransitively(superClasses);
        // OWL 2 Direct Semantics domain propagation: ∃p.D ⊑ Domain(q), ∃p.{v} ⊑ Domain(q), ∃p.Self ⊑ Domain(q) for all q ⊒ p
        for (SomeValuesRule svf : someValuesRules) {
            if (propagateRestrictionDomain(svf.restriction(), svf.onProperty(), superProps, domains, superClasses)) {
                changed = true;
            }
        }
        for (HasValueRule hv : hasValueRules) {
            if (propagateRestrictionDomain(hv.restriction(), hv.onProperty(), superProps, domains, superClasses)) {
                changed = true;
            }
        }
        for (HasSelfRule hs : hasSelfRules) {
            if (propagateRestrictionDomain(hs.restriction(), hs.onProperty(), superProps, domains, superClasses)) {
                changed = true;
            }
        }
        for (SomeValuesRule svf1 : someValuesRules) {
            ResolvedDatatype dt1 = svf1.datatypeFiller();
            for (SomeValuesRule svf2 : someValuesRules) {
                if (svf1.restriction().equals(svf2.restriction())) continue;
                if (!isSubOrEqual(superProps, svf1.onProperty(), svf2.onProperty())) continue;
                ResolvedDatatype dt2 = svf2.datatypeFiller();
                boolean fillerSubsumed;
                if (dt1 != null && dt2 != null) {
                    fillerSubsumed = dt2.facets().isEmpty()
                        && dt2.enumerations().isEmpty()
                        && dt2.complements().isEmpty()
                        && dt2.unions().isEmpty()
                        && dt2.baseDatatypeUris().size() == 1
                        && dt1.baseDatatypeUris().stream().anyMatch(
                            b -> OwlDatatypeSemantics.isDatatypeSubsumed(b, dt2.baseDatatypeUris().getFirst())
                        );
                } else {
                    fillerSubsumed = dt1 == null && dt2 == null
                        && (OWL2.Thing.equals(svf2.filler()) || isSubOrEqual(superClasses, svf1.filler(), svf2.filler()));
                }
                if (fillerSubsumed) {
                    if (superClasses.computeIfAbsent(svf1.restriction(), k -> new HashSet<>()).add(svf2.restriction())) {
                        changed = true;
                    }
                }
            }
        }
        for (AllValuesRule avf1 : allValuesRules) {
            for (AllValuesRule avf2 : allValuesRules) {
                if (avf1.restriction().equals(avf2.restriction())) continue;
                // scm-avf1 (covariant filler on same property) & scm-avf2 (contravariant property on same/super filler)
                if (isSubOrEqual(superProps, avf2.onProperty(), avf1.onProperty())
                    && (OWL2.Thing.equals(avf2.filler()) || isSubOrEqual(superClasses, avf1.filler(), avf2.filler()))) {
                    if (superClasses.computeIfAbsent(avf1.restriction(), k -> new HashSet<>()).add(avf2.restriction())) {
                        changed = true;
                    }
                }
            }
        }
        for (HasSelfRule hs1 : hasSelfRules) {
            for (HasSelfRule hs2 : hasSelfRules) {
                if (!hs1.restriction().equals(hs2.restriction()) && isSubOrEqual(superProps, hs1.onProperty(), hs2.onProperty())) {
                    if (superClasses.computeIfAbsent(hs1.restriction(), k -> new HashSet<>()).add(hs2.restriction())) {
                        changed = true;
                    }
                }
            }
            for (SomeValuesRule svf2 : someValuesRules) {
                if (OWL2.Thing.equals(svf2.filler()) && isSubOrEqual(superProps, hs1.onProperty(), svf2.onProperty())) {
                    if (superClasses.computeIfAbsent(hs1.restriction(), k -> new HashSet<>()).add(svf2.restriction())) {
                        changed = true;
                    }
                }
            }
        }
        for (HasValueRule hv1 : hasValueRules) {
            for (HasValueRule hv2 : hasValueRules) {
                if (hv1.restriction().equals(hv2.restriction())) continue;
                if (isSubOrEqual(superProps, hv1.onProperty(), hv2.onProperty())
                    && nodesValueEqual(hv1.value().asNode(), hv2.value().asNode())) {
                    if (superClasses.computeIfAbsent(hv1.restriction(), k -> new HashSet<>()).add(hv2.restriction())) {
                        changed = true;
                    }
                }
            }
            if (hv1.value().isResource()) {
                Resource valRes = hv1.value().asResource();
                for (SomeValuesRule svf2 : someValuesRules) {
                    if (svf2.datatypeFiller() != null) continue;
                    if (!isSubOrEqual(superProps, hv1.onProperty(), svf2.onProperty())) continue;
                    if (OWL2.Thing.equals(svf2.filler()) || graph.contains(valRes, RDF.type, svf2.filler())) {
                        if (superClasses.computeIfAbsent(hv1.restriction(), k -> new HashSet<>()).add(svf2.restriction())) {
                            changed = true;
                        }
                    }
                }
            } else if (hv1.value().isLiteral()) {
                Literal lit = hv1.value().asLiteral();
                String actualDt = !lit.getLanguage().isBlank()
                    ? RDF.dtLangString.getURI()
                    : (lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI());
                for (SomeValuesRule svf2 : someValuesRules) {
                    if (svf2.datatypeFiller() == null) continue;
                    if (!isSubOrEqual(superProps, hv1.onProperty(), svf2.onProperty())) continue;
                    if (satisfiesResolvedDatatype(lit, actualDt, svf2.datatypeFiller())) {
                        if (superClasses.computeIfAbsent(hv1.restriction(), k -> new HashSet<>()).add(svf2.restriction())) {
                            changed = true;
                        }
                    }
                }
            }
        }
        for (IntersectionRule rule : intersections) {
            for (Resource candidate : allClassExprs) {
                if (candidate.equals(rule.targetClass())) continue;
                boolean allHold = true;
                for (Resource member : rule.members()) {
                    if (!OWL2.Thing.equals(member) && !isSubOrEqual(superClasses, candidate, member)) {
                        allHold = false;
                        break;
                    }
                }
                if (allHold && superClasses.computeIfAbsent(candidate, k -> new HashSet<>()).add(rule.targetClass())) {
                    changed = true;
                }
            }
        }
        if (changed) closeTransitively(superClasses);
        return changed;
    }

    private static boolean propagateRestrictionDomain(
        Resource restriction,
        Property onProperty,
        Map<Property, Set<Property>> superProps,
        Map<Property, Set<Resource>> domains,
        Map<Resource, Set<Resource>> superClasses
    ) {
        boolean changed = false;
        Set<Property> targetProps = new HashSet<>();
        targetProps.add(onProperty);
        targetProps.addAll(superProps.getOrDefault(onProperty, Set.of()));
        for (Property p : targetProps) {
            for (Resource dom : domains.getOrDefault(p, Set.of())) {
                if (OwlDatatypeSemantics.isDatatypeResource(dom)) continue;
                if (superClasses.computeIfAbsent(restriction, k -> new HashSet<>()).add(dom)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static <T> boolean isSubOrEqual(Map<T, Set<T>> closure, T sub, T sup) {
        return sub.equals(sup) || closure.getOrDefault(sub, Set.of()).contains(sup);
    }

    static Set<Resource> collectAboxIndividuals(Model graph) {
        Set<Resource> individuals = new HashSet<>();
        Set<Resource> metaclassNodes = new HashSet<>();
        Set<Property> annotationProps = new HashSet<>();

        graph.listStatements(null, RDF.type, (RDFNode) null).forEachRemaining(st -> {
            Resource subj = st.getSubject();
            RDFNode obj = st.getObject();
            if (!obj.isResource()) return;
            Resource typeRes = obj.asResource();
            if (OWL2.AnnotationProperty.equals(typeRes) && subj.isURIResource()) {
                annotationProps.add(graph.createProperty(subj.getURI()));
            }
            if (OWL2.NamedIndividual.equals(typeRes)) {
                individuals.add(subj);
                return;
            }
            if (typeRes.isURIResource()) {
                String typeUri = typeRes.getURI();
                if (METACLASS_TYPES.contains(typeUri)
                    || typeUri.startsWith(ShaclSyntaxValidator.SHACL_NS)
                    || typeUri.startsWith(RDF.uri)
                    || typeUri.startsWith(RDFS.uri)
                    || (typeUri.startsWith(OWL2.NS) && !OWL2.Thing.getURI().equals(typeUri))) {
                    metaclassNodes.add(subj);
                    return;
                }
            }
            individuals.add(subj);
        });

        // Include non-literal owl:sourceIndividual and owl:targetIndividual of owl:NegativePropertyAssertion nodes
        Set<Resource> npaNodes = new HashSet<>();
        graph.listSubjectsWithProperty(RDF.type, OWL2.NegativePropertyAssertion).forEachRemaining(npaNodes::add);
        graph.listSubjectsWithProperty(OWL2.sourceIndividual).forEachRemaining(npaNodes::add);
        for (Resource npa : npaNodes) {
            graph.listObjectsOfProperty(npa, OWL2.sourceIndividual).forEachRemaining(src -> {
                if (src.isResource()) individuals.add(src.asResource());
            });
            graph.listObjectsOfProperty(npa, OWL2.targetIndividual).forEachRemaining(tgt -> {
                if (tgt.isResource()) individuals.add(tgt.asResource());
            });
        }

        // Include untyped ABox individuals participating in non-vocabulary, non-annotation triples,
        // as well as owl:sameAs / owl:differentFrom individual identity assertions
        graph.listStatements().forEachRemaining(st -> {
            Property pred = st.getPredicate();
            String predUri = pred.getURI();
            boolean identityAssertion = OWL2.sameAs.equals(pred) || OWL2.differentFrom.equals(pred);
            if (!identityAssertion && (predUri == null
                || predUri.startsWith(RDF.uri)
                || predUri.startsWith(RDFS.uri)
                || predUri.startsWith(OWL2.NS)
                || predUri.startsWith(XSD.NS)
                || predUri.startsWith(ShaclSyntaxValidator.SHACL_NS)
                || annotationProps.contains(pred))) {
                return;
            }
            Resource subj = st.getSubject();
            if (!isExcludedUntypedIndividual(subj, metaclassNodes)) {
                individuals.add(subj);
            }
            if (st.getObject().isResource()) {
                Resource objRes = st.getObject().asResource();
                if (!isExcludedUntypedIndividual(objRes, metaclassNodes)) {
                    individuals.add(objRes);
                }
            }
        });
        return individuals;
    }

    private static boolean isExcludedUntypedIndividual(Resource node, Set<Resource> metaclassNodes) {
        if (node == null || metaclassNodes.contains(node)) return true;
        if (node.isURIResource()) {
            String uri = node.getURI();
            return uri.startsWith(RDF.uri)
                || uri.startsWith(RDFS.uri)
                || uri.startsWith(OWL2.NS)
                || uri.startsWith(XSD.NS)
                || uri.startsWith(ShaclSyntaxValidator.SHACL_NS);
        }
        return false;
    }

    private static void entailSameAsClique(Model graph, List<Statement> inferred, Set<Triple> passSeen,
                                           List<Resource> subjects) {
        if (subjects.size() < 2) return;
        Resource first = subjects.getFirst();
        for (int i = 1; i < subjects.size(); i++) {
            Resource other = subjects.get(i);
            if (!first.equals(other)) {
                enqueueInferred(graph, inferred, passSeen, first, OWL2.sameAs, other);
                enqueueInferred(graph, inferred, passSeen, other, OWL2.sameAs, first);
            }
        }
    }

    private static void enqueueInferred(Model graph, List<Statement> inferred, Set<Triple> passSeen,
                                        Resource s, Property p, RDFNode o) {
        Triple triple = Triple.create(s.asNode(), p.asNode(), o.asNode());
        if (passSeen.contains(triple) || graph.getGraph().contains(triple)) return;
        passSeen.add(triple);
        inferred.add(graph.createStatement(s, p, o));
    }

    private static Set<Map.Entry<Resource, Resource>> evaluateChain(Model graph, List<Property> chain) {
        if (chain.isEmpty()) return Set.of();
        Set<Map.Entry<Resource, Resource>> current = new HashSet<>();
        graph.listStatements(null, chain.getFirst(), (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                current.add(Map.entry(st.getSubject(), st.getObject().asResource()));
            }
        });
        for (int idx = 1; idx < chain.size() && !current.isEmpty(); idx++) {
            Property stepProp = chain.get(idx);
            Map<Resource, List<Resource>> stepEdges = new HashMap<>();
            graph.listStatements(null, stepProp, (RDFNode) null).forEachRemaining(st -> {
                if (st.getObject().isResource()) {
                    stepEdges.computeIfAbsent(st.getSubject(), k -> new ArrayList<>()).add(st.getObject().asResource());
                }
            });
            Set<Map.Entry<Resource, Resource>> next = new HashSet<>();
            for (var pair : current) {
                for (Resource z : stepEdges.getOrDefault(pair.getValue(), List.of())) {
                    next.add(Map.entry(pair.getKey(), z));
                }
            }
            current.clear();
            current.addAll(next);
        }
        return current;
    }

    static List<Resource> safeResourceList(Model model, RDFNode head) {
        List<Resource> items = new ArrayList<>();
        Set<Resource> visited = new HashSet<>();
        RDFNode cur = head;
        while (cur != null && cur.isResource() && items.size() < 4096) {
            Resource cell = cur.asResource();
            if (RDF.nil.equals(cell) || !visited.add(cell)) break;
            Statement first = model.getProperty(cell, RDF.first);
            if (first == null || !first.getObject().isResource()) return List.of();
            items.add(first.getObject().asResource());
            Statement rest = model.getProperty(cell, RDF.rest);
            cur = rest == null ? null : rest.getObject();
        }
        return items;
    }

    static List<RDFNode> safeNodeList(Model model, RDFNode head) {
        if (head == null || !head.isResource()) return null;
        List<RDFNode> items = new ArrayList<>();
        Set<Resource> visited = new HashSet<>();
        RDFNode cur = head;
        while (cur != null && cur.isResource() && items.size() < 4096) {
            Resource cell = cur.asResource();
            if (RDF.nil.equals(cell)) return items;
            if (!visited.add(cell)) return null;
            Statement first = model.getProperty(cell, RDF.first);
            if (first == null) return null;
            items.add(first.getObject());
            Statement rest = model.getProperty(cell, RDF.rest);
            cur = rest == null ? null : rest.getObject();
        }
        return null;
    }

    static ResolvedDatatype resolveDatatypeRange(
        Model model,
        Resource rangeRes,
        Set<Resource> visiting,
        boolean datatypeContext
    ) {
        if (rangeRes == null || !visiting.add(rangeRes)) return null;
        try {
            Statement onDtStmt = model.getProperty(rangeRes, OWL2.onDatatype);
            if (onDtStmt != null && onDtStmt.getObject().isResource()) {
                List<FacetConstraint> localFacets = new ArrayList<>();
                Statement withRestrStmt = model.getProperty(rangeRes, OWL2.withRestrictions);
                if (withRestrStmt != null && withRestrStmt.getObject().isResource()) {
                    for (Resource facetNode : safeResourceList(model, withRestrStmt.getObject())) {
                        model.listStatements(facetNode, null, (RDFNode) null).forEachRemaining(fst -> {
                            if (!RDF.type.equals(fst.getPredicate()) && fst.getObject().isLiteral()) {
                                localFacets.add(new FacetConstraint(fst.getPredicate().getURI(), fst.getObject().asLiteral()));
                            }
                        });
                    }
                }
                ResolvedDatatype base = resolveDatatypeRange(model, onDtStmt.getObject().asResource(), visiting, true);
                if (base == null) return null;
                List<FacetConstraint> combined = new ArrayList<>(base.facets().size() + localFacets.size());
                combined.addAll(base.facets());
                combined.addAll(localFacets);
                return new ResolvedDatatype(
                    base.baseDatatypeUris(), List.copyOf(combined), base.enumerations(),
                    base.complements(), base.unions()
                );
            }

            Statement compStmt = model.getProperty(rangeRes, OWL2.datatypeComplementOf);
            if (compStmt != null && compStmt.getObject().isResource()) {
                ResolvedDatatype inner = resolveDatatypeRange(model, compStmt.getObject().asResource(), visiting, true);
                if (inner != null) {
                    return new ResolvedDatatype(List.of(), List.of(), List.of(), List.of(inner), List.of());
                }
            }

            boolean isDatatypeTyped = datatypeContext || model.contains(rangeRes, RDF.type, RDFS.Datatype);
            Statement oneOfStmt = model.getProperty(rangeRes, OWL2.oneOf);
            if (oneOfStmt != null) {
                List<RDFNode> items = safeNodeList(model, oneOfStmt.getObject());
                if (items != null) {
                    if (items.isEmpty()) {
                        if (isDatatypeTyped) {
                            return new ResolvedDatatype(List.of(), List.of(), List.of(List.of()));
                        }
                    } else if (items.stream().allMatch(RDFNode::isLiteral)) {
                        List<Literal> literals = items.stream().map(RDFNode::asLiteral).toList();
                        return new ResolvedDatatype(List.of(), List.of(), List.of(literals));
                    }
                }
            }

            Statement interStmt = model.getProperty(rangeRes, OWL2.intersectionOf);
            if (interStmt != null) {
                List<Resource> members = safeResourceList(model, interStmt.getObject());
                if (!members.isEmpty()) {
                    List<ResolvedDatatype> resolvedMembers = new ArrayList<>(members.size());
                    boolean allResolved = true;
                    for (Resource member : members) {
                        ResolvedDatatype rm = resolveDatatypeRange(model, member, visiting, isDatatypeTyped);
                        if (rm == null) {
                            allResolved = false;
                            break;
                        }
                        resolvedMembers.add(rm);
                    }
                    if (allResolved && !resolvedMembers.isEmpty()) {
                        return ResolvedDatatype.merge(resolvedMembers);
                    }
                }
            }

            Statement unionStmt = model.getProperty(rangeRes, OWL2.unionOf);
            if (unionStmt != null) {
                List<Resource> members = safeResourceList(model, unionStmt.getObject());
                if (!members.isEmpty()) {
                    List<ResolvedDatatype> resolvedMembers = new ArrayList<>(members.size());
                    boolean allResolved = true;
                    for (Resource member : members) {
                        ResolvedDatatype rm = resolveDatatypeRange(model, member, visiting, isDatatypeTyped);
                        if (rm == null) {
                            allResolved = false;
                            break;
                        }
                        resolvedMembers.add(rm);
                    }
                    if (allResolved && !resolvedMembers.isEmpty()) {
                        return new ResolvedDatatype(List.of(), List.of(), List.of(), List.of(), List.of(List.copyOf(resolvedMembers)));
                    }
                }
            }

            List<Resource> equivNeighbors = new ArrayList<>();
            model.listObjectsOfProperty(rangeRes, OWL2.equivalentClass).forEachRemaining(obj -> {
                if (obj.isResource()) equivNeighbors.add(obj.asResource());
            });
            model.listSubjectsWithProperty(OWL2.equivalentClass, rangeRes).forEachRemaining(equivNeighbors::add);
            List<ResolvedDatatype> resolvedEquivs = new ArrayList<>();
            for (Resource neighbor : equivNeighbors) {
                ResolvedDatatype resolved = resolveDatatypeRange(model, neighbor, visiting, isDatatypeTyped);
                if (resolved != null) resolvedEquivs.add(resolved);
            }
            if (!resolvedEquivs.isEmpty()) {
                if (rangeRes.isURIResource() && OwlDatatypeSemantics.isDatatypeUri(rangeRes.getURI())) {
                    resolvedEquivs.add(new ResolvedDatatype(List.of(rangeRes.getURI()), List.of(), List.of()));
                }
                return resolvedEquivs.size() == 1 ? resolvedEquivs.getFirst() : ResolvedDatatype.merge(resolvedEquivs);
            }

            if (rangeRes.isURIResource() && OwlDatatypeSemantics.isDatatypeUri(rangeRes.getURI())) {
                return new ResolvedDatatype(List.of(rangeRes.getURI()), List.of(), List.of());
            }
            return null;
        } finally {
            visiting.remove(rangeRes);
        }
    }

    static boolean satisfiesResolvedDatatype(Literal lit, String actualDt, ResolvedDatatype rangeSpec) {
        for (String baseUri : rangeSpec.baseDatatypeUris()) {
            if (!OwlDatatypeSemantics.isLiteralInDatatypeRange(lit, actualDt, baseUri)) {
                return false;
            }
        }
        for (FacetConstraint facet : rangeSpec.facets()) {
            if (!OwlDatatypeSemantics.satisfiesFacetRestriction(lit, facet.facetUri(), facet.value())) {
                return false;
            }
        }
        for (List<Literal> allowed : rangeSpec.enumerations()) {
            boolean matched = false;
            for (Literal option : allowed) {
                if (OwlDatatypeSemantics.isLiteralLexicallyValid(option)
                    && OwlDatatypeSemantics.areLiteralsValueEqual(lit.asNode(), option.asNode())) {
                    matched = true;
                    break;
                }
            }
            if (!matched) return false;
        }
        for (ResolvedDatatype excluded : rangeSpec.complements()) {
            if (satisfiesResolvedDatatype(lit, actualDt, excluded)) {
                return false;
            }
        }
        for (List<ResolvedDatatype> unionBranches : rangeSpec.unions()) {
            boolean anyMatch = false;
            for (ResolvedDatatype branch : unionBranches) {
                if (satisfiesResolvedDatatype(lit, actualDt, branch)) {
                    anyMatch = true;
                    break;
                }
            }
            if (!anyMatch) return false;
        }
        return true;
    }
}
