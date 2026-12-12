# Repeated chunk loading and memory retention

[Five-server comparison](README.md) · [Follow-up on chunk saves and skylight](snapshots.md) · [PillowMC](../../README.md)

## Results

The new code reduced the live Java heap by **25.1 MiB** with 1,024 target chunks loaded. The optional Linux profile produced the lowest resident memory in the repeated load test. It also increased total GC pause time. All 36 load and unload cycles completed with every target accounted for.

| Configuration | Idle PSS | Loaded PSS | Cooled down PSS | Total GC pauses | Longest pause |
| --- | ---: | ---: | ---: | ---: | ---: |
| Previous build | 832 MiB | 1,213 MiB | 1,303 MiB | 185 ms | 13.4 ms |
| New build, same JVM flags | 832 MiB | 1,437 MiB | 1,445 MiB | 145 ms | 11.8 ms |
| New build, low-memory profile | 613 MiB | 1,025 MiB | 985 MiB | 288 ms | 9.2 ms |
| New build, low-memory profile plus Linux trimming | 492 MiB | 811 MiB | 651 MiB | 296 ms | 9.3 ms |

[All cycle measurements and build hashes](../results/memory_cycles_ryzen_9900x.json) include the median for each phase in each trial. PSS is proportional set size. The values above are medians across three starts, including the median of the three longest pauses.

The previous and new builds overlapped substantially with the same JVM flags. Loaded memory ranged from 1,200 to 1,485 MiB on the previous build and from 1,291 to 1,456 MiB on the new build. G1 expanded the heap earlier in some runs, and the new build's median **increased by 18.5%**. These runs provide no evidence of a default resident-memory improvement. With the optional profile the range was 986 to 1,074 MiB. Relative to the previous build, median loaded memory fell 15.5% and memory after cooldown fell 24.4%.

The Linux follow-up added native heap trimming to the low-memory profile. Across three starts, loaded PSS ranged from 808 to 824 MiB. The median fell another 20.9% compared with the low-memory profile alone. Relative to the previous build, the combined reduction was **33.1% loaded and 50.0% after cooldown**. The Linux trials ran after the initial three-way comparison, so host activity and timing could have affected the difference.

### Where the heap savings came from

| Diagnostic | Previous build | New build |
| --- | ---: | ---: |
| Loaded chunk sections | 69,312 | 69,312 |
| Palette containers | 138,625 | 138,625 |
| Palette backing objects | 138,625 | 24,060 |
| Standalone threading detectors | 138,625 | 0 |
| Live objects | 4,578,126 | 3,563,229 |
| Loaded live heap | 254.3 MiB | 229.1 MiB |
| Live heap increase since idle | 125.3 MiB | 100.2 MiB |
| Live heap after release | 150.4 MiB | 151.7 MiB |

Both [heap snapshots](../results/memory_heap_ryzen_9900x.json) showed zero retained chunk sections after release. The number of sections includes neighbors beyond the target area. A single diagnostic run per build cannot establish long-term leak behavior.

### Fresh terrain generation

All 76,832 timed target records passed the independent disk check with no additional flushes. Each row combines two passes over the same terrain in opposite orders. Rates include save time. Peak RSS is the maximum resident set recorded by Linux for each process, including startup and shutdown.

| Configuration | First area, chunks/s | Sustained, chunks/s | Overall, chunks/s | CPU ms/chunk | Peak RSS, forward / reverse |
| --- | ---: | ---: | ---: | ---: | ---: |
| Previous build | 1,184 | 1,412 | 1,347 | 12.09 | 2,725 / 3,268 MiB |
| New build, same JVM flags | 1,207 | 1,448 | 1,379 | 11.89 | 2,594 / 2,876 MiB |
| New build, low-memory profile | 1,133 | 1,469 | 1,368 | 12.03 | 2,185 / 2,904 MiB |
| New build, low-memory profile plus Linux trimming | 1,147 | 1,407 | 1,332 | 12.21 | 2,777 / 2,896 MiB |

The Linux trimming profile averaged 1.1% fewer saved chunks per second than the previous build and 3.4% fewer than the new build with unchanged flags. Peak RSS still reached 2,896 MiB during generation. The [per-area data](../results/memory_generation_ryzen_9900x.json) show meaningful variation in compiler CPU time. Two passes give limited precision for small speed differences.

## Running the memory profile

The optional [low-memory.args](low-memory.args) file targets HotSpot 25 with the default G1 collector. Copy it beside the server JAR and launch from that directory.

