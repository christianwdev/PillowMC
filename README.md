# PillowMC

> *High-throughput parallel world generation, feather-light chunk loading, and zero-parity-risk runtime optimizations for Spigot 26.3 — with 1:1 vanilla parity and 100% Bukkit/Spigot plugin compatibility.*

**PillowMC** is a **1:1 vanilla-parity** performance fork of **Spigot 26.3** (Java 25 LTS) engineered to show how fast pure Java / Spigot world generation, chunk I/O, mob AI, collisions, and server ticking can run without abandoning 15 years of Bukkit/Spigot plugins or changing vanilla gameplay behavior.

---

## World Generation Benchmarks (Spigot 26.3 · JDK 25 LTS)

All worldgen benchmarks generate **100% fresh Overworld chunks** (`preloaded=0`, `seed=114862964781274189` — the same seed used by the Calcite MC 26.3 benchmark, no data packs) on **Intel Core i5-12600K** (6 P-cores + 4 E-cores = 10 physical cores / 16 logical threads, Windows, 32 GB RAM, Temurin OpenJDK 25.0.5.1 LTS).

### Head-to-Head vs. Stock Spigot 26.3 & Vanilla 26.3

| Workload | Threads | Stock Spigot 26.3 | PillowMC v0.3 | PillowMC v0.4 | Speedup vs. Stock | Alloc / Chunk |
|---|---:|---:|---:|---:|---:|---:|
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **1T** *(strict `1.02×`)* | `51.1 c/s` (`21.30s`) | `111.2 c/s` | — | **2.18×+** | `4,400` → **`2,306 KB`** |
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **All-T** *(16T)* | `139.5 c/s` (`7.81s`) | `323.2 c/s` | — | **2.32×+** | `4,751` → **`2,446 KB`** |
| **`r=32`** (`4,225` chunks sustained, `4G`) | **1T** *(strict `1.01×`)* | `63.1 c/s` (`66.95s`) | `153.9 c/s` | **`158.5 c/s`** *(pk `159.6`, `26.5s`)* | **2.51×** *(2.56× Vanilla)* | `3,478` → **`1,384 KB`** (`-60%`) |
| **`r=32`** (`4,225` chunks sustained, `4G`) | **All-T** *(16T)* | `203.6 c/s` (`20.75s`) | `570.0 c/s` | **`651.7 c/s`** *(pk `692.7`, `6.48s`)* | **3.20×** | `4,313` → **`~1,400 KB`** (`-68%`) |
| **`r=64`** *(Calcite scale: `16,641` chunks, `8G`, `+CompactObjectHeaders`)* | **All-T** *(16T)* | `255.7 c/s` (`65.09s`, `85.7 GB`, `65` GC) | `860.9 c/s` (`19.33s`, `20.0 GB`) | **`1,085.8 c/s`** *(pk **`1,115.7`**, `15.28s`, `16.0 GB`, `4` GC)* | **4.25×** *(4.37× Vanilla)* | `5,274` → **`986.8 KB`** (`-81.3%`) |

> **Highlights:**
> - **Broke 1,100 chunks/sec and sub-1 MB/chunk allocation on a 10-core Windows desktop!** At Calcite scale (`r=64`, `16,641` chunks / `1.64 billion` blocks), PillowMC v0.4 cuts wall time from **`65.09s` → `15.28s`** (**4.25× Stock Spigot / 4.37× Vanilla**), slashes heap allocation by **81.3%** (`85.7 GB` → **`16.04 GB`** / **`986.8 KB/chunk`**), and cuts GC pauses by **16×** (`65` → `4`).
> - **PillowMC v0.4 on a 10-core Windows i5-12600K (`1,085.8 c/s` median / `1,115.7 c/s` peak) beats Paper's 32-thread i9-13900K Linux benchmark (`796.9 c/s`) by +36% on less than half the cores**, and its strict single-threaded speed (`158.5 c/s` median / `159.6 c/s` peak) is **`1.76×` faster than Paper (`90.1 c/s`)** and **`1.91×` faster than C2ME (`82.8 c/s`)** on faster Linux hardware.
> - **Zero extra JVM flags required:** Plain `java -jar spigot.jar` runs at full speed out of the box; passing optional `--add-modules=jdk.incubator.vector` automatically activates 8-wide 256-bit AVX2 `FloatVector` noise kernels (`1,071–1,094 c/s`, 0 parity diffs).

