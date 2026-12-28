// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.analytics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;

/**
 * Deterministic TBox structural graph analytics (zero randomness, zero LLM involvement).
 *
 * <p>Graph projection: vertices V = named {@code owl:Class} IRIs; undirected edges E connect:
 * <ol>
 *   <li>Named {@code rdfs:subClassOf} pairs;</li>
 *   <li>{@code owl:ObjectProperty} {@code rdfs:domain x rdfs:range} pairs;</li>
 *   <li>Schema.org / W3C SOSA {@code schema:domainIncludes x schema:rangeIncludes} pairs (http and https);</li>
 *   <li>OWL 2 anonymous class restrictions ({@code owl:someValuesFrom}, {@code owl:allValuesFrom},
 *       {@code owl:onClass}) reachable from {@code rdfs:subClassOf} or {@code owl:equivalentClass}
 *       (including one-level {@code owl:intersectionOf} lists), excluding self-loops.</li>
 * </ol>
 * <ul>
 *   <li>Degree centrality: top-10 classes sorted by {@code degree / (|V| - 1)} descending, IRI ascending.</li>
 *   <li>Structural modules (weakly connected components): deterministic BFS sorted by size descending,
 *       lexicographically smallest member IRI ascending.</li>
 *   <li>Link suggestions: smoothed Adamic-Adar score
 *       {@code sum_{z in N(u) intersect N(v)} 1 / ln(|N(z)| + 1)} computed via 2-hop common-neighbor
 *       accumulation in {@code O(sum_{z in V} d(z)^2)} time, sorted by score descending,
 *       {@code fromIri} ascending, {@code toIri} ascending.</li>
 * </ul>
 */
@Service
public class GraphAnalyticsService {
    private static final int CENTRALITY_LIMIT = 10;
    private static final int SUGGESTION_LIMIT = 5;

    private final ProjectService projects;
    private final ProjectAccessService access;

    public GraphAnalyticsService(ProjectService projects, ProjectAccessService access) {
        this.projects = projects;
        this.access = access;
    }

    public AnalyticsView analytics(String projectId, Actor actor) {
        projects.requireExists(projectId);
        access.requireMember(projectId, actor);
        var project = projects.get(projectId);
        return computeAnalytics(project.ontology(), project.defaultLanguage());
    }

