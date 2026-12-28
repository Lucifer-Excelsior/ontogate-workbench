// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.lang.reflect.Array;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import io.ontogate.ontology.security.AccessDeniedException;

/**
 * Rejects NUL ({@code \u0000}) characters across all decoded JSON request bodies
 * before persistence so PostgreSQL TEXT/VARCHAR/JSONB columns never fail with SQLSTATE 22P05/22021.
 */
@RestControllerAdvice
public class NullByteRejectingBodyAdvice extends RequestBodyAdviceAdapter {
    private static final int MAX_NESTING_DEPTH = 64;

    @Override
    public boolean supports(
        MethodParameter methodParameter,
        Type targetType,
        Class<? extends HttpMessageConverter<?>> converterType
    ) {
        return true;
    }

    @Override
    public Object afterBodyRead(
        Object body,
        HttpInputMessage inputMessage,
        MethodParameter parameter,
        Type targetType,
        Class<? extends HttpMessageConverter<?>> converterType
    ) {
        if (containsNullByte(body, Collections.newSetFromMap(new IdentityHashMap<>()), 0)) {
            throw new AccessDeniedException(422, "Request payload must not contain NUL (\\u0000) characters");
        }
        return body;
    }

    private static boolean containsNullByte(Object value, Set<Object> visited, int depth) {
        if (value == null) return false;
        if (depth > MAX_NESTING_DEPTH) {
            throw new AccessDeniedException(422, "JSON request payload exceeds maximum nesting depth of 64");
        }
        if (value instanceof CharSequence text) {
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\0') return true;
            }
            return false;
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof Enum<?>) {
            return false;
        }
        if (!visited.add(value)) return false;
        if (value instanceof JsonNode node) {
            return jsonNodeContainsNullByte(node, depth + 1);
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (containsNullByte(entry.getKey(), visited, depth + 1)
                    || containsNullByte(entry.getValue(), visited, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (containsNullByte(item, visited, depth + 1)) return true;
            }
            return false;
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            if (type.getComponentType().isPrimitive()) return false;
            int len = Array.getLength(value);
            for (int i = 0; i < len; i++) {
                if (containsNullByte(Array.get(value, i), visited, depth + 1)) return true;
            }
            return false;
        }
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                Object fieldVal;
                try {
                    fieldVal = component.getAccessor().invoke(value);
                } catch (ReflectiveOperationException ignored) {
                    // Ignore inaccessible component
                    continue;
                }
                if (containsNullByte(fieldVal, visited, depth + 1)) return true;
            }
        }
        return false;
    }

    private static boolean jsonNodeContainsNullByte(JsonNode node, int depth) {
        if (node == null) return false;
        if (depth > MAX_NESTING_DEPTH) {
            throw new AccessDeniedException(422, "JSON request payload exceeds maximum nesting depth of 64");
        }
        if (node.isTextual()) {
            return node.asText("").indexOf('\0') >= 0;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (entry.getKey().indexOf('\0') >= 0 || jsonNodeContainsNullByte(entry.getValue(), depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                if (jsonNodeContainsNullByte(child, depth + 1)) return true;
            }
        }
        return false;
    }
}
