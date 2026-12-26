package com.e611.toponavi.web.cache;

import com.github.benmanes.caffeine.cache.Cache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Cumulative per-cache counters. Report on traffic without a scheduler or any request identifiers. */
final class CompilationCacheMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(CompilationCacheMetrics.class);
    private static final long INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final AtomicLong lastReport = new AtomicLong(System.nanoTime());
    final LongAdder diskHits = new LongAdder();
    final LongAdder diskMisses = new LongAdder();
    final LongAdder diskWriteFailures = new LongAdder();
    final LongAdder admissionSkips = new LongAdder();
    final LongAdder rejections = new LongAdder();
    final LongAdder timeouts = new LongAdder();
    final LongAdder interruptions = new LongAdder();

    boolean reportDue(long now) {
        long previous = lastReport.get();
        return now - previous >= INTERVAL_NANOS && LOG.isInfoEnabled() && lastReport.compareAndSet(previous, now);
    }

    void report(Cache<?, ?> memory, ThreadPoolExecutor workers) {
        var stats = memory.stats();
        var eviction = memory.policy().eviction().orElseThrow();
        LOG.info("Compilation cache mode=caffeine hits={} misses={} loadSuccesses={} loadFailures={} "
                        + "avgLoadMicros={} evictions={} entries={} weightedKiB={} budgetKiB={} admissionSkips={} "
                        + "diskHits={} diskMisses={} diskWriteFailures={} active={} queued={} "
                        + "rejections={} timeouts={} interruptions={}",
                stats.hitCount(), stats.missCount(), stats.loadSuccessCount(), stats.loadFailureCount(),
                (long) (stats.averageLoadPenalty() / 1000), stats.evictionCount(), memory.estimatedSize(),
                eviction.weightedSize().orElseThrow(), eviction.getMaximum(), admissionSkips.sum(),
                diskHits.sum(), diskMisses.sum(), diskWriteFailures.sum(), workers.getActiveCount(),
                workers.getQueue().size(), rejections.sum(), timeouts.sum(), interruptions.sum());
    }

    void reportDisk() {
        LOG.info("Compilation cache mode=disk diskHits={} diskMisses={} diskWriteFailures={}",
                diskHits.sum(), diskMisses.sum(), diskWriteFailures.sum());
    }
}
