package net.minecraft.network;

import io.netty.buffer.ByteBuf;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import net.minecraft.util.FastDeflater;
import net.minecraft.util.IdleScratch;
import net.minecraft.util.NativeDeflater;
import org.jspecify.annotations.Nullable;

/** One bounded workspace shared by the connections on a Netty event loop. */
final class PacketDeflater {
    private static final int LIMIT = 128 * 1024;
    private static final ThreadLocal<PacketDeflater> LOCAL = ThreadLocal.withInitial(PacketDeflater::create);
    private static final IdleScratch<FastScratch> FAST_LOCAL = new IdleScratch<>(FastScratch::new, 6);

    private static final class FastScratch {
        private int level = -1;
        private @Nullable FastDeflater deflater;
        final byte[] outBuf = new byte[FastDeflater.maxCompressedSize(LIMIT)];
        byte @Nullable [] inBuf;

        FastDeflater deflater() {
            int target = org.spigotmc.PillowConfig.packetDeflateLevel();
            FastDeflater def = this.deflater;
            if (def == null || this.level != target) {
                this.level = target;
                this.deflater = def = new FastDeflater(target);
            }
            return def;
        }

        byte[] inputScratch() {
            byte[] buf = this.inBuf;
            if (buf == null) {
                this.inBuf = buf = new byte[LIMIT];
            }
            return buf;
        }
    }

    private final NativeDeflater compressor;
    private final MemorySegment input;
    private final MemorySegment output;
    private final ByteBuffer source;
    private final ByteBuffer target;

    private PacketDeflater(NativeDeflater compressor, Arena arena) {
        this.compressor = compressor;
        input = arena.allocate(LIMIT);
        output = arena.allocate(LIMIT);
        source = input.asByteBuffer();
        target = output.asByteBuffer();
    }

    private static @Nullable PacketDeflater create() {
        Arena arena = Arena.ofAuto();
        NativeDeflater compressor = NativeDeflater.create(arena, 6);
        return compressor == null ? null : new PacketDeflater(compressor, arena);
    }

    // Keep very small frames and oversized or incompressible data on the JDK path.
    // A failed attempt must leave both buffer indexes untouched.
    static boolean tryEncode(ByteBuf in, ByteBuf out, int length) {
        if (length < 1024 || length > LIMIT) return false;
        PacketDeflater writer = LOCAL.get();
        if (writer == null) return false;
        in.getBytes(in.readerIndex(), writer.source.clear().limit(length));
        long size = writer.compressor.compress(writer.input, length, writer.output);
        if (size == 0) return false;
        out.writeBytes(writer.target.clear().limit((int) size));
        in.skipBytes(length);
        return true;
    }

    /**
     * Pure-Java whole-buffer outbound zlib encoder. Keeps inbound decompression on JDK Inflater.
     * Leaves both buffer indexes untouched if returning {@code false} for JDK fallback.
     */
    static boolean tryEncodeFast(ByteBuf in, ByteBuf out, int length) {
        if (length < 0 || length > LIMIT) return false;
        FastScratch scratch = FAST_LOCAL.get();
        FastDeflater deflater = scratch.deflater();
        int written;
        if (in.hasArray()) {
            written = deflater.compressZlib(
                    in.array(), in.arrayOffset() + in.readerIndex(), length,
                    scratch.outBuf, 0, scratch.outBuf.length);
        } else {
            byte[] inBuf = scratch.inputScratch();
            in.getBytes(in.readerIndex(), inBuf, 0, length);
            written = deflater.compressZlib(
                    inBuf, 0, length,
                    scratch.outBuf, 0, scratch.outBuf.length);
        }
        if (written <= 0) return false;
        out.writeBytes(scratch.outBuf, 0, written);
        in.skipBytes(length);
        return true;
    }
}
