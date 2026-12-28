// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;

@Service
public class OntologyReferenceRewriteService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectAccessService access;

    public OntologyReferenceRewriteService(JdbcTemplate jdbc, ObjectMapper json, ProjectAccessService access) {
        this.jdbc = jdbc;
        this.json = json;
        this.access = access;
    }

    public List<ReferenceRewriteView> list(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query("""
            SELECT id,change_set_id,base_revision,result_revision,operation_kind,old_iri,new_iri,status,
              applied_by,applied_at,reverted_by,reverted_at
            FROM ontology_reference_rewrites WHERE project_id=? ORDER BY applied_at DESC,id DESC LIMIT 100
            """, (result, row) -> new ReferenceRewriteView(
                result.getString("id"), projectId, result.getString("change_set_id"), result.getString("base_revision"),
                result.getString("result_revision"), result.getString("operation_kind"), result.getString("old_iri"),
                result.getString("new_iri"), result.getString("status"), result.getString("applied_by"),
                result.getObject("applied_at", OffsetDateTime.class), result.getString("reverted_by"),
                result.getObject("reverted_at", OffsetDateTime.class)
            ), projectId);
    }

    public void apply(String projectId, String changeSetId, String baseRevision, String resultRevision,
                      List<JsonNode> operations, String actorId) {
        if (operations == null) return;
        for (JsonNode operation : operations) {
            String kind = operation.path("op").asText();
            if (!List.of("renameIri", "mergeEntity").contains(kind)) continue;
            String oldIri = operation.path("iri").asText();
            String newIri = "renameIri".equals(kind)
                ? operation.path("newIri").asText()
                : operation.path("targetIri").asText();
            Snapshot snapshot = snapshot(projectId, oldIri, newIri);
            rewriteCurrentBindings(projectId, oldIri, newIri);
            String id = "urn:reference-rewrite:" + UUID.randomUUID();
            jdbc.update("""
                INSERT INTO ontology_reference_rewrites
                (id,project_id,change_set_id,base_revision,result_revision,operation_kind,old_iri,new_iri,snapshot_json,status,applied_by,applied_at)
                VALUES (?,?,?,?,?,?,?,?,?,'ACTIVE',?,?)
                """, id, projectId, changeSetId, baseRevision, resultRevision, kind, oldIri, newIri,
                write(snapshot), actorId, Instant.now().atOffset(ZoneOffset.UTC));
        }
    }

    public void reconcileRestore(String projectId, String fromRevision, String toRevision, String actorId) {
        if (fromRevision == null || toRevision == null || fromRevision.equals(toRevision)) return;
        Plan plan = resolveMultiHopPlan(projectId, fromRevision, toRevision);
        for (int index = plan.undo().size() - 1; index >= 0; index--) {
            Rewrite rewrite = plan.undo().get(index);
            restoreSnapshot(projectId, rewrite.newIri(), rewrite.snapshot());
            jdbc.update("UPDATE ontology_reference_rewrites SET status='REVERTED',reverted_by=?,reverted_at=? WHERE id=?",
                actorId, Instant.now().atOffset(ZoneOffset.UTC), rewrite.id());
        }
        for (Rewrite rewrite : plan.redo()) {
            rewriteCurrentBindings(projectId, rewrite.oldIri(), rewrite.newIri());
            jdbc.update("UPDATE ontology_reference_rewrites SET status='ACTIVE',reverted_by=NULL,reverted_at=NULL WHERE id=?", rewrite.id());
        }
    }

    private Plan resolveMultiHopPlan(String projectId, String fromRevision, String toRevision) {
        List<RewriteRow> allRewrites = jdbc.query("""
            SELECT id,change_set_id,base_revision,result_revision,old_iri,new_iri,snapshot_json,status,applied_at
            FROM ontology_reference_rewrites WHERE project_id=? ORDER BY applied_at ASC,id ASC
            """, (result, row) -> new RewriteRow(
                result.getString("id"), result.getString("change_set_id"),
                result.getString("base_revision"), result.getString("result_revision"),
                result.getString("old_iri"), result.getString("new_iri"),
                read(result.getString("snapshot_json")), result.getString("status"),
                result.getObject("applied_at", OffsetDateTime.class).toInstant()
            ), projectId);
        if (allRewrites.isEmpty()) return new Plan(List.of(), List.of());

        Map<String, List<RewriteRow>> rewritesByChangeSet = new LinkedHashMap<>();
        java.util.Set<String> activeRewriteIds = new java.util.HashSet<>();
        for (RewriteRow rw : allRewrites) {
            rewritesByChangeSet.computeIfAbsent(rw.changeSetId(), k -> new ArrayList<>()).add(rw);
            if ("ACTIVE".equals(rw.status())) {
                activeRewriteIds.add(rw.id());
            }
        }

        List<RevisionStep> chronologicalSteps = new ArrayList<>();
        java.util.Set<String> seenChangeSetIds = new java.util.HashSet<>();
        jdbc.query("""
            SELECT id,base_revision,result_revision FROM change_sets
            WHERE project_id=? ORDER BY commit_seq ASC,id ASC
            """, rs -> {
                String csId = rs.getString("id");
                String baseRev = rs.getString("base_revision");
                String resRev = rs.getString("result_revision");
                if (baseRev != null && resRev != null && !baseRev.equals(resRev)) {
                    chronologicalSteps.add(new RevisionStep(csId, baseRev, resRev));
                    seenChangeSetIds.add(csId);
                }
            }, projectId);
        for (var entry : rewritesByChangeSet.entrySet()) {
            if (seenChangeSetIds.add(entry.getKey())) {
                RewriteRow first = entry.getValue().getFirst();
                if (!first.baseRevision().equals(first.resultRevision())) {
                    chronologicalSteps.add(new RevisionStep(first.changeSetId(), first.baseRevision(), first.resultRevision()));
                }
            }
        }

        // Build chronological state tree preserving cyclic content-addressed revisits (e.g. R1 -> R2 -> R3 -> R1)
        List<HistoryNode> nodes = new ArrayList<>();
        Map<String, List<HistoryNode>> nodesByRevision = new LinkedHashMap<>();
        for (RevisionStep step : chronologicalSteps) {
            List<RewriteRow> stepRewrites = rewritesByChangeSet.getOrDefault(step.changeSetId(), List.of());
            boolean stepHasActive = stepRewrites.stream().anyMatch(rw -> "ACTIVE".equals(rw.status()));
            boolean stepAllReverted = !stepRewrites.isEmpty() && !stepHasActive;
            List<HistoryNode> parentCandidates = nodesByRevision.get(step.baseRevision());
            HistoryNode parent = null;
            if (parentCandidates != null && !parentCandidates.isEmpty()) {
                if (!stepAllReverted) {
                    for (int i = parentCandidates.size() - 1; i >= 0; i--) {
                        HistoryNode cand = parentCandidates.get(i);
                        if (allPathRewritesActive(cand, activeRewriteIds)) {
                            parent = cand;
                            break;
                        }
                    }
                }
                if (parent == null) {
                    parent = parentCandidates.getLast();
                }
            } else {
                parent = new HistoryNode(nodes.size(), step.baseRevision(), null, List.of());
                nodes.add(parent);
                nodesByRevision.computeIfAbsent(parent.revision(), k -> new ArrayList<>()).add(parent);
            }
            List<RewriteRow> nextPath = new ArrayList<>(parent.pathRewrites().size() + stepRewrites.size());
            nextPath.addAll(parent.pathRewrites());
            nextPath.addAll(stepRewrites);
            HistoryNode child = new HistoryNode(nodes.size(), step.resultRevision(), parent, List.copyOf(nextPath));
            nodes.add(child);
            nodesByRevision.computeIfAbsent(child.revision(), k -> new ArrayList<>()).add(child);
        }

        HistoryNode fromNode = selectFromNode(nodesByRevision.get(fromRevision), activeRewriteIds);
        List<HistoryNode> toCandidates = nodesByRevision.get(toRevision);
        if (fromNode != null && toCandidates != null && !toCandidates.isEmpty()) {
            Plan bestPlan = null;
            int bestCost = Integer.MAX_VALUE;
            HistoryNode fromRoot = rootOf(fromNode);
            for (HistoryNode toCand : toCandidates) {
                if (rootOf(toCand) != fromRoot) continue;
                HistoryNode lca = lowestCommonAncestor(fromNode, toCand);
                if (lca == null) continue;
                int lcaRewriteCount = lca.pathRewrites().size();
                List<Rewrite> undo = new ArrayList<>();
                for (int i = lcaRewriteCount; i < fromNode.pathRewrites().size(); i++) {
                    RewriteRow rw = fromNode.pathRewrites().get(i);
                    if ("ACTIVE".equals(rw.status())) undo.add(rw.toRewrite());
                }
                List<Rewrite> redo = new ArrayList<>();
                for (int i = lcaRewriteCount; i < toCand.pathRewrites().size(); i++) {
                    RewriteRow rw = toCand.pathRewrites().get(i);
                    if ("REVERTED".equals(rw.status())) redo.add(rw.toRewrite());
                }
                int cost = undo.size() + redo.size();
                if (bestPlan == null || cost < bestCost) {
                    bestCost = cost;
                    bestPlan = new Plan(List.copyOf(undo), List.copyOf(redo));
                }
            }
            if (bestPlan != null) {
                return bestPlan;
            }
        }

        List<Rewrite> directUndo = rows(projectId, toRevision, fromRevision, "ACTIVE");
        List<Rewrite> directRedo = rows(projectId, fromRevision, toRevision, "REVERTED");
        if (!directUndo.isEmpty() || !directRedo.isEmpty()) {
            return new Plan(directUndo, directRedo);
        }

        Instant fromRecorded = revisionRecordedAt(projectId, fromRevision);
        Instant toRecorded = revisionRecordedAt(projectId, toRevision);
        if (fromRecorded != null && toRecorded != null) {
            if (toRecorded.isBefore(fromRecorded)) {
                List<Rewrite> undo = allRewrites.stream()
                    .filter(rw -> "ACTIVE".equals(rw.status()) && rw.appliedAt().isAfter(toRecorded))
                    .map(RewriteRow::toRewrite)
                    .toList();
                return new Plan(undo, List.of());
            }
            if (toRecorded.isAfter(fromRecorded)) {
                List<Rewrite> redo = allRewrites.stream()
                    .filter(rw -> "REVERTED".equals(rw.status()) && !rw.appliedAt().isAfter(toRecorded))
                    .map(RewriteRow::toRewrite)
                    .toList();
                return new Plan(List.of(), redo);
            }
        }
        return new Plan(List.of(), List.of());
    }

    private static boolean allPathRewritesActive(HistoryNode node, java.util.Set<String> activeRewriteIds) {
        for (RewriteRow rw : node.pathRewrites()) {
            if (!activeRewriteIds.contains(rw.id())) return false;
        }
        return true;
    }

    private static HistoryNode selectFromNode(List<HistoryNode> candidates, java.util.Set<String> activeRewriteIds) {
        if (candidates == null || candidates.isEmpty()) return null;
        for (int i = candidates.size() - 1; i >= 0; i--) {
            HistoryNode cand = candidates.get(i);
            if (cand.pathRewrites().size() == activeRewriteIds.size() && allPathRewritesActive(cand, activeRewriteIds)) {
                return cand;
            }
        }
        HistoryNode best = null;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = candidates.size() - 1; i >= 0; i--) {
            HistoryNode cand = candidates.get(i);
            int matched = 0;
            int inactiveOnPath = 0;
            for (RewriteRow rw : cand.pathRewrites()) {
                if (activeRewriteIds.contains(rw.id())) matched++;
                else inactiveOnPath++;
            }
            int diff = inactiveOnPath + (activeRewriteIds.size() - matched);
            if (best == null || diff < bestDiff) {
                bestDiff = diff;
                best = cand;
            }
        }
        return best;
    }

    private static HistoryNode rootOf(HistoryNode node) {
        HistoryNode cur = node;
        while (cur.parent() != null) cur = cur.parent();
        return cur;
    }

    private static HistoryNode lowestCommonAncestor(HistoryNode a, HistoryNode b) {
        java.util.Set<Integer> ancestorsA = new java.util.HashSet<>();
        for (HistoryNode cur = a; cur != null; cur = cur.parent()) {
            ancestorsA.add(cur.index());
        }
        for (HistoryNode cur = b; cur != null; cur = cur.parent()) {
            if (ancestorsA.contains(cur.index())) return cur;
        }
        return null;
    }

    private Instant revisionRecordedAt(String projectId, String revision) {
        return jdbc.query(
            "SELECT recorded_at FROM project_revisions WHERE project_id=? AND revision=? ORDER BY recorded_at ASC LIMIT 1",
            (rs, row) -> rs.getObject("recorded_at", OffsetDateTime.class).toInstant(),
            projectId, revision
        ).stream().findFirst().orElse(null);
    }

    private Snapshot snapshot(String projectId, String iri, String rewrittenIri) {
        List<Map<String, Object>> mappings = jdbc.query("""
            SELECT m.id,m.target_iri,m.target_class_iri FROM semantic_mappings m
            JOIN solutions s ON s.id=m.solution_id
            WHERE s.ontology_project_id=? AND (m.target_iri=? OR m.target_class_iri=?)
            ORDER BY m.id
            """, (result, row) -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("id", result.getString("id"));
                value.put("targetIri", result.getString("target_iri"));
                value.put("targetClassIri", result.getString("target_class_iri"));
                return value;
            }, projectId, iri, iri);
        List<Map<String, Object>> bindings = jdbc.query("""
            SELECT question_id,entity_iri,coverage_kind,rationale,updated_by,updated_at
            FROM capability_question_entity_bindings WHERE project_id=? AND entity_iri=? ORDER BY question_id
            """, (result, row) -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("questionId", result.getString("question_id"));
                value.put("entityIri", result.getString("entity_iri"));
                value.put("coverageKind", result.getString("coverage_kind"));
                value.put("rationale", result.getString("rationale"));
                value.put("updatedBy", result.getString("updated_by"));
                value.put("updatedAt", result.getObject("updated_at", java.time.OffsetDateTime.class).toString());
                return value;
            }, projectId, iri);
        List<Map<String, Object>> existingTargetBindings = jdbc.query("""
            SELECT question_id,entity_iri,coverage_kind,rationale,updated_by,updated_at
            FROM capability_question_entity_bindings WHERE project_id=? AND entity_iri=? ORDER BY question_id
            """, (result, row) -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("questionId", result.getString("question_id"));
                value.put("entityIri", result.getString("entity_iri"));
                value.put("coverageKind", result.getString("coverage_kind"));
                value.put("rationale", result.getString("rationale"));
                value.put("updatedBy", result.getString("updated_by"));
                value.put("updatedAt", result.getObject("updated_at", java.time.OffsetDateTime.class).toString());
                return value;
            }, projectId, rewrittenIri);
        return new Snapshot(mappings, bindings, existingTargetBindings);
    }

    private void rewriteCurrentBindings(String projectId, String oldIri, String newIri) {
        jdbc.update("""
            UPDATE semantic_mappings SET target_iri=CASE WHEN target_iri=? THEN ? ELSE target_iri END,
              target_class_iri=CASE WHEN target_class_iri=? THEN ? ELSE target_class_iri END
            WHERE solution_id IN (SELECT id FROM solutions WHERE ontology_project_id=?)
              AND (target_iri=? OR target_class_iri=?)
            """, oldIri, newIri, oldIri, newIri, projectId, oldIri, oldIri);
        List<Map<String, Object>> bindings = jdbc.query("""
            SELECT question_id,coverage_kind,rationale,updated_by,updated_at
            FROM capability_question_entity_bindings WHERE project_id=? AND entity_iri=?
            """, (result, row) -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("questionId", result.getString("question_id"));
                value.put("coverageKind", result.getString("coverage_kind"));
                value.put("rationale", result.getString("rationale"));
                value.put("updatedBy", result.getString("updated_by"));
                value.put("updatedAt", result.getObject("updated_at"));
                return value;
            }, projectId, oldIri);
        for (Map<String, Object> binding : bindings) {
            int existing = count("SELECT COUNT(*) FROM capability_question_entity_bindings WHERE project_id=? AND question_id=? AND entity_iri=?",
                projectId, binding.get("questionId"), newIri);
            if (existing == 0) jdbc.update("UPDATE capability_question_entity_bindings SET entity_iri=? WHERE project_id=? AND question_id=? AND entity_iri=?",
                newIri, projectId, binding.get("questionId"), oldIri);
            else jdbc.update("DELETE FROM capability_question_entity_bindings WHERE project_id=? AND question_id=? AND entity_iri=?",
                projectId, binding.get("questionId"), oldIri);
        }
    }

    private void restoreSnapshot(String projectId, String rewrittenIri, Snapshot snapshot) {
        for (Map<String, Object> mapping : snapshot.mappings())
            jdbc.update("UPDATE semantic_mappings SET target_iri=?,target_class_iri=? WHERE id=?",
                mapping.get("targetIri"), mapping.get("targetClassIri"), mapping.get("id"));
        for (Map<String, Object> binding : snapshot.bindings()) {
            boolean targetExisted = snapshot.existingTargetBindings().stream()
                .anyMatch(existing -> existing.get("questionId").equals(binding.get("questionId")));
            if (!targetExisted) {
                jdbc.update("DELETE FROM capability_question_entity_bindings WHERE project_id=? AND question_id=? AND entity_iri=?",
                    projectId, binding.get("questionId"), rewrittenIri);
            }
            jdbc.update("""
                INSERT INTO capability_question_entity_bindings
                (project_id,question_id,entity_iri,coverage_kind,rationale,updated_by,updated_at)
                VALUES (?,?,?,?,?,?,?)
                """, projectId, binding.get("questionId"), binding.get("entityIri"), binding.get("coverageKind"),
                binding.get("rationale"), binding.get("updatedBy"), java.time.OffsetDateTime.parse(String.valueOf(binding.get("updatedAt"))));
        }
    }

    private List<Rewrite> rows(String projectId, String baseRevision, String resultRevision, String status) {
        return jdbc.query("""
            SELECT * FROM ontology_reference_rewrites
            WHERE project_id=? AND base_revision=? AND result_revision=? AND status=? ORDER BY applied_at,id
            """, (result, row) -> new Rewrite(
                result.getString("id"), result.getString("old_iri"), result.getString("new_iri"), read(result.getString("snapshot_json"))
            ), projectId, baseRevision, resultRevision, status);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private String write(Snapshot value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalStateException("Unable to store ontology reference rewrite snapshot", error); }
    }

    private Snapshot read(String value) {
        try {
            Map<String, List<Map<String, Object>>> data = json.readValue(value, new TypeReference<>() {});
            return new Snapshot(
                data.getOrDefault("mappings", List.of()), data.getOrDefault("bindings", List.of()),
                data.getOrDefault("existingTargetBindings", List.of())
            );
        } catch (Exception error) { throw new IllegalStateException("Stored ontology reference rewrite snapshot is invalid", error); }
    }

    private record Snapshot(List<Map<String, Object>> mappings, List<Map<String, Object>> bindings,
                            List<Map<String, Object>> existingTargetBindings) {}
    private record Rewrite(String id, String oldIri, String newIri, Snapshot snapshot) {}
    private record RewriteRow(String id, String changeSetId, String baseRevision, String resultRevision,
                              String oldIri, String newIri, Snapshot snapshot, String status, Instant appliedAt) {
        Rewrite toRewrite() { return new Rewrite(id, oldIri, newIri, snapshot); }
    }
    private record RevisionStep(String changeSetId, String baseRevision, String resultRevision) {}
    private record HistoryNode(int index, String revision, HistoryNode parent, List<RewriteRow> pathRewrites) {}
    private record Plan(List<Rewrite> undo, List<Rewrite> redo) {}
    public record ReferenceRewriteView(String id, String projectId, String changeSetId, String baseRevision,
                                       String resultRevision, String operationKind, String oldIri, String newIri,
                                       String status, String appliedBy, OffsetDateTime appliedAt,
                                       String revertedBy, OffsetDateTime revertedAt) {}
}
