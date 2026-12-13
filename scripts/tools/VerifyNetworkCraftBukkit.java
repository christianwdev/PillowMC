import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.Utf8String;
import net.minecraft.network.VarLong;
import net.minecraft.network.codec.IdDispatchCodec;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ClassInstanceMultiMap;
import org.bukkit.NamespacedKey;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry;
import org.bukkit.persistence.PersistentDataType;

/**
 * Differential Stock-vs-PillowMC parity verifier for Milestone 14:
 * - Utf8String.write / read (ASCII, multi-byte UTF-8, emojis, exact bounds, EncoderException, heap & direct ByteBuf)
 * - VarLong.getByteSize / write / read (1..10 byte boundaries, negatives, random longs)
 * - FriendlyByteBuf.writeFixedSizeLongArray / readFixedSizeLongArray / writeLongArray / readLongArray (heap, sliced offset, direct, truncated error)
 * - IdDispatchCodec identity & equals()-keyed lookup, unknown encode/decode errors
 * - ClassInstanceMultiMap lazy byClass materialization, add/remove/contains/find/illegal-class errors
 * - CraftPersistentDataContainer lazy map parity (empty, set, has, get, remove, copyTo, getRaw mutation, equals, hashCode, null args)
 */
public final class VerifyNetworkCraftBukkit {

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

        void addLong(long v) {
            this.buf.clear();
            this.buf.putLong(v);
            this.md.update(this.buf.array(), 0, 8);
        }

        void addBool(boolean b) {
            this.md.update((byte) (b ? 1 : 0));
        }

        void addBytes(byte[] b, int off, int len) {
            this.addInt(len);
            this.md.update(b, off, len);
        }

        void addString(String s) {
            byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.addBytes(b, 0, b.length);
        }

        String hex() {
            return HexFormat.of().formatHex(this.md.digest());
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Hasher h = new Hasher();
        verifyUtf8String(h);
        verifyVarLong(h);
        verifyFriendlyByteBufLongArrays(h);
        verifyIdDispatchCodec(h);
        verifyClassInstanceMultiMap(h);
        verifyPersistentDataContainer(h);

        System.out.println("NETWORK_CRAFTBUKKIT_OK " + h.hex());
    }

    private static void verifyUtf8String(Hasher h) {
        String[] samples = new String[]{
            "", "a", "hello world", "minecraft:overworld",
            "caf\u00e9 \u00fc\u00f6\u00e4", "\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8",
            "emoji \ud83d\ude80\ud83d\udd25\ud83c\udfae end",
            "\ud83d\u00e9", // H1: unpaired high surrogate followed by multi-byte UTF-8 char
            "x".repeat(200), "\u2603".repeat(90)
        };
        for (int mode = 0; mode < 3; mode++) { // 0=heap, 1=direct, 2=FriendlyByteBuf wrapping heap
            ByteBuf rawBuf = mode == 1 ? Unpooled.directBuffer(1024) : Unpooled.buffer(1024);
            ByteBuf buf = mode == 2 ? new FriendlyByteBuf(rawBuf) : rawBuf;
            try {
                for (String s : samples) {
                    buf.clear();
                    Utf8String.write(buf, s, 256);
                    byte[] raw = new byte[buf.readableBytes()];
                    buf.getBytes(buf.readerIndex(), raw);
                    h.addBytes(raw, 0, raw.length);
                    String decoded = Utf8String.read(buf, 256);
                    h.addString(decoded);
                    h.addInt(buf.readableBytes());
                }
                // M1: fixed-capacity 4-byte buffer must accept "abc" (1-byte length + 3 bytes = 4 bytes)
                ByteBuf tight = Unpooled.buffer(4, 4);
                try {
                    Utf8String.write(tight, "abc", 16);
                    h.addInt(tight.readableBytes());
                    h.addString(Utf8String.read(tight, 16));
                } finally {
                    tight.release();
                }
                // Non-String CharSequence
                buf.clear();
                Utf8String.write(buf, new StringBuilder("sb_test_\u00e9"), 32);
                h.addString(Utf8String.read(buf, 32));
                // Boundary & exception parity
                buf.clear();
                Utf8String.write(buf, "abcd", 4);
                h.addInt(buf.readableBytes());
                buf.clear();
                try {
                    Utf8String.write(buf, "abcde", 4);
                    h.addInt(0);
                } catch (EncoderException ex) {
                    h.addInt(1);
                    h.addInt(buf.readableBytes());
                }
                buf.clear();
                Utf8String.write(buf, "\ud83d\ude80", 2);
                h.addInt(buf.readableBytes());
            } finally {
                rawBuf.release();
            }
        }
    }

