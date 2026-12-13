# Player capacity under mixed and heavy plugin load

How many connected players can this host sustain near 20 TPS while it generates terrain and runs a busy survival world? The runner tests an increasing list of player counts on Spigot 26.3 and PillowMC. Each client connects over loopback using protocol 777. A test plugin coordinates the players and checks actual gameplay outcomes.

Use the [tracking benchmark](../tracking/README.md) for a narrower measurement of visibility and entity queries. This suite measures several systems together.

## Quick start

Use Node.js 22, JDK 25, the stock Spigot bootstrap JAR and a [built PillowMC JAR](../../README.md#build-from-source). The runner creates disposable offline servers bound to 127.0.0.1 and writes their EULA files. Run only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). Use a separate account and keep other workloads off the benchmark host.

From the repository root, start with the short functional check.

```sh
export SPIGOT_JAR=/absolute/path/to/spigot-26.3.jar
export PILLOW_JAR=/absolute/path/to/pillow.jar
node benchmarks/capacity/run.mjs --fetch --smoke --players=8
```

PowerShell accepts the same Node commands. Set `$env:SPIGOT_JAR` and `$env:PILLOW_JAR` or use the repository's default build paths. Set `PILLOW_TEST_JDK` to the JDK root to override discovery. The test plugin always compiles against stock, including for a PillowMC-only run.

`--fetch` downloads missing releases from the [plugin lock](../plugins/plugins.lock.json) into `.tools/cache`. Alternatively supply `--cache=/path/to/verified/cache` from the [plugin tests](../plugins/README.md). The runner verifies every plugin's SHA-512 before compilation. Some plugins also fetch runtime libraries on the first start. The suite copies original library JARs between trials and checks their SHA-256 hashes. It creates fresh plugin data, mappings, databases and worlds every time.

## Run a capacity sweep

```sh
node benchmarks/capacity/run.mjs --players=8,16,32,48,64
node benchmarks/capacity/run.mjs --servers=pillow --profiles=heavy --players=16,24,32
node benchmarks/capacity/report.mjs .tools/tests/run-XXXXXX/results.json
```

The first command uses the defaults. It runs 60 fresh server JVMs in sequence. Allow at least 75 minutes for warmup and measurement alone, plus startup, login and shutdown. The second command is a smaller independent sweep. Replace the example result path with the directory printed by the runner.

* `--servers=stock,pillow` and `--profiles=mixed,heavy` select one or both options. The runner reverses server order in round two of three. It never runs competing trials simultaneously.
* `--players` accepts strictly increasing multiples of four, from 4 through 256. Choose smaller increments around the first missed target. Every tested count runs even if an earlier one misses.
* `--smoke` uses one fresh JVM per combination and defaults to four players. After 100 warmup ticks it records 100 ticks to verify the workload. Smoke runs never establish capacity.
* The standard server uses a 384 MiB initial heap, 3 GiB maximum heap, compact headers, the Vector API, view and simulation distances of six, and a 256-byte packet compression threshold. The [Linux profiles](../memory/README.md) can be selected using `PILLOW_TEST_PROFILE`. Keep the same profile and CPU budget on both servers.
* Successful trials retain logs, samples and diagnostics under `.tools/tests`. Set `PILLOW_KEEP_TEST_DATA=1` to keep worlds and plugin data too. An error leaves the failed trial available for inspection.

## What players do

All trials use the same normal Overworld seed and survival mode. Logins are paced at 250 ms intervals. The loopback clients acknowledge teleports, negotiate compression, process chunk batches, answer keepalives and send movement packets in time with server ticks. Each group of four shares a station high above terrain. Once every client is connected and positioned, groups work concurrently.

* One player flies east at 0.8 blocks per tick to stream fresh terrain. The other three walk short lanes. Explorers share a frontier, so their chunk demand overlaps. Each client must receive chunks, send every scheduled input and register movement on at least 90% of measured ticks. Each explorer must receive more chunks in the measurement window. The world must generate new chunks.
* Six pigs with normal AI occupy a pen. A hopper transfers cobblestone between barrels. The probe checks each station's inventory increase and verifies that the farm animals survive.
* Every 20 ticks a player attacks a stationary husk through Bukkit's player attack API. The probe counts uncancelled damage events. A ten-block redstone line must power up and turn off on the same schedule.
* The probe drives combat, edits and plugin calls on the server thread. Movement comes from the protocol clients. This scripted mix does not model navigation choices, WAN latency, natural player combat or the full range of production plugin configurations.

## What makes the heavy profile different

Both profiles use the same seven real plugins and gameplay. The heavy profile requests **20 times as much scheduled plugin work**. Background plugin tasks and ordinary gameplay events run in both.

| Scheduled work | Mixed | Heavy |
| --- | ---: | ---: |
| Query group per player | Every 20 ticks | Every tick |
| WorldEdit fill per station | 64 blocks every 100 ticks | 64 blocks every 5 ticks |
| CoreProtect requests per station | 2 every 100 ticks | 2 every 5 ticks |

A query group checks a LuckPerms grant, renders the player's name with a registered PlaceholderAPI expansion, tests a WorldGuard region flag, checks a GriefPrevention claim owner and looks up the world through Multiverse-Core. The probe alternates actual WorldEdit fills between stone and glass and verifies the affected count and a resulting block. CoreProtect must accept a placement and removal for the player. Those counters measure queue acceptance. The [separate restart tests](../plugins/README.md) check durable audit records.

## Reading the result

Each capacity trial warms up for 300 ticks and measures the next 1,200 consecutive ticks. The probe reads the last completed tick from Spigot's timing ring each time its synchronous task runs. It also records the monotonic interval between callbacks. Wall time captures stalls between ticks. The report includes both raw measurements in nanoseconds per row, tick-time percentiles in milliseconds, ticks over 50 ms, generated chunks, per-client traffic, validated operation counts and server-thread allocated bytes. Allocation excludes other threads and native memory.

A trial meets the target only if all three conditions hold using unrounded measurements.

* Overall TPS is at least 19.8, calculated from elapsed wall time and capped at 20.
* The nearest-rank 95th percentile tick duration is at most 50 ms.
* Every rolling 100-tick interval sustains at least 19 TPS.

These are explicit acceptance criteria for this suite. Each player count must pass all three fresh starts. `sustainedThrough` is the last passing count before the first miss. A null value means even the first count missed. If `firstMiss` is null, the highest tested count is a lower bound. Do not infer an exact maximum between samples.

Disconnects, missing operations, position corrections during play, invalid tick samples, a disabled plugin, a JVM error or an incomplete sweep invalidate the run. The report reader recomputes every score and checks the trial order before displaying a result. A timeout or an invalid workload provides no capacity estimate.

Keep the host, JDK, CPU allocation and plugin versions constant. The Node clients share the machine with the server and can themselves become a bottleneck. Tick-paced inputs slow down if the server falls behind. Compare these results only within the same workload and report the load generator's hardware along with the server's.

Run the scoring tests with `node --test benchmarks/capacity/metrics.test.mjs`. No server or plugin download is needed for those tests.
