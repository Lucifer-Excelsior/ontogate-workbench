// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.shacl.vocabulary.SHACLM;
import org.springframework.stereotype.Service;

@Service
public class OntologyGraphService {
    private static final org.apache.jena.rdf.model.Property SH_DATATYPE = ResourceFactory.createProperty(SHACLM.NS, "datatype");
    private static final org.apache.jena.rdf.model.Property SH_CLASS = ResourceFactory.createProperty(SHACLM.NS, "class");
    private static final org.apache.jena.rdf.model.Property SH_NODE_KIND = ResourceFactory.createProperty(SHACLM.NS, "nodeKind");
    private static final org.apache.jena.rdf.model.Property SH_PATTERN = ResourceFactory.createProperty(SHACLM.NS, "pattern");
    private static final org.apache.jena.rdf.model.Property SH_MIN_LENGTH = ResourceFactory.createProperty(SHACLM.NS, "minLength");
    private static final org.apache.jena.rdf.model.Property SH_MAX_LENGTH = ResourceFactory.createProperty(SHACLM.NS, "maxLength");
    private static final org.apache.jena.rdf.model.Property SH_SEVERITY = ResourceFactory.createProperty(SHACLM.NS, "severity");
    private static final org.apache.jena.rdf.model.Property SH_ALTERNATIVE_PATH = ResourceFactory.createProperty(SHACLM.NS, "alternativePath");
    private static final org.apache.jena.rdf.model.Property SH_INVERSE_PATH = ResourceFactory.createProperty(SHACLM.NS, "inversePath");
    private static final org.apache.jena.rdf.model.Property SH_ZERO_OR_MORE_PATH = ResourceFactory.createProperty(SHACLM.NS, "zeroOrMorePath");
    private static final org.apache.jena.rdf.model.Property SH_ONE_OR_MORE_PATH = ResourceFactory.createProperty(SHACLM.NS, "oneOrMorePath");
    private static final org.apache.jena.rdf.model.Property SH_ZERO_OR_ONE_PATH = ResourceFactory.createProperty(SHACLM.NS, "zeroOrOnePath");
    private static final int MAXIMUM_NODES = 200;
    private static final int MAXIMUM_EDGES = 500;
    private static final Set<String> STRUCTURAL_PREDICATES = Set.of(
        RDFS.subClassOf.getURI(), RDFS.subPropertyOf.getURI(), RDFS.domain.getURI(), RDFS.range.getURI(),
        OWL2.inverseOf.getURI(), OWL2.equivalentClass.getURI(), OWL2.disjointWith.getURI()
    );

