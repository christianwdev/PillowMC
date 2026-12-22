package net.minecraft.world.level.levelgen.densityfunction;

import org.jspecify.annotations.Nullable;

/**
 * Shares the outer columns of a chunk's 5x5 coarse noise grid with its neighbours. The grid spans the chunk border on both
 * sides, so without this every border column is computed again by the next chunk. A column's value depends only on its
 * position and the sampler, so a neighbour's copy is bit-identical. Values that used a per-chunk field (structure
 * beards, blending with old chunks) are never shared, see {@link SamplerContext#usesChunkFields()}.
 *
 * <p>Entries are immutable and lookups take no lock: a miss only costs the work it would have saved.
 */
public final class CoarseEdgeCache {

    private static final int GRID = 5;
    private static final int CELL = 4;
    private static final int SHIFT = 5;
    private static final int MASK = (1 << SHIFT) - 1;
    private static final int MAX_INPUTS = 8;
    /** Below this height the bookkeeping costs more than the noise. */
    private static final int MIN_ROWS = 12;
    private static final int COLUMNS = 16;
    /** Grids cheaper than this are simply sampled again. */
    private static final float CHEAP_NANOS_PER_COLUMN = 1000.0F;
    /** Grid column (x * 5 + z) to position in an entry, -1 for the inner 3x3. */
    private static final int[] SLOT = new int[GRID * GRID];

    static {
        int n = 0;
        for (int x = 0; x < GRID; ++x) {
            for (int z = 0; z < GRID; ++z) {
                SLOT[x * GRID + z] = x == 0 || x == GRID - 1 || z == 0 || z == GRID - 1 ? n++ : -1;
            }
        }
    }

    private record Entry(int chunkX, int chunkZ, int minY, int stepY, int rows, float[] values) {}

    private static final class Table {
        final DensitySampler input;
        final Entry[] entries = new Entry[1 << (2 * SHIFT)];
        /** Running average, updated without a lock: it only decides whether sharing is worth it, never a value. */
        volatile float nanosPerColumn = CHEAP_NANOS_PER_COLUMN * 4.0F;

        Table(DensitySampler input) {
            this.input = input;
        }

        void timed(long nanos, int columns) {
            float old = this.nanosPerColumn;
            this.nanosPerColumn = old + (Math.min((float) nanos / columns, CHEAP_NANOS_PER_COLUMN * 16.0F) - old) * 0.0625F;
        }
    }

    private volatile Table[] tables = new Table[0];

    private @Nullable Table table(DensitySampler input) {
        for (Table t : this.tables) {
            if (t.input == input) return t;
        }
        synchronized (this) {
            Table[] old = this.tables;
            for (Table t : old) {
                if (t.input == input) return t;
            }
            if (old.length >= MAX_INPUTS) return null;
            Table[] grown = java.util.Arrays.copyOf(old, old.length + 1);
            Table created = new Table(input);
            grown[old.length] = created;
            this.tables = grown;
            return created;
        }
    }

    private static int index(int chunkX, int chunkZ) {
        return (chunkX & MASK) << SHIFT | chunkZ & MASK;
    }

    private static @Nullable Entry find(Table table, int chunkX, int chunkZ, DensityVolume volume) {
        Entry e = table.entries[index(chunkX, chunkZ)];
        return e != null && e.chunkX == chunkX && e.chunkZ == chunkZ && e.minY == volume.minBlockY()
                && e.stepY == volume.stepBlockY() && e.rows >= volume.sizeY() ? e : null;
    }

    static boolean accepts(DensityVolume v) {
        return v.sizeX() == GRID && v.sizeZ() == GRID && v.stepBlockX() == CELL && v.stepBlockZ() == CELL
                && ((v.minBlockX() | v.minBlockZ()) & 15) == 0 && v.sizeY() >= MIN_ROWS;
    }

    void sample(SamplerContext context, DensitySampler input, DensityBuffer output, DensityVolume volume) {
        Table table = this.table(input);
        if (table == null) {
            input.sampleVolume(context, output, volume);
            return;
        }
        if (table.nanosPerColumn < CHEAP_NANOS_PER_COLUMN) {
            long start = System.nanoTime();
            input.sampleVolume(context, output, volume);
            table.timed(System.nanoTime() - start, GRID * GRID);
            return;
        }
        final int chunkX = volume.minBlockX() >> 4;
        final int chunkZ = volume.minBlockZ() >> 4;
        final int rows = volume.sizeY();
        final Entry west = find(table, chunkX - 1, chunkZ, volume);
        final Entry east = find(table, chunkX + 1, chunkZ, volume);
        final Entry north = find(table, chunkX, chunkZ - 1, volume);
        final Entry south = find(table, chunkX, chunkZ + 1, volume);
        final float[] out = output.rawValues();

        if (west == null && east == null && north == null && south == null) {
            long start = System.nanoTime();
            input.sampleVolume(context, output, volume);
            table.timed(System.nanoTime() - start, GRID * GRID);
        } else {
            final int x0 = west != null ? 1 : 0;
            final int z0 = north != null ? 1 : 0;
            final int sizeX = (east != null ? GRID - 1 : GRID) - x0;
            final int sizeZ = (south != null ? GRID - 1 : GRID) - z0;
            DensityVolume inner = new DensityVolume(sizeX, rows, sizeZ,
                    volume.minBlockX() + x0 * CELL, volume.minBlockY(), volume.minBlockZ() + z0 * CELL,
                    CELL, volume.stepBlockY(), CELL);
            try (ScopedDensityBuffer buffer = context.acquireBuffer(inner)) {
                long start = System.nanoTime();
                input.sampleVolume(context, buffer, inner);
                table.timed(System.nanoTime() - start, sizeX * sizeZ);
                if (context.usesChunkFields()) {
                    // This chunk replaces a field its neighbours only had the default of, so their columns do not apply.
                    input.sampleVolume(context, output, volume);
                    return;
                }
                final float[] src = buffer.rawValues();
                for (int x = 0; x < sizeX; ++x) {
                    for (int z = 0; z < sizeZ; ++z) {
                        System.arraycopy(src, inner.indexUnchecked(x, 0, z), out, volume.indexUnchecked(x + x0, 0, z + z0), rows);
                    }
                }
            }
            for (int i = 0; i < GRID; ++i) {
                if (west != null) copy(west, GRID - 1, i, out, volume.indexUnchecked(0, 0, i), rows);
                if (east != null) copy(east, 0, i, out, volume.indexUnchecked(GRID - 1, 0, i), rows);
                if (north != null) copy(north, i, GRID - 1, out, volume.indexUnchecked(i, 0, 0), rows);
                if (south != null) copy(south, i, 0, out, volume.indexUnchecked(i, 0, GRID - 1), rows);
            }
        }

        if (!context.usesChunkFields() && (west == null || east == null || north == null || south == null)) {
            float[] values = new float[COLUMNS * rows];
            for (int c = 0; c < SLOT.length; ++c) {
                if (SLOT[c] >= 0) System.arraycopy(out, volume.indexUnchecked(c / GRID, 0, c % GRID), values, SLOT[c] * rows, rows);
            }
            table.entries[index(chunkX, chunkZ)] = new Entry(chunkX, chunkZ, volume.minBlockY(), volume.stepBlockY(), rows, values);
        }
    }

    private static void copy(Entry from, int fromX, int fromZ, float[] out, int to, int rows) {
        System.arraycopy(from.values, SLOT[fromX * GRID + fromZ] * from.rows, out, to, rows);
    }
}
