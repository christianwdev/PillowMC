/*
 * PillowMC Native SIMD Dispatcher (x86-64 runtime AVX2/SSE2 CPUID + ARM64 NEON).
 *
 * Separate translation units compile AVX2 vs SSE2 on x86-64 so the SSE2 baseline
 * never executes an AVX2 instruction on pre-2013 CPUs.
 */
#include "pillow_simd.h"

#if defined(__x86_64__) || defined(_M_X64)

#include <cpuid.h>

extern void pillow_perlin_volume_3d_avx2(
        float*, const int32_t*, const float*, const float*, const float*,
        const int32_t*, const int32_t*, const float*, const float*,
        const int32_t*, const float*, const float*, const float*, const float*,
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, int32_t, float, int32_t);
extern void pillow_smeared_masked_avx2(
        float*, const int32_t*, const float*, const float*, const float*,
        const int32_t*, const int32_t*, const float*, const float*,
        const int32_t*, const float*, const float*, const int32_t*, const float*, const float*,
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, float, int32_t);
extern void pillow_perlin_shifted_y0_avx2(
        const double*, const double*, float*, int32_t, double, float, double, double, float,
        const int32_t*, const int32_t*, const float*);
extern int32_t pillow_deflate_zlib_avx2(
        const uint8_t*, int32_t, int32_t, uint8_t*, int32_t, int32_t, int32_t,
        int32_t*, int32_t*, int32_t*, int32_t*);

extern void pillow_perlin_volume_3d_sse2(
        float*, const int32_t*, const float*, const float*, const float*,
        const int32_t*, const int32_t*, const float*, const float*,
        const int32_t*, const float*, const float*, const float*, const float*,
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, int32_t, float, int32_t);
extern void pillow_smeared_masked_sse2(
        float*, const int32_t*, const float*, const float*, const float*,
        const int32_t*, const int32_t*, const float*, const float*,
        const int32_t*, const float*, const float*, const int32_t*, const float*, const float*,
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, float, int32_t);
extern void pillow_perlin_shifted_y0_sse2(
        const double*, const double*, float*, int32_t, double, float, double, double, float,
        const int32_t*, const int32_t*, const float*);
extern int32_t pillow_deflate_zlib_sse2(
        const uint8_t*, int32_t, int32_t, uint8_t*, int32_t, int32_t, int32_t,
        int32_t*, int32_t*, int32_t*, int32_t*);

static int32_t detect_x86_avx2(void) {
    unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
    if (!__get_cpuid(1, &eax, &ebx, &ecx, &edx)) return 0;
    /* OSXSAVE (bit 27) and AVX (bit 28) */
    if ((ecx & ((1u << 27) | (1u << 28))) != ((1u << 27) | (1u << 28))) return 0;
    unsigned int xcr0_lo = 0, xcr0_hi = 0;
    __asm__ __volatile__("xgetbv" : "=a"(xcr0_lo), "=d"(xcr0_hi) : "c"(0));
    if ((xcr0_lo & 6u) != 6u) return 0;
    if (!__get_cpuid_count(7, 0, &eax, &ebx, &ecx, &edx)) return 0;
    /* AVX2 (bit 5) */
    return (ebx & (1u << 5)) != 0 ? 1 : 0;
}

static int32_t g_has_avx2 = -1;

static inline int32_t has_avx2(void) {
    int32_t v = g_has_avx2;
    if (v < 0) {
        v = detect_x86_avx2();
        g_has_avx2 = v;
    }
    return v;
}

PILLOW_API int32_t pillow_simd_info(void) {
    return has_avx2() ? (PILLOW_ISA_AVX2 | PILLOW_ISA_SSE2) : PILLOW_ISA_SSE2;
}

PILLOW_API void pillow_perlin_volume_3d(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const float *yFrac, const float *ySmooth,
        const int32_t *runYFloor, const int32_t *runEnd, int32_t sizeX, int32_t sizeY, int32_t sizeZ, int32_t runCount, float amplitude, int32_t xOuter) {
    if (has_avx2()) {
        pillow_perlin_volume_3d_avx2(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd, sizeX, sizeY, sizeZ, runCount, amplitude, xOuter);
    } else {
        pillow_perlin_volume_3d_sse2(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd, sizeX, sizeY, sizeZ, runCount, amplitude, xOuter);
    }
}

