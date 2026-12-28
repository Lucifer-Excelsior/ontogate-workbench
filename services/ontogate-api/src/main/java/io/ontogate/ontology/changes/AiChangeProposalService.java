// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import static io.ontogate.ontology.changes.AiChangeProposalModels.AppliedProposal;
import static io.ontogate.ontology.changes.AiChangeProposalModels.Proposal;
import static io.ontogate.ontology.changes.AiChangeProposalModels.ProposalItem;
import static io.ontogate.ontology.changes.AiChangeProposalModels.ProposalItemDraft;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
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
public class AiChangeProposalService {
    private static final Logger LOG = LoggerFactory.getLogger(AiChangeProposalService.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ProjectAccessService access;
    private final ChangeSetService changes;
    private final AuditService audit;
    private final ValidationService validation;
    private final ProjectService projects;
    private final ModelConnectionService modelConnections;
    private final TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public AiChangeProposalService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService access,
                                   ChangeSetService changes, AuditService audit, ValidationService validation,
                                   ProjectService projects, ModelConnectionService modelConnections,
                                   PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.access = access;
        this.changes = changes;
        this.audit = audit;
        this.validation = validation;
        this.projects = projects;
        this.modelConnections = modelConnections;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    public AiChangeProposalService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService access,
                                   ChangeSetService changes, AuditService audit, ValidationService validation,
                                   ProjectService projects, ModelConnectionService modelConnections) {
        this(jdbc, objectMapper, access, changes, audit, validation, projects, modelConnections, null);
    }

    public AiChangeProposalService(JdbcTemplate jdbc, ObjectMapper objectMapper, ProjectAccessService access,
                                   ChangeSetService changes, AuditService audit, ValidationService validation,
                                   ProjectService projects) {
        this(jdbc, objectMapper, access, changes, audit, validation, projects, null, null);
    }

    public ProposalPreflight preflight(String projectId, String baseRevision, List<JsonNode> operations, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        if (operations == null || operations.isEmpty()) {
            return rejectedPreflight(baseRevision, 0, "EMPTY_CHANGESET", "AI proposal requires at least one operation");
        }
        try {
            if (baseRevision == null || baseRevision.isBlank() || !projects.hasRevision(projectId, baseRevision)) {
                return rejectedPreflight(baseRevision, operations.size(), "BASE_REVISION_CONFLICT",
                    "Base revision not found: " + baseRevision);
            }
            ProjectState currentHead = projects.get(projectId);
            ValidationResult baseline = validation.validate(projects.getRevision(projectId, baseRevision));
            var conflictReport = changes.preflight(projectId, baseRevision, operations);
            var candidate = conflictReport.candidate();
            ValidationResult result = validation.validate(candidate);
            var blockers = new ArrayList<PreflightFinding>();
            if (!currentHead.revision().equals(baseRevision)) {
                blockers.add(new PreflightFinding(
                    "CHANGESET", "STALE_BASE_REVISION",
                    "Base revision " + baseRevision + " is stale; current project revision is " + currentHead.revision()
                ));
            }
            if (!result.owlConsistent() || !result.owlCoherent()) {
                String owlCode = !result.owlConsistent() ? "OWL_INCONSISTENT" : "OWL_INCOHERENT";
                int beforeOwl = blockers.size();
                for (String message : result.owlDiagnostics()) {
                    blockers.add(new PreflightFinding("OWL", owlCode, message));
                }
                if (blockers.size() == beforeOwl) {
                    blockers.add(new PreflightFinding("OWL", owlCode, "The candidate ontology failed OWL 2 EL consistency or class-coherency verification."));
                }
            }
            var warnings = new java.util.ArrayList<PreflightFinding>();
            for (ChangeSetPreflightConflict conflict : conflictReport.conflicts()) {
                String desc = conflict.type() + " conflict on " + conflict.subject() + " (" + conflict.existingValue() + " vs " + conflict.incomingValue() + "; resolution: " + conflict.resolution() + ")";
                if ("ERROR".equals(conflict.severity())) {
                    blockers.add(new PreflightFinding("CONFLICT", conflict.type() + "_CONFLICT", desc));
                } else {
                    warnings.add(new PreflightFinding("CONFLICT", conflict.type() + "_CONFLICT", desc));
                }
            }
            Set<String> baselineIssues = baseline.issues().stream()
                .filter(ValidationService::isShaclViolation)
                .map(AiChangeProposalService::issueKey)
                .collect(Collectors.toSet());
            Set<String> candidateIssues = result.issues().stream()
                .filter(ValidationService::isShaclViolation)
                .map(AiChangeProposalService::issueKey)
                .collect(Collectors.toSet());
            int introduced = 0;
            int existing = 0;
            for (var issue : result.issues()) {
                if (!ValidationService.isShaclViolation(issue)) {
                    warnings.add(new PreflightFinding(issue.layer(), "SHACL_NON_BLOCKING_ADVISORY", issue.message()));
                    continue;
                }
                boolean existed = baselineIssues.contains(issueKey(issue));
                if (existed) {
                    existing++;
                    warnings.add(new PreflightFinding(issue.layer(), "EXISTING_SHACL_VIOLATION", issue.message()));
                } else {
                    introduced++;
                    blockers.add(new PreflightFinding(issue.layer(), "NEW_SHACL_VIOLATION", issue.message()));
                }
            }
            for (String cycle : OntologyImportService.findCircularOwlImports(candidate.ontology())) {
                if (blockers.stream().noneMatch(b -> b.message() != null && b.message().contains(cycle))) {
                    blockers.add(new PreflightFinding("GOVERNANCE", "CIRCULAR_OWL_IMPORTS", cycle));
                }
            }
            Set<String> baselineUndeclared = new HashSet<>(baseline.owlUndeclaredViolations());
            for (String v : result.owlUndeclaredViolations()) {
                if (isSemanticUndeclaredViolation(v) && !baselineUndeclared.contains(v)) {
                    blockers.add(new PreflightFinding(
                        "GOVERNANCE", "UNDECLARED_ENTITY",
                        "Accepted AI proposal references undeclared entity: " + v
                    ));
                }
            }
            for (String refBlocker : findUndeclaredAnnotationAndShapeReferences(candidate, operations)) {
                blockers.add(new PreflightFinding("GOVERNANCE", "UNDECLARED_ENTITY", refBlocker));
            }
            int resolved = (int) baselineIssues.stream().filter(issue -> !candidateIssues.contains(issue)).count();
            ShaclImpact shaclImpact = new ShaclImpact(
                baseline.shaclViolationCount(), result.shaclViolationCount(), introduced, existing, resolved
            );
            Set<String> introducedIssueKeys = new HashSet<>(candidateIssues);
            introducedIssueKeys.removeAll(baselineIssues);
            Set<String> resolvedIssueKeys = new HashSet<>(baselineIssues);
            resolvedIssueKeys.removeAll(candidateIssues);
            Set<String> attributedIntroduced = new HashSet<>();
            var operationImpacts = new ArrayList<OperationImpact>();
            int attributionLimit = Math.min(operations.size(), 20);
            for (int index = 0; index < attributionLimit; index++) {
                List<JsonNode> withoutOperation = new ArrayList<>(operations);
                JsonNode operation = withoutOperation.remove(index);
                try {
                    ValidationResult without = withoutOperation.isEmpty()
                        ? baseline
                        : validation.validate(changes.simulateRevision(projectId, baseRevision, withoutOperation));
                    Set<String> withoutIssues = without.issues().stream()
                        .filter(ValidationService::isShaclViolation)
                        .map(AiChangeProposalService::issueKey)
                        .collect(Collectors.toSet());
                    Set<String> introducedByOperation = introducedIssueKeys.stream()
                        .filter(issue -> !withoutIssues.contains(issue)).collect(Collectors.toSet());
                    attributedIntroduced.addAll(introducedByOperation);
                    int resolvedByOperation = (int) resolvedIssueKeys.stream().filter(withoutIssues::contains).count();
                    boolean resultOwlOk = result.owlConsistent() && result.owlCoherent();
                    boolean withoutOwlOk = without.owlConsistent() && without.owlCoherent();
                    operationImpacts.add(new OperationImpact(
                        index, operation.path("op").asText("semanticOperation"), true,
                        introducedByOperation.size(), resolvedByOperation,
                        !resultOwlOk && withoutOwlOk,
                        resultOwlOk && !withoutOwlOk, null
                    ));
                } catch (ChangeSetRejectedException error) {
                    operationImpacts.add(new OperationImpact(
                        index, operation.path("op").asText("semanticOperation"), false,
                        0, 0, false, false, error.getMessage()
                    ));
                }
            }
            boolean attributionTruncated = operations.size() > attributionLimit;
            if (attributionTruncated) {
                warnings.add(new PreflightFinding(
                    "CHANGESET", "ATTRIBUTION_TRUNCATED",
                    "Per-operation attribution is limited to the first 20 operations."
                ));
            }
            if (candidate.revision().equals(baseRevision)) {
                warnings.add(new PreflightFinding("CHANGESET", "NO_SEMANTIC_CHANGE", "The operations do not change the canonical ontology or SHACL graph."));
            }
            return new ProposalPreflight(
                baseRevision, candidate.revision(), operations.size(), blockers.isEmpty(),
                result.owlConsistent() && result.owlCoherent(), result.shaclConforms(), result.shaclViolationCount(), shaclImpact,
                List.copyOf(operationImpacts), introducedIssueKeys.size() - attributedIntroduced.size(), attributionTruncated,
                List.copyOf(blockers), List.copyOf(warnings)
            );
        } catch (ChangeSetRejectedException error) {
            String code = error.getMessage().contains("revision conflict") ? "BASE_REVISION_CONFLICT" : "OPERATION_REJECTED";
            return rejectedPreflight(baseRevision, operations.size(), code, error.getMessage());
        }
    }

