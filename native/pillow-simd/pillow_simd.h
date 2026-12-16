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

PILLOW_API int32_t pillow_pack_light_nibbles(
        const uint8_t *src,
        int32_t srcOff,
        uint8_t *dst);

/**
 * Hardware AES-128/CFB8 via upstream Mbed TLS 3.6 LTS (Apache-2.0).
 * Activates only when constant-time hardware AES-NI or ARMv8 Crypto CE is present.
 */
PILLOW_API int32_t pillow_aes_hw_available(void);
PILLOW_API void *pillow_aes128_cfb8_alloc(const uint8_t *key16, const uint8_t *iv16);
PILLOW_API int32_t pillow_aes128_cfb8_crypt(
        void *handle, int32_t encrypt, const uint8_t *in, uint8_t *out, int32_t len);
PILLOW_API void pillow_aes128_cfb8_free(void *handle);

#ifdef __cplusplus
}
#endif

#endif /* PILLOW_SIMD_H */
