package net.minecraft.world.level.lighting;

import java.util.Arrays;
import java.util.function.Predicate;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.FlatBlockStateIndex;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.shapes.Shapes;
import org.jspecify.annotations.Nullable;

/**
 * PillowMC: Lock-free parallel per-chunk initial lighting engine.
 *
 * Computes exact SkyLight and BlockLight DataLayers for a center chunk on Worker-Main threads
 * using the 3x3 chunk neighborhood (guaranteed >= INITIALIZE_LIGHT and read-locked against FEATURES).
 * Uses flat thread-local 1-byte-per-block section buffers, 32-bit packed BFS queue entries,
 * O(1) uniform-section skips, and exact horizontal Manhattan-distance pruning (<= 14 from center chunk).
 * Produces 100% bit-for-bit identical light values to Vanilla SkyLightEngine & BlockLightEngine.
 */
public final class ParallelChunkLighter {

    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private static final Predicate<BlockState> EMISSIVE_PREDICATE = (state) -> state.getLightEmission() != 0;

    // Section classification tags
    private static final byte SEC_EMPTY = 0;
    private static final byte SEC_SINGLE_OPAQUE = 1;
    private static final byte SEC_SINGLE_OTHER = 2;
    private static final byte SEC_MIXED = 3;

    // Light buffer fill states
    private static final byte FILL_ZERO = 0;
    private static final byte FILL_FIFTEEN = 1;
    private static final byte FILL_ARRAY = 2;

    // Direction bit masks matching Direction.ordinal(): DOWN=0, UP=1, NORTH=2, SOUTH=3, WEST=4, EAST=5
    private static final int DIR_DOWN = 1 << 0;
    private static final int DIR_UP = 1 << 1;
    private static final int DIR_NORTH = 1 << 2;
    private static final int DIR_SOUTH = 1 << 3;
    private static final int DIR_WEST = 1 << 4;
    private static final int DIR_EAST = 1 << 5;
    private static final int ALL_DIRS = 0x3F;

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int[] DIR_DX = { 0, 0, 0, 0, -1, 1 };
    private static final int[] DIR_DY = { -1, 1, 0, 0, 0, 0 };
    private static final int[] DIR_DZ = { 0, 0, -1, 1, 0, 0 };
    private static final int[] DIR_OFF_DELTA = { -256, 256, -16, 16, -1, 1 };
    private static final int[] DIR_SKIP_OPPOSITE = {
        ALL_DIRS & ~DIR_UP,    // after DOWN
        ALL_DIRS & ~DIR_DOWN,  // after UP
        ALL_DIRS & ~DIR_SOUTH, // after NORTH
        ALL_DIRS & ~DIR_NORTH, // after SOUTH
        ALL_DIRS & ~DIR_EAST,  // after WEST
        ALL_DIRS & ~DIR_WEST   // after EAST
    };

    private static final net.minecraft.util.IdleScratch<WorkState> THREAD_WORK = new net.minecraft.util.IdleScratch<>(WorkState::new);
    // PillowMC: lock-free 4096-entry direct-mapped cache for partial-shape pair occlusion ((fSid<<20)|(tSid<<4)|d)+1 in bits 0..36, result in bit 62
    // The key and result share a single word. Opaque access prevents tearing
    // on 32-bit VMs without imposing ordering between independent slots.
    private static final java.lang.invoke.VarHandle CACHE_WORD =
            java.lang.invoke.MethodHandles.arrayElementVarHandle(long[].class);
    private static final long[] PAIR_OCCLUDE_CACHE = new long[4096];

    public static final class Result {
        public final DataLayer @Nullable [] skyLayers;
        public final DataLayer @Nullable [] blockLayers;
        public final int minLightSec;

        Result(DataLayer @Nullable [] skyLayers, DataLayer @Nullable [] blockLayers, int minLightSec) {
            this.skyLayers = skyLayers;
            this.blockLayers = blockLayers;
            this.minLightSec = minLightSec;
        }
    }

    public static final class SelfSourceResult {
        public final long[] skySecKeys;
        public final DataLayer[] skyLayers;
        public final int skyCount;
        public final long[] blockSecKeys;
        public final DataLayer[] blockLayers;
        public final int blockCount;
        private final LevelChunk @Nullable [] watchedNeighbors;
        private final int @Nullable [] watchedEpochs;
        private final long @Nullable [] watchedModSums;

        SelfSourceResult(long[] skySecKeys, DataLayer[] skyLayers, int skyCount,
                         long[] blockSecKeys, DataLayer[] blockLayers, int blockCount) {
            this(skySecKeys, skyLayers, skyCount, blockSecKeys, blockLayers, blockCount, null, null, null);
        }

        SelfSourceResult(long[] skySecKeys, DataLayer[] skyLayers, int skyCount,
                         long[] blockSecKeys, DataLayer[] blockLayers, int blockCount,
                         LevelChunk @Nullable [] watchedNeighbors, int @Nullable [] watchedEpochs, long @Nullable [] watchedModSums) {
            this.skySecKeys = skySecKeys;
            this.skyLayers = skyLayers;
            this.skyCount = skyCount;
            this.blockSecKeys = blockSecKeys;
            this.blockLayers = blockLayers;
            this.blockCount = blockCount;
            this.watchedNeighbors = watchedNeighbors;
            this.watchedEpochs = watchedEpochs;
            this.watchedModSums = watchedModSums;
        }

