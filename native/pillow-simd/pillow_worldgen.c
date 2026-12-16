/*
 * PillowMC Wave 14 Native Worldgen Kernels (C11, strict IEEE-754 parity, zero JIT warmup).
 *
 * Compiled with -ffp-contract=off so every floating-point operation matches Vanilla Java
 * scalar rounding (0.0 ULP). All pointers and lengths are validated by PillowNativeSimd.java
 * and defensively checked here before dereferencing.
 */
#pragma STDC FP_CONTRACT OFF

#include "pillow_simd.h"
#include <math.h>
#include <stdint.h>
#include <string.h>

static inline int32_t floor_div_i64_to_i32(int64_t a, int32_t b) {
    int64_t q = a / b;
    int64_t r = a % b;
    if (r != 0 && a < 0) {
        --q;
    }
    if (q < INT32_MIN) return INT32_MIN;
    if (q > INT32_MAX) return INT32_MAX;
    return (int32_t) q;
}

static inline double java_fast_inv_sqrt(double d) {
    double half = 0.5 * d;
    int64_t bits;
    memcpy(&bits, &d, sizeof(bits));
    bits = INT64_C(6910469410427058090) - (bits >> 1);
    double y;
    memcpy(&y, &bits, sizeof(y));
    return y * (1.5 - half * y * y);
}

