package com.e611.toponavi.web.cache;

import api.TopoNaviService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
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
            assertEquals(Duration.ofDays(7), properties.commonExpireAfterAccess());
            assertTrue(properties.commonInstances().isEmpty());
        });
    }

    private ApplicationContextRunner withCacheYaml(String settings) throws IOException {
        String yaml = "toponavi.compilation-cache:\n  mode: caffeine\n" + settings.indent(2);
        var resource = new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8));
        var source = new YamlPropertySourceLoader().load("cache", resource).get(0);
        return runner.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(source));
    }

    @Test
    void matchesOnlyTheExactBuildingAndCompleteTypedParametersFromYaml() throws IOException {
        withCacheYaml("""
                common-expire-after-access: 2d
                common-instances:
                  - building-id: Hall.1
                    user-params: {haveCard: false, id: 0, cost: 1.0, label_A: "false"}
                  - building-id: Hall.1
                    user-params: {haveCard: true, id: 0, cost: 1.0, label_A: "false"}
                  - building-id: Lobby
                """).run(context -> {
            var expiry = new CompilationCacheExpiry(context.getBean(CompilationCacheProperties.class));
            long common = Duration.ofDays(2).toNanos();
            long ordinary = Duration.ofMinutes(30).toNanos();
            var params = Map.<String, Object>of("id", 0L, "cost", 1.0, "label_A", "false", "haveCard", false);
            assertEquals(common, expiry.idleNanosFor("Hall.1", params));
            assertEquals(common, expiry.idleNanosFor("Hall.1", Map.of(
                    "haveCard", true, "id", 0L, "cost", 1.0, "label_A", "false")));
            assertEquals(common, expiry.idleNanosFor("Lobby", Map.of()));
            assertEquals(ordinary, expiry.idleNanosFor("Lobby", params));
            assertEquals(ordinary, expiry.idleNanosFor("hall.1", params));
            assertEquals(ordinary, expiry.idleNanosFor("Hall.1", Map.of("haveCard", false)));
            for (var mismatch : Map.<String, Object>of("id", 0.0, "cost", 1L, "haveCard", "false",
                    "label_A", false, "extra", 1L).entrySet()) {
                var changed = new HashMap<>(params);
                changed.put(mismatch.getKey(), mismatch.getValue());
                assertEquals(ordinary, expiry.idleNanosFor("Hall.1", changed), mismatch.getKey());
            }
        });
    }

    @Test
    void bracketedYamlKeysPreserveNamesThatSpringOtherwiseTreatsAsAliases() throws IOException {
        withCacheYaml("""
                common-instances:
                  - building-id: lab
                    user-params: {"[id]": 1, "[ID]": 2, "[i_d]": 3}
                """).run(context -> {
            var instances = context.getBean(CompilationCacheProperties.class).commonInstances();
            assertEquals(Map.of("id", 1L, "ID", 2L, "i_d", 3L), instances.get(0).userParams());
        });
    }

    @Test
    void rejectsMalformedOrDuplicateInstancesAtStartup() throws IOException {
        for (String instances : List.of(
                "[{user-params: {id: 1}}]",
                "[{building-id: 'hall*'}]",
                "[{building-id: hall, user-param: {id: 1}}]",
                "[{building-id: hall, user-params: {bad-name: 1}}]",
                "[{building-id: hall, user-params: {id: [1, 2]}}]",
                "[{building-id: hall, user-params: {cost: .inf}}]",
                "[{building-id: hall, user-params: {id: 9223372036854775808}}]",
                "[{building-id: hall, user-params: {id: 1}}, {building-id: hall, user-params: {id: 1}}]")) {
            withCacheYaml("common-instances: " + instances)
                    .run(context -> assertNotNull(context.getStartupFailure(), instances));
        }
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
                "expire-after-access=0s", "common-expire-after-access=-1d", "compiler-threads=0",
                "queue-capacity=0", "wait-timeout=-1s"}) {
            runner.withPropertyValues("toponavi.compilation-cache." + property)
                    .run(context -> assertNotNull(context.getStartupFailure(), property));
        }
    }
}
