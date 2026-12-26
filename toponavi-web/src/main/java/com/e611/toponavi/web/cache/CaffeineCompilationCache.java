package com.e611.toponavi.web.cache;

import com.e611.toponavi.web.api.ApiException;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import compiler.CompilationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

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
    private final CompilationCacheExpiry expiry;
    private final ThreadPoolExecutor compilers;
    private final long waitNanos;
    private final int maxEntryKiB;

    CaffeineCompilationCache(CompilationCacheProperties properties) {
        this(properties, Caffeine.newBuilder());
    }

    CaffeineCompilationCache(CompilationCacheProperties properties, Caffeine<Object, Object> builder) {
        int budgetKiB = properties.budgetKiB(Runtime.getRuntime().maxMemory());
        maxEntryKiB = budgetKiB / 4;
        waitNanos = properties.waitTimeout().toNanos();
        expiry = new CompilationCacheExpiry(properties);
        cache = builder
                .maximumWeight(budgetKiB)
                .weigher((String hash, CachedCompilation entry) -> entry.weightKiB())
                .expireAfter(expiry)
                .buildAsync();
        // Pending futures have no weight yet. Bound both active and queued source snapshots.
        int threads = properties.compilerThreads();
        compilers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(properties.queueCapacity()), new CustomizableThreadFactory("toponavi-compile-"));
    }

    @Override
    public CompilationResult getOrCompile(String buildingId, Map<String, String> files, Map<String, Object> params,
                                          Supplier<CompilationResult> compiler) {
        var key = CompilationCacheKey.of(buildingId, files, params);
        CompletableFuture<CachedCompilation> future;
        try {
            future = cache.get(key.hash(), (hash, ignored) -> {
                long idleNanos = expiry.idleNanosFor(buildingId, params);
                return CompletableFuture.supplyAsync(() -> compile(compiler, key.inputBytes(), idleNanos), compilers);
            });
        } catch (RejectedExecutionException error) {
            throw busy();
        }
        try {
            // A timeout belongs to this waiter only. Never cancel or time out the shared future.
            var entry = future.get(waitNanos, TimeUnit.NANOSECONDS);
            if (entry.weightKiB() > maxEntryKiB) cache.asMap().remove(key.hash(), future);
            return entry.result();
        } catch (TimeoutException error) {
            throw busy();
        } catch (InterruptedException error) {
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

    private CachedCompilation compile(Supplier<CompilationResult> compiler, long inputBytes, long idleNanos) {
        CompilationResult result = compiler.get();
        try {
            int weight = CompilationResultWeigher.estimateKiB(result, inputBytes);
            if (weight <= maxEntryKiB) return new CachedCompilation(result, weight, idleNanos);
        } catch (RuntimeException error) {
            LOG.warn("Could not weigh compilation result, skipping admission", error);
        }
        // Exceed the entire budget so Caffeine also evicts this result if every waiter timed out.
        return new CachedCompilation(result, Integer.MAX_VALUE, idleNanos);
    }

    private static ApiException busy() {
        return new ApiException(503, "COMPILATION_BUSY", "Building compilation is busy. Please retry later.");
    }

    @Override
    public void close() {
        compilers.shutdown();
    }
}
