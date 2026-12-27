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

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class NativeElevatorContractTest {
    private static final String VALIDATE = "/api/v1/authoring/validate";
    private static final String BASE = "/api/v1/buildings/tower/";
    private static final String FLOOR = """
            topo-map %s() {
              let params = {}
              topo-node hall
              topo-node annex
              topo-node stair
              atomic-path [hall <-> annex] {cost = 30}
            }
            """;
    private static final String LIFT = """
            transport %s is Elevator {
              let params = {length = 2.5, width = 1.8, height = 2.4, doorHeight = 2, %s}
              station L at Lower::%s {location = 0, departureRate = 0.1}
              station H at Upper::%s {location = 5, departureRate = 0.1}
            }
            """;
    private static final Map<String, String> FILES = Map.of(
            "configuration", "building-includes {\n submap Lower\n submap Upper\n vehicle A\n vehicle B\n vehicle Steps\n}",
            "Lower", FLOOR.formatted("Lower"), "Upper", FLOOR.formatted("Upper"),
            "A", LIFT.formatted("A", "capacity = 13, duty = 1600, doorWidth = 1.1", "hall", "hall"),
            "B", LIFT.formatted("B", "capacity = 20", "annex", "annex"),
            "Steps", """
                    transport Steps is Stairs {
                      let params = {turnBackCost = 2}
                      station L at Lower::stair {location = 0, directSegmentIndex = 0}
                      station H at Upper::stair {location = 5, directSegmentIndex = 2}
                    }
                    """);
    private final ObjectMapper mapper = new ObjectMapper();
    private final InMemoryProjectStore store = new InMemoryProjectStore();
    private MockMvc mvc;
    @TempDir Path cache;

    @BeforeEach
    void setup() {
        store.put("tower", FILES);
        var resolver = new CompilationParameterResolver();
        var buildings = new BuildingService(store, new DiskCompilationCache(cache), resolver, mapper);
        mvc = MockMvcBuilders.standaloneSetup(new TopoController(buildings,
                new TopologyQueryService(buildings, new FilterParser(16, 256, 1024, 16384, 256), mapper),
                new NavigationApiService(buildings, mapper),
                new AuthoringApiService(resolver, mapper, 512, 4194304, 2), new ApiAccessPolicy("tower", true)))
                .setControllerAdvice(new ApiErrors()).build();
    }

    private JsonNode request(String path, Object body, int status) throws Exception {
        var response = mvc.perform(post(path).contentType("application/json").content(mapper.writeValueAsBytes(body)))
                .andReturn().getResponse();
        assertEquals(status, response.getStatus(), response.getContentAsString());
        return mapper.readTree(response.getContentAsByteArray());
    }

    private JsonNode route(String start, String end, Map<String, ?> params) throws Exception {
        return request(BASE + "find-route", Map.of("startNode", start, "endNode", end, "userParams", params), 200);
    }

    @Test
    void optionalInputsKeepTheSourceCatalogueAndWarningsAreSpecificToEachRide() throws Exception {
        var params = Map.of("persons", 13);
        var validation = request(VALIDATE, Map.of("files", FILES, "userParams", params), 200);
        assertTrue(validation.path("valid").asBoolean());
        assertTrue(validation.path("parameters").isEmpty());
        assertTrue(validation.at("/constraints/entries").isEmpty());
        assertEquals(2, validation.path("warnings").size());
        assertEquals("A", validation.at("/warnings/0/transport").asText());
        assertEquals("B", validation.at("/warnings/1/transport").asText());
        assertFalse(validation.at("/warnings/0").has("graph"));
        assertFalse(validation.at("/warnings/0").has("stepNumbers"));

        var lift = route("Lower::hall", "Upper::hall", params);
        var warning = lift.at("/warnings/0");
        assertEquals(1, lift.path("warnings").size());
        assertEquals("ELEVATOR_ELIGIBILITY_UNVERIFIED", warning.path("code").asText());
        assertEquals("warning", warning.path("severity").asText());
        assertEquals("A", warning.path("transport").asText());
        assertEquals("carrying_load", warning.path("check").asText());
        assertEquals("aggregatedWeight", warning.at("/missingUserParameters/0").asText());
        assertTrue(warning.path("missingElevatorParameters").isEmpty());
        assertTrue(warning.path("message").asText().contains("could not be verified"));
        assertEquals(lift.at("/steps/0/step"), warning.at("/stepNumbers/0"));
        assertFalse(lift.has("riskSummary"));
        var other = route("Lower::annex", "Upper::annex", params);
        assertEquals("B", other.at("/warnings/0/transport").asText());
        assertEquals("duty", other.at("/warnings/0/missingElevatorParameters/0").asText());
        assertFalse(route("Lower::stair", "Upper::stair", params).has("warnings"));
        assertFalse(route("Lower::hall", "Lower::annex", params).has("warnings"));
        assertFalse(route("Lower::hall", "Lower::hall", params).has("warnings"));
        assertEquals(lift, route("Lower::hall", "Upper::hall", params));

        var verified = route("Lower::hall", "Upper::hall", Map.of("persons", 13, "aggregatedWeight", 1600));
        assertFalse(verified.has("warnings"));
        assertEquals(lift.path("steps"), verified.path("steps"));
        assertEquals(lift.path("totalCostSeconds"), verified.path("totalCostSeconds"));
        assertEquals("passenger_capacity", route("Lower::hall", "Upper::hall",
                Map.of("aggregatedWeight", 0)).at("/warnings/0/check").asText());
        assertFalse(route("Lower::hall", "Upper::hall", Map.of("persons", 0, "aggregatedWeight", 0)).has("warnings"));
    }

    @Test
    void eachGraphVariantFiltersRidesBeforeBothSearchModesAndAllRiskPreferences() throws Exception {
        var params = Map.of("persons", 14, "aggregatedWeight", 1500.5, "itemLength", 1, "itemWidth", 0.8, "itemHeight", 2);
        for (String mode : List.of("fullyInformed", "partiallyInformed")) {
            for (String risk : List.of("conservative", "permissive", "aggressive")) {
                var plan = request(BASE + "find-route", Map.of("startNode", "Lower::hall", "endNode", "Upper::hall",
                        "userParams", params, "routingMode", mode, "traversalPreference", Map.of("riskPreference", risk)), 200);
                assertEquals(3, plan.path("steps").size());
                assertEquals(2, plan.path("warnings").size());
                for (var warning : plan.path("warnings")) {
                    assertEquals("B", warning.path("transport").asText());
                    assertEquals("[2]", warning.path("stepNumbers").toString());
                }
                assertEquals("carrying_load", plan.at("/warnings/0/check").asText());
                assertEquals("cargo_dimensions", plan.at("/warnings/1/check").asText());
                assertEquals("doorWidth", plan.at("/warnings/1/missingElevatorParameters/0").asText());
                assertEquals("doorway", plan.at("/warnings/1/unverifiedParts/0").asText());
            }
        }
        var cached = new DiskCompilationCache(cache).getOrCompile("tower", FILES,
                Map.of("persons", 14L, "aggregatedWeight", 1500.5, "itemLength", 1L, "itemWidth", 0.8, "itemHeight", 2L),
                () -> fail("Expected the resolved types and diagnostics to survive a disk round trip"));
        assertEquals(2, cached.warnings().size());
        var discovery = request(BASE + "transports/query", Map.of("userParams", params, "inDetail", true,
                "selection", Map.of("transportIds", List.of("A"))), 200);
        assertEquals("NoAccess", discovery.at("/transports/0/stations/0/permissions").asText());
        assertFalse(discovery.toString().contains("$native"));
        var blocked = request(BASE + "find-route", Map.of("startNode", "Lower::hall", "endNode", "Upper::hall",
                "userParams", Map.of("persons", 21)), 422);
        assertEquals("NO_ROUTE_FOUND", blocked.at("/error/code").asText());
        assertFalse(blocked.has("warnings"));
    }

    @Test
    void partialCargoAndFractionalLoadChangeChecksWithoutReusingTheWrongGraph() throws Exception {
        var load = Map.of("aggregatedWeight", 1600, "persons", 10, "itemLength", 1.8, "itemWidth", 0.8);
        var partial = route("Lower::hall", "Upper::hall", load);
        assertEquals(1, partial.path("warnings").size());
        assertEquals("itemHeight", partial.at("/warnings/0/missingUserParameters/0").asText());
        assertEquals(2, partial.at("/warnings/0/unverifiedParts").size());
        var full = new HashMap<String, Object>(load);
        full.put("itemHeight", 2);
        assertFalse(route("Lower::hall", "Upper::hall", full).has("warnings"));
        full.put("aggregatedWeight", 1600.1);
        assertEquals("B", route("Lower::hall", "Upper::hall", full).at("/warnings/0/transport").asText());
        full.put("itemHeight", 2.1);
        request(BASE + "find-route", Map.of("startNode", "Lower::hall", "endNode", "Upper::hall", "userParams", full), 422);
    }

    @Test
    void discardedCandidateCannotLeakWarningsIntoThePermissiveWinner() throws Exception {
        var project = new HashMap<>(FILES);
        project.put("B", FILES.get("B").replace("station L", "constraint Maybe { require false }\n  station L")
                .replace("station H", "subject-to Maybe\n  station H"));
        store.put("tower", project);
        // B wins on time with risk allowed. It saves no transfers, so permissive selection keeps A.
        for (String risk : List.of("permissive", "aggressive")) {
            var result = request(BASE + "find-route", Map.of("startNode", "Lower::annex", "endNode", "Upper::annex",
                    "userParams", Map.of("persons", 1, "aggregatedWeight", 30),
                    "traversalPreference", Map.of("routePlanningPreference", "MinimizeTransfers", "riskPreference", risk)), 200);
            if (risk.equals("permissive")) {
                assertFalse(result.has("warnings"));
                assertFalse(result.has("riskSummary"));
                assertEquals(3, result.path("steps").size());
            } else {
                assertEquals("B", result.at("/warnings/0/transport").asText());
                assertTrue(result.has("riskSummary"));
                assertEquals(1, result.path("steps").size());
            }
        }
    }

    @Test
    void invalidInputsFailBeforeCachingAndExplicitRootTypesStayRequired() throws Exception {
        for (String invalid : List.of("{\"persons\":2.0}", "{\"persons\":-1}", "{\"persons\":null}",
                "{\"itemLength\":0}", "{\"itemWidth\":false}", "{\"itemHeight\":\"2\"}",
                "{\"aggregatedWeight\":-0.1}", "{\"other\":1}")) {
            var input = mapper.readTree(invalid);
            var validation = request(VALIDATE, Map.of("files", FILES, "userParams", input), 400);
            assertEquals("INVALID_USER_PARAMS", validation.at("/error/code").asText());
            request(BASE + "nodes/query", Map.of("userParams", input), 400);
        }
        var explicit = new HashMap<>(FILES);
        explicit.put("root", "root Building(aggregatedWeight: Int) {}");
        request(VALIDATE, Map.of("files", explicit), 400);
        request(VALIDATE, Map.of("files", explicit, "userParams", Map.of("aggregatedWeight", 1.5)), 400);
        request(VALIDATE, Map.of("files", explicit, "userParams", Map.of("aggregatedWeight", 1)), 200);
        explicit.put("root", "root Building(persons: String) {}");
        var bad = request(VALIDATE, Map.of("files", explicit), 422);
        assertTrue(bad.at("/diagnostics/0/message").asText().contains("persons"));
        explicit.remove("root");
        explicit.put("A", FILES.get("A").replace("doorWidth = 1.1", "doorWidth = 0"));
        var invalidSource = request(VALIDATE, Map.of("files", explicit), 422);
        assertTrue(invalidSource.at("/diagnostics/0/message").asText().contains("params.doorWidth"));
    }
}