    private static ProposalPreflight rejectedPreflight(String baseRevision, int operationCount, String code, String message) {
        return new ProposalPreflight(
            baseRevision, null, operationCount, false, false, false, 0,
            new ShaclImpact(0, 0, 0, 0, 0), List.of(), 0, false,
            List.of(new PreflightFinding("CHANGESET", code, message)), List.of()
        );
    }

    private static String issueKey(ValidationService.ValidationIssue issue) {
        return String.join("\u001f",
            text(issue.layer()), text(issue.severity()), text(issue.message()), text(issue.focusNode()),
            text(issue.resultPath()), text(issue.sourceShape())
        );
    }

    public Proposal create(String projectId, String baseRevision, String title, String instruction, String model,
                           List<String> evidence, List<JsonNode> operations, Actor actor) {
        return create(projectId, baseRevision, title, instruction, model, evidence, operations, null, actor);
    }

    public Proposal create(String projectId, String baseRevision, String title, String instruction, String model,
                           List<String> evidence, List<JsonNode> operations, String connectionId, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        if (operations != null && !operations.isEmpty()) {
            List<ProposalItemDraft> items = operations.stream()
                .map(operation -> new ProposalItemDraft(operation, "SEMANTIC_CHANGE", operation.path("op").asText("Semantic change"),
                    "Manually prepared suggestion", 0, evidence, "Requires semantic preflight"))
                .toList();
            return createGoverned(projectId, baseRevision, title, instruction, model, evidence, null, "MANUAL", items, actor);
        }
        ModelConnection resolved = resolveConnection(projectId, connectionId, model, actor);
        if (resolved != null && !"LOCAL_DETERMINISTIC".equals(resolved.providerKind())) {
            return generateViaModelConnection(projectId, baseRevision, title, instruction, evidence, resolved, actor);
        }
        if (resolved != null || isDeterministicModelKey(connectionId) || isDeterministicModelKey(model)) {
            List<ProposalItemDraft> drafted = draftDeterministicProposal(projectId, baseRevision, title, instruction, evidence);
            String effectiveModel = resolved != null ? resolved.modelName() : "local-deterministic-rules";
            return createGoverned(projectId, baseRevision, title, instruction, effectiveModel, evidence, null, "LOCAL_DETERMINISTIC", drafted, actor);
        }
        throw new AccessDeniedException(422, "AI proposal requires at least one operation or an active model connection");
    }

    private static boolean isDeterministicModelKey(String key) {
        if (key == null || key.isBlank()) return false;
        String lower = key.trim().toLowerCase(java.util.Locale.ROOT);
        return lower.equals("local-deterministic")
            || lower.equals("local-deterministic-rules")
            || lower.contains("deterministic");
    }

    private ModelConnection resolveConnection(String projectId, String connectionId, String model, Actor actor) {
        if (modelConnections == null) return null;
        if (connectionId != null && !connectionId.isBlank() && !isDeterministicModelKey(connectionId)) {
            ModelConnection conn = modelConnections.connection(connectionId.trim(), actor);
            if (!projectId.equals(conn.projectId())) {
                throw new AccessDeniedException(422, "Model connection belongs to another project");
            }
            return conn;
        }
        if (model != null && !model.isBlank()) {
            String trimmed = model.trim();
            for (ModelConnection c : modelConnections.list(projectId, actor)) {
                if ("ACTIVE".equals(c.status())
                    && (trimmed.equals(c.id()) || trimmed.equalsIgnoreCase(c.name()) || trimmed.equalsIgnoreCase(c.modelName()))) {
                    return c;
                }
            }
        }
        return null;
    }

    private Proposal generateViaModelConnection(
        String projectId, String baseRevision, String title, String instruction,
        List<String> evidence, ModelConnection connection, Actor actor
    ) {
        ProjectState state = projects.getRevision(projectId, baseRevision);
        List<String> sampleEntities = new ArrayList<>();
        state.ontology().listSubjectsWithProperty(org.apache.jena.vocabulary.RDF.type).forEachRemaining(r -> {
            if (r.isURIResource() && sampleEntities.size() < 40) sampleEntities.add(r.getURI());
        });
        String systemPrompt = """
            You are OntoGate's ontology change proposal drafter. Output ONLY a JSON array of proposal items (no prose, no markdown).
            Each item MUST match:
            {"operation": <OntoGate ChangeSet op>, "category": "SEMANTIC_CHANGE", "summary": "<short summary>", "rationale": "<why>", "confidence": 0.85}
            Supported operations (all IRIs MUST be absolute RFC 3986 IRIs under baseIri):
            1. {"op":"createEntity","entityType":"Class"|"ObjectProperty"|"DatatypeProperty"|"NamedIndividual","iri":"<IRI>"}
            2. {"op":"setAnnotation","iri":"<IRI>","predicate":"http://www.w3.org/2000/01/rdf-schema#label","value":"<label>","language":"%s"}
            3. {"op":"addAxiom","axiom":{"type":"SubClassOf","subClass":"<IRI>","superClass":"<IRI>"}}
            4. {"op":"addAxiom","axiom":{"type":"DisjointClasses","classIri":"<IRI>","disjointClass":"<IRI>"}}
            5. {"op":"addAxiom","axiom":{"type":"ObjectPropertyDomain"|"ObjectPropertyRange","property":"<IRI>","domain"|"range":"<IRI>"}}
            """.formatted(state.defaultLanguage());
        String userPrompt = "Workspace baseIri: " + state.baseIri()
            + "\nExisting entities (sample): " + sampleEntities
            + "\nProposal title: " + title
            + "\nInstruction: " + instruction;

        StructuredGenerationResult gen = modelConnections.generateStructured(
            projectId, connection.id(), systemPrompt, userPrompt, actor
        );
        JsonNode parsed = parseStructuredJson(gen.answer());
        JsonNode arrayNode = parsed.isArray() ? parsed : parsed.path("items").isArray() ? parsed.path("items") : parsed.path("operations");
        if (arrayNode == null || !arrayNode.isArray() || arrayNode.isEmpty()) {
            throw new AccessDeniedException(422, "Model connection returned no valid proposal operations");
        }
        List<ProposalItemDraft> items = new ArrayList<>();
        for (JsonNode elem : arrayNode) {
            JsonNode opNode = elem.has("operation") ? elem.get("operation") : elem;
            if (opNode == null || !opNode.isObject() || !opNode.hasNonNull("op")) continue;
            items.add(new ProposalItemDraft(
                opNode,
                elem.path("category").asText("SEMANTIC_CHANGE"),
                elem.path("summary").asText(opNode.path("op").asText("LLM drafted change")),
                elem.path("rationale").asText("Drafted by " + gen.modelName()),
                elem.path("confidence").asDouble(0.82),
                evidence,
                "Verified by OntoGate OWL 2 EL + SHACL preflight"
            ));
        }
        if (items.isEmpty()) {
            throw new AccessDeniedException(422, "Model connection output contained zero structured ChangeSet operations");
        }
        String effectiveModel = (gen.modelName() == null || gen.modelName().isBlank())
            ? connection.modelName()
            : gen.modelName();
        return createGoverned(
            projectId, baseRevision, title, instruction, effectiveModel,
            evidence, gen.responseSha256(), "LLM_STRUCTURED", items, actor
        );
    }

