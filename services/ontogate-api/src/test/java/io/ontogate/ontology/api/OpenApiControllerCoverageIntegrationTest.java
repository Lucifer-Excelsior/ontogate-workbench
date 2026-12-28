// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

@SpringBootTest(properties = "ontology.platform.dataset-directory=target/test-data/openapi-controller-coverage-${random.uuid}")
@ActiveProfiles("test")
class OpenApiControllerCoverageIntegrationTest {
    private static final Set<String> HTTP_OPERATIONS = Set.of("get", "post", "put", "patch", "delete", "head", "options", "trace");
    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4E00-\\u9FFF\\u3000-\\u303F\\uFF00-\\uFFEF]");

    @Autowired RequestMappingHandlerMapping handlerMappings;

    @Test
    void runtimeControllerOperationsAndPublishedOpenApiAreBidirectionallyAlignedWithFull2xxSchemas() throws Exception {
        Path contractPath = Path.of("../../contracts/platform-api.openapi.yaml");
        if (!Files.exists(contractPath)) contractPath = Path.of("contracts/platform-api.openapi.yaml");
        String rawContract = Files.readString(contractPath);
        assertThat(CJK_PATTERN.matcher(rawContract).find())
            .as("OpenAPI contract must be 100% English without CJK characters")
            .isFalse();
        assertThat(rawContract).doesNotContain("nullable: true");

        JsonNode contract = new ObjectMapper(new YAMLFactory()).readTree(rawContract);
        assertThat(contract.path("openapi").asText()).isEqualTo("3.1.0");
        JsonNode componentSchemas = contract.path("components").path("schemas");
        JsonNode componentResponses = contract.path("components").path("responses");

        Map<String, Set<String>> runtime = new LinkedHashMap<>();
        for (Map.Entry<RequestMappingInfo, org.springframework.web.method.HandlerMethod> entry
                : handlerMappings.getHandlerMethods().entrySet()) {
            Class<?> beanType = entry.getValue().getBeanType();
            if (!beanType.getPackageName().startsWith("io.ontogate.ontology.")) continue;
            Set<org.springframework.web.bind.annotation.RequestMethod> methods = entry.getKey().getMethodsCondition().getMethods();
            for (String pattern : entry.getKey().getPatternValues()) {
                if (!pattern.startsWith("/api/v1")) continue;
                String publishedPath = pattern.substring("/api/v1".length());
                if (publishedPath.isEmpty()) publishedPath = "/";
                for (org.springframework.web.bind.annotation.RequestMethod method : methods) {
                    runtime.computeIfAbsent(publishedPath, ignored -> new LinkedHashSet<>())
                        .add(method.name().toLowerCase(Locale.ROOT));
                }
            }
        }

        Map<String, Set<String>> published = new LinkedHashMap<>();
        Set<String> operationIds = new LinkedHashSet<>();
        List<String> missing2xxSchemas = new ArrayList<>();
        List<String> missing4xxSchemas = new ArrayList<>();
        List<String> missingDocs = new ArrayList<>();
        List<String> brokenRefs = new ArrayList<>();
        Set<String> referencedSchemas = new LinkedHashSet<>();
        Set<String> referencedParameters = new LinkedHashSet<>();
        Set<String> referencedResponses = new LinkedHashSet<>();

        contract.path("paths").properties().forEach(pathEntry -> {
            Set<String> methods = new LinkedHashSet<>();
            pathEntry.getValue().properties().forEach(operation -> {
                if (!HTTP_OPERATIONS.contains(operation.getKey())) return;
                methods.add(operation.getKey());
                String opLabel = operation.getKey().toUpperCase(Locale.ROOT) + " " + pathEntry.getKey();
                String operationId = operation.getValue().path("operationId").asText();
                assertThat(operationId).as(opLabel).isNotBlank();
                assertThat(operationIds.add(operationId)).as("duplicate operationId " + operationId).isTrue();
                if (operation.getValue().path("summary").asText().isBlank()
                    || operation.getValue().path("description").asText().isBlank()) {
                    missingDocs.add(opLabel);
                }

                JsonNode responses = operation.getValue().path("responses");
                List<Map.Entry<String, JsonNode>> twoXx = responses.properties().stream()
                    .filter(r -> r.getKey().startsWith("2"))
                    .toList();
                assertThat(twoXx).as(opLabel + " must declare at least one 2xx response").isNotEmpty();
                for (Map.Entry<String, JsonNode> respEntry : twoXx) {
                    if ("204".equals(respEntry.getKey())) continue;
                    JsonNode respNode = respEntry.getValue();
                    if (respNode.has("$ref")) {
                        String ref = respNode.get("$ref").asText();
                        String refName = ref.substring(ref.lastIndexOf('/') + 1);
                        respNode = componentResponses.path(refName);
                    }
                    JsonNode content = respNode.path("content");
                    boolean hasSchema = content.isObject() && content.properties().stream()
                        .anyMatch(mt -> mt.getValue().has("schema") && !mt.getValue().get("schema").isNull());
                    if (!hasSchema) {
                        missing2xxSchemas.add(opLabel + " (" + respEntry.getKey() + ")");
                    }
                }
                List<Map.Entry<String, JsonNode>> fourXx = responses.properties().stream()
                    .filter(r -> r.getKey().startsWith("4"))
                    .toList();
                for (Map.Entry<String, JsonNode> respEntry : fourXx) {
                    JsonNode respNode = respEntry.getValue();
                    if (respNode.has("$ref")) {
                        String ref = respNode.get("$ref").asText();
                        String refName = ref.substring(ref.lastIndexOf('/') + 1);
                        respNode = componentResponses.path(refName);
                    }
                    JsonNode problemSchema = respNode.path("content").path("application/problem+json").path("schema");
                    if (problemSchema.isMissingNode() || problemSchema.isNull()) {
                        missing4xxSchemas.add(opLabel + " (" + respEntry.getKey() + ")");
                    }
                }
            });
            published.put(pathEntry.getKey(), methods);
        });

        verifyAllSchemaRefsResolve(contract, componentSchemas, brokenRefs);
        collectComponentRefs(contract.path("paths"), referencedSchemas, referencedParameters, referencedResponses);
        collectComponentRefs(componentResponses, referencedSchemas, referencedParameters, referencedResponses);
        collectComponentRefs(contract.path("components").path("parameters"), referencedSchemas, referencedParameters, referencedResponses);
        boolean added = true;
        while (added) {
            added = false;
            for (String sname : List.copyOf(referencedSchemas)) {
                Set<String> nested = new LinkedHashSet<>();
                collectComponentRefs(componentSchemas.path(sname), nested, referencedParameters, referencedResponses);
                for (String n : nested) {
                    if (referencedSchemas.add(n)) added = true;
                }
            }
        }
        Set<String> unusedSchemas = new LinkedHashSet<>();
        componentSchemas.fieldNames().forEachRemaining(s -> {
            if (!referencedSchemas.contains(s)) unusedSchemas.add(s);
        });
        Set<String> unusedParams = new LinkedHashSet<>();
        contract.path("components").path("parameters").fieldNames().forEachRemaining(p -> {
            if (!referencedParameters.contains(p)) unusedParams.add(p);
        });

        assertThat(runtime).as("Spring MVC controller operations must exactly match the published OpenAPI contract")
            .isEqualTo(published);
        assertThat(missingDocs)
            .as("Every OpenAPI operation must declare non-blank summary and description")
            .isEmpty();
        assertThat(missing2xxSchemas)
            .as("Every non-204 2xx OpenAPI operation must declare a response schema")
            .isEmpty();
        assertThat(missing4xxSchemas)
            .as("Every 4xx OpenAPI response must declare an application/problem+json schema")
            .isEmpty();
        assertThat(brokenRefs)
            .as("Every #/components/schemas/* $ref must resolve in components.schemas")
            .isEmpty();
        assertThat(unusedSchemas)
            .as("Zero dead/unreferenced schemas in components.schemas")
            .isEmpty();
        assertThat(unusedParams)
            .as("Zero dead/unreferenced parameters in components.parameters")
            .isEmpty();

        List<String> modelProviders = new ArrayList<>();
        componentSchemas.at("/ModelConnection/properties/providerKind/enum").forEach(n -> modelProviders.add(n.asText()));
        assertThat(modelProviders).contains("OPENAI", "ANTHROPIC", "LOCAL_DETERMINISTIC", "OPENAI_COMPATIBLE");
    }

    private static void collectComponentRefs(
        JsonNode node, Set<String> schemas, Set<String> params, Set<String> responses
    ) {
        if (node == null || node.isNull()) return;
        if (node.isObject()) {
            if (node.has("$ref") && node.get("$ref").isTextual()) {
                String ref = node.get("$ref").asText();
                if (ref.startsWith("#/components/schemas/")) schemas.add(ref.substring("#/components/schemas/".length()));
                else if (ref.startsWith("#/components/parameters/")) params.add(ref.substring("#/components/parameters/".length()));
                else if (ref.startsWith("#/components/responses/")) responses.add(ref.substring("#/components/responses/".length()));
            }
            node.properties().forEach(e -> collectComponentRefs(e.getValue(), schemas, params, responses));
        } else if (node.isArray()) {
            node.forEach(item -> collectComponentRefs(item, schemas, params, responses));
        }
    }

    private static void verifyAllSchemaRefsResolve(JsonNode node, JsonNode componentSchemas, List<String> brokenRefs) {
        if (node == null || node.isNull()) return;
        if (node.isObject()) {
            if (node.has("$ref") && node.get("$ref").isTextual()) {
                String ref = node.get("$ref").asText();
                String prefix = "#/components/schemas/";
                if (ref.startsWith(prefix)) {
                    String target = ref.substring(prefix.length());
                    if (!componentSchemas.has(target)) {
                        brokenRefs.add(ref);
                    }
                }
            }
            node.properties().forEach(entry -> verifyAllSchemaRefsResolve(entry.getValue(), componentSchemas, brokenRefs));
        } else if (node.isArray()) {
            node.forEach(item -> verifyAllSchemaRefsResolve(item, componentSchemas, brokenRefs));
        }
    }
}
