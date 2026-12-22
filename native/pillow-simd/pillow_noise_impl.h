/*
 * Strict IEEE-754 bit-exact (0.0 ULP vs Vanilla Java) Perlin & SmearedPerlin SIMD kernels.
 * Included with PILLOW_FN_SUFFIX and PILLOW_USE_AVX2 / PILLOW_USE_SSE2 / PILLOW_USE_NEON defined.
 *
 * CRITICAL: FP contraction MUST be disabled so every mul/add/sub preserves exact Java scalar rounding!
 */
#pragma STDC FP_CONTRACT OFF

#include "pillow_simd.h"
#include <stdint.h>
#include <math.h>
#include <string.h>

#if defined(PILLOW_USE_AVX2)
#  include <immintrin.h>
#elif defined(PILLOW_USE_SSE2)
#  include <emmintrin.h>
#elif defined(PILLOW_USE_NEON)
#  include <arm_neon.h>
#endif

#define PILLOW_CAT2(a, b) a##b
#define PILLOW_CAT(a, b) PILLOW_CAT2(a, b)
#define PILLOW_FN(name) PILLOW_CAT(name, PILLOW_FN_SUFFIX)

static inline double PILLOW_FN(wrap_coord)(double d) {
    if (d >= -0x1.fffffffffffffp+23 && d < 0x1.fffffffffffffp+23) {
        return d;
    }
    double q = d / 33554432.0 + 0.5;
    double fl = floor(q);
    return d - fl * 33554432.0;
}

static inline int32_t PILLOW_FN(java_floor_int)(double d) {
    if (!(d == d)) return 0;
    if (d <= -2147483648.0) return INT32_MIN;
    if (d >= 2147483647.0) return INT32_MAX;
    int32_t i = (int32_t) d;
    return d < (double) i ? i - 1 : i;
}

static inline float PILLOW_FN(smoothstep_f)(float x) {
    return x * x * x * (x * (x * 6.0f - 15.0f) + 10.0f);
}

static inline double PILLOW_FN(compute_fudge_y)(double originalY, double relativeY, double fudgeYScale) {
    double d2 = (originalY >= 0.0 && originalY < relativeY) ? originalY : relativeY;
    return (double) PILLOW_FN(java_floor_int)(d2 / fudgeYScale + (double) 1.0e-7f) * fudgeYScale;
}

static inline void PILLOW_FN(add_run_simd)(
        float *raw, int32_t colBase, int32_t start, int32_t end,
        const float *yFrac, const float *ySmooth,
        float fx, float fz, float amplitude,
        float f1, float f2, float f3, float f4,
        float f5, float f6, float f7, float f8,
        float f9, float f10, float f11, float f12,
        float f13, float f14, float f15, float f16,
        int32_t directStore) {
    int32_t i = start;
#if defined(PILLOW_USE_AVX512)
    if (end > i) {
        const __m512 vfx = _mm512_set1_ps(fx);
        const __m512 vfz = _mm512_set1_ps(fz);
        const __m512 vamp = _mm512_set1_ps(amplitude);
        const __m512 vone = _mm512_set1_ps(1.0f);
        const __m512 vzero = _mm512_setzero_ps();
        const __m512 vf1 = _mm512_set1_ps(f1), vf2 = _mm512_set1_ps(f2);
        const __m512 vf3 = _mm512_set1_ps(f3), vf4 = _mm512_set1_ps(f4);
        const __m512 vf5 = _mm512_set1_ps(f5), vf6 = _mm512_set1_ps(f6);
        const __m512 vf7 = _mm512_set1_ps(f7), vf8 = _mm512_set1_ps(f8);
        const __m512 vf9 = _mm512_set1_ps(f9), vf10 = _mm512_set1_ps(f10);
        const __m512 vf11 = _mm512_set1_ps(f11), vf12 = _mm512_set1_ps(f12);
        const __m512 vf13 = _mm512_set1_ps(f13), vf14 = _mm512_set1_ps(f14);
        const __m512 vf15 = _mm512_set1_ps(f15), vf16 = _mm512_set1_ps(f16);
        for (; i <= end - 16; i += 16) {
            __m512 y = _mm512_loadu_ps(yFrac + i);
            __m512 ys = _mm512_loadu_ps(ySmooth + i);
            __m512 ym1 = _mm512_sub_ps(y, vone);

            __m512 a0 = _mm512_add_ps(vf1, _mm512_mul_ps(vf9, y));
            __m512 a1 = _mm512_add_ps(vf2, _mm512_mul_ps(vf10, y));
            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));

            __m512 a2 = _mm512_add_ps(vf3, _mm512_mul_ps(vf11, ym1));
            __m512 a3 = _mm512_add_ps(vf4, _mm512_mul_ps(vf12, ym1));
            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

            __m512 a4 = _mm512_add_ps(vf5, _mm512_mul_ps(vf13, y));
            __m512 a5 = _mm512_add_ps(vf6, _mm512_mul_ps(vf14, y));
            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));

            __m512 a6 = _mm512_add_ps(vf7, _mm512_mul_ps(vf15, ym1));
            __m512 a7 = _mm512_add_ps(vf8, _mm512_mul_ps(vf16, ym1));
            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
            __m512 cur = directStore ? vzero : _mm512_loadu_ps(raw + colBase + i);
            _mm512_storeu_ps(raw + colBase + i, _mm512_add_ps(cur, val));
        }
        int32_t rem = end - i;
        if (rem > 0) {
            __mmask16 km = (__mmask16) ((1u << rem) - 1u);
            __m512 y = _mm512_maskz_loadu_ps(km, yFrac + i);
            __m512 ys = _mm512_maskz_loadu_ps(km, ySmooth + i);
            __m512 ym1 = _mm512_sub_ps(y, vone);

            __m512 a0 = _mm512_add_ps(vf1, _mm512_mul_ps(vf9, y));
            __m512 a1 = _mm512_add_ps(vf2, _mm512_mul_ps(vf10, y));
            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));

            __m512 a2 = _mm512_add_ps(vf3, _mm512_mul_ps(vf11, ym1));
            __m512 a3 = _mm512_add_ps(vf4, _mm512_mul_ps(vf12, ym1));
            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

            __m512 a4 = _mm512_add_ps(vf5, _mm512_mul_ps(vf13, y));
            __m512 a5 = _mm512_add_ps(vf6, _mm512_mul_ps(vf14, y));
            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));

            __m512 a6 = _mm512_add_ps(vf7, _mm512_mul_ps(vf15, ym1));
            __m512 a7 = _mm512_add_ps(vf8, _mm512_mul_ps(vf16, ym1));
            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
            __m512 cur = directStore ? vzero : _mm512_maskz_loadu_ps(km, raw + colBase + i);
            _mm512_mask_storeu_ps(raw + colBase + i, km, _mm512_add_ps(cur, val));
        }
    }
    return;
#endif
#if defined(PILLOW_USE_AVX2)
    if (end - i >= 8) {
        const __m256 vfx = _mm256_set1_ps(fx);
        const __m256 vfz = _mm256_set1_ps(fz);
        const __m256 vamp = _mm256_set1_ps(amplitude);
        const __m256 vone = _mm256_set1_ps(1.0f);
        const __m256 vzero = _mm256_setzero_ps();
        const __m256 vf1 = _mm256_set1_ps(f1), vf2 = _mm256_set1_ps(f2);
        const __m256 vf3 = _mm256_set1_ps(f3), vf4 = _mm256_set1_ps(f4);
        const __m256 vf5 = _mm256_set1_ps(f5), vf6 = _mm256_set1_ps(f6);
        const __m256 vf7 = _mm256_set1_ps(f7), vf8 = _mm256_set1_ps(f8);
        const __m256 vf9 = _mm256_set1_ps(f9), vf10 = _mm256_set1_ps(f10);
        const __m256 vf11 = _mm256_set1_ps(f11), vf12 = _mm256_set1_ps(f12);
        const __m256 vf13 = _mm256_set1_ps(f13), vf14 = _mm256_set1_ps(f14);
        const __m256 vf15 = _mm256_set1_ps(f15), vf16 = _mm256_set1_ps(f16);
        for (; i <= end - 8; i += 8) {
            __m256 y = _mm256_loadu_ps(yFrac + i);
            __m256 ys = _mm256_loadu_ps(ySmooth + i);
            __m256 ym1 = _mm256_sub_ps(y, vone);

            __m256 a0 = _mm256_add_ps(vf1, _mm256_mul_ps(vf9, y));
            __m256 a1 = _mm256_add_ps(vf2, _mm256_mul_ps(vf10, y));
            __m256 x0 = _mm256_add_ps(a0, _mm256_mul_ps(vfx, _mm256_sub_ps(a1, a0)));

            __m256 a2 = _mm256_add_ps(vf3, _mm256_mul_ps(vf11, ym1));
            __m256 a3 = _mm256_add_ps(vf4, _mm256_mul_ps(vf12, ym1));
            __m256 x1 = _mm256_add_ps(a2, _mm256_mul_ps(vfx, _mm256_sub_ps(a3, a2)));
            __m256 y0 = _mm256_add_ps(x0, _mm256_mul_ps(ys, _mm256_sub_ps(x1, x0)));

            __m256 a4 = _mm256_add_ps(vf5, _mm256_mul_ps(vf13, y));
            __m256 a5 = _mm256_add_ps(vf6, _mm256_mul_ps(vf14, y));
            __m256 x2 = _mm256_add_ps(a4, _mm256_mul_ps(vfx, _mm256_sub_ps(a5, a4)));

            __m256 a6 = _mm256_add_ps(vf7, _mm256_mul_ps(vf15, ym1));
            __m256 a7 = _mm256_add_ps(vf8, _mm256_mul_ps(vf16, ym1));
            __m256 x3 = _mm256_add_ps(a6, _mm256_mul_ps(vfx, _mm256_sub_ps(a7, a6)));
            __m256 y1 = _mm256_add_ps(x2, _mm256_mul_ps(ys, _mm256_sub_ps(x3, x2)));

            __m256 val = _mm256_mul_ps(vamp, _mm256_add_ps(y0, _mm256_mul_ps(vfz, _mm256_sub_ps(y1, y0))));
            __m256 cur = directStore ? vzero : _mm256_loadu_ps(raw + colBase + i);
            _mm256_storeu_ps(raw + colBase + i, _mm256_add_ps(cur, val));
        }
    }
#endif
#if defined(PILLOW_USE_AVX2) || defined(PILLOW_USE_SSE2)
    if (end - i >= 4) {
        const __m128 vfx = _mm_set1_ps(fx);
        const __m128 vfz = _mm_set1_ps(fz);
        const __m128 vamp = _mm_set1_ps(amplitude);
        const __m128 vone = _mm_set1_ps(1.0f);
        const __m128 vzero = _mm_setzero_ps();
        const __m128 vf1 = _mm_set1_ps(f1), vf2 = _mm_set1_ps(f2);
        const __m128 vf3 = _mm_set1_ps(f3), vf4 = _mm_set1_ps(f4);
        const __m128 vf5 = _mm_set1_ps(f5), vf6 = _mm_set1_ps(f6);
        const __m128 vf7 = _mm_set1_ps(f7), vf8 = _mm_set1_ps(f8);
        const __m128 vf9 = _mm_set1_ps(f9), vf10 = _mm_set1_ps(f10);
        const __m128 vf11 = _mm_set1_ps(f11), vf12 = _mm_set1_ps(f12);
        const __m128 vf13 = _mm_set1_ps(f13), vf14 = _mm_set1_ps(f14);
        const __m128 vf15 = _mm_set1_ps(f15), vf16 = _mm_set1_ps(f16);
        for (; i <= end - 4; i += 4) {
            __m128 y = _mm_loadu_ps(yFrac + i);
            __m128 ys = _mm_loadu_ps(ySmooth + i);
            __m128 ym1 = _mm_sub_ps(y, vone);

            __m128 a0 = _mm_add_ps(vf1, _mm_mul_ps(vf9, y));
            __m128 a1 = _mm_add_ps(vf2, _mm_mul_ps(vf10, y));
            __m128 x0 = _mm_add_ps(a0, _mm_mul_ps(vfx, _mm_sub_ps(a1, a0)));

            __m128 a2 = _mm_add_ps(vf3, _mm_mul_ps(vf11, ym1));
            __m128 a3 = _mm_add_ps(vf4, _mm_mul_ps(vf12, ym1));
            __m128 x1 = _mm_add_ps(a2, _mm_mul_ps(vfx, _mm_sub_ps(a3, a2)));
            __m128 y0 = _mm_add_ps(x0, _mm_mul_ps(ys, _mm_sub_ps(x1, x0)));

            __m128 a4 = _mm_add_ps(vf5, _mm_mul_ps(vf13, y));
            __m128 a5 = _mm_add_ps(vf6, _mm_mul_ps(vf14, y));
            __m128 x2 = _mm_add_ps(a4, _mm_mul_ps(vfx, _mm_sub_ps(a5, a4)));

            __m128 a6 = _mm_add_ps(vf7, _mm_mul_ps(vf15, ym1));
            __m128 a7 = _mm_add_ps(vf8, _mm_mul_ps(vf16, ym1));
            __m128 x3 = _mm_add_ps(a6, _mm_mul_ps(vfx, _mm_sub_ps(a7, a6)));
            __m128 y1 = _mm_add_ps(x2, _mm_mul_ps(ys, _mm_sub_ps(x3, x2)));

            __m128 val = _mm_mul_ps(vamp, _mm_add_ps(y0, _mm_mul_ps(vfz, _mm_sub_ps(y1, y0))));
            __m128 cur = directStore ? vzero : _mm_loadu_ps(raw + colBase + i);
            _mm_storeu_ps(raw + colBase + i, _mm_add_ps(cur, val));
        }
    }
#elif defined(PILLOW_USE_NEON)
    if (end - i >= 4) {
        const float32x4_t vfx = vdupq_n_f32(fx);
        const float32x4_t vfz = vdupq_n_f32(fz);
        const float32x4_t vamp = vdupq_n_f32(amplitude);
        const float32x4_t vone = vdupq_n_f32(1.0f);
        const float32x4_t vzero = vdupq_n_f32(0.0f);
        const float32x4_t vf1 = vdupq_n_f32(f1), vf2 = vdupq_n_f32(f2);
        const float32x4_t vf3 = vdupq_n_f32(f3), vf4 = vdupq_n_f32(f4);
        const float32x4_t vf5 = vdupq_n_f32(f5), vf6 = vdupq_n_f32(f6);
        const float32x4_t vf7 = vdupq_n_f32(f7), vf8 = vdupq_n_f32(f8);
        const float32x4_t vf9 = vdupq_n_f32(f9), vf10 = vdupq_n_f32(f10);
        const float32x4_t vf11 = vdupq_n_f32(f11), vf12 = vdupq_n_f32(f12);
        const float32x4_t vf13 = vdupq_n_f32(f13), vf14 = vdupq_n_f32(f14);
        const float32x4_t vf15 = vdupq_n_f32(f15), vf16 = vdupq_n_f32(f16);
        for (; i <= end - 4; i += 4) {
            float32x4_t y = vld1q_f32(yFrac + i);
            float32x4_t ys = vld1q_f32(ySmooth + i);
            float32x4_t ym1 = vsubq_f32(y, vone);

            float32x4_t a0 = vaddq_f32(vf1, vmulq_f32(vf9, y));
            float32x4_t a1 = vaddq_f32(vf2, vmulq_f32(vf10, y));
            float32x4_t x0 = vaddq_f32(a0, vmulq_f32(vfx, vsubq_f32(a1, a0)));

            float32x4_t a2 = vaddq_f32(vf3, vmulq_f32(vf11, ym1));
            float32x4_t a3 = vaddq_f32(vf4, vmulq_f32(vf12, ym1));
            float32x4_t x1 = vaddq_f32(a2, vmulq_f32(vfx, vsubq_f32(a3, a2)));
            float32x4_t y0 = vaddq_f32(x0, vmulq_f32(ys, vsubq_f32(x1, x0)));

            float32x4_t a4 = vaddq_f32(vf5, vmulq_f32(vf13, y));
            float32x4_t a5 = vaddq_f32(vf6, vmulq_f32(vf14, y));
            float32x4_t x2 = vaddq_f32(a4, vmulq_f32(vfx, vsubq_f32(a5, a4)));

            float32x4_t a6 = vaddq_f32(vf7, vmulq_f32(vf15, ym1));
            float32x4_t a7 = vaddq_f32(vf8, vmulq_f32(vf16, ym1));
            float32x4_t x3 = vaddq_f32(a6, vmulq_f32(vfx, vsubq_f32(a7, a6)));
            float32x4_t y1 = vaddq_f32(x2, vmulq_f32(ys, vsubq_f32(x3, x2)));

            float32x4_t val = vmulq_f32(vamp, vaddq_f32(y0, vmulq_f32(vfz, vsubq_f32(y1, y0))));
            float32x4_t cur = directStore ? vzero : vld1q_f32(raw + colBase + i);
            vst1q_f32(raw + colBase + i, vaddq_f32(cur, val));
        }
    }
#endif
    for (; i < end; ++i) {
        float y = yFrac[i];
        float ym1 = y - 1.0f;
        float ys = ySmooth[i];
        float a0 = f1 + f9 * y;
        float a1 = f2 + f10 * y;
        float a2 = f3 + f11 * ym1;
        float a3 = f4 + f12 * ym1;
        float a4 = f5 + f13 * y;
        float a5 = f6 + f14 * y;
        float a6 = f7 + f15 * ym1;
        float a7 = f8 + f16 * ym1;
        float x0 = a0 + fx * (a1 - a0);
        float x1 = a2 + fx * (a3 - a2);
        float x2 = a4 + fx * (a5 - a4);
        float x3 = a6 + fx * (a7 - a6);
        float y0 = x0 + ys * (x1 - x0);
        float y1 = x2 + ys * (x3 - x2);
        float val = amplitude * (y0 + fz * (y1 - y0));
        raw[colBase + i] = (directStore ? 0.0f : raw[colBase + i]) + val;
    }
}

static void PILLOW_FN(pillow_perlin_volume_3d_impl)(
        float *raw,
        const int32_t *p,
        const float *pgx,
        const float *pgy,
        const float *pgz,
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
        int32_t xOuter,
        int32_t directStore,
        int32_t stdGrad,
        const uint32_t *permPair) {
    (void) stdGrad;
    (void) permPair;
    if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || runCount <= 0) return;
    if (runCount > sizeY) runCount = sizeY;
#if defined(PILLOW_USE_AVX512)
    int32_t yFloorExpBuf[512];
    const int32_t *vecYFloor = NULL;
    if (runCount == sizeY) {
        vecYFloor = runYFloor;
    } else if (stdGrad && permPair != NULL && sizeY >= 2 && sizeY <= 512 && runCount * 4 > sizeY) {
        int32_t rs = 0;
        for (int32_t r = 0; r < runCount; ++r) {
            int32_t end = runEnd[r];
            if (end <= rs) continue;
            if (end > sizeY) end = sizeY;
            int32_t yf = runYFloor[r];
            for (int32_t k = rs; k < end; ++k) {
                yFloorExpBuf[k] = yf;
            }
            rs = end;
            if (rs >= sizeY) break;
        }
        if (rs == sizeY) {
            vecYFloor = yFloorExpBuf;
        }
    }
    if (vecYFloor != NULL) {
#else
    if (runCount == sizeY) {
        const int32_t *vecYFloor = runYFloor;
#endif
#if defined(PILLOW_USE_AVX512)
        const __m512 vGx16 = _mm512_setr_ps(
                1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f,
                0.0f,  0.0f,  0.0f,  0.0f,  1.0f,  0.0f, -1.0f,  0.0f);
        const __m512 vGy16 = _mm512_setr_ps(
                1.0f,  1.0f, -1.0f, -1.0f,  0.0f,  0.0f,  0.0f,  0.0f,
                1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f);
        const __m512 vGz16 = _mm512_setr_ps(
                0.0f,  0.0f,  0.0f,  0.0f,  1.0f,  1.0f, -1.0f, -1.0f,
                1.0f,  1.0f, -1.0f, -1.0f,  0.0f,  1.0f,  0.0f, -1.0f);
        const __m512i v255 = _mm512_set1_epi32(255);
        const __m512i vOneI = _mm512_set1_epi32(1);
        const __m512 vOneF = _mm512_set1_ps(1.0f);
#endif
        for (int32_t j = 0; j < sizeZ; ++j) {
            const float f17 = zFrac[j];
            const float f17m1 = f17 - 1.0f;
            const float f18 = zSmooth[j];
            const int32_t kz = zFloor[j] & 255;
            for (int32_t l = 0; l < sizeX; ++l) {
                const int32_t colBase = (xOuter ? (l * sizeZ + j) : (j * sizeX + l)) * sizeY;
                const int32_t j1 = xPerm0[l] & 255;
                const int32_t k1 = xPerm1[l] & 255;
                const float f19 = xFrac[l];
                const float f19m1 = f19 - 1.0f;
                const float f20 = xSmooth[l];

                int32_t i2 = 0;
#if defined(PILLOW_USE_AVX512)
                if (sizeY >= 2 && stdGrad && permPair != NULL) {
                    const __m512 vfx = _mm512_set1_ps(f20);
                    const __m512 vfz = _mm512_set1_ps(f18);
                    const __m512 vamp = _mm512_set1_ps(amplitude);
                    const __m512 vzero = _mm512_setzero_ps();
                    const __m512 vF19 = _mm512_set1_ps(f19);
                    const __m512 vF19m1 = _mm512_set1_ps(f19m1);
                    const __m512 vF17 = _mm512_set1_ps(f17);
                    const __m512 vF17m1 = _mm512_set1_ps(f17m1);
                    const __m512 vGxF19 = _mm512_mul_ps(vGx16, vF19);
                    const __m512 vGxF19m1 = _mm512_mul_ps(vGx16, vF19m1);
                    const __m512 vGzF17 = _mm512_mul_ps(vGz16, vF17);
                    const __m512 vGzF17m1 = _mm512_mul_ps(vGz16, vF17m1);
                    const __m512 vLut0 = _mm512_add_ps(vGxF19, vGzF17);
                    const __m512 vLut1 = _mm512_add_ps(vGxF19m1, vGzF17);
                    const __m512 vLut4 = _mm512_add_ps(vGxF19, vGzF17m1);
                    const __m512 vLut5 = _mm512_add_ps(vGxF19m1, vGzF17m1);
                    const __m512i vJ1 = _mm512_set1_epi32(j1);
                    const __m512i vK1 = _mm512_set1_epi32(k1);
                    const __m512i vKz = _mm512_set1_epi32(kz);
                    const __m512i vZeroI = _mm512_setzero_si512();
                    /* Wave 10A: 6-gather paired-perm AVX-512 loop + masked tail (zero scalar fallback!) */
                    for (; i2 < sizeY; i2 += 16) {
                        const int32_t rem = sizeY - i2;
                        const __mmask16 kMask = (rem >= 16) ? (__mmask16) 0xFFFFu : (__mmask16) ((1u << rem) - 1u);
                        __m512i vYfm = _mm512_and_si512(
                                (rem >= 16) ? _mm512_loadu_si512(vecYFloor + i2) : _mm512_maskz_loadu_epi32(kMask, vecYFloor + i2),
                                v255);
                        __m512 vy = (rem >= 16) ? _mm512_loadu_ps(yFrac + i2) : _mm512_maskz_loadu_ps(kMask, yFrac + i2);
                        __m512 vym1 = _mm512_sub_ps(vy, vOneF);
                        __m512 ys = (rem >= 16) ? _mm512_loadu_ps(ySmooth + i2) : _mm512_maskz_loadu_ps(kMask, ySmooth + i2);

                        __m512i vJ1Y = _mm512_add_epi32(vJ1, vYfm);
                        __m512i vK1Y = _mm512_add_epi32(vK1, vYfm);
                        __m512i vJP = (rem >= 16)
                                ? _mm512_i32gather_epi32(vJ1Y, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vJ1Y, permPair, 4);
                        __m512i vKP = (rem >= 16)
                                ? _mm512_i32gather_epi32(vK1Y, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vK1Y, permPair, 4);
                        __m512i vIdx0 = _mm512_add_epi32(_mm512_and_si512(vJP, v255), vKz);
                        __m512i vIdx2 = _mm512_add_epi32(_mm512_srli_epi32(vJP, 8), vKz);
                        __m512i vIdx1 = _mm512_add_epi32(_mm512_and_si512(vKP, v255), vKz);
                        __m512i vIdx3 = _mm512_add_epi32(_mm512_srli_epi32(vKP, 8), vKz);

                        __m512i g04 = (rem >= 16)
                                ? _mm512_i32gather_epi32(vIdx0, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx0, permPair, 4);
                        __m512i g15 = (rem >= 16)
                                ? _mm512_i32gather_epi32(vIdx1, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx1, permPair, 4);
                        __m512i g26 = (rem >= 16)
                                ? _mm512_i32gather_epi32(vIdx2, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx2, permPair, 4);
                        __m512i g37 = (rem >= 16)
                                ? _mm512_i32gather_epi32(vIdx3, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx3, permPair, 4);

                        __m512 a0 = _mm512_add_ps(_mm512_permutexvar_ps(g04, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g04, vGy16), vy));
                        __m512 a1 = _mm512_add_ps(_mm512_permutexvar_ps(g15, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g15, vGy16), vy));
                        __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));

                        __m512 a2 = _mm512_add_ps(_mm512_permutexvar_ps(g26, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g26, vGy16), vym1));
                        __m512 a3 = _mm512_add_ps(_mm512_permutexvar_ps(g37, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g37, vGy16), vym1));
                        __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
                        __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

                        __m512i g4 = _mm512_srli_epi32(g04, 8);
                        __m512i g5 = _mm512_srli_epi32(g15, 8);
                        __m512 a4 = _mm512_add_ps(_mm512_permutexvar_ps(g4, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g4, vGy16), vy));
                        __m512 a5 = _mm512_add_ps(_mm512_permutexvar_ps(g5, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g5, vGy16), vy));
                        __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));

                        __m512i g6 = _mm512_srli_epi32(g26, 8);
                        __m512i g7 = _mm512_srli_epi32(g37, 8);
                        __m512 a6 = _mm512_add_ps(_mm512_permutexvar_ps(g6, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g6, vGy16), vym1));
                        __m512 a7 = _mm512_add_ps(_mm512_permutexvar_ps(g7, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g7, vGy16), vym1));
                        __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
                        __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

                        __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
                        if (rem >= 16) {
                            __m512 cur = directStore ? vzero : _mm512_loadu_ps(raw + colBase + i2);
                            _mm512_storeu_ps(raw + colBase + i2, _mm512_add_ps(cur, val));
                        } else {
                            __m512 cur = directStore ? vzero : _mm512_maskz_loadu_ps(kMask, raw + colBase + i2);
                            _mm512_mask_storeu_ps(raw + colBase + i2, kMask, _mm512_add_ps(cur, val));
                            i2 = sizeY;
                            break;
                        }
                    }
                } else if (sizeY >= 16) {
                    const __m512 vfx = _mm512_set1_ps(f20);
                    const __m512 vfz = _mm512_set1_ps(f18);
                    const __m512 vamp = _mm512_set1_ps(amplitude);
                    const __m512 vzero = _mm512_setzero_ps();
                    if (stdGrad) {
                        const __m512 vF19 = _mm512_set1_ps(f19);
                        const __m512 vF19m1 = _mm512_set1_ps(f19m1);
                        const __m512 vF17 = _mm512_set1_ps(f17);
                        const __m512 vF17m1 = _mm512_set1_ps(f17m1);
                        const __m512 vGxF19 = _mm512_mul_ps(vGx16, vF19);
                        const __m512 vGxF19m1 = _mm512_mul_ps(vGx16, vF19m1);
                        const __m512 vGzF17 = _mm512_mul_ps(vGz16, vF17);
                        const __m512 vGzF17m1 = _mm512_mul_ps(vGz16, vF17m1);
                        const __m512 vLut0 = _mm512_add_ps(vGxF19, vGzF17);
                        const __m512 vLut1 = _mm512_add_ps(vGxF19m1, vGzF17);
                        const __m512 vLut4 = _mm512_add_ps(vGxF19, vGzF17m1);
                        const __m512 vLut5 = _mm512_add_ps(vGxF19m1, vGzF17m1);
                        const __m512i vJ1 = _mm512_set1_epi32(j1);
                        const __m512i vK1 = _mm512_set1_epi32(k1);
                        const __m512i vKz = _mm512_set1_epi32(kz);
                        for (; i2 <= sizeY - 16; i2 += 16) {
                            __m512i vYfm = _mm512_and_si512(_mm512_loadu_si512(vecYFloor + i2), v255);
                            __m512 vy = _mm512_loadu_ps(yFrac + i2);
                            __m512 vym1 = _mm512_sub_ps(vy, vOneF);
                            __m512 ys = _mm512_loadu_ps(ySmooth + i2);

                            __m512i vJ1Y = _mm512_add_epi32(vJ1, vYfm);
                            __m512i vK1Y = _mm512_add_epi32(vK1, vYfm);
                            __m512i vIdx0 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vJ1Y, p, 4), v255), vKz);
                            __m512i vIdx2 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(_mm512_add_epi32(vJ1Y, vOneI), p, 4), v255), vKz);
                            __m512i vIdx1 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vK1Y, p, 4), v255), vKz);
                            __m512i vIdx3 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(_mm512_add_epi32(vK1Y, vOneI), p, 4), v255), vKz);

                            __m512i g0 = _mm512_i32gather_epi32(vIdx0, p, 4);
                            __m512i g1 = _mm512_i32gather_epi32(vIdx1, p, 4);
                            __m512 a0 = _mm512_add_ps(_mm512_permutexvar_ps(g0, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g0, vGy16), vy));
                            __m512 a1 = _mm512_add_ps(_mm512_permutexvar_ps(g1, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g1, vGy16), vy));
                            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));

                            __m512i g2 = _mm512_i32gather_epi32(vIdx2, p, 4);
                            __m512i g3 = _mm512_i32gather_epi32(vIdx3, p, 4);
                            __m512 a2 = _mm512_add_ps(_mm512_permutexvar_ps(g2, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g2, vGy16), vym1));
                            __m512 a3 = _mm512_add_ps(_mm512_permutexvar_ps(g3, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g3, vGy16), vym1));
                            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
                            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

                            __m512i g4 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx0, vOneI), p, 4);
                            __m512i g5 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx1, vOneI), p, 4);
                            __m512 a4 = _mm512_add_ps(_mm512_permutexvar_ps(g4, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g4, vGy16), vy));
                            __m512 a5 = _mm512_add_ps(_mm512_permutexvar_ps(g5, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g5, vGy16), vy));
                            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));

                            __m512i g6 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx2, vOneI), p, 4);
                            __m512i g7 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx3, vOneI), p, 4);
                            __m512 a6 = _mm512_add_ps(_mm512_permutexvar_ps(g6, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g6, vGy16), vym1));
                            __m512 a7 = _mm512_add_ps(_mm512_permutexvar_ps(g7, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g7, vGy16), vym1));
                            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
                            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

                            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
                            __m512 cur = directStore ? vzero : _mm512_loadu_ps(raw + colBase + i2);
                            _mm512_storeu_ps(raw + colBase + i2, _mm512_add_ps(cur, val));
                        }
                    } else {
                        for (; i2 <= sizeY - 16; i2 += 16) {
                            _Alignas(64) float t0[16], t1[16], t2[16], t3[16], t4[16], t5[16], t6[16], t7[16];
                            for (int32_t k = 0; k < 16; ++k) {
                                int32_t idxY = i2 + k;
                                int32_t j2m = vecYFloor[idxY] & 255;
                                float y = yFrac[idxY];
                                float ym1 = y - 1.0f;
                                int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                                int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                                int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                                int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;
                                t0[k] = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                                t4[k] = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                                t1[k] = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                                t5[k] = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                                t2[k] = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                                t6[k] = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                                t3[k] = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                                t7[k] = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                            }
                            __m512 ys = _mm512_loadu_ps(ySmooth + i2);
                            __m512 a0 = _mm512_load_ps(t0), a1 = _mm512_load_ps(t1);
                            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));
                            __m512 a2 = _mm512_load_ps(t2), a3 = _mm512_load_ps(t3);
                            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
                            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

                            __m512 a4 = _mm512_load_ps(t4), a5 = _mm512_load_ps(t5);
                            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));
                            __m512 a6 = _mm512_load_ps(t6), a7 = _mm512_load_ps(t7);
                            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
                            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

                            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
                            __m512 cur = directStore ? vzero : _mm512_loadu_ps(raw + colBase + i2);
                            _mm512_storeu_ps(raw + colBase + i2, _mm512_add_ps(cur, val));
                        }
                    }
                }
