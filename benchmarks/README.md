# World generation benchmarks

[Results for the Ryzen 9 9900X](results/comparison_ryzen_9900x.json) · [Memory use](memory/README.md) · [Player tracking](tracking/README.md) · [Chunk packets](packets/README.md) · [Real plugins](plugins/README.md) · [Hopper ticking](hoppers/README.md) · [PillowMC overview](../README.md) · [Other benchmark suites](docker/README.md)

This comparison measures how quickly a server generates and saves a fresh square of Overworld terrain. It includes generation, lighting and the explicit save. For tick latency with connected clients and either seven or 41 plugins, see the [player capacity and stress tests](capacity/README.md).

## Test environment

All measurements used one dedicated AMD Ryzen 9 9900X machine with 12 cores, 24 logical CPUs and two 2 TB Samsung 990 EVO NVMe drives in RAID 1. The host ran Ubuntu 24.04.2 and Temurin 25.0.5.1+2. All servers used Minecraft 26.3, seed `114862964781274189`, no players and `sync-chunk-writes=false`. Each pass started a fresh process and world.

| Server | Build | Generation command | Multicore configuration |
| --- | --- | --- | --- |
| PillowMC | Development build identified by SHA-256 | `pillow pregen` | 16 background workers, native libdeflate 1.19 at level 6 |
| [Paper](https://papermc.io/downloads/paper) | 26.3 build 273 | [Chunky for Paper 1.5.66](https://modrinth.com/plugin/chunky/version/RBuKjN4k) | 16 chunk workers |
| [C2ME](https://modrinth.com/mod/c2me-fabric/version/uJXIGMNg) | 0.4.2-alpha.0.126 with Fabric Loader 0.20.1 and [Fabric API 0.169.0](https://modrinth.com/mod/fabric-api/version/nhe4QKNC) | [Chunky for Fabric 1.5.66](https://modrinth.com/plugin/chunky/version/86FKD9qx) | Global executor parallelism 16 |
| [Calcite](https://github.com/ellipog/calcite/commit/65da8b78dc647f00dd1e55317d976c0e0fedbdfd) | 26.3 nightly, 2026-12-09 | `pregen` | 24 chunk workers |

### Server settings

For current PillowMC builds, add `--add-modules=jdk.incubator.vector` before `-jar` to enable vectorized terrain noise. The JVM chooses the width. Without the module, PillowMC uses scalar noise. The benchmark runner enables the module by default. Use `--no-vector` (formerly `--no-avx2`, still accepted) for a scalar run. The `avx2` suffix in archived reports identifies the launch option and does not verify the CPU instructions used.

Worker counts configure different pools. The **CPU allowance** is the same within each column. On one CPU the runner requests one worker and pins the entire process tree, including compilation, lighting and I/O. On all CPUs it lets each server use CPUs 0–23. The three Java servers use compact object headers and `--add-modules=jdk.incubator.vector`. View and simulation distances are 6 on Java and 10 on Calcite.

Current PillowMC builds use pure-Java `FastDeflater` compression by default (`settings.compression.fast-deflate: true`, with JDK `Deflater` fallback when disabled). This historical comparison explicitly enabled [native compression](docker/README.md#optional-libdeflate-chunk-saves). Its 16-worker setting was selected during earlier tuning on this machine and seed. Paper and C2ME use the same numeric worker setting without a separate tuning sweep. The servers use different schedulers, generators and save implementations. The figures apply to these configurations. They cannot isolate the effect of the implementation language.

### Two-server follow-up

We reran [PillowMC f3682b3](https://github.com/christianwdev/PillowMC/commit/f3682b3) with native Anvil compression and the same Calcite binary. The [32 verified areas](results/generation_pair_ryzen_9900x.json) form a separate comparison. Each server had the machine to itself. The single-CPU scheduling differs from the four-server test. Changes between the two experiments cannot be attributed to a specific patch.

| Logical CPUs | Server | First chunks/s | Sustained chunks/s | All chunks/s | Sustained CPU ms/chunk |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | PillowMC | 195.60 | 252.77 | 235.56 | 3.90 |
| 1 | Calcite | 227.25 | 227.87 | 227.71 | 4.34 |
| 24 | PillowMC | 2,177.29 | 2,597.18 | 2,477.72 | 6.38 |
| 24 | Calcite | 2,330.58 | 2,353.97 | 2,348.08 | 7.39 |

On one CPU, PillowMC led by 10.9% in sustained throughput and 3.4% across all areas, using 10.1% less CPU time per sustained chunk (3.90 vs 4.34 ms). On 24 CPUs, PillowMC led by 10.3% in sustained throughput and 5.5% across all areas, using 13.7% less CPU time per sustained chunk (6.38 vs 7.39 ms). Calcite led in the first area on both CPU counts while HotSpot compiled. The Java compiler accounted for 6.90% of PillowMC's sustained CPU time on one CPU and 1.85% on 24. All reported rates include compilation during the measured interval.

To reproduce, use the procedure below with only PillowMC and Calcite. Run 24 CPUs first, then one. For each allowance, run PillowMC then Calcite forward, followed by Calcite then PillowMC in reverse. Use CPU 3 for both forward single-CPU runs and CPU 9 for both reverse runs. Keep the same seed, warmup, heaps, radii, worker counts and pre-shutdown verification. Both servers generated eight measured areas per CPU setting.

## Measurement

1. Generate a radius-32 warmup at spawn and flush it. Exclude startup and warmup.
2. Generate four separate areas, centered at X = Z = 1,000,000, 1,004,096, 1,008,192 and 1,012,288 blocks. Repeat in reverse order in another fresh world.
3. Start each timer before sending the first generation command. After generation reports completion, send `save-all flush`. Stop at the acknowledgement that produces a complete snapshot. JIT compilation stays in the measured time.
4. Copy the target region files before another area starts or the server stops. Check that all requested records are present, have the correct coordinates and carry `minecraft:full`. A pending record keeps the original timer running through another flush. The harness allows three retries. The successful copy and verification are untimed.
5. Reopen every snapshot with the [independent NBT reader](../scripts/tools/VerifyPregen.java). It checks zlib data, coordinates, status, all 24 terrain sections and packed block state indices. Portable mode allows other palette orders and unused entries. The stricter Spigot ordering check remains enabled for PillowMC.

| CPU allowance | Radius in chunks | Java heap | Targets per area on Java | Targets per area on Calcite |
| --- | ---: | ---: | ---: | ---: |
| One logical CPU | 32 | 3 GiB | 4,225 | 4,096 |
| All 24 logical CPUs | 64 | 6 GiB | 16,641 | 16,384 |

The upper edge is inclusive on PillowMC and Chunky and exclusive on Calcite. Rates use the actual number of verified targets. **First** combines the first timed area of each pass. **Sustained** combines the remaining six areas. **All** combines all eight. Each rate is total chunks divided by total elapsed seconds, using the per-area times recorded by the runner.

The single-CPU passes used CPUs 3 and 9, one pass per server on each. They are separate physical cores on different L3 caches. Two single-CPU processes could run concurrently and share the host and storage. Multicore passes ran one at a time. Two passes per configuration give limited precision for small differences.

The snapshots check whether a running server made complete chunks available on disk. The runner copies region files sequentially, so a write can finish during the copy. This test does not establish power-loss durability or identical terrain between different servers.

## Results across all eight areas

The [main table](../README.md#world-generation-benchmarks) separates the first area after warmup from sustained generation. These rates combine both phases. Extra flushes count additional save commands during measured areas, including multiple retries on the same area.

| Server | 1 CPU chunks/s | Extra flushes | 24 CPUs chunks/s | Extra flushes |
| --- | ---: | ---: | ---: | ---: |
| PillowMC | 224.55 | 0 | 2,231.30 | 0 |
| Paper + Chunky | 92.87 | 0 | 899.70 | 0 |
| Fabric + C2ME + Chunky | 76.52 | 10 | 795.71 | 6 |
| Calcite | 226.05 | 0 | 2,348.20 | 0 |

Independent checks passed for all **664,624 target records** in 64 timed areas. The first single-CPU C2ME attempt stopped when a saved chunk was still at `minecraft:initialize_light`. We excluded that attempt, added the timed retry rule and repeated the entire pass in a fresh world. The two single-CPU Paper passes had already started under the original runner and passed every check on the first flush.

## Reproduce the comparison

Use native Linux, Bash, Python 3.10+, JDK 25 and `taskset`. Run from the repository root with a fresh destination on the disk being tested. The harness creates local test worlds and writes `eula=true`. Only run it if you accept the [Minecraft EULA](https://www.minecraft.net/eula).

Place the following files under `benchmarks/docker/assets/`. The [result file](results/comparison_ryzen_9900x.json) lists download URLs and SHA-256 hashes. The official [Paper downloads service](https://docs.papermc.io/misc/downloads-service/) and [Fabric server launcher](https://fabricmc.net/use/server/) provide the server builds.

| Path inside the assets directory | Contents |
| --- | --- |
| `pillow.jar` | [Locally built](../README.md#build-from-source) PillowMC bootstrap JAR |
| `paper.jar`, `chunky-paper.jar` | Paper server and Paper edition of Chunky |
| `fabric.jar`, `fabric-api.jar`, `c2me.jar`, `chunky-fabric.jar` | Fabric server launcher, API, C2ME and Fabric edition of Chunky |
| `vanilla.jar` | Mojang 26.3 server JAR used by Paper and Fabric |
| `calcite/` | Unpacked Linux x86-64 distribution with the executable bit set |

Choose CPU sets appropriate to the host. This example serializes all passes to simplify reproduction. The original single-CPU passes overlapped as described above.

```bash
set -euo pipefail
assets="$PWD/benchmarks/docker/assets"
root=$(mktemp -d "$PWD/comparison.XXXXXXXX")
lib=/lib/x86_64-linux-gnu/libdeflate.so.0
runner=benchmarks/docker/run.py

for size in one many; do
  for order in f r; do
    engines=(paper c2me pillow calcite)
    flags=()
    if [[ $order == r ]]; then
      engines=(calcite pillow c2me paper)
      flags+=(--reverse-windows)
    fi
    for engine in "${engines[@]}"; do
      cpu=0-23
      workers=16
      radius=64
      heap=6
      if [[ $size == one ]]; then
        cpu=3
        case "$engine-$order" in c2me-f|paper-r|calcite-f|pillow-r) cpu=9 ;; esac
        workers=1
        radius=32
        heap=3
      elif [[ $engine == calcite ]]; then
        workers=24
      fi
      java_opts=()
      case "$engine" in
        paper|c2me) opts=(--target "$engine-pregen" --chunky-assets "$assets") ;;
        pillow)
          opts=(--target pillow-pregen --pillow-jar "$assets/pillow.jar")
          java_opts=("JDK_JAVA_OPTIONS=--enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=$lib")
          ;;
        calcite) opts=(--target calcite --calcite-dir "$assets/calcite") ;;
      esac
      dir="$root/$size-$engine-$order"
      taskset -c "$cpu" env "${java_opts[@]}" python3 -u "$runner" "${opts[@]}" \
        --threads "$workers" --heap-gb "$heap" --radius-chunks "$radius" \
        --warmup-chunks 32 --windows 4 --snapshot --pregen-dir "$dir" "${flags[@]}" \
        | tee "$dir.log"
    done
  done
done
```

### Verify and summarize

Keep both the output directories and their adjacent `.log` files. The [summary tool](docker/verify_pair.py) refuses a mismatched pair or an incomplete area. It reads snapshots from before shutdown, so later writes cannot repair a result.

```bash
bundle="$root/one-pillow-f/bundler"
cp="$bundle/versions/*:$bundle/libraries/*:$root/verify"
mkdir -p "$root/verify"
javac -proc:none -cp "$cp" -d "$root/verify" scripts/tools/VerifyPregen.java
for size in one many; do
  radius=32
  if [[ $size == many ]]; then radius=64; fi
  for engine in pillow paper c2me calcite; do
    python3 benchmarks/docker/verify_pair.py "$root/$size-$engine-f" "$root/$size-$engine-r" \
      --classpath "$cp" --radius-chunks "$radius" > "$root/$size-$engine.json"
  done
done
```

## Earlier measurements

The [optimization notes](optimization-notes.md) explain how worker sizing, lighting and region saves changed. The [previous README](https://github.com/christianwdev/PillowMC/blob/e2dc88a3f425bad5af161d48f11e513ff85795e1/README.md) preserves older runtime, plugin and world generation tests. These experiments used different builds and settings and are excluded from the comparison above.

- [Single-CPU generation across three PillowMC builds](results/single_regions_ryzen_9900x.json)
- [Lighting, region files and generation dependencies](results/regions_ryzen_9900x.json)
- [CPU time and early region synchronization](results/efficiency_ryzen_9900x.json)
- [Scaling across logical CPU counts](results/scaling_ryzen_9900x.json)
- [Compression and storage](results/compact_ryzen_9900x.json)
