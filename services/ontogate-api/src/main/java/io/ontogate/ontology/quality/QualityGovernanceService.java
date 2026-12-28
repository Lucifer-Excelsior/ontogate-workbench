// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.quality;

import static io.ontogate.ontology.quality.QualityModels.PolicyRuleInput;
import static io.ontogate.ontology.quality.QualityModels.QualityFinding;
import static io.ontogate.ontology.quality.QualityModels.QualityPolicy;
import static io.ontogate.ontology.quality.QualityModels.QualityRepairPreflight;
import static io.ontogate.ontology.quality.QualityModels.QualityRepairResult;
import static io.ontogate.ontology.quality.QualityModels.QualityRun;
import static io.ontogate.ontology.quality.QualityModels.QualityWaiver;
import static io.ontogate.ontology.quality.QualityModels.RuleDefinition;
import static io.ontogate.ontology.quality.QualityModels.RuleSetting;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.changes.ChangeSetRequest;
import io.ontogate.ontology.changes.ChangeSetService;
import io.ontogate.ontology.materialization.MaterializationService;
import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.validation.ValidationService;

@Service
public class QualityGovernanceService {
    private static final Set<String> SEVERITIES = Set.of("BLOCKER", "WARNING", "INFO");
    private static final List<RuleDefinition> CATALOG = List.of(
        new RuleDefinition("RDF.SYNTAX", "RDF Syntax Parseable", "RDF", "RDF 1.1", "Verify that semantic assets parse cleanly with a standard RDF parser.", "Fix syntax issues in the source file and re-import.", false, "BLOCKER", 0),
        new RuleDefinition("OWL.CONSISTENCY", "OWL Logical Consistency", "OWL", "OWL 2 EL", "Verify ontology consistency within the OWL 2 EL profile using ELK.", "Inspect disjointness axioms, class assertions, and domain/range conflicts.", true, "BLOCKER", 0),
        new RuleDefinition("OWL.UNSATISFIABLE_CLASS", "Unsatisfiable Classes", "OWL", "OWL 2 EL", "Detect OWL classes that cannot have any valid instances.", "Review inherited disjointness constraints and restriction combinations.", true, "BLOCKER", 0),
        new RuleDefinition("SHACL.CONFORMANCE", "SHACL Constraint Conformance", "SHACL", "SHACL 1.0 Core", "Preserve focus node, property path, and source shape for every violation.", "Fix the violating value, datatype, cardinality, or shape definition.", true, "BLOCKER", 0),
        new RuleDefinition("NAMING.LABEL_REQUIRED", "Entity Display Label Complete", "NAMING", "RDFS 1.1", "Classes, properties, and individuals should carry at least one rdfs:label.", "Add a display label in the project default language.", true, "WARNING", 0),
        new RuleDefinition("STRUCTURE.PROPERTY_DOMAIN_RANGE", "Property Domain & Range Complete", "STRUCTURE", "RDFS 1.1", "Object and datatype properties should declare rdfs:domain and rdfs:range.", "Specify applicable domain classes and range types in the property inspector.", true, "WARNING", 0),
        new RuleDefinition("STRUCTURE.ISOLATED_CLASS", "Isolated Class Check", "STRUCTURE", "OWL 2", "Identify classes with neither superclasses nor subclasses.", "Confirm the class is intentionally top-level or attach it to the hierarchy.", true, "INFO", 0),
        new RuleDefinition("CAPABILITY.CQ_BINDING", "Competency Question Coverage", "CAPABILITY", "CQ", "Every competency question in a solution should bind to at least one ontology entity.", "Bind each competency question to covering ontology entities.", true, "WARNING", 0)
    );
    private static final Map<String, RuleDefinition> DEFINITIONS = CATALOG.stream().collect(Collectors.toUnmodifiableMap(RuleDefinition::key, item -> item));

    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final ProjectAccessService access;
    private final ValidationService validation;
    private final AuditService audit;
    private final ObjectMapper json;
    private final ChangeSetService changeSets;
    private final org.springframework.beans.factory.ObjectProvider<MaterializationService> materializations;
    private final org.springframework.beans.factory.ObjectProvider<ABoxTimelineService> timeline;
    private final TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public QualityGovernanceService(JdbcTemplate jdbc, ProjectService projects, ProjectAccessService access,
                                    ValidationService validation, AuditService audit, ObjectMapper json,
                                    ChangeSetService changeSets,
                                    org.springframework.beans.factory.ObjectProvider<MaterializationService> materializations,
                                    org.springframework.beans.factory.ObjectProvider<ABoxTimelineService> timeline,
                                    PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.access = access;
        this.validation = validation;
        this.audit = audit;
        this.json = json;
        this.changeSets = changeSets;
        this.materializations = materializations;
        this.timeline = timeline;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    public QualityGovernanceService(JdbcTemplate jdbc, ProjectService projects, ProjectAccessService access,
                                    ValidationService validation, AuditService audit, ObjectMapper json,
                                    ChangeSetService changeSets,
                                    org.springframework.beans.factory.ObjectProvider<MaterializationService> materializations,
                                    org.springframework.beans.factory.ObjectProvider<ABoxTimelineService> timeline) {
        this(jdbc, projects, access, validation, audit, json, changeSets, materializations, timeline, null);
    }

    public QualityGovernanceService(JdbcTemplate jdbc, ProjectService projects, ProjectAccessService access,
                                    ValidationService validation, AuditService audit, ObjectMapper json, ChangeSetService changeSets) {
        this(jdbc, projects, access, validation, audit, json, changeSets, null, null, null);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public List<RuleDefinition> rules() {
        return CATALOG;
    }

    @Transactional
    public QualityPolicy policy(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return ensurePolicy(projectId, actor.id());
    }

    private static final Set<String> CORE_SEMANTIC_RULES = Set.of(
        "OWL.CONSISTENCY", "OWL.UNSATISFIABLE_CLASS", "SHACL.CONFORMANCE"
    );

    @Transactional
    public QualityPolicy updatePolicy(String projectId, String name, String description, List<PolicyRuleInput> inputs, Actor actor) {
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.OWNER);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", projectId);
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.OWNER);
        QualityPolicy current = ensurePolicy(projectId, actor.id());
        String normalizedName = required(name, "Policy name");
        String normalizedDescription = text(description);
        boolean standardTier = "STANDARD".equalsIgnoreCase(projects.governanceTier(projectId));
        Map<String, PolicyRuleInput> requested = new LinkedHashMap<>();
        if (inputs != null) for (PolicyRuleInput input : inputs) {
            if (input == null || !DEFINITIONS.containsKey(input.ruleKey())) throw invalid("Unknown quality rule: " + (input == null ? "null" : input.ruleKey()));
            if (requested.put(input.ruleKey(), input) != null) throw invalid("Duplicate quality rule: " + input.ruleKey());
            severity(input.severity());
            if (input.threshold() < 0 || input.threshold() > 100000) throw invalid("Rule threshold must be between 0 and 100000");
            scope(input.scopeJson());
        }
        Map<String, RuleSetting> existing = current.rules().stream().collect(Collectors.toMap(RuleSetting::ruleKey, item -> item));
        record ResolvedRule(String key, boolean enabled, String severity, int threshold, String scopeJson) {}
        List<ResolvedRule> resolvedRules = new ArrayList<>(CATALOG.size());
        boolean changed = !java.util.Objects.equals(current.name(), normalizedName)
            || !java.util.Objects.equals(text(current.description()), normalizedDescription);
        for (RuleDefinition definition : CATALOG) {
            RuleSetting prior = existing.get(definition.key());
            PolicyRuleInput input = requested.get(definition.key());
            boolean enabled = input == null ? prior.enabled() : input.enabled();
            String configuredSeverity = input == null ? prior.severity() : severity(input.severity());
            int threshold = input == null ? prior.threshold() : input.threshold();
            String scopeJson = input == null ? prior.scopeJson() : scope(input.scopeJson());
            if (standardTier && CORE_SEMANTIC_RULES.contains(definition.key())) {
                if (!enabled || !"BLOCKER".equals(configuredSeverity) || threshold != 0) {
                    throw invalid("Core semantic rule " + definition.key()
                        + " cannot be disabled, downgraded below BLOCKER, or given a non-zero threshold in STANDARD governance tier");
                }
            }
            if (prior == null
                || prior.enabled() != enabled
                || !java.util.Objects.equals(prior.severity(), configuredSeverity)
                || prior.threshold() != threshold
                || !java.util.Objects.equals(scope(prior.scopeJson()), scopeJson)) {
                changed = true;
            }
            resolvedRules.add(new ResolvedRule(definition.key(), enabled, configuredSeverity, threshold, scopeJson));
        }
        if (!changed) {
            return current;
        }
        int version = current.version() + 1;
        String id = "urn:quality-policy:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("UPDATE quality_policies SET active = FALSE, updated_by = ?, updated_at = ? WHERE project_id = ? AND active = TRUE", actor.id(), offset(now), projectId);
        jdbc.update("INSERT INTO quality_policies (id, project_id, name, description, version, active, created_by, created_at, updated_by, updated_at) VALUES (?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?)",
            id, projectId, normalizedName, normalizedDescription, version, actor.id(), offset(now), actor.id(), offset(now));
        for (ResolvedRule rule : resolvedRules) {
            insertSetting(id, rule.key(), rule.enabled(), rule.severity(), rule.threshold(), rule.scopeJson(), actor.id(), now);
        }
        audit.record(projectId, "quality.policy.updated", actor.id(), id, projects.get(projectId).revision(), "Activated quality policy version " + version);
        return findPolicy(id);
    }