        public boolean isValidForInstall() {
            LevelChunk[] neighbors = this.watchedNeighbors;
            if (neighbors == null) {
                return true;
            }
            java.lang.invoke.VarHandle.loadLoadFence();
            int[] epochs = this.watchedEpochs;
            long[] sums = this.watchedModSums;
            for (int i = 0, len = neighbors.length; i < len; ++i) {
                LevelChunk lc = neighbors[i];
                if (lc.pillowLightMutationEpoch != epochs[i]) {
                    return false;
                }
                if (computeLevelChunkModSum(lc) != sums[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private static long computeLevelChunkModSum(LevelChunk lc) {
        LevelChunkSection[] secs = lc.getSections();
        long h = 0L;
        for (int i = 0, len = secs.length; i < len; ++i) {
            LevelChunkSection s = secs[i];
            if (s != null) {
                h = h * 31L + s.getStates().pillowModVersion;
            }
        }
        return h;
    }

    private static boolean checkWatchedValid(WorkState ws, int watchedCount) {
        java.lang.invoke.VarHandle.loadLoadFence();
        for (int i = 0; i < watchedCount; ++i) {
            LevelChunk lc = ws.watchedNeighbors[i];
            if (lc.pillowLightMutationEpoch != ws.watchedEpochs[i]) {
                return false;
            }
            if (computeLevelChunkModSum(lc) != ws.watchedModSums[i]) {
                return false;
            }
        }
        return true;
    }

    private static final long[] EMPTY_LONG_ARRAY = new long[0];
    private static final DataLayer[] EMPTY_LAYER_ARRAY = new DataLayer[0];
    private static final SelfSourceResult EMPTY_SELF_SOURCE = new SelfSourceResult(
            EMPTY_LONG_ARRAY, EMPTY_LAYER_ARRAY, 0, EMPTY_LONG_ARRAY, EMPTY_LAYER_ARRAY, 0);

    private ParallelChunkLighter() {}

    /**
     * Computes the exact sky and block light field contributed solely by {@code centerChunk}'s own
     * light sources across the 3x3 chunk neighborhood. Merging the resulting sparse section list via
     * element-wise max into {@link LayerLightSectionStorage} is mathematically bit-for-bit identical
     * to Vanilla {@code propagateLightSources(centerPos)} — including outer unlit borders and reloads.
     * Returns {@code null} when a fallback to Vanilla {@code lightChunk} is required (tall worlds >512,
     * floating-section gaps, missing neighbors, or any neighbor already live/mutable as a LevelChunk).
     */
    public static @Nullable SelfSourceResult lightChunkSelfSources(
            LevelLightEngine lightEngine, StaticCache2D<GenerationChunkHolder> chunks, ChunkAccess centerChunk) {
        if (centerChunk instanceof LevelChunk || centerChunk instanceof ImposterProtoChunk) return null;
        final int worldSecCount = centerChunk.getSectionsCount();
        final int lightSecCount = worldSecCount + 2;
        if (lightSecCount > 32) {
            return null;
        }

        final boolean hasSky = lightEngine.hasSkyLight();
        final boolean hasBlock = lightEngine.hasBlockLight();
        if (!hasSky && !hasBlock) {
            return EMPTY_SELF_SOURCE;
        }

        WorkState ws = THREAD_WORK.get();
        ws.prepare(worldSecCount, lightSecCount);
        try {
            return computeSelfSources(ws, chunks, centerChunk, worldSecCount, lightSecCount, hasSky, hasBlock);
        } finally {
            ws.release(lightSecCount);
        }
    }

    private static @Nullable SelfSourceResult computeSelfSources(WorkState ws, StaticCache2D<GenerationChunkHolder> chunks,
            ChunkAccess centerChunk, int worldSecCount, int lightSecCount, boolean hasSky, boolean hasBlock) {
        ChunkPos centerPos = centerChunk.getPos();
        final int cx = centerPos.x();
        final int cz = centerPos.z();
        final int minLightSec = centerChunk.getMinSectionY() - 1;

        final ChunkAccess[] grid = ws.chunks;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;
        final int[] colNonEmptyMask = ws.colNonEmptyMask;
        int watchedCount = 0;

        for (int dz = -1; dz <= 1; ++dz) {
            int rowBase = (dz + 1) * 3;
            for (int dx = -1; dx <= 1; ++dx) {
                int cidx = rowBase + (dx + 1);
                ChunkAccess c;
                if (dx == 0 && dz == 0) {
                    c = centerChunk;
                } else {
                    if (!chunks.contains(cx + dx, cz + dz)) {
                        return null;
                    }
                    GenerationChunkHolder holder = chunks.get(cx + dx, cz + dz);
                    c = holder != null ? holder.getLatestChunk() : null;
                    // PillowMC Wave 23A: allow live LevelChunk / ImposterProtoChunk neighbors via seqlock + section pillowModVersion snapshot.
                    // Verified before read, after BFS, and on the Light thread immediately before merge (zero race / 100% Vanilla parity).
                    LevelChunk liveLc = null;
                    if (c instanceof ImposterProtoChunk imp) {
                        liveLc = imp.getWrapped();
                    } else if (c instanceof LevelChunk lc0) {
                        liveLc = lc0;
                    }
                    if (liveLc != null) {
                        int ep = liveLc.pillowLightMutationEpoch;
                        if ((ep & 1) != 0) {
                            return null;
                        }
                        long modSum = computeLevelChunkModSum(liveLc);
                        java.lang.invoke.VarHandle.loadLoadFence();
                        if (liveLc.pillowLightMutationEpoch != ep) {
                            return null;
                        }
                        ws.watchedNeighbors[watchedCount] = liveLc;
                        ws.watchedEpochs[watchedCount] = ep;
                        ws.watchedModSums[watchedCount] = modSum;
                        ++watchedCount;
                        c = liveLc;
                    }
                }
                if (c == null) {
                    return null;
                }
                grid[cidx] = c;
                LevelChunkSection[] cSecs = c.getSections();
                if (cSecs.length != worldSecCount) {
                    return null;
                }
                int wBase = cidx * worldSecCount;
                int nonEmptyBits = 0;
                for (int s = 0; s < worldSecCount; ++s) {
                    LevelChunkSection sec = cSecs[s];
                    sections[wBase + s] = sec;
                    if (sec == null || sec.hasOnlyAir()) {
                        secKind[wBase + s] = SEC_EMPTY;
                        secSingle[wBase + s] = null;
                        secFlatIds[wBase + s] = null;
                    } else {
                        nonEmptyBits |= (1 << (s + 1));
                        short[] flat = sec.getFlatIdsOrNull();
                        if (flat != null) {
                            secKind[wBase + s] = SEC_MIXED;
                            secSingle[wBase + s] = null;
                            secFlatIds[wBase + s] = flat;
                        } else {
                            secFlatIds[wBase + s] = null;
                            BlockState single = sec.getSingleBlockState();
                            secSingle[wBase + s] = single;
                            if (single != null) {
                                if (single.getLightDampening() >= 15 && single.getLightEmission() == 0) {
                                    secKind[wBase + s] = SEC_SINGLE_OPAQUE;
                                } else {
                                    secKind[wBase + s] = SEC_SINGLE_OTHER;
                                }
                            } else {
                                secKind[wBase + s] = SEC_MIXED;
                            }
                        }
                    }
                }
                colNonEmptyMask[cidx] = nonEmptyBits;
            }
        }

        // Compute exact 3x3x3 needsLightSec bitmasks in O(1) using 32-bit column masks (lightSecCount <= 32).
        final int validSecMask = (lightSecCount == 32) ? -1 : ((1 << lightSecCount) - 1);
        final int row0 = colNonEmptyMask[0] | colNonEmptyMask[1];
        final int row012 = row0 | colNonEmptyMask[2];
        final int row12 = colNonEmptyMask[1] | colNonEmptyMask[2];
        final int row3 = colNonEmptyMask[3] | colNonEmptyMask[4];
        final int row345 = row3 | colNonEmptyMask[5];
        final int row45 = colNonEmptyMask[4] | colNonEmptyMask[5];
        final int row6 = colNonEmptyMask[6] | colNonEmptyMask[7];
        final int row678 = row6 | colNonEmptyMask[8];
        final int row78 = colNonEmptyMask[7] | colNonEmptyMask[8];
        final int[] horiz = ws.colHorizMask;
        horiz[0] = row0 | row3;
        horiz[1] = row012 | row345;
        horiz[2] = row12 | row45;
        horiz[3] = row0 | row3 | row6;
        horiz[4] = row012 | row345 | row678;
        horiz[5] = row12 | row45 | row78;
        horiz[6] = row3 | row6;
        horiz[7] = row345 | row678;
        horiz[8] = row45 | row78;

        int centerTop = 0;
        int centerNeedsMask = 0;
        for (int cidx = 0; cidx < 9; ++cidx) {
            int h = horiz[cidx];
            int needs = (h | (h << 1) | (h >>> 1)) & validSecMask;
            if (needs != 0) {
                int bot = Integer.numberOfTrailingZeros(needs);
                int top = 32 - Integer.numberOfLeadingZeros(needs);
                long expectedContiguous = (top == 32) ? 0xFFFFFFFFL : ((1L << top) - 1L);
                // Fall back to Vanilla when any column has missing bottom sections (bot > 0, e.g. void/End/skyblock)
                // or internal floating gaps, where Vanilla's propagateFromEmptySections depends on non-local storage topology.
                if (bot > 0 || (needs & 0xFFFFFFFFL) != expectedContiguous) {
                    return null;
                }
                ws.colTopSec[cidx] = top;
                ws.colBottomSec[cidx] = 0;
                if (cidx == 4) {
                    centerTop = top;
                    centerNeedsMask = needs;
                }
            } else {
                ws.colTopSec[cidx] = 0;
                ws.colBottomSec[cidx] = lightSecCount;
            }
        }

        if (centerTop == 0) {
            if (watchedCount == 0) {
                return EMPTY_SELF_SOURCE;
            }
            if (!checkWatchedValid(ws, watchedCount)) {
                return null;
            }
            return new SelfSourceResult(EMPTY_LONG_ARRAY, EMPTY_LAYER_ARRAY, 0, EMPTY_LONG_ARRAY, EMPTY_LAYER_ARRAY, 0,
                    Arrays.copyOf(ws.watchedNeighbors, watchedCount),
                    Arrays.copyOf(ws.watchedEpochs, watchedCount),
                    Arrays.copyOf(ws.watchedModSums, watchedCount));
        }
        final boolean[] needsLightSec = ws.needsLightSec;
        final int centerLBase = 4 * lightSecCount;
        for (int lsy = 0; lsy < lightSecCount; ++lsy) {
            needsLightSec[centerLBase + lsy] = (centerNeedsMask & (1 << lsy)) != 0;
        }

        long[] skyKeys = EMPTY_LONG_ARRAY;
        DataLayer[] skyLayers = EMPTY_LAYER_ARRAY;
        int skyCount = 0;
        long[] blockKeys = EMPTY_LONG_ARRAY;
        DataLayer[] blockLayers = EMPTY_LAYER_ARRAY;
        int blockCount = 0;
        try {
            ws.flatSlabInitialized = false;
            if (hasSky) {
                computeSkySelfSources(ws, minLightSec, worldSecCount, lightSecCount);
                skyCount = extractSelfSourceLayers(ws, cx, cz, minLightSec, lightSecCount, true);
                if (skyCount > 0) {
                    skyKeys = Arrays.copyOf(ws.outKeys, skyCount);
                    skyLayers = Arrays.copyOf(ws.outLayers, skyCount);
                    Arrays.fill(ws.outLayers, 0, skyCount, null);
                }
                ws.resetBuffers(lightSecCount);
            }

            if (hasBlock) {
                if (computeBlockSelfSources(ws, minLightSec, worldSecCount, lightSecCount)) {
                    blockCount = extractSelfSourceLayers(ws, cx, cz, minLightSec, lightSecCount, false);
                    if (blockCount > 0) {
                        blockKeys = Arrays.copyOf(ws.outKeys, blockCount);
                        blockLayers = Arrays.copyOf(ws.outLayers, blockCount);
                        Arrays.fill(ws.outLayers, 0, blockCount, null);
                    }
                }
            }
        } catch (RuntimeException ex) {
            if (watchedCount > 0 && !checkWatchedValid(ws, watchedCount)) {
                return null;
            }
            throw ex;
        }

        if (watchedCount > 0) {
            if (!checkWatchedValid(ws, watchedCount)) {
                return null;
            }
            return new SelfSourceResult(skyKeys, skyLayers, skyCount, blockKeys, blockLayers, blockCount,
                    Arrays.copyOf(ws.watchedNeighbors, watchedCount),
                    Arrays.copyOf(ws.watchedEpochs, watchedCount),
                    Arrays.copyOf(ws.watchedModSums, watchedCount));
        }

        if (skyCount == 0 && blockCount == 0) {
            return EMPTY_SELF_SOURCE;
        }
        return new SelfSourceResult(skyKeys, skyLayers, skyCount, blockKeys, blockLayers, blockCount);
    }

    private static void computeSkySelfSources(WorkState ws, int minLightSec, int worldSecCount, int lightSecCount) {
        final int minLightY = minLightSec << 4;
        final int maxLightHeight = lightSecCount << 4;
        final ChunkAccess[] grid = ws.chunks;
        final boolean[] needsLightSec = ws.needsLightSec;
        final int centerTop = ws.colTopSec[4];
        final int[] ch = ws.centerSkyH;
        final int[] nEdge = ws.northEdgeH;
        final int[] sEdge = ws.southEdgeH;
        final int[] wEdge = ws.westEdgeH;
        final int[] eEdge = ws.eastEdgeH;

        ChunkSkyLightSources centerSrc = grid[4].getSkyLightSources();
        int maxAllH = centerSrc.copyLowestSources(ch, 0);

        final byte[] secFill = ws.secFill;
        final short[][] secFlatIds = ws.secFlatIds;
        final byte[] secKind = ws.secKind;
        final byte[] dampTable = FlatBlockStateIndex.lightDampTable();
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final int centerLBase = 4 * lightSecCount;
        final int centerWBase = 4 * worldSecCount;

        // PillowMC Wave 25A/28: bulk-unpack neighbor open-sky heights directly from SimpleBitStorage and derive
        // N/S/W/E edges from the unpacked buffer (eliminates 2,368 per-block bit-storage calls per chunk).
        final int[] nSky = ws.neighborSkyMinY;
        for (int cidx = 0; cidx < 9; ++cidx) {
            int base = cidx << 8;
            if (cidx != 4) {
                grid[cidx].getSkyLightSources().copyLowestSourcesSubtracted(nSky, base, minLightY);
            } else {
                Arrays.fill(nSky, base, base + 256, Integer.MAX_VALUE);
            }
        }
        final int nBase = (1 << 8) + (15 << 4);
        final int sBase = (7 << 8);
        final int wBase = (3 << 8) + 15;
        final int eBase = (5 << 8);
        for (int idx = 0; idx < 16; ++idx) {
            int nRaw = nSky[nBase + idx];
            int sRaw = nSky[sBase + idx];
            int wRaw = nSky[wBase + (idx << 4)];
            int eRaw = nSky[eBase + (idx << 4)];
            int nh = nRaw == Integer.MIN_VALUE ? Integer.MIN_VALUE : (nRaw + minLightY);
            int sh = sRaw == Integer.MIN_VALUE ? Integer.MIN_VALUE : (sRaw + minLightY);
            int wh = wRaw == Integer.MIN_VALUE ? Integer.MIN_VALUE : (wRaw + minLightY);
            int eh = eRaw == Integer.MIN_VALUE ? Integer.MIN_VALUE : (eRaw + minLightY);
            nEdge[idx] = nh;
            sEdge[idx] = sh;
            wEdge[idx] = wh;
            eEdge[idx] = eh;
            if (nh > maxAllH) maxAllH = nh;
            if (sh > maxAllH) maxAllH = sh;
            if (wh > maxAllH) maxAllH = wh;
            if (eh > maxAllH) maxAllH = eh;
        }
        ws.hasNeighborSkyPrune = true;

        ws.qHead = 0;
        ws.qTail = 0;

        if (net.minecraft.util.PillowNativeSimd.hasLightSkySelfSources()
                && net.minecraft.util.PillowNativeSimd.hasLightBfsDrain()
                && worldSecCount > 0 && lightSecCount > 0 && lightSecCount <= 32
                && maxLightHeight == (lightSecCount << 4)) {
            final int lTotal = 9 * lightSecCount;
            final int wTotal = 9 * worldSecCount;
            final int minCap = WorkState.LOW_HEAP ? 16 : 32;
            ws.ensureSlabCapacity(Math.max(minCap, centerTop), lTotal, wTotal);
            Arrays.fill(ws.slotToSlab, 0, lTotal, -1);
            if (!ws.flatSlabInitialized) {
                Arrays.fill(ws.wIdxToFlatSlab, 0, wTotal, -1);
                ws.flatSlabUsed = 0;
                ws.flatSlabInitialized = true;
            }
            ws.usingLightSlab = true;
            final byte[] emptyShapeBytes = FlatBlockStateIndex.emptyShapeByteTable();
            final java.lang.foreign.MemorySegment dampSeg = dampSegment(dampTable);
            final java.lang.foreign.MemorySegment emptySeg = emptyShapeSegment(emptyShapeBytes);
            final int[] state = ws.nativeState;
            final LevelChunkSection[] sections = ws.sections;
            for (int lsy = centerTop - 1; lsy >= 0; --lsy) {
                int slot = centerLBase + lsy;
                if (!needsLightSec[slot]) continue;
                int secMinY = minLightY + (lsy << 4);
                if (secMinY > maxAllH) {
                    secFill[slot] = FILL_FIFTEEN;
                    continue;
                }
                int wSec = lsy - 1;
                boolean secAir = (wSec < 0 || wSec >= worldSecCount || secKind[centerWBase + wSec] == SEC_EMPTY);
                short[] wFlat = (!secAir && wSec >= 0 && wSec < worldSecCount) ? secFlatIds[centerWBase + wSec] : null;
                java.lang.foreign.MemorySegment wFlatSeg = wFlat != null
                        ? sections[centerWBase + wSec].getFlatIdsSegment()
                        : java.lang.foreign.MemorySegment.NULL;
                if (ws.dirtyCount >= ws.lightSlabCap) {
                    ws.ensureSlabCapacity(ws.lightSlabCap << 1, lTotal, wTotal);
                }
                while (ws.queue.length - ws.qTail < 4096) {
                    ws.growQueue();
                }
                int slabIdx = ws.dirtyCount;
                int rc = net.minecraft.util.PillowNativeSimd.lightSkySelfSourcesSegments(
                        ch, ws.centerSkyHSeg,
                        nEdge, ws.northEdgeHSeg, sEdge, ws.southEdgeHSeg,
                        wEdge, ws.westEdgeHSeg, eEdge, ws.eastEdgeHSeg,
                        secMinY, minLightY, secAir,
                        wFlat, wFlatSeg,
                        dampTable, dampSeg, emptyShapeBytes, emptySeg,
                        ws.lightSlab, ws.lightSlabSeg, slabIdx << 12,
                        ws.queue, ws.queueSeg, ws.qTail,
                        state, ws.nativeStateSeg);
                if (rc == 0) {
                    if (state[1] != 0) {
                        ws.slotToSlab[slot] = slabIdx;
                        ws.dirtySlots[ws.dirtyCount++] = slot;
                        secFill[slot] = FILL_ARRAY;
                        ws.qTail = state[0];
                    }
                    if (state[2] == 0) {
                        break;
                    }
                }
            }
            if (ws.qHead < ws.qTail) {
                drainSelfSourceQueueNative(ws, worldSecCount, lightSecCount, maxLightHeight);
            }
            return;
        }

        for (int lsy = centerTop - 1; lsy >= 0; --lsy) {
            int slot = centerLBase + lsy;
            if (!needsLightSec[slot]) continue;
            int secMinY = minLightY + (lsy << 4);
            int secMaxY = secMinY + 15;

            if (secMinY > maxAllH) {
                secFill[slot] = FILL_FIFTEEN;
                continue;
            }

            byte[] buf = null;
            int wSec = lsy - 1;
            boolean secAir = (wSec < 0 || wSec >= worldSecCount || secKind[centerWBase + wSec] == SEC_EMPTY);
            short[] wFlat = (!secAir && wSec >= 0 && wSec < worldSecCount) ? secFlatIds[centerWBase + wSec] : null;
            boolean anyBelow = false;

            for (int lz = 0; lz < 16; ++lz) {
                int row = lz << 4;
                int gz = 16 + lz;
                for (int lx = 0; lx < 16; ++lx) {
                    int l2 = ch[row | lx];
                    if (l2 <= secMaxY) {
                        if (buf == null) {
                            buf = ws.getWritableBuf(slot);
                        }
                        int nH = lz == 0 ? nEdge[lx] : ch[row - 16 + lx];
                        int sH = lz == 15 ? sEdge[lx] : ch[row + 16 + lx];
                        int wH = lx == 0 ? wEdge[lz] : ch[row + lx - 1];
                        int eH = lx == 15 ? eEdge[lz] : ch[row + lx + 1];
                        int i4 = Math.max(Math.max(nH, sH), Math.max(wH, eH));
                        int xzOff = row | lx;
                        int gx = 16 + lx;
                        int yBot = Math.max(secMinY, l2);

                        for (int y = secMaxY; y >= yBot; --y) {
                            int ly = y & 15;
                            int off = (ly << 8) | xzOff;
                            buf[off] = 15;
                            if (y == l2 || y < i4) {
                                int dirMask = 0;
                                if (y == l2 && (wFlat == null || ly == 0 || (dampTable[wFlat[off - 256] & 0xFFFF] & 0xFF) < 15)) {
                                    dirMask |= DIR_DOWN;
                                }
                                if (y < nH && (wFlat == null || lz == 0 || (dampTable[wFlat[off - 16] & 0xFFFF] & 0xFF) < 15)) {
                                    dirMask |= DIR_NORTH;
                                }
                                if (y < sH && (wFlat == null || lz == 15 || (dampTable[wFlat[off + 16] & 0xFFFF] & 0xFF) < 15)) {
                                    dirMask |= DIR_SOUTH;
                                }
                                if (y < wH && (wFlat == null || lx == 0 || (dampTable[wFlat[off - 1] & 0xFFFF] & 0xFF) < 15)) {
                                    dirMask |= DIR_WEST;
                                }
                                if (y < eH && (wFlat == null || lx == 15 || (dampTable[wFlat[off + 1] & 0xFFFF] & 0xFF) < 15)) {
                                    dirMask |= DIR_EAST;
                                }
                                if (dirMask != 0) {
                                    boolean fromEmpty = secAir || (wFlat != null && emptyShapeTable[wFlat[off] & 0xFFFF]);
                                    ws.enqueue(packEntry(gx, gz, y - minLightY, 15, dirMask, fromEmpty));
                                }
                            }
                        }
                        if (l2 < secMinY) {
                            anyBelow = true;
                        }
                    }
                }
            }
            if (!anyBelow) {
                break;
            }
        }

        if (ws.qHead < ws.qTail) {
            drainSelfSourceQueue(ws, worldSecCount, lightSecCount, maxLightHeight);
        }
    }

    private static boolean computeBlockSelfSources(WorkState ws, int minLightSec, int worldSecCount, int lightSecCount) {
        final int maxLightHeight = lightSecCount << 4;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;
        final boolean[] needsLightSec = ws.needsLightSec;
        final byte[] emTable = FlatBlockStateIndex.lightEmissionTable();
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final int centerWBase = 4 * worldSecCount;
        final int centerLBase = 4 * lightSecCount;

        ws.hasNeighborSkyPrune = false;
        ws.qHead = 0;
        ws.qTail = 0;
        boolean anySource = false;

        for (int s = 0; s < worldSecCount; ++s) {
            int wIdx = centerWBase + s;
            byte kind = secKind[wIdx];
            if (kind == SEC_EMPTY || kind == SEC_SINGLE_OPAQUE) continue;
            int lsy = s + 1;
            int slot = centerLBase + lsy;
            if (!needsLightSec[slot]) continue;

            int baseGy = lsy << 4;
            if (kind == SEC_SINGLE_OTHER) {
                BlockState st = secSingle[wIdx];
                int em = st.getLightEmission();
                if (em == 0) continue;
                anySource = true;
                byte[] buf = ws.getWritableBuf(slot);
                boolean fromEmpty = LightEngine.isEmptyShape(st);
                Arrays.fill(buf, (byte) em);
                if (em > 1) {
                    for (int ly = 0; ly < 16; ++ly) {
                        for (int lz = 0; lz < 16; ++lz) {
                            for (int lx = 0; lx < 16; ++lx) {
                                int dirMask = 0;
                                if (ly == 0) dirMask |= DIR_DOWN;
                                if (ly == 15) dirMask |= DIR_UP;
                                if (lz == 0) dirMask |= DIR_NORTH;
                                if (lz == 15) dirMask |= DIR_SOUTH;
                                if (lx == 0) dirMask |= DIR_WEST;
                                if (lx == 15) dirMask |= DIR_EAST;
                                if (dirMask != 0) {
                                    ws.enqueue(packEntry(16 + lx, 16 + lz, baseGy + ly, em, dirMask, fromEmpty));
                                }
                            }
                        }
                    }
                }
            } else {
                LevelChunkSection sec = sections[wIdx];
                if (!sec.maybeHasEmissive()) continue;
                short[] flatIds = secFlatIds[wIdx];
                short[] offsets = sec.getOrBuildEmissiveOffsets();
                if (offsets.length == 0) continue;
                byte[] buf = null;
                if (flatIds != null) {
                    for (int oi = 0, olen = offsets.length; oi < olen; ++oi) {
                        int off = offsets[oi] & 0xFFFF;
                        int sid = flatIds[off] & 0xFFFF;
                        int em = emTable[sid] & 0xFF;
                        if (em == 0) continue;
                        if (buf == null) {
                            buf = ws.getWritableBuf(slot);
                        }
                        anySource = true;
                        if (em > (buf[off] & 0xFF)) {
                            buf[off] = (byte) em;
                        }
                        if (em > 1) {
                            ws.enqueue(packEntry(16 + (off & 15), 16 + ((off >>> 4) & 15), baseGy + (off >>> 8), em, ALL_DIRS, emptyShapeTable[sid]));
                        }
                    }
                } else {
                    for (int oi = 0, olen = offsets.length; oi < olen; ++oi) {
                        int off = offsets[oi] & 0xFFFF;
                        int lx = off & 15;
                        int lz = (off >>> 4) & 15;
                        int ly = off >>> 8;
                        BlockState st = sec.getBlockState(lx, ly, lz);
                        int em = st.getLightEmission();
                        if (em == 0) continue;
                        if (buf == null) {
                            buf = ws.getWritableBuf(slot);
                        }
                        anySource = true;
                        if (em > (buf[off] & 0xFF)) {
                            buf[off] = (byte) em;
                        }
                        if (em > 1) {
                            ws.enqueue(packEntry(16 + lx, 16 + lz, baseGy + ly, em, ALL_DIRS, LightEngine.isEmptyShape(st)));
                        }
                    }
                }
            }
        }

        if (!anySource) {
            return false;
        }
        if (ws.qHead < ws.qTail) {
            drainSelfSourceQueue(ws, worldSecCount, lightSecCount, maxLightHeight);
        }
        return true;
    }

    // Outward 3x3 BFS from centerChunk's own sources (no center-distance pruning, no floating-gap shortcut needed).
    private static void drainSelfSourceQueue(WorkState ws, int worldSecCount, int lightSecCount, int maxLightHeight) {
        if (net.minecraft.util.PillowNativeSimd.hasLightBfsDrain()
                && (ws.usingLightSlab || (ws.qTail - ws.qHead) >= 8)
                && worldSecCount > 0
                && lightSecCount > 0 && lightSecCount <= 32
                && maxLightHeight == (lightSecCount << 4)) {
            drainSelfSourceQueueNative(ws, worldSecCount, lightSecCount, maxLightHeight);
            return;
        }
        final int[] colTopSec = ws.colTopSec;
        final byte[] secFill = ws.secFill;
        final byte[][] secBufs = ws.secBufs;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;
        final byte[] dampTable = FlatBlockStateIndex.lightDampTable();
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final BlockState[] byIdTable = FlatBlockStateIndex.byIdTable();

        while (ws.qHead < ws.qTail) {
            final int entry = ws.queue[ws.qHead++];
            final int gx = entry & 63;
            final int gz = (entry >>> 6) & 63;
            final int gy = (entry >>> 12) & 511;
            final int fromLevel = (entry >>> 21) & 15;
            final int dirMask = (entry >>> 25) & 63;
            boolean fromEmptyShape = entry < 0;

            final int fromCidx = (gz >> 4) * 3 + (gx >> 4);
            final int fromLsy = gy >> 4;
            final int fromSlot = fromCidx * lightSecCount + fromLsy;
            final int fx = gx & 15;
            final int fy = gy & 15;
            final int fz = gz & 15;
            final int fromOff = (fy << 8) | (fz << 4) | fx;
            final byte[] fromBuf = secBufs[fromSlot];
            final int curFromLevel = (fromBuf != null) ? (fromBuf[fromOff] & 0xFF) : (secFill[fromSlot] == FILL_FIFTEEN ? 15 : 0);
            if (curFromLevel != fromLevel) {
                continue;
            }

            final int maxNewLevel = fromLevel - 1;
            final int fromWorldSec = fromLsy - 1;
            final int fromWIdx = (fromWorldSec >= 0 && fromWorldSec < worldSecCount) ? (fromCidx * worldSecCount + fromWorldSec) : -1;
            final short[] fromSecFlat = fromWIdx >= 0 ? secFlatIds[fromWIdx] : null;
            final byte fromSecKind = fromWIdx >= 0 ? secKind[fromWIdx] : SEC_EMPTY;

            // Fast interior path: passing fromCidx=4 disables center-distance pruning for all 9 chunks.
            if (fromBuf != null && fx > 0 && fx < 15 && fy > 0 && fy < 15 && fz > 0 && fz < 15
                    && (!ws.hasNeighborSkyPrune || fromCidx == 4)) {
                if (fromSecFlat != null) {
                    propagateInteriorFlat(ws, fromBuf, fromSecFlat, fromOff, gx, gy, gz, 4, fromLevel, maxNewLevel, dirMask, fromEmptyShape, dampTable, emptyShapeTable, byIdTable);
                    continue;
                }
                if (fromSecKind == SEC_EMPTY) {
                    propagateInteriorEmpty(ws, fromBuf, fromOff, gx, gy, gz, maxNewLevel, dirMask);
                    continue;
                }
            }

            BlockState fromState = fromEmptyShape ? AIR_STATE : null;
            boolean fromEmptyResolved = fromEmptyShape;
            final int gxBase = gx & ~15;
            final int gyBase = gy & ~15;
            final int gzBase = gz & ~15;

            for (int rem = dirMask; rem != 0; rem &= rem - 1) {
                final int d = Integer.numberOfTrailingZeros(rem);
                final int nx = gx + DIR_DX[d];
                final int ny = gy + DIR_DY[d];
                final int nz = gz + DIR_DZ[d];
                if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxLightHeight) {
                    continue;
                }

                final boolean sameSec = ((nx & ~15) == gxBase) && ((ny & ~15) == gyBase) && ((nz & ~15) == gzBase);
                final int toCidx;
                final int toLsy;
                final int toSlot;
                if (sameSec) {
                    toCidx = fromCidx;
                    toLsy = fromLsy;
                    toSlot = fromSlot;
                } else {
                    toCidx = (nz >> 4) * 3 + (nx >> 4);
                    toLsy = ny >> 4;
                    toSlot = toCidx * lightSecCount + toLsy;
                    if (toLsy >= colTopSec[toCidx]) {
                        continue;
                    }
                }

                final int nlx = nx & 15;
                final int nly = ny & 15;
                final int nlz = nz & 15;
                if (ws.hasNeighborSkyPrune && toCidx != 4 && ny >= ws.neighborSkyMinY[(toCidx << 8) | (nlz << 4) | nlx]) {
                    continue;
                }
                final int nOff = (nly << 8) | (nlz << 4) | nlx;
                final byte[] toBuf = secBufs[toSlot];
                final int curLevel = (toBuf != null) ? (toBuf[nOff] & 0xFF) : (secFill[toSlot] == FILL_FIFTEEN ? 15 : 0);
                if (maxNewLevel <= curLevel) {
                    continue;
                }

                final int newLevel;
                final boolean toEmpty;
                final int wIdx;
                final byte kind;
                if (sameSec) {
                    wIdx = fromWIdx;
                    kind = fromSecKind;
                } else {
                    int toWorldSec = toLsy - 1;
                    if (toWorldSec < 0 || toWorldSec >= worldSecCount) {
                        wIdx = -1;
                        kind = SEC_EMPTY;
                    } else {
                        wIdx = toCidx * worldSecCount + toWorldSec;
                        kind = secKind[wIdx];
                    }
                }
                if (wIdx < 0 || kind == SEC_EMPTY) {
                    if (!fromEmptyShape) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = true;
                            fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                            fromEmptyShape = LightEngine.isEmptyShape(fromState);
                        }
                        if (!fromEmptyShape && isEdgeOccludedFast(false, fromState, true, AIR_STATE, -1, byIdTable, d)) {
                            continue;
                        }
                    }
                    newLevel = maxNewLevel;
                    toEmpty = true;
                } else if (kind == SEC_SINGLE_OPAQUE) {
                    continue;
                } else {
                    final short[] toFlat = sameSec ? fromSecFlat : secFlatIds[wIdx];
                    final BlockState toState;
                    final int toSid;
                    if (toFlat != null) {
                        toSid = toFlat[nOff] & 0xFFFF;
                        newLevel = fromLevel - (dampTable[toSid] & 0xFF);
                        if (newLevel <= curLevel) {
                            continue;
                        }
                        toEmpty = emptyShapeTable[toSid];
                        toState = null;
                    } else {
                        toState = (kind == SEC_SINGLE_OTHER)
                                ? secSingle[wIdx]
                                : sections[wIdx].getBlockState(nlx, nly, nlz);
                        final int damp = toState.getLightDampening();
                        newLevel = fromLevel - (damp > 1 ? damp : 1);
                        if (newLevel <= curLevel) {
                            continue;
                        }
                        toEmpty = LightEngine.isEmptyShape(toState);
                        toSid = -1;
                    }
                    if (!fromEmptyShape || !toEmpty) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = true;
                            fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                            fromEmptyShape = LightEngine.isEmptyShape(fromState);
                        }
                        if ((!fromEmptyShape || !toEmpty) && isEdgeOccludedFast(fromEmptyShape, fromState, toEmpty, toState, toSid, byIdTable, d)) {
                            continue;
                        }
                    }
                }

                (toBuf != null ? toBuf : ws.getWritableBuf(toSlot))[nOff] = (byte) newLevel;
                if (newLevel > 1) {
                    ws.enqueue(packEntry(nx, nz, ny, newLevel, DIR_SKIP_OPPOSITE[d], toEmpty));
                }
            }
        }
    }