#endif
#if defined(PILLOW_USE_AVX2)
                if (sizeY - i2 >= 8) {
                    const __m256 vfx = _mm256_set1_ps(f20);
                    const __m256 vfz = _mm256_set1_ps(f18);
                    const __m256 vamp = _mm256_set1_ps(amplitude);
                    const __m256 vzero = _mm256_setzero_ps();
                    for (; i2 <= sizeY - 8; i2 += 8) {
                        float t0[8], t1[8], t2[8], t3[8], t4[8], t5[8], t6[8], t7[8];
                        for (int32_t k = 0; k < 8; ++k) {
                            int32_t idxY = i2 + k;
                            int32_t j2m = vecYFloor[idxY] & 255;
                            float y = yFrac[idxY];
                            float ym1 = y - 1.0f;
                            int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                            int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                            int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                            int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;
                            t0[k] = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                            t4[k] = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                            t1[k] = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                            t5[k] = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                            t2[k] = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                            t6[k] = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                            t3[k] = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                            t7[k] = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                        }
                        __m256 ys = _mm256_loadu_ps(ySmooth + i2);
                        __m256 a0 = _mm256_loadu_ps(t0), a1 = _mm256_loadu_ps(t1);
                        __m256 x0 = _mm256_add_ps(a0, _mm256_mul_ps(vfx, _mm256_sub_ps(a1, a0)));
                        __m256 a2 = _mm256_loadu_ps(t2), a3 = _mm256_loadu_ps(t3);
                        __m256 x1 = _mm256_add_ps(a2, _mm256_mul_ps(vfx, _mm256_sub_ps(a3, a2)));
                        __m256 y0 = _mm256_add_ps(x0, _mm256_mul_ps(ys, _mm256_sub_ps(x1, x0)));

                        __m256 a4 = _mm256_loadu_ps(t4), a5 = _mm256_loadu_ps(t5);
                        __m256 x2 = _mm256_add_ps(a4, _mm256_mul_ps(vfx, _mm256_sub_ps(a5, a4)));
                        __m256 a6 = _mm256_loadu_ps(t6), a7 = _mm256_loadu_ps(t7);
                        __m256 x3 = _mm256_add_ps(a6, _mm256_mul_ps(vfx, _mm256_sub_ps(a7, a6)));
                        __m256 y1 = _mm256_add_ps(x2, _mm256_mul_ps(ys, _mm256_sub_ps(x3, x2)));

                        __m256 val = _mm256_mul_ps(vamp, _mm256_add_ps(y0, _mm256_mul_ps(vfz, _mm256_sub_ps(y1, y0))));
                        __m256 cur = directStore ? vzero : _mm256_loadu_ps(raw + colBase + i2);
                        _mm256_storeu_ps(raw + colBase + i2, _mm256_add_ps(cur, val));
                    }
                }
#elif defined(PILLOW_USE_NEON)
                if (sizeY >= 4) {
                    const float32x4_t vfx = vdupq_n_f32(f20);
                    const float32x4_t vfz = vdupq_n_f32(f18);
                    const float32x4_t vamp = vdupq_n_f32(amplitude);
                    const float32x4_t vzero = vdupq_n_f32(0.0f);
                    for (; i2 <= sizeY - 4; i2 += 4) {
                        float t0[4], t1[4], t2[4], t3[4], t4[4], t5[4], t6[4], t7[4];
                        for (int32_t k = 0; k < 4; ++k) {
                            int32_t idxY = i2 + k;
                            int32_t j2m = vecYFloor[idxY] & 255;
                            float y = yFrac[idxY];
                            float ym1 = y - 1.0f;
                            int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                            int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                            int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                            int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;
                            t0[k] = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                            t4[k] = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                            t1[k] = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                            t5[k] = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                            t2[k] = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                            t6[k] = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                            t3[k] = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                            t7[k] = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                        }
                        float32x4_t ys = vld1q_f32(ySmooth + i2);
                        float32x4_t a0 = vld1q_f32(t0), a1 = vld1q_f32(t1);
                        float32x4_t x0 = vaddq_f32(a0, vmulq_f32(vfx, vsubq_f32(a1, a0)));
                        float32x4_t a2 = vld1q_f32(t2), a3 = vld1q_f32(t3);
                        float32x4_t x1 = vaddq_f32(a2, vmulq_f32(vfx, vsubq_f32(a3, a2)));
                        float32x4_t y0 = vaddq_f32(x0, vmulq_f32(ys, vsubq_f32(x1, x0)));

                        float32x4_t a4 = vld1q_f32(t4), a5 = vld1q_f32(t5);
                        float32x4_t x2 = vaddq_f32(a4, vmulq_f32(vfx, vsubq_f32(a5, a4)));
                        float32x4_t a6 = vld1q_f32(t6), a7 = vld1q_f32(t7);
                        float32x4_t x3 = vaddq_f32(a6, vmulq_f32(vfx, vsubq_f32(a7, a6)));
                        float32x4_t y1 = vaddq_f32(x2, vmulq_f32(ys, vsubq_f32(x3, x2)));

                        float32x4_t val = vmulq_f32(vamp, vaddq_f32(y0, vmulq_f32(vfz, vsubq_f32(y1, y0))));
                        float32x4_t cur = directStore ? vzero : vld1q_f32(raw + colBase + i2);
                        vst1q_f32(raw + colBase + i2, vaddq_f32(cur, val));
                    }
                }
#endif
                for (; i2 < sizeY; ++i2) {
                    int32_t j2m = vecYFloor[i2] & 255;
                    float y = yFrac[i2];
                    float ym1 = y - 1.0f;
                    float ys = ySmooth[i2];
                    int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                    int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                    int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                    int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;
                    float a0 = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                    float a1 = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                    float x0 = a0 + f20 * (a1 - a0);
                    float a2 = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                    float a3 = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                    float x1 = a2 + f20 * (a3 - a2);
                    float y0 = x0 + ys * (x1 - x0);
                    float a4 = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                    float a5 = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                    float x2 = a4 + f20 * (a5 - a4);
                    float a6 = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                    float a7 = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                    float x3 = a6 + f20 * (a7 - a6);
                    float y1 = x2 + ys * (x3 - x2);
                    float val = amplitude * (y0 + f18 * (y1 - y0));
                    raw[colBase + i2] = (directStore ? 0.0f : raw[colBase + i2]) + val;
                }
            }
        }
        return;
    }

    for (int32_t j = 0; j < sizeZ; ++j) {
        const float f17 = zFrac[j];
        const float f17m1 = f17 - 1.0f;
        const float f18 = zSmooth[j];
        const int32_t kz = zFloor[j] & 255;
        for (int32_t l = 0; l < sizeX; ++l) {
            const int32_t colBase = (xOuter ? (l * sizeZ + j) : (j * sizeX + l)) * sizeY;
            const int32_t j1 = xPerm0[l] & 255;
            const int32_t k1 = xPerm1[l] & 255;
            const float f19 = xFrac[l];
            const float f19m1 = f19 - 1.0f;
            const float f20 = xSmooth[l];

            int32_t runStart = 0;
            for (int32_t r = 0; r < runCount; ++r) {
                int32_t end = runEnd[r];
                if (end <= runStart) continue;
                if (end > sizeY) end = sizeY;
                int32_t j2m = runYFloor[r] & 255;
                int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;

                float f1 = pgx[idx0] * f19 + pgz[idx0] * f17;
                float f9 = pgy[idx0];
                float f5 = pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1;
                float f13 = pgy[idx0 + 1];
                float f2 = pgx[idx1] * f19m1 + pgz[idx1] * f17;
                float f10 = pgy[idx1];
                float f6 = pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1;
                float f14 = pgy[idx1 + 1];
                float f3 = pgx[idx2] * f19 + pgz[idx2] * f17;
                float f11 = pgy[idx2];
                float f7 = pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1;
                float f15 = pgy[idx2 + 1];
                float f4 = pgx[idx3] * f19m1 + pgz[idx3] * f17;
                float f12 = pgy[idx3];
                float f8 = pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1;
                float f16 = pgy[idx3 + 1];

                PILLOW_FN(add_run_simd)(raw, colBase, runStart, end, yFrac, ySmooth, f20, f18, amplitude,
                        f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12, f13, f14, f15, f16, directStore);
                runStart = end;
                if (runStart >= sizeY) break;
            }
        }
    }
}

void PILLOW_FN(pillow_perlin_volume_3d)(
        float *raw,
        const int32_t *p,
        const float *pgx,
        const float *pgy,
        const float *pgz,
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
        int32_t xOuter) {
    PILLOW_FN(pillow_perlin_volume_3d_impl)(
            raw, p, pgx, pgy, pgz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd,
            sizeX, sizeY, sizeZ, runCount, amplitude, xOuter, 0, 0, NULL);
}

static void PILLOW_FN(pillow_smeared_masked_impl)(
        float *raw,
        const int32_t *p,
        const float *pgx,
        const float *pgy,
        const float *pgz,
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
        int32_t xOuter,
        int32_t directStore,
        int32_t stdGrad,
        int32_t strictlyAscending,
        const uint32_t *permPair) {
    (void) stdGrad;
    (void) strictlyAscending;
    (void) permPair;
    const int32_t minRun = 4;
    if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;
#if defined(PILLOW_USE_AVX512)
    const __m512 vGx16 = _mm512_setr_ps(
            1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f,
            0.0f,  0.0f,  0.0f,  0.0f,  1.0f,  0.0f, -1.0f,  0.0f);
    const __m512 vGy16 = _mm512_setr_ps(
            1.0f,  1.0f, -1.0f, -1.0f,  0.0f,  0.0f,  0.0f,  0.0f,
            1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f,  1.0f, -1.0f);
    const __m512 vGz16 = _mm512_setr_ps(
            0.0f,  0.0f,  0.0f,  0.0f,  1.0f,  1.0f, -1.0f, -1.0f,
            1.0f,  1.0f, -1.0f, -1.0f,  0.0f,  1.0f,  0.0f, -1.0f);
    const __m512i v255 = _mm512_set1_epi32(255);
    const __m512i vOneI = _mm512_set1_epi32(1);
    const __m512 vOneF = _mm512_set1_ps(1.0f);
#endif
    for (int32_t j = 0; j < sizeZ; ++j) {
        const float f17 = zFrac[j];
        const float f17m1 = f17 - 1.0f;
        const float f18 = zSmooth[j];
        const int32_t kz = zFloor[j] & 255;
        for (int32_t l = 0; l < sizeX; ++l) {
            const int32_t colIdx = xOuter ? (l * sizeZ + j) : (j * sizeX + l);
            const int32_t colBase = colIdx * sizeY;
            int32_t activeCnt = colActiveCount[colIdx];
            if (activeCnt <= 0) continue;
            if (activeCnt > sizeY) activeCnt = sizeY;

            const int32_t j1 = xPerm0[l] & 255;
            const int32_t k1 = xPerm1[l] & 255;
            const float f19 = xFrac[l];
            const float f19m1 = f19 - 1.0f;
            const float f20 = xSmooth[l];
#if defined(PILLOW_USE_AVX512)
            __m512 vLut0 = _mm512_setzero_ps(), vLut1 = _mm512_setzero_ps();
            __m512 vLut4 = _mm512_setzero_ps(), vLut5 = _mm512_setzero_ps();
            int32_t lutReady = 0;
#endif

            int32_t prevJ2m = -1;
            float f1 = 0, f2 = 0, f3 = 0, f4 = 0, f5 = 0, f6 = 0, f7 = 0, f8 = 0;
            float f9 = 0, f10 = 0, f11 = 0, f12 = 0, f13 = 0, f14 = 0, f15 = 0, f16 = 0;

            for (int32_t a = 0; a < activeCnt; ) {
                int32_t i2 = colActiveY[colBase + a];
                if ((uint32_t)i2 >= (uint32_t)sizeY) { ++a; continue; }
                int32_t j2m = yFloorArr[i2] & 255;

                /* Same-yFloor contiguous run -> broadcast gradients across the whole run */
                if (a + minRun <= activeCnt
                        && i2 + minRun <= sizeY
                        && colActiveY[colBase + a + minRun - 1] == i2 + minRun - 1
                        && (yFloorArr[i2 + 1] & 255) == j2m
                        && (yFloorArr[i2 + 2] & 255) == j2m
                        && (yFloorArr[i2 + 3] & 255) == j2m) {
                    if (j2m != prevJ2m) {
                        prevJ2m = j2m;
                        int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                        int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                        int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                        int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;
                        f1 = pgx[idx0] * f19 + pgz[idx0] * f17;
                        f9 = pgy[idx0];
                        f5 = pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1;
                        f13 = pgy[idx0 + 1];
                        f2 = pgx[idx1] * f19m1 + pgz[idx1] * f17;
                        f10 = pgy[idx1];
                        f6 = pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1;
                        f14 = pgy[idx1 + 1];
                        f3 = pgx[idx2] * f19 + pgz[idx2] * f17;
                        f11 = pgy[idx2];
                        f7 = pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1;
                        f15 = pgy[idx2 + 1];
                        f4 = pgx[idx3] * f19m1 + pgz[idx3] * f17;
                        f12 = pgy[idx3];
                        f8 = pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1;
                        f16 = pgy[idx3 + 1];
                    }
                    int32_t runEndA = a + minRun;
                    while (runEndA < activeCnt
                            && i2 + (runEndA - a) < sizeY
                            && colActiveY[colBase + runEndA] == i2 + (runEndA - a)
                            && (yFloorArr[i2 + (runEndA - a)] & 255) == j2m) {
                        ++runEndA;
                    }
                    PILLOW_FN(add_run_simd)(raw, colBase, i2, i2 + (runEndA - a), yFudged, ySmooth, f20, f18, amplitude,
                            f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12, f13, f14, f15, f16, directStore);
                    a = runEndA;
                    continue;
                }

#if defined(PILLOW_USE_AVX512)
                /* Wave 10A: 6-gather paired-perm AVX-512 + masked tail (handles rem = 2..16 in 1 vector pass!) */
                if (stdGrad && permPair != NULL && activeCnt - a >= 2) {
                    const int32_t batch = (activeCnt - a >= 16) ? 16 : (activeCnt - a);
                    const __mmask16 kMask = (batch == 16) ? (__mmask16) 0xFFFFu : (__mmask16) ((1u << batch) - 1u);
                    const __m512 vfx = _mm512_set1_ps(f20);
                    const __m512 vfz = _mm512_set1_ps(f18);
                    const __m512 vamp = _mm512_set1_ps(amplitude);
                    const __m512 vzero = _mm512_setzero_ps();
                    const __m512i vZeroI = _mm512_setzero_si512();
                    if (!lutReady) {
                        const __m512 vGxF19 = _mm512_mul_ps(vGx16, _mm512_set1_ps(f19));
                        const __m512 vGxF19m1 = _mm512_mul_ps(vGx16, _mm512_set1_ps(f19m1));
                        const __m512 vGzF17 = _mm512_mul_ps(vGz16, _mm512_set1_ps(f17));
                        const __m512 vGzF17m1 = _mm512_mul_ps(vGz16, _mm512_set1_ps(f17m1));
                        vLut0 = _mm512_add_ps(vGxF19, vGzF17);
                        vLut1 = _mm512_add_ps(vGxF19m1, vGzF17);
                        vLut4 = _mm512_add_ps(vGxF19, vGzF17m1);
                        vLut5 = _mm512_add_ps(vGxF19m1, vGzF17m1);
                        lutReady = 1;
                    }
                    const int32_t isContig = strictlyAscending && (i2 + batch - 1 < sizeY) && (colActiveY[colBase + a + batch - 1] == i2 + batch - 1);
                    int32_t validBatch = 1;
                    __m512i vYIdx = vZeroI;
                    __m512i vYfm;
                    __m512 vy, ys;
                    if (isContig) {
                        vYfm = _mm512_and_si512(
                                (batch == 16) ? _mm512_loadu_si512(yFloorArr + i2) : _mm512_maskz_loadu_epi32(kMask, yFloorArr + i2),
                                v255);
                        vy = (batch == 16) ? _mm512_loadu_ps(yFudged + i2) : _mm512_maskz_loadu_ps(kMask, yFudged + i2);
                        ys = (batch == 16) ? _mm512_loadu_ps(ySmooth + i2) : _mm512_maskz_loadu_ps(kMask, ySmooth + i2);
                    } else {
                        vYIdx = (batch == 16) ? _mm512_loadu_si512(colActiveY + colBase + a) : _mm512_maskz_loadu_epi32(kMask, colActiveY + colBase + a);
                        __mmask16 badMask = _mm512_mask_cmpge_epu32_mask(kMask, vYIdx, _mm512_set1_epi32(sizeY));
                        if (badMask != 0u) {
                            validBatch = 0;
                        } else {
                            vYfm = _mm512_and_si512(
                                    (batch == 16) ? _mm512_i32gather_epi32(vYIdx, yFloorArr, 4) : _mm512_mask_i32gather_epi32(vZeroI, kMask, vYIdx, yFloorArr, 4),
                                    v255);
                            vy = (batch == 16) ? _mm512_i32gather_ps(vYIdx, yFudged, 4) : _mm512_mask_i32gather_ps(vzero, kMask, vYIdx, yFudged, 4);
                            ys = (batch == 16) ? _mm512_i32gather_ps(vYIdx, ySmooth, 4) : _mm512_mask_i32gather_ps(vzero, kMask, vYIdx, ySmooth, 4);
                        }
                    }
                    if (validBatch) {
                        __m512 vym1 = _mm512_sub_ps(vy, vOneF);
                        __m512i vJ1Y = _mm512_add_epi32(_mm512_set1_epi32(j1), vYfm);
                        __m512i vK1Y = _mm512_add_epi32(_mm512_set1_epi32(k1), vYfm);
                        __m512i vKz = _mm512_set1_epi32(kz);
                        __m512i vJP = (batch == 16)
                                ? _mm512_i32gather_epi32(vJ1Y, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vJ1Y, permPair, 4);
                        __m512i vKP = (batch == 16)
                                ? _mm512_i32gather_epi32(vK1Y, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vK1Y, permPair, 4);
                        __m512i vIdx0 = _mm512_add_epi32(_mm512_and_si512(vJP, v255), vKz);
                        __m512i vIdx2 = _mm512_add_epi32(_mm512_srli_epi32(vJP, 8), vKz);
                        __m512i vIdx1 = _mm512_add_epi32(_mm512_and_si512(vKP, v255), vKz);
                        __m512i vIdx3 = _mm512_add_epi32(_mm512_srli_epi32(vKP, 8), vKz);

                        __m512i g04 = (batch == 16)
                                ? _mm512_i32gather_epi32(vIdx0, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx0, permPair, 4);
                        __m512i g15 = (batch == 16)
                                ? _mm512_i32gather_epi32(vIdx1, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx1, permPair, 4);
                        __m512i g26 = (batch == 16)
                                ? _mm512_i32gather_epi32(vIdx2, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx2, permPair, 4);
                        __m512i g37 = (batch == 16)
                                ? _mm512_i32gather_epi32(vIdx3, permPair, 4)
                                : _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx3, permPair, 4);

                        __m512 a0 = _mm512_add_ps(_mm512_permutexvar_ps(g04, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g04, vGy16), vy));
                        __m512 a1 = _mm512_add_ps(_mm512_permutexvar_ps(g15, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g15, vGy16), vy));
                        __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));

                        __m512 a2 = _mm512_add_ps(_mm512_permutexvar_ps(g26, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g26, vGy16), vym1));
                        __m512 a3 = _mm512_add_ps(_mm512_permutexvar_ps(g37, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g37, vGy16), vym1));
                        __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
                        __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

                        __m512i g4 = _mm512_srli_epi32(g04, 8);
                        __m512i g5 = _mm512_srli_epi32(g15, 8);
                        __m512 a4 = _mm512_add_ps(_mm512_permutexvar_ps(g4, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g4, vGy16), vy));
                        __m512 a5 = _mm512_add_ps(_mm512_permutexvar_ps(g5, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g5, vGy16), vy));
                        __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));

                        __m512i g6 = _mm512_srli_epi32(g26, 8);
                        __m512i g7 = _mm512_srli_epi32(g37, 8);
                        __m512 a6 = _mm512_add_ps(_mm512_permutexvar_ps(g6, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g6, vGy16), vym1));
                        __m512 a7 = _mm512_add_ps(_mm512_permutexvar_ps(g7, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g7, vGy16), vym1));
                        __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
                        __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

                        __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
                        if (isContig) {
                            float *dst = raw + colBase + i2;
                            if (batch == 16) {
                                __m512 cur = directStore ? vzero : _mm512_loadu_ps(dst);
                                _mm512_storeu_ps(dst, _mm512_add_ps(cur, val));
                            } else {
                                __m512 cur = directStore ? vzero : _mm512_maskz_loadu_ps(kMask, dst);
                                _mm512_mask_storeu_ps(dst, kMask, _mm512_add_ps(cur, val));
                            }
                        } else {
                            _Alignas(64) float out16[16];
                            _mm512_store_ps(out16, val);
                            const int32_t *yPtr = colActiveY + colBase + a;
                            if (directStore) {
                                for (int32_t k = 0; k < batch; ++k) {
                                    raw[colBase + yPtr[k]] = 0.0f + out16[k];
                                }
                            } else {
                                for (int32_t k = 0; k < batch; ++k) {
                                    raw[colBase + yPtr[k]] = raw[colBase + yPtr[k]] + out16[k];
                                }
                            }
                        }
                        a += batch;
                        continue;
                    }
                } else if (activeCnt - a >= 16) {
                    const __m512 vfx = _mm512_set1_ps(f20);
                    const __m512 vfz = _mm512_set1_ps(f18);
                    const __m512 vamp = _mm512_set1_ps(amplitude);
                    const __m512 vzero = _mm512_setzero_ps();
                    if (stdGrad) {
                        if (!lutReady) {
                            const __m512 vGxF19 = _mm512_mul_ps(vGx16, _mm512_set1_ps(f19));
                            const __m512 vGxF19m1 = _mm512_mul_ps(vGx16, _mm512_set1_ps(f19m1));
                            const __m512 vGzF17 = _mm512_mul_ps(vGz16, _mm512_set1_ps(f17));
                            const __m512 vGzF17m1 = _mm512_mul_ps(vGz16, _mm512_set1_ps(f17m1));
                            vLut0 = _mm512_add_ps(vGxF19, vGzF17);
                            vLut1 = _mm512_add_ps(vGxF19m1, vGzF17);
                            vLut4 = _mm512_add_ps(vGxF19, vGzF17m1);
                            vLut5 = _mm512_add_ps(vGxF19m1, vGzF17m1);
                            lutReady = 1;
                        }
                        const int32_t isContig = strictlyAscending && (i2 + 15 < sizeY) && (colActiveY[colBase + a + 15] == i2 + 15);
                        int32_t validBatch = 1;
                        __m512i vYIdx = _mm512_setzero_si512();
                        __m512i vYfm;
                        __m512 vy, ys;
                        if (isContig) {
                            vYfm = _mm512_and_si512(_mm512_loadu_si512(yFloorArr + i2), v255);
                            vy = _mm512_loadu_ps(yFudged + i2);
                            ys = _mm512_loadu_ps(ySmooth + i2);
                        } else {
                            vYIdx = _mm512_loadu_si512(colActiveY + colBase + a);
                            __mmask16 badMask = _mm512_cmpge_epu32_mask(vYIdx, _mm512_set1_epi32(sizeY));
                            if (badMask != 0u) {
                                validBatch = 0;
                            } else {
                                vYfm = _mm512_and_si512(_mm512_i32gather_epi32(vYIdx, yFloorArr, 4), v255);
                                vy = _mm512_i32gather_ps(vYIdx, yFudged, 4);
                                ys = _mm512_i32gather_ps(vYIdx, ySmooth, 4);
                            }
                        }
                        if (validBatch) {
                            __m512 vym1 = _mm512_sub_ps(vy, vOneF);
                            __m512i vJ1Y = _mm512_add_epi32(_mm512_set1_epi32(j1), vYfm);
                            __m512i vK1Y = _mm512_add_epi32(_mm512_set1_epi32(k1), vYfm);
                            __m512i vKz = _mm512_set1_epi32(kz);
                            __m512i vIdx0 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vJ1Y, p, 4), v255), vKz);
                            __m512i vIdx2 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(_mm512_add_epi32(vJ1Y, vOneI), p, 4), v255), vKz);
                            __m512i vIdx1 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vK1Y, p, 4), v255), vKz);
                            __m512i vIdx3 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(_mm512_add_epi32(vK1Y, vOneI), p, 4), v255), vKz);

                            __m512i g0 = _mm512_i32gather_epi32(vIdx0, p, 4);
                            __m512i g1 = _mm512_i32gather_epi32(vIdx1, p, 4);
                            __m512 a0 = _mm512_add_ps(_mm512_permutexvar_ps(g0, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g0, vGy16), vy));
                            __m512 a1 = _mm512_add_ps(_mm512_permutexvar_ps(g1, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g1, vGy16), vy));
                            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));

                            __m512i g2 = _mm512_i32gather_epi32(vIdx2, p, 4);
                            __m512i g3 = _mm512_i32gather_epi32(vIdx3, p, 4);
                            __m512 a2 = _mm512_add_ps(_mm512_permutexvar_ps(g2, vLut0), _mm512_mul_ps(_mm512_permutexvar_ps(g2, vGy16), vym1));
                            __m512 a3 = _mm512_add_ps(_mm512_permutexvar_ps(g3, vLut1), _mm512_mul_ps(_mm512_permutexvar_ps(g3, vGy16), vym1));
                            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
                            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

                            __m512i g4 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx0, vOneI), p, 4);
                            __m512i g5 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx1, vOneI), p, 4);
                            __m512 a4 = _mm512_add_ps(_mm512_permutexvar_ps(g4, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g4, vGy16), vy));
                            __m512 a5 = _mm512_add_ps(_mm512_permutexvar_ps(g5, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g5, vGy16), vy));
                            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));

                            __m512i g6 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx2, vOneI), p, 4);
                            __m512i g7 = _mm512_i32gather_epi32(_mm512_add_epi32(vIdx3, vOneI), p, 4);
                            __m512 a6 = _mm512_add_ps(_mm512_permutexvar_ps(g6, vLut4), _mm512_mul_ps(_mm512_permutexvar_ps(g6, vGy16), vym1));
                            __m512 a7 = _mm512_add_ps(_mm512_permutexvar_ps(g7, vLut5), _mm512_mul_ps(_mm512_permutexvar_ps(g7, vGy16), vym1));
                            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
                            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

                            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
                            if (isContig) {
                                float *dst = raw + colBase + i2;
                                __m512 cur = directStore ? vzero : _mm512_loadu_ps(dst);
                                _mm512_storeu_ps(dst, _mm512_add_ps(cur, val));
                            } else {
                                _Alignas(64) float out16[16];
                                _mm512_store_ps(out16, val);
                                const int32_t *yPtr = colActiveY + colBase + a;
                                if (directStore) {
                                    for (int32_t k = 0; k < 16; ++k) {
                                        raw[colBase + yPtr[k]] = 0.0f + out16[k];
                                    }
                                } else {
                                    for (int32_t k = 0; k < 16; ++k) {
                                        raw[colBase + yPtr[k]] = raw[colBase + yPtr[k]] + out16[k];
                                    }
                                }
                            }
                            a += 16;
                            continue;
                        }
                    } else {
                        int32_t validBatch = 1;
                        int32_t yIdx16[16];
                        _Alignas(64) float t0[16], t1[16], t2[16], t3[16], t4[16], t5[16], t6[16], t7[16], ysA[16];
                        for (int32_t k = 0; k < 16; ++k) {
                            int32_t idxY = colActiveY[colBase + a + k];
                            if ((uint32_t) idxY >= (uint32_t) sizeY) {
                                validBatch = 0;
                                break;
                            }
                            yIdx16[k] = idxY;
                            int32_t yfm = yFloorArr[idxY] & 255;
                            float y = yFudged[idxY];
                            float ym1 = y - 1.0f;
                            ysA[k] = ySmooth[idxY];
                            int32_t idx0 = (p[j1 + yfm] & 255) + kz;
                            int32_t idx2 = (p[j1 + yfm + 1] & 255) + kz;
                            int32_t idx1 = (p[k1 + yfm] & 255) + kz;
                            int32_t idx3 = (p[k1 + yfm + 1] & 255) + kz;
                            t0[k] = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                            t4[k] = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                            t1[k] = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                            t5[k] = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                            t2[k] = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                            t6[k] = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                            t3[k] = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                            t7[k] = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                        }
                        if (validBatch) {
                            __m512 ys = _mm512_load_ps(ysA);
                            __m512 a0 = _mm512_load_ps(t0), a1 = _mm512_load_ps(t1);
                            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(vfx, _mm512_sub_ps(a1, a0)));
                            __m512 a2 = _mm512_load_ps(t2), a3 = _mm512_load_ps(t3);
                            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(vfx, _mm512_sub_ps(a3, a2)));
                            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(ys, _mm512_sub_ps(x1, x0)));

                            __m512 a4 = _mm512_load_ps(t4), a5 = _mm512_load_ps(t5);
                            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(vfx, _mm512_sub_ps(a5, a4)));
                            __m512 a6 = _mm512_load_ps(t6), a7 = _mm512_load_ps(t7);
                            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(vfx, _mm512_sub_ps(a7, a6)));
                            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(ys, _mm512_sub_ps(x3, x2)));

                            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(vfz, _mm512_sub_ps(y1, y0))));
                            if (strictlyAscending && yIdx16[15] - yIdx16[0] == 15) {
                                float *dst = raw + colBase + yIdx16[0];
                                __m512 cur = directStore ? vzero : _mm512_loadu_ps(dst);
                                _mm512_storeu_ps(dst, _mm512_add_ps(cur, val));
                            } else {
                                _Alignas(64) float out16[16];
                                _mm512_store_ps(out16, val);
                                if (directStore) {
                                    for (int32_t k = 0; k < 16; ++k) {
                                        raw[colBase + yIdx16[k]] = 0.0f + out16[k];
                                    }
                                } else {
                                    for (int32_t k = 0; k < 16; ++k) {
                                        raw[colBase + yIdx16[k]] = raw[colBase + yIdx16[k]] + out16[k];
                                    }
                                }
                            }
                            a += 16;
                            continue;
                        }
                    }
                }
