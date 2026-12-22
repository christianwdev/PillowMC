package net.minecraft.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.MessageToByteEncoder;
import io.netty.util.ResourceLeakDetector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkWorldgenLock;
import net.minecraft.util.IdleScratch;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.FastChunkDeserializer;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import org.bukkit.craftbukkit.scheduler.CraftScheduler;
import org.bukkit.craftbukkit.scheduler.CraftTask;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.RegisteredListener;
import sun.misc.Unsafe;

/**
 * Comprehensive safety, failure-resilience, fuzzing, and ABI-parity verifier
 * covering all Safety Wave S1+S2 fixes and critical DoS/corruption boundaries.
 */
public final class VerifySafetyHardening {
    private static final Unsafe UNSAFE;
    static {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            UNSAFE = (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    /** Chunk futures can finish on workers, so every callback queued there must still run. */
    private static void testChunkCallbacksFromWorkers() throws Exception {
        var executor = new net.minecraft.server.level.ChunkMap.CallbackExecutor();
        int threads = 4;
        int perThread = 100_000;
        var ran = new java.util.concurrent.atomic.AtomicInteger();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            workers[t] = new Thread(() -> {
                try {
                    for (int i = 0; i < perThread; i++) executor.execute(ran::incrementAndGet);
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
        }
        for (Thread worker : workers) worker.start();
        for (Thread worker : workers) {
            while (worker.isAlive()) executor.run();
        }
        executor.run();
        if (failure.get() != null) throw new AssertionError("Queueing a chunk callback failed", failure.get());
        if (ran.get() != threads * perThread) throw new AssertionError("Lost chunk callbacks: ran " + ran.get());
    }

    public static void main(String[] args) throws Exception {
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            testCompressionDecoderFuzzAndRecovery();
            testVarint21LengthFieldPrependerContract();
            testConnectionNonBlockingPipelineAndDisconnect();
            testFastChunkDeserializerHostileFuzz();
            testIdleScratchAndRegionStorageLifecycle();
            testChunkWorldgenLockRejectionCascade();
            testDataLayerAndVoxelShapeGuards();
            testSchedulerTorchWalkUtf8RegisteredListener();
            testWaveRBreakthroughs();
            testPillowConfigContract();
            testWaveSStorageAndSectionCache();
            testWaveTBreakthroughs();
            testWaveUBreakthroughs();
            testWaveVBreakthroughs();
            testDevToolingAndConfigUplift();
            testWaves22To29HydrogenHardening();
            testChunkCallbacksFromWorkers();
            System.out.println("SAFETY_HARDENING_OK 17_suites_passed");
        } finally {
            Util.shutdownExecutors();
        }
    }

    // 1. CompressionDecoder fuzzing: corrupt zlib, recovery, zip-bomb rejection, composite ByteBuf, refCnt leak check
    private static void testCompressionDecoderFuzzAndRecovery() throws Exception {
        Random rng = new Random(0x5AF371L);
        byte[] samplePayload = new byte[1024];
        for (int i = 0; i < samplePayload.length; i++) samplePayload[i] = (byte) ((i * 31) ^ (i >>> 3));
        byte[] validZlib = deflateZlib(samplePayload);

        // 1a. Valid contiguous + composite round-trip
        EmbeddedChannel ch = new EmbeddedChannel(new CompressionDecoder(256, true));
        try {
            ByteBuf frame = Unpooled.buffer();
            VarInt.write(frame, samplePayload.length);
            frame.writeBytes(validZlib);
            check(ch.writeInbound(frame), "valid compressed packet must decode");
            ByteBuf out = ch.readInbound();
            check(out != null && out.readableBytes() == samplePayload.length, "decoded length mismatch");
            byte[] got = new byte[out.readableBytes()];
            out.readBytes(got);
            out.release();
            check(Arrays.equals(got, samplePayload), "decoded bytes mismatch");
            check(frame.refCnt() == 0, "input frame leaked");

            // Uncompressed (VarInt 0)
            byte[] small = new byte[64];
            rng.nextBytes(small);
            ByteBuf raw = Unpooled.buffer();
            VarInt.write(raw, 0);
            raw.writeBytes(small);
            check(ch.writeInbound(raw), "uncompressed packet must decode");
            ByteBuf outRaw = ch.readInbound();
            byte[] gotRaw = new byte[outRaw.readableBytes()];
            outRaw.readBytes(gotRaw);
            outRaw.release();
            check(Arrays.equals(gotRaw, small), "uncompressed bytes mismatch");

            // Composite ByteBuf (fragmented compressed stream)
            int split = validZlib.length / 2;
            ByteBuf p1 = Unpooled.buffer();
            VarInt.write(p1, samplePayload.length);
            p1.writeBytes(validZlib, 0, split);
            ByteBuf p2 = Unpooled.wrappedBuffer(validZlib, split, validZlib.length - split);
            CompositeByteBuf comp = Unpooled.compositeBuffer(2).addComponents(true, p1, p2);
            check(ch.writeInbound(comp), "composite compressed packet must decode");
            ByteBuf outComp = ch.readInbound();
            byte[] gotComp = new byte[outComp.readableBytes()];
            outComp.readBytes(gotComp);
            outComp.release();
            check(Arrays.equals(gotComp, samplePayload), "composite decoded bytes mismatch");
        } finally {
            ch.finishAndReleaseAll();
        }

        // 1b. Explicit structural corruptions (must throw DecoderException) + 60 random fuzz frames (zero leaks/crashes)
        byte[][] mustFail = {
            new byte[]{0x00, 0x00, 0x00, 0x00},             // invalid CMF
            new byte[]{(byte) 0x78, (byte) 0x9C},           // truncated header-only
            new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, // invalid header/stream
            Arrays.copyOf(validZlib, Math.max(4, validZlib.length / 3)), // severely truncated stream
        };
        for (int i = 0; i < mustFail.length; i++) {
            EmbeddedChannel badCh = new EmbeddedChannel(new CompressionDecoder(256, true));
            try {
                ByteBuf bad = Unpooled.buffer();
                VarInt.write(bad, samplePayload.length);
                bad.writeBytes(mustFail[i]);
                boolean threw = false;
                try {
                    badCh.writeInbound(bad);
                } catch (DecoderException expected) {
                    threw = true;
                }
                check(threw, "structural corrupt zlib case #" + i + " must throw DecoderException");
                check(bad.refCnt() == 0, "structural corrupt frame #" + i + " leaked");
            } finally {
                try { badCh.finishAndReleaseAll(); } catch (DecoderException ignored) {}
            }
        }
        int rejected = 0;
        for (int i = 0; i < 60; i++) {
            EmbeddedChannel badCh = new EmbeddedChannel(new CompressionDecoder(256, true));
            try {
                byte[] mutated = Arrays.copyOf(validZlib, Math.max(1, validZlib.length - (i % 5)));
                int flips = 1 + (i % 4);
                for (int f = 0; f < flips; f++) {
                    mutated[rng.nextInt(mutated.length)] ^= (byte) (1 + rng.nextInt(254));
                }
                ByteBuf bad = Unpooled.buffer();
                VarInt.write(bad, samplePayload.length);
                bad.writeBytes(mutated);
                try {
                    badCh.writeInbound(bad);
                    ByteBuf maybe = badCh.readInbound();
                    if (maybe != null) maybe.release();
                } catch (DecoderException expected) {
                    rejected++;
                }
                check(bad.refCnt() == 0, "corrupt frame leaked at case " + i);
            } finally {
                try { badCh.finishAndReleaseAll(); } catch (DecoderException ignored) {}
            }
        }
        check(rejected >= 10, "expected >=10 random corrupt zlib frames to throw DecoderException, got " + rejected);

        // Threshold below 256 & zip bomb (> 8 MiB), each on its own channel + direct decode() recovery test
        for (int declaredLen : new int[]{100, 16 * 1024 * 1024}) {
            EmbeddedChannel limitCh = new EmbeddedChannel(new CompressionDecoder(256, true));
            ByteBuf frame = Unpooled.buffer();
            boolean threw = false;
            try {
                VarInt.write(frame, declaredLen);
                frame.writeBytes(validZlib);
                try { limitCh.writeInbound(frame); } catch (DecoderException e) { threw = true; }
            } finally {
                try { limitCh.finishAndReleaseAll(); } catch (DecoderException ignored) {}
            }
            check(threw && frame.refCnt() == 0, "limit violation " + declaredLen + " must fail without leak");
        }
        // Recovery: same CompressionDecoder instance recovers cleanly after a corrupt decode() error (inflater.reset() in finally)
        CompressionDecoder reusable = new CompressionDecoder(256, true);
        EmbeddedChannel recCh = new EmbeddedChannel(reusable);
        try {
            ByteBuf bad = Unpooled.buffer();
            VarInt.write(bad, samplePayload.length);
            bad.writeBytes(new byte[]{0x00, 0x01, 0x02, 0x03});
            boolean threwBad = false;
            try { recCh.writeInbound(bad); } catch (DecoderException e) { threwBad = true; }
            check(threwBad && bad.refCnt() == 0, "corrupt packet before recovery must throw without leak");

            ByteBuf good = Unpooled.buffer();
            VarInt.write(good, samplePayload.length);
            good.writeBytes(validZlib);
            check(recCh.writeInbound(good), "decoder must recover cleanly after corrupt zlib via inflater.reset()");
            ByteBuf recovered = recCh.readInbound();
            byte[] got = new byte[recovered.readableBytes()];
            recovered.readBytes(got);
            recovered.release();
            check(Arrays.equals(got, samplePayload), "recovered payload mismatch");
        } finally {
            recCh.finishAndReleaseAll();
        }
    }

    // 2. Varint21LengthFieldPrepender ABI: MessageToByteEncoder superclass, encode(), subclass override, oversized release
    private static void testVarint21LengthFieldPrependerContract() throws Exception {
        Varint21LengthFieldPrepender prepender = new Varint21LengthFieldPrepender();
        check(prepender instanceof MessageToByteEncoder, "Varint21LengthFieldPrepender must extend MessageToByteEncoder");

        int[] sizes = {0, 1, 63, 64, 65, 128, 16384};
        for (int sz : sizes) {
            byte[] payload = new byte[sz];
            for (int i = 0; i < sz; i++) payload[i] = (byte) (i * 13 + 7);

            ByteBuf directIn = Unpooled.wrappedBuffer(payload);
            ByteBuf directOut = Unpooled.buffer();
            prepender.encode(null, directIn, directOut);
            byte[] expected = new byte[directOut.readableBytes()];
            directOut.readBytes(expected);
            directOut.release();

            EmbeddedChannel ch = new EmbeddedChannel(prepender);
            try {
                ByteBuf msg = Unpooled.buffer(sz).writeBytes(payload);
                check(ch.writeOutbound(msg), "writeOutbound failed for size " + sz);
                ByteBuf actualBuf = ch.readOutbound();
                byte[] actual = new byte[actualBuf.readableBytes()];
                actualBuf.readBytes(actual);
                actualBuf.release();
                check(Arrays.equals(actual, expected), "write() vs encode() mismatch for size " + sz);
                check(msg.refCnt() == 0, "input buffer leaked for size " + sz);
            } finally {
                ch.finishAndReleaseAll();
            }
        }

        // Custom subclass overriding encode() must not be bypassed
        AtomicInteger customEncodeCalls = new AtomicInteger();
        Varint21LengthFieldPrepender custom = new Varint21LengthFieldPrepender() {
            @Override
            protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) {
                customEncodeCalls.incrementAndGet();
                super.encode(ctx, msg, out);
            }
        };
        EmbeddedChannel customCh = new EmbeddedChannel(custom);
        try {
            ByteBuf msg = Unpooled.wrappedBuffer(new byte[128]);
            check(customCh.writeOutbound(msg), "subclass writeOutbound failed");
            ByteBuf out = customCh.readOutbound();
            if (out != null) out.release();
            check(customEncodeCalls.get() == 1, "subclass encode() override was bypassed");
        } finally {
            customCh.finishAndReleaseAll();
        }

        // Oversized packet must throw EncoderException and release input
        EmbeddedChannel bigCh = new EmbeddedChannel(new Varint21LengthFieldPrepender());
        try {
            ByteBuf huge = Unpooled.buffer(1 << 21).writerIndex(1 << 21);
            boolean threw = false;
            try { bigCh.writeOutbound(huge); } catch (EncoderException e) { threw = true; }
            check(threw && huge.refCnt() == 0, "oversized packet must throw EncoderException and release buffer");
        } finally {
            bigCh.finishAndReleaseAll();
        }
    }

    // 3. Connection non-blocking off-loop pipeline change under stalled listener barrier + event-loop disconnect FIFO
    private static void testConnectionNonBlockingPipelineAndDisconnect() throws Exception {
        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        LocalChannel channel = new LocalChannel();
        try {
            AtomicReference<ChannelPromise> heldPromise = new AtomicReference<>();
            CountDownLatch writeObserved = new CountDownLatch(1);
            List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());

            group.register(channel).sync();
            channel.pipeline().addLast("stall", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    if (heldPromise.compareAndSet(null, promise)) {
                        writeObserved.countDown();
                        // Deliberately hold promise uncompleted to simulate a stalled zero-window TCP peer!
                        return;
                    }
                    promise.setSuccess();
                }
            });
            channel.pipeline().addLast("splitter", new ChannelOutboundHandlerAdapter());
            channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());

            Connection conn = new Connection(PacketFlow.SERVERBOUND);
            conn.channel = channel;

            // Send flushed packet with listener -> event loop sets awaitingListenerBarrier=true
            CountDownLatch listenerRan = new CountDownLatch(1);
            conn.send(new ClientboundKeepAlivePacket(42L), (ChannelFutureListener) f -> {
                order.add("listener");
                listenerRan.countDown();
            }, true);
            check(writeObserved.await(2, TimeUnit.SECONDS), "stalled write was not observed");

            // Wait briefly for event loop to register the listener barrier
            Field awaitingF = Connection.class.getDeclaredField("awaitingListenerBarrier");
            awaitingF.setAccessible(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!awaitingF.getBoolean(conn) && System.nanoTime() < deadline) Thread.yield();
            check(awaitingF.getBoolean(conn), "awaitingListenerBarrier was not set");

            // Off-event-loop setupCompression must return IMMEDIATELY (<250ms), NOT block 5 seconds!
            long t0 = System.nanoTime();
            conn.setupCompression(256, true);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(elapsedMs < 250, "setupCompression blocked main thread under stalled peer: " + elapsedMs + "ms");
            check(channel.pipeline().get("compress") == null, "compression installed prematurely ahead of stalled listener!");

            // Also test event-loop disconnect while awaitingListenerBarrier == true (must defer via CLOSE_SENTINEL!)
            CountDownLatch disconnectSubmitted = new CountDownLatch(1);
            channel.eventLoop().execute(() -> {
                conn.disconnect(net.minecraft.network.chat.Component.literal("fifo"));
                disconnectSubmitted.countDown();
            });
            check(disconnectSubmitted.await(2, TimeUnit.SECONDS), "event-loop disconnect timed out");
            check(channel.isOpen(), "event-loop disconnect closed channel prematurely before listener completed!");

