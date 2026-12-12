# PillowMC

PillowMC is a Java 25 performance fork of **Spigot 26.3**. Its goal is faster world generation, chunk I/O and server ticks while preserving Minecraft behavior and Bukkit/Spigot plugin compatibility. The tests below cover specific seeds, workloads and plugins. Exact parity remains a goal.

## Current development build

### Storage and one-core generation

[Compact build results](benchmarks/results/compact_ryzen_9900x.json) cover two passes in opposite orders on the Ryzen 9 9900X. Both new modes write standard zlib Anvil chunks. The JDK writer remains the default. For users who enable the native writer, **keep its default level 6**. It used 0.8% less region storage and 1.0% less archive space than the earlier JDK runs. On CPU 3 it reached 228.29 sustained chunks/s versus 223.56 for the previous Calcite run. First-area throughput still trailed Calcite by 12.2%. See [configuration and replay commands](benchmarks/docker/README.md#optional-libdeflate-chunk-saves).

| CPU | Build | First chunks/s | Sustained chunks/s | CPU ms/chunk | JIT share | Regions MiB | Archive MiB |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | Earlier JDK | 178.48 | 202.92 | 4.865 | 5.47% | 522.46 | 314.46 |
| 10 | Earlier native 1 | 191.23 | 230.19 | 4.280 | 5.57% | 552.59 | 344.91 |
| 10 | Adaptive | 190.89 | 227.01 | 4.342 | 6.16% | 519.25 | 324.53 |
| 10 | Earlier Calcite | 225.35 | 227.31 | 4.362 | — | — | — |
| 3 | Native 6 | 195.47 | 228.29 | 4.310 | 5.78% | 518.33 | 311.36 |
| 3 | Earlier Calcite | 222.67 | 223.56 | 4.434 | — | — | — |

The experimental adaptive writer starts at level 4 and retries at level 6 when a record barely spills into another 4 KiB sector. Replaying 33,800 identical JDK records triggered 3,822 retries and 36 JDK fallbacks. It used 77,245 sectors, down from 77,981. All native results decompressed to the original bytes. In fresh worlds, adaptive compression used 0.6% less region storage and 3.2% more archive space than the earlier JDK runs. The extra complexity did not show a clear speed advantage over level 6.

Storage columns sum the whole overworld terrain region directories across both passes after shutdown, including spawn and neighboring chunks. Archives use tar and zstd level 3. Timers include compilation and the save flush. First covers two areas and sustained covers the six later areas, weighted by elapsed time. CPU cost and compiler share cover sustained generation. The new modes ran concurrently on separate logical CPUs with separate L3 caches. Compare throughput within each CPU group. Reference runs are from earlier sessions. With one seed and two orders, a small lead can fall within run variation.

During cave carving, single-block surface queries now evaluate only the needed branches of built-in rule trees. Custom rules keep the original compiler. A diagnostic build confirmed that both evaluators agreed on at least 60,000 positions. Independent snapshot reads verified all 67,600 targets across the two final configurations. Multi-worker adaptive generation verified 16,641 FULL chunks before shutdown. Stock Spigot and PillowMC agreed on 81 reloaded chunks including lighting and packets. Terrain, fresh lighting, plugin callbacks and both fixed decoration orders passed. Unrestricted hybrid generation still varied between stock runs.

### Earlier one-core measurements with compilation and saving included

In the [Ryzen 9 9900X measurements](benchmarks/results/tuned_ryzen_9900x.json), both engines ran their own pregen commands on the same seed. Each process warmed up at spawn, then generated four fresh areas. The second pass reversed their order. The first-area rate combines the first measurement from each pass. Sustained throughput divides the total chunks in the other six areas by their total elapsed time. Each timer runs through the acknowledgement of `save-all flush`. Copies and verification run between timers.

| Logical CPU | Build and compression | First area, chunks/s | Sustained, chunks/s | Sustained CPU ms/chunk | Sustained compiler CPU |
| ---: | --- | ---: | ---: | ---: | ---: |
| 10 | Previous PillowMC, JDK | 175.70 | 196.56 | 5.027 | 4.83% |
| 10 | PillowMC, JDK default | 178.48 | 202.92 | 4.865 | 5.47% |
| 10 | PillowMC, libdeflate 6 | 190.27 | 220.47 | 4.477 | 5.78% |
| 10 | PillowMC, libdeflate 1 repeat | 191.23 | 230.19 | 4.280 | 5.57% |
| 10 | Previous Calcite run | 225.35 | 227.31 | 4.362 | — |
| 3 | PillowMC, libdeflate 1 | 192.91 | 231.47 | 4.254 | 6.05% |
| 3 | Calcite, fresh run | 222.67 | 223.56 | 4.434 | — |

With the JDK writer, sustained throughput rose 3.2% on CPU 10. The fresh comparison on CPU 3 put PillowMC with libdeflate level 1 **3.5% ahead on sustained throughput** and **13.4% behind on the first area**. The faster setting used 7.6% more target Anvil sectors than the JDK writer across the same 33,800 PillowMC chunks. Level 6 used 1.0% fewer. These figures exclude unused space and non-target chunks.

The first two CPU groups overlapped on separate cores with separate L3 caches and shared NVMe storage. Compare results within each group. A separate level 1 repeat ran on CPU 10 after both groups finished. It reached 230.19 sustained chunks/s, 17.1% above the previous PillowMC run and 1.3% above the earlier Calcite run on that core. The earlier CPU 10 references used the same harness and machine in a previous session. Each area has 4,225 PillowMC targets and 4,096 Calcite targets because of different edge conventions. The results cover one seed and two orders. They do not establish general language performance or a change in live-server tick time.

### Terrain and Anvil saves

Noise chunks now return cached density buffers after carving. Aquifer queries reuse the same twelve ranked distances for the barrier check and preserve the higher-index tie break. Ore generation rejects rows whose cell centers are already outside the sphere. The Perlin kernel handles runs of eight Y samples in the same lattice cell with the Vector API, retaining the scalar tail and ordinary Java fallback.

Biome lookup can skip a tree walk when depth alone rules out the common surface entries and no remaining entry improves the previous match. Trees without two dominant point depths or with more than eight exceptions use the general search. Skylight propagation reads opacity and shape flags from flat section IDs when the source has an empty occlusion shape.

Scheduled block and fluid ticks use the 26.3 NBT fields directly for registered types. Unregistered types go through the original codec. The optional libdeflate writer produces standard zlib Anvil records. The JDK writer remains the default. See [compression settings and checks](benchmarks/docker/README.md#optional-libdeflate-chunk-saves) for the runtime options.

In separate Flight Recorder runs over the same two later areas, estimated allocation at the density buffer constructor fell from 849 MB to 29 MB. Total estimated allocations fell from 13.86 GB to 11.33 GB. These are weighted samples across 8,450 targets per build. The profile runs used different cores and are excluded from throughput measurements.

### Compatibility checks on the earlier tuned build

- Stock Spigot and PillowMC matched on two terrain seeds, fresh lighting and packet bytes, lighting updates, plugin callbacks and custom generators. Unrestricted hybrid generation varied on both engines, including two stock runs. Both servers matched when replaying either recorded decoration order.
- A separate multi-worker generation with libdeflate level 6 verified 16,641 FULL chunks before shutdown. Stock Spigot and PillowMC reloaded the same saved world and matched on 81 sampled chunks, including lighting and packets. Cancellation preserved an existing forced chunk.
- [Scheduled tick and compression tests](scripts/tools/VerifyChunkWrites.java) checked 9,037 scheduled ticks against Minecraft's codec and tested zlib round trips with both writers and an unavailable library. [Terrain tests](scripts/tools/VerifyTerrainKernels.java) checked 100,000 aquifer rankings and 429,030 exact samples in each noise mode. The [biome](scripts/tools/VerifyBiomeLookup.java) and [buffer](scripts/tools/VerifyDensityBuffers.java) tests covered 320,000 queries and 1,000 nested cache lifetimes.

### Previous baseline for first area and sustained generation on one CPU

The [pregen runner](benchmarks/docker/README.md#first-area-and-sustained-generation) now times both servers through an explicit `save-all flush` acknowledgement. It checks every target before the next command. The [Ryzen 9 9900X results](benchmarks/results/sustained_ryzen_9900x.json) include the original single-area workload and two four-area passes on the same server builds. Each process used one logical CPU, a radius-32 warmup at spawn, and radius-32 measurements in a fresh world. Each PillowMC area has 4,225 targets and each Calcite area has 4,096.

| Workload | PillowMC chunks/s | Calcite chunks/s | PillowMC below Calcite | PillowMC compiler share |
| --- | ---: | ---: | ---: | ---: |
| Original single area, median of three runs | 159.03 | 208.76 | 23.8% | 13.2% |
| First area, both orders | 175.70 | 225.35 | 22.0% | 13.3% |
| Sustained, areas 2–4 in both orders | 196.56 | 227.31 | 13.5% | 4.8% |
| Last area alone, both orders | 203.23 | 224.36 | 9.4% | 2.5% |

Each four-area pass kept one server running. The second pass reversed both the engine order and the areas. The first and last rows of the four-area experiment therefore measure the same two locations. The original single-area test always uses one of those locations. The combined rates divide total chunks by total elapsed time, including compilation and saving. Verification between commands is untimed. The final area is part of the sustained result. Two orders are enough to reveal sensitivity to terrain and warmup, but cannot establish a stable long-run rate.

Across the six later areas, PillowMC used 5.03 CPU ms/chunk and Calcite used 4.36. HotSpot compiler threads accounted for about 0.24 ms/chunk, leaving roughly 0.42 ms/chunk of the difference in other work. Removing compilation would also change how quickly the generated code runs.

In a separate PillowMC run, Java Flight Recorder collected 7,392 CPU samples from Java threads during areas 2 and 3. Region-file compression was the active call in 1,176 samples (15.9%), ore vein placement in 369 (5.0%) and aquifer substance selection in 260 (3.5%). These shares identify where PillowMC spends time. Estimating the gain from any change requires a separate comparison.

### World generation and block positions

Sculk generation reuses three mutable positions inside each spread call. Each attempt checks the current blocks and reuses the support it just read. Accepted positions are immutable before chunk postprocessing and Bukkit events. Cancelling a placement still consumes that direction. Live spreading and external predicates keep their ordinary paths.

Feature placement now pushes only siblings onto its work stack. When the built-in square modifier immediately precedes a height range, PillowMC draws X, Z and height in that order and creates one position. Custom square modifiers retain their own callbacks.

The [sculk test](scripts/tools/VerifySculkSpread.java) compared 10,000 evolving neighbourhoods. Both paths made the same 21,515 placement attempts in order, accepted 9,616 and produced identical final blocks. Block-state reads fell from 563,422 to 461,816 in this test. The [placement test](scripts/tools/VerifyFeaturePlacement.java) compared 10,000 modifier chains with a depth-first reference, including empty outputs, branches and a custom square modifier. All 21,646 feature calls, return flags and subsequent random values matched.

### Saving the last pregen tiles

A chunk can leave the visible map while generation still holds a reference. Its unload callback queues the save only after generation releases that reference. In one diagnostic run, the disk flush returned with 1,222 unload callbacks still queued. [PillowCommand](src/main/java/org/spigotmc/PillowCommand.java) now waits for pending unloads inside the target rectangle, drains the callbacks on the server thread and checks again before the final flush. Other commands retain the existing save path.

The [native Linux runner](benchmarks/docker/README.md#native-linux-pregen-without-docker) can now copy region files when the completion message arrives, before sending `stop`. In the third round these copies contained 3,913 of 4,225 FULL chunks on the previous build, 3,900 of 4,225 on the intermediate placement build and 3,666 of 4,096 on Calcite. Every target was FULL after shutdown. A post-shutdown check alone missed the problem.

The fixed build passed [VerifyPregen](scripts/tools/VerifyPregen.java) on **4,225 of 4,225** target chunks in each of three pre-shutdown copies, including coordinates and block palettes. With default workers, a separate 16,641-chunk run reached 1,636.41 chunks/s and passed the same checks before shutdown. The copies are sequential and the tests do not establish power-loss durability.

Stock Spigot and the fixed build matched on two terrain seeds, 81 freshly generated chunks with serial features, 81 reloaded chunks, lighting, packet bytes, sequential plugin generation, bulk callback counts and both decoration replays. Cancelling an active job, starting a second job and checking a pre-existing `/forceload` ticket also passed.

Unrestricted hybrid generation remains sensitive to scheduling. Two stock runs differed in block hashes for 41 of 81 chunks and lighting hashes for 29. Both servers agreed when replaying the same order, although a replay can differ from the original bulk run.

### Earlier command-completion timings on the dedicated server

The [runs, hashes and verification results](benchmarks/results/positions_ryzen_9900x.json) use a Ryzen 9 9900X, native Linux and NVMe storage. CPU affinity restricted the entire process tree to one logical CPU. Each process warmed up at radius 32 and generated a fresh radius-32 target. Java 25 used a 3 GiB heap, compact object headers and the Vector API. The [earlier local runs](benchmarks/results/positions_local_i5_12600k.json) shared the machine with other workloads and are excluded.

| Build | Runs in chunks/s | Median chunks/s | Median CPU ms/chunk |
| --- | --- | ---: | ---: |
| Previous PillowMC, `65fe75b` | 158.85, 165.82, 159.02 | 159.02 | 6.26 |
| Placement changes only | 162.91, 164.06, 162.87 | 162.91 | 6.11 |
| Placement changes and completion fix | 159.57, 161.39, 159.70 | 159.70 | 6.23 |
| Calcite 26.3 nightly, 2026-12-09 | 213.49, 211.43, 216.32 | 213.49 | 4.69 |

Each timer stops at the engine's completion message. The previous build, the placement build and Calcite ran in rotating order for three rounds. The fixed build ran three times afterward. Its median was 0.4% above the previous PillowMC build, within the observed variation, and 25.2% below Calcite. The engines count edges differently and had different amounts of save work remaining. Live tick times and throughput through a common save boundary require separate measurements. The bundled Calcite release identifies its language as Calx.

### Previous build with queued chunk saves, ore placement and sculk

A parallel chunk read could reach disk while a newer save was waiting for compression. One 16,641-chunk pregen left two targets at intermediate generation stages after shutdown. The new [queued-write regression](scripts/tools/VerifyPendingWrites.java) exposed stale reads on the preceding build and on the intermediate ore and palette build. It holds a save open while issuing loads, a scan and another save. It also checks that a different chunk remains readable.

PillowMC now publishes each pending save when it is submitted. Loads and scans wait for the snapshot at that coordinate. Two saves can still share one disk write, and a read between them retains the first snapshot. The [disk verifier](scripts/tools/VerifyPregen.java) checks FULL status, coordinates and all 24 block sections before shutdown, including palette order, packed lengths and padding.

Four-bit block sections now remap pairs of cells in storage order and reuse repeated packed words. Ore generation reuses interpolation factors and skips positions visited by earlier spheres while keeping the order of random draws. Sculk spreading checks faces in enum order and constructs placement records only for accepted candidates. Bukkit still handles the spread event.

The [measurements and parity hashes](benchmarks/results/speed_i5_12600k.json) include five successful saves of 16,641 chunks each. Two ran concurrently with plugin tests and count only as stress tests. The other three reached 787.86, 999.84 and 959.18 chunks/s on Windows with default workers. The previous build reached 997.17 in one run. These results do not establish a multiworker speedup. The four-bit encoding benchmark alone improved from 6.36 to 2.91 µs per section at the median.

With the [entire server pinned to one logical CPU](benchmarks/docker/README.md#pin-the-entire-server-to-one-logical-cpu), median throughput rose **5.9%**. The final build was **13.8% below Calcite** in this session. The historical 19% gap below used one sample per engine in an earlier session.

| Linux tmpfs, radius 32 warmup and measurement | All runs, chunks/s | Median chunks/s | Median CPU ms/chunk |
| --- | --- | ---: | ---: |
| Previous PillowMC | 111.57, 115.32, 113.93 | 113.93 | 8.78 |
| Current PillowMC | 118.37, 122.74, 120.61 | 120.61 | 8.29 |
| Calcite 26.3 | 140.21, 139.49 | 139.85 | 7.15 |

Use the linked Docker commands with `--warmup-chunks 32` and the corresponding server jar. Each fresh process generated a new target after warmup. Timing includes JIT compilation and stops at each engine's completion message. PillowMC includes both edges and reports 4,225 chunks. Calcite reports 4,096. The final runs followed the baseline runs, so machine conditions could affect the comparison. Live tick time needs a separate measurement.

Separate Java Flight Recorder runs estimated 10.00 GB allocated on the previous build and 8.53 GB on the current one during the measured pregen. The estimate for `MultifaceSpreader.SpreadPos` fell from 743 MB to 14 MB, while `BlockPos` rose from 1.79 GB to 2.46 GB. These are sampled allocation weights from one profile per build. The throughput table excludes these runs.

Stock Spigot and PillowMC matched on both terrain seeds, all 81 fresh chunks, 81 reloaded chunks, dynamic lighting, sequential plugin generation and both recorded decoration orders. Unrestricted bulk generation varied on stock alone. The replays compare servers using the same order and do not promise identical worlds across arbitrary schedules.

### Earlier bulk generation and plugin parity

The [decoration tests](benchmarks/results/decoration_i5_12600k.json) include three fresh runs of **stock Spigot alone** using the same seed, plugin, request area and one background worker. All three runs produced different decoration orders, blocks, lighting and packet bytes. Comparing the first run with the other two found different block hashes in 26 and 23 of the 81 chunks. All nine deterministic plugin checks agreed.

The trace records the order of 121 populator callbacks, including the one-chunk border. Neighboring decorators can write into the same chunk. Replaying a trace requests those FEATURES coordinates in order, then loads the area to FULL. This controls one source of variation. The exact timing of lighting and chunk completion can still differ from the original bulk run.

On the structure cache build, both engines matched on every inspected chunk when replaying the stock order and again when replaying the PillowMC order. The result file includes the exact traces under `decoration_traces_by_sha256`. Fresh generation, lighting, sequential plugin generation and both terrain seeds also passed.

PillowMC keeps Spigot's scheduling for Bukkit generators. The server now publishes the structure registry and its grouped structures as one cache entry. Concurrent readers could previously observe a registry paired with another registry's structures. The stock variation above was reproducible independently of this cache.

A separate experiment changed biome feature selection and dungeon validation. Its median was 200.02 chunks/s versus 203.63 for the preceding build across three one-worker runs each, with radius 32 for both warmup and measurement. The ranges overlapped and the change was dropped. The cache fix alone has no measured speedup.

### Single-worker generation before the cache fix

This build reuses carver seed multipliers across the 17×17 source area, ranks aquifer cells with vanilla's tie order, and reuses paired lighting queues. Dungeon validation skips unused interior reads and sculk rejects invalid targets before looking up neighbors.

The [raw runs and build hashes](benchmarks/results/core_i5_12600k.json) compare this build with the preceding parity build on an i5-12600K. Windows used Java 25, compact headers, a 4 GiB heap and scalar noise. Each fresh process warmed up at radius 16 and generated 4,225 fresh chunks at radius 32 with one background worker. Timing ends at FULL, before the save.

| Windows, median of three runs | Previous | Current |
| --- | ---: | ---: |
| Chunks/s | 188.58 | 192.07 |
| Application CPU ms/chunk | 5.392 | 5.170 |
| Whole JVM CPU ms/chunk | 7.219 | 7.204 |
| Allocation, KiB/chunk | 1,327 | 1,234 |

Throughput ranges overlapped. Allocation fell in every run. With default workers at radius 48, a single pair of runs reached 949 and 997 chunks/s respectively. More samples are needed to estimate the multi-worker gain.

In three 200-tick live-server sprints per build, the median mean tick time changed from 17.67 to 17.09 ms. Median p95 changed from 39.32 to 37.08 ms. The current build finished fewer exploration packets in the median run by packet count (601 vs 637). The varying amount of completed work makes the tick-time comparison inconclusive.

To reproduce the Windows workload, substitute the path of each build and use a distinct label.

```powershell
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\pillow-core.jar -Label core -Threads 1 -Radius 32 -WarmupRadius 16 -HeapGB 4 -CompactHeaders -Runs 3
```

### Single logical CPU including saves

The [pinned Linux test](benchmarks/docker/README.md#pin-the-entire-server-to-one-logical-cpu) limits the whole process tree to CPU 0. Each process warms up at radius 16 and saves a fresh radius-32 area on tmpfs. The timer stops at each engine's completion message. PillowMC saves 4,225 chunks and Calcite reports 4,096.

| Build | Chunks/s | Process CPU ms/chunk | HotSpot compiler CPU during measurement |
| --- | ---: | ---: | ---: |
| Previous | 91.09 | 10.98 | 11.82 s of 46.37 s |
| Current | 92.20 | 10.84 | 13.35 s of 45.82 s |
| Calcite 26.3 | 137.26 | 7.29 | N/A |

These are single runs. An earlier current-build run before compiler counters were added reached 93.46 chunks/s. Compilation consumed about 29% of measured CPU on the instrumented current build. That cost is included above.

**Longer warmup.** Changing only `--warmup-chunks` to 32 for both engines gave 121.40 chunks/s for PillowMC and 149.72 for Calcite. The gap narrowed from 33% to 19%. PillowMC's compiler threads used 4.33 of 34.80 measured CPU seconds. Both runs timed the same fresh target as before. These single samples show sensitivity to warmup, and do not establish steady-state performance.

### Fresh generation and plugin compatibility

The [single-worker build](benchmarks/results/core_i5_12600k.json) matched stock Spigot on both terrain seeds (882 chunks), all 81 fresh chunk records including lighting and packets, dynamic lighting, sequential generators and decoration replay. Unconstrained hybrid block and light hashes differed. All markers, callbacks, gold positions and custom generator hashes matched. Stock's own light hash changed between bulk generation and replay.

The [preceding parity build](benchmarks/results/parity_i5_12600k_lighting.json) established the checks below. The [earlier results](benchmarks/results/parity_i5_12600k_pregen.json) retain the original failures.

- **Fresh chunks** matched on all 81 chunks, including the outer boundary, without generating an extra ring of FULL chunks. The comparison covers blocks, biomes, heightmaps, light, structure summaries, block entities, entity counts, packet section bytes and encoded light updates.
- **Lighting** matched on the synthetic stress world, vanilla terrain and 120 dynamic changes. The verifier reads copies of light arrays so hashing an empty layer cannot change its packet mask.
- **Bukkit generators** placed all 81 markers in both worlds. The randomized gold positions, event counts, populator counts and custom world hashes matched. Sequential generation and three different decoration orders replayed on both servers matched all hybrid hashes.
- **Unconstrained hybrid generation still varies.** Neighboring vanilla decorators can write across chunk boundaries. The trace records only their coordinates, leaving the timing of lighting and chunk completion uncontrolled. On the third trace, stock Spigot's own replay changed the block hash at chunk (17, 20) compared with its original bulk run. Both servers agreed on the replay. This test cannot establish identical results across arbitrary schedules.
- **Disk check** reached 996.89 chunks/s in one Windows run. All 16,641 target chunks verified as FULL before shutdown. Both servers reloaded copies of the same 81 saved chunks with identical hashes. The previous build reached 997.15 chunks/s in one pass. A single run per build cannot establish a performance difference.

Initial lighting now uses the shared light engine. Only chunks reaching LIGHT enable sources, and later arrivals update both sides of a boundary. The flat section staging buffers retain Spigot's palette insertion and resize order, including states later overwritten. Bukkit custom generators use the Spigot worldgen dispatcher for decoration. Standard generation still uses parallel workers.

### Disk benchmarks before the parity fixes

The candidate reached **880.2 chunks/s**, up **7.9%** from v0.6 in this run. Median process CPU per chunk fell **5.3%**. Calcite retained the lead. See the [raw results](benchmarks/results/linux_tmpfs_i5_12600k_pregen.json) and [reproduction commands](benchmarks/docker/README.md#disk-saving-comparison-on-a-6-gib-wsl2-vm).

| Build | Throughput by pass (chunks/s) | Median chunks/s | Median process CPU (ms/chunk) | Median peak RSS (MiB) |
|---|---|---:|---:|---:|
| Spigot + PillowMC v0.6 | 852.30, 815.92, 811.96 | 815.92 | 17.09 | 3,745 |
| Spigot + PillowMC candidate | 880.19, 875.09, 940.80 | **880.19** | 16.18 | 3,713 |
| Calcite nightly 26.3 | 1,206.79, 1,220.55, 1,232.46 | **1,220.55** | 10.00 | 2,508 |

All three used the i5-12600K, 16 logical CPUs, WSL2 Linux, tmpfs, seed `114862964781274189`, a radius-32 warmup and a fresh radius-64 target. Each run timed the pregen command until the engine reported completion. PillowMC used a 3 GiB heap, compact headers, the Vector API and default zlib compression. It saved 16,641 target chunks per pass and Calcite reported 16,384. Filesystem writes went to RAM. These results describe the engines and workloads tested, and cannot isolate a language effect.

In a separate single run with a radius-64 warmup, PillowMC reached 994.15 chunks/s and Calcite reached 1,211.18. The longer warmup is excluded from the medians.

### Pregeneration and benchmark changes

- `/pillow pregen` now requests `FULL` using temporary loading tickets. Player, plugin and `/forceload` tickets stay independent. Remote pregen alone no longer requests simulation. Up to eight 13×13 tiles run at once, with clipped edges and no world-sized queue. Failed or unloaded chunk results abort the job.
- Ore placement reuses normalized Z distances, masks out previously visited blocks and visits set bits in vanilla order. Air targets, later rules after exposure rejection and emissive replacements now follow the normal placement checks.
- The default Anvil compression level is unchanged. `-Dpillowmc.deflateLevel=2` trades larger region files for less compression work. The setting applies to parallel zlib chunk saves. Benchmark disk usage before adopting it.
- The parity harness now hashes all 384 block layers and all 96 biome rows in the Overworld. Previous hashes omitted the top block layer and top biome row. Regenerate stock comparisons with the same plugin revision. Workload validation rejects incomplete or preloaded ChunkBench results.

### Reproduce the disk check on Windows

[scripts/run-pregen-bench.ps1](scripts/run-pregen-bench.ps1) creates an isolated local server, warms up at the origin and measures the command at (1,000,000, 1,000,000) through its flush. It then reads every requested zlib Anvil record **before shutdown**, checks the NBT coordinates and `minecraft:full` status, and keeps the world for inspection. Verification time is outside the measurement.

```powershell
# Use a fresh build saved as benchmarks\pillow-parity.jar.
.\scripts\run-pregen-bench.ps1 -ServerJar benchmarks\pillow-parity.jar
# Regression check for a two-chunk request crossing a negative chunk boundary
.\scripts\run-pregen-bench.ps1 -ServerJar benchmarks\pillow-parity.jar -CenterX -1000000 -CenterZ 1000006 -RadiusBlocks 1 -WarmupBlocks 0 -Scalar
```

---

## Historical world generation benchmarks (Spigot 26.3 · JDK 25 LTS)

All worldgen benchmarks generate **100% fresh Overworld chunks** (`preloaded=0`, `seed=114862964781274189` — the same seed used by the Calcite MC 26.3 benchmark, no data packs) on **Intel Core i5-12600K** (6 P-cores + 4 E-cores = 10 physical cores / 16 logical threads, Windows, 32 GB RAM, Temurin OpenJDK 25.0.5.1 LTS).

### Head-to-Head vs. Stock Spigot 26.3 & Vanilla 26.3

| Workload | Threads | Stock Spigot 26.3 | PillowMC v0.5 | PillowMC v0.6 | Speedup vs. Stock | Alloc / Chunk |
|---|---:|---:|---:|---:|---:|---:|
| **`r=32` Cold** (`4,225` ch, `warmup=0`, `4G`) | **1T** *(strict `1.01×`)* | `63.1 c/s` (`66.95s`) | `166.7 c/s` *(pk `168.8`)* | **`169.1 c/s`** *(pk **`172.1`**, `24.5s`)* | **2.68×** | `3,478` → **`1,330 KB`** (`-62%`) |
| **`r=32` Warm** (`4,225` ch, `warmup=16`, `4G`, `+CompactObjectHeaders`) | **1T** *(strict `1.01×`)* | `61.9 c/s` (`68.21s`) | — | **`179.7 c/s`** *(pk **`184.2`**, `22.9s`, **`5.61 ms/ch`**)* | **2.90×** | `3,212` → **`1,322 KB`** (`-59%`) |
| **`r=64`** *(Calcite scale: `16,641` ch, `8G`, `+CompactObjectHeaders`)* | **All-T** *(16T, default)* | `255.7 c/s` (`65.09s`, `85.7 GB`, `65` GC) | `1,171.9 c/s` *(idle)* / `1,040.4 c/s` | **`1,142.5 c/s`** *(pk **`1,187.1`**, `14.02s`, `136.9s` CPU, `4` GC)* | **4.47–4.64×** *(4.78× Vanilla)* | `5,274` → **`997–1,024 KB`** (`-81%`) |
| **`r=64`** *(Calcite scale: `16,641` ch, `8G`, `+CompactObjectHeaders`, **+AVX2**)* | **All-T** *(16T, AVX2)* | `255.7 c/s` (`65.09s`, `85.7 GB`, `65` GC) | `1,190.0 c/s` *(idle)* / `1,053.6 c/s` | **`1,156.3 c/s`** *(pk **`1,161.7`**, `14.33s`, `137.6s` CPU, `4` GC)* | **4.52–4.65×** *(4.79× Vanilla)* | `5,274` → **`1,009–1,014 KB`** (`-81%`) |
| **Live Disk-Saving `/pillow pregen`** (`r=64`, `16,641` ch → `.mca` disk, live ticks ON) | **All-T** *(16T)* | `~138 c/s` *(Chunky sync fallback)* | — | **`723.7 c/s`** (`22.99s` pregen · `25.10s` incl. `save-all flush` + `stop` · **`162.5 MB`** across 77 `.mca` files) | **~5.25× Chunky** | Bounded streaming tiles (`13×13`) |

> **Highlights (v0.6):**
> - **Single-Thread Worldgen Breakthrough (`179.7 c/s` warm median / `184.2 c/s` peak = `5.61 ms/ch` Java CPU, `2.90×` Stock Spigot 26.3!):** Warm 1T throughput on a single Windows thread now beats Paper 26.3 on i9-13900K Linux (`90.1 c/s`) by **`2.00×`** and C2ME (`82.8 c/s`) by **`2.17×`**, while Cold 1T rose to **`169.1 c/s` median (`172.1 c/s` peak)**.
> - **Built-in Vanilla-Parity `/pillow pregen` (`723.7 c/s` saving to `.mca` disk, live server ticks ON):** Streams `13×13` chunk tiles in parallel and unloads/flushes completed chunks through zero-DFU `PalettedContainer.packFast` + off-thread parallel NBT/zlib deflation — **`16,641` chunks (`162.5 MB` across 77 `.mca` region files) written cleanly to disk in `22.99s`** with zero `PaperConfig` spoofing and 100% Stock Spigot `.mca` reload parity.
> - **1-Core Scheduling Fix & Warmup Harness:** Guarded `ServerChunkCache` spin-waiting with `availableProcessors() > 1`, replaced tight `LockSupport.parkNanos(50_000L)` polling on 1-vCPU hosts, added optional `-WarmupRadius` (`-Dbench.wgWarmupRadius`) + `process_cpu_sec` reporting to `ChunkBenchPlugin`, and wired `--warmup-chunks` + `--target pillow-pregen` into [benchmarks/docker/run.py](benchmarks/docker/run.py).
> - **Zero extra JVM flags required:** Plain `java -jar spigot.jar` runs at full speed out of the box; passing optional `--add-modules=jdk.incubator.vector` automatically activates 8-wide 256-bit AVX2 `FloatVector` noise kernels (0 parity diffs).

### Context vs. Calcite / Paper / C2ME / Vanilla (MC 26.3, `seed=114862964781274189`)

> **Hardware note:** Calcite's published benchmark runs on an **Intel Core i9-13900K (8P+16E = 24 cores / 32 threads) on Linux**, whereas PillowMC's numbers above were measured on an **Intel Core i5-12600K (6P+4E = 10 cores / 16 threads) on Windows**.

| Implementation | Hardware / OS | 1T Speed | Multi-Thread Speed | Notes |
|---|---|---:|---:|---|
| Vanilla 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `63.1 c/s` | `253.0 c/s` *(32T)* | Reference baseline |
| Vanilla 26.3 *(measured here)* | i5-12600K (10C/16T) · Windows | `61.9 c/s` *(`r=32`)* | `248.6 c/s` *(`r=64`, 16T)* | Direct local Vanilla reference |
| C2ME 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `82.8 c/s` | `1,265.4 c/s` *(32T)* | Fabric parallel worldgen |
| Paper 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `90.1 c/s` | `796.9 c/s` *(32T)* | Spigot/Paper ecosystem |
| **Stock Spigot 26.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | `63.1 c/s` *(`r=32`)* | `255.7 c/s` *(`r=64`, 16T)* | Direct apples-to-apples Spigot baseline |
| **PillowMC v0.6** *(measured here)* | **i5-12600K (10C/16T) · Windows** | **`179.7 c/s`** *(`r=32` warm, pk `184.2`; `169.1` cold)* | **`1,142.5–1,187.1 c/s`** *(`r=64`, 16T; `723.7 c/s` live `/pillow pregen` to `.mca`)* | **Beats Paper 32T Linux by +43–49% & Paper/C2ME 1T by `2.0–2.2×` on 10C Windows** |
| Calcite 26.3 *(Calx, Calcite chart)* | i9-13900K (24C/32T) · Linux | `484.9 c/s` | `3,824.4 c/s` *(32T)* | From-scratch Calx native engine (no Bukkit/Spigot JVM runtime) |

### Same-Hardware Head-to-Head vs. Calcite 26.3 (`nightly-26.3`, Seed `114862964781274189`)

#### 1. Intel Core i5-12600K (6P+4E = 10C/16T · PillowMC v0.6 vs. Calcite `nightly-26.3`)

Measured on both **Native Windows 11** and **WSL2 Docker Linux (`Ubuntu 24.04`, `--tmpfs /work`)** using [benchmarks/docker/](benchmarks/docker/) (`3`-pass medians; Stock `1` pass; results saved in [linux_tmpfs_i5_12600k_v06.json](benchmarks/results/linux_tmpfs_i5_12600k_v06.json)):

| Environment & Workload | Stock Spigot 26.3 | PillowMC v0.6 (`/pillow pregen`, disk) | PillowMC v0.6 (`ChunkBench`) | Calcite 26.3 (`pregen`, disk) | PillowMC vs. Calcite |
|---|---:|---:|---:|---:|---|
| **Windows Native · All-T** (`r=64`, ~16.4k–16.6k ch) | `255.7 c/s` | **`723.7 c/s`** *(NTFS `.mca`)* | **`1,156.3 c/s`** *(pk `1,187.1`, `8.46 ms/ch` Java CPU)* | `1,324.3 c/s` *(pk `1,354.2`, `9.36 ms/ch`)* | **`87.3%`** (`ChunkBench`, **-9.6% Java CPU/ch**) · `54.6%` (NTFS pregen) |
| **Windows Native · 1T Warm** (`r=32`, ~4.1k–4.2k ch) | `61.9 c/s` | — | **`179.7 c/s`** *(pk `184.2`, `1.01×` CPU, **`5.61 ms/ch`**)* | `230.3 c/s` *(`1.56×` CPU, `6.76 ms/ch`)* | **`78.0%` wall** · **-17.0% Java CPU/ch** (`1.01×` vs `1.56×` threads) |
| **WSL2 Docker (`tmpfs`) · All-T** (`r=64`, ~16.4k–16.6k ch) | — | **`910.2 c/s`** *(pk **`921.0`**, `3G` heap, `3.7 GB` RSS)* | — *(WSL2 6 GB VM cap)* | `1,200.3 c/s` *(pk `1,222.0`, `2.5 GB` RSS)* | **`75.8%` on 1:1 disk-saving pregen** (`~6.6×` Chunky) |
| **WSL2 Docker (`tmpfs`) · All-T** (`r=32`, ~4.1k–4.2k ch) | `201.9 c/s` (`27.89 ms/ch`) | **`600.0 c/s`** *(pk `655.9`)* | **`871.1 c/s`** *(pk **`914.1`**, `12.08 ms/ch`)* | `1,138.4 c/s` (`10.19 ms/ch`) | **`76.5%`** (pk `80.3%`, **`4.32×` Stock**) |
| **WSL2 Docker (`tmpfs`) · Strict 1-Core** (`cpuset=0`, `r=32`) | `52.0 c/s` (`16.95 ms/ch`) | **`83.4 c/s`** *(`1.00×` CPU, `11.99 ms/ch`)* | **`113.8 c/s`** *(pk **`115.1`**, **`6.10 ms/ch`** Java CPU)* | `139.4 c/s` *(`1.00×` CPU, `7.17 ms/ch`)* | **`81.6%` wall** (**`2.19×` Stock** · **-14.9% Java CPU/ch**) |
| **WSL2 Docker (`tmpfs`) · Unpinned 1-Worker** (`r=32`) | — | **`136.0 c/s`** *(`1.48×` CPU, `10.88 ms/ch`)* | **`180.8 c/s`** *(pk **`183.1`**, `1.05×` CPU, **`5.80 ms/ch`**)* | `241.2 c/s` *(`1.63×` CPU, `6.77 ms/ch`)* | **`75.0%` wall** · **-14.3% Java CPU/ch** (`1.05×` vs `1.63×` threads) |

> *Why Calcite's `--threads 1` wall speed exceeds strict 1-core (`241.2` vs `139.4 c/s`): Calcite runs async lighting & I/O on additional threads (`1.63×` CPU utilization in `--threads 1` mode), whereas PillowMC's `ChunkBench` runs at `1.01–1.05×` Java CPU. Under strict single-core pinning (`--cpuset-cpus=0`), v0.6's spin fix + warm-up doubled PillowMC's single-core wall speed (`57.2` → **`113.8 c/s`**, `81.6%` of Calcite) with **14.9% lower per-chunk Java CPU (`6.10` vs `7.17 ms/ch`)** — the remaining wall gap on 1 core is native C2 JIT & G1GC CPU sharing the single core.*

#### 2. Intel Core Ultra 9 185H (16C/22T · Earlier v0.5 Baseline)

Direct same-machine, same-seed, same-MC-version (`26.3`) comparison against Calcite `nightly-26.3` (`65da8b7`) on both **Native Windows 11** and **WSL2 Docker Linux (`Ubuntu 24.04`, `--tmpfs /work`)** using [benchmarks/docker/](benchmarks/docker/) (3-pass medians, Stock 1 pass):

| Environment & Workload | Stock Spigot 26.3 | PillowMC v0.5 (+AVX2) | Calcite 26.3 (`pregen`) | PillowMC vs. Calcite |
|---|---:|---:|---:|---|
| **Windows Native · All-T** (`r=64`, ~16.4k–16.6k ch) | `220.0 c/s` (`33.19 ms/ch`) | **`915.7 c/s`** *(default `882.6`, `14.15 ms/ch`)* | `993.2 c/s` (`13.90 ms/ch`) | **`92.2%` of Calcite** (`4.16×` Stock) |
| **Windows Native · 1T** (`r=32`, ~4.1k–4.2k ch) | `56.3 c/s` (`18.30 ms/ch`) | **`133.3 c/s`** (`1.02×` CPU, **`7.63 ms/ch`**) | `187.7 c/s` (`1.56×` CPU, `8.30 ms/ch`) | `71.0%` wall · **lower CPU/chunk (`-8.1%`)** |
| **WSL2 Docker (`tmpfs`) · All-T** (`r=64`, `cpuset=0-21`) | `175.5 c/s` (`42.57 ms/ch`) | **`641.8 c/s`** (`24.72 ms/ch`) | `911.8 c/s` (`16.75 ms/ch`) | `70.4%` (`3.66×` Stock; Hyper-V hits JVM harder) |
| **WSL2 Docker (`tmpfs`) · 1T Unpinned** (`r=32`, `cpuset=0-21`) | — | **`111.0 c/s`** (`1.09×` CPU, **`9.83 ms/ch`**) | `173.3 c/s` (`1.67×` CPU, `9.63 ms/ch`) | `64.1%` wall · **`98.0%` CPU/chunk parity** |
| **WSL2 Docker (`tmpfs`) · 1T Strict Core** (`r=32`, `cpuset=0`) | `34.1 c/s` (`23.31 ms/ch`) | **`57.2 c/s`** (`0.58×` Java CPU*, **`10.21 ms/ch`**) | `98.7 c/s` (`1.00×` CPU, `10.13 ms/ch`) | `58.0%` wall · **`99.2%` CPU/chunk parity** |

> *Notes: Calcite `pregen` saves & unloads chunks to disk (`560 MB` 1T / `3.3 GB` All-T peak RSS, zero GC), whereas `ChunkBenchPlugin` times in-memory generation to `FULL` (`8G` heap) without pre-timing warm-up (causing ~30s of cold C2 JIT compilation to share the single core under strict `cpuset=0`). Under `Chunky-Bukkit 1.5.3` on Spigot, Chunky falls back to synchronous `getChunkAt()` (`137.8 c/s`, `1.91×` CPU out of 22 cores) because Spigot lacks Paper's async chunk API.*

---

## Realistic Live-Ticking Server & Runtime Benchmarks (vs. Stock Spigot 26.3)

Measured via [RuntimeBenchSuite.java](benchmarks/plugin/src/main/java/dev/chunkbench/RuntimeBenchSuite.java) and [scripts/run-runtime-bench.ps1](scripts/run-runtime-bench.ps1) (`-Xms4G -Xmx4G -XX:+UseCompactObjectHeaders`, identical server configs & worlds, 100% vanilla gameplay parity):

### 1. Realistic Live-Ticking SMP Server (`-Suite live_server` — Natural Ticks ENABLED)

Unlike synthetic frozen-tick tests, `live_server` runs 200 full ticks on the **real `MinecraftServer.tickServer()` loop** (via vanilla `tickRateManager().requestGameToSprint(...)`, real Overworld, `randomTickSpeed=3`, midnight start) with an active 81-chunk SMP hub: **320 mixed mobs** (Zombies, Skeletons, Villagers w/ POI workstations, Cows, Sheep, Iron Golems), **120 active hoppers** (40 hopper→chest, 40 hopper↔hopper loops, 40 open-top hoppers + 80 item entities), **16 redstone clocks**, **8 water cascades**, and **live concurrent async Overworld chunk exploration** (`r=3` sliding every 15 ticks + `ClientboundLevelChunkWithLightPacket` encoding):

| Metric (3-run medians) | Stock Spigot 26.3 | PillowMC v0.6 | Improvement |
|---|---:|---:|---:|
| **Mean Tick Time (MSPT)** | `15.56 mspt` | **`15.57 mspt`** *(best `15.37`)* | Parity MSPT while streaming **7.4× more live chunks** |
| **Live Overworld Chunks Generated & Encoded** | `81 chunks` *(runs: `83, 81, 33`)* | **`597 chunks`** *(runs: `598, 548, 597`)* | **7.37× more live exploration throughput** |
| **Total JVM CPU Time** | `20.83s` | **`12.70s`** | **`-39.0%` total CPU** |
| **Heap Allocation (200 ticks)** | `2,546.3 MB` | **`1,360.2 MB`** | **`-46.6%` allocation** |

### 2. Isolated Runtime Subsystems (`-Suite all`, 2-run averages)

| Runtime Subsystem | Stock Spigot 26.3 | PillowMC v0.6 | Improvement |
|---|---:|---:|---:|
| **Server Startup (`Done (...)`)** | `2.45s` | **`1.52s`** | **1.61× faster (`-38%`)** |
| **Mob AI, Brain & Pathfinding** (`mob_ai`, 480 active mixed mobs) | `12.51 mspt` (`574.0 MB` alloc) | **`9.96 mspt`** (`396.1 MB` alloc) | **1.26× faster (`-20.4%` MSPT) · `-31.0%` alloc** |
| **Entity Collisions & Spatial Queries** (`entity_collision`, 500 dense entities + 4,800 AABB queries) | `4.48 mspt` (`246.8 MB` alloc) | **`3.66 mspt`** *(best `3.46`)* (`209.1 MB` alloc) | **1.22× faster (`-18.3%` MSPT) · `-15.3%` alloc** |
| **Chunk Random / Fluid / Redstone Ticks** (`block_ticks`, 225 chunks, `rts=40`, 16 clocks, 12 water cascades) | `1.07 mspt` (`57.5 MB` alloc) | **`0.89 mspt`** (`35.2 MB` alloc) | **1.20× faster (`-16.8%` MSPT) · `-38.9%` alloc** |
| **Chunk+Light Packet Wire Serialization** (`netcode_packets`, 18,000 packets across 225 vanilla chunks) | `55,710 pkts/s` (`727.2 MB` wire) | **`53,578 pkts/s`** (`719.3 MB` wire) | Parity · smaller wire payload |

---

## Historical parity and plugin checks through v0.6

These are historical reports from [ChunkBenchPlugin.java](benchmarks/plugin/src/main/java/dev/chunkbench/ChunkBenchPlugin.java) and [RuntimeBenchSuite.java](benchmarks/plugin/src/main/java/dev/chunkbench/RuntimeBenchSuite.java). The current checks and known differences are listed above.

| Verification Suite | Scope | Verdict vs. Stock Spigot 26.3 |
|---|---|---|
| **Terrain Parity — Seed 1 (`114862964781274189`)** | `r=10`, **441 chunks / 43,239,168 blocks** (`NOISE` + `SURFACE` + `CARVERS` + `BIOMES` + heightmaps) — tested both default flags & `--add-modules=jdk.incubator.vector` | **0 diffs (100% SHA-256 match)** |
| **Terrain Parity — Seed 2 (`-4242424242424242`)** | `r=10`, **441 chunks / 43,239,168 blocks** (independent seed/biomes) | **0 diffs (100% SHA-256 match)** |
| **Lighting Parity (`light-parity`)** | Complex synthetic stress world (caves, overhangs, floating `y=250` platform, void holes, slabs, stairs, leaves, water, lava, torches, glass) + real vanilla terrain + 120 dynamic `setBlock` light mutations | **0 diffs (100% SHA-256 match on all `BLOCKS` & `LIGHT`)** |
| **Full-Worldgen Exact Parity (`wg-parity-exact`)** | `r=4`, **81 chunks / 7,941,888 blocks** through `FULL` with `-Dpillowmc.serialFeatures=true` (blocks, biomes, heightmaps, interior light, structures, block entities, entities) | **0 diffs (100% SHA-256 match)** across `BLOCKS`, `BIOMES`, `HEIGHTMAPS`, `BLOCKENTITIES`, `STRUCTURES`, `ENTITIES`, and all 49 interior chunks' Sky+Block light (`4.82M` blocks) |
| **Plugin & API Compatibility (`plugin-compat`)** | 2 custom worlds (`compat_hybrid` + `compat_custom`): custom `ChunkGenerator`, custom `BiomeProvider`, custom `BlockPopulator`, `ChunkLoadEvent` + `ChunkPopulateEvent` | **0 diffs (100% SHA-256 match)** across custom blocks, biomes, sky & block light, markers, and Bukkit events |
| **Real Third-Party MC 26.3 Plugins (`run-plugin-tests.ps1`)** | **VoidGen 2.4.0** (81 chunks), **TerraformGenerator 28.1.2** (full NMS `v26_3` injection, 81 chunks), **Chunky 1.5.66** (real `ChunkyAPI` pregen, `1,089` chunks) | **0 crashes / 0 errors across all 3 plugins** · **VoidGen: 0 diffs** (`232.4 → 303.8 c/s`) · **TerraformGenerator: full NMS `v26_3` injection OK** · **Chunky: 2.18× faster** (`52.5 → 114.6 c/s`, `20.75s → 9.50s`) |
| **Runtime Parity (`runtime-parity`)** | 80 A* maze `PathFinder` queries + 600 `BlockCollisions` AABB tests + 400 `EntitySectionStorage` spatial queries + 80 ticks of 8 redstone clocks & 6 water cascades + decoded `ClientboundLevelChunkWithLightPacket` sections & raw light bytes | **0 diffs (100% SHA-256 match)** across PathFinder, BlockCollisions, EntityQueries, Redstone/Fluid, and Chunk+Light Packets |
| **CaffeineMC Lithium GameTest Suite (`run-lithium-gametest.ps1`)** | All **41 official Lithium vanilla behavior GameTests** × 3 repeats (**123 tests**, collisions, pistons, redstone, TNT, hoppers, portals, fluids, mob AI, pathfinding) head-to-head vs. Stock Spigot 26.3 | **0 regressions** · **38/38 (`114/114`) deterministic Stock-passing tests 100% PASS** · exact `118/123` match vs Stock (`lava_push_speed` identical tick `56`, `ai_villager_hide_in_home` `2/3` vs `2/3`, `llama_pathfinding` `2/3` vs `2/3`) · **faster wall & CPU** (`7.82s` vs `8.53s`) |
| **`/pillow pregen` `.mca` Save & Stock Spigot Reload Parity** | `/pillow pregen` zero-DFU parallel `.mca` disk save (`r=6`, 169 chunks) reloaded by **Stock Spigot 26.3** vs **PillowMC 26.3** (`225` chunks / `22,060,800` blocks) | **0 errors · 0 diffs (100% SHA-256 match)** on `BLOCKS`, `BIOMES`, `HEIGHTMAPS`, `LIGHT`, `BLOCKENTITIES`, and `STRUCTURES` |
| **Disk-Load Parity (v0.1)** | **625 chunks / 61,280,000 blocks** (blocks, biomes, heightmaps, sky & block light, block entities, structures, packets) | **0 diffs (100% SHA-256 match)** |

---

## Chunk Loading from Disk (v0.1 Preserved)

All v0.1 Anvil disk-loading optimizations remain intact (`seed=20260420`, pristine pre-generated Overworld with `+15` neighbor halo, 3-run medians, `-Xms4G -Xmx4G`):

| Benchmark | Stock Spigot 26.3 | PillowMC (same flags) | PillowMC (`+CompactObjectHeaders`) | Gain |
|---|---:|---:|---:|---:|
| **Raw Anvil Deserialize** (`1,681` chunks / `165M` blocks) | `1,172.9 c/s` (`674 MB`) | **`5,611.6 c/s`** (`223 MB`) | **`5,730.2 c/s`** (`213 MB`) | **4.88× faster · 3.17× less alloc** |
| **Full-Pipeline Burst Load to `FULL`** (`1,681` chunks) | `1,662.5 c/s` (`1,524 MB`*) | **`2,252.2 c/s`** (`417 MB`) | **`2,296.9 c/s`** (`389 MB`) | **1.38× faster · 3.92× less alloc** |
| **Sync `world.getChunkAt`** (`625` chunks) | `245.8 c/s` (`2,936 MB`, `24ms` GC) | **`737.9 c/s`** (pk `826 c/s`, `164 MB`, **0ms GC**) | — | **3.00–3.36× faster · 17.9× less alloc** |
| **Tick-Paced Async Load** (`1,681` chunks) | `1,190.4 c/s` (`1,117 MB`) | **`1,446.3 c/s`** (pk `1,633 c/s`, `465 MB`) | — | **1.22–1.37× faster · 2.40× less alloc** |

*\*Stock Spigot crashed with an upstream `java.lang.StackOverflowError` in `AbstractConsecutiveExecutor` on server shutdown in all 3 burst runs; PillowMC includes both that trampoline fix and a fix for an upstream `MinecraftServer.scheduleExecutables()` shutdown task-draining race.*

---

## Architecture and source layout

PillowMC distributes 20 Spigot patches and 120 vanilla patches, plus seven original PillowMC classes under [src/main/java/](src/main/java/). The build obtains Mojang source files locally.
- [PillowCommand.java](src/main/java/org/spigotmc/PillowCommand.java) — built-in `/pillow pregen <centerBlockX> <centerBlockZ> <radiusBlocks> [world]` (alias `/pillowmc`, plus `status`/`cancel`) streaming tiled async pregenerator with bounded memory and parallel `.mca` flushing
- [ChunkWorldgenLock.java](src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) — non-blocking async 2D spatial R/W lock
- [ParallelChunkLighter.java](src/main/java/net/minecraft/world/level/lighting/ParallelChunkLighter.java) — previous per-chunk solver, currently unused because it enables neighboring sources too early.
- [FlatBlockStateIndex.java](src/main/java/net/minecraft/world/level/chunk/FlatBlockStateIndex.java) — fixed 65,536-entry `static final` primitive `BlockState` ID, lighting/occlusion/solid/air property tables, and reload-safe tag-bind epoch counter
- [FastChunkDeserializer.java](src/main/java/net/minecraft/world/level/chunk/storage/FastChunkDeserializer.java) — zero-DFU Anvil chunk deserializer & fast `writeBlockStates`/`writeBiomes` serializer
- [NoiseVectorOps.java](src/main/java/net/minecraft/world/level/levelgen/synth/NoiseVectorOps.java) & [Avx2NoiseVectorKernel.java](src/main/java/net/minecraft/world/level/levelgen/synth/Avx2NoiseVectorKernel.java) — optional JDK 25 Vector API (256-bit AVX2 `FloatVector`) noise backend with zero-flag scalar fallback

| Area | Key Optimizations |
|---|---|
| **Parallel Worldgen, Pregen & Async Disk Saving** | Non-blocking async 2D spatial R/W lock (`ChunkWorldgenLock`), lock-free `GenerationChunkHolder.completedChunks`, built-in `/pillow pregen` tiled streaming pregenerator, zero-DFU `PalettedContainer.packFast` + parallel off-thread NBT/zlib deflation (`RegionFile.WriteScratch` unsynchronized `FastByteArrayDataOutput`, `IOWorker`, `SimpleRegionStorage`), `availableProcessors() > 1` 1-core spin guard, `-Dpillowmc.serialFeatures=true` serial feature dispatch, `WorldGenRegion` center + 3×3 + `getNoiseBiome` fast path, and upstream `MinecraftServer` + `AsyncStructureSpawnEvent` shutdown race fixes. |
| **Initial lighting** | Shared propagation across chunk boundaries under the world generation read lock. Independent block and sky propagation can run concurrently. |
| **Unpacked Flat `ProtoChunk` Sections** | Fixed 65,536-entry `FlatBlockStateIndex` + thread-local 128-entry ring + shared pool `short[4096]` working buffers (`BlockStateBase.pillowStateId` — zero G1GC write barriers or card scanning) for `NOISE`, `SURFACE`, `CARVERS`, `FEATURES`, and `LIGHT`, packed once in parallel via `PalettedContainer.packFromFlatIds` (insertion-order palette + sequential 4–8 bit packing) with automatic pack safety guards for plugins and serialization. |
| **Noise, Density, RNG, Aquifer, Surface & Features** | Thread-local power-of-2 `DensityBufferArena` pooling (`DensityBufferPool` + `MultiNoiseBiomeSource.ScopedBiomeResolver`), inlined zero-alloc `XoroshiroRandomSource` (`mixStafford13`) + `PositionalRandomFactory.nextFloatAt/nextDoubleAt/atInto`, top-down open-sky pruning (`highestOutsideNegRangeY`), fused scalar trilinear lerp + interleaved 16-byte `y0Grad4` in `PerlinNoise`/`SmearedPerlinNoise` & optional 8-wide AVX2 `FloatVector`, `Aquifer` ocean uniform-cube fast path + lazy 3rd-cell lookup + 2-slot ping-pong cube cache, compiled surface rules + pooled 256-entry generational Voronoi biome cache + flat `short[]` `MaterialSystem.buildSurfaceBand` & constant subsurface prefill, iterative 48-byte `int[]` `Climate.RTree` search, reload-safe `Holder.Reference` 1-slot tag hit/miss cache, and `OreFeature` row masks + cached squared Z distances + clamped `yBandLut` + 512-entry `(yBand, sid)` target cache. |
| **Server Runtime: Chunk Cache, POI, Mob AI, Collisions & Ticking** | 64-slot (`8×8` tile) direct-mapped `FULL` `LevelChunk` cache + `holder.getFullChunkNow()` fast path in `ServerChunkCache`; 32-bit per-chunk `SectionStorage` non-empty mask + zero-stream masked `PoiManager`/`PoiSection` queries; `Reference2ObjectOpenHashMap` `Brain` memories + cached `Optional` in `MemorySlot` + flat lazy-cached sensor/behavior arrays; `AttributeSupplier` identity-keyed fast lookup + `AttributeMap.isEmpty()` fast path; 4-bit primitive `GoalSelector` flag masks & `WrappedGoal[4]` locked array; tag-epoch O(1) `SID_PATH_TYPE` cache + zero-alloc `WalkNodeEvaluator.getFloorLevel`/`findAcceptedNode` + zero-HashMap 1-target `PathFinder`; cached `CubeVoxelShape` coords + zero-alloc `Shapes.testJoinAndFast` + `VoxelShape` single-box fast path + `BlockCollisions` section/air skip; direct 3D `EntitySectionStorage`; big-endian `VarHandle` bulk `PalettedContainer` packet writes + hoisted `ClientboundLightUpdatePacketData`; and inline LCG zero-`BlockPos`-alloc `ServerLevel.tickChunk`. |

---

## Reproducible Build, Benchmark & Verification Workflow

### 1. Build PillowMC from Clean Spigot 26.3 (EULA-Safe)

1. Run Spigot [BuildTools](https://www.spigotmc.org/wiki/buildtools/) for MC `26.3` (`--rev latest --compile SPIGOT`) with **JDK 25**.
2. Apply the patches, copy the seven original PillowMC classes and compile.
   ```powershell
   .\scripts\apply-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```
3. *(For contributors)* After modifying `Spigot-Server`, re-export clean unified patches:
   ```powershell
   .\scripts\export-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```

### 2. Run Worldgen, Live Pregen & Realistic Server Benchmarks

```powershell
# Worldgen — Warm 1T (r=32 with r=16 warmup) & Calcite-scale All-T (r=64, 16,641 chunks)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_1t  -Radius 32 -Threads 1 -WarmupRadius 16 -CompactHeaders -Runs 3
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r64 -Radius 64 -HeapGB 8 -CompactHeaders -Runs 3

# Optional AVX2 Vector API acceleration (plain java -jar works without this flag)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r64_avx2 -Radius 64 -HeapGB 8 -CompactHeaders -ExtraJvmArgs @('--add-modules=jdk.incubator.vector') -Runs 3

# Built-in live disk-saving pregenerator (in server console / OP chat)
/pillow pregen 0 0 1024

# Realistic live-ticking SMP server benchmark (natural ticks enabled, mobs + hoppers + redstone + live chunk streaming)
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_live  -Suite live_server -CompactHeaders -Runs 3
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_live -Suite live_server -CompactHeaders -Runs 3

# Isolated runtime subsystems (mob_ai, entity_collision, netcode_packets, block_ticks)
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_rt  -Mode runtime-bench -Suite all -CompactHeaders -Runs 2
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_rt -Mode runtime-bench -Suite all -CompactHeaders -Runs 2
```

### 3. Run parity and plugin compatibility checks

Rebuild ChunkBench first. The [paired test](scripts/test-worldgen-parity.ps1) runs stock and PillowMC in fresh worlds. Use `-Suite terrain` for the two radius-10 terrain comparisons, `-Suite lighting` for exact fresh chunks and dynamic lighting, or `-Suite plugins` for generators and decoration replay. The default runs all three. Terrain uses the supplied seed with the Vector API and a second fixed negative seed with scalar noise.

The bulk check compares deterministic plugin outputs directly. When hybrid hashes differ, the harness repeats stock in a fresh world and reports which fields also varied on stock. It warns about any differences the stock control did not reproduce. It replays each distinct order from the original stock and PillowMC runs on both engines. A mismatch in a controlled replay fails the test, including a difference in any individual chunk record.

```powershell
.\scripts\test-worldgen-parity.ps1 -StockJar benchmarks\spigot-stock-26.3.jar -ServerJar benchmarks\pillow-tuned.jar
```

The [palette regression test](scripts/tools/VerifyFlatPalette.java) checks 39 wire encodings and compares 103 Anvil palettes and packed arrays with the standard packer. It includes overwrites, unused states, repeated rows and transitions to the global palette. The optional `--bench` argument times a mix of 256 four-bit sections. After the paired run, use JDK 25 with the unpacked server libraries.

```powershell
$bundler = 'benchmarks\run_wg_parity_fresh_pillow\bundler'
$cp = "$bundler\versions\*;$bundler\libraries\*;.tools\palette-test"
$tests = (Get-ChildItem scripts\tools\Verify*.java).FullName
javac -proc:none -cp $cp -d .tools\palette-test @tests
java -cp $cp net.minecraft.world.level.levelgen.VerifyTerrainKernels
java --add-modules=jdk.incubator.vector -cp $cp net.minecraft.world.level.levelgen.VerifyTerrainKernels
java -cp $cp net.minecraft.world.level.biome.VerifyBiomeLookup
java -cp $cp net.minecraft.world.level.levelgen.densityfunction.VerifyDensityBuffers
java -cp $cp net.minecraft.world.level.chunk.storage.VerifyChunkWrites
java -cp $cp net.minecraft.world.level.block.VerifySculkSpread
java -cp $cp VerifyFeaturePlacement
java -cp $cp net.minecraft.world.level.chunk.storage.VerifyPendingWrites
java -Xms512M -Xmx512M -XX:+UseCompactObjectHeaders -cp $cp net.minecraft.world.level.chunk.VerifyFlatPalette --bench
```

For individual runs, use the same ChunkBench build on both servers. The optional JVM property `-Dbench.orderedFeatures=true` requests each new neighboring decorator before advancing to FULL in the exact check. Sequential plugin checks do this automatically.

```powershell
# 1) Terrain parity on two seeds, 43,352,064 blocks per seed
$jar = 'benchmarks\pillow-parity.jar'
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_s1 -Mode terrain-parity -Radius 10 -Runs 1 -ExtraJvmArgs @('--add-modules=jdk.incubator.vector')
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_s2 -Mode terrain-parity -Seed "-4242424242424242" -Radius 10 -Runs 1

# Use identical arguments with stock and a distinct label for each reference run.
# One worker and serial features constrain the order of neighboring feature writes.
$serial = @('-Dpillowmc.serialFeatures=true')
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_exact -Mode wg-parity-exact -Radius 4 -Threads 1 -Runs 1 -ExtraJvmArgs $serial
# Optionally generate one extra ring and hash the same inner 81 chunks.
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_halo -Mode wg-parity-exact -Radius 4 -Threads 1 -Runs 1 -ExtraJvmArgs ($serial + '-Dbench.parityHalo=1')

# 2) Sky & Block lighting parity (complex synthetic + vanilla terrain + 120 dynamic mutations)
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_light -Mode light-parity -Radius 4 -Runs 1

# 3) Bukkit/Spigot plugin API compatibility
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_compat -Mode plugin-compat -Radius 4 -Runs 1 -Threads 1 -ExtraJvmArgs $serial
.\scripts\run-worldgen-bench.ps1 -ServerJar $jar -Label verify_seq -Mode plugin-compat -Radius 4 -Runs 1 -Threads 1 -ExtraJvmArgs ($serial + '-Dbench.sequentialCompat=true')

# 4) Runtime parity (PathFinder, BlockCollisions, EntityQueries, Redstone/Fluid, Chunk+Light packets)
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label verify_rt -Mode runtime-parity

# 5) Official CaffeineMC Lithium 41-test GameTest suite head-to-head vs. Stock Spigot 26.3
.\scripts\run-lithium-gametest.ps1 -RepeatCount 3
```

---

## License

All original code, patches, and benchmark tools in this repository are licensed under the [MIT License](LICENSE). Minecraft and Spigot remain property of their respective owners; no Mojang code is distributed in this repository.