#endif
#if defined(PILLOW_USE_AVX2)
                if (activeCnt - a >= 8) {
                    const __m256 vfx = _mm256_set1_ps(f20);
                    const __m256 vfz = _mm256_set1_ps(f18);
                    const __m256 vamp = _mm256_set1_ps(amplitude);
                    const __m256 vzero = _mm256_setzero_ps();
                    int32_t validBatch = 1;
                    int32_t yIdx8[8];
                    _Alignas(32) float t0[8], t1[8], t2[8], t3[8], t4[8], t5[8], t6[8], t7[8], ysA[8];
                    for (int32_t k = 0; k < 8; ++k) {
                        int32_t idxY = colActiveY[colBase + a + k];
                        if ((uint32_t) idxY >= (uint32_t) sizeY) {
                            validBatch = 0;
                            break;
                        }
                        yIdx8[k] = idxY;
                        int32_t yfm = yFloorArr[idxY] & 255;
                        float y = yFudged[idxY];
                        float ym1 = y - 1.0f;
                        ysA[k] = ySmooth[idxY];
                        int32_t idx0 = (p[j1 + yfm] & 255) + kz;
                        int32_t idx2 = (p[j1 + yfm + 1] & 255) + kz;
                        int32_t idx1 = (p[k1 + yfm] & 255) + kz;
                        int32_t idx3 = (p[k1 + yfm + 1] & 255) + kz;
                        t0[k] = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                        t4[k] = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                        t1[k] = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                        t5[k] = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                        t2[k] = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                        t6[k] = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                        t3[k] = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                        t7[k] = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                    }
                    if (validBatch) {
                        __m256 ys = _mm256_load_ps(ysA);
                        __m256 a0 = _mm256_load_ps(t0), a1 = _mm256_load_ps(t1);
                        __m256 x0 = _mm256_add_ps(a0, _mm256_mul_ps(vfx, _mm256_sub_ps(a1, a0)));
                        __m256 a2 = _mm256_load_ps(t2), a3 = _mm256_load_ps(t3);
                        __m256 x1 = _mm256_add_ps(a2, _mm256_mul_ps(vfx, _mm256_sub_ps(a3, a2)));
                        __m256 y0 = _mm256_add_ps(x0, _mm256_mul_ps(ys, _mm256_sub_ps(x1, x0)));

                        __m256 a4 = _mm256_load_ps(t4), a5 = _mm256_load_ps(t5);
                        __m256 x2 = _mm256_add_ps(a4, _mm256_mul_ps(vfx, _mm256_sub_ps(a5, a4)));
                        __m256 a6 = _mm256_load_ps(t6), a7 = _mm256_load_ps(t7);
                        __m256 x3 = _mm256_add_ps(a6, _mm256_mul_ps(vfx, _mm256_sub_ps(a7, a6)));
                        __m256 y1 = _mm256_add_ps(x2, _mm256_mul_ps(ys, _mm256_sub_ps(x3, x2)));

                        __m256 val = _mm256_mul_ps(vamp, _mm256_add_ps(y0, _mm256_mul_ps(vfz, _mm256_sub_ps(y1, y0))));
                        if (yIdx8[7] - yIdx8[0] == 7) {
                            float *dst = raw + colBase + yIdx8[0];
                            __m256 cur = directStore ? vzero : _mm256_loadu_ps(dst);
                            _mm256_storeu_ps(dst, _mm256_add_ps(cur, val));
                        } else {
                            _Alignas(32) float out8[8];
                            _mm256_store_ps(out8, val);
                            if (directStore) {
                                for (int32_t k = 0; k < 8; ++k) {
                                    raw[colBase + yIdx8[k]] = 0.0f + out8[k];
                                }
                            } else {
                                for (int32_t k = 0; k < 8; ++k) {
                                    raw[colBase + yIdx8[k]] = raw[colBase + yIdx8[k]] + out8[k];
                                }
                            }
                        }
                        a += 8;
                        continue;
                    }
                }
#elif defined(PILLOW_USE_NEON)
                if (activeCnt - a >= 4) {
                    const float32x4_t vfx = vdupq_n_f32(f20);
                    const float32x4_t vfz = vdupq_n_f32(f18);
                    const float32x4_t vamp = vdupq_n_f32(amplitude);
                    const float32x4_t vzero = vdupq_n_f32(0.0f);
                    int32_t validBatch = 1;
                    int32_t yIdx4[4];
                    float t0[4], t1[4], t2[4], t3[4], t4[4], t5[4], t6[4], t7[4], ysA[4];
                    for (int32_t k = 0; k < 4; ++k) {
                        int32_t idxY = colActiveY[colBase + a + k];
                        if ((uint32_t) idxY >= (uint32_t) sizeY) {
                            validBatch = 0;
                            break;
                        }
                        yIdx4[k] = idxY;
                        int32_t yfm = yFloorArr[idxY] & 255;
                        float y = yFudged[idxY];
                        float ym1 = y - 1.0f;
                        ysA[k] = ySmooth[idxY];
                        int32_t idx0 = (p[j1 + yfm] & 255) + kz;
                        int32_t idx2 = (p[j1 + yfm + 1] & 255) + kz;
                        int32_t idx1 = (p[k1 + yfm] & 255) + kz;
                        int32_t idx3 = (p[k1 + yfm + 1] & 255) + kz;
                        t0[k] = (pgx[idx0] * f19 + pgz[idx0] * f17) + pgy[idx0] * y;
                        t4[k] = (pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1) + pgy[idx0 + 1] * y;
                        t1[k] = (pgx[idx1] * f19m1 + pgz[idx1] * f17) + pgy[idx1] * y;
                        t5[k] = (pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1) + pgy[idx1 + 1] * y;
                        t2[k] = (pgx[idx2] * f19 + pgz[idx2] * f17) + pgy[idx2] * ym1;
                        t6[k] = (pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1) + pgy[idx2 + 1] * ym1;
                        t3[k] = (pgx[idx3] * f19m1 + pgz[idx3] * f17) + pgy[idx3] * ym1;
                        t7[k] = (pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1) + pgy[idx3 + 1] * ym1;
                    }
                    if (validBatch) {
                        float32x4_t ys = vld1q_f32(ysA);
                        float32x4_t a0 = vld1q_f32(t0), a1 = vld1q_f32(t1);
                        float32x4_t x0 = vaddq_f32(a0, vmulq_f32(vfx, vsubq_f32(a1, a0)));
                        float32x4_t a2 = vld1q_f32(t2), a3 = vld1q_f32(t3);
                        float32x4_t x1 = vaddq_f32(a2, vmulq_f32(vfx, vsubq_f32(a3, a2)));
                        float32x4_t y0 = vaddq_f32(x0, vmulq_f32(ys, vsubq_f32(x1, x0)));

                        float32x4_t a4 = vld1q_f32(t4), a5 = vld1q_f32(t5);
                        float32x4_t x2 = vaddq_f32(a4, vmulq_f32(vfx, vsubq_f32(a5, a4)));
                        float32x4_t a6 = vld1q_f32(t6), a7 = vld1q_f32(t7);
                        float32x4_t x3 = vaddq_f32(a6, vmulq_f32(vfx, vsubq_f32(a7, a6)));
                        float32x4_t y1 = vaddq_f32(x2, vmulq_f32(ys, vsubq_f32(x3, x2)));

                        float32x4_t val = vmulq_f32(vamp, vaddq_f32(y0, vmulq_f32(vfz, vsubq_f32(y1, y0))));
                        if (yIdx4[3] - yIdx4[0] == 3) {
                            float *dst = raw + colBase + yIdx4[0];
                            float32x4_t cur = directStore ? vzero : vld1q_f32(dst);
                            vst1q_f32(dst, vaddq_f32(cur, val));
                        } else {
                            float out4[4];
                            vst1q_f32(out4, val);
                            if (directStore) {
                                for (int32_t k = 0; k < 4; ++k) {
                                    raw[colBase + yIdx4[k]] = 0.0f + out4[k];
                                }
                            } else {
                                for (int32_t k = 0; k < 4; ++k) {
                                    raw[colBase + yIdx4[k]] = raw[colBase + yIdx4[k]] + out4[k];
                                }
                            }
                        }
                        a += 4;
                        continue;
                    }
                }
#endif

                if (j2m != prevJ2m) {
                    prevJ2m = j2m;
                    int32_t idx0 = (p[j1 + j2m] & 255) + kz;
                    int32_t idx2 = (p[j1 + j2m + 1] & 255) + kz;
                    int32_t idx1 = (p[k1 + j2m] & 255) + kz;
                    int32_t idx3 = (p[k1 + j2m + 1] & 255) + kz;
                    f1 = pgx[idx0] * f19 + pgz[idx0] * f17;
                    f9 = pgy[idx0];
                    f5 = pgx[idx0 + 1] * f19 + pgz[idx0 + 1] * f17m1;
                    f13 = pgy[idx0 + 1];
                    f2 = pgx[idx1] * f19m1 + pgz[idx1] * f17;
                    f10 = pgy[idx1];
                    f6 = pgx[idx1 + 1] * f19m1 + pgz[idx1 + 1] * f17m1;
                    f14 = pgy[idx1 + 1];
                    f3 = pgx[idx2] * f19 + pgz[idx2] * f17;
                    f11 = pgy[idx2];
                    f7 = pgx[idx2 + 1] * f19 + pgz[idx2 + 1] * f17m1;
                    f15 = pgy[idx2 + 1];
                    f4 = pgx[idx3] * f19m1 + pgz[idx3] * f17;
                    f12 = pgy[idx3];
                    f8 = pgx[idx3 + 1] * f19m1 + pgz[idx3 + 1] * f17m1;
                    f16 = pgy[idx3 + 1];
                }
                float y = yFudged[i2];
                float ym1 = y - 1.0f;
                float ys = ySmooth[i2];
                float a0 = f1 + f9 * y;
                float a1 = f2 + f10 * y;
                float a2 = f3 + f11 * ym1;
                float a3 = f4 + f12 * ym1;
                float a4 = f5 + f13 * y;
                float a5 = f6 + f14 * y;
                float a6 = f7 + f15 * ym1;
                float a7 = f8 + f16 * ym1;
                float x0 = a0 + f20 * (a1 - a0);
                float x1 = a2 + f20 * (a3 - a2);
                float x2 = a4 + f20 * (a5 - a4);
                float x3 = a6 + f20 * (a7 - a6);
                float y0 = x0 + ys * (x1 - x0);
                float y1 = x2 + ys * (x3 - x2);
                float val = amplitude * (y0 + f18 * (y1 - y0));
                raw[colBase + i2] = (directStore ? 0.0f : raw[colBase + i2]) + val;
                ++a;
            }
        }
    }
}

void PILLOW_FN(pillow_smeared_masked)(
        float *raw,
        const int32_t *p,
        const float *pgx,
        const float *pgy,
        const float *pgz,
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
        int32_t xOuter) {
    PILLOW_FN(pillow_smeared_masked_impl)(
            raw, p, pgx, pgy, pgz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth,
            colActiveCount, colActiveY, sizeX, sizeY, sizeZ, amplitude, xOuter, 0, 0, 0, NULL);
}

void PILLOW_FN(pillow_perlin_shifted_y0)(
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
        const float *g4) {
    int32_t n = 0;
#if defined(PILLOW_USE_AVX512)
    if (count >= 16) {
        const __m512 vy0s = _mm512_set1_ps(y0Smooth);
        const __m512 vamp = _mm512_set1_ps(amp);
        const __m512 v6 = _mm512_set1_ps(6.0f);
        const __m512 v15 = _mm512_set1_ps(15.0f);
        const __m512 v10 = _mm512_set1_ps(10.0f);
        for (; n <= count - 16; n += 16) {
            _Alignas(64) float rxA[16], rzA[16], a0A[16], a1A[16], a2A[16], a3A[16], a4A[16], a5A[16], a6A[16], a7A[16];
            for (int32_t k = 0; k < 16; ++k) {
                double d3 = PILLOW_FN(wrap_coord)(xs[n + k] * freq) + offsetX;
                double d5 = PILLOW_FN(wrap_coord)(zs[n + k] * freq) + offsetZ;
                int32_t ii = PILLOW_FN(java_floor_int)(d3);
                int32_t ik = PILLOW_FN(java_floor_int)(d5);
                float rx = (float) (d3 - (double) ii);
                float rz = (float) (d5 - (double) ik);
                float rx1 = rx - 1.0f;
                float rz1 = rz - 1.0f;
                rxA[k] = rx;
                rzA[k] = rz;
                int32_t xm = ii & 255;
                int32_t zm = ik & 255;
                int32_t o0 = ((p0[xm] & 255) + zm) << 2;
                int32_t o2 = ((p1[xm] & 255) + zm) << 2;
                int32_t o1 = ((p0[xm + 1] & 255) + zm) << 2;
                int32_t o3 = ((p1[xm + 1] & 255) + zm) << 2;
                a0A[k] = (g4[o0] * rx + g4[o0 + 1]) + g4[o0 + 3] * rz;
                a4A[k] = (g4[o0 + 4] * rx + g4[o0 + 5]) + g4[o0 + 7] * rz1;
                a1A[k] = (g4[o1] * rx1 + g4[o1 + 1]) + g4[o1 + 3] * rz;
                a5A[k] = (g4[o1 + 4] * rx1 + g4[o1 + 5]) + g4[o1 + 7] * rz1;
                a2A[k] = (g4[o2] * rx + g4[o2 + 2]) + g4[o2 + 3] * rz;
                a6A[k] = (g4[o2 + 4] * rx + g4[o2 + 6]) + g4[o2 + 7] * rz1;
                a3A[k] = (g4[o3] * rx1 + g4[o3 + 2]) + g4[o3 + 3] * rz;
                a7A[k] = (g4[o3 + 4] * rx1 + g4[o3 + 6]) + g4[o3 + 7] * rz1;
            }
            __m512 rx = _mm512_load_ps(rxA);
            __m512 rz = _mm512_load_ps(rzA);
            __m512 sx = _mm512_mul_ps(_mm512_mul_ps(_mm512_mul_ps(rx, rx), rx),
                    _mm512_add_ps(_mm512_mul_ps(rx, _mm512_sub_ps(_mm512_mul_ps(rx, v6), v15)), v10));
            __m512 sz = _mm512_mul_ps(_mm512_mul_ps(_mm512_mul_ps(rz, rz), rz),
                    _mm512_add_ps(_mm512_mul_ps(rz, _mm512_sub_ps(_mm512_mul_ps(rz, v6), v15)), v10));

            __m512 a0 = _mm512_load_ps(a0A), a1 = _mm512_load_ps(a1A);
            __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(sx, _mm512_sub_ps(a1, a0)));
            __m512 a2 = _mm512_load_ps(a2A), a3 = _mm512_load_ps(a3A);
            __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(sx, _mm512_sub_ps(a3, a2)));
            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(vy0s, _mm512_sub_ps(x1, x0)));

            __m512 a4 = _mm512_load_ps(a4A), a5 = _mm512_load_ps(a5A);
            __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(sx, _mm512_sub_ps(a5, a4)));
            __m512 a6 = _mm512_load_ps(a6A), a7 = _mm512_load_ps(a7A);
            __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(sx, _mm512_sub_ps(a7, a6)));
            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(vy0s, _mm512_sub_ps(x3, x2)));

            __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(sz, _mm512_sub_ps(y1, y0))));
            __m512 cur = _mm512_loadu_ps(out + n);
            _mm512_storeu_ps(out + n, _mm512_add_ps(cur, val));
        }
    }
#endif
#if defined(PILLOW_USE_AVX2)
    if (count - n >= 8) {
        const __m256 vy0s = _mm256_set1_ps(y0Smooth);
        const __m256 vamp = _mm256_set1_ps(amp);
        const __m256 v6 = _mm256_set1_ps(6.0f);
        const __m256 v15 = _mm256_set1_ps(15.0f);
        const __m256 v10 = _mm256_set1_ps(10.0f);
        for (; n <= count - 8; n += 8) {
            float rxA[8], rzA[8], a0A[8], a1A[8], a2A[8], a3A[8], a4A[8], a5A[8], a6A[8], a7A[8];
            for (int32_t k = 0; k < 8; ++k) {
                double d3 = PILLOW_FN(wrap_coord)(xs[n + k] * freq) + offsetX;
                double d5 = PILLOW_FN(wrap_coord)(zs[n + k] * freq) + offsetZ;
                int32_t ii = PILLOW_FN(java_floor_int)(d3);
                int32_t ik = PILLOW_FN(java_floor_int)(d5);
                float rx = (float) (d3 - (double) ii);
                float rz = (float) (d5 - (double) ik);
                float rx1 = rx - 1.0f;
                float rz1 = rz - 1.0f;
                rxA[k] = rx;
                rzA[k] = rz;
                int32_t xm = ii & 255;
                int32_t zm = ik & 255;
                int32_t o0 = ((p0[xm] & 255) + zm) << 2;
                int32_t o2 = ((p1[xm] & 255) + zm) << 2;
                int32_t o1 = ((p0[xm + 1] & 255) + zm) << 2;
                int32_t o3 = ((p1[xm + 1] & 255) + zm) << 2;
                a0A[k] = (g4[o0] * rx + g4[o0 + 1]) + g4[o0 + 3] * rz;
                a4A[k] = (g4[o0 + 4] * rx + g4[o0 + 5]) + g4[o0 + 7] * rz1;
                a1A[k] = (g4[o1] * rx1 + g4[o1 + 1]) + g4[o1 + 3] * rz;
                a5A[k] = (g4[o1 + 4] * rx1 + g4[o1 + 5]) + g4[o1 + 7] * rz1;
                a2A[k] = (g4[o2] * rx + g4[o2 + 2]) + g4[o2 + 3] * rz;
                a6A[k] = (g4[o2 + 4] * rx + g4[o2 + 6]) + g4[o2 + 7] * rz1;
                a3A[k] = (g4[o3] * rx1 + g4[o3 + 2]) + g4[o3 + 3] * rz;
                a7A[k] = (g4[o3 + 4] * rx1 + g4[o3 + 6]) + g4[o3 + 7] * rz1;
            }
            __m256 rx = _mm256_loadu_ps(rxA);
            __m256 rz = _mm256_loadu_ps(rzA);
            __m256 sx = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(rx, rx), rx),
                    _mm256_add_ps(_mm256_mul_ps(rx, _mm256_sub_ps(_mm256_mul_ps(rx, v6), v15)), v10));
            __m256 sz = _mm256_mul_ps(_mm256_mul_ps(_mm256_mul_ps(rz, rz), rz),
                    _mm256_add_ps(_mm256_mul_ps(rz, _mm256_sub_ps(_mm256_mul_ps(rz, v6), v15)), v10));

            __m256 a0 = _mm256_loadu_ps(a0A), a1 = _mm256_loadu_ps(a1A);
            __m256 x0 = _mm256_add_ps(a0, _mm256_mul_ps(sx, _mm256_sub_ps(a1, a0)));
            __m256 a2 = _mm256_loadu_ps(a2A), a3 = _mm256_loadu_ps(a3A);
            __m256 x1 = _mm256_add_ps(a2, _mm256_mul_ps(sx, _mm256_sub_ps(a3, a2)));
            __m256 y0 = _mm256_add_ps(x0, _mm256_mul_ps(vy0s, _mm256_sub_ps(x1, x0)));

            __m256 a4 = _mm256_loadu_ps(a4A), a5 = _mm256_loadu_ps(a5A);
            __m256 x2 = _mm256_add_ps(a4, _mm256_mul_ps(sx, _mm256_sub_ps(a5, a4)));
            __m256 a6 = _mm256_loadu_ps(a6A), a7 = _mm256_loadu_ps(a7A);
            __m256 x3 = _mm256_add_ps(a6, _mm256_mul_ps(sx, _mm256_sub_ps(a7, a6)));
            __m256 y1 = _mm256_add_ps(x2, _mm256_mul_ps(vy0s, _mm256_sub_ps(x3, x2)));

            __m256 val = _mm256_mul_ps(vamp, _mm256_add_ps(y0, _mm256_mul_ps(sz, _mm256_sub_ps(y1, y0))));
            __m256 cur = _mm256_loadu_ps(out + n);
            _mm256_storeu_ps(out + n, _mm256_add_ps(cur, val));
        }
    }
#elif defined(PILLOW_USE_NEON)
    if (count >= 4) {
        const float32x4_t vy0s = vdupq_n_f32(y0Smooth);
        const float32x4_t vamp = vdupq_n_f32(amp);
        const float32x4_t v6 = vdupq_n_f32(6.0f);
        const float32x4_t v15 = vdupq_n_f32(15.0f);
        const float32x4_t v10 = vdupq_n_f32(10.0f);
        for (; n <= count - 4; n += 4) {
            float rxA[4], rzA[4], a0A[4], a1A[4], a2A[4], a3A[4], a4A[4], a5A[4], a6A[4], a7A[4];
            for (int32_t k = 0; k < 4; ++k) {
                double d3 = PILLOW_FN(wrap_coord)(xs[n + k] * freq) + offsetX;
                double d5 = PILLOW_FN(wrap_coord)(zs[n + k] * freq) + offsetZ;
                int32_t ii = PILLOW_FN(java_floor_int)(d3);
                int32_t ik = PILLOW_FN(java_floor_int)(d5);
                float rx = (float) (d3 - (double) ii);
                float rz = (float) (d5 - (double) ik);
                float rx1 = rx - 1.0f;
                float rz1 = rz - 1.0f;
                rxA[k] = rx;
                rzA[k] = rz;
                int32_t xm = ii & 255;
                int32_t zm = ik & 255;
                int32_t o0 = ((p0[xm] & 255) + zm) << 2;
                int32_t o2 = ((p1[xm] & 255) + zm) << 2;
                int32_t o1 = ((p0[xm + 1] & 255) + zm) << 2;
                int32_t o3 = ((p1[xm + 1] & 255) + zm) << 2;
                a0A[k] = (g4[o0] * rx + g4[o0 + 1]) + g4[o0 + 3] * rz;
                a4A[k] = (g4[o0 + 4] * rx + g4[o0 + 5]) + g4[o0 + 7] * rz1;
                a1A[k] = (g4[o1] * rx1 + g4[o1 + 1]) + g4[o1 + 3] * rz;
                a5A[k] = (g4[o1 + 4] * rx1 + g4[o1 + 5]) + g4[o1 + 7] * rz1;
                a2A[k] = (g4[o2] * rx + g4[o2 + 2]) + g4[o2 + 3] * rz;
                a6A[k] = (g4[o2 + 4] * rx + g4[o2 + 6]) + g4[o2 + 7] * rz1;
                a3A[k] = (g4[o3] * rx1 + g4[o3 + 2]) + g4[o3 + 3] * rz;
                a7A[k] = (g4[o3 + 4] * rx1 + g4[o3 + 6]) + g4[o3 + 7] * rz1;
            }
            float32x4_t rx = vld1q_f32(rxA);
            float32x4_t rz = vld1q_f32(rzA);
            float32x4_t sx = vmulq_f32(vmulq_f32(vmulq_f32(rx, rx), rx),
                    vaddq_f32(vmulq_f32(rx, vsubq_f32(vmulq_f32(rx, v6), v15)), v10));
            float32x4_t sz = vmulq_f32(vmulq_f32(vmulq_f32(rz, rz), rz),
                    vaddq_f32(vmulq_f32(rz, vsubq_f32(vmulq_f32(rz, v6), v15)), v10));

            float32x4_t a0 = vld1q_f32(a0A), a1 = vld1q_f32(a1A);
            float32x4_t x0 = vaddq_f32(a0, vmulq_f32(sx, vsubq_f32(a1, a0)));
            float32x4_t a2 = vld1q_f32(a2A), a3 = vld1q_f32(a3A);
            float32x4_t x1 = vaddq_f32(a2, vmulq_f32(sx, vsubq_f32(a3, a2)));
            float32x4_t y0 = vaddq_f32(x0, vmulq_f32(vy0s, vsubq_f32(x1, x0)));

            float32x4_t a4 = vld1q_f32(a4A), a5 = vld1q_f32(a5A);
            float32x4_t x2 = vaddq_f32(a4, vmulq_f32(sx, vsubq_f32(a5, a4)));
            float32x4_t a6 = vld1q_f32(a6A), a7 = vld1q_f32(a7A);
            float32x4_t x3 = vaddq_f32(a6, vmulq_f32(sx, vsubq_f32(a7, a6)));
            float32x4_t y1 = vaddq_f32(x2, vmulq_f32(vy0s, vsubq_f32(x3, x2)));

            float32x4_t val = vmulq_f32(vamp, vaddq_f32(y0, vmulq_f32(sz, vsubq_f32(y1, y0))));
            float32x4_t cur = vld1q_f32(out + n);
            vst1q_f32(out + n, vaddq_f32(cur, val));
        }
    }
