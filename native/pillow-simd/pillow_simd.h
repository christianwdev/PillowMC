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

/**
 * RFC 1950/1951 zlib encoder using caller-provided reusable scratch buffers.
 *
 * b4:     32768 ints (4-way bucket hash table, zeroed/epoched by caller or inside)
 * h3:     16384 ints (1-way 3-byte hash table)
 * tokens: >= 65537 ints
 * epoch:  in/out base epoch (caller keeps monotonic epoch across calls, or passes 0 to zero tables)
 *
 * Returns compressed byte count >= 0, or -1 on error / insufficient outMax.
 */
PILLOW_API int32_t pillow_deflate_zlib(
        const uint8_t *in,
        int32_t inOff,
        int32_t inLen,
        uint8_t *out,
        int32_t outOff,
        int32_t outMax,
        int32_t level,
        int32_t *b4,
        int32_t *h3,
        int32_t *tokens,
        int32_t *epochInOut);

#ifdef __cplusplus
}
#endif

#endif /* PILLOW_SIMD_H */
