// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.shacl.vocabulary.SHACLM;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;

import io.ontogate.ontology.project.IriSyntax;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.temporal.ABoxTimelineService;

/**
 * Pure RDF/SHACL model mutation primitives and operation-key validation for {@link ChangeSetService}.
 */
final class ChangeSetModelMutator {
    static final Set<String> ALLOWED_OPERATION_KEYS = Set.of(
        "op", "entityType", "iri", "newIri", "targetIri", "oldParentIri", "newParentIri",
        "predicate", "value", "language", "datatype", "reason", "ontologyIri", "importIris",
        "turtle", "packageSha256", "format", "mode", "parsedStatements", "addedStatements",
        "axiom", "shape", "targetId"
    );
    static final Map<String, Set<String>> ALLOWED_KEYS_BY_OP = Map.ofEntries(
        Map.entry("createEntity", Set.of("op", "entityType", "iri")),
        Map.entry("setAnnotation", Set.of("op", "iri", "predicate", "value", "language", "datatype")),
        Map.entry("removeAnnotation", Set.of("op", "iri", "predicate", "language")),
        Map.entry("addAxiom", Set.of("op", "axiom")),
        Map.entry("removeAxiom", Set.of("op", "axiom")),
        Map.entry("addShape", Set.of("op", "shape")),
        Map.entry("removeShape", Set.of("op", "targetId", "shape")),
        Map.entry("deprecateEntity", Set.of("op", "iri", "reason")),
        Map.entry("renameIri", Set.of("op", "iri", "newIri")),
        Map.entry("copyEntity", Set.of("op", "iri", "newIri")),
        Map.entry("moveClass", Set.of("op", "iri", "oldParentIri", "newParentIri")),
        Map.entry("mergeEntity", Set.of("op", "iri", "targetIri", "reason")),
        Map.entry("setOntologyImports", Set.of("op", "ontologyIri", "importIris")),
        Map.entry("importRdfModule", Set.of("op", "turtle", "packageSha256", "format", "mode"))
    );
    static final Set<String> ALLOWED_AXIOM_KEYS = Set.of(
        "type", "subClass", "superClass", "classIri", "equivalentClass", "disjointClass",
        "subProperty", "superProperty", "property", "inverseProperty", "characteristic",
        "domain", "range", "individual", "subject", "object",
        "value", "language", "datatype", "validFrom", "validUntil"
    );
    static final Map<String, Set<String>> ALLOWED_AXIOM_KEYS_BY_TYPE = Map.ofEntries(
        Map.entry("SubClassOf", Set.of("type", "subClass", "superClass")),
        Map.entry("EquivalentClasses", Set.of("type", "classIri", "equivalentClass")),
        Map.entry("DisjointClasses", Set.of("type", "classIri", "disjointClass")),
        Map.entry("SubObjectPropertyOf", Set.of("type", "subProperty", "superProperty")),
        Map.entry("SubDataPropertyOf", Set.of("type", "subProperty", "superProperty")),
        Map.entry("ObjectPropertyCharacteristic", Set.of("type", "property", "characteristic")),
        Map.entry("DatatypePropertyCharacteristic", Set.of("type", "property", "characteristic")),
        Map.entry("ObjectPropertyDomain", Set.of("type", "property", "domain")),
        Map.entry("ObjectPropertyRange", Set.of("type", "property", "range")),
        Map.entry("DatatypePropertyDomain", Set.of("type", "property", "domain")),
        Map.entry("DatatypePropertyRange", Set.of("type", "property", "range")),
        Map.entry("InverseObjectProperties", Set.of("type", "property", "inverseProperty")),
        Map.entry("ClassAssertion", Set.of("type", "individual", "classIri", "validFrom", "validUntil")),
        Map.entry("ObjectPropertyAssertion", Set.of("type", "subject", "property", "object", "validFrom", "validUntil")),
        Map.entry("DataPropertyAssertion", Set.of("type", "subject", "property", "value", "language", "datatype", "validFrom", "validUntil"))
    );
    static final Set<String> ALLOWED_SHAPE_KEYS = Set.of(
        "id", "targetClass", "path", "minCount", "maxCount", "minLength", "maxLength",
        "datatype", "classIri", "nodeKind", "pattern", "severity", "message", "language"
    );
    static final Set<String> ENTITY_DECLARATION_TYPES = Set.of(
        OWL2.Class.getURI(), OWL2.ObjectProperty.getURI(), OWL2.DatatypeProperty.getURI(),
        OWL2.AnnotationProperty.getURI(), OWL2.NamedIndividual.getURI()
    );
    static final Set<String> OBJECT_PROPERTY_CHARACTERISTICS = Set.of(
        OWL2.FunctionalProperty.getURI(), OWL2.InverseFunctionalProperty.getURI(),
        OWL2.TransitiveProperty.getURI(), OWL2.SymmetricProperty.getURI(),
        OWL2.AsymmetricProperty.getURI(), OWL2.ReflexiveProperty.getURI(),
        OWL2.IrreflexiveProperty.getURI()
    );
    private static final Property SH_DATATYPE = ResourceFactory.createProperty(SHACLM.NS, "datatype");
    private static final Property SH_CLASS = ResourceFactory.createProperty(SHACLM.NS, "class");
    private static final Property SH_NODE_KIND = ResourceFactory.createProperty(SHACLM.NS, "nodeKind");
    private static final Property SH_PATTERN = ResourceFactory.createProperty(SHACLM.NS, "pattern");
    private static final Property SH_MIN_LENGTH = ResourceFactory.createProperty(SHACLM.NS, "minLength");
    private static final Property SH_MAX_LENGTH = ResourceFactory.createProperty(SHACLM.NS, "maxLength");
    private static final Property SH_SEVERITY = ResourceFactory.createProperty(SHACLM.NS, "severity");
    private static final Set<String> SHACL_NODE_KINDS = Set.of(
        SHACLM.NS + "IRI", SHACLM.NS + "Literal", SHACLM.NS + "BlankNode",
        SHACLM.NS + "BlankNodeOrIRI", SHACLM.NS + "BlankNodeOrLiteral", SHACLM.NS + "IRIOrLiteral"
    );
    private static final Set<String> SHACL_SEVERITIES = Set.of(
        SHACLM.NS + "Violation", SHACLM.NS + "Warning", SHACLM.NS + "Info"
    );
    private static final Pattern XML_DOCTYPE_RE = Pattern.compile("(?is)<!doctype\\b");
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private ChangeSetModelMutator() {}

