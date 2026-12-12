# Linux benchmark harness

For the [PillowMC, Paper, C2ME and Calcite comparison](../README.md), run the native Linux protocol. It uses the disk targets in [run.py](run.py) and [verify_pair.py](verify_pair.py) for independent snapshot checks. The older Docker suite below uses different workloads and storage.

Reproducible Ubuntu 24.04 + Temurin JDK 25 LTS container harness for head-to-head worldgen benchmarking across:
- **Calcite 26.3** (`nightly-26.3` Linux x64 binary, built-in `pregen` with `--stage-times`)
- **PillowMC** (built-in `/pillow pregen` with saves, `ChunkBenchPlugin` in-memory worldgen and optional `Chunky-Bukkit 1.5.3`)
- **Stock Spigot 26.3** (`ChunkBenchPlugin` baseline)

## Quick Start (Windows + Docker Desktop / Linux)

1. Build PillowMC and `ChunkBenchPlugin`, and keep your Stock Spigot 26.3 jar handy.
2. Run the rotating 3-pass suite (automatically stages jars, fetches Calcite `nightly-26.3` Linux x64 and Chunky `1.5.3` into the gitignored `assets/` directory, builds `pillowmc-bench:26.3`, and runs with `--tmpfs /work`):
   ```powershell
   .\benchmarks\docker\run_suite.ps1 `
     -PillowJar "path\to\spigot-pillow.jar" `
     -StockJar "path\to\spigot-26.3.jar"
   ```

## Disk-saving comparison on a 6 GiB WSL2 VM

After staging the jars and building the image, run these commands separately. Use a fresh container per pass and alternate the order. To compare two PillowMC builds with the same image, add `--mount "type=bind,source=$jar,target=/opt/servers/spigot-pillow.jar,readonly"` before the image name, where `$jar` is an absolute path.

```powershell
$limits = @('run', '--rm', '--cpuset-cpus=0-15', '--memory=5g', '--memory-swap=5g', '--tmpfs', '/work:rw,size=1g')
docker @limits pillowmc-bench:26.3 --target calcite --threads 16 --radius-chunks 64 --warmup-chunks 32
docker @limits pillowmc-bench:26.3 --target pillow-pregen --threads 0 --radius-chunks 64 --warmup-chunks 32 --heap-gb 3
```

These settings use 16 logical CPUs. For both built-in pregenerators the harness flushes the warmup before timing. The timed command includes `save-all flush` through its acknowledgement. The runner then checks every target for a readable zlib record, FULL status and matching coordinates before issuing another command or stopping. If a target is missing or has not reached FULL, the runner retries the flush up to three times on the original timer. It rejects malformed records and any area still incomplete after those retries. At radius 64, Calcite reports 16,384 chunks and PillowMC reports 16,641 because their edge conventions differ. Compare chunks per second and process CPU per chunk. A tmpfs run includes serialization and filesystem writes in memory. It does not measure persistent storage latency.

### Pin the entire server to one logical CPU

Setting `--threads 1` alone still allows compiler, GC and I/O threads to use other cores. For a shared one-CPU budget, run these commands from the repository root with the image above. The mounts select the local runner and server build.

```powershell
$runner = (Resolve-Path benchmarks/docker/run.py).Path
$jar = (Resolve-Path benchmarks/pillow-core.jar).Path
$limits = @('run', '--rm', '--cpuset-cpus=0', '--memory=5g', '--memory-swap=5g', '--tmpfs', '/work:rw,size=1g',
            '--mount', "type=bind,source=$runner,target=/opt/bench/run.py,readonly")
$workload = @('--threads', '1', '--radius-chunks', '32', '--warmup-chunks', '16')
docker @limits pillowmc-bench:26.3 --target calcite @workload
docker @limits --mount "type=bind,source=$jar,target=/opt/servers/spigot-pillow.jar,readonly" pillowmc-bench:26.3 --target pillow-pregen @workload --heap-gb 3
```

