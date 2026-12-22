/*
 * Shared exact IEEE-754 aquifer math helpers used by both pillow_worldgen.c (26.3)
 * and pillow_wg264_impl.h (26.4.1 AVX-512/AVX2/SSE2/NEON).
 */
#ifndef PILLOW_AQUIFER_COMMON_H
#define PILLOW_AQUIFER_COMMON_H

#include "pillow_simd.h"
#include <math.h>
#include <stdint.h>

static inline int32_t floor_div_i32(int32_t a, int32_t b) {
    int32_t q = a / b;
    int32_t r = a % b;
    if (r != 0 && ((a ^ b) < 0)) {
        --q;
    }
    return q;
}

static inline int32_t ashr_i32(int32_t v, int s) {
    return v < 0 ? (int32_t) ~((~(uint32_t) v) >> s) : (int32_t) ((uint32_t) v >> s);
}

static inline int32_t mul16_wrap_i32(int32_t v) {
    return (int32_t) ((uint32_t) v * 16u);
}

static inline uint64_t rotl64(uint64_t x, int k) {
    return (x << k) | (x >> (64 - k));
}

static inline int64_t java_mth_get_seed(int32_t x, int32_t y, int32_t z) {
    int32_t x32 = (int32_t) ((uint32_t) x * 3129871u);
    uint64_t l = (uint64_t) (int64_t) x32 ^ ((uint64_t) (int64_t) z * UINT64_C(116129781)) ^ (uint64_t) (int64_t) y;
    l = l * l * UINT64_C(42317861) + l * UINT64_C(11);
    return ((int64_t) l) >> 16;
}

static inline uint64_t xoro_next_long(uint64_t *sLo, uint64_t *sHi) {
    uint64_t i = *sLo;
    uint64_t j = *sHi;
    uint64_t k = rotl64(i + j, 17) + i;
    j ^= i;
    *sLo = rotl64(i, 49) ^ j ^ (j << 21);
    *sHi = rotl64(j, 28);
    return k;
}

static inline int32_t xoro_next_int_bound(uint64_t *sLo, uint64_t *sHi, uint32_t bound) {
    uint64_t j = (uint64_t) (uint32_t) xoro_next_long(sLo, sHi);
    uint64_t k = j * (uint64_t) bound;
    uint64_t l = k & UINT64_C(0xFFFFFFFF);
    if (l < (uint64_t) bound) {
        uint32_t thresh = (uint32_t) (-bound) % bound;
        int32_t retries = 0;
        while (l < (uint64_t) thresh) {
            if (++retries > PILLOW_AQ_MAX_XORO_RETRIES) {
                return -1;
            }
            j = (uint64_t) (uint32_t) xoro_next_long(sLo, sHi);
            k = j * (uint64_t) bound;
            l = k & UINT64_C(0xFFFFFFFF);
        }
    }
    return (int32_t) (k >> 32);
}

static inline double wg_wrap_coord(double d) {
    if (d >= -0x1.fffffffffffffp+23 && d < 0x1.fffffffffffffp+23) {
        return d;
    }
    double q = d / 33554432.0 + 0.5;
    double fl = floor(q);
    return d - fl * 33554432.0;
}

static inline int32_t wg_floor_int(double d) {
    if (!(d == d)) return 0;
    if (d <= -2147483648.0) return INT32_MIN;
    if (d >= 2147483647.0) return INT32_MAX;
    int32_t i = (int32_t) d;
    return d < (double) i ? i - 1 : i;
}

static inline float wg_smoothstep(float x) {
    return x * x * x * (x * (x * 6.0f - 15.0f) + 10.0f);
}