    private List<ProposalItemDraft> draftDeterministicProposal(
        String projectId, String baseRevision, String title, String instruction, List<String> evidence
    ) {
        ProjectState state = projects.getRevision(projectId, baseRevision);
        String base = state.baseIri();
        if (!base.endsWith("#") && !base.endsWith("/")) base = base + "#";
        String combined = (instruction == null || instruction.isBlank()) ? title : instruction;
        // Extract CamelCase concept name from instruction or title deterministically
        String cleaned = combined.replaceAll("[^A-Za-z0-9\\u4e00-\\u9fa5 ]", " ").trim();
        String[] tokens = cleaned.isEmpty() ? new String[]{"ProposedConcept"} : cleaned.split("\\s+");
        StringBuilder pascal = new StringBuilder();
        for (String tok : tokens) {
            if (tok.isBlank()) continue;
            String lower = tok.toLowerCase(java.util.Locale.ROOT);
            if (Set.of("add", "create", "class", "concept", "entity", "propose", "new", "a", "an", "the", "for", "of", "to", "in", "with").contains(lower)) {
                continue;
            }
            pascal.append(Character.toUpperCase(tok.charAt(0))).append(tok.substring(1));
            if (pascal.length() >= 28) break;
        }
        String localName = pascal.isEmpty() ? "ProposedConcept" : pascal.toString();
        String targetIri = base + localName;
        if (state.ontology().containsResource(state.ontology().createResource(targetIri))) {
            targetIri = base + localName + "Ext";
            localName = localName + "Ext";
        }
        var createOp = JsonNodeFactory.instance.objectNode()
            .put("op", "createEntity")
            .put("entityType", "Class")
            .put("iri", targetIri);
        var labelOp = JsonNodeFactory.instance.objectNode()
            .put("op", "setAnnotation")
            .put("iri", targetIri)
            .put("predicate", "http://www.w3.org/2000/01/rdf-schema#label")
            .put("value", localName)
            .put("language", state.defaultLanguage());
        return List.of(
            new ProposalItemDraft(createOp, "SEMANTIC_CHANGE", "Create OWL Class " + localName,
                "Drafted deterministically from instruction (Local Deterministic Rule Engine)", 0.78, evidence, "Verified by OntoGate preflight"),
            new ProposalItemDraft(labelOp, "SEMANTIC_CHANGE", "Annotate rdfs:label @" + state.defaultLanguage() + " on " + localName,
                "Attach workspace-default human-readable label for quality policy compliance", 0.85, evidence, "Verified by OntoGate preflight")
        );
    }

