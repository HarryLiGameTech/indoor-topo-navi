# Web compilation cache benchmark

This local comparison measures the effect of changing the Web default from buffered disk caching (P4, `6cfdd6f`) to Caffeine (P5). It also exercises the [deployment overrides](../readme.md#web-compilation-cache) on P5. Results apply to these snapshots and this machine.

## End-to-end latency

Each latency is the p95 of 200 HTTP requests, in milliseconds. Hits and forced misses are separate populations.

| Map | Cache state | P4 default (disk) | P5 default (Caffeine) | p95 reduction | P5 disk override |
|---|---|---:|---:|---:|---:|
| Trent | Hit | 5.06 | 4.37 | 13.7% | 5.07 |
| IndigoBJ | Hit | 14.24 | 12.27 | 13.8% | 14.04 |
| SWFC | Hit | 48.35 | 43.72 | 9.6% | 51.35 |
| Trent | Miss | 13.48 | 5.44 | 59.7% | 13.63 |
| IndigoBJ | Miss | 47.92 | 20.72 | 56.8% | 48.41 |
| SWFC | Miss | 112.24 | 69.81 | 37.8% | 116.67 |

The reduction compares the two defaults using unrounded timings. With both caches disabled on P5, p95 was 5.66 ms for Trent, 20.49 ms for IndigoBJ and 69.41 ms for SWFC.

The largest gains were on misses. The default Caffeine load skips serialization and disk writes, so its latency on a miss was close to direct compilation. Hits still include PostgreSQL access, source inspection and routing. The disk override is a separate measurement on P5. Its SWFC hit p95 was 3.00 ms higher than the P4 baseline.

## Workload

The requests used `POST /api/v1/buildings/{buildingId}/find-route` with `routingMode=partiallyInformed`. The local PostgreSQL store held the same three benchmark snapshots as the earlier disk comparison. They differ from the checked-in examples. In particular, the Trent snapshot contains only Floor1 and its configuration, and the SWFC snapshot has a valid six-parameter root declaration.

| Snapshot | Files | Source bytes | Start | Destination |
|---|---:|---:|---|---|
| Trent | 2 | 18,522 | `Floor1::room_115_out` | `Floor1::room_120_out` |
| IndigoBJ | 15 | 112,307 | `Level1::shop_101` | `Level3::shop_301` |
| SWFC | 92 | 169,614 | `LowerLobby::gate_1` | `SkyWalk100::skywalk_booth_1` |

Trent and IndigoBJ used empty `userParams`. SWFC used `haveStaffCard=false`, `haveManagementCard=false`, `haveRoomKey=false`, `haveHotelStaffCard=false`, `id=0` and `aggregatedWeight=200`.

## Method

1. Run the Spring Boot application with embedded Tomcat, PostgreSQL 17.11 on loopback, JDK 17 and a 2 GiB maximum heap on macOS arm64. Use one client with HTTP/1.1 connection reuse, bearer authentication and one request in flight. Give each JVM a separate temporary home directory. Leave the common instance list empty.
2. Start a fresh JVM per mode. Run the P4 default, P5 default, P5 disabled and P5 disk override in that order. Repeat in reverse order. Verify the active cache class and that an unauthenticated request returns HTTP 401.
3. Prime each key, then shuffle map order and hit/miss order within each round. Run 40 warm-up rounds followed by 100 measured rounds per JVM. Each round sends one hit and one miss per map, or one request per map when caching is disabled.
4. For a forced miss, invalidate the exact memory entry or remove its `.ser` and `.meta` files in the isolated benchmark directory before timing. Verify the expected state before each request and that the result is cached afterward. A miss measures loading in a warmed JVM. It excludes JVM startup and cache invalidation.
5. Time from the client send through receipt of the full response body. This includes fetching and inspecting the project, resolving parameters, cache work, route planning and response serialization. Check HTTP 200 and compare each parsed JSON response to the prior reference outside the timed section.
6. Pool the two runs by map, mode and hit/miss state. Report the 190th smallest observation of each 200-sample group. All 4,200 measured requests matched the reference responses.

These serial measurements do not establish throughput under contention or predict a production mix of hits, misses and disk restores. Use the [cache logs](../readme.md#monitoring) to check the actual mix, queue pressure and effective memory budget after deployment.
