# PillowMC

> *High-throughput parallel world generation, feather-light chunk loading, and zero-parity-risk runtime optimizations for Spigot 26.3 — with 1:1 vanilla parity and 100% Bukkit/Spigot plugin compatibility.*

**PillowMC** is a **1:1 vanilla-parity** performance fork of **Spigot 26.3** (Java 25 LTS) engineered to show how fast pure Java / Spigot world generation, chunk I/O, mob AI, collisions, and server ticking can run without abandoning 15 years of Bukkit/Spigot plugins or changing vanilla gameplay behavior.

---

## World Generation Benchmarks (Spigot 26.3 · JDK 25 LTS)

All worldgen benchmarks generate **100% fresh Overworld chunks** (`preloaded=0`, `seed=114862964781274189` — the same seed used by the Calcite MC 26.3 benchmark, no data packs) on **Intel Core i5-12600K** (6 P-cores + 4 E-cores = 10 physical cores / 16 logical threads, Windows, 32 GB RAM, Temurin OpenJDK 25.0.5.1 LTS).

### Head-to-Head vs. Stock Spigot 26.3 & Vanilla 26.3

| Workload | Threads | Stock Spigot 26.3 | PillowMC v0.4 | PillowMC v0.5 | Speedup vs. Stock | Alloc / Chunk |
|---|---:|---:|---:|---:|---:|---:|
| **`r=16`** (`1,089` chunks, `4G`) | **1T** *(strict)* | `51.1 c/s` (`21.30s`) | — | — | **2.18×+** *(v0.3 `111.2`)* | `4,400` → **`2,306 KB`** |
| **`r=16`** (`1,089` chunks, `4G`) | **All-T** *(16T)* | `139.5 c/s` (`7.81s`) | — | — | **2.32×+** *(v0.3 `323.2`)* | `4,751` → **`2,446 KB`** |
| **`r=32`** (`4,225` chunks sustained, `4G`) | **1T** *(strict `1.01×`)* | `63.1 c/s` (`66.95s`) | `158.5 c/s` *(pk `159.6`)* | **`166.7 c/s`** *(pk **`168.8`**, `25.0s`)* | **2.64×** *(2.69× Vanilla)* | `3,478` → **`1,335 KB`** (`-62%`) |
| **`r=32`** (`4,225` chunks sustained, `4G`) | **All-T** *(16T)* | `203.6 c/s` (`20.75s`) | `651.7 c/s` *(pk `692.7`)* | — | **3.20×+** | `4,313` → **`~1,400 KB`** (`-68%`) |
| **`r=64`** *(Calcite scale: `16,641` chunks, `8G`, `+CompactObjectHeaders`)* | **All-T** *(16T, default)* | `255.7 c/s` (`65.09s`, `85.7 GB`, `65` GC) | `1,085.8 c/s` *(pk `1,115.7`)* | **`1,171.9 c/s`** *(pk **`1,177.1`**, `14.14s`, `145.8s` CPU)* | **4.58×** *(4.71× Vanilla)* | `5,274` → **`997 KB`** (`-81.1%`) |
| **`r=64`** *(Calcite scale: `16,641` chunks, `8G`, `+CompactObjectHeaders`, **+AVX2**)* | **All-T** *(16T, AVX2)* | `255.7 c/s` (`65.09s`, `85.7 GB`, `65` GC) | `1,094.0 c/s` | **`1,190.0 c/s`** *(pk **`1,195.5`**, **`13.92s`**, **`141.9s` CPU**, `4` GC)* | **4.65×** *(4.79× Vanilla)* | `5,274` → **`997 KB`** (`-81.1%`) |

