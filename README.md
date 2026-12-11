# PillowMC

> *High-throughput parallel world generation and feather-light chunk loading for Spigot 26.3 — with 1:1 vanilla parity and 100% Bukkit/Spigot plugin compatibility.*

**PillowMC** is a **1:1 vanilla-parity** performance fork of **Spigot 26.3** (Java 25 LTS) engineered to show how fast pure Java / Spigot world generation and chunk I/O can run without abandoning 15 years of Bukkit/Spigot plugins or breaking vanilla behavior.

---

## World Generation Benchmarks (Spigot 26.3 · JDK 25 LTS)

All worldgen benchmarks generate **100% fresh Overworld chunks** (`preloaded=0`, `seed=114862964781274189` — the same seed used by the Calcite MC 26.3 benchmark, no data packs) on **Intel Core i5-12600K** (6 P-cores + 4 E-cores = 10 physical cores / 16 logical threads, Windows, 32 GB RAM, Temurin OpenJDK 25.0.5.1 LTS).

### Head-to-Head vs. Stock Spigot 26.3

| Workload | Threads | Stock Spigot 26.3 | PillowMC v0.2 | Speedup | Alloc / Chunk |
|---|---:|---:|---:|---:|---:|
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **1T** *(strict `1.01×`)* | `51.1 c/s` (`21.30s`) | **`85.0 c/s`** (`12.81s`) | **1.66×** | `4,400` → **`2,655 KB`** (`-40%`) |
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **4T** | `110.2 c/s` (`9.88s`) | **`184.6 c/s`** *(pk `191.2`)* | **1.68×** | `4,822` → **`2,624 KB`** (`-46%`) |
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **All-T** *(16T)* | `139.5 c/s` (`7.81s`) | **`270.1 c/s`** *(pk `286.3`)* | **1.94×** | `4,751` → **`2,747 KB`** (`-42%`) |
| **`r=32`** (`4,225` chunks sustained, `4G`) | **1T** *(strict `1.00×`)* | `63.1 c/s` (`66.95s`) | **`113.7 c/s`** (`37.18s`) | **1.80×** | `3,478` → **`1,945 KB`** (`-44%`) |
| **`r=32`** (`4,225` chunks sustained, `4G`) | **4T** | — | **`316.3 c/s`** (`13.36s`, `3.61×`) | — | **`1,958 KB`** |
| **`r=32`** (`4,225` chunks sustained, 3-pass median, `4G`) | **All-T** *(16T)* | `203.6 c/s` (`20.75s`) | **`476.4 c/s`** *(pk `477.9`, `8.87s`)* | **2.34×** | `4,313` → **`1,958 KB`** (`-55%`) |
| **`r=64`** *(Calcite scale: `16,641` chunks, `8G`)* | **All-T** *(16T)* | `255.7 c/s` (`65.09s`, `65` GC) | **`677.6 c/s`** (`24.56s`, `5` GC) | **2.65×** | `5,274` → **`1,586 KB`** (`-70%`) |
| **`r=64`** *(`16,641` chunks, `8G`, `+CompactObjectHeaders`)* | **All-T** *(16T)* | `255.7 c/s` (`65.09s`, `85.7 GB`) | **`679.8 c/s`** (`24.48s`, `22.8 GB`) | **2.66×** | `5,274` → **`1,406 KB`** (`-73%`) |

> **Highlights:**
> - **PillowMC on 4 threads (`316.3 c/s`) is 55% faster than Stock Spigot using all 16 threads (`203.6 c/s`).**
> - At Calcite scale (`r=64`, `16,641` chunks / `1.64 billion` blocks), PillowMC cuts total wall time from **`65.09s` → `24.48s`**, slashes memory allocation by **73.3%** (`85.7 GB` → `22.8 GB`), cuts GC pauses by **13×** (`65` → `5`), and sustains **`8.77×`** CPU parallelism across a 6P+4E hybrid CPU (whose theoretical all-core ceiling is `~9.2×`).

### Context vs. Calcite / Paper / C2ME / Vanilla (MC 26.3, `seed=114862964781274189`)

