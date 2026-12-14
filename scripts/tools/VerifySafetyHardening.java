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
import net.minecraft.world.phys.shapes.IndexMerger;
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
            System.out.println("SAFETY_HARDENING_OK 13_suites_passed");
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
        net.minecraft.world.level.chunk.PalettedContainerFactory factory = new net.minecraft.world.level.chunk.PalettedContainerFactory(
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY),
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                null,
                net.minecraft.world.level.chunk.Strategy.createForBiomes(biomeReg.asHolderIdMap()),
                plains,
                null,
                null
        );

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
            try (RegionFileStorage storage = new RegionFileStorage(info, dir, false)) {
                CompoundTag tag = new CompoundTag();
                tag.putInt("k", 77);
                storage.write(pos, tag);
            }
            Path mca = dir.resolve("r.0.0.mca");
            check(Files.isRegularFile(mca), "expected r.0.0.mca on disk");
            RegionFileStorage storage2 = new RegionFileStorage(info, dir, false);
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
    private static void testDataLayerAndVoxelShapeGuards() {
        byte[] allFF = new byte[2048];
        Arrays.fill(allFF, (byte) 0xFF);
        DataLayer compactAllFF = DataLayer.fromStorage(allFF);
        check(compactAllFF.isAllFilledWith15(), "compact all-0xFF DataLayer must report isAllFilledWith15=true");

        byte[] almostFF = Arrays.copyOf(allFF, 2048);
        almostFF[1024] = (byte) 0xFE;
        DataLayer compactAlmost = DataLayer.fromStorage(almostFF);
        check(!compactAlmost.isAllFilledWith15(), "compact layer with one 14 nibble must report isAllFilledWith15=false");

        // Negative & overflow voxel shape dimensions must throw IllegalArgumentException
        IndexMerger badMerger = new IndexMerger() {
            @Override public it.unimi.dsi.fastutil.doubles.DoubleList getList() { return it.unimi.dsi.fastutil.doubles.DoubleList.of(); }
            @Override public boolean forMergedIndexes(IndexConsumer c) { return true; }
            @Override public int size() { return 0; } // outX = size - 1 = -1!
        };
        DiscreteVoxelShape unit = new BitSetDiscreteVoxelShape(1, 1, 1);
        boolean threwNeg = false;
        try {
            BitSetDiscreteVoxelShape.join(unit, unit, badMerger, badMerger, badMerger, BooleanOp.OR);
        } catch (IllegalArgumentException expected) {
            threwNeg = true;
        }
        check(threwNeg, "negative voxel dimension must throw IllegalArgumentException");

        IndexMerger hugeMerger = new IndexMerger() {
            @Override public it.unimi.dsi.fastutil.doubles.DoubleList getList() { return it.unimi.dsi.fastutil.doubles.DoubleList.of(); }
            @Override public boolean forMergedIndexes(IndexConsumer c) { return true; }
            @Override public int size() { return 1_000_001; } // 10^18 bits -> overflow!
        };
        boolean threwOverflow = false;
        try {
            BitSetDiscreteVoxelShape.join(unit, unit, hugeMerger, hugeMerger, hugeMerger, BooleanOp.OR);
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
                // Batch touching p0 MUST return false while mayBeExternalSlots is set
                check(!(boolean) batchM.invoke(rf, List.of(p0), List.of(smallPayload)),
                        "writePrecompressedBatch must reject slot with external .mcc file");
                // Overwriting p0 with small internal payload via normal write() must delete .mcc AND re-enable batching
                writeM.invoke(rf, p0, java.nio.ByteBuffer.wrap(smallPayload));
                check(!Files.exists(mcc), "overwriting external chunk with internal chunk must delete c.0.0.mcc");
                check((boolean) batchM.invoke(rf, List.of(p0), List.of(smallPayload)),
                        "slot must resume batching after external .mcc cleanup");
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
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == net.minecraft.util.FastDeflater.DEFAULT_LEVEL, "default packetDeflateLevel mismatch");
            check(org.spigotmc.PillowConfig.chunkDeflateLevel() == Deflater.DEFAULT_COMPRESSION, "default chunkDeflateLevel mismatch");
            check(!org.spigotmc.PillowConfig.adaptiveChunkDeflate(), "default adaptiveChunkDeflate must be false");
            check(!org.spigotmc.PillowConfig.nativePackets(), "default nativePackets must be false");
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
                    + "    native-packets: true\n"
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
            check(org.spigotmc.PillowConfig.nativePackets(), "reloaded nativePackets must be true");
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
            check(org.spigotmc.PillowConfig.packetDeflateLevel() == net.minecraft.util.FastDeflater.DEFAULT_LEVEL, "out-of-range packet level must fallback");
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
            try (RegionFileStorage storage = new RegionFileStorage(info, dir, false)) {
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
            try (RegionFileStorage storage = new RegionFileStorage(info, dir, false)) {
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
            sec.setBlockState(2, 3, 4, net.minecraft.world.level.block.Blocks.CACTUS.defaultBlockState());
            check(sec.maybeHasPathHazard(), "cactus must trigger pathHazard");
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
        long[] rawHm = hm1.getRawData().clone();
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
        // Re-deduplicate and verify internal setHeight() detaches cleanly too
        hm1.setRawData(fakeChunk, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, rawHm.clone());
        net.minecraft.world.level.levelgen.Heightmap.deduplicate(hmaps);
        check(hm1.getRawDataReadOnly() == hm2.getRawDataReadOnly(), "re-deduplicate must share backing");
        Method setHeightM = net.minecraft.world.level.levelgen.Heightmap.class.getDeclaredMethod("setHeight", int.class, int.class, int.class);
        setHeightM.setAccessible(true);
        setHeightM.invoke(hm1, 0, 0, 120);
        check(hm1.getRawDataReadOnly() != hm2.getRawDataReadOnly(), "Heightmap setHeight must detach shared long[] backing");
        check(hm2.getRawDataReadOnly()[0] == 0x123456789ABCDEFL, "Heightmap CoW setHeight corrupted sibling Heightmap!");

        // 12c2. ChunkAccess lazy structureStarts/structureReferences live-view semantics
        var liveStarts = fakeChunk.getAllStarts();
        var liveRefs = fakeChunk.getAllReferences();
        check(liveStarts.isEmpty() && liveRefs.isEmpty(), "fresh structure views must be empty");
        fakeChunk.setStartForStructure(null, net.minecraft.world.level.levelgen.structure.StructureStart.INVALID_START);
        check(liveStarts.containsKey(null) && liveStarts.get(null) == net.minecraft.world.level.levelgen.structure.StructureStart.INVALID_START,
                "previously obtained getAllStarts() view must reflect subsequent mutations");
        fakeChunk.setAllStarts(java.util.Collections.emptyMap());
        check(liveStarts.isEmpty(), "setAllStarts(empty) must clear existing live view in-place");
        fakeChunk.setStartForStructure(null, net.minecraft.world.level.levelgen.structure.StructureStart.INVALID_START);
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
            expected.add(cp.pack());
            // Duplicate add must be a no-op
            sender.markChunkPendingToSend(cp);
            for (ChunkPos probe : edgeCoords) {
                check(sender.isPending(probe.pack()) == expected.contains(probe.pack()),
                        "PlayerChunkSender mismatch after add " + cp + " probing " + probe);
            }
            check(!sender.isPending(ChunkPos.pack(999999, 999999)), "far out-of-bounds chunk must not be pending");
            check(!sender.isPending(ChunkPos.pack(-999999, -999999)), "far negative out-of-bounds chunk must not be pending");
        }
        // Grow past 768 to exercise > PENDING_BLOOM_MAX path, then shrink back through 768 -> 5 -> 4 -> 1 -> 0
        Random rng = new Random(0xC0FFEE55L);
        List<ChunkPos> added = new ArrayList<>(Arrays.asList(edgeCoords));
        for (int i = 0; i < 820; i++) {
            ChunkPos cp = new ChunkPos(rng.nextInt(400) - 200, rng.nextInt(400) - 200);
            sender.markChunkPendingToSend(cp);
            if (expected.add(cp.pack())) {
                added.add(cp);
            }
        }
        check(expected.size() > 768, "expected > 768 pending chunks for overflow test");
        for (ChunkPos cp : added) {
            check(sender.isPending(cp.pack()), "missing pending chunk in >768 mode: " + cp);
        }
        for (int i = 0; i < 200; i++) {
            long p = ChunkPos.pack(rng.nextInt(500) - 250, rng.nextInt(500) - 250);
            check(sender.isPending(p) == expected.contains(p), "mismatch in >768 mode for " + p);
        }
        // Shrink down step-by-step past 768, 5, 4, 1, 0
        int[] checkpoints = {768, 767, 10, 5, 4, 3, 2, 1, 0};
        for (int target : checkpoints) {
            while (expected.size() > target) {
                ChunkPos cp = added.remove(added.size() - 1);
                rawPending.remove(cp.pack());
                expected.remove(cp.pack());
            }
            rebuildM.invoke(sender);
            for (ChunkPos cp : added) {
                check(sender.isPending(cp.pack()), "missing pending chunk at size=" + target + ": " + cp);
            }
            for (int i = 0; i < 100; i++) {
                long p = ChunkPos.pack(rng.nextInt(500) - 250, rng.nextInt(500) - 250);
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
        Field startedF = net.minecraft.server.level.GenerationChunkHolder.class.getDeclaredField("startedWork");
        startedF.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicReference<Object>) startedF.get(holder))
                .set(net.minecraft.world.level.chunk.status.ChunkStatus.TERRAIN);
        Field completedF = net.minecraft.server.level.GenerationChunkHolder.class.getDeclaredField("completedChunks");
        completedF.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicReferenceArray<Object>) completedF.get(holder))
                .set(net.minecraft.world.level.chunk.status.ChunkStatus.TERRAIN.getIndex(), proto);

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
                net.minecraft.server.level.GenerationChunkHolder h = new net.minecraft.server.level.GenerationChunkHolder(ChunkPos.unpack(chunkNode)) {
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
            check(refCntF.getInt(ch) == 0, "holder still retained non-zero generationRefCount after releaseClaim failure");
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
        net.minecraft.world.level.Level stubLevel = (net.minecraft.world.level.Level) UNSAFE.allocateInstance(StubLevel.class);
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

    private static final class StubLevel extends net.minecraft.server.level.ServerLevel {
        private StubLevel() { super(null, null, null, null, null, null, false, 0L, null, false, null, null, null, null, null); }
        @Override public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos p) { throw new UnsupportedOperationException("reached-fallback"); }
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
