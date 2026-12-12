# Memory use on Minecraft 26.3

For startup time, compiler CPU and the cost of keeping a Java 25 cache, see the [AOT experiment](aot.md).

[Measurements, binary hashes and environment](../results/memory_ryzen_9900x.json) · [Repeated loading and JVM tuning](experiments.md) · [Benchmark index](../README.md)

The standard experiment used three fresh starts per server on an AMD Ryzen 9 9900X, Ubuntu 24.04.2, with all 24 logical CPUs. Each process opened a fresh copy of the same saved Vanilla Overworld. No players, plugins, forced garbage collection or heap pretouch. The servers ran one at a time.

### Standard process memory in MiB

The first four columns show median **proportional set size** (PSS). Linux charges private pages in full and divides shared pages among processes that map them. The last column is the median **sampled peak resident set size** (RSS), which counts shared mappings in full. Both metrics include the whole server session, including Calcite's launcher and worker.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| Calcite | 321.85 | 418.55 | 575.75 | 314.80 | 622.80 |
| PillowMC | 806.39 | 886.88 | 1,007.79 | 1,026.89 | 1,030.05 |
| Vanilla | 914.29 | 1,000.32 | 1,043.23 | 1,060.75 | 1,065.20 |
| Spigot | 907.75 | 1,037.77 | 1,098.38 | 1,291.17 | 1,294.28 |
| Paper | 1,288.91 | 1,324.73 | 1,335.51 | 1,358.27 | 1,364.35 |

PillowMC’s loaded median was 35.44 MiB below Vanilla, 90.59 MiB below Spigot and 327.72 MiB below Paper. Calcite used 432.04 MiB less than PillowMC. Across three starts the loaded readings ranged from 956.67 to 1,029.75 MiB on PillowMC, 1,033.83 to 1,098.06 MiB on Vanilla and 1,058.43 to 1,270.11 MiB on Spigot. Three starts per server give a limited view of the variation.

Calcite returned close to its idle footprint within the observation window. All 15 runs released every target. JVMs can retain committed pages after objects become unreachable. These short measurements cannot establish a leak or predict steady-state usage with players. Loading neighbors, startup compilation, Paper's initial world migration, caches and server-specific defaults all contribute to the totals. Dividing the difference by 1,024 would give a misleading estimate of chunk size.

### Tuned 4 GiB heap on Linux

[Raw measurements and GC summaries](../results/elastic_ryzen_9900x.json) · [Launch profile](elastic-linux.args) · [Generation results](../results/elastic_generation_ryzen_9900x.json)

All three JVM servers used 24 logical CPUs, a 96 MiB starting heap and a 4 GiB maximum. The first four columns show median PSS. Peak RSS is the median of the sampled peaks.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 368.12 MiB | 447.74 MiB | 543.15 MiB | 483.00 MiB | 655.27 MiB |
| Vanilla | 368.01 MiB | 470.66 MiB | 580.31 MiB | 541.35 MiB | 736.98 MiB |
| Spigot | 389.86 MiB | 486.99 MiB | 618.69 MiB | 662.96 MiB | 1019.50 MiB |

These settings reduced PillowMC’s median PSS by **46.1% with all targets loaded** and **53.0% after release** compared with the standard launch of the same JAR. Loaded PSS ranged from 521.87 to 704.22 MiB on PillowMC, 577.00 to 584.88 MiB on Vanilla and 589.41 to 625.58 MiB on Spigot. The PillowMC range overlaps both others. Collection timing can move a sample substantially.

Calcite’s native runs in the standard study used the same machine, world and workload. Its 575.75 MiB loaded median lies inside the tuned PillowMC range. Calcite used 46.27 MiB less at idle and 168.20 MiB less after release. Three starts each give too little evidence to distinguish the two reliably under load.

The nine tuned starts logged no full collections. Median total time in GC pauses per start was 223 ms on PillowMC, 291 ms on Vanilla and 319 ms on Spigot. Their longest individual pauses were 6.5, 7.2 and 9.5 ms respectively.

#### Throughput and peak memory during generation

We generated fresh terrain twice per configuration on the **same PillowMC JAR**. Each pass used 16 workers, the Vector API, a 1,089-chunk warmup and four areas of 2,401 chunks. We reversed the area and profile order for the second pass. The verifier checked all 19,208 targets per configuration on disk from snapshots taken before shutdown. The table combines the two passes. Sustained throughput excludes the first measured area of each pass. Peak RSS here comes from Linux process high-water marks over each JVM’s lifetime, including startup and shutdown.