static inline float pillow_eval_noise_stack_3d(const PillowNoiseStackDesc *desc, double x, double y, double z) {
    const int32_t n = desc->octaveCount;
    float sum = 0.0f;
    if (y == 0.0) {
        for (int32_t o = 0; o < n; ++o) {
            const PillowPerlinOctave *oct = &desc->octaves[o];
            double d3 = wg_wrap_coord(x * oct->freq) + oct->offsetX;
            double d5 = wg_wrap_coord(z * oct->freq) + oct->offsetZ;
            int32_t ii = wg_floor_int(d3);
            int32_t ik = wg_floor_int(d5);
            float rx = (float) (d3 - (double) ii);
            float rz = (float) (d5 - (double) ik);
            float rx1 = rx - 1.0f;
            float rz1 = rz - 1.0f;
            int32_t xm = ii & 255;
            int32_t zm = ik & 255;
            const float *g4 = oct->g4;
            int32_t o0 = ((oct->p0[xm] & 255) + zm) << 2;
            int32_t o2 = ((oct->p1[xm] & 255) + zm) << 2;
            int32_t o1 = ((oct->p0[xm + 1] & 255) + zm) << 2;
            int32_t o3 = ((oct->p1[xm + 1] & 255) + zm) << 2;
#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
            /* Bit-exact 8-corner SIMD dot + lerp (FP_CONTRACT OFF preserves exact IEEE-754 rounding) */
            __m256 vGx = _mm256_setr_ps(g4[o0], g4[o0 + 4], g4[o1], g4[o1 + 4], g4[o2], g4[o2 + 4], g4[o3], g4[o3 + 4]);
            __m256 vGy = _mm256_setr_ps(g4[o0 + 1], g4[o0 + 5], g4[o1 + 1], g4[o1 + 5], g4[o2 + 2], g4[o2 + 6], g4[o3 + 2], g4[o3 + 6]);
            __m256 vGz = _mm256_setr_ps(g4[o0 + 3], g4[o0 + 7], g4[o1 + 3], g4[o1 + 7], g4[o2 + 3], g4[o2 + 7], g4[o3 + 3], g4[o3 + 7]);
            __m256 vRx = _mm256_blend_ps(_mm256_set1_ps(rx), _mm256_set1_ps(rx1), 0xCC);
            __m256 vRz = _mm256_blend_ps(_mm256_set1_ps(rz), _mm256_set1_ps(rz1), 0xAA);
            __m256 vDot = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(vGx, vRx), vGy), _mm256_mul_ps(vGz, vRz));
            /* lanes: [a0, a4, a1, a5, a2, a6, a3, a7] */
            __m128 vLo = _mm256_castps256_ps128(vDot);       /* [a0, a4, a1, a5] */
            __m128 vHi = _mm256_extractf128_ps(vDot, 1);     /* [a2, a6, a3, a7] */
            __m128 vEven = _mm_shuffle_ps(vLo, vHi, _MM_SHUFFLE(1, 0, 1, 0)); /* [a0, a4, a2, a6] */
            __m128 vOdd  = _mm_shuffle_ps(vLo, vHi, _MM_SHUFFLE(3, 2, 3, 2)); /* [a1, a5, a3, a7] */
            float sx = wg_smoothstep(rx);
            float sz = wg_smoothstep(rz);
            __m128 vX = _mm_add_ps(vEven, _mm_mul_ps(_mm_set1_ps(sx), _mm_sub_ps(vOdd, vEven))); /* [x0, x2, x1, x3] */
            __m128 vXhi = _mm_movehl_ps(vX, vX); /* [x1, x3, ...] */
            __m128 vY = _mm_add_ps(vX, _mm_mul_ps(_mm_set1_ps(oct->y0Smooth), _mm_sub_ps(vXhi, vX))); /* [y0, y1, ...] */
            float y0 = _mm_cvtss_f32(vY);
            float y1 = _mm_cvtss_f32(_mm_shuffle_ps(vY, vY, _MM_SHUFFLE(1, 1, 1, 1)));
            sum = sum + oct->amp * (y0 + sz * (y1 - y0));
#else
            float a0 = (g4[o0] * rx + g4[o0 + 1]) + g4[o0 + 3] * rz;
            float a4 = (g4[o0 + 4] * rx + g4[o0 + 5]) + g4[o0 + 7] * rz1;
            float a1 = (g4[o1] * rx1 + g4[o1 + 1]) + g4[o1 + 3] * rz;
            float a5 = (g4[o1 + 4] * rx1 + g4[o1 + 5]) + g4[o1 + 7] * rz1;
            float a2 = (g4[o2] * rx + g4[o2 + 2]) + g4[o2 + 3] * rz;
            float a6 = (g4[o2 + 4] * rx + g4[o2 + 6]) + g4[o2 + 7] * rz1;
            float a3 = (g4[o3] * rx1 + g4[o3 + 2]) + g4[o3 + 3] * rz;
            float a7 = (g4[o3 + 4] * rx1 + g4[o3 + 6]) + g4[o3 + 7] * rz1;
            float sx = wg_smoothstep(rx);
            float sz = wg_smoothstep(rz);
            float x0 = a0 + sx * (a1 - a0);
            float x1 = a2 + sx * (a3 - a2);
            float x2 = a4 + sx * (a5 - a4);
            float x3 = a6 + sx * (a7 - a6);
            float y0 = x0 + oct->y0Smooth * (x1 - x0);
            float y1 = x2 + oct->y0Smooth * (x3 - x2);
            sum = sum + oct->amp * (y0 + sz * (y1 - y0));
#endif
        }
        return sum;
    }
