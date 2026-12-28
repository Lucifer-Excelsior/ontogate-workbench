// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DocumentEvidenceIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void uploadsParsesListsRetriesAndArchivesRealDocumentEvidence() throws Exception {
        String owner = "urn:user:document-owner";
        JsonNode workspace = json.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u6587\u6863\u8bc1\u636e\u9a8c\u6536\u65b9\u6848","summary":"\u9a8c\u8bc1\u8d44\u6599\u5230\u8bc1\u636e\u5757","businessGoal":"\u4ece\u6807\u51c6\u8d44\u6599\u6784\u5efa\u672c\u4f53",
                     "baseIri":"https://example.org/document-evidence#","defaultLanguage":"zh-CN",
                     "capabilityQuestions":[{"question":"\u8bc1\u636e\u6765\u81ea\u54ea\u91cc\uff1f","acceptanceCriteria":"\u53ef\u5b9a\u4f4d\u5230\u539f\u59cb\u6bb5\u843d"}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = workspace.at("/solution/ontologyProjectId").asText();

        mvc.perform(post("/api/v1/projects/{projectId}/members", projectId)
                .header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"actorId\":\"urn:user:document-viewer\",\"displayName\":\"\u8d44\u6599\u89c2\u5bdf\u5458\",\"roles\":[\"VIEWER\"]}"))
            .andExpect(status().isCreated());

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "standard.md",
            "text/markdown",
            """
            # \u6807\u51c6

            \u4e1a\u52a1\u6807\u51c6\u662f\u89c4\u8303\u6587\u4ef6\u7684\u4e00\u79cd\u3002

            ## \u8d23\u4efb\u4e3b\u4f53

            \u8d23\u4efb\u4e3b\u4f53\u5305\u542b\u6807\u51c6\u6761\u6b3e\u3002

            \u4e1a\u52a1\u6807\u51c6\u5fc5\u987b\u5177\u5907\u6807\u51c6\u7f16\u53f7\u3002

            \u6807\u51c6\u7f16\u53f7\u662f\u6307\u7528\u4e8e\u552f\u4e00\u8bc6\u522b\u4e1a\u52a1\u6807\u51c6\u7684\u5b57\u7b26\u4e32\u3002
            """.getBytes(StandardCharsets.UTF_8)
        );
        String response = mvc.perform(multipart("/api/v1/projects/{projectId}/documents", projectId)
                .file(file)
                .param("title", "\u6807\u51c6\u8bc1\u636e\u8d44\u6599")
                .param("language", "zh-CN")
                .header("X-Actor-Id", owner))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.asset.status").value("UPLOADED"))
            .andExpect(jsonPath("$.ocr.configured").value(false))
            .andReturn().getResponse().getContentAsString();
        String documentId = json.readTree(response).at("/asset/id").asText();

        mvc.perform(get("/api/v1/documents/{documentId}", documentId)
                .header("X-Actor-Id", "urn:user:document-outsider"))
            .andExpect(status().isForbidden());

        mvc.perform(multipart("/api/v1/projects/{projectId}/documents", projectId)
                .file(new MockMultipartFile("file", "copy.md", "text/markdown", file.getBytes()))
                .header("X-Actor-Id", owner))
            .andExpect(status().isConflict());

        mvc.perform(post("/api/v1/documents/{documentId}/parse-runs", documentId)
                .header("X-Actor-Id", "urn:user:document-viewer"))
            .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/documents/{documentId}/parse-runs", documentId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.asset.status").value("PARSED"))
            .andExpect(jsonPath("$.asset.blockCount").value(6))
            .andExpect(jsonPath("$.blocks[0].blockKind").value("HEADING"))
            .andExpect(jsonPath("$.blocks[0].locator.line").value(1))
            .andExpect(jsonPath("$.parseRuns[0].status").value("COMPLETED"));

        mvc.perform(post("/api/v1/documents/{documentId}/parse-runs", documentId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.parseRuns.length()").value(1));

        mvc.perform(get("/api/v1/projects/{projectId}/documents", projectId)
                .param("query", "\u8bc1\u636e")
                .param("status", "PARSED")
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].id").value(documentId));

        mvc.perform(post("/api/v1/documents/{documentId}/extraction-batches", documentId)
                .header("X-Actor-Id", "urn:user:document-viewer")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isForbidden());

        String batchResponse = mvc.perform(post("/api/v1/documents/{documentId}/extraction-batches", documentId)
                .header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"configuration\":{\"minimumConfidence\":0.65}}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.batch.status").value("REVIEWING"))
            .andExpect(jsonPath("$.batch.candidateCount").isNumber())
            .andExpect(jsonPath("$.candidates[0].evidenceBlockIds[0]").isNotEmpty())
            .andReturn().getResponse().getContentAsString();
        JsonNode batchJson = json.readTree(batchResponse);
        String batchId = batchJson.at("/batch/id").asText();
        JsonNode candidates = batchJson.path("candidates");
        JsonNode firstClass = null;
        JsonNode secondClass = null;
        for (JsonNode candidate : candidates) {
            if ("CLASS".equals(candidate.path("candidateType").asText())) {
                if (firstClass == null) firstClass = candidate;
                else if (secondClass == null) secondClass = candidate;
            }
        }
        String mergeResponse = mvc.perform(post("/api/v1/document-candidates/{candidateId}/merge", firstClass.path("id").asText())
                .header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetCandidateId\":\"" + secondClass.path("id").asText() + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.merges[0].sourceCandidateId").value(firstClass.path("id").asText()))
            .andExpect(jsonPath("$.merges[0].undoneAt").doesNotExist())
            .andReturn().getResponse().getContentAsString();
        String mergeId = json.readTree(mergeResponse).at("/merges/0/id").asText();
        mvc.perform(patch("/api/v1/document-candidates/{candidateId}/decision", firstClass.path("id").asText())
                .header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"ACCEPTED\",\"reason\":\"\u4e0d\u5e94\u7ed5\u8fc7\u5408\u5e76\"}"))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value(containsString("Undo the duplicate merge")));
        mvc.perform(post("/api/v1/document-candidate-merges/{mergeId}/undo", mergeId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.merges[0].undoneAt").isNotEmpty());

        mvc.perform(get("/api/v1/projects/{projectId}/work-items", projectId)
                .param("status", "OPEN")
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].objectId").value(batchId))
            .andExpect(jsonPath("$[0].sourceType").value("AUTOMATION"));
        for (JsonNode candidate : candidates) {
            mvc.perform(patch("/api/v1/document-candidates/{candidateId}/decision", candidate.path("id").asText())
                    .header("X-Actor-Id", owner)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"decision\":\"ACCEPTED\",\"reason\":\"\u96c6\u6210\u9a8c\u6536\u901a\u8fc7\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("ACCEPTED"));
        }

        mvc.perform(post("/api/v1/document-extraction-batches/{batchId}/preflight", batchId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(true))
            .andExpect(jsonPath("$.acceptedCandidates").value(candidates.size()));

        mvc.perform(post("/api/v1/document-extraction-batches/{batchId}/apply", batchId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.candidateCount").value(candidates.size()))
            .andExpect(jsonPath("$.provenanceCount").isNumber())
            .andExpect(jsonPath("$.resultRevision").value(org.hamcrest.Matchers.startsWith("sha256:")));

        mvc.perform(get("/api/v1/document-extraction-batches/{batchId}", batchId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.batch.status").value("APPLIED"))
            .andExpect(jsonPath("$.decisionHistory.length()").value(greaterThanOrEqualTo(candidates.size() + 2)))
            .andExpect(jsonPath("$.provenance[0].provRelation").value("http://www.w3.org/ns/prov#wasDerivedFrom"));
        mvc.perform(get("/api/v1/projects/{projectId}/work-items", projectId)
                .param("status", "RESOLVED")
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].objectId").value(batchId));
        mvc.perform(get("/api/v1/document-extraction-batches/{batchId}/provenance", batchId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("text/turtle"))
            .andExpect(content().string(containsString("prov:wasDerivedFrom")));

        mvc.perform(delete("/api/v1/documents/{documentId}", documentId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/documents/{documentId}", documentId)
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.asset.status").value("ARCHIVED"));
        mvc.perform(post("/api/v1/documents/{documentId}/parse-runs", documentId)
                .header("X-Actor-Id", owner).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isConflict());
        mvc.perform(get("/api/v1/documents/{documentId}", documentId).header("X-Actor-Id", owner))
            .andExpect(status().isOk()).andExpect(jsonPath("$.asset.status").value("ARCHIVED"));
    }

    @Test
    void resumesAFailedParseFromAPersistedBlockPrefix() throws Exception {
        String owner = "urn:user:document-resume-owner";
        JsonNode workspace = json.readTree(mvc.perform(post("/api/v1/solutions")
                .header("X-Actor-Id", owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"name":"\u65ad\u70b9\u7eed\u8dd1\u9a8c\u6536","summary":"\u9a8c\u8bc1\u89e3\u6790\u6062\u590d","businessGoal":"\u6062\u590d\u8d44\u6599\u89e3\u6790",
                     "baseIri":"https://example.org/resume#","defaultLanguage":"zh-CN",
                     "capabilityQuestions":[{"question":"\u80fd\u5426\u7eed\u8dd1\uff1f","acceptanceCriteria":"\u524d\u7f00\u5757\u4fdd\u6301\u7a33\u5b9a"}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String projectId = workspace.at("/solution/ontologyProjectId").asText();
        MockMultipartFile file = new MockMultipartFile(
            "file", "resume.md", "text/markdown",
            "# \u53ef\u6062\u590d\u6807\u51c6\n\n\u7b2c\u4e00\u6bb5\u5b9a\u4e49\u3002\n\n\u7b2c\u4e8c\u6bb5\u7ea6\u675f\u3002\n".getBytes(StandardCharsets.UTF_8)
        );
        String upload = mvc.perform(multipart("/api/v1/projects/{projectId}/documents", projectId)
                .file(file).param("language", "zh-CN").header("X-Actor-Id", owner))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String documentId = json.readTree(upload).at("/asset/id").asText();
        String failedRun = "urn:document-parse:" + UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
            INSERT INTO document_parse_runs(
                id,document_id,attempt,status,parser_name,parser_version,resumed_from_ordinal,processed_blocks,
                error_code,error_detail,started_by,started_at,completed_at
            ) VALUES (?,?,1,'FAILED','markdown-structure','document-parser/1.1',0,1,'IO_INTERRUPTED','\u6a21\u62df\u4e2d\u65ad',?,?,?)
            """, failedRun, documentId, owner, now, now);
        jdbc.update("""
            INSERT INTO document_blocks(
                id,document_id,parse_run_id,ordinal,block_kind,page_number,heading_level,table_index,row_index,column_index,
                char_start,char_end,text_content,text_sha256,locator_json,created_at
            ) VALUES ('urn:document-block:resume-prefix',?,?,0,'HEADING',NULL,1,NULL,NULL,NULL,0,5,'\u53ef\u6062\u590d\u6807\u51c6',
                      'sha256:test-prefix','{"line":1,"headingLevel":1}',?)
            """, documentId, failedRun, now);
        jdbc.update("UPDATE document_assets SET status='FAILED',block_count=1,parse_error='\u6a21\u62df\u4e2d\u65ad' WHERE id=?", documentId);

        mvc.perform(post("/api/v1/documents/{documentId}/parse-runs", documentId)
                .param("resumeFromOrdinal", "1")
                .header("X-Actor-Id", owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.asset.status").value("PARSED"))
            .andExpect(jsonPath("$.asset.blockCount").value(3))
            .andExpect(jsonPath("$.blocks[0].id").value("urn:document-block:resume-prefix"))
            .andExpect(jsonPath("$.parseRuns[0].resumedFromOrdinal").value(1))
            .andExpect(jsonPath("$.parseRuns[0].processedBlocks").value(2));
    }
}