    private static volatile byte @Nullable [] cachedDampRef;
    private static volatile java.lang.foreign.@Nullable MemorySegment cachedDampSeg;
    private static volatile byte @Nullable [] cachedEmptyRef;
    private static volatile java.lang.foreign.@Nullable MemorySegment cachedEmptySeg;
    private static volatile short @Nullable [] cachedFaceRef;
    private static volatile java.lang.foreign.@Nullable MemorySegment cachedFaceSeg;

    private static java.lang.foreign.MemorySegment dampSegment(byte[] table) {
        if (cachedDampRef == table) {
            java.lang.foreign.MemorySegment seg = cachedDampSeg;
            if (seg != null) return seg;
        }
        java.lang.foreign.MemorySegment seg = java.lang.foreign.MemorySegment.ofArray(table);
        cachedDampSeg = seg;
        cachedDampRef = table;
        return seg;
    }

    private static java.lang.foreign.MemorySegment emptyShapeSegment(byte[] table) {
        if (cachedEmptyRef == table) {
            java.lang.foreign.MemorySegment seg = cachedEmptySeg;
            if (seg != null) return seg;
        }
        java.lang.foreign.MemorySegment seg = java.lang.foreign.MemorySegment.ofArray(table);
        cachedEmptySeg = seg;
        cachedEmptyRef = table;
        return seg;
    }

    private static java.lang.foreign.MemorySegment faceMaskSegment(short[] table) {
        if (cachedFaceRef == table) {
            java.lang.foreign.MemorySegment seg = cachedFaceSeg;
            if (seg != null) return seg;
        }
        java.lang.foreign.MemorySegment seg = java.lang.foreign.MemorySegment.ofArray(table);
        cachedFaceSeg = seg;
        cachedFaceRef = table;
        return seg;
    }

    private static void drainSelfSourceQueueNative(WorkState ws, int worldSecCount, int lightSecCount, int maxLightHeight) {
        final int lTotal = 9 * lightSecCount;
        final int wTotal = 9 * worldSecCount;
        final int minCap = WorkState.LOW_HEAP ? 16 : 32;
        ws.ensureSlabCapacity(Math.max(minCap, ws.dirtyCount + (WorkState.LOW_HEAP ? 4 : 16)), lTotal, wTotal);
        final int[] slotToSlab = ws.slotToSlab;
        final boolean alreadyInSlab = ws.usingLightSlab;
        if (!alreadyInSlab) {
            Arrays.fill(slotToSlab, 0, lTotal, -1);
        }
        final int[] wIdxToFlat = ws.wIdxToFlatSlab;
        if (!ws.flatSlabInitialized) {
            Arrays.fill(wIdxToFlat, 0, wTotal, -1);
            ws.flatSlabUsed = 0;
            ws.flatSlabInitialized = true;
        }

        // Seed contiguous lightSlab with the already-dirty initial source sections (typically 2-6 slots)
        // AND pre-seed their flat block sections into flatSlab to eliminate initial rc == 1 pause/resume round-trips!
        final int initDirty = ws.dirtyCount;
        final byte[] lightSlabInit = ws.lightSlab;
        final int[] dirtySlotsInit = ws.dirtySlots;
        final byte[][] secBufs = ws.secBufs;
        final short[][] secFlatIds = ws.secFlatIds;
        for (int i = 0; i < initDirty; ++i) {
            int slot = dirtySlotsInit[i];
            if (!alreadyInSlab) {
                slotToSlab[slot] = i;
                System.arraycopy(secBufs[slot], 0, lightSlabInit, i << 12, 4096);
            }
            int cidx = slot / lightSecCount;
            int wSec = (slot - cidx * lightSecCount) - 1;
            if (wSec >= 0 && wSec < worldSecCount) {
                int wIdx = cidx * worldSecCount + wSec;
                if (wIdxToFlat[wIdx] == -1 && ws.secKind[wIdx] == SEC_MIXED) {
                    short[] flat = secFlatIds[wIdx];
                    if (flat != null && flat.length >= 4096) {
                        int fIdx = ws.flatSlabUsed++;
                        ws.ensureFlatSlabCapacity(fIdx + 1);
                        System.arraycopy(flat, 0, ws.flatSlab, fIdx << 12, 4096);
                        wIdxToFlat[wIdx] = fIdx;
                    }
                }
            }
        }
        ws.usingLightSlab = true;

        final byte[] dampTable = FlatBlockStateIndex.lightDampTable();
        final byte[] emptyShapeBytes = FlatBlockStateIndex.emptyShapeByteTable();
        final short[] faceMaskTable = FlatBlockStateIndex.faceOcclusionMaskTable();
        final java.lang.foreign.MemorySegment dampSeg = dampSegment(dampTable);
        final java.lang.foreign.MemorySegment emptySeg = emptyShapeSegment(emptyShapeBytes);
        final java.lang.foreign.MemorySegment faceSeg = faceMaskSegment(faceMaskTable);
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final BlockState[] byIdTable = FlatBlockStateIndex.byIdTable();
        final int[] state = ws.nativeState;
        state[0] = ws.qHead;
        state[1] = ws.qTail;
        state[2] = initDirty;
        state[3] = -1;

        if (state[0] < state[1] && net.minecraft.util.PillowNativeSimd.hasLightSpreadBits()
                && spreadLightBits(ws, worldSecCount, lightSecCount, maxLightHeight, dampTable, dampSeg, faceMaskTable, faceSeg)) {
            return;
        }

        while (state[0] < state[1]) {
            int rc = net.minecraft.util.PillowNativeSimd.lightBfsDrainSegments(
                    ws.queue, ws.queueSeg, state, ws.nativeStateSeg,
                    ws.lightSlab, ws.lightSlabSeg, ws.lightSlabCap,
                    ws.slotToSlab, ws.slotToSlabSeg, ws.secFill, ws.secFillSeg, ws.dirtySlots, ws.dirtySlotsSeg,
                    ws.colTopSec, ws.colTopSecSeg, ws.secKind, ws.secKindSeg,
                    ws.wIdxToFlatSlab, ws.wIdxToFlatSlabSeg, ws.flatSlab, ws.flatSlabSeg, ws.flatSlabCap,
                    dampTable, dampSeg, emptyShapeBytes, emptySeg, faceMaskTable, faceSeg,
                    worldSecCount, lightSecCount, maxLightHeight, 32768,
                    ws.hasNeighborSkyPrune ? ws.neighborSkyMinY : null,
                    ws.hasNeighborSkyPrune ? ws.neighborSkyMinYSeg : java.lang.foreign.MemorySegment.NULL);
            if (rc == 0) {
                break;
            }
            if (rc == 5) {
                // Safepoint yield: re-enter immediately
                continue;
            }
            if (rc == 1) {
                int wIdx = state[3];
                short[] flat = secFlatIds[wIdx];
                if (flat != null && flat.length >= 4096) {
                    int idx = ws.flatSlabUsed++;
                    ws.ensureFlatSlabCapacity(idx + 1);
                    System.arraycopy(flat, 0, ws.flatSlab, idx << 12, 4096);
                    ws.wIdxToFlatSlab[wIdx] = idx;
                } else {
                    LevelChunkSection sec = ws.sections[wIdx];
                    if (sec != null && ws.secKind[wIdx] == SEC_MIXED) {
                        int idx = ws.flatSlabUsed;
                        ws.ensureFlatSlabCapacity(idx + 1);
                        if (sec.getStates().unpackBlockStatesToFlatIds(ws.flatSlab, idx << 12)) {
                            ws.flatSlabUsed = idx + 1;
                            ws.wIdxToFlatSlab[wIdx] = idx;
                        } else {
                            ws.wIdxToFlatSlab[wIdx] = -2;
                        }
                    } else {
                        ws.wIdxToFlatSlab[wIdx] = -2;
                    }
                }
            } else if (rc == 2) {
                ws.growQueue();
            } else if (rc == 3) {
                ws.ensureSlabCapacity(ws.lightSlabCap << 1, lTotal, wTotal);
            } else {
                // rc == 4: rare partial-vs-partial occlusion or non-flat section for this single entry
                ws.qHead = state[0];
                ws.qTail = state[1];
                ws.dirtyCount = state[2];
                processSingleSelfSourceEntryOnSlab(ws, worldSecCount, lightSecCount, maxLightHeight,
                        dampTable, emptyShapeTable, byIdTable);
                state[0] = ws.qHead;
                state[1] = ws.qTail;
                state[2] = ws.dirtyCount;
            }
        }
        ws.qHead = state[0];
        ws.qTail = state[1];
        ws.dirtyCount = state[2];
    }

