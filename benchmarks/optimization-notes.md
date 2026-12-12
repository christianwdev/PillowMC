# PillowMC optimization notes

These earlier Ryzen 9 9900X runs document how the generation pipeline changed. The [four-server comparison](README.md) uses a separate set of runs.

## Lighting, region saves and generation dependencies

On the Ryzen 9 9900X, PillowMC sustained **2,296 chunks/s** across six timed areas, up **25.5%** from the previous build's automatic-worker result. The new Calcite run sustained **2,353 chunks/s**. PillowMC finished **2.4% behind** on sustained generation and **13.9% behind** on the first area after warmup.

| Build | First area, chunks/s | Sustained, chunks/s | All areas, chunks/s | Sustained CPU ms/chunk | Mean busy logical CPUs |
| --- | ---: | ---: | ---: | ---: | ---: |
| Previous PillowMC, 16 background workers | 1,612 | 1,750 | 1,713 | 6.21 | 10.86 |
| Updated lighting and region saves, 16 workers | 2,008 | 2,282 | 2,206 | 6.66 | 15.19 |
| PillowMC, automatic (23 workers) | 1,935 | 2,165 | 2,102 | 7.76 | 16.80 |
| PillowMC, 16 workers | 2,001 | 2,296 | 2,215 | 6.55 | 15.05 |
| Calcite, 24 workers | 2,323 | 2,353 | 2,346 | 7.42 | 17.47 |

With the same 16-worker limit, sustained throughput rose **31.2%**. With automatic sizing on both builds, the gain was **18.3%** over the earlier 1,829 chunks/s. All processes had access to all 24 logical CPUs. The 16-worker setting applies to PillowMC's background executor. Lighting, compilation and I/O also use CPU time. Automatic sizing remains the default.

On a second seed (`-4242424242424242`), with the same 16 and 24 workers and no retuning, PillowMC sustained **2,314 chunks/s** and Calcite sustained **2,353 chunks/s**, a **1.7%** gap. First-area throughput was 2,151 and 2,483 chunks/s respectively. The table above covers the primary seed only.

A separate primary-seed repeat measured 2,273 chunks/s for PillowMC. The 1% difference between runs puts small changes in perspective. In a separate Flight Recorder run, background workers produced about 2,709 CPU samples per second during the middle of each sustained area and 546 per second in the last half-second. All 982 recorded region file syncs started during those final half-seconds. Syncs can overlap, so their summed durations do not measure how much faster generation could finish. Raising the flush limit to 16 workers yielded 2,290 chunks/s. The build keeps the limit at eight.

* Lighting has separate, bounded workers for the main pass and block-light propagation on larger machines. The two layers still publish in order. Repeated notifications for the same section boundaries share work within a batch. A section's palette can rule out emissive blocks without examining every cell.
* Region storage can flush up to eight independent files concurrently. It keeps the files open until every flush finishes and reports I/O failures back to the caller. Compression and Anvil format are unchanged.
* Each generation step now snapshots its direct dependencies and builds its region-specific environment reader on first use. The latest two builds were close enough that the independent effect of this change needs more runs.

The [paired runs](results/regions_ryzen_9900x.json) used two orders per seed, separate fresh processes and a radius-32 spawn warmup. Each process generated four disjoint radius-64 areas. Both engines used `sync-chunk-writes=false` with a timed `save-all flush`. PillowMC used the optional native level-6 writer, a 6 GiB heap, compact headers and the Vector API. The default writer remains JDK zlib. The engines' edge conventions give PillowMC 16,641 targets per area and Calcite 16,384. These tests measure disk-saving pregeneration without players. They do not measure live tick latency. See the [reproduction commands](docker/README.md#reproduce-the-region-and-lighting-benchmarks).

An independent NBT reader checked **927,784 target records** from pre-shutdown snapshots across 56 timed areas, including both engines. It also checked section palettes on PillowMC. On the primary seed the 133,128 PillowMC targets at 16 workers occupied 304,559 Anvil sectors against 304,576 for the previous build at the same worker count.

Both terrain seeds, lighting updates, fresh and reloaded packet bytes, plugin markers, cancellation and existing forced chunks passed. Unrestricted hybrid decoration still varied on stock Spigot. Both servers agreed when replaying either recorded order. The [population test](../scripts/tools/VerifyRegionAttributes.java) checked 16,524 environment attribute queries on each server. The [lighting test](../scripts/tools/VerifyLightNotifications.java) covers section boundaries, cache reuse and light-source order. The [flush test](../scripts/tools/VerifyRegionFlush.java) checks delayed completion and multiple I/O failures.

## Earlier multicore generation

PillowMC sustained **1,829 chunks/s** on a Ryzen 9 9900X, up 15.9% from the previous build. The biggest improvement came in a sculk-heavy area where workers repeatedly updated a shared cache for the same full and empty shapes. Those two shapes now bypass the cache. Workers also skip redundant atomic updates when a neighboring task has already started the requested generation stage.

| Build | First area, chunks/s | Sustained, chunks/s | Sustained CPU ms/chunk | Mean busy logical CPUs |
| --- | ---: | ---: | ---: | ---: |
| Previous PillowMC | 1,278 | 1,578 | 9.40 | 14.84 |
| PillowMC | 1,617 | 1,829 | 7.60 | 13.89 |
| Calcite | 2,322 | 2,349 | 7.37 | 17.30 |

The [scaling measurements](results/scaling_ryzen_9900x.json) use native Linux and NVMe storage. The [reference runs](results/multicore_ryzen_9900x.json) used the same machine in an earlier session. Each pass warmed up at spawn, then timed four radius-64 areas in a fresh world. The second pass reversed the order. Each timer includes compilation and the explicit save flush. Sustained rates combine the six later areas by total elapsed time. Both engines used `sync-chunk-writes=false`. PillowMC used a 6 GiB heap and the optional native level 6 writer. The usual JDK writer remains the default.

In the slowest area, throughput across the two orders rose from 1,048 to 1,645 chunks/s. Separate Flight Recorder runs found the full-block check on 23,922 of 50,155 CPU samples before the changes and 9 of 28,881 afterward. Stock Spigot and the new build matched on all 81 fresh chunks in a sculk-rich section centered at chunk (63309, 63311), including lighting and packet bytes. [Concurrency and shape checks](../scripts/tools/VerifyParallelGeneration.java) covered all 35,723 registered block states, 1,000 save-dependency cycles and concurrent claims for every generation stage.

Independent reads checked all 133,128 target chunks in the two pre-shutdown snapshots. They occupied 304,598 Anvil sectors versus 304,651 previously. Both terrain seeds, fresh and reloaded lighting and packets, plugin markers, cancellation and forced-chunk preservation passed. Unrestricted hybrid decoration varied between repeated stock runs. Both servers agreed when replaying either server's recorded order.

The results cover one seed and each engine's own pregen command. PillowMC targets 16,641 chunks per area and Calcite targets 16,384. The remaining 22.1% sustained gap includes both higher CPU cost per chunk and lower average CPU utilization. These measurements do not establish live-server tick speed.

The [short scaling sweep](docker/README.md#multicore-scaling) used radius 32 and a 3 GiB heap at 1, 2, 4, 8, 12, 16 and 24 logical CPUs. Second-area throughput changed little on most settings. At 12 CPUs the result varied by run. Combining two pairs in opposite build orders, the new build was 6.9% faster across both areas and 3.0% slower in the second area alone.