At radius 32, the expected counts are 4,096 chunks for Calcite and 4,225 for PillowMC. Check that `parallelism` is close to 1.0. For PillowMC pregen, `compiler_cpu_s` estimates the share of `bench_cpu_s` spent on HotSpot C1 and C2 compilation. It counts only compiler threads present at both boundaries and returns `null` if none can be matched. Keep compilation in the total when comparing engines.

### Native Linux pregen without Docker

Use Python 3.10+, Java 25 on `PATH`, and an unpacked Calcite distribution. Run from the repository root. Choose an available logical CPU, use the same storage for each engine, and give every run a new directory. The runner rejects an existing `--pregen-dir` and leaves the world available for inspection.

```bash
cpu=10
root=$(mktemp -d "$PWD/pregen.XXXXXXXX")
workload=(--threads 1 --warmup-chunks 32 --radius-chunks 32 --heap-gb 3)
taskset -c "$cpu" python3 benchmarks/docker/run.py "${workload[@]}" \
  --target calcite --calcite-dir benchmarks/calcite --pregen-dir "$root/calcite" --snapshot
taskset -c "$cpu" python3 benchmarks/docker/run.py "${workload[@]}" \
  --target pillow-pregen --pillow-jar benchmarks/pillow-flush.jar --pregen-dir "$root/pillow" --snapshot
bundle="$root/pillow/bundler"
java -Xmx512M -cp "$bundle/versions/*:$bundle/libraries/*" scripts/tools/VerifyPregen.java \
  "$root/pillow/at-completion" 62468 62468 62532 62532
```

The native example uses the repository's filesystem. Keep results separate from Docker tmpfs measurements. The optional `--snapshot` copies the measured overworld region files to `at-completion` after the save acknowledgement and before verification. The files are copied sequentially, so an outstanding write can still land during the copy. This checks file visibility without testing power-loss durability.

The verifier above reads that copy and expects all 4,225 PillowMC targets at radius 32 to be FULL with valid coordinates and section palettes. Reading the live world after exit can conceal an early completion message. The bounds are inclusive chunk coordinates for the default measured center at block (1,000,000, 1,000,000). Calcite uses a different upper edge and its own encoding.

### First area and sustained generation

The runner sets `sync-chunk-writes=false` for both servers. Earlier Calcite runs left this setting at its default of true. On the dedicated host the default yielded 467 sustained chunks/s versus 2,349 with synchronous writes disabled. Compare runs with matching settings. Both modes still time through the explicit save acknowledgement.

The default `--windows 1` keeps the original single-area workload. For `calcite`, `pillow-pregen`, `paper-pregen` and `c2me-pregen`, `--windows 4` measures four fresh areas in one process after a single warmup. The first area starts at block (1,000,000, 1,000,000). At radius 32, both coordinates increase by 4,096 blocks per area. The spacing grows for larger radii so areas never share region files. Each timer includes the final successful flush and any retries. Successful verification happens between areas, so the JVM can do background work during those gaps.

To separate terrain differences from JVM warmup, repeat with `--reverse-windows` in a fresh world. This swaps which areas are measured first and last. The following native Linux example also reverses the engine order. Use the `cpu`, `root` and `workload` variables from the example above.

```bash
for order in forward reverse; do
  options=(--windows 4 --snapshot)
  engines=(calcite pillow-pregen)
  if [[ $order == reverse ]]; then
    options+=(--reverse-windows)
    engines=(pillow-pregen calcite)
  fi
  for engine in "${engines[@]}"; do
    build=(--calcite-dir benchmarks/calcite)
    if [[ $engine == pillow-pregen ]]; then build=(--pillow-jar benchmarks/pillow-flush.jar); fi
    taskset -c "$cpu" python3 benchmarks/docker/run.py "${workload[@]}" "${options[@]}" \
      --target "$engine" "${build[@]}" --pregen-dir "$root/$order-$engine" || exit 1
  done
done
```

