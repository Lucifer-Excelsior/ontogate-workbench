// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * End-to-end verification of bi-temporal functional overlap gates, cross-datatype value-space
 * literal equality, server-authoritative journal timestamps, same-changeset lifecycle rewrites,
 * 3-way branch merge lifecycle conflict resolution, nested SHACL and branch edit leases,
 * circular owl:imports detection, transactional AI proposal governance, and chained document
 * candidate merge provenance.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BitemporalGovernanceAndCollaborationAlignmentTest {
    private static final String OWNER = "urn:user:alignment-owner";
    private static final String PEER = "urn:user:alignment-peer";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
    private static final String XSD_DECIMAL = "http://www.w3.org/2001/XMLSchema#decimal";
    private static final String XSD_HEX_BINARY = "http://www.w3.org/2001/XMLSchema#hexBinary";
    private static final String XSD_BASE64_BINARY = "http://www.w3.org/2001/XMLSchema#base64Binary";
    private static final String OWL_RATIONAL = "http://www.w3.org/2002/07/owl#rational";
    private static final String RDF_PLAIN_LITERAL = "http://www.w3.org/1999/02/22-rdf-syntax-ns#PlainLiteral";
    private static final String OWL_FUNCTIONAL = "http://www.w3.org/2002/07/owl#FunctionalProperty";
    private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void unwindowedFunctionalReassertionIsBlockedAgainstHistoricalAndBoundedRows() throws Exception {
        String ns = uniqueNs("bt-interval");
        JsonNode proj = createProject("BiTemporal Interval Gate", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String histFrom = now.minus(1000, ChronoUnit.DAYS).toString();
        String histUntil = now.minus(900, ChronoUnit.DAYS).toString();
        String actFrom = now.minus(10, ChronoUnit.DAYS).toString();
        String actUntil = now.plus(30, ChronoUnit.DAYS).toString();
        String futFrom = now.plus(60, ChronoUnit.DAYS).toString();
        String futUntil = now.plus(120, ChronoUnit.DAYS).toString();

        rev = commit(pid, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sItem"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sitem1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sitem1","classIri":"%sItem"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%sstatus","value":"V1","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%sstatus","value":"V2","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%sstatus","value":"V3","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sitem2"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sitem2","classIri":"%sItem"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem2","property":"%sstatus","value":"V1","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem2","property":"%sstatus","value":"V3","datatype":"%s","validFrom":"%s","validUntil":"%s"}}
            ]
            """.formatted(
                ns, ns, ns, OWL_FUNCTIONAL,
                ns, ns, ns,
                ns, ns, XSD_STRING, histFrom, histUntil,
                ns, ns, XSD_STRING, actFrom, actUntil,
                ns, ns, XSD_STRING, futFrom, futUntil,
                ns, ns, ns,
                ns, ns, XSD_STRING, histFrom, histUntil,
                ns, ns, XSD_STRING, futFrom, futUntil
            ));

        // Unwindowed re-assertion of an expired historical value (V1) while removing future V3 still overlaps active bounded V2 on item1
        String reassertExpiredAfterRemovingFuture = """
            [
              {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%sstatus","value":"V3","datatype":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%sstatus","value":"V1","datatype":"%s"}}
            ]
            """.formatted(ns, ns, XSD_STRING, ns, ns, XSD_STRING);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, reassertExpiredAfterRemovingFuture)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.type == 'TEMPORAL' && @.severity == 'ERROR')]").isNotEmpty());
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(changeSetPayload(pid, rev, OWNER, Instant.now().toString(), reassertExpiredAfterRemovingFuture)))
            .andExpect(status().isUnprocessableEntity());

        // Unwindowed re-assertion of an expired historical value (V1) overlaps future V3 on item2
        String reassertExpiredOnItem2 = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem2","property":"%sstatus","value":"V1","datatype":"%s"}}]
            """.formatted(ns, ns, XSD_STRING);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, reassertExpiredOnItem2)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.severity == 'ERROR')]").isNotEmpty());
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(changeSetPayload(pid, rev, OWNER, Instant.now().toString(), reassertExpiredOnItem2)))
            .andExpect(status().isUnprocessableEntity());

        // Unwindowed re-assertion of a currently active bounded value (V2) extends to infinity and overlaps future V3 on item1
        String reassertActiveBounded = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sitem1","property":"%sstatus","value":"V2","datatype":"%s"}}]
            """.formatted(ns, ns, XSD_STRING);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, reassertActiveBounded)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.conflicts[?(@.severity == 'ERROR')]").isNotEmpty());
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(changeSetPayload(pid, rev, OWNER, Instant.now().toString(), reassertActiveBounded)))
            .andExpect(status().isUnprocessableEntity());

        // An unrelated commit does not trigger false-positive overlap from pre-existing bounded windows
        String unrelated = "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sUnrelated\"}]".formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, unrelated)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true));
        commit(pid, rev, OWNER, unrelated);
    }

    @Test
    void crossDatatypeValueEqualLiteralsAlignInFunctionalAndWindowChecks() throws Exception {
        String ns = uniqueNs("val-eq");
        JsonNode proj = createProject("Value-Space Literal Equality", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();

        String winFrom = "2025-01-01T00:00:00Z";
        String winUntil = "2025-06-01T00:00:00Z";

        rev = commit(pid, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sMeasure"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sbinVal"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sratVal"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%stxtVal"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sbinVal","characteristic":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sratVal","characteristic":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%stxtVal","characteristic":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sm1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sm1","classIri":"%sMeasure"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sbinVal","value":"0A","datatype":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sratVal","value":"1/2","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%stxtVal","value":"hello@","datatype":"%s"}}
            ]
            """.formatted(
                ns, ns, ns, ns,
                ns, OWL_FUNCTIONAL, ns, OWL_FUNCTIONAL, ns, OWL_FUNCTIONAL,
                ns, ns, ns,
                ns, ns, XSD_HEX_BINARY,
                ns, ns, OWL_RATIONAL, winFrom, winUntil,
                ns, ns, RDF_PLAIN_LITERAL
            ));

        // Equivalent value-space literals (hexBinary case parity, owl:rational == xsd:decimal, PlainLiteral == xsd:string)
        // must not produce false FunctionalProperty conflicts
        String equalOps = """
            [
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sbinVal","value":"0a","datatype":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sratVal","value":"0.5","datatype":"%s","validFrom":"%s","validUntil":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%stxtVal","value":"hello","datatype":"%s"}}
            ]
            """.formatted(
                ns, ns, XSD_HEX_BINARY,
                ns, ns, XSD_DECIMAL, winFrom, winUntil,
                ns, ns, XSD_STRING
            );
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, equalOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.conflicts").isEmpty());

        // W3C OWL 2 §4.5: xsd:hexBinary and xsd:base64Binary are pairwise disjoint even when raw bytes match (0A vs Cg==)
        String crossDatatypeBinary = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sbinVal","value":"Cg==","datatype":"%s"}}]
            """.formatted(ns, ns, XSD_BASE64_BINARY);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, crossDatatypeBinary)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false));

        // D2.1-F2: Overlapping value-equal 0.5^^xsd:decimal [2025-03..2025-09) supersedes 1/2^^owl:rational [2025-01..2025-06)
        String overlapFrom = "2025-03-01T00:00:00Z";
        String overlapUntil = "2025-09-01T00:00:00Z";
        rev = commit(pid, rev, OWNER, """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sratVal","value":"0.5","datatype":"%s","validFrom":"%s","validUntil":"%s"}}]
            """.formatted(ns, ns, XSD_DECIMAL, overlapFrom, overlapUntil));
        Integer activeRatRows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? AND recorded_until IS NULL",
            Integer.class, pid, ns + "m1", ns + "ratVal"
        );
        assertThat(activeRatRows).isEqualTo(1);
        Integer supersededOldRatRows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? "
                + "AND object_value = '1/2' AND recorded_until IS NOT NULL AND superseded_by IS NOT NULL",
            Integer.class, pid, ns + "m1", ns + "ratVal"
        );
        assertThat(supersededOldRatRows).isEqualTo(1);

        // Window-scoped removal using equivalent 1/2^^owl:rational retracts the active 0.5^^xsd:decimal timeline row
        String removeByRational = """
            [{"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sm1","property":"%sratVal","value":"1/2","datatype":"%s","validFrom":"%s","validUntil":"%s"}}]
            """.formatted(ns, ns, OWL_RATIONAL, overlapFrom, overlapUntil);
        commit(pid, rev, OWNER, removeByRational);

        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .queryParam("validAt", "2025-05-01T00:00:00Z")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.predicate == '%sratVal')]", ns).isEmpty());
    }

    @Test
    void backdatedClientCreatedAtCannotBypassPostApprovalSeparationOfDuties() throws Exception {
        String ns = uniqueNs("journal-sod");
        JsonNode proj = createProject("Server Timestamp SoD", ns, "STANDARD", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();

        addMember(pid, OWNER, PEER, "Peer Reviewer", List.of("MODELER", "REVIEWER"));

        rev = commit(pid, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sContract"},
              {"op":"setAnnotation","iri":"%sContract","predicate":"%s","value":"Contract","language":"en"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sphase"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sphase","characteristic":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sc1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sc1","classIri":"%sContract"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"ACTIVE","datatype":"%s","validFrom":"2025-01-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, RDFS_LABEL, ns, ns, OWL_FUNCTIONAL, ns, ns, ns, ns, ns, XSD_STRING));

        // Review 1 submitted by owner and approved by peer
        String review1Id = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", rev))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", review1Id)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("decision", "approve", "reason", "Baseline approved"))))
            .andExpect(status().isOk());

        OffsetDateTime approvedAt = jdbc.queryForObject(
            "SELECT decided_at FROM reviews WHERE id = ?", OffsetDateTime.class, review1Id
        );
        Thread.sleep(20);

        // Peer performs a post-approval same-revision historical backfill with a forged client createdAt in 2020
        String forgedCsId = "urn:changeset:forged-" + UUID.randomUUID();
        String backfillOps = """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"HIST","datatype":"%s","validFrom":"2020-01-01T00:00:00Z","validUntil":"2020-12-31T00:00:00Z"}}]
            """.formatted(ns, ns, XSD_STRING);
        String forgedBody = """
            {
              "specVersion":"0.1","id":"%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"2020-01-01T00:00:00Z",
              "message":"Backdated historical backfill","operations":%s
            }
            """.formatted(forgedCsId, pid, rev, PEER, backfillOps);
        String backfillResultRev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON).content(forgedBody))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();
        assertThat(backfillResultRev).isEqualTo(rev);

        // Persisted journal timestamp must reflect authoritative server commit time, not client 2020-01-01
        OffsetDateTime persistedAt = jdbc.queryForObject(
            "SELECT created_at FROM change_sets WHERE id = ?", OffsetDateTime.class, forgedCsId
        );
        assertThat(persistedAt).isNotNull();
        assertThat(persistedAt.toInstant()).isAfter(approvedAt.toInstant());

        // Owner commits a follow-up revision descended from the backfilled baseline; peer must still be blocked from approving it (422)
        String rev2 = commit(pid, rev, OWNER, """
            [{"op":"setAnnotation","iri":"%sContract","predicate":"%s","value":"Contract v2","language":"en"}]
            """.formatted(ns, RDFS_LABEL));
        String review2Id = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", rev2))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", review2Id)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("decision", "approve", "reason", "Attempted bypass"))))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void sameChangeSetRenameAndRecreatePreservesTimelineAndMergeDeduplicatesOpenEndedRows() throws Exception {
        String ns = uniqueNs("timeline-lifecycle");
        JsonNode proj = createProject("Timeline Lifecycle Consistency", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();

        rev = commit(pid, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sAsset"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%stag"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa1"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa2"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa1","classIri":"%sAsset"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%stag","value":"SHARED","datatype":"%s"}},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa2","classIri":"%sAsset"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa2","property":"%stag","value":"SHARED","datatype":"%s"}}
            ]
            """.formatted(
                ns, ns, ns, ns,
                ns, ns, ns, ns, XSD_STRING,
                ns, ns, ns, ns, XSD_STRING
            ));

        // Same-ChangeSet renameIri(a1 -> a1Moved) + recreate a1 with identical tag assertion
        rev = commit(pid, rev, OWNER, """
            [
              {"op":"renameIri","iri":"%sa1","newIri":"%sa1Moved"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa1","classIri":"%sAsset"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%stag","value":"SHARED","datatype":"%s"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, XSD_STRING));

        mvc.perform(get("/api/v1/projects/{id}/abox/facts", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%sa1Moved' && @.predicate == '%stag' && @.objectValue == 'SHARED')]", ns, ns).isNotEmpty())
            .andExpect(jsonPath("$.facts[?(@.subject == '%sa1' && @.predicate == '%stag' && @.objectValue == 'SHARED')]", ns, ns).isNotEmpty());

        // Merging a1Moved into a2 (both carrying open-ended tag="SHARED") must not insert a duplicate active open-ended row
        commit(pid, rev, OWNER, """
            [{"op":"mergeEntity","iri":"%sa1Moved","targetIri":"%sa2"}]
            """.formatted(ns, ns));

        Integer activeSharedCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? " +
            "AND object_value = 'SHARED' AND recorded_until IS NULL AND valid_until IS NULL",
            Integer.class, pid, ns + "a2", ns + "tag"
        );
        assertThat(activeSharedCount).isEqualTo(1);
    }

    @Test
    void branchMergeDetectsAndResolvesConflictingRenamesAndEditVsMerge() throws Exception {
        String ns = uniqueNs("branch-lifecycle");
        JsonNode proj = createProject("Branch Lifecycle Merge", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();
        addMember(pid, OWNER, PEER, "Branch Reviewer", List.of("MODELER", "REVIEWER"));

        rev = commit(pid, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sAlpha"},
              {"op":"createEntity","entityType":"Class","iri":"%sBeta"},
              {"op":"createEntity","entityType":"Class","iri":"%sCanonical"},
              {"op":"setAnnotation","iri":"%sAlpha","predicate":"%s","value":"Alpha","language":"en"},
              {"op":"setAnnotation","iri":"%sBeta","predicate":"%s","value":"Beta","language":"en"},
              {"op":"setAnnotation","iri":"%sCanonical","predicate":"%s","value":"Canonical","language":"en"}
            ]
            """.formatted(ns, ns, ns, ns, RDFS_LABEL, ns, RDFS_LABEL, ns, RDFS_LABEL));

        // Scenario A: Conflicting renames (Alpha -> TargetName on main vs Alpha -> BranchName on branch), resolved KEEP_BRANCH
        String renameBranchId = createBranch(pid, rev, "feature/rename-alpha", OWNER);
        commitBranch(renameBranchId, rev, OWNER, """
            [{"op":"renameIri","iri":"%sAlpha","newIri":"%sBranchName"}]
            """.formatted(ns, ns));

        rev = commit(pid, rev, OWNER, """
            [{"op":"renameIri","iri":"%sAlpha","newIri":"%sTargetName"}]
            """.formatted(ns, ns));

        JsonNode renameMr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{branchId}/merge-requests", renameBranchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Resolve conflicting rename\",\"description\":\"Keep branch rename\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andExpect(jsonPath("$.evidence.conflicts[?(@.predicate == 'ENTITY_LIFECYCLE')]").isNotEmpty())
            .andReturn().getResponse().getContentAsString());
        String renameMrId = renameMr.at("/id").asText();
        String renameConflictKey = findConflictKey(renameMr, ns + "Alpha", "ENTITY_LIFECYCLE");
        assertThat(renameConflictKey).isNotBlank();

        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", renameMrId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_BRANCH\",\"selectedValues\":[],\"rationale\":\"Prefer branch naming\"}".formatted(renameConflictKey)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("DRAFT"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", renameMrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", renameMrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved branch naming\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        rev = json.readTree(mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", renameMrId).header("X-Actor-Id", OWNER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"))
                .andReturn().getResponse().getContentAsString()).at("/resultRevision").asText();

        Model modelAfterRename = parseTurtle(mvc.perform(get("/api/v1/projects/{id}/exports", pid)
                .param("format", "TURTLE").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(modelAfterRename.contains(modelAfterRename.createResource(ns + "BranchName"), RDF.type, OWL2.Class)).isTrue();
        assertThat(modelAfterRename.containsResource(modelAfterRename.createResource(ns + "TargetName"))).isFalse();

        // Scenario B: Edit vs Merge (branch adds Sub subClassOf Beta; main merges Beta into Canonical), resolved KEEP_TARGET
        String editBranchId = createBranch(pid, rev, "feature/sub-beta", OWNER);
        commitBranch(editBranchId, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sSub"},
              {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"%sSub","superClass":"%sBeta"}}
            ]
            """.formatted(ns, ns, ns));

        commit(pid, rev, OWNER, """
            [{"op":"mergeEntity","iri":"%sBeta","targetIri":"%sCanonical"}]
            """.formatted(ns, ns));

        JsonNode editMr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{branchId}/merge-requests", editBranchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Resolve edit vs merge\",\"description\":\"Keep target merge\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andExpect(jsonPath("$.evidence.conflicts[?(@.predicate == 'ENTITY_LIFECYCLE')]").isNotEmpty())
            .andReturn().getResponse().getContentAsString());
        String editMrId = editMr.at("/id").asText();
        String editConflictKey = findConflictKey(editMr, ns + "Beta", "ENTITY_LIFECYCLE");
        assertThat(editConflictKey).isNotBlank();

        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", editMrId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_TARGET\",\"selectedValues\":[],\"rationale\":\"Keep canonical merge\"}".formatted(editConflictKey)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRAFT"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", editMrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", editMrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved target merge\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", editMrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"));

        Model modelAfterEdit = parseTurtle(mvc.perform(get("/api/v1/projects/{id}/exports", pid)
                .param("format", "TURTLE").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(modelAfterEdit.contains(modelAfterEdit.createResource(ns + "Sub"), RDF.type, OWL2.Class)).isTrue();
        assertThat(modelAfterEdit.contains(
            modelAfterEdit.createResource(ns + "Sub"), RDFS.subClassOf, modelAfterEdit.createResource(ns + "Beta")
        )).isFalse();
    }

    @Test
    void enforcesNestedShaclLeasesBranchLeaseSymmetryAndCircularOwlImports() throws Exception {
        String ns = uniqueNs("collab-leases");
        JsonNode proj = createProject("Lease and Import Governance", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();
        addMember(pid, OWNER, PEER, "Foreign Modeler", List.of("MODELER", "REVIEWER"));

        // Seed Person class, zip property, and nested sh:node shape (PersonShape -> AddressShape)
        String seedTurtle = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <%s> .

            ex:Person a owl:Class ; rdfs:label "Person"@en .
            ex:zip a owl:DatatypeProperty .
            ex:PersonShape a sh:NodeShape ;
                sh:targetClass ex:Person ;
                sh:node ex:AddressShape .
            ex:AddressShape a sh:NodeShape ;
                sh:property [ sh:path ex:zip ; sh:minCount 1 ] .
            """.formatted(ns);
        rev = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", seedTurtle, "baseRevision", rev, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Owner acquires main SHAPES lease on Person
        mvc.perform(post("/api/v1/projects/{id}/ontology-edit-leases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"termIri\":\"%sPerson\",\"component\":\"SHAPES\",\"expectedRevision\":\"%s\",\"ttlSeconds\":180}".formatted(ns, rev)))
            .andExpect(status().isCreated());

        // Foreign actor editing nested AddressShape (linked via sh:node from PersonShape) must be blocked with 409
        String nestedEditTurtle = """
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix ex: <%s> .
            ex:AddressShape a sh:NodeShape ;
                sh:property [ sh:path ex:zip ; sh:minCount 2 ; sh:maxCount 3 ] .
            """.formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", nestedEditTurtle, "baseRevision", rev, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isConflict());

        // Foreign actor attempting to acquire a branch lease on a term locked by main lease must receive 409
        String branchId = createBranch(pid, rev, "feature/lease-symmetry", PEER);
        mvc.perform(post("/api/v1/projects/{id}/ontology-edit-leases", pid)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"branchId\":\"%s\",\"termIri\":\"%sPerson\",\"component\":\"SHAPES\",\"expectedRevision\":\"%s\",\"ttlSeconds\":180}"
                    .formatted(branchId, ns, rev)))
            .andExpect(status().isConflict());

        // D2.3-F3: Symmetric reverse direction — active branch lease held by PEER blocks OWNER from acquiring a conflicting mainline lease (409)
        mvc.perform(post("/api/v1/projects/{id}/ontology-edit-leases", pid)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"branchId\":\"%s\",\"termIri\":\"%szip\",\"component\":\"TERM\",\"expectedRevision\":\"%s\",\"ttlSeconds\":180}"
                    .formatted(branchId, ns, rev)))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/ontology-edit-leases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"termIri\":\"%szip\",\"component\":\"SHAPES\",\"expectedRevision\":\"%s\",\"ttlSeconds\":180}"
                    .formatted(ns, rev)))
            .andExpect(status().isConflict());

        // Circular owl:imports A -> B -> A surfaces CIRCULAR_OWL_IMPORTS in owl-expert-profile and blocks circular module install
        String nsA = uniqueNs("cyc-a");
        String nsB = uniqueNs("cyc-b");
        String ontA = nsA + "ont";
        String ontB = nsB + "ont";
        JsonNode projA = createProject("Cycle Module A", nsA, "PRACTICE", OWNER);
        String pidA = projA.at("/id").asText();
        String revA = projA.at("/revision").asText();
        JsonNode modA = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-modules", pidA)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"moduleKey\":\"mod-a\",\"name\":\"Mod A\",\"description\":\"A\",\"ontologyIri\":\"%s\",\"namespaceIri\":\"%s\",\"importModuleIds\":[]}"
                    .formatted(ontA, nsA)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        revA = json.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pidA).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        String turtleA = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            <%s> a owl:Ontology ; owl:imports <%s> .
            <%sTermA> a owl:Class ; rdfs:label "Term A"@en .
            """.formatted(ontA, ontB, nsA);
        mvc.perform(post("/api/v1/projects/{id}/imports", pidA)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", turtleA, "baseRevision", revA, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        String releaseAId = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ontology-modules/{m}/releases", pidA, modA.at("/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"1.0.0\",\"releaseNote\":\"Release A\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();

        JsonNode projB = createProject("Cycle Target B", nsB, "PRACTICE", OWNER);
        String pidB = projB.at("/id").asText();
        String revB = projB.at("/revision").asText();
        String turtleB = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            <%s> a owl:Ontology ; owl:imports <%s> .
            """.formatted(ontB, ontA);
        revB = json.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pidB)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", turtleB, "baseRevision", revB, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        // Installing Mod A (A -> B) into Project B (B -> A) is blocked with 422
        mvc.perform(post("/api/v1/ontology-module-releases/{id}/installations", releaseAId)
                .param("targetProjectId", pidB)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":\"%s\"}".formatted(revB)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value(containsString("CIRCULAR_OWL_IMPORTS")));

        // D2.4-F1: Gated RDF import (default enforceGate=true) and ChangeSet reject circular owl:imports with 422
        mvc.perform(post("/api/v1/projects/{id}/imports", pidB)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", turtleA, "baseRevision", revB, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value(containsString("CIRCULAR_OWL_IMPORTS")));
        String circularCsOps = "[{\"op\":\"setOntologyImports\",\"ontologyIri\":\"%s\",\"importIris\":[\"%s\"]}]".formatted(ontA, ontB);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pidB)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(changeSetPayload(pidB, revB, OWNER, Instant.now().toString(), circularCsOps)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value(containsString("CIRCULAR_OWL_IMPORTS")));

        // Importing a direct cycle with enforceGate=false still surfaces CIRCULAR_OWL_IMPORTS in owl-expert-profile
        mvc.perform(post("/api/v1/projects/{id}/imports?enforceGate=false", pidB)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "format", "TURTLE", "content", turtleA, "baseRevision", revB, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(get("/api/v1/projects/{id}/owl-expert-profile", pidB).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.diagnostics", hasItem(containsString("CIRCULAR_OWL_IMPORTS"))));
    }

    @Test
    void aiProposalBlocksShaclStaleBaseUndeclaredDeprecateAndDoubleApply() throws Exception {
        String ns = uniqueNs("ai-gov");
        JsonNode proj = createProject("AI Proposal Governance", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev0 = proj.at("/revision").asText();

        String rev1 = commit(pid, rev0, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sDevice"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sserialNo"},
              {"op":"addShape","shape":{"id":"%sDeviceShape","targetClass":"%sDevice","path":"%sserialNo","minCount":1,"message":"serialNo required"}}
            ]
            """.formatted(ns, ns, ns, ns, ns));

        // 1. Preflight classifies NEW_SHACL_VIOLATION as a blocker (applicable = false)
        String shaclViolatingOps = """
            [
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sd1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sd1","classIri":"%sDevice"}}
            ]
            """.formatted(ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev1, shaclViolatingOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.blockers[?(@.code == 'NEW_SHACL_VIOLATION')]").isNotEmpty());

        // 2. Preflight flags stale baseRevision with STALE_BASE_REVISION blocker (applicable = false)
        String validOps = "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sSensor\"}]".formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev0, validOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(false))
            .andExpect(jsonPath("$.blockers[?(@.code == 'STALE_BASE_REVISION')]").isNotEmpty());

        // 3. D2.2-F5: Undeclared ghost deprecateEntity is rejected immediately (422) on both ChangeSet and AI proposal creation;
        //    undeclared setAnnotation is blocked on AI proposal apply (422)
        String ghostDeprecate = "[{\"op\":\"deprecateEntity\",\"iri\":\"%sGhostEntity\",\"reason\":\"unused\"}]".formatted(ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(changeSetPayload(pid, rev1, OWNER, Instant.now().toString(), ghostDeprecate)))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"Ghost deprecate\",\"instruction\":\"deprecate\",\"model\":\"test\",\"evidence\":[\"urn:doc:1\"],\"operations\":%s}"
                    .formatted(rev1, ghostDeprecate)))
            .andExpect(status().isUnprocessableEntity());

        String ghostAnnotate = "[{\"op\":\"setAnnotation\",\"iri\":\"%sGhostEntity\",\"predicate\":\"%s\",\"value\":\"Ghost\",\"language\":\"en\"}]".formatted(ns, RDFS_LABEL);
        JsonNode ghostProp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"Ghost annotate\",\"instruction\":\"annotate\",\"model\":\"test\",\"evidence\":[\"urn:doc:1\"],\"operations\":%s}"
                    .formatted(rev1, ghostAnnotate)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", ghostProp.at("/items/0/id").asText())
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":true,\"reason\":\"accept\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", ghostProp.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // 4. Applying a valid proposal twice or mutating it after apply returns 409 Conflict
        JsonNode goodProp = json.readTree(mvc.perform(post("/api/v1/projects/{id}/ai-change-proposals", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"title\":\"Add Sensor\",\"instruction\":\"add\",\"model\":\"test\",\"evidence\":[\"urn:doc:2\"],\"operations\":%s}"
                    .formatted(rev1, validOps)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String goodPropId = goodProp.at("/id").asText();
        String goodItemId = goodProp.at("/items/0/id").asText();
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", goodItemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":true,\"reason\":\"approved\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", goodPropId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/ai-change-proposals/{id}/apply", goodPropId).header("X-Actor-Id", OWNER))
            .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/ai-change-proposal-items/{id}/decision", goodItemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accepted\":false,\"reason\":\"late flip\"}"))
            .andExpect(status().isConflict());
        mvc.perform(put("/api/v1/ai-change-proposal-items/{id}", goodItemId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"operation\":{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sLate\"},\"rationale\":\"late edit\"}".formatted(ns)))
            .andExpect(status().isConflict());
    }

    @Test
    void documentCandidateChainedMergeUndoPurgesDownstreamEvidenceAndChecksStaleBaseRevision() throws Exception {
        String ns = uniqueNs("doc-chain");
        JsonNode proj = createProject("Chained Document Merge", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();

        MockMultipartFile md = new MockMultipartFile(
            "file", "chain.md", "text/markdown",
            """
            # AlphaConcept

            AlphaConcept specification overview.

            ## BetaConcept

            BetaConcept specification overview.

            ## GammaConcept

            GammaConcept specification overview.
            """.getBytes(StandardCharsets.UTF_8)
        );
        String docId = json.readTree(mvc.perform(multipart("/api/v1/projects/{id}/documents", pid)
                .file(md).param("title", "Chain Spec").param("language", "en")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/asset/id").asText();
        mvc.perform(post("/api/v1/documents/{id}/parse-runs", docId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());

        JsonNode batchJson = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String batchId = batchJson.at("/batch/id").asText();

        List<JsonNode> classCandidates = new ArrayList<>();
        for (JsonNode c : batchJson.path("candidates")) {
            if ("CLASS".equals(c.path("candidateType").asText())) classCandidates.add(c);
        }
        assertThat(classCandidates).hasSizeGreaterThanOrEqualTo(3);
        JsonNode candA = classCandidates.get(0);
        JsonNode candB = classCandidates.get(1);
        JsonNode candC = classCandidates.get(2);
        String idA = candA.path("id").asText();
        String idB = candB.path("id").asText();
        String idC = candC.path("id").asText();
        String evA = candA.at("/evidenceBlockIds/0").asText();
        String evB = candB.at("/evidenceBlockIds/0").asText();
        String evC = candC.at("/evidenceBlockIds/0").asText();
        assertThat(List.of(evA, evB, evC)).doesNotHaveDuplicates();

        // Chain merges: M0 (C -> A), then M1 (A -> B)
        JsonNode m0Resp = json.readTree(mvc.perform(post("/api/v1/document-candidates/{id}/merge", idC)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetCandidateId\":\"%s\"}".formatted(idA)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String m0Id = findMergeId(m0Resp, idC, idA);
        assertThat(m0Id).isNotBlank();

        JsonNode m1Resp = json.readTree(mvc.perform(post("/api/v1/document-candidates/{id}/merge", idA)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetCandidateId\":\"%s\"}".formatted(idB)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(evidenceOf(m1Resp, idB)).contains(evA, evB, evC);

        // Undoing M0 must transitively purge C's ghost evidence from both A and downstream B
        JsonNode afterUndo = json.readTree(mvc.perform(post("/api/v1/document-candidate-merges/{id}/undo", m0Id)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(evidenceOf(afterUndo, idA)).contains(evA).doesNotContain(evC);
        assertThat(evidenceOf(afterUndo, idB)).contains(evB, evA).doesNotContain(evC);
        assertThat(decisionOf(afterUndo, idC)).isEqualTo("PENDING");

        // Subsequent candidate decision undo on C must not invert a synthetic REJECTED -> PENDING entry
        mvc.perform(post("/api/v1/document-candidates/{id}/undo", idC).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());
        JsonNode checkDetail = json.readTree(mvc.perform(get("/api/v1/document-extraction-batches/{id}", batchId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(decisionOf(checkDetail, idC)).isEqualTo("PENDING");

        // Accept B, reject C, apply batch, and verify W3C PROV-O Turtle contains evA & evB but NOT ghost evC
        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", idB)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"ACCEPTED\",\"reason\":\"accept target\"}"))
            .andExpect(status().isOk());
        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", idC)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"REJECTED\",\"reason\":\"separate concept\"}"))
            .andExpect(status().isOk());
        String revAfterApply = json.readTree(mvc.perform(post("/api/v1/document-extraction-batches/{id}/apply", batchId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/resultRevision").asText();

        String provTurtle = mvc.perform(get("/api/v1/document-extraction-batches/{id}/provenance", batchId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("text/turtle"))
            .andReturn().getResponse().getContentAsString();
        assertThat(provTurtle).contains(evA).contains(evB).doesNotContain(evC);
        // D2.4-F2: Evidence blocks must be linked to source document via W3C PROV-O & DCTerms triples
        Model provModel = parseTurtle(provTurtle);
        String provNs = "http://www.w3.org/ns/prov#";
        var docRes = provModel.createResource(docId);
        var evARes = provModel.createResource(evA);
        assertThat(provModel.contains(docRes, RDF.type, provModel.createResource(provNs + "Entity"))).isTrue();
        assertThat(provModel.contains(evARes, provModel.createProperty(provNs + "wasDerivedFrom"), docRes)).isTrue();
        assertThat(provModel.contains(evARes, DCTerms.isPartOf, docRes)).isTrue();
        assertThat(provModel.contains(evARes, provModel.createProperty(provNs + "wasAttributedTo"))).isTrue();
        assertThat(provModel.contains(evARes, provModel.createProperty(provNs + "generatedAtTime"))).isTrue();

        // Second extraction batch becomes stale once project head advances; preflight must flag STALE_BASE_REVISION
        JsonNode batch2 = json.readTree(mvc.perform(post("/api/v1/documents/{id}/extraction-batches", docId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String batch2Id = batch2.at("/batch/id").asText();
        String batch2FirstCand = batch2.at("/candidates/0/id").asText();
        mvc.perform(patch("/api/v1/document-candidates/{id}/decision", batch2FirstCand)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"ACCEPTED\",\"reason\":\"accept for stale check\"}"))
            .andExpect(status().isOk());

        commit(pid, revAfterApply, OWNER, "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sExternalHeadAdvance\"}]".formatted(ns));

        mvc.perform(post("/api/v1/document-extraction-batches/{id}/preflight", batch2Id)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(false))
            .andExpect(jsonPath("$.blockers", hasItem(containsString("STALE_BASE_REVISION"))));
    }

    @Test
    void concurrentHistoricalBackfillsSerializeUnderRowLockWithoutFunctionalOverlap() throws Exception {
        String ns = uniqueNs("r16-toctou");
        JsonNode proj = createProject("Concurrent Backfill Lock Gate", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = proj.at("/revision").asText();

        rev = commit(pid, rev, OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sAsset"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sa1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sa1","classIri":"%sAsset"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"CURRENT","datatype":"%s","validFrom":"2026-01-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, ns, OWL_FUNCTIONAL, ns, ns, ns, ns, ns, XSD_STRING));

        int threads = 6;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        String baseRev = rev;
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    String ops = """
                        [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sa1","property":"%sstatus","value":"HIST_%d","datatype":"%s","validFrom":"2020-01-01T00:00:00Z","validUntil":"2020-06-01T00:00:00Z"}}]
                        """.formatted(ns, ns, idx, XSD_STRING);
                    return mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", pid)
                            .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                            .content(changeSetPayload(pid, baseRev, OWNER, Instant.now().toString(), ops)))
                        .andReturn().getResponse().getStatus();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : futures) {
                statuses.add(f.get(30, TimeUnit.SECONDS));
            }
            long created = statuses.stream().filter(s -> s == 201).count();
            long blocked = statuses.stream().filter(s -> s == 422 || s == 409).count();
            assertThat(created).isEqualTo(1);
            assertThat(blocked).isEqualTo(threads - 1);
        } finally {
            pool.shutdownNow();
        }

        Integer activeHistCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM abox_fact_timeline WHERE project_id = ? AND subject = ? AND predicate = ? "
                + "AND recorded_until IS NULL AND valid_until IS NOT NULL",
            Integer.class, pid, ns + "a1", ns + "status"
        );
        assertThat(activeHistCount).isEqualTo(1);
    }

    @Test
    void revisionAdvanceClosesStaleMaterializedTimelineRowsAndPreservesHistory() throws Exception {
        String ns = uniqueNs("r16-mat-sync");
        JsonNode proj = createProject("Materialization Revision Sync", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev1 = commit(pid, proj.at("/revision").asText(), OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sSensor"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%stemp"}
            ]
            """.formatted(ns, ns));

        OffsetDateTime matTime = OffsetDateTime.now(ZoneOffset.UTC);
        String matRunId = "urn:materialization-run:" + UUID.randomUUID();
        jdbc.update(
            "INSERT INTO abox_fact_timeline (id, project_id, subject, predicate, object_kind, object_value, object_datatype, object_lang, "
                + "valid_from, valid_until, recorded_at, recorded_until, revision, source_changeset, superseded_by) "
                + "VALUES (?, ?, ?, ?, 'RESOURCE', ?, NULL, '', ?, NULL, ?, NULL, ?, ?, NULL)",
            "urn:timeline:fact:" + UUID.randomUUID(), pid, ns + "mat1", RDF.type.getURI(), ns + "Sensor",
            matTime, matTime, rev1, matRunId
        );
        jdbc.update(
            "INSERT INTO abox_fact_timeline (id, project_id, subject, predicate, object_kind, object_value, object_datatype, object_lang, "
                + "valid_from, valid_until, recorded_at, recorded_until, revision, source_changeset, superseded_by) "
                + "VALUES (?, ?, ?, ?, 'LITERAL', '42', ?, '', ?, NULL, ?, NULL, ?, ?, NULL)",
            "urn:timeline:fact:" + UUID.randomUUID(), pid, ns + "mat1", ns + "temp", XSD_STRING,
            matTime, matTime, rev1, matRunId
        );
        Thread.sleep(25);
        Instant asOfR1 = Instant.now();
        Thread.sleep(25);

        // Advancing R1 -> R2 must atomically close R1's stale materialized timeline rows
        String rev2 = commit(pid, rev1, OWNER, "[{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"%sActuator\"}]".formatted(ns));

        mvc.perform(get("/api/v1/projects/{id}/abox/facts", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%smat1')]", ns).isEmpty());

        // Historical point-in-time query as of R1 still sees the materialized fact
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .queryParam("asOf", asOfR1.toString())
                .queryParam("validAt", asOfR1.toString())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%smat1' && @.objectValue == '42')]", ns).isNotEmpty());

        // Restoring R2 -> R1 recovers R1's materialized timeline facts
        mvc.perform(post("/api/v1/projects/{id}/restores", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetRevision", rev1, "expectedRevision", rev2, "reason", "Restore R1"))))
            .andExpect(status().isOk());
        mvc.perform(get("/api/v1/projects/{id}/abox/facts", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%smat1' && @.objectValue == '42')]", ns).isNotEmpty());
    }

    @Test
    void restoreDoesNotResurrectRetractedBoundedFactAndHistoricalApprovedReleaseSucceeds() throws Exception {
        String ns = uniqueNs("r16-hist-rel");
        JsonNode proj = createProject("Historical Release & Restore", ns, "STANDARD", OWNER);
        String pid = proj.at("/id").asText();
        addMember(pid, OWNER, PEER, "Peer Reviewer", List.of("MODELER", "REVIEWER", "PUBLISHER"));

        String rev1 = commit(pid, proj.at("/revision").asText(), OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sContract"},
              {"op":"setAnnotation","iri":"%sContract","predicate":"%s","value":"Contract","language":"en"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sphase"},
              {"op":"setAnnotation","iri":"%sphase","predicate":"%s","value":"phase","language":"en"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sphase","characteristic":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sc1"},
              {"op":"setAnnotation","iri":"%sc1","predicate":"%s","value":"c1","language":"en"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sc1","classIri":"%sContract"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"CUR","datatype":"%s","validFrom":"2025-01-01T00:00:00Z"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"HIST","datatype":"%s","validFrom":"2020-01-01T00:00:00Z","validUntil":"2020-06-01T00:00:00Z"}}
            ]
            """.formatted(
                ns, ns, RDFS_LABEL, ns, ns, RDFS_LABEL, ns, OWL_FUNCTIONAL,
                ns, ns, RDFS_LABEL, ns, ns,
                ns, ns, XSD_STRING,
                ns, ns, XSD_STRING
            ));

        Thread.sleep(25);
        // Same-revision window-scoped retraction of HIST (flat revision stays rev1)
        String revAfterRetract = commit(pid, rev1, OWNER, """
            [{"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"HIST","datatype":"%s","validFrom":"2020-01-01T00:00:00Z","validUntil":"2020-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, XSD_STRING));
        assertThat(revAfterRetract).isEqualTo(rev1);

        Thread.sleep(25);
        String review1Id = json.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("revision", rev1))))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/reviews/{id}/decisions", review1Id)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("decision", "approve", "reason", "Approved R1"))))
            .andExpect(status().isOk());

        Thread.sleep(25);
        // Advance HEAD to R2 with a different overlapping active value for c1 phase
        String rev2 = commit(pid, rev1, OWNER, """
            [
              {"op":"removeAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"CUR","datatype":"%s"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sc1","property":"%sphase","value":"NEXT","datatype":"%s","validFrom":"2025-01-01T00:00:00Z"}}
            ]
            """.formatted(ns, ns, XSD_STRING, ns, ns, XSD_STRING));

        // D2.2-F2: Publishing historical approved R1 after HEAD moved to R2 must evaluate R1's point-in-time snapshot and succeed (201)
        mvc.perform(post("/api/v1/projects/{id}/releases", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", "1.0.0", "reviewId", review1Id))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.revision").value(rev1));

        // D2.2-F1: Restoring R2 -> R1 must NOT resurrect the retracted bounded historical fact HIST
        mvc.perform(post("/api/v1/projects/{id}/restores", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetRevision", rev1, "expectedRevision", rev2, "reason", "Rollback to R1"))))
            .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .queryParam("validAt", "2020-03-01T00:00:00Z")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%sc1' && @.predicate == '%sphase')]", ns, ns).isEmpty());
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .queryParam("validAt", "2026-03-01T00:00:00Z")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%sc1' && @.objectValue == 'CUR')]", ns).isNotEmpty());
    }

    @Test
    void chainedRenameRecreateThreeWaySwapAndRemovePlusImportModulePassPreflight() throws Exception {
        String ns = uniqueNs("r16-chained");
        JsonNode proj = createProject("Chained Refactor & 3-Way Swap", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        String rev = commit(pid, proj.at("/revision").asText(), OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sItem"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%scode"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%scode","characteristic":"%s"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sA"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sB"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sA","classIri":"%sItem"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sA","property":"%scode","value":"CA","datatype":"%s"}},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sB","classIri":"%sItem"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sB","property":"%scode","value":"CB","datatype":"%s"}}
            ]
            """.formatted(
                ns, ns, ns, OWL_FUNCTIONAL, ns, ns,
                ns, ns, ns, ns, XSD_STRING,
                ns, ns, ns, ns, XSD_STRING
            ));

        // D2.2-F3: renameIri(A -> AMoved) + createEntity(A) + addAxiom(A, code, "CA_NEW") on FunctionalProperty
        String renameRecreateOps = """
            [
              {"op":"renameIri","iri":"%sA","newIri":"%sAMoved"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sA"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sA","classIri":"%sItem"}},
              {"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%sA","property":"%scode","value":"CA_NEW","datatype":"%s"}}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns, ns, XSD_STRING);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, renameRecreateOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.conflicts").isEmpty());
        rev = commit(pid, rev, OWNER, renameRecreateOps);

        // D2.2-F4: 3-way swap [A -> Temp, B -> A, Temp -> B] composes cleanly into {A->B, B->A}
        String swapOps = """
            [
              {"op":"renameIri","iri":"%sA","newIri":"%sTemp"},
              {"op":"renameIri","iri":"%sB","newIri":"%sA"},
              {"op":"renameIri","iri":"%sTemp","newIri":"%sB"}
            ]
            """.formatted(ns, ns, ns, ns, ns, ns);
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, swapOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.conflicts").isEmpty());
        rev = commit(pid, rev, OWNER, swapOps);

        mvc.perform(get("/api/v1/projects/{id}/abox/facts", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%sA' && @.objectValue == 'CB')]", ns).isNotEmpty())
            .andExpect(jsonPath("$.facts[?(@.subject == '%sB' && @.objectValue == 'CA_NEW')]", ns).isNotEmpty());

        // D2.1-F3: removeAxiom(prior) + importRdfModule(replacement) on FunctionalProperty passes preflight & commit
        String moduleTtl = "@prefix ex: <%s> .\n@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\nex:A ex:code \"CB_MOD\"^^xsd:string .\n".formatted(ns);
        String removeAndImportOps = json.writeValueAsString(List.of(
            Map.of("op", "removeAxiom", "axiom", Map.of(
                "type", "DataPropertyAssertion", "subject", ns + "A", "property", ns + "code", "value", "CB", "datatype", XSD_STRING
            )),
            Map.of("op", "importRdfModule", "turtle", moduleTtl)
        ));
        mvc.perform(post("/api/v1/projects/{id}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"operations\":%s}".formatted(rev, removeAndImportOps)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.applicable").value(true))
            .andExpect(jsonPath("$.conflicts").isEmpty());
        commit(pid, rev, OWNER, removeAndImportOps);
    }

    @Test
    void branchMergePreservesDisjointBitemporalWindowsAndKeepBranchUndoesMainlineMerge() throws Exception {
        String ns = uniqueNs("r16-branch-bt");
        JsonNode proj = createProject("BiTemporal Branch Merge & Undo Merge", ns, "PRACTICE", OWNER);
        String pid = proj.at("/id").asText();
        addMember(pid, OWNER, PEER, "Branch Reviewer", List.of("MODELER", "REVIEWER"));

        String rev = commit(pid, proj.at("/revision").asText(), OWNER, """
            [
              {"op":"createEntity","entityType":"Class","iri":"%sEmployee"},
              {"op":"createEntity","entityType":"DatatypeProperty","iri":"%sstatus"},
              {"op":"addAxiom","axiom":{"type":"DatatypePropertyCharacteristic","property":"%sstatus","characteristic":"%s"}},
              {"op":"createEntity","entityType":"ObjectProperty","iri":"%shasBadge"},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyCharacteristic","property":"%shasBadge","characteristic":"http://www.w3.org/2002/07/owl#InverseFunctionalProperty"}},
              {"op":"createEntity","entityType":"ObjectProperty","iri":"%soversees"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%si1"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%si1","classIri":"%sEmployee"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sbadge1"},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sholderA"},
              {"op":"setAnnotation","iri":"%sholderA","predicate":"%s","value":"Holder A","language":"en"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sholderA","classIri":"%sEmployee"}},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%sholderA","property":"%shasBadge","object":"%sbadge1"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%sholderExisting"},
              {"op":"setAnnotation","iri":"%sholderExisting","predicate":"%s","value":"Holder Existing","language":"en"},
              {"op":"addAxiom","axiom":{"type":"ClassAssertion","individual":"%sholderExisting","classIri":"%sEmployee"}},
              {"op":"createEntity","entityType":"NamedIndividual","iri":"%ssupervisor"},
              {"op":"addAxiom","axiom":{"type":"ObjectPropertyAssertion","subject":"%ssupervisor","property":"%soversees","object":"%sholderA"}}
            ]
            """.formatted(
                ns, ns, ns, OWL_FUNCTIONAL, ns, ns, ns,
                ns, ns, ns, ns,
                ns, ns, RDFS_LABEL, ns, ns, ns, ns, ns,
                ns, ns, RDFS_LABEL, ns, ns,
                ns, ns, ns, ns
            ));

        // D2.3-F1: Disjoint historical windows on the same FunctionalProperty merge cleanly without false conflict
        String btBranchId = createBranch(pid, rev, "feature/bt-disjoint", OWNER);
        commitBranch(btBranchId, rev, OWNER, """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%si1","property":"%sstatus","value":"V_BRANCH","datatype":"%s","validFrom":"2025-01-01T00:00:00Z","validUntil":"2025-06-01T00:00:00Z"}}]
            """.formatted(ns, ns, XSD_STRING));
        rev = commit(pid, rev, OWNER, """
            [{"op":"addAxiom","axiom":{"type":"DataPropertyAssertion","subject":"%si1","property":"%sstatus","value":"V_MAIN","datatype":"%s","validFrom":"2025-06-01T00:00:00Z","validUntil":"2026-01-01T00:00:00Z"}}]
            """.formatted(ns, ns, XSD_STRING));

        JsonNode btMr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{branchId}/merge-requests", btBranchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Merge disjoint window\",\"description\":\"Preserve both windows\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("DRAFT"))
            .andExpect(jsonPath("$.evidence.conflicts").isEmpty())
            .andReturn().getResponse().getContentAsString());
        String btMrId = btMr.at("/id").asText();
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", btMrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", btMrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Disjoint windows OK\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        rev = json.readTree(mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", btMrId).header("X-Actor-Id", OWNER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"))
                .andReturn().getResponse().getContentAsString()).at("/resultRevision").asText();

        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .queryParam("validAt", "2025-03-01T00:00:00Z").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%si1' && @.objectValue == 'V_BRANCH')]", ns).isNotEmpty());
        mvc.perform(get("/api/v1/projects/{id}/abox/state-at", pid)
                .queryParam("validAt", "2025-09-01T00:00:00Z").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts[?(@.subject == '%si1' && @.objectValue == 'V_MAIN')]", ns).isNotEmpty());

        // D2.3-F2: KEEP_BRANCH against mainline mergeEntity(holderA -> holderExisting) undoes copied IFP & incoming links cleanly
        String keepBranchId = createBranch(pid, rev, "feature/keep-holder-a", OWNER);
        commitBranch(keepBranchId, rev, OWNER, """
            [{"op":"setAnnotation","iri":"%sholderA","predicate":"%s","value":"Holder A Branch","language":"en"}]
            """.formatted(ns, RDFS_LABEL));
        rev = commit(pid, rev, OWNER, """
            [{"op":"mergeEntity","iri":"%sholderA","targetIri":"%sholderExisting"}]
            """.formatted(ns, ns));

        JsonNode keepMr = json.readTree(mvc.perform(post("/api/v1/ontology-branches/{branchId}/merge-requests", keepBranchId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Keep Holder A\",\"description\":\"Undo mainline mergeEntity\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("BLOCKED"))
            .andReturn().getResponse().getContentAsString());
        String keepMrId = keepMr.at("/id").asText();
        String keepConflictKey = findConflictKey(keepMr, ns + "holderA", "ENTITY_LIFECYCLE");
        assertThat(keepConflictKey).isNotBlank();

        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/conflict-resolutions", keepMrId)
                .header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"conflictKey\":\"%s\",\"strategy\":\"KEEP_BRANCH\",\"selectedValues\":[],\"rationale\":\"Keep Holder A distinct\"}".formatted(keepConflictKey)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("DRAFT"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/submission", keepMrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", keepMrId)
                .header("X-Actor-Id", PEER).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"Approved KEEP_BRANCH\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/merge", keepMrId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("MERGED"));

        Model mergedModel = parseTurtle(mvc.perform(get("/api/v1/projects/{id}/exports", pid)
                .param("format", "TURTLE").header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        var holderA = mergedModel.createResource(ns + "holderA");
        var holderExisting = mergedModel.createResource(ns + "holderExisting");
        var badge1 = mergedModel.createResource(ns + "badge1");
        var supervisor = mergedModel.createResource(ns + "supervisor");
        var hasBadge = mergedModel.createProperty(ns + "hasBadge");
        var oversees = mergedModel.createProperty(ns + "oversees");
        assertThat(mergedModel.contains(holderA, hasBadge, badge1)).isTrue();
        assertThat(mergedModel.contains(holderExisting, hasBadge, badge1)).isFalse();
        assertThat(mergedModel.contains(holderA, OWL2.deprecated)).isFalse();
        assertThat(mergedModel.contains(holderA, DCTerms.isReplacedBy)).isFalse();
        assertThat(mergedModel.contains(supervisor, oversees, holderA)).isTrue();
        assertThat(mergedModel.contains(supervisor, oversees, holderExisting)).isFalse();
        assertThat(mergedModel.contains(holderExisting, RDFS.label, mergedModel.createLiteral("Holder Existing", "en"))).isTrue();
    }

    private static String uniqueNs(String slug) {
        return "https://example.org/" + slug + "-" + UUID.randomUUID().toString().substring(0, 8) + "#";
    }

    private JsonNode createProject(String name, String baseIri, String tier, String actor) throws Exception {
        String body = "{\"name\":\"%s\",\"baseIri\":\"%s\",\"defaultLanguage\":\"en\",\"governanceTier\":\"%s\"}"
            .formatted(name, baseIri, tier);
        String raw = mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(raw);
    }

    private void addMember(String projectId, String owner, String actorId, String displayName, List<String> roles) throws Exception {
        mvc.perform(post("/api/v1/projects/{id}/members", projectId)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("actorId", actorId, "displayName", displayName, "roles", roles))))
            .andExpect(status().isCreated());
    }

    private String commit(String projectId, String baseRevision, String actor, String operationsJson) throws Exception {
        String raw = mvc.perform(post("/api/v1/projects/{id}/changesets?enforceGate=true", projectId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content(changeSetPayload(projectId, baseRevision, actor, Instant.now().toString(), operationsJson)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(raw).at("/revision").asText();
    }

    private static String changeSetPayload(String projectId, String baseRevision, String actor, String createdAt, String operationsJson) {
        return """
            {
              "specVersion":"0.1","id":"urn:changeset:%s","projectId":"%s","baseRevision":"%s",
              "source":{"kind":"human","actorId":"%s"},"createdAt":"%s","message":"test commit",
              "operations":%s
            }
            """.formatted(UUID.randomUUID(), projectId, baseRevision, actor, createdAt, operationsJson);
    }

    private String createBranch(String projectId, String baseRevision, String name, String actor) throws Exception {
        String raw = mvc.perform(post("/api/v1/projects/{id}/ontology-branches", projectId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"%s\",\"description\":\"test branch\",\"baseRevision\":\"%s\"}".formatted(name, baseRevision)))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(raw).at("/id").asText();
    }

    private void commitBranch(String branchId, String baseRevision, String actor, String operationsJson) throws Exception {
        mvc.perform(post("/api/v1/ontology-branches/{id}/commits", branchId)
                .header("X-Actor-Id", actor).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseRevision\":\"%s\",\"message\":\"branch edit\",\"operations\":%s}".formatted(baseRevision, operationsJson)))
            .andExpect(status().isCreated());
    }

    private static String findConflictKey(JsonNode mergeRequest, String subject, String predicate) {
        for (JsonNode c : mergeRequest.at("/evidence/conflicts")) {
            if (subject.equals(c.path("subject").asText()) && predicate.equals(c.path("predicate").asText())) {
                return c.path("conflictKey").asText();
            }
        }
        return "";
    }

    private static Model parseTurtle(String turtle) {
        Model model = ModelFactory.createDefaultModel();
        RDFDataMgr.read(model, new ByteArrayInputStream(turtle.getBytes(StandardCharsets.UTF_8)), Lang.TURTLE);
        return model;
    }

    private static String findMergeId(JsonNode detail, String sourceId, String targetId) {
        for (JsonNode m : detail.path("merges")) {
            if (sourceId.equals(m.path("sourceCandidateId").asText())
                && targetId.equals(m.path("targetCandidateId").asText())
                && (m.path("undoneAt").isMissingNode() || m.path("undoneAt").isNull())) {
                return m.path("id").asText();
            }
        }
        return "";
    }

    private static List<String> evidenceOf(JsonNode detail, String candidateId) {
        List<String> list = new ArrayList<>();
        for (JsonNode c : detail.path("candidates")) {
            if (candidateId.equals(c.path("id").asText())) {
                c.path("evidenceBlockIds").forEach(n -> list.add(n.asText()));
            }
        }
        return list;
    }

    private static String decisionOf(JsonNode detail, String candidateId) {
        for (JsonNode c : detail.path("candidates")) {
            if (candidateId.equals(c.path("id").asText())) {
                return c.path("decision").asText();
            }
        }
        return "";
    }
}
