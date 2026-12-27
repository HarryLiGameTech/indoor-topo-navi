package com.e611.toponavi.web.cache;

import api.TopoNaviService;
import compiler.CompilationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DiskCompilationCacheTest {
    private static final Map<String, String> FILES = Map.of(
            "configuration", "building-includes { submap Lobby }",
            "root", "root Building(limit: Int, clear: Bool) {}",
            "Lobby", """
                    topo-map Lobby() {
                     let params = {area = 1}
                     topo-node A
                     topo-node B
                     atomic-path [A <-> B] {cost = limit, transparent = clear}
                    }
                    """);
    private static final Map<String, Object> PARAMS = Map.of("limit", 5L, "clear", false);
    private static final String HASH = CompilationCacheKey.of("hall", FILES, PARAMS).hash();

    @TempDir Path directory;

    private CompilationResult readWithoutCompiling() {
        return new DiskCompilationCache(directory).getOrCompile("hall", FILES, PARAMS,
                () -> fail("Expected a disk hit"));
    }

    @Test
    void skipsReadablePreConstraintGraphs() throws Exception {
        String previous = "aa1c93676a9c59c024abae9eeb882fb346fb4b2b9ef8655fc3d5e75bf54975da";
        var compiled = TopoNaviService.compile(FILES, PARAMS);
        try (var output = new ObjectOutputStream(Files.newOutputStream(directory.resolve(previous + ".ser")))) {
            output.writeObject(compiled);
        }
        var cache = new DiskCompilationCache(directory);
        assertSame(compiled, cache.getOrCompile("hall", FILES, PARAMS, () -> compiled));
        assertTrue(Files.exists(directory.resolve(HASH + ".ser")));
    }

    @Test
    void readsCurrentObjectsWithAndWithoutTheOptionalSidecar() throws Exception {
        try (var output = new ObjectOutputStream(Files.newOutputStream(directory.resolve(HASH + ".ser")))) {
            output.writeObject(TopoNaviService.compile(FILES, PARAMS));
        }
        assertTrue(readWithoutCompiling().graphs().contains("Lobby"));
        Files.writeString(directory.resolve(HASH + ".meta"), HASH + "\n");
        assertTrue(readWithoutCompiling().graphs().contains("Lobby"));
    }

    @Test
    void propagatesCompilerFailureAndRetriesWithTheSameKey() throws Exception {
        var cache = new DiskCompilationCache(directory);
        var failure = new IllegalArgumentException("invalid project");
        assertSame(failure, assertThrows(IllegalArgumentException.class, () ->
                cache.getOrCompile("hall", FILES, PARAMS, () -> { throw failure; })));
        try (var entries = Files.list(directory)) {
            assertTrue(entries.findAny().isEmpty());
        }

        var compiled = TopoNaviService.compile(FILES, PARAMS);
        assertSame(compiled, cache.getOrCompile("hall", FILES, PARAMS, () -> compiled));
        assertEquals(HASH, Files.readString(directory.resolve(HASH + ".meta")));
        try (var input = new ObjectInputStream(Files.newInputStream(directory.resolve(HASH + ".ser")))) {
            var restored = assertInstanceOf(CompilationResult.class, input.readObject());
            assertEquals(compiled.graphSequence(), restored.graphSequence());
        }
        assertEquals(compiled.graphSequence(), readWithoutCompiling().graphSequence());
    }

    @Test
    void replacesMismatchedOrUnreadableEntries() throws Exception {
        var cache = new DiskCompilationCache(directory);
        var compiled = cache.getOrCompile("hall", FILES, PARAMS, () -> TopoNaviService.compile(FILES, PARAMS));
        Files.writeString(directory.resolve(HASH + ".meta"), "wrong hash");
        assertSame(compiled, cache.getOrCompile("hall", FILES, PARAMS, () -> compiled));
        assertEquals(HASH, Files.readString(directory.resolve(HASH + ".meta")));

        Files.writeString(directory.resolve(HASH + ".ser"), "truncated");
        assertSame(compiled, cache.getOrCompile("hall", FILES, PARAMS, () -> compiled));
        assertEquals(compiled.graphSequence(), readWithoutCompiling().graphSequence());
    }

    @Test
    void recompilesWhenAReadableObjectStreamContainsTheWrongType() throws Exception {
        try (var output = new ObjectOutputStream(Files.newOutputStream(directory.resolve(HASH + ".ser")))) {
            output.writeObject("unexpected object");
        }
        var compiled = TopoNaviService.compile(FILES, PARAMS);
        var cache = new DiskCompilationCache(directory);
        assertSame(compiled, cache.getOrCompile("hall", FILES, PARAMS, () -> compiled));
        assertEquals(compiled.graphSequence(), readWithoutCompiling().graphSequence());
    }

    @Test
    void returnsTheCompiledResultEvenWhenTheCacheCannotBeWritten() throws Exception {
        var cache = new DiskCompilationCache(Files.createFile(directory.resolve("not-a-directory")));
        var compiled = TopoNaviService.compile(FILES, PARAMS);
        assertSame(compiled, cache.getOrCompile("hall", FILES, PARAMS, () -> compiled));
    }
}
