// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static io.ontogate.ontology.materialization.MaterializationModels.InstancePreview;
import static io.ontogate.ontology.materialization.MaterializationModels.MaterializationIssue;
import static io.ontogate.ontology.materialization.MaterializationModels.MaterializationPlan;
import static io.ontogate.ontology.materialization.MaterializationModels.MaterializedInstance;
import static io.ontogate.ontology.materialization.MaterializationModels.ProductionExecutionProfile;
import static io.ontogate.ontology.materialization.MaterializationModels.StatementValue;
import static io.ontogate.ontology.solution.SolutionModels.DiscoveredOperation;
import static io.ontogate.ontology.solution.SolutionModels.ResourceDiscovery;
import static io.ontogate.ontology.solution.SolutionModels.SemanticMapping;
import static io.ontogate.ontology.solution.SolutionModels.SolutionResource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import io.ontogate.ontology.connector.ConnectorHttpClient;
import io.ontogate.ontology.connector.NetworkAddressGuard;
import io.ontogate.ontology.datasource.DataSourceModels.ConnectionProfile;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.project.IriSyntax;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.solution.ConnectorModels.SourceReadResult;
import io.ontogate.ontology.solution.ConnectorSecretResolver;
import io.ontogate.ontology.solution.DatabaseConnectorService;
import io.ontogate.ontology.solution.ResourceDiscoveryService;
import io.ontogate.ontology.solution.SqlMaskingFirewall;

final class MaterializationSourceReader {
    private static final Logger LOG = LoggerFactory.getLogger(MaterializationSourceReader.class);
    static final String PROV = "http://www.w3.org/ns/prov#";
    static final String TOMBSTONED_AT_IRI = "https://w3id.org/ontogate-workbench/ns/bitemporal#tombstonedAt";
    static final String SHA_PREFIX = "sha256:";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DatabaseConnectorService databaseConnectors;
    private final DataSourceService dataSources;
    private final ConnectorSecretResolver secretResolver;
    private final ConnectorHttpClient connectorHttp;
    private final boolean allowPrivateNetwork;
    private final int maximumResponseBytes;

    MaterializationSourceReader(
        JdbcTemplate jdbc,
        ObjectMapper json,
        DatabaseConnectorService databaseConnectors,
        DataSourceService dataSources,
        ConnectorSecretResolver secretResolver,
        ConnectorHttpClient connectorHttp,
        boolean allowPrivateNetwork,
        int maximumResponseBytes
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.databaseConnectors = databaseConnectors;
        this.dataSources = dataSources;
        this.secretResolver = secretResolver;
        this.connectorHttp = connectorHttp;
        this.allowPrivateNetwork = allowPrivateNetwork;
        this.maximumResponseBytes = maximumResponseBytes;
    }

    record SourceRows(List<Map<String, Object>> rows, boolean truncated, long durationMs, int pageCount, String watermarkAfter) {}

    record StoredStatement(String subjectIri, String predicateIri, String objectValue, String objectKind, String datatypeIri, String language) {
        StatementValue value() {
            return new StatementValue(predicateIri, objectValue, objectKind, datatypeIri, language);
        }
    }

    record PreparedRecord(
        String sourceRecordHash,
        String iri,
        Model validationModel,
        List<StoredStatement> statements,
        InstancePreview preview,
        String watermark
    ) {}

    record StatementRow(
        String predicateIri, String objectValue, String objectKind, String datatypeIri, String language, String sourceRecordHash,
        String planId, String runId, String discoveryId, String ontologyRevision, String mappingRevision, Instant materializedAt
    ) {}

    record ActiveRevisionStatements(Model otherPlans, Map<String, Model> currentPlanBySubject) {}

    static final class RecordRejected extends RuntimeException {
        private final String selector;

        RecordRejected(String selector, String message) {
            super(message);
            this.selector = selector;
        }

        String selector() {
            return selector;
        }
    }

