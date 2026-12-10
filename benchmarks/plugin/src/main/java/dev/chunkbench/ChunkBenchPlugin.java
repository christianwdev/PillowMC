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
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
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
        // Wait 20 ticks after startup so world init settles cleanly
        Bukkit.getScheduler().runTaskLater(this, () -> runMode(mode), 20L);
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
        int radius = Integer.getInteger("bench.wgRadius", 16); // 33x33 = 1,089 chunks
        int totalChunks = (2 * radius + 1) * (2 * radius + 1);
        System.gc();
        try { Thread.sleep(100); } catch (InterruptedException ignored) {}

        GcSnapshot gc0 = GcSnapshot.capture();
        long alloc0 = totalAllocatedBytes();
        long t0 = System.nanoTime();
        CompletableFuture<?> f = chunkSource.addTicketAndLoadWithRadius(
                TicketType.FORCED, new ChunkPos(80, 80), radius);
        while (!f.isDone()) {
            if (!chunkSource.pollTask()) {
                Thread.onSpinWait();
            }
        }
        f.join();
        long t1 = System.nanoTime();
        GcSnapshot gc1 = GcSnapshot.capture();
        long alloc1 = totalAllocatedBytes();

        double sec = (t1 - t0) / 1e9;
        getLogger().info(String.format(Locale.ROOT,
                "[ChunkBench] [%s] WORLDGEN: %d chunks in %.2fs (%.1f chunks/s) | GC: %d (%d ms) | Alloc: %.1f MB",
                label, totalChunks, sec, totalChunks / sec,
                gc1.count - gc0.count, gc1.timeMs - gc0.timeMs,
                Math.max(0L, alloc1 - alloc0) / (1024.0 * 1024.0)));
        Bukkit.shutdown();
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
                int maxY = level.getMaxY(); // exclusive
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
                                        Holder<Biome> biome = chunk.getNoiseBiome(qx, qy, qz);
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
                                    md.update(blockLight.getData());
                                }
                                md.update((byte) (skyLight != null ? 1 : 0));
                                if (skyLight != null) {
                                    md.update(skyLight.getData());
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
                            Map<Heightmap.Types, long[]> pktHms = pkt.chunkData().getHeightmaps();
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
                            var secBuf = pkt.chunkData().getReadBuffer();
                            byte[] secBytes = new byte[secBuf.readableBytes()];
                            secBuf.readBytes(secBytes);
                            md.update(secBytes);
                            rawBuf.clear();
                            net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData.STREAM_CODEC.encode(regBuf, pkt.lightData());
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
