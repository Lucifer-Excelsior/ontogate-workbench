// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.quality;

import static io.ontogate.ontology.quality.QualityEvolutionModels.CategoryEvolution;
import static io.ontogate.ontology.quality.QualityEvolutionModels.QualityEvolution;
import static io.ontogate.ontology.quality.QualityEvolutionModels.RevisionQuality;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import io.ontogate.ontology.changes.OntologyDiffService;
import io.ontogate.ontology.changes.OntologyDiffService.StatementChange;
import io.ontogate.ontology.project.OntologyImpactService;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;

@Service
public class QualityEvolutionService {
    private static final Map<String, String> LABELS = Map.of(
        "ENTITY", "Entity Definitions", "ANNOTATION", "Labels & Descriptions", "CLASS_HIERARCHY", "Class Hierarchy",
        "PROPERTY_SEMANTICS", "Property Semantics", "ASSERTION", "Assertions & Instances", "SHAPE", "SHACL Constraints"
    );
    private final OntologyDiffService diffs;
    private final OntologyImpactService impacts;
    private final QualityGovernanceService quality;
    private final ProjectAccessService access;

    public QualityEvolutionService(OntologyDiffService diffs, OntologyImpactService impacts, QualityGovernanceService quality, ProjectAccessService access) {
        this.diffs = diffs;
        this.impacts = impacts;
        this.quality = quality;
        this.access = access;
    }

    public QualityEvolution evolution(String projectId, String fromRevision, String toRevision, Actor actor) {
        access.requireMember(projectId, actor);
        var diff = diffs.diff(projectId, fromRevision, toRevision);
        var impact = impacts.impact(projectId, actor);
        List<QualityModels.QualityRun> runs = quality.runs(projectId, actor);
        var before = runs.stream().filter(run -> run.revision().equals(diff.fromRevision())).findFirst().orElse(null);
        var after = runs.stream().filter(run -> run.revision().equals(diff.toRevision())).findFirst().orElse(null);
        List<CategoryEvolution> categories = LABELS.keySet().stream().sorted().map(category -> category(
            category,
            (int) diff.added().stream().filter(item -> category.equals(item.category())).count(),
            (int) diff.removed().stream().filter(item -> category.equals(item.category())).count()
        )).filter(item -> item.addedCount() + item.removedCount() > 0).toList();
        LinkedHashSet<String> changed = new LinkedHashSet<>();
        List<StatementChange> changes = new ArrayList<>(); changes.addAll(diff.added()); changes.addAll(diff.removed());
        changes.stream().sorted(Comparator.comparing(StatementChange::subject)).forEach(item -> {
            if (item.subject().startsWith("http")) changed.add(item.subject());
            if ("IRI".equals(item.objectType()) && item.object().startsWith("http")) changed.add(item.object());
        });
        boolean breaking = categories.stream().anyMatch(item -> "HIGH".equals(item.risk()));
        String decision = after == null ? "QUALITY_RUN_REQUIRED" : !"PASSED".equals(after.status()) ? "BLOCKED" : breaking || impact.requiresRevalidationCount() > 0 ? "REVALIDATION_REQUIRED" : "READY_FOR_REVIEW";
        String summary = summary(categories, before, after, impact.requiresRevalidationCount());
        List<String> guidance = new ArrayList<>(impact.guidance());
        if (after == null) guidance.add(0, "Target revision has no policy quality run and cannot enter review or release");
        else if (!"PASSED".equals(after.status())) guidance.add(0, "Target revision has " + after.blockerCount() + " unwaived blocking issue(s)");
        if (breaking) guidance.add("High-risk semantic changes (deletions or tighter constraints) require downstream owner revalidation");
        return new QualityEvolution(projectId, diff.fromRevision(), diff.toRevision(), decision, summary, categories,
            changed.stream().limit(200).toList(), view(before), view(after), after == null ? 0 : after.newCount(),
            after == null ? 0 : after.resolvedCount(), after == null ? 0 : after.persistentCount(), impact.riskLevel(),
            impact.requiresRevalidationCount(), impact.staleConsumerCount(), impact.consumers(), List.copyOf(guidance), Instant.now());
    }

