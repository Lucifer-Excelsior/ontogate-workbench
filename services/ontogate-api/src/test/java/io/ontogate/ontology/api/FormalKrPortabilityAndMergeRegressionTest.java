// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.validation.ValidationService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/formal-kr-portability-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/formal-kr-portability-${random.uuid}",
    "ontology.platform.default-governance-tier=PRACTICE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FormalKrPortabilityAndMergeRegressionTest {
    private static final String OWNER = "urn:user:formal-kr-owner";
    private static final String PEER = "urn:user:formal-kr-peer";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ValidationService validation;

    @Test
    void verifiesComplexDatatypeSatisfiabilityBuiltinTopBottomPropertiesAndMalformedOwlSyntax() {
        String ns = "https://example.org/formal-kr#";
        String prefixes = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            """.formatted(ns);

        // Case 1: intersectionOf(xsd:integer, unionOf(xsd:string, xsd:boolean)) -> INCOHERENT
        var case1 = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf ( xsd:integer [ a rdfs:Datatype ; owl:unionOf ( xsd:string xsd:boolean ) ] )
            ] ] .
            """, null);
        assertThat(case1.owlCoherent()).isFalse();
        assertThat(case1.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Case 2: dual rdfs:range (xsd:integer and unionOf(xsd:string, xsd:boolean)) with DataSomeValuesFrom -> INCOHERENT
        var case2 = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty ; rdfs:range xsd:integer ; rdfs:range [ a rdfs:Datatype ; owl:unionOf ( xsd:string xsd:boolean ) ] .
            :Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom rdfs:Literal ] .
            """, null);
        assertThat(case2.owlCoherent()).isFalse();
        assertThat(case2.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Case 3: xsd:integer ∩ ¬(xsd:integer ∪ xsd:string) -> INCOHERENT
        var case3 = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf (
                    xsd:integer
                    [ a rdfs:Datatype ; owl:datatypeComplementOf [ a rdfs:Datatype ; owl:unionOf ( xsd:integer xsd:string ) ] ]
                )
            ] ] .
            """, null);
        assertThat(case3.owlCoherent()).isFalse();
        assertThat(case3.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Case 4: xsd:boolean ∩ ¬{true, false} -> INCOHERENT
        var case4 = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf (
                    xsd:boolean
                    [ a rdfs:Datatype ; owl:datatypeComplementOf [ a rdfs:Datatype ; owl:oneOf ( true false ) ] ]
                )
            ] ] .
            """, null);
        assertThat(case4.owlCoherent()).isFalse();
        assertThat(case4.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Case 5: xsd:integer[>=5,<=10] ∩ ¬xsd:integer[>=0,<=20] -> INCOHERENT (and large range too)
        var case5 = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf (
                    [ a rdfs:Datatype ; owl:onDatatype xsd:integer ; owl:withRestrictions ( [ xsd:minInclusive 5 ] [ xsd:maxInclusive 10 ] ) ]
                    [ a rdfs:Datatype ; owl:datatypeComplementOf [
                        a rdfs:Datatype ; owl:onDatatype xsd:integer ; owl:withRestrictions ( [ xsd:minInclusive 0 ] [ xsd:maxInclusive 20 ] )
                    ] ]
                )
            ] ] .
            """, null);
        assertThat(case5.owlCoherent()).isFalse();
        assertThat(case5.owlReasoningStatus()).isEqualTo("INCOHERENT");

        var case5Large = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :BadLarge a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf (
                    [ a rdfs:Datatype ; owl:onDatatype xsd:integer ; owl:withRestrictions ( [ xsd:minInclusive 5 ] [ xsd:maxInclusive 10000 ] ) ]
                    [ a rdfs:Datatype ; owl:datatypeComplementOf [
                        a rdfs:Datatype ; owl:onDatatype xsd:integer ; owl:withRestrictions ( [ xsd:minInclusive 0 ] [ xsd:maxInclusive 20000 ] )
                    ] ]
                )
            ] ] .
            """, null);
        assertThat(case5Large.owlCoherent()).isFalse();
        assertThat(case5Large.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Case 6: xsd:string ∩ ¬(¬xsd:integer) -> INCOHERENT
        var case6 = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf (
                    xsd:string
                    [ a rdfs:Datatype ; owl:datatypeComplementOf [ a rdfs:Datatype ; owl:datatypeComplementOf xsd:integer ] ]
                )
            ] ] .
            """, null);
        assertThat(case6.owlCoherent()).isFalse();
        assertThat(case6.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Satisfiable counter-check: xsd:integer[>=5,<=25] ∩ ¬xsd:integer[>=0,<=20] MUST remain coherent
        var satCheck = validateTurtle(ns, prefixes + """
            :p a owl:DatatypeProperty .
            :Good a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [
                a rdfs:Datatype ; owl:intersectionOf (
                    [ a rdfs:Datatype ; owl:onDatatype xsd:integer ; owl:withRestrictions ( [ xsd:minInclusive 5 ] [ xsd:maxInclusive 25 ] ) ]
                    [ a rdfs:Datatype ; owl:datatypeComplementOf [
                        a rdfs:Datatype ; owl:onDatatype xsd:integer ; owl:withRestrictions ( [ xsd:minInclusive 0 ] [ xsd:maxInclusive 20 ] )
                    ] ]
                )
            ] ] .
            """, null);
        assertThat(satCheck.owlConsistent()).isTrue();
        assertThat(satCheck.owlCoherent()).isTrue();

        // owl:topObjectProperty / owl:topDataProperty NegativePropertyAssertion -> INCONSISTENT
        var topObjNpa = validateTurtle(ns, prefixes + """
            :a a owl:NamedIndividual . :b a owl:NamedIndividual .
            [ a owl:NegativePropertyAssertion ; owl:sourceIndividual :a ; owl:assertionProperty owl:topObjectProperty ; owl:targetIndividual :b ] .
            """, null);
        assertThat(topObjNpa.owlConsistent()).isFalse();
        assertThat(topObjNpa.owlReasoningStatus()).isEqualTo("INCONSISTENT");

        var topDataNpa = validateTurtle(ns, prefixes + """
            :a a owl:NamedIndividual .
            [ a owl:NegativePropertyAssertion ; owl:sourceIndividual :a ; owl:assertionProperty owl:topDataProperty ; owl:targetValue "x" ] .
            """, null);
        assertThat(topDataNpa.owlConsistent()).isFalse();
        assertThat(topDataNpa.owlReasoningStatus()).isEqualTo("INCONSISTENT");

        // owl:bottomObjectProperty / owl:bottomDataProperty existential restrictions -> INCOHERENT
        var botObjRestr = validateTurtle(ns, prefixes + """
            :C a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty owl:bottomObjectProperty ; owl:someValuesFrom owl:Thing ] .
            """, null);
        assertThat(botObjRestr.owlCoherent()).isFalse();
        assertThat(botObjRestr.owlReasoningStatus()).isEqualTo("INCOHERENT");

        var botDataRestr = validateTurtle(ns, prefixes + """
            :C a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty owl:bottomDataProperty ; owl:someValuesFrom rdfs:Literal ] .
            """, null);
        assertThat(botDataRestr.owlCoherent()).isFalse();
        assertThat(botDataRestr.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Defense-in-depth: malformed OWL RDF list & malformed owl:Restriction MUST fail validation (never COHERENT_COMPLETE)
        var forkedList = validateTurtle(ns, prefixes + """
            :A a owl:Class . :B a owl:Class . :C a owl:Class . :D a owl:Class .
            :A owl:equivalentClass [ a owl:Class ; owl:intersectionOf [ rdf:first :B ; rdf:rest ( :C ) ; rdf:rest ( :D ) ] ] .
            """, null);
        assertThat(forkedList.owlConsistent()).isFalse();
        assertThat(forkedList.owlReasoningStatus()).isEqualTo("INCONSISTENT");

        var dupSvfRestr = validateTurtle(ns, prefixes + """
            :A a owl:Class . :C a owl:Class . :D a owl:Class . :p a owl:ObjectProperty .
            :A rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom :C ; owl:someValuesFrom :D ] .
            """, null);
        assertThat(dupSvfRestr.owlConsistent()).isFalse();
        assertThat(dupSvfRestr.owlReasoningStatus()).isEqualTo("INCONSISTENT");
    }

    @Test
    void verifiesShaclSparqlOrderingForSignedZerosAndIeeeNanAndCanonicalTimeDate() throws Exception {
        String ns = "https://example.org/formal-shacl#";
        String prefixes = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            """.formatted(ns);

        // sh:lessThan with -0.0 vs +0.0 MUST fail (double & float); sh:lessThanOrEquals +0.0 <= -0.0 MUST pass
        var ltDoubleZero = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :b a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"-0.0\"^^xsd:double ; :b \"+0.0\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:lessThan :b ] .");
        assertThat(ltDoubleZero.shaclConforms()).isFalse();

        var ltFloatZero = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :b a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"-0.0\"^^xsd:float ; :b \"+0.0\"^^xsd:float .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:lessThan :b ] .");
        assertThat(ltFloatZero.shaclConforms()).isFalse();

        var lteDoubleZero = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :b a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"+0.0\"^^xsd:double ; :b \"-0.0\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:lessThanOrEquals :b ] .");
        assertThat(lteDoubleZero.shaclConforms()).isTrue();

        // IEEE-754 NaN MUST fail ALL ordering constraints (minInclusive -INF, maxInclusive +INF, minExclusive INF, lessThan INF)
        var nanMinIncDouble = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"NaN\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:minInclusive \"-INF\"^^xsd:double ] .");
        assertThat(nanMinIncDouble.shaclConforms()).isFalse();

        var nanMinExcDouble = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"NaN\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:minExclusive \"INF\"^^xsd:double ] .");
        assertThat(nanMinExcDouble.shaclConforms()).isFalse();

        var nanMinIncFloat = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"NaN\"^^xsd:float .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:minInclusive \"-INF\"^^xsd:float ] .");
        assertThat(nanMinIncFloat.shaclConforms()).isFalse();

        var nanMaxIncDouble = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"NaN\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:maxInclusive \"INF\"^^xsd:double ] .");
        assertThat(nanMaxIncDouble.shaclConforms()).isFalse();

        var nanLessThan = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :b a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"NaN\"^^xsd:double ; :b \"INF\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:property [ sh:path :a ; sh:lessThan :b ] .");
        assertThat(nanLessThan.shaclConforms()).isFalse();

        // NaN inside sh:not must invert violation to conforming
        var nanShNot = validateTurtle(ns,
            prefixes + ":T a owl:Class . :a a owl:DatatypeProperty . :x a owl:NamedIndividual, :T ; :a \"NaN\"^^xsd:double .",
            prefixes + ":S a sh:NodeShape ; sh:targetClass :T ; sh:not [ sh:property [ sh:path :a ; sh:minInclusive \"-INF\"^^xsd:double ] ] .");
        assertThat(nanShNot.shaclConforms()).isTrue();

        // RdfCanonicalizer xsd:time & cross-offset xsd:date canonicalization
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("24:00:00Z", XSD.time.getURI())))
            .isEqualTo(RdfCanonicalizer.canonicalizeNode(typedLit("00:00:00Z", XSD.time.getURI())));
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("12:00:00+02:00", XSD.time.getURI())))
            .isEqualTo(RdfCanonicalizer.canonicalizeNode(typedLit("10:00:00Z", XSD.time.getURI())));
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("2026-01-01+14:00", XSD.date.getURI())))
            .isEqualTo(RdfCanonicalizer.canonicalizeNode(typedLit("2025-12-31-10:00", XSD.date.getURI())));
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("2026-01-01Z", XSD.date.getURI())).getLiteralLexicalForm())
            .isEqualTo("2026-01-01Z");
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("2026-01-01", XSD.date.getURI())).getLiteralLexicalForm())
            .isEqualTo("2026-01-01");
    }

    @Test
    void verifiesBitemporalDisjointPropertiesEquivalentPropertyFunctionalRemovalMergeEntityAndImportFormat() throws Exception {
        String ns = "https://example.org/formal-bt-" + shortId() + "#";
        JsonNode project = createProject("Bi-Temporal Formal Suite", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        String seedTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :p1 a owl:ObjectProperty, owl:FunctionalProperty ; owl:propertyDisjointWith :p2 .
            :p2 a owl:ObjectProperty .
            :q1 a owl:ObjectProperty, owl:FunctionalProperty .
            :q2 a owl:ObjectProperty .
            [ a owl:AllDisjointProperties ; owl:members ( :q1 :q2 ) ] .
            :dp1 a owl:ObjectProperty ; owl:propertyDisjointWith :dp2 .
            :dp2 a owl:ObjectProperty .
            :f1 a owl:DatatypeProperty, owl:FunctionalProperty ; owl:equivalentProperty :f2 .
            :f2 a owl:DatatypeProperty .
            :mf a owl:ObjectProperty, owl:FunctionalProperty .
            :a a owl:NamedIndividual . :b a owl:NamedIndividual . :c a owl:NamedIndividual .
            :ma a owl:NamedIndividual . :mb a owl:NamedIndividual . :v1 a owl:NamedIndividual . :v2 a owl:NamedIndividual .
            """.formatted(ns);
        rev = importTurtle(pid, rev, seedTtl, "USE_INCOMING");

        // Case 1: overlap bypass on owl:propertyDisjointWith after prior functional eviction MUST fail HTTP 422
        rev = commit(pid, rev, "urn:changeset:bt-d1-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sp1","object":"%sb","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        rev = commit(pid, rev, "urn:changeset:bt-d2-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sp1","object":"%sc","validFrom":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        commitExpect422(pid, rev, "urn:changeset:bt-d3-overlap-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sp2","object":"%sb","validFrom":"2026-02-01T00:00:00Z","validUntil":"2026-05-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));

        // Case 2: identical overlap bypass on owl:AllDisjointProperties MUST fail HTTP 422
        rev = commit(pid, rev, "urn:changeset:bt-adp1-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sq1","object":"%sb","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        rev = commit(pid, rev, "urn:changeset:bt-adp2-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sq1","object":"%sc","validFrom":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        commitExpect422(pid, rev, "urn:changeset:bt-adp3-overlap-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sq2","object":"%sb","validFrom":"2026-02-01T00:00:00Z","validUntil":"2026-05-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));

        // Case 3: valid strictly disjoint temporal transition across owl:propertyDisjointWith succeeds HTTP 201
        rev = commit(pid, rev, "urn:changeset:bt-disj-ok1-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sdp1","object":"%sb","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        rev = commit(pid, rev, "urn:changeset:bt-disj-ok2-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%sdp2","object":"%sb","validFrom":"2026-06-01T00:00:00Z","validUntil":"2026-12-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        assertThat(stateAtPredicates(pid, "2026-03-01T00:00:00Z", ns + "a", ns + "b")).contains(ns + "dp1").doesNotContain(ns + "dp2");
        assertThat(stateAtPredicates(pid, "2026-08-01T00:00:00Z", ns + "a", ns + "b")).contains(ns + "dp2").doesNotContain(ns + "dp1");

        // owl:equivalentProperty inherits FunctionalProperty value-space literal removal
        rev = commit(pid, rev, "urn:changeset:bt-eqf-add-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa","property":"%sf2","value":"2","datatype":"%s"}}]
            """.formatted(ns, ns, XSD.integer.getURI()));
        rev = commit(pid, rev, "urn:changeset:bt-eqf-rem-" + shortId(), """
            [{"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa","property":"%sf2","value":"2.0","datatype":"%s"}}]
            """.formatted(ns, ns, XSD.decimal.getURI()));

        // mergeEntity consolidating entities with strictly disjoint bounded FunctionalProperty windows succeeds HTTP 201
        rev = commit(pid, rev, "urn:changeset:bt-m1-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sma","property":"%smf","object":"%sv1","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        rev = commit(pid, rev, "urn:changeset:bt-m2-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%smb","property":"%smf","object":"%sv2","validFrom":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        rev = commit(pid, rev, "urn:changeset:bt-merge-" + shortId(), """
            [{"op":"mergeEntity","iri":"%sma","targetIri":"%smb"}]
            """.formatted(ns, ns));
        assertThat(stateAtObjects(pid, "2026-03-01T00:00:00Z", ns + "mb", ns + "mf")).containsExactly(ns + "v1");
        assertThat(stateAtObjects(pid, "2026-08-01T00:00:00Z", ns + "mb", ns + "mf")).containsExactly(ns + "v2");

        // importRdfModule honors format=RDF_XML / JSON_LD and rejects unknown format & remote contexts / DOCTYPE
        String rdfXml = "<?xml version=\"1.0\"?><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\" xmlns:owl=\"http://www.w3.org/2002/07/owl#\"><owl:Class rdf:about=\"" + ns + "XmlImported\"/></rdf:RDF>";
        rev = commit(pid, rev, "urn:changeset:bt-rdfxml-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "format", "RDF_XML", "turtle", rdfXml))));
        String jsonLd = "{\"@context\":{\"owl\":\"http://www.w3.org/2002/07/owl#\"},\"@id\":\"" + ns + "JsonLdImported\",\"@type\":\"owl:Class\"}";
        rev = commit(pid, rev, "urn:changeset:bt-jsonld-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "format", "JSON_LD", "turtle", jsonLd))));
        commitExpect422(pid, rev, "urn:changeset:bt-badfmt-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "format", "BOGUS_FMT", "turtle", rdfXml))));
        String remoteJsonLd = "{\"@context\":\"http://127.0.0.1/evil.jsonld\",\"@id\":\"" + ns + "Evil\"}";
        commitExpect422(pid, rev, "urn:changeset:bt-ssrf-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "format", "JSON_LD", "turtle", remoteJsonLd))));
    }

    @Test
    void verifiesThreeWayMergeOfConflictingNestedBlankNodeOwlExpressionsAndAiProposalGates() throws Exception {
        // Conflicting owl:intersectionOf ( :B :C ) vs ( :B :D ) under KEEP_BRANCH and KEEP_TARGET
        verifyNestedBlankNodeThreeWayMerge("KEEP_BRANCH",
            ":A owl:equivalentClass [ a owl:Class ; owl:intersectionOf ( :B :C ) ] .",
            ":A owl:equivalentClass [ a owl:Class ; owl:intersectionOf ( :B :D ) ] .",
            OWL2.equivalentClass.getURI(), "D");
        verifyNestedBlankNodeThreeWayMerge("KEEP_TARGET",
            ":A owl:equivalentClass [ a owl:Class ; owl:intersectionOf ( :B :C ) ] .",
            ":A owl:equivalentClass [ a owl:Class ; owl:intersectionOf ( :B :D ) ] .",
            OWL2.equivalentClass.getURI(), "C");

        // Conflicting nested owl:Restriction ∃p.(∃q.C) vs ∃p.(∃q.D) under KEEP_BRANCH
        verifyNestedBlankNodeThreeWayMerge("KEEP_BRANCH",
            ":A rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [ a owl:Restriction ; owl:onProperty :q ; owl:someValuesFrom :C ] ] .",
            ":A rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom [ a owl:Restriction ; owl:onProperty :q ; owl:someValuesFrom :D ] ] .",
            RDFS.subClassOf.getURI(), "D");

        // AI proposal undeclared-reference gates on importRdfModule & addShape.datatype
        String ns = "https://example.org/formal-ai-" + shortId() + "#";
        JsonNode project = createProject("AI Proposal Gate Suite", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();
        rev = importTurtle(pid, rev, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :KnownClass a owl:Class .
            :knownProp a owl:DatatypeProperty .
            """.formatted(ns), "USE_INCOMING");

        // importRdfModule annotating undeclared entity -> apply 422
        String ghostModOps = json.writeValueAsString(List.of(Map.of(
            "op", "importRdfModule",
            "turtle", "@prefix : <" + ns + "> . @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> . :GhostModEntity rdfs:label \"Leaked\"@en ."
        )));
        JsonNode p1 = createAiProposal(pid, rev, "Ghost Mod Annotation", ghostModOps);
        decideAiItem(p1.at("/items/0/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", p1.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // importRdfModule SHACL shape referencing undeclared class & path -> apply 422
        String ghostShaclOps = json.writeValueAsString(List.of(Map.of(
            "op", "importRdfModule",
            "turtle", "@prefix : <" + ns + "> . @prefix sh: <http://www.w3.org/ns/shacl#> . :GhostShape a sh:NodeShape ; sh:targetClass :GhostShaclClass ; sh:property [ sh:path :ghostShaclProp ; sh:minCount 1 ] ."
        )));
        JsonNode p2 = createAiProposal(pid, rev, "Ghost SHACL Module", ghostShaclOps);
        decideAiItem(p2.at("/items/0/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", p2.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // addShape referencing undeclared custom datatype -> apply 422
        String ghostDtOps = json.writeValueAsString(List.of(Map.of(
            "op", "addShape",
            "shape", Map.of(
                "id", ns + "BadDtShape",
                "targetClass", ns + "KnownClass",
                "path", ns + "knownProp",
                "datatype", ns + "GhostDatatype"
            )
        )));
        JsonNode p3 = createAiProposal(pid, rev, "Ghost Shape Datatype", ghostDtOps);
        decideAiItem(p3.at("/items/0/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", p3.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // Positive control: importRdfModule declaring its own class + annotation succeeds HTTP 200
        String validModOps = json.writeValueAsString(List.of(Map.of(
            "op", "importRdfModule",
            "turtle", "@prefix : <" + ns + "> . @prefix owl: <http://www.w3.org/2002/07/owl#> . @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> . :ValidModClass a owl:Class ; rdfs:label \"Valid\"@en ."
        )));
        JsonNode p4 = createAiProposal(pid, rev, "Valid Module Proposal", validModOps);
        decideAiItem(p4.at("/items/0/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", p4.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
    }

    private void verifyNestedBlankNodeThreeWayMerge(
        String strategy,
        String mainlineSnippet,
        String branchSnippet,
        String expectedPredicateIri,
        String expectedLeafLocalName
    ) throws Exception {
        String ns = "https://example.org/formal-merge-" + shortId() + "#";
        JsonNode project = createProject("Nested BlankNode Merge " + strategy, ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();
        addMember(pid, PEER, "REVIEWER");

        String prefixes = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            """.formatted(ns);
        rev = importTurtle(pid, rev, prefixes + """
            :A a owl:Class . :B a owl:Class . :C a owl:Class . :D a owl:Class .
            :p a owl:ObjectProperty . :q a owl:ObjectProperty .
            """, "USE_INCOMING");

        String branchId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"feature/nested-bnode\",\"description\":\"Nested expression\",\"baseRevision\":\"%s\"}".formatted(rev)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();

        String branchOps = json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", prefixes + branchSnippet)));
        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"message\":\"Branch nested expr\",\"operations\":%s}".formatted(rev, branchOps)))
            .andExpect(status().isCreated());

        String mainlineOps = json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", prefixes + mainlineSnippet)));
        commit(pid, rev, "urn:changeset:formal-main-bnode-" + shortId(), mainlineOps);

        JsonNode mr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Nested BNode MR\",\"description\":\"Verify clean merge\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andReturn().getResponse().getContentAsString());
        String mrId = mr.at("/id").asText();

        JsonNode conflicts = mr.at("/evidence/conflicts");
        assertThat(conflicts.size()).isEqualTo(1);
        assertThat(conflicts.get(0).path("subject").asText()).isEqualTo(ns + "A");
        assertThat(conflicts.get(0).path("predicate").asText()).isEqualTo(expectedPredicateIri);

        String conflictKey = conflicts.get(0).path("conflictKey").asText();
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", mrId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"conflictKey\":\"%s\",\"strategy\":\"%s\",\"selectedValues\":[],\"rationale\":\"Resolve nested bnode\"}".formatted(conflictKey, strategy)))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("MERGED"));

        String mergedTtl = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/turtle").asText();
        Model merged = parseTurtle(mergedTtl);

        // Verify zero forked/unterminated rdf:List cells and zero multi-filler owl:Restrictions
        Set<Resource> listCells = new HashSet<>();
        merged.listSubjectsWithProperty(RDF.first).forEachRemaining(listCells::add);
        merged.listSubjectsWithProperty(RDF.rest).forEachRemaining(listCells::add);
        for (Resource cell : listCells) {
            assertThat(merged.listStatements(cell, RDF.first, (RDFNode) null).toList()).hasSize(1);
            assertThat(merged.listStatements(cell, RDF.rest, (RDFNode) null).toList()).hasSize(1);
        }
        merged.listSubjectsWithProperty(RDF.type, OWL2.Restriction).forEachRemaining(r -> {
            assertThat(merged.listStatements(r, OWL2.onProperty, (RDFNode) null).toList()).hasSize(1);
            assertThat(merged.listStatements(r, OWL2.someValuesFrom, (RDFNode) null).toList().size()).isLessThanOrEqualTo(1);
        });

        String expectedLeafIri = ns + expectedLeafLocalName;
        String excludedLeafIri = ns + ("D".equals(expectedLeafLocalName) ? "C" : "D");
        assertThat(merged.listStatements(null, null, merged.createResource(expectedLeafIri)).toList().stream()
            .filter(st -> st.getSubject().isAnon()).count()).isEqualTo(1);
        assertThat(merged.listStatements(null, null, merged.createResource(excludedLeafIri)).toList().stream()
            .filter(st -> st.getSubject().isAnon()).count()).isZero();

        // Post-merge validation MUST pass cleanly
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("passed"))
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.owlCoherent").value(true));
    }

    private ValidationService.ValidationResult validateTurtle(String baseIri, String ontTtl, String shapesTtl) {
        Model ont = parseTurtle(ontTtl);
        Model shapes = shapesTtl == null ? ModelFactory.createDefaultModel() : parseTurtle(shapesTtl);
        ProjectState state = new ProjectState(
            "urn:proj:" + shortId(), "Test", baseIri, "en",
            ont, shapes, "sha256:test", Instant.now()
        );
        return validation.validate(state);
    }

    private static Node typedLit(String lex, String dtUri) {
        return NodeFactory.createLiteralDT(lex, TypeMapper.getInstance().getSafeTypeByName(dtUri));
    }

    private static Model parseTurtle(String ttl) {
        Model model = ModelFactory.createDefaultModel();
        RDFDataMgr.read(model, new ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)), Lang.TURTLE);
        return model;
    }

    private JsonNode createProject(String name, String baseIri) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"%s\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"PRACTICE\"}".formatted(name, baseIri)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private void addMember(String projectId, String memberActorId, String role) throws Exception {
        mvc.perform(post("/api/v1/projects/{id}/members", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"%s\",\"displayName\":\"%s\",\"roles\":[\"%s\"]}".formatted(memberActorId, memberActorId, role)))
            .andExpect(status().isCreated());
    }

    private String importTurtle(String projectId, String baseRevision, String ttl, String conflictPolicy) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", ttl, "baseRevision", baseRevision, "conflictPolicy", conflictPolicy
                ))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private String commit(String projectId, String baseRevision, String csId, String opsJson) throws Exception {
        String body = """
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"Formal regression commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, projectId, baseRevision, OWNER, opsJson);
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private void commitExpect422(String projectId, String baseRevision, String csId, String opsJson) throws Exception {
        String body = """
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"Formal regression reject","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, projectId, baseRevision, OWNER, opsJson);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isUnprocessableEntity());
    }

    private List<String> stateAtPredicates(String projectId, String validAt, String subject, String object) throws Exception {
        JsonNode stateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", projectId)
                .header("X-Actor-Id", OWNER).param("validAt", validAt))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> preds = new ArrayList<>();
        for (JsonNode fact : stateAt.path("facts")) {
            if (subject.equals(fact.path("subject").asText()) && object.equals(fact.path("objectValue").asText())) {
                preds.add(fact.path("predicate").asText());
            }
        }
        return preds;
    }

    private List<String> stateAtObjects(String projectId, String validAt, String subject, String predicate) throws Exception {
        JsonNode stateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", projectId)
                .header("X-Actor-Id", OWNER).param("validAt", validAt))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> objs = new ArrayList<>();
        for (JsonNode fact : stateAt.path("facts")) {
            if (subject.equals(fact.path("subject").asText()) && predicate.equals(fact.path("predicate").asText())) {
                objs.add(fact.path("objectValue").asText());
            }
        }
        return objs;
    }

    private JsonNode createAiProposal(String projectId, String baseRevision, String title, String opsJson) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"%s\",\"instruction\":\"test\",\"model\":\"test\",\"evidence\":[\"urn:doc:formal\"],\"operations\":%s}"
                    .formatted(baseRevision, title, opsJson)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private void decideAiItem(String itemId, boolean accepted) throws Exception {
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", itemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":%s,\"reason\":\"formal regression review\"}".formatted(accepted)))
            .andExpect(status().isOk());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
