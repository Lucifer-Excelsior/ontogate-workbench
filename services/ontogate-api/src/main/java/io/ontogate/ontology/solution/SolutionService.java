// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.SolutionModels.CapabilityQuestion;
import static io.ontogate.ontology.solution.SolutionModels.CapabilityTest;
import static io.ontogate.ontology.solution.SolutionModels.ToolTestAssertions;
import static io.ontogate.ontology.solution.SolutionModels.SemanticMapping;
import static io.ontogate.ontology.solution.SolutionModels.Solution;
import static io.ontogate.ontology.solution.SolutionModels.SolutionResource;
import static io.ontogate.ontology.solution.SolutionModels.SolutionSummary;
import static io.ontogate.ontology.solution.SolutionModels.SolutionWorkspace;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;

@Service
public class SolutionService {
    private static final Set<String> TEST_MODES = Set.of("QUERY", "TOOL");
    private static final Set<String> SOLUTION_STATUSES = Set.of("DRAFT", "READY", "ARCHIVED");
    private static final Set<String> QUESTION_STATUSES = Set.of("OPEN", "SATISFIED", "DEFERRED");

    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final ProjectAccessService access;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final DataSourceService dataSources;
    private final SolutionRequirementsService requirements;
    private final MappingScopeService mappingScopes;

    public SolutionService(JdbcTemplate jdbc, ProjectService projects, ProjectAccessService access, AuditService audit, ObjectMapper objectMapper, DataSourceService dataSources) {
        this(jdbc, projects, access, audit, objectMapper, dataSources,
            new SolutionRequirementsService(jdbc, objectMapper, projects, access, dataSources));
    }

    @Autowired
    public SolutionService(JdbcTemplate jdbc, ProjectService projects, ProjectAccessService access, AuditService audit,
                           ObjectMapper objectMapper, DataSourceService dataSources, SolutionRequirementsService requirements) {
        this.jdbc = jdbc; this.projects = projects; this.access = access; this.audit = audit;
        this.objectMapper = objectMapper; this.dataSources = dataSources; this.requirements = requirements;
        this.mappingScopes=new MappingScopeService(jdbc,objectMapper);
    }

    @Transactional
    public SolutionWorkspace create(
        String name,
        String summary,
        String businessGoal,
        String category,
        String targetUsers,
        String baseIri,
        String defaultLanguage,
        List<NewCapabilityQuestion> questions,
        Actor actor
    ) {
        return create(name, summary, businessGoal, category, targetUsers, baseIri, defaultLanguage, "STANDARD", questions, actor);
    }

    @Transactional
    public SolutionWorkspace create(
        String name,
        String summary,
        String businessGoal,
        String category,
        String targetUsers,
        String baseIri,
        String defaultLanguage,
        String governanceTier,
        List<NewCapabilityQuestion> questions,
        Actor actor
    ) {
        return create(name, summary, businessGoal, category, targetUsers, baseIri, defaultLanguage, governanceTier, questions, null, actor);
    }