    /** Spreads all queued light at once. Returns false, with nothing changed, if the queue version has to do it. */
    private static boolean spreadLightBits(WorkState ws, int worldSecCount, int lightSecCount, int maxLightHeight,
            byte[] dampTable, java.lang.foreign.MemorySegment dampSeg,
            short[] faceMaskTable, java.lang.foreign.MemorySegment faceSeg) {
        final int[] state = ws.nativeState;
        if (ws.spreadWork.length == 0) {
            ws.growSpreadWork(1 << 16);
        }
        ws.spreadWork[0] = 0L;
        while (true) {
            int rc = net.minecraft.util.PillowNativeSimd.lightSpreadBitsSegments(
                    ws.queue, ws.queueSeg, state, ws.nativeStateSeg,
                    ws.lightSlab, ws.lightSlabSeg, ws.lightSlabCap,
                    ws.slotToSlab, ws.slotToSlabSeg, ws.secFill, ws.secFillSeg, ws.dirtySlots, ws.dirtySlotsSeg,
                    ws.colTopSec, ws.colTopSecSeg, ws.secKind, ws.secKindSeg,
                    ws.wIdxToFlatSlab, ws.wIdxToFlatSlabSeg, ws.flatSlab, ws.flatSlabSeg, ws.flatSlabCap,
                    dampTable, dampSeg, FlatBlockStateIndex.lightClassTable(), FlatBlockStateIndex.lightClassSegment(),
                    faceMaskTable, faceSeg,
                    worldSecCount, lightSecCount, maxLightHeight,
                    ws.hasNeighborSkyPrune ? ws.neighborSkyMinY : null,
                    ws.hasNeighborSkyPrune ? ws.neighborSkyMinYSeg : java.lang.foreign.MemorySegment.NULL,
                    ws.spreadWork, ws.spreadWorkSeg);
            switch (rc) {
                case 0 -> {
                    ws.qHead = state[0];
                    ws.qTail = state[1];
                    ws.dirtyCount = state[2];
                    return true;
                }
                case 1 -> {
                    int wIdx = state[3];
                    int idx = ws.flatSlabUsed;
                    ws.ensureFlatSlabCapacity(idx + 1);
                    short[] flat = ws.secFlatIds[wIdx];
                    BlockState single = ws.secSingle[wIdx];
                    if (flat != null && flat.length >= 4096) {
                        System.arraycopy(flat, 0, ws.flatSlab, idx << 12, 4096);
                    } else if (single != null) {
                        int sid = FlatBlockStateIndex.idOf(single);
                        if (sid < 0) return false;
                        Arrays.fill(ws.flatSlab, idx << 12, (idx + 1) << 12, (short) sid);
                    } else if (ws.sections[wIdx] == null
                            || !ws.sections[wIdx].getStates().unpackBlockStatesToFlatIds(ws.flatSlab, idx << 12)) {
                        return false;
                    }
                    ws.flatSlabUsed = idx + 1;
                    ws.wIdxToFlatSlab[wIdx] = idx;
                }
                case 3 -> ws.ensureSlabCapacity(ws.lightSlabCap << 1, 9 * lightSecCount, 9 * worldSecCount);
                case 6 -> ws.growSpreadWork(state[3]);
                default -> {
                    return false;
                }
            }
        }
    }

