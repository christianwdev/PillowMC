#ifndef PILLOW_SIMD_H
#define PILLOW_SIMD_H

#include <stdint.h>

#if defined(_WIN32) || defined(__CYGWIN__)
#  define PILLOW_API __declspec(dllexport)
#else
#  define PILLOW_API __attribute__((visibility("default")))
#endif

/* ISA bitmask returned by pillow_simd_info() */
#define PILLOW_ISA_SCALAR 0
#define PILLOW_ISA_SSE2   1
#define PILLOW_ISA_AVX2   2
#define PILLOW_ISA_NEON   4
#define PILLOW_ISA_AVX512 8

#ifdef __cplusplus
extern "C" {
#endif

PILLOW_API int32_t pillow_simd_info(void);

PILLOW_API void pillow_perlin_volume_3d(
        float *raw,
        const int32_t *perm512,
        const float *permGx,
        const float *permGy,
        const float *permGz,
        const int32_t *xPerm0,
        const int32_t *xPerm1,
        const float *xFrac,
        const float *xSmooth,
        const int32_t *zFloor,
        const float *zFrac,
        const float *zSmooth,
        const float *yFrac,
        const float *ySmooth,
        const int32_t *runYFloor,
        const int32_t *runEnd,
        int32_t sizeX,
        int32_t sizeY,
        int32_t sizeZ,
        int32_t runCount,
        float amplitude,
        int32_t xOuter);

PILLOW_API void pillow_smeared_masked(
        float *raw,
        const int32_t *perm512,
        const float *permGx,
        const float *permGy,
        const float *permGz,
        const int32_t *xPerm0,
        const int32_t *xPerm1,
        const float *xFrac,
        const float *xSmooth,
        const int32_t *zFloor,
        const float *zFrac,
        const float *zSmooth,
        const int32_t *yFloorArr,
        const float *yFudged,
        const float *ySmooth,
        const int32_t *colActiveCount,
        const int32_t *colActiveY,
        int32_t sizeX,
        int32_t sizeY,
        int32_t sizeZ,
        float amplitude,
        int32_t xOuter);

PILLOW_API void pillow_perlin_shifted_y0(
        const double *xs,
        const double *zs,
        float *out,
        int32_t count,
        double freq,
        float amp,
        double offsetX,
        double offsetZ,
        float y0Smooth,
        const int32_t *p0,
        const int32_t *p1,
        const float *g4);

PILLOW_API void pillow_range_choice_blend_const(
        const float *in,
        float *out,
        int32_t count,
        float minInc,
        float maxExc,
        float inConst);

PILLOW_API void pillow_trilinear_interp_4x8x4(
        const float *cells,
        float *out,
        int32_t outSizeX,
        int32_t outSizeY,
        int32_t outSizeZ,
        int32_t cellSizeXCount,
        int32_t cellSizeYCount,
        int32_t cellSizeZCount,
        int32_t k1,
        int32_t l1,
        int32_t i2,
        int32_t offX,
        int32_t offY,
        int32_t offZ);

PILLOW_API void pillow_trilinear_interp_4x8x4_clipped_y(
        const float *cells,
        float *out,
        int32_t outSizeX,
        int32_t outSizeY,
        int32_t outSizeZ,
        int32_t cellSizeXCount,
        int32_t cellSizeYCount,
        int32_t cellSizeZCount,
        int32_t k1,
        int32_t l1,
        int32_t i2,
        int32_t offX,
        int32_t offY,
        int32_t offZ);

/**
 * Unpacks {@code wordCount} 64-bit words of 4-bit packed integers into {@code wordCount * 16} ints.
 * Preconditions: caller must validate {@code wordCount >= 0}, {@code raw} has at least {@code wordCount}
 * elements, {@code out} has at least {@code wordCount * 16} elements, and host target is little-endian
 * (x86-64 / ARM64) matching the SIMD nibble byte layout.
 */
PILLOW_API void pillow_bitstorage_unpack_4(
        const int64_t *raw,
        int32_t *out,
        int32_t wordCount);

/* Wave 14: cold-start & steady-state native worldgen kernels */
PILLOW_API void pillow_upscale_trilinear_4x8x4(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t cyCount,
        int32_t czCount,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ);

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t cyCount,
        int32_t czCount,
        int32_t minCellOutY,
        int32_t outSizeY,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ);

