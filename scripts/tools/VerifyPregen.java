import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.InflaterInputStream;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** Validate the benchmark's default zlib Anvil files independently of the running chunk cache. */
public class VerifyPregen {
    public static void main(String[] args) throws IOException {
        if (args.length == 3 && args[1].equals("--view")) {
            verifyView(Path.of(args[0]), Path.of(args[2]));
            return;
        }
        boolean heights = args.length == 6 && args[5].equals("--heights");
        boolean portable = args.length == 6 && args[5].equals("--portable");
        if (args.length != 5 && !portable && !heights) {
            throw new IllegalArgumentException("Expected regionDir minX minZ maxX maxZ [--portable|--heights]");
        }
        if (heights) {
            net.minecraft.SharedConstants.tryDetectVersion();
            net.minecraft.server.Bootstrap.bootStrap();
            // Motion-blocking predicates depend on vanilla data pack tags.
            var registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
            try (var resources = new MultiPackResourceManager(PackType.SERVER_DATA,
                    List.of(vanillaPackResourcesCompat()))) {
                for (var tags : TagLoader.loadTagsForExistingRegistries(resources, registries)) tags.apply();
            }
        }
        try {
            verifyRegion(args, portable || heights, heights);
        } finally {
            if (heights) net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static net.minecraft.server.packs.PackResources vanillaPackResourcesCompat() {
        Object pack = ServerPacksSource.createVanillaPackSource();
        try {
            return (net.minecraft.server.packs.PackResources) pack.getClass().getMethod("fullResources").invoke(pack);
        } catch (NoSuchMethodException ignored) {
            return (net.minecraft.server.packs.PackResources) pack;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    // A stable client view can still be followed by a failed final save. Read the actual
    // records after shutdown, before any server can regenerate a missing chunk.
    private static void verifyView(Path region, Path positions) throws IOException {
        var seen = new java.util.HashSet<String>();
        for (String line : java.nio.file.Files.readAllLines(positions)) {
            String[] pair = line.split(",", -1);
            if (pair.length != 2 || !seen.add(line)) throw new IOException("Invalid view position " + line);
            int x = Integer.parseInt(pair[0]), z = Integer.parseInt(pair[1]);
            Path path = region.resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
            try (var file = new RandomAccessFile(path.toFile(), "r")) {
                verify(file, x, z, true, false);
            }
        }
        if (seen.isEmpty()) throw new IOException("Empty client view");
        System.out.println("Verified " + seen.size() + " FULL chunks after flight");
    }

    private static void verifyRegion(String[] args, boolean portable, boolean heights) throws IOException {
        Path region = Path.of(args[0]);
        int minX = Integer.parseInt(args[1]), minZ = Integer.parseInt(args[2]);
        int maxX = Integer.parseInt(args[3]), maxZ = Integer.parseInt(args[4]);
        if (maxX < minX || maxZ < minZ) throw new IllegalArgumentException("Empty region");
        int verified = 0;
        long sectors = 0;
        long fileBytes = 0;
        int regionFiles = 0;
        for (int rz = minZ >> 5; rz <= maxZ >> 5; rz++) {
            for (int rx = minX >> 5; rx <= maxX >> 5; rx++) {
                Path path = region.resolve("r." + rx + "." + rz + ".mca");
                try (var file = new RandomAccessFile(path.toFile(), "r")) {
                    fileBytes += file.length();
                    regionFiles++;
                    for (int z = Math.max(minZ, rz * 32); z <= Math.min(maxZ, rz * 32 + 31); z++) {
                        for (int x = Math.max(minX, rx * 32); x <= Math.min(maxX, rx * 32 + 31); x++) {
                            sectors += verify(file, x, z, portable, heights);
                            verified++;
                        }
                    }
                }
            }
        }
        long headerBytes = regionFiles * 8192L;
        long allocatedBytes = sectors * 4096L;
        long slackBytes = Math.max(0L, fileBytes - headerBytes - allocatedBytes);
        System.out.println("Verified " + verified + " FULL chunks in " + sectors + " Anvil sectors"
                + " (diskBytes=" + fileBytes + " allocatedBytes=" + allocatedBytes + " slackBytes=" + slackBytes + ")");
        if (heights) System.out.println("Verified all saved heightmaps for " + verified + " chunks");
    }

    private static int verify(RandomAccessFile file, int x, int z, boolean portable, boolean heights) throws IOException {
        file.seek(4L * ((x & 31) + (z & 31) * 32));
        int entry = file.readInt();
        int sector = entry >>> 8, count = entry & 255;
        if (sector < 2 || count == 0) throw new IOException("Missing chunk " + x + "," + z);
        file.seek(4096L * sector);
        int length = file.readInt();
        if (length <= 1 || length > 4096 * count - 4 || file.readUnsignedByte() != 2) {
            throw new IOException("Invalid or non-zlib chunk " + x + "," + z);
        }
        byte[] payload = new byte[length - 1];
        file.readFully(payload);
        try (var in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(payload)))) {
            CompoundTag tag = NbtIo.read(in);
            if (in.read() != -1) throw new IOException("Trailing NBT data at " + x + "," + z);
            int actualX = tag.getIntOr("xPos", Integer.MIN_VALUE);
            int actualZ = tag.getIntOr("zPos", Integer.MIN_VALUE);
            if (actualX != x || actualZ != z) {
                throw new IOException("Expected chunk " + x + "," + z + ", found " + actualX + "," + actualZ);
            }
            String status = tag.getString("status").orElseGet(() -> tag.getStringOr("Status", "<missing>"));
            if (!"minecraft:full".equals(status)) {
                throw new IOException("Incomplete chunk at " + x + "," + z + " with status " + status);
            }
            verifySections(tag, x, z, portable);
            if (heights) verifyHeights(tag, x, z);
        }
        return count;
    }

    // Use stock predicates on the persisted palette. Reconstruct all four maps
    // from the blocks without invoking the candidate's heightmap implementation.
    private static void verifyHeights(CompoundTag chunk, int x, int z) throws IOException {
        int[] flags = new int[384 * 256];
        var types = Heightmap.Types.values();
        for (var entry : chunk.getListOrEmpty("sections")) {
            CompoundTag section = (CompoundTag) entry;
            if (!section.contains("block_states")) continue;
            int offset = (section.getByteOr("Y", Byte.MIN_VALUE) + 4) * 4096;
            var states = section.getCompoundOrEmpty("block_states");
            var palette = states.getListOrEmpty("palette");
            int[] lookup = new int[palette.size()];
            for (int i = 0; i < lookup.length; i++) {
                var state = BlockState.CODEC.parse(NbtOps.INSTANCE, palette.get(i)).getOrThrow();
                for (var type : types) {
                    if (type.keepAfterWorldgen() && type.isOpaque().test(state)) lookup[i] |= 1 << type.ordinal();
                }
            }
            int bits = Math.max(4, Integer.SIZE - Integer.numberOfLeadingZeros(lookup.length - 1));
            int perWord = 64 / bits;
            long[] words = states.getLongArray("data").orElse(null);
            for (int i = 0; i < 4096; i++) {
                int id = words == null ? 0 : (int) (words[i / perWord] >>> (i % perWord * bits)) & ((1 << bits) - 1);
                flags[offset + i] = lookup[id];
            }
        }
        var maps = chunk.getCompoundOrEmpty("Heightmaps");
        for (var type : types) {
            if (!type.keepAfterWorldgen()) continue;
            long[] words = maps.getLongArray(type.getSerializationKey()).orElseThrow();
            if (words.length != 37) throw new IOException("Invalid " + type + " at " + x + "," + z);
            for (int column = 0; column < 256; column++) {
                int expected = 384;
                while (expected > 0 && (flags[(expected - 1) * 256 + column] & (1 << type.ordinal())) == 0) expected--;
                int actual = (int) (words[column / 7] >>> (column % 7 * 9)) & 511;
                if (expected != actual) throw new IOException(type + " at block " + (16*x + column%16) + ","
                        + (16*z + column/16) + " expected " + (expected-64) + " got " + (actual-64));
            }
        }
    }

    // This benchmark generates a fresh default Overworld. Its 24 sections span
    // Y=-4..19, with optional light-only entries just outside the build range.
    private static void verifySections(CompoundTag chunk, int x, int z, boolean portable) throws IOException {
        ListTag sections = chunk.getListOrEmpty("sections");
        int seen = 0;
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag section = sections.getCompoundOrEmpty(i);
            int y = section.getByteOr("Y", Byte.MIN_VALUE);
            if ((y == -5 || y == 20) && !section.contains("block_states")) continue;
            if (y < -4 || y > 19 || (seen & (1 << (y + 4))) != 0) {
                throw new IOException("Invalid or duplicate section at " + x + "," + y + "," + z);
            }
            seen |= 1 << (y + 4);
            if (!validBlockStates(section.getCompoundOrEmpty("block_states"), portable)) {
                throw new IOException("Invalid block palette or packed data at " + x + "," + y + "," + z);
            }
        }
        if (seen != 0xffffff) throw new IOException("Missing section at " + x + "," + z);
    }

    // Spigot's packer adds entries on first use in storage order. Other
    // writers may order their palettes differently or retain unused states.
    private static boolean validBlockStates(CompoundTag states, boolean portable) {
        int count = states.getListOrEmpty("palette").size();
        if (count == 1) return !states.contains("data");
        if (count < 2 || count > 4096) return false;
        int bits = Math.max(4, Integer.SIZE - Integer.numberOfLeadingZeros(count - 1));
        int perWord = Long.SIZE / bits;
        int mask = (1 << bits) - 1;
        long[] words = states.getLongArray("data").orElse(null);
        if (words == null || words.length != Math.ceilDiv(4096, perWord)) return false;
        int nextId = 0;
        int remaining = 4096;
        for (long word : words) {
            int cells = Math.min(remaining, perWord);
            for (int i = 0; i < cells; ++i) {
                int id = (int) word & mask;
                if (id >= count || (!portable && id > nextId)) return false;
                if (id == nextId) nextId++;
                word >>>= bits;
            }
            if (word != 0) return false;
            remaining -= cells;
        }
        return portable || nextId == count;
    }
}