    public static JsonNode parseStructuredJson(String rawAnswer) {
        if (rawAnswer == null || rawAnswer.isBlank()) {
            throw new AccessDeniedException(422, "Model connection returned an empty response");
        }
        String trimmed = rawAnswer.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) trimmed = trimmed.substring(firstNewline + 1).trim();
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
        }
        try {
            return new ObjectMapper().readTree(trimmed);
        } catch (Exception firstErr) {
            int arrStart = trimmed.indexOf('[');
            int arrEnd = trimmed.lastIndexOf(']');
            int objStart = trimmed.indexOf('{');
            int objEnd = trimmed.lastIndexOf('}');
            String slice = null;
            if (arrStart >= 0 && arrEnd > arrStart && (objStart < 0 || arrStart < objStart)) {
                slice = trimmed.substring(arrStart, arrEnd + 1);
            } else if (objStart >= 0 && objEnd > objStart) {
                slice = trimmed.substring(objStart, objEnd + 1);
            }
            if (slice != null) {
                try {
                    return new ObjectMapper().readTree(slice);
                } catch (Exception fallbackErr) {
                    LOG.debug("Fallback JSON slice parsing failed: {}", fallbackErr.getMessage());
                }
            }
            throw new AccessDeniedException(422, "Model connection output was not valid JSON: " + firstErr.getMessage());
        }
    }

    public Proposal createGoverned(String projectId, String baseRevision, String title, String instruction, String model,
                                   List<String> evidence, String copilotRunId, String generationMode,
                                   List<ProposalItemDraft> items, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        if (items == null || items.isEmpty()) throw new AccessDeniedException(422, "AI proposal requires at least one operation");
        if (evidence == null || evidence.isEmpty()) throw new AccessDeniedException(422, "AI proposal requires evidence references");
        List<JsonNode> operations = items.stream().map(ProposalItemDraft::operation).toList();
        ProposalPreflight preflight = preflight(projectId, baseRevision, operations, actor);
        List<PreflightFinding> creationBlockers = preflight.blockers().stream()
            .filter(finding -> !"NEW_SHACL_VIOLATION".equals(finding.code())
                && !"UNDECLARED_ENTITY".equals(finding.code()))
            .toList();
        if (!creationBlockers.isEmpty()) {
            String detail = creationBlockers.stream().map(PreflightFinding::message).reduce((left, right) -> left + "; " + right).orElse("Semantic preflight failed");
            throw new AccessDeniedException(422, detail);
        }
        String normalizedBase = required(baseRevision, "baseRevision");
        String normalizedTitle = required(title, "title");
        String normalizedInstruction = required(instruction, "instruction");
        String normalizedModel = required(model, "model");
        String normalizedMode = required(generationMode, "generationMode");
        return inTx(() -> {
            String id = "urn:ai-change-proposal:" + UUID.randomUUID();
            Instant now = Instant.now();
            jdbc.update(
                "INSERT INTO ai_change_proposals (id, project_id, base_revision, title, instruction, model, evidence_json, copilot_run_id, generation_mode, status, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'REVIEWING', ?, ?, ?)",
                id, projectId, normalizedBase, normalizedTitle, normalizedInstruction, normalizedModel, json(evidence), copilotRunId, normalizedMode, actor.id(), offset(now), offset(now)
            );
            for (int index = 0; index < items.size(); index++) {
                ProposalItemDraft item = items.get(index);
                jdbc.update("INSERT INTO ai_change_proposal_items (id, proposal_id, sort_order, operation_json, category, summary, rationale, confidence, source_refs_json, impact_summary, decision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')",
                    "urn:ai-change-proposal-item:" + UUID.randomUUID(), id, index, json(item.operation()), text(item.category()), text(item.summary()),
                    text(item.rationale()), Math.max(0, Math.min(1, item.confidence())), json(item.sourceRefs() == null ? evidence : item.sourceRefs()), text(item.impactSummary()));
            }
            audit.record(projectId, "ai.proposal.created", actor.id(), id, baseRevision, "AI semantic proposal created with " + operations.size() + " operations");
            return requiredProposal(id, actor);
        });
    }

    private <T> T inTx(Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public List<Proposal> list(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query("SELECT * FROM ai_change_proposals WHERE project_id = ? ORDER BY updated_at DESC, id", this::mapProposal, projectId)
            .stream().map(this::withItems).toList();
    }

    @Transactional
    public Proposal decide(String itemId, boolean accepted, String reason, Actor actor) {
        Proposal initial = proposalForItem(itemId, actor);
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        lockProposalForUpdate(initial.id(), initial.projectId());
        Proposal proposal = requiredProposal(initial.id(), actor);
        if (!"REVIEWING".equals(proposal.status())) {
            throw new AccessDeniedException(409, "Only reviewing proposals can be changed");
        }
        Instant now = Instant.now();
        jdbc.update("UPDATE ai_change_proposal_items SET decision = ?, decision_reason = ?, decided_by = ?, decided_at = ? WHERE id = ?",
            accepted ? "ACCEPTED" : "REJECTED", text(reason), actor.id(), offset(now), itemId);
        String nextStatus = nextProposalStatus(proposal.id());
        int updated = jdbc.update(
            "UPDATE ai_change_proposals SET status = ?, updated_at = ? WHERE id = ? AND status = 'REVIEWING'",
            nextStatus, offset(now), proposal.id()
        );
        if (updated != 1) throw new AccessDeniedException(409, "Only reviewing proposals can be changed");
        audit.record(proposal.projectId(), accepted ? "ai.proposal.item.accepted" : "ai.proposal.item.rejected", actor.id(), itemId, proposal.baseRevision(), text(reason));
        return requiredProposal(proposal.id(), actor);
    }

    @Transactional
    public Proposal decideBatch(String proposalId, List<String> itemIds, boolean accepted, String reason, Actor actor) {
        Proposal initial = requiredProposal(proposalId, actor);
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        lockProposalForUpdate(initial.id(), initial.projectId());
        Proposal proposal = requiredProposal(proposalId, actor);
        if (!"REVIEWING".equals(proposal.status())) {
            throw new AccessDeniedException(409, "Only reviewing proposals can be changed");
        }
        Set<String> allowedIds = proposal.items().stream().map(ProposalItem::id).collect(Collectors.toSet());
        List<String> selected = itemIds == null || itemIds.isEmpty() ? allowedIds.stream().toList() : itemIds.stream().distinct().toList();
        if (!allowedIds.containsAll(selected)) throw new AccessDeniedException(422, "Batch decision contains an item outside this proposal");
        Instant now = Instant.now();
        for (String itemId : selected) jdbc.update("UPDATE ai_change_proposal_items SET decision=?,decision_reason=?,decided_by=?,decided_at=? WHERE id=?",
            accepted ? "ACCEPTED" : "REJECTED", text(reason), actor.id(), offset(now), itemId);
        String nextStatus = nextProposalStatus(proposalId);
        int updated = jdbc.update(
            "UPDATE ai_change_proposals SET status = ?, updated_at = ? WHERE id = ? AND status = 'REVIEWING'",
            nextStatus, offset(now), proposalId
        );
        if (updated != 1) throw new AccessDeniedException(409, "Only reviewing proposals can be changed");
        audit.record(proposal.projectId(), accepted ? "ai.proposal.batch.accepted" : "ai.proposal.batch.rejected", actor.id(), proposalId, proposal.baseRevision(), selected.size() + " items: " + text(reason));
        return requiredProposal(proposalId, actor);
    }

    private String nextProposalStatus(String proposalId) {
        Integer pendingCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_change_proposal_items WHERE proposal_id = ? AND decision = 'PENDING'",
            Integer.class, proposalId
        );
        Integer acceptedCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_change_proposal_items WHERE proposal_id = ? AND decision = 'ACCEPTED'",
            Integer.class, proposalId
        );
        int pending = pendingCount == null ? 0 : pendingCount;
        int accepted = acceptedCount == null ? 0 : acceptedCount;
        return (pending == 0 && accepted == 0) ? "REJECTED" : "REVIEWING";
    }

    public Proposal edit(String itemId, JsonNode operation, String rationale, Actor actor) {
        Proposal snapshot = proposalForItem(itemId, actor);
        access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
        if (!"REVIEWING".equals(snapshot.status())) {
            throw new AccessDeniedException(409, "Only reviewing proposals can be edited");
        }
        if (operation == null || !operation.isObject()) throw new AccessDeniedException(422, "Edited operation must be a JSON object");
        String cleanRationale = required(rationale, "rationale");
        // Run heavy ELK/SHACL preflight completely outside the DB write transaction
        List<JsonNode> candidate = snapshot.items().stream().map(item -> item.id().equals(itemId) ? operation : item.operation()).toList();
        ProposalPreflight result = preflight(snapshot.projectId(), snapshot.baseRevision(), candidate, actor);
        List<PreflightFinding> editBlockers = result.blockers().stream()
            .filter(finding -> !"NEW_SHACL_VIOLATION".equals(finding.code())
                && !"UNDECLARED_ENTITY".equals(finding.code()))
            .toList();
        if (!editBlockers.isEmpty()) throw new AccessDeniedException(422, editBlockers.stream().map(PreflightFinding::message).collect(Collectors.joining("; ")));
        return inTx(() -> {
            lockProposalForUpdate(snapshot.id(), snapshot.projectId());
            Proposal proposal = requiredProposal(snapshot.id(), actor);
            if (!"REVIEWING".equals(proposal.status())) {
                throw new AccessDeniedException(409, "Only reviewing proposals can be edited");
            }
            List<JsonNode> lockedCandidate = proposal.items().stream().map(item -> item.id().equals(itemId) ? operation : item.operation()).toList();
            if (!lockedCandidate.equals(candidate)) {
                throw new AccessDeniedException(409, "AI proposal items changed concurrently during edit validation; retry edit");
            }
            Instant now = Instant.now();
            jdbc.update("UPDATE ai_change_proposal_items SET operation_json=?,rationale=?,decision='PENDING',decision_reason=NULL,decided_by=NULL,decided_at=NULL,edited_by=?,edited_at=?,edit_revision=edit_revision+1 WHERE id=?",
                json(operation), cleanRationale, actor.id(), offset(now), itemId);
            int updated = jdbc.update(
                "UPDATE ai_change_proposals SET status = 'REVIEWING', updated_at = ? WHERE id = ? AND status = 'REVIEWING'",
                offset(now), proposal.id()
            );
            if (updated != 1) throw new AccessDeniedException(409, "Only reviewing proposals can be edited");
            audit.record(proposal.projectId(), "ai.proposal.item.edited", actor.id(), itemId, proposal.baseRevision(), "Edited suggestion and reset its decision after semantic preflight");
            return requiredProposal(proposal.id(), actor);
        });
    }

    public AppliedProposal apply(String proposalId, Actor actor) {
        Proposal snapshot = requiredProposal(proposalId, actor);
        access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
        if (!"REVIEWING".equals(snapshot.status())) throw new AccessDeniedException(409, "AI proposal has already been applied or rejected");
        if (snapshot.items().stream().anyMatch(item -> "PENDING".equals(item.decision()))) throw new AccessDeniedException(422, "Every AI proposal item must be accepted or rejected before apply");
        List<JsonNode> accepted = snapshot.items().stream().filter(item -> "ACCEPTED".equals(item.decision())).map(ProposalItem::operation).toList();
        if (accepted.isEmpty()) throw new AccessDeniedException(422, "AI proposal has no accepted operations");
        // Run heavy ELK/SHACL and semantic governance checks completely outside DB row locks
        ProposalPreflight acceptedPreflight = preflight(snapshot.projectId(), snapshot.baseRevision(), accepted, actor);
        List<String> applyBlockers = new ArrayList<>();
        for (PreflightFinding blocker : acceptedPreflight.blockers()) {
            applyBlockers.add(blocker.message());
        }
        if (acceptedPreflight.shaclImpact().introducedCount() > 0
            && acceptedPreflight.blockers().stream().noneMatch(b -> "NEW_SHACL_VIOLATION".equals(b.code()))) {
            applyBlockers.add("Accepted AI proposal introduces " + acceptedPreflight.shaclImpact().introducedCount() + " new SHACL violation(s)");
        }
        if (!applyBlockers.isEmpty()) {
            throw new AccessDeniedException(422, "AI proposal blocked by semantic governance gate: " + String.join("; ", applyBlockers));
        }
        return inTx(() -> {
            ProjectState lockedHead = projects.lockAndGet(snapshot.projectId());
            access.requireRole(snapshot.projectId(), actor, ProjectRole.MODELER);
            lockProposalForUpdate(snapshot.id(), snapshot.projectId());
            Proposal proposal = requiredProposal(proposalId, actor);
            if (!"REVIEWING".equals(proposal.status())) throw new AccessDeniedException(409, "AI proposal has already been applied or rejected");
            if (proposal.items().stream().anyMatch(item -> "PENDING".equals(item.decision()))) throw new AccessDeniedException(422, "Every AI proposal item must be accepted or rejected before apply");
            List<JsonNode> lockedAccepted = proposal.items().stream().filter(item -> "ACCEPTED".equals(item.decision())).map(ProposalItem::operation).toList();
            if (lockedAccepted.isEmpty()) throw new AccessDeniedException(422, "AI proposal has no accepted operations");
            if (!lockedAccepted.equals(accepted)) {
                throw new AccessDeniedException(409, "AI proposal decisions changed concurrently during validation; retry apply");
            }
            if (!lockedHead.revision().equals(proposal.baseRevision())) {
                throw new AccessDeniedException(422, "AI proposal blocked by semantic governance gate: Base revision "
                    + proposal.baseRevision() + " is stale; current project revision is " + lockedHead.revision());
            }
            String changeSetId = "urn:changeset:ai-proposal:" + UUID.randomUUID();
            var source = JsonNodeFactory.instance.objectNode();
            source.put("kind", "ai"); source.put("actorId", actor.id()); source.put("model", proposal.model());
            source.put("proposalId", proposal.id());
            var evidence = source.putArray("evidence"); proposal.evidence().forEach(evidence::add);
            var state = changes.apply(proposal.projectId(), new ChangeSetRequest(
                "0.1", changeSetId, proposal.projectId(), proposal.baseRevision(), source, Instant.now(),
                "Apply accepted AI proposal: " + proposal.title(), lockedAccepted
            ), actor.id(), true);
            Instant now = Instant.now();
            int updated = jdbc.update(
                "UPDATE ai_change_proposals SET status = 'APPLIED', updated_at = ? WHERE id = ? AND status = 'REVIEWING'",
                offset(now), proposal.id()
            );
            if (updated != 1) throw new AccessDeniedException(409, "AI proposal has already been applied or rejected");
            int rejected = (int) proposal.items().stream().filter(item -> "REJECTED".equals(item.decision())).count();
            audit.record(proposal.projectId(), "ai.proposal.applied", actor.id(), proposal.id(), state.revision(), lockedAccepted.size() + " accepted / " + rejected + " rejected");
            return new AppliedProposal(proposal.id(), changeSetId, state.revision(), lockedAccepted.size(), rejected);
        });
    }

    private void lockProposalForUpdate(String proposalId, String projectId) {
        jdbc.queryForList(
            "SELECT id FROM ai_change_proposals WHERE id = ? AND project_id = ? FOR UPDATE",
            String.class, proposalId, projectId
        );
    }

    public static boolean isSemanticUndeclaredViolation(String v) {
        if (v == null) return false;
        if (v.startsWith("UseOfUndeclaredClass")
            || v.startsWith("UseOfUndeclaredObjectProperty")
            || v.startsWith("UseOfUndeclaredDataProperty")
            || v.startsWith("UseOfUndeclaredDatatype")) {
            return true;
        }
        if (v.startsWith("UseOfUndeclaredAnnotationProperty")) {
            return !(v.contains("http://www.w3.org/ns/prov#")
                || v.contains("http://www.w3.org/2004/02/skos/core#")
                || v.contains(org.apache.jena.vocabulary.DCTerms.NS)
                || v.contains("http://purl.org/dc/elements/1.1/"));
        }
        return false;
    }

    public static List<String> findUndeclaredAnnotationAndShapeReferences(ProjectState candidate, List<JsonNode> operations) {
        if (candidate == null || operations == null || operations.isEmpty()) return List.of();
        org.apache.jena.rdf.model.Model ont = candidate.ontology();
        String normBase = stripTrailingSeparator(candidate.baseIri());
        List<String> blockers = new ArrayList<>();
        Set<String> reported = new HashSet<>();

        // Collect entities and datatypes declared within the batch itself (createEntity + importRdfModule)
        Set<String> batchDeclaredIris = new HashSet<>();
        Set<String> batchDeclaredDatatypes = new HashSet<>();
        Map<Integer, OntologyImportService.ImportedGraphs> parsedModules = new HashMap<>();
        for (int i = 0; i < operations.size(); i++) {
            JsonNode op = operations.get(i);
            if (op == null || !op.isObject()) continue;
            String kind = op.path("op").asText("");
            if ("createEntity".equals(kind)) {
                String iri = op.path("iri").asText("");
                if (!iri.isBlank()) batchDeclaredIris.add(iri);
            } else if ("importRdfModule".equals(kind)) {
                try {
                    OntologyImportService.ImportedGraphs graphs = ChangeSetModelMutator.parseRdfModuleGraphs(op);
                    parsedModules.put(i, graphs);
                    graphs.ontology().listStatements(null, org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null)
                        .forEachRemaining(st -> {
                            if (st.getSubject().isURIResource()) {
                                String sUri = st.getSubject().getURI();
                                batchDeclaredIris.add(sUri);
                                if (org.apache.jena.vocabulary.RDFS.Datatype.equals(st.getObject())) {
                                    batchDeclaredDatatypes.add(sUri);
                                }
                            }
                        });
                } catch (ChangeSetRejectedException invalidModule) {
                    String msg = invalidModule.getMessage();
                    if (msg != null && reported.add(msg)) blockers.add(msg);
                }
            }
        }

        for (int i = 0; i < operations.size(); i++) {
            JsonNode op = operations.get(i);
            if (op == null || !op.isObject()) continue;
            String kind = op.path("op").asText("");
            if ("setAnnotation".equals(kind) || "removeAnnotation".equals(kind) || "deprecateEntity".equals(kind)) {
                String iri = op.path("iri").asText("");
                if (!iri.isBlank() && !isDeclaredEntity(ont, normBase, iri, false, batchDeclaredIris)) {
                    String msg = "Operation " + kind + " references undeclared entity: <" + iri + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
                if ("setAnnotation".equals(kind)) {
                    String predicate = op.path("predicate").asText("");
                    if (!predicate.isBlank() && !isAllowedAnnotationPredicate(ont, predicate)) {
                        String msg = "Operation setAnnotation references undeclared annotation property: <" + predicate + ">";
                        if (reported.add(msg)) blockers.add(msg);
                    }
                    String dtUri = op.path("datatype").asText("");
                    if (!dtUri.isBlank() && !isDeclaredOrBuiltInDatatype(ont, dtUri, batchDeclaredDatatypes)) {
                        String msg = "Operation setAnnotation references undeclared datatype: <" + dtUri + ">";
                        if (reported.add(msg)) blockers.add(msg);
                    }
                }
            } else if ("addAxiom".equals(kind)) {
                checkAddAxiomEntityDeclarations(ont, op.get("axiom"), batchDeclaredDatatypes, reported, blockers);
            } else if ("addShape".equals(kind)) {
                JsonNode shape = op.path("shape");
                if (shape != null && shape.isObject()) {
                    checkShapeEntityRef(ont, normBase, shape.path("targetClass").asText(""), "targetClass", batchDeclaredIris, reported, blockers);
                    checkShapeEntityRef(ont, normBase, shape.path("classIri").asText(""), "classIri", batchDeclaredIris, reported, blockers);
                    checkShapeEntityRef(ont, normBase, shape.path("path").asText(""), "path", batchDeclaredIris, reported, blockers);
                    checkShapeDatatypeRef(ont, shape.path("datatype").asText(""), batchDeclaredDatatypes, reported, blockers);
                    JsonNode props = shape.get("properties");
                    if (props != null && props.isArray()) {
                        for (JsonNode prop : props) {
                            if (prop != null && prop.isObject()) {
                                checkShapeEntityRef(ont, normBase, prop.path("path").asText(""), "path", batchDeclaredIris, reported, blockers);
                                checkShapeEntityRef(ont, normBase, prop.path("classIri").asText(""), "classIri", batchDeclaredIris, reported, blockers);
                                checkShapeDatatypeRef(ont, prop.path("datatype").asText(""), batchDeclaredDatatypes, reported, blockers);
                            }
                        }
                    }
                }
            } else if ("importRdfModule".equals(kind)) {
                OntologyImportService.ImportedGraphs graphs = parsedModules.get(i);
                if (graphs != null) {
                    checkImportedModuleReferences(ont, normBase, graphs, batchDeclaredIris, batchDeclaredDatatypes, reported, blockers);
                }
            }
        }
        return List.copyOf(blockers);
    }

    private static void checkAddAxiomEntityDeclarations(
        org.apache.jena.rdf.model.Model ont,
        JsonNode axiom,
        Set<String> batchDeclaredDatatypes,
        Set<String> reported,
        List<String> blockers
    ) {
        if (axiom == null || !axiom.isObject()) return;
        String axType = axiom.path("type").asText("");
        switch (axType) {
            case "SubClassOf" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "subClass"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "superClass"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
            }
            case "EquivalentClasses" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "classIri"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "equivalentClass"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
            }
            case "DisjointClasses" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "classIri"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "disjointClass"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
            }
            case "SubObjectPropertyOf" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "subProperty"), "owl:ObjectProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.ObjectProperty);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "superProperty"), "owl:ObjectProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.ObjectProperty);
            }
            case "SubDataPropertyOf" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "subProperty"), "owl:DatatypeProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.DatatypeProperty);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "superProperty"), "owl:DatatypeProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.DatatypeProperty);
            }
            case "ObjectPropertyCharacteristic" -> {
                String charIri = extractTermIri(axiom, "characteristic");
                if (org.apache.jena.vocabulary.OWL2.FunctionalProperty.getURI().equals(charIri)) {
                    checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:ObjectProperty", reported, blockers,
                        org.apache.jena.vocabulary.OWL2.ObjectProperty, org.apache.jena.vocabulary.OWL2.DatatypeProperty);
                } else {
                    checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:ObjectProperty", reported, blockers,
                        org.apache.jena.vocabulary.OWL2.ObjectProperty);
                }
            }
            case "DatatypePropertyCharacteristic" -> checkDeclaredKind(
                ont, axType, extractTermIri(axiom, "property"), "owl:DatatypeProperty", reported, blockers,
                org.apache.jena.vocabulary.OWL2.DatatypeProperty
            );
            case "ObjectPropertyDomain" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:ObjectProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.ObjectProperty);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "domain"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
            }
            case "ObjectPropertyRange" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:ObjectProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.ObjectProperty);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "range"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
            }
            case "DatatypePropertyDomain" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:DatatypeProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.DatatypeProperty);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "domain"), "owl:Class", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class);
            }
            case "DatatypePropertyRange" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:DatatypeProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.DatatypeProperty);
                String rangeIri = extractTermIri(axiom, "range");
                if (!rangeIri.isBlank() && !isDeclaredOrBuiltInDatatype(ont, rangeIri, batchDeclaredDatatypes)) {
                    String msg = "Operation addAxiom (" + axType + ") references undeclared rdfs:Datatype: <" + rangeIri + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            }
            case "InverseObjectProperties" -> {
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "property"), "owl:ObjectProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.ObjectProperty);
                checkDeclaredKind(ont, axType, extractTermIri(axiom, "inverseProperty"), "owl:ObjectProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.ObjectProperty);
            }
            case "ClassAssertion" -> checkDeclaredKind(
                ont, axType, extractTermIri(axiom, "classIri"), "owl:Class", reported, blockers,
                org.apache.jena.vocabulary.OWL2.Class, org.apache.jena.vocabulary.RDFS.Class
            );
            case "ObjectPropertyAssertion" -> checkDeclaredKind(
                ont, axType, extractTermIri(axiom, "property"), "owl:ObjectProperty", reported, blockers,
                org.apache.jena.vocabulary.OWL2.ObjectProperty
            );
            case "DataPropertyAssertion" -> {
                checkDeclaredKind(
                    ont, axType, extractTermIri(axiom, "property"), "owl:DatatypeProperty", reported, blockers,
                    org.apache.jena.vocabulary.OWL2.DatatypeProperty
                );
                String dtUri = axiom.path("datatype").asText("");
                if (!dtUri.isBlank() && !isDeclaredOrBuiltInDatatype(ont, dtUri, batchDeclaredDatatypes)) {
                    String msg = "Operation addAxiom (" + axType + ") references undeclared datatype: <" + dtUri + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            }
            default -> {}
        }
    }

    private static String extractTermIri(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return "";
        JsonNode raw = node.get(field);
        if (raw.isTextual()) return raw.asText("");
        if (raw.isObject() && raw.hasNonNull("iri")) return raw.get("iri").asText("");
        return "";
    }

    private static void checkDeclaredKind(
        org.apache.jena.rdf.model.Model ont,
        String axType,
        String iri,
        String expectedLabel,
        Set<String> reported,
        List<String> blockers,
        org.apache.jena.rdf.model.Resource... expectedTypes
    ) {
        if (iri == null || iri.isBlank()) return;
        if (iri.startsWith(org.apache.jena.vocabulary.RDF.uri)
            || iri.startsWith(org.apache.jena.vocabulary.RDFS.uri)
            || iri.startsWith(org.apache.jena.vocabulary.OWL2.NS)
            || iri.startsWith(org.apache.jena.vocabulary.XSD.NS)) {
            return;
        }
        var res = ont.createResource(iri);
        for (var expectedType : expectedTypes) {
            if (ont.contains(res, org.apache.jena.vocabulary.RDF.type, expectedType)) {
                return;
            }
        }
        String msg = "Operation addAxiom (" + axType + ") references undeclared " + expectedLabel + ": <" + iri + ">";
        if (reported.add(msg)) blockers.add(msg);
    }

    private static final String SHACL_NS = "http://www.w3.org/ns/shacl#";
    private static final Set<String> MODULE_EXTERNAL_LINK_PREDICATES = Set.of(
        org.apache.jena.vocabulary.OWL2.imports.getURI(),
        org.apache.jena.vocabulary.OWL2.versionIRI.getURI(),
        org.apache.jena.vocabulary.OWL2.priorVersion.getURI(),
        org.apache.jena.vocabulary.OWL2.backwardCompatibleWith.getURI(),
        org.apache.jena.vocabulary.OWL2.incompatibleWith.getURI(),
        org.apache.jena.vocabulary.RDFS.seeAlso.getURI(),
        org.apache.jena.vocabulary.RDFS.isDefinedBy.getURI(),
        org.apache.jena.vocabulary.DCTerms.isReplacedBy.getURI()
    );
    private static final Set<String> SHACL_ENTITY_REF_PREDICATES = Set.of(
        SHACL_NS + "targetClass",
        SHACL_NS + "targetNode",
        SHACL_NS + "class",
        SHACL_NS + "targetSubjectsOf",
        SHACL_NS + "targetObjectsOf",
        SHACL_NS + "lessThan",
        SHACL_NS + "lessThanOrEquals",
        SHACL_NS + "equals",
        SHACL_NS + "disjoint"
    );

    private static void checkShapeEntityRef(
        org.apache.jena.rdf.model.Model ont,
        String normBase,
        String iri,
        String field,
        Set<String> batchDeclaredIris,
        Set<String> reported,
        List<String> blockers
    ) {
        if (iri == null || iri.isBlank()) return;
        if (!isDeclaredEntity(ont, normBase, iri, true, batchDeclaredIris)) {
            String msg = "Operation addShape references undeclared " + field + ": <" + iri + ">";
            if (reported.add(msg)) blockers.add(msg);
        }
    }

    private static void checkShapeDatatypeRef(
        org.apache.jena.rdf.model.Model ont,
        String iri,
        Set<String> batchDeclaredDatatypes,
        Set<String> reported,
        List<String> blockers
    ) {
        if (iri == null || iri.isBlank()) return;
        if (!isDeclaredOrBuiltInDatatype(ont, iri, batchDeclaredDatatypes)) {
            String msg = "Operation addShape references undeclared datatype: <" + iri + ">";
            if (reported.add(msg)) blockers.add(msg);
        }
    }

    private static void checkImportedModuleReferences(
        org.apache.jena.rdf.model.Model ont,
        String normBase,
        OntologyImportService.ImportedGraphs graphs,
        Set<String> batchDeclaredIris,
        Set<String> batchDeclaredDatatypes,
        Set<String> reported,
        List<String> blockers
    ) {
        graphs.ontology().listStatements().forEachRemaining(st -> {
            String pred = st.getPredicate().getURI();
            if (st.getSubject().isURIResource()) {
                String subj = st.getSubject().getURI();
                if (!isDeclaredEntity(ont, normBase, subj, true, batchDeclaredIris)) {
                    String msg = "Operation importRdfModule references undeclared entity: <" + subj + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            }
            if (!isBuiltInVocabIri(pred)
                && !isAllowedAnnotationPredicate(ont, pred)
                && !isDeclaredEntity(ont, normBase, pred, true, batchDeclaredIris)) {
                String msg = "Operation importRdfModule references undeclared property: <" + pred + ">";
                if (reported.add(msg)) blockers.add(msg);
            }
            if (st.getObject().isURIResource()) {
                String obj = st.getObject().asResource().getURI();
                if (!MODULE_EXTERNAL_LINK_PREDICATES.contains(pred)
                    && !isDeclaredEntity(ont, normBase, obj, true, batchDeclaredIris)) {
                    String msg = "Operation importRdfModule references undeclared entity: <" + obj + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            } else if (st.getObject().isLiteral()) {
                String dtUri = st.getObject().asLiteral().getDatatypeURI();
                if (dtUri != null && !dtUri.isBlank() && !isDeclaredOrBuiltInDatatype(ont, dtUri, batchDeclaredDatatypes)) {
                    String msg = "Operation importRdfModule references undeclared datatype: <" + dtUri + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            }
        });

        org.apache.jena.rdf.model.Model shapesModel = graphs.shapes();
        shapesModel.listStatements().forEachRemaining(st -> {
            String pred = st.getPredicate().getURI();
            if (SHACL_ENTITY_REF_PREDICATES.contains(pred) && st.getObject().isURIResource()) {
                String obj = st.getObject().asResource().getURI();
                if (!isDeclaredEntity(ont, normBase, obj, true, batchDeclaredIris)) {
                    String msg = "Operation importRdfModule SHACL shape references undeclared entity (<" + pred + ">): <" + obj + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            } else if ((SHACL_NS + "datatype").equals(pred) && st.getObject().isURIResource()) {
                String dtUri = st.getObject().asResource().getURI();
                if (!isDeclaredOrBuiltInDatatype(ont, dtUri, batchDeclaredDatatypes)) {
                    String msg = "Operation importRdfModule SHACL shape references undeclared datatype: <" + dtUri + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            } else if ((SHACL_NS + "path").equals(pred)) {
                checkShaclPathRefs(shapesModel, st.getObject(), ont, normBase, batchDeclaredIris, new HashSet<>(), reported, blockers);
            } else if ((SHACL_NS + "ignoredProperties").equals(pred)) {
                checkShaclIgnoredPropertiesRefs(shapesModel, st.getObject(), ont, normBase, batchDeclaredIris, reported, blockers);
            }
        });
    }

    private static void checkShaclIgnoredPropertiesRefs(
        org.apache.jena.rdf.model.Model shapesModel,
        org.apache.jena.rdf.model.RDFNode head,
        org.apache.jena.rdf.model.Model ont,
        String normBase,
        Set<String> batchDeclaredIris,
        Set<String> reported,
        List<String> blockers
    ) {
        Set<org.apache.jena.rdf.model.Resource> cells = new HashSet<>();
        org.apache.jena.rdf.model.RDFNode cur = head;
        while (cur != null && cur.isResource() && !org.apache.jena.vocabulary.RDF.nil.equals(cur)) {
            org.apache.jena.rdf.model.Resource cell = cur.asResource();
            if (!cells.add(cell)) break;
            var first = shapesModel.getProperty(cell, org.apache.jena.vocabulary.RDF.first);
            if (first != null && first.getObject().isURIResource()) {
                String uri = first.getObject().asResource().getURI();
                if (!isBuiltInVocabIri(uri)
                    && !isAllowedAnnotationPredicate(ont, uri)
                    && !isDeclaredEntity(ont, normBase, uri, true, batchDeclaredIris)) {
                    String msg = "Operation importRdfModule SHACL shape references undeclared ignoredProperty: <" + uri + ">";
                    if (reported.add(msg)) blockers.add(msg);
                }
            }
            var rest = shapesModel.getProperty(cell, org.apache.jena.vocabulary.RDF.rest);
            cur = rest == null ? null : rest.getObject();
        }
    }

    private static void checkShaclPathRefs(
        org.apache.jena.rdf.model.Model shapesModel,
        org.apache.jena.rdf.model.RDFNode node,
        org.apache.jena.rdf.model.Model ont,
        String normBase,
        Set<String> batchDeclaredIris,
        Set<org.apache.jena.rdf.model.Resource> visited,
        Set<String> reported,
        List<String> blockers
    ) {
        if (node == null || !node.isResource()) return;
        org.apache.jena.rdf.model.Resource res = node.asResource();
        if (org.apache.jena.vocabulary.RDF.nil.equals(res)) return;
        if (res.isURIResource()) {
            String uri = res.getURI();
            if (!isDeclaredEntity(ont, normBase, uri, true, batchDeclaredIris)
                && !isAllowedAnnotationPredicate(ont, uri)) {
                String msg = "Operation importRdfModule SHACL shape references undeclared path property: <" + uri + ">";
                if (reported.add(msg)) blockers.add(msg);
            }
            return;
        }
        if (!visited.add(res)) return;
        for (String local : List.of("inversePath", "zeroOrMorePath", "oneOrMorePath", "zeroOrOnePath")) {
            shapesModel.listObjectsOfProperty(res, shapesModel.createProperty(SHACL_NS, local)).forEachRemaining(
                child -> checkShaclPathRefs(shapesModel, child, ont, normBase, batchDeclaredIris, visited, reported, blockers)
            );
        }
        shapesModel.listObjectsOfProperty(res, shapesModel.createProperty(SHACL_NS, "alternativePath")).forEachRemaining(
            altHead -> checkShaclPathListRefs(shapesModel, altHead, ont, normBase, batchDeclaredIris, visited, reported, blockers)
        );
        if (shapesModel.contains(res, org.apache.jena.vocabulary.RDF.first, (org.apache.jena.rdf.model.RDFNode) null)) {
            checkShaclPathListRefs(shapesModel, res, ont, normBase, batchDeclaredIris, visited, reported, blockers);
        }
    }

    private static void checkShaclPathListRefs(
        org.apache.jena.rdf.model.Model shapesModel,
        org.apache.jena.rdf.model.RDFNode head,
        org.apache.jena.rdf.model.Model ont,
        String normBase,
        Set<String> batchDeclaredIris,
        Set<org.apache.jena.rdf.model.Resource> visited,
        Set<String> reported,
        List<String> blockers
    ) {
        Set<org.apache.jena.rdf.model.Resource> cells = new HashSet<>();
        org.apache.jena.rdf.model.RDFNode cur = head;
        while (cur != null && cur.isResource() && !org.apache.jena.vocabulary.RDF.nil.equals(cur)) {
            org.apache.jena.rdf.model.Resource cell = cur.asResource();
            if (!cells.add(cell)) break;
            var first = shapesModel.getProperty(cell, org.apache.jena.vocabulary.RDF.first);
            if (first != null) {
                checkShaclPathRefs(shapesModel, first.getObject(), ont, normBase, batchDeclaredIris, visited, reported, blockers);
            }
            var rest = shapesModel.getProperty(cell, org.apache.jena.vocabulary.RDF.rest);
            cur = rest == null ? null : rest.getObject();
        }
    }

    private static boolean isBuiltInVocabIri(String iri) {
        return iri != null && (iri.startsWith(org.apache.jena.vocabulary.RDF.uri)
            || iri.startsWith(org.apache.jena.vocabulary.RDFS.uri)
            || iri.startsWith(org.apache.jena.vocabulary.OWL2.NS)
            || iri.startsWith(org.apache.jena.vocabulary.XSD.NS)
            || iri.startsWith(SHACL_NS));
    }

    private static final Set<String> BUILTIN_DATATYPES = Set.of(
        org.apache.jena.vocabulary.XSD.xstring.getURI(),
        org.apache.jena.vocabulary.XSD.xboolean.getURI(),
        org.apache.jena.vocabulary.XSD.decimal.getURI(),
        org.apache.jena.vocabulary.XSD.integer.getURI(),
        org.apache.jena.vocabulary.XSD.xdouble.getURI(),
        org.apache.jena.vocabulary.XSD.xfloat.getURI(),
        org.apache.jena.vocabulary.XSD.date.getURI(),
        org.apache.jena.vocabulary.XSD.time.getURI(),
        org.apache.jena.vocabulary.XSD.dateTime.getURI(),
        org.apache.jena.vocabulary.XSD.NS + "dateTimeStamp",
        org.apache.jena.vocabulary.XSD.gYear.getURI(),
        org.apache.jena.vocabulary.XSD.gYearMonth.getURI(),
        org.apache.jena.vocabulary.XSD.gMonth.getURI(),
        org.apache.jena.vocabulary.XSD.gMonthDay.getURI(),
        org.apache.jena.vocabulary.XSD.gDay.getURI(),
        org.apache.jena.vocabulary.XSD.duration.getURI(),
        org.apache.jena.vocabulary.XSD.NS + "dayTimeDuration",
        org.apache.jena.vocabulary.XSD.NS + "yearMonthDuration",
        org.apache.jena.vocabulary.XSD.hexBinary.getURI(),
        org.apache.jena.vocabulary.XSD.base64Binary.getURI(),
        org.apache.jena.vocabulary.XSD.anyURI.getURI(),
        org.apache.jena.vocabulary.XSD.normalizedString.getURI(),
        org.apache.jena.vocabulary.XSD.token.getURI(),
        org.apache.jena.vocabulary.XSD.language.getURI(),
        org.apache.jena.vocabulary.XSD.NMTOKEN.getURI(),
        org.apache.jena.vocabulary.XSD.Name.getURI(),
        org.apache.jena.vocabulary.XSD.NCName.getURI(),
        org.apache.jena.vocabulary.XSD.xlong.getURI(),
        org.apache.jena.vocabulary.XSD.xint.getURI(),
        org.apache.jena.vocabulary.XSD.xshort.getURI(),
        org.apache.jena.vocabulary.XSD.xbyte.getURI(),
        org.apache.jena.vocabulary.XSD.nonNegativeInteger.getURI(),
        org.apache.jena.vocabulary.XSD.nonPositiveInteger.getURI(),
        org.apache.jena.vocabulary.XSD.positiveInteger.getURI(),
        org.apache.jena.vocabulary.XSD.negativeInteger.getURI(),
        org.apache.jena.vocabulary.XSD.unsignedLong.getURI(),
        org.apache.jena.vocabulary.XSD.unsignedInt.getURI(),
        org.apache.jena.vocabulary.XSD.unsignedShort.getURI(),
        org.apache.jena.vocabulary.XSD.unsignedByte.getURI(),
        org.apache.jena.vocabulary.RDF.uri + "PlainLiteral",
        org.apache.jena.vocabulary.RDF.uri + "langString",
        org.apache.jena.vocabulary.RDF.uri + "XMLLiteral",
        org.apache.jena.vocabulary.RDF.uri + "HTML",
        org.apache.jena.vocabulary.RDF.uri + "JSON",
        org.apache.jena.vocabulary.RDFS.Literal.getURI(),
        org.apache.jena.vocabulary.OWL2.NS + "real",
        org.apache.jena.vocabulary.OWL2.NS + "rational"
    );

    private static boolean isDeclaredOrBuiltInDatatype(
        org.apache.jena.rdf.model.Model ont,
        String iri,
        Set<String> batchDeclaredDatatypes
    ) {
        if (iri == null || iri.isBlank()) return true;
        if (BUILTIN_DATATYPES.contains(iri)) {
            return true;
        }
        return batchDeclaredDatatypes.contains(iri)
            || ont.contains(ont.createResource(iri), org.apache.jena.vocabulary.RDF.type, org.apache.jena.vocabulary.RDFS.Datatype);
    }

    private static boolean isDeclaredEntity(
        org.apache.jena.rdf.model.Model ont,
        String normBase,
        String iri,
        boolean allowBuiltInVocab,
        Set<String> batchDeclaredIris
    ) {
        return batchDeclaredIris.contains(iri)
            || isDeclaredOrBaseOntologyIri(ont, normBase, iri, allowBuiltInVocab);
    }

    private static final Set<String> BUILTIN_ANNOTATION_PROPERTIES = Set.of(
        org.apache.jena.vocabulary.RDFS.label.getURI(),
        org.apache.jena.vocabulary.RDFS.comment.getURI(),
        org.apache.jena.vocabulary.RDFS.seeAlso.getURI(),
        org.apache.jena.vocabulary.RDFS.isDefinedBy.getURI(),
        org.apache.jena.vocabulary.OWL2.versionInfo.getURI(),
        org.apache.jena.vocabulary.OWL2.deprecated.getURI(),
        org.apache.jena.vocabulary.OWL2.priorVersion.getURI(),
        org.apache.jena.vocabulary.OWL2.backwardCompatibleWith.getURI(),
        org.apache.jena.vocabulary.OWL2.incompatibleWith.getURI()
    );

    private static boolean isAllowedAnnotationPredicate(org.apache.jena.rdf.model.Model ont, String predicate) {
        if (BUILTIN_ANNOTATION_PROPERTIES.contains(predicate)
            || predicate.startsWith("http://www.w3.org/2004/02/skos/core#")
            || predicate.startsWith(org.apache.jena.vocabulary.DCTerms.NS)
            || predicate.startsWith("http://purl.org/dc/elements/1.1/")
            || predicate.startsWith("http://www.w3.org/ns/prov#")) {
            return true;
        }
        return ont.contains(
            ont.createResource(predicate),
            org.apache.jena.vocabulary.RDF.type,
            org.apache.jena.vocabulary.OWL2.AnnotationProperty
        );
    }

    private static boolean isDeclaredOrBaseOntologyIri(
        org.apache.jena.rdf.model.Model ont, String normBase, String iri, boolean allowBuiltInVocab
    ) {
        if (normBase != null && !normBase.isBlank() && stripTrailingSeparator(iri).equals(normBase)) {
            return true;
        }
        if (allowBuiltInVocab && (iri.startsWith(org.apache.jena.vocabulary.RDF.uri)
            || iri.startsWith(org.apache.jena.vocabulary.RDFS.uri)
            || iri.startsWith(org.apache.jena.vocabulary.OWL2.NS)
            || BUILTIN_DATATYPES.contains(iri))) {
            return true;
        }
        return ont.contains(ont.createResource(iri), org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null);
    }

    private static String stripTrailingSeparator(String iri) {
        if (iri == null) return "";
        String trimmed = iri.trim();
        if (trimmed.endsWith("#") || trimmed.endsWith("/")) {
            return trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private Proposal proposalForItem(String itemId, Actor actor) {
        String proposalId = jdbc.query("SELECT proposal_id FROM ai_change_proposal_items WHERE id = ?", (result, row) -> result.getString(1), itemId)
            .stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "AI proposal item not found"));
        return requiredProposal(proposalId, actor);
    }

    private Proposal requiredProposal(String id, Actor actor) {
        Proposal proposal = jdbc.query("SELECT * FROM ai_change_proposals WHERE id = ?", this::mapProposal, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "AI proposal not found"));
        access.requireMember(proposal.projectId(), actor);
        return withItems(proposal);
    }

    private Proposal withItems(Proposal proposal) {
        List<ProposalItem> items = jdbc.query("SELECT * FROM ai_change_proposal_items WHERE proposal_id = ? ORDER BY sort_order", this::mapItem, proposal.id());
        return new Proposal(proposal.id(), proposal.projectId(), proposal.baseRevision(), proposal.title(), proposal.instruction(), proposal.model(), proposal.evidence(), proposal.copilotRunId(), proposal.generationMode(), proposal.status(), items, proposal.createdBy(), proposal.createdAt(), proposal.updatedAt());
    }

    private Proposal mapProposal(ResultSet result, int row) throws SQLException {
        return new Proposal(result.getString("id"), result.getString("project_id"), result.getString("base_revision"), result.getString("title"), result.getString("instruction"), result.getString("model"), stringList(result.getString("evidence_json")), result.getString("copilot_run_id"), result.getString("generation_mode"), result.getString("status"), List.of(), result.getString("created_by"), instant(result, "created_at"), instant(result, "updated_at"));
    }

    private ProposalItem mapItem(ResultSet result, int row) throws SQLException {
        var decided = result.getObject("decided_at", java.time.OffsetDateTime.class);
        var edited = result.getObject("edited_at", java.time.OffsetDateTime.class);
        return new ProposalItem(result.getString("id"), result.getInt("sort_order"), tree(result.getString("operation_json")),
            result.getString("category"), result.getString("summary"), result.getString("rationale"), result.getDouble("confidence"),
            stringList(result.getString("source_refs_json")), result.getString("impact_summary"), result.getString("decision"),
            result.getString("decision_reason"), result.getString("decided_by"), decided == null ? null : decided.toInstant(),
            result.getString("edited_by"), edited == null ? null : edited.toInstant(), result.getInt("edit_revision"));
    }

    private JsonNode tree(String value) { try { return objectMapper.readTree(value); } catch (Exception error) { throw new IllegalStateException(error); } }
    private List<String> stringList(String value) { try { return objectMapper.readValue(value, new TypeReference<>() {}); } catch (Exception error) { throw new IllegalStateException(error); } }
    private String json(Object value) { try { return objectMapper.writeValueAsString(value); } catch (Exception error) { throw new IllegalStateException(error); } }
    private static String required(String value, String label) { if (value == null || value.isBlank()) throw new AccessDeniedException(422, label + " is required"); return value.trim(); }
    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static java.time.OffsetDateTime offset(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet result, String field) throws SQLException { return result.getObject(field, java.time.OffsetDateTime.class).toInstant(); }

    public record ProposalPreflight(
        String baseRevision,
        String candidateRevision,
        int operationCount,
        boolean applicable,
        boolean owlConsistent,
        boolean shaclConforms,
        int shaclViolationCount,
        ShaclImpact shaclImpact,
        List<OperationImpact> operationImpacts,
        int unattributedIntroducedCount,
        boolean attributionTruncated,
        List<PreflightFinding> blockers,
        List<PreflightFinding> warnings
    ) {}

    public record PreflightFinding(String layer, String code, String message) {}

    public record OperationImpact(
        int index,
        String operation,
        boolean analyzable,
        int introducedShaclCount,
        int resolvedShaclCount,
        boolean introducesOwlInconsistency,
        boolean resolvesOwlInconsistency,
        String note
    ) {}

    public record ShaclImpact(
        int baselineViolationCount,
        int candidateViolationCount,
        int introducedCount,
        int existingCount,
        int resolvedCount
    ) {}
}