> **Highlights:**
> - **Approaching 1,200 chunks/sec (`1,190.0 c/s` median / `1,195.5 c/s` peak) on a 10-core Windows desktop!** At Calcite scale (`r=64`, `16,641` chunks / `1.64 billion` blocks), PillowMC v0.5 cuts wall time from **`65.09s` → `13.92s`** (**4.65× Stock Spigot / 4.79× Vanilla**), slashes heap allocation by **81.1%** (`85.7 GB` → **`16.2 GB`** / **`997 KB/chunk`**), and cuts GC pauses by **16×** (`65` → `4`). *(Note: sustained desktop runs under background OS load measure `1,082–1,164 c/s`; idle 3-pass medians reach `1,171.9 c/s` default / `1,190.0 c/s` AVX2.)*
> - **PillowMC v0.5 on a 10-core Windows i5-12600K (`1,171.9–1,190.0 c/s`) beats Paper's 32-thread i9-13900K Linux benchmark (`796.9 c/s`) by +47–49% on less than half the cores**, and its strict single-threaded speed (`166.7 c/s` median / `168.8 c/s` peak) is **`1.85×` faster than Paper (`90.1 c/s`)** and **`2.01×` faster than C2ME (`82.8 c/s`)** on faster Linux hardware.
> - **Zero extra JVM flags required:** Plain `java -jar spigot.jar` runs at full speed (`1,171.9 c/s` median) out of the box; passing optional `--add-modules=jdk.incubator.vector` automatically activates 8-wide 256-bit AVX2 `FloatVector` noise kernels (`1,190.0 c/s` median / `1,195.5 c/s` peak, 0 parity diffs).

### Context vs. Calcite / Paper / C2ME / Vanilla (MC 26.3, `seed=114862964781274189`)

> **Hardware note:** Calcite's published benchmark runs on an **Intel Core i9-13900K (8P+16E = 24 cores / 32 threads) on Linux**, whereas PillowMC's numbers above were measured on an **Intel Core i5-12600K (6P+4E = 10 cores / 16 threads) on Windows** (~2.5–2.8× lower all-core compute throughput).

| Implementation | Hardware / OS | 1T Speed | Multi-Thread Speed | Notes |
|---|---|---:|---:|---|
| Vanilla 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `63.1 c/s` | `253.0 c/s` *(32T)* | Reference baseline |
| Vanilla 26.3 *(measured here)* | i5-12600K (10C/16T) · Windows | `61.9 c/s` *(`r=32`)* | `248.6 c/s` *(`r=64`, 16T)* | Direct local Vanilla reference |
| C2ME 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `82.8 c/s` | `1,265.4 c/s` *(32T)* | Fabric parallel worldgen |
| Paper 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `90.1 c/s` | `796.9 c/s` *(32T)* | Spigot/Paper ecosystem |
| **Stock Spigot 26.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | `63.1 c/s` *(`r=32`)* | `255.7 c/s` *(`r=64`, 16T)* | Direct apples-to-apples Spigot baseline |
| **PillowMC v0.5** *(measured here)* | **i5-12600K (10C/16T) · Windows** | **`166.7 c/s`** *(`r=32`, pk `168.8`)* | **`1,171.9–1,190.0 c/s`** *(pk **`1,195.5`**, `r=64`, 16T)* | **Beats Paper 32T Linux by +49% & Paper/C2ME 1T by ~2× on 10C Windows**; extrapolates to `~2,900–3,300+ c/s` on 24C/32T |
| Calcite 26.3 *(Calx, Calcite chart)* | i9-13900K (24C/32T) · Linux | `484.9 c/s` | `3,824.4 c/s` *(32T)* | From-scratch Calx native engine (no Bukkit/Spigot JVM runtime) |

### Same-Hardware Head-to-Head vs. Calcite 26.3 (Core Ultra 9 185H · 16C/22T · Seed `114862964781274189`)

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

## Server Runtime Benchmarks (3-Run Medians vs. Stock Spigot 26.3)

Measured via the automated deterministic [RuntimeBenchSuite.java](benchmarks/plugin/src/main/java/dev/chunkbench/RuntimeBenchSuite.java) and [scripts/run-runtime-bench.ps1](scripts/run-runtime-bench.ps1) (`-Xms4G -Xmx4G`, identical server configs and worlds, 100% vanilla mob AI & gameplay parity):

