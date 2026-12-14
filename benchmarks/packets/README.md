# Chunk packet encoding

[All 18 samples and build hashes](../results/packets_ryzen_9900x.json) · [Comparison script](measure_packets.py) · [Server benchmarks](../README.md)

Minecraft 26.3 on an AMD Ryzen 9 9900X with Ubuntu 24.04 and Temurin 25.0.5.1. Each cell is the median of three fresh JVMs. CPU seconds include all JVM threads during the timed loop.

| Logical CPUs available | Server | Packets/s | CPU seconds | Allocated MiB | GC time (ms) |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | Spigot | 103,074 | 4.72 | 18,394 | 49 |
| 1 | PillowMC | **137,486** | 3.51 | 18,313 | 37 |
| 6 | Spigot | 121,586 | 4.45 | 18,467 | 16 |
| 6 | PillowMC | **156,938** | 3.44 | 18,340 | 16 |

## What this measures

The server thread constructs and encodes complete chunk-with-light packets to a reusable heap buffer. Each JVM gets 2 GiB of heap, a fresh copy of the same saved Vanilla world and one benchmark plugin. Each server ran once in each position per CPU setting. The raw file includes an additional development control. CPU affinity includes compilation and garbage collection. There are no concurrent encoding workers. This measures repeated encoding of hot chunks, excluding disk reads, compression, connection handling, client rendering and startup. It cannot predict flight speed or tick latency.

Each run covers a 15 × 15 square centered on chunk (1040, 1040), with 15 warmup passes followed by 2,400 timed passes. The last warmup decodes every frame and checks coordinates and remaining bytes. Outside timing, the verifier decodes sections, hashes block and biome IDs, canonical heightmaps and block entity locations and tags, and hashes encoded light data. The timed loop must write exactly 7,674,463 bytes per pass in aggregate on this fixture. The comparison rejects differing digests or byte counts. This allows equivalent palette ordering. Allocation is an estimate from the difference between sums over live JVM threads, so thread exits can affect it. Each metric has its own median.

## Engineering notes

