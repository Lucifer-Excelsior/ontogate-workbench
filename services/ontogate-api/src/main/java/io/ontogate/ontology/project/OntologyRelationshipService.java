// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.semanticweb.elk.owlapi.ElkReasonerFactory;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StreamDocumentSource;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.reasoner.InferenceType;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.validation.ValidationExecutionException;

@Service
public class OntologyRelationshipService {
    private static final String PROFILE = "OWL 2 EL";
    private static final String REASONER = "ELK 0.6.0";
    private static final String LIMITATIONS = "Displays transitive class-hierarchy entailments between named classes only; does not claim full OWL 2 DL, property-chain, or arbitrary rule completeness.";

    public RelationshipView relationships(ProjectState project, String iri) {
        return relationships(project, iri, 50);
    }

    public RelationshipView relationships(ProjectState project, String iri, int requestedLimit) {
        if (iri == null || iri.isBlank()) {
            throw new io.ontogate.ontology.changes.ChangeSetRejectedException("Entity IRI is required");
        }
        int limit = Math.max(5, Math.min(100, requestedLimit));
        Model model = project.ontology();
        Resource selected = model.createResource(iri.trim());
        List<RelationshipItem> explicit = explicitRelationships(model, selected);
        List<RelationshipItem> inferred = isClass(model, selected)
            ? inferredClassHierarchy(model, iri, explicit)
            : List.of();
        List<RelationshipItem> visibleExplicit = explicit.stream().limit(limit).toList();
        int remaining = Math.max(0, limit - visibleExplicit.size());
        List<RelationshipItem> visibleInferred = inferred.stream().limit(remaining).toList();
        return new RelationshipView(
            project.id(), project.revision(), iri, PROFILE, REASONER, LIMITATIONS,
            explicit.size(), inferred.size(), explicit.size() + inferred.size() > limit,
            visibleExplicit, visibleInferred
        );
    }

    private static List<RelationshipItem> explicitRelationships(Model model, Resource selected) {
        List<RelationshipItem> items = new ArrayList<>();
        for (Statement statement : model.listStatements(selected, null, (RDFNode) null).toList()) {
            if (!statement.getObject().isURIResource() || vocabularyDeclaration(statement)) continue;
            items.add(item(model, statement, "OUTGOING", "EXPLICIT", "Explicit RDF statement in the active revision"));
        }
        for (Statement statement : model.listStatements(null, null, selected).toList()) {
            if (!statement.getSubject().isURIResource() || vocabularyDeclaration(statement)) continue;
            items.add(item(model, statement, "INCOMING", "EXPLICIT", "Explicit RDF statement in the active revision"));
        }
        return items.stream()
            .distinct()
            .sorted(Comparator.comparing(RelationshipItem::predicate).thenComparing(RelationshipItem::otherLabel))
            .toList();
    }

