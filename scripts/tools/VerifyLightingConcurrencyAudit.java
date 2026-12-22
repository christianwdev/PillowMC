package net.minecraft.world.level.lighting;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.IdleScratch;
import net.minecraft.util.StaticCache2D;
import net.minecraft.util.Util;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.craftbukkit.CraftChunk;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPluginLoader;
import org.spigotmc.CustomTimingsHandler;

/** Force the failure boundaries using real engine work and bounded rendezvous. */
public final class VerifyLightingConcurrencyAudit implements LightChunkGetter {
    private static final class Injected extends RuntimeException {}
    private static ChunkPos POS;
    private static SectionPos SEC;
    private Runnable lookup = () -> {};

    public BlockGetter getLevel() { return EmptyBlockGetter.INSTANCE; }
    public LightChunk getChunkForLighting(int x, int z) {
        lookup.run();
        return null;
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        POS = new ChunkPos(0, 0);
        SEC = SectionPos.of(POS, 0);
        try {
            var test = new VerifyLightingConcurrencyAudit();
            if (args.length > 0 && args[0].equals("parallel")) {
                test.parallelLayers();
                System.out.println("PARALLEL_LAYERS_OK workers=" + Util.maxAllowedExecutorThreads());
                return;
            }
            test.saturation();
            if (args.length > 0) {
                System.out.println("SATURATION_OK workers=" + Util.maxAllowedExecutorThreads());
                return;
            }
            test.batches();
            test.publication();
            test.scratch();
            occlusion();
            voidColumns();
            trampoline();
            hybridExecutor();
            shutdown();
            outbound();
            outboundFailures();
            timings();
            System.out.println("LIGHTING_CONCURRENCY_OK workers=" + Util.maxAllowedExecutorThreads());
        } finally {
            Util.shutdownExecutors();
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(Class<?> type, String name, Class<?>... params) throws Exception {
        Method m = type.getDeclaredMethod(name, params);
        m.setAccessible(true);
        return m;
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(10, TimeUnit.SECONDS), "latch timed out");
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    private void saturation() throws Exception {
        int workers = Util.maxAllowedExecutorThreads();
        check(Util.blockLightExecutor() == Util.backgroundExecutor(), "expected shared pool");
        var ready = new CountDownLatch(workers);
        var tasks = new CompletableFuture<?>[workers];
        for (int i = 0; i < workers; i++) {
            var engine = new LevelLightEngine(this, true, true);
            engine.updateSectionStatus(SEC, false);
            engine.checkBlock(BlockPos.ZERO);
            for (LightLayer kind : LightLayer.values()) {
                check(((LightEngine<?, ?>) engine.getLayerListener(kind)).hasPropagationWork(), "no propagation");
            }
            tasks[i] = CompletableFuture.runAsync(() -> {
                ready.countDown();
                await(ready);
                engine.runLightUpdates();
                check(!engine.hasLightWork(), "work left unpublished");
                for (LightLayer kind : LightLayer.values())
                    check(engine.getLayerListener(kind).getDataLayerData(SEC) != null, "missing " + kind);
            }, Util.backgroundExecutor());
        }
        CompletableFuture.allOf(tasks).get(15, TimeUnit.SECONDS);
    }

    private void parallelLayers() throws Exception {
        check(Util.maxAllowedExecutorThreads() >= 8 && Util.blockLightExecutor() != Util.backgroundExecutor()
                && field(LevelLightEngine.class, "PARALLEL_LIGHT_LAYERS").getBoolean(null), "parallel path disabled");
        var caller = Thread.currentThread();
        for (boolean fail : new boolean[]{false, true}) {
            var engine = new LevelLightEngine(this, true, true);
            engine.updateSectionStatus(SEC, false);
            engine.setLightEnabled(POS, true);
            engine.checkBlock(BlockPos.ZERO);
            var sky = new Injected();
            var block = new Injected();
            var entered = new CountDownLatch(2);
            var sawSky = new AtomicBoolean();
            var sawBlock = new AtomicBoolean();
            lookup = () -> {
                boolean onCaller = Thread.currentThread() == caller;
                if ((onCaller ? sawSky : sawBlock).compareAndSet(false, true)) entered.countDown();
                await(entered); // Each pass must start before the other can finish.
                if (fail) throw onCaller ? sky : block;
            };
            try {
                engine.runLightUpdates();
                check(!fail && !engine.hasLightWork(), "parallel update did not finish");
                for (var layer : LightLayer.values())
                    check(engine.getLayerListener(layer).getDataLayerData(SEC) != null, "unpublished " + layer);
            } catch (Injected error) {
                check(fail && error == sky && error.getSuppressed().length == 1
                        && error.getSuppressed()[0] instanceof CompletionException join && join.getCause() == block,
                        "parallel failure lost sky or block cause");
            } finally {
                lookup = () -> {};
            }
            check(entered.getCount() == 0, "layers did not overlap");
        }
    }

    private static LevelChunkSection section() {
        return new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
    }

    private static ProtoChunk chunk(LevelChunkSection... sections) {
        return chunkAt(POS, sections);
    }

    private static ProtoChunk chunkAt(ChunkPos pos, LevelChunkSection... sections) {
        return new ProtoChunk(pos, UpgradeData.EMPTY, sections, new ProtoChunkTicks<>(), new ProtoChunkTicks<>(),
                LevelHeightAccessor.create(0, sections.length * 16), null, null);
    }

    private ThreadedLevelLightEngine threaded(Executor executor) {
        return new ThreadedLevelLightEngine(this, null, false, new ConsecutiveExecutor(executor, "audit"), null);
    }

    private static Throwable failureOf(CompletableFuture<?> result) throws Exception {
        try {
            result.get(2, TimeUnit.SECONDS);
            throw new AssertionError("expected failure");
        } catch (ExecutionException expected) {
            return expected.getCause();
        }
    }

    private void batches() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var chunk = chunk(section());
        try (var worker = Executors.newSingleThreadExecutor()) {
            var engine = threaded(worker);
            lookup = () -> { entered.countDown(); await(release); };
            var lit = engine.lightChunk(chunk, false);
            try {
                await(entered);
                check(engine.hasLightWork() && !lit.isDone() && !chunk.isLightCorrect(), "premature idle");
            } finally {
                release.countDown();
            }
            lit.get(10, TimeUnit.SECONDS);
            worker.submit(() -> {}).get(10, TimeUnit.SECONDS);
            check(chunk.isLightCorrect() && !engine.hasLightWork(), "batch did not finish");
        }
        var pending = new ArrayDeque<Runnable>();
        var isolated = threaded(pending::add);
        var first = new Injected();
        var last = new Injected();
        var errors = new ArrayDeque<>(List.of(first, last));
        lookup = () -> { throw errors.remove(); };
        var badA = chunkAt(new ChunkPos(1, 0), section());
        var good = chunkAt(new ChunkPos(2, 0), section());
        var badB = chunkAt(new ChunkPos(3, 0), section());
        var a = isolated.lightChunk(badA, false);
        var b = isolated.lightChunk(good, true);
        var c = isolated.lightChunk(badB, false);
        pending.remove().run();
        check(pending.isEmpty() && errors.isEmpty() && failureOf(a) == first && failureOf(c) == last,
                "lost distinct preparation failures");
        check(b.get(2, TimeUnit.SECONDS) == good && good.isLightCorrect()
                && !badA.isLightCorrect() && !badB.isLightCorrect(), "failure crossed chunk boundary");

        var engine = threaded(pending::add);
        lookup = () -> { throw new Injected(); };
        // The old two-entry submission could straddle the 256-task boundary.
        for (int i = 0; i < 255; i++) engine.retainData(POS, false);
        var failed = engine.lightChunk(chunk, false);
        while (!pending.isEmpty()) pending.remove().run();
        check(failed.isCompletedExceptionally() && !chunk.isLightCorrect(), "failed PRE marked chunk lit");
        lookup = () -> {};
        var post = engine.lightChunk(chunk, true).thenRun(() ->
                check(engine.hasLightWork() && chunk.isLightCorrect(), "idle during post-update"));
        pending.remove().run();
        post.get(2, TimeUnit.SECONDS);
        check(chunk.isLightCorrect() && !engine.hasLightWork(), "retry stranded");

        // Suppress only the expected error reports from these two propagation faults.
        var logger = org.apache.logging.log4j.LogManager.getLogger(ThreadedLevelLightEngine.class);
        var previousLevel = logger.getLevel();
        var faults = new AtomicInteger();
        var preparationError = new Injected();
        var propagationError = new Injected();
        lookup = () -> {
            if (faults.getAndIncrement() == 0) throw preparationError;
            throw propagationError;
        };
        try {
            org.apache.logging.log4j.core.config.Configurator.setLevel(logger.getName(), org.apache.logging.log4j.Level.OFF);
            engine.updateSectionStatus(SEC, false);
            engine.checkBlock(BlockPos.ZERO);
            var both = engine.lightChunk(badA, false);
            var propagation = engine.lightChunk(chunk, true);
            pending.remove().run();
            check(failureOf(both) == preparationError && !badA.isLightCorrect()
                    && Arrays.equals(preparationError.getSuppressed(), new Throwable[]{propagationError}),
                    "lost combined preparation and propagation failures");
            check(failureOf(propagation) == propagationError && !chunk.isLightCorrect(), "failed propagation marked lit");
            check(pending.isEmpty() && engine.hasLightWork(), "failed batch spun or lost work");
            pending.remove().run(); // engine-only retry, no queued PRE/POST tasks
            check(faults.get() == 3 && pending.isEmpty(), "engine-only failure was not bounded");
        } finally {
            lookup = () -> {};
            org.apache.logging.log4j.core.config.Configurator.setLevel(logger.getName(), previousLevel);
        }
        engine.tryScheduleUpdate();
        pending.remove().run();
        check(!engine.hasLightWork() && !chunk.isLightCorrect(), "retry marked a failed chunk lit");

        var reject = new AtomicBoolean(true);
        var retry = threaded(command -> {
            if (reject.get()) throw new RejectedExecutionException();
            command.run();
        });
        retry.updateSectionStatus(SEC, false);
        try {
            retry.tryScheduleUpdate();
            throw new AssertionError("rejection swallowed");
        } catch (RejectedExecutionException expected) {}
        reject.set(false);
        retry.tryScheduleUpdate();
        check(!retry.hasLightWork() && retry.getLayerListener(LightLayer.BLOCK).getDataLayerData(SEC) != null,
                "rejected submission retained ownership");

        var closed = new ConsecutiveExecutor(Runnable::run, "closed light");
        var stopped = new ThreadedLevelLightEngine(this, null, false, closed, null);
        closed.close();
        stopped.retainData(POS, true);
        check(failureOf(stopped.lightChunk(chunk, true)) instanceof RejectedExecutionException
                && !stopped.hasLightWork() && !chunk.isLightCorrect(), "closed light queue stranded publication");

        var block = new BlockLightEngine(this);
        block.updateSectionStatus(SEC, false);
        block.checkBlock(BlockPos.ZERO);
        block.cachedSecChunk = chunk;
        block.cachedSecObj = chunk.getSection(0);
        block.currentFromLayer = new DataLayer(7);
        lookup = () -> { throw new Injected(); };
        try {
            block.runLightWorkOnly();
            throw new AssertionError("propagation did not fail");
        } catch (Injected expected) {}
        check(block.cachedSecChunk == null && block.cachedSecObj == null && block.currentFromLayer == null,
                "failed update retained caches");
        lookup = () -> {};
        block.runLightUpdates();
    }

    private void publication() throws Exception {
        byte[] bytes = new byte[2048];
        bytes[3] = 0x45;
        var compact = DataLayer.fromStorage(bytes);
        Field raw = field(DataLayer.class, "data");
        byte[] original = (byte[]) raw.get(compact);
        check(original.length < 2048, "fixture did not compact");
        var snapshot = method(CraftChunk.class, "snapshotLight", DataLayer.class, byte[].class);
        var copy = (byte[]) snapshot.invoke(null, compact, null);
        check(Arrays.equals(copy, bytes) && raw.get(compact) == original, "snapshot expanded published storage");
        copy[3] = 0;
        check(compact.get(6, 0, 0) == 5, "snapshot aliased published storage");
        var repeat = method(SkyLightSectionStorage.class, "repeatFirstLayer", DataLayer.class);
        var expanded = (DataLayer) repeat.invoke(null, compact);
        check(raw.get(compact) == original && expanded.get(6, 15, 0) == 5, "expanded published storage");
        for (LightEngine<?, ?> engine : List.of(new BlockLightEngine(this), new SkyLightEngine(this))) {
            LayerLightSectionStorage<?> storage = engine.storage;
            long key = SEC.asLong();
            storage.queueSectionData(key, compact);
            check(storage.createDataLayer(key) != compact, "aliased queued layer");
            storage.updateSectionStatus(key, false);
            storage.getDataLayerToWrite(key).set(6, 0, 0, 12);
            check(compact.get(6, 0, 0) == 5, "same-batch write escaped");
            engine.runLightWorkOnly();
            // Force reads in the entire interval between reconciliation and publication.
            var firstRead = new CountDownLatch(1);
            var published = new CountDownLatch(1);
            try (var reader = Executors.newSingleThreadExecutor()) {
                var snapshots = reader.submit(() -> {
                    var column = new DataLayer[1];
                    for (int i = 0; i < 2000; i++) {
                        storage.readPacketColumn(0, 0, 0, column);
                        for (DataLayer layer : new DataLayer[]{column[0], storage.getDataLayerData(key)}) {
                            check(layer != null, "missing packet/save section");
                            int v = layer.get(6, 0, 0);
                            check(v == 5 || v == 12, "unpublished value");
                            if (i == 0) check(v == 5, "early publication");
                            if (i > 1000) check(v == 12, "stale publication");
                        }
                        firstRead.countDown();
                        if (i == 1000) await(published);
                    }
                });
                try {
                    await(firstRead);
                    engine.swapSectionMapOnly();
                } finally {
                    published.countDown();
                }
                snapshots.get(10, TimeUnit.SECONDS);
            }
            check(!storage.queuedSections.containsKey(key), "promoted override retained");
            storage.queueSectionData(key, new DataLayer(9));
            engine.runLightWorkOnly();
            storage.queueSectionData(key, new DataLayer(14));
            engine.swapSectionMapOnly();
            check(storage.getDataLayerData(key).get(0, 0, 0) == 14, "retired newer override");
            engine.runLightUpdates();
            storage.installPrecomputedSection(key, new DataLayer(3));
            check(storage.sectionsAffectedByLightUpdates.size() == 27, "missed neighboring sections");
        }
    }

    private static GenerationChunkHolder holder(int x, int z, ChunkAccess chunk) {
        return new GenerationChunkHolder(new ChunkPos(x, z)) {
            public ChunkAccess getLatestChunk() { return chunk; }
            protected void addSaveDependency(CompletableFuture<?> sync) {}
            public int getTicketLevel() { return 0; }
            public int getQueueLevel() { return 0; }
        };
    }

    private void scratch() throws Exception {
        var work = (IdleScratch<?>) field(ParallelChunkLighter.class, "THREAD_WORK").get(null);
        Object ws = work.get();
        var dirty = field(ws.getClass(), "dirtyCount");
        var engine = new LevelLightEngine(this, true, false);
        var grid = StaticCache2D.create(0, 0, 1, (x, z) -> holder(x, z, chunk(section(), section())));
        var lower = section();
        lower.enableFlatStaging();
        lower.beginFastFlatFill(Blocks.AIR.defaultBlockState());
        lower.setBlockState(0, 0, 0, Blocks.GLOWSTONE.defaultBlockState());
        var upper = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null) {
            @Override public short[] getOrBuildEmissiveOffsets() {
                try {
                    check(dirty.getInt(ws) > 0, "failure must follow a real buffer write");
                } catch (IllegalAccessException e) { throw new AssertionError(e); }
                throw new Injected();
            }
        };
        upper.setBlockState(1, 2, 3, Blocks.GLOWSTONE.defaultBlockState());
        var center = chunk(lower, upper);
        for (boolean full : new boolean[]{false, true}) {
            try {
                if (full) ParallelChunkLighter.lightChunk(engine, grid, center);
                else ParallelChunkLighter.lightChunkSelfSources(engine, grid, center);
                throw new AssertionError("fault not reached");
            } catch (Injected expected) {}
            check(dirty.getInt(ws) == 0, "dirty buffers survived");
            for (String name : List.of("secBufs", "chunks", "sections", "secSingle", "secFlatIds", "outLayers"))
                for (Object ref : (Object[]) field(ws.getClass(), name).get(ws))
                    check(ref == null, "retained " + name);
            var recovered = ParallelChunkLighter.lightChunk(engine, grid, chunk(lower, section()));
            check(recovered.blockLayers[1].get(0, 0, 0) == 15 && recovered.blockLayers[1].get(1, 0, 0) == 14,
                    "poisoned worker");
        }

        // Directly exercise a horizontal crossing above an empty column. A dim
        // source must not overwrite existing sky, but must still reach dark cells.
        int slot = 4 * 4 + 1;
        ((boolean[]) field(ws.getClass(), "needsLightSec").get(ws))[slot] = true;
        var buf = (byte[]) method(ws.getClass(), "getWritableBuf", int.class).invoke(ws, slot);
        buf[0] = 15;
        method(ParallelChunkLighter.class, "propagateFromEmptySections", ws.getClass(), int.class, int.class,
                int.class, int.class, int.class, int.class, int.class, int.class)
                .invoke(null, ws, 16, 32, 16, 5, 8, 1, 4, 0);
        check(buf[0] == 15 && buf[256] == 8, "non-monotone sky crossing");
        method(ws.getClass(), "resetBuffers", int.class).invoke(ws, 4);

        for (Class<? extends ChunkAccess> type : List.of(LevelChunk.class, ImposterProtoChunk.class)) {
            var live = allocate(type);
            var unsafeGrid = StaticCache2D.create(0, 0, 1, (x, z) -> holder(x, z, live));
            check(ParallelChunkLighter.lightChunk(engine, unsafeGrid, center) == null, "read live neighbor");
            check(ParallelChunkLighter.lightChunk(engine, grid, live) == null, "read live center");
        }
    }