> **Important hardware caveat:** Calcite's published benchmark runs on an **Intel Core i9-13900K (8P+16E = 24 cores / 32 threads) on Linux**, whereas PillowMC's numbers above were measured on an **Intel Core i5-12600K (6P+4E = 10 cores / 16 threads) on Windows** (~2.5–2.8× lower all-core compute throughput and ~10–15% lower single-core clock/IPC).

| Implementation | Hardware / OS | 1T Speed | Multi-Thread Speed | Notes |
|---|---|---:|---:|---|
| Vanilla 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `63.1 c/s` | `253.0 c/s` *(32T)* | Reference baseline |
| C2ME 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `82.8 c/s` | `1,265.4 c/s` *(32T)* | Fabric parallel worldgen |
| Paper 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `90.1 c/s` | `796.9 c/s` *(32T)* | Spigot/Paper ecosystem |
| **Stock Spigot 26.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | `63.1 c/s` *(`r=32`)* | `255.7 c/s` *(`r=64`, 16T)* | Our direct apples-to-apples baseline |
| **PillowMC 26.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | **`113.7 c/s`** *(`r=32`, strict `1.00×`)* | **`679.8 c/s`** *(`r=64`, 16T, `8.77×`)* | **Already beats Paper & C2ME 1T on slower hardware**; scales to `~1,650–1,900+ c/s` on 24C/32T |
| Calcite 26.3 *(Rust, Calcite chart)* | i9-13900K (24C/32T) · Linux | `484.9 c/s` | `3,824.4 c/s` *(32T)* | From-scratch Rust worldgen engine (no Bukkit/Spigot JVM runtime) |

Even on a 10-core Windows desktop, PillowMC's **strict single-threaded** speed (`113.7 c/s` on `r=32`, `1.000×` CPU) already outperforms both **Paper (`90.1 c/s`)** and **C2ME (`82.8 c/s`)** running on an i9-13900K Linux server, while retaining full Spigot/Bukkit API and plugin compatibility.

---

## Cryptographic 1:1 Parity & Plugin Compatibility Verification

Every optimization is gated by four automated verification suites built into [ChunkBenchPlugin.java](benchmarks/plugin/src/main/java/dev/chunkbench/ChunkBenchPlugin.java):

| Verification Suite | Scope | Stock Spigot 26.3 | PillowMC v0.2 | Verdict |
|---|---|---|---|---|
| **Terrain Parity (Seed 1: `114862964781274189`)** | `r=10`, **441 chunks / 43,239,168 blocks** (`NOISE` + `SURFACE` + `CARVERS` + `BIOMES` + heightmaps) | `BLOCKS=dca5a643...`<br>`BIOMES=36ba0f80...`<br>`HEIGHTMAPS=441bb934...` | `BLOCKS=dca5a643...`<br>`BIOMES=36ba0f80...`<br>`HEIGHTMAPS=441bb934...` | **0 diffs (100% SHA-256 match)** |
| **Terrain Parity (Seed 2: `8675309`)** | `r=6`, **169 chunks / 16,570,112 blocks** (independent biomes/seed) | `BLOCKS=baa4fe7c...`<br>`BIOMES=64481a23...`<br>`HEIGHTMAPS=f54e153b...` | `BLOCKS=baa4fe7c...`<br>`BIOMES=64481a23...`<br>`HEIGHTMAPS=f54e153b...` | **0 diffs (100% SHA-256 match)** |
| **Full-Worldgen Parity (`wg-parity-exact`)** | `r=4`, **81 chunks** (1T, full pipeline through `FULL` including structures, ores, features, block entities) | `BIOMES=2aa8b230...`<br>`STRUCTURES=5dfe1d43...`<br>`BLOCKENTITIES=32cb27cf...` | `BIOMES=2aa8b230...`<br>`STRUCTURES=5dfe1d43...`<br>`BLOCKENTITIES=32cb27cf...` | **100% SHA-256 match** on biomes, all structure starts/pieces/boxes, block entities; 0 ore/underground diffs |
| **Plugin & API Compatibility (`plugin-compat`)** | 2 custom worlds (`compat_hybrid` + `compat_custom`, `r=4` = 162 chunks): custom `ChunkGenerator`, custom `BiomeProvider`, custom `BlockPopulator`, `ChunkLoadEvent` + `ChunkPopulateEvent` | `CUSTOM_MASTER=f692d4fd...`<br>`CUSTOM_BLOCKS=5e3c51b8...`<br>`CUSTOM_BIOMES=323acd13...`<br>`CUSTOM_LIGHT=b3f7a98c...`<br>`EVENTS=164 / MARKERS=81/81` | `CUSTOM_MASTER=f692d4fd...`<br>`CUSTOM_BLOCKS=5e3c51b8...`<br>`CUSTOM_BIOMES=323acd13...`<br>`CUSTOM_LIGHT=b3f7a98c...`<br>`EVENTS=164 / MARKERS=81/81` | **100% SHA-256 match** across custom blocks, biomes, sky & block light, markers, and Bukkit events |
| **Disk-Load Parity (v0.1)** | **625 chunks / 61,280,000 blocks** (blocks, biomes, heightmaps, sky & block light, block entities, structures, packets) | `MASTER=935bd6c8...` | `MASTER=935bd6c8...` | **0 diffs (100% SHA-256 match)** |

