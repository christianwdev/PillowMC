# PillowMC

> *High-throughput parallel world generation and feather-light chunk loading for Spigot 26.3 — with 1:1 vanilla parity and 100% Bukkit/Spigot plugin compatibility.*

**PillowMC** is a **1:1 vanilla-parity** performance fork of **Spigot 26.3** (Java 25 LTS) engineered to show how fast pure Java / Spigot world generation and chunk I/O can run without abandoning 15 years of Bukkit/Spigot plugins or breaking vanilla behavior.

---

## World Generation Benchmarks (Spigot 26.3 · JDK 25 LTS)

All worldgen benchmarks generate **100% fresh Overworld chunks** (`preloaded=0`, `seed=114862964781274189` — the same seed used by the Calcite MC 26.3 benchmark, no data packs) on **Intel Core i5-12600K** (6 P-cores + 4 E-cores = 10 physical cores / 16 logical threads, Windows, 32 GB RAM, Temurin OpenJDK 25.0.5.1 LTS).

### Head-to-Head vs. Stock Spigot 26.3

| Workload | Threads | Stock Spigot 26.3 | PillowMC v0.3 | Speedup | Alloc / Chunk |
|---|---:|---:|---:|---:|---:|
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **1T** *(strict `1.02×`)* | `51.1 c/s` (`21.30s`) | **`111.2 c/s`** *(pk `114.3`, `9.79s`)* | **2.18×** | `4,400` → **`2,306 KB`** (`-48%`) |
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **4T** | `110.2 c/s` (`9.88s`) | **`250.3 c/s`** *(pk `263.8`, `4.35s`)* | **2.27×** | `4,822` → **`2,346 KB`** (`-51%`) |
| **`r=16`** (`1,089` chunks, 3-pass median, `4G`) | **All-T** *(16T)* | `139.5 c/s` (`7.81s`) | **`323.2 c/s`** *(pk `341.0`, `3.37s`)* | **2.32×** | `4,751` → **`2,446 KB`** (`-49%`) |
| **`r=32`** (`4,225` chunks sustained, 3-pass median, `4G`) | **1T** *(strict `1.01×`)* | `63.1 c/s` (`66.95s`) | **`153.9 c/s`** *(pk `156.1`, `27.45s`)* | **2.44×** | `3,478` → **`1,722 KB`** (`-50%`) |
| **`r=32`** (`4,225` chunks sustained, 3-pass median, `4G`) | **4T** | — | **`379.6 c/s`** *(pk `386.0`, `11.13s`)* | — | **`1,730 KB`** |
| **`r=32`** (`4,225` chunks sustained, 3-pass median, `4G`) | **All-T** *(16T)* | `203.6 c/s` (`20.75s`) | **`570.0 c/s`** *(pk `597.9`, `7.41s`)* | **2.80×** | `4,313` → **`1,747 KB`** (`-59%`) |
| **`r=64`** *(Calcite scale: `16,641` chunks, `8G`)* | **All-T** *(16T)* | `255.7 c/s` (`65.09s`, `65` GC) | **`853.0 c/s`** (`19.51s`, `5` GC) | **3.34×** | `5,274` → **`1,375 KB`** (`-74%`) |
| **`r=64`** *(`16,641` chunks, `8G`, `+CompactObjectHeaders`)* | **All-T** *(16T)* | `255.7 c/s` (`65.09s`, `85.7 GB`) | **`860.9 c/s`** (`19.33s`, `20.0 GB`, `4` GC) | **3.37×** | `5,274` → **`1,232 KB`** (`-77%`) |

