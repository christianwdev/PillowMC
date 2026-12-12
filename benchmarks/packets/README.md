# Chunk packet encoding

[All 18 samples and build hashes](../results/packets_ryzen_9900x.json) · [Comparison script](measure_packets.py) · [Server benchmarks](../README.md)

Minecraft 26.3 on an AMD Ryzen 9 9900X with Ubuntu 24.04 and Temurin 25.0.5.1. Each cell is the median of three fresh JVMs. CPU seconds include all JVM threads during the timed loop.

| Logical CPUs available | Server | Packets/s | CPU seconds | Allocated MiB | GC time (ms) |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | Spigot | 104,444 | 4.69 | 18,426 | 49 |
| 1 | PillowMC before ([4f5e6d8](https://github.com/christianwdev/PillowMC/commit/4f5e6d8)) | 114,733 | 4.19 | 18,633 | 37 |
| 1 | PillowMC with packet changes | **153,911** | 3.08 | 18,332 | 37 |
| 6 | Spigot | 118,558 | 4.56 | 18,427 | 16 |
| 6 | PillowMC before | 124,465 | 4.34 | 18,630 | 15 |
| 6 | PillowMC with packet changes | **172,656** | 3.13 | 18,358 | 16 |

## What this measures

The server thread constructs and encodes complete chunk-with-light packets to a reusable heap buffer. Each JVM gets 2 GiB of heap, a fresh copy of the same saved Vanilla world and one benchmark plugin. Runs rotate stock, baseline and candidate through each position once per CPU setting. CPU affinity includes compilation and garbage collection. There are no concurrent encoding workers. This measures repeated encoding of hot chunks, excluding disk reads, compression, connection handling, client rendering and startup. It cannot predict flight speed or tick latency.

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

[All nine JVM runs](../results/compression_ryzen_9900x.json) · [Capture and measurement](measure_compression.py) · [Correctness verifier](../../scripts/tools/VerifyPacketCompression.java)

Every run compresses identical bytes from **stock** on the same 225 chunks, including the packet ID. The dedicated host used Temurin 25.0.5.1, a 512 MiB heap, one logical CPU (3) and direct Netty buffers. Each fresh JVM verifies the capture, warms up for 2,700 frames and measures five batches of 2,700. For each metric we sum the five batches, normalize over all 13,500 frames and take the median across three JVMs. Each implementation ran once in each position. The Java allocation counter covers only the encoding thread. Output includes the uncompressed-length VarInt and zlib data. The test excludes packet construction, outer framing, encryption, sockets and client work.

| Encoder | Packets/s | Thread CPU µs/packet | Heap bytes/packet | Output bytes/packet |
| --- | ---: | ---: | ---: | ---: |
| Spigot | 1,918 | 519.1 | 34,129.5 | 5,570.4 |
| PillowMC default | 1,921 | 518.3 | 64.6 | 5,570.4 |
| PillowMC with libdeflate 1.19 | 6,572 | 148.0 | 12.7 | 5,599.2 |

The default change saves an allocation. The throughput difference between the two Java encoders falls within the observed run spread. A separate local Flight Recorder profile of stock attributed about 92% of sampled allocation weight under the compression loop to the input copy. It used another 225-chunk capture. The timed runs above used no profiler.

The [Netty encoder](https://netty.io/4.2/api/io/netty/handler/codec/MessageToByteEncoder.html) owns its input during the synchronous call. The default path passes a backing array or single NIO view to [Deflater](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/zip/Deflater.html) and resets it even if the write fails. Composite input can still require a copy. The tests compare output byte for byte with a second JDK compressor, check exact consumption and bounds, force an output failure, then verify another frame. Native frames can differ. Each is inflated independently and checked for trailing data and exact input equality.

### Optional native packets

With a trusted 64-bit [libdeflate](https://github.com/ebiggers/libdeflate) installation, add these JVM arguments before `-jar`. The library flag also enables native Anvil saves. Omit `-Dpillowmc.nativePackets=true` to keep default Java packet compression when using native saves.

```sh
--enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=/usr/lib/x86_64-linux-gnu/libdeflate.so.0 -Dpillowmc.nativePackets=true
```

This option trades **0.52% more compressed bytes** for **3.42× the default packet rate** on this capture. Other packets can compress differently. Level 6 uses two 128 KiB native buffers and a compressor per participating event-loop thread, outside the heap allocation counter. Frames below the server threshold stay raw. Compressed inputs outside 1,024–131,072 bytes, outputs that do not fit and unavailable libraries use the JDK path. Short exploratory trials of levels 7 and 8 produced slightly smaller packets but took more CPU time, so we kept level 6 for the opt-in speed setting.

Use the same fixture and plugin as above. The capture adds a four-byte file length and one-byte packet ID to each packet. The script rejects missing batches, changed input, inconsistent output sizes and native runs that never demonstrate a different stream.

```bash
python3 "$repo/benchmarks/packets/measure_compression.py" \
  --stock assets/spigot.jar --candidate assets/pillow.jar --cpu 3 \
  --libdeflate /usr/lib/x86_64-linux-gnu/libdeflate.so.0 \
  --plugin bench.jar --fixture fixture --eula assets/eula.txt --work compression
```

The packet encoding table used the earlier packet build `d9de40a9`. The compression comparison used `23016c3f` with both encoders. The two stages have separate timers and cannot be added as throughput figures.
