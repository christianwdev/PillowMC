# Real plugin compatibility

[Operations and restart logs (summarized)](../results/plugins_ryzen_9900x.json) · [Repeated generation](../results/plugin_generation_ryzen_9900x.json) · [Ordered control](../results/plugin_ordered_ryzen_9900x.json) · [Flight Recorder profiles](../results/plugin_profiles_ryzen_9900x.json)

We ran ten pinned plugins on Spigot 26.3 and PillowMC with Java 25 on the same Ryzen 9 9900X. The operations, frozen reload and repeated generation comparisons use the build identified by SHA-256 `23016c3f…` in the operations report. The earlier profiles and ordered control use `c37f68ef…` from the baseline. Stock was `131caf7e…` throughout. The operation, generation and reload tests exercise specific APIs and saved data without players. They do not cover every command, listener, configuration or plugin interaction.

## Connected clients

We repeated the [tracking workload](../tracking/README.md) with all seven plugins enabled and 1,024 armor stands. Both servers passed the [12-client test](../results/mobs_plugins_ryzen_9900x.json), the [48-client test](../results/mobs_plugins_48_ryzen_9900x.json) and the [operations and restart checks](../results/mobs_operations_ryzen_9900x.json). The connected checks verified spawn and removal packets, viewer counts, plugin status, player survival and 614,400 or 2,457,600 query matches.

A burst of 48 simultaneous logins filled WorldGuard’s join queue on stock. A paced trial then lost one PillowMC viewer to cramming damage when all clients shared one position in a Multiverse Survival world. For the final 48-client check, both servers admitted a client every 200 ms and disabled cramming damage in the disposable test world. The 12-client check used simultaneous joins and normal cramming rules. GriefPrevention used Survival claims and an IP limit matching the client count. This tests connected clients after login. It does not establish burst login capacity.

## Seven plugins together

We installed the same seven release JARs and the [probe](PluginProbe.java) in a fresh loopback-only server directory for each build. The probe performed the writes, waited for a clean shutdown, then verified state in a second JVM. Both builds passed all seven workloads. The reports include active plugin versions and hashes of 15 matching runtime dependencies. Both servers logged offline-mode warnings and Multiverse warnings about spawn adjustment and optional Paper events.