PILLOW_API void pillow_smeared_masked(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const int32_t *yFloorArr, const float *yFudged, const float *ySmooth,
        const int32_t *colActiveCount, const int32_t *colActiveY, int32_t sizeX, int32_t sizeY, int32_t sizeZ, float amplitude, int32_t xOuter) {
    if (has_avx2()) {
        pillow_smeared_masked_avx2(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, colActiveCount, colActiveY, sizeX, sizeY, sizeZ, amplitude, xOuter);
    } else {
        pillow_smeared_masked_sse2(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, colActiveCount, colActiveY, sizeX, sizeY, sizeZ, amplitude, xOuter);
    }
}

PILLOW_API void pillow_perlin_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, double freq, float amp,
        double offsetX, double offsetZ, float y0Smooth, const int32_t *p0, const int32_t *p1, const float *g4) {
    if (has_avx2()) {
        pillow_perlin_shifted_y0_avx2(xs, zs, out, count, freq, amp, offsetX, offsetZ, y0Smooth, p0, p1, g4);
    } else {
        pillow_perlin_shifted_y0_sse2(xs, zs, out, count, freq, amp, offsetX, offsetZ, y0Smooth, p0, p1, g4);
    }
}

PILLOW_API int32_t pillow_deflate_zlib(
        const uint8_t *in, int32_t inOff, int32_t inLen, uint8_t *out, int32_t outOff, int32_t outMax,
        int32_t level, int32_t *b4, int32_t *h3, int32_t *tokens, int32_t *epochInOut) {
    if (has_avx2()) {
        return pillow_deflate_zlib_avx2(in, inOff, inLen, out, outOff, outMax, level, b4, h3, tokens, epochInOut);
    }
    return pillow_deflate_zlib_sse2(in, inOff, inLen, out, outOff, outMax, level, b4, h3, tokens, epochInOut);
}

#elif defined(__aarch64__) || defined(_M_ARM64)

#define PILLOW_USE_NEON 1
#define PILLOW_FN_SUFFIX _neon
#include "pillow_noise_impl.h"
#include "pillow_deflate_impl.h"

PILLOW_API int32_t pillow_simd_info(void) {
    return PILLOW_ISA_NEON;
}

PILLOW_API void pillow_perlin_volume_3d(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const float *yFrac, const float *ySmooth,
        const int32_t *runYFloor, const int32_t *runEnd, int32_t sizeX, int32_t sizeY, int32_t sizeZ, int32_t runCount, float amplitude, int32_t xOuter) {
    pillow_perlin_volume_3d_neon(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd, sizeX, sizeY, sizeZ, runCount, amplitude, xOuter);
}

PILLOW_API void pillow_smeared_masked(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const int32_t *yFloorArr, const float *yFudged, const float *ySmooth,
        const int32_t *colActiveCount, const int32_t *colActiveY, int32_t sizeX, int32_t sizeY, int32_t sizeZ, float amplitude, int32_t xOuter) {
    pillow_smeared_masked_neon(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, colActiveCount, colActiveY, sizeX, sizeY, sizeZ, amplitude, xOuter);
}

PILLOW_API void pillow_perlin_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, double freq, float amp,
        double offsetX, double offsetZ, float y0Smooth, const int32_t *p0, const int32_t *p1, const float *g4) {
    pillow_perlin_shifted_y0_neon(xs, zs, out, count, freq, amp, offsetX, offsetZ, y0Smooth, p0, p1, g4);
}

PILLOW_API int32_t pillow_deflate_zlib(
        const uint8_t *in, int32_t inOff, int32_t inLen, uint8_t *out, int32_t outOff, int32_t outMax,
        int32_t level, int32_t *b4, int32_t *h3, int32_t *tokens, int32_t *epochInOut) {
    return pillow_deflate_zlib_neon(in, inOff, inLen, out, outOff, outMax, level, b4, h3, tokens, epochInOut);
}

#else
#  error "Unsupported architecture for pillow_simd"
#endif
