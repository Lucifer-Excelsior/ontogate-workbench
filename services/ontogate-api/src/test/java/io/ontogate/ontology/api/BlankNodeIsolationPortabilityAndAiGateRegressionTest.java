// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
import org.apache.jena.shacl.vocabulary.SHACLM;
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

import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.validation.ValidationService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/bnode-isolation-portability-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/bnode-isolation-portability-${random.uuid}",
    "ontology.platform.default-governance-tier=PRACTICE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BlankNodeIsolationPortabilityAndAiGateRegressionTest {
    private static final String OWNER = "urn:user:kr-portability-owner";
    private static final String PEER = "urn:user:kr-portability-peer";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ValidationService validation;
    @Autowired ProjectService projects;

    @Test
    void verifiesCrossGraphBlankNodeStandardizationApartAndBlankJsonLdContextRejection() throws Exception {
        String ns = "https://example.org/bnode-iso-" + shortId() + "#";
        String prefixes = """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            """.formatted(ns);

        // 1. Canonicalizer unit check: deep nested owl:intersectionOf trees with distinct leaves
        //    must receive distinct canonical blank-node IDs at every level including the root Restriction.
        String mod1Ttl = prefixes + """
            ex:Target a owl:Class ;
                rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ;
                    owl:someValuesFrom [ a owl:Class ; owl:intersectionOf ( ex:A ex:B ) ] ] .
            """;
        String mod2Ttl = prefixes + """
            ex:Target a owl:Class ;
                rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ;
                    owl:someValuesFrom [ a owl:Class ; owl:intersectionOf ( ex:C ex:D ) ] ] .
            """;
        Model canon1 = RdfCanonicalizer.canonicalizeModel(parseTurtle(mod1Ttl));
        Model canon2 = RdfCanonicalizer.canonicalizeModel(parseTurtle(mod2Ttl));
        Set<String> ids1 = collectBlankNodeLabels(canon1);
        Set<String> ids2 = collectBlankNodeLabels(canon2);
        assertThat(ids1).hasSize(4);
        assertThat(ids2).hasSize(4);
        assertThat(ids1).doesNotContainAnyElementsOf(ids2);

        // standardizeBlankNodesApart remaps every blank node while preserving internal co-references
        Model remapped = RdfCanonicalizer.standardizeBlankNodesApart(canon1);
        assertThat(remapped.isIsomorphicWith(canon1)).isTrue();
        assertThat(collectBlankNodeLabels(remapped)).doesNotContainAnyElementsOf(ids1);

        // 2. End-to-end importRdfModule union preserves 2 distinct OWL Restrictions, 2 SHACL PropertyShapes,
        //    2 ABox blank nodes, and non-forked sh:or rdf:Lists.
        JsonNode pMod = createProject("BlankNode Isolation Module", ns);
        String pidMod = pMod.at("/id").asText();
        String revMod = pMod.at("/revision").asText();
        String baseDecls = prefixes + """
            ex:Target a owl:Class . ex:A a owl:Class . ex:B a owl:Class . ex:C a owl:Class . ex:D a owl:Class .
            ex:Part a owl:NamedIndividual .
            ex:p a owl:ObjectProperty . ex:spec a owl:ObjectProperty . ex:detail a owl:ObjectProperty .
            ex:code a owl:DatatypeProperty .
            """;
        revMod = importTurtle(pidMod, revMod, baseDecls, "MERGE");
        revMod = commit(pidMod, revMod, "urn:cs:bnode-mod1-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", mod1Ttl))));
        revMod = commit(pidMod, revMod, "urn:cs:bnode-mod2-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", mod2Ttl))));

        // Distinct SHACL PropertyShapes and sh:or lists across two separate modules
        String shapeMod1 = prefixes + """
            ex:S a sh:NodeShape ; sh:targetClass ex:Target ;
                sh:property [ sh:path ex:p ; sh:node [ sh:class ex:A ] ] ;
                sh:or ( [ sh:class ex:A ] [ sh:class ex:B ] ) .
            """;
        String shapeMod2 = prefixes + """
            ex:S a sh:NodeShape ; sh:targetClass ex:Target ;
                sh:property [ sh:path ex:p ; sh:node [ sh:class ex:B ] ] ;
                sh:or ( [ sh:class ex:C ] [ sh:class ex:D ] ) .
            """;
        revMod = commit(pidMod, revMod, "urn:cs:bnode-sh1-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", shapeMod1))));
        revMod = commit(pidMod, revMod, "urn:cs:bnode-sh2-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", shapeMod2))));

        // Distinct ABox blank nodes across two separate modules (both distinct leaves and identical anonymous specs)
        String abox1 = prefixes + "ex:Part ex:spec [ ex:detail [ ex:code \"A\" ] ] .";
        String abox2 = prefixes + "ex:Part ex:spec [ ex:detail [ ex:code \"B\" ] ] .";
        revMod = commit(pidMod, revMod, "urn:cs:bnode-abox1-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", abox1))));
        revMod = commit(pidMod, revMod, "urn:cs:bnode-abox2-" + shortId(),
            json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", abox2))));

        ProjectState modState = projects.get(pidMod);
        assertValidRdfListsAndSingleIntersections(modState.ontology());
        assertValidRdfListsAndSingleIntersections(modState.shapes());
        assertThat(modState.ontology().listObjectsOfProperty(
            modState.ontology().createResource(ns + "Target"), RDFS.subClassOf).toList()).hasSize(2);
        assertThat(modState.ontology().listObjectsOfProperty(
            modState.ontology().createResource(ns + "Part"),
            modState.ontology().createProperty(ns + "spec")).toList()).hasSize(2);
        assertThat(modState.shapes().listObjectsOfProperty(
            modState.shapes().createResource(ns + "S"), SHACLM.property).toList()).hasSize(2);
        assertThat(modState.shapes().listObjectsOfProperty(
            modState.shapes().createResource(ns + "S"), SHACLM.or).toList()).hasSize(2);

        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pidMod).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.owlCoherent").value(true));

        // 3. Same cross-graph isolation via POST /projects/{id}/imports (conflictPolicy=MERGE)
        JsonNode pImp = createProject("BlankNode Isolation Import", ns);
        String pidImp = pImp.at("/id").asText();
        String revImp = pImp.at("/revision").asText();
        revImp = importTurtle(pidImp, revImp, baseDecls, "MERGE");
        revImp = importTurtle(pidImp, revImp, mod1Ttl, "MERGE");
        revImp = importTurtle(pidImp, revImp, mod2Ttl, "MERGE");
        revImp = importTurtle(pidImp, revImp, shapeMod1, "MERGE");
        revImp = importTurtle(pidImp, revImp, shapeMod2, "MERGE");
        revImp = importTurtle(pidImp, revImp, prefixes + "ex:Part ex:spec [ ex:code \"SAME\" ] .", "MERGE");
        revImp = importTurtle(pidImp, revImp, prefixes + "ex:Part ex:spec [ ex:code \"SAME\" ] .", "MERGE");

        ProjectState impState = projects.get(pidImp);
        assertValidRdfListsAndSingleIntersections(impState.ontology());
        assertValidRdfListsAndSingleIntersections(impState.shapes());
        assertThat(impState.ontology().listObjectsOfProperty(
            impState.ontology().createResource(ns + "Target"), RDFS.subClassOf).toList()).hasSize(2);
        assertThat(impState.ontology().listObjectsOfProperty(
            impState.ontology().createResource(ns + "Part"),
            impState.ontology().createProperty(ns + "spec")).toList()).hasSize(2);
        assertThat(impState.shapes().listObjectsOfProperty(
            impState.shapes().createResource(ns + "S"), SHACLM.property).toList()).hasSize(2);

        // 4. Blank & whitespace JSON-LD @context strings cleanly rejected (HTTP 422) on both /imports and importRdfModule
        for (String blankJsonLd : List.of(
            "{\"@context\":\"\",\"@id\":\"" + ns + "BlankCtx\",\"@type\":\"http://www.w3.org/2002/07/owl#Class\"}",
            "{\"@context\":\"   \",\"@id\":\"" + ns + "WsCtx\",\"@type\":\"http://www.w3.org/2002/07/owl#Class\"}"
        )) {
            mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=true", pidImp)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "JSONLD", "content", blankJsonLd, "baseRevision", revImp, "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isUnprocessableEntity());
            commitExpect422(pidImp, revImp, "urn:cs:blank-ctx-" + shortId(),
                json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "format", "JSONLD", "turtle", blankJsonLd))));
        }
    }

    @Test
    void verifiesTimeMidnightCanonicalizationAndNonInlinedDoubleFloatCanonicalization() throws Exception {
        // 1. xsd:time canonicalization preserves out-of-day reference-date offsets while normalizing same-day to Z
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("01:00:00+02:00", XSD.time.getURI())).getLiteralLexicalForm())
            .isEqualTo("01:00:00+02:00");
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("01:00:00.500+02:00", XSD.time.getURI())).getLiteralLexicalForm())
            .isEqualTo("01:00:00.5+02:00");
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("23:00:00-02:00", XSD.time.getURI())).getLiteralLexicalForm())
            .isEqualTo("23:00:00-02:00");
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("14:00:00+02:00", XSD.time.getURI())).getLiteralLexicalForm())
            .isEqualTo("12:00:00Z");
        assertThat(RdfCanonicalizer.canonicalizeNode(typedLit("24:00:00+00:00", XSD.time.getURI())).getLiteralLexicalForm())
            .isEqualTo("00:00:00Z");

        // 2. Non-TDB2-inlined xsd:double & xsd:float literals canonicalize identically while preserving -0.0 vs +0.0
        Node bigD1 = RdfCanonicalizer.canonicalizeNode(typedLit("1e100", XSD.xdouble.getURI()));
        Node bigD2 = RdfCanonicalizer.canonicalizeNode(typedLit("1.0E100", XSD.xdouble.getURI()));
        assertThat(bigD1).isEqualTo(bigD2);
        assertThat(bigD1.getLiteralLexicalForm()).isEqualTo("1.0E100");

        Node bigF1 = RdfCanonicalizer.canonicalizeNode(typedLit("1e30", XSD.xfloat.getURI()));
        Node bigF2 = RdfCanonicalizer.canonicalizeNode(typedLit("1.0E30", XSD.xfloat.getURI()));
        assertThat(bigF1).isEqualTo(bigF2);

        Node posZero = RdfCanonicalizer.canonicalizeNode(typedLit("+0.0", XSD.xdouble.getURI()));
        Node negZero = RdfCanonicalizer.canonicalizeNode(typedLit("-0.0", XSD.xdouble.getURI()));
        assertThat(posZero).isNotEqualTo(negZero);

        // 3. End-to-end persistence, export, and SHACL validation for midnight-crossing xsd:time & large xsd:double
        String ns = "https://example.org/time-dbl-" + shortId() + "#";
        String prefixes = """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            """.formatted(ns);

        JsonNode pEarly = createProject("Time Early Valid", ns);
        String pidEarly = pEarly.at("/id").asText();
        importTurtle(pidEarly, pEarly.at("/revision").asText(), prefixes + """
            ex:Event a owl:Class .
            ex:tEarly a owl:DatatypeProperty .
            ex:big a owl:DatatypeProperty .
            ex:e1 a owl:NamedIndividual, ex:Event ;
                ex:tEarly "01:00:00+02:00"^^xsd:time ;
                ex:big "1e100"^^xsd:double , "1.0E100"^^xsd:double .
            ex:EventShape a sh:NodeShape ;
                sh:targetClass ex:Event ;
                sh:property [ sh:path ex:tEarly ; sh:maxInclusive "12:00:00Z"^^xsd:time ] ;
                sh:property [ sh:path ex:big ; sh:maxCount 1 ] .
            """, "MERGE");
        String exportedEarly = mvc.perform(get("/api/v1/projects/{id}/exports", pidEarly)
                .param("format", "TURTLE").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(exportedEarly).contains("01:00:00+02:00").doesNotContain("23:00:00Z");
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pidEarly).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.shaclConforms").value(true));

        JsonNode pLate = createProject("Time Late Violates MaxInclusive", ns);
        String pidLate = pLate.at("/id").asText();
        mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=false", pidLate)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "baseRevision", pLate.at("/revision").asText(), "conflictPolicy", "MERGE",
                    "content", prefixes + """
                        ex:Event a owl:Class .
                        ex:tLate a owl:DatatypeProperty .
                        ex:e2 a owl:NamedIndividual, ex:Event ; ex:tLate "23:00:00-02:00"^^xsd:time .
                        ex:EventShape a sh:NodeShape ;
                            sh:targetClass ex:Event ;
                            sh:property [ sh:path ex:tLate ; sh:maxInclusive "12:00:00Z"^^xsd:time ] .
                        """
                ))))
            .andExpect(status().isCreated());
        String exportedLate = mvc.perform(get("/api/v1/projects/{id}/exports", pidLate)
                .param("format", "TURTLE").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(exportedLate).contains("23:00:00-02:00").doesNotContain("01:00:00Z");
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pidLate).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.shaclConforms").value(false));
    }

    @Test
    void verifiesMalformedDualRestrictionQualifiedCardUnsatLengthOverflowShaclOrderingAndIfpEntailment() {
        String ns = "https://example.org/kr-parity#";
        String prefixes = """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            """.formatted(ns);

        // 1. Dual primary constraints on one owl:Restriction & duplicate owl:intersectionOf/unionOf/oneOf -> INCONSISTENT
        var dualSvfAvf = validateTurtle(ns, prefixes + """
            ex:A a owl:Class . ex:B a owl:Class ; owl:disjointWith ex:A . ex:p a owl:ObjectProperty .
            ex:C a owl:Class ; rdfs:subClassOf [
                a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom ex:A ; owl:allValuesFrom ex:B
            ] .
            """, null);
        assertThat(dualSvfAvf.owlConsistent()).isFalse();
        assertThat(dualSvfAvf.owlReasoningStatus()).isEqualTo("INCONSISTENT");

        var dualSvfHv = validateTurtle(ns, prefixes + """
            ex:A a owl:Class . ex:ind a owl:NamedIndividual . ex:p a owl:ObjectProperty .
            ex:C a owl:Class ; rdfs:subClassOf [
                a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom ex:A ; owl:hasValue ex:ind
            ] .
            """, null);
        assertThat(dualSvfHv.owlConsistent()).isFalse();
        assertThat(dualSvfHv.owlReasoningStatus()).isEqualTo("INCONSISTENT");

        var dupInter = validateTurtle(ns, prefixes + """
            ex:A a owl:Class . ex:B a owl:Class . ex:C a owl:Class . ex:D a owl:Class .
            ex:Bad a owl:Class ; rdfs:subClassOf [
                a owl:Class ; owl:intersectionOf ( ex:A ex:B ) ; owl:intersectionOf ( ex:C ex:D )
            ] .
            """, null);
        assertThat(dupInter.owlConsistent()).isFalse();
        assertThat(dupInter.owlReasoningStatus()).isEqualTo("INCONSISTENT");

        // 2. Unsatisfiable owl:onDataRange on minQualifiedCardinality >= 1 & qualifiedCardinality >= 1 -> INCOHERENT
        for (String cardPred : List.of("owl:minQualifiedCardinality", "owl:qualifiedCardinality")) {
            var badCard = validateTurtle(ns, prefixes + """
                ex:p a owl:DatatypeProperty .
                ex:BadCard a owl:Class ; rdfs:subClassOf [
                    a owl:Restriction ;
                    owl:onProperty ex:p ;
                    %s "1"^^xsd:nonNegativeInteger ;
                    owl:onDataRange [
                        a rdfs:Datatype ;
                        owl:onDatatype xsd:integer ;
                        owl:withRestrictions ( [ xsd:minInclusive 10 ] [ xsd:maxInclusive 5 ] )
                    ]
                ] .
                """.formatted(cardPred), null);
            assertThat(badCard.owlCoherent()).isFalse();
            assertThat(badCard.owlReasoningStatus()).isEqualTo("INCOHERENT");
        }
        // Counter-check: qualifiedCardinality 0 on an empty range remains coherent
        var zeroCard = validateTurtle(ns, prefixes + """
            ex:p a owl:DatatypeProperty .
            ex:ZeroCard a owl:Class ; rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:p ;
                owl:qualifiedCardinality "0"^^xsd:nonNegativeInteger ;
                owl:onDataRange [
                    a rdfs:Datatype ;
                    owl:onDatatype xsd:integer ;
                    owl:withRestrictions ( [ xsd:minInclusive 10 ] [ xsd:maxInclusive 5 ] )
                ]
            ] .
            """, null);
        assertThat(zeroCard.owlConsistent()).isTrue();
        assertThat(zeroCard.owlCoherent()).isTrue();

        // 3. No 32-bit int overflow on xsd:maxLength = 2147483647 inside owl:datatypeComplementOf -> INCOHERENT
        var overflowUnsat = validateTurtle(ns, prefixes + """
            ex:p a owl:DatatypeProperty .
            ex:OverflowUnsat a owl:Class ; rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:p ;
                owl:someValuesFrom [
                    a rdfs:Datatype ;
                    owl:intersectionOf (
                        [ a rdfs:Datatype ; owl:onDatatype xsd:string ; owl:withRestrictions ( [ xsd:maxLength 10 ] ) ]
                        [ a rdfs:Datatype ; owl:datatypeComplementOf [
                            a rdfs:Datatype ; owl:onDatatype xsd:string ; owl:withRestrictions ( [ xsd:maxLength 2147483647 ] )
                        ] ]
                    )
                ]
            ] .
            """, null);
        assertThat(overflowUnsat.owlCoherent()).isFalse();
        assertThat(overflowUnsat.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // 4. sh:lessThan / sh:lessThanOrEquals on indeterminate naive-vs-TZ xsd:time rejects (never local-TZ fallback)
        var indetTimeLt = validateTurtle(ns,
            prefixes + "ex:Item a owl:Class . ex:t1 a owl:DatatypeProperty . ex:t2 a owl:DatatypeProperty . ex:i a owl:NamedIndividual, ex:Item ; ex:t1 \"10:00:00\"^^xsd:time ; ex:t2 \"12:00:00Z\"^^xsd:time .",
            prefixes + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ex:t1 ; sh:lessThan ex:t2 ] .");
        assertThat(indetTimeLt.shaclConforms()).isFalse();

        var indetTimeLte = validateTurtle(ns,
            prefixes + "ex:Item a owl:Class . ex:t1 a owl:DatatypeProperty . ex:t2 a owl:DatatypeProperty . ex:i a owl:NamedIndividual, ex:Item ; ex:t1 \"10:00:00\"^^xsd:time ; ex:t2 \"12:00:00Z\"^^xsd:time .",
            prefixes + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ex:t1 ; sh:lessThanOrEquals ex:t2 ] .");
        assertThat(indetTimeLte.shaclConforms()).isFalse();

        // 5. SPARQL 1.1 incomparable operands (IRIs, BlankNodes, langString, anyURI) fail sh:lessThan and pass sh:not(sh:lessThan)
        String notLtShape = prefixes + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:not [ sh:property [ sh:path ex:p1 ; sh:lessThan ex:p2 ] ] .";
        String directLtShape = prefixes + "ex:S a sh:NodeShape ; sh:targetClass ex:Item ; sh:property [ sh:path ex:p1 ; sh:lessThan ex:p2 ] .";
        for (String data : List.of(
            prefixes + "ex:Item a owl:Class . ex:p1 a owl:ObjectProperty . ex:p2 a owl:ObjectProperty . ex:i a owl:NamedIndividual, ex:Item ; ex:p1 ex:a ; ex:p2 ex:b .",
            prefixes + "ex:Item a owl:Class . ex:i a owl:NamedIndividual, ex:Item ; ex:p1 ex:a ; ex:p2 \"zzz\"^^xsd:string .",
            prefixes + "ex:Item a owl:Class . ex:i a owl:NamedIndividual, ex:Item ; ex:p1 [ ex:k 1 ] ; ex:p2 [ ex:k 2 ] .",
            prefixes + "ex:Item a owl:Class . ex:i a owl:NamedIndividual, ex:Item ; ex:p1 \"abc\"^^xsd:string ; ex:p2 \"def\"@en .",
            prefixes + "ex:Item a owl:Class . ex:i a owl:NamedIndividual, ex:Item ; ex:p1 \"http://a\"^^xsd:anyURI ; ex:p2 \"http://b\"^^xsd:anyURI ."
        )) {
            assertThat(validateTurtle(ns, data, notLtShape).shaclConforms()).isTrue();
            assertThat(validateTurtle(ns, data, directLtShape).shaclConforms()).isFalse();
        }

        // 6. prp-ifp value-space literal equality ("1"^^xsd:integer == "1.0"^^xsd:decimal) entails owl:sameAs for SHACL
        var ifpValEq = validateTurtle(ns, prefixes + """
            ex:Item a owl:Class .
            ex:code a owl:DatatypeProperty, owl:InverseFunctionalProperty .
            ex:tag a owl:DatatypeProperty .
            ex:p1 a owl:NamedIndividual, ex:Item ; ex:code "1"^^xsd:integer ; ex:tag "alpha" .
            ex:p2 a owl:NamedIndividual, ex:Item ; ex:code "1.0"^^xsd:decimal ; ex:tag "beta" .
            """, prefixes + """
            ex:ItemShape a sh:NodeShape ;
                sh:targetNode ex:p1 ;
                sh:property [ sh:path ex:tag ; sh:maxCount 1 ] .
            """);
        assertThat(ifpValEq.shaclConforms()).isFalse();
    }

    @Test
    void verifiesThreeWayMergeLifecycleKeepTargetPrunesEnclosingBlankNodeTreesCleanly() throws Exception {
        String ns = "https://example.org/merge-keep-target-" + shortId() + "#";
        JsonNode project = createProject("ThreeWay Merge Lifecycle KeepTarget", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();
        addMember(pid, PEER, "REVIEWER");

        String prefixes = """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            """.formatted(ns);
        rev = importTurtle(pid, rev, prefixes + """
            ex:Victim a owl:Class ; rdfs:label "Victim"@en .
            ex:Other a owl:Class .
            ex:Holder a owl:Class .
            ex:p a owl:ObjectProperty .
            """, "USE_INCOMING");

        String branchId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"feature/bnode-victim\",\"description\":\"Branch refs Victim\",\"baseRevision\":\"%s\"}".formatted(rev)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();

        String branchTtl = prefixes + """
            ex:Victim rdfs:label "Victim Updated"@en .
            ex:Holder rdfs:subClassOf
                [ a owl:Class ; owl:intersectionOf ( ex:Victim ex:Other ) ] ,
                [ a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom ex:Victim ] ,
                [ a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom ex:Other ] .
            """;
        String branchOps = json.writeValueAsString(List.of(Map.of("op", "importRdfModule", "turtle", branchTtl)));
        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"message\":\"Reference Victim in bnodes\",\"operations\":%s}".formatted(rev, branchOps)))
            .andExpect(status().isCreated());

        // Mainline renames Victim -> VictimRenamed
        commit(pid, rev, "urn:cs:main-rename-" + shortId(),
            "[{\"op\":\"renameIri\",\"iri\":\"%sVictim\",\"newIri\":\"%sVictimRenamed\"}]".formatted(ns, ns));

        JsonNode mr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Lifecycle KeepTarget\",\"description\":\"Prune dropped Victim bnode trees\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andReturn().getResponse().getContentAsString());
        String mrId = mr.at("/id").asText();
        assertThat(mr.at("/evidence/conflicts").size()).isGreaterThanOrEqualTo(1);

        for (JsonNode c : mr.at("/evidence/conflicts")) {
            mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", mrId)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_TARGET\",\"selectedValues\":[],\"rationale\":\"Keep mainline rename\"}"
                        .formatted(c.path("conflictKey").asText())))
                .andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("SUBMITTED"))
            .andExpect(jsonPath("$.evidence.validationStatus").value("passed"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("MERGED"));

        ProjectState mergedState = projects.get(pid);
        assertValidRdfListsAndSingleIntersections(mergedState.ontology());
        // No headless owl:Restriction blank nodes and no residual Victim references
        mergedState.ontology().listSubjectsWithProperty(RDF.type, OWL2.Restriction).forEachRemaining(r -> {
            assertThat(mergedState.ontology().listStatements(r, OWL2.onProperty, (RDFNode) null).toList()).hasSize(1);
            assertThat(mergedState.ontology().listStatements(r, OWL2.someValuesFrom, (RDFNode) null).toList()).hasSize(1);
        });
        assertThat(mergedState.ontology().containsResource(mergedState.ontology().createResource(ns + "Victim"))).isFalse();
        assertThat(mergedState.ontology().containsResource(mergedState.ontology().createResource(ns + "VictimRenamed"))).isTrue();
        // Unrelated blank-node restriction referencing ex:Other survives intact
        assertThat(mergedState.ontology().listObjectsOfProperty(
            mergedState.ontology().createResource(ns + "Holder"), RDFS.subClassOf).toList()).hasSize(1);

        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("passed"))
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.owlCoherent").value(true));
    }

    @Test
    void verifiesAiProposalPreflightApplyParityBuiltinDatatypesShaclRefsAndMultiDomainExtraction() throws Exception {
        String ns = "https://example.org/ai-doc-gate-" + shortId() + "#";
        JsonNode project = createProject("AI & Document Gate Suite", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        rev = importTurtle(pid, rev, """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            ex:Person a owl:Class .
            ex:knownProp a owl:DatatypeProperty .
            ex:Turbine a owl:Class ; owl:disjointWith ex:Sensor .
            ex:Sensor a owl:Class .
            ex:Bearing a owl:Class ; owl:disjointWith ex:Battery .
            ex:Battery a owl:Class .
            """.formatted(ns), "USE_INCOMING");

        // 1. Preflight vs /apply parity across undeclared custom datatype, undeclared OWL entities,
        //    hallucinated xsd: datatypes, and undeclared sh:targetNode / sh:ignoredProperties
        List<String> blockedOpsList = List.of(
            json.writeValueAsString(List.of(Map.of(
                "op", "addShape",
                "shape", Map.of("id", ns + "S1", "targetClass", ns + "Person", "path", ns + "knownProp", "datatype", ns + "UndeclaredCustomDt")
            ))),
            json.writeValueAsString(List.of(Map.of(
                "op", "importRdfModule",
                "turtle", "@prefix ex: <" + ns + "> . @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> . ex:Person rdfs:subClassOf ex:UndeclaredGhostClass ."
            ))),
            json.writeValueAsString(List.of(Map.of(
                "op", "importRdfModule",
                "turtle", "@prefix ex: <" + ns + "> . ex:FakeEntity a ex:FakeNonExistentClass ."
            ))),
            json.writeValueAsString(List.of(Map.of(
                "op", "addShape",
                "shape", Map.of("id", ns + "S2", "targetClass", ns + "Person", "path", ns + "knownProp", "datatype", XSD.NS + "NonExistentFakeType")
            ))),
            json.writeValueAsString(List.of(Map.of(
                "op", "importRdfModule",
                "turtle", "@prefix ex: <" + ns + "> . @prefix sh: <http://www.w3.org/ns/shacl#> . @prefix xsd: <http://www.w3.org/2001/XMLSchema#> . ex:S3 a sh:NodeShape ; sh:targetClass ex:Person ; sh:property [ sh:path ex:knownProp ; sh:datatype xsd:TotallyFakeType ] ."
            ))),
            json.writeValueAsString(List.of(Map.of(
                "op", "importRdfModule",
                "turtle", "@prefix ex: <" + ns + "> . @prefix sh: <http://www.w3.org/ns/shacl#> . ex:S4 a sh:NodeShape ; sh:targetNode ex:UndeclaredGhostInd ; sh:nodeKind sh:IRI ."
            ))),
            json.writeValueAsString(List.of(Map.of(
                "op", "importRdfModule",
                "turtle", "@prefix ex: <" + ns + "> . @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> . @prefix sh: <http://www.w3.org/ns/shacl#> . ex:S5 a sh:NodeShape ; sh:targetClass ex:Person ; sh:closed true ; sh:ignoredProperties ( rdf:type ex:undeclaredProp ) ."
            )))
        );

        for (int i = 0; i < blockedOpsList.size(); i++) {
            String opsJson = blockedOpsList.get(i);
            mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals/preflight", pid)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, opsJson)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applicable").value(false))
                .andExpect(jsonPath("$.blockers[?(@.code == 'UNDECLARED_ENTITY')]").isNotEmpty());

            JsonNode prop = createAiProposal(pid, rev, "Blocked Gate Case " + i, opsJson);
            decideAiItem(prop.at("/items/0/id").asText(), true);
            mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", prop.at("/id").asText())
                    .header("X-Actor-Id", OWNER))
                .andExpect(status().isUnprocessableEntity());
        }

        // Positive control: declared ignoredProperties & standard xsd:string pass both preflight and /apply
        String validClosedShapeOps = json.writeValueAsString(List.of(Map.of(
            "op", "importRdfModule",
            "turtle", """
                @prefix ex: <%s> .
                @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix sh: <http://www.w3.org/ns/shacl#> .
                @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
                ex:ValidClosedShape a sh:NodeShape ;
                    sh:targetClass ex:Person ;
                    sh:closed true ;
                    sh:ignoredProperties ( rdf:type rdfs:label ex:knownProp ) ;
                    sh:property [ sh:path ex:knownProp ; sh:datatype xsd:string ] .
                """.formatted(ns)
        )));
        mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, validClosedShapeOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.blockers.length()").value(0));
        JsonNode validProp = createAiProposal(pid, rev, "Valid Closed Shape", validClosedShapeOps);
        decideAiItem(validProp.at("/items/0/id").asText(), true);
        rev = json.readTree(mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", validProp.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 2. DocumentCandidateService avoids conjunctive multi-domain/multi-range poisoning on shared verbs
        //    while preserving unambiguous single-domain/single-range axioms
        String docText = """
            # Equipment Relations

            Turbine uses Bearing.
            Sensor uses Battery.
            BatteryPack contains CellModule.
            """;
        MockMultipartFile md = new MockMultipartFile("file", "equipment.md", "text/markdown", docText.getBytes(StandardCharsets.UTF_8));
        String docId = json.readTree(mvc.perform(multipart("/api/v1/projects/{id}/documents", pid)
                .file(md).param("title", "Equipment Spec").param("language", "en").header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        JsonNode batch = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String batchId = batch.at("/batch/id").asText();

        boolean sawUses = false;
        boolean sawContainsWithDomainRange = false;
        for (JsonNode cand : batch.path("candidates")) {
            if ("OBJECT_PROPERTY".equals(cand.path("candidateType").asText())) {
                String iri = cand.path("proposedIri").asText();
                String opsStr = cand.path("operations").toString();
                if (iri.endsWith("#uses")) {
                    sawUses = true;
                    assertThat(opsStr).doesNotContain("ObjectPropertyDomain").doesNotContain("ObjectPropertyRange");
                } else if (iri.endsWith("#contains")) {
                    sawContainsWithDomainRange = opsStr.contains("ObjectPropertyDomain") && opsStr.contains("ObjectPropertyRange");
                }
            }
            mvc.perform(patch("/api/v1/document-candidates/{id}/decision", cand.path("id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"decision\":\"ACCEPTED\",\"reason\":\"accept extracted candidate\"}"))
                .andExpect(status().isOk());
        }
        assertThat(sawUses).isTrue();
        assertThat(sawContainsWithDomainRange).isTrue();

        mvc.perform(post("/api/v1/document-extraction-batches/{id}/preflight", batchId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(true));
        rev = json.readTree(mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/resultRevision").asText();

        // Asserting a valid instance fact using ex:uses MUST succeed strict gate and stay globally consistent
        commit(pid, rev, "urn:cs:abox-uses-" + shortId(), """
            [
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%st1"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sb1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%st1","classIri":"%sTurbine"}},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sb1","classIri":"%sBearing"}},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%st1","property":"%suses","object":"%sb1"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, ns));
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.owlCoherent").value(true));
    }

    private static Set<String> collectBlankNodeLabels(Model model) {
        Set<String> labels = new HashSet<>();
        model.listStatements().forEachRemaining(st -> {
            if (st.getSubject().isAnon()) labels.add(st.getSubject().getId().getLabelString());
            if (st.getObject().isAnon()) labels.add(st.getObject().asResource().getId().getLabelString());
        });
        return labels;
    }

    private static void assertValidRdfListsAndSingleIntersections(Model model) {
        Set<Resource> listCells = new HashSet<>();
        model.listSubjectsWithProperty(RDF.first).forEachRemaining(listCells::add);
        model.listSubjectsWithProperty(RDF.rest).forEachRemaining(listCells::add);
        for (Resource cell : listCells) {
            assertThat(model.listStatements(cell, RDF.first, (RDFNode) null).toList()).hasSize(1);
            assertThat(model.listStatements(cell, RDF.rest, (RDFNode) null).toList()).hasSize(1);
        }
        model.listSubjectsWithProperty(OWL2.intersectionOf).forEachRemaining(r ->
            assertThat(model.listStatements(r, OWL2.intersectionOf, (RDFNode) null).toList()).hasSize(1)
        );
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
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"Regression commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, projectId, baseRevision, OWNER, opsJson);
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private void commitExpect422(String projectId, String baseRevision, String csId, String opsJson) throws Exception {
        String body = """
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"Regression reject","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, projectId, baseRevision, OWNER, opsJson);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isUnprocessableEntity());
    }

    private JsonNode createAiProposal(String projectId, String baseRevision, String title, String opsJson) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"%s\",\"instruction\":\"test\",\"model\":\"test\",\"evidence\":[\"urn:doc:gate\"],\"operations\":%s}"
                    .formatted(baseRevision, title, opsJson)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private void decideAiItem(String itemId, boolean accepted) throws Exception {
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", itemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":%s,\"reason\":\"review\"}".formatted(accepted)))
            .andExpect(status().isOk());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
