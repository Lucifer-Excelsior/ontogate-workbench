// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;

@Service
public class OntologyDiffService {
    private final ProjectService projects;
    private final ChangeSetJournal journal;

    public OntologyDiffService(ProjectService projects, ChangeSetJournal journal) {
        this.projects = projects;
        this.journal = journal;
    }

    public SemanticDiff diff(String projectId, String fromRevision, String toRevision) {
        ProjectState current = projects.get(projectId);
        String target = blank(toRevision) ? current.revision() : toRevision;
        String source = blank(fromRevision)
            ? journal.previousRevision(projectId, target).orElseThrow(() -> new ChangeSetRejectedException("No previous semantic revision is available"))
            : fromRevision;
        ProjectState before = projects.getRevision(projectId, source);
        ProjectState after = projects.getRevision(projectId, target);
        Model beforeOnt = RdfCanonicalizer.canonicalizeModel(before.ontology());
        Model afterOnt = RdfCanonicalizer.canonicalizeModel(after.ontology());
        Model beforeShapes = RdfCanonicalizer.canonicalizeModel(before.shapes());
        Model afterShapes = RdfCanonicalizer.canonicalizeModel(after.shapes());
        List<StatementChange> added = new ArrayList<>();
        List<StatementChange> removed = new ArrayList<>();
        collect(afterOnt.difference(beforeOnt), "ADDED", false, added);
        collect(afterShapes.difference(beforeShapes), "ADDED", true, added);
        collect(beforeOnt.difference(afterOnt), "REMOVED", false, removed);
        collect(beforeShapes.difference(afterShapes), "REMOVED", true, removed);
        Map<String, Integer> categoryCounts = new LinkedHashMap<>();
        List.of("ENTITY", "ANNOTATION", "CLASS_HIERARCHY", "PROPERTY_SEMANTICS", "ASSERTION", "SHAPE")
            .forEach(category -> categoryCounts.put(category, 0));
        added.forEach(change -> categoryCounts.compute(change.category(), (key, value) -> value + 1));
        removed.forEach(change -> categoryCounts.compute(change.category(), (key, value) -> value + 1));
        return new SemanticDiff(projectId, source, target, added, removed, categoryCounts);
    }

    private static void collect(Model model, String change, boolean shape, List<StatementChange> target) {
        model.listStatements().toList().stream()
            .map(statement -> view(statement, change, shape))
            .sorted((left, right) -> (left.subject() + left.predicate() + left.object()).compareTo(right.subject() + right.predicate() + right.object()))
            .forEach(target::add);
    }

    private static StatementChange view(Statement statement, String change, boolean shape) {
        RDFNode object = statement.getObject();
        String objectType = object.isLiteral() ? "LITERAL" : object.isAnon() ? "BLANK_NODE" : "IRI";
        String language = null;
        String datatype = null;
        if (object.isLiteral()) {
            Literal literal = object.asLiteral();
            language = literal.getLanguage().isBlank() ? null : literal.getLanguage();
            datatype = literal.getDatatypeURI();
        }
        return new StatementChange(
            change,
            category(statement, shape),
            statement.getSubject().isURIResource() ? statement.getSubject().getURI() : statement.getSubject().toString(),
            statement.getPredicate().getURI(),
            object.isURIResource() ? object.asResource().getURI() : object.isLiteral() ? object.asLiteral().getLexicalForm() : object.toString(),
            objectType,
            language,
            datatype
        );
    }

    private static String category(Statement statement, boolean shape) {
        if (shape) return "SHAPE";
        String predicate = statement.getPredicate().getURI();
        if (RDF.type.getURI().equals(predicate) && statement.getObject().isURIResource()) {
            String type = statement.getResource().getURI();
            if (List.of(
                OWL2.Class.getURI(), OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(),
                OWL2.AnnotationProperty.getURI(), OWL2.NamedIndividual.getURI()
            ).contains(type)) return "ENTITY";
            if (List.of(
                OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
                OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(),
                OWL2.AsymmetricProperty.getURI(), OWL2.ReflexiveProperty.getURI(),
                OWL2.IrreflexiveProperty.getURI()
            ).contains(type)) return "PROPERTY_SEMANTICS";
        }
        if (List.of(
            RDFS.label.getURI(), RDFS.comment.getURI(), OWL2.deprecated.getURI(),
            "http://purl.org/dc/terms/title", "http://purl.org/dc/terms/description",
            "http://purl.org/dc/terms/isReplacedBy",
            "http://www.w3.org/2004/02/skos/core#definition", "http://www.w3.org/2004/02/skos/core#prefLabel"
        ).contains(predicate)) return "ANNOTATION";
        if (List.of(
            RDFS.subClassOf.getURI(), OWL2.equivalentClass.getURI(), OWL2.disjointWith.getURI()
        ).contains(predicate)) return "CLASS_HIERARCHY";
        if (List.of(
            RDFS.domain.getURI(), RDFS.range.getURI(), RDFS.subPropertyOf.getURI(),
            OWL2.equivalentProperty.getURI(), OWL2.inverseOf.getURI(), OWL2.propertyChainAxiom.getURI()
        ).contains(predicate)) return "PROPERTY_SEMANTICS";
        return "ASSERTION";
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public record SemanticDiff(
        String projectId,
        String fromRevision,
        String toRevision,
        List<StatementChange> added,
        List<StatementChange> removed,
        Map<String, Integer> categoryCounts
    ) {}

    public record StatementChange(
        String change,
        String category,
        String subject,
        String predicate,
        String object,
        String objectType,
        String language,
        String datatype
    ) {}
}
