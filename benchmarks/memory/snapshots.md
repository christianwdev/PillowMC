# Chunk snapshots and skylight storage

[Memory comparison](README.md) · [Previous experiment](experiments.md) · [Measurements and build hashes](../results/memory_snapshots_ryzen_9900x.json)

## What changed

The server still takes a private snapshot on the main thread. For four-bit block sections, the save worker now remaps indices directly in the snapshot's 2,048-byte array. It keeps the previous source word separately so a run of equal words survives rewriting. Ordinary serialization remains repeatable. Reads of uniform block and biome palettes skip temporary lists.

A section with full sunlight in all 4,096 cells now loads as a single light value. Editing it materializes the array. A zero-filled array stays explicit because the client uses a different packet mask for an empty layer.

## Measurements

The comparison used the same Ryzen 9 9900X, Temurin 25 and Minecraft 26.3 fixture as the [previous experiment](experiments.md). Both builds used `-Xms512M -Xmx4G`. The baseline includes the uniform palette optimization in `0865b7f`. The new build adds the snapshot and skylight changes in `4f5e6d8`. In the raw cycle data, the profile named `before` uses the previous experiment's `after.jar` and the profile named `after` uses `snapshot.jar`. The build hashes identify both across all runs.

### Memory on 1,024 target chunks

| Metric | Previous build | New build |
| --- | ---: | ---: |
| Allocated while copying and packing 24,576 block sections | 51.1 MiB | 34.4 MiB |
| Live Java heap after loading | 228.7 MiB | 224.1 MiB |
| Live Java heap after release | 150.6 MiB | 149.5 MiB |
| Chunk sections retained after release | 0 | 0 |

The isolated [allocation probe](SaveAllocations.java) measured **32.7% fewer allocated bytes** for copying and packing block palettes. It excludes other save operations such as NBT tag creation, lighting, compression and disk writes. Of the 24,576 sections, 7,005 had four-bit storage. The new build allocated 48.2 MiB when forced to produce a separate output array. Handing off the private snapshot saved another 13.8 MiB, exactly one 2,064-byte array per four-bit section on this JVM.

The live heap measurements come from one separate full-GC histogram per phase and build. Both had 69,312 sections loaded including neighbors. The 4.6 MiB difference includes the effects of compact skylight and ordinary variation between starts. Neither retained any sections after unloading.

### Resident memory and GC pauses

| Configuration | Idle PSS | Loaded PSS | After cooldown | Total pauses | Longest pause |
| --- | ---: | ---: | ---: | ---: | ---: |
| Previous build | 833 MiB | 1,241 MiB | 1,250 MiB | 156 ms | 12.2 ms |
| New build | 830 MiB | 1,256 MiB | 1,281 MiB | 153 ms | 11.5 ms |
| New build with Linux trimming | 765 MiB | 958 MiB | 957 MiB | 166 ms | 11.9 ms |

Each row shows medians across three server starts, with three load and unload cycles per start and a 20-second cooldown. PSS measures the process's proportional share of resident memory. The longest pause column shows the median of the three run maxima. There were no players or plugins.

The default loaded ranges overlapped substantially at 1,124–1,462 MiB and 1,103–1,415 MiB. The new median rose 1.2%. This test showed no reliable reduction in resident memory from the code change alone.

On Ubuntu with glibc and Temurin 25, adding only `-XX:TrimNativeHeapInterval=5000` to the new build lowered median loaded PSS by **23.7%** and cooled PSS by **25.3%**. Loaded memory ranged from 936 to 1,223 MiB. Total GC pause time rose by 13 ms. The trimming trials ran separately after the paired comparison, so timing and host activity can affect the difference.

```bash
java -Xms512M -Xmx4G -XX:TrimNativeHeapInterval=5000 -jar pillow.jar --nogui
```

