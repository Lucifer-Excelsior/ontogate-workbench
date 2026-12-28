// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.ConnectorModels.MaskingRule;
import static io.ontogate.ontology.solution.QueryOutputModels.*;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.ontogate.ontology.security.AccessDeniedException;

public final class QueryOutputProjectionValidator {
    public enum SourceKind { HTTP, DATABASE }

    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern COLUMN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_.~-]{0,127}");
    private static final Pattern CREDENTIAL = Pattern.compile("(?i).*(password|token|secret|credential|authorization|api[_-]?key).*");
    private static final Set<String> TYPES = Set.of("STRING", "INTEGER", "DECIMAL", "BOOLEAN", "DATE", "DATETIME");
    private static final Set<String> VERSION_TYPES = Set.of("STRING", "INTEGER", "DECIMAL", "DATETIME");
    private static final ObjectMapper STRICT = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final ObjectMapper TREE = new ObjectMapper();

    private QueryOutputProjectionValidator() {}

    public static OutputProjection read(String raw, SourceKind kind, List<MaskingRule> masks) {
        if (raw == null) return null;
        try {
            return normalize(convert(STRICT.readTree(raw)), kind, masks);
        } catch (AccessDeniedException e) {
            throw e;
        } catch (Exception e) {
            throw invalid("Invalid stored output projection");
        }
    }

    private static OutputProjection convert(JsonNode root) {
        require(root != null && root.isObject(), "Output projection must be an object");
        JsonNode version = root.get("contractVersion");
        require(version != null && version.isIntegralNumber() && version.canConvertToInt() && version.intValue() == 1,
            "Output projection contractVersion must be integer literal 1");
        JsonNode fields = root.get("fields");
        require(fields != null && fields.isArray(), "Output projection fields must be an array");
        for (JsonNode field : fields) {
            require(field != null && field.isObject(), "Output projection fields must contain objects");
            for (String key : List.of("key", "source", "type", "propertyIri")) text(field, key);
            for (String key : List.of("nullable", "sensitive")) bool(field, key);
            JsonNode purposes = field.get("purpose");
            require(purposes != null && purposes.isArray(), "Output field purpose must be an array");
            for (JsonNode purpose : purposes) require(purpose != null && purpose.isTextual(), "Output field purpose entries must be strings");
        }
        JsonNode identity = root.get("identity");
        require(identity != null && identity.isObject(), "Output identity must be an object");
        text(identity, "classIri");
        JsonNode keys = identity.get("fieldKeys");
        require(keys != null && keys.isArray(), "Output identity fieldKeys must be an array");
        for (JsonNode key : keys) require(key != null && key.isTextual(), "Output identity fieldKeys entries must be strings");
        JsonNode objectVersion = root.get("objectVersion");
        if (objectVersion != null && !objectVersion.isNull()) {
            require(objectVersion.isObject(), "objectVersion must be an object");
            text(objectVersion, "fieldKey");
            text(objectVersion, "mode");
        }
        try {
            return STRICT.treeToValue(root, OutputProjection.class);
        } catch (Exception e) {
            throw invalid("Invalid output projection members");
        }
    }

    private static void text(JsonNode object, String key) {
        JsonNode value = object.get(key);
        require(value != null && value.isTextual(), key + " must be a JSON string");
    }

    private static void bool(JsonNode object, String key) {
        JsonNode value = object.get(key);
        require(value != null && value.isBoolean(), key + " must be a JSON boolean");
    }

    public static OutputProjection normalize(OutputProjection projection, SourceKind kind, List<MaskingRule> masks) {
        if (projection == null) return null;
        require(kind != null, "Output projection source kind is required");
        require(projection.contractVersion() == 1, "Unsupported output projection contract");
        require(projection.fields() != null && projection.fields().size() >= 1 && projection.fields().size() <= 32,
            "Output projection requires 1-32 fields");
        Set<String> keys = new HashSet<>();
        Set<String> masked = new HashSet<>();
        for (MaskingRule mask : masks == null ? List.<MaskingRule>of() : masks) {
            if (mask != null && mask.column() != null) masked.add(mask.column().toLowerCase(Locale.ROOT));
        }
        List<OutputField> fields = new ArrayList<>();
        for (OutputField field : projection.fields()) {
            require(field != null && field.key() != null && KEY.matcher(field.key()).matches(), "Invalid output field key");
            require(keys.add(field.key()), "Duplicate output field key");
            require(field.type() != null && TYPES.contains(field.type()), "Unsupported output field type");
            require(field.nullable() != null && field.sensitive() != null, "Explicit nullable and sensitive flags are required");
            require(field.propertyIri() != null && absolute(field.propertyIri()), "Output property IRI must be absolute");
            require(!credential(field.key()) && !credential(field.propertyIri()), "Credential-like output fields are not allowed");
            require(field.source() != null && !credential(field.source()) && validSource(field.source(), kind), "Invalid output field source");
            require(field.purpose() != null && !field.purpose().isEmpty() && field.purpose().stream().allMatch(value -> value != null),
                "Output field purpose requires non-null entries");
            Set<String> purposes = new HashSet<>(field.purpose());
            require(purposes.size() == field.purpose().size() && Set.of("DISPLAY", "BIND").containsAll(purposes),
                "Output field purposes must be unique DISPLAY/BIND values");
            require(!field.sensitive() || !purposes.contains("BIND"), "Sensitive fields cannot be bound");
            require(!masked.contains(field.source().toLowerCase(Locale.ROOT)), "Masked fields cannot enter an output projection");
            fields.add(new OutputField(field.key(), field.source(), field.type(), field.nullable(), field.propertyIri(),
                List.of("DISPLAY", "BIND").stream().filter(purposes::contains).toList(), field.sensitive()));
        }
        require(projection.identity() != null && projection.identity().classIri() != null && absolute(projection.identity().classIri()),
            "Output identity class IRI must be absolute");
        require(projection.identity().fieldKeys() != null && !projection.identity().fieldKeys().isEmpty(), "Output identity fields are required");
        Set<String> identityKeys = new HashSet<>();
        for (String key : projection.identity().fieldKeys()) {
            require(key != null && identityKeys.add(key), "Duplicate output identity field");
            require(bindable(find(fields, key)), "Identity must reference non-null, non-sensitive BIND fields");
        }
        ObjectVersionProjection version = projection.objectVersion();
        if (version != null) {
            require("SOURCE_VERSION".equals(version.mode()) && bindable(find(fields, version.fieldKey())), "Invalid object version binding");
            require(VERSION_TYPES.contains(find(fields, version.fieldKey()).type()), "Unsupported object version type");
        }
        return new OutputProjection(1, List.copyOf(fields),
            new OutputIdentity(projection.identity().classIri(), List.copyOf(projection.identity().fieldKeys())), version);
    }

    private static OutputField find(List<OutputField> fields, String key) {
        return fields.stream().filter(field -> field.key().equals(key)).findFirst().orElse(null);
    }

    private static boolean bindable(OutputField field) {
        return field != null && !field.nullable() && !field.sensitive() && field.purpose().contains("BIND");
    }

    private static boolean validSource(String source, SourceKind kind) {
        if (kind == SourceKind.DATABASE) return COLUMN.matcher(source).matches();
        if (!source.startsWith("/") || source.length() > 500) return false;
        for (String segment : source.substring(1).split("/", -1)) {
            if (!SEGMENT.matcher(segment).matches() || segment.matches(".*~(?![01]).*")) return false;
        }
        return true;
    }

    private static boolean absolute(String value) {
        try { return URI.create(value).isAbsolute(); } catch (Exception e) { return false; }
    }

    private static boolean credential(String value) {
        return CREDENTIAL.matcher(value).matches();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw invalid(message);
    }

    private static AccessDeniedException invalid(String message) {
        return new AccessDeniedException(422, message);
    }

    public static final class StrictDeserializer extends JsonDeserializer<OutputProjection> {
        @Override
        public OutputProjection deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            boolean wasStrict = parser.isEnabled(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            try {
                return convert(TREE.readTree(parser));
            } finally {
                if (!wasStrict) parser.disable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            }
        }
    }
}