#if defined(PILLOW_USE_AVX512)
    static const float SGX_512[16] = { 1,-1, 1,-1, 1,-1, 1,-1, 0, 0, 0, 0, 1, 0,-1, 0 };
    static const float SGY_512[16] = { 1, 1,-1,-1, 0, 0, 0, 0, 1,-1, 1,-1, 1,-1, 1,-1 };
    static const float SGZ_512[16] = { 0, 0, 0, 0, 1, 1,-1,-1, 1, 1,-1,-1, 0, 1, 0,-1 };
    const int32_t isStdGrad = (desc->flags & PILLOW_NOISE_FLAG_STD_GRAD) != 0;
    const __m512 vSgx512 = isStdGrad ? _mm512_loadu_ps(SGX_512) : _mm512_setzero_ps();
    const __m512 vSgy512 = isStdGrad ? _mm512_loadu_ps(SGY_512) : _mm512_setzero_ps();
    const __m512 vSgz512 = isStdGrad ? _mm512_loadu_ps(SGZ_512) : _mm512_setzero_ps();
#endif
    for (int32_t o = 0; o < n; ++o) {
        const PillowPerlinOctave *oct = &desc->octaves[o];
        double f = oct->freq;
        double d3 = wg_wrap_coord(x * f) + oct->offsetX;
        double d4 = wg_wrap_coord(y * f) + oct->offsetY;
        double d5 = wg_wrap_coord(z * f) + oct->offsetZ;
        int32_t ii = wg_floor_int(d3);
        int32_t ij = wg_floor_int(d4);
        int32_t ik = wg_floor_int(d5);
        float rx = (float) (d3 - (double) ii);
        float ry = (float) (d4 - (double) ij);
        float rz = (float) (d5 - (double) ik);
        float rx1 = rx - 1.0f;
        float ry1 = ry - 1.0f;
        float rz1 = rz - 1.0f;
        const int32_t *p = oct->perm512;
        int32_t xm = ii & 255;
        int32_t ym = ij & 255;
        int32_t zm = ik & 255;
        int32_t l = p[xm];
        int32_t i1 = p[xm + 1];
        uint32_t jPair = oct->permPair[l + ym];
        uint32_t kPair = oct->permPair[i1 + ym];
        int32_t idx0 = (int32_t) (jPair & 255u) + zm;
        int32_t idx2 = (int32_t) (jPair >> 8) + zm;
        int32_t idx1 = (int32_t) (kPair & 255u) + zm;
        int32_t idx3 = (int32_t) (kPair >> 8) + zm;
#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
        __m256 vGx, vGy, vGz;
        if (desc->flags & PILLOW_NOISE_FLAG_STD_GRAD) {
            uint32_t p04 = oct->permPair[idx0];
            uint32_t p15 = oct->permPair[idx1];
            uint32_t p26 = oct->permPair[idx2];
            uint32_t p37 = oct->permPair[idx3];
#if defined(PILLOW_USE_AVX512)
            __m128i vPairs = _mm_setr_epi32((int32_t) p04, (int32_t) p15, (int32_t) p26, (int32_t) p37);
            __m128i vBytes = _mm_shuffle_epi8(vPairs, _mm_setr_epi8(0, 1, 4, 5, 8, 9, 12, 13, -1, -1, -1, -1, -1, -1, -1, -1));
            __m512i vH = _mm512_castsi256_si512(_mm256_cvtepu8_epi32(vBytes));
            vGx = _mm512_castps512_ps256(_mm512_permutexvar_ps(vH, vSgx512));
            vGy = _mm512_castps512_ps256(_mm512_permutexvar_ps(vH, vSgy512));
            vGz = _mm512_castps512_ps256(_mm512_permutexvar_ps(vH, vSgz512));
#else
            uint32_t h0 = p04 & 15u, h4 = (p04 >> 8) & 15u;
            uint32_t h1 = p15 & 15u, h5 = (p15 >> 8) & 15u;
            uint32_t h2 = p26 & 15u, h6 = (p26 >> 8) & 15u;
            uint32_t h3 = p37 & 15u, h7 = (p37 >> 8) & 15u;
            static const float SGX[16] = { 1,-1, 1,-1, 1,-1, 1,-1, 0, 0, 0, 0, 1, 0,-1, 0 };
            static const float SGY[16] = { 1, 1,-1,-1, 0, 0, 0, 0, 1,-1, 1,-1, 1,-1, 1,-1 };
            static const float SGZ[16] = { 0, 0, 0, 0, 1, 1,-1,-1, 1, 1,-1,-1, 0, 1, 0,-1 };
            vGx = _mm256_setr_ps(SGX[h0], SGX[h4], SGX[h1], SGX[h5], SGX[h2], SGX[h6], SGX[h3], SGX[h7]);
            vGy = _mm256_setr_ps(SGY[h0], SGY[h4], SGY[h1], SGY[h5], SGY[h2], SGY[h6], SGY[h3], SGY[h7]);
            vGz = _mm256_setr_ps(SGZ[h0], SGZ[h4], SGZ[h1], SGZ[h5], SGZ[h2], SGZ[h6], SGZ[h3], SGZ[h7]);
#endif
        } else {
            const float *gx = oct->permGx;
            const float *gy = oct->permGy;
            const float *gz = oct->permGz;
            vGx = _mm256_setr_ps(gx[idx0], gx[idx0 + 1], gx[idx1], gx[idx1 + 1], gx[idx2], gx[idx2 + 1], gx[idx3], gx[idx3 + 1]);
            vGy = _mm256_setr_ps(gy[idx0], gy[idx0 + 1], gy[idx1], gy[idx1 + 1], gy[idx2], gy[idx2 + 1], gy[idx3], gy[idx3 + 1]);
            vGz = _mm256_setr_ps(gz[idx0], gz[idx0 + 1], gz[idx1], gz[idx1 + 1], gz[idx2], gz[idx2 + 1], gz[idx3], gz[idx3 + 1]);
        }
        __m256 vRx = _mm256_blend_ps(_mm256_set1_ps(rx), _mm256_set1_ps(rx1), 0xCC);
        __m256 vRy = _mm256_blend_ps(_mm256_set1_ps(ry), _mm256_set1_ps(ry1), 0xF0);
        __m256 vRz = _mm256_blend_ps(_mm256_set1_ps(rz), _mm256_set1_ps(rz1), 0xAA);
        __m256 vDot = _mm256_add_ps(_mm256_add_ps(_mm256_mul_ps(vGx, vRx), _mm256_mul_ps(vGy, vRy)), _mm256_mul_ps(vGz, vRz));
        __m128 vLo = _mm256_castps256_ps128(vDot);       /* [a0, a4, a1, a5] */
        __m128 vHi = _mm256_extractf128_ps(vDot, 1);     /* [a2, a6, a3, a7] */
        __m128 vEven = _mm_shuffle_ps(vLo, vHi, _MM_SHUFFLE(1, 0, 1, 0)); /* [a0, a4, a2, a6] */
        __m128 vOdd  = _mm_shuffle_ps(vLo, vHi, _MM_SHUFFLE(3, 2, 3, 2)); /* [a1, a5, a3, a7] */
        float sx = wg_smoothstep(rx);
        float sy = wg_smoothstep(ry);
        float sz = wg_smoothstep(rz);
        __m128 vX = _mm_add_ps(vEven, _mm_mul_ps(_mm_set1_ps(sx), _mm_sub_ps(vOdd, vEven))); /* [x0, x2, x1, x3] */
        __m128 vXhi = _mm_movehl_ps(vX, vX); /* [x1, x3, ...] */
        __m128 vY = _mm_add_ps(vX, _mm_mul_ps(_mm_set1_ps(sy), _mm_sub_ps(vXhi, vX))); /* [y0, y1, ...] */
        float y0 = _mm_cvtss_f32(vY);
        float y1 = _mm_cvtss_f32(_mm_shuffle_ps(vY, vY, _MM_SHUFFLE(1, 1, 1, 1)));
        sum = sum + oct->amp * (y0 + sz * (y1 - y0));
#else
        const float *gx = oct->permGx;
        const float *gy = oct->permGy;
        const float *gz = oct->permGz;
        float a0 = (gx[idx0] * rx + gy[idx0] * ry) + gz[idx0] * rz;
        float a4 = (gx[idx0 + 1] * rx + gy[idx0 + 1] * ry) + gz[idx0 + 1] * rz1;
        float a1 = (gx[idx1] * rx1 + gy[idx1] * ry) + gz[idx1] * rz;
        float a5 = (gx[idx1 + 1] * rx1 + gy[idx1 + 1] * ry) + gz[idx1 + 1] * rz1;
        float a2 = (gx[idx2] * rx + gy[idx2] * ry1) + gz[idx2] * rz;
        float a6 = (gx[idx2 + 1] * rx + gy[idx2 + 1] * ry1) + gz[idx2 + 1] * rz1;
        float a3 = (gx[idx3] * rx1 + gy[idx3] * ry1) + gz[idx3] * rz;
        float a7 = (gx[idx3 + 1] * rx1 + gy[idx3 + 1] * ry1) + gz[idx3 + 1] * rz1;
        float sx = wg_smoothstep(rx);
        float sy = wg_smoothstep(ry);
        float sz = wg_smoothstep(rz);
        float x0 = a0 + sx * (a1 - a0);
        float x1 = a2 + sx * (a3 - a2);
        float y0 = x0 + sy * (x1 - x0);
        float x2 = a4 + sx * (a5 - a4);
        float x3 = a6 + sx * (a7 - a6);
        float y1 = x2 + sy * (x3 - x2);
        sum = sum + oct->amp * (y0 + sz * (y1 - y0));
#endif
    }
    return sum;
}

