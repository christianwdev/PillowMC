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

For hybrid generation, the driver repeats stock when the first hashes differ. It then replays the recorded decoration orders on both servers. Review uncontrolled differences separately from a failure to match a fixed order.

## Other workloads

```powershell
.\scripts\run-pregen-bench.ps1 -ServerJar $pillow
.\scripts\run-runtime-bench.ps1 -ServerJar $pillow -Label pillow_live -Suite live_server
.\scripts\run-runtime-bench.ps1 -ServerJar $pillow -Label pillow_runtime -Mode runtime-parity
```

The [disk test](../scripts/run-pregen-bench.ps1) reads saved chunks before shutdown. The [runtime driver](../scripts/run-runtime-bench.ps1) exercises entity AI, collision checks, packet generation and block ticks. Use the same seed, radius, flags and separate labels when comparing builds.

For cross-server disk throughput, use the [Linux comparison protocol](../benchmarks/README.md). The [detailed harness guide](../benchmarks/docker/README.md) also covers lighting, concurrent region flushes, environment attributes, compression and scaling.