| Runtime Subsystem | Stock Spigot 26.3 (3-run median) | PillowMC v0.4 (3-run median) | Improvement |
|---|---:|---:|---:|
| **Server Startup (`Done (...)`)** | `2.37s` | **`1.47s`** | **1.62× faster (`-38%`)** |
| **Mob AI, Brain & Pathfinding** (`mob_ai`, 480 active mixed mobs: Zombies, Skeletons, Villagers, Iron Golems, Sheep, Cows) | `12.27 mspt` (`653.7 MB` alloc) | **`11.18 mspt`** *(pk `10.97`)* (`571.0 MB` alloc) | **`-8.9%` MSPT · `-12.7%` alloc** |
| **Entity Collisions & Spatial Queries** (`entity_collision`, 500 dense entities + 4,800 AABB queries) | `4.33 mspt` (`p95 6.31`, `278.2 MB` alloc) | **`3.70 mspt`** (`p95 5.42`, `241.5 MB` alloc) | **`-14.5%` MSPT · `-13.2%` alloc** |
| **Chunk Random / Fluid / Redstone Ticks** (`block_ticks`, 225 chunks, `randomTickSpeed=40`, 16 repeater clocks, 12 water cascades) | `1.15 mspt` (`62.9 MB` alloc) | **`0.90 mspt`** *(pk `0.85`)* (`42.9 MB` alloc) | **`-21.7%` MSPT · `-31.8%` alloc** |
| **Chunk+Light Packet Wire Serialization** (`netcode_packets`, 18,000 packets across 225 vanilla chunks) | `56,975 pkts/s` (`758.7 MB` alloc, `727.1 MB` wire) | **`55,174 pkts/s`** *(pk **`59,384`**)* (`755.6 MB` alloc, `719.0 MB` wire) | Parity / Peak **`+4.2%`** · smaller wire payload |

---

## Cryptographic 1:1 Parity & Plugin Compatibility Verification

Every optimization across worldgen, lighting, disk I/O, and server runtime is gated by automated cryptographic verification suites built into [ChunkBenchPlugin.java](benchmarks/plugin/src/main/java/dev/chunkbench/ChunkBenchPlugin.java) and [RuntimeBenchSuite.java](benchmarks/plugin/src/main/java/dev/chunkbench/RuntimeBenchSuite.java):

| Verification Suite | Scope | Verdict vs. Stock Spigot 26.3 |
|---|---|---|
| **Terrain Parity — Seed 1 (`114862964781274189`)** | `r=10`, **441 chunks / 43,239,168 blocks** (`NOISE` + `SURFACE` + `CARVERS` + `BIOMES` + heightmaps) — tested both default flags & `--add-modules=jdk.incubator.vector` | **0 diffs (100% SHA-256 match)** |
| **Terrain Parity — Seed 2 (`-4242424242424242`)** | `r=10`, **441 chunks / 43,239,168 blocks** (independent seed/biomes) | **0 diffs (100% SHA-256 match)** |
| **Lighting Parity (`light-parity`)** | Complex synthetic stress world (caves, overhangs, floating `y=250` platform, void holes, slabs, stairs, leaves, water, lava, torches, glass) + real vanilla terrain + 120 dynamic `setBlock` light mutations | **0 diffs (100% SHA-256 match on all `BLOCKS` & `LIGHT`)** |
| **Full-Worldgen Parity (`wg-parity-exact`)** | `r=4`, **81 chunks** through `FULL` (biomes, structures, block entities) | **100% SHA-256 match** on biomes, all structure starts/pieces/boxes, block entities |
| **Plugin & API Compatibility (`plugin-compat`)** | 2 custom worlds (`compat_hybrid` + `compat_custom`): custom `ChunkGenerator`, custom `BiomeProvider`, custom `BlockPopulator`, `ChunkLoadEvent` + `ChunkPopulateEvent` | **0 diffs (100% SHA-256 match)** across custom blocks, biomes, sky & block light, markers, and Bukkit events |
| **Real Third-Party MC 26.3 Plugins (`run-plugin-tests.ps1`)** | **VoidGen 2.4.0** (81 chunks), **TerraformGenerator 28.1.2** (full NMS `v26_3` injection, 81 chunks), **Chunky 1.5.66** (real `ChunkyAPI` pregen, `1,089` chunks) | **0 crashes / 0 errors across all 3 plugins** · **VoidGen: 0 diffs** (`232.4 → 303.8 c/s`) · **TerraformGenerator: full NMS `v26_3` injection OK** · **Chunky: 2.18× faster** (`52.5 → 114.6 c/s`, `20.75s → 9.50s`) |
| **Runtime Parity (`runtime-parity`)** | 80 A* maze `PathFinder` queries + 600 `BlockCollisions` AABB tests + 400 `EntitySectionStorage` spatial queries + 80 ticks of 8 redstone clocks & 6 water cascades | **0 diffs (100% SHA-256 match)** across PathFinder, BlockCollisions, EntityQueries, and Redstone/Fluid |
| **CaffeineMC Lithium GameTest Suite (`run-lithium-gametest.ps1`)** | All **41 official Lithium vanilla behavior GameTests** × 3 repeats (**123 tests**, collisions, pistons, redstone, TNT, hoppers, portals, fluids, mob AI, pathfinding) head-to-head vs. Stock Spigot 26.3 | **0 regressions** · **38/38 (`114/114`) deterministic Stock-passing tests 100% PASS** · Stock-flaky/upstream tests match Stock (`lava_push_speed` identical tick `56`, `ai_villager_hide_in_home` `2/3` vs `2/3`, `llama_pathfinding` 20× `3/20` vs `2/20`) · **10.3% faster CPU** (`8.19s` vs `9.13s`) |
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