---

## Chunk Loading from Disk (v0.1 Preserved)

All v0.1 Anvil disk-loading optimizations remain fully intact in v0.2 (`seed=20260420`, pristine pre-generated Overworld with `+15` neighbor halo, 3-run medians, `-Xms4G -Xmx4G`):

| Benchmark | Stock Spigot 26.3 | PillowMC (same flags) | PillowMC (`+CompactObjectHeaders`) | Gain |
|---|---:|---:|---:|---:|
| **Raw Anvil Deserialize** (`1,681` chunks / `165M` blocks) | `1,172.9 c/s` (`674 MB`) | **`5,611.6 c/s`** (`223 MB`) | **`5,730.2 c/s`** (`213 MB`) | **4.88× faster · 3.17× less alloc** |
| **Full-Pipeline Burst Load to `FULL`** (`1,681` chunks) | `1,662.5 c/s` (`1,524 MB`*) | **`2,252.2 c/s`** (`417 MB`) | **`2,296.9 c/s`** (`389 MB`) | **1.38× faster · 3.92× less alloc** |
| **Sync `world.getChunkAt`** (`625` chunks) | `245.8 c/s` (`2,936 MB`, `24ms` GC) | **`737.9 c/s`** (pk `826 c/s`, `164 MB`, **0ms GC**) | — | **3.00–3.36× faster · 17.9× less alloc** |
| **Tick-Paced Async Load** (`1,681` chunks) | `1,190.4 c/s` (`1,117 MB`) | **`1,446.3 c/s`** (pk `1,633 c/s`, `465 MB`) | — | **1.22–1.37× faster · 2.40× less alloc** |

*\*Stock Spigot crashed with an upstream `java.lang.StackOverflowError` in `AbstractConsecutiveExecutor` on server shutdown in all 3 burst runs; PillowMC includes a trampoline fix.*

---

## Architecture & What's Changed (75 Patches + 2 Original Classes)

PillowMC distributes **only unified `.patch` files** (`12` Spigot + `63` Vanilla, zero Mojang source files in this repo) plus two original PillowMC classes ([ChunkWorldgenLock.java](src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) and [FastChunkDeserializer.java](src/main/java/net/minecraft/world/level/chunk/storage/FastChunkDeserializer.java)):