PILLOW_API void pillow_upscale_trilinear_4x8x4_squeeze(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t cyCount,
        int32_t czCount,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ,
        int32_t hasMul,
        float mul);

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t cyCount,
        int32_t czCount,
        int32_t minCellOutY,
        int32_t outSizeY,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ,
        int32_t hasMul,
        float mul);

PILLOW_API void pillow_upscale_bilinear_2d_4x4(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t czCount,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ);

PILLOW_API void pillow_unary_squeeze(
        float *buf,
        int32_t count,
        int32_t hasMul,
        float mul);

PILLOW_API void pillow_beardifier_volume(
        float *raw,
        int32_t volMinX,
        int32_t volMinY,
        int32_t volMinZ,
        int32_t stepX,
        int32_t stepY,
        int32_t stepZ,
        int32_t sizeX,
        int32_t sizeY,
        int32_t sizeZ,
        int32_t xOuter,
        const int32_t *pieces,
        int32_t pieceCount,
        const int32_t *juncs,
        int32_t juncCount,
        const float *beardKernel,
        const float *beardThin08,
        const float *beardJunc04);

PILLOW_API int32_t pillow_pack_flat_cells(
        const uint16_t *flatIds,
        const uint8_t *index,
        int32_t indexLen,
        uint64_t *rawLongs,
        int32_t memBits);

PILLOW_API int32_t pillow_climate_prepare_cols_5d(
        const int32_t *bounds,
        const int64_t *offSq,
        const int32_t *childStart,
        const int32_t *childEnd,
        int32_t nodeCount,
        int32_t targetDepth0,
        int32_t targetDepth1,
        int32_t depthHiDelta,
        const int32_t *exceptions,
        int32_t excLen,
        const int64_t *t0Arr,
        const int64_t *t1Arr,
        const int64_t *t2Arr,
        const int64_t *t3Arr,
        const int64_t *t5Arr,
        int32_t colCount,
        int32_t *g0Node,
        int64_t *g0D5,
        uint8_t *g0Tied,
        int32_t *g1Node,
        int64_t *g1D5,
        uint8_t *g1Tied,
        int64_t *excD5,
        int32_t *prevGroupHints);

/*
 * Wave 17B: Full-chunk 2D-climate + 3D-depth RTree biome grid resolver.
 * Quantizes b0..b3/b5, runs 5D depth-group RTree search per column, computes minExcD5 fast-skip,
 * and resolves all colCount*sizeY cells into outNodeIdx (-1 on tie or out-of-range).
 * Returns 1 on success with zero ties, 2 on success with >=1 tie, 0 on fallback.
 */
PILLOW_API int32_t pillow_climate_resolve_grid_264(
        const int32_t *bounds,
        const int64_t *offSq,
        const int32_t *childStart,
        const int32_t *childEnd,
        int32_t nodeCount,
        int32_t targetDepth0,
        int32_t targetDepth1,
        int32_t depthHiDelta,
        const int32_t *exceptions,
        const int32_t *excLo,
        const int32_t *excHi,
        int32_t excLen,
        const float *b0,
        const float *b1,
        const float *b2,
        const float *b3,
        const float *b4,
        const float *b5,
        int32_t colCount,
        int32_t sizeY,
        int32_t depth2D,
        int64_t *t0Arr,
        int64_t *t1Arr,
        int64_t *t2Arr,
        int64_t *t3Arr,
        int64_t *t5Arr,
        int32_t *outNodeIdx,
        int32_t *prevGroupHints);

PILLOW_API int32_t pillow_light_bfs_drain(
        int32_t *queue,
        int32_t queueCap,
        int32_t *state,
        uint8_t *lightSlab,
        int32_t lightSlabCap,
        int32_t *slotToSlab,
        uint8_t *secFill,
        int32_t *dirtySlots,
        const int32_t *colTopSec,
        const uint8_t *secKind,
        const int32_t *wIdxToFlatSlab,
        const uint16_t *flatSlab,
        int32_t flatSlabCap,
        const uint8_t *dampTable,
        const uint8_t *emptyShapeTable,
        const uint16_t *faceMaskTable,
        int32_t tableLen,
        int32_t worldSecCount,
        int32_t lightSecCount,
        int32_t maxLightHeight,
        int32_t maxSteps);