## Architecture & What's Changed (129 Patches + 6 Original Classes)

PillowMC distributes **only unified `.patch` files** (`16` Spigot + `113` Vanilla, **zero Mojang source files** in this repo) plus six original PillowMC classes under [src/main/java/](src/main/java/):
- [ChunkWorldgenLock.java](src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) — non-blocking async 2D spatial R/W lock
- [ParallelChunkLighter.java](src/main/java/net/minecraft/world/level/lighting/ParallelChunkLighter.java) — embarrassingly parallel per-chunk initial Sky + Block lighting (with lock-free 4,096-entry partial-face pair occlusion cache, seed-time opaque-neighbor culling, and bit-scanning in-section BFS)
- [FlatBlockStateIndex.java](src/main/java/net/minecraft/world/level/chunk/FlatBlockStateIndex.java) — fixed 65,536-entry `static final` primitive `BlockState` ID, lighting/occlusion/solid/air property tables, and reload-safe tag-bind epoch counter
- [FastChunkDeserializer.java](src/main/java/net/minecraft/world/level/chunk/storage/FastChunkDeserializer.java) — zero-DFU Anvil chunk deserializer
- [NoiseVectorOps.java](src/main/java/net/minecraft/world/level/levelgen/synth/NoiseVectorOps.java) & [Avx2NoiseVectorKernel.java](src/main/java/net/minecraft/world/level/levelgen/synth/Avx2NoiseVectorKernel.java) — optional JDK 25 Vector API (256-bit AVX2 `FloatVector`) noise backend with zero-flag scalar fallback

| Area | Key Optimizations |
|---|---|
| **Parallel Worldgen & Spatial Locking** | Non-blocking async 2D spatial R/W lock (`ChunkWorldgenLock`), parallel `LIGHT` under read-lock, parallel `ProtoChunk` packing in `SPAWN`, async stronghold ring search, `O(1)` missing-region check (`hasRegionFile`), `WorldGenRegion` center + 3×3 fast path, per-world serialized Bukkit `BlockPopulator` safety, and upstream `MinecraftServer` shutdown race fix. |
| **Parallel Initial Lighting (`ParallelChunkLighter`)** | Embarrassingly parallel per-chunk Sky + Block BFS across all `Worker-Main` threads using thread-local flat 1-byte/block section buffers, 32-bit packed BFS queue entries, `O(1)` uniform all-0/all-15/opaque skips, seed-time opaque-neighbor culling, bit-scanning + in-section fast path BFS, exact horizontal Manhattan-distance `<= 14` pruning, precomputed 12-bit per-face occlusion masks + lock-free 4,096-entry partial-face pair occlusion cache (eliminated 7.42% `shapeOccludes` hotspot), and self-invalidating section emissive-offset caches. |
| **Unpacked Flat `ProtoChunk` Sections** | Fixed 65,536-entry `FlatBlockStateIndex` + thread-local 64-entry ring + shared pool `short[4096]` working buffers (`BlockStateBase.pillowStateId` — zero G1GC write barriers or card scanning) for `NOISE`, `SURFACE`, `CARVERS`, `FEATURES`, and `LIGHT`, packed once in parallel via `PalettedContainer.packFromFlatIds` with automatic pack safety guards for plugins and serialization. |
| **Noise, Density, RNG, Aquifer, Surface & Features** | Thread-local power-of-2 `DensityBufferArena` pooling (`DensityBufferPool` + `MultiNoiseBiomeSource.ScopedBiomeResolver`), inlined zero-alloc `XoroshiroRandomSource` + `PositionalRandomFactory.nextFloatAt/nextDoubleAt/atInto`, top-down open-sky pruning (`highestOutsideNegRangeY`), precomputed active-column/Y masked `SmearedPerlinNoise`, octave-outer L1-resident `PerlinNoise.addShiftedAtY0` & optional 8-wide AVX2 `FloatVector`, 2-slot ping-pong `Aquifer` cube cache + equal-status barrier skip, compiled surface rules + pooled 256-entry generational Voronoi biome cache (`MaterialRuleContext`) + flat-section `buildSubSurfaceBand`, zero-alloc `Climate.RTree` search, reload-safe `Heightmap` opacity bitmask & `MatchingBlockTagPredicate` sid cache (via `Holder.Reference.bindTags` tag epoch), and lock-free 512-entry `(yBand, sid)` `OreFeature` target cache covering `AllOfRuleTest`/`AnyOfRuleTest`/`HeightMatchTest`/`TagMatchTest`. |
| **Server Runtime: Mob AI, Collisions, Netcode & Ticking** | 4-bit primitive `GoalSelector` flag masks & `WrappedGoal[4]` locked array; flat lazy-cached `Brain` memory/sensor/behavior arrays; zero-Stream/zero-HashMap 1-target `PathFinder` fast path + 64-bit primitive `PathType` bitmask & zero-alloc `WalkNodeEvaluator`; direct 3D lookup `EntitySectionStorage` & zero-iterator `EntitySection`/`ClassInstanceMultiMap`; immutable single-box cached bounds & O(1) `collide` on `VoxelShape` + `BlockCollisions` section/air/bounds fast path; big-endian `VarHandle` bulk `PalettedContainer` packet writes + hoisted `ClientboundLightUpdatePacketData` + zero-boxing `PlayerChunkSender`; and inline LCG zero-`BlockPos`-alloc `ServerLevel.tickChunk`. |