static inline double aquifer_similarity(int32_t d1, int32_t d2) {
    return 1.0 - (double) (d2 - d1) / 25.0;
}

static inline double aquifer_calc_pressure(
        int32_t wx, int32_t wy, int32_t wz,
        int32_t lvl1, int8_t kind1, int32_t lvl2, int8_t kind2,
        double *barrierNoiseCache,
        const PillowNoiseStackDesc *barrierStack, double barrierXzScale, double barrierYScale) {
    int8_t b1 = wy < lvl1 ? kind1 : 0;
    int8_t b2 = wy < lvl2 ? kind2 : 0;
    if ((b1 == 2 && b2 == 1) || (b1 == 1 && b2 == 2)) {
        return 2.0;
    }
    int64_t diff64 = (int64_t) lvl1 - (int64_t) lvl2;
    if (diff64 < 0) diff64 = -diff64;
    if (diff64 == 0) {
        return 0.0;
    }
    double d0 = 0.5 * (double) ((int64_t) lvl1 + (int64_t) lvl2);
    double d1 = (double) wy + 0.5 - d0;
    double d2 = (double) diff64 / 2.0;
    double d9 = d2 - fabs(d1);
    double d10;
    if (d1 > 0.0) {
        double d11 = 0.0 + d9;
        d10 = d11 > 0.0 ? (d11 / 1.5) : (d11 / 2.5);
    } else {
        double d12 = 3.0 + d9;
        d10 = d12 > 0.0 ? (d12 / 3.0) : (d12 / 10.0);
    }
    double d14;
    if (d10 >= -2.0 && d10 <= 2.0) {
        double cached = *barrierNoiseCache;
        if (cached != cached) {
            cached = (double) pillow_eval_noise_stack_3d(
                    barrierStack,
                    (double) wx * barrierXzScale,
                    (double) wy * barrierYScale,
                    (double) wz * barrierXzScale);
            *barrierNoiseCache = cached;
        }
        d14 = cached;
    } else {
        d14 = 0.0;
    }
    return 2.0 * (d14 + d10);
}