#endif
    for (; n < count; ++n) {
        double d3 = PILLOW_FN(wrap_coord)(xs[n] * freq) + offsetX;
        double d5 = PILLOW_FN(wrap_coord)(zs[n] * freq) + offsetZ;
        int32_t ii = PILLOW_FN(java_floor_int)(d3);
        int32_t ik = PILLOW_FN(java_floor_int)(d5);
        float rx = (float) (d3 - (double) ii);
        float rz = (float) (d5 - (double) ik);
        float rx1 = rx - 1.0f;
        float rz1 = rz - 1.0f;
        int32_t xm = ii & 255;
        int32_t zm = ik & 255;
        int32_t o0 = ((p0[xm] & 255) + zm) << 2;
        int32_t o2 = ((p1[xm] & 255) + zm) << 2;
        int32_t o1 = ((p0[xm + 1] & 255) + zm) << 2;
        int32_t o3 = ((p1[xm + 1] & 255) + zm) << 2;

        float a0 = (g4[o0] * rx + g4[o0 + 1]) + g4[o0 + 3] * rz;
        float a4 = (g4[o0 + 4] * rx + g4[o0 + 5]) + g4[o0 + 7] * rz1;
        float a1 = (g4[o1] * rx1 + g4[o1 + 1]) + g4[o1 + 3] * rz;
        float a5 = (g4[o1 + 4] * rx1 + g4[o1 + 5]) + g4[o1 + 7] * rz1;
        float a2 = (g4[o2] * rx + g4[o2 + 2]) + g4[o2 + 3] * rz;
        float a6 = (g4[o2 + 4] * rx + g4[o2 + 6]) + g4[o2 + 7] * rz1;
        float a3 = (g4[o3] * rx1 + g4[o3 + 2]) + g4[o3 + 3] * rz;
        float a7 = (g4[o3 + 4] * rx1 + g4[o3 + 6]) + g4[o3 + 7] * rz1;

        float sx = PILLOW_FN(smoothstep_f)(rx);
        float sz = PILLOW_FN(smoothstep_f)(rz);
        float x0 = a0 + sx * (a1 - a0);
        float x1 = a2 + sx * (a3 - a2);
        float x2 = a4 + sx * (a5 - a4);
        float x3 = a6 + sx * (a7 - a6);
        float y0 = x0 + y0Smooth * (x1 - x0);
        float y1 = x2 + y0Smooth * (x3 - x2);
        out[n] = out[n] + amp * (y0 + sz * (y1 - y0));
    }
}

void PILLOW_FN(pillow_range_choice_blend_const)(
        const float *in, float *out, int32_t count, float minInc, float maxExc, float inConst) {
    int32_t i = 0;
#if defined(PILLOW_USE_AVX512)
    if (count >= 16) {
        const __m512 vMin = _mm512_set1_ps(minInc);
        const __m512 vMax = _mm512_set1_ps(maxExc);
        const __m512 vConst = _mm512_set1_ps(inConst);
        for (; i <= count - 16; i += 16) {
            __m512 v = _mm512_loadu_ps(in + i);
            __mmask16 mask = _mm512_cmp_ps_mask(v, vMin, _CMP_GE_OQ)
                    & _mm512_cmp_ps_mask(v, vMax, _CMP_LT_OQ);
            __m512 cur = _mm512_loadu_ps(out + i);
            _mm512_storeu_ps(out + i, _mm512_mask_mov_ps(cur, mask, vConst));
        }
    }
#endif
#if defined(PILLOW_USE_AVX2)
    if (count >= 8) {
        const __m256 vMin = _mm256_set1_ps(minInc);
        const __m256 vMax = _mm256_set1_ps(maxExc);
        const __m256 vConst = _mm256_set1_ps(inConst);
        for (; i <= count - 8; i += 8) {
            __m256 v = _mm256_loadu_ps(in + i);
            __m256 mask = _mm256_and_ps(
                    _mm256_cmp_ps(v, vMin, _CMP_GE_OQ),
                    _mm256_cmp_ps(v, vMax, _CMP_LT_OQ));
            __m256 cur = _mm256_loadu_ps(out + i);
            _mm256_storeu_ps(out + i, _mm256_blendv_ps(cur, vConst, mask));
        }
    }
#elif defined(PILLOW_USE_SSE2)
    if (count >= 4) {
        const __m128 vMin = _mm_set1_ps(minInc);
        const __m128 vMax = _mm_set1_ps(maxExc);
        const __m128 vConst = _mm_set1_ps(inConst);
        for (; i <= count - 4; i += 4) {
            __m128 v = _mm_loadu_ps(in + i);
            __m128 mask = _mm_and_ps(_mm_cmpge_ps(v, vMin), _mm_cmplt_ps(v, vMax));
            __m128 cur = _mm_loadu_ps(out + i);
            __m128 res = _mm_or_ps(_mm_and_ps(mask, vConst), _mm_andnot_ps(mask, cur));
            _mm_storeu_ps(out + i, res);
        }
    }
#elif defined(PILLOW_USE_NEON)
    if (count >= 4) {
        const float32x4_t vMin = vdupq_n_f32(minInc);
        const float32x4_t vMax = vdupq_n_f32(maxExc);
        const float32x4_t vConst = vdupq_n_f32(inConst);
        for (; i <= count - 4; i += 4) {
            float32x4_t v = vld1q_f32(in + i);
            uint32x4_t mask = vandq_u32(vcgeq_f32(v, vMin), vcltq_f32(v, vMax));
            float32x4_t cur = vld1q_f32(out + i);
            vst1q_f32(out + i, vbslq_f32(mask, vConst, cur));
        }
    }
#endif
    for (; i < count; ++i) {
        float f = in[i];
        if (f >= minInc && f < maxExc) {
            out[i] = inConst;
        }
    }
}

static inline void PILLOW_FN(trilinear_interp_4x8x4_core)(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ,
        int32_t allowClipY) {
    if (!cells || !out || outSizeX <= 0 || outSizeY <= 0 || outSizeZ <= 0
            || cellSizeXCount <= 0 || cellSizeYCount <= 0 || cellSizeZCount <= 0
            || k1 <= 0 || l1 <= 0 || i2 <= 0
            || k1 > cellSizeXCount || l1 > cellSizeYCount || i2 > cellSizeZCount
            || offX < 0 || offZ < 0) {
        return;
    }
    int64_t outXY = (int64_t) outSizeX * (int64_t) outSizeY;
    if (outXY > (int64_t) INT32_MAX || outXY > (int64_t) INT32_MAX / (int64_t) outSizeZ
            || outSizeY > INT32_MAX - 8) {
        return;
    }
    int64_t cellXY = (int64_t) cellSizeXCount * (int64_t) cellSizeYCount;
    if (cellXY > (int64_t) INT32_MAX || cellXY > (int64_t) INT32_MAX / (int64_t) cellSizeZCount) {
        return;
    }
    if ((int64_t) offX + (int64_t) k1 * 4 > (int64_t) outSizeX
            || (int64_t) offZ + (int64_t) i2 * 4 > (int64_t) outSizeZ) {
        return;
    }
    if (allowClipY) {
        if (offY < -7 || offY > outSizeY || (int64_t) offY + (int64_t) l1 * 8 > (int64_t) outSizeY + 7) {
            return;
        }
    } else {
        if (offY < 0 || (int64_t) offY + (int64_t) l1 * 8 > (int64_t) outSizeY) {
            return;
        }
    }
    const float xzInv = 0.25f;
    const float yInv = 0.125f;
#if defined(PILLOW_USE_AVX2)
    const __m256 vK = _mm256_setr_ps(0.0f, 0.25f, 0.5f, 0.75f, 0.0f, 0.25f, 0.5f, 0.75f);
    const __m256 vYInv = _mm256_set1_ps(yInv);
#elif defined(PILLOW_USE_SSE2)
    const __m128 vK = _mm_setr_ps(0.0f, 0.25f, 0.5f, 0.75f);
    const __m128 vYInv = _mm_set1_ps(yInv);
#elif defined(PILLOW_USE_NEON)
    static const float kVals[4] = {0.0f, 0.25f, 0.5f, 0.75f};
    const float32x4_t vK = vld1q_f32(kVals);
    const float32x4_t vYInv = vdupq_n_f32(yInv);
#endif
    for (int32_t j2 = 0; j2 < i2; ++j2) {
        int32_t k2 = (j2 + 1 < cellSizeZCount) ? (j2 + 1) : (cellSizeZCount - 1);
        int32_t zBase0 = j2 * cellSizeXCount;
        int32_t zBase1 = k2 * cellSizeXCount;
        int32_t baseJ1 = offZ + (j2 << 2);

        for (int32_t l2 = 0; l2 < k1; ++l2) {
            int32_t i3x = (l2 + 1 < cellSizeXCount) ? (l2 + 1) : (cellSizeXCount - 1);
            int32_t c00 = (l2 + zBase0) * cellSizeYCount;
            int32_t c10 = (i3x + zBase0) * cellSizeYCount;
            int32_t c01 = (l2 + zBase1) * cellSizeYCount;
            int32_t c11 = (i3x + zBase1) * cellSizeYCount;

            float v000 = cells[c00];
            float v100 = cells[c10];
            float v001 = cells[c01];
            float v101 = cells[c11];
            int32_t baseL = offX + (l2 << 2);

            for (int32_t j3 = 0; j3 < l1; ++j3) {
                int32_t k3 = (j3 + 1 < cellSizeYCount) ? (j3 + 1) : (cellSizeYCount - 1);
                float v010 = cells[c00 + k3];
                float v110 = cells[c10 + k3];
                float v011 = cells[c01 + k3];
                float v111 = cells[c11 + k3];
                int32_t baseI1 = offY + (j3 << 3);

                if (allowClipY && (baseI1 < 0 || baseI1 > outSizeY - 8)) {
                    int32_t yLo = baseI1 < 0 ? -baseI1 : 0;
                    int32_t yHi = outSizeY - baseI1;
                    if (yHi > 8) yHi = 8;
                    if (yLo < yHi) {
                        for (int32_t i3 = 0; i3 < 4; ++i3) {
                            float f8  = (float) i3 * xzInv;
                            float f9  = v000 + f8 * (v001 - v000);
                            float f10 = v010 + f8 * (v011 - v010);
                            float f11 = v100 + f8 * (v101 - v100);
                            float f12 = v110 + f8 * (v111 - v110);
                            int32_t zOff = (baseJ1 + i3) * outSizeX;
                            for (int32_t k3x = 0; k3x < 4; ++k3x) {
                                float f13 = (float) k3x * xzInv;
                                float f14 = f9 + f13 * (f11 - f9);
                                float f15 = f10 + f13 * (f12 - f10);
                                float f16 = (f15 - f14) * yInv;
                                /* Exact 0.0-ULP parity with Vanilla InterpolatedFunction: f14 + f16 * (float) yLo */
                                float f17 = f14 + f16 * (float) yLo;
                                int32_t colIdx = (baseL + k3x + zOff) * outSizeY;
                                for (int32_t iy = yLo; iy < yHi; ++iy) {
                                    out[colIdx + baseI1 + iy] = f17;
                                    f17 += f16;
                                }
                            }
                        }
                    }
                    v000 = v010;
                    v100 = v110;
                    v001 = v011;
                    v101 = v111;
                    continue;
                }

#if defined(PILLOW_USE_AVX2)
                for (int32_t pair = 0; pair < 4; pair += 2) {
                    float f8a = (float) pair * xzInv;
                    float f8b = (float) (pair + 1) * xzInv;
                    float f9a  = v000 + f8a * (v001 - v000);
                    float f10a = v010 + f8a * (v011 - v010);
                    float f11a = v100 + f8a * (v101 - v100);
                    float f12a = v110 + f8a * (v111 - v110);
                    float f9b  = v000 + f8b * (v001 - v000);
                    float f10b = v010 + f8b * (v011 - v010);
                    float f11b = v100 + f8b * (v101 - v100);
                    float f12b = v110 + f8b * (v111 - v110);

                    __m256 vf9  = _mm256_setr_ps(f9a, f9a, f9a, f9a, f9b, f9b, f9b, f9b);
                    __m256 vf10 = _mm256_setr_ps(f10a, f10a, f10a, f10a, f10b, f10b, f10b, f10b);
                    __m256 vd0  = _mm256_setr_ps(f11a - f9a, f11a - f9a, f11a - f9a, f11a - f9a,
                                                 f11b - f9b, f11b - f9b, f11b - f9b, f11b - f9b);
                    __m256 vd1  = _mm256_setr_ps(f12a - f10a, f12a - f10a, f12a - f10a, f12a - f10a,
                                                 f12b - f10b, f12b - f10b, f12b - f10b, f12b - f10b);

                    __m256 y0 = _mm256_add_ps(_mm256_mul_ps(vK, vd0), vf9);
                    __m256 b0 = _mm256_add_ps(_mm256_mul_ps(vK, vd1), vf10);
                    __m256 s  = _mm256_mul_ps(_mm256_sub_ps(b0, y0), vYInv);
                    __m256 y1 = _mm256_add_ps(y0, s);
                    __m256 y2 = _mm256_add_ps(y1, s);
                    __m256 y3 = _mm256_add_ps(y2, s);
                    __m256 y4 = _mm256_add_ps(y3, s);
                    __m256 y5 = _mm256_add_ps(y4, s);
                    __m256 y6 = _mm256_add_ps(y5, s);
                    __m256 y7 = _mm256_add_ps(y6, s);

                    /* In-lane 4x4 transpose for y=0..3 */
                    __m256 t0 = _mm256_unpacklo_ps(y0, y1);
                    __m256 t1 = _mm256_unpackhi_ps(y0, y1);
                    __m256 t2 = _mm256_unpacklo_ps(y2, y3);
                    __m256 t3 = _mm256_unpackhi_ps(y2, y3);
                    __m256 c0l = _mm256_shuffle_ps(t0, t2, _MM_SHUFFLE(1, 0, 1, 0));
                    __m256 c1l = _mm256_shuffle_ps(t0, t2, _MM_SHUFFLE(3, 2, 3, 2));
                    __m256 c2l = _mm256_shuffle_ps(t1, t3, _MM_SHUFFLE(1, 0, 1, 0));
                    __m256 c3l = _mm256_shuffle_ps(t1, t3, _MM_SHUFFLE(3, 2, 3, 2));

                    /* In-lane 4x4 transpose for y=4..7 */
                    __m256 u0 = _mm256_unpacklo_ps(y4, y5);
                    __m256 u1 = _mm256_unpackhi_ps(y4, y5);
                    __m256 u2 = _mm256_unpacklo_ps(y6, y7);
                    __m256 u3 = _mm256_unpackhi_ps(y6, y7);
                    __m256 c0h = _mm256_shuffle_ps(u0, u2, _MM_SHUFFLE(1, 0, 1, 0));
                    __m256 c1h = _mm256_shuffle_ps(u0, u2, _MM_SHUFFLE(3, 2, 3, 2));
                    __m256 c2h = _mm256_shuffle_ps(u1, u3, _MM_SHUFFLE(1, 0, 1, 0));
                    __m256 c3h = _mm256_shuffle_ps(u1, u3, _MM_SHUFFLE(3, 2, 3, 2));

                    int32_t idxA = baseI1 + (baseL + (baseJ1 + pair) * outSizeX) * outSizeY;
                    int32_t idxB = baseI1 + (baseL + (baseJ1 + pair + 1) * outSizeX) * outSizeY;

                    _mm_storeu_ps(out + idxA,                 _mm256_castps256_ps128(c0l));
                    _mm_storeu_ps(out + idxA + 4,             _mm256_castps256_ps128(c0h));
                    _mm_storeu_ps(out + idxA + outSizeY,      _mm256_castps256_ps128(c1l));
                    _mm_storeu_ps(out + idxA + outSizeY + 4,  _mm256_castps256_ps128(c1h));
                    _mm_storeu_ps(out + idxA + 2 * outSizeY,     _mm256_castps256_ps128(c2l));
                    _mm_storeu_ps(out + idxA + 2 * outSizeY + 4, _mm256_castps256_ps128(c2h));
                    _mm_storeu_ps(out + idxA + 3 * outSizeY,     _mm256_castps256_ps128(c3l));
                    _mm_storeu_ps(out + idxA + 3 * outSizeY + 4, _mm256_castps256_ps128(c3h));

                    _mm_storeu_ps(out + idxB,                 _mm256_extractf128_ps(c0l, 1));
                    _mm_storeu_ps(out + idxB + 4,             _mm256_extractf128_ps(c0h, 1));
                    _mm_storeu_ps(out + idxB + outSizeY,      _mm256_extractf128_ps(c1l, 1));
                    _mm_storeu_ps(out + idxB + outSizeY + 4,  _mm256_extractf128_ps(c1h, 1));
                    _mm_storeu_ps(out + idxB + 2 * outSizeY,     _mm256_extractf128_ps(c2l, 1));
                    _mm_storeu_ps(out + idxB + 2 * outSizeY + 4, _mm256_extractf128_ps(c2h, 1));
                    _mm_storeu_ps(out + idxB + 3 * outSizeY,     _mm256_extractf128_ps(c3l, 1));
                    _mm_storeu_ps(out + idxB + 3 * outSizeY + 4, _mm256_extractf128_ps(c3h, 1));
                }
#elif defined(PILLOW_USE_SSE2)
                for (int32_t i3 = 0; i3 < 4; ++i3) {
                    float f8  = (float) i3 * xzInv;
                    float f9  = v000 + f8 * (v001 - v000);
                    float f10 = v010 + f8 * (v011 - v010);
                    float f11 = v100 + f8 * (v101 - v100);
                    float f12 = v110 + f8 * (v111 - v110);
                    __m128 vf9  = _mm_set1_ps(f9);
                    __m128 vf10 = _mm_set1_ps(f10);
                    __m128 vd0  = _mm_set1_ps(f11 - f9);
                    __m128 vd1  = _mm_set1_ps(f12 - f10);

                    __m128 y0 = _mm_add_ps(_mm_mul_ps(vK, vd0), vf9);
                    __m128 b0 = _mm_add_ps(_mm_mul_ps(vK, vd1), vf10);
                    __m128 s  = _mm_mul_ps(_mm_sub_ps(b0, y0), vYInv);
                    __m128 y1 = _mm_add_ps(y0, s);
                    __m128 y2 = _mm_add_ps(y1, s);
                    __m128 y3 = _mm_add_ps(y2, s);
                    __m128 y4 = _mm_add_ps(y3, s);
                    __m128 y5 = _mm_add_ps(y4, s);
                    __m128 y6 = _mm_add_ps(y5, s);
                    __m128 y7 = _mm_add_ps(y6, s);

                    __m128 t0 = _mm_unpacklo_ps(y0, y1);
                    __m128 t1 = _mm_unpackhi_ps(y0, y1);
                    __m128 t2 = _mm_unpacklo_ps(y2, y3);
                    __m128 t3 = _mm_unpackhi_ps(y2, y3);
                    __m128 u0 = _mm_unpacklo_ps(y4, y5);
                    __m128 u1 = _mm_unpackhi_ps(y4, y5);
                    __m128 u2 = _mm_unpacklo_ps(y6, y7);
                    __m128 u3 = _mm_unpackhi_ps(y6, y7);

                    int32_t idx0 = baseI1 + (baseL + (baseJ1 + i3) * outSizeX) * outSizeY;
                    _mm_storeu_ps(out + idx0,                 _mm_movelh_ps(t0, t2));
                    _mm_storeu_ps(out + idx0 + 4,             _mm_movelh_ps(u0, u2));
                    _mm_storeu_ps(out + idx0 + outSizeY,      _mm_movehl_ps(t2, t0));
                    _mm_storeu_ps(out + idx0 + outSizeY + 4,  _mm_movehl_ps(u2, u0));
                    _mm_storeu_ps(out + idx0 + 2 * outSizeY,     _mm_movelh_ps(t1, t3));
                    _mm_storeu_ps(out + idx0 + 2 * outSizeY + 4, _mm_movelh_ps(u1, u3));
                    _mm_storeu_ps(out + idx0 + 3 * outSizeY,     _mm_movehl_ps(t3, t1));
                    _mm_storeu_ps(out + idx0 + 3 * outSizeY + 4, _mm_movehl_ps(u3, u1));
                }
#elif defined(PILLOW_USE_NEON)
                for (int32_t i3 = 0; i3 < 4; ++i3) {
                    float f8  = (float) i3 * xzInv;
                    float f9  = v000 + f8 * (v001 - v000);
                    float f10 = v010 + f8 * (v011 - v010);
                    float f11 = v100 + f8 * (v101 - v100);
                    float f12 = v110 + f8 * (v111 - v110);
                    float32x4_t vf9  = vdupq_n_f32(f9);
                    float32x4_t vf10 = vdupq_n_f32(f10);
                    float32x4_t vd0  = vdupq_n_f32(f11 - f9);
                    float32x4_t vd1  = vdupq_n_f32(f12 - f10);

                    float32x4_t y0 = vaddq_f32(vmulq_f32(vK, vd0), vf9);
                    float32x4_t b0 = vaddq_f32(vmulq_f32(vK, vd1), vf10);
                    float32x4_t s  = vmulq_f32(vsubq_f32(b0, y0), vYInv);
                    float32x4_t y1 = vaddq_f32(y0, s);
                    float32x4_t y2 = vaddq_f32(y1, s);
                    float32x4_t y3 = vaddq_f32(y2, s);
                    float32x4_t y4 = vaddq_f32(y3, s);
                    float32x4_t y5 = vaddq_f32(y4, s);
                    float32x4_t y6 = vaddq_f32(y5, s);
                    float32x4_t y7 = vaddq_f32(y6, s);

                    float32x4_t t0 = vzip1q_f32(y0, y1);
                    float32x4_t t1 = vzip2q_f32(y0, y1);
                    float32x4_t t2 = vzip1q_f32(y2, y3);
                    float32x4_t t3 = vzip2q_f32(y2, y3);
                    float32x4_t u0 = vzip1q_f32(y4, y5);
                    float32x4_t u1 = vzip2q_f32(y4, y5);
                    float32x4_t u2 = vzip1q_f32(y6, y7);
                    float32x4_t u3 = vzip2q_f32(y6, y7);

                    int32_t idx0 = baseI1 + (baseL + (baseJ1 + i3) * outSizeX) * outSizeY;
                    vst1q_f32(out + idx0,                 vreinterpretq_f32_f64(vzip1q_f64(vreinterpretq_f64_f32(t0), vreinterpretq_f64_f32(t2))));
                    vst1q_f32(out + idx0 + 4,             vreinterpretq_f32_f64(vzip1q_f64(vreinterpretq_f64_f32(u0), vreinterpretq_f64_f32(u2))));
                    vst1q_f32(out + idx0 + outSizeY,      vreinterpretq_f32_f64(vzip2q_f64(vreinterpretq_f64_f32(t0), vreinterpretq_f64_f32(t2))));
                    vst1q_f32(out + idx0 + outSizeY + 4,  vreinterpretq_f32_f64(vzip2q_f64(vreinterpretq_f64_f32(u0), vreinterpretq_f64_f32(u2))));
                    vst1q_f32(out + idx0 + 2 * outSizeY,     vreinterpretq_f32_f64(vzip1q_f64(vreinterpretq_f64_f32(t1), vreinterpretq_f64_f32(t3))));
                    vst1q_f32(out + idx0 + 2 * outSizeY + 4, vreinterpretq_f32_f64(vzip1q_f64(vreinterpretq_f64_f32(u1), vreinterpretq_f64_f32(u3))));
                    vst1q_f32(out + idx0 + 3 * outSizeY,     vreinterpretq_f32_f64(vzip2q_f64(vreinterpretq_f64_f32(t1), vreinterpretq_f64_f32(t3))));
                    vst1q_f32(out + idx0 + 3 * outSizeY + 4, vreinterpretq_f32_f64(vzip2q_f64(vreinterpretq_f64_f32(u1), vreinterpretq_f64_f32(u3))));
                }
#endif
                v000 = v010;
                v100 = v110;
                v001 = v011;
                v101 = v111;
            }
        }
    }
}

void PILLOW_FN(pillow_trilinear_interp_4x8x4)(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    PILLOW_FN(trilinear_interp_4x8x4_core)(cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ, 0);
}

void PILLOW_FN(pillow_trilinear_interp_4x8x4_clipped_y)(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    PILLOW_FN(trilinear_interp_4x8x4_core)(cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ, 1);
}

void PILLOW_FN(pillow_bitstorage_unpack_4)(const int64_t *raw, int32_t *out, int32_t wordCount) {
    int32_t w = 0;
#if defined(PILLOW_USE_AVX2)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    for (; w <= wordCount - 2; w += 2) {
        __m128i b = _mm_loadu_si128((const __m128i *) (raw + w));
        __m128i lo = _mm_and_si128(b, mask0f);
        __m128i hi = _mm_and_si128(_mm_srli_epi16(b, 4), mask0f);
        __m128i n0 = _mm_unpacklo_epi8(lo, hi);
        __m128i n1 = _mm_unpackhi_epi8(lo, hi);
        int32_t *dst = out + (w << 4);
        _mm256_storeu_si256((__m256i *) dst,        _mm256_cvtepu8_epi32(n0));
        _mm256_storeu_si256((__m256i *) (dst + 8),  _mm256_cvtepu8_epi32(_mm_srli_si128(n0, 8)));
        _mm256_storeu_si256((__m256i *) (dst + 16), _mm256_cvtepu8_epi32(n1));
        _mm256_storeu_si256((__m256i *) (dst + 24), _mm256_cvtepu8_epi32(_mm_srli_si128(n1, 8)));
    }
#elif defined(PILLOW_USE_SSE2)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    const __m128i zero = _mm_setzero_si128();
    for (; w < wordCount; ++w) {
        __m128i b = _mm_loadl_epi64((const __m128i *) (raw + w));
        __m128i lo = _mm_and_si128(b, mask0f);
        __m128i hi = _mm_and_si128(_mm_srli_epi16(b, 4), mask0f);
        __m128i n = _mm_unpacklo_epi8(lo, hi);
        __m128i w0 = _mm_unpacklo_epi8(n, zero);
        __m128i w1 = _mm_unpackhi_epi8(n, zero);
        int32_t *dst = out + (w << 4);
        _mm_storeu_si128((__m128i *) dst,        _mm_unpacklo_epi16(w0, zero));
        _mm_storeu_si128((__m128i *) (dst + 4),  _mm_unpackhi_epi16(w0, zero));
        _mm_storeu_si128((__m128i *) (dst + 8),  _mm_unpacklo_epi16(w1, zero));
        _mm_storeu_si128((__m128i *) (dst + 12), _mm_unpackhi_epi16(w1, zero));
    }
#elif defined(PILLOW_USE_NEON)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
    for (; w <= wordCount - 2; w += 2) {
        uint8x16_t b = vld1q_u8((const uint8_t *) (raw + w));
        uint8x16_t lo = vandq_u8(b, mask0f);
        uint8x16_t hi = vshrq_n_u8(b, 4);
        uint8x16_t n0 = vzip1q_u8(lo, hi);
        uint8x16_t n1 = vzip2q_u8(lo, hi);
        uint16x8_t w0 = vmovl_u8(vget_low_u8(n0));
        uint16x8_t w1 = vmovl_u8(vget_high_u8(n0));
        uint16x8_t w2 = vmovl_u8(vget_low_u8(n1));
        uint16x8_t w3 = vmovl_u8(vget_high_u8(n1));
        int32_t *dst = out + (w << 4);
        vst1q_s32(dst,      vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(w0))));
        vst1q_s32(dst + 4,  vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(w0))));
        vst1q_s32(dst + 8,  vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(w1))));
        vst1q_s32(dst + 12, vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(w1))));
        vst1q_s32(dst + 16, vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(w2))));
        vst1q_s32(dst + 20, vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(w2))));
        vst1q_s32(dst + 24, vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(w3))));
        vst1q_s32(dst + 28, vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(w3))));
    }
#endif
    for (; w < wordCount; ++w) {
        uint64_t v = (uint64_t) raw[w];
        int32_t *dst = out + (w << 4);
        for (int32_t k = 0; k < 16; ++k) {
            dst[k] = (int32_t) ((v >> (k << 2)) & 15u);
        }
    }
}

/*
 * Wave 14: Bit-exact IEEE-754 sequential-streaming 4x8x4 trilinear upscaler
 * matching PolymorphicUpscaler.doUpscaleTrilinear4x8x4 (0.0 ULP, including f1 + f3 * 0.0f).
 */
void PILLOW_FN(pillow_upscale_trilinear_4x8x4)(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t cyCount,
        int32_t czCount,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ) {
    if (!in || !out || cxCount <= 0 || cyCount <= 0 || czCount <= 0) {
        return;
    }
    const float invY = 0.125f;
#if defined(PILLOW_USE_AVX512)
    const __m512 vSeq512 = _mm512_setr_ps(
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f,
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m512 vInvY512 = _mm512_set1_ps(invY);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
#elif defined(PILLOW_USE_AVX2)
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
#elif defined(PILLOW_USE_SSE2)
    const __m128 vSeq0 = _mm_setr_ps(0.0f, 1.0f, 2.0f, 3.0f);
    const __m128 vSeq1 = _mm_setr_ps(4.0f, 5.0f, 6.0f, 7.0f);
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vSeq0 = {0.0f, 1.0f, 2.0f, 3.0f};
    const float32x4_t vSeq1 = {4.0f, 5.0f, 6.0f, 7.0f};
#endif

#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
    /* Wave 24C: vectorized bilinear corner sharing across all 4 iz columns (4x fewer loads, 16x/8x SIMD corner math) */
    if (cyCount > 0 && cyCount <= 255) {
        const int32_t nNodes = cyCount + 1;
        _Alignas(64) float x0Arr[256], x1Arr[256], fArr[256], sArr[256];
        for (int32_t cx = 0; cx < cxCount; ++cx) {
            const int32_t outXBase = (cx << 2) * outStrideX;
            const int32_t inXBase = cx * inStrideX;
            for (int32_t cz = 0; cz < czCount; ++cz) {
                const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
                const float *p00 = in + inXBase + cz * inStrideZ;
                const float *p01 = p00 + inStrideZ;
                const float *p10 = p00 + inStrideX;
                const float *p11 = p10 + inStrideZ;

                for (int32_t ix = 0; ix < 4; ++ix) {
                    const float cx2 = (float) ix * 0.25f;
                    const float cx1 = 1.0f - cx2;
                    int32_t c = 0;
#  if defined(PILLOW_USE_AVX512)
                    const __m512 vCx1 = _mm512_set1_ps(cx1);
                    const __m512 vCx2 = _mm512_set1_ps(cx2);
                    for (; c <= nNodes - 16; c += 16) {
                        _mm512_store_ps(x0Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p00 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p10 + c))));
                        _mm512_store_ps(x1Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p01 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p11 + c))));
                    }