---

## Reproducible Build, Benchmark & Verification Workflow

### 1. Build PillowMC from Clean Spigot 26.3 (EULA-Safe)

1. Run Spigot [BuildTools](https://www.spigotmc.org/wiki/buildtools/) for MC `26.3` (`--rev latest --compile SPIGOT`) with **JDK 25**.
2. Apply all 129 patches + 6 original PillowMC classes and compile:
   ```powershell
   .\scripts\apply-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```
3. *(For contributors)* After modifying `Spigot-Server`, re-export clean unified patches:
   ```powershell
   .\scripts\export-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```

### 2. Run Worldgen & Runtime Benchmarks

```powershell
# Worldgen (Calcite scale r=64, 16,641 chunks)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r64 -Radius 64 -HeapGB 8 -CompactHeaders -Runs 3

# Optional AVX2 Vector API acceleration (plain java -jar works without this flag)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r64_avx2 -Radius 64 -HeapGB 8 -CompactHeaders -ExtraJvmArgs '--add-modules=jdk.incubator.vector' -Runs 3

# Runtime suite (mob_ai, entity_collision, netcode_packets, block_ticks)
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_rt  -Mode runtime-bench -Suite all -Runs 3
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_rt -Mode runtime-bench -Suite all -Runs 3
```

### 3. Run All 1:1 Parity & Plugin Compatibility Suites

```powershell
# 1) 43.24M-block terrain parity (Seed 1) & 16.57M-block terrain parity (Seed 2)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label verify_s1 -Mode terrain-parity -Radius 10 -Runs 1
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label verify_s2 -Mode terrain-parity -Seed 8675309 -Radius 6 -Runs 1

# 2) Sky & Block lighting parity (complex synthetic + vanilla terrain + 120 dynamic mutations)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label verify_light -Mode light-parity -Radius 4 -Runs 1

# 3) Bukkit/Spigot plugin API compatibility
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label verify_compat -Mode plugin-compat -Radius 4 -Runs 1

# 4) Runtime parity (PathFinder, BlockCollisions, EntityQueries, Redstone/Fluid, Chunk+Light packets)
.\scripts\run-runtime-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label verify_rt -Mode runtime-parity

# 5) Official CaffeineMC Lithium 41-test GameTest suite head-to-head vs. Stock Spigot 26.3
.\scripts\run-lithium-gametest.ps1 -RepeatCount 3
```

---

## License

All original code, patches, and benchmark tools in this repository are licensed under the [MIT License](LICENSE). Minecraft and Spigot remain property of their respective owners; no Mojang code is distributed in this repository.