/*
 * Wave 5: Exact mathematical bound-pruned barrier test for ((double) f + pairScale * pressure > 0.0).
 * |perlin(x,y,z)| can slightly exceed 1.0 (up to about 1.0363), so callers must scale the sum of the octave
 * amplitudes by at least that much for |barrierNoise| <= maxBarrierAbs to hold. They use 1.05.
 * Whenever f + pairScale * 2.0 * (d10 +/- maxBarrierAbs) already decides the sign (> 0.0),
 * we skip evaluating pillow_eval_noise_stack_3d(barrierStack) with 100% bit-exact parity.
 */
static inline int32_t aquifer_check_barrier_blocked(
        int32_t wx, int32_t wy, int32_t wz,
        float f, double pairScale,
        int32_t lvl1, int8_t kind1, int32_t lvl2, int8_t kind2,
        double *barrierNoiseCache,
        const PillowNoiseStackDesc *barrierStack, double barrierXzScale, double barrierYScale,
        double maxBarrierAbs) {
    int8_t b1 = wy < lvl1 ? kind1 : 0;
    int8_t b2 = wy < lvl2 ? kind2 : 0;
    if ((b1 == 2 && b2 == 1) || (b1 == 1 && b2 == 2)) {
        return ((double) f + pairScale * 2.0) > 0.0;
    }
    int64_t diff64 = (int64_t) lvl1 - (int64_t) lvl2;
    if (diff64 < 0) diff64 = -diff64;
    if (diff64 == 0) {
        return ((double) f) > 0.0;
    }
    double d0 = 0.5 * (double) ((int64_t) lvl1 + (int64_t) lvl2);
    double d1 = (double) wy + 0.5 - d0;
    double d2 = (double) diff64 / 2.0;
    double d9 = d2 - fabs(d1);
    double d10;
    if (d1 > 0.0) {
        double d11 = 0.0 + d9;
        d10 = d11 > 0.0 ? (d11 / 1.5) : (d11 / 2.5);
    } else {
        double d12 = 3.0 + d9;
        d10 = d12 > 0.0 ? (d12 / 3.0) : (d12 / 10.0);
    }
    if (d10 < -2.0 || d10 > 2.0) {
        return ((double) f + pairScale * (2.0 * d10)) > 0.0;
    }
    double cached = *barrierNoiseCache;
    if (cached == cached) {
        return ((double) f + pairScale * (2.0 * (cached + d10))) > 0.0;
    }
    if (pairScale > 0.0) {
        if ((double) f + pairScale * (2.0 * (maxBarrierAbs + d10)) <= 0.0) {
            return 0;
        }
        if ((double) f + pairScale * (2.0 * (-maxBarrierAbs + d10)) > 0.0) {
            return 1;
        }
    }
    cached = (double) pillow_eval_noise_stack_3d(
            barrierStack,
            (double) wx * barrierXzScale,
            (double) wy * barrierYScale,
            (double) wz * barrierXzScale);
    *barrierNoiseCache = cached;
    return ((double) f + pairScale * (2.0 * (cached + d10))) > 0.0;
}

