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
    private static final int DIRECT_LIMIT = 1024 * 1024;
    private static final int INITIAL_BUF_CAP = Runtime.getRuntime().maxMemory() <= 1024L * 1024L * 1024L ? 32 * 1024 : LIMIT;
    private static final ThreadLocal<@Nullable PacketDeflater> LOCAL = ThreadLocal.withInitial(PacketDeflater::create);
    private static final IdleScratch<FastScratch> FAST_LOCAL = new IdleScratch<>(FastScratch::new, 6);

    private static final class FastScratch {
        private int level = -1;
        private @Nullable FastDeflater deflater;
        private byte[] outBuf = new byte[FastDeflater.maxCompressedSize(INITIAL_BUF_CAP)];
        private byte @Nullable [] inBuf;

        FastDeflater deflater() {
            int target = org.spigotmc.PillowConfig.packetDeflateLevel();
            FastDeflater def = this.deflater;
            if (def == null || this.level != target) {
                this.level = target;
                this.deflater = def = new FastDeflater(target);
            }
            return def;
        }

        byte[] outputScratch(int length) {
            int needed = FastDeflater.maxCompressedSize(length);
            if (needed <= this.outBuf.length) {
                return this.outBuf;
            }
            byte[] grown = new byte[Math.min(FastDeflater.maxCompressedSize(LIMIT), Math.max(needed, this.outBuf.length << 1))];
            this.outBuf = grown;
            return grown;
        }

        byte[] inputScratch(int length) {
            byte[] buf = this.inBuf;
            if (buf != null && buf.length >= length) {
                return buf;
            }
            int cap = Math.min(LIMIT, Math.max(length, buf == null ? INITIAL_BUF_CAP : (buf.length << 1)));
            this.inBuf = buf = new byte[cap];
            return buf;
        }
    }

    private final Arena arena;
    // Size-tiered libdeflate compressors for default config (L1 small, L4 medium, L6 chunk/large)
    private final NativeDeflater level1;
    private final NativeDeflater level4;
    private final NativeDeflater level6;
    private int customLevel = -1;
    private @Nullable NativeDeflater customCompressor;
    private @Nullable MemorySegment input;
    private @Nullable MemorySegment output;
    private @Nullable ByteBuffer source;
    private @Nullable ByteBuffer target;

    private PacketDeflater(Arena arena, NativeDeflater l1, NativeDeflater l4, NativeDeflater l6) {
        this.arena = arena;
        this.level1 = l1;
        this.level4 = l4;
        this.level6 = l6;
    }

    private static @Nullable PacketDeflater create() {
        if (!NativeDeflater.available()) {
            return null;
        }
        Arena arena = Arena.ofAuto();
        NativeDeflater l1 = NativeDeflater.create(arena, 1);
        NativeDeflater l4 = NativeDeflater.create(arena, 4);
        NativeDeflater l6 = NativeDeflater.create(arena, 6);
        return (l1 == null || l4 == null || l6 == null) ? null : new PacketDeflater(arena, l1, l4, l6);
    }

    private NativeDeflater compressorFor(int length) {
        int cfg = org.spigotmc.PillowConfig.packetDeflateLevel();
        if (cfg == FastDeflater.DEFAULT_LEVEL) {
            if (length < 2048) return this.level1;
            if (length < 16384) return this.level4;
            return this.level6;
        }
        if (cfg == 1) return this.level1;
        if (cfg == 4) return this.level4;
        if (cfg == 6) return this.level6;
        if (this.customCompressor == null || this.customLevel != cfg) {
            this.customLevel = cfg;
            this.customCompressor = NativeDeflater.create(this.arena, cfg);
        }
        return this.customCompressor != null ? this.customCompressor : this.level6;
    }

    private void ensureCopyWorkspace() {
        if (this.input == null) {
            this.input = this.arena.allocate(LIMIT);
            this.output = this.arena.allocate(FastDeflater.maxCompressedSize(LIMIT));
            this.source = this.input.asByteBuffer();
            this.target = this.output.asByteBuffer();
        }
    }

    // Zero-copy direct ByteBuf -> direct ByteBuf compression with libdeflate v1.27,
    // falling back to bounded off-heap workspace for heap/composite buffers.
    // A failed attempt leaves both buffer indexes untouched.
    static boolean tryEncode(ByteBuf in, ByteBuf out, int length) {
        if (length < 128 || length > DIRECT_LIMIT) return false;
        PacketDeflater writer = LOCAL.get();
        if (writer == null) return false;
        NativeDeflater comp = writer.compressorFor(length);

        if (in.hasMemoryAddress() && out.hasMemoryAddress()) {
            int maxOut = FastDeflater.maxCompressedSize(length);
            out.ensureWritable(maxOut);
            if (out.hasMemoryAddress() && out.writableBytes() >= maxOut) {
                MemorySegment inSeg = MemorySegment.ofAddress(in.memoryAddress() + in.readerIndex()).reinterpret(length);
                MemorySegment outSeg = MemorySegment.ofAddress(out.memoryAddress() + out.writerIndex()).reinterpret(maxOut);
                if (inSeg.asOverlappingSlice(outSeg).isEmpty()) {
                    long size = comp.compress(inSeg, length, outSeg);
                    if (size <= 0 || size > maxOut) return false;
                    out.writerIndex(out.writerIndex() + (int) size);
                    in.skipBytes(length);
                    return true;
                }
            }
        }

        if (length > LIMIT) return false;
        writer.ensureCopyWorkspace();
        in.getBytes(in.readerIndex(), writer.source.clear().limit(length));
        long size = comp.compress(writer.input, length, writer.output);
        if (size <= 0) return false;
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
        byte[] outBuf = scratch.outputScratch(length);
        int written;
        if (in.hasArray()) {
            written = deflater.compressZlib(
                    in.array(), in.arrayOffset() + in.readerIndex(), length,
                    outBuf, 0, outBuf.length);
        } else {
            byte[] inBuf = scratch.inputScratch(length);
            in.getBytes(in.readerIndex(), inBuf, 0, length);
            written = deflater.compressZlib(
                    inBuf, 0, length,
                    outBuf, 0, outBuf.length);
        }
        if (written <= 0) return false;
        out.writeBytes(outBuf, 0, written);
        in.skipBytes(length);
        return true;
    }
}