```sh
java @low-memory.args -jar pillow.jar --nogui
```

In PowerShell, quote the argument as `'@low-memory.args'`. The file sets an initial heap of 128 MiB and a maximum of 4 GiB. Size the maximum for your workload and leave room for native memory. The JVM can expand beyond the initial size immediately. The file also enables compact headers, lowers G1's free-space targets, and requests periodic collections during quiet intervals. Avoid combining these settings with a fixed minimum heap, a different collector, or another tuning preset.

For a Linux host using glibc, the following variant also asks HotSpot to return unused native heap pages to the operating system every five seconds. We tested this flag on Ubuntu with Temurin 25. Keep the argument file and omit the extra flag on Windows.

```sh
java @low-memory.args -XX:TrimNativeHeapInterval=5000 -jar pillow.jar --nogui
```

These settings trade more frequent collections for lower resident memory. Measure tick times with your own players and plugins before adopting them on a busy server. The standard server JAR does not enable either profile automatically.

## What changed in the server

Each 16 × 16 × 16 section has two containers, one for blocks and one for biomes. A uniform container now shares its backing data with other containers using the same strategy and value. The cache is bounded to 256 entries per strategy. Changing a value or reading a replacement palette into a copy leaves the original section intact.

The container tracks access in one field. A concurrent writer triggers the stock threading error and both threads receive the same exception. No semaphore or extra lock object is allocated for routine access.

## Workloads

All runs used one Ryzen 9 9900X with 24 logical CPUs, Temurin 25.0.5.1+2, Minecraft 26.3 and seed `114862964781274189`. There were no players or plugins. Runs were serial. The previous server includes the flight fix in `8af3826`. The new server includes the palette changes in `0865b7f`. Both ran with `-Xms512M -Xmx4G`, then the new build was also tested with the optional profile. The separate [five-server study](README.md) loads the world in stages and has a different timing protocol.

1. **Process memory.** Each trial starts from a fresh copy of the verified Vanilla fixture. Force-load 1,024 targets at once, check all coordinates, measure, remove all tickets and wait for all targets to unload. Repeat three times in the same process. Check the targets on both sides of each loaded and released measurement. After the last release measurement, wait another 20 seconds and measure again. Each phase includes three seconds to settle and nine samples at approximately 250 ms intervals. The loaded value is the median of the three loaded phase medians. Rotate the order across three trials per configuration and report medians across trials. No forced GC. GC totals include startup and shutdown, and measure logged pauses rather than concurrent work or player tick times.
2. **Live heap.** Use a separate run per build with native memory tracking and the original heap flags. Capture a HotSpot class histogram at idle, with 1,024 targets loaded, and after release. Histograms trigger full collections. The live byte count includes reachable Java objects and excludes native allocations, heap headroom and process overhead. Each build gets one diagnostic run.
3. **Fresh generation.** Start a fresh server per pass, warm up a 33 × 33 area and time four 49 × 49 areas through save acknowledgement. Repeat in reverse order. All configurations use 16 background workers, the Vector API and JDK compression. The [disk runner](../docker/run.py) records snapshots before shutdown. [Independent verification](../docker/verify_pair.py) checks each target before combining the two passes. The heap settings and area sizes differ from the main throughput comparison.

## Reproduce

Prepare the [memory fixture](README.md#reproduce-on-linux) first. Put the two server builds in `assets/before.jar` and `assets/after.jar`. Keep the fixture, test directories and results on local storage. Use the same `repo` and stock `bundle` paths as in the fixture instructions.

```bash
set -eu
python3 "$repo/benchmarks/memory/cycles.py"
python3 "$repo/benchmarks/memory/live_heap.py"
mkdir verifier
cp="verifier:$bundle/versions/*:$bundle/libraries/*"
javac -proc:none -cp "$cp" -d verifier "$repo/scripts/tools/VerifyPregen.java"
python3 "$repo/benchmarks/memory/generation.py" --classpath "$cp"
# Optional follow-up on Linux with glibc
python3 "$repo/benchmarks/memory/cycles.py" --add-linux-trim
python3 "$repo/benchmarks/memory/generation.py" --classpath "$cp" --add-linux-trim
```

The output files are `cycles.json`, `live-before/result.json`, `live-after/result.json` and `speed.json`. Keep the raw per-trial directories to re-run aggregation with `cycles.py --summarize-only` or disk validation with `generation.py --verify-only --classpath "$cp"`. Include `--add-linux-trim` on both commands to include the follow-up results.
