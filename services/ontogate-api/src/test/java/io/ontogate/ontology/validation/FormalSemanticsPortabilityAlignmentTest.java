// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.junit.jupiter.api.Test;

import io.ontogate.ontology.analytics.GraphAnalyticsService;
import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.project.OntologyGraphService;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;

class FormalSemanticsPortabilityAlignmentTest {
    private static final String EX = "https://example.org/align#";

    private final ValidationService validationService = new ValidationService();
    private final OntologyGraphService graphService = new OntologyGraphService();

    private static Model turtle(String ttl) {
        Model m = ModelFactory.createDefaultModel();
        RDFDataMgr.read(m, new StringReader(ttl), null, Lang.TURTLE);
        return m;
    }

    private static ProjectState projectState(Model ontology, Model shapes) {
        return new ProjectState(
            "urn:project:align",
            "Alignment Test",
            EX,
            "en",
            ontology,
            shapes,
            "sha256:" + "0".repeat(64),
            Instant.parse("2026-01-01T00:00:00Z")
        );
    }

    @Test
    void materializesOwl2RlScmClsOpDpAndSubPropertyEntailmentsInShaclGraphOnly() {
        Model ont = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <https://example.org/align#> .

            ex:A a owl:Class .
            ex:B a rdfs:Class .
            ex:C a owl:Class ; rdfs:subClassOf ex:A .
            ex:D a owl:Class ; owl:equivalentClass ex:A .
            ex:p1 a owl:ObjectProperty ; rdfs:subPropertyOf ex:p2 .
            ex:p2 a owl:ObjectProperty ; rdfs:subPropertyOf ex:p3 .
            ex:p3 a owl:ObjectProperty .
            ex:p4 a owl:ObjectProperty ; owl:equivalentProperty ex:p2 .
            ex:d1 a owl:DatatypeProperty ; rdfs:subPropertyOf ex:d2 .
            ex:d2 a owl:DatatypeProperty .
            """);

        Model shaclClosed = ValidationService.materializeShaclEntailments(ont);
        Resource a = shaclClosed.createResource(EX + "A");
        Resource b = shaclClosed.createResource(EX + "B");
        Resource c = shaclClosed.createResource(EX + "C");
        Resource d = shaclClosed.createResource(EX + "D");
        Property p1 = shaclClosed.createProperty(EX + "p1");
        Property p2 = shaclClosed.createProperty(EX + "p2");
        Property p3 = shaclClosed.createProperty(EX + "p3");
        Property p4 = shaclClosed.createProperty(EX + "p4");
        Property d1 = shaclClosed.createProperty(EX + "d1");
        Property d2 = shaclClosed.createProperty(EX + "d2");

        // scm-cls
        assertThat(shaclClosed.contains(a, RDFS.subClassOf, a)).isTrue();
        assertThat(shaclClosed.contains(a, OWL2.equivalentClass, a)).isTrue();
        assertThat(shaclClosed.contains(a, RDFS.subClassOf, OWL2.Thing)).isTrue();
        assertThat(shaclClosed.contains(b, RDFS.subClassOf, b)).isTrue();
        assertThat(shaclClosed.contains(b, OWL2.equivalentClass, b)).isTrue();
        assertThat(shaclClosed.contains(a, OWL2.equivalentClass, d)).isTrue();
        assertThat(shaclClosed.contains(d, OWL2.equivalentClass, a)).isTrue();
        assertThat(shaclClosed.contains(c, RDFS.subClassOf, d)).isTrue();

        // scm-op, scm-dp, scm-spo, scm-eqp1, scm-eqp2
        assertThat(shaclClosed.contains(p1, RDFS.subPropertyOf, p1)).isTrue();
        assertThat(shaclClosed.contains(p1, OWL2.equivalentProperty, p1)).isTrue();
        assertThat(shaclClosed.contains(p1, RDFS.subPropertyOf, p3)).isTrue();
        assertThat(shaclClosed.contains(p1, RDFS.subPropertyOf, p4)).isTrue();
        assertThat(shaclClosed.contains(p2, OWL2.equivalentProperty, p4)).isTrue();
        assertThat(shaclClosed.contains(p4, OWL2.equivalentProperty, p2)).isTrue();
        assertThat(shaclClosed.contains(p4, RDFS.subPropertyOf, p3)).isTrue();
        assertThat(shaclClosed.contains(d1, RDFS.subPropertyOf, d1)).isTrue();
        assertThat(shaclClosed.contains(d1, OWL2.equivalentProperty, d1)).isTrue();
        assertThat(shaclClosed.contains(d2, RDFS.subPropertyOf, d2)).isTrue();
        assertThat(shaclClosed.contains(d2, OWL2.equivalentProperty, d2)).isTrue();

        // Non-SHACL entailment closure omits trivial reflexive scm-cls / scm-op / scm-dp triples
        Model nonShacl = ValidationService.materializeEntailmentsWithoutTrivialSameAs(ont);
        assertThat(nonShacl.contains(nonShacl.createResource(EX + "A"), OWL2.equivalentClass, nonShacl.createResource(EX + "A"))).isFalse();
        assertThat(nonShacl.contains(nonShacl.createProperty(EX + "p1"), OWL2.equivalentProperty, nonShacl.createProperty(EX + "p1"))).isFalse();

        // SHACL shape querying entailed reflexive owl:equivalentProperty and transitive rdfs:subPropertyOf conforms
        Model shapes = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix ex: <https://example.org/align#> .

            ex:PropShape a sh:NodeShape ;
              sh:targetNode ex:p1 ;
              sh:property [ sh:path rdfs:subPropertyOf ; sh:hasValue ex:p3 ] ;
              sh:property [ sh:path owl:equivalentProperty ; sh:hasValue ex:p1 ] .
            """);
        ValidationService.ValidationResult result = validationService.validate(projectState(ont, shapes));
        assertThat(result.shaclConforms()).isTrue();
        assertThat(result.owlConsistent()).isTrue();
        assertThat(result.owlCoherent()).isTrue();
    }

    @Test
    void validatesShaclRdfListAndPathSyntaxBeforeShapesParse() {
        Model ont = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <https://example.org/align#> .
            ex:Item a owl:Class .
            ex:i1 a owl:NamedIndividual, ex:Item .
            """);

        List<String> invalidShapes = List.of(
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path [ sh:alternativePath ( ex:p ) ] ; sh:minCount 1 ] .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ( ex:p ) ; sh:minCount 1 ] .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path () ; sh:minCount 1 ] .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path [ sh:zeroOrMorePath [ sh:alternativePath ( ex:p ) ] ] ; sh:minCount 1 ] .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path _:cyc ; sh:minCount 1 ] . _:cyc sh:inversePath _:cyc .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:or () .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:and () .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:xone () .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ex:p ; sh:in _:c ] . _:c rdf:first 1 ; rdf:rest _:c .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ex:p ; sh:languageIn \"en\" ] .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ex:p ; sh:languageIn ( 123 ) ] .",
            "@prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <https://example.org/align#> .\n"
                + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:closed true ; sh:ignoredProperties ex:p ."
        );

        for (String ttl : invalidShapes) {
            Model badShapes = turtle(ttl);
            assertThat(ValidationService.validateShaclShapeSyntax(badShapes))
                .as("Expected SHACL syntax violation for: %s", ttl)
                .isNotEmpty()
                .allMatch(issue -> "SHACL".equals(issue.layer()) && ValidationService.isShaclViolation(issue));
            ValidationService.ValidationResult res = validationService.validate(projectState(ont, badShapes));
            assertThat(res.shaclConforms()).as("Expected shaclConforms=false for: %s", ttl).isFalse();
            assertThat(res.shaclViolationCount()).isGreaterThan(0);
        }

        Model validShapes = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .

            ex:ValidShape a sh:NodeShape ;
              sh:targetClass ex:Item ;
              sh:closed true ;
              sh:ignoredProperties ( rdf:type owl:sameAs ) ;
              sh:or ( [ sh:class ex:Item ] ) ;
              sh:property [ sh:path ( ex:a ex:b ) ; sh:in ( "x" "y" ) ] ;
              sh:property [ sh:path [ sh:alternativePath ( ex:a [ sh:inversePath ex:b ] ) ] ; sh:languageIn ( "en" ) ] .
            """);
        assertThat(ValidationService.validateShaclShapeSyntax(validShapes)).isEmpty();
    }

    @Test
    void rejectsMalformedBcp47LanguageTagsAcrossRdfXmlTurtleNTriplesAndJsonLd() {
        String rdfXmlBad = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                     xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
                     xmlns:owl="http://www.w3.org/2002/07/owl#">
              <owl:Class rdf:about="https://example.org/align#Thing">
                <rdfs:label xml:lang="en_US">Bad Lang</rdfs:label>
              </owl:Class>
            </rdf:RDF>
            """;
        assertThatThrownBy(() -> OntologyImportService.parseAndValidateImportedModel(
            rdfXmlBad.getBytes(StandardCharsets.UTF_8), "RDFXML"
        )).isInstanceOf(ChangeSetRejectedException.class);

        String ttlBad = "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n<https://example.org/align#A> rdfs:label \"Hi\"@en_US .\n";
        assertThatThrownBy(() -> OntologyImportService.parseAndValidateImportedModel(
            ttlBad.getBytes(StandardCharsets.UTF_8), "TURTLE"
        )).isInstanceOf(ChangeSetRejectedException.class);

        String ntBad = "<https://example.org/align#A> <http://www.w3.org/2000/01/rdf-schema#label> \"Hi\"@en_US .\n";
        assertThatThrownBy(() -> OntologyImportService.parseAndValidateImportedModel(
            ntBad.getBytes(StandardCharsets.UTF_8), "NTRIPLES"
        )).isInstanceOf(ChangeSetRejectedException.class);

        String jsonLdValueObjBad = """
            {
              "@id": "https://example.org/align#A",
              "http://www.w3.org/2000/01/rdf-schema#label": { "@value": "Hi", "@language": "en_US" }
            }
            """;
        assertThatThrownBy(() -> OntologyImportService.parseAndValidateImportedModel(
            jsonLdValueObjBad.getBytes(StandardCharsets.UTF_8), "JSONLD"
        )).isInstanceOf(ChangeSetRejectedException.class);

        String jsonLdContextDefaultBad = """
            {
              "@context": { "@language": "en_US" },
              "@id": "https://example.org/align#A",
              "http://www.w3.org/2000/01/rdf-schema#label": "Hi"
            }
            """;
        assertThatThrownBy(() -> OntologyImportService.parseAndValidateImportedModel(
            jsonLdContextDefaultBad.getBytes(StandardCharsets.UTF_8), "JSONLD"
        )).isInstanceOf(ChangeSetRejectedException.class);

        String jsonLdLangMapBad = """
            {
              "@context": {
                "label": { "@id": "http://www.w3.org/2000/01/rdf-schema#label", "@container": "@language" }
              },
              "@id": "https://example.org/align#A",
              "label": { "en": "Good", "en_US": "Bad", "@none": "Neutral" }
            }
            """;
        assertThatThrownBy(() -> OntologyImportService.parseAndValidateImportedModel(
            jsonLdLangMapBad.getBytes(StandardCharsets.UTF_8), "JSONLD"
        )).isInstanceOf(ChangeSetRejectedException.class);

        String jsonLdValid = """
            {
              "@context": {
                "@language": null,
                "label": { "@id": "http://www.w3.org/2000/01/rdf-schema#label", "@container": "@language" }
              },
              "@id": "https://example.org/align#A",
              "label": { "en-US": "Good", "@none": "Neutral" }
            }
            """;
        Model parsed = OntologyImportService.parseAndValidateImportedModel(
            jsonLdValid.getBytes(StandardCharsets.UTF_8), "JSONLD"
        );
        assertThat(parsed.size()).isEqualTo(2);
    }

    @Test
    void normalizesRdfPlainLiteralInDatatypeRangeAndValueSpaceEquality() {
        Model m = ModelFactory.createDefaultModel();
        var plainDt = TypeMapper.getInstance().getSafeTypeByName(OwlDatatypeSemantics.RDF_PLAIN_LITERAL);
        Literal plainNoLang = m.createTypedLiteral("hello@", plainDt);
        Literal plainWithLang = m.createTypedLiteral("hello@en-us", plainDt);
        Literal plainInvalidNcName = m.createTypedLiteral("123bad@", plainDt);
        Literal plainMissingAt = m.createTypedLiteral("missingAt", plainDt);
        Literal xsdStr = m.createTypedLiteral("hello", XSD.xstring.getURI());
        Literal xsdToken = m.createTypedLiteral("hello", XSD.token.getURI());
        Literal langStrUpper = m.createLiteral("hello", "en-US");
        Literal langStrLower = m.createLiteral("hello", "en-us");

        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainNoLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, XSD.xstring.getURI())).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainNoLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, XSD.NCName.getURI())).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainNoLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, OwlDatatypeSemantics.RDF_PLAIN_LITERAL)).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainNoLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, RDFS.Literal.getURI())).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainNoLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, RDF.dtLangString.getURI())).isFalse();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainInvalidNcName, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, XSD.NCName.getURI())).isFalse();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainInvalidNcName, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, XSD.xstring.getURI())).isTrue();

        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainWithLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, RDF.dtLangString.getURI())).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainWithLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, OwlDatatypeSemantics.RDF_PLAIN_LITERAL)).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainWithLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, RDFS.Literal.getURI())).isTrue();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainWithLang, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, XSD.xstring.getURI())).isFalse();
        assertThat(OwlDatatypeSemantics.isLiteralInDatatypeRange(plainMissingAt, OwlDatatypeSemantics.RDF_PLAIN_LITERAL, OwlDatatypeSemantics.RDF_PLAIN_LITERAL)).isFalse();

        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(plainNoLang.asNode(), xsdStr.asNode())).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(plainNoLang.asNode(), xsdToken.asNode())).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(plainWithLang.asNode(), langStrUpper.asNode())).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(plainWithLang.asNode(), langStrLower.asNode())).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(plainNoLang.asNode(), langStrLower.asNode())).isFalse();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(plainWithLang.asNode(), xsdStr.asNode())).isFalse();

        Model ontValid = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .

            ex:strProp a owl:DatatypeProperty ; rdfs:range xsd:string .
            ex:langProp a owl:DatatypeProperty ; rdfs:range rdf:langString .
            ex:a a owl:NamedIndividual ;
              ex:strProp "hello@"^^rdf:PlainLiteral ;
              ex:langProp "hello@en-us"^^rdf:PlainLiteral .
            """);
        assertThat(validationService.validate(projectState(ontValid, ModelFactory.createDefaultModel())).owlConsistent()).isTrue();

        Model ontKeyClash = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .

            ex:Code a owl:DatatypeProperty .
            ex:Keyed a owl:Class ; owl:hasKey ( ex:Code ) .
            ex:x a owl:NamedIndividual, ex:Keyed ; ex:Code "k1@"^^rdf:PlainLiteral ; owl:differentFrom ex:y .
            ex:y a owl:NamedIndividual, ex:Keyed ; ex:Code "k1"^^xsd:string .
            """);
        assertThat(validationService.validate(projectState(ontKeyClash, ModelFactory.createDefaultModel())).owlConsistent()).isFalse();
    }

    @Test
    void preservesXsdDateTimeStampInCanonicalizerAndBlocksIllTypedDateTimeStamp() {
        var dtsType = TypeMapper.getInstance().getSafeTypeByName(XSD.dateTimeStamp.getURI());
        Node illTyped = NodeFactory.createLiteralDT("2025-01-01T00:00:00", dtsType);
        Node canonIll = RdfCanonicalizer.canonicalizeNode(illTyped);
        assertThat(canonIll.getLiteralDatatypeURI()).isEqualTo(XSD.dateTimeStamp.getURI());
        assertThat(canonIll.getLiteralLexicalForm()).isEqualTo("2025-01-01T00:00:00");

        Node validOffset = NodeFactory.createLiteralDT("2025-01-01T02:00:00+02:00", dtsType);
        Node canonValid = RdfCanonicalizer.canonicalizeNode(validOffset);
        assertThat(canonValid.getLiteralDatatypeURI()).isEqualTo(XSD.dateTimeStamp.getURI());
        assertThat(canonValid.getLiteralLexicalForm()).isEqualTo("2025-01-01T00:00:00Z");

        Model ont = RdfCanonicalizer.canonicalizeModel(turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:at a owl:DatatypeProperty .
            ex:e1 a owl:NamedIndividual ; ex:at "2025-01-01T00:00:00"^^xsd:dateTimeStamp .
            """));
        ValidationService.ValidationResult res = validationService.validate(projectState(ont, ModelFactory.createDefaultModel()));
        assertThat(res.owlConsistent()).isFalse();
    }

    @Test
    void detectsUnsatisfiableDataIntersectionDataOneOfAndSingleFacetBaseBounds() {
        Model dataIntersectionUnsat = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:ImpossibleInter a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:p ;
                owl:someValuesFrom [
                  a rdfs:Datatype ;
                  owl:intersectionOf ( xsd:integer xsd:string )
                ]
              ] .
            """);
        assertThat(validationService.validate(projectState(dataIntersectionUnsat, ModelFactory.createDefaultModel())).owlCoherent()).isFalse();

        Model emptyOneOfUnsat = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:EmptyEnumClass a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:p ;
                owl:someValuesFrom [ a rdfs:Datatype ; owl:oneOf () ]
              ] .
            """);
        assertThat(validationService.validate(projectState(emptyOneOfUnsat, ModelFactory.createDefaultModel())).owlCoherent()).isFalse();

        Model disjointEnumInterUnsat = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:NoPositiveEnum a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:p ;
                owl:someValuesFrom [
                  a rdfs:Datatype ;
                  owl:intersectionOf (
                    xsd:positiveInteger
                    [ a rdfs:Datatype ; owl:oneOf ( "-1"^^xsd:integer "0"^^xsd:integer ) ]
                  )
                ]
              ] .
            """);
        assertThat(validationService.validate(projectState(disjointEnumInterUnsat, ModelFactory.createDefaultModel())).owlCoherent()).isFalse();

        Model oneOfRangeOk = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:level a owl:DatatypeProperty ;
              rdfs:range [ a rdfs:Datatype ; owl:oneOf ( "1"^^xsd:integer "2"^^xsd:integer ) ] .
            ex:i1 a owl:NamedIndividual ; ex:level "1"^^xsd:nonNegativeInteger .
            """);
        assertThat(validationService.validate(projectState(oneOfRangeOk, ModelFactory.createDefaultModel())).owlConsistent()).isTrue();

        Model oneOfRangeBad = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:level a owl:DatatypeProperty ;
              rdfs:range [ a rdfs:Datatype ; owl:oneOf ( "1"^^xsd:integer "2"^^xsd:integer ) ] .
            ex:i1 a owl:NamedIndividual ; ex:level "3"^^xsd:integer .
            """);
        assertThat(validationService.validate(projectState(oneOfRangeBad, ModelFactory.createDefaultModel())).owlConsistent()).isFalse();

        List<String> unsatSingleFacetAndDiscrete = List.of(
            """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:BadPos a owl:Class ;
              rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ;
                owl:someValuesFrom [ a rdfs:Datatype ; owl:onDatatype xsd:positiveInteger ;
                  owl:withRestrictions ( [ xsd:maxInclusive 0 ] ) ] ] .
            """,
            """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:BadByte a owl:Class ;
              rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ;
                owl:someValuesFrom [ a rdfs:Datatype ; owl:onDatatype xsd:byte ;
                  owl:withRestrictions ( [ xsd:minInclusive 200 ] ) ] ] .
            """,
            """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:DiscreteGap a owl:Class ;
              rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ;
                owl:someValuesFrom [ a rdfs:Datatype ; owl:onDatatype xsd:integer ;
                  owl:withRestrictions ( [ xsd:minExclusive 5 ] [ xsd:maxExclusive 6 ] ) ] ] .
            """
        );
        for (String ttl : unsatSingleFacetAndDiscrete) {
            assertThat(validationService.validate(projectState(turtle(ttl), ModelFactory.createDefaultModel())).owlCoherent())
                .as("Expected incoherent for: %s", ttl)
                .isFalse();
        }

        Model satSingleFacet = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .
            ex:p a owl:DatatypeProperty .
            ex:ExactOne a owl:Class ;
              rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ;
                owl:someValuesFrom [ a rdfs:Datatype ; owl:onDatatype xsd:positiveInteger ;
                  owl:withRestrictions ( [ xsd:maxInclusive 1 ] ) ] ] .
            """);
        assertThat(validationService.validate(projectState(satSingleFacet, ModelFactory.createDefaultModel())).owlCoherent()).isTrue();
    }

    @Test
    void entityDetailReturnsAllMultiPropertyAndImplicitClassShaclConstraints() {
        Model ont = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <https://example.org/align#> .
            ex:Person a owl:Class .
            """);
        Model shapes = turtle("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/align#> .

            ex:Person a sh:NodeShape ;
              sh:property [ sh:path ex:email ; sh:datatype xsd:string ; sh:minCount 1 ] .

            ex:PersonShape a sh:NodeShape ;
              sh:targetClass ex:Person ;
              sh:property [ sh:path ex:name ; sh:datatype xsd:string ; sh:minCount 1 ] ;
              sh:property [ sh:path ex:age ; sh:datatype xsd:integer ; sh:maxCount 1 ] .
            """);

        OntologyGraphService.EntityDetail detail = graphService.entity(projectState(ont, shapes), EX + "Person");
        assertThat(detail.shapes()).hasSize(3);
        assertThat(detail.shapes()).extracting(OntologyGraphService.ShapeSummary::path)
            .containsExactly(EX + "email", EX + "age", EX + "name");
    }

    @Test
    void graphAnalyticsSuppressesUnionAndDeepNestedComplementDisjointnessAndProjectsInverseAndSchemaSubProps() {
        Model unionDisjointOnt = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <https://example.org/align#> .

            ex:Hub a owl:Class .
            ex:C a owl:Class ; rdfs:subClassOf ex:Hub ;
              owl:disjointWith [ owl:unionOf ( ex:D1 ex:D2 ) ] .
            ex:D1 a owl:Class ; rdfs:subClassOf ex:Hub .
            ex:D2 a owl:Class ; rdfs:subClassOf ex:Hub .
            """);
        GraphAnalyticsService.AnalyticsView unionView = GraphAnalyticsService.computeAnalytics(unionDisjointOnt, "en");
        assertThat(unionView.linkSuggestions())
            .extracting(s -> s.fromIri() + "|" + s.toIri())
            .containsExactly(EX + "D1|" + EX + "D2");

        Model deepComplementOnt = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <https://example.org/align#> .

            ex:Hub a owl:Class .
            ex:Wrap1 a owl:Class .
            ex:Wrap2 a owl:Class .
            ex:DeepD a owl:Class ; rdfs:subClassOf ex:Hub .
            ex:DeepC a owl:Class ;
              rdfs:subClassOf ex:Hub ;
              rdfs:subClassOf [
                owl:intersectionOf (
                  ex:Hub
                  [ owl:intersectionOf (
                      ex:Wrap1
                      [ owl:intersectionOf (
                          ex:Wrap2
                          [ owl:complementOf [ owl:unionOf ( ex:DeepD ) ] ]
                        ) ]
                    ) ]
                )
              ] .
            """);
        GraphAnalyticsService.AnalyticsView deepView = GraphAnalyticsService.computeAnalytics(deepComplementOnt, "en");
        assertThat(deepView.linkSuggestions())
            .extracting(s -> s.fromIri() + "|" + s.toIri())
            .doesNotContain(EX + "DeepC|" + EX + "DeepD");

        Model projectionOnt = turtle("""
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix schema: <https://schema.org/> .
            @prefix ex: <https://example.org/align#> .

            ex:Alpha a owl:Class .
            ex:Beta a owl:Class .
            ex:Org a owl:Class .
            ex:Person a owl:Class .

            ex:p a owl:ObjectProperty ; rdfs:domain ex:Alpha .
            ex:q a owl:ObjectProperty ; owl:inverseOf ex:p ; rdfs:domain ex:Beta .

            ex:parentRel schema:domainIncludes ex:Org .
            ex:childRel rdfs:subPropertyOf ex:parentRel ; schema:rangeIncludes ex:Person .
            """);
        GraphAnalyticsService.AnalyticsView projView = GraphAnalyticsService.computeAnalytics(projectionOnt, "en");
        assertThat(projView.nodeCount()).isEqualTo(4);
        assertThat(projView.edgeCount()).isEqualTo(2);
        assertThat(projView.communities()).hasSize(2);
        assertThat(projView.communities().get(0).size()).isEqualTo(2);
        assertThat(projView.communities().get(1).size()).isEqualTo(2);
    }
}
