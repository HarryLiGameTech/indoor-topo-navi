package com.e611.toponavi.web.cache;

import api.TopoNaviService;
import com.e611.toponavi.web.cache.CompilationCacheProperties.InstancePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
    void defaultsToCaffeineAndCapsTheMemoryBudgetAtOneEighthOfTheHeapOr256MiB(@TempDir Path home) {
        runner.withSystemProperties("user.home=" + home).run(context -> {
            assertInstanceOf(CaffeineCompilationCache.class, context.getBean(CompilationCache.class));
            assertFalse(Files.exists(home.resolve(".toponavi-cache")));
            var properties = context.getBean(CompilationCacheProperties.class);
            assertEquals(64 * 1024, properties.budgetKiB(512L << 20));
            assertEquals(256 * 1024, properties.budgetKiB(4L << 30));
            assertEquals(Duration.ofMinutes(30), properties.expireAfterAccess());
            assertEquals(Duration.ofDays(7), properties.commonExpireAfterAccess());
            assertTrue(properties.commonInstances().isEmpty());
        });
    }

    @Test
    void applicationYamlSupportsDiskRollbackAndDisablingBothCaches(@TempDir Path home) {
        var application = runner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withSystemProperties("user.home=" + home);
        var files = Map.of("configuration", "building-includes {}");
        application.run(context ->
                assertInstanceOf(CaffeineCompilationCache.class, context.getBean(CompilationCache.class)));
        var rollback = application.withPropertyValues("TOPONAVI_COMPILATION_CACHE_MODE=disk");
        rollback.withPropertyValues("TOPONAVI_COMPILATION_CACHE_ENABLED=false").run(context -> {
            var cache = context.getBean(CompilationCache.class);
            var first = cache.getOrCompile("hall", files, Map.of(), () -> TopoNaviService.compile(files));
            assertNotSame(first, cache.getOrCompile("hall", files, Map.of(), () -> TopoNaviService.compile(files)));
            assertFalse(Files.exists(home.resolve(".toponavi-cache")));
        });
        rollback.run(context -> {
            var disk = assertInstanceOf(DiskCompilationCache.class, context.getBean(CompilationCache.class));
            disk.getOrCompile("hall", files, Map.of(), () -> TopoNaviService.compile(files));
            disk.getOrCompile("hall", files, Map.of(), () -> fail("Expected a v3 disk hit"));
        });
    }

    private ApplicationContextRunner withCacheYaml(String settings) throws IOException {
        String yaml = "toponavi.compilation-cache:\n" + settings.indent(2);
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
                    persist-to-disk: true
                  - building-id: Hall.1
                    user-params: {haveCard: true, id: 0, cost: 1.0, label_A: "false"}
                    persist-to-disk: false
                  - building-id: Lobby
                """).run(context -> {
            var properties = context.getBean(CompilationCacheProperties.class);
            var persistent = new InstancePolicy(Duration.ofDays(2).toNanos(), true);
            var common = new InstancePolicy(Duration.ofDays(2).toNanos(), false);
            var ordinary = new InstancePolicy(Duration.ofMinutes(30).toNanos(), false);
            var params = Map.<String, Object>of("id", 0L, "cost", 1.0, "label_A", "false", "haveCard", false);
            assertEquals(persistent, properties.policyFor("Hall.1", params));
            assertEquals(common, properties.policyFor("Hall.1", Map.of(
                    "haveCard", true, "id", 0L, "cost", 1.0, "label_A", "false")));
            assertEquals(common, properties.policyFor("Lobby", Map.of()));
            assertEquals(ordinary, properties.policyFor("Lobby", params));
            assertEquals(ordinary, properties.policyFor("hall.1", params));
            assertEquals(ordinary, properties.policyFor("Hall.1", Map.of("haveCard", false)));
            for (var mismatch : Map.<String, Object>of("id", 0.0, "cost", 1L, "haveCard", "false",
                    "label_A", false, "extra", 1L).entrySet()) {
                var changed = new HashMap<>(params);
                changed.put(mismatch.getKey(), mismatch.getValue());
                assertEquals(ordinary, properties.policyFor("Hall.1", changed), mismatch.getKey());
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
                "[{building-id: hall, persist-to-disk: sometimes}]",
                "[{building-id: hall, persist-to-disk: true}, {building-id: hall, persist-to-disk: false}]",
                "[{building-id: hall, user-params: {id: 1}}, {building-id: hall, user-params: {id: 1}}]")) {
            withCacheYaml("common-instances: " + instances)
                    .run(context -> assertNotNull(context.getStartupFailure(), instances));
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void reportsAggregateMemoryAndDiskActivityAtMostOnceAMinute(@TempDir Path home, CapturedOutput output)
            throws IOException {
        withCacheYaml("""
                common-instances:
                  - building-id: private-building
                    persist-to-disk: true
                """).withSystemProperties("user.home=" + home).run(context -> {
            var cache = assertInstanceOf(CaffeineCompilationCache.class, context.getBean(CompilationCache.class));
            var disk = new DiskCompilationCache(home.resolve(".toponavi-cache"));
            var first = Map.of("configuration", "building-includes {}");
            var edited = Map.of("configuration", "building-includes {}\n");
            disk.getOrCompile("private-building", first, Map.of(), () -> TopoNaviService.compile(first));
            cache.getOrCompile("private-building", first, Map.of(), () -> fail("Expected a disk hit"));
            cache.getOrCompile("private-building", first, Map.of(), () -> fail("Expected a memory hit"));
            cache.getOrCompile("private-building", edited, Map.of(), () -> TopoNaviService.compile(edited));

            long now = System.nanoTime() + Duration.ofMinutes(1).toNanos();
            cache.reportIfDue(now);
            cache.reportIfDue(now + Duration.ofSeconds(59).toNanos());
            cache.reportIfDue(now + Duration.ofMinutes(1).toNanos());
            var reports = output.getAll().lines().filter(line -> line.contains("mode=caffeine hits=")).toList();
            assertEquals(2, reports.size());
            for (var report : reports) {
                assertTrue(report.contains("hits=1 misses=2"));
                assertTrue(report.contains("weightedKiB="));
                assertTrue(report.contains("diskHits=1 diskMisses=1 diskWriteFailures=0"));
                assertFalse(report.contains("private-building"));
            }
        });
    }

    @Test
    void onlySelectedVariantsSurviveACacheRestartAndSourceChangesStillMiss(@TempDir Path home) throws IOException {
        var application = withCacheYaml("""
                common-instances:
                  - building-id: hall
                    user-params: {seconds: 3}
                    persist-to-disk: true
                  - building-id: hall
                    user-params: {seconds: 4}
                """).withSystemProperties("user.home=" + home);
        var directory = home.resolve(".toponavi-cache");
        var files = Map.of("configuration", "building-includes {}", "root", "root Building(seconds: Int) {}");
        var selected = Map.<String, Object>of("seconds", 3L);
        var memoryOnly = List.of(Map.<String, Object>of("seconds", 4L), Map.<String, Object>of("seconds", 5L));
        var hash = CompilationCacheKey.of("hall", files, selected).hash();
        var initial = TopoNaviService.compile(files, selected);
        application.run(context -> {
            var cache = context.getBean(CompilationCache.class);
            for (var params : memoryOnly) {
                var graph = cache.getOrCompile("hall", files, params, () -> TopoNaviService.compile(files, params));
                assertSame(graph, cache.getOrCompile("hall", files, params, () -> fail("Expected a memory hit")));
            }
            assertFalse(Files.exists(directory));
            assertSame(initial, cache.getOrCompile("hall", files, selected, () -> initial));
            assertEquals(hash, Files.readString(directory.resolve(hash + ".meta")));
            assertTrue(Files.isRegularFile(directory.resolve(hash + ".ser")));
        });

        // Legacy disk mode may already have written files for variants now configured as memory-only.
        var disk = new DiskCompilationCache(directory);
        for (var params : memoryOnly)
            disk.getOrCompile("hall", files, params, () -> TopoNaviService.compile(files, params));
        application.run(context -> {
            var cache = context.getBean(CompilationCache.class);
            for (var params : memoryOnly) {
                var fresh = TopoNaviService.compile(files, params);
                assertSame(fresh, cache.getOrCompile("hall", files, params, () -> fresh));
            }
            var restored = cache.getOrCompile("hall", files, selected, () -> fail("Expected a disk hit"));
            assertNotSame(initial, restored);
            assertEquals(initial.graphSequence(), restored.graphSequence());
            assertSame(restored, cache.getOrCompile("hall", files, selected, () -> fail("Expected a memory hit")));

            var edited = new HashMap<>(files);
            edited.put("root", files.get("root") + "\n");
            var updated = TopoNaviService.compile(edited, selected);
            assertSame(updated, cache.getOrCompile("hall", edited, selected, () -> updated));
            disk.getOrCompile("hall", edited, selected, () -> fail("Expected the new v3 entry"));
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void diskPersistenceDoesNotOverrideTheMemoryAdmissionLimit(@TempDir Path home, CapturedOutput output) throws IOException {
        withCacheYaml("""
                maximum-weight: 256KB
                common-instances:
                  - building-id: hall
                    persist-to-disk: true
                """).withSystemProperties("user.home=" + home).run(context -> {
            var cache = assertInstanceOf(CaffeineCompilationCache.class, context.getBean(CompilationCache.class));
            var files = Map.of("configuration", "building-includes {}" + " ".repeat(6000));
            var initial = cache.getOrCompile("hall", files, Map.of(), () -> TopoNaviService.compile(files));
            var restored = cache.getOrCompile("hall", files, Map.of(), () -> fail("Expected a disk hit"));
            assertNotSame(initial, restored);
            assertNotSame(restored, cache.getOrCompile("hall", files, Map.of(), () -> fail("Expected a disk hit")));
            cache.reportIfDue(System.nanoTime() + Duration.ofMinutes(1).toNanos());
            assertTrue(output.getAll().contains("admissionSkips=3 diskHits=2 diskMisses=1"));
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedDiskWritesStillAllowMemoryHitsAndCompilerErrorsCanBeRetried(@TempDir Path home, CapturedOutput output)
            throws IOException {
        Files.createFile(home.resolve(".toponavi-cache"));
        withCacheYaml("""
                common-instances:
                  - building-id: hall
                    persist-to-disk: true
                """).withSystemProperties("user.home=" + home).run(context -> {
            var cache = assertInstanceOf(CaffeineCompilationCache.class, context.getBean(CompilationCache.class));
            var files = Map.of("configuration", "building-includes {}");
            var error = new IllegalArgumentException("invalid map");
            assertSame(error, assertThrows(IllegalArgumentException.class, () ->
                    cache.getOrCompile("hall", files, Map.of(), () -> { throw error; })));
            var compiled = cache.getOrCompile("hall", files, Map.of(), () -> TopoNaviService.compile(files));
            assertSame(compiled, cache.getOrCompile("hall", files, Map.of(), () -> fail("Expected a memory hit")));
            cache.reportIfDue(System.nanoTime() + Duration.ofMinutes(1).toNanos());
            assertTrue(output.getAll().contains("diskHits=0 diskMisses=2 diskWriteFailures=1"));
        });
    }

    @Test
    void defaultCacheReusesResultsAndClosesItsWorkerWithTheContext(@TempDir Path home) throws Exception {
        var thread = new AtomicReference<Thread>();
        runner.withSystemProperties("user.home=" + home).withPropertyValues(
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
    void disabledModeAlwaysInvokesTheCompilerAndNeverTouchesDisk(@TempDir Path home) throws IOException {
        withCacheYaml("""
                enabled: false
                common-instances:
                  - building-id: hall
                    persist-to-disk: true
                """).withSystemProperties("user.home=" + home).run(context -> {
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
