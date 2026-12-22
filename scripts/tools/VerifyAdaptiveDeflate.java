package net.minecraft.world.level.chunk.storage;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.Deflater;
import java.util.zip.InflaterInputStream;
import net.minecraft.nbt.NbtIo;

/** Replay identical saved NBT through all three native configurations. */
public final class VerifyAdaptiveDeflate {
    private static final int HEADER = 5;
    private static final int SECTOR = 4096;

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("regionDir minX minZ maxX maxZ (inclusive chunk bounds)");
        for (int payload = 1; payload <= 131072; payload++) {
            int bytes = payload + HEADER;
            int previousBoundary = bytes / SECTOR * SECTOR;
            boolean expected = previousBoundary > 0 && bytes > previousBoundary
                    && (bytes - previousBoundary) * 16 <= bytes;
            if (ChunkDeflater.shouldRetry(payload) != expected) throw new AssertionError("Boundary error at " + bytes);
        }
        System.setProperty("pillowmc.adaptiveDeflate", "true");
        ChunkDeflater adaptive = ChunkDeflater.create(Deflater.DEFAULT_COMPRESSION);
        ChunkDeflater fast = ChunkDeflater.create(4);
        ChunkDeflater compact = ChunkDeflater.create(6);
        if (adaptive == null || fast == null || compact == null) throw new AssertionError("Native compressor unavailable");
        Path dir = Path.of(args[0]);
        int x0 = Integer.parseInt(args[1]), z0 = Integer.parseInt(args[2]);
        int x1 = Integer.parseInt(args[3]), z1 = Integer.parseInt(args[4]);
        if (x1 < x0 || z1 < z0) throw new IllegalArgumentException("Empty selection");
        long original = 0, candidate = 0;
        int records = 0, retries = 0, saved = 0, fallback = 0;
        for (int rz = z0 >> 5; rz <= z1 >> 5; ++rz) {
            for (int rx = x0 >> 5; rx <= x1 >> 5; ++rx) {
                try (var file = new RandomAccessFile(dir.resolve("r." + rx + "." + rz + ".mca").toFile(), "r")) {
                    for (int z = Math.max(z0, rz * 32); z <= Math.min(z1, rz * 32 + 31); ++z) {
                        for (int x = Math.max(x0, rx * 32); x <= Math.min(x1, rx * 32 + 31); ++x) {
                            file.seek(4L * ((x & 31) + (z & 31) * 32));
                            int entry = file.readInt();
                            int count = entry & 255;
                            if ((entry >>> 8) < 2 || count == 0) throw new AssertionError("Missing chunk");
                            file.seek((long) (entry >>> 8) * SECTOR);
                            int size = file.readInt() - 1;
                            if (size < 1 || size + HEADER > count * SECTOR || file.readUnsignedByte() != 2) {
                                throw new AssertionError("Invalid zlib record");
                            }
                            byte[] payload = new byte[size];
                            file.readFully(payload);
                            byte[] raw = inflate(payload, 0);
                            try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
                                var tag = NbtIo.read(in);
                                if (tag.getIntOr("xPos", ~x) != x || tag.getIntOr("zPos", ~z) != z
                                        || !"minecraft:full".equals(tag.getString("status").orElseGet(() -> tag.getStringOr("Status", ""))) || in.read() != -1) {
                                    throw new AssertionError("Unexpected NBT at " + x + "," + z);
                                }
                            }
                            original += count;
                            records++;
                            byte[] first = fast.compress(raw, raw.length);
                            byte[] result = adaptive.compress(raw, raw.length);
                            if (first == null) {
                                if (result != null) throw new AssertionError("Expected JDK fallback");
                                fallback++;
                                candidate += count;
                                continue;
                            }
                            byte[] expected = first;
                            if (ChunkDeflater.shouldRetry(first.length - HEADER)) {
                                retries++;
                                byte[] second = compact.compress(raw, raw.length);
                                if (second != null && second.length < first.length) expected = second;
                            }
                            if (!Arrays.equals(expected, result) || !Arrays.equals(raw, inflate(result, HEADER))) {
                                throw new AssertionError("Compression mismatch at " + x + "," + z);
                            }
                            int sectors = Math.ceilDiv(result.length, SECTOR);
                            candidate += sectors;
                            saved += Math.ceilDiv(first.length, SECTOR) - sectors;
                        }
                    }
                }
            }
        }
        System.out.printf("records=%d original=%d adaptive=%d retries=%d savedVsFast=%d fallback=%d%n",
                records, original, candidate, retries, saved, fallback);
    }

    private static byte[] inflate(byte[] bytes, int offset) throws Exception {
        try (var in = new InflaterInputStream(new ByteArrayInputStream(bytes, offset, bytes.length - offset))) {
            return in.readAllBytes();
        }
    }
}