    SourceRows readSource(
        SolutionResource resource,
        ResourceDiscovery discovery,
        DiscoveredOperation operation,
        MaterializationPlan plan,
        ProductionExecutionProfile profile,
        Actor actor
    ) {
        int pageSize = Math.max(1, Math.min(profile.pageSize(), 500));
        int maximumPages = Math.max(1, profile.maxPages());
        long started = System.nanoTime();
        long deadline = System.nanoTime() + Duration.ofSeconds(Math.max(5, profile.executionTimeoutSeconds())).toNanos();
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean truncated = false;
        int pageCount = 0;
        if (resource.dataSourceId() != null && !resource.dataSourceId().isBlank()) {
            List<String> statuses = jdbc.query(
                "SELECT status FROM data_sources WHERE id = ?",
                (rs, row) -> rs.getString(1),
                resource.dataSourceId()
            );
            if (!statuses.isEmpty() && !"ACTIVE".equalsIgnoreCase(statuses.getFirst())) {
                throw new AccessDeniedException(409, "Bound data source is archived and cannot execute materialization");
            }
        }
        if ("MOCK".equals(resource.connectionMode())) {
            try {
                String payload = required(resource.mockPayload(), "Mock payload");
                require(payload.getBytes(StandardCharsets.UTF_8).length <= maximumResponseBytes, "Mock payload exceeds the configured size limit");
                JsonNode root = json.readTree(payload);
                JsonNode rowsNode = root.isArray() ? root : firstArray(root);
                if (rowsNode != null && rowsNode.isArray()) {
                    for (JsonNode item : rowsNode) {
                        if (rows.size() >= pageSize) { truncated = true; break; }
                        require(item.isObject(), "Mock JSON rows must be JSON objects");
                        rows.add(json.convertValue(item, new TypeReference<Map<String, Object>>() {}));
                    }
                } else if (root.isObject()) {
                    rows.add(json.convertValue(root, new TypeReference<Map<String, Object>>() {}));
                } else {
                    throw new AccessDeniedException(422, "Mock payload must be a JSON object or array");
                }
                return new SourceRows(List.copyOf(rows), truncated, elapsed(started), 1, watermark(rows, profile.watermarkSelector()));
            } catch (AccessDeniedException error) {
                throw error;
            } catch (Exception error) {
                throw new AccessDeniedException(422, "Unable to parse mock JSON payload: " + safe(error));
            }
        }
        if ("DATABASE".equals(resource.resourceType())) {
            List<String> identities = plan.identitySelectors().stream().map(MaterializationSourceReader::localSelectorName).toList();
            String effectiveWatermarkSelector = !text(profile.watermarkSelector()).isBlank()
                ? profile.watermarkSelector()
                : ("PRIMARY_KEY".equals(profile.cursorStrategy()) && !plan.identitySelectors().isEmpty() ? plan.identitySelectors().getFirst() : null);
            String watermark = "WATERMARK".equals(profile.incrementalMode()) ? localSelectorName(effectiveWatermarkSelector) : null;
            Map<String, String> viewerMasks = activeViewerMasksForDatabaseResource(resource);
            if (!viewerMasks.isEmpty()) {
                for (String idCol : identities) {
                    require(!viewerMasks.containsKey(idCol.toLowerCase(Locale.ROOT)),
                        "Masked column cannot be used as a materialization identity selector");
                }
                if (watermark != null && !watermark.isBlank()) {
                    require(!viewerMasks.containsKey(watermark.toLowerCase(Locale.ROOT)),
                        "Masked column cannot be used as a materialization watermark selector");
                }
                if (!text(profile.watermarkSelector()).isBlank()) {
                    require(!viewerMasks.containsKey(localSelectorName(profile.watermarkSelector()).toLowerCase(Locale.ROOT)),
                        "Masked column cannot be used as a materialization watermark selector");
                }
            }
            int pageOffset = number(profile.checkpoint().get("offset"));
            for (int page = 0; page < maximumPages; page++) {
                require(System.nanoTime() < deadline, "Materialization execution exceeded its configured timeout");
                SourceReadResult result = databaseConnectors.readTablePage(resource.solutionId(), resource, operation.path(), identities, watermark,
                    profile.watermarkBefore(), pageOffset, pageSize, profile.executionTimeoutSeconds(), actor);
                pageCount++;
                rows.addAll(result.rows());
                if (!result.truncated()) { truncated = false; break; }
                pageOffset += result.rows().size();
                truncated = page + 1 >= maximumPages;
                throttle(profile.rateLimitPerMinute(), started, pageCount);
            }
            if (!viewerMasks.isEmpty() && !rows.isEmpty()) {
                List<Map<String, Object>> maskedRows = new ArrayList<>(rows.size());
                for (Map<String, Object> row : rows) {
                    Map<String, Object> maskedRow = new LinkedHashMap<>(row.size());
                    for (Map.Entry<String, Object> entry : row.entrySet()) {
                        String key = entry.getKey();
                        String strategy = key == null ? null : viewerMasks.get(key.toLowerCase(Locale.ROOT));
                        maskedRow.put(key, strategy == null ? entry.getValue() : SqlMaskingFirewall.mask(entry.getValue(), strategy));
                    }
                    maskedRows.add(maskedRow);
                }
                rows = maskedRows;
            }
            return new SourceRows(List.copyOf(rows), truncated, elapsed(started), pageCount, watermark(rows, effectiveWatermarkSelector));
        }
        try {
            URI document = URI.create(required(resource.endpoint(), "API resource endpoint").trim());
            validateRemote(document);
            ResourceDiscoveryService.requireSafeRelativeOperationPath(operation.path());
            ConnectionProfile connectionProfile = dataSources.internalExecutionProfile(resource.dataSourceId(), actor);
            if ("WATERMARK".equals(profile.incrementalMode())) {
                require(!text(profile.watermarkParameter()).isBlank(),
                    "API incremental execution requires a watermark query parameter");
            }
            int initialOffset = number(profile.checkpoint().get("offset"));
            for (int page = 0; page < maximumPages; page++) {
                require(System.nanoTime() < deadline, "Materialization execution exceeded its configured timeout");
                URI target = document.resolve(operation.path());
                requireSameOrigin(document, target);
                Map<String, String> parameters = new LinkedHashMap<>();
                if ("OFFSET".equals(profile.paginationMode())) {
                    parameters.put(profile.pageParameter(), String.valueOf(initialOffset + page * pageSize));
                    parameters.put(profile.pageSizeParameter(), String.valueOf(pageSize));
                }
                if ("WATERMARK".equals(profile.incrementalMode()) && !text(profile.watermarkBefore()).isBlank()) {
                    parameters.put(profile.watermarkParameter(), profile.watermarkBefore());
                }
                target = withQuery(target, parameters);
                requireSameOrigin(document, target);
                validateRemote(target);
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Accept", "application/json");
                authenticate(headers, connectionProfile, actor);
                int timeoutSeconds = Math.max(1, Math.min(profile.executionTimeoutSeconds(), connectionProfile.connectTimeoutSeconds()));
                var response = connectorHttp.get(target.toString(), timeoutSeconds, headers, maximumResponseBytes);
                require(response.statusCode() >= 200 && response.statusCode() < 300, "API source returned HTTP " + response.statusCode());
                byte[] responseBody = response.body();
                JsonNode root = json.readTree(responseBody);
                JsonNode rowsNode = root.isArray() ? root : firstArray(root);
                int count = 0;
                if (rowsNode != null && rowsNode.isArray()) {
                    for (JsonNode item : rowsNode) {
                        if (count >= pageSize) { truncated = true; break; }
                        count++;
                        require(item.isObject(), "API source rows must be JSON objects");
                        rows.add(json.convertValue(item, new TypeReference<Map<String, Object>>() {}));
                    }
                } else if (root.isObject()) {
                    rows.add(json.convertValue(root, new TypeReference<Map<String, Object>>() {}));
                    count = 1;
                } else {
                    throw new AccessDeniedException(422, "API source must return a JSON object or array");
                }
                pageCount++;
                if (!"OFFSET".equals(profile.paginationMode())) break;
                if (count < pageSize) { truncated = false; break; }
                truncated = page + 1 >= maximumPages;
                throttle(profile.rateLimitPerMinute(), started, pageCount);
            }
            return new SourceRows(List.copyOf(rows), truncated, elapsed(started), pageCount, watermark(rows, profile.watermarkSelector()));
        } catch (AccessDeniedException error) {
            throw error;
        } catch (Exception error) {
            throw new AccessDeniedException(422, "Unable to read API source: " + safe(error));
        }
    }