/* Bit-parallel replacement for the queue drain above; see pillow_light_bits_impl.h for the return codes. */
PILLOW_API int32_t pillow_light_spread_bits(
        const int32_t *queue, int32_t *state, uint8_t *lightSlab, int32_t lightSlabCap,
        int32_t *slotToSlab, uint8_t *secFill, int32_t *dirtySlots, const int32_t *colTopSec,
        const uint8_t *secKind, const int32_t *wIdxToFlatSlab, const uint16_t *flatSlab, int32_t flatSlabCap,
        const uint8_t *dampTable, const uint8_t *classTable, const uint16_t *faceMaskTable,
        int32_t worldSecCount, int32_t lightSecCount, int32_t maxLightHeight,
        const int32_t *neighborSkyMinY, uint64_t *work, int64_t workLen);

PILLOW_API int32_t pillow_light_bfs_drain_v2(
        int32_t *queue,
        int32_t queueCap,
        int32_t *state,
        uint8_t *lightSlab,
        int32_t lightSlabCap,
        int32_t *slotToSlab,
        uint8_t *secFill,
        int32_t *dirtySlots,
        const int32_t *colTopSec,
        const uint8_t *secKind,
        const int32_t *wIdxToFlatSlab,
        const uint16_t *flatSlab,
        int32_t flatSlabCap,
        const uint8_t *dampTable,
        const uint8_t *emptyShapeTable,
        const uint16_t *faceMaskTable,
        int32_t tableLen,
        int32_t worldSecCount,
        int32_t lightSecCount,
        int32_t maxLightHeight,
        int32_t maxSteps,
        const int32_t *neighborSkyMinY);

PILLOW_API int32_t pillow_pack_light_nibbles(
        const uint8_t *src,
        int32_t srcOff,
        uint8_t *dst);

/*
 * Wave 15D: Native C11 sky-light self-source section seeder directly into lightSlab + BFS queue.
 * Bit-for-bit identical to ParallelChunkLighter.computeSkySelfSources inner section loop.
 * outState[0] = new qTail, outState[1] = anyWritten (0/1), outState[2] = anyBelow (0/1).
 * Returns 0 on success, -1 on invalid arguments.
 */
PILLOW_API int32_t pillow_light_sky_self_sources(
        const int32_t *centerH256,
        const int32_t *northEdge16,
        const int32_t *southEdge16,
        const int32_t *westEdge16,
        const int32_t *eastEdge16,
        int32_t secMinY,
        int32_t minLightY,
        int32_t secAir,
        const uint16_t *wFlat4096,
        const uint8_t *dampTable,
        const uint8_t *emptyShapeTable,
        int32_t tableLen,
        uint8_t *lightSlab,
        int32_t slabBaseOff,
        int32_t *queue,
        int32_t queueCap,
        int32_t qTail,
        int32_t *outState);

/*
 * Wave 20: Immutable off-heap packed NoiseStack descriptor + multi-octave volume/shifted kernels
 * and fused mixed-section terrain + NoiseBasedAquifer kernel (strict IEEE-754 0.0 ULP parity).
 */
typedef struct {
    double freq;           /* offset 0 */
    double offsetX;        /* offset 8 */
    double offsetY;        /* offset 16 */
    double offsetZ;        /* offset 24 */
    double fudgeYScale;    /* offset 32 (0.0 for PerlinNoise, >0.0 for SmearedPerlinNoise) */
    float amp;             /* offset 40 */
    float y0Smooth;        /* offset 44 */
    int32_t y0Floor;       /* offset 48 */
    int32_t _pad0;         /* offset 52 */
    int32_t perm512[512];  /* offset 56,    size 2048 */
    float permGx[512];     /* offset 2104,  size 2048 */
    float permGy[512];     /* offset 4152,  size 2048 */
    float permGz[512];     /* offset 6200,  size 2048 */
    int32_t p0[257];       /* offset 8248,  size 1028 */
    int32_t p1[257];       /* offset 9276,  size 1028 */
    float g4[2048];        /* offset 10304, size 8192 */
    uint32_t permPair[512];/* offset 18496, size 2048: (perm512[i]&255) | ((perm512[i+1]&255)<<8) */
} PillowPerlinOctave;      /* total size = 20544 bytes */

