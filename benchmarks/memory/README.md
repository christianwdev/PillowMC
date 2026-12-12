# Memory use on Minecraft 26.3

[Measurements, binary hashes and environment](../results/memory_ryzen_9900x.json) · [Repeated loading and JVM tuning](experiments.md) · [Benchmark index](../README.md)

The standard experiment used three fresh starts per server on an AMD Ryzen 9 9900X, Ubuntu 24.04.2, with all 24 logical CPUs. Each process opened a fresh copy of the same saved Vanilla Overworld. No players, plugins, forced garbage collection or heap pretouch. The servers ran one at a time.

### Standard process memory in MiB

The first four columns show median **proportional set size** (PSS). Linux charges private pages in full and divides shared pages among processes that map them. The last column is the median **sampled peak resident set size** (RSS), which counts shared mappings in full. Both metrics include the whole server session, including Calcite's launcher and worker.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| Calcite | 321.77 | 416.28 | 576.16 | 315.50 | 623.31 |
| PillowMC | 822.66 | 909.03 | 1,012.48 | 1,021.99 | 1,025.10 |
| Vanilla | 899.74 | 972.52 | 998.63 | 1,025.71 | 1,028.81 |
| Spigot | 884.19 | 998.48 | 1,022.87 | 1,135.60 | 1,138.75 |
| Paper | 1,335.52 | 1,400.31 | 1,421.46 | 1,438.60 | 1,444.50 |

With 1,024 targets loaded, the PillowMC median was 10.39 MiB below Spigot and 13.85 MiB above Vanilla. All three ranges overlapped. PillowMC ranged from 1,010.58 to 1,041.70 MiB, Spigot from 998.31 to 1,061.49 MiB and Vanilla from 968.21 to 1,096.07 MiB. With only three starts, these small differences tell us little about their relative performance. Paper used 408.98 MiB more than PillowMC, and Calcite used 436.32 MiB less.

Calcite returned close to its idle footprint within the observation window. All 15 runs released every target. JVMs can retain committed pages after objects become unreachable. These short measurements cannot establish a leak or predict steady-state usage with players. Loading neighbors, startup compilation, Paper's initial world migration, caches and server-specific defaults all contribute to the totals. Dividing the difference by 1,024 would give a misleading estimate of chunk size.

### Tuned 4 GiB heap on Linux

[Raw measurements and GC summaries](../results/elastic_ryzen_9900x.json) · [Launch profile](elastic-linux.args) · [Generation results](../results/elastic_generation_ryzen_9900x.json)

All three JVM servers used 24 logical CPUs, a 96 MiB starting heap and a 4 GiB maximum. The first four columns show median PSS. Peak RSS is the median of the sampled peaks.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 488.45 MiB | 452.79 MiB | 564.47 MiB | 517.83 MiB | 676.52 MiB |
| Vanilla | 375.27 MiB | 464.77 MiB | 803.40 MiB | 553.45 MiB | 854.66 MiB |
| Spigot | 387.23 MiB | 474.50 MiB | 611.67 MiB | 597.25 MiB | 1122.15 MiB |

Against the standard launch of the same JAR, the tuned settings reduced PillowMC's median PSS by **44.2% with all targets loaded** and **49.3% after release**. Loaded PSS ranged from 529.06 to 709.10 MiB on PillowMC, 578.33 to 920.06 MiB on Vanilla and 594.23 to 619.01 MiB on Spigot. The three ranges overlap. PillowMC had the highest idle median. Collection timing can move a sample substantially, even below an earlier phase with fewer chunks.

Calcite's native runs in the standard study used the same machine, world and workload. Its 576.16 MiB loaded median lies inside the tuned PillowMC range. Calcite stayed lower at idle and after release. These results support a similar loaded footprint in this test, with no clear winner under load.

The nine tuned starts logged no full collections. Median total time in GC pauses per start was 240 ms on PillowMC, 268 ms on Vanilla and 342 ms on Spigot. Their longest individual pauses were 7.4, 7.6 and 9.1 ms respectively.

#### Throughput and peak memory during generation

We generated fresh terrain twice per configuration on the **same PillowMC JAR**. Each pass used 16 workers, the Vector API, a 1,089-chunk warmup and four areas of 2,401 chunks. We reversed the area and profile order for the second pass. The verifier checked all 19,208 targets per configuration on disk from snapshots taken before shutdown. The table combines the two passes. Sustained throughput excludes the first measured area of each pass. Peak RSS here comes from Linux process high-water marks over each JVM’s lifetime, including startup and shutdown.