The top-level throughput, elapsed time, measured CPU and compiler fields in `BENCH_JSON` describe the **first area**. With multiple areas, `windows` lists every result in execution order with its center. `sustained` combines the second and subsequent areas by dividing total chunks by total timed seconds. It excludes the first area by definition and does not assume that JIT compilation has stopped. `compiler_cpu_pct` estimates the compiler share of measured CPU and is null if compiler samples are missing. Peak RSS, total process CPU and Calcite's stage report cover the process as a whole.

For the Docker suite, `-PinnedWindows 4 -Passes 2` enables this tracking on the two pinned pregen targets, reversing the areas on even passes. The suite retains its radius-16 pinned warmup. The native example uses radius 32. Allow space for all generated regions. Run the Linux harness checks with `python3 -B -m unittest discover -s benchmarks/docker`.

### Reproduce the region and lighting benchmarks

Use a fresh output directory for each run. The Ryzen 9 9900X tests left all 24 logical CPUs available. On this host, 16 background workers left more CPU time for lighting, the main thread and I/O. This setting is specific to the machine and workload. The server's automatic background worker count is unchanged.

The following commands use the optional native library described below. The benchmark starts a new server for each pass. It generates a radius-32 warmup and four radius-64 areas. Each timed interval ends after the explicit save and flush. The runner verifies the files before starting the next area or stopping the server.

```bash
root=$(mktemp -d "$PWD/regions.XXXXXXXX")
lib=/lib/x86_64-linux-gnu/libdeflate.so.0
workload=(--warmup-chunks 32 --radius-chunks 64 --windows 4 --heap-gb 6 --snapshot)
for engine in calcite pillow-regions pillow-parallel; do
  for order in forward reverse; do
    flags=()
    if [[ $order == reverse ]]; then flags+=(--reverse-windows); fi
    flags+=(--pregen-dir "$root/$engine-$order")
    if [[ $engine == calcite ]]; then
      python3 benchmarks/docker/run.py "${workload[@]}" "${flags[@]}" \
        --target calcite --calcite-dir benchmarks/calcite --threads 24 || exit 1
    else
      JDK_JAVA_OPTIONS="--enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=$lib" \
        python3 benchmarks/docker/run.py "${workload[@]}" "${flags[@]}" \
        --target pillow-pregen --pillow-jar "benchmarks/$engine.jar" --threads 16 || exit 1
    fi
  done
done

bundle="$root/pillow-regions-forward/bundler"
cp="$bundle/versions/*:$bundle/libraries/*:$root/tests"
mkdir -p "$root/tests"
javac -proc:none -cp "$cp" -d "$root/tests" scripts/tools/Verify{LightNotifications,RegionFlush}.java
java -Xmx1G -cp "$cp" net.minecraft.world.level.lighting.VerifyLightNotifications
java -Xmx1G -XX:ActiveProcessorCount=16 -cp "$cp" VerifyRegionFlush
java -Xmx1G -XX:ActiveProcessorCount=1 -cp "$cp" VerifyRegionFlush
```

For the automatic-worker comparison, repeat both `pillow-regions` passes in fresh directories with `--threads 0`. For the second seed, add `--seed=-4242424242424242` to `workload` and use fresh directories again. Run PillowMC forward, Calcite forward, Calcite reverse and PillowMC reverse with the original 16 and 24 workers.

For the first-area and sustained rates, divide total chunks by total elapsed seconds within each group. The first group contains one area per pass and the sustained group contains the other six. Keep JVM compilation time in both. The [results](../results/regions_ryzen_9900x.json) include each window, the two-pass totals and the earlier automatic-worker reference.

#### Check environment attributes during population

The [test plugin](../../scripts/tools/VerifyRegionAttributes.java) compares the region's attribute reader with freshly built static layers at positions crossing chunk and section boundaries. It generates chunks in two distant locations. Use a disposable world with no existing data at those coordinates. This check is separate from all timings.

After the runs above, start the test with the same `root` and `cp` shell variables. Wait for the plugin to report the number of verified queries, then enter `stop`. To repeat on stock Spigot, use another empty directory and the stock jar.