    public static AnalyticsView computeAnalytics(Model ontology, String preferredLang) {
        Map<String, String> labels = new HashMap<>();
        Set<String> nodes = new TreeSet<>();
        StmtIterator classes = ontology.listStatements(null, RDF.type, OWL2.Class);
        while (classes.hasNext()) {
            Resource subject = classes.next().getSubject();
            if (subject.isURIResource()) nodes.add(subject.getURI());
        }
        for (String node : nodes) {
            labels.put(node, labelOf(ontology, node, preferredLang));
        }

        Map<String, Set<String>> neighbors = new HashMap<>();
        Set<String> edges = new HashSet<>();
        for (String node : nodes) neighbors.put(node, new TreeSet<>());
        io.ontogate.ontology.project.RdfCanonicalizer.PropertyRelationClosure propRel =
            io.ontogate.ontology.project.RdfCanonicalizer.computePropertyRelationClosure(ontology);
        Set<String> objectPropUris = new java.util.LinkedHashSet<>();
        for (Resource objPropType : List.of(
            OWL2.ObjectProperty,
            OWL2.SymmetricProperty,
            OWL2.TransitiveProperty,
            OWL2.AsymmetricProperty,
            OWL2.ReflexiveProperty,
            OWL2.IrreflexiveProperty,
            OWL2.InverseFunctionalProperty
        )) {
            ontology.listStatements(null, RDF.type, objPropType).forEachRemaining(st -> {
                if (st.getSubject().isURIResource()) objectPropUris.add(st.getSubject().getURI());
            });
        }
        ontology.listStatements(null, OWL2.inverseOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) objectPropUris.add(st.getSubject().getURI());
            if (st.getObject().isURIResource()) objectPropUris.add(st.getObject().asResource().getURI());
        });
        ontology.listStatements(null, OWL2.propertyChainAxiom, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) objectPropUris.add(st.getSubject().getURI());
            for (RDFNode item : safeRdfListItems(ontology, st.getObject())) {
                if (item.isURIResource()) objectPropUris.add(item.asResource().getURI());
            }
        });
        Set<String> functionalProps = new java.util.LinkedHashSet<>();
        ontology.listStatements(null, RDF.type, OWL2.FunctionalProperty).forEachRemaining(st -> {
            if (st.getSubject().isURIResource()) functionalProps.add(st.getSubject().getURI());
        });
        Set<String> functionalCandidates = new java.util.LinkedHashSet<>(functionalProps);
        for (String propUri : propRel.allKnownProperties()) {
            boolean inheritsFunctional = propRel.forwardOf(propUri).stream().anyMatch(functionalProps::contains)
                || propRel.inverseOf(propUri).stream().anyMatch(functionalProps::contains);
            if (inheritsFunctional) functionalCandidates.add(propUri);
        }
        for (String propUri : functionalCandidates) {
            Resource propRes = ontology.createResource(propUri);
            boolean isDataOrAnnotation = false;
            for (String supUri : propRel.forwardOf(propUri)) {
                Resource supRes = ontology.createResource(supUri);
                if (ontology.contains(supRes, RDF.type, OWL2.DatatypeProperty)
                    || ontology.contains(supRes, RDF.type, OWL2.AnnotationProperty)) {
                    isDataOrAnnotation = true;
                    break;
                }
            }
            if (isDataOrAnnotation || hasDatatypeRange(ontology, propRes, propRel)) continue;
            boolean hasClassDomOrRng = false;
            for (String supUri : propRel.forwardOf(propUri)) {
                Resource supRes = ontology.createResource(supUri);
                if (!classTargets(ontology, supRes, RDFS.domain, nodes).isEmpty()
                    || !classTargets(ontology, supRes, RDFS.range, nodes).isEmpty()) {
                    hasClassDomOrRng = true;
                    break;
                }
            }
            if (!hasClassDomOrRng) {
                for (String invUri : propRel.inverseOf(propUri)) {
                    Resource invRes = ontology.createResource(invUri);
                    if (!classTargets(ontology, invRes, RDFS.domain, nodes).isEmpty()
                        || !classTargets(ontology, invRes, RDFS.range, nodes).isEmpty()) {
                        hasClassDomOrRng = true;
                        break;
                    }
                }
            }
            if (hasClassDomOrRng) {
                objectPropUris.add(propUri);
            }
        }
        Set<String> seedObjectProps = new HashSet<>(objectPropUris);
        for (String propUri : propRel.allKnownProperties()) {
            if (objectPropUris.contains(propUri)) continue;
            boolean inheritsObjectProp = false;
            for (String sup : propRel.forwardOf(propUri)) {
                if (seedObjectProps.contains(sup)) {
                    inheritsObjectProp = true;
                    break;
                }
            }
            if (!inheritsObjectProp) {
                for (String inv : propRel.inverseOf(propUri)) {
                    if (seedObjectProps.contains(inv)) {
                        inheritsObjectProp = true;
                        break;
                    }
                }
            }
            if (inheritsObjectProp) objectPropUris.add(propUri);
        }
        for (String propUri : objectPropUris) {
            Set<String> effectiveDomains = new java.util.LinkedHashSet<>();
            Set<String> effectiveRanges = new java.util.LinkedHashSet<>();
            for (String supUri : propRel.forwardOf(propUri)) {
                Resource supRes = ontology.createResource(supUri);
                effectiveDomains.addAll(classTargets(ontology, supRes, RDFS.domain, nodes));
                effectiveRanges.addAll(classTargets(ontology, supRes, RDFS.range, nodes));
            }
            for (String invUri : propRel.inverseOf(propUri)) {
                Resource invRes = ontology.createResource(invUri);
                effectiveDomains.addAll(classTargets(ontology, invRes, RDFS.range, nodes));
                effectiveRanges.addAll(classTargets(ontology, invRes, RDFS.domain, nodes));
            }
            for (String domain : effectiveDomains) {
                for (String range : effectiveRanges) {
                    connect(neighbors, edges, domain, range);
                }
            }
        }
        // W3C/OGC SOSA & Schema.org domainIncludes x rangeIncludes projection (http & https, inheriting along subPropertyOf/inverseOf)
        projectSchemaDomainRange(
            ontology,
            nodes,
            neighbors,
            edges,
            propRel,
            List.of(
                ontology.createProperty("http://schema.org/domainIncludes"),
                ontology.createProperty("https://schema.org/domainIncludes")
            ),
            List.of(
                ontology.createProperty("http://schema.org/rangeIncludes"),
                ontology.createProperty("https://schema.org/rangeIncludes")
            )
        );

        // Named rdfs:subClassOf, owl:equivalentClass, owl:disjointUnionOf, direct named owl:intersectionOf/owl:unionOf, and anonymous OWL 2 class expressions
        projectClassAxiomEdges(ontology, RDFS.subClassOf, nodes, neighbors, edges);
        projectClassAxiomEdges(ontology, OWL2.equivalentClass, nodes, neighbors, edges);
        projectDisjointUnionEdges(ontology, nodes, neighbors, edges);
        projectNamedClassListEdges(ontology, OWL2.intersectionOf, nodes, neighbors, edges);
        projectNamedClassListEdges(ontology, OWL2.unionOf, nodes, neighbors, edges);

        List<CentralityView> centrality = new ArrayList<>();
        for (String node : nodes) {
            int degree = neighbors.get(node).size();
            centrality.add(new CentralityView(node, labels.get(node), degree,
                nodes.size() <= 1 ? 0.0 : (double) degree / (nodes.size() - 1)));
        }
        centrality.sort(Comparator.comparingInt(CentralityView::degree).reversed()
            .thenComparing(CentralityView::iri));
        if (centrality.size() > CENTRALITY_LIMIT) centrality = centrality.subList(0, CENTRALITY_LIMIT);

        List<CommunityView> communities = detectCommunities(nodes, neighbors);
        Set<String> disjointPairs = collectDisjointClassPairs(ontology, nodes);

        // 2-hop common-neighbor accumulation sorted by intermediate degree ascending so informative
        // low-degree bridges (largest 1 / ln(d + 1) weights) are never starved by high-degree hubs.
        final int maxHubDegree = 200;
        final int maxTrackedPairs = 20_000;
        boolean truncated = false;
        List<String> sharedOrder = new ArrayList<>(nodes);
        sharedOrder.sort(Comparator.<String>comparingInt(z -> neighbors.get(z).size()).thenComparing(z -> z));
        Map<String, PairAccumulator> pairScores = new HashMap<>();
        for (String shared : sharedOrder) {
            Set<String> adj = neighbors.get(shared);
            if (adj.size() < 2) continue;
            if (adj.size() > maxHubDegree) truncated = true;
            double weight = 1.0 / Math.log(adj.size() + 1.0);
            List<String> sortedAdj = new ArrayList<>(adj);
            int limit = Math.min(sortedAdj.size(), maxHubDegree);
            for (int i = 0; i < limit; i++) {
                String left = sortedAdj.get(i);
                Set<String> leftNeighbors = neighbors.get(left);
                for (int j = i + 1; j < limit; j++) {
                    String right = sortedAdj.get(j);
                    if (leftNeighbors.contains(right)) continue;
                    String key = left + "|" + right;
                    if (disjointPairs.contains(key)) continue;
                    PairAccumulator acc = pairScores.get(key);
                    if (acc == null) {
                        if (pairScores.size() >= maxTrackedPairs) {
                            truncated = true;
                            continue;
                        }
                        acc = new PairAccumulator(left, right);
                        pairScores.put(key, acc);
                    }
                    acc.sharedNeighbors++;
                    acc.score += weight;
                }
            }
        }
        List<LinkSuggestionView> suggestions = new ArrayList<>(pairScores.size());
        for (PairAccumulator acc : pairScores.values()) {
            suggestions.add(new LinkSuggestionView(acc.left, acc.right, acc.sharedNeighbors, acc.score));
        }
        suggestions.sort(Comparator.comparingDouble(LinkSuggestionView::score).reversed()
            .thenComparing(LinkSuggestionView::fromIri)
            .thenComparing(LinkSuggestionView::toIri));
        if (suggestions.size() > SUGGESTION_LIMIT) suggestions = suggestions.subList(0, SUGGESTION_LIMIT);

        return new AnalyticsView(nodes.size(), edges.size(), List.copyOf(centrality),
            List.copyOf(communities), List.copyOf(suggestions), truncated);
    }

    private static final class PairAccumulator {
        final String left;
        final String right;
        int sharedNeighbors;
        double score;

        PairAccumulator(String left, String right) {
            this.left = left;
            this.right = right;
        }
    }

    private static void projectSchemaDomainRange(
        Model ontology,
        Set<String> nodes,
        Map<String, Set<String>> neighbors,
        Set<String> edges,
        io.ontogate.ontology.project.RdfCanonicalizer.PropertyRelationClosure propRel,
        List<Property> domainIncludesProps,
        List<Property> rangeIncludesProps
    ) {
        Set<String> propUris = new java.util.LinkedHashSet<>(propRel.allKnownProperties());
        for (Property dp : domainIncludesProps) {
            ontology.listStatements(null, dp, (RDFNode) null).forEachRemaining(st -> {
                if (st.getSubject().isURIResource()) propUris.add(st.getSubject().getURI());
            });
        }
        for (Property rp : rangeIncludesProps) {
            ontology.listStatements(null, rp, (RDFNode) null).forEachRemaining(st -> {
                if (st.getSubject().isURIResource()) propUris.add(st.getSubject().getURI());
            });
        }
        for (String propUri : propUris) {
            Set<String> effectiveDomains = new java.util.LinkedHashSet<>();
            Set<String> effectiveRanges = new java.util.LinkedHashSet<>();
            for (String supUri : propRel.forwardOf(propUri)) {
                Resource supRes = ontology.createResource(supUri);
                for (Property dp : domainIncludesProps) {
                    effectiveDomains.addAll(classTargets(ontology, supRes, dp, nodes));
                }
                for (Property rp : rangeIncludesProps) {
                    effectiveRanges.addAll(classTargets(ontology, supRes, rp, nodes));
                }
            }
            for (String invUri : propRel.inverseOf(propUri)) {
                Resource invRes = ontology.createResource(invUri);
                for (Property rp : rangeIncludesProps) {
                    effectiveDomains.addAll(classTargets(ontology, invRes, rp, nodes));
                }
                for (Property dp : domainIncludesProps) {
                    effectiveRanges.addAll(classTargets(ontology, invRes, dp, nodes));
                }
            }
            if (effectiveDomains.isEmpty() || effectiveRanges.isEmpty()) continue;
            for (String domain : effectiveDomains) {
                for (String range : effectiveRanges) {
                    connect(neighbors, edges, domain, range);
                }
            }
        }
    }

    private static void projectClassAxiomEdges(Model ontology, Property axiomPredicate, Set<String> nodes,
                                               Map<String, Set<String>> neighbors, Set<String> edges) {
        StmtIterator stmts = ontology.listStatements(null, axiomPredicate, (RDFNode) null);
        while (stmts.hasNext()) {
            Statement statement = stmts.next();
            Set<String> lhsTargets = new java.util.LinkedHashSet<>();
            if (statement.getSubject().isURIResource()) {
                String source = statement.getSubject().getURI();
                if (nodes.contains(source)) lhsTargets.add(source);
            } else if (statement.getSubject().isAnon()) {
                collectClassExpressionMembers(ontology, statement.getSubject().asResource(), nodes, lhsTargets, 0);
            }
            if (lhsTargets.isEmpty()) continue;

            RDFNode object = statement.getObject();
            for (String source : lhsTargets) {
                if (object.isURIResource()) {
                    String target = object.asResource().getURI();
                    if (nodes.contains(target)) connect(neighbors, edges, source, target);
                } else if (object.isAnon()) {
                    collectExpressionTargets(ontology, source, object.asResource(), nodes, neighbors, edges, 0);
                }
            }
        }
    }

    private static final int MAX_RDF_LIST_LENGTH = 4096;
    private static final int MAX_EXPRESSION_DEPTH = 8;

    private static void projectDisjointUnionEdges(Model ontology, Set<String> nodes,
                                                  Map<String, Set<String>> neighbors, Set<String> edges) {
        StmtIterator stmts = ontology.listStatements(null, OWL2.disjointUnionOf, (RDFNode) null);
        while (stmts.hasNext()) {
            Statement statement = stmts.next();
            Set<String> parentTargets = new java.util.LinkedHashSet<>();
            if (statement.getSubject().isURIResource()) {
                String parent = statement.getSubject().getURI();
                if (nodes.contains(parent)) parentTargets.add(parent);
            } else if (statement.getSubject().isAnon()) {
                collectClassExpressionMembers(ontology, statement.getSubject().asResource(), nodes, parentTargets, 0);
            }
            if (parentTargets.isEmpty()) continue;

            for (RDFNode item : safeRdfListItems(ontology, statement.getObject())) {
                for (String parent : parentTargets) {
                    if (item.isURIResource()) {
                        String child = item.asResource().getURI();
                        if (nodes.contains(child)) connect(neighbors, edges, child, parent);
                    } else if (item.isAnon()) {
                        collectExpressionTargets(ontology, parent, item.asResource(), nodes, neighbors, edges, 0);
                    }
                }
            }
        }
    }

    private static void projectNamedClassListEdges(Model ontology, Property listPredicate, Set<String> nodes,
                                                   Map<String, Set<String>> neighbors, Set<String> edges) {
        StmtIterator stmts = ontology.listStatements(null, listPredicate, (RDFNode) null);
        while (stmts.hasNext()) {
            Statement statement = stmts.next();
            if (!statement.getSubject().isURIResource()) continue;
            String defined = statement.getSubject().getURI();
            if (!nodes.contains(defined)) continue;
            for (RDFNode item : safeRdfListItems(ontology, statement.getObject())) {
                if (item.isURIResource()) {
                    String member = item.asResource().getURI();
                    if (nodes.contains(member)) connect(neighbors, edges, defined, member);
                } else if (item.isAnon()) {
                    collectExpressionTargets(ontology, defined, item.asResource(), nodes, neighbors, edges, 0);
                }
            }
        }
    }

    private static void collectExpressionTargets(Model ontology, String source, Resource rootExpr, Set<String> nodes,
                                                 Map<String, Set<String>> neighbors, Set<String> edges, int initialDepth) {
        if (rootExpr == null || initialDepth > MAX_EXPRESSION_DEPTH) return;
        Set<Resource> visited = new HashSet<>();
        Deque<Map.Entry<Resource, Integer>> queue = new ArrayDeque<>();
        visited.add(rootExpr);
        queue.addLast(Map.entry(rootExpr, initialDepth));
        while (!queue.isEmpty()) {
            var cur = queue.removeFirst();
            Resource expr = cur.getKey();
            int depth = cur.getValue();
            for (Property fillerProp : List.of(OWL2.someValuesFrom, OWL2.allValuesFrom, OWL2.onClass)) {
                StmtIterator fillers = ontology.listStatements(expr, fillerProp, (RDFNode) null);
                while (fillers.hasNext()) {
                    RDFNode filler = fillers.next().getObject();
                    if (filler.isURIResource() && nodes.contains(filler.asResource().getURI())) {
                        connect(neighbors, edges, source, filler.asResource().getURI());
                    } else if (filler.isAnon() && depth < MAX_EXPRESSION_DEPTH && visited.add(filler.asResource())) {
                        queue.addLast(Map.entry(filler.asResource(), depth + 1));
                    }
                }
            }
            for (Property listProp : List.of(OWL2.intersectionOf, OWL2.unionOf)) {
                StmtIterator lists = ontology.listStatements(expr, listProp, (RDFNode) null);
                while (lists.hasNext()) {
                    RDFNode listNode = lists.next().getObject();
                    for (RDFNode item : safeRdfListItems(ontology, listNode)) {
                        if (item.isURIResource() && nodes.contains(item.asResource().getURI())) {
                            connect(neighbors, edges, source, item.asResource().getURI());
                        } else if (item.isAnon() && depth < MAX_EXPRESSION_DEPTH && visited.add(item.asResource())) {
                            queue.addLast(Map.entry(item.asResource(), depth + 1));
                        }
                    }
                }
            }
        }
    }

    /** Cycle-safe bounded traversal of rdf:first/rdf:rest chains (prevents cyclic rdf:List OOM). */
    private static List<RDFNode> safeRdfListItems(Model ontology, RDFNode head) {
        List<RDFNode> items = new ArrayList<>();
        Set<Resource> visited = new HashSet<>();
        RDFNode current = head;
        while (current != null && current.isResource() && items.size() < MAX_RDF_LIST_LENGTH) {
            Resource cell = current.asResource();
            if (RDF.nil.equals(cell) || !visited.add(cell)) break;
            Statement first = ontology.getProperty(cell, RDF.first);
            if (first != null) items.add(first.getObject());
            Statement rest = ontology.getProperty(cell, RDF.rest);
            current = rest == null ? null : rest.getObject();
        }
        return items;
    }

    private static boolean hasDatatypeRange(
        Model ontology,
        Resource propRes,
        io.ontogate.ontology.project.RdfCanonicalizer.PropertyRelationClosure propRel
    ) {
        for (String supUri : propRel.forwardOf(propRes.getURI())) {
            Resource supRes = ontology.createResource(supUri);
            StmtIterator rngStmts = ontology.listStatements(supRes, RDFS.range, (RDFNode) null);
            while (rngStmts.hasNext()) {
                RDFNode obj = rngStmts.next().getObject();
                if (obj.isURIResource()) {
                    String uri = obj.asResource().getURI();
                    if (uri.startsWith(XSD.NS)
                        || RDFS.Literal.getURI().equals(uri)
                        || RDF.dtLangString.getURI().equals(uri)
                        || (OWL2.NS + "real").equals(uri)
                        || (OWL2.NS + "rational").equals(uri)
                        || (RDF.uri + "PlainLiteral").equals(uri)
                        || ontology.contains(obj.asResource(), RDF.type, RDFS.Datatype)) {
                        return true;
                    }
                } else if (obj.isAnon()) {
                    Resource anon = obj.asResource();
                    if (ontology.contains(anon, OWL2.onDatatype, (RDFNode) null)
                        || ontology.contains(anon, RDF.type, RDFS.Datatype)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<String> classTargets(Model ontology, Resource property,
                                             Property relation, Set<String> nodes) {
        Set<String> targets = new java.util.LinkedHashSet<>();
        StmtIterator statements = ontology.listStatements(property, relation, (org.apache.jena.rdf.model.RDFNode) null);
        while (statements.hasNext()) {
            org.apache.jena.rdf.model.RDFNode object = statements.next().getObject();
            if (object.isURIResource() && nodes.contains(object.asResource().getURI())) {
                targets.add(object.asResource().getURI());
            } else if (object.isAnon()) {
                collectClassExpressionMembers(ontology, object.asResource(), nodes, targets, 0);
            }
        }
        return new ArrayList<>(targets);
    }

    private static void collectClassExpressionMembers(Model ontology, Resource rootExpr, Set<String> nodes,
                                                      Set<String> targets, int initialDepth) {
        if (rootExpr == null || initialDepth > MAX_EXPRESSION_DEPTH) return;
        Set<Resource> visited = new HashSet<>();
        Deque<Map.Entry<Resource, Integer>> queue = new ArrayDeque<>();
        visited.add(rootExpr);
        queue.addLast(Map.entry(rootExpr, initialDepth));
        while (!queue.isEmpty()) {
            var cur = queue.removeFirst();
            Resource expr = cur.getKey();
            int depth = cur.getValue();
            for (Property fillerProp : List.of(OWL2.someValuesFrom, OWL2.allValuesFrom, OWL2.onClass)) {
                StmtIterator fillers = ontology.listStatements(expr, fillerProp, (RDFNode) null);
                while (fillers.hasNext()) {
                    RDFNode filler = fillers.next().getObject();
                    if (filler.isURIResource() && nodes.contains(filler.asResource().getURI())) {
                        targets.add(filler.asResource().getURI());
                    } else if (filler.isAnon() && depth < MAX_EXPRESSION_DEPTH && visited.add(filler.asResource())) {
                        queue.addLast(Map.entry(filler.asResource(), depth + 1));
                    }
                }
            }
            for (Property listProp : List.of(OWL2.unionOf, OWL2.intersectionOf)) {
                StmtIterator listStmts = ontology.listStatements(expr, listProp, (RDFNode) null);
                while (listStmts.hasNext()) {
                    for (RDFNode item : safeRdfListItems(ontology, listStmts.next().getObject())) {
                        if (item.isURIResource() && nodes.contains(item.asResource().getURI())) {
                            targets.add(item.asResource().getURI());
                        } else if (item.isAnon() && depth < MAX_EXPRESSION_DEPTH && visited.add(item.asResource())) {
                            queue.addLast(Map.entry(item.asResource(), depth + 1));
                        }
                    }
                }
            }
        }
    }

    private static Set<String> collectDisjointClassPairs(Model ontology, Set<String> nodes) {
        List<Resource[]> directPairs = new ArrayList<>();
        ontology.listStatements(null, OWL2.disjointWith, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource() && !st.getSubject().equals(st.getObject().asResource())) {
                directPairs.add(new Resource[]{st.getSubject(), st.getObject().asResource()});
            }
        });
        ontology.listStatements(null, RDF.type, OWL2.AllDisjointClasses).forEachRemaining(st -> {
            Statement membersStmt = ontology.getProperty(st.getSubject(), OWL2.members);
            if (membersStmt == null) return;
            List<Resource> members = new ArrayList<>();
            for (RDFNode item : safeRdfListItems(ontology, membersStmt.getObject())) {
                if (item.isResource()) members.add(item.asResource());
            }
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    if (!members.get(i).equals(members.get(j))) {
                        directPairs.add(new Resource[]{members.get(i), members.get(j)});
                    }
                }
            }
        });
        ontology.listStatements(null, OWL2.disjointUnionOf, (RDFNode) null).forEachRemaining(st -> {
            List<Resource> members = new ArrayList<>();
            for (RDFNode item : safeRdfListItems(ontology, st.getObject())) {
                if (item.isResource()) members.add(item.asResource());
            }
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    if (!members.get(i).equals(members.get(j))) {
                        directPairs.add(new Resource[]{members.get(i), members.get(j)});
                    }
                }
            }
        });
        ontology.listStatements(null, OWL2.complementOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource() && !st.getSubject().equals(st.getObject().asResource())) {
                directPairs.add(new Resource[]{st.getSubject(), st.getObject().asResource()});
            }
        });
        if (directPairs.isEmpty()) return Set.of();

        // Expand disjointness down rdfs:subClassOf, owl:equivalentClass, owl:intersectionOf, owl:unionOf, and owl:disjointUnionOf
        // preserving both named and anonymous class expressions in the subsumption graph.
        Map<Resource, Set<Resource>> subClasses = new HashMap<>();
        ontology.listStatements(null, RDFS.subClassOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                subClasses.computeIfAbsent(st.getObject().asResource(), k -> new HashSet<>()).add(st.getSubject());
            }
        });
        ontology.listStatements(null, OWL2.equivalentClass, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isResource()) {
                Resource a = st.getSubject();
                Resource b = st.getObject().asResource();
                subClasses.computeIfAbsent(a, k -> new HashSet<>()).add(b);
                subClasses.computeIfAbsent(b, k -> new HashSet<>()).add(a);
            }
        });
        for (Property unionPred : List.of(OWL2.unionOf, OWL2.disjointUnionOf)) {
            ontology.listStatements(null, unionPred, (RDFNode) null).forEachRemaining(st -> {
                Resource unionClass = st.getSubject();
                for (RDFNode item : safeRdfListItems(ontology, st.getObject())) {
                    if (item.isResource()) {
                        subClasses.computeIfAbsent(unionClass, k -> new HashSet<>()).add(item.asResource());
                    }
                }
            });
        }
        List<Map.Entry<Resource, List<Resource>>> intersections = new ArrayList<>();
        ontology.listStatements(null, OWL2.intersectionOf, (RDFNode) null).forEachRemaining(st -> {
            Resource interClass = st.getSubject();
            List<Resource> members = new ArrayList<>();
            for (RDFNode item : safeRdfListItems(ontology, st.getObject())) {
                if (item.isResource()) {
                    Resource member = item.asResource();
                    members.add(member);
                    subClasses.computeIfAbsent(member, k -> new HashSet<>()).add(interClass);
                }
            }
            if (!members.isEmpty()) {
                intersections.add(Map.entry(interClass, members));
            }
        });
        if (!intersections.isEmpty()) {
            boolean changed = true;
            while (changed) {
                changed = false;
                for (var entry : intersections) {
                    Resource interClass = entry.getKey();
                    Set<Resource> commonSubs = null;
                    for (Resource member : entry.getValue()) {
                        if (OWL2.Thing.equals(member)) continue;
                        Set<Resource> memberSubs = allDescendantsOf(member, subClasses);
                        if (commonSubs == null) {
                            commonSubs = new HashSet<>(memberSubs);
                        } else {
                            commonSubs.retainAll(memberSubs);
                        }
                        if (commonSubs.isEmpty()) break;
                    }
                    if (commonSubs != null && !commonSubs.isEmpty()) {
                        Set<Resource> interSubs = subClasses.computeIfAbsent(interClass, k -> new HashSet<>());
                        for (Resource cand : commonSubs) {
                            if (!cand.equals(interClass) && interSubs.add(cand)) {
                                changed = true;
                            }
                        }
                    }
                }
            }
        }
        Map<Resource, Set<String>> descendantsCache = new HashMap<>();
        Set<String> allDisjoint = new HashSet<>();
        for (Resource[] pair : directPairs) {
            Set<String> leftDesc = namedDescendantsOf(pair[0], subClasses, nodes, descendantsCache);
            Set<String> rightDesc = namedDescendantsOf(pair[1], subClasses, nodes, descendantsCache);
            for (String l : leftDesc) {
                for (String r : rightDesc) {
                    if (l.equals(r)) continue;
                    allDisjoint.add(l.compareTo(r) <= 0 ? l + "|" + r : r + "|" + l);
                }
            }
        }
        return allDisjoint;
    }

    private static Set<Resource> allDescendantsOf(Resource root, Map<Resource, Set<Resource>> subClasses) {
        Set<Resource> visited = new HashSet<>();
        Deque<Resource> queue = new ArrayDeque<>();
        visited.add(root);
        queue.add(root);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            for (Resource sub : subClasses.getOrDefault(cur, Set.of())) {
                if (visited.add(sub)) queue.addLast(sub);
            }
        }
        return visited;
    }

    private static Set<String> namedDescendantsOf(
        Resource root,
        Map<Resource, Set<Resource>> subClasses,
        Set<String> nodes,
        Map<Resource, Set<String>> cache
    ) {
        Set<String> cached = cache.get(root);
        if (cached != null) return cached;
        Set<Resource> visited = new HashSet<>();
        Set<String> named = new HashSet<>();
        Deque<Resource> queue = new ArrayDeque<>();
        visited.add(root);
        queue.add(root);
        while (!queue.isEmpty()) {
            Resource cur = queue.removeFirst();
            if (cur.isURIResource() && nodes.contains(cur.getURI())) {
                named.add(cur.getURI());
            }
            for (Resource sub : subClasses.getOrDefault(cur, Set.of())) {
                if (visited.add(sub)) queue.addLast(sub);
            }
        }
        cache.put(root, named);
        return named;
    }

    private static void connect(Map<String, Set<String>> neighbors, Set<String> edges, String left, String right) {
        if (left.equals(right)) return;
        neighbors.get(left).add(right);
        neighbors.get(right).add(left);
        edges.add(left.compareTo(right) <= 0 ? left + "|" + right : right + "|" + left);
    }

    private static List<CommunityView> detectCommunities(Set<String> nodes, Map<String, Set<String>> neighbors) {
        Set<String> visited = new HashSet<>();
        List<CommunityView> communities = new ArrayList<>();
        for (String start : nodes) {
            if (visited.contains(start)) continue;
            Set<String> members = new TreeSet<>();
            Deque<String> frontier = new ArrayDeque<>();
            frontier.push(start);
            visited.add(start);
            while (!frontier.isEmpty()) {
                String current = frontier.pop();
                members.add(current);
                for (String neighbor : neighbors.get(current)) {
                    if (visited.add(neighbor)) frontier.push(neighbor);
                }
            }
            communities.add(new CommunityView(0, members.size(), List.copyOf(members)));
        }
        communities.sort(Comparator.comparingInt(CommunityView::size).reversed()
            .thenComparing(community -> community.members().get(0)));
        List<CommunityView> numbered = new ArrayList<>();
        for (int i = 0; i < communities.size(); i++) {
            CommunityView community = communities.get(i);
            numbered.add(new CommunityView(i + 1, community.size(), community.members()));
        }
        return numbered;
    }

    /**
     * Deterministically resolves a human-readable label preferring {@code preferredLang} (then English,
     * then language-neutral) across {@code rdfs:label} and {@code skos:prefLabel}, falling back to a
     * non-blank local IRI name before foreign-language tags (e.g. {@code @pt} on {@code pizza.owl})
     * when the workspace language is English.
     */
    public static String labelOf(Model ontology, String iri, String preferredLang) {
        Resource resource = ontology.createResource(iri);
        Property skosPrefLabel = ontology.createProperty("http://www.w3.org/2004/02/skos/core#prefLabel");
        String normPref = (preferredLang == null || preferredLang.isBlank())
            ? "en"
            : preferredLang.trim().toLowerCase(Locale.ROOT);
        String prefPrimary = normPref.contains("-") ? normPref.substring(0, normPref.indexOf('-')) : normPref;

        List<Literal> primary = new ArrayList<>();
        List<Literal> foreign = new ArrayList<>();
        for (Property labelProp : List.of(RDFS.label, skosPrefLabel)) {
            StmtIterator it = ontology.listStatements(resource, labelProp, (RDFNode) null);
            while (it.hasNext()) {
                RDFNode node = it.next().getObject();
                if (!node.isLiteral()) continue;
                Literal lit = node.asLiteral();
                if (lit.getLexicalForm().isBlank()) continue;
                int prio = languagePriority(lit.getLanguage(), normPref, prefPrimary);
                if (prio <= 2) primary.add(lit);
                else foreign.add(lit);
            }
            if (!primary.isEmpty()) break;
        }
        if (!primary.isEmpty()) {
            primary.sort(Comparator
                .comparingInt((Literal lit) -> languagePriority(lit.getLanguage(), normPref, prefPrimary))
                .thenComparing(Literal::getLexicalForm));
            return primary.getFirst().getLexicalForm();
        }
        String local = localNameOf(iri);
        if (!local.isBlank() && !isOpaqueNumericCode(local)) {
            return local;
        }
        if (!foreign.isEmpty()) {
            foreign.sort(Comparator
                .comparing((Literal lit) -> lit.getLanguage() == null ? "" : lit.getLanguage().toLowerCase(Locale.ROOT))
                .thenComparing(Literal::getLexicalForm));
            return foreign.getFirst().getLexicalForm();
        }
        return local.isBlank() ? iri : local;
    }

    private static String localNameOf(String iri) {
        String local = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1) : iri;
        int slash = local.lastIndexOf('/');
        return slash >= 0 ? local.substring(slash + 1) : local;
    }

    private static boolean isOpaqueNumericCode(String local) {
        return local.matches("^[A-Za-z]{2,8}_[0-9]{4,}$") || local.matches("^[0-9]+$");
    }

    private static int languagePriority(String lang, String normPref, String prefPrimary) {
        if (lang != null && !lang.isBlank()) {
            String lower = lang.toLowerCase(Locale.ROOT);
            if (lower.equals(normPref) || lower.startsWith(prefPrimary + "-") || lower.equals(prefPrimary)) return 0;
            if (lower.equals("en") || lower.startsWith("en-")) return 1;
            return 3;
        }
        return 2;
    }

    public record CentralityView(String iri, String label, int degree, double normalizedCentrality) {}
    public record CommunityView(int id, int size, List<String> members) {}
    public record LinkSuggestionView(String fromIri, String toIri, int sharedNeighbors, double score) {}
    public record AnalyticsView(int nodeCount, int edgeCount, List<CentralityView> centrality,
                                List<CommunityView> communities, List<LinkSuggestionView> linkSuggestions,
                                boolean truncated) {
        public AnalyticsView(int nodeCount, int edgeCount, List<CentralityView> centrality,
                             List<CommunityView> communities, List<LinkSuggestionView> linkSuggestions) {
            this(nodeCount, edgeCount, centrality, communities, linkSuggestions, false);
        }
    }
}