    Map<String, String> activeViewerMasksForDatabaseResource(SolutionResource resource) {
        if (resource == null || !"DATABASE".equals(resource.resourceType()) || databaseConnectors == null) {
            return Map.of();
        }
        return SqlMaskingFirewall.maskingMap(
            databaseConnectors.activeMaskingRulesForResource(resource.id()),
            Set.of("VIEWER")
        );
    }

    ActiveRevisionStatements loadActiveRevisionStatements(
        String projectId, String ontologyRevision, String planId
    ) {
        Model otherPlans = ModelFactory.createDefaultModel();
        Map<String, Model> currentPlanBySubject = new LinkedHashMap<>();
        if (projectId == null || ontologyRevision == null) {
            return new ActiveRevisionStatements(otherPlans, currentPlanBySubject);
        }
        jdbc.query(
            "SELECT s.plan_id, s.subject_iri, s.predicate_iri, s.object_value, s.object_kind, s.datatype_iri, s.language " +
            "FROM materialized_statements s JOIN materialization_runs r ON r.id = s.run_id " +
            "WHERE s.project_id = ? AND s.active = TRUE AND r.ontology_revision = ? " +
            "AND s.predicate_iri <> ? " +
            "AND NOT EXISTS (SELECT 1 FROM materialized_statements t " +
            "WHERE t.plan_id = s.plan_id AND t.subject_iri = s.subject_iri AND t.active = TRUE AND t.predicate_iri = ?)",
            (RowCallbackHandler) result -> {
                String rowPlan = result.getString("plan_id");
                if (planId.equals(rowPlan)) {
                    String subj = result.getString("subject_iri");
                    Model subjModel = currentPlanBySubject.computeIfAbsent(subj, ignored -> ModelFactory.createDefaultModel());
                    addStoredStatementToModel(subjModel, result);
                } else {
                    addStoredStatementToModel(otherPlans, result);
                }
            },
            projectId, ontologyRevision, TOMBSTONED_AT_IRI, TOMBSTONED_AT_IRI
        );
        return new ActiveRevisionStatements(otherPlans, currentPlanBySubject);
    }

