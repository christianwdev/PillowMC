/*
 * PillowMC Pre-26.3 Double-Precision Noise Y-Slice Kernels (0.0 ULP exact IEEE-754 parity).
 *
 * Included inside pillow_noise_impl.h for AVX-512, AVX2, SSE2, and ARM64 NEON variants.
 * Evaluates an entire vertical NoiseChunk slice (typically 49 Y points) in one FFM call,
 * hoisting X/Z wrap, floor, smoothstep, and permutation lookups once per octave.
 */
#pragma STDC FP_CONTRACT OFF

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#ifndef PILLOW_LEGACY_NOISE_STRUCTS_DEFINED
#define PILLOW_LEGACY_NOISE_STRUCTS_DEFINED

#define PILLOW_LEGACY_MAX_Y_COUNT 512
#define PILLOW_LEGACY_MAX_OCTAVES 32

typedef struct {
    double xo;
    double yo;
    double zo;
    double inputFactor;
    double amplitude;
    double valueFactor;
    uint8_t perm[512];
} PillowLegacyDoubleOctave;

typedef struct {
    int32_t firstCount;
    int32_t secondCount;
    double valueFactor;
    double secondInputScale;
    PillowLegacyDoubleOctave octaves[]; /* flexible: firstCount + secondCount entries */
} PillowLegacyNormalDesc;

typedef struct {
    double xo;
    double yo;
    double zo;
    uint8_t perm[512];
} PillowLegacyBlendedOctave;

typedef struct {
    double xzMultiplier;
    double yMultiplier;
    double xzFactor;
    double yFactor;
    double smearYMultiplier;
    double mainSmearYMultiplier;
    int32_t mainMask;
    int32_t minMask;
    int32_t maxMask;
    int32_t pad;
    PillowLegacyBlendedOctave mainOctaves[8];
    PillowLegacyBlendedOctave minOctaves[16];
    PillowLegacyBlendedOctave maxOctaves[16];
} PillowLegacyBlendedDesc;

static const double PILLOW_LEGACY_GRAD_X[16] = {
    1.0, -1.0,  1.0, -1.0,  1.0, -1.0,  1.0, -1.0,
    0.0,  0.0,  0.0,  0.0,  1.0,  0.0, -1.0,  0.0
};
static const double PILLOW_LEGACY_GRAD_Y[16] = {
    1.0,  1.0, -1.0, -1.0,  0.0,  0.0,  0.0,  0.0,
    1.0, -1.0,  1.0, -1.0,  1.0, -1.0,  1.0, -1.0
};
static const double PILLOW_LEGACY_GRAD_Z[16] = {
    0.0,  0.0,  0.0,  0.0,  1.0,  1.0, -1.0, -1.0,
    1.0,  1.0, -1.0, -1.0,  0.0,  1.0,  0.0, -1.0
};

#endif /* PILLOW_LEGACY_NOISE_STRUCTS_DEFINED */

static inline double PILLOW_FN(legacy_wrap_d)(double v) {
    double q = v / 3.3554432e7 + 0.5;
    if (isnan(q)) {
        return v;
    }
    if (q >= 9223372036854775808.0) {
        return v - 9223372036854775808.0 * 3.3554432e7;
    }
    if (q <= -9223372036854775808.0) {
        return v - (-9223372036854775808.0) * 3.3554432e7;
    }
    if (fabs(q) >= 4.503599627370496e15) {
        return v - floor(q) * 3.3554432e7;
    }
    int64_t l = (int64_t) q;
    if (q < (double) l) {
        l -= 1;
    }
    return v - (double) l * 3.3554432e7;
}

static inline int32_t PILLOW_FN(legacy_floor_i)(double v) {
    if (isnan(v)) {
        return 0;
    }
    if (v >= 2147483647.0) {
        return INT32_MAX;
    }
    if (v <= -2147483648.0) {
        return INT32_MIN;
    }
    int32_t i = (int32_t) v;
    return v < (double) i ? i - 1 : i;
}

