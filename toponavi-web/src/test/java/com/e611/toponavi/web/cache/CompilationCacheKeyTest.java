package com.e611.toponavi.web.cache;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class CompilationCacheKeyTest {
    @Test
    void invalidatesPreConstraintGraphsAndKeepsInputOrderIndependent() {
        var files = new TreeMap<String, String>();
        files.put("root", "root 示例() {}\n");
        files.put("入口.tmap", "入口 \r\n");
        files.put("configuration", "building-includes {}");
        var params = new TreeMap<String, Object>();
        params.put("limit", 5L);
        params.put("clear", true);
        params.put("zone", "南楼");
        params.put("scale", 1.5);

        // Matching v3 sources must miss after native constraints become part of compilation.
        var key = CompilationCacheKey.of("building", files, params);
        assertNotEquals("464390dbcd4cbeeedb90d9663c2bf5dcb2045aa6f17b1ea3822589925ea438bf", key.hash());
        assertEquals("1c63836ad890d5a9605ec289e8f6d9a8224816096646a41e4010ab2670e5be0f", key.hash());
        assertEquals(key, CompilationCacheKey.of("building", files.descendingMap(), params.descendingMap()));
    }

    @Test
    void countsOnlySourceContentsAndResolvedValuesInUtf8() {
        var key = CompilationCacheKey.of("building", Map.of("Lobby", "入口", "root", "a"),
                Map.of("limit", 50L, "clear", true, "zone", "南"));
        assertEquals(6 + 1 + 2 + 4 + 3, key.inputBytes());
    }

    @Test
    void distinguishesBuildingFileBoundariesAndTypedParameters() {
        var files = Map.of("a", "bc");
        var params = Map.<String, Object>of("limit", 5L);
        var key = CompilationCacheKey.of("Lobby", files, params);
        assertNotEquals(key, CompilationCacheKey.of("lobby", files, params));
        assertNotEquals(key, CompilationCacheKey.of("Lobby", Map.of("ab", "c"), params));
        assertNotEquals(key, CompilationCacheKey.of("Lobby", Map.of("a", "bc\n"), params));
        assertNotEquals(key, CompilationCacheKey.of("Lobby", files, Map.of("cost", 5L)));
        assertNotEquals(key, CompilationCacheKey.of("Lobby", files, Map.of("limit", 6L)));
        assertNotEquals(key, CompilationCacheKey.of("Lobby", files, Map.of("limit", "5")));
    }
}