    public QualityRun run(String projectId, Actor actor) {
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER, io.ontogate.ontology.security.ProjectRole.REVIEWER);
        return execute(projectId, projects.get(projectId), actor.id(), actor);
    }

    public QualityRun runGate(String projectId, ProjectState state, String actorId) {
        return execute(projectId, state, actorId, null);
    }

    public List<QualityRun> runs(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        List<QualityRun> loaded = jdbc.query(runSelect() + " WHERE project_id = ? ORDER BY executed_at DESC, id DESC LIMIT 101", this::mapRun, projectId);
        if (loaded.isEmpty()) return List.of();
        String placeholders = String.join(", ", java.util.Collections.nCopies(loaded.size(), "?"));
        Object[] runIds = loaded.stream().map(QualityRun::id).toArray();
        Map<String, List<QualityFinding>> findingsByRun = new LinkedHashMap<>();
        for (QualityRun r : loaded) findingsByRun.put(r.id(), new ArrayList<>());
        jdbc.query(
            "SELECT * FROM quality_findings WHERE run_id IN (" + placeholders + ") " +
            "ORDER BY CASE severity WHEN 'BLOCKER' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END, rule_key, focus_node, id",
            rs -> {
                QualityFinding f = mapFinding(rs, 0);
                List<QualityFinding> bucket = findingsByRun.get(f.runId());
                if (bucket != null) bucket.add(f);
            },
            runIds
        );
        int returnCount = Math.min(loaded.size(), 100);
        List<QualityRun> hydrated = new ArrayList<>(returnCount);
        for (int i = 0; i < returnCount; i++) {
            QualityRun run = loaded.get(i);
            List<QualityFinding> findings = List.copyOf(findingsByRun.getOrDefault(run.id(), List.of()));
            Set<String> current = findings.stream().map(QualityFinding::fingerprint).collect(Collectors.toSet());
            Set<String> previous = (i + 1 < loaded.size())
                ? findingsByRun.getOrDefault(loaded.get(i + 1).id(), List.of()).stream().map(QualityFinding::fingerprint).collect(Collectors.toSet())
                : Set.of();
            int persistent = (int) current.stream().filter(previous::contains).count();
            int newlyFound = current.size() - persistent;
            int resolved = (int) previous.stream().filter(item -> !current.contains(item)).count();
            hydrated.add(new QualityRun(
                run.id(), run.projectId(), run.revision(), run.policyId(), run.policyVersion(), run.status(),
                run.blockerCount(), run.warningCount(), run.infoCount(), run.waivedCount(),
                newlyFound, resolved, persistent, run.findingsSha256(), findings, run.executedBy(), run.executedAt()
            ));
        }
        return List.copyOf(hydrated);
    }

    public QualityRun getRun(String runId, Actor actor) {
        QualityRun run = findRun(runId);
        access.requireMember(run.projectId(), actor);
        return withFindingsAndComparison(run);
    }

    @Transactional
    public QualityWaiver requestWaiver(String projectId, String ruleKey, String fingerprint, String reason, String evidenceUri, Instant expiresAt, Actor actor) {
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", String.class, projectId);
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
        if (!DEFINITIONS.containsKey(ruleKey)) throw invalid("Unknown quality rule: " + ruleKey);
        validateStandardTierWaiverPolicy(projectId, ruleKey, fingerprint, expiresAt);
        String normalizedFingerprint = blankToNull(fingerprint);
        if (normalizedFingerprint != null) {
            Boolean exists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM quality_findings f JOIN quality_validation_runs r ON r.id = f.run_id WHERE r.project_id = ? AND f.fingerprint = ? AND f.rule_key = ?)", Boolean.class, projectId, normalizedFingerprint, ruleKey);
            if (!Boolean.TRUE.equals(exists)) throw invalid("Finding does not belong to this project and rule");
        }
        if (expiresAt != null && !expiresAt.isAfter(Instant.now())) throw invalid("Waiver expiry must be in the future");
        Boolean duplicatePending = normalizedFingerprint != null
            ? jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM quality_waivers WHERE project_id = ? AND rule_key = ? AND finding_fingerprint = ? AND status = 'PENDING')",
                Boolean.class, projectId, ruleKey, normalizedFingerprint
            )
            : jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM quality_waivers WHERE project_id = ? AND rule_key = ? AND finding_fingerprint IS NULL AND status = 'PENDING')",
                Boolean.class, projectId, ruleKey
            );
        if (Boolean.TRUE.equals(duplicatePending)) {
            throw new AccessDeniedException(409, "A pending waiver already exists for this quality finding");
        }
        String id = "urn:quality-waiver:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO quality_waivers (id, project_id, rule_key, finding_fingerprint, reason, evidence_uri, expires_at, status, requested_by, requested_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)",
            id, projectId, ruleKey, normalizedFingerprint, required(reason, "Waiver reason"), blankToNull(evidenceUri), expiresAt == null ? null : offset(expiresAt), actor.id(), offset(now));
        audit.record(projectId, "quality.waiver.requested", actor.id(), id, projects.get(projectId).revision(), "Requested waiver for " + ruleKey + ": " + required(reason, "Waiver reason"));
        return waiver(id);
    }

    @Transactional
    public QualityWaiver decideWaiver(String waiverId, String decision, String reason, Actor actor) {
        QualityWaiver current = waiver(waiverId);
        access.requireRole(current.projectId(), actor, io.ontogate.ontology.security.ProjectRole.REVIEWER);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", String.class, current.projectId());
        access.requireRole(current.projectId(), actor, io.ontogate.ontology.security.ProjectRole.REVIEWER);
        current = waiver(waiverId);
        if (!"PENDING".equals(current.status())) throw new AccessDeniedException(409, "Waiver has already been decided");
        if (current.requestedBy().equals(actor.id())) throw new AccessDeniedException(422, "Waiver requester cannot decide their own request");
        String status = switch (text(decision).toUpperCase(Locale.ROOT)) {
            case "APPROVE", "APPROVED" -> "APPROVED";
            case "REJECT", "REJECTED" -> "REJECTED";
            default -> throw invalid("Waiver decision must be approve or reject");
        };
        if ("APPROVED".equals(status)) {
            validateStandardTierWaiverPolicy(current.projectId(), current.ruleKey(), current.findingFingerprint(), current.expiresAt());
        }
        if ("REJECTED".equals(status) && text(reason).isBlank()) throw invalid("Rejection reason is required");
        Instant now = Instant.now();
        int updated = jdbc.update("UPDATE quality_waivers SET status = ?, decided_by = ?, decision_reason = ?, decided_at = ? WHERE id = ? AND status = 'PENDING'",
            status, actor.id(), blankToNull(reason), offset(now), waiverId);
        if (updated != 1) throw new AccessDeniedException(409, "Waiver decision conflict");
        audit.record(current.projectId(), "APPROVED".equals(status) ? "quality.waiver.approved" : "quality.waiver.rejected", actor.id(), waiverId, projects.get(current.projectId()).revision(), text(reason).isBlank() ? status : text(reason));
        return waiver(waiverId);
    }

    private void validateStandardTierWaiverPolicy(String projectId, String ruleKey, String findingFingerprint, Instant expiresAt) {
        if (!"STANDARD".equalsIgnoreCase(projects.governanceTier(projectId))) return;
        if ("OWL.CONSISTENCY".equals(ruleKey) || "OWL.UNSATISFIABLE_CLASS".equals(ruleKey)) {
            throw invalid("Core semantic rule " + ruleKey + " cannot be waived in STANDARD governance tier");
        }
        if ("SHACL.CONFORMANCE".equals(ruleKey)) {
            if (findingFingerprint == null || findingFingerprint.isBlank()) {
                throw invalid("SHACL.CONFORMANCE waivers in STANDARD governance tier must specify a findingFingerprint");
            }
            if (expiresAt == null) {
                throw invalid("SHACL.CONFORMANCE waivers in STANDARD governance tier must specify an expiresAt timestamp");
            }
        }
    }

    public List<QualityWaiver> waivers(String projectId, Actor actor) {
        access.requireMember(projectId, actor);
        return jdbc.query("SELECT * FROM quality_waivers WHERE project_id = ? ORDER BY requested_at DESC, id DESC", this::mapWaiver, projectId);
    }

    public QualityRepairPreflight preflightRepairs(String projectId, List<String> findingIds, Actor actor) {
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
        return repairPreflight(projectId, findingIds);
    }

    public QualityRepairResult applyRepairs(String projectId, String expectedRevision, List<String> findingIds, Actor actor) {
        access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
        // Run heavy ELK/SHACL repair preflight outside any DB write transaction
        QualityRepairPreflight preflight = repairPreflight(projectId, findingIds);
        if (!preflight.baseRevision().equals(expectedRevision)) throw new AccessDeniedException(409, "Quality repair base revision is stale");
        if (!preflight.applicable()) throw invalid("Quality repair preflight has blockers: " + String.join("; ", preflight.blockers()));
        String changeSetId = "urn:changeset:quality-repair:" + UUID.randomUUID();
        var source = JsonNodeFactory.instance.objectNode();
        source.put("kind", "quality-repair");
        source.put("qualityFindingCount", preflight.findingIds().size());
        ProjectState updated = inTx(() -> {
            ProjectState locked = projects.lockAndGet(projectId);
            access.requireRole(projectId, actor, io.ontogate.ontology.security.ProjectRole.MODELER);
            if (!locked.revision().equals(expectedRevision)) {
                throw new AccessDeniedException(409, "Quality repair base revision is stale");
            }
            var applied = changeSets.apply(projectId, new ChangeSetRequest("0.1", changeSetId, projectId, expectedRevision, source, Instant.now(),
                "Apply " + preflight.findingIds().size() + " governed quality repair(s)", preflight.operations()), actor.id(), true);
            audit.record(projectId, "quality.repair.applied", actor.id(), changeSetId, applied.revision(), "Applied repairs for findings " + String.join(",", preflight.findingIds()));
            return applied;
        });
        QualityRun next = execute(projectId, updated, actor.id(), null);
        return new QualityRepairResult(changeSetId, expectedRevision, updated.revision(), preflight.findingIds(), next);
    }

    private QualityRun execute(String projectId, ProjectState state, String actorId, Actor verifyRunActor) {
        QualityPolicy policy = ensurePolicyInShortTx(projectId, actorId);
        Map<String, RuleSetting> settings = policy.rules().stream().collect(Collectors.toMap(RuleSetting::ruleKey, item -> item));
        // Run ELK/SHACL and bi-temporal evaluation outside any DB transaction/lock
        List<FindingDraft> drafts = evaluate(state, settings);
        return inTx(() -> {
            if (verifyRunActor != null) {
                jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", String.class, projectId);
                access.requireRole(projectId, verifyRunActor, io.ontogate.ontology.security.ProjectRole.MODELER, io.ontogate.ontology.security.ProjectRole.REVIEWER);
            }
            Map<String, QualityWaiver> waivers = activeWaivers(projectId);
            String runId = "urn:quality-run:" + UUID.randomUUID();
            Instant now = Instant.now();
            List<FindingDraft> effective = drafts.stream().map(item -> waived(item, waivers) ? item.withStatus("WAIVED") : item).toList();
            int blockers = count(effective, "BLOCKER", "OPEN");
            int warnings = count(effective, "WARNING", "OPEN");
            int infos = count(effective, "INFO", "OPEN") + (int) effective.stream().filter(item -> "WITHIN_THRESHOLD".equals(item.status())).count();
            int waived = (int) effective.stream().filter(item -> "WAIVED".equals(item.status())).count();
            String findingsHash = fingerprint(effective.stream().sorted(Comparator.comparing(FindingDraft::fingerprint)).map(item -> item.fingerprint() + "|" + item.status()).collect(Collectors.joining("\n")));
            String status = blockers == 0 ? "PASSED" : "FAILED";
            jdbc.update("INSERT INTO quality_validation_runs (id, project_id, revision, policy_id, policy_version, status, blocker_count, warning_count, info_count, waived_count, findings_sha256, executed_by, executed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                runId, projectId, state.revision(), policy.id(), policy.version(), status, blockers, warnings, infos, waived, findingsHash, actorId, offset(now));
            for (FindingDraft item : effective) jdbc.update("INSERT INTO quality_findings (id, run_id, fingerprint, rule_key, layer, severity, status, message, explanation, focus_node, result_path, source_shape, repair_kind, repair_payload_json, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "urn:quality-finding:" + UUID.randomUUID(), runId, item.fingerprint(), item.ruleKey(), item.layer(), item.severity(), item.status(), item.message(), item.explanation(), item.focusNode(), item.resultPath(), item.sourceShape(), item.repairKind(), item.repairPayloadJson(), offset(now));
            audit.record(projectId, "quality.run.completed", actorId, runId, state.revision(), "Quality policy v" + policy.version() + " completed with status " + status + ", blockers=" + blockers + ", warnings=" + warnings + ", waived=" + waived);
            return withFindingsAndComparison(findRun(runId));
        });
    }

    private QualityPolicy ensurePolicyInShortTx(String projectId, String actorId) {
        List<QualityPolicy> existing = jdbc.query("SELECT * FROM quality_policies WHERE project_id = ? AND active = TRUE ORDER BY version DESC LIMIT 1", this::mapPolicy, projectId);
        if (!existing.isEmpty()) return withRules(existing.get(0));
        return inTx(() -> ensurePolicy(projectId, actorId));
    }

    private QualityRepairPreflight repairPreflight(String projectId, List<String> findingIds) {
        if (findingIds == null || findingIds.isEmpty()) throw invalid("At least one quality finding is required");
        LinkedHashSet<String> unique = new LinkedHashSet<>(findingIds);
        if (unique.size() > 100) throw invalid("At most 100 findings can be repaired atomically");
        List<RepairFinding> findings = new ArrayList<>();
        for (String id : unique) {
            findings.add(jdbc.query(
                "SELECT f.id, f.repair_kind, f.repair_payload_json, f.status, r.project_id, r.revision " +
                "FROM quality_findings f JOIN quality_validation_runs r ON r.id = f.run_id " +
                "WHERE f.id = ? AND r.project_id = ?",
                this::mapRepairFinding, id, projectId
            ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Resource not found")));
        }
        ProjectState current = projects.get(projectId);
        List<String> blockers = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (findings.stream().anyMatch(item -> !current.revision().equals(item.revision()))) blockers.add("One or more findings belong to an older revision; run the quality policy again before repairing");
        List<JsonNode> operations = new ArrayList<>();
        for (RepairFinding finding : findings) {
            if (!"OPEN".equals(finding.status())) { warnings.add("Finding " + finding.id() + " is " + finding.status() + " and was skipped"); continue; }
            if (!"SET_LABEL".equals(finding.repairKind())) { warnings.add("Finding " + finding.id() + " has no safe automatic repair"); continue; }
            try {
                JsonNode payload = json.readTree(finding.repairPayloadJson());
                var operation = JsonNodeFactory.instance.objectNode();
                operation.put("op", "setAnnotation");
                operation.put("iri", payload.path("iri").asText());
                operation.put("predicate", RDFS.label.getURI());
                operation.put("value", payload.path("label").asText());
                operation.put("language", payload.path("language").asText(current.defaultLanguage()));
                operations.add(operation);
            } catch (Exception error) {
                blockers.add("Repair payload is invalid for finding " + finding.id());
            }
        }
        if (operations.isEmpty()) blockers.add("No selected finding has a safe automatic repair");
        String candidateRevision = current.revision();
        if (blockers.isEmpty()) {
            try {
                ProjectState candidate = changeSets.simulate(projectId, current.revision(), operations);
                candidateRevision = candidate.revision();
                var before = validation.validate(current);
                var after = validation.validate(candidate);
                if (before.owlConsistent() && !after.owlConsistent()) blockers.add("Repair would introduce an OWL consistency failure");
                if (before.owlCoherent() && !after.owlCoherent()) blockers.add("Repair would introduce an unsatisfiable OWL class");
                if (after.shaclViolationCount() > before.shaclViolationCount()) blockers.add("Repair would introduce " + (after.shaclViolationCount() - before.shaclViolationCount()) + " SHACL violation(s)");
            } catch (RuntimeException error) {
                blockers.add("Repair simulation failed: " + text(error.getMessage()));
            }
        }
        return new QualityRepairPreflight(projectId, current.revision(), candidateRevision, List.copyOf(unique), operations, blockers.isEmpty(), blockers, warnings);
    }

    private List<FindingDraft> evaluate(ProjectState state, Map<String, RuleSetting> settings) {
        List<FindingDraft> drafts = new ArrayList<>();
        Model effectiveOntology = ProjectService.copy(state.ontology());
        MaterializationService matSvc = materializations == null ? null : materializations.getIfAvailable();
        if (matSvc != null) {
            Model matAbox = matSvc.activeModelForRevision(state.id(), state.revision());
            if (!matAbox.isEmpty()) {
                effectiveOntology.add(matAbox);
            }
        }
        ProjectState effectiveState = new ProjectState(
            state.id(), state.name(), state.baseIri(), state.defaultLanguage(),
            effectiveOntology, state.shapes(), state.revision(), state.createdAt()
        );
        var standard = validation.validate(effectiveState);
        if (enabled(settings, "OWL.CONSISTENCY") && !standard.owlConsistent()) {
            String detail = standard.owlDiagnostics().isEmpty()
                ? "Logical inconsistency invalidates deductive reasoning over the ontology."
                : String.join("; ", standard.owlDiagnostics());
            drafts.add(draft(settings, "OWL.CONSISTENCY", "Ontology is logically inconsistent in OWL 2 EL", detail, null, null, null, null, "{}"));
        }
        if (enabled(settings, "OWL.CONSISTENCY")) {
            for (String violation : OntologyImportService.findPropertyCharacteristicViolations(effectiveOntology)) {
                drafts.add(draft(
                    settings, "OWL.CONSISTENCY",
                    "OWL property characteristic violation: " + violation,
                    "Assertions or property axioms violate OWL 2 DL property characteristic constraints (Functional, InverseFunctional, Irreflexive, Asymmetric, owl:inverseOf, or §11.1 non-simple property restriction).",
                    null, null, null, null, "{}"
                ));
            }
            checkActiveBiTemporalFunctionalOverlaps(state.id(), state.revision(), effectiveOntology, settings, drafts);
        }
        if (enabled(settings, "OWL.UNSATISFIABLE_CLASS")) for (String diagnostic : standard.owlDiagnostics()) {
            String prefix = "Unsatisfiable class: ";
            if (diagnostic.startsWith(prefix)) drafts.add(draft(settings, "OWL.UNSATISFIABLE_CLASS", "Unsatisfiable OWL class", "This class cannot have any valid instances; review subclass and disjointness axioms.", diagnostic.substring(prefix.length()), null, null, null, "{}"));
        }
        if (enabled(settings, "SHACL.CONFORMANCE")) for (var issue : standard.issues()) {
            if (ValidationService.isShaclViolation(issue)) {
                drafts.add(draft(settings, "SHACL.CONFORMANCE", issue.message(), "SHACL reported a constraint violation on the indicated focus node and property path.", issue.focusNode(), issue.resultPath(), issue.sourceShape(), null, "{}"));
            }
        }
        Model model = effectiveOntology;
        List<Resource> entities = typedEntities(model);
        if (enabled(settings, "NAMING.LABEL_REQUIRED")) for (Resource entity : entities) if (!model.contains(entity, RDFS.label)) {
            String suggested = localName(entity.getURI());
            drafts.add(draft(settings, "NAMING.LABEL_REQUIRED", "Entity missing rdfs:label", "Adding an rdfs:label improves searchability, review clarity, and interoperability.", entity.getURI(), RDFS.label.getURI(), null, "SET_LABEL", json(Map.of("iri", entity.getURI(), "label", suggested, "language", state.defaultLanguage()))));
        }
        if (enabled(settings, "STRUCTURE.PROPERTY_DOMAIN_RANGE")) for (Resource property : properties(model)) {
            boolean domain = model.contains(property, RDFS.domain);
            boolean range = model.contains(property, RDFS.range);
            if (!domain || !range) drafts.add(draft(settings, "STRUCTURE.PROPERTY_DOMAIN_RANGE", "Property missing " + (!domain && !range ? "domain and range" : !domain ? "rdfs:domain" : "rdfs:range"), "Missing domain/range axioms weaken semantic mapping checks and structural analytics.", property.getURI(), !domain ? RDFS.domain.getURI() : RDFS.range.getURI(), null, null, "{}"));
        }
        if (enabled(settings, "STRUCTURE.ISOLATED_CLASS")) for (Resource type : classes(model)) {
            if (OWL2.Thing.getURI().equals(type.getURI())) continue;
            boolean parent = model.contains(type, RDFS.subClassOf, (RDFNode) null);
            boolean child = model.contains(null, RDFS.subClassOf, type);
            if (!parent && !child) drafts.add(draft(settings, "STRUCTURE.ISOLATED_CLASS", "Class not attached to inheritance hierarchy", "This class has neither a superclass nor a subclass; confirm whether it should remain a standalone top-level concept.", type.getURI(), RDFS.subClassOf.getURI(), null, null, "{}"));
        }
        if (enabled(settings, "CAPABILITY.CQ_BINDING")) {
            List<Map<String, Object>> missing = jdbc.queryForList("SELECT q.id, q.question FROM capability_questions q JOIN solutions s ON s.id = q.solution_id WHERE s.ontology_project_id = ? AND NOT EXISTS (SELECT 1 FROM capability_question_entity_bindings b WHERE b.project_id = s.ontology_project_id AND b.question_id = q.id)", state.id());
            for (Map<String, Object> row : missing) drafts.add(draft(settings, "CAPABILITY.CQ_BINDING", "Competency question not yet bound to an ontology entity", "Competency question \"" + row.get("question") + "\" has no bound semantic entity proving coverage.", String.valueOf(row.get("id")), null, null, null, "{}"));
        }
        Map<String, FindingDraft> uniqueDrafts = new LinkedHashMap<>();
        for (FindingDraft d : drafts) {
            uniqueDrafts.putIfAbsent(d.fingerprint(), d);
        }
        return applyThresholds(new ArrayList<>(uniqueDrafts.values()), settings);
    }

    private void checkActiveBiTemporalFunctionalOverlaps(
        String projectId, String revision, Model ontology, Map<String, RuleSetting> settings, List<FindingDraft> drafts
    ) {
        ABoxTimelineService tl = timeline == null ? null : timeline.getIfAvailable();
        if (tl == null) return;
        Instant snapshotAsOf = null;
        if (revision != null && !revision.isBlank()) {
            List<String> heads = jdbc.query(
                "SELECT current_revision FROM projects WHERE id = ?",
                (rs, n) -> rs.getString(1),
                projectId
            );
            String headRevision = heads.isEmpty() ? null : heads.get(0);
            if (headRevision != null && !revision.equals(headRevision)) {
                snapshotAsOf = tl.latestRecordedAtForRevision(projectId, revision);
            }
        }
        for (CharacteristicOverlap v : findActiveBiTemporalCharacteristicOverlaps(jdbc, projectId, ontology, snapshotAsOf)) {
            drafts.add(draft(
                settings, "OWL.CONSISTENCY",
                v.message(),
                v.explanation(),
                v.focusNode(), v.predicate(), null, null, "{}"
            ));
        }
    }

    public record CharacteristicOverlap(String message, String explanation, String focusNode, String predicate) {}

    public static List<CharacteristicOverlap> findActiveBiTemporalCharacteristicOverlaps(
        JdbcTemplate jdbc, String projectId, Model ontology
    ) {
        return findActiveBiTemporalCharacteristicOverlaps(jdbc, projectId, ontology, null);
    }

    public static List<CharacteristicOverlap> findActiveBiTemporalCharacteristicOverlaps(
        JdbcTemplate jdbc, String projectId, Model ontology, Instant snapshotAsOf
    ) {
        if (jdbc == null || projectId == null || ontology == null) return List.of();
        return ABoxTimelineService.verifyModelCharacteristicOverlaps(
            jdbc, projectId, ontology, snapshotAsOf, Map.of(), List.of(), List.of(), List.of()
        ).stream()
            .map(co -> new CharacteristicOverlap(
                co.message(),
                "Bi-temporal active timeline assertions violate OWL property characteristics (" + co.kind()
                    + ") on <" + co.predicate() + ">: " + co.existingValue() + " vs " + co.incomingValue() + ".",
                co.subject(),
                co.predicate()
            ))
            .toList();
    }

    private List<FindingDraft> applyThresholds(List<FindingDraft> drafts, Map<String, RuleSetting> settings) {
        Map<String, Long> counts = drafts.stream().collect(Collectors.groupingBy(FindingDraft::ruleKey, Collectors.counting()));
        return drafts.stream().map(item -> counts.getOrDefault(item.ruleKey(), 0L) <= settings.get(item.ruleKey()).threshold() ? item.withStatus("WITHIN_THRESHOLD") : item).toList();
    }

    private FindingDraft draft(Map<String, RuleSetting> settings, String ruleKey, String message, String explanation,
                               String focusNode, String resultPath, String sourceShape, String repairKind, String repairPayloadJson) {
        RuleDefinition definition = DEFINITIONS.get(ruleKey);
        RuleSetting setting = settings.get(ruleKey);
        String findingFingerprint = fingerprint(ruleKey + "|" + text(focusNode) + "|" + text(resultPath) + "|" + text(sourceShape) + "|" + message);
        return new FindingDraft(findingFingerprint, ruleKey, definition.layer(), setting.severity(), "OPEN", message, explanation,
            blankToNull(focusNode), blankToNull(resultPath), blankToNull(sourceShape), repairKind, repairPayloadJson == null ? "{}" : repairPayloadJson);
    }

    private QualityPolicy ensurePolicy(String projectId, String actorId) {
        List<QualityPolicy> existing = jdbc.query("SELECT * FROM quality_policies WHERE project_id = ? AND active = TRUE ORDER BY version DESC LIMIT 1", this::mapPolicy, projectId);
        if (!existing.isEmpty()) return withRules(existing.get(0));
        projects.get(projectId);
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", projectId);
        existing = jdbc.query("SELECT * FROM quality_policies WHERE project_id = ? AND active = TRUE ORDER BY version DESC LIMIT 1", this::mapPolicy, projectId);
        if (!existing.isEmpty()) return withRules(existing.get(0));
        String id = "urn:quality-policy:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO quality_policies (id, project_id, name, description, version, active, created_by, created_at, updated_by, updated_at) VALUES (?, ?, 'Standard Quality Policy', 'Default project policy covering W3C semantic standards, structural rules, and competency question coverage', 1, TRUE, ?, ?, ?, ?)", id, projectId, actorId, offset(now), actorId, offset(now));
        for (RuleDefinition definition : CATALOG) insertSetting(id, definition.key(), true, definition.defaultSeverity(), definition.defaultThreshold(), "{}", actorId, now);
        audit.record(projectId, "quality.policy.created", actorId, id, projects.get(projectId).revision(), "Created default quality policy version 1");
        return findPolicy(id);
    }

    private void insertSetting(String policyId, String ruleKey, boolean enabled, String severity, int threshold, String scopeJson, String actorId, Instant now) {
        jdbc.update("INSERT INTO quality_rule_settings (policy_id, rule_key, enabled, severity, threshold_value, scope_json, updated_by, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            policyId, ruleKey, enabled, severity, threshold, scopeJson, actorId, offset(now));
    }

    private QualityPolicy findPolicy(String id) {
        return jdbc.query("SELECT * FROM quality_policies WHERE id = ?", this::mapPolicy, id).stream().findFirst().map(this::withRules).orElseThrow(() -> new AccessDeniedException(404, "Quality policy not found"));
    }

    private QualityPolicy withRules(QualityPolicy policy) {
        List<RuleSetting> settings = jdbc.query("SELECT * FROM quality_rule_settings WHERE policy_id = ? ORDER BY rule_key", this::mapSetting, policy.id());
        return new QualityPolicy(policy.id(), policy.projectId(), policy.name(), policy.description(), policy.version(), policy.active(), settings, policy.createdBy(), policy.createdAt(), policy.updatedBy(), policy.updatedAt());
    }

    private QualityPolicy mapPolicy(ResultSet result, int row) throws SQLException {
        return new QualityPolicy(result.getString("id"), result.getString("project_id"), result.getString("name"), result.getString("description"), result.getInt("version"), result.getBoolean("active"), List.of(), result.getString("created_by"), instant(result, "created_at"), result.getString("updated_by"), instant(result, "updated_at"));
    }

    private RuleSetting mapSetting(ResultSet result, int row) throws SQLException {
        return new RuleSetting(result.getString("rule_key"), result.getBoolean("enabled"), result.getString("severity"), result.getInt("threshold_value"), result.getString("scope_json"), result.getString("updated_by"), instant(result, "updated_at"));
    }

    private QualityRun findRun(String id) {
        return jdbc.query(runSelect() + " WHERE id = ?", this::mapRun, id).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Quality run not found"));
    }

    private QualityRun withFindingsAndComparison(QualityRun run) {
        List<QualityFinding> findings = jdbc.query("SELECT * FROM quality_findings WHERE run_id = ? ORDER BY CASE severity WHEN 'BLOCKER' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END, rule_key, focus_node, id", this::mapFinding, run.id());
        Set<String> current = findings.stream().map(QualityFinding::fingerprint).collect(Collectors.toSet());
        Set<String> previous = jdbc.query("SELECT fingerprint FROM quality_findings WHERE run_id = (SELECT id FROM quality_validation_runs WHERE project_id = ? AND executed_at < ? ORDER BY executed_at DESC, id DESC LIMIT 1)", (result, row) -> result.getString(1), run.projectId(), offset(run.executedAt())).stream().collect(Collectors.toSet());
        int persistent = (int) current.stream().filter(previous::contains).count();
        int newlyFound = current.size() - persistent;
        int resolved = (int) previous.stream().filter(item -> !current.contains(item)).count();
        return new QualityRun(run.id(), run.projectId(), run.revision(), run.policyId(), run.policyVersion(), run.status(), run.blockerCount(), run.warningCount(), run.infoCount(), run.waivedCount(), newlyFound, resolved, persistent, run.findingsSha256(), findings, run.executedBy(), run.executedAt());
    }

    private QualityRun mapRun(ResultSet result, int row) throws SQLException {
        return new QualityRun(result.getString("id"), result.getString("project_id"), result.getString("revision"), result.getString("policy_id"), result.getInt("policy_version"), result.getString("status"), result.getInt("blocker_count"), result.getInt("warning_count"), result.getInt("info_count"), result.getInt("waived_count"), 0, 0, 0, result.getString("findings_sha256"), List.of(), result.getString("executed_by"), instant(result, "executed_at"));
    }

    private QualityFinding mapFinding(ResultSet result, int row) throws SQLException {
        return new QualityFinding(result.getString("id"), result.getString("run_id"), result.getString("fingerprint"), result.getString("rule_key"), result.getString("layer"), result.getString("severity"), result.getString("status"), result.getString("message"), result.getString("explanation"), result.getString("focus_node"), result.getString("result_path"), result.getString("source_shape"), result.getString("repair_kind"), result.getString("repair_payload_json"), instant(result, "created_at"));
    }

    private Map<String, QualityWaiver> activeWaivers(String projectId) {
        boolean standardTier = "STANDARD".equalsIgnoreCase(projects.governanceTier(projectId));
        Map<String, QualityWaiver> result = new HashMap<>();
        for (QualityWaiver waiver : jdbc.query("SELECT * FROM quality_waivers WHERE project_id = ? AND status = 'APPROVED' AND (expires_at IS NULL OR expires_at > ?)", this::mapWaiver, projectId, offset(Instant.now()))) {
            if (standardTier) {
                if ("OWL.CONSISTENCY".equals(waiver.ruleKey()) || "OWL.UNSATISFIABLE_CLASS".equals(waiver.ruleKey())) {
                    continue;
                }
                if ("SHACL.CONFORMANCE".equals(waiver.ruleKey())
                    && (waiver.findingFingerprint() == null || waiver.findingFingerprint().isBlank() || waiver.expiresAt() == null)) {
                    continue;
                }
            }
            result.put(waiver.ruleKey() + "|" + (waiver.findingFingerprint() == null ? "*" : waiver.findingFingerprint()), waiver);
        }
        return result;
    }

    private boolean waived(FindingDraft finding, Map<String, QualityWaiver> waivers) {
        return waivers.containsKey(finding.ruleKey() + "|" + finding.fingerprint()) || waivers.containsKey(finding.ruleKey() + "|*");
    }

    private QualityWaiver waiver(String id) {
        return jdbc.query("SELECT * FROM quality_waivers WHERE id = ?", this::mapWaiver, id).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Quality waiver not found"));
    }

    private QualityWaiver mapWaiver(ResultSet result, int row) throws SQLException {
        Instant expiresAt = nullableInstant(result, "expires_at");
        String status = result.getString("status");
        if ("APPROVED".equals(status) && expiresAt != null && !expiresAt.isAfter(Instant.now())) status = "EXPIRED";
        return new QualityWaiver(result.getString("id"), result.getString("project_id"), result.getString("rule_key"), result.getString("finding_fingerprint"), result.getString("reason"), result.getString("evidence_uri"), expiresAt, status, result.getString("requested_by"), instant(result, "requested_at"), result.getString("decided_by"), result.getString("decision_reason"), nullableInstant(result, "decided_at"));
    }

    private RepairFinding mapRepairFinding(ResultSet result, int row) throws SQLException {
        return new RepairFinding(result.getString("id"), result.getString("project_id"), result.getString("revision"), result.getString("status"), result.getString("repair_kind"), result.getString("repair_payload_json"));
    }

    private List<Resource> typedEntities(Model model) {
        LinkedHashSet<Resource> resources = new LinkedHashSet<>();
        for (Resource type : List.of(OWL2.Class, OWL2.ObjectProperty, OWL2.DatatypeProperty, OWL2.NamedIndividual)) model.listResourcesWithProperty(RDF.type, type).forEachRemaining(resource -> { if (resource.isURIResource()) resources.add(resource); });
        return resources.stream().sorted(Comparator.comparing(Resource::getURI)).toList();
    }

    private List<Resource> properties(Model model) {
        return typed(model, OWL2.ObjectProperty, OWL2.DatatypeProperty);
    }

    private List<Resource> classes(Model model) {
        return typed(model, OWL2.Class);
    }

    private List<Resource> typed(Model model, Resource... types) {
        LinkedHashSet<Resource> resources = new LinkedHashSet<>();
        for (Resource type : types) model.listResourcesWithProperty(RDF.type, type).forEachRemaining(resource -> { if (resource.isURIResource()) resources.add(resource); });
        return resources.stream().sorted(Comparator.comparing(Resource::getURI)).toList();
    }

    private boolean enabled(Map<String, RuleSetting> settings, String key) {
        return settings.containsKey(key) && settings.get(key).enabled();
    }

    private int count(List<FindingDraft> findings, String severity, String status) {
        return (int) findings.stream().filter(item -> severity.equals(item.severity()) && status.equals(item.status())).count();
    }

    private String scope(String value) {
        String normalized = text(value).isBlank() ? "{}" : text(value);
        try {
            if (!json.readTree(normalized).isObject()) throw invalid("Rule scope must be a JSON object");
            return normalized;
        } catch (AccessDeniedException error) {
            throw error;
        } catch (Exception error) {
            throw invalid("Rule scope must be valid JSON");
        }
    }

    private String json(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalStateException("Unable to serialize quality repair", error); }
    }

    private static String severity(String value) {
        String normalized = text(value).toUpperCase(Locale.ROOT);
        if (!SEVERITIES.contains(normalized)) throw invalid("Rule severity must be BLOCKER, WARNING or INFO");
        return normalized;
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw invalid(label + " is required");
        return value.trim();
    }

    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static String blankToNull(String value) { return text(value).isBlank() ? null : text(value); }
    private static String localName(String iri) {
        int split = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
        String value = split >= 0 ? iri.substring(split + 1) : iri;
        return value.isBlank() ? "Unnamed Entity" : value.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
    }
    private static AccessDeniedException invalid(String detail) { return new AccessDeniedException(422, detail); }
    private static java.time.OffsetDateTime offset(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet result, String column) throws SQLException { return result.getObject(column, java.time.OffsetDateTime.class).toInstant(); }
    private static Instant nullableInstant(ResultSet result, String column) throws SQLException { var value = result.getObject(column, java.time.OffsetDateTime.class); return value == null ? null : value.toInstant(); }
    private static String runSelect() { return "SELECT * FROM quality_validation_runs"; }
    private static String fingerprint(String value) {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception error) { throw new IllegalStateException("SHA-256 is unavailable", error); }
    }

    private record FindingDraft(String fingerprint, String ruleKey, String layer, String severity, String status, String message,
                                String explanation, String focusNode, String resultPath, String sourceShape, String repairKind,
                                String repairPayloadJson) {
        FindingDraft withStatus(String next) { return new FindingDraft(fingerprint, ruleKey, layer, severity, next, message, explanation, focusNode, resultPath, sourceShape, repairKind, repairPayloadJson); }
    }
    private record RepairFinding(String id, String projectId, String revision, String status, String repairKind, String repairPayloadJson) {}
}