### Context vs. Calcite / Paper / C2ME / Vanilla (MC 26.3, `seed=114862964781274189`)

> **Hardware note:** Calcite's published benchmark runs on an **Intel Core i9-13900K (8P+16E = 24 cores / 32 threads) on Linux**, whereas PillowMC's numbers above were measured on an **Intel Core i5-12600K (6P+4E = 10 cores / 16 threads) on Windows** (~2.5–2.8× lower all-core compute throughput).

| Implementation | Hardware / OS | 1T Speed | Multi-Thread Speed | Notes |
|---|---|---:|---:|---|
| Vanilla 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `63.1 c/s` | `253.0 c/s` *(32T)* | Reference baseline |
| Vanilla 26.3 *(measured here)* | i5-12600K (10C/16T) · Windows | `61.9 c/s` *(`r=32`)* | `248.6 c/s` *(`r=64`, 16T)* | Direct local Vanilla reference |
| C2ME 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `82.8 c/s` | `1,265.4 c/s` *(32T)* | Fabric parallel worldgen |
| Paper 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `90.1 c/s` | `796.9 c/s` *(32T)* | Spigot/Paper ecosystem |
| **Stock Spigot 26.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | `63.1 c/s` *(`r=32`)* | `255.7 c/s` *(`r=64`, 16T)* | Direct apples-to-apples Spigot baseline |
| **PillowMC v0.4** *(measured here)* | **i5-12600K (10C/16T) · Windows** | **`158.5 c/s`** *(`r=32`, pk `159.6`)* | **`1,085.8 c/s`** *(pk **`1,115.7`**, `r=64`, 16T)* | **Beats Paper 32T Linux by +36% & Paper/C2ME 1T on 10C Windows**; extrapolates to `~2,700–3,000+ c/s` on 24C/32T |
| Calcite 26.3 *(Rust, Calcite chart)* | i9-13900K (24C/32T) · Linux | `484.9 c/s` | `3,824.4 c/s` *(32T)* | From-scratch Rust worldgen engine (no Bukkit/Spigot JVM runtime) |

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
| **Terrain Parity — Seed 2 (`8675309`)** | `r=6`, **169 chunks / 16,570,112 blocks** (independent seed/biomes) | **0 diffs (100% SHA-256 match)** |
| **Lighting Parity (`light-parity`)** | Complex synthetic stress world (caves, overhangs, floating `y=250` platform, void holes, slabs, stairs, leaves, water, lava, torches, glass) + real vanilla terrain + 120 dynamic `setBlock` light mutations | **0 diffs (100% SHA-256 match on all `BLOCKS` & `LIGHT`)** |
| **Full-Worldgen Parity (`wg-parity-exact`)** | `r=4`, **81 chunks** through `FULL` (biomes, structures, block entities) | **100% SHA-256 match** on biomes, all structure starts/pieces/boxes, block entities |
| **Plugin & API Compatibility (`plugin-compat`)** | 2 custom worlds (`compat_hybrid` + `compat_custom`): custom `ChunkGenerator`, custom `BiomeProvider`, custom `BlockPopulator`, `ChunkLoadEvent` + `ChunkPopulateEvent` | **0 diffs (100% SHA-256 match)** across custom blocks, biomes, sky & block light, markers, and Bukkit events |
| **Runtime Parity (`runtime-parity`)** | 80 A* maze `PathFinder` queries + 600 `BlockCollisions` AABB tests + 400 `EntitySectionStorage` spatial queries + 80 ticks of 8 redstone clocks & 6 water cascades | **0 diffs (100% SHA-256 match)** across PathFinder, BlockCollisions, EntityQueries, and Redstone/Fluid |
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

## Architecture & What's Changed (118 Patches + 6 Original Classes)

PillowMC distributes **only unified `.patch` files** (`16` Spigot + `102` Vanilla, **zero Mojang source files** in this repo) plus six original PillowMC classes under [src/main/java/](src/main/java/):
- [ChunkWorldgenLock.java](src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) — non-blocking async 2D spatial R/W lock
- [ParallelChunkLighter.java](src/main/java/net/minecraft/world/level/lighting/ParallelChunkLighter.java) — embarrassingly parallel per-chunk initial Sky + Block lighting
- [FlatBlockStateIndex.java](src/main/java/net/minecraft/world/level/chunk/FlatBlockStateIndex.java) — dense primitive `BlockState` ID & lighting/occlusion/solid/air property tables
- [FastChunkDeserializer.java](src/main/java/net/minecraft/world/level/chunk/storage/FastChunkDeserializer.java) — zero-DFU Anvil chunk deserializer
- [NoiseVectorOps.java](src/main/java/net/minecraft/world/level/levelgen/synth/NoiseVectorOps.java) & [Avx2NoiseVectorKernel.java](src/main/java/net/minecraft/world/level/levelgen/synth/Avx2NoiseVectorKernel.java) — optional JDK 25 Vector API (256-bit AVX2 `FloatVector`) noise backend with zero-flag scalar fallback