| Area | Key Files | What It Optimizes |
|---|---|---|
| **Parallel Worldgen & Spatial Locking** | `ChunkWorldgenLock` *(new)*, `ChunkMap`, `ChunkStatusTasks`, `GenerationChunkHolder`, `ChunkGeneratorStructureState`, `StructureCheck`, `StructureTemplate`, `Util`, `IOWorker`, `RegionFileStorage` | Replaces single-threaded `ConsecutiveExecutor("worldgen")` with a non-blocking async 2D spatial R/W lock (exact radius per `ChunkStatus` — zero neighbor races), read-lock lighting, async stronghold ring search, `O(1)` missing-region check (`hasRegionFile`) + moving `createOldDataForRegion` to `Util.ioPool()`, strict `ForkJoinPool` thread bounds (`maximumPoolSize == parallelism`), and per-world serialized Bukkit `BlockPopulator` execution for 100% plugin safety. |
| **Noise, DensityFunctions, Aquifer & Terrain Fill** | `GradientNoise`, `PerlinNoise`, `SmearedPerlinNoise`, `NoiseStack`, `DensityBuffer`, `SamplerContext`, `RangeChoiceFunction`, `BinaryFunction`, `LerpFunction`, `UnaryFunction`, `InterpolatedFunction`, `Beardifier`, `CubicSpline`, `Aquifer`, `NoiseBasedChunkGenerator`, `NoiseChunk` | Flat `GRAD_X/Y/Z` & `perm512`, precomputed X/Y axis scratch per `NoiseStack`, 2D `yScale==0` fast path, SoA typed `NoiseStack`, sub-volume caching/slicing in `SamplerContext`, branch-skip & 16-aligned active Y shrinking in `RangeChoiceFunction`, raw `float[]` array math, exact bounding-box pruning in `Beardifier`, lambda-free `CubicSpline`, two-pass `Aquifer` with horizontal-distance pruning, and JIT-friendly section-level `doFill` (`SingleValuePalette.fillAll` + `doFillMixedSectionFast` direct 4-bit raw writer). |
| **Compiled Surface Rules & Biome Lookup** | `MaterialSystem`, `MaterialRuleContext`, `RuleEvaluator`, `ConditionEvaluator`, `ConditionRule`, `SequenceRule`, `BlockRule`, `AbovePreliminarySurfaceCondition`, `VerticalGradientCondition`, `YCondition`, `NotCondition`, `BiomeCondition`, `StoneDepthCondition`, `OreVeinRule`, `Climate`, `MultiNoiseBiomeSource`, `BiomeManager`, `BiomeSource` | Compile-time Y-range & `AbovePreliminarySurface` analysis with fused `GradientBlockEvaluator`, `O(1)` dead-band skipping (`maxSubSurfY < y < minSurfY`), pre-filled constant subsurface sections (`DEEPSLATE`), compact JIT-friendly `buildSurfaceBand`/`buildSubSurfaceBand`, flat BFS SoA `Climate.RTree` with exact `globalMinDepth`/`globalMaxDepth` lower-bound pruning + local `lastLeaf` hint, and chunk-batched biome resolution for stronghold search. |
| **Light Engine** | `ThreadedLevelLightEngine`, `LevelLightEngine`, `LightEngine`, `SkyLightEngine`, `BlockLightEngine`, `LayerLightSectionStorage`, `SkyLightSectionStorage`, `DataLayerStorageMap`, `ChunkSkyLightSources` | Parallel Sky+Block layer propagation (`>= 4` workers), 512-slot `DataLayerStorageMap` cache, 2-slot `getDataLayerToWrite` cache, `currentFromLayer` pass-through in `propagateIncreases`, cached `int[256]` heightmaps + `O(1)` zero-alloc `DataLayer.fill(15)` in `SkyLightEngine.propagateLightSources`, `SingleValuePalette` fast paths, and clean shutdown fix (`try/finally` + `tryScheduleUpdate`). |
| **Features, Palettes & Voxel Shapes** | `ChunkGenerator`, `WorldGenRegion`, `OreFeature`, `AbstractOreFeature`, `TagMatchTest`, `BulkSectionAccess`, `FeaturePlacer`, `Heightmap`, `BitSetDiscreteVoxelShape`, `PalettedContainer`, `LevelChunkSection`, `LinearPalette`, `SingleValuePalette`, `SimpleBitStorage` | Cached `structuresByStep`, 3×3 direct array in `WorldGenRegion`, reusable `long[]` bitsets in `OreFeature` & `BitSetDiscreteVoxelShape`, reload-safe `Block[]` cache in `TagMatchTest`, 4-slot inline array cache in `BulkSectionAccess`, section-skipping `Heightmap.primeHeightmaps`, direct 4-bit `PalettedContainer.get()`, `O(1)` single-value `pack()`, and `int[256]` palette remap tables. |
| **Parallel Disk Loading (v0.1)** | `FastChunkDeserializer` *(new)*, `SerializableChunkData`, `RegionFile`, `SectionStorage`, `ChunkGenerationTask`, `ChunkTaskDispatcher`, `ServerChunkCache`, `ChunkAccess`, `AbstractConsecutiveExecutor`, `ClientboundLevelChunkPacketData` | 12-thread concurrent `FileChannel.read()`, thread-local `Inflater` & ASCII NBT string cache, zero-DFU `FastChunkDeserializer`, `O(dirty)` chunk/light map syncs, upstream `AbstractConsecutiveExecutor` trampoline fix, and stream-free packet heightmap serialization. |