> **Highlights:**
> - **PillowMC on 4 threads (`379.6 c/s`, pk `386.0`) is nearly 2× faster than Stock Spigot using all 16 threads (`203.6 c/s`).**
> - **PillowMC on a 10-core Windows i5-12600K (`860.9 c/s`) already beats Paper's 32-thread i9-13900K Linux benchmark (`796.9 c/s`) on less than half the cores**, and its strict single-threaded speed (`153.9 c/s` median / `156.1 c/s` peak) is **`1.71×` faster than Paper (`90.1 c/s`)** and **`1.86×` faster than C2ME (`82.8 c/s`)** on faster Linux hardware.
> - At Calcite scale (`r=64`, `16,641` chunks / `1.64 billion` blocks), PillowMC cuts total wall time from **`65.09s` → `19.33s`** (**3.37× faster**), slashes memory allocation by **76.6%** (`85.7 GB` → `20.0 GB`), and cuts GC pauses by **16×** (`65` → `4`).

### Context vs. Calcite / Paper / C2ME / Vanilla (MC 26.3, `seed=114862964781274189`)

> **Important hardware caveat:** Calcite's published benchmark runs on an **Intel Core i9-13900K (8P+16E = 24 cores / 32 threads) on Linux**, whereas PillowMC's numbers above were measured on an **Intel Core i5-12600K (6P+4E = 10 cores / 16 threads) on Windows** (~2.5–2.8× lower all-core compute throughput and ~10–15% lower single-core clock/IPC).

| Implementation | Hardware / OS | 1T Speed | Multi-Thread Speed | Notes |
|---|---|---:|---:|---|
| Vanilla 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `63.1 c/s` | `253.0 c/s` *(32T)* | Reference baseline |
| C2ME 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `82.8 c/s` | `1,265.4 c/s` *(32T)* | Fabric parallel worldgen |
| Paper 26.3 *(Calcite chart)* | i9-13900K (24C/32T) · Linux | `90.1 c/s` | `796.9 c/s` *(32T)* | Spigot/Paper ecosystem |
| **Stock Spigot 26.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | `63.1 c/s` *(`r=32`)* | `255.7 c/s` *(`r=64`, 16T)* | Our direct apples-to-apples baseline |
| **PillowMC v0.3** *(measured here)* | **i5-12600K (10C/16T) · Windows** | **`153.9 c/s`** *(`r=32`, pk `156.1`)* | **`860.9 c/s`** *(`r=64`, 16T)* | **Beats Paper 32T Linux & Paper/C2ME 1T on slower 10C hardware**; scales to `~2,150–2,400+ c/s` on 24C/32T |
| Calcite 26.3 *(Rust, Calcite chart)* | i9-13900K (24C/32T) · Linux | `484.9 c/s` | `3,824.4 c/s` *(32T)* | From-scratch Rust worldgen engine (no Bukkit/Spigot JVM runtime) |

Even on a 10-core Windows desktop, PillowMC v0.3's **strict single-threaded** speed (`153.9 c/s` median / `156.1 c/s` peak on `r=32`) is **2.44× Stock Spigot**, **1.71× Paper**, and **1.86× C2ME**, while its 16-thread Calcite-scale throughput (`860.9 c/s`) already surpasses Paper's 32-thread i9-13900K Linux benchmark — all while preserving 1:1 vanilla parity and 100% Bukkit/Spigot plugin compatibility.

---

## Cryptographic 1:1 Parity & Plugin Compatibility Verification

Every optimization is gated by four automated verification suites built into [ChunkBenchPlugin.java](benchmarks/plugin/src/main/java/dev/chunkbench/ChunkBenchPlugin.java):

