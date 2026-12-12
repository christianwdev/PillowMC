# Memory use on Minecraft 26.3

[Measurements, binary hashes and environment](../results/memory_ryzen_9900x.json) · [Repeated loading and JVM tuning](experiments.md) · [Benchmark index](../README.md)

Three fresh starts per server on an AMD Ryzen 9 9900X, Ubuntu 24.04.2, all 24 logical CPUs. Each process opened a fresh copy of the same saved Vanilla Overworld. No players, plugins, forced garbage collection or heap pretouch. The servers ran one at a time.

### Results in MiB

The first four columns show median **proportional set size** (PSS). Linux charges private pages in full and divides shared pages among processes that map them. The last column is the median **sampled peak resident set size** (RSS), which counts shared mappings in full. Both metrics include the whole server session, including Calcite's launcher and worker.

| Server | Idle | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| Calcite | 322.73 | 419.94 | 577.64 | 316.60 | 622.93 |
| PillowMC | 837.21 | 960.64 | 1,042.39 | 1,060.19 | 1,098.79 |
| Vanilla | 918.06 | 1,037.45 | 1,052.28 | 1,058.73 | 1,061.83 |
| Spigot | 909.41 | 1,070.94 | 1,115.11 | 1,368.49 | 1,405.86 |
| Paper | 1,322.72 | 1,356.63 | 1,385.90 | 1,404.03 | 1,411.26 |

At 1,024 targets, PillowMC used 72.72 MiB less than Spigot, 343.51 MiB less than Paper and 464.75 MiB more than Calcite. The 9.89 MiB difference from Vanilla is smaller than the spread across runs. PillowMC ranged from 1,021 to 1,062 MiB and Vanilla from 996 to 1,084 MiB.

Calcite returned close to its idle footprint within the observation window. All 15 runs released every target. JVMs can retain committed pages after objects become unreachable. These short measurements cannot establish a leak or predict steady-state usage with players. Loading neighbors, startup compilation, Paper's initial world migration, caches and server-specific defaults all contribute to the totals. Dividing the difference by 1,024 would give a misleading estimate of chunk size.

### Live Java heap with 1,024 target chunks

[Six runs and build hashes](../results/mobs_heap_ryzen_9900x.json) · [Active mob measurements](../tracking/README.md#active-mobs)

We compared the build used for the active mob benchmark to stock Spigot in a separate diagnostic. Each phase used a full-GC class histogram. These values measure reachable Java objects and exclude native allocations, unused heap and other process overhead. They cannot be compared directly with the resident memory values above.

| Server | Idle | Loaded | Increase since idle | After release |
| --- | ---: | ---: | ---: | ---: |
| PillowMC | 121.82 MiB | 209.15 MiB | 87.48 MiB | 142.83 MiB |
| Stock Spigot | 111.77 MiB | 225.67 MiB | 114.01 MiB | 125.77 MiB |

PillowMC used 16.52 MiB less live heap when loaded, 10.05 MiB more at idle and 17.06 MiB more after release. Neither server retained any chunk sections after release. The difference includes caches and worker buffers. Lower allocation during tracking does not imply a smaller idle process.

PillowMC trims repeated bytes from the ends of saved light arrays. Packet and save snapshots reconstruct all 2,048 bytes, and edits materialize a writable array. Explicit all-zero arrays keep their packet data mask. Collision shapes now allocate their bounds when needed. The heap histogram counted 48,198 face slices at idle, so avoiding six doubles in each slice saves about 2.21 MiB of field storage. Each terrain worker evaluates shifted noise in batches of at most 256 columns. The two double arrays and one float array hold 5 KiB of values per worker. All three idle histograms include 23 worker buffers. At that count, the combined payload is 115 KiB. These arrays account for only part of the idle footprint.

The table uses medians across three fresh starts per server, with the increase calculated per run before taking the median. Each run used the fixture below, 24 logical CPUs, `-Xms512M -Xmx4G` and no players or plugins. Stock went first in rounds one and three. Some heap captures overlapped separate regression work on the host. No timing or RSS conclusions are drawn from those runs. The harness checks all 1,024 targets, removes their tickets, waits ten seconds and samples after another three seconds. For reproduction, use the fixture and run `python3 "$repo/benchmarks/memory/live_heap.py" --compare` from the working directory.

In a [separate cooldown check](../results/mobs_cooldown_ryzen_9900x.json), we waited 75 more seconds and took one additional histogram. PillowMC went from 143.78 to 135.84 MiB and Spigot from 124.77 to 124.72 MiB. Neither reloaded any targets. The gap narrowed but remained at 11.12 MiB. This was one run per server, with PillowMC first. Use `--cooldown` instead of `--compare` to repeat it.

### Method

- PillowMC `29c7704` (before the subsequent player delivery fix), Spigot `4666-Spigot-bed90fc-ffc5805`, Vanilla 26.3, Paper build 273 and Calcite nightly `65da8b78` from December 9, 2026. All four JVMs used Temurin 25.0.5.1+2 with `-Xms512M -Xmx4G`. The native server used its defaults.
- Seed `114862964781274189`, peaceful, view and simulation distances 10. The fixture has 4,096 verified FULL chunks with a 16-chunk border around the 32 × 32 target area. Targets are away from spawn. Each server manages its own additional chunks.
- Start at the server's ready message. Sample idle, force-load a 16 × 16 square, then expand to 32 × 32. Check every target with `execute if loaded` before and after each loaded phase. Remove all force-loads, wait ten seconds, sample the released state and check all 1,024 targets again.
- Each phase includes three seconds to settle followed by nine readings of `/proc/<pid>/smaps_rollup` at roughly 250 ms intervals. Take the median within each run and then across runs. The peak includes startup through the end of the workload, excluding shutdown. It uses simultaneous RSS samples from `statm` roughly every 100 ms plus the rollup readings. Brief spikes can be missed.
- The first round ran Calcite, PillowMC, Spigot, Vanilla and Paper in that order. Each subsequent round rotated by two positions. The JSON includes per-run phase medians, individual PSS readings in KiB and each run's sampled peak. The loaded-minus-idle value is the median of paired differences.

### Reproduce on Linux

Use a fresh working directory with Python 3, JDK 25 and an `assets/` directory containing `pillow.jar`, `spigot.jar`, `paper.jar`, `vanilla.jar`, the executable `calcite` and its `vanilla-26.3.data` cache. Supply `assets/eula.txt` only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). Set `repo` to this checkout and `bundle` to a previously started Spigot 26.3 server's extracted `bundler` directory. Keep the fixture and run directories on local storage.

```bash
set -eu
python3 "$repo/benchmarks/memory/measure.py" prepare
java -Xmx512M -cp "$bundle/versions/*:$bundle/libraries/*" \
  "$repo/scripts/tools/VerifyPregen.java" \
  fixture/world/dimensions/minecraft/overworld/region 1008 1008 1071 1071 --portable
python3 "$repo/benchmarks/memory/measure.py" measure --prefix verified \
  --engines calcite pillow spigot vanilla paper
python3 "$repo/benchmarks/memory/summarize.py" --prefix verified
```

The harness keeps each server's console, timeline and results in a separate directory. Use a fresh prefix for another comparison. The summary rejects mismatched binaries, unexpected commands, swapped samples, missing workers, incomplete sample sets, differing CPU affinity and unreleased targets.
