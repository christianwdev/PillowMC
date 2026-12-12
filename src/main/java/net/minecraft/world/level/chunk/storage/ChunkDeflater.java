package net.minecraft.world.level.chunk.storage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.zip.Deflater;
import net.minecraft.util.NativeDeflater;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/** Optional libdeflate zlib writer. One workspace per region compression thread. */
final class ChunkDeflater {
    private static final int LIMIT = 128 * 1024;
    private static final int HEADER = 5;
    private static final int SECTOR = 4096;

    static @Nullable ChunkDeflater create(int level) {
        if (!NativeDeflater.available()) return null;
        boolean adaptive = level == Deflater.DEFAULT_COMPRESSION && Boolean.getBoolean("pillowmc.adaptiveDeflate");
        int primary = level == Deflater.DEFAULT_COMPRESSION ? (adaptive ? 4 : 6) : level;
        Arena arena = Arena.ofAuto();
        NativeDeflater handle = NativeDeflater.create(arena, primary);
        if (handle == null) return null;
        NativeDeflater retry = adaptive ? NativeDeflater.create(arena, 6) : null;
        if (adaptive && retry == null) return null;
        return new ChunkDeflater(arena, handle, retry);
    }

    private final NativeDeflater compressor;
    private final @Nullable NativeDeflater retryCompressor;
    private final MemorySegment input;
    private final MemorySegment output;
    private final MemorySegment retryOutput;

    private ChunkDeflater(Arena arena, NativeDeflater handle, @Nullable NativeDeflater retry) {
        // Keep the compressor and both buffers alive for the same lifetime. Ordinary
        // downcalls avoid pinning the Java heap during compression and delaying GC.
        compressor = handle;
        retryCompressor = retry;
        input = arena.allocate(LIMIT);
        output = arena.allocate(LIMIT);
        retryOutput = retry == null ? MemorySegment.NULL : arena.allocate(LIMIT);
        if (retry != null) com.mojang.logging.LogUtils.getLogger().debug("Adaptive Anvil compression enabled for this writer");
    }

    // The length field and compression ID also consume space in the last sector.
    // A record ending exactly on a boundary has no spill into another sector.
    static boolean shouldRetry(int payload) {
        int record = payload + HEADER;
        int spill = record & (SECTOR - 1);
        return record > SECTOR && spill != 0 && spill <= record / 16;
    }

    /** Returns space for the Anvil header followed by a zlib stream, or null for JDK fallback. */
    byte @Nullable [] compress(byte[] source, int length) {
        if (length > LIMIT) return null;
        MemorySegment.copy(source, 0, input, JAVA_BYTE, 0, length);
        long size = compressor.compress(input, length, output);
        MemorySegment best = output;
        if (retryCompressor != null && shouldRetry((int) size)) {
            long retry = retryCompressor.compress(input, length, retryOutput);
            if (retry > 0 && retry < size) {
                best = retryOutput;
                size = retry;
            }
        }
        if (size == 0) return null;
        byte[] result = new byte[HEADER + (int) size];
        MemorySegment.copy(best, JAVA_BYTE, 0, result, HEADER, (int) size);
        return result;
    }
}
