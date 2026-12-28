// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import io.ontogate.ontology.connector.CredentialAliasPolicy;
import io.ontogate.ontology.connector.NetworkAddressGuard;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.DeploymentSecurityGuard;

/**
 * End-to-end regression suite for Governance, Lifecycle, and Security Hardening.
 */
@SpringBootTest(properties = "ontology.platform.dataset-directory=target/test-data/security-hardening-${random.uuid}")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityAndLifecycleHardeningIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbc;

    private static final String OWNER = "urn:user:sec-owner";
    private static final String REVIEWER = "urn:user:sec-reviewer";
    private static final String NS = "https://example.org/sec#";

    @Test
    void cyclicRdfListDoesNotOomGraphAnalytics() throws Exception {
        JsonNode project = createProject("Cyclic RDF List Guard");
        String pid = project.get("id").asText();
        String rev = project.get("revision").asText();

        String cyclicTurtle = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <https://example.org/sec#> .
            ex:A a owl:Class ;
                 rdfs:subClassOf [ a owl:Class ; owl:intersectionOf _:l1 ] .
            ex:B a owl:Class .
            _:l1 rdf:first ex:B ; rdf:rest _:l1 .
            """;

        // Strict default preflight gate must reject malformed cyclic OWL rdf:List syntax (422)
        mvc.perform(post("/api/v1/projects/{pid}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "format", "TURTLE",
                    "content", cyclicTurtle,
                    "baseRevision", rev,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Bypassing preflight gate stores the cyclic list so GraphAnalytics cycle guard is exercised directly
        mvc.perform(post("/api/v1/projects/{pid}/imports", pid)
                .param("enforceGate", "false")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "format", "TURTLE",
                    "content", cyclicTurtle,
                    "baseRevision", rev,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());

        // Must terminate rapidly without OOMKilled (ExitCode=137)
        mvc.perform(get("/api/v1/projects/{pid}/graph-analytics", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.nodeCount").isNumber());
    }

    @Test
    void invalidIriAndInvertedValidityWindowAndMissingRevisionsReturnClean4xx() throws Exception {
        JsonNode project = createProject("Edge Cases");
        String pid = project.get("id").asText();
        String rev = project.get("revision").asText();

        // Invalid IRI with spaces must be rejected (422)
        mvc.perform(post("/api/v1/projects/{pid}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "baseRevision", rev,
                    "operations", List.of(Map.of(
                        "op", "createEntity",
                        "entityType", "Class",
                        "iri", "https://example.org/bad iri with spaces"
                    ))
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Omitted validFrom with past validUntil must be rejected (422)
        mvc.perform(post("/api/v1/projects/{pid}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "baseRevision", rev,
                    "operations", List.of(
                        Map.of("op", "createEntity", "entityType", "Class", "iri", NS + "Item"),
                        Map.of("op", "createEntity", "entityType", "NamedIndividual", "iri", NS + "i1"),
                        Map.of("op", "addAxiom", "axiom", Map.of(
                            "type", "ClassAssertion",
                            "individual", NS + "i1",
                            "classIri", NS + "Item",
                            "validUntil", "2020-01-01T00:00:00Z"
                        ))
                    )
                ))))
            .andExpect(status().isUnprocessableEntity());

        // Blank iri -> 422 (not 500), missing revision -> 404 (not 500)
        mvc.perform(get("/api/v1/projects/{pid}/graph/neighborhood", pid)
                .param("iri", " ")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        String missingRev = "sha256:" + "0".repeat(64);
        mvc.perform(get("/api/v1/projects/{pid}/exports", pid)
                .param("revision", missingRev)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/projects/{pid}/semantic-diff", pid)
                .param("fromRevision", missingRev)
                .param("toRevision", rev)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isNotFound());

        mvc.perform(post("/api/v1/projects/{pid}/restores", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "targetRevision", missingRev,
                    "expectedRevision", rev,
                    "reason", "missing rev probe"
                ))))
            .andExpect(status().isNotFound());
    }

    @Test
    void restoreSyncsTimelineAndTboxOnlyReleaseDoesNotLeakFutureFacts() throws Exception {
        JsonNode project = createProject("Restore And Release Isolation");
        String pid = project.get("id").asText();
        String rev0 = project.get("revision").asText();

        // Commit rev1 (TBox-only revision: defines class & property, zero ABox facts)
        String rev1 = commitChangeSet(pid, rev0, List.of(
            Map.of("op", "createEntity", "entityType", "Class", "iri", NS + "Batch"),
            Map.of("op", "createEntity", "entityType", "DatatypeProperty", "iri", NS + "status"),
            Map.of("op", "setAnnotation", "iri", NS + "Batch", "predicate", "http://www.w3.org/2000/01/rdf-schema#label", "value", "Batch", "language", "en"),
            Map.of("op", "setAnnotation", "iri", NS + "status", "predicate", "http://www.w3.org/2000/01/rdf-schema#label", "value", "Status", "language", "en")
        ));

        // Create & approve review for TBox-only rev1, THEN commit rev2 with future ABox fact, THEN release rev1
        mvc.perform(post("/api/v1/projects/{pid}/members", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("actorId", REVIEWER, "roles", List.of("REVIEWER", "PUBLISHER")))))
            .andExpect(status().isCreated());

        String reviewResp = mvc.perform(post("/api/v1/projects/{pid}/reviews", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("revision", rev1))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        String reviewId = objectMapper.readTree(reviewResp).get("id").asText();

        mvc.perform(post("/api/v1/reviews/{rid}/decisions", reviewId)
                .header("X-Actor-Id", REVIEWER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("decision", "approve", "reason", "Verified"))))
            .andExpect(status().isOk());

        // Commit rev2 with future ABox fact AFTER rev1 was approved
        String rev2 = commitChangeSet(pid, rev1, List.of(
            Map.of("op", "createEntity", "entityType", "NamedIndividual", "iri", NS + "batch1"),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ClassAssertion", "individual", NS + "batch1", "classIri", NS + "Batch")),
            Map.of("op", "addAxiom", "axiom", Map.of(
                "type", "DataPropertyAssertion",
                "subject", NS + "batch1",
                "property", NS + "status",
                "value", "FUTURE_REV2_LEAK"
            ))
        ));

        String relResp = mvc.perform(post("/api/v1/projects/{pid}/releases", pid)
                .header("X-Actor-Id", REVIEWER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("version", "1.0.0", "reviewId", reviewId))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        String releaseId = objectMapper.readTree(relResp).get("releaseId").asText();

        byte[] zipBytes = mvc.perform(get("/api/v1/releases/{id}/package", releaseId)
                .header("X-Actor-Id", REVIEWER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray();

        String timelineTtl = readZipEntry(zipBytes, "timeline.ttl");
        assertThat(timelineTtl).doesNotContain("FUTURE_REV2_LEAK");

        // Restoring from rev2 back to rev1 must close rev2's ABox fact in abox_fact_timeline
        mvc.perform(post("/api/v1/projects/{pid}/restores", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "targetRevision", rev1,
                    "expectedRevision", rev2,
                    "reason", "rollback rev2"
                ))))
            .andExpect(status().isOk());

        String factsJson = mvc.perform(get("/api/v1/projects/{pid}/abox/facts", pid)
                .param("includeBounded", "true")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(factsJson).doesNotContain("FUTURE_REV2_LEAK");
    }

    @Test
    void shaclEntailmentParityAndWarningNonBlocking() throws Exception {
        JsonNode project = createProject("SHACL Entailment Parity");
        String pid = project.get("id").asText();
        String rev = project.get("revision").asText();

        // owl:equivalentClass inferred membership triggers SHACL Violation just like pySHACL(owlrl)
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix ex: <https://example.org/sec#> .
            ex:BaseClass a owl:Class .
            ex:AliasClass a owl:Class ; owl:equivalentClass ex:BaseClass .
            ex:reqCode a owl:DatatypeProperty .
            ex:optNote a owl:DatatypeProperty .
            ex:ind1 a owl:NamedIndividual , ex:AliasClass .
            ex:BaseShape a sh:NodeShape ;
                sh:targetClass ex:BaseClass ;
                sh:property [ sh:path ex:reqCode ; sh:minCount 1 ; sh:severity sh:Violation ] ;
                sh:property [ sh:path ex:optNote ; sh:minCount 1 ; sh:severity sh:Warning ] .
            """;

        mvc.perform(post("/api/v1/projects/{pid}/imports?enforceGate=false", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "format", "TURTLE",
                    "content", ttl,
                    "baseRevision", rev,
                    "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());

        // Should detect exactly 1 sh:Violation (inferred via owl:equivalentClass) while sh:Warning does NOT add to violation count
        mvc.perform(post("/api/v1/projects/{pid}/validation-runs", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.shaclConforms").value(false))
            .andExpect(jsonPath("$.shaclViolationCount").value(1));
    }

    @Test
    void networkGuardCredentialPolicyAndProductionSecurityInvariantsEnforced() {
        // Dangerous PG JDBC parameters, malformed %ZZ, MySQL address=() smuggling, H2 whitespace INIT & private network targets blocked
        assertThatThrownBy(() -> NetworkAddressGuard.verifyJdbcEndpoint(
            "POSTGRESQL", "jdbc:postgresql://db.example.org:5432/app?socketFactory=evil.Factory", false, false))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> NetworkAddressGuard.verifyJdbcEndpoint(
            "POSTGRESQL", "jdbc:postgresql://127.0.0.1:5432/ontogate", false, false))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> NetworkAddressGuard.verifyJdbcEndpoint(
            "POSTGRESQL", "jdbc:postgresql://postgres:5432/ontogate?%ZZ=1", true, false))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> NetworkAddressGuard.verifyJdbcEndpoint(
            "MYSQL", "jdbc:mysql://address=(protocol=tcp)(host=127.0.0.1)(autoDeserialize=true)/db", true, false))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> NetworkAddressGuard.verifyJdbcEndpoint(
            "H2", "jdbc:h2:mem:pwn;INIT = CREATE ALIAS X", true, true))
            .isInstanceOf(AccessDeniedException.class);

        // Default Compose password ontogate-local-dev rejected in PRODUCTION
        assertThatThrownBy(() -> new DeploymentSecurityGuard(
            "PRODUCTION", "SESSION", "", true, "FILE", false,
            false, false, "STANDARD", false, false, "https://app.example.org", "ontogate-local-dev", List.of()))
            .isInstanceOf(IllegalStateException.class);

        // IPv6 ULA (AWS IPv6 IMDS), CGNAT 100.64.0.0/10, 0.0.0.0/8 blocked
        assertThatThrownBy(() -> NetworkAddressGuard.verifyHttpUri(
            URI.create("https://[fd00:ec2::254]/latest/meta-data/"), false, true, "Test"))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> NetworkAddressGuard.verifyHttpUri(
            URI.create("https://100.64.0.1/internal"), false, true, "Test"))
            .isInstanceOf(AccessDeniedException.class);

        // Provider prefix smuggling & reserved platform env prefixes blocked
        Actor actor = new Actor(OWNER, "Owner", "urn:tenant:a", "urn:org:a");
        assertThatThrownBy(() -> CredentialAliasPolicy.requireAuthorized(jdbc, "ENVIRONMENT:SECRET_KEY", actor, "LOCAL"))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> CredentialAliasPolicy.requireAuthorized(jdbc, "ONTOLOGY_DATABASE_PASSWORD", actor, "LOCAL"))
            .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> CredentialAliasPolicy.requireAuthorized(jdbc, "UNREGISTERED_PROD_KEY", actor, "PRODUCTION"))
            .isInstanceOf(AccessDeniedException.class);

        // Production guard enforces allowPrivateNetwork, allowEmbedded, tier, bootstrap, origins, DB password
        assertThatThrownBy(() -> new DeploymentSecurityGuard(
            "PRODUCTION", "SESSION", "", true, "FILE", false,
            true, false, "STANDARD", false, false, "https://app.example.org", "strong-secret", List.of()
        )).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new DeploymentSecurityGuard(
            "PRODUCTION", "SESSION", "", true, "FILE", false,
            false, false, "PRACTICE", false, false, "https://app.example.org", "strong-secret", List.of()
        )).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new DeploymentSecurityGuard(
            "PRODUCTION", "SESSION", "", true, "FILE", false,
            false, false, "STANDARD", false, false, "https://app.example.org", "ontogate", List.of()
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sqlBypassSmugglingGraphUnionDomainAndShaclMaxCountRollForwardHardened() throws Exception {
        // Verify validateSql() blocks dollar-quoting, E'\'' escape literals, U&"..." Unicode identifiers,
        // pg_settings catalog, and *_to_xml* helpers
        var validateSql = io.ontogate.ontology.solution.DatabaseConnectorService.class.getDeclaredMethod("validateSql", String.class);
        validateSql.setAccessible(true);
        for (String payload : List.of(
            "SELECT $a$'$a$ AS q1, pg_sleep(0) AS s, $b$'$b$ AS q2",
            "SELECT $é$'$é$ AS q1, pg_sleep(0) AS s, $é$'$é$ AS q2",
            "SELECT $a$'$a$ AS q1, current_setting($c$server_version$c$) AS v, $b$'$b$ AS q2",
            "SELECT E'\\'' AS q1, pg_sleep(0) AS s, '' AS q2",
            "SELECT U&\"pg\\005fsleep\"(0) AS s",
            "SELECT 1 AS \"a'b\", pg_sleep(0) AS s, 2 AS \"c'd\"",
            "SELECT 1 AS \"a'b\", current_setting('server_version') AS v, 2 AS \"c'd\"",
            "SELECT name, setting FROM pg_settings WHERE name = 'server_version'",
            "SELECT COUNT(*) FROM pg_largeobject",
            "SELECT query_to_xml_and_xmlschema('SELECT 1', true, false, '')",
            "SELECT * FROM (SELECT $a$'$a$ AS q1, id FROM projects LIMIT 1 FOR KEY SHARE) t WHERE q1 <> $b$'$b$"
        )) {
            assertThatThrownBy(() -> {
                try { validateSql.invoke(null, payload); }
                catch (java.lang.reflect.InvocationTargetException wrapped) { throw wrapped.getCause(); }
            }).as("SQL bypass must be rejected: %s", payload).isInstanceOf(AccessDeniedException.class);
        }

        // rdfs:domain / rdfs:range anonymous owl:unionOf expressions extract TBox edges
        JsonNode proj = createProject("Union Domain Range Analytics");
        String pid = proj.get("id").asText();
        String rev = proj.get("revision").asText();
        String unionTtl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix ex: <https://example.org/sec#> .
            ex:D1 a owl:Class .
            ex:D2 a owl:Class .
            ex:R1 a owl:Class .
            ex:R2 a owl:Class .
            ex:rel a owl:ObjectProperty ;
                rdfs:domain [ a owl:Class ; owl:unionOf ( ex:D1 ex:D2 ) ] ;
                rdfs:range [ a owl:Class ; owl:unionOf ( ex:R1 ex:R2 ) ] .
            """;
        mvc.perform(post("/api/v1/projects/{pid}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "format", "TURTLE", "content", unionTtl, "baseRevision", rev, "conflictPolicy", "MERGE"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(get("/api/v1/projects/{pid}/graph-analytics", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.edgeCount").value(4));

        // preflight() + apply() parity for disjoint FunctionalProperty roll-forward under sh:maxCount 1
        JsonNode p2 = createProject("Functional MaxCount Parity");
        String p2Id = p2.get("id").asText();
        String r0 = p2.get("revision").asText();
        String r1 = commitChangeSet(p2Id, r0, List.of(
            Map.of("op", "createEntity", "entityType", "Class", "iri", NS + "Supplier"),
            Map.of("op", "createEntity", "entityType", "DatatypeProperty", "iri", NS + "tier"),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "DatatypePropertyCharacteristic", "property", NS + "tier", "characteristic", "http://www.w3.org/2002/07/owl#FunctionalProperty")),
            Map.of("op", "addShape", "shape", Map.of("id", NS + "TierMaxOne", "targetClass", NS + "Supplier", "path", NS + "tier", "maxCount", 1)),
            Map.of("op", "createEntity", "entityType", "NamedIndividual", "iri", NS + "sup1"),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "ClassAssertion", "individual", NS + "sup1", "classIri", NS + "Supplier")),
            Map.of("op", "addAxiom", "axiom", Map.of("type", "DataPropertyAssertion", "subject", NS + "sup1", "property", NS + "tier", "value", "Q1_VAL", "datatype", "http://www.w3.org/2001/XMLSchema#string", "validFrom", "2026-01-01T00:00:00Z", "validUntil", "2026-03-31T23:59:59Z"))
        ));
        // Disjoint Q2 window with enforceGate=true & active sh:maxCount 1 must pass without manual removeAxiom
        mvc.perform(post("/api/v1/projects/{pid}/changesets", p2Id)
                .param("enforceGate", "true")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "specVersion", "0.1", "id", "urn:changeset:roll-" + UUID.randomUUID(), "projectId", p2Id,
                    "baseRevision", r1, "source", Map.of("kind", "human", "actorId", OWNER),
                    "createdAt", Instant.now().toString(), "message", "disjoint Q2 roll-forward under sh:maxCount 1",
                    "operations", List.of(Map.of("op", "addAxiom", "axiom", Map.of(
                        "type", "DataPropertyAssertion", "subject", NS + "sup1", "property", NS + "tier",
                        "value", "Q2_VAL", "datatype", "http://www.w3.org/2001/XMLSchema#string",
                        "validFrom", "2026-04-01T00:00:00Z", "validUntil", "2026-06-30T23:59:59Z"
                    )))
                ))))
            .andExpect(status().isCreated());
    }

    @Test
    void derivedUnionMaskFirewallRfc7807StrictDecisionsAndFailClosedGates() throws Exception {
        // Derived-table UNION blank-head masking bypass and metadata probes must be rejected
        var validateSql = io.ontogate.ontology.solution.DatabaseConnectorService.class.getDeclaredMethod("validateSql", String.class);
        validateSql.setAccessible(true);
        for (String metadataProbe : List.of(
            "SELECT inet_server_addr() AS ip",
            "SELECT version() AS v",
            "SELECT current_user AS u",
            "SELECT session_user AS su"
        )) {
            assertThatThrownBy(() -> {
                try {
                    validateSql.invoke(null, metadataProbe);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            }).isInstanceOf(AccessDeniedException.class);
        }

        var firewallCls = Class.forName("io.ontogate.ontology.solution.SqlMaskingFirewall");
        var verifyMaskSafety = firewallCls.getDeclaredMethod(
            "verifySqlProjectionMaskSafety", String.class, List.class, Map.class
        );
        verifyMaskSafety.setAccessible(true);
        var maskRule = new io.ontogate.ontology.solution.ConnectorModels.MaskingRule("secret_token", "REDACT", List.of());
        for (String unionBypassSql : List.of(
            "SELECT * FROM (SELECT LOWER('') FROM items UNION ALL SELECT secret_token FROM items) u",
            "SELECT * FROM (SELECT CASE WHEN 1=1 THEN '' END bare_out FROM items UNION ALL SELECT secret_token FROM items) u",
            "SELECT * FROM (SELECT NULL bare_out FROM items UNION ALL SELECT secret_token FROM items) u"
        )) {
            assertThatThrownBy(() -> {
                try {
                    verifyMaskSafety.invoke(null, unionBypassSql, List.of("out_col"), Map.of("secret_token", maskRule));
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            }).isInstanceOf(AccessDeniedException.class);
        }

        // RFC 7807 application/problem+json on 4xx and strict @NotNull Boolean decision DTOs
        mvc.perform(get("/api/v1/projects/{pid}/draft", "urn:project:non-existent-probe")
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isNotFound())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("about:blank"))
            .andExpect(jsonPath("$.status").value(404));

        // Unknown JSON keys fail closed with 400 ProblemDetail; missing @NotNull Boolean fails with 422 ProblemDetail
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", "urn:merge-request:missing")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVED\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/v1/ontology-merge-requests/{id}/decision", "urn:merge-request:missing")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        // Graph Store Protocol endpoint rejects URI #fragment and pre-existing ?graph= query parameter
        JsonNode proj = createProject("Hardening Conformance Checks");
        String pid = proj.get("id").asText();
        mvc.perform(put("/api/v1/projects/{pid}/materialization-graph-store", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"storeKind":"SPARQL_GSP","endpoint":"https://gsp.example.org/data#frag","graphIri":"https://example.org/g","authType":"NONE"}
                    """))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(put("/api/v1/projects/{pid}/materialization-graph-store", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"storeKind":"SPARQL_GSP","endpoint":"https://gsp.example.org/data?graph=https://evil.example/g","graphIri":"https://example.org/g","authType":"NONE"}
                    """))
            .andExpect(status().isUnprocessableEntity());

        // Authenticated storage reconciliation endpoints enforce operations privilege
        String viewer = "urn:user:sec-viewer-" + UUID.randomUUID();
        mvc.perform(post("/api/v1/projects/{pid}/members", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "actorId", viewer, "displayName", "Viewer", "roles", List.of("VIEWER")
                ))))
            .andExpect(status().isCreated());
        mvc.perform(get("/api/v1/health/storage-reconciliations").header("X-Actor-Id", viewer))
            .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/health/storage-reconciliations").header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.namedGraphCount").isNumber());
    }

    @Test
    void sqlMaskingStrengthLatticeNonProjectionAndUserKeywordGuardsEnforced() throws Exception {
        var firewallCls = Class.forName("io.ontogate.ontology.solution.SqlMaskingFirewall");
        var validateSql = firewallCls.getDeclaredMethod("validateSql", String.class);
        var verifyMaskSafety = firewallCls.getDeclaredMethod(
            "verifySqlProjectionMaskSafety", String.class, List.class, Map.class, Map.class
        );
        var verifyAliases = firewallCls.getDeclaredMethod(
            "verifyNoUnmaskedColumnAliases", List.class, List.class, Map.class
        );
        var effectiveStrategy = firewallCls.getDeclaredMethod(
            "effectiveMaskStrategy", Map.class, String.class, String.class
        );
        validateSql.setAccessible(true);
        verifyMaskSafety.setAccessible(true);
        verifyAliases.setAccessible(true);
        effectiveStrategy.setAccessible(true);

        Map<String, String> strategyMap = Map.of(
            "ssn", "REDACT",
            "account_hash", "HASH",
            "phone", "PARTIAL"
        );
        var ssnRule = new io.ontogate.ontology.solution.ConnectorModels.MaskingRule("ssn", "REDACT", List.of("OWNER"));
        var broadRedactRule = new io.ontogate.ontology.solution.ConnectorModels.MaskingRule("broad_secret", "REDACT", List.of("OWNER", "VIEWER"));
        var hashRule = new io.ontogate.ontology.solution.ConnectorModels.MaskingRule("account_hash", "HASH", List.of("OWNER"));
        var partialRule = new io.ontogate.ontology.solution.ConnectorModels.MaskingRule("phone", "PARTIAL", List.of("OWNER"));
        Map<String, io.ontogate.ontology.solution.ConnectorModels.MaskingRule> fullRules = Map.of(
            "ssn", ssnRule,
            "broad_secret", broadRedactRule,
            "account_hash", hashRule,
            "phone", partialRule
        );
        Map<String, String> allMasks = Map.of(
            "ssn", "REDACT",
            "broad_secret", "REDACT",
            "account_hash", "HASH",
            "phone", "PARTIAL"
        );

        // Strategy downgrade via alias or UNION must be rejected with 422
        for (String downgradeSql : List.of(
            "SELECT ssn AS phone FROM customers",
            "SELECT ssn AS account_hash FROM customers",
            "SELECT account_hash AS phone FROM customers",
            "SELECT phone FROM customers UNION ALL SELECT ssn FROM customers",
            "SELECT ssn AS broad_secret FROM customers"
        )) {
            assertThatThrownBy(() -> {
                try {
                    verifyMaskSafety.invoke(null, downgradeSql, List.of(), allMasks, fullRules);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            }).as("Mask downgrade or role widening must be rejected: %s", downgradeSql)
                .isInstanceOf(AccessDeniedException.class);
        }

        // Physical alias metadata check rejects strategy downgrade
        assertThatThrownBy(() -> {
            try {
                verifyAliases.invoke(null, List.of("phone"), List.of("ssn"), strategyMap);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                throw ite.getTargetException();
            }
        }).isInstanceOf(AccessDeniedException.class);

        // effectiveMaskStrategy returns the stronger strategy between label and base column
        assertThat(effectiveStrategy.invoke(null, strategyMap, "phone", "ssn")).isEqualTo("REDACT");
        assertThat(effectiveStrategy.invoke(null, strategyMap, "phone", "account_hash")).isEqualTo("HASH");

        // Non-projection inference guards apply to HASH and PARTIAL strategies (and positional ordinals / ROLLUP)
        for (String inferenceSql : List.of(
            "SELECT account_hash FROM customers WHERE account_hash = 'abc'",
            "SELECT account_hash FROM customers ORDER BY account_hash",
            "SELECT phone FROM customers ORDER BY phone",
            "SELECT phone FROM customers GROUP BY phone",
            "SELECT phone FROM customers WHERE phone = '555-0100'",
            "SELECT phone FROM customers WHERE phone LIKE ?",
            "SELECT account_hash FROM customers ORDER BY 1",
            "SELECT phone FROM customers GROUP BY ROLLUP(created_at)"
        )) {
            assertThatThrownBy(() -> {
                try {
                    verifyMaskSafety.invoke(null, inferenceSql, List.of(), strategyMap, null);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            }).as("Non-projection inference query must be rejected: %s", inferenceSql)
                .isInstanceOf(AccessDeniedException.class);
        }

        // Standalone SQL USER keyword rejected across WHERE / HAVING / ORDER BY, while quoted "user" and :user remain valid
        for (String userProbe : List.of(
            "SELECT id FROM projects WHERE user = 'postgres'",
            "SELECT id FROM projects ORDER BY user",
            "SELECT id FROM projects GROUP BY id HAVING user = 'postgres'"
        )) {
            assertThatThrownBy(() -> {
                try {
                    validateSql.invoke(null, userProbe);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            }).as("Standalone SQL USER keyword must be rejected: %s", userProbe)
                .isInstanceOf(AccessDeniedException.class);
        }
        assertThat(validateSql.invoke(null, "SELECT \"user\" FROM projects WHERE created_by = :user"))
            .isEqualTo("SELECT \"user\" FROM projects WHERE created_by = :user");
    }

    @Test
    void sparql11StrictGrammarMixedCaseApfAndHttpNulDepthHardening() throws Exception {
        JsonNode project = createProject("SPARQL And HTTP Hardening");
        String pid = project.get("id").asText();
        String rev = project.get("revision").asText();

        // SPARQL 1.1 strict grammar rejects ARQ LET extension and mixed-case APF / java: predicates & property paths
        for (String unsafeSparql : List.of(
            "SELECT ?x WHERE { LET (?x := 1) }",
            "SELECT ?s ?o WHERE { ?s <HTTP://JENA.APACHE.ORG/ARQ/property#splitIRI> ?o }",
            "SELECT ?s ?o WHERE { ?s <http://jena.apache.org/ARQ/list#member>+ ?o }",
            "SELECT ?s ?o WHERE { ?s <JAVA:java.lang.Runtime>+ ?o }"
        )) {
            mvc.perform(post("/api/v1/projects/{pid}/abox-queries", pid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of("sparql", unsafeSparql))))
                .andExpect(status().isUnprocessableEntity());
        }

        // RequestTimingFilter rejects NUL bytes in query string / parameter map with RFC 7807 422 and sets security headers
        mvc.perform(get(URI.create("/api/v1/projects/" + pid + "/graph/neighborhood?iri=https://example.org/a%00b"))
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(header().string("Referrer-Policy", "strict-origin-when-cross-origin"))
            .andExpect(header().string("Permissions-Policy", "camera=(), geolocation=(), microphone=()"))
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"));

        // Readiness endpoint exposes Flyway schema metrics alongside standard HTTP response hardening headers
        mvc.perform(get("/api/v1/health/ready"))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(jsonPath("$.components.postgresql.metrics.schemaVersion").value(1))
            .andExpect(jsonPath("$.components.postgresql.metrics.appliedMigrations").value(1));

        // JSON nesting depth > 64 fails closed with RFC 7807 422 even inside valid createEntity ops (and cannot bypass trailing NUL checks)
        StringBuilder deepJson = new StringBuilder();
        for (int i = 0; i < 70; i++) deepJson.append("{\"n\":");
        deepJson.append("\"leaf\"");
        for (int i = 0; i < 70; i++) deepJson.append('}');
        String deepValidOp = "{\"op\":\"createEntity\",\"entityType\":\"Class\",\"iri\":\"https://example.org/deep#C1\",\"extra\":" + deepJson + "}";
        String body = "{\"baseRevision\":\"" + rev + "\",\"operations\":[" + deepValidOp + "]}";
        mvc.perform(post("/api/v1/projects/{pid}/changesets/preflight", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("maximum nesting depth")));

        String smuggleBody = """
            {"specVersion":"0.1","id":"urn:changeset:deep-nul","projectId":"%s","baseRevision":"%s","createdAt":"2026-01-01T00:00:00Z","message":"Depth + NUL check","source":{"kind":"human","actorId":"%s"},"operations":[%s,{"op":"setAnnotation","iri":"https://example.org/deep#C1","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"Bad\\u0000Label","language":"en"}]}
            """.formatted(pid, rev, OWNER, deepValidOp);
        mvc.perform(post("/api/v1/projects/{pid}/changesets", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(smuggleBody))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("maximum nesting depth")));
    }

    @Test
    void materializationUnchangedRunDoesNotShadowRollbackAndTombstoneUsesDateTimeStamp() throws Exception {
        String ns = "https://example.org/mat-rb-" + UUID.randomUUID().toString().substring(0, 6) + "#";
        JsonNode workspace = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Materialization Rollback Suite","summary":"Verify rollback after UNCHANGED and tombstone typing","businessGoal":"Ensure rollback idempotency","baseIri":"%s","defaultLanguage":"en","governanceTier":"PRACTICE","capabilityQuestions":[{"question":"Are rollbacks and tombstones sound?","acceptanceCriteria":"Verified"}]}
                    """.formatted(ns)))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String sid = workspace.at("/solution/id").asText();
        String pid = workspace.at("/solution/ontologyProjectId").asText();

        String rev0 = objectMapper.readTree(mvc.perform(get("/api/v1/projects/{pid}/draft", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();
        commitChangeSet(pid, rev0, List.of(
            Map.of("op", "createEntity", "entityType", "Class", "iri", ns + "Asset"),
            Map.of("op", "createEntity", "entityType", "DatatypeProperty", "iri", ns + "assetLabel")
        ));

        JsonNode ds = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Mock Assets","resourceType":"API","category":"ASSET","tags":["mock"],"connectionMode":"MOCK","endpoint":"","description":"Mock asset feed","mockPayload":"[{\\"assetId\\":\\"A-1\\",\\"label\\":\\"Valve\\"},{\\"assetId\\":\\"A-2\\",\\"label\\":\\"Pump\\"}]"}
                    """))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String dsId = ds.at("/id").asText();
        JsonNode bound = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", dsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"solutionId\":\"%s\"}".formatted(sid)))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String rid = bound.at("/id").asText();

        JsonNode disc = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, rid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String discoveryId = disc.at("/id").asText();
        String scope = disc.at("/operations/0/method").asText() + " " + disc.at("/operations/0/path").asText();

        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"resourceId":"%s","sourceSelector":"$.label","targetIri":"%sassetLabel","mappingKind":"SCALAR","targetClassIri":"%sAsset"}
                    """.formatted(rid, ns, ns)))
            .andExpect(status().isCreated());

        JsonNode plan = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Rollback Plan","resourceId":"%s","discoveryId":"%s","sourceScope":"%s","recordClassIri":"%sAsset","identitySelector":"$.assetId","entityIriPrefix":"%sasset/","rowLimit":50,"nullPolicy":"SKIP_NULL"}
                    """.formatted(rid, discoveryId, scope, ns, ns)))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String planId = plan.at("/id").asText();

        // Run 1 applies 2 records, Run 2 is UNCHANGED, then Run 1 is rolled back
        JsonNode run1 = objectMapper.readTree(mvc.perform(post("/api/v1/materialization-plans/{id}/runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.acceptedCount").value(2))
            .andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("UNCHANGED"));
        mvc.perform(post("/api/v1/materialization-runs/{id}/rollbacks", run1.at("/id").asText())
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ROLLED_BACK"));

        // Run 3 after rollback must re-materialize (SUCCEEDED, not shadowed by Run 2's UNCHANGED record)
        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.acceptedCount").value(2));

        // Configure TOMBSTONE deletion policy, remove A-2 from mock feed, and verify xsd:dateTimeStamp + statementCount
        mvc.perform(put("/api/v1/materialization-plans/{id}/policy", planId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"scheduleKind":"MANUAL","incrementalMode":"FULL","deletionPolicy":"TOMBSTONE","paginationMode":"SINGLE","pageSize":50,"maxPages":1,"batchSize":50,"rateLimitPerMinute":60000,"executionTimeoutSeconds":10,"quarantineRateThreshold":0.5,"failureStreakThreshold":2}
                    """))
            .andExpect(status().isOk());
        mvc.perform(put("/api/v1/data-sources/{id}", dsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"Mock Assets","resourceType":"API","category":"ASSET","tags":["mock"],"status":"ACTIVE","connectionMode":"MOCK","endpoint":"","description":"Mock asset feed","mockPayload":"[{\\"assetId\\":\\"A-1\\",\\"label\\":\\"Valve\\"}]"}
                    """))
            .andExpect(status().isOk());

        JsonNode run4 = objectMapper.readTree(mvc.perform(post("/api/v1/materialization-plans/{id}/production-runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andReturn().getResponse().getContentAsString());
        String run4Id = run4.at("/id").asText();
        Integer actualStmtCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM materialized_statements WHERE run_id = ?",
            Integer.class, run4Id
        );
        assertThat(run4.at("/statementCount").asInt()).isEqualTo(actualStmtCount);
        List<String> tombstoneDatatypes = jdbc.queryForList(
            "SELECT datatype_iri FROM materialized_statements WHERE run_id = ? AND predicate_iri = ?",
            String.class, run4Id, "https://w3id.org/ontogate-workbench/ns/bitemporal#tombstonedAt"
        );
        assertThat(tombstoneDatatypes).containsExactly("http://www.w3.org/2001/XMLSchema#dateTimeStamp");
    }

    private JsonNode createProject(String name) throws Exception {
        String raw = mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", name,
                    "baseIri", NS,
                    "defaultLanguage", "en"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(raw);
    }

    private String commitChangeSet(String pid, String baseRev, List<Map<String, Object>> ops) throws Exception {
        String raw = mvc.perform(post("/api/v1/projects/{pid}/changesets", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "specVersion", "0.1",
                    "id", "urn:changeset:sec-" + UUID.randomUUID(),
                    "projectId", pid,
                    "baseRevision", baseRev,
                    "source", Map.of("kind", "human", "actorId", OWNER),
                    "createdAt", Instant.now().toString(),
                    "message", "security hardening test commit",
                    "operations", ops
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(raw).get("revision").asText();
    }

    private static String readZipEntry(byte[] zipBytes, String entryName) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entryName.equals(entry.getName())) {
                    return new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing ZIP entry: " + entryName);
    }
}
