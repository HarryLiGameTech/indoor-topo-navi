package com.e611.toponavi.web.cache;

import com.e611.toponavi.web.api.ApiException;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import compiler.CompilationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.util.function.SingletonSupplier;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** One in-flight compilation per key. The compiler pool is independent of Caffeine maintenance. */
final class CaffeineCompilationCache implements CompilationCache, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CaffeineCompilationCache.class);

    record CachedCompilation(CompilationResult result, int weightKiB, long idleNanos) {}

    private final AsyncCache<String, CachedCompilation> cache;
    private final CompilationCacheProperties properties;
    private final CompilationCacheMetrics metrics = new CompilationCacheMetrics();
    private final Supplier<DiskCompilationCache> disk = SingletonSupplier.of(() -> new DiskCompilationCache(metrics));
    private final ThreadPoolExecutor compilers;
    private final long waitNanos;
    private final int maxEntryKiB;

    CaffeineCompilationCache(CompilationCacheProperties properties) {
        this(properties, Caffeine.newBuilder());
    }

    CaffeineCompilationCache(CompilationCacheProperties properties, Caffeine<Object, Object> builder) {
        this.properties = properties;
        int budgetKiB = properties.budgetKiB(Runtime.getRuntime().maxMemory());
        maxEntryKiB = budgetKiB / 4;
        waitNanos = properties.waitTimeout().toNanos();
        cache = builder
                .recordStats()
                .maximumWeight(budgetKiB)
                .weigher((String hash, CachedCompilation entry) -> entry.weightKiB())
                .expireAfter(new CompilationCacheExpiry())
                .buildAsync();
        // Pending futures have no weight yet. Bound both active and queued source snapshots.
        int threads = properties.compilerThreads();
        compilers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(properties.queueCapacity()), new CustomizableThreadFactory("toponavi-compile-"));
        LOG.info("Compilation cache mode=caffeine budgetKiB={} maxEntryKiB={} workers={} queueCapacity={} "
                        + "idle={} commonIdle={} commonInstances={} persistentInstances={}",
                budgetKiB, maxEntryKiB, threads, properties.queueCapacity(), properties.expireAfterAccess(),
                properties.commonExpireAfterAccess(), properties.commonInstances().size(),
                properties.commonInstances().stream().filter(CommonCompilationInstance::persistToDisk).count());
    }

    @Override
    public CompilationResult getOrCompile(String buildingId, Map<String, String> files, Map<String, Object> params,
                                          Supplier<CompilationResult> compiler) {
        reportIfDue(System.nanoTime());
        var key = CompilationCacheKey.of(buildingId, files, params);
        CompletableFuture<CachedCompilation> future;
        try {
            future = cache.get(key.hash(), (hash, ignored) -> {
                var policy = properties.policyFor(buildingId, params);
                return CompletableFuture.supplyAsync(() -> load(key, policy, compiler), compilers);
            });
        } catch (RejectedExecutionException error) {
            metrics.rejections.increment();
            throw busy();
        }
        try {
            // A timeout belongs to this waiter only. Never cancel or time out the shared future.
            var entry = future.get(waitNanos, TimeUnit.NANOSECONDS);
            if (entry.weightKiB() > maxEntryKiB) cache.asMap().remove(key.hash(), future);
            return entry.result();
        } catch (TimeoutException error) {
            metrics.timeouts.increment();
            throw busy();
        } catch (InterruptedException error) {
            metrics.interruptions.increment();
            Thread.currentThread().interrupt();
            throw busy();
        } catch (ExecutionException error) {
            // A waiter may resume before Caffeine's failure cleanup. Leave a newer retry intact.
            cache.asMap().remove(key.hash(), future);
            if (error.getCause() instanceof RuntimeException failure) throw failure;
            if (error.getCause() instanceof Error failure) throw failure;
            throw new IllegalStateException("Unexpected compiler failure", error.getCause());
        }
    }

    void reportIfDue(long now) {
        if (metrics.reportDue(now)) metrics.report(cache.synchronous(), compilers);
    }

    private CachedCompilation load(CompilationCacheKey key, CompilationCacheProperties.InstancePolicy policy,
                                   Supplier<CompilationResult> compiler) {
        // Both disk I/O and compilation run once inside the shared load, before the graph is published.
        CompilationResult result = policy.persistToDisk() ? disk.get().getOrCompile(key, compiler) : compiler.get();
        try {
            int weight = CompilationResultWeigher.estimateKiB(result, key.inputBytes());
            if (weight <= maxEntryKiB) return new CachedCompilation(result, weight, policy.idleNanos());
        } catch (RuntimeException error) {
            LOG.warn("Could not weigh compilation result, skipping admission", error);
        }
        // Exceed the entire budget so Caffeine also evicts this result if every waiter timed out.
        metrics.admissionSkips.increment();
        return new CachedCompilation(result, Integer.MAX_VALUE, policy.idleNanos());
    }

    private static ApiException busy() {
        return new ApiException(503, "COMPILATION_BUSY", "Building compilation is busy. Please retry later.");
    }

    @Override
    public void close() {
        compilers.shutdown();
    }
}