    public String markdown(String projectId, String fromRevision, String toRevision, Actor actor) {
        QualityEvolution report = evolution(projectId, fromRevision, toRevision, actor);
        StringBuilder out = new StringBuilder("# Ontology Quality and Evolution Report\n\n")
            .append("- Project: `").append(report.projectId()).append("`\n")
            .append("- Comparison: `").append(report.fromRevision()).append("` -> `").append(report.toRevision()).append("`\n")
            .append("- Delivery Decision: **").append(report.decision()).append("**\n")
            .append("- Generated At: ").append(report.generatedAt()).append("\n\n")
            .append("## Executive Summary\n\n").append(report.summary()).append("\n\n")
            .append("## Semantic Changes\n\n| Layer | Added | Removed | Risk | Explanation |\n|---|---:|---:|---|---|\n");
        report.categories().forEach(item -> out.append("| ").append(item.label()).append(" | ").append(item.addedCount()).append(" | ").append(item.removedCount()).append(" | ").append(item.risk()).append(" | ").append(item.explanation()).append(" |\n"));
        out.append("\n## Quality Regression\n\n");
        appendQuality(out, "Before", report.beforeQuality()); appendQuality(out, "After", report.afterQuality());
        out.append("\n- New Findings: ").append(report.newFindingCount()).append("\n- Resolved Findings: ").append(report.resolvedFindingCount()).append("\n- Persistent Findings: ").append(report.persistentFindingCount()).append("\n")
            .append("\n## Governed Waivers\n\n");
        List<QualityModels.QualityWaiver> waivers = quality.waivers(projectId, actor);
        if (waivers.isEmpty()) out.append("No active waivers.\n");
        else waivers.forEach(item -> out.append("- ").append(item.status()).append(" · ").append(item.ruleKey()).append(" · ").append(item.reason())
            .append(item.evidenceUri() == null ? "" : " · evidence " + item.evidenceUri())
            .append(item.expiresAt() == null ? "" : " · expires " + item.expiresAt()).append("\n"));
        out.append("\n## Downstream Impact\n\n- Requires Revalidation: ").append(report.requiresRevalidationCount()).append("\n- Stale Consumers: ").append(report.staleConsumerCount()).append("\n");
        report.consumers().forEach(item -> out.append("- ").append(item.kind()).append(" · ").append(item.name()).append(" · revision `").append(item.boundRevision()).append("` · ").append(item.boundToCurrentRevision() ? "Bound to current revision" : "Requires upgrade review").append("\n"));
        out.append("\n## Recommended Actions\n\n"); report.guidance().forEach(item -> out.append("- ").append(item).append("\n"));
        out.append("\n## Standards and Evidence Boundary\n\nRDF 1.1, RDFS 1.1, OWL 2 EL, SHACL 1.0 Core, and competency question rules are executed in layers; each run binds an immutable revision, policy version, and SHA-256 findings digest.\n");
        return out.toString();
    }

    private static CategoryEvolution category(String category, int added, int removed) {
        String risk = removed > 0 && List.of("ENTITY", "PROPERTY_SEMANTICS", "SHAPE").contains(category) ? "HIGH" : removed > 0 ? "MEDIUM" : "LOW";
        String explanation = switch (category) {
            case "ENTITY" -> removed > 0 ? "Removing entities may invalidate downstream mappings, queries, and APIs." : "Adding new entities is generally backwards-compatible.";
            case "ANNOTATION" -> "Affects labels, search, and documentation without altering logical reasoning.";
            case "CLASS_HIERARCHY" -> "Alters taxonomic classification and inheritance; re-check query results.";
            case "PROPERTY_SEMANTICS" -> "Alters domain, range, or property axioms; may impact mappings and validation.";
            case "ASSERTION" -> "Alters instance-level facts and query evidence.";
            case "SHAPE" -> removed > 0 ? "Removing or rewriting SHACL constraints may weaken governance enforcement." : "Adding SHACL constraints may cause existing data to fail validation.";
            default -> "Semantic asset changed.";
        };
        return new CategoryEvolution(category, LABELS.get(category), added, removed, risk, explanation);
    }

    private static String summary(List<CategoryEvolution> categories, QualityModels.QualityRun before, QualityModels.QualityRun after, int revalidation) {
        int additions = categories.stream().mapToInt(CategoryEvolution::addedCount).sum();
        int removals = categories.stream().mapToInt(CategoryEvolution::removedCount).sum();
        String quality = after == null ? "target revision has not yet run the quality gate" : "target revision quality gate " + ("PASSED".equals(after.status()) ? "passed" : "failed") + " with " + after.blockerCount() + " blocker(s)";
        return "Evolution added " + additions + " and removed " + removals + " semantic statement(s); " + quality + "; " + revalidation + " downstream consumer(s) require revalidation.";
    }

    private static RevisionQuality view(QualityModels.QualityRun run) {
        return run == null ? null : new RevisionQuality(run.revision(), run.status(), run.blockerCount(), run.warningCount(), run.infoCount(), run.waivedCount(), run.findingsSha256());
    }

    private static void appendQuality(StringBuilder out, String label, RevisionQuality quality) {
        if (quality == null) out.append("- ").append(label).append(": No policy quality run\n");
        else out.append("- ").append(label).append(": ").append(quality.status()).append(" · Blockers ").append(quality.blockerCount()).append(" · Warnings ").append(quality.warningCount()).append(" · Waived ").append(quality.waivedCount()).append(" · evidence `").append(quality.evidenceSha256()).append("`\n");
    }
}