    public OntologyGraph graph(ProjectState project) {
        Model model = project.ontology();
        String preferredLang = project.defaultLanguage();
        Map<String, GraphNode> nodes = new LinkedHashMap<>();
        addTyped(model, OWL2.Class, "CLASS", preferredLang, nodes);
        addTyped(model, OWL2.ObjectProperty, "OBJECT_PROPERTY", preferredLang, nodes);
        addTyped(model, OWL2.DatatypeProperty, "DATATYPE_PROPERTY", preferredLang, nodes);
        addTyped(model, OWL2.NamedIndividual, "INDIVIDUAL", preferredLang, nodes);
        addTyped(model, OWL2.AnnotationProperty, "ANNOTATION_PROPERTY", preferredLang, nodes);

        Set<String> declaredNodeIris = new HashSet<>();
        for (Resource type : List.of(OWL2.Class, OWL2.ObjectProperty, OWL2.DatatypeProperty, OWL2.NamedIndividual, OWL2.AnnotationProperty))
            model.listResourcesWithProperty(RDF.type, type).toList().stream()
                .filter(resource -> resource.isURIResource() && !isStandardMetadataAnnotationDeclaration(model, resource))
                .map(Resource::getURI)
                .forEach(declaredNodeIris::add);

        List<GraphEdge> edges = new ArrayList<>();
        Set<String> seenEdgeKeys = new HashSet<>();
        int[] totalEdgeCount = {0};
        var statements = model.listStatements();
        while (statements.hasNext()) {
            Statement statement = statements.nextStatement();
            if (statement.getSubject().isAnon()
                && OWL2.equivalentClass.equals(statement.getPredicate())
                && statement.getObject().isURIResource()
                && !isVocabularyType(statement.getObject())) {
                addAnonymousClassExpressionEdges(
                    model, statement.getObject().asResource(), statement.getSubject(), OWL2.equivalentClass.getURI(),
                    preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, 0, new HashSet<>()
                );
                continue;
            }
            if (statement.getSubject().isAnon()
                && RDFS.subClassOf.equals(statement.getPredicate())
                && statement.getObject().isURIResource()
                && !isVocabularyType(statement.getObject())) {
                addLhsAnonymousClassExpressionEdges(
                    model, statement.getSubject(), statement.getObject().asResource(), RDFS.subClassOf.getURI(),
                    preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, 0, new HashSet<>()
                );
                continue;
            }
            if (!statement.getSubject().isURIResource()) continue;
            if (OWL2.disjointUnionOf.equals(statement.getPredicate())) {
                List<Resource> namedMembers = new ArrayList<>();
                for (RDFNode item : safeRdfListItems(model, statement.getObject())) {
                    if (item.isURIResource() && !isVocabularyType(item)) {
                        Resource member = item.asResource();
                        namedMembers.add(member);
                        addGraphEdge(
                            model, member, statement.getSubject(), RDFS.subClassOf.getURI(),
                            preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount
                        );
                    } else if (item.isAnon()) {
                        addLhsAnonymousClassExpressionEdges(
                            model, item.asResource(), statement.getSubject(), RDFS.subClassOf.getURI(),
                            preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, 0, new HashSet<>()
                        );
                    }
                }
                for (int i = 0; i < namedMembers.size(); i++) {
                    for (int j = i + 1; j < namedMembers.size(); j++) {
                        addGraphEdge(
                            model, namedMembers.get(i), namedMembers.get(j), OWL2.disjointWith.getURI(),
                            preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount
                        );
                    }
                }
                continue;
            }
            if (OWL2.propertyChainAxiom.equals(statement.getPredicate())) {
                for (RDFNode item : safeRdfListItems(model, statement.getObject())) {
                    if (item.isURIResource() && !isVocabularyType(item)) {
                        addGraphEdge(
                            model, statement.getSubject(), item.asResource(), OWL2.propertyChainAxiom.getURI(),
                            preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount
                        );
                    }
                }
                continue;
            }
            if (statement.getObject().isAnon()
                && (RDFS.subClassOf.equals(statement.getPredicate())
                    || OWL2.equivalentClass.equals(statement.getPredicate())
                    || RDFS.domain.equals(statement.getPredicate())
                    || RDFS.range.equals(statement.getPredicate()))) {
                addAnonymousClassExpressionEdges(
                    model, statement.getSubject(), statement.getObject().asResource(), statement.getPredicate().getURI(),
                    preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, 0, new HashSet<>()
                );
                continue;
            }
            if (!statement.getObject().isURIResource()) continue;
            String predicate = statement.getPredicate().getURI();
            boolean classAssertion = RDF.type.getURI().equals(predicate) && !isVocabularyType(statement.getObject());
            if (RDF.type.getURI().equals(predicate) && !classAssertion) continue;
            if (!STRUCTURAL_PREDICATES.contains(predicate) && !classAssertion && !declaredNodeIris.contains(statement.getSubject().getURI())) continue;
            Resource source = statement.getSubject();
            Resource target = statement.getObject().asResource();
            if (isVocabularyType(target) && !declaredNodeIris.contains(target.getURI())) continue;
            addGraphEdge(model, source, target, predicate, preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount);
        }
        model.listSubjectsWithProperty(RDF.type, OWL2.AllDisjointClasses).forEachRemaining(adc -> {
            Statement membersStmt = model.getProperty(adc, OWL2.members);
            if (membersStmt == null) return;
            List<Resource> members = new ArrayList<>();
            for (RDFNode item : safeRdfListItems(model, membersStmt.getObject())) {
                if (item.isURIResource() && !isVocabularyType(item)) {
                    members.add(item.asResource());
                }
            }
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    Resource left = members.get(i);
                    Resource right = members.get(j);
                    if (!left.equals(right)) {
                        addGraphEdge(
                            model, left, right, OWL2.disjointWith.getURI(),
                            preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount
                        );
                    }
                }
            }
        });
        Map<String, Integer> degreeByIri = new LinkedHashMap<>();
        for (GraphEdge edge : edges) {
            GraphNode srcNode = nodes.get(edge.source());
            GraphNode tgtNode = nodes.get(edge.target());
            boolean annotationEndpoint = (srcNode != null && "ANNOTATION_PROPERTY".equals(srcNode.kind()))
                || (tgtNode != null && "ANNOTATION_PROPERTY".equals(tgtNode.kind()));
            if (!annotationEndpoint) {
                degreeByIri.merge(edge.source(), 1, Integer::sum);
                degreeByIri.merge(edge.target(), 1, Integer::sum);
            }
        }
        List<GraphNode> sortedNodes = nodes.values().stream()
            .sorted(Comparator
                .comparingInt((GraphNode n) -> kindRank(n.kind()))
                .thenComparing((GraphNode n) -> degreeByIri.getOrDefault(n.id(), 0), Comparator.reverseOrder())
                .thenComparing(GraphNode::statementCount, Comparator.reverseOrder())
                .thenComparing(GraphNode::label, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(GraphNode::id))
            .limit(MAXIMUM_NODES)
            .toList();
        Set<String> visible = sortedNodes.stream().map(GraphNode::id).collect(java.util.stream.Collectors.toSet());
        List<GraphEdge> visibleEdges = edges.stream().filter(edge -> visible.contains(edge.source()) && visible.contains(edge.target())).toList();
        int totalNodeCount = Math.max(declaredNodeIris.size(), nodes.size());
        boolean truncated = totalNodeCount > sortedNodes.size() || totalEdgeCount[0] > visibleEdges.size();
        String reason = truncated
            ? "Canvas renders a bounded graph projection; use the paginated entity catalog and detail view to inspect all relationships."
            : null;
        return new OntologyGraph(
            project.id(), project.revision(), sortedNodes, visibleEdges, truncated,
            totalNodeCount, sortedNodes.size(), totalEdgeCount[0], visibleEdges.size(), reason
        );
    }

    private static void addGraphEdge(
        Model model,
        Resource source,
        Resource target,
        String predicateUri,
        String preferredLang,
        Map<String, GraphNode> nodes,
        List<GraphEdge> edges,
        Set<String> seenEdgeKeys,
        int[] totalEdgeCount
    ) {
        String srcUri = source.getURI();
        String tgtUri = target.getURI();
        if (!seenEdgeKeys.add(srcUri + "|" + predicateUri + "|" + tgtUri)) return;
        totalEdgeCount[0]++;
        if (edges.size() >= MAXIMUM_EDGES) return;
        addReferenced(model, source, preferredLang, nodes);
        addReferenced(model, target, preferredLang, nodes);
        if (nodes.containsKey(srcUri) && nodes.containsKey(tgtUri)) {
            edges.add(new GraphEdge("edge-" + edges.size(), srcUri, tgtUri, predicateUri, local(predicateUri)));
        }
    }

    private static void addAnonymousClassExpressionEdges(
        Model model,
        Resource source,
        Resource expr,
        String fallbackPredicateUri,
        String preferredLang,
        Map<String, GraphNode> nodes,
        List<GraphEdge> edges,
        Set<String> seenEdgeKeys,
        int[] totalEdgeCount,
        int depth,
        Set<Resource> visiting
    ) {
        if (expr == null || depth > 4 || !visiting.add(expr)) return;
        try {
            Statement onProp = model.getProperty(expr, OWL2.onProperty);
            if (onProp != null && onProp.getObject().isURIResource()) {
                String predUri = onProp.getObject().asResource().getURI();
                for (org.apache.jena.rdf.model.Property fillerPred : List.of(
                    OWL2.someValuesFrom, OWL2.allValuesFrom, OWL2.hasValue, OWL2.onClass
                )) {
                    model.listObjectsOfProperty(expr, fillerPred).forEachRemaining(filler -> {
                        if (filler.isURIResource() && !isVocabularyType(filler)) {
                            addGraphEdge(model, source, filler.asResource(), predUri, preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount);
                        } else if (filler.isAnon()) {
                            addAnonymousClassExpressionEdges(
                                model, source, filler.asResource(), predUri,
                                preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, depth + 1, visiting
                            );
                        }
                    });
                }
            }
            for (org.apache.jena.rdf.model.Property listPred : List.of(OWL2.intersectionOf, OWL2.unionOf)) {
                model.listObjectsOfProperty(expr, listPred).forEachRemaining(head -> {
                    for (RDFNode item : safeRdfListItems(model, head)) {
                        if (item.isURIResource() && !isVocabularyType(item)) {
                            addGraphEdge(model, source, item.asResource(), fallbackPredicateUri, preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount);
                        } else if (item.isAnon()) {
                            addAnonymousClassExpressionEdges(
                                model, source, item.asResource(), fallbackPredicateUri,
                                preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, depth + 1, visiting
                            );
                        }
                    }
                });
            }
        } finally {
            visiting.remove(expr);
        }
    }

    private static void addLhsAnonymousClassExpressionEdges(
        Model model,
        Resource expr,
        Resource target,
        String fallbackPredicateUri,
        String preferredLang,
        Map<String, GraphNode> nodes,
        List<GraphEdge> edges,
        Set<String> seenEdgeKeys,
        int[] totalEdgeCount,
        int depth,
        Set<Resource> visiting
    ) {
        if (expr == null || depth > 4 || !visiting.add(expr)) return;
        try {
            Statement onProp = model.getProperty(expr, OWL2.onProperty);
            if (onProp != null && onProp.getObject().isURIResource()) {
                String predUri = onProp.getObject().asResource().getURI();
                for (org.apache.jena.rdf.model.Property fillerPred : List.of(
                    OWL2.someValuesFrom, OWL2.allValuesFrom, OWL2.hasValue, OWL2.onClass
                )) {
                    model.listObjectsOfProperty(expr, fillerPred).forEachRemaining(filler -> {
                        if (filler.isURIResource() && !isVocabularyType(filler)) {
                            addGraphEdge(model, target, filler.asResource(), predUri, preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount);
                        } else if (filler.isAnon()) {
                            addAnonymousClassExpressionEdges(
                                model, target, filler.asResource(), predUri,
                                preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, depth + 1, visiting
                            );
                        }
                    });
                }
            }
            for (org.apache.jena.rdf.model.Property listPred : List.of(OWL2.intersectionOf, OWL2.unionOf)) {
                model.listObjectsOfProperty(expr, listPred).forEachRemaining(head -> {
                    for (RDFNode item : safeRdfListItems(model, head)) {
                        if (item.isURIResource() && !isVocabularyType(item)) {
                            addGraphEdge(model, item.asResource(), target, fallbackPredicateUri, preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount);
                        } else if (item.isAnon()) {
                            addLhsAnonymousClassExpressionEdges(
                                model, item.asResource(), target, fallbackPredicateUri,
                                preferredLang, nodes, edges, seenEdgeKeys, totalEdgeCount, depth + 1, visiting
                            );
                        }
                    }
                });
            }
        } finally {
            visiting.remove(expr);
        }
    }

    private static List<RDFNode> safeRdfListItems(Model model, RDFNode head) {
        List<RDFNode> items = new ArrayList<>();
        Set<Resource> visited = new HashSet<>();
        RDFNode current = head;
        while (current != null && current.isResource() && items.size() < 4096) {
            Resource cell = current.asResource();
            if (RDF.nil.equals(cell) || !visited.add(cell)) break;
            Statement first = model.getProperty(cell, RDF.first);
            if (first != null) items.add(first.getObject());
            Statement rest = model.getProperty(cell, RDF.rest);
            current = rest == null ? null : rest.getObject();
        }
        return items;
    }

    public EntityCatalog catalog(ProjectState project, String requestedKind, String requestedQuery, int requestedOffset, int requestedLimit) {
        String kind = requestedKind == null ? "CLASS" : requestedKind.trim().toUpperCase();
        List<Resource> types = switch (kind) {
            case "CLASS" -> List.of(OWL2.Class);
            case "PROPERTY" -> List.of(OWL2.ObjectProperty, OWL2.DatatypeProperty, OWL2.AnnotationProperty);
            case "OBJECT_PROPERTY" -> List.of(OWL2.ObjectProperty);
            case "DATATYPE_PROPERTY" -> List.of(OWL2.DatatypeProperty);
            case "INDIVIDUAL" -> List.of(OWL2.NamedIndividual);
            default -> throw new IllegalArgumentException("Unsupported entity catalog kind: " + requestedKind);
        };
        int offset = Math.max(0, requestedOffset);
        int limit = Math.max(1, Math.min(100, requestedLimit));
        String query = requestedQuery == null ? "" : requestedQuery.trim().toLowerCase();
        Model model = project.ontology();
        List<Resource> declared = types.stream()
            .flatMap(type -> model.listResourcesWithProperty(RDF.type, type).toList().stream())
            .filter(resource -> resource.isURIResource() && !isStandardMetadataAnnotationDeclaration(model, resource))
            .collect(java.util.stream.Collectors.toMap(Resource::getURI, resource -> resource, (left, right) -> left, LinkedHashMap::new))
            .values().stream().toList();
        Set<String> declaredIris = declared.stream().map(Resource::getURI).collect(java.util.stream.Collectors.toSet());
        List<CatalogItem> matching = declared.stream()
            .map(resource -> catalogItem(model, resource, catalogKind(model, resource, kind), declaredIris, project.defaultLanguage()))
            .filter(item -> query.isBlank() || (item.label() + " " + item.id()).toLowerCase().contains(query))
            .sorted(Comparator.comparing(CatalogItem::label, String.CASE_INSENSITIVE_ORDER).thenComparing(CatalogItem::id))
            .toList();
        List<CatalogItem> page = matching.stream().skip(offset).limit(limit).toList();
        return new EntityCatalog(
            project.id(), project.revision(), kind, requestedQuery == null ? "" : requestedQuery.trim(),
            offset, limit, matching.size(), offset + page.size() < matching.size(), page
        );
    }

    public EntityCatalog classHierarchy(ProjectState project, String requestedParentIri, int requestedOffset, int requestedLimit) {
        int offset = Math.max(0, requestedOffset);
        int limit = Math.max(1, Math.min(100, requestedLimit));
        String parentIri = requestedParentIri == null ? "" : requestedParentIri.trim();
        Model model = project.ontology();
        List<Resource> declared = model.listResourcesWithProperty(RDF.type, OWL2.Class).toList().stream()
            .filter(Resource::isURIResource)
            .collect(java.util.stream.Collectors.toMap(Resource::getURI, resource -> resource, (left, right) -> left, LinkedHashMap::new))
            .values().stream().toList();
        Set<String> declaredIris = declared.stream().map(Resource::getURI).collect(java.util.stream.Collectors.toSet());
        List<CatalogItem> matching = declared.stream()
            .filter(resource -> {
                List<String> parents = model.listObjectsOfProperty(resource, RDFS.subClassOf).toList().stream()
                    .filter(RDFNode::isURIResource).map(node -> node.asResource().getURI()).distinct().toList();
                if (!parentIri.isBlank()) return parents.contains(parentIri);
                return parents.isEmpty() || parents.stream().noneMatch(declaredIris::contains)
                    || reaches(model, resource.getURI(), resource.getURI(), new HashSet<>());
            })
            .map(resource -> catalogItem(model, resource, "CLASS", declaredIris, project.defaultLanguage()))
            .sorted(Comparator.comparing(CatalogItem::label, String.CASE_INSENSITIVE_ORDER).thenComparing(CatalogItem::id))
            .toList();
        List<CatalogItem> page = matching.stream().skip(offset).limit(limit).toList();
        return new EntityCatalog(
            project.id(), project.revision(), "CLASS", parentIri, offset, limit,
            matching.size(), offset + page.size() < matching.size(), page
        );
    }

    public OntologyNeighborhood neighborhood(ProjectState project, String focusIri, int requestedDepth, int requestedLimit) {
        if (focusIri == null || focusIri.isBlank()) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Focus IRI is required");
        }
        int depth = Math.max(1, Math.min(3, requestedDepth));
        int limit = Math.max(5, Math.min(100, requestedLimit));
        Model model = project.ontology();
        Map<String, Integer> distances = new LinkedHashMap<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        distances.put(focusIri, 0);
        queue.add(focusIri);
        boolean truncated = false;

        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            int currentDepth = distances.get(current);
            if (currentDepth >= depth) continue;
            Resource resource = model.createResource(current);
            List<String> adjacent = new ArrayList<>();
            model.listStatements(resource, null, (RDFNode) null).toList().stream()
                .filter(statement -> statement.getObject().isURIResource() && !vocabularyDeclaration(statement))
                .map(statement -> statement.getObject().asResource().getURI())
                .forEach(adjacent::add);
            model.listStatements(null, null, resource).toList().stream()
                .filter(statement -> statement.getSubject().isURIResource() && !vocabularyDeclaration(statement))
                .map(statement -> statement.getSubject().getURI())
                .forEach(adjacent::add);
            for (String iri : adjacent.stream().distinct().sorted().toList()) {
                if (distances.containsKey(iri)) continue;
                if (distances.size() >= limit) {
                    truncated = true;
                    continue;
                }
                distances.put(iri, currentDepth + 1);
                queue.addLast(iri);
            }
        }

        Map<String, GraphNode> nodes = new LinkedHashMap<>();
        distances.keySet().forEach(iri -> {
            Resource resource = model.createResource(iri);
            nodes.put(iri, node(model, resource, kind(model, resource), project.defaultLanguage()));
        });
        List<GraphEdge> edges = new ArrayList<>();
        Set<String> edgeKeys = new HashSet<>();
        for (String iri : distances.keySet()) {
            Resource source = model.createResource(iri);
            for (Statement statement : model.listStatements(source, null, (RDFNode) null).toList()) {
                if (!statement.getObject().isURIResource() || vocabularyDeclaration(statement)) continue;
                String target = statement.getObject().asResource().getURI();
                if (!distances.containsKey(target)) continue;
                String key = iri + "|" + statement.getPredicate().getURI() + "|" + target;
                if (!edgeKeys.add(key)) continue;
                edges.add(new GraphEdge("edge-" + edges.size(), iri, target, statement.getPredicate().getURI(), local(statement.getPredicate().getURI())));
                if (edges.size() >= MAXIMUM_EDGES) {
                    truncated = true;
                    break;
                }
            }
            if (edges.size() >= MAXIMUM_EDGES) break;
        }
        return new OntologyNeighborhood(
            project.id(), project.revision(), focusIri, depth, limit,
            nodes.values().stream().toList(), edges, distances, truncated
        );
    }

    private static CatalogItem catalogItem(Model model, Resource resource, String kind, Set<String> declaredIris, String preferredLang) {
        List<String> parents = "CLASS".equals(kind)
            ? model.listObjectsOfProperty(resource, RDFS.subClassOf).toList().stream()
                .filter(RDFNode::isURIResource).map(node -> node.asResource().getURI()).distinct().sorted().toList()
            : List.of();
        long childCount = "CLASS".equals(kind)
            ? model.listSubjectsWithProperty(RDFS.subClassOf, resource).toList().stream().filter(Resource::isURIResource).count()
            : 0;
        boolean unresolvedParent = parents.stream().anyMatch(parent -> !declaredIris.contains(parent));
        boolean cyclic = "CLASS".equals(kind) && reaches(model, resource.getURI(), resource.getURI(), new HashSet<>());
        GraphNode graphNode = node(model, resource, kind, preferredLang);
        return new CatalogItem(
            graphNode.id(), graphNode.label(), graphNode.kind(), graphNode.statementCount(),
            parents, childCount, unresolvedParent, cyclic
        );
    }

    private static String catalogKind(Model model, Resource resource, String requestedKind) {
        if (!"PROPERTY".equals(requestedKind)) return requestedKind;
        if (model.contains(resource, RDF.type, OWL2.ObjectProperty)) return "OBJECT_PROPERTY";
        if (model.contains(resource, RDF.type, OWL2.DatatypeProperty)) return "DATATYPE_PROPERTY";
        return "ANNOTATION_PROPERTY";
    }

    private static String kind(Model model, Resource resource) {
        if (model.contains(resource, RDF.type, OWL2.Class)) return "CLASS";
        if (model.contains(resource, RDF.type, OWL2.ObjectProperty)) return "OBJECT_PROPERTY";
        if (model.contains(resource, RDF.type, OWL2.DatatypeProperty)) return "DATATYPE_PROPERTY";
        if (model.contains(resource, RDF.type, OWL2.AnnotationProperty)) return "ANNOTATION_PROPERTY";
        if (model.contains(resource, RDF.type, OWL2.NamedIndividual)) return "INDIVIDUAL";
        return "REFERENCE";
    }

    private static boolean vocabularyDeclaration(Statement statement) {
        return RDF.type.getURI().equals(statement.getPredicate().getURI()) && isVocabularyType(statement.getObject());
    }

    private static boolean reaches(Model model, String start, String target, Set<String> visited) {
        if (!visited.add(start)) return false;
        Resource resource = model.createResource(start);
        for (RDFNode parent : model.listObjectsOfProperty(resource, RDFS.subClassOf).toList()) {
            if (!parent.isURIResource()) continue;
            String parentIri = parent.asResource().getURI();
            if (target.equals(parentIri) || reaches(model, parentIri, target, visited)) return true;
        }
        return false;
    }

    /** Checks whether a term IRI appears in the current revision's ontology or SHACL shapes graph. */
    public boolean termExists(ProjectState project, String iri) {
        Resource entity = project.ontology().createResource(iri);
        boolean inOntology = project.ontology().contains(entity, null, (RDFNode) null)
            || project.ontology().contains(null, null, entity);
        boolean inShapes = project.shapes().contains(entity, null, (RDFNode) null)
            || project.shapes().contains(null, null, entity);
        return inOntology || inShapes;
    }

    public EntityDetail entity(ProjectState project, String iri) {
        if (iri == null || iri.isBlank()) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Entity IRI is required");
        }
        Resource entity = project.ontology().createResource(iri.trim());
        List<AnnotationValue> annotations = project.ontology().listStatements(entity, null, (RDFNode) null).toList().stream()
            .filter(statement -> statement.getObject().isLiteral())
            .map(statement -> {
                var literal = statement.getObject().asLiteral();
                return new AnnotationValue(
                    statement.getPredicate().getURI(), literal.getLexicalForm(),
                    literal.getLanguage().isBlank() ? null : literal.getLanguage(), literal.getDatatypeURI()
                );
            }).toList();
        List<EntityStatement> outgoing = project.ontology().listStatements(entity, null, (RDFNode) null).toList().stream()
            .filter(statement -> !statement.getObject().isLiteral())
            .map(statement -> statement(statement, "OUTGOING"))
            .toList();
        List<EntityStatement> incoming = project.ontology().listStatements(null, null, entity).toList().stream()
            .map(statement -> statement(statement, "INCOMING"))
            .toList();
        Resource shapeEntity = project.shapes().createResource(entity.getURI());
        Set<Resource> matchingShapes = new LinkedHashSet<>();
        for (org.apache.jena.rdf.model.Property targetPred : List.of(
            SHACLM.targetClass, SHACLM.targetNode, SHACLM.targetSubjectsOf, SHACLM.targetObjectsOf
        )) {
            project.shapes().listResourcesWithProperty(targetPred, shapeEntity).forEachRemaining(matchingShapes::add);
        }
        if (project.shapes().contains(shapeEntity, RDF.type, SHACLM.NodeShape)) {
            matchingShapes.add(shapeEntity);
        }
        List<ShapeSummary> shapes = new ArrayList<>();
        for (Resource shape : matchingShapes) {
            String shapeId = shape.isURIResource() ? shape.getURI() : shape.toString();
            List<Resource> propertyShapes = project.shapes().listObjectsOfProperty(shape, SHACLM.property).toList().stream()
                .filter(RDFNode::isResource)
                .map(RDFNode::asResource)
                .toList();
            if (propertyShapes.isEmpty()) {
                shapes.add(shapeSummary(project.shapes(), shapeId, shape));
            } else {
                for (Resource propertyShape : propertyShapes) {
                    shapes.add(shapeSummary(project.shapes(), shapeId, propertyShape));
                }
            }
        }
        shapes.sort(Comparator
            .comparing(ShapeSummary::id, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::path, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::datatype, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::classIri, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::minCount, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::maxCount, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::pattern, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ShapeSummary::message, Comparator.nullsLast(Comparator.naturalOrder())));
        boolean deprecated = project.ontology().listObjectsOfProperty(entity, OWL2.deprecated).toList().stream()
            .anyMatch(OntologyGraphService::isTrueLiteral);
        return new EntityDetail(project.id(), project.revision(), iri, deprecated, annotations, outgoing, incoming, List.copyOf(shapes));
    }

    private static ShapeSummary shapeSummary(Model shapesModel, String shapeId, Resource propertyShape) {
        return new ShapeSummary(
            shapeId,
            formatShaclPath(shapesModel, propertyShape),
            integerValue(shapesModel, propertyShape, SHACLM.minCount),
            integerValue(shapesModel, propertyShape, SHACLM.maxCount),
            resourceValue(shapesModel, propertyShape, SH_DATATYPE),
            resourceValue(shapesModel, propertyShape, SH_CLASS),
            resourceValue(shapesModel, propertyShape, SH_NODE_KIND),
            literalValue(shapesModel, propertyShape, SH_PATTERN),
            integerValue(shapesModel, propertyShape, SH_MIN_LENGTH),
            integerValue(shapesModel, propertyShape, SH_MAX_LENGTH),
            resourceValue(shapesModel, propertyShape, SH_SEVERITY),
            literalValue(shapesModel, propertyShape, SHACLM.message)
        );
    }

    private record FormattedPath(String text, boolean atomic) {}

    private static String formatShaclPath(Model shapesModel, Resource propertyShape) {
        if (propertyShape == null) return null;
        Statement pathStmt = shapesModel.getProperty(propertyShape, SHACLM.path);
        if (pathStmt == null) return null;
        FormattedPath formatted = formatShaclPathNode(shapesModel, pathStmt.getObject(), new HashSet<>(), true);
        return formatted == null ? null : formatted.text();
    }

    private static FormattedPath formatShaclPathNode(Model shapesModel, RDFNode node, Set<Resource> visiting, boolean topLevel) {
        if (node == null || !node.isResource()) return null;
        Resource res = node.asResource();
        if (res.isURIResource()) {
            return new FormattedPath(topLevel ? res.getURI() : "<" + res.getURI() + ">", true);
        }
        if (!visiting.add(res)) return new FormattedPath("_:cycle", true);
        try {
            if (shapesModel.contains(res, RDF.first, (RDFNode) null)) {
                List<String> parts = new ArrayList<>();
                for (RDFNode item : safeRdfListItems(shapesModel, res)) {
                    FormattedPath formatted = formatShaclPathNode(shapesModel, item, visiting, false);
                    if (formatted != null) parts.add(formatted.text());
                }
                if (parts.isEmpty()) return new FormattedPath(res.toString(), true);
                String joined = String.join(" / ", parts);
                return topLevel ? new FormattedPath(joined, false) : new FormattedPath("(" + joined + ")", true);
            }
            Statement altStmt = shapesModel.getProperty(res, SH_ALTERNATIVE_PATH);
            if (altStmt != null) {
                List<String> parts = new ArrayList<>();
                for (RDFNode item : safeRdfListItems(shapesModel, altStmt.getObject())) {
                    FormattedPath formatted = formatShaclPathNode(shapesModel, item, visiting, false);
                    if (formatted != null) parts.add(formatted.text());
                }
                if (parts.isEmpty()) return new FormattedPath(res.toString(), true);
                String joined = String.join(" | ", parts);
                return topLevel ? new FormattedPath(joined, false) : new FormattedPath("(" + joined + ")", true);
            }
            Statement invStmt = shapesModel.getProperty(res, SH_INVERSE_PATH);
            if (invStmt != null) {
                FormattedPath inner = formatShaclPathNode(shapesModel, invStmt.getObject(), visiting, false);
                if (inner == null) return new FormattedPath(res.toString(), true);
                String arg = inner.atomic() ? inner.text() : "(" + inner.text() + ")";
                return new FormattedPath("^" + arg, false);
            }
            Statement zomStmt = shapesModel.getProperty(res, SH_ZERO_OR_MORE_PATH);
            if (zomStmt != null) {
                FormattedPath inner = formatShaclPathNode(shapesModel, zomStmt.getObject(), visiting, false);
                if (inner == null) return new FormattedPath(res.toString(), true);
                String arg = inner.atomic() ? inner.text() : "(" + inner.text() + ")";
                return new FormattedPath(arg + "*", false);
            }
            Statement oomStmt = shapesModel.getProperty(res, SH_ONE_OR_MORE_PATH);
            if (oomStmt != null) {
                FormattedPath inner = formatShaclPathNode(shapesModel, oomStmt.getObject(), visiting, false);
                if (inner == null) return new FormattedPath(res.toString(), true);
                String arg = inner.atomic() ? inner.text() : "(" + inner.text() + ")";
                return new FormattedPath(arg + "+", false);
            }
            Statement zooStmt = shapesModel.getProperty(res, SH_ZERO_OR_ONE_PATH);
            if (zooStmt != null) {
                FormattedPath inner = formatShaclPathNode(shapesModel, zooStmt.getObject(), visiting, false);
                if (inner == null) return new FormattedPath(res.toString(), true);
                String arg = inner.atomic() ? inner.text() : "(" + inner.text() + ")";
                return new FormattedPath(arg + "?", false);
            }
            return new FormattedPath(res.toString(), true);
        } finally {
            visiting.remove(res);
        }
    }

    private static EntityStatement statement(Statement statement, String direction) {
        RDFNode object = statement.getObject();
        return new EntityStatement(
            direction,
            statement.getSubject().isURIResource() ? statement.getSubject().getURI() : statement.getSubject().toString(),
            statement.getPredicate().getURI(),
            object.isURIResource() ? object.asResource().getURI() : object.toString()
        );
    }

    private static String resourceValue(Model model, Resource subject, org.apache.jena.rdf.model.Property predicate) {
        if (subject == null) return null;
        Statement statement = model.getProperty(subject, predicate);
        return statement != null && statement.getObject().isURIResource() ? statement.getResource().getURI() : null;
    }

    private static boolean isTrueLiteral(RDFNode value) {
        if (value == null || !value.isLiteral()) return false;
        String lex = value.asLiteral().getLexicalForm().trim();
        return "true".equalsIgnoreCase(lex) || "1".equals(lex);
    }

    private static Integer integerValue(Model model, Resource subject, org.apache.jena.rdf.model.Property predicate) {
        if (subject == null) return null;
        Statement statement = model.getProperty(subject, predicate);
        if (statement == null || !statement.getObject().isLiteral()) return null;
        try {
            return Integer.parseInt(statement.getLiteral().getLexicalForm().trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String literalValue(Model model, Resource subject, org.apache.jena.rdf.model.Property predicate) {
        if (subject == null) return null;
        Statement statement = model.getProperty(subject, predicate);
        return statement != null && statement.getObject().isLiteral() ? statement.getString() : null;
    }

    private static int kindRank(String kind) {
        return switch (kind == null ? "" : kind) {
            case "CLASS" -> 0;
            case "OBJECT_PROPERTY" -> 1;
            case "DATATYPE_PROPERTY" -> 2;
            case "INDIVIDUAL" -> 3;
            case "REFERENCE" -> 4;
            case "ANNOTATION_PROPERTY" -> 5;
            default -> 6;
        };
    }

    private static void addTyped(Model model, Resource type, String kind, String preferredLang, Map<String, GraphNode> nodes) {
        model.listResourcesWithProperty(RDF.type, type).forEachRemaining(resource -> {
            if (resource.isURIResource() && !isStandardMetadataAnnotationDeclaration(model, resource) && nodes.size() < MAXIMUM_NODES * 4) {
                nodes.putIfAbsent(resource.getURI(), node(model, resource, kind, preferredLang));
            }
        });
    }

    private static boolean isStandardMetadataAnnotationDeclaration(Model model, Resource resource) {
        if (!resource.isURIResource()) return false;
        String uri = resource.getURI();
        if (!(uri.startsWith(org.apache.jena.vocabulary.DCTerms.NS)
                || uri.startsWith("http://purl.org/dc/elements/1.1/")
                || uri.startsWith("http://www.w3.org/2004/02/skos/core#"))) {
            return false;
        }
        List<Statement> outgoing = model.listStatements(resource, null, (RDFNode) null).toList();
        return outgoing.size() == 1
            && RDF.type.equals(outgoing.get(0).getPredicate())
            && OWL2.AnnotationProperty.equals(outgoing.get(0).getObject())
            && !model.listStatements(null, null, resource).hasNext();
    }

    private static void addReferenced(Model model, Resource resource, String preferredLang, Map<String, GraphNode> nodes) {
        if (!resource.isURIResource() || nodes.containsKey(resource.getURI()) || nodes.size() >= MAXIMUM_NODES * 4) return;
        nodes.put(resource.getURI(), node(model, resource, "REFERENCE", preferredLang));
    }

    private static GraphNode node(Model model, Resource resource, String kind, String preferredLang) {
        String text = io.ontogate.ontology.analytics.GraphAnalyticsService.labelOf(model, resource.getURI(), preferredLang);
        long statements = model.listStatements(resource, null, (RDFNode) null).toList().size();
        return new GraphNode(resource.getURI(), text, kind, statements);
    }

    private static boolean isVocabularyType(RDFNode node) {
        if (!node.isURIResource()) return true;
        String uri = node.asResource().getURI();
        return uri.startsWith(OWL2.NS) || uri.startsWith(RDF.uri) || uri.startsWith(RDFS.uri);
    }

    private static String local(String iri) {
        int hash = iri.lastIndexOf('#');
        int slash = iri.lastIndexOf('/');
        int colon = iri.lastIndexOf(':');
        int index = Math.max(hash, Math.max(slash, colon));
        return index >= 0 && index + 1 < iri.length() ? iri.substring(index + 1) : iri;
    }

    public record GraphNode(String id, String label, String kind, long statementCount) {}
    public record GraphEdge(String id, String source, String target, String predicate, String label) {}
    public record OntologyGraph(
        String projectId, String revision, List<GraphNode> nodes, List<GraphEdge> edges, boolean truncated,
        int totalNodeCount, int visibleNodeCount, int totalEdgeCount, int visibleEdgeCount, String truncationReason
    ) {}
    public record CatalogItem(
        String id,
        String label,
        String kind,
        long statementCount,
        List<String> parentIds,
        long childCount,
        boolean unresolvedParent,
        boolean cyclic
    ) {}
    public record EntityCatalog(
        String projectId,
        String revision,
        String kind,
        String query,
        int offset,
        int limit,
        int total,
        boolean hasMore,
        List<CatalogItem> items
    ) {}
    public record OntologyNeighborhood(
        String projectId,
        String revision,
        String focusIri,
        int depth,
        int limit,
        List<GraphNode> nodes,
        List<GraphEdge> edges,
        Map<String, Integer> distances,
        boolean truncated
    ) {}
    public record AnnotationValue(String predicate, String value, String language, String datatype) {}
    public record EntityStatement(String direction, String subject, String predicate, String object) {}
    public record ShapeSummary(
        String id, String path, Integer minCount, Integer maxCount,
        String datatype, String classIri, String nodeKind, String pattern,
        Integer minLength, Integer maxLength, String severity, String message
    ) {}
    public record EntityDetail(
        String projectId,
        String revision,
        String iri,
        boolean deprecated,
        List<AnnotationValue> annotations,
        List<EntityStatement> outgoing,
        List<EntityStatement> incoming,
        List<ShapeSummary> shapes
    ) {}
}
