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
extern void pillow_range_choice_blend_const_avx2(
        const float*, float*, int32_t, float, float, float);
extern void pillow_trilinear_interp_4x8x4_avx2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_trilinear_interp_4x8x4_clipped_y_avx2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_bitstorage_unpack_4_avx2(
        const int64_t*, int32_t*, int32_t);
extern void pillow_upscale_trilinear_4x8x4_avx2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_upscale_trilinear_4x8x4_unaligned_y_avx2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_upscale_bilinear_2d_4x4_avx2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_unary_squeeze_avx2(
        float*, int32_t, int32_t, float);
extern void pillow_noise_stack_volume_avx2(
        float*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, double, double, float, int32_t, int32_t);
extern void pillow_noise_stack_volume_masked_avx2(
        float*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, double, double, float, const int32_t*, const int32_t*, int32_t, int32_t);
extern void pillow_noise_stack_shifted_y0_avx2(
        const double*, const double*, float*, int32_t, const void*);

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
extern void pillow_range_choice_blend_const_sse2(
        const float*, float*, int32_t, float, float, float);
extern void pillow_trilinear_interp_4x8x4_sse2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_trilinear_interp_4x8x4_clipped_y_sse2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_bitstorage_unpack_4_sse2(
        const int64_t*, int32_t*, int32_t);
