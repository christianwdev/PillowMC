# Memory use on Minecraft 26.3

[Measurements, binary hashes and environment](../results/memory_ryzen_9900x.json) · [Repeated loading and JVM tuning](experiments.md) · [Benchmark index](../README.md)

The standard experiment used three fresh starts per server on an AMD Ryzen 9 9900X, Ubuntu 24.04.2, with all 24 logical CPUs. Each process opened a fresh copy of the same saved Vanilla Overworld. No players, plugins, forced garbage collection or heap pretouch. The servers ran one at a time.

### Standard process memory in MiB

The first four columns show median **proportional set size** (PSS). Linux charges private pages in full and divides shared pages among processes that map them. The last column is the median **sampled peak resident set size** (RSS), which counts shared mappings in full. Both metrics include the whole server session, including Calcite's launcher and worker.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| Calcite | 323.04 | 420.33 | 579.72 | 317.07 | 625.66 |
| PillowMC | 835.20 | 922.14 | 1,031.91 | 1,032.53 | 1,036.36 |
| Vanilla | 929.18 | 1,030.19 | 1,056.58 | 1,069.57 | 1,073.73 |
| Spigot | 898.59 | 1,020.01 | 1,037.24 | 1,167.41 | 1,170.91 |
| Paper | 1,364.47 | 1,409.61 | 1,432.58 | 1,452.76 | 1,459.43 |

With 1,024 targets, the PillowMC median was 24.67 MiB less than Vanilla, 5.33 MiB less than Spigot, 400.67 MiB less than Paper and 452.19 MiB more than Calcite. PillowMC ranged from 1,005.20 to 1,050.09 MiB and Vanilla from 1,049.53 to 1,087.62 MiB. The observed ranges overlap. Three starts per server give limited precision.

Calcite returned close to its idle footprint within the observation window. All 15 runs released every target. JVMs can retain committed pages after objects become unreachable. These short measurements cannot establish a leak or predict steady-state usage with players. Loading neighbors, startup compilation, Paper's initial world migration, caches and server-specific defaults all contribute to the totals. Dividing the difference by 1,024 would give a misleading estimate of chunk size.

### Small Linux servers