| 4 GiB settings | All chunks/s | Sustained chunks/s | CPU ms/chunk, all | Peak RSS, both passes | GC pauses, total |
| --- | ---: | ---: | ---: | ---: | ---: |
| Standard | 1,345.57 | 1,447.40 | 12.09 | 2,718.2 and 2,783.3 MiB | 1,245 ms |
| Tuned | 1,329.09 | 1,418.33 | 12.43 | 2,102.2 and 2,513.4 MiB | 1,480 ms |

Peak RSS fell by 23% in the first pass and 10% in the second. The tuned configuration generated 1.2% fewer chunks per second overall and 2.0% fewer after the first area. It consumed 2.8% more CPU time per chunk and logged 285 GC pauses against 150. Neither profile triggered a full GC. With two passes, small speed differences remain uncertain.

#### Launch settings

Place [elastic-linux.args](elastic-linux.args) alongside the JAR on a glibc Linux host using Temurin 25. Remove other JVM presets and conflicting allocator settings.

```sh
MALLOC_ARENA_MAX=4 java @elastic-linux.args -jar pillow.jar --nogui
```

This profile limits [glibc allocation arenas](https://sourceware.org/glibc/manual/latest/html_node/Memory-Allocation-Tunables.html) to four per process. It also enables [periodic G1 collection](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html) and [native heap trimming](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html). The 40 ms pause target is a tuning goal. Individual ticks and collections can take longer. Measure CPU use and tick latency with your own players and plugins before adopting these settings.

### Small Linux servers

[Raw measurements, GC summaries and build hashes](../results/small_ryzen_9900x.json) · [Launch profile](small-linux.args) · [Interactive charts](https://christianwdev.github.io/PillowMC/#memory)

All three servers ran the same saved world on two logical CPUs of the dedicated Ryzen 9 9900X. Each used the same Linux profile with a 96 MiB starting heap and a **512 MiB maximum Java heap**. The first four measurements are PSS. Peak RSS is the median of the three sampled peaks.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 351.45 MiB | 394.95 MiB | 473.30 MiB | 437.42 MiB | 542.55 MiB |
| Vanilla | 346.10 MiB | 405.49 MiB | 519.91 MiB | 470.45 MiB | 572.78 MiB |
| Spigot | 371.86 MiB | 428.32 MiB | 541.82 MiB | 512.00 MiB | 741.74 MiB |

With 1,024 targets loaded, PillowMC used **9.0% less process memory than Vanilla** and **12.6% less than Spigot**. The ranges across three starts were 471.22–479.15 MiB for PillowMC, 519.70–520.81 MiB for Vanilla and 536.01–542.54 MiB for Spigot. Vanilla had the lowest median at idle. The highest sampled PillowMC RSS was 554.8 MiB.

No JVM logged a full GC during these nine trials. The median total time in logged GC pauses per start was 550 ms on PillowMC, 652 ms on Vanilla and 847 ms on Spigot. The longest individual pauses were 19.4 ms, 16.5 ms and 27.9 ms respectively. These logs include startup through shutdown. A GC pause is only one component of tick latency.

The processor is still a desktop Ryzen. CPU affinity restricts concurrency and does not simulate the clock speed, storage or contention of a shared host. The OS imposed no 512 MiB process limit. **Leave room above the heap limit** for the runtime, thread stacks, caches, other processes and the OS. These results do not establish a minimum hosting plan.

To try it on a small Linux server using glibc and Temurin 25, put [small-linux.args](small-linux.args) next to the JAR. Remove other heap or collector presets and use the actual JAR filename.

```sh
java @small-linux.args -jar pillow.jar --nogui
```

The optional profile uses [G1 periodic collection](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html), compact headers, a narrower heap free-space range and [native heap trimming](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html). It can increase collection frequency. Watch tick latency, GC and process memory under your own workload. Larger worlds, long-distance flight and plugin caches may need a higher heap limit. The server JAR does not force any JVM settings or request GC to shrink the process.

#### Repeated unloading

In a separate [five-cycle stress test](../results/small_cycles_ryzen_9900x.json), each server ran once with the 512 MiB profile. We kept each JVM alive through five loads of 1,024 targets, checked every target before and after each measurement and required zero loaded targets after each release. The final sample followed an additional 20-second cooldown.

| Server | Loaded PSS across cycles | PSS on fifth release | PSS after cooldown |
| --- | ---: | ---: | ---: |
| PillowMC | 466.9–490.4 MiB | 531.3 MiB | 422.2 MiB |
| Spigot | 542.1–561.6 MiB | 717.0 MiB | 529.1 MiB |

Both JVMs sometimes used more resident memory just after release than during the load. Neither returned all the way to its idle footprint in this window. One start per server cannot establish long-term retention.

#### Plugin and gameplay checks

PillowMC and Spigot both passed the 512 MiB tests with [12 clients](../results/small_plugins_ryzen_9900x.json) and [48 clients](../results/small_plugins_48_ryzen_9900x.json). Both also passed the tuned 4 GiB tests with [12 clients](../results/elastic_plugins_ryzen_9900x.json) and [48 clients](../results/elastic_plugins_48_ryzen_9900x.json). WorldEdit, WorldGuard, LuckPerms, GriefPrevention, CoreProtect, PlaceholderAPI and Multiverse-Core were enabled. A probe checked the active JVM settings. Each server tracked 1,024 armor stands for 100 measured ticks and returned the expected 614,400 and 2,457,600 entity matches. Both servers used the same [loopback settings](../plugins/README.md#connected-clients), including paced logins and cramming protection for the 48-client test. These flat-world compatibility tests overlapped other checks. We exclude their timings from comparisons. They do not predict survival-server capacity.

We also reran the [seven plugin workloads through restart](../results/memory_operations_ryzen_9900x.json) with the same two binaries using the plugin suite's own 3 GiB heap ceiling. Both servers passed all write and read checks with 15 identical runtime dependency hashes. The [workload definitions](../plugins/README.md#seven-plugins-together) cover edits, region protections, claims, world creation, placeholders, permissions and block history.

A separate check under the small profile generated and verified 49 chunks on disk, compared their reload with Spigot, and exercised a normal flight route. These checks ran separately from the process measurements.

### Experimental C2 profiles

These experiments use the same PillowMC binary as the other memory tests. They keep the corresponding initial and maximum heaps. Each C2 experiment changes several settings together. The follow-up restores tiered compilation on the smaller heap.

- [Standard C2](standard-c2-linux.args) keeps the 512 MiB initial heap and 4 GiB ceiling. It disables tiered compilation, limits glibc to four arenas and requests native trimming every second.
- [Small C2](small-c2-linux.args) keeps the 96 MiB initial heap and 512 MiB ceiling. It disables tiered compilation, uses two arenas and shortens the intervals for native trimming and periodic G1 collection. It also adjusts the heap free-space range and GC pause goal.
- [Small tuned](small-tiered-linux.args) uses the Small C2 collector and allocator settings with the JVM’s default tiered compilation enabled. The [three follow-up runs](../results/tiered_small_ryzen_9900x.json) used the same two CPUs.

The [JDK 25 launcher reference](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html) describes how disabling tiered compilation also reduces the default reserved code cache. Reservation and resident memory differ. Check long-running plugin workloads for compilation warnings and tick spikes before adopting either profile.

#### Saved world

[24-CPU C2 runs](../results/c2_standard_ryzen_9900x.json) · [Two-CPU C2 and Calcite runs](../results/c2_small_ryzen_9900x.json)

Each row shows the median of three fresh starts. Ready time runs from process launch to the server’s ready message, including each server’s implementation-specific startup work. Loaded and released readings use process tree PSS. The last column shows the median sampled peak RSS. The 24-CPU control and native rows come from the standard study above. The two-CPU control is the small Linux study. We ran Calcite again on the same two CPUs as the small JVMs, alternating the order with PillowMC C2. The native server has no Java heap limit.

| Logical CPUs | Server | Ready | Loaded | After release | Peak RSS |
| ---: | --- | ---: | ---: | ---: | ---: |
| 24 | PillowMC | 3.47 s | 1007.79 MiB | 1026.89 MiB | 1030.05 MiB |
| 24 | PillowMC C2 | 4.43 s | 765.72 MiB | 756.68 MiB | 800.71 MiB |
| 24 | Calcite | 0.28 s | 575.75 MiB | 314.80 MiB | 622.80 MiB |
| 2 | PillowMC | 4.56 s | 473.30 MiB | 437.42 MiB | 542.55 MiB |
| 2 | PillowMC C2 | 6.08 s | 413.67 MiB | 346.12 MiB | 503.04 MiB |
| 2 | PillowMC tuned | 4.56 s | 446.31 MiB | 379.08 MiB | 542.59 MiB |
| 2 | Calcite | 0.26 s | 421.02 MiB | 239.70 MiB | 461.09 MiB |

With 24 CPUs and the same 512 MiB initial heap, C2 reduced loaded PSS by 242.07 MiB (24.0%). That closes 56% of the gap to Calcite, leaving 189.97 MiB. The tuned 4 GiB profile with a 96 MiB starting heap used less in this workload.

With two CPUs, C2 reduced loaded PSS by 59.63 MiB (12.6%). Its range of 409.19–428.04 MiB overlaps Calcite’s 419.16–421.31 MiB. Calcite used 133.47 MiB less at idle and 106.42 MiB less after release. C2 added 1.52 seconds to median startup compared with the regular small profile. The 512 MiB C2 runs peaked at up to 508.22 MiB RSS in this test and 604.9 MiB during generation.

The tuned 512 MiB follow-up used 5.7% less memory loaded and 13.3% less after release than the regular small profile. Its loaded range was 445.76 to 452.73 MiB. The largest RSS sample was 559.11 MiB. Median total GC pause time reached 648 ms with a longest pause of 24.3 ms.

None of the experimental profiles logged a full GC in the saved-world trials. Median total pause time was 109 ms for standard C2 and 577 ms for small C2. Their longest individual pauses were 10.7 and 17.7 ms respectively.

#### Fresh generation

The [24-CPU test](../results/c2_standard_generation_ryzen_9900x.json) used 16 workers and the same areas as the tuned 4 GiB experiment. The [two-CPU test](../results/c2_small_generation_ryzen_9900x.json) used two workers, a 169-chunk warmup and four areas of 289 chunks. In each pair we reversed the launch and area orders for the second pass. We verified all 19,208 and 2,312 measured targets per configuration respectively from pre-shutdown snapshots. Compare rows within each CPU setting. The standard launch here has its own two control runs.

| Configuration | First area, chunks/s | All chunks/s | Sustained chunks/s | CPU ms/chunk, all | Peak RSS, both passes |
| --- | ---: | ---: | ---: | ---: | ---: |
| Standard | 1,136.03 | 1,346.23 | 1,434.72 | 12.21 | 2,719.2 and 2,567.6 MiB |
| Standard C2 | 1,271.38 | 1,380.18 | 1,420.71 | 11.10 | 2,273.9 and 2,310.8 MiB |
| Small | 100.26 | 111.42 | 115.72 | 16.81 | 657.7 and 647.3 MiB |
| Small C2 | 78.73 | 101.06 | 111.61 | 17.39 | 591.4 and 604.9 MiB |
| Small, follow-up control | 95.38 | 110.97 | 117.37 | 16.93 | 678.8 and 641.9 MiB |
| Small tuned | 88.96 | 105.10 | 111.86 | 18.02 | 629.8 and 620.3 MiB |

The 4 GiB experiment used 9.1% less CPU per chunk with C2. Sustained throughput differed by 1.0%. The 512 MiB experiment showed a larger cost, especially in the first area. Small C2 generated 9.3% fewer chunks per second overall and 3.6% fewer in sustained windows. Both experimental profiles reduced peak RSS in both passes. In a [separate small-heap follow-up](../results/tiered_small_generation_ryzen_9900x.json), the tuned tiered profile gave up 5.3% overall and 4.7% in sustained windows against its paired control. These short runs do not predict steady-state performance.

#### Active tracking

[Standard runs](../results/c2_standard_plugins_ryzen_9900x.json) · [Small runs](../results/c2_small_plugins_ryzen_9900x.json) · [Small runs with tiered compilation](../results/tiered_small_plugins_ryzen_9900x.json)

Each row averages two starts with the Vector API, seven plugins, 48 loopback clients and 1,024 armor stands. We ran the control first and last. The probe required the expected launch settings, visibility packets and 2,457,600 query matches per start. It sampled PSS nine times during the last 41 measured ticks and requested a live histogram after timing. The tick columns average each start’s 50th and 95th percentiles over 100 ticks. These short samples include probe overhead and warmup effects. Each experiment has its own control.

| Launch | Process PSS | Live heap | Tick p50 | Tick p95 |
| --- | ---: | ---: | ---: | ---: |
| Standard | 1070.62 MiB | 232.81 MiB | 7.52 ms | 12.78 ms |
| Standard C2 | 904.60 MiB | 232.58 MiB | 6.90 ms | 15.40 ms |
| Small | 685.70 MiB | 206.55 MiB | 6.74 ms | 20.23 ms |
| Small C2 | 589.04 MiB | 206.75 MiB | 8.61 ms | 29.02 ms |
| Small, follow-up control | 687.68 MiB | 206.75 MiB | 6.12 ms | 22.70 ms |
| Small tuned | 643.01 MiB | 206.67 MiB | 6.83 ms | 26.25 ms |

C2 reduced process memory in both comparisons while live heap hardly changed. The higher p95 readings, especially on two CPUs, make C2 a poor default for latency-sensitive servers. Restoring tiered compilation with the new memory settings saved 44.67 MiB against its own control, with a 3.55 ms increase in average p95. Keep the regular small profile if tick latency matters more than this saving.

#### Trying the experimental profiles

Use one command on glibc Linux with Temurin 25. Keep the matching argument file beside the JAR. Remove other JVM presets first.

```sh
MALLOC_ARENA_MAX=4 java @standard-c2-linux.args -jar pillow.jar --nogui
MALLOC_ARENA_MAX=2 java @small-c2-linux.args -jar pillow.jar --nogui
MALLOC_ARENA_MAX=2 java @small-tiered-linux.args -jar pillow.jar --nogui
```

### Memory with 48 clients and seven plugins

[All eight starts](../results/elastic_connected_ryzen_9900x.json) · [Workload and plugin versions](../plugins/README.md#connected-clients)

In a separate experiment we used the tuned 4 GiB launch profile with the Vector API on 24 logical CPUs. The servers ran one at a time. Each ran first in two of the four pairs. The test checked all seven plugins, 48 connected clients, 1,024 armor stands, spawn and removal packets and 2,457,600 query matches per start.

| Server | Process PSS | Live Java heap |
| --- | ---: | ---: |
| PillowMC | 742.13 MiB | 209.90 MiB |
| Spigot | 796.56 MiB | 230.36 MiB |

The probe sampled the Java process every five ticks from tick 210 through 250, during active tracking. We took the median of the nine PSS samples for each start and the median across starts. After the last checks we requested one full-collection class histogram with clients connected. We exclude this diagnostic workload from timing comparisons.

PillowMC retained **8.9% less live heap** across these runs. Live heap ranged from 209.42 to 210.19 MiB on PillowMC and from 230.12 to 230.62 MiB on Spigot. Median process memory was 6.8% lower on PillowMC, with ranges of 713–758 MiB and 774–816 MiB respectively. The clients shared a small area of a flat world. These figures cannot predict the cost of players exploring separate regions.

### Live Java heap with 1,024 target chunks

[All nine histograms summarized by phase](../results/live_ryzen_9900x.json) · [Regression results](../results/memory_regressions_ryzen_9900x.json)

| Server | Idle | Loaded | After release |
| --- | ---: | ---: | ---: |
| PillowMC | 100.55 MiB | 161.10 MiB | 114.40 MiB |
| Vanilla | 122.70 MiB | 233.50 MiB | 135.55 MiB |
| Spigot | 111.64 MiB | 223.94 MiB | 125.33 MiB |

With all targets loaded, PillowMC used **31.0% less live heap than Vanilla** and **28.1% less than Spigot**. It held 34,656 to 34,680 chunk section objects, including neighbors. Spigot and Vanilla each held 69,312. Chunk wrappers account for most of the difference. Every server loaded all targets and retained zero sections after release. Between 10,675 and 10,694 sections per run used a word dictionary on PillowMC.

These were separate diagnostic runs with 24 logical CPUs, `-Xms512M -Xmx4G` and native memory tracking on every JVM. We used [HotSpot class histograms](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jcmd.html) after a full collection. This measures reachable Java objects and excludes unused heap pages, the JVM's own memory and other native allocations. Some diagnostics overlapped regression tests in other processes. We exclude these sessions from timing and process memory comparisons.

The same runs recorded [HotSpot native memory tracking](https://docs.oracle.com/en/java/javase/25/vm/native-memory-tracking.html) immediately after each histogram. With targets loaded, the median PillowMC JVM had **512 MiB of committed heap** and another **338.2 MiB of tracked commitments outside it**. The largest categories included metaspace (99.8 MiB), GC (80.9 MiB) and code (50.5 MiB). Tracking itself accounted for 8.7 MiB. After release, tracked commitments outside the heap fell to 315.7 MiB. Commitment differs from physical residency and tracking excludes some native allocations. Use the separate PSS measurements when estimating host memory.

The harness took an idle histogram, loaded all 1,024 targets together, measured again, removed tickets and waited ten seconds. Each capture added three seconds to settle. It checked every target before and after the loaded measurement and again after release. Each server ran once in each starting position.

### What the server keeps in memory

- **Block states.** Each block or fluid definition shares a table of possible states. Changing a property moves by a fixed stride in that table. The verifier compares every legal transition with Spigot and checks integer overflow in a custom definition.
- **Shapes and lighting.** Eighteen face support flags fit in one integer. At startup the server releases face shapes used to compute the flags. Later queries cache the faces they need. Wall materials share outline and collision shapes for the same arrangement of sides. We compare every support direction and all 10,368 wall states with Spigot.
- **Structure templates.** Decoded blocks can share immutable positions with coordinates from 0 to 15 on each axis. Block data and lists remain separate.
- **Light storage.** Saved layers can share repeated eight-byte rows within a layer when they save at least 256 bytes over the plain or trimmed representation. Copies expand independently on a write or a request for the mutable array. Both light caches drop references to removed layers even after their lookup entries have expired.
- **Saved sections.** Sections using four, five or six bits can store repeated 64-bit words in a local dictionary. The limits are 160, 224 and 256 distinct words respectively. Dense sections keep a plain array. A copy can share immutable storage until its first edit. Larger saved palettes build a reverse identity lookup only when needed. Reads add an index lookup, and packets reconstruct the original words including padding.
- **Chunk wrappers.** Spigot exposes the wrapped chunk’s sections but keeps some inherited biome edits private. The wrapper now creates those private sections on demand. Empty block and fluid tick queues defer their position index until scheduling.
- **World upgrades.** Legacy block conversion tables load on first use. The tests compare all 5,485 legacy keys and both initialization orders against Spigot. Plugins or world upgrades that need those tables still pay for them.
- **Heightmaps and idle workers.** Loaded maps retain packed values on edits. Generation can use writable column arrays. Terrain, lighting, staging and region I/O caches release idle buffers after three sweeps, one every 20 ticks.

The [server tests](../../docs/development.md) cover concurrent lookups, save snapshots, terrain, lighting, packet bytes, plugin callbacks and five flight routes. Bulk decoration can vary with scheduling on both servers. Replaying the same recorded orders lets the harness compare identical work.

### Standard measurement method

- PillowMC JAR SHA-256 beginning `6f377f1de69f`, Spigot `4666-Spigot-bed90fc-ffc5805`, Vanilla 26.3, Paper build 273 and Calcite nightly `65da8b78` from December 9, 2026. All four JVMs used Temurin 25.0.5.1+2 with `-Xms512M -Xmx4G`. The native server used its defaults.
- Seed `114862964781274189`, peaceful, view and simulation distances 10. The fixture has 4,096 verified FULL chunks with a 16-chunk border around the 32 × 32 target area. Targets are away from spawn. Each server manages its own additional chunks.
- Start at the server's ready message. Sample idle, force-load a 16 × 16 square, then expand to 32 × 32. Check every target with `execute if loaded` before and after each loaded phase. Remove all force-loads, wait ten seconds, sample the released state and check all 1,024 targets again.
- Each phase includes three seconds to settle followed by nine readings of `/proc/<pid>/smaps_rollup` at roughly 250 ms intervals. Take the median within each run and then across runs. The peak includes startup through the end of the workload, excluding shutdown. It uses simultaneous RSS samples from `statm` roughly every 100 ms plus the rollup readings. Brief spikes can be missed.
- The first round ran Calcite, PillowMC, Spigot, Vanilla and Paper in that order. Each subsequent round rotated by two positions. The JSON includes per-run phase medians, individual PSS readings in KiB and each run's sampled peak. The loaded-minus-idle value is the median of paired differences.

### Reproduce on Linux

Use a fresh working directory with Python 3, JDK 25 and an `assets/` directory containing `pillow.jar`, `spigot.jar`, `paper.jar`, `vanilla.jar`, the executable `calcite` and its `vanilla-26.3.data` cache. Supply `assets/eula.txt` only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). Set `repo` to this checkout and `bundle` to a previously started Spigot 26.3 server's extracted `bundler` directory. Keep the fixture and run directories on local storage.

```bash
set -eu
python3 "$repo/benchmarks/memory/measure.py" prepare
java -Xmx512M -cp "$bundle/versions/*:$bundle/libraries/*" \
  "$repo/scripts/tools/VerifyPregen.java" \
  fixture/world/dimensions/minecraft/overworld/region 1008 1008 1071 1071 --portable
python3 "$repo/benchmarks/memory/measure.py" measure --prefix verified \
  --engines calcite pillow spigot vanilla paper
python3 "$repo/benchmarks/memory/summarize.py" --prefix verified
# Run the following studies separately. Replace 2,4 with two available logical CPUs.
taskset -c 2,4 python3 "$repo/benchmarks/memory/budget.py" small
python3 "$repo/benchmarks/memory/budget.py" elastic
python3 "$repo/benchmarks/memory/budget.py" live
taskset -c 2,4 python3 "$repo/benchmarks/memory/cycles.py" --prefix small_cycles \
  --small-linux --cycles 5 --rounds 1

# Compile the disk verifier for the fresh generation runs.
classes="$PWD/classes"
mkdir -p "$classes"
javac -proc:none -cp "$bundle/versions/*:$bundle/libraries/*" \
  -d "$classes" "$repo/scripts/tools/VerifyPregen.java"
python3 "$repo/benchmarks/memory/elastic_generation.py" \
  --classpath "$classes:$bundle/versions/*:$bundle/libraries/*"
cp="$classes:$bundle/versions/*:$bundle/libraries/*"
python3 "$repo/benchmarks/memory/c2.py" standard
taskset -c 2,4 python3 "$repo/benchmarks/memory/c2.py" small
python3 "$repo/benchmarks/memory/c2.py" standard --classpath "$cp"
taskset -c 2,4 python3 "$repo/benchmarks/memory/c2.py" small --classpath "$cp"
taskset -c 2,4 python3 "$repo/benchmarks/memory/c2.py" small --tiered
taskset -c 2,4 python3 "$repo/benchmarks/memory/c2.py" small --tiered --classpath "$cp"
```

The harness keeps each server's console, timeline and results in a separate directory. Use a fresh prefix for another comparison. The summary rejects mismatched binaries, unexpected commands, swapped samples, missing workers, incomplete sample sets, differing CPU affinity and unreleased targets.

The small, tuned and live studies rotate PillowMC, Vanilla and Spigot by one starting position per round. Use `--summarize-only` to revalidate the saved trials. Each launch profile is identical across the three JVM servers. All process trials are serial and share the target checks and timings described above.

For the plugin runs, use the [verified plugin cache](../plugins/README.md#reproduce), set `PILLOW_JAR` and `SPIGOT_JAR` to absolute paths and run these commands in the checkout.

```sh
taskset -c 2,4 node benchmarks/plugins/tracking.mjs "$cache" --small-linux
taskset -c 2,4 node benchmarks/plugins/tracking.mjs "$cache" --small-linux --48
MALLOC_ARENA_MAX=4 node benchmarks/plugins/tracking.mjs "$cache" --elastic-linux
MALLOC_ARENA_MAX=4 node benchmarks/plugins/tracking.mjs "$cache" --elastic-linux --48
MALLOC_ARENA_MAX=4 node benchmarks/plugins/tracking.mjs "$cache" --elastic-linux --48 --memory
node benchmarks/plugins/tracking.mjs "$cache" --c2-pair --48
taskset -c 2,4 node benchmarks/plugins/tracking.mjs "$cache" --c2-pair --48 --small-linux
taskset -c 2,4 node benchmarks/plugins/tracking.mjs "$cache" --tiered-pair --48 --small-linux
PILLOW_TEST_PROFILE=small-linux taskset -c 2,4 node scripts/test.mjs \
  FlatPalette LegacyBlocks StateTransitions TickQueues ChunkWrappers SaveSnapshots Reload NormalFlight
```

`PILLOW_TEST_PROFILE` applies to test server launches. The standalone Java verifiers have their own heap settings. To export regression evidence, pass the output directories of a complete suite and the small-profile recheck to [regressions.py](regressions.py).