    static void validateMappingDomains(ProjectState project, List<SemanticMapping> mappings, String classIri) {
        Resource recordClass = project.ontology().createResource(classIri);
        Set<Resource> recordClassClosure = superClassClosure(project.ontology(), recordClass);
        for (SemanticMapping mapping : mappings) {
            Resource property = project.ontology().createResource(mapping.targetIri());
            List<Resource> domains = project.ontology().listObjectsOfProperty(property, RDFS.domain).toList().stream()
                .filter(RDFNode::isURIResource).map(RDFNode::asResource).toList();
            require(domains.isEmpty() || domains.stream().anyMatch(recordClassClosure::contains),
                "Mapping target domain is incompatible with the selected record class: " + mapping.targetIri());
        }
    }

    static Set<Resource> superClassClosure(Model ontology, Resource startClass) {
        Set<Resource> closure = new LinkedHashSet<>();
        ArrayDeque<Resource> queue = new ArrayDeque<>();
        closure.add(startClass);
        queue.add(startClass);
        while (!queue.isEmpty()) {
            Resource current = queue.removeFirst();
            ontology.listObjectsOfProperty(current, RDFS.subClassOf).forEachRemaining(node -> {
                if (node.isURIResource() && closure.add(node.asResource())) {
                    queue.add(node.asResource());
                }
            });
        }
        return closure;
    }

    static MaterializedInstance toMaterializedInstance(String iri, List<StatementRow> rows) {
        List<String> classes = rows.stream().filter(item -> RDF.type.getURI().equals(item.predicateIri()) && "IRI".equals(item.objectKind()))
            .map(StatementRow::objectValue).distinct().toList();
        Map<String, List<StatementValue>> properties = new LinkedHashMap<>();
        rows.stream().filter(item -> !RDF.type.getURI().equals(item.predicateIri())).forEach(item ->
            properties.computeIfAbsent(item.predicateIri(), ignored -> new ArrayList<>())
                .add(new StatementValue(item.predicateIri(), item.objectValue(), item.objectKind(), item.datatypeIri(), item.language())));
        StatementRow evidence = rows.getFirst();
        return new MaterializedInstance(iri, classes, properties, evidence.planId(), evidence.runId(), evidence.discoveryId(), evidence.ontologyRevision(),
            evidence.mappingRevision(), evidence.sourceRecordHash(), evidence.materializedAt());
    }

    static Model withMaterializedNamedIndividuals(Model baseOntology, Model materialized) {
        Model combined = ProjectService.copy(baseOntology);
        if (materialized != null && !materialized.isEmpty()) {
            combined.add(materialized);
            materialized.listSubjects().forEachRemaining(subj -> {
                if (subj.isURIResource()) {
                    combined.add(subj, RDF.type, OWL2.NamedIndividual);
                }
            });
        }
        return RdfCanonicalizer.canonicalizeModel(combined);
    }

    static Model buildRetainedActiveMaterialized(
        ActiveRevisionStatements active,
        List<PreparedRecord> surviving,
        Set<String> seenCandidateSubjects,
        boolean fullDeletionActive
    ) {
        Model retained = ModelFactory.createDefaultModel().add(active.otherPlans());
        if (active.currentPlanBySubject().isEmpty()) {
            return retained;
        }
        Set<String> survivingIris = surviving.stream()
            .map(PreparedRecord::iri)
            .collect(Collectors.toSet());
        for (Map.Entry<String, Model> entry : active.currentPlanBySubject().entrySet()) {
            String priorSubject = entry.getKey();
            if (survivingIris.contains(priorSubject)) {
                continue;
            }
            if (!fullDeletionActive || seenCandidateSubjects.contains(priorSubject)) {
                retained.add(entry.getValue());
            }
        }
        return retained;
    }

    static void addStoredStatementToModel(Model model, ResultSet result) throws SQLException {
        Resource subject = model.createResource(result.getString("subject_iri"));
        var predicate = model.createProperty(result.getString("predicate_iri"));
        if ("IRI".equals(result.getString("object_kind"))) {
            model.add(subject, predicate, model.createResource(result.getString("object_value")));
        } else {
            String datatype = result.getString("datatype_iri");
            String language = result.getString("language");
            Literal literal = datatype != null ? model.createTypedLiteral(result.getString("object_value"), datatype)
                : language != null ? model.createLiteral(result.getString("object_value"), language) : model.createLiteral(result.getString("object_value"));
            model.add(subject, predicate, literal);
        }
    }

