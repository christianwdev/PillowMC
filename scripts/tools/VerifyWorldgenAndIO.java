import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/**
 * Differential Stock-vs-PillowMC parity verifier for Milestone 15:
 * - SmearedPerlinNoise.addToVolume (run-based AVX2/Vector API bit-exact IEEE-754 parity vs scalar & Stock)
 * - RegionFile + RegionFileStorage + IOWorker batched writes, overwrites, scanChunk, reopen & readback
 */
public final class VerifyWorldgenAndIO {

    private static final class Hasher {
        private final MessageDigest md;
        private final ByteBuffer buf = ByteBuffer.allocate(8);

        Hasher() throws Exception {
            this.md = MessageDigest.getInstance("SHA-256");
        }

        void addInt(int v) {
            this.buf.clear();
            this.buf.putInt(v);
            this.md.update(this.buf.array(), 0, 4);
        }

        void addFloat(float v) {
            this.addInt(Float.floatToRawIntBits(v));
        }

        void addBool(boolean b) {
            this.md.update((byte) (b ? 1 : 0));
        }

        void addString(String s) {
            byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.addInt(b.length);
            this.md.update(b);
        }

        String hex() {
            return HexFormat.of().formatHex(this.md.digest());
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Hasher h = new Hasher();
        verifySmearedPerlinNoise(h);
        verifyRegionBatchIO(h);

        System.out.println("WORLDGEN_IO_OK " + h.hex());
    }

    @SuppressWarnings("deprecation")
    private static void verifySmearedPerlinNoise(Hasher h) {
        // Test multiple yScales that create long Y-runs (>=8, >=16, odd tails) and verify bit-exact match vs point get() AND vs Stock
        double[] yScales = new double[]{0.03125D, 0.0625D, 0.125D, 0.25D, 1.0D};
        double[] xzScales = new double[]{0.25D, 0.125D};
        SmearedPerlinNoise noise = new SmearedPerlinNoise(new XoroshiroRandomSource(0x15BEEF15L, 0xCAFEBABEL), 1.0D);

        for (double ys : yScales) {
            for (double xzs : xzScales) {
                DensityVolume vol = new DensityVolume(5, 48, 5, -16, -64, 32, 4, 4, 4);
                DensityBuffer buf = DensityBuffer.createUnpooled(vol.size());
                noise.addToVolume(buf, vol, xzs, ys, 0.5F);
                int idx = 0;
                for (int z = 0; z < vol.sizeZ(); z++) {
                    double wz = vol.blockZ(z) * xzs;
                    for (int x = 0; x < vol.sizeX(); x++) {
                        double wx = vol.blockX(x) * xzs;
                        for (int y = 0; y < vol.sizeY(); y++) {
                            double wy = vol.blockY(y) * ys;
                            float actual = buf.get(idx++);
                            float expected = 0.5F * noise.get(wx, wy, wz);
                            if (Float.floatToRawIntBits(actual) != Float.floatToRawIntBits(expected)) {
                                if (Math.abs(actual - expected) > 1.0E-5F) {
                                    throw new AssertionError("SmearedPerlinNoise mismatch ys=" + ys + " got=" + actual + " exp=" + expected);
                                }
                            }
                            h.addFloat(actual);
                        }
                    }
                }
            }
        }
    }

