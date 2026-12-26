package com.e611.toponavi.web.cache;

import com.e611.toponavi.web.project.ProjectStorageValidator;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** An exact policy match against the parameters already resolved for compilation. */
record CommonCompilationInstance(String buildingId, Map<String, Object> userParams,
                                 @DefaultValue("false") boolean persistToDisk) {
    private static final Pattern PARAMETER_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");

    CommonCompilationInstance {
        if (!ProjectStorageValidator.isValidBuildingId(buildingId))
            throw new IllegalArgumentException("Each common instance needs a valid building-id");
        var normalized = new HashMap<String, Object>();
        if (userParams != null) {
            userParams.forEach((name, value) -> {
                if (!PARAMETER_NAME.matcher(name).matches())
                    throw new IllegalArgumentException("Invalid common instance parameter name: " + name);
                normalized.put(name, normalize(name, value));
            });
        }
        userParams = Map.copyOf(normalized);
    }

    private static Object normalize(String name, Object value) {
        // YAML uses Integer for small integers. CompilationParameterResolver uses Long for every Int.
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        if (value instanceof Double number && Double.isFinite(number)) return number;
        if (value instanceof Boolean || value instanceof String) return value;
        throw new IllegalArgumentException("Expected a Bool, Int, finite Float or String for " + name);
    }

    boolean matches(String id, Map<String, Object> resolvedParams) {
        return buildingId.equals(id) && userParams.equals(resolvedParams);
    }
}
