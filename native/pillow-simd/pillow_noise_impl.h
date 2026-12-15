/*
 * Strict IEEE-754 bit-exact (0.0 ULP vs Vanilla Java) Perlin & SmearedPerlin SIMD kernels.
 * Included with PILLOW_FN_SUFFIX and PILLOW_USE_AVX2 / PILLOW_USE_SSE2 / PILLOW_USE_NEON defined.
 *
 * CRITICAL: FP contraction MUST be disabled so every mul/add/sub preserves exact Java scalar rounding!
 */
#pragma STDC FP_CONTRACT OFF

#include <stdint.h>
#include <math.h>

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

static inline void PILLOW_FN(add_run_simd)(
        float *raw, int32_t colBase, int32_t start, int32_t end,
        const float *yFrac, const float *ySmooth,
        float fx, float fz, float amplitude,
        float f1, float f2, float f3, float f4,
        float f5, float f6, float f7, float f8,
        float f9, float f10, float f11, float f12,
        float f13, float f14, float f15, float f16) {
    int32_t i = start;
#if defined(PILLOW_USE_AVX2)
    if (end - i >= 8) {
        const __m256 vfx = _mm256_set1_ps(fx);
        const __m256 vfz = _mm256_set1_ps(fz);
        const __m256 vamp = _mm256_set1_ps(amplitude);
        const __m256 vone = _mm256_set1_ps(1.0f);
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
            __m256 cur = _mm256_loadu_ps(raw + colBase + i);
            _mm256_storeu_ps(raw + colBase + i, _mm256_add_ps(cur, val));
        }
    }
#elif defined(PILLOW_USE_NEON)
    if (end - i >= 4) {
        const float32x4_t vfx = vdupq_n_f32(fx);
        const float32x4_t vfz = vdupq_n_f32(fz);
        const float32x4_t vamp = vdupq_n_f32(amplitude);
        const float32x4_t vone = vdupq_n_f32(1.0f);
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
            float32x4_t cur = vld1q_f32(raw + colBase + i);
            vst1q_f32(raw + colBase + i, vaddq_f32(cur, val));
        }
    }
#elif defined(PILLOW_USE_SSE2)
    if (end - i >= 4) {
        const __m128 vfx = _mm_set1_ps(fx);
        const __m128 vfz = _mm_set1_ps(fz);
        const __m128 vamp = _mm_set1_ps(amplitude);
        const __m128 vone = _mm_set1_ps(1.0f);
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
            __m128 cur = _mm_loadu_ps(raw + colBase + i);
            _mm_storeu_ps(raw + colBase + i, _mm_add_ps(cur, val));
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
        raw[colBase + i] = raw[colBase + i] + amplitude * (y0 + fz * (y1 - y0));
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
    if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || runCount <= 0) return;
    if (runCount > sizeY) runCount = sizeY;
    if (runCount == sizeY) {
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
#if defined(PILLOW_USE_AVX2)
                if (sizeY >= 8) {
                    const __m256 vfx = _mm256_set1_ps(f20);
                    const __m256 vfz = _mm256_set1_ps(f18);
                    const __m256 vamp = _mm256_set1_ps(amplitude);
                    for (; i2 <= sizeY - 8; i2 += 8) {
                        float t0[8], t1[8], t2[8], t3[8], t4[8], t5[8], t6[8], t7[8];
                        for (int32_t k = 0; k < 8; ++k) {
                            int32_t idxY = i2 + k;
                            int32_t j2m = runYFloor[idxY] & 255;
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
                        __m256 cur = _mm256_loadu_ps(raw + colBase + i2);
                        _mm256_storeu_ps(raw + colBase + i2, _mm256_add_ps(cur, val));
                    }
                }
#elif defined(PILLOW_USE_NEON)
                if (sizeY >= 4) {
                    const float32x4_t vfx = vdupq_n_f32(f20);
                    const float32x4_t vfz = vdupq_n_f32(f18);
                    const float32x4_t vamp = vdupq_n_f32(amplitude);
                    for (; i2 <= sizeY - 4; i2 += 4) {
                        float t0[4], t1[4], t2[4], t3[4], t4[4], t5[4], t6[4], t7[4];
                        for (int32_t k = 0; k < 4; ++k) {
                            int32_t idxY = i2 + k;
                            int32_t j2m = runYFloor[idxY] & 255;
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
                        float32x4_t cur = vld1q_f32(raw + colBase + i2);
                        vst1q_f32(raw + colBase + i2, vaddq_f32(cur, val));
                    }
                }
#endif
                for (; i2 < sizeY; ++i2) {
                    int32_t j2m = runYFloor[i2] & 255;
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
                    raw[colBase + i2] = raw[colBase + i2] + amplitude * (y0 + f18 * (y1 - y0));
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
                        f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12, f13, f14, f15, f16);
                runStart = end;
                if (runStart >= sizeY) break;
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
#if defined(PILLOW_USE_AVX2)
    const int32_t minRun = 8;
#else
    const int32_t minRun = 4;
#endif
    if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) return;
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

            int32_t prevJ2m = -1;
            float f1 = 0, f2 = 0, f3 = 0, f4 = 0, f5 = 0, f6 = 0, f7 = 0, f8 = 0;
            float f9 = 0, f10 = 0, f11 = 0, f12 = 0, f13 = 0, f14 = 0, f15 = 0, f16 = 0;

            for (int32_t a = 0; a < activeCnt; ) {
                int32_t i2 = colActiveY[colBase + a];
                if ((uint32_t)i2 >= (uint32_t)sizeY) { ++a; continue; }
                int32_t j2m = yFloorArr[i2] & 255;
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
                if (a + minRun <= activeCnt
                        && i2 + minRun <= sizeY
                        && colActiveY[colBase + a + minRun - 1] == i2 + minRun - 1) {
                    int32_t runEndA = a + 1;
                    while (runEndA < activeCnt
                            && i2 + (runEndA - a) < sizeY
                            && colActiveY[colBase + runEndA] == i2 + (runEndA - a)
                            && (yFloorArr[i2 + (runEndA - a)] & 255) == j2m) {
                        ++runEndA;
                    }
                    if (runEndA - a >= minRun) {
                        PILLOW_FN(add_run_simd)(raw, colBase, i2, i2 + (runEndA - a), yFudged, ySmooth, f20, f18, amplitude,
                                f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12, f13, f14, f15, f16);
                        a = runEndA;
                        continue;
                    }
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
                raw[colBase + i2] = raw[colBase + i2] + amplitude * (y0 + f18 * (y1 - y0));
                ++a;
            }
        }
    }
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
#if defined(PILLOW_USE_AVX2)
    if (count >= 8) {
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

#undef PILLOW_FN
#undef PILLOW_CAT
#undef PILLOW_CAT2