/*
 * Exact Beardifier.sampleVolume native kernel.
 * piece layout (8 ints per piece): [bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ, groundY, adjCode]
 * adjCode: 0=NONE, 1=BURY, 2=BEARD_THIN, 3=BEARD_BOX, 4=ENCAPSULATE
 * junc layout (3 ints per junction): [sx, sy, sz]
 */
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
        const float *beardJunc04) {
    if (stepX <= 0 || stepY <= 0 || stepZ <= 0 || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
        return;
    }

    for (int32_t p = 0; p < pieceCount; ++p) {
        const int32_t *pc = pieces + (p * 8);
        const int32_t bMinX = pc[0];
        const int32_t bMinY = pc[1];
        const int32_t bMinZ = pc[2];
        const int32_t bMaxX = pc[3];
        const int32_t bMaxY = pc[4];
        const int32_t bMaxZ = pc[5];
        const int32_t groundY = pc[6];
        const int32_t adj = pc[7];
        if (adj <= 0 || adj > 4) continue;

        int32_t padXZ;
        int64_t minWorldY;
        int64_t maxWorldY;
        if (adj == 2) { /* BEARD_THIN */
            padXZ = 11;
            minWorldY = (int64_t) groundY - 12;
            maxWorldY = (int64_t) groundY + 11;
        } else if (adj == 1) { /* BURY */
            padXZ = 5;
            minWorldY = (int64_t) groundY - 11;
            maxWorldY = (int64_t) groundY + 11;
        } else if (adj == 4) { /* ENCAPSULATE */
            padXZ = 11;
            minWorldY = (int64_t) bMinY - 11;
            maxWorldY = (int64_t) bMaxY + 11;
        } else { /* BEARD_BOX */
            padXZ = 11;
            int64_t yLo = groundY < bMaxY ? (int64_t) groundY : (int64_t) bMaxY;
            int64_t yHi = groundY > bMaxY ? (int64_t) groundY : (int64_t) bMaxY;
            minWorldY = yLo - 11;
            maxWorldY = yHi + 11;
        }

        int32_t ix0 = floor_div_i64_to_i32((int64_t) bMinX - padXZ - volMinX, stepX);
        if (ix0 < 0) ix0 = 0;
        int32_t ix1 = floor_div_i64_to_i32((int64_t) bMaxX + padXZ - volMinX, stepX);
        if (ix1 >= sizeX) ix1 = sizeX - 1;
        if (ix0 > ix1) continue;

        int32_t iy0 = floor_div_i64_to_i32(minWorldY - volMinY, stepY);
        if (iy0 < 0) iy0 = 0;
        int32_t iy1 = floor_div_i64_to_i32(maxWorldY - volMinY, stepY);
        if (iy1 >= sizeY) iy1 = sizeY - 1;
        if (iy0 > iy1) continue;

        int32_t iz0 = floor_div_i64_to_i32((int64_t) bMinZ - padXZ - volMinZ, stepZ);
        if (iz0 < 0) iz0 = 0;
        int32_t iz1 = floor_div_i64_to_i32((int64_t) bMaxZ + padXZ - volMinZ, stepZ);
        if (iz1 >= sizeZ) iz1 = sizeZ - 1;
        if (iz0 > iz1) continue;

        for (int32_t ix = ix0; ix <= ix1; ++ix) {
            const int32_t wx = volMinX + ix * stepX;
            int32_t dx = bMinX - wx;
            if (wx - bMaxX > dx) dx = wx - bMaxX;
            if (dx < 0) dx = 0;
            if (dx > padXZ) continue;
            const int32_t xBase = ix * sizeZ;

            for (int32_t iz = iz0; iz <= iz1; ++iz) {
                const int32_t wz = volMinZ + iz * stepZ;
                int32_t dz = bMinZ - wz;
                if (wz - bMaxZ > dz) dz = wz - bMaxZ;
                if (dz < 0) dz = 0;
                if (dz > padXZ) continue;
                const int32_t colBase = xOuter ? ((iz + xBase) * sizeY) : ((ix + iz * sizeX) * sizeY);

                if (adj == 2) { /* BEARD_THIN */
                    const int32_t kBase = (dz + 12) * 576 + (dx + 12) * 24;
                    for (int32_t iy = iy0; iy <= iy1; ++iy) {
                        const int32_t j1 = (volMinY + iy * stepY) - groundY + 12;
                        if ((uint32_t) j1 < 24u) {
                            raw[colBase + iy] += beardThin08[kBase + j1];
                        }
                    }
                } else if (adj == 3) { /* BEARD_BOX */
                    const int32_t kBase = (dz + 12) * 576 + (dx + 12) * 24;
                    const float dx2dz2 = (float) (dx * dx + dz * dz);
                    for (int32_t iy = iy0; iy <= iy1; ++iy) {
                        const int32_t wy = volMinY + iy * stepY;
                        int32_t dy = groundY - wy;
                        if (wy - bMaxY > dy) dy = wy - bMaxY;
                        if (dy < 0) dy = 0;
                        const int32_t j1 = dy + 12;
                        if ((uint32_t) j1 < 24u) {
                            const float f = (float) (wy - groundY) + 0.5f;
                            const float f1 = dx2dz2 + f * f;
                            const float f2 = -f * (float) java_fast_inv_sqrt((double) (f1 / 2.0f)) / 2.0f;
                            raw[colBase + iy] += f2 * beardKernel[kBase + j1] * 0.8f;
                        }
                    }
                } else if (adj == 1) { /* BURY */
                    const float dx2dz2 = (float) (dx * dx + dz * dz);
                    if (dx2dz2 >= 36.0f) continue;
                    for (int32_t iy = iy0; iy <= iy1; ++iy) {
                        const int32_t wy = volMinY + iy * stepY;
                        const float dyHalf = (float) (wy - groundY) / 2.0f;
                        const float lenSq = dx2dz2 + dyHalf * dyHalf;
                        if (lenSq < 36.0f) {
                            raw[colBase + iy] += 1.0f - (float) sqrt((double) lenSq) / 6.0f;
                        }
                    }
                } else { /* ENCAPSULATE */
                    const float dxHalf = (float) dx / 2.0f;
                    const float dzHalf = (float) dz / 2.0f;
                    const float dx2dz2 = dxHalf * dxHalf + dzHalf * dzHalf;
                    if (dx2dz2 >= 36.0f) continue;
                    const float interiorContrib = (1.0f - (float) sqrt((double) dx2dz2) / 6.0f) * 0.8f;
                    for (int32_t iy = iy0; iy <= iy1; ++iy) {
                        const int32_t wy = volMinY + iy * stepY;
                        if (wy >= bMinY && wy <= bMaxY) {
                            raw[colBase + iy] += interiorContrib;
                        } else {
                            const int32_t dy = wy < bMinY ? (bMinY - wy) : (wy - bMaxY);
                            const float dyHalf = (float) dy / 2.0f;
                            const float lenSq = dx2dz2 + dyHalf * dyHalf;
                            if (lenSq < 36.0f) {
                                raw[colBase + iy] += (1.0f - (float) sqrt((double) lenSq) / 6.0f) * 0.8f;
                            }
                        }
                    }
                }
            }
        }
    }

    for (int32_t j = 0; j < juncCount; ++j) {
        const int32_t *jc = juncs + (j * 3);
        const int32_t sx = jc[0];
        const int32_t sy = jc[1];
        const int32_t sz = jc[2];

        int32_t ix0 = floor_div_i64_to_i32((int64_t) sx - 12 - volMinX, stepX);
        if (ix0 < 0) ix0 = 0;
        int32_t ix1 = floor_div_i64_to_i32((int64_t) sx + 11 - volMinX, stepX);
        if (ix1 >= sizeX) ix1 = sizeX - 1;
        if (ix0 > ix1) continue;

        int32_t iy0 = floor_div_i64_to_i32((int64_t) sy - 12 - volMinY, stepY);
        if (iy0 < 0) iy0 = 0;
        int32_t iy1 = floor_div_i64_to_i32((int64_t) sy + 11 - volMinY, stepY);
        if (iy1 >= sizeY) iy1 = sizeY - 1;
        if (iy0 > iy1) continue;

        int32_t iz0 = floor_div_i64_to_i32((int64_t) sz - 12 - volMinZ, stepZ);
        if (iz0 < 0) iz0 = 0;
        int32_t iz1 = floor_div_i64_to_i32((int64_t) sz + 11 - volMinZ, stepZ);
        if (iz1 >= sizeZ) iz1 = sizeZ - 1;
        if (iz0 > iz1) continue;

        for (int32_t ix = ix0; ix <= ix1; ++ix) {
            const int32_t i1 = (volMinX + ix * stepX) - sx + 12;
            if ((uint32_t) i1 >= 24u) continue;
            const int32_t xBase = ix * sizeZ;
            const int32_t kxOff = i1 * 24;

            for (int32_t iz = iz0; iz <= iz1; ++iz) {
                const int32_t k1 = (volMinZ + iz * stepZ) - sz + 12;
                if ((uint32_t) k1 >= 24u) continue;
                const int32_t kBase = k1 * 576 + kxOff;
                const int32_t colBase = xOuter ? ((iz + xBase) * sizeY) : ((ix + iz * sizeX) * sizeY);

                for (int32_t iy = iy0; iy <= iy1; ++iy) {
                    const int32_t j1 = (volMinY + iy * stepY) - sy + 12;
                    if ((uint32_t) j1 < 24u) {
                        raw[colBase + iy] += beardJunc04[kBase + j1];
                    }
                }
            }
        }
    }
}