| 4 GiB settings | All chunks/s | Sustained chunks/s | CPU ms/chunk, all | Peak RSS, both passes | GC pauses, total |
| --- | ---: | ---: | ---: | ---: | ---: |
| Standard | 1,364.40 | 1,446.39 | 12.12 | 2,473.5 and 2,621.9 MiB | 1,219 ms |
| Tuned | 1,361.50 | 1,436.72 | 12.65 | 1,955.0 and 1,997.5 MiB | 1,600 ms |

The tuned profile cut peak RSS by 21–24% across corresponding passes. Overall throughput differed by 0.2% and sustained throughput by 0.7%. Two passes give little precision for those differences. The tuned runs used 4.4% more CPU time per chunk and logged 309 GC pauses against 143. Neither profile triggered a full GC during these runs. This is a throughput check on fresh generation, separate from the saved-world memory comparison.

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
| PillowMC | 366.42 MiB | 411.03 MiB | 478.26 MiB | 470.56 MiB | 555.34 MiB |
| Vanilla | 354.15 MiB | 412.17 MiB | 518.37 MiB | 488.80 MiB | 580.23 MiB |
| Spigot | 375.54 MiB | 440.17 MiB | 550.70 MiB | 561.40 MiB | 746.39 MiB |

With 1,024 targets loaded, PillowMC used **7.7% less process memory than Vanilla** and **13.2% less than Spigot**. The ranges across three starts were 476.17–497.10 MiB for PillowMC, 518.17–519.08 MiB for Vanilla and 544.00–552.67 MiB for Spigot. Vanilla had the lowest median at idle. The highest sampled PillowMC RSS was 565.0 MiB.

No JVM logged a full GC during these nine trials. The median total time in logged GC pauses per start was 551 ms on PillowMC, 730 ms on Vanilla and 867 ms on Spigot. The longest individual pauses were 26.3 ms, 28.1 ms and 20.9 ms respectively. These logs include startup through shutdown. A GC pause is only one component of tick latency.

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
| PillowMC | 471.9–488.1 MiB | 526.5 MiB | 400.3 MiB |
| Spigot | 539.5–555.6 MiB | 723.3 MiB | 529.9 MiB |

Both JVMs sometimes used more resident memory just after release than during the load. Neither returned all the way to its idle footprint in this window. One start per server cannot establish long-term retention.

#### Plugin and gameplay checks

