package com.e611.toponavi.web.cache;

import com.e611.toponavi.web.cache.CaffeineCompilationCache.CachedCompilation;
import com.github.benmanes.caffeine.cache.Expiry;

/** Every hit renews the idle window selected at load time without retaining the request. */
final class CompilationCacheExpiry implements Expiry<String, CachedCompilation> {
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
