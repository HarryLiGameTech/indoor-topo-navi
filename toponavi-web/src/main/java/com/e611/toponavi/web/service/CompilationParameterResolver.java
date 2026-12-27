package com.e611.toponavi.web.service;

import com.e611.toponavi.web.api.ApiException;
import compiler.ElevatorConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks request {@code userParams} against root declarations and optional native inputs, converting them to
 * the typed values the compiler expects. It is independent of where the sources came from, so stored-building
 * computation and request-supplied validation share exactly the same coercion and error rules.
 */
@Component
public class CompilationParameterResolver {

    public Map<String, Object> resolve(JsonNode inspection, JsonNode userParams) {
        Map<String, String> declared = new LinkedHashMap<>();
        inspection.path("parameters").forEach(param -> declared.put(param.path("name").asText(), param.path("type").asText()));
        List<String> missing = declared.keySet().stream().filter(name -> !userParams.has(name)).toList();
        Map<String, String> invalid = new LinkedHashMap<>();
        Map<String, Object> result = new LinkedHashMap<>();
        userParams.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode value = entry.getValue();
            var nativeType = ElevatorConstraints.userType(name);
            String type = declared.getOrDefault(name, nativeType.getOrElse(() -> null));
            if (type == null) {
                invalid.put(name, "Unknown parameter");
                return;
            }
            // A declared Int stays integral. Undeclared Numeric inputs retain their JSON number type.
            String target = type.equals("Numeric") ? (value.isIntegralNumber() ? "Int" : "Float") : type;
            Object converted = switch (target) {
                case "Bool" -> value.isBoolean() ? value.booleanValue() : null;
                case "Int" -> value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null;
                case "Float" -> value.isNumber() && Double.isFinite(value.doubleValue()) ? value.doubleValue() : null;
                case "String" -> value.isTextual() ? value.textValue() : null;
                default -> null;
            };
            if (converted == null) invalid.put(name, "Expected " + type);
            else if (nativeType.isDefined() && !ElevatorConstraints.validRange(name, value.doubleValue()))
                invalid.put(name, "Outside the permitted range for " + name);
            else result.put(name, converted);
        });
        if (!missing.isEmpty() || !invalid.isEmpty()) throw new ApiException(400, "INVALID_USER_PARAMS",
                "Provide the required inputs and valid compilation parameters.", Map.of("missing", missing, "invalid", invalid));
        return result;
    }
}