```bash
probe=$(mktemp -d "$root/attribute-check.XXXXXXXX")
mkdir -p "$probe/classes" "$probe/plugins"
javac -proc:none -cp "$cp" -d "$probe/classes" scripts/tools/VerifyRegionAttributes.java
cat > "$probe/classes/plugin.yml" <<'YML'
name: VerifyRegionAttributes
version: 1.0.0
main: dev.pillowmc.verify.VerifyRegionAttributes
api-version: '26.1'
YML
jar --create --file "$probe/plugins/attributes.jar" -C "$probe/classes" .
cp "$root/pillow-regions-forward"/{eula.txt,server.properties,spigot.yml,bukkit.yml} "$probe/"
server="$PWD/benchmarks/pillow-regions.jar"
(cd "$probe" && java -Xmx2G -Dpillowmc.verifyRegionAttributes=true -jar "$server" --nogui)
```

### Multicore scaling

The [Ryzen 9 9900X runs](../results/scaling_ryzen_9900x.json) used an idle benchmark slot for each process, first allowing one hardware thread per physical core, then adding SMT siblings. Check the host topology with `lscpu -e=CPU,CORE,CACHE`. The CPU sets here apply to this particular machine. PillowMC uses automatic background worker sizing with `--threads 0`, which generally reserves one processor. The affinity limit applies to the entire process including compilation, lighting and I/O.

Run from the repository root with the native library setup described below. The short sweep uses one spawn warmup and two measured areas. Treat it as a scaling diagnostic. The reported throughput for the larger workload uses two radius-64 passes in opposite orders, with `--heap-gb 6 --windows 4` and all 24 logical CPUs available.

```bash
root=$(mktemp -d "$PWD/scaling.XXXXXXXX")
lib=/lib/x86_64-linux-gnu/libdeflate.so.0
workload=(--warmup-chunks 32 --radius-chunks 32 --windows 2 --heap-gb 3 --snapshot)
for pair in 1:3 2:2-3 4:0-3 8:0-7 12:0-11 16:0-15 24:0-23; do
  n=${pair%:*}
  cpus=${pair#*:}
  JDK_JAVA_OPTIONS="--enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=$lib" \
    taskset -c "$cpus" python3 benchmarks/docker/run.py "${workload[@]}" \
    --target pillow-pregen --threads 0 --pillow-jar benchmarks/pillow-parallel.jar \
    --pregen-dir "$root/pillow-$n" || exit 1
  taskset -c "$cpus" python3 benchmarks/docker/run.py "${workload[@]}" \
    --target calcite --threads "$n" --calcite-dir benchmarks/calcite \
    --pregen-dir "$root/calcite-$n" || exit 1
done

bundle="$root/pillow-24/bundler"
cp="$bundle/versions/*:$bundle/libraries/*:$root/tests"
javac -proc:none -cp "$cp" -d "$root/tests" scripts/tools/Verify{ParallelGeneration,SculkSpread}.java
java -Xmx1G -cp "$cp" VerifyParallelGeneration
java -Xmx1G -cp "$cp" net.minecraft.world.level.block.VerifySculkSpread
```

### Optional libdeflate chunk saves

The default is the JDK zlib writer. For a 64-bit Java 25 server with a trusted system installation of libdeflate, pass both options in the example below. Supply the absolute path for your host. Native access applies to all unnamed modules in this JVM, including plugins. Only enable it when you trust the code running on the server.

```bash
lib=/lib/x86_64-linux-gnu/libdeflate.so.0
java --enable-native-access=ALL-UNNAMED "-Dpillowmc.libdeflate=$lib" \
  -jar benchmarks/pillow-compact.jar --nogui
```

This affects parallel Anvil saves using zlib. Each writer thread reuses a compressor and two 128 KiB work buffers. Records larger than the input or output buffer use the JDK writer. Missing native access, a missing library or incompatible symbols also leave the JDK writer available. To check that the requested library loaded, look for `Loaded libdeflate for Anvil chunk saves` in the server log.

The native writer defaults to level 6. It is the recommended option for both region files and backups. An explicit `-Dpillowmc.deflateLevel=0` through `9` fixes the level and overrides adaptive mode. Level 1 can substantially increase disk use.