    private static void processSingleSelfSourceEntryOnSlab(
            WorkState ws, int worldSecCount, int lightSecCount, int maxLightHeight,
            byte[] dampTable, boolean[] emptyShapeTable, BlockState[] byIdTable) {
        if (ws.qHead >= ws.qTail) {
            return;
        }
        final int[] colTopSec = ws.colTopSec;
        final byte[] secFill = ws.secFill;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;

        final int entry = ws.queue[ws.qHead++];
        final int gx = entry & 63;
        final int gz = (entry >>> 6) & 63;
        final int gy = (entry >>> 12) & 511;
        final int fromLevel = (entry >>> 21) & 15;
        final int dirMask = (entry >>> 25) & 63;
        boolean fromEmptyShape = entry < 0;
        if (gx >= 48 || gz >= 48 || gy >= maxLightHeight) {
            return;
        }

        final int fromCidx = (gz >> 4) * 3 + (gx >> 4);
        final int fromLsy = gy >> 4;
        final int fromSlot = fromCidx * lightSecCount + fromLsy;
        final int fx = gx & 15;
        final int fy = gy & 15;
        final int fz = gz & 15;
        final int fromOff = (fy << 8) | (fz << 4) | fx;
        final int fromSlabIdx = ws.slotToSlab[fromSlot];
        final int curFromLevel = fromSlabIdx >= 0
                ? (ws.lightSlab[(fromSlabIdx << 12) | fromOff] & 0xFF)
                : (secFill[fromSlot] == FILL_FIFTEEN ? 15 : 0);
        if (curFromLevel != fromLevel) {
            return;
        }

        final int maxNewLevel = fromLevel - 1;
        final int fromWorldSec = fromLsy - 1;
        final int fromWIdx = (fromWorldSec >= 0 && fromWorldSec < worldSecCount) ? (fromCidx * worldSecCount + fromWorldSec) : -1;
        final short[] fromSecFlat = fromWIdx >= 0 ? secFlatIds[fromWIdx] : null;
        final byte fromSecKind = fromWIdx >= 0 ? secKind[fromWIdx] : SEC_EMPTY;

        BlockState fromState = fromEmptyShape ? AIR_STATE : null;
        boolean fromEmptyResolved = fromEmptyShape;
        final int gxBase = gx & ~15;
        final int gyBase = gy & ~15;
        final int gzBase = gz & ~15;

        for (int rem = dirMask; rem != 0; rem &= rem - 1) {
            final int d = Integer.numberOfTrailingZeros(rem);
            final int nx = gx + DIR_DX[d];
            final int ny = gy + DIR_DY[d];
            final int nz = gz + DIR_DZ[d];
            if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxLightHeight) {
                continue;
            }
            final boolean sameSec = ((nx & ~15) == gxBase) && ((ny & ~15) == gyBase) && ((nz & ~15) == gzBase);
            final int toCidx, toLsy, toSlot;
            if (sameSec) {
                toCidx = fromCidx;
                toLsy = fromLsy;
                toSlot = fromSlot;
            } else {
                toCidx = (nz >> 4) * 3 + (nx >> 4);
                toLsy = ny >> 4;
                toSlot = toCidx * lightSecCount + toLsy;
                if (toLsy >= colTopSec[toCidx]) {
                    continue;
                }
            }
            final int nlx = nx & 15;
            final int nly = ny & 15;
            final int nlz = nz & 15;
            if (ws.hasNeighborSkyPrune && toCidx != 4 && ny >= ws.neighborSkyMinY[(toCidx << 8) | (nlz << 4) | nlx]) {
                continue;
            }
            final int nOff = (nly << 8) | (nlz << 4) | nlx;
            int toSlabIdx = ws.slotToSlab[toSlot];
            final int curLevel = toSlabIdx >= 0
                    ? (ws.lightSlab[(toSlabIdx << 12) | nOff] & 0xFF)
                    : (secFill[toSlot] == FILL_FIFTEEN ? 15 : 0);
            if (maxNewLevel <= curLevel) {
                continue;
            }

            final int newLevel;
            final boolean toEmpty;
            final int wIdx;
            final byte kind;
            if (sameSec) {
                wIdx = fromWIdx;
                kind = fromSecKind;
            } else {
                int toWorldSec = toLsy - 1;
                if (toWorldSec < 0 || toWorldSec >= worldSecCount) {
                    wIdx = -1;
                    kind = SEC_EMPTY;
                } else {
                    wIdx = toCidx * worldSecCount + toWorldSec;
                    kind = secKind[wIdx];
                }
            }
            if (wIdx < 0 || kind == SEC_EMPTY) {
                if (!fromEmptyShape) {
                    if (!fromEmptyResolved) {
                        fromEmptyResolved = true;
                        fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                        fromEmptyShape = LightEngine.isEmptyShape(fromState);
                    }
                    if (!fromEmptyShape && isEdgeOccludedFast(false, fromState, true, AIR_STATE, -1, byIdTable, d)) {
                        continue;
                    }
                }
                newLevel = maxNewLevel;
                toEmpty = true;
            } else if (kind == SEC_SINGLE_OPAQUE) {
                continue;
            } else {
                final short[] toFlat = sameSec ? fromSecFlat : secFlatIds[wIdx];
                final BlockState toState;
                final int toSid;
                if (toFlat != null) {
                    toSid = toFlat[nOff] & 0xFFFF;
                    newLevel = fromLevel - (dampTable[toSid] & 0xFF);
                    if (newLevel <= curLevel) {
                        continue;
                    }
                    toEmpty = emptyShapeTable[toSid];
                    toState = null;
                } else {
                    toState = (kind == SEC_SINGLE_OTHER)
                            ? secSingle[wIdx]
                            : sections[wIdx].getBlockState(nlx, nly, nlz);
                    final int damp = toState.getLightDampening();
                    newLevel = fromLevel - (damp > 1 ? damp : 1);
                    if (newLevel <= curLevel) {
                        continue;
                    }
                    toEmpty = LightEngine.isEmptyShape(toState);
                    toSid = -1;
                }
                if (!fromEmptyShape || !toEmpty) {
                    if (!fromEmptyResolved) {
                        fromEmptyResolved = true;
                        fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                        fromEmptyShape = LightEngine.isEmptyShape(fromState);
                    }
                    if ((!fromEmptyShape || !toEmpty) && isEdgeOccludedFast(fromEmptyShape, fromState, toEmpty, toState, toSid, byIdTable, d)) {
                        continue;
                    }
                }
            }

            if (toSlabIdx < 0) {
                toSlabIdx = ws.allocateWritableSlabSlot(toSlot, 9 * lightSecCount, 9 * worldSecCount);
            }
            ws.lightSlab[(toSlabIdx << 12) | nOff] = (byte) newLevel;
            if (newLevel > 1) {
                ws.enqueue(packEntry(nx, nz, ny, newLevel, DIR_SKIP_OPPOSITE[d], toEmpty));
            }
        }
    }

    private static final int LIGHT_SLICE_POOL_MAX = WorkState.LOW_HEAP ? 0 : 4096;
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> LIGHT_SLICE_POOL = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger LIGHT_SLICE_POOL_SIZE = new java.util.concurrent.atomic.AtomicInteger();

    static byte[] borrowLightSlice() {
        if (LIGHT_SLICE_POOL_MAX > 0) {
            byte[] b = LIGHT_SLICE_POOL.poll();
            if (b != null) {
                LIGHT_SLICE_POOL_SIZE.decrementAndGet();
                return b;
            }
        }
        return new byte[2048];
    }

    public static void recycleLightSlice(@Nullable DataLayer layer) {
        if (LIGHT_SLICE_POOL_MAX <= 0 || layer == null) {
            return;
        }
        byte[] b = layer.rawExpandedDataOrNull();
        if (b != null && LIGHT_SLICE_POOL_SIZE.get() < LIGHT_SLICE_POOL_MAX) {
            if (LIGHT_SLICE_POOL_SIZE.incrementAndGet() <= LIGHT_SLICE_POOL_MAX) {
                LIGHT_SLICE_POOL.offer(b);
            } else {
                LIGHT_SLICE_POOL_SIZE.decrementAndGet();
            }
        }
    }

    private static int extractSelfSourceLayers(
            WorkState ws, int cx, int cz, int minLightSec, int lightSecCount, boolean includeCenterFull15) {
        int count = 0;
        if (includeCenterFull15) {
            final int centerBase = 4 * lightSecCount;
            final byte[] secFill = ws.secFill;
            final int centerTop = ws.colTopSec[4];
            for (int lsy = 0; lsy < centerTop; ++lsy) {
                if (secFill[centerBase + lsy] == FILL_FIFTEEN) {
                    count = ws.pushOut(count, SectionPos.asLong(cx, minLightSec + lsy, cz), new DataLayer(15));
                }
            }
        }
        final int[] dirtySlots = ws.dirtySlots;
        final byte[][] secBufs = ws.secBufs;
        final byte[] packBuf = ws.packBuf;
        final boolean useSlab = ws.usingLightSlab;
        final byte[] lightSlab = ws.lightSlab;
        final int[] slotToSlab = ws.slotToSlab;
        for (int i = 0, dc = ws.dirtyCount; i < dc; ++i) {
            int slot = dirtySlots[i];
            DataLayer dl;
            if (useSlab) {
                int slabIdx = slotToSlab[slot];
                dl = packNibbleLayerSlice(ws, lightSlab, slabIdx << 12, packBuf);
            } else {
                dl = packNibbleLayer(secBufs[slot], packBuf);
            }
            if (dl != null) {
                int cidx = slot / lightSecCount;
                int lsy = slot - cidx * lightSecCount;
                int dx = (cidx % 3) - 1;
                int dz = (cidx / 3) - 1;
                count = ws.pushOut(count, SectionPos.asLong(cx + dx, minLightSec + lsy, cz + dz), dl);
            }
        }
        return count;
    }

    private static @Nullable DataLayer packNibbleLayerSlice(byte[] slab, int base, byte[] packBuf) {
        return packNibbleLayerSlice(null, slab, base, packBuf);
    }

    private static @Nullable DataLayer packNibbleLayerSlice(@Nullable WorkState ws, byte[] slab, int base, byte[] packBuf) {
        if (net.minecraft.util.PillowNativeSimd.hasPackLightNibbles()) {
            int uniform = ws != null
                    ? net.minecraft.util.PillowNativeSimd.packLightNibblesSegments(slab, ws.lightSlabSeg, base, packBuf, ws.packBufSeg)
                    : net.minecraft.util.PillowNativeSimd.packLightNibbles(slab, base, packBuf);
            if (uniform >= 0) {
                return uniform == 0 ? null : new DataLayer(uniform);
            }
            byte[] out = borrowLightSlice();
            System.arraycopy(packBuf, 0, out, 0, 2048);
            return new DataLayer(out);
        }
        final int first = slab[base] & 15;
        int diff = 0;
        for (int i = 0; i < 4096; i += 8) {
            int p = base + i;
            int b0 = slab[p] & 15;
            int b1 = slab[p + 1] & 15;
            int b2 = slab[p + 2] & 15;
            int b3 = slab[p + 3] & 15;
            int b4 = slab[p + 4] & 15;
            int b5 = slab[p + 5] & 15;
            int b6 = slab[p + 6] & 15;
            int b7 = slab[p + 7] & 15;
            diff |= (b0 ^ first) | (b1 ^ first) | (b2 ^ first) | (b3 ^ first) | (b4 ^ first) | (b5 ^ first) | (b6 ^ first) | (b7 ^ first);
            if (diff != 0) {
                byte[] out = borrowLightSlice();
                if (i > 0) {
                    byte fill = (byte) (first | (first << 4));
                    Arrays.fill(out, 0, i >>> 1, fill);
                }
                int dst = i >>> 1;
                out[dst]     = (byte) (b0 | (b1 << 4));
                out[dst + 1] = (byte) (b2 | (b3 << 4));
                out[dst + 2] = (byte) (b4 | (b5 << 4));
                out[dst + 3] = (byte) (b6 | (b7 << 4));
                for (int j = i + 8, d = dst + 4; j < 4096; j += 8, d += 4) {
                    int q = base + j;
                    out[d]     = (byte) ((slab[q] & 15)     | ((slab[q + 1] & 15) << 4));
                    out[d + 1] = (byte) ((slab[q + 2] & 15) | ((slab[q + 3] & 15) << 4));
                    out[d + 2] = (byte) ((slab[q + 4] & 15) | ((slab[q + 5] & 15) << 4));
                    out[d + 3] = (byte) ((slab[q + 6] & 15) | ((slab[q + 7] & 15) << 4));
                }
                return new DataLayer(out);
            }
        }
        return first == 0 ? null : new DataLayer(first);
    }

    private static @Nullable DataLayer packNibbleLayer(byte[] src, byte[] packBuf) {
        final int first = src[0] & 15;
        int diff = 0;
        for (int i = 0; i < 4096; i += 8) {
            int b0 = src[i] & 15;
            int b1 = src[i + 1] & 15;
            int b2 = src[i + 2] & 15;
            int b3 = src[i + 3] & 15;
            int b4 = src[i + 4] & 15;
            int b5 = src[i + 5] & 15;
            int b6 = src[i + 6] & 15;
            int b7 = src[i + 7] & 15;
            diff |= (b0 ^ first) | (b1 ^ first) | (b2 ^ first) | (b3 ^ first) | (b4 ^ first) | (b5 ^ first) | (b6 ^ first) | (b7 ^ first);
            if (diff != 0) {
                // Pack remaining directly into a pooled 2048-byte array (swapSectionMap compacts once on publish;
                // skipping redundant intermediate DataLayer.fromStorageCopy avoids 9x indexRows churn during merge).
                byte[] out = borrowLightSlice();
                if (i > 0) {
                    byte fill = (byte) (first | (first << 4));
                    Arrays.fill(out, 0, i >>> 1, fill);
                }
                int dst = i >>> 1;
                out[dst]     = (byte) (b0 | (b1 << 4));
                out[dst + 1] = (byte) (b2 | (b3 << 4));
                out[dst + 2] = (byte) (b4 | (b5 << 4));
                out[dst + 3] = (byte) (b6 | (b7 << 4));
                for (int j = i + 8, d = dst + 4; j < 4096; j += 8, d += 4) {
                    out[d]     = (byte) ((src[j] & 15)     | ((src[j + 1] & 15) << 4));
                    out[d + 1] = (byte) ((src[j + 2] & 15) | ((src[j + 3] & 15) << 4));
                    out[d + 2] = (byte) ((src[j + 4] & 15) | ((src[j + 5] & 15) << 4));
                    out[d + 3] = (byte) ((src[j + 6] & 15) | ((src[j + 7] & 15) << 4));
                }
                return new DataLayer(out);
            }
        }
        return first == 0 ? null : new DataLayer(first);
    }

    // The diagnostic verifier also calls this path on the server thread.
    // Generation workers must never traverse mutable live chunks.
    private static boolean unsafeLiveChunk(ChunkAccess chunk) {
        if (!(chunk instanceof LevelChunk || chunk instanceof ImposterProtoChunk)) return false;
        var server = net.minecraft.server.MinecraftServer.getServer();
        return server == null || !server.isSameThread();
    }

    public static @Nullable Result lightChunk(LevelLightEngine lightEngine, StaticCache2D<GenerationChunkHolder> chunks, ChunkAccess centerChunk) {
        if (unsafeLiveChunk(centerChunk)) return null;
        final int worldSecCount = centerChunk.getSectionsCount();
        final int lightSecCount = worldSecCount + 2;
        if (lightSecCount > 32) {
            // 9-bit gy supports up to 512 blocks (32 light sections). Fallback to vanilla for ultra-tall custom worlds.
            return null;
        }

        final boolean hasSky = lightEngine.hasSkyLight();
        final boolean hasBlock = lightEngine.hasBlockLight();
        if (!hasSky && !hasBlock) {
            return new Result(null, null, centerChunk.getMinSectionY() - 1);
        }

        WorkState ws = THREAD_WORK.get();
        ws.prepare(worldSecCount, lightSecCount);
        try {
            return computeFullLight(ws, chunks, centerChunk, worldSecCount, lightSecCount, hasSky, hasBlock);
        } finally {
            ws.release(lightSecCount);
        }
    }

    private static @Nullable Result computeFullLight(WorkState ws, StaticCache2D<GenerationChunkHolder> chunks,
            ChunkAccess centerChunk, int worldSecCount, int lightSecCount, boolean hasSky, boolean hasBlock) {
        ChunkPos centerPos = centerChunk.getPos();
        final int cx = centerPos.x();
        final int cz = centerPos.z();
        final int minLightSec = centerChunk.getMinSectionY() - 1;

        // 1. Gather 3x3 chunks and classify every world section
        final ChunkAccess[] grid = ws.chunks;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;
        final boolean[] secNonEmpty = ws.secNonEmpty;
        Arrays.fill(secNonEmpty, 0, 9 * lightSecCount, false);

        for (int dz = -1; dz <= 1; ++dz) {
            int rowBase = (dz + 1) * 3;
            for (int dx = -1; dx <= 1; ++dx) {
                int cidx = rowBase + (dx + 1);
                ChunkAccess c;
                if (dx == 0 && dz == 0) {
                    c = centerChunk;
                } else {
                    if (!chunks.contains(cx + dx, cz + dz)) {
                        return null;
                    }
                    GenerationChunkHolder holder = chunks.get(cx + dx, cz + dz);
                    c = holder != null ? holder.getLatestChunk() : null;
                    if (unsafeLiveChunk(c)) return null;
                }
                if (c == null) {
                    return null;
                }
                grid[cidx] = c;
                LevelChunkSection[] cSecs = c.getSections();
                if (cSecs.length != worldSecCount) {
                    return null;
                }
                int wBase = cidx * worldSecCount;
                int lBase = cidx * lightSecCount;
                for (int s = 0; s < worldSecCount; ++s) {
                    LevelChunkSection sec = cSecs[s];
                    sections[wBase + s] = sec;
                    if (sec == null || sec.hasOnlyAir()) {
                        secKind[wBase + s] = SEC_EMPTY;
                        secSingle[wBase + s] = null;
                        secFlatIds[wBase + s] = null;
                    } else {
                        secNonEmpty[lBase + s + 1] = true;
                        short[] flat = sec.getFlatIdsOrNull();
                        if (flat != null) {
                            secKind[wBase + s] = SEC_MIXED;
                            secSingle[wBase + s] = null;
                            secFlatIds[wBase + s] = flat;
                        } else {
                            secFlatIds[wBase + s] = null;
                            BlockState single = sec.getSingleBlockState();
                            secSingle[wBase + s] = single;
                            if (single != null) {
                                if (single.getLightDampening() >= 15 && single.getLightEmission() == 0) {
                                    secKind[wBase + s] = SEC_SINGLE_OPAQUE;
                                } else {
                                    secKind[wBase + s] = SEC_SINGLE_OTHER;
                                }
                            } else {
                                secKind[wBase + s] = SEC_MIXED;
                            }
                        }
                    }
                }
            }
        }

        // 2. Compute exact 3x3x3 needsLightSec mask for every (cidx, lsy) and detect floating-section gaps
        final boolean[] needsLightSec = ws.needsLightSec;
        final int[] colTopSec = ws.colTopSec;
        final int[] colBottomSec = ws.colBottomSec;
        boolean hasGap = false;
        int anyCenterNeeds = 0;

        for (int gzC = 0; gzC < 3; ++gzC) {
            for (int gxC = 0; gxC < 3; ++gxC) {
                int cidx = gzC * 3 + gxC;
                int lBase = cidx * lightSecCount;
                int top = 0;
                int bot = lightSecCount;
                int nxMin = Math.max(0, gxC - 1);
                int nxMax = Math.min(2, gxC + 1);
                int nzMin = Math.max(0, gzC - 1);
                int nzMax = Math.min(2, gzC + 1);

                for (int lsy = 0; lsy < lightSecCount; ++lsy) {
                    int yMin = Math.max(0, lsy - 1);
                    int yMax = Math.min(lightSecCount - 1, lsy + 1);
                    boolean needed = false;
                    outer:
                    for (int nzC = nzMin; nzC <= nzMax; ++nzC) {
                        for (int nxC = nxMin; nxC <= nxMax; ++nxC) {
                            int nBase = (nzC * 3 + nxC) * lightSecCount;
                            for (int ny = yMin; ny <= yMax; ++ny) {
                                if (secNonEmpty[nBase + ny]) {
                                    needed = true;
                                    break outer;
                                }
                            }
                        }
                    }
                    needsLightSec[lBase + lsy] = needed;
                    if (needed) {
                        top = lsy + 1;
                        if (lsy < bot) bot = lsy;
                    }
                }
                colTopSec[cidx] = top;
                colBottomSec[cidx] = bot;
                if (cidx == 4 && top > 0) {
                    anyCenterNeeds = top;
                }
                if (top > bot) {
                    for (int lsy = bot; lsy < top; ++lsy) {
                        if (!needsLightSec[lBase + lsy]) {
                            hasGap = true;
                            break;
                        }
                    }
                }
            }
        }

        if (anyCenterNeeds == 0) {
            return new Result(null, null, minLightSec);
        }

        DataLayer[] skyLayers = hasSky ? computeSkyLight(ws, minLightSec, worldSecCount, lightSecCount, hasGap) : null;
        DataLayer[] blockLayers = hasBlock ? computeBlockLight(ws, minLightSec, worldSecCount, lightSecCount) : null;

        return new Result(skyLayers, blockLayers, minLightSec);
    }

    private static DataLayer[] computeSkyLight(WorkState ws, int minLightSec, int worldSecCount, int lightSecCount, boolean hasGap) {
        ws.hasNeighborSkyPrune = false;
        final int minLightY = minLightSec << 4;
        final int maxLightHeight = lightSecCount << 4;
        final ChunkAccess[] grid = ws.chunks;
        final boolean[] needsLightSec = ws.needsLightSec;
        final int[] colTopSec = ws.colTopSec;
        final int[] skyH = ws.skyH;

        // 1. Unpack lowestSourceY for gx in [1..46], gz in [1..46]
        int maxAllH = Integer.MIN_VALUE;
        int maxCenterAndEdgeH = Integer.MIN_VALUE;

        for (int gzC = 0; gzC < 3; ++gzC) {
            int zStart = (gzC == 0) ? 1 : 0;
            int zEnd = (gzC == 2) ? 15 : 16;
            int baseGz = gzC << 4;
            for (int gxC = 0; gxC < 3; ++gxC) {
                int xStart = (gxC == 0) ? 1 : 0;
                int xEnd = (gxC == 2) ? 15 : 16;
                int baseGx = gxC << 4;
                ChunkSkyLightSources src = grid[gzC * 3 + gxC].getSkyLightSources();
                for (int lz = zStart; lz < zEnd; ++lz) {
                    int gz = baseGz + lz;
                    int row = gz * 48;
                    boolean zInCenterEdge = (gz >= 15 && gz <= 32);
                    for (int lx = xStart; lx < xEnd; ++lx) {
                        int gx = baseGx + lx;
                        int h = src.getLowestSourceY(lx, lz);
                        skyH[row + gx] = h;
                        if (h > maxAllH) maxAllH = h;
                        if (zInCenterEdge && gx >= 15 && gx <= 32 && h > maxCenterAndEdgeH) {
                            maxCenterAndEdgeH = h;
                        }
                    }
                }
            }
        }

        // 2. Mark uniform all-15 sky sections above terrain in O(1)
        final byte[] secFill = ws.secFill;
        for (int cidx = 0; cidx < 9; ++cidx) {
            int lBase = cidx * lightSecCount;
            int top = colTopSec[cidx];
            int cutoffH = (cidx == 4) ? maxCenterAndEdgeH : maxAllH;
            for (int lsy = top - 1; lsy >= 0; --lsy) {
                int slot = lBase + lsy;
                if (!needsLightSec[slot]) continue;
                int secMinY = minLightY + (lsy << 4);
                if (secMinY > cutoffH) {
                    secFill[slot] = FILL_FIFTEEN;
                } else {
                    break;
                }
            }
        }

        // 3. Seed sky sources for every column with horizontal Manhattan distance <= 14 from center chunk [16..31, 16..31]
        ws.qHead = 0;
        ws.qTail = 0;
        final byte[] dampTable = FlatBlockStateIndex.lightDampTable();
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final short[][] secFlatIds = ws.secFlatIds;
        final byte[] secKind = ws.secKind;

        for (int gz = 2; gz <= 45; ++gz) {
            int dz = gz < 16 ? 16 - gz : (gz > 31 ? gz - 31 : 0);
            int maxDx = 14 - dz;
            int gxMin = Math.max(2, 16 - maxDx);
            int gxMax = Math.min(45, 31 + maxDx);
            int row = gz * 48;
            int gzC = gz >> 4;
            int lz = gz & 15;
            int lzShift = lz << 4;

            for (int gx = gxMin; gx <= gxMax; ++gx) {
                int cidx = gzC * 3 + (gx >> 4);
                int top = colTopSec[cidx];
                if (top == 0) continue;

                int l2 = skyH[row + gx];
                int nH = skyH[row - 48 + gx];
                int sH = skyH[row + 48 + gx];
                int wH = skyH[row + gx - 1];
                int eH = skyH[row + gx + 1];
                int i4 = Math.max(Math.max(nH, sH), Math.max(wH, eH));
                int lx = gx & 15;
                int xzOff = lzShift | lx;
                int lBase = cidx * lightSecCount;
                int wBase = cidx * worldSecCount;

                for (int lsy = top - 1; lsy >= 0; --lsy) {
                    int slot = lBase + lsy;
                    if (!needsLightSec[slot]) continue;
                    int secMinY = minLightY + (lsy << 4);
                    int secMaxY = secMinY + 15;
                    if (l2 > secMaxY) break;
                    if (secFill[slot] == FILL_FIFTEEN) continue;

                    byte[] buf = ws.getWritableBuf(slot);
                    int wSec = lsy - 1;
                    boolean secAir = (wSec < 0 || wSec >= worldSecCount || secKind[wBase + wSec] == SEC_EMPTY);
                    short[] wFlat = (!secAir && wSec >= 0 && wSec < worldSecCount) ? secFlatIds[wBase + wSec] : null;
                    int yBot = Math.max(secMinY, l2);
                    for (int y = secMaxY; y >= yBot; --y) {
                        int ly = y & 15;
                        int off = (ly << 8) | xzOff;
                        buf[off] = 15;
                        if (y == l2 || y < i4) {
                            int dirMask = 0;
                            // PillowMC: seed-time opaque-neighbor culling (damp >= 15 in same flat section can never receive light from 15!)
                            if (y == l2) {
                                if (wFlat == null || ly == 0 || (dampTable[wFlat[off - 256] & 0xFFFF] & 0xFF) < 15) {
                                    dirMask |= DIR_DOWN;
                                }
                            }
                            if (y < nH && (wFlat == null || lz == 0 || (dampTable[wFlat[off - 16] & 0xFFFF] & 0xFF) < 15)) {
                                dirMask |= DIR_NORTH;
                            }
                            if (y < sH && (wFlat == null || lz == 15 || (dampTable[wFlat[off + 16] & 0xFFFF] & 0xFF) < 15)) {
                                dirMask |= DIR_SOUTH;
                            }
                            if (y < wH && (wFlat == null || lx == 0 || (dampTable[wFlat[off - 1] & 0xFFFF] & 0xFF) < 15)) {
                                dirMask |= DIR_WEST;
                            }
                            if (y < eH && (wFlat == null || lx == 15 || (dampTable[wFlat[off + 1] & 0xFFFF] & 0xFF) < 15)) {
                                dirMask |= DIR_EAST;
                            }
                            if (dirMask != 0) {
                                boolean fromEmpty = secAir || (wFlat != null && emptyShapeTable[wFlat[off] & 0xFFFF]);
                                ws.enqueue(packEntry(gx, gz, y - minLightY, 15, dirMask, fromEmpty));
                            }
                        }
                    }
                    if (l2 >= secMinY) break;
                }
            }
        }

        // 4. Drain SkyLight BFS queue
        drainSkyQueue(ws, worldSecCount, lightSecCount, maxLightHeight, hasGap);

        // 5. Extract center chunk's sky DataLayers and reset work buffers
        DataLayer[] result = extractCenterLayers(ws, lightSecCount, true);
        ws.resetBuffers(lightSecCount);
        return result;
    }

    private static void drainSkyQueue(WorkState ws, int worldSecCount, int lightSecCount, int maxLightHeight, boolean hasGap) {
        final boolean[] needsLightSec = ws.needsLightSec;
        final byte[] secFill = ws.secFill;
        final byte[][] secBufs = ws.secBufs;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;
        final byte[] dampTable = FlatBlockStateIndex.lightDampTable();
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final BlockState[] byIdTable = FlatBlockStateIndex.byIdTable();

        while (ws.qHead < ws.qTail) {
            final int entry = ws.queue[ws.qHead++];
            final int gx = entry & 63;
            final int gz = (entry >>> 6) & 63;
            final int gy = (entry >>> 12) & 511;
            final int fromLevel = (entry >>> 21) & 15;
            final int dirMask = (entry >>> 25) & 63;
            boolean fromEmptyShape = entry < 0;

            final int fromCidx = (gz >> 4) * 3 + (gx >> 4);
            final int fromLsy = gy >> 4;
            final int fromSlot = fromCidx * lightSecCount + fromLsy;
            final int fx = gx & 15;
            final int fy = gy & 15;
            final int fz = gz & 15;
            final int fromOff = (fy << 8) | (fz << 4) | fx;
            final byte[] fromBuf = secBufs[fromSlot];
            final int curFromLevel = (fromBuf != null) ? (fromBuf[fromOff] & 0xFF) : (secFill[fromSlot] == FILL_FIFTEEN ? 15 : 0);
            if (curFromLevel != fromLevel) {
                continue;
            }

            final int maxNewLevel = fromLevel - 1;
            final int fromWorldSec = fromLsy - 1;
            final int fromWIdx = (fromWorldSec >= 0 && fromWorldSec < worldSecCount) ? (fromCidx * worldSecCount + fromWorldSec) : -1;
            final short[] fromSecFlat = fromWIdx >= 0 ? secFlatIds[fromWIdx] : null;

            // PillowMC: interior-section fast path (~75% of BFS nodes) — all 6 neighbors share the same section & flatIds array!
            if (fromSecFlat != null && fromBuf != null && fx > 0 && fx < 15 && fy > 0 && fy < 15 && fz > 0 && fz < 15) {
                propagateInteriorFlat(ws, fromBuf, fromSecFlat, fromOff, gx, gy, gz, fromCidx, fromLevel, maxNewLevel, dirMask, fromEmptyShape, dampTable, emptyShapeTable, byIdTable);
                continue;
            }

            final int emptyBelow = (hasGap && fy == 0 && (fx == 0 || fx == 15 || fz == 0 || fz == 15))
                    ? countEmptySectionsBelow(ws, fromCidx, fromLsy, lightSecCount)
                    : 0;

            BlockState fromState = fromEmptyShape ? AIR_STATE : null;
            boolean fromEmptyResolved = fromEmptyShape;
            final byte fromSecKind = fromWIdx >= 0 ? secKind[fromWIdx] : SEC_EMPTY;
            final int gxBase = gx & ~15;
            final int gyBase = gy & ~15;
            final int gzBase = gz & ~15;

            for (int rem = dirMask; rem != 0; rem &= rem - 1) {
                final int d = Integer.numberOfTrailingZeros(rem);

                final int nx = gx + DIR_DX[d];
                final int ny = gy + DIR_DY[d];
                final int nz = gz + DIR_DZ[d];
                if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxLightHeight) {
                    continue;
                }

                // Exact horizontal distance pruning to center chunk [16..31, 16..31]
                final int dx = nx < 16 ? 16 - nx : (nx > 31 ? nx - 31 : 0);
                final int dz = nz < 16 ? 16 - nz : (nz > 31 ? nz - 31 : 0);
                final int dist = dx + dz;
                if (maxNewLevel <= dist) {
                    continue;
                }

                final boolean sameSec = ((nx & ~15) == gxBase) && ((ny & ~15) == gyBase) && ((nz & ~15) == gzBase);
                final int toCidx;
                final int toLsy;
                final int toSlot;
                if (sameSec) {
                    toCidx = fromCidx;
                    toLsy = fromLsy;
                    toSlot = fromSlot;
                } else {
                    toCidx = (nz >> 4) * 3 + (nx >> 4);
                    toLsy = ny >> 4;
                    toSlot = toCidx * lightSecCount + toLsy;
                    if (!needsLightSec[toSlot]) {
                        continue;
                    }
                }

                final int nlx = nx & 15;
                final int nly = ny & 15;
                final int nlz = nz & 15;
                if (ws.hasNeighborSkyPrune && toCidx != 4 && ny >= ws.neighborSkyMinY[(toCidx << 8) | (nlz << 4) | nlx]) {
                    continue;
                }
                final int nOff = (nly << 8) | (nlz << 4) | nlx;
                final byte[] toBuf = secBufs[toSlot];
                final int curLevel = (toBuf != null) ? (toBuf[nOff] & 0xFF) : (secFill[toSlot] == FILL_FIFTEEN ? 15 : 0);
                if (maxNewLevel <= curLevel) {
                    continue;
                }

                final int newLevel;
                final boolean toEmpty;
                final int wIdx;
                final byte kind;
                if (sameSec) {
                    wIdx = fromWIdx;
                    kind = fromSecKind;
                } else {
                    int toWorldSec = toLsy - 1;
                    if (toWorldSec < 0 || toWorldSec >= worldSecCount) {
                        wIdx = -1;
                        kind = SEC_EMPTY;
                    } else {
                        wIdx = toCidx * worldSecCount + toWorldSec;
                        kind = secKind[wIdx];
                    }
                }
                if (wIdx < 0 || kind == SEC_EMPTY) {
                    if (!fromEmptyShape) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = true;
                            fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                            fromEmptyShape = LightEngine.isEmptyShape(fromState);
                        }
                        if (!fromEmptyShape && isEdgeOccludedFast(false, fromState, true, AIR_STATE, -1, byIdTable, d)) {
                            continue;
                        }
                    }
                    newLevel = maxNewLevel;
                    toEmpty = true;
                } else if (kind == SEC_SINGLE_OPAQUE) {
                    continue;
                } else {
                    final short[] toFlat = sameSec ? fromSecFlat : secFlatIds[wIdx];
                    final BlockState toState;
                    final int toSid;
                    if (toFlat != null) {
                        toSid = toFlat[nOff] & 0xFFFF;
                        newLevel = fromLevel - (dampTable[toSid] & 0xFF);
                        if (newLevel <= curLevel) {
                            continue;
                        }
                        toEmpty = emptyShapeTable[toSid];
                        toState = null;
                    } else {
                        toState = (kind == SEC_SINGLE_OTHER)
                                ? secSingle[wIdx]
                                : sections[wIdx].getBlockState(nlx, nly, nlz);
                        final int damp = toState.getLightDampening();
                        newLevel = fromLevel - (damp > 1 ? damp : 1);
                        if (newLevel <= curLevel) {
                            continue;
                        }
                        toEmpty = LightEngine.isEmptyShape(toState);
                        toSid = -1;
                    }
                    if (!fromEmptyShape || !toEmpty) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = true;
                            fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                            fromEmptyShape = LightEngine.isEmptyShape(fromState);
                        }
                        if ((!fromEmptyShape || !toEmpty) && isEdgeOccludedFast(fromEmptyShape, fromState, toEmpty, toState, toSid, byIdTable, d)) {
                            continue;
                        }
                    }
                }

                (toBuf != null ? toBuf : ws.getWritableBuf(toSlot))[nOff] = (byte) newLevel;
                if (newLevel > 1 && newLevel > dist) {
                    ws.enqueue(packEntry(nx, nz, ny, newLevel, DIR_SKIP_OPPOSITE[d], toEmpty));
                }

                if (emptyBelow != 0) {
                    propagateFromEmptySections(ws, nx, ny, nz, d, newLevel, emptyBelow, lightSecCount, dist);
                }
            }
        }
    }

    // Fast interior BFS step for all-air (SEC_EMPTY) sections where all 6 neighbors stay in the same empty section.
    private static void propagateInteriorEmpty(
            WorkState ws, byte[] fromBuf, int fromOff, int gx, int gy, int gz, int maxNewLevel, int dirMask) {
        for (int rem = dirMask; rem != 0; rem &= rem - 1) {
            final int d = Integer.numberOfTrailingZeros(rem);
            final int nOff = fromOff + DIR_OFF_DELTA[d];
            if (maxNewLevel > (fromBuf[nOff] & 0xFF)) {
                fromBuf[nOff] = (byte) maxNewLevel;
                if (maxNewLevel > 1) {
                    ws.enqueue(packEntry(gx + DIR_DX[d], gz + DIR_DZ[d], gy + DIR_DY[d], maxNewLevel, DIR_SKIP_OPPOSITE[d], true));
                }
            }
        }
    }

    // Shared interior-section BFS step when all 6 neighbors live inside the same flat-staged section (fx,fy,fz in 1..14)
    private static void propagateInteriorFlat(
            WorkState ws, byte[] fromBuf, short[] fromSecFlat, int fromOff,
            int gx, int gy, int gz, int fromCidx, int fromLevel, int maxNewLevel,
            int dirMask, boolean fromEmptyShape, byte[] dampTable, boolean[] emptyShapeTable, BlockState[] byIdTable) {
        if (fromCidx == 4) {
            BlockState fromState = fromEmptyShape ? AIR_STATE : null;
            boolean fromEmptyResolved = fromEmptyShape;
            for (int rem = dirMask; rem != 0; rem &= rem - 1) {
                final int d = Integer.numberOfTrailingZeros(rem);
                final int nOff = fromOff + DIR_OFF_DELTA[d];
                final int curLevel = fromBuf[nOff] & 0xFF;
                if (maxNewLevel <= curLevel) {
                    continue;
                }
                final int toSid = fromSecFlat[nOff] & 0xFFFF;
                if (toSid == 0 && fromEmptyShape) {
                    fromBuf[nOff] = (byte) maxNewLevel;
                    if (maxNewLevel > 1) {
                        ws.enqueue(packEntry(gx + DIR_DX[d], gz + DIR_DZ[d], gy + DIR_DY[d], maxNewLevel, DIR_SKIP_OPPOSITE[d], true));
                    }
                    continue;
                }
                final int newLevel = fromLevel - (dampTable[toSid] & 0xFF);
                if (newLevel <= curLevel) {
                    continue;
                }
                final boolean toEmpty = emptyShapeTable[toSid];
                if (!fromEmptyShape || !toEmpty) {
                    if (!fromEmptyResolved) {
                        fromEmptyResolved = true;
                        int fSid = fromSecFlat[fromOff] & 0xFFFF;
                        fromState = byIdTable[fSid];
                        fromEmptyShape = emptyShapeTable[fSid];
                    }
                    if ((!fromEmptyShape || !toEmpty) && isEdgeOccludedFast(fromEmptyShape, fromState, toEmpty, null, toSid, byIdTable, d)) {
                        continue;
                    }
                }
                fromBuf[nOff] = (byte) newLevel;
                if (newLevel > 1) {
                    ws.enqueue(packEntry(gx + DIR_DX[d], gz + DIR_DZ[d], gy + DIR_DY[d], newLevel, DIR_SKIP_OPPOSITE[d], toEmpty));
                }
            }
            return;
        }
        final int baseDist = (gx < 16 ? 16 - gx : (gx > 31 ? gx - 31 : 0))
                + (gz < 16 ? 16 - gz : (gz > 31 ? gz - 31 : 0));
        if (maxNewLevel <= baseDist - 1) {
            return;
        }
        BlockState fromState = fromEmptyShape ? AIR_STATE : null;
        boolean fromEmptyResolved = fromEmptyShape;
        for (int rem = dirMask; rem != 0; rem &= rem - 1) {
            final int d = Integer.numberOfTrailingZeros(rem);
            final int nOff = fromOff + DIR_OFF_DELTA[d];
            final int curLevel = fromBuf[nOff] & 0xFF;
            if (maxNewLevel <= curLevel) {
                continue;
            }
            final int nx = gx + DIR_DX[d];
            final int nz = gz + DIR_DZ[d];
            final int dist = (nx < 16 ? 16 - nx : (nx > 31 ? nx - 31 : 0))
                    + (nz < 16 ? 16 - nz : (nz > 31 ? nz - 31 : 0));
            if (maxNewLevel <= dist) {
                continue;
            }
            final int toSid = fromSecFlat[nOff] & 0xFFFF;
            if (toSid == 0 && fromEmptyShape) {
                fromBuf[nOff] = (byte) maxNewLevel;
                if (maxNewLevel > 1 && maxNewLevel > dist) {
                    ws.enqueue(packEntry(nx, nz, gy + DIR_DY[d], maxNewLevel, DIR_SKIP_OPPOSITE[d], true));
                }
                continue;
            }
            final int newLevel = fromLevel - (dampTable[toSid] & 0xFF);
            if (newLevel <= curLevel) {
                continue;
            }
            final boolean toEmpty = emptyShapeTable[toSid];
            if (!fromEmptyShape || !toEmpty) {
                if (!fromEmptyResolved) {
                    fromEmptyResolved = true;
                    int fSid = fromSecFlat[fromOff] & 0xFFFF;
                    fromState = byIdTable[fSid];
                    fromEmptyShape = emptyShapeTable[fSid];
                }
                if ((!fromEmptyShape || !toEmpty) && isEdgeOccludedFast(fromEmptyShape, fromState, toEmpty, null, toSid, byIdTable, d)) {
                    continue;
                }
            }
            fromBuf[nOff] = (byte) newLevel;
            if (newLevel > 1 && newLevel > dist) {
                ws.enqueue(packEntry(nx, nz, gy + DIR_DY[d], newLevel, DIR_SKIP_OPPOSITE[d], toEmpty));
            }
        }
    }

    private static int countEmptySectionsBelow(WorkState ws, int cidx, int lsy, int lightSecCount) {
        int lBase = cidx * lightSecCount;
        int bot = ws.colBottomSec[cidx];
        int count = 0;
        for (int s = lsy - 1; s >= bot; --s) {
            if (ws.needsLightSec[lBase + s]) {
                break;
            }
            ++count;
        }
        return count;
    }

    private static void propagateFromEmptySections(WorkState ws, int nx, int ny, int nz, int dir, int toLevel, int emptyBelow, int lightSecCount, int dist) {
        final int nlx = nx & 15;
        final int nlz = nz & 15;
        final boolean crossed = switch (dir) {
            case 2 -> nlz == 15; // NORTH
            case 3 -> nlz == 0;  // SOUTH
            case 4 -> nlx == 15; // WEST
            case 5 -> nlx == 0;  // EAST
            default -> false;
        };
        if (!crossed) return;

        final int toCidx = (nz >> 4) * 3 + (nx >> 4);
        final int lBase = toCidx * lightSecCount;
        final int startLsy = (ny >> 4) - 1;
        final int endLsy = Math.max(0, startLsy - emptyBelow + 1);
        final int xzOff = (nlz << 4) | nlx;
        final int skipOpp = DIR_SKIP_OPPOSITE[dir];

        for (int s = startLsy; s >= endLsy; --s) {
            int slot = lBase + s;
            if (!ws.needsLightSec[slot]) continue;
            byte[] buf = ws.getWritableBuf(slot);
            int baseGy = s << 4;
            for (int ly = 15; ly >= 0; --ly) {
                int offset = (ly << 8) | xzOff;
                if ((buf[offset] & 255) >= toLevel) continue;
                buf[offset] = (byte) toLevel;
                if (toLevel > 1 && toLevel > dist) {
                    ws.enqueue(packEntry(nx, nz, baseGy + ly, toLevel, skipOpp, true));
                }
            }
        }
    }

    private static DataLayer @Nullable [] computeBlockLight(WorkState ws, int minLightSec, int worldSecCount, int lightSecCount) {
        ws.hasNeighborSkyPrune = false;
        final int maxLightHeight = lightSecCount << 4;
        final boolean[] needsLightSec = ws.needsLightSec;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;

        ws.qHead = 0;
        ws.qTail = 0;
        boolean anyCenterSource = false;

        // 1. Seed emissive blocks from 3x3 neighborhood (skipping empty, solid-opaque, and non-emissive sections in O(1))
        for (int gzC = 0; gzC < 3; ++gzC) {
            int baseGz = gzC << 4;
            int lzMin = (gzC == 0) ? 2 : 0;
            int lzMax = (gzC == 2) ? 13 : 15;
            for (int gxC = 0; gxC < 3; ++gxC) {
                int baseGx = gxC << 4;
                int lxMin = (gxC == 0) ? 2 : 0;
                int lxMax = (gxC == 2) ? 13 : 15;
                int cidx = gzC * 3 + gxC;
                int wBase = cidx * worldSecCount;
                int lBase = cidx * lightSecCount;

                for (int s = 0; s < worldSecCount; ++s) {
                    byte kind = secKind[wBase + s];
                    if (kind == SEC_EMPTY || kind == SEC_SINGLE_OPAQUE) {
                        continue;
                    }
                    int lsy = s + 1;
                    int slot = lBase + lsy;
                    if (!needsLightSec[slot]) {
                        continue;
                    }
                    int baseGy = lsy << 4;

                    if (kind == SEC_SINGLE_OTHER) {
                        BlockState st = secSingle[wBase + s];
                        int em = st.getLightEmission();
                        if (em <= 0) continue;
                        boolean emptyShape = LightEngine.isEmptyShape(st);
                        byte[] buf = ws.getWritableBuf(slot);
                        for (int lz = lzMin; lz <= lzMax; ++lz) {
                            int gz = baseGz + lz;
                            int dz = gz < 16 ? 16 - gz : (gz > 31 ? gz - 31 : 0);
                            if (em <= dz) continue;
                            for (int lx = lxMin; lx <= lxMax; ++lx) {
                                int gx = baseGx + lx;
                                int dx = gx < 16 ? 16 - gx : (gx > 31 ? gx - 31 : 0);
                                int dist = dx + dz;
                                if (em <= dist) continue;
                                if (cidx == 4) anyCenterSource = true;
                                int xzOff = (lz << 4) | lx;
                                for (int ly = 0; ly < 16; ++ly) {
                                    int off = (ly << 8) | xzOff;
                                    if (em > (buf[off] & 0xFF)) {
                                        buf[off] = (byte) em;
                                    }
                                    if (em > 1) {
                                        ws.enqueue(packEntry(gx, gz, baseGy + ly, em, ALL_DIRS, emptyShape));
                                    }
                                }
                            }
                        }
                    } else {
                        LevelChunkSection sec = sections[wBase + s];
                        if (!sec.maybeHasEmissive()) {
                            continue;
                        }
                        short[] offsets = sec.getOrBuildEmissiveOffsets();
                        if (offsets.length == 0) {
                            continue;
                        }
                        short[] flatIds = ws.secFlatIds[wBase + s];
                        byte[] buf = null;
                        if (flatIds != null) {
                            final byte[] emTable = FlatBlockStateIndex.lightEmissionTable();
                            final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
                            for (int oi = 0, olen = offsets.length; oi < olen; ++oi) {
                                int off = offsets[oi] & 0xFFFF;
                                int lx = off & 15;
                                int lz = (off >>> 4) & 15;
                                if (lx < lxMin || lx > lxMax || lz < lzMin || lz > lzMax) continue;
                                int sid = flatIds[off] & 0xFFFF;
                                int em = emTable[sid] & 0xFF;
                                if (em == 0) continue;
                                int gx = baseGx + lx;
                                int gz = baseGz + lz;
                                int dx = gx < 16 ? 16 - gx : (gx > 31 ? gx - 31 : 0);
                                int dz = gz < 16 ? 16 - gz : (gz > 31 ? gz - 31 : 0);
                                int dist = dx + dz;
                                if (em > dist) {
                                    if (buf == null) {
                                        buf = ws.getWritableBuf(slot);
                                    }
                                    if (cidx == 4) anyCenterSource = true;
                                    if (em > (buf[off] & 0xFF)) {
                                        buf[off] = (byte) em;
                                    }
                                    if (em > 1) {
                                        ws.enqueue(packEntry(gx, gz, baseGy + (off >>> 8), em, ALL_DIRS, emptyShapeTable[sid]));
                                    }
                                }
                            }
                        } else {
                            for (int oi = 0, olen = offsets.length; oi < olen; ++oi) {
                                int off = offsets[oi] & 0xFFFF;
                                int lx = off & 15;
                                int lz = (off >>> 4) & 15;
                                if (lx < lxMin || lx > lxMax || lz < lzMin || lz > lzMax) continue;
                                int ly = off >>> 8;
                                BlockState st = sec.getBlockState(lx, ly, lz);
                                int em = st.getLightEmission();
                                if (em == 0) continue;
                                int gx = baseGx + lx;
                                int gz = baseGz + lz;
                                int dx = gx < 16 ? 16 - gx : (gx > 31 ? gx - 31 : 0);
                                int dz = gz < 16 ? 16 - gz : (gz > 31 ? gz - 31 : 0);
                                int dist = dx + dz;
                                if (em > dist) {
                                    if (buf == null) {
                                        buf = ws.getWritableBuf(slot);
                                    }
                                    if (cidx == 4) anyCenterSource = true;
                                    if (em > (buf[off] & 0xFF)) {
                                        buf[off] = (byte) em;
                                    }
                                    if (em > 1) {
                                        ws.enqueue(packEntry(gx, gz, baseGy + ly, em, ALL_DIRS, LightEngine.isEmptyShape(st)));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (ws.qTail == 0 && !anyCenterSource) {
            // Fast path: zero emissive blocks can reach center chunk (common ~60% of Overworld chunks)
            return null;
        }

        // 2. Drain BlockLight BFS queue
        drainBlockQueue(ws, worldSecCount, lightSecCount, maxLightHeight);

        return extractCenterLayers(ws, lightSecCount, false);
    }

    private static void drainBlockQueue(WorkState ws, int worldSecCount, int lightSecCount, int maxLightHeight) {
        final boolean[] needsLightSec = ws.needsLightSec;
        final byte[] secFill = ws.secFill;
        final byte[][] secBufs = ws.secBufs;
        final LevelChunkSection[] sections = ws.sections;
        final byte[] secKind = ws.secKind;
        final BlockState[] secSingle = ws.secSingle;
        final short[][] secFlatIds = ws.secFlatIds;
        final byte[] dampTable = FlatBlockStateIndex.lightDampTable();
        final boolean[] emptyShapeTable = FlatBlockStateIndex.emptyShapeTable();
        final BlockState[] byIdTable = FlatBlockStateIndex.byIdTable();

        while (ws.qHead < ws.qTail) {
            final int entry = ws.queue[ws.qHead++];
            final int gx = entry & 63;
            final int gz = (entry >>> 6) & 63;
            final int gy = (entry >>> 12) & 511;
            final int fromLevel = (entry >>> 21) & 15;
            final int dirMask = (entry >>> 25) & 63;
            boolean fromEmptyShape = entry < 0;

            final int fromCidx = (gz >> 4) * 3 + (gx >> 4);
            final int fromLsy = gy >> 4;
            final int fromSlot = fromCidx * lightSecCount + fromLsy;
            final int fx = gx & 15;
            final int fy = gy & 15;
            final int fz = gz & 15;
            final int fromOff = (fy << 8) | (fz << 4) | fx;
            final byte[] fromBuf = secBufs[fromSlot];
            final int curFromLevel = (fromBuf != null) ? (fromBuf[fromOff] & 0xFF) : (secFill[fromSlot] & 0xFF);
            if (curFromLevel != fromLevel) {
                continue;
            }

            final int maxNewLevel = fromLevel - 1;
            final int fromWorldSec = fromLsy - 1;
            final int fromWIdx = (fromWorldSec >= 0 && fromWorldSec < worldSecCount) ? (fromCidx * worldSecCount + fromWorldSec) : -1;
            final short[] fromSecFlat = fromWIdx >= 0 ? secFlatIds[fromWIdx] : null;

            // PillowMC: interior-section fast path for BlockLight BFS (same section & flatIds array)
            if (fromSecFlat != null && fromBuf != null && fx > 0 && fx < 15 && fy > 0 && fy < 15 && fz > 0 && fz < 15) {
                propagateInteriorFlat(ws, fromBuf, fromSecFlat, fromOff, gx, gy, gz, fromCidx, fromLevel, maxNewLevel, dirMask, fromEmptyShape, dampTable, emptyShapeTable, byIdTable);
                continue;
            }

            BlockState fromState = fromEmptyShape ? AIR_STATE : null;
            boolean fromEmptyResolved = fromEmptyShape;
            final byte fromSecKind = fromWIdx >= 0 ? secKind[fromWIdx] : SEC_EMPTY;
            final int gxBase = gx & ~15;
            final int gyBase = gy & ~15;
            final int gzBase = gz & ~15;

            for (int rem = dirMask; rem != 0; rem &= rem - 1) {
                final int d = Integer.numberOfTrailingZeros(rem);

                final int nx = gx + DIR_DX[d];
                final int ny = gy + DIR_DY[d];
                final int nz = gz + DIR_DZ[d];
                if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxLightHeight) {
                    continue;
                }

                final int dx = nx < 16 ? 16 - nx : (nx > 31 ? nx - 31 : 0);
                final int dz = nz < 16 ? 16 - nz : (nz > 31 ? nz - 31 : 0);
                final int dist = dx + dz;
                if (maxNewLevel <= dist) {
                    continue;
                }

                final boolean sameSec = ((nx & ~15) == gxBase) && ((ny & ~15) == gyBase) && ((nz & ~15) == gzBase);
                final int toCidx;
                final int toLsy;
                final int toSlot;
                if (sameSec) {
                    toCidx = fromCidx;
                    toLsy = fromLsy;
                    toSlot = fromSlot;
                } else {
                    toCidx = (nz >> 4) * 3 + (nx >> 4);
                    toLsy = ny >> 4;
                    toSlot = toCidx * lightSecCount + toLsy;
                    if (!needsLightSec[toSlot]) {
                        continue;
                    }
                }

                final int nlx = nx & 15;
                final int nly = ny & 15;
                final int nlz = nz & 15;
                if (ws.hasNeighborSkyPrune && toCidx != 4 && ny >= ws.neighborSkyMinY[(toCidx << 8) | (nlz << 4) | nlx]) {
                    continue;
                }
                final int nOff = (nly << 8) | (nlz << 4) | nlx;
                final byte[] toBuf = secBufs[toSlot];
                final int curLevel = (toBuf != null) ? (toBuf[nOff] & 0xFF) : (secFill[toSlot] == FILL_FIFTEEN ? 15 : 0);
                if (maxNewLevel <= curLevel) {
                    continue;
                }

                final int newLevel;
                final boolean toEmpty;
                final int wIdx;
                final byte kind;
                if (sameSec) {
                    wIdx = fromWIdx;
                    kind = fromSecKind;
                } else {
                    int toWorldSec = toLsy - 1;
                    if (toWorldSec < 0 || toWorldSec >= worldSecCount) {
                        wIdx = -1;
                        kind = SEC_EMPTY;
                    } else {
                        wIdx = toCidx * worldSecCount + toWorldSec;
                        kind = secKind[wIdx];
                    }
                }
                if (wIdx < 0 || kind == SEC_EMPTY) {
                    if (!fromEmptyShape) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = true;
                            fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                            fromEmptyShape = LightEngine.isEmptyShape(fromState);
                        }
                        if (!fromEmptyShape && isEdgeOccludedFast(false, fromState, true, AIR_STATE, -1, byIdTable, d)) {
                            continue;
                        }
                    }
                    newLevel = maxNewLevel;
                    toEmpty = true;
                } else if (kind == SEC_SINGLE_OPAQUE) {
                    continue;
                } else {
                    final short[] toFlat = sameSec ? fromSecFlat : secFlatIds[wIdx];
                    final BlockState toState;
                    final int toSid;
                    if (toFlat != null) {
                        toSid = toFlat[nOff] & 0xFFFF;
                        newLevel = fromLevel - (dampTable[toSid] & 0xFF);
                        if (newLevel <= curLevel) {
                            continue;
                        }
                        toEmpty = emptyShapeTable[toSid];
                        toState = null;
                    } else {
                        toState = (kind == SEC_SINGLE_OTHER)
                                ? secSingle[wIdx]
                                : sections[wIdx].getBlockState(nlx, nly, nlz);
                        final int damp = toState.getLightDampening();
                        newLevel = fromLevel - (damp > 1 ? damp : 1);
                        if (newLevel <= curLevel) {
                            continue;
                        }
                        toEmpty = LightEngine.isEmptyShape(toState);
                        toSid = -1;
                    }
                    if (!fromEmptyShape || !toEmpty) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = true;
                            fromState = getBlockStateFast(sections, secKind, secSingle, secFlatIds, byIdTable, fromCidx, fromWorldSec, worldSecCount, fx, fy, fz);
                            fromEmptyShape = LightEngine.isEmptyShape(fromState);
                        }
                        if ((!fromEmptyShape || !toEmpty) && isEdgeOccludedFast(fromEmptyShape, fromState, toEmpty, toState, toSid, byIdTable, d)) {
                            continue;
                        }
                    }
                }

                (toBuf != null ? toBuf : ws.getWritableBuf(toSlot))[nOff] = (byte) newLevel;
                if (newLevel > 1 && newLevel > dist) {
                    ws.enqueue(packEntry(nx, nz, ny, newLevel, DIR_SKIP_OPPOSITE[d], toEmpty));
                }
            }
        }
    }

    private static DataLayer[] extractCenterLayers(WorkState ws, int lightSecCount, boolean includeUniformZero) {
        final int centerBase = 4 * lightSecCount;
        final boolean[] needsLightSec = ws.needsLightSec;
        final byte[] secFill = ws.secFill;
        final byte[][] secBufs = ws.secBufs;
        DataLayer[] layers = new DataLayer[lightSecCount];

        for (int lsy = 0; lsy < lightSecCount; ++lsy) {
            int slot = centerBase + lsy;
            if (!needsLightSec[slot]) continue;

            byte fill = secFill[slot];
            if (fill == FILL_ZERO) {
                if (includeUniformZero) {
                    layers[lsy] = new DataLayer(0);
                }
            } else if (fill == FILL_FIFTEEN) {
                layers[lsy] = new DataLayer(15);
            } else {
                byte[] src = secBufs[slot];
                // Check uniformity while packing nibbles (exact DataLayer format: low nibble = even index, high nibble = odd index)
                int first = src[0] & 15;
                boolean uniform = true;
                for (int i = 1; i < 4096; ++i) {
                    if ((src[i] & 15) != first) {
                        uniform = false;
                        break;
                    }
                }
                if (uniform) {
                    if (first != 0 || includeUniformZero) {
                        layers[lsy] = new DataLayer(first);
                    }
                } else {
                    byte[] packBuf = ws.packBuf;
                    for (int i = 0; i < 2048; ++i) {
                        int j = i << 1;
                        packBuf[i] = (byte) ((src[j] & 15) | ((src[j + 1] & 15) << 4));
                    }
                    layers[lsy] = DataLayer.fromStorageCopy(packBuf);
                }
            }
        }
        return layers;
    }

    private static BlockState getBlockStateFast(LevelChunkSection[] sections, byte[] secKind, BlockState[] secSingle, short[][] secFlatIds, BlockState[] byIdTable, int cidx, int worldSec, int worldSecCount, int lx, int ly, int lz) {
        if (worldSec < 0 || worldSec >= worldSecCount) {
            return AIR_STATE;
        }
        int wIdx = cidx * worldSecCount + worldSec;
        short[] flat = secFlatIds[wIdx];
        if (flat != null) {
            return byIdTable[flat[(ly << 8) | (lz << 4) | lx] & 0xFFFF];
        }
        byte kind = secKind[wIdx];
        if (kind == SEC_EMPTY) {
            return AIR_STATE;
        }
        if (kind != SEC_MIXED) {
            return secSingle[wIdx];
        }
        return sections[wIdx].getBlockState(lx, ly, lz);
    }

    private static boolean isEdgeOccludedFast(boolean fromEmpty, BlockState fromState, boolean toEmpty, BlockState toState, int toSid, BlockState[] byIdTable, int d) {
        final short[] faceMaskTable = FlatBlockStateIndex.faceOcclusionMaskTable();
        final int fSid = fromEmpty ? -1 : FlatBlockStateIndex.idOf(fromState);
        final int fromMask = fromEmpty ? 0 : (fSid >= 0 ? (faceMaskTable[fSid] & 0xFFFF) : -1);
        final int tSid = toEmpty ? -1 : (toSid >= 0 ? toSid : FlatBlockStateIndex.idOf(toState));
        final int toMask = toEmpty ? 0 : (tSid >= 0 ? (faceMaskTable[tSid] & 0xFFFF) : -1);
        if (fromMask >= 0 && toMask >= 0) {
            final int dBit = 1 << d;
            final int oBit = 1 << (d ^ 1);
            if (((fromMask & (dBit << 6)) != 0) || ((toMask & (oBit << 6)) != 0)) {
                return true;
            }
            if (((fromMask & dBit) == 0) || ((toMask & oBit) == 0)) {
                return false;
            }
            // Both faces are partial non-empty, non-full shapes (e.g. adjacent SNOW layers / slabs / stairs):
            // lock-free 4096-entry direct-mapped cache keyed by (fSid, tSid, d) eliminates Shapes.faceShapeOccludes!
            if (fSid >= 0 && tSid >= 0) {
                final long entryKey = (((long) fSid << 20) | ((long) tSid << 4) | d) + 1L;
                final int slot = (int) (((entryKey ^ (entryKey >>> 17)) * 0x9E3779B97F4A7C15L) >>> 52);
                final long cached = (long) CACHE_WORD.getOpaque(PAIR_OCCLUDE_CACHE, slot);
                if ((cached & 0x3FFFFFFFFFFFFFFFL) == entryKey) {
                    return (cached & (1L << 62)) != 0L;
                }
                final BlockState ts = toState != null ? toState : byIdTable[toSid];
                final boolean occ = shapeOccludes(fromState, ts, DIRECTIONS[d]);
                CACHE_WORD.setOpaque(PAIR_OCCLUDE_CACHE, slot, occ ? (entryKey | (1L << 62)) : entryKey);
                return occ;
            }
        }
        final BlockState ts = toState != null ? toState : byIdTable[toSid];
        return shapeOccludes(fromState, ts, DIRECTIONS[d]);
    }

    private static boolean shapeOccludes(BlockState fromState, BlockState toState, Direction direction) {
        return Shapes.faceShapeOccludes(
                LightEngine.getOcclusionShape(fromState, direction),
                LightEngine.getOcclusionShape(toState, direction.getOpposite()));
    }

    private static int getLight(byte[] secFill, byte[][] secBufs, int slot, int lx, int ly, int lz) {
        byte fill = secFill[slot];
        if (fill == FILL_ARRAY) {
            return secBufs[slot][(ly << 8) | (lz << 4) | lx] & 0xFF;
        }
        return fill == FILL_FIFTEEN ? 15 : 0;
    }

    private static int packEntry(int gx, int gz, int gy, int level, int dirMask, boolean fromEmptyShape) {
        int v = (gx & 63) | ((gz & 63) << 6) | ((gy & 511) << 12) | ((level & 15) << 21) | ((dirMask & 63) << 25);
        return fromEmptyShape ? (v | Integer.MIN_VALUE) : v;
    }

    private static final class WorkState {
        final ChunkAccess[] chunks = new ChunkAccess[9];
        final int[] colTopSec = new int[9];
        final java.lang.foreign.MemorySegment colTopSecSeg = java.lang.foreign.MemorySegment.ofArray(colTopSec);
        final int[] colBottomSec = new int[9];
        final int[] colNonEmptyMask = new int[9];
        final int[] colHorizMask = new int[9];
        final int[] skyH = new int[48 * 48];
        final int[] centerSkyH = new int[256];
        final java.lang.foreign.MemorySegment centerSkyHSeg = java.lang.foreign.MemorySegment.ofArray(centerSkyH);
        final int[] northEdgeH = new int[16];
        final java.lang.foreign.MemorySegment northEdgeHSeg = java.lang.foreign.MemorySegment.ofArray(northEdgeH);
        final int[] southEdgeH = new int[16];
        final java.lang.foreign.MemorySegment southEdgeHSeg = java.lang.foreign.MemorySegment.ofArray(southEdgeH);
        final int[] westEdgeH = new int[16];
        final java.lang.foreign.MemorySegment westEdgeHSeg = java.lang.foreign.MemorySegment.ofArray(westEdgeH);
        final int[] eastEdgeH = new int[16];
        final java.lang.foreign.MemorySegment eastEdgeHSeg = java.lang.foreign.MemorySegment.ofArray(eastEdgeH);
        final byte[] packBuf = new byte[2048];
        final java.lang.foreign.MemorySegment packBufSeg = java.lang.foreign.MemorySegment.ofArray(packBuf);
        long[] outKeys = new long[64];
        DataLayer[] outLayers = new DataLayer[64];

        int pushOut(int idx, long key, DataLayer layer) {
            if (idx == this.outKeys.length) {
                int next = this.outKeys.length << 1;
                this.outKeys = Arrays.copyOf(this.outKeys, next);
                this.outLayers = Arrays.copyOf(this.outLayers, next);
            }
            this.outKeys[idx] = key;
            this.outLayers[idx] = layer;
            return idx + 1;
        }

        int allocWorldSecs;
        int allocLightSecs;
        LevelChunkSection[] sections;
        byte[] secKind;
        java.lang.foreign.MemorySegment secKindSeg = java.lang.foreign.MemorySegment.NULL;
        BlockState[] secSingle;
        short[][] secFlatIds;
        boolean[] secNonEmpty;
        boolean[] needsLightSec;
        byte[] secFill;
        java.lang.foreign.MemorySegment secFillSeg = java.lang.foreign.MemorySegment.NULL;
        byte[][] secBufs;

        // Track dirty slots with allocated byte[4096] buffers for O(dirty) cleanup
        int[] dirtySlots = new int[64];
        java.lang.foreign.MemorySegment dirtySlotsSeg = java.lang.foreign.MemorySegment.ofArray(dirtySlots);
        int dirtyCount = 0;

        // Reusable pool of zeroed byte[4096] buffers
        byte[][] freeBufs = new byte[64][];
        int freeCount = 0;

        // Flat dynamic int queue
        int[] queue = new int[65536];
        java.lang.foreign.MemorySegment queueSeg = java.lang.foreign.MemorySegment.ofArray(queue);
        int qHead;
        int qTail;

        // Native FFM contiguous BFS slab scratch (allocated lazily only when native BFS runs)
        final LevelChunk[] watchedNeighbors = new LevelChunk[8];
        final int[] watchedEpochs = new int[8];
        final long[] watchedModSums = new long[8];
        final int[] neighborSkyMinY = new int[9 * 256];
        final java.lang.foreign.MemorySegment neighborSkyMinYSeg = java.lang.foreign.MemorySegment.ofArray(neighborSkyMinY);
        boolean hasNeighborSkyPrune;
        final int[] nativeState = new int[4];
        final java.lang.foreign.MemorySegment nativeStateSeg = java.lang.foreign.MemorySegment.ofArray(nativeState);
        boolean usingLightSlab;
        byte[] lightSlab = new byte[0];
        java.lang.foreign.MemorySegment lightSlabSeg = java.lang.foreign.MemorySegment.ofArray(lightSlab);
        int lightSlabCap;
        int[] slotToSlab = new int[0];
        java.lang.foreign.MemorySegment slotToSlabSeg = java.lang.foreign.MemorySegment.ofArray(slotToSlab);
        int[] wIdxToFlatSlab = new int[0];
        java.lang.foreign.MemorySegment wIdxToFlatSlabSeg = java.lang.foreign.MemorySegment.ofArray(wIdxToFlatSlab);
        short[] flatSlab = new short[0];
        java.lang.foreign.MemorySegment flatSlabSeg = java.lang.foreign.MemorySegment.ofArray(flatSlab);
        int flatSlabCap;
        int flatSlabUsed;
        boolean flatSlabInitialized;
        long[] spreadWork = new long[0];
        java.lang.foreign.MemorySegment spreadWorkSeg = java.lang.foreign.MemorySegment.ofArray(spreadWork);

        void growSpreadWork(int longs) {
            this.spreadWork = Arrays.copyOf(this.spreadWork, longs);
            this.spreadWorkSeg = java.lang.foreign.MemorySegment.ofArray(this.spreadWork);
        }

        void growQueue() {
            this.queue = Arrays.copyOf(this.queue, this.queue.length << 1);
            this.queueSeg = java.lang.foreign.MemorySegment.ofArray(this.queue);
        }

        void ensureSlabCapacity(int minCap, int lTotal, int wTotal) {
            if (this.slotToSlab.length < lTotal) {
                this.slotToSlab = new int[Math.max(lTotal, 288)];
                this.slotToSlabSeg = java.lang.foreign.MemorySegment.ofArray(this.slotToSlab);
            }
            if (this.wIdxToFlatSlab.length < wTotal) {
                this.wIdxToFlatSlab = new int[Math.max(wTotal, 270)];
                this.wIdxToFlatSlabSeg = java.lang.foreign.MemorySegment.ofArray(this.wIdxToFlatSlab);
            }
            if (this.lightSlabCap < minCap) {
                int newCap = Math.max(minCap, Math.max(LOW_HEAP ? 16 : 32, this.lightSlabCap << 1));
                this.lightSlab = Arrays.copyOf(this.lightSlab, newCap << 12);
                this.lightSlabSeg = java.lang.foreign.MemorySegment.ofArray(this.lightSlab);
                this.lightSlabCap = newCap;
            }
            if (this.dirtySlots.length < this.lightSlabCap) {
                this.dirtySlots = Arrays.copyOf(this.dirtySlots, this.lightSlabCap);
                this.dirtySlotsSeg = java.lang.foreign.MemorySegment.ofArray(this.dirtySlots);
            }
        }

        void ensureFlatSlabCapacity(int minCap) {
            if (this.flatSlabCap < minCap) {
                int newCap = Math.max(minCap, Math.max(16, this.flatSlabCap << 1));
                this.flatSlab = Arrays.copyOf(this.flatSlab, newCap << 12);
                this.flatSlabSeg = java.lang.foreign.MemorySegment.ofArray(this.flatSlab);
                this.flatSlabCap = newCap;
            }
        }

        int allocateWritableSlabSlot(int toSlot, int lTotal, int wTotal) {
            if (this.dirtyCount >= this.lightSlabCap) {
                this.ensureSlabCapacity(this.lightSlabCap << 1, lTotal, wTotal);
            }
            int idx = this.dirtyCount;
            this.dirtySlots[this.dirtyCount++] = toSlot;
            this.slotToSlab[toSlot] = idx;
            int base = idx << 12;
            byte fillVal = this.secFill[toSlot] == FILL_FIFTEEN ? (byte) 15 : (byte) 0;
            Arrays.fill(this.lightSlab, base, base + 4096, fillVal);
            this.secFill[toSlot] = FILL_ARRAY;
            return idx;
        }

        void prepare(int worldSecCount, int lightSecCount) {
            if (worldSecCount > this.allocWorldSecs || lightSecCount > this.allocLightSecs) {
                this.allocWorldSecs = Math.max(worldSecCount, 24);
                this.allocLightSecs = Math.max(lightSecCount, 26);
                int wTotal = 9 * this.allocWorldSecs;
                int lTotal = 9 * this.allocLightSecs;
                this.sections = new LevelChunkSection[wTotal];
                this.secKind = new byte[wTotal];
                this.secKindSeg = java.lang.foreign.MemorySegment.ofArray(this.secKind);
                this.secSingle = new BlockState[wTotal];
                this.secFlatIds = new short[wTotal][];
                this.secNonEmpty = new boolean[lTotal];
                this.needsLightSec = new boolean[lTotal];
                this.secFill = new byte[lTotal];
                this.secFillSeg = java.lang.foreign.MemorySegment.ofArray(this.secFill);
                this.secBufs = new byte[lTotal][];
            } else {
                Arrays.fill(this.secFill, 0, 9 * lightSecCount, FILL_ZERO);
            }
            this.dirtyCount = 0;
            this.hasNeighborSkyPrune = false;
        }

        byte[] getWritableBuf(int slot) {
            byte fill = this.secFill[slot];
            if (fill == FILL_ARRAY) {
                return this.secBufs[slot];
            }
            byte[] buf;
            if (this.freeCount > 0) {
                buf = this.freeBufs[--this.freeCount];
                this.freeBufs[this.freeCount] = null;
            } else {
                buf = new byte[4096];
            }
            if (fill == FILL_FIFTEEN) {
                Arrays.fill(buf, (byte) 15);
            }
            this.secFill[slot] = FILL_ARRAY;
            this.secBufs[slot] = buf;
            if (this.dirtyCount == this.dirtySlots.length) {
                this.dirtySlots = Arrays.copyOf(this.dirtySlots, this.dirtySlots.length * 2);
                this.dirtySlotsSeg = java.lang.foreign.MemorySegment.ofArray(this.dirtySlots);
            }
            this.dirtySlots[this.dirtyCount++] = slot;
            return buf;
        }

        private static final boolean LOW_HEAP = Runtime.getRuntime().maxMemory() <= 1024L * 1024L * 1024L;
        private static final int MAX_FREE_BUFS = LOW_HEAP ? 16 : 64;

        void release(int lightSecCount) {
            this.resetBuffers(lightSecCount);
            if (LOW_HEAP) {
                if (this.queue.length > 65536) {
                    this.queue = new int[65536];
                    this.queueSeg = java.lang.foreign.MemorySegment.ofArray(this.queue);
                }
                if (this.lightSlabCap > 16) {
                    this.lightSlab = new byte[0];
                    this.lightSlabSeg = java.lang.foreign.MemorySegment.ofArray(this.lightSlab);
                    this.lightSlabCap = 0;
                }
                if (this.flatSlabCap > 16) {
                    this.flatSlab = new short[0];
                    this.flatSlabSeg = java.lang.foreign.MemorySegment.ofArray(this.flatSlab);
                    this.flatSlabCap = 0;
                }
                if (this.spreadWork.length > 1 << 18) {
                    this.spreadWork = new long[0];
                    this.spreadWorkSeg = java.lang.foreign.MemorySegment.ofArray(this.spreadWork);
                }
            }
            Arrays.fill(this.chunks, null);
            Arrays.fill(this.watchedNeighbors, null);
            Arrays.fill(this.sections, null);
            Arrays.fill(this.secSingle, null);
            Arrays.fill(this.secFlatIds, null);
            Arrays.fill(this.outLayers, null);
        }

        void resetBuffers(int lightSecCount) {
            for (int i = 0; i < this.dirtyCount; ++i) {
                int slot = this.dirtySlots[i];
                byte[] buf = this.secBufs[slot];
                this.secBufs[slot] = null;
                if (buf != null) {
                    if (this.freeCount < MAX_FREE_BUFS) {
                        Arrays.fill(buf, (byte) 0);
                        if (this.freeCount == this.freeBufs.length) {
                            this.freeBufs = Arrays.copyOf(this.freeBufs, Math.min(MAX_FREE_BUFS, this.freeBufs.length * 2));
                        }
                        this.freeBufs[this.freeCount++] = buf;
                    }
                }
            }
            this.dirtyCount = 0;
            this.usingLightSlab = false;
            this.hasNeighborSkyPrune = false;
            Arrays.fill(this.secFill, 0, 9 * lightSecCount, FILL_ZERO);
        }

        void enqueue(int packed) {
            int t = this.qTail;
            if (t == this.queue.length) {
                this.growQueue();
            }
            this.queue[t] = packed;
            this.qTail = t + 1;
        }
    }
}