    static List<MaterializationIssue> findIssuesReferencedByCandidate(
        PreparedRecord candidate,
        Map<String, List<MaterializationIssue>> issuesByFocus
    ) {
        Set<String> matchedFocusNodes = new LinkedHashSet<>();
        candidate.validationModel().listStatements().forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && issuesByFocus.containsKey(st.getSubject().getURI())) {
                matchedFocusNodes.add(st.getSubject().getURI());
            }
            if (st.getObject().isURIResource() && issuesByFocus.containsKey(st.getObject().asResource().getURI())) {
                matchedFocusNodes.add(st.getObject().asResource().getURI());
            }
        });
        if (matchedFocusNodes.isEmpty()) return List.of();
        List<MaterializationIssue> collected = new ArrayList<>();
        for (String focus : matchedFocusNodes) {
            collected.addAll(issuesByFocus.get(focus));
        }
        return collected;
    }

    static String computeSafeWatermarkAfter(
        ProductionExecutionProfile profile,
        boolean truncated,
        List<PreparedRecord> accepted,
        List<String> quarantinedWatermarks
    ) {
        String watermarkAfter = profile.watermarkBefore();
        if (!"WATERMARK".equals(profile.incrementalMode()) || truncated || accepted.isEmpty()) {
            return watermarkAfter;
        }
        if (quarantinedWatermarks.isEmpty()) {
            for (PreparedRecord rec : accepted) {
                if (!text(rec.watermark()).isBlank()) {
                    watermarkAfter = maxWatermark(watermarkAfter, rec.watermark());
                }
            }
            return watermarkAfter;
        }
        String earliestQuarantined = null;
        for (String qwm : quarantinedWatermarks) {
            if (text(qwm).isBlank()) {
                return watermarkAfter;
            }
            if (earliestQuarantined == null || compareWatermarks(qwm, earliestQuarantined) < 0) {
                earliestQuarantined = qwm;
            }
        }
        if (earliestQuarantined != null) {
            for (PreparedRecord rec : accepted) {
                if (!text(rec.watermark()).isBlank() && compareWatermarks(rec.watermark(), earliestQuarantined) < 0) {
                    watermarkAfter = maxWatermark(watermarkAfter, rec.watermark());
                }
            }
        }
        return watermarkAfter;
    }

    static String effectiveWatermarkSelector(
        SolutionResource resource,
        MaterializationPlan plan,
        ProductionExecutionProfile profile
    ) {
        if (!text(profile.watermarkSelector()).isBlank()) {
            return profile.watermarkSelector();
        }
        if ("DATABASE".equals(resource.resourceType())
            && "PRIMARY_KEY".equals(profile.cursorStrategy())
            && !plan.identitySelectors().isEmpty()) {
            return plan.identitySelectors().getFirst();
        }
        return null;
    }

    static String extractRowWatermark(Map<String, Object> row, String watermarkSelector) {
        if (row == null || text(watermarkSelector).isBlank()) return null;
        Object raw = value(row, watermarkSelector);
        if (raw == null) return null;
        String candidate = raw.toString().trim();
        return candidate.isEmpty() ? null : candidate;
    }

    static String resolveSubjectIriOrNull(MaterializationPlan plan, Map<String, Object> row) {
        List<String> identityParts = new ArrayList<>();
        for (String selector : plan.identitySelectors()) {
            Object identity = value(row, selector);
            if (identity == null || identity.toString().isBlank()) return null;
            identityParts.add(plan.identitySelectors().size() == 1
                ? encode(identity.toString())
                : encode(localSelectorName(selector)) + "=" + encode(identity.toString()));
        }
        String candidate = plan.entityIriPrefix() + String.join("/", identityParts);
        try {
            return IriSyntax.requireValidAbsoluteIri(candidate, "Entity subject IRI");
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    static PreparedRecord mapRecord(
        MaterializationPlan plan,
        ProjectState project,
        List<SemanticMapping> mappings,
        Map<String, Object> row,
        String recordHash,
        String rowWatermark,
        String validationRunIri
    ) {
        List<String> identityParts = new ArrayList<>();
        for (String selector : plan.identitySelectors()) {
            Object identity = value(row, selector);
            if (identity == null || identity.toString().isBlank()) throw new RecordRejected(selector, "Identity value is missing");
            identityParts.add(plan.identitySelectors().size() == 1
                ? encode(identity.toString())
                : encode(localSelectorName(selector)) + "=" + encode(identity.toString()));
        }
        String iri = plan.entityIriPrefix() + String.join("/", identityParts);
        try {
            IriSyntax.requireValidAbsoluteIri(iri, "Entity subject IRI");
        } catch (RuntimeException invalid) {
            throw new RecordRejected(
                plan.identitySelectors().getFirst(),
                invalid.getMessage() == null ? "Minted entity subject IRI is invalid" : invalid.getMessage()
            );
        }
        Model model = ModelFactory.createDefaultModel();
        Resource subject = model.createResource(iri);
        Resource recordClass = model.createResource(plan.recordClassIri());
        model.add(subject, RDF.type, recordClass);
        for (SemanticMapping mapping : mappings) {
            Object raw = value(row, mapping.sourceSelector());
            if (raw == null || raw.toString().isBlank()) {
                if ("QUARANTINE".equals(plan.nullPolicy())) throw new RecordRejected(mapping.sourceSelector(), "Mapped source value is null");
                continue;
            }
            if ("RELATIONSHIP".equals(mapping.mappingKind())) {
                Object lookup = value(row, mapping.lookupSelector());
                if (lookup == null || lookup.toString().isBlank()) {
                    if ("QUARANTINE".equals(plan.nullPolicy())) {
                        throw new RecordRejected(mapping.lookupSelector(), "Relationship lookup value is missing");
                    }
                    continue;
                }
                String lookupText = lookup.toString().trim();
                String targetIri = isPreservedAbsoluteIri(lookupText)
                    ? lookupText
                    : plan.entityIriPrefix() + encode(lookupText);
                model.add(subject, model.createProperty(mapping.targetIri()), model.createResource(targetIri));
            } else {
                Object transformed = transform(raw, mapping.transformExpression(), mapping.sourceSelector());
                String range = project.ontology().listObjectsOfProperty(project.ontology().createResource(mapping.targetIri()), RDFS.range)
                    .toList().stream().filter(RDFNode::isURIResource).map(node -> node.asResource().getURI()).findFirst().orElse(XSD.xstring.getURI());
                model.add(subject, model.createProperty(mapping.targetIri()), literal(model, transformed, range, mapping.sourceSelector()));
            }
        }
        model.add(
            subject,
            model.createProperty(PROV + "wasDerivedFrom"),
            model.createResource("urn:source-record:" + recordHash.substring(SHA_PREFIX.length()))
        );
        List<StoredStatement> statements = statements(model);
        Model validationModel = ModelFactory.createDefaultModel().add(model);
        String runIri = (validationRunIri == null || validationRunIri.isBlank())
            ? "urn:materialization-run:preview"
            : validationRunIri;
        validationModel.add(
            validationModel.createResource(iri),
            validationModel.createProperty(PROV + "wasGeneratedBy"),
            validationModel.createResource(runIri)
        );
        InstancePreview preview = new InstancePreview(iri, plan.recordClassIri(), recordHash,
            statements.stream().filter(item -> item.subjectIri().equals(iri)).map(StoredStatement::value).toList());
        return new PreparedRecord(recordHash, iri, validationModel, statements, preview, rowWatermark);
    }

    static boolean isPreservedAbsoluteIri(String value) {
        if (value == null || value.isBlank()) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("urn:"))) {
            return false;
        }
        try {
            IriSyntax.requireValidAbsoluteIri(value, "Relationship target IRI");
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    static Map<String, Object> nextCheckpoint(ProductionExecutionProfile profile, int processedCount, boolean truncated) {
        if (!truncated) return Map.of();
        Map<String, Object> checkpoint = new LinkedHashMap<>(profile.checkpoint());
        checkpoint.put("offset", number(checkpoint.get("offset")) + processedCount);
        checkpoint.put("watermark", text(profile.watermarkBefore()));
        checkpoint.put("reason", "MAX_PAGES_REACHED");
        return Map.copyOf(checkpoint);
    }

    static Object value(Map<String, Object> row, String selector) {
        if (row == null || selector == null) return null;
        String path;
        if (selector.startsWith("$[*].")) {
            path = selector.substring(5);
        } else if (selector.startsWith("$.")) {
            path = selector.substring(2);
        } else if (selector.contains("/")) {
            path = selector.substring(selector.lastIndexOf('/') + 1);
        } else {
            path = selector;
        }
        if (containsKeyIgnoreCase(row, path)) {
            return lookupKeyIgnoreCase(row, path);
        }
        if (!path.contains(".")) return null;
        Object current = row;
        for (String segment : path.split("\\.")) {
            boolean unwrapArray = segment.endsWith("[*]");
            String cleanSeg = unwrapArray ? segment.substring(0, segment.length() - 3) : segment;
            if (current instanceof Map<?, ?> map) {
                current = lookupKeyIgnoreCase(map, cleanSeg);
                if (unwrapArray && current instanceof List<?> list && !list.isEmpty()) {
                    current = list.getFirst();
                }
            } else {
                return null;
            }
            if (current == null) return null;
        }
        return current;
    }

    private static boolean containsKeyIgnoreCase(Map<?, ?> map, String key) {
        if (map.containsKey(key)) return true;
        for (Object k : map.keySet()) {
            if (k != null && k.toString().equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    private static Object lookupKeyIgnoreCase(Map<?, ?> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getKey().toString().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    static Object transform(Object value, String expression, String selector) {
        String transform = text(expression).isBlank() ? "identity" : text(expression);
        try {
            return switch (transform) {
                case "identity" -> value;
                case "trim" -> value.toString().trim();
                case "toString" -> value.toString();
                case "toLowerCase" -> value.toString().toLowerCase(Locale.ROOT);
                case "toInteger" -> new BigInteger(value.toString().trim());
                case "toDecimal" -> new BigDecimal(value.toString().trim());
                case "toBoolean" -> {
                    String normalized = value.toString().trim().toLowerCase(Locale.ROOT);
                    if (!Set.of("true", "false", "1", "0", "yes", "no").contains(normalized)) {
                        throw new IllegalArgumentException("not boolean");
                    }
                    yield Set.of("true", "1", "yes").contains(normalized);
                }
                case "toDateTime" -> OffsetDateTime.parse(value.toString().trim()).toInstant().toString();
                default -> throw new RecordRejected(selector, "Unsupported mapping transform: " + transform);
            };
        } catch (RecordRejected error) {
            throw error;
        } catch (RuntimeException error) {
            throw new RecordRejected(selector, "Transform " + transform + " failed for the mapped value");
        }
    }

    static Literal literal(Model model, Object value, String datatype, String selector) {
        try {
            return model.createTypedLiteral(canonicalLexical(value, datatype), datatype);
        } catch (RuntimeException error) {
            throw new RecordRejected(selector, "Value cannot be converted to " + datatype);
        }
    }

    static String canonicalLexical(Object value, String datatype) {
        return switch (datatype) {
            case "http://www.w3.org/2001/XMLSchema#integer" -> new BigInteger(value.toString().trim()).toString();
            case "http://www.w3.org/2001/XMLSchema#long" -> Long.toString(Long.parseLong(value.toString().trim()));
            case "http://www.w3.org/2001/XMLSchema#int" -> Integer.toString(Integer.parseInt(value.toString().trim()));
            case "http://www.w3.org/2001/XMLSchema#decimal", "http://www.w3.org/2001/XMLSchema#double", "http://www.w3.org/2001/XMLSchema#float" ->
                new BigDecimal(value.toString().trim()).stripTrailingZeros().toPlainString();
            case "http://www.w3.org/2001/XMLSchema#boolean" -> {
                String normalized = value.toString().trim().toLowerCase(Locale.ROOT);
                if (!Set.of("true", "false").contains(normalized)) throw new IllegalArgumentException("not boolean");
                yield normalized;
            }
            // OffsetDateTime#toString may omit zero seconds (for example 09:00Z),
            // which is not a valid XML Schema dateTime lexical form. Instant keeps
            // the required seconds while normalizing equivalent offsets to UTC.
            case "http://www.w3.org/2001/XMLSchema#dateTime" -> OffsetDateTime.parse(value.toString().trim()).toInstant().toString();
            case "http://www.w3.org/2001/XMLSchema#date" -> LocalDate.parse(value.toString().trim()).toString();
            default -> value.toString();
        };
    }

    static List<StoredStatement> statements(Model model) {
        return model.listStatements().toList().stream().map(statement -> {
            RDFNode object = statement.getObject();
            return new StoredStatement(statement.getSubject().getURI(), statement.getPredicate().getURI(),
                object.isURIResource() ? object.asResource().getURI() : object.asLiteral().getLexicalForm(),
                object.isURIResource() ? "IRI" : "LITERAL", object.isLiteral() ? blankToNull(object.asLiteral().getDatatypeURI()) : null,
                object.isLiteral() ? blankToNull(object.asLiteral().getLanguage()) : null);
        }).sorted(Comparator.comparing(StoredStatement::subjectIri).thenComparing(StoredStatement::predicateIri).thenComparing(StoredStatement::objectValue)).toList();
    }

    static String canonicalRow(Map<String, Object> row) {
        return row.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> entry.getKey() + "=" + String.valueOf(entry.getValue()))
            .reduce("", (left, right) -> left + "\n" + right);
    }

    static String localSelectorName(String selector) {
        int slash = Math.max(selector.lastIndexOf('/'), selector.lastIndexOf('.'));
        return slash >= 0 ? selector.substring(slash + 1) : selector;
    }

    static List<String> normalizeIdentitySelectors(String primary, List<String> selectors) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        if (selectors != null) selectors.stream().map(MaterializationSourceReader::text).filter(value -> !value.isBlank()).forEach(normalized::add);
        if (normalized.isEmpty()) normalized.add(required(primary, "Identity selector"));
        require(normalized.size() <= 8, "At most 8 identity selectors are allowed");
        return List.copyOf(normalized);
    }

    static String fingerprint(String value) {
        try {
            return SHA_PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("Unable to fingerprint materialization input", error);
        }
    }

    private void validateRemote(URI uri) {
        NetworkAddressGuard.verifyHttpUri(uri, allowPrivateNetwork, false, "API source");
    }

    private static JsonNode firstArray(JsonNode root) {
        for (String field : List.of("items", "data", "results", "records")) if (root.path(field).isArray()) return root.path(field);
        return null;
    }

    private static void requireSameOrigin(URI base, URI target) {
        if (base == null || target == null || base.getScheme() == null || target.getScheme() == null
            || base.getHost() == null || target.getHost() == null) {
            throw new AccessDeniedException(422, "Resolved API operation URI violates same-origin credential boundary");
        }
        if (!base.getScheme().equalsIgnoreCase(target.getScheme())
            || !base.getHost().equalsIgnoreCase(target.getHost())
            || effectivePort(base) != effectivePort(target)) {
            throw new AccessDeniedException(422, "Resolved API operation URI violates same-origin credential boundary");
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private void authenticate(Map<String, String> headers, ConnectionProfile profile, Actor actor) {
        if ("NONE".equals(profile.authType())) return;
        String secret = secretResolver.resolve(actor.tenantId(), actor.organizationId(), profile.credentialAlias());
        switch (profile.authType()) {
            case "BEARER" -> headers.put("Authorization", "Bearer " + secret);
            case "BASIC" -> headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString((profile.username() + ":" + secret).getBytes(StandardCharsets.UTF_8)));
            case "API_KEY" -> headers.put("X-API-Key", secret);
            default -> throw new AccessDeniedException(422, "Unsupported API authentication type");
        }
    }

    private static URI withQuery(URI uri, Map<String, String> parameters) {
        if (parameters.isEmpty()) return uri;
        String addition = parameters.entrySet().stream().map(item -> encode(item.getKey()) + "=" + encode(item.getValue())).collect(Collectors.joining("&"));
        String value = uri.toString();
        return URI.create(value + (value.contains("?") ? "&" : "?") + addition);
    }

    private static String watermark(List<Map<String, Object>> rows, String selector) {
        if (rows.isEmpty() || text(selector).isBlank()) return null;
        String max = null;
        for (Map<String, Object> row : rows) {
            Object raw = value(row, selector);
            if (raw == null) continue;
            String candidate = raw.toString().trim();
            if (candidate.isEmpty()) continue;
            max = max == null ? candidate : maxWatermark(max, candidate);
        }
        return max;
    }

    private static String maxWatermark(String a, String b) {
        if (text(a).isBlank()) return b;
        if (text(b).isBlank()) return a;
        return compareWatermarks(a, b) >= 0 ? a : b;
    }

    private static int compareWatermarks(String a, String b) {
        Instant ia = tryParseInstant(a);
        Instant ib = tryParseInstant(b);
        if (ia != null && ib != null) {
            return ia.compareTo(ib);
        }
        try {
            return new BigDecimal(a.trim()).compareTo(new BigDecimal(b.trim()));
        } catch (NumberFormatException ignored) {
            return a.compareTo(b);
        }
    }

    private static Instant tryParseInstant(String raw) {
        if (raw == null) return null;
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            try {
                return OffsetDateTime.parse(raw.trim()).toInstant();
            } catch (DateTimeParseException ex2) {
                LOG.debug("Watermark '{}' is not an ISO-8601 timestamp ({}); falling back to numeric/lexical order", raw, ex2.getMessage());
                return null;
            }
        }
    }

    private static void throttle(int requestsPerMinute, long started, int completedRequests) {
        if (requestsPerMinute >= 60_000 || completedRequests <= 0) return;
        long expectedNanos = (long) ((completedRequests * 60_000_000_000.0) / Math.max(1, requestsPerMinute));
        long wait = expectedNanos - (System.nanoTime() - started);
        if (wait > 0) LockSupport.parkNanos(wait);
    }

    private static int number(Object value) {
        if (value instanceof Number number) return Math.max(0, number.intValue());
        try { return Math.max(0, Integer.parseInt(text(value == null ? null : value.toString()))); } catch (NumberFormatException ignored) { return 0; }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value.trim(), StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String required(String value, String label) {
        String normalized = text(value);
        require(!normalized.isBlank() && normalized.length() <= 2048, label + " is required and must not exceed 2048 characters");
        return normalized;
    }

    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }
    private static long elapsed(long started) { return Math.max(0, (System.nanoTime() - started) / 1_000_000); }
    private static String safe(Throwable error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
    private static void require(boolean condition, String message) { if (!condition) throw new AccessDeniedException(422, message); }
}
