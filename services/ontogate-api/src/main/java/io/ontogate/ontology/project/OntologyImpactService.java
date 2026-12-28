// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.util.ArrayList;
import java.util.List;

import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;

@Service
public class OntologyImpactService {
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final ProjectAccessService access;

    public OntologyImpactService(JdbcTemplate jdbc, ProjectService projects, ProjectAccessService access) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.access = access;
    }

    public ProjectImpact impact(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        ProjectState project = projects.get(projectId);
        List<ImpactConsumer> consumers = new ArrayList<>();
        consumers.addAll(jdbc.query("""
            SELECT mr.id, CONCAT('Mapping · ', mr.source_scope) AS name, mr.ontology_revision, 'ACTIVE' AS status
            FROM semantic_mapping_revisions mr
            JOIN solutions s ON s.id=mr.solution_id
            WHERE s.ontology_project_id=?
              AND mr.created_at=(
                SELECT MAX(mr2.created_at) FROM semantic_mapping_revisions mr2
                WHERE mr2.solution_id=mr.solution_id AND mr2.resource_id=mr.resource_id AND mr2.source_scope=mr.source_scope
              )
            ORDER BY mr.created_at DESC
            """, (result, row) -> consumer("MAPPING", result.getString("id"), result.getString("name"),
                result.getString("ontology_revision"), result.getString("status"), project.revision(), "/mappings"), projectId));
        consumers.addAll(jdbc.query("""
            SELECT id, name, ontology_revision, status
            FROM materialization_plans
            WHERE project_id=? AND status='ACTIVE'
            ORDER BY created_at DESC
            """, (result, row) -> consumer("MATERIALIZATION", result.getString("id"), result.getString("name"),
                result.getString("ontology_revision"), result.getString("status"), project.revision(), "/materializations"), projectId));

        int bound = (int) consumers.stream().filter(ImpactConsumer::boundToCurrentRevision).count();
        int stale = consumers.size() - bound;
        int pendingReviews = count("SELECT COUNT(*) FROM reviews WHERE project_id=? AND status='pending'", projectId);
        int releases = count("SELECT COUNT(*) FROM releases WHERE project_id=?", projectId);
        String level = bound > 0 ? "REVALIDATION_REQUIRED" : stale > 0 ? "STALE_CONSUMERS" : "CLEAR";
        List<String> guidance = new ArrayList<>();
        if (bound > 0) guidance.add(bound + " active consumer(s) are bound to the current revision and will require revalidation after a new commit");
        if (stale > 0) guidance.add(stale + " consumer(s) are already behind the current revision; verify whether they are still active");
        if (pendingReviews > 0) guidance.add("Pending reviews exist in this project; a new semantic revision will not automatically inherit prior review verdicts");
        if (guidance.isEmpty()) guidance.add("No active runtime consumers are impacted by revision bindings");
        return new ProjectImpact(projectId, project.revision(), level, bound, stale, pendingReviews, releases,
            List.copyOf(consumers), List.copyOf(guidance));
    }

    public EntityImpact entityImpact(String projectId, String iri, Actor actor) {
        access.requireMember(projectId, actor);
        ProjectState project = projects.get(projectId);
        Resource entity = project.ontology().createResource(iri);
        int incoming = project.ontology().listStatements(null, null, entity).toList().size();
        int outgoing = project.ontology().listStatements(entity, null, (RDFNode) null).toList().size();
        int shapeReferences = project.shapes().listStatements(null, null, entity).toList().size()
            + project.shapes().listStatements(entity, null, (RDFNode) null).toList().size();
        int mappings = count("""
            SELECT COUNT(*) FROM semantic_mappings m
            JOIN solutions s ON s.id=m.solution_id
            WHERE s.ontology_project_id=? AND (m.target_iri=? OR m.target_class_iri=?)
            """, projectId, iri, iri);
        int capabilityBindings = count(
            "SELECT COUNT(*) FROM capability_question_entity_bindings WHERE project_id=? AND entity_iri=?",
            projectId, iri
        );
        ProjectImpact projectImpact = impact(projectId, actor);
        String riskLevel = incoming + mappings + capabilityBindings > 0
            ? "REFERENCED"
            : outgoing + shapeReferences > 0 ? "LOCAL_ONLY" : "UNREFERENCED";
        List<String> guidance = new ArrayList<>();
        if (incoming > 0) guidance.add(incoming + " ontology statement(s) reference this entity; renaming must rewrite references and deprecation must preserve compatibility");
        if (shapeReferences > 0) guidance.add(shapeReferences + " SHACL statement(s) reference this entity or its shapes");
        if (mappings > 0) guidance.add(mappings + " data mapping(s) bind directly to this entity and require revalidation after changes");
        if (capabilityBindings > 0) guidance.add(capabilityBindings + " competency question(s) bind to this entity; reconfirm coverage after changes");
        if (projectImpact.requiresRevalidationCount() > 0)
            guidance.add(projectImpact.requiresRevalidationCount() + " downstream consumer(s) are bound to the current ontology revision");
        if (guidance.isEmpty()) guidance.add("No incoming references or downstream governance bindings found for this entity");
        return new EntityImpact(
            projectId, project.revision(), iri, riskLevel, incoming, outgoing, shapeReferences,
            mappings, capabilityBindings, projectImpact.requiresRevalidationCount(), List.copyOf(guidance)
        );
    }

    private static ImpactConsumer consumer(String kind, String id, String name, String revision, String status,
                                             String currentRevision, String actionHref) {
        return new ImpactConsumer(kind, id, name, revision, status, currentRevision.equals(revision), actionHref);
    }

    private int count(String sql, String projectId) {
        Integer value = jdbc.queryForObject(sql, Integer.class, projectId);
        return value == null ? 0 : value;
    }

    private int count(String sql, Object... arguments) {
        Integer value = jdbc.queryForObject(sql, Integer.class, arguments);
        return value == null ? 0 : value;
    }

    public record ImpactConsumer(String kind, String id, String name, String boundRevision, String status,
                                 boolean boundToCurrentRevision, String actionHref) {}
    public record ProjectImpact(String projectId, String currentRevision, String riskLevel,
                                int requiresRevalidationCount, int staleConsumerCount, int pendingReviewCount,
                                int historicalReleaseCount, List<ImpactConsumer> consumers, List<String> guidance) {}
    public record EntityImpact(
        String projectId,
        String revision,
        String entityIri,
        String riskLevel,
        int incomingReferenceCount,
        int outgoingStatementCount,
        int shapeReferenceCount,
        int mappingCount,
        int capabilityBindingCount,
        int revisionBoundConsumerCount,
        List<String> guidance
    ) {}
}
