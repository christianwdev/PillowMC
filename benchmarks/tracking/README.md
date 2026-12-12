# Player tracking and plugin queries

[Raw samples and build hashes](../results/tracking_ryzen_9900x.json) · [Test plugin](../../scripts/tools/VerifyTracking.java) · [Interactive results](https://christianwdev.github.io/PillowMC/#tracking)

## Twelve connected clients

Minecraft 26.3 on the dedicated Ryzen 9 9900X running Ubuntu 24.04.2 and Temurin 25.0.5.1. Both servers used logical CPUs 0–5, a 384 MiB initial heap, a 3 GiB maximum, compact object headers and the Vector API. Each result is the median of four fresh JVMs. The benchmark JAR came from a separate Maven output directory. Its embedded build descriptor differs from a standard local package. All server classes and runtime resources matched byte for byte. Lower is better for every column.

| Server | Median tick | P95 tick | Tracking pass | 12 plugin queries | Tracking allocation | Query allocation |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 3.95 ms | 4.37 ms | 695.55 µs | 91.59 µs | 312 B | 26,976 B |
| Stock Spigot | 4.91 ms | 5.39 ms | 1,318.33 µs | 85.58 µs | 4,920,696 B | 108,576 B |

PillowMC spent 47.2% less time in tracking. The query loop took 7.0% longer and allocated 75.2% fewer bytes. Median tick time fell 19.7% for this workload. These figures do not establish a player limit or predict latency with gameplay, active mobs, long-distance network links or terrain generation.

## Forty-eight connected clients

[All eight runs](../results/tracking_48_ryzen_9900x.json) use the same builds and settings. Only the player count and matching login limit changed. This series ran separately from the 12-client trials. Compare the two servers within each series.

| Server | Median tick | P95 tick | Tracking pass | 48 plugin queries | Tracking allocation | Query allocation |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 5.59 ms | 6.73 ms | 1,602.10 µs | 273.25 µs | 1,176 B | 114,891 B |
| Stock Spigot | 9.17 ms | 11.46 ms | 4,240.51 µs | 317.79 µs | 21,036,888 B | 599,808 B |

Median tick time was 39.1% lower and P95 was 41.2% lower. The tracking pass took 62.2% less time and the query loop took 14.0% less. Each server matched 2,457,600 entities per run across the measured queries. The smaller initial viewer sets grow as clients arrive. Entities with passengers still check nested tracking ranges.

## Workload

* Four paired rounds alternate which server runs first. Each starts a fresh flat world with a view and simulation distance of six. Only the test plugin runs during these timings. The clients use protocol 777 on loopback, acknowledge teleports and chunk batches and answer keepalives. Network compression is disabled.
* After login and visibility checks, all players stand together above the flat world. A plugin places 1,024 gravity-free armor stands, half nearby and half outside tracking range. Every measured tick calls the server’s movement tracking method once per viewer at unchanged positions, then runs one filtered Bukkit bounding-box query per viewer. Each query returns 512 stands.
* After 80 warmup ticks, the plugin times 100 passes. The server's 100-entry tick ring supplies the 50th and 95th sorted samples. Tracking and queries use separate elapsed timers within the tick. Their values are means per tick within each JVM. Allocation uses the [current thread’s allocation counter](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.management/com/sun/management/ThreadMXBean.html#getCurrentThreadAllocatedBytes()). It excludes other threads and native memory. The per-run counters in the JSON are totals across the timed loop, except for the two tick percentiles.
* The harness rejects missing viewers, incorrect hide/show or teleport packets, stale passenger ranges, incorrect query results and incomplete runs. It checks query iteration order across negative section coordinates, including when a predicate performs a nested query or removes an entity.

## With real plugins

[Both servers passed](../results/tracking_plugins_ryzen_9900x.json) a separate 12-client check with WorldEdit, WorldGuard, LuckPerms, GriefPrevention, CoreProtect, PlaceholderAPI and Multiverse-Core enabled together. Each returned 614,400 matching entities across the timed queries. This was a compatibility test. The timing table above uses only the test plugin.

GriefPrevention’s default creative claims cancelled the armor stand spawns on stock, and its default three-player limit per IP rejected clients sharing loopback. The isolated test config uses Survival claims in the test world and allows 12 clients per IP. Those settings apply to both servers. No production defaults changed.

## Reproduce

Use an isolated Linux account, Node 22 and JDK 25. Use these test runners only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). They create disposable offline servers on loopback.

```bash
export PILLOW_JAR=/absolute/path/to/pillow.jar
export SPIGOT_JAR=/absolute/path/to/spigot.jar
node scripts/test.mjs Tracking StockTracking
taskset -c 0-5 node benchmarks/tracking/measure.mjs
taskset -c 0-5 node benchmarks/tracking/measure.mjs --48
```

The runner prints its output directory. Allow the two measurements to finish in sequence. Use `--profile` for a separate pair of Flight Recorder runs excluded from the benchmark. To include the seven plugins, populate the [verified cache](../plugins/README.md#reproduce) first and run `node benchmarks/plugins/tracking.mjs "$cache"`. The client test checks SHA-512 hashes before startup.