This optional Linux command keeps the standard G1 settings in the comparison. It does not use the [low-memory profile](experiments.md#running-the-memory-profile). Size the heap for your workload and measure with your plugins before adopting either option.

### Fresh generation

| Build and settings | Area | Timed chunks | Overall chunks/s | Sustained chunks/s | CPU ms/chunk |
| --- | ---: | ---: | ---: | ---: | ---: |
| Previous | 49 × 49 | 38,416 | 1,396 | 1,473 | 11.84 |
| New | 49 × 49 | 38,416 | 1,368 | 1,442 | 11.88 |
| New with Linux trimming | 49 × 49 | 19,208 | 1,350 | 1,438 | 11.95 |
| Previous | 97 × 97 | 75,272 | 1,833 | 2,000 | 9.18 |
| New | 97 × 97 | 75,272 | 1,844 | 2,010 | 9.25 |

All passes used 16 background workers, the Vector API, JDK compression and the same seed. Each process warmed up on 1,089 chunks and generated four fresh areas. Rates include saving. Sustained rates exclude each process's first timed area. The two default builds ran two forward/reverse pairs on smaller areas, with the starting build swapped for the second pair. The larger areas and Linux trimming each ran one pair. The verifier read the timed records from snapshots taken before shutdown.

All 246,584 timed target records passed disk verification without an extra flush. For the new build's 38,416 small-area records with default flags, a separate check also reconstructed the saved heightmaps using stock block predicates.

With the same JVM flags, the new build was 2.0% slower overall on small areas and 0.6% faster on large areas. These measurements show no consistent throughput improvement. Linux trimming was 1.3% slower on the small areas than the new default build, with only one forward/reverse pair.

### Correctness

The [save test](../../scripts/tools/VerifySaveSnapshots.java) queued 17 snapshots of a live chunk as a plugin edited it, then serialized the versions in reverse order. Both the NBT and decompressed bytes matched each reference. Other tests cover palette identity, repeated words, materializing full skylight, all 4,096 single-cell light differences and malformed array sizes.

One initial fresh-world comparison differed in blocks, heights, lighting and packets. Repeating the same stock Spigot JAR changed its hash back to the one PillowMC produced in both runs. The [paired test](../../scripts/test-worldgen-parity.ps1) now requests neighboring `FEATURES` in order before each `FULL` chunk on both servers. This keeps every target and hash check. The ordered comparison passed. Unrestricted hybrid plugin generation still varied on stock. Both servers matched when replaying each recorded order.

## Reproduce on Linux

Prepare the [verified fixture](README.md#reproduce-on-linux) and [stock verifier](experiments.md#reproduce). Use a new working directory containing the fixture and `assets/before.jar`, `assets/after.jar` and `assets/eula.txt`. Keep the earlier JAR in the before slot. Set `repo` to the checkout and `cp` to the verifier classes and extracted stock server classpath.

```bash
set -eu
mem="$repo/benchmarks/memory"
python3 "$mem/live_heap.py"
python3 "$mem/generation.py" --builds-only --classpath "$cp" --prefix pair1
python3 "$mem/cycles.py" --builds-only
python3 "$mem/generation.py" --builds-only --candidate-first --classpath "$cp" --prefix pair2

# Compile once against the new JAR. Use each build's own classes at runtime.
mkdir verifier-alloc
bundle=live-after/bundler
javac -proc:none -cp "$bundle/versions/*:$bundle/libraries/*" \
  -d verifier-alloc "$mem/SaveAllocations.java"
for trial in before-copy after-take after-copy; do
  bundle="live-${trial%-*}/bundler"
  java -Xms512M -Xmx4G -cp "verifier-alloc:$bundle/versions/*:$bundle/libraries/*" \
    net.minecraft.world.level.chunk.storage.SaveAllocations \
    fixture/world/dimensions/minecraft/overworld/region/r.32.32.mca "${trial#*-}"
done

python3 "$mem/cycles.py" --builds-only --add-linux-trim
python3 "$mem/generation.py" --builds-only --add-linux-trim --classpath "$cp" --prefix pair2
python3 "$mem/generation.py" --radius 48 --builds-only --classpath "$cp" --prefix large

# Rebuild the heightmaps of the new build's small-area snapshots using stock.
for pass in pair{1,2}-after-{forward,reverse}; do
  for center in 62500 62756 63012 63268; do
    lo=$((center - 24))
    hi=$((center + 24))
    java -Xmx768M -cp "$cp" VerifyPregen "$pass/at-completion" "$lo" "$lo" "$hi" "$hi" --heights
  done
done
```

The allocation probe opens a temporary copy of the region, rejects missing chunks and sections, and compares each packed palette and word array with the standard packer before measurement. Each JVM runs five warmup passes and nine measured passes on one thread. The reported median covers one complete pass. Thread allocation counters exclude unrelated worker threads.