            // Release stalled promise -> listener runs, then compression installs, then channel closes!
            channel.eventLoop().execute(() -> heldPromise.get().setSuccess());
            check(listenerRan.await(2, TimeUnit.SECONDS), "listener never completed");
            check(channel.closeFuture().await(2, TimeUnit.SECONDS), "deferred disconnect never closed channel");
            check(order.equals(List.of("listener")), "unexpected listener order: " + order);
        } finally {
            channel.close();
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }

    // 4. FastChunkDeserializer hostile OOM-bomb and 500x random byte-flip fuzzing
    private static void testFastChunkDeserializerHostileFuzz() throws Exception {
        // Construct crafted NBT bombs in memory and verify FastChunkDeserializer rejects cleanly without OOM
        byte[][] bombs = {
            craftBombChunk("sections", (byte) 10, 500_000),
            craftBombChunk("block_ticks", (byte) 10, 20_000_000),
            craftBombChunk("fluid_ticks", (byte) 10, 20_000_000),
            craftBombChunk("PostProcessing", (byte) 9, 100_000),
            craftBombChunk("block_entities", (byte) 10, 10_000_000),
        };
        Class<?> fbaiClass = Class.forName("net.minecraft.world.level.chunk.storage.RegionFile$FastByteArrayDataInput");
        Constructor<?> fbaiCtor = fbaiClass.getDeclaredConstructor();
        fbaiCtor.setAccessible(true);
        Method resetM = fbaiClass.getDeclaredMethod("reset", byte[].class, int.class, int.class);
        resetM.setAccessible(true);
        Method readDirectM = FastChunkDeserializer.class.getDeclaredMethod(
                "readChunkDirect",
                fbaiClass,
                net.minecraft.world.level.LevelHeightAccessor.class,
                net.minecraft.world.level.chunk.PalettedContainerFactory.class,
                int.class);
        readDirectM.setAccessible(true);

        net.minecraft.world.level.LevelHeightAccessor height = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
        int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        net.minecraft.core.MappedRegistry<net.minecraft.world.level.biome.Biome> biomeReg =
                new net.minecraft.core.MappedRegistry<>(net.minecraft.core.registries.Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
        net.minecraft.core.Holder.Reference<net.minecraft.world.level.biome.Biome> plains = biomeReg.register(
                ResourceKey.create(net.minecraft.core.registries.Registries.BIOME, net.minecraft.resources.Identifier.withDefaultNamespace("plains")),
                (net.minecraft.world.level.biome.Biome) UNSAFE.allocateInstance(net.minecraft.world.level.biome.Biome.class),
                net.minecraft.core.RegistrationInfo.BUILT_IN);
        biomeReg.freeze();
        net.minecraft.world.level.chunk.PalettedContainerFactory factory = createPalettedContainerFactory(biomeReg, plains);

        Object fbai = fbaiCtor.newInstance();
        for (int i = 0; i < bombs.length; i++) {
            resetM.invoke(fbai, bombs[i], 0, bombs[i].length);
            try {
                Object res = readDirectM.invoke(null, fbai, height, factory, dataVersion);
                check(res == null, "bomb #" + i + " should return null");
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                check(cause instanceof IOException || cause instanceof net.minecraft.nbt.NbtAccounterException,
                        "bomb #" + i + " threw unexpected " + cause);
            }
        }

        // 500 seeded random byte-flip / truncation mutations on a synthetic valid-structure chunk NBT
        CompoundTag base = new CompoundTag();
        base.putInt("DataVersion", dataVersion);
        base.putInt("xPos", 0);
        base.putInt("yPos", -4);
        base.putInt("zPos", 0);
        base.putString("Status", "minecraft:full");
        base.putLong("LastUpdate", 10L);
        base.putLong("InhabitedTime", 5L);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (var dos = new java.io.DataOutputStream(baos)) {
            NbtIo.write(base, dos);
        }
        byte[] validBytes = baos.toByteArray();
        Random rng = new Random(0xF0221234L);
        for (int i = 0; i < 500; i++) {
            int len = i % 7 == 0 ? rng.nextInt(validBytes.length + 1) : validBytes.length;
            byte[] mutated = Arrays.copyOf(validBytes, len);
            int flips = 1 + rng.nextInt(5);
            for (int f = 0; f < flips && mutated.length > 0; f++) {
                mutated[rng.nextInt(mutated.length)] ^= (byte) (1 + rng.nextInt(254));
            }
            resetM.invoke(fbai, mutated, 0, mutated.length);
            try {
                readDirectM.invoke(null, fbai, height, factory, dataVersion);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                check(cause instanceof IOException || cause instanceof net.minecraft.nbt.NbtAccounterException,
                        "fuzz #" + i + " threw unexpected " + cause);
            }
        }
    }

    private static byte[] craftBombChunk(String listKey, byte elemType, int fakeCount) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (var dos = new java.io.DataOutputStream(baos)) {
            dos.writeByte(10); // root TAG_COMPOUND
            dos.writeUTF("");
            dos.writeByte(3); // TAG_INT DataVersion
            dos.writeUTF("DataVersion");
            dos.writeInt(SharedConstants.getCurrentVersion().dataVersion().version());
            dos.writeByte(9); // TAG_LIST
            dos.writeUTF(listKey);
            dos.writeByte(elemType);
            dos.writeInt(fakeCount);
            // Only 8 trailing bytes -> must bail immediately on remaining/count guard!
            dos.writeLong(0L);
            dos.writeByte(0); // TAG_END
        }
        return baos.toByteArray();
    }

    // 5. IdleScratch onEvict + RegionFileStorage closed/hasRegionFile + IOWorker failed-write fallback & post-close sync
    private static void testIdleScratchAndRegionStorageLifecycle() throws Exception {
        // 5a. IdleScratch eviction callback
        AtomicInteger evicted = new AtomicInteger();
        IdleScratch<String> scratch = new IdleScratch<>(() -> "holder", 2, s -> evicted.incrementAndGet());
        check("holder".equals(scratch.get()), "IdleScratch.get failed");
        IdleScratch.sweep();
        check(evicted.get() == 0, "evicted too early after 1 epoch");
        IdleScratch.sweep();
        check(evicted.get() == 1, "onEvict must fire after 2 idle epochs");
        IdleScratch.sweep();
        check(evicted.get() == 1, "onEvict must not fire twice");

        // 5b. FastByteArrayDataOutput overflow guard
        Class<?> fbadoClass = Class.forName("net.minecraft.world.level.chunk.storage.RegionFile$FastByteArrayDataOutput");
        Constructor<?> fbadoCtor = fbadoClass.getDeclaredConstructor(int.class);
        fbadoCtor.setAccessible(true);
        Object fbado = fbadoCtor.newInstance(16);
        Method ensureM = fbadoClass.getDeclaredMethod("ensure", int.class);
        ensureM.setAccessible(true);
        boolean threwNeg = false;
        try { ensureM.invoke(fbado, -1); } catch (java.lang.reflect.InvocationTargetException ite) {
            threwNeg = ite.getCause() instanceof OutOfMemoryError;
        }
        check(threwNeg, "FastByteArrayDataOutput.ensure(-1) must throw OutOfMemoryError");

        // 5c. RegionFileStorage hasRegionFile does not open FileChannel & closed guard rejects post-close access
        Path dir = Files.createTempDirectory("pillow-safety-rfs");
        try {
            RegionStorageInfo info = new RegionStorageInfo("safety", Level.OVERWORLD, "region");
            ChunkPos pos = new ChunkPos(0, 0);
            try (RegionFileStorage storage = newRegionFileStorage(info, dir, false)) {
                CompoundTag tag = new CompoundTag();
                tag.putInt("k", 77);
                storage.write(pos, tag);
            }
            Path mca = dir.resolve("r.0.0.mca");
            check(Files.isRegularFile(mca), "expected r.0.0.mca on disk");
            RegionFileStorage storage2 = newRegionFileStorage(info, dir, false);
            Method hasRegionM = RegionFileStorage.class.getDeclaredMethod("hasRegionFile", int.class, int.class);
            hasRegionM.setAccessible(true);
            check((boolean) hasRegionM.invoke(storage2, 0, 0), "hasRegionFile must report true for existing .mca");
            check(storage2.regionCache.isEmpty(), "hasRegionFile must NOT open/cache a RegionFile FD!");
            // Deleting mca on Windows proves zero open FileChannel handles!
            Files.delete(mca);
            check(!(boolean) hasRegionM.invoke(storage2, 0, 0), "hasRegionFile must report false after delete");
            storage2.close();
            check(!(boolean) hasRegionM.invoke(storage2, 0, 0), "closed hasRegionFile must return false");
            check(!storage2.isDefinitelyAbsent(pos), "closed isDefinitelyAbsent must return false");
            storage2.flush(); // must be a safe no-op
            boolean threwClosed = false;
            try { storage2.read(pos); } catch (IOException expected) { threwClosed = true; }
            check(threwClosed, "closed RegionFileStorage.read must throw IOException");

            // 5d. IOWorker failed storePrecompressed supplier falls back to intact disk chunk + post-close synchronize
            Constructor<IOWorker> ioCtor = IOWorker.class.getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
            ioCtor.setAccessible(true);
            IOWorker worker = ioCtor.newInstance(info, dir, false);
            try {
                CompoundTag persisted = new CompoundTag();
                persisted.putInt("ok", 12345);
                worker.store(pos, persisted).get(5, TimeUnit.SECONDS);
                worker.synchronize(true).get(5, TimeUnit.SECONDS);

                // Submit a failing write supplier (when previousView == null!) and immediately read concurrently
                CountDownLatch releaseFail = new CountDownLatch(1);
                CompletableFuture<Void> failedWrite = worker.storePrecompressed(pos, () -> {
                    try { releaseFail.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    throw new RuntimeException("simulated serialization boom");
                });
                CompletableFuture<Optional<CompoundTag>> readDuringFail = worker.loadAsync(pos);
                releaseFail.countDown();
                boolean writeFailed = false;
                try { failedWrite.get(5, TimeUnit.SECONDS); } catch (Exception expected) { writeFailed = true; }
                check(writeFailed, "failing supplier write must complete exceptionally");
                Optional<CompoundTag> fallbackRead = readDuringFail.get(5, TimeUnit.SECONDS);
                check(fallbackRead.isPresent() && fallbackRead.get().getIntOr("ok", 0) == 12345,
                        "concurrent loadAsync must fall back to intact disk chunk when write supplier fails");
            } finally {
                worker.close();
            }
            // Post-close synchronize must NOT strand/hang
            worker.synchronize(true).get(2, TimeUnit.SECONDS);
        } finally {
            try (var stream = Files.walk(dir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    // 6. ChunkWorldgenLock deep rejection cascade (4,000 parked tasks -> zero StackOverflowError)
    private static void testChunkWorldgenLockRejectionCascade() throws Exception {
        ChunkWorldgenLock lock = new ChunkWorldgenLock();
        CountDownLatch holderEntered = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        Executor rejecting = cmd -> { throw new RejectedExecutionException("shutdown"); };
        CompletableFuture<net.minecraft.world.level.chunk.ChunkAccess> first = lock.runWithWriteLock(0, 0, 0,
                r -> new Thread(r, "LockHolder").start(),
                () -> {
                    holderEntered.countDown();
                    try { releaseHolder.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return null;
                });
        check(holderEntered.await(2, TimeUnit.SECONDS), "holder did not start");

        int n = 4000;
        List<CompletableFuture<?>> parked = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            parked.add(lock.runWithWriteLock(0, 0, 0, rejecting, () -> null));
        }
        releaseHolder.countDown();
        first.get(5, TimeUnit.SECONDS);
        int failedCount = 0;
        for (CompletableFuture<?> f : parked) {
            check(f.isCompletedExceptionally(), "parked task must fail on rejection");
            failedCount++;
        }
        check(failedCount == n, "expected all 4000 rejected futures to complete exceptionally");
    }

    // 7. DataLayer compact isAllFilledWith15 + BitSetDiscreteVoxelShape negative/overflow guards
    private static void testDataLayerAndVoxelShapeGuards() throws Exception {
        byte[] allFF = new byte[2048];
        Arrays.fill(allFF, (byte) 0xFF);
        DataLayer compactAllFF = DataLayer.fromStorage(allFF);
        check(compactAllFF.isAllFilledWith15(), "compact all-0xFF DataLayer must report isAllFilledWith15=true");

        byte[] almostFF = Arrays.copyOf(allFF, 2048);
        almostFF[1024] = (byte) 0xFE;
        DataLayer compactAlmost = DataLayer.fromStorage(almostFF);
        check(!compactAlmost.isAllFilledWith15(), "compact layer with one 14 nibble must report isAllFilledWith15=false");

        // Negative & overflow voxel shape dimensions must throw IllegalArgumentException
        Class<?> imCls = Class.forName("net.minecraft.world.phys.shapes.IndexMerger");
        Method joinM = BitSetDiscreteVoxelShape.class.getDeclaredMethod(
                "join", DiscreteVoxelShape.class, DiscreteVoxelShape.class, imCls, imCls, imCls, BooleanOp.class);
        joinM.setAccessible(true);
        Object badMerger = java.lang.reflect.Proxy.newProxyInstance(imCls.getClassLoader(), new Class<?>[]{imCls}, (proxy, method, mArgs) -> {
            return switch (method.getName()) {
                case "getList" -> it.unimi.dsi.fastutil.doubles.DoubleList.of();
                case "forMergedIndexes" -> true;
                case "size" -> 0; // outX = size - 1 = -1!
                default -> null;
            };
        });
        DiscreteVoxelShape unit = new BitSetDiscreteVoxelShape(1, 1, 1);
        boolean threwNeg = false;
        try {
            joinM.invoke(null, unit, unit, badMerger, badMerger, badMerger, BooleanOp.OR);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            if (ite.getCause() instanceof IllegalArgumentException) {
                threwNeg = true;
            } else {
                throw new RuntimeException(ite.getCause());
            }
        } catch (IllegalArgumentException expected) {
            threwNeg = true;
        }
        check(threwNeg, "negative voxel dimension must throw IllegalArgumentException");

        Object hugeMerger = java.lang.reflect.Proxy.newProxyInstance(imCls.getClassLoader(), new Class<?>[]{imCls}, (proxy, method, mArgs) -> {
            return switch (method.getName()) {
                case "getList" -> it.unimi.dsi.fastutil.doubles.DoubleList.of();
                case "forMergedIndexes" -> true;
                case "size" -> 1_000_001; // 10^18 bits -> overflow!
                default -> null;
            };
        });
        boolean threwOverflow = false;
        try {
            joinM.invoke(null, unit, unit, hugeMerger, hugeMerger, hugeMerger, BooleanOp.OR);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            if (ite.getCause() instanceof IllegalArgumentException) {
                threwOverflow = true;
            } else {
                throw new RuntimeException(ite.getCause());
            }
        } catch (IllegalArgumentException expected) {
            threwOverflow = true;
        }
        check(threwOverflow, "overflowing voxel dimensions must throw IllegalArgumentException");
    }

    // 8. ClientboundLevelChunkPacketData mutability, CraftScheduler TaskMinHeap Queue/Iterator/shrink,
    //    RedstoneTorchBlock ToggleTracker shrink, WalkNodeEvaluator null-mob & override, Utf8String subclass, RegisteredListener reflection
    @SuppressWarnings("unchecked")
    private static void testSchedulerTorchWalkUtf8RegisteredListener() throws Exception {
        // 8a. ClientboundLevelChunkPacketData empty blockEntitiesData must be mutable
        LevelChunk stubChunk = (LevelChunk) UNSAFE.allocateInstance(LevelChunk.class);
        Field beField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("blockEntities");
        beField.setAccessible(true);
        beField.set(stubChunk, Map.of());
        Field hmField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("heightmaps");
        hmField.setAccessible(true);
        hmField.set(stubChunk, Map.of());
        Field secField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("sections");
        secField.setAccessible(true);
        secField.set(stubChunk, new net.minecraft.world.level.chunk.LevelChunkSection[0]);
        ClientboundLevelChunkPacketData pktData = new ClientboundLevelChunkPacketData(stubChunk);
        Field bedField = ClientboundLevelChunkPacketData.class.getDeclaredField("blockEntitiesData");
        bedField.setAccessible(true);
        List<Object> bedList = (List<Object>) bedField.get(pktData);
        bedList.add(null);
        bedList.clear();

        // 8b. CraftScheduler TaskMinHeap: Queue + Iterable + iterator().remove() with forgetMeNot + shrink
        CraftScheduler sched = new CraftScheduler();
        Field pendingF = CraftScheduler.class.getDeclaredField("pending");
        pendingF.setAccessible(true);
        Object pendingObj = pendingF.get(sched);
        check(pendingObj instanceof Queue && pendingObj instanceof Iterable, "CraftScheduler.pending must be Queue & Iterable");
        Queue<CraftTask> pending = (Queue<CraftTask>) pendingObj;
        Constructor<CraftTask> taskCtor = CraftTask.class.getDeclaredConstructor();
        taskCtor.setAccessible(true);
        Method setNextRunM = CraftTask.class.getDeclaredMethod("setNextRun", long.class);
        setNextRunM.setAccessible(true);

        // Grow > 1024 and drain -> verify shrink back to 16
        for (int i = 0; i < 1200; i++) {
            CraftTask t = taskCtor.newInstance();
            setNextRunM.invoke(t, (long) (1200 - i));
            pending.add(t);
        }
        while (!pending.isEmpty()) pending.poll();
        Field heapF = pendingObj.getClass().getDeclaredField("heap");
        heapF.setAccessible(true);
        check(((Object[]) heapF.get(pendingObj)).length == 16, "TaskMinHeap must shrink after draining >1024 elements");

        // Iterator remove() with upward sift must visit ALL remaining elements (forgetMeNot)
        Set<CraftTask> inserted = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            CraftTask t = taskCtor.newInstance();
            setNextRunM.invoke(t, (long) ((i * 37) % 64));
            pending.add(t);
            inserted.add(t);
        }
        Set<CraftTask> visited = new HashSet<>();
        for (Iterator<CraftTask> it = pending.iterator(); it.hasNext(); ) {
            CraftTask cur = it.next();
            check(visited.add(cur), "iterator visited duplicate task");
            if ((visited.size() & 1) == 0) it.remove();
        }
        check(visited.size() == 64, "iterator().remove() skipped sifted-up elements: visited=" + visited.size());
        check(pending.size() == 32, "expected 32 remaining tasks, got " + pending.size());
        pending.clear();

        // 8c. RedstoneTorchBlock.ToggleTracker shrink
        Class<?> trackerCls = Class.forName("net.minecraft.world.level.block.RedstoneTorchBlock$ToggleTracker");
        Constructor<?> trackerCtor = trackerCls.getDeclaredConstructor();
        trackerCtor.setAccessible(true);
        Object tracker = trackerCtor.newInstance();
        Method addAndCheckM = trackerCls.getDeclaredMethod("addAndCheck", long.class, long.class);
        addAndCheckM.setAccessible(true);
        Method expireBeforeM = trackerCls.getDeclaredMethod("expireBefore", long.class);
        expireBeforeM.setAccessible(true);
        for (int i = 0; i < 1200; i++) {
            addAndCheckM.invoke(tracker, (long) i, 100L);
        }
        expireBeforeM.invoke(tracker, 200L);
        Field posArrF = trackerCls.getDeclaredField("positions");
        posArrF.setAccessible(true);
        check(((long[]) posArrF.get(tracker)).length == 32, "ToggleTracker must shrink to 32 after expiring >1024 entries");

        // 8d. WalkNodeEvaluator null this.mob (post-done) + custom getPathTypeWithinMobBB override (set.size()==1 & BIG_MOBS_CLOSE_TO_DANGER)
        WalkNodeEvaluator postDoneEval = new WalkNodeEvaluator() {
            @Override
            public PathType getPathType(PathfindingContext ctx, int x, int y, int z) {
                return PathType.OPEN;
            }
        };
        Field ewF = net.minecraft.world.level.pathfinder.NodeEvaluator.class.getDeclaredField("entityWidth");
        Field ehF = net.minecraft.world.level.pathfinder.NodeEvaluator.class.getDeclaredField("entityHeight");
        Field edF = net.minecraft.world.level.pathfinder.NodeEvaluator.class.getDeclaredField("entityDepth");
        ewF.setAccessible(true); ehF.setAccessible(true); edF.setAccessible(true);
        ewF.setInt(postDoneEval, 1); ehF.setInt(postDoneEval, 2); edF.setInt(postDoneEval, 1);
        Mob dummyMob = (Mob) UNSAFE.allocateInstance(net.minecraft.world.entity.animal.pig.Pig.class);
        PathType pt = postDoneEval.getPathTypeOfMob(null, 0, 64, 0, dummyMob);
        check(pt == PathType.OPEN, "WalkNodeEvaluator.getPathTypeOfMob with null this.mob failed: " + pt);

        AtomicInteger withinCalls = new AtomicInteger();
        WalkNodeEvaluator customEval = new WalkNodeEvaluator() {
            @Override
            public Set<PathType> getPathTypeWithinMobBB(PathfindingContext ctx, int x, int y, int z) {
                withinCalls.incrementAndGet();
                return EnumSet.of(PathType.WALKABLE);
            }
            @Override
            public PathType getPathType(PathfindingContext ctx, int x, int y, int z) {
                return PathType.OPEN;
            }
        };
        ewF.setInt(customEval, 1); ehF.setInt(customEval, 2); edF.setInt(customEval, 1);
        PathType customPt = customEval.getPathTypeOfMob(null, 0, 64, 0, dummyMob);
        check(withinCalls.get() == 1 && customPt == PathType.WALKABLE,
                "custom getPathTypeWithinMobBB must be called and return single-element WALKABLE, got " + customPt);

        // 8e. Utf8String custom FriendlyByteBuf subclass must not bypass writeBytes override
        AtomicInteger customWrites = new AtomicInteger();
        FriendlyByteBuf customFbb = new FriendlyByteBuf(Unpooled.buffer(64)) {
            @Override
            public FriendlyByteBuf writeBytes(ByteBuf src) {
                customWrites.incrementAndGet();
                return super.writeBytes(src);
            }
        };
        Utf8String.write(customFbb, "hello-subclass", 64);
        check(customWrites.get() == 1, "Utf8String.write bypassed custom FriendlyByteBuf subclass!");
        customFbb.release();

        // 8f. RegisteredListener reflective executor wrapping must disable pillowDirectInvoker bypass
        Listener lst = new Listener() {};
        EventExecutor origExec = (l, e) -> {};
        RegisteredListener reg = new RegisteredListener(lst, origExec, EventPriority.NORMAL, null, false);
        Method matchM = RegisteredListener.class.getDeclaredMethod("pillowExecutorMatchesDirect");
        matchM.setAccessible(true);
        Field directExecF = RegisteredListener.class.getDeclaredField("pillowDirectExecutor");
        directExecF.setAccessible(true);
        directExecF.set(reg, origExec);
        check((boolean) matchM.invoke(reg), "unwrapped executor must match direct");
        Field execF = RegisteredListener.class.getDeclaredField("executor");
        execF.setAccessible(true);
        execF.set(reg, (EventExecutor) (l, e) -> origExec.execute(l, e));
        check(!(boolean) matchM.invoke(reg), "reflectively wrapped executor must invalidate pillowDirectExecutor match");
    }

    // 9. Wave R RAM + Storage + CPU breakthroughs: DataLayer.fromStorageCopy + compact mergeMaxFrom,
    //    DataComponentPatch.Builder post-build CoW + PatchedDataComponentMap zero-copy,
    //    Climate.RTree flatBounds removal + out-of-int-range fallback, RegionFile 1-sector batching + .mcc exclusion.
    private static void testWaveRBreakthroughs() throws Exception {
        // 9a. DataLayer.fromStorageCopy: must NOT retain scratch, must compact sky-like rows, must survive mergeMaxFrom + set()
        byte[] scratch = new byte[DataLayer.SIZE];
        for (int row = 0; row < 256; row++) {
            byte fill = (row < 160) ? (byte) 0xFF : (row < 192 ? (byte) 0x5A : (byte) 0x00);
            Arrays.fill(scratch, row * 8, row * 8 + 8, fill);
        }
        byte[] expected = scratch.clone();
        DataLayer compact = DataLayer.fromStorageCopy(scratch);
        // Clobber scratch immediately to prove zero retention
        Arrays.fill(scratch, (byte) 0x33);
        check(Arrays.equals(compact.copyData(), expected), "DataLayer.fromStorageCopy retained or corrupted caller scratch");
        Field dlDataF = DataLayer.class.getDeclaredField("data");
        dlDataF.setAccessible(true);
        byte[] backing = (byte[]) dlDataF.get(compact);
        check(backing != null && backing.length < DataLayer.SIZE, "DataLayer.fromStorageCopy should compact repetitive light layer");
        DataLayer merged = new DataLayer(0);
        check(merged.mergeMaxFrom(compact), "mergeMaxFrom(compact) into empty layer should report change");
        check(dlDataF.get(merged) == backing, "mergeMaxFrom into empty layer should share immutable compact array");
        merged.set(3, 5, 7, 12);
        check(merged.get(3, 5, 7) == 12, "set() on compact merged DataLayer failed");
        check(compact.get(3, 5, 7) != 12, "mutating merged DataLayer must not mutate source compact DataLayer");

        // 9b. DataComponentPatch.Builder CoW after build() + PatchedDataComponentMap zero-copy fromPatch/restorePatch
        var prototype = net.minecraft.core.component.DataComponentMap.EMPTY;
        var builder = net.minecraft.core.component.DataComponentPatch.builder();
        builder.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 16);
        var patch1 = builder.build();
        var mapFrom = net.minecraft.core.component.PatchedDataComponentMap.fromPatch(prototype, patch1);
        var mapRestored = new net.minecraft.core.component.PatchedDataComponentMap(prototype);
        mapRestored.restorePatch(patch1);
        // Now mutate the SAME builder after build()
        builder.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 32);
        builder.set(net.minecraft.core.component.DataComponents.DAMAGE, 7);
        var patch2 = builder.build();
        check(Integer.valueOf(16).equals(mapFrom.get(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE)), "fromPatch mutated by post-build Builder.set!");
        check(!mapFrom.has(net.minecraft.core.component.DataComponents.DAMAGE), "fromPatch leaked post-build Builder addition!");
        check(Integer.valueOf(16).equals(mapRestored.get(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE)), "restorePatch mutated by post-build Builder.set!");
        check(!mapRestored.has(net.minecraft.core.component.DataComponents.DAMAGE), "restorePatch leaked post-build Builder addition!");
        var map2 = net.minecraft.core.component.PatchedDataComponentMap.fromPatch(prototype, patch2);
        check(Integer.valueOf(32).equals(map2.get(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE)), "patch2 missing updated MAX_STACK_SIZE");
        check(Integer.valueOf(7).equals(map2.get(net.minecraft.core.component.DataComponents.DAMAGE)), "patch2 missing DAMAGE");
        // Mutating mapFrom must CoW without affecting patch1 or mapRestored
        mapFrom.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 64);
        check(Integer.valueOf(16).equals(mapRestored.get(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE)), "PatchedDataComponentMap CoW failed!");
        boolean entrySetReadOnly = false;
        try {
            patch1.entrySet().clear();
        } catch (UnsupportedOperationException uoe) {
            entrySetReadOnly = true;
        }
        check(entrySetReadOnly, "DataComponentPatch.entrySet() must be unmodifiable to protect CoW maps");

        // 9c. Climate.RTree dropped flatBounds + out-of-int-range coordinate fallback
        Class<?> rtreeClass = Class.forName("net.minecraft.world.level.biome.Climate$RTree");
        var pZero = net.minecraft.world.level.biome.Climate.Parameter.point(0.0f);
        var pLow = net.minecraft.world.level.biome.Climate.Parameter.span(-1.0f, -0.5f);
        var pHigh = net.minecraft.world.level.biome.Climate.Parameter.span(0.5f, 1.0f);
        var ptA = new net.minecraft.world.level.biome.Climate.ParameterPoint(pLow, pZero, pZero, pZero, pLow, pZero, 0L);
        var ptB = new net.minecraft.world.level.biome.Climate.ParameterPoint(pHigh, pZero, pZero, pZero, pHigh, pZero, 0L);
        Method createRTree = rtreeClass.getDeclaredMethod("create", List.class);
        createRTree.setAccessible(true);
        Object rtree = createRTree.invoke(null, List.of(
                com.mojang.datafixers.util.Pair.of(ptA, "A"),
                com.mojang.datafixers.util.Pair.of(ptB, "B")));
        Field flatBoundsF = rtreeClass.getDeclaredField("flatBounds");
        flatBoundsF.setAccessible(true);
        check(flatBoundsF.get(rtree) == null, "int-range Climate.RTree must not retain redundant long[] flatBounds");
        Method searchFastM = rtreeClass.getDeclaredMethod("searchFast", long.class, long.class, long.class, long.class, long.class, long.class);
        searchFastM.setAccessible(true);
        // Normal int-range query
        check("A".equals(searchFastM.invoke(rtree, -8000L, 0L, 0L, 0L, -8000L, 0L)), "Climate.RTree normal int-range search failed");
        check("B".equals(searchFastM.invoke(rtree, 8000L, 0L, 0L, 0L, 8000L, 0L)), "Climate.RTree normal int-range search B failed");
        // Extreme out-of-int-range (> 1e9) query must safely use flatBoundsInt-as-long without NPE
        check("A".equals(searchFastM.invoke(rtree, -2_000_000_000L, 0L, 0L, 0L, -2_000_000_000L, 0L)), "Climate.RTree extreme negative query failed");
        check("B".equals(searchFastM.invoke(rtree, 2_000_000_000L, 0L, 0L, 0L, 2_000_000_000L, 0L)), "Climate.RTree extreme positive query failed");

        // 9d. RegionFile mayBeExternalSlots: 1-sector internal chunks batch cleanly; external .mcc chunks bypass batch & delete .mcc on shrink
        Path dir = Files.createTempDirectory("pillow-waver-region");
        try {
            RegionStorageInfo info = new RegionStorageInfo("waver", Level.OVERWORLD, "region");
            Path mca = dir.resolve("r.0.0.mca");
            Method batchM = RegionFile.class.getDeclaredMethod("writePrecompressedBatch", List.class, List.class);
            batchM.setAccessible(true);
            try (RegionFile rf = new RegionFile(info, mca, dir, false)) {
                ChunkPos p0 = new ChunkPos(0, 0);
                ChunkPos p1 = new ChunkPos(1, 0);
                byte[] smallPayload = makePrecompressedChunkPayload(128);
                check((boolean) batchM.invoke(rf, List.of(p0, p1), List.of(smallPayload, smallPayload)),
                        "fresh 1-sector chunks must batch in writePrecompressedBatch");
                // Re-writing those same 1-sector internal chunks must STILL batch!
                check((boolean) batchM.invoke(rf, List.of(p0, p1), List.of(smallPayload, smallPayload)),
                        "existing 1-sector non-external chunks must continue batching");

                // Write an external (> 1 MiB) chunk to p0 via normal write()
                Method writeM = RegionFile.class.getDeclaredMethod("write", ChunkPos.class, java.nio.ByteBuffer.class);
                writeM.setAccessible(true);
                byte[] huge = new byte[256 * 4096 + 64];
                huge[0] = 0; huge[1] = 0; huge[2] = 0; huge[3] = 1; huge[4] = 2; // length+version header (irrelevant for external)
                writeM.invoke(rf, p0, java.nio.ByteBuffer.wrap(huge));
                Path mcc = dir.resolve("c.0.0.mcc");
                check(Files.isRegularFile(mcc), "expected external c.0.0.mcc file");
                // Incoming oversized (>= 256 sectors) payload MUST still be rejected by writePrecompressedBatch
                check(!(boolean) batchM.invoke(rf, List.of(p0), List.of(huge)),
                        "writePrecompressedBatch must reject oversized (>=256-sector) incoming payload");
                // Overwriting an external slot with a small inline payload via writePrecompressedBatch MUST succeed,
                // commit the inline header (forcing durability when sync=false), delete the obsolete .mcc file, and clear mayBeExternalSlots!
                Field mayBeExtField = RegionFile.class.getDeclaredField("mayBeExternalSlots");
                mayBeExtField.setAccessible(true);
                java.util.BitSet mayBeExt = (java.util.BitSet) mayBeExtField.get(rf);
                check(mayBeExt.get(0), "expected mayBeExternalSlots bit 0 to be set for external chunk");
                check((boolean) batchM.invoke(rf, List.of(p0), List.of(smallPayload)),
                        "writePrecompressedBatch must handle external .mcc -> inline transition cleanly");
                check(!Files.exists(mcc), "batch overwriting external chunk with internal chunk must delete c.0.0.mcc");
                check(!mayBeExt.get(0), "batch external .mcc -> inline transition must clear mayBeExternalSlots bit 0");
                check((boolean) batchM.invoke(rf, List.of(p0), List.of(smallPayload)),
                        "slot must continue batching after external .mcc cleanup");
            }
        } finally {
            try (var stream = Files.walk(dir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    // 10. PillowConfig (pillow.yml) defaults, reload, -Dpillowmc.* override precedence, invalid YAML resilience, clamping.
    private static void testPillowConfigContract() throws Exception {
        Path dir = Files.createTempDirectory("pillow-config-test");
        Path cfg = dir.resolve("pillow.yml");
        try {
            org.spigotmc.PillowConfig.init(cfg.toFile());
            check(Files.isRegularFile(cfg), "PillowConfig.init must create pillow.yml");
            check(org.spigotmc.PillowConfig.fastDeflate(), "default fastDeflate must be true");
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == Deflater.DEFAULT_COMPRESSION, "default packetDeflateLevel mismatch");
            check(org.spigotmc.PillowConfig.chunkDeflateLevel() == Deflater.DEFAULT_COMPRESSION, "default chunkDeflateLevel mismatch");
            check(!org.spigotmc.PillowConfig.adaptiveChunkDeflate(), "default adaptiveChunkDeflate must be false");
            check(org.spigotmc.PillowConfig.nativePackets(), "default nativePackets must be true");
            check(org.spigotmc.PillowConfig.libdeflatePath() == null, "default libdeflatePath must be null");
            check(!org.spigotmc.PillowConfig.serialFeatures(), "default serialFeatures must be false");
            check(org.spigotmc.PillowConfig.parallelLighting(), "default parallelLighting must be true");
            check(org.spigotmc.PillowConfig.tickPacketBatching(), "default tickPacketBatching must be true");
            check(org.spigotmc.PillowConfig.pregenMaxInFlightTiles() == 0, "default pregenMaxInFlightTiles must be 0 (auto)");

            // Edit pillow.yml and reload
            String customYaml = ""
                    + "config-version: 1\n"
                    + "settings:\n"
                    + "  compression:\n"
                    + "    fast-deflate: false\n"
                    + "    packet-deflate-level: 3\n"
                    + "    chunk-deflate-level: 4\n"
                    + "    adaptive-chunk-deflate: true\n"
                    + "    native-packets: false\n"
                    + "  worldgen:\n"
                    + "    serial-features: true\n"
                    + "    parallel-lighting: false\n"
                    + "  networking:\n"
                    + "    tick-packet-batching: false\n"
                    + "  pregen:\n"
                    + "    max-in-flight-tiles: 5\n";
            Files.writeString(cfg, customYaml);
            check(org.spigotmc.PillowConfig.reload(), "PillowConfig.reload must succeed on valid YAML");
            check(!org.spigotmc.PillowConfig.fastDeflate(), "reloaded fastDeflate must be false");
            check(!net.minecraft.util.FastDeflater.isEnabled(), "FastDeflater.isEnabled must reflect PillowConfig");
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == 3, "reloaded packetDeflateLevel must be 3");
            check(org.spigotmc.PillowConfig.chunkDeflateLevel() == 4, "reloaded chunkDeflateLevel must be 4");
            check(org.spigotmc.PillowConfig.adaptiveChunkDeflate(), "reloaded adaptiveChunkDeflate must be true");
            check(!org.spigotmc.PillowConfig.nativePackets(), "reloaded nativePackets must be false");
            check(!org.spigotmc.PillowConfig.serialFeatures(), "serialFeatures must stay latched at startup across reload");
            check(!org.spigotmc.PillowConfig.parallelLighting(), "reloaded parallelLighting must be false");
            check(!org.spigotmc.PillowConfig.tickPacketBatching(), "reloaded tickPacketBatching must be false");
            check(org.spigotmc.PillowConfig.resolvePregenMaxInFlight() == 5, "reloaded pregen max-in-flight must be 5");

            // System property (-Dpillowmc.*) must take precedence over pillow.yml, including empty libdeflate override
            Files.writeString(cfg, "settings:\n  compression:\n    packet-deflate-level: 0\n    libdeflate-path: /tmp/libdeflate.so\n");
            check(org.spigotmc.PillowConfig.reload(), "reload with packet-deflate-level: 0 must succeed");
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == 0, "packet-deflate-level 0 must be preserved");
            check("/tmp/libdeflate.so".equals(org.spigotmc.PillowConfig.libdeflatePath()), "libdeflate-path should load from pillow.yml");
            System.setProperty("pillowmc.libdeflate", "");
            try {
                check(org.spigotmc.PillowConfig.libdeflatePath() == null, "explicit empty -Dpillowmc.libdeflate= must override YAML to null");
            } finally {
                System.clearProperty("pillowmc.libdeflate");
            }
            System.setProperty("pillowmc.fastDeflate", "true");
            try {
                check(org.spigotmc.PillowConfig.fastDeflate(), "-Dpillowmc.fastDeflate=true must override pillow.yml");
            } finally {
                System.clearProperty("pillowmc.fastDeflate");
            }
            check(org.spigotmc.PillowConfig.fastDeflate(), "clearing system property must restore pillow.yml value");

            // Malformed YAML during reload (including empty key causing IllegalArgumentException) must return false and preserve previous settings
            Files.writeString(cfg, "settings:\n  compression:\n    fast-deflate: [unclosed\n");
            java.io.PrintStream origErr = System.err;
            boolean badReload;
            boolean badEmptyKeyReload;
            try {
                System.setErr(new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
                badReload = org.spigotmc.PillowConfig.reload();
                Files.writeString(cfg, "\"\": 1\n");
                badEmptyKeyReload = org.spigotmc.PillowConfig.reload();
            } finally {
                System.setErr(origErr);
            }
            check(!badReload, "PillowConfig.reload must return false on malformed YAML");
            check(!badEmptyKeyReload, "PillowConfig.reload must return false on empty YAML key without throwing");
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == 0, "failed reload must preserve previous packetDeflateLevel");

            // Out-of-range clamping check
            Files.writeString(cfg, ""
                    + "settings:\n"
                    + "  compression:\n"
                    + "    packet-deflate-level: 99\n"
                    + "    chunk-deflate-level: 42\n"
                    + "  pregen:\n"
                    + "    max-in-flight-tiles: 50\n");
            check(org.spigotmc.PillowConfig.reload(), "reload with out-of-range ints must clamp cleanly");
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == Deflater.DEFAULT_COMPRESSION, "out-of-range packet level must fallback");
            check(org.spigotmc.PillowConfig.chunkDeflateLevel() == Deflater.DEFAULT_COMPRESSION, "out-of-range chunk level must fallback");
            check(org.spigotmc.PillowConfig.pregenMaxInFlightTiles() == 16, "pregen max-in-flight must clamp to 16");

            // Restore clean defaults before returning
            Files.deleteIfExists(cfg);
            org.spigotmc.PillowConfig.init(cfg.toFile());
            check(org.spigotmc.PillowConfig.fastDeflate(), "restored defaults mismatch");
        } finally {
            try (var stream = Files.walk(dir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    // 11. Wave S: RegionFile automatic trailing-sector truncation, crash-safe RegionFile.compactFile defragmentation,
    //     corrupt .mca protection, live RegionFileStorage.compactRegion, and consolidated LevelChunkSection cache parity.
    private static void testWaveSStorageAndSectionCache() throws Exception {
        Path dir = Files.createTempDirectory("pillow-waves-storage");
        try {
            RegionStorageInfo info = new RegionStorageInfo("waves", Level.OVERWORLD, "region");
            Path mca = dir.resolve("r.0.0.mca");

            // 11a. Automatic trailing-sector truncation:
            //  - sync=true (DSYNC): shrinks immediately after clear()
            //  - sync=false: defers shrink until flush()/close() (after file.force(true)) for power-loss safety
            Method writeM = RegionFile.class.getDeclaredMethod("write", ChunkPos.class, java.nio.ByteBuffer.class);
            writeM.setAccessible(true);
            byte[] smallA = makePrecompressedChunkPayload(128);
            byte[] bigB = new byte[8 * 4096];
            new Random(12345L).nextBytes(bigB);
            byte[] bigPayload = makePrecompressedChunkPayloadFromRaw(bigB);
            try (RegionFile rf = new RegionFile(info, mca, dir, true)) {
                writeM.invoke(rf, new ChunkPos(0, 0), java.nio.ByteBuffer.wrap(smallA));
                writeM.invoke(rf, new ChunkPos(1, 0), java.nio.ByteBuffer.wrap(bigPayload));
                long peakSize = Files.size(mca);
                check(peakSize >= 10 * 4096L, "expected >= 10 sectors before clear, got " + peakSize);
                rf.clear(new ChunkPos(1, 0));
                long truncatedSize = Files.size(mca);
                check(truncatedSize == 3 * 4096L, "sync=true trailing truncation should shrink immediately to 12288B, got " + truncatedSize);
            }
            Path mcaUnsync = dir.resolve("r.1.0.mca");
            try (RegionFile rf = new RegionFile(info, mcaUnsync, dir, false)) {
                writeM.invoke(rf, new ChunkPos(0, 0), java.nio.ByteBuffer.wrap(smallA));
                writeM.invoke(rf, new ChunkPos(1, 0), java.nio.ByteBuffer.wrap(bigPayload));
                rf.clear(new ChunkPos(1, 0));
                check(Files.size(mcaUnsync) >= 10 * 4096L, "sync=false must not truncate before flush/close");
                rf.flush();
                check(Files.size(mcaUnsync) == 3 * 4096L, "sync=false flush() must safely truncate to 12288B, got " + Files.size(mcaUnsync));
            }
            Files.deleteIfExists(mcaUnsync);

            // 11b. Internal hole fragmentation -> RegionFile.compactFile packs contiguously & preserves exact chunk NBT + timestamps!
            Files.deleteIfExists(mca);
            try (RegionFileStorage storage = newRegionFileStorage(info, dir, false)) {
                CompoundTag tagA = new CompoundTag();
                tagA.putString("id", "chunkA");
                tagA.putByteArray("pad", randomBytes(1, 20000)); // ~5 sectors
                CompoundTag tagB = new CompoundTag();
                tagB.putString("id", "chunkB");
                tagB.putByteArray("pad", randomBytes(2, 20000)); // ~5 sectors
                CompoundTag tagC = new CompoundTag();
                tagC.putString("id", "chunkC");
                tagC.putByteArray("pad", randomBytes(3, 500));   // 1 sector at tail

                storage.write(new ChunkPos(0, 0), tagA);
                storage.write(new ChunkPos(1, 0), tagB);
                storage.write(new ChunkPos(2, 0), tagC);
                // Clear A and B -> leaves a ~10-sector internal hole before C!
                storage.write(new ChunkPos(0, 0), null);
                storage.write(new ChunkPos(1, 0), null);
            }
            long fragmentedSize = Files.size(mca);
            check(fragmentedSize >= 10 * 4096L, "expected internal hole >= 10 sectors before compact, got " + fragmentedSize);

            RegionFile.CompactFileResult res = RegionFile.compactFile(mca);
            check(res.compacted() && !res.skippedCorrupt(), "expected successful compaction: " + res);
            check(res.liveChunks() == 1, "expected 1 live chunk, got " + res.liveChunks());
            check(res.bytesAfter() == 3 * 4096L && Files.size(mca) == 3 * 4096L,
                    "expected compacted size 12288B, got " + res.bytesAfter() + " / " + Files.size(mca));

            // Second compact call must be a fast no-op
            RegionFile.CompactFileResult noop = RegionFile.compactFile(mca);
            check(!noop.compacted() && !noop.skippedCorrupt() && noop.bytesBefore() == 3 * 4096L, "already-compact file should no-op");

            // Read back chunkC and verify exact payload integrity
            try (RegionFileStorage storage = newRegionFileStorage(info, dir, false)) {
                CompoundTag readC = storage.read(new ChunkPos(2, 0));
                check(readC != null && "chunkC".equals(readC.getStringOr("id", "")), "compacted chunkC payload mismatch");
                check(storage.read(new ChunkPos(0, 0)) == null, "cleared chunkA resurrected after compact!");
            }

            // 11c. Corrupt .mca (overlapping sector header), truncated header, missing file, and IOWorker.compactRegions() interleaving
            Path corruptMca = dir.resolve("r.9.9.mca");
            byte[] bad = new byte[4 * 4096];
            // Slot 0 -> sector 2, count 2; Slot 1 -> sector 3, count 1 (overlaps!)
            bad[0] = 0; bad[1] = 0; bad[2] = 2; bad[3] = 2;
            bad[4] = 0; bad[5] = 0; bad[6] = 3; bad[7] = 1;
            Files.write(corruptMca, bad);
            RegionFile.CompactFileResult skipped = RegionFile.compactFile(corruptMca);
            check(!skipped.compacted() && skipped.skippedCorrupt(), "corrupt overlapping .mca must be skipped untouched");
            check(Arrays.equals(Files.readAllBytes(corruptMca), bad), "corrupt .mca was modified!");

            Path truncMca = dir.resolve("r.8.8.mca");
            Files.write(truncMca, new byte[128]);
            RegionFile.CompactFileResult truncRes = RegionFile.compactFile(truncMca);
            check(!truncRes.compacted() && truncRes.skippedCorrupt(), "truncated <8192B .mca must report skippedCorrupt=true");

            // Ordinary 1-sector record whose declared payload length extends past EOF must be skipped untouched as corrupt!
            Path truncRecordMca = dir.resolve("r.7.7.mca");
            byte[] truncRec = new byte[3 * 4096];
            truncRec[0] = 0; truncRec[1] = 0; truncRec[2] = 2; truncRec[3] = 1; // slot 0 -> sector 2, count 1
            // Declared length at sector 2 (byte 8192) = 5000 (> 4096 allocated & > remaining EOF), compression = 2 (DEFLATE)
            truncRec[8192] = 0; truncRec[8193] = 0; truncRec[8194] = (byte) (5000 >> 8); truncRec[8195] = (byte) (5000 & 0xFF);
            truncRec[8196] = 2;
            Files.write(truncRecordMca, truncRec);
            RegionFile.CompactFileResult truncRecRes = RegionFile.compactFile(truncRecordMca);
            check(!truncRecRes.compacted() && truncRecRes.skippedCorrupt(), "oversized/truncated ordinary record must be skipped corrupt");
            check(Arrays.equals(Files.readAllBytes(truncRecordMca), truncRec), "corrupt ordinary record .mca was modified!");

            RegionFile.CompactFileResult missingRes = RegionFile.compactFile(dir.resolve("r.77.77.mca"));
            check(!missingRes.compacted() && !missingRes.skippedCorrupt(), "missing .mca must return non-corrupt no-op");

            // Non-canonical filename r.+0.0.mca AND malformed r.mca must be ignored without failing IOWorker.compactRegions()
            Files.write(dir.resolve("r.+0.0.mca"), new byte[128]);
            Files.write(dir.resolve("r.mca"), new byte[128]);
            try (net.minecraft.world.level.chunk.storage.IOWorker worker =
                         new net.minecraft.world.level.chunk.storage.IOWorker(info, dir, false) {}) {
                CompoundTag liveTag = new CompoundTag();
                liveTag.putString("id", "interleaved");
                var compactFuture = worker.compactRegions();
                var storeFuture = worker.store(new ChunkPos(64, 0), liveTag);
                RegionFileStorage.CompactSummary sum = compactFuture.join();
                storeFuture.join();
                // Expect 4 pre-existing canonical region files (r.0.0, r.9.9, r.8.8, r.7.7) + optionally r.2.0 if created before listRegionCoords;
                // r.+0.0.mca and r.mca must be ignored, and all 3 corrupt files must be counted as skipped.
                check((sum.scannedFiles() == 4 || sum.scannedFiles() == 5) && sum.skippedFiles() == 3,
                        "expected 4-5 canonical regions (3 skipped corrupt), got " + sum);
                Optional<CompoundTag> readBack = worker.loadAsync(new ChunkPos(64, 0)).join();
                check(readBack.isPresent() && "interleaved".equals(readBack.get().getStringOr("id", "")),
                        "interleaved store during compactRegions lost or corrupted chunk");
            }

            // 11d. Consolidated LevelChunkSection cache bitfield parity
            var strategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(
                    net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
            var states = new net.minecraft.world.level.chunk.PalettedContainer<>(
                    net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), strategy);
            var sec = new net.minecraft.world.level.chunk.LevelChunkSection(states, null);
            check(!sec.maybeHasSignal() && !sec.maybeHasDirectSignal() && !sec.maybeHasComparator()
                            && !sec.maybeHasLargeCollisionShape() && !sec.maybeHasPathHazard(),
                    "empty air section must report false for all special capabilities");
            sec.setBlockState(1, 2, 3, net.minecraft.world.level.block.Blocks.REDSTONE_TORCH.defaultBlockState());
            check(sec.maybeHasSignal() && sec.maybeHasDirectSignal(), "redstone torch must trigger signal & directSignal");
            check(!sec.maybeHasComparator(), "redstone torch must not trigger comparator");
            sec.setBlockState(1, 2, 3, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            check(!sec.maybeHasSignal() && !sec.maybeHasDirectSignal(), "removing redstone torch must clear exact counts");
            sec.setBlockState(4, 5, 6, net.minecraft.world.level.block.Blocks.COMPARATOR.defaultBlockState());
            check(sec.maybeHasComparator() && sec.maybeHasSignal(), "comparator must trigger comparator & signal");
            sec.setBlockState(4, 5, 6, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
            check(!sec.maybeHasComparator() && !sec.maybeHasSignal(), "replacing comparator with stone must clear counts");
            sec.setBlockState(7, 8, 9, net.minecraft.world.level.block.Blocks.OAK_FENCE.defaultBlockState());
            check(sec.maybeHasLargeCollisionShape(), "oak fence must trigger largeCollisionShape");
            sec.setBlockState(7, 8, 9, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            check(!sec.maybeHasLargeCollisionShape(), "removing oak fence must clear largeCollisionShape");
            sec.setBlockState(2, 3, 4, net.minecraft.world.level.block.Blocks.MAGMA_BLOCK.defaultBlockState());
            check(sec.maybeHasPathHazard(), "magma block must trigger pathHazard");
            sec.setBlockState(2, 3, 4, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            sec.setBlockState(4, 5, 6, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            check(sec.hasOnlyAir() && !sec.maybeHasPathHazard(), "emptying section to all air must clear pathHazard");
        } finally {
            try (var stream = Files.walk(dir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    // 12. Wave T: DataLayer.compactIfExpanded, PalettedContainer.compactInPlace + lazy HashMapPalette,
    //     Heightmap COW deduplicate/detach, RegionFile LZ4/NONE fast paths + auto-compaction + PillowConfig,
    //     LevelChunkSection non-tag cache + SimplePluginManager primaryThread fast path.
    private static void testWaveTBreakthroughs() throws Exception {
        // 12a. DataLayer.compactIfExpanded()
        Field dlDataF = DataLayer.class.getDeclaredField("data");
        dlDataF.setAccessible(true);
        // All-15 expanded -> uniform DataLayer(15)
        byte[] all15 = new byte[DataLayer.SIZE];
        Arrays.fill(all15, (byte) 0xFF);
        DataLayer dl15 = new DataLayer(all15).compactIfExpanded();
        check(dl15.isDefinitelyFilledWith(15) && dlDataF.get(dl15) == null,
                "compactIfExpanded must collapse all-15 byte[2048] to uniform DataLayer(15)");
        // All-0 expanded -> explicit-all-zero packet mask (!isEmpty(), 0-byte backing)
        DataLayer dl0 = new DataLayer(new byte[DataLayer.SIZE]).compactIfExpanded();
        check(!dl0.isEmpty(), "compactIfExpanded must preserve explicit-all-zero !isEmpty() packet mask");
        byte[] dl0Backing = (byte[]) dlDataF.get(dl0);
        check(dl0Backing != null && dl0Backing.length == 0, "compactIfExpanded should shrink explicit-all-zero backing to 0 bytes");
        for (int i = 0; i < 4096; i++) {
            check(dl0.get(i & 15, (i >>> 8) & 15, (i >>> 4) & 15) == 0, "explicit-all-zero nibble mismatch");
        }
        check(Arrays.equals(dl0.copyData(), new byte[DataLayer.SIZE]), "explicit-all-zero copyData mismatch");
        // Repetitive sky-like expanded -> row-indexed compact, exact readback, CoW set()
        byte[] rep = new byte[DataLayer.SIZE];
        for (int row = 0; row < 256; row++) {
            byte fill = (row < 160) ? (byte) 0xFF : (row < 192 ? (byte) 0x3C : (byte) 0x00);
            Arrays.fill(rep, row * 8, row * 8 + 8, fill);
        }
        byte[] repExpected = rep.clone();
        DataLayer dlRep = new DataLayer(rep).compactIfExpanded();
        byte[] repBacking = (byte[]) dlDataF.get(dlRep);
        check(repBacking != null && repBacking.length < DataLayer.SIZE, "compactIfExpanded should row-index repetitive layer");
        check(Arrays.equals(dlRep.copyData(), repExpected), "compactIfExpanded repetitive copyData mismatch");
        dlRep.set(5, 6, 7, 11);
        check(dlRep.get(5, 6, 7) == 11, "set() after compactIfExpanded failed");

        // 12b. PalettedContainer.compactInPlace() + lazy HashMapPalette in packFromFlatIds
        var strategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
        net.minecraft.world.level.block.state.BlockState[] distinct = new net.minecraft.world.level.block.state.BlockState[24];
        int dIdx = 0;
        for (var st : net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY) {
            distinct[dIdx++] = st;
            if (dIdx == distinct.length) break;
        }
        var pc = new net.minecraft.world.level.chunk.PalettedContainer<>(distinct[0], strategy);
        for (int i = 0; i < 24; i++) {
            pc.set(i & 15, (i >>> 8) & 15, (i >>> 4) & 15, distinct[i]);
        }
        // Now overwrite back down to just 2 states (distinct[0] and distinct[1])
        for (int i = 0; i < 24; i++) {
            pc.set(i & 15, (i >>> 8) & 15, (i >>> 4) & 15, (i & 1) == 0 ? distinct[0] : distinct[1]);
        }
        long verBefore = pc.pillowModVersion;
        pc.compactInPlace();
        check(pc.pillowModVersion > verBefore, "compactInPlace shrinking 5-bit -> 4-bit must bump pillowModVersion");
        for (int i = 0; i < 4096; i++) {
            var expected = (i < 24 && (i & 1) == 1) ? distinct[1] : distinct[0];
            check(pc.get(i & 15, (i >>> 8) & 15, (i >>> 4) & 15) == expected, "compactInPlace 2-state readback mismatch at " + i);
        }
        // Overwrite down to single uniform state -> compactInPlace must shrink to 0-bit uniform
        for (int i = 0; i < 24; i++) {
            pc.set(i & 15, (i >>> 8) & 15, (i >>> 4) & 15, distinct[0]);
        }
        long verBeforeUniform = pc.pillowModVersion;
        pc.compactInPlace();
        check(pc.pillowModVersion > verBeforeUniform, "compactInPlace shrinking to uniform must bump pillowModVersion");
        check(pc.get(0, 0, 0) == distinct[0] && pc.get(15, 15, 15) == distinct[0], "compactInPlace uniform readback failed");

        // Lazy HashMapPalette from packFromFlatIds with 24 distinct states
        Class<?> flatPaletteCls = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$FlatPalette");
        Constructor<?> fpCtor = flatPaletteCls.getDeclaredConstructor(short.class);
        fpCtor.setAccessible(true);
        Method fpInclude = flatPaletteCls.getDeclaredMethod("include", short.class, short[].class);
        fpInclude.setAccessible(true);
        short[] cells = new short[4096];
        net.minecraft.world.level.block.state.BlockState[] byId =
                new net.minecraft.world.level.block.state.BlockState[net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.size()];
        for (int i = 0; i < byId.length; i++) {
            byId[i] = net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.byId(i);
        }
        short firstId = (short) net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(distinct[0]);
        Object fp = fpCtor.newInstance(firstId);
        for (int i = 0; i < 4096; i++) {
            short id = (short) net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(distinct[i % 24]);
            cells[i] = id;
            fpInclude.invoke(fp, id, cells);
        }
        var packed = new net.minecraft.world.level.chunk.PalettedContainer<>(distinct[0], strategy);
        Method packFlatM = net.minecraft.world.level.chunk.PalettedContainer.class.getDeclaredMethod(
                "packFromFlatIds", short[].class, Object[].class, flatPaletteCls);
        packFlatM.setAccessible(true);
        packFlatM.invoke(packed, cells, byId, fp);
        for (int i = 0; i < 4096; i++) {
            check(packed.get(i & 15, (i >>> 8) & 15, (i >>> 4) & 15) == distinct[i % 24], "packFromFlatIds lazy HashMapPalette readback mismatch at " + i);
        }
        packed.set(3, 4, 5, distinct[0]);
        check(packed.get(3, 4, 5) == distinct[0], "set() on lazy HashMapPalette failed to materialize");

        // 12c. Heightmap COW deduplicate + getRawDataReadOnly() sharing + getRawData() CoW detachment
        net.minecraft.world.level.chunk.ProtoChunk fakeChunk =
                (net.minecraft.world.level.chunk.ProtoChunk) UNSAFE.allocateInstance(net.minecraft.world.level.chunk.ProtoChunk.class);
        Field lhaF = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("levelHeightAccessor");
        lhaF.setAccessible(true);
        lhaF.set(fakeChunk, net.minecraft.world.level.LevelHeightAccessor.create(-64, 384));
        var hm1 = new net.minecraft.world.level.levelgen.Heightmap(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE);
        var hm2 = new net.minecraft.world.level.levelgen.Heightmap(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING);
        long[] rawHm = hm1.getRawDataReadOnly().clone();
        rawHm[0] = 0x123456789ABCDEFL;
        hm1.setRawData(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, rawHm);
        hm2.setRawData(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, rawHm.clone());
        Map<net.minecraft.world.level.levelgen.Heightmap.Types, net.minecraft.world.level.levelgen.Heightmap> hmaps =
                new java.util.EnumMap<>(net.minecraft.world.level.levelgen.Heightmap.Types.class);
        hmaps.put(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, hm1);
        hmaps.put(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, hm2);
        net.minecraft.world.level.levelgen.Heightmap.deduplicate(hmaps);
        check(hm1.getRawDataReadOnly() == hm2.getRawDataReadOnly(), "Heightmap.deduplicate must share identical long[] via getRawDataReadOnly()");
        // External getRawData() must detach so caller mutation cannot corrupt sibling!
        long[] detachedRaw = hm1.getRawData();
        check(detachedRaw != hm2.getRawDataReadOnly(), "Heightmap.getRawData() must detach shared backing");
        detachedRaw[0] = 0L;
        check(hm2.getRawDataReadOnly()[0] == 0x123456789ABCDEFL, "mutating getRawData() corrupted sibling Heightmap!");
        // Fresh pair verifies internal setHeight() detaches shared CoW backing cleanly
        var hm3 = new net.minecraft.world.level.levelgen.Heightmap(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE);
        var hm4 = new net.minecraft.world.level.levelgen.Heightmap(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING);
        hm3.setRawData(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, rawHm.clone());
        hm4.setRawData(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, rawHm.clone());
        Map<net.minecraft.world.level.levelgen.Heightmap.Types, net.minecraft.world.level.levelgen.Heightmap> hmaps2 =
                new java.util.EnumMap<>(net.minecraft.world.level.levelgen.Heightmap.Types.class);
        hmaps2.put(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, hm3);
        hmaps2.put(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, hm4);
        net.minecraft.world.level.levelgen.Heightmap.deduplicate(hmaps2);
        check(hm3.getRawDataReadOnly() == hm4.getRawDataReadOnly(), "fresh pair deduplicate must share backing");
        Method setHeightM = net.minecraft.world.level.levelgen.Heightmap.class.getDeclaredMethod("setHeight", int.class, int.class, int.class);
        setHeightM.setAccessible(true);
        setHeightM.invoke(hm3, 0, 0, 120);
        check(hm3.getRawDataReadOnly() != hm4.getRawDataReadOnly(), "Heightmap setHeight must detach shared long[] backing");
        check(hm4.getRawDataReadOnly()[0] == 0x123456789ABCDEFL, "Heightmap CoW setHeight corrupted sibling Heightmap!");

        // 12c2. ChunkAccess lazy structureStarts/structureReferences live-view semantics
        var liveStarts = fakeChunk.getAllStarts();
        var liveRefs = fakeChunk.getAllReferences();
        check(liveStarts.isEmpty() && liveRefs.isEmpty(), "fresh structure views must be empty");
        net.minecraft.world.level.levelgen.structure.StructureStart sentinelStart = sentinelStructureStart();
        fakeChunk.setStartForStructure(null, sentinelStart);
        check(liveStarts.containsKey(null) && liveStarts.get(null) == sentinelStart,
                "previously obtained getAllStarts() view must reflect subsequent mutations");
        fakeChunk.setAllStarts(java.util.Collections.emptyMap());
        check(liveStarts.isEmpty(), "setAllStarts(empty) must clear existing live view in-place");
        fakeChunk.setStartForStructure(null, sentinelStart);
        check(liveStarts.containsKey(null), "setAllStarts(empty) must not detach live view from future mutations");
        fakeChunk.addReferenceForStructure(null, 42L);
        check(liveRefs.containsKey(null) && liveRefs.get(null).contains(42L),
                "previously obtained getAllReferences() view must reflect subsequent mutations");
        fakeChunk.setAllReferences(java.util.Collections.emptyMap());
        check(liveRefs.isEmpty(), "setAllReferences(empty) must clear existing live view in-place");
        fakeChunk.addReferenceForStructure(null, 99L);
        check(liveRefs.containsKey(null) && liveRefs.get(null).contains(99L),
                "setAllReferences(empty) must not detach live view from future mutations");

        // 12c3. SimplePluginManager.pillowSetPrimaryThread write-once & thread-enforcement contract
        final Thread mainTestThread = Thread.currentThread();
        final java.util.logging.Logger silentPmLog = java.util.logging.Logger.getAnonymousLogger();
        silentPmLog.setUseParentHandlers(false);
        org.bukkit.Server mockSrv = (org.bukkit.Server) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (proxy, method, args) -> {
                    if ("isPrimaryThread".equals(method.getName())) return Thread.currentThread() == mainTestThread;
                    if ("getLogger".equals(method.getName())) return silentPmLog;
                    return null;
                });
        org.bukkit.plugin.SimplePluginManager pm = new org.bukkit.plugin.SimplePluginManager(mockSrv, null);
        // Worker thread must NOT be allowed to bind primary thread
        AtomicBoolean workerBindRejected = new AtomicBoolean(false);
        Thread badBinder = new Thread(() -> {
            try {
                pm.pillowSetPrimaryThread(Thread.currentThread());
            } catch (IllegalStateException expected) {
                workerBindRejected.set(true);
            }
        });
        badBinder.start();
        badBinder.join();
        check(workerBindRejected.get(), "worker thread must not be allowed to bind pillowPrimaryThread");
        // Primary thread binds once cleanly
        pm.pillowSetPrimaryThread(mainTestThread);
        // Second bind attempt must be rejected (write-once!)
        boolean secondBindRejected = false;
        try {
            pm.pillowSetPrimaryThread(mainTestThread);
        } catch (IllegalStateException expected) {
            secondBindRejected = true;
        }
        check(secondBindRejected, "pillowSetPrimaryThread must be strictly write-once");
        // Sync event succeeds on primary thread, fails on worker thread
        Event syncEv = new Event(false) {
            private final org.bukkit.event.HandlerList hl = new org.bukkit.event.HandlerList();
            @Override public org.bukkit.event.HandlerList getHandlers() { return hl; }
        };
        pm.callEvent(syncEv);
        AtomicBoolean offThreadRejected = new AtomicBoolean(false);
        Thread offCaller = new Thread(() -> {
            try {
                pm.callEvent(syncEv);
            } catch (IllegalStateException expected) {
                offThreadRejected.set(true);
            }
        });
        offCaller.start();
        offCaller.join();
        check(offThreadRejected.get(), "sync event from non-primary thread must still throw IllegalStateException");

        // 12d. RegionFile VERSION_LZ4 (ID 4) and VERSION_NONE (ID 3) + autoCompactSlackPercent config + background auto-compaction
        Path dir = Files.createTempDirectory("pillow-wavet-storage");
        try {
            CompoundTag sampleTag = new CompoundTag();
            sampleTag.putString("hello", "world-lz4-none");
            sampleTag.putInt("xPos", 3);
            sampleTag.putInt("zPos", -2);
            sampleTag.putByteArray("blob", randomBytes(99L, 8192));

            net.minecraft.world.level.chunk.storage.RegionFileVersion.configure("lz4");
            byte[] lz4Pre = RegionFile.tryCompressChunk(sampleTag);
            check(lz4Pre != null && lz4Pre.length > 5 && lz4Pre[4] == 4, "VERSION_LZ4 tryCompressChunk must produce version=4 record");
            CompoundTag lz4Out = RegionFile.decompressPrecompressedChunk(lz4Pre);
            check(lz4Out != null && "world-lz4-none".equals(lz4Out.getStringOr("hello", ""))
                    && Arrays.equals(lz4Out.getByteArray("blob").orElse(null), sampleTag.getByteArray("blob").orElse(null)),
                    "VERSION_LZ4 decompressPrecompressedChunk round-trip mismatch");

            net.minecraft.world.level.chunk.storage.RegionFileVersion.configure("none");
            byte[] nonePre = RegionFile.tryCompressChunk(sampleTag);
            check(nonePre != null && nonePre.length > 5 && nonePre[4] == 3, "VERSION_NONE tryCompressChunk must produce version=3 record");
            CompoundTag noneOut = RegionFile.decompressPrecompressedChunk(nonePre);
            check(noneOut != null && "world-lz4-none".equals(noneOut.getStringOr("hello", ""))
                    && Arrays.equals(noneOut.getByteArray("blob").orElse(null), sampleTag.getByteArray("blob").orElse(null)),
                    "VERSION_NONE decompressPrecompressedChunk round-trip mismatch");

            // Hostile crafted LZ4 record with compressedLen = 0x7FFF_FF00 must throw IOException immediately (no 2 GiB OOM!)
            byte[] hostileLz4 = new byte[5 + 21];
            hostileLz4[3] = 22;
            hostileLz4[4] = 4; // VERSION_LZ4
            System.arraycopy("LZ4Block".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, hostileLz4, 5, 8);
            hostileLz4[13] = 0x20; // LZ4 method, level 10
            hostileLz4[14] = 0x00; hostileLz4[15] = (byte) 0xFF; hostileLz4[16] = (byte) 0xFF; hostileLz4[17] = 0x7F; // compressedLen = 0x7FFF_FF00
            hostileLz4[18] = 0x10; // originalLen = 16
            boolean lz4Rejected = false;
            try {
                RegionFile.decompressPrecompressedChunk(hostileLz4);
            } catch (IOException expected) {
                lz4Rejected = true;
            }
            check(lz4Rejected, "hostile LZ4 record with giant compressedLen must fail with IOException without OOM");

            // Oversized LZ4 payload (> 2 MiB LOW_HEAP LZ4_SCRATCH_LIMIT) must stream cleanly without OOM
            CompoundTag bigLz4Tag = new CompoundTag();
            bigLz4Tag.putString("kind", "big-lz4-stream");
            bigLz4Tag.putByteArray("zeros", new byte[3 * 1024 * 1024]); // 3 MiB compressible -> tiny LZ4 wire bytes, > 2 MiB scratch limit!
            net.minecraft.world.level.chunk.storage.RegionFileVersion.configure("lz4");
            byte[] bigLz4Pre = RegionFile.tryCompressChunk(bigLz4Tag);
            check(bigLz4Pre != null && bigLz4Pre[4] == 4, "3 MiB LZ4 tryCompressChunk failed");
            CompoundTag bigLz4Out = RegionFile.decompressPrecompressedChunk(bigLz4Pre);
            check(bigLz4Out != null && "big-lz4-stream".equals(bigLz4Out.getStringOr("kind", ""))
                    && bigLz4Out.getByteArray("zeros").orElse(new byte[0]).length == 3 * 1024 * 1024,
                    "oversized LZ4 streaming fallback round-trip mismatch");

            // Full RegionFile read/write + batch round-trip for VERSION_LZ4 and VERSION_NONE
            RegionStorageInfo lz4Info = new RegionStorageInfo("wavet-lz4", Level.OVERWORLD, "region");
            Method batchM = RegionFile.class.getDeclaredMethod("writePrecompressedBatch", List.class, List.class);
            batchM.setAccessible(true);
            String[] optNames = { "lz4", "none" };
            var versions = new net.minecraft.world.level.chunk.storage.RegionFileVersion[] {
                    net.minecraft.world.level.chunk.storage.RegionFileVersion.VERSION_LZ4,
                    net.minecraft.world.level.chunk.storage.RegionFileVersion.VERSION_NONE };
            for (int vi = 0; vi < versions.length; vi++) {
                var ver = versions[vi];
                Path mca = dir.resolve("r." + ver.getId() + ".0.mca");
                net.minecraft.world.level.chunk.storage.RegionFileVersion.configure(optNames[vi]);
                byte[] rec = RegionFile.tryCompressChunk(sampleTag);
                try (RegionFile rf = new RegionFile(lz4Info, mca, dir, ver, false)) {
                    rf.writePrecompressed(new ChunkPos(0, 0), rec);
                    check((boolean) batchM.invoke(rf, List.of(new ChunkPos(1, 0)), List.of(rec)),
                            "writePrecompressedBatch should support " + ver.getId());
                    CompoundTag r0 = rf.readChunkNbt(new ChunkPos(0, 0));
                    CompoundTag r1 = rf.readChunkNbt(new ChunkPos(1, 0));
                    check(r0 != null && "world-lz4-none".equals(r0.getStringOr("hello", "")), "RegionFile readChunkNbt failed for version " + ver.getId());
                    check(r1 != null && "world-lz4-none".equals(r1.getStringOr("hello", "")), "RegionFile batch readChunkNbt failed for version " + ver.getId());
                }
            }
            net.minecraft.world.level.chunk.storage.RegionFileVersion.configure("deflate");

            // Auto-compaction threshold config & clamping
            Path cfg = dir.resolve("pillow.yml");
            org.spigotmc.PillowConfig.init(cfg.toFile());
            check(org.spigotmc.PillowConfig.autoCompactSlackPercent() == 25, "default autoCompactSlackPercent must be 25");
            Files.writeString(cfg, "settings:\n  storage:\n    auto-compact-slack-percent: 40\n");
            check(org.spigotmc.PillowConfig.reload() && org.spigotmc.PillowConfig.autoCompactSlackPercent() == 40,
                    "reloaded autoCompactSlackPercent must be 40");
            Files.writeString(cfg, "settings:\n  storage:\n    auto-compact-slack-percent: 999\n");
            check(org.spigotmc.PillowConfig.reload() && org.spigotmc.PillowConfig.autoCompactSlackPercent() == 90,
                    "autoCompactSlackPercent > 90 must clamp to 90");
            System.setProperty("pillowmc.autoCompactSlackPercent", "15");
            try {
                check(org.spigotmc.PillowConfig.autoCompactSlackPercent() == 15, "-Dpillowmc.autoCompactSlackPercent must override YAML");
            } finally {
                System.clearProperty("pillowmc.autoCompactSlackPercent");
            }
            Files.deleteIfExists(cfg);
            org.spigotmc.PillowConfig.init(cfg.toFile());

            // Real IOWorker + RegionFileStorage cache-eviction -> autoCompactQueue -> Priority.BACKGROUND trigger!
            Path autoDir = dir.resolve("auto");
            Files.createDirectories(autoDir);
            RegionStorageInfo autoInfo = new RegionStorageInfo("wavet-auto", Level.OVERWORLD, "region");
            Path autoMca = autoDir.resolve("r.0.0.mca");
            try (IOWorker worker = new IOWorker(autoInfo, autoDir, false) {}) {
                for (int i = 0; i < 16; i++) {
                    CompoundTag t = new CompoundTag();
                    t.putInt("idx", i);
                    t.putByteArray("pad", randomBytes(1000L + i, 20000)); // ~5 sectors each => ~80 sectors total
                    worker.store(new ChunkPos(i, 0), t);
                }
                worker.synchronize(true).join(); // Flush chunks 0..15 to disk BEFORE deleting 0..14!
                // Clear chunks 0..14 leaving chunk 15 at tail -> ~75 sectors slack (>= 64 sectors & > 90% slack!)
                for (int i = 0; i < 15; i++) {
                    worker.store(new ChunkPos(i, 0), (CompoundTag) null);
                }
                worker.synchronize(true).join();
                long beforeAuto = Files.size(autoMca);
                check(beforeAuto >= 64 * 4096L, "expected >= 64 sectors before eviction auto-compact, got " + beforeAuto);
                // Evict r.0.0.mca purely via read-only loadAsync calls on > MAX_CACHE_SIZE distinct regions!
                // This exercises cache eviction -> autoCompactNotifier -> Priority.BACKGROUND drain on idle IOWorker.
                Field maxCacheF = RegionFileStorage.class.getDeclaredField("MAX_CACHE_SIZE");
                maxCacheF.setAccessible(true);
                int maxCache = maxCacheF.getInt(null);
                List<CompletableFuture<Optional<CompoundTag>>> evictReads = new ArrayList<>();
                for (int r = 1; r <= maxCache + 4; r++) {
                    evictReads.add(worker.loadAsync(new ChunkPos(r * 32, 0)));
                }
                CompletableFuture.allOf(evictReads.toArray(new CompletableFuture[0])).join();
                // Wait up to 5 seconds for the scheduled background auto-compaction to shrink r.0.0.mca!
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline && Files.size(autoMca) >= beforeAuto / 2) {
                    Thread.sleep(20L);
                }
                long afterAuto = Files.size(autoMca);
                check(afterAuto < beforeAuto / 2,
                        "IOWorker cache-eviction background auto-compaction did not shrink r.0.0.mca: before=" + beforeAuto + " after=" + afterAuto);
                // Verify surviving chunk 15 is 100% intact after automatic background compaction!
                Optional<CompoundTag> surviving = worker.loadAsync(new ChunkPos(15, 0)).join();
                check(surviving.isPresent() && surviving.get().getIntOr("idx", -1) == 15,
                        "surviving chunk 15 lost or corrupted after automatic background compaction");
            }

            // 12e. LevelChunkSection non-tag cache + compactForSave() parity
            var sec = new net.minecraft.world.level.chunk.LevelChunkSection(
                    new net.minecraft.world.level.chunk.PalettedContainer<>(
                            net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), strategy), null);
            sec.setBlockState(0, 0, 0, net.minecraft.world.level.block.Blocks.OAK_FENCE.defaultBlockState());
            check(sec.maybeHasLargeCollisionShape(), "non-tag cache miss -> largeCollisionShape must be true");
            check(sec.maybeHasLargeCollisionShape(), "non-tag cache hit -> largeCollisionShape must stay true");
            for (int i = 1; i < 20; i++) {
                sec.setBlockState(i & 15, (i >>> 4) & 15, 1, distinct[i]);
            }
            for (int i = 1; i < 20; i++) {
                sec.setBlockState(i & 15, (i >>> 4) & 15, 1, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            }
            sec.setBlockState(0, 0, 0, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            sec.compactForSave();
            check(!sec.maybeHasLargeCollisionShape() && sec.hasOnlyAir(),
                    "compactForSave must keep non-tag capability cache coherent");
        } finally {
            net.minecraft.world.level.chunk.storage.RegionFileVersion.configure("deflate");
            try (var stream = Files.walk(dir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    // 13. Wave U breakthroughs: PlayerChunkSender bounds/inline keys, BlockStateBase.pillowHasNeighborChanged,
    //     FastDeflater HT4 all-level parity + zero prev[] on L1..L6, GenerationChunkHolder idle ProtoChunk flat-section packing.
    private static void testWaveUBreakthroughs() throws Exception {
        // 13a. PlayerChunkSender differential test across 0 -> 1..4 (inline) -> 5..768 (Bloom+bbox) -> 769+ (bbox+set) -> drops back to 0
        net.minecraft.server.network.PlayerChunkSender sender = new net.minecraft.server.network.PlayerChunkSender(false);
        Set<Long> expected = new HashSet<>();
        Field pendingSetF = net.minecraft.server.network.PlayerChunkSender.class.getDeclaredField("pendingChunks");
        pendingSetF.setAccessible(true);
        Method rebuildM = net.minecraft.server.network.PlayerChunkSender.class.getDeclaredMethod("rebuildPendingBloom");
        rebuildM.setAccessible(true);
        it.unimi.dsi.fastutil.longs.LongSet rawPending = (it.unimi.dsi.fastutil.longs.LongSet) pendingSetF.get(sender);

        // Edge coordinates including negative X/Z and large values
        ChunkPos[] edgeCoords = {
                new ChunkPos(0, 0), new ChunkPos(-1, -1), new ChunkPos(-50000, 75000),
                new ChunkPos(50000, -75000), new ChunkPos(-1, 0), new ChunkPos(0, -1)
        };
        for (ChunkPos cp : edgeCoords) {
            sender.markChunkPendingToSend(cp);
            expected.add(packChunkPos(cp));
            // Duplicate add must be a no-op
            sender.markChunkPendingToSend(cp);
            for (ChunkPos probe : edgeCoords) {
                check(sender.isPending(packChunkPos(probe)) == expected.contains(packChunkPos(probe)),
                        "PlayerChunkSender mismatch after add " + cp + " probing " + probe);
            }
            check(!sender.isPending(packChunkPos(999999, 999999)), "far out-of-bounds chunk must not be pending");
            check(!sender.isPending(packChunkPos(-999999, -999999)), "far negative out-of-bounds chunk must not be pending");
        }
        // Grow past 768 to exercise > PENDING_BLOOM_MAX path, then shrink back through 768 -> 5 -> 4 -> 1 -> 0
        Random rng = new Random(0xC0FFEE55L);
        List<ChunkPos> added = new ArrayList<>(Arrays.asList(edgeCoords));
        for (int i = 0; i < 820; i++) {
            ChunkPos cp = new ChunkPos(rng.nextInt(400) - 200, rng.nextInt(400) - 200);
            sender.markChunkPendingToSend(cp);
            if (expected.add(packChunkPos(cp))) {
                added.add(cp);
            }
        }
        check(expected.size() > 768, "expected > 768 pending chunks for overflow test");
        for (ChunkPos cp : added) {
            check(sender.isPending(packChunkPos(cp)), "missing pending chunk in >768 mode: " + cp);
        }
        for (int i = 0; i < 200; i++) {
            long p = packChunkPos(rng.nextInt(500) - 250, rng.nextInt(500) - 250);
            check(sender.isPending(p) == expected.contains(p), "mismatch in >768 mode for " + p);
        }
        // Shrink down step-by-step past 768, 5, 4, 1, 0
        int[] checkpoints = {768, 767, 10, 5, 4, 3, 2, 1, 0};
        for (int target : checkpoints) {
            while (expected.size() > target) {
                ChunkPos cp = added.remove(added.size() - 1);
                rawPending.remove(packChunkPos(cp));
                expected.remove(packChunkPos(cp));
            }
            rebuildM.invoke(sender);
            for (ChunkPos cp : added) {
                check(sender.isPending(packChunkPos(cp)), "missing pending chunk at size=" + target + ": " + cp);
            }
            for (int i = 0; i < 100; i++) {
                long p = packChunkPos(rng.nextInt(500) - 250, rng.nextInt(500) - 250);
                check(sender.isPending(p) == expected.contains(p), "mismatch at size=" + target);
            }
            check(sender.hasNoPendingChunks() == (target == 0), "hasNoPendingChunks mismatch at size=" + target);
        }

        // 13b. BlockStateBase.pillowHasNeighborChanged() exact classification
        check(!net.minecraft.world.level.block.Blocks.AIR.defaultBlockState().pillowHasNeighborChanged(), "AIR must not override neighborChanged");
        check(!net.minecraft.world.level.block.Blocks.STONE.defaultBlockState().pillowHasNeighborChanged(), "STONE must not override neighborChanged");
        check(!net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState().pillowHasNeighborChanged(), "DIRT must not override neighborChanged");
        check(!net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState().pillowHasNeighborChanged(), "GLASS must not override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.REDSTONE_WIRE.defaultBlockState().pillowHasNeighborChanged(), "REDSTONE_WIRE must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.REDSTONE_TORCH.defaultBlockState().pillowHasNeighborChanged(), "REDSTONE_TORCH must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.PISTON.defaultBlockState().pillowHasNeighborChanged(), "PISTON must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.COMPARATOR.defaultBlockState().pillowHasNeighborChanged(), "COMPARATOR must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.REPEATER.defaultBlockState().pillowHasNeighborChanged(), "REPEATER must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.HOPPER.defaultBlockState().pillowHasNeighborChanged(), "HOPPER must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.TNT.defaultBlockState().pillowHasNeighborChanged(), "TNT must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.OAK_DOOR.defaultBlockState().pillowHasNeighborChanged(), "OAK_DOOR must override neighborChanged");
        check(net.minecraft.world.level.block.Blocks.RAIL.defaultBlockState().pillowHasNeighborChanged(), "RAIL must override neighborChanged");

        // 13c. FastDeflater HT4 (levels 1-6) zero prev[] memory + exact round-trip across levels 0-9,
        //      plus tight-buffer / fastEnd=end-12 tail-transition & non-zero inOff/outOff slice boundary checks
        Field prevF = net.minecraft.util.FastDeflater.class.getDeclaredField("prev");
        prevF.setAccessible(true);
        Field head4F = net.minecraft.util.FastDeflater.class.getDeclaredField("head4");
        head4F.setAccessible(true);
        byte[] multiBlock = new byte[140_000];
        for (int i = 0; i < multiBlock.length; i++) {
            multiBlock[i] = (i % 97 < 40) ? 0 : (byte) ((i * 13 + (i >>> 6)) & 0xFF);
        }
        byte[] tinyFixed = "hello-fixed-huffman-check-12345".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] incompressible = randomBytes(0x987654321L, 8192);
        byte[] mixedMedium = new byte[4096];
        for (int i = 0; i < mixedMedium.length; i++) {
            mixedMedium[i] = (i & 31) < 12 ? (byte) (i >>> 5) : (byte) ((i * 73) ^ (i >>> 2));
        }
        byte[][] payloads = {new byte[0], tinyFixed, mixedMedium, incompressible, multiBlock};
        for (int lvl = 0; lvl <= 9; lvl++) {
            net.minecraft.util.FastDeflater fd = new net.minecraft.util.FastDeflater(lvl);
            if (lvl == 0) {
                check(head4F.get(fd) == null && prevF.get(fd) == null, "level 0 must not allocate head4 or prev");
            } else if (lvl <= 6) {
                check(prevF.get(fd) == null, "HT4 level " + lvl + " must not allocate prev[] array");
            }
            for (byte[] payload : payloads) {
                byte[] comp = new byte[net.minecraft.util.FastDeflater.maxCompressedSize(payload.length)];
                int written = fd.compressZlib(payload, 0, payload.length, comp, 0, comp.length);
                java.util.zip.Inflater inf = new java.util.zip.Inflater();
                try {
                    inf.setInput(comp, 0, written);
                    byte[] dec = new byte[payload.length + 1];
                    int got = inf.inflate(dec);
                    check(got == payload.length && inf.finished() && inf.getRemaining() == 0,
                            "FastDeflater round-trip failed at level=" + lvl + " len=" + payload.length);
                    check(Arrays.equals(payload, 0, payload.length, dec, 0, got),
                            "FastDeflater byte mismatch at level=" + lvl + " len=" + payload.length);
                } finally {
                    inf.end();
                }
                // Exercise tight output-buffer boundaries (exactLen - 1 .. exactLen + 14) with non-zero inOff/outOff sentinels
                if (lvl >= 1 && lvl <= 6 && payload.length > 0 && payload.length <= 8192) {
                    int inPad = 7;
                    byte[] paddedIn = new byte[payload.length + inPad * 2];
                    Arrays.fill(paddedIn, (byte) 0xA5);
                    System.arraycopy(payload, 0, paddedIn, inPad, payload.length);
                    int outPad = 11;
                    for (int cap = Math.max(0, written - 2); cap <= written + 14; cap++) {
                        byte[] paddedOut = new byte[cap + outPad * 2];
                        Arrays.fill(paddedOut, (byte) 0x5A);
                        int w = fd.compressZlib(paddedIn, inPad, payload.length, paddedOut, outPad, cap);
                        for (int g = 0; g < outPad; g++) {
                            check(paddedOut[g] == (byte) 0x5A && paddedOut[outPad + cap + g] == (byte) 0x5A,
                                    "FastDeflater overwrote slice sentinel at lvl=" + lvl + " cap=" + cap);
                        }
                        if (cap < written) {
                            check(w == -1, "expected overflow (-1) for cap=" + cap + " < written=" + written);
                        } else {
                            check(w == written, "tight cap=" + cap + " wrote " + w + " != expected " + written);
                            check(Arrays.equals(comp, 0, written, paddedOut, outPad, outPad + w),
                                    "tight cap=" + cap + " output differed from full buffer at lvl=" + lvl);
                        }
                    }
                }
            }
        }

        // 13d. GenerationChunkHolder.decreaseGenerationRefCount packs idle border ProtoChunk flat sections safely
        net.minecraft.world.level.LevelHeightAccessor heightAcc = net.minecraft.world.level.LevelHeightAccessor.create(0, 32);
        var stateStrategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
        net.minecraft.world.level.chunk.LevelChunkSection[] secs = new net.minecraft.world.level.chunk.LevelChunkSection[2];
        for (int i = 0; i < 2; i++) {
            secs[i] = new net.minecraft.world.level.chunk.LevelChunkSection(
                    new net.minecraft.world.level.chunk.PalettedContainer<>(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), stateStrategy), null);
            secs[i].enableFlatStaging();
        }
        net.minecraft.world.level.chunk.ProtoChunk proto = new net.minecraft.world.level.chunk.ProtoChunk(
                new ChunkPos(7, -3), net.minecraft.world.level.chunk.UpgradeData.EMPTY, secs,
                new net.minecraft.world.ticks.ProtoChunkTicks<>(), new net.minecraft.world.ticks.ProtoChunkTicks<>(),
                heightAcc, null, null);
        secs[0].setBlockState(1, 2, 3, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), false);
        secs[0].setBlockState(4, 5, 6, net.minecraft.world.level.block.Blocks.DIAMOND_ORE.defaultBlockState(), false);
        check(proto.hasFlatSections() && secs[0].getFlatIdsOrNull() != null, "ProtoChunk must have active flatIds before release");

        List<CompletableFuture<?>> saveDeps = new ArrayList<>();
        net.minecraft.server.level.GenerationChunkHolder holder = new net.minecraft.server.level.GenerationChunkHolder(new ChunkPos(7, -3)) {
            @Override
            protected void addSaveDependency(CompletableFuture<?> sync) { saveDeps.add(sync); }
            @Override
            public int getTicketLevel() { return 35; }
            @Override
            public int getQueueLevel() { return 35; }
        };
        net.minecraft.world.level.chunk.status.ChunkStatus terrainStatus = terrainOrSurfaceStatus();
        Field startedF = net.minecraft.server.level.GenerationChunkHolder.class.getDeclaredField("startedWork");
        startedF.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicReference<Object>) startedF.get(holder))
                .set(terrainStatus);
        Field completedF = net.minecraft.server.level.GenerationChunkHolder.class.getDeclaredField("completedChunks");
        completedF.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicReferenceArray<Object>) completedF.get(holder))
                .set(terrainStatus.getIndex(), proto);

        holder.increaseGenerationRefCount();
        holder.increaseGenerationRefCount();
        check(saveDeps.size() == 1 && !saveDeps.get(0).isDone(), "save dependency must be incomplete while refCount > 0");
        holder.decreaseGenerationRefCount();
        check(proto.hasFlatSections(), "ProtoChunk must KEEP flatIds while generationRefCount > 0 (active worldgen)");
        check(!saveDeps.get(0).isDone(), "save dependency must remain incomplete at refCount=1");
        holder.decreaseGenerationRefCount();
        check(!proto.hasFlatSections() && secs[0].getFlatIdsOrNull() == null,
                "idle border ProtoChunk must pack and release flatIds when generationRefCount reaches 0");
        check(saveDeps.get(0).isDone(), "save dependency must complete when generationRefCount reaches 0");
        check(secs[0].getBlockState(1, 2, 3) == net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                "STONE lost after idle border ProtoChunk flat packing");
        check(secs[0].getBlockState(4, 5, 6) == net.minecraft.world.level.block.Blocks.DIAMOND_ORE.defaultBlockState(),
                "DIAMOND_ORE lost after idle border ProtoChunk flat packing");

        // 13e. ChunkGenerationTask.releaseClaim must release EVERY holder even when earlier holders throw distinct OR shared Throwable instances
        IllegalStateException sharedFailure = new IllegalStateException("simulated-pack-failure-2");
        AtomicInteger releasedCount = new AtomicInteger();
        List<net.minecraft.server.level.GenerationChunkHolder> claimHolders = new ArrayList<>();
        net.minecraft.server.level.GeneratingChunkMap fakeMap = new net.minecraft.server.level.GeneratingChunkMap() {
            @Override
            public net.minecraft.server.level.GenerationChunkHolder acquireGeneration(long chunkNode) {
                net.minecraft.server.level.GenerationChunkHolder h = new net.minecraft.server.level.GenerationChunkHolder(new ChunkPos(ChunkPos.getX(chunkNode), ChunkPos.getZ(chunkNode))) {
                    @Override protected void addSaveDependency(CompletableFuture<?> sync) {}
                    @Override public int getTicketLevel() { return 35; }
                    @Override public int getQueueLevel() { return 35; }
                };
                h.increaseGenerationRefCount();
                claimHolders.add(h);
                return h;
            }
            @Override
            public void releaseGeneration(net.minecraft.server.level.GenerationChunkHolder h) {
                int idx = releasedCount.incrementAndGet();
                h.decreaseGenerationRefCount();
                if (idx == 2 || idx == 4) {
                    throw sharedFailure; // same Throwable instance twice: must NOT self-suppress!
                }
                if (idx == 5) {
                    throw new IllegalStateException("simulated-pack-failure-5");
                }
            }
            @Override
            public CompletableFuture<net.minecraft.world.level.chunk.ChunkAccess> applyStep(
                    net.minecraft.server.level.GenerationChunkHolder h,
                    net.minecraft.world.level.chunk.status.ChunkStep step,
                    net.minecraft.util.StaticCache2D<net.minecraft.server.level.GenerationChunkHolder> cache) {
                return CompletableFuture.completedFuture(null);
            }
            @Override
            public net.minecraft.server.level.ChunkGenerationTask scheduleGenerationTask(
                    net.minecraft.world.level.chunk.status.ChunkStatus status, ChunkPos pos) {
                return null;
            }
            @Override
            public void runGenerationTasks() {}
        };
        net.minecraft.server.level.ChunkGenerationTask genTask = net.minecraft.server.level.ChunkGenerationTask.create(
                fakeMap, net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES, new ChunkPos(0, 0));
        check(claimHolders.size() > 5, "expected multiple holders in StaticCache2D, got " + claimHolders.size());
        Method releaseClaimM = net.minecraft.server.level.ChunkGenerationTask.class.getDeclaredMethod("releaseClaim");
        releaseClaimM.setAccessible(true);
        Throwable caughtRelease = null;
        try {
            releaseClaimM.invoke(genTask);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            caughtRelease = ite.getCause();
        }
        check(caughtRelease instanceof IllegalStateException && "simulated-pack-failure-2".equals(caughtRelease.getMessage()),
                "releaseClaim must propagate first failure, got " + caughtRelease);
        check(caughtRelease.getSuppressed().length == 1 && "simulated-pack-failure-5".equals(caughtRelease.getSuppressed()[0].getMessage()),
                "releaseClaim must attach subsequent failures as suppressed");
        check(releasedCount.get() == claimHolders.size(),
                "releaseClaim leaked claims: released=" + releasedCount.get() + " total=" + claimHolders.size());
        Field refCntF = net.minecraft.server.level.GenerationChunkHolder.class.getDeclaredField("generationRefCount");
        refCntF.setAccessible(true);
        for (net.minecraft.server.level.GenerationChunkHolder ch : claimHolders) {
            int rc = refCntF.getType() == AtomicInteger.class
                    ? ((AtomicInteger) refCntF.get(ch)).get()
                    : refCntF.getInt(ch);
            check(rc == 0, "holder still retained non-zero generationRefCount after releaseClaim failure");
        }

        // 13f. CollectingNeighborUpdater custom BlockPos subclass must NOT invoke getX/Y/Z unnecessarily before relative(dir)
        AtomicInteger customCoordReads = new AtomicInteger();
        AtomicInteger customRelativeCalls = new AtomicInteger();
        net.minecraft.core.BlockPos customPos = new net.minecraft.core.BlockPos(10, 64, 10) {
            @Override public int getX() { customCoordReads.incrementAndGet(); return super.getX(); }
            @Override public int getY() { customCoordReads.incrementAndGet(); return super.getY(); }
            @Override public int getZ() { customCoordReads.incrementAndGet(); return super.getZ(); }
            @Override public net.minecraft.core.BlockPos immutable() { return this; }
            @Override public net.minecraft.core.BlockPos relative(net.minecraft.core.Direction dir) {
                customRelativeCalls.incrementAndGet();
                return new net.minecraft.core.BlockPos(super.getX() + dir.getStepX(), super.getY() + dir.getStepY(), super.getZ() + dir.getStepZ());
            }
        };
        net.minecraft.world.level.redstone.CollectingNeighborUpdater dummyUpdater =
                new net.minecraft.world.level.redstone.CollectingNeighborUpdater(null, 16);
        Class<?> multiCls = Class.forName("net.minecraft.world.level.redstone.CollectingNeighborUpdater$MultiNeighborUpdate");
        Constructor<?> multiCtor = multiCls.getDeclaredConstructor(
                net.minecraft.world.level.redstone.CollectingNeighborUpdater.class,
                net.minecraft.core.BlockPos.class,
                net.minecraft.world.level.block.Block.class,
                net.minecraft.world.level.redstone.Orientation.class,
                net.minecraft.core.Direction.class);
        multiCtor.setAccessible(true);
        Object multiUpdate = multiCtor.newInstance(dummyUpdater, customPos, net.minecraft.world.level.block.Blocks.STONE, null, null);
        net.minecraft.world.level.Level stubLevel = (net.minecraft.world.level.Level) UNSAFE.allocateInstance(stubLevelClass());
        Method runNextM = multiCls.getDeclaredMethod("runNext", net.minecraft.world.level.Level.class);
        runNextM.setAccessible(true);
        try {
            runNextM.invoke(multiUpdate, stubLevel);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            check(ite.getCause() instanceof UnsupportedOperationException && "reached-fallback".equals(ite.getCause().getMessage()),
                    "unexpected failure in custom BlockPos test: " + ite.getCause());
        }
        check(customCoordReads.get() == 0 && customRelativeCalls.get() == 1,
                "custom BlockPos should delegate directly to relative(dir) without calling getX/Y/Z: reads="
                        + customCoordReads.get() + " rel=" + customRelativeCalls.get());
    }

    // 14. Wave V: WorldBorder static/moving extent parity, BlockBehaviour no-op flags,
    //     Entity inline position ref guard, SimplePluginManager outlined sync/async/nag/cancel parity,
    //     and RedstoneWireBlock.pillowSetShouldSignal + fused evaluator guards.
    private static void testWaveVBreakthroughs() throws Exception {
        // 14a. WorldBorder static & moving extent parity across ChunkPos, (x,z), and (x,z,margin)
        net.minecraft.world.level.border.WorldBorder wb = new net.minecraft.world.level.border.WorldBorder();
        wb.setCenter(100.0D, -200.0D);
        wb.setSize(64.0D); // [68..132] x [-232..-168]
        check(wb.isWithinBounds(68.0D, -232.0D), "WorldBorder min corner should be inclusive");
        check(!wb.isWithinBounds(132.0D, -200.0D), "WorldBorder maxX should be exclusive");
        check(!wb.isWithinBounds(100.0D, -168.0D), "WorldBorder maxZ should be exclusive");
        check(wb.isWithinBounds(133.0D, -167.0D, 2.0D), "WorldBorder margin should expand bounds");
        check(wb.isWithinBounds(new ChunkPos(5, -13)), "chunk [80..95]x[-208..-193] must be inside border");
        check(!wb.isWithinBounds(new ChunkPos(4, -13)), "chunk [64..79] straddling minX=68 must be outside border");
        check(!wb.isWithinBounds(new ChunkPos(8, -13)), "chunk [128..143] straddling maxX=132 must be outside border");
        wb.setSize(0.0D);
        check(!wb.isWithinBounds(new ChunkPos(6, -13)), "zero-size border must reject all chunks");
        wb.lerpSizeBetween(64.0D, 128.0D, 100L, 0L); // MovingBorderExtent
        check(wb.isWithinBounds(new ChunkPos(5, -13)), "moving border must remain accurate");
        check(!wb.isWithinBounds(new ChunkPos(4, -13)), "moving border must reject straddling chunk");
        // Subclass overriding getMinX() must keep virtual dispatch
        net.minecraft.world.level.border.WorldBorder customWb = new net.minecraft.world.level.border.WorldBorder() {
            @Override public double getMinX() { return 500.0D; }
        };
        customWb.setCenter(0.0D, 0.0D);
        customWb.setSize(2000.0D);
        check(!customWb.isWithinBounds(0.0D, 0.0D), "WorldBorder subclass overriding getMinX must keep virtual dispatch");
        check(!customWb.isWithinBounds(new ChunkPos(0, 0)), "WorldBorder subclass ChunkPos must keep virtual dispatch");

        // 14b. BlockBehaviour no-op flags for handleNeighborChanged, onPlace, affectNeighborsAfterRemoval
        net.minecraft.world.level.block.state.BlockState stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState wire = net.minecraft.world.level.block.Blocks.REDSTONE_WIRE.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState chest = net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState();
        Field pfField = net.minecraft.world.level.block.state.BlockBehaviour.BlockStateBase.class.getDeclaredField("pillowFlags");
        pfField.setAccessible(true);
        int stoneFlags = pfField.getShort(stone);
        int wireFlags = pfField.getShort(wire);
        int chestFlags = pfField.getShort(chest);
        check((stoneFlags & (1 << 10)) == 0 && (stoneFlags & (1 << 11)) == 0 && (stoneFlags & (1 << 12)) == 0,
                "STONE must have no-op neighborChanged/onPlace/affectNeighborsAfterRemoval flags");
        check((wireFlags & (1 << 10)) != 0 && (wireFlags & (1 << 11)) != 0 && (wireFlags & (1 << 12)) != 0,
                "REDSTONE_WIRE must report overrides for neighborChanged/onPlace/affectNeighborsAfterRemoval");
        check((chestFlags & (1 << 12)) != 0, "CHEST must report override for affectNeighborsAfterRemoval");
        // No-op STONE calls must safely return without touching null level; onPlace must still invoke Spigot AsyncCatcher
        stone.handleNeighborChanged(null, net.minecraft.core.BlockPos.ZERO, net.minecraft.world.level.block.Blocks.STONE, null, false);
        stone.affectNeighborsAfterRemoval(null, net.minecraft.core.BlockPos.ZERO, false);
        boolean prevAsyncCatcher = org.spigotmc.AsyncCatcher.enabled;
        try {
            org.spigotmc.AsyncCatcher.enabled = false;
            stone.onPlace(null, net.minecraft.core.BlockPos.ZERO, stone, false, null);
        } finally {
            org.spigotmc.AsyncCatcher.enabled = prevAsyncCatcher;
        }
        // Verify onPlace STILL triggers AsyncCatcher when enabled off-thread (MinecraftServer.getServer() == null -> NPE/ISE from AsyncCatcher, NOT silent return!)
        boolean caughtAsyncGuard = false;
        org.spigotmc.AsyncCatcher.enabled = true;
        try {
            stone.onPlace(null, net.minecraft.core.BlockPos.ZERO, stone, false, null);
        } catch (IllegalStateException | NullPointerException expected) {
            caughtAsyncGuard = true;
        } finally {
            org.spigotmc.AsyncCatcher.enabled = prevAsyncCatcher;
        }
        check(caughtAsyncGuard, "STONE.onPlace fast exit must still execute AsyncCatcher.catchOp");

        // 14c. Fused redstone evaluation (interior, section boundaries ly==0/15, short-circuit 15,
        //      mutation fallback -(best+2), custom non-default conductor fallback -(best+2),
        //      and shouldSignal disabled BEFORE chunk acquisition & preserved on exception)
        net.minecraft.world.level.block.Block rw = net.minecraft.world.level.block.Blocks.REDSTONE_WIRE;
        check(rwShouldSignal(rw), "RedstoneWireBlock shouldSignal default must be true");
        rwSetShouldSignal(rw, false);
        check(!rwShouldSignal(rw), "RedstoneWireBlock pillowSetShouldSignal(false) failed");
        rwSetShouldSignal(rw, true);
        check(rwShouldSignal(rw), "RedstoneWireBlock pillowSetShouldSignal(true) failed");
        net.minecraft.world.level.Level stubLvl = (net.minecraft.world.level.Level) UNSAFE.allocateInstance(stubLevelClass());
        check(calcWireTargetStrength(stubLvl, net.minecraft.core.BlockPos.ZERO, rw) == -1,
                "non-exact ServerLevel subclass must return -1 from pillowCalculateWireTargetStrength");

        // Construct an exact ServerLevel + ServerChunkCache + LevelChunk fixture (sections y=0..63, 4 sections)
        net.minecraft.server.level.ServerLevel fakeSl = (net.minecraft.server.level.ServerLevel) UNSAFE.allocateInstance(net.minecraft.server.level.ServerLevel.class);
        net.minecraft.server.level.ServerChunkCache fakeScc = (net.minecraft.server.level.ServerChunkCache) UNSAFE.allocateInstance(net.minecraft.server.level.ServerChunkCache.class);
        net.minecraft.world.level.TicketStorage fakeTickets = new net.minecraft.world.level.TicketStorage();
        fakeTickets.pillowUnknownTicketEpoch = 7;
        net.minecraft.world.level.dimension.DimensionType dimType = createTestDimensionType();
        setField(fakeSl, net.minecraft.world.level.Level.class, "dimensionTypeRegistration", net.minecraft.core.Holder.direct(dimType));
        setField(fakeSl, net.minecraft.world.level.Level.class, "thread", Thread.currentThread());
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "chunkSource", fakeScc);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "waypointManager", new net.minecraft.server.waypoints.ServerWaypointManager());
        org.bukkit.craftbukkit.CraftWorld fakeCw = (org.bukkit.craftbukkit.CraftWorld) UNSAFE.allocateInstance(org.bukkit.craftbukkit.CraftWorld.class);
        setField(fakeSl, net.minecraft.world.level.Level.class, "world", fakeCw);
        setField(fakeCw, org.bukkit.craftbukkit.CraftWorld.class, "world", fakeSl);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "mainThread", Thread.currentThread());
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "ticketStorage", fakeTickets);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "fastFullCacheEpoch", 1);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "fastFullChunkGen", new int[4096]);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "fastFullChunkPos", new long[4096]);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "fastFullChunks", new LevelChunk[4096]);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastChunkPos", new long[4]);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastChunkStatus", new net.minecraft.world.level.chunk.status.ChunkStatus[4]);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastChunk", new net.minecraft.world.level.chunk.ChunkAccess[4]);

        LevelChunk fakeChunk = (LevelChunk) UNSAFE.allocateInstance(LevelChunk.class);
        var waveVStateStrategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
        net.minecraft.world.level.chunk.LevelChunkSection[] fakeSecs = new net.minecraft.world.level.chunk.LevelChunkSection[4];
        for (int si = 0; si < 4; si++) {
            fakeSecs[si] = new net.minecraft.world.level.chunk.LevelChunkSection(
                    new net.minecraft.world.level.chunk.PalettedContainer<>(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), waveVStateStrategy), null);
        }
        setField(fakeChunk, net.minecraft.world.level.chunk.ChunkAccess.class, "sections", fakeSecs);
        setField(fakeChunk, net.minecraft.world.level.chunk.ChunkAccess.class, "chunkPos", new ChunkPos(0, 0));
        fakeChunk.pillowUnknownTicketEpoch = 7;
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastX", 0);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastZ", 0);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastChunk", fakeChunk);

        // 14c-i. Interior horizontal wire power 12 -> fused returns 11
        net.minecraft.world.level.block.state.BlockState wire12 = wire.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER, 12);
        net.minecraft.world.level.block.state.BlockState wire10 = wire.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER, 10);
        net.minecraft.world.level.block.state.BlockState wire9 = wire.setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER, 9);
        fakeSecs[1].setBlockState(5, 5, 5, wire, false);
        fakeSecs[1].setBlockState(6, 5, 5, wire12, false);
        check(calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(5, 21, 5), rw) == 11,
                "fused interior horizontal wire power 12 must yield 11");
        check(rwShouldSignal(rw), "shouldSignal must be restored to true after fused evaluation");

        // 14c-ii. Section boundary ly == 15 diagonal-up wire power 10 -> fused returns 9
        fakeSecs[1].setBlockState(8, 15, 8, wire, false);
        fakeSecs[1].setBlockState(9, 15, 8, stone, false); // east conductor
        fakeSecs[2].setBlockState(9, 0, 8, wire10, false); // east-up wire in next section (ly==0)
        check(calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(8, 31, 8), rw) == 9,
                "fused ly==15 diagonal-up wire power 10 must yield 9");

        // 14c-iii. Section boundary ly == 0 diagonal-down wire power 9 -> fused returns 8
        fakeSecs[2].setBlockState(4, 0, 10, wire, false);
        fakeSecs[1].setBlockState(4, 15, 9, wire9, false); // north-down wire in previous section (ly==15)
        check(calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(4, 32, 10), rw) == 8,
                "fused ly==0 diagonal-down wire power 9 must yield 8");

        // 14c-iv. Direct REDSTONE_BLOCK neighbor short-circuits to 15
        fakeSecs[1].setBlockState(5, 5, 4, net.minecraft.world.level.block.Blocks.REDSTONE_BLOCK.defaultBlockState(), false);
        check(calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(5, 21, 5), rw) == 15,
                "fused REDSTONE_BLOCK neighbor must short-circuit to 15");
        check(rwShouldSignal(rw), "shouldSignal must be restored to true after 15 short-circuit");
        fakeSecs[1].setBlockState(5, 5, 4, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), false);

        // 14c-v. Non-default conductor (custom isRedstoneConductor predicate) returns -(best+2) without re-running Phase 1
        AtomicInteger customSigCalls = new AtomicInteger();
        net.minecraft.world.level.block.Block customBlock = (net.minecraft.world.level.block.Block) UNSAFE.allocateInstance(CustomSigCondBlock.class);
        setField(customBlock, CustomSigCondBlock.class, "calls", customSigCalls);
        setField(customBlock, CustomSigCondBlock.class, "signal", 6);
        setField(customBlock, net.minecraft.world.level.block.state.BlockBehaviour.class, "properties",
                net.minecraft.world.level.block.state.BlockBehaviour.Properties.of().isRedstoneConductor((s, g, p) -> false));
        net.minecraft.world.level.block.state.BlockState customBlockState = makeSyntheticBlockState(customBlock);
        fakeSecs[1].setBlockState(5, 5, 6, customBlockState, false);
        int encoded = calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(5, 21, 5), rw);
        check(encoded == -(6 + 2), "non-default conductor must return -(best+2), got " + encoded);
        check(customSigCalls.get() == 1, "Phase 1 must call custom getSignal exactly once");
        // Verify DefaultRedstoneWireEvaluator.calculateTargetStrength handles -(best+2) WITHOUT re-calling getBlockSignal!
        net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator eval =
                net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator.class
                        .getConstructor(rw.getClass()).newInstance(rw);
        Method calcTargetM = net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator.class
                .getDeclaredMethod("calculateTargetStrength", net.minecraft.world.level.Level.class, net.minecraft.core.BlockPos.class);
        calcTargetM.setAccessible(true);
        customSigCalls.set(0);
        int evalOut = (Integer) calcTargetM.invoke(eval, fakeSl, new net.minecraft.core.BlockPos(5, 21, 5));
        check(evalOut == 11 && customSigCalls.get() == 1,
                "calculateTargetStrength must not re-run Phase 1 on -(best+2): out=" + evalOut + " calls=" + customSigCalls.get());
        fakeSecs[1].setBlockState(5, 5, 6, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), false);

        // 14c-vi. World mutation during Phase 1 (pillowBlockChangeCount bumped inside getSignal) returns -(best+2)
        net.minecraft.world.level.block.Block mutBlock = (net.minecraft.world.level.block.Block) UNSAFE.allocateInstance(MutatingSigBlock.class);
        setField(mutBlock, MutatingSigBlock.class, "targetLevel", fakeSl);
        setField(mutBlock, MutatingSigBlock.class, "signal", 4);
        setField(mutBlock, net.minecraft.world.level.block.state.BlockBehaviour.class, "properties",
                net.minecraft.world.level.block.state.BlockBehaviour.Properties.of());
        net.minecraft.world.level.block.state.BlockState mutBlockState = makeSyntheticBlockState(mutBlock);
        fakeSecs[1].setBlockState(5, 5, 6, mutBlockState, false);
        int mutEncoded = calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(5, 21, 5), rw);
        check(mutEncoded == -(4 + 2), "mutation during Phase 1 must return -(best+2), got " + mutEncoded);
        fakeSecs[1].setBlockState(5, 5, 6, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), false);

        // 14c-vii. shouldSignal must be disabled BEFORE chunk acquisition and remain disabled on exception (Vanilla parity)
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastX", Integer.MIN_VALUE);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastChunk", null);
        boolean chunkExCaught = false;
        try {
            calcWireTargetStrength(fakeSl, new net.minecraft.core.BlockPos(5, 21, 5), rw);
        } catch (NullPointerException expected) {
            chunkExCaught = true;
        }
        check(chunkExCaught && !rwShouldSignal(rw),
                "shouldSignal must be disabled before chunk acquisition and remain disabled on exception");
        rwSetShouldSignal(rw, true);
        // Restore L1 cache for subsequent tests
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastX", 0);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastZ", 0);
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "lastFastChunk", fakeChunk);

        // Wire a minimal ChunkMap onto fakeScc for Entity.setPosRaw chunk-change notifications in 14d
        net.minecraft.server.level.ChunkMap spChunkMap = (net.minecraft.server.level.ChunkMap) UNSAFE.allocateInstance(net.minecraft.server.level.ChunkMap.class);
        setField(spChunkMap, net.minecraft.server.level.ChunkMap.class, "entityMap", new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "chunkMap", spChunkMap);

        // 14d. ServerLevel nearest-player SoA cache: warm-up, setPosRaw invalidation, reflective Entity.position detection,
        //      spectator transition, player removal clearing, external list mutation clearing, and non-finite player clearing
        Constructor<?> trackedListCtor = Class.forName("net.minecraft.server.level.ServerLevel$TrackedPlayerList")
                .getDeclaredConstructor(net.minecraft.server.level.ServerLevel.class);
        trackedListCtor.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<net.minecraft.server.level.ServerPlayer> trackedPlayers =
                (List<net.minecraft.server.level.ServerPlayer>) trackedListCtor.newInstance(fakeSl);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "players", trackedPlayers);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowPlayerGrid",
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>());
        it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap gridCellMap = new it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap();
        gridCellMap.defaultReturnValue(Long.MIN_VALUE);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowPlayerGridCell", gridCellMap);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowPlayerListIndex",
                new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap());
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowNonSpecCacheGen", Long.MIN_VALUE);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowNonSpecCoords", new double[0]);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowNonSpecPlayers", new net.minecraft.server.level.ServerPlayer[0]);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowNonSpecPosRefs", new net.minecraft.world.phys.Vec3[0]);

        Field posF = net.minecraft.world.entity.Entity.class.getDeclaredField("position");
        posF.setAccessible(true);
        Field blockPosF = net.minecraft.world.entity.Entity.class.getDeclaredField("blockPosition");
        blockPosF.setAccessible(true);
        Field chunkPosF = net.minecraft.world.entity.Entity.class.getDeclaredField("chunkPosition");
        chunkPosF.setAccessible(true);
        Field levelCbF = net.minecraft.world.entity.Entity.class.getDeclaredField("levelCallback");
        levelCbF.setAccessible(true);

        net.minecraft.server.level.ServerPlayer sp1 = makeMinimalServerPlayer(fakeSl, 101, 0.0D, 64.0D, 0.0D);
        net.minecraft.server.level.ServerPlayer sp2 = makeMinimalServerPlayer(fakeSl, 102, 50.0D, 64.0D, 0.0D);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowInternalPlayerListOp", true);
        trackedPlayers.add(sp1);
        trackedPlayers.add(sp2);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowInternalPlayerListOp", false);
        Method addGridM = net.minecraft.server.level.ServerLevel.class.getDeclaredMethod("addPlayerToSpatialGrid", net.minecraft.server.level.ServerPlayer.class);
        addGridM.setAccessible(true);
        Method remGridM = net.minecraft.server.level.ServerLevel.class.getDeclaredMethod("removePlayerFromSpatialGrid", net.minecraft.server.level.ServerPlayer.class);
        remGridM.setAccessible(true);
        addGridM.invoke(fakeSl, sp1);
        addGridM.invoke(fakeSl, sp2);

        Field nonSpecPlayersF = net.minecraft.server.level.ServerLevel.class.getDeclaredField("pillowNonSpecPlayers");
        nonSpecPlayersF.setAccessible(true);
        Field nonSpecPosRefsF = net.minecraft.server.level.ServerLevel.class.getDeclaredField("pillowNonSpecPosRefs");
        nonSpecPosRefsF.setAccessible(true);
        check(fakeSl.getNearestNonSpectatorPlayerFast(1.0D, 64.0D, 0.0D) == sp1, "SoA cache should return sp1 at x=0");
        Object[] warmedPlayers = (Object[]) nonSpecPlayersF.get(fakeSl);
        Object[] warmedPosRefs = (Object[]) nonSpecPosRefsF.get(fakeSl);
        check(warmedPlayers != null && warmedPlayers[0] == sp1 && warmedPlayers[1] == sp2
                        && warmedPosRefs != null && warmedPosRefs[0] == sp1.position() && warmedPosRefs[1] == sp2.position(),
                "warmed SoA cache must store actual ServerPlayer and Vec3 position references before clearing");
        // Tie-breaking at midpoint x=25 must return earlier list index sp1
        check(fakeSl.getNearestNonSpectatorPlayerFast(25.0D, 64.0D, 0.0D) == sp1, "SoA cache tie-breaking must pick earlier list index");
        // Move sp2 to x=2 via setPosRaw -> invalidates cache via pillowPlayerPosGen
        sp2.setPosRaw(2.0D, 64.0D, 0.0D);
        check(fakeSl.getNearestNonSpectatorPlayerFast(2.0D, 64.0D, 0.0D) == sp2, "setPosRaw must invalidate SoA cache");
        // Reflective Entity.position overwrite bypassing setPosRaw -> Vec3 identity guard must catch it immediately!
        posF.set(sp1, new net.minecraft.world.phys.Vec3(2.0D, 64.0D, 0.0D));
        posF.set(sp2, new net.minecraft.world.phys.Vec3(80.0D, 64.0D, 0.0D));
        check(fakeSl.getNearestNonSpectatorPlayerFast(2.0D, 64.0D, 0.0D) == sp1,
                "reflective Entity.position overwrite must be caught immediately by Vec3 identity guard");
        // Restore sync & warm cache again
        sp1.setPosRaw(0.0D, 64.0D, 0.0D);
        sp2.setPosRaw(50.0D, 64.0D, 0.0D);
        check(fakeSl.getNearestNonSpectatorPlayerFast(1.0D, 64.0D, 0.0D) == sp1, "cache re-warm failed");
        // Spectator transition must immediately exclude sp1
        Method setGmM = net.minecraft.server.level.ServerPlayerGameMode.class.getDeclaredMethod(
                "setGameModeForPlayer", net.minecraft.world.level.GameType.class, net.minecraft.world.level.GameType.class);
        setGmM.setAccessible(true);
        setGmM.invoke(sp1.gameMode, net.minecraft.world.level.GameType.SPECTATOR, net.minecraft.world.level.GameType.SURVIVAL);
        check(fakeSl.getNearestNonSpectatorPlayerFast(1.0D, 64.0D, 0.0D) == sp2, "spectator transition must exclude sp1");
        setGmM.invoke(sp1.gameMode, net.minecraft.world.level.GameType.SURVIVAL, net.minecraft.world.level.GameType.SPECTATOR);
        check(fakeSl.getNearestNonSpectatorPlayerFast(1.0D, 64.0D, 0.0D) == sp1, "return from spectator must restore sp1");
        // Removal clears cached ServerPlayer references
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowInternalPlayerListOp", true);
        trackedPlayers.remove(sp2);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowInternalPlayerListOp", false);
        remGridM.invoke(fakeSl, sp2);
        for (Object o : (Object[]) nonSpecPlayersF.get(fakeSl)) check(o == null, "removePlayerFromSpatialGrid must null pillowNonSpecPlayers");
        for (Object o : (Object[]) nonSpecPosRefsF.get(fakeSl)) check(o == null, "removePlayerFromSpatialGrid must null pillowNonSpecPosRefs");
        // Re-warm then test markNonFinitePlayer clears BOTH cache reference arrays
        check(fakeSl.getNearestNonSpectatorPlayerFast(1.0D, 64.0D, 0.0D) == sp1, "re-warm sp1 failed");
        fakeSl.markNonFinitePlayer();
        for (Object o : (Object[]) nonSpecPlayersF.get(fakeSl)) check(o == null, "markNonFinitePlayer must null pillowNonSpecPlayers");
        for (Object o : (Object[]) nonSpecPosRefsF.get(fakeSl)) check(o == null, "markNonFinitePlayer must null pillowNonSpecPosRefs");
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "pillowHasNonFinitePlayer", false);
        check(fakeSl.getNearestNonSpectatorPlayerFast(1.0D, 64.0D, 0.0D) == sp1, "re-warm before external mutation failed");
        // External mutation of players() list must clear BOTH cached reference arrays
        trackedPlayers.add(sp2);
        for (Object o : (Object[]) nonSpecPlayersF.get(fakeSl)) check(o == null, "external TrackedPlayerList mutation must null pillowNonSpecPlayers");
        for (Object o : (Object[]) nonSpecPosRefsF.get(fakeSl)) check(o == null, "external TrackedPlayerList mutation must null pillowNonSpecPosRefs");

        // 14e. ChunkMap O(1) bucket swap-remove, deferred reindexing, vertical-only SectionPos skip & Entity.pillowPosRef guard
        net.minecraft.world.entity.Entity e = (net.minecraft.world.entity.Entity) UNSAFE.allocateInstance(net.minecraft.world.entity.decoration.ArmorStand.class);
        posF.set(e, net.minecraft.world.phys.Vec3.ZERO);
        blockPosF.set(e, net.minecraft.core.BlockPos.ZERO);
        chunkPosF.set(e, ChunkPos.ZERO);
        levelCbF.set(e, net.minecraft.world.level.entity.EntityInLevelCallback.NULL);
        e.pillowPosRef = net.minecraft.world.phys.Vec3.ZERO;
        e.setPosRaw(12.5D, 64.0D, -33.25D);
        check(e.pillowPosRef == e.position() && e.pillowPosX == 12.5D && e.pillowPosZ == -33.25D,
                "setPosRaw must keep pillowPosRef/X/Z in sync");
        net.minecraft.world.phys.Vec3 spoofed = new net.minecraft.world.phys.Vec3(99.0D, 64.0D, 88.0D);
        posF.set(e, spoofed);
        check(e.pillowPosRef != e.position(), "reflective Entity.position overwrite must invalidate pillowPosRef identity guard");

        net.minecraft.server.level.ChunkMap fakeCm = (net.minecraft.server.level.ChunkMap) UNSAFE.allocateInstance(net.minecraft.server.level.ChunkMap.class);
        it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<?> buckets = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "trackedEntitiesByChunk", buckets);
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "largeRangeEntities", new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>());
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "lastBroadcastRangeScale", 100);
        Class<?> teCls = Class.forName("net.minecraft.server.level.ChunkMap$TrackedEntity");
        Object t0 = UNSAFE.allocateInstance(teCls);
        Object t1 = UNSAFE.allocateInstance(teCls);
        Object t2 = UNSAFE.allocateInstance(teCls);
        for (Object t : new Object[]{t0, t1, t2}) {
            net.minecraft.world.entity.Entity teEnt = (net.minecraft.world.entity.Entity) UNSAFE.allocateInstance(net.minecraft.world.entity.decoration.ArmorStand.class);
            chunkPosF.set(teEnt, new ChunkPos(2, 3));
            setField(teEnt, net.minecraft.world.entity.Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
            setField(teEnt, net.minecraft.world.entity.Entity.class, "pillowPushableFlags", net.minecraft.world.entity.Entity.PILLOW_STANDARD_PASSENGERS);
            setField(t, teCls, "entity", teEnt);
            setField(t, teCls, "range", 48);
            setField(t, teCls, "cachedRangeScale", 100);
            setField(t, teCls, "cachedScaledRange", 48);
            setField(t, teCls, "indexedBucketSlot", -1);
        }
        Method indexNowM = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod("indexTrackedEntityNow", teCls, long.class, boolean.class);
        indexNowM.setAccessible(true);
        Method unindexM = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod("unindexTrackedEntity", teCls);
        unindexM.setAccessible(true);
        Method reindexM = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod("reindexTrackedEntity", teCls, long.class, boolean.class);
        reindexM.setAccessible(true);
        Method flushDefM = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod("flushDeferredSpatialOps");
        flushDefM.setAccessible(true);
        Field slotF = teCls.getDeclaredField("indexedBucketSlot");
        slotF.setAccessible(true);
        Field bucketF = teCls.getDeclaredField("indexedBucket");
        bucketF.setAccessible(true);
        Field keyF = teCls.getDeclaredField("indexedChunkKey");
        keyF.setAccessible(true);

        long ck23 = packChunkPos(2, 3);
        indexNowM.invoke(fakeCm, t0, ck23, false);
        indexNowM.invoke(fakeCm, t1, ck23, false);
        indexNowM.invoke(fakeCm, t2, ck23, false);
        check(slotF.getInt(t0) == 0 && slotF.getInt(t1) == 1 && slotF.getInt(t2) == 2 && bucketF.get(t0) != null,
                "indexTrackedEntityNow must populate indexedBucket and sequential slots");
        // O(1) swap-remove t0: t2 should move into slot 0 and t0 should clear bucket/slot
        unindexM.invoke(fakeCm, t0);
        check(bucketF.get(t0) == null && slotF.getInt(t0) == -1 && slotF.getInt(t2) == 0 && slotF.getInt(t1) == 1,
                "unindexTrackedEntity O(1) swap-remove must update moved tracker's slot");
        // Deferred reindex while spatialScanDepth > 0
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "spatialScanDepth", 1);
        Field teEntF = teCls.getDeclaredField("entity");
        teEntF.setAccessible(true);
        chunkPosF.set(teEntF.get(t1), new ChunkPos(4, 5));
        reindexM.invoke(fakeCm, t1, packChunkPos(4, 5), false);
        check(keyF.getLong(t1) == ck23, "reindexTrackedEntity must defer mutation while spatialScanDepth > 0");
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "spatialScanDepth", 0);
        flushDefM.invoke(fakeCm);
        check(keyF.getLong(t1) == packChunkPos(4, 5) && slotF.getInt(t1) == 0 && buckets.size() == 2,
                "flushDeferredSpatialOps must apply deferred reindex and keep slots consistent");
        // Vertical-only movement in ChunkMap.tick() (oldSx==newSx && oldSz==newSz && oldSy!=newSy):
        // must skip reindexTrackedEntity (leaving trackedEntitiesByChunk untouched) while still updating lastSectionPos!
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "entityMap",
                new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<Object> cmEntityMap =
                (it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<Object>) getField(fakeCm, net.minecraft.server.level.ChunkMap.class, "entityMap");
        net.minecraft.world.entity.Entity vertEnt = (net.minecraft.world.entity.Entity) teEntF.get(t1);
        setField(vertEnt, net.minecraft.world.entity.Entity.class, "id", 555);
        setField(vertEnt, net.minecraft.world.entity.Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
        setField(vertEnt, net.minecraft.world.entity.Entity.class, "entityData",
                UNSAFE.allocateInstance(net.minecraft.network.syncher.SynchedEntityData.class));
        setField(vertEnt, net.minecraft.world.entity.Entity.class, "blockPosition", new net.minecraft.core.BlockPos(68, 32, 84)); // chunk (4,5), secY=2
        setField(vertEnt, net.minecraft.world.entity.Entity.class, "position", new net.minecraft.world.phys.Vec3(68.0D, 32.0D, 84.0D));
        vertEnt.pillowPosRef = vertEnt.position();
        vertEnt.pillowPosX = 68.0D;
        vertEnt.pillowPosZ = 84.0D;
        setField(t1, teCls, "range", 64);
        setField(t1, teCls, "cachedScaledRange", 64);
        setField(t1, teCls, "lastSectionPos", net.minecraft.core.SectionPos.of(4, 1, 5)); // prev secY=1 (same chunk 4,5!)
        setField(t1, teCls, "lastSectionPosRef", getField(t1, teCls, "lastSectionPos"));
        setField(t1, teCls, "lastSx", 4);
        setField(t1, teCls, "lastSy", 1);
        setField(t1, teCls, "lastSz", 5);
        setField(t1, teCls, "lastChunkKey", packChunkPos(4, 5));
        setField(t1, teCls, "seenBy", new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>());
        net.minecraft.server.level.ServerEntity dummySe =
                (net.minecraft.server.level.ServerEntity) UNSAFE.allocateInstance(net.minecraft.server.level.ServerEntity.class);
        setField(dummySe, net.minecraft.server.level.ServerEntity.class, "entity", vertEnt);
        configureDummyServerEntityCompat(dummySe);
        setField(dummySe, net.minecraft.server.level.ServerEntity.class, "positionCodec", new net.minecraft.network.protocol.game.VecDeltaCodec());
        setField(dummySe, net.minecraft.server.level.ServerEntity.class, "tickCount", 1);
        setField(dummySe, net.minecraft.server.level.ServerEntity.class, "lastPassengers", java.util.Collections.emptyList());
        setField(dummySe, net.minecraft.server.level.ServerEntity.class, "trackedPlayers", getField(t1, teCls, "seenBy"));
        setField(t1, teCls, "serverEntity", dummySe);
        setField(t1, teCls, "this$0", fakeCm);
        cmEntityMap.put(555, t1);
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "level", fakeSl);
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "playerMap", new net.minecraft.server.level.PlayerMap());
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "trackedPlayersByChunk", new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>());
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "serverViewDistance", 10);
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "movedPlayerScratch", new it.unimi.dsi.fastutil.objects.ObjectArrayList<>());
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "playerTrackedEntities", new java.util.IdentityHashMap<>());
        // Set spatialScanDepth=1 and reset deferredSpatialOps=null to prove ChunkMap.tick() vertical-only move does NOT call reindexTrackedEntity (which would defer!)
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "deferredSpatialOps", null);
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "spatialScanDepth", 1);
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "players", new ArrayList<>());
        net.minecraft.server.MinecraftServer mockMcServer =
                (net.minecraft.server.MinecraftServer) UNSAFE.allocateInstance(stubMcServerClass());
        setField(fakeSl, net.minecraft.server.level.ServerLevel.class, "server", mockMcServer);
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "lastBroadcastRangeScale", mockMcServer.getScaledTrackingDistance(100));
        setField(t1, teCls, "cachedRangeScale", mockMcServer.getScaledTrackingDistance(100));
        Object prevBucket = bucketF.get(t1);
        Method cmTickM = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod("tick");
        cmTickM.setAccessible(true);
        cmTickM.invoke(fakeCm);
        check(bucketF.get(t1) == prevBucket && slotF.getInt(t1) == 0
                        && getField(fakeCm, net.minecraft.server.level.ChunkMap.class, "deferredSpatialOps") == null
                        && ((net.minecraft.core.SectionPos) getField(t1, teCls, "lastSectionPos")).y() == 2,
                "ChunkMap.tick() vertical-only movement must skip reindexTrackedEntity and update lastSectionPos");
        setField(fakeCm, net.minecraft.server.level.ChunkMap.class, "spatialScanDepth", 0);

        // Exercise ChunkMap.updateCurrentlyTrackedForMovedPlayer reflective Entity.position fallback:
        // Entity has inline pillowPosX/Z=(68,84) (in range of player at 68,84), then reflection overwrites Entity.position to (500,32,500) (out of range).
        // updateCurrentlyTrackedForMovedPlayer MUST read the spoofed Vec3 via fallback and remove the player from seenBy!
        Class<?> trackedListCls = Class.forName("net.minecraft.server.level.ChunkMap$TrackedList");
        Constructor<?> tlCtor = trackedListCls.getDeclaredConstructor();
        tlCtor.setAccessible(true);
        Object curTracked = tlCtor.newInstance();
        Method tlAdd = trackedListCls.getDeclaredMethod("add", teCls);
        tlAdd.setAccessible(true);
        tlAdd.invoke(curTracked, t1);
        net.minecraft.server.level.ServerPlayer viewer = makeMinimalServerPlayer(fakeSl, 201, 68.0D, 32.0D, 84.0D);
        net.minecraft.server.network.ServerGamePacketListenerImpl viewerConn =
                (net.minecraft.server.network.ServerGamePacketListenerImpl) UNSAFE.allocateInstance(net.minecraft.server.network.ServerGamePacketListenerImpl.class);
        net.minecraft.server.network.PlayerChunkSender viewerSender = new net.minecraft.server.network.PlayerChunkSender(false);
        setField(viewerConn, net.minecraft.server.network.ServerGamePacketListenerImpl.class, "chunkSender", viewerSender);
        setField(viewer, net.minecraft.server.level.ServerPlayer.class, "connection", viewerConn);
        setField(viewer, net.minecraft.server.level.ServerPlayer.class, "chunkTrackingView",
                net.minecraft.server.level.ChunkTrackingView.of(new ChunkPos(4, 5), 10));
        org.bukkit.craftbukkit.entity.CraftPlayer viewerBukkit =
                (org.bukkit.craftbukkit.entity.CraftPlayer) UNSAFE.allocateInstance(org.bukkit.craftbukkit.entity.CraftPlayer.class);
        setField(viewerBukkit, org.bukkit.craftbukkit.entity.CraftPlayer.class, "invertedVisibilityEntities", new java.util.HashMap<>());
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<Object> seenBySet =
                (it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<Object>) getField(t1, teCls, "seenBy");
        seenBySet.add(viewerConn);
        // Spoof Entity.position out of range while leaving pillowPosX/Z in range
        posF.set(vertEnt, new net.minecraft.world.phys.Vec3(500.0D, 32.0D, 500.0D));
        setField(vertEnt, net.minecraft.world.entity.Entity.class, "pillowPushableFlags",
                (byte) (net.minecraft.world.entity.Entity.PILLOW_STANDARD_POSITION | net.minecraft.world.entity.Entity.PILLOW_STANDARD_PASSENGERS));
        Method updateCurM = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod(
                "updateCurrentlyTrackedForMovedPlayer",
                net.minecraft.server.level.ServerPlayer.class, double.class, double.class, int.class,
                trackedListCls, int.class, net.minecraft.server.network.PlayerChunkSender.class,
                org.bukkit.craftbukkit.entity.CraftPlayer.class);
        updateCurM.setAccessible(true);
        // removePlayerFast will remove viewerConn from seenBy and then invoke serverEntity.removePairing (which may touch null connection on send),
        // so we assert viewerConn was removed from seenBy proving the spoofed Vec3 out-of-range branch executed!
        try {
            updateCurM.invoke(fakeCm, viewer, 68.0D, 84.0D, 160, curTracked, 1, viewerSender, viewerBukkit);
        } catch (java.lang.reflect.InvocationTargetException ignored) {
        }
        check(!seenBySet.contains(viewerConn),
                "ChunkMap.updateCurrentlyTrackedForMovedPlayer must fall back to live Entity.position() on reflective overwrite");

        // 14f. CraftBlock getWorld(), getRelative() fast-path equivalence & custom CraftBlock subclass virtual dispatch
        org.bukkit.craftbukkit.block.CraftBlock cb = org.bukkit.craftbukkit.block.CraftBlock.at(fakeSl, new net.minecraft.core.BlockPos(10, 20, 30));
        check(cb.getWorld() == fakeCw, "CraftBlock.getWorld() fast path must return exact CraftWorld");
        org.bukkit.block.Block rel = cb.getRelative(1, 2, -3);
        check(rel.getX() == 11 && rel.getY() == 22 && rel.getZ() == 27 && rel.getWorld() == fakeCw,
                "CraftBlock.getRelative() fast path must match CraftWorld.getBlockAt");
        AtomicInteger subGetXCalls = new AtomicInteger();
        org.bukkit.craftbukkit.block.CraftBlock subCb = new org.bukkit.craftbukkit.block.CraftBlock(fakeSl, new net.minecraft.core.BlockPos(10, 20, 30)) {
            @Override public int getX() { subGetXCalls.incrementAndGet(); return 99; }
        };
        org.bukkit.block.Block subRel = subCb.getRelative(1, 0, 0);
        check(subGetXCalls.get() == 1 && subRel.getX() == 100,
                "custom CraftBlock subclass must retain virtual dispatch in getRelative()");

        // 14g. CollectingNeighborUpdater ticketed shapeUpdate early exit vs expired ticket / overriding block / non-exact ServerLevel
        // Use a counting ArrayDeque for stack so we prove STONE actually bypassed addAndRun() (0 pushes) while fallback paths pushed (1 push)!
        net.minecraft.world.level.redstone.CollectingNeighborUpdater liveUpdater =
                new net.minecraft.world.level.redstone.CollectingNeighborUpdater(fakeSl, 16);
        AtomicInteger shapePushCount = new AtomicInteger();
        setField(liveUpdater, net.minecraft.world.level.redstone.CollectingNeighborUpdater.class, "stack",
                new java.util.ArrayDeque<Object>() {
                    @Override public void push(Object item) {
                        shapePushCount.incrementAndGet();
                        super.push(item);
                    }
                });
        fakeSecs[1].setBlockState(3, 3, 3, stone, false);
        // Ticketed loaded STONE -> fast zero-alloc exit (NEVER pushes onto stack / NEVER invokes addAndRun!)
        liveUpdater.shapeUpdate(net.minecraft.core.Direction.UP, stone, new net.minecraft.core.BlockPos(3, 19, 3), new net.minecraft.core.BlockPos(3, 18, 3), 3, 512);
        check(shapePushCount.get() == 0, "ticketed loaded STONE shapeUpdate must bypass addAndRun (pushes=" + shapePushCount.get() + ")");
        // Expired ticket epoch -> must NOT fast-exit; falls through to addAndRun (pushes == 1) -> executeShapeUpdate -> getChunk -> NPE on null chunkMap
        setField(fakeScc, net.minecraft.server.level.ServerChunkCache.class, "chunkMap", null);
        fakeChunk.pillowUnknownTicketEpoch = 6;
        boolean expiredFellThrough = false;
        try {
            liveUpdater.shapeUpdate(net.minecraft.core.Direction.UP, stone, new net.minecraft.core.BlockPos(3, 19, 3), new net.minecraft.core.BlockPos(3, 18, 3), 3, 512);
        } catch (NullPointerException expected) {
            expiredFellThrough = true;
        }
        check(expiredFellThrough && shapePushCount.get() == 1,
                "expired UNKNOWN ticket epoch must fall through to addAndRun in shapeUpdate: pushes=" + shapePushCount.get());
        fakeChunk.pillowUnknownTicketEpoch = 7;
        // Overriding block (REDSTONE_WIRE) in ticketed chunk -> must fall through to addAndRun (pushes == 2)
        boolean wireFellThrough = false;
        try {
            liveUpdater.shapeUpdate(net.minecraft.core.Direction.UP, stone, new net.minecraft.core.BlockPos(5, 21, 5), new net.minecraft.core.BlockPos(5, 20, 5), 3, 512);
        } catch (RuntimeException expected) {
            wireFellThrough = true;
        }
        check(wireFellThrough && shapePushCount.get() == 2,
                "REDSTONE_WIRE shapeUpdate must fall through to addAndRun: pushes=" + shapePushCount.get());
        // Non-exact ServerLevel falls through to addAndRun (pushes == 1)
        net.minecraft.world.level.redstone.CollectingNeighborUpdater stubUpdater =
                new net.minecraft.world.level.redstone.CollectingNeighborUpdater(stubLvl, 16);
        AtomicInteger stubPushCount = new AtomicInteger();
        setField(stubUpdater, net.minecraft.world.level.redstone.CollectingNeighborUpdater.class, "stack",
                new java.util.ArrayDeque<Object>() {
                    @Override public void push(Object item) {
                        stubPushCount.incrementAndGet();
                        super.push(item);
                    }
                });
        boolean shapeReachedFallback = false;
        try {
            stubUpdater.shapeUpdate(net.minecraft.core.Direction.UP, stone, net.minecraft.core.BlockPos.ZERO, net.minecraft.core.BlockPos.ZERO, 3, 512);
        } catch (UnsupportedOperationException expected) {
            shapeReachedFallback = "reached-fallback".equals(expected.getMessage());
        }
        check(shapeReachedFallback && stubPushCount.get() == 1,
                "CollectingNeighborUpdater.shapeUpdate must fall through to addAndRun on non-exact ServerLevel: pushes=" + stubPushCount.get());

        // 14h. SimplePluginManager stock parity: throwing isCancelled() order, isPrimaryThread call-order,
        //      DirectEventExecutor error wrapping, AuthorNagException, and reentrant executor/useTimings change inside isCancelled()
        java.util.logging.Logger testLogger = java.util.logging.Logger.getAnonymousLogger();
        testLogger.setUseParentHandlers(false);
        List<java.util.logging.LogRecord> records = new ArrayList<>();
        testLogger.addHandler(new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        AtomicBoolean primaryFlag = new AtomicBoolean(true);
        AtomicInteger isPrimaryCalls = new AtomicInteger();
        org.bukkit.Server mockServer = (org.bukkit.Server) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (proxy, m, a) -> switch (m.getName()) {
                    case "isPrimaryThread" -> { isPrimaryCalls.incrementAndGet(); yield primaryFlag.get(); }
                    case "getLogger" -> testLogger;
                    default -> null;
                });
        org.bukkit.plugin.SimplePluginManager spm = new org.bukkit.plugin.SimplePluginManager(mockServer, new org.bukkit.command.SimpleCommandMap(mockServer));
        org.bukkit.plugin.PluginDescriptionFile pdf = new org.bukkit.plugin.PluginDescriptionFile("WaveVTest", "1.0", "dev.test.Main");
        AtomicBoolean naggable = new AtomicBoolean(true);
        org.bukkit.plugin.Plugin mockPlugin = (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (proxy, m, a) -> switch (m.getName()) {
                    case "isEnabled" -> true;
                    case "isNaggable" -> naggable.get();
                    case "setNaggable" -> { naggable.set((Boolean) a[0]); yield null; }
                    case "getDescription" -> pdf;
                    case "equals" -> proxy == a[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> null;
                });
        final org.bukkit.event.HandlerList waveVHandlers = new org.bukkit.event.HandlerList();
        AtomicInteger listenerRan = new AtomicInteger();
        class WaveVTestEvent extends Event implements org.bukkit.event.Cancellable {
            private final Runnable onIsCancelled;
            private boolean cancelled;
            WaveVTestEvent(boolean async, Runnable onIsCancelled) { super(async); this.onIsCancelled = onIsCancelled; }
            @Override public org.bukkit.event.HandlerList getHandlers() { return waveVHandlers; }
            @Override public boolean isCancelled() {
                if (onIsCancelled != null) onIsCancelled.run();
                return cancelled;
            }
            @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        }
        waveVHandlers.register(new RegisteredListener(new Listener() {}, (l, ev) -> listenerRan.incrementAndGet(), EventPriority.NORMAL, mockPlugin, true));
        waveVHandlers.register(new RegisteredListener(new Listener() {}, (l, ev) -> listenerRan.incrementAndGet(), EventPriority.HIGH, mockPlugin, false));
        // Stock Spigot order: isCancelled() runs BEFORE isIgnoringCancelled() -> both throw (0 executions, 2 logged errors)
        spm.callEvent(new WaveVTestEvent(false, () -> { throw new RuntimeException("cancel-boom"); }));
        check(listenerRan.get() == 0 && records.size() == 2,
                "stock Spigot evaluates isCancelled() before ignoreCancelled -> expected 0 ran & 2 logs, got ran=" + listenerRan.get() + " logs=" + records.size());
        // Sync event off primary thread must throw IllegalStateException
        primaryFlag.set(false);
        boolean syncOffThreadThrew = false;
        try {
            spm.callEvent(new WaveVTestEvent(false, null));
        } catch (IllegalStateException expected) {
            syncOffThreadThrew = true;
        }
        check(syncOffThreadThrew, "sync event off primary thread must throw IllegalStateException");
        // Async event off primary thread succeeds
        listenerRan.set(0);
        spm.callEvent(new WaveVTestEvent(true, null));
        check(listenerRan.get() == 2, "async event off primary thread must invoke both listeners");
        // Async event while holding lock on SimplePluginManager must throw BEFORE calling server.isPrimaryThread()
        isPrimaryCalls.set(0);
        boolean asyncLockedThrew = false;
        synchronized (spm) {
            try {
                spm.callEvent(new WaveVTestEvent(true, null));
            } catch (IllegalStateException expected) {
                asyncLockedThrew = true;
            }
        }
        check(asyncLockedThrew && isPrimaryCalls.get() == 0,
                "async event inside synchronized(spm) must throw before server.isPrimaryThread(): calls=" + isPrimaryCalls.get());
        // Null event must NPE on event.isAsynchronous() BEFORE calling server.isPrimaryThread()
        isPrimaryCalls.set(0);
        boolean nullNpe = false;
        try {
            spm.callEvent(null);
        } catch (NullPointerException expected) {
            nullNpe = true;
        }
        check(nullNpe && isPrimaryCalls.get() == 0,
                "callEvent(null) must NPE before server.isPrimaryThread(): calls=" + isPrimaryCalls.get());

        // AuthorNagException handling
        primaryFlag.set(true);
        waveVHandlers.unregister(mockPlugin);
        records.clear();
        waveVHandlers.register(new RegisteredListener(new Listener() {}, (l, ev) -> {
            throw new org.bukkit.plugin.AuthorNagException("test-nag");
        }, EventPriority.NORMAL, mockPlugin, false));
        spm.callEvent(new WaveVTestEvent(false, null));
        check(!naggable.get() && records.size() == 1 && records.get(0).getMessage().contains("Nag author(s)"),
                "AuthorNagException must disable naggable and log nag");

        // DirectEventExecutor error wrapping + reentrant executor replacement inside isCancelled()
        waveVHandlers.unregister(mockPlugin);
        records.clear();
        Class<?> directCls = Class.forName("org.bukkit.plugin.java.JavaPluginLoader$DirectEventExecutor");
        Constructor<?> directCtor = directCls.getDeclaredConstructor(
                Class.class, Class.class, Listener.class, org.spigotmc.CustomTimingsHandler.class,
                java.util.function.BiConsumer.class, org.bukkit.Server.class);
        directCtor.setAccessible(true);
        Listener directLst = new Listener() {};
        org.bukkit.Server directMockServer = (org.bukkit.Server) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (proxy, m, a) -> switch (m.getName()) {
                    case "getPluginManager" -> spm;
                    case "isPrimaryThread" -> true;
                    case "getLogger" -> testLogger;
                    default -> null;
                });
        AtomicInteger oldDirectCalls = new AtomicInteger();
        AtomicInteger swappedExecCalls = new AtomicInteger();
        AtomicInteger timingStartCalls = new AtomicInteger();
        AtomicInteger timingStopCalls = new AtomicInteger();
        org.spigotmc.CustomTimingsHandler directTimings = new org.spigotmc.CustomTimingsHandler("wavev-direct") {
            @Override public void startTiming() { timingStartCalls.incrementAndGet(); }
            @Override public void stopTiming() { timingStopCalls.incrementAndGet(); }
        };
        EventExecutor throwingDirectExec = (EventExecutor) directCtor.newInstance(
                WaveVTestEvent.class, directLst.getClass(), directLst,
                directTimings,
                (java.util.function.BiConsumer<Object, Object>) (l, ev) -> {
                    oldDirectCalls.incrementAndGet();
                    throw new IllegalArgumentException("direct-boom");
                }, directMockServer);
        RegisteredListener directReg = new RegisteredListener(directLst, throwingDirectExec, EventPriority.NORMAL, mockPlugin, false);
        waveVHandlers.register(directReg);
        spm.callEvent(new WaveVTestEvent(false, null));
        check(oldDirectCalls.get() == 1 && timingStartCalls.get() == 0 && timingStopCalls.get() == 0
                        && records.size() == 1
                        && records.get(0).getThrown() instanceof org.bukkit.event.EventException
                        && records.get(0).getThrown().getCause() instanceof IllegalArgumentException,
                "direct invoker exception must bypass timings when disabled and be wrapped in EventException once");

        // Reentrant Case A: ONLY toggle useTimings(true) inside isCancelled() (executor unchanged!) ->
        // must re-check useTimings after isCancelled() and route through DirectEventExecutor.execute() timings!
        oldDirectCalls.set(0);
        records.clear();
        spm.callEvent(new WaveVTestEvent(false, () -> spm.useTimings(true)));
        spm.useTimings(false);
        check(oldDirectCalls.get() == 1 && timingStartCalls.get() == 1 && timingStopCalls.get() == 1,
                "reentrant useTimings(true) inside isCancelled() must route through DirectEventExecutor timings: start="
                        + timingStartCalls.get() + " stop=" + timingStopCalls.get());

        // Reentrant Case B: ONLY replace registration.executor inside isCancelled() (useTimings stays false!) ->
        // must re-check pillowExecutorMatchesDirect() after isCancelled() and run the NEW executor, NOT oldDirectCalls!
        Field execField = RegisteredListener.class.getDeclaredField("executor");
        execField.setAccessible(true);
        oldDirectCalls.set(0);
        records.clear();
        spm.callEvent(new WaveVTestEvent(false, () -> {
            try {
                execField.set(directReg, (EventExecutor) (l, ev) -> swappedExecCalls.incrementAndGet());
            } catch (IllegalAccessException ex) {
                throw new RuntimeException(ex);
            }
        }));
        check(oldDirectCalls.get() == 0 && swappedExecCalls.get() == 1 && records.isEmpty(),
                "reentrant executor swap inside isCancelled() must dispatch to replacement executor: old="
                        + oldDirectCalls.get() + " swapped=" + swappedExecCalls.get());
    }

    // 15. Dev tooling & config uplift: pillow.yml v2 metadata/setAndSave/validationWarnings,
    //     MSPT tick-ring percentile math, JVM arg secret redaction, and permission-aware tab completion.
    private static void testDevToolingAndConfigUplift() throws Exception {
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory("pillow-tooling-test");
        java.io.File cfgFile = tmpDir.resolve("pillow.yml").toFile();
        try {
            // 15a. Metadata registry & out-of-range YAML validation warnings
            java.util.List<org.spigotmc.PillowConfig.SettingInfo> all = org.spigotmc.PillowConfig.allSettings();
            check(all.size() >= 16, "PillowConfig.allSettings must expose all 16 settings: " + all.size());
            check(org.spigotmc.PillowConfig.findSetting("slow-tick-warning-ms") != null
                            && org.spigotmc.PillowConfig.findSetting("settings.diagnostics.slow-tick-warning-ms") != null,
                    "PillowConfig.findSetting must match both short and full keys");
            java.nio.file.Files.writeString(cfgFile.toPath(),
                    "settings:\n  diagnostics:\n    slow-tick-warning-ms: 999999\n  memory:\n    idle-scratch-sweep-ticks: 5\n");
            org.spigotmc.PillowConfig.init(cfgFile);
            check(org.spigotmc.PillowConfig.slowTickWarningMs() == 60000,
                    "out-of-range slow-tick-warning-ms must clamp to 60000");
            check(org.spigotmc.PillowConfig.idleScratchSweepTicks() == 20,
                    "out-of-range idle-scratch-sweep-ticks must clamp to 20");
            check(org.spigotmc.PillowConfig.validationWarnings().size() == 2,
                    "validationWarnings must report both clamped keys: " + org.spigotmc.PillowConfig.validationWarnings());

            // 15b. Live setAndSave validation, persistence, security boundary, failure rollback, and -D override detection
            var badBool = org.spigotmc.PillowConfig.setAndSave("fast-deflate", "notabool");
            check(!badBool.success(), "setAndSave must reject non-boolean");
            var badRange = org.spigotmc.PillowConfig.setAndSave("slow-tick-warning-ms", "70000");
            check(!badRange.success(), "setAndSave must reject out-of-range int");
            var blockedLib = org.spigotmc.PillowConfig.setAndSave("libdeflate-path", "/tmp/evil.so");
            check(!blockedLib.success() && org.spigotmc.PillowConfig.libdeflatePath() == null,
                    "setAndSave must refuse libdeflate-path changes for native-code trust boundary");
            var okHot = org.spigotmc.PillowConfig.setAndSave("slow-tick-warning-ms", "250");
            check(okHot.success() && !okHot.restartRequired() && org.spigotmc.PillowConfig.slowTickWarningMs() == 250,
                    "setAndSave hot-reloadable int must apply immediately");
            var okRestart = org.spigotmc.PillowConfig.setAndSave("serial-features", "true");
            check(okRestart.success() && okRestart.restartRequired(),
                    "setAndSave on serial-features must report restartRequired=true");
            // Failed persistence (target path is a directory) must return failure and MUST NOT publish new value
            java.io.File dirAsFile = tmpDir.resolve("not-a-file-dir").toFile();
            check(dirAsFile.mkdir(), "failed to create temp dir for persistence failure test");
            Field cfgFileF = org.spigotmc.PillowConfig.class.getDeclaredField("configFile");
            cfgFileF.setAccessible(true);
            cfgFileF.set(null, dirAsFile);
            try {
                var failSave = org.spigotmc.PillowConfig.setAndSave("slow-tick-warning-ms", "999");
                check(!failSave.success() && org.spigotmc.PillowConfig.slowTickWarningMs() == 250,
                        "failed save must return success=false and keep prior in-memory value: " + failSave);
            } finally {
                cfgFileF.set(null, cfgFile);
                java.nio.file.Files.deleteIfExists(dirAsFile.toPath());
            }
            // Non-atomic fallback replacement failure must preserve existing YAML byte-for-byte and clean up backup
            String originalYaml = java.nio.file.Files.readString(cfgFile.toPath(), java.nio.charset.StandardCharsets.UTF_8);
            Method replaceSafelyM = org.spigotmc.PillowConfig.class.getDeclaredMethod(
                    "replaceFileSafely", java.nio.file.Path.class, java.nio.file.Path.class, boolean.class);
            replaceSafelyM.setAccessible(true);
            boolean nonAtomicThrew = false;
            try {
                replaceSafelyM.invoke(null, tmpDir.resolve("nonexistent-source.tmp"), cfgFile.toPath(), true);
            } catch (java.lang.reflect.InvocationTargetException expected) {
                nonAtomicThrew = expected.getCause() instanceof java.io.IOException;
            }
            check(nonAtomicThrew, "non-atomic fallback with missing source must throw IOException");
            String afterFailYaml = java.nio.file.Files.readString(cfgFile.toPath(), java.nio.charset.StandardCharsets.UTF_8);
            check(originalYaml.equals(afterFailYaml), "failed non-atomic replacement must preserve existing YAML on disk");
            try (var dirStream = java.nio.file.Files.list(tmpDir)) {
                boolean leftoverBak = dirStream.anyMatch(p -> p.getFileName().toString().endsWith(".bak"));
                check(!leftoverBak, "successful backup restore must not leave stray .bak files behind");
            }
            // Non-atomic fallback success must replace target with distinct content and clean up backup
            String distinctYaml = originalYaml + "\n# replaced-non-atomic\n";
            java.nio.file.Path goodTmp = tmpDir.resolve("replace-ok.tmp");
            java.nio.file.Files.writeString(goodTmp, distinctYaml, java.nio.charset.StandardCharsets.UTF_8);
            replaceSafelyM.invoke(null, goodTmp, cfgFile.toPath(), true);
            check(distinctYaml.equals(java.nio.file.Files.readString(cfgFile.toPath(), java.nio.charset.StandardCharsets.UTF_8)),
                    "non-atomic fallback success must replace target with new distinct content");
            try (var dirStream = java.nio.file.Files.list(tmpDir)) {
                boolean leftoverBak = dirStream.anyMatch(p -> p.getFileName().toString().endsWith(".bak"));
                check(!leftoverBak, "successful non-atomic replacement must not leave stray .bak files behind");
            }
            java.nio.file.Files.writeString(cfgFile.toPath(), originalYaml, java.nio.charset.StandardCharsets.UTF_8);
            System.setProperty("pillowmc.slowTickWarningMs", "500");
            try {
                check(org.spigotmc.PillowConfig.isOverriddenBySystemProperty("slow-tick-warning-ms")
                                && org.spigotmc.PillowConfig.slowTickWarningMs() == 500,
                        "-Dpillowmc.slowTickWarningMs must override pillow.yml");
                var ovRes = org.spigotmc.PillowConfig.setAndSave("slow-tick-warning-ms", "100");
                check(ovRes.success() && ovRes.overriddenBySystemProperty() && org.spigotmc.PillowConfig.slowTickWarningMs() == 500,
                        "setAndSave must report overriddenBySystemProperty when -D is set");
            } finally {
                System.clearProperty("pillowmc.slowTickWarningMs");
            }
            // Restore clean defaults
            org.spigotmc.PillowConfig.setAndSave("slow-tick-warning-ms", "0");
            org.spigotmc.PillowConfig.setAndSave("serial-features", "false");
            org.spigotmc.PillowConfig.setAndSave("idle-scratch-sweep-ticks", "20");
            check(org.spigotmc.PillowConfig.validationWarnings().isEmpty(), "valid config must clear validationWarnings");

            // 15c. TickStats percentile math across empty, partial, in-progress tick exclusion, and full 100-entry rings
            var emptyStats = org.spigotmc.PillowCommand.computeTickStats(new long[100], 0);
            check(emptyStats.samples() == 0 && emptyStats.meanMs() == 0.0, "empty tick ring must yield 0 samples");
            long[] partialRing = new long[100];
            partialRing[1] = 10_000_000L;
            partialRing[2] = 20_000_000L;
            partialRing[3] = 30_000_000L;
            partialRing[4] = 40_000_000L;
            partialRing[5] = 0L; // valid 0ns tick at tick 5; tick 6 is in-progress and not yet completed
            partialRing[6] = 999_000_000L;
            var partialStats = org.spigotmc.PillowCommand.computeTickStats(partialRing, 5);
            check(partialStats.samples() == 5 && Math.abs(partialStats.meanMs() - 20.0) < 1e-6
                            && Math.abs(partialStats.p50Ms() - 20.0) < 1e-6 && Math.abs(partialStats.maxMs() - 40.0) < 1e-6,
                    "partial tick ring must exclude unfinished tick 6: " + partialStats);
            long[] fullRing = new long[100];
            for (int i = 0; i < 100; i++) fullRing[i] = (i + 1) * 1_000_000L;
            var fullStats = org.spigotmc.PillowCommand.computeTickStats(fullRing, 250);
            check(fullStats.samples() == 100 && Math.abs(fullStats.p50Ms() - 50.0) < 1e-6
                            && Math.abs(fullStats.p95Ms() - 95.0) < 1e-6 && Math.abs(fullStats.p99Ms() - 99.0) < 1e-6
                            && Math.abs(fullStats.maxMs() - 100.0) < 1e-6,
                    "full tick ring percentile mismatch: " + fullStats);

            // 15d. JVM arg secret redaction (keys + URL credentials) & diagnostics report + dump failure recovery
            check("-Ddb.password=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.password=hunter2")),
                    "password arg must be redacted");
            check("-Dapi-key=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Dapi-key=sk_live_123")),
                    "api-key arg must be redacted");
            check("-Dapi.key=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Dapi.key=sk_live_456")),
                    "api.key arg must be redacted");
            check("-Dapi_key=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Dapi_key=sk_live_789")),
                    "api_key arg must be redacted");
            check("-Dauth.token=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Dauth.token=xyz")),
                    "token arg must be redacted");
            check("-Ddb.url=jdbc:postgresql://<redacted>@db.internal:5432/mc".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.url=jdbc:postgresql://admin:s3cr3t@db.internal:5432/mc")),
                    "embedded URL credentials must be redacted");
            check("-Ddb.url=jdbc:postgresql://host/db?password=<redacted>&sslmode=require".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.url=jdbc:postgresql://host/db?password=example&sslmode=require")),
                    "URL query password parameter must be redacted");
            check("-Ddb.url=jdbc:sqlserver://host:1433;user=sa;password=<redacted>;encrypt=true".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.url=jdbc:sqlserver://host:1433;user=sa;password=MyP@ss!;encrypt=true")),
                    "JDBC semicolon password parameter must be redacted");
            check("-Ddb.url=jdbc:sqlserver://host:1433;user=sa;password=<redacted>;encrypt=true".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.url=jdbc:sqlserver://host:1433;user=sa;password=abc#secret,123;encrypt=true")),
                    "JDBC semicolon password containing # and comma must be fully redacted");
            check("-Ddb.url=jdbc:postgresql://host/db?password=<redacted>&sslmode=require".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.url=jdbc:postgresql://host/db?password=part1,part2&sslmode=require")),
                    "URL query password containing comma must be fully redacted");
            check("-Dsvc.url=https://<redacted>@api.example.com/v1?api-key=<redacted>&key=<redacted>#token=<redacted>".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Dsvc.url=https://user:pass@api.example.com/v1?api-key=sk_123&key=raw456#token=frag789")),
                    "combined URL creds + query/fragment secret params must be redacted");
            check("-Ddb.url=jdbc:postgresql://host/db?sslmode=require&keyboard=us".equals(
                    org.spigotmc.PillowCommand.sanitizeJvmArg("-Ddb.url=jdbc:postgresql://host/db?sslmode=require&keyboard=us")),
                    "safe URL query parameters must stay intact");
            check("-Xmx4G".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Xmx4G")),
                    "non-secret JVM arg must stay intact");
            check("-Dpillowmc.fastDeflate=true".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Dpillowmc.fastDeflate=true")),
                    "safe pillowmc flag must stay intact");
            String report = org.spigotmc.PillowCommand.buildDiagnosticsReport();
            check(report.contains("=== PillowMC Diagnostics Dump ===") && report.contains("settings.diagnostics.slow-tick-warning-ms"),
                    "diagnostics report must include header and pillow.yml settings");

            // Dump failure recovery: if pillow-dumps is a regular file so createDirectories fails, DUMPING must reset to false
            java.nio.file.Path blocker = tmpDir.resolve("pillow-dumps");
            java.nio.file.Files.writeString(blocker, "blocker");
            org.spigotmc.PillowCommand cmd = new org.spigotmc.PillowCommand("pillow");
            org.bukkit.command.CommandSender dumpSender = (org.bukkit.command.CommandSender) java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.command.CommandSender.class.getClassLoader(),
                    new Class<?>[]{org.bukkit.command.CommandSender.class},
                    (proxy, m, a) -> switch (m.getName()) {
                        case "hasPermission" -> "pillowmc.dump".equals(a[0]);
                        default -> null;
                    });
            try {
                cmd.execute(dumpSender, "pillow", new String[]{"dump"});
                Field dumpingF = org.spigotmc.PillowCommand.class.getDeclaredField("DUMPING");
                dumpingF.setAccessible(true);
                java.util.concurrent.atomic.AtomicBoolean dumpingFlag = (java.util.concurrent.atomic.AtomicBoolean) dumpingF.get(null);
                long deadline = System.nanoTime() + 5_000_000_000L;
                while (dumpingFlag.get() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                check(!dumpingFlag.get(), "DUMPING flag must reset to false after async dump write failure");
            } finally {
                java.nio.file.Files.deleteIfExists(blocker);
            }

            // 15e. Permission-gated tab completion across new subcommands + exclusion of libdeflate-path from set
            org.bukkit.command.CommandSender statusOnly = (org.bukkit.command.CommandSender) java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.command.CommandSender.class.getClassLoader(),
                    new Class<?>[]{org.bukkit.command.CommandSender.class},
                    (proxy, m, a) -> switch (m.getName()) {
                        case "hasPermission" -> "pillowmc.status".equals(a[0]);
                        default -> null;
                    });
            List<String> statusTabs = cmd.tabComplete(statusOnly, "pillow", new String[]{""});
            check(statusTabs.contains("status") && statusTabs.contains("worlds") && statusTabs.contains("memory")
                            && statusTabs.contains("doctor") && statusTabs.contains("aot")
                            && !statusTabs.contains("config") && !statusTabs.contains("dump") && !statusTabs.contains("pregen"),
                    "status-only tab completion leaked unauthorized subcommands: " + statusTabs);
            org.bukkit.command.CommandSender cfgOnly = (org.bukkit.command.CommandSender) java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.command.CommandSender.class.getClassLoader(),
                    new Class<?>[]{org.bukkit.command.CommandSender.class},
                    (proxy, m, a) -> switch (m.getName()) {
                        case "hasPermission" -> "pillowmc.config".equals(a[0]);
                        default -> null;
                    });
            List<String> cfgKeyTabs = cmd.tabComplete(cfgOnly, "pillow", new String[]{"config", "set", "slow-tick"});
            check(cfgKeyTabs.contains("slow-tick-warning-ms"), "config set tab completion must suggest matching keys: " + cfgKeyTabs);
            List<String> cfgLibSetTabs = cmd.tabComplete(cfgOnly, "pillow", new String[]{"config", "set", "libdeflate"});
            check(cfgLibSetTabs.isEmpty(), "config set tab completion must omit non-editable libdeflate-path: " + cfgLibSetTabs);
            List<String> cfgLibGetTabs = cmd.tabComplete(cfgOnly, "pillow", new String[]{"config", "get", "libdeflate"});
            check(cfgLibGetTabs.contains("libdeflate-path"), "config get tab completion must still allow inspecting libdeflate-path");
            List<String> cfgBoolTabs = cmd.tabComplete(cfgOnly, "pillow", new String[]{"config", "set", "fast-deflate", "t"});
            check(cfgBoolTabs.equals(List.of("true")), "config set boolean tab completion failed: " + cfgBoolTabs);

            // 15f. Serialized FIFO config executor: sequential /pillow config set + /pillow reload run off-thread in submission order
            org.bukkit.command.CommandSender adminSender = (org.bukkit.command.CommandSender) java.lang.reflect.Proxy.newProxyInstance(
                    org.bukkit.command.CommandSender.class.getClassLoader(),
                    new Class<?>[]{org.bukkit.command.CommandSender.class},
                    (proxy, m, a) -> switch (m.getName()) {
                        case "hasPermission" -> true;
                        default -> null;
                    });
            for (int v = 101; v <= 105; v++) {
                cmd.execute(adminSender, "pillow", new String[]{"config", "set", "slow-tick-warning-ms", Integer.toString(v)});
            }
            cmd.execute(adminSender, "pillow", new String[]{"reload"});
            Field cfgExecF = org.spigotmc.PillowCommand.class.getDeclaredField("CONFIG_IO_EXECUTOR");
            cfgExecF.setAccessible(true);
            java.util.concurrent.ExecutorService cfgExec = (java.util.concurrent.ExecutorService) cfgExecF.get(null);
            String workerName = cfgExec.submit(() -> Thread.currentThread().getName()).get(5, java.util.concurrent.TimeUnit.SECONDS);
            check("PillowMC-Config-IO".equals(workerName) && !workerName.equals(Thread.currentThread().getName()),
                    "config I/O must run on dedicated PillowMC-Config-IO thread, got " + workerName);
            check(org.spigotmc.PillowConfig.slowTickWarningMs() == 105,
                    "serialized FIFO config executor must finish on final submitted value 105, got " + org.spigotmc.PillowConfig.slowTickWarningMs());
            org.spigotmc.PillowConfig.setAndSave("slow-tick-warning-ms", "0");
        } finally {
            java.nio.file.Files.deleteIfExists(cfgFile.toPath());
            java.nio.file.Files.deleteIfExists(tmpDir);
        }
    }

    private static Object getField(Object target, Class<?> cls, String name) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, Class<?> cls, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        long off = UNSAFE.objectFieldOffset(f);
        Class<?> t = f.getType();
        if (t == int.class) UNSAFE.putInt(target, off, (Integer) value);
        else if (t == long.class) UNSAFE.putLong(target, off, (Long) value);
        else if (t == boolean.class) UNSAFE.putBoolean(target, off, (Boolean) value);
        else if (t == double.class) UNSAFE.putDouble(target, off, (Double) value);
        else if (t == float.class) UNSAFE.putFloat(target, off, (Float) value);
        else if (t == byte.class) UNSAFE.putByte(target, off, (Byte) value);
        else if (t == short.class) UNSAFE.putShort(target, off, (Short) value);
        else UNSAFE.putObject(target, off, value);
    }

    private static net.minecraft.server.level.ServerPlayer makeMinimalServerPlayer(
            net.minecraft.server.level.ServerLevel level, int id, double x, double y, double z) throws Exception {
        net.minecraft.server.level.ServerPlayer sp =
                (net.minecraft.server.level.ServerPlayer) UNSAFE.allocateInstance(net.minecraft.server.level.ServerPlayer.class);
        setField(sp, net.minecraft.world.entity.Entity.class, "id", id);
        setField(sp, net.minecraft.world.entity.Entity.class, "level", level);
        net.minecraft.world.phys.Vec3 v = new net.minecraft.world.phys.Vec3(x, y, z);
        setField(sp, net.minecraft.world.entity.Entity.class, "position", v);
        sp.pillowPosRef = v;
        sp.pillowPosX = x;
        sp.pillowPosZ = z;
        setField(sp, net.minecraft.world.entity.Entity.class, "blockPosition", net.minecraft.core.BlockPos.containing(x, y, z));
        setField(sp, net.minecraft.world.entity.Entity.class, "chunkPosition", new ChunkPos(net.minecraft.util.Mth.floor(x) >> 4, net.minecraft.util.Mth.floor(z) >> 4));
        setField(sp, net.minecraft.world.entity.Entity.class, "levelCallback", net.minecraft.world.level.entity.EntityInLevelCallback.NULL);
        setField(sp, net.minecraft.world.entity.LivingEntity.class, "attributes",
                new net.minecraft.world.entity.ai.attributes.AttributeMap(net.minecraft.world.entity.player.Player.createAttributes().build()));
        setField(sp, net.minecraft.world.entity.player.Player.class, "abilities", new net.minecraft.world.entity.player.Abilities());
        net.minecraft.server.level.ServerPlayerGameMode gm =
                (net.minecraft.server.level.ServerPlayerGameMode) UNSAFE.allocateInstance(net.minecraft.server.level.ServerPlayerGameMode.class);
        setField(gm, net.minecraft.server.level.ServerPlayerGameMode.class, "level", level);
        setField(gm, net.minecraft.server.level.ServerPlayerGameMode.class, "player", sp);
        setField(gm, net.minecraft.server.level.ServerPlayerGameMode.class, "gameModeForPlayer", net.minecraft.world.level.GameType.SURVIVAL);
        setField(sp, net.minecraft.server.level.ServerPlayer.class, "gameMode", gm);
        return sp;
    }

    private static net.minecraft.world.level.block.state.BlockState makeSyntheticBlockState(net.minecraft.world.level.block.Block blk) throws Exception {
        setField(blk, net.minecraft.world.level.block.Block.class, "builtInRegistryHolder",
                net.minecraft.world.level.block.Blocks.STONE.builtInRegistryHolder());
        net.minecraft.world.level.block.state.BlockState bs;
        try {
            var ctor = net.minecraft.world.level.block.state.BlockState.class.getConstructor(
                    net.minecraft.world.level.block.Block.class,
                    net.minecraft.world.level.block.state.properties.Property[].class,
                    Comparable[].class);
            bs = ctor.newInstance(blk, new net.minecraft.world.level.block.state.properties.Property<?>[0], new Comparable<?>[0]);
        } catch (NoSuchMethodException e) {
            var ctor = net.minecraft.world.level.block.state.BlockState.class.getConstructor(
                    net.minecraft.world.level.block.Block.class,
                    it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap.class,
                    com.mojang.serialization.MapCodec.class);
            bs = ctor.newInstance(blk, new it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap<>(),
                    com.mojang.serialization.MapCodec.unit(null));
        }
        bs.initCache();
        return bs;
    }

    private static final class CustomSigCondBlock extends net.minecraft.world.level.block.Block {
        AtomicInteger calls;
        int signal;
        private CustomSigCondBlock() { super(Properties.of()); }
        @Override
        protected int getSignal(net.minecraft.world.level.block.state.BlockState s, net.minecraft.world.level.BlockGetter g,
                net.minecraft.core.BlockPos p, net.minecraft.core.Direction d) {
            calls.incrementAndGet();
            return signal;
        }
    }

    private static final class MutatingSigBlock extends net.minecraft.world.level.block.Block {
        net.minecraft.world.level.Level targetLevel;
        int signal;
        private MutatingSigBlock() { super(Properties.of()); }
        @Override
        protected int getSignal(net.minecraft.world.level.block.state.BlockState s, net.minecraft.world.level.BlockGetter g,
                net.minecraft.core.BlockPos p, net.minecraft.core.Direction d) {
            ++targetLevel.pillowBlockChangeCount;
            return signal;
        }
    }

    private static net.minecraft.world.level.chunk.PalettedContainerFactory createPalettedContainerFactory(
            net.minecraft.core.MappedRegistry<net.minecraft.world.level.biome.Biome> biomeReg,
            net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> defaultBiome) throws Exception {
        var ctor = net.minecraft.world.level.chunk.PalettedContainerFactory.class.getDeclaredConstructors()[0];
        var blockStrategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
        var biomeStrategy = net.minecraft.world.level.chunk.Strategy.createForBiomes(biomeReg.asHolderIdMap());
        if (ctor.getParameterCount() == 7) {
            return (net.minecraft.world.level.chunk.PalettedContainerFactory) ctor.newInstance(
                    blockStrategy, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), null,
                    biomeStrategy, defaultBiome, null, null);
        }
        Object noiseBiomeStrategy = net.minecraft.world.level.chunk.Strategy.class
                .getMethod("createForNoiseBiomes", net.minecraft.core.IdMap.class)
                .invoke(null, biomeReg.asHolderIdMap());
        return (net.minecraft.world.level.chunk.PalettedContainerFactory) ctor.newInstance(
                blockStrategy, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), null,
                defaultBiome, noiseBiomeStrategy, null, biomeStrategy, null, null);
    }

    private static net.minecraft.world.level.chunk.status.ChunkStatus terrainOrSurfaceStatus() throws Exception {
        try {
            return (net.minecraft.world.level.chunk.status.ChunkStatus)
                    net.minecraft.world.level.chunk.status.ChunkStatus.class.getField("TERRAIN").get(null);
        } catch (NoSuchFieldException ignored) {
            return (net.minecraft.world.level.chunk.status.ChunkStatus)
                    net.minecraft.world.level.chunk.status.ChunkStatus.class.getField("SURFACE").get(null);
        }
    }

    private static boolean rwShouldSignal(net.minecraft.world.level.block.Block rw) throws Exception {
        return (Boolean) rw.getClass().getMethod("pillowShouldSignal").invoke(rw);
    }

    private static void rwSetShouldSignal(net.minecraft.world.level.block.Block rw, boolean value) throws Exception {
        rw.getClass().getMethod("pillowSetShouldSignal", boolean.class).invoke(rw, value);
    }

    private static int calcWireTargetStrength(
            net.minecraft.world.level.Level level,
            net.minecraft.core.BlockPos pos,
            net.minecraft.world.level.block.Block rw) throws Exception {
        try {
            return (Integer) net.minecraft.world.level.Level.class
                    .getMethod("pillowCalculateWireTargetStrength", net.minecraft.core.BlockPos.class, rw.getClass())
                    .invoke(level, pos, rw);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw e;
        }
    }

    private static void configureDummyServerEntityCompat(net.minecraft.server.level.ServerEntity dummySe) throws Exception {
        Field updateIntervalF = net.minecraft.server.level.ServerEntity.class.getDeclaredField("updateInterval");
        if (updateIntervalF.getType() == int.class) {
            setField(dummySe, net.minecraft.server.level.ServerEntity.class, "updateInterval", Integer.MAX_VALUE);
        } else {
            Object never = Class.forName("net.minecraft.world.entity.UpdateInterval").getField("NEVER").get(null);
            setField(dummySe, net.minecraft.server.level.ServerEntity.class, "updateInterval", never);
        }
        try {
            net.minecraft.server.level.ServerEntity.class.getDeclaredField("interpolationTracker");
            Object noop = Class.forName("net.minecraft.world.entity.InterpolationTracker").getField("NO_OP").get(null);
            setField(dummySe, net.minecraft.server.level.ServerEntity.class, "interpolationTracker", noop);
        } catch (NoSuchFieldException ignored) {
            // MC 26.2 ServerEntity has no interpolationTracker field
        }
    }

    private static net.minecraft.world.level.levelgen.structure.StructureStart sentinelStructureStart() throws Exception {
        try {
            return (net.minecraft.world.level.levelgen.structure.StructureStart)
                    net.minecraft.world.level.levelgen.structure.StructureStart.class.getField("INVALID_START").get(null);
        } catch (NoSuchFieldException e) {
            return (net.minecraft.world.level.levelgen.structure.StructureStart)
                    UNSAFE.allocateInstance(net.minecraft.world.level.levelgen.structure.StructureStart.class);
        }
    }

    private static volatile Class<?> STUB_LEVEL_CLASS;

    private static Class<?> stubLevelClass() throws Exception {
        Class<?> cls = STUB_LEVEL_CLASS;
        if (cls != null) return cls;
        var thisDesc = java.lang.constant.ClassDesc.of("net.minecraft.network", "VerifySafetyHardening$DynStubLevel");
        var superDesc = java.lang.constant.ClassDesc.ofDescriptor(net.minecraft.server.level.ServerLevel.class.descriptorString());
        var posDesc = java.lang.constant.ClassDesc.ofDescriptor(net.minecraft.core.BlockPos.class.descriptorString());
        var stateDesc = java.lang.constant.ClassDesc.ofDescriptor(net.minecraft.world.level.block.state.BlockState.class.descriptorString());
        var uoeDesc = java.lang.constant.ClassDesc.ofDescriptor(UnsupportedOperationException.class.descriptorString());
        byte[] bytes = java.lang.classfile.ClassFile.of().build(thisDesc, cb -> {
            cb.withFlags(java.lang.reflect.AccessFlag.PUBLIC, java.lang.reflect.AccessFlag.FINAL);
            cb.withSuperclass(superDesc);
            cb.withMethodBody("getBlockState", java.lang.constant.MethodTypeDesc.of(stateDesc, posDesc),
                    java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                        cob.new_(uoeDesc);
                        cob.dup();
                        cob.ldc("reached-fallback");
                        cob.invokespecial(uoeDesc, "<init>",
                                java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, java.lang.constant.ConstantDescs.CD_String));
                        cob.athrow();
                    });
        });
        cls = java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
        STUB_LEVEL_CLASS = cls;
        return cls;
    }

    private static long packChunkPos(int x, int z) {
        return ((long) x & 4294967295L) | (((long) z & 4294967295L) << 32);
    }

    private static long packChunkPos(ChunkPos cp) {
        try {
            try {
                return (long) ChunkPos.class.getMethod("pack").invoke(cp);
            } catch (NoSuchMethodException e) {
                return (long) ChunkPos.class.getMethod("toLong").invoke(cp);
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static RegionFileStorage newRegionFileStorage(RegionStorageInfo info, Path dir, boolean sync) throws Exception {
        Constructor<RegionFileStorage> ctor = RegionFileStorage.class.getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(info, dir, sync);
    }

    private static net.minecraft.world.level.dimension.DimensionType createTestDimensionType() throws Exception {
        Constructor<?> ctor = net.minecraft.world.level.dimension.DimensionType.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        Class<?>[] p = ctor.getParameterTypes();
        var comps = net.minecraft.world.level.dimension.DimensionType.class.getRecordComponents();
        Object[] args = new Object[p.length];
        for (int i = 0; i < p.length; i++) {
            Class<?> t = p[i];
            String cname = (comps != null && i < comps.length) ? comps[i].getName() : "";
            if (t == boolean.class) args[i] = "hasSkyLight".equals(cname);
            else if (t == double.class) args[i] = 1.0D;
            else if (t == float.class) args[i] = 0.0F;
            else if (t == int.class) args[i] = ("minY".equals(cname) ? 0 : 64);
            else if (t == net.minecraft.core.HolderSet.class) args[i] = net.minecraft.core.HolderSet.empty();
            else if (t == net.minecraft.tags.TagKey.class) args[i] = net.minecraft.tags.BlockTags.INFINIBURN_OVERWORLD;
            else if (t == net.minecraft.world.level.dimension.DimensionType.MonsterSettings.class)
                args[i] = new net.minecraft.world.level.dimension.DimensionType.MonsterSettings(
                        net.minecraft.util.valueproviders.UniformInt.of(0, 7), 0);
            else if (t == net.minecraft.world.level.dimension.DimensionType.Skybox.class)
                args[i] = net.minecraft.world.level.dimension.DimensionType.Skybox.OVERWORLD;
            else if (t.isEnum())
                args[i] = t.getEnumConstants()[0];
            else if (t == net.minecraft.world.attribute.EnvironmentAttributeMap.class)
                args[i] = net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY;
            else if (t == java.util.Optional.class) args[i] = java.util.Optional.empty();
            else args[i] = null;
        }
        return (net.minecraft.world.level.dimension.DimensionType) ctor.newInstance(args);
    }

    private static Class<?> STUB_MC_SERVER_CLASS;

    private static Class<?> stubMcServerClass() throws Exception {
        Class<?> cls = STUB_MC_SERVER_CLASS;
        if (cls != null) return cls;
        var dedDesc = java.lang.constant.ClassDesc.of("net.minecraft.server.dedicated.DedicatedServer");
        var stubDesc = java.lang.constant.ClassDesc.of(VerifySafetyHardening.class.getName() + "$StubMcServerDyn");
        byte[] bytes = java.lang.classfile.ClassFile.of().build(stubDesc, cb -> {
            cb.withSuperclass(dedDesc);
            cb.withMethodBody("getScaledTrackingDistance",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_int, java.lang.constant.ConstantDescs.CD_int),
                    java.lang.reflect.AccessFlag.PUBLIC.mask(),
                    cob -> {
                        cob.iload(1);
                        cob.ireturn();
                    });
        });
        cls = java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
        STUB_MC_SERVER_CLASS = cls;
        return cls;
    }

    // 16. Waves 22-29 + Hydrogen Audit Hardening: low-heap pregen tiers, secret redaction, FFM overflow/monotonicity
    //     guards, ChunkDeflater default 1+6 RFC 1950 round-trip, and IOWorker blender-cache invalidation on maybeOld writes.
    private static void testWaves22To29HydrogenHardening() throws Exception {
        // 16a. PillowConfig.resolvePregenMaxInFlight(cpus, maxHeap) across all heap tiers + opt-in high-core scaling
        Method resolveM = org.spigotmc.PillowConfig.class.getDeclaredMethod("resolvePregenMaxInFlight", int.class, long.class);
        resolveM.setAccessible(true);
        Method resolveHighCoreM = org.spigotmc.PillowConfig.class.getDeclaredMethod("resolvePregenMaxInFlight", int.class, long.class, boolean.class);
        resolveHighCoreM.setAccessible(true);
        Method utilThreadsM = net.minecraft.util.Util.class.getDeclaredMethod("computeDefaultExecutorThreads", int.class, long.class, boolean.class);
        utilThreadsM.setAccessible(true);
        long mib = 1024L * 1024L;
        check((Integer) resolveM.invoke(null, 1, 512L * mib) == 1, "512 MiB 1-CPU must be 1 tile");
        check((Integer) resolveM.invoke(null, 24, 512L * mib) == 2, "512 MiB 24-CPU must cap at 2 tiles");
        check((Integer) resolveM.invoke(null, 24, 1024L * mib) == 3, "1 GiB 24-CPU must cap at 3 tiles");
        check((Integer) resolveM.invoke(null, 24, 2048L * mib) == 4, "2 GiB 24-CPU must cap at 4 tiles");
        check((Integer) resolveM.invoke(null, 24, 3072L * mib) == 8, "3 GiB 24-CPU must cap at 8 tiles");
        check((Integer) resolveM.invoke(null, 24, 4096L * mib) == 12, "4 GiB 24-CPU must cap at 12 tiles");
        check((Integer) resolveM.invoke(null, 4, 8192L * mib) == 2, "8 GiB 4-CPU must scale to 2 tiles");
        check((Integer) resolveHighCoreM.invoke(null, 64, 8192L * mib, false) == 12, "default 64-CPU pregen cap must stay 12");
        check((Integer) resolveHighCoreM.invoke(null, 64, 8192L * mib, true) == 32, "high-core 64-CPU pregen cap must scale to 32");
        check((Integer) resolveHighCoreM.invoke(null, Integer.MAX_VALUE, 8192L * mib, true) == 32, "MAX_VALUE CPUs must not overflow");
        check((Integer) resolveHighCoreM.invoke(null, 64, 512L * mib, true) == 2, "high-core must never bypass 512 MiB cap");
        check((Integer) utilThreadsM.invoke(null, 64, 8192L * mib, false) == 20, "default 64-CPU workers must stay capped at 20");
        check((Integer) utilThreadsM.invoke(null, 64, 8192L * mib, true) == 60, "high-core 64-CPU workers must scale to 60 (cpus-4)");
        check((Integer) utilThreadsM.invoke(null, 96, 8192L * mib, true) == 64, "high-core 96-CPU workers must clamp at 64");
        check((Integer) utilThreadsM.invoke(null, 64, 512L * mib, true) == 2, "high-core workers must never bypass 512 MiB cap");
        check(!org.spigotmc.PillowConfig.highCoreScaling(), "high-core-scaling must be false by default");
        check(org.spigotmc.PillowConfig.parallelRegionIoThreads() == 1, "parallel-region-io-threads must be 1 by default");
        check(org.spigotmc.PillowConfig.regionBatchSize() == 128, "region-batch-size must be 128 by default");

        // 16b. PillowCommand camelCase *Key / Bearer redaction + isPregenActive() idle default
        check(!org.spigotmc.PillowCommand.isPregenActive(), "isPregenActive must be false when idle");
        check("-Daws.accessKeyId=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Daws.accessKeyId=AKIAEXAMPLE")),
                "accessKeyId must be redacted");
        check("-DsigningKey=<redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-DsigningKey=supersecret")),
                "camelCase signingKey must be redacted");
        check("-Dcustom.header=Bearer <redacted>".equals(org.spigotmc.PillowCommand.sanitizeJvmArg("-Dcustom.header=Bearer eyJhbGciOiJIUzI1NiJ9")),
                "Bearer token value must be redacted");

        // 16c. PillowNativeSimd FFM integer-overflow & monotonicity guards (when native SIMD is available)
        if (net.minecraft.util.PillowNativeSimd.isAvailable()) {
            boolean caughtFillOob = false;
            try {
                net.minecraft.util.PillowNativeSimd.fillSubSection264(
                        new short[4096], new byte[16], 16_777_216, 0, 1, 0,
                        false, 0, false, 0, 0, 0, null, 0L, 0L, 0, 0,
                        0, null, null, null, null, null,
                        new int[4096], new int[4096], new int[24]);
            } catch (IllegalArgumentException expected) {
                caughtFillOob = true;
            }
            check(caughtFillOob, "fillSubSection264 must reject overflowing nativeSizeY=16777216");

            boolean caughtOreBounds = false;
            try {
                net.minecraft.util.PillowNativeSimd.oreStampSpheres(
                        new double[4], 1, 0, 0, 0, 65, 16, 0, 15, 0, 15, 0, 15,
                        0, 0, 0, 1, 1, 1, new short[8][], new int[8], new byte[8],
                        new short[] { 1 }, new short[] { 2 }, new byte[] { 0 }, 1,
                        0.0F, null, null, new byte[256], new int[8], new int[2]);
            } catch (IllegalArgumentException expected) {
                caughtOreBounds = true;
            }
            check(caughtOreBounds, "oreStampSpheres must reject sizeXZ > 64");

            boolean caughtUnalignedOob = false;
            try {
                net.minecraft.util.PillowNativeSimd.upscaleTrilinear4x8x4UnalignedY(
                        new float[64], new float[128], 1, 2, 1, Integer.MAX_VALUE, 8,
                        16, 4, 32, 8);
            } catch (IllegalArgumentException expected) {
                caughtUnalignedOob = true;
            }
            check(caughtUnalignedOob, "upscaleTrilinear4x8x4UnalignedY must reject overflowing minCellOutY");

            boolean caughtNonMono = false;
            try {
                net.minecraft.util.PillowNativeSimd.smearedMasked(
                        new float[8], new int[512], new float[512], new float[512], new float[512],
                        new int[1], new int[1], new float[1], new float[1],
                        new int[1], new float[1], new float[1],
                        new int[8], new float[8], new float[8],
                        new int[] { 2 }, new int[] { 5, 3 }, 1, 8, 1, 1.0F);
            } catch (IllegalArgumentException expected) {
                caughtNonMono = true;
            }
            check(caughtNonMono, "smearedMasked must reject non-monotonic colActiveY");
        }

        // 16d. ChunkDeflater default (adaptive=false, level=DEFAULT_COMPRESSION) RFC 1950 zlib round-trip + idempotent close
        Class<?> deflaterCls = Class.forName("net.minecraft.world.level.chunk.storage.ChunkDeflater");
        Method createM = deflaterCls.getDeclaredMethod("create", int.class);
        createM.setAccessible(true);
        Object cd = createM.invoke(null, Deflater.DEFAULT_COMPRESSION);
        if (cd != null) {
            try {
                Method compM = deflaterCls.getDeclaredMethod("compress", byte[].class, int.class);
                compM.setAccessible(true);
                byte[] sample = new byte[12000];
                for (int i = 0; i < sample.length; ++i) sample[i] = (byte) ((i * 7 + (i >> 5)) & 0xFF);
                byte[] framed = (byte[]) compM.invoke(cd, sample, sample.length);
                check(framed != null && framed.length > 5, "ChunkDeflater default 1+6 must produce framed zlib bytes");
                java.util.zip.Inflater inf = new java.util.zip.Inflater();
                try {
                    inf.setInput(framed, 5, framed.length - 5);
                    byte[] roundTrip = new byte[sample.length];
                    int got = inf.inflate(roundTrip);
                    check(got == sample.length && inf.finished() && Arrays.equals(sample, roundTrip),
                            "ChunkDeflater default 1+6 stream must decode bit-identically with JDK Inflater");
                } finally {
                    inf.end();
                }
            } finally {
                ((AutoCloseable) cd).close();
                ((AutoCloseable) cd).close(); // idempotent close must not throw
            }
        }

        // 16e. IOWorker blender-cache invalidation when maybeOld=true write follows cached EMPTY_BITSET
        Path ioDir = Files.createTempDirectory("pillow-w29-ioworker");
        try {
            RegionStorageInfo info = new RegionStorageInfo("w29-io", Level.OVERWORLD, "chunk");
            java.lang.reflect.Constructor<IOWorker> ioCtor = IOWorker.class.getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
            ioCtor.setAccessible(true);
            try (IOWorker worker = ioCtor.newInstance(info, ioDir, false)) {
                ChunkPos cp = new ChunkPos(0, 0);
                // First query caches EMPTY_BITSET for absent region (0, 0)
                check(!worker.isOldChunkAround(cp, 1), "fresh absent region must not be old");
                // Write a chunk containing blending_data with maybeOld=true via storePrecompressed
                net.minecraft.nbt.CompoundTag oldChunkTag = new net.minecraft.nbt.CompoundTag();
                oldChunkTag.putInt("DataVersion", 100);
                oldChunkTag.put("blending_data", new net.minecraft.nbt.CompoundTag());
                java.io.ByteArrayOutputStream nbtOut = new java.io.ByteArrayOutputStream();
                try (java.io.DataOutputStream dos = new java.io.DataOutputStream(nbtOut)) {
                    net.minecraft.nbt.NbtIo.write(oldChunkTag, dos);
                }
                byte[] precompressed = makePrecompressedChunkPayloadFromRaw(nbtOut.toByteArray());
                IOWorker.PrecompressedChunk pc = new IOWorker.PrecompressedChunk(oldChunkTag, precompressed);
                Method storePreM = IOWorker.class.getDeclaredMethod("storePrecompressed", ChunkPos.class, java.util.function.Supplier.class, boolean.class);
                storePreM.setAccessible(true);
                CompletableFuture<?> fut = (CompletableFuture<?>) storePreM.invoke(worker, cp, (java.util.function.Supplier<IOWorker.PrecompressedChunk>) () -> pc, true);
                fut.join();
                worker.synchronize(true).join();
                check(worker.isOldChunkAround(cp, 1),
                        "IOWorker.storePrecompressed(maybeOld=true) must invalidate cached EMPTY_BITSET in regionCacheForBlender");
            }
        } finally {
            try (var stream = Files.walk(ioDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }

    private static byte[] randomBytes(long seed, int len) {
        byte[] b = new byte[len];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static byte[] makePrecompressedChunkPayloadFromRaw(byte[] raw) {
        byte[] compressed = deflateZlib(raw);
        byte[] framed = new byte[5 + compressed.length];
        int lenField = compressed.length + 1;
        framed[0] = (byte) (lenField >>> 24);
        framed[1] = (byte) (lenField >>> 16);
        framed[2] = (byte) (lenField >>> 8);
        framed[3] = (byte) lenField;
        framed[4] = 2; // VERSION_DEFLATE
        System.arraycopy(compressed, 0, framed, 5, compressed.length);
        return framed;
    }

    private static byte[] makePrecompressedChunkPayload(int rawLen) {
        byte[] raw = new byte[rawLen];
        Arrays.fill(raw, (byte) 0x42);
        byte[] compressed = deflateZlib(raw);
        byte[] framed = new byte[5 + compressed.length];
        int lenField = compressed.length + 1;
        framed[0] = (byte) (lenField >>> 24);
        framed[1] = (byte) (lenField >>> 16);
        framed[2] = (byte) (lenField >>> 8);
        framed[3] = (byte) lenField;
        framed[4] = 2; // VERSION_DEFLATE
        System.arraycopy(compressed, 0, framed, 5, compressed.length);
        return framed;
    }

    private static byte[] deflateZlib(byte[] input) {
        Deflater d = new Deflater();
        try {
            d.setInput(input);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            while (!d.finished()) {
                int n = d.deflate(buf);
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            d.end();
        }
    }
}