#  endif
#  if defined(PILLOW_USE_AVX2)
                    const __m256 vCx1_8 = _mm256_set1_ps(cx1);
                    const __m256 vCx2_8 = _mm256_set1_ps(cx2);
                    for (; c <= nNodes - 8; c += 8) {
                        _mm256_store_ps(x0Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p00 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p10 + c))));
                        _mm256_store_ps(x1Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p01 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p11 + c))));
                    }
#  endif
                    for (; c < nNodes; ++c) {
                        x0Arr[c] = cx1 * p00[c] + cx2 * p10[c];
                        x1Arr[c] = cx1 * p01[c] + cx2 * p11[c];
                    }

                    int32_t outZBase = outColBase + ix * outStrideX;
                    for (int32_t iz = 0; iz < 4; ++iz) {
                        const float cz2 = (float) iz * 0.25f;
                        const float cz1 = 1.0f - cz2;
                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        const __m512 vCz1 = _mm512_set1_ps(cz1);
                        const __m512 vCz2 = _mm512_set1_ps(cz2);
                        for (; c <= nNodes - 16; c += 16) {
                            _mm512_store_ps(fArr + c, _mm512_add_ps(_mm512_mul_ps(vCz1, _mm512_load_ps(x0Arr + c)), _mm512_mul_ps(vCz2, _mm512_load_ps(x1Arr + c))));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        const __m256 vCz1_8 = _mm256_set1_ps(cz1);
                        const __m256 vCz2_8 = _mm256_set1_ps(cz2);
                        for (; c <= nNodes - 8; c += 8) {
                            _mm256_store_ps(fArr + c, _mm256_add_ps(_mm256_mul_ps(vCz1_8, _mm256_load_ps(x0Arr + c)), _mm256_mul_ps(vCz2_8, _mm256_load_ps(x1Arr + c))));
                        }
#  endif
                        for (; c < nNodes; ++c) {
                            fArr[c] = cz1 * x0Arr[c] + cz2 * x1Arr[c];
                        }

                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        for (; c <= cyCount - 16; c += 16) {
                            _mm512_store_ps(sArr + c, _mm512_mul_ps(_mm512_sub_ps(_mm512_loadu_ps(fArr + c + 1), _mm512_load_ps(fArr + c)), vInvY512));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        for (; c <= cyCount - 8; c += 8) {
                            _mm256_store_ps(sArr + c, _mm256_mul_ps(_mm256_sub_ps(_mm256_loadu_ps(fArr + c + 1), _mm256_load_ps(fArr + c)), vInvY256));
                        }
#  endif
                        for (; c < cyCount; ++c) {
                            sArr[c] = (fArr[c + 1] - fArr[c]) * invY;
                        }

                        float *dst = out + outZBase;
                        int32_t cy = 0;
#  if defined(PILLOW_USE_AVX512)
                        for (; cy <= cyCount - 2; cy += 2) {
                            __m512 vf1 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(fArr[cy])), _mm256_set1_ps(fArr[cy + 1]), 1);
                            __m512 vf3 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(sArr[cy])), _mm256_set1_ps(sArr[cy + 1]), 1);
                            _mm512_storeu_ps(dst, _mm512_add_ps(vf1, _mm512_mul_ps(vf3, vSeq512)));
                            dst += 16;
                        }
#  endif
                        for (; cy < cyCount; ++cy) {
                            __m256 vf1 = _mm256_set1_ps(fArr[cy]);
                            __m256 vf3 = _mm256_set1_ps(sArr[cy]);
                            _mm256_storeu_ps(dst, _mm256_add_ps(vf1, _mm256_mul_ps(vf3, vSeq)));
                            dst += 8;
                        }
                        outZBase += outStrideZ;
                    }
                }
            }
        }
        return;
    }
#endif

    for (int32_t cx = 0; cx < cxCount; ++cx) {
        const int32_t outXBase = (cx << 2) * outStrideX;
        const int32_t inXBase = cx * inStrideX;
        for (int32_t cz = 0; cz < czCount; ++cz) {
            const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
            const int32_t b00 = inXBase + cz * inStrideZ;
            const int32_t b01 = b00 + inStrideZ;
            const int32_t b10 = b00 + inStrideX;
            const int32_t b11 = b10 + inStrideZ;

            for (int32_t ix = 0; ix < 4; ++ix) {
                const float cx2 = (float) ix * 0.25f;
                const float cx1 = 1.0f - cx2;
                int32_t outZBase = outColBase + ix * outStrideX;

                for (int32_t iz = 0; iz < 4; ++iz) {
                    const float cz2 = (float) iz * 0.25f;
                    const float cz1 = 1.0f - cz2;
                    float *dst = out + outZBase;
                    if (cyCount <= 0) {
                        outZBase += outStrideZ;
                        continue;
                    }
                    float f1 = cz1 * (cx1 * in[b00] + cx2 * in[b10]) + cz2 * (cx1 * in[b01] + cx2 * in[b11]);
                    int32_t cy = 0;
#if defined(PILLOW_USE_AVX512)
                    for (; cy <= cyCount - 2; cy += 2) {
                        const int32_t c1 = cy + 1;
                        const int32_t c2 = cy + 2;
                        const float f2 = cz1 * (cx1 * in[b00 + c1] + cx2 * in[b10 + c1])
                                + cz2 * (cx1 * in[b01 + c1] + cx2 * in[b11 + c1]);
                        const float f2Next = cz1 * (cx1 * in[b00 + c2] + cx2 * in[b10 + c2])
                                + cz2 * (cx1 * in[b01 + c2] + cx2 * in[b11 + c2]);
                        const float f3 = (f2 - f1) * invY;
                        const float f3Next = (f2Next - f2) * invY;
                        __m512 vf1 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(f1)), _mm256_set1_ps(f2), 1);
                        __m512 vf3 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(f3)), _mm256_set1_ps(f3Next), 1);
                        _mm512_storeu_ps(dst, _mm512_add_ps(vf1, _mm512_mul_ps(vf3, vSeq512)));
                        dst += 16;
                        f1 = f2Next;
                    }
#endif
                    for (; cy < cyCount; ++cy) {
                        const int32_t c1 = cy + 1;
                        const float f2 = cz1 * (cx1 * in[b00 + c1] + cx2 * in[b10 + c1])
                                + cz2 * (cx1 * in[b01 + c1] + cx2 * in[b11 + c1]);
                        const float f3 = (f2 - f1) * invY;
#if defined(PILLOW_USE_AVX2)
                        __m256 vf1 = _mm256_set1_ps(f1);
                        __m256 vf3 = _mm256_set1_ps(f3);
                        _mm256_storeu_ps(dst, _mm256_add_ps(vf1, _mm256_mul_ps(vf3, vSeq)));
#elif defined(PILLOW_USE_SSE2)
                        __m128 vf1 = _mm_set1_ps(f1);
                        __m128 vf3 = _mm_set1_ps(f3);
                        _mm_storeu_ps(dst,     _mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq0)));
                        _mm_storeu_ps(dst + 4, _mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq1)));
#elif defined(PILLOW_USE_NEON)
                        float32x4_t vf1 = vdupq_n_f32(f1);
                        float32x4_t vf3 = vdupq_n_f32(f3);
                        vst1q_f32(dst,     vaddq_f32(vf1, vmulq_f32(vf3, vSeq0)));
                        vst1q_f32(dst + 4, vaddq_f32(vf1, vmulq_f32(vf3, vSeq1)));
#else
                        dst[0] = f1 + f3 * 0.0f;
                        dst[1] = f1 + f3;
                        dst[2] = f1 + f3 * 2.0f;
                        dst[3] = f1 + f3 * 3.0f;
                        dst[4] = f1 + f3 * 4.0f;
                        dst[5] = f1 + f3 * 5.0f;
                        dst[6] = f1 + f3 * 6.0f;
                        dst[7] = f1 + f3 * 7.0f;
#endif
                        dst += 8;
                        f1 = f2;
                    }
                    outZBase += outStrideZ;
                }
            }
        }
    }
}

void PILLOW_FN(pillow_upscale_trilinear_4x8x4_unaligned_y)(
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
        int32_t outStrideZ) {
    if (!in || !out || cxCount <= 0 || cyCount <= 0 || czCount <= 0 || outSizeY <= 0) {
        return;
    }
    const float invY = 0.125f;
#if defined(PILLOW_USE_AVX512)
    const __m512 vSeq512 = _mm512_setr_ps(
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f,
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m512 vInvY512 = _mm512_set1_ps(invY);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
#elif defined(PILLOW_USE_AVX2)
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
#elif defined(PILLOW_USE_SSE2)
    const __m128 vSeq0 = _mm_setr_ps(0.0f, 1.0f, 2.0f, 3.0f);
    const __m128 vSeq1 = _mm_setr_ps(4.0f, 5.0f, 6.0f, 7.0f);
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vSeq0 = {0.0f, 1.0f, 2.0f, 3.0f};
    const float32x4_t vSeq1 = {4.0f, 5.0f, 6.0f, 7.0f};
#endif

#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
    if (cyCount > 0 && cyCount <= 255) {
        const int32_t nNodes = cyCount + 1;
        _Alignas(64) float x0Arr[256], x1Arr[256], fArr[256], sArr[256];
        for (int32_t cx = 0; cx < cxCount; ++cx) {
            const int32_t outXBase = (cx << 2) * outStrideX;
            const int32_t inXBase = cx * inStrideX;
            for (int32_t cz = 0; cz < czCount; ++cz) {
                const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
                const float *p00 = in + inXBase + cz * inStrideZ;
                const float *p01 = p00 + inStrideZ;
                const float *p10 = p00 + inStrideX;
                const float *p11 = p10 + inStrideZ;

                for (int32_t ix = 0; ix < 4; ++ix) {
                    const float cx2 = (float) ix * 0.25f;
                    const float cx1 = 1.0f - cx2;
                    int32_t c = 0;
#  if defined(PILLOW_USE_AVX512)
                    const __m512 vCx1 = _mm512_set1_ps(cx1);
                    const __m512 vCx2 = _mm512_set1_ps(cx2);
                    for (; c <= nNodes - 16; c += 16) {
                        _mm512_store_ps(x0Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p00 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p10 + c))));
                        _mm512_store_ps(x1Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p01 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p11 + c))));
                    }
#  endif
#  if defined(PILLOW_USE_AVX2)
                    const __m256 vCx1_8 = _mm256_set1_ps(cx1);
                    const __m256 vCx2_8 = _mm256_set1_ps(cx2);
                    for (; c <= nNodes - 8; c += 8) {
                        _mm256_store_ps(x0Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p00 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p10 + c))));
                        _mm256_store_ps(x1Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p01 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p11 + c))));
                    }
#  endif
                    for (; c < nNodes; ++c) {
                        x0Arr[c] = cx1 * p00[c] + cx2 * p10[c];
                        x1Arr[c] = cx1 * p01[c] + cx2 * p11[c];
                    }

                    int32_t outZBase = outColBase + ix * outStrideX;
                    for (int32_t iz = 0; iz < 4; ++iz) {
                        const float cz2 = (float) iz * 0.25f;
                        const float cz1 = 1.0f - cz2;
                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        const __m512 vCz1 = _mm512_set1_ps(cz1);
                        const __m512 vCz2 = _mm512_set1_ps(cz2);
                        for (; c <= nNodes - 16; c += 16) {
                            _mm512_store_ps(fArr + c, _mm512_add_ps(_mm512_mul_ps(vCz1, _mm512_load_ps(x0Arr + c)), _mm512_mul_ps(vCz2, _mm512_load_ps(x1Arr + c))));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        const __m256 vCz1_8 = _mm256_set1_ps(cz1);
                        const __m256 vCz2_8 = _mm256_set1_ps(cz2);
                        for (; c <= nNodes - 8; c += 8) {
                            _mm256_store_ps(fArr + c, _mm256_add_ps(_mm256_mul_ps(vCz1_8, _mm256_load_ps(x0Arr + c)), _mm256_mul_ps(vCz2_8, _mm256_load_ps(x1Arr + c))));
                        }
#  endif
                        for (; c < nNodes; ++c) {
                            fArr[c] = cz1 * x0Arr[c] + cz2 * x1Arr[c];
                        }

                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        for (; c <= cyCount - 16; c += 16) {
                            _mm512_store_ps(sArr + c, _mm512_mul_ps(_mm512_sub_ps(_mm512_loadu_ps(fArr + c + 1), _mm512_load_ps(fArr + c)), vInvY512));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        for (; c <= cyCount - 8; c += 8) {
                            _mm256_store_ps(sArr + c, _mm256_mul_ps(_mm256_sub_ps(_mm256_loadu_ps(fArr + c + 1), _mm256_load_ps(fArr + c)), vInvY256));
                        }
#  endif
                        for (; c < cyCount; ++c) {
                            sArr[c] = (fArr[c + 1] - fArr[c]) * invY;
                        }

                        int32_t cy = 0;
                        while (cy < cyCount) {
                            const int64_t cellOutY = (int64_t) minCellOutY + ((int64_t) cy << 3);
#  if defined(PILLOW_USE_AVX512)
                            if (cy + 1 < cyCount && cellOutY >= 0 && cellOutY + 16 <= (int64_t) outSizeY) {
                                __m512 vf1 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(fArr[cy])), _mm256_set1_ps(fArr[cy + 1]), 1);
                                __m512 vf3 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(sArr[cy])), _mm256_set1_ps(sArr[cy + 1]), 1);
                                _mm512_storeu_ps(out + outZBase + cellOutY, _mm512_add_ps(vf1, _mm512_mul_ps(vf3, vSeq512)));
                                cy += 2;
                                continue;
                            }
#  endif
                            const int64_t y0_64 = cellOutY < 0 ? -cellOutY : 0;
                            int64_t y1_64 = (int64_t) outSizeY - cellOutY;
                            if (y1_64 > 8) y1_64 = 8;
                            --y1_64;
                            if (y0_64 <= y1_64) {
                                const int32_t y0 = (int32_t) y0_64;
                                const int32_t y1 = (int32_t) y1_64;
                                float *dst = out + outZBase + (int32_t) (cellOutY + y0_64);
                                if (y0 == 0 && y1 == 7) {
                                    __m256 vf1 = _mm256_set1_ps(fArr[cy]);
                                    __m256 vf3 = _mm256_set1_ps(sArr[cy]);
                                    _mm256_storeu_ps(dst, _mm256_add_ps(vf1, _mm256_mul_ps(vf3, vSeq)));
                                } else {
                                    const float f1 = fArr[cy];
                                    const float f3 = sArr[cy];
                                    for (int32_t iy = y0; iy <= y1; ++iy) {
                                        dst[iy - y0] = f1 + f3 * (float) iy;
                                    }
                                }
                            }
                            ++cy;
                        }
                        outZBase += outStrideZ;
                    }
                }
            }
        }
        return;
    }
#endif

    for (int32_t cx = 0; cx < cxCount; ++cx) {
        const int32_t outXBase = (cx << 2) * outStrideX;
        const int32_t inXBase = cx * inStrideX;
        for (int32_t cz = 0; cz < czCount; ++cz) {
            const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
            const int32_t b00 = inXBase + cz * inStrideZ;
            const int32_t b01 = b00 + inStrideZ;
            const int32_t b10 = b00 + inStrideX;
            const int32_t b11 = b10 + inStrideZ;

            for (int32_t ix = 0; ix < 4; ++ix) {
                const float cx2 = (float) ix * 0.25f;
                const float cx1 = 1.0f - cx2;
                int32_t outZBase = outColBase + ix * outStrideX;

                for (int32_t iz = 0; iz < 4; ++iz) {
                    const float cz2 = (float) iz * 0.25f;
                    const float cz1 = 1.0f - cz2;
                    float f1 = cz1 * (cx1 * in[b00] + cx2 * in[b10]) + cz2 * (cx1 * in[b01] + cx2 * in[b11]);
                    for (int32_t cy = 0; cy < cyCount; ++cy) {
                        const int32_t c1 = cy + 1;
                        const float f2 = cz1 * (cx1 * in[b00 + c1] + cx2 * in[b10 + c1])
                                + cz2 * (cx1 * in[b01 + c1] + cx2 * in[b11 + c1]);
                        const int64_t cellOutY = (int64_t) minCellOutY + ((int64_t) cy << 3);
                        const int64_t y0_64 = cellOutY < 0 ? -cellOutY : 0;
                        int64_t y1_64 = (int64_t) outSizeY - cellOutY;
                        if (y1_64 > 8) y1_64 = 8;
                        --y1_64;
                        if (y0_64 <= y1_64) {
                            const int32_t y0 = (int32_t) y0_64;
                            const int32_t y1 = (int32_t) y1_64;
                            const float f3 = (f2 - f1) * invY;
                            float *dst = out + outZBase + (int32_t) (cellOutY + y0_64);
                            if (y0 == 0 && y1 == 7) {
#if defined(PILLOW_USE_AVX2)
                                __m256 vf1 = _mm256_set1_ps(f1);
                                __m256 vf3 = _mm256_set1_ps(f3);
                                _mm256_storeu_ps(dst, _mm256_add_ps(vf1, _mm256_mul_ps(vf3, vSeq)));
#elif defined(PILLOW_USE_SSE2)
                                __m128 vf1 = _mm_set1_ps(f1);
                                __m128 vf3 = _mm_set1_ps(f3);
                                _mm_storeu_ps(dst,     _mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq0)));
                                _mm_storeu_ps(dst + 4, _mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq1)));
#elif defined(PILLOW_USE_NEON)
                                float32x4_t vf1 = vdupq_n_f32(f1);
                                float32x4_t vf3 = vdupq_n_f32(f3);
                                vst1q_f32(dst,     vaddq_f32(vf1, vmulq_f32(vf3, vSeq0)));
                                vst1q_f32(dst + 4, vaddq_f32(vf1, vmulq_f32(vf3, vSeq1)));
#else
                                for (int32_t iy = 0; iy < 8; ++iy) dst[iy] = f1 + f3 * (float) iy;
#endif
                            } else {
                                for (int32_t iy = y0; iy <= y1; ++iy) {
                                    dst[iy - y0] = f1 + f3 * (float) iy;
                                }
                            }
                        }
                        f1 = f2;
                    }
                    outZBase += outStrideZ;
                }
            }
        }
    }
}

void PILLOW_FN(pillow_upscale_bilinear_2d_4x4)(
        const float *in,
        float *out,
        int32_t cxCount,
        int32_t czCount,
        int32_t inStrideX,
        int32_t inStrideZ,
        int32_t outStrideX,
        int32_t outStrideZ) {
    for (int32_t cx = 0; cx < cxCount; ++cx) {
        const int32_t outXBase = (cx << 2) * outStrideX;
        const int32_t inXBase = cx * inStrideX;
        for (int32_t cz = 0; cz < czCount; ++cz) {
            const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
            const int32_t b00 = inXBase + cz * inStrideZ;
            const float v00 = in[b00];
            const float v01 = in[b00 + inStrideZ];
            const float v10 = in[b00 + inStrideX];
            const float v11 = in[b00 + inStrideX + inStrideZ];
            for (int32_t ix = 0; ix < 4; ++ix) {
                const float cx2 = (float) ix * 0.25f;
                const float cx1 = 1.0f - cx2;
                const float x0 = cx1 * v00 + cx2 * v10;
                const float x1 = cx1 * v01 + cx2 * v11;
                const float f3 = (x1 - x0) * 0.25f;
                int32_t outZBase = outColBase + ix * outStrideX;
                out[outZBase]                  = x0 + f3 * 0.0f;
                out[outZBase + outStrideZ]     = x0 + f3;
                out[outZBase + 2 * outStrideZ] = x0 + f3 * 2.0f;
                out[outZBase + 3 * outStrideZ] = x0 + f3 * 3.0f;
            }
        }
    }
}

/*
 * Wave 14: Bit-exact IEEE-754 UnaryFunction.Squeeze / SqueezeMul SIMD kernel.
 * Preserves exact Java Math.max(-1.0f, Math.min(1.0f, v)) NaN & signed-zero semantics.
 */
void PILLOW_FN(pillow_unary_squeeze)(float *buf, int32_t count, int32_t hasMul, float mul) {
    int32_t i = 0;
#if defined(PILLOW_USE_AVX512)
    if (count >= 16) {
        const __m512 vNeg1 = _mm512_set1_ps(-1.0f);
        const __m512 vPos1 = _mm512_set1_ps(1.0f);
        const __m512 vHalf = _mm512_set1_ps(0.5f);
        const __m512 v24 = _mm512_set1_ps(24.0f);
        const __m512 vMul = _mm512_set1_ps(mul);
        for (; i <= count - 16; i += 16) {
            __m512 v = _mm512_loadu_ps(buf + i);
            if (hasMul) {
                v = _mm512_mul_ps(v, vMul);
            }
            __m512 f1 = _mm512_max_ps(vNeg1, _mm512_min_ps(vPos1, v));
            __m512 f3 = _mm512_mul_ps(_mm512_mul_ps(f1, f1), f1);
            __m512 res = _mm512_sub_ps(_mm512_mul_ps(f1, vHalf), _mm512_div_ps(f3, v24));
            _mm512_storeu_ps(buf + i, res);
        }
    }
#endif
#if defined(PILLOW_USE_AVX2)
    const __m256 vNeg1 = _mm256_set1_ps(-1.0f);
    const __m256 vPos1 = _mm256_set1_ps(1.0f);
    const __m256 vHalf = _mm256_set1_ps(0.5f);
    const __m256 v24 = _mm256_set1_ps(24.0f);
    const __m256 vMul = _mm256_set1_ps(mul);
    for (; i <= count - 8; i += 8) {
        __m256 v = _mm256_loadu_ps(buf + i);
        if (hasMul) {
            v = _mm256_mul_ps(v, vMul);
        }
        /* Put v as second operand so x86 minps/maxps propagates NaN in v identically to Java Math.min/max */
        __m256 f1 = _mm256_max_ps(vNeg1, _mm256_min_ps(vPos1, v));
        __m256 f3 = _mm256_mul_ps(_mm256_mul_ps(f1, f1), f1);
        __m256 res = _mm256_sub_ps(_mm256_mul_ps(f1, vHalf), _mm256_div_ps(f3, v24));
        _mm256_storeu_ps(buf + i, res);
    }
#elif defined(PILLOW_USE_SSE2)
    const __m128 vNeg1 = _mm_set1_ps(-1.0f);
    const __m128 vPos1 = _mm_set1_ps(1.0f);
    const __m128 vHalf = _mm_set1_ps(0.5f);
    const __m128 v24 = _mm_set1_ps(24.0f);
    const __m128 vMul = _mm_set1_ps(mul);
    for (; i <= count - 4; i += 4) {
        __m128 v = _mm_loadu_ps(buf + i);
        if (hasMul) {
            v = _mm_mul_ps(v, vMul);
        }
        __m128 f1 = _mm_max_ps(vNeg1, _mm_min_ps(vPos1, v));
        __m128 f3 = _mm_mul_ps(_mm_mul_ps(f1, f1), f1);
        __m128 res = _mm_sub_ps(_mm_mul_ps(f1, vHalf), _mm_div_ps(f3, v24));
        _mm_storeu_ps(buf + i, res);
    }
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vNeg1 = vdupq_n_f32(-1.0f);
    const float32x4_t vPos1 = vdupq_n_f32(1.0f);
    const float32x4_t vHalf = vdupq_n_f32(0.5f);
    const float32x4_t v24 = vdupq_n_f32(24.0f);
    const float32x4_t vMul = vdupq_n_f32(mul);
    for (; i <= count - 4; i += 4) {
        float32x4_t v = vld1q_f32(buf + i);
        if (hasMul) {
            v = vmulq_f32(v, vMul);
        }
        /* ARMv8 fmin/fmax (vminq_f32/vmaxq_f32) propagates NaN per IEEE-754 */
        float32x4_t f1 = vmaxq_f32(vNeg1, vminq_f32(vPos1, v));
        float32x4_t f3 = vmulq_f32(vmulq_f32(f1, f1), f1);
        float32x4_t res = vsubq_f32(vmulq_f32(f1, vHalf), vdivq_f32(f3, v24));
        vst1q_f32(buf + i, res);
    }
#endif
    for (; i < count; ++i) {
        float v = hasMul ? (buf[i] * mul) : buf[i];
        float f1;
        if (v != v) {
            f1 = v;
        } else if (v < -1.0f) {
            f1 = -1.0f;
        } else if (v > 1.0f) {
            f1 = 1.0f;
        } else {
            f1 = v;
        }
        buf[i] = f1 * 0.5f - (f1 * f1 * f1) / 24.0f;
    }
}

/*
 * Wave 12B: Fused bit-exact IEEE-754 4x8x4 trilinear upscaler + optional ConstMul + UnarySqueeze.
 * Eliminates a full 393 KiB read+write pass on Overworld final_density (Squeeze(ConstMul(Upscale4x8x4, 0.64f))).
 */
static inline float PILLOW_FN(squeeze_scalar_f)(float v, int32_t hasMul, float mul) {
    if (hasMul) v = v * mul;
    float f1;
    if (v != v) {
        f1 = v;
    } else if (v < -1.0f) {
        f1 = -1.0f;
    } else if (v > 1.0f) {
        f1 = 1.0f;
    } else {
        f1 = v;
    }
    return f1 * 0.5f - (f1 * f1 * f1) / 24.0f;
}

#if defined(PILLOW_USE_AVX512)
static inline __m512 PILLOW_FN(squeeze_avx512)(__m512 v, int32_t hasMul, __m512 vMul, __m512 vNeg1, __m512 vPos1, __m512 vHalf, __m512 v24) {
    if (hasMul) v = _mm512_mul_ps(v, vMul);
    __m512 f1 = _mm512_max_ps(vNeg1, _mm512_min_ps(vPos1, v));
    __m512 f3 = _mm512_mul_ps(_mm512_mul_ps(f1, f1), f1);
    return _mm512_sub_ps(_mm512_mul_ps(f1, vHalf), _mm512_div_ps(f3, v24));
}
#endif

#if defined(PILLOW_USE_AVX2)
static inline __m256 PILLOW_FN(squeeze_avx2)(__m256 v, int32_t hasMul, __m256 vMul, __m256 vNeg1, __m256 vPos1, __m256 vHalf, __m256 v24) {
    if (hasMul) v = _mm256_mul_ps(v, vMul);
    __m256 f1 = _mm256_max_ps(vNeg1, _mm256_min_ps(vPos1, v));
    __m256 f3 = _mm256_mul_ps(_mm256_mul_ps(f1, f1), f1);
    return _mm256_sub_ps(_mm256_mul_ps(f1, vHalf), _mm256_div_ps(f3, v24));
}
#endif

#if defined(PILLOW_USE_SSE2) && !defined(PILLOW_USE_AVX2)
static inline __m128 PILLOW_FN(squeeze_sse2)(__m128 v, int32_t hasMul, __m128 vMul, __m128 vNeg1, __m128 vPos1, __m128 vHalf, __m128 v24) {
    if (hasMul) v = _mm_mul_ps(v, vMul);
    __m128 f1 = _mm_max_ps(vNeg1, _mm_min_ps(vPos1, v));
    __m128 f3 = _mm_mul_ps(_mm_mul_ps(f1, f1), f1);
    return _mm_sub_ps(_mm_mul_ps(f1, vHalf), _mm_div_ps(f3, v24));
}
#endif

#if defined(PILLOW_USE_NEON)
static inline float32x4_t PILLOW_FN(squeeze_neon)(float32x4_t v, int32_t hasMul, float32x4_t vMul, float32x4_t vNeg1, float32x4_t vPos1, float32x4_t vHalf, float32x4_t v24) {
    if (hasMul) v = vmulq_f32(v, vMul);
    float32x4_t f1 = vmaxq_f32(vNeg1, vminq_f32(vPos1, v));
    float32x4_t f3 = vmulq_f32(vmulq_f32(f1, f1), f1);
    return vsubq_f32(vmulq_f32(f1, vHalf), vdivq_f32(f3, v24));
}
#endif

