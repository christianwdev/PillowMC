# Player capacity and server stress tests

How many connected players can this host sustain near 20 TPS while it generates terrain and runs a busy survival world? The runner tests an increasing list of player counts on Spigot 26.3 and PillowMC. Each client connects over loopback using protocol 777. A test plugin coordinates the players and checks actual gameplay outcomes.

Use the [tracking benchmark](../tracking/README.md) for a narrower measurement of visibility and entity queries. This suite measures several systems together.

## Shared workload with Calcite

We ran [Calcite 26.4 nightly c769615](https://github.com/ellipog/calcite/releases/tag/nightly-2026-12-13) and PillowMC 26.3 `4b2cfb9` on the same Windows desktop with an Intel Core i5-12600K. The driver uses both servers' native protocol versions. [Calcite's plugin API](https://github.com/ellipog/calcite/blob/c76961596a20f630b7c7fc1cf8b5c1f56717d3b4/README.md) differs from Bukkit, so both servers ran without plugins. This comparison covers joining, walking, streaming chunks and chat. It cannot compare Bukkit performance.

Each row shows the median of three fresh starts. We compute view and chat percentiles within each run before taking the median. Lower latency is better.

| 100 clients (i5-12600K Windows, `4b2cfb9`) | Observed TPS | Initial view p50 | Initial view p95 | Chat delivery p95 |
| --- | ---: | ---: | ---: | ---: |
| Calcite, default | 19.99 | 550 ms | 570 ms | 16.64 ms |
| Calcite, matched pacing | 19.99 | 1,102 ms | 1,119 ms | 9.19 ms |
| PillowMC | 20.00 | 1,110 ms | 1,579 ms | 4.66 ms |

PillowMC's first ten connections took a median 408 ms to receive their first batch and 1,579 ms to finish the view. The remaining 90 took 166 ms and 1,107 ms respectively. Each value is the median of the three group medians. The difference starts before the first batch arrives.

Chat p95 ranged from 4.21 to 10.87 ms for PillowMC, 15.30 to 16.99 ms for default Calcite and 5.14 to 26.01 ms for paced Calcite. Three runs give limited evidence about variability. An earlier attempt stopped when the client driver stalled for 3.6 seconds and failed the game-time coverage check. We repeated all nine starts.

The earlier [Ryzen 9 9900X Linux run](../results/capacity_swarm_100_ryzen_9900x.json.gz) used default pacing for both servers and reversed their order in round two. The machines and binaries differ. Compare rows within each table.

| 100 clients (Ryzen 9 9900X Linux, `f3682b3`) | Observed TPS | Initial view p50 | Initial view p95 | Chat delivery p95 |
| --- | ---: | ---: | ---: | ---: |
| Calcite | 20.00 | 554 ms | 563 ms | 26.70 ms |
| PillowMC | 20.00 | 1,101 ms | 1,342 ms | 41.79 ms |

On the Ryzen host the median initial view took 1,342 ms for PillowMC's first ten clients and 1,089 ms for the next 90, using the median of the three group medians. These observations cannot isolate the contributions of startup, compilation, terrain generation or packet delivery.

[Calcite's default configuration](https://github.com/ellipog/calcite/blob/c76961596a20f630b7c7fc1cf8b5c1f56717d3b4/src/server/config.calx#L129-L142) boosts a request for 25 chunks per tick to 64 and permits eight batches per tick. PillowMC honors 25 and sends one batch per tick. Initial view latency therefore includes a policy difference.

Use `--compare-pacing` to retain both defaults and add a third run with the same Calcite binary, `chunk-send-boost=1`, `chunk-send-multiplier=1`, `chunk-send-cap=64` and `chunk-send-batches=1`. The three configurations rotate through the three starting positions. This controls the outbound rate policy while leaving chunk loading and generation alone. The driver checks each initial coordinate against the spawn view. The report records the size and completion time of each initial batch and verifies the total of 473 chunks and the per-batch limit for the two unboosted configurations.

The [shared driver](swarm.mjs) adapts [Calcite's bot scenario](https://github.com/ellipog/calcite/blob/c76961596a20f630b7c7fc1cf8b5c1f56717d3b4/bench/README.md#bot-benchmark). Both engines start fresh flat worlds with the same seed, four terrain layers, peaceful difficulty, view and simulation distances of ten and a compression threshold of 256 bytes. The driver requests a new connection every 50 ms and acknowledges batches at 25 chunks per tick. On the Windows desktop, time to initiate the last connection ranged from 5.21 to 5.67 seconds. Initial view latency runs from starting a connection until the end of the batch containing the 473rd unique chunk.

Two seconds after the last view fills, all clients start 600 paced moves at 0.21585 blocks per 50 ms, spreading out at golden-angle intervals from their assigned spawns. Each sends three uniquely tagged chat messages. Every client must receive every message, stream more chunks and reach the expected final chunk as reported by the server. Each run verified 30,000 deliveries. Unsolicited position corrections invalidate a run.

The driver estimates TPS from the first client's game-time broadcasts during the walk. Their arrival times include network and client scheduling jitter. Differences of hundredths of a tick per second are below the useful precision of this test. The driver shares the desktop with each server. Chat times include dispatch, transport and client decoding. Randomized spawn offsets and implementation differences vary total chunk traffic. This is a client experience test and gives no server CPU, MSPT or maximum capacity estimate.

Use the same EULA and test-account precautions as below. Set `PILLOW_JAR` and point `--calcite` at an extracted executable with its runtime libraries. Calcite fetches vanilla data on first use. The tested Windows x64 archive had SHA-256 `a1e85fc0eb5bf738894875505dbc0c91ffc11f6f539db6cb326675ac407fbba8`. The [compressed raw observations](../results/capacity_swarm_100_i5_12600k.json.gz) include the executable hashes and per-client receipts.

```sh
node benchmarks/capacity/swarm.mjs --calcite=/path/to/calcite --players=100
node benchmarks/capacity/swarm.mjs --calcite=/path/to/calcite --players=100 --compare-pacing
node benchmarks/capacity/swarm-report.mjs benchmarks/results/capacity_swarm_100_i5_12600k.json.gz
```

## Quick start

Use Node.js 22, JDK 25, the stock Spigot bootstrap JAR and a [built PillowMC JAR](../../README.md#build-from-source). The runner creates disposable offline servers bound to 127.0.0.1 and writes their EULA files. Run only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). Use a separate account and keep other workloads off the benchmark host.

From the repository root, start with the short functional check.

```sh
export SPIGOT_JAR=/absolute/path/to/spigot-26.3.jar
export PILLOW_JAR=/absolute/path/to/pillow.jar
node benchmarks/capacity/run.mjs --fetch --smoke --players=8
```

PowerShell accepts the same Node commands. Set `$env:SPIGOT_JAR` and `$env:PILLOW_JAR` or use the repository's default build paths. Set `PILLOW_TEST_JDK` to the JDK root to override discovery. The test plugin always compiles against stock, including for a PillowMC-only run.

`--fetch` downloads missing releases from the [core plugin lock](../plugins/plugins.lock.json) into `.tools/cache`. The full stack also uses the [additional plugin lock](full.lock.json) and the `full` subdirectory of that cache. Alternatively supply `--cache=/path/to/verified/cache`. The runner verifies every plugin's SHA-512 before compilation. Some plugins fetch runtime libraries on the first start or check for updates. The suite copies original library JARs between trials and checks their SHA-256 hashes. It creates fresh plugin data, mappings, databases and worlds every time. These are third-party programs. Use a disposable test account and review the plugin licenses and network requirements before running them.

## Balanced survival workload

Use `--profiles=balanced --stack=full` to look for improvements across multiple systems. The older `stress` workload intentionally switches many redstone lines. In a 300-tick diagnostic at 16 players and 24 lines per station, 4,334 of 4,936 sampled server-thread stacks included Bukkit block changes. The new profile keeps plugin transactions independent of circuit count and spreads hopper activation across eight warmup ticks.

```sh
node benchmarks/capacity/run.mjs --fetch --profiles=balanced --stack=full --players=40 --servers=pillow --calibrate --sample
node benchmarks/capacity/run.mjs --profiles=balanced --stack=full --players=40 --servers=pillow
node benchmarks/capacity/report.mjs benchmarks/results/capacity_full_balanced_profile_m21_i5_12600k.json
node benchmarks/capacity/report.mjs benchmarks/results/capacity_full_balanced_i5_12600k.json
```

At 40 connected clients there are ten stations. Each group has one explorer, three walkers, an attack target and an additional short redstone pulse every 20 ticks. The probe holds the three station chunks per group with Bukkit plugin tickets before setup, leaving the exploration route beyond the stations unticketed. At each station it also runs the following work.

* Four pens of 32 AI pigs each. A Bukkit nearby-entity query checks each pen every tick. All 1,280 pigs must survive with AI enabled.
* Two decks of 256 loaded hoppers each, plus the original barrel-fed hopper. Each must transfer at least 80% of nominal throughput during measurement. The standard Spigot block entity tick budget stays enabled. Schema 2 reports include the 512 deck counts followed by the barrel-fed count per station. Replay checks each count and their sum. Earlier schema 1 runs checked the deck hoppers live and retained only the aggregate. When a station falls short, inspect `feeders.json` in that trial directory. Failed trials have no capacity score.
* Two independent twelve-block lines switch every tick. Their endpoints must reflect each change. `--circuits` only tunes the separate stress profile.
* WorldEdit alternates a 16 × 16 × 2 volume between stone and andesite each tick. Each station submits two CoreProtect requests. Each player runs one group of five plugin queries per tick, with full-stack activity on its own schedule.

### Baseline with 40 players and 41 plugins

PillowMC `4b2cfb9` sustained **10.15 TPS** across [three unprofiled starts](../results/capacity_full_balanced_i5_12600k.json) on a shared Windows desktop with an i5-12600K and Temurin 25.0.5.1. Across 3,600 measured ticks, mean tick duration was 90.90 ms, p95 was 122.15 ms and p99 was 140.78 ms. Main-thread allocation averaged 83.65 MiB per tick. Every tick exceeded 50 ms. This deliberately overloaded test cannot establish player capacity.

| Start | TPS | Slowest 100 ticks (TPS) | p95 (ms) | Hopper transfers | Items per second |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 9.63 | 8.36 | 132.09 | 755,202 | 6,063 |
| 2 | 10.65 | 9.98 | 108.82 | 768,719 | 6,821 |
| 3 | 10.22 | 9.09 | 118.47 | 767,313 | 6,533 |

An earlier attempt failed the 120-item minimum on a deck hopper. We added per-hopper recording, extended the same minimum to the barrel-fed hopper and repeated the complete suite. All 5,130 hoppers moved between 147 and 150 items apiece in each accepted start. Host idle CPU ranged from 66.8% to 71.8%. The fastest start also had the most idle CPU.

Each trial verified 48,000 nearby-entity scans, 24,000 circuit transitions, 6,144,000 edited blocks, 24,000 audit submissions, 600 damaging hits and 1,560 newly generated chunks. Each also completed 2,400 payment pairs, skill awards, quest checks and TAB updates, plus 600 hologram updates and 480 menu checks. The fixed tick budget can affect hopper throughput. Compare completed transfers alongside TPS.

### Where the main thread spends time

The [40-player profile](../results/capacity_full_balanced_profile_m21_i5_12600k.json) used the same server binary as the unprofiled starts, with one 300-tick measurement after 300 warmup ticks. Java Flight Recorder sampled execution every 4 ms. The [classifier](TickSamples.java) assigns each server-thread sample to one category. A listener triggered by a hopper transfer counts toward hopper work. Direct plugin calls therefore capture only part of plugin cost. The percentages exclude worker threads, waiting and native execution that JFR did not sample.

| Work | Samples | Share |
| --- | ---: | ---: |
| Hoppers | 1,629 | 36.3% |
| Redstone | 1,015 | 22.6% |
| Chunks and networking | 723 | 16.1% |
| WorldEdit and audit work | 425 | 9.5% |
| Entities | 390 | 8.7% |
| Scheduler, direct plugin calls, scans and other | 303 | 6.8% |

**Concentration warning.** Only three categories exceeded 10% of the 4,485 samples. The workload stayed fixed for this rerun. Hoppers accounted for the largest share, including any plugin listeners triggered by transfers.

The reader marks the workload as distributed when at least 1,000 samples cover four or more named categories at 10% or more each, and no category exceeds 40%. This heuristic flags concentration for review. It does not change the workload, score or TPS thresholds. Hardware, plugins and optimizations can shift these shares. The runner retains `measurement.jfr` in the trial directory. Sampling is restricted to calibration and cannot establish capacity.

We also ran a calibrated, JFR-sampled head-to-head comparison of Stock Spigot 26.3 vs. PillowMC M1–M21 `f3682b3` on the dedicated **Ryzen 9 9900X** Linux host ([raw observations](../results/capacity_full_balanced_profile_ryzen_9900x.json); calibration only, 300 measured ticks after 300 warmup ticks, 192,380 verified hopper transfers, 1,280 AI pigs, 1,536,000 WorldEdit edits):

| Metric (40 players, 41 plugins, JFR calibrated) | Stock Spigot 26.3 | PillowMC M1–M21 | Delta |
| --- | ---: | ---: | ---: |
| TPS | 7.90 | 9.25 | +17.1% |
| Tick p95 | 134.18 ms | 115.62 ms | −13.8% |
| Server-thread CPU (300 ticks) | 22.72 s | 17.65 s | −22.3% |
| Total process CPU (300 ticks) | 100.38 s | 69.40 s | −30.9% |
| Server-thread allocation (300 ticks) | 37.45 GiB | 25.76 GiB | −31.2% |
| JFR samples: Entities | 828 | 456 | −44.9% |
| JFR samples: Chunks and networking | 1,292 | 810 | −37.3% |
| JFR samples: WorldEdit and audit | 434 | 338 | −22.1% |
| JFR samples: Redstone | 819 | 757 | −7.6% |
| JFR samples: Hoppers | 1,422 | 1,409 | −0.9% |

## Full server with 41 plugins

Choose a plugin stack independently of the gameplay profile. The default `--stack=core` uses seven plugins. `--stack=full` keeps those seven and adds 34 more. The benchmark probe is excluded from both counts. The full stack includes libraries, integrations and gameplay plugins, as a server's plugin list typically does.

```sh
node benchmarks/capacity/run.mjs --fetch --stack=full --profiles=heavy --players=16 --smoke
node benchmarks/capacity/run.mjs --stack=full --servers=pillow --profiles=heavy --players=16,32,48
node benchmarks/capacity/run.mjs --stack=full --servers=pillow --profiles=stress --players=16 --circuits=24
```

| Area | Additional plugins |
| --- | --- |
| Progression and economy | AuraSkills, Quests, VaultUnlocked, DiamondEconomy, UltimateShop, PlayerKits2, ajLeaderboards |
| Menus and displays | TAB, DeluxeMenus, DecentHolograms |
| World management | Multiverse-Inventories, Multiverse-Portals, Multiverse-NetherPortals, Multiverse-SignPortals, Chunky, ChunkyBorder |
| Mechanics and protection | TrainCarts, CraftBook, PvPManager, GSit, HeadDrop, FarmProtect, AntiEndermanGrief, FastLeafDecay, OnePlayerSleep, ChestSort |
| Moderation and automation | InvSee++, InventoryRollbackPlus, ConditionalEvents, ServerVariables |
| Libraries | BKCommonLib, CommandAPI, NBTAPI, UltimateAdvancementAPI |

The full stack adds the following work to **every** gameplay profile, including warmup. Actions are staggered across players. A 16-player, 1,200-tick measurement must complete every row.

| Checked operation | Frequency | Count |
| --- | --- | ---: |
| Credit and debit one unit through Vault and DiamondEconomy, checking both balances | Per player every 20 ticks | 960 pairs |
| Award 0.25 mining XP through AuraSkills and verify the change | Per player every 20 ticks | 960 |
| Resolve the player's Quests profile and read current quests and quest points | Per player every 20 ticks | 960 |
| Update and read back the player's TAB suffix | Per player every 20 ticks | 960 |
| Change and verify a DecentHolograms station display | Per station every 20 ticks | 240 |
| Open a personalized DeluxeMenus inventory, check the name and emerald, round-trip the item through NBTAPI, then close it | Per player every 100 ticks | 192 |

The probe uses real player accounts and server-side plugin APIs. The menu stays open for ten ticks. Its title uses PlaceholderAPI. Transactions exercise a SQLite-backed provider and restore the opening balance. These checks measure live responses, without asserting that every async write is durable after a restart.

All 41 plugins must load, remain enabled and keep their original JARs. Each trial records versions, registered listener counts and pending Bukkit tasks at setup. Those are snapshots of registrations. They do not tell us how many callbacks ran. Other plugins respond to logins, movement, chunk loads, combat, inventory events and scheduled tasks according to their configuration. For example, the test does not start a Chunky pregeneration job or run a train network. Comparing the two stacks includes both the added plugins and the extra scripted work.

The runner enables CraftBook bridges, doors, gates and elevators. PvPManager handles combat logout penalties, so the duplicate GriefPrevention settings are off. Empty-server pausing is off for Chunky. The full stack disables bStats via its shared configuration. DeluxeMenus warns that its optional NBT item settings are unavailable on this version and PvPManager cannot use the optional lunge event. The fixture uses neither feature.

### Full-stack stress baseline

PillowMC `6b93351` sustained **9.79 TPS** over 3,600 measured ticks in 367.633 seconds on a shared Windows desktop with an Intel Core i5-12600K and Temurin 25.0.5.1. The median run was **10.16 TPS**. All 3,600 ticks exceeded 50 ms. Pooled tick durations averaged 99.84 ms with a 139.69 ms p95. Main-thread allocations averaged 38.70 MiB per tick.

| Start | TPS | Slowest 100 ticks (TPS) | p50 (ms) | p95 (ms) | Main thread CPU (ms/tick) | Host idle |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 10.16 | 8.48 | 91.76 | 126.90 | 90.26 | 62.3% |
| 2 | 8.90 | 5.97 | 102.05 | 157.21 | 98.68 | 46.4% |
| 3 | 10.47 | 8.26 | 87.65 | 129.55 | 86.48 | 62.9% |

Each start used 16 clients, four stations with 24 circuits each, 192 pigs and the standard heap. All three recorded 1,057 listener registrations and 99 pending tasks at setup. Each measured run completed the table above plus 115,200 circuit transitions, 134,400 core query groups, 307,200 edited blocks, 9,600 audit submissions, 600 hopper transfers, 240 hits, 240 additional redstone pulses and 1,200 new chunks. This is an overload test. It cannot predict ordinary server capacity or isolate the cost of adding plugins. The seven-plugin baseline uses a different circuit count.

Before these three runs, a [single calibration per engine](../results/capacity_full_calibration_i5_12600k.json) at 26 circuits per station yielded 9.15 TPS on stock Spigot and 8.16 TPS on PillowMC. We reduced the count to 24 for the [three-start PillowMC baseline](../results/capacity_full_stress_i5_12600k.json) to target roughly 10 TPS. The short calibration and varying host load do not support ranking the servers. To compare builds, use the same count and repeat on an isolated host.

```sh
node benchmarks/capacity/report.mjs benchmarks/results/capacity_full_stress_i5_12600k.json
node benchmarks/capacity/report.mjs benchmarks/results/capacity_full_calibration_i5_12600k.json
```

### Startup diagnostics

Full-stack logins begin 100 server ticks after the probe enables so first-run plugin initialization can finish. This precedes gameplay warmup. The core stack keeps its original login schedule. Use the following check to start full-stack logins as soon as the server reports ready.

```sh
node benchmarks/capacity/run.mjs --stack=full --early-login --profiles=heavy --players=16 --servers=pillow --smoke
```

During development, two immediate-login starts on PillowMC `6b93351` failed on the first player's `prepare_spawn` task. The stack trace showed a null `wrapped` list in the fastutil iterator at `DistanceManager.runAllUpdates` line 90. The failure was intermittent and its cause remains open. The second occurrence invalidated a 38-circuit sweep after two completed trials. Allowing plugins to initialize before login changes the test conditions. The server code is unchanged. Every startup failure still aborts the suite. Keep this setting identical when comparing runs.

## Run a capacity sweep

```sh
node benchmarks/capacity/run.mjs --players=8,16,32,48,64
node benchmarks/capacity/run.mjs --servers=pillow --profiles=heavy --players=16,24,32
node benchmarks/capacity/report.mjs .tools/tests/run-XXXXXX/results.json
```

The first command uses the defaults. It runs 60 fresh server JVMs in sequence. Allow at least 75 minutes for warmup and measurement alone, plus startup, login and shutdown. The second command is a smaller independent sweep. Replace the example result path with the directory printed by the runner.

* `--servers=stock,pillow` and `--profiles=mixed,heavy` are the defaults. The optional `stress` profile defaults to 16 players and `balanced` to 40. The runner reverses server order in round two of three. It never runs competing trials simultaneously.
* `--players` accepts strictly increasing multiples of four, from 4 through 256. Choose smaller increments around the first missed target. Every tested count runs even if an earlier one misses.
* `--smoke` uses one fresh JVM per combination and defaults to four players. After 100 warmup ticks it records 100 ticks to verify the workload. Smoke runs never establish capacity.
* The standard server uses a 384 MiB initial heap, 3 GiB maximum heap, compact headers, the Vector API, view and simulation distances of six, and a 256-byte packet compression threshold. The [Linux profiles](../memory/README.md) can be selected using `PILLOW_TEST_PROFILE`. Keep the same profile and CPU budget on both servers.
* Successful trials retain logs, samples and diagnostics under `.tools/tests`. Set `PILLOW_KEEP_TEST_DATA=1` to keep worlds and plugin data too. An error leaves the failed trial available for inspection.

## What players do

All trials use the same normal Overworld seed and survival mode. Logins are paced at 250 ms intervals. The loopback clients acknowledge teleports, negotiate compression, process chunk batches, answer keepalives and send movement packets in time with server ticks. Each group of four shares a station high above terrain. Once every client is connected and positioned, groups work concurrently.

* One player flies east at 0.8 blocks per tick to stream fresh terrain. The other three walk short lanes. Explorers share a frontier, so their chunk demand overlaps. Each client must receive chunks, send every scheduled input and register movement on at least 90% of measured ticks. Each explorer must receive more chunks in the measurement window. The world must generate new chunks.
* Each station has six pigs with normal AI in mixed and heavy runs, 48 in stress or 128 in balanced. A hopper transfers cobblestone between barrels. The probe checks each station's inventory increase and verifies that the farm animals survive.
* Every 20 ticks a player attacks a stationary husk through Bukkit's player attack API. The probe counts uncancelled damage events. A ten-block redstone line must power up and turn off on the same schedule.
* The probe drives combat, edits and plugin calls on the server thread. Movement comes from the protocol clients. This scripted mix does not model navigation choices, WAN latency, natural player combat or the full range of production plugin configurations.

## What makes the heavy profile different

For a given stack, the heavy profile requests **20 times as much scheduled core plugin work** as mixed. The extra full-stack operations above run at the same rate in both. Background plugin tasks and ordinary gameplay events run in both.

| Scheduled work | Mixed | Heavy |
| --- | ---: | ---: |
| Query group per player | Every 20 ticks | Every tick |
| WorldEdit fill per station | 64 blocks every 100 ticks | 64 blocks every 5 ticks |
| CoreProtect requests per station | 2 every 100 ticks | 2 every 5 ticks |

A query group checks a LuckPerms grant, renders the player's name with a registered PlaceholderAPI expansion, tests a WorldGuard region flag, checks a GriefPrevention claim owner and looks up the world through Multiverse-Core. The probe alternates actual WorldEdit fills between stone and glass and verifies the affected count and a resulting block. CoreProtect must accept a placement and removal for the player. Those counters measure queue acceptance. The [separate restart tests](../plugins/README.md) check durable audit records.

## Reproduce an overloaded server

Use `stress` to measure changes when a tick consistently takes longer than 50 ms. This is a deliberately dense redstone and plugin workload. It keeps the heavy profile's connected clients, exploration, combat, hoppers and selected plugin stack. Each four-player station also does the following.

* Switch independent lines of 12 redstone dust every tick. Adjacent lines start in opposite phases. The probe verifies each far end after every transition and runs one additional five-plugin query group per transition.
* Run one 64-block WorldEdit fill and submit two CoreProtect audit requests every tick.
* Keep 48 AI pigs in a fenced pen for the duration of the trial.

```sh
node benchmarks/capacity/run.mjs --servers=pillow --profiles=stress --players=16 --circuits=38 --calibrate
node benchmarks/capacity/run.mjs --servers=pillow --profiles=stress --players=16 --circuits=38
```

`--circuits` sets the number of lines **per station** from 1 to 160, with a default of 38. Eight lines fit on each deck. The highest deck stays below the build limit. To find a useful load on a different machine, run `--calibrate` for 300 warmup and 300 measured ticks in one JVM. Increase the count if TPS is too high or reduce it if TPS is too low. Then freeze the count across all servers, builds and repetitions and omit `--calibrate` for the full benchmark. Neither calibration nor smoke results establish capacity.

The server runs at its normal tick rate. No sleeps, altered tick budget or feedback loop hold it near a particular TPS. A future optimization should raise TPS for the same work. The standard capacity thresholds still apply, so an overloaded trial should show `miss`. Failed workload checks invalidate the measurement even under overload.

### PillowMC stress baseline with seven plugins

PillowMC `6b93351` sustained **9.87 TPS** across 3,600 measured ticks in 364.825 seconds. The median of three fresh starts was **9.40 TPS**. All 3,600 ticks exceeded 50 ms. The pooled mean tick duration was 98.15 ms and the pooled 95th percentile was 140.14 ms. Wall time also includes time between ticks.

| Start | TPS | Slowest 100 ticks (TPS) | p50 (ms) | p95 (ms) | Main thread CPU (ms/tick) | Host idle |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 9.17 | 7.04 | 103.38 | 150.20 | 101.48 | 19.9% |
| 2 | 11.28 | 8.77 | 80.93 | 124.25 | 84.45 | 34.4% |
| 3 | 9.40 | 7.32 | 101.13 | 139.91 | 100.40 | 23.1% |

The server and 16 loopback clients shared a Windows desktop with an Intel Core i5-12600K, 16 logical processors, Temurin 25.0.5.1 and the standard heap settings. Other CPU-intensive work was running on the host. Treat this as a reproducible workload for finding bottlenecks. Repeat on an isolated machine before attributing a performance change to a patch. This test does not estimate how many ordinary survival players the server supports.

Calibration at 56 and 36 lines per station produced 6.70 and 10.49 TPS respectively. We chose 38 before the three full runs. In each run, four stations switched 152 lines per tick, with 192 pigs and seven plugins active. Each measurement verified 182,400 line transitions, 201,600 query groups, 307,200 block edits, 9,600 audit submissions, 240 damaging hits, 240 additional redstone pulses and 600 hopper transfers. Each run also generated 1,200 new chunks.

Replay the [raw measurements and build hashes](../results/capacity_stress_i5_12600k.json) with the report reader.

```sh
node benchmarks/capacity/report.mjs benchmarks/results/capacity_stress_i5_12600k.json
```

## Reading the result

Each capacity trial warms up for 300 ticks and measures the next 1,200 consecutive ticks. The probe reads the last completed tick from Spigot's timing ring each time its synchronous task runs. It also records the monotonic interval between callbacks. Wall time captures stalls between ticks. The report includes both raw measurements in nanoseconds per row, tick-time percentiles in milliseconds, ticks over 50 ms, generated chunks, per-client traffic, validated operation counts and server-thread allocated bytes. Allocation excludes other threads and native memory.

The CPU table reports milliseconds of CPU time per tick for the main server thread and for the entire JVM, including that thread. JVM CPU time can exceed elapsed time when workers run concurrently. The client runner estimates host idle percentage from cumulative idle time across all visible logical processors between measurement log messages. This includes other activity on the machine and does not account for CPU affinity. Low idle time warrants a repeat on an isolated host before comparing builds.

A trial meets the target only if all three conditions hold using unrounded measurements.

* Overall TPS is at least 19.8, calculated from elapsed wall time and capped at 20.
* The nearest-rank 95th percentile tick duration is at most 50 ms.
* Every rolling 100-tick interval sustains at least 19 TPS.

These are explicit acceptance criteria for this suite. Each player count must pass all three fresh starts. `sustainedThrough` is the last passing count before the first miss. A null value means even the first count missed. If `firstMiss` is null, the highest tested count is a lower bound. Do not infer an exact maximum between samples.

Disconnects, missing operations, position corrections during play, invalid tick samples, a disabled plugin, a JVM error or an incomplete sweep invalidate the run. The report reader recomputes every score and checks the trial order before displaying a result. A timeout or an invalid workload provides no capacity estimate.

Keep the host, JDK, CPU allocation and plugin versions constant. The Node clients share the machine with the server and can themselves become a bottleneck. Tick-paced inputs slow down if the server falls behind. Compare these results only within the same workload and report the load generator's hardware along with the server's.

Run the scoring tests with `node --test benchmarks/capacity/metrics.test.mjs`. No server or plugin download is needed for those tests.