| Plugin | Version | Behavior checked on both builds |
| --- | --- | --- |
| [WorldEdit](https://worldedit.enginehub.org/en/7.2.20/api/concepts/edit-sessions/) | 7.4.6 | Fill, undo and redo 2,448 blocks across positive and negative chunk boundaries. Verify every cell after restart and an outside sentinel. |
| [WorldGuard](https://worldguard.enginehub.org/en/latest/developer/regions/flag-calculation/) | 7.0.21 | Test PvP denial, a higher-priority allow region and unset locations at 36 coordinates. |
| [GriefPrevention](https://docs.griefprevention.com/administrators_guide/) | 16.18.8 | Create a claim, reject an overlap and verify ownership along 35 boundary probes. |
| [Multiverse-Core](https://mvplugins.org/core/how-to/customise-world-creation/) | 5.8.2 | Create a second flat world, verify registration, seed and an emerald block after reopening. |
| [PlaceholderAPI](https://wiki.placeholderapi.com/developers/creating-a-placeholderexpansion/) | 2.12.3 | Register an expansion, resolve a placeholder, preserve an unknown placeholder and unregister the expansion on both starts. |
| [LuckPerms](https://luckperms.net/wiki/Group-Commands) | 5.5.95 | Save a group and check an explicit grant, denial and undefined permission in both JVMs. |
| [CoreProtect CE](https://docs.coreprotect.net/api/version/v10/) | 25.0 | Log gold block placement and removal through the API. After restart verify air and query exactly one matching row per action asynchronously. |

## Generation plugins in separate worlds

Two unprofiled pairs used seed `114862964781274189`. We checked the saved seed, world settings and harness hashes. Each sample contains 81 coordinate digests from a 9 × 9 square. The report compares blocks, biomes, heightmaps, light, block entities, structures, packets and a combined hash. Entity counts are diagnostic. The tests keep the exact-match failure when stock itself varies.

| Plugin | Result | Evidence |
| --- | --- | --- |
| VoidGen 2.4.0 | Fresh generation matched | All eight hashes matched within and across builds in both pairs. |
| TerraformGenerator 28.1.2 | Open | Seven hashes differed in both pairs and between repeats on stock. Structure hashes matched. |
| [Chunky Bukkit](https://github.com/pop4959/Chunky/wiki/Pregeneration) 1.5.66 | Open | All four worlds had 1,089 FULL targets and valid saved heightmaps. The central sample differed on six hashes in the first pair and five in the second. Six also differed between stock repeats. |

The stock classpath independently decoded Chunky saves with [VerifyPregen](../../scripts/tools/VerifyPregen.java). This checks whether each heightmap describes the blocks saved in its own chunk. Two different terrains can both pass.

For the TerraformGenerator control we moved the center to (512, 512) and requested FEATURES sequentially before the bulk load. This changes both location and request order. It cannot force a third-party generator to make every decision in a particular order. Six fields still differed between stock repeats and across builds. One diagnostic pair was discarded because the harness changed between starts. Its replacement used the same JAR throughout. We cannot infer the cause or rule out additional PillowMC differences.

## Reading the same save on both servers

[Two frozen reads per server and save](../results/plugin_reload_ryzen_9900x.json) · [Earlier startup control](../results/plugin_reload_control_ryzen_9900x.json)

The seven-plugin probe passed with the other server reading each copy. We also took one save per generator and writer, checked the 81 target chunks and recomputed their heightmaps with stock code. The two readers opened separate copies with identical region hashes. We repeated the experiment twice per input. The reader froze time during plugin enable, checked the world clock 20 server ticks later and waited for pending lighting across the whole region before computing digests.

* **TerraformGenerator and Chunky** matched across the readers on the frozen samples. The earlier control on build `d9de40a9` exposed a startup race. On one stock restart a small west-facing amethyst bud replaced air at (18, −38, 44) before the test froze the world. That changed three hashes. The original failure is preserved in the control report.
* **VoidGen** matched on blocks but lighting, packets and the combined hash can differ across reads. Both servers varied on copies of identical inputs. The eight empty chunks around the spawn platform had no saved sky arrays in the earlier input. We observed three neighboring sky sections per column with either zero or full brightness. Waiting for pending work alone did not remove the variation.

We reproduced both outcomes in [a controlled lighting test](../../scripts/tools/VerifyLightPackets.java). Spigot 26.3 initializes a missing sky layer according to whether its column is already enabled. For an unobstructed column, `ChunkSkyLightSources` uses `Integer.MIN_VALUE` as the lowest source. Subtracting one in `SkyLightEngine.setLightEnabled` [wraps to the largest positive integer](https://docs.oracle.com/javase/specs/jls/se25/html/jls-15.html#jls-15.18.2), skipping the fill loop. Stock and PillowMC agreed for all 256 subsets enabled before the center section was installed. We preserved stock behavior. This test establishes a mechanism for variation, without proving the scheduling history of each live run.

## Reproduce

Use JDK 25, Python 3.10+, PowerShell 7 and an isolated test account. Third-party plugins run as that account and may fetch dependencies. Use fresh directories and an existing accepted EULA file. The [lock file](plugins.lock.json) records [Modrinth](https://docs.modrinth.com/api/) project and release IDs, CDN URLs and SHA-512 hashes. The downloader verifies both new and cached files. No plugin binaries are distributed here.

```bash
python3 -m unittest discover -s benchmarks/plugins -v
python3 benchmarks/plugins/compare.py --stock "$stock" --pillow "$pillow" \
  --cache "$cache" --eula "$eula" --work "$work/probe" --fetch-all --profile
```

The probe uses six active JVM processors and a 512 MiB to 3 GiB heap. For the generator suites, compile [ChunkBench against stock](../packets/README.md). Set `PILLOW_TEST_JDK` to the JDK installation. Use the same compiled JAR in every run. Execute the following command for each new workspace, e.g. `first` and `second`. Inspect the logs even if the comparison fails. The full suite currently exits nonzero on the exact generation differences above.

```bash
mkdir "$work/first"
pwsh -NoProfile -File scripts/run-plugin-tests.ps1 -StockJar "$stock" -PillowJar "$pillow" \
  -PluginJar "$bench" -PluginDir "$work/probe/generators" -Workspace "$work/first" -HeapGB 2
```

Before launch the driver compares each installed generator JAR with the lock file. Use `-PluginLock` with a separate reviewed file for a different release. The Python reporters use the checkout's lock. After both suites finish, compare their reports. Keep the command output showing each independent save verification alongside the results.

```bash
python3 benchmarks/plugins/generation_report.py "$work/first" "$work/second"
```

For the control use `-Suite terraform -OrderedFeatures` in two additional workspaces and pass `--ordered` to the reporter. To collect CPU and allocation diagnostics, run a separate generator pair with `-Jfr`, then run `python3 benchmarks/plugins/profile_plugins.py "$work/probe" "$work/profiled"` using the same server binaries.

To test migration, run the following within one hour of the probe writes, while the CoreProtect lookup still includes the check. Use only trusted disposable outputs. The command refuses an existing destination and compares both readers for each writer. It returns a failure on any difference, including variation between repeats, after saving the completed JSON. Use the same harness for generation and reading, or supply `--reader-bench` to upgrade both readers together when working with an older capture. Omit `--frozen` to allow startup ticks.

```bash
python3 benchmarks/plugins/reload_plugins.py --stock "$stock" --pillow "$pillow" \
  --probe "$work/probe" --generators "$work/first" --bench "$bench" \
  --work "$work/reload" --frozen --repeats 2
```

### Reading profiles

The [JFR summaries](../results/plugin_profiles_ryzen_9900x.json) cover both starts of the seven-plugin probe and the three generation workloads. They include startup and shutdown whenever a sampled stack reaches the indicated packages. Generation also includes Minecraft level generation and ChunkBench. The exact regular expressions are in the JSON. Allocation weights estimate churn in MiB, including class loading. They cannot measure retained heap. The seven-plugin profiles have only 55–64 execution samples each. They are useful for locating expensive paths but too short to rank plugins. See [JDK Flight Recorder guidance](https://docs.oracle.com/en/java/javase/25/troubleshoot/troubleshoot-performance-issues-using-jfr.html).

The Chunky profile pointed to surface rules, ore placement and noise sampling. The TerraformGenerator profile included substantial time inside its own noise generator. The server benchmarks on the main page exclude these plugin stacks unless explicitly indicated.

### Rejected surface rule change

A direct profile of the vertical gradients found interpolation arithmetic in 68 of 100 sampled stacks. We tried precomputing exact thresholds over small spans and checking adjacent gradient rules together. The [regression test](../../scripts/tools/VerifySurfaceRules.java) checks 672,000 decisions, including threshold ties, out-of-range heights, two random factories and concurrent evaluation.

[All eight generation windows per build and CPU setting](../results/surface_trial_ryzen_9900x.json) use the [saved-world protocol](../README.md#measurement). Each pair ran the packet build first, then the experimental build. The reverse pass reversed both the area and build order. Single-CPU trials used CPU 3 forward and CPU 9 in reverse. Both builds used the same affinity per pass. World generation, compilation, saves and flushes remained in the measured windows.

| Logical CPUs | Sustained chunks per build | Before (chunks/s) | Trial (chunks/s) | Before / trial CPU ms per chunk |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 25,350 | 239.70 | 238.80 | 4.11 / 4.12 |
| 24 | 99,846 | 2,332.03 | 2,335.52 | 6.48 / 6.50 |

We discarded the change. The direction varied by CPU setting and both settings took slightly more CPU per chunk. The public head-to-head generation chart retains its original comparison cohort.