    static void validateOperationKeys(List<JsonNode> operations) {
        if (operations == null) return;
        for (JsonNode operation : operations) {
            validateOperationKeys(operation);
        }
    }

    static void validateOperationKeys(JsonNode operation) {
        require(operation != null && operation.isObject(), "Each ChangeSet operation must be a JSON object");
        String op = operation.hasNonNull("op") && operation.get("op").isTextual() ? operation.get("op").asText() : "";
        Set<String> allowedTop = ALLOWED_KEYS_BY_OP.get(op);
        var fieldNames = operation.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!ALLOWED_OPERATION_KEYS.contains(field) || (allowedTop != null && !allowedTop.contains(field))) {
                throw new ChangeSetRejectedException("Unknown operation field: " + field);
            }
        }
        if ("addAxiom".equals(op) || "removeAxiom".equals(op)) {
            JsonNode axiom = operation.get("axiom");
            if (axiom != null && axiom.isObject()) {
                String axiomType = axiom.hasNonNull("type") && axiom.get("type").isTextual()
                    ? axiom.get("type").asText()
                    : "";
                Set<String> allowedAxiom = ALLOWED_AXIOM_KEYS_BY_TYPE.get(axiomType);
                var axiomFields = axiom.fieldNames();
                while (axiomFields.hasNext()) {
                    String f = axiomFields.next();
                    if (!ALLOWED_AXIOM_KEYS.contains(f) || (allowedAxiom != null && !allowedAxiom.contains(f))) {
                        throw new ChangeSetRejectedException("Unknown axiom field: " + f);
                    }
                }
            }
        }
        if ("addShape".equals(op) || "removeShape".equals(op)) {
            JsonNode shape = operation.get("shape");
            if (shape != null && shape.isObject()) {
                var shapeFields = shape.fieldNames();
                while (shapeFields.hasNext()) {
                    String f = shapeFields.next();
                    if (!ALLOWED_SHAPE_KEYS.contains(f)) {
                        throw new ChangeSetRejectedException("Unknown shape field: " + f);
                    }
                }
            }
        }
    }

    static void applyOperation(Model ontology, Model shapes, JsonNode operation, String defaultLanguage) {
        validateOperationKeys(operation);
        String op = text(operation, "op");
        switch (op) {
            case "createEntity" -> createEntity(ontology, operation);
            case "setAnnotation" -> setAnnotation(ontology, operation, defaultLanguage);
            case "removeAnnotation" -> removeAnnotation(ontology, operation);
            case "addAxiom" -> addAxiom(ontology, requiredNode(operation, "axiom"), defaultLanguage);
            case "removeAxiom" -> removeAxiom(ontology, requiredNode(operation, "axiom"), defaultLanguage);
            case "addShape" -> addShape(ontology, shapes, requiredNode(operation, "shape"), defaultLanguage);
            case "removeShape" -> removeShape(shapes, operation);
            case "deprecateEntity" -> deprecateEntity(ontology, operation, defaultLanguage);
            case "renameIri" -> renameIri(ontology, shapes, operation);
            case "copyEntity" -> copyEntity(ontology, shapes, operation);
            case "moveClass" -> moveClass(ontology, operation);
            case "mergeEntity" -> mergeEntity(ontology, shapes, operation, defaultLanguage);
            case "setOntologyImports" -> setOntologyImports(ontology, operation);
            case "importRdfModule" -> importRdfModule(ontology, shapes, operation);
            default -> throw new ChangeSetRejectedException("Unknown operation: " + op);
        }
    }

    public static OntologyImportService.ImportedGraphs parseRdfModuleGraphs(JsonNode operation) {
        String payload = text(operation, "turtle");
        String format = optionalText(operation, "format", "TURTLE");
        if (format == null || format.isBlank()) {
            format = "TURTLE";
        }
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        String normFmt = format.trim().toUpperCase(Locale.ROOT).replace("-", "").replace("_", "");
        if ("JSONLD".equals(normFmt) || "JSON/LD".equals(normFmt)) {
            rejectRemoteJsonLdContexts(bytes);
        }
        Model imported;
        try {
            imported = OntologyImportService.parseAndValidateImportedModel(bytes, format);
        } catch (ChangeSetRejectedException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new ChangeSetRejectedException("Module package contains invalid " + format + ": " + error.getMessage());
        }
        rejectXmlLiteralDoctype(imported);
        require(!imported.isEmpty(), "Module package is empty");
        imported = RdfCanonicalizer.canonicalizeModel(imported);
        OntologyImportService.ImportedGraphs graphs = OntologyImportService.splitImportedGraphs(imported);
        IriSyntax.validateModelShaclPatterns(graphs.shapes());
        return graphs;
    }

    private static void rejectXmlLiteralDoctype(Model model) {
        model.listStatements().forEachRemaining(st -> {
            if (!st.getObject().isLiteral()) return;
            Literal lit = st.getObject().asLiteral();
            if (RDF.dtXMLLiteral.getURI().equals(lit.getDatatypeURI())
                && XML_DOCTYPE_RE.matcher(lit.getLexicalForm()).find()) {
                throw new ChangeSetRejectedException("DOCTYPE declarations are not allowed in rdf:XMLLiteral values");
            }
        });
    }

    private static void rejectRemoteJsonLdContexts(byte[] bytes) {
        try {
            JsonNode document = STRICT_JSON.readTree(bytes);
            if (containsRemoteContext(document)) {
                throw new ChangeSetRejectedException(
                    "Remote JSON-LD @context and @import references (including file://, http(s)://, and relative paths) are disabled; use an inline context"
                );
            }
        } catch (ChangeSetRejectedException error) {
            throw error;
        } catch (Exception error) {
            throw new ChangeSetRejectedException("Module package contains invalid JSON-LD: " + error.getMessage());
        }
    }

    private static boolean containsRemoteContext(JsonNode node) {
        if (node == null) return false;
        if (node.isArray()) {
            for (JsonNode value : node) if (containsRemoteContext(value)) return true;
            return false;
        }
        if (!node.isObject()) return false;
        var fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if ("@context".equals(field.getKey()) && remoteContextValue(field.getValue())) return true;
            if (containsRemoteContext(field.getValue())) return true;
        }
        return false;
    }

    private static boolean remoteContextValue(JsonNode context) {
        if (context == null || context.isNull()) return false;
        if (context.isTextual()) return true;
        if (context.isArray()) {
            for (JsonNode value : context) if (remoteContextValue(value)) return true;
            return false;
        }
        if (!context.isObject()) return false;
        JsonNode imported = context.get("@import");
        if (imported != null && !imported.isNull()) return true;
        var fields = context.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if ("@context".equals(field.getKey()) && remoteContextValue(field.getValue())) return true;
            if (field.getValue().isObject() && containsRemoteContext(field.getValue())) return true;
        }
        return false;
    }

    private static void importRdfModule(Model ontology, Model shapes, JsonNode operation) {
        OntologyImportService.ImportedGraphs graphs = parseRdfModuleGraphs(operation);
        Map<Node, Node> bnodeRemap = new HashMap<>();
        ontology.add(RdfCanonicalizer.standardizeBlankNodesApart(graphs.ontology(), bnodeRemap));
        shapes.add(RdfCanonicalizer.standardizeBlankNodesApart(graphs.shapes(), bnodeRemap));
    }

    private static void setOntologyImports(Model model, JsonNode operation) {
        String ontologyIri = iriText(operation, "ontologyIri");
        Resource ontology = model.createResource(ontologyIri);
        model.add(ontology, RDF.type, OWL2.Ontology);
        model.removeAll(ontology, OWL2.imports, null);
        JsonNode imports = requiredNode(operation, "importIris");
        require(imports.isArray(), "importIris must be an array");
        for (JsonNode value : imports) {
            require(value.isTextual() && !value.asText().isBlank(), "importIris must contain absolute IRIs");
            String importIri = IriSyntax.requireValidAbsoluteIri(value.asText(), "importIris[]");
            require(!ontologyIri.equals(importIri), "An ontology cannot import itself");
            model.add(ontology, OWL2.imports, model.createResource(importIri));
        }
    }

    private static void createEntity(Model model, JsonNode operation) {
        Resource resource = model.createResource(iriText(operation, "iri"));
        require(!model.contains(resource, RDF.type), "Entity already exists: " + resource.getURI());
        Resource type = switch (text(operation, "entityType")) {
            case "Class" -> OWL2.Class;
            case "ObjectProperty" -> OWL2.ObjectProperty;
            case "DatatypeProperty" -> OWL2.DatatypeProperty;
            case "AnnotationProperty" -> OWL2.AnnotationProperty;
            case "NamedIndividual" -> OWL2.NamedIndividual;
            default -> throw new ChangeSetRejectedException("Unsupported entityType");
        };
        model.add(resource, RDF.type, type);
    }

    private static void setAnnotation(Model model, JsonNode operation, String defaultLanguage) {
        Resource subject = model.createResource(iriText(operation, "iri"));
        Property predicate = model.createProperty(iriText(operation, "predicate"));
        String datatype = optionalText(operation, "datatype", null);
        String language = datatype != null ? null : optionalLanguage(operation, "language", defaultLanguage);
        List<Statement> replaced = model.listStatements(subject, predicate, (RDFNode) null).toList().stream()
            .filter(statement -> sameLiteralSlot(statement.getObject(), language, datatype))
            .toList();
        model.remove(replaced);
        model.add(subject, predicate, literal(model, requiredNode(operation, "value"), language, datatype));
        String predUri = predicate.getURI();
        if ((predUri.startsWith(DCTerms.NS)
                || predUri.startsWith("http://purl.org/dc/elements/1.1/")
                || predUri.startsWith("http://www.w3.org/2004/02/skos/core#"))
            && !model.contains(predicate, RDF.type, OWL2.ObjectProperty)
            && !model.contains(predicate, RDF.type, OWL2.DatatypeProperty)) {
            model.add(predicate, RDF.type, OWL2.AnnotationProperty);
        }
    }

    private static void removeAnnotation(Model model, JsonNode operation) {
        Resource subject = model.createResource(iriText(operation, "iri"));
        Property predicate = model.createProperty(iriText(operation, "predicate"));
        String language = optionalLanguage(operation, "language", null);
        List<Statement> removed = model.listStatements(subject, predicate, (RDFNode) null).toList().stream()
            .filter(statement -> language == null || (statement.getObject().isLiteral() && language.equalsIgnoreCase(statement.getObject().asLiteral().getLanguage())))
            .toList();
        require(!removed.isEmpty(), "Annotation not found");
        model.remove(removed);
        RdfCanonicalizer.gcOrphanedObjectBlankNodes(model, removed);
    }

    private static void deprecateEntity(Model model, JsonNode operation, String defaultLanguage) {
        Resource subject = model.createResource(iriText(operation, "iri"));
        require(model.contains(subject, null, (RDFNode) null), "Entity not found: " + subject.getURI());
        model.removeAll(subject, OWL2.deprecated, null);
        model.add(subject, OWL2.deprecated, model.createTypedLiteral(true));
        if (operation.hasNonNull("reason")) {
            String lang = IriSyntax.requireValidLanguageTag(defaultLanguage, "defaultLanguage");
            model.add(subject, RDFS.comment, model.createLiteral(operation.get("reason").asText(), lang));
        }
    }

    private static void renameIri(Model model, Model shapes, JsonNode operation) {
        String oldIri = iriText(operation, "iri");
        String newIri = iriText(operation, "newIri");
        require(!oldIri.equals(newIri), "newIri must differ from iri");
        Resource oldResource = model.createResource(oldIri);
        Resource newResource = model.createResource(newIri);
        require(model.containsResource(oldResource), "Entity not found: " + oldIri);
        require(!model.containsResource(newResource) && !shapes.containsResource(shapes.createResource(newIri)),
            "newIri already exists: " + newIri);
        rewriteResource(model, oldIri, newIri, true);
        rewriteResource(shapes, oldIri, newIri, true);
    }

    private static void copyEntity(Model model, Model shapes, JsonNode operation) {
        String sourceIri = iriText(operation, "iri");
        String targetIri = iriText(operation, "newIri");
        require(!sourceIri.equals(targetIri), "newIri must differ from iri");
        Resource source = model.createResource(sourceIri);
        Resource target = model.createResource(targetIri);
        require(model.containsResource(source), "Entity not found: " + sourceIri);
        require(!model.containsResource(target) && !shapes.containsResource(shapes.createResource(targetIri)),
            "newIri already exists: " + targetIri);
        List<Statement> outgoing = model.listStatements(source, null, (RDFNode) null).toList();
        require(!outgoing.isEmpty(), "Entity has no declaration or outgoing semantics to copy");
        outgoing.forEach(statement -> model.add(target, statement.getPredicate(), statement.getObject()));
    }

    private static void moveClass(Model model, JsonNode operation) {
        Resource classIri = model.createResource(iriText(operation, "iri"));
        Resource newParent = model.createResource(iriText(operation, "newParentIri"));
        requireTypeIfDeclared(model, classIri, "iri", OWL2.Class);
        requireTypeIfDeclared(model, newParent, "newParentIri", OWL2.Class);
        require(model.contains(classIri, RDF.type, OWL2.Class), "Class not found: " + classIri.getURI());
        require(model.contains(newParent, RDF.type, OWL2.Class), "Parent class not found: " + newParent.getURI());
        require(!classIri.equals(newParent), "A class cannot be its own parent");
        List<Statement> removed;
        if (operation.hasNonNull("oldParentIri")) {
            Resource oldParent = model.createResource(iriText(operation, "oldParentIri"));
            removed = model.listStatements(classIri, RDFS.subClassOf, oldParent).toList();
            require(!removed.isEmpty(), "Specified old parent is not assigned to the class");
        } else {
            removed = model.listStatements(classIri, RDFS.subClassOf, (RDFNode) null).toList().stream()
                .filter(statement -> statement.getObject().isURIResource()).toList();
        }
        model.remove(removed);
        require(!reaches(model, newParent, classIri, new HashSet<>()), "newParentIri creates a subclass cycle");
        model.add(classIri, RDFS.subClassOf, newParent);
    }

    private static void mergeEntity(Model model, Model shapes, JsonNode operation, String defaultLanguage) {
        String sourceIri = iriText(operation, "iri");
        String targetIri = iriText(operation, "targetIri");
        require(!sourceIri.equals(targetIri), "targetIri must differ from iri");
        Resource source = model.createResource(sourceIri);
        Resource target = model.createResource(targetIri);
        require(model.containsResource(source), "Entity not found: " + sourceIri);
        require(model.containsResource(target), "Merge target not found: " + targetIri);
        Set<String> sourceTypes = declaredTypes(model, source);
        Set<String> targetTypes = declaredTypes(model, target);
        require(!sourceTypes.isEmpty() && !targetTypes.isEmpty() && sourceTypes.stream().anyMatch(targetTypes::contains),
            "Merge source and target must share a declared entity type");

        List<Statement> affected = model.listStatements().toList().stream().filter(statement ->
            (statement.getSubject().isURIResource() && sourceIri.equals(statement.getSubject().getURI())) ||
            sourceIri.equals(statement.getPredicate().getURI()) ||
            (statement.getObject().isURIResource() && sourceIri.equals(statement.getObject().asResource().getURI()))
        ).toList();
        for (Statement statement : affected) {
            boolean sourceSubject = statement.getSubject().isURIResource() && sourceIri.equals(statement.getSubject().getURI());
            boolean isCoreEntityDeclaration = sourceSubject
                && RDF.type.equals(statement.getPredicate())
                && statement.getObject().isURIResource()
                && ENTITY_DECLARATION_TYPES.contains(statement.getObject().asResource().getURI());
            if (!isCoreEntityDeclaration) {
                model.remove(statement);
            }
            Resource newSubject = sourceSubject ? target : statement.getSubject();
            Property newPredicate = sourceIri.equals(statement.getPredicate().getURI())
                ? model.createProperty(targetIri)
                : statement.getPredicate();
            RDFNode newObject = statement.getObject().isURIResource() && sourceIri.equals(statement.getObject().asResource().getURI())
                ? target
                : statement.getObject();
            // Avoid reflexive cycle axioms when merging equivalent/subclasses into target
            if ((RDFS.subClassOf.equals(newPredicate) || OWL2.equivalentClass.equals(newPredicate)
                || RDFS.subPropertyOf.equals(newPredicate) || OWL2.equivalentProperty.equals(newPredicate)
                || OWL2.disjointWith.equals(newPredicate)) && newSubject.equals(newObject)) {
                continue;
            }
            model.add(newSubject, newPredicate, newObject);
        }
        rewriteResource(shapes, sourceIri, targetIri, true);
        model.removeAll(source, OWL2.deprecated, null);
        model.add(source, OWL2.deprecated, model.createTypedLiteral(true));
        model.add(source, DCTerms.isReplacedBy, target);
        if (operation.hasNonNull("reason")) {
            String lang = IriSyntax.requireValidLanguageTag(defaultLanguage, "defaultLanguage");
            model.add(source, RDFS.comment, model.createLiteral(operation.get("reason").asText(), lang));
        }
    }

    static void rewriteResource(Model model, String oldIri, String newIri, boolean removeOriginal) {
        Resource newResource = model.createResource(newIri);
        List<Statement> affected = model.listStatements().toList().stream().filter(statement ->
            (statement.getSubject().isURIResource() && oldIri.equals(statement.getSubject().getURI())) ||
            oldIri.equals(statement.getPredicate().getURI()) ||
            (statement.getObject().isURIResource() && oldIri.equals(statement.getObject().asResource().getURI()))
        ).toList();
        if (removeOriginal) model.remove(affected);
        affected.forEach(statement -> model.add(
            statement.getSubject().isURIResource() && oldIri.equals(statement.getSubject().getURI()) ? newResource : statement.getSubject(),
            oldIri.equals(statement.getPredicate().getURI()) ? model.createProperty(newIri) : statement.getPredicate(),
            statement.getObject().isURIResource() && oldIri.equals(statement.getObject().asResource().getURI()) ? newResource : statement.getObject()
        ));
    }

    private static Set<String> declaredTypes(Model model, Resource resource) {
        return model.listObjectsOfProperty(resource, RDF.type).toList().stream()
            .filter(RDFNode::isURIResource).map(node -> node.asResource().getURI())
            .filter(ENTITY_DECLARATION_TYPES::contains)
            .collect(java.util.stream.Collectors.toSet());
    }

    private static void addAxiom(Model model, JsonNode axiom, String defaultLanguage) {
        String type = text(axiom, "type");
        switch (type) {
            case "SubClassOf" -> {
                Resource subClass = resource(model, axiom, "subClass");
                Resource superClass = resource(model, axiom, "superClass");
                requireTypeIfDeclared(model, subClass, "axiom.subClass", OWL2.Class);
                requireTypeIfDeclared(model, superClass, "axiom.superClass", OWL2.Class);
                require(!subClass.equals(superClass) && !reaches(model, superClass, subClass, new HashSet<>()), "axiom.superClass creates a subclass cycle");
                model.add(subClass, RDFS.subClassOf, superClass);
            }
            case "EquivalentClasses" -> {
                Resource classIri = resource(model, axiom, "classIri");
                Resource equivalentClass = resource(model, axiom, "equivalentClass");
                requireTypeIfDeclared(model, classIri, "axiom.classIri", OWL2.Class);
                requireTypeIfDeclared(model, equivalentClass, "axiom.equivalentClass", OWL2.Class);
                require(!classIri.equals(equivalentClass), "Equivalent classes must be different entities");
                model.add(classIri, OWL2.equivalentClass, equivalentClass);
            }
            case "DisjointClasses" -> {
                Resource classIri = resource(model, axiom, "classIri");
                Resource disjointClass = resource(model, axiom, "disjointClass");
                requireTypeIfDeclared(model, classIri, "axiom.classIri", OWL2.Class);
                requireTypeIfDeclared(model, disjointClass, "axiom.disjointClass", OWL2.Class);
                require(!classIri.equals(disjointClass), "A class cannot be disjoint with itself");
                model.add(classIri, OWL2.disjointWith, disjointClass);
            }
            case "SubObjectPropertyOf", "SubDataPropertyOf" -> {
                Resource subProperty = resource(model, axiom, "subProperty");
                Resource superProperty = resource(model, axiom, "superProperty");
                Resource expectedType = type.equals("SubObjectPropertyOf") ? OWL2.ObjectProperty : OWL2.DatatypeProperty;
                requireTypeIfDeclared(model, subProperty, "axiom.subProperty", expectedType);
                requireTypeIfDeclared(model, superProperty, "axiom.superProperty", expectedType);
                require(!subProperty.equals(superProperty) && !reachesVia(model, superProperty, subProperty, RDFS.subPropertyOf, new HashSet<>()), "axiom.superProperty creates a subproperty cycle");
                model.add(subProperty, RDFS.subPropertyOf, superProperty);
            }
            case "ObjectPropertyCharacteristic" -> {
                String characteristic = text(axiom, "characteristic");
                require(OBJECT_PROPERTY_CHARACTERISTICS.contains(characteristic), "Unsupported object property characteristic");
                Resource property = resource(model, axiom, "property");
                if (OWL2.FunctionalProperty.getURI().equals(characteristic) && model.contains(property, RDF.type, OWL2.DatatypeProperty)) {
                    requireTypeIfDeclared(model, property, "axiom.property", OWL2.DatatypeProperty);
                } else {
                    requireTypeIfDeclared(model, property, "axiom.property", OWL2.ObjectProperty);
                }
                model.add(property, RDF.type, model.createResource(characteristic));
            }
            case "DatatypePropertyCharacteristic" -> {
                String characteristic = text(axiom, "characteristic");
                require(OWL2.FunctionalProperty.getURI().equals(characteristic), "DatatypeProperty only supports owl:FunctionalProperty");
                Resource property = resource(model, axiom, "property");
                requireTypeIfDeclared(model, property, "axiom.property", OWL2.DatatypeProperty);
                model.add(property, RDF.type, OWL2.FunctionalProperty);
            }
            case "ObjectPropertyDomain", "ObjectPropertyRange", "DatatypePropertyDomain", "DatatypePropertyRange" -> {
                Resource property = resource(model, axiom, "property");
                boolean objectProperty = type.startsWith("Object");
                requireTypeIfDeclared(model, property, "axiom.property", objectProperty ? OWL2.ObjectProperty : OWL2.DatatypeProperty);
                String field = type.endsWith("Domain") ? "domain" : "range";
                Resource value = expression(model, requiredNode(axiom, field));
                if (objectProperty || field.equals("domain")) requireTypeIfDeclared(model, value, "axiom." + field, OWL2.Class);
                model.add(property, field.equals("domain") ? RDFS.domain : RDFS.range, value);
            }
            case "InverseObjectProperties" -> {
                Resource property = resource(model, axiom, "property");
                Resource inverseProperty = resource(model, axiom, "inverseProperty");
                requireTypeIfDeclared(model, property, "axiom.property", OWL2.ObjectProperty);
                requireTypeIfDeclared(model, inverseProperty, "axiom.inverseProperty", OWL2.ObjectProperty);
                model.add(property, OWL2.inverseOf, inverseProperty);
            }
            case "ClassAssertion" -> {
                Resource individual = resource(model, axiom, "individual");
                Resource classIri = resource(model, axiom, "classIri");
                requireTypeIfDeclared(model, individual, "axiom.individual", OWL2.NamedIndividual);
                requireTypeIfDeclared(model, classIri, "axiom.classIri", OWL2.Class);
                model.add(individual, RDF.type, classIri);
            }
            case "ObjectPropertyAssertion" -> {
                Resource subject = resource(model, axiom, "subject");
                Resource property = resource(model, axiom, "property");
                Resource object = resource(model, axiom, "object");
                requireTypeIfDeclared(model, subject, "axiom.subject", OWL2.NamedIndividual);
                requireTypeIfDeclared(model, property, "axiom.property", OWL2.ObjectProperty);
                requireTypeIfDeclared(model, object, "axiom.object", OWL2.NamedIndividual);
                model.add(subject, model.createProperty(property.getURI()), object);
            }
            case "DataPropertyAssertion" -> {
                String datatype = optionalText(axiom, "datatype", null);
                String language = datatype != null ? null : optionalLanguage(axiom, "language", defaultLanguage);
                model.add(
                    typedResource(model, axiom, "subject", OWL2.NamedIndividual),
                    model.createProperty(typedResource(model, axiom, "property", OWL2.DatatypeProperty).getURI()),
                    literal(model, requiredNode(axiom, "value"), language, datatype)
                );
            }
            default -> throw new ChangeSetRejectedException("Unsupported axiom type: " + type);
        }
    }

    static void removeAxiom(Model model, JsonNode axiom, String defaultLanguage) {
        String type = text(axiom, "type");
        Resource subject;
        Property predicate;
        RDFNode object;
        switch (type) {
            case "SubClassOf" -> { subject = resource(model, axiom, "subClass"); predicate = RDFS.subClassOf; object = resource(model, axiom, "superClass"); }
            case "EquivalentClasses" -> { subject = resource(model, axiom, "classIri"); predicate = OWL2.equivalentClass; object = resource(model, axiom, "equivalentClass"); }
            case "DisjointClasses" -> { subject = resource(model, axiom, "classIri"); predicate = OWL2.disjointWith; object = resource(model, axiom, "disjointClass"); }
            case "SubObjectPropertyOf", "SubDataPropertyOf" -> { subject = resource(model, axiom, "subProperty"); predicate = RDFS.subPropertyOf; object = resource(model, axiom, "superProperty"); }
            case "ObjectPropertyCharacteristic" -> {
                String characteristic = text(axiom, "characteristic");
                require(OBJECT_PROPERTY_CHARACTERISTICS.contains(characteristic), "Unsupported object property characteristic");
                subject = resource(model, axiom, "property"); predicate = RDF.type; object = model.createResource(characteristic);
            }
            case "DatatypePropertyCharacteristic" -> {
                String characteristic = text(axiom, "characteristic");
                require(OWL2.FunctionalProperty.getURI().equals(characteristic), "DatatypeProperty only supports owl:FunctionalProperty");
                subject = resource(model, axiom, "property"); predicate = RDF.type; object = OWL2.FunctionalProperty;
            }
            case "ObjectPropertyDomain", "DatatypePropertyDomain" -> { subject = model.createResource(text(axiom, "property")); predicate = RDFS.domain; object = expression(model, requiredNode(axiom, "domain")); }
            case "ObjectPropertyRange", "DatatypePropertyRange" -> { subject = model.createResource(text(axiom, "property")); predicate = RDFS.range; object = expression(model, requiredNode(axiom, "range")); }
            case "InverseObjectProperties" -> { subject = model.createResource(text(axiom, "property")); predicate = OWL2.inverseOf; object = model.createResource(text(axiom, "inverseProperty")); }
            case "ClassAssertion" -> {
                subject = model.createResource(text(axiom, "individual"));
                predicate = RDF.type;
                object = model.createResource(text(axiom, "classIri"));
                if (OWL2.Ontology.equals(object)
                    && model.contains(subject, RDF.type, OWL2.Ontology)
                    && model.listSubjectsWithProperty(RDF.type, OWL2.Ontology).toList().size() <= 1) {
                    throw new ChangeSetRejectedException("Cannot remove the primary owl:Ontology declaration");
                }
            }
            case "ObjectPropertyAssertion" -> { subject = model.createResource(text(axiom, "subject")); predicate = model.createProperty(text(axiom, "property")); object = model.createResource(text(axiom, "object")); }
            case "DataPropertyAssertion" -> {
                String datatype = optionalText(axiom, "datatype", null);
                String language = datatype != null ? null : optionalLanguage(axiom, "language", defaultLanguage);
                subject = model.createResource(text(axiom, "subject")); predicate = model.createProperty(text(axiom, "property"));
                object = literal(model, requiredNode(axiom, "value"), language, datatype);
            }
            default -> throw new ChangeSetRejectedException("Unsupported axiom type: " + type);
        }
        boolean scoped = axiom.hasNonNull("validFrom") || axiom.hasNonNull("validUntil");
        boolean functional = "DataPropertyAssertion".equals(type)
            && ABoxTimelineService.isFunctionalPredicate(model, predicate.getURI());
        List<Statement> matching = model.listStatements(subject, predicate, (RDFNode) null)
            .filterKeep(st -> functional
                ? ABoxTimelineService.nodesValueEqual(st.getObject().asNode(), object.asNode())
                : ABoxTimelineService.sameRdfTermOrCanonicalValue(st.getObject().asNode(), object.asNode()))
            .toList();
        if (matching.isEmpty()) {
            if (scoped && ("ClassAssertion".equals(type)
                || "ObjectPropertyAssertion".equals(type)
                || "DataPropertyAssertion".equals(type))) {
                return;
            }
            throw new ChangeSetRejectedException("Axiom not found: " + type);
        }
        model.remove(matching);
    }

    private static void addShape(Model ontology, Model model, JsonNode shape, String defaultLanguage) {
        String id = iriText(shape, "id");
        Resource nodeShape = model.createResource(id);
        require(!model.contains(nodeShape, RDF.type, SHACLM.NodeShape), "Shape already exists: " + id);
        Resource propertyShape = model.createResource(id + "/property/0");
        String targetClassIri = iriText(shape, "targetClass");
        String pathIri = iriText(shape, "path");
        requireTypeIfDeclared(ontology, ontology.createResource(targetClassIri), "shape.targetClass", OWL2.Class);
        Resource path = ontology.createResource(pathIri);
        requireTypeIfDeclared(ontology, path, "shape.path", OWL2.ObjectProperty, OWL2.DatatypeProperty);
        if (shape.hasNonNull("classIri")) requireTypeIfDeclared(ontology, ontology.createResource(iriText(shape, "classIri")), "shape.classIri", OWL2.Class);
        model.add(nodeShape, RDF.type, SHACLM.NodeShape);
        model.add(nodeShape, SHACLM.targetClass, model.createResource(targetClassIri));
        model.add(nodeShape, SHACLM.property, propertyShape);
        model.add(propertyShape, RDF.type, SHACLM.PropertyShape);
        model.add(propertyShape, SHACLM.path, model.createProperty(pathIri));
        Integer minCount = optionalNonNegativeInteger(shape, "minCount");
        Integer maxCount = optionalNonNegativeInteger(shape, "maxCount");
        Integer minLength = optionalNonNegativeInteger(shape, "minLength");
        Integer maxLength = optionalNonNegativeInteger(shape, "maxLength");
        require(minCount == null || maxCount == null || minCount <= maxCount, "shape.minCount cannot exceed shape.maxCount");
        require(minLength == null || maxLength == null || minLength <= maxLength, "shape.minLength cannot exceed shape.maxLength");
        require(!(shape.hasNonNull("datatype") && shape.hasNonNull("classIri")), "shape.datatype and shape.classIri are mutually exclusive");
        if (minCount != null) model.add(propertyShape, SHACLM.minCount, model.createTypedLiteral(String.valueOf(minCount), org.apache.jena.datatypes.xsd.XSDDatatype.XSDinteger));
        if (maxCount != null) model.add(propertyShape, SHACLM.maxCount, model.createTypedLiteral(String.valueOf(maxCount), org.apache.jena.datatypes.xsd.XSDDatatype.XSDinteger));
        if (minLength != null) model.add(propertyShape, SH_MIN_LENGTH, model.createTypedLiteral(String.valueOf(minLength), org.apache.jena.datatypes.xsd.XSDDatatype.XSDinteger));
        if (maxLength != null) model.add(propertyShape, SH_MAX_LENGTH, model.createTypedLiteral(String.valueOf(maxLength), org.apache.jena.datatypes.xsd.XSDDatatype.XSDinteger));
        if (shape.hasNonNull("datatype")) model.add(propertyShape, SH_DATATYPE, model.createResource(iriText(shape, "datatype")));
        if (shape.hasNonNull("classIri")) model.add(propertyShape, SH_CLASS, model.createResource(iriText(shape, "classIri")));
        if (shape.hasNonNull("nodeKind")) {
            String nodeKind = text(shape, "nodeKind");
            require(SHACL_NODE_KINDS.contains(nodeKind), "Unsupported SHACL nodeKind");
            model.add(propertyShape, SH_NODE_KIND, model.createResource(nodeKind));
        }
        if (shape.hasNonNull("pattern")) {
            String regex = IriSyntax.requireSafeRegexPattern(text(shape, "pattern"), "shape.pattern");
            model.add(propertyShape, SH_PATTERN, regex);
        }
        if (shape.hasNonNull("severity")) {
            String severity = text(shape, "severity");
            require(SHACL_SEVERITIES.contains(severity), "Unsupported SHACL severity");
            model.add(propertyShape, SH_SEVERITY, model.createResource(severity));
        }
        if (shape.hasNonNull("message")) {
            String msgLang = optionalLanguage(shape, "language", defaultLanguage);
            model.add(propertyShape, SHACLM.message, model.createLiteral(shape.get("message").asText(), msgLang));
        }
    }

    private static void requireTypeIfDeclared(Model model, Resource resource, String field, Resource... expectedTypes) {
        List<Resource> entityTypes = List.of(
            OWL2.Class, OWL2.ObjectProperty, OWL2.DatatypeProperty,
            OWL2.AnnotationProperty, OWL2.NamedIndividual
        );
        boolean declared = entityTypes.stream().anyMatch(type -> model.contains(resource, RDF.type, type));
        boolean compatible = !declared || List.of(expectedTypes).stream().anyMatch(type -> model.contains(resource, RDF.type, type));
        require(compatible, field + " has an incompatible declared entity type");
    }

    private static Resource typedResource(Model model, JsonNode node, String field, Resource... expectedTypes) {
        Resource resource = resource(model, node, field);
        requireTypeIfDeclared(model, resource, "axiom." + field, expectedTypes);
        return resource;
    }

    private static Integer optionalNonNegativeInteger(JsonNode node, String field) {
        if (!node.has(field) || node.get(field).isNull()) return null;
        require(node.get(field).canConvertToInt() && node.get(field).asInt() >= 0, "shape." + field + " must be a non-negative integer");
        return node.get(field).asInt();
    }

    private static void removeShape(Model model, JsonNode operation) {
        String id = operation.hasNonNull("targetId") ? text(operation, "targetId") : text(requiredNode(operation, "shape"), "id");
        Resource nodeShape = model.createResource(id);
        require(model.contains(nodeShape, RDF.type, SHACLM.NodeShape), "Shape not found: " + id);

        Deque<Resource> gcQueue = new ArrayDeque<>();
        model.listStatements(nodeShape, null, (RDFNode) null).forEachRemaining(st -> {
            if (st.getObject().isAnon() || SHACLM.property.equals(st.getPredicate())) {
                if (st.getObject().isResource()) gcQueue.addLast(st.getObject().asResource());
            }
        });
        model.removeAll(nodeShape, null, null);
        model.removeAll(null, null, nodeShape);

        Set<Resource> inspected = new HashSet<>();
        while (!gcQueue.isEmpty()) {
            Resource candidate = gcQueue.removeFirst();
            if (RDF.nil.equals(candidate) || !inspected.add(candidate)) continue;
            // Only garbage-collect shared property shapes or blank nodes when zero incoming edges remain
            if (model.contains(null, null, candidate)) continue;
            model.listStatements(candidate, null, (RDFNode) null).forEachRemaining(st -> {
                if (st.getObject().isAnon()) gcQueue.addLast(st.getObject().asResource());
            });
            model.removeAll(candidate, null, null);
        }
    }

    private static Resource resource(Model model, JsonNode node, String field) {
        return expression(model, requiredNode(node, field));
    }

    private static Resource expression(Model model, JsonNode node) {
        if (node.isTextual()) return model.createResource(IriSyntax.requireValidAbsoluteIri(node.asText(), "iri"));
        return model.createResource(iriText(node, "iri"));
    }

    static String iriText(JsonNode node, String field) {
        return IriSyntax.requireValidAbsoluteIri(text(node, field), field);
    }

    static Literal literal(Model model, JsonNode value, String language, String datatype) {
        if (datatype != null) {
            String validDatatype = IriSyntax.requireValidAbsoluteIri(datatype, "datatype");
            if (org.apache.jena.vocabulary.XSD.dateTimeStamp.getURI().equals(validDatatype)
                && !io.ontogate.ontology.validation.OwlDatatypeSemantics.isValidDateTimeStampLexical(value.asText())) {
                throw new ChangeSetRejectedException(
                    "Ill-typed xsd:dateTimeStamp literal (explicit timezone required): " + value.asText()
                );
            }
            return RdfCanonicalizer.canonicalizeLiteral(
                model,
                model.createTypedLiteral(value.asText(), TypeMapper.getInstance().getSafeTypeByName(validDatatype))
            );
        }
        if (language != null && value.isTextual()) return model.createLiteral(value.asText(), language);
        if (value.isBoolean()) return model.createTypedLiteral(value.asBoolean());
        if (value.isInt() || value.isLong()) return model.createTypedLiteral(value.asLong());
        if (value.isNumber()) return model.createTypedLiteral(value.asDouble());
        return model.createLiteral(value.asText());
    }

    private static boolean sameLiteralSlot(RDFNode node, String language, String datatype) {
        if (!node.isLiteral()) return false;
        Literal literal = node.asLiteral();
        if (datatype != null) return datatype.equals(literal.getDatatypeURI());
        if (language != null) return language.equalsIgnoreCase(literal.getLanguage());
        return literal.getLanguage().isBlank();
    }

    private static boolean reaches(Model model, Resource current, Resource target, Set<Resource> visited) {
        return reachesVia(model, current, target, RDFS.subClassOf, visited);
    }

    private static boolean reachesVia(Model model, Resource current, Resource target, Property predicate, Set<Resource> visited) {
        if (!visited.add(current)) return false;
        if (current.equals(target)) return true;
        return model.listObjectsOfProperty(current, predicate).toList().stream()
            .filter(RDFNode::isResource)
            .map(RDFNode::asResource)
            .anyMatch(parent -> reachesVia(model, parent, target, predicate, visited));
    }

    static JsonNode requiredNode(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) throw new ChangeSetRejectedException("Missing field: " + field);
        return value;
    }

    static String text(JsonNode node, String field) {
        JsonNode value = requiredNode(node, field);
        if (!value.isTextual() || value.asText().isBlank()) throw new ChangeSetRejectedException("Field must be a non-empty string: " + field);
        return value.asText();
    }

    static String optionalText(JsonNode node, String field, String fallback) {
        return node.hasNonNull(field) ? node.get(field).asText() : fallback;
    }

    static String optionalLanguage(JsonNode node, String field, String fallback) {
        if (node.has(field)) {
            JsonNode raw = node.get(field);
            if (raw == null || raw.isNull() || (raw.isTextual() && raw.asText().isBlank())) return null;
            return IriSyntax.requireValidLanguageTag(raw.asText(), field);
        }
        return fallback == null || fallback.isBlank()
            ? null
            : IriSyntax.requireValidLanguageTag(fallback, field);
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new ChangeSetRejectedException(message);
    }
}
