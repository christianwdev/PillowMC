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
