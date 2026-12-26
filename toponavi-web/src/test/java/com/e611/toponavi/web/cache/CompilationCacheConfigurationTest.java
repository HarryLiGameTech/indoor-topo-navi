package com.e611.toponavi.web.cache;

import api.TopoNaviService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CompilationCacheConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CompilationCacheConfiguration.class);

    @Test
    void defaultsToDiskAndCapsTheMemoryBudgetAtOneEighthOfTheHeapOr256MiB(@TempDir Path home) {
        runner.withSystemProperties("user.home=" + home).run(context -> {
            assertInstanceOf(DiskCompilationCache.class, context.getBean(CompilationCache.class));
            assertTrue(Files.isDirectory(home.resolve(".toponavi-cache")));
            var properties = context.getBean(CompilationCacheProperties.class);
            assertEquals(64 * 1024, properties.budgetKiB(512L << 20));
            assertEquals(256 * 1024, properties.budgetKiB(4L << 30));
            assertEquals(Duration.ofMinutes(30), properties.expireAfterAccess());
        });
    }

    @Test
    void optInUsesOneMemoryCacheAndClosesItsWorkerWithTheContext(@TempDir Path home) throws Exception {
        var thread = new AtomicReference<Thread>();
        runner.withSystemProperties("user.home=" + home).withPropertyValues(
                "toponavi.compilation-cache.mode=caffeine",
                "toponavi.compilation-cache.maximum-weight=8MB",
                "toponavi.compilation-cache.expire-after-access=5m").run(context -> {
            var properties = context.getBean(CompilationCacheProperties.class);
            assertEquals(8192, properties.budgetKiB(512L << 20));
            assertEquals(Duration.ofMinutes(5), properties.expireAfterAccess());
            var cache = assertInstanceOf(CaffeineCompilationCache.class, context.getBean(CompilationCache.class));
            var files = Map.of("configuration", "building-includes {}");
            var first = cache.getOrCompile("hall", files, Map.of(), () -> {
                thread.set(Thread.currentThread());
                return TopoNaviService.compile(files);
            });
            assertSame(first, cache.getOrCompile("hall", files, Map.of(), () -> fail("Expected a memory hit")));
            assertFalse(Files.exists(home.resolve(".toponavi-cache")));
        });
        assertNotSame(Thread.currentThread(), thread.get());
        thread.get().join(5_000);
        assertFalse(thread.get().isAlive());
    }

    @Test
    void disabledModeAlwaysInvokesTheCompilerAndNeverTouchesDisk(@TempDir Path home) {
        runner.withSystemProperties("user.home=" + home)
                .withPropertyValues("toponavi.compilation-cache.enabled=false").run(context -> {
            var cache = context.getBean(CompilationCache.class);
            var calls = new AtomicInteger();
            var files = Map.of("configuration", "building-includes {}");
            for (int i = 0; i < 2; i++) {
                cache.getOrCompile("hall", files, Map.of(), () -> {
                    calls.incrementAndGet();
                    return TopoNaviService.compile(files);
                });
            }
            assertEquals(2, calls.get());
            assertFalse(Files.exists(home.resolve(".toponavi-cache")));
        });
    }

    @Test
    void rejectsInvalidLimitsAtStartup() {
        for (String property : new String[]{"maximum-heap-ratio=0", "maximum-heap-ratio=1.1", "maximum-weight=0",
                "expire-after-access=0s", "compiler-threads=0", "queue-capacity=0", "wait-timeout=-1s"}) {
            runner.withPropertyValues("toponavi.compilation-cache." + property)
                    .run(context -> assertNotNull(context.getStartupFailure(), property));
        }
    }
}
