# TopoNavi

**Developer Preview** — an indoor routing engine built around TopoScript. Describe floor topology, access rules, and transports in text files, compile them into navigation graphs, and request routes through the Scala API or REST service.

## Modules

| Module | Responsibility |
|---|---|
| `toponavi-core` | Graphs, transport models, and route planning |
| `toponavi-dsl` | TopoScript parser, compiler, and navigation API |
| `toponavi-web` | Spring Boot REST service and map management |

## Build and test

Use JDK 20 (tested with 20.0.2) and the included Gradle 8.4 wrapper. Run commands from the repository root; Scala and other build dependencies are managed by Gradle.

```sh
./gradlew assemble
./gradlew :toponavi-dsl:test --tests CompilationValidationTest --tests RootConstraintTest --tests CompilationIsolationTest
```

Run the full test suite with:

```sh
./gradlew test --continue
```

See the [arithmetic validation findings](docs/arithmetic-validation-findings.md) for mixed numeric inputs. Run `./gradlew check` to include PostgreSQL integration tests with Docker.

Run the opt-in [transport benchmark testers](toponavi-dsl/src/benchmark/README.md) with `./gradlew :toponavi-dsl:transportBenchmark`. They report compilation and routing performance separately from the test suite; use `--args='--profile smoke'` for a quick correctness check.

The [manual cache and route testers](toponavi-dsl/src/developer/README.md) have separate developer tasks. Run `./gradlew :toponavi-dsl:generateTesterCache --args='--help'` for cache generation options and supply root parameters explicitly.

The web service additionally requires database and authentication configuration. See [application.yml](toponavi-web/src/main/resources/application.yml) and [.env.example](.env.example) for its settings.

## Web compilation cache

The Web service now defaults to a per-JVM Caffeine cache. Identical requests reuse a compiled graph in memory. Each request still reads and validates the current PostgreSQL snapshot and resolves typed parameters before lookup. The [HTTP benchmark](docs/compilation-cache-benchmark.md) compares end-to-end route latency across modes.

