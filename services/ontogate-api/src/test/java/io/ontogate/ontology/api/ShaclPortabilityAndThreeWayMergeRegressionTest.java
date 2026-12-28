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

import io.ontogate.ontology.analytics.GraphAnalyticsService;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.validation.OwlDatatypeSemantics;
import io.ontogate.ontology.validation.ValidationService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/shacl-portability-merge-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/shacl-portability-merge-${random.uuid}",
    "ontology.platform.default-governance-tier=PRACTICE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ShaclPortabilityAndThreeWayMergeRegressionTest {
    private static final String OWNER = "urn:user:shacl-merge-owner";
    private static final String PEER = "urn:user:shacl-merge-peer";
    private static final String XSD_STRING = XSD.xstring.getURI();

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ValidationService validation;
    @Autowired OntologyImportService ontologyImports;

    @Test
    void verifiesDatatypeComplementSatisfiabilitySignedZeroSemanticsShaclPathSyntaxAndFunctionalSubpropertyAnalytics() {
        String ns = "https://example.org/shacl-kr#";

        // Satisfiable datatype complement over intersection MUST remain consistent & coherent
        var nonPosIntWitness = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :p a owl:DatatypeProperty .
            :C a owl:Class ;
                rdfs:subClassOf [
                    a owl:Restriction ;
                    owl:onProperty :p ;
                    owl:someValuesFrom [
                        a rdfs:Datatype ;
                        owl:intersectionOf (
                            xsd:integer
                            [ a rdfs:Datatype ; owl:datatypeComplementOf [
                                a rdfs:Datatype ; owl:intersectionOf ( xsd:integer xsd:positiveInteger )
                            ] ]
                        )
                    ]
                ] .
            :x a owl:NamedIndividual, :C ; :p "0"^^xsd:integer .
            """.formatted(ns), null);
        assertThat(nonPosIntWitness.owlConsistent()).isTrue();
        assertThat(nonPosIntWitness.owlCoherent()).isTrue();

        var notLitAndInt = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :p a owl:DatatypeProperty .
            :NonInt a owl:Class ;
                rdfs:subClassOf [
                    a owl:Restriction ;
                    owl:onProperty :p ;
                    owl:someValuesFrom [
                        a rdfs:Datatype ;
                        owl:datatypeComplementOf [
                            a rdfs:Datatype ; owl:intersectionOf ( rdfs:Literal xsd:integer )
                        ]
                    ]
                ] .
            :x a owl:NamedIndividual, :NonInt ; :p "hello"^^xsd:string .
            """.formatted(ns), null);
        assertThat(notLitAndInt.owlConsistent()).isTrue();
        assertThat(notLitAndInt.owlCoherent()).isTrue();

        var unsatPosSubset = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :p a owl:DatatypeProperty .
            :Empty a owl:Class ;
                rdfs:subClassOf [
                    a owl:Restriction ;
                    owl:onProperty :p ;
                    owl:someValuesFrom [
                        a rdfs:Datatype ;
                        owl:intersectionOf (
                            xsd:positiveInteger
                            [ a rdfs:Datatype ; owl:datatypeComplementOf [
                                a rdfs:Datatype ; owl:intersectionOf ( xsd:integer xsd:nonNegativeInteger )
                            ] ]
                        )
                    ]
                ] .
            """.formatted(ns), null);
        assertThat(unsatPosSubset.owlCoherent()).isFalse();
        assertThat(unsatPosSubset.owlReasoningStatus()).isEqualTo("INCOHERENT");

        // OWL 2 §4.2 +0.0 vs -0.0 distinct in identity, equal in ordered facets/SHACL
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("+0.0", XSD.xdouble.getURI()), typedLit("-0.0", XSD.xdouble.getURI())
        )).isFalse();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("+0.0", XSD.xfloat.getURI()), typedLit("-0.0", XSD.xfloat.getURI())
        )).isFalse();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("+0.0", XSD.decimal.getURI()), typedLit("-0.0", XSD.decimal.getURI())
        )).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("2026-01-01Z", XSD.date.getURI()), typedLit("2026-01-01+00:00", XSD.date.getURI())
        )).isTrue();
        assertThat(OwlDatatypeSemantics.areLiteralsValueEqual(
            typedLit("2026-01-01Z", XSD.date.getURI()), typedLit("2026-01-01", XSD.date.getURI())
        )).isFalse();

        var negSignedZero = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :d a owl:DatatypeProperty .
            :a a owl:NamedIndividual ; :d "-0.0"^^xsd:double .
            [ a owl:NegativePropertyAssertion ;
              owl:sourceIndividual :a ;
              owl:assertionProperty :d ;
              owl:targetValue "+0.0"^^xsd:double ] .
            """.formatted(ns), null);
        assertThat(negSignedZero.owlConsistent()).isTrue();
        assertThat(negSignedZero.owlReasoningStatus()).isEqualTo("COHERENT_INCOMPLETE");

        var funcSignedZero = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :d a owl:DatatypeProperty, owl:FunctionalProperty .
            :a a owl:NamedIndividual ; :d "+0.0"^^xsd:double , "-0.0"^^xsd:double .
            """.formatted(ns), null);
        assertThat(funcSignedZero.owlConsistent()).isFalse();

        var orderedSignedZero = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :C a owl:Class .
            :d a owl:DatatypeProperty ;
                rdfs:range [ a rdfs:Datatype ; owl:onDatatype xsd:double ;
                    owl:withRestrictions ( [ xsd:minInclusive "+0.0"^^xsd:double ] ) ] .
            :a a owl:NamedIndividual, :C ; :d "-0.0"^^xsd:double .
            """.formatted(ns), """
            @prefix : <%s> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            :S a sh:NodeShape ; sh:targetClass :C ;
                sh:property [ sh:path :d ; sh:minInclusive "+0.0"^^xsd:double ] .
            """.formatted(ns));
        assertThat(orderedSignedZero.owlConsistent()).withFailMessage(() -> "OWL diagnostics: " + orderedSignedZero.owlDiagnostics()).isTrue();
        assertThat(orderedSignedZero.shaclConforms()).withFailMessage(() -> "SHACL issues: " + orderedSignedZero.issues()).isTrue();

        // Exclusive signed-zero SHACL ordering (minExclusive -0.0 on +0.0 & maxExclusive +0.0 on -0.0 for double & float)
        for (String[] spec : new String[][] {
            {"double", "+0.0", "minExclusive", "-0.0"},
            {"double", "-0.0", "maxExclusive", "+0.0"},
            {"float", "+0.0", "minExclusive", "-0.0"},
            {"float", "-0.0", "maxExclusive", "+0.0"}
        }) {
            var excl = validateTurtle(ns, """
                @prefix : <%s> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
                :C a owl:Class .
                :d a owl:DatatypeProperty .
                :a a owl:NamedIndividual, :C ; :d "%s"^^xsd:%s .
                """.formatted(ns, spec[1], spec[0]), """
                @prefix : <%s> .
                @prefix sh: <http://www.w3.org/ns/shacl#> .
                @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
                :S a sh:NodeShape ; sh:targetClass :C ;
                    sh:property [ sh:path :d ; sh:%s "%s"^^xsd:%s ] .
                """.formatted(ns, spec[2], spec[3], spec[0]));
            assertThat(excl.shaclConforms())
                .withFailMessage("Expected sh:%s %s^^xsd:%s to reject %s^^xsd:%s", spec[2], spec[3], spec[0], spec[1], spec[0])
                .isFalse();
        }

        // Malformed SHACL tail rdf:rest hybrid path & URI complex path rejected
        var badTailRest = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :C a owl:Class .
            :p1 a owl:ObjectProperty .
            :p2 a owl:ObjectProperty .
            :p3 a owl:ObjectProperty .
            """.formatted(ns), """
            @prefix : <%s> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :BadShape a sh:NodeShape ; sh:targetClass :C ;
                sh:property [
                    sh:path [ rdf:first :p1 ; rdf:rest [ rdf:first :p2 ; rdf:rest rdf:nil ; sh:inversePath :p3 ] ] ;
                    sh:minCount 0
                ] .
            """.formatted(ns));
        assertThat(badTailRest.shaclConforms()).isFalse();

        var badUriComplexPath = validateTurtle(ns, """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :C a owl:Class .
            :p1 a owl:ObjectProperty .
            """.formatted(ns), """
            @prefix : <%s> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :NamedComplexPath sh:inversePath :p1 .
            :BadShape a sh:NodeShape ; sh:targetClass :C ;
                sh:property [ sh:path :NamedComplexPath ; sh:minCount 0 ] .
            """.formatted(ns));
        assertThat(badUriComplexPath.shaclConforms()).isFalse();

        // Plain rdf:Property subproperty of domainless owl:FunctionalProperty projects TBox edge
        Model analyticsOnt = parseTurtle("""
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            :A a owl:Class .
            :B a owl:Class .
            :parent a owl:FunctionalProperty .
            :child a rdf:Property ; rdfs:subPropertyOf :parent ; rdfs:domain :A ; rdfs:range :B .
            """.formatted(ns));
        GraphAnalyticsService.AnalyticsView view = GraphAnalyticsService.computeAnalytics(analyticsOnt, "en");
        assertThat(view.edgeCount()).isEqualTo(1);
    }

    @Test
    void verifiesThreeWayMergeBlankNodeRestrictionUndoOnMergeEntityVsRenameIriKeepBranch() throws Exception {
        String ns = "https://example.org/shacl-merge-" + shortId() + "#";
        JsonNode project = createProject("Blank-Node 3-Way Merge", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();
        addMember(pid, PEER, "REVIEWER");

        // Blank-node restriction: ex:Other rdfs:subClassOf [ owl:Restriction ; owl:onProperty :rel ; owl:someValuesFrom :Source ]
        String baseTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            :BaseParent a owl:Class .
            :Source a owl:Class ; rdfs:label "Source"@en .
            :Target a owl:Class ; rdfs:label "Target"@en .
            :rel a owl:ObjectProperty .
            :Other a owl:Class ;
                rdfs:subClassOf :BaseParent , [
                    a owl:Restriction ;
                    owl:onProperty :rel ;
                    owl:someValuesFrom :Source
                ] .
            """.formatted(ns);
        rev = importTurtle(pid, rev, baseTtl, "USE_INCOMING");

        String branchId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"feature/rename-source\",\"description\":\"Rename Source\",\"baseRevision\":\"%s\"}".formatted(rev)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();

        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","message":"Rename Source to Renamed","operations":[
                      {"op":"renameIri","iri":"%sSource","newIri":"%sRenamed"}
                    ]}
                    """.formatted(rev, ns, ns)))
            .andExpect(status().isCreated());

        // Mainline merges :Source -> :Target (rewriting inside :Other's blank-node restriction!)
        commit(pid, rev, "urn:changeset:shacl-main-merge-" + shortId(), """
            [{"op":"mergeEntity","iri":"%sSource","targetIri":"%sTarget"}]
            """.formatted(ns, ns));

        JsonNode mr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Keep Renamed\",\"description\":\"Undo mainline mergeEntity\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andReturn().getResponse().getContentAsString());
        String mrId = mr.at("/id").asText();

        // Resolve ALL reported conflicts (LIFECYCLE + ONTOLOGY slot) with KEEP_BRANCH
        for (JsonNode c : mr.at("/evidence/conflicts")) {
            String conflictKey = c.path("conflictKey").asText();
            mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", mrId)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_BRANCH\",\"selectedValues\":[],\"rationale\":\"Keep branch rename\"}".formatted(conflictKey)))
                .andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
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
        Resource otherRes = merged.createResource(ns + "Other");
        Resource baseParent = merged.createResource(ns + "BaseParent");
        Resource targetRes = merged.createResource(ns + "Target");

        assertThat(merged.contains(otherRes, RDFS.subClassOf, baseParent)).isTrue();
        assertThat(countRestrictions(merged, otherRes, ns + "rel", ns + "Renamed")).isEqualTo(1);
        assertThat(countRestrictions(merged, otherRes, ns + "rel", ns + "Target")).isZero();
        assertThat(merged.listStatements(null, null, targetRes).toList().stream()
            .filter(st -> st.getSubject().isAnon()).count()).isZero();

        // Also verify non-renamed KEEP_BRANCH (branch edits :Source2 label without renaming; mainline merges :Source2 -> :Target2)
        String ns2 = "https://example.org/shacl-merge-norename-" + shortId() + "#";
        JsonNode p2 = createProject("Blank-Node Keep Source", ns2);
        String pid2 = p2.at("/id").asText();
        String rev2 = p2.at("/revision").asText();
        addMember(pid2, PEER, "REVIEWER");
        String baseTtl2 = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            :Source2 a owl:Class ; rdfs:label "Source2"@en .
            :Target2 a owl:Class ; rdfs:label "Target2"@en .
            :rel a owl:ObjectProperty .
            :Other2 a owl:Class ;
                rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :rel ; owl:someValuesFrom :Source2 ] .
            """.formatted(ns2);
        rev2 = importTurtle(pid2, rev2, baseTtl2, "USE_INCOMING");
        String branchId2 = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-branches", pid2)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"feature/edit-source2\",\"description\":\"Edit Source2 label\",\"baseRevision\":\"%s\"}".formatted(rev2)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId2)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"baseRevision":"%s","message":"Update Source2 label","operations":[
                      {"op":"setAnnotation","iri":"%sSource2","predicate":"%s","value":"Source2 Updated","language":"en"}
                    ]}
                    """.formatted(rev2, ns2, RDFS.label.getURI())))
            .andExpect(status().isCreated());
        commit(pid2, rev2, "urn:changeset:shacl-main-merge2-" + shortId(), """
            [{"op":"mergeEntity","iri":"%sSource2","targetIri":"%sTarget2"}]
            """.formatted(ns2, ns2));
        JsonNode mr2 = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{id}/merge-requests", branchId2)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Keep Source2\",\"description\":\"Undo mergeEntity without rename\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("BLOCKED"))
            .andReturn().getResponse().getContentAsString());
        String mrId2 = mr2.at("/id").asText();
        for (JsonNode c : mr2.at("/evidence/conflicts")) {
            mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", mrId2)
                    .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_BRANCH\",\"selectedValues\":[],\"rationale\":\"Keep Source2\"}".formatted(c.path("conflictKey").asText())))
                .andExpect(status().isOk());
        }
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", mrId2).header("X-Actor-Id", OWNER)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", mrId2)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved\"}")).andExpect(status().isOk());
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", mrId2).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"));
        String mergedTtl2 = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid2).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/turtle").asText();
        Model merged2 = parseTurtle(mergedTtl2);
        assertThat(countRestrictions(merged2, merged2.createResource(ns2 + "Other2"), ns2 + "rel", ns2 + "Source2")).isEqualTo(1);
        assertThat(countRestrictions(merged2, merged2.createResource(ns2 + "Other2"), ns2 + "rel", ns2 + "Target2")).isZero();
    }

    @Test
    void verifiesBitemporalAsymmetricSameAsBackfillCrossDatatypeStateAtPerAxiomKeysAndImportPreflightPolicy() throws Exception {
        String ns = "https://example.org/shacl-bt-" + shortId() + "#";
        JsonNode project = createProject("Temporal & Mutator", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // Per-axiom.type key validation rejects extraneous datatype/subject on SubClassOf
        String badSubClass = """
            {"baseRevision":"%s","operations":[
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sA","superClass":"%sB","datatype":"%s","subject":"%si1"}}
            ]}
            """.formatted(rev, ns, ns, XSD_STRING, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(badSubClass))
            .andExpect(status().isUnprocessableEntity());

        // Seed ontology for preflight policy, asymmetric sameAs backfill, and cross-datatype stateAt checks
        String seedTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            :Person a owl:Class .
            :manages a owl:ObjectProperty, owl:AsymmetricProperty .
            :score a owl:DatatypeProperty .
            :funcTag a owl:DatatypeProperty, owl:FunctionalProperty .
            :a a owl:NamedIndividual, :Person ; owl:sameAs :aAlias ; :funcTag "old" .
            :aAlias a owl:NamedIndividual, :Person .
            :b a owl:NamedIndividual, :Person .
            """.formatted(ns);
        rev = importTurtle(pid, rev, seedTtl, "USE_INCOMING");

        // Preflight with USE_INCOMING resolves functional conflict on candidate preview (no OWL/characteristic errors)
        String incomingFuncTtl = """
            @prefix : <%s> .
            :a :funcTag "new" .
            """.formatted(ns);
        OntologyImportService.ImportPreflight useIncomingPreflight = ontologyImports.preflight(
            pid, "TURTLE", incomingFuncTtl, "USE_INCOMING", new Actor(OWNER, OWNER)
        );
        assertThat(useIncomingPreflight.valid()).isTrue();
        assertThat(useIncomingPreflight.conflicts().stream()
            .noneMatch(c -> "OWL_2_EL_CONSISTENCY".equals(c.predicate())
                || OWL2.FunctionalProperty.getURI().equals(c.predicate()))).isTrue();

        // AsymmetricProperty + owl:sameAs reverse historical backfill succeeds on disjoint intervals
        rev = commit(pid, rev, "urn:changeset:shacl-asym-later-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sb","property":"%smanages","object":"%saAlias","validFrom":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));
        rev = commit(pid, rev, "urn:changeset:shacl-asym-backfill-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%smanages","object":"%sb","validFrom":"2025-01-01T00:00:00Z","validUntil":"2026-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, ns));

        // Overlapping backfill MUST still fail with 422
        String overlappingBody = """
            {"specVersion":"0.1","id":"urn:changeset:shacl-asym-overlap-%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"overlap","source":{"kind":"human","actorId":"%s"},"operations":[
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sa","property":"%smanages","object":"%sb","validFrom":"2026-01-01T00:00:00Z","validUntil":"2026-07-01T00:00:00Z"}}
            ]}
            """.formatted(shortId(), pid, rev, OWNER, ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(overlappingBody))
            .andExpect(status().isUnprocessableEntity());

        // stateAt preserves distinct cross-datatype terms ("1"^^xsd:integer + "1"^^xsd:int) while collapsing "01"^^xsd:integer
        rev = commit(pid, rev, "urn:changeset:shacl-crossdt-" + shortId(), """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa","property":"%sscore","value":"1","datatype":"%s","validFrom":"2025-01-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa","property":"%sscore","value":"01","datatype":"%s","validFrom":"2025-02-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa","property":"%sscore","value":"1","datatype":"%s","validFrom":"2025-01-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, XSD.integer.getURI(), ns, ns, XSD.integer.getURI(), ns, ns, XSD.xint.getURI()));

        JsonNode stateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER).param("validAt", "2026-01-01T00:00:00Z"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> scoreDatatypes = new java.util.ArrayList<>();
        for (JsonNode fact : stateAt.path("facts")) {
            if ((ns + "a").equals(fact.path("subject").asText())
                && (ns + "score").equals(fact.path("predicate").asText())) {
                scoreDatatypes.add(fact.path("objectDatatype").asText());
            }
        }
        assertThat(scoreDatatypes).containsExactlyInAnyOrder(XSD.integer.getURI(), XSD.xint.getURI());

        // Sequential separate ChangeSets (same-window AND overlapping different validFrom) must preserve both datatypes
        rev = commit(pid, rev, "urn:changeset:shacl-seq-dt1-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sb","property":"%sscore","value":"1","datatype":"%s","validFrom":"2026-01-01T00:00:00Z"}}]
            """.formatted(ns, ns, XSD.integer.getURI()));
        rev = commit(pid, rev, "urn:changeset:shacl-seq-dt2-" + shortId(), """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sb","property":"%sscore","value":"1","datatype":"%s","validFrom":"2026-02-01T00:00:00Z"}}]
            """.formatted(ns, ns, XSD.xint.getURI()));
        JsonNode seqStateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER).param("validAt", "2026-03-01T00:00:00Z"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> bScoreDatatypes = new java.util.ArrayList<>();
        for (JsonNode fact : seqStateAt.path("facts")) {
            if ((ns + "b").equals(fact.path("subject").asText())
                && (ns + "score").equals(fact.path("predicate").asText())) {
                bScoreDatatypes.add(fact.path("objectDatatype").asText());
            }
        }
        assertThat(bScoreDatatypes).containsExactlyInAnyOrder(XSD.integer.getURI(), XSD.xint.getURI());

        // Removing ONLY "1"^^xsd:int (window-scoped) on non-functional :score MUST leave "1"^^xsd:integer intact
        rev = commit(pid, rev, "urn:changeset:shacl-seq-rm-int-" + shortId(), """
            [{"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sb","property":"%sscore","value":"1","datatype":"%s","validFrom":"2026-02-01T00:00:00Z"}}]
            """.formatted(ns, ns, XSD.xint.getURI()));
        JsonNode afterRmStateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER).param("validAt", "2026-03-01T00:00:00Z"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> afterRmDatatypes = new java.util.ArrayList<>();
        for (JsonNode fact : afterRmStateAt.path("facts")) {
            if ((ns + "b").equals(fact.path("subject").asText())
                && (ns + "score").equals(fact.path("predicate").asText())) {
                afterRmDatatypes.add(fact.path("objectDatatype").asText());
            }
        }
        assertThat(afterRmDatatypes).containsExactly(XSD.integer.getURI());

        // Unscoped removeAxiom for ONLY "1"^^xsd:int on :a MUST leave "1"^^xsd:integer intact
        rev = commit(pid, rev, "urn:changeset:shacl-unscoped-rm-int-" + shortId(), """
            [{"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa","property":"%sscore","value":"1","datatype":"%s"}}]
            """.formatted(ns, ns, XSD.xint.getURI()));
        JsonNode afterUnscopedRmStateAt = json.readTree(mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .header("X-Actor-Id", OWNER).param("validAt", "2026-01-01T00:00:00Z"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> aAfterRmDatatypes = new java.util.ArrayList<>();
        for (JsonNode fact : afterUnscopedRmStateAt.path("facts")) {
            if ((ns + "a").equals(fact.path("subject").asText())
                && (ns + "score").equals(fact.path("predicate").asText())) {
                aAfterRmDatatypes.add(fact.path("objectDatatype").asText());
            }
        }
        assertThat(aAfterRmDatatypes).containsExactly(XSD.integer.getURI());

        // Importing an IRI-headed SHACL sequence path MUST fail strict import gate (422)
        String seqHeadIriTtl = """
            @prefix : <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :SeqC a owl:Class .
            :pSeq a owl:ObjectProperty .
            :qSeq a owl:ObjectProperty .
            :SeqHead rdf:first :pSeq ; rdf:rest ( :qSeq ) .
            :SeqHeadShape a sh:NodeShape ; sh:targetClass :SeqC ;
                sh:property [ sh:path :SeqHead ; sh:maxCount 1 ] .
            """.formatted(ns);
        String seqImportBody = json.writeValueAsString(java.util.Map.of(
            "format", "TURTLE", "content", seqHeadIriTtl, "baseRevision", rev, "conflictPolicy", "MERGE"
        ));
        mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(seqImportBody))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void verifiesCherryPickUndeclaredPropertyAndHighViolationCountGates() throws Exception {
        String ns = "https://example.org/shacl-gate-" + shortId() + "#";
        JsonNode project = createProject("Cherry-Pick Gates", ns);
        String pid = project.at("/id").asText();
        String rev = project.at("/revision").asText();

        // Seed 60 owl:allValuesFrom axioms (> MAX_PROFILE_VIOLATIONS = 50) + Anchor class + NamedIndividuals
        StringBuilder sb = new StringBuilder();
        sb.append("@prefix : <").append(ns).append("> .\n");
        sb.append("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n");
        sb.append("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n");
        sb.append(":Anchor a owl:Class .\n");
        sb.append(":TargetCls a owl:Class .\n");
        sb.append(":rel a owl:ObjectProperty .\n");
        sb.append(":ind1 a owl:NamedIndividual .\n");
        sb.append(":ind2 a owl:NamedIndividual .\n");
        for (int i = 0; i < 60; i++) {
            sb.append(":Avf").append(i).append(" a owl:Class ; rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :rel ; owl:allValuesFrom :TargetCls ] .\n");
        }
        rev = importTurtle(pid, rev, sb.toString(), "USE_INCOMING");

        // AI DataPropertyAssertion cherry-pick: reject createEntity(DatatypeProperty), accept assertion -> 422
        String dpOps = """
            [
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%snewDp"},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sind1","property":"%snewDp","value":"v","datatype":"%s"}}
            ]
            """.formatted(ns, ns, ns, XSD_STRING);
        JsonNode dpProp = createAiProposal(pid, rev, "Cherry-pick DP", dpOps);
        decideAiItem(dpProp.at("/items/0/id").asText(), false);
        decideAiItem(dpProp.at("/items/1/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", dpProp.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // AI ObjectPropertyAssertion cherry-pick: reject createEntity(ObjectProperty), accept assertion -> 422
        String opOps = """
            [
              {"op":"createEntity","entityType":"ObjectProperty","iri":"%snewOp"},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sind1","property":"%snewOp","object":"%sind2"}}
            ]
            """.formatted(ns, ns, ns, ns);
        JsonNode opProp = createAiProposal(pid, rev, "Cherry-pick OP", opOps);
        decideAiItem(opProp.at("/items/0/id").asText(), false);
        decideAiItem(opProp.at("/items/1/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", opProp.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // Undeclared class NOT truncated behind 60 UseOfIllegalClassExpression violations -> 422
        String ghostClsOps = """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sGhostClass"},
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sAnchor","superClass":"%sGhostClass"}}
            ]
            """.formatted(ns, ns, ns);
        JsonNode ghostProp = createAiProposal(pid, rev, "Ghost Class Behind 60 AVF", ghostClsOps);
        decideAiItem(ghostProp.at("/items/0/id").asText(), false);
        decideAiItem(ghostProp.at("/items/1/id").asText(), true);
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", ghostProp.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // Document extraction batch cherry-pick: undeclared DataPropertyAssertion -> 422
        MockMultipartFile md = new MockMultipartFile(
            "file", "cherry-pick-spec.md", "text/markdown",
            "# RotorUnit\n\nRotorUnit is defined as a rotating assembly.\n".getBytes(StandardCharsets.UTF_8)
        );
        String docId = json.readTree(mvc.perform(multipart("/api/v1/projects/{id}/documents", pid)
                .file(md).param("title", "Cherry-Pick Doc").param("language", "en").header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        JsonNode batch = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String batchId = batch.at("/batch/id").asText();
        String candId = batch.at("/candidates/0/id").asText();
        String ghostDocPatch = """
            {"decision":"ACCEPTED","reason":"cherry-pick undeclared dp","operations":[
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sind1","property":"%sghostDocDp","value":"v","datatype":"%s"}}
            ]}
            """.formatted(ns, ns, XSD_STRING);
        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", candId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(ghostDocPatch))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());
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

    private static long countRestrictions(Model model, Resource subject, String onPropUri, String someValuesUri) {
        long count = 0;
        for (Statement st : model.listStatements(subject, RDFS.subClassOf, (RDFNode) null).toList()) {
            if (!st.getObject().isAnon()) continue;
            Resource r = st.getObject().asResource();
            if (model.contains(r, RDF.type, OWL2.Restriction)
                && model.contains(r, OWL2.onProperty, model.createResource(onPropUri))
                && model.contains(r, OWL2.someValuesFrom, model.createResource(someValuesUri))) {
                count++;
            }
        }
        return count;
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
            {"specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-15T00:00:00Z","message":"SHACL merge test commit","source":{"kind":"human","actorId":"%s"},"operations":%s}
            """.formatted(csId, projectId, baseRevision, OWNER, opsJson);
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
    }

    private JsonNode createAiProposal(String projectId, String baseRevision, String title, String opsJson) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", projectId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"%s\",\"instruction\":\"test\",\"model\":\"test\",\"evidence\":[\"urn:doc:shacl-gate\"],\"operations\":%s}"
                    .formatted(baseRevision, title, opsJson)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private void decideAiItem(String itemId, boolean accepted) throws Exception {
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", itemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":%s,\"reason\":\"review test\"}".formatted(accepted)))
            .andExpect(status().isOk());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