/*
 * Fast unrolled 4/5/6/8-bit PalettedContainer flat-cell packer (4096 cells).
 */
static inline uint64_t safe_pal_idx(const uint8_t *index, uint32_t indexLen, uint16_t sid, uint64_t mask) {
    return (uint32_t) sid < indexLen ? ((uint64_t) index[sid] & mask) : 0ULL;
}

PILLOW_API int32_t pillow_pack_flat_cells(
        const uint16_t *flatIds,
        const uint8_t *index,
        int32_t indexLen,
        uint64_t *rawLongs,
        int32_t memBits) {
    if (indexLen <= 0) return -1;
    const uint32_t idxLen = (uint32_t) indexLen;

    if (memBits == 4) {
        for (int32_t w = 0, i = 0; w < 256; ++w, i += 16) {
            rawLongs[w] =
                    safe_pal_idx(index, idxLen, flatIds[i], 15ULL)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 1], 15ULL) << 4)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 2], 15ULL) << 8)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 3], 15ULL) << 12)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 4], 15ULL) << 16)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 5], 15ULL) << 20)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 6], 15ULL) << 24)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 7], 15ULL) << 28)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 8], 15ULL) << 32)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 9], 15ULL) << 36)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 10], 15ULL) << 40)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 11], 15ULL) << 44)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 12], 15ULL) << 48)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 13], 15ULL) << 52)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 14], 15ULL) << 56)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 15], 15ULL) << 60);
        }
        return 256;
    }
    if (memBits == 5) {
        int32_t i = 0;
        for (int32_t w = 0; w < 341; ++w, i += 12) {
            rawLongs[w] =
                    safe_pal_idx(index, idxLen, flatIds[i], 31ULL)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 1], 31ULL) << 5)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 2], 31ULL) << 10)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 3], 31ULL) << 15)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 4], 31ULL) << 20)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 5], 31ULL) << 25)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 6], 31ULL) << 30)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 7], 31ULL) << 35)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 8], 31ULL) << 40)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 9], 31ULL) << 45)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 10], 31ULL) << 50)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 11], 31ULL) << 55);
        }
        rawLongs[341] =
                safe_pal_idx(index, idxLen, flatIds[4092], 31ULL)
              | (safe_pal_idx(index, idxLen, flatIds[4093], 31ULL) << 5)
              | (safe_pal_idx(index, idxLen, flatIds[4094], 31ULL) << 10)
              | (safe_pal_idx(index, idxLen, flatIds[4095], 31ULL) << 15);
        return 342;
    }
    if (memBits == 6) {
        int32_t i = 0;
        for (int32_t w = 0; w < 409; ++w, i += 10) {
            rawLongs[w] =
                    safe_pal_idx(index, idxLen, flatIds[i], 63ULL)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 1], 63ULL) << 6)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 2], 63ULL) << 12)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 3], 63ULL) << 18)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 4], 63ULL) << 24)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 5], 63ULL) << 30)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 6], 63ULL) << 36)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 7], 63ULL) << 42)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 8], 63ULL) << 48)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 9], 63ULL) << 54);
        }
        rawLongs[409] =
                safe_pal_idx(index, idxLen, flatIds[4090], 63ULL)
              | (safe_pal_idx(index, idxLen, flatIds[4091], 63ULL) << 6)
              | (safe_pal_idx(index, idxLen, flatIds[4092], 63ULL) << 12)
              | (safe_pal_idx(index, idxLen, flatIds[4093], 63ULL) << 18)
              | (safe_pal_idx(index, idxLen, flatIds[4094], 63ULL) << 24)
              | (safe_pal_idx(index, idxLen, flatIds[4095], 63ULL) << 30);
        return 410;
    }
    if (memBits == 8) {
        for (int32_t w = 0, i = 0; w < 512; ++w, i += 8) {
            rawLongs[w] =
                    safe_pal_idx(index, idxLen, flatIds[i], 255ULL)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 1], 255ULL) << 8)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 2], 255ULL) << 16)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 3], 255ULL) << 24)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 4], 255ULL) << 32)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 5], 255ULL) << 40)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 6], 255ULL) << 48)
                  | (safe_pal_idx(index, idxLen, flatIds[i + 7], 255ULL) << 56);
        }
        return 512;
    }
    return -1;
}

/*
 * Exact Climate.RTree 5D group batch search across all columns in a chunk.
 * Returns 1 on success, 0 if any column exceeds int32-safe coordinate range or tree depth > 64.
 */
