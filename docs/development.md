# Developing PillowMC

Start with the [source build](../README.md#build-from-source). Keep an unmodified Spigot JAR and a patched JAR for comparison. Run commands from the repository root.

## Source layout

| Location | Purpose |
| --- | --- |
| [Spigot patches](../patches/spigot) | Changes to files tracked by Spigot, including the server build |
| [Vanilla manifest](../patches/vanilla/manifest.txt) and [patches](../patches/vanilla) | Files copied from the local BuildTools decompile tree, then patched |
| [PillowMC sources](../src/main/java) | New classes copied into the server during the build |
| [ChunkBench](../benchmarks/plugin) | Test plugin for world generation, plugin callbacks and runtime workloads |
| [Standalone checks](../scripts/tools) | Checks for storage, palettes, noise, lighting and concurrency |

The [pregenerator](../src/main/java/org/spigotmc/PillowCommand.java) processes a bounded set of tiles. Generation uses [spatial locks](../src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) to coordinate neighboring work. The [block state index](../src/main/java/net/minecraft/world/level/chunk/FlatBlockStateIndex.java) stores frequently used properties by state ID. The [noise kernel](../src/main/java/net/minecraft/world/level/levelgen/synth/Avx2NoiseVectorKernel.java) is optional.

## Export patches

The [export script](../scripts/export-patches.ps1) compares the generated `Spigot-Server` repository with a Git reference named `stock-base`. Record that reference on the clean BuildTools checkout **before applying any patches**. Check whether it already exists first.

```powershell
git -C .\buildtools\Spigot\Spigot-Server branch stock-base
```

Edit the generated server tree and run the following when ready to export. The script replaces the patch files, so preserve any pending patch edits first. Review the resulting diff and test a fresh application in a separate BuildTools directory.

```powershell
.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools
git diff --stat -- patches src
```

## Run the regression suite

Use Node.js 22, JDK 25 and PowerShell on Windows. Build a clean stock and patched pair first. The runner compiles the Java checks against PillowMC and builds ChunkBench from source against stock. No npm dependencies or running Minecraft client are needed. Test servers bind to loopback on temporary ports, run offline and write an EULA file in their own directory. Run the server tests only if you accept the [Minecraft EULA](https://www.minecraft.net/eula).

```powershell
node scripts/test.mjs --audit
node --test scripts/tests/harness.test.mjs
node scripts/test.mjs --list
node scripts/test.mjs
```

The audit and runner tests work on a clean checkout. For a focused run, supply group or case names. For example, `node scripts/test.mjs FlightTickets ChunkSender flight` exercises the ticket race, sender and all three client routes. Rebuild after changing any server source or patch. The runner uses the built JARs on disk.

| Group | Checks |
| --- | --- |
| `unit` | Delayed player tickets, concurrent generation, goal flags, attributes, memory expiry, density buffers, biome sampling, scalar and vector kernels, feature placement, sculk, light notifications, palettes, storage and I/O failures |
| `server` | 17 reverse-order chunk saves during Bukkit edits, sender ordering and quotas over 500 batches, light propagation across chunk borders, inventory events, hopper batching, region attributes, cancellation with work in flight, existing forced chunks and 49 saved chunks across four regions before and after shutdown |
| `flight` | A protocol 777 client teleports, crosses negative coordinates, reverses and stops. It checks each chunk arrival, unload and batch, then requires three complete view samples. Each route also invokes a late readiness callback after delivery and rejects a requeued chunk. The normal route uses 1× speed at distance 10. At 20× the slow client requests two chunks per batch at distance 8 and the fast client requests 24 at distance 32. |
| `parity` | Stock AI and hopper controls, 80 path queries, collisions, entity queries, redstone, fluids, packets, two copies of the same save reopened on different servers, and all three world-generation suites below |
| `native` | Native zlib round trips and adaptive compression of actual saved chunks. Set `PILLOW_LIBDEFLATE` to a 64-bit library path. Without it the default run reports skips and an explicit native run fails. |

Override the default builds with `PILLOW_JAR` and `SPIGOT_JAR`. Java discovery tries `PILLOW_TEST_JDK`, a local JDK in `.tools/jdk25`, then `JAVA_HOME`. The [CI workflow](../.github/workflows/regression.yml) builds both servers and a pinned libdeflate revision on pull requests and pushes to main.

Each run writes `.tools/tests/run-*/report.json` with the JAR digests, test plan, outcomes, durations and errors. Look inside a case directory for commands, server logs, parity files or `flight.jsonl`. Missing chunks during movement can reflect queued work. An in-view unload, stale delivery, duplicate, unexpected correction or incomplete view after settling fails the route. The client observes server traffic and cannot detect a rendering-only glitch. Successful cases discard temporary worlds and extracted libraries by default. Set `PILLOW_KEEP_TEST_DATA=1` to retain them.

### Adding a regression

1. Reproduce the failure with a fixed seed, event sequence or controlled queue. Check the old JAR fails and the corrected one passes. Include useful coordinates, flags or counts in the assertion.
2. Put independent Java checks in [scripts/tools](../scripts/tools), and register each case in [the test runner](../scripts/test.mjs) or a suite module. For a live test, require evidence the action occurred and a unique completion marker. For shared behavior run the same fixture against stock.
3. Update the [coverage map](../scripts/tests/coverage.json) when adding or moving a patch or Java file. The audit checks every destination, the vanilla manifest, Java verifier names and references to test cases in both directions. The map documents which tests exercise each area. It does not measure line coverage. The experimental parallel lighter has its own direct test and stays off in normal generation.
4. Run the focused cases, then the full suite before release. Keep uncontrolled decoration-order differences separate from failures in controlled replay.

## Test against stock Spigot

The PowerShell test drivers expect JDK 25 under `.tools\jdk25\<jdk-directory>\bin`. Use Maven with the stock Spigot 26.3 dependency installed by BuildTools. Build the test plugin before running the checks. Test servers use disposable worlds and write their own EULA files. Run them only if you accept the [Minecraft EULA](https://www.minecraft.net/eula).

```powershell
$stock = '.\buildtools\spigot-26.3.jar'
$pillow = '.\buildtools\Spigot\Spigot-Server\target\spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar'
mvn -f .\benchmarks\plugin\pom.xml package
.\scripts\test-worldgen-parity.ps1 -StockJar $stock -ServerJar $pillow
```

Use a new `-Label` for each run to keep reports separate. The [paired driver](../scripts/test-worldgen-parity.ps1) accepts three individual suites.

| Suite | Coverage |
| --- | --- |
| `terrain` | Block, biome and heightmap hashes across two seeds, using vector and scalar noise |
| `lighting` | Fresh chunks, packet bytes and dynamic sky and block light changes |
| `plugins` | Custom generators, hybrid population, markers, event counts and controlled decoration replay |

The fresh lighting comparison schedules each newly exposed neighbor through `FEATURES` in the same order on both servers before requesting `FULL`. A single generation worker alone can still process neighbors in different orders on stock Spigot. The test compares blocks, lighting and packet bytes in every target chunk.

For hybrid generation, the driver repeats stock when the first hashes differ. It then replays the recorded decoration orders on both servers. Review uncontrolled differences separately from a failure to match a fixed order.

## External compatibility checks

These optional Windows checks use the same JDK and ChunkBench build as the paired driver. Use empty workspaces to keep old output from satisfying a new run. The Lithium driver fetches a pinned test pack with Git. For the plugin driver, put one JAR each for VoidGen 2.4.0, TerraformGenerator 28.1.2 and Chunky **Bukkit** 1.5.66 in the plugin directory. The Paper distribution of Chunky cannot load on stock Spigot.

```powershell
$run = New-Item -ItemType Directory ".tools/tests/external-$(New-Guid)"
$games = New-Item -ItemType Directory "$run/lithium"
$plugins = New-Item -ItemType Directory "$run/plugins"
.\scripts\run-lithium-gametest.ps1 -Workspace $games.FullName -RepeatCount 3
.\scripts\run-plugin-tests.ps1 -Workspace $plugins.FullName -PluginDir .\benchmarks\third_party_plugins
```

Lithium reports all failures separately from the comparison of cases that passed every repetition on stock. Inspect the XML and both server logs, including warnings about invalid block attachments. An empty comparison fails. The plugin driver accepts `-Suite voidgen`, `terraform` or `chunky` for focused checks. For Chunky it checks the completion count and every saved target, then compares hashes for the central 9 × 9 area. A hash mismatch fails even when repeated stock runs also vary. Save the reports from each run to distinguish inconsistent reference output from confirmed regressions.

The reload and Chunky checks run `VerifyPregen --heights` against stock Spigot. It decodes the saved blocks and recomputes all four heightmaps using Vanilla block tags and stock predicates. This assumes the default Overworld build range and unmodified block tags. A match means each map describes its own terrain correctly. Exact parity between worlds is checked separately.

## Benchmark harness tests

Run these standard-library tests on Linux. They exercise workload and measurement validation without starting any servers. See the [memory protocol](../benchmarks/memory/README.md) for the live comparison.

```bash
python3 -m unittest discover -s benchmarks/docker -v
python3 -m unittest discover -s benchmarks/memory -v
```

## Other workloads

```powershell
.\scripts\run-pregen-bench.ps1 -ServerJar $pillow
.\scripts\run-runtime-bench.ps1 -ServerJar $pillow -Label pillow_live -Suite live_server
.\scripts\run-runtime-bench.ps1 -ServerJar $pillow -Label pillow_runtime -Mode runtime-parity
```

The [disk test](../scripts/run-pregen-bench.ps1) reads saved chunks before shutdown. The [runtime driver](../scripts/run-runtime-bench.ps1) exercises entity AI, collision checks, packet generation and block ticks. Use the same seed, radius, flags and separate labels when comparing builds.

For cross-server disk throughput, use the [Linux comparison protocol](../benchmarks/README.md). The [detailed harness guide](../benchmarks/docker/README.md) also covers lighting, concurrent region flushes, environment attributes, compression and scaling.
