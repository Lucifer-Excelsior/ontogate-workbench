// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.apache.jena.rdf.model.Statement;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.validation.OwlDatatypeSemantics;
import io.ontogate.ontology.validation.ValidationService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/owl-datatype-temporal-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/owl-datatype-temporal-${random.uuid}",
    "ontology.platform.default-governance-tier=PRACTICE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OwlDatatypeAndTemporalClosureRegressionTest {
    private static final String OWNER = "urn:user:owl-dt-owner";
    private static final String PEER = "urn:user:owl-dt-peer";
    private static final String APPLIER = "urn:user:owl-dt-applier";
    private static final String XSD_STRING = XSD.xstring.getURI();

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ValidationService validation;

    @Test
    void verifiesXsdTimeAndMixedTimezoneDateTimeAndOwlIntegritySemantics() {
        // xsd:time 24:00:00 normalization, UTC instant equality, float/double equality
        assertThat(OwlDatatypeSemantics.isValidXsdTimeLexical("24:00:00Z")).isTrue();
        assertThat(OwlDatatypeSemantics.isValidXsdTimeLexical("24:00:00")).isTrue();
        assertThat(OwlDatatypeSemantics.isValidXsdTimeLexical("24:00:00.000+02:00")).isTrue();
        assertThat(OwlDatatypeSemantics.isValidXsdTimeLexical("24:00:00+15:00")).isFalse();

        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("00:00:00Z", XSD.time.getURI()),
            typedLit("02:00:00+02:00", XSD.time.getURI())
        )).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("24:00:00Z", XSD.time.getURI()),
            typedLit("00:00:00Z", XSD.time.getURI())
        )).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("24:00:00", XSD.time.getURI()),
            typedLit("00:00:00", XSD.time.getURI())
        )).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("00:00:00Z", XSD.time.getURI()),
            typedLit("00:00:00", XSD.time.getURI())
        )).isFalse();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("1.0", XSD.xdouble.getURI()),
            typedLit("1.00", XSD.xdouble.getURI())
        )).isTrue();
        // W3C OWL 2 Syntax §4.2: floating-point +0.0 and -0.0 are distinct in value-space identity
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("+0.0", XSD.xdouble.getURI()),
            typedLit("-0.0", XSD.xdouble.getURI())
        )).isFalse();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("1.0", XSD.xfloat.getURI()),
            typedLit("1.0", XSD.xdouble.getURI())
        )).isFalse();

        String ns = "https://example.org/owl-dt#";
        // Functional xsd:time property with equal UTC instants (00:00:00Z, 02:00:00+02:00, 24:00:00Z) is consistent
        var timeEqRes = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :startTime a owl:DatatypeProperty, owl:FunctionalProperty .
            :e1 a owl:NamedIndividual ;
                :startTime "00:00:00Z"^^xsd:time ,
                           "02:00:00+02:00"^^xsd:time ,
                           "24:00:00Z"^^xsd:time .
            """.formatted(ns));
        assertThat(timeEqRes.owlConsistent()).isTrue();

        // Mixed-TZ xsd:dateTime +-14:00 partial order detects contradictory bounds -> INCOHERENT
        var emptyRangeRes = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :ts a owl:DatatypeProperty ;
                rdfs:range [
                    a rdfs:Datatype ;
                    owl:onDatatype xsd:dateTime ;
                    owl:withRestrictions (
                        [ xsd:minInclusive "2025-01-01T00:00:00Z"^^xsd:dateTime ]
                        [ xsd:maxInclusive "2020-01-01T00:00:00"^^xsd:dateTime ]
                    )
                ] .
            :BadClass a owl:Class ;
                rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :ts ; owl:someValuesFrom xsd:dateTime ] .
            """.formatted(ns));
        assertThat(emptyRangeRes.owlCoherent()).isFalse();
        assertThat(emptyRangeRes.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // Mixed-TZ ABox dateTime satisfaction: 2025-06-01T00:00:00 >= 2020-01-01T00:00:00Z passes; indeterminate 2020-01-01T05:00:00 fails
        var mixedOk = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :ts a owl:DatatypeProperty ;
                rdfs:range [
                    a rdfs:Datatype ;
                    owl:onDatatype xsd:dateTime ;
                    owl:withRestrictions ( [ xsd:minInclusive "2020-01-01T00:00:00Z"^^xsd:dateTime ] )
                ] .
            :e1 a owl:NamedIndividual ; :ts "2025-06-01T00:00:00"^^xsd:dateTime .
            """.formatted(ns));
        assertThat(mixedOk.owlConsistent()).isTrue();

        var mixedIndet = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :ts a owl:DatatypeProperty ;
                rdfs:range [
                    a rdfs:Datatype ;
                    owl:onDatatype xsd:dateTime ;
                    owl:withRestrictions ( [ xsd:minInclusive "2020-01-01T00:00:00Z"^^xsd:dateTime ] )
                ] .
            :e1 a owl:NamedIndividual ; :ts "2020-01-01T05:00:00"^^xsd:dateTime .
            """.formatted(ns));
        assertThat(mixedIndet.owlConsistent()).isFalse();

        // owl:AllDifferent duplicate member (without any sameAs/hasKey) -> INCONSISTENT
        var dupDiff = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :a a owl:NamedIndividual .
            :b a owl:NamedIndividual .
            [] a owl:AllDifferent ; owl:distinctMembers ( :a :a :b ) .
            """.formatted(ns));
        assertThat(dupDiff.owlConsistent()).isFalse();

        // owl:AllDisjointClasses duplicate member -> INCOHERENT (and instantiated -> INCONSISTENT)
        var dupDisjTbox = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :C a owl:Class .
            :D a owl:Class .
            [] a owl:AllDisjointClasses ; owl:members ( :C :C :D ) .
            """.formatted(ns));
        assertThat(dupDisjTbox.owlCoherent()).isFalse();

        var dupDisjAbox = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :C a owl:Class .
            :D a owl:Class .
            [] a owl:AllDisjointClasses ; owl:members ( :C :C :D ) .
            :x a :C .
            """.formatted(ns));
        assertThat(dupDisjAbox.owlConsistent()).isFalse();

        // bottomObjectProperty, bottomDataProperty, propertyDisjointWith, AllDisjointProperties, maxCardinality 0, datatypeComplementOf & unionOf
        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :a a owl:NamedIndividual ; owl:bottomObjectProperty :b .
            :b a owl:NamedIndividual .
            """.formatted(ns)).owlConsistent()).isFalse();

        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :a a owl:NamedIndividual ; owl:bottomDataProperty "nope" .
            """.formatted(ns)).owlConsistent()).isFalse();

        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :p1 a owl:ObjectProperty ; owl:propertyDisjointWith :p2 .
            :p2 a owl:ObjectProperty .
            :a a owl:NamedIndividual ; :p1 :b ; :p2 :b .
            :b a owl:NamedIndividual .
            """.formatted(ns)).owlConsistent()).isFalse();

        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :d1 a owl:DatatypeProperty .
            :d2 a owl:DatatypeProperty .
            [] a owl:AllDisjointProperties ; owl:members ( :d1 :d2 ) .
            :a a owl:NamedIndividual ; :d1 1 ; :d2 1.0 .
            """.formatted(ns)).owlConsistent()).isFalse();

        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :p a owl:ObjectProperty .
            :Leaf a owl:Class ;
                rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:maxCardinality "0"^^xsd:nonNegativeInteger ] .
            :x a :Leaf ; :p :y .
            :y a owl:NamedIndividual .
            """.formatted(ns)).owlConsistent()).isFalse();

        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :notInt a owl:DatatypeProperty ;
                rdfs:range [ a rdfs:Datatype ; owl:datatypeComplementOf xsd:integer ] .
            :x a owl:NamedIndividual ; :notInt "42"^^xsd:integer .
            """.formatted(ns)).owlConsistent()).isFalse();

        assertThat(validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :intOrBool a owl:DatatypeProperty ;
                rdfs:range [ a rdfs:Datatype ; owl:unionOf ( xsd:integer xsd:boolean ) ] .
            :x a owl:NamedIndividual ; :intOrBool "text"^^xsd:string .
            """.formatted(ns)).owlConsistent()).isFalse();

        var unionOk = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :intOrBool a owl:DatatypeProperty ;
                rdfs:range [ a rdfs:Datatype ; owl:unionOf ( xsd:integer xsd:boolean ) ] .
            :x a owl:NamedIndividual ; :intOrBool "7"^^xsd:integer .
            """.formatted(ns));
        assertThat(unionOk.owlConsistent()).isTrue();
        assertThat(unionOk.owlReasoningStatus()).isEqualTo("COHERENT_INCOMPLETE");
    }

    @Test
    void verifiesImportPreflightBitemporalParityRdfXmlDoctypeBlockShaclPathParenthesizationAndGraphAnalytics() throws Exception {
        String ns = "https://example.org/dt-imp-" + shortId() + "#";
        JsonNode project = createProject("Import & Graph", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // Setup functional property + bounded active timeline fact for import preflight overlap parity
        Instant now = Instant.now();
        String v1From = now.minusSeconds(3600).toString();
        String v1Until = now.plusSeconds(86400).toString();
        String v2Until = now.plusSeconds(172800).toString();
        rev = commit(pid, rev, "urn:changeset:dt-imp-base-" + shortId(), """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sItem"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%si1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%si1","classIri":"%sItem"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%si1","property":"%sstatus","value":"V1","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%si1","property":"%sstatus","value":"V2","datatype":"%s","validFrom":"%s","validUntil":"%s"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, XSD_STRING, v1From, v1Until, ns, ns, XSD_STRING, v1Until, v2Until));

        // Import preflight MUST report bi-temporal functional overlap (parity with /imports?enforceGate=true)
        String clashTtl = """
            @prefix : <%s> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :i1 :status "V3"^^xsd:string .
            """.formatted(ns);
        JsonNode preflightResp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", clashTtl, "baseRevision", rev))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(true))
            .andExpect(jsonPath("$.conflictCount").value(org.hamcrest.Matchers.greaterThan(0)))
            .andReturn().getResponse().getContentAsString());
        assertThat(preflightResp.path("conflicts").toString()).contains("Overlapping owl:FunctionalProperty");

        // RDF/XML with <!DOCTYPE declaration rejected on both /imports/preflight (valid=false) and /imports (422)
        String doctypeRdfXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE rdf:RDF [<!ENTITY test "expanded">]>
            <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                     xmlns:owl="http://www.w3.org/2002/07/owl#">
              <owl:Class rdf:about="%sBlockedClass"/>
            </rdf:RDF>
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "RDFXML", "content", doctypeRdfXml, "baseRevision", rev))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(false))
            .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("DOCTYPE")));
        mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "RDFXML", "content", doctypeRdfXml, "baseRevision", rev, "conflictPolicy", "USE_INCOMING"))))
            .andExpect(status().isUnprocessableEntity());

        // Nested unary SHACL paths + bare FunctionalProperty inheriting domain/range + cyclic bnode class expression
        String shapesAndTboxTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :ClassA a owl:Class .
            :ClassB a owl:Class .
            :superPlain rdfs:domain :ClassA ; rdfs:range :ClassB .
            :subFunc a owl:FunctionalProperty ; rdfs:subPropertyOf :superPlain .
            :p1 a owl:ObjectProperty .
            :p2 a owl:ObjectProperty .
            :CyclicHolder a owl:Class ; rdfs:subClassOf _:c1 .
            _:c1 owl:intersectionOf ( _:c2 :ClassA ) .
            _:c2 owl:unionOf ( _:c1 :ClassB ) .
            :NestedPathShape a sh:NodeShape ;
                sh:targetClass :ClassA ;
                sh:property [
                    a sh:PropertyShape ;
                    sh:path [ sh:inversePath [ sh:inversePath :p2 ] ] ;
                    sh:minCount 0
                ] ;
                sh:property [
                    a sh:PropertyShape ;
                    sh:path [ sh:zeroOrMorePath [ sh:inversePath :p1 ] ] ;
                    sh:minCount 0
                ] .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=false", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", shapesAndTboxTtl, "baseRevision", rev, "conflictPolicy", "USE_INCOMING"))))
            .andExpect(status().isCreated());

        // Parenthesized nested unary SHACL paths
        JsonNode entityDetail = json.readTree(mvc.perform(get("/api/v1/projects/{id}/entities", pid)
                .param("iri", ns + "ClassA").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> paths = new ArrayList<>();
        entityDetail.path("shapes").forEach(s -> paths.add(s.path("path").asText()));
        assertThat(paths).contains("^(^<" + ns + "p2>)", "(^<" + ns + "p1>)*");

        // Graph analytics finishes fast on cyclic bnodes and includes ClassA-ClassB edge via inherited FunctionalProperty
        JsonNode analytics = json.readTree(mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(analytics.path("edgeCount").asInt()).isGreaterThanOrEqualTo(1);
        boolean classAConnected = false;
        for (JsonNode c : analytics.path("centrality")) {
            if ((ns + "ClassA").equals(c.path("iri").asText()) && c.path("degree").asInt() >= 1) {
                classAConnected = true;
            }
        }
        assertThat(classAConnected).isTrue();
    }

    @Test
    void verifiesBitemporalSameAsOverlapEvictionMergeScopedRemoveAndStrictOperationKeyValidation() throws Exception {
        String ns = "https://example.org/dt-bt-" + shortId() + "#";
        JsonNode project = createProject("Bi-Temporal & Keys", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // Per-op top-level & nested axiom/shape allowlist validation rejects unknown/typo keys with 422
        for (String badOps : List.of(
            "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sBad1\",\"targetIri\":\"%sExtra\"}]".formatted(ns, ns),
            "[{\"op\":\"addAxiom\",\"axiom\":{\"type\":\"DataPropertyAssertion\",\"subject\":\"%sa\",\"property\":\"%sp\",\"value\":\"v\",\"validTo\":\"2026-06-01T00:00:00Z\"}}]".formatted(ns, ns),
            "[{\"op\":\"addShape\",\"shape\":{\"id\":\"%sS1\",\"targetClass\":\"%sC\",\"path\":\"%sp\",\"minCounts\":1}}]".formatted(ns, ns, ns)
        )) {
            mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, badOps)))
                .andExpect(status().isUnprocessableEntity());
        }

        // Seed owl:sameAs pairs + Functional / InverseFunctional properties
        String sameAsTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :Person a owl:Class .
            :Badge a owl:Class .
            :hasManager a owl:ObjectProperty, owl:FunctionalProperty .
            :hasBadge a owl:ObjectProperty, owl:InverseFunctionalProperty .
            :status a owl:DatatypeProperty, owl:FunctionalProperty .
            :alice a owl:NamedIndividual, :Person .
            :bob a owl:NamedIndividual, :Person ; owl:sameAs :robert .
            :robert a owl:NamedIndividual, :Person .
            :empA a owl:NamedIndividual, :Person ; owl:sameAs :empB .
            :empB a owl:NamedIndividual, :Person .
            :badge1 a owl:NamedIndividual, :Badge .
            :mergeSrc a owl:NamedIndividual, :Person .
            :mergeDst a owl:NamedIndividual, :Person .
            """.formatted(ns);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", sameAsTtl, "baseRevision", rev, "conflictPolicy", "USE_INCOMING"))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Assert initial windows
        rev = commit(pid, rev, "urn:changeset:dt-bt-seed-" + shortId(), """
            [
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%salice","property":"%shasManager","object":"%sbob","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-12-31T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sempA","property":"%shasBadge","object":"%sbadge1","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-12-31T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sempA","property":"%sstatus","value":"Q1","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-04-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%smergeDst","property":"%sstatus","value":"OLD","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, XSD_STRING, ns, ns, XSD_STRING));

        // Overlapping window with owl:sameAs-equivalent object (Functional) and subject (IFP) passes enforceGate=true
        rev = commit(pid, rev, "urn:changeset:dt-sameas-overlap-" + shortId(), """
            [
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%salice","property":"%shasManager","object":"%srobert","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-12-31T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sempB","property":"%shasBadge","object":"%sbadge1","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-12-31T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns));

        // Disjoint transition on owl:sameAs peer subject (:empB) evicts expired flat triple on :empA
        rev = commit(pid, rev, "urn:changeset:dt-sameas-evict-" + shortId(), """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sempB","property":"%sstatus","value":"Q2","datatype":"%s","validFrom":"2026-04-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, XSD_STRING));
        String evictedDraftTtl = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/turtle").asText();
        Model evictedDraft = parseTurtle(evictedDraftTtl);
        var statusProp = evictedDraft.createProperty(ns + "status");
        assertThat(evictedDraft.contains(evictedDraft.createResource(ns + "empA"), statusProp,
            evictedDraft.createTypedLiteral("Q1", org.apache.jena.datatypes.xsd.XSDDatatype.XSDstring))).isFalse();
        assertThat(evictedDraft.contains(evictedDraft.createResource(ns + "empB"), statusProp,
            evictedDraft.createTypedLiteral("Q2", org.apache.jena.datatypes.xsd.XSDDatatype.XSDstring))).isTrue();

        // mergeEntity(:mergeSrc -> :mergeDst) followed by window-scoped removeAxiom on :mergeDst's own occurrence succeeds
        rev = commit(pid, rev, "urn:changeset:dt-merge-scoped-rm-" + shortId(), """
            [
              {"op":"mergeEntity","iri":"%smergeSrc","targetIri":"%smergeDst"},
              {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%smergeDst","property":"%sstatus","value":"OLD","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, XSD_STRING));

        // Verify :mergeDst's retracted occurrence is absent at 2026-03-01
        JsonNode stateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER).param("validAt", "2026-03-01T00:00:00Z"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        boolean stillHasOld = false;
        for (JsonNode fact : stateAt.path("facts")) {
            if ((ns + "mergeDst").equals(fact.path("subject").asText())
                && (ns + "status").equals(fact.path("predicate").asText())
                && "OLD".equals(fact.path("objectValue").asText())) {
                stillHasOld = true;
            }
        }
        assertThat(stillHasOld).isFalse();
    }

    @Test
    void verifiesThreeWayMergeKeepBranchWithMainlineMergeEntityAndBlankNodeRestriction() throws Exception {
        String ns = "https://example.org/dt-merge-" + shortId() + "#";
        JsonNode project = createProject("Three-Way Merge", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();
        addMember(pid, PEER, "REVIEWER");

        // Base ontology with blank-node owl:Restriction on :Old
        String baseTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            :Other a owl:Class .
            :p a owl:ObjectProperty .
            :Old a owl:Class ;
                rdfs:label "Old"@en ;
                rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :p ; owl:someValuesFrom :Other ] .
            :MainTarget a owl:Class ;
                rdfs:label "MainTarget"@en .
            """.formatted(ns);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", baseTtl, "baseRevision", rev, "conflictPolicy", "USE_INCOMING"))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Branch renames :Old -> :BranchRenamed and updates label
        String branchId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"feature/rename-old\",\"description\":\"Rename Old\",\"baseRevision\":\"%s\"}".formatted(rev)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","message":"Rename Old to BranchRenamed","operations":[
                      {"op":"renameIri","iri":"%sOld","newIri":"%sBranchRenamed"},
                      {"op":"setAnnotation","iri":"%sBranchRenamed","predicate":"%s","value":"BranchRenamed","language":"en"}
                    ]}
                    """.formatted(rev, ns, ns, ns, RDFS.label.getURI())))
            .andExpect(status().isCreated());

        // Mainline merges :Old -> :MainTarget (copying :Old's restriction and label onto :MainTarget)
        commit(pid, rev, "urn:changeset:dt-main-merge-" + shortId(), """
            [{"op":"mergeEntity","iri":"%sOld","targetIri":"%sMainTarget"}]
            """.formatted(ns, ns));

        // Open merge request -> BLOCKED on ENTITY_LIFECYCLE for :Old -> resolve KEEP_BRANCH -> merge!
        JsonNode mr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Keep BranchRenamed\",\"description\":\"Undo mainline mergeEntity\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andReturn().getResponse().getContentAsString());
        String mrId = mr.at("/id").asText();
        String conflictKey = null;
        for (JsonNode c : mr.at("/evidence/conflicts")) {
            if ((ns + "Old").equals(c.path("subject").asText()) && "ENTITY_LIFECYCLE".equals(c.path("predicate").asText())) {
                conflictKey = c.path("conflictKey").asText();
                break;
            }
        }
        assertThat(conflictKey).isNotBlank();

        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", mrId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_BRANCH\",\"selectedValues\":[],\"rationale\":\"Keep branch rename and restriction\"}".formatted(conflictKey)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("DRAFT"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());

        // Inspect final merged ontology
        String mergedTtl = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/turtle").asText();
        Model merged = parseTurtle(mergedTtl);
        Resource branchRenamed = merged.createResource(ns + "BranchRenamed");
        Resource mainTarget = merged.createResource(ns + "MainTarget");
        Resource oldRes = merged.createResource(ns + "Old");

        assertThat(merged.contains(oldRes, null, (RDFNode) null)).isFalse();
        assertThat(hasRestriction(merged, branchRenamed, ns + "p", ns + "Other")).isTrue();
        assertThat(hasRestriction(merged, mainTarget, ns + "p", ns + "Other")).isFalse();
        List<String> targetLabels = merged.listObjectsOfProperty(mainTarget, RDFS.label).toList().stream()
            .filter(RDFNode::isLiteral).map(n -> n.asLiteral().getString()).toList();
        assertThat(targetLabels).containsExactly("MainTarget");
    }

    @Test
    void verifiesDocumentProvenanceApplierPendingResetRepeatApplyConflictAndAiProposalHardening() throws Exception {
        String ns = "https://example.org/dt-gov-" + shortId() + "#";
        JsonNode project = createProject("Doc & AI Governance", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();
        addMember(pid, PEER, "MODELER");
        addMember(pid, APPLIER, "MODELER");

        // 1. Document batch: OWNER extracts, PEER accepts -> resets to PENDING (clears decidedBy/decidedAt) -> re-accepts, APPLIER applies
        MockMultipartFile md = new MockMultipartFile(
            "file", "spec.md", "text/markdown",
            "# TurbineUnit\n\nTurbineUnit is defined as a power generation assembly.\n".getBytes(StandardCharsets.UTF_8)
        );
        String docId = json.readTree(mvc.perform(multipart("/api/v1/projects/{id}/documents", pid)
                .file(md).param("title", "Turbine Spec").param("language", "en").header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        JsonNode batch = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String batchId = batch.at("/batch/id").asText();
        String firstCandId = null;
        for (JsonNode c : batch.path("candidates")) {
            if ("CLASS".equals(c.path("candidateType").asText())) {
                firstCandId = c.path("id").asText();
                break;
            }
        }
        assertThat(firstCandId).isNotBlank();

        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", firstCandId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"ACCEPTED\",\"reason\":\"initial accept\"}"))
            .andExpect(status().isOk());

        // Setting decision back to PENDING must clear decidedBy and decidedAt
        JsonNode resetCand = json.readTree(mvc.perform(patch("/api/v1/document-candidates/{id}/decision", firstCandId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"PENDING\",\"reason\":\"re-review\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(resetCand.path("decidedBy").isNull()).isTrue();
        assertThat(resetCand.path("decidedAt").isNull()).isTrue();

        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", firstCandId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"ACCEPTED\",\"reason\":\"final accept\"}"))
            .andExpect(status().isOk());

        // APPLIER applies the batch (200 OK); second apply MUST return 409 Conflict
        JsonNode applyResp = json.readTree(mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId)
                .header("X-Actor-Id", APPLIER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String appliedCsId = applyResp.at("/changeSetId").asText();
        rev = applyResp.at("/resultRevision").asText();

        mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId)
                .header("X-Actor-Id", APPLIER))
            .andExpect(status().isConflict());

        // provenance.ttl MUST emit APPLIER as prov:Agent associated with the applied ChangeSet activity
        String provTtl = mvc.perform(get("/api/v1/document-extraction-batches/{id}/provenance", batchId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Model provModel = parseTurtle(provTtl);
        String provNs = "http://www.w3.org/ns/prov#";
        Resource applierRes = provModel.createResource(APPLIER);
        Resource csRes = provModel.createResource(appliedCsId);
        assertThat(provModel.contains(applierRes, RDF.type, provModel.createResource(provNs + "Agent"))).isTrue();
        assertThat(provModel.contains(csRes, provModel.createProperty(provNs + "wasAssociatedWith"), applierRes)).isTrue();

        // 2. REJECTED AI proposal is terminal (decide, decideBatch, and edit all return 409)
        String rejOps = "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sRejectedOnly\"}]".formatted(ns);
        JsonNode rejProp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"To Reject\",\"instruction\":\"test\",\"model\":\"test\",\"evidence\":[\"urn:doc:1\"],\"operations\":%s}".formatted(rev, rejOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String rejPropId = rejProp.at("/id").asText();
        String rejItemId = rejProp.at("/items/0/id").asText();

        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", rejItemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":false,\"reason\":\"not needed\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("REJECTED"));
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", rejItemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":true,\"reason\":\"try unreject\"}"))
            .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/decisions", rejPropId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"itemIds\":[\"%s\"],\"accepted\":true,\"reason\":\"try batch unreject\"}".formatted(rejItemId)))
            .andExpect(status().isConflict());
        mvc.perform(put("/api/v1/ai-change-proposal-items/{id}", rejItemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"operation\":{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sEdited\"},\"rationale\":\"try edit\"}".formatted(ns)))
            .andExpect(status().isConflict());

        // 3. setAnnotation with undeclared custom predicate blocked on apply (422), while declared AnnotationProperty succeeds (200)
        String badPredOps = """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sAnnotatedCls"},
              {"op":"setAnnotation","iri":"%sAnnotatedCls","predicate":"%sghostNote","value":"hello","language":"en"}
            ]
            """.formatted(ns, ns, ns);
        JsonNode badPredProp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"Ghost Annot Prop\",\"instruction\":\"test\",\"model\":\"test\",\"evidence\":[\"urn:doc:2\"],\"operations\":%s}".formatted(rev, badPredOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/decisions", badPredProp.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"itemIds\":[],\"accepted\":true,\"reason\":\"accept all\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", badPredProp.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        String goodPredOps = """
            [
              {"op":"createEntity","entityType":"AnnotationProperty","iri":"%scustomNote"},
              {"op":"createEntity","entityType":"Class","iri":"%sAnnotatedClsOk"},
              {"op":"setAnnotation","iri":"%sAnnotatedClsOk","predicate":"%scustomNote","value":"valid","language":"en"}
            ]
            """.formatted(ns, ns, ns, ns);
        JsonNode goodPredProp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"Declared Annot Prop\",\"instruction\":\"test\",\"model\":\"test\",\"evidence\":[\"urn:doc:3\"],\"operations\":%s}".formatted(rev, goodPredOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/decisions", goodPredProp.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"itemIds\":[],\"accepted\":true,\"reason\":\"accept all\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", goodPredProp.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
    }

    private ValidationService.ValidationResult validateTurtle(String baseIri, String ttl) {
        Model ont = parseTurtle(ttl);
        ProjectState state = new ProjectState(
            "urn:proj:" + shortId(), "Test", baseIri, "en",
            ont, ModelFactory.createDefaultModel(), "sha256:test", Instant.now()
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

    private static boolean hasRestriction(Model model, Resource subject, String onPropUri, String someValuesUri) {
        for (Statement st : model.listStatements(subject, RDFS.subClassOf, (RDFNode) null).toList()) {
            if (!st.getObject().isAnon()) continue;
            Resource r = st.getObject().asResource();
            if (model.contains(r, RDF.type, OWL2.Restriction)
                && model.contains(r, OWL2.onProperty, model.createResource(onPropUri))
                && model.contains(r, OWL2.someValuesFrom, model.createResource(someValuesUri))) {
                return true;
            }
        }
        return false;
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

    private String commit(String projectId, String baseRevision, String csId, String opsJson) throws Exception {
        String body = """
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"Regression test commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, projectId, baseRevision, OWNER, opsJson);
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
