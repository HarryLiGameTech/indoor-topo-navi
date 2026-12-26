package com.e611.toponavi.web.cache;

import api.TopoNaviService;
import com.e611.toponavi.web.api.ApiException;
import com.e611.toponavi.web.project.InMemoryProjectStore;
import com.e611.toponavi.web.service.BuildingService;
import com.e611.toponavi.web.service.CompilationParameterResolver;
import com.e611.toponavi.web.service.NavigationApiService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import compiler.CompilationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class CaffeineCompilationCacheTest {
    private static final Map<String, String> FILES = Map.of(
            "configuration", "building-includes { submap Lobby }",
            "root", "root Building(seconds: Int) {}",
            "Lobby", """
                    topo-map Lobby() {
                      let params = {area = 1}
                      topo-node A
                      topo-node B
                      topo-node C
                      topo-node D
                      atomic-path [A <-> B] {cost = seconds}
                      atomic-path [B <-> C] {cost = seconds}
                      atomic-path [B <-> D] {cost = 2}
                      linear-path [A, B, C]
                      directional-arrow [B <- A] D RIGHT
                    }
                    """);
    private static final Map<String, Object> PARAMS = Map.of("seconds", 3L);
    private static final CompilationResult GRAPH = TopoNaviService.compile(FILES, PARAMS);

    // One worker, one queue slot, four minimum-size entries.
    private static CompilationCacheProperties settings(Duration timeout, CommonCompilationInstance... commonInstances) {
        return new CompilationCacheProperties(true, CompilationCacheProperties.Mode.CAFFEINE,
                DataSize.ofKilobytes(256), 0.125, Duration.ofMinutes(30), Duration.ofDays(7),
                List.of(commonInstances), 1, 1, timeout);
    }

    private static CaffeineCompilationCache cache() {
        return new CaffeineCompilationCache(settings(Duration.ofSeconds(10)));
    }

    @Test
    void concurrentRoutesShareOneColdCompilationAndKeepTheirOwnDirections() throws Exception {
        var mapper = new ObjectMapper();
        var store = new InMemoryProjectStore();
        store.put("hall", FILES);
        var resolver = new CompilationParameterResolver();
        var loads = new AtomicInteger();
        var shared = new AtomicReference<CompilationResult>();
        var callers = Executors.newFixedThreadPool(16);
        try (var cache = cache()) {
            CompilationCache counted = (id, files, params, compiler) -> {
                var result = cache.getOrCompile(id, files, params, () -> {
                    loads.incrementAndGet();
                    return compiler.get();
                });
                shared.compareAndSet(null, result);
                assertSame(shared.get(), result);
                return result;
            };
            var api = new NavigationApiService(new BuildingService(store, counted, resolver, mapper), mapper);
            var reference = new NavigationApiService(new BuildingService(store,
                    (id, files, params, compiler) -> GRAPH, resolver, mapper), mapper);
            var requests = List.of("A", "C").stream().map(start -> mapper.<JsonNode>valueToTree(Map.of(
                    "startNode", "Lobby::" + start, "endNode", "Lobby::D", "userParams", PARAMS))).toList();
            var expected = requests.stream().map(body -> reference.findRoute("hall", body)).toList();
            assertNotEquals(expected.get(0).path("steps"), expected.get(1).path("steps"));
            var start = new CyclicBarrier(16);
            var tasks = new ArrayList<Future<Void>>();
            for (int i = 0; i < 16; i++) {
                int index = i % 2;
                tasks.add(callers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    var response = api.findRoute("hall", requests.get(index).deepCopy());
                    assertEquals(expected.get(index), response);
                    response.withArray("steps").removeAll();
                    return null;
                }));
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
            assertEquals(1, loads.get());
            assertEquals(expected.get(0), api.findRoute("hall", requests.get(0)));
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void typedVariantsAreIsolatedAndCompilerErrorsCanBeRetried() {
        try (var cache = cache()) {
            var failure = new ApiException(500, "INVALID_BUILDING", "invalid map");
            assertSame(failure, assertThrows(ApiException.class, () ->
                    cache.getOrCompile("hall", FILES, PARAMS, () -> { throw failure; })));
            assertSame(GRAPH, cache.getOrCompile("hall", FILES, PARAMS, () -> GRAPH));
            var other = Map.<String, Object>of("seconds", 8L);
            var different = cache.getOrCompile("hall", FILES, other, () -> TopoNaviService.compile(FILES, other));
            assertNotSame(GRAPH, different);
            assertSame(GRAPH, cache.getOrCompile("hall", FILES, PARAMS, () -> fail("Expected the original variant")));
        }
    }

    @Test
    void chargesForSourceSizeOrExpandedGraphAndRoundsUpToKiB() {
        assertEquals(64, CompilationResultWeigher.estimateKiB(GRAPH, 1));
        assertEquals(71, CompilationResultWeigher.estimateKiB(GRAPH, 6000));
        assertEquals(Integer.MAX_VALUE, CompilationResultWeigher.estimateKiB(GRAPH, Long.MAX_VALUE));

        var lobby = new StringBuilder("topo-map Lobby() {\n let params = {area = 1}\n");
        for (int i = 0; i < 260; i++) lobby.append(" topo-node node_").append(i).append("\n");
        lobby.append(" atomic-path [node_0 <-> node_1] {cost = 1}\n");
        lobby.append(" linear-path [node_0, node_1, node_2]\n}\n");
        var expanded = TopoNaviService.compile(Map.of("configuration", FILES.get("configuration"),
                "root", "root Building() {}", "Lobby", lobby.toString()));
        // One submap, 260 nodes, two directed edges and three corridor positions.
        assertEquals(68, CompilationResultWeigher.estimateKiB(expanded, 1));
    }

    @Test
    void accessesRenewTheIdleDeadline() {
        var now = new AtomicLong();
        var builder = Caffeine.newBuilder().ticker(now::get).executor(Runnable::run);
        try (var cache = new CaffeineCompilationCache(settings(Duration.ofSeconds(5)), builder)) {
            var loads = new AtomicInteger();
            for (int minute : List.of(0, 29, 31, 62)) {
                now.set(TimeUnit.MINUTES.toNanos(minute));
                cache.getOrCompile("hall", FILES, PARAMS, () -> {
                    loads.incrementAndGet();
                    return GRAPH;
                });
                assertEquals(minute == 62 ? 2 : 1, loads.get());
            }
        }
    }

    @Test
    void commonAndOrdinaryVariantsRenewAndExpireIndependently() {
        var now = new AtomicLong();
        var builder = Caffeine.newBuilder().ticker(now::get).executor(Runnable::run);
        var properties = settings(Duration.ofSeconds(5), new CommonCompilationInstance("hall", Map.of("seconds", 3), false));
        var store = new InMemoryProjectStore();
        store.put("hall", FILES);
        var mapper = new ObjectMapper();
        var common = mapper.createObjectNode().put("seconds", 3);
        var ordinary = mapper.createObjectNode().put("seconds", 4);
        try (var cache = new CaffeineCompilationCache(properties, builder)) {
            var service = new BuildingService(store, cache, new CompilationParameterResolver(), mapper);
            var first = service.compile("hall", ordinary);
            var frequent = service.compile("hall", common);
            assertNotSame(first, frequent);
            now.set(Duration.ofMinutes(30).toNanos());
            assertNotSame(first, service.compile("hall", ordinary));
            now.set(Duration.ofDays(6).toNanos());
            assertSame(frequent, service.compile("hall", common));
            now.set(Duration.ofDays(8).toNanos());
            assertSame(frequent, service.compile("hall", common));
            now.set(Duration.ofDays(15).toNanos());
            assertNotSame(frequent, service.compile("hall", common));
        }
    }

    @Test
    void commonPolicyFollowsSourceChangesWithoutReusingTheOldGraph() {
        var now = new AtomicLong();
        var builder = Caffeine.newBuilder().ticker(now::get).executor(Runnable::run);
        var properties = settings(Duration.ofSeconds(5), new CommonCompilationInstance("hall", PARAMS, false));
        var edited = new HashMap<>(FILES);
        edited.put("Lobby", FILES.get("Lobby").replace("cost = 2", "cost = 7"));
        try (var cache = new CaffeineCompilationCache(properties, builder)) {
            var original = cache.getOrCompile("hall", FILES, PARAMS, () -> GRAPH);
            var revised = cache.getOrCompile("hall", edited, PARAMS, () -> TopoNaviService.compile(edited, PARAMS));
            assertNotSame(original, revised);
            now.set(Duration.ofDays(1).toNanos());
            assertSame(revised, cache.getOrCompile("hall", edited, PARAMS, () -> fail("New snapshot expired early")));
            now.set(Duration.ofDays(7).toNanos());
            var reloaded = cache.getOrCompile("hall", FILES, PARAMS, () -> TopoNaviService.compile(FILES, PARAMS));
            assertNotSame(original, reloaded);
            assertSame(revised, cache.getOrCompile("hall", edited, PARAMS, () -> fail("Snapshots shared an expiry")));
        }
    }

    @Test
    void capacityEvictsByWeightAndOversizedLoadsStillReturnButDoNotStay() {
        var evictions = new AtomicInteger();
        var builder = Caffeine.newBuilder().executor(Runnable::run).evictionListener((key, value, cause) -> {
            if (cause == RemovalCause.SIZE) evictions.incrementAndGet();
        });
        var properties = settings(Duration.ofSeconds(5), new CommonCompilationInstance("hall", PARAMS, false),
                new CommonCompilationInstance("large", Map.of(), false));
        try (var cache = new CaffeineCompilationCache(properties, builder)) {
            for (int i = 0; i < 4; i++) cache.getOrCompile("hall" + i, FILES, PARAMS, () -> GRAPH);
            // Four ordinary entries and five common snapshots share four slots. At least one common entry must go.
            for (int i = 0; i < 5; i++) {
                var snapshot = new HashMap<>(FILES);
                snapshot.put("Lobby", FILES.get("Lobby") + " ".repeat(i));
                cache.getOrCompile("hall", snapshot, PARAMS, () -> GRAPH);
            }
            await().atMost(Duration.ofSeconds(5)).until(() -> evictions.get() == 5);
            var large = Map.of("configuration", "building-includes {}" + " ".repeat(6000));
            var loads = new AtomicInteger();
            for (int i = 0; i < 2; i++) {
                assertSame(GRAPH, cache.getOrCompile("large", large, Map.of(), () -> {
                    loads.incrementAndGet();
                    return GRAPH;
                }));
            }
            assertEquals(2, loads.get());
        }
    }

    private static CompilationResult blocked(CountDownLatch release) {
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return GRAPH;
        } catch (InterruptedException error) {
            throw new AssertionError(error);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTimedOutWaiterDoesNotCancelTheSharedLoad(CapturedOutput output) {
        var release = new CountDownLatch(1);
        try (var cache = new CaffeineCompilationCache(settings(Duration.ofMillis(300)))) {
            var timeout = assertThrows(ApiException.class, () ->
                    cache.getOrCompile("hall", FILES, PARAMS, () -> blocked(release)));
            assertEquals(503, timeout.status());
            cache.reportIfDue(System.nanoTime() + TimeUnit.MINUTES.toNanos(1));
            assertTrue(output.getAll().contains("rejections=0 timeouts=1"));
            release.countDown();
            assertSame(GRAPH, cache.getOrCompile("hall", FILES, PARAMS, () -> fail("Load was cancelled")));
        } finally {
            release.countDown();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void saturationRejectsOnlyTheExtraKeyAndAllowsRetry(CapturedOutput output) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var callers = Executors.newFixedThreadPool(3);
        try (var cache = cache()) {
            var first = callers.submit(() -> cache.getOrCompile("first", FILES, PARAMS, () -> {
                started.countDown();
                return blocked(release);
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var pending = new ExecutorCompletionService<CompilationResult>(callers);
            for (String key : List.of("second", "third"))
                pending.submit(() -> cache.getOrCompile(key, FILES, PARAMS, () -> GRAPH));

            var rejected = pending.poll(5, TimeUnit.SECONDS);
            assertNotNull(rejected);
            var error = assertThrows(ExecutionException.class, rejected::get);
            assertEquals(503, assertInstanceOf(ApiException.class, error.getCause()).status());
            cache.reportIfDue(System.nanoTime() + TimeUnit.MINUTES.toNanos(1));
            assertTrue(output.getAll().contains("active=1 queued=1 rejections=1 timeouts=0"));
            release.countDown();
            assertSame(GRAPH, first.get(5, TimeUnit.SECONDS));
            assertSame(GRAPH, pending.poll(5, TimeUnit.SECONDS).get());
            for (String key : List.of("second", "third"))
                assertSame(GRAPH, cache.getOrCompile(key, FILES, PARAMS, () -> GRAPH));
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }
}