static inline int64_t node_dist_5d_int(
        const int32_t *bounds, const int64_t *offSq, int32_t idx,
        int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i5) {
    const int32_t *b = bounds + (idx * 12);
    int64_t sum = offSq[idx];
    int32_t d;

    d = i0 - b[3]; if (b[2] - i0 > d) d = b[2] - i0; if (d > 0) sum += (int64_t) d * d;
    d = i1 - b[5]; if (b[4] - i1 > d) d = b[4] - i1; if (d > 0) sum += (int64_t) d * d;
    d = i2 - b[7]; if (b[6] - i2 > d) d = b[6] - i2; if (d > 0) sum += (int64_t) d * d;
    d = i3 - b[9]; if (b[8] - i3 > d) d = b[8] - i3; if (d > 0) sum += (int64_t) d * d;
    d = i5 - b[11]; if (b[10] - i5 > d) d = b[10] - i5; if (d > 0) sum += (int64_t) d * d;
    return sum;
}

static int32_t search_group_5d(
        const int32_t *bounds, const int64_t *offSq,
        const int32_t *childStart, const int32_t *childEnd, int32_t nodeCount,
        int32_t targetDepth, int32_t depthHiDelta, int32_t i0, int32_t i1, int32_t i2, int32_t i3, int32_t i5,
        int32_t hintNode, int32_t *outNode, int64_t *outDist, uint8_t *outTied) {
    if (nodeCount <= 0) return 0;

    int32_t bestNode = -1;
    int64_t bestDist = INT64_MAX;
    uint8_t tied = 0;
    const int32_t targetEffHi = targetDepth + depthHiDelta;

    if (hintNode >= 0 && hintNode < nodeCount && childStart[hintNode] < 0) {
        const int32_t *hb = bounds + (hintNode * 12);
        if (hb[0] == targetDepth && hb[1] == targetEffHi) {
            bestNode = hintNode;
            bestDist = node_dist_5d_int(bounds, offSq, hintNode, i0, i1, i2, i3, i5);
        }
    }

    int32_t start = childStart[0];
    if (start < 0) {
        if (bounds[0] == targetDepth && bounds[1] == targetEffHi) {
            *outNode = 0;
            *outDist = node_dist_5d_int(bounds, offSq, 0, i0, i1, i2, i3, i5);
            *outTied = 0;
        } else {
            *outNode = -1;
            *outDist = INT64_MAX;
            *outTied = 1;
        }
        return 1;
    }

    int32_t end = childEnd[0];
    if (start < 0 || end < start || end > nodeCount) return 0;

    int32_t stackStart[64];
    int32_t stackEnd[64];
    int32_t stackDepth[64];
    int32_t sp = 0;
    int32_t depth = 1;
    int32_t cur = start;

    while (1) {
        while (cur < end) {
            const int32_t c = cur++;
            const int32_t *b = bounds + (c * 12);
            if (targetDepth < b[0] || targetEffHi > b[1]) continue;
            const int32_t cs = childStart[c];
            if (cs < 0) {
                if (b[0] != targetDepth || b[1] != targetEffHi || c == bestNode) continue;
            }
            int64_t sum = offSq[c];
            if (tied ? (sum >= bestDist) : (sum > bestDist)) continue;

            int32_t d;
            d = i0 - b[3]; if (b[2] - i0 > d) d = b[2] - i0; if (d > 0) sum += (int64_t) d * d;
            if (tied ? (sum >= bestDist) : (sum > bestDist)) continue;
            d = i1 - b[5]; if (b[4] - i1 > d) d = b[4] - i1; if (d > 0) sum += (int64_t) d * d;
            if (tied ? (sum >= bestDist) : (sum > bestDist)) continue;
            d = i2 - b[7]; if (b[6] - i2 > d) d = b[6] - i2; if (d > 0) sum += (int64_t) d * d;
            if (tied ? (sum >= bestDist) : (sum > bestDist)) continue;
            d = i3 - b[9]; if (b[8] - i3 > d) d = b[8] - i3; if (d > 0) sum += (int64_t) d * d;
            if (tied ? (sum >= bestDist) : (sum > bestDist)) continue;
            d = i5 - b[11]; if (b[10] - i5 > d) d = b[10] - i5; if (d > 0) sum += (int64_t) d * d;
            if (tied ? (sum >= bestDist) : (sum > bestDist)) continue;

            if (cs < 0) {
                if (sum < bestDist) {
                    bestDist = sum;
                    bestNode = c;
                    tied = 0;
                } else {
                    tied = 1;
                }
            } else {
                const int32_t ce = childEnd[c];
                if (ce < cs || ce > nodeCount) return 0;
                if (depth >= 64) return 0;
                if (cur < end) {
                    if (sp >= 64) return 0;
                    stackStart[sp] = cur;
                    stackEnd[sp] = end;
                    stackDepth[sp] = depth;
                    ++sp;
                }
                ++depth;
                cur = cs;
                end = ce;
            }
        }
        if (sp == 0) break;
        --sp;
        cur = stackStart[sp];
        end = stackEnd[sp];
        depth = stackDepth[sp];
    }

    *outNode = bestNode;
    *outDist = bestDist;
    *outTied = tied;
    return 1;
}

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
        int32_t *prevGroupHints) {
    if (nodeCount <= 0 || colCount <= 0 || excLen < 0) return 0;

    for (int32_t e = 0; e < excLen; ++e) {
        if (exceptions[e] < 0 || exceptions[e] >= nodeCount) return 0;
    }

    int32_t hint0 = prevGroupHints[0];
    int32_t hint1 = prevGroupHints[1];

    for (int32_t col = 0; col < colCount; ++col) {
        const int64_t t0 = t0Arr[col];
        const int64_t t1 = t1Arr[col];
        const int64_t t2 = t2Arr[col];
        const int64_t t3 = t3Arr[col];
        const int64_t t5 = t5Arr[col];
        if (t0 < -500000000LL || t0 > 500000000LL
                || t1 < -500000000LL || t1 > 500000000LL
                || t2 < -500000000LL || t2 > 500000000LL
                || t3 < -500000000LL || t3 > 500000000LL
                || t5 < -500000000LL || t5 > 500000000LL) {
            return 0;
        }
        const int32_t i0 = (int32_t) t0;
        const int32_t i1 = (int32_t) t1;
        const int32_t i2 = (int32_t) t2;
        const int32_t i3 = (int32_t) t3;
        const int32_t i5 = (int32_t) t5;

        int32_t n0; int64_t d0; uint8_t td0;
        if (!search_group_5d(bounds, offSq, childStart, childEnd, nodeCount,
                targetDepth0, depthHiDelta, i0, i1, i2, i3, i5, hint0, &n0, &d0, &td0)) {
            return 0;
        }
        g0Node[col] = n0;
        g0D5[col] = d0;
        g0Tied[col] = td0;
        if (n0 >= 0) hint0 = n0;

        int32_t n1; int64_t d1; uint8_t td1;
        if (!search_group_5d(bounds, offSq, childStart, childEnd, nodeCount,
                targetDepth1, depthHiDelta, i0, i1, i2, i3, i5, hint1, &n1, &d1, &td1)) {
            return 0;
        }
        g1Node[col] = n1;
        g1D5[col] = d1;
        g1Tied[col] = td1;
        if (n1 >= 0) hint1 = n1;

        const int32_t excBase = col * excLen;
        for (int32_t e = 0; e < excLen; ++e) {
            excD5[excBase + e] = node_dist_5d_int(bounds, offSq, exceptions[e], i0, i1, i2, i3, i5);
        }
    }

    prevGroupHints[0] = hint0;
    prevGroupHints[1] = hint1;
    return 1;
}