The experimental `-Dpillowmc.adaptiveDeflate=true` mode first tries level 4, counts the five Anvil header bytes and retries at level 6 only when the spill into another 4 KiB sector is at most 1/16 of the record. It keeps the shorter stream. Each adaptive writer uses a second compressor and another 128 KiB output buffer. This mode can increase backup size even when it reduces disk allocation.

For the native Linux pregen example, set the options only for the PillowMC command. Use a fresh directory for each pass and repeat with `--reverse-windows`. Record the library version, mode and target Anvil sectors alongside throughput. Compare complete region files separately after shutdown. Sector padding, unused space and compression of backups all affect storage differently.

```bash
JDK_JAVA_OPTIONS="--enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=$lib -Dpillowmc.adaptiveDeflate=true" \
  taskset -c "$cpu" python3 benchmarks/docker/run.py "${workload[@]}" \
    --windows 4 --snapshot --target pillow-pregen --pillow-jar benchmarks/pillow-compact.jar \
    --pregen-dir "$root/native-forward"
grep 'Loaded libdeflate for Anvil chunk saves' "$root/native-forward/logs/latest.log"

bundle="$root/native-forward/bundler"
cp="$bundle/versions/*:$bundle/libraries/*:$root/tests"
javac -proc:none -cp "$cp" -d "$root/tests" scripts/tools/Verify{ChunkWrites,AdaptiveDeflate}.java
java --enable-native-access=ALL-UNNAMED "-Dpillowmc.libdeflate=$lib" \
  -Dpillowmc.adaptiveDeflate=true -cp "$cp" net.minecraft.world.level.chunk.storage.VerifyChunkWrites native
```

To isolate compression from generation order, use the earlier JDK snapshots as input. This checks every boundary through 128 KiB, decompresses each target, compares the chosen stream with independent fixed-level compressors and verifies the NBT bytes after inflation. The fallback count uses the original JDK allocation.

```bash
for order in forward reverse; do
  for center in 62500 62756 63012 63268; do
    lo=$((center-32))
    hi=$((center+32))
    java --enable-native-access=ALL-UNNAMED "-Dpillowmc.libdeflate=$lib" \
      -cp "$cp" net.minecraft.world.level.chunk.storage.VerifyAdaptiveDeflate \
      "$root/$order-pillow-pregen/at-completion" "$lo" "$lo" "$hi" "$hi" || exit 1
  done
done
```

For the [compact build measurements](../results/compact_ryzen_9900x.json), each run also produced three size totals after shutdown. This example prints region file lengths, allocated storage and a compressed archive size in bytes. Run it in each fresh world and add the two passes per configuration. These totals include spawn and neighboring chunks. They exclude entities, points of interest and other dimensions.

```bash
(
  set -eo pipefail
  cd "$root/native-forward/world/dimensions/minecraft/overworld/region"
  export LC_ALL=C
  stat -c '%s %b' -- *.mca | awk '{lengths += $1; allocated += $2 * 512} END {print lengths, allocated}'
  tar --sort=name -cf - -- *.mca | zstd -q --single-thread -3 -c | wc -c
)
```

## Benchmarking Notes & Accuracy Best Practices

- **Always use `--tmpfs /work` (enabled by default in `run_suite.ps1`):** Writing `.mca` region files to Docker's `overlay2` layer (especially inside Docker Desktop's WSL2 VHDX) stalls multi-threaded pregen and causes up to 2× variance. With `--tmpfs /work`, run-to-run jitter drops to `±0.3%–2.3%`.
- **WSL2 Hyper-V VM tax:** On Windows hosts using Docker Desktop (WSL2), Hyper-V adds ~8–30% overhead compared to bare-metal (hitting large-heap JVM runs harder than native binaries). For true bare-metal Linux comparisons, run the exact same `Dockerfile` and `run.py` on native Linux.
- **Process-tree CPU accounting:** `run.py` sums `/proc/<pid>/stat` across the entire process tree (handling Calcite's supervisor → server child architecture) over the measured window only, excluding server boot and warm-up.