    @Transactional
    public SolutionWorkspace create(String name, String summary, String businessGoal, String category, String targetUsers,
                                    String baseIri, String defaultLanguage, String governanceTier,
                                    List<NewCapabilityQuestion> questions, JsonNode acceptanceTargets, Actor actor) {
        return createInternal(name,summary,businessGoal,category,targetUsers,baseIri,defaultLanguage,governanceTier,questions,acceptanceTargets,actor,null);
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public SolutionWorkspace createPackageImport(String name,String summary,String goal,String category,String users,String baseIri,
                                                 JsonNode targets,Actor actor,ProjectService.PackageImportTarget target) {
        return createInternal(name,summary,goal,category,users,baseIri,"zh-CN","STANDARD",List.of(),targets,actor,target);
    }

    private SolutionWorkspace createInternal(String name,String summary,String businessGoal,String category,String targetUsers,String baseIri,
                                             String defaultLanguage,String governanceTier,List<NewCapabilityQuestion> questions,JsonNode acceptanceTargets,
                                             Actor actor,ProjectService.PackageImportTarget target) {
        var targets = acceptanceTargets == null ? List.<SolutionModels.AcceptanceTarget>of() : requirements.targets(acceptanceTargets);
        if (questions != null) for (NewCapabilityQuestion q : questions) if (q.traceability() != null) requirements.trace(q.traceability());
        ProjectState project = target==null ? projects.create(name + " Ontology", baseIri, defaultLanguage, actor, governanceTier)
            : projects.createPackageImportTarget(name + " Ontology", baseIri, defaultLanguage, actor, target);
        Instant now = Instant.now();
        Solution solution = new Solution(
            "urn:solution:" + UUID.randomUUID(), project.id(), name.trim(), text(summary), businessGoal.trim(),
            text(category).isBlank() ? "General" : category.trim(), text(targetUsers), actor.id(),
            "DRAFT", actor.id(), now, now
        );
        jdbc.update(
            "INSERT INTO solutions (id, ontology_project_id, name, summary, business_goal, category, target_users, owner_actor_id, status, created_by, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            solution.id(), solution.ontologyProjectId(), solution.name(), solution.summary(), solution.businessGoal(),
            solution.category(), solution.targetUsers(), solution.ownerActorId(), solution.status(),
            solution.createdBy(), offset(now), offset(now)
        );
        jdbc.update("UPDATE solutions SET acceptance_targets_json=? WHERE id=?", requirements.write(targets), solution.id());
        int order = 0;
        for (NewCapabilityQuestion question : questions == null ? List.<NewCapabilityQuestion>of() : questions) {
            if (question.question() == null || question.question().isBlank()) continue;
            var trace = question.traceability() == null ? SolutionModels.QuestionTraceability.empty() : requirements.trace(question.traceability());
            requirements.validateTrace(solution.id(), project.id(), trace, actor);
            insertQuestion(solution.id(), question.question(), question.acceptanceCriteria(), order++, now, trace);
        }
        audit.record(project.id(), "solution.created", actor.id(), solution.id(), project.revision(), "Governed solution workspace created");
        return workspace(solution.id(), actor);
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void initializeImportedQuestion(String solutionId,String questionId,JsonNode trace,List<String> entities,Actor actor) {
        var locked=requirements.lockForWrite(solutionId,null,actor,false);
        var q=findQuestion(solutionId,questionId);
        updateCapabilityQuestion(solutionId,questionId,q.question(),q.acceptanceCriteria(),"OPEN",q.sortOrder(),trace,locked.requirementsRevision(),actor);
        var project=projects.get(locked.projectId());
        for(String iri:entities) {
            if(!declaredImportEntity(project,iri))throw new AccessDeniedException(422,"IMPORTED_ENTITY_NOT_DECLARED");
            jdbc.update("INSERT INTO capability_question_entity_bindings(project_id,question_id,entity_iri,coverage_kind,rationale,updated_by,updated_at) VALUES (?,?,?,'CONFIRMED','',?,?)",
                project.id(),questionId,iri,actor.id(),offset(Instant.now()));
        }
        if(!entities.isEmpty())requirements.touch(solutionId);
    }

    static boolean declaredImportEntity(ProjectState p,String iri) {
        var r=p.ontology().createResource(iri);
        return List.of(OWL2.Class,OWL2.DatatypeProperty,OWL2.ObjectProperty).stream().anyMatch(t->p.ontology().contains(r,RDF.type,t));
    }

    static boolean importableMapping(ProjectState p,JsonNode definition) {
        var model=p.ontology();var property=model.createResource(definition.path("targetIri").asText());
        if(!definition.path("transformExpression").asText().isBlank())return false;
        if("SCALAR".equals(definition.path("mappingKind").asText("SCALAR"))) {
            var ranges=model.listObjectsOfProperty(property,RDFS.range).toList();
            return model.contains(property,RDF.type,OWL2.DatatypeProperty) && !ranges.isEmpty()
                && ranges.stream().allMatch(r->r.isURIResource() && r.asResource().getURI().startsWith(XSD.getURI()));
        }
        String target=definition.path("targetClassIri").asText();
        return "RELATIONSHIP".equals(definition.path("mappingKind").asText()) && model.contains(property,RDF.type,OWL2.ObjectProperty)
            && !definition.path("lookupSelector").asText().isBlank() && declaredImportEntity(p,target)
            && model.contains(model.createResource(target),RDF.type,OWL2.Class)
            && model.contains(property,RDFS.range,model.createResource(target));
    }

    public List<SolutionSummary> list(Actor actor) {
        return jdbc.query(
            "SELECT s.id, s.ontology_project_id, s.name, s.summary, s.business_goal, s.category, s.target_users, s.owner_actor_id, s.status, s.updated_at, " +
            "(SELECT COUNT(*) FROM capability_questions q WHERE q.solution_id = s.id) AS question_count, " +
            "(SELECT COUNT(*) FROM solution_resources r WHERE r.solution_id = s.id) AS resource_count, " +
            "(SELECT COUNT(*) FROM semantic_mappings m WHERE m.solution_id = s.id) AS mapping_count, " +
            "(SELECT COUNT(*) FROM capability_tests t WHERE t.solution_id = s.id AND t.status = 'PASSED') AS passed_test_count " +
            "FROM solutions s JOIN projects p ON p.id = s.ontology_project_id " +
            "JOIN project_members pm ON pm.project_id = s.ontology_project_id " +
            "WHERE pm.actor_id = ? AND p.tenant_id = ? AND p.organization_id = ? ORDER BY s.updated_at DESC, s.id",
            this::mapSummary,
            actor.id(), actor.tenantId(), actor.organizationId()
        );
    }

    public SolutionWorkspace workspace(String solutionId, Actor actor) {
        Solution solution = find(solutionId);
        access.requireMember(solution.ontologyProjectId(), actor);
        return new SolutionWorkspace(
            solution,
            jdbc.query(
                "SELECT id, solution_id, question, acceptance_criteria, status, sort_order, created_at, traceability_json FROM capability_questions WHERE solution_id = ? ORDER BY sort_order, id",
                this::mapQuestion,
                solutionId
            ),
            jdbc.query(
                "SELECT id, solution_id, name, resource_type, connection_mode, endpoint, description, mock_payload, created_at, data_source_id FROM solution_resources WHERE solution_id = ? ORDER BY created_at, id",
                this::mapResource,
                solutionId
            ),
            jdbc.query(
                mappingSelect() + "WHERE solution_id = ? ORDER BY created_at, id",
                this::mapMapping,
                solutionId
            ),
            jdbc.query(
                testSelect() +
                "FROM capability_tests WHERE solution_id = ? ORDER BY created_at, id",
                this::mapTest,
                solutionId
            )
        );
    }

    /** Internal 0.10 projection, not a replayable source workspace. */
    @Transactional(readOnly=true, propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public SolutionWorkspace workspaceForWorkPackageInCurrentSnapshot(String id, Actor actor) {
        Solution solution=find(id);access.requireMember(solution.ontologyProjectId(),actor);
        var resources=jdbc.query("SELECT id,solution_id,name,resource_type,description,created_at,data_source_id FROM solution_resources WHERE solution_id=? ORDER BY created_at,id",
            (rs,n)->new SolutionResource(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),"MOCK",null,
                rs.getString(5),"{}",rs.getObject(6,java.time.OffsetDateTime.class).toInstant(),rs.getString(7)),id);
        for(var resource:resources)if(resource.dataSourceId()!=null)dataSources.memberMetadataInCurrentSnapshot(resource.dataSourceId(),actor);
        var questions=jdbc.query("SELECT id,solution_id,question,acceptance_criteria,status,sort_order,created_at,traceability_json FROM capability_questions WHERE solution_id=? ORDER BY sort_order,id",this::mapQuestion,id);
        var mappings=jdbc.query(mappingSelect()+"WHERE solution_id=? ORDER BY created_at,id",this::mapMapping,id);
        var tests=jdbc.query("SELECT id,solution_id,resource_id,name,test_mode,input_text,expected_output,tool_name,assertions_json,status,created_at FROM capability_tests WHERE solution_id=? ORDER BY created_at,id",
            (rs,n)->new CapabilityTest(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                rs.getString(6),rs.getString(7),"",rs.getString(8),Map.of(),readAssertions(rs.getString(9)),
                rs.getString(10),null,null,null,rs.getObject(11,java.time.OffsetDateTime.class).toInstant()),id);
        return new SolutionWorkspace(solution,questions,resources,mappings,tests);
    }

    public Solution memberSolution(String solutionId, Actor actor) {
        Solution solution = find(solutionId);
        access.requireMember(solution.ontologyProjectId(), actor);
        return solution;
    }

    @Transactional
    public Solution update(
        String solutionId,
        String name,
        String summary,
        String businessGoal,
        String category,
        String targetUsers,
        String ownerActorId,
        String status,
        Actor actor
    ) {
        return update(solutionId, name, summary, businessGoal, category, targetUsers, ownerActorId, status, null, null, actor);
    }

    @Transactional
    public Solution update(String solutionId, String name, String summary, String businessGoal, String category,
                           String targetUsers, String ownerActorId, String status, JsonNode acceptanceTargets,
                           Long expectedRequirementsRevision, Actor actor) {
        requirements.lockForWrite(solutionId, expectedRequirementsRevision, actor, acceptanceTargets != null);
        var targets = acceptanceTargets == null ? null : requirements.targets(acceptanceTargets);
        Solution solution = writable(solutionId, actor);
        Instant now = Instant.now();
        String nextStatus = allowed(status, SOLUTION_STATUSES, "solution status");
        jdbc.update(
            "UPDATE solutions SET name = ?, summary = ?, business_goal = ?, category = ?, target_users = ?, owner_actor_id = ?, status = ?, updated_at = ? WHERE id = ?",
            name.trim(), text(summary), businessGoal.trim(), text(category).isBlank() ? "General" : category.trim(), text(targetUsers),
            text(ownerActorId).isBlank() ? solution.ownerActorId() : ownerActorId.trim(), nextStatus, offset(now), solutionId
        );
        if (targets != null) jdbc.update("UPDATE solutions SET acceptance_targets_json=? WHERE id=?", requirements.write(targets), solutionId);
        requirements.touch(solutionId);
        audit.record(solution.ontologyProjectId(), "solution.updated", actor.id(), solutionId, null,
            "Solution definition updated with status " + nextStatus);
        return find(solutionId);
    }

    @Transactional
    public CapabilityQuestion addCapabilityQuestion(
        String solutionId,
        String question,
        String acceptanceCriteria,
        Actor actor
    ) {
        return addCapabilityQuestion(solutionId, question, acceptanceCriteria, null, null, actor);
    }

    @Transactional
    public CapabilityQuestion addCapabilityQuestion(String solutionId, String question, String acceptanceCriteria,
                                                    JsonNode traceability, Long expectedRequirementsRevision, Actor actor) {
        requirements.lockForWrite(solutionId, expectedRequirementsRevision, actor, traceability != null);
        Solution solution = writable(solutionId, actor);
        var trace = traceability == null ? SolutionModels.QuestionTraceability.empty() : requirements.trace(traceability);
        requirements.validateTrace(solutionId, solution.ontologyProjectId(), trace, actor);
        requirements.validateNewDocumentEvidence(solution.ontologyProjectId(),SolutionModels.QuestionTraceability.empty(),trace,actor);
        Integer order = jdbc.queryForObject(
            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM capability_questions WHERE solution_id = ?",
            Integer.class,
            solutionId
        );
        Instant now = Instant.now();
        String id = "urn:capability-question:" + UUID.randomUUID();
        jdbc.update(
            "INSERT INTO capability_questions (id, solution_id, question, acceptance_criteria, status, sort_order, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, solutionId, question.trim(), acceptanceCriteria.trim(), "OPEN", order == null ? 0 : order, offset(now)
        );
        jdbc.update("UPDATE capability_questions SET traceability_json=? WHERE id=?", requirements.write(trace), id);
        requirements.touch(solutionId);
        audit.record(solution.ontologyProjectId(), "solution.capability-question.created", actor.id(), id, null,
            "Capability question added");
        return findQuestion(solutionId, id);
    }

    @Transactional
    public CapabilityQuestion updateCapabilityQuestion(
        String solutionId,
        String questionId,
        String question,
        String acceptanceCriteria,
        String status,
        int sortOrder,
        Actor actor
    ) {
        return updateCapabilityQuestion(solutionId, questionId, question, acceptanceCriteria, status, sortOrder, null, null, actor);
    }

    @Transactional
    public CapabilityQuestion updateCapabilityQuestion(String solutionId, String questionId, String question, String acceptanceCriteria,
                                                       String status, int sortOrder, JsonNode traceability, Long expectedRequirementsRevision, Actor actor) {
        requirements.lockForWrite(solutionId, expectedRequirementsRevision, actor, traceability != null);
        Solution solution = writable(solutionId, actor);
        var trace = traceability == null ? null : requirements.trace(traceability);
        if (trace != null) requirements.validateTrace(solutionId, solution.ontologyProjectId(), trace, actor);
        CapabilityQuestion existing = findQuestion(solutionId, questionId);
        if (trace != null) requirements.validateNewDocumentEvidence(solution.ontologyProjectId(),existing.traceability(),trace,actor);
        if (sortOrder < 0) throw new AccessDeniedException(422, "Capability question sort order must not be negative");
        String nextStatus = allowed(status, QUESTION_STATUSES, "capability question status");
        Instant now = Instant.now();
        jdbc.update(
            "UPDATE capability_questions SET question = ?, acceptance_criteria = ?, status = ?, sort_order = ? WHERE id = ? AND solution_id = ?",
            question.trim(), acceptanceCriteria.trim(), nextStatus, sortOrder, existing.id(), solutionId
        );
        if (trace != null) jdbc.update("UPDATE capability_questions SET traceability_json=? WHERE id=? AND solution_id=?", requirements.write(trace), questionId, solutionId);
        requirements.touch(solutionId);
        audit.record(solution.ontologyProjectId(), "solution.capability-question.updated", actor.id(), questionId, null,
            "Capability question updated with status " + nextStatus);
        return findQuestion(solutionId, questionId);
    }

    @Transactional
    public void removeCapabilityQuestion(String solutionId, String questionId, Actor actor) {
        removeCapabilityQuestion(solutionId, questionId, null, actor);
    }

    @Transactional
    public void removeCapabilityQuestion(String solutionId, String questionId, Long expectedRequirementsRevision, Actor actor) {
        requirements.lockForWrite(solutionId, expectedRequirementsRevision, actor, false);
        Solution solution = writable(solutionId, actor);
        CapabilityQuestion question = findQuestion(solutionId, questionId);
        jdbc.update("DELETE FROM capability_question_entity_bindings WHERE project_id = ? AND question_id = ?", solution.ontologyProjectId(), question.id());
        jdbc.update("DELETE FROM capability_questions WHERE id = ? AND solution_id = ?", question.id(), solutionId);
        requirements.touch(solutionId);
        audit.record(solution.ontologyProjectId(), "solution.capability-question.removed", actor.id(), questionId, null,
            "Capability question removed");
    }

    public SolutionResource writableResource(String solutionId, String resourceId, Actor actor) {
        writable(solutionId, actor);
        return findResource(solutionId, resourceId);
    }

    public SolutionResource memberResource(String solutionId, String resourceId, Actor actor) {
        memberSolution(solutionId, actor);
        return findResource(solutionId, resourceId);
    }

    private SolutionResource findResource(String solutionId, String resourceId) {
        return jdbc.query(
            "SELECT id, solution_id, name, resource_type, connection_mode, endpoint, description, mock_payload, created_at, data_source_id " +
            "FROM solution_resources WHERE id = ? AND solution_id = ?",
            this::mapResource,
            resourceId, solutionId
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("resource " + resourceId));
    }

    public SolutionResource addResource(
        String solutionId,
        String name,
        String resourceType,
        String connectionMode,
        String endpoint,
        String description,
        String mockPayload,
        Actor actor
    ) {
        SolutionResource resource = dataSources.createAndBindLegacy(
            solutionId, name, resourceType, connectionMode, endpoint, description, mockPayload, actor
        );
        touch(solutionId, resource.createdAt());
        return resource;
    }

    @Transactional
    public SemanticMapping addMapping(
        String solutionId,
        String resourceId,
        String sourceSelector,
        String targetIri,
        String mappingKind,
        String targetClassIri,
        String lookupSelector,
        String transformExpression,
        Actor actor
    ) {
        return addMappingUnderScope(solutionId,resourceId,sourceSelector,targetIri,mappingKind,targetClassIri,lookupSelector,transformExpression,actor,null);
    }

    SemanticMapping addMappingUnderScope(String solutionId,String resourceId,String sourceSelector,String targetIri,String mappingKind,
            String targetClassIri,String lookupSelector,String transformExpression,Actor actor,MappingScopeService.Lease lease) {
        mappingScopes.lockSolution(solutionId);
        Solution solution = writable(solutionId, actor);
        requireResource(solutionId, resourceId);
        String normalizedSelector = sourceSelector == null ? "" : sourceSelector.trim();
        String normalizedTarget = targetIri == null ? "" : targetIri.trim();
        String normalizedKind = mappingKind == null || mappingKind.isBlank() ? "SCALAR" : mappingKind.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("SCALAR", "RELATIONSHIP").contains(normalizedKind)) throw new AccessDeniedException(422, "Unsupported mapping kind");
        if (normalizedSelector.isBlank()) throw new AccessDeniedException(422, "Source selector is required");
        if (!normalizedTarget.matches("^[A-Za-z][A-Za-z0-9+.-]*:.+")) throw new AccessDeniedException(422, "Target IRI must be absolute");
        if(lease==null)mappingScopes.rejectDirect(solutionId,resourceId,normalizedSelector);
        else mappingScopes.permit(lease,solutionId,resourceId,normalizedSelector);
        if(lease==null || !lease.managed())validateMappingCompatibility(solution, resourceId, normalizedSelector, normalizedTarget, normalizedKind, targetClassIri, lookupSelector, transformExpression);
        else authorizeManagedMappingSource(solutionId,resourceId,actor);
        Integer duplicate = jdbc.queryForObject(
            "SELECT COUNT(*) FROM semantic_mappings WHERE solution_id = ? AND resource_id = ? AND source_selector = ?",
            Integer.class, solutionId, resourceId, normalizedSelector
        );
        if (duplicate != null && duplicate > 0) throw new AccessDeniedException(409, "Source selector already has a mapping; remove it before creating a replacement");
        Instant now = Instant.now();
        SemanticMapping mapping = new SemanticMapping(
            "urn:mapping:" + UUID.randomUUID(), solutionId, resourceId, normalizedSelector, normalizedTarget, normalizedKind,
            emptyToNull(targetClassIri), emptyToNull(lookupSelector), text(transformExpression), now
        );
        jdbc.update(
            "INSERT INTO semantic_mappings (id, solution_id, resource_id, source_selector, target_iri, mapping_kind, target_class_iri, lookup_selector, transform_expression, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            mapping.id(), mapping.solutionId(), mapping.resourceId(), mapping.sourceSelector(), mapping.targetIri(), mapping.mappingKind(),
            mapping.targetClassIri(), mapping.lookupSelector(), mapping.transformExpression(), offset(now)
        );
        touch(solutionId, now);
        audit.record(solution.ontologyProjectId(), "solution.mapping.created", actor.id(), mapping.id(), null, "Mapped " + mapping.sourceSelector() + " to " + mapping.targetIri());
        return mapping;
    }

    @Transactional
    public void removeMapping(String solutionId, String mappingId, Actor actor) {
        removeMappingUnderScope(solutionId,mappingId,actor,null);
    }

    void removeMappingUnderScope(String solutionId,String mappingId,Actor actor,MappingScopeService.Lease lease) {
        mappingScopes.lockSolution(solutionId);
        Solution solution = writable(solutionId, actor);
        List<SemanticMapping> matches = jdbc.query(
            mappingSelect() + "WHERE id = ? AND solution_id = ?",
            this::mapMapping, mappingId, solutionId
        );
        if (matches.isEmpty()) throw new SolutionNotFoundException("semantic mapping " + mappingId);
        SemanticMapping mapping = matches.getFirst();
        if(lease==null)mappingScopes.rejectDirect(solutionId,mapping.resourceId(),mapping.sourceSelector());
        else {mappingScopes.permit(lease,solutionId,mapping.resourceId(),mapping.sourceSelector());if(lease.managed())authorizeManagedMappingSource(solutionId,mapping.resourceId(),actor);}
        jdbc.update("DELETE FROM semantic_mappings WHERE id = ?", mappingId);
        Instant now = Instant.now();
        touch(solutionId, now);
        audit.record(solution.ontologyProjectId(), "solution.mapping.deleted", actor.id(), mappingId, null,
            "Removed mapping " + mapping.sourceSelector() + " to " + mapping.targetIri());
    }

    void authorizeManagedMappingSource(String solutionId,String resourceId,Actor actor) {
        var solution=writable(solutionId,actor);var resource=findResource(solutionId,resourceId);
        if(resource.dataSourceId()!=null && "ARCHIVED".equals(dataSources.get(resource.dataSourceId(),actor).status()))throw new AccessDeniedException(403,"MAPPING_SOURCE_UNAVAILABLE");
    }

    private void validateMappingCompatibility(
        Solution solution, String resourceId, String selector, String targetIri, String mappingKind,
        String targetClassIri, String lookupSelector, String transformExpression
    ) {
        String connectionMode = jdbc.query(
            "SELECT connection_mode FROM solution_resources WHERE id = ? AND solution_id = ?",
            (result, row) -> result.getString("connection_mode"), resourceId, solution.id()
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("resource " + resourceId));
        // Legacy fixture resources remain intentionally isolated from production-grade discovery validation.
        if ("MOCK".equals(connectionMode)) return;
        ProjectState project = projects.get(solution.ontologyProjectId());
        var target = project.ontology().createResource(targetIri);
        if (!project.ontology().contains(target, RDF.type)) {
            throw new AccessDeniedException(422, "Target ontology entity does not exist in the current project revision");
        }
        if ("RELATIONSHIP".equals(mappingKind)) {
            if (!project.ontology().contains(target, RDF.type, OWL2.ObjectProperty)) {
                throw new AccessDeniedException(422, "Relationship mappings must target an ObjectProperty");
            }
            String normalizedClass = emptyToNull(targetClassIri);
            if (normalizedClass == null || !project.ontology().contains(project.ontology().createResource(normalizedClass), RDF.type, OWL2.Class)) {
                throw new AccessDeniedException(422, "Relationship mappings require an existing target class");
            }
            if (emptyToNull(lookupSelector) == null) throw new AccessDeniedException(422, "Relationship mappings require a target lookup selector");
            List<String> ranges = project.ontology().listObjectsOfProperty(target, RDFS.range).toList().stream()
                .filter(node -> node.isURIResource()).map(node -> node.asResource().getURI()).toList();
            if (!ranges.isEmpty() && !ranges.contains(normalizedClass)) {
                throw new AccessDeniedException(422, "Relationship target class is incompatible with the ObjectProperty range");
            }
        } else if (!project.ontology().contains(target, RDF.type, OWL2.DatatypeProperty)) {
            throw new AccessDeniedException(422, "Scalar source fields must map to a DatatypeProperty; choose relationship mapping for ObjectProperty targets");
        }
        String discoveryJson = jdbc.query(
            "SELECT discovery_json FROM resource_discoveries WHERE resource_id = ? ORDER BY created_at DESC, id DESC LIMIT 1",
            (result, row) -> result.getString("discovery_json"), resourceId
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(422, "Run structure discovery before creating mappings"));
        try {
            var fields = objectMapper.readTree(discoveryJson).path("fields");
            com.fasterxml.jackson.databind.JsonNode source = null;
            for (var field : fields) if (selector.equals(field.path("selector").asText())) { source = field; break; }
            if (source == null) throw new AccessDeniedException(422, "Source selector is not present in the latest structure snapshot");
            if ("RELATIONSHIP".equals(mappingKind)) return;
            String expectedRange = switch (source.path("dataType").asText().split(":", 2)[0]) {
                case "integer" -> XSD.integer.getURI();
                case "number" -> XSD.xdouble.getURI();
                case "boolean" -> XSD.xboolean.getURI();
                default -> source.path("dataType").asText().contains("date-time") ? XSD.dateTime.getURI() : XSD.xstring.getURI();
            };
            List<String> ranges = project.ontology().listObjectsOfProperty(target, RDFS.range).toList().stream()
                .filter(node -> node.isURIResource()).map(node -> node.asResource().getURI()).toList();
            boolean convertsToString = Set.of("toString", "toLowerCase", "trim").contains(text(transformExpression));
            boolean convertsToNumber = Set.of("toInteger", "toDecimal").contains(text(transformExpression)) && ranges.stream().anyMatch(Set.of(
                XSD.integer.getURI(), XSD.xlong.getURI(), XSD.xint.getURI(), XSD.decimal.getURI(), XSD.xdouble.getURI(), XSD.xfloat.getURI())::contains);
            boolean convertsToBoolean = "toBoolean".equals(text(transformExpression)) && ranges.contains(XSD.xboolean.getURI());
            boolean convertsToDateTime = "toDateTime".equals(text(transformExpression)) && ranges.contains(XSD.dateTime.getURI());
            if (!ranges.isEmpty() && !ranges.contains(expectedRange) && !(convertsToString && ranges.contains(XSD.xstring.getURI()))
                && !convertsToNumber && !convertsToBoolean && !convertsToDateTime) {
                throw new AccessDeniedException(422, "Source datatype " + source.path("dataType").asText() + " is incompatible with target range " + String.join(", ", ranges));
            }
        } catch (AccessDeniedException error) {
            throw error;
        } catch (Exception error) {
            throw new AccessDeniedException(422, "Unable to validate the latest discovered field schema");
        }
    }

    @Transactional
    public CapabilityTest addTest(
        String solutionId,
        String resourceId,
        String name,
        String testMode,
        String inputText,
        String expectedOutput,
        String mockOutput,
        String toolName,
        Map<String, Object> toolArguments,
        ToolTestAssertions assertions,
        Actor actor
    ) {
        Solution solution = writable(solutionId, actor);
        requireResource(solutionId, resourceId);
        String normalizedMode = allowed(testMode, TEST_MODES, "test mode");
        String normalizedToolName = text(toolName);
        if ("TOOL".equals(normalizedMode) && normalizedToolName.isBlank()) {
            throw new AccessDeniedException(422, "TOOL capability tests require toolName");
        }
        Map<String, Object> normalizedArguments = toolArguments == null
            ? Map.of()
            : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(toolArguments));
        ToolTestAssertions normalizedAssertions = normalizeAssertions(assertions);
        Instant now = Instant.now();
        CapabilityTest test = new CapabilityTest(
            "urn:capability-test:" + UUID.randomUUID(), solutionId, resourceId, name.trim(), normalizedMode,
            inputText.trim(), expectedOutput.trim(), text(mockOutput), normalizedToolName, normalizedArguments, normalizedAssertions,
            "NOT_RUN", null, null, null, now
        );
        jdbc.update(
            "INSERT INTO capability_tests (id, solution_id, resource_id, name, test_mode, input_text, expected_output, mock_output, tool_name, tool_arguments_json, assertions_json, status, created_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            test.id(), test.solutionId(), test.resourceId(), test.name(), test.testMode(), test.inputText(), test.expectedOutput(),
            test.mockOutput(), emptyToNull(test.toolName()), json(test.toolArguments()), json(test.assertions()), test.status(), offset(now)
        );
        touch(solutionId, now);
        audit.record(solution.ontologyProjectId(), "solution.test.created", actor.id(), test.id(), null, "Capability test created: " + test.name());
        return test;
    }