/*
 * Exact ParallelChunkLighter.drainSelfSourceQueue native BFS kernel.
 *
 * state[0] = qHead, state[1] = qTail, state[2] = dirtyCount, state[3] = needWIdx
 * Return codes:
 *   0 = queue completely drained
 *   1 = need Java to copy flat section state[3] into flatSlab (then resume)
 *   2 = need Java to grow queue (then resume)
 *   3 = need Java to grow lightSlab / dirtySlots (then resume)
 *   4 = rare Java fallback for single entry at queue[state[0]] (partial-vs-partial / non-flat)
 *   5 = safepoint yield (maxSteps reached, resume immediately)
 */
static const int32_t LIGHT_DX[6] = { 0, 0, 0, 0, -1, 1 };
static const int32_t LIGHT_DY[6] = { -1, 1, 0, 0, 0, 0 };
static const int32_t LIGHT_DZ[6] = { 0, 0, -1, 1, 0, 0 };
static const int32_t LIGHT_OFF_DELTA[6] = { -256, 256, -16, 16, -1, 1 };
static const uint32_t LIGHT_SKIP_OPP[6] = {
    0x3Fu & ~(1u << 1),
    0x3Fu & ~(1u << 0),
    0x3Fu & ~(1u << 3),
    0x3Fu & ~(1u << 2),
    0x3Fu & ~(1u << 5),
    0x3Fu & ~(1u << 4)
};

static inline int32_t light_pack_entry(int32_t gx, int32_t gz, int32_t gy, int32_t level, uint32_t dirMask, int32_t fromEmpty) {
    uint32_t v = ((uint32_t) (gx & 63))
            | (((uint32_t) (gz & 63)) << 6)
            | (((uint32_t) (gy & 511)) << 12)
            | (((uint32_t) (level & 15)) << 21)
            | ((dirMask & 63u) << 25);
    if (fromEmpty) v |= 0x80000000u;
    return (int32_t) v;
}

static inline uint32_t ctz_u32(uint32_t x) {
    return (uint32_t) __builtin_ctz(x);
}

