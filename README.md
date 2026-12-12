# PillowMC

PillowMC is a **Spigot 26.3** fork for **Java 25**. It optimizes terrain generation, lighting, chunk saves and hopper transfers while targeting compatibility with Spigot worlds and Bukkit plugins.

[Live benchmarks](https://christianwdev.github.io/PillowMC/) · [Build from source](#build-from-source) · [Pregenerate a world](#pregenerate-a-world) · [Compatibility](#compatibility) · [Benchmark guide](benchmarks/README.md)

## World generation benchmarks

![PillowMC sustained 236.0 saved chunks per second on one logical CPU and 2,289.8 on 24, compared with Calcite, Paper and C2ME.](benchmarks/art/pillowmc-world-generation.png)

We measured **saved chunks per second** on one dedicated AMD Ryzen 9 9900X server with 12 cores, 24 hardware threads, NVMe RAID 1 and Ubuntu 24.04. Each server ran Minecraft 26.3 with the same seed and no players.

<details>
<summary>First-run and sustained results, CPU settings and verification</summary>

| Server | 1 CPU · first | 1 CPU · sustained | 24 CPUs · first | 24 CPUs · sustained |
| :--- | ---: | ---: | ---: | ---: |
| **PillowMC** | 196.0 | 236.0 | 2,072.5 | 2,289.8 |
| Paper + Chunky | 88.7 | 94.3 | 830.7 | 925.3 |
| Fabric + C2ME + Chunky | 74.0 | 77.4 | 750.0 | 812.2 |
| Calcite | 223.6 | 226.9 | 2,341.1 | 2,350.6 |

**First** measures the first area after warming up at spawn. **Sustained** combines the next three areas. Rates pool two passes in opposite orders and include the save flush. We counted only target chunks verified on disk before shutdown.

- **1 CPU** — The entire server runs on one hardware thread with a 32-chunk radius.
- **24 CPUs** — All hardware threads are available with a 64-chunk radius. Java servers use 16 workers and Calcite uses 24.

PillowMC uses optional native compression. Paper and C2ME run Chunky 1.5.66. Calcite excludes the upper edge of each square, so the exact chunk counts differ. This test measures pregeneration throughput. It cannot predict tick times with players online.

</details>

[Methodology and exact builds](benchmarks/README.md) · [Per-area timings and verification](benchmarks/results/comparison_ryzen_9900x.json)

In a [separate follow-up with Calcite](benchmarks/README.md#two-server-follow-up), PillowMC sustained **245.53 vs 226.63 chunks/s** on one CPU and **2,343.03 vs 2,355.09** on 24. Calcite led in the first area at both CPU settings. The follow-up ran one server at a time.

## Hopper ticking

![PillowMC measured 1.00, 1.16 and 1.47 ms per tick with 10,000, 50,000 and 100,000 active hoppers. Calcite measured 1.67, 1.66 and 1.68 ms per tick.](benchmarks/art/pillowmc-hoppers.png)

With **100,000 synchronized hoppers** on the same Ryzen 9 9900X, PillowMC measured **1.47 ms/tick**, Calcite 26.4 measured **1.68 ms/tick** and stock Spigot 26.3 measured **71.16 ms/tick**. PillowMC and Calcite each ran five fresh worlds. Stock Spigot ran once.

All three moved 5.7 million items into barrels. The workload also includes 768 cooking blocks and 544 entities. Spigot and PillowMC completed 1,536 smelts, while Calcite completed 3,328. Calcite led in the hopper-only control and on the slowest ticks. These runs used no players or plugins.

[Hopper results, tick percentiles and verification](benchmarks/hoppers/README.md) · [Raw samples](benchmarks/results/hoppers_ryzen_9900x.json)

## Build from source

Install Git and JDK 25 on Windows. Save [Spigot BuildTools](https://www.spigotmc.org/wiki/buildtools/) as `buildtools\BuildTools.jar` in a fresh directory. From the repository root, run these commands in PowerShell.

```powershell
Push-Location .\buildtools
java -jar BuildTools.jar --rev 26.3 --compile SPIGOT
Pop-Location

.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools
```

The build leaves the stock JAR in `buildtools` and writes the patched server to `buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar`. Copy the patched JAR to a separate server directory as `pillow.jar` and start it there.

```sh
java -Xms2G -Xmx6G -jar pillow.jar --nogui
```

Adjust the heap to fit your host. See [server settings](benchmarks/README.md#server-settings) to enable the Vector API or native compression. Linux hosts can also try the [tuned 4 GiB profile](benchmarks/memory/README.md#tuned-4-gib-heap-on-linux) or the [512 MiB profile](benchmarks/memory/README.md#small-linux-servers). Back up existing worlds before trying a development build.

## Pregenerate a world

Use the server console or a player account with `pillowmc.pregen`. Coordinates and radius are in **blocks**. The example generates a square centered at the origin with a radius of 1,024 blocks.

```text
/pillow pregen 0 0 1024 world
/pillow pregen status
/pillow pregen cancel
```

Omit the world name to use the first loaded world. Only one job can run at a time. Cancelling releases the job's temporary tickets and preserves existing forced chunks. It leaves generated terrain in place.

## Player tracking, active mobs and memory

With 1,024 armor stands, each tick included a tracking pass and one nearby-entity query per connected client. The clients stayed still during timing. Each result is the median of four starts per server on six logical CPUs.

| Clients | PillowMC median | Spigot median | PillowMC P95 | Spigot P95 |
| ---: | ---: | ---: | ---: | ---: |
| 12 | 3.95 ms | 4.91 ms | 4.37 ms | 5.39 ms |
| 48 | 5.59 ms | 9.17 ms | 6.73 ms | 11.46 ms |

The query loop allocated 75% fewer bytes at 12 clients but took 7% longer. At 48 clients it took 14% less time. Separate [plugin checks](benchmarks/plugins/README.md#connected-clients) passed at both counts with seven plugins enabled. The 48-client check paced logins and prevented cramming damage. These tests do not establish a player limit.

In a separate [640-pig workload](benchmarks/tracking/README.md#active-mobs), PillowMC measured **5.06 ms per tick** against Spigot’s **6.12 ms**. The server thread allocated **24.5% fewer bytes per tick**. Every pig ran its AI each tick and the test plugin handled 64,000 air changes per run. No players were connected.

With **1,024 saved chunks targeted**, PillowMC used **161.10 MiB of live Java heap**. That’s 28.1% less than Spigot (223.94 MiB) and 31.0% less than Vanilla (233.50 MiB). PillowMC also retained less heap at idle and after release. These measurements count reachable objects after collection. The [memory charts](https://christianwdev.github.io/PillowMC/#memory) include separate whole-process tests.

On the same saved world with 24 logical CPUs, PillowMC’s median **process memory** with all targets loaded was **1,007.79 MiB** on standard settings and **543.15 MiB** on the optional [tuned 4 GiB Linux profile](benchmarks/memory/README.md#tuned-4-gib-heap-on-linux). Calcite measured 575.75 MiB, within the tuned PillowMC range of 522–704 MiB. Calcite used less memory at idle and after release. In a separate generation test, the tuned profile used 2.8% more CPU time per chunk.

With **two logical CPUs and a 512 MiB heap limit**, PillowMC used **473.30 MiB** of process memory at 1,024 targets. Vanilla used 519.91 MiB and Spigot used 541.82 MiB with the same settings. The [experimental C2 profile](benchmarks/memory/README.md#experimental-c2-profiles) measured **413.67 MiB**, close to Calcite’s 421.02 MiB on two CPUs. C2 slowed startup and early generation. Allow room above the heap limit for the runtime and operating system.

[Player workload and tradeoffs](benchmarks/tracking/README.md) · [Heap and resident memory](benchmarks/memory/README.md) · [Interactive charts](https://christianwdev.github.io/PillowMC/#tracking)

## Redstone and plugin events

A 12-block wire crossed a chunk boundary. Each run checked both power levels over 2,048 on/off cycles after 512 warmup pulses. Each number is the median of four fresh starts per server.

| Listener setup | PillowMC per pulse | Stock Spigot per pulse | Reduction in allocated bytes |
| --- | ---: | ---: | ---: |
| No physics or redstone listeners | 308.76 µs | 361.49 µs | 69.1% |
| Physics and redstone listeners | 417.21 µs | 429.12 µs | 34.0% |

With listeners enabled, both servers delivered the same 6,369,280 physics events and 147,456 redstone events per run. The measurement covers synchronous pulses and output checks. A whole game tick includes other work.

[Interactive results](https://christianwdev.github.io/PillowMC/#wires) · [Method and raw data](benchmarks/tracking/README.md#redstone-and-plugin-events)

## Chunk packet encoding

On one logical CPU, PillowMC encoded **153,911 packets/s** in a saved-world test. Stock Spigot encoded 104,444. Each result is the median of three JVM starts on the same Ryzen 9 9900X. The test covers chunk and lighting data before network compression and delivery.

In a separate compression test, the default encoder reduced Java heap allocation from **34,129 to 65 bytes per packet** with identical output and similar throughput. Optional libdeflate compressed **6,572 packets/s** against 1,921 for the default encoder and produced 0.52% more bytes. These are isolated measurements on the same 225 captured packets.

[Encoding measurements](benchmarks/packets/README.md) · [Compression and configuration](benchmarks/packets/README.md#packet-compression) · [Interactive charts](https://christianwdev.github.io/PillowMC/#packets)

## Compatibility

The [real plugin suite](benchmarks/plugins/README.md) exercises ten pinned releases. Seven plugins passed operation, restart and cross-server read checks. VoidGen matched on fresh generation, but skylight and packet hashes varied on reload. TerraformGenerator and Chunky varied between repeated stock generation runs and across builds. These differences remain visible in the comparison reports.

After building, run `node scripts/test.mjs` with Node.js 22 and JDK 25. The [regression suite](docs/development.md#run-the-regression-suite) checks chunk delivery during high-speed flight, generation, lighting, storage, mob AI, hoppers and plugin callbacks. It compares both servers on identical saved worlds and records logs and hashes for each run.

Parallel generation can change the order in which neighboring chunks receive decorations. Repeated stock Spigot runs also varied in the hybrid plugin test. Both servers matched when the test replayed the same order. The suite covers specific seeds and plugins, so test your own setup before migrating.

## Development

The repository contains [Spigot patches](patches/spigot), [vanilla patches](patches/vanilla) and [PillowMC source files](src/main/java). See the [development guide](docs/development.md) for patch export, parity tests and runtime benchmarks.

## License

PillowMC's original code, patches and benchmark tools use the [MIT License](LICENSE). Minecraft and Spigot retain their respective licenses.
