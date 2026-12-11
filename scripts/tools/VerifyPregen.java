import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.zip.InflaterInputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

/** Validate the benchmark's default zlib Anvil files independently of the running chunk cache. */
public class VerifyPregen {
    public static void main(String[] args) throws IOException {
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
                            sectors += verify(file, x, z);
                            verified++;
                        }
                    }
                }
            }
        }
        System.out.println("Verified " + verified + " FULL chunks in " + sectors + " Anvil sectors");
    }

    private static int verify(RandomAccessFile file, int x, int z) throws IOException {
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
            if (in.read() != -1 || tag.getIntOr("xPos", Integer.MIN_VALUE) != x
                    || tag.getIntOr("zPos", Integer.MIN_VALUE) != z
                    || !"minecraft:full".equals(tag.getStringOr("Status", ""))) {
                throw new IOException("Invalid coordinates, trailing bytes or incomplete chunk at " + x + "," + z);
            }
        }
        return count;
    }
}