#define PILLOW_NOISE_FLAG_PURE_PERLIN 1
#define PILLOW_NOISE_FLAG_STD_GRAD    2
#define PILLOW_MAX_NOISE_STACK_OCTAVES 64
#define PILLOW_MAX_CRITICAL_NOISE_STACK_WORK 1048576LL
#define PILLOW_MAX_CRITICAL_SHIFTED_WORK 524288LL
#define PILLOW_MAX_CRITICAL_ORE_WORK 131072LL

#define PILLOW_AQ_CURSOR_LEN 10
#define PILLOW_AQ_USED_DEFAULT 1
#define PILLOW_AQ_USED_WATER 2
#define PILLOW_AQ_USED_LAVA 3
#define PILLOW_AQ_MAX_STACK_OCTAVES 16
#define PILLOW_AQ_MAX_XORO_RETRIES 1024

typedef struct {
    int32_t octaveCount;   /* offset 0 */
    int32_t flags;         /* offset 4: bit 0 = PILLOW_NOISE_FLAG_PURE_PERLIN */
    PillowPerlinOctave octaves[]; /* offset 8 */
} PillowNoiseStackDesc;

PILLOW_API void pillow_noise_stack_volume(
        float *raw,
        const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter, int32_t zeroFirst);

PILLOW_API void pillow_noise_stack_volume_masked(
        float *raw,
        const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t xOuter, int32_t zeroFirst);

PILLOW_API int32_t pillow_lerp_smeared_stacks(
        float *alphaOut,
        const void *firstDesc,
        const void *secondDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        int32_t xOuter);

PILLOW_API void pillow_noise_stack_shifted_y0(
        const double *xs,
        const double *zs,
        float *out,
        int32_t count,
        const void *stackDesc);

PILLOW_API int32_t pillow_ore_stamp_spheres(
        const double *spheres,
        int32_t oreSize,
        int32_t xStart, int32_t yStart, int32_t zStart,
        int32_t sizeXZ, int32_t sizeY,
        int32_t clampMinX, int32_t clampMaxX,
        int32_t clampMinY, int32_t clampMaxY,
        int32_t clampMinZ, int32_t clampMaxZ,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t *sec0, uint16_t *sec1, uint16_t *sec2, uint16_t *sec3,
        uint16_t *sec4, uint16_t *sec5, uint16_t *sec6, uint16_t *sec7,
        const int32_t *singleSids,
        const int8_t *secAirState,
        const uint16_t *targetSids,
        const uint16_t *replSids,
        const uint8_t *matchIndices,
        int32_t matchCount,
        float discardChance,
        int64_t *rngState,
        const uint8_t *airTable,
        uint8_t *outUsedOrder,
        int32_t *outUsedCount,
        int32_t *outStatus);

PILLOW_API int32_t pillow_fill_mixed_section_aquifer(
        uint16_t *flatIds,
        const float *raw,
        int32_t sizeY,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int32_t relYStart, int32_t relYEnd,
        int32_t airAboveY, int32_t skipSamplingAboveY,
        int32_t defaultId, int32_t waterId, int32_t lavaId,
        int32_t fluidFlags,
        int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind,
        int32_t wayBelowMinY,
        int64_t rngSeedLo, int64_t rngSeedHi,
        int32_t minGridX, int32_t minGridY, int32_t minGridZ,
        int32_t gridSizeX, int32_t gridSizeY, int32_t gridSizeZ,
        int32_t *aquiferLocX, int32_t *aquiferLocY, int32_t *aquiferLocZ,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind,
        const int32_t *surfaceLevelGrid,
        int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const void *barrierStack, double barrierXzScale, double barrierYScale,
        const void *floodedStack, double floodedXzScale, double floodedYScale,
        const void *spreadStack, double spreadXzScale, double spreadYScale,
        const void *lavaStack, double lavaXzScale, double lavaYScale,
        uint8_t *hmDone, int32_t *hmOceanOut, int32_t *hmWorldOut,
        int32_t *postProcessXyz, int32_t postProcessCap,
        int32_t *cursorState);

