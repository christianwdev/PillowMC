# Player tracking, mobs and redstone

[Raw samples and build hashes](../results/tracking_ryzen_9900x.json) · [Test plugin](../../scripts/tools/VerifyTracking.java) · [Interactive results](https://christianwdev.github.io/PillowMC/#tracking)

## Twelve connected clients

Minecraft 26.3 on the dedicated Ryzen 9 9900X running Ubuntu 24.04.2 and Temurin 25.0.5.1. Both servers used logical CPUs 0–5, a 384 MiB initial heap, a 3 GiB maximum, compact object headers and the Vector API. Each result is the median of four fresh JVMs. The benchmark JAR came from a separate Maven output directory. Its embedded build descriptor differs from a standard local package. All server classes and runtime resources matched byte for byte. Lower is better for every column.

| Server | Median tick | P95 tick | Tracking pass | 12 plugin queries | Tracking allocation | Query allocation |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 3.10 ms | 3.63 ms | 440.52 µs | 117.06 µs | 312 B | 25,920 B |
| Stock Spigot | 4.73 ms | 5.29 ms | 1,341.90 µs | 83.08 µs | 4,920,696 B | 107,232 B |

PillowMC spent 67.2% less time in tracking. The query loop took 40.9% longer and allocated 75.8% fewer bytes. Median tick time fell 34.6% for this workload. These figures do not establish a player limit or predict latency with gameplay, active mobs, long-distance network links or terrain generation.

## Forty-eight connected clients

[All eight runs](../results/tracking_48_ryzen_9900x.json) use the same builds and settings. Only the player count and matching login limit changed. This series ran separately from the 12-client trials. Compare the two servers within each series.

| Server | Median tick | P95 tick | Tracking pass | 48 plugin queries | Tracking allocation | Query allocation |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 5.20 ms | 6.65 ms | 1,312.79 µs | 308.95 µs | 2,712 B | 110,592 B |
| Stock Spigot | 9.24 ms | 11.86 ms | 4,508.28 µs | 317.12 µs | 21,037,464 B | 595,200 B |

Median tick time was 43.7% lower and P95 was 43.9% lower. The tracking pass took 70.9% less time and the query loop took 2.6% less. Each server matched 2,457,600 entities per run across the measured queries. The smaller initial viewer sets grow as clients arrive. Entities with passengers still check nested tracking ranges.

## Workload

* Four paired rounds alternate which server runs first. Each starts a fresh flat world with a view and simulation distance of six. Only the test plugin runs during these timings. The clients use protocol 777 on loopback, acknowledge teleports and chunk batches and answer keepalives. Network compression is disabled.
* After login and visibility checks, all players stand together above the flat world. A plugin places 1,024 gravity-free armor stands, half nearby and half outside tracking range. Every measured tick calls the server’s movement tracking method once per viewer at unchanged positions, then runs one filtered Bukkit bounding-box query per viewer. Each query returns 512 stands.
* After 80 warmup ticks, the plugin times 100 passes. The server's 100-entry tick ring supplies the 50th and 95th sorted samples. Tracking and queries use separate elapsed timers within the tick. Their values are means per tick within each JVM. Allocation uses the [current thread’s allocation counter](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.management/com/sun/management/ThreadMXBean.html#getCurrentThreadAllocatedBytes()). It excludes other threads and native memory. The per-run counters in the JSON are totals across the timed loop, except for the two tick percentiles.
* The harness rejects missing viewers, incorrect hide/show or teleport packets, stale passenger ranges, incorrect query results and incomplete runs. It checks query iteration order across negative section coordinates, including when a predicate performs a nested query or removes an entity.

## Active mobs

[All eight runs and JAR hashes](../results/mob_contacts_ryzen_9900x.json) · [Test plugin](../../scripts/tools/VerifyActiveMobs.java) · [Interactive chart](https://christianwdev.github.io/PillowMC/#mobs)

| Server | Median tick | P95 tick | Server-thread allocation per tick |
| --- | ---: | ---: | ---: |
| PillowMC | 2.61 ms | 3.67 ms | 0.37 MiB |
| Stock Spigot | 4.58 ms | 6.43 ms | 3.60 MiB |

With 640 active pigs, PillowMC reduced median tick time by 43.1%, P95 by 43.0% and server-thread allocation by 89.8% compared with stock Spigot. These percentages use unrounded values. The active mob workload ran separately from the connected clients, on the same host with the same Java version, heap flags and CPU affinity. It used the builds identified in its own result file.

* Each fresh flat world had 36 force-loaded chunks and no clients. Both servers used Spigot’s `animals: 0` activation range to keep animals active without nearby players. We spawned 640 pigs in the same grid with normal AI and an extra counting goal that claims no controls. Movement and collisions can vary between starts.
* After 120 warmup ticks, the test plugin called `setRemainingAir` on each pig once per tick for 100 ticks. It alternated between cancelling the event and replacing the amount. The probe checked the resulting value, all 64,000 callbacks, and exactly 100 counting-goal ticks for each of the 640 valid pigs.
* The server’s 100 most recent tick durations give the 50th and 95th sorted values in nanoseconds. Allocation is the change in the server thread’s allocation counter across the same 100 ticks, including the plugin and other work on that thread. It excludes native memory and other threads. It does not measure retained heap.
* Each column is the median across four fresh JVMs per server. Starting order alternated by pair. Profiling runs are excluded. This dense passive-mob workload cannot predict capacity for combat, pathfinding across terrain or multiplayer traffic.

The [regression and plugin results](../results/mob_contact_checks_ryzen_9900x.json) use the same JAR hashes as the timing table. We checked contact order, support selection, suffocation and exact movement against stock, then tested block-effect callbacks across steps and entity removal. Separate tests covered seven plugins across a restart and 48 paced clients with those plugins on two logical CPUs and a 512 MiB heap. The connected test used 1,024 armor stands and checked 2,457,600 query matches per server.

In a separate small-heap stress test, a client flying at 20× speed with a view distance of 32 received its full view before the server exhausted its heap while saving. The server now limits outstanding chunk snapshots during shutdown. The flight tests read every record in the final view from disk after exit, including all 3,725 chunks in this case. This test pushes the heap close to its limit. Use a lower view distance for a small server.

## Redstone and plugin events

[All 16 runs and build hashes](../results/wires_ryzen_9900x.json) · [Test plugin](../../scripts/tools/VerifyGameplay.java) · [Interactive chart](https://christianwdev.github.io/PillowMC/#wires)

| Listeners | Server | Time per pulse | Allocated per pulse |
| --- | --- | ---: | ---: |
| Off | PillowMC | 311.80 µs | 140.52 KiB |
| Off | Stock Spigot | 406.09 µs | 568.37 KiB |
| On | PillowMC | 419.66 µs | 393.35 KiB |
| On | Stock Spigot | 496.36 µs | 568.38 KiB |

With listeners off, PillowMC used 23.2% less time and allocated 75.3% fewer bytes per pulse. With listeners on, the differences were 15.5% and 30.8% respectively. Both servers handle the same event trace. We use unrounded measurements for percentages.

The plugin places 12 wire blocks across a chunk boundary, from X = −8 to X = 3. Each pulse places a redstone block at X = −9, checks that the far end reaches power 4, removes the power source and checks that the output returns to zero. The loop runs synchronously on the main thread. It includes the two output checks per pulse and excludes unrelated tick work, startup and world setup.

Each trial starts a fresh JVM with six logical CPUs, the same heap settings as the player tests and a flat world with no clients. We run 512 warmup pulses and 2,048 measured pulses. We alternate both the starting server and the starting listener mode across four rounds. The table gives the median of four per-run means per server and mode. One microsecond is 0.001 milliseconds. Allocation measures bytes allocated on the server thread, including temporary objects.

With listeners on, each timed run must deliver 6,369,280 physics events and 147,456 redstone events. The probe records block coordinates, changed materials and power transitions. With listeners off, the same plugin drives and verifies the circuit with no registered physics or redstone handlers. The comparison rejects different callback counts or trace hashes. Separate checks cover event cancellation, priority, registration changes within an update, thread checks and collision rules. This synthetic circuit measures synchronous wire propagation. It cannot predict whole-server tick time or the cost of arbitrary plugin code.

## Plugin event dispatch

[All eight runs and build hashes](../results/events_ryzen_9900x.json) · [Test plugin](../../scripts/tools/VerifyEventDispatch.java) · [Runner](events.mjs)

We measured `PluginManager.callEvent()` through real `PluginClassLoader`-loaded listener classes on the same Ryzen 9 9900X host across four alternating starts per server. The single-listener test runs 2,000,000 calls on a cancellable event; the multi-listener test runs 500,000 calls across eight distinct listener classes spanning all six priorities and `ignoreCancelled` combinations, verifying identical final checksums (`c97dee11`).

| Workload | PillowMC | Stock Spigot | Speedup |
| --- | ---: | ---: | ---: |
| Single listener (2,000,000 calls) | 5.43 ns/call (10.87 ms) | 8.21 ns/call (16.42 ms) | 1.51× |
| Eight distinct listeners (500,000 calls) | 30.58 ns/call (15.29 ms) | 52.29 ns/call (26.15 ms) | 1.71× |

## With real plugins

Both servers passed separate [12-client](../results/mobs_plugins_ryzen_9900x.json) and [48-client](../results/mobs_plugins_48_ryzen_9900x.json) checks with WorldEdit, WorldGuard, LuckPerms, GriefPrevention, CoreProtect, PlaceholderAPI and Multiverse-Core enabled together. Each returned 614,400 and 2,457,600 matching entities respectively. This was a compatibility test. The timing table above uses only the test plugin.

GriefPrevention’s default creative claims cancelled the armor stand spawns on stock, and its default three-player limit per IP rejected clients sharing loopback. The isolated test config uses Survival claims in the test world and allows one IP to connect the configured number of clients. For 48 clients, we also [paced logins and prevented cramming damage](../plugins/README.md#connected-clients). Those settings apply to both servers. No production defaults changed.

## Reproduce

Use an isolated Linux account, Node 22 and JDK 25. Use these test runners only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). They create disposable offline servers on loopback.

```bash
export PILLOW_JAR=/absolute/path/to/pillow.jar
export SPIGOT_JAR=/absolute/path/to/spigot.jar
node scripts/test.mjs Tracking StockTracking ActiveMobs StockActiveMobs Movement Gameplay
PILLOW_TEST_PROFILE=small-linux taskset -c 0,1 node scripts/test.mjs Gameplay Movement ActiveMobs StockActiveMobs FastFlight
taskset -c 0-5 node benchmarks/tracking/measure.mjs
taskset -c 0-5 node benchmarks/tracking/measure.mjs --48
taskset -c 0-5 node benchmarks/tracking/mobs.mjs
taskset -c 0-5 node benchmarks/tracking/wires.mjs
```

The runner prints its output directory. Allow the measurements to finish in sequence. Use `--profile` for a separate pair of Flight Recorder runs excluded from the benchmark. To include the seven plugins, populate the [verified cache](../plugins/README.md#reproduce) first and run `node benchmarks/plugins/tracking.mjs "$cache"` with and without `--48`. The client test checks SHA-512 hashes before startup.
