package com.e611.toponavi.web.cache;

import compiler.CompilationResult;

import java.util.Map;
import java.util.function.Supplier;

/** Caches successful compilations of stored buildings. Callers treat the returned graph as read-only. */
@FunctionalInterface
public interface CompilationCache {
    /**
     * The supplier must compile the same source snapshot and resolved parameters used for lookup.
     * It runs only on a miss. Compilation errors propagate to the caller and are never cached.
     */
    CompilationResult getOrCompile(String buildingId, Map<String, String> files, Map<String, Object> params,
                                   Supplier<CompilationResult> compiler);
}
