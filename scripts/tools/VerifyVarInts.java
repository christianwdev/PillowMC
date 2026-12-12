import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.ByteOrder;
import java.util.Random;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;

public final class VerifyVarInts {
    private static long checked;

    // Independent unsigned division oracle, including Minecraft's five-byte negative values.
    private static int reference(int value, byte[] bytes) {
        long remaining = Integer.toUnsignedLong(value);
        int n = 0;
        do {
            int low = (int) (remaining % 128);
            remaining /= 128;
            bytes[n++] = (byte) (remaining == 0 ? low : low + 128);
        } while (remaining != 0);
        return n;
    }

    private static void check(ByteBuf out, int value, byte[] bytes) {
        int n = reference(value, bytes);
        out.clear().writeByte(77);
        int start = out.writerIndex();
        if (VarInt.write(out, value) != out || out.readerIndex() != 0 || out.writerIndex() != start + n
                || out.getByte(0) != 77 || VarInt.getByteSize(value) != n) throw new AssertionError("Framing " + value);
        for (int i = 0; i < n; i++) if (out.getByte(start + i) != bytes[i]) throw new AssertionError("Byte " + i + " of " + value);
        out.readerIndex(start);
        if (VarInt.read(out) != value || out.isReadable()) throw new AssertionError("Round trip " + value);
        checked++;
    }

    private static void suite(ByteBuf out) {
        try {
            var random = new Random(547);
            var bytes = new byte[5];
            for (int i = 0; i < 65536; i++) check(out, i, bytes);
            for (int bit = 7; bit <= 28; bit += 7) {
                for (int offset = -2; offset <= 2; offset++) check(out, (1 << bit) + offset, bytes);
            }
            for (int i : new int[]{-1, -128, Integer.MIN_VALUE, Integer.MAX_VALUE}) check(out, i, bytes);
            for (int i = 0; i < 100000; i++) check(out, random.nextInt(), bytes);
        } finally {
            out.release();
        }
    }

    public static void main(String[] args) {
        suite(Unpooled.buffer(0));
        suite(Unpooled.directBuffer(0));
        suite(Unpooled.buffer(16).order(ByteOrder.LITTLE_ENDIAN));
        suite(new FriendlyByteBuf(Unpooled.buffer(32).slice(7, 19)));
        suite(Unpooled.compositeBuffer().addComponents(false, Unpooled.buffer(2).writeZero(2), Unpooled.buffer(14).writeZero(14)));
        for (int value : new int[]{1, 128, 16384, 2097152, -1}) {
            byte[] bytes = new byte[5];
            int n = reference(value, bytes);
            for (int cap = 0; cap < n; cap++) {
                ByteBuf out = Unpooled.buffer(cap + 1, cap + 1).writeByte(0);
                try {
                    VarInt.write(out, value);
                    throw new AssertionError("Exceeded capacity");
                } catch (IndexOutOfBoundsException expected) {
                    if (out.writerIndex() != cap + 1) throw new AssertionError("Partial write size");
                    for (int i = 0; i < cap; i++) if (out.getByte(i + 1) != bytes[i]) throw new AssertionError("Partial write");
                } finally {
                    out.release();
                }
            }
        }
        System.out.println("Verified " + checked + " VarInts across five buffer types and 15 partial writes");
    }
}