void PILLOW_FN(pillow_upscale_trilinear_4x8x4_squeeze)(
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
        float mul) {
    if (!in || !out || cxCount <= 0 || cyCount <= 0 || czCount <= 0) {
        return;
    }
    const float invY = 0.125f;
#if defined(PILLOW_USE_AVX512)
    const __m512 vSeq512 = _mm512_setr_ps(
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f,
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m512 vInvY512 = _mm512_set1_ps(invY);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
    const __m512 vNeg1_512 = _mm512_set1_ps(-1.0f), vPos1_512 = _mm512_set1_ps(1.0f);
    const __m512 vHalf_512 = _mm512_set1_ps(0.5f), v24_512 = _mm512_set1_ps(24.0f), vMul_512 = _mm512_set1_ps(mul);
    const __m256 vNeg1_256 = _mm256_set1_ps(-1.0f), vPos1_256 = _mm256_set1_ps(1.0f);
    const __m256 vHalf_256 = _mm256_set1_ps(0.5f), v24_256 = _mm256_set1_ps(24.0f), vMul_256 = _mm256_set1_ps(mul);
#elif defined(PILLOW_USE_AVX2)
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
    const __m256 vNeg1_256 = _mm256_set1_ps(-1.0f), vPos1_256 = _mm256_set1_ps(1.0f);
    const __m256 vHalf_256 = _mm256_set1_ps(0.5f), v24_256 = _mm256_set1_ps(24.0f), vMul_256 = _mm256_set1_ps(mul);
#elif defined(PILLOW_USE_SSE2)
    const __m128 vSeq0 = _mm_setr_ps(0.0f, 1.0f, 2.0f, 3.0f);
    const __m128 vSeq1 = _mm_setr_ps(4.0f, 5.0f, 6.0f, 7.0f);
    const __m128 vNeg1_128 = _mm_set1_ps(-1.0f), vPos1_128 = _mm_set1_ps(1.0f);
    const __m128 vHalf_128 = _mm_set1_ps(0.5f), v24_128 = _mm_set1_ps(24.0f), vMul_128 = _mm_set1_ps(mul);
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vSeq0 = {0.0f, 1.0f, 2.0f, 3.0f};
    const float32x4_t vSeq1 = {4.0f, 5.0f, 6.0f, 7.0f};
    const float32x4_t vNeg1_128 = vdupq_n_f32(-1.0f), vPos1_128 = vdupq_n_f32(1.0f);
    const float32x4_t vHalf_128 = vdupq_n_f32(0.5f), v24_128 = vdupq_n_f32(24.0f), vMul_128 = vdupq_n_f32(mul);
#endif

#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
    if (cyCount > 0 && cyCount <= 255) {
        const int32_t nNodes = cyCount + 1;
        _Alignas(64) float x0Arr[256], x1Arr[256], fArr[256], sArr[256];
        for (int32_t cx = 0; cx < cxCount; ++cx) {
            const int32_t outXBase = (cx << 2) * outStrideX;
            const int32_t inXBase = cx * inStrideX;
            for (int32_t cz = 0; cz < czCount; ++cz) {
                const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
                const float *p00 = in + inXBase + cz * inStrideZ;
                const float *p01 = p00 + inStrideZ;
                const float *p10 = p00 + inStrideX;
                const float *p11 = p10 + inStrideZ;

                for (int32_t ix = 0; ix < 4; ++ix) {
                    const float cx2 = (float) ix * 0.25f;
                    const float cx1 = 1.0f - cx2;
                    int32_t c = 0;
#  if defined(PILLOW_USE_AVX512)
                    const __m512 vCx1 = _mm512_set1_ps(cx1);
                    const __m512 vCx2 = _mm512_set1_ps(cx2);
                    for (; c <= nNodes - 16; c += 16) {
                        _mm512_store_ps(x0Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p00 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p10 + c))));
                        _mm512_store_ps(x1Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p01 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p11 + c))));
                    }
#  endif
#  if defined(PILLOW_USE_AVX2)
                    const __m256 vCx1_8 = _mm256_set1_ps(cx1);
                    const __m256 vCx2_8 = _mm256_set1_ps(cx2);
                    for (; c <= nNodes - 8; c += 8) {
                        _mm256_store_ps(x0Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p00 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p10 + c))));
                        _mm256_store_ps(x1Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p01 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p11 + c))));
                    }
#  endif
                    for (; c < nNodes; ++c) {
                        x0Arr[c] = cx1 * p00[c] + cx2 * p10[c];
                        x1Arr[c] = cx1 * p01[c] + cx2 * p11[c];
                    }

                    int32_t outZBase = outColBase + ix * outStrideX;
                    for (int32_t iz = 0; iz < 4; ++iz) {
                        const float cz2 = (float) iz * 0.25f;
                        const float cz1 = 1.0f - cz2;
                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        const __m512 vCz1 = _mm512_set1_ps(cz1);
                        const __m512 vCz2 = _mm512_set1_ps(cz2);
                        for (; c <= nNodes - 16; c += 16) {
                            _mm512_store_ps(fArr + c, _mm512_add_ps(_mm512_mul_ps(vCz1, _mm512_load_ps(x0Arr + c)), _mm512_mul_ps(vCz2, _mm512_load_ps(x1Arr + c))));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        const __m256 vCz1_8 = _mm256_set1_ps(cz1);
                        const __m256 vCz2_8 = _mm256_set1_ps(cz2);
                        for (; c <= nNodes - 8; c += 8) {
                            _mm256_store_ps(fArr + c, _mm256_add_ps(_mm256_mul_ps(vCz1_8, _mm256_load_ps(x0Arr + c)), _mm256_mul_ps(vCz2_8, _mm256_load_ps(x1Arr + c))));
                        }
#  endif
                        for (; c < nNodes; ++c) {
                            fArr[c] = cz1 * x0Arr[c] + cz2 * x1Arr[c];
                        }

                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        for (; c <= cyCount - 16; c += 16) {
                            _mm512_store_ps(sArr + c, _mm512_mul_ps(_mm512_sub_ps(_mm512_loadu_ps(fArr + c + 1), _mm512_load_ps(fArr + c)), vInvY512));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        for (; c <= cyCount - 8; c += 8) {
                            _mm256_store_ps(sArr + c, _mm256_mul_ps(_mm256_sub_ps(_mm256_loadu_ps(fArr + c + 1), _mm256_load_ps(fArr + c)), vInvY256));
                        }
#  endif
                        for (; c < cyCount; ++c) {
                            sArr[c] = (fArr[c + 1] - fArr[c]) * invY;
                        }

                        float *dst = out + outZBase;
                        int32_t cy = 0;
#  if defined(PILLOW_USE_AVX512)
                        for (; cy <= cyCount - 2; cy += 2) {
                            __m512 vf1 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(fArr[cy])), _mm256_set1_ps(fArr[cy + 1]), 1);
                            __m512 vf3 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(sArr[cy])), _mm256_set1_ps(sArr[cy + 1]), 1);
                            __m512 v = _mm512_add_ps(vf1, _mm512_mul_ps(vf3, vSeq512));
                            _mm512_storeu_ps(dst, PILLOW_FN(squeeze_avx512)(v, hasMul, vMul_512, vNeg1_512, vPos1_512, vHalf_512, v24_512));
                            dst += 16;
                        }
#  endif
                        for (; cy < cyCount; ++cy) {
                            __m256 vf1 = _mm256_set1_ps(fArr[cy]);
                            __m256 vf3 = _mm256_set1_ps(sArr[cy]);
                            __m256 v = _mm256_add_ps(vf1, _mm256_mul_ps(vf3, vSeq));
                            _mm256_storeu_ps(dst, PILLOW_FN(squeeze_avx2)(v, hasMul, vMul_256, vNeg1_256, vPos1_256, vHalf_256, v24_256));
                            dst += 8;
                        }
                        outZBase += outStrideZ;
                    }
                }
            }
        }
        return;
    }
#endif

    for (int32_t cx = 0; cx < cxCount; ++cx) {
        const int32_t outXBase = (cx << 2) * outStrideX;
        const int32_t inXBase = cx * inStrideX;
        for (int32_t cz = 0; cz < czCount; ++cz) {
            const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
            const int32_t b00 = inXBase + cz * inStrideZ;
            const int32_t b01 = b00 + inStrideZ;
            const int32_t b10 = b00 + inStrideX;
            const int32_t b11 = b10 + inStrideZ;
            for (int32_t ix = 0; ix < 4; ++ix) {
                const float cx2 = (float) ix * 0.25f;
                const float cx1 = 1.0f - cx2;
                int32_t outZBase = outColBase + ix * outStrideX;
                for (int32_t iz = 0; iz < 4; ++iz) {
                    const float cz2 = (float) iz * 0.25f;
                    const float cz1 = 1.0f - cz2;
                    float *dst = out + outZBase;
                    float f1 = cz1 * (cx1 * in[b00] + cx2 * in[b10]) + cz2 * (cx1 * in[b01] + cx2 * in[b11]);
                    for (int32_t cy = 0; cy < cyCount; ++cy) {
                        const int32_t c1 = cy + 1;
                        const float f2 = cz1 * (cx1 * in[b00 + c1] + cx2 * in[b10 + c1])
                                + cz2 * (cx1 * in[b01 + c1] + cx2 * in[b11 + c1]);
                        const float f3 = (f2 - f1) * invY;
#if defined(PILLOW_USE_AVX2)
                        __m256 v = _mm256_add_ps(_mm256_set1_ps(f1), _mm256_mul_ps(_mm256_set1_ps(f3), vSeq));
                        _mm256_storeu_ps(dst, PILLOW_FN(squeeze_avx2)(v, hasMul, vMul_256, vNeg1_256, vPos1_256, vHalf_256, v24_256));
#elif defined(PILLOW_USE_SSE2)
                        __m128 vf1 = _mm_set1_ps(f1), vf3 = _mm_set1_ps(f3);
                        _mm_storeu_ps(dst,     PILLOW_FN(squeeze_sse2)(_mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq0)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
                        _mm_storeu_ps(dst + 4, PILLOW_FN(squeeze_sse2)(_mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq1)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
#elif defined(PILLOW_USE_NEON)
                        float32x4_t vf1 = vdupq_n_f32(f1), vf3 = vdupq_n_f32(f3);
                        vst1q_f32(dst,     PILLOW_FN(squeeze_neon)(vaddq_f32(vf1, vmulq_f32(vf3, vSeq0)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
                        vst1q_f32(dst + 4, PILLOW_FN(squeeze_neon)(vaddq_f32(vf1, vmulq_f32(vf3, vSeq1)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
#else
                        for (int32_t iy = 0; iy < 8; ++iy) dst[iy] = PILLOW_FN(squeeze_scalar_f)(f1 + f3 * (float) iy, hasMul, mul);
#endif
                        dst += 8;
                        f1 = f2;
                    }
                    outZBase += outStrideZ;
                }
            }
        }
    }
}

void PILLOW_FN(pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze)(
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
        float mul) {
    if (!in || !out || cxCount <= 0 || cyCount <= 0 || czCount <= 0 || outSizeY <= 0) {
        return;
    }
    const float invY = 0.125f;
#if defined(PILLOW_USE_AVX512)
    const __m512 vSeq512 = _mm512_setr_ps(
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f,
            0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m512 vInvY512 = _mm512_set1_ps(invY);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
    const __m512 vNeg1_512 = _mm512_set1_ps(-1.0f), vPos1_512 = _mm512_set1_ps(1.0f);
    const __m512 vHalf_512 = _mm512_set1_ps(0.5f), v24_512 = _mm512_set1_ps(24.0f), vMul_512 = _mm512_set1_ps(mul);
    const __m256 vNeg1_256 = _mm256_set1_ps(-1.0f), vPos1_256 = _mm256_set1_ps(1.0f);
    const __m256 vHalf_256 = _mm256_set1_ps(0.5f), v24_256 = _mm256_set1_ps(24.0f), vMul_256 = _mm256_set1_ps(mul);
#elif defined(PILLOW_USE_AVX2)
    const __m256 vSeq = _mm256_setr_ps(0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f);
    const __m256 vInvY256 = _mm256_set1_ps(invY);
    const __m256 vNeg1_256 = _mm256_set1_ps(-1.0f), vPos1_256 = _mm256_set1_ps(1.0f);
    const __m256 vHalf_256 = _mm256_set1_ps(0.5f), v24_256 = _mm256_set1_ps(24.0f), vMul_256 = _mm256_set1_ps(mul);
#elif defined(PILLOW_USE_SSE2)
    const __m128 vSeq0 = _mm_setr_ps(0.0f, 1.0f, 2.0f, 3.0f);
    const __m128 vSeq1 = _mm_setr_ps(4.0f, 5.0f, 6.0f, 7.0f);
    const __m128 vNeg1_128 = _mm_set1_ps(-1.0f), vPos1_128 = _mm_set1_ps(1.0f);
    const __m128 vHalf_128 = _mm_set1_ps(0.5f), v24_128 = _mm_set1_ps(24.0f), vMul_128 = _mm_set1_ps(mul);
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vSeq0 = {0.0f, 1.0f, 2.0f, 3.0f};
    const float32x4_t vSeq1 = {4.0f, 5.0f, 6.0f, 7.0f};
    const float32x4_t vNeg1_128 = vdupq_n_f32(-1.0f), vPos1_128 = vdupq_n_f32(1.0f);
    const float32x4_t vHalf_128 = vdupq_n_f32(0.5f), v24_128 = vdupq_n_f32(24.0f), vMul_128 = vdupq_n_f32(mul);
#endif

#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
    if (cyCount > 0 && cyCount <= 255) {
        const int32_t nNodes = cyCount + 1;
        _Alignas(64) float x0Arr[256], x1Arr[256], fArr[256], sArr[256];
        for (int32_t cx = 0; cx < cxCount; ++cx) {
            const int32_t outXBase = (cx << 2) * outStrideX;
            const int32_t inXBase = cx * inStrideX;
            for (int32_t cz = 0; cz < czCount; ++cz) {
                const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
                const float *p00 = in + inXBase + cz * inStrideZ;
                const float *p01 = p00 + inStrideZ;
                const float *p10 = p00 + inStrideX;
                const float *p11 = p10 + inStrideZ;

                for (int32_t ix = 0; ix < 4; ++ix) {
                    const float cx2 = (float) ix * 0.25f;
                    const float cx1 = 1.0f - cx2;
                    int32_t c = 0;
#  if defined(PILLOW_USE_AVX512)
                    const __m512 vCx1 = _mm512_set1_ps(cx1);
                    const __m512 vCx2 = _mm512_set1_ps(cx2);
                    for (; c <= nNodes - 16; c += 16) {
                        _mm512_store_ps(x0Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p00 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p10 + c))));
                        _mm512_store_ps(x1Arr + c, _mm512_add_ps(_mm512_mul_ps(vCx1, _mm512_loadu_ps(p01 + c)), _mm512_mul_ps(vCx2, _mm512_loadu_ps(p11 + c))));
                    }
#  endif
#  if defined(PILLOW_USE_AVX2)
                    const __m256 vCx1_8 = _mm256_set1_ps(cx1);
                    const __m256 vCx2_8 = _mm256_set1_ps(cx2);
                    for (; c <= nNodes - 8; c += 8) {
                        _mm256_store_ps(x0Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p00 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p10 + c))));
                        _mm256_store_ps(x1Arr + c, _mm256_add_ps(_mm256_mul_ps(vCx1_8, _mm256_loadu_ps(p01 + c)), _mm256_mul_ps(vCx2_8, _mm256_loadu_ps(p11 + c))));
                    }
#  endif
                    for (; c < nNodes; ++c) {
                        x0Arr[c] = cx1 * p00[c] + cx2 * p10[c];
                        x1Arr[c] = cx1 * p01[c] + cx2 * p11[c];
                    }

                    int32_t outZBase = outColBase + ix * outStrideX;
                    for (int32_t iz = 0; iz < 4; ++iz) {
                        const float cz2 = (float) iz * 0.25f;
                        const float cz1 = 1.0f - cz2;
                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        const __m512 vCz1 = _mm512_set1_ps(cz1);
                        const __m512 vCz2 = _mm512_set1_ps(cz2);
                        for (; c <= nNodes - 16; c += 16) {
                            _mm512_store_ps(fArr + c, _mm512_add_ps(_mm512_mul_ps(vCz1, _mm512_load_ps(x0Arr + c)), _mm512_mul_ps(vCz2, _mm512_load_ps(x1Arr + c))));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        const __m256 vCz1_8 = _mm256_set1_ps(cz1);
                        const __m256 vCz2_8 = _mm256_set1_ps(cz2);
                        for (; c <= nNodes - 8; c += 8) {
                            _mm256_store_ps(fArr + c, _mm256_add_ps(_mm256_mul_ps(vCz1_8, _mm256_load_ps(x0Arr + c)), _mm256_mul_ps(vCz2_8, _mm256_load_ps(x1Arr + c))));
                        }
#  endif
                        for (; c < nNodes; ++c) {
                            fArr[c] = cz1 * x0Arr[c] + cz2 * x1Arr[c];
                        }

                        c = 0;
#  if defined(PILLOW_USE_AVX512)
                        for (; c <= cyCount - 16; c += 16) {
                            _mm512_store_ps(sArr + c, _mm512_mul_ps(_mm512_sub_ps(_mm512_loadu_ps(fArr + c + 1), _mm512_load_ps(fArr + c)), vInvY512));
                        }
#  endif
#  if defined(PILLOW_USE_AVX2)
                        for (; c <= cyCount - 8; c += 8) {
                            _mm256_store_ps(sArr + c, _mm256_mul_ps(_mm256_sub_ps(_mm256_loadu_ps(fArr + c + 1), _mm256_load_ps(fArr + c)), vInvY256));
                        }
#  endif
                        for (; c < cyCount; ++c) {
                            sArr[c] = (fArr[c + 1] - fArr[c]) * invY;
                        }

                        int32_t cy = 0;
                        while (cy < cyCount) {
                            const int64_t cellOutY = (int64_t) minCellOutY + ((int64_t) cy << 3);
#  if defined(PILLOW_USE_AVX512)
                            if (cy + 1 < cyCount && cellOutY >= 0 && cellOutY + 16 <= (int64_t) outSizeY) {
                                __m512 vf1 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(fArr[cy])), _mm256_set1_ps(fArr[cy + 1]), 1);
                                __m512 vf3 = _mm512_insertf32x8(_mm512_castps256_ps512(_mm256_set1_ps(sArr[cy])), _mm256_set1_ps(sArr[cy + 1]), 1);
                                __m512 v = _mm512_add_ps(vf1, _mm512_mul_ps(vf3, vSeq512));
                                _mm512_storeu_ps(out + outZBase + cellOutY, PILLOW_FN(squeeze_avx512)(v, hasMul, vMul_512, vNeg1_512, vPos1_512, vHalf_512, v24_512));
                                cy += 2;
                                continue;
                            }
#  endif
                            const int64_t y0_64 = cellOutY < 0 ? -cellOutY : 0;
                            int64_t y1_64 = (int64_t) outSizeY - cellOutY;
                            if (y1_64 > 8) y1_64 = 8;
                            --y1_64;
                            if (y0_64 <= y1_64) {
                                const int32_t y0 = (int32_t) y0_64;
                                const int32_t y1 = (int32_t) y1_64;
                                float *dst = out + outZBase + (int32_t) (cellOutY + y0_64);
                                if (y0 == 0 && y1 == 7) {
                                    __m256 v = _mm256_add_ps(_mm256_set1_ps(fArr[cy]), _mm256_mul_ps(_mm256_set1_ps(sArr[cy]), vSeq));
                                    _mm256_storeu_ps(dst, PILLOW_FN(squeeze_avx2)(v, hasMul, vMul_256, vNeg1_256, vPos1_256, vHalf_256, v24_256));
                                } else {
                                    const float f1 = fArr[cy];
                                    const float f3 = sArr[cy];
                                    for (int32_t iy = y0; iy <= y1; ++iy) {
                                        dst[iy - y0] = PILLOW_FN(squeeze_scalar_f)(f1 + f3 * (float) iy, hasMul, mul);
                                    }
                                }
                            }
                            ++cy;
                        }
                        outZBase += outStrideZ;
                    }
                }
            }
        }
        return;
    }
#endif

    for (int32_t cx = 0; cx < cxCount; ++cx) {
        const int32_t outXBase = (cx << 2) * outStrideX;
        const int32_t inXBase = cx * inStrideX;
        for (int32_t cz = 0; cz < czCount; ++cz) {
            const int32_t outColBase = outXBase + (cz << 2) * outStrideZ;
            const int32_t b00 = inXBase + cz * inStrideZ;
            const int32_t b01 = b00 + inStrideZ;
            const int32_t b10 = b00 + inStrideX;
            const int32_t b11 = b10 + inStrideZ;
            for (int32_t ix = 0; ix < 4; ++ix) {
                const float cx2 = (float) ix * 0.25f;
                const float cx1 = 1.0f - cx2;
                int32_t outZBase = outColBase + ix * outStrideX;
                for (int32_t iz = 0; iz < 4; ++iz) {
                    const float cz2 = (float) iz * 0.25f;
                    const float cz1 = 1.0f - cz2;
                    float f1 = cz1 * (cx1 * in[b00] + cx2 * in[b10]) + cz2 * (cx1 * in[b01] + cx2 * in[b11]);
                    for (int32_t cy = 0; cy < cyCount; ++cy) {
                        const int32_t c1 = cy + 1;
                        const float f2 = cz1 * (cx1 * in[b00 + c1] + cx2 * in[b10 + c1])
                                + cz2 * (cx1 * in[b01 + c1] + cx2 * in[b11 + c1]);
                        const int64_t cellOutY = (int64_t) minCellOutY + ((int64_t) cy << 3);
                        const int64_t y0_64 = cellOutY < 0 ? -cellOutY : 0;
                        int64_t y1_64 = (int64_t) outSizeY - cellOutY;
                        if (y1_64 > 8) y1_64 = 8;
                        --y1_64;
                        if (y0_64 <= y1_64) {
                            const int32_t y0 = (int32_t) y0_64;
                            const int32_t y1 = (int32_t) y1_64;
                            const float f3 = (f2 - f1) * invY;
                            float *dst = out + outZBase + (int32_t) (cellOutY + y0_64);
                            if (y0 == 0 && y1 == 7) {
#if defined(PILLOW_USE_AVX2)
                                __m256 v = _mm256_add_ps(_mm256_set1_ps(f1), _mm256_mul_ps(_mm256_set1_ps(f3), vSeq));
                                _mm256_storeu_ps(dst, PILLOW_FN(squeeze_avx2)(v, hasMul, vMul_256, vNeg1_256, vPos1_256, vHalf_256, v24_256));
#elif defined(PILLOW_USE_SSE2)
                                __m128 vf1 = _mm_set1_ps(f1), vf3 = _mm_set1_ps(f3);
                                _mm_storeu_ps(dst,     PILLOW_FN(squeeze_sse2)(_mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq0)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
                                _mm_storeu_ps(dst + 4, PILLOW_FN(squeeze_sse2)(_mm_add_ps(vf1, _mm_mul_ps(vf3, vSeq1)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
#elif defined(PILLOW_USE_NEON)
                                float32x4_t vf1 = vdupq_n_f32(f1), vf3 = vdupq_n_f32(f3);
                                vst1q_f32(dst,     PILLOW_FN(squeeze_neon)(vaddq_f32(vf1, vmulq_f32(vf3, vSeq0)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
                                vst1q_f32(dst + 4, PILLOW_FN(squeeze_neon)(vaddq_f32(vf1, vmulq_f32(vf3, vSeq1)), hasMul, vMul_128, vNeg1_128, vPos1_128, vHalf_128, v24_128));
#else
                                for (int32_t iy = 0; iy < 8; ++iy) dst[iy] = PILLOW_FN(squeeze_scalar_f)(f1 + f3 * (float) iy, hasMul, mul);
#endif
                            } else {
                                for (int32_t iy = y0; iy <= y1; ++iy) {
                                    dst[iy - y0] = PILLOW_FN(squeeze_scalar_f)(f1 + f3 * (float) iy, hasMul, mul);
                                }
                            }
                        }
                        f1 = f2;
                    }
                    outZBase += outStrideZ;
                }
            }
        }
    }
}

void PILLOW_FN(pillow_noise_stack_volume)(
        float *raw,
        const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter, int32_t zeroFirst) {
    if (!raw || !stackDesc || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;
    if (sizeX > 64 || sizeZ > 64 || sizeY > 512) return;
    const PillowNoiseStackDesc *desc = (const PillowNoiseStackDesc *) stackDesc;
    const int32_t octCount = desc->octaveCount;
    if (octCount <= 0) {
        if (zeroFirst) {
            memset(raw, 0, (size_t) sizeX * (size_t) sizeY * (size_t) sizeZ * sizeof(float));
        }
        return;
    }
    if (octCount > PILLOW_MAX_NOISE_STACK_OCTAVES) return;
    int64_t vol = (int64_t) sizeX * (int64_t) sizeY * (int64_t) sizeZ;
    if (vol * (int64_t) octCount > PILLOW_MAX_CRITICAL_NOISE_STACK_WORK) return;

    int32_t xPerm0[64], xPerm1[64], zFloor[64];
    float xFrac[64], xSmooth[64], zFrac[64], zSmooth[64];

    if (yScale == 0.0 && (desc->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) != 0) {
        /* Wave 15B: AVX-512 (16-wide) & AVX2 (8-wide) vectorized 2D Perlin stack evaluator (0.0 ULP exact IEEE-754).
           Handles both sizeY == 1 (direct into raw[]) and sizeY > 1 (accumulate all octaves into colSum[], broadcast once). */
        const int32_t totalCols = sizeX * sizeZ;
        if (zeroFirst != 0 && totalCols <= 4096 && (sizeY == 1 || octCount > 1)) {
            float colSumBuf[4096];
            float *colDst = (sizeY == 1) ? raw : colSumBuf;
            int32_t xP0[64], xP1[64], xP0n[64], xP1n[64];
            float xFracM1[64], zFracM1[64];
            int32_t zKz[64];

            for (int32_t o = 0; o < octCount; ++o) {
                const PillowPerlinOctave *oct = &desc->octaves[o];
                const double octXzScale = xzScale * oct->freq;
                const float octAmp = amplitude * oct->amp;
                const double ox = oct->offsetX;
                const double oz = oct->offsetZ;
                const float f22 = oct->y0Smooth;
                const int32_t *tp0 = oct->p0;
                const int32_t *tp1 = oct->p1;
                const float *g4 = oct->g4;

                for (int32_t l = 0; l < sizeX; ++l) {
                    int32_t bx = (int32_t) ((uint32_t) minBX + (uint32_t) l * (uint32_t) stepBX);
                    double d3 = PILLOW_FN(wrap_coord)((double) bx * octXzScale) + ox;
                    int32_t i1 = PILLOW_FN(java_floor_int)(d3);
                    int32_t xm = i1 & 255;
                    float f19 = (float) (d3 - (double) i1);
                    xP0[l] = tp0[xm] & 255;
                    xP1[l] = tp1[xm] & 255;
                    xP0n[l] = tp0[xm + 1] & 255;
                    xP1n[l] = tp1[xm + 1] & 255;
                    xFrac[l] = f19;
                    xFracM1[l] = f19 - 1.0f;
                    xSmooth[l] = PILLOW_FN(smoothstep_f)(f19);
                }
                for (int32_t j = 0; j < sizeZ; ++j) {
                    int32_t bz = (int32_t) ((uint32_t) minBZ + (uint32_t) j * (uint32_t) stepBZ);
                    double d2 = PILLOW_FN(wrap_coord)((double) bz * octXzScale) + oz;
                    int32_t k = PILLOW_FN(java_floor_int)(d2);
                    float f17 = (float) (d2 - (double) k);
                    zKz[j] = k & 255;
                    zFrac[j] = f17;
                    zFracM1[j] = f17 - 1.0f;
                    zSmooth[j] = PILLOW_FN(smoothstep_f)(f17);
                }

#if defined(PILLOW_USE_AVX512)
                if (xOuter && sizeZ >= 16) {
                    const __m512 vF22 = _mm512_set1_ps(f22);
                    const __m512 vAmp = _mm512_set1_ps(octAmp);
                    const __m512 vZero = _mm512_setzero_ps();
                    for (int32_t l = 0; l < sizeX; ++l) {
                        const __m512i vP0 = _mm512_set1_epi32(xP0[l]);
                        const __m512i vP1 = _mm512_set1_epi32(xP1[l]);
                        const __m512i vP0n = _mm512_set1_epi32(xP0n[l]);
                        const __m512i vP1n = _mm512_set1_epi32(xP1n[l]);
                        const __m512 vF19 = _mm512_set1_ps(xFrac[l]);
                        const __m512 vF19m1 = _mm512_set1_ps(xFracM1[l]);
                        const __m512 vF20 = _mm512_set1_ps(xSmooth[l]);
                        float *rowDst = colDst + l * sizeZ;
                        for (int32_t j = 0; j < sizeZ; j += 16) {
                            const int32_t rem = sizeZ - j;
                            const __mmask16 m = (rem >= 16) ? (__mmask16) 0xFFFFu : (__mmask16) ((1u << rem) - 1u);
                            __m512i vKz = _mm512_maskz_loadu_epi32(m, zKz + j);
                            __m512 vF17 = _mm512_maskz_loadu_ps(m, zFrac + j);
                            __m512 vF17m1 = _mm512_maskz_loadu_ps(m, zFracM1 + j);
                            __m512 vF18 = _mm512_maskz_loadu_ps(m, zSmooth + j);

                            __m512i vO0 = _mm512_slli_epi32(_mm512_add_epi32(vP0, vKz), 2);
                            __m512i vO1 = _mm512_slli_epi32(_mm512_add_epi32(vP0n, vKz), 2);
                            __m512i vO2 = _mm512_slli_epi32(_mm512_add_epi32(vP1, vKz), 2);
                            __m512i vO3 = _mm512_slli_epi32(_mm512_add_epi32(vP1n, vKz), 2);

                            __m512 v0 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 1, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 3, 4), vF17));
                            __m512 v4 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 5, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 7, 4), vF17m1));
                            __m512 v1 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 1, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 3, 4), vF17));
                            __m512 v5 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 5, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 7, 4), vF17m1));
                            __m512 v2 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 2, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 3, 4), vF17));
                            __m512 v6 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 6, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 7, 4), vF17m1));
                            __m512 v3 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 2, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 3, 4), vF17));
                            __m512 v7 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 6, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 7, 4), vF17m1));

                            __m512 x0 = _mm512_add_ps(v0, _mm512_mul_ps(vF20, _mm512_sub_ps(v1, v0)));
                            __m512 x1 = _mm512_add_ps(v2, _mm512_mul_ps(vF20, _mm512_sub_ps(v3, v2)));
                            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(vF22, _mm512_sub_ps(x1, x0)));
                            __m512 x2 = _mm512_add_ps(v4, _mm512_mul_ps(vF20, _mm512_sub_ps(v5, v4)));
                            __m512 x3 = _mm512_add_ps(v6, _mm512_mul_ps(vF20, _mm512_sub_ps(v7, v6)));
                            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(vF22, _mm512_sub_ps(x3, x2)));
                            __m512 val = _mm512_mul_ps(vAmp, _mm512_add_ps(y0, _mm512_mul_ps(vF18, _mm512_sub_ps(y1, y0))));

                            if (o == 0) {
                                _mm512_mask_storeu_ps(rowDst + j, m, _mm512_add_ps(vZero, val));
                            } else {
                                _mm512_mask_storeu_ps(rowDst + j, m, _mm512_add_ps(_mm512_maskz_loadu_ps(m, rowDst + j), val));
                            }
                        }
                    }
                    continue;
                } else if (!xOuter && sizeX >= 16) {
                    const __m512 vF22 = _mm512_set1_ps(f22);
                    const __m512 vAmp = _mm512_set1_ps(octAmp);
                    const __m512 vZero = _mm512_setzero_ps();
                    for (int32_t j = 0; j < sizeZ; ++j) {
                        const __m512i vKz = _mm512_set1_epi32(zKz[j]);
                        const __m512 vF17 = _mm512_set1_ps(zFrac[j]);
                        const __m512 vF17m1 = _mm512_set1_ps(zFracM1[j]);
                        const __m512 vF18 = _mm512_set1_ps(zSmooth[j]);
                        float *rowDst = colDst + j * sizeX;
                        for (int32_t l = 0; l < sizeX; l += 16) {
                            const int32_t rem = sizeX - l;
                            const __mmask16 m = (rem >= 16) ? (__mmask16) 0xFFFFu : (__mmask16) ((1u << rem) - 1u);
                            __m512i vP0 = _mm512_maskz_loadu_epi32(m, xP0 + l);
                            __m512i vP1 = _mm512_maskz_loadu_epi32(m, xP1 + l);
                            __m512i vP0n = _mm512_maskz_loadu_epi32(m, xP0n + l);
                            __m512i vP1n = _mm512_maskz_loadu_epi32(m, xP1n + l);
                            __m512 vF19 = _mm512_maskz_loadu_ps(m, xFrac + l);
                            __m512 vF19m1 = _mm512_maskz_loadu_ps(m, xFracM1 + l);
                            __m512 vF20 = _mm512_maskz_loadu_ps(m, xSmooth + l);

                            __m512i vO0 = _mm512_slli_epi32(_mm512_add_epi32(vP0, vKz), 2);
                            __m512i vO1 = _mm512_slli_epi32(_mm512_add_epi32(vP0n, vKz), 2);
                            __m512i vO2 = _mm512_slli_epi32(_mm512_add_epi32(vP1, vKz), 2);
                            __m512i vO3 = _mm512_slli_epi32(_mm512_add_epi32(vP1n, vKz), 2);

                            __m512 v0 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 1, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 3, 4), vF17));
                            __m512 v4 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 5, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 7, 4), vF17m1));
                            __m512 v1 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 1, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 3, 4), vF17));
                            __m512 v5 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 5, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 7, 4), vF17m1));
                            __m512 v2 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 2, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 3, 4), vF17));
                            __m512 v6 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 6, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 7, 4), vF17m1));
                            __m512 v3 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 2, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 3, 4), vF17));
                            __m512 v7 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 6, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 7, 4), vF17m1));

                            __m512 x0 = _mm512_add_ps(v0, _mm512_mul_ps(vF20, _mm512_sub_ps(v1, v0)));
                            __m512 x1 = _mm512_add_ps(v2, _mm512_mul_ps(vF20, _mm512_sub_ps(v3, v2)));
                            __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(vF22, _mm512_sub_ps(x1, x0)));
                            __m512 x2 = _mm512_add_ps(v4, _mm512_mul_ps(vF20, _mm512_sub_ps(v5, v4)));
                            __m512 x3 = _mm512_add_ps(v6, _mm512_mul_ps(vF20, _mm512_sub_ps(v7, v6)));
                            __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(vF22, _mm512_sub_ps(x3, x2)));
                            __m512 val = _mm512_mul_ps(vAmp, _mm512_add_ps(y0, _mm512_mul_ps(vF18, _mm512_sub_ps(y1, y0))));

                            if (o == 0) {
                                _mm512_mask_storeu_ps(rowDst + l, m, _mm512_add_ps(vZero, val));
                            } else {
                                _mm512_mask_storeu_ps(rowDst + l, m, _mm512_add_ps(_mm512_maskz_loadu_ps(m, rowDst + l), val));
                            }
                        }
                    }
                    continue;
                } else if (totalCols >= 8 && totalCols <= 256) {
                    /* Small 2D grids (e.g., 5x5=25, 4x4=16): flatten all columns into 16-wide AVX-512! */
                    int32_t cO0[256], cO1[256], cO2[256], cO3[256];
                    float cF19[256], cF19m1[256], cF20[256], cF17[256], cF17m1[256], cF18[256];
                    if (xOuter) {
                        int32_t ci = 0;
                        for (int32_t l = 0; l < sizeX; ++l) {
                            const int32_t p0 = xP0[l], p1 = xP1[l], p0n = xP0n[l], p1n = xP1n[l];
                            const float f19 = xFrac[l], f19m1 = xFracM1[l], f20 = xSmooth[l];
                            for (int32_t j = 0; j < sizeZ; ++j, ++ci) {
                                const int32_t kz = zKz[j];
                                cO0[ci] = (p0 + kz) << 2;
                                cO1[ci] = (p0n + kz) << 2;
                                cO2[ci] = (p1 + kz) << 2;
                                cO3[ci] = (p1n + kz) << 2;
                                cF19[ci] = f19; cF19m1[ci] = f19m1; cF20[ci] = f20;
                                cF17[ci] = zFrac[j]; cF17m1[ci] = zFracM1[j]; cF18[ci] = zSmooth[j];
                            }
                        }
                    } else {
                        int32_t ci = 0;
                        for (int32_t j = 0; j < sizeZ; ++j) {
                            const int32_t kz = zKz[j];
                            const float f17 = zFrac[j], f17m1 = zFracM1[j], f18 = zSmooth[j];
                            for (int32_t l = 0; l < sizeX; ++l, ++ci) {
                                cO0[ci] = (xP0[l] + kz) << 2;
                                cO1[ci] = (xP0n[l] + kz) << 2;
                                cO2[ci] = (xP1[l] + kz) << 2;
                                cO3[ci] = (xP1n[l] + kz) << 2;
                                cF19[ci] = xFrac[l]; cF19m1[ci] = xFracM1[l]; cF20[ci] = xSmooth[l];
                                cF17[ci] = f17; cF17m1[ci] = f17m1; cF18[ci] = f18;
                            }
                        }
                    }
                    const __m512 vF22 = _mm512_set1_ps(f22);
                    const __m512 vAmp = _mm512_set1_ps(octAmp);
                    const __m512 vZero = _mm512_setzero_ps();
                    for (int32_t ci = 0; ci < totalCols; ci += 16) {
                        const int32_t rem = totalCols - ci;
                        const __mmask16 m = (rem >= 16) ? (__mmask16) 0xFFFFu : (__mmask16) ((1u << rem) - 1u);
                        __m512i vO0 = _mm512_maskz_loadu_epi32(m, cO0 + ci);
                        __m512i vO1 = _mm512_maskz_loadu_epi32(m, cO1 + ci);
                        __m512i vO2 = _mm512_maskz_loadu_epi32(m, cO2 + ci);
                        __m512i vO3 = _mm512_maskz_loadu_epi32(m, cO3 + ci);
                        __m512 vF19 = _mm512_maskz_loadu_ps(m, cF19 + ci);
                        __m512 vF19m1 = _mm512_maskz_loadu_ps(m, cF19m1 + ci);
                        __m512 vF20 = _mm512_maskz_loadu_ps(m, cF20 + ci);
                        __m512 vF17 = _mm512_maskz_loadu_ps(m, cF17 + ci);
                        __m512 vF17m1 = _mm512_maskz_loadu_ps(m, cF17m1 + ci);
                        __m512 vF18 = _mm512_maskz_loadu_ps(m, cF18 + ci);

                        __m512 v0 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 1, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 3, 4), vF17));
                        __m512 v4 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 5, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO0, g4 + 7, 4), vF17m1));
                        __m512 v1 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 1, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 3, 4), vF17));
                        __m512 v5 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 5, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO1, g4 + 7, 4), vF17m1));
                        __m512 v2 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 2, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 3, 4), vF17));
                        __m512 v6 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 4, 4), vF19), _mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 6, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO2, g4 + 7, 4), vF17m1));
                        __m512 v3 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 2, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 3, 4), vF17));
                        __m512 v7 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 4, 4), vF19m1), _mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 6, 4)), _mm512_mul_ps(_mm512_mask_i32gather_ps(vZero, m, vO3, g4 + 7, 4), vF17m1));

                        __m512 x0 = _mm512_add_ps(v0, _mm512_mul_ps(vF20, _mm512_sub_ps(v1, v0)));
                        __m512 x1 = _mm512_add_ps(v2, _mm512_mul_ps(vF20, _mm512_sub_ps(v3, v2)));
                        __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(vF22, _mm512_sub_ps(x1, x0)));
                        __m512 x2 = _mm512_add_ps(v4, _mm512_mul_ps(vF20, _mm512_sub_ps(v5, v4)));
                        __m512 x3 = _mm512_add_ps(v6, _mm512_mul_ps(vF20, _mm512_sub_ps(v7, v6)));
                        __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(vF22, _mm512_sub_ps(x3, x2)));
                        __m512 val = _mm512_mul_ps(vAmp, _mm512_add_ps(y0, _mm512_mul_ps(vF18, _mm512_sub_ps(y1, y0))));

                        if (o == 0) {
                            _mm512_mask_storeu_ps(colDst + ci, m, _mm512_add_ps(vZero, val));
                        } else {
                            _mm512_mask_storeu_ps(colDst + ci, m, _mm512_add_ps(_mm512_maskz_loadu_ps(m, colDst + ci), val));
                        }
                    }
                    continue;
                }