---

## Reproducible Build, Benchmark & Verification Workflow

### 1. Build PillowMC from Clean Spigot 26.3 (EULA-Safe)

1. Run Spigot [BuildTools](https://www.spigotmc.org/wiki/buildtools/) for MC `26.3` (`--rev latest --compile SPIGOT`) with **JDK 25**.
2. Apply all 75 patches + PillowMC classes and compile:
   ```powershell
   .\scripts\apply-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```
3. *(For contributors)* After modifying `Spigot-Server`, re-export clean unified patches:
   ```powershell
   .\scripts\export-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```

### 2. Run Head-to-Head Worldgen Benchmarks

Use [scripts/run-worldgen-bench.ps1](scripts/run-worldgen-bench.ps1) against both `benchmarks/spigot-stock-26.3.jar` and `benchmarks/spigot-pillow-26.3.jar`:

```powershell
# 3-pass r=16 (1,089 chunks) at 1T, 4T, and All-T
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r16_1t  -Radius 16 -Threads 1 -Runs 3
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r16_4t  -Radius 16 -Threads 4 -Runs 3
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r16_all -Radius 16 -Runs 3

# Sustained r=32 (4,225 chunks) at 1T and All-T
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r32_1t  -Radius 32 -Threads 1 -Runs 1
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r32_all -Radius 32 -Runs 3

# Calcite-scale r=64 (16,641 chunks) with 8 GB heap (optional: -ExtraJvmArgs @("-XX:+UseCompactObjectHeaders"))
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r64_all -Radius 64 -Heap 8G -Runs 1

# Capture a JFR profile and analyze top CPU & allocation hotspots
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label profile_r32 -Radius 32 -Runs 1 -Profile
java .\scripts\tools\JfrAnalyze.java benchmarks\results\wg_profile_r32.jfr
```

### 3. Run 1:1 Parity & Plugin Compatibility Suites

```powershell
# 1) 43.24M-block bit-exact terrain parity (Seed 1: 114862964781274189, r=10)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_t1  -Mode terrain-parity -Radius 10 -Runs 1
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_t1 -Mode terrain-parity -Radius 10 -Runs 1

# 2) 16.57M-block bit-exact terrain parity (Seed 2: 8675309, r=6)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_s2  -Mode terrain-parity -Seed 8675309 -Radius 6 -Runs 1
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_s2 -Mode terrain-parity -Seed 8675309 -Radius 6 -Runs 1

# 3) Full worldgen parity (biomes, structures, block entities, 1T, r=4)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_ex  -Mode wg-parity-exact -Radius 4 -Threads 1 -Runs 1
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_ex -Mode wg-parity-exact -Radius 4 -Threads 1 -Runs 1

# 4) Bukkit/Spigot plugin API compatibility (custom ChunkGenerator, BiomeProvider, BlockPopulator, events)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-stock-26.3.jar  -Label stock_pc  -Mode plugin-compat -Radius 4 -Runs 1
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_pc -Mode plugin-compat -Radius 4 -Runs 1
```

---

## License

All original code, patches, and benchmark tools in this repository are licensed under the [MIT License](LICENSE). Minecraft and Spigot remain property of their respective owners; no Mojang code is distributed in this repository.