PILLOW_API int32_t pillow_eval_264_aquifer_chunk(
        const float *raw,
        int32_t sizeY,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int32_t airAboveY, int32_t skipSamplingAboveY,
        int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind,
        int64_t rngSeedLo, int64_t rngSeedHi,
        int32_t minGridX, int32_t minGridY, int32_t minGridZ,
        int32_t gridSizeX, int32_t gridSizeY, int32_t gridSizeZ,
        int32_t *aquiferLocX, int32_t *aquiferLocY, int32_t *aquiferLocZ,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind,
        const int32_t *surfaceLevelGrid,
        int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const void *barrierStack, double barrierXzScale, double barrierYScale,
        const void *floodedStack, const void *spreadStack, const void *lavaStack,
        const void *shiftStack, const void *erosionStack,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t minSecY, int32_t secCount,
        int32_t *outColumnMaxYs,
        uint8_t *outBlocks,
        uint8_t *outColHasFluids,
        int32_t *outSectionSolidCounts,
        int32_t *cursorState);

PILLOW_API int32_t pillow_ore_stamp_columns_264(
        double *coords,
        int32_t oreSize,
        double maxRadius,
        double distPerStep,
        int32_t minWorldY, int32_t maxWorldY,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t *minYCol, int32_t *maxYCol,
        int32_t *outBounds4);

PILLOW_API int32_t pillow_ore_stamp_columns_264_clipped(
        double *coords,
        int32_t oreSize,
        double maxRadius,
        double distPerStep,
        int32_t minWorldY, int32_t maxWorldY,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t clipMinX, int32_t clipMaxX,
        int32_t clipMinZ, int32_t clipMaxZ,
        int32_t *minYCol, int32_t *maxYCol,
        int32_t *outBounds11);

PILLOW_API int32_t pillow_fill_264_biomes(
        const int32_t *cellBiomeIdx,
        int32_t minQuartX, int32_t secMinQuartY, int32_t minQuartZ,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int64_t fiddleSeed,
        int32_t origBits,
        int32_t initialBiomeIdx,
        int32_t *outPaletteOrder,
        int32_t *outPaletteSize,
        uint64_t *outRawLongs);

PILLOW_API int32_t pillow_fill_sub_section_264(
        uint16_t *flat,
        const uint8_t *nativeBlocks,
        int32_t nativeSizeY,
        int32_t secRelY,
        int32_t fbSid,
        int32_t waterSid,
        int32_t hasGrad,
        int32_t gradSid,
        int32_t gradBeforeBands,
        int32_t secBot,
        int32_t trueY,
        int32_t falseY,
        const double *gradProbs16,
        int64_t rngSeedLo,
        int64_t rngSeedHi,
        int32_t chunkMinX,
        int32_t chunkMinZ,
        int32_t bandCount,
        const float *bandNoise,
        const uint8_t *bandBiomeMask,
        const double *bandMin,
        const double *bandMax,
        const uint16_t *bandSid,
        int32_t *outLavaIdx,
        int32_t *outFluidIdx,
        int32_t *outStats);

PILLOW_API void pillow_density_minmax(
        float *out,
        const float *rhs,
        int32_t columns,
        int32_t sizeY,
        int32_t y0,
        int32_t subSizeY,
        int32_t isMax);

PILLOW_API void pillow_density_lerp(
        float *out,
        const float *b1,
        const float *b2,
        int32_t columns,
        int32_t sizeY,
        int32_t y0,
        int32_t subSizeY,
        int32_t mode,
        float constVal);

PILLOW_API void pillow_range_choice_blend_shrunk(
        const float *in,
        const float *subVals,
        float *out,
        int32_t columns,
        int32_t sizeY,
        int32_t y0,
        int32_t subSizeY,
        float minInc,
        float maxExc,
        int32_t writeWhenInRange);

PILLOW_API void pillow_range_scan_y(
        const float *in,
        int32_t columns,
        int32_t sizeY,
        float minInc,
        float maxExc,
        int32_t *out4);

PILLOW_API int32_t pillow_ore_place_columns_264(
        const int32_t *minYCol, const int32_t *maxYCol,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t minRelX, int32_t maxRelX, int32_t minRelZ, int32_t maxRelZ,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t *sec0, uint16_t *sec1, uint16_t *sec2, uint16_t *sec3,
        uint16_t *sec4, uint16_t *sec5, uint16_t *sec6, uint16_t *sec7,
        const int32_t *singleSids,
        const int8_t *secAirState,
        const uint16_t *targetSids,
        const uint16_t *replSids,
        const uint8_t *matchIndices,
        int32_t matchCount,
        float discardChance,
        int64_t *rngState,
        const uint8_t *airTable,
        uint8_t *outUsedOrder,
        int32_t *outUsedCount,
        int32_t *outStatus);