    private static void verifyVarLong(Hasher h) {
        long[] edge = new long[]{
            0L, 1L, 2L, 127L, 128L, 255L, 16383L, 16384L,
            (1L << 21) - 1, 1L << 21, (1L << 28) - 1, 1L << 28,
            (1L << 35) - 1, 1L << 35, (1L << 42) - 1, 1L << 42,
            (1L << 49) - 1, 1L << 49, (1L << 56) - 1, 1L << 56,
            (1L << 62), Long.MAX_VALUE, -1L, -2L, -128L, -129L, Long.MIN_VALUE
        };
        ByteBuf buf = Unpooled.buffer(32);
        try {
            for (long v : edge) {
                h.addInt(VarLong.getByteSize(v));
                buf.clear();
                VarLong.write(buf, v);
                h.addInt(buf.readableBytes());
                byte[] raw = new byte[buf.readableBytes()];
                buf.getBytes(0, raw);
                h.addBytes(raw, 0, raw.length);
                h.addLong(VarLong.read(buf));
            }
            Random rng = new Random(0xC0FFEE14L);
            for (int i = 0; i < 4000; i++) {
                long v = rng.nextLong() >>> (i % 63);
                if ((i & 3) == 0) v = -v;
                h.addInt(VarLong.getByteSize(v));
                buf.clear();
                VarLong.write(buf, v);
                h.addInt(buf.readableBytes());
                h.addLong(VarLong.read(buf));
            }
        } finally {
            buf.release();
        }
        // M2: verify little-endian VarLong byte parity
        @SuppressWarnings("deprecation")
        ByteBuf leBuf = Unpooled.buffer(32).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        try {
            for (long v : new long[]{0L, 128L, 16384L, 1L << 21, -1L}) {
                leBuf.clear();
                VarLong.write(leBuf, v);
                byte[] raw = new byte[leBuf.readableBytes()];
                leBuf.getBytes(0, raw);
                h.addBytes(raw, 0, raw.length);
                h.addLong(VarLong.read(leBuf));
            }
        } finally {
            leBuf.release();
        }
    }

    private static void verifyFriendlyByteBufLongArrays(Hasher h) {
        int[] lengths = new int[]{0, 1, 2, 7, 37, 256};
        Random rng = new Random(0xB14C14L);
        for (int mode = 0; mode < 3; mode++) { // 0=heap, 1=sliced heap (non-zero arrayOffset), 2=direct
            for (int len : lengths) {
                long[] data = new long[len];
                for (int i = 0; i < len; i++) data[i] = rng.nextLong();
                ByteBuf backing = mode == 2 ? Unpooled.directBuffer(4096) : Unpooled.buffer(4096);
                try {
                    ByteBuf target = backing;
                    if (mode == 1) {
                        backing.writeBytes(new byte[]{1, 2, 3, 4, 5});
                        target = backing.slice(5, 4000);
                        target.writerIndex(0);
                    }
                    FriendlyByteBuf fbuf = new FriendlyByteBuf(target);
                    fbuf.writeLongArray(data);
                    byte[] wire = new byte[target.readableBytes()];
                    target.getBytes(target.readerIndex(), wire);
                    h.addBytes(wire, 0, wire.length);
                    long[] readBack = fbuf.readLongArray();
                    h.addInt(readBack.length);
                    for (long v : readBack) h.addLong(v);
                } finally {
                    backing.release();
                }
            }
        }
        // Truncated readFixedSizeLongArray error parity
        ByteBuf trunc = Unpooled.buffer(16);
        try {
            trunc.writeLong(12345L);
            trunc.writeInt(99);
            try {
                FriendlyByteBuf.readFixedSizeLongArray(trunc, new long[2]);
                h.addInt(0);
            } catch (IndexOutOfBoundsException ex) {
                h.addInt(1);
                h.addInt(trunc.readerIndex());
            }
        } finally {
            trunc.release();
        }
        // M2: little-endian FriendlyByteBuf long array parity
        @SuppressWarnings("deprecation")
        ByteBuf leArr = Unpooled.buffer(64).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        try {
            long[] sample = new long[]{0x0102030405060708L, -1L, 42L};
            FriendlyByteBuf.writeFixedSizeLongArray(leArr, sample);
            byte[] wire = new byte[leArr.readableBytes()];
            leArr.getBytes(0, wire);
            h.addBytes(wire, 0, wire.length);
            long[] out = FriendlyByteBuf.readFixedSizeLongArray(leArr, new long[3]);
            for (long v : out) h.addLong(v);
        } finally {
            leArr.release();
        }
    }

    private static void verifyIdDispatchCodec(Hasher h) {
        StreamCodec<ByteBuf, String> strCodec = new StreamCodec<>() {
            @Override public String decode(ByteBuf b) { return Utf8String.read(b, 64); }
            @Override public void encode(ByteBuf b, String v) { Utf8String.write(b, v, 64); }
        };
        String k1 = "alpha";
        String k2 = "beta";
        String k3 = "gamma";
        IdDispatchCodec<ByteBuf, String, String> codec = IdDispatchCodec.<ByteBuf, String, String>builder(s -> s.split(":")[0])
            .add(k1, strCodec)
            .add(k2, strCodec)
            .add(k3, strCodec)
            .build();
        ByteBuf buf = Unpooled.buffer(256);
        try {
            // Test both identity keys and newly-allocated equal keys!
            String[] inputs = new String[]{"alpha:1", new String("beta") + ":2", "gamma:3"};
            for (String in : inputs) {
                buf.clear();
                codec.encode(buf, in);
                byte[] raw = new byte[buf.readableBytes()];
                buf.getBytes(0, raw);
                h.addBytes(raw, 0, raw.length);
                h.addString(codec.decode(buf));
            }
            // Unknown type encode error
            buf.clear();
            try {
                codec.encode(buf, "unknown:4");
                h.addInt(0);
            } catch (EncoderException ex) {
                h.addInt(1);
            }
            // Invalid id decode error
            buf.clear();
            buf.writeByte(99);
            try {
                codec.decode(buf);
                h.addInt(0);
            } catch (DecoderException ex) {
                h.addInt(1);
            }
        } finally {
            buf.release();
        }
    }

