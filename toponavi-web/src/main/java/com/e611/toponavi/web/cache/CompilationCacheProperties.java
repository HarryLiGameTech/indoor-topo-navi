package com.e611.toponavi.web.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;

@ConfigurationProperties(prefix = "toponavi.compilation-cache", ignoreUnknownFields = false)
record CompilationCacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("disk") Mode mode,
        @DefaultValue("256MB") DataSize maximumWeight,
        @DefaultValue("0.125") double maximumHeapRatio,
        @DefaultValue("30m") Duration expireAfterAccess,
        @DefaultValue("7d") Duration commonExpireAfterAccess,
        List<CommonCompilationInstance> commonInstances,
        @DefaultValue("2") int compilerThreads,
        @DefaultValue("4") int queueCapacity,
        @DefaultValue("30s") Duration waitTimeout) {

    enum Mode { DISK, CAFFEINE }

    CompilationCacheProperties {
        if (maximumWeight.toKilobytes() < 1 || maximumWeight.toKilobytes() >= Integer.MAX_VALUE)
            throw new IllegalArgumentException("maximum-weight must be positive and fit below Integer.MAX_VALUE KiB");
        if (!(maximumHeapRatio > 0 && maximumHeapRatio <= 1))
            throw new IllegalArgumentException("maximum-heap-ratio must be in (0, 1]");
        if (compilerThreads < 1 || queueCapacity < 1)
            throw new IllegalArgumentException("compiler-threads and queue-capacity must be positive");
        if (expireAfterAccess.toNanos() <= 0 || commonExpireAfterAccess.toNanos() <= 0 || waitTimeout.toNanos() <= 0)
            throw new IllegalArgumentException("expire-after-access, common-expire-after-access and wait-timeout must be positive");
        commonInstances = commonInstances == null ? List.of() : List.copyOf(commonInstances);
        if (new HashSet<>(commonInstances).size() != commonInstances.size())
            throw new IllegalArgumentException("Duplicate building-id and user-params in common-instances");
    }

    int budgetKiB(long maxHeapBytes) {
        return (int) Math.min(maximumWeight.toKilobytes(), (long) (maxHeapBytes * maximumHeapRatio) / 1024);
    }
}