    private static List<RelationshipItem> inferredClassHierarchy(Model model, String iri, List<RelationshipItem> explicit) {
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            // Imported documents are governed as local modules. Keep owl:imports in the
            // authoritative revision but prevent interactive navigation from fetching IRIs.
            Model localModuleClosure = ProjectService.copy(model);
            localModuleClosure.removeAll(null, OWL2.imports, null);
            RDFDataMgr.write(output, localModuleClosure, Lang.TURTLE);
            var manager = OWLManager.createOWLOntologyManager();
            var loader = new OWLOntologyLoaderConfiguration().setMissingImportHandlingStrategy(MissingImportHandlingStrategy.SILENT);
            var ontology = manager.loadOntologyFromOntologyDocument(new StreamDocumentSource(new ByteArrayInputStream(output.toByteArray())), loader);
            var owlClass = manager.getOWLDataFactory().getOWLClass(IRI.create(iri));
            if (!ontology.containsClassInSignature(owlClass.getIRI())) return List.of();
            var reasoner = new ElkReasonerFactory().createReasoner(ontology);
            try {
                reasoner.precomputeInferences(InferenceType.CLASS_HIERARCHY);
                Set<String> explicitOutgoing = new HashSet<>();
                Set<String> explicitIncoming = new HashSet<>();
                explicit.stream().filter(item -> RDFS.subClassOf.getURI().equals(item.predicate())).forEach(item -> {
                    if ("OUTGOING".equals(item.direction())) explicitOutgoing.add(item.object());
                    else explicitIncoming.add(item.subject());
                });
                List<RelationshipItem> inferred = new ArrayList<>();
                reasoner.getSuperClasses(owlClass, false).getFlattened().stream()
                    .filter(candidate -> !candidate.isOWLThing() && !candidate.isOWLNothing())
                    .map(candidate -> candidate.getIRI().toString())
                    .filter(candidate -> !explicitOutgoing.contains(candidate))
                    .forEach(parent -> inferred.add(inferredItem(model, iri, parent, "OUTGOING")));
                reasoner.getSubClasses(owlClass, false).getFlattened().stream()
                    .filter(candidate -> !candidate.isOWLThing() && !candidate.isOWLNothing())
                    .map(candidate -> candidate.getIRI().toString())
                    .filter(candidate -> !explicitIncoming.contains(candidate))
                    .forEach(child -> inferred.add(inferredItem(model, child, iri, "INCOMING")));
                return inferred.stream().distinct()
                    .sorted(Comparator.comparing(RelationshipItem::direction).thenComparing(RelationshipItem::otherLabel))
                    .toList();
            } finally {
                reasoner.dispose();
            }
        } catch (Exception error) {
            throw new ValidationExecutionException("Unable to calculate inferred class relationships", error);
        }
    }

    private static RelationshipItem inferredItem(Model model, String subject, String object, String direction) {
        String other = "OUTGOING".equals(direction) ? object : subject;
        return new RelationshipItem(
            subject + "|" + RDFS.subClassOf.getURI() + "|" + object + "|INFERRED",
            direction, subject, RDFS.subClassOf.getURI(), object, other, label(model, other), kind(model, other),
            "INFERRED", "Entailed via OWL 2 EL class-hierarchy transitivity"
        );
    }

    private static RelationshipItem item(Model model, Statement statement, String direction, String provenance, String reason) {
        String subject = statement.getSubject().getURI();
        String object = statement.getObject().asResource().getURI();
        String other = "OUTGOING".equals(direction) ? object : subject;
        return new RelationshipItem(
            subject + "|" + statement.getPredicate().getURI() + "|" + object + "|" + provenance,
            direction, subject, statement.getPredicate().getURI(), object, other, label(model, other), kind(model, other), provenance, reason
        );
    }

    private static boolean vocabularyDeclaration(Statement statement) {
        if (!RDF.type.getURI().equals(statement.getPredicate().getURI())) return false;
        String type = statement.getObject().asResource().getURI();
        return type.startsWith(OWL2.NS) || type.startsWith(RDF.uri) || type.startsWith(RDFS.uri);
    }

    private static boolean isClass(Model model, Resource resource) {
        return model.contains(resource, RDF.type, OWL2.Class);
    }

    private static String kind(Model model, String iri) {
        Resource resource = model.createResource(iri);
        if (model.contains(resource, RDF.type, OWL2.Class)) return "CLASS";
        if (model.contains(resource, RDF.type, OWL2.ObjectProperty)) return "OBJECT_PROPERTY";
        if (model.contains(resource, RDF.type, OWL2.DatatypeProperty)) return "DATATYPE_PROPERTY";
        if (model.contains(resource, RDF.type, OWL2.NamedIndividual)) return "INDIVIDUAL";
        return "REFERENCE";
    }

    private static String label(Model model, String iri) {
        Statement label = model.getProperty(model.createResource(iri), RDFS.label);
        if (label != null && label.getObject().isLiteral()) return label.getString();
        int split = Math.max(iri.lastIndexOf('#'), Math.max(iri.lastIndexOf('/'), iri.lastIndexOf(':')));
        return split >= 0 && split + 1 < iri.length() ? iri.substring(split + 1) : iri;
    }

    public record RelationshipItem(
        String id,
        String direction,
        String subject,
        String predicate,
        String object,
        String otherIri,
        String otherLabel,
        String otherKind,
        String provenance,
        String reason
    ) {}

    public record RelationshipView(
        String projectId,
        String revision,
        String entityIri,
        String owlProfile,
        String reasoner,
        String limitations,
        int explicitRelationshipCount,
        int inferredRelationshipCount,
        boolean truncated,
        List<RelationshipItem> explicitRelationships,
        List<RelationshipItem> inferredRelationships
    ) {}
}