    private static void verifyClassInstanceMultiMap(Hasher h) {
        ClassInstanceMultiMap<Number> m = new ClassInstanceMultiMap<>(Number.class);
        Integer a = 10;
        Double b = 2.5;
        Integer c = 20;
        h.addBool(m.add(a));
        h.addBool(m.add(b));
        h.addBool(m.add(c));
        // Before any subclass query (lazy byClass == null on PillowMC)
        h.addInt(m.size());
        h.addBool(m.contains(a));
        h.addBool(m.contains(999));
        h.addInt(m.find(Number.class).size());
        try {
            m.contains("not_a_number");
            h.addInt(0);
        } catch (IllegalArgumentException ex) {
            h.addInt(1);
        }
        // Now trigger subclass lookup (materializes byClass)
        h.addInt(m.find(Integer.class).size());
        h.addInt(m.find(Double.class).size());
        h.addBool(m.remove(a));
        h.addBool(m.remove(a));
        h.addInt(m.find(Integer.class).size());
        h.addInt(m.find(Number.class).size());
        m.add(30);
        h.addInt(m.find(Integer.class).size());
        for (Number n : m) {
            h.addInt(n.intValue());
        }
    }

    private static void verifyPersistentDataContainer(Hasher h) {
        CraftPersistentDataTypeRegistry reg = new CraftPersistentDataTypeRegistry();
        CraftPersistentDataContainer empty1 = new CraftPersistentDataContainer(reg);
        CraftPersistentDataContainer empty2 = new CraftPersistentDataContainer(reg);
        NamespacedKey k1 = new NamespacedKey("pillow", "alpha");
        NamespacedKey k2 = new NamespacedKey("pillow", "beta");

        h.addBool(empty1.isEmpty());
        h.addBool(empty1.equals(empty2));
        h.addInt(empty1.hashCode());
        h.addBool(empty1.has(k1));
        h.addBool(empty1.has(k1, PersistentDataType.INTEGER));
        h.addBool(empty1.get(k1, PersistentDataType.INTEGER) == null);
        h.addInt(empty1.getKeys().size());
        h.addBool(empty1.toTagCompound().isEmpty());

        // Null argument checks on empty container
        try { empty1.has(null, PersistentDataType.INTEGER); h.addInt(0); } catch (IllegalArgumentException ex) { h.addInt(1); }
        try { empty1.remove(null); h.addInt(0); } catch (IllegalArgumentException ex) { h.addInt(1); }
        try { empty1.has((NamespacedKey) null); h.addInt(0); } catch (NullPointerException ex) { h.addInt(1); }

        empty1.set(k1, PersistentDataType.INTEGER, 42);
        h.addBool(!empty1.isEmpty());
        h.addBool(!empty1.equals(empty2));
        h.addInt(empty1.get(k1, PersistentDataType.INTEGER));
        h.addBool(empty1.has(k1));
        h.addBool(empty1.has(k1, PersistentDataType.INTEGER));
        h.addBool(!empty1.has(k1, PersistentDataType.STRING));

        empty1.copyTo(empty2, false);
        h.addBool(empty1.equals(empty2));
        h.addInt(empty1.hashCode() == empty2.hashCode() ? 1 : 0);

        empty2.set(k1, PersistentDataType.INTEGER, 99);
        empty1.copyTo(empty2, false); // keep 99
        h.addInt(empty2.get(k1, PersistentDataType.INTEGER));
        empty1.copyTo(empty2, true); // replace with 42
        h.addInt(empty2.get(k1, PersistentDataType.INTEGER));

        // Direct getRaw() mutation on fresh lazy container
        CraftPersistentDataContainer viaRaw = new CraftPersistentDataContainer(reg);
        viaRaw.getRaw().put(k2.toString(), IntTag.valueOf(77));
        h.addBool(!viaRaw.isEmpty());
        h.addInt(viaRaw.get(k2, PersistentDataType.INTEGER));

        // putAll(CompoundTag) + remove back to empty
        CompoundTag ct = new CompoundTag();
        ct.putInt(k1.toString(), 42);
        CraftPersistentDataContainer fromTag = new CraftPersistentDataContainer(reg);
        fromTag.putAll(ct);
        h.addBool(fromTag.equals(empty1));
        fromTag.remove(k1);
        h.addBool(fromTag.isEmpty());
        h.addBool(fromTag.equals(new CraftPersistentDataContainer(reg)));
        h.addInt(fromTag.hashCode());
    }
}