#elif defined(PILLOW_USE_AVX2)
                if (xOuter && sizeZ >= 8) {
                    const __m256 vF22 = _mm256_set1_ps(f22);
                    const __m256 vAmp = _mm256_set1_ps(octAmp);
                    const __m256 vZero = _mm256_setzero_ps();
                    for (int32_t l = 0; l < sizeX; ++l) {
                        const __m256i vP0 = _mm256_set1_epi32(xP0[l]);
                        const __m256i vP1 = _mm256_set1_epi32(xP1[l]);
                        const __m256i vP0n = _mm256_set1_epi32(xP0n[l]);
                        const __m256i vP1n = _mm256_set1_epi32(xP1n[l]);
                        const __m256 vF19 = _mm256_set1_ps(xFrac[l]);
                        const __m256 vF19m1 = _mm256_set1_ps(xFracM1[l]);
                        const __m256 vF20 = _mm256_set1_ps(xSmooth[l]);
                        float *rowDst = colDst + l * sizeZ;
                        int32_t j = 0;
                        for (; j <= sizeZ - 8; j += 8) {
                            __m256i vKz = _mm256_loadu_si256((const __m256i *) (zKz + j));
                            __m256 vF17 = _mm256_loadu_ps(zFrac + j);
                            __m256 vF17m1 = _mm256_loadu_ps(zFracM1 + j);
                            __m256 vF18 = _mm256_loadu_ps(zSmooth + j);

                            __m256i vO0 = _mm256_slli_epi32(_mm256_add_epi32(vP0, vKz), 2);
                            __m256i vO1 = _mm256_slli_epi32(_mm256_add_epi32(vP0n, vKz), 2);
                            __m256i vO2 = _mm256_slli_epi32(_mm256_add_epi32(vP1, vKz), 2);
                            __m256i vO3 = _mm256_slli_epi32(_mm256_add_epi32(vP1n, vKz), 2);

                            __m256 v0 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4, vO0, 4), vF19), _mm256_i32gather_ps(g4 + 1, vO0, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 3, vO0, 4), vF17));
                            __m256 v4 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4 + 4, vO0, 4), vF19), _mm256_i32gather_ps(g4 + 5, vO0, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 7, vO0, 4), vF17m1));
                            __m256 v1 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4, vO1, 4), vF19m1), _mm256_i32gather_ps(g4 + 1, vO1, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 3, vO1, 4), vF17));
                            __m256 v5 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4 + 4, vO1, 4), vF19m1), _mm256_i32gather_ps(g4 + 5, vO1, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 7, vO1, 4), vF17m1));
                            __m256 v2 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4, vO2, 4), vF19), _mm256_i32gather_ps(g4 + 2, vO2, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 3, vO2, 4), vF17));
                            __m256 v6 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4 + 4, vO2, 4), vF19), _mm256_i32gather_ps(g4 + 6, vO2, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 7, vO2, 4), vF17m1));
                            __m256 v3 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4, vO3, 4), vF19m1), _mm256_i32gather_ps(g4 + 2, vO3, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 3, vO3, 4), vF17));
                            __m256 v7 = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(_mm256_i32gather_ps(g4 + 4, vO3, 4), vF19m1), _mm256_i32gather_ps(g4 + 6, vO3, 4)), _mm256_mul_ps(_mm256_i32gather_ps(g4 + 7, vO3, 4), vF17m1));

                            __m256 x0 = _mm256_add_ps(v0, _mm256_mul_ps(vF20, _mm256_sub_ps(v1, v0)));
                            __m256 x1 = _mm256_add_ps(v2, _mm256_mul_ps(vF20, _mm256_sub_ps(v3, v2)));
                            __m256 y0 = _mm256_add_ps(x0, _mm256_mul_ps(vF22, _mm256_sub_ps(x1, x0)));
                            __m256 x2 = _mm256_add_ps(v4, _mm256_mul_ps(vF20, _mm256_sub_ps(v5, v4)));
                            __m256 x3 = _mm256_add_ps(v6, _mm256_mul_ps(vF20, _mm256_sub_ps(v7, v6)));
                            __m256 y1 = _mm256_add_ps(x2, _mm256_mul_ps(vF22, _mm256_sub_ps(x3, x2)));
                            __m256 val = _mm256_mul_ps(vAmp, _mm256_add_ps(y0, _mm256_mul_ps(vF18, _mm256_sub_ps(y1, y0))));

                            if (o == 0) {
                                _mm256_storeu_ps(rowDst + j, _mm256_add_ps(vZero, val));
                            } else {
                                _mm256_storeu_ps(rowDst + j, _mm256_add_ps(_mm256_loadu_ps(rowDst + j), val));
                            }
                        }
                        for (; j < sizeZ; ++j) {
                            int32_t kz = zKz[j];
                            float f17 = zFrac[j], f17m1 = zFracM1[j], f18 = zSmooth[j];
                            float f19 = xFrac[l], f19m1 = xFracM1[l], f20 = xSmooth[l];
                            int32_t o0 = (xP0[l] + kz) << 2, o2 = (xP1[l] + kz) << 2;
                            int32_t o1 = (xP0n[l] + kz) << 2, o3 = (xP1n[l] + kz) << 2;
                            float v0 = (g4[o0] * f19 + g4[o0 + 1]) + g4[o0 + 3] * f17;
                            float v4 = (g4[o0 + 4] * f19 + g4[o0 + 5]) + g4[o0 + 7] * f17m1;
                            float v1 = (g4[o1] * f19m1 + g4[o1 + 1]) + g4[o1 + 3] * f17;
                            float v5 = (g4[o1 + 4] * f19m1 + g4[o1 + 5]) + g4[o1 + 7] * f17m1;
                            float v2 = (g4[o2] * f19 + g4[o2 + 2]) + g4[o2 + 3] * f17;
                            float v6 = (g4[o2 + 4] * f19 + g4[o2 + 6]) + g4[o2 + 7] * f17m1;
                            float v3 = (g4[o3] * f19m1 + g4[o3 + 2]) + g4[o3 + 3] * f17;
                            float v7 = (g4[o3 + 4] * f19m1 + g4[o3 + 6]) + g4[o3 + 7] * f17m1;
                            float x0 = v0 + f20 * (v1 - v0), x1 = v2 + f20 * (v3 - v2), y0 = x0 + f22 * (x1 - x0);
                            float x2 = v4 + f20 * (v5 - v4), x3 = v6 + f20 * (v7 - v6), y1 = x2 + f22 * (x3 - x2);
                            float val = octAmp * (y0 + f18 * (y1 - y0));
                            rowDst[j] = (o == 0) ? (0.0f + val) : (rowDst[j] + val);
                        }
                    }
                    continue;
                }
#endif
                for (int32_t j = 0; j < sizeZ; ++j) {
                    const int32_t kz = zKz[j];
                    const float f17 = zFrac[j];
                    const float f17m1 = zFracM1[j];
                    const float f18 = zSmooth[j];
                    for (int32_t l = 0; l < sizeX; ++l) {
                        const float f19 = xFrac[l];
                        const float f19m1 = xFracM1[l];
                        const float f20 = xSmooth[l];

                        int32_t o0 = (xP0[l] + kz) << 2;
                        int32_t o2 = (xP1[l] + kz) << 2;
                        int32_t o1 = (xP0n[l] + kz) << 2;
                        int32_t o3 = (xP1n[l] + kz) << 2;

                        float v0 = (g4[o0] * f19 + g4[o0 + 1]) + g4[o0 + 3] * f17;
                        float v4 = (g4[o0 + 4] * f19 + g4[o0 + 5]) + g4[o0 + 7] * f17m1;
                        float v1 = (g4[o1] * f19m1 + g4[o1 + 1]) + g4[o1 + 3] * f17;
                        float v5 = (g4[o1 + 4] * f19m1 + g4[o1 + 5]) + g4[o1 + 7] * f17m1;
                        float v2 = (g4[o2] * f19 + g4[o2 + 2]) + g4[o2 + 3] * f17;
                        float v6 = (g4[o2 + 4] * f19 + g4[o2 + 6]) + g4[o2 + 7] * f17m1;
                        float v3 = (g4[o3] * f19m1 + g4[o3 + 2]) + g4[o3 + 3] * f17;
                        float v7 = (g4[o3 + 4] * f19m1 + g4[o3 + 6]) + g4[o3 + 7] * f17m1;

                        float x0 = v0 + f20 * (v1 - v0);
                        float x1 = v2 + f20 * (v3 - v2);
                        float y0 = x0 + f22 * (x1 - x0);
                        float x2 = v4 + f20 * (v5 - v4);
                        float x3 = v6 + f20 * (v7 - v6);
                        float y1 = x2 + f22 * (x3 - x2);
                        float val = octAmp * (y0 + f18 * (y1 - y0));

                        int32_t cIdx = xOuter ? (l * sizeZ + j) : (j * sizeX + l);
                        if (o == 0) {
                            colDst[cIdx] = 0.0f + val;
                        } else {
                            colDst[cIdx] = colDst[cIdx] + val;
                        }
                    }
                }
            }
            if (sizeY > 1) {
                for (int32_t cIdx = 0; cIdx < totalCols; ++cIdx) {
                    float zval = colDst[cIdx];
                    float *dst = raw + cIdx * sizeY;
                    int32_t t = 0;
#if defined(PILLOW_USE_AVX512)
                    __m512 vVal512 = _mm512_set1_ps(zval);
                    for (; t <= sizeY - 16; t += 16) {
                        _mm512_storeu_ps(dst + t, vVal512);
                    }
#endif
#if defined(PILLOW_USE_AVX2)
                    __m256 vVal = _mm256_set1_ps(zval);
                    for (; t <= sizeY - 8; t += 8) {
                        _mm256_storeu_ps(dst + t, vVal);
                    }
#elif defined(PILLOW_USE_NEON)
                    float32x4_t vVal = vdupq_n_f32(zval);
                    for (; t <= sizeY - 4; t += 4) {
                        vst1q_f32(dst + t, vVal);
                    }
#elif defined(PILLOW_USE_SSE2)
                    __m128 vVal = _mm_set1_ps(zval);
                    for (; t <= sizeY - 4; t += 4) {
                        _mm_storeu_ps(dst + t, vVal);
                    }
#endif
                    for (; t < sizeY; ++t) {
                        dst[t] = zval;
                    }
                }
            }
            return;
        }
        for (int32_t o = 0; o < octCount; ++o) {
            const PillowPerlinOctave *oct = &desc->octaves[o];
            const double octXzScale = xzScale * oct->freq;
            const float octAmp = amplitude * oct->amp;
            const double ox = oct->offsetX;
            const double oz = oct->offsetZ;
            const float f22 = oct->y0Smooth;
            const int32_t *tp0 = oct->p0;
            const int32_t *tp1 = oct->p1;
            const float *g4 = oct->g4;
            const int32_t directStore = (o == 0 && zeroFirst != 0);

            for (int32_t l = 0; l < sizeX; ++l) {
                double d3 = PILLOW_FN(wrap_coord)((double) (minBX + l * stepBX) * octXzScale) + ox;
                int32_t i1 = PILLOW_FN(java_floor_int)(d3);
                float f19 = (float) (d3 - (double) i1);
                xPerm0[l] = i1 & 255;
                xFrac[l] = f19;
                xSmooth[l] = PILLOW_FN(smoothstep_f)(f19);
            }
            for (int32_t j = 0; j < sizeZ; ++j) {
                double d2 = PILLOW_FN(wrap_coord)((double) (minBZ + j * stepBZ) * octXzScale) + oz;
                int32_t k = PILLOW_FN(java_floor_int)(d2);
                float f17 = (float) (d2 - (double) k);
                float f17m1 = f17 - 1.0f;
                float f18 = PILLOW_FN(smoothstep_f)(f17);
                int32_t kz = k & 255;

                for (int32_t l = 0; l < sizeX; ++l) {
                    int32_t xm = xPerm0[l];
                    float f19 = xFrac[l];
                    float f19m1 = f19 - 1.0f;
                    float f20 = xSmooth[l];

                    int32_t o0 = ((tp0[xm] & 255) + kz) << 2;
                    int32_t o2 = ((tp1[xm] & 255) + kz) << 2;
                    int32_t o1 = ((tp0[xm + 1] & 255) + kz) << 2;
                    int32_t o3 = ((tp1[xm + 1] & 255) + kz) << 2;

                    float v0 = (g4[o0] * f19 + g4[o0 + 1]) + g4[o0 + 3] * f17;
                    float v4 = (g4[o0 + 4] * f19 + g4[o0 + 5]) + g4[o0 + 7] * f17m1;
                    float v1 = (g4[o1] * f19m1 + g4[o1 + 1]) + g4[o1 + 3] * f17;
                    float v5 = (g4[o1 + 4] * f19m1 + g4[o1 + 5]) + g4[o1 + 7] * f17m1;
                    float v2 = (g4[o2] * f19 + g4[o2 + 2]) + g4[o2 + 3] * f17;
                    float v6 = (g4[o2 + 4] * f19 + g4[o2 + 6]) + g4[o2 + 7] * f17m1;
                    float v3 = (g4[o3] * f19m1 + g4[o3 + 2]) + g4[o3 + 3] * f17;
                    float v7 = (g4[o3 + 4] * f19m1 + g4[o3 + 6]) + g4[o3 + 7] * f17m1;

                    float x0 = v0 + f20 * (v1 - v0);
                    float x1 = v2 + f20 * (v3 - v2);
                    float y0 = x0 + f22 * (x1 - x0);
                    float x2 = v4 + f20 * (v5 - v4);
                    float x3 = v6 + f20 * (v7 - v6);
                    float y1 = x2 + f22 * (x3 - x2);
                    float val = octAmp * (y0 + f18 * (y1 - y0));

                    int32_t colBase = (xOuter ? (l * sizeZ + j) : (j * sizeX + l)) * sizeY;
                    if (directStore) {
                        float zval = 0.0f + val;
                        if (sizeY == 1) {
                            raw[colBase] = zval;
                        } else {
                            int32_t t = 0;
#if defined(PILLOW_USE_AVX512)
                            __m512 vVal512 = _mm512_set1_ps(zval);
                            for (; t <= sizeY - 16; t += 16) {
                                _mm512_storeu_ps(raw + colBase + t, vVal512);
                            }
#endif
#if defined(PILLOW_USE_AVX2)
                            __m256 vVal = _mm256_set1_ps(zval);
                            for (; t <= sizeY - 8; t += 8) {
                                _mm256_storeu_ps(raw + colBase + t, vVal);
                            }
#elif defined(PILLOW_USE_NEON)
                            float32x4_t vVal = vdupq_n_f32(zval);
                            for (; t <= sizeY - 4; t += 4) {
                                vst1q_f32(raw + colBase + t, vVal);
                            }
#elif defined(PILLOW_USE_SSE2)
                            __m128 vVal = _mm_set1_ps(zval);
                            for (; t <= sizeY - 4; t += 4) {
                                _mm_storeu_ps(raw + colBase + t, vVal);
                            }
#endif
                            for (; t < sizeY; ++t) {
                                raw[colBase + t] = zval;
                            }
                        }
                    } else if (sizeY == 1) {
                        raw[colBase] = raw[colBase] + val;
                    } else {
                        int32_t t = 0;
#if defined(PILLOW_USE_AVX512)
                        __m512 vVal512 = _mm512_set1_ps(val);
                        for (; t <= sizeY - 16; t += 16) {
                            __m512 cur = _mm512_loadu_ps(raw + colBase + t);
                            _mm512_storeu_ps(raw + colBase + t, _mm512_add_ps(cur, vVal512));
                        }
#endif
#if defined(PILLOW_USE_AVX2)
                        __m256 vVal = _mm256_set1_ps(val);
                        for (; t <= sizeY - 8; t += 8) {
                            __m256 cur = _mm256_loadu_ps(raw + colBase + t);
                            _mm256_storeu_ps(raw + colBase + t, _mm256_add_ps(cur, vVal));
                        }
#elif defined(PILLOW_USE_NEON)
                        float32x4_t vVal = vdupq_n_f32(val);
                        for (; t <= sizeY - 4; t += 4) {
                            float32x4_t cur = vld1q_f32(raw + colBase + t);
                            vst1q_f32(raw + colBase + t, vaddq_f32(cur, vVal));
                        }
#elif defined(PILLOW_USE_SSE2)
                        __m128 vVal = _mm_set1_ps(val);
                        for (; t <= sizeY - 4; t += 4) {
                            __m128 cur = _mm_loadu_ps(raw + colBase + t);
                            _mm_storeu_ps(raw + colBase + t, _mm_add_ps(cur, vVal));
                        }
#endif
                        for (; t < sizeY; ++t) {
                            raw[colBase + t] = raw[colBase + t] + val;
                        }
                    }
                }
            }
        }
        return;
    }

    float yFrac[512], ySmooth[512];
    int32_t runYFloor[512], runEnd[512];

    for (int32_t o = 0; o < octCount; ++o) {
        const PillowPerlinOctave *oct = &desc->octaves[o];
        const double octXzScale = xzScale * oct->freq;
        const double octYScale = yScale * oct->freq;
        const float octAmp = amplitude * oct->amp;
        const int32_t *p = oct->perm512;
        const double fudge = oct->fudgeYScale;

        for (int32_t l = 0; l < sizeX; ++l) {
            int32_t bx = (int32_t) ((uint32_t) minBX + (uint32_t) l * (uint32_t) stepBX);
            double d3 = PILLOW_FN(wrap_coord)((double) bx * octXzScale) + oct->offsetX;
            int32_t i1 = PILLOW_FN(java_floor_int)(d3);
            float f19 = (float) (d3 - (double) i1);
            int32_t xm = i1 & 255;
            xPerm0[l] = p[xm];
            xPerm1[l] = p[xm + 1];
            xFrac[l] = f19;
            xSmooth[l] = PILLOW_FN(smoothstep_f)(f19);
        }

        int32_t runCount = 0;
        int32_t prevFloor = INT32_MIN;
        if (fudge != 0.0) {
            for (int32_t i2 = 0; i2 < sizeY; ++i2) {
                int32_t by = (int32_t) ((uint32_t) minBY + (uint32_t) i2 * (uint32_t) stepBY);
                double d4 = (double) by * octYScale;
                double d5 = PILLOW_FN(wrap_coord)(d4) + oct->offsetY;
                int32_t j2 = PILLOW_FN(java_floor_int)(d5);
                double d6 = d5 - (double) j2;
                ySmooth[i2] = PILLOW_FN(smoothstep_f)((float) d6);
                yFrac[i2] = (float) (d6 - PILLOW_FN(compute_fudge_y)(d4, d6, fudge));
                if (j2 != prevFloor) {
                    if (runCount > 0) {
                        runEnd[runCount - 1] = i2;
                    }
                    runYFloor[runCount++] = j2 & 255;
                    prevFloor = j2;
                }
            }
        } else {
            for (int32_t i2 = 0; i2 < sizeY; ++i2) {
                int32_t by = (int32_t) ((uint32_t) minBY + (uint32_t) i2 * (uint32_t) stepBY);
                double d4 = PILLOW_FN(wrap_coord)((double) by * octYScale) + oct->offsetY;
                int32_t j2 = PILLOW_FN(java_floor_int)(d4);
                float f21 = (float) (d4 - (double) j2);
                yFrac[i2] = f21;
                ySmooth[i2] = PILLOW_FN(smoothstep_f)(f21);
                if (j2 != prevFloor) {
                    if (runCount > 0) {
                        runEnd[runCount - 1] = i2;
                    }
                    runYFloor[runCount++] = j2 & 255;
                    prevFloor = j2;
                }
            }
        }
        if (runCount > 0) {
            runEnd[runCount - 1] = sizeY;
        }

        for (int32_t j = 0; j < sizeZ; ++j) {
            int32_t bz = (int32_t) ((uint32_t) minBZ + (uint32_t) j * (uint32_t) stepBZ);
            double d2 = PILLOW_FN(wrap_coord)((double) bz * octXzScale) + oct->offsetZ;
            int32_t k = PILLOW_FN(java_floor_int)(d2);
            float f17 = (float) (d2 - (double) k);
            zFloor[j] = k & 255;
            zFrac[j] = f17;
            zSmooth[j] = PILLOW_FN(smoothstep_f)(f17);
        }

        PILLOW_FN(pillow_perlin_volume_3d_impl)(
                raw, p, oct->permGx, oct->permGy, oct->permGz,
                xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFrac, ySmooth,
                runYFloor, runEnd, sizeX, sizeY, sizeZ, runCount, octAmp, xOuter,
                (o == 0 && zeroFirst != 0),
                (desc->flags & PILLOW_NOISE_FLAG_STD_GRAD) != 0,
                oct->permPair);
    }
}

