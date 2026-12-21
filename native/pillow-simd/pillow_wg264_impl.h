/*
 * Wave 22: Templated AVX-512 / AVX2 / SSE2 / NEON 26.4.1 worldgen & density kernels.
 * Included inside pillow_noise_impl.h (where PILLOW_FN, PILLOW_USE_*, and
 * #pragma STDC FP_CONTRACT OFF are already active).
 */
#include "pillow_aquifer_common.h"

#if defined(PILLOW_USE_AVX2) && !defined(PILLOW_USE_AVX512)
static inline int32_t PILLOW_FN(avx2_min_epi32_pair)(__m256i a, __m256i b) {
    __m256i m8 = _mm256_min_epi32(a, b);
    __m128i lo = _mm256_castsi256_si128(m8);
    __m128i hi = _mm256_extracti128_si256(m8, 1);
    __m128i m4 = _mm_min_epi32(lo, hi);
    __m128i m2 = _mm_min_epi32(m4, _mm_shuffle_epi32(m4, _MM_SHUFFLE(1, 0, 3, 2)));
    __m128i m1 = _mm_min_epi32(m2, _mm_shuffle_epi32(m2, _MM_SHUFFLE(2, 3, 0, 1)));
    return _mm_cvtsi128_si32(m1);
}
#endif

/*
 * Wave 22: SIMD-accelerated 26.4.1 NoiseChunk + Aquifer chunk evaluator.
 * AVX-512 evaluates all 12 Voronoi cells in a single __m512i register and scans
 * 16-block vertical slices in a single __m512 compare. AVX2 uses two __m256i registers.
 */
int32_t PILLOW_FN(pillow_eval_264_aquifer_chunk)(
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
        const void *barrierStackPtr, double barrierXzScale, double barrierYScale,
        const void *floodedStackPtr, const void *spreadStackPtr, const void *lavaStackPtr,
        const void *shiftStackPtr, const void *erosionStackPtr,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t minSecY, int32_t secCount,
        int32_t *outColumnMaxYs,
        uint8_t *outBlocks,
        uint8_t *outColHasFluids,
        int32_t *outSectionSolidCounts,
        int32_t *cursorState) {
    if (!raw || !aquiferLocX || !aquiferLocY || !aquiferLocZ
            || !aquiferFluidLevel || !aquiferFluidKind || !barrierStackPtr
            || !outColumnMaxYs || !outBlocks || !outColHasFluids
            || !outSectionSolidCounts || !cursorState) {
        return -1;
    }
    const PillowNoiseStackDesc *barrierStack = (const PillowNoiseStackDesc *) barrierStackPtr;
    const PillowNoiseStackDesc *floodedStack = (const PillowNoiseStackDesc *) floodedStackPtr;
    const PillowNoiseStackDesc *spreadStack = (const PillowNoiseStackDesc *) spreadStackPtr;
    const PillowNoiseStackDesc *lavaStack = (const PillowNoiseStackDesc *) lavaStackPtr;
    const PillowNoiseStackDesc *shiftStack = (const PillowNoiseStackDesc *) shiftStackPtr;
    const PillowNoiseStackDesc *erosionStack = (const PillowNoiseStackDesc *) erosionStackPtr;
    if (sizeY <= 0 || sizeY > 512
            || globalFluidKind < 0 || globalFluidKind > 2
            || gridSizeX <= 0 || gridSizeY <= 0 || gridSizeZ <= 0
            || secCount <= 0 || secCount > 64) {
        return -1;
    }
    int64_t gridXY = (int64_t) gridSizeX * (int64_t) gridSizeY;
    if (gridXY <= 0 || gridXY > (int64_t) INT32_MAX || gridXY > (int64_t) INT32_MAX / (int64_t) gridSizeZ) {
        return -1;
    }
    if (barrierStack->octaveCount <= 0 || barrierStack->octaveCount > PILLOW_AQ_MAX_STACK_OCTAVES
            || (barrierStack->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) == 0) {
        return -1;
    }
    if (floodedStack && (floodedStack->octaveCount <= 0 || floodedStack->octaveCount > PILLOW_AQ_MAX_STACK_OCTAVES
            || (floodedStack->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) == 0)) {
        floodedStack = NULL;
    }
    if (spreadStack && (spreadStack->octaveCount <= 0 || spreadStack->octaveCount > PILLOW_AQ_MAX_STACK_OCTAVES
            || (spreadStack->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) == 0)) {
        spreadStack = NULL;
    }
    if (lavaStack && (lavaStack->octaveCount <= 0 || lavaStack->octaveCount > PILLOW_AQ_MAX_STACK_OCTAVES
            || (lavaStack->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) == 0)) {
        lavaStack = NULL;
    }
    if (shiftStack && (shiftStack->octaveCount <= 0 || shiftStack->octaveCount > PILLOW_AQ_MAX_STACK_OCTAVES
            || (shiftStack->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) == 0)) {
        shiftStack = NULL;
    }
    if (erosionStack && (erosionStack->octaveCount <= 0 || erosionStack->octaveCount > PILLOW_AQ_MAX_STACK_OCTAVES
            || (erosionStack->flags & PILLOW_NOISE_FLAG_PURE_PERLIN) == 0)) {
        erosionStack = NULL;
    }
    const double floodedXzScale = fluidScales8 ? fluidScales8[0] : 0.0;
    const double floodedYScale  = fluidScales8 ? fluidScales8[1] : 0.0;
    const double spreadXzScale  = fluidScales8 ? fluidScales8[2] : 0.0;
    const double spreadYScale   = fluidScales8 ? fluidScales8[3] : 0.0;
    const double lavaXzScale    = fluidScales8 ? fluidScales8[4] : 0.0;
    const double lavaYScale     = fluidScales8 ? fluidScales8[5] : 0.0;
    const double erosionXzScale = fluidScales8 ? fluidScales8[6] : 0.0;
    const float  exclConst      = fluidScales8 ? (float) fluidScales8[7] : 0.0f;
    if (!fluidScales8) {
        floodedStack = NULL;
        spreadStack = NULL;
        lavaStack = NULL;
        shiftStack = NULL;
        erosionStack = NULL;
    }
    if (!surfaceLevelGrid || surfSizeX <= 0 || surfSizeZ <= 0) {
        surfaceLevelGrid = NULL;
        surfSizeX = 0;
        surfSizeZ = 0;
    }
    int32_t startSecStep = cursorState[0];
    int32_t startX = cursorState[1];
    int32_t startZ = cursorState[2];
    int32_t startY = cursorState[3];
    const int64_t maxBlockX64 = (int64_t) minBlockX + 15;
    const int64_t maxBlockY64 = (int64_t) minBlockY + (int64_t) sizeY - 1;
    const int64_t maxBlockZ64 = (int64_t) minBlockZ + 15;
    if (minBlockX < INT32_MIN + 64 || maxBlockX64 > INT32_MAX - 64
            || minBlockY < INT32_MIN + 64 || maxBlockY64 > INT32_MAX - 64
            || minBlockZ < INT32_MIN + 64 || maxBlockZ64 > INT32_MAX - 64) {
        return -1;
    }
    const int32_t topSecWorld = ashr_i32((int32_t) maxBlockY64, 4);
    const int32_t botSecWorld = ashr_i32(minBlockY, 4);
    const int32_t numSlices = topSecWorld - botSecWorld + 1;
    if (numSlices <= 0 || numSlices > 64
            || (uint32_t) startSecStep >= (uint32_t) numSlices
            || (uint32_t) startX >= 16u || (uint32_t) startZ >= 16u
            || (uint32_t) startY >= (uint32_t) sizeY) {
        return -1;
    }
    {
        int32_t firstSecWorldY = topSecWorld - startSecStep;
        int32_t firstSecLo = (firstSecWorldY << 4) - minBlockY;
        if (firstSecLo < 0) firstSecLo = 0;
        int32_t firstSecHi = ((firstSecWorldY << 4) + 15) - minBlockY;
        if (firstSecHi >= sizeY) firstSecHi = sizeY - 1;
        if (startY < firstSecLo || startY > firstSecHi) {
            return -1;
        }
    }

    const double FLOWING_UPDATE_SIM = aquifer_similarity(100, 144);

    typedef struct {
        int32_t gridX, gridY, gridZ;
        int32_t bandMinY, bandMaxY;
        int8_t uniformKind;
        int32_t uniformLevel;
        int8_t nonUniformConfirmed;
        int32_t idx[12];
        _Alignas(64) int32_t locX[16];
        _Alignas(64) int32_t locY[16];
        _Alignas(64) int32_t locZ[16];
    } NativeCube264;

    NativeCube264 cubeA, cubeB;
    cubeA.gridX = INT32_MIN; cubeA.bandMinY = INT32_MAX; cubeA.bandMaxY = INT32_MIN; cubeA.uniformKind = -1; cubeA.nonUniformConfirmed = 0;
    cubeB.gridX = INT32_MIN; cubeB.bandMinY = INT32_MAX; cubeB.bandMaxY = INT32_MIN; cubeB.uniformKind = -1; cubeB.nonUniformConfirmed = 0;
    memset(cubeA.locX + 12, 0, 16); memset(cubeA.locY + 12, 0, 16); memset(cubeA.locZ + 12, 0, 16);
    memset(cubeB.locX + 12, 0, 16); memset(cubeB.locY + 12, 0, 16); memset(cubeB.locZ + 12, 0, 16);
    NativeCube264 *activeCube = &cubeA;
    int32_t cachedColX = INT32_MIN;
    int32_t cachedColZ = INT32_MIN;
    _Alignas(64) int32_t cHoriz[16] = { 0 };

#if defined(PILLOW_USE_AVX512)
    const __m512i vTie512 = _mm512_setr_epi32(15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 0, 0, 0, 0);
    const __m512i vMax512 = _mm512_set1_epi32(INT32_MAX);
    const __m512 vZero512 = _mm512_setzero_ps();
    const __m128i vOnes128 = _mm_set1_epi8(1);
#elif defined(PILLOW_USE_AVX2)
    const __m256i vTie0 = _mm256_setr_epi32(15, 14, 13, 12, 11, 10, 9, 8);
    const __m256i vTie1 = _mm256_setr_epi32(7, 6, 5, 4, 0, 0, 0, 0);
    const __m256i vMax256 = _mm256_set1_epi32(INT32_MAX);
    const __m256i vPadMask1 = _mm256_setr_epi32(0, 0, 0, 0, -1, -1, -1, -1);
    const __m256 vZero256 = _mm256_setzero_ps();
#endif

#define PILLOW264_PAUSE(retCode, missIdx) do { \
    cursorState[0] = secStep; cursorState[1] = x; cursorState[2] = z; cursorState[3] = ry; cursorState[4] = (missIdx); \
    return (retCode); \
} while (0)

#define PILLOW264_ENSURE_CELL(cellIdxVar, kindVar) do { \
    if ((kindVar) < 0) { \
        int32_t _cfRc = aquifer_try_compute_fluid_264((cellIdxVar), \
                aquiferLocX[(cellIdxVar)], aquiferLocY[(cellIdxVar)], aquiferLocZ[(cellIdxVar)], \
                lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind, wayBelowMinY, \
                surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ, \
                floodedStack, floodedXzScale, floodedYScale, \
                spreadStack, spreadXzScale, spreadYScale, \
                lavaStack, lavaXzScale, lavaYScale, \
                exclMode, shiftStack, erosionStack, erosionXzScale, exclConst, \
                aquiferFluidLevel, aquiferFluidKind); \
        if (_cfRc == 1) { \
            (kindVar) = aquiferFluidKind[(cellIdxVar)]; \
        } else if (_cfRc == 2) { \
            PILLOW264_PAUSE(2, (cellIdxVar)); \
        } else { \
            PILLOW264_PAUSE(1, (cellIdxVar)); \
        } \
    } \
    if ((kindVar) == 3) { \
        PILLOW264_PAUSE(-1, -1); \
    } \
} while (0)

    for (int32_t secStep = startSecStep; secStep < numSlices; ++secStep) {
        const int32_t secWorldY = topSecWorld - secStep;
        const int32_t secMinW = secWorldY << 4;
        const int32_t secMaxW = secMinW + 15;
        int32_t secLo = secMinW - minBlockY;
        if (secLo < 0) secLo = 0;
        int32_t secHi = secMaxW - minBlockY;
        if (secHi >= sizeY) secHi = sizeY - 1;
        if (secLo > secHi) continue;
        const int32_t sliceH = secHi - secLo + 1;
        const int32_t sIdx = secWorldY - minSecY;

        /* Whole-section SIMD fast paths when starting a fresh section */
        if (secStep > startSecStep || (startX == 0 && startZ == 0 && startY == secHi)) {
            int32_t anyNonPos = 0;
            int32_t anyPos = 0;
#if defined(PILLOW_USE_AVX512)
            if (sliceH == 16) {
                for (int32_t col = 0; col < 256; ++col) {
                    __m512 v = _mm512_loadu_ps(raw + col * sizeY + secLo);
                    __mmask16 posMask = _mm512_cmp_ps_mask(v, vZero512, _CMP_GT_OQ);
                    if (posMask != 0u) anyPos = 1;
                    if (posMask != 0xFFFFu) anyNonPos = 1;
                    if (anyPos && anyNonPos) break;
                }
            } else
#elif defined(PILLOW_USE_AVX2)
            if (sliceH == 16) {
                for (int32_t col = 0; col < 256; ++col) {
                    const float *colRaw = raw + col * sizeY + secLo;
                    int32_t m0 = _mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(colRaw), vZero256, _CMP_GT_OQ));
                    int32_t m1 = _mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(colRaw + 8), vZero256, _CMP_GT_OQ));
                    int32_t combined = m0 | (m1 << 8);
                    if (combined != 0) anyPos = 1;
                    if (combined != 0xFFFF) anyNonPos = 1;
                    if (anyPos && anyNonPos) break;
                }
            } else