PillowMC and Spigot both passed the 512 MiB tests with [12 clients](../results/small_plugins_ryzen_9900x.json) and [48 clients](../results/small_plugins_48_ryzen_9900x.json). Both also passed the tuned 4 GiB tests with [12 clients](../results/elastic_plugins_ryzen_9900x.json) and [48 clients](../results/elastic_plugins_48_ryzen_9900x.json). WorldEdit, WorldGuard, LuckPerms, GriefPrevention, CoreProtect, PlaceholderAPI and Multiverse-Core were enabled. A probe checked the active JVM settings. Each server tracked 1,024 armor stands for 100 measured ticks and returned the expected 614,400 and 2,457,600 entity matches. Both servers used the same [loopback settings](../plugins/README.md#connected-clients), including paced logins and cramming protection for the 48-client test. These flat-world compatibility tests overlapped other checks. We exclude their timings from comparisons. They do not predict survival-server capacity.

We also reran the [seven plugin workloads through restart](../results/memory_operations_ryzen_9900x.json) with the same two binaries using the plugin suite's own 3 GiB heap ceiling. Both servers passed all write and read checks with 15 identical runtime dependency hashes. The [workload definitions](../plugins/README.md#seven-plugins-together) cover edits, region protections, claims, world creation, placeholders, permissions and block history.

A separate check under the small profile generated and verified 49 chunks on disk, compared their reload with Spigot, and exercised a normal flight route. These checks ran separately from the process measurements.

### Memory with 48 clients and seven plugins

[All eight starts](../results/elastic_connected_ryzen_9900x.json) · [Workload and plugin versions](../plugins/README.md#connected-clients)

In a separate experiment we used the tuned 4 GiB launch profile with the Vector API on 24 logical CPUs. The servers ran one at a time. Each ran first in two of the four pairs. The test checked all seven plugins, 48 connected clients, 1,024 armor stands, spawn and removal packets and 2,457,600 query matches per start.

| Server | Process PSS | Live Java heap |
| --- | ---: | ---: |
| PillowMC | 752.67 MiB | 213.09 MiB |
| Spigot | 772.00 MiB | 230.10 MiB |

The probe sampled the Java process every five ticks from tick 210 through 250, during active tracking. We took the median of the nine PSS samples for each start and the median across starts. After the last checks we requested one full-collection class histogram with clients connected. We exclude this diagnostic workload from timing comparisons.

PillowMC retained **7.4% less live heap** across these runs. Live heap ranged from 212.71 to 213.56 MiB on PillowMC and from 229.69 to 230.41 MiB on Spigot. Median process memory differed by 2.5%, with overlapping ranges of 734–761 MiB and 737–816 MiB. The clients shared a small area of a flat world. These figures cannot predict the cost of players exploring separate regions.

### Live Java heap with 1,024 target chunks

[All nine histograms summarized by phase](../results/live_ryzen_9900x.json) · [Regression results](../results/memory_regressions_ryzen_9900x.json)

| Server | Idle | Loaded | After release |
| --- | ---: | ---: | ---: |
| PillowMC | 104.00 MiB | 168.14 MiB | 118.72 MiB |
| Vanilla | 122.78 MiB | 235.08 MiB | 135.53 MiB |
| Spigot | 111.42 MiB | 224.48 MiB | 124.73 MiB |

With all targets loaded, PillowMC used **28.5% less live heap than Vanilla** and **25.1% less than Spigot**. It held 34,656 chunk section objects, including neighbors. Spigot and Vanilla each held 69,312. The difference comes from the private sections in chunk wrappers. Every server loaded all targets and retained zero sections after release. Between 10,674 and 10,684 sections per run used a word dictionary on PillowMC.

These were separate diagnostic runs with 24 logical CPUs, `-Xms512M -Xmx4G` and native memory tracking on every JVM. We used [HotSpot class histograms](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jcmd.html) after a full collection. This measures reachable Java objects and excludes unused heap pages, the JVM's own memory and other native allocations. Some diagnostics overlapped regression tests in other processes. We exclude these sessions from timing and process memory comparisons.

The same runs recorded [HotSpot native memory tracking](https://docs.oracle.com/en/java/javase/25/vm/native-memory-tracking.html) immediately after each histogram. With targets loaded, the median PillowMC JVM had **512 MiB of committed heap** and another **334.2 MiB of tracked commitments outside it**. The largest categories included metaspace (99.8 MiB), GC (81.3 MiB) and code (48.9 MiB). Tracking itself accounted for 8.6 MiB. After release, tracked commitments outside the heap fell to 315.2 MiB. Commitment differs from physical residency and tracking excludes some native allocations. Use the separate PSS measurements when estimating host memory.

The harness took an idle histogram, loaded all 1,024 targets together, measured again, removed tickets and waited ten seconds. Each capture added three seconds to settle. It checked every target before and after the loaded measurement and again after release. Each server ran once in each starting position.

### What the server keeps in memory

- **Block states.** Each block or fluid definition shares a table of possible states. Changing a property moves by a fixed stride in that table. The verifier compares every legal transition with Spigot and checks integer overflow in a custom definition.
- **Shapes and lighting.** Eighteen face support flags fit in one integer. At startup the server releases face shapes used to compute the flags. Later queries cache the faces they need. Both light caches drop references to removed layers even after their lookup entries have expired.
- **Saved sections.** Sections using four, five or six bits can store repeated 64-bit words in a local dictionary. The limits are 160, 224 and 256 distinct words respectively. Dense sections keep a plain array. A copy can share immutable storage until its first edit. Larger saved palettes build a reverse identity lookup only when needed. Reads add an index lookup, and packets reconstruct the original words including padding.
- **Chunk wrappers.** Spigot exposes the wrapped chunk’s sections but keeps some inherited biome edits private. The wrapper now creates those private sections on demand. Empty block and fluid tick queues defer their position index until scheduling.
- **World upgrades.** Legacy block conversion tables load on first use. The tests compare all 5,485 legacy keys and both initialization orders against Spigot. Plugins or world upgrades that need those tables still pay for them.
- **Heightmaps and idle workers.** Loaded maps retain packed values on edits. Generation can use writable column arrays. Terrain, lighting, staging and region I/O caches release idle buffers after three sweeps, one every 20 ticks.

The [server tests](../../docs/development.md) cover concurrent lookups, save snapshots, terrain, lighting, packet bytes, plugin callbacks and five flight routes. Bulk decoration can vary with scheduling on both servers. Replaying the same recorded orders lets the harness compare identical work.

### Standard measurement method

- PillowMC JAR SHA-256 beginning `76ccdc1efa3e`, Spigot `4666-Spigot-bed90fc-ffc5805`, Vanilla 26.3, Paper build 273 and Calcite nightly `65da8b78` from December 9, 2026. All four JVMs used Temurin 25.0.5.1+2 with `-Xms512M -Xmx4G`. The native server used its defaults.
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
PILLOW_TEST_PROFILE=small-linux taskset -c 2,4 node scripts/test.mjs \
  FlatPalette LegacyBlocks StateTransitions TickQueues ChunkWrappers SaveSnapshots Reload NormalFlight
```

`PILLOW_TEST_PROFILE` applies to test server launches. The standalone Java verifiers have their own heap settings. To export regression evidence, pass the output directories of a complete suite and the small-profile recheck to [regressions.py](regressions.py).