static void PILLOW_FN(pillow_eval_smeared_stack_masked_internal)(
        float *raw,
        const PillowNoiseStackDesc *desc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t minActiveY, int32_t maxActiveY, int32_t strictlyAscending,
        int32_t xOuter, int32_t zeroFirst) {
    const int32_t octCount = desc->octaveCount;
    const int32_t stdGrad = (desc->flags & PILLOW_NOISE_FLAG_STD_GRAD) != 0;
    int32_t xPerm0[64], xPerm1[64], zFloor[64], yFloorArr[512];
    float xFrac[64], xSmooth[64], zFrac[64], zSmooth[64], yFrac[512], ySmooth[512];

    for (int32_t o = 0; o < octCount; ++o) {
        const PillowPerlinOctave *oct = &desc->octaves[o];
        const double octXzScale = xzScale * oct->freq;
        const double octYScale = yScale * oct->freq;
        const float octAmp = amplitude * oct->amp;
        const int32_t *p = oct->perm512;
        const double fudge = oct->fudgeYScale;

        for (int32_t l = 0; l < sizeX; ++l) {
            int32_t bx = (int32_t) ((uint32_t) minBX + (uint32_t) l * (uint32_t) stepBX);
            double d3 = PILLOW_FN(wrap_coord)((double) bx * octXzScale) + oct->offsetX;
            int32_t i1 = PILLOW_FN(java_floor_int)(d3);
            float f19 = (float) (d3 - (double) i1);
            int32_t xm = i1 & 255;
            xPerm0[l] = p[xm];
            xPerm1[l] = p[xm + 1];
            xFrac[l] = f19;
            xSmooth[l] = PILLOW_FN(smoothstep_f)(f19);
        }

        if (fudge != 0.0) {
            for (int32_t i2 = minActiveY; i2 <= maxActiveY; ++i2) {
                int32_t by = (int32_t) ((uint32_t) minBY + (uint32_t) i2 * (uint32_t) stepBY);
                double d4 = (double) by * octYScale;
                double d5 = PILLOW_FN(wrap_coord)(d4) + oct->offsetY;
                int32_t j2 = PILLOW_FN(java_floor_int)(d5);
                double d6 = d5 - (double) j2;
                yFloorArr[i2] = j2 & 255;
                ySmooth[i2] = PILLOW_FN(smoothstep_f)((float) d6);
                yFrac[i2] = (float) (d6 - PILLOW_FN(compute_fudge_y)(d4, d6, fudge));
            }
        } else {
            for (int32_t i2 = minActiveY; i2 <= maxActiveY; ++i2) {
                int32_t by = (int32_t) ((uint32_t) minBY + (uint32_t) i2 * (uint32_t) stepBY);
                double d4 = PILLOW_FN(wrap_coord)((double) by * octYScale) + oct->offsetY;
                int32_t j2 = PILLOW_FN(java_floor_int)(d4);
                float f21 = (float) (d4 - (double) j2);
                yFloorArr[i2] = j2 & 255;
                yFrac[i2] = f21;
                ySmooth[i2] = PILLOW_FN(smoothstep_f)(f21);
            }
        }

        for (int32_t j = 0; j < sizeZ; ++j) {
            int32_t bz = (int32_t) ((uint32_t) minBZ + (uint32_t) j * (uint32_t) stepBZ);
            double d2 = PILLOW_FN(wrap_coord)((double) bz * octXzScale) + oct->offsetZ;
            int32_t k = PILLOW_FN(java_floor_int)(d2);
            float f17 = (float) (d2 - (double) k);
            zFloor[j] = k & 255;
            zFrac[j] = f17;
            zSmooth[j] = PILLOW_FN(smoothstep_f)(f17);
        }

        PILLOW_FN(pillow_smeared_masked_impl)(
                raw, p, oct->permGx, oct->permGy, oct->permGz,
                xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFloorArr, yFrac, ySmooth,
                colActiveCount, colActiveY, sizeX, sizeY, sizeZ, octAmp, xOuter,
                (o == 0 && zeroFirst != 0),
                stdGrad,
                strictlyAscending,
                oct->permPair);
    }
}

void PILLOW_FN(pillow_noise_stack_volume_masked)(
        float *raw,
        const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t xOuter, int32_t zeroFirst) {
    if (!raw || !stackDesc || !colActiveCount || !colActiveY || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;
    if (sizeX > 64 || sizeZ > 64 || sizeY > 512) return;
    const PillowNoiseStackDesc *desc = (const PillowNoiseStackDesc *) stackDesc;
    const int32_t octCount = desc->octaveCount;
    if (octCount <= 0 || octCount > PILLOW_MAX_NOISE_STACK_OCTAVES) return;
    int64_t vol = (int64_t) sizeX * (int64_t) sizeY * (int64_t) sizeZ;
    if (vol * (int64_t) octCount > PILLOW_MAX_CRITICAL_NOISE_STACK_WORK) return;
    if (zeroFirst) {
        memset(raw, 0, (size_t) vol * sizeof(float));
    }

    int32_t minActiveY = sizeY;
    int32_t maxActiveY = -1;
    int32_t strictlyAscending = 1;
    const int32_t totalCols = sizeX * sizeZ;
    for (int32_t col = 0; col < totalCols; ++col) {
        int32_t cnt = colActiveCount[col];
        if (cnt <= 0) continue;
        if (cnt > sizeY) cnt = sizeY;
        const int32_t *colY = colActiveY + col * sizeY;
        int32_t prev = -1;
        for (int32_t a = 0; a < cnt; ++a) {
            int32_t y = colY[a];
            if ((uint32_t) y >= (uint32_t) sizeY) return;
            if (y <= prev) {
                strictlyAscending = 0;
                minActiveY = 0;
                maxActiveY = sizeY - 1;
                goto active_bounds_done;
            }
            if (y < minActiveY) minActiveY = y;
            if (y > maxActiveY) maxActiveY = y;
            prev = y;
        }
    }
active_bounds_done:
    if (minActiveY > maxActiveY) return;

    PILLOW_FN(pillow_eval_smeared_stack_masked_internal)(
            raw, desc, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
            xzScale, yScale, amplitude, colActiveCount, colActiveY,
            minActiveY, maxActiveY, strictlyAscending, xOuter, zeroFirst);
}

/*
 * Wave 10B: Fused OldBlendedNoise (LerpFunction(alpha, SmearedPerlin first, SmearedPerlin second)).
 * Single FFM downcall, zero Java ActiveMask.populate(), zero ScopedDensityBuffers, L1D-hot stack b1/b2.
 */
int32_t PILLOW_FN(pillow_lerp_smeared_stacks)(
        float *alphaOut,
        const void *firstDescPtr,
        const void *secondDescPtr,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        int32_t xOuter) {
    if (!alphaOut || !firstDescPtr || !secondDescPtr || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return -1;
    if (sizeX > 64 || sizeZ > 64 || sizeY > 512) return -1;
    const int32_t cols = sizeX * sizeZ;
    const int64_t vol64 = (int64_t) cols * (int64_t) sizeY;
    if (vol64 <= 0 || vol64 > 2048 || cols > 256) return -1;
    const int32_t total = (int32_t) vol64;
    const PillowNoiseStackDesc *d1 = (const PillowNoiseStackDesc *) firstDescPtr;
    const PillowNoiseStackDesc *d2 = (const PillowNoiseStackDesc *) secondDescPtr;
    if (d1->octaveCount <= 0 || d1->octaveCount > PILLOW_MAX_NOISE_STACK_OCTAVES
            || d2->octaveCount <= 0 || d2->octaveCount > PILLOW_MAX_NOISE_STACK_OCTAVES) return -1;

    int32_t cnt1[256], cnt2[256];
    int32_t y1[2048], y2[2048];
    int32_t minY1 = sizeY, maxY1 = -1;
    int32_t minY2 = sizeY, maxY2 = -1;
    int32_t tot1 = 0, tot2 = 0;

    for (int32_t c = 0; c < cols; ++c) {
        const int32_t base = c * sizeY;
        int32_t n1 = 0, n2 = 0;
        for (int32_t y = 0; y < sizeY; ++y) {
            float a = alphaOut[base + y];
            if (a != 1.0f) {
                y1[base + n1++] = y;
                if (y < minY1) minY1 = y;
                if (y > maxY1) maxY1 = y;
            }
            if (a != 0.0f) {
                y2[base + n2++] = y;
                if (y < minY2) minY2 = y;
                if (y > maxY2) maxY2 = y;
            }
        }
        cnt1[c] = n1;
        cnt2[c] = n2;
        tot1 += n1;
        tot2 += n2;
    }

    if (tot2 == 0) {
        PILLOW_FN(pillow_noise_stack_volume)(
                alphaOut, firstDescPtr, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, xOuter, 1);
        return 0;
    }
    if (tot1 == 0) {
        PILLOW_FN(pillow_noise_stack_volume)(
                alphaOut, secondDescPtr, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, xOuter, 1);
        return 0;
    }

    _Alignas(64) float b1[2048];
    _Alignas(64) float b2[2048];
    if (tot1 == total) {
        PILLOW_FN(pillow_noise_stack_volume)(
                b1, firstDescPtr, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, xOuter, 1);
    } else {
        PILLOW_FN(pillow_eval_smeared_stack_masked_internal)(
                b1, d1, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, cnt1, y1, minY1, maxY1, 1, xOuter, 1);
    }
    if (tot2 == total) {
        PILLOW_FN(pillow_noise_stack_volume)(
                b2, secondDescPtr, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, xOuter, 1);
    } else {
        PILLOW_FN(pillow_eval_smeared_stack_masked_internal)(
                b2, d2, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, cnt2, y2, minY2, maxY2, 1, xOuter, 1);
    }

    int32_t i = 0;
#if defined(PILLOW_USE_AVX512)
    const __m512 vZero = _mm512_setzero_ps();
    const __m512 vOne = _mm512_set1_ps(1.0f);
    for (; i <= total - 16; i += 16) {
        __m512 va = _mm512_loadu_ps(alphaOut + i);
        __m512 v1 = _mm512_load_ps(b1 + i);
        __m512 v2 = _mm512_load_ps(b2 + i);
        __mmask16 k0 = _mm512_cmp_ps_mask(va, vZero, _CMP_EQ_OQ);
        __mmask16 k1 = _mm512_cmp_ps_mask(va, vOne, _CMP_EQ_OQ);
        __m512 vLerp = _mm512_add_ps(v1, _mm512_mul_ps(va, _mm512_sub_ps(v2, v1)));
        __m512 vRes = _mm512_mask_mov_ps(_mm512_mask_mov_ps(vLerp, k0, v1), k1, v2);
        _mm512_storeu_ps(alphaOut + i, vRes);
    }
#elif defined(PILLOW_USE_AVX2)
    const __m256 vZero = _mm256_setzero_ps();
    const __m256 vOne = _mm256_set1_ps(1.0f);
    for (; i <= total - 8; i += 8) {
        __m256 va = _mm256_loadu_ps(alphaOut + i);
        __m256 v1 = _mm256_load_ps(b1 + i);
        __m256 v2 = _mm256_load_ps(b2 + i);
        __m256 k0 = _mm256_cmp_ps(va, vZero, _CMP_EQ_OQ);
        __m256 k1 = _mm256_cmp_ps(va, vOne, _CMP_EQ_OQ);
        __m256 vLerp = _mm256_add_ps(v1, _mm256_mul_ps(va, _mm256_sub_ps(v2, v1)));
        __m256 vRes = _mm256_blendv_ps(_mm256_blendv_ps(vLerp, v1, k0), v2, k1);
        _mm256_storeu_ps(alphaOut + i, vRes);
    }
#endif
    for (; i < total; ++i) {
        float a = alphaOut[i];
        if (a == 0.0f) {
            alphaOut[i] = b1[i];
        } else if (a == 1.0f) {
            alphaOut[i] = b2[i];
        } else {
            alphaOut[i] = b1[i] + a * (b2[i] - b1[i]);
        }
    }
    return 0;
}

void PILLOW_FN(pillow_noise_stack_shifted_y0)(
        const double *xs,
        const double *zs,
        float *out,
        int32_t count,
        const void *stackDesc) {
    if (!xs || !zs || !out || !stackDesc || count <= 0) return;
    const PillowNoiseStackDesc *desc = (const PillowNoiseStackDesc *) stackDesc;
    const int32_t octCount = desc->octaveCount;
    if (octCount <= 0 || octCount > PILLOW_MAX_NOISE_STACK_OCTAVES) return;
    if ((int64_t) count * (int64_t) octCount > PILLOW_MAX_CRITICAL_SHIFTED_WORK) return;
#if defined(PILLOW_USE_AVX512)
    /* Wave 17D: 100% register-direct 16-wide AVX-512 stdGrad shifted Y=0 kernel
     * (zero stack arrays, zero g4 loads, direct store on octave 0, masked tail for all counts >= 1). */
    if ((desc->flags & PILLOW_NOISE_FLAG_STD_GRAD) != 0) {
        static const float PILLOW_SH_SGX[16] = { 1.0f,-1.0f, 1.0f,-1.0f, 1.0f,-1.0f, 1.0f,-1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f,-1.0f, 0.0f };
        static const float PILLOW_SH_SGY[16] = { 1.0f, 1.0f,-1.0f,-1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f,-1.0f, 1.0f,-1.0f, 1.0f,-1.0f, 1.0f,-1.0f };
        static const float PILLOW_SH_SGZ[16] = { 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 1.0f,-1.0f,-1.0f, 1.0f, 1.0f,-1.0f,-1.0f, 0.0f, 1.0f, 0.0f,-1.0f };
        const __m512 vGx16 = _mm512_loadu_ps(PILLOW_SH_SGX);
        const __m512 vGy16 = _mm512_loadu_ps(PILLOW_SH_SGY);
        const __m512 vGz16 = _mm512_loadu_ps(PILLOW_SH_SGZ);
        const __m512 vOneF = _mm512_set1_ps(1.0f);
        const __m512 v6 = _mm512_set1_ps(6.0f);
        const __m512 v15 = _mm512_set1_ps(15.0f);
        const __m512 v10 = _mm512_set1_ps(10.0f);
        const __m512i v255 = _mm512_set1_epi32(255);
        const __m512i vOneI = _mm512_set1_epi32(1);
        const __m512i vZeroI = _mm512_setzero_si512();
        const __m512d vWrapLo = _mm512_set1_pd(-0x1.fffffffffffffp+23);
        const __m512d vWrapHi = _mm512_set1_pd(0x1.fffffffffffffp+23);
        const __m512d vFloorLo = _mm512_set1_pd(-2147483648.0);
        const __m512d vFloorHi = _mm512_set1_pd(2147483647.0);

        for (int32_t o = 0; o < octCount; ++o) {
            const PillowPerlinOctave *oct = &desc->octaves[o];
            const double freq = oct->freq;
            const double ox = oct->offsetX;
            const double oz = oct->offsetZ;
            const int32_t y0Fl = PILLOW_FN(java_floor_int)(oct->offsetY);
            const float y0Frac = (float) (oct->offsetY - (double) y0Fl);
            const float y0FracM1 = y0Frac - 1.0f;
            const __m512 vGyY0 = _mm512_mul_ps(vGy16, _mm512_set1_ps(y0Frac));
            const __m512 vGyY0m1 = _mm512_mul_ps(vGy16, _mm512_set1_ps(y0FracM1));
            const __m512 vy0s = _mm512_set1_ps(oct->y0Smooth);
            const __m512 vamp = _mm512_set1_ps(oct->amp);
            const __m512d vFreq = _mm512_set1_pd(freq);
            const __m512d vOffX = _mm512_set1_pd(ox);
            const __m512d vOffZ = _mm512_set1_pd(oz);
            const int32_t *p0 = oct->p0;
            const int32_t *p1 = oct->p1;
            const uint32_t *permPair = oct->permPair;
            const int32_t directStore = (o == 0);

            for (int32_t n = 0; n < count; n += 16) {
                const int32_t rem = count - n;
                const int32_t laneCount = rem < 16 ? rem : 16;
                const __mmask16 kMask = (rem >= 16) ? (__mmask16) 0xFFFFu : (__mmask16) ((1u << rem) - 1u);
                const __mmask8 kLo = (laneCount >= 8) ? (__mmask8) 0xFFu : (__mmask8) ((1u << laneCount) - 1u);
                const __mmask8 kHi = (laneCount > 8) ? (__mmask8) ((1u << (laneCount - 8)) - 1u) : (__mmask8) 0u;

                __m512d xLo = (laneCount >= 8) ? _mm512_loadu_pd(xs + n) : _mm512_maskz_loadu_pd(kLo, xs + n);
                __m512d zLo = (laneCount >= 8) ? _mm512_loadu_pd(zs + n) : _mm512_maskz_loadu_pd(kLo, zs + n);
                __m512d xHi = (laneCount >= 16) ? _mm512_loadu_pd(xs + n + 8)
                        : (kHi ? _mm512_maskz_loadu_pd(kHi, xs + n + 8) : _mm512_setzero_pd());
                __m512d zHi = (laneCount >= 16) ? _mm512_loadu_pd(zs + n + 8)
                        : (kHi ? _mm512_maskz_loadu_pd(kHi, zs + n + 8) : _mm512_setzero_pd());

                __m512d sxLo = _mm512_mul_pd(xLo, vFreq);
                __m512d szLo = _mm512_mul_pd(zLo, vFreq);
                __m512d sxHi = _mm512_mul_pd(xHi, vFreq);
                __m512d szHi = _mm512_mul_pd(zHi, vFreq);

                __mmask8 okXLo = _mm512_cmp_pd_mask(sxLo, vWrapLo, _CMP_GE_OQ) & _mm512_cmp_pd_mask(sxLo, vWrapHi, _CMP_LT_OQ);
                __mmask8 okZLo = _mm512_cmp_pd_mask(szLo, vWrapLo, _CMP_GE_OQ) & _mm512_cmp_pd_mask(szLo, vWrapHi, _CMP_LT_OQ);
                __mmask8 okXHi = _mm512_cmp_pd_mask(sxHi, vWrapLo, _CMP_GE_OQ) & _mm512_cmp_pd_mask(sxHi, vWrapHi, _CMP_LT_OQ);
                __mmask8 okZHi = _mm512_cmp_pd_mask(szHi, vWrapLo, _CMP_GE_OQ) & _mm512_cmp_pd_mask(szHi, vWrapHi, _CMP_LT_OQ);

                __m512d d3Lo = _mm512_add_pd(sxLo, vOffX);
                __m512d d5Lo = _mm512_add_pd(szLo, vOffZ);
                __m512d d3Hi = _mm512_add_pd(sxHi, vOffX);
                __m512d d5Hi = _mm512_add_pd(szHi, vOffZ);

                __mmask8 flOkXLo = _mm512_cmp_pd_mask(d3Lo, vFloorLo, _CMP_GT_OQ) & _mm512_cmp_pd_mask(d3Lo, vFloorHi, _CMP_LT_OQ);
                __mmask8 flOkZLo = _mm512_cmp_pd_mask(d5Lo, vFloorLo, _CMP_GT_OQ) & _mm512_cmp_pd_mask(d5Lo, vFloorHi, _CMP_LT_OQ);
                __mmask8 flOkXHi = _mm512_cmp_pd_mask(d3Hi, vFloorLo, _CMP_GT_OQ) & _mm512_cmp_pd_mask(d3Hi, vFloorHi, _CMP_LT_OQ);
                __mmask8 flOkZHi = _mm512_cmp_pd_mask(d5Hi, vFloorLo, _CMP_GT_OQ) & _mm512_cmp_pd_mask(d5Hi, vFloorHi, _CMP_LT_OQ);

                if (((okXLo & okZLo & flOkXLo & flOkZLo) & kLo) != kLo
                        || ((okXHi & okZHi & flOkXHi & flOkZHi) & kHi) != kHi) {
                    if (directStore) {
                        for (int32_t k = 0; k < laneCount; ++k) out[n + k] = 0.0f;
                    }
                    PILLOW_FN(pillow_perlin_shifted_y0)(
                            xs + n, zs + n, out + n, laneCount,
                            freq, oct->amp, ox, oz, oct->y0Smooth, p0, p1, oct->g4);
                    continue;
                }

                __m512d flXLo = _mm512_roundscale_pd(d3Lo, _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC);
                __m512d flZLo = _mm512_roundscale_pd(d5Lo, _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC);
                __m512d flXHi = _mm512_roundscale_pd(d3Hi, _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC);
                __m512d flZHi = _mm512_roundscale_pd(d5Hi, _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC);

                __m256i iiLo = _mm512_cvttpd_epi32(flXLo);
                __m256i ikLo = _mm512_cvttpd_epi32(flZLo);
                __m256i iiHi = _mm512_cvttpd_epi32(flXHi);
                __m256i ikHi = _mm512_cvttpd_epi32(flZHi);

                __m512i vXm = _mm512_and_si512(_mm512_inserti64x4(_mm512_castsi256_si512(iiLo), iiHi, 1), v255);
                __m512i vZm = _mm512_and_si512(_mm512_inserti64x4(_mm512_castsi256_si512(ikLo), ikHi, 1), v255);

                __m256 rxLo = _mm512_cvtpd_ps(_mm512_sub_pd(d3Lo, flXLo));
                __m256 rzLo = _mm512_cvtpd_ps(_mm512_sub_pd(d5Lo, flZLo));
                __m256 rxHi = _mm512_cvtpd_ps(_mm512_sub_pd(d3Hi, flXHi));
                __m256 rzHi = _mm512_cvtpd_ps(_mm512_sub_pd(d5Hi, flZHi));

                __m512 rx = _mm512_insertf32x8(_mm512_castps256_ps512(rxLo), rxHi, 1);
                __m512 rz = _mm512_insertf32x8(_mm512_castps256_ps512(rzLo), rzHi, 1);
                __m512 rx1 = _mm512_sub_ps(rx, vOneF);
                __m512 rz1 = _mm512_sub_ps(rz, vOneF);

                __m512i vXm1 = _mm512_add_epi32(vXm, vOneI);
                __m512i vIdx0, vIdx1, vIdx2, vIdx3;
                __m512i g04, g15, g26, g37;
                if (rem >= 16) {
                    vIdx0 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vXm, p0, 4), v255), vZm);
                    vIdx1 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vXm1, p0, 4), v255), vZm);
                    vIdx2 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vXm, p1, 4), v255), vZm);
                    vIdx3 = _mm512_add_epi32(_mm512_and_si512(_mm512_i32gather_epi32(vXm1, p1, 4), v255), vZm);
                    g04 = _mm512_i32gather_epi32(vIdx0, permPair, 4);
                    g15 = _mm512_i32gather_epi32(vIdx1, permPair, 4);
                    g26 = _mm512_i32gather_epi32(vIdx2, permPair, 4);
                    g37 = _mm512_i32gather_epi32(vIdx3, permPair, 4);
                } else {
                    vIdx0 = _mm512_add_epi32(_mm512_and_si512(_mm512_mask_i32gather_epi32(vZeroI, kMask, vXm, p0, 4), v255), vZm);
                    vIdx1 = _mm512_add_epi32(_mm512_and_si512(_mm512_mask_i32gather_epi32(vZeroI, kMask, vXm1, p0, 4), v255), vZm);
                    vIdx2 = _mm512_add_epi32(_mm512_and_si512(_mm512_mask_i32gather_epi32(vZeroI, kMask, vXm, p1, 4), v255), vZm);
                    vIdx3 = _mm512_add_epi32(_mm512_and_si512(_mm512_mask_i32gather_epi32(vZeroI, kMask, vXm1, p1, 4), v255), vZm);
                    g04 = _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx0, permPair, 4);
                    g15 = _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx1, permPair, 4);
                    g26 = _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx2, permPair, 4);
                    g37 = _mm512_mask_i32gather_epi32(vZeroI, kMask, vIdx3, permPair, 4);
                }

                __m512 sx = _mm512_mul_ps(_mm512_mul_ps(_mm512_mul_ps(rx, rx), rx),
                        _mm512_add_ps(_mm512_mul_ps(rx, _mm512_sub_ps(_mm512_mul_ps(rx, v6), v15)), v10));
                __m512 sz = _mm512_mul_ps(_mm512_mul_ps(_mm512_mul_ps(rz, rz), rz),
                        _mm512_add_ps(_mm512_mul_ps(rz, _mm512_sub_ps(_mm512_mul_ps(rz, v6), v15)), v10));

                __m512 a0 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g04, vGx16), rx), _mm512_permutexvar_ps(g04, vGyY0)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g04, vGz16), rz));
                __m512 a1 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g15, vGx16), rx1), _mm512_permutexvar_ps(g15, vGyY0)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g15, vGz16), rz));
                __m512 x0 = _mm512_add_ps(a0, _mm512_mul_ps(sx, _mm512_sub_ps(a1, a0)));

                __m512 a2 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g26, vGx16), rx), _mm512_permutexvar_ps(g26, vGyY0m1)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g26, vGz16), rz));
                __m512 a3 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g37, vGx16), rx1), _mm512_permutexvar_ps(g37, vGyY0m1)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g37, vGz16), rz));
                __m512 x1 = _mm512_add_ps(a2, _mm512_mul_ps(sx, _mm512_sub_ps(a3, a2)));
                __m512 y0 = _mm512_add_ps(x0, _mm512_mul_ps(vy0s, _mm512_sub_ps(x1, x0)));

                __m512i g4 = _mm512_srli_epi32(g04, 8);
                __m512i g5 = _mm512_srli_epi32(g15, 8);
                __m512 a4 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g4, vGx16), rx), _mm512_permutexvar_ps(g4, vGyY0)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g4, vGz16), rz1));
                __m512 a5 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g5, vGx16), rx1), _mm512_permutexvar_ps(g5, vGyY0)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g5, vGz16), rz1));
                __m512 x2 = _mm512_add_ps(a4, _mm512_mul_ps(sx, _mm512_sub_ps(a5, a4)));

                __m512i g6 = _mm512_srli_epi32(g26, 8);
                __m512i g7 = _mm512_srli_epi32(g37, 8);
                __m512 a6 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g6, vGx16), rx), _mm512_permutexvar_ps(g6, vGyY0m1)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g6, vGz16), rz1));
                __m512 a7 = _mm512_add_ps(_mm512_add_ps(_mm512_mul_ps(_mm512_permutexvar_ps(g7, vGx16), rx1), _mm512_permutexvar_ps(g7, vGyY0m1)),
                        _mm512_mul_ps(_mm512_permutexvar_ps(g7, vGz16), rz1));
                __m512 x3 = _mm512_add_ps(a6, _mm512_mul_ps(sx, _mm512_sub_ps(a7, a6)));
                __m512 y1 = _mm512_add_ps(x2, _mm512_mul_ps(vy0s, _mm512_sub_ps(x3, x2)));

                __m512 val = _mm512_mul_ps(vamp, _mm512_add_ps(y0, _mm512_mul_ps(sz, _mm512_sub_ps(y1, y0))));
                if (rem >= 16) {
                    if (directStore) {
                        _mm512_storeu_ps(out + n, val);
                    } else {
                        _mm512_storeu_ps(out + n, _mm512_add_ps(_mm512_loadu_ps(out + n), val));
                    }
                } else {
                    if (directStore) {
                        _mm512_mask_storeu_ps(out + n, kMask, val);
                    } else {
                        _mm512_mask_storeu_ps(out + n, kMask, _mm512_add_ps(_mm512_maskz_loadu_ps(kMask, out + n), val));
                    }
                }
            }
        }
        return;
    }
#endif
    memset(out, 0, (size_t) count * sizeof(float));
    for (int32_t o = 0; o < octCount; ++o) {
        const PillowPerlinOctave *oct = &desc->octaves[o];
        PILLOW_FN(pillow_perlin_shifted_y0)(
                xs, zs, out, count,
                oct->freq, oct->amp, oct->offsetX, oct->offsetZ,
                oct->y0Smooth, oct->p0, oct->p1, oct->g4);
    }
}

#include "pillow_wg264_impl.h"
#include "pillow_light_bits_impl.h"
#include "pillow_legacy_noise_impl.h"

#undef PILLOW_FN
#undef PILLOW_CAT
#undef PILLOW_CAT2