    public CapabilityTest requiredTest(String testId, Actor actor) {
        CapabilityTest test = findTest(testId);
        memberSolution(test.solutionId(), actor);
        return test;
    }

    public Solution writableSolution(String solutionId, Actor actor) {
        return writable(solutionId, actor);
    }

    public int mappingCount(String solutionId, String resourceId) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) FROM semantic_mappings WHERE solution_id = ? AND resource_id = ?",
            Integer.class,
            solutionId, resourceId
        );
    }

    public CapabilityTest completeTest(String testId, String status, String actualOutput, String evidenceRunId, Instant now, Actor actor) {
        CapabilityTest test = findTest(testId);
        Solution solution = writable(test.solutionId(), actor);
        jdbc.update(
            "UPDATE capability_tests SET status = ?, last_actual_output = ?, last_evidence_run_id = ?, last_run_at = ? WHERE id = ?",
            status, actualOutput, evidenceRunId, offset(now), test.id()
        );
        touch(test.solutionId(), now);
        audit.record(solution.ontologyProjectId(), "solution.test.executed", actor.id(), evidenceRunId, null,
            "Capability test " + test.name() + " " + status.toLowerCase(Locale.ROOT) + " with immutable evidence");
        return findTest(test.id());
    }

    private Solution writable(String solutionId, Actor actor) {
        Solution solution = find(solutionId);
        access.requireRole(solution.ontologyProjectId(), actor, ProjectRole.MODELER);
        return solution;
    }

    private Solution find(String id) {
        return jdbc.query(
            "SELECT id, ontology_project_id, name, summary, business_goal, category, target_users, owner_actor_id, status, created_by, created_at, updated_at, requirements_revision, acceptance_targets_json FROM solutions WHERE id = ?",
            this::mapSolution,
            id
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException(id));
    }

    private CapabilityTest findTest(String id) {
        return jdbc.query(
            testSelect() + "FROM capability_tests WHERE id = ?",
            this::mapTest,
            id
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("capability test " + id));
    }

    private CapabilityQuestion findQuestion(String solutionId, String questionId) {
        return jdbc.query(
            "SELECT id, solution_id, question, acceptance_criteria, status, sort_order, created_at, traceability_json FROM capability_questions WHERE id = ? AND solution_id = ?",
            this::mapQuestion,
            questionId, solutionId
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("capability question " + questionId));
    }

    private void requireResource(String solutionId, String resourceId) {
        Boolean exists = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM solution_resources WHERE id = ? AND solution_id = ?)",
            Boolean.class,
            resourceId, solutionId
        );
        if (!Boolean.TRUE.equals(exists)) throw new AccessDeniedException(422, "Resource does not belong to this solution");
    }

    private void insertQuestion(String solutionId, String question, String acceptanceCriteria, int order, Instant now, SolutionModels.QuestionTraceability trace) {
        String id = "urn:capability-question:" + UUID.randomUUID();
        jdbc.update(
            "INSERT INTO capability_questions (id, solution_id, question, acceptance_criteria, status, sort_order, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, solutionId, question.trim(), text(acceptanceCriteria), "OPEN", order, offset(now)
        );
        jdbc.update("UPDATE capability_questions SET traceability_json=? WHERE id=?", requirements.write(trace), id);
    }

    private void touch(String solutionId, Instant now) {
        jdbc.update("UPDATE solutions SET updated_at = ? WHERE id = ?", offset(now), solutionId);
    }

    private static String allowed(String value, Set<String> accepted, String label) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!accepted.contains(normalized)) throw new AccessDeniedException(422, "Unsupported " + label + ": " + value);
        return normalized;
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static java.time.OffsetDateTime offset(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private Solution mapSolution(ResultSet result, int row) throws SQLException {
        return new Solution(
            result.getString("id"), result.getString("ontology_project_id"), result.getString("name"), result.getString("summary"),
            result.getString("business_goal"), result.getString("category"), result.getString("target_users"), result.getString("owner_actor_id"),
            result.getString("status"), result.getString("created_by"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(),
            result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant(),
            result.getLong("requirements_revision"), requirements.readTargets(result.getString("acceptance_targets_json"))
        );
    }

    private CapabilityQuestion mapQuestion(ResultSet result, int row) throws SQLException {
        return new CapabilityQuestion(
            result.getString("id"), result.getString("solution_id"), result.getString("question"), result.getString("acceptance_criteria"),
            result.getString("status"), result.getInt("sort_order"), result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(),
            requirements.readTrace(result.getString("traceability_json"))
        );
    }

    private SolutionResource mapResource(ResultSet result, int row) throws SQLException {
        return new SolutionResource(
            result.getString("id"), result.getString("solution_id"), result.getString("name"), result.getString("resource_type"),
            result.getString("connection_mode"), result.getString("endpoint"), result.getString("description"), result.getString("mock_payload"),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant(), result.getString("data_source_id")
        );
    }

    private SemanticMapping mapMapping(ResultSet result, int row) throws SQLException {
        return new SemanticMapping(
            result.getString("id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("source_selector"),
            result.getString("target_iri"), result.getString("mapping_kind"), result.getString("target_class_iri"), result.getString("lookup_selector"),
            result.getString("transform_expression"), result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private static String mappingSelect() {
        return "SELECT id, solution_id, resource_id, source_selector, target_iri, mapping_kind, target_class_iri, lookup_selector, transform_expression, created_at FROM semantic_mappings ";
    }

    private CapabilityTest mapTest(ResultSet result, int row) throws SQLException {
        java.time.OffsetDateTime lastRunAt = result.getObject("last_run_at", java.time.OffsetDateTime.class);
        return new CapabilityTest(
            result.getString("id"), result.getString("solution_id"), result.getString("resource_id"), result.getString("name"),
            result.getString("test_mode"), result.getString("input_text"), result.getString("expected_output"), result.getString("mock_output"),
            result.getString("tool_name"), readMap(result.getString("tool_arguments_json")), readAssertions(result.getString("assertions_json")),
            result.getString("status"), result.getString("last_actual_output"), result.getString("last_evidence_run_id"), lastRunAt == null ? null : lastRunAt.toInstant(),
            result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    private static String testSelect() {
        return "SELECT id, solution_id, resource_id, name, test_mode, input_text, expected_output, mock_output, tool_name, tool_arguments_json, assertions_json, " +
            "status, last_actual_output, last_evidence_run_id, last_run_at, created_at ";
    }

    private ToolTestAssertions normalizeAssertions(ToolTestAssertions assertions) {
        if (assertions == null) return new ToolTestAssertions(0, null, List.of(), List.of());
        int minimum = assertions.minimumRowCount() == null ? 0 : assertions.minimumRowCount();
        if (minimum < 0 || (assertions.maximumRowCount() != null && assertions.maximumRowCount() < minimum)) {
            throw new AccessDeniedException(422, "Capability test row count assertions are invalid");
        }
        return new ToolTestAssertions(
            minimum, assertions.maximumRowCount(),
            assertions.requiredColumns() == null ? List.of() : List.copyOf(assertions.requiredColumns()),
            assertions.maskedColumns() == null ? List.of() : List.copyOf(assertions.maskedColumns())
        );
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to serialize capability test configuration", error);
        }
    }

    private Map<String, Object> readMap(String value) {
        try {
            return objectMapper.readValue(value, new TypeReference<Map<String, Object>>() {});
        } catch (Exception error) {
            throw new IllegalStateException("Invalid capability test arguments", error);
        }
    }

    private ToolTestAssertions readAssertions(String value) {
        try {
            return normalizeAssertions(objectMapper.readValue(value, ToolTestAssertions.class));
        } catch (Exception error) {
            throw new IllegalStateException("Invalid capability test assertions", error);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private SolutionSummary mapSummary(ResultSet result, int row) throws SQLException {
        return new SolutionSummary(
            result.getString("id"), result.getString("ontology_project_id"), result.getString("name"), result.getString("summary"),
            result.getString("business_goal"), result.getString("category"), result.getString("target_users"), result.getString("owner_actor_id"),
            result.getString("status"), result.getInt("question_count"), result.getInt("resource_count"),
            result.getInt("mapping_count"), result.getInt("passed_test_count"),
            result.getObject("updated_at", java.time.OffsetDateTime.class).toInstant()
        );
    }

    public SolutionModels.RequirementsCapture requirementsCapture(String solutionId, List<String> questionIds, Actor actor) {
        return requirements.capture(solutionId, questionIds, actor);
    }

    public record NewCapabilityQuestion(String question, String acceptanceCriteria, JsonNode traceability) {
        public NewCapabilityQuestion(String question, String acceptanceCriteria) { this(question, acceptanceCriteria, null); }
    }
}
