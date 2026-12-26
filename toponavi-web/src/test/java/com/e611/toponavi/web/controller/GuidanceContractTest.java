package com.e611.toponavi.web.controller;

import com.e611.toponavi.web.api.ApiErrors;
import com.e611.toponavi.web.auth.ApiAccessPolicy;
import com.e611.toponavi.web.cache.DiskCompilationCache;
import com.e611.toponavi.web.project.InMemoryProjectStore;
import com.e611.toponavi.web.query.FilterParser;
import com.e611.toponavi.web.query.TopologyQueryService;
import com.e611.toponavi.web.service.AuthoringApiService;
import com.e611.toponavi.web.service.BuildingService;
import com.e611.toponavi.web.service.CompilationParameterResolver;
import com.e611.toponavi.web.service.NavigationApiService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class GuidanceContractTest {
    private static final String VALIDATE = "/api/v1/authoring/validate";
    private static final String ROUTE = "/api/v1/buildings/hall/find-route";
    private static final Map<String, String> FILES = Map.of(
            "configuration", "building-includes { submap Lobby }",
            "root", "root Building(limit: Int, clear: Bool) {}",
            "Lobby", """
                    topo-map Lobby() {
                      let params = {area = 1}
                      topo-node A
                      topo-node B
                      topo-node C
                      topo-node D
                      topo-node E
                      atomic-path [A <-> B] {cost = 5}
                      atomic-path [B <-> C] {cost = 6, requiredActions = ["push"]}
                      atomic-path [C <-> D] {cost = 2, transparent = clear}
                      atomic-path [D <-> E] {cost = 2}
                      linear-path [A, B, C, D, E] {vision_cutoff = limit}
                      directional-arrow [B <- A] C LEFT
                      directional-arrow [B <- A] C RIGHT
                    }
                    """);
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;
    @TempDir Path directory;

    @BeforeEach
    void setup() {
        var store = new InMemoryProjectStore();
        store.put("hall", FILES);
        var cache = new DiskCompilationCache(directory);
        var parameters = new CompilationParameterResolver();
        var buildings = new BuildingService(store, cache, parameters, mapper);
        mvc = MockMvcBuilders.standaloneSetup(new TopoController(buildings,
                new TopologyQueryService(buildings, new FilterParser(16, 256, 1024, 16384, 256), mapper),
                new NavigationApiService(buildings, mapper),
                new AuthoringApiService(parameters, mapper, 512, 4194304, 2), new ApiAccessPolicy("hall", true)))
                .setControllerAdvice(new ApiErrors()).build();
    }

    private JsonNode request(String url, Map<String, ?> body, int status) throws Exception {
        var response = mvc.perform(post(url).contentType("application/json").content(mapper.writeValueAsBytes(body)))
                .andReturn().getResponse();
        assertEquals(status, response.getStatus(), response.getContentAsString());
        return mapper.readTree(response.getContentAsByteArray());
    }

    @Test
    void returnsWarningsSeparatelyAndPreservesRemarksOnCachedRoutes() throws Exception {
        var params = Map.<String, Object>of("limit", 5L, "clear", false);
        var validation = request(VALIDATE, Map.of("files", FILES, "userParams", params), 200);
        assertTrue(validation.path("valid").asBoolean());
        assertTrue(validation.path("diagnostics").isEmpty());
        assertEquals(1, validation.path("warnings").size());
        var warning = validation.at("/warnings/0");
        assertEquals("ATOMIC_PATH_EXCEEDS_VISION_CUTOFF", warning.path("code").asText());
        assertEquals("Lobby", warning.path("graph").asText());
        assertEquals("B", warning.path("from").asText());
        assertEquals("C", warning.path("to").asText());
        assertEquals("Add an intermediate node and split this atomic path.", warning.path("message").asText());

        try (var entries = Files.list(directory)) {
            assertTrue(entries.findAny().isEmpty(), "Authoring validation must bypass the building cache");
        }
        for (String mode : List.of("fullyInformed", "partiallyInformed")) {
            var body = Map.of("startNode", "Lobby::A", "endNode", "Lobby::E", "userParams", params, "routingMode", mode);
            var route = request(ROUTE, body, 200);
            assertEquals(15, route.path("totalCostSeconds").asDouble());
            assertEquals(4, route.path("steps").size());
            assertFalse(route.has("warnings"));
            assertFalse(route.at("/steps/0").has("remarks"));
            var step = route.at("/steps/1");
            assertEquals("push", step.at("/requiredActionEvents/0/action").asText());
            assertFalse(step.has("turnDirection"));
            assertFalse(step.has("turnAtNode"));
            assertEquals("AMBIGUOUS_TURN", step.at("/remarks/0/code").asText());
            var remark = step.at("/remarks/1");
            assertEquals(warning.path("code"), remark.path("code"));
            assertEquals(6.0, remark.path("atomicCostSeconds").asDouble());
            assertEquals(5.0, remark.path("limitSeconds").asDouble());
            assertEquals(warning.path("atomicCostSeconds"), remark.path("atomicCostSeconds"));
            assertEquals(warning.path("limitSeconds"), remark.path("limitSeconds"));
            assertEquals(route, request(ROUTE, body, 200));
        }
        var restored = new DiskCompilationCache(directory).getOrCompile("hall", FILES, params,
                () -> fail("Expected the route request to populate the disk cache"));
        assertEquals(1, restored.warnings().size());
        assertEquals(5.0, restored.guidanceIndex().visionCutoffSeconds("Lobby", "C", "B").get());
        assertEquals(2, restored.guidanceIndex().turns("Lobby", "B", "C").size());

        var clear = Map.<String, Object>of("limit", 6L, "clear", true);
        var clean = request(VALIDATE, Map.of("files", FILES, "userParams", clear), 200);
        assertTrue(clean.path("warnings").isArray());
        assertTrue(clean.path("warnings").isEmpty());
        var route = request(ROUTE, Map.of("startNode", "Lobby::A", "endNode", "Lobby::E", "userParams", clear), 200);
        assertEquals(3, route.path("steps").size());
        assertEquals(1, route.at("/steps/1/remarks").size());
        assertEquals("AMBIGUOUS_TURN", route.at("/steps/1/remarks/0/code").asText());
    }

    @Test
    void rejectsInvalidCutoffsWithoutServingAPreviouslyCompiledMap() throws Exception {
        var valid = Map.of("limit", 6, "clear", true);
        var invalid = Map.of("limit", 0, "clear", true);
        request(ROUTE, Map.of("startNode", "Lobby::A", "endNode", "Lobby::E", "userParams", valid), 200);
        var result = request(VALIDATE, Map.of("files", FILES, "userParams", invalid), 422);
        assertFalse(result.path("valid").asBoolean());
        assertEquals("INVALID_TOPOSCRIPT", result.at("/error/code").asText());
        assertTrue(result.at("/diagnostics/0/message").asText().contains("vision_cutoff"));
        assertTrue(result.path("warnings").isEmpty());
        var failure = request(ROUTE, Map.of("startNode", "Lobby::A", "endNode", "Lobby::E", "userParams", invalid), 500);
        assertEquals("INVALID_BUILDING", failure.at("/error/code").asText());
    }
}
