import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.zip.InflaterInputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

/** Validate the benchmark's default zlib Anvil files independently of the running chunk cache. */
public class VerifyPregen {
    public static void main(String[] args) throws IOException {
        boolean portable = args.length == 6 && args[5].equals("--portable");
        if (args.length != 5 && !portable) {
            throw new IllegalArgumentException("Expected regionDir minX minZ maxX maxZ [--portable]");
        }
        Path region = Path.of(args[0]);
        int minX = Integer.parseInt(args[1]), minZ = Integer.parseInt(args[2]);
        int maxX = Integer.parseInt(args[3]), maxZ = Integer.parseInt(args[4]);
        if (maxX < minX || maxZ < minZ) throw new IllegalArgumentException("Empty region");
        int verified = 0;
        long sectors = 0;
        for (int rz = minZ >> 5; rz <= maxZ >> 5; rz++) {
            for (int rx = minX >> 5; rx <= maxX >> 5; rx++) {
                Path path = region.resolve("r." + rx + "." + rz + ".mca");
                try (var file = new RandomAccessFile(path.toFile(), "r")) {
                    for (int z = Math.max(minZ, rz * 32); z <= Math.min(maxZ, rz * 32 + 31); z++) {
                        for (int x = Math.max(minX, rx * 32); x <= Math.min(maxX, rx * 32 + 31); x++) {
                            sectors += verify(file, x, z, portable);
                            verified++;
                        }
                    }
                }
            }
        }
        System.out.println("Verified " + verified + " FULL chunks in " + sectors + " Anvil sectors");
    }

    private static int verify(RandomAccessFile file, int x, int z, boolean portable) throws IOException {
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
            String status = tag.getStringOr("Status", "<missing>");
            if (!"minecraft:full".equals(status)) {
                throw new IOException("Incomplete chunk at " + x + "," + z + " with status " + status);
            }
            verifySections(tag, x, z, portable);
        }
        return count;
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