    private record Pair(BlockState from, BlockState to, boolean expected, long key) {}

    private static void occlusion() throws Exception {
        Method fast = method(ParallelChunkLighter.class, "isEdgeOccludedFast", boolean.class, BlockState.class,
                boolean.class, BlockState.class, int.class, BlockState[].class, int.class);
        var cache = (long[]) field(ParallelChunkLighter.class, "PAIR_OCCLUDE_CACHE").get(null);
        var pairs = new Pair[cache.length];
        var partial = new ArrayList<BlockState>();
        int d = Direction.EAST.ordinal();
        short[] masks = FlatBlockStateIndex.faceOcclusionMaskTable();
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int id = FlatBlockStateIndex.idOf(state);
            if (id >= 0 && (masks[id] & 0xc30) == 0x30) partial.add(state);
        }
        // Force competing answers into one physical slot, not just disjoint cache hits.
        for (BlockState a : partial) for (BlockState b : partial) {
            long key = (((long) FlatBlockStateIndex.idOf(a) << 20) | ((long) FlatBlockStateIndex.idOf(b) << 4) | d) + 1;
            int slot = (int) (((key ^ (key >>> 17)) * 0x9E3779B97F4A7C15L) >>> 52);
            boolean expected = Shapes.faceShapeOccludes(a.getFaceOcclusionShape(Direction.EAST),
                    b.getFaceOcclusionShape(Direction.WEST));
            var pair = new Pair(a, b, expected, key);
            if (pairs[slot] != null && pairs[slot].expected != expected) {
                var start = new CountDownLatch(4);
                try (var workers = Executors.newFixedThreadPool(4)) {
                    var results = new ArrayList<Future<?>>();
                    for (int i = 0; i < 4; i++) {
                        Pair p = (i & 1) == 0 ? pairs[slot] : pair;
                        results.add(workers.submit(() -> {
                            start.countDown();
                            await(start);
                            for (int j = 0; j < 25000; j++) {
                                boolean actual = (boolean) fast.invoke(null, false, p.from, false, p.to, -1, null, d);
                                check(actual == p.expected, "incorrect occlusion hit");
                            }
                            return null;
                        }));
                    }
                    for (var result : results) result.get(10, TimeUnit.SECONDS);
                }
                long keyInCache = cache[slot] & 0x3fffffffffffffffL;
                check(keyInCache == key || keyInCache == pairs[slot].key, "cache not exercised");
                return;
            }
            pairs[slot] = pair;
        }
        throw new AssertionError("no conflicting partial faces");
    }

    /** Native sky sources against a plain loop, including columns open to the void, whose height is Integer.MIN_VALUE. */
    private static void voidColumns() {
        if (!net.minecraft.util.PillowNativeSimd.hasLightSkySelfSources()) return;
        var random = new java.util.Random(5);
        byte[] damp = new byte[1], empty = {1};
        long start = System.nanoTime();
        for (int run = 0; run < 400; ++run) {
            int secMinY = -64 + 16 * random.nextInt(3);
            int voids = run == 0 ? 100 : random.nextInt(101);
            int[][] heights = {new int[256], new int[16], new int[16], new int[16], new int[16]}; // center, N, S, W, E
            for (int[] part : heights) {
                for (int i = 0; i < part.length; ++i) part[i] = random.nextInt(100) < voids ? Integer.MIN_VALUE : -64 + random.nextInt(60);
            }
            int[] center = heights[0];
            byte[] expected = new byte[4096];
            int queued = 0;
            boolean any = false, below = false;
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    int height = center[z << 4 | x];
                    any |= height <= secMinY + 15;
                    below |= height < secMinY;
                    int n = z == 0 ? heights[1][x] : center[(z - 1) << 4 | x], s = z == 15 ? heights[2][x] : center[(z + 1) << 4 | x];
                    int w = x == 0 ? heights[3][z] : center[z << 4 | x - 1], e = x == 15 ? heights[4][z] : center[z << 4 | x + 1];
                    for (int y = secMinY + 15; y >= Math.max(secMinY, height); --y) {
                        expected[(y & 15) << 8 | z << 4 | x] = 15;
                        if (y == height || y < n || y < s || y < w || y < e) ++queued;
                    }
                }
            }
            byte[] light = new byte[4096];
            int[] queue = new int[8192], state = new int[3];
            var heap = new java.lang.foreign.MemorySegment[5];
            for (int i = 0; i < 5; ++i) heap[i] = java.lang.foreign.MemorySegment.ofArray(heights[i]);
            int result = net.minecraft.util.PillowNativeSimd.lightSkySelfSourcesSegments(center, heap[0], heights[1], heap[1], heights[2], heap[2],
                    heights[3], heap[3], heights[4], heap[4], secMinY, -80, true, null, java.lang.foreign.MemorySegment.NULL,
                    damp, java.lang.foreign.MemorySegment.ofArray(damp), empty, java.lang.foreign.MemorySegment.ofArray(empty),
                    light, java.lang.foreign.MemorySegment.ofArray(light), 0, queue, java.lang.foreign.MemorySegment.ofArray(queue), 0,
                    state, java.lang.foreign.MemorySegment.ofArray(state));
            check(result == 0 && java.util.Arrays.equals(light, expected) && state[0] == queued, "native sky sources differ in run " + run);
            check((state[1] != 0) == any && (state[2] != 0) == (any && below), "native sky source state differs in run " + run);
        }
        check(System.nanoTime() - start < 10_000_000_000L, "native sky sources are too slow for columns open to the void");
    }

    private static void trampoline() {
        var executor = new ConsecutiveExecutor(Runnable::run, "trampoline");
        var calls = new AtomicInteger();
        var cause = new Injected();
        try {
            executor.schedule(() -> {
                executor.schedule(() -> { throw new Injected(); });
                for (int i = 0; i < 20000; i++) executor.schedule(calls::incrementAndGet);
                throw cause;
            });
            throw new AssertionError("lost task exception");
        } catch (Injected ex) {
            check(ex == cause && ex.getSuppressed().length == 1, "lost exception ordering");
        }
        check(calls.get() == 20000 && executor.size() == 0, "lost synchronous wakeup");
        executor.schedule(calls::incrementAndGet);
        check(calls.get() == 20001, "executor remained running");
    }

    private static void hybridExecutor() throws Exception {
        for (boolean retry : new boolean[]{false, true}) {
            var submissions = new AtomicInteger();
            var deferred = new ArrayDeque<Runnable>();
            var taskFailure = new RejectedExecutionException("task");
            var calls = new AtomicInteger();
            var hybrid = new ConsecutiveExecutor(command -> {
                int attempt = submissions.incrementAndGet();
                if (retry && attempt == 1) throw new RejectedExecutionException("submit");
                if (attempt == (retry ? 2 : 1)) command.run();
                else deferred.add(command);
            }, "hybrid");
            try {
                hybrid.schedule(() -> {
                    hybrid.schedule(calls::incrementAndGet);
                    throw taskFailure;
                });
                throw new AssertionError("task rejection swallowed");
            } catch (RejectedExecutionException error) {
                check(error == taskFailure, "wrong rejection");
            }
            check(deferred.size() == 1 && hybrid.hasWork(), "duplicated or stripped live runner");
            deferred.remove().run();
            check(calls.get() == 1 && hybrid.size() == 0, "lost handoff");
        }

        var reject = new AtomicBoolean();
        var rejection = new RejectedExecutionException("resubmit");
        var executor = new ConsecutiveExecutor(command -> {
            if (reject.get()) throw rejection;
            command.run();
        }, "resubmit");
        var original = new Injected();
        var calls = new AtomicInteger();
        try {
            executor.schedule(() -> {
                executor.schedule(calls::incrementAndGet);
                reject.set(true);
                throw original;
            });
            throw new AssertionError("lost original failure");
        } catch (Injected ex) {
            check(ex == original && Arrays.equals(ex.getSuppressed(), new Throwable[]{rejection}),
                    "resubmission masked original failure");
        }
        reject.set(false);
        executor.schedule(calls::incrementAndGet);
        check(calls.get() == 2, "resubmission did not recover");

        var dispatch = new ArrayDeque<Runnable>();
        var work = new ArrayDeque<Runnable>();
        var worker = new ConsecutiveExecutor(work::add, "closing");
        var dispatcher = new ChunkTaskDispatcher(worker, dispatch::add);
        var accepted = worker.<Integer>scheduleWithResult(f -> f.complete(7));
        dispatcher.submit(calls::incrementAndGet, 0L, () -> 0);
        dispatcher.close();
        while (!dispatch.isEmpty()) dispatch.remove().run();
        while (!work.isEmpty()) work.remove().run();
        worker.schedule(calls::incrementAndGet);
        var late = worker.scheduleWithResult(f -> f.complete(null));
        check(accepted.get(2, TimeUnit.SECONDS) == 7 && failureOf(late) instanceof RejectedExecutionException
                && calls.get() == 2 && worker.size() == 0 && !dispatcher.hasWork(), "dispatcher close leaked work");
    }

    // Bypass world and network startup only. Exercise the actual server queue,
    // execute(), managedBlock(), and shutdown boundary on a dedicated instance.
    private static <T> T allocate(Class<T> type) throws Exception {
        var unsafe = Class.forName("sun.misc.Unsafe");
        return type.cast(unsafe.getMethod("allocateInstance", Class.class)
                .invoke(field(unsafe, "theUnsafe").get(null), type));
    }

    private static DedicatedServer server(Queue<TickTask> queue) throws Exception {
        var server = allocate(DedicatedServer.class);
        field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
        field(MinecraftServer.class, "stopLock").set(server, new Object());
        field(MinecraftServer.class, "taskSubmissions").set(server, new AtomicLong());
        field(BlockableEventLoop.class, "pendingRunnables").set(server, queue);
        return server;
    }

    private static void shutdown() throws Exception {
        var server = server(new ConcurrentLinkedQueue<>());
        var drain = method(MinecraftServer.class, "drainStoppingTasks");
        var order = new ArrayList<Integer>();
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(() -> {
                server.execute(() -> {
                    check(server.isSameThread(), "executed on worker");
                    order.add(1);
                    server.execute(() -> order.add(3));
                });
                server.execute(() -> order.add(2));
            }).get(10, TimeUnit.SECONDS);
            drain.invoke(server);
            check(order.equals(List.of(1, 2, 3)), "lost task or out of order");
            server.execute(() -> server.execute(() -> order.add(4)));
            check(order.equals(List.of(1, 2, 3, 4)), "nested server close callback was queued");
            worker.submit(() -> {
                try {
                    server.execute(() -> order.add(5));
                    throw new AssertionError("accepted after final drain");
                } catch (RejectedExecutionException expected) {}
            }).get(10, TimeUnit.SECONDS);
            check(server.getPendingTasksCount() == 0 && order.size() == 4, "late worker task ran");
        }

        // Hold a producer inside add() until the shutdown hook observes an empty queue.
        var reserved = new CountDownLatch(1);
        var emptyPoll = new CountDownLatch(1);
        var queue = new ConcurrentLinkedQueue<TickTask>() {
            @Override public boolean add(TickTask task) {
                reserved.countDown();
                await(emptyPoll);
                return super.add(task);
            }
            @Override public TickTask peek() {
                TickTask task = super.peek();
                if (task == null) emptyPoll.countDown();
                return task;
            }
            @Override public int size() { throw new AssertionError("linear queue scan during shutdown"); }
        };
        var hooked = server(queue);
        var executed = new AtomicInteger();
        var accepted = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(5)) {
            var producers = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) producers.add(pool.submit(() -> {
                for (int n = 0; n < 1000; n++) {
                    try {
                        hooked.execute(executed::incrementAndGet);
                        accepted.incrementAndGet();
                    } catch (RejectedExecutionException closed) {
                        break;
                    }
                }
            }));
            await(reserved);
            pool.submit(() -> {
                check(!hooked.isSameThread(), "expected off-thread shutdown hook");
                drain.invoke(hooked);
                var callback = new AtomicReference<Thread>();
                hooked.execute(() -> hooked.execute(() -> callback.set(Thread.currentThread())));
                check(callback.get() == Thread.currentThread(), "shutdown hook could not execute inline");
                return null;
            }).get(10, TimeUnit.SECONDS);
            for (var producer : producers) producer.get(10, TimeUnit.SECONDS);
            check(accepted.get() > 0 && executed.get() == accepted.get() && queue.isEmpty(),
                    "shutdown stranded an admitted task");
        }
    }

    private static Object queued(Class<?> type, Object value) throws Exception {
        var ctor = Class.forName(Connection.class.getName() + "$QueuedPacket").getDeclaredConstructor(type);
        ctor.setAccessible(true);
        return ctor.newInstance(value);
    }

    @SuppressWarnings("unchecked")
    private static void outbound() throws Exception {
        // Plugins may write to the channel without flushing. Stock flushes every tick, so the packet leaves on the next one.
        var quiet = new Connection(PacketFlow.SERVERBOUND);
        var plugin = new EmbeddedChannel();
        quiet.channel = plugin;
        quiet.tick();
        plugin.write(io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{42}));
        check(plugin.outboundMessages().isEmpty(), "test packet left without a flush");
        quiet.tick();
        plugin.runPendingTasks();
        check(plugin.outboundMessages().size() == 1, "plugin packet was not sent by the next tick");
        // A closed channel has nothing to flush, whatever handlers plugins added.
        plugin.pipeline().addLast(new ChannelDuplexHandler() {});
        plugin.finishAndReleaseAll();
        plugin.pipeline().addLast(new ChannelDuplexHandler() {});
        quiet.tick();
        check(((Queue<Object>) field(Connection.class, "outboundQueue").get(quiet)).isEmpty(), "flush queued for a closed channel");

        var connection = new Connection(PacketFlow.SERVERBOUND);
        var channel = new EmbeddedChannel();
        connection.channel = channel;
        var queue = (Queue<Object>) field(Connection.class, "outboundQueue").get(connection);
        var scheduled = (AtomicBoolean) field(Connection.class, "drainScheduled").get(connection);
        var cause = new Injected();
        queue.add(queued(Runnable.class, (Runnable) () -> { throw cause; }));
        var barrier = new CompletableFuture<Void>();
        queue.add(queued(CompletableFuture.class, barrier));
        var packet = Class.forName(Connection.class.getName() + "$QueuedPacket")
                .getDeclaredConstructor(Packet.class, ChannelFutureListener.class, boolean.class);
        packet.setAccessible(true);
        var failed = new CompletableFuture<Throwable>();
        queue.add(packet.newInstance(new ClientboundKeepAlivePacket(42),
                (ChannelFutureListener) f -> failed.complete(f.cause()), true));
        scheduled.set(true);
        try {
            ((Runnable) field(Connection.class, "drainTask").get(connection)).run();
            throw new AssertionError("pipeline error swallowed");
        } catch (Injected expected) {
            check(expected == cause, "unexpected drain error");
        }
        channel.runPendingTasks();
        check(barrier.isCompletedExceptionally() && failed.get(2, TimeUnit.SECONDS) == cause,
                "stranded barrier or packet");
        check(!channel.isOpen() && !scheduled.get() && queue.isEmpty(), "leaked drain ownership");
        channel.finishAndReleaseAll();

        var group = new DefaultEventLoopGroup(1);
        var local = new LocalChannel();
        var gate = new CountDownLatch(1);
        try {
            group.register(local).sync();
            var ordered = new Connection(PacketFlow.SERVERBOUND);
            ordered.channel = local;
            var actions = (Queue<Object>) field(Connection.class, "outboundQueue").get(ordered);
            var listeners = field(io.netty.util.concurrent.DefaultPromise.class, "listeners");
            Object before = listeners.get(local.closeFuture());
            var count = new AtomicInteger();
            for (int i = 1; i <= 128; i++) {
                actions.add(queued(Runnable.class, (Runnable) count::incrementAndGet));
                ordered.setupCompression(-1, false);
                check(count.get() == i, "transition overtook queued action");
                check(listeners.get(local.closeFuture()) == before, "transition leaked close listener");
            }
            // Hold the real event loop past the deadline. The caller must fail
            // without waiting for close() to run on that same loop.
            var blocked = new CountDownLatch(1);
            local.eventLoop().execute(() -> { blocked.countDown(); await(gate); });
            await(blocked);
            actions.add(queued(Runnable.class, (Runnable) count::incrementAndGet));
            try {
                ordered.setupCompression(-1, false);
                throw new AssertionError("stalled transition succeeded");
            } catch (ChannelException expected) {
                check(expected.getCause() instanceof TimeoutException, "wrong timeout cause");
            }
            gate.countDown();
            check(local.closeFuture().await(3, TimeUnit.SECONDS) && count.get() == 128, "late action executed");
        } finally {
            gate.countDown();
            local.close();
            group.shutdownGracefully(0, 3, TimeUnit.SECONDS).sync();
        }
    }

    @SuppressWarnings("unchecked")
    private static Queue<Object> writes(Connection connection) throws Exception {
        return (Queue<Object>) field(Connection.class, "outboundQueue").get(connection);
    }

    private static void outboundFailures() throws Exception {
        var scheduled = field(Connection.class, "drainScheduled");
        var drain = field(Connection.class, "drainTask");
        var packet = Class.forName(Connection.class.getName() + "$QueuedPacket")
                .getDeclaredConstructor(Packet.class, ChannelFutureListener.class, boolean.class);
        packet.setAccessible(true);

        var inactive = new Connection(PacketFlow.SERVERBOUND);
        var closed = new EmbeddedChannel(inactive);
        var pending = new CompletableFuture<Void>();
        var listener = new CompletableFuture<Throwable>();
        writes(inactive).add(queued(CompletableFuture.class, pending));
        writes(inactive).add(packet.newInstance(new ClientboundKeepAlivePacket(1),
                (ChannelFutureListener) f -> listener.complete(f.cause()), true));
        ((AtomicBoolean) scheduled.get(inactive)).set(true);
        closed.close().sync();
        closed.runPendingTasks();
        var closeCause = failureOf(pending);
        check(closeCause instanceof java.nio.channels.ClosedChannelException
                && listener.get(2, TimeUnit.SECONDS) == closeCause && writes(inactive).isEmpty()
                && !((AtomicBoolean) scheduled.get(inactive)).get(), "channelInactive stranded writes");
        closed.finishAndReleaseAll();

        var flushError = new Injected();
        var flushing = new Connection(PacketFlow.SERVERBOUND);
        var broken = new EmbeddedChannel() {
            @Override public io.netty.channel.Channel flush() { throw flushError; }
        };
        flushing.channel = broken;
        var active = new CompletableFuture<Void>();
        writes(flushing).add(queued(CompletableFuture.class, active));
        field(Connection.class, "eventLoopUnflushed").setBoolean(flushing, true);
        try {
            ((Runnable) drain.get(flushing)).run();
            throw new AssertionError("flush failure swallowed");
        } catch (Injected error) {
            check(error == flushError && failureOf(active) == error && !broken.isOpen(), "lost active barrier");
        }
        broken.finishAndReleaseAll();

        var ordered = new Connection(PacketFlow.SERVERBOUND);
        var write = new AtomicReference<ChannelPromise>();
        var attempts = new AtomicInteger();
        var delayed = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                attempts.incrementAndGet();
                write.set(promise);
            }
        });
        ordered.channel = delayed;
        var listenerError = new Injected();
        var after = new CompletableFuture<Throwable>();
        writes(ordered).add(packet.newInstance(new ClientboundKeepAlivePacket(2),
                (ChannelFutureListener) f -> { throw listenerError; }, true));
        writes(ordered).add(packet.newInstance(new ClientboundKeepAlivePacket(3),
                (ChannelFutureListener) f -> after.complete(f.cause()), true));
        ((AtomicBoolean) scheduled.get(ordered)).set(true);
        ((Runnable) drain.get(ordered)).run();
        var awaiting = field(Connection.class, "awaitingListenerBarrier");
        check(awaiting.getBoolean(ordered) && attempts.get() == 1, "listener barrier not pending");
        write.get().setSuccess();
        delayed.runPendingTasks();
        check(attempts.get() == 1 && after.get(2, TimeUnit.SECONDS) == listenerError && !delayed.isOpen()
                && !awaiting.getBoolean(ordered) && !((AtomicBoolean) scheduled.get(ordered)).get(),
                "listener failure allowed a later packet through");
        delayed.finishAndReleaseAll();

        // Enqueue a barrier during close, after abort has exhausted the queue.
        // The final recheck now has to schedule on a rejecting event loop.
        var rejected = new RejectedExecutionException("event loop stopped");
        var original = new Injected();
        var retry = new Connection(PacketFlow.SERVERBOUND);
        var late = new CompletableFuture<Void>();
        var entry = queued(CompletableFuture.class, late);
        var queue = writes(retry);
        var loader = VerifyLightingConcurrencyAudit.class.getClassLoader();
        var loop = (EventLoop) Proxy.newProxyInstance(loader, new Class<?>[]{EventLoop.class}, (p, m, args) -> {
            if (m.getName().equals("execute")) throw rejected;
            throw new AssertionError(m);
        });
        var backing = new EmbeddedChannel();
        retry.channel = (io.netty.channel.Channel) Proxy.newProxyInstance(loader,
                new Class<?>[]{io.netty.channel.Channel.class}, (p, m, args) -> {
                    if (m.getName().equals("eventLoop")) return loop;
                    if (m.getName().equals("close") && backing.isOpen()) queue.add(entry);
                    return m.invoke(backing, args);
                });
        queue.add(queued(Runnable.class, (Runnable) () -> { throw original; }));
        ((AtomicBoolean) scheduled.get(retry)).set(true);
        try {
            ((Runnable) drain.get(retry)).run();
            throw new AssertionError("drain failure swallowed");
        } catch (Injected error) {
            check(error == original && Arrays.equals(error.getSuppressed(), new Throwable[]{rejected})
                    && failureOf(late) == rejected && queue.isEmpty() && !((AtomicBoolean) scheduled.get(retry)).get(),
                    "reschedule rejection masked failure or stranded a barrier");
        }
        backing.finishAndReleaseAll();
    }

    public static final class TestEvent extends Event {
        public HandlerList getHandlers() { throw new UnsupportedOperationException(); }
    }

    public static final class ThrowingListener implements Listener {
        public void direct(TestEvent event) { throw new Injected(); }
        public static void reflective(TestEvent event) { throw new Injected(); }
    }

    private static void timings() throws Exception {
        ClassLoader loader = VerifyLightingConcurrencyAudit.class.getClassLoader();
        var manager = Proxy.newProxyInstance(loader, new Class<?>[]{PluginManager.class},
                (proxy, m, args) -> m.getName().equals("useTimings"));
        var server = (Server) Proxy.newProxyInstance(loader, new Class<?>[]{Server.class},
                (proxy, m, args) -> m.getName().equals("getPluginManager") ? manager : null);
        Field bukkit = field(Bukkit.class, "server");
        Object previous = bukkit.get(null);
        bukkit.set(null, server);
        try {
            var factory = method(JavaPluginLoader.class, "getOrCreateDirectInvoker", Method.class, Class.class);
            for (boolean direct : new boolean[]{true, false}) {
                var handler = ThrowingListener.class.getMethod(direct ? "direct" : "reflective", TestEvent.class);
                Object invoker = factory.invoke(null, handler, TestEvent.class);
                check((invoker != null) == direct, "wrong listener dispatch");
                var parent = new CustomTimingsHandler("parent");
                var timer = new CustomTimingsHandler("audit", parent);
                var ctor = Class.forName(JavaPluginLoader.class.getName() +
                        (direct ? "$DirectEventExecutor" : "$ReflectiveEventExecutor")).getDeclaredConstructors()[0];
                ctor.setAccessible(true);
                var executor = (EventExecutor) (direct
                        ? (ctor.getParameterCount() == 6
                                ? ctor.newInstance(TestEvent.class, ThrowingListener.class, null, timer, invoker, server)
                                : ctor.newInstance(TestEvent.class, ThrowingListener.class, timer, invoker, server))
                        : ctor.newInstance(TestEvent.class, timer, handler, server));
                for (int i = 1; i <= 5; i++) {
                    try {
                        executor.execute(new ThrowingListener(), new TestEvent());
                        throw new AssertionError("listener exception swallowed");
                    } catch (EventException ex) {
                        check(ex.getCause() instanceof Injected, "wrong listener cause");
                    }
                    for (var timing : List.of(timer, parent)) {
                        check(field(CustomTimingsHandler.class, "timingDepth").getLong(timing) == 0 &&
                                field(CustomTimingsHandler.class, "count").getLong(timing) == i,
                                "unbalanced timings, direct=" + direct);
                    }
                }
            }
        } finally {
            bukkit.set(null, previous);
        }
    }
}
