package net.minecraft.world.level.chunk.storage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.ref.Cleaner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Deflater;
import net.minecraft.util.NativeDeflater;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/** Optional libdeflate zlib writer. One workspace per region compression thread. */
final class ChunkDeflater implements AutoCloseable {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final int LIMIT = 128 * 1024;
    private static final int HEADER = 5;
    private static final int SECTOR = 4096;

    static @Nullable ChunkDeflater create(int level) {
        if (!NativeDeflater.available()) return null;
        boolean adaptive = level == Deflater.DEFAULT_COMPRESSION && org.spigotmc.PillowConfig.adaptiveChunkDeflate();
        // Default: level 1, retried at level 5 when a chunk ends just past a 4 KiB disk sector. On 1,954 saved
        // overworld chunks, levels 5 and 6 both saved the sector every time (281 of 281); level 5 took 14% less time.
        // Explicit adaptive-chunk-deflate preserves the 4+6 contract verified by VerifyAdaptiveDeflate.
        boolean useRetry = level == Deflater.DEFAULT_COMPRESSION;
        int primary = level == Deflater.DEFAULT_COMPRESSION ? (adaptive ? 4 : 1) : level;
        Arena arena = Arena.ofShared();
        try {
            NativeDeflater handle = NativeDeflater.create(arena, primary);
            if (handle == null) {
                arena.close();
                return null;
            }
            NativeDeflater retry = useRetry ? NativeDeflater.create(arena, adaptive ? 6 : 5) : null;
            if (useRetry && retry == null) {
                arena.close();
                return null;
            }
            return new ChunkDeflater(arena, handle, retry);
        } catch (Throwable failure) {
            arena.close();
            throw failure;
        }
    }

    private final Arena arena;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Cleaner.Cleanable cleanable;
    private final NativeDeflater compressor;
    private final @Nullable NativeDeflater retryCompressor;
    private final MemorySegment input;
    private final MemorySegment output;
    private final MemorySegment retryOutput;

    private ChunkDeflater(Arena arena, NativeDeflater handle, @Nullable NativeDeflater retry) {
        // Keep the compressor and both buffers alive for the same lifetime. Ordinary
        // downcalls avoid pinning the Java heap during compression and delaying GC.
        this.arena = arena;
        this.compressor = handle;
        this.retryCompressor = retry;
        this.input = arena.allocate(LIMIT);
        this.output = arena.allocate(LIMIT);
        this.retryOutput = retry == null ? MemorySegment.NULL : arena.allocate(LIMIT);
        AtomicBoolean closedFlag = this.closed;
        this.cleanable = CLEANER.register(this, () -> {
            if (closedFlag.compareAndSet(false, true)) {
                arena.close();
            }
        });
        if (retry != null) com.mojang.logging.LogUtils.getLogger().debug("Adaptive Anvil compression enabled for this writer");
    }

    @Override
    public void close() {
        try {
            this.cleanable.clean();
        } catch (IllegalStateException ignored) {
            // Shared arena already closed or accessed concurrently during shutdown
        }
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
        if (length > LIMIT || this.closed.get()) return null;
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

    /** Optional libdeflate zlib reader. One workspace per region decompression thread. */
    static final class ChunkInflater implements AutoCloseable {
        private static final int IN_LIMIT = 64 * 1024;
        private static final int OUT_LIMIT = 256 * 1024;

        static @Nullable ChunkInflater create() {
            if (!NativeDeflater.available()) return null;
            Arena arena = Arena.ofShared();
            try {
                NativeDeflater.Inflater handle = NativeDeflater.Inflater.create(arena);
                if (handle == null) {
                    arena.close();
                    return null;
                }
                return new ChunkInflater(arena, handle);
            } catch (Throwable failure) {
                arena.close();
                throw failure;
            }
        }

        private final Arena arena;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Cleaner.Cleanable cleanable;
        private final NativeDeflater.Inflater decompressor;
        private final MemorySegment input;
        private final MemorySegment output;
        private final MemorySegment actualOutSize;

        private ChunkInflater(Arena arena, NativeDeflater.Inflater handle) {
            this.arena = arena;
            this.decompressor = handle;
            this.input = arena.allocate(IN_LIMIT);
            this.output = arena.allocate(OUT_LIMIT);
            this.actualOutSize = arena.allocate(8L, 8L);
            AtomicBoolean closedFlag = this.closed;
            this.cleanable = CLEANER.register(this, () -> {
                if (closedFlag.compareAndSet(false, true)) {
                    arena.close();
                }
            });
        }

        @Override
        public void close() {
            if (this.closed.compareAndSet(false, true)) {
                this.cleanable.clean();
                try {
                    this.arena.close();
                } catch (IllegalStateException ignored) {
                }
            }
        }

        /** Decompresses into off-heap output; returns inflated byte length or -1 for JDK Inflater fallback. */
        int decompress(byte[] src, int off, int len) {
            if (len < 0 || len > IN_LIMIT || this.closed.get()) return -1;
            MemorySegment.copy(src, off, input, JAVA_BYTE, 0, len);
            long size = decompressor.decompress(input, len, output, actualOutSize);
            if (size < 0L || size > OUT_LIMIT) return -1;
            return (int) size;
        }

        void copyOut(byte[] dst, int len) {
            MemorySegment.copy(output, JAVA_BYTE, 0, dst, 0, len);
        }
    }
}