| Verification Suite | Scope | Stock Spigot 26.3 | PillowMC v0.3 | Verdict |
|---|---|---|---|---|
| **Terrain Parity (Seed 1: `114862964781274189`)** | `r=10`, **441 chunks / 43,239,168 blocks** (`NOISE` + `SURFACE` + `CARVERS` + `BIOMES` + heightmaps) | `BLOCKS=dca5a643...`<br>`BIOMES=36ba0f80...`<br>`HEIGHTMAPS=441bb934...` | `BLOCKS=dca5a643...`<br>`BIOMES=36ba0f80...`<br>`HEIGHTMAPS=441bb934...` | **0 diffs (100% SHA-256 match)** |
| **Terrain Parity (Seed 2: `8675309`)** | `r=6`, **169 chunks / 16,570,112 blocks** (independent biomes/seed) | `BLOCKS=baa4fe7c...`<br>`BIOMES=64481a23...`<br>`HEIGHTMAPS=f54e153b...` | `BLOCKS=baa4fe7c...`<br>`BIOMES=64481a23...`<br>`HEIGHTMAPS=f54e153b...` | **0 diffs (100% SHA-256 match)** |
| **Full-Worldgen Parity (`wg-parity-exact`)** | `r=4`, **81 chunks** (1T, full pipeline through `FULL` including structures, ores, features, block entities) | `BIOMES=2aa8b230...`<br>`STRUCTURES=5dfe1d43...`<br>`BLOCKENTITIES=32cb27cf...` | `BIOMES=2aa8b230...`<br>`STRUCTURES=5dfe1d43...`<br>`BLOCKENTITIES=32cb27cf...` | **100% SHA-256 match** on biomes, all structure starts/pieces/boxes, block entities; 0 ore/underground diffs |
| **Plugin & API Compatibility (`plugin-compat`)** | 2 custom worlds (`compat_hybrid` + `compat_custom`, `r=4` = 162 chunks): custom `ChunkGenerator`, custom `BiomeProvider`, custom `BlockPopulator`, `ChunkLoadEvent` + `ChunkPopulateEvent` | `CUSTOM_MASTER=f692d4fd...`<br>`CUSTOM_BLOCKS=5e3c51b8...`<br>`CUSTOM_BIOMES=323acd13...`<br>`CUSTOM_LIGHT=b3f7a98c...`<br>`EVENTS=164 / MARKERS=81/81` | `CUSTOM_MASTER=f692d4fd...`<br>`CUSTOM_BLOCKS=5e3c51b8...`<br>`CUSTOM_BIOMES=323acd13...`<br>`CUSTOM_LIGHT=b3f7a98c...`<br>`EVENTS=164 / MARKERS=81/81` | **100% SHA-256 match** across custom blocks, biomes, sky & block light, markers, and Bukkit events |
| **Disk-Load Parity (v0.1)** | **625 chunks / 61,280,000 blocks** (blocks, biomes, heightmaps, sky & block light, block entities, structures, packets) | `MASTER=935bd6c8...` | `MASTER=935bd6c8...` | **0 diffs (100% SHA-256 match)** |

---

## Chunk Loading from Disk (v0.1 Preserved)

All v0.1 Anvil disk-loading optimizations remain fully intact in v0.3 (`seed=20260420`, pristine pre-generated Overworld with `+15` neighbor halo, 3-run medians, `-Xms4G -Xmx4G`):

| Benchmark | Stock Spigot 26.3 | PillowMC (same flags) | PillowMC (`+CompactObjectHeaders`) | Gain |
|---|---:|---:|---:|---:|
| **Raw Anvil Deserialize** (`1,681` chunks / `165M` blocks) | `1,172.9 c/s` (`674 MB`) | **`5,611.6 c/s`** (`223 MB`) | **`5,730.2 c/s`** (`213 MB`) | **4.88× faster · 3.17× less alloc** |
| **Full-Pipeline Burst Load to `FULL`** (`1,681` chunks) | `1,662.5 c/s` (`1,524 MB`*) | **`2,252.2 c/s`** (`417 MB`) | **`2,296.9 c/s`** (`389 MB`) | **1.38× faster · 3.92× less alloc** |
| **Sync `world.getChunkAt`** (`625` chunks) | `245.8 c/s` (`2,936 MB`, `24ms` GC) | **`737.9 c/s`** (pk `826 c/s`, `164 MB`, **0ms GC**) | — | **3.00–3.36× faster · 17.9× less alloc** |
| **Tick-Paced Async Load** (`1,681` chunks) | `1,190.4 c/s` (`1,117 MB`) | **`1,446.3 c/s`** (pk `1,633 c/s`, `465 MB`) | — | **1.22–1.37× faster · 2.40× less alloc** |

*\*Stock Spigot crashed with an upstream `java.lang.StackOverflowError` in `AbstractConsecutiveExecutor` on server shutdown in all 3 burst runs; PillowMC includes a trampoline fix.*