PILLOW_API int32_t pillow_carve_cave_branch(
        const double *coords,
        const int32_t *stepIndices,
        int32_t count,
        int32_t mode,
        int32_t dist,
        float thickness,
        double branchFloorLevel,
        int32_t chunkX,
        int32_t chunkZ,
        int32_t maskMinY,
        int32_t maskMaxY,
        int32_t maskHeight,
        int32_t maskMinSecY,
        uint64_t *maskWords,
        int32_t maskWordsLen,
        uint64_t *carvedColumns,
        int32_t *carvedSectionBits,
        int32_t *outMeta);

PILLOW_API int32_t pillow_apply_carving_overlay_264(
        uint16_t *flat,
        const uint8_t *plainSolidTable,
        int32_t plainTableLen,
        const uint8_t *nativeBlocks,
        int32_t nativeSizeY,
        int32_t secRelY,
        int32_t secBot,
        int32_t chunkMinX,
        int32_t chunkMinZ,
        int32_t uncarvableSid,
        const uint64_t *maskWords,
        int32_t maskWordsLen,
        const uint64_t *carvedColumns,
        const int32_t *carvedSectionBits,
        int32_t maskMinY,
        int32_t maskHeight,
        int32_t maskMinSecY,
        int32_t secY,
        int32_t skipSamplingAboveY,
        int32_t lavaBoundary,
        int32_t lavaFluidLevel,
        int32_t globalFluidLevel,
        int32_t globalFluidKind,
        int64_t rngSeedLo,
        int64_t rngSeedHi,
        int32_t minGridX, int32_t minGridY, int32_t minGridZ,
        int32_t gridSizeX, int32_t gridSizeY, int32_t gridSizeZ,
        int32_t *aquiferLocX, int32_t *aquiferLocY, int32_t *aquiferLocZ,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind,
        const int32_t *surfaceLevelGrid,
        int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const void *barrierStackPtr, double barrierXzScale, double barrierYScale,
        const void *floodedStackPtr, const void *spreadStackPtr, const void *lavaStackPtr,
        const void *shiftStackPtr, const void *erosionStackPtr,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t *outFluidIdx,
        int32_t *outState);

PILLOW_API void pillow_normal_noise_y_slice_d(
        double *out,
        const void *descPtr,
        double baseX,
        double baseZ,
        int32_t y0,
        int32_t yStep,
        int32_t count,
        double yScale);

PILLOW_API void pillow_blended_noise_y_slice_d(
        double *out,
        const void *descPtr,
        int32_t blockX,
        int32_t blockZ,
        int32_t y0,
        int32_t yStep,
        int32_t count);

/**
 * Hardware AES-128/CFB8 via upstream Mbed TLS 3.6 LTS (Apache-2.0).
 * Activates only when constant-time hardware AES-NI or ARMv8 Crypto CE is present.
 */
PILLOW_API int32_t pillow_aes_hw_available(void);
PILLOW_API void *pillow_aes128_cfb8_alloc(const uint8_t *key16, const uint8_t *iv16);
PILLOW_API int32_t pillow_aes128_cfb8_crypt(
        void *handle, int32_t encrypt, const uint8_t *in, uint8_t *out, int32_t len);
PILLOW_API void pillow_aes128_cfb8_free(void *handle);

/**
 * Wave 13A: Native zero-allocation LZ4Block framed compressor (100% wire-compatible
 * with net.jpountz.lz4.LZ4BlockInputStream, 64 KiB blocks, xxHash32 & 0x0FFFFFFF).
 * Writes framed blocks + 21-byte EOF trailer starting at dst + dstOff.
 * Returns final dst offset on success, or -1 on invalid arguments / insufficient dstCap.
 */
PILLOW_API int32_t pillow_lz4_compress_framed(
        const uint8_t *src,
        int32_t srcLen,
        uint8_t *dst,
        int32_t dstOff,
        int32_t dstCap);

#ifdef __cplusplus
}
#endif

#endif /* PILLOW_SIMD_H */
