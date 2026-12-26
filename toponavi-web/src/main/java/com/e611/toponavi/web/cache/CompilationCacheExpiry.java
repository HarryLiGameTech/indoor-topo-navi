package com.e611.toponavi.web.cache;

import com.e611.toponavi.web.cache.CaffeineCompilationCache.CachedCompilation;
import com.github.benmanes.caffeine.cache.Expiry;

import java.util.Map;

/** Choose the idle window once per load. Every hit renews it without retaining the request. */
record CompilationCacheExpiry(CompilationCacheProperties properties) implements Expiry<String, CachedCompilation> {
    long idleNanosFor(String buildingId, Map<String, Object> params) {
        for (var instance : properties.commonInstances()) {
            if (instance.matches(buildingId, params)) return properties.commonExpireAfterAccess().toNanos();
        }
        return properties.expireAfterAccess().toNanos();
    }

    @Override
    public long expireAfterCreate(String key, CachedCompilation value, long currentTime) {
        return value.idleNanos();
    }

    @Override
    public long expireAfterUpdate(String key, CachedCompilation value, long currentTime, long currentDuration) {
        return value.idleNanos();
    }

    @Override
    public long expireAfterRead(String key, CachedCompilation value, long currentTime, long currentDuration) {
        return value.idleNanos();
    }
}
