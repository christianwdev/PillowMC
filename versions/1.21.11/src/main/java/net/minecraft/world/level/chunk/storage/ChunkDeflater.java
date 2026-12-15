package net.minecraft.world.level.chunk.storage;

import org.jspecify.annotations.Nullable;

/**
 * Java 21 compatible stub for optional libdeflate chunk compressor/decompressor.
 * Preserves {@link #shouldRetry(int)} for pure-Java FastDeflater adaptive sector compression.
 */
final class ChunkDeflater implements AutoCloseable {
    private static final int HEADER = 5;
    private static final int SECTOR = 4096;

    private ChunkDeflater() {}

    static @Nullable ChunkDeflater create(int level) {
        return null;
    }

    @Override
    public void close() {}

    // The length field and compression ID also consume space in the last sector.
    // A record ending exactly on a boundary has no spill into another sector.
    static boolean shouldRetry(int payload) {
        int record = payload + HEADER;
        int spill = record & (SECTOR - 1);
        return record > SECTOR && spill != 0 && spill <= record / 16;
    }

    byte @Nullable [] compress(byte[] source, int length) {
        return null;
    }

    static final class ChunkInflater implements AutoCloseable {
        private ChunkInflater() {}

        static @Nullable ChunkInflater create() {
            return null;
        }

        @Override
        public void close() {}

        int decompress(byte[] src, int off, int len) {
            return -1;
        }

        void copyOut(byte[] dst, int len) {}
    }
}
