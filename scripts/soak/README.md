# PillowMC Deep Multi-Subsystem Soak & Reboot Integrity Suite

Reusable cross-version (`1.21.11`, `26.1.2`, `26.2`, `26.3`, `26.4`) soak harness that exercises every Wave 1–16 subsystem on **normal non-flat terrain with structures enabled** across **Overworld, Nether, and The End**.

## Components
- [`DeepSoakPlugin.java`](./DeepSoakPlugin.java): Compiles against Stock Spigot-API + Netty + authlib so the exact same JAR runs in:
  - `soak` mode on PillowMC: spawns live `EmbeddedChannel` `ServerPlayer` bots with real `PacketEncoder` + `CompressionEncoder(256)` (`libdeflate` v1.27) + `CipherEncoder`/`CipherDecoder` (Mbed TLS `PillowNativeAes` AES-128/CFB8, including 26.4's 6-arg directional inbound/outbound keys & IVs), flying across Overworld, Nether, and The End through survival sprint (`0.28 blk/t`), Elytra (`30 blk/t`), Riptide 100 (`75.75 blk/t`), Hyper-Riptide (`200 blk/t`), and sentinel revisit/reload cycles while running a live village (POIs, beds, workstations), hostile mob & arrow combat arena, water/lava fluid & item/XP merge arena, cross-chunk boats & powered-rail minecarts, cross-chunk redstone clocks & sticky pistons, cross-section/chunk dynamic light toggles, sculk catalyst bursts, a sealed cross-chunk 8-hopper exact item conservation loop (`192` tagged items), `World.getChunkAtAsync`, `/pillow pregen` + mid-flight cancel, and `/pillow compact`.
  - `verify` mode (pure Bukkit API) on both **PillowMC reboot** and **Stock Spigot world-compatibility round-trip**: asserts exact `192`-item hopper conservation, all 5 chunk/block/entity PDC sentinels across Overworld/Nether/End, and bit-exact SHA-256 biome/heightmap/block digests for all 4 distant sentinel chunks.
- [`deep_soak_driver.py`](./deep_soak_driver.py): Linux orchestrator that compiles the plugin and `RegionIntegrityScanner`, runs the live soak under `-Dio.netty.leakDetection.level=paranoid` and `-Xlog:gc*`, monitors `/proc` RSS/HWM/FDs/threads (following child JVMs on JDK 21 bootstrap launchers), enforces hard pass/fail invariants, scans all `.mca` files across Overworld/Nether/End, runs PillowMC reboot and Stock Spigot reload verification, and optionally verifies cold/warm JDK 25 AOT cache creation & boot.

## Usage (Linux)

```bash
python3 scripts/soak/deep_soak_driver.py \
  --version 26.4 \
  --pillow-jar /path/to/pillow-26.4.jar \
  --stock-jar /path/to/stock-26.4.jar \
  --jdk /path/to/jdk25 \
  --duration 1800 \
  --heap-mb 4096 \
  --bots 4 \
  --aot-check \
  --work-dir /tmp/pillow_deep_soak_26.4 \
  --plugin-src scripts/soak/DeepSoakPlugin.java \
  --scanner-src scripts/release/java/RegionIntegrityScanner.java
```

For low-heap (`-Xmx512M`) validation:

```bash
python3 scripts/soak/deep_soak_driver.py \
  --version 26.4 \
  --pillow-jar /path/to/pillow-26.4.jar \
  --stock-jar /path/to/stock-26.4.jar \
  --jdk /path/to/jdk25 \
  --duration 180 \
  --low-heap \
  --bots 2 \
  --work-dir /tmp/pillow_deep_soak_26.4_lowheap \
  --plugin-src scripts/soak/DeepSoakPlugin.java \
  --scanner-src scripts/release/java/RegionIntegrityScanner.java
```

For continuous repeating multi-version rotation across all 5 active versions (`--repeat 0` runs continuously until `SIGINT`/`SIGTERM` or a failure; use `--repeat 3` for a fixed number of cycles):

```bash
python3 scripts/soak/deep_soak_driver.py \
  --versions 26.4,26.3,26.2,26.1.2,1.21.11 \
  --jars-dir /tmp/w15_all5/jars \
  --stock-jars-dir /tmp/w15_all5/jars \
  --jdk25 /home/user/jdk25 \
  --jdk21 /tmp/w15_all5/jdk21 \
  --duration 1200 \
  --heap-mb 4096 \
  --bots 4 \
  --repeat 0 \
  --cooldown-sec 10 \
  --work-dir /tmp/pillow_deep_soak_continuous \
  --plugin-src scripts/soak/DeepSoakPlugin.java \
  --scanner-src scripts/release/java/RegionIntegrityScanner.java
```

Passed repeating cycles automatically prune bulky world/bundler directories while preserving every cycle's `deep-soak-report.json` and updating `deep-soak-repeat-summary.json` atomically after each run; any failing cycle preserves its full world and logs intact.

## Hard Pass/Fail Invariants
- Zero unhandled exceptions, zero disk/chunk I/O errors, zero Watchdog stalls, zero `CrashReport`s, zero Netty `LEAK:` lines
- 100% lossless outbound compression + AES-CFB8 wire frame decryption/decompression (`libdeflate` v1.27 `PacketDeflater.tryEncode` verified active on both direct and heap buffers + zero per-channel `CompressionEncoder` JDK `Deflater` fallback + `PillowNativeAes` active on `26.1.2`–`26.4`; pure-Java `FastDeflater`/JDK zlib + JDK AES-CFB8 on `1.21.11`) & bidirectional inbound keepalive/batch-ack/tick-end verification with empty residual framing buffer on teardown
- Native AES cipher handles verified active on `26.1.2+` (6-arg directional inbound/outbound keys & IVs on `26.4`, 3-arg `SecretKey` on `26.1.2`–`26.3`) and cleanly closed (`isClosed() == true`) on teardown
- Exact `192/192` hopper loop item conservation across observed arena chunk unload/reload, PillowMC reboot, and Stock Spigot reload
- Zero corrupt `.mca` chunks across Overworld, Nether, and The End (`RegionIntegrityScanner --no-zero-mca`)
- Valid parsed GC log required, zero Full GC storms, low P95 GC pause, flat post-warmup RSS slope from valid `/proc` samples, bounded FDs and threads, exact MC version & engine identity verified, clean exit code `0`