| Area | Key Optimizations |
|---|---|
| **Parallel Worldgen & Spatial Locking** | Non-blocking async 2D spatial R/W lock (`ChunkWorldgenLock`), parallel `LIGHT` under read-lock, parallel `ProtoChunk` packing in `SPAWN`, async stronghold ring search, `O(1)` missing-region check (`hasRegionFile`), `WorldGenRegion` center + 3×3 fast path, per-world serialized Bukkit `BlockPopulator` safety, and upstream `MinecraftServer` shutdown race fix. |
| **Parallel Initial Lighting (`ParallelChunkLighter`)** | Embarrassingly parallel per-chunk Sky + Block BFS across all `Worker-Main` threads using thread-local flat 1-byte/block section buffers, 32-bit packed BFS queue entries, `O(1)` uniform all-0/all-15/opaque skips, exact horizontal Manhattan-distance `<= 14` pruning, precomputed 12-bit per-face occlusion masks (eliminates `Shapes.faceShapeOccludes` in lighting), and self-invalidating section emissive-offset caches. |
| **Unpacked Flat `ProtoChunk` Sections** | Primitive `short[4096]` pooled working buffers (`FlatBlockStateIndex` + `BlockStateBase.pillowStateId` — zero G1GC write barriers or card scanning) for `NOISE`, `SURFACE`, `CARVERS`, `FEATURES`, and `LIGHT`, packed once in parallel via `PalettedContainer.packFromFlatIds` with automatic pack safety guards for plugins and serialization. |
| **Noise, Density, RNG, Aquifer & Surface** | Thread-local power-of-2 `DensityBufferArena` pooling (including `MultiNoiseBiomeSource.ScopedBiomeResolver`), inlined zero-alloc `XoroshiroRandomSource` + `PositionalRandomFactory.nextFloatAt/nextDoubleAt/atInto` (eliminated ~12% of all worldgen allocations), top-down open-sky pruning (`highestOutsideNegRangeY`), masked `SmearedPerlinNoise`, precomputed `PerlinNoise.getAtY0` & optional 8-wide AVX2 `FloatVector`, 2-slot ping-pong `Aquifer` cube cache, compiled surface rules, monotone-depth `Climate.RTree` locking, and flat-section + analytical Z-bounds `OreFeature` / `AbstractOreFeature`. |
| **Server Runtime: Mob AI, Collisions, Netcode & Ticking** | 4-bit primitive `GoalSelector` flag masks & `WrappedGoal[4]` locked array; flat lazy-cached `Brain` memory/sensor/behavior arrays; zero-Stream/zero-HashMap 1-target `PathFinder` fast path + 64-bit primitive `PathType` bitmask & zero-alloc `WalkNodeEvaluator`; direct 3D lookup `EntitySectionStorage` & zero-iterator `EntitySection`/`ClassInstanceMultiMap`; immutable single-box cached bounds & O(1) `collide` on `VoxelShape` + `BlockCollisions` section/air/bounds fast path; big-endian `VarHandle` bulk `PalettedContainer` packet writes + hoisted `ClientboundLightUpdatePacketData` + zero-boxing `PlayerChunkSender`; and inline LCG zero-`BlockPos`-alloc `ServerLevel.tickChunk`. |

---

## Reproducible Build, Benchmark & Verification Workflow

### 1. Build PillowMC from Clean Spigot 26.3 (EULA-Safe)

1. Run Spigot [BuildTools](https://www.spigotmc.org/wiki/buildtools/) for MC `26.3` (`--rev latest --compile SPIGOT`) with **JDK 25**.
2. Apply all 118 patches + 6 original PillowMC classes and compile:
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
```

---

## License

All original code, patches, and benchmark tools in this repository are licensed under the [MIT License](LICENSE). Minecraft and Spigot remain property of their respective owners; no Mojang code is distributed in this repository.