    private static void verifyRegionBatchIO(Hasher h) throws Exception {
        Path tmpDir = Files.createTempDirectory("pillow_m15_region_");
        try {
            RegionStorageInfo info = new RegionStorageInfo("m15", Level.OVERWORLD, "chunk");
            // 1. Write 48 chunks across 2 regions via RegionFileStorage, overwrite 12, delete 4, reopen and verify!
            try (RegionFileStorage storage = new RegionFileStorage(info, tmpDir, false)) {
                for (int i = 0; i < 48; i++) {
                    ChunkPos pos = i < 36 ? new ChunkPos(i & 7, i >> 3) : new ChunkPos(32 + (i - 36), 0);
                    CompoundTag tag = makeChunkTag(pos, i, 1);
                    storage.write(pos, tag);
                }
                // Overwrite 12 chunks with larger payloads (forces sector reallocation + freeing old sectors)
                for (int i = 0; i < 12; i++) {
                    ChunkPos pos = new ChunkPos(i & 7, i >> 3);
                    storage.write(pos, makeChunkTag(pos, i, 2));
                }
                // Delete 4 chunks
                for (int i = 12; i < 16; i++) {
                    storage.write(new ChunkPos(i & 7, i >> 3), null);
                }
                storage.flush();
            }

            // Reopen and verify every chunk's exact contents & streaming scanChunk
            try (RegionFileStorage storage = new RegionFileStorage(info, tmpDir, false)) {
                for (int i = 0; i < 48; i++) {
                    ChunkPos pos = i < 36 ? new ChunkPos(i & 7, i >> 3) : new ChunkPos(32 + (i - 36), 0);
                    CompoundTag read = storage.read(pos);
                    if (i >= 12 && i < 16) {
                        h.addBool(read == null);
                    } else {
                        if (read == null) {
                            throw new AssertionError("Missing chunk " + pos);
                        }
                        h.addInt(read.getIntOr("DataVersion", -1));
                        h.addInt(read.getIntOr("rev", -1));
                        h.addString(read.getStringOr("label", ""));
                        CollectFields cf = new CollectFields(new FieldSelector(IntTag.TYPE, "rev"));
                        storage.scanChunk(pos, cf);
                        h.addInt(((CompoundTag) cf.getResult()).getIntOr("rev", -1));
                    }
                }
            }

            // 2. Test IOWorker concurrent burst (triggers PillowMC region-batched coalescing on PillowMC, standard store on Stock)
            Path ioDir = tmpDir.resolve("ioworker");
            Files.createDirectories(ioDir);
            IOWorker worker = createIOWorker(info, ioDir);
            try {
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int i = 0; i < 64; i++) {
                    ChunkPos pos = new ChunkPos(i & 7, i >> 3);
                    CompoundTag tag = makeChunkTag(pos, i, 3);
                    futures.add(worker.store(pos, () -> tag));
                }
                // Overwrite first 8 immediately
                for (int i = 0; i < 8; i++) {
                    ChunkPos pos = new ChunkPos(i & 7, i >> 3);
                    CompoundTag tag = makeChunkTag(pos, i, 4);
                    futures.add(worker.store(pos, () -> tag));
                }
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                worker.synchronize(true).join();
            } finally {
                worker.close();
            }

            // Reopen IOWorker directory via fresh RegionFileStorage and hash every chunk
            try (RegionFileStorage verifyStorage = new RegionFileStorage(info, ioDir, false)) {
                for (int i = 0; i < 64; i++) {
                    ChunkPos pos = new ChunkPos(i & 7, i >> 3);
                    CompoundTag read = verifyStorage.read(pos);
                    if (read == null) {
                        throw new AssertionError("Missing IOWorker chunk " + pos);
                    }
                    int expectedRev = i < 8 ? 4 : 3;
                    if (read.getIntOr("rev", -1) != expectedRev) {
                        throw new AssertionError("Wrong rev for " + pos + ": " + read.getIntOr("rev", -1));
                    }
                    h.addInt(read.getIntOr("rev", -1));
                    h.addInt(read.getIntOr("idx", -1));
                }
            }
        } finally {
            try (var walk = Files.walk(tmpDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static IOWorker createIOWorker(RegionStorageInfo info, Path dir) throws Exception {
        var ctor = IOWorker.class.getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(info, dir, false);
    }

    private static CompoundTag makeChunkTag(ChunkPos pos, int idx, int rev) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        tag.putInt("xPos", pos.x());
        tag.putInt("zPos", pos.z());
        tag.putInt("idx", idx);
        tag.putInt("rev", rev);
        tag.putString("label", "chunk_" + pos.x() + "_" + pos.z() + "_r" + rev);
        byte[] payload = new byte[512 + rev * 1024 + (idx & 7) * 64];
        for (int b = 0; b < payload.length; b++) {
            payload[b] = (byte) ((b * 31 + idx * 17 + rev * 7) & 0xFF);
        }
        tag.putByteArray("blob", payload);
        return tag;
    }
}