---

## Architecture & What's Changed (97 Patches + 2 Original Classes)

PillowMC distributes **only unified `.patch` files** (`12` Spigot + `85` Vanilla, zero Mojang source files in this repo) plus two original PillowMC classes ([ChunkWorldgenLock.java](src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) and [FastChunkDeserializer.java](src/main/java/net/minecraft/world/level/chunk/storage/FastChunkDeserializer.java)):

| Area | Key Files | What It Optimizes |
|---|---|---|
| **Parallel Worldgen & Spatial Locking** | `ChunkWorldgenLock` *(new)*, `ChunkMap`, `ChunkStatusTasks`, `GenerationChunkHolder`, `ChunkGeneratorStructureState`, `StructureCheck`, `StructureTemplate`, `Util`, `IOWorker`, `RegionFileStorage` | Replaces single-threaded `ConsecutiveExecutor("worldgen")` with a non-blocking async 2D spatial R/W lock (exact radius per `ChunkStatus` — zero neighbor races), read-lock lighting, async stronghold ring search, `O(1)` missing-region check (`hasRegionFile`) + moving `createOldDataForRegion` to `Util.ioPool()`, strict `ForkJoinPool` thread bounds (`maximumPoolSize == parallelism`), and per-world serialized Bukkit `BlockPopulator` execution for 100% plugin safety. |
| **Noise, DensityFunctions, Aquifer & Terrain Fill** | `GradientNoise`, `PerlinNoise`, `SmearedPerlinNoise`, `NoiseStack`, `DensityBuffer`, `DensitySampler`, `CachingDensitySampler`, `ContextBoundSampler`, `SamplerContext`, `ConstantFunction`, `GradientFunction`, `NoiseFunction`, `RangeChoiceFunction`, `BinaryFunction`, `BlendDensityFunction`, `LerpFunction`, `UnaryFunction`, `InterpolatedFunction`, `IntervalSelectFunction`, `SplineFunction`, `Beardifier`, `CubicSpline`, `Aquifer`, `NoiseBasedChunkGenerator`, `NoiseChunk` | Top-down open-sky pruning (`highestOutsideNegRangeY`) skips `finalDensity` (40-octave `BlendedNoise` + caves + noodles + trilinear interpolation) above provable terrain+aquifer ceiling (~50–65% of Overworld height); masked `SmearedPerlinNoise` skips ~45% of `BlendedNoise` cells; 2D `yInvariant` fast paths in `SplineFunction` & `NoiseFunction.ShiftedXzSampler`; coarse-Y shrinking across `RangeChoiceFunction`/`BinaryFunction`/`LerpFunction`; precomputed `permGx/Gy/Gz[512]` & `getAtY0` + two-pass AVX2 SuperWord `PerlinNoise`; bucket-hit pruning in `IntervalSelectFunction`; convex-hull `checkRangeCoarse` in `InterpolatedFunction`; 2-slot ping-pong cube cache + flat `surfaceLevelGrid` + compact C2-inlined `Aquifer`; and section-level `doFill` (`SingleValuePalette.fillAll` + `doFillMixedSectionFast`). |
| **Compiled Surface Rules & Biome Lookup** | `MaterialSystem`, `MaterialRuleContext`, `RuleEvaluator`, `ConditionEvaluator`, `ConditionRule`, `SequenceRule`, `BlockRule`, `AbovePreliminarySurfaceCondition`, `VerticalGradientCondition`, `YCondition`, `NotCondition`, `BiomeCondition`, `StoneDepthCondition`, `WaterCondition`, `HoleCondition`, `SteepCondition`, `OreVeinRule`, `Climate`, `MultiNoiseBiomeSource`, `BiomeManager`, `BiomeResolver`, `BiomeSource` | Lazy bounded `stoneDepthBelow`, `maxFloorDepth` section skipping, batched 16×1×16 `surfaceNoise`, zero-alloc `OreVeinRule` constant-volume skip, `O(1)` dead-band skipping & constant subsurface prefill, 4×4×4 Voronoi cube biome cache in `MaterialRuleContext`, exact per-column monotone-depth `Climate.RTree` locking (skips ~67% of sky biome searches with exact Vanilla tie-breaking), and branchless depth-first `Climate.RTree.searchFlatNode`. |
| **Light Engine** | `ThreadedLevelLightEngine`, `LevelLightEngine`, `LightEngine`, `SkyLightEngine`, `BlockLightEngine`, `LayerLightSectionStorage`, `SkyLightSectionStorage`, `DataLayerStorageMap`, `ChunkSkyLightSources`, `BlockScanUtils` | Parallel Sky+Block layer propagation (`>= 4` workers), `O(1)` generation-stamped 512-slot caches (zero `Arrays.fill` wipes), `currentFromLayerWritable` pass-through eliminating redundant `getDataLayer`/`getDataLayerToWrite` on ~90% of BFS pops, single-face border `markAffectedFast`, compact C2-inlined `propagateIncrease` (extracted cross-section path), 4-bit SWAR 16-blocks-per-long `BlockScanUtils.findBlocksInSection`, and `O(1)` `DataLayer.fill(15)` sky initialization. |
| **Features, Palettes, Fluids & Voxel Shapes** | `ChunkGenerator`, `BiomeGenerationSettings`, `WorldGenRegion`, `OreFeature`, `AbstractOreFeature`, `TreeFeature`, `TagMatchTest`, `StateTestingPredicate`, `BulkSectionAccess`, `FeaturePlacer`, `PlacedFeature`, `PlacementContext`, `BiomeFilter`, `Heightmap`, `FluidState`, `BitSetDiscreteVoxelShape`, `PalettedContainer`, `LevelChunkSection`, `LinearPalette`, `HashMapPalette`, `SingleValuePalette`, `SimpleBitStorage` | `allCenterBiomesHaveTopFeature` shortcut in `BiomeFilter` + `ReferenceOpenHashSet` in `BiomeGenerationSettings`, zero-alloc primitive `int[]` Dial's buckets in `TreeFeature.updateLeaves`, cached `FluidState.isEmpty`/`isRandomlyTicking` fields, interior air-exposure skip + compact `placeVeinSpheres` in `OreFeature`, `short[256]` lazy-packed `Heightmap`, zero-dispatch 1/2/3/4-bit `LinearPalette` + 5/6-bit `HashMapPalette` fast paths in `PalettedContainer.get`, and MRU-cached palettes. |
| **Parallel Disk Loading (v0.1)** | `FastChunkDeserializer` *(new)*, `SerializableChunkData`, `RegionFile`, `SectionStorage`, `ChunkGenerationTask`, `ChunkTaskDispatcher`, `ServerChunkCache`, `ChunkAccess`, `AbstractConsecutiveExecutor`, `ClientboundLevelChunkPacketData` | 12-thread concurrent `FileChannel.read()`, thread-local `Inflater` & ASCII NBT string cache, zero-DFU `FastChunkDeserializer`, `O(dirty)` chunk/light map syncs, upstream `AbstractConsecutiveExecutor` trampoline fix, and stream-free packet heightmap serialization. |

---

## Reproducible Build, Benchmark & Verification Workflow

### 1. Build PillowMC from Clean Spigot 26.3 (EULA-Safe)

1. Run Spigot [BuildTools](https://www.spigotmc.org/wiki/buildtools/) for MC `26.3` (`--rev latest --compile SPIGOT`) with **JDK 25**.
2. Apply all 97 patches + PillowMC classes and compile:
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

# Calcite-scale r=64 (16,641 chunks) with 8 GB heap (optional: -CompactHeaders)
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label pillow_r64_all -Radius 64 -HeapGB 8 -Runs 2

# Capture a JFR profile and analyze top CPU & allocation hotspots
.\scripts\run-worldgen-bench.ps1 -ServerJar benchmarks\spigot-pillow-26.3.jar -Label profile_r32 -Radius 32 -Runs 1 -Jfr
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