/*
 * Wave 22C: Full 26.4.1 native computeFluid() evaluator with X-outer surfaceLevelGrid
 * and sound deepDarkRegion(erosion) exclusion guard.
 *
 * Returns:
 *   1 = cell resolved into aquiferFluidLevel[cellIdx] / aquiferFluidKind[cellIdx]
 *   2 = surfaceLevelGrid miss (Java should call expandSurfaceLevelGrid() once and resume)
 *   0 = needs Java computeFluid fallback (missing stack or deepDark exclusion candidate)
 */
static inline int32_t aquifer_try_compute_fluid_264(
        int32_t cellIdx,
        int32_t x, int32_t y, int32_t z,
        int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind,
        int32_t wayBelowMinY,
        const int32_t *surfaceLevelGrid,
        int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const PillowNoiseStackDesc *floodedStack, double floodedXzScale, double floodedYScale,
        const PillowNoiseStackDesc *spreadStack, double spreadXzScale, double spreadYScale,
        const PillowNoiseStackDesc *lavaStack, double lavaXzScale, double lavaYScale,
        int32_t exclMode,
        const PillowNoiseStackDesc *shiftStack,
        const PillowNoiseStackDesc *erosionStack,
        double erosionXzScale, float exclConst,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind) {
    if (!surfaceLevelGrid) {
        return 0;
    }
    static const int8_t OFFSETS[13][2] = {
        {0, 0}, {-2, -1}, {-1, -1}, {0, -1}, {1, -1},
        {-3, 0}, {-2, 0}, {-1, 0}, {1, 0},
        {-2, 1}, {-1, 1}, {0, 1}, {1, 1}
    };
    const int32_t gLevel = (y < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
    const int8_t gKind = (y < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
    int32_t lowestSurf = INT32_MAX;
    const int32_t yPlus12 = y + 12;
    const int32_t yMinus12 = y - 12;
    int32_t centerUnderFluid = 0;

    for (int32_t oi = 0; oi < 13; ++oi) {
        int32_t ox = OFFSETS[oi][0];
        int32_t oz = OFFSETS[oi][1];
        int32_t k1 = (int32_t) ((uint32_t) x + (uint32_t) mul16_wrap_i32(ox));
        int32_t l1 = (int32_t) ((uint32_t) z + (uint32_t) mul16_wrap_i32(oz));
        int32_t rx = ashr_i32(k1, 2) - surfMinQX;
        int32_t rz = ashr_i32(l1, 2) - surfMinQZ;
        if ((uint32_t) rx >= (uint32_t) surfSizeX || (uint32_t) rz >= (uint32_t) surfSizeZ) {
            return 2;
        }
        /* 26.4.1 surfaceLevelGrid is X-outer: grid[rz + rx * surfSizeZ] */
        int32_t i2 = surfaceLevelGrid[rz + rx * surfSizeZ];
        int32_t j2 = i2 + 8;
        int32_t isCenter = (oi == 0);
        if (isCenter && yMinus12 > j2) {
            aquiferFluidLevel[cellIdx] = gLevel;
            aquiferFluidKind[cellIdx] = gKind;
            return 1;
        }
        int32_t nearTop = (yPlus12 > j2);
        if (nearTop || isCenter) {
            int32_t sLevel = (j2 < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
            int8_t sKind = (j2 < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
            if (j2 < sLevel && sKind != 0) {
                if (isCenter) {
                    centerUnderFluid = 1;
                }
                if (nearTop) {
                    aquiferFluidLevel[cellIdx] = sLevel;
                    aquiferFluidKind[cellIdx] = sKind;
                    return 1;
                }
            }
        }
        if (i2 < lowestSurf) {
            lowestSurf = i2;
        }
    }

    if (!floodedStack || !spreadStack || !lavaStack) {
        return 0;
    }

    /*
     * Wave 13B: Evaluate floodedness FIRST before exclusion (13 Perlin octaves: shiftStack x2 + erosionStack)!
     * Because d4 - d5 = 0.5 - 0.1 * invD2 >= 0.4 > 0 ALWAYS, whenever d0 <= 0.0 (~75-80% of all land aquifer cells!),
     * both d1 < d0 <= 0.0 and exclusion > 0 produce the IDENTICAL result (wayBelowMinY, gKind) with zero side effects.
     */
    int32_t i1 = (lowestSurf + 8) - y;
    double d2;
    if (centerUnderFluid) {
        double t = ((double) i1 - 0.0) / (64.0 - 0.0);
        if (t < 0.0) d2 = 1.0;
        else if (t > 1.0) d2 = 0.0;
        else d2 = 1.0 + t * (0.0 - 1.0);
    } else {
        d2 = 0.0;
    }
    double d3 = (double) pillow_eval_noise_stack_3d(
            floodedStack,
            (double) x * floodedXzScale,
            (double) y * floodedYScale,
            (double) z * floodedXzScale);
    if (d3 < -1.0) d3 = -1.0;
    else if (d3 > 1.0) d3 = 1.0;
    double invD2 = (d2 - 1.0) / (0.0 - 1.0);
    double d4 = -0.3 + invD2 * (0.8 - (-0.3));
    double d5 = -0.8 + invD2 * (0.4 - (-0.8));
    double d0 = d3 - d5;
    double d1 = d3 - d4;

    if (d0 <= 0.0) {
        aquiferFluidLevel[cellIdx] = wayBelowMinY;
        aquiferFluidKind[cellIdx] = gKind;
        return 1;
    }

    if (exclMode == 0) {
        return 0;
    } else if (exclMode == 2) {
        if (!shiftStack || !erosionStack) {
            return 0;
        }
        float sx = pillow_eval_noise_stack_3d(shiftStack, (double) x * 0.25, 0.0, (double) z * 0.25) * 4.0f;
        float sz = pillow_eval_noise_stack_3d(shiftStack, (double) z * 0.25, (double) x * 0.25, 0.0) * 4.0f;
        float er = pillow_eval_noise_stack_3d(erosionStack,
                (double) x * erosionXzScale + (double) sx,
                0.0,
                (double) z * erosionXzScale + (double) sz);
        float diff = exclConst - er;
        if (!(diff <= 0.0f)) {
            return 0;
        }
    } else if (exclMode != 1) {
        return 0;
    }

    int32_t fluidLevel;
    if (d1 > 0.0) {
        fluidLevel = gLevel;
    } else {
        int32_t k1 = ashr_i32(x, 4);
        int32_t l1 = floor_div_i32(y, 40);
        int32_t i2 = ashr_i32(z, 4);
        int32_t j2 = l1 * 40 + 20;
        double sp = (double) (pillow_eval_noise_stack_3d(
                spreadStack,
                (double) k1 * spreadXzScale,
                (double) l1 * spreadYScale,
                (double) i2 * spreadXzScale) * 10.0f);
        int32_t l2 = wg_floor_int(sp / 3.0) * 3;
        int32_t i3 = j2 + l2;
        fluidLevel = lowestSurf < i3 ? lowestSurf : i3;
    }

    int8_t outKind = gKind;
    if (fluidLevel <= -10 && fluidLevel != wayBelowMinY && gKind != 2) {
        int32_t k1 = ashr_i32(x, 6);
        int32_t l1 = floor_div_i32(y, 40);
        int32_t i2 = ashr_i32(z, 6);
        double lv = (double) pillow_eval_noise_stack_3d(
                lavaStack,
                (double) k1 * lavaXzScale,
                (double) l1 * lavaYScale,
                (double) i2 * lavaXzScale);
        if (fabs(lv) > 0.3) {
            outKind = 2;
        }
    }

    aquiferFluidLevel[cellIdx] = fluidLevel;
    aquiferFluidKind[cellIdx] = outKind;
    return 1;
}

#endif /* PILLOW_AQUIFER_COMMON_H */
