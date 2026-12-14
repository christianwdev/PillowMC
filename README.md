# PillowMC

PillowMC is a performance-focused fork of **Spigot 26.3** for **Java 25**. It reduces tick time and memory use while preserving Minecraft world generation, Spigot behavior, and Bukkit plugin compatibility—from multi-core Ryzen servers down to a Raspberry Pi 4.

[Homepage & Downloads](https://christianwdev.github.io/PillowMC/) · [PillowMC Wiki](https://christianwdev.github.io/PillowMC/wiki/) · [Build from source](#build-from-source) · [Configuration & commands](#configuration-and-commands) · [Auditor guide](docs/auditor-guide.md) · [Development guide](docs/development.md)

## Compatibility

PillowMC is a development build. Back up your world and test a copy with your plugins before migrating.

- **Plugins.** WorldEdit, WorldGuard, LuckPerms, PlaceholderAPI, CoreProtect, GriefPrevention and Multiverse-Core passed [operation, restart and cross-server read tests](benchmarks/plugins/README.md). We also tested all seven together with 12 and 48 connected clients.
- **Paper Async APIs.** Includes strict main-thread-safe `World.getChunkAtAsync`, `getChunkAtAsyncUrgently`, `Entity.teleportAsync`, and `Server.getTPS` / `getAverageTickTime` without spoofing `PaperConfig`.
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

Copy `buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar` to a separate server directory as `pillowmc-26.3.jar`. Start the server from that directory:

```sh
java -XX:+UseCompactObjectHeaders -Xms512M -Xmx4G -jar pillowmc-26.3.jar --nogui
```

Adjust the heap to fit your host and leave room for the JVM and OS. See the [JVM, AOT & Raspberry Pi Tuning Wiki](https://christianwdev.github.io/PillowMC/wiki/tuning.html) for tested desktop, 512 MiB VPS, Raspberry Pi 4 ARM64, and Java 25 AOT Cache profiles.

To prepare a verified Java 25 AOT cache (`pillow.aot`) without touching your live world:

```sh
# Linux / macOS / Raspberry Pi
./scripts/pillow-aot.sh --jar pillowmc-26.3.jar --accept-eula

# Windows (PowerShell)
.\scripts\pillow-aot.ps1 -Jar pillowmc-26.3.jar -AcceptEula
```

Keep `-XX:AOTCache` and `--add-modules=jdk.incubator.vector` as separate launch choices on JDK 25.

## Configuration and commands

PillowMC creates `pillow.yml` (v2, 16 documented keys) alongside `spigot.yml` with strict Vanilla/Spigot parity defaults. Explicit `-Dpillowmc.*` JVM properties always take precedence over `pillow.yml`. See the full [Configuration Reference Wiki](https://christianwdev.github.io/PillowMC/wiki/configuration.html).

Run `/pillow` (alias `/pillowmc`) from the console or as an operator (full [Commands & Permissions Wiki](https://christianwdev.github.io/PillowMC/wiki/commands.html)):

| Command | Permission | Action |
| --- | --- | --- |
| `/pillow status` | `pillowmc.status` | Inspect live TPS, completed-tick MSPT percentiles (avg/p50/p95/p99/max), memory, GC, loaded chunks/entities, and active settings. |
| `/pillow worlds [world]` | `pillowmc.status` | Per-world loaded chunks, force-loaded chunks, players, distances, and entity breakdown. |
| `/pillow memory` | `pillowmc.status` | Heap pools, Metaspace, off-heap buffers, GC pause totals, and low-RAM mode status. |
| `/pillow doctor` | `pillowmc.status` | Automated JVM, hardware, low-RAM flag, and `pillow.yml` health check. |
| `/pillow config [list\|get\|set]` | `pillowmc.config` | Inspect or live-edit `pillow.yml` off-thread with atomic persistence (`libdeflate-path` restricted to file/JVM property). |
| `/pillow dump` | `pillowmc.dump` | Asynchronously write a secret-redacted diagnostics dump to `pillow-dumps/`. |
| `/pillow reload` | `pillowmc.reload` | Asynchronously hot-reload `pillow.yml` off-thread in FIFO order without restarting. |
| `/pillow aot` | `pillowmc.status` | Inspect Java 25 AOT Cache launch status and setup commands. |
| `/pillow compact [world]` | `pillowmc.compact` | Crash-safely defragment Anvil `.mca` region files asynchronously without blocking live chunk reads or saves. |
| `/pillow pregen <cx> <cz> <r> [world]` | `pillowmc.pregen` | Tiled async chunk pregenerator with live ETA (`status` / `cancel` preserve generated terrain and existing forced chunks). |

Grant `pillowmc.admin` to authorize all `/pillow` subcommands. [Estimate chunk count and generation time](https://christianwdev.github.io/PillowMC/#estimate).

## Benchmarks

Explore interactive charts and standalone posters on the [PillowMC homepage](https://christianwdev.github.io/PillowMC/) and full methodology in the [Benchmarks Wiki](https://christianwdev.github.io/PillowMC/wiki/benchmarks.html).

### Raspberry Pi 4 ARM64 & Wave V Verification

Measured on signed-off Wave V (`SHA-256 d622a784...`, 345 audited files, 55 Java verifiers) with exact trace/checksum parity verified against Stock Spigot 26.3 (`SHA-256 131caf7e...`):

| Workload (Host) | PillowMC Wave V | Baseline / Stock Spigot | Improvement |
| --- | ---: | ---: | ---: |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 625-chunk gen (`-Xmx1G`) | **36.37 s** (17.19 c/s) · 1,042–1,183 MiB peak | 147.86 s (4.23 c/s) · 1,340.6 MiB peak | **4.07× faster** |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 1,024-chunk RAM (`-Xmx1G` G1GC) | **487.0 MiB** @ 1,024ch · **506.2 MiB** peak (0 swap) | 623.3 MiB @ 1,024ch · 808.7 MiB peak | **−37.4% peak RSS** |
| [Raspberry Pi 4 ARM64](benchmarks/results/pi4_wave_v_arm64.json) · 1,024-chunk RAM (`-Xmx512M` SerialGC) | **397.7 MiB** @ 1,024ch · **542.4 MiB** peak (0 swap) | 574.4 MiB @ 1,024ch · 778.3 MiB peak | **−30.3% peak RSS** |
| [41-plugin / 40-player survival](benchmarks/results/capacity_full_balanced_wave_v_i5_12600k.json) (i5-12600K, 3 rounds) | **18.45 TPS** mean (18.88 peak · 39.7 ms CPU) | 10.17 TPS (M21) · 13.58 TPS (Waves A–E) | **+81.4%** vs M21 |
| [41-plugin / 32-player survival](benchmarks/results/capacity_full_balanced_32p_wave_v_i5_12600k.json) (i5-12600K, 3 rounds) | **20.00 / 20.00 / 19.92 TPS** (32.7 ms CPU) | 4,104 hoppers · 1,024 pigs · 4.9M edits | **20.00 TPS** (2/3 rounds) |
| [100-player walking swarm](benchmarks/results/capacity_swarm_100_wave_v_i5_12600k.json.gz) (i5-12600K, 3 rounds) | **20.000 / 20.000 / 19.996 TPS** (1.11 s view p50) | 71,000+ chunks delivered | **20.000 TPS** |
| [48-player tracking + queries](benchmarks/results/tracking_48_wave_v_i5_12600k.json) (i5-12600K, 4 rounds) | **385.3 µs/tick** · 1.15 KiB/tick · **4.75 ms** tick50 | 6,112 µs/tick · 20.06 MiB/tick · 14.04 ms tick50 | **15.86×** tracking · **−99.994%** alloc |
| [640 active mobs](benchmarks/results/mob_contacts_wave_v_i5_12600k.json) (i5-12600K, 4 rounds) | **2.77 ms** tick50 · **3.75 ms** p95 · 0.37 MiB/tick | 7.26 ms tick50 · 10.26 ms p95 · 3.60 MiB/tick | **2.62×** tick50 · **−89.6%** alloc |
| [Redstone wires](benchmarks/results/wires_wave_v_i5_12600k.json) (i5-12600K, 2,048 pulses, 4 rounds) | **498.7 ms** (no listeners) · **678.2 ms** (listeners) | 1,072.0 ms · 1,294.4 ms | **2.15×** / **1.91×** faster |
| [Plugin event dispatch](benchmarks/results/events_wave_v_i5_12600k.json) (i5-12600K, 4 rounds, `c97dee11`) | **11.81 ms** (2M single) · **17.29 ms** (500k multi) | 20.16 ms · 35.58 ms | **1.71×** / **2.06×** faster |

### World generation (AMD Ryzen 9 9900X)

| Server | 1 CPU · first area | 1 CPU · sustained | 24 CPUs · first area | 24 CPUs · sustained |
| --- | ---: | ---: | ---: | ---: |
| **PillowMC** | **196.0** | **236.0** | **2,072.5** | **2,289.8** |
| Paper + Chunky | 88.7 | 94.3 | 830.7 | 925.3 |
| Fabric + C2ME + Chunky | 74.0 | 77.4 | 750.0 | 812.2 |

Rates are **saved chunks per second** on Minecraft 26.3 with the same seed, save flushes included, and on-disk verification before shutdown ([raw samples](benchmarks/results/comparison_ryzen_9900x.json)).

### Gameplay, networking, hoppers and memory (AMD Ryzen 9 9900X)

| Workload | PillowMC | Stock Spigot |
| --- | ---: | ---: |
| [Hopper ticking](benchmarks/hoppers/README.md) · 100,000 active hoppers (5.7M items) | **1.47 ms/tick** | 71.16 ms/tick |
| [Player tracking](benchmarks/tracking/README.md#forty-eight-connected-clients) · 48 clients and 1,024 armor stands | 5.20 ms/tick | 9.24 ms/tick |
| [Active mobs](benchmarks/tracking/README.md#active-mobs) · 640 pigs | 2.61 ms/tick | 4.58 ms/tick |
| [Redstone](benchmarks/tracking/README.md#redstone-and-plugin-events) · 12-block wire with event listeners | 419.66 µs/pulse | 496.36 µs/pulse |
| [Plugin event dispatch](benchmarks/tracking/README.md#plugin-event-dispatch) · 8 listeners (`callEvent`) | 30.58 ns/call | 52.29 ns/call |
| [Chunk packets](benchmarks/packets/README.md) · encoding on one CPU | 137,486 packets/s | 103,074 packets/s |
| [Packet compression](benchmarks/packets/README.md#packet-compression) · pure-Java `FastDeflater` HT4 default (i5-12600K, 1 CPU) | 4,257 packets/s (11.8 B/pkt) | 1,124 packets/s (42,410 B/pkt) |
| [Process memory](benchmarks/memory/README.md#standard-process-memory-in-mib) · standard launch | 1,007.79 MiB | 1,098.38 MiB |
| [Process memory](benchmarks/memory/README.md#small-linux-servers) · two CPUs, 512 MiB heap limit | 473.30 MiB | 541.82 MiB |
| [Live Java heap](benchmarks/memory/README.md#live-java-heap-with-1024-target-chunks) · after collection | 161.10 MiB | 223.94 MiB |

## Development

The repository contains [Spigot patches](patches/spigot), [vanilla patches](patches/vanilla), [API patches](patches/api) and [PillowMC source](src/main/java). After building, run `node scripts/audit-report.mjs --check` and `node scripts/test.mjs` with Node.js 22 and JDK 25. See the [Developers & Safety Wiki](https://christianwdev.github.io/PillowMC/wiki/developers.html), [auditor guide](docs/auditor-guide.md), and [development guide](docs/development.md#run-the-regression-suite).

## License

PillowMC’s original code, patches and benchmark tools use the [MIT License](LICENSE). Minecraft and Spigot retain their respective licenses.
