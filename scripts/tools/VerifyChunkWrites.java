package net.minecraft.world.level.chunk.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.InflaterInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.NativeDeflater;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

/** Run once with default compression and once with the configured native writer. */
public final class VerifyChunkWrites {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            boolean expectNative = args.length == 1
                    ? args[0].equals("native")
                    : NativeDeflater.available();
            if ((ChunkDeflater.create(6) != null) != expectNative) throw new AssertionError("Unexpected compressor");
            if (expectNative) checkNativeBounds();
            checkSkyLight();
            checkStoredLight();
            int count = checkTicks(BuiltInRegistries.BLOCK) + checkTicks(BuiltInRegistries.FLUID);
            Random rng = new Random(183);
            for (int size : new int[]{0, 1, 16384, 65536, 131072, 262144}) {
                byte[] payload = new byte[size];
                CompoundTag tag = new CompoundTag();
                tag.putByteArray("payload", payload);
                tag.putString("name", "test\u0000\u2603");
                checkStream(tag);
                rng.nextBytes(payload);
                tag.putByteArray("payload", payload);
                checkStream(tag);
            }
            checkScratchRetentionAndFallback(expectNative);
            System.out.println("Verified " + count + " scheduled ticks and 12 zlib records, native=" + expectNative);
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void checkNativeBounds() {
        try {
            var createM = NativeDeflater.class.getMethod("create", Arena.class, int.class);
            var compressM = NativeDeflater.class.getMethod("compress", MemorySegment.class, long.class, MemorySegment.class);
            Object compressor;
            try (var arena = Arena.ofConfined()) {
                compressor = java.util.Objects.requireNonNull(createM.invoke(null, arena, 6));
                var input = arena.allocate(4096);
                var output = arena.allocate(4096);
                for (long length : new long[]{-1L, 4097L}) {
                    try {
                        compressM.invoke(compressor, input, length, output);
                        throw new AssertionError("Unchecked native length");
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        if (!(ite.getCause() instanceof IndexOutOfBoundsException)) throw new RuntimeException(ite.getCause());
                    }
                }
                for (var invalid : List.of(input.asSlice(27), output.asReadOnly(), MemorySegment.ofArray(new byte[256]))) {
                    try {
                        compressM.invoke(compressor, input, 4096L, invalid);
                        throw new AssertionError("Invalid native output accepted");
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        if (!(ite.getCause() instanceof IllegalArgumentException)) throw new RuntimeException(ite.getCause());
                    }
                }
                if (((Number) compressM.invoke(compressor, input, 4096L, output.asSlice(0, 1))).longValue() != 0L
                        || ((Number) compressM.invoke(compressor, input.asReadOnly(), 4096L, output)).longValue() <= 0L)
                    throw new AssertionError("Compressor failed to recover from a short buffer");
            }
            try (var arena = Arena.ofConfined()) {
                try {
                    compressM.invoke(compressor, arena.allocate(128), 128L, arena.allocate(128));
                    throw new AssertionError("Accepted released compressor");
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    if (!(ite.getCause() instanceof IllegalStateException)) throw new RuntimeException(ite.getCause());
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void checkStoredLight() throws Exception {
        var field = DataLayer.class.getDeclaredField("data");
        field.setAccessible(true);
        // Nonuniform first and last rows defeat the simple prefix/suffix trim.
        // Exercise negative bytes, unsigned row indices and the dense fallback.
        for (int count : new int[]{1, 3, 127, 128, 129, 191, 192, 193, 255, 256}) {
            byte[] raw = new byte[DataLayer.SIZE];
            for (int row = 0; row < 256; row++) {
                for (int j = 0; j < 8; j++) raw[row * 8 + j] = (byte) ((row % count) * 137 + j * 17);
            }
            DataLayer layer = DataLayer.fromStorage(raw.clone());
            int stored = ((byte[]) field.get(layer)).length;
            if (stored != (count <= 192 ? 256 + count * 8 : 2048)) throw new AssertionError("Light rows " + count);
            var snapshot = layer.copy();
            if (((byte[]) field.get(snapshot)).length != stored) throw new AssertionError("Expanded copy");
            for (int i = 0; i < 4096; ++i) {
                int expected = raw[i >>> 1] >>> ((i & 1) * 4) & 15;
                if (snapshot.get(i & 15, i >>> 8, i >>> 4 & 15) != expected)
                    throw new AssertionError("Light row " + count + "/" + i);
            }
            if (!Arrays.equals(raw, layer.copyData())) throw new AssertionError("Packet expansion");
            layer.set(15, 15, 15, layer.get(15, 15, 15) ^ 15);
            if (!Arrays.equals(raw, snapshot.getData())) throw new AssertionError("Snapshot alias");
            snapshot.getData()[0]++;
            if (layer.getData()[0] != raw[0]) throw new AssertionError("Reverse alias");
            layer.fill(7);
            if (!layer.isDefinitelyFilledWith(7)) throw new AssertionError("Dictionary survived fill");
        }
        var random = new java.util.Random(81389);
        for (int trial = 0; trial < 512; trial++) {
            byte[] raw = new byte[DataLayer.SIZE];
            random.nextBytes(raw);
            int start = random.nextInt(raw.length), end = random.nextInt(start, raw.length + 1);
            if (trial == 0) start = end = 0;
            if (trial == 1) { start = 0; end = raw.length; }
            Arrays.fill(raw, 0, start, (byte) random.nextInt());
            Arrays.fill(raw, end, raw.length, trial == 0 ? 0 : (byte) random.nextInt());
            DataLayer layer = DataLayer.fromStorage(raw.clone());
            if (layer.isEmpty() || layer.isDefinitelyHomogenous() || layer.isDefinitelyFilledWith(0))
                throw new AssertionError("explicit layer must use data mask");
            int stored = ((byte[]) field.get(layer)).length;
            if (end - start <= 1024 && stored > 1024) throw new AssertionError("untrimmed light");
            for (int i = 0; i < 4096; i++) {
                int expected = raw[i >> 1] >> (4 * (i & 1)) & 15;
                if (layer.get(i & 15, i >>> 8, i >>> 4 & 15) != expected) throw new AssertionError("light " + i);
            }
            byte[] packet = layer.copyData();
            var snapshot = layer.copy();
            if (!Arrays.equals(raw, packet) || !Arrays.equals(raw, snapshot.getData())
                    || ((byte[]) field.get(layer)).length != stored) throw new AssertionError("destructive snapshot");
            packet[0]++;
            snapshot.getData()[1]++;
            if (!Arrays.equals(raw, layer.copyData())) throw new AssertionError("aliased light");
            if (trial % 3 == 0) {
                layer.fill(7);
                if (!layer.isDefinitelyFilledWith(7) || layer.get(0, 1, 2) != 7) throw new AssertionError("fill");
            } else {
                layer.set(1, 0, 0, 5);
                raw[0] = (byte) ((raw[0] & 15) | 80);
                if (!Arrays.equals(raw, layer.getData())) throw new AssertionError("edit after load");
                layer.getData()[0] = 9;
                if (layer.get(0, 0, 0) != 9) throw new AssertionError("writable array");
            }
        }
    }

    private static void checkSkyLight() {
        byte[] full = new byte[DataLayer.SIZE];
        Arrays.fill(full, (byte) 0xff);
        DataLayer layer = FastChunkDeserializer.readSkyLight(full);
        if (!layer.isDefinitelyFilledWith(15) || layer.isEmpty()) throw new AssertionError("Full sky");
        DataLayer copy = layer.copy();
        layer.set(15, 15, 15, 3);
        if (layer.get(15, 15, 15) != 3 || layer.get(14, 15, 15) != 15
                || copy.get(15, 15, 15) != 15 || !Arrays.equals(copy.getData(), full))
            throw new AssertionError("Skylight materialization corrupted the original");
        if (FastChunkDeserializer.readSkyLight(new byte[DataLayer.SIZE]).isEmpty())
            throw new AssertionError("Explicit zero array became an empty packet mask");
        for (int i = 0; i < 4096; ++i) {
            byte[] mixed = full.clone();
            mixed[i >>> 1] ^= (byte) (1 << (4 * (i & 1)));
            DataLayer decoded = FastChunkDeserializer.readSkyLight(mixed);
            if (decoded.isDefinitelyHomogenous() || decoded.get(i & 15, i >>> 8, i >>> 4 & 15) != 14
                    || !Arrays.equals(mixed, decoded.getData())) throw new AssertionError("Lost sky cell " + i);
        }
        for (int n : new int[]{0, 2047, 2049}) {
            try {
                FastChunkDeserializer.readSkyLight(Arrays.copyOf(full, n));
                throw new AssertionError("Accepted malformed sky layer " + n);
            } catch (IllegalArgumentException expected) {
                // Same length validation as the regular DataLayer constructor.
            }
        }
    }

    private static <T> int checkTicks(Registry<T> registry) {
        var codec = SavedTick.codec(registry.byNameCodec()).listOf();
        List<SavedTick<T>> ticks = new ArrayList<>();
        Random rng = new Random(71);
        for (T type : registry) {
            for (TickPriority priority : TickPriority.values()) {
                var pos = new BlockPos(rng.nextInt(), rng.nextInt(), rng.nextInt());
                ticks.add(new SavedTick<>(type, pos, rng.nextInt(), priority));
            }
        }
        for (int size : new int[]{0, 1, ticks.size()}) {
            var slice = ticks.subList(0, size);
            CompoundTag expected = new CompoundTag(), actual = new CompoundTag();
            expected.store("ticks", codec, slice);
            SerializableChunkData.saveTickList(actual, "ticks", slice, registry, codec);
            if (!actual.equals(expected) || !actual.read("ticks", codec).orElseThrow().equals(slice)) {
                throw new AssertionError("Tick codec mismatch " + registry.key());
            }
        }
        return ticks.size();
    }

    private static void checkStream(CompoundTag tag) throws Exception {
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(expected));
        byte[] record = RegionFile.tryCompressChunk(tag);
        if (record == null || ByteBuffer.wrap(record).getInt() != record.length - 4 || record[4] != 2) {
            throw new AssertionError("Wrong Anvil header");
        }
        try (var in = new InflaterInputStream(new ByteArrayInputStream(record, 5, record.length - 5))) {
            if (!Arrays.equals(expected.toByteArray(), in.readAllBytes())) throw new AssertionError("NBT changed");
        }
    }

    private static void checkScratchRetentionAndFallback(boolean expectNative) throws Exception {
        // Verify on a fresh worker thread that native-eligible records keep lazy fastWriter unallocated until needed.
        if (expectNative) {
            Throwable[] workerErr = new Throwable[1];
            Thread fresh = new Thread(() -> {
                try {
                    CompoundTag small = new CompoundTag();
                    small.putByteArray("small", new byte[1024]);
                    checkStream(small);
                    var sf = RegionFile.class.getDeclaredField("WRITE_SCRATCH");
                    sf.setAccessible(true);
                    Object ws = ((net.minecraft.util.IdleScratch<?>) sf.get(null)).get();
                    var ff = ws.getClass().getDeclaredField("fastWriter");
                    ff.setAccessible(true);
                    var df = ws.getClass().getDeclaredField("deflater");
                    df.setAccessible(true);
                    if (ff.get(ws) != null || df.get(ws) != null) {
                        throw new AssertionError("Native-eligible chunk bypassed libdeflate into fast/JDK writer");
                    }
                } catch (Throwable t) {
                    workerErr[0] = t;
                }
            });
            fresh.start();
            fresh.join();
            if (workerErr[0] != null) throw new AssertionError(workerErr[0]);
        }

        // Compress a 2 MiB chunk followed by a 1 KiB chunk, then verify WriteScratch does not retain >256 KiB buffers.
        CompoundTag huge = new CompoundTag();
        huge.putByteArray("big", new byte[2 * 1024 * 1024]);
        checkStream(huge);
        CompoundTag small = new CompoundTag();
        small.putByteArray("small", new byte[1024]);
        checkStream(small);

        var scratchField = RegionFile.class.getDeclaredField("WRITE_SCRATCH");
        scratchField.setAccessible(true);
        var idleScratch = (net.minecraft.util.IdleScratch<?>) scratchField.get(null);
        Object ws = idleScratch.get();

        var outBufField = ws.getClass().getDeclaredField("outBuf");
        outBufField.setAccessible(true);
        byte[] outBuf = (byte[]) outBufField.get(ws);
        if (outBuf.length > 256 * 1024) {
            throw new AssertionError("WriteScratch retained oversized outBuf: " + outBuf.length);
        }

        var nbtOutField = ws.getClass().getDeclaredField("nbtOut");
        nbtOutField.setAccessible(true);
        Object nbtOut = nbtOutField.get(ws);
        var backingField = nbtOut.getClass().getDeclaredField("buf");
        backingField.setAccessible(true);
        byte[] nbtBuf = (byte[]) backingField.get(nbtOut);
        if (nbtBuf.length > 256 * 1024) {
            throw new AssertionError("WriteScratch retained oversized nbtOut buffer: " + nbtBuf.length);
        }

        // L1: Verify Native -> Fast -> JDK priority (2 MiB chunk exceeded native 128 KiB cap, so FastDeflater handled it without allocating JDK Deflater)
        if (net.minecraft.util.FastDeflater.isEnabled()) {
            var fastField = ws.getClass().getDeclaredField("fastWriter");
            fastField.setAccessible(true);
            var defField = ws.getClass().getDeclaredField("deflater");
            defField.setAccessible(true);
            if (fastField.get(ws) == null) {
                throw new AssertionError("Expected lazy FastDeflater to activate (expectNative=" + expectNative + ")");
            }
            if (defField.get(ws) != null) {
                throw new AssertionError("JDK Deflater unexpectedly allocated when FastDeflater was eligible");
            }
        }

        // M1 (JDK fallback): Exceed FastDeflater.MAX_INPUT_SIZE (16 MiB + 1) with >300 KiB incompressible bytes
        // so compressJdk's output buffer exceeds MAX_RETAINED_SCRATCH, then round-trip verify and confirm
        // outBuf, nbtOut, and Deflater input reference are all released.
        byte[] overBytes = new byte[net.minecraft.util.FastDeflater.MAX_INPUT_SIZE + 1];
        Random rng = new Random(9911);
        byte[] incompressiblePrefix = new byte[320 * 1024];
        rng.nextBytes(incompressiblePrefix);
        System.arraycopy(incompressiblePrefix, 0, overBytes, 0, incompressiblePrefix.length);
        CompoundTag overFast = new CompoundTag();
        overFast.putByteArray("huge", overBytes);
        checkStream(overFast);
        checkStream(small);
        if (((byte[]) outBufField.get(ws)).length > 256 * 1024) {
            throw new AssertionError("WriteScratch retained oversized outBuf after JDK fallback");
        }
        if (((byte[]) backingField.get(nbtOut)).length > 256 * 1024) {
            throw new AssertionError("WriteScratch retained oversized nbtOut after JDK fallback");
        }
        var defField = ws.getClass().getDeclaredField("deflater");
        defField.setAccessible(true);
        java.util.zip.Deflater jdkDef = (java.util.zip.Deflater) defField.get(ws);
        if (jdkDef == null || jdkDef.getBytesRead() != 0L || !jdkDef.needsInput()) {
            throw new AssertionError("JDK Deflater was not reset after fallback compression");
        }
    }
}