| Deployment setting | Behavior |
|---|---|
| No overrides, or `TOPONAVI_COMPILATION_CACHE_MODE=caffeine` | Start with empty memory. Only [explicitly selected instances](#common-compilation-instances) use disk. |
| `TOPONAVI_COMPILATION_CACHE_MODE=disk` | Restore the previous disk-only path for every instance using `compilation-v4` files. |
| `TOPONAVI_COMPILATION_CACHE_ENABLED=false` | Bypass both caches and compile each request directly, regardless of mode. |

Restart the Web service after changing its environment. With Compose, recreate `toponavi-web` to pick up changes to `.env`. The service ignores earlier cache formats and rebuilds entries on demand. Existing files remain on disk.

Spring properties under `toponavi.compilation-cache` control the in-memory mode.

| Property | Default | Meaning |
|---|---|---|
| `maximum-weight` | `256MB` | 256 MiB in Spring DataSize units |
| `maximum-heap-ratio` | `0.125` | Use the smaller of the configured weight and this fraction of the JVM maximum heap |
| `expire-after-access` | `30m` | Idle time for ordinary instances |
| `common-expire-after-access` | `7d` | Idle time for explicitly listed instances |
| `common-instances` | `[]` | Exact building IDs and complete sets of typed compilation inputs |
| `common-instances[].persist-to-disk` | `false` | Read and write the v4 disk cache for this instance on memory misses |
| `compiler-threads` | `2` | Concurrent compilations of different keys |
| `queue-capacity` | `4` | Queued compilations awaiting a worker |
| `wait-timeout` | `30s` | How long one request waits for a result |

The budget tracks estimated KiB, with a minimum of 64 KiB per entry. Estimates account for input bytes, graph and transport size, and guidance metadata. Results above a quarter of the budget are returned to current callers and then discarded. Allow additional heap for compilation, active requests and objects still in use after eviction.

Concurrent requests for the same building, sources and parameters share a compilation. A full queue or a wait timeout returns HTTP 503 `COMPILATION_BUSY`. A timeout leaves the shared compilation running for other callers. Authoring validation retains its own concurrency limit.

### Monitoring

The startup log reports the selected mode and, for Caffeine, the effective budget, per-entry limit, worker count, queue capacity and expiry settings. With INFO logging enabled, the first lookup after each minute of elapsed time emits a summary under `CompilationCacheMetrics`. Idle services emit no periodic logs. Counts accumulate within one JVM. Compare successive reports to see changes.

- `hits` includes callers joining an in-flight load. A memory miss can still increment `diskHits`. `loadSuccesses`, `loadFailures` and `avgLoadMicros` cover shared loads, including queueing and optional disk I/O. Measure HTTP latency separately.
- `entries` and `weightedKiB` are estimates. Compare `weightedKiB` with `budgetKiB` and watch `evictions` and `admissionSkips` for churn or results too large to retain.
- `active` and `queued` are current worker and queue counts. Increasing `rejections`, `timeouts` or `interruptions` correspond to `COMPILATION_BUSY` responses.
- `diskHits`, `diskMisses` and `diskWriteFailures` also appear in disk-only mode. An unreadable entry counts as a miss.

### Common compilation instances

This example gives both the no-card and all-card variants a seven-day idle timeout. Only the no-card variant is saved to disk. Add the settings to a Spring YAML profile and adapt the parameters to the building's root declaration.

```yaml
toponavi:
  compilation-cache:
    common-instances:
      - building-id: office
        user-params: {haveStaffCard: false, haveManagementCard: false, id: 0}
        persist-to-disk: true
      - building-id: office
        user-params: {haveStaffCard: true, haveManagementCard: true, id: 0}
        persist-to-disk: false
```

Building IDs and parameter names are case-sensitive. The entire parameter map must match after request validation, in any order. Use YAML booleans for `Bool`, integers for `Int`, decimals such as `1.0` for `Float`, and quotes for strings such as `"false"`. Include any supplied elevator inputs in the match. Omitting `user-params` matches only an empty input map. Duplicate instances and unknown cache settings fail startup. A valid entry that no longer matches the project's declarations has no effect.

If two parameter names differ only in case or underscores, use Spring's quoted bracket syntax to keep their values distinct, e.g. `user-params: {"[id]": 1, "[ID]": 2, "[i_d]": 3}`.

Each memory hit renews the idle time. All instances load on demand and share the same weight budget, eviction policy and per-entry size limit. An oversized result can still be saved to disk when selected.

### Reuse across restarts

In Caffeine mode, a memory hit skips disk I/O. On a miss with `persist-to-disk: true`, the shared load looks for the exact v4 entry under `${user.home}/.toponavi-cache`. If it is absent or unreadable, the worker compiles the current snapshot and saves the result before sharing it. A failed write still allows memory reuse. Omitting the flag or setting it to `false` skips both disk reads and writes, even when a file from an earlier deployment exists.

Source changes produce new keys. The idle timeout and weight budget apply only to memory. Old disk files remain until removed, including when persistence is turned off. Keep this directory writable only by the service account. For container replacement, see the [deployment notes](docs/synology-container-manager.md#notes).

## Example maps

The [examples](examples/) directory contains four datasets. Their root declarations specify these compilation inputs:

| Dataset | Inputs |
|---|---|
| `indigoBJ` | None |
| `trent` | `haveStaffCard: Bool`, `timeOfDay: Int` |
| `swfc` | `haveStaffCard: Bool`, `haveManagementCard: Bool`, `haveRoomKey: Bool`, `haveHotelStaffCard: Bool`, `id: Int`, `aggregatedWeight: Int` |
| `nbc4` | `haveStaffCard: Bool`, `haveManagementCard: Bool`, `id: Int`, `aggregatedWeight: Int` |

Supply inputs through the compiler parameter map or the API's `userParams` field. The [optional elevator inputs](docs/http-api.md#elevator-inputs) also work without root declarations. An explicitly declared input such as SWFC’s `aggregatedWeight` remains required and keeps its declared type.

The web service stores TopoScript project sources in PostgreSQL and manages them through the service-authenticated `/api/v1/projects` API. The example directories are not loaded at runtime; import them explicitly with `tools/import_toposcript_project.py` (see the [deployment guide](docs/synology-container-manager.md#5-import-map-projects)). `GET /api/v1/buildings` lists stored projects that have a root `configuration.tcfg` or `configuration` file. After importing the shipped examples, the response is `{"status":"success","buildings":["indigoBJ","nbc4","swfc","trent"]}`. This inventory does not compile the maps or validate a user's access parameters. An empty store returns an empty list; an unavailable database returns HTTP 503. MCP reads this endpoint at startup, so restart MCP after changing stored projects. Clients authenticate with the configured service credential (`TOPONAVI_SERVICE_TOKEN`) as a Bearer token; navigation and discovery also allow anonymous access to buildings explicitly listed in `TOPONAVI_ANONYMOUS_BUILDINGS`.

The [API contract](docs/endpoint-design.md) describes building-scoped JSON queries, `find-route`, shared data predicates, and `inDetail`. Authoring validation at `/api/v1/authoring/validate` returns source diagnostics and scoped constraint declarations. It requires the service credential unless `TOPONAVI_ALLOW_GUEST_AUTHORING=true`. CORS is disabled unless `TOPONAVI_ALLOW_CORS=true` and explicit `TOPONAVI_CORS_ALLOWED_ORIGINS` are configured.

## Documentation and limitations

- [HTTP API guide and examples](docs/http-api.md)
- [TopoScript reference](docs/topo-script-reference/index.html)
- [Project structure and source files](docs/topo-script-reference/building/building-includes.html)
- [Root parameters, functions, and constraints](docs/topo-script-reference/building/global-declarations.html)
- [Routing semantics](docs/topo-script-reference/routing/routing-semantics.html)

High-rise routing searches transport connections with complete walking costs; time, transfers, physical demand, and custom data are native objectives. Preference searches have explicit resource limits. Graphs are compiled in memory, and resource requirements depend on map size and transport connectivity; no general capacity guarantee is established. APIs and language behavior are evolving, and accessibility depends on the supplied map data and policies.

## Contributing

Keep changes focused, follow the surrounding code style, and add regression tests for behavior changes. Run the relevant tests and report any remaining full-suite failures. After editing the language reference, rebuild its search index with `node docs/topo-script-reference/tools/build-search-index.mjs`.

## License

[Apache License 2.0](LICENSE).
