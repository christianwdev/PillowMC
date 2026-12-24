# PillowMC

PillowMC is a performance-focused fork of **Spigot** supporting **Minecraft `26.4.1` (default), `26.4`, `26.3`, `26.2`, `26.1.2`, and `1.21.11`**. It cuts boot time, tick time, and RAM usage while preserving Minecraft world generation, Spigot behavior, and Bukkit plugin compatibility—from multi-core Ryzen servers down to a Raspberry Pi 4.

[Homepage & Downloads](https://pillowmc.net/) · [PillowMC Wiki](https://pillowmc.net/wiki) · [Supported versions](#supported-versions) · [Build from source](#build-from-source) · [Configuration & commands](#configuration-and-commands) · [Release process](docs/release-process.md) · [Multi-version guide](docs/multi-version.md) · [Auditor guide](docs/auditor-guide.md) · [Development guide](docs/development.md)

## Supported versions

All six active versions share PillowMC’s full optimization stack (AutoRAM, zero-flag Auto-AOT on Linux/macOS for JDK 25+ (opt-in on Windows), bundled native AVX2/AVX-512/NEON SIMD + MIT `libdeflate v1.27` + Mbed TLS 3.6 LTS hardware AES-128/CFB8, double-precision Y-slice SIMD & interval cell pruning on pre-26.3, split-band terrain/surface builders, pooled bulk-packed biomes, batch-parallel `/forceload`, `Beardifier` LUTs, cross-player chunk packet sharing, and cross-version parity checks), Developer Experience APIs (`common-api`, 13 Spigot-API extensions, zero-overhead DX events, `/pillow plugins`), and automated release safety gates (`worldRoundTrip`, `crashRecovery`, `killSwitches`, `productionBootstrap`):

| Minecraft | Java | Audited Files | Status |
| --- | --- | ---: | --- |
| **`26.4.1`** *(default)* | JDK 25+ | 408 / 408 | Active (Stable) |
| **`26.4`** | JDK 25+ | 408 / 408 | Active (Stable) |
| **`26.3`** | JDK 25+ | 402 / 402 | Active (Stable) |
| **`26.2`** | JDK 25+ | 353 / 353 | Active (Stable) |
| **`26.1.2`** | JDK 25+ | 353 / 353 | Active (Stable) |
| **`1.21.11`** | JDK 21+ | 348 / 348 | Active (Stable) |

## Compatibility

Always back up your world and test a copy with your plugins before upgrading any server JAR.

- **Plugins.** WorldEdit, WorldGuard, LuckPerms, PlaceholderAPI, CoreProtect, GriefPrevention and Multiverse-Core passed [operation, restart and cross-server read tests](benchmarks/plugins/README.md). We also tested all seven together with 12 and 48 connected clients.
- **Paper Async & Developer Experience APIs.** Includes strict main-thread-safe `World.getChunkAtAsync`, `getChunkAtAsyncUrgently`, `Entity.teleportAsync`, `Server.getTPS` / `getAverageTickTime`, zero-boilerplate `ItemStack` / `PersistentDataContainer` / `World` / `Player` / `Server` extensions, bounded transactional binary NBT serialization, and zero-overhead `dev.pillowmc.api.*` events across all 5 active versions without spoofing `PaperConfig`.
- **World generation.** Parallel decoration order can vary between runs on stock Spigot. PillowMC matched Spigot when we replayed the same order. TerraformGenerator and Chunky produced different hashes across repeated runs on stock and across builds.
- **Lighting.** VoidGen matched during fresh generation. Skylight and packet hashes varied after reload. See the [plugin reports](benchmarks/plugins/README.md) for the tested versions and remaining differences.

## Build from source

On Windows, install Git and JDK 25 (or JDK 21+ for `1.21.11`). Download [Spigot BuildTools](https://www.spigotmc.org/wiki/buildtools/) to `buildtools\BuildTools.jar` in a fresh checkout. Our automated builds use [build 203](https://github.com/SpigotMC/BuildTools/releases/download/build/b203/BuildTools.jar) and check its SHA-256. Run the following in PowerShell from the repository root (pass `-Version <ver>` for `26.3`, `26.2`, `26.1.2`, or `1.21.11`; defaults to `26.4.1`):

```powershell
Push-Location .\buildtools
java -jar BuildTools.jar --rev 4680 --compile SPIGOT
Pop-Location

.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools -Version 26.4.1
```

Use the build number, not the version name. Spigot can move a name to a newer release: `--rev 26.4` now builds `26.4.1`.

| Minecraft | BuildTools `--rev` |
|---|---|
| `26.4.1` | `4680` |
| `26.4` | `4678` |
| `26.3` | `4666` |
| `26.2` | `4648` |
| `26.1.2` | `4632` |
| `1.21.11` | `4598` |

To install the distinct `dev.pillowmc:pillowmc-api` Maven dependency (with `--release 17` API-only verification, sources, and Javadocs):

```powershell
.\scripts\install-api.ps1 -BuildToolsDir .\buildtools -Version 26.4.1 -VerifyApiOnly
```

Copy `buildtools\Spigot\Spigot-Server\target\spigot-26.4.1-R0.1-SNAPSHOT-bootstrap.jar` to a separate server directory as `pillowmc-26.4.1.jar`. Start the server from that directory:

```sh
java -Xmx4G -jar pillowmc-26.4.1.jar --nogui
```

PillowMC applies low-RAM, multiplayer throughput, and fast-boot tuning **automatically with zero extra flags** across all 5 active versions:

- **AutoRAM (`PillowMemoryGovernor`)**: Configures HotSpot `MinHeapFreeRatio=5`, `MaxHeapFreeRatio=20`, adaptive `G1PeriodicGCInterval=2000` (auto-pauses under tick load), caps Netty allocator arenas, runs Linux glibc `malloc_trim(0)` on quiet ticks, and evicts spawn-prep scratch & JAR listing caches once ready. Omit `-Xms` so G1 can shrink freely when idle; explicit `-XX:` flags always win (`-Dpillowmc.autoMemory=false` disables).
- **Zero-Config Auto-AOT (Linux & macOS, JDK 25+; opt-in on Windows)**: Automatically launches with direct classpath, `-XX:+UseCompactObjectHeaders`, `-XX:+UseStringDeduplication`, `-XX:TrimNativeHeapInterval=2000`, `MALLOC_ARENA_MAX=2` (POSIX `execve()` in-place with zero wrapper RAM; on Windows, `-Dpillowmc.windowsReexec=true` enables it through a child JVM, which keeps a second heap in memory and leaves the server running if the parent is killed), low-RSS G1GC sizing on `>= 1.5 GiB` heaps, and a hash-fingerprinted JDK 25 AOT cache (`bundler/pillow-<hash>.aot`) trained on first stop and loaded on every subsequent launch, then recorded again if a later session generates far more chunks than the cache learned from (`-Dpillowmc.autoAot=false` or `-Dpillowmc.noReexec=true` disables; also skipped when a remote JMX port is configured; JDK 25-only flags are automatically guarded on Java 21 / `1.21.11`).
- **Bundled Native Acceleration (Linux/Windows/macOS x64 & ARM64, JDK 25+)**: Zero-config embedded AVX2/NEON SIMD terrain kernels, MIT `libdeflate v1.27` packet & chunk compression, and Mbed TLS 3.6 LTS hardware AES-128/CFB8 connection crypto—with automatic pure-Java fallbacks on JDK 21 or when disabled.
- **Waves 5–13 Startup, Worldgen & Multiplayer Stack**: Parallel block-state & `ReloadableServerResources` boot, split-band `ChunkTerrainBuilder`, sequential-streaming `PolymorphicUpscaler`, pooled bulk-packed `CachedChunkBiomeResolver`, batch-parallel `/forceload`, `Beardifier` LUTs, lazy Copy-on-Write `PlayerAdvancements`, and stock-pipeline-safe cross-player chunk packet wire-frame & compression sharing.
- **Manual AOT pre-training**: Optionally pre-train an explicit AOT cache outside your live world:

```sh
# Linux / macOS / Raspberry Pi (optional pre-training outside live world)
./scripts/pillow-aot.sh --jar pillowmc-26.4.1.jar --accept-eula

# Windows (PowerShell)
.\scripts\pillow-aot.ps1 -Jar pillowmc-26.4.1.jar -AcceptEula
```

Keep `-XX:AOTCache` and `--add-modules=jdk.incubator.vector` as separate launch choices on JDK 25. See the [JVM, AOT & Raspberry Pi Tuning Wiki](https://pillowmc.net/wiki/tuning) for tested desktop, 512 MiB VPS, Raspberry Pi 4 ARM64, and Java 25 AOT Cache profiles.

## Configuration and commands

PillowMC creates `pillow.yml` (v2, 19 documented keys, including opt-in dedicated high-core & parallel Region I/O tuning disabled by default) alongside `spigot.yml` with strict Vanilla/Spigot parity defaults. Explicit `-Dpillowmc.*` JVM properties always take precedence over `pillow.yml`. See the full [Configuration Reference Wiki](https://pillowmc.net/wiki/configuration).

Run `/pillow` (alias `/pillowmc`) from the console or as an operator (full [Commands & Permissions Wiki](https://pillowmc.net/wiki/commands)):

| Command | Permission | Action |
| --- | --- | --- |
| `/pillow status` | `pillowmc.status` | Inspect live TPS, completed-tick MSPT percentiles (avg/p50/p95/p99/max), memory, GC, loaded chunks/entities, and active settings. |
| `/pillow worlds [world]` | `pillowmc.status` | Per-world loaded chunks, force-loaded chunks, players, distances, and entity breakdown. |
| `/pillow plugins [plugin]` | `pillowmc.status` | Live plugin inspector showing listener counts, sync/async scheduler tasks, workers, classloader, and commands. |
| `/pillow memory` | `pillowmc.status` | Heap pools, Metaspace, off-heap buffers, GC pause totals, and low-RAM mode status. |
| `/pillow doctor` | `pillowmc.status` | Automated JVM, hardware, low-RAM flag, and `pillow.yml` health check. |
| `/pillow config [list\|get\|set]` | `pillowmc.config` | Inspect or live-edit `pillow.yml` off-thread with atomic persistence (`libdeflate-path` restricted to file/JVM property). |
| `/pillow dump` | `pillowmc.dump` | Asynchronously write a secret-redacted diagnostics dump to `pillow-dumps/`. |
| `/pillow reload` | `pillowmc.reload` | Asynchronously hot-reload `pillow.yml` off-thread in FIFO order without restarting. |
| `/pillow aot` | `pillowmc.status` | Inspect Java 25 AOT Cache launch status and setup commands. |
| `/pillow compact [world]` | `pillowmc.compact` | Crash-safely defragment Anvil `.mca` region files asynchronously without blocking live chunk reads or saves. |
| `/pillow pregen <cx> <cz> <r> [world]` | `pillowmc.pregen` | Tiled async chunk pregenerator with live ETA (`status` / `cancel` preserve generated terrain and existing forced chunks). |

Grant `pillowmc.admin` to authorize all `/pillow` subcommands. [Estimate chunk count and generation time](https://pillowmc.net/#estimate).

## Benchmarks

Explore interactive charts and standalone posters on the [PillowMC homepage](https://pillowmc.net/) and full methodology in the [Benchmarks Wiki](https://pillowmc.net/wiki/benchmarks).

### All 6 Active Versions — World Generation Shootout (Ryzen 9 9900X)

Current Stable builds (tested as rc3, the same jars) on an AMD Ryzen 9 9900X (12C/24T, 65 W eco mode, Ubuntu 24.04, `-Xms6G -Xmx6G`, seed `114862964781274189`, `sync-chunk-writes=false`, zero user tuning flags; raw report in [all5_ryzen_9900x.json](benchmarks/results/all5_ryzen_9900x.json)). Each launch generates **99,331 chunks** in a fresh world: an `r=1024` warm-up, then the 66,049-chunk and 16,641-chunk runs below. Every figure is the median of three passes.

On Java 25, PillowMC records a startup cache during the first launch, so every later launch is faster. "First launch" is a brand-new install; the other columns are after one restart. `1.21.11` has no startup cache, so all its figures are from a first launch.

| Minecraft | Java | Boot (`Done`) | `r=2048` (66,049 chunks) | `r=2048`, first launch | `r=1024` (16,641 chunks) | World Disk (99,331 ch) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| **`26.4.1`** *(default)* | JDK 25 | **0.48 s** | **12.15 s (5,436.1 ch/s)** | 14.09 s (4,687.7 ch/s) | **2.82 s (5,909.4 ch/s)** | 1,101.5 MiB |
| **`26.4`** | JDK 25 | **0.47 s** | **12.16 s (5,429.9 ch/s)** | 14.16 s (4,664.8 ch/s) | **2.79 s (5,968.8 ch/s)** | 1,101.9 MiB |
| **`26.3`** | JDK 25 | **0.43 s** | **15.56 s (4,244.5 ch/s)** | 17.06 s (3,872.7 ch/s) | **3.41 s (4,884.4 ch/s)** | 1,006.1 MiB |
| **`26.2`** | JDK 25 | **0.80 s** | **34.94 s (1,890.4 ch/s)** | 36.97 s (1,786.6 ch/s) | **7.99 s (2,083.0 ch/s)** | 1,013.7 MiB |
| **`26.1.2`** | JDK 25 | **0.76 s** | **33.93 s (1,946.7 ch/s)** | 35.36 s (1,868.2 ch/s) | **7.77 s (2,142.3 ch/s)** | 1,008.9 MiB |
| **`1.21.11`** | JDK 21 | **1.51 s** | — | **36.74 s (1,797.7 ch/s)** | **8.22 s (2,025.7 ch/s)** | 1,014.2 MiB |

*(Minecraft `26.3+` uses Mojang’s 32-bit `float` `DensityVolume` pipeline while `26.2`/`26.1.2`/`1.21.11` use Mojang’s 64-bit `double` `NoiseChunk` pipeline. Stock Spigot `26.4.1` measured **250.7 ch/s** on the same host and seed in an earlier test. Against that, PillowMC runs **21.7× faster** on `26.4.1`. No run logged an error except Minecraft’s own occasional world generation warnings on `26.2`, `26.1.2` and `1.21.11`.)*

### Minecraft 26.4.1 vs Stock Spigot 26.4.1 (Ryzen 9 9900X)

Measured head-to-head on AMD Ryzen 9 9900X (12C/24T, Ubuntu 24.04, Temurin JDK 25, zero user flags — default Auto-AOT, AutoRAM, and bundled native AVX2 SIMD + `libdeflate v1.27` + Mbed TLS AES; raw data in [showcase_2641_ryzen_9900x.json](benchmarks/results/showcase_2641_ryzen_9900x.json)):

| Workload (Minecraft 26.4.1 · Ryzen 9 9900X) | PillowMC 26.4.1 | Stock Spigot 26.4.1 | Improvement |
| --- | ---: | ---: | ---: |
| World generation (`r=2048` after a restart, current Stable, vs 4,096-chunk tiled) | **5,436.1 ch/s** | 250.7 ch/s | **21.7× faster** |
| Warm saved-world boot (Auto-AOT · `-Xmx2G`) | **1.50 s** (`Done 0.08 s`) | 3.69 s (`Done 0.26 s`) | **2.47× faster warm boot** |
| Settled idle memory (`-Xmx2G`) | **366.3 MiB RSS** | 853.7 MiB RSS | **−57.1% idle RAM** |
| Low-heap warm boot (`-Xmx512M`) | **1.46 s** (`Done 0.07 s`) | 3.78 s (`Done 0.36 s`) | **2.59× faster low-heap boot** |
| Low-heap idle memory (`-Xmx512M`) | **368.9 MiB RSS** | 695.9 MiB RSS | **−47.0% low-heap RAM** |

### Zero-Config AutoRAM, Boot & Swarm Verification (26.3 · Waves 4.1–6)

Measured with plain `java -Xmx1G -jar pillowmc-26.3.jar --nogui` on Raspberry Pi 4 ARM64 (zero flags/scripts, Auto-AOT Pass 2) and `-Xmx3G` (no `-Xms`, no AOT) on Intel Core i5-12600K Windows:

| Workload (Host) | PillowMC 26.3 | Reference Baseline | Improvement |
| --- | ---: | ---: | ---: |
| Raspberry Pi 4 ARM64 · Fresh-world Auto-AOT boot & idle PSS (`-Xmx1G`, Wave 6) | **24.81 s** fresh boot · **317.2 MiB** idle PSS (0 swap) | 30.66 s (pre-Wave 6) · ~60–73 s (Stock Spigot) | **−38.1 MiB idle PSS · ~2.5× faster** |
| Raspberry Pi 4 ARM64 · Saved-world cold boot (`-Xmx1G`, zero flags, Wave 4.1) | **23.42 s** (Auto-AOT) | 51.50 s (Stock Spigot) | **−54.5% (2.20× faster)** |
| Raspberry Pi 4 ARM64 · 1,024-chunk RAM (`-Xmx1G`, zero flags, Wave 4.1) | **323.8 MiB** idle · **435.4 MiB** loaded · **465.3 MiB** peak (0 swap) | 469.3 idle · 710.6 loaded · 1,046.2 peak (Stock Spigot) | **−55.5% peak RSS** |
| i5-12600K · Live idle Java heap (`-Xmx2G`) | **69.1 MiB** live (**92.0 MiB** committed) | 133.6 MiB live (pre-Wave 1 PillowMC) | **−48.3% live heap** |
| i5-12600K · Fresh-world boot & idle WS (`-Xmx3G`, no AOT) | **7.25 s** boot · **408.0 MiB** idle WS | 12.35 s boot · 660.8 MiB idle WS (pre-Wave 1) | **−41.3% boot · −38.3% idle** |
| i5-12600K · 50-player swarm (`-Xmx3G`, 2 rounds) | **19.98 TPS** · **874 MiB** end WS · 917 MiB peak | 1,466 MiB end · 1,489 MiB peak (pre-Wave 1) | **−40.4% RAM** |
| i5-12600K · 150-player swarm (`-Xmx3G`, 2 rounds) | **19.93 TPS** (39.4 ms) · **1,693 MiB** peak WS | 14.54 TPS (59.1 ms) · 3,260 MiB peak (pre-Wave 1) | **Full 20 TPS · −48.1% RAM** |
| i5-12600K · 640 AI pigs (`-Xmx3G`, 2 rounds) | **7.40 ms/tick** | 12.00 ms/tick (pre-Wave 1) | **−38.3% tick time** |

### Latest Verification · AMD Ryzen 9 9900X & Raspberry Pi 4 ARM64

Measured on the latest signed-off build (`51529bf`, `SHA-256 b109209f...`, 345 audited files, 55 Java verifiers) with exact trace/checksum parity verified against Stock Spigot 26.3 (`SHA-256 131caf7e...`):

| Workload (Host) | PillowMC 26.3 | Stock Spigot 26.3 | Improvement |
| --- | ---: | ---: | ---: |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 625-chunk gen (`-Xmx1G`) | **36.37 s** (17.19 c/s) | 147.86 s (4.23 c/s) | **4.07× faster** |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 1,024-chunk RAM (`-Xmx1G`) | **487.0 MiB** loaded · **506.2 MiB** peak (0 swap) | 623.3 MiB loaded · 808.7 MiB peak | **−37.4% peak RAM** |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 1,024-chunk RAM (`-Xmx512M`) | **397.7 MiB** loaded · **542.4 MiB** peak (0 swap) | 574.4 MiB loaded · 778.3 MiB peak | **−30.3% peak RAM** |
| [100-player walking swarm](benchmarks/results/capacity_swarm_100_b2_ryzen_9900x.json.gz) (Ryzen 9 9900X, 3 rounds) | **20.00 / 20.00 / 20.00 TPS** (1.10 s view) | 70,900+ chunks · 30,000 chat receipts | **Full 20 TPS** |
| [48-player tracking + queries](benchmarks/results/tracking_48_b2_ryzen_9900x.json) (Ryzen 9 9900X, 4 rounds) | **3.60 ms/tick** · **434 µs** tracking · 1.2 KiB/tick | 9.59 ms/tick · 4,354 µs tracking · 21.0 MiB/tick | **2.66× tick · 10.0× tracking** |
| [640 active mobs](benchmarks/results/mob_contacts_b2_ryzen_9900x.json) (Ryzen 9 9900X, 4 rounds) | **3.07 ms/tick** · 3.68 ms p95 · 0.38 MiB/tick | 6.29 ms/tick · 7.24 ms p95 · 3.56 MiB/tick | **2.04× · −89.4% alloc** |
| [Redstone wires](benchmarks/results/wires_b2_ryzen_9900x.json) (Ryzen 9 9900X, 2,048 pulses, 4 rounds) | **180.1 µs** plain · **246.4 µs** w/ listeners | 390.0 µs · 467.4 µs | **2.17× / 1.90× faster** |
| [Plugin event dispatch](benchmarks/results/events_b2_ryzen_9900x.json) (Ryzen 9 9900X, 4 rounds) | **8.09 ms** (2M single) · **15.69 ms** (500k multi) | 16.30 ms · 25.89 ms | **2.02× / 1.65× faster** |
| [Packet compression](benchmarks/results/compression_b2_ryzen_9900x.json) (Ryzen 9 9900X, 1 CPU) | **6,175 pkt/s** built-in · **6,636 pkt/s** native | 1,917 pkt/s (34,129 B/pkt) | **3.22× / 3.46× faster** |
| [Standard 4 GB memory](benchmarks/results/memory_b2_ryzen_9900x.json) (Ryzen 9 9900X, 1,024 chunks) | **1,003.9 MiB** loaded · **1,035.7 MiB** peak | 1,096.4 MiB loaded · 1,421.1 MiB peak | **−27.1% peak RAM** |
| [512 MB small Linux memory](benchmarks/results/small_b2_ryzen_9900x.json) (Ryzen 9 9900X, 1,024 chunks) | **482.1 MiB** loaded · **530.4 MiB** peak | 538.6 MiB loaded · 725.8 MiB peak | **−26.9% peak RAM** |
| [Live Java heap](benchmarks/results/live_b2_ryzen_9900x.json) (Ryzen 9 9900X, 1,024 chunks) | **168.0 MiB** loaded (0 retained sections) | 223.7 MiB loaded (Vanilla: 233.6 MiB) | **−24.9% live heap** |

### World generation & hoppers (AMD Ryzen 9 9900X)

| Server | 1 CPU · first area | 1 CPU · sustained | 24 CPUs · first area | 24 CPUs · sustained |
| --- | ---: | ---: | ---: | ---: |
| **PillowMC** | **195.6** | **252.8** | **2,177.3** | **2,597.2** |
| Paper + Chunky | 88.7 | 94.3 | 830.7 | 925.3 |
| Fabric + C2ME + Chunky | 74.0 | 77.4 | 750.0 | 812.2 |

Rates are **saved chunks per second** on Minecraft 26.3 with the same Ryzen 9 9900X host and seed, save flushes included, and on-disk verification before shutdown ([PillowMC raw samples](benchmarks/results/generation_pair_ryzen_9900x.json), [Paper & C2ME raw samples](benchmarks/results/comparison_ryzen_9900x.json)).

| Workload | PillowMC | Stock Spigot |
| --- | ---: | ---: |
| [Hopper ticking](benchmarks/hoppers/README.md) · 100,000 active hoppers (5.7M items) | **1.47 ms/tick** | 71.16 ms/tick |
| [Active mobs](benchmarks/tracking/README.md#active-mobs) · 640 pigs | 2.61 ms/tick | 4.58 ms/tick |
| [Chunk packets](benchmarks/packets/README.md) · encoding on one CPU | 137,486 packets/s | 103,074 packets/s |

## Development

PillowMC uses a multi-version repository layout separating version-independent shared classes ([common-api/src/main/java](common-api/src/main/java), [common/src/main/java](common/src/main/java), [common-mojang/src/main/java](common-mojang/src/main/java)) from per-version patches and NMS adapters ([versions/](versions/), registered in [versions.json](versions.json), **2,272/2,272** audited files across all 6 active versions with automated cross-version optimization parity checks). After building, run `node scripts/audit-report.mjs --all --check`, `node scripts/test.mjs` (**58 Java verifiers**, **96 JS tests**), and `node scripts/release-validate.mjs --version=26.4.1 --profile=quick` (world round-trip & rollback, `SIGKILL` crash recovery, kill-switches, and production bootstrap) with Node.js 22 and JDK 25 (JDK 21+ for `1.21.11`). See the [Release Validation & RC Process](docs/release-process.md), [Developer Experience Guide](docs/developer-experience.md), [Contributing Guide](CONTRIBUTING.md), [Multi-Version & Porting Guide](docs/multi-version.md), [Developers & Safety Wiki](https://pillowmc.net/wiki/developers), [auditor guide](docs/auditor-guide.md), and [development guide](docs/development.md#run-the-regression-suite).

## License

PillowMC’s original code, patches and benchmark tools use the [MIT License](LICENSE). Minecraft and Spigot retain their respective licenses.