[Raw measurements, GC summaries and build hashes](../results/small_ryzen_9900x.json) · [Launch profile](small-linux.args) · [Interactive charts](https://christianwdev.github.io/PillowMC/#memory)

All three servers ran the same saved world on two logical CPUs of the dedicated Ryzen 9 9900X. Each used the same Linux profile with a 96 MiB starting heap and a **512 MiB maximum Java heap**. The first four measurements are PSS. Peak RSS is the median of the three sampled peaks.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| PillowMC | 379.72 MiB | 399.95 MiB | 501.32 MiB | 465.20 MiB | 568.13 MiB |
| Vanilla | 361.09 MiB | 408.41 MiB | 518.45 MiB | 495.41 MiB | 571.87 MiB |
| Spigot | 370.83 MiB | 451.30 MiB | 541.17 MiB | 533.94 MiB | 743.09 MiB |

At 1,024 targets, PillowMC used **17.13 MiB less process memory than Vanilla** and **39.85 MiB less than Spigot**. PillowMC ranged from 497.1 to 502.0 MiB and Vanilla from 517.5 to 523.4 MiB. Vanilla had the lowest median at idle. The highest sampled PillowMC RSS was 578.3 MiB. The small difference in median peak RSS between Vanilla and PillowMC falls inside the run-to-run variation.

No JVM logged a full GC during these nine trials. The median total time in logged GC pauses per start was 547 ms on PillowMC, 652 ms on Vanilla and 863 ms on Spigot. The longest single pauses across the three runs were 23.6 ms, 15.1 ms and 20.0 ms respectively. These logs include startup through shutdown. A GC pause is only one component of tick latency.

The processor is still a desktop Ryzen. CPU affinity restricts concurrency and does not simulate the clock speed, storage or contention of a shared host. The OS imposed no 512 MiB process limit. **Leave room above the heap limit** for the runtime, thread stacks, caches, other processes and the OS. These results do not establish a minimum hosting plan.

To try it on a small Linux server using glibc and Temurin 25, put [small-linux.args](small-linux.args) next to the JAR. Remove other heap or collector presets and use the actual JAR filename.

```sh
java @small-linux.args -jar pillow.jar --nogui
```

The optional profile uses [G1 periodic collection](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html), compact headers, a narrower heap free-space range and [native heap trimming](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html). It can increase collection frequency. Watch tick latency, GC and process memory under your own workload. Larger worlds, long-distance flight and plugin caches may need a higher heap limit. The server JAR does not force any JVM settings or request GC to shrink the process.

#### Plugin and gameplay checks

The same profile passed [12-client](../results/small_plugins_ryzen_9900x.json) and [48-client](../results/small_plugins_48_ryzen_9900x.json) checks with WorldEdit, WorldGuard, LuckPerms, GriefPrevention, CoreProtect, PlaceholderAPI and Multiverse-Core. A probe checked the JVM's actual heap limit and processor count. Each server tracked 1,024 armor stands for 100 measured ticks and returned the expected 614,400 and 2,457,600 entity matches. Both servers used the same [loopback settings](../plugins/README.md#connected-clients), including paced logins and cramming protection for the 48-client test. This short compatibility test uses a flat world. It does not predict survival-server capacity.

A separate check under the small profile generated and verified 49 chunks on disk, compared their reload with Spigot, and exercised a normal flight route. These checks ran separately from the process measurements.

### Live Java heap with 1,024 target chunks

[All nine histograms summarized by phase](../results/live_ryzen_9900x.json) · [Regression results](../results/memory_regressions_ryzen_9900x.json)

| Server | Idle | Loaded | After release |
| --- | ---: | ---: | ---: |
| PillowMC | 112.69 MiB | 184.87 MiB | 128.42 MiB |
| Vanilla | 122.55 MiB | 234.28 MiB | 135.27 MiB |
| Spigot | 111.78 MiB | 224.63 MiB | 124.89 MiB |

At full load PillowMC used **21.1% less live heap than Vanilla** and **17.7% less than Spigot**. After unloading, Spigot retained 3.53 MiB less than PillowMC. All nine runs finished with zero chunk sections in the heap histogram.

These were separate diagnostic runs with 24 logical CPUs, `-Xms512M -Xmx4G` and native memory tracking on every JVM. We used [HotSpot class histograms](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jcmd.html) after a full collection. This measures reachable Java objects and excludes unused heap pages, the JVM's own memory and other native allocations. Some diagnostics overlapped regression tests in other processes. We exclude these sessions from timing and process memory comparisons.

The harness took an idle histogram, loaded all 1,024 targets together, measured again, removed tickets and waited ten seconds. Each capture added three seconds to settle. It checked every target before and after the loaded measurement and again after release. Each server ran once in each starting position.

### Where the memory went

- **Saved sections.** A four-bit block section has 256 rows of 16 blocks. Where at most 160 rows are distinct, a local dictionary stores each unique 64-bit word once, plus one byte per row. A section at the cutoff needs 1,536 bytes of array payload instead of 2,048. Dense sections keep their ordinary representation. These runs used dictionaries in 8,700 to 8,702 sections, including neighbors. Copies can share the immutable rows. The first edit expands a private array. Reading a block adds an index lookup and encoding a packet reconstructs the rows. A local loop over compressed sections was slower than reading plain rows. Disk and packet encodings stay unchanged.
- **Heightmaps.** Loaded maps continue using their packed values, including on edits. Fresh generation can use a separate writable column array until the map is replaced.
- **Block states.** Eighteen face support flags fit in a single integer. Nontrivial occlusion faces are computed on demand and cached by the voxel shape. The verifier checks every registered block state against direct evaluation.
- **Idle workers.** Terrain, lighting, flat staging and region I/O caches release their references after three inactive sweeps. A sweep runs every 20 server ticks. An operation holding a buffer can finish safely. Returning memory to the OS still depends on the JVM.

The [server tests](../../docs/development.md) include mutation during save snapshots, cold concurrent face lookups, all six heightmap types and packet parity. The initial palette test required backing-array identity even for compressed snapshots. The corrected test checks that invariant for ordinary arrays and verifies isolation for compressed storage. All 51 cases passed across the initial run and recheck on the same binaries.

### Standard measurement method

- PillowMC JAR SHA-256 beginning `8343d41551ab`, Spigot `4666-Spigot-bed90fc-ffc5805`, Vanilla 26.3, Paper build 273 and Calcite nightly `65da8b78` from December 9, 2026. All four JVMs used Temurin 25.0.5.1+2 with `-Xms512M -Xmx4G`. The native server used its defaults.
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
python3 "$repo/benchmarks/memory/budget.py" live
```

The harness keeps each server's console, timeline and results in a separate directory. Use a fresh prefix for another comparison. The summary rejects mismatched binaries, unexpected commands, swapped samples, missing workers, incomplete sample sets, differing CPU affinity and unreleased targets.

The small and live studies rotate PillowMC, Vanilla and Spigot by one starting position per round. Use `--summarize-only` to revalidate the saved trials. The small profile is identical across all three servers. All process trials are serial and share the target checks and timings described above.

For the plugin runs, use the [verified plugin cache](../plugins/README.md#reproduce), set `PILLOW_JAR` and `SPIGOT_JAR` to absolute paths and run these commands in the checkout.

```sh
taskset -c 2,4 node benchmarks/plugins/tracking.mjs "$cache" --small-linux
taskset -c 2,4 node benchmarks/plugins/tracking.mjs "$cache" --small-linux --48
profile=$(grep '^-' benchmarks/memory/small-linux.args | paste -sd' ' -)
_JAVA_OPTIONS="$profile" taskset -c 0,1 node scripts/test.mjs FlatPalette Reload NormalFlight
```
