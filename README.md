# PillowMC

PillowMC is a performance-focused fork of **Spigot 26.3** for **Java 25**. It aims to reduce tick time and memory use while preserving Minecraft world generation, Spigot behavior and Bukkit plugin compatibility.

[Downloads & benchmarks](https://christianwdev.github.io/PillowMC/) · [Build from source](#build-from-source) · [Configuration & commands](#configuration-and-commands) · [Auditor guide](docs/auditor-guide.md) · [Development guide](docs/development.md)

## Compatibility

PillowMC is a development build. Back up your world and test a copy with your plugins before migrating.

- **Plugins.** WorldEdit, WorldGuard, LuckPerms, PlaceholderAPI, CoreProtect, GriefPrevention and Multiverse-Core passed [operation, restart and cross-server read tests](benchmarks/plugins/README.md). We also tested all seven together with 12 and 48 connected clients.
- **World generation.** Parallel decoration order can vary between runs on stock Spigot. PillowMC matched Spigot when we replayed the same order. TerraformGenerator and Chunky produced different hashes across repeated runs on stock and across builds.
- **Lighting.** VoidGen matched during fresh generation. Skylight and packet hashes varied after reload. See the [plugin reports](benchmarks/plugins/README.md) for the tested versions and remaining differences.

## Build from source

On Windows, install Git and JDK 25. Download [Spigot BuildTools](https://www.spigotmc.org/wiki/buildtools/) to `buildtools\BuildTools.jar` in a fresh checkout. Run the following in PowerShell from the repository root.

```powershell
Push-Location .\buildtools
java -jar BuildTools.jar --rev 26.3 --compile SPIGOT
Pop-Location

.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools
```

Copy `buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar` to a separate server directory as `pillow.jar`. Start the server from that directory.

```sh
java -Xms2G -Xmx6G -jar pillow.jar --nogui
```

Adjust the heap to fit your host. Leave room for the rest of the JVM and the operating system. See [server settings](benchmarks/README.md#server-settings) for the Vector API and native compression, [Linux memory profiles](benchmarks/memory/README.md) for smaller hosts, or [Java 25 AOT caching](benchmarks/memory/aot.md) for faster restarts (~31% faster ready time on 24 CPUs).

To prepare a verified Java 25 AOT cache (`pillow.aot`) without touching your live world:

```sh
# Linux / macOS
./scripts/pillow-aot.sh --jar pillow.jar --accept-eula

# Windows (PowerShell)
.\scripts\pillow-aot.ps1 -Jar pillow.jar -AcceptEula
```

Keep `-XX:AOTCache` and `--add-modules=jdk.incubator.vector` as separate launch choices on JDK 25.

## Configuration and commands

PillowMC creates `pillow.yml` alongside `spigot.yml` with strict-parity defaults for compression (`fast-deflate` pure-Java `FastDeflater`, `packet-deflate-level`, `chunk-deflate-level`, `adaptive-chunk-deflate`, `native-packets`, `libdeflate-path`), worldgen (`parallel-lighting`, startup-only `serial-features`), networking (`tick-packet-batching`), storage (`auto-truncate-regions`, `auto-compact-slack-percent`), and pregeneration (`max-in-flight-tiles`). Explicit `-Dpillowmc.*` JVM properties always take precedence over `pillow.yml`.

Run `/pillow` (alias `/pillowmc`) from the console or as an operator:

| Command | Permission | Action |
| --- | --- | --- |
| `/pillow status` | `pillowmc.status` | Inspect live TPS, MSPT, heap/non-heap memory, GC, loaded chunks/entities, runtime flags, and active `pillow.yml` settings. |
| `/pillow reload` | `pillowmc.reload` | Safely hot-reload `pillow.yml` without restarting (keeps prior settings on YAML syntax errors). |
| `/pillow aot` | `pillowmc.status` | Inspect Java 25 AOT Cache launch status and setup commands. |
| `/pillow compact [world]` | `pillowmc.compact` | Crash-safely defragment Anvil `.mca` region files asynchronously without blocking live chunk reads or saves. |
| `/pillow pregen 0 0 1024 world` | `pillowmc.pregen` | Generate a square centered at `(0, 0)` with a 1,024-block radius in `world`. |
| `/pillow pregen status` / `cancel` | `pillowmc.pregen` | Check or cancel the active pregeneration job and release its temporary chunk tickets. |

Grant `pillowmc.admin` to authorize all `/pillow` subcommands. Only one pregeneration job can run at a time. Omitting the world name selects the first loaded world. Cancellation preserves generated terrain and existing forced chunks.

[Estimate the chunk count and generation time](https://christianwdev.github.io/PillowMC/#estimate)

## Benchmarks

We ran these workloads on a dedicated **AMD Ryzen 9 9900X** with 12 cores, 24 hardware threads, NVMe RAID 1 and Ubuntu 24.04. The [benchmark site](https://christianwdev.github.io/PillowMC/) includes interactive charts, raw samples and reproduction instructions. Each workload measures a different part of the server. The results do not establish a player limit.

### World generation benchmarks

[![Sustained saved chunks per second on one and 24 logical CPUs for PillowMC, Calcite, Paper and Fabric with C2ME.](benchmarks/art/pillowmc-world-generation.png)](https://christianwdev.github.io/PillowMC/#generation)

| Server | 1 CPU · first area | 1 CPU · sustained | 24 CPUs · first area | 24 CPUs · sustained |
| --- | ---: | ---: | ---: | ---: |
| **PillowMC** | 196.0 | 236.0 | 2,072.5 | 2,289.8 |
| Calcite | 223.6 | 226.9 | 2,341.1 | 2,350.6 |
| Paper + Chunky | 88.7 | 94.3 | 830.7 | 925.3 |
| Fabric + C2ME + Chunky | 74.0 | 77.4 | 750.0 | 812.2 |

Rates are **saved chunks per second** on Minecraft 26.3 with the same seed and no players. The first area follows spawn warmup. Sustained rates combine the next three areas. Timing includes the save flush, and the verifier checked target chunks on disk before shutdown.

PillowMC used optional native compression. Worker counts and square boundaries differed by server. See the [test configuration](benchmarks/README.md), [per-area results](benchmarks/results/comparison_ryzen_9900x.json) and [separate two-server comparison](benchmarks/README.md#two-server-follow-up) (where the merged M1–M21 build with native libdeflate reached **252.77 c/s** sustained on 1 CPU vs. Calcite’s `227.87 c/s` and **2,597.18 c/s** sustained on 24 CPUs vs. Calcite’s `2,353.97 c/s`, leading across all 8 areas on both 1 CPU and 24 CPUs).

### Gameplay, networking and memory

The [balanced survival benchmark](benchmarks/capacity/README.md#balanced-survival-workload) combines 40 connected players, 41 plugins, world generation, farms, combat and redstone. A separate [100-client comparison with Calcite](benchmarks/capacity/README.md#shared-workload-with-calcite) measures initial chunk delivery, walking and chat without plugins.

| Workload | PillowMC | Stock Spigot |
| --- | ---: | ---: |
| [Player tracking](benchmarks/tracking/README.md#forty-eight-connected-clients) · 48 clients and 1,024 armor stands | 5.20 ms/tick | 9.24 ms/tick |
| [Active mobs](benchmarks/tracking/README.md#active-mobs) · 640 pigs | 2.61 ms/tick | 4.58 ms/tick |
| [Redstone](benchmarks/tracking/README.md#redstone-and-plugin-events) · 12-block wire with event listeners | 419.66 µs/pulse | 496.36 µs/pulse |
| [Plugin event dispatch](benchmarks/tracking/README.md#plugin-event-dispatch) · 8 listeners (`callEvent`) | 30.58 ns/call | 52.29 ns/call |
| [Chunk packets](benchmarks/packets/README.md) · encoding on one CPU | 137,486 packets/s | 103,074 packets/s |
| [Packet compression](benchmarks/packets/README.md#packet-compression) · pure-Java `FastDeflater` HT4 default (i5-12600K, 1 CPU) | 4,257 packets/s (11.8 B/pkt) | 1,124 packets/s (42,410 B/pkt) |
| [Process memory](benchmarks/memory/README.md#standard-process-memory-in-mib) · standard launch | 1,007.79 MiB | 1,098.38 MiB |
| [Process memory](benchmarks/memory/README.md#small-linux-servers) · two CPUs, 512 MiB heap limit | 473.30 MiB | 541.82 MiB |
| [Live Java heap](benchmarks/memory/README.md#live-java-heap-with-1024-target-chunks) · after collection | 161.10 MiB | 223.94 MiB |

The memory tests loaded 1,024 target chunks from the same saved world. Process memory includes the JVM and native allocations. The [memory study](benchmarks/memory/README.md) also covers Vanilla, Paper, Calcite and the effects of JVM settings on startup, generation and tick latency. [Packet compression](benchmarks/packets/README.md#packet-compression) was measured separately from encoding.

### Latest Wave V verification · Intel Core i5-12600K & Raspberry Pi 4 ARM64

All eight suites below were measured on the same signed-off Wave V build (`SHA-256 d622a784...`, 345 audited files, 55 Java verifiers) with exact trace/checksum parity verified against Stock Spigot 26.3 (`SHA-256 131caf7e...`):

| Workload (Host) | PillowMC Wave V | Baseline / Stock Spigot | Improvement |
| --- | ---: | ---: | ---: |
| [41-plugin / 40-player survival](benchmarks/results/capacity_full_balanced_wave_v_i5_12600k.json) (i5-12600K, 3 rounds) | **18.45 TPS** mean (18.88 peak · 39.7 ms CPU) | 10.17 TPS (M21) · 13.58 TPS (Waves A–E) | **+81.4%** vs M21 |
| [41-plugin / 32-player survival](benchmarks/results/capacity_full_balanced_32p_wave_v_i5_12600k.json) (i5-12600K, 3 rounds) | **20.00 / 20.00 / 19.92 TPS** (32.7 ms CPU) | — | **20.00 TPS** (2/3 rounds) |
| [100-player walking swarm](benchmarks/results/capacity_swarm_100_wave_v_i5_12600k.json.gz) (i5-12600K, 3 rounds) | **20.000 / 20.000 / 19.996 TPS** (1.11 s view p50) | 71,000+ chunks delivered | **20.000 TPS** |
| [48-player tracking + queries](benchmarks/results/tracking_48_wave_v_i5_12600k.json) (i5-12600K, 4 rounds) | **385.3 µs/tick** · 1.15 KiB/tick · **4.75 ms** tick50 | 6,112 µs/tick · 20.06 MiB/tick · 14.04 ms tick50 | **15.86×** tracking · **-99.994%** alloc |
| [640 active mobs](benchmarks/results/mob_contacts_wave_v_i5_12600k.json) (i5-12600K, 4 rounds) | **2.77 ms** tick50 · **3.75 ms** p95 · 0.37 MiB/tick | 7.26 ms tick50 · 10.26 ms p95 · 3.60 MiB/tick | **2.62×** tick50 · **-89.6%** alloc |
| [Redstone wires](benchmarks/results/wires_wave_v_i5_12600k.json) (i5-12600K, 2,048 pulses, 4 rounds) | **498.7 ms** (no listeners) · **678.2 ms** (listeners) | 1,072.0 ms · 1,294.4 ms | **2.15×** / **1.91×** faster |
| [Plugin event dispatch](benchmarks/results/events_wave_v_i5_12600k.json) (i5-12600K, 4 rounds, `c97dee11`) | **11.81 ms** (2M single) · **17.29 ms** (500k multi) | 20.16 ms · 35.58 ms | **1.71×** / **2.06×** faster |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 625-chunk gen / 1,024-chunk RAM | **36.37 s** (17.19 c/s) · **506.2 MiB** peak (`-Xmx1G`) | 147.86 s (4.23 c/s) · 808.7 MiB peak (`-Xmx1G`) | **4.07×** gen · **-37.4%** peak RSS |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 1,024-chunk RAM (`-Xmx512M` SerialGC) | **397.7 MiB** @ 1,024ch · **542.4 MiB** peak (0 swap) | 574.4 MiB @ 1,024ch · 778.3 MiB peak | **-30.3%** peak RSS |

### Hopper ticking

[![Median tick times for synchronized transfers at 10,000, 50,000 and 100,000 active hoppers.](benchmarks/art/pillowmc-hoppers.png)](https://christianwdev.github.io/PillowMC/#hoppers)

With 100,000 synchronized hoppers, PillowMC 26.3 measured **1.47 ms/tick**, Calcite 26.4 measured **1.68 ms/tick** and stock Spigot 26.3 measured **71.16 ms/tick**. All three moved 5.7 million items. The mixed workload also included cooking blocks and entities. Smelt counts differed, and Calcite led in the hopper-only control and on the slowest ticks.

PillowMC and Calcite ran five fresh worlds each. Stock Spigot ran once. See the [workload and tick percentiles](benchmarks/hoppers/README.md) and [raw samples](benchmarks/results/hoppers_ryzen_9900x.json).

## Development

The repository contains [Spigot patches](patches/spigot), [vanilla patches](patches/vanilla), [API patches](patches/api) and [PillowMC source](src/main/java). After building, run `node scripts/audit-report.mjs --check` and `node scripts/test.mjs` with Node.js 22 and JDK 25. See the [auditor guide](docs/auditor-guide.md) for concurrency, memory, and plugin-compatibility invariants, and the [development guide](docs/development.md#run-the-regression-suite) for patch export, native dependencies and regression tests.

## License

PillowMC’s original code, patches and benchmark tools use the [MIT License](LICENSE). Minecraft and Spigot retain their respective licenses.