#endif
            {
                for (int32_t col = 0; col < 256; ++col) {
                    const float *colRaw = raw + col * sizeY + secLo;
                    for (int32_t k = 0; k < sliceH; ++k) {
                        if (colRaw[k] > 0.0f) {
                            anyPos = 1;
                        } else {
                            anyNonPos = 1;
                        }
                    }
                    if (anyPos && anyNonPos) break;
                }
            }
            if (!anyNonPos) {
                for (int32_t x = 0; x < 16; ++x) {
                    for (int32_t z = 0; z < 16; ++z) {
                        const int32_t colXZ = (x << 4) | z;
                        memset(outBlocks + colXZ * sizeY + secLo, 1, (size_t) sliceH);
                        const int32_t maxYIdx = x + (z << 4);
                        if (outColumnMaxYs[maxYIdx] < secHi) {
                            outColumnMaxYs[maxYIdx] = secHi;
                        }
                    }
                }
                if ((uint32_t) sIdx < (uint32_t) secCount) {
                    outSectionSolidCounts[sIdx] += 256 * sliceH;
                }
                continue;
            }
            if (!anyPos && (minBlockY + secLo) > airAboveY) {
                for (int32_t col = 0; col < 256; ++col) {
                    memset(outBlocks + col * sizeY + secLo, 0, (size_t) sliceH);
                }
                continue;
            }
        }

        /* Wave 23B: traverse columns in 4 (gx, gz) quadrants so NativeCube264 is built once per quadrant instead of 16x per section */
        const int32_t xSplit = 16 - ((minBlockX - 5) & 15); /* in [1..16] */
        const int32_t zSplit = 16 - ((minBlockZ - 5) & 15); /* in [1..16] */
        const int32_t qXStart[2] = { 0, xSplit };
        const int32_t qXEnd[2]   = { xSplit, 16 };
        const int32_t qZStart[2] = { 0, zSplit };
        const int32_t qZEnd[2]   = { zSplit, 16 };
        const int32_t startQuad = (secStep == startSecStep)
                ? (((startX >= xSplit) ? 2 : 0) | ((startZ >= zSplit) ? 1 : 0))
                : 0;
        for (int32_t quad = startQuad; quad < 4; ++quad) {
            const int32_t qx = quad >> 1;
            const int32_t qz = quad & 1;
            const int32_t xLoQ = qXStart[qx];
            const int32_t xHiQ = qXEnd[qx];
            const int32_t zLoQ = qZStart[qz];
            const int32_t zHiQ = qZEnd[qz];
            if (xLoQ >= xHiQ || zLoQ >= zHiQ) continue;
            const int32_t x0 = (secStep == startSecStep && quad == startQuad) ? startX : xLoQ;
            for (int32_t x = x0; x < xHiQ; ++x) {
                const int32_t wx = minBlockX + x;
                const int32_t gx = ashr_i32(wx - 5, 4);
                const int32_t z0 = (secStep == startSecStep && quad == startQuad && x == startX) ? startZ : zLoQ;
                for (int32_t z = z0; z < zHiQ; ++z) {
                    const int32_t wz = minBlockZ + z;
                    const int32_t gz = ashr_i32(wz - 5, 4);
                    const int32_t colXZ = (x << 4) | z;
                    const int32_t colBase = colXZ * sizeY;
                    const int32_t maxYIdx = x + (z << 4);
                    const int32_t ryStart = (secStep == startSecStep && quad == startQuad && x == startX && z == startZ) ? startY : secHi;

                uint32_t colPosMask = 0u;
                int32_t hasColPosMask = 0;
#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
                if (ryStart == secHi && sliceH == 16) {
#  if defined(PILLOW_USE_AVX512)
                    colPosMask = (uint32_t) _mm512_cmp_ps_mask(_mm512_loadu_ps(raw + colBase + secLo), vZero512, _CMP_GT_OQ);
#  else
                    const float *cRaw = raw + colBase + secLo;
                    uint32_t cm0 = (uint32_t) _mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(cRaw), vZero256, _CMP_GT_OQ));
                    uint32_t cm1 = (uint32_t) _mm256_movemask_ps(_mm256_cmp_ps(_mm256_loadu_ps(cRaw + 8), vZero256, _CMP_GT_OQ));
                    colPosMask = cm0 | (cm1 << 8);
#  endif
                    if (colPosMask == 0xFFFFu) {
                        memset(outBlocks + colBase + secLo, 1, 16);
                        if (outColumnMaxYs[maxYIdx] < secHi) {
                            outColumnMaxYs[maxYIdx] = secHi;
                        }
                        if ((uint32_t) sIdx < (uint32_t) secCount) {
                            outSectionSolidCounts[sIdx] += 16;
                        }
                        continue;
                    }
                    if ((minBlockY + secLo) > airAboveY) {
                        if (colPosMask == 0u) {
                            memset(outBlocks + colBase + secLo, 0, 16);
                        } else {
#  if defined(PILLOW_USE_AVX512)
                            _mm_storeu_si128((__m128i *) (outBlocks + colBase + secLo),
                                    _mm_maskz_mov_epi8((__mmask16) colPosMask, vOnes128));
#  else
                            uint8_t *dstB = outBlocks + colBase + secLo;
                            for (int32_t k = 0; k < 16; ++k) {
                                dstB[k] = (uint8_t) ((colPosMask >> k) & 1u);
                            }
#  endif
                            int32_t topSolid = secLo + (31 - __builtin_clz(colPosMask));
                            if (outColumnMaxYs[maxYIdx] < topSolid) {
                                outColumnMaxYs[maxYIdx] = topSolid;
                            }
                            if ((uint32_t) sIdx < (uint32_t) secCount) {
                                outSectionSolidCounts[sIdx] += __builtin_popcount(colPosMask);
                            }
                        }
                        continue;
                    }
                    hasColPosMask = 1;
                }
#endif

                for (int32_t ry = ryStart; ry >= secLo; --ry) {
                    const int32_t wy = minBlockY + ry;
                    if (hasColPosMask) {
                        int32_t k = ry - secLo;
                        if ((colPosMask & (1u << k)) != 0u) {
                            uint32_t curBits = (k == 15) ? 0xFFFFu : ((1u << (k + 1)) - 1u);
                            uint32_t nonSolidBelow = (~colPosMask) & curBits;
                            int32_t runBotK = nonSolidBelow ? (32 - __builtin_clz(nonSolidBelow)) : 0;
                            int32_t runLen = k - runBotK + 1;
                            memset(outBlocks + colBase + secLo + runBotK, 1, (size_t) runLen);
                            if (outColumnMaxYs[maxYIdx] < ry) {
                                outColumnMaxYs[maxYIdx] = ry;
                            }
                            if ((uint32_t) sIdx < (uint32_t) secCount) {
                                outSectionSolidCounts[sIdx] += runLen;
                            }
                            ry = secLo + runBotK;
                            continue;
                        }
                    } else {
                        const float f = raw[colBase + ry];
                        if (f > 0.0f) {
                            outBlocks[colBase + ry] = 1;
                            if (outColumnMaxYs[maxYIdx] < ry) {
                                outColumnMaxYs[maxYIdx] = ry;
                            }
                            if ((uint32_t) sIdx < (uint32_t) secCount) {
                                ++outSectionSolidCounts[sIdx];
                            }
                            continue;
                        }
                    }
                    if (wy > airAboveY) {
                        outBlocks[colBase + ry] = 0;
                        continue;
                    }
                    const float f = raw[colBase + ry];

                    int8_t outKind = 0;
                    int32_t schedFluid = 0;
                    const int32_t gLevel = (wy < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
                    const int8_t gKind = (wy < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
                    const int8_t gAtY = (wy < gLevel) ? gKind : 0;

                    if (wy > skipSamplingAboveY) {
                        if (hasColPosMask) {
                            int32_t k = ry - secLo;
                            uint32_t curBits = (k == 15) ? 0xFFFFu : ((1u << (k + 1)) - 1u);
                            uint32_t solidBelow = colPosMask & curBits;
                            int32_t runBotK = solidBelow ? (32 - __builtin_clz(solidBelow)) : 0;
                            int32_t minRunY = skipSamplingAboveY + 1;
                            if (minRunY < minBlockY + secLo + runBotK) minRunY = minBlockY + secLo + runBotK;
                            /* Split at boundary where wy < lavaBoundary or wy < gLevel changes */
                            int32_t splitY = minRunY;
                            if (wy >= lavaBoundary && lavaBoundary > splitY) splitY = lavaBoundary;
                            if (wy >= gLevel && gLevel > splitY) splitY = gLevel;
                            int32_t botRy = splitY - minBlockY;
                            if (botRy < secLo + runBotK) botRy = secLo + runBotK;
                            if (botRy < ry) {
                                uint8_t bVal = (gAtY == 1) ? 2u : ((gAtY == 2) ? 3u : 0u);
                                memset(outBlocks + colBase + botRy, bVal, (size_t) (ry - botRy + 1));
                                if (gAtY != 0 && outColumnMaxYs[maxYIdx] < ry) {
                                    outColumnMaxYs[maxYIdx] = ry;
                                }
                                ry = botRy;
                                continue;
                            }
                        }
                        outKind = gAtY;
                    } else if (gAtY == 2) {
                        outKind = 2;
                    } else {
                        NativeCube264 *cube = activeCube;
                        if (wx != cachedColX || wz != cachedColZ || wy < cube->bandMinY || wy > cube->bandMaxY) {
                            NativeCube264 *other = (cube == &cubeA) ? &cubeB : &cubeA;
                            int32_t gy;
                            if (wy >= cube->bandMinY && wy <= cube->bandMaxY) {
                                gy = cube->gridY;
                            } else if (wy >= other->bandMinY && wy <= other->bandMaxY) {
                                cube = other;
                                activeCube = cube;
                                gy = cube->gridY;
                            } else {
                                gy = floor_div_i32(wy + 1, 12);
                                cube = other;
                                activeCube = cube;
                            }
                            cachedColX = wx;
                            cachedColZ = wz;

                            if (gx == cube->gridX && gy == cube->gridY && gz == cube->gridZ) {
                                if (cube->uniformKind < 0) {
                                    if (!cube->nonUniformConfirmed) {
                                        int32_t i0 = cube->idx[0];
                                        int8_t fk = aquiferFluidKind[i0];
                                        int32_t fl = aquiferFluidLevel[i0];
                                        int32_t allU = (fk >= 0 && fk != 3) && (fk != 1 || (cube->bandMinY > lavaBoundary && globalFluidKind != 2));
                                        for (int32_t c = 1; allU && c < 12; ++c) {
                                            int32_t ci = cube->idx[c];
                                            int8_t sk = aquiferFluidKind[ci];
                                            if (sk < 0 || sk == 3) {
                                                allU = 0;
                                            } else if (sk != fk || aquiferFluidLevel[ci] != fl) {
                                                allU = 0;
                                                cube->nonUniformConfirmed = 1;
                                            }
                                        }
                                        if (allU) {
                                            cube->uniformKind = fk;
                                            cube->uniformLevel = fl;
                                        }
                                    }
                                    if (cube->uniformKind < 0) {
#if defined(PILLOW_USE_AVX512)
                                        __m512i vDx = _mm512_sub_epi32(_mm512_load_si512(cube->locX), _mm512_set1_epi32(wx));
                                        __m512i vDz = _mm512_sub_epi32(_mm512_load_si512(cube->locZ), _mm512_set1_epi32(wz));
                                        __m512i vH = _mm512_add_epi32(_mm512_mullo_epi32(vDx, vDx), _mm512_mullo_epi32(vDz, vDz));
                                        _mm512_store_si512(cHoriz, vH);
#elif defined(PILLOW_USE_AVX2)
                                        __m256i vWx = _mm256_set1_epi32(wx);
                                        __m256i vWz = _mm256_set1_epi32(wz);
                                        __m256i vDx0 = _mm256_sub_epi32(_mm256_load_si256((const __m256i *) cube->locX), vWx);
                                        __m256i vDz0 = _mm256_sub_epi32(_mm256_load_si256((const __m256i *) cube->locZ), vWz);
                                        _mm256_store_si256((__m256i *) cHoriz, _mm256_add_epi32(_mm256_mullo_epi32(vDx0, vDx0), _mm256_mullo_epi32(vDz0, vDz0)));
                                        __m256i vDx1 = _mm256_sub_epi32(_mm256_load_si256((const __m256i *) (cube->locX + 8)), vWx);
                                        __m256i vDz1 = _mm256_sub_epi32(_mm256_load_si256((const __m256i *) (cube->locZ + 8)), vWz);
                                        _mm256_store_si256((__m256i *) (cHoriz + 8), _mm256_add_epi32(_mm256_mullo_epi32(vDx1, vDx1), _mm256_mullo_epi32(vDz1, vDz1)));
#else
                                        for (int32_t c = 0; c < 12; ++c) {
                                            uint32_t udx = (uint32_t) cube->locX[c] - (uint32_t) wx;
                                            uint32_t udz = (uint32_t) cube->locZ[c] - (uint32_t) wz;
                                            cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                        }
#endif
                                    }
                                }
                            } else {
                                cube->gridX = gx;
                                cube->gridY = gy;
                                cube->gridZ = gz;
                                cube->bandMinY = gy * 12 - 1;
                                cube->bandMaxY = gy * 12 + 10;
                                cube->nonUniformConfirmed = 0;
                                int8_t firstKind = -1;
                                int32_t firstLevel = 0;
                                int32_t allU = 1;
                                int32_t c = 0;
                                for (int32_t k3 = 0; k3 <= 1; ++k3) {
                                    int32_t j4 = gx + k3;
                                    int32_t rxG = j4 - minGridX;
                                    if ((uint32_t) rxG >= (uint32_t) gridSizeX) PILLOW264_PAUSE(-1, -1);
                                    for (int32_t l3 = -1; l3 <= 1; ++l3) {
                                        int32_t k4 = gy + l3;
                                        int32_t ryG = k4 - minGridY;
                                        if ((uint32_t) ryG >= (uint32_t) gridSizeY) PILLOW264_PAUSE(-1, -1);
                                        for (int32_t i4 = 0; i4 <= 1; ++i4) {
                                            int32_t l4 = gz + i4;
                                            int32_t rzG = l4 - minGridZ;
                                            if ((uint32_t) rzG >= (uint32_t) gridSizeZ) PILLOW264_PAUSE(-1, -1);
                                            int32_t idx5 = (ryG * gridSizeZ + rzG) * gridSizeX + rxG;
                                            int32_t lx = aquiferLocX[idx5];
                                            int32_t ly, lz;
                                            int32_t cellBaseX = mul16_wrap_i32(j4);
                                            int32_t cellBaseY = (int32_t) ((uint32_t) k4 * 12u);
                                            int32_t cellBaseZ = mul16_wrap_i32(l4);
                                            if (lx != INT32_MIN) {
                                                ly = aquiferLocY[idx5];
                                                lz = aquiferLocZ[idx5];
                                                if ((uint32_t) ((uint32_t) lx - (uint32_t) cellBaseX) >= 10u
                                                        || (uint32_t) ((uint32_t) ly - (uint32_t) cellBaseY) >= 9u
                                                        || (uint32_t) ((uint32_t) lz - (uint32_t) cellBaseZ) >= 10u) {
                                                    PILLOW264_PAUSE(-1, -1);
                                                }
                                            } else {
                                                uint64_t rLo = (uint64_t) (java_mth_get_seed(j4, k4, l4) ^ rngSeedLo);
                                                uint64_t rHi = (uint64_t) rngSeedHi;
                                                if ((rLo | rHi) == 0ULL) {
                                                    rLo = (uint64_t) INT64_C(-7046029254386353131);
                                                    rHi = (uint64_t) INT64_C(7640891576956012809);
                                                }
                                                int32_t oxR = xoro_next_int_bound(&rLo, &rHi, 10u);
                                                int32_t oyR = xoro_next_int_bound(&rLo, &rHi, 9u);
                                                int32_t ozR = xoro_next_int_bound(&rLo, &rHi, 10u);
                                                if (oxR < 0 || oyR < 0 || ozR < 0) {
                                                    PILLOW264_PAUSE(-1, -1);
                                                }
                                                lx = (int32_t) ((uint32_t) cellBaseX + (uint32_t) oxR);
                                                ly = (int32_t) ((uint32_t) cellBaseY + (uint32_t) oyR);
                                                lz = (int32_t) ((uint32_t) cellBaseZ + (uint32_t) ozR);
                                                aquiferLocX[idx5] = lx;
                                                aquiferLocY[idx5] = ly;
                                                aquiferLocZ[idx5] = lz;
                                            }
                                            if (allU) {
                                                int8_t sk = aquiferFluidKind[idx5];
                                                if (sk < 0 && surfaceLevelGrid != NULL) {
                                                    int32_t qrx = ashr_i32(lx, 2) - surfMinQX;
                                                    int32_t qrz = ashr_i32(lz, 2) - surfMinQZ;
                                                    if ((uint32_t) qrx < (uint32_t) surfSizeX && (uint32_t) qrz < (uint32_t) surfSizeZ) {
                                                        int32_t adjSurf = surfaceLevelGrid[qrz + qrx * surfSizeZ] + 8;
                                                        if (ly - 12 > adjSurf) {
                                                            aquiferFluidLevel[idx5] = (ly < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
                                                            sk = (ly < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
                                                            aquiferFluidKind[idx5] = sk;
                                                        } else if (ly + 12 > adjSurf) {
                                                            int32_t sLev = (adjSurf < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
                                                            int8_t sK = (adjSurf < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
                                                            if (adjSurf < sLev && sK != 0) {
                                                                aquiferFluidLevel[idx5] = sLev;
                                                                sk = sK;
                                                                aquiferFluidKind[idx5] = sk;
                                                            }
                                                        }
                                                    }
                                                }
                                                if (sk < 0 || sk == 3) {
                                                    allU = 0;
                                                } else if (firstKind < 0) {
                                                    firstKind = sk;
                                                    firstLevel = aquiferFluidLevel[idx5];
                                                } else if (sk != firstKind || aquiferFluidLevel[idx5] != firstLevel) {
                                                    allU = 0;
                                                }
                                            }
                                            uint32_t udx = (uint32_t) lx - (uint32_t) wx;
                                            uint32_t udz = (uint32_t) lz - (uint32_t) wz;
                                            cube->idx[c] = idx5;
                                            cube->locX[c] = lx;
                                            cube->locY[c] = ly;
                                            cube->locZ[c] = lz;
                                            cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                            ++c;
                                        }
                                    }
                                }
                                if (allU && firstKind >= 0 && (firstKind != 1 || (cube->bandMinY > lavaBoundary && globalFluidKind != 2))) {
                                    cube->uniformKind = firstKind;
                                    cube->uniformLevel = firstLevel;
                                } else {
                                    cube->uniformKind = -1;
                                }
                            }
                        }

                        if (cube->uniformKind >= 0) {
                            outKind = (wy < cube->uniformLevel) ? cube->uniformKind : 0;
                            if (hasColPosMask) {
                                int32_t k = ry - secLo;
                                uint32_t curBits = (k == 15) ? 0xFFFFu : ((1u << (k + 1)) - 1u);
                                uint32_t solidBelow = colPosMask & curBits;
                                int32_t runBotK = solidBelow ? (32 - __builtin_clz(solidBelow)) : 0;
                                int32_t minRunY = minBlockY + secLo + runBotK;
                                if (cube->bandMinY > minRunY) minRunY = cube->bandMinY;
                                if (wy >= lavaBoundary && lavaBoundary > minRunY) minRunY = lavaBoundary;
                                if (wy < lavaBoundary && wy >= lavaFluidLevel && lavaFluidLevel > minRunY) minRunY = lavaFluidLevel;
                                if (globalFluidKind == 2 && wy >= globalFluidLevel && globalFluidLevel > minRunY) minRunY = globalFluidLevel;
                                if (wy >= cube->uniformLevel && cube->uniformLevel > minRunY) minRunY = cube->uniformLevel;
                                int32_t botRy = minRunY - minBlockY;
                                if (botRy < ry) {
                                    uint8_t bVal = (outKind == 1) ? 2u : ((outKind == 2) ? 3u : 0u);
                                    memset(outBlocks + colBase + botRy, bVal, (size_t) (ry - botRy + 1));
                                    if (outKind != 0 && outColumnMaxYs[maxYIdx] < ry) {
                                        outColumnMaxYs[maxYIdx] = ry;
                                    }
                                    ry = botRy;
                                    continue;
                                }
                            }
                        } else {
                            int32_t first, second;
#if defined(PILLOW_USE_AVX512)
                            __m512i vDy = _mm512_sub_epi32(_mm512_load_si512(cube->locY), _mm512_set1_epi32(wy));
                            __m512i vDsq = _mm512_add_epi32(_mm512_load_si512(cHoriz), _mm512_mullo_epi32(vDy, vDy));
                            __m512i vEv = _mm512_mask_or_epi32(vMax512, 0x0FFFu, _mm512_slli_epi32(vDsq, 4), vTie512);
                            first = _mm512_reduce_min_epi32(vEv);
                            __mmask16 kNot1 = _mm512_cmpneq_epi32_mask(vEv, _mm512_set1_epi32(first));
                            second = _mm512_mask_reduce_min_epi32(kNot1, vEv);
#elif defined(PILLOW_USE_AVX2)
                            __m256i vWy = _mm256_set1_epi32(wy);
                            __m256i vDy0 = _mm256_sub_epi32(_mm256_load_si256((const __m256i *) cube->locY), vWy);
                            __m256i vDsq0 = _mm256_add_epi32(_mm256_load_si256((const __m256i *) cHoriz), _mm256_mullo_epi32(vDy0, vDy0));
                            __m256i vEv0 = _mm256_or_si256(_mm256_slli_epi32(vDsq0, 4), vTie0);
                            __m256i vDy1 = _mm256_sub_epi32(_mm256_load_si256((const __m256i *) (cube->locY + 8)), vWy);
                            __m256i vDsq1 = _mm256_add_epi32(_mm256_load_si256((const __m256i *) (cHoriz + 8)), _mm256_mullo_epi32(vDy1, vDy1));
                            __m256i vEv1 = _mm256_blendv_epi8(_mm256_or_si256(_mm256_slli_epi32(vDsq1, 4), vTie1), vMax256, vPadMask1);
                            first = PILLOW_FN(avx2_min_epi32_pair)(vEv0, vEv1);
                            __m256i vF = _mm256_set1_epi32(first);
                            __m256i vEv0_1 = _mm256_blendv_epi8(vEv0, vMax256, _mm256_cmpeq_epi32(vEv0, vF));
                            __m256i vEv1_1 = _mm256_blendv_epi8(vEv1, vMax256, _mm256_cmpeq_epi32(vEv1, vF));
                            second = PILLOW_FN(avx2_min_epi32_pair)(vEv0_1, vEv1_1);
#else
                            int32_t a = INT32_MAX, b = INT32_MAX;
                            int32_t xv = INT32_MAX, yv = INT32_MAX;
                            for (int32_t c = 0; c < 12; c += 2) {
                                uint32_t udy0 = (uint32_t) cube->locY[c] - (uint32_t) wy;
                                uint32_t dsq0 = (uint32_t) cHoriz[c] + udy0 * udy0;
                                int32_t ev = (int32_t) ((dsq0 << 4) | (uint32_t) (15 - c));
                                int32_t ma = a > ev ? a : ev;
                                b = b < ma ? b : ma;
                                a = a < ev ? a : ev;
                                uint32_t udy1 = (uint32_t) cube->locY[c + 1] - (uint32_t) wy;
                                uint32_t dsq1 = (uint32_t) cHoriz[c + 1] + udy1 * udy1;
                                int32_t od = (int32_t) ((dsq1 << 4) | (uint32_t) (14 - c));
                                int32_t mx = xv > od ? xv : od;
                                yv = yv < mx ? yv : mx;
                                xv = xv < od ? xv : od;
                            }
                            first = a < xv ? a : xv;
                            int32_t maxAX = a > xv ? a : xv;
                            int32_t minBY = b < yv ? b : yv;
                            second = maxAX < minBY ? maxAX : minBY;
#endif
                            int32_t k1 = (int32_t) ((uint32_t) first >> 4);
                            int32_t l1 = (int32_t) ((uint32_t) second >> 4);
                            int32_t bestC0 = 15 - (first & 15);
                            int32_t bestC1 = 15 - (second & 15);
                            int32_t k2 = cube->idx[bestC0];
                            int32_t l2 = cube->idx[bestC1];

                            int8_t kind1 = aquiferFluidKind[k2];
                            PILLOW264_ENSURE_CELL(k2, kind1);
                            int32_t lvl1 = aquiferFluidLevel[k2];
                            int8_t blockKind = (wy < lvl1) ? kind1 : 0;
                            int32_t diff01 = l1 - k1;

                            if (diff01 >= 25) {
                                if (diff01 <= 44) {
                                    int8_t kind2 = aquiferFluidKind[l2];
                                    PILLOW264_ENSURE_CELL(l2, kind2);
                                    int32_t lvl2 = aquiferFluidLevel[l2];
                                    schedFluid = (lvl1 != lvl2 || kind1 != kind2);
                                }
                                outKind = blockKind;
                            } else {
                                double d1 = 1.0 - (double) diff01 / 25.0;
                                int32_t wyM1 = wy - 1;
                                int32_t lavaBelow = (wyM1 < lavaBoundary) ? (wyM1 < lavaFluidLevel) : (globalFluidKind == 2 && wyM1 < globalFluidLevel);
                                if (blockKind == 1 && lavaBelow) {
                                    schedFluid = 1;
                                    outKind = blockKind;
                                } else {
                                    double bnCache = NAN;
                                    int8_t kind2 = aquiferFluidKind[l2];
                                    PILLOW264_ENSURE_CELL(l2, kind2);
                                    int32_t lvl2 = aquiferFluidLevel[l2];
                                    int32_t blockedByBarrier = 0;
                                    if (lvl1 != lvl2 || kind1 != kind2) {
                                        double d2 = d1 * aquifer_calc_pressure(wx, wy, wz, lvl1, kind1, lvl2, kind2,
                                                &bnCache, barrierStack, barrierXzScale, barrierYScale);
                                        if ((double) f + d2 > 0.0) {
                                            blockedByBarrier = 1;
                                        }
                                    }
                                    if (blockedByBarrier) {
                                        outKind = 4;
                                    } else {
                                        int32_t third, fourth;
#if defined(PILLOW_USE_AVX512)
                                        __mmask16 kNot12 = kNot1 & _mm512_cmpneq_epi32_mask(vEv, _mm512_set1_epi32(second));
                                        third = _mm512_mask_reduce_min_epi32(kNot12, vEv);
                                        __mmask16 kNot123 = kNot12 & _mm512_cmpneq_epi32_mask(vEv, _mm512_set1_epi32(third));
                                        fourth = _mm512_mask_reduce_min_epi32(kNot123, vEv);
#elif defined(PILLOW_USE_AVX2)
                                        __m256i vS = _mm256_set1_epi32(second);
                                        __m256i vEv0_2 = _mm256_blendv_epi8(vEv0_1, vMax256, _mm256_cmpeq_epi32(vEv0_1, vS));
                                        __m256i vEv1_2 = _mm256_blendv_epi8(vEv1_1, vMax256, _mm256_cmpeq_epi32(vEv1_1, vS));
                                        third = PILLOW_FN(avx2_min_epi32_pair)(vEv0_2, vEv1_2);
                                        __m256i vT = _mm256_set1_epi32(third);
                                        __m256i vEv0_3 = _mm256_blendv_epi8(vEv0_2, vMax256, _mm256_cmpeq_epi32(vEv0_2, vT));
                                        __m256i vEv1_3 = _mm256_blendv_epi8(vEv1_2, vMax256, _mm256_cmpeq_epi32(vEv1_2, vT));
                                        fourth = PILLOW_FN(avx2_min_epi32_pair)(vEv0_3, vEv1_3);
#else
                                        int32_t a3 = INT32_MAX, b3 = INT32_MAX;
                                        int32_t x3 = INT32_MAX, y3 = INT32_MAX;
                                        for (int32_t c = 0; c < 12; c += 2) {
                                            if (c != bestC0 && c != bestC1) {
                                                uint32_t udy0 = (uint32_t) cube->locY[c] - (uint32_t) wy;
                                                uint32_t dsq0 = (uint32_t) cHoriz[c] + udy0 * udy0;
                                                int32_t ev = (int32_t) ((dsq0 << 4) | (uint32_t) (15 - c));
                                                int32_t ma = a3 > ev ? a3 : ev;
                                                b3 = b3 < ma ? b3 : ma;
                                                a3 = a3 < ev ? a3 : ev;
                                            }
                                            int32_t c1 = c + 1;
                                            if (c1 != bestC0 && c1 != bestC1) {
                                                uint32_t udy1 = (uint32_t) cube->locY[c1] - (uint32_t) wy;
                                                uint32_t dsq1 = (uint32_t) cHoriz[c1] + udy1 * udy1;
                                                int32_t od = (int32_t) ((dsq1 << 4) | (uint32_t) (14 - c));
                                                int32_t mx = x3 > od ? x3 : od;
                                                y3 = y3 < mx ? y3 : mx;
                                                x3 = x3 < od ? x3 : od;
                                            }
                                        }
                                        third = a3 < x3 ? a3 : x3;
                                        int32_t max3 = a3 > x3 ? a3 : x3;
                                        int32_t min3 = b3 < y3 ? b3 : y3;
                                        fourth = max3 < min3 ? max3 : min3;
#endif
                                        int32_t i2 = (int32_t) ((uint32_t) third >> 4);
                                        int32_t j2 = (int32_t) ((uint32_t) fourth >> 4);
                                        int32_t i3 = cube->idx[15 - (third & 15)];
                                        int32_t j3 = cube->idx[15 - (fourth & 15)];

                                        double d3 = aquifer_similarity(k1, i2);
                                        double d5 = aquifer_similarity(l1, i2);
                                        int32_t flag = (lvl1 != lvl2 || kind1 != kind2);
                                        int32_t needThird = d3 > 0.0 || d5 > 0.0 || (!flag && (d3 >= FLOWING_UPDATE_SIM || d5 >= FLOWING_UPDATE_SIM));
                                        if (!needThird) {
                                            schedFluid = flag;
                                            outKind = blockKind;
                                        } else {
                                            int8_t kind3 = aquiferFluidKind[i3];
                                            PILLOW264_ENSURE_CELL(i3, kind3);
                                            int32_t lvl3 = aquiferFluidLevel[i3];
                                            if (d3 > 0.0 && (lvl1 != lvl3 || kind1 != kind3)) {
                                                double d4 = d1 * d3 * aquifer_calc_pressure(wx, wy, wz, lvl1, kind1, lvl3, kind3,
                                                        &bnCache, barrierStack, barrierXzScale, barrierYScale);
                                                if ((double) f + d4 > 0.0) {
                                                    blockedByBarrier = 1;
                                                }
                                            }
                                            if (!blockedByBarrier && d5 > 0.0 && (lvl2 != lvl3 || kind2 != kind3)) {
                                                double d6 = d1 * d5 * aquifer_calc_pressure(wx, wy, wz, lvl2, kind2, lvl3, kind3,
                                                        &bnCache, barrierStack, barrierXzScale, barrierYScale);
                                                if ((double) f + d6 > 0.0) {
                                                    blockedByBarrier = 1;
                                                }
                                            }
                                            if (blockedByBarrier) {
                                                outKind = 4;
                                            } else {
                                                int32_t flag1 = (d5 >= FLOWING_UPDATE_SIM) && (lvl2 != lvl3 || kind2 != kind3);
                                                int32_t flag2 = (d3 >= FLOWING_UPDATE_SIM) && (lvl1 != lvl3 || kind1 != kind3);
                                                if (!flag && !flag1 && !flag2) {
                                                    if (d3 >= FLOWING_UPDATE_SIM && aquifer_similarity(k1, j2) >= FLOWING_UPDATE_SIM) {
                                                        int8_t kind4 = aquiferFluidKind[j3];
                                                        PILLOW264_ENSURE_CELL(j3, kind4);
                                                        schedFluid = (lvl1 != aquiferFluidLevel[j3] || kind1 != kind4);
                                                    }
                                                } else {
                                                    schedFluid = 1;
                                                }
                                                outKind = blockKind;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (outKind == 4) {
                        outBlocks[colBase + ry] = 1;
                        if (outColumnMaxYs[maxYIdx] < ry) {
                            outColumnMaxYs[maxYIdx] = ry;
                        }
                        if ((uint32_t) sIdx < (uint32_t) secCount) {
                            ++outSectionSolidCounts[sIdx];
                        }
                    } else if (outKind == 1) {
                        outBlocks[colBase + ry] = (uint8_t) (schedFluid ? (2 | 0x10) : 2);
                        if (schedFluid) {
                            outColHasFluids[colXZ] = 1;
                        }
                        if (outColumnMaxYs[maxYIdx] < ry) {
                            outColumnMaxYs[maxYIdx] = ry;
                        }
                    } else if (outKind == 2) {
                        outBlocks[colBase + ry] = (uint8_t) (schedFluid ? (3 | 0x10) : 3);
                        if (schedFluid) {
                            outColHasFluids[colXZ] = 1;
                        }
                        if (outColumnMaxYs[maxYIdx] < ry) {
                            outColumnMaxYs[maxYIdx] = ry;
                        }
                    } else {
                        outBlocks[colBase + ry] = 0;
                    }
                }
            }
            }
        }
    }

#undef PILLOW264_ENSURE_CELL
#undef PILLOW264_PAUSE

    cursorState[0] = numSlices; cursorState[1] = 0; cursorState[2] = 0; cursorState[3] = 0; cursorState[4] = -1;
    return 0;
}

/*
 * Wave 22: Bit-exact 16x16x16 per-block biome Voronoi upscaler + first-encounter palette
 * builder + 1..6-bit uint64_t SimpleBitStorage packer for 26.4.1 CachedChunkBiomeResolver.
 */
static inline double PILLOW_FN(biome_get_fiddle)(uint64_t rval) {
    double d0 = (double) ((uint32_t) ((rval >> 24) & UINT64_C(1023))) * (1.0 / 1024.0);
    return (d0 - 0.5) * 0.9;
}

static inline void PILLOW_FN(biome_ensure_fiddle)(
        int32_t idx, int32_t wx, int32_t wy, int32_t wz,
        uint64_t seed, uint64_t seedBase,
        double *fiddleX, double *fiddleY, double *fiddleZ, uint8_t *valid) {
    if (valid[idx]) return;
    const uint64_t MULT = UINT64_C(6364136223846793005);
    const uint64_t INC = UINT64_C(1442695040888963407);
    uint64_t s = seedBase + (uint64_t) (int64_t) wx;
    s = s * (s * MULT + INC) + (uint64_t) (int64_t) wy;
    s = s * (s * MULT + INC) + (uint64_t) (int64_t) wz;
    s = s * (s * MULT + INC) + (uint64_t) (int64_t) wx;
    s = s * (s * MULT + INC) + (uint64_t) (int64_t) wy;
    s = s * (s * MULT + INC) + (uint64_t) (int64_t) wz;
    fiddleX[idx] = PILLOW_FN(biome_get_fiddle)(s);
    s = s * (s * MULT + INC) + seed;
    fiddleY[idx] = PILLOW_FN(biome_get_fiddle)(s);
    s = s * (s * MULT + INC) + seed;
    fiddleZ[idx] = PILLOW_FN(biome_get_fiddle)(s);
    valid[idx] = 1;
}

static inline uint64_t PILLOW_FN(spread_bits_32_to_64)(uint32_t x) {
    uint64_t v = (uint64_t) x;
    v = (v | (v << 16)) & UINT64_C(0x0000FFFF0000FFFF);
    v = (v | (v << 8))  & UINT64_C(0x00FF00FF00FF00FF);
    v = (v | (v << 4))  & UINT64_C(0x0F0F0F0F0F0F0F0F);
    v = (v | (v << 2))  & UINT64_C(0x3333333333333333);
    v = (v | (v << 1))  & UINT64_C(0x5555555555555555);
    return v;
}

#if defined(PILLOW_USE_AVX512)
static inline int32_t PILLOW_FN(biome_winner_avx512)(__m512d vDist) {
    __m256d lo4 = _mm512_castpd512_pd256(vDist);
    __m256d hi4 = _mm512_extractf64x4_pd(vDist, 1);
    __m256d m4 = _mm256_min_pd(lo4, hi4);
    __m128d lo2 = _mm256_castpd256_pd128(m4);
    __m128d hi2 = _mm256_extractf128_pd(m4, 1);
    __m128d m2 = _mm_min_pd(lo2, hi2);
    __m128d m1 = _mm_min_sd(m2, _mm_unpackhi_pd(m2, m2));
    __mmask8 eq = _mm512_cmp_pd_mask(vDist, _mm512_broadcastsd_pd(m1), _CMP_EQ_OQ);
    return __builtin_ctz((uint32_t) eq);
}
#endif

int32_t PILLOW_FN(pillow_fill_264_biomes)(
        const int32_t *cellBiomeIdx,
        int32_t minQuartX, int32_t secMinQuartY, int32_t minQuartZ,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int64_t fiddleSeed,
        int32_t origBits,
        int32_t initialBiomeIdx,
        int32_t *outPaletteOrder,
        int32_t *outPaletteSize,
        uint64_t *outRawLongs) {
    if (!cellBiomeIdx || !outPaletteOrder || !outPaletteSize || !outRawLongs
            || origBits < 1 || origBits > 6
            || initialBiomeIdx < 0 || initialBiomeIdx >= 64) {
        return -1;
    }
    const int32_t maxPalEntries = 1 << origBits;
    for (int32_t i = 0; i < 216; ++i) {
        if ((uint32_t) cellBiomeIdx[i] >= 64u) {
            return -1;
        }
    }
    /* Verify section-aligned quart origin matches CachedChunkBiomeResolver.fillWithQueryCellToIds */
    if (ashr_i32(minBlockX - 2, 2) != minQuartX
            || ashr_i32(minBlockY - 2, 2) != secMinQuartY
            || ashr_i32(minBlockZ - 2, 2) != minQuartZ) {
        return -1;
    }
    /* Confirm cell start/end alignment across all 5 interpolation bands */
    static const int32_t CELL_START[5] = { 0, 2, 6, 10, 14 };
    static const int32_t CELL_END[5] = { 1, 5, 9, 13, 15 };
    for (int32_t q = 0; q < 5; ++q) {
        if (ashr_i32(minBlockX + CELL_START[q] - 2, 2) - minQuartX != q
                || ashr_i32(minBlockY + CELL_START[q] - 2, 2) - secMinQuartY != q
                || ashr_i32(minBlockZ + CELL_START[q] - 2, 2) - minQuartZ != q) {
            return -1;
        }
    }

    int32_t biomeToPal[64];
    for (int32_t i = 0; i < 64; ++i) {
        biomeToPal[i] = -1;
    }
    biomeToPal[initialBiomeIdx] = 0;
    outPaletteOrder[0] = initialBiomeIdx;
    int32_t palCount = 1;

    uint8_t ids[4096];
    double fiddleX[216], fiddleY[216], fiddleZ[216];
    uint8_t fiddleValid[216];
    memset(fiddleValid, 0, sizeof(fiddleValid));

    const uint64_t seed = (uint64_t) fiddleSeed;
    const uint64_t seedBase = seed * (seed * UINT64_C(6364136223846793005) + UINT64_C(1442695040888963407));

    for (int32_t qx = 0; qx < 5; ++qx) {
        const int32_t fromX = CELL_START[qx];
        const int32_t toX = CELL_END[qx];
        for (int32_t qz = 0; qz < 5; ++qz) {
            const int32_t fromZ = CELL_START[qz];
            const int32_t toZ = CELL_END[qz];
            for (int32_t qy = 0; qy < 5; ++qy) {
                const int32_t fromY = CELL_START[qy];
                const int32_t toY = CELL_END[qy];

                const int32_t i0 = (qx * 6 + qz) * 6 + qy;
                const int32_t i1 = i0 + 6;
                const int32_t i2 = i0 + 1;
                const int32_t i3 = i1 + 1;
                const int32_t i4 = i0 + 36;
                const int32_t i5 = i4 + 6;
                const int32_t i6 = i4 + 1;
                const int32_t i7 = i5 + 1;

                const int32_t b0 = cellBiomeIdx[i0];
                const int32_t b1 = cellBiomeIdx[i1];
                const int32_t b2 = cellBiomeIdx[i2];
                const int32_t b3 = cellBiomeIdx[i3];
                const int32_t b4 = cellBiomeIdx[i4];
                const int32_t b5 = cellBiomeIdx[i5];
                const int32_t b6 = cellBiomeIdx[i6];
                const int32_t b7 = cellBiomeIdx[i7];

                if (b0 == b1 && b0 == b2 && b0 == b3 && b0 == b4 && b0 == b5 && b0 == b6 && b0 == b7) {
                    int32_t pid = biomeToPal[b0];
                    if (pid < 0) {
                        if (palCount >= maxPalEntries) return -1;
                        pid = palCount++;
                        biomeToPal[b0] = pid;
                        outPaletteOrder[pid] = b0;
                    }
                    const uint8_t pidByte = (uint8_t) pid;
                    if (toX - fromX == 3) {
                        uint32_t pid4 = (uint32_t) pidByte * UINT32_C(0x01010101);
                        for (int32_t ly = fromY; ly <= toY; ++ly) {
                            const int32_t yBase = ly << 8;
                            for (int32_t lz = fromZ; lz <= toZ; ++lz) {
                                memcpy(ids + (yBase | (lz << 4) | fromX), &pid4, 4);
                            }
                        }
                    } else {
                        for (int32_t ly = fromY; ly <= toY; ++ly) {
                            const int32_t yBase = ly << 8;
                            for (int32_t lz = fromZ; lz <= toZ; ++lz) {
                                const int32_t rowBase = yBase | (lz << 4);
                                for (int32_t lx = fromX; lx <= toX; ++lx) {
                                    ids[rowBase | lx] = pidByte;
                                }
                            }
                        }
                    }
                    continue;
                }

                const int32_t wqx = minQuartX + qx;
                const int32_t wqy = secMinQuartY + qy;
                const int32_t wqz = minQuartZ + qz;
                PILLOW_FN(biome_ensure_fiddle)(i0, wqx, wqy, wqz, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i1, wqx, wqy, wqz + 1, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i2, wqx, wqy + 1, wqz, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i3, wqx, wqy + 1, wqz + 1, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i4, wqx + 1, wqy, wqz, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i5, wqx + 1, wqy, wqz + 1, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i6, wqx + 1, wqy + 1, wqz, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);
                PILLOW_FN(biome_ensure_fiddle)(i7, wqx + 1, wqy + 1, wqz + 1, seed, seedBase, fiddleX, fiddleY, fiddleZ, fiddleValid);

                const int32_t cb[8] = { b0, b1, b2, b3, b4, b5, b6, b7 };
#if defined(PILLOW_USE_AVX512) || defined(PILLOW_USE_AVX2)
                const int32_t p0 = biomeToPal[b0], p1 = biomeToPal[b1], p2 = biomeToPal[b2], p3 = biomeToPal[b3];
                const int32_t p4 = biomeToPal[b4], p5 = biomeToPal[b5], p6 = biomeToPal[b6], p7 = biomeToPal[b7];
                const int32_t allMapped = ((p0 | p1 | p2 | p3 | p4 | p5 | p6 | p7) >= 0);
                const uint8_t cPid[8] = {
                    (uint8_t) p0, (uint8_t) p1, (uint8_t) p2, (uint8_t) p3,
                    (uint8_t) p4, (uint8_t) p5, (uint8_t) p6, (uint8_t) p7
                };
                const int32_t yCount = toY - fromY + 1;
#endif

#if defined(PILLOW_USE_AVX512)
                const __m512d vFx = _mm512_setr_pd(
                        fiddleX[i0], fiddleX[i1], fiddleX[i2], fiddleX[i3],
                        fiddleX[i4], fiddleX[i5], fiddleX[i6], fiddleX[i7]);
                const __m512d vFy = _mm512_setr_pd(
                        fiddleY[i0], fiddleY[i1], fiddleY[i2], fiddleY[i3],
                        fiddleY[i4], fiddleY[i5], fiddleY[i6], fiddleY[i7]);
                const __m512d vFz = _mm512_setr_pd(
                        fiddleZ[i0], fiddleZ[i1], fiddleZ[i2], fiddleZ[i3],
                        fiddleZ[i4], fiddleZ[i5], fiddleZ[i6], fiddleZ[i7]);
                const __m512d vOffX = _mm512_setr_pd(0.0, 0.0, 0.0, 0.0, -1.0, -1.0, -1.0, -1.0);
                const __m512d vOffY = _mm512_setr_pd(0.0, 0.0, -1.0, -1.0, 0.0, 0.0, -1.0, -1.0);
                const __m512d vOffZ = _mm512_setr_pd(0.0, -1.0, 0.0, -1.0, 0.0, -1.0, 0.0, -1.0);

                __m512d vY2Arr[4];
                for (int32_t iy = 0; iy < yCount; ++iy) {
                    const double d1 = (double) ((minBlockY + fromY + iy - 2) & 3) * 0.25;
                    __m512d vDy = _mm512_add_pd(_mm512_add_pd(_mm512_set1_pd(d1), vOffY), vFy);
                    vY2Arr[iy] = _mm512_mul_pd(vDy, vDy);
                }

                if (allMapped && yCount == 4) {
                    const __m512d vy0 = vY2Arr[0], vy1 = vY2Arr[1], vy2 = vY2Arr[2], vy3 = vY2Arr[3];
                    const int32_t yBase0 = fromY << 8;
                    const int32_t yBase1 = (fromY + 1) << 8;
                    const int32_t yBase2 = (fromY + 2) << 8;
                    const int32_t yBase3 = (fromY + 3) << 8;
                    for (int32_t lx = fromX; lx <= toX; ++lx) {
                        const double d0 = (double) ((minBlockX + lx - 2) & 3) * 0.25;
                        __m512d vDx = _mm512_add_pd(_mm512_add_pd(_mm512_set1_pd(d0), vOffX), vFx);
                        __m512d vX2 = _mm512_mul_pd(vDx, vDx);
                        __m512d vXY0 = _mm512_add_pd(vX2, vy0);
                        __m512d vXY1 = _mm512_add_pd(vX2, vy1);
                        __m512d vXY2 = _mm512_add_pd(vX2, vy2);
                        __m512d vXY3 = _mm512_add_pd(vX2, vy3);
                        for (int32_t lz = fromZ; lz <= toZ; ++lz) {
                            const double d2 = (double) ((minBlockZ + lz - 2) & 3) * 0.25;
                            __m512d vDz = _mm512_add_pd(_mm512_add_pd(_mm512_set1_pd(d2), vOffZ), vFz);
                            __m512d vZ2 = _mm512_mul_pd(vDz, vDz);
                            const int32_t zxBase = (lz << 4) | lx;
                            ids[yBase0 | zxBase] = cPid[PILLOW_FN(biome_winner_avx512)(_mm512_add_pd(vXY0, vZ2))];
                            ids[yBase1 | zxBase] = cPid[PILLOW_FN(biome_winner_avx512)(_mm512_add_pd(vXY1, vZ2))];
                            ids[yBase2 | zxBase] = cPid[PILLOW_FN(biome_winner_avx512)(_mm512_add_pd(vXY2, vZ2))];
                            ids[yBase3 | zxBase] = cPid[PILLOW_FN(biome_winner_avx512)(_mm512_add_pd(vXY3, vZ2))];
                        }
                    }
                } else {
                    for (int32_t lx = fromX; lx <= toX; ++lx) {
                        const double d0 = (double) ((minBlockX + lx - 2) & 3) * 0.25;
                        __m512d vDx = _mm512_add_pd(_mm512_add_pd(_mm512_set1_pd(d0), vOffX), vFx);
                        __m512d vX2 = _mm512_mul_pd(vDx, vDx);
                        for (int32_t lz = fromZ; lz <= toZ; ++lz) {
                            const double d2 = (double) ((minBlockZ + lz - 2) & 3) * 0.25;
                            __m512d vDz = _mm512_add_pd(_mm512_add_pd(_mm512_set1_pd(d2), vOffZ), vFz);
                            __m512d vZ2 = _mm512_mul_pd(vDz, vDz);
                            const int32_t zxBase = (lz << 4) | lx;
                            for (int32_t iy = 0; iy < yCount; ++iy) {
                                int32_t winner = PILLOW_FN(biome_winner_avx512)(_mm512_add_pd(_mm512_add_pd(vX2, vY2Arr[iy]), vZ2));
                                int32_t pid;
                                if (allMapped) {
                                    pid = cPid[winner];
                                } else {
                                    int32_t wb = cb[winner];
                                    pid = biomeToPal[wb];
                                    if (pid < 0) {
                                        if (palCount >= maxPalEntries) return -1;
                                        pid = palCount++;
                                        biomeToPal[wb] = pid;
                                        outPaletteOrder[pid] = wb;
                                    }
                                }
                                ids[((fromY + iy) << 8) | zxBase] = (uint8_t) pid;
                            }
                        }
                    }
                }
#elif defined(PILLOW_USE_AVX2)
                const __m256d vFx0 = _mm256_setr_pd(fiddleX[i0], fiddleX[i1], fiddleX[i2], fiddleX[i3]);
                const __m256d vFx1 = _mm256_setr_pd(fiddleX[i4], fiddleX[i5], fiddleX[i6], fiddleX[i7]);
                const __m256d vFy0 = _mm256_setr_pd(fiddleY[i0], fiddleY[i1], fiddleY[i2], fiddleY[i3]);
                const __m256d vFy1 = _mm256_setr_pd(fiddleY[i4], fiddleY[i5], fiddleY[i6], fiddleY[i7]);
                const __m256d vFz0 = _mm256_setr_pd(fiddleZ[i0], fiddleZ[i1], fiddleZ[i2], fiddleZ[i3]);
                const __m256d vFz1 = _mm256_setr_pd(fiddleZ[i4], fiddleZ[i5], fiddleZ[i6], fiddleZ[i7]);
                const __m256d vOffY = _mm256_setr_pd(0.0, 0.0, -1.0, -1.0);
                const __m256d vOffZ = _mm256_setr_pd(0.0, -1.0, 0.0, -1.0);

                __m256d vY20Arr[4], vY21Arr[4];
                for (int32_t iy = 0; iy < yCount; ++iy) {
                    const double d1 = (double) ((minBlockY + fromY + iy - 2) & 3) * 0.25;
                    __m256d vD1 = _mm256_add_pd(_mm256_set1_pd(d1), vOffY);
                    __m256d vDy0 = _mm256_add_pd(vD1, vFy0);
                    __m256d vDy1 = _mm256_add_pd(vD1, vFy1);
                    vY20Arr[iy] = _mm256_mul_pd(vDy0, vDy0);
                    vY21Arr[iy] = _mm256_mul_pd(vDy1, vDy1);
                }

                for (int32_t lx = fromX; lx <= toX; ++lx) {
                    const double d0 = (double) ((minBlockX + lx - 2) & 3) * 0.25;
                    __m256d vDx0 = _mm256_add_pd(_mm256_set1_pd(d0), vFx0);
                    __m256d vDx1 = _mm256_add_pd(_mm256_set1_pd(d0 - 1.0), vFx1);
                    __m256d vX20 = _mm256_mul_pd(vDx0, vDx0);
                    __m256d vX21 = _mm256_mul_pd(vDx1, vDx1);
                    for (int32_t lz = fromZ; lz <= toZ; ++lz) {
                        const double d2 = (double) ((minBlockZ + lz - 2) & 3) * 0.25;
                        __m256d vD2 = _mm256_add_pd(_mm256_set1_pd(d2), vOffZ);
                        __m256d vDz0 = _mm256_add_pd(vD2, vFz0);
                        __m256d vDz1 = _mm256_add_pd(vD2, vFz1);
                        __m256d vZ20 = _mm256_mul_pd(vDz0, vDz0);
                        __m256d vZ21 = _mm256_mul_pd(vDz1, vDz1);
                        const int32_t zxBase = (lz << 4) | lx;
                        for (int32_t iy = 0; iy < yCount; ++iy) {
                            __m256d vDist0 = _mm256_add_pd(_mm256_add_pd(vX20, vY20Arr[iy]), vZ20);
                            __m256d vDist1 = _mm256_add_pd(_mm256_add_pd(vX21, vY21Arr[iy]), vZ21);

                            __m256d m4 = _mm256_min_pd(vDist0, vDist1);
                            __m128d lo2 = _mm256_castpd256_pd128(m4);
                            __m128d hi2 = _mm256_extractf128_pd(m4, 1);
                            __m128d m2 = _mm_min_pd(lo2, hi2);
                            __m128d m1 = _mm_min_sd(m2, _mm_unpackhi_pd(m2, m2));
                            __m256d vMin = _mm256_broadcastsd_pd(m1);
                            uint32_t eq = (uint32_t) _mm256_movemask_pd(_mm256_cmp_pd(vDist0, vMin, _CMP_EQ_OQ))
                                    | ((uint32_t) _mm256_movemask_pd(_mm256_cmp_pd(vDist1, vMin, _CMP_EQ_OQ)) << 4);
                            int32_t winner = __builtin_ctz(eq);
                            int32_t pid;
                            if (allMapped) {
                                pid = cPid[winner];
                            } else {
                                int32_t wb = cb[winner];
                                pid = biomeToPal[wb];
                                if (pid < 0) {
                                    if (palCount >= maxPalEntries) return -1;
                                    pid = palCount++;
                                    biomeToPal[wb] = pid;
                                    outPaletteOrder[pid] = wb;
                                }
                            }
                            ids[((fromY + iy) << 8) | zxBase] = (uint8_t) pid;
                        }
                    }
                }
#else
                const double fx0 = fiddleX[i0], fy0 = fiddleY[i0], fz0 = fiddleZ[i0];
                const double fx1 = fiddleX[i1], fy1 = fiddleY[i1], fz1 = fiddleZ[i1];
                const double fx2 = fiddleX[i2], fy2 = fiddleY[i2], fz2 = fiddleZ[i2];
                const double fx3 = fiddleX[i3], fy3 = fiddleY[i3], fz3 = fiddleZ[i3];
                const double fx4 = fiddleX[i4], fy4 = fiddleY[i4], fz4 = fiddleZ[i4];
                const double fx5 = fiddleX[i5], fy5 = fiddleY[i5], fz5 = fiddleZ[i5];
                const double fx6 = fiddleX[i6], fy6 = fiddleY[i6], fz6 = fiddleZ[i6];
                const double fx7 = fiddleX[i7], fy7 = fiddleY[i7], fz7 = fiddleZ[i7];

                for (int32_t lx = fromX; lx <= toX; ++lx) {
                    const double d0 = (double) ((minBlockX + lx - 2) & 3) * 0.25;
                    const double d0m = d0 - 1.0;
                    const double x0 = (d0 + fx0) * (d0 + fx0);
                    const double x1 = (d0 + fx1) * (d0 + fx1);
                    const double x2 = (d0 + fx2) * (d0 + fx2);
                    const double x3 = (d0 + fx3) * (d0 + fx3);
                    const double x4 = (d0m + fx4) * (d0m + fx4);
                    const double x5 = (d0m + fx5) * (d0m + fx5);
                    const double x6 = (d0m + fx6) * (d0m + fx6);
                    const double x7 = (d0m + fx7) * (d0m + fx7);
                    for (int32_t lz = fromZ; lz <= toZ; ++lz) {
                        const double d2 = (double) ((minBlockZ + lz - 2) & 3) * 0.25;
                        const double d2m = d2 - 1.0;
                        const double z0 = (d2 + fz0) * (d2 + fz0);
                        const double z1 = (d2m + fz1) * (d2m + fz1);
                        const double z2 = (d2 + fz2) * (d2 + fz2);
                        const double z3 = (d2m + fz3) * (d2m + fz3);
                        const double z4 = (d2 + fz4) * (d2 + fz4);
                        const double z5 = (d2m + fz5) * (d2m + fz5);
                        const double z6 = (d2 + fz6) * (d2 + fz6);
                        const double z7 = (d2m + fz7) * (d2m + fz7);
                        const int32_t zxBase = (lz << 4) | lx;
                        for (int32_t ly = fromY; ly <= toY; ++ly) {
                            const double d1 = (double) ((minBlockY + ly - 2) & 3) * 0.25;
                            const double d1m = d1 - 1.0;
                            double best = (x0 + (d1 + fy0) * (d1 + fy0)) + z0;
                            int32_t winner = 0;
                            double c;
                            if (best > (c = (x1 + (d1 + fy1) * (d1 + fy1)) + z1))   { best = c; winner = 1; }
                            if (best > (c = (x2 + (d1m + fy2) * (d1m + fy2)) + z2)) { best = c; winner = 2; }
                            if (best > (c = (x3 + (d1m + fy3) * (d1m + fy3)) + z3)) { best = c; winner = 3; }
                            if (best > (c = (x4 + (d1 + fy4) * (d1 + fy4)) + z4))   { best = c; winner = 4; }
                            if (best > (c = (x5 + (d1 + fy5) * (d1 + fy5)) + z5))   { best = c; winner = 5; }
                            if (best > (c = (x6 + (d1m + fy6) * (d1m + fy6)) + z6)) { best = c; winner = 6; }
                            if (best > (c = (x7 + (d1m + fy7) * (d1m + fy7)) + z7)) { winner = 7; }
                            int32_t wb = cb[winner];
                            int32_t pid = biomeToPal[wb];
                            if (pid < 0) {
                                if (palCount >= maxPalEntries) return -1;
                                pid = palCount++;
                                biomeToPal[wb] = pid;
                                outPaletteOrder[pid] = wb;
                            }
                            ids[(ly << 8) | zxBase] = (uint8_t) pid;
                        }
                    }
                }
#endif
            }
        }
    }

    *outPaletteSize = palCount;

    /* Pack 4096 palette IDs directly into SimpleBitStorage uint64_t words */
    if (origBits == 1) {
#if defined(PILLOW_USE_AVX512)
        const __m512i vBit0 = _mm512_set1_epi8(1);
        for (int32_t w = 0, i = 0; w < 64; ++w, i += 64) {
            outRawLongs[w] = (uint64_t) _mm512_test_epi8_mask(_mm512_loadu_si512((const void *) (ids + i)), vBit0);
        }
#elif defined(PILLOW_USE_AVX2)
        for (int32_t w = 0, i = 0; w < 64; ++w, i += 64) {
            __m256i v0 = _mm256_loadu_si256((const __m256i *) (ids + i));
            __m256i v1 = _mm256_loadu_si256((const __m256i *) (ids + i + 32));
            uint32_t lo = (uint32_t) _mm256_movemask_epi8(_mm256_slli_epi16(v0, 7));
            uint32_t hi = (uint32_t) _mm256_movemask_epi8(_mm256_slli_epi16(v1, 7));
            outRawLongs[w] = (uint64_t) lo | ((uint64_t) hi << 32);
        }
#else
        for (int32_t w = 0, i = 0; w < 64; ++w, i += 64) {
            uint64_t v = 0ULL;
            for (int32_t k = 0; k < 64; ++k) {
                v |= ((uint64_t) (ids[i + k] & 1u)) << k;
            }
            outRawLongs[w] = v;
        }
#endif
        return 64;
    }
    if (origBits == 2) {
#if defined(PILLOW_USE_AVX512)
        const __m512i vBit0 = _mm512_set1_epi8(1);
        const __m512i vBit1 = _mm512_set1_epi8(2);
        for (int32_t w = 0, i = 0; w < 128; w += 2, i += 64) {
            __m512i v = _mm512_loadu_si512((const void *) (ids + i));
            uint64_t m0 = (uint64_t) _mm512_test_epi8_mask(v, vBit0);
            uint64_t m1 = (uint64_t) _mm512_test_epi8_mask(v, vBit1);
            outRawLongs[w] = PILLOW_FN(spread_bits_32_to_64)((uint32_t) m0)
                    | (PILLOW_FN(spread_bits_32_to_64)((uint32_t) m1) << 1);
            outRawLongs[w + 1] = PILLOW_FN(spread_bits_32_to_64)((uint32_t) (m0 >> 32))
                    | (PILLOW_FN(spread_bits_32_to_64)((uint32_t) (m1 >> 32)) << 1);
        }
#elif defined(PILLOW_USE_AVX2)
        for (int32_t w = 0, i = 0; w < 128; ++w, i += 32) {
            __m256i v = _mm256_loadu_si256((const __m256i *) (ids + i));
            uint32_t m0 = (uint32_t) _mm256_movemask_epi8(_mm256_slli_epi16(v, 7));
            uint32_t m1 = (uint32_t) _mm256_movemask_epi8(_mm256_slli_epi16(v, 6));
            outRawLongs[w] = PILLOW_FN(spread_bits_32_to_64)(m0)
                    | (PILLOW_FN(spread_bits_32_to_64)(m1) << 1);
        }
#else
        for (int32_t w = 0, i = 0; w < 128; ++w, i += 32) {
            uint64_t v = 0ULL;
            for (int32_t k = 0; k < 32; ++k) {
                v |= ((uint64_t) (ids[i + k] & 3u)) << (k << 1);
            }
            outRawLongs[w] = v;
        }
#endif
        return 128;
    }
    if (origBits == 3) {
        int32_t i = 0;
        for (int32_t w = 0; w < 195; ++w, i += 21) {
            uint64_t v = 0ULL;
            for (int32_t k = 0; k < 21; ++k) {
                v |= ((uint64_t) (ids[i + k] & 7u)) << (k * 3);
            }
            outRawLongs[w] = v;
        }
        outRawLongs[195] = (uint64_t) (ids[4095] & 7u);
        return 196;
    }
    if (origBits == 4) {
        for (int32_t w = 0, i = 0; w < 256; ++w, i += 16) {
            outRawLongs[w] =
                    ((uint64_t) (ids[i] & 15u))
                  | (((uint64_t) (ids[i + 1] & 15u)) << 4)
                  | (((uint64_t) (ids[i + 2] & 15u)) << 8)
                  | (((uint64_t) (ids[i + 3] & 15u)) << 12)
                  | (((uint64_t) (ids[i + 4] & 15u)) << 16)
                  | (((uint64_t) (ids[i + 5] & 15u)) << 20)
                  | (((uint64_t) (ids[i + 6] & 15u)) << 24)
                  | (((uint64_t) (ids[i + 7] & 15u)) << 28)
                  | (((uint64_t) (ids[i + 8] & 15u)) << 32)
                  | (((uint64_t) (ids[i + 9] & 15u)) << 36)
                  | (((uint64_t) (ids[i + 10] & 15u)) << 40)
                  | (((uint64_t) (ids[i + 11] & 15u)) << 44)
                  | (((uint64_t) (ids[i + 12] & 15u)) << 48)
                  | (((uint64_t) (ids[i + 13] & 15u)) << 52)
                  | (((uint64_t) (ids[i + 14] & 15u)) << 56)
                  | (((uint64_t) (ids[i + 15] & 15u)) << 60);
        }
        return 256;
    }
    if (origBits == 5) {
        int32_t i = 0;
        for (int32_t w = 0; w < 341; ++w, i += 12) {
            outRawLongs[w] =
                    ((uint64_t) (ids[i] & 31u))
                  | (((uint64_t) (ids[i + 1] & 31u)) << 5)
                  | (((uint64_t) (ids[i + 2] & 31u)) << 10)
                  | (((uint64_t) (ids[i + 3] & 31u)) << 15)
                  | (((uint64_t) (ids[i + 4] & 31u)) << 20)
                  | (((uint64_t) (ids[i + 5] & 31u)) << 25)
                  | (((uint64_t) (ids[i + 6] & 31u)) << 30)
                  | (((uint64_t) (ids[i + 7] & 31u)) << 35)
                  | (((uint64_t) (ids[i + 8] & 31u)) << 40)
                  | (((uint64_t) (ids[i + 9] & 31u)) << 45)
                  | (((uint64_t) (ids[i + 10] & 31u)) << 50)
                  | (((uint64_t) (ids[i + 11] & 31u)) << 55);
        }
        outRawLongs[341] =
                ((uint64_t) (ids[4092] & 31u))
              | (((uint64_t) (ids[4093] & 31u)) << 5)
              | (((uint64_t) (ids[4094] & 31u)) << 10)
              | (((uint64_t) (ids[4095] & 31u)) << 15);
        return 342;
    }
    /* origBits == 6 */
    int32_t i = 0;
    for (int32_t w = 0; w < 409; ++w, i += 10) {
        outRawLongs[w] =
                ((uint64_t) (ids[i] & 63u))
              | (((uint64_t) (ids[i + 1] & 63u)) << 6)
              | (((uint64_t) (ids[i + 2] & 63u)) << 12)
              | (((uint64_t) (ids[i + 3] & 63u)) << 18)
              | (((uint64_t) (ids[i + 4] & 63u)) << 24)
              | (((uint64_t) (ids[i + 5] & 63u)) << 30)
              | (((uint64_t) (ids[i + 6] & 63u)) << 36)
              | (((uint64_t) (ids[i + 7] & 63u)) << 42)
              | (((uint64_t) (ids[i + 8] & 63u)) << 48)
              | (((uint64_t) (ids[i + 9] & 63u)) << 54);
    }
    outRawLongs[409] =
            ((uint64_t) (ids[4090] & 63u))
          | (((uint64_t) (ids[4091] & 63u)) << 6)
          | (((uint64_t) (ids[4092] & 63u)) << 12)
          | (((uint64_t) (ids[4093] & 63u)) << 18)
          | (((uint64_t) (ids[4094] & 63u)) << 24)
          | (((uint64_t) (ids[4095] & 63u)) << 30);
    return 410;
}

/*
 * Wave 22: Bit-exact IEEE-754 Min/Max density volume combiner (full or Y-shrunk).
 * Preserves exact Java semantics: `if (rhs < out) out = rhs` (or `>` for isMax != 0),
 * keeping `out` on NaN or signed-zero ties.
 */
void PILLOW_FN(pillow_density_minmax)(
        float *out,
        const float *rhs,
        int32_t columns,
        int32_t sizeY,
        int32_t y0,
        int32_t subSizeY,
        int32_t isMax) {
    if (!out || !rhs || columns <= 0 || sizeY <= 0 || subSizeY <= 0 || y0 < 0
            || (int64_t) y0 + (int64_t) subSizeY > (int64_t) sizeY
            || (int64_t) columns * (int64_t) sizeY > (int64_t) INT32_MAX) {
        return;
    }
    if (y0 == 0 && subSizeY == sizeY) {
        int32_t len = columns * sizeY;
        int32_t i = 0;
        if (isMax) {
#if defined(PILLOW_USE_AVX512)
            for (; i <= len - 16; i += 16) {
                __m512 vo = _mm512_loadu_ps(out + i);
                __m512 vr = _mm512_loadu_ps(rhs + i);
                __mmask16 m = _mm512_cmp_ps_mask(vr, vo, _CMP_GT_OQ);
                _mm512_storeu_ps(out + i, _mm512_mask_mov_ps(vo, m, vr));
            }
#endif
#if defined(PILLOW_USE_AVX2)
            for (; i <= len - 8; i += 8) {
                __m256 vo = _mm256_loadu_ps(out + i);
                __m256 vr = _mm256_loadu_ps(rhs + i);
                __m256 m = _mm256_cmp_ps(vr, vo, _CMP_GT_OQ);
                _mm256_storeu_ps(out + i, _mm256_blendv_ps(vo, vr, m));
            }
#elif defined(PILLOW_USE_SSE2)
            for (; i <= len - 4; i += 4) {
                __m128 vo = _mm_loadu_ps(out + i);
                __m128 vr = _mm_loadu_ps(rhs + i);
                __m128 m = _mm_cmpgt_ps(vr, vo);
                _mm_storeu_ps(out + i, _mm_or_ps(_mm_and_ps(m, vr), _mm_andnot_ps(m, vo)));
            }
#elif defined(PILLOW_USE_NEON)
            for (; i <= len - 4; i += 4) {
                float32x4_t vo = vld1q_f32(out + i);
                float32x4_t vr = vld1q_f32(rhs + i);
                uint32x4_t m = vcgtq_f32(vr, vo);
                vst1q_f32(out + i, vbslq_f32(m, vr, vo));
            }
#endif
            for (; i < len; ++i) {
                float f = rhs[i];
                if (f > out[i]) out[i] = f;
            }
        } else {
#if defined(PILLOW_USE_AVX512)
            for (; i <= len - 16; i += 16) {
                __m512 vo = _mm512_loadu_ps(out + i);
                __m512 vr = _mm512_loadu_ps(rhs + i);
                __mmask16 m = _mm512_cmp_ps_mask(vr, vo, _CMP_LT_OQ);
                _mm512_storeu_ps(out + i, _mm512_mask_mov_ps(vo, m, vr));
            }
#endif
#if defined(PILLOW_USE_AVX2)
            for (; i <= len - 8; i += 8) {
                __m256 vo = _mm256_loadu_ps(out + i);
                __m256 vr = _mm256_loadu_ps(rhs + i);
                __m256 m = _mm256_cmp_ps(vr, vo, _CMP_LT_OQ);
                _mm256_storeu_ps(out + i, _mm256_blendv_ps(vo, vr, m));
            }
#elif defined(PILLOW_USE_SSE2)
            for (; i <= len - 4; i += 4) {
                __m128 vo = _mm_loadu_ps(out + i);
                __m128 vr = _mm_loadu_ps(rhs + i);
                __m128 m = _mm_cmplt_ps(vr, vo);
                _mm_storeu_ps(out + i, _mm_or_ps(_mm_and_ps(m, vr), _mm_andnot_ps(m, vo)));
            }
#elif defined(PILLOW_USE_NEON)
            for (; i <= len - 4; i += 4) {
                float32x4_t vo = vld1q_f32(out + i);
                float32x4_t vr = vld1q_f32(rhs + i);
                uint32x4_t m = vcltq_f32(vr, vo);
                vst1q_f32(out + i, vbslq_f32(m, vr, vo));
            }
#endif
            for (; i < len; ++i) {
                float f = rhs[i];
                if (f < out[i]) out[i] = f;
            }
        }
        return;
    }

    for (int32_t c = 0; c < columns; ++c) {
        float *o = out + c * sizeY + y0;
        const float *r = rhs + c * subSizeY;
        int32_t dy = 0;
        if (isMax) {
#if defined(PILLOW_USE_AVX512)
            for (; dy <= subSizeY - 16; dy += 16) {
                __m512 vo = _mm512_loadu_ps(o + dy);
                __m512 vr = _mm512_loadu_ps(r + dy);
                __mmask16 m = _mm512_cmp_ps_mask(vr, vo, _CMP_GT_OQ);
                _mm512_storeu_ps(o + dy, _mm512_mask_mov_ps(vo, m, vr));
            }
#endif
#if defined(PILLOW_USE_AVX2)
            for (; dy <= subSizeY - 8; dy += 8) {
                __m256 vo = _mm256_loadu_ps(o + dy);
                __m256 vr = _mm256_loadu_ps(r + dy);
                __m256 m = _mm256_cmp_ps(vr, vo, _CMP_GT_OQ);
                _mm256_storeu_ps(o + dy, _mm256_blendv_ps(vo, vr, m));
            }
#elif defined(PILLOW_USE_SSE2)
            for (; dy <= subSizeY - 4; dy += 4) {
                __m128 vo = _mm_loadu_ps(o + dy);
                __m128 vr = _mm_loadu_ps(r + dy);
                __m128 m = _mm_cmpgt_ps(vr, vo);
                _mm_storeu_ps(o + dy, _mm_or_ps(_mm_and_ps(m, vr), _mm_andnot_ps(m, vo)));
            }
#elif defined(PILLOW_USE_NEON)
            for (; dy <= subSizeY - 4; dy += 4) {
                float32x4_t vo = vld1q_f32(o + dy);
                float32x4_t vr = vld1q_f32(r + dy);
                vst1q_f32(o + dy, vbslq_f32(vcgtq_f32(vr, vo), vr, vo));
            }
#endif
            for (; dy < subSizeY; ++dy) {
                float f = r[dy];
                if (f > o[dy]) o[dy] = f;
            }
        } else {
#if defined(PILLOW_USE_AVX512)
            for (; dy <= subSizeY - 16; dy += 16) {
                __m512 vo = _mm512_loadu_ps(o + dy);
                __m512 vr = _mm512_loadu_ps(r + dy);
                __mmask16 m = _mm512_cmp_ps_mask(vr, vo, _CMP_LT_OQ);
                _mm512_storeu_ps(o + dy, _mm512_mask_mov_ps(vo, m, vr));
            }
#endif
#if defined(PILLOW_USE_AVX2)
            for (; dy <= subSizeY - 8; dy += 8) {
                __m256 vo = _mm256_loadu_ps(o + dy);
                __m256 vr = _mm256_loadu_ps(r + dy);
                __m256 m = _mm256_cmp_ps(vr, vo, _CMP_LT_OQ);
                _mm256_storeu_ps(o + dy, _mm256_blendv_ps(vo, vr, m));
            }
#elif defined(PILLOW_USE_SSE2)
            for (; dy <= subSizeY - 4; dy += 4) {
                __m128 vo = _mm_loadu_ps(o + dy);
                __m128 vr = _mm_loadu_ps(r + dy);
                __m128 m = _mm_cmplt_ps(vr, vo);
                _mm_storeu_ps(o + dy, _mm_or_ps(_mm_and_ps(m, vr), _mm_andnot_ps(m, vo)));
            }
#elif defined(PILLOW_USE_NEON)
            for (; dy <= subSizeY - 4; dy += 4) {
                float32x4_t vo = vld1q_f32(o + dy);
                float32x4_t vr = vld1q_f32(r + dy);
                vst1q_f32(o + dy, vbslq_f32(vcltq_f32(vr, vo), vr, vo));
            }
#endif
            for (; dy < subSizeY; ++dy) {
                float f = r[dy];
                if (f < o[dy]) o[dy] = f;
            }
        }
    }
}

/*
 * Wave 22: Bit-exact IEEE-754 Lerp density combiner (general, ConstFirst, ConstSecond; full or Y-shrunk).
 * mode 0: general (b1, b2 non-null, full volume y0=0 subSizeY=sizeY)
 * mode 1: ConstFirst (constVal, b2 non-null; fills outside [y0..y0+subSizeY) with constVal)
 * mode 2: ConstSecond (b1 non-null, constVal; fills outside [y0..y0+subSizeY) with constVal)
 */
static inline void PILLOW_FN(lerp_span_simd)(
        float *o, const float *a, const float *b, int32_t len, int32_t mode, float constVal) {
    int32_t i = 0;
#if defined(PILLOW_USE_AVX512)
    const __m512 vZero = _mm512_setzero_ps();
    const __m512 vOne = _mm512_set1_ps(1.0f);
    const __m512 vC = _mm512_set1_ps(constVal);
    for (; i <= len - 16; i += 16) {
        __m512 vf = _mm512_loadu_ps(o + i);
        __m512 v1 = (mode == 1) ? vC : _mm512_loadu_ps(a + i);
        __m512 v2 = (mode == 2) ? vC : _mm512_loadu_ps(b + i);
        __m512 res = _mm512_add_ps(v1, _mm512_mul_ps(vf, _mm512_sub_ps(v2, v1)));
        res = _mm512_mask_mov_ps(res, _mm512_cmp_ps_mask(vf, vZero, _CMP_EQ_OQ), v1);
        res = _mm512_mask_mov_ps(res, _mm512_cmp_ps_mask(vf, vOne, _CMP_EQ_OQ), v2);
        _mm512_storeu_ps(o + i, res);
    }
#endif
#if defined(PILLOW_USE_AVX2)
    const __m256 vZero8 = _mm256_setzero_ps();
    const __m256 vOne8 = _mm256_set1_ps(1.0f);
    const __m256 vC8 = _mm256_set1_ps(constVal);
    for (; i <= len - 8; i += 8) {
        __m256 vf = _mm256_loadu_ps(o + i);
        __m256 v1 = (mode == 1) ? vC8 : _mm256_loadu_ps(a + i);
        __m256 v2 = (mode == 2) ? vC8 : _mm256_loadu_ps(b + i);
        __m256 res = _mm256_add_ps(v1, _mm256_mul_ps(vf, _mm256_sub_ps(v2, v1)));
        res = _mm256_blendv_ps(res, v1, _mm256_cmp_ps(vf, vZero8, _CMP_EQ_OQ));
        res = _mm256_blendv_ps(res, v2, _mm256_cmp_ps(vf, vOne8, _CMP_EQ_OQ));
        _mm256_storeu_ps(o + i, res);
    }
#elif defined(PILLOW_USE_SSE2)
    const __m128 vZero4 = _mm_setzero_ps();
    const __m128 vOne4 = _mm_set1_ps(1.0f);
    const __m128 vC4 = _mm_set1_ps(constVal);
    for (; i <= len - 4; i += 4) {
        __m128 vf = _mm_loadu_ps(o + i);
        __m128 v1 = (mode == 1) ? vC4 : _mm_loadu_ps(a + i);
        __m128 v2 = (mode == 2) ? vC4 : _mm_loadu_ps(b + i);
        __m128 res = _mm_add_ps(v1, _mm_mul_ps(vf, _mm_sub_ps(v2, v1)));
        __m128 m0 = _mm_cmpeq_ps(vf, vZero4);
        res = _mm_or_ps(_mm_and_ps(m0, v1), _mm_andnot_ps(m0, res));
        __m128 m1 = _mm_cmpeq_ps(vf, vOne4);
        res = _mm_or_ps(_mm_and_ps(m1, v2), _mm_andnot_ps(m1, res));
        _mm_storeu_ps(o + i, res);
    }
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vZero4 = vdupq_n_f32(0.0f);
    const float32x4_t vOne4 = vdupq_n_f32(1.0f);
    const float32x4_t vC4 = vdupq_n_f32(constVal);
    for (; i <= len - 4; i += 4) {
        float32x4_t vf = vld1q_f32(o + i);
        float32x4_t v1 = (mode == 1) ? vC4 : vld1q_f32(a + i);
        float32x4_t v2 = (mode == 2) ? vC4 : vld1q_f32(b + i);
        float32x4_t res = vaddq_f32(v1, vmulq_f32(vf, vsubq_f32(v2, v1)));
        res = vbslq_f32(vceqq_f32(vf, vZero4), v1, res);
        res = vbslq_f32(vceqq_f32(vf, vOne4), v2, res);
        vst1q_f32(o + i, res);
    }
#endif
    for (; i < len; ++i) {
        float f = o[i];
        float v1 = (mode == 1) ? constVal : a[i];
        float v2 = (mode == 2) ? constVal : b[i];
        if (f == 0.0f) {
            o[i] = v1;
        } else if (f == 1.0f) {
            o[i] = v2;
        } else {
            o[i] = v1 + f * (v2 - v1);
        }
    }
}

void PILLOW_FN(pillow_density_lerp)(
        float *out,
        const float *b1,
        const float *b2,
        int32_t columns,
        int32_t sizeY,
        int32_t y0,
        int32_t subSizeY,
        int32_t mode,
        float constVal) {
    if (!out || columns <= 0 || sizeY <= 0 || subSizeY <= 0 || y0 < 0
            || (int64_t) y0 + (int64_t) subSizeY > (int64_t) sizeY
            || (int64_t) columns * (int64_t) sizeY > (int64_t) INT32_MAX) {
        return;
    }
    if (mode == 0 && (!b1 || !b2)) return;
    if (mode == 1 && !b2) return;
    if (mode == 2 && !b1) return;
    if (mode < 0 || mode > 2) return;

    if (y0 == 0 && subSizeY == sizeY) {
        PILLOW_FN(lerp_span_simd)(out, b1, b2, columns * sizeY, mode, constVal);
        return;
    }
    for (int32_t c = 0; c < columns; ++c) {
        float *colOut = out + c * sizeY;
        for (int32_t y = 0; y < y0; ++y) {
            colOut[y] = constVal;
        }
        const float *a = (mode == 1) ? NULL : (b1 + c * subSizeY);
        const float *b = (mode == 2) ? NULL : (b2 + c * subSizeY);
        PILLOW_FN(lerp_span_simd)(colOut + y0, a, b, subSizeY, mode, constVal);
        for (int32_t y = y0 + subSizeY; y < sizeY; ++y) {
            colOut[y] = constVal;
        }
    }
}

/*
 * Wave 22: Bit-exact IEEE-754 RangeChoice shrunk/full branch blender.
 * writeWhenInRange == 0: write subVals[sub] where !(in[dst] >= minInc && in[dst] < maxExc)
 * writeWhenInRange != 0: write subVals[sub] where  (in[dst] >= minInc && in[dst] < maxExc)
 */
static inline void PILLOW_FN(range_blend_span_simd)(
        const float *in, const float *subVals, float *out, int32_t len,
        float minInc, float maxExc, int32_t writeWhenInRange) {
    int32_t i = 0;
#if defined(PILLOW_USE_AVX512)
    const __m512 vMin = _mm512_set1_ps(minInc);
    const __m512 vMax = _mm512_set1_ps(maxExc);
    for (; i <= len - 16; i += 16) {
        __m512 vin = _mm512_loadu_ps(in + i);
        __mmask16 inRange = _mm512_cmp_ps_mask(vin, vMin, _CMP_GE_OQ)
                & _mm512_cmp_ps_mask(vin, vMax, _CMP_LT_OQ);
        __mmask16 takeSub = writeWhenInRange ? inRange : (__mmask16) (~inRange);
        __m512 vo = _mm512_loadu_ps(out + i);
        __m512 vs = _mm512_loadu_ps(subVals + i);
        _mm512_storeu_ps(out + i, _mm512_mask_mov_ps(vo, takeSub, vs));
    }
#endif
#if defined(PILLOW_USE_AVX2)
    const __m256 vMin8 = _mm256_set1_ps(minInc);
    const __m256 vMax8 = _mm256_set1_ps(maxExc);
    for (; i <= len - 8; i += 8) {
        __m256 vin = _mm256_loadu_ps(in + i);
        __m256 inRange = _mm256_and_ps(
                _mm256_cmp_ps(vin, vMin8, _CMP_GE_OQ),
                _mm256_cmp_ps(vin, vMax8, _CMP_LT_OQ));
        __m256 vo = _mm256_loadu_ps(out + i);
        __m256 vs = _mm256_loadu_ps(subVals + i);
        _mm256_storeu_ps(out + i, writeWhenInRange
                ? _mm256_blendv_ps(vo, vs, inRange)
                : _mm256_blendv_ps(vs, vo, inRange));
    }
#elif defined(PILLOW_USE_SSE2)
    const __m128 vMin4 = _mm_set1_ps(minInc);
    const __m128 vMax4 = _mm_set1_ps(maxExc);
    for (; i <= len - 4; i += 4) {
        __m128 vin = _mm_loadu_ps(in + i);
        __m128 inRange = _mm_and_ps(_mm_cmpge_ps(vin, vMin4), _mm_cmplt_ps(vin, vMax4));
        __m128 vo = _mm_loadu_ps(out + i);
        __m128 vs = _mm_loadu_ps(subVals + i);
        __m128 res = writeWhenInRange
                ? _mm_or_ps(_mm_and_ps(inRange, vs), _mm_andnot_ps(inRange, vo))
                : _mm_or_ps(_mm_and_ps(inRange, vo), _mm_andnot_ps(inRange, vs));
        _mm_storeu_ps(out + i, res);
    }
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vMin4 = vdupq_n_f32(minInc);
    const float32x4_t vMax4 = vdupq_n_f32(maxExc);
    for (; i <= len - 4; i += 4) {
        float32x4_t vin = vld1q_f32(in + i);
        uint32x4_t inRange = vandq_u32(vcgeq_f32(vin, vMin4), vcltq_f32(vin, vMax4));
        float32x4_t vo = vld1q_f32(out + i);
        float32x4_t vs = vld1q_f32(subVals + i);
        vst1q_f32(out + i, writeWhenInRange ? vbslq_f32(inRange, vs, vo) : vbslq_f32(inRange, vo, vs));
    }
#endif
    if (writeWhenInRange) {
        for (; i < len; ++i) {
            float f = in[i];
            if (f >= minInc && f < maxExc) {
                out[i] = subVals[i];
            }
        }
    } else {
        for (; i < len; ++i) {
            float f = in[i];
            if (!(f >= minInc && f < maxExc)) {
                out[i] = subVals[i];
            }
        }
    }
}

void PILLOW_FN(pillow_range_choice_blend_shrunk)(
        const float *in,
        const float *subVals,
        float *out,
        int32_t columns,
        int32_t sizeY,
        int32_t y0,
        int32_t subSizeY,
        float minInc,
        float maxExc,
        int32_t writeWhenInRange) {
    if (!in || !subVals || !out || columns <= 0 || sizeY <= 0 || subSizeY <= 0 || y0 < 0
            || (int64_t) y0 + (int64_t) subSizeY > (int64_t) sizeY
            || (int64_t) columns * (int64_t) sizeY > (int64_t) INT32_MAX) {
        return;
    }
    if (y0 == 0 && subSizeY == sizeY) {
        PILLOW_FN(range_blend_span_simd)(in, subVals, out, columns * sizeY, minInc, maxExc, writeWhenInRange);
        return;
    }
    for (int32_t c = 0; c < columns; ++c) {
        int32_t colBase = c * sizeY + y0;
        int32_t subBase = c * subSizeY;
        PILLOW_FN(range_blend_span_simd)(in + colBase, subVals + subBase, out + colBase, subSizeY, minInc, maxExc, writeWhenInRange);
    }
}

/*
 * Wave 22C: Sequential column-major SIMD range scanner for RangeChoiceFunction.
 * Replaces stride-1536B Y-outer scans with L1-sequential SIMD masks and dynamic middle-skip.
 * Writes out4[0..3] = { minInY, maxInY, minOutY, maxOutY }.
 */
static inline void PILLOW_FN(range_scan_span)(
        const float *col, int32_t yStart, int32_t yEnd,
        float minInc, float maxExc,
        int32_t *pMinIn, int32_t *pMaxIn, int32_t *pMinOut, int32_t *pMaxOut) {
    int32_t minIn = *pMinIn, maxIn = *pMaxIn, minOut = *pMinOut, maxOut = *pMaxOut;
    int32_t y = yStart;
#if defined(PILLOW_USE_AVX512)
    const __m512 vMin16 = _mm512_set1_ps(minInc);
    const __m512 vMax16 = _mm512_set1_ps(maxExc);
    for (; y <= yEnd - 16; y += 16) {
        __m512 v = _mm512_loadu_ps(col + y);
        uint32_t inM = (uint32_t) (_mm512_cmp_ps_mask(v, vMin16, _CMP_GE_OQ)
                & _mm512_cmp_ps_mask(v, vMax16, _CMP_LT_OQ));
        uint32_t outM = (~inM) & 0xFFFFu;
        if (inM != 0u) {
            int32_t lo = y + __builtin_ctz(inM);
            int32_t hi = y + (31 - __builtin_clz(inM));
            if (lo < minIn) minIn = lo;
            if (hi > maxIn) maxIn = hi;
        }
        if (outM != 0u) {
            int32_t lo = y + __builtin_ctz(outM);
            int32_t hi = y + (31 - __builtin_clz(outM));
            if (lo < minOut) minOut = lo;
            if (hi > maxOut) maxOut = hi;
        }
    }
#endif
#if defined(PILLOW_USE_AVX2)
    const __m256 vMin8 = _mm256_set1_ps(minInc);
    const __m256 vMax8 = _mm256_set1_ps(maxExc);
    for (; y <= yEnd - 8; y += 8) {
        __m256 v = _mm256_loadu_ps(col + y);
        uint32_t inM = (uint32_t) _mm256_movemask_ps(_mm256_and_ps(
                _mm256_cmp_ps(v, vMin8, _CMP_GE_OQ),
                _mm256_cmp_ps(v, vMax8, _CMP_LT_OQ)));
        uint32_t outM = (~inM) & 0xFFu;
        if (inM != 0u) {
            int32_t lo = y + __builtin_ctz(inM);
            int32_t hi = y + (31 - __builtin_clz(inM));
            if (lo < minIn) minIn = lo;
            if (hi > maxIn) maxIn = hi;
        }
        if (outM != 0u) {
            int32_t lo = y + __builtin_ctz(outM);
            int32_t hi = y + (31 - __builtin_clz(outM));
            if (lo < minOut) minOut = lo;
            if (hi > maxOut) maxOut = hi;
        }
    }
#elif defined(PILLOW_USE_SSE2)
    const __m128 vMin4 = _mm_set1_ps(minInc);
    const __m128 vMax4 = _mm_set1_ps(maxExc);
    for (; y <= yEnd - 4; y += 4) {
        __m128 v = _mm_loadu_ps(col + y);
        uint32_t inM = (uint32_t) _mm_movemask_ps(_mm_and_ps(_mm_cmpge_ps(v, vMin4), _mm_cmplt_ps(v, vMax4)));
        uint32_t outM = (~inM) & 0xFu;
        if (inM != 0u) {
            int32_t lo = y + __builtin_ctz(inM);
            int32_t hi = y + (31 - __builtin_clz(inM));
            if (lo < minIn) minIn = lo;
            if (hi > maxIn) maxIn = hi;
        }
        if (outM != 0u) {
            int32_t lo = y + __builtin_ctz(outM);
            int32_t hi = y + (31 - __builtin_clz(outM));
            if (lo < minOut) minOut = lo;
            if (hi > maxOut) maxOut = hi;
        }
    }
#elif defined(PILLOW_USE_NEON)
    const float32x4_t vMin4 = vdupq_n_f32(minInc);
    const float32x4_t vMax4 = vdupq_n_f32(maxExc);
    const uint32x4_t vBits4 = { 1u, 2u, 4u, 8u };
    for (; y <= yEnd - 4; y += 4) {
        float32x4_t v = vld1q_f32(col + y);
        uint32x4_t m = vandq_u32(vcgeq_f32(v, vMin4), vcltq_f32(v, vMax4));
        uint32_t inM = vaddvq_u32(vandq_u32(m, vBits4));
        uint32_t outM = (~inM) & 0xFu;
        if (inM != 0u) {
            int32_t lo = y + __builtin_ctz(inM);
            int32_t hi = y + (31 - __builtin_clz(inM));
            if (lo < minIn) minIn = lo;
            if (hi > maxIn) maxIn = hi;
        }
        if (outM != 0u) {
            int32_t lo = y + __builtin_ctz(outM);
            int32_t hi = y + (31 - __builtin_clz(outM));
            if (lo < minOut) minOut = lo;
            if (hi > maxOut) maxOut = hi;
        }
    }
#endif
    for (; y < yEnd; ++y) {
        float f = col[y];
        if (f >= minInc && f < maxExc) {
            if (y < minIn) minIn = y;
            if (y > maxIn) maxIn = y;
        } else {
            if (y < minOut) minOut = y;
            if (y > maxOut) maxOut = y;
        }
    }
    *pMinIn = minIn;
    *pMaxIn = maxIn;
    *pMinOut = minOut;
    *pMaxOut = maxOut;
}

void PILLOW_FN(pillow_range_scan_y)(
        const float *in,
        int32_t columns,
        int32_t sizeY,
        float minInc,
        float maxExc,
        int32_t *out4) {
    if (!in || !out4 || columns <= 0 || sizeY <= 0) {
        if (out4) {
            out4[0] = sizeY > 0 ? sizeY : 0;
            out4[1] = -1;
            out4[2] = sizeY > 0 ? sizeY : 0;
            out4[3] = -1;
        }
        return;
    }
    int32_t minIn = sizeY, maxIn = -1;
    int32_t minOut = sizeY, maxOut = -1;
    const int32_t topY = sizeY - 1;

    for (int32_t c = 0; c < columns; ++c) {
        int32_t limitLo = minIn > minOut ? minIn : minOut;
        int32_t limitHi = (maxIn < maxOut ? maxIn : maxOut) + 1;
        if (limitLo == 0 && limitHi >= sizeY) {
            break;
        }
        const float *col = in + (size_t) c * (size_t) sizeY;
        if (limitLo >= limitHi) {
            PILLOW_FN(range_scan_span)(col, 0, sizeY, minInc, maxExc, &minIn, &maxIn, &minOut, &maxOut);
        } else {
            if (limitLo > 0) {
                PILLOW_FN(range_scan_span)(col, 0, limitLo, minInc, maxExc, &minIn, &maxIn, &minOut, &maxOut);
            }
            if (limitHi < sizeY) {
                PILLOW_FN(range_scan_span)(col, limitHi, sizeY, minInc, maxExc, &minIn, &maxIn, &minOut, &maxOut);
            }
        }
        if (minIn == 0 && minOut == 0 && maxIn == topY && maxOut == topY) {
            break;
        }
    }
    out4[0] = minIn;
    out4[1] = maxIn;
    out4[2] = minOut;
    out4[3] = maxOut;
}

/*
 * Wave 23C: SIMD-accelerated (AVX-512 8-wide / AVX2 4-wide double sqrt/floor/ceil) 26.4.1
 * OreFeature sphere pruning + clipped column minY/maxY rasterizer.
 * Strict IEEE-754 parity with OreFeature.doPlace (#pragma STDC FP_CONTRACT OFF).
 */
static inline int32_t PILLOW_FN(ore_floor_int)(double d) {
    if (d <= (double) INT32_MIN) return INT32_MIN;
    if (d >= (double) INT32_MAX) return INT32_MAX;
    int32_t i = (int32_t) d;
    return d < (double) i ? i - 1 : i;
}

static inline int32_t PILLOW_FN(ore_ceil_int)(double d) {
    if (d <= (double) INT32_MIN) return INT32_MIN;
    if (d >= (double) INT32_MAX) return INT32_MAX;
    int32_t i = (int32_t) d;
    return d > (double) i ? i + 1 : i;
}

int32_t PILLOW_FN(pillow_ore_stamp_columns_264_clipped)(
        double *coords,
        int32_t oreSize,
        double maxRadius,
        double distPerStep,
        int32_t minWorldY, int32_t maxWorldY,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t clipMinX, int32_t clipMaxX,
        int32_t clipMinZ, int32_t clipMaxZ,
        int32_t *minYCol, int32_t *maxYCol,
        int32_t *outBounds11) {
    if (!coords || !minYCol || !maxYCol || !outBounds11
            || oreSize <= 0 || oreSize > 128
            || sizeXZ <= 0 || sizeXZ > 64
            || minWorldY > maxWorldY
            || !isfinite(maxRadius) || !isfinite(distPerStep)) {
        return -1;
    }
    for (int32_t i = 0; i < oreSize * 4; ++i) {
        if (!isfinite(coords[i])) {
            return -1;
        }
    }
    const int64_t xEnd64 = (int64_t) xStart + (int64_t) sizeXZ - 1;
    const int64_t zEnd64 = (int64_t) zStart + (int64_t) sizeXZ - 1;
    if (xEnd64 >= (int64_t) INT32_MAX || zEnd64 >= (int64_t) INT32_MAX) {
        return -1;
    }
    const int32_t xEnd = (int32_t) xEnd64;
    const int32_t zEnd = (int32_t) zEnd64;

    /* Exact sphere-subsumption pruning loop */
    for (int32_t j1 = 0; j1 < oreSize - 1; ++j1) {
        int32_t b1 = j1 << 2;
        if (coords[b1 + 3] > 0.0) {
            double d13 = coords[b1 + 3];
            for (int32_t k1 = j1 + 1; k1 < oreSize; ++k1) {
                int32_t b2 = k1 << 2;
                double d14 = coords[b2 + 3];
                if (d14 > 0.0) {
                    double d15 = (double) (k1 - j1) * distPerStep;
                    double d16 = d13 - d14;
                    if (d16 * d16 > d15 * d15) {
                        if (d16 <= 0.0) {
                            coords[b1 + 3] = -1.0;
                            break;
                        }
                        coords[b2 + 3] = -1.0;
                    }
                    if (d15 > maxRadius) {
                        break;
                    }
                }
            }
        }
    }

    const int32_t colLen = sizeXZ * sizeXZ;
    {
        int32_t i = 0;
#if defined(PILLOW_USE_AVX512)
        __m512i vMaxI = _mm512_set1_epi32(INT32_MAX);
        __m512i vMinI = _mm512_set1_epi32(INT32_MIN);
        for (; i <= colLen - 16; i += 16) {
            _mm512_storeu_si512(minYCol + i, vMaxI);
            _mm512_storeu_si512(maxYCol + i, vMinI);
        }
#elif defined(PILLOW_USE_AVX2)
        __m256i vMaxI = _mm256_set1_epi32(INT32_MAX);
        __m256i vMinI = _mm256_set1_epi32(INT32_MIN);
        for (; i <= colLen - 8; i += 8) {
            _mm256_storeu_si256((__m256i *) (minYCol + i), vMaxI);
            _mm256_storeu_si256((__m256i *) (maxYCol + i), vMinI);
        }
#endif
        for (; i < colLen; ++i) {
            minYCol[i] = INT32_MAX;
            maxYCol[i] = INT32_MIN;
        }
    }

    const int32_t effMinX = (clipMinX <= clipMaxX && clipMinX > xStart) ? clipMinX : xStart;
    const int32_t effMaxX = (clipMinX <= clipMaxX && clipMaxX < xEnd) ? clipMaxX : xEnd;
    const int32_t effMinZ = (clipMinZ <= clipMaxZ && clipMinZ > zStart) ? clipMinZ : zStart;
    const int32_t effMaxZ = (clipMinZ <= clipMaxZ && clipMaxZ < zEnd) ? clipMaxZ : zEnd;
    int32_t minRelX = sizeXZ;
    int32_t maxRelX = -1;
    int32_t minRelZ = sizeXZ;
    int32_t maxRelZ = -1;

#if defined(PILLOW_USE_AVX512)
    const __m512d vZero8 = _mm512_setzero_pd();
    const __m512d vOne8 = _mm512_set1_pd(1.0);
    const __m512d vRamp8 = _mm512_setr_pd(0.5, 1.5, 2.5, 3.5, 4.5, 5.5, 6.5, 7.5);
    const __m512d vMinWY8 = _mm512_set1_pd((double) minWorldY);
    const __m512d vMaxWY8 = _mm512_set1_pd((double) maxWorldY);
#elif defined(PILLOW_USE_AVX2)
    const __m256d vZero4 = _mm256_setzero_pd();
    const __m256d vOne4 = _mm256_set1_pd(1.0);
    const __m256d vRamp4 = _mm256_setr_pd(0.5, 1.5, 2.5, 3.5);
    const __m256d vMinWY4 = _mm256_set1_pd((double) minWorldY);
    const __m256d vMaxWY4 = _mm256_set1_pd((double) maxWorldY);
#endif

    for (int32_t l3 = 0; l3 < oreSize; ++l3) {
        int32_t b = l3 << 2;
        double d17 = coords[b + 3];
        if (d17 >= 0.0) {
            double d18 = d17 * d17;
            double d19 = coords[b];
            double d20 = coords[b + 1];
            double d21 = coords[b + 2];
            int32_t i4 = PILLOW_FN(ore_floor_int)(d19 - d17);
            if (i4 < xStart) i4 = xStart;
            int32_t j4 = PILLOW_FN(ore_floor_int)(d21 - d17);
            if (j4 < zStart) j4 = zStart;
            int32_t k4 = PILLOW_FN(ore_floor_int)(d19 + d17);
            if (k4 < i4) k4 = i4;
            if (k4 > xEnd) k4 = xEnd;
            int32_t l4 = PILLOW_FN(ore_floor_int)(d21 + d17);
            if (l4 < j4) l4 = j4;
            if (l4 > zEnd) l4 = zEnd;

            int32_t rx0 = i4 - xStart;
            int32_t rx1 = k4 - xStart;
            int32_t rz0 = j4 - zStart;
            int32_t rz1 = l4 - zStart;
            if (rx0 < minRelX) minRelX = rx0;
            if (rx1 > maxRelX) maxRelX = rx1;
            if (rz0 < minRelZ) minRelZ = rz0;
            if (rz1 > maxRelZ) maxRelZ = rz1;

            if (i4 < effMinX) i4 = effMinX;
            if (k4 > effMaxX) k4 = effMaxX;
            if (j4 < effMinZ) j4 = effMinZ;
            if (l4 > effMaxZ) l4 = effMaxZ;
            if (i4 > k4 || j4 > l4) continue;

            const double yMid = d20 - 0.5;
            const int32_t simdSafeY = (d20 > -1.0e8 && d20 < 1.0e8 && d17 < 1.0e6
                    && minWorldY > INT32_MIN + 16 && maxWorldY < INT32_MAX - 16);
            (void) simdSafeY;

            for (int32_t i5 = i4; i5 <= k4; ++i5) {
                double d22 = (double) i5 + 0.5 - d19;
                double d23 = d18 - d22 * d22;
                if (d23 > 0.0) {
                    int32_t rowBase = (i5 - xStart) * sizeXZ;
                    int32_t k5 = j4;
#if defined(PILLOW_USE_AVX512)
                    if (simdSafeY && l4 - k5 >= 1) {
                        __m512d vD23 = _mm512_set1_pd(d23);
                        __m512d vD21 = _mm512_set1_pd(d21);
                        __m512d vYMid = _mm512_set1_pd(yMid);
                        for (; k5 <= l4; k5 += 8) {
                            int32_t rem = l4 - k5 + 1;
                            __mmask8 mSpan = (rem >= 8) ? (__mmask8) 0xFFu : (__mmask8) ((1u << rem) - 1u);
                            __m512d vZ = _mm512_add_pd(_mm512_set1_pd((double) k5), vRamp8);
                            __m512d vD24 = _mm512_sub_pd(vZ, vD21);
                            __m512d vD25 = _mm512_sub_pd(vD23, _mm512_mul_pd(vD24, vD24));
                            __mmask8 mPos = mSpan & _mm512_cmp_pd_mask(vD25, vZero8, _CMP_GT_OQ);
                            if (mPos == 0u) continue;
                            __m512d vSqrt = _mm512_maskz_sqrt_pd(mPos, vD25);
                            __m512d vLoD = _mm512_add_pd(_mm512_roundscale_pd(_mm512_sub_pd(vYMid, vSqrt), _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC), vOne8);
                            __m512d vHiD = _mm512_sub_pd(_mm512_roundscale_pd(_mm512_add_pd(vYMid, vSqrt), _MM_FROUND_TO_POS_INF | _MM_FROUND_NO_EXC), vOne8);
                            vLoD = _mm512_max_pd(vLoD, vMinWY8);
                            vHiD = _mm512_min_pd(vHiD, vMaxWY8);
                            __mmask8 mValid = mPos & _mm512_cmp_pd_mask(vLoD, vHiD, _CMP_LE_OQ);
                            if (mValid == 0u) continue;
                            __m256i vLoI = _mm512_cvttpd_epi32(vLoD);
                            __m256i vHiI = _mm512_cvttpd_epi32(vHiD);
                            int32_t j6 = rowBase + (k5 - zStart);
                            if (mValid == 0xFFu) {
                                _mm256_storeu_si256((__m256i *) (minYCol + j6),
                                        _mm256_min_epi32(_mm256_loadu_si256((const __m256i *) (minYCol + j6)), vLoI));
                                _mm256_storeu_si256((__m256i *) (maxYCol + j6),
                                        _mm256_max_epi32(_mm256_loadu_si256((const __m256i *) (maxYCol + j6)), vHiI));
                            } else {
                                _mm256_mask_storeu_epi32(minYCol + j6, mValid,
                                        _mm256_min_epi32(_mm256_maskz_loadu_epi32(mValid, minYCol + j6), vLoI));
                                _mm256_mask_storeu_epi32(maxYCol + j6, mValid,
                                        _mm256_max_epi32(_mm256_maskz_loadu_epi32(mValid, maxYCol + j6), vHiI));
                            }
                        }
                        continue;
                    }
#elif defined(PILLOW_USE_AVX2)
                    if (simdSafeY && l4 - k5 >= 3) {
                        __m256d vD23 = _mm256_set1_pd(d23);
                        __m256d vD21 = _mm256_set1_pd(d21);
                        __m256d vYMid = _mm256_set1_pd(yMid);
                        for (; k5 <= l4 - 3; k5 += 4) {
                            __m256d vZ = _mm256_add_pd(_mm256_set1_pd((double) k5), vRamp4);
                            __m256d vD24 = _mm256_sub_pd(vZ, vD21);
                            __m256d vD25 = _mm256_sub_pd(vD23, _mm256_mul_pd(vD24, vD24));
                            __m256d vMaskPos = _mm256_cmp_pd(vD25, vZero4, _CMP_GT_OQ);
                            int32_t mPos = _mm256_movemask_pd(vMaskPos);
                            if (mPos == 0) continue;
                            __m256d vSqrt = _mm256_sqrt_pd(_mm256_and_pd(vD25, vMaskPos));
                            __m256d vLoD = _mm256_max_pd(_mm256_add_pd(_mm256_floor_pd(_mm256_sub_pd(vYMid, vSqrt)), vOne4), vMinWY4);
                            __m256d vHiD = _mm256_min_pd(_mm256_sub_pd(_mm256_ceil_pd(_mm256_add_pd(vYMid, vSqrt)), vOne4), vMaxWY4);
                            int32_t mValid = mPos & _mm256_movemask_pd(_mm256_cmp_pd(vLoD, vHiD, _CMP_LE_OQ));
                            if (mValid == 0) continue;
                            __m128i vLoI = _mm256_cvttpd_epi32(vLoD);
                            __m128i vHiI = _mm256_cvttpd_epi32(vHiD);
                            int32_t j6 = rowBase + (k5 - zStart);
                            if (mValid == 0xF) {
                                _mm_storeu_si128((__m128i *) (minYCol + j6),
                                        _mm_min_epi32(_mm_loadu_si128((const __m128i *) (minYCol + j6)), vLoI));
                                _mm_storeu_si128((__m128i *) (maxYCol + j6),
                                        _mm_max_epi32(_mm_loadu_si128((const __m128i *) (maxYCol + j6)), vHiI));
                            } else {
                                _Alignas(16) int32_t loArr[4];
                                _Alignas(16) int32_t hiArr[4];
                                _mm_store_si128((__m128i *) loArr, vLoI);
                                _mm_store_si128((__m128i *) hiArr, vHiI);
                                for (int32_t lane = 0; lane < 4; ++lane) {
                                    if (mValid & (1 << lane)) {
                                        int32_t idx = j6 + lane;
                                        if (loArr[lane] < minYCol[idx]) minYCol[idx] = loArr[lane];
                                        if (hiArr[lane] > maxYCol[idx]) maxYCol[idx] = hiArr[lane];
                                    }
                                }
                            }
                        }
                    }
#endif
                    for (; k5 <= l4; ++k5) {
                        double d24 = (double) k5 + 0.5 - d21;
                        double d25 = d23 - d24 * d24;
                        if (d25 > 0.0) {
                            double d26 = sqrt(d25);
                            int64_t l5_64 = (int64_t) PILLOW_FN(ore_floor_int)(yMid - d26) + 1;
                            if (l5_64 < (int64_t) minWorldY) l5_64 = (int64_t) minWorldY;
                            int64_t i6_64 = (int64_t) PILLOW_FN(ore_ceil_int)(yMid + d26) - 1;
                            if (i6_64 > (int64_t) maxWorldY) i6_64 = (int64_t) maxWorldY;
                            if (l5_64 <= i6_64) {
                                int32_t l5 = (int32_t) l5_64;
                                int32_t i6 = (int32_t) i6_64;
                                int32_t j6 = rowBase + (k5 - zStart);
                                if (l5 < minYCol[j6]) minYCol[j6] = l5;
                                if (i6 > maxYCol[j6]) maxYCol[j6] = i6;
                            }
                        }
                    }
                }
            }
        }
    }

    int32_t bboxMinX = INT32_MAX, bboxMaxX = INT32_MIN;
    int32_t bboxMinY = INT32_MAX, bboxMaxY = INT32_MIN;
    int32_t bboxMinZ = INT32_MAX, bboxMaxZ = INT32_MIN;
    int64_t workEstimate = 0;

    if (minRelX <= maxRelX && minRelZ <= maxRelZ && clipMinX <= clipMaxX && clipMinZ <= clipMaxZ) {
        int32_t cMinRelX = minRelX;
        int32_t cMaxRelX = maxRelX;
        int32_t cMinRelZ = minRelZ;
        int32_t cMaxRelZ = maxRelZ;
        int64_t cxLo = (int64_t) clipMinX - (int64_t) xStart;
        int64_t cxHi = (int64_t) clipMaxX - (int64_t) xStart;
        int64_t czLo = (int64_t) clipMinZ - (int64_t) zStart;
        int64_t czHi = (int64_t) clipMaxZ - (int64_t) zStart;
        if (cxLo > (int64_t) cMinRelX) cMinRelX = (cxLo > (int64_t) sizeXZ) ? sizeXZ : (int32_t) cxLo;
        if (cxHi < (int64_t) cMaxRelX) cMaxRelX = (cxHi < -1) ? -1 : (int32_t) cxHi;
        if (czLo > (int64_t) cMinRelZ) cMinRelZ = (czLo > (int64_t) sizeXZ) ? sizeXZ : (int32_t) czLo;
        if (czHi < (int64_t) cMaxRelZ) cMaxRelZ = (czHi < -1) ? -1 : (int32_t) czHi;

        for (int32_t kx = cMinRelX; kx <= cMaxRelX; ++kx) {
            int32_t wx = xStart + kx;
            int32_t row = kx * sizeXZ;
            for (int32_t kz = cMinRelZ; kz <= cMaxRelZ; ++kz) {
                int32_t y0 = minYCol[row + kz];
                if (y0 == INT32_MAX) continue;
                int32_t y1 = maxYCol[row + kz];
                if (y0 > y1) continue;
                int32_t wz = zStart + kz;
                if (wx < bboxMinX) bboxMinX = wx;
                if (wx > bboxMaxX) bboxMaxX = wx;
                if (y0 < bboxMinY) bboxMinY = y0;
                if (y1 > bboxMaxY) bboxMaxY = y1;
                if (wz < bboxMinZ) bboxMinZ = wz;
                if (wz > bboxMaxZ) bboxMaxZ = wz;
                workEstimate += (int64_t) y1 - (int64_t) y0 + 1;
            }
        }
    }

    outBounds11[0] = minRelX;
    outBounds11[1] = maxRelX;
    outBounds11[2] = minRelZ;
    outBounds11[3] = maxRelZ;
    outBounds11[4] = bboxMinX;
    outBounds11[5] = bboxMaxX;
    outBounds11[6] = bboxMinY;
    outBounds11[7] = bboxMaxY;
    outBounds11[8] = bboxMinZ;
    outBounds11[9] = bboxMaxZ;
    outBounds11[10] = workEstimate > (int64_t) INT32_MAX ? INT32_MAX : (int32_t) workEstimate;
    return 0;
}

/*
 * Wave 26B: L1-hot section-major subsurface bulk filler for 26.4.1 ChunkTerrainBuilder.
 * Handles constant sections, vertical gradient sections (bedrock & deepslate), and 3D noise-band
 * sections (sulfur_caves & ice_caves, pure or mixed biome) in a single 8 KiB flat[4096] pass.
 */
static inline float PILLOW_FN(xoro_next_float_at)(int32_t wx, int32_t wy, int32_t wz, uint64_t seedLo, uint64_t seedHi) {
    int32_t xMul = (int32_t) ((uint32_t) wx * UINT32_C(3129871));
    uint64_t l = (uint64_t) (int64_t) xMul
            ^ ((uint64_t) (int64_t) wz * UINT64_C(116129781))
            ^ (uint64_t) (int64_t) wy;
    l = l * l * UINT64_C(42317861) + l * UINT64_C(11);
    uint64_t seed = (l >> 16) | ((l & (UINT64_C(1) << 63)) ? UINT64_C(0xFFFF000000000000) : UINT64_C(0));
    uint64_t lo = seed ^ seedLo;
    uint64_t hi = seedHi;
    if ((lo | hi) == UINT64_C(0)) {
        lo = UINT64_C(0x9E3779B97F4A7C15);
        hi = UINT64_C(0x6A09E667F3BCC909);
    }
    uint64_t sum = lo + hi;
    uint64_t rot = (sum << 17) | (sum >> 47);
    uint64_t first = rot + lo;
    return (float) (first >> 40) * 5.9604645e-8f;
}

#if defined(PILLOW_USE_AVX512)
static inline void PILLOW_FN(xoro_next_float_x8_avx512)(
        int32_t wx0, int32_t wy, int32_t wz,
        uint64_t seedLo, uint64_t seedHi,
        float *out8) {
    const __m512i vWx = _mm512_add_epi32(_mm512_set1_epi32(wx0),
            _mm512_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7, 0, 0, 0, 0, 0, 0, 0, 0));
    const __m256i vWx8 = _mm512_castsi512_si256(vWx);
    const __m256i vXMul32 = _mm256_mullo_epi32(vWx8, _mm256_set1_epi32(3129871));
    const __m512i vXMul64 = _mm512_cvtepi32_epi64(vXMul32);
    const uint64_t yzXor = ((uint64_t) (int64_t) wz * UINT64_C(116129781)) ^ (uint64_t) (int64_t) wy;
    __m512i vL = _mm512_xor_si512(vXMul64, _mm512_set1_epi64((long long) yzXor));
    __m512i vL2 = _mm512_mullo_epi64(vL, vL);
    vL = _mm512_add_epi64(
            _mm512_mullo_epi64(vL2, _mm512_set1_epi64(42317861LL)),
            _mm512_mullo_epi64(vL, _mm512_set1_epi64(11LL)));
    __m512i vSeed = _mm512_srai_epi64(vL, 16);
    __m512i vLo = _mm512_xor_si512(vSeed, _mm512_set1_epi64((long long) seedLo));
    __m512i vHi = _mm512_set1_epi64((long long) seedHi);
    __mmask8 kZero = _mm512_cmpeq_epi64_mask(_mm512_or_si512(vLo, vHi), _mm512_setzero_si512());
    if (kZero != 0u) {
        vLo = _mm512_mask_mov_epi64(vLo, kZero, _mm512_set1_epi64((long long) UINT64_C(0x9E3779B97F4A7C15)));
        vHi = _mm512_mask_mov_epi64(vHi, kZero, _mm512_set1_epi64((long long) UINT64_C(0x6A09E667F3BCC909)));
    }
    __m512i vSum = _mm512_add_epi64(vLo, vHi);
    __m512i vRot = _mm512_rol_epi64(vSum, 17);
    __m512i vFirst = _mm512_add_epi64(vRot, vLo);
    __m512i vMant = _mm512_srli_epi64(vFirst, 40);
    __m256i vMant32 = _mm512_cvtepi64_epi32(vMant);
    __m256 vF = _mm256_mul_ps(_mm256_cvtepi32_ps(vMant32), _mm256_set1_ps(5.9604645e-8f));
    _mm256_storeu_ps(out8, vF);
}
#endif

int32_t PILLOW_FN(pillow_fill_sub_section_264)(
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
        int32_t *outStats) {
    if (!flat || !nativeBlocks || !outLavaIdx || !outFluidIdx || !outStats) {
        return -1;
    }
    if (nativeSizeY <= 0 || nativeSizeY > 512 || secRelY < 0 || (int64_t) secRelY + 16 > (int64_t) nativeSizeY || fbSid <= 0 || fbSid > 65535) {
        return -1;
    }
    if (hasGrad && (gradSid <= 0 || gradSid > 65535 || !gradProbs16)) {
        return -1;
    }
    if (bandCount < 0 || bandCount > 8) {
        return -1;
    }
    if (bandCount > 0 && (!bandNoise || !bandMin || !bandMax || !bandSid)) {
        return -1;
    }

    const uint16_t uFb = (uint16_t) fbSid;
    const uint16_t uGrad = (uint16_t) gradSid;
    const uint16_t uWater = waterSid > 0 ? (uint16_t) waterSid : 0u;
    const uint16_t uLava = (outStats[0] > 0 && outStats[0] <= 65535) ? (uint16_t) outStats[0] : 0u;
    const uint64_t uSeedLo = (uint64_t) rngSeedLo;
    const uint64_t uSeedHi = (uint64_t) rngSeedHi;

    int32_t addedNonEmpty = 0;
    int32_t addedFluid = 0;
    uint32_t usedMask = 0u;
    uint16_t palOrder[16];
    int32_t palCount = 0;
    int32_t lavaCount = 0;
    int32_t fluidUpdateCount = 0;

#define PILLOW_SUB_RECORD_PAL(bit, sidVal) do { \
    if ((usedMask & (bit)) == 0u) { \
        usedMask |= (bit); \
        uint16_t _sv = (sidVal); \
        if (_sv != 0u && palCount < 16) { \
            int32_t _dup = 0; \
            for (int32_t _pi = 0; _pi < palCount; ++_pi) { \
                if (palOrder[_pi] == _sv) { _dup = 1; break; } \
            } \
            if (!_dup) palOrder[palCount++] = _sv; \
        } \
    } \
} while (0)

    /* Wave 28.2: O(1)-gated whole-section uniform-solid AVX-512/AVX2 fast paths (no 256-col pre-scan!) */
    const int32_t all256Solid = (outStats[1] != 0);
    if (bandCount == 0 && all256Solid) {
        if (1) {
            if (!hasGrad) {
#if defined(PILLOW_USE_AVX512)
                __m512i vFb = _mm512_set1_epi16((short) uFb);
                for (int32_t i = 0; i < 4096; i += 32) {
                    _mm512_storeu_si512((void *) (flat + i), vFb);
                }
#elif defined(PILLOW_USE_AVX2)
                __m256i vFb = _mm256_set1_epi16((short) uFb);
                for (int32_t i = 0; i < 4096; i += 16) {
                    _mm256_storeu_si256((__m256i *) (flat + i), vFb);
                }
#else
                for (int32_t i = 0; i < 4096; ++i) {
                    flat[i] = uFb;
                }
#endif
                outStats[0] = 4096;
                outStats[1] = 0;
                outStats[2] = 1;
                outStats[3] = 0;
                outStats[4] = 0;
                outStats[5] = 1;
                outStats[6] = (int32_t) uFb;
                return 0;
            }
            /* Whole-section solid + vertical gradient: fill contiguous 256-short Y-planes */
            for (int32_t ly = 15; ly >= 0; --ly) {
                const int32_t wy = secBot + ly;
                uint16_t *plane = flat + (ly << 8);
                if (wy <= trueY) {
#if defined(PILLOW_USE_AVX512)
                    __m512i vG = _mm512_set1_epi16((short) uGrad);
                    for (int32_t i = 0; i < 256; i += 32) _mm512_storeu_si512((void *) (plane + i), vG);
#elif defined(PILLOW_USE_AVX2)
                    __m256i vG = _mm256_set1_epi16((short) uGrad);
                    for (int32_t i = 0; i < 256; i += 16) _mm256_storeu_si256((__m256i *) (plane + i), vG);
#else
                    for (int32_t i = 0; i < 256; ++i) plane[i] = uGrad;
#endif
                } else if (wy >= falseY) {
#if defined(PILLOW_USE_AVX512)
                    __m512i vF = _mm512_set1_epi16((short) uFb);
                    for (int32_t i = 0; i < 256; i += 32) _mm512_storeu_si512((void *) (plane + i), vF);
#elif defined(PILLOW_USE_AVX2)
                    __m256i vF = _mm256_set1_epi16((short) uFb);
                    for (int32_t i = 0; i < 256; i += 16) _mm256_storeu_si256((__m256i *) (plane + i), vF);
#else
                    for (int32_t i = 0; i < 256; ++i) plane[i] = uFb;
#endif
                } else {
                    const double prob = gradProbs16[ly];
#if defined(PILLOW_USE_AVX512)
                    __m512d vProb = _mm512_set1_pd(prob);
                    __m128i vFb8 = _mm_set1_epi16((short) uFb);
                    __m128i vGrad8 = _mm_set1_epi16((short) uGrad);
                    for (int32_t lz = 0; lz < 16; ++lz) {
                        const int32_t wz = chunkMinZ + lz;
                        uint16_t *row = plane + (lz << 4);
                        float rf0[8], rf1[8];
                        PILLOW_FN(xoro_next_float_x8_avx512)(chunkMinX, wy, wz, uSeedLo, uSeedHi, rf0);
                        PILLOW_FN(xoro_next_float_x8_avx512)(chunkMinX + 8, wy, wz, uSeedLo, uSeedHi, rf1);
                        __mmask8 m0 = _mm512_cmp_pd_mask(_mm512_cvtps_pd(_mm256_loadu_ps(rf0)), vProb, _CMP_LT_OQ);
                        __mmask8 m1 = _mm512_cmp_pd_mask(_mm512_cvtps_pd(_mm256_loadu_ps(rf1)), vProb, _CMP_LT_OQ);
                        _mm_storeu_si128((__m128i *) row, _mm_mask_mov_epi16(vFb8, m0, vGrad8));
                        _mm_storeu_si128((__m128i *) (row + 8), _mm_mask_mov_epi16(vFb8, m1, vGrad8));
                    }
#else
                    for (int32_t lz = 0; lz < 16; ++lz) {
                        const int32_t wz = chunkMinZ + lz;
                        uint16_t *row = plane + (lz << 4);
                        for (int32_t lx = 0; lx < 16; ++lx) {
                            row[lx] = ((double) PILLOW_FN(xoro_next_float_at)(chunkMinX + lx, wy, wz, uSeedLo, uSeedHi) < prob)
                                    ? uGrad : uFb;
                        }
                    }
#endif
                }
            }
            /* Reconstruct exact Vanilla (lx outer, lz middle, ly top-down) first-encounter palette order */
            for (int32_t lx = 0; lx < 16 && usedMask != 3u; ++lx) {
                for (int32_t lz = 0; lz < 16 && usedMask != 3u; ++lz) {
                    const int32_t xzOff = (lz << 4) | lx;
                    for (int32_t ly = 15; ly >= 0 && usedMask != 3u; --ly) {
                        uint16_t sv = flat[(ly << 8) | xzOff];
                        if (sv == uGrad) {
                            PILLOW_SUB_RECORD_PAL(2u, uGrad);
                        } else {
                            PILLOW_SUB_RECORD_PAL(1u, uFb);
                        }
                    }
                }
            }
            outStats[0] = 4096;
            outStats[1] = 0;
            outStats[2] = (int32_t) usedMask;
            outStats[3] = 0;
            outStats[4] = 0;
            outStats[5] = palCount;
            for (int32_t pi = 0; pi < palCount; ++pi) {
                outStats[6 + pi] = (int32_t) palOrder[pi];
            }
            return 0;
        }
    }

    for (int32_t lx = 0; lx < 16; ++lx) {
        const int32_t wx = chunkMinX + lx;
        const int32_t colXBase = lx << 4;
        for (int32_t lz = 0; lz < 16; ++lz) {
            const int32_t wz = chunkMinZ + lz;
            const int32_t colXZ = colXBase | lz;
            const int32_t xzOff = (lz << 4) | lx;
            const uint8_t *col = nativeBlocks + (size_t) colXZ * (size_t) nativeSizeY + (size_t) secRelY;

            uint64_t w0, w1;
            memcpy(&w0, col, 8);
            memcpy(&w1, col + 8, 8);
            if ((w0 | w1) == UINT64_C(0)) {
                continue;
            }

            const int32_t allSolid = (w0 == UINT64_C(0x0101010101010101) && w1 == UINT64_C(0x0101010101010101));
            if (allSolid && bandCount == 0) {
                if (!hasGrad) {
                    for (int32_t ly = 15; ly >= 0; --ly) {
                        flat[(ly << 8) | xzOff] = uFb;
                    }
                    addedNonEmpty += 16;
                    PILLOW_SUB_RECORD_PAL(1u, uFb);
                } else {
                    for (int32_t ly = 15; ly >= 0; --ly) {
                        const int32_t wy = secBot + ly;
                        if (wy <= trueY) {
                            flat[(ly << 8) | xzOff] = uGrad;
                            PILLOW_SUB_RECORD_PAL(2u, uGrad);
                        } else if (wy >= falseY) {
                            flat[(ly << 8) | xzOff] = uFb;
                            PILLOW_SUB_RECORD_PAL(1u, uFb);
                        } else {
                            if ((double) PILLOW_FN(xoro_next_float_at)(wx, wy, wz, uSeedLo, uSeedHi) < gradProbs16[ly]) {
                                flat[(ly << 8) | xzOff] = uGrad;
                                PILLOW_SUB_RECORD_PAL(2u, uGrad);
                            } else {
                                flat[(ly << 8) | xzOff] = uFb;
                                PILLOW_SUB_RECORD_PAL(1u, uFb);
                            }
                        }
                    }
                    addedNonEmpty += 16;
                }
                continue;
            }

            const float *colBandNoise = bandCount > 0 ? (bandNoise + (colXZ << 4)) : NULL;
            for (int32_t ly = 15; ly >= 0; --ly) {
                const uint8_t b = col[ly];
                const uint32_t kind = (uint32_t) (b & 3u);
                if (kind == 0u) {
                    continue;
                }
                const int32_t fIdx = (ly << 8) | xzOff;
                if (kind == 1u) {
                    const int32_t wy = secBot + ly;
                    uint16_t chosen = 0u;
                    uint32_t chosenBit = 0u;
                    if (hasGrad && gradBeforeBands) {
                        int32_t hit = 0;
                        if (wy <= trueY) {
                            hit = 1;
                        } else if (wy < falseY) {
                            hit = ((double) PILLOW_FN(xoro_next_float_at)(wx, wy, wz, uSeedLo, uSeedHi) < gradProbs16[ly]);
                        }
                        if (hit) {
                            chosen = uGrad;
                            chosenBit = 2u;
                        }
                    }
                    if (chosen == 0u && bandCount > 0 && (!bandBiomeMask || bandBiomeMask[fIdx] != 0u)) {
                        const double nval = (double) colBandNoise[ly];
                        for (int32_t bi = 0; bi < bandCount; ++bi) {
                            if (nval >= bandMin[bi] && nval <= bandMax[bi]) {
                                chosen = bandSid[bi];
                                chosenBit = 1u << (4 + bi);
                                break;
                            }
                        }
                    }
                    if (chosen == 0u && hasGrad && !gradBeforeBands) {
                        int32_t hit = 0;
                        if (wy <= trueY) {
                            hit = 1;
                        } else if (wy < falseY) {
                            hit = ((double) PILLOW_FN(xoro_next_float_at)(wx, wy, wz, uSeedLo, uSeedHi) < gradProbs16[ly]);
                        }
                        if (hit) {
                            chosen = uGrad;
                            chosenBit = 2u;
                        }
                    }
                    if (chosen == 0u) {
                        chosen = uFb;
                        chosenBit = 1u;
                    }
                    flat[fIdx] = chosen;
                    PILLOW_SUB_RECORD_PAL(chosenBit, chosen);
                    ++addedNonEmpty;
                } else if (kind == 2u && uWater != 0u) {
                    flat[fIdx] = uWater;
                    PILLOW_SUB_RECORD_PAL(4u, uWater);
                    ++addedNonEmpty;
                    ++addedFluid;
                    if ((b & 0x10u) != 0u) {
                        outFluidIdx[fluidUpdateCount++] = fIdx;
                    }
                } else {
                    /* kind == 3 (LAVA) or water when uWater == 0: defer to Java sec.setBlockState, but record exact first-encounter palette order */
                    if (kind == 3u && uLava != 0u) {
                        PILLOW_SUB_RECORD_PAL(8u, uLava);
                    }
                    outLavaIdx[lavaCount++] = fIdx | ((int32_t) kind << 12) | ((b & 0x10u) ? (1 << 16) : 0);
                }
            }
        }
    }

#undef PILLOW_SUB_RECORD_PAL

    outStats[0] = addedNonEmpty;
    outStats[1] = addedFluid;
    outStats[2] = (int32_t) usedMask;
    outStats[3] = lavaCount;
    outStats[4] = fluidUpdateCount;
    outStats[5] = palCount;
    for (int32_t pi = 0; pi < palCount; ++pi) {
        outStats[6 + pi] = (int32_t) palOrder[pi];
    }
    return 0;
}
