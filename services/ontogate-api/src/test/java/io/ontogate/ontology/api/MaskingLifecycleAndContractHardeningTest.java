// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import io.ontogate.ontology.changes.ChangeSetRejectedException;
import io.ontogate.ontology.connector.NetworkAddressGuard;
import io.ontogate.ontology.document.DocumentEvidenceService;
import io.ontogate.ontology.materialization.ProductionMaterializationService;
import io.ontogate.ontology.project.IriSyntax;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.semantic.ModelConnectionService;
import io.ontogate.ontology.solution.SolutionService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/masking-lifecycle-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/masking-lifecycle-${random.uuid}"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MaskingLifecycleAndContractHardeningTest {
    private static final String OWNER = "urn:user:hardening-owner";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired ProductionMaterializationService productionMaterializations;
    @Autowired ApiExceptionHandler exceptionHandler;
    @Autowired SolutionService solutions;
    @Autowired DocumentEvidenceService documents;
    @Autowired ModelConnectionService modelConnections;

    @Test
    void sqlMaskingFirewallBlocksDerivedExpressionsUnderMaskedAliasesAndMasksRedactNulls() throws Exception {
        Class<?> firewallCls = Class.forName("io.ontogate.ontology.solution.SqlMaskingFirewall");
        Method verifyMaskSafety = firewallCls.getDeclaredMethod(
            "verifySqlProjectionMaskSafety", String.class, List.class, Map.class, Map.class
        );
        Method maskFn = firewallCls.getDeclaredMethod("mask", Object.class, String.class);
        verifyMaskSafety.setAccessible(true);
        maskFn.setAccessible(true);

        Map<String, String> masks = Map.of(
            "ssn", "REDACT",
            "phone", "PARTIAL",
            "account_hash", "HASH"
        );

        for (String bypassSql : List.of(
            "SELECT substring(ssn, 1, 3) AS ssn FROM customers",
            "SELECT substring(c.phone, 1, 4) AS phone FROM customers c",
            "SELECT coalesce(ssn, 'empty') AS ssn FROM customers",
            "SELECT CASE WHEN ssn = '123' THEN NULL ELSE ssn END AS ssn FROM customers",
            "SELECT CAST(ssn AS VARCHAR) AS ssn FROM customers",
            "SELECT ssn::text AS ssn FROM customers",
            "SELECT ssn || 'x' AS ssn FROM customers",
            "SELECT (ssn) AS ssn FROM customers",
            "SELECT ARRAY[ssn] AS ssn FROM customers",
            "SELECT ROW(ssn) AS ssn FROM customers",
            "SELECT (SELECT ssn FROM customers LIMIT 1) AS ssn FROM dual",
            "SELECT u.ssn FROM (SELECT substring(ssn, 1, 2) AS ssn FROM customers) u",
            "SELECT ssn FROM customers UNION ALL SELECT coalesce(ssn, 'x') AS ssn FROM customers"
        )) {
            assertThatThrownBy(() -> invokeStatic(verifyMaskSafety, bypassSql, List.of(), masks, null))
                .as("Derived expression over masked column must be rejected: %s", bypassSql)
                .isInstanceOf(AccessDeniedException.class)
                .extracting(err -> ((AccessDeniedException) err).status())
                .isEqualTo(422);
        }

        for (String allowedSql : List.of(
            "SELECT ssn FROM customers",
            "SELECT c.ssn AS ssn FROM customers c",
            "SELECT public.customers.ssn FROM public.customers",
            "SELECT c.phone phone FROM customers c",
            "SELECT u.ssn FROM (SELECT ssn FROM customers) u"
        )) {
            invokeStatic(verifyMaskSafety, allowedSql, List.of(), masks, null);
        }

        assertThat(maskFn.invoke(null, null, "REDACT")).isEqualTo("***");
        assertThat(maskFn.invoke(null, "123-45-6789", "REDACT")).isEqualTo("***");
    }

    @Test
    void memberRemovalCleansWatchersAndEditLeasesAndRejectedReviewFallsBackToNullAssignee() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String ns = "https://example.org/member-lifecycle-" + tag + "#";
        String departing = "urn:user:departing-" + tag;
        String reviewer = "urn:user:reviewer-" + tag;

        JsonNode proj = createProject("Member Lifecycle " + tag, ns);
        String pid = proj.at("/id").asText();
        String rev0 = proj.at("/revision").asText();

        mvc.perform(post("/api/v1/projects/{id}/members", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "actorId", departing,
                    "displayName", "Departing Modeler",
                    "roles", List.of("MODELER")
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/{id}/members", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "actorId", reviewer,
                    "displayName", "Peer Reviewer",
                    "roles", List.of("REVIEWER")
                ))))
            .andExpect(status().isCreated());

        // Departing member creates a work item (auto-watching it), acquires an edit lease, and submits a review
        JsonNode workItem = objectMapper.readTree(mvc.perform(post("/api/v1/projects/{id}/work-items", pid)
                .header("X-Actor-Id", departing)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "title", "Inspect class",
                    "description", "Check label",
                    "objectType", "GENERAL",
                    "objectId", pid,
                    "objectLabel", "Project",
                    "objectHref", "/ontology",
                    "priority", "MEDIUM",
                    "assigneeActorId", departing
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String workItemId = workItem.at("/id").asText();

        String classIri = ns + "LeasedClass";
        String rev1 = commitChangeSet(pid, rev0, departing, List.of(
            Map.of("op", "createEntity", "entityType", "Class", "iri", classIri),
            Map.of("op", "setAnnotation", "iri", classIri, "predicate", "http://www.w3.org/2000/01/rdf-schema#label", "value", "Leased Class", "language", "en")
        ));

        mvc.perform(post("/api/v1/projects/{id}/ontology-edit-leases", pid)
                .header("X-Actor-Id", departing)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "termIri", classIri,
                    "component", "TERM",
                    "expectedRevision", rev1,
                    "ttlSeconds", 300
                ))))
            .andExpect(status().isCreated());

        String reviewId = objectMapper.readTree(mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", departing)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("revision", rev1))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        // Remove departing member
        mvc.perform(delete("/api/v1/projects/{id}/members/{member}", pid, departing)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isNoContent());

        Integer watcherCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM collaboration_work_item_watchers WHERE work_item_id = ? AND actor_id = ?",
            Integer.class, workItemId, departing
        );
        assertThat(watcherCount).isZero();

        Integer leaseCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ontology_edit_leases WHERE project_id = ? AND owner_id = ?",
            Integer.class, pid, departing
        );
        assertThat(leaseCount).isZero();

        // Commenting on the work item after member removal must succeed cleanly (no watcher FK violation)
        mvc.perform(post("/api/v1/work-items/{id}/comments", workItemId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("body", "Follow-up after member departure"))))
            .andExpect(status().isCreated());

        // Rejecting the departed submitter's pending review must succeed (automated work item assignee falls back to null)
        mvc.perform(post("/api/v1/reviews/{id}/decisions", reviewId)
                .header("X-Actor-Id", reviewer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "decision", "reject",
                    "reason", "Needs further taxonomy alignment"
                ))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("rejected"));

        String automatedAssignee = jdbc.queryForObject(
            "SELECT assignee_actor_id FROM collaboration_work_items WHERE project_id = ? AND source_key = ?",
            String.class, pid, "review-rejected:" + reviewId
        );
        assertThat(automatedAssignee).isNull();
    }

    @Test
    void materializationPreservesQuarantinedPriorOwlInvariantsAndEnforcesPausedPolicyAndLeaseRules() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String ns = "https://example.org/mat-quarantine-" + tag + "#";

        JsonNode solResp = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Quarantine OWL Solution " + tag,
                    "summary", "Materialization quarantine safety",
                    "businessGoal", "Preserve OWL invariants across partial quarantine",
                    "baseIri", ns,
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE",
                    "capabilityQuestions", List.of(Map.of("question", "Are assets unique by serial?", "acceptanceCriteria", "IFP preserved"))
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String sid = solResp.at("/solution/id").asText();
        String pid = solResp.at("/solution/ontologyProjectId").asText();
        String rev0 = objectMapper.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();

        commitChangeSet(pid, rev0, OWNER, List.of(
            Map.of("op", "createEntity", "entityType", "Class", "iri", ns + "Asset"),
            Map.of("op", "createEntity", "entityType", "Class", "iri", ns + "SerialToken"),
            Map.of("op", "createEntity", "entityType", "ObjectProperty", "iri", ns + "hasSerialToken"),
            Map.of("op", "addAxiom", "axiom", Map.of(
                "type", "ObjectPropertyCharacteristic",
                "property", ns + "hasSerialToken",
                "characteristic", "http://www.w3.org/2002/07/owl#InverseFunctionalProperty"
            )),
            Map.of("op", "createEntity", "entityType", "DatatypeProperty", "iri", ns + "statusCode"),
            Map.of("op", "addShape", "shape", Map.of(
                "id", ns + "AssetStatusShape",
                "targetClass", ns + "Asset",
                "path", ns + "statusCode",
                "datatype", "http://www.w3.org/2001/XMLSchema#string",
                "minCount", 1,
                "pattern", "^OK$",
                "message", "Asset statusCode must equal OK",
                "language", "en"
            ))
        ));

        JsonNode ds = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Mock IFP Feed " + tag,
                    "resourceType", "API",
                    "category", "ASSET",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "IFP mock feed",
                    "mockPayload", "[{\"assetId\":\"A-1\",\"serial\":\"SN-001\",\"status\":\"OK\"}]"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String dsId = ds.at("/id").asText();

        String rid = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", dsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("solutionId", sid))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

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
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "resourceId", rid,
                    "sourceSelector", "$.serial",
                    "targetIri", ns + "hasSerialToken",
                    "mappingKind", "RELATIONSHIP",
                    "targetClassIri", ns + "SerialToken",
                    "lookupSelector", "$.serial"
                ))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "resourceId", rid,
                    "sourceSelector", "$.status",
                    "targetIri", ns + "statusCode",
                    "mappingKind", "SCALAR",
                    "targetClassIri", ns + "Asset"
                ))))
            .andExpect(status().isCreated());

        String planId = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "IFP Plan " + tag,
                    "resourceId", rid,
                    "discoveryId", discoveryId,
                    "sourceScope", scope,
                    "recordClassIri", ns + "Asset",
                    "identitySelector", "$.assetId",
                    "entityIriPrefix", ns + "asset/",
                    "rowLimit", 50,
                    "nullPolicy", "SKIP_NULL"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        // Run 1: A-1 with SN-001 succeeds
        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.acceptedCount").value(1));

        // Run 2: A-1 fails SHACL (so its Run 1 triple A-1 -> SN-001 stays active); A-2 claims SN-001 and must also be quarantined
        mvc.perform(put("/api/v1/data-sources/{id}", dsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Mock IFP Feed " + tag,
                    "resourceType", "API",
                    "category", "ASSET",
                    "tags", List.of("mock"),
                    "status", "ACTIVE",
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "IFP conflict feed",
                    "mockPayload", "[{\"assetId\":\"A-1\",\"serial\":\"SN-002\",\"status\":\"BAD\"},{\"assetId\":\"A-2\",\"serial\":\"SN-001\",\"status\":\"OK\"}]"
                ))))
            .andExpect(status().isOk());

        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.acceptedCount").value(0))
            .andExpect(jsonPath("$.quarantinedCount").value(2));

        // Configure INTERVAL policy, pause it, verify manual /runs returns 409 Conflict
        mvc.perform(put("/api/v1/materialization-plans/{id}/policy", planId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"scheduleKind":"INTERVAL","intervalMinutes":15,"incrementalMode":"FULL","deletionPolicy":"SOFT_DELETE","paginationMode":"SINGLE","pageSize":50,"maxPages":1,"batchSize":50,"rateLimitPerMinute":60000,"executionTimeoutSeconds":30,"quarantineRateThreshold":0.5,"failureStreakThreshold":2}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ACTIVE"))
            .andExpect(jsonPath("$.nextRunAt").isNotEmpty());

        mvc.perform(post("/api/v1/materialization-plans/{id}/policy/pause", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PAUSED"))
            .andExpect(jsonPath("$.nextRunAt").value(org.hamcrest.Matchers.nullValue()));

        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", planId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isConflict());

        // Re-configuring a PAUSED policy must preserve nextRunAt = null
        mvc.perform(put("/api/v1/materialization-plans/{id}/policy", planId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"scheduleKind":"INTERVAL","intervalMinutes":30,"incrementalMode":"FULL","deletionPolicy":"SOFT_DELETE","paginationMode":"SINGLE","pageSize":50,"maxPages":1,"batchSize":50,"rateLimitPerMinute":60000,"executionTimeoutSeconds":30,"quarantineRateThreshold":0.5,"failureStreakThreshold":2}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PAUSED"))
            .andExpect(jsonPath("$.nextRunAt").value(org.hamcrest.Matchers.nullValue()));

        // renewLock must continue renewing locked_until even when policy status is PAUSED
        String lockToken = "urn:materialization-lock:" + UUID.randomUUID();
        OffsetDateTime initialUntil = Instant.now().plusSeconds(10).atOffset(ZoneOffset.UTC);
        jdbc.update(
            "UPDATE materialization_run_policies SET lock_token = ?, locked_until = ? WHERE plan_id = ?",
            lockToken, initialUntil, planId
        );
        Method renewLock = ProductionMaterializationService.class.getDeclaredMethod("renewLock", String.class, String.class);
        renewLock.setAccessible(true);
        ProductionMaterializationService targetService =
            org.springframework.test.util.AopTestUtils.getTargetObject(productionMaterializations);
        renewLock.invoke(targetService, planId, lockToken);
        OffsetDateTime renewedUntil = jdbc.queryForObject(
            "SELECT locked_until FROM materialization_run_policies WHERE plan_id = ?",
            OffsetDateTime.class, planId
        );
        assertThat(renewedUntil).isAfter(initialUntil.plusSeconds(30));
        jdbc.update("UPDATE materialization_run_policies SET lock_token = NULL, locked_until = NULL WHERE plan_id = ?", planId);
    }

    @Test
    void uploadSizeReturns413CsrfCarriesSecurityHeadersAndReadinessExposesTdb2AndJvmMetrics() throws Exception {
        var tooLarge = exceptionHandler.maxUploadSizeExceeded(new MaxUploadSizeExceededException(1024));
        assertThat(tooLarge.getStatusCode().value()).isEqualTo(413);
        assertThat(tooLarge.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(tooLarge.getBody()).isNotNull();
        assertThat(tooLarge.getBody().status()).isEqualTo(413);
        assertThat(tooLarge.getBody().timestamp()).isNotNull();

        var wrappedLimit = exceptionHandler.multipartError(
            new MultipartException("Upload failed", new IllegalStateException("FileSizeLimitExceededException"))
        );
        assertThat(wrappedLimit.getStatusCode().value()).isEqualTo(413);

        var tomcatSizeLimit = exceptionHandler.multipartError(
            new MultipartException("Upload failed", new IllegalStateException("The field file exceeds its maximum permitted size of 20971520 bytes."))
        );
        assertThat(tomcatSizeLimit.getStatusCode().value()).isEqualTo(413);

        var nonSizeIllegalState = exceptionHandler.multipartError(
            new MultipartException("Upload failed", new IllegalStateException("Temporary multipart stream closed"))
        );
        assertThat(nonSizeIllegalState.getStatusCode().value()).isEqualTo(400);

        var malformedMultipart = exceptionHandler.multipartError(new MultipartException("Broken boundary"));
        assertThat(malformedMultipart.getStatusCode().value()).isEqualTo(400);

        // Cross-site CSRF 403 must carry security headers, UTF-8 charset, problem+json, and timestamp
        mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER)
                .header("Origin", "https://evil.example")
                .header("Sec-Fetch-Site", "cross-site")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Blocked\",\"baseIri\":\"https://example.org/csrf#\",\"defaultLanguage\":\"en\"}"))
            .andExpect(status().isForbidden())
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(header().exists("Content-Security-Policy"))
            .andExpect(header().string("Content-Type", org.hamcrest.Matchers.containsString("application/problem+json")))
            .andExpect(jsonPath("$.timestamp").isNotEmpty());

        // /health/ready exposes tdb2.metrics.namedGraphCount and jvm.metrics.maxHeapMiB
        mvc.perform(get("/api/v1/health/ready"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.components.tdb2.metrics.namedGraphCount").isNumber())
            .andExpect(jsonPath("$.components.jvm.status").value("UP"))
            .andExpect(jsonPath("$.components.jvm.metrics.maxHeapMiB").value(org.hamcrest.Matchers.greaterThan(0)))
            .andExpect(jsonPath("$.components.jvm.metrics.availableProcessors").value(org.hamcrest.Matchers.greaterThan(0)));

        // Workbench session PUT enforces SaveOntologyWorkbenchSessionRequest contract strictly
        String tag = UUID.randomUUID().toString().substring(0, 6);
        JsonNode proj = createProject("Workbench Contract " + tag, "https://example.org/wb-" + tag + "#");
        String pid = proj.at("/id").asText();
        mvc.perform(put("/api/v1/projects/{id}/ontology-workbench-session", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(put("/api/v1/projects/{id}/ontology-workbench-session", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"draft\":{},\"redoRevisions\":[],\"unexpected\":true}"))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(put("/api/v1/projects/{id}/ontology-workbench-session", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"draft\":{\"selectedTab\":\"classes\"},\"redoRevisions\":[]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.draft.selectedTab").value("classes"));
    }

    @Test
    void sqlMaskingFirewallBlocksNaturalJoinSetOraclesReverseAliasesAndIriSyntaxBlocksBacktrackingReDoS() throws Exception {
        Class<?> firewallCls = Class.forName("io.ontogate.ontology.solution.SqlMaskingFirewall");
        Method verifyMaskSafety = firewallCls.getDeclaredMethod(
            "verifySqlProjectionMaskSafety", String.class, List.class, Map.class, Map.class
        );
        verifyMaskSafety.setAccessible(true);
        Map<String, String> masks = Map.of("ssn", "REDACT", "phone", "PARTIAL");

        for (String oracleSql : List.of(
            "SELECT id FROM customers NATURAL JOIN orders",
            "SELECT id FROM customers NATURAL LEFT JOIN orders",
            "SELECT ssn FROM customers INTERSECT SELECT ssn FROM customers",
            "SELECT ssn FROM customers EXCEPT SELECT ssn FROM customers",
            "SELECT ssn FROM customers UNION SELECT ssn FROM customers",
            "SELECT ssn FROM customers UNION DISTINCT SELECT ssn FROM customers",
            "SELECT :guess AS ssn FROM customers",
            "SELECT ? AS ssn FROM customers",
            "SELECT '123-45-6789' AS ssn FROM customers",
            "SELECT NULL AS ssn FROM customers",
            "SELECT id AS ssn FROM customers",
            "SELECT ssn FROM customers UNION ALL SELECT 'guess' FROM customers",
            "SELECT ssn FROM customers UNION ALL SELECT id FROM customers"
        )) {
            assertThatThrownBy(() -> invokeStatic(verifyMaskSafety, oracleSql, List.of(), masks, null))
                .as("Masking oracle must be rejected with 422: %s", oracleSql)
                .isInstanceOf(AccessDeniedException.class)
                .extracting(err -> ((AccessDeniedException) err).status())
                .isEqualTo(422);
        }

        invokeStatic(verifyMaskSafety, "SELECT ssn FROM customers UNION ALL SELECT ssn FROM customers", List.of(), masks, null);
        invokeStatic(verifyMaskSafety, "SELECT id FROM customers", List.of(), masks, null);

        for (String unsafeRegex : List.of(
            "(a?){25}a{25}",
            "(?:a?){25}a{25}",
            ".*.*.*.*.*.*z",
            "a+a+a+a+b"
        )) {
            assertThatThrownBy(() -> IriSyntax.requireSafeRegexPattern(unsafeRegex, "pattern"))
                .as("ReDoS pattern must be rejected: %s", unsafeRegex)
                .isInstanceOf(ChangeSetRejectedException.class);
        }
        assertThat(IriSyntax.requireSafeRegexPattern("^https?://[A-Za-z0-9._-]+/[A-Za-z0-9_-]+$", "pattern"))
            .isEqualTo("^https?://[A-Za-z0-9._-]+/[A-Za-z0-9_-]+$");
        assertThat(IriSyntax.requireSafeRegexPattern("^[A-Z]{2,4}-\\d+$", "pattern"))
            .isEqualTo("^[A-Z]{2,4}-\\d+$");
    }

    @Test
    void adHocQueryRunsEnforceActiveResourceMaskingRules() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String modeler = "urn:user:adhoc-mask-modeler-" + tag;
        JsonNode solResp = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "AdHoc Masking " + tag,
                    "summary", "Verify ad-hoc query-runs masking",
                    "businessGoal", "Prevent masking bypass via /query-runs",
                    "baseIri", "https://example.org/adhoc-mask-" + tag + "#",
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE",
                    "capabilityQuestions", List.of(Map.of("question", "Are masked columns enforced on ad-hoc SQL?", "acceptanceCriteria", "Yes"))
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String sid = solResp.at("/solution/id").asText();
        String pid = solResp.at("/solution/ontologyProjectId").asText();

        mvc.perform(post("/api/v1/projects/{id}/members", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "actorId", modeler,
                    "displayName", "AdHoc Modeler",
                    "roles", List.of("MODELER")
                ))))
            .andExpect(status().isCreated());

        JsonNode dbRes = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "AdHoc DB " + tag,
                    "resourceType", "DATABASE",
                    "connectionMode", "READ_ONLY",
                    "endpoint", testDbEndpoint(),
                    "description", "Read-only test DB",
                    "mockPayload", ""
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String rid = dbRes.at("/id").asText();

        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/connector-configurations", sid, rid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "connectorKind", testDbConnectorKind(),
                    "username", testDbUsername(),
                    "credentialAlias", testDbCredentialAlias(),
                    "catalogName", "",
                    "schemaName", "public",
                    "queryTimeoutSeconds", 3,
                    "rowLimit", 5
                ))))
            .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-templates", sid, rid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Masked Base IRI " + tag,
                    "description", "Masks base_iri for non-owners",
                    "statementTemplate", "SELECT id, base_iri FROM projects",
                    "parameters", List.of(),
                    "maskingRules", List.of(Map.of(
                        "column", "base_iri",
                        "strategy", "REDACT",
                        "unmaskedRoles", List.of("OWNER")
                    )),
                    "allowedRoles", List.of("OWNER", "MODELER"),
                    "hourlyQuotaPerActor", 50
                ))))
            .andExpect(status().isCreated());

        // MODELER ad-hoc query projecting masked base_iri must receive redacted values
        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-runs", sid, rid)
                .header("X-Actor-Id", modeler)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sql\":\"SELECT id, base_iri FROM projects\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.rows[0].base_iri").value("***"))
            .andExpect(jsonPath("$.columns[1].masked").value(true));

        // MODELER ad-hoc query projecting only unmasked columns must succeed (template == null guard)
        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-runs", sid, rid)
                .header("X-Actor-Id", modeler)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sql\":\"SELECT id FROM projects\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.rows[0].id").isNotEmpty());

        // MODELER ad-hoc query referencing masked column in WHERE or aliasing literal to masked column must fail closed (422)
        for (String blockedSql : List.of(
            "SELECT id FROM projects WHERE base_iri LIKE '%example%'",
            "SELECT base_iri AS leaked FROM projects",
            "SELECT 'guess' AS base_iri FROM projects"
        )) {
            mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-runs", sid, rid)
                    .header("X-Actor-Id", modeler)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of("sql", blockedSql))))
                .andExpect(status().isUnprocessableEntity());
        }

        // OWNER (in unmaskedRoles) still receives unmasked base_iri
        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-runs", sid, rid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sql\":\"SELECT id, base_iri FROM projects\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.rows[0].base_iri").value(org.hamcrest.Matchers.not("***")));
    }

    @Test
    void httpContractHardeningReturns406Allow405NullableAuthMeEmailAndSinglePassNullByteDecoding() throws Exception {
        // Accept: application/xml returns RFC 7807 406 Not Acceptable
        mvc.perform(get("/api/v1/auth/status").accept(MediaType.APPLICATION_XML))
            .andExpect(status().isNotAcceptable())
            .andExpect(header().string("Content-Type", org.hamcrest.Matchers.containsString("application/problem+json")))
            .andExpect(jsonPath("$.status").value(406))
            .andExpect(jsonPath("$.title").value("Not Acceptable"));

        // 405 Method Not Allowed includes RFC 9110 Allow header
        mvc.perform(delete("/api/v1/health"))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(header().string("Allow", org.hamcrest.Matchers.containsString("GET")))
            .andExpect(header().string("Content-Type", org.hamcrest.Matchers.containsString("application/problem+json")))
            .andExpect(jsonPath("$.status").value(405));

        // LOCAL header-actor without email returns email=null (valid against nullable OpenAPI email schema)
        mvc.perform(get("/api/v1/auth/me").header("X-Actor-Id", "urn:user:local-no-email"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.email").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get("/api/v1/auth/me").header("X-Actor-Id", "mailto:alice@example.org"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.email").value("alice@example.org"));

        // Single-pass NUL decoding allows %2500 (decodes to literal %00) while rejecting %00
        mvc.perform(get(URI.create("/api/v1/projects?q=100%2500")).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk());
        mvc.perform(get(URI.create("/api/v1/projects?q=100%00")).header("X-Actor-Id", OWNER))
            .andExpect(status().isUnprocessableEntity());

        // Responses default to Cache-Control: no-store
        mvc.perform(get("/api/v1/health"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"));

        // Cross-origin Referer without Origin on write request is rejected with 403 ProblemDetails
        mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER)
                .header("Referer", "https://evil.example/csrf-page")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Referer CSRF\",\"baseIri\":\"https://example.org/ref-csrf#\",\"defaultLanguage\":\"en\"}"))
            .andExpect(status().isForbidden())
            .andExpect(header().string("Content-Type", org.hamcrest.Matchers.containsString("application/problem+json")));
    }

    @Test
    void sqlFirewallLexicalScopesRedactProfilesGspPercentDecodingAndJdbcTrailingFailoverHardened() throws Exception {
        Class<?> firewallCls = Class.forName("io.ontogate.ontology.solution.SqlMaskingFirewall");
        Method verifyMaskSafety = firewallCls.getDeclaredMethod(
            "verifySqlProjectionMaskSafety", String.class, List.class, Map.class, Map.class
        );
        Method verifyAttrs = firewallCls.getDeclaredMethod(
            "verifyQualifiedRelationAttributesExist", java.sql.Connection.class, String.class, String.class, Map.class
        );
        verifyMaskSafety.setAccessible(true);
        verifyAttrs.setAccessible(true);

        Map<String, String> masks = Map.of("base_iri", "REDACT");
        try (var conn = jdbc.getDataSource().getConnection()) {
            // PostgreSQL 17 row-serialization & polymorphic output functions blocked
            for (String forbiddenRowSql : List.of(
                "SELECT json_agg_strict(p) FROM projects p",
                "SELECT p.json_agg_strict FROM projects p WHERE EXISTS (SELECT 1 FROM (SELECT 1 AS json_agg_strict) p)",
                "SELECT p.anycompatible_out FROM projects p",
                "SELECT jsonb_to_record(p) FROM projects p",
                "SELECT json_object_agg_unique_strict(p.id, p.base_iri) FROM projects p"
            )) {
                assertThatThrownBy(() -> invokeStatic(verifyMaskSafety, forbiddenRowSql, List.of(), masks, null))
                    .as("Forbidden row-serialization function must be rejected: %s", forbiddenRowSql)
                    .isInstanceOf(AccessDeniedException.class)
                    .extracting(err -> ((AccessDeniedException) err).status())
                    .isEqualTo(422);
            }

            // Aliased parenthesized FROM/JOIN groups rejected
            for (String parenthesizedJoinSql : List.of(
                "SELECT j.id FROM (projects a CROSS JOIN projects b) AS j",
                "SELECT j.id FROM (projects a JOIN projects b ON a.id = b.id) j"
            )) {
                assertThatThrownBy(() -> invokeStatic(verifyMaskSafety, parenthesizedJoinSql, List.of(), masks, null))
                    .as("Aliased parenthesized join group must be rejected: %s", parenthesizedJoinSql)
                    .isInstanceOf(AccessDeniedException.class)
                    .extracting(err -> ((AccessDeniedException) err).status())
                    .isEqualTo(422);
            }

            // Nested WHERE EXISTS subquery cannot shadow outer table alias in lexical scope
            assertThatThrownBy(() -> invokeStatic(
                verifyAttrs, conn,
                "SELECT p.fake_attr FROM projects p WHERE EXISTS (SELECT 1 FROM (SELECT 1 AS fake_attr) p)",
                "public", masks
            ))
                .as("Lexical scope shadowing must be rejected")
                .isInstanceOf(AccessDeniedException.class)
                .extracting(err -> ((AccessDeniedException) err).status())
                .isEqualTo(422);

            assertThatThrownBy(() -> invokeStatic(
                verifyAttrs, conn,
                "SELECT p.id FROM projects p JOIN (SELECT 1 AS id) p ON 1=1",
                "public", masks
            ))
                .as("Duplicate alias within same FROM scope must be rejected")
                .isInstanceOf(AccessDeniedException.class)
                .extracting(err -> ((AccessDeniedException) err).status())
                .isEqualTo(422);

            // Unknown 2-part qualifiers fail closed
            for (String unknownQualSql : List.of(
                "SELECT ghost.id FROM projects p",
                "SELECT public.custom_row_fn(1)"
            )) {
                assertThatThrownBy(() -> invokeStatic(verifyAttrs, conn, unknownQualSql, "public", masks))
                    .as("Unknown 2-part qualifier must fail closed: %s", unknownQualSql)
                    .isInstanceOf(AccessDeniedException.class)
                    .extracting(err -> ((AccessDeniedException) err).status())
                    .isEqualTo(422);
            }

            // Positive controls — valid masked queries continue to pass both checks
            for (String validSql : List.of(
                "SELECT p.id, p.base_iri FROM projects p",
                "SELECT a.id, b.id FROM projects a JOIN projects b ON a.id = b.id",
                "SELECT u.id, u.base_iri FROM (SELECT id, base_iri FROM projects) u",
                "SELECT p.id FROM projects p WHERE EXISTS (SELECT 1 FROM projects q WHERE q.id = p.id)",
                "SELECT p.id, p.base_iri FROM projects p UNION ALL SELECT q.id, q.base_iri FROM projects q"
            )) {
                invokeStatic(verifyMaskSafety, validSql, List.of(), masks, null);
                invokeStatic(verifyAttrs, conn, validSql, "public", masks);
            }
        }

        // Graph Store Protocol rejects percent-encoded, double-encoded, and semicolon-delimited graph/default params
        String tag = UUID.randomUUID().toString().substring(0, 6);
        JsonNode proj = createProject("GSP Percent Guard " + tag, "https://example.org/gsp-pct-" + tag + "#");
        String pid = proj.at("/id").asText();
        for (String smuggledEndpoint : List.of(
            "https://gsp.example.org/data?%67raph=https://evil.example/g",
            "https://gsp.example.org/data?%64efault",
            "https://gsp.example.org/data?%ZZ=1",
            "https://gsp.example.org/data?%2567raph=https://evil.example/g",
            "https://gsp.example.org/data?foo=1;graph=https://evil.example/g",
            "https://gsp.example.org/data?foo=1;default",
            "https://gsp.example.org/data?foo%3bgraph=https://evil.example/g"
        )) {
            mvc.perform(put("/api/v1/projects/{pid}/materialization-graph-store", pid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "storeKind", "SPARQL_GSP",
                        "endpoint", smuggledEndpoint,
                        "graphIri", "https://example.org/g",
                        "authType", "NONE"
                    ))))
                .andExpect(status().isUnprocessableEntity());
        }

        // JDBC trailing comma failover empty host rejected with 422
        assertThatThrownBy(() -> NetworkAddressGuard.verifyJdbcEndpoint(
            "POSTGRESQL", "jdbc:postgresql://postgres:5432,/ontogate", true, false
        ))
            .isInstanceOf(AccessDeniedException.class)
            .extracting(err -> ((AccessDeniedException) err).status())
            .isEqualTo(422);

        // ResourceDiscoveryService suppresses stats & masks NULL sample cells for REDACT columns
        jdbc.execute("CREATE TABLE IF NOT EXISTS aaa_profile_mask_test (id VARCHAR(64) PRIMARY KEY, secret_note VARCHAR(255), public_tag VARCHAR(64))");
        try {
            jdbc.update("DELETE FROM aaa_profile_mask_test");
            jdbc.update("INSERT INTO aaa_profile_mask_test (id, secret_note, public_tag) VALUES ('r1', 'top-secret-alpha', 'tag-1')");
            jdbc.update("INSERT INTO aaa_profile_mask_test (id, secret_note, public_tag) VALUES ('r2', NULL, 'tag-2')");

            JsonNode solResp = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "name", "Profile Masking " + tag,
                        "summary", "Verify REDACT profile suppression",
                        "businessGoal", "Prevent NULL and distribution leakage in discovery profiles",
                        "baseIri", "https://example.org/prof-mask-" + tag + "#",
                        "defaultLanguage", "en",
                        "governanceTier", "PRACTICE",
                        "capabilityQuestions", List.of(Map.of("question", "Are masked column stats suppressed?", "acceptanceCriteria", "Yes"))
                    ))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
            String sid = solResp.at("/solution/id").asText();

            String rid = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", sid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "name", "Profile Mask DB " + tag,
                        "resourceType", "DATABASE",
                        "connectionMode", "READ_ONLY",
                        "endpoint", testDbEndpoint(),
                        "description", "Read-only test DB",
                        "mockPayload", ""
                    ))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).at("/id").asText();

            mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/connector-configurations", sid, rid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "connectorKind", testDbConnectorKind(),
                        "username", testDbUsername(),
                        "credentialAlias", testDbCredentialAlias(),
                        "catalogName", "",
                        "schemaName", "public",
                        "queryTimeoutSeconds", 3,
                        "rowLimit", 10
                    ))))
                .andExpect(status().isCreated());

            mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-templates", sid, rid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "name", "Redact Secret Note " + tag,
                        "description", "Masks secret_note",
                        "statementTemplate", "SELECT id, secret_note FROM aaa_profile_mask_test",
                        "parameters", List.of(),
                        "maskingRules", List.of(Map.of(
                            "column", "secret_note",
                            "strategy", "REDACT",
                            "unmaskedRoles", List.of()
                        )),
                        "allowedRoles", List.of("OWNER", "MODELER"),
                        "hourlyQuotaPerActor", 50
                    ))))
                .andExpect(status().isCreated());

            JsonNode discovery = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, rid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());

            String targetScope = null;
            for (JsonNode op : discovery.path("operations")) {
                if (op.path("path").asText("").toLowerCase(Locale.ROOT).contains("aaa_profile_mask_test")) {
                    targetScope = op.path("method").asText() + " " + op.path("path").asText();
                    break;
                }
            }
            assertThat(targetScope).isNotBlank();

            JsonNode profile = objectMapper.readTree(mvc.perform(post("/api/v1/resource-discoveries/{id}/profiles", discovery.at("/id").asText())
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of("sourceScope", targetScope, "sampleSize", 10))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());

            JsonNode secretField = null;
            for (JsonNode field : profile.path("fields")) {
                if ("secret_note".equalsIgnoreCase(field.path("name").asText())) {
                    secretField = field;
                    break;
                }
            }
            assertThat(secretField).isNotNull();
            assertThat(secretField.path("sensitive").asBoolean()).isTrue();
            assertThat(secretField.path("nullCount").asInt()).isZero();
            assertThat(secretField.path("distinctCount").asInt()).isZero();
            assertThat(secretField.path("uniqueRate").asDouble()).isEqualTo(0.0);
            assertThat(secretField.path("averageLength").asDouble()).isEqualTo(0.0);
            assertThat(secretField.path("minimumValue").isNull()).isTrue();
            assertThat(secretField.path("maximumValue").isNull()).isTrue();
            assertThat(secretField.path("diagnostics").toString()).doesNotContain("null value(s)");

            assertThat(profile.path("sampleRows").size()).isEqualTo(2);
            for (JsonNode row : profile.path("sampleRows")) {
                String maskedVal = null;
                var fieldNames = row.fieldNames();
                while (fieldNames.hasNext()) {
                    String fn = fieldNames.next();
                    if ("secret_note".equalsIgnoreCase(fn)) {
                        maskedVal = row.get(fn).isNull() ? null : row.get(fn).asText();
                    }
                }
                assertThat(maskedVal)
                    .as("Both non-null and NULL cells on REDACT columns must render as masked placeholder")
                    .isEqualTo("••••");
            }
        } finally {
            jdbc.execute("DROP TABLE IF EXISTS aaa_profile_mask_test");
        }
    }

    @Test
    void hardeningEliminatesTenant404OracleAliasLeakageAndRejectsInvalidMockJson() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

        // Cross-tenant existing IDs and nonexistent IDs return identical 404 detail "Resource not found"
        String foreignTenant = "urn:tenant:tenant-iso-" + tag;
        String foreignOrg = "urn:organization:tenant-iso-" + tag;
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO identity_tenants (id, name, slug, status, created_at) VALUES (?, ?, ?, 'ACTIVE', ?)",
            foreignTenant, "Foreign Tenant " + tag, "iso-t-" + tag, now);
        jdbc.update("INSERT INTO identity_organizations (id, tenant_id, name, slug, status, created_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
            foreignOrg, foreignTenant, "Foreign Org " + tag, "iso-o-" + tag, now);
        Actor foreignActor = new Actor("urn:user:tenant-iso-foreign-" + tag, "Foreign Owner", foreignOrg, foreignTenant);
        var foreignSol = solutions.create(
            "Foreign Solution " + tag, "Isolated tenant solution", "Verify 404 parity", "Security", "Engineers",
            "https://example.org/tenant-iso-foreign-" + tag + "#", "en", List.of(), foreignActor
        );
        String foreignSolId = foreignSol.solution().id();
        String foreignPid = foreignSol.solution().ontologyProjectId();
        var foreignDoc = documents.upload(
            foreignPid, null, "Foreign Doc " + tag, "en",
            new MockMultipartFile("file", "foreign.txt", "text/plain", "Isolated evidence".getBytes(StandardCharsets.UTF_8)),
            foreignActor
        );
        String foreignDocId = foreignDoc.asset().id();
        var foreignMc = modelConnections.create(
            foreignPid, "Foreign Model " + tag, "LOCAL_DETERMINISTIC", null, "local-deterministic",
            null, 30, 0.0, 600, 1, null, "DEV_ONLY", foreignActor
        );
        String foreignMcId = foreignMc.id();

        for (String[] pair : List.of(
            new String[] { "/api/v1/solutions/" + foreignSolId, "/api/v1/solutions/urn:solution:missing-" + tag },
            new String[] { "/api/v1/documents/" + foreignDocId, "/api/v1/documents/urn:document:missing-" + tag },
            new String[] {
                "/api/v1/model-connections/" + foreignMcId + "/connection-tests",
                "/api/v1/model-connections/urn:model-connection:missing-" + tag + "/connection-tests"
            }
        )) {
            String foreignDetail = objectMapper.readTree(mvc.perform(get(pair[0]).header("X-Actor-Id", OWNER))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString())
                .path("detail").asText();
            String missingDetail = objectMapper.readTree(mvc.perform(get(pair[1]).header("X-Actor-Id", OWNER))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString())
                .path("detail").asText();
            assertThat(foreignDetail).isEqualTo("Resource not found");
            assertThat(missingDetail).isEqualTo("Resource not found");
        }

        // VIEWER-readable data-source events, connection-tests, and project audit-events never expose credentialAlias
        String secretAlias = "MASKED_SECRET_ALIAS_" + tag.toUpperCase(Locale.ROOT);
        String viewer = "urn:user:audit-viewer-" + tag;
        JsonNode localSol = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Alias Redaction " + tag,
                    "summary", "Verify VIEWER audit redaction",
                    "businessGoal", "No credential alias leakage",
                    "baseIri", "https://example.org/audit-alias-" + tag + "#",
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE",
                    "capabilityQuestions", List.of(Map.of("question", "Are aliases redacted?", "acceptanceCriteria", "Yes"))
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String localSid = localSol.at("/solution/id").asText();
        String localPid = localSol.at("/solution/ontologyProjectId").asText();

        mvc.perform(post("/api/v1/data-sources/credentials")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "alias", secretAlias,
                    "displayName", "Masked Secret Alias",
                    "status", "ACTIVE",
                    "description", "Redaction test credential"
                ))))
            .andExpect(status().isCreated());

        String dsId = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Audit PG Source " + tag,
                    "resourceType", "DATABASE",
                    "category", "GOVERNANCE",
                    "tags", List.of("audit"),
                    "connectionMode", "READ_ONLY",
                    "endpoint", "jdbc:postgresql://standards/catalog",
                    "description", "Alias leakage check",
                    "mockPayload", ""
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        mvc.perform(put("/api/v1/data-sources/{id}/connection-profile", dsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "connectorKind", "POSTGRESQL",
                    "username", "reader",
                    "credentialAlias", secretAlias,
                    "databaseName", "catalog",
                    "schemaName", "public",
                    "authType", "NONE",
                    "openapiUrl", "",
                    "connectTimeoutSeconds", 5
                ))))
            .andExpect(status().isOk());

        mvc.perform(post("/api/v1/data-sources/{id}/connection-tests", dsId)
                .header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated());

        String boundRid = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", dsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("solutionId", localSid))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/connector-configurations", localSid, boundRid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "connectorKind", "POSTGRESQL",
                    "username", "reader",
                    "credentialAlias", secretAlias,
                    "catalogName", "",
                    "schemaName", "public",
                    "queryTimeoutSeconds", 5,
                    "rowLimit", 20
                ))))
            .andExpect(status().isCreated());

        mvc.perform(put("/api/v1/data-sources/{id}/members/{member}", dsId, viewer)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"VIEWER\"}"))
            .andExpect(status().isOk());
        mvc.perform(post("/api/v1/projects/{id}/members", localPid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "actorId", viewer,
                    "displayName", "Audit Viewer",
                    "roles", List.of("VIEWER")
                ))))
            .andExpect(status().isCreated());

        String dsEventsBody = mvc.perform(get("/api/v1/data-sources/{id}/events", dsId).header("X-Actor-Id", viewer))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(dsEventsBody).contains("data-source.connection-profile.updated").doesNotContain(secretAlias);

        String dsTestsBody = mvc.perform(get("/api/v1/data-sources/{id}/connection-tests", dsId).header("X-Actor-Id", viewer))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(dsTestsBody).doesNotContain(secretAlias);

        String auditBody = mvc.perform(get("/api/v1/projects/{id}/audit-events", localPid).header("X-Actor-Id", viewer))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(auditBody).contains("solution.connector.configured").doesNotContain(secretAlias);

        // Invalid MOCK JSON rejected upfront on POST & PUT with 422 and clean error (no Jackson boilerplate)
        String postBadMock = mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Malformed Mock " + tag,
                    "resourceType", "API",
                    "category", "TEST",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Invalid JSON test",
                    "mockPayload", "{ not valid json [[[ "
                ))))
            .andExpect(status().isUnprocessableEntity())
            .andReturn().getResponse().getContentAsString();
        String postBadDetail = objectMapper.readTree(postBadMock).path("detail").asText();
        assertThat(postBadDetail).startsWith("Invalid JSON syntax in MOCK data source payload:");
        assertThat(postBadDetail).doesNotContain("StreamReadFeature").doesNotContain("REDACTED");

        mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Trailing Garbage Mock " + tag,
                    "resourceType", "API",
                    "category", "TEST",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Trailing tokens test",
                    "mockPayload", "{\"ok\":true} trailing"
                ))))
            .andExpect(status().isUnprocessableEntity());

        String validMockId = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Valid Mock " + tag,
                    "resourceType", "API",
                    "category", "TEST",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Valid JSON test",
                    "mockPayload", "[{\"id\":\"1\"}]"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        String putBadMock = mvc.perform(put("/api/v1/data-sources/{id}", validMockId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Valid Mock " + tag,
                    "resourceType", "API",
                    "category", "TEST",
                    "tags", List.of("mock"),
                    "status", "ACTIVE",
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Invalid JSON update",
                    "mockPayload", "{ broken"
                ))))
            .andExpect(status().isUnprocessableEntity())
            .andReturn().getResponse().getContentAsString();
        String putBadDetail = objectMapper.readTree(putBadMock).path("detail").asText();
        assertThat(putBadDetail).startsWith("Invalid JSON syntax in MOCK data source payload:");
        assertThat(putBadDetail).doesNotContain("StreamReadFeature").doesNotContain("REDACTED");

        assertThat(ApiExceptionHandler.sanitizeDetail(
            "Unexpected character at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 3]"
        )).isEqualTo("Unexpected character (line 1, column 3)");
    }

    @Test
    void sqlFirewallBlocksTsStatDynamicEvalOidAliasCastsAndRowSecurityIntrospection() throws Exception {
        Class<?> firewallCls = Class.forName("io.ontogate.ontology.solution.SqlMaskingFirewall");
        Method validateSql = firewallCls.getDeclaredMethod("validateSql", String.class);
        validateSql.setAccessible(true);

        List<String> blockedQueries = List.of(
            "SELECT CAST(ts_stat('SELECT to_tsvector(''simple'', ssn) FROM customers') AS varchar) AS leaked",
            "SELECT * FROM ts_stat('SELECT to_tsvector(''simple'', version())')",
            "SELECT \"ts_stat\"('SELECT to_tsvector(''simple'', current_user)') AS leaked",
            "SELECT ts_debug('english', 'hello') AS dbg",
            "SELECT ts_lexize('english_stem', 'running') AS lex",
            "SELECT ts_parse('default', 'hello') AS parsed",
            "SELECT ts_token_type('default') AS tok",
            "SELECT row_security_active('projects') AS rls",
            "SELECT * FROM xmltable('/a' PASSING '<a/>' COLUMNS x text PATH '.')",
            "SELECT aclexplode(NULL) AS acl",
            "SELECT makeaclitem(10, 10, 'SELECT', false) AS acl",
            "SELECT brin_summarize_new_values('projects') AS b",
            "SELECT brin_summarize_range('projects', 0) AS b",
            "SELECT brin_desummarize_range('projects', 0) AS b",
            "SELECT gin_clean_pending_list('projects') AS g",
            "SELECT query_to_xml('SELECT 1', true, false, '') AS x",
            "SELECT CAST('projects' AS regclass)::oid AS oid_val",
            "SELECT 'projects'::regclass AS rc",
            "SELECT regclass 'projects' AS rc",
            "SELECT CAST('projects' AS \"regclass\") AS rc",
            "SELECT CAST(10 AS regrole)::varchar AS role_name",
            "SELECT 10::regrole AS rr",
            "SELECT CAST(2200 AS regnamespace)::varchar AS ns_name",
            "SELECT 2200::regnamespace AS rn",
            "SELECT CAST('version' AS regproc)::oid AS proc_oid",
            "SELECT 'now()'::regprocedure AS rp",
            "SELECT '+'::regoper AS ro",
            "SELECT '+(integer,integer)'::regoperator AS rop",
            "SELECT 'integer'::regtype AS rt",
            "SELECT 'simple'::regconfig AS rcfg",
            "SELECT 'simple'::regdictionary AS rdict",
            "SELECT 'default'::regcollation AS rcol"
        );
        for (String sql : blockedQueries) {
            assertThatThrownBy(() -> invokeStatic(validateSql, sql))
                .as("Forbidden dynamic SQL / OID alias / catalog introspection query must return 422: %s", sql)
                .isInstanceOf(AccessDeniedException.class)
                .extracting(err -> ((AccessDeniedException) err).status())
                .isEqualTo(422);
        }

        // Verify live /query-runs endpoint also rejects ts_stat, OID alias casts, and row_security_active with 422
        String tag = UUID.randomUUID().toString().substring(0, 6);
        JsonNode solResp = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "SQL Firewall Live " + tag,
                    "summary", "Verify SQL firewall via query-runs",
                    "businessGoal", "Block ts_stat and OID alias casts",
                    "baseIri", "https://example.org/sql-fw-" + tag + "#",
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE",
                    "capabilityQuestions", List.of(Map.of("question", "Are ts_stat and OID casts blocked?", "acceptanceCriteria", "Yes"))
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String sid = solResp.at("/solution/id").asText();
        String rid = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "SQL Firewall DB " + tag,
                    "resourceType", "DATABASE",
                    "connectionMode", "READ_ONLY",
                    "endpoint", testDbEndpoint(),
                    "description", "Read-only test DB",
                    "mockPayload", ""
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/connector-configurations", sid, rid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "connectorKind", testDbConnectorKind(),
                    "username", testDbUsername(),
                    "credentialAlias", testDbCredentialAlias(),
                    "catalogName", "",
                    "schemaName", "public",
                    "queryTimeoutSeconds", 3,
                    "rowLimit", 5
                ))))
            .andExpect(status().isCreated());

        for (String probe : List.of(
            "SELECT CAST(ts_stat('SELECT to_tsvector(''simple'', base_iri) FROM projects') AS varchar) AS leaked",
            "SELECT CAST('projects' AS regclass)::oid AS oid_val",
            "SELECT 10::regrole AS role_name",
            "SELECT row_security_active('projects') AS rls"
        )) {
            mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/query-runs", sid, rid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of("sql", probe))))
                .andExpect(status().isUnprocessableEntity());
        }
    }

    @Test
    void materializationRedactsQuarantineLiteralsEnforcesShClosedParityAndFencesStalePolicyLeases() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String ns = "https://example.org/mat-parity-" + tag + "#";

        // 1) Quarantine raw literal redaction: violating values (SSN-999-88-7777-SECRET and -5) must never appear in preview or quarantine responses
        JsonNode solResp = objectMapper.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Quarantine Redaction & Parity " + tag,
                    "summary", "Verify quarantine literal redaction and sh:closed parity",
                    "businessGoal", "Keep quarantine evidence value-free and review gates unpoisoned",
                    "baseIri", ns,
                    "defaultLanguage", "en",
                    "governanceTier", "PRACTICE",
                    "capabilityQuestions", List.of(Map.of("question", "Are quarantined values omitted?", "acceptanceCriteria", "Yes"))
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String sid = solResp.at("/solution/id").asText();
        String pid = solResp.at("/solution/ontologyProjectId").asText();
        String rev0 = objectMapper.readTree(mvc.perform(get("/api/v1/projects/{id}/draft", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/revision").asText();

        String initialOntologyAndShapes = """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            ex:Customer a owl:Class ; rdfs:label "Customer"@en .
            ex:customerCode a owl:DatatypeProperty ; rdfs:label "Customer Code"@en ; rdfs:domain ex:Customer ; rdfs:range xsd:string .
            ex:customerAge a owl:DatatypeProperty ; rdfs:label "Customer Age"@en ; rdfs:domain ex:Customer ; rdfs:range xsd:integer .

            ex:CustomerShape a sh:NodeShape ;
              sh:targetClass ex:Customer ;
              sh:property [
                sh:path ex:customerCode ;
                sh:minCount 1 ;
                sh:pattern "^CUST-[0-9]{4}$"
              ] ;
              sh:property [
                sh:path ex:customerAge ;
                sh:minCount 1 ;
                sh:minInclusive 0
              ] .

            ex:ClosedAsset a owl:Class ; rdfs:label "Closed Asset"@en .
            ex:assetCode a owl:DatatypeProperty ; rdfs:label "Asset Code"@en ; rdfs:domain ex:ClosedAsset ; rdfs:range xsd:string .
            ex:ClosedAssetShape a sh:NodeShape ;
              sh:targetClass ex:ClosedAsset ;
              sh:closed true ;
              sh:ignoredProperties ( rdf:type owl:sameAs ) ;
              sh:property [
                sh:path ex:assetCode ;
                sh:minCount 1 ;
                sh:datatype xsd:string
              ] .
            """.formatted(ns);
        String rev1 = objectMapper.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "format", "TURTLE",
                    "baseRevision", rev0,
                    "conflictPolicy", "MERGE",
                    "content", initialOntologyAndShapes
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();

        String sensitivePayload = "[{\"cid\":\"C-1\",\"code\":\"CUST-1001\",\"age\":30},{\"cid\":\"C-2\",\"code\":\"SSN-999-88-7777-SECRET\",\"age\":-987654321}]";
        String custDsId = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Customer Feed " + tag,
                    "resourceType", "API",
                    "category", "CRM",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Quarantine redaction mock feed",
                    "mockPayload", sensitivePayload
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        String custRid = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", custDsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("solutionId", sid))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        JsonNode custDisc = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, custRid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String custScope = custDisc.at("/operations/0/method").asText() + " " + custDisc.at("/operations/0/path").asText();

        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid).header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("resourceId", custRid, "sourceSelector", "$.code", "targetIri", ns + "customerCode", "mappingKind", "SCALAR", "targetClassIri", ns + "Customer"))))
            .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid).header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("resourceId", custRid, "sourceSelector", "$.age", "targetIri", ns + "customerAge", "mappingKind", "SCALAR", "targetClassIri", ns + "Customer"))))
            .andExpect(status().isCreated());

        String custPlanId = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Customer Plan " + tag,
                    "resourceId", custRid,
                    "discoveryId", custDisc.at("/id").asText(),
                    "sourceScope", custScope,
                    "recordClassIri", ns + "Customer",
                    "identitySelector", "$.cid",
                    "entityIriPrefix", ns + "customer/",
                    "rowLimit", 50,
                    "nullPolicy", "SKIP_NULL"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        String previewBody = mvc.perform(post("/api/v1/materialization-plans/{id}/previews", custPlanId).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.acceptedCount").value(1))
            .andExpect(jsonPath("$.quarantinedCount").value(1))
            .andReturn().getResponse().getContentAsString();
        assertThat(previewBody).doesNotContain("SSN-999-88-7777-SECRET").doesNotContain("-987654321");

        JsonNode custRun = objectMapper.readTree(mvc.perform(post("/api/v1/materialization-plans/{id}/runs", custPlanId).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PARTIAL"))
            .andExpect(jsonPath("$.acceptedCount").value(1))
            .andExpect(jsonPath("$.quarantinedCount").value(1))
            .andReturn().getResponse().getContentAsString());

        String quarantineBody = mvc.perform(get("/api/v1/materialization-runs/{id}/quarantine", custRun.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(quarantineBody)
            .contains("[raw source value omitted]")
            .contains("PatternConstraintComponent")
            .contains("MinInclusiveConstraintComponent")
            .doesNotContain("SSN-999-88-7777-SECRET")
            .doesNotContain("-987654321");

        // 2) Dual-plane sh:closed parity: un-ignored prov:* must quarantine during materialization and NEVER poison review/quality gates
        String closedDsId = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Closed Asset Feed " + tag,
                    "resourceType", "API",
                    "category", "ASSET",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Closed shape parity feed",
                    "mockPayload", "[{\"aid\":\"A-1\",\"code\":\"AST-100\"}]"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        String closedRid = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", closedDsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("solutionId", sid))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        JsonNode closedDisc = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, closedRid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String closedScope = closedDisc.at("/operations/0/method").asText() + " " + closedDisc.at("/operations/0/path").asText();

        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid).header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("resourceId", closedRid, "sourceSelector", "$.code", "targetIri", ns + "assetCode", "mappingKind", "SCALAR", "targetClassIri", ns + "ClosedAsset"))))
            .andExpect(status().isCreated());

        String closedPlan1 = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Closed Asset Plan v1 " + tag,
                    "resourceId", closedRid,
                    "discoveryId", closedDisc.at("/id").asText(),
                    "sourceScope", closedScope,
                    "recordClassIri", ns + "ClosedAsset",
                    "identitySelector", "$.aid",
                    "entityIriPrefix", ns + "closed-asset/",
                    "rowLimit", 50,
                    "nullPolicy", "SKIP_NULL"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        JsonNode closedRun1 = objectMapper.readTree(mvc.perform(post("/api/v1/materialization-plans/{id}/runs", closedPlan1).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.acceptedCount").value(0))
            .andExpect(jsonPath("$.quarantinedCount").value(1))
            .andReturn().getResponse().getContentAsString());
        String closedQuarantine = mvc.perform(get("/api/v1/materialization-runs/{id}/quarantine", closedRun1.at("/id").asText()).header("X-Actor-Id", OWNER))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(closedQuarantine).contains("ClosedConstraintComponent");

        // Downstream quality run and review submission MUST stay green (0 blockers, NOT poisoned!)
        mvc.perform(post("/api/v1/projects/{id}/quality-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PASSED"))
            .andExpect(jsonPath("$.blockerCount").value(0));
        mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("revision", rev1))))
            .andExpect(status().isCreated());

        // When shape explicitly ignores prov:wasDerivedFrom and prov:wasGeneratedBy, materialization AND downstream review BOTH pass
        String provIgnoredOntologyAndShapes = """
            @prefix ex: <%s> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix prov: <http://www.w3.org/ns/prov#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            ex:ProvAwareAsset a owl:Class ; rdfs:label "Provenance Aware Asset"@en .
            ex:provAssetCode a owl:DatatypeProperty ; rdfs:label "Provenance Asset Code"@en ; rdfs:domain ex:ProvAwareAsset ; rdfs:range xsd:string .
            ex:ProvAwareAssetShape a sh:NodeShape ;
              sh:targetClass ex:ProvAwareAsset ;
              sh:closed true ;
              sh:ignoredProperties ( rdf:type owl:sameAs prov:wasDerivedFrom prov:wasGeneratedBy ) ;
              sh:property [
                sh:path ex:provAssetCode ;
                sh:minCount 1 ;
                sh:datatype xsd:string
              ] .
            """.formatted(ns);
        String rev2 = objectMapper.readTree(mvc.perform(post("/api/v1/projects/{id}/imports", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "format", "TURTLE",
                    "baseRevision", rev1,
                    "conflictPolicy", "MERGE",
                    "content", provIgnoredOntologyAndShapes
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/revision").asText();

        String provDsId = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Prov Aware Asset Feed " + tag,
                    "resourceType", "API",
                    "category", "ASSET",
                    "tags", List.of("mock"),
                    "connectionMode", "MOCK",
                    "endpoint", "",
                    "description", "Closed shape prov-ignored feed",
                    "mockPayload", "[{\"aid\":\"PA-1\",\"code\":\"PROV-100\"}]"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        String provRid = objectMapper.readTree(mvc.perform(post("/api/v1/data-sources/{id}/bindings", provDsId)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("solutionId", sid))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();
        JsonNode provDisc = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, provRid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString());
        String provScope = provDisc.at("/operations/0/method").asText() + " " + provDisc.at("/operations/0/path").asText();

        mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid).header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("resourceId", provRid, "sourceSelector", "$.code", "targetIri", ns + "provAssetCode", "mappingKind", "SCALAR", "targetClassIri", ns + "ProvAwareAsset"))))
            .andExpect(status().isCreated());

        String provPlan = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", "Prov Aware Asset Plan " + tag,
                    "resourceId", provRid,
                    "discoveryId", provDisc.at("/id").asText(),
                    "sourceScope", provScope,
                    "recordClassIri", ns + "ProvAwareAsset",
                    "identitySelector", "$.aid",
                    "entityIriPrefix", ns + "prov-asset/",
                    "rowLimit", 50,
                    "nullPolicy", "SKIP_NULL"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString()).at("/id").asText();

        mvc.perform(post("/api/v1/materialization-plans/{id}/runs", provPlan).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("SUCCEEDED"))
            .andExpect(jsonPath("$.acceptedCount").value(1))
            .andExpect(jsonPath("$.quarantinedCount").value(0));

        mvc.perform(post("/api/v1/projects/{id}/quality-runs", pid).header("X-Actor-Id", OWNER))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PASSED"))
            .andExpect(jsonPath("$.blockerCount").value(0));
        mvc.perform(post("/api/v1/projects/{id}/reviews", pid)
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("revision", rev2))))
            .andExpect(status().isCreated());

        // 3) Stale policy lease-token fencing: if another worker steals lock_token during source read, commit aborts with 409
        final String[] leasePlanHolder = new String[1];
        byte[] apiRows = "[{\"aid\":\"A-LEASE\",\"code\":\"LEASE-OK\"}]".getBytes(StandardCharsets.UTF_8);
        HttpServer apiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        apiServer.createContext("/assets", exchange -> {
            if (leasePlanHolder[0] != null) {
                jdbc.update(
                    "UPDATE materialization_run_policies SET lock_token = 'urn:materialization-lock:stolen', locked_until = ? WHERE plan_id = ?",
                    Instant.now().plusSeconds(120).atOffset(ZoneOffset.UTC), leasePlanHolder[0]
                );
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, apiRows.length);
            try (var body = exchange.getResponseBody()) {
                body.write(apiRows);
            }
        });
        apiServer.start();
        try {
            int apiPort = apiServer.getAddress().getPort();
            JsonNode apiRes = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources", sid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "name", "Lease Fence API " + tag,
                        "resourceType", "API",
                        "connectionMode", "READ_ONLY",
                        "endpoint", "http://127.0.0.1:" + apiPort + "/openapi.json",
                        "description", "Stale lease fencing test source",
                        "mockPayload", ""
                    ))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
            String apiRid = apiRes.at("/id").asText();
            mvc.perform(put("/api/v1/data-sources/{id}/connection-profile", apiRes.at("/dataSourceId").asText())
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"connectorKind\":\"HTTP_OPENAPI\",\"username\":\"\",\"credentialAlias\":\"\",\"databaseName\":\"\",\"schemaName\":\"\",\"authType\":\"NONE\",\"openapiUrl\":\"\",\"connectTimeoutSeconds\":3}"))
                .andExpect(status().isOk());
            String openApiDoc = """
                {"openapi":"3.0.3","info":{"title":"Assets","version":"1.0.0"},"paths":{"/assets":{"get":{"operationId":"listAssets","responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"type":"array","items":{"type":"object","required":["aid","code"],"properties":{"aid":{"type":"string"},"code":{"type":"string"}}}}}}}}}}}}
                """;
            JsonNode apiDisc = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/resources/{rid}/discoveries", sid, apiRid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("inlineDocument", openApiDoc))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
            mvc.perform(post("/api/v1/solutions/{sid}/mappings", sid).header("X-Actor-Id", OWNER).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of("resourceId", apiRid, "sourceSelector", "$.code", "targetIri", ns + "provAssetCode", "mappingKind", "SCALAR", "targetClassIri", ns + "ProvAwareAsset"))))
                .andExpect(status().isCreated());
            String leasePlanId = objectMapper.readTree(mvc.perform(post("/api/v1/solutions/{sid}/materialization-plans", sid)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsBytes(Map.of(
                        "name", "Lease Fence Plan " + tag,
                        "resourceId", apiRid,
                        "discoveryId", apiDisc.at("/id").asText(),
                        "sourceScope", "GET /assets",
                        "recordClassIri", ns + "ProvAwareAsset",
                        "identitySelector", "$.aid",
                        "entityIriPrefix", ns + "lease-asset/",
                        "rowLimit", 50,
                        "nullPolicy", "SKIP_NULL"
                    ))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).at("/id").asText();
            mvc.perform(put("/api/v1/materialization-plans/{id}/policy", leasePlanId)
                    .header("X-Actor-Id", OWNER)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"scheduleKind\":\"MANUAL\",\"incrementalMode\":\"FULL\",\"deletionPolicy\":\"SOFT_DELETE\",\"paginationMode\":\"SINGLE\",\"pageSize\":50,\"maxPages\":1,\"batchSize\":50,\"rateLimitPerMinute\":60000,\"executionTimeoutSeconds\":10,\"quarantineRateThreshold\":0.5,\"failureStreakThreshold\":2}"))
                .andExpect(status().isOk());

            leasePlanHolder[0] = leasePlanId;
            mvc.perform(post("/api/v1/materialization-plans/{id}/runs", leasePlanId).header("X-Actor-Id", OWNER))
                .andExpect(status().isConflict());
            Integer committedStaleStatements = jdbc.queryForObject(
                "SELECT COUNT(*) FROM materialized_statements WHERE plan_id = ?",
                Integer.class, leasePlanId
            );
            assertThat(committedStaleStatements).isZero();
            String survivingToken = jdbc.queryForObject(
                "SELECT lock_token FROM materialization_run_policies WHERE plan_id = ?",
                String.class, leasePlanId
            );
            assertThat(survivingToken).isEqualTo("urn:materialization-lock:stolen");
            jdbc.update("UPDATE materialization_run_policies SET lock_token = NULL, locked_until = NULL WHERE plan_id = ?", leasePlanId);
        } finally {
            apiServer.stop(0);
        }
    }

    private String testDbEndpoint() throws Exception {
        try (var conn = jdbc.getDataSource().getConnection()) {
            String url = conn.getMetaData().getURL();
            int semi = url.indexOf(';');
            return semi > 0 ? url.substring(0, semi) : url;
        }
    }

    private String testDbConnectorKind() throws Exception {
        return testDbEndpoint().startsWith("jdbc:postgresql:") ? "POSTGRESQL" : "H2";
    }

    private String testDbUsername() throws Exception {
        try (var conn = jdbc.getDataSource().getConnection()) {
            String user = conn.getMetaData().getUserName();
            return (user != null && !user.isBlank()) ? user : "sa";
        }
    }

    private String testDbCredentialAlias() throws Exception {
        return testDbEndpoint().startsWith("jdbc:postgresql:") ? "TEST_PG" : "TEST_H2";
    }

    private JsonNode createProject(String name, String baseIri) throws Exception {
        String raw = mvc.perform(post("/api/v1/projects")
                .header("X-Actor-Id", OWNER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "name", name,
                    "baseIri", baseIri,
                    "defaultLanguage", "en"
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(raw);
    }

    private String commitChangeSet(String pid, String baseRev, String actorId, List<Map<String, Object>> ops) throws Exception {
        String raw = mvc.perform(post("/api/v1/projects/{pid}/changesets", pid)
                .header("X-Actor-Id", actorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                    "specVersion", "0.1",
                    "id", "urn:changeset:" + UUID.randomUUID(),
                    "projectId", pid,
                    "baseRevision", baseRev,
                    "source", Map.of("kind", "human"),
                    "createdAt", Instant.now().toString(),
                    "message", "Test change",
                    "operations", ops
                ))))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(raw).at("/revision").asText();
    }

    private static Object invokeStatic(Method method, Object... args) throws Exception {
        try {
            return method.invoke(null, args);
        } catch (InvocationTargetException ite) {
            if (ite.getTargetException() instanceof Exception ex) throw ex;
            if (ite.getTargetException() instanceof Error err) throw err;
            throw new RuntimeException(ite.getTargetException());
        }
    }
}