Separate [JDK Flight Recorder](https://docs.oracle.com/en/java/javase/25/troubleshoot/troubleshoot-performance-issues-using-jfr.html) runs located repeated palette lookups and per-section locking. Filter recordings with `java scripts/tools/JfrAnalyze.java packet.jfr RuntimeBenchSuite.timePackets`. The initial 156 execution samples included 41 under light layer reads and 34 in the chunk sizing pass. The sample counts are diagnostic. All rates above come from unprofiled runs.

* Full packets read each light column under a single [read lock](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/concurrent/locks/ReentrantReadWriteLock.html). Queued overrides still take precedence. Filtered updates retain individual reads. The packet owns copies of populated light arrays.
* A [Netty buffer](https://netty.io/4.2/api/io/netty/buffer/ByteBuf.html) stages sections once. Each packet owns exactly its written bytes. We tested the pooled allocator first, then bounded reuse to one idle buffer of at most 64 KiB per encoding thread. Oversized buffers are [released](https://netty.io/wiki/reference-counted-objects.html). The public fixed-size extraction method keeps its original length check.
* Common two- and three-byte VarInts use a single big-endian write when capacity allows. Other buffers keep the bytewise path. Differential tests cover 827,800 values, swapped order, slices, direct and composite buffers, partial writes, large sections, growth and snapshot ownership.

## Reproduce on Linux

Use JDK 25, Python 3.10+, util-linux and at least six available logical CPUs. Set `repo` to the checkout and `bundle` to an extracted Spigot 26.3 `bundler` directory. Use a fresh directory, the [verified Vanilla fixture](../memory/README.md) and your accepted EULA. Compile the same plugin against stock for all three servers.

```bash
set -eu
mkdir classes
src="$repo/benchmarks/plugin/src/main"
javac -proc:none -encoding UTF-8 -cp "$bundle/versions/*:$bundle/libraries/*" \
  -d classes "$src"/java/dev/chunkbench/*.java
jar cf bench.jar -C classes . -C "$src/resources" .
python3 "$repo/benchmarks/packets/measure_packets.py" \
  --stock assets/spigot.jar --baseline assets/baseline.jar --candidate assets/pillow.jar \
  --plugin bench.jar --eula assets/eula.txt --fixture fixture --work packets
```

Only a complete comparison creates `packets/result.json`. The raw data includes region and binary SHA-256 hashes. Rebuilding JARs or generating another world can change those hashes. Compare all builds within one experiment.

## Packet compression

[All 12 JVM runs (4 encoders, i5-12600K)](../results/compression_i5_12600k.json) · [Earlier 9-run JDK/libdeflate archive (Ryzen 9 9900X)](../results/compression_ryzen_9900x.json) · [Capture and measurement](measure_compression.py) · [Correctness verifier](../../scripts/tools/VerifyPacketCompression.java)

Every run compresses identical bytes from **stock Spigot** on the same 225 chunks, including the packet ID. Each fresh JVM (`-Xms512M -Xmx512M`, Java 25.0.5.1, pinned to 1 logical CPU, direct Netty buffers) verifies the capture, warms up for 2,700 frames and measures five batches of 2,700. For each metric we sum the five batches, normalize over all 13,500 frames and take the median across three alternating rotations. The Java allocation counter covers only the encoding thread. Output includes the uncompressed-length VarInt and zlib data. The test excludes packet construction, outer framing, encryption, sockets and client work.

### Four-encoder comparison (Intel Core i5-12600K, 1 logical CPU, Java 25.0.5.1)

| Encoder | Packets/s | Speedup vs Spigot | Heap bytes/packet | Output bytes/packet |
| --- | ---: | ---: | ---: | ---: |
| Stock Spigot | 1,124 | 1.00× | 42,410.2 | 5,844.4 |
| PillowMC JDK fallback (`fast-deflate: false`) | 1,125 | 1.00× | 64.6 | 5,844.4 |
| **PillowMC default (pure-Java `FastDeflater` HT4)** | **4,257** | **3.79×** | **11.8** | **6,037.0** |
| PillowMC + optional `libdeflate` | **4,136** | **3.68×** | **11.9** | **5,846.2** |

PillowMC’s default pure-Java custom **`FastDeflater`** (4-way cache-line bucketed HT4 matchfinder with zero `prev[]` pointer chasing) requires zero native libraries, compresses **3.79× faster** than Stock Spigot (outperforming native C `libdeflate` over Java FFM at 4,136 packets/s), and cuts encoding-thread heap allocation by **99.97%** (11.8 vs 42,410.2 B/packet, using an idle-evicted scratch buffer) at +3.30% wire bytes. On a live Raspberry Pi 4 (ARM64 Cortex-A72, `-Xmx512M`), `FastDeflater` HT4 similarly hit **~934–987 packets/s** (`3.0–3.15×` Stock JDK zlib's `313 packets/s`), matching/exceeding native ARM64 `libdeflate.so.0` (`937 packets/s`). Administrators who require byte-identical JDK zlib output can set `settings.compression.fast-deflate: false` in `pillow.yml` (or `-Dpillowmc.fastDeflate=false`) to keep exact Spigot bytes with 64.6 B/packet heap allocation.

### Earlier 9900X archive (pre-`FastDeflater`, 3 encoders)

On the AMD Ryzen 9 9900X host before `FastDeflater` became the default, Stock Spigot measured 1,921 packets/s (34,129.5 heap B/packet), PillowMC JDK fallback (`-Dpillowmc.fastDeflate=false`) measured 1,929 packets/s (64.6 heap B/packet, identical bytes), and optional `libdeflate` 1.19 measured 6,633 packets/s (3.44×, 13.3 heap B/packet, +0.50% bytes).

The [Netty encoder](https://netty.io/4.2/api/io/netty/handler/codec/MessageToByteEncoder.html) owns its input during the synchronous call. The default `FastDeflater` path compresses whole frames directly into an idle-evicted workspace; the JDK fallback passes a backing array or single NIO view to [Deflater](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/zip/Deflater.html) and resets it even if the write fails. Composite input can still require a copy. The tests compare JDK fallback output byte for byte with a second JDK compressor, check exact consumption and bounds, force an output failure, then verify another frame. `FastDeflater` and native frames can differ from JDK zlib; each is inflated independently and checked for trailing data and exact input equality.

### Optional native packets

With a trusted 64-bit [libdeflate](https://github.com/ebiggers/libdeflate) installation, add these JVM arguments before `-jar`. The library flag also enables native Anvil saves. Omit `-Dpillowmc.nativePackets=true` to keep default Java packet compression when using native saves.

```sh
--enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=/usr/lib/x86_64-linux-gnu/libdeflate.so.0 -Dpillowmc.nativePackets=true
```

This option trades **0.50% more compressed bytes** for **3.44× the default packet rate** on this capture. Other packets can compress differently. Level 6 uses two 128 KiB native buffers and a compressor per participating event-loop thread, outside the heap allocation counter. Frames below the server threshold stay raw. Compressed inputs outside 1,024–131,072 bytes, outputs that do not fit and unavailable libraries use the JDK path. Short exploratory trials of levels 7 and 8 produced slightly smaller packets but took more CPU time, so we kept level 6 for the opt-in speed setting.

Use the same fixture and plugin as above. The capture adds a four-byte file length and one-byte packet ID to each packet. The script rejects missing batches, changed input, inconsistent output sizes and native runs that never demonstrate a different stream.

```bash
python3 "$repo/benchmarks/packets/measure_compression.py" \
  --stock assets/spigot.jar --candidate assets/pillow.jar --cpu 3 \
  --libdeflate /usr/lib/x86_64-linux-gnu/libdeflate.so.0 \
  --plugin bench.jar --fixture fixture --eula assets/eula.txt --work compression
```

Both tables used build `445c3814` on the same saved fixture. The two stages have separate timers and cannot be added as throughput figures.