extern void pillow_upscale_trilinear_4x8x4_sse2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_upscale_trilinear_4x8x4_unaligned_y_sse2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_upscale_bilinear_2d_4x4_sse2(
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern void pillow_unary_squeeze_sse2(
        float*, int32_t, int32_t, float);
extern void pillow_noise_stack_volume_sse2(
        float*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, double, double, float, int32_t, int32_t);
extern void pillow_noise_stack_volume_masked_sse2(
        float*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
        int32_t, int32_t, int32_t, double, double, float, const int32_t*, const int32_t*, int32_t, int32_t);
extern void pillow_noise_stack_shifted_y0_sse2(
        const double*, const double*, float*, int32_t, const void*);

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

PILLOW_API void pillow_range_choice_blend_const(
        const float *in, float *out, int32_t count, float minInc, float maxExc, float inConst) {
    if (has_avx2()) {
        pillow_range_choice_blend_const_avx2(in, out, count, minInc, maxExc, inConst);
    } else {
        pillow_range_choice_blend_const_sse2(in, out, count, minInc, maxExc, inConst);
    }
}

PILLOW_API void pillow_trilinear_interp_4x8x4(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    if (has_avx2()) {
        pillow_trilinear_interp_4x8x4_avx2(cells, out, outSizeX, outSizeY, outSizeZ,
                cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
    } else {
        pillow_trilinear_interp_4x8x4_sse2(cells, out, outSizeX, outSizeY, outSizeZ,
                cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
    }
}

PILLOW_API void pillow_trilinear_interp_4x8x4_clipped_y(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    if (has_avx2()) {
        pillow_trilinear_interp_4x8x4_clipped_y_avx2(cells, out, outSizeX, outSizeY, outSizeZ,
                cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
    } else {
        pillow_trilinear_interp_4x8x4_clipped_y_sse2(cells, out, outSizeX, outSizeY, outSizeZ,
                cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
    }
}

PILLOW_API void pillow_bitstorage_unpack_4(const int64_t *raw, int32_t *out, int32_t wordCount) {
    if (has_avx2()) {
        pillow_bitstorage_unpack_4_avx2(raw, out, wordCount);
    } else {
        pillow_bitstorage_unpack_4_sse2(raw, out, wordCount);
    }
}

PILLOW_API void pillow_upscale_trilinear_4x8x4(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    if (has_avx2()) {
        pillow_upscale_trilinear_4x8x4_avx2(in, out, cxCount, cyCount, czCount,
                inStrideX, inStrideZ, outStrideX, outStrideZ);
    } else {
        pillow_upscale_trilinear_4x8x4_sse2(in, out, cxCount, cyCount, czCount,
                inStrideX, inStrideZ, outStrideX, outStrideZ);
    }
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t minCellOutY, int32_t outSizeY,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    if (has_avx2()) {
        pillow_upscale_trilinear_4x8x4_unaligned_y_avx2(in, out, cxCount, cyCount, czCount,
                minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ);
    } else {
        pillow_upscale_trilinear_4x8x4_unaligned_y_sse2(in, out, cxCount, cyCount, czCount,
                minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ);
    }
}

PILLOW_API void pillow_upscale_bilinear_2d_4x4(
        const float *in, float *out,
        int32_t cxCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    if (has_avx2()) {
        pillow_upscale_bilinear_2d_4x4_avx2(in, out, cxCount, czCount,
                inStrideX, inStrideZ, outStrideX, outStrideZ);
    } else {
        pillow_upscale_bilinear_2d_4x4_sse2(in, out, cxCount, czCount,
                inStrideX, inStrideZ, outStrideX, outStrideZ);
    }
}

PILLOW_API void pillow_unary_squeeze(float *buf, int32_t count, int32_t hasMul, float mul) {
    if (has_avx2()) {
        pillow_unary_squeeze_avx2(buf, count, hasMul, mul);
    } else {
        pillow_unary_squeeze_sse2(buf, count, hasMul, mul);
    }
}

PILLOW_API void pillow_noise_stack_volume(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter, int32_t zeroFirst) {
    if (has_avx2()) {
        pillow_noise_stack_volume_avx2(raw, stackDesc, minBX, stepBX, sizeX,
                minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude, xOuter, zeroFirst);
    } else {
        pillow_noise_stack_volume_sse2(raw, stackDesc, minBX, stepBX, sizeX,
                minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude, xOuter, zeroFirst);
    }
}

PILLOW_API void pillow_noise_stack_volume_masked(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t xOuter, int32_t zeroFirst) {
    if (has_avx2()) {
        pillow_noise_stack_volume_masked_avx2(raw, stackDesc, minBX, stepBX, sizeX,
                minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude,
                colActiveCount, colActiveY, xOuter, zeroFirst);
    } else {
        pillow_noise_stack_volume_masked_sse2(raw, stackDesc, minBX, stepBX, sizeX,
                minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude,
                colActiveCount, colActiveY, xOuter, zeroFirst);
    }
}

PILLOW_API void pillow_noise_stack_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, const void *stackDesc) {
    if (has_avx2()) {
        pillow_noise_stack_shifted_y0_avx2(xs, zs, out, count, stackDesc);
    } else {
        pillow_noise_stack_shifted_y0_sse2(xs, zs, out, count, stackDesc);
    }
}

#elif defined(__aarch64__) || defined(_M_ARM64)

#define PILLOW_USE_NEON 1
#define PILLOW_FN_SUFFIX _neon
#include "pillow_noise_impl.h"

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

PILLOW_API void pillow_range_choice_blend_const(
        const float *in, float *out, int32_t count, float minInc, float maxExc, float inConst) {
    pillow_range_choice_blend_const_neon(in, out, count, minInc, maxExc, inConst);
}

PILLOW_API void pillow_trilinear_interp_4x8x4(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    pillow_trilinear_interp_4x8x4_neon(cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
}

PILLOW_API void pillow_trilinear_interp_4x8x4_clipped_y(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    pillow_trilinear_interp_4x8x4_clipped_y_neon(cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
}

PILLOW_API void pillow_bitstorage_unpack_4(const int64_t *raw, int32_t *out, int32_t wordCount) {
    pillow_bitstorage_unpack_4_neon(raw, out, wordCount);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    pillow_upscale_trilinear_4x8x4_neon(in, out, cxCount, cyCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t minCellOutY, int32_t outSizeY,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    pillow_upscale_trilinear_4x8x4_unaligned_y_neon(in, out, cxCount, cyCount, czCount,
            minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_upscale_bilinear_2d_4x4(
        const float *in, float *out,
        int32_t cxCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    pillow_upscale_bilinear_2d_4x4_neon(in, out, cxCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_unary_squeeze(float *buf, int32_t count, int32_t hasMul, float mul) {
    pillow_unary_squeeze_neon(buf, count, hasMul, mul);
}

PILLOW_API void pillow_noise_stack_volume(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter, int32_t zeroFirst) {
    pillow_noise_stack_volume_neon(raw, stackDesc, minBX, stepBX, sizeX,
            minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude, xOuter, zeroFirst);
}

PILLOW_API void pillow_noise_stack_volume_masked(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t xOuter, int32_t zeroFirst) {
    pillow_noise_stack_volume_masked_neon(raw, stackDesc, minBX, stepBX, sizeX,
            minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude,
            colActiveCount, colActiveY, xOuter, zeroFirst);
}

PILLOW_API void pillow_noise_stack_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, const void *stackDesc) {
    pillow_noise_stack_shifted_y0_neon(xs, zs, out, count, stackDesc);
}

#else
#  error "Unsupported architecture for pillow_simd"
#endif
