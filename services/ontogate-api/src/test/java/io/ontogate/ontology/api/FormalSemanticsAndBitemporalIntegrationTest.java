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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/formal-semantics-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/formal-semantics-${random.uuid}",
    "ontology.platform.default-governance-tier=PRACTICE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FormalSemanticsAndBitemporalIntegrationTest {
    private static final String OWNER = "urn:user:formal-semantics-owner";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void preservesPunnedAndBuiltInOntologyHeaderAxiomsDuringOwlValidation() throws Exception {
        // Built-in owl:Thing typed as owl:Ontology with rdfs:subClassOf owl:Nothing must retain its TBox axiom during validation
        String ns = "https://example.org/formal-hdr-" + shortId() + "#";
        JsonNode project = createProject("Header Normalization Soundness", ns);
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // Freshly created project must report OWL 2 DL compliance cleanly
        mvc.perform(get("/api/v1/projects/{id}/owl-expert-profile", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.owl2DlCompliant").value(true))
            .andExpect(jsonPath("$.owl2DlViolationCount").value(0));

        String maliciousHeaderTurtle = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <%s> .
            <%s> a owl:Ontology .
            owl:Thing a owl:Ontology ;
              rdfs:subClassOf owl:Nothing .
            """.formatted(ns, ns);

        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", maliciousHeaderTurtle,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void enforcesShaclClosedSameAsParityDatatypeRestrictionsAllValuesAndHasSelfCompleteness() throws Exception {
        // W3C OWL 2 RL eq-ref sh:closed parity, DataSomeValuesFrom / cls-avf / DataHasValue parity, and owl:hasSelf EL++ completeness
        String ns = "https://example.org/formal-shacl-" + shortId() + "#";
        JsonNode project = createProject("SHACL & EL++ Parity", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // 1. sh:closed true without owl:sameAs in sh:ignoredProperties must fail validation (matching owlrl + pySHACL eq-ref)
        String closedWithoutSameAs = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix ex: <%s> .
            ex:StrictClosed a owl:Class .
            ex:s1 a owl:NamedIndividual , ex:StrictClosed .
            ex:StrictClosedShape a sh:NodeShape ;
              sh:targetClass ex:StrictClosed ;
              sh:closed true ;
              sh:ignoredProperties ( rdf:type ) .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", closedWithoutSameAs,
                    "baseRevision", rev,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 2. DataSomeValuesFrom, cls-avf, owl:hasSelf, owl:rational vs xsd:integer DataHasValue, and W3C hexBinary range parity
        String validEntailmentTurtle = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .

            ex:age a owl:DatatypeProperty .
            ex:ratio a owl:DatatypeProperty .
            ex:digest a owl:DatatypeProperty ; rdfs:range xsd:hexBinary .
            ex:verifies a owl:ObjectProperty .
            ex:hasAuditItem a owl:ObjectProperty .
            ex:ValidAdult a owl:Class ;
              owl:equivalentClass [
                a owl:Restriction ;
                owl:onProperty ex:age ;
                owl:someValuesFrom xsd:nonNegativeInteger
              ] .
            ex:ExactUnit a owl:Class ;
              owl:equivalentClass [
                a owl:Restriction ;
                owl:onProperty ex:ratio ;
                owl:hasValue "1/1"^^owl:rational
              ] .
            ex:SelfVerifier a owl:Class ;
              owl:equivalentClass [
                a owl:Restriction ;
                owl:onProperty ex:verifies ;
                owl:hasSelf "true"^^xsd:boolean
              ] .
            ex:VerifiedItem a owl:Class .
            ex:ItemHolder a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:hasAuditItem ;
                owl:allValuesFrom ex:VerifiedItem
              ] .

            ex:AdultAndSelfShape a sh:NodeShape ;
              sh:targetNode ex:person1 ;
              sh:class ex:ValidAdult , ex:ExactUnit .
            ex:ItemShape a sh:NodeShape ;
              sh:targetNode ex:item1 ;
              sh:class ex:VerifiedItem .

            ex:person1 a owl:NamedIndividual , ex:SelfVerifier , ex:ItemHolder ;
              ex:age "25"^^xsd:integer ;
              ex:ratio "1"^^xsd:integer ;
              ex:digest "0aff"^^xsd:hexBinary ;
              ex:hasAuditItem ex:item1 .
            ex:item1 a owl:NamedIndividual .
            """.formatted(ns);
        JsonNode imp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", validEntailmentTurtle,
                    "baseRevision", rev,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        rev = imp.at("/revision").asText();

        JsonNode val = json.readTree(mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", rev))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        assertThat(val.at("/shaclConforms").asBoolean()).isTrue();
        assertThat(val.at("/owlConsistent").asBoolean()).isTrue();
        assertThat(val.at("/owlCoherent").asBoolean()).isTrue();

        // Pure nominal-free EL++ with owl:hasSelf (no DatatypeProperty) must certify COHERENT_COMPLETE
        String pureElSelfNs = "https://example.org/formal-has-self-" + shortId() + "#";
        JsonNode elProj = createProject("Pure EL HasSelf", pureElSelfNs);
        String elPid = elProj.at("/id").asText();
        String elRev0 = elProj.at("/revision").asText();
        String pureElSelfTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:selfRegulates a owl:ObjectProperty .
            ex:AutonomousUnit a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:selfRegulates ;
                owl:hasSelf "true"^^xsd:boolean
              ] .
            """.formatted(pureElSelfNs);
        mvc.perform(post("/api/v1/projects/{id}/imports", elPid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", pureElSelfTtl,
                    "baseRevision", elRev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", elPid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_COMPLETE"))
            .andExpect(jsonPath("$.owlProfileViolationTotalCount").value(0));
    }

    @Test
    void enforcesDerivedDatatypeLatticeDisjointRangeIncoherencyHasKeyAndNegativeAssertions() throws Exception {
        // W3C OWL 2 datatype map lattice, ill-typed literal rejections, TBox datatype incoherency, and owl:hasKey checks
        String ns = "https://example.org/formal-dt-" + shortId() + "#";
        JsonNode project = createProject("OWL 2 Datatype & Key Gate", ns);
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // 1. Valid derived subtype: "42"^^xsd:integer satisfies rdfs:range xsd:nonNegativeInteger & xsd:decimal
        String validSubtypeTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:count a owl:DatatypeProperty ;
              rdfs:range xsd:nonNegativeInteger , xsd:decimal .
            ex:stampedAt a owl:DatatypeProperty ;
              rdfs:range xsd:dateTimeStamp .
            ex:s1 a owl:NamedIndividual ;
              ex:count "42"^^xsd:integer ;
              ex:stampedAt "2026-06-01T08:00:00Z"^^xsd:dateTime .
            """.formatted(ns);
        JsonNode impOk = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", validSubtypeTtl,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String rev1 = impOk.at("/revision").asText();

        // 2. TBox DataSomeValuesFrom(count, xsd:string) against range xsd:nonNegativeInteger must fail as INCOHERENT
        String incoherentDatatypeClass = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:ImpossibleCounter a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:count ;
                owl:someValuesFrom xsd:string
              ] .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", incoherentDatatypeClass,
                    "baseRevision", rev1,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 3. owl:hasKey + owl:differentFrom clash must fail as INCONSISTENT
        String hasKeyClash = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:KeyedEntity a owl:Class ;
              owl:hasKey ( ex:code ) .
            ex:code a owl:DatatypeProperty .
            ex:k1 a owl:NamedIndividual , ex:KeyedEntity ;
              ex:code "K-001"^^xsd:string ;
              owl:differentFrom ex:k2 .
            ex:k2 a owl:NamedIndividual , ex:KeyedEntity ;
              ex:code "K-001"^^xsd:string .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", hasKeyClash,
                    "baseRevision", rev1,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 4. Valid xsd:NCName literal in xsd:token range must pass while ill-typed literals (owl:real, rdf:PlainLiteral, rdf:XMLLiteral, xsd:NCName) fail with 422
        String validNcName = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:tokenCode a owl:DatatypeProperty ; rdfs:range xsd:token .
            ex:ncOk a owl:NamedIndividual ; ex:tokenCode "validName"^^xsd:NCName .
            """.formatted(ns);
        JsonNode ncOkImp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", validNcName,
                    "baseRevision", rev1,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String rev2 = ncOkImp.at("/revision").asText();
        JsonNode ncVal = json.readTree(mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        assertThat(ncVal.at("/owlConsistent").asBoolean()).isTrue();
        assertThat(ncVal.at("/owlProfileViolations").toString()).doesNotContain("LexicalNotInLexicalSpace");

        for (String illTypedTtl : List.of(
            "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n@prefix ex: <" + ns + "> .\nex:ncBad a owl:NamedIndividual ; ex:tokenCode \"123bad\"^^xsd:NCName .",
            "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix ex: <" + ns + "> .\nex:realProp a owl:DatatypeProperty .\nex:rBad a owl:NamedIndividual ; ex:realProp \"1\"^^owl:real .",
            "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .\n@prefix ex: <" + ns + "> .\nex:plainProp a owl:DatatypeProperty .\nex:pBad a owl:NamedIndividual ; ex:plainProp \"missingAtSign\"^^rdf:PlainLiteral .",
            "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .\n@prefix ex: <" + ns + "> .\nex:xmlProp a owl:DatatypeProperty .\nex:xBad a owl:NamedIndividual ; ex:xmlProp \"<unclosed>\"^^rdf:XMLLiteral ."
        )) {
            mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                    .param("enforceGate", "true")
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE",
                        "content", illTypedTtl,
                        "baseRevision", rev2,
                        "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isUnprocessableEntity());
        }
    }

    @Test
    void splitsDualTypedOwlClassNodeShapesAndCanonicalizesAutomorphicBlankNodesAndDates() throws Exception {
        // Dual-typed owl:Class + sh:NodeShape splitting, 2x2 blank-node cycle canonicalization, timezone/hexBinary normalization, and SHACL syntax error guard
        String ns = "https://example.org/formal-dual-" + shortId() + "#";
        JsonNode project = createProject("Dual Typed Class+NodeShape", ns);
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // Malformed IRI with raw space must fail 422
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "NTRIPLES",
                    "content", "<https://example.org/bad space> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <http://www.w3.org/2002/07/owl#Class> .",
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Malformed SHACL shape syntax must return 422 on gated import (never HTTP 500) and 201 failed on validation-runs
        String malformedShapeTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:BrokenTarget a owl:Class ;
              owl:deprecated "not-a-boolean" .
            ex:BrokenShape a sh:NodeShape ;
              sh:targetClass ex:BrokenTarget ;
              sh:property [
                sh:path ( ) ;
                sh:minCount "bad-int"^^xsd:integer
              ] .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", malformedShapeTtl,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Verify ungated malformed shape + malformed literal still returns 201 failed on validation-runs & 200 on entity detail
        JsonNode badProj = createProject("Malformed Shape Resilience", ns);
        String badPid = badProj.at("/id").asText();
        mvc.perform(post("/api/v1/projects/{id}/imports", badPid)
                .param("enforceGate", "false")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", malformedShapeTtl,
                    "baseRevision", badProj.at("/revision").asText(),
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", badPid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("failed"))
            .andExpect(jsonPath("$.shaclConforms").value(false));
        mvc.perform(get("/api/v1/projects/{id}/entities", badPid)
                .param("iri", ns + "BrokenTarget")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.deprecated").value(false));

        // Dual-typed :Person a owl:Class, sh:NodeShape must preserve TBox hierarchy AND enforce implicit class SHACL shape
        String dualTtlValid = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:Agent a owl:Class .
            ex:email a owl:DatatypeProperty .
            ex:Person a owl:Class , sh:NodeShape ;
              rdfs:subClassOf ex:Agent ;
              sh:property [
                sh:path ex:email ;
                sh:datatype xsd:string ;
                sh:minCount 1
              ] .
            ex:alice a owl:NamedIndividual , ex:Person ;
              ex:email "alice@example.org"^^xsd:string .
            """.formatted(ns);
        JsonNode dualImp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", dualTtlValid,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String rev1 = dualImp.at("/revision").asText();

        // TBox analytics must still see both Agent and Person (2 classes, 1 subClassOf edge)
        mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodeCount").value(2))
            .andExpect(jsonPath("$.edgeCount").value(1));

        // Implicit class target must reject :bob a :Person missing ex:email
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix ex: <" + ns + "> .\nex:bob a owl:NamedIndividual , ex:Person .",
                    "baseRevision", rev1,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Automorphic 2x2 blank-node cycle + equivalent UTC timezone offsets + hexBinary/base64Binary/owl:rational must yield identical sha256 revisions
        JsonNode pA = createProject("Canon Parity", ns);
        JsonNode pB = createProject("Canon Parity", ns);
        String cycleA = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:rel a owl:ObjectProperty .
            ex:ts a owl:DatatypeProperty .
            ex:raw a owl:DatatypeProperty .
            ex:b64 a owl:DatatypeProperty .
            ex:rat a owl:DatatypeProperty .
            ex:anchor a owl:NamedIndividual ;
              ex:ts "2026-06-01T10:00:00+02:00"^^xsd:dateTime ;
              ex:raw "0a0b"^^xsd:hexBinary ;
              ex:b64 "SGk="^^xsd:base64Binary ;
              ex:rat "2/4"^^owl:rational .
            _:a1 ex:rel _:a2 . _:a2 ex:rel _:a1 .
            _:b1 ex:rel _:b2 . _:b2 ex:rel _:b1 .
            """.formatted(ns);
        String cycleB = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:rel a owl:ObjectProperty .
            ex:ts a owl:DatatypeProperty .
            ex:raw a owl:DatatypeProperty .
            ex:b64 a owl:DatatypeProperty .
            ex:rat a owl:DatatypeProperty .
            ex:anchor a owl:NamedIndividual ;
              ex:ts "2026-06-01T08:00:00.000Z"^^xsd:dateTime ;
              ex:raw "0A0B"^^xsd:hexBinary ;
              ex:b64 "S G k ="^^xsd:base64Binary ;
              ex:rat "1/2"^^owl:rational .
            _:z9 ex:rel _:z1 . _:z1 ex:rel _:z9 .
            _:m4 ex:rel _:m2 . _:m2 ex:rel _:m4 .
            """.formatted(ns);
        String revA = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pA.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", cycleA, "baseRevision", pA.at("/revision").asText(), "conflictPolicy", "MERGE"))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        String revB = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pB.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("format", "TURTLE", "content", cycleB, "baseRevision", pB.at("/revision").asText(), "conflictPolicy", "MERGE"))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        assertThat(revA).isEqualTo(revB);
    }

    @Test
    void enforcesBiTemporalIfpAsymmetricRenameHistoryRestoreReleaseCutoffAndVocabElCleanliness() throws Exception {
        // Bi-temporal IFP/Functional windows, same-changeset window+rename rewriting, post-approval backfill release blocking, and vocabulary OWL 2 EL hygiene
        String ns = "https://example.org/formal-bt-" + shortId() + "#";
        String xsdString = "http://www.w3.org/2001/XMLSchema#string";
        JsonNode project = createProject("Bi-Temporal Formal Suite", ns);
        String pid = project.at("/id").asText();
        String rev0 = project.at("/revision").asText();

        // 0. Removing primary owl:Ontology header must be rejected with 422
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:del-hdr-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-01T00:00:00Z","message":"Attempt ontology header deletion","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"deleteEntity","iri":"%s"}
                    ]}
                    """.formatted(shortId(), pid, rev0, OWNER, ns)))
            .andExpect(status().isUnprocessableEntity());

        // 1. InverseFunctionalProperty disjoint historical windows (Q1: emp1->badge1, Q2: emp2->badge1) succeed; overlapping window fails
        String rev1 = commit(pid, rev0, "urn:changeset:ifp-q1-" + shortId(), """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sEmployee"},
              {"op":"createEntity","entityType":"Class","iri":"%sBadge"},
              {"op":"createEntity","entityType":"ObjectProperty","iri":"%sassignedBadge"},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%sassignedBadge","characteristic":"http://www.w3.org/2002/07/owl#InverseFunctionalProperty"}},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%semp1"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%semp2"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sbadge1"},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%semp1","property":"%sassignedBadge","object":"%sbadge1","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-04-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%semp1","property":"%sstatus","value":"Q1","datatype":"%s","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-04-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, ns, xsdString));

        // Disjoint Q2 reassignment of badge1 to emp2 + Q2 status on emp1 (evicting Q1 from snapshot while keeping Q1 in timeline!)
        String rev2 = commit(pid, rev1, "urn:changeset:ifp-q2-" + shortId(), """
            [
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%semp2","property":"%sassignedBadge","object":"%sbadge1","validFrom":"2026-04-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%semp1","property":"%sstatus","value":"Q2","datatype":"%s","validFrom":"2026-04-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, xsdString));

        // Overlapping IFP reassignment in [Feb, May) must fail with 422!
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:ifp-overlap-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-02-01T00:00:00Z","message":"Overlapping IFP","source":{"kind":"human","actorId":"%s"},"operations":[
                      {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%semp2","property":"%sassignedBadge","object":"%sbadge1","validFrom":"2026-02-01T00:00:00Z","validUntil":"2026-03-15T00:00:00Z"}}
                    ]}
                    """.formatted(shortId(), pid, rev2, OWNER, ns, ns, ns)))
            .andExpect(status().isUnprocessableEntity());

        // 2. renameIri(emp1 -> emp1Renamed) in Commit 3 must migrate BOTH active Q2 AND snapshot-evicted bounded Q1!
        String rev3 = commit(pid, rev2, "urn:changeset:rename-hist-" + shortId(), """
            [{"op":"renameIri","iri":"%semp1","newIri":"%semp1Renamed"}]
            """.formatted(ns, ns));
        JsonNode q1State = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER)
                .param("validAt", "2026-02-15T00:00:00Z"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
        assertThat(q1State.at("/facts").toString())
            .contains(ns + "emp1Renamed")
            .doesNotContain("\"" + ns + "emp1\"");

        // 2b. Single ChangeSet combining windowed addAxiom + renameIri must record the window under the renamed IRI
        String rev4 = commit(pid, rev3, "urn:changeset:win-and-rename-" + shortId(), """
            [
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%stempEmp"},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%stempEmp","property":"%sstatus","value":"TEMP_Q3","datatype":"%s","validFrom":"2026-07-01T00:00:00Z","validUntil":"2026-10-01T00:00:00Z"}},
              {"op":"renameIri","iri":"%stempEmp","newIri":"%sfinalEmp"}
            ]
            """.formatted(ns, ns, ns, xsdString, ns, ns));
        JsonNode q3State = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER)
                .param("validAt", "2026-08-15T00:00:00Z"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
        assertThat(q3State.at("/facts").toString())
            .contains(ns + "finalEmp")
            .contains("TEMP_Q3")
            .doesNotContain("\"" + ns + "tempEmp\"");

        // 3. Restore back to rev1, then approve & release rev1 — Release ZIP timeline.ttl must include post-restore recorded_at!
        JsonNode restored = json.readTree(mvc.perform(post("/api/v1/projects/{id}/restores", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetRevision", rev1, "expectedRevision", rev4, "reason", "Restore to Q1"))))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
        assertThat(restored.at("/revision").asText()).isEqualTo(rev1);

        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", rev1))))
            .andExpect(status().isCreated());
        String reviewId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", rev1))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("decision", "approve", "reason", "Post-restore release check"))))
            .andExpect(status().isOk());
        String releaseId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/releases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", "1.0.0", "reviewId", reviewId))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/releaseId").asText();

        byte[] zipBytes = mvc.perform(get("/api/v1/releases/{id}/package", releaseId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray();
        Map<String, String> entries = unzipText(zipBytes);
        assertThat(entries.get("timeline.ttl")).contains("BiTemporalFact").contains("Q1");

        // 3b. Post-approval historical backfill on the reviewed revision must block release with 422
        Thread.sleep(15);
        commit(pid, rev1, "urn:changeset:post-approval-backfill-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%semp1","property":"%sstatus","value":"Q0_BACKFILL","datatype":"%s","validFrom":"2025-10-01T00:00:00Z","validUntil":"2026-01-01T00:00:00Z"}}]
            """.formatted(ns, ns, xsdString));
        mvc.perform(post("/api/v1/projects/{id}/releases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", "1.0.1", "reviewId", reviewId))))
            .andExpect(status().isUnprocessableEntity());

        // 4. vocab/ontogate-bitemporal.ttl must report 0 OWL2ELProfile structural declaration/reserved-IRI violations
        Path vocabPath = Path.of("../../vocab/ontogate-bitemporal.ttl").normalize();
        if (Files.exists(vocabPath)) {
            String vocabTtl = Files.readString(vocabPath, StandardCharsets.UTF_8);
            JsonNode vocabProj = createProject("BiTemporal Vocab Audit", "https://w3id.org/ontogate-workbench/ns/bitemporal#");
            String vPid = vocabProj.at("/id").asText();
            mvc.perform(post("/api/v1/projects/{id}/imports", vPid)
                    .param("enforceGate", "true")
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE",
                        "content", vocabTtl,
                        "baseRevision", vocabProj.at("/revision").asText(),
                        "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isCreated());
            JsonNode vocabVal = json.readTree(mvc.perform(post("/api/v1/projects/{id}/validation-runs", vPid)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
            assertThat(vocabVal.at("/owlConsistent").asBoolean()).isTrue();
            assertThat(vocabVal.at("/owlCoherent").asBoolean()).isTrue();
            assertThat(vocabVal.at("/owlProfileViolations").toString())
                .doesNotContain("UseOfReservedVocabularyForClassIRI")
                .doesNotContain("UseOfUndeclaredClass")
                .doesNotContain("UseOfUndeclaredAnnotationProperty");
        }
    }

    @Test
    void enforcesFormalSemanticsDualTypingMergeCollisionUndoAndBranchMergeSoD() throws Exception {
        // 1. Nested DataSomeValuesFrom, contradictory multi-range, invalid owl:rational, owl:inverseOf clashes, and OWL 2 DL §11.1 non-simple property restriction
        String ns1 = "https://example.org/formal-dt-adv-" + shortId() + "#";
        JsonNode p1 = createProject("Nested Datatype & Property Characteristics", ns1);
        String pid1 = p1.at("/id").asText();
        String rev1 = p1.at("/revision").asText();

        String nestedDataSvfTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:p a owl:DatatypeProperty ; rdfs:range xsd:integer .
            ex:r a owl:ObjectProperty .
            ex:Outer a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:r ;
                owl:someValuesFrom [
                  a owl:Restriction ;
                  owl:onProperty ex:p ;
                  owl:someValuesFrom xsd:string
                ]
              ] .
            """.formatted(ns1);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", nestedDataSvfTtl, "baseRevision", rev1, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        String multiRangeContradictionTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:badProp a owl:DatatypeProperty ; rdfs:range xsd:integer , xsd:gYear .
            ex:BadHolder a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:badProp ;
                owl:someValuesFrom xsd:integer
              ] .
            """.formatted(ns1);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", multiRangeContradictionTtl, "baseRevision", rev1, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        String invalidRationalTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <%s> .
            ex:ratio a owl:DatatypeProperty .
            ex:n1 a owl:NamedIndividual ; ex:ratio "1/0"^^owl:rational .
            """.formatted(ns1);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", invalidRationalTtl, "baseRevision", rev1, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        String inverseFunctionalClashTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <%s> .
            ex:hasOwner a owl:ObjectProperty , owl:FunctionalProperty .
            ex:owns a owl:ObjectProperty ; owl:inverseOf ex:hasOwner .
            ex:asset1 a owl:NamedIndividual ; ex:hasOwner ex:alice .
            ex:alice a owl:NamedIndividual .
            ex:bob a owl:NamedIndividual ; ex:owns ex:asset1 .
            """.formatted(ns1);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", inverseFunctionalClashTtl, "baseRevision", rev1, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        String nonSimpleTransitiveAsymTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix ex: <%s> .
            ex:strictOrder a owl:ObjectProperty , owl:TransitiveProperty , owl:AsymmetricProperty .
            """.formatted(ns1);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid1)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", nonSimpleTransitiveAsymTtl, "baseRevision", rev1, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 2. Dual-typed FunctionalProperty + sh:PropertyShape keeps owl:FunctionalProperty in ontology
        String ns2 = "https://example.org/formal-dual-func-" + shortId() + "#";
        JsonNode p2 = createProject("Dual Functional PropertyShape", ns2);
        String pid2 = p2.at("/id").asText();
        String rev2 = p2.at("/revision").asText();

        String dualFuncPropTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:Item a owl:Class .
            ex:code a owl:FunctionalProperty , sh:PropertyShape ;
              sh:path ex:code ;
              sh:minCount 1 .
            ex:ItemShape a sh:NodeShape ;
              sh:targetClass ex:Item ;
              sh:property ex:code .
            ex:item1 a owl:NamedIndividual , ex:Item ;
              ex:code "C-01"^^xsd:string .
            """.formatted(ns2);
        JsonNode dualImp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid2)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", dualFuncPropTtl, "baseRevision", rev2, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String rev2b = dualImp.at("/revision").asText();

        String duplicateFuncValTtl = """
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            ex:item1 ex:code "C-02"^^xsd:string .
            """.formatted(ns2);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid2)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", duplicateFuncValTtl, "baseRevision", rev2b, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 3. mergeEntity introducing a FunctionalProperty collision MUST be blocked with 422
        String ns3 = "https://example.org/formal-merge-" + shortId() + "#";
        JsonNode p3 = createProject("Merge Functional Collision", ns3);
        String pid3 = p3.at("/id").asText();
        String rev3 = p3.at("/revision").asText();
        String rev3a = commit(pid3, rev3, "urn:changeset:merge-setup-" + shortId(), """
            [
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"http://www.w3.org/2002/07/owl#FunctionalProperty"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%se1"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%se2"},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%se1","property":"%sstatus","value":"ACTIVE"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%se2","property":"%sstatus","value":"ARCHIVED"}}
            ]
            """.formatted(ns3, ns3, ns3, ns3, ns3, ns3, ns3, ns3));
        mvc.perform(post("/api/v1/projects/{id}/changesets", pid3)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"specVersion":"0.1","id":"urn:changeset:merge-collide-%s","projectId":"%s","baseRevision":"%s",
                     "createdAt":"2026-06-01T00:00:00Z","message":"Merge conflicting entities","source":{"kind":"human","actorId":"%s"},
                     "operations":[{"op":"mergeEntity","iri":"%se1","targetIri":"%se2"}]}
                    """.formatted(shortId(), pid3, rev3a, OWNER, ns3, ns3)))
            .andExpect(status().isUnprocessableEntity());

        // 4. DocumentCandidateService.undo() restores previous proposedIri & label and does not oscillate on double-undo
        String ns4 = "https://example.org/formal-doc-" + shortId() + "#";
        JsonNode p4 = createProject("Doc Candidate Undo", ns4);
        String pid4 = p4.at("/id").asText();
        String md = "# PumpUnit\n\nPumpUnit is defined as a fluid transfer assembly.\n";
        JsonNode uploaded = json.readTree(mvc.perform(multipart("/api/v1/projects/{id}/documents", pid4)
                .file(new MockMultipartFile("file", "pump.md", "text/markdown", md.getBytes(StandardCharsets.UTF_8)))
                .param("title", "Pump Spec")
                .param("language", "en")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String docId = uploaded.at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        JsonNode batch = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        JsonNode classCandidate = null;
        for (JsonNode c : batch.path("candidates")) {
            if ("CLASS".equals(c.path("candidateType").asText())) {
                classCandidate = c;
                break;
            }
        }
        assertThat(classCandidate).isNotNull();
        String candId = classCandidate.at("/id").asText();
        String origIri = classCandidate.at("/proposedIri").asText();
        String origLabel = classCandidate.at("/label").asText();
        String renamedIri = ns4 + "RenamedPumpUnit";

        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", candId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "decision", "ACCEPTED",
                    "reason", "Rename IRI",
                    "label", "Renamed Pump Unit",
                    "proposedIri", renamedIri
                ))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.proposedIri").value(renamedIri))
            .andExpect(jsonPath("$.label").value("Renamed Pump Unit"));

        mvc.perform(post("/api/v1/document-candidates/{id}/undo", candId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.decision").value("PENDING"))
            .andExpect(jsonPath("$.proposedIri").value(origIri))
            .andExpect(jsonPath("$.label").value(origLabel));

        // Second consecutive undo must fail with 422 instead of oscillating back to ACCEPTED
        mvc.perform(post("/api/v1/document-candidates/{id}/undo", candId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // 5. Branch commit author cannot approve post-merge Review or TermReviewBatch in STANDARD tier
        String ns5 = "https://example.org/formal-sod-" + shortId() + "#";
        String author = "urn:user:branch-author";
        String merger = "urn:user:branch-merger";
        JsonNode p5 = json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "name", "Branch Merge SoD",
                    "baseIri", ns5,
                    "defaultLanguage", "en",
                    "governanceTier", "STANDARD"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String pid5 = p5.at("/id").asText();
        String rev5 = p5.at("/revision").asText();
        mvc.perform(post("/api/v1/projects/{id}/members", pid5)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("actorId", author, "displayName", "Branch Author", "roles", List.of("MODELER", "REVIEWER")))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/members", pid5)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("actorId", merger, "displayName", "Branch Merger", "roles", List.of("MODELER", "REVIEWER")))))
            .andExpect(status().isCreated());

        JsonNode branch = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid5)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("name", "feature/sod-check", "description", "SoD test", "baseRevision", rev5))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String branchId = branch.at("/id").asText();

        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId)
                .header("X-Actor-Id", author).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","message":"Author adds SodConcept","operations":[
                      {"op":"createEntity","entityType":"Class","iri":"%sSodConcept"},
                      {"op":"setAnnotation","iri":"%sSodConcept","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"SoD Concept","language":"en"}
                    ]}
                    """.formatted(rev5, ns5, ns5)))
            .andExpect(status().isCreated());

        JsonNode mr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branchId)
                .header("X-Actor-Id", merger).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "Merge SodConcept", "description", "SoD MR"))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String mrId = mr.at("/id").asText();
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mrId).header("X-Actor-Id", merger))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mrId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("approved", true, "note", "Owner approves MR"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("APPROVED"));
        JsonNode merged = json.readTree(mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", mrId)
                .header("X-Actor-Id", merger))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("MERGED"))
            .andReturn().getResponse().getContentAsString());
        String mergedRev = merged.at("/resultRevision").asText();

        // Branch author (NOT merger, NOT review submitter) MUST be blocked from approving project-level Review (422)
        JsonNode revObj = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid5)
                .header("X-Actor-Id", merger).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", mergedRev))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String reviewId = revObj.at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("X-Actor-Id", author).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("decision", "approve", "reason", "Author self-approval bypass attempt"))))
            .andExpect(status().isUnprocessableEntity());

        // Branch author MUST also be blocked from approving TermReviewBatch for mergedRev (403)
        JsonNode trb = json.readTree(mvc.perform(post("/api/v1/projects/{id}/term-review-batches", pid5)
                .header("X-Actor-Id", merger).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "name", "SoD Term Batch",
                    "description", "Check branch author lineage",
                    "revision", mergedRev,
                    "termIris", List.of(ns5 + "SodConcept")
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String trbId = trb.at("/id").asText();
        mvc.perform(post("/api/v1/term-review-batches/{id}/submission", trbId).header("X-Actor-Id", merger))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/term-review-batches/{id}/decision", trbId)
                .header("X-Actor-Id", author).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("approved", true, "note", "Author self-approval attempt"))))
            .andExpect(status().isForbidden());

        // Independent reviewer (OWNER) can approve cleanly
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("decision", "approve", "reason", "Independent approval"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("approved"));
    }

    @Test
    void handlesUntypedShaclNumericFacetsPlainLiteralCaseAndTiedTimestampCyclicRestores() throws Exception {
        String ns = "https://example.org/residual-" + shortId() + "#";
        JsonNode solWrap = json.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "name", "Cyclic Restore And SHACL Syntax Check",
                    "summary", "Verify untyped SHACL facet 422, PlainLiteral lowercase lang, and monotonic commit_seq restores",
                    "businessGoal", "Guarantee cyclic restore mapping fidelity under tied timestamps",
                    "baseIri", ns,
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE",
                    "capabilityQuestions", List.of(Map.of("question", "Are cyclic restores exact?", "acceptanceCriteria", "Mappings track class renames"))
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String solutionId = solWrap.at("/solution/id").asText();
        String pid = solWrap.at("/solution/ontologyProjectId").asText();
        String rev0 = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // 1. Untyped string literal on sh:minCount throws Jena RDFDataException -> must return clean 422 (never 500)
        String untypedShacl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix ex: <%s> .
            ex:Node a owl:Class .
            ex:NodeShape a sh:NodeShape ;
              sh:targetClass ex:Node ;
              sh:property [ sh:path ex:code ; sh:minCount "abc" ] .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", untypedShacl,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 2. rdf:PlainLiteral language tags must be lowercase per W3C rdf:PlainLiteral §3.1
        String upperPlainLiteral = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix ex: <%s> .
            ex:TagProp a owl:DatatypeProperty .
            ex:Item a owl:Class .
            ex:item1 a owl:NamedIndividual , ex:Item ;
              ex:TagProp "hello@EN"^^rdf:PlainLiteral .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE",
                    "content", upperPlainLiteral,
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // 3. Cyclic R1(Alpha) -> R2(Beta) -> R3(Gamma) -> R1(Alpha) with tied createdAt & out-of-order IDs
        String fixedTs = "2026-06-01T00:00:00Z";
        String rev1 = commitWithTs(pid, rev0, "urn:cs:03-init-" + shortId(), fixedTs,
            "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"" + ns + "Alpha\"}]");
        JsonNode resource = json.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", solutionId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "name", "Mock Feed",
                    "resourceType", "API",
                    "connectionMode", "MOCK",
                    "endpoint", "mock://cyclic/feed",
                    "description", "Mock source for mapping rewrite test",
                    "mockPayload", "[{\"id\":\"1\"}]"
                ))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/solutions/{sid}/mappings", solutionId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "resourceId", resource.at("/id").asText(),
                    "sourceSelector", "$.id",
                    "targetIri", ns + "Alpha",
                    "transformExpression", "identity"
                ))))
            .andExpect(status().isCreated());

        String rev2 = commitWithTs(pid, rev1, "urn:cs:01-a2b-" + shortId(), fixedTs,
            "[{\"op\":\"renameIri\",\"iri\":\"" + ns + "Alpha\",\"newIri\":\"" + ns + "Beta\"}]");
        String rev3 = commitWithTs(pid, rev2, "urn:cs:04-b2g-" + shortId(), fixedTs,
            "[{\"op\":\"renameIri\",\"iri\":\"" + ns + "Beta\",\"newIri\":\"" + ns + "Gamma\"}]");
        String rev4 = commitWithTs(pid, rev3, "urn:cs:02-g2a-" + shortId(), fixedTs,
            "[{\"op\":\"renameIri\",\"iri\":\"" + ns + "Gamma\",\"newIri\":\"" + ns + "Alpha\"}]");
        assertThat(rev4).isEqualTo(rev1);

        // Restore R1 -> R2 -> R3 -> R1 and assert mapping targetIri tracks [Beta, Gamma, Alpha]
        mvc.perform(post("/api/v1/projects/{id}/restores", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetRevision", rev2, "expectedRevision", rev4, "reason", "Restore Beta"))))
            .andExpect(status().isOk());
        mvc.perform(get("/api/v1/solutions/{sid}", solutionId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mappings[0].targetIri").value(ns + "Beta"));

        mvc.perform(post("/api/v1/projects/{id}/restores", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetRevision", rev3, "expectedRevision", rev2, "reason", "Restore Gamma"))))
            .andExpect(status().isOk());
        mvc.perform(get("/api/v1/solutions/{sid}", solutionId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mappings[0].targetIri").value(ns + "Gamma"));

        mvc.perform(post("/api/v1/projects/{id}/restores", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetRevision", rev1, "expectedRevision", rev3, "reason", "Restore Alpha"))))
            .andExpect(status().isOk());
        mvc.perform(get("/api/v1/solutions/{sid}", solutionId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mappings[0].targetIri").value(ns + "Alpha"));
    }

    @Test
    void enforcesBinaryDisjointnessFunctionalDataFacetsShaclParityGraphAndAnalytics() throws Exception {
        String ns = "https://example.org/formal-bin-" + shortId() + "#";
        String prefixes = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .
            """.formatted(ns);

        // Binary range: rdfs:range xsd:base64Binary + xsd:hexBinary literal must fail as INCONSISTENT (422)
        JsonNode pBinRange = createProject("Binary Range", ns);
        String binRangeBad = prefixes + """
            ex:digest a owl:DatatypeProperty ; rdfs:range xsd:base64Binary .
            ex:x a owl:NamedIndividual ; ex:digest "0aff"^^xsd:hexBinary .
            """;
        mvc.perform(post("/api/v1/projects/{id}/imports", pBinRange.at("/id").asText())
                .param("enforceGate", "true").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", binRangeBad, "baseRevision", pBinRange.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Binary intersection: owl:intersectionOf (xsd:hexBinary xsd:base64Binary) makes class unsatisfiable (INCOHERENT)
        JsonNode pBinInter = createProject("Binary Intersection", ns);
        String binInterBad = prefixes + """
            ex:p a owl:DatatypeProperty .
            ex:BadBin a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:p ;
                owl:someValuesFrom [
                  a rdfs:Datatype ;
                  owl:intersectionOf ( xsd:hexBinary xsd:base64Binary )
                ]
              ] .
            """;
        mvc.perform(post("/api/v1/projects/{id}/imports", pBinInter.at("/id").asText())
                .param("enforceGate", "false").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", binInterBad, "baseRevision", pBinInter.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pBinInter.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("INCOHERENT"));

        // Binary NPA: NegativePropertyAssertion with hexBinary vs asserted base64Binary stays consistent
        JsonNode pBinNpa = createProject("Binary NPA Consistent", ns);
        String binNpaOk = prefixes + """
            ex:p a owl:DatatypeProperty .
            ex:x a owl:NamedIndividual ;
              ex:p "q/8="^^xsd:base64Binary ;
              ex:p "SGk="^^xsd:base64Binary .
            [ a owl:NegativePropertyAssertion ;
              owl:sourceIndividual ex:x ;
              owl:assertionProperty ex:p ;
              owl:targetValue "0aff"^^xsd:hexBinary ] .
            [ a owl:NegativePropertyAssertion ;
              owl:sourceIndividual ex:x ;
              owl:assertionProperty ex:p ;
              owl:targetValue "4869"^^xsd:hexBinary ] .
            """;
        mvc.perform(post("/api/v1/projects/{id}/imports", pBinNpa.at("/id").asText())
                .param("enforceGate", "true").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", binNpaOk, "baseRevision", pBinNpa.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pBinNpa.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlConsistent").value(true))
            .andExpect(jsonPath("$.owlCoherent").value(true));

        // FunctionalDataProperty ABox direct clash, owl:hasKey merged clash, and TBox unsatisfiability
        for (String inconsistentTtl : List.of(
            prefixes + "ex:age a owl:DatatypeProperty, owl:FunctionalProperty .\nex:alice a owl:NamedIndividual ; ex:age 25 , 30 .",
            prefixes + "ex:Person a owl:Class ; owl:hasKey ( ex:ssn ) .\nex:ssn a owl:DatatypeProperty .\nex:age a owl:DatatypeProperty, owl:FunctionalProperty .\nex:a a owl:NamedIndividual, ex:Person ; ex:ssn \"123\" ; ex:age 20 .\nex:b a owl:NamedIndividual, ex:Person ; ex:ssn \"123\" ; ex:age 30 .",
            prefixes + "ex:p a owl:DatatypeProperty ; rdfs:range [ a rdfs:Datatype ; owl:onDatatype rdf:PlainLiteral ; owl:withRestrictions ( [ rdf:langRange \"en\" ] ) ] .\nex:x a owl:NamedIndividual ; ex:p \"bonjour\"@fr .",
            prefixes + "ex:r a owl:ObjectProperty, owl:ReflexiveProperty .\nex:p a owl:ObjectProperty .\nex:x ex:p ex:y .\n[ a owl:NegativePropertyAssertion ; owl:sourceIndividual ex:x ; owl:assertionProperty ex:r ; owl:targetIndividual ex:x ] .",
            prefixes + "ex:p a owl:DatatypeProperty ; rdfs:range xsd:integer .\nex:q a owl:DatatypeProperty .\nex:p owl:sameAs ex:q .\nex:x a owl:NamedIndividual ; ex:q \"not-an-int\" ."
        )) {
            JsonNode p = createProject("Inconsistent Gate", ns);
            mvc.perform(post("/api/v1/projects/{id}/imports", p.at("/id").asText())
                    .param("enforceGate", "true").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE", "content", inconsistentTtl, "baseRevision", p.at("/revision").asText(), "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isUnprocessableEntity());
            mvc.perform(post("/api/v1/projects/{id}/imports", p.at("/id").asText())
                    .param("enforceGate", "false").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE", "content", inconsistentTtl, "baseRevision", p.at("/revision").asText(), "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isCreated());
            mvc.perform(post("/api/v1/projects/{id}/validation-runs", p.at("/id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.owlReasoningStatus").value("INCONSISTENT"));
        }

        // TBox functional data clash, xsd:date contradictory facets, and langRange/NaN TBox incoherency
        for (String incoherentTtl : List.of(
            prefixes + "ex:p a owl:DatatypeProperty, owl:FunctionalProperty .\nex:Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom xsd:integer ] , [ a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom xsd:string ] .",
            prefixes + "ex:d a owl:DatatypeProperty .\nex:Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:d ; owl:someValuesFrom [ a rdfs:Datatype ; owl:onDatatype xsd:date ; owl:withRestrictions ( [ xsd:minInclusive \"2026-06-01Z\"^^xsd:date ] [ xsd:maxInclusive \"2025-01-01Z\"^^xsd:date ] ) ] ] .",
            prefixes + "ex:p a owl:DatatypeProperty .\nex:Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:p ; owl:someValuesFrom [ a rdfs:Datatype ; owl:intersectionOf ( [ a rdfs:Datatype ; owl:onDatatype rdf:PlainLiteral ; owl:withRestrictions ( [ rdf:langRange \"en\" ] ) ] [ a rdfs:Datatype ; owl:onDatatype rdf:PlainLiteral ; owl:withRestrictions ( [ rdf:langRange \"fr\" ] ) ] ) ] ] .",
            prefixes + "ex:v a owl:DatatypeProperty .\nex:Bad a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:v ; owl:someValuesFrom [ a rdfs:Datatype ; owl:onDatatype xsd:double ; owl:withRestrictions ( [ xsd:minInclusive \"NaN\"^^xsd:double ] ) ] ] ."
        )) {
            JsonNode p = createProject("Incoherent Gate", ns);
            mvc.perform(post("/api/v1/projects/{id}/imports", p.at("/id").asText())
                    .param("enforceGate", "true").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE", "content", incoherentTtl, "baseRevision", p.at("/revision").asText(), "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isUnprocessableEntity());
            mvc.perform(post("/api/v1/projects/{id}/imports", p.at("/id").asText())
                    .param("enforceGate", "false").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE", "content", incoherentTtl, "baseRevision", p.at("/revision").asText(), "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isCreated());
            mvc.perform(post("/api/v1/projects/{id}/validation-runs", p.at("/id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.owlReasoningStatus").value("INCOHERENT"));
        }

        // Valid xsd:date facet must return 201 COHERENT_INCOMPLETE (never ValidationExecutionException)
        JsonNode pDateOk = createProject("Date Facet Valid", ns);
        String validDateFacetTtl = prefixes + """
            ex:d a owl:DatatypeProperty .
            ex:Good a owl:Class ;
              rdfs:subClassOf [
                a owl:Restriction ;
                owl:onProperty ex:d ;
                owl:someValuesFrom [
                  a rdfs:Datatype ;
                  owl:onDatatype xsd:date ;
                  owl:withRestrictions (
                    [ xsd:minInclusive "2025-01-01"^^xsd:date ]
                    [ xsd:maxInclusive "2026-06-01"^^xsd:date ]
                  )
                ]
              ] .
            """;
        mvc.perform(post("/api/v1/projects/{id}/imports", pDateOk.at("/id").asText())
                .param("enforceGate", "true").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", validDateFacetTtl, "baseRevision", pDateOk.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pDateOk.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.owlReasoningStatus").value("COHERENT_INCOMPLETE"));

        // SHACL entailment parity: scm-dom1/2, cls-maxc2, and blank-node faceted owl:onDatatype SVF
        for (String shaclFailTtl : List.of(
            prefixes + "ex:Parent a owl:Class .\nex:Child a owl:Class ; rdfs:subClassOf ex:Parent .\nex:p a owl:ObjectProperty ; rdfs:domain ex:Child .\nex:PShape a sh:NodeShape ; sh:targetNode ex:p ; sh:property [ sh:path rdfs:domain ; sh:maxCount 1 ] .",
            prefixes + "ex:A a owl:Class .\nex:superP a owl:ObjectProperty ; rdfs:domain ex:A .\nex:subP a owl:ObjectProperty ; rdfs:subPropertyOf ex:superP .\nex:SubPShape a sh:NodeShape ; sh:targetNode ex:subP ; sh:closed true ; sh:ignoredProperties ( rdf:type rdfs:subPropertyOf owl:equivalentProperty owl:sameAs ) .",
            prefixes + "ex:C a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty ex:hasPart ; owl:maxCardinality \"1\"^^xsd:nonNegativeInteger ] .\nex:hasPart a owl:ObjectProperty .\nex:tag a owl:DatatypeProperty .\nex:x a owl:NamedIndividual, ex:C ; ex:hasPart ex:y1, ex:y2 .\nex:y1 a owl:NamedIndividual ; ex:tag \"one\" .\nex:y2 a owl:NamedIndividual ; ex:tag \"two\" .\nex:YShape a sh:NodeShape ; sh:targetNode ex:y1 ; sh:property [ sh:path ex:tag ; sh:maxCount 1 ] ."
        )) {
            JsonNode p = createProject("SHACL Parity Fail", ns);
            mvc.perform(post("/api/v1/projects/{id}/imports", p.at("/id").asText())
                    .param("enforceGate", "false").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                        "format", "TURTLE", "content", shaclFailTtl, "baseRevision", p.at("/revision").asText(), "conflictPolicy", "MERGE"
                    ))))
                .andExpect(status().isCreated());
            mvc.perform(post("/api/v1/projects/{id}/validation-runs", p.at("/id").asText())
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shaclConforms").value(false));
        }

        JsonNode pSvfBlank = createProject("Blank Datatype SVF", ns);
        String svfBlankTtl = prefixes + """
            ex:Adult a owl:Class ;
              owl:equivalentClass [
                a owl:Restriction ;
                owl:onProperty ex:age ;
                owl:someValuesFrom [
                  a rdfs:Datatype ;
                  owl:onDatatype xsd:integer ;
                  owl:withRestrictions ( [ xsd:minInclusive 18 ] )
                ]
              ] .
            ex:age a owl:DatatypeProperty .
            ex:p1 a owl:NamedIndividual ; ex:age 25 .
            ex:AdultShape a sh:NodeShape ;
              sh:targetNode ex:p1 ;
              sh:class ex:Adult .
            """;
        mvc.perform(post("/api/v1/projects/{id}/imports", pSvfBlank.at("/id").asText())
                .param("enforceGate", "true").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", svfBlankTtl, "baseRevision", pSvfBlank.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/validation-runs", pSvfBlank.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.shaclConforms").value(true));

        // /graph equivalentClass & onClass edges + /entities targetNode/targetSubjectsOf/targetObjectsOf & analytics
        JsonNode pGr = createProject("Graph Entities Analytics", ns);
        String grTtl = prefixes + """
            ex:A a owl:Class ;
              owl:disjointWith ex:B ;
              owl:equivalentClass [ a owl:Restriction ; owl:onProperty ex:rel ; owl:someValuesFrom ex:B ] .
            ex:B a owl:Class ;
              rdfs:subClassOf ex:Hub1 , ex:Hub2 , [ a owl:Restriction ; owl:onProperty ex:rel ; owl:qualifiedCardinality "1"^^xsd:nonNegativeInteger ; owl:onClass ex:C ] .
            ex:C a owl:Class .
            ex:D a owl:Class .
            ex:Hub1 a owl:Class .
            ex:Hub2 a owl:Class .
            ex:SubA a owl:Class ;
              rdfs:subClassOf ex:Hub1 , ex:Hub2 , _:mid .
            _:mid a owl:Restriction ; owl:onProperty ex:rel ; owl:someValuesFrom ex:C ; rdfs:subClassOf ex:A .
            ex:rel a owl:ObjectProperty .
            ex:symP a owl:SymmetricProperty ; rdfs:domain ex:C ; rdfs:range ex:D .
            ex:alice a owl:NamedIndividual, ex:A .
            ex:AliceShape a sh:NodeShape ; sh:targetNode ex:alice ; sh:property [ sh:path ex:rel ; sh:minCount 0 ] .
            ex:RelSubjShape a sh:NodeShape ; sh:targetSubjectsOf ex:rel ; sh:class ex:A .
            ex:RelObjShape a sh:NodeShape ; sh:targetObjectsOf ex:rel ; sh:class ex:B .
            """;
        mvc.perform(post("/api/v1/projects/{id}/imports", pGr.at("/id").asText())
                .param("enforceGate", "false").header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", grTtl, "baseRevision", pGr.at("/revision").asText(), "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        JsonNode graph = json.readTree(mvc.perform(get("/api/v1/projects/{id}/graph", pGr.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        boolean hasEquivEdge = false;
        boolean hasOnClassEdge = false;
        for (JsonNode edge : graph.at("/edges")) {
            String src = edge.at("/source").asText();
            String tgt = edge.at("/target").asText();
            String pred = edge.at("/predicate").asText();
            if ((ns + "A").equals(src) && (ns + "B").equals(tgt) && (ns + "rel").equals(pred)) hasEquivEdge = true;
            if ((ns + "B").equals(src) && (ns + "C").equals(tgt) && (ns + "rel").equals(pred)) hasOnClassEdge = true;
        }
        assertThat(hasEquivEdge).isTrue();
        assertThat(hasOnClassEdge).isTrue();
        JsonNode aliceEnt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/entities", pGr.at("/id").asText())
                .param("iri", ns + "alice").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(aliceEnt.at("/shapes")).hasSize(1);
        JsonNode relEnt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/entities", pGr.at("/id").asText())
                .param("iri", ns + "rel").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(relEnt.at("/shapes")).hasSize(2);
        JsonNode analytics = json.readTree(mvc.perform(get("/api/v1/projects/{id}/graph-analytics", pGr.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        boolean dHasEdge = false;
        for (JsonNode c : analytics.at("/centrality")) {
            if ((ns + "D").equals(c.at("/iri").asText()) && c.at("/degree").asInt() >= 1) {
                dHasEdge = true;
            }
        }
        assertThat(dHasEdge).isTrue();
        for (JsonNode s : analytics.at("/linkSuggestions")) {
            String pair = s.at("/fromIri").asText() + "|" + s.at("/toIri").asText();
            assertThat(pair).isNotEqualTo(ns + "B|" + ns + "SubA");
            assertThat(pair).isNotEqualTo(ns + "SubA|" + ns + "B");
        }
    }

    private String commitWithTs(String pid, String baseRev, String csId, String createdAt, String opsJson) throws Exception {
        String body = """
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"%s","message":"Cyclic commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, pid, baseRev, createdAt, OWNER, opsJson);
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private JsonNode createProject(String name, String baseIri) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "name", name,
                    "baseIri", baseIri,
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
    }

    private String commit(String pid, String baseRev, String csId, String opsJson) throws Exception {
        String body = """
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-01T00:00:00Z","message":"Semantic commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, pid, baseRev, OWNER, opsJson);
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private static Map<String, String> unzipText(byte[] bytes) throws Exception {
        Map<String, String> out = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                out.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