static inline int32_t light_pause_entry(
        int32_t *queue, int32_t *state, int32_t qHead, int32_t qTail, int32_t dirtyCount,
        int32_t entry, uint32_t rem, int32_t fromEmptyShape, int32_t code, int32_t needWIdx) {
    uint32_t updated = ((uint32_t) entry & ~(63u << 25)) | ((rem & 63u) << 25);
    if (fromEmptyShape) updated |= 0x80000000u;
    queue[qHead - 1] = (int32_t) updated;
    state[0] = qHead - 1;
    state[1] = qTail;
    state[2] = dirtyCount;
    state[3] = needWIdx;
    return code;
}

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
        int32_t maxSteps) {
    if (lightSecCount <= 0 || lightSecCount > 32 || maxLightHeight != (lightSecCount << 4)) {
        return 4;
    }
    int32_t qHead = state[0];
    int32_t qTail = state[1];
    int32_t dirtyCount = state[2];
    const uint32_t uTableLen = (uint32_t) tableLen;
    int32_t steps = 0;

    while (qHead < qTail) {
        if (steps >= maxSteps) {
            state[0] = qHead;
            state[1] = qTail;
            state[2] = dirtyCount;
            state[3] = -1;
            return 5;
        }
        if (qTail + 6 > queueCap) {
            state[0] = qHead;
            state[1] = qTail;
            state[2] = dirtyCount;
            state[3] = -1;
            return 2;
        }
        ++steps;

        const int32_t entry = queue[qHead++];
        const int32_t gx = entry & 63;
        const int32_t gz = (entry >> 6) & 63;
        const int32_t gy = (entry >> 12) & 511;
        const int32_t fromLevel = (entry >> 21) & 15;
        const uint32_t dirMask = ((uint32_t) entry >> 25) & 63u;
        int32_t fromEmptyShape = entry < 0 ? 1 : 0;

        if (gx >= 48 || gz >= 48 || gy >= maxLightHeight) {
            continue;
        }

        const int32_t fromCidx = (gz >> 4) * 3 + (gx >> 4);
        const int32_t fromLsy = gy >> 4;
        const int32_t fromSlot = fromCidx * lightSecCount + fromLsy;
        const int32_t fx = gx & 15;
        const int32_t fy = gy & 15;
        const int32_t fz = gz & 15;
        const int32_t fromOff = (fy << 8) | (fz << 4) | fx;
        const int32_t fromSlabIdx = slotToSlab[fromSlot];
        if (fromSlabIdx >= lightSlabCap) {
            return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, dirMask, fromEmptyShape, 4, -1);
        }
        uint8_t *const fromBuf = fromSlabIdx >= 0 ? (lightSlab + ((size_t) fromSlabIdx << 12)) : NULL;
        const int32_t curFromLevel = fromBuf != NULL ? (int32_t) fromBuf[fromOff] : (secFill[fromSlot] == 1 ? 15 : 0);
        if (curFromLevel != fromLevel) {
            continue;
        }

        const int32_t maxNewLevel = fromLevel - 1;
        const int32_t fromWorldSec = fromLsy - 1;
        const int32_t fromWIdx = (fromWorldSec >= 0 && fromWorldSec < worldSecCount) ? (fromCidx * worldSecCount + fromWorldSec) : -1;
        const uint8_t fromSecKind = fromWIdx >= 0 ? secKind[fromWIdx] : 0; /* 0 = SEC_EMPTY */
        int32_t fromFlatIdx = fromWIdx >= 0 ? wIdxToFlatSlab[fromWIdx] : -2;

        /* Fast interior path: all 6 neighbors live in the exact same section */
        if (fromBuf != NULL && fx > 0 && fx < 15 && fy > 0 && fy < 15 && fz > 0 && fz < 15) {
            if (fromSecKind == 0) { /* SEC_EMPTY */
                for (uint32_t rem = dirMask; rem != 0u; rem &= rem - 1u) {
                    const uint32_t d = ctz_u32(rem);
                    const int32_t nOff = fromOff + LIGHT_OFF_DELTA[d];
                    if (maxNewLevel > (int32_t) fromBuf[nOff]) {
                        fromBuf[nOff] = (uint8_t) maxNewLevel;
                        if (maxNewLevel > 1) {
                            queue[qTail++] = light_pack_entry(gx + LIGHT_DX[d], gz + LIGHT_DZ[d], gy + LIGHT_DY[d], maxNewLevel, LIGHT_SKIP_OPP[d], 1);
                        }
                    }
                }
                continue;
            }
            if (fromSecKind == 3 && fromFlatIdx == -1) {
                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, dirMask, fromEmptyShape, 1, fromWIdx);
            }
            if (fromFlatIdx >= 0 && fromFlatIdx < flatSlabCap) {
                const uint16_t *const fromFlat = flatSlab + ((size_t) fromFlatIdx << 12);
                int32_t fromSid = -1;
                int32_t fromEmptyResolved = fromEmptyShape;
                for (uint32_t rem = dirMask; rem != 0u; rem &= rem - 1u) {
                    const uint32_t d = ctz_u32(rem);
                    const int32_t nOff = fromOff + LIGHT_OFF_DELTA[d];
                    const int32_t curLevel = (int32_t) fromBuf[nOff];
                    if (maxNewLevel <= curLevel) continue;
                    const uint32_t toSid = (uint32_t) fromFlat[nOff];
                    if (toSid == 0u && fromEmptyShape) {
                        fromBuf[nOff] = (uint8_t) maxNewLevel;
                        if (maxNewLevel > 1) {
                            queue[qTail++] = light_pack_entry(gx + LIGHT_DX[d], gz + LIGHT_DZ[d], gy + LIGHT_DY[d], maxNewLevel, LIGHT_SKIP_OPP[d], 1);
                        }
                        continue;
                    }
                    if (toSid >= uTableLen) {
                        return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                    }
                    const int32_t newLevel = fromLevel - (int32_t) dampTable[toSid];
                    if (newLevel <= curLevel) continue;
                    const int32_t toEmpty = emptyShapeTable[toSid] != 0 ? 1 : 0;
                    if (!fromEmptyShape || !toEmpty) {
                        if (!fromEmptyResolved) {
                            fromEmptyResolved = 1;
                            const uint32_t fSid = (uint32_t) fromFlat[fromOff];
                            if (fSid >= uTableLen) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                            }
                            fromSid = (int32_t) fSid;
                            fromEmptyShape = emptyShapeTable[fSid] != 0 ? 1 : 0;
                        }
                        if (!fromEmptyShape || !toEmpty) {
                            const uint32_t dBit = 1u << d;
                            const uint32_t oBit = 1u << (d ^ 1u);
                            const uint32_t fMask = fromEmptyShape ? 0u : (uint32_t) faceMaskTable[fromSid];
                            const uint32_t tMask = toEmpty ? 0u : (uint32_t) faceMaskTable[toSid];
                            if (((fMask & (dBit << 6)) != 0u) || ((tMask & (oBit << 6)) != 0u)) {
                                continue;
                            }
                            if (((fMask & dBit) != 0u) && ((tMask & oBit) != 0u)) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                            }
                        }
                    }
                    fromBuf[nOff] = (uint8_t) newLevel;
                    if (newLevel > 1) {
                        queue[qTail++] = light_pack_entry(gx + LIGHT_DX[d], gz + LIGHT_DZ[d], gy + LIGHT_DY[d], newLevel, LIGHT_SKIP_OPP[d], toEmpty);
                    }
                }
                continue;
            }
        }

        /* General boundary / mixed path */
        int32_t fromEmptyResolved = fromEmptyShape;
        int32_t fromSid = -1;
        const int32_t gxBase = gx & ~15;
        const int32_t gyBase = gy & ~15;
        const int32_t gzBase = gz & ~15;

        for (uint32_t rem = dirMask; rem != 0u; rem &= rem - 1u) {
            const uint32_t d = ctz_u32(rem);
            const int32_t nx = gx + LIGHT_DX[d];
            const int32_t ny = gy + LIGHT_DY[d];
            const int32_t nz = gz + LIGHT_DZ[d];
            if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxLightHeight) {
                continue;
            }

            const int32_t sameSec = ((nx & ~15) == gxBase) && ((ny & ~15) == gyBase) && ((nz & ~15) == gzBase);
            int32_t toCidx, toLsy, toSlot;
            if (sameSec) {
                toCidx = fromCidx;
                toLsy = fromLsy;
                toSlot = fromSlot;
            } else {
                toCidx = (nz >> 4) * 3 + (nx >> 4);
                toLsy = ny >> 4;
                toSlot = toCidx * lightSecCount + toLsy;
                if (toLsy >= colTopSec[toCidx]) {
                    continue;
                }
            }

            const int32_t nlx = nx & 15;
            const int32_t nly = ny & 15;
            const int32_t nlz = nz & 15;
            const int32_t nOff = (nly << 8) | (nlz << 4) | nlx;
            int32_t toSlabIdx = slotToSlab[toSlot];
            if (toSlabIdx >= lightSlabCap) {
                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
            }
            uint8_t *toBuf = toSlabIdx >= 0 ? (lightSlab + ((size_t) toSlabIdx << 12)) : NULL;
            const int32_t curLevel = toBuf != NULL ? (int32_t) toBuf[nOff] : (secFill[toSlot] == 1 ? 15 : 0);
            if (maxNewLevel <= curLevel) {
                continue;
            }

            int32_t wIdx;
            uint8_t kind;
            if (sameSec) {
                wIdx = fromWIdx;
                kind = fromSecKind;
            } else {
                const int32_t toWorldSec = toLsy - 1;
                if (toWorldSec < 0 || toWorldSec >= worldSecCount) {
                    wIdx = -1;
                    kind = 0;
                } else {
                    wIdx = toCidx * worldSecCount + toWorldSec;
                    kind = secKind[wIdx];
                }
            }

            int32_t newLevel;
            int32_t toEmpty;
            if (wIdx < 0 || kind == 0) { /* SEC_EMPTY */
                if (!fromEmptyShape) {
                    if (!fromEmptyResolved) {
                        if (fromWIdx < 0 || fromSecKind == 0) {
                            fromEmptyResolved = 1;
                            fromEmptyShape = 1;
                        } else if (fromSecKind == 3) {
                            if (fromFlatIdx == -1) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 1, fromWIdx);
                            }
                            if (fromFlatIdx < 0 || fromFlatIdx >= flatSlabCap) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                            }
                            const uint32_t fSid = (uint32_t) flatSlab[((size_t) fromFlatIdx << 12) + (size_t) fromOff];
                            if (fSid >= uTableLen) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                            }
                            fromEmptyResolved = 1;
                            fromSid = (int32_t) fSid;
                            fromEmptyShape = emptyShapeTable[fSid] != 0 ? 1 : 0;
                        } else {
                            return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                        }
                    }
                    if (!fromEmptyShape) {
                        const uint32_t dBit = 1u << d;
                        const uint32_t fMask = (uint32_t) faceMaskTable[fromSid];
                        if ((fMask & (dBit << 6)) != 0u) {
                            continue;
                        }
                        /* toState is AIR (toMask == 0), so (toMask & oBit) == 0 -> never occluded if not full face */
                    }
                }
                newLevel = maxNewLevel;
                toEmpty = 1;
            } else if (kind == 1) { /* SEC_SINGLE_OPAQUE */
                continue;
            } else if (kind == 2) { /* SEC_SINGLE_OTHER -> Java */
                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
            } else { /* SEC_MIXED */
                const int32_t toFlatIdx = sameSec ? fromFlatIdx : wIdxToFlatSlab[wIdx];
                if (toFlatIdx == -1) {
                    return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 1, wIdx);
                }
                if (toFlatIdx < 0 || toFlatIdx >= flatSlabCap) {
                    return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                }
                const uint32_t toSid = (uint32_t) flatSlab[((size_t) toFlatIdx << 12) + (size_t) nOff];
                if (toSid >= uTableLen) {
                    return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                }
                newLevel = fromLevel - (int32_t) dampTable[toSid];
                if (newLevel <= curLevel) {
                    continue;
                }
                toEmpty = emptyShapeTable[toSid] != 0 ? 1 : 0;
                if (!fromEmptyShape || !toEmpty) {
                    if (!fromEmptyResolved) {
                        if (fromWIdx < 0 || fromSecKind == 0) {
                            fromEmptyResolved = 1;
                            fromEmptyShape = 1;
                        } else if (fromSecKind == 3) {
                            if (fromFlatIdx == -1) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 1, fromWIdx);
                            }
                            if (fromFlatIdx < 0 || fromFlatIdx >= flatSlabCap) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                            }
                            const uint32_t fSid = (uint32_t) flatSlab[((size_t) fromFlatIdx << 12) + (size_t) fromOff];
                            if (fSid >= uTableLen) {
                                return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                            }
                            fromEmptyResolved = 1;
                            fromSid = (int32_t) fSid;
                            fromEmptyShape = emptyShapeTable[fSid] != 0 ? 1 : 0;
                        } else {
                            return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                        }
                    }
                    if (!fromEmptyShape || !toEmpty) {
                        const uint32_t dBit = 1u << d;
                        const uint32_t oBit = 1u << (d ^ 1u);
                        const uint32_t fMask = fromEmptyShape ? 0u : (uint32_t) faceMaskTable[fromSid];
                        const uint32_t tMask = toEmpty ? 0u : (uint32_t) faceMaskTable[toSid];
                        if (((fMask & (dBit << 6)) != 0u) || ((tMask & (oBit << 6)) != 0u)) {
                            continue;
                        }
                        if (((fMask & dBit) != 0u) && ((tMask & oBit) != 0u)) {
                            return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 4, -1);
                        }
                    }
                }
            }

            if (toBuf == NULL) {
                if (dirtyCount >= lightSlabCap) {
                    return light_pause_entry(queue, state, qHead, qTail, dirtyCount, entry, rem, fromEmptyShape, 3, -1);
                }
                toSlabIdx = dirtyCount;
                dirtySlots[dirtyCount++] = toSlot;
                slotToSlab[toSlot] = toSlabIdx;
                toBuf = lightSlab + ((size_t) toSlabIdx << 12);
                memset(toBuf, secFill[toSlot] == 1 ? 15 : 0, 4096);
                secFill[toSlot] = 2; /* FILL_ARRAY */
            }
            toBuf[nOff] = (uint8_t) newLevel;
            if (newLevel > 1) {
                queue[qTail++] = light_pack_entry(nx, nz, ny, newLevel, LIGHT_SKIP_OPP[d], toEmpty);
            }
        }
    }

    state[0] = qHead;
    state[1] = qTail;
    state[2] = dirtyCount;
    state[3] = -1;
    return 0;
}

/*
 * Pack 4096 light bytes (0..15) starting at src[srcOff] into 2048 nibble bytes (low=even, high=odd).
 * Returns uniform nibble value 0..15 if all 4096 bytes share the same low nibble, else -1.
 */
PILLOW_API int32_t pillow_pack_light_nibbles(const uint8_t *src, int32_t srcOff, uint8_t *dst) {
    const uint8_t *const s = src + srcOff;
    const uint8_t first = (uint8_t) (s[0] & 15u);
    const uint8_t expectedPair = (uint8_t) (first | (first << 4));
    uint8_t diff = 0u;
    for (int32_t i = 0; i < 2048; ++i) {
        const int32_t j = i << 1;
        const uint8_t pair = (uint8_t) ((s[j] & 15u) | ((s[j + 1] & 15u) << 4));
        dst[i] = pair;
        diff |= (uint8_t) (pair ^ expectedPair);
    }
    return diff == 0u ? (int32_t) first : -1;
}
