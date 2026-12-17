package dev.chunkbench;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.AABB;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkPopulateEvent;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class ChunkBenchPlugin extends JavaPlugin {

    // Region A: 41x41 = 1,681 chunks at [30..70, 30..70] spanning multiple .mca region files
    private static final int ASYNC_CENTER_X = 50;
    private static final int ASYNC_CENTER_Z = 50;
    private static final int ASYNC_RADIUS = 20;

    // Region B: 25x25 = 625 chunks at [118..142, 38..62] (disjoint from Region A + full halo)
    private static final int SYNC_CENTER_X = 130;
    private static final int SYNC_CENTER_Z = 50;
    private static final int SYNC_RADIUS = 12;

    // Parity slice: 25x25 = 625 chunks at [38..62, 38..62] (~61.3M blocks)
    private static final int PARITY_CENTER_X = 50;
    private static final int PARITY_CENTER_Z = 50;
    private static final int PARITY_RADIUS = 12;

    // Full dependency halo (+15 covers ticket level decay 31->44 + generation pyramid) so 0% terrain gen happens in bench
    private static final int GEN_HALO = 15;

    @Override
    public void onEnable() {
        String mode = System.getProperty("bench.mode", "");
        if (mode.isEmpty()) {
            getLogger().info("[ChunkBench] No -Dbench.mode specified; idling.");
            return;
        }
        getLogger().info("[ChunkBench] Scheduled mode=" + mode);
        // Saved spawn chunks may receive random or scheduled ticks before the
        // benchmark starts. Freeze both readers at POSTWORLD for reload checks.
        if (Boolean.getBoolean("bench.frozenReload")) {
            if (!mode.equals("wg-parity-exact") && !mode.equals("third-party-gen"))
                throw new IllegalArgumentException("Frozen reload requires a parity mode");
            var world = Bukkit.getWorlds().getFirst();
            var manager = ((CraftWorld) world).getHandle().getServer().tickRateManager();
            manager.setFrozen(true);
            long start = world.getGameTime();
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!manager.isFrozen() || world.getGameTime() != start) {
                    getLogger().severe("World advanced during frozen reload");
                    Bukkit.shutdown();
                    return;
                }
                getLogger().info("FROZEN_RELOAD_OK time=" + start);
                runMode(mode);
            }, 20L);
        } else {
            Bukkit.getScheduler().runTaskLater(this, () -> runMode(mode), 20L);
        }
    }

    private void runMode(String mode) {
        World bukkitWorld = Bukkit.getWorlds().get(0);
        ServerLevel level = ((CraftWorld) bukkitWorld).getHandle();
        ServerChunkCache chunkSource = level.getChunkSource();

        switch (mode) {
            case "generate" -> runGenerate(level, chunkSource);
            case "bench" -> runBench(bukkitWorld, level, chunkSource);
            case "burst" -> runBurst(level, chunkSource);
            case "worldgen" -> runWorldgenBench(level, chunkSource);
            case "parity" -> runParity(level, chunkSource);
            case "wg-parity" -> runWorldgenParity(level, chunkSource);
            case "wg-parity-exact" -> runWorldgenParityExact(level, chunkSource);
            case "terrain-parity" -> runTerrainParity(level, chunkSource);
            case "plugin-compat" -> runPluginCompat();
            case "light-parity" -> runLightParity();
            case "runtime-bench" -> RuntimeBenchSuite.runBench(this);
            case "runtime-parity" -> RuntimeBenchSuite.runParity(this);
            case "third-party-gen" -> runThirdPartyGen();
            case "chunky-bench" -> runChunkyBench(bukkitWorld, level, chunkSource);
            case "gametest" -> runGameTest(level);
            default -> {
                getLogger().severe("[ChunkBench] Unknown mode: " + mode);
                Bukkit.shutdown();
            }
        }
    }

    private void runGenerate(ServerLevel level, ServerChunkCache chunkSource) {
        getLogger().info("[ChunkBench] Generating benchmark world regions...");
        long t0 = System.nanoTime();

        // Generate full +11 dependency halo so zero terrain generation occurs during disk load benchmarks
        CompletableFuture<?> f1 = chunkSource.addTicketAndLoadWithRadius(
                TicketType.FORCED, new ChunkPos(ASYNC_CENTER_X, ASYNC_CENTER_Z), ASYNC_RADIUS + GEN_HALO);
        CompletableFuture<?> f2 = chunkSource.addTicketAndLoadWithRadius(
                TicketType.FORCED, new ChunkPos(SYNC_CENTER_X, SYNC_CENTER_Z), SYNC_RADIUS + GEN_HALO);

        CompletableFuture.allOf(f1, f2).whenComplete((v, ex) -> Bukkit.getScheduler().runTask(this, () -> {
            if (ex != null) {
                getLogger().severe("[ChunkBench] Generation failed: " + ex);
                ex.printStackTrace();
                Bukkit.shutdown();
                return;
            }
            double genSec = (System.nanoTime() - t0) / 1e9;
            getLogger().info(String.format(Locale.ROOT, "[ChunkBench] Generated all chunks in %.2fs. Saving world...", genSec));

            chunkSource.removeTicketWithRadius(TicketType.FORCED, new ChunkPos(ASYNC_CENTER_X, ASYNC_CENTER_Z), ASYNC_RADIUS + GEN_HALO);
            chunkSource.removeTicketWithRadius(TicketType.FORCED, new ChunkPos(SYNC_CENTER_X, SYNC_CENTER_Z), SYNC_RADIUS + GEN_HALO);

            level.save(null, true, false);
            getLogger().info("[ChunkBench] World saved cleanly. Shutting down.");
            Bukkit.shutdown();
        }));
    }

    private void runBench(World bukkitWorld, ServerLevel level, ServerChunkCache chunkSource) {
        String label = System.getProperty("bench.label", "unknown");
        String outFile = System.getProperty("bench.out", "bench_result.json");

        // Verify none of our target chunks are preloaded
        int preloaded = 0;
        for (int cx = ASYNC_CENTER_X - ASYNC_RADIUS; cx <= ASYNC_CENTER_X + ASYNC_RADIUS; cx++) {
            for (int cz = ASYNC_CENTER_Z - ASYNC_RADIUS; cz <= ASYNC_CENTER_Z + ASYNC_RADIUS; cz++) {
                if (chunkSource.getChunkNow(cx, cz) != null) {
                    preloaded++;
                }
            }
        }
        final int asyncPreloaded = preloaded;
        getLogger().info("[ChunkBench] [" + label + "] Starting benchmark (preloaded in async grid=" + asyncPreloaded + ")");

        // Suggest GC before timing so measurements start clean
        System.gc();
        try {
            Thread.sleep(150);
        } catch (InterruptedException ignored) {
        }

        // --- TEST 1: Async / Parallel Region Load (45x45 = 2,025 chunks) ---
        int asyncChunkCount = (2 * ASYNC_RADIUS + 1) * (2 * ASYNC_RADIUS + 1);
        AtomicInteger ticksDuringLoad = new AtomicInteger();
        AtomicLong maxTickNs = new AtomicLong();
        AtomicLong lastTickNs = new AtomicLong(System.nanoTime());

        BukkitTask tickMonitor = Bukkit.getScheduler().runTaskTimer(this, () -> {
            long now = System.nanoTime();
            long dt = now - lastTickNs.getAndSet(now);
            int t = ticksDuringLoad.incrementAndGet();
            maxTickNs.accumulateAndGet(dt, Math::max);
            if (Boolean.getBoolean("bench.traceTicks")) {
                int done = 0;
                for (int cx = ASYNC_CENTER_X - ASYNC_RADIUS; cx <= ASYNC_CENTER_X + ASYNC_RADIUS; cx++) {
                    for (int cz = ASYNC_CENTER_Z - ASYNC_RADIUS; cz <= ASYNC_CENTER_Z + ASYNC_RADIUS; cz++) {
                        if (chunkSource.getChunkNow(cx, cz) != null) done++;
                    }
                }
                getLogger().info(String.format(Locale.ROOT, "[Trace] tick=%d dt=%.1fms loaded=%d/%d", t, dt / 1e6, done, asyncChunkCount));
            }
        }, 1L, 1L);

        GcSnapshot gcBeforeAsync = GcSnapshot.capture();
        long allocBeforeAsync = totalAllocatedBytes();
        long asyncStartNs = System.nanoTime();

        CompletableFuture<?> asyncFuture = chunkSource.addTicketAndLoadWithRadius(
                TicketType.FORCED, new ChunkPos(ASYNC_CENTER_X, ASYNC_CENTER_Z), ASYNC_RADIUS);

        asyncFuture.whenComplete((res, ex) -> Bukkit.getScheduler().runTask(this, () -> {
            long asyncEndNs = System.nanoTime();
            tickMonitor.cancel();

            if (ex != null) {
                getLogger().severe("[ChunkBench] Async load failed: " + ex);
                ex.printStackTrace();
                Bukkit.shutdown();
                return;
            }

            GcSnapshot gcAfterAsync = GcSnapshot.capture();
            long allocAfterAsync = totalAllocatedBytes();

            int loadedVerified = 0;
            List<LevelChunk> loadedChunks = new ArrayList<>(asyncChunkCount);
            for (int cx = ASYNC_CENTER_X - ASYNC_RADIUS; cx <= ASYNC_CENTER_X + ASYNC_RADIUS; cx++) {
                for (int cz = ASYNC_CENTER_Z - ASYNC_RADIUS; cz <= ASYNC_CENTER_Z + ASYNC_RADIUS; cz++) {
                    LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                    if (chunk != null) {
                        loadedVerified++;
                        loadedChunks.add(chunk);
                    }
                }
            }

            double asyncMs = (asyncEndNs - asyncStartNs) / 1e6;
            double asyncChunksPerSec = loadedVerified / (asyncMs / 1000.0);
            long asyncGcCount = gcAfterAsync.count - gcBeforeAsync.count;
            long asyncGcMs = gcAfterAsync.timeMs - gcBeforeAsync.timeMs;
            double asyncAllocMb = Math.max(0L, allocAfterAsync - allocBeforeAsync) / (1024.0 * 1024.0);
            double asyncMaxTickMs = maxTickNs.get() / 1e6;

            getLogger().info(String.format(Locale.ROOT,
                    "[ChunkBench] [%s] ASYNC_LOAD: %d chunks in %.1f ms (%.1f chunks/s) | GC: %d (%d ms) | Alloc: %.1f MB | Ticks: %d (max %.1f ms)",
                    label, loadedVerified, asyncMs, asyncChunksPerSec, asyncGcCount, asyncGcMs, asyncAllocMb,
                    ticksDuringLoad.get(), asyncMaxTickMs));

            // --- TEST 2: Packet Serialization (2,025 chunks) ---
            LevelLightEngine lightEngine = chunkSource.getLightEngine();
            ByteBuf rawBuf = Unpooled.buffer(65536);
            RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());
            long totalPacketBytes = 0;
            long pktStartNs = System.nanoTime();
            for (LevelChunk chunk : loadedChunks) {
                rawBuf.clear();
                ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null);
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(regBuf, pkt);
                totalPacketBytes += rawBuf.readableBytes();
            }
            long pktEndNs = System.nanoTime();
            rawBuf.release();

            double pktMs = (pktEndNs - pktStartNs) / 1e6;
            double pktChunksPerSec = loadedChunks.size() / (pktMs / 1000.0);
            double pktMb = totalPacketBytes / (1024.0 * 1024.0);

            getLogger().info(String.format(Locale.ROOT,
                    "[ChunkBench] [%s] PACKET_ENCODE: %d chunks (%.2f MB) in %.1f ms (%.1f chunks/s)",
                    label, loadedChunks.size(), pktMb, pktMs, pktChunksPerSec));

            // --- TEST 3: Synchronous Bukkit API Load (25x25 = 625 chunks) ---
            int syncChunkCount = (2 * SYNC_RADIUS + 1) * (2 * SYNC_RADIUS + 1);
            int syncPreloaded = 0;
            for (int cx = SYNC_CENTER_X - SYNC_RADIUS; cx <= SYNC_CENTER_X + SYNC_RADIUS; cx++) {
                for (int cz = SYNC_CENTER_Z - SYNC_RADIUS; cz <= SYNC_CENTER_Z + SYNC_RADIUS; cz++) {
                    if (chunkSource.getChunkNow(cx, cz) != null) {
                        syncPreloaded++;
                    }
                }
            }

            GcSnapshot gcBeforeSync = GcSnapshot.capture();
            long allocBeforeSync = totalAllocatedBytes();
            long syncStartNs = System.nanoTime();
            int syncLoaded = 0;
            for (int cx = SYNC_CENTER_X - SYNC_RADIUS; cx <= SYNC_CENTER_X + SYNC_RADIUS; cx++) {
                for (int cz = SYNC_CENTER_Z - SYNC_RADIUS; cz <= SYNC_CENTER_Z + SYNC_RADIUS; cz++) {
                    if (bukkitWorld.getChunkAt(cx, cz) != null) {
                        syncLoaded++;
                    }
                }
            }
            long syncEndNs = System.nanoTime();
            GcSnapshot gcAfterSync = GcSnapshot.capture();
            long allocAfterSync = totalAllocatedBytes();

            double syncMs = (syncEndNs - syncStartNs) / 1e6;
            double syncChunksPerSec = syncLoaded / (syncMs / 1000.0);
            long syncGcCount = gcAfterSync.count - gcBeforeSync.count;
            long syncGcMs = gcAfterSync.timeMs - gcBeforeSync.timeMs;
            double syncAllocMb = Math.max(0L, allocAfterSync - allocBeforeSync) / (1024.0 * 1024.0);

            getLogger().info(String.format(Locale.ROOT,
                    "[ChunkBench] [%s] SYNC_LOAD: %d chunks (preloaded=%d) in %.1f ms (%.1f chunks/s, %.3f ms/chunk) | GC: %d (%d ms) | Alloc: %.1f MB",
                    label, syncLoaded, syncPreloaded, syncMs, syncChunksPerSec, syncMs / syncLoaded,
                    syncGcCount, syncGcMs, syncAllocMb));

            // Write JSON report
            String json = String.format(Locale.ROOT,
                    "{\n"
                    + "  \"label\": \"%s\",\n"
                    + "  \"async_chunks\": %d,\n"
                    + "  \"async_preloaded\": %d,\n"
                    + "  \"async_ms\": %.2f,\n"
                    + "  \"async_chunks_per_sec\": %.2f,\n"
                    + "  \"async_gc_count\": %d,\n"
                    + "  \"async_gc_ms\": %d,\n"
                    + "  \"async_alloc_mb\": %.2f,\n"
                    + "  \"async_ticks\": %d,\n"
                    + "  \"async_max_tick_ms\": %.2f,\n"
                    + "  \"packet_chunks\": %d,\n"
                    + "  \"packet_mb\": %.3f,\n"
                    + "  \"packet_ms\": %.2f,\n"
                    + "  \"packet_chunks_per_sec\": %.2f,\n"
                    + "  \"sync_chunks\": %d,\n"
                    + "  \"sync_preloaded\": %d,\n"
                    + "  \"sync_ms\": %.2f,\n"
                    + "  \"sync_chunks_per_sec\": %.2f,\n"
                    + "  \"sync_ms_per_chunk\": %.4f,\n"
                    + "  \"sync_gc_count\": %d,\n"
                    + "  \"sync_gc_ms\": %d,\n"
                    + "  \"sync_alloc_mb\": %.2f\n"
                    + "}\n",
                    label, loadedVerified, asyncPreloaded, asyncMs, asyncChunksPerSec,
                    asyncGcCount, asyncGcMs, asyncAllocMb, ticksDuringLoad.get(), asyncMaxTickMs,
                    loadedChunks.size(), pktMb, pktMs, pktChunksPerSec,
                    syncLoaded, syncPreloaded, syncMs, syncChunksPerSec, syncMs / Math.max(1, syncLoaded),
                    syncGcCount, syncGcMs, syncAllocMb);

            try {
                Path outPath = Path.of(outFile);
                if (outPath.getParent() != null) {
                    Files.createDirectories(outPath.getParent());
                }
                Files.writeString(outPath, json, StandardCharsets.UTF_8);
                getLogger().info("[ChunkBench] Wrote benchmark report to " + outPath.toAbsolutePath());
            } catch (IOException e) {
                getLogger().severe("[ChunkBench] Failed writing report: " + e);
            }

            Bukkit.shutdown();
        }));
    }

    private void runBurst(ServerLevel level, ServerChunkCache chunkSource) {
        String label = System.getProperty("bench.label", "burst");
        System.gc();
        try { Thread.sleep(150); } catch (InterruptedException ignored) {}

        // 1. Raw parallel Anvil (.mca -> inflate -> NBT -> SerializableChunkData with 24 PalettedContainers + block counts)
        //    Uses Region B (625 chunks) + Region A (1,681 chunks) = 1,681 chunks directly through ChunkMap's SimpleRegionStorage.read()
        int rawCount = (2 * ASYNC_RADIUS + 1) * (2 * ASYNC_RADIUS + 1);
        List<ChunkPos> positions = new ArrayList<>(rawCount);
        for (int cx = ASYNC_CENTER_X - ASYNC_RADIUS; cx <= ASYNC_CENTER_X + ASYNC_RADIUS; cx++) {
            for (int cz = ASYNC_CENTER_Z - ASYNC_RADIUS; cz <= ASYNC_CENTER_Z + ASYNC_RADIUS; cz++) {
                positions.add(new ChunkPos(cx, cz));
            }
        }

        GcSnapshot gcRaw0 = GcSnapshot.capture();
        long allocRaw0 = totalAllocatedBytes();
        long rawT0 = System.nanoTime();
        List<CompletableFuture<net.minecraft.world.level.chunk.storage.SerializableChunkData>> rawFutures = new ArrayList<>(rawCount);
        var containerFactory = level.palettedContainerFactory();
        for (ChunkPos pos : positions) {
            rawFutures.add(chunkSource.chunkMap.read(pos).thenApply(opt ->
                    opt.map(tag -> net.minecraft.world.level.chunk.storage.SerializableChunkData.parse(level, containerFactory, tag)).orElse(null)));
        }
        CompletableFuture.allOf(rawFutures.toArray(new CompletableFuture[0])).join();
        long rawT1 = System.nanoTime();
        GcSnapshot gcRaw1 = GcSnapshot.capture();
        long allocRaw1 = totalAllocatedBytes();

        int rawNonNull = 0;
        for (var f : rawFutures) {
            if (f.join() != null) rawNonNull++;
        }
        double rawMs = (rawT1 - rawT0) / 1e6;
        getLogger().info(String.format(Locale.ROOT,
                "[ChunkBench] [%s] RAW_ANVIL_DESERIALIZE: %d chunks in %.1f ms (%.1f chunks/s) | GC: %d (%d ms) | Alloc: %.1f MB",
                label, rawNonNull, rawMs, rawNonNull / (rawMs / 1000.0),
                gcRaw1.count - gcRaw0.count, gcRaw1.timeMs - gcRaw0.timeMs,
                Math.max(0L, allocRaw1 - allocRaw0) / (1024.0 * 1024.0)));

        // 2. Full-pipeline unthrottled burst load to ChunkStatus.FULL (no 50ms tick sleeps - drains pollTask continuously)
        System.gc();
        try { Thread.sleep(150); } catch (InterruptedException ignored) {}

        GcSnapshot gcBurst0 = GcSnapshot.capture();
        long allocBurst0 = totalAllocatedBytes();
        long burstT0 = System.nanoTime();
        CompletableFuture<?> burstFuture = chunkSource.addTicketAndLoadWithRadius(
                TicketType.FORCED, new ChunkPos(ASYNC_CENTER_X, ASYNC_CENTER_Z), ASYNC_RADIUS);
        while (!burstFuture.isDone()) {
            if (!chunkSource.pollTask()) {
                Thread.onSpinWait();
            }
        }
        burstFuture.join();
        long burstT1 = System.nanoTime();
        GcSnapshot gcBurst1 = GcSnapshot.capture();
        long allocBurst1 = totalAllocatedBytes();

        int burstVerified = 0;
        for (ChunkPos pos : positions) {
            if (chunkSource.getChunkNow(pos.x(), pos.z()) != null) burstVerified++;
        }
        double burstMs = (burstT1 - burstT0) / 1e6;
        getLogger().info(String.format(Locale.ROOT,
                "[ChunkBench] [%s] FULL_BURST_LOAD: %d chunks to FULL in %.1f ms (%.1f chunks/s) | GC: %d (%d ms) | Alloc: %.1f MB",
                label, burstVerified, burstMs, burstVerified / (burstMs / 1000.0),
                gcBurst1.count - gcBurst0.count, gcBurst1.timeMs - gcBurst0.timeMs,
                Math.max(0L, allocBurst1 - allocBurst0) / (1024.0 * 1024.0)));

        Bukkit.shutdown();
    }

    private void runWorldgenBench(ServerLevel level, ServerChunkCache chunkSource) {
        String label = System.getProperty("bench.label", "worldgen");
        String outFile = System.getProperty("bench.out", "");
        int centerX = Integer.getInteger("bench.wgCenterX", 120);
        int centerZ = Integer.getInteger("bench.wgCenterZ", 120);
        int radius = Integer.getInteger("bench.wgRadius", 16); // 33x33 = 1,089 chunks
        int warmupRadius = Integer.getInteger("bench.wgWarmupRadius", 0);
        int totalChunks = (2 * radius + 1) * (2 * radius + 1);

        if (warmupRadius > 0) {
            // Choose a disjoint warmup region so measured region starts 100% ungenerated (preloaded=0)
            int minSep = radius + warmupRadius + 32;
            int wx = (Math.abs(centerX) >= minSep || Math.abs(centerZ) >= minSep) ? 0 : centerX + minSep + 32;
            int wz = (Math.abs(centerX) >= minSep || Math.abs(centerZ) >= minSep) ? 0 : centerZ + minSep + 32;
            int warmChunks = (2 * warmupRadius + 1) * (2 * warmupRadius + 1);
            long wt0 = System.nanoTime();
            CompletableFuture<?> wf = loadSquare(chunkSource, wx, wz, warmupRadius);
            drainFuture(chunkSource, wf);
            wf.join();
            removeSquareTickets(chunkSource, wx, wz, warmupRadius);
            // Flush warmup unloads + async region saves BEFORE starting the timed measured window
            chunkSource.tick(() -> true, false);
            while (chunkSource.pollTask()) {}
            chunkSource.chunkMap.synchronize(false).join();
            double warmSec = (System.nanoTime() - wt0) / 1e9;
            getLogger().info(String.format(Locale.ROOT,
                    "[ChunkBench] [%s] WARMUP: %d chunks (r=%d at %d,%d) in %.3fs (%.1f chunks/s)",
                    label, warmChunks, warmupRadius, wx, wz, warmSec, warmChunks / Math.max(1e-6, warmSec)));
        }

        int preloaded = 0;
        for (int cx = centerX - radius; cx <= centerX + radius; cx++) {
            for (int cz = centerZ - radius; cz <= centerZ + radius; cz++) {
                if (chunkSource.getChunkNow(cx, cz) != null) {
                    preloaded++;
                }
            }
        }

        System.gc();
        try { Thread.sleep(150); } catch (InterruptedException ignored) {}

        GcSnapshot gc0 = GcSnapshot.capture();
        long alloc0 = totalAllocatedBytes();
        long cpu0 = totalCpuNanos();
        long procCpu0 = processCpuNanos();
        long t0 = System.nanoTime();
        CompletableFuture<?> f = loadSquare(chunkSource, centerX, centerZ, radius);
        drainFuture(chunkSource, f);
        f.join();
        long t1 = System.nanoTime();
        long procCpu1 = processCpuNanos();
        long cpu1 = totalCpuNanos();
        GcSnapshot gc1 = GcSnapshot.capture();
        long alloc1 = totalAllocatedBytes();

        int verified = 0;
        for (int cx = centerX - radius; cx <= centerX + radius; cx++) {
            for (int cz = centerZ - radius; cz <= centerZ + radius; cz++) {
                if (chunkSource.getChunkNow(cx, cz) != null) {
                    verified++;
                }
            }
        }

        if (verified != totalChunks || preloaded != 0) {
            getLogger().severe("Invalid worldgen run: " + verified + "/" + totalChunks + " FULL, " + preloaded + " preloaded");
            Bukkit.shutdown();
            return;
        }
        double sec = (t1 - t0) / 1e9;
        double cpuSec = Math.max(0L, cpu1 - cpu0) / 1e9;
        double procCpuSec = Math.max(0L, procCpu1 - procCpu0) / 1e9;
        double cps = verified / sec;
        long gcCount = gc1.count - gc0.count;
        long gcMs = gc1.timeMs - gc0.timeMs;
        double allocMb = Math.max(0L, alloc1 - alloc0) / (1024.0 * 1024.0);
        double allocKbPerChunk = (allocMb * 1024.0) / Math.max(1, verified);

        getLogger().info(String.format(Locale.ROOT,
                "[ChunkBench] [%s] WORLDGEN: %d/%d chunks (preloaded=%d, seed=%d) in %.3fs (%.1f chunks/s) | CPU: %.2fs (%.2fx) | ProcCPU: %.2fs (%.2fx) | GC: %d (%d ms) | Alloc: %.1f MB (%.1f KB/chunk)",
                label, verified, totalChunks, preloaded, level.getSeed(), sec, cps,
                cpuSec, cpuSec / Math.max(1e-6, sec), procCpuSec, procCpuSec / Math.max(1e-6, sec),
                gcCount, gcMs, allocMb, allocKbPerChunk));

        if (!outFile.isEmpty()) {
            String json = String.format(Locale.ROOT,
                    "{\n"
                    + "  \"label\": \"%s\",\n"
                    + "  \"seed\": %d,\n"
                    + "  \"center_x\": %d,\n"
                    + "  \"center_z\": %d,\n"
                    + "  \"radius\": %d,\n"
                    + "  \"warmup_radius\": %d,\n"
                    + "  \"chunks\": %d,\n"
                    + "  \"preloaded\": %d,\n"
                    + "  \"wall_sec\": %.4f,\n"
                    + "  \"chunks_per_sec\": %.2f,\n"
                    + "  \"cpu_sec\": %.4f,\n"
                    + "  \"parallelism\": %.3f,\n"
                    + "  \"process_cpu_sec\": %.4f,\n"
                    + "  \"process_parallelism\": %.3f,\n"
                    + "  \"gc_count\": %d,\n"
                    + "  \"gc_ms\": %d,\n"
                    + "  \"alloc_mb\": %.2f,\n"
                    + "  \"alloc_kb_per_chunk\": %.2f\n"
                    + "}\n",
                    label, level.getSeed(), centerX, centerZ, radius, warmupRadius, verified, preloaded,
                    sec, cps, cpuSec, cpuSec / Math.max(1e-6, sec),
                    procCpuSec, procCpuSec / Math.max(1e-6, sec),
                    gcCount, gcMs, allocMb, allocKbPerChunk);
            try {
                Path outPath = Path.of(outFile);
                if (outPath.getParent() != null) {
                    Files.createDirectories(outPath.getParent());
                }
                Files.writeString(outPath, json, StandardCharsets.UTF_8);
            } catch (IOException e) {
                getLogger().severe("[ChunkBench] Failed writing worldgen report: " + e);
            }
        }
        Bukkit.shutdown();
    }

    private static CompletableFuture<?> loadSquare(ServerChunkCache cache, int centerX, int centerZ, int radius) {
        List<CompletableFuture<?>> futures = new ArrayList<>();
        int tileRadius = Math.min(32, radius);
        for (ChunkPos center : tileCenters(centerX, centerZ, radius)) {
            futures.add(cache.addTicketAndLoadWithRadius(TicketType.FORCED, center, tileRadius));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    private static void removeSquareTickets(ServerChunkCache cache, int centerX, int centerZ, int radius) {
        for (ChunkPos center : tileCenters(centerX, centerZ, radius)) {
            cache.removeTicketWithRadius(TicketType.FORCED, center, Math.min(32, radius));
        }
    }

    // Use the same clipped last row/column for acquisition and release, including radii 33..47.
    private static List<ChunkPos> tileCenters(int centerX, int centerZ, int radius) {
        int offset = Math.max(0, radius - 32);
        List<ChunkPos> centers = new ArrayList<>();
        for (int x = -offset; ; x = Math.min(x + 65, offset)) {
            for (int z = -offset; ; z = Math.min(z + 65, offset)) {
                centers.add(new ChunkPos(centerX + x, centerZ + z));
                if (z == offset) break;
            }
            if (x == offset) break;
        }
        return centers;
    }

    private static void drainFuture(ServerChunkCache chunkSource, CompletableFuture<?> f) {
        final Thread waiter = Thread.currentThread();
        f.whenComplete((v, ex) -> java.util.concurrent.locks.LockSupport.unpark(waiter));
        final boolean multiCore = Runtime.getRuntime().availableProcessors() > 1;
        int idle = 0;
        while (!f.isDone()) {
            if (chunkSource.pollTask()) {
                idle = 0;
            } else if (multiCore) {
                if (++idle < 16) {
                    Thread.onSpinWait();
                } else {
                    java.util.concurrent.locks.LockSupport.parkNanos(idle < 64 ? 50_000L : 200_000L);
                }
            } else {
                // On 1-vCPU hosts, avoid busy-spinning or 20kHz wakeups that steal CPU from Worker-Main-1
                ++idle;
                java.util.concurrent.locks.LockSupport.parkNanos(idle < 4 ? 250_000L : 1_000_000L);
            }
        }
    }

    private void runWorldgenParity(ServerLevel level, ServerChunkCache chunkSource) {
        String outFile = System.getProperty("bench.parityOut", "wg_parity_hashes.txt");
        int centerX = Integer.getInteger("bench.wgCenterX", 120);
        int centerZ = Integer.getInteger("bench.wgCenterZ", 120);
        int radius = Integer.getInteger("bench.wgRadius", 12); // 25x25 = 625 chunks (61.44M blocks)
        getLogger().info("[ChunkBench] Running Fresh Worldgen 1:1 Parity Verification (seed=" + level.getSeed()
                + ", center=(" + centerX + "," + centerZ + "), radius=" + radius + ")...");
        level.getServer().tickRateManager().setFrozen(true);

        CompletableFuture<?> future = loadSquare(chunkSource, centerX, centerZ, radius);
        drainFuture(chunkSource, future);
        future.join();
        // Drain any remaining main thread tasks after all chunks reach FULL
        while (chunkSource.pollTask()) {}

        try {
            ParityResult result = verifyRegionParity(level, chunkSource, centerX, centerZ, radius, Path.of(outFile));
            getLogger().info("[ChunkBench] WG-PARITY verified " + result.chunks + " chunks (" + result.blocks + " blocks) | "
                    + "BLOCKS=" + result.blocksSha + " BIOMES=" + result.biomesSha
                    + " HEIGHTMAPS=" + result.heightmapsSha + " LIGHT=" + result.lightSha
                    + " BE=" + result.beSha + " STRUCT=" + result.structSha
                    + " PKT=" + result.pktSha + " MASTER_SHA256=" + result.masterSha);
            getLogger().info("[ChunkBench] WG-PARITY entities=" + result.entityCounts);
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] WG-PARITY error: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    private static void generateSequentially(ServerChunkCache cache, int centerX, int centerZ, int radius) {
        boolean orderFeatures = Boolean.getBoolean("bench.orderedFeatures") || Boolean.getBoolean("bench.sequentialCompat");
        for (int cx = centerX - radius; cx <= centerX + radius; cx++) {
            for (int cz = centerZ - radius; cz <= centerZ + radius; cz++) {
                if (orderFeatures) {
                    // Each FULL request races up to nine decorators. Request only the newly
                    // exposed part of its 3x3 neighborhood, in Spigot's X-then-Z order.
                    int fromX = cx == centerX - radius ? cx - 1 : cx + 1;
                    int fromZ = cz == centerZ - radius ? cz - 1 : cz + 1;
                    for (int x = fromX; x <= cx + 1; x++) {
                        for (int z = fromZ; z <= cz + 1; z++) {
                            cache.getChunk(x, z, ChunkStatus.FEATURES, true);
                        }
                    }
                }
                cache.getChunk(cx, cz, ChunkStatus.FULL, true);
            }
        }
        while (cache.pollTask()) {}
    }

    private void runWorldgenParityExact(ServerLevel level, ServerChunkCache chunkSource) {
        String outFile = System.getProperty("bench.parityOut", "wg_parity_exact.txt");
        int centerX = Integer.getInteger("bench.wgCenterX", 120);
        int centerZ = Integer.getInteger("bench.wgCenterZ", 120);
        int radius = Integer.getInteger("bench.wgRadius", 7); // 15x15 = 225 chunks (22.1M blocks)
        getLogger().info("[ChunkBench] Running Sequential Exact 1:1 Parity (seed=" + level.getSeed()
                + ", center=(" + centerX + "," + centerZ + "), radius=" + radius + ")...");
        level.getServer().tickRateManager().setFrozen(true);

        // An optional outer ring gives every measured chunk fully generated light neighbors.
        int halo = Integer.getInteger("bench.parityHalo", 0);
        if (halo < 0 || halo > 32) throw new IllegalArgumentException("Invalid parity halo: " + halo);
        generateSequentially(chunkSource, centerX, centerZ, radius + halo);

        try {
            if (Boolean.getBoolean("bench.frozenReload")) awaitRegionLight(level, centerX, centerZ, radius);
            ParityResult result = verifyRegionParity(level, chunkSource, centerX, centerZ, radius, Path.of(outFile));
            getLogger().info("[ChunkBench] WG-PARITY-EXACT verified " + result.chunks + " chunks (" + result.blocks + " blocks) | "
                    + "BLOCKS=" + result.blocksSha + " BIOMES=" + result.biomesSha
                    + " HEIGHTMAPS=" + result.heightmapsSha + " LIGHT=" + result.lightSha
                    + " BE=" + result.beSha + " STRUCT=" + result.structSha
                    + " PKT=" + result.pktSha + " MASTER_SHA256=" + result.masterSha);
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] WG-PARITY-EXACT error: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    private void runTerrainParity(ServerLevel level, ServerChunkCache chunkSource) {
        String outFile = System.getProperty("bench.parityOut", "terrain_parity.txt");
        int centerX = Integer.getInteger("bench.wgCenterX", 120);
        int centerZ = Integer.getInteger("bench.wgCenterZ", 120);
        int radius = Integer.getInteger("bench.wgRadius", 10); // 21x21 = 441 chunks (43.35M blocks)
        getLogger().info("[ChunkBench] Running Parallel TERRAIN 1:1 Parity (seed=" + level.getSeed()
                + ", center=(" + centerX + "," + centerZ + "), radius=" + radius + ")...");
        level.getServer().tickRateManager().setFrozen(true);

        net.minecraft.world.level.chunk.status.ChunkStatus terrainStatus = terrainParityStatus();
        // Generate all chunks to TERRAIN (26.3+) / SURFACE (26.2) in parallel using ChunkMap scheduling, then verify every block/biome/heightmap/structure
        List<CompletableFuture<?>> futures = new ArrayList<>();
        for (int cx = centerX - radius; cx <= centerX + radius; cx++) {
            for (int cz = centerZ - radius; cz <= centerZ + radius; cz++) {
                futures.add(chunkSource.getChunkFuture(cx, cz, terrainStatus, true));
            }
        }
        CompletableFuture<?> all = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        while (!all.isDone()) {
            if (!chunkSource.pollTask()) Thread.onSpinWait();
        }
        all.join();

        try {
            MessageDigest blocksDigest = MessageDigest.getInstance("SHA-256");
            MessageDigest biomesDigest = MessageDigest.getInstance("SHA-256");
            MessageDigest hmDigest = MessageDigest.getInstance("SHA-256");
            BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
            ByteBuffer intBuf = ByteBuffer.allocate(8);
            int minY = level.getMinY();
            int maxY = level.getMaxY() + 1;
            int minQy = minY >> 2;
            int maxQy = maxY >> 2;
            long totalBlocks = 0;
            int totalChunks = 0;
            for (int cx = centerX - radius; cx <= centerX + radius; cx++) {
                for (int cz = centerZ - radius; cz <= centerZ + radius; cz++) {
                    var chunk = chunkSource.getChunk(cx, cz, terrainStatus, false);
                    if (chunk == null) throw new IllegalStateException("Missing TERRAIN chunk " + cx + "," + cz);
                    int baseX = cx << 4, baseZ = cz << 4;
                    for (int y = minY; y < maxY; y++) {
                        for (int lz = 0; lz < 16; lz++) {
                            for (int lx = 0; lx < 16; lx++) {
                                mpos.set(baseX + lx, y, baseZ + lz);
                                int id = Block.getId(chunk.getBlockState(mpos));
                                intBuf.clear();
                                intBuf.putInt(id);
                                blocksDigest.update(intBuf.array(), 0, 4);
                                totalBlocks++;
                            }
                        }
                    }
                    for (int qy = minQy; qy < maxQy; qy++) {
                        for (int qz = 0; qz < 4; qz++) {
                            for (int qx = 0; qx < 4; qx++) {
                                biomesDigest.update(getChunkBiomeAtQuart(chunk, qx, qy, qz).getRegisteredName().getBytes(StandardCharsets.UTF_8));
                                biomesDigest.update((byte) 0);
                            }
                        }
                    }
                    for (Heightmap.Types type : Heightmap.Types.values()) {
                        if (chunk.hasPrimedHeightmap(type)) {
                            hmDigest.update(type.name().getBytes(StandardCharsets.UTF_8));
                            for (long l : chunk.getOrCreateHeightmapUnprimed(type).getRawData()) {
                                intBuf.clear(); intBuf.putLong(l);
                                hmDigest.update(intBuf.array(), 0, 8);
                            }
                        }
                    }
                    totalChunks++;
                }
            }
            HexFormat hf = HexFormat.of();
            String summary = "CHUNKS=" + totalChunks + "\nBLOCKS=" + hf.formatHex(blocksDigest.digest())
                    + "\nBIOMES=" + hf.formatHex(biomesDigest.digest())
                    + "\nHEIGHTMAPS=" + hf.formatHex(hmDigest.digest()) + "\n";
            Path outPath = Path.of(outFile);
            if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
            Files.writeString(outPath, summary, StandardCharsets.UTF_8);
            getLogger().info("[ChunkBench] TERRAIN-PARITY (" + totalChunks + " chunks, " + totalBlocks + " blocks):\n" + summary);
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] TERRAIN-PARITY error: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    private record ParityResult(int chunks, long blocks, String blocksSha, String biomesSha, String heightmapsSha,
                                String lightSha, String beSha, String structSha, String pktSha, String masterSha,
                                Map<String, Integer> entityCounts) {}

    private ParityResult verifyRegionParity(ServerLevel level, ServerChunkCache chunkSource,
                                            int centerX, int centerZ, int radius, Path outPath) throws Exception {
        MessageDigest masterDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest blocksDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest biomesDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest heightmapsDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest lightDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest beDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest structDigest = MessageDigest.getInstance("SHA-256");
        MessageDigest pktDigest = MessageDigest.getInstance("SHA-256");

        LevelLightEngine lightEngine = chunkSource.getLightEngine();
        ByteBuf rawBuf = Unpooled.buffer(65536);
        RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        ByteBuffer intBuf = ByteBuffer.allocate(8);
        int minY = level.getMinY();
        int maxY = level.getMaxY() + 1;
        int minLightSec = lightEngine.getMinLightSection();
        int maxLightSec = lightEngine.getMaxLightSection();
        var structReg = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);

        if (outPath.getParent() != null) {
            Files.createDirectories(outPath.getParent());
        }

        int totalChunks = 0;
        long totalBlocks = 0;
        Map<String, Integer> entityCounts = new TreeMap<>();

        try (BufferedWriter w = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)) {
            for (int cx = centerX - radius; cx <= centerX + radius; cx++) {
                for (int cz = centerZ - radius; cz <= centerZ + radius; cz++) {
                    LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                    if (chunk == null) {
                        throw new IllegalStateException("Chunk missing during wg-parity check: " + cx + "," + cz);
                    }
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    MessageDigest cBlocks = MessageDigest.getInstance("SHA-256");
                    MessageDigest cLight = MessageDigest.getInstance("SHA-256");

                    // 1. Every block state in chunk
                    int baseX = cx << 4;
                    int baseZ = cz << 4;
                    for (int y = minY; y < maxY; y++) {
                        for (int lz = 0; lz < 16; lz++) {
                            for (int lx = 0; lx < 16; lx++) {
                                mpos.set(baseX + lx, y, baseZ + lz);
                                BlockState state = chunk.getBlockState(mpos);
                                int id = Block.getId(state);
                                intBuf.clear();
                                intBuf.putInt(id);
                                byte[] arr = intBuf.array();
                                md.update(arr, 0, 4);
                                cBlocks.update(arr, 0, 4);
                                blocksDigest.update(arr, 0, 4);
                                totalBlocks++;
                            }
                        }
                    }

                    // 2. Every biome quart entry
                    int minQy = minY >> 2;
                    int maxQy = maxY >> 2;
                    for (int qy = minQy; qy < maxQy; qy++) {
                        for (int qz = 0; qz < 4; qz++) {
                            for (int qx = 0; qx < 4; qx++) {
                                Holder<Biome> biome = getChunkBiomeAtQuart(chunk, qx, qy, qz);
                                byte[] keyBytes = biome.getRegisteredName().getBytes(StandardCharsets.UTF_8);
                                md.update(keyBytes);
                                md.update((byte) 0);
                                biomesDigest.update(keyBytes);
                                biomesDigest.update((byte) 0);
                            }
                        }
                    }

                    // 3. All Heightmaps
                    for (Heightmap.Types type : Heightmap.Types.values()) {
                        if (chunk.hasPrimedHeightmap(type)) {
                            byte[] nb = type.name().getBytes(StandardCharsets.UTF_8);
                            md.update(nb);
                            heightmapsDigest.update(nb);
                            long[] raw = chunk.getOrCreateHeightmapUnprimed(type).getRawData();
                            for (long l : raw) {
                                intBuf.clear();
                                intBuf.putLong(l);
                                byte[] arr = intBuf.array();
                                md.update(arr, 0, 8);
                                heightmapsDigest.update(arr, 0, 8);
                            }
                        }
                    }

                    // 4. Read copies. getData() on a uniform layer changes its empty packet mask.
                    ChunkPos cp = chunk.getPos();
                    for (int sy = minLightSec; sy < maxLightSec; sy++) {
                        SectionPos sp = SectionPos.of(cp, sy);
                        DataLayer blockLight = lightEngine.getLayerListener(LightLayer.BLOCK).getDataLayerData(sp);
                        DataLayer skyLight = lightEngine.getLayerListener(LightLayer.SKY).getDataLayerData(sp);
                        byte hb = (byte) (blockLight != null ? 1 : 0);
                        md.update(hb); cLight.update(hb); lightDigest.update(hb);
                        if (blockLight != null) {
                            byte[] d = blockLight.copy().getData();
                            md.update(d); cLight.update(d); lightDigest.update(d);
                        }
                        byte hs = (byte) (skyLight != null ? 1 : 0);
                        md.update(hs); cLight.update(hs); lightDigest.update(hs);
                        if (skyLight != null) {
                            byte[] d = skyLight.copy().getData();
                            md.update(d); cLight.update(d); lightDigest.update(d);
                        }
                    }

                    // 5. All BlockEntities (sorted by position)
                    List<BlockPos> bePositions = new ArrayList<>(chunk.getBlockEntitiesPos());
                    bePositions.sort(Comparator.comparingLong(BlockPos::asLong));
                    for (BlockPos bp : bePositions) {
                        BlockEntity be = chunk.getBlockEntity(bp);
                        if (be != null) {
                            CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                            byte[] tb = tag.toString().getBytes(StandardCharsets.UTF_8);
                            md.update(tb); md.update((byte) '\n');
                            beDigest.update(tb); beDigest.update((byte) '\n');
                        }
                    }

                    // 6. Chunk metadata, structure starts & structure references
                    byte lc = (byte) (chunk.isLightCorrect() ? 1 : 0);
                    md.update(lc);
                    lightDigest.update(lc);
                    byte[] ps = chunk.getPersistedStatus().getName().getBytes(StandardCharsets.UTF_8);
                    md.update(ps);

                    Map<String, String> structSummary = new TreeMap<>();
                    for (Map.Entry<Structure, StructureStart> e : chunk.getAllStarts().entrySet()) {
                        var key = structReg.getKey(e.getKey());
                        String kStr = key != null ? key.toString() : e.getKey().getClass().getName();
                        StructureStart st = e.getValue();
                        StringBuilder sb = new StringBuilder();
                        sb.append(st.getPieces().size()).append(':').append(st.getBoundingBox());
                        for (StructurePiece piece : st.getPieces()) {
                            BoundingBox bb = piece.getBoundingBox();
                            sb.append('[').append(bb.minX()).append(',').append(bb.minY()).append(',').append(bb.minZ())
                              .append("..").append(bb.maxX()).append(',').append(bb.maxY()).append(',').append(bb.maxZ()).append(']');
                        }
                        structSummary.put(kStr, sb.toString());
                    }
                    byte[] ssBytes = structSummary.toString().getBytes(StandardCharsets.UTF_8);
                    md.update(ssBytes);
                    structDigest.update(ssBytes);

                    Map<String, String> refSummary = new TreeMap<>();
                    for (var e : chunk.getAllReferences().entrySet()) {
                        var key = structReg.getKey(e.getKey());
                        String kStr = key != null ? key.toString() : e.getKey().getClass().getName();
                        long[] refs = e.getValue().toLongArray();
                        Arrays.sort(refs);
                        refSummary.put(kStr, Arrays.toString(refs));
                    }
                    byte[] rsBytes = refSummary.toString().getBytes(StandardCharsets.UTF_8);
                    md.update(rsBytes);
                    structDigest.update(rsBytes);

                    // 7. Exact chunk & light packet payload
                    ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null);
                    var cData = chunkDataOf(pkt);
                    Map<Heightmap.Types, long[]> pktHms = cData.getHeightmaps();
                    for (Heightmap.Types ht : Heightmap.Types.values()) {
                        long[] vals = pktHms.get(ht);
                        if (vals != null) {
                            byte[] nb = ht.name().getBytes(StandardCharsets.UTF_8);
                            md.update(nb); pktDigest.update(nb);
                            for (long v : vals) {
                                intBuf.clear();
                                intBuf.putLong(v);
                                byte[] arr = intBuf.array();
                                md.update(arr, 0, 8); pktDigest.update(arr, 0, 8);
                            }
                        }
                    }
                    var secBuf = cData.getReadBuffer();
                    byte[] secBytes = new byte[secBuf.readableBytes()];
                    secBuf.readBytes(secBytes);
                    md.update(secBytes); pktDigest.update(secBytes);
                    rawBuf.clear();
                    encodeLightData(regBuf, lightDataOf(pkt));
                    byte[] lightBytes = new byte[rawBuf.readableBytes()];
                    rawBuf.readBytes(lightBytes);
                    md.update(lightBytes); pktDigest.update(lightBytes);

                    // Count entities inside chunk
                    AABB chunkBox = new AABB(baseX, minY, baseZ, baseX + 16, maxY, baseZ + 16);
                    for (Entity ent : level.getEntities((Entity) null, chunkBox, e -> true)) {
                        String ename = ent.getType().toShortString();
                        entityCounts.merge(ename, 1, Integer::sum);
                    }

                    byte[] digest = md.digest();
                    String hex = HexFormat.of().formatHex(digest);
                    String bHex = HexFormat.of().formatHex(cBlocks.digest()).substring(0, 12);
                    String lHex = HexFormat.of().formatHex(cLight.digest()).substring(0, 12);
                    w.write(cx + "," + cz + "=" + hex + " blk=" + bHex + " lgt=" + lHex);
                    w.newLine();
                    masterDigest.update(digest);
                    totalChunks++;
                }
            }
            HexFormat hf = HexFormat.of();
            String blocksSha = hf.formatHex(blocksDigest.digest());
            String biomesSha = hf.formatHex(biomesDigest.digest());
            String heightmapsSha = hf.formatHex(heightmapsDigest.digest());
            String lightSha = hf.formatHex(lightDigest.digest());
            String beSha = hf.formatHex(beDigest.digest());
            String structSha = hf.formatHex(structDigest.digest());
            String pktSha = hf.formatHex(pktDigest.digest());
            String masterSha = hf.formatHex(masterDigest.digest());
            w.write("BLOCKS=" + blocksSha); w.newLine();
            w.write("BIOMES=" + biomesSha); w.newLine();
            w.write("HEIGHTMAPS=" + heightmapsSha); w.newLine();
            w.write("LIGHT=" + lightSha); w.newLine();
            w.write("BLOCKENTITIES=" + beSha); w.newLine();
            w.write("STRUCTURES=" + structSha); w.newLine();
            w.write("PACKETS=" + pktSha); w.newLine();
            w.write("ENTITIES=" + entityCounts); w.newLine();
            w.write("MASTER=" + masterSha); w.newLine();
            rawBuf.release();
            return new ParityResult(totalChunks, totalBlocks, blocksSha, biomesSha, heightmapsSha,
                    lightSha, beSha, structSha, pktSha, masterSha, entityCounts);
        }
    }

    // Vanilla decorators can write into the next chunk. Even with one worker, the order
    // depends on which terrain futures finish first. Replay only coordinates, never blocks.
    private static void replayDecorations(ServerChunkCache cache, Path trace, int cx, int cz, int radius,
                                          List<ChunkPos> actual) throws IOException {
        int reach = radius + 1;
        java.util.Set<ChunkPos> seen = new java.util.HashSet<>();
        List<ChunkPos> order = new ArrayList<>();
        for (String line : Files.readAllLines(trace, StandardCharsets.UTF_8)) {
            String[] fields = line.split(",", -1);
            if (fields.length != 2) throw new IOException("Invalid decoration coordinate: " + line);
            ChunkPos pos = new ChunkPos(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]));
            if (Math.abs((long) pos.x() - cx) > reach || Math.abs((long) pos.z() - cz) > reach || !seen.add(pos)) {
                throw new IOException("Unexpected or repeated decoration coordinate: " + line);
            }
            order.add(pos);
        }
        if (order.size() != (2 * reach + 1) * (2 * reach + 1)) throw new IOException("Incomplete decoration order");
        for (ChunkPos pos : order) {
            cache.getChunk(pos.x(), pos.z(), ChunkStatus.FEATURES, true);
        }
        if (!actual.equals(order)) throw new IOException("Server did not follow the recorded decoration order");
    }

    // A FULL generation future can finish before the Bukkit load callback runs.
    // Check each world and coordinate, so duplicates cannot mask a missing event.
    private static final class CompatEvents implements Listener {
        private final Map<String, Integer> loads = new TreeMap<>();
        private final Map<String, Integer> fresh = new TreeMap<>();
        private final Map<String, Integer> populations = new TreeMap<>();

        private static String key(String world, int x, int z) {
            return world + "/" + x + "," + z;
        }

        @EventHandler public void onChunkLoad(ChunkLoadEvent event) {
            String world = event.getWorld().getName();
            if (!world.startsWith("compat_")) return;
            var chunk = event.getChunk();
            String id = key(world, chunk.getX(), chunk.getZ());
            loads.merge(id, 1, Integer::sum);
            if (event.isNewChunk()) fresh.merge(id, 1, Integer::sum);
        }

        @EventHandler public void onChunkPopulate(ChunkPopulateEvent event) {
            String world = event.getWorld().getName();
            if (!world.startsWith("compat_")) return;
            var chunk = event.getChunk();
            populations.merge(key(world, chunk.getX(), chunk.getZ()), 1, Integer::sum);
        }

        void verify(World world, int cx, int cz, int radius) {
            var cache = ((CraftWorld) world).getHandle().getChunkSource();
            var expected = new java.util.TreeSet<String>();
            for (int x = cx - radius; x <= cx + radius; x++) {
                for (int z = cz - radius; z <= cz + radius; z++) expected.add(key(world.getName(), x, z));
            }
            String prefix = world.getName() + "/";
            long deadline = System.nanoTime() + 10_000_000_000L;
            // Each new world also generates a spawn chunk outside the measured square.
            while (populations.keySet().stream().filter(k -> k.startsWith(prefix)).count() < expected.size() + 1
                    && System.nanoTime() < deadline) {
                if (!cache.pollTask()) java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
            }
            var spawn = loads.keySet().stream().filter(k -> k.startsWith(prefix) && !expected.contains(k)).toList();
            if (spawn.size() != 1) throw new AssertionError("Unexpected spawn callbacks in " + prefix + spawn);
            expected.addAll(spawn);
            for (String id : expected) {
                int load = loads.getOrDefault(id, 0);
                int created = fresh.getOrDefault(id, 0);
                int populate = populations.getOrDefault(id, 0);
                if (load != 1 || created != 1 || populate != 1) {
                    throw new AssertionError(id + " load=" + load + " new=" + created + " populate=" + populate);
                }
            }
        }
    }

    private void runPluginCompat() {
        String outFile = System.getProperty("bench.parityOut", "plugin_compat.txt");
        long seed = Long.getLong("bench.seed", 114862964781274189L);
        int radius = Integer.getInteger("bench.wgRadius", 4); // 9x9 = 81 chunks per test world

        var events = new CompatEvents();
        AtomicInteger hybridPopulatorCalls = new AtomicInteger();
        AtomicInteger customPopulatorCalls = new AtomicInteger();
        List<ChunkPos> decorationOrder = java.util.Collections.synchronizedList(new ArrayList<>());

        Bukkit.getPluginManager().registerEvents(events, this);

        try {
            // World 1: Hybrid vanilla worldgen + custom Bukkit BlockPopulator
            World hybridWorld = new WorldCreator("compat_hybrid")
                    .seed(seed)
                    .generator(new HybridTestGenerator(hybridPopulatorCalls, decorationOrder))
                    .createWorld();
            // World 2: Full custom Bukkit ChunkGenerator + BiomeProvider + BlockPopulator
            World customWorld = new WorldCreator("compat_custom")
                    .seed(seed)
                    .generator(new FullCustomTestGenerator(customPopulatorCalls))
                    .biomeProvider(new TestBiomeProvider())
                    .createWorld();

            if (hybridWorld == null || customWorld == null) {
                throw new IllegalStateException("Failed creating plugin-compat worlds");
            }

            ServerLevel hLevel = ((CraftWorld) hybridWorld).getHandle();
            ServerLevel cLevel = ((CraftWorld) customWorld).getHandle();
            hLevel.getServer().tickRateManager().setFrozen(true);

            int cx0 = 20, cz0 = 20;
            decorationOrder.clear(); // Exclude world creation and spawn.
            String replay = System.getProperty("bench.decorationOrder");
            if (replay != null) {
                if (Boolean.getBoolean("bench.sequentialCompat")) {
                    throw new IllegalArgumentException("Cannot combine sequential compatibility and order replay");
                }
                replayDecorations(hLevel.getChunkSource(), Path.of(replay), cx0, cz0, radius, decorationOrder);
            }
            for (ServerLevel world : List.of(hLevel, cLevel)) {
                ServerChunkCache cache = world.getChunkSource();
                if (Boolean.getBoolean("bench.sequentialCompat")) {
                    generateSequentially(cache, cx0, cz0, radius);
                } else {
                    CompletableFuture<?> loaded = loadSquare(cache, cx0, cz0, radius);
                    drainFuture(cache, loaded);
                    loaded.join();
                    while (cache.pollTask()) {}
                }
            }

            events.verify(hybridWorld, cx0, cz0, radius);
            events.verify(customWorld, cx0, cz0, radius);
            awaitRegionLight(hLevel, cx0, cz0, radius);
            awaitRegionLight(cLevel, cx0, cz0, radius);

            // Verify populator marker blocks actually placed in both worlds
            int hybridMarkers = 0, customMarkers = 0;
            MessageDigest pluginBlocks = MessageDigest.getInstance("SHA-256");
            int expected = (2 * radius + 1) * (2 * radius + 1);
            for (int cx = cx0 - radius; cx <= cx0 + radius; cx++) {
                for (int cz = cz0 - radius; cz <= cz0 + radius; cz++) {
                    if (hybridWorld.getBlockAt((cx << 4) + 7, 250, (cz << 4) + 7).getType() == Material.DIAMOND_BLOCK) {
                        hybridMarkers++;
                    }
                    // Include the randomized second marker, independently of neighboring vanilla writes.
                    Material extra = hybridWorld.getBlockAt((cx << 4) + 8, 250, (cz << 4) + 7).getType();
                    pluginBlocks.update((byte) (extra == Material.GOLD_BLOCK ? 1 : 0));
                    if (customWorld.getBlockAt((cx << 4) + 8, 80, (cz << 4) + 8).getType() == Material.EMERALD_BLOCK) {
                        customMarkers++;
                    }
                }
            }

            Path baseOut = Path.of(outFile);
            Path hybridHashPath = baseOut.resolveSibling(baseOut.getFileName() + ".compat_hybrid_parity.txt");
            Path customHashPath = baseOut.resolveSibling(baseOut.getFileName() + ".compat_custom_parity.txt");
            ParityResult hRes = verifyRegionParity(hLevel, hLevel.getChunkSource(), cx0, cz0, radius, hybridHashPath);
            ParityResult cRes = verifyRegionParity(cLevel, cLevel.getChunkSource(), cx0, cz0, radius, customHashPath);

            String summary = "HYBRID_MASTER=" + hRes.masterSha + "\n"
                    + "HYBRID_BLOCKS=" + hRes.blocksSha + "\n"
                    + "HYBRID_LIGHT=" + hRes.lightSha + "\n"
                    + "CUSTOM_MASTER=" + cRes.masterSha + "\n"
                    + "CUSTOM_BLOCKS=" + cRes.blocksSha + "\n"
                    + "CUSTOM_BIOMES=" + cRes.biomesSha + "\n"
                    + "CUSTOM_LIGHT=" + cRes.lightSha + "\n"
                    + "HYBRID_GOLD=" + HexFormat.of().formatHex(pluginBlocks.digest()) + "\n"
                    + "HYBRID_MARKERS=" + hybridMarkers + "/" + expected + "\n"
                    + "CUSTOM_MARKERS=" + customMarkers + "/" + expected + "\n"
                    + "EVENTS_LOAD=" + events.loads.size() + " NEW=" + events.fresh.size() + " POPULATE=" + events.populations.size() + "\n"
                    + "POPULATOR_CALLS_HYBRID=" + hybridPopulatorCalls.get() + " CUSTOM=" + customPopulatorCalls.get() + "\n";

            if (hybridMarkers != expected || customMarkers != expected) {
                throw new AssertionError("Marker mismatch: hybrid=" + hybridMarkers + " custom=" + customMarkers + " expected=" + expected);
            }

            if (baseOut.getParent() != null) Files.createDirectories(baseOut.getParent());
            Files.write(baseOut.resolveSibling(baseOut.getFileName() + ".decoration_order.txt"),
                    List.copyOf(decorationOrder).stream().map(p -> p.x() + "," + p.z()).toList(), StandardCharsets.UTF_8);
            Files.writeString(baseOut, summary, StandardCharsets.UTF_8);
            getLogger().info("[ChunkBench] PLUGIN-COMPAT:\n" + summary);
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] PLUGIN-COMPAT FAILED: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    private static final class HybridTestGenerator extends ChunkGenerator {
        private final AtomicInteger calls;
        private final List<ChunkPos> order;
        HybridTestGenerator(AtomicInteger calls, List<ChunkPos> order) {
            this.calls = calls;
            this.order = order;
        }
        @Override public boolean shouldGenerateNoise() { return true; }
        @Override public boolean shouldGenerateSurface() { return true; }
        @Override public boolean shouldGenerateCaves() { return true; }
        @Override public boolean shouldGenerateDecorations() { return true; }
        @Override public boolean shouldGenerateMobs() { return true; }
        @Override public boolean shouldGenerateStructures() { return true; }
        @Override public List<BlockPopulator> getDefaultPopulators(World world) {
            return List.of(new BlockPopulator() {
                @Override
                public void populate(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, LimitedRegion limitedRegion) {
                    calls.incrementAndGet();
                    order.add(new ChunkPos(chunkX, chunkZ));
                    int bx = (chunkX << 4) + 7;
                    int bz = (chunkZ << 4) + 7;
                    limitedRegion.setType(bx, 250, bz, Material.DIAMOND_BLOCK);
                    if (random.nextInt(3) == 0) {
                        limitedRegion.setType(bx + 1, 250, bz, Material.GOLD_BLOCK);
                    }
                }
            });
        }
    }

    private static final class FullCustomTestGenerator extends ChunkGenerator {
        private final AtomicInteger calls;
        FullCustomTestGenerator(AtomicInteger calls) { this.calls = calls; }
        @Override
        public void generateNoise(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int h = 60 + ((chunkX * 16 + x) ^ (chunkZ * 16 + z)) % 12;
                    for (int y = worldInfo.getMinHeight(); y < h; y++) {
                        chunkData.setBlock(x, y, z, y == worldInfo.getMinHeight() ? Material.BEDROCK : Material.STONE);
                    }
                }
            }
        }
        @Override
        public void generateSurface(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int h = 60 + ((chunkX * 16 + x) ^ (chunkZ * 16 + z)) % 12;
                    chunkData.setBlock(x, h, z, Material.GRASS_BLOCK);
                }
            }
        }
        @Override
        public List<BlockPopulator> getDefaultPopulators(World world) {
            return List.of(new BlockPopulator() {
                @Override
                public void populate(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, LimitedRegion limitedRegion) {
                    calls.incrementAndGet();
                    limitedRegion.setType((chunkX << 4) + 8, 80, (chunkZ << 4) + 8, Material.EMERALD_BLOCK);
                }
            });
        }
    }

    private static final class TestBiomeProvider extends BiomeProvider {
        private static final List<org.bukkit.block.Biome> BIOMES = List.of(
                org.bukkit.block.Biome.PLAINS, org.bukkit.block.Biome.DESERT, org.bukkit.block.Biome.TAIGA);
        @Override
        public org.bukkit.block.Biome getBiome(WorldInfo worldInfo, int x, int y, int z) {
            return BIOMES.get(Math.floorMod((x >> 4) + (z >> 4), BIOMES.size()));
        }
        @Override
        public List<org.bukkit.block.Biome> getBiomes(WorldInfo worldInfo) {
            return BIOMES;
        }
    }

    // Stock queues work by chunk and priority. A fence on the center chunk can
    // complete while updates for other coordinates are still waiting to run.
    static void awaitRegionLight(ServerLevel level, int cx, int cz, int radius) {
        var source = level.getChunkSource();
        var engine = source.getLightEngine();
        while (source.pollTask()) {}
        List<CompletableFuture<?>> fences = new ArrayList<>();
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                fences.add(engine.waitForPendingTasks(x, z));
            }
        }
        var ready = CompletableFuture.allOf(fences.toArray(CompletableFuture<?>[]::new));
        while (!ready.isDone()) {
            engine.tryScheduleUpdate();
            if (!source.pollTask()) Thread.onSpinWait();
        }
        ready.join();
    }

    private void runLightParity() {
        String outFile = System.getProperty("bench.parityOut", "light_parity.txt");
        long seed = Long.getLong("bench.seed", 114862964781274189L);
        int radius = Integer.getInteger("bench.wgRadius", 4); // 9x9 = 81 chunks per test world
        try {
            // World 1: Complex synthetic world with caves, overhangs, floating y=250 platform, slabs, stairs, leaves, water, lava, torches, glow lichen, void holes
            World complexWorld = new WorldCreator("light_complex")
                    .seed(seed)
                    .generator(new LightStressGenerator())
                    .biomeProvider(new TestBiomeProvider())
                    .createWorld();
            // World 2: Real vanilla NOISE+SURFACE+CARVERS terrain (100% deterministic) + deterministic seeded lights/slabs/overhangs (no order-dependent vanilla features)
            World vanillaLightWorld = new WorldCreator("light_vanilla")
                    .seed(seed)
                    .generator(new VanillaTerrainLightGenerator())
                    .createWorld();

            if (complexWorld == null || vanillaLightWorld == null) {
                throw new IllegalStateException("Failed creating light-parity worlds");
            }

            ServerLevel cLevel = ((CraftWorld) complexWorld).getHandle();
            ServerLevel vLevel = ((CraftWorld) vanillaLightWorld).getHandle();
            cLevel.getServer().tickRateManager().setFrozen(true);

            int cx0 = 20, cz0 = 20;
            // Load with radius + 1 so all 8 neighbors of [cx0-radius..cx0+radius] also reach FULL/LIGHT (matching normal gameplay)
            CompletableFuture<?> fc = cLevel.getChunkSource().addTicketAndLoadWithRadius(TicketType.FORCED, new ChunkPos(cx0, cz0), radius + 1);
            while (!fc.isDone()) { if (!cLevel.getChunkSource().pollTask()) Thread.onSpinWait(); }
            fc.join();
            awaitRegionLight(cLevel, cx0, cz0, radius + 1);

            CompletableFuture<?> fv = vLevel.getChunkSource().addTicketAndLoadWithRadius(TicketType.FORCED, new ChunkPos(cx0, cz0), radius + 1);
            while (!fv.isDone()) { if (!vLevel.getChunkSource().pollTask()) Thread.onSpinWait(); }
            fv.join();
            awaitRegionLight(vLevel, cx0, cz0, radius + 1);

            Path baseOut = Path.of(outFile);
            ParityResult cRes = verifyRegionParity(cLevel, cLevel.getChunkSource(), cx0, cz0, radius, baseOut.resolveSibling(baseOut.getFileName() + ".light_complex_detail.txt"));
            ParityResult vRes = verifyRegionParity(vLevel, vLevel.getChunkSource(), cx0, cz0, radius, baseOut.resolveSibling(baseOut.getFileName() + ".light_vanilla_detail.txt"));

            // Scenario 3: Dynamic checkBlock updates on vanillaLightWorld (place/break torches, roofs, slabs, water, lava, high-Y blocks)
            Random rng = new Random(seed ^ 0x51A7F00DL);
            int minX = (cx0 - radius + 1) << 4;
            int span = (2 * radius - 1) << 4;
            for (int i = 0; i < 120; i++) {
                int bx = minX + rng.nextInt(span);
                int bz = minX + rng.nextInt(span);
                int topY = vanillaLightWorld.getHighestBlockYAt(bx, bz);
                int mode = i % 6;
                if (mode == 0) {
                    vanillaLightWorld.getBlockAt(bx, topY + 1, bz).setType(Material.TORCH, false);
                } else if (mode == 1) {
                    vanillaLightWorld.getBlockAt(bx, Math.max(0, topY - 12), bz).setType(Material.GLOWSTONE, false);
                } else if (mode == 2) {
                    // Build a 3x3 stone roof 4 blocks above surface
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            vanillaLightWorld.getBlockAt(bx + dx, topY + 4, bz + dz).setType(Material.STONE, false);
                        }
                    }
                } else if (mode == 3) {
                    // Punch a 1x1 vertical shaft 10 blocks deep
                    for (int dy = 0; dy < 10; dy++) {
                        vanillaLightWorld.getBlockAt(bx, Math.max(-60, topY - dy), bz).setType(Material.AIR, false);
                    }
                } else if (mode == 4) {
                    vanillaLightWorld.getBlockAt(bx, topY + 1, bz).setType(Material.OAK_SLAB, false);
                } else {
                    // Place block in empty high-Y section above terrain
                    vanillaLightWorld.getBlockAt(bx, 240, bz).setType(Material.OBSIDIAN, false);
                }
            }
            awaitRegionLight(vLevel, cx0, cz0, radius + 1);

            ParityResult dynRes = verifyRegionParity(vLevel, vLevel.getChunkSource(), cx0, cz0, radius, baseOut.resolveSibling(baseOut.getFileName() + ".light_dynamic_detail.txt"));

            String summary = "COMPLEX_BLOCKS=" + cRes.blocksSha + "\n"
                    + "COMPLEX_LIGHT=" + cRes.lightSha + "\n"
                    + "COMPLEX_PACKETS=" + cRes.pktSha + "\n"
                    + "VANILLA_BLOCKS=" + vRes.blocksSha + "\n"
                    + "VANILLA_LIGHT=" + vRes.lightSha + "\n"
                    + "VANILLA_PACKETS=" + vRes.pktSha + "\n"
                    + "DYNAMIC_BLOCKS=" + dynRes.blocksSha + "\n"
                    + "DYNAMIC_LIGHT=" + dynRes.lightSha + "\n"
                    + "DYNAMIC_PACKETS=" + dynRes.pktSha + "\n";

            if (baseOut.getParent() != null) Files.createDirectories(baseOut.getParent());
            Files.writeString(baseOut, summary, StandardCharsets.UTF_8);
            getLogger().info("[ChunkBench] LIGHT-PARITY:\n" + summary);
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] LIGHT-PARITY FAILED: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    private static final class LightStressGenerator extends ChunkGenerator {
        @Override
        public void generateNoise(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
            int minY = worldInfo.getMinHeight();
            org.bukkit.block.data.type.Slab topSlab = (org.bukkit.block.data.type.Slab) Material.STONE_SLAB.createBlockData();
            topSlab.setType(org.bukkit.block.data.type.Slab.Type.TOP);
            org.bukkit.block.data.type.Slab botSlab = (org.bukkit.block.data.type.Slab) Material.STONE_SLAB.createBlockData();
            botSlab.setType(org.bukkit.block.data.type.Slab.Type.BOTTOM);
            org.bukkit.block.data.type.Stairs stairs = (org.bukkit.block.data.type.Stairs) Material.OAK_STAIRS.createBlockData();
            stairs.setFacing(org.bukkit.block.BlockFace.NORTH);

            for (int x = 0; x < 16; x++) {
                int wx = (chunkX << 4) + x;
                for (int z = 0; z < 16; z++) {
                    int wz = (chunkZ << 4) + z;
                    int h = 64 + Math.floorMod((wx * 31) ^ (wz * 17), 20);
                    // Void hole in 1 column per chunk at (15, 15) (last column in primeHeightmaps' x/z scan so
                    // MC 26.1.2/26.2 Stock's un-cleared ObjectList bug doesn't spill into a following column while
                    // still testing lowestSourceY == MIN_VALUE & minLightSec=-5 + cross-chunk corner lighting!).
                    boolean voidHole = (x == 15 && z == 15 && ((chunkX + chunkZ) & 1) == 0);
                    if (voidHole) continue;

                    for (int y = minY; y < h; y++) {
                        // Carve underground caves & horizontal tunnels across chunk borders
                        boolean cave = (y >= 20 && y <= 38 && Math.floorMod(wx + wz, 9) < 4 && Math.floorMod(wx - wz + y, 7) < 4);
                        if (cave) {
                            if (y == 20 && Math.floorMod(wx * 7 + wz * 13, 19) == 0) {
                                chunkData.setBlock(x, y, z, Material.LAVA);
                            } else if (y == 25 && Math.floorMod(wx * 5 + wz * 11, 23) == 0) {
                                chunkData.setBlock(x, y, z, Material.GLOWSTONE);
                            } else if (y == 30 && Math.floorMod(wx * 3 + wz * 19, 17) == 0) {
                                chunkData.setBlock(x, y, z, Material.TORCH);
                            }
                            continue;
                        }
                        chunkData.setBlock(x, y, z, y == minY ? Material.BEDROCK : Material.STONE);
                    }
                    // Water pool on some chunks
                    if (h < 70) {
                        for (int y = h; y < 70; y++) chunkData.setBlock(x, y, z, Material.WATER);
                    } else {
                        chunkData.setBlock(x, h, z, Material.GRASS_BLOCK);
                        // Partial-occlusion blocks (slabs, stairs, leaves, glass, tinted glass) + chunk-edge light sources
                        int sel = Math.floorMod(wx * 13 + wz * 29, 31);
                        if (sel == 0) chunkData.setBlock(x, h + 1, z, topSlab);
                        else if (sel == 1) chunkData.setBlock(x, h + 1, z, botSlab);
                        else if (sel == 2) chunkData.setBlock(x, h + 1, z, stairs);
                        else if (sel == 3) chunkData.setBlock(x, h + 1, z, Material.OAK_LEAVES);
                        else if (sel == 4) chunkData.setBlock(x, h + 1, z, Material.TINTED_GLASS);
                        else if (sel == 5) chunkData.setBlock(x, h + 1, z, Material.GLASS);
                        else if (sel == 6) chunkData.setBlock(x, h + 1, z, Material.SEA_LANTERN);
                        else if (sel == 7) chunkData.setBlock(x, h + 1, z, Material.REDSTONE_TORCH); // emission=7
                    }
                    // Overhang canopy at y=95 spanning chunk borders
                    if ((wx & 15) < 6 && (wz & 15) < 6) {
                        chunkData.setBlock(x, 95, z, Material.STONE);
                        if (x == 2 && z == 2) chunkData.setBlock(x, 94, z, Material.LANTERN);
                    }
                    // Floating platform at y=250 with empty gap sections below (tests emptySectionsBelow!)
                    if (((chunkX + chunkZ) & 1) == 0 && x >= 4 && x <= 11 && z >= 4 && z <= 11) {
                        chunkData.setBlock(x, 250, z, Material.STONE);
                    }
                }
            }
        }
    }

    private static final class VanillaTerrainLightGenerator extends ChunkGenerator {
        @Override public boolean shouldGenerateNoise() { return true; }
        @Override public boolean shouldGenerateSurface() { return true; }
        @Override public boolean shouldGenerateCaves() { return true; }
        @Override public boolean shouldGenerateDecorations() { return false; }
        @Override public boolean shouldGenerateMobs() { return false; }
        @Override public boolean shouldGenerateStructures() { return false; }
        @Override public List<BlockPopulator> getDefaultPopulators(World world) {
            return List.of(new BlockPopulator() {
                @Override
                public void populate(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, LimitedRegion region) {
                    int bx = (chunkX << 4);
                    int bz = (chunkZ << 4);
                    // Deterministic lights/leaves/slabs placed purely from chunk coords (zero cross-chunk race!)
                    long h = chunkX * 341873128712L + chunkZ * 132897987541L;
                    int lx = (int) Math.floorMod(h, 16);
                    int lz = (int) Math.floorMod(h >>> 8, 16);
                    int surfY = region.getHighestBlockYAt(bx + lx, bz + lz);
                    if (surfY > worldInfo.getMinHeight() + 2 && surfY < worldInfo.getMaxHeight() - 10) {
                        region.setType(bx + lx, surfY + 1, bz + lz, Material.TORCH);
                        region.setType(bx + lx, surfY + 4, bz + lz, Material.OAK_LEAVES);
                    }
                    // Underground lava/glowstone on chunk edges to test cross-chunk block light!
                    int caveY = -20 + (int) Math.floorMod(h >>> 16, 60);
                    if (region.getType(bx, caveY, bz) == Material.AIR || region.getType(bx, caveY, bz) == Material.CAVE_AIR) {
                        region.setType(bx, caveY, bz, Material.GLOWSTONE);
                    }
                    if (((chunkX + chunkZ) & 3) == 0) {
                        region.setType(bx + 7, 250, bz + 7, Material.DIAMOND_BLOCK);
                    }
                }
            });
        }
    }

    private void runParity(ServerLevel level, ServerChunkCache chunkSource) {
        String outFile = System.getProperty("bench.parityOut", "parity_hashes.txt");
        getLogger().info("[ChunkBench] Running 1:1 Parity Cryptographic Verification...");
        // Freeze gameplay ticks (random ticks, spawner delays, fluids) so faster chunk loading doesn't drift by 1-2 ticks
        level.getServer().tickRateManager().setFrozen(true);

        CompletableFuture<?> future = chunkSource.addTicketAndLoadWithRadius(
                TicketType.FORCED, new ChunkPos(PARITY_CENTER_X, PARITY_CENTER_Z), PARITY_RADIUS);

        future.whenComplete((res, ex) -> Bukkit.getScheduler().runTask(this, () -> {
            if (ex != null) {
                getLogger().severe("[ChunkBench] Parity chunk load failed: " + ex);
                ex.printStackTrace();
                Bukkit.shutdown();
                return;
            }
            try {
                MessageDigest masterDigest = MessageDigest.getInstance("SHA-256");
                LevelLightEngine lightEngine = chunkSource.getLightEngine();
                ByteBuf rawBuf = Unpooled.buffer(65536);
                RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());
                BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
                ByteBuffer intBuf = ByteBuffer.allocate(8);
                int minY = level.getMinY();
                int maxY = level.getMaxY() + 1; // exclusive
                int minLightSec = lightEngine.getMinLightSection();
                int maxLightSec = lightEngine.getMaxLightSection();

                Path outPath = Path.of(outFile);
                if (outPath.getParent() != null) {
                    Files.createDirectories(outPath.getParent());
                }

                int totalChunks = 0;
                long totalBlocks = 0;
                try (BufferedWriter w = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)) {
                    for (int cx = PARITY_CENTER_X - PARITY_RADIUS; cx <= PARITY_CENTER_X + PARITY_RADIUS; cx++) {
                        for (int cz = PARITY_CENTER_Z - PARITY_RADIUS; cz <= PARITY_CENTER_Z + PARITY_RADIUS; cz++) {
                            LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                            if (chunk == null) {
                                throw new IllegalStateException("Chunk missing during parity check: " + cx + "," + cz);
                            }
                            MessageDigest md = MessageDigest.getInstance("SHA-256");

                            // 1. Every block state in chunk (16 x height x 16 = 98,304 blocks)
                            int baseX = cx << 4;
                            int baseZ = cz << 4;
                            for (int y = minY; y < maxY; y++) {
                                for (int lz = 0; lz < 16; lz++) {
                                    for (int lx = 0; lx < 16; lx++) {
                                        mpos.set(baseX + lx, y, baseZ + lz);
                                        BlockState state = chunk.getBlockState(mpos);
                                        int id = Block.getId(state);
                                        intBuf.clear();
                                        intBuf.putInt(id);
                                        md.update(intBuf.array(), 0, 4);
                                        totalBlocks++;
                                    }
                                }
                            }

                            // 2. Every biome quart entry
                            int minQy = minY >> 2;
                            int maxQy = maxY >> 2;
                            for (int qy = minQy; qy < maxQy; qy++) {
                                for (int qz = 0; qz < 4; qz++) {
                                    for (int qx = 0; qx < 4; qx++) {
                                        Holder<Biome> biome = getChunkBiomeAtQuart(chunk, qx, qy, qz);
                                        String key = biome.getRegisteredName();
                                        md.update(key.getBytes(StandardCharsets.UTF_8));
                                        md.update((byte) 0);
                                    }
                                }
                            }

                            // 3. All Heightmaps
                            for (Heightmap.Types type : Heightmap.Types.values()) {
                                if (chunk.hasPrimedHeightmap(type)) {
                                    md.update(type.name().getBytes(StandardCharsets.UTF_8));
                                    long[] raw = chunk.getOrCreateHeightmapUnprimed(type).getRawData();
                                    for (long l : raw) {
                                        intBuf.clear();
                                        intBuf.putLong(l);
                                        md.update(intBuf.array(), 0, 8);
                                    }
                                }
                            }

                            // 4. All SkyLight & BlockLight DataLayers
                            ChunkPos cp = chunk.getPos();
                            for (int sy = minLightSec; sy < maxLightSec; sy++) {
                                SectionPos sp = SectionPos.of(cp, sy);
                                DataLayer blockLight = lightEngine.getLayerListener(LightLayer.BLOCK).getDataLayerData(sp);
                                DataLayer skyLight = lightEngine.getLayerListener(LightLayer.SKY).getDataLayerData(sp);
                                md.update((byte) (blockLight != null ? 1 : 0));
                                if (blockLight != null) {
                                    md.update(blockLight.copy().getData());
                                }
                                md.update((byte) (skyLight != null ? 1 : 0));
                                if (skyLight != null) {
                                    md.update(skyLight.copy().getData());
                                }
                            }

                            // 5. All BlockEntities (sorted by position)
                            List<BlockPos> bePositions = new ArrayList<>(chunk.getBlockEntitiesPos());
                            bePositions.sort(Comparator.comparingLong(BlockPos::asLong));
                            for (BlockPos bp : bePositions) {
                                BlockEntity be = chunk.getBlockEntity(bp);
                                if (be != null) {
                                    CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                                    md.update(tag.toString().getBytes(StandardCharsets.UTF_8));
                                    md.update((byte) '\n');
                                }
                            }

                            // 6. Chunk metadata & structures
                            md.update((byte) (chunk.isLightCorrect() ? 1 : 0));
                            intBuf.clear();
                            intBuf.putLong(chunk.getInhabitedTime());
                            md.update(intBuf.array(), 0, 8);
                            md.update(chunk.getPersistedStatus().getName().getBytes(StandardCharsets.UTF_8));
                            Map<String, Integer> structCounts = new TreeMap<>();
                            var structReg = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);
                            for (Map.Entry<Structure, StructureStart> e : chunk.getAllStarts().entrySet()) {
                                var key = structReg.getKey(e.getKey());
                                structCounts.put(key != null ? key.toString() : e.getKey().getClass().getName(), e.getValue().getPieces().size());
                            }
                            md.update(structCounts.toString().getBytes(StandardCharsets.UTF_8));

                            // 7. Exact chunk & light packet payload (deterministic across JVM runs regardless of Enum HashMap iteration order)
                            ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null);
                            var cData = chunkDataOf(pkt);
                            Map<Heightmap.Types, long[]> pktHms = cData.getHeightmaps();
                            for (Heightmap.Types ht : Heightmap.Types.values()) {
                                long[] vals = pktHms.get(ht);
                                if (vals != null) {
                                    md.update(ht.name().getBytes(StandardCharsets.UTF_8));
                                    for (long v : vals) {
                                        intBuf.clear();
                                        intBuf.putLong(v);
                                        md.update(intBuf.array(), 0, 8);
                                    }
                                }
                            }
                            var secBuf = cData.getReadBuffer();
                            byte[] secBytes = new byte[secBuf.readableBytes()];
                            secBuf.readBytes(secBytes);
                            md.update(secBytes);
                            rawBuf.clear();
                            encodeLightData(regBuf, lightDataOf(pkt));
                            byte[] lightBytes = new byte[rawBuf.readableBytes()];
                            rawBuf.readBytes(lightBytes);
                            md.update(lightBytes);

                            byte[] digest = md.digest();
                            String hex = HexFormat.of().formatHex(digest);
                            w.write(cx + "," + cz + "=" + hex);
                            w.newLine();
                            masterDigest.update(digest);
                            totalChunks++;
                        }
                    }
                    String masterHex = HexFormat.of().formatHex(masterDigest.digest());
                    w.write("MASTER=" + masterHex);
                    w.newLine();
                    getLogger().info("[ChunkBench] Parity verified " + totalChunks + " chunks (" + totalBlocks + " blocks). MASTER_SHA256=" + masterHex);
                }
                rawBuf.release();
            } catch (Exception e) {
                getLogger().severe("[ChunkBench] Parity error: " + e);
                e.printStackTrace();
            } finally {
                Bukkit.shutdown();
            }
        }));
    }

    private void runThirdPartyGen() {
        String genPlugin = System.getProperty("bench.genPlugin", "VoidGen");
        int radius = Integer.getInteger("bench.genRadius", 4);
        long seed = Long.getLong("bench.seed", 114862964781274189L);
        String outFile = System.getProperty("bench.parityOut", "tp_" + genPlugin + ".txt");
        String worldName = "tp_" + genPlugin.toLowerCase(Locale.ROOT);

        getLogger().info("[ChunkBench] [ThirdParty] Creating world '" + worldName + "' with generator='" + genPlugin + "', seed=" + seed + ", radius=" + radius + "...");
        try {
            long createStart = System.nanoTime();
            WorldCreator wc = new WorldCreator(worldName).seed(seed).generator(genPlugin);
            World w = wc.createWorld();
            if (w == null) {
                throw new IllegalStateException("WorldCreator returned null for generator: " + genPlugin);
            }
            if (w.getSeed() != seed) throw new IllegalStateException("Wrong world seed for " + genPlugin);
            if (w.getGenerator() == null) {
                throw new IllegalStateException("World created with null ChunkGenerator for plugin: " + genPlugin);
            }
            String genClass = w.getGenerator().getClass().getName();
            double createMs = (System.nanoTime() - createStart) / 1e6;
            getLogger().info("[ChunkBench] [ThirdParty] Created world using " + genClass + " in " + String.format(Locale.ROOT, "%.1f ms", createMs));

            ServerLevel level = ((CraftWorld) w).getHandle();
            ServerChunkCache chunkSource = level.getChunkSource();
            level.getServer().tickRateManager().setFrozen(true);

            int side = 2 * radius + 1;
            int totalChunks = side * side;
            // Keep ordered diagnostics outside the spawn neighborhood.
            boolean ordered = Boolean.getBoolean("bench.orderedFeatures");
            int center = ordered ? 512 : 0;
            long t0 = System.nanoTime();
            long cpu0 = totalCpuNanos();
            if (ordered) generateSequentially(chunkSource, center, center, radius);
            CompletableFuture<?> loadFuture = chunkSource.addTicketAndLoadWithRadius(
                    TicketType.FORCED, new ChunkPos(center, center), radius);

            loadFuture.whenComplete((v, ex) -> Bukkit.getScheduler().runTask(this, () -> {
                if (ex != null) {
                    getLogger().severe("[ChunkBench] [ThirdParty] Generation failed for " + genPlugin + ": " + ex);
                    ex.printStackTrace();
                    Bukkit.shutdown();
                    return;
                }
                double genMs = (System.nanoTime() - t0) / 1e6;
                double cpuSec = (totalCpuNanos() - cpu0) / 1e9;
                double cps = totalChunks / (genMs / 1000.0);
                getLogger().info(String.format(Locale.ROOT,
                        "[ChunkBench] [ThirdParty:%s] Generated %d chunks in %.1f ms (%.1f chunks/s) | CPU: %.2fs",
                        genPlugin, totalChunks, genMs, cps, cpuSec));

                try {
                    Path detailOut = Path.of(outFile + ".detail.txt");
                    if (Boolean.getBoolean("bench.frozenReload")) awaitRegionLight(level, center, center, radius);
                    ParityResult pr = verifyRegionParity(level, chunkSource, center, center, radius, detailOut);
                    String summary = "PLUGIN=" + genPlugin + "\n"
                            + "CENTER=" + center + "\n"
                            + "ORDERED=" + ordered + "\n"
                            + "GENERATOR=" + genClass + "\n"
                            + "CHUNKS=" + pr.chunks() + "\n"
                            + "BLOCKS_COUNT=" + pr.blocks() + "\n"
                            + "BLOCKS=" + pr.blocksSha() + "\n"
                            + "BIOMES=" + pr.biomesSha() + "\n"
                            + "HEIGHTMAPS=" + pr.heightmapsSha() + "\n"
                            + "LIGHT=" + pr.lightSha() + "\n"
                            + "BLOCK_ENTITIES=" + pr.beSha() + "\n"
                            + "STRUCTURES=" + pr.structSha() + "\n"
                            + "PACKETS=" + pr.pktSha() + "\n"
                            + "MASTER=" + pr.masterSha() + "\n"
                            + String.format(Locale.ROOT, "GEN_MS=%.2f\nGEN_CPS=%.2f\nCPU_SEC=%.2f\n", genMs, cps, cpuSec);
                    Path outPath = Path.of(outFile);
                    if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
                    Files.writeString(outPath, summary, StandardCharsets.UTF_8);
                    getLogger().info("[ChunkBench] [ThirdParty:" + genPlugin + "] PARITY SUMMARY:\n" + summary);
                } catch (Exception e) {
                    getLogger().severe("[ChunkBench] [ThirdParty:" + genPlugin + "] Parity verification failed: " + e);
                    e.printStackTrace();
                } finally {
                    Bukkit.shutdown();
                }
            }));
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] [ThirdParty:" + genPlugin + "] Fatal error: " + e);
            e.printStackTrace();
            Bukkit.shutdown();
        }
    }

    private void runChunkyBench(World bukkitWorld, ServerLevel level, ServerChunkCache chunkSource) {
        int radiusBlocks = Integer.getInteger("bench.chunkyRadius", 256); // 33x33 = 1,089 chunks
        String outFile = System.getProperty("bench.parityOut", "chunky_bench.txt");
        int radiusChunks = radiusBlocks >> 4;
        int totalChunks = (2 * radiusChunks + 1) * (2 * radiusChunks + 1);

        try {
            Class<?> apiClass = Class.forName("org.popcraft.chunky.api.ChunkyAPI");
            Object chunkyApi = Bukkit.getServicesManager().load(apiClass);
            if (chunkyApi == null) {
                throw new IllegalStateException("ChunkyAPI service not registered!");
            }
            getLogger().info("[ChunkBench] [Chunky] Starting real Chunky pregen (radius=" + radiusBlocks + " blocks = " + totalChunks + " chunks)...");
            level.getServer().tickRateManager().setFrozen(true);
            long t0 = System.nanoTime();
            long cpu0 = totalCpuNanos();
            java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);

            java.lang.reflect.Method startMethod = apiClass.getMethod(
                    "startTask", String.class, String.class, double.class, double.class, double.class, double.class, String.class);
            java.lang.reflect.Method isRunningMethod = apiClass.getMethod("isRunning", String.class);
            boolean started = (Boolean) startMethod.invoke(chunkyApi, bukkitWorld.getName(), "square", 0.0, 0.0, (double) radiusBlocks, (double) radiusBlocks, "concentric");
            if (!started) {
                throw new IllegalStateException("Chunky startTask returned false!");
            }

            Bukkit.getScheduler().runTaskTimer(this, task -> {
                try {
                    boolean running = (Boolean) isRunningMethod.invoke(chunkyApi, bukkitWorld.getName());
                    if (!running && done.compareAndSet(false, true)) {
                        task.cancel();
                        double genMs = (System.nanoTime() - t0) / 1e6;
                        double cpuSec = (totalCpuNanos() - cpu0) / 1e9;
                        double cps = totalChunks / (genMs / 1000.0);
                        getLogger().info(String.format(Locale.ROOT,
                                "[ChunkBench] [Chunky] Completed %d chunks in %.2fs (%.1f chunks/s) | CPU: %.2fs",
                                totalChunks, genMs / 1000.0, cps, cpuSec));

                        // Verify 1:1 parity on r=4 (81 chunks) generated by Chunky
                        level.getServer().tickRateManager().setFrozen(true);
                        CompletableFuture<?> loadParity = chunkSource.addTicketAndLoadWithRadius(
                                TicketType.FORCED, new ChunkPos(0, 0), 4);
                        loadParity.whenComplete((v, ex) -> Bukkit.getScheduler().runTask(this, () -> {
                            try {
                                if (ex != null) throw new IllegalStateException("Chunky verification load failed", ex);
                                ParityResult pr = verifyRegionParity(level, chunkSource, 0, 0, 4, Path.of(outFile + ".detail.txt"));
                                String summary = "PLUGIN=Chunky\n"
                                        + "CHUNKY_RADIUS_BLOCKS=" + radiusBlocks + "\n"
                                        + "CHUNKY_CHUNKS=" + totalChunks + "\n"
                                        + String.format(Locale.ROOT, "GEN_MS=%.2f\nGEN_CPS=%.2f\nCPU_SEC=%.2f\n", genMs, cps, cpuSec)
                                        + "BLOCKS=" + pr.blocksSha() + "\n"
                                        + "BIOMES=" + pr.biomesSha() + "\n"
                                        + "HEIGHTMAPS=" + pr.heightmapsSha() + "\n"
                                        + "LIGHT=" + pr.lightSha() + "\n"
                                        + "MASTER=" + pr.masterSha() + "\n";
                                Path outPath = Path.of(outFile);
                                if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
                                Files.writeString(outPath, summary, StandardCharsets.UTF_8);
                                getLogger().info("[ChunkBench] [Chunky] SUMMARY:\n" + summary);
                            } catch (Exception e) {
                                getLogger().severe("[ChunkBench] [Chunky] Parity check failed: " + e);
                                e.printStackTrace();
                            } finally {
                                Bukkit.shutdown();
                            }
                        }));
                    }
                } catch (Exception e) {
                    task.cancel();
                    getLogger().severe("[ChunkBench] [Chunky] Poll error: " + e);
                    e.printStackTrace();
                    Bukkit.shutdown();
                }
            }, 5L, 5L);
        } catch (Exception e) {
            getLogger().severe("[ChunkBench] [Chunky] Fatal error: " + e);
            e.printStackTrace();
            Bukkit.shutdown();
        }
    }

    private void runGameTest(ServerLevel level) {
        String selection = System.getProperty("bench.testSelection", "lithium-gametest:*");
        int repeatCount = Integer.getInteger("bench.repeatCount", 1);
        String reportOut = System.getProperty("bench.reportOut", "gametest_report.xml");
        boolean sprint = Boolean.parseBoolean(System.getProperty("bench.sprint", "true"));

        try {
            var server = level.getServer();
            Path reportPath = Path.of(reportOut);
            if (reportPath.getParent() != null) {
                Files.createDirectories(reportPath.getParent());
            }
            net.minecraft.gametest.framework.GlobalTestReporter.replaceWith(
                    new net.minecraft.gametest.framework.JUnitLikeTestReporter(reportPath.toFile()));

            // Convert any .snbt test structures into binary .nbt under world/generated/<ns>/structure/*.nbt so StructureTemplateManager loads them natively
            Path snbtDir = level.getWorld().getWorldFolder().toPath()
                    .resolve("datapacks/lithium-gametest/data/lithium-gametest/structure");
            if (Files.isDirectory(snbtDir)) {
                Path outNbtDir = level.getWorld().getWorldFolder().toPath()
                        .resolve("generated/lithium-gametest/structure");
                Files.createDirectories(outNbtDir);
                int converted = 0;
                try (var stream = Files.list(snbtDir)) {
                    for (Path p : stream.toList()) {
                        String fn = p.getFileName().toString();
                        if (fn.endsWith(".snbt")) {
                            String base = fn.substring(0, fn.length() - 5);
                            var tag = net.minecraft.nbt.NbtUtils.snbtToStructure(Files.readString(p, StandardCharsets.UTF_8));
                            net.minecraft.nbt.NbtIo.writeCompressed(tag, outNbtDir.resolve(base + ".nbt"));
                            converted++;
                        }
                    }
                }
                getLogger().info("[ChunkBench] [GameTest] Converted " + converted + " .snbt structures to .nbt");
            }

            List<Holder.Reference<net.minecraft.gametest.framework.GameTestInstance>> tests =
                    net.minecraft.gametest.framework.GameTestServer.getTestsForSelection(server.registryAccess(), selection)
                            .filter(ref -> !ref.value().manualOnly())
                            .toList();
            if (tests.isEmpty()) {
                throw new IllegalStateException("No GameTests found matching selector: " + selection);
            }

            net.minecraft.gametest.framework.GameTestBatchFactory.TestDecorator decorator = (testRef, lvl) -> {
                java.util.stream.Stream.Builder<net.minecraft.gametest.framework.GameTestInfo> sb = java.util.stream.Stream.builder();
                for (int i = 0; i < repeatCount; i++) {
                    sb.add(new net.minecraft.gametest.framework.GameTestInfo(
                            testRef, net.minecraft.world.level.block.Rotation.NONE, lvl,
                            net.minecraft.gametest.framework.RetryOptions.noRetries()));
                }
                return sb.build();
            };

            var batches = divideGameTestBatches(tests, decorator, server, level);
            BlockPos origin = new BlockPos(0, 64, 0);
            var runner = buildGameTestRunner(batches, server, level, origin);
            var tracker = new net.minecraft.gametest.framework.MultipleTestTracker(runner.getTestInfos());

            getLogger().info("[ChunkBench] [GameTest] Starting " + tracker.getTotalCount()
                    + " tests (" + tests.size() + " unique x " + repeatCount + ") matching '" + selection + "' (sprint=" + sprint + ")...");
            // Apply Lithium default environment gamerules via Bukkit API (works around upstream Spigot GameRules.setAll signature change)
            World bw = level.getWorld();
            bw.setGameRule(org.bukkit.GameRule.SPAWN_MOBS, false);
            bw.setGameRule(org.bukkit.GameRule.RANDOM_TICK_SPEED, 3);
            if (sprint) {
                server.tickRateManager().requestGameToSprint(200000);
            }
            long t0 = System.nanoTime();
            long cpu0 = totalCpuNanos();
            runner.start();

            Bukkit.getScheduler().runTaskTimer(this, task -> {
                if (tracker.isDone()) {
                    task.cancel();
                    if (sprint) {
                        stopSprintingCompat(server);
                    }
                    double wallSec = (System.nanoTime() - t0) / 1e9;
                    double cpuSec = (totalCpuNanos() - cpu0) / 1e9;
                    net.minecraft.gametest.framework.GlobalTestReporter.finish();
                    int total = tracker.getTotalCount();
                    int failedReq = tracker.getFailedRequiredCount();
                    int failedOpt = tracker.getFailedOptionalCount();
                    int passed = total - failedReq - failedOpt;
                    getLogger().info(String.format(Locale.ROOT,
                            "[ChunkBench] [GameTest] DONE: %d/%d passed (failedReq=%d, failedOpt=%d) in %.2fs (CPU %.2fs)",
                            passed, total, failedReq, failedOpt, wallSec, cpuSec));
                    for (var info : tracker.getFailedRequired()) {
                        getLogger().warning("[ChunkBench] [GameTest] FAIL(req) " + info.id() + ": " + info.getError());
                    }
                    for (var info : tracker.getFailedOptional()) {
                        getLogger().warning("[ChunkBench] [GameTest] FAIL(opt) " + info.id() + ": " + info.getError());
                    }
                    Bukkit.shutdown();
                }
            }, 1L, 1L);
        } catch (Throwable e) {
            getLogger().severe("[ChunkBench] [GameTest] Fatal error: " + e);
            e.printStackTrace();
            Bukkit.shutdown();
        }
    }

    private static long processCpuNanos() {
        var osBean = ManagementFactory.getOperatingSystemMXBean();
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            long t = sunOs.getProcessCpuTime();
            if (t >= 0) return t;
        }
        return 0L;
    }

    private static long totalCpuNanos() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean.isThreadCpuTimeSupported()) {
            if (!bean.isThreadCpuTimeEnabled()) {
                bean.setThreadCpuTimeEnabled(true);
            }
            long sum = 0;
            for (long id : bean.getAllThreadIds()) {
                long t = bean.getThreadCpuTime(id);
                if (t > 0) sum += t;
            }
            return sum;
        }
        return 0L;
    }

    private static long totalAllocatedBytes() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sunBean && sunBean.isThreadAllocatedMemorySupported()) {
            long[] ids = bean.getAllThreadIds();
            long[] bytes = sunBean.getThreadAllocatedBytes(ids);
            long sum = 0;
            for (long b : bytes) {
                if (b > 0) {
                    sum += b;
                }
            }
            return sum;
        }
        return 0L;
    }

    private static final java.lang.invoke.MethodHandle CHUNK_BIOME_MH;
    private static final boolean CHUNK_BIOME_IS_BLOCK_COORD;
    private static final java.lang.invoke.MethodHandle SECTION_BIOME_MH;
    private static final boolean SECTION_BIOME_IS_BLOCK_COORD;
    static {
        java.lang.invoke.MethodHandles.Lookup l = java.lang.invoke.MethodHandles.publicLookup();
        java.lang.invoke.MethodHandle cmh;
        boolean cBlock = false;
        try {
            cmh = l.findVirtual(net.minecraft.world.level.chunk.ChunkAccess.class, "getNoiseBiome", java.lang.invoke.MethodType.methodType(Holder.class, int.class, int.class, int.class));
        } catch (ReflectiveOperationException e) {
            try {
                cmh = l.findVirtual(net.minecraft.world.level.chunk.ChunkAccess.class, "getBiome", java.lang.invoke.MethodType.methodType(Holder.class, int.class, int.class, int.class));
                cBlock = true;
            } catch (ReflectiveOperationException e2) {
                throw new ExceptionInInitializerError(e2);
            }
        }
        CHUNK_BIOME_MH = cmh;
        CHUNK_BIOME_IS_BLOCK_COORD = cBlock;
        java.lang.invoke.MethodHandle smh;
        boolean sBlock = false;
        try {
            smh = l.findVirtual(net.minecraft.world.level.chunk.LevelChunkSection.class, "getNoiseBiome", java.lang.invoke.MethodType.methodType(Holder.class, int.class, int.class, int.class));
        } catch (ReflectiveOperationException e) {
            try {
                smh = l.findVirtual(net.minecraft.world.level.chunk.LevelChunkSection.class, "getBiome", java.lang.invoke.MethodType.methodType(Holder.class, int.class, int.class, int.class));
                sBlock = true;
            } catch (ReflectiveOperationException e2) {
                throw new ExceptionInInitializerError(e2);
            }
        }
        SECTION_BIOME_MH = smh;
        SECTION_BIOME_IS_BLOCK_COORD = sBlock;
    }

    @SuppressWarnings("unchecked")
    static Holder<Biome> getChunkBiomeAtQuart(net.minecraft.world.level.chunk.ChunkAccess chunk, int qx, int qy, int qz) {
        try {
            return CHUNK_BIOME_IS_BLOCK_COORD
                    ? (Holder<Biome>) CHUNK_BIOME_MH.invokeExact(chunk, qx << 2, qy << 2, qz << 2)
                    : (Holder<Biome>) CHUNK_BIOME_MH.invokeExact(chunk, qx, qy, qz);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    @SuppressWarnings("unchecked")
    static Holder<Biome> getSectionBiomeAtQuart(net.minecraft.world.level.chunk.LevelChunkSection sec, int qx, int qy, int qz) {
        try {
            return SECTION_BIOME_IS_BLOCK_COORD
                    ? (Holder<Biome>) SECTION_BIOME_MH.invokeExact(sec, qx << 2, qy << 2, qz << 2)
                    : (Holder<Biome>) SECTION_BIOME_MH.invokeExact(sec, qx, qy, qz);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static void stopSprintingCompat(net.minecraft.server.MinecraftServer server) {
        var mgr = server.tickRateManager();
        try {
            mgr.getClass().getMethod("stopSprinting").invoke(mgr);
        } catch (NoSuchMethodException e) {
            try {
                mgr.getClass().getMethod("stopSprinting", net.minecraft.commands.CommandSourceStack.class)
                        .invoke(mgr, server.createCommandSourceStack());
            } catch (ReflectiveOperationException e2) {
                throw new RuntimeException(e2);
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static net.minecraft.world.level.chunk.status.ChunkStatus terrainParityStatus() {
        for (String name : new String[]{"TERRAIN", "SURFACE"}) {
            try {
                return (net.minecraft.world.level.chunk.status.ChunkStatus) net.minecraft.world.level.chunk.status.ChunkStatus.class.getField(name).get(null);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        throw new IllegalStateException("Neither ChunkStatus.TERRAIN nor ChunkStatus.SURFACE found");
    }

    static int packetXOf(ClientboundLevelChunkWithLightPacket pkt) {
        try {
            return (int) pkt.getClass().getMethod("x").invoke(pkt);
        } catch (NoSuchMethodException e) {
            try { return (int) pkt.getClass().getMethod("getX").invoke(pkt); } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static int packetZOf(ClientboundLevelChunkWithLightPacket pkt) {
        try {
            return (int) pkt.getClass().getMethod("z").invoke(pkt);
        } catch (NoSuchMethodException e) {
            try { return (int) pkt.getClass().getMethod("getZ").invoke(pkt); } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData chunkDataOf(ClientboundLevelChunkWithLightPacket pkt) {
        try {
            return (net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData) pkt.getClass().getMethod("chunkData").invoke(pkt);
        } catch (NoSuchMethodException e) {
            try { return (net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData) pkt.getClass().getMethod("getChunkData").invoke(pkt); } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData lightDataOf(ClientboundLevelChunkWithLightPacket pkt) {
        try {
            return (net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData) pkt.getClass().getMethod("lightData").invoke(pkt);
        } catch (NoSuchMethodException e) {
            try { return (net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData) pkt.getClass().getMethod("getLightData").invoke(pkt); } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    @SuppressWarnings("unchecked")
    static void encodeLightData(RegistryFriendlyByteBuf buf, net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData data) {
        try {
            var codec = (net.minecraft.network.codec.StreamCodec<net.minecraft.network.FriendlyByteBuf, net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData>)
                    net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData.class.getField("STREAM_CODEC").get(null);
            codec.encode(buf, data);
        } catch (NoSuchFieldException e) {
            try {
                data.getClass().getMethod("write", net.minecraft.network.FriendlyByteBuf.class).invoke(data, buf);
            } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    @SuppressWarnings("unchecked")
    static net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData roundTripChunkData(
            RegistryFriendlyByteBuf buf, net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData data, int cx, int cz) {
        try {
            var codec = (net.minecraft.network.codec.StreamCodec<RegistryFriendlyByteBuf, net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData>)
                    net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.class.getField("STREAM_CODEC").get(null);
            codec.encode(buf, data);
            return codec.decode(buf);
        } catch (NoSuchFieldException e) {
            try {
                data.getClass().getMethod("write", RegistryFriendlyByteBuf.class).invoke(data, buf);
                return net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.class
                        .getConstructor(RegistryFriendlyByteBuf.class, int.class, int.class)
                        .newInstance(buf, cx, cz);
            } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static void forEachBlockEntityTagCompat(
            net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData data, int cx, int cz,
            net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput out) {
        try {
            data.getClass().getMethod("forEachBlockEntityTag", int.class, int.class,
                    net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput.class)
                    .invoke(data, cx, cz, out);
        } catch (NoSuchMethodException e) {
            try {
                @SuppressWarnings("unchecked")
                var consumer = (java.util.function.Consumer<net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput>)
                        data.getClass().getMethod("getBlockEntitiesTagsConsumer", int.class, int.class).invoke(data, cx, cz);
                consumer.accept(out);
            } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Collection<net.minecraft.gametest.framework.GameTestBatch> divideGameTestBatches(
            java.util.Collection<Holder.Reference<net.minecraft.gametest.framework.GameTestInstance>> tests,
            net.minecraft.gametest.framework.GameTestBatchFactory.TestDecorator decorator,
            net.minecraft.server.MinecraftServer server, ServerLevel level) {
        try {
            return (java.util.Collection<net.minecraft.gametest.framework.GameTestBatch>)
                    net.minecraft.gametest.framework.GameTestBatchFactory.class
                            .getMethod("divideIntoBatches", java.util.Collection.class,
                                    net.minecraft.gametest.framework.GameTestBatchFactory.TestDecorator.class,
                                    net.minecraft.server.MinecraftServer.class)
                            .invoke(null, tests, decorator, server);
        } catch (NoSuchMethodException e) {
            try {
                return (java.util.Collection<net.minecraft.gametest.framework.GameTestBatch>)
                        net.minecraft.gametest.framework.GameTestBatchFactory.class
                                .getMethod("divideIntoBatches", java.util.Collection.class,
                                        net.minecraft.gametest.framework.GameTestBatchFactory.TestDecorator.class,
                                        ServerLevel.class)
                                .invoke(null, tests, decorator, level);
            } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    private static net.minecraft.gametest.framework.GameTestRunner buildGameTestRunner(
            java.util.Collection<net.minecraft.gametest.framework.GameTestBatch> batches,
            net.minecraft.server.MinecraftServer server, ServerLevel level, BlockPos origin) {
        try {
            var builder = (net.minecraft.gametest.framework.GameTestRunner.Builder)
                    net.minecraft.gametest.framework.GameTestRunner.Builder.class
                            .getMethod("fromBatches", java.util.Collection.class, net.minecraft.server.MinecraftServer.class)
                            .invoke(null, batches, server);
            java.util.function.Function<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, BlockPos> fn = rk -> origin;
            var spawner = (net.minecraft.gametest.framework.GameTestRunner.StructureSpawner)
                    net.minecraft.gametest.framework.StructureGridSpawner.class
                            .getConstructor(java.util.function.Function.class, int.class, boolean.class)
                            .newInstance(fn, 8, false);
            return builder.newStructureSpawner(spawner).build();
        } catch (NoSuchMethodException e) {
            try {
                var builder = (net.minecraft.gametest.framework.GameTestRunner.Builder)
                        net.minecraft.gametest.framework.GameTestRunner.Builder.class
                                .getMethod("fromBatches", java.util.Collection.class, ServerLevel.class)
                                .invoke(null, batches, level);
                var spawner = (net.minecraft.gametest.framework.GameTestRunner.StructureSpawner)
                        net.minecraft.gametest.framework.StructureGridSpawner.class
                                .getConstructor(BlockPos.class, int.class, boolean.class)
                                .newInstance(origin, 8, false);
                return builder.newStructureSpawner(spawner).build();
            } catch (ReflectiveOperationException e2) { throw new RuntimeException(e2); }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    private record GcSnapshot(long count, long timeMs) {
        static GcSnapshot capture() {
            long count = 0;
            long time = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long c = gc.getCollectionCount();
                long t = gc.getCollectionTime();
                if (c > 0) count += c;
                if (t > 0) time += t;
            }
            return new GcSnapshot(count, time);
        }
    }
}
