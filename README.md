# PillowMC

> *Feather-light chunk loading for Spigot 26.3 — without throwing away 15 years of Java & Bukkit plugins.*

**PillowMC** is an experimental, **1:1 vanilla-parity** performance fork of **Spigot 26.3** (Java 25 LTS) built to answer a simple question:

> *"Rust Minecraft servers are blazing fast at chunks—how much of that speed can we reclaim right inside Java / Spigot while keeping 100% Bukkit plugin compatibility and bit-for-bit identical world state?"*

---

## Benchmark Results (Spigot 26.3 · JDK 25 LTS · `-Xms4G -Xmx4G`)

All tests run on a pristine pre-generated Overworld (`seed=20260420`, full `+15` neighbor dependency halo so **0% terrain generation** contaminates disk loads), 3 fresh-world trials per configuration (reporting 3-run median), 22 logical cores (Windows):

| Benchmark | Stock Spigot 26.3 | PillowMC v0.1 (same flags) | PillowMC v0.1 (`+CompactObjectHeaders`) | Gain |
|---|---:|---:|---:|---:|
| **Raw Anvil Deserialize** (1,681 chunks / 165M blocks) | `1,172.9 c/s` (`674 MB`) | **`5,611.6 c/s`** (`223 MB`) | **`5,730.2 c/s`** (`213 MB`) | **4.88× faster · 3.17× less alloc** |
| **Full-Pipeline Burst Load to `FULL`** (1,681 chunks) | `1,662.5 c/s` (`1,524 MB`*) | **`2,252.2 c/s`** (`417 MB`) | **`2,296.9 c/s`** (`389 MB`) | **1.38× faster · 3.92× less alloc** |
| **Sync `world.getChunkAt`** (625 chunks) | `245.8 c/s` (`2,936 MB`, 24ms GC) | **`737.9 c/s`** (pk `826 c/s`, `164 MB`, **0ms GC**) | — | **3.00–3.36× faster · 17.9× less alloc** |
| **Tick-Paced Async Load** (1,681 chunks) | `1,190.4 c/s` (`1,117 MB`) | **`1,446.3 c/s`** (pk `1,633 c/s`, `465 MB`) | — | **1.22–1.37× faster · 2.40× less alloc** |

*\*Stock Spigot crashed with an upstream `java.lang.StackOverflowError` in `AbstractConsecutiveExecutor` on server shutdown in all 3 burst runs; PillowMC includes a trampoline fix.*

### Cryptographic 1:1 Parity Verification

Using our included [ChunkBench](benchmarks/plugin/src/main/java/dev/chunkbench/ChunkBenchPlugin.java) parity harness (`-Dbench.mode=parity`), we load **625 chunks (61,280,000 blocks)** across 4 `.mca` region files and compute per-chunk & master **SHA-256** digests covering:
- Every single `BlockState` ID (`16 × 384 × 16 = 98,304` blocks/chunk)
- Every biome quart entry (`1,536`/chunk)
- Every heightmap (`WORLD_SURFACE`, `OCEAN_FLOOR`, `MOTION_BLOCKING`, `MOTION_BLOCKING_NO_LEAVES`)
- Every SkyLight & BlockLight `DataLayer` array across all light sections
- Every BlockEntity position & serialized NBT
- Structure starts, piece counts, inhabited time, persisted status
- Exact chunk & light network packet payloads

| Server | Chunks Verified | Mismatches | Master SHA-256 |
|---|---:|---:|---|
| Stock Spigot 26.3 | 625 / 625 (61.28M blocks) | — | `935bd6c8e86f139c539a6fee7d532aa542dcd6c5e23cc15253165eaa29398215` |
| **PillowMC v0.1** | **625 / 625 (61.28M blocks)** | **0** | `935bd6c8e86f139c539a6fee7d532aa542dcd6c5e23cc15253165eaa29398215` |

---

## How PillowMC v0.1 Compares to Rust Worldgen Benchmarks (e.g. Calcite)

It's important to keep **chunk loading from disk** and **fresh worldgen** separate:
- **Chunk Loading from Disk (PillowMC v0.1 focus)**: PillowMC hits **5,730 chunks/s** raw Anvil deserialization (**4.88×** stock) and slashes sync-load memory churn by **94.4%** (**17.9×** less allocation) while maintaining full Bukkit/Spigot parity.
- **Fresh Worldgen (`seed=114862964781274189`, 1,089 brand-new chunks)**:
  - Stock Spigot 26.3 (22 logical cores, Windows): **`153.8 c/s`** (`4,294 MB` alloc)
  - PillowMC v0.1 (disk-loading patches only): **`156.9 c/s`** (`3,856 MB` alloc)
  - Calcite (Rust, i9-13900K 32T Linux): **`3,824.4 c/s`** (`484.9 c/s` on 1T vs. Paper `90.1 c/s` / C2ME `82.8 c/s`)

