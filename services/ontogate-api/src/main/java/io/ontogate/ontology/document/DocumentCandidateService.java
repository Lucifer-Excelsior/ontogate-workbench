// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import static io.ontogate.ontology.document.DocumentModels.*;

import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.XSD;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.changes.AiChangeProposalService;
import io.ontogate.ontology.changes.ChangeSetPreflightConflict;
import io.ontogate.ontology.changes.ChangeSetRequest;
import io.ontogate.ontology.changes.ChangeSetService;
import io.ontogate.ontology.collaboration.CollaborationService;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.semantic.ModelConnectionModels.ModelConnection;
import io.ontogate.ontology.semantic.ModelConnectionService.StructuredGenerationResult;
import io.ontogate.ontology.semantic.ModelConnectionService;
import io.ontogate.ontology.validation.ValidationService;
import io.ontogate.ontology.validation.ValidationService.ValidationResult;

@Service
public class DocumentCandidateService {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentCandidateService.class);
    private static final Pattern DEFINITION = Pattern.compile("^\\s*([^\\uFF0C\\u3002\\uFF1B:\\uFF1A]{2,32})\\s*(?:\\u662F\\u6307|\\u6307\\u7684\\u662F|\\u5B9A\\u4E49\\u4E3A)\\s*([^\\u3002]{4,240})");
    private static final Pattern SUBCLASS = Pattern.compile("^\\s*([^\\uFF0C\\u3002\\uFF1B]{2,28})\\s*(?:\\u662F|\\u5C5E\\u4E8E)\\s*([^\\uFF0C\\u3002\\uFF1B]{2,28}?)(?:\\u7684\\u4E00\\u79CD|\\u4E4B\\u4E00)[\\uFF0C\\u3002\\uFF1B]?");
    private static final Pattern RELATION = Pattern.compile("^\\s*([^\\uFF0C\\u3002\\uFF1B]{2,24})\\s*(\\u5305\\u542B|\\u5305\\u62EC|\\u62E5\\u6709|\\u91C7\\u7528|\\u4F9D\\u636E|\\u9002\\u7528\\u4E8E)\\s*([^\\uFF0C\\u3002\\uFF1B]{2,24})");
    private static final Pattern REQUIRED = Pattern.compile("^\\s*([^\\uFF0C\\u3002\\uFF1B]{2,24})\\s*(?:\\u5FC5\\u987B|\\u5E94\\u5F53|\\u81F3\\u5C11)\\s*(?:\\u6709|\\u5305\\u542B|\\u5177\\u5907)\\s*([^\\uFF0C\\u3002\\uFF1B]{2,24})");
    private static final Pattern EN_DEFINITION = Pattern.compile("(?i)^\\s*([A-Za-z][A-Za-z0-9 _-]{1,48}?)\\s+(?:is defined as|refers to|means)\\s+([^.]{4,240})");
    private static final Pattern EN_SUBCLASS = Pattern.compile("(?i)^\\s*([A-Za-z][A-Za-z0-9 _-]{1,40}?)\\s+(?:is a subclass of|is a kind of|is a type of|is a specialization of)\\s+([A-Za-z][A-Za-z0-9 _-]{1,40}?)\\s*[.,;]?$");
    private static final Pattern EN_REQUIRED = Pattern.compile("(?i)^\\s*([A-Za-z][A-Za-z0-9 _-]{1,36}?)\\s+(?:must|shall)\\s+(?:have|contain|include|specify)\\s+(?:a\\s+|an\\s+)?([A-Za-z][A-Za-z0-9 _-]{1,36}?)\\s*[.,;]?$");
    private static final Pattern EN_RELATION = Pattern.compile("(?i)^\\s*([A-Za-z][A-Za-z0-9 _-]{1,36}?)\\s+(contains|includes|uses|applies to|depends on|references)\\s+(?:a\\s+|an\\s+)?([A-Za-z][A-Za-z0-9 _-]{1,36}?)\\s*[.,;]?$");
    private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
    private static final String SKOS_DEFINITION = "http://www.w3.org/2004/02/skos/core#definition";
    private static final String PROV_DERIVED = "http://www.w3.org/ns/prov#wasDerivedFrom";
    private static final Set<String> DECISIONS = Set.of("PENDING", "ACCEPTED", "REJECTED");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectAccessService access;
    private final ProjectService projects;
    private final ChangeSetService changes;
    private final AuditService audit;
    private final CollaborationService collaboration;
    private final ValidationService validation;
    private final ModelConnectionService modelConnections;
    private final org.springframework.transaction.support.TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentCandidateService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        ProjectAccessService access,
        ProjectService projects,
        ChangeSetService changes,
        AuditService audit,
        CollaborationService collaboration,
        ValidationService validation,
        ModelConnectionService modelConnections,
        org.springframework.transaction.PlatformTransactionManager transactionManager
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.access = access;
        this.projects = projects;
        this.changes = changes;
        this.audit = audit;
        this.collaboration = collaboration;
        this.validation = validation;
        this.modelConnections = modelConnections;
        this.txTemplate = transactionManager == null ? null : new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    public DocumentCandidateService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        ProjectAccessService access,
        ProjectService projects,
        ChangeSetService changes,
        AuditService audit,
        CollaborationService collaboration,
        ValidationService validation,
        ModelConnectionService modelConnections
    ) {
        this(jdbc, json, access, projects, changes, audit, collaboration, validation, modelConnections, null);
    }

    public DocumentCandidateService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        ProjectAccessService access,
        ProjectService projects,
        ChangeSetService changes,
        AuditService audit,
        CollaborationService collaboration,
        ValidationService validation
    ) {
        this(jdbc, json, access, projects, changes, audit, collaboration, validation, null, null);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public ExtractionBatchDetail extract(String documentId, Map<String, Object> configuration, Actor actor) {
        DocumentAsset asset = requiredDocument(documentId);
        access.requireRole(asset.projectId(), actor, ProjectRole.MODELER);
        if (!"PARSED".equals(asset.status())) throw invalid("Document must be parsed before candidate extraction");
        var project = projects.get(asset.projectId());
        String id = "urn:document-extraction:" + UUID.randomUUID();
        Map<String, Object> config = configuration == null ? Map.of() : configuration;
        ModelConnection externalModel = resolveExtractionModelConnection(asset.projectId(), config, actor);
        boolean useLlm = externalModel != null && !"LOCAL_DETERMINISTIC".equals(externalModel.providerKind());
        String batchMethod = useLlm ? "LLM_STRUCTURED" : "RULES";
        String batchModelName = externalModel != null ? externalModel.modelName() : "ontogate-document-rules";
        String batchModelVersion = useLlm ? externalModel.providerKind() : "1.0";

        List<DocumentBlock> blocks = blocks(documentId);
        String language = text(asset.language()).isBlank() ? "en" : text(asset.language());
        LinkedHashMap<String, PendingCandidate> generated = new LinkedHashMap<>();
        if (useLlm) {
            extractCandidatesViaModelConnection(asset.projectId(), project.baseIri(), blocks, language, externalModel, generated, actor);
        } else {
        for (DocumentBlock block : blocks) {
            String content = compact(block.text());
            if ("HEADING".equals(block.blockKind()) && content.length() >= 2 && content.length() <= 80) {
                addEntity(generated, project.baseIri(), content, "CLASS", "Class", block.id(), language, .86,
                    "Section headings typically denote core domain concepts");
            }
            if ("TABLE_CELL".equals(block.blockKind()) && Integer.valueOf(0).equals(block.rowIndex())
                && content.length() >= 2 && content.length() <= 48) {
                addEntity(generated, project.baseIri(), content, "DATATYPE_PROPERTY", "DatatypeProperty", block.id(), language, .72,
                    "Table headers typically denote structured datatype properties");
            }
            for (String rawSentence : content.split("(?:(?<=[.\\u3002;\\uFF1B])\\s+|\\R+)")) {
                String sentence = compact(rawSentence);
                if (sentence.isEmpty()) continue;
                Matcher definition = DEFINITION.matcher(sentence);
                Matcher enDefinition = EN_DEFINITION.matcher(sentence);
                if (definition.find()) {
                    addDefinitionCandidate(generated, project.baseIri(), clean(definition.group(1)), clean(definition.group(2)), block.id(), language);
                } else if (enDefinition.find()) {
                    addDefinitionCandidate(generated, project.baseIri(), clean(enDefinition.group(1)), clean(enDefinition.group(2)), block.id(), language);
                }
                Matcher subclass = SUBCLASS.matcher(sentence);
                Matcher enSubclass = EN_SUBCLASS.matcher(sentence);
                if (subclass.find()) {
                    addSubclassCandidate(generated, project.baseIri(), clean(subclass.group(1)), clean(subclass.group(2)), block.id(), language);
                } else if (enSubclass.find()) {
                    addSubclassCandidate(generated, project.baseIri(), clean(enSubclass.group(1)), clean(enSubclass.group(2)), block.id(), language);
                }
                boolean matchedRequired = false;
                Matcher required = REQUIRED.matcher(sentence);
                Matcher enRequired = EN_REQUIRED.matcher(sentence);
                if (required.find()) {
                    matchedRequired = true;
                    addRequiredCandidate(generated, project.baseIri(), clean(required.group(1)), clean(required.group(2)), block.id(), language);
                } else if (enRequired.find()) {
                    matchedRequired = true;
                    addRequiredCandidate(generated, project.baseIri(), clean(enRequired.group(1)), clean(enRequired.group(2)), block.id(), language);
                }
                if (!matchedRequired) {
                    Matcher relation = RELATION.matcher(sentence);
                    Matcher enRelation = EN_RELATION.matcher(sentence);
                    if (relation.find()) {
                        addRelation(generated, project.baseIri(), clean(relation.group(1)), clean(relation.group(2)),
                            clean(relation.group(3)), block.id(), language, .75, "Extracted from a subject-predicate-object relation pattern");
                    } else if (enRelation.find()) {
                        addRelation(generated, project.baseIri(), clean(enRelation.group(1)), clean(enRelation.group(2)),
                            clean(enRelation.group(3)), block.id(), language, .75, "Extracted from a subject-predicate-object relation pattern");
                    }
                }
            }
        }
        }
        Set<String> referencedClassIris = new java.util.HashSet<>();
        for (PendingCandidate pc : generated.values()) {
            for (JsonNode opNode : pc.operations()) {
                String opKind = opNode.path("op").asText();
                if ("addAxiom".equals(opKind)) {
                    JsonNode ax = opNode.path("axiom");
                    for (String k : List.of("subClass", "superClass", "domain", "range", "classIri", "disjointClass", "equivalentClass")) {
                        if (ax.hasNonNull(k) && ax.get(k).isTextual()) referencedClassIris.add(ax.get(k).asText());
                    }
                } else if ("addShape".equals(opKind)) {
                    JsonNode sh = opNode.path("shape");
                    if (sh.hasNonNull("targetClass")) referencedClassIris.add(sh.get("targetClass").asText());
                } else if ("setAnnotation".equals(opKind) && SKOS_DEFINITION.equals(opNode.path("predicate").asText())) {
                    referencedClassIris.add(opNode.path("iri").asText());
                }
            }
        }
        Set<String> propertyIris = generated.values().stream()
            .filter(value -> "DATATYPE_PROPERTY".equals(value.type()) || "OBJECT_PROPERTY".equals(value.type()))
            .map(PendingCandidate::iri)
            .collect(java.util.stream.Collectors.toSet());
        generated.entrySet().removeIf(entry ->
            "CLASS".equals(entry.getValue().type())
                && propertyIris.contains(entry.getValue().iri())
                && !referencedClassIris.contains(entry.getValue().iri())
        );
        pruneAmbiguousRelationDomainRanges(generated, project.ontology());

        return inTx(() -> {
            lockProject(asset.projectId());
            access.requireRole(asset.projectId(), actor, ProjectRole.MODELER);
            String lockedStatus = jdbc.query(
                "SELECT status FROM document_assets WHERE id=? FOR UPDATE",
                (rs, row) -> rs.getString("status"), documentId
            ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Document asset not found"));
            if (!"PARSED".equals(lockedStatus)) {
                throw new AccessDeniedException(409, "Document asset is no longer in PARSED status for candidate extraction");
            }
            Instant commitNow = Instant.now();
            int count = generated.size();
            jdbc.update("""
                INSERT INTO document_extraction_batches(
                    id,project_id,document_id,base_revision,method,model_name,model_version,configuration_json,status,
                    candidate_count,decided_count,created_by,created_at,updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,0,?,?,?)
                """, id, asset.projectId(), documentId, project.revision(), batchMethod, batchModelName, batchModelVersion,
                write(config), count == 0 ? "EMPTY" : "REVIEWING", count, actor.id(), offset(commitNow), offset(commitNow));
            for (PendingCandidate candidate : generated.values()) {
                insertCandidate(id, candidate, commitNow);
            }
            audit.record(asset.projectId(), "document.candidates-extracted", actor.id(), id, project.revision(),
                "Generated " + count + " addressable semantic candidates from " + blocks.size() + " evidence blocks");
            if (count > 0) collaboration.upsertAutomated(
                asset.projectId(), taskSource(id), "Review document semantic candidates: " + asset.title(),
                "Review " + count + " candidates against source evidence, accept/reject/edit items, then run server-side semantic preflight.",
                "ONTOLOGY_CHANGE", id, asset.title(), "/documents?project=" + encode(asset.projectId()),
                "HIGH", actor.id(), "urn:system:document-extraction"
            );
            return detail(id, actor);
        });
    }

    private ModelConnection resolveExtractionModelConnection(String projectId, Map<String, Object> config, Actor actor) {
        if (modelConnections == null || config == null || config.isEmpty()) return null;
        String connId = config.get("connectionId") == null ? "" : text(String.valueOf(config.get("connectionId")));
        String modelVal = config.get("model") == null ? "" : text(String.valueOf(config.get("model")));
        if (!connId.isBlank() && !"local-deterministic".equalsIgnoreCase(connId)) {
            ModelConnection conn = modelConnections.connection(connId, actor);
            if (!projectId.equals(conn.projectId())) throw invalid("Model connection belongs to another project");
            return conn;
        }
        if (!modelVal.isBlank() && !"local-deterministic".equalsIgnoreCase(modelVal) && !"ontogate-document-rules".equalsIgnoreCase(modelVal)) {
            for (ModelConnection c : modelConnections.list(projectId, actor)) {
                if ("ACTIVE".equals(c.status())
                    && (modelVal.equals(c.id()) || modelVal.equalsIgnoreCase(c.name()) || modelVal.equalsIgnoreCase(c.modelName()))) {
                    return c;
                }
            }
        }
        return null;
    }

    private void extractCandidatesViaModelConnection(
        String projectId, String baseIri, List<DocumentBlock> blocks, String language,
        ModelConnection connection, LinkedHashMap<String, PendingCandidate> generated, Actor actor
    ) {
        if (blocks.isEmpty()) return;
        Set<String> validBlockIds = blocks.stream().map(DocumentBlock::id).collect(java.util.stream.Collectors.toSet());
        String fallbackBlockId = blocks.getFirst().id();
        StringBuilder evidencePrompt = new StringBuilder();
        int limit = Math.min(blocks.size(), 60);
        for (int i = 0; i < limit; i++) {
            DocumentBlock b = blocks.get(i);
            evidencePrompt.append("[").append(b.id()).append("] (").append(b.blockKind()).append("): ")
                .append(compact(b.text())).append("\n");
        }
        String systemPrompt = """
            You extract candidate OWL 2 EL ontology concepts, relations, subsumptions, and mandatory SHACL constraints from evidence blocks.
            Return ONLY JSON matching:
            {"candidates":[
              {"kind":"CLASS"|"DATATYPE_PROPERTY"|"DEFINITION"|"SUBCLASS"|"RELATION"|"REQUIRED",
               "label":"<concept or child or domain>",
               "target":"<definition text, parent class, required field, or range class>",
               "predicate":"<relation verb when kind=RELATION>",
               "blockId":"<exact blockId from input>",
               "confidence":0.85,
               "rationale":"<why>"}
            ]}
            """;
        StructuredGenerationResult gen = modelConnections.generateStructured(
            projectId, connection.id(), systemPrompt, evidencePrompt.toString(), actor
        );
        JsonNode parsed = AiChangeProposalService.parseStructuredJson(gen.answer());
        JsonNode arr = parsed.isArray() ? parsed : parsed.path("candidates");
        if (arr == null || !arr.isArray()) return;
        for (JsonNode item : arr) {
            String kind = item.path("kind").asText("CLASS").trim().toUpperCase(Locale.ROOT);
            String label = clean(item.path("label").asText(""));
            String target = clean(item.path("target").asText(""));
            String pred = clean(item.path("predicate").asText("relatesTo"));
            String blockId = item.path("blockId").asText("");
            if (!validBlockIds.contains(blockId)) blockId = fallbackBlockId;
            double conf = Math.max(0.5, Math.min(0.99, item.path("confidence").asDouble(0.82)));
            String rationale = item.path("rationale").asText("Extracted by " + connection.modelName());
            switch (kind) {
                case "CLASS" -> addEntity(generated, baseIri, label, "CLASS", "Class", blockId, language, conf, rationale);
                case "DATATYPE_PROPERTY" -> addEntity(generated, baseIri, label, "DATATYPE_PROPERTY", "DatatypeProperty", blockId, language, conf, rationale);
                case "DEFINITION" -> {
                    if (!label.isBlank() && !target.isBlank()) addDefinitionCandidate(generated, baseIri, label, target, blockId, language);
                }
                case "SUBCLASS", "SUBCLASS_OF" -> {
                    if (!label.isBlank() && !target.isBlank()) addSubclassCandidate(generated, baseIri, label, target, blockId, language);
                }
                case "REQUIRED", "SHACL" -> {
                    if (!label.isBlank() && !target.isBlank()) addRequiredCandidate(generated, baseIri, label, target, blockId, language);
                }
                case "RELATION", "OBJECT_PROPERTY" -> {
                    if (!label.isBlank() && !target.isBlank()) addRelation(generated, baseIri, label, pred.isBlank() ? "relatesTo" : pred, target, blockId, language, conf, rationale);
                }
                default -> {
                    if (!label.isBlank()) addEntity(generated, baseIri, label, "CLASS", "Class", blockId, language, conf, rationale);
                }
            }
        }
    }

    public List<ExtractionBatch> list(String documentId, Actor actor) {
        DocumentAsset asset = requiredDocument(documentId);
        access.requireMember(asset.projectId(), actor);
        return jdbc.query("SELECT * FROM document_extraction_batches WHERE document_id=? ORDER BY created_at DESC", this::mapBatch, documentId);
    }

    public ExtractionBatchDetail detail(String batchId, Actor actor) {
        ExtractionBatch batch = requiredBatch(batchId);
        access.requireMember(batch.projectId(), actor);
        return new ExtractionBatchDetail(
            batch,
            jdbc.query("SELECT * FROM document_semantic_candidates WHERE batch_id=? ORDER BY confidence DESC,label", this::mapCandidate, batchId),
            jdbc.query("""
                SELECT d.* FROM document_candidate_decisions d
                JOIN document_semantic_candidates c ON c.id=d.candidate_id
                WHERE c.batch_id=? ORDER BY d.decided_at DESC
                """, this::mapDecision, batchId),
            jdbc.query("""
                SELECT * FROM document_candidate_merges WHERE batch_id=? ORDER BY created_at DESC
                """, this::mapMerge, batchId),
            jdbc.query("""
                SELECT p.* FROM document_semantic_provenance p
                JOIN document_semantic_candidates c ON c.id=p.candidate_id
                WHERE c.batch_id=? ORDER BY p.created_at,p.candidate_id
                """, this::mapProvenance, batchId)
        );
    }

    @Transactional
    public ExtractionBatchDetail merge(String sourceCandidateId, String targetCandidateId, Actor actor) {
        SemanticCandidate initialSource = requiredCandidate(sourceCandidateId);
        ExtractionBatch initialBatch = requiredBatch(initialSource.batchId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockProject(initialBatch.projectId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockBatch(initialBatch.id());
        ExtractionBatch batch = requiredBatch(initialBatch.id());
        SemanticCandidate source = requiredCandidate(sourceCandidateId);
        SemanticCandidate target = requiredCandidate(targetCandidateId);
        if ("APPLIED".equals(batch.status())) throw invalid("Applied extraction batches are immutable");
        if (source.id().equals(target.id()) || !source.batchId().equals(target.batchId())) {
            throw invalid("Candidates can only be merged into a different candidate in the same extraction batch");
        }
        if (!source.candidateType().equals(target.candidateType())) {
            throw invalid("Duplicate candidates must have the same semantic type");
        }
        if (hasActiveMerge(source.id())) throw invalid("Candidate has already been merged");
        if (hasActiveMerge(target.id())) throw invalid("A candidate that was merged into another item cannot be used as a merge target");

        List<String> evidence = new ArrayList<>(target.evidenceBlockIds());
        source.evidenceBlockIds().stream().filter(id -> !evidence.contains(id)).forEach(evidence::add);
        String mergeId = "urn:document-candidate-merge:" + UUID.randomUUID();
        Instant now = Instant.now();
        try {
            jdbc.update("""
            INSERT INTO document_candidate_merges(
                id,batch_id,source_candidate_id,target_candidate_id,active_source_key,previous_target_evidence_json,
                previous_source_decision,previous_source_reason,previous_source_decided_by,previous_source_decided_at,
                created_by,created_at,undone_by,undone_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,NULL,NULL)
            """, mergeId, batch.id(), source.id(), target.id(), source.id(), write(target.evidenceBlockIds()),
                source.decision(), source.decisionReason(), source.decidedBy(),
                source.decidedAt() == null ? null : offset(source.decidedAt()), actor.id(), offset(now));
        } catch (DuplicateKeyException conflict) {
            throw invalid("Candidate has already been merged by another review action");
        }
        recordDecision(source, "REJECTED", source.operations(), "Merged into candidate: " + target.label(), actor, now);
        jdbc.update("""
            UPDATE document_semantic_candidates
            SET evidence_block_ids_json=?,updated_at=? WHERE id=?
            """, write(evidence), offset(now), target.id());
        jdbc.update("""
            UPDATE document_semantic_candidates
            SET decision='REJECTED',decision_reason=?,decided_by=?,decided_at=?,updated_at=? WHERE id=?
            """, "Merged into: " + target.label(), actor.id(), offset(now), offset(now), source.id());
        refreshDecidedCount(batch.id());
        audit.record(batch.projectId(), "document.candidate-merged", actor.id(), mergeId, batch.baseRevision(),
            "Merged candidate " + source.id() + " into " + target.id() + " and transferred " + source.evidenceBlockIds().size() + " evidence links");
        return detail(batch.id(), actor);
    }

    @Transactional
    public ExtractionBatchDetail undoMerge(String mergeId, Actor actor) {
        MergeSnapshot initialMerge = requiredMergeSnapshot(mergeId);
        ExtractionBatch initialBatch = requiredBatch(initialMerge.batchId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockProject(initialBatch.projectId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockBatch(initialBatch.id());
        ExtractionBatch batch = requiredBatch(initialBatch.id());
        MergeSnapshot merge = requiredMergeSnapshot(mergeId);
        if ("APPLIED".equals(batch.status())) throw invalid("Applied extraction batches are immutable");
        if (merge.undoneAt() != null) throw invalid("Candidate merge has already been undone");
        SemanticCandidate source = requiredCandidate(merge.sourceCandidateId());
        Instant now = Instant.now();
        int updated = jdbc.update(
            "UPDATE document_candidate_merges SET active_source_key=NULL,undone_by=?,undone_at=? WHERE id=? AND undone_at IS NULL",
            actor.id(),
            offset(now),
            mergeId
        );
        if (updated != 1) throw invalid("Candidate merge undo conflict");
        String mergeDecisionId = jdbc.query(
            "SELECT id FROM document_candidate_decisions WHERE candidate_id=? AND previous_decision=? AND next_decision='REJECTED' AND undone_at IS NULL ORDER BY decided_at DESC, id DESC LIMIT 1",
            (rs, row) -> rs.getString("id"),
            merge.sourceCandidateId(), merge.previousSourceDecision()
        ).stream().findFirst().orElse(null);
        if (mergeDecisionId != null) {
            jdbc.update(
                "UPDATE document_candidate_decisions SET undone_at=? WHERE id=? AND undone_at IS NULL",
                offset(now), mergeDecisionId
            );
        }
        recordSettledDecision(source, merge.previousSourceDecision(), source.operations(), "Undid duplicate concept merge", actor, now);
        java.util.ArrayDeque<String> downstreamQueue = new java.util.ArrayDeque<>();
        java.util.Set<String> visitedTargets = new java.util.HashSet<>();
        downstreamQueue.add(merge.targetCandidateId());
        visitedTargets.add(merge.targetCandidateId());
        while (!downstreamQueue.isEmpty()) {
            String currentTarget = downstreamQueue.removeFirst();
            recomputeCandidateEvidence(currentTarget, now);
            jdbc.query(
                "SELECT target_candidate_id FROM document_candidate_merges WHERE source_candidate_id=? AND undone_at IS NULL ORDER BY created_at ASC, id ASC",
                (rs, row) -> rs.getString("target_candidate_id"),
                currentTarget
            ).forEach(downstream -> {
                if (visitedTargets.add(downstream)) downstreamQueue.addLast(downstream);
            });
        }
        jdbc.update("""
            UPDATE document_semantic_candidates
            SET decision=?,decision_reason=?,decided_by=?,decided_at=?,updated_at=? WHERE id=?
            """, merge.previousSourceDecision(), merge.previousSourceReason(), merge.previousSourceDecidedBy(),
            merge.previousSourceDecidedAt() == null ? null : offset(merge.previousSourceDecidedAt()),
            offset(now), merge.sourceCandidateId());
        refreshDecidedCount(batch.id());
        audit.record(batch.projectId(), "document.candidate-merge-undone", actor.id(), mergeId, batch.baseRevision(),
            "Restored the source candidate and target evidence snapshot");
        return detail(batch.id(), actor);
    }

    private void recomputeCandidateEvidence(String candidateId, Instant now) {
        String baseEvidenceJson = jdbc.query(
            "SELECT previous_target_evidence_json FROM document_candidate_merges WHERE target_candidate_id=? ORDER BY created_at ASC, id ASC LIMIT 1",
            (rs, row) -> rs.getString("previous_target_evidence_json"),
            candidateId
        ).stream().findFirst().orElse(null);
        if (baseEvidenceJson == null) return;
        java.util.LinkedHashSet<String> recomputed = new java.util.LinkedHashSet<>(readList(baseEvidenceJson));
        jdbc.query("""
            SELECT c.evidence_block_ids_json
            FROM document_candidate_merges m
            JOIN document_semantic_candidates c ON c.id=m.source_candidate_id
            WHERE m.target_candidate_id=? AND m.undone_at IS NULL
            ORDER BY m.created_at ASC, m.id ASC
            """,
            (rs, row) -> readList(rs.getString("evidence_block_ids_json")),
            candidateId
        ).forEach(recomputed::addAll);
        jdbc.update("""
            UPDATE document_semantic_candidates
            SET evidence_block_ids_json=?,updated_at=? WHERE id=?
            """, write(new ArrayList<>(recomputed)), offset(now), candidateId);
    }

    private void lockProject(String projectId) {
        String lockClause = io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)
            ? " FOR NO KEY UPDATE"
            : " FOR UPDATE";
        jdbc.queryForList("SELECT id FROM projects WHERE id = ?" + lockClause, String.class, projectId);
    }

    private void lockBatch(String batchId) {
        jdbc.queryForList("SELECT id FROM document_extraction_batches WHERE id=? FOR UPDATE", batchId);
    }

    private MergeSnapshot requiredMergeSnapshot(String mergeId) {
        return jdbc.query("""
            SELECT m.*,c.operation_json FROM document_candidate_merges m
            JOIN document_semantic_candidates c ON c.id=m.source_candidate_id
            WHERE m.id=?
            """, this::mapMergeSnapshot, mergeId).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Candidate merge not found"));
    }

    public byte[] provenanceTurtle(String batchId, Actor actor) {
        ExtractionBatchDetail detail = detail(batchId, actor);
        var model = ModelFactory.createDefaultModel();
        String prov = "http://www.w3.org/ns/prov#";
        String platform = "https://w3id.org/ontogate-workbench/ns/provenance#";
        model.setNsPrefix("prov", prov);
        model.setNsPrefix("dcterms", DCTerms.NS);
        model.setNsPrefix("xsd", XSD.NS);
        model.setNsPrefix("ontogate-prov", platform);
        var entityType = ResourceFactory.createResource(prov + "Entity");
        var activityType = ResourceFactory.createResource(prov + "Activity");
        var agentType = ResourceFactory.createResource(prov + "Agent");
        var wasDerivedFrom = ResourceFactory.createProperty(prov + "wasDerivedFrom");
        var wasGeneratedBy = ResourceFactory.createProperty(prov + "wasGeneratedBy");
        var wasAttributedTo = ResourceFactory.createProperty(prov + "wasAttributedTo");
        var wasAssociatedWith = ResourceFactory.createProperty(prov + "wasAssociatedWith");
        var generatedAtTime = ResourceFactory.createProperty(prov + "generatedAtTime");
        var used = ResourceFactory.createProperty(prov + "used");
        var generated = ResourceFactory.createProperty(prov + "generated");

        var documentResource = model.createResource(detail.batch().documentId())
            .addProperty(RDF.type, entityType);
        Resource batchAgent = provAgent(model, detail.batch().createdBy(), agentType);
        Map<String, SemanticCandidate> candidatesById = new LinkedHashMap<>();
        for (SemanticCandidate c : detail.candidates()) {
            candidatesById.put(c.id(), c);
        }
        var batchResource = model.createResource(detail.batch().id())
            .addProperty(RDF.type, activityType)
            .addProperty(used, documentResource)
            .addLiteral(DCTerms.hasVersion, detail.batch().modelName() + "/" + detail.batch().modelVersion());
        if (batchAgent != null) {
            batchResource.addProperty(wasAssociatedWith, batchAgent);
        }
        Instant batchTime = detail.batch().createdAt();
        Map<String, String> changeSetAppliers = new java.util.HashMap<>();
        for (SemanticProvenance provenance : detail.provenance()) {
            io.ontogate.ontology.project.IriSyntax.requireValidAbsoluteIri(provenance.semanticIri(), "semanticIri");
            SemanticCandidate candInfo = candidatesById.get(provenance.candidateId());
            Resource candAgent = candInfo != null && candInfo.decidedBy() != null && !candInfo.decidedBy().isBlank()
                ? provAgent(model, candInfo.decidedBy(), agentType)
                : batchAgent;
            String applierId = changeSetAppliers.computeIfAbsent(provenance.changeSetId(), csId ->
                jdbc.query(
                    "SELECT actor_id FROM change_sets WHERE id=?",
                    (rs, row) -> rs.getString("actor_id"),
                    csId
                ).stream().findFirst().orElse("")
            );
            Resource applierAgent = applierId.isBlank() ? null : provAgent(model, applierId, agentType);
            Instant evTime = batchTime != null ? batchTime : provenance.createdAt();
            var evidence = model.createResource(provenance.evidenceBlockId())
                .addProperty(RDF.type, entityType)
                .addProperty(wasDerivedFrom, documentResource)
                .addProperty(DCTerms.isPartOf, documentResource);
            if (batchAgent != null) {
                evidence.addProperty(wasAttributedTo, batchAgent);
            }
            if (evTime != null) {
                evidence.addProperty(generatedAtTime, model.createTypedLiteral(evTime.toString(), XSDDatatype.XSDdateTime));
            }
            var candidate = model.createResource(provenance.candidateId())
                .addProperty(RDF.type, entityType)
                .addProperty(wasDerivedFrom, evidence)
                .addProperty(wasGeneratedBy, batchResource);
            if (candAgent != null) {
                candidate.addProperty(wasAttributedTo, candAgent);
            }
            if (evTime != null) {
                candidate.addProperty(generatedAtTime, model.createTypedLiteral(evTime.toString(), XSDDatatype.XSDdateTime));
            }
            var changeSetResource = model.createResource(provenance.changeSetId());
            var semantic = model.createResource(provenance.semanticIri())
                .addProperty(RDF.type, entityType)
                .addProperty(wasDerivedFrom, evidence)
                .addProperty(wasGeneratedBy, changeSetResource);
            if (candAgent != null) {
                semantic.addProperty(wasAttributedTo, candAgent);
            }
            if (provenance.createdAt() != null) {
                semantic.addProperty(generatedAtTime, model.createTypedLiteral(provenance.createdAt().toString(), XSDDatatype.XSDdateTime));
            }
            changeSetResource
                .addProperty(RDF.type, activityType)
                .addProperty(used, candidate)
                .addProperty(generated, semantic)
                .addLiteral(model.createProperty(platform, "resultRevision"), provenance.resultRevision());
            if (applierAgent != null) {
                changeSetResource.addProperty(wasAssociatedWith, applierAgent);
            }
            if (candAgent != null) {
                changeSetResource.addProperty(wasAssociatedWith, candAgent);
            }
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RDFDataMgr.write(output, model, Lang.TURTLE);
        return output.toByteArray();
    }

    private static Resource provAgent(org.apache.jena.rdf.model.Model model, String actorId, Resource agentType) {
        if (actorId == null || actorId.isBlank()) return null;
        String trimmed = actorId.trim();
        String uri = (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("urn:"))
            ? trimmed
            : "urn:actor:" + encode(trimmed);
        return model.createResource(uri).addProperty(RDF.type, agentType);
    }

    @Transactional
    public SemanticCandidate decide(
        String candidateId,
        String decision,
        String reason,
        String label,
        String proposedIri,
        JsonNode operations,
        Actor actor
    ) {
        SemanticCandidate initial = requiredCandidate(candidateId);
        ExtractionBatch initialBatch = requiredBatch(initial.batchId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockProject(initialBatch.projectId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockBatch(initialBatch.id());
        ExtractionBatch batch = requiredBatch(initialBatch.id());
        SemanticCandidate current = requiredCandidate(candidateId);
        if ("APPLIED".equals(batch.status())) throw invalid("Applied extraction batches are immutable");
        if (hasActiveMerge(current.id())) throw invalid("Undo the duplicate merge before changing its source candidate");
        String next = text(decision).toUpperCase(Locale.ROOT);
        if (!DECISIONS.contains(next)) throw invalid("Decision must be PENDING, ACCEPTED or REJECTED");
        String nextLabel = text(label).isBlank() ? current.label() : text(label);
        boolean explicitIri = !text(proposedIri).isBlank();
        String nextIri = explicitIri
            ? io.ontogate.ontology.project.IriSyntax.requireValidAbsoluteIri(text(proposedIri), "proposedIri")
            : current.proposedIri();
        JsonNode nextOperations = operations == null || operations.isNull() ? current.operations() : normalizedOperations(operations);
        if (!explicitIri && operations != null && !operations.isNull()) {
            String extracted = extractPrimaryIriFromOperations(nextOperations);
            if (extracted != null && !extracted.isBlank()) {
                nextIri = io.ontogate.ontology.project.IriSyntax.requireValidAbsoluteIri(extracted, "proposedIri");
            }
        }
        io.ontogate.ontology.project.IriSyntax.requireValidAbsoluteIri(nextIri, "proposedIri");
        if (explicitIri && !nextIri.equals(current.proposedIri()) && current.proposedIri() != null && !current.proposedIri().isBlank()) {
            nextOperations = rewriteIriInJson(nextOperations, current.proposedIri(), nextIri);
        }
        String note = text(reason);
        if ("REJECTED".equals(next) && note.isBlank()) throw invalid("A rejection reason is required");
        Instant now = Instant.now();
        recordDecision(current, next, nextOperations, note, actor, now);
        String nextDecidedBy = "PENDING".equals(next) ? null : actor.id();
        OffsetDateTime nextDecidedAt = "PENDING".equals(next) ? null : offset(now);
        jdbc.update("""
            UPDATE document_semantic_candidates
            SET decision=?,decision_reason=?,label=?,proposed_iri=?,operation_json=?,decided_by=?,decided_at=?,updated_at=?
            WHERE id=?
            """, next, note, nextLabel, nextIri, write(nextOperations), nextDecidedBy, nextDecidedAt, offset(now), candidateId);
        refreshDecidedCount(batch.id());
        audit.record(batch.projectId(), "document.candidate-decided", actor.id(), candidateId, batch.baseRevision(),
            next + (note.isBlank() ? "" : ": " + note));
        return requiredCandidate(candidateId);
    }

    private JsonNode rewriteIriInJson(JsonNode node, String oldIri, String newIri) {
        if (node == null || node.isNull()) return node;
        if (node.isTextual()) {
            return oldIri.equals(node.asText()) ? json.getNodeFactory().textNode(newIri) : node;
        }
        if (node.isArray()) {
            var arr = json.createArrayNode();
            node.forEach(item -> arr.add(rewriteIriInJson(item, oldIri, newIri)));
            return arr;
        }
        if (node.isObject()) {
            ObjectNode obj = json.createObjectNode();
            node.fields().forEachRemaining(entry -> obj.set(entry.getKey(), rewriteIriInJson(entry.getValue(), oldIri, newIri)));
            return obj;
        }
        return node;
    }

    @Transactional
    public SemanticCandidate undo(String candidateId, Actor actor) {
        SemanticCandidate initial = requiredCandidate(candidateId);
        ExtractionBatch initialBatch = requiredBatch(initial.batchId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockProject(initialBatch.projectId());
        access.requireRole(initialBatch.projectId(), actor, ProjectRole.MODELER);
        lockBatch(initialBatch.id());
        ExtractionBatch batch = requiredBatch(initialBatch.id());
        SemanticCandidate current = requiredCandidate(candidateId);
        if ("APPLIED".equals(batch.status())) throw invalid("Applied extraction batches are immutable");
        if (hasActiveMerge(current.id())) throw invalid("Undo the duplicate merge instead of changing its source candidate");
        UndoDecisionSnapshot latest = jdbc.query("""
            SELECT id, previous_decision, previous_operation_json, previous_proposed_iri, previous_label
            FROM document_candidate_decisions WHERE candidate_id=? AND undone_at IS NULL ORDER BY decided_at DESC, id DESC LIMIT 1
            """, (rs, row) -> new UndoDecisionSnapshot(
                rs.getString("id"),
                rs.getString("previous_decision"),
                readNode(rs.getString("previous_operation_json")),
                rs.getString("previous_proposed_iri"),
                rs.getString("previous_label")
            ), candidateId).stream().findFirst()
            .orElseThrow(() -> invalid("No candidate decision is available to undo"));
        String restoredIri = latest.previousProposedIri();
        if (restoredIri == null || restoredIri.isBlank()) {
            String extracted = extractPrimaryIriFromOperations(latest.previousOperations());
            restoredIri = (extracted != null && !extracted.isBlank()) ? extracted : current.proposedIri();
        }
        String restoredLabel = (latest.previousLabel() != null && !latest.previousLabel().isBlank())
            ? latest.previousLabel()
            : current.label();
        Instant now = Instant.now();
        int marked = jdbc.update(
            "UPDATE document_candidate_decisions SET undone_at=? WHERE id=? AND undone_at IS NULL",
            offset(now), latest.id()
        );
        if (marked != 1) throw invalid("Candidate decision undo conflict");
        String restoredDecision = latest.previousDecision();
        String restoredReason = "";
        String restoredDecidedBy = null;
        OffsetDateTime restoredDecidedAt = null;
        if (!"PENDING".equals(restoredDecision)) {
            record PriorDecisionMeta(String reason, String decidedBy, Instant decidedAt) {}
            PriorDecisionMeta prior = jdbc.query("""
                SELECT reason, decided_by, decided_at
                FROM document_candidate_decisions
                WHERE candidate_id=? AND undone_at IS NULL AND next_decision=?
                ORDER BY decided_at DESC, id DESC LIMIT 1
                """, (rs, row) -> new PriorDecisionMeta(
                    rs.getString("reason"),
                    rs.getString("decided_by"),
                    instant(rs, "decided_at")
                ), candidateId, restoredDecision).stream().findFirst().orElse(null);
            if (prior != null) {
                restoredReason = prior.reason() == null ? "" : prior.reason();
                restoredDecidedBy = prior.decidedBy();
                restoredDecidedAt = prior.decidedAt() == null ? null : offset(prior.decidedAt());
            } else {
                restoredDecidedBy = actor.id();
                restoredDecidedAt = offset(now);
            }
        }
        jdbc.update("""
            UPDATE document_semantic_candidates SET decision=?,decision_reason=?,
                label=?,proposed_iri=?,operation_json=?,decided_by=?,decided_at=?,updated_at=? WHERE id=?
            """, restoredDecision, restoredReason, restoredLabel, restoredIri, write(latest.previousOperations()),
            restoredDecidedBy, restoredDecidedAt, offset(now), candidateId);
        refreshDecidedCount(batch.id());
        audit.record(batch.projectId(), "document.candidate-decision-undone", actor.id(), candidateId, batch.baseRevision(), "Undid latest candidate decision");
        return requiredCandidate(candidateId);
    }

    private static String extractPrimaryIriFromOperations(JsonNode ops) {
        if (ops == null || ops.isNull()) return null;
        List<JsonNode> list = new ArrayList<>();
        if (ops.isArray()) ops.forEach(list::add);
        else if (ops.isObject()) list.add(ops);
        for (JsonNode op : list) {
            if ("createEntity".equals(op.path("op").asText())) {
                String iri = op.path("iri").asText("");
                if (!iri.isBlank()) return iri;
            }
        }
        for (JsonNode op : list) {
            String kind = op.path("op").asText("");
            if ("addShape".equals(kind)) {
                String id = op.path("shape").path("id").asText("");
                if (!id.isBlank()) return id;
            } else if ("setAnnotation".equals(kind) || "removeAnnotation".equals(kind)) {
                String iri = op.path("iri").asText("");
                if (!iri.isBlank()) return iri;
            } else if ("addAxiom".equals(kind)) {
                JsonNode ax = op.path("axiom");
                for (String f : List.of("subClass", "property", "classIri", "subject", "individual")) {
                    String v = ax.path(f).asText("");
                    if (!v.isBlank()) return v;
                }
            }
        }
        return null;
    }

    public BatchPreflight preflight(String batchId, Actor actor) {
        ExtractionBatch batch = requiredBatch(batchId);
        access.requireRole(batch.projectId(), actor, ProjectRole.MODELER);
        List<SemanticCandidate> accepted = accepted(batchId);
        if (accepted.isEmpty()) throw invalid("Accept at least one candidate before preflight");
        ProjectState baseState = projects.getRevision(batch.projectId(), batch.baseRevision());
        List<JsonNode> operations = orderedOperations(baseState, accepted);
        GateEvaluation gate = evaluateGovernanceGate(batch, baseState, operations);
        ProjectState candidate = gate.candidate();
        return new BatchPreflight(batchId, batch.baseRevision(), candidate.revision(), accepted.size(), operations.size(),
            candidate.ontology().size(), candidate.shapes().size(), gate.blockers().isEmpty(), gate.blockers());
    }

    public BatchApplyResult apply(String batchId, Actor actor) {
        ExtractionBatch batch = requiredBatch(batchId);
        access.requireRole(batch.projectId(), actor, ProjectRole.MODELER);
        if ("APPLIED".equals(batch.status())) {
            throw new AccessDeniedException(409, "Document extraction batch has already been applied");
        }
        List<SemanticCandidate> accepted = accepted(batchId);
        if (accepted.isEmpty()) throw invalid("Accept at least one candidate before applying the batch");
        for (SemanticCandidate candidate : accepted) {
            io.ontogate.ontology.project.IriSyntax.requireValidAbsoluteIri(candidate.proposedIri(), "proposedIri");
        }
        ProjectState baseState = projects.getRevision(batch.projectId(), batch.baseRevision());
        List<JsonNode> operations = orderedOperations(baseState, accepted);
        GateEvaluation gate = evaluateGovernanceGate(batch, baseState, operations);
        if (!gate.blockers().isEmpty()) {
            throw invalid("Document extraction batch blocked by semantic governance gate: " + String.join("; ", gate.blockers()));
        }
        return inTx(() -> {
            projects.lockAndGet(batch.projectId());
            access.requireRole(batch.projectId(), actor, ProjectRole.MODELER);
            String lockedStatus = jdbc.query(
                "SELECT status FROM document_extraction_batches WHERE id=? FOR UPDATE",
                (rs, row) -> rs.getString("status"), batchId
            ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Extraction batch not found"));
            if ("APPLIED".equals(lockedStatus)) {
                throw new AccessDeniedException(409, "Document extraction batch has already been applied");
            }
            List<SemanticCandidate> lockedAccepted = accepted(batchId);
            if (lockedAccepted.isEmpty()) throw invalid("Accept at least one candidate before applying the batch");
            for (SemanticCandidate candidate : lockedAccepted) {
                io.ontogate.ontology.project.IriSyntax.requireValidAbsoluteIri(candidate.proposedIri(), "proposedIri");
            }
            List<JsonNode> lockedOperations = orderedOperations(baseState, lockedAccepted);
            if (!lockedOperations.equals(operations)) {
                throw new AccessDeniedException(409, "Document extraction candidates changed concurrently during validation; retry apply");
            }
            String changeSetId = "urn:changeset:document:" + UUID.randomUUID();
            ObjectNode source = json.createObjectNode();
            source.put("kind", "document-evidence");
            source.put("documentId", batch.documentId());
            source.put("extractionBatchId", batch.id());
            var updated = changes.apply(batch.projectId(), new ChangeSetRequest(
                "0.1", changeSetId, batch.projectId(), batch.baseRevision(), source, Instant.now(),
                "Apply " + lockedAccepted.size() + " reviewed document-derived semantic candidates", lockedOperations
            ), actor.id(), true);
            int provenanceCount = 0;
            Instant now = Instant.now();
            for (SemanticCandidate candidate : lockedAccepted) {
                for (String blockId : candidate.evidenceBlockIds()) {
                    jdbc.update("""
                        INSERT INTO document_semantic_provenance(
                            candidate_id,change_set_id,result_revision,semantic_iri,evidence_block_id,prov_relation,created_at
                        ) VALUES (?,?,?,?,?,?,?)
                        """, candidate.id(), changeSetId, updated.revision(), candidate.proposedIri(), blockId, PROV_DERIVED, offset(now));
                    provenanceCount++;
                }
            }
            jdbc.update("UPDATE document_extraction_batches SET status='APPLIED',updated_at=? WHERE id=?", offset(now), batchId);
            collaboration.resolveAutomated(batch.projectId(), taskSource(batchId), actor.id(),
                "Candidates reviewed and applied as ChangeSet " + changeSetId + ", resulting revision " + updated.revision());
            audit.record(batch.projectId(), "document.extraction-batch-applied", actor.id(), batchId, updated.revision(),
                "Applied " + lockedAccepted.size() + " reviewed candidates with " + provenanceCount + " PROV-O evidence links");
            return new BatchApplyResult(batchId, changeSetId, batch.baseRevision(), updated.revision(), lockedAccepted.size(), lockedOperations.size(), provenanceCount);
        });
    }

    private record GateEvaluation(ProjectState candidate, List<String> blockers) {}

    private GateEvaluation evaluateGovernanceGate(ExtractionBatch batch, ProjectState baselineState, List<JsonNode> operations) {
        ProjectState currentHead = projects.get(batch.projectId());
        ValidationResult baseline = validation.validate(baselineState);
        var conflictReport = changes.preflight(batch.projectId(), batch.baseRevision(), operations);
        ProjectState candidate = conflictReport.candidate();
        ValidationResult result = validation.validate(candidate);
        List<String> blockers = new ArrayList<>();
        if (!currentHead.revision().equals(batch.baseRevision())) {
            blockers.add("STALE_BASE_REVISION: Batch base revision " + batch.baseRevision()
                + " does not match current project revision " + currentHead.revision());
        }
        if (!result.owlConsistent() || !result.owlCoherent()) {
            if (!result.owlDiagnostics().isEmpty()) {
                blockers.addAll(result.owlDiagnostics());
            } else {
                blockers.add("OWL 2 EL consistency or class-coherency verification failed");
            }
        }
        Set<String> baselineUndeclared = new java.util.HashSet<>(baseline.owlUndeclaredViolations());
        for (String v : result.owlUndeclaredViolations()) {
            if (AiChangeProposalService.isSemanticUndeclaredViolation(v) && !baselineUndeclared.contains(v)) {
                blockers.add("Document batch references undeclared entity: " + v);
            }
        }
        blockers.addAll(AiChangeProposalService.findUndeclaredAnnotationAndShapeReferences(candidate, operations));
        for (String cycle : OntologyImportService.findCircularOwlImports(candidate.ontology())) {
            if (blockers.stream().noneMatch(b -> b.contains(cycle))) {
                blockers.add(cycle);
            }
        }
        for (ChangeSetPreflightConflict conflict : conflictReport.conflicts()) {
            if ("ERROR".equals(conflict.severity())) {
                String msg = conflict.type() + " conflict on " + conflict.subject() + " (" + conflict.existingValue() + " vs " + conflict.incomingValue() + ")";
                if (conflict.incomingValue() == null || blockers.stream().noneMatch(b -> b.contains(conflict.incomingValue()))) {
                    blockers.add(msg);
                }
            }
        }
        Set<String> baselineIssues = baseline.issues().stream()
            .filter(ValidationService::isShaclViolation)
            .map(DocumentCandidateService::issueKey)
            .collect(java.util.stream.Collectors.toSet());
        long introducedShacl = result.issues().stream()
            .filter(ValidationService::isShaclViolation)
            .filter(issue -> !baselineIssues.contains(issueKey(issue)))
            .count();
        if (introducedShacl > 0) {
            blockers.add("Document batch introduces " + introducedShacl + " new SHACL violation(s)");
        }
        return new GateEvaluation(candidate, List.copyOf(blockers));
    }

    private static String issueKey(ValidationService.ValidationIssue issue) {
        return String.join("\u001f",
            text(issue.layer()), text(issue.severity()), text(issue.message()), text(issue.focusNode()),
            text(issue.resultPath()), text(issue.sourceShape())
        );
    }

    private void addDefinitionCandidate(LinkedHashMap<String, PendingCandidate> generated, String baseIri, String term,
                                        String definitionText, String blockId, String language) {
        if (term.length() < 2 || definitionText.length() < 4) return;
        addEntity(generated, baseIri, term, "CLASS", "Class", blockId, language, .81,
            "Subject of a definition statement identified as a concept");
        add(generated, new PendingCandidate(
            "DEFINITION", term + ": definition", iri(baseIri, term),
            operations(annotation(iri(baseIri, term), SKOS_DEFINITION, definitionText, language)),
            List.of(blockId), .9, "Extracted from a formal definition pattern", "definition:" + key(term)
        ));
    }

    private void addSubclassCandidate(LinkedHashMap<String, PendingCandidate> generated, String baseIri, String child,
                                      String parent, String blockId, String language) {
        if (child.length() < 2 || parent.length() < 2) return;
        addEntity(generated, baseIri, child, "CLASS", "Class", blockId, language, .79, "Sub-concept extracted from taxonomy sentence");
        addEntity(generated, baseIri, parent, "CLASS", "Class", blockId, language, .77, "Super-concept extracted from taxonomy sentence");
        ObjectNode axiom = json.createObjectNode();
        axiom.put("type", "SubClassOf").put("subClass", iri(baseIri, child)).put("superClass", iri(baseIri, parent));
        add(generated, new PendingCandidate(
            "SUBCLASS_OF", child + " ⊑ " + parent, iri(baseIri, child),
            operations(operation("addAxiom").set("axiom", axiom)), List.of(blockId), .84,
            "Extracted from a taxonomic subsumption pattern", "subclass:" + key(child) + ":" + key(parent)
        ));
    }

    private void addRequiredCandidate(LinkedHashMap<String, PendingCandidate> generated, String baseIri, String owner,
                                      String field, String blockId, String language) {
        if (owner.length() < 2 || field.length() < 2) return;
        String ownerIri = iri(baseIri, owner);
        String fieldIri = iri(baseIri, field);
        if (fieldIri.equals(ownerIri) || generated.containsKey("entity:Class:" + key(field))) {
            fieldIri = iri(baseIri, "has-" + field);
        }
        addEntity(generated, baseIri, owner, "CLASS", "Class", blockId, language, .73, "Target concept in a cardinality constraint sentence");
        addEntityWithIri(generated, fieldIri, field, "DATATYPE_PROPERTY", "DatatypeProperty", blockId, language, .68, "Required property in a cardinality constraint sentence");
        ObjectNode shape = json.createObjectNode();
        shape.put("id", iri(baseIri, owner + "-" + field + "-required-shape"));
        shape.put("targetClass", ownerIri);
        shape.put("path", fieldIri);
        shape.put("minCount", 1);
        shape.put("message", owner + " requires " + field);
        shape.put("language", language);
        add(generated, new PendingCandidate(
            "SHACL", owner + " / " + field + " required", shape.get("id").asText(),
            operations(operation("addShape").set("shape", shape)), List.of(blockId), .79,
            "Extracted from a mandatory constraint pattern", "shape-required:" + key(owner) + ":" + key(field)
        ));
    }

    private void addEntity(LinkedHashMap<String, PendingCandidate> target, String baseIri, String label, String type,
                           String entityType, String blockId, String language, double confidence, String rationale) {
        String clean = clean(label);
        if (clean.length() < 2 || clean.length() > 80) return;
        addEntityWithIri(target, iri(baseIri, clean), clean, type, entityType, blockId, language, confidence, rationale);
    }

    private void addEntityWithIri(LinkedHashMap<String, PendingCandidate> target, String iri, String clean, String type,
                                  String entityType, String blockId, String language, double confidence, String rationale) {
        if (clean.length() < 2 || clean.length() > 80) return;
        ObjectNode create = operation("createEntity");
        create.put("iri", iri).put("entityType", entityType);
        ObjectNode annotation = annotation(iri, RDFS_LABEL, clean, language);
        add(target, new PendingCandidate(type, clean, iri, operations(create, annotation), List.of(blockId),
            confidence, rationale, "entity:" + entityType + ":" + key(clean)));
    }

    private void addRelation(LinkedHashMap<String, PendingCandidate> target, String baseIri, String domain,
                             String predicate, String range, String blockId, String language, double confidence, String rationale) {
        addEntity(target, baseIri, domain, "CLASS", "Class", blockId, language, confidence - .04, "Subject concept extracted from relation sentence");
        addEntity(target, baseIri, range, "CLASS", "Class", blockId, language, confidence - .04, "Object concept extracted from relation sentence");
        String domainIri = iri(baseIri, domain);
        String rangeIri = iri(baseIri, range);
        String propertyIri = iri(baseIri, predicate);
        if (propertyIri.equals(domainIri) || propertyIri.equals(rangeIri) || target.containsKey("entity:Class:" + key(predicate))) {
            propertyIri = iri(baseIri, "rel-" + predicate);
        }
        ObjectNode create = operation("createEntity");
        create.put("iri", propertyIri).put("entityType", "ObjectProperty");
        ObjectNode label = annotation(propertyIri, RDFS_LABEL, predicate, language);
        ObjectNode domainAxiom = json.createObjectNode();
        domainAxiom.put("type", "ObjectPropertyDomain").put("property", propertyIri).put("domain", domainIri);
        ObjectNode rangeAxiom = json.createObjectNode();
        rangeAxiom.put("type", "ObjectPropertyRange").put("property", propertyIri).put("range", rangeIri);
        add(target, new PendingCandidate("OBJECT_PROPERTY", domain + " —" + predicate + "→ " + range, propertyIri,
            operations(create, label, operation("addAxiom").set("axiom", domainAxiom), operation("addAxiom").set("axiom", rangeAxiom)),
            List.of(blockId), confidence, rationale, "relation:" + key(domain) + ":" + key(predicate) + ":" + key(range)));
    }

    /**
     * Prevents conjunctive OWL 2 domain/range poisoning when a shared relation predicate appears across
     * multiple distinct subject or object classes (either within this extraction batch or against
     * existing project declarations). Single unambiguous domain/range axioms are preserved verbatim.
     */
    private void pruneAmbiguousRelationDomainRanges(
        LinkedHashMap<String, PendingCandidate> generated,
        org.apache.jena.rdf.model.Model existingOntology
    ) {
        Map<String, Set<String>> domainsByProp = new java.util.HashMap<>();
        Map<String, Set<String>> rangesByProp = new java.util.HashMap<>();
        for (PendingCandidate pc : generated.values()) {
            if (!"OBJECT_PROPERTY".equals(pc.type())) continue;
            for (JsonNode op : pc.operations()) {
                if (!"addAxiom".equals(op.path("op").asText())) continue;
                JsonNode ax = op.path("axiom");
                String axType = ax.path("type").asText("");
                String prop = ax.path("property").asText("");
                if (prop.isBlank()) continue;
                if ("ObjectPropertyDomain".equals(axType)) {
                    String dom = ax.path("domain").asText("");
                    if (!dom.isBlank()) {
                        domainsByProp.computeIfAbsent(prop, k -> new java.util.HashSet<>()).add(dom);
                    }
                } else if ("ObjectPropertyRange".equals(axType)) {
                    String rng = ax.path("range").asText("");
                    if (!rng.isBlank()) {
                        rangesByProp.computeIfAbsent(prop, k -> new java.util.HashSet<>()).add(rng);
                    }
                }
            }
        }
        if (existingOntology != null) {
            for (var entry : domainsByProp.entrySet()) {
                Resource propRes = existingOntology.createResource(entry.getKey());
                existingOntology.listObjectsOfProperty(propRes, org.apache.jena.vocabulary.RDFS.domain).forEachRemaining(obj -> {
                    if (obj.isURIResource()) entry.getValue().add(obj.asResource().getURI());
                    else if (obj.isAnon()) entry.getValue().add("_:existing-domain-" + obj.asResource().getId());
                });
            }
            for (var entry : rangesByProp.entrySet()) {
                Resource propRes = existingOntology.createResource(entry.getKey());
                existingOntology.listObjectsOfProperty(propRes, org.apache.jena.vocabulary.RDFS.range).forEachRemaining(obj -> {
                    if (obj.isURIResource()) entry.getValue().add(obj.asResource().getURI());
                    else if (obj.isAnon()) entry.getValue().add("_:existing-range-" + obj.asResource().getId());
                });
            }
        }
        Set<String> multiDomainProps = domainsByProp.entrySet().stream()
            .filter(e -> e.getValue().size() > 1)
            .map(Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet());
        Set<String> multiRangeProps = rangesByProp.entrySet().stream()
            .filter(e -> e.getValue().size() > 1)
            .map(Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet());
        if (multiDomainProps.isEmpty() && multiRangeProps.isEmpty()) return;

        for (var entry : generated.entrySet()) {
            PendingCandidate pc = entry.getValue();
            if (!"OBJECT_PROPERTY".equals(pc.type())) continue;
            ArrayNode filtered = json.createArrayNode();
            boolean changed = false;
            for (JsonNode op : pc.operations()) {
                if ("addAxiom".equals(op.path("op").asText())) {
                    JsonNode ax = op.path("axiom");
                    String axType = ax.path("type").asText("");
                    String prop = ax.path("property").asText("");
                    if ("ObjectPropertyDomain".equals(axType) && multiDomainProps.contains(prop)) {
                        changed = true;
                        continue;
                    }
                    if ("ObjectPropertyRange".equals(axType) && multiRangeProps.contains(prop)) {
                        changed = true;
                        continue;
                    }
                }
                filtered.add(op);
            }
            if (changed && !filtered.isEmpty()) {
                entry.setValue(new PendingCandidate(
                    pc.type(), pc.label(), pc.iri(), filtered, pc.evidenceBlockIds(),
                    pc.confidence(), pc.rationale(), pc.clusterKey()
                ));
            }
        }
    }

    private void add(LinkedHashMap<String, PendingCandidate> target, PendingCandidate candidate) {
        PendingCandidate previous = target.get(candidate.clusterKey());
        if (previous == null) {
            target.put(candidate.clusterKey(), candidate);
            return;
        }
        List<String> evidence = new ArrayList<>(previous.evidenceBlockIds());
        candidate.evidenceBlockIds().stream().filter(id -> !evidence.contains(id)).forEach(evidence::add);
        target.put(candidate.clusterKey(), new PendingCandidate(
            previous.type(), previous.label(), previous.iri(), previous.operations(), evidence,
            Math.max(previous.confidence(), candidate.confidence()), previous.rationale(), previous.clusterKey()
        ));
    }

    private void insertCandidate(String batchId, PendingCandidate value, Instant now) {
        jdbc.update("""
            INSERT INTO document_semantic_candidates(
                id,batch_id,candidate_type,label,proposed_iri,operation_json,evidence_block_ids_json,confidence,
                rationale,cluster_key,decision,decision_reason,decided_by,decided_at,updated_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING','',NULL,NULL,?)
            """, "urn:document-candidate:" + UUID.randomUUID(), batchId, value.type(), value.label(), value.iri(),
            write(value.operations()), write(value.evidenceBlockIds()), value.confidence(), value.rationale(), value.clusterKey(), offset(now));
    }

    private void recordDecision(
        SemanticCandidate current, String next, JsonNode nextOperations, String reason, Actor actor, Instant decidedAt
    ) {
        jdbc.update("""
            INSERT INTO document_candidate_decisions(
                id,candidate_id,previous_decision,next_decision,previous_operation_json,next_operation_json,
                previous_proposed_iri,previous_label,reason,decided_by,decided_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?)
            """, "urn:document-candidate-decision:" + UUID.randomUUID(), current.id(), current.decision(), next,
            write(current.operations()), write(nextOperations), current.proposedIri(), current.label(),
            text(reason), actor.id(), offset(decidedAt));
    }

    private void recordSettledDecision(
        SemanticCandidate current, String next, JsonNode nextOperations, String reason, Actor actor, Instant settledAt
    ) {
        jdbc.update("""
            INSERT INTO document_candidate_decisions(
                id,candidate_id,previous_decision,next_decision,previous_operation_json,next_operation_json,
                previous_proposed_iri,previous_label,reason,decided_by,decided_at,undone_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            """, "urn:document-candidate-decision:" + UUID.randomUUID(), current.id(), current.decision(), next,
            write(current.operations()), write(nextOperations), current.proposedIri(), current.label(),
            text(reason), actor.id(), offset(settledAt), offset(settledAt));
    }

    private void refreshDecidedCount(String batchId) {
        Integer count = jdbc.queryForObject("""
            SELECT COUNT(*) FROM document_semantic_candidates WHERE batch_id=? AND decision<>'PENDING'
            """, Integer.class, batchId);
        jdbc.update("UPDATE document_extraction_batches SET decided_count=?,updated_at=? WHERE id=?",
            count == null ? 0 : count, offset(Instant.now()), batchId);
    }

    private boolean hasActiveMerge(String candidateId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_candidate_merges WHERE source_candidate_id=? AND undone_at IS NULL",
            Integer.class,
            candidateId
        );
        return count != null && count > 0;
    }

    private List<SemanticCandidate> accepted(String batchId) {
        return jdbc.query("""
            SELECT * FROM document_semantic_candidates WHERE batch_id=? AND decision='ACCEPTED'
            """, this::mapCandidate, batchId);
    }

    private List<JsonNode> orderedOperations(ProjectState baseState, List<SemanticCandidate> candidates) {
        List<JsonNode> raw = candidates.stream()
            .sorted(Comparator.comparingInt(value -> candidateRank(value.candidateType())))
            .flatMap(value -> {
                JsonNode normalized = normalizedOperations(value.operations());
                List<JsonNode> nodes = new ArrayList<>();
                normalized.forEach(nodes::add);
                return nodes.stream();
            })
            .sorted(Comparator.comparingInt(this::operationRank))
            .toList();

        org.apache.jena.rdf.model.Model baseModel = baseState.ontology();
        Set<String> createdIris = new java.util.HashSet<>();
        Set<String> seenOps = new java.util.HashSet<>();
        List<JsonNode> deduped = new ArrayList<>();
        for (JsonNode op : raw) {
            String opKind = op.path("op").asText();
            if ("createEntity".equals(opKind)) {
                String iri = op.path("iri").asText("");
                if (iri.isBlank()) continue;
                if (baseModel.contains(baseModel.createResource(iri), RDF.type) || !createdIris.add(iri)) {
                    continue;
                }
                deduped.add(op);
            } else {
                if (seenOps.add(op.toString())) deduped.add(op);
            }
        }
        return List.copyOf(deduped);
    }

    private int operationRank(JsonNode node) {
        return switch (node.path("op").asText()) {
            case "createEntity" -> 0;
            case "setAnnotation" -> 1;
            case "addAxiom" -> 2;
            case "addShape" -> 3;
            default -> 4;
        };
    }

    private static int candidateRank(String type) {
        return switch (type) {
            case "CLASS", "OBJECT_PROPERTY", "DATATYPE_PROPERTY" -> 0;
            case "LABEL", "DEFINITION" -> 1;
            case "SUBCLASS_OF", "DOMAIN_RANGE" -> 2;
            case "SHACL" -> 3;
            default -> 4;
        };
    }

    private ArrayNode operations(JsonNode... values) {
        ArrayNode array = json.createArrayNode();
        for (JsonNode value : values) array.add(value);
        return array;
    }

    private ObjectNode operation(String name) {
        ObjectNode value = json.createObjectNode();
        value.put("op", name);
        return value;
    }

    private ObjectNode annotation(String iri, String predicate, String value, String language) {
        ObjectNode annotation = operation("setAnnotation");
        annotation.put("iri", iri).put("predicate", predicate).put("value", value).put("language", language);
        return annotation;
    }

    private JsonNode normalizedOperations(JsonNode value) {
        if (value == null || value.isNull()) throw invalid("Candidate operations are required");
        if (value.isArray()) {
            if (value.isEmpty()) throw invalid("Candidate operations cannot be empty");
            return value;
        }
        return operations(value);
    }

    private DocumentAsset requiredDocument(String id) {
        return jdbc.query("SELECT * FROM document_assets WHERE id=?", this::mapDocument, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Document asset not found"));
    }

    private ExtractionBatch requiredBatch(String id) {
        return jdbc.query("SELECT * FROM document_extraction_batches WHERE id=?", this::mapBatch, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Document extraction batch not found"));
    }

    private SemanticCandidate requiredCandidate(String id) {
        return jdbc.query("SELECT * FROM document_semantic_candidates WHERE id=?", this::mapCandidate, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Document semantic candidate not found"));
    }

    private List<DocumentBlock> blocks(String documentId) {
        return jdbc.query("SELECT * FROM document_blocks WHERE document_id=? ORDER BY ordinal", this::mapBlock, documentId);
    }

    private ExtractionBatch mapBatch(ResultSet rs, int row) throws SQLException {
        return new ExtractionBatch(
            rs.getString("id"), rs.getString("project_id"), rs.getString("document_id"), rs.getString("base_revision"),
            rs.getString("method"), rs.getString("model_name"), rs.getString("model_version"), readMap(rs.getString("configuration_json")),
            rs.getString("status"), rs.getInt("candidate_count"), rs.getInt("decided_count"), rs.getString("created_by"),
            instant(rs, "created_at"), instant(rs, "updated_at")
        );
    }

    private SemanticCandidate mapCandidate(ResultSet rs, int row) throws SQLException {
        return new SemanticCandidate(
            rs.getString("id"), rs.getString("batch_id"), rs.getString("candidate_type"), rs.getString("label"),
            rs.getString("proposed_iri"), readNode(rs.getString("operation_json")), readList(rs.getString("evidence_block_ids_json")),
            rs.getDouble("confidence"), rs.getString("rationale"), rs.getString("cluster_key"), rs.getString("decision"),
            rs.getString("decision_reason"), rs.getString("decided_by"), instant(rs, "decided_at"), instant(rs, "updated_at")
        );
    }

    private CandidateDecision mapDecision(ResultSet rs, int row) throws SQLException {
        return new CandidateDecision(
            rs.getString("id"), rs.getString("candidate_id"), rs.getString("previous_decision"), rs.getString("next_decision"),
            readNode(rs.getString("previous_operation_json")), readNode(rs.getString("next_operation_json")),
            rs.getString("reason"), rs.getString("decided_by"), instant(rs, "decided_at")
        );
    }

    private CandidateMerge mapMerge(ResultSet rs, int row) throws SQLException {
        return new CandidateMerge(
            rs.getString("id"), rs.getString("batch_id"), rs.getString("source_candidate_id"),
            rs.getString("target_candidate_id"), rs.getString("created_by"), instant(rs, "created_at"),
            rs.getString("undone_by"), instant(rs, "undone_at")
        );
    }

    private MergeSnapshot mapMergeSnapshot(ResultSet rs, int row) throws SQLException {
        return new MergeSnapshot(
            rs.getString("id"), rs.getString("batch_id"), rs.getString("source_candidate_id"),
            rs.getString("target_candidate_id"), rs.getString("previous_target_evidence_json"),
            rs.getString("previous_source_decision"), rs.getString("previous_source_reason"),
            rs.getString("previous_source_decided_by"), instant(rs, "previous_source_decided_at"),
            instant(rs, "undone_at")
        );
    }

    private SemanticProvenance mapProvenance(ResultSet rs, int row) throws SQLException {
        return new SemanticProvenance(
            rs.getString("candidate_id"), rs.getString("change_set_id"), rs.getString("result_revision"),
            rs.getString("semantic_iri"), rs.getString("evidence_block_id"), rs.getString("prov_relation"), instant(rs, "created_at")
        );
    }

    private DocumentAsset mapDocument(ResultSet rs, int row) throws SQLException {
        return new DocumentAsset(
            rs.getString("id"), rs.getString("project_id"), rs.getString("data_source_id"), rs.getString("file_name"),
            rs.getString("title"), rs.getString("media_type"), rs.getString("file_extension"), rs.getLong("byte_size"),
            rs.getString("content_sha256"), rs.getString("language"), rs.getString("status"), rs.getString("parser_name"),
            rs.getString("parser_version"), rs.getString("parse_error"), readStringList(rs.getString("warning_json")),
            rs.getInt("page_count"), rs.getInt("block_count"), rs.getString("created_by"), instant(rs, "created_at"), instant(rs, "updated_at")
        );
    }

    private DocumentBlock mapBlock(ResultSet rs, int row) throws SQLException {
        return new DocumentBlock(
            rs.getString("id"), rs.getString("document_id"), rs.getString("parse_run_id"), rs.getInt("ordinal"),
            rs.getString("block_kind"), integer(rs, "page_number"), integer(rs, "heading_level"), integer(rs, "table_index"),
            integer(rs, "row_index"), integer(rs, "column_index"), rs.getInt("char_start"), rs.getInt("char_end"),
            rs.getString("text_content"), rs.getString("text_sha256"), readMap(rs.getString("locator_json")), instant(rs, "created_at")
        );
    }

    private Map<String, Object> readMap(String value) {
        try { return json.readValue(value, new TypeReference<>() {}); }
        catch (Exception error) {
            LOG.warn("Failed to deserialize document candidate map JSON: {}", error.getMessage());
            return Map.of();
        }
    }

    private List<String> readList(String value) {
        try { return json.readValue(value, new TypeReference<>() {}); }
        catch (Exception error) {
            LOG.warn("Failed to deserialize document candidate list JSON: {}", error.getMessage());
            return List.of();
        }
    }

    private List<String> readStringList(String value) { return readList(value); }

    private JsonNode readNode(String value) {
        try { return json.readTree(value); }
        catch (Exception error) {
            LOG.warn("Failed to deserialize document candidate JSON node: {}", error.getMessage());
            return json.createArrayNode();
        }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw invalid("Could not serialize document candidate data"); }
    }

    private static Integer integer(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String iri(String baseIri, String label) {
        String base = baseIri.endsWith("#") || baseIri.endsWith("/") ? baseIri : baseIri + "#";
        String local = clean(label).codePoints()
            .mapToObj(code -> Character.isLetterOrDigit(code) || code == '-' || code == '_' ? new String(Character.toChars(code)) : "-")
            .reduce("", String::concat).replaceAll("-+", "-").replaceAll("^-|-$", "");
        if (local.isBlank()) local = "term-" + digest(label).substring(0, 12);
        return base + local;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static String compact(String value) { return text(value).replaceAll("\\s+", " "); }
    private static String clean(String value) { return compact(value).replaceAll("^[#*\\-\\d.\\u3001\\s]+|[\\uff1a:\\u3002\\uff1b;\\uff0c,\\s]+$", ""); }
    private static String key(String value) { return clean(value).toLowerCase(Locale.ROOT); }
    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static String taskSource(String batchId) { return "document-candidate-review:" + batchId; }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static OffsetDateTime offset(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
    private static AccessDeniedException invalid(String detail) { return new AccessDeniedException(422, detail); }

    private record PendingCandidate(
        String type,
        String label,
        String iri,
        JsonNode operations,
        List<String> evidenceBlockIds,
        double confidence,
        String rationale,
        String clusterKey
    ) {}

    private record UndoDecisionSnapshot(
        String id,
        String previousDecision,
        JsonNode previousOperations,
        String previousProposedIri,
        String previousLabel
    ) {}

    private record MergeSnapshot(
        String id,
        String batchId,
        String sourceCandidateId,
        String targetCandidateId,
        String previousTargetEvidenceJson,
        String previousSourceDecision,
        String previousSourceReason,
        String previousSourceDecidedBy,
        Instant previousSourceDecidedAt,
        Instant undoneAt
    ) {}
}
