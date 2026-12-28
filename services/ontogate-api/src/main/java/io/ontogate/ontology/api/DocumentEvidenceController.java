// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static io.ontogate.ontology.document.DocumentModels.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.databind.JsonNode;

import io.ontogate.ontology.document.DocumentCandidateService;
import io.ontogate.ontology.document.DocumentEvidenceService;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class DocumentEvidenceController {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentEvidenceController.class);
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";
    private final DocumentEvidenceService documents;
    private final DocumentCandidateService candidates;
    private final ActorResolver actors;

    public DocumentEvidenceController(DocumentEvidenceService documents, DocumentCandidateService candidates, ActorResolver actors) {
        this.documents = documents;
        this.candidates = candidates;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/documents")
    public List<DocumentAsset> list(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "") String query,
        @RequestParam(defaultValue = "") String status,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return documents.list(projectId, query, status, actors.resolve(actorId, actorName));
    }

    @PostMapping(value = "/projects/{projectId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentDetail> upload(
        @PathVariable String projectId,
        @RequestPart("file") MultipartFile file,
        @RequestParam(defaultValue = "") String dataSourceId,
        @RequestParam(defaultValue = "") String title,
        @RequestParam(defaultValue = "en") String language,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName,
        HttpServletRequest request
    ) {
        String resolvedDataSourceId = resolveMultipartField(request, "dataSourceId", dataSourceId);
        String resolvedTitle = resolveMultipartField(request, "title", title);
        String resolvedLanguage = resolveMultipartField(request, "language", language);
        return ResponseEntity.status(201).body(
            documents.upload(projectId, resolvedDataSourceId, resolvedTitle, resolvedLanguage, file, actors.resolve(actorId, actorName))
        );
    }

    private static String resolveMultipartField(HttpServletRequest request, String partName, String fallback) {
        if (request == null) return fallback;
        try {
            Part part = request.getPart(partName);
            if (part == null) return fallback;
            Charset charset = StandardCharsets.UTF_8;
            String contentType = part.getContentType();
            if (contentType != null && !contentType.isBlank()) {
                try {
                    MediaType mediaType = MediaType.parseMediaType(contentType);
                    if (mediaType.getCharset() != null) {
                        charset = mediaType.getCharset();
                    }
                } catch (IllegalArgumentException invalidType) {
                    LOG.debug("Ignoring unparseable multipart field Content-Type '{}' for '{}': {}", contentType, partName, invalidType.getMessage());
                }
            }
            try (InputStream in = part.getInputStream()) {
                return new String(in.readAllBytes(), charset);
            }
        } catch (IOException | ServletException error) {
            LOG.debug("Falling back to request parameter for multipart field '{}': {}", partName, error.getMessage());
            return fallback;
        }
    }

    @GetMapping("/documents/{documentId}")
    public DocumentDetail detail(
        @PathVariable String documentId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return documents.detail(documentId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/documents/{documentId}/parse-runs")
    public DocumentDetail parse(
        @PathVariable String documentId,
        @RequestParam(defaultValue = "0") int resumeFromOrdinal,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return documents.parse(documentId, Math.max(0, resumeFromOrdinal), actors.resolve(actorId, actorName));
    }

    @DeleteMapping("/documents/{documentId}")
    public ResponseEntity<Void> archive(
        @PathVariable String documentId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        documents.archive(documentId, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/documents/{documentId}/extraction-batches")
    public List<ExtractionBatch> listBatches(
        @PathVariable String documentId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.list(documentId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/documents/{documentId}/extraction-batches")
    public ResponseEntity<ExtractionBatchDetail> extract(
        @PathVariable String documentId,
        @RequestBody(required = false) ExtractionRequest request,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(candidates.extract(
            documentId, request == null ? null : request.configuration(), actors.resolve(actorId, actorName)
        ));
    }

    @GetMapping("/document-extraction-batches/{batchId}")
    public ExtractionBatchDetail batchDetail(
        @PathVariable String batchId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.detail(batchId, actors.resolve(actorId, actorName));
    }

    @GetMapping(value = "/document-extraction-batches/{batchId}/provenance", produces = "text/turtle")
    public ResponseEntity<byte[]> exportProvenance(
        @PathVariable String batchId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/turtle"))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("document-provenance.ttl").build().toString())
            .body(candidates.provenanceTurtle(batchId, actors.resolve(actorId, actorName)));
    }

    @PatchMapping("/document-candidates/{candidateId}/decision")
    public SemanticCandidate decide(
        @PathVariable String candidateId,
        @RequestBody CandidateDecisionRequest request,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.decide(
            candidateId, request.decision(), request.reason(), request.label(), request.proposedIri(),
            request.operations(), actors.resolve(actorId, actorName)
        );
    }

    @PostMapping("/document-candidates/{candidateId}/undo")
    public SemanticCandidate undo(
        @PathVariable String candidateId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.undo(candidateId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/document-candidates/{candidateId}/merge")
    public ExtractionBatchDetail merge(
        @PathVariable String candidateId,
        @RequestBody CandidateMergeRequest request,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.merge(candidateId, request.targetCandidateId(), actors.resolve(actorId, actorName));
    }

    @PostMapping("/document-candidate-merges/{mergeId}/undo")
    public ExtractionBatchDetail undoMerge(
        @PathVariable String mergeId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.undoMerge(mergeId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/document-extraction-batches/{batchId}/preflight")
    public BatchPreflight preflight(
        @PathVariable String batchId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.preflight(batchId, actors.resolve(actorId, actorName));
    }

    @PostMapping("/document-extraction-batches/{batchId}/apply")
    public BatchApplyResult apply(
        @PathVariable String batchId,
        @RequestHeader(value = ACTOR_ID, required = false) String actorId,
        @RequestHeader(value = ACTOR_NAME, required = false) String actorName
    ) {
        return candidates.apply(batchId, actors.resolve(actorId, actorName));
    }

    public record ExtractionRequest(java.util.Map<String, Object> configuration) {}
    public record CandidateMergeRequest(String targetCandidateId) {}
    public record CandidateDecisionRequest(
        String decision,
        String reason,
        String label,
        String proposedIri,
        JsonNode operations
    ) {}
}
