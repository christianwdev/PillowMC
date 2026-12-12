package net.minecraft.world.level.chunk.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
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
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

/** Run once with default compression and once with the configured native writer. */
public final class VerifyChunkWrites {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            boolean expectNative = args.length == 1 && args[0].equals("native");
            if ((ChunkDeflater.create(6) != null) != expectNative) throw new AssertionError("Unexpected compressor");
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
            System.out.println("Verified " + count + " scheduled ticks and 12 zlib records, native=" + expectNative);
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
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
}
