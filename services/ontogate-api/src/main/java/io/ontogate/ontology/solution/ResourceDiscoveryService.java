// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.SolutionModels.DiscoveredField;
import static io.ontogate.ontology.solution.SolutionModels.DiscoveredOperation;
import static io.ontogate.ontology.solution.SolutionModels.DataProfileRun;
import static io.ontogate.ontology.solution.SolutionModels.DraftConflict;
import static io.ontogate.ontology.solution.SolutionModels.FieldProfile;
import static io.ontogate.ontology.solution.SolutionModels.OntologyDraft;
import static io.ontogate.ontology.solution.SolutionModels.ResourceDiscovery;
import static io.ontogate.ontology.solution.SolutionModels.Solution;
import static io.ontogate.ontology.solution.SolutionModels.SolutionResource;
import static io.ontogate.ontology.solution.SolutionModels.SuggestedMapping;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.apache.jena.shacl.vocabulary.SHACLM;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.connector.ConnectorHttpClient;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.project.ProjectState;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;

@Service
public class ResourceDiscoveryService {
    private static final Set<String> READ_METHODS = Set.of("get", "head");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
    private final SolutionService solutions;
    private final ProjectService projects;
    private final AuditService audit;
    private final DatabaseConnectorService databaseConnectors;
    private final int maximumDocumentBytes;
    private final ConnectorHttpClient connectorHttp;
    private final org.springframework.transaction.support.TransactionTemplate txTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public ResourceDiscoveryService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        SolutionService solutions,
        ProjectService projects,
        AuditService audit,
        DatabaseConnectorService databaseConnectors,
        ConnectorHttpClient connectorHttp,
        org.springframework.transaction.PlatformTransactionManager transactionManager,
        @Value("${ontology.platform.connectors.maximum-document-bytes:1048576}") int maximumDocumentBytes
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.solutions = solutions;
        this.projects = projects;
        this.audit = audit;
        this.databaseConnectors = databaseConnectors;
        this.connectorHttp = connectorHttp;
        this.txTemplate = transactionManager == null ? null : new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        this.maximumDocumentBytes = maximumDocumentBytes;
    }

    public ResourceDiscoveryService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        SolutionService solutions,
        ProjectService projects,
        AuditService audit,
        DatabaseConnectorService databaseConnectors,
        ConnectorHttpClient connectorHttp,
        int maximumDocumentBytes
    ) {
        this(jdbc, json, solutions, projects, audit, databaseConnectors, connectorHttp, null, maximumDocumentBytes);
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    public ResourceDiscovery discover(String solutionId, String resourceId, String inlineDocument, Actor actor) {
        SolutionResource resource = solutions.writableResource(solutionId, resourceId, actor);
        require(Set.of("READ_ONLY", "MOCK").contains(resource.connectionMode()), "Discovery requires a READ_ONLY or MOCK resource");
        String source;
        DiscoveryPayload payload;
        if ("MOCK".equals(resource.connectionMode())) {
            source = inlineDocument == null || inlineDocument.isBlank() ? resource.mockPayload() : inlineDocument;
            require(source != null && !source.isBlank(), "MOCK discovery requires a non-empty mock JSON payload");
            require(source.getBytes(StandardCharsets.UTF_8).length <= maximumDocumentBytes, "Discovery document exceeds the configured size limit");
            JsonNode root = parse(source);
            payload = root.hasNonNull("openapi") || root.hasNonNull("swagger")
                ? inspectOpenApi(root)
                : inspectJson(root, resource.name());
        } else if ("API".equals(resource.resourceType())) {
            source = inlineDocument == null || inlineDocument.isBlank() ? fetch(resource.endpoint()) : inlineDocument;
            require(source.getBytes(StandardCharsets.UTF_8).length <= maximumDocumentBytes, "Discovery document exceeds the configured size limit");
            JsonNode root = parse(source);
            payload = root.hasNonNull("openapi") || root.hasNonNull("swagger")
                ? inspectOpenApi(root)
                : inspectJson(root, resource.name());
        } else if ("DATABASE".equals(resource.resourceType())) {
            require(inlineDocument == null || inlineDocument.isBlank(), "Database discovery does not accept an inline document");
            ConnectorModels.ConnectorConfiguration configuration = databaseConnectors.requiredConfiguration(solutionId, resourceId, actor);
            ConnectorModels.DatabaseInspection inspection = databaseConnectors.inspect(solutionId, resource, actor);
            source = resource.endpoint() + "|" + configuration.connectorKind() + "|" + configuration.catalogName() + "|" + configuration.schemaName();
            payload = new DiscoveryPayload("DATABASE", inspection.title(), inspection.version(), inspection.operations(), inspection.fields());
        } else {
            throw new AccessDeniedException(422, "Discovery supports API, DATABASE, and MOCK resources only");
        }
        require(!payload.fields().isEmpty() || !payload.operations().isEmpty(), "No readable operations or response fields were discovered");

        Instant now = Instant.now();
        ResourceDiscovery discovery = new ResourceDiscovery(
            "urn:resource-discovery:" + UUID.randomUUID(), solutionId, resourceId,
            payload.documentType(), payload.title(), payload.version(), fingerprint(source),
            payload.operations().size(), payload.fields().size(), payload.operations(), payload.fields(), actor.id(), now
        );
        final String discoveryPayloadJson;
        try {
            discoveryPayloadJson = json.writeValueAsString(payload);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Unable to persist discovery result", error);
        }
        return inTx(() -> {
            jdbc.update(
                "INSERT INTO resource_discoveries (id, solution_id, resource_id, document_type, document_title, document_version, " +
                "source_fingerprint, operation_count, field_count, discovery_json, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                discovery.id(), discovery.solutionId(), discovery.resourceId(), discovery.documentType(), discovery.documentTitle(),
                discovery.documentVersion(), discovery.sourceFingerprint(), discovery.operationCount(), discovery.fieldCount(),
                discoveryPayloadJson, discovery.createdBy(), offset(now)
            );
            Solution solution = solutions.memberSolution(solutionId, actor);
            audit.record(
                solution.ontologyProjectId(), "solution.resource.discovered", actor.id(), discovery.id(), null,
                "Discovered " + discovery.operationCount() + " read operations and " + discovery.fieldCount() + " response fields"
            );
            return discovery;
        });
    }

    public List<ResourceDiscovery> list(String solutionId, Actor actor) {
        solutions.memberSolution(solutionId, actor);
        return jdbc.query(
            "SELECT id, solution_id, resource_id, document_type, document_title, document_version, source_fingerprint, " +
            "operation_count, field_count, discovery_json, created_by, created_at FROM resource_discoveries " +
            "WHERE solution_id = ? ORDER BY created_at DESC, id",
            this::mapDiscovery,
            solutionId
        );
    }

    public ResourceDiscovery get(String discoveryId, Actor actor) {
        ResourceDiscovery discovery = find(discoveryId);
        solutions.memberSolution(discovery.solutionId(), actor);
        return discovery;
    }

    public DataProfileRun profile(String discoveryId, String requestedSourceScope, int requestedSampleSize, Actor actor) {
        ResourceDiscovery discovery = find(discoveryId);
        SolutionResource resource = solutions.writableResource(discovery.solutionId(), discovery.resourceId(), actor);
        require("DATABASE".equals(discovery.documentType()), "Data profiling currently requires a DATABASE discovery");
        int sampleSize = Math.max(1, Math.min(requestedSampleSize <= 0 ? 50 : requestedSampleSize, 200));
        String requestedScope = requestedSourceScope == null ? "" : requestedSourceScope.trim();
        DiscoveredOperation operation = discovery.operations().stream()
            .filter(item -> requestedScope.isBlank() || requestedScope.equalsIgnoreCase(item.method() + " " + item.path()))
            .findFirst().orElseThrow(() -> new AccessDeniedException(422, "Select a discovered table before profiling"));
        String sourceScope = operation.method().toUpperCase(Locale.ROOT) + " " + operation.path();
        ConnectorModels.SourceReadResult read = databaseConnectors.readTable(
            discovery.solutionId(), resource, operation.path(), sampleSize, actor
        );
        Set<String> maskedColumns = activeMaskedColumnsForResource(discovery.resourceId());
        List<FieldProfile> fields = operation.responseFields().stream()
            .map(field -> fieldProfile(field, read.rows(), maskedColumns))
            .toList();
        List<Map<String, Object>> samples = read.rows().stream().map(row -> maskedSample(row, fields, maskedColumns)).toList();
        Instant now = Instant.now();
        DataProfileRun run = new DataProfileRun(
            "urn:data-profile-run:" + UUID.randomUUID(), discovery.id(), discovery.solutionId(), discovery.resourceId(), sourceScope,
            discovery.sourceFingerprint(), sampleSize, read.rows().size(), read.truncated(), fields, samples,
            "DETERMINISTIC_STATISTICAL", false,
            "Field statistics and semantic roles were generated by local deterministic rules; sensitive samples are masked and raw values are never persisted.",
            actor.id(), now
        );
        final String fieldsJson;
        try {
            fieldsJson = json.writeValueAsString(run.fields());
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Unable to persist data profile", error);
        }
        return inTx(() -> {
            jdbc.update(
                "INSERT INTO data_profile_runs (id, discovery_id, solution_id, resource_id, source_scope, source_fingerprint, sample_size, processed_count, truncated, profile_json, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                run.id(), run.discoveryId(), run.solutionId(), run.resourceId(), run.sourceScope(), run.sourceFingerprint(), run.sampleSize(),
                run.processedCount(), run.truncated(), fieldsJson, run.createdBy(), offset(now)
            );
            Solution solution = solutions.memberSolution(discovery.solutionId(), actor);
            audit.record(solution.ontologyProjectId(), "solution.resource.profiled", actor.id(), run.id(), discovery.sourceFingerprint(),
                "Profiled " + run.processedCount() + " rows and " + fields.size() + " fields from " + sourceScope);
            return run;
        });
    }

    public List<DataProfileRun> profiles(String discoveryId, Actor actor) {
        ResourceDiscovery discovery = find(discoveryId);
        solutions.memberSolution(discovery.solutionId(), actor);
        return jdbc.query(
            "SELECT id, discovery_id, solution_id, resource_id, source_scope, source_fingerprint, sample_size, processed_count, truncated, profile_json, created_by, created_at FROM data_profile_runs WHERE discovery_id = ? ORDER BY created_at DESC, id",
            (result, row) -> new DataProfileRun(
                result.getString("id"), result.getString("discovery_id"), result.getString("solution_id"), result.getString("resource_id"),
                result.getString("source_scope"), result.getString("source_fingerprint"), result.getInt("sample_size"), result.getInt("processed_count"),
                result.getBoolean("truncated"), readFieldProfiles(result.getString("profile_json")), List.of(), "DETERMINISTIC_STATISTICAL", false,
                "Persisted statistics omit raw source samples; re-run profiling to inspect a fresh masked preview.", result.getString("created_by"),
                result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
            ), discoveryId
        );
    }

    public OntologyDraft ontologyDraft(
        String discoveryId,
        List<String> selectedOperations,
        List<String> selectedFields,
        String requestedNamespace,
        String requestedRecordClassName,
        Boolean generateShapes,
        Actor actor
    ) {
        ResourceDiscovery discovery = find(discoveryId);
        Solution solution = solutions.memberSolution(discovery.solutionId(), actor);
        SolutionResource resource = solutions.writableResource(discovery.solutionId(), discovery.resourceId(), actor);
        ProjectState project = projects.get(solution.ontologyProjectId());
        String base = requestedNamespace == null || requestedNamespace.isBlank() ? project.baseIri() : requestedNamespace.trim();
        require(base.matches("^[A-Za-z][A-Za-z0-9+.-]*:.+"), "Draft namespace must be an absolute IRI");
        if (!base.endsWith("#") && !base.endsWith("/")) base += "#";
        String recordClassName = requestedRecordClassName == null || requestedRecordClassName.isBlank()
            ? localName(resource.name()) + "Record"
            : localName(requestedRecordClassName);
        Set<String> operationSelection = selectedOperations == null ? Set.of() : Set.copyOf(selectedOperations);
        Set<String> fieldSelection = selectedFields == null ? Set.of() : Set.copyOf(selectedFields);
        boolean allOperations = operationSelection.isEmpty();
        boolean allFields = fieldSelection.isEmpty();
        boolean includeShapes = generateShapes == null || generateShapes;

        Model model = ModelFactory.createDefaultModel();
        Model shapes = ModelFactory.createDefaultModel();
        model.setNsPrefix("ont", base);
        model.setNsPrefix("owl", OWL2.NS);
        model.setNsPrefix("rdfs", RDFS.uri);
        model.setNsPrefix("xsd", XSD.NS);
        shapes.setNsPrefix("ont", base);
        shapes.setNsPrefix("sh", SHACLM.NS);
        shapes.setNsPrefix("xsd", XSD.NS);
        Map<String, SuggestedMapping> suggestions = new LinkedHashMap<>();
        List<com.fasterxml.jackson.databind.node.ObjectNode> generatedOperations = new ArrayList<>();
        List<DraftConflict> conflicts = new ArrayList<>();
        if ("DATABASE".equals(discovery.documentType())) {
            for (DiscoveredOperation operation : discovery.operations()) {
                String operationKey = operation.method() + " " + operation.path();
                if (!allOperations && !operationSelection.contains(operationKey)) continue;
                String entityPrefix = localName(operation.path());
                Resource tableClass = model.createResource(base + entityPrefix + "Record");
                addEntity(model, project.ontology(), tableClass, OWL2.Class, "Class", operation.path() + " Record", project.defaultLanguage(), generatedOperations, conflicts);
                for (DiscoveredField field : operation.responseFields()) {
                    if (!allFields && !fieldSelection.contains(field.selector())) continue;
                    addGeneratedProperty(model, shapes, project.ontology(), project.shapes(), tableClass, base + entityPrefix + localName(field.name()), field,
                        project.defaultLanguage(), includeShapes, suggestions, generatedOperations, conflicts);
                }
            }
        } else {
            Resource recordClass = model.createResource(base + recordClassName);
            addEntity(model, project.ontology(), recordClass, OWL2.Class, "Class", resource.name() + " Record", project.defaultLanguage(), generatedOperations, conflicts);
            List<DiscoveredField> sourceFields = discovery.operations().stream()
                .filter(operation -> allOperations || operationSelection.contains(operation.method() + " " + operation.path()))
                .flatMap(operation -> operation.responseFields().stream()).toList();
            if (sourceFields.isEmpty() && allOperations) sourceFields = discovery.fields();
            for (DiscoveredField field : deduplicate(sourceFields)) {
                if (!allFields && !fieldSelection.contains(field.selector())) continue;
                addGeneratedProperty(model, shapes, project.ontology(), project.shapes(), recordClass, base + localName(field.name()), field,
                    project.defaultLanguage(), includeShapes, suggestions, generatedOperations, conflicts);
            }
        }
        require(!suggestions.isEmpty(), "Select at least one discovered field for the ontology draft");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream shapeOutput = new ByteArrayOutputStream();
        RDFDataMgr.write(output, model, Lang.TURTLE);
        RDFDataMgr.write(shapeOutput, shapes, Lang.TURTLE);
        audit.record(
            project.id(), "solution.ontology-draft.generated", actor.id(), discovery.id(), project.revision(),
            "Generated governed ontology and SHACL draft from " + discovery.documentTitle() + " with " + suggestions.size() + " selected fields"
        );
        return new OntologyDraft(
            discovery.id(), project.id(), project.revision(), base, recordClassName, "TURTLE",
            output.toString(StandardCharsets.UTF_8), shapeOutput.toString(StandardCharsets.UTF_8),
            Math.toIntExact(model.size() + shapes.size()), Math.toIntExact(model.size()), Math.toIntExact(shapes.size()), suggestions.size(),
            List.copyOf(generatedOperations), List.copyOf(conflicts), List.copyOf(suggestions.values())
        );
    }

    private void addEntity(
        Model draft,
        Model current,
        Resource entity,
        Resource entityType,
        String operationType,
        String label,
        String language,
        List<com.fasterxml.jackson.databind.node.ObjectNode> operations,
        List<DraftConflict> conflicts
    ) {
        boolean declared = current.contains(entity, RDF.type);
        if (declared && !current.contains(entity, RDF.type, entityType)) {
            conflicts.add(new DraftConflict("ENTITY_TYPE", "BLOCKER", entity.getURI(), "IRI already exists with an incompatible entity type"));
            return;
        }
        if (declared) {
            conflicts.add(new DraftConflict("DUPLICATE_ENTITY", "INFO", entity.getURI(), "Entity already exists and will be reused with updated annotations"));
        } else {
            draft.add(entity, RDF.type, entityType);
            operations.add(json.createObjectNode().put("op", "createEntity").put("entityType", operationType).put("iri", entity.getURI()));
        }
        draft.add(entity, RDFS.label, draft.createLiteral(label, language));
        operations.add(json.createObjectNode().put("op", "setAnnotation").put("iri", entity.getURI())
            .put("predicate", RDFS.label.getURI()).put("value", label).put("language", language));
    }

    private void addGeneratedProperty(
        Model model,
        Model shapes,
        Model current,
        Model currentShapes,
        Resource domain,
        String iri,
        DiscoveredField field,
        String language,
        boolean includeShapes,
        Map<String, SuggestedMapping> suggestions
        , List<com.fasterxml.jackson.databind.node.ObjectNode> operations,
        List<DraftConflict> conflicts
    ) {
        var property = model.createProperty(iri);
        addEntity(model, current, property, OWL2.DatatypeProperty, "DatatypeProperty", field.name(), language, operations, conflicts);
        if (conflicts.stream().anyMatch(conflict -> conflict.iri().equals(iri) && "BLOCKER".equals(conflict.severity()))) return;
        model.add(property, RDFS.domain, domain);
        String datatypeIri = datatype(model, field.dataType()).getURI();
        model.add(property, RDFS.range, model.createResource(datatypeIri));
        operations.add(json.createObjectNode().put("op", "addAxiom").set("axiom", json.createObjectNode()
            .put("type", "DatatypePropertyDomain").put("property", iri).put("domain", domain.getURI())));
        operations.add(json.createObjectNode().put("op", "addAxiom").set("axiom", json.createObjectNode()
            .put("type", "DatatypePropertyRange").put("property", iri).put("range", datatypeIri)));
        if (includeShapes) {
            String shapeIri = iri + "Shape";
            if (currentShapes.contains(currentShapes.createResource(shapeIri), RDF.type, SHACLM.NodeShape)) {
                conflicts.add(new DraftConflict("DUPLICATE_SHAPE", "INFO", shapeIri, "SHACL shape already exists and will not be duplicated"));
                suggestions.putIfAbsent(field.selector(), new SuggestedMapping(field.selector(), iri, field.dataType()));
                return;
            }
            Resource nodeShape = shapes.createResource(shapeIri);
            Resource propertyShape = shapes.createResource(shapeIri + "/property/0");
            shapes.add(nodeShape, RDF.type, SHACLM.NodeShape);
            shapes.add(nodeShape, SHACLM.targetClass, shapes.createResource(domain.getURI()));
            shapes.add(nodeShape, SHACLM.property, propertyShape);
            shapes.add(propertyShape, RDF.type, SHACLM.PropertyShape);
            shapes.add(propertyShape, SHACLM.path, shapes.createProperty(iri));
            shapes.add(propertyShape, shapes.createProperty(SHACLM.NS + "datatype"), shapes.createResource(datatypeIri));
            if (field.required()) shapes.add(propertyShape, SHACLM.minCount, shapes.createTypedLiteral("1", org.apache.jena.datatypes.xsd.XSDDatatype.XSDinteger));
            var shape = json.createObjectNode().put("id", shapeIri).put("targetClass", domain.getURI())
                .put("path", iri).put("datatype", datatypeIri).put("message", field.name() + " violates data source constraint").put("language", language);
            if (field.required()) shape.put("minCount", 1);
            operations.add(json.createObjectNode().put("op", "addShape").set("shape", shape));
        }
        suggestions.putIfAbsent(field.selector(), new SuggestedMapping(field.selector(), iri, field.dataType()));
    }

    private String fetch(String endpoint) {
        var response = connectorHttp.get(endpoint, 10, Map.of("Accept", "application/json, application/yaml, text/yaml, */*;q=0.1"));
        require(response.statusCode() >= 200 && response.statusCode() < 300, "Connector returned HTTP " + response.statusCode() + "; redirects are not followed");
        require(response.body().length <= maximumDocumentBytes, "Discovery document exceeds the configured size limit");
        return response.bodyAsUtf8();
    }

    private JsonNode parse(String source) {
        try {
            return json.readTree(source);
        } catch (JsonProcessingException ignored) {
            try {
                return yaml.readTree(source);
            } catch (JsonProcessingException error) {
                throw new AccessDeniedException(422, "Discovery source is not valid JSON or YAML");
            }
        }
    }

    public static void requireSafeRelativeOperationPath(String rawPath) {
        if (rawPath == null || !rawPath.matches("^/(?!/)[^\\s?#\\\\]*$")) {
            throw new AccessDeniedException(422, "OpenAPI operation path must be a single-slash root-relative path without query, fragment, or scheme: " + rawPath);
        }
        String decodedLower = rawPath.toLowerCase(Locale.ROOT);
        if (decodedLower.contains("%2e") || decodedLower.contains("%2f") || decodedLower.contains("%5c")) {
            throw new AccessDeniedException(422, "OpenAPI operation path must not contain percent-encoded path traversal characters: " + rawPath);
        }
        for (String segment : rawPath.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw new AccessDeniedException(422, "OpenAPI operation path must not contain '.' or '..' segments: " + rawPath);
            }
        }
    }

    private DiscoveryPayload inspectOpenApi(JsonNode root) {
        List<DiscoveredOperation> operations = new ArrayList<>();
        Map<String, DiscoveredField> allFields = new LinkedHashMap<>();
        JsonNode paths = root.path("paths");
        paths.fields().forEachRemaining(path -> {
            String operationPath = path.getKey();
            requireSafeRelativeOperationPath(operationPath);
            path.getValue().fields().forEachRemaining(method -> {
                String methodName = method.getKey().toLowerCase(Locale.ROOT);
                if (!READ_METHODS.contains(methodName)) return;
                JsonNode operation = method.getValue();
                List<DiscoveredField> fields = fieldsFromSchema(responseSchema(operation, root), root);
                fields.forEach(field -> allFields.putIfAbsent(field.selector(), field));
                operations.add(new DiscoveredOperation(
                    methodName.toUpperCase(Locale.ROOT), operationPath, text(operation, "operationId", methodName + "-" + localName(operationPath)),
                    text(operation, "summary", ""), fields
                ));
            });
        });
        operations.sort(Comparator.comparing(DiscoveredOperation::path).thenComparing(DiscoveredOperation::method));
        return new DiscoveryPayload(
            "OPENAPI", text(root.path("info"), "title", "OpenAPI resource"),
            text(root.path("info"), "version", text(root, "openapi", text(root, "swagger", "unknown"))),
            operations, List.copyOf(allFields.values())
        );
    }

    private DiscoveryPayload inspectJson(JsonNode root, String title) {
        List<DiscoveredField> fields = new ArrayList<>();
        JsonNode sample = root;
        if (root != null && root.isArray() && !root.isEmpty()) {
            sample = root.get(0);
        } else if (root != null && root.isObject()) {
            for (String wrapper : List.of("items", "data", "results", "records")) {
                if (root.path(wrapper).isArray() && !root.path(wrapper).isEmpty()) {
                    sample = root.path(wrapper).get(0);
                    break;
                }
            }
        }
        inferJsonFields(sample, "$", fields, 0);
        List<DiscoveredField> deduplicated = deduplicate(fields);
        List<DiscoveredOperation> operations = deduplicated.isEmpty()
            ? List.of()
            : List.of(new DiscoveredOperation("GET", "/records", "get-records", "Read JSON records", deduplicated));
        return new DiscoveryPayload("JSON", title, "inferred", operations, deduplicated);
    }

    private JsonNode responseSchema(JsonNode operation, JsonNode root) {
        JsonNode responses = operation.path("responses");
        JsonNode selected = null;
        Iterator<Map.Entry<String, JsonNode>> iterator = responses.fields();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getKey().startsWith("2")) { selected = entry.getValue(); break; }
        }
        if (selected == null) return json.createObjectNode();
        JsonNode content = selected.path("content");
        JsonNode media = content.path("application/json");
        if (media.isMissingNode()) {
            Iterator<JsonNode> mediaTypes = content.elements();
            media = mediaTypes.hasNext() ? mediaTypes.next() : json.createObjectNode();
        }
        return resolve(media.path("schema"), root);
    }

    private List<DiscoveredField> fieldsFromSchema(JsonNode incoming, JsonNode root) {
        JsonNode schema = resolve(incoming, root);
        if ("array".equals(schema.path("type").asText())) schema = resolve(schema.path("items"), root);
        List<DiscoveredField> fields = new ArrayList<>();
        schemaFields(schema, root, "$", fields, 0, false);
        return deduplicate(fields);
    }

    private void schemaFields(JsonNode incoming, JsonNode root, String prefix, List<DiscoveredField> target, int depth, boolean inheritedRequired) {
        if (depth > 5) return;
        JsonNode schema = resolve(incoming, root);
        Set<String> required = new HashSet<>();
        schema.path("required").forEach(node -> required.add(node.asText()));
        JsonNode properties = schema.path("properties");
        properties.fields().forEachRemaining(entry -> {
            JsonNode property = resolve(entry.getValue(), root);
            boolean isRequired = inheritedRequired || required.contains(entry.getKey());
            String selector = prefix + "." + entry.getKey();
            if (property.has("properties") || "object".equals(property.path("type").asText())) {
                schemaFields(property, root, selector, target, depth + 1, isRequired);
            } else if ("array".equals(property.path("type").asText()) && property.path("items").has("properties")) {
                schemaFields(property.path("items"), root, selector + "[*]", target, depth + 1, isRequired);
            } else {
                target.add(new DiscoveredField(selector, entry.getKey(), schemaType(property), isRequired));
            }
        });
    }

    private void inferJsonFields(JsonNode node, String prefix, List<DiscoveredField> target, int depth) {
        if (depth > 5 || node == null || node.isNull()) return;
        if (node.isArray()) {
            if (!node.isEmpty()) inferJsonFields(node.get(0), prefix + "[*]", target, depth + 1);
            return;
        }
        if (!node.isObject()) return;
        node.fields().forEachRemaining(entry -> {
            String selector = prefix + "." + entry.getKey();
            JsonNode value = entry.getValue();
            if (value.isContainerNode()) inferJsonFields(value, selector, target, depth + 1);
            else target.add(new DiscoveredField(selector, entry.getKey(), jsonType(value), false));
        });
    }

    private JsonNode resolve(JsonNode node, JsonNode root) {
        if (node != null && node.hasNonNull("$ref")) {
            String ref = node.get("$ref").asText();
            if (ref.startsWith("#/")) return root.at(ref.substring(1));
        }
        return node == null ? json.createObjectNode() : node;
    }

    private ResourceDiscovery find(String discoveryId) {
        return jdbc.query(
            "SELECT id, solution_id, resource_id, document_type, document_title, document_version, source_fingerprint, " +
            "operation_count, field_count, discovery_json, created_by, created_at FROM resource_discoveries WHERE id = ?",
            this::mapDiscovery,
            discoveryId
        ).stream().findFirst().orElseThrow(() -> new SolutionNotFoundException("resource discovery " + discoveryId));
    }

    private ResourceDiscovery mapDiscovery(ResultSet result, int row) throws SQLException {
        try {
            DiscoveryPayload payload = json.readValue(result.getString("discovery_json"), DiscoveryPayload.class);
            return new ResourceDiscovery(
                result.getString("id"), result.getString("solution_id"), result.getString("resource_id"),
                result.getString("document_type"), result.getString("document_title"), result.getString("document_version"),
                result.getString("source_fingerprint"), result.getInt("operation_count"), result.getInt("field_count"),
                payload.operations(), payload.fields(), result.getString("created_by"),
                result.getObject("created_at", java.time.OffsetDateTime.class).toInstant()
            );
        } catch (JsonProcessingException error) {
            throw new SQLException("Unable to read discovery payload", error);
        }
    }

    private static List<DiscoveredField> deduplicate(List<DiscoveredField> fields) {
        Map<String, DiscoveredField> unique = new LinkedHashMap<>();
        fields.forEach(field -> unique.putIfAbsent(field.selector(), field));
        return List.copyOf(unique.values());
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ResourceDiscoveryService.class);

    private Set<String> activeMaskedColumnsForResource(String resourceId) {
        Set<String> columns = new HashSet<>();
        if (resourceId == null || resourceId.isBlank()) return columns;
        List<String> payloads = new ArrayList<>();
        try {
            payloads.addAll(jdbc.queryForList(
                "SELECT masking_rules_json FROM connector_query_templates WHERE resource_id = ? AND status = 'ACTIVE'",
                String.class, resourceId
            ));
            payloads.addAll(jdbc.queryForList(
                "SELECT r.masking_rules_json FROM connector_query_template_revisions r " +
                "JOIN connector_query_templates t ON t.id = r.template_id " +
                "WHERE t.resource_id = ? AND r.status IN ('DRAFT', 'PENDING_REVIEW', 'APPROVED', 'PUBLISHED')",
                String.class, resourceId
            ));
        } catch (org.springframework.dao.DataAccessException error) {
            LOG.error("Failed to query active masking rules for resource {}: {}", resourceId, error.getMessage(), error);
            throw new IllegalStateException("Unable to load active column masking rules for resource " + resourceId, error);
        }
        for (String payload : payloads) {
            if (payload == null || payload.isBlank()) continue;
            try {
                JsonNode rules = json.readTree(payload);
                if (rules != null && rules.isArray()) {
                    for (JsonNode rule : rules) {
                        String col = rule.path("column").asText("").trim().toLowerCase(Locale.ROOT);
                        if (!col.isBlank()) columns.add(col);
                    }
                }
            } catch (JsonProcessingException error) {
                LOG.error("Failed to parse masking_rules_json for resource {}: {}", resourceId, error.getMessage(), error);
                throw new IllegalStateException("Corrupt masking rules metadata for resource " + resourceId, error);
            }
        }
        return columns;
    }

    private FieldProfile fieldProfile(DiscoveredField field, List<Map<String, Object>> rows, Set<String> maskedColumns) {
        String lower = field.name().toLowerCase(Locale.ROOT);
        boolean activelyMasked = maskedColumns.contains(lower);
        boolean sensitive = activelyMasked || lower.matches(
            ".*(ssn|iban|card|credit|salary|dob|birth|secret|token|password|passwd|api_key|credential|idcard|identity|email|phone|mobile|tax|license|passport).*"
        );
        int total = rows.size();
        String semanticRole = semanticRole(lower);
        if (activelyMasked) {
            List<String> diagnostics = new ArrayList<>();
            if (total == 0) diagnostics.add("Sample is empty; field quality cannot be assessed");
            diagnostics.add("Active column masking rule applied; sample values and distribution statistics are suppressed");
            double completeness = 1.0;
            double quality = total == 0 ? 0.0 : Math.max(0.0, Math.min(1.0, completeness * 0.75));
            return new FieldProfile(
                field.selector(), field.name(), field.dataType(), field.required(),
                total, 0, 0, 0.0, null, null, 0.0, semanticRole, true, quality, List.copyOf(diagnostics)
            );
        }
        List<String> values = rows.stream()
            .map(row -> row.get(field.name()))
            .filter(java.util.Objects::nonNull)
            .map(String::valueOf)
            .toList();
        int nulls = total - values.size();
        int distinct = new HashSet<>(values).size();
        double uniqueRate = values.isEmpty() ? 0 : distinct / (double) values.size();
        double averageLength = values.stream().mapToInt(String::length).average().orElse(0);
        String minimum = sensitive ? null : values.stream().min(String::compareTo).orElse(null);
        String maximum = sensitive ? null : values.stream().max(String::compareTo).orElse(null);
        double completeness = total == 0 ? 0 : 1 - nulls / (double) total;
        double quality = Math.max(0, Math.min(1, completeness * (values.isEmpty() ? 0 : .75 + Math.min(.25, uniqueRate))));
        List<String> diagnostics = new ArrayList<>();
        if (total == 0) diagnostics.add("Sample is empty; field quality cannot be assessed");
        if (nulls > 0) diagnostics.add(nulls + " null value(s) (" + Math.round((nulls / (double) Math.max(1, total)) * 100) + "%)");
        if ("IDENTIFIER".equals(semanticRole) && uniqueRate >= .98 && !values.isEmpty()) {
            diagnostics.add("Identifier field with high uniqueness; strong candidate for instance primary key");
        } else if (uniqueRate >= .98 && !values.isEmpty()) {
            diagnostics.add("Highly unique values; verify domain semantics before selecting as primary key");
        }
        if (sensitive) diagnostics.add("Potentially sensitive field; sample preview and min/max bounds are masked");
        if (diagnostics.isEmpty()) diagnostics.add("No obvious quality issues detected in the current sample");
        return new FieldProfile(
            field.selector(), field.name(), field.dataType(), field.required(), total, nulls, distinct, uniqueRate,
            minimum, maximum, averageLength, semanticRole, sensitive, quality, List.copyOf(diagnostics)
        );
    }

    private static String semanticRole(String lowerName) {
        if (lowerName.matches(".*(date|time|year|month|day|created|updated|published).*")) return "TEMPORAL";
        if (lowerName.matches(".*(amount|price|total|count|score|rate|quantity|number).*")) return "MEASURE";
        if (lowerName.matches(".*(status|type|category|kind|level|state).*")) return "CATEGORY";
        if (lowerName.equals("id") || lowerName.equals("code") || lowerName.equals("key") || lowerName.equals("uuid") ||
            lowerName.endsWith("_id") || lowerName.endsWith("_code") || lowerName.endsWith("_key")) return "IDENTIFIER";
        return "ATTRIBUTE";
    }

    private static Map<String, Object> maskedSample(Map<String, Object> row, List<FieldProfile> fields, Set<String> maskedColumns) {
        Set<String> sensitive = fields.stream()
            .filter(FieldProfile::sensitive)
            .map(field -> field.name().toLowerCase(Locale.ROOT))
            .collect(java.util.stream.Collectors.toSet());
        Map<String, Object> result = new LinkedHashMap<>();
        row.forEach((key, value) -> {
            String keyLower = key == null ? "" : key.toLowerCase(Locale.ROOT);
            if (maskedColumns.contains(keyLower)) {
                result.put(key, "••••");
            } else if (sensitive.contains(keyLower) && value != null) {
                result.put(key, "••••");
            } else {
                result.put(key, value);
            }
        });
        return java.util.Collections.unmodifiableMap(result);
    }

    private List<FieldProfile> readFieldProfiles(String value) throws SQLException {
        try {
            return json.readValue(value, new TypeReference<List<FieldProfile>>() {});
        } catch (Exception error) {
            throw new SQLException("Unable to read field profile JSON", error);
        }
    }

    private static String schemaType(JsonNode schema) {
        if (!schema.path("type").isTextual() || schema.path("type").asText().isBlank()
            || schema.has("oneOf") || schema.has("anyOf") || schema.has("allOf") || schema.has("not") || schema.has("$ref")) return "UNKNOWN";
        String type = schema.path("type").asText();
        String format = schema.path("format").asText();
        return format.isBlank() ? type : type + ":" + format;
    }

    private static String jsonType(JsonNode value) {
        if (value.isBoolean()) return "boolean";
        if (value.isIntegralNumber()) return "integer";
        if (value.isNumber()) return "number";
        return "string";
    }

    private static org.apache.jena.rdf.model.Resource datatype(Model model, String type) {
        if (type == null) return XSD.xstring;
        return switch (type.split(":", 2)[0]) {
            case "integer" -> XSD.integer;
            case "number" -> XSD.xdouble;
            case "boolean" -> XSD.xboolean;
            default -> type.contains("date-time") ? XSD.dateTime : model.createResource(XSD.NS + "string");
        };
    }

    private static String localName(String value) {
        String cleaned = value == null ? "Entity" : value.replaceAll("[^A-Za-z0-9]+", " ").trim();
        if (cleaned.isBlank()) return "Entity";
        StringBuilder output = new StringBuilder();
        for (String part : cleaned.split(" +")) {
            if (part.isBlank()) continue;
            output.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        if (output.isEmpty() || Character.isDigit(output.charAt(0))) output.insert(0, "Field");
        return output.toString();
    }

    private static String text(JsonNode node, String field, String fallback) {
        return node != null && node.hasNonNull(field) && !node.get(field).asText().isBlank() ? node.get(field).asText() : fallback;
    }

    private static String fingerprint(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to fingerprint discovery source", error);
        }
    }

    private static java.time.OffsetDateTime offset(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AccessDeniedException(422, message);
    }

    private record DiscoveryPayload(
        String documentType,
        String title,
        String version,
        List<DiscoveredOperation> operations,
        List<DiscoveredField> fields
    ) {}
}
