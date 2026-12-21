# Developing PillowMC

Start with the [source build](../README.md#build-from-source). Keep an unmodified Spigot JAR and a patched JAR for comparison. Run commands from the repository root.

## Source layout

| Location | Purpose |
| --- | --- |
| [Shared API sources](../common-api/src/main/java) | Pure Bukkit/Spigot API classes (Java 17+, zero NMS/CraftBukkit) shared across opt-in versions |
| [Shared server core](../common/src/main/java) | Pure-Java server helpers shared across all versions |
| [Shared Mojang NMS](../common-mojang/src/main/java) | Shared Mojang-mapped NMS utilities across unobfuscated versions |
| [Spigot patches](../versions/26.4.1/patches/spigot) | Changes to files tracked by Spigot, including the server build |
| [API patches](../versions/26.4.1/patches/api) | Surgical patches to upstream Spigot-API files |
| [Vanilla manifest](../versions/26.4.1/patches/vanilla/manifest.txt) and [patches](../versions/26.4.1/patches/vanilla) | Files copied from the local BuildTools decompile tree, then patched |
| [Version-specific sources](../versions/26.4.1/src/main/java) | New version-specific classes copied into the server during the build |
| [ChunkBench](../benchmarks/plugin) | Test plugin for world generation, plugin callbacks and runtime workloads |
| [Standalone checks](../scripts/tools) | Checks for storage, palettes, noise, lighting, developer APIs and concurrency |

The [pregenerator](../common-mojang/src/main/java/org/spigotmc/PillowCommand.java) processes a bounded set of tiles. Generation uses [spatial locks](../common-mojang/src/main/java/net/minecraft/server/level/ChunkWorldgenLock.java) to coordinate neighboring work. The [block state index](../common-mojang/src/main/java/net/minecraft/world/level/chunk/FlatBlockStateIndex.java) stores frequently used properties by state ID. The [noise kernel](../common/src/main/java/net/minecraft/world/level/levelgen/synth/Avx2NoiseVectorKernel.java) is optional. Across all 5 active versions (`26.4.1`, `26.3`, `26.2`, `26.1.2`, and `1.21.11`), [PillowMemoryGovernor.java](../common-mojang/src/main/java/net/minecraft/util/PillowMemoryGovernor.java) (unified in `common-mojang/` for `26.x`, with a JDK 21 override in `versions/1.21.11/`) applies zero-config HotSpot GC free-ratio/periodic-uncommit tuning, Netty arena caps, Linux glibc `malloc_trim(0)`, and post-spawn scratch/JAR-index eviction, while `org.bukkit.craftbukkit.bootstrap.Main` handles POSIX `execve()` in-place direct-classpath Auto-AOT on Linux/macOS (with automatic Java 21 guards on `1.21.11`).

### Terrain noise

With `--add-modules=jdk.incubator.vector`, the Perlin loop uses `FloatVector.SPECIES_PREFERRED`. The JVM selected 16 floats on our Ryzen 9 9900X with JDK 25. A continuous run of 49 samples takes three 16-lane vectors and one scalar sample. A column can span several lattice cells with different gradients, so the loop calculates the vector limit separately for each run.

Keep fixed eight-sample interpolation cells separate from variable-length runs. On a 16-lane JVM, an eight-lane operation handles remainders of 8–15 samples before the scalar tail. Preserve the order of floating-point operations and the exact first endpoint, including negative zero.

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
node --test scripts/tests/harness.test.mjs scripts/tests/site.test.mjs
node scripts/test.mjs --list
node scripts/test.mjs
```

The audit and runner tests work on a clean checkout. For a focused run, supply group or case names. For example, `node scripts/test.mjs FlightTickets ChunkSender flight` exercises the ticket race, sender and four client routes. Rebuild after changing any server source or patch. The runner uses the built JARs on disk.

| Group | Checks |
| --- | --- |
| `unit` | Delayed player tickets, concurrent generation, goal flags, attributes, memory expiry, density buffers, biome sampling, scalar and vector kernels, feature placement, sculk, wall geometry, support masks, structure round trips, light notifications, palettes, storage and I/O failures |
| `server` | 17 reverse-order chunk saves during Bukkit edits, sender ordering and quotas over 500 batches, light propagation across chunk borders, inventory events, hopper batching, region attributes, cancellation with work in flight, existing forced chunks and 49 saved chunks across four regions before and after shutdown |
| `flight` | A protocol 777 client teleports, crosses negative coordinates, reverses and stops. It checks each chunk arrival, unload and batch, then requires three complete view samples. Each route also invokes a late readiness callback after delivery and rejects a requeued chunk. The normal route uses 1× speed at distance 10. At 20× the slow client requests two chunks per batch at distance 8 and the fast client requests 24 at distance 32. |
| `parity` | Stock AI and hopper controls, 80 path queries, collisions, entity queries, redstone, fluids, packets, two copies of the same save reopened on different servers, and all three world-generation suites below |
| `native` | Native memory bounds, zlib round trips, adaptive compression of saved chunks, packet compression and a fifth flight route. Set `PILLOW_LIBDEFLATE` to a 64-bit library path. Without it the default run reports skips and an explicit native run fails. |

Run `node scripts/test.mjs Movement ActiveMobs StockActiveMobs` for collision and plugin parity. Movement compares digests across jars for 4,096 sweeps, including early exits, nested visits, exceptions, multi-box shapes and exact collision distances. It also checks 8,192 concurrent translations for coordinate aliasing. Each live server test keeps 64 pigs active and checks all 1,920 AI ticks and plugin callbacks. The [benchmark](../benchmarks/tracking/README.md#active-mobs) scales this to 640 pigs. The terrain kernel tests also check shifted sampling while growing and reusing per-worker buffers.

Flight tests keep the final client view in `view.txt`. After the JVM exits, `VerifyPregen` reads each corresponding Anvil record and checks its coordinates, full status, section coverage and block palettes. A missing record or a JVM out-of-memory error fails the run even if the client received every packet. To stress the shutdown write queue on Linux, run `PILLOW_TEST_PROFILE=small-linux taskset -c 0,1 node scripts/test.mjs FastFlight` with two available CPUs. This test uses a 512 MiB heap and checks 3,725 saved chunks at view distance 32.

Run `node scripts/test.mjs Tracking StockTracking` to compare player visibility and plugin queries. Two loopback clients check entity spawn and removal packets through hide/show and teleport cycles. The verifier also checks nested passenger range, query ordering across zero, a nested query, entity removal and a throwing predicate. [Larger runs](../benchmarks/tracking/README.md) use the same protocol client.

The compressed flight routes negotiate a 256-byte threshold and fly at 20×. The client verifies framing, inflated size and complete consumption of each zlib stream. Run `node scripts/test.mjs PacketCompression StockPacketCompression PacketFallback CompressedFlight native` to cover Java, missing-library fallback and native compression together. Light packet tests also replay all 256 combinations of early and late column activation around a single nonempty section.

Override the default builds with `PILLOW_JAR` and `SPIGOT_JAR`. Java discovery tries `PILLOW_TEST_JDK`, a local JDK in `.tools/jdk25`, then `JAVA_HOME`. The [CI workflow](../.github/workflows/regression.yml) builds both servers and a pinned libdeflate revision on pull requests and pushes to main.

Each run writes `.tools/tests/run-*/report.json` with the JAR digests, test plan, outcomes, durations and errors. Look inside a case directory for commands, server logs, parity files or `flight.jsonl`. Missing chunks during movement can reflect queued work. An in-view unload, stale delivery, duplicate, unexpected correction or incomplete view after settling fails the route. The client observes server traffic and cannot detect a rendering-only glitch. Successful cases discard temporary worlds and extracted libraries by default. Set `PILLOW_KEEP_TEST_DATA=1` to retain them.

The runtime probe waits for all 81 fixture chunks to accept scheduled ticks, using the server executor to finish pending entity loads. It runs eight circuits and six water cascades for 80 ticks. Between manual ticks it waits for lighting across the fixture and its one-chunk border. It checks that each cascade flowed before comparing block, chunk packet and light hashes. This makes the parity fixture repeatable without changing scheduling during normal play. A loaded chunk alone is insufficient for this check.

### Gameplay regression checks

Run `node scripts/test.mjs Gameplay MobAi StockMobAi Movement ActiveMobs StockActiveMobs`. The same test plugin runs on both jars. Its event trace includes callback order, block coordinates, block types, current changes and collision choices. It checks the powered and unpowered ends of a wire that crosses a chunk boundary. The plugin cancels a physics update, suppresses a power change, changes and cancels air updates, then unregisters its listeners. A second listener registers a physics callback during a redstone event. That callback removes itself after one invocation. An off-thread air write must still raise Spigot’s exception with no listeners.

The test follows Bukkit’s [listener priority and cancellation rules](https://hub.spigotmc.org/javadocs/spigot/org/bukkit/event/EventHandler.html), [redstone current override](https://hub.spigotmc.org/javadocs/spigot/org/bukkit/event/block/BlockRedstoneEvent.html) and [mutable collision exemptions](https://hub.spigotmc.org/javadocs/spigot/org/bukkit/entity/LivingEntity.html#getCollidableExemptions()). The [physics event contract](https://hub.spigotmc.org/javadocs/bukkit/org/bukkit/event/block/BlockPhysicsEvent.html) allows the server to omit some downstream notifications. We compare with the pinned stock build and avoid assuming an event for every neighboring block.

* `Gameplay` compares 512 movement cases at a negative chunk corner. Its trace includes contact order, translated shape bounds, supporting blocks, suffocation and the exact bits of each resolved movement component. It also checks tied supports, block removal, and the no-physics exemption.
* The block-effect probe queues callbacks before and after freezing and thawing. It checks duplicate effects within a step, repeated effects across steps, callbacks queued during execution, collector reuse and removal of the affected entity.
* The two live pigs exercise 128 combinations of collidability, reciprocal exemptions, team membership and collision rules. The visibility test performs 8,192 transitions with negative coordinates and overlapping cache slots. It uses a separate manager so it cannot disturb a running world.
* The AI test grows an empty selector to 96 goals, checks insertion order and reduced-frequency ticks, then removes and re-adds goals. The existing tests cover flags changed inside callbacks and competing priorities.
* The signal test retains every position passed to a probe, mutates the original input position and checks the retained values against stock. The server caches immutable coordinates only. Every request still reads current power and block state.
* `TerrainKernels` and `VectorKernels` compare Perlin and smeared Perlin volumes with individual lookups bit for bit. They cover partial runs, interpolation bounds, 257 × 257 shifted columns and one-layer input/output aliasing. The vector test reports the preferred lane count and repeats with 32-byte and 16-byte caps when narrower than the host default.

### Recorded checks

The [memory build report](../benchmarks/results/memory_regressions_ryzen_9900x.json) covers compilation and all 56 regression cases with zero skips. All five flight routes ended with zero missing and zero extra chunks. Fast flight settled at 3,725 chunks, the slow client at 329 and each other route at 473. Both tracking tests verified visibility packets and plugin query order. The second run checked the same binaries with the small Linux launch profile for server processes. It passed compilation and all eight selected checks.

The [gameplay report](../benchmarks/results/regressions_ryzen_9900x.json) includes additional follow-ups. We reran the gameplay test after adding mid-update registration and off-thread checks. We repeated the runtime test across five fresh pairs on two, 18 and 24 logical CPUs. The report includes the follow-up hashes. Source coverage is an inventory, without a guarantee that every execution path was exercised.

Separately, on Windows the pinned Lithium pack ran 41 tests three times per server. PillowMC passed all 38 cases that passed consistently on stock. In total PillowMC passed 119/123 and stock passed 118/123. Both failed all three lava push speed attempts and timed out on one llama pathfinding attempt. Stock timed out once on the villager hide test. Both logged nine invalid block attachment positions. These are compatibility observations, with no performance inference.

### Adding a regression

1. Reproduce the failure with a fixed seed, event sequence or controlled queue. Check the old JAR fails and the corrected one passes. Include useful coordinates, flags or counts in the assertion.
2. Put independent Java checks in [scripts/tools](../scripts/tools), and register each case in [the test runner](../scripts/test.mjs) or a suite module. For a live test, require evidence the action occurred and a unique completion marker. For shared behavior run the same fixture against stock.
3. Update `versions/<ver>/coverage.json` (e.g. [versions/26.4.1/coverage.json](../versions/26.4.1/coverage.json)) when adding or moving a patch or Java file. The audit checks every destination, the vanilla manifest, Java verifier names and references to test cases in both directions. The map documents which tests exercise each area. It does not measure line coverage. The experimental parallel lighter has its own direct test and stays off in normal generation.
4. Run the focused cases, then the full suite and release safety gates (`node scripts/release-validate.mjs --version=26.4.1 --profile=quick`; see [release-process.md](release-process.md)) before release. Keep uncontrolled decoration-order differences separate from failures in controlled replay.

## Test against stock Spigot

The PowerShell test drivers expect JDK 25 under `.tools\jdk25\<jdk-directory>\bin`. Use Maven with the stock Spigot dependency installed by BuildTools. Build the test plugin before running the checks. Test servers use disposable worlds and write their own EULA files. Run them only if you accept the [Minecraft EULA](https://www.minecraft.net/eula).

```powershell
$stock = '.\buildtools\spigot-26.4.1.jar'
$pillow = '.\buildtools\Spigot\Spigot-Server\target\spigot-26.4.1-R0.1-SNAPSHOT-bootstrap.jar'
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

Add `-TestAot` to run the same suites against a trained [Java 25 cache](../benchmarks/memory/aot.md). The driver trains only the candidate on seed 42, checks both terrain seeds without the Vector API and requires HotSpot to confirm linked classes on each candidate start. Stock Spigot runs without the application cache. Use a new workspace to keep the archive and results separate.

## External compatibility checks

The [pinned plugin suite](../benchmarks/plugins/README.md) downloads ten verified releases, exercises seven plugins across a restart and records paired generation tests. Use it when changing server lifecycle, registry, plugin, lighting or persistence code. Run the [packet benchmark](../benchmarks/packets/README.md) separately from profiling. The regression suite also checks light snapshots under concurrent publication, VarInt byte boundaries, section buffer ownership and vertical material thresholds.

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

Memory changes should keep the following checks green.

- `StateTransitions` compares every legal property change for registered blocks and fluids against stock Spigot. It checks canonical registry identity, cycles, invalid inputs and reverse transitions.
- `LegacyBlocks` compares numeric IDs, names and every legacy tag mapping with stock Spigot. It loads the tables both before and after bootstrap, checks concurrent first access and adds a custom mapping in the isolated verifier.
- `ChunkWrappers` tests writable and read-only chunk views on both servers. Inherited biome edits must stay separate from the wrapped chunk and from other views.
- `TickQueues` compares scheduling, duplicate suppression, callback order, pending ticks, removal and reuse with stock Spigot over 100 seeded sequences. `LightNotifications` also checks for stale references in both lighting caches after unloading.

- `ParallelGeneration` checks cached support for every direction, support type and registered block state against direct evaluation. It also races the first lookup of shape faces.
- `DensityBuffers` sweeps caches while eight threads borrow nested buffers. Expiry must drop the cache reference without mutating a checked-out buffer. `ChunkWrites`, `ParallelLight` and `Pregen` exercise the other worker caches.
- `FlatPalette` checks the dictionary cutoff on both sides, signed row indices, duplicate registry entries, growth, fills, packet reads, direct and heap writes, snapshots and independent mutations. `Gameplay` checks all six heightmap types against packed storage through repeated reloads and edits. `Reload` compares disk and wire results with Spigot.

Use [the small-host procedure](../benchmarks/memory/README.md#small-linux-servers) to measure process memory separately from live-heap diagnostics. Run the checks below on Linux. They exercise workload and measurement validation without starting any servers. See the [memory protocol](../benchmarks/memory/README.md) for the live comparison.

```bash
python3 -m unittest discover -s benchmarks/docker -v
python3 -m unittest discover -s benchmarks/memory -v
python3 -m unittest discover -s benchmarks/plugins -v
python3 -m unittest discover -s benchmarks/packets -v
```

## Other workloads

```powershell
.\scripts\run-pregen-bench.ps1 -ServerJar $pillow
.\scripts\run-runtime-bench.ps1 -ServerJar $pillow -Label pillow_live -Suite live_server
.\scripts\run-runtime-bench.ps1 -ServerJar $pillow -Label pillow_runtime -Mode runtime-parity
```

The [disk test](../scripts/run-pregen-bench.ps1) reads saved chunks before shutdown. The [runtime driver](../scripts/run-runtime-bench.ps1) exercises entity AI, collision checks, packet generation and block ticks. Use the same seed, radius, flags and separate labels when comparing builds.

For cross-server disk throughput, use the [Linux comparison protocol](../benchmarks/README.md). The [detailed harness guide](../benchmarks/docker/README.md) also covers lighting, concurrent region flushes, environment attributes, compression and scaling.