static inline double PILLOW_FN(legacy_smooth_d)(double t) {
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

static inline double PILLOW_FN(legacy_grad_dot_d)(uint8_t hash, double x, double y, double z) {
    uint32_t g = hash & 15u;
    return (PILLOW_LEGACY_GRAD_X[g] * x + PILLOW_LEGACY_GRAD_Y[g] * y) + PILLOW_LEGACY_GRAD_Z[g] * z;
}

/*
 * Exact ImprovedNoise.sampleAndLerp with pre-hoisted X/Z parameters across a Y array.
 * Handles both standard (yScale == 0.0) and smeared (yScale != 0.0, blended noise) modes.
 */
static inline double PILLOW_FN(legacy_sample_hoisted_y)(
        const uint8_t *perm,
        int32_t p0, int32_t p1, int32_t zi,
        double xr, double xr1, double u,
        double zr, double zr1, double w,
        double yVal, double yo, double yScale, double yFudge) {
    double d6 = PILLOW_FN(legacy_wrap_d)(yVal) + yo;
    int32_t j = PILLOW_FN(legacy_floor_i)(d6);
    double yrOrig = d6 - (double) j;
    double yr = yrOrig;
    if (yScale != 0.0) {
        double d12 = (yFudge >= 0.0 && yFudge < yrOrig) ? yFudge : yrOrig;
        double d11 = (double) PILLOW_FN(legacy_floor_i)(d12 / yScale + (double) 1.0e-7f) * yScale;
        yr = yrOrig - d11;
    }
    int32_t yi = j & 255;
    int32_t j1 = (int32_t) perm[p0 + yi] + zi;
    int32_t k1 = (int32_t) perm[p0 + yi + 1] + zi;
    int32_t l1 = (int32_t) perm[p1 + yi] + zi;
    int32_t i2 = (int32_t) perm[p1 + yi + 1] + zi;

    double yr1 = yr - 1.0;

    double d4  = PILLOW_FN(legacy_grad_dot_d)(perm[j1],     xr,  yr,  zr);
    double d5  = PILLOW_FN(legacy_grad_dot_d)(perm[l1],     xr1, yr,  zr);
    double d6g = PILLOW_FN(legacy_grad_dot_d)(perm[k1],     xr,  yr1, zr);
    double d7  = PILLOW_FN(legacy_grad_dot_d)(perm[i2],     xr1, yr1, zr);
    double d8  = PILLOW_FN(legacy_grad_dot_d)(perm[j1 + 1], xr,  yr,  zr1);
    double d9  = PILLOW_FN(legacy_grad_dot_d)(perm[l1 + 1], xr1, yr,  zr1);
    double d10 = PILLOW_FN(legacy_grad_dot_d)(perm[k1 + 1], xr,  yr1, zr1);
    double d11 = PILLOW_FN(legacy_grad_dot_d)(perm[i2 + 1], xr1, yr1, zr1);

    double v = PILLOW_FN(legacy_smooth_d)(yrOrig);
    double x00 = d4 + u * (d5 - d4);
    double x10 = d6g + u * (d7 - d6g);
    double xy0 = x00 + v * (x10 - x00);

    double x01 = d8 + u * (d9 - d8);
    double x11 = d10 + u * (d11 - d10);
    double xy1 = x01 + v * (x11 - x01);

    return xy0 + w * (xy1 - xy0);
}

/*
 * Vectorized 4-wide (AVX2/AVX-512) batch helper for hoisted X/Z noise across Y points.
 * Uses strict non-FMA operations (#pragma STDC FP_CONTRACT OFF) for 0.0 ULP IEEE-754 parity.
 */
static void PILLOW_FN(legacy_eval_octave_hoisted_batch)(
        double *acc,
        const uint8_t *perm,
        double xo, double yo, double zo,
        double xScaled, double zScaled,
        const double *yScaledArr,
        int32_t count,
        const int32_t *activeIdx, /* NULL => dense 0..count-1 */
        int32_t activeCount,
        double ampMul,
        double valFactor,
        int32_t hasAmpMul,
        double yScale,
        const double *yFudgeArr) {
    double dx = PILLOW_FN(legacy_wrap_d)(xScaled) + xo;
    double dz = PILLOW_FN(legacy_wrap_d)(zScaled) + zo;
    int32_t ix = PILLOW_FN(legacy_floor_i)(dx);
    int32_t iz = PILLOW_FN(legacy_floor_i)(dz);
    double xr = dx - (double) ix;
    double zr = dz - (double) iz;
    double xr1 = xr - 1.0;
    double zr1 = zr - 1.0;
    double u = PILLOW_FN(legacy_smooth_d)(xr);
    double w = PILLOW_FN(legacy_smooth_d)(zr);
    int32_t xi = ix & 255;
    int32_t zi = iz & 255;
    int32_t p0 = (int32_t) perm[xi];
    int32_t p1 = (int32_t) perm[xi + 1];

    /* Precompute the 16 possible X+Z partial gradient dot products (constant across all Y!) */
    double xz00[16], xz10[16], xz01[16], xz11[16];
    for (int32_t g = 0; g < 16; ++g) {
        double gx = PILLOW_LEGACY_GRAD_X[g];
        double gz = PILLOW_LEGACY_GRAD_Z[g];
        /* Note: Java gradDot computes (GRAD_X[g] * x + GRAD_Y[g] * y) + GRAD_Z[g] * z.
         * Since GRAD_X[g]*x and GRAD_Z[g]*z can never both be non-zero in Perlin's 16 gradients!
         * Verify: g=0..3 -> Z=0; g=4..7 -> Y=0; g=8..11 -> X=0; g=12,14 -> Z=0; g=13,15 -> X=0!
         * Every gradient has AT LEAST ONE ZERO coordinate! So gradDot is strictly 2-term exact! */
        xz00[g] = gx * xr  + gz * zr;
        xz10[g] = gx * xr1 + gz * zr;
        xz01[g] = gx * xr  + gz * zr1;
        xz11[g] = gx * xr1 + gz * zr1;
    }

    const int32_t n = activeIdx ? activeCount : count;
    int32_t idx = 0;

#if defined(PILLOW_USE_AVX2) && !defined(PILLOW_USE_NEON)
    const __m256d vu = _mm256_set1_pd(u);
    const __m256d vw = _mm256_set1_pd(w);
    const __m256d vone = _mm256_set1_pd(1.0);
    const __m256d v6 = _mm256_set1_pd(6.0);
    const __m256d v15 = _mm256_set1_pd(15.0);
    const __m256d v10 = _mm256_set1_pd(10.0);
    const __m256d vamp = _mm256_set1_pd(ampMul);
    const __m256d vvf = _mm256_set1_pd(valFactor);

    for (; idx + 4 <= n; idx += 4) {
        int32_t i0 = activeIdx ? activeIdx[idx]     : idx;
        int32_t i1 = activeIdx ? activeIdx[idx + 1] : idx + 1;
        int32_t i2 = activeIdx ? activeIdx[idx + 2] : idx + 2;
        int32_t i3 = activeIdx ? activeIdx[idx + 3] : idx + 3;

        double yrOrigArr[4];
        double d4a[4], d5a[4], d6a[4], d7a[4], d8a[4], d9a[4], d10a[4], d11a[4];
        int32_t is[4] = {i0, i1, i2, i3};
        for (int32_t k = 0; k < 4; ++k) {
            int32_t ii = is[k];
            double d6 = PILLOW_FN(legacy_wrap_d)(yScaledArr[ii]) + yo;
            int32_t j = PILLOW_FN(legacy_floor_i)(d6);
            double yrOrig = d6 - (double) j;
            double yr = yrOrig;
            if (yScale != 0.0) {
                double yf = yFudgeArr[ii];
                double d12 = (yf >= 0.0 && yf < yrOrig) ? yf : yrOrig;
                double d11 = (double) PILLOW_FN(legacy_floor_i)(d12 / yScale + (double) 1.0e-7f) * yScale;
                yr = yrOrig - d11;
            }
            yrOrigArr[k] = yrOrig;
            double yr1 = yr - 1.0;

            int32_t yi = j & 255;
            int32_t j1 = (int32_t) perm[p0 + yi] + zi;
            int32_t k1 = (int32_t) perm[p0 + yi + 1] + zi;
            int32_t l1 = (int32_t) perm[p1 + yi] + zi;
            int32_t m2 = (int32_t) perm[p1 + yi + 1] + zi;

            uint32_t g0 = perm[j1] & 15u;
            uint32_t g1 = perm[l1] & 15u;
            uint32_t g2 = perm[k1] & 15u;
            uint32_t g3 = perm[m2] & 15u;
            uint32_t g4 = perm[j1 + 1] & 15u;
            uint32_t g5 = perm[l1 + 1] & 15u;
            uint32_t g6 = perm[k1 + 1] & 15u;
            uint32_t g7 = perm[m2 + 1] & 15u;

            d4a[k]  = xz00[g0] + PILLOW_LEGACY_GRAD_Y[g0] * yr;
            d5a[k]  = xz10[g1] + PILLOW_LEGACY_GRAD_Y[g1] * yr;
            d6a[k]  = xz00[g2] + PILLOW_LEGACY_GRAD_Y[g2] * yr1;
            d7a[k]  = xz10[g3] + PILLOW_LEGACY_GRAD_Y[g3] * yr1;
            d8a[k]  = xz01[g4] + PILLOW_LEGACY_GRAD_Y[g4] * yr;
            d9a[k]  = xz11[g5] + PILLOW_LEGACY_GRAD_Y[g5] * yr;
            d10a[k] = xz01[g6] + PILLOW_LEGACY_GRAD_Y[g6] * yr1;
            d11a[k] = xz11[g7] + PILLOW_LEGACY_GRAD_Y[g7] * yr1;
        }
        (void) vone;
        __m256d vyr = _mm256_loadu_pd(yrOrigArr);
        __m256d vv = _mm256_mul_pd(_mm256_mul_pd(_mm256_mul_pd(vyr, vyr), vyr),
                _mm256_add_pd(_mm256_mul_pd(vyr, _mm256_sub_pd(_mm256_mul_pd(vyr, v6), v15)), v10));

        __m256d vd4 = _mm256_loadu_pd(d4a);
        __m256d vd5 = _mm256_loadu_pd(d5a);
        __m256d vd6 = _mm256_loadu_pd(d6a);
        __m256d vd7 = _mm256_loadu_pd(d7a);
        __m256d vd8 = _mm256_loadu_pd(d8a);
        __m256d vd9 = _mm256_loadu_pd(d9a);
        __m256d vd10 = _mm256_loadu_pd(d10a);
        __m256d vd11 = _mm256_loadu_pd(d11a);

        __m256d vx00 = _mm256_add_pd(vd4, _mm256_mul_pd(vu, _mm256_sub_pd(vd5, vd4)));
        __m256d vx10 = _mm256_add_pd(vd6, _mm256_mul_pd(vu, _mm256_sub_pd(vd7, vd6)));
        __m256d vxy0 = _mm256_add_pd(vx00, _mm256_mul_pd(vv, _mm256_sub_pd(vx10, vx00)));

        __m256d vx01 = _mm256_add_pd(vd8, _mm256_mul_pd(vu, _mm256_sub_pd(vd9, vd8)));
        __m256d vx11 = _mm256_add_pd(vd10, _mm256_mul_pd(vu, _mm256_sub_pd(vd11, vd10)));
        __m256d vxy1 = _mm256_add_pd(vx01, _mm256_mul_pd(vv, _mm256_sub_pd(vx11, vx01)));

        __m256d vres = _mm256_add_pd(vxy0, _mm256_mul_pd(vw, _mm256_sub_pd(vxy1, vxy0)));
        if (hasAmpMul) {
            vres = _mm256_mul_pd(_mm256_mul_pd(vamp, vres), vvf);
        } else {
            vres = _mm256_mul_pd(vres, vvf);
        }
        double res4[4];
        _mm256_storeu_pd(res4, vres);
        acc[i0] += res4[0];
        acc[i1] += res4[1];
        acc[i2] += res4[2];
        acc[i3] += res4[3];
    }
#endif

    for (; idx < n; ++idx) {
        int32_t ii = activeIdx ? activeIdx[idx] : idx;
        double d6 = PILLOW_FN(legacy_wrap_d)(yScaledArr[ii]) + yo;
        int32_t j = PILLOW_FN(legacy_floor_i)(d6);
        double yrOrig = d6 - (double) j;
        double yr = yrOrig;
        if (yScale != 0.0) {
            double yf = yFudgeArr[ii];
            double d12 = (yf >= 0.0 && yf < yrOrig) ? yf : yrOrig;
            double d11 = (double) PILLOW_FN(legacy_floor_i)(d12 / yScale + (double) 1.0e-7f) * yScale;
            yr = yrOrig - d11;
        }
        double yr1 = yr - 1.0;

        int32_t yi = j & 255;
        int32_t j1 = (int32_t) perm[p0 + yi] + zi;
        int32_t k1 = (int32_t) perm[p0 + yi + 1] + zi;
        int32_t l1 = (int32_t) perm[p1 + yi] + zi;
        int32_t m2 = (int32_t) perm[p1 + yi + 1] + zi;

        uint32_t g0 = perm[j1] & 15u;
        uint32_t g1 = perm[l1] & 15u;
        uint32_t g2 = perm[k1] & 15u;
        uint32_t g3 = perm[m2] & 15u;
        uint32_t g4 = perm[j1 + 1] & 15u;
        uint32_t g5 = perm[l1 + 1] & 15u;
        uint32_t g6 = perm[k1 + 1] & 15u;
        uint32_t g7 = perm[m2 + 1] & 15u;

        double d4  = xz00[g0] + PILLOW_LEGACY_GRAD_Y[g0] * yr;
        double d5  = xz10[g1] + PILLOW_LEGACY_GRAD_Y[g1] * yr;
        double d6g = xz00[g2] + PILLOW_LEGACY_GRAD_Y[g2] * yr1;
        double d7  = xz10[g3] + PILLOW_LEGACY_GRAD_Y[g3] * yr1;
        double d8  = xz01[g4] + PILLOW_LEGACY_GRAD_Y[g4] * yr;
        double d9  = xz11[g5] + PILLOW_LEGACY_GRAD_Y[g5] * yr;
        double d10 = xz01[g6] + PILLOW_LEGACY_GRAD_Y[g6] * yr1;
        double d11 = xz11[g7] + PILLOW_LEGACY_GRAD_Y[g7] * yr1;

        double v = PILLOW_FN(legacy_smooth_d)(yrOrig);
        double x00 = d4 + u * (d5 - d4);
        double x10 = d6g + u * (d7 - d6g);
        double xy0 = x00 + v * (x10 - x00);

        double x01 = d8 + u * (d9 - d8);
        double x11 = d10 + u * (d11 - d10);
        double xy1 = x01 + v * (x11 - x01);

        double val = xy0 + w * (xy1 - xy0);
        acc[ii] += hasAmpMul ? ((ampMul * val) * valFactor) : (val * valFactor);
    }
}

void PILLOW_FN(pillow_normal_noise_y_slice_d)(
        double *out,
        const void *descPtr,
        double baseX,
        double baseZ,
        int32_t y0,
        int32_t yStep,
        int32_t count,
        double yScale) {
    if (!out || !descPtr || count <= 0 || count > PILLOW_LEGACY_MAX_Y_COUNT) {
        return;
    }
    const PillowLegacyNormalDesc *desc = (const PillowLegacyNormalDesc *) descPtr;
    const int32_t firstCount = desc->firstCount;
    const int32_t secondCount = desc->secondCount;
    if (firstCount < 0 || firstCount > PILLOW_LEGACY_MAX_OCTAVES
            || secondCount < 0 || secondCount > PILLOW_LEGACY_MAX_OCTAVES) {
        return;
    }
    if (firstCount == 0 && secondCount == 0) {
        memset(out, 0, (size_t) count * sizeof(double));
        return;
    }

    double sumFirst[PILLOW_LEGACY_MAX_Y_COUNT];
    double yScaled[PILLOW_LEGACY_MAX_Y_COUNT];
    double yBase[PILLOW_LEGACY_MAX_Y_COUNT];
    memset(sumFirst, 0, (size_t) count * sizeof(double));

    for (int32_t i = 0; i < count; ++i) {
        int64_t by = (int64_t) y0 + (int64_t) i * (int64_t) yStep;
        yBase[i] = (double) by * yScale;
    }

    for (int32_t o = 0; o < firstCount; ++o) {
        const PillowLegacyDoubleOctave *oct = &desc->octaves[o];
        const double f = oct->inputFactor;
        for (int32_t i = 0; i < count; ++i) {
            yScaled[i] = yBase[i] * f;
        }
        PILLOW_FN(legacy_eval_octave_hoisted_batch)(
                sumFirst, oct->perm, oct->xo, oct->yo, oct->zo,
                baseX * f, baseZ * f, yScaled, count, NULL, count,
                oct->amplitude, oct->valueFactor, 1, 0.0, NULL);
    }

    if (secondCount > 0) {
        double sumSecond[PILLOW_LEGACY_MAX_Y_COUNT];
        memset(sumSecond, 0, (size_t) count * sizeof(double));
        const double sScale = desc->secondInputScale;
        const double x2 = baseX * sScale;
        const double z2 = baseZ * sScale;
        double yBase2[PILLOW_LEGACY_MAX_Y_COUNT];
        for (int32_t i = 0; i < count; ++i) {
            yBase2[i] = yBase[i] * sScale;
        }
        for (int32_t o = 0; o < secondCount; ++o) {
            const PillowLegacyDoubleOctave *oct = &desc->octaves[firstCount + o];
            const double f = oct->inputFactor;
            for (int32_t i = 0; i < count; ++i) {
                yScaled[i] = yBase2[i] * f;
            }
            PILLOW_FN(legacy_eval_octave_hoisted_batch)(
                    sumSecond, oct->perm, oct->xo, oct->yo, oct->zo,
                    x2 * f, z2 * f, yScaled, count, NULL, count,
                    oct->amplitude, oct->valueFactor, 1, 0.0, NULL);
        }
        const double vf = desc->valueFactor;
        for (int32_t i = 0; i < count; ++i) {
            out[i] = (sumFirst[i] + sumSecond[i]) * vf;
        }
    } else {
        const double vf = desc->valueFactor;
        if (vf == 1.0) {
            memcpy(out, sumFirst, (size_t) count * sizeof(double));
        } else {
            for (int32_t i = 0; i < count; ++i) {
                out[i] = sumFirst[i] * vf;
            }
        }
    }
}

void PILLOW_FN(pillow_blended_noise_y_slice_d)(
        double *out,
        const void *descPtr,
        int32_t blockX,
        int32_t blockZ,
        int32_t y0,
        int32_t yStep,
        int32_t count) {
    if (!out || !descPtr || count <= 0 || count > PILLOW_LEGACY_MAX_Y_COUNT) {
        return;
    }
    const PillowLegacyBlendedDesc *desc = (const PillowLegacyBlendedDesc *) descPtr;

    const double d0 = (double) blockX * desc->xzMultiplier;
    const double d2 = (double) blockZ * desc->xzMultiplier;
    const double d3 = d0 / desc->xzFactor;
    const double d5 = d2 / desc->xzFactor;
    const double d6 = desc->smearYMultiplier;
    const double d7 = desc->mainSmearYMultiplier;
    const double yMult = desc->yMultiplier;
    const double yFac = desc->yFactor;

    double d1Arr[PILLOW_LEGACY_MAX_Y_COUNT];
    double d4Arr[PILLOW_LEGACY_MAX_Y_COUNT];
    double d10[PILLOW_LEGACY_MAX_Y_COUNT];
    double d8[PILLOW_LEGACY_MAX_Y_COUNT];
    double d9[PILLOW_LEGACY_MAX_Y_COUNT];
    double yScaled[PILLOW_LEGACY_MAX_Y_COUNT];
    int32_t needMinIdx[PILLOW_LEGACY_MAX_Y_COUNT];
    int32_t needMaxIdx[PILLOW_LEGACY_MAX_Y_COUNT];

    for (int32_t i = 0; i < count; ++i) {
        int64_t by = (int64_t) y0 + (int64_t) i * (int64_t) yStep;
        double d1 = (double) by * yMult;
        d1Arr[i] = d1;
        d4Arr[i] = d1 / yFac;
    }
    memset(d10, 0, (size_t) count * sizeof(double));

    double scale = 1.0;
    for (int32_t o = 0; o < 8; ++o) {
        if ((desc->mainMask & (1 << o)) != 0) {
            const PillowLegacyBlendedOctave *oct = &desc->mainOctaves[o];
            const double invScale = 1.0 / scale;
            for (int32_t i = 0; i < count; ++i) {
                yScaled[i] = d4Arr[i] * scale;
            }
            PILLOW_FN(legacy_eval_octave_hoisted_batch)(
                    d10, oct->perm, oct->xo, oct->yo, oct->zo,
                    d3 * scale, d5 * scale, yScaled, count, NULL, count,
                    1.0, invScale, 0, d7 * scale, yScaled);
        }
        scale /= 2.0;
    }

    double d12Arr[PILLOW_LEGACY_MAX_Y_COUNT];
    int32_t needMinCount = 0;
    int32_t needMaxCount = 0;
    for (int32_t i = 0; i < count; ++i) {
        double d12 = (d10[i] / 10.0 + 1.0) * 0.5;
        d12Arr[i] = d12;
        if (!(d12 >= 1.0)) {
            needMinIdx[needMinCount++] = i;
        }
        if (!(d12 <= 0.0)) {
            needMaxIdx[needMaxCount++] = i;
        }
    }

    memset(d8, 0, (size_t) count * sizeof(double));
    memset(d9, 0, (size_t) count * sizeof(double));

    if (needMinCount > 0 || needMaxCount > 0) {
        scale = 1.0;
        for (int32_t j = 0; j < 16; ++j) {
            const int32_t hasMin = needMinCount > 0 && ((desc->minMask & (1 << j)) != 0);
            const int32_t hasMax = needMaxCount > 0 && ((desc->maxMask & (1 << j)) != 0);
            if (hasMin || hasMax) {
                const double invScale = 1.0 / scale;
                const double ys = d6 * scale;
                const double xSc = d0 * scale;
                const double zSc = d2 * scale;
                for (int32_t i = 0; i < count; ++i) {
                    yScaled[i] = d1Arr[i] * scale;
                }
                if (hasMin) {
                    const PillowLegacyBlendedOctave *oct = &desc->minOctaves[j];
                    PILLOW_FN(legacy_eval_octave_hoisted_batch)(
                            d8, oct->perm, oct->xo, oct->yo, oct->zo,
                            xSc, zSc, yScaled, count, needMinIdx, needMinCount,
                            1.0, invScale, 0, ys, yScaled);
                }
                if (hasMax) {
                    const PillowLegacyBlendedOctave *oct = &desc->maxOctaves[j];
                    PILLOW_FN(legacy_eval_octave_hoisted_batch)(
                            d9, oct->perm, oct->xo, oct->yo, oct->zo,
                            xSc, zSc, yScaled, count, needMaxIdx, needMaxCount,
                            1.0, invScale, 0, ys, yScaled);
                }
            }
            scale /= 2.0;
        }
    }

    const double inv512 = 1.0 / 512.0;
    const double inv128 = 1.0 / 128.0;
    for (int32_t i = 0; i < count; ++i) {
        double delta = d12Arr[i];
        double lo = d8[i] * inv512;
        double hi = d9[i] * inv512;
        double lerped;
        if (delta < 0.0) {
            lerped = lo;
        } else if (delta > 1.0) {
            lerped = hi;
        } else {
            lerped = lo + delta * (hi - lo);
        }
        out[i] = lerped * inv128;
    }
}