Why? PillowMC v0.1 intentionally routes fresh terrain generation (`needsGeneration == true`) back to Vanilla's single-threaded `worldgenTaskDispatcher` for neighbor-write safety—we haven't tackled worldgen yet!

### Phase 2 Roadmap (Attacking Worldgen & Closing the Gap in Java 25)
- [ ] **Region-locked parallel chunk generation** (replace single-threaded `ConsecutiveExecutor("worldgen")` with spatial lock-striping like C2ME/Moonrise — ~4–5× multi-core scaling)
- [ ] **Compiled/flat `DensityFunction` + JDK 25 Panama Vector API (SIMD)** Perlin noise evaluation (attacks Calcite's 5.4× single-thread advantage over Vanilla's OOP virtual call tree)
- [ ] **Streaming NBT → `PalettedContainer`** reader (bypass intermediate `CompoundTag`/`HashMap` allocation completely)
- [ ] **Native `libdeflate` via JDK 25 FFM API** (2–4× faster zlib decompression than `java.util.zip.Inflater`)
- [ ] **Starlight-style light engine rewrite**

---

## What's Changed (19 Patches + 1 New Class)

PillowMC distributes **only unified `.patch` files** (zero Mojang source files in this repo) plus our original `FastChunkDeserializer.java`:

| Area | Files | What It Fixes |
|---|---|---|
| **Parallel Region I/O & Inflate** | `IOWorker`, `RegionFileStorage`, `RegionFile` | Replaces single-threaded `PriorityConsecutiveExecutor` + `synchronized` reads with a 12-thread reader pool, concurrent positional `FileChannel.read()`, thread-local reused `Inflater` & buffers, and a 2,048-slot ASCII string cache for NBT keys/IDs. |
| **Zero-DFU Deserialization** | `FastChunkDeserializer` *(new)*, `SerializableChunkData` | Bypasses 48 `Codec.parse(NbtOps)` invocations per chunk (handling MC 26.3 `StringTag` default blockstates + cached block/biome maps) with seamless stock codec fallback. |
| **Zero-Alloc Block Counting** | `SimpleBitStorage`, `PalettedContainer` | Replaces `Int2IntOpenHashMap` (#1 CPU hotspot in `recalcBlockCounts()`) with a flat thread-local `int[]` histogram over bit-packed `long[]` + `unpackDirect()`. |
| **O(dirty) Map Syncs** | `ChunkMap`, `DataLayerStorageMap`, `LayerLightSectionStorage`, `SkyLightSectionStorage` | Eliminates `O(N)` `updatingChunkMap.clone()` and `updatingSectionData.copy()` (~38% of all JVM allocations / 2.4+ GB during sync loads) and replaces `O(N²)` `queuedSections` scans with an `O(dirty)` candidate set. |
| **Parallel Sky-Light & Scheduling** | `ChunkSkyLightSources`, `ChunkAccess`, `SectionStorage`, `ThreadedLevelLightEngine`, `ChunkTaskDispatcher`, `ChunkGenerationTask`, `ServerChunkCache` | Off-thread parallel `ChunkSkyLightSources` + `sectionPoiMask` pre-computation, batched chunk light queueing (49→1 task), immediate `POST_UPDATE` flushes, `O(1)` `removeElements()`, parallel pure-load `ChunkGenerationTask`s, and low-latency sync wakeup. |
| **Upstream Fix & Packets** | `AbstractConsecutiveExecutor`, `ClientboundLevelChunkPacketData` | Trampoline loop fixes upstream shutdown `StackOverflowError` under burst loads; stream-free `EnumMap` heightmap serialization. |

---

## Building from Source (EULA-Safe Patch Workflow)

1. Run Spigot [BuildTools](https://www.spigotmc.org/wiki/buildtools/) for MC `26.3` (`--rev latest --compile SPIGOT`) with **JDK 25**.
2. Apply PillowMC's patches and compile:
   ```powershell
   .\scripts\apply-patches.ps1 -BuildToolsDir "C:\path\to\buildtools"
   ```
3. Build the [ChunkBench](benchmarks/plugin) benchmark & 1:1 parity plugin and run head-to-head trials via `scripts/run-bench.ps1`.

---

## License

All original code, patches, and benchmark tools in this repository are licensed under the [MIT License](LICENSE). Minecraft and Spigot remain property of their respective owners; no Mojang code is distributed in this repository.
