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

/*
 * Wave 20: Compile-time verification of PillowPerlinOctave / PillowNoiseStackDesc ABI layout
 * shared with PillowNativeSimd.java (Arena.global off-heap MemorySegment).
 */
#include <stddef.h>
_Static_assert(offsetof(PillowPerlinOctave, freq) == 0, "freq offset");
_Static_assert(offsetof(PillowPerlinOctave, offsetX) == 8, "offsetX offset");
_Static_assert(offsetof(PillowPerlinOctave, offsetY) == 16, "offsetY offset");
_Static_assert(offsetof(PillowPerlinOctave, offsetZ) == 24, "offsetZ offset");
_Static_assert(offsetof(PillowPerlinOctave, fudgeYScale) == 32, "fudgeYScale offset");
_Static_assert(offsetof(PillowPerlinOctave, amp) == 40, "amp offset");
_Static_assert(offsetof(PillowPerlinOctave, y0Smooth) == 44, "y0Smooth offset");
_Static_assert(offsetof(PillowPerlinOctave, y0Floor) == 48, "y0Floor offset");
_Static_assert(offsetof(PillowPerlinOctave, perm512) == 56, "perm512 offset");
_Static_assert(offsetof(PillowPerlinOctave, permGx) == 2104, "permGx offset");
_Static_assert(offsetof(PillowPerlinOctave, permGy) == 4152, "permGy offset");
_Static_assert(offsetof(PillowPerlinOctave, permGz) == 6200, "permGz offset");
_Static_assert(offsetof(PillowPerlinOctave, p0) == 8248, "p0 offset");
_Static_assert(offsetof(PillowPerlinOctave, p1) == 9276, "p1 offset");
_Static_assert(offsetof(PillowPerlinOctave, g4) == 10304, "g4 offset");
_Static_assert(sizeof(PillowPerlinOctave) == 18496, "PillowPerlinOctave size");
_Static_assert(offsetof(PillowNoiseStackDesc, octaves) == 8, "octaves offset");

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
        }
        return sum;
    }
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
        const float *gx = oct->permGx;
        const float *gy = oct->permGy;
        const float *gz = oct->permGz;
        int32_t xm = ii & 255;
        int32_t ym = ij & 255;
        int32_t zm = ik & 255;
        int32_t l = p[xm];
        int32_t i1 = p[xm + 1];
        int32_t idx0 = (p[l + ym] & 255) + zm;
        int32_t idx2 = (p[l + ym + 1] & 255) + zm;
        int32_t idx1 = (p[i1 + ym] & 255) + zm;
        int32_t idx3 = (p[i1 + ym + 1] & 255) + zm;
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
    int32_t diff = lvl1 - lvl2;
    if (diff < 0) diff = -diff;
    if (diff == 0) {
        return 0.0;
    }
    double d0 = 0.5 * (double) (lvl1 + lvl2);
    double d1 = (double) wy + 0.5 - d0;
    double d2 = (double) diff / 2.0;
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
 * Wave 20: Fused native C11 mixed-section fill + NoiseBasedAquifer kernel.
 *
 * fluidFlags bitmask:
 *   bit 0..1: defaultHmMask (bit0=oceanFloor, bit1=worldSurface)
 *   bit 2..3: waterHmMask
 *   bit 4..5: lavaHmMask
 *   bit 6:    waterTickFluid
 *   bit 7:    lavaTickFluid
 *
 * cursorState[PILLOW_AQ_CURSOR_LEN = 10]:
 *   [0]=z (0..15), [1]=x (0..15), [2]=ry (relYStart..relYEnd),
 *   [3]=nonEmpty (0..4096), [4]=fluid (0..4096), [5]=tickBlock (0..4096), [6]=tickFluid (0..4096),
 *   [7]=usedOrder packed 4-bit nibbles: bits 0..3 = count (0..3), bits 4..7/8..11/12..15 = ordered kinds
 *       (PILLOW_AQ_USED_DEFAULT=1, PILLOW_AQ_USED_WATER=2, PILLOW_AQ_USED_LAVA=3),
 *   [8]=postProcessCount (0..postProcessCap), [9]=missingCellIdx
 *
 * Return codes:
 *   0  = finished entire section cleanly
 *   1  = paused at cursorState[0..2]; caller must resolve aquifer cell cursorState[9] and resume
 *  -1  = fallback to Java at cursorState[0..2] (custom fluid kind, postProcessCap overflow, or invalid input)
 */
/*
 * Wave 20D: Inline native computeFluid for NoiseBasedAquifer (0.0 ULP IEEE-754 parity).
 * Returns 1 if resolved natively (aquiferFluidLevel/Kind populated), 0 if any sampling offset
 * falls outside surfaceLevelGrid or pure-Perlin native stacks are absent (caller falls back via PILLOW_PAUSE).
 */
static inline int32_t aquifer_try_compute_fluid_native(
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
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind) {
    if (!surfaceLevelGrid || surfSizeX <= 0 || surfSizeZ <= 0
            || !floodedStack || !spreadStack || !lavaStack) {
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
            return 0;
        }
        int32_t i2 = surfaceLevelGrid[rx + rz * surfSizeX];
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

    int32_t fluidLevel;
    if (d1 > 0.0) {
        fluidLevel = gLevel;
    } else if (d0 > 0.0) {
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
    } else {
        fluidLevel = wayBelowMinY;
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

PILLOW_API int32_t pillow_fill_mixed_section_aquifer(
        uint16_t *flatIds,
        const float *raw,
        int32_t sizeY,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int32_t relYStart, int32_t relYEnd,
        int32_t airAboveY, int32_t skipSamplingAboveY,
        int32_t defaultId, int32_t waterId, int32_t lavaId,
        int32_t fluidFlags,
        int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind,
        int32_t wayBelowMinY,
        int64_t rngSeedLo, int64_t rngSeedHi,
        int32_t minGridX, int32_t minGridY, int32_t minGridZ,
        int32_t gridSizeX, int32_t gridSizeY, int32_t gridSizeZ,
        int32_t *aquiferLocX, int32_t *aquiferLocY, int32_t *aquiferLocZ,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind,
        const int32_t *surfaceLevelGrid,
        int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const void *barrierStackPtr, double barrierXzScale, double barrierYScale,
        const void *floodedStackPtr, double floodedXzScale, double floodedYScale,
        const void *spreadStackPtr, double spreadXzScale, double spreadYScale,
        const void *lavaStackPtr, double lavaXzScale, double lavaYScale,
        uint8_t *hmDone, int32_t *hmOceanOut, int32_t *hmWorldOut,
        int32_t *postProcessXyz, int32_t postProcessCap,
        int32_t *cursorState) {
    if (!flatIds || !raw || !aquiferLocX || !aquiferLocY || !aquiferLocZ
            || !aquiferFluidLevel || !aquiferFluidKind || !barrierStackPtr
            || !hmDone || !hmOceanOut || !hmWorldOut || !postProcessXyz || !cursorState) {
        return -1;
    }
    const PillowNoiseStackDesc *barrierStack = (const PillowNoiseStackDesc *) barrierStackPtr;
    const PillowNoiseStackDesc *floodedStack = (const PillowNoiseStackDesc *) floodedStackPtr;
    const PillowNoiseStackDesc *spreadStack = (const PillowNoiseStackDesc *) spreadStackPtr;
    const PillowNoiseStackDesc *lavaStack = (const PillowNoiseStackDesc *) lavaStackPtr;

    /* Defense-in-depth C11 bounds & invariant checks (mirroring Java FFM wrapper) */
    if (sizeY <= 0 || sizeY > (INT32_MAX / 256)
            || relYStart < 0 || relYEnd < relYStart || relYEnd >= sizeY
            || (relYEnd - relYStart) >= 16
            || ashr_i32(minBlockY + relYStart, 4) != ashr_i32(minBlockY + relYEnd, 4)
            || postProcessCap < 0 || postProcessCap > (INT32_MAX / 3)
            || globalFluidKind < 0 || globalFluidKind > 2
            || gridSizeX <= 0 || gridSizeY <= 0 || gridSizeZ <= 0) {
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
    if (!surfaceLevelGrid || surfSizeX <= 0 || surfSizeZ <= 0) {
        surfaceLevelGrid = NULL;
        surfSizeX = 0;
        surfSizeZ = 0;
    }
    const int32_t defHm = fluidFlags & 3;
    const int32_t watHm = (fluidFlags >> 2) & 3;
    const int32_t lavHm = (fluidFlags >> 4) & 3;
    const int32_t watTickF = (fluidFlags >> 6) & 1;
    const int32_t lavTickF = (fluidFlags >> 7) & 1;
    const double FLOWING_UPDATE_SIM = aquifer_similarity(100, 144);

    int32_t startZ = cursorState[0];
    int32_t startX = cursorState[1];
    int32_t startRy = cursorState[2];
    int32_t nonEmpty = cursorState[3];
    int32_t fluid = cursorState[4];
    int32_t tickBlock = cursorState[5];
    int32_t tickFluid = cursorState[6];
    int32_t usedOrder = cursorState[7];
    int32_t ppCount = cursorState[8];
    if ((uint32_t) startZ >= 16u || (uint32_t) startX >= 16u
            || startRy < relYStart || startRy > relYEnd
            || nonEmpty < 0 || nonEmpty > 4096 || fluid < 0 || fluid > 4096
            || tickBlock < 0 || tickBlock > 4096 || tickFluid < 0 || tickFluid > 4096
            || ppCount < 0 || ppCount > postProcessCap
            || ((uint32_t) usedOrder & ~0xFFFFu) != 0u) {
        return -1;
    }
    int32_t usedMask = 0;
    {
        int32_t ucnt = usedOrder & 15;
        if (ucnt > 3) {
            return -1;
        }
        for (int32_t ui = 0; ui < 3; ++ui) {
            int32_t uk = (usedOrder >> (4 + ui * 4)) & 15;
            if (ui < ucnt) {
                if (uk < PILLOW_AQ_USED_DEFAULT || uk > PILLOW_AQ_USED_LAVA || (usedMask & (1 << uk)) != 0) {
                    return -1;
                }
                usedMask |= (1 << uk);
            } else if (uk != 0) {
                return -1;
            }
        }
    }

#define PILLOW_RECORD_USED(kindCode) do { \
    if ((usedMask & (1 << (kindCode))) == 0) { \
        usedMask |= (1 << (kindCode)); \
        int32_t _uc = usedOrder & 15; \
        if (_uc < 3) { \
            usedOrder = (usedOrder & ~15) | (_uc + 1) | ((kindCode) << (4 + _uc * 4)); \
        } \
    } \
} while (0)

#define PILLOW_PAUSE(retCode, missIdx) do { \
    hmDone[col] = mask; \
    cursorState[0] = z; cursorState[1] = x; cursorState[2] = ry; \
    cursorState[3] = nonEmpty; cursorState[4] = fluid; cursorState[5] = tickBlock; \
    cursorState[6] = tickFluid; cursorState[7] = usedOrder; cursorState[8] = ppCount; \
    cursorState[9] = (missIdx); \
    return (retCode); \
} while (0)

#define PILLOW_ENSURE_CELL(cellIdxVar, kindVar) do { \
    if ((kindVar) < 0) { \
        if (aquifer_try_compute_fluid_native((cellIdxVar), \
                aquiferLocX[(cellIdxVar)], aquiferLocY[(cellIdxVar)], aquiferLocZ[(cellIdxVar)], \
                lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind, wayBelowMinY, \
                surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ, \
                floodedStack, floodedXzScale, floodedYScale, \
                spreadStack, spreadXzScale, spreadYScale, \
                lavaStack, lavaXzScale, lavaYScale, \
                aquiferFluidLevel, aquiferFluidKind)) { \
            (kindVar) = aquiferFluidKind[(cellIdxVar)]; \
        } else { \
            PILLOW_PAUSE(1, (cellIdxVar)); \
        } \
    } \
    if ((kindVar) == 3) { \
        PILLOW_PAUSE(-1, -1); \
    } \
} while (0)

    /* 2-slot ping-pong cube cache (each 16-block section straddles at most 2 Y-bands of height 12) */
    typedef struct {
        int32_t gridX, gridY, gridZ;
        int32_t bandMinY, bandMaxY;
        int8_t uniformKind; /* -1 = not uniform */
        int32_t uniformLevel;
        int8_t nonUniformConfirmed;
        int32_t idx[12];
        int32_t locX[12];
        int32_t locY[12];
        int32_t locZ[12];
    } NativeCube;

    NativeCube cubeA, cubeB;
    cubeA.gridX = INT32_MIN; cubeA.bandMinY = INT32_MAX; cubeA.bandMaxY = INT32_MIN; cubeA.uniformKind = -1; cubeA.nonUniformConfirmed = 0;
    cubeB.gridX = INT32_MIN; cubeB.bandMinY = INT32_MAX; cubeB.bandMaxY = INT32_MIN; cubeB.uniformKind = -1; cubeB.nonUniformConfirmed = 0;
    NativeCube *activeCube = &cubeA;
    int32_t cachedColX = INT32_MIN;
    int32_t cachedColZ = INT32_MIN;
    int32_t cHoriz[12];

    for (int32_t z = startZ; z < 16; ++z) {
        const int32_t wz = minBlockZ + z;
        const int32_t rowBase = z << 4;
        for (int32_t x = (z == startZ ? startX : 0); x < 16; ++x) {
            const int32_t wx = minBlockX + x;
            const int32_t col = rowBase | x;
            const int32_t colBase = col * sizeY;
            uint8_t mask = hmDone[col];
            const int32_t ryBegin = (z == startZ && x == startX) ? startRy : relYEnd;

            for (int32_t ry = ryBegin; ry >= relYStart; --ry) {
                const int32_t wy = minBlockY + ry;
                const float f = raw[colBase + ry];
                int32_t outKind = 0; /* 0=air, 1=water, 2=lava, 4=default */
                int32_t schedFluid = 0;

                if (f > 0.0f) {
                    outKind = 4;
                } else if (wy <= airAboveY) {
                    /* LayeredFluidPicker: y < lavaBoundary ? lava : globalFluid */
                    if (wy > skipSamplingAboveY) {
                        if (wy < lavaBoundary) {
                            outKind = (wy < lavaFluidLevel) ? 2 : 0;
                        } else {
                            outKind = (wy < globalFluidLevel) ? globalFluidKind : 0;
                        }
                    } else if (wy < lavaBoundary && wy < lavaFluidLevel) {
                        outKind = 2;
                    } else if (wy >= lavaBoundary && globalFluidKind == 2 && wy < globalFluidLevel) {
                        outKind = 2;
                    } else {
                        /* Full NoiseBasedAquifer */
                        NativeCube *cube = activeCube;
                        if (wx != cachedColX || wz != cachedColZ || wy < cube->bandMinY || wy > cube->bandMaxY) {
                            const int32_t gx = ashr_i32(wx - 5, 4);
                            const int32_t gz = ashr_i32(wz - 5, 4);
                            NativeCube *other = (cube == &cubeA) ? &cubeB : &cubeA;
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
                                    if (cube->nonUniformConfirmed) {
                                        for (int32_t c = 0; c < 12; ++c) {
                                            uint32_t udx = (uint32_t) cube->locX[c] - (uint32_t) wx;
                                            uint32_t udz = (uint32_t) cube->locZ[c] - (uint32_t) wz;
                                            cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                        }
                                    } else {
                                        int32_t idx0 = cube->idx[0];
                                        int8_t fk = aquiferFluidKind[idx0];
                                        int32_t fl = aquiferFluidLevel[idx0];
                                        int32_t canSkip = (fk >= 0 && fk != 3) && (fk != 1 || (cube->bandMinY > lavaBoundary && globalFluidKind != 2));
                                        int32_t allU = canSkip;
                                        for (int32_t c = 0; c < 12; ++c) {
                                            if (allU && c > 0) {
                                                int32_t ci = cube->idx[c];
                                                int8_t ck = aquiferFluidKind[ci];
                                                if (ck < 0) {
                                                    allU = 0;
                                                } else if (ck != fk || aquiferFluidLevel[ci] != fl) {
                                                    allU = 0;
                                                    cube->nonUniformConfirmed = 1;
                                                }
                                            }
                                            uint32_t udx = (uint32_t) cube->locX[c] - (uint32_t) wx;
                                            uint32_t udz = (uint32_t) cube->locZ[c] - (uint32_t) wz;
                                            cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                        }
                                        if (allU) {
                                            cube->uniformKind = fk;
                                            cube->uniformLevel = fl;
                                        }
                                    }
                                }
                            } else {
                                cube->gridX = gx;
                                cube->gridY = gy;
                                cube->gridZ = gz;
                                cube->bandMinY = gy * 12 - 1;
                                cube->bandMaxY = gy * 12 + 10;
                                cube->nonUniformConfirmed = 0;
                                cube->uniformKind = -1;
                                int8_t fk = -1;
                                int32_t fl = 0;
                                int32_t allU = 1;
                                int32_t c = 0;
                                for (int32_t k3 = 0; k3 <= 1; ++k3) {
                                    int32_t j4 = gx + k3;
                                    for (int32_t l3 = -1; l3 <= 1; ++l3) {
                                        int32_t k4 = gy + l3;
                                        for (int32_t i4 = 0; i4 <= 1; ++i4) {
                                            int32_t l4 = gz + i4;
                                            int32_t relGX = j4 - minGridX;
                                            int32_t relGY = k4 - minGridY;
                                            int32_t relGZ = l4 - minGridZ;
                                            if ((uint32_t) relGX >= (uint32_t) gridSizeX
                                                    || (uint32_t) relGY >= (uint32_t) gridSizeY
                                                    || (uint32_t) relGZ >= (uint32_t) gridSizeZ) {
                                                PILLOW_PAUSE(-1, -1);
                                            }
                                            int32_t i5 = (relGY * gridSizeZ + relGZ) * gridSizeX + relGX;
                                            int32_t lx = aquiferLocX[i5];
                                            int32_t ly, lz;
                                            int32_t cellBaseX = mul16_wrap_i32(j4);
                                            int32_t cellBaseY = (int32_t) ((uint32_t) k4 * 12u);
                                            int32_t cellBaseZ = mul16_wrap_i32(l4);
                                            if (lx != INT32_MIN) {
                                                ly = aquiferLocY[i5];
                                                lz = aquiferLocZ[i5];
                                                if ((uint32_t) ((uint32_t) lx - (uint32_t) cellBaseX) >= 10u
                                                        || (uint32_t) ((uint32_t) ly - (uint32_t) cellBaseY) >= 9u
                                                        || (uint32_t) ((uint32_t) lz - (uint32_t) cellBaseZ) >= 10u) {
                                                    PILLOW_PAUSE(-1, -1);
                                                }
                                            } else {
                                                uint64_t sLo = (uint64_t) (java_mth_get_seed(j4, k4, l4) ^ rngSeedLo);
                                                uint64_t sHi = (uint64_t) rngSeedHi;
                                                if ((sLo | sHi) == 0ULL) {
                                                    sLo = (uint64_t) INT64_C(-7046029254386353131);
                                                    sHi = (uint64_t) INT64_C(7640891576956012809);
                                                }
                                                int32_t oxR = xoro_next_int_bound(&sLo, &sHi, 10u);
                                                int32_t oyR = xoro_next_int_bound(&sLo, &sHi, 9u);
                                                int32_t ozR = xoro_next_int_bound(&sLo, &sHi, 10u);
                                                if (oxR < 0 || oyR < 0 || ozR < 0) {
                                                    PILLOW_PAUSE(-1, -1);
                                                }
                                                lx = (int32_t) ((uint32_t) cellBaseX + (uint32_t) oxR);
                                                ly = (int32_t) ((uint32_t) cellBaseY + (uint32_t) oyR);
                                                lz = (int32_t) ((uint32_t) cellBaseZ + (uint32_t) ozR);
                                                aquiferLocX[i5] = lx;
                                                aquiferLocY[i5] = ly;
                                                aquiferLocZ[i5] = lz;
                                            }
                                            if (allU) {
                                                int8_t ck = aquiferFluidKind[i5];
                                                int32_t cl = aquiferFluidLevel[i5];
                                                if (ck < 0 && surfaceLevelGrid != NULL) {
                                                    int32_t rx = ashr_i32(lx, 2) - surfMinQX;
                                                    int32_t rz = ashr_i32(lz, 2) - surfMinQZ;
                                                    if ((uint32_t) rx < (uint32_t) surfSizeX && (uint32_t) rz < (uint32_t) surfSizeZ) {
                                                        int32_t adjSurf = surfaceLevelGrid[rx + rz * surfSizeX] + 8;
                                                        if (ly - 12 > adjSurf) {
                                                            if (ly < lavaBoundary) {
                                                                ck = 2; cl = lavaFluidLevel;
                                                            } else {
                                                                ck = (int8_t) globalFluidKind; cl = globalFluidLevel;
                                                            }
                                                            aquiferFluidKind[i5] = ck;
                                                            aquiferFluidLevel[i5] = cl;
                                                        } else if (ly + 12 > adjSurf) {
                                                            int8_t sk = adjSurf < lavaBoundary ? 2 : (int8_t) globalFluidKind;
                                                            int32_t sl = adjSurf < lavaBoundary ? lavaFluidLevel : globalFluidLevel;
                                                            if (adjSurf < sl && sk != 0) {
                                                                ck = sk; cl = sl;
                                                                aquiferFluidKind[i5] = ck;
                                                                aquiferFluidLevel[i5] = cl;
                                                            }
                                                        }
                                                    }
                                                }
                                                if (ck < 0 || ck == 3) {
                                                    allU = 0;
                                                } else if (fk < 0) {
                                                    fk = ck; fl = cl;
                                                } else if (ck != fk || cl != fl) {
                                                    allU = 0;
                                                }
                                            }
                                            uint32_t udx = (uint32_t) lx - (uint32_t) wx;
                                            uint32_t udz = (uint32_t) lz - (uint32_t) wz;
                                            cube->idx[c] = i5;
                                            cube->locX[c] = lx;
                                            cube->locY[c] = ly;
                                            cube->locZ[c] = lz;
                                            cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                            ++c;
                                        }
                                    }
                                }
                                if (allU && fk >= 0 && (fk != 1 || (cube->bandMinY > lavaBoundary && globalFluidKind != 2))) {
                                    cube->uniformKind = fk;
                                    cube->uniformLevel = fl;
                                }
                            }
                        }

                        if (cube->uniformKind >= 0) {
                            outKind = (wy < cube->uniformLevel) ? cube->uniformKind : 0;
                        } else {
                            /* 2-way register-fused 12-cell nearest-2 reduction */
                            int32_t a = INT32_MAX, b = INT32_MAX;
                            int32_t vx = INT32_MAX, vy = INT32_MAX;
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
                                int32_t mx = vx > od ? vx : od;
                                vy = vy < mx ? vy : mx;
                                vx = vx < od ? vx : od;
                            }
                            int32_t first = a < vx ? a : vx;
                            int32_t maxAX = a > vx ? a : vx;
                            int32_t minBY = b < vy ? b : vy;
                            int32_t second = maxAX < minBY ? maxAX : minBY;
                            int32_t k1 = (int32_t) ((uint32_t) first >> 4);
                            int32_t l1 = (int32_t) ((uint32_t) second >> 4);
                            int32_t bestC0 = 15 - (first & 15);
                            int32_t bestC1 = 15 - (second & 15);
                            int32_t k2 = cube->idx[bestC0];
                            int32_t l2 = cube->idx[bestC1];

                            int8_t kind1 = aquiferFluidKind[k2];
                            PILLOW_ENSURE_CELL(k2, kind1);
                            int32_t lvl1 = aquiferFluidLevel[k2];
                            int32_t blockKind = (wy < lvl1) ? kind1 : 0;
                            int32_t diff01 = l1 - k1;

                            if (diff01 >= 25) {
                                if (diff01 <= 44) {
                                    int8_t kind2 = aquiferFluidKind[l2];
                                    PILLOW_ENSURE_CELL(l2, kind2);
                                    schedFluid = (lvl1 != aquiferFluidLevel[l2] || kind1 != kind2);
                                }
                                outKind = blockKind;
                            } else {
                                /* Barrier slow path */
                                double d1 = 1.0 - (double) diff01 / 25.0;
                                int32_t ym1 = wy - 1;
                                int32_t belowIsLava = (ym1 < lavaBoundary && ym1 < lavaFluidLevel)
                                        || (ym1 >= lavaBoundary && globalFluidKind == 2 && ym1 < globalFluidLevel);
                                if (blockKind == 1 && belowIsLava) {
                                    schedFluid = 1;
                                    outKind = blockKind;
                                } else {
                                    int8_t kind2 = aquiferFluidKind[l2];
                                    PILLOW_ENSURE_CELL(l2, kind2);
                                    int32_t lvl2 = aquiferFluidLevel[l2];
                                    double bnCache = (double) NAN;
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
                                        /* 3rd and 4th nearest cells */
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
                                        int32_t third = a3 < x3 ? a3 : x3;
                                        int32_t max3 = a3 > x3 ? a3 : x3;
                                        int32_t min3 = b3 < y3 ? b3 : y3;
                                        int32_t fourth = max3 < min3 ? max3 : min3;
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
                                            PILLOW_ENSURE_CELL(i3, kind3);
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
                                                        PILLOW_ENSURE_CELL(j3, kind4);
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
                }

                if (outKind == 4) {
                    flatIds[((wy & 15) << 8) | col] = (uint16_t) defaultId;
                    ++nonEmpty;
                    PILLOW_RECORD_USED(PILLOW_AQ_USED_DEFAULT);
                    if (mask != 3) {
                        if ((mask & 1) == 0 && (defHm & 1) != 0) {
                            hmOceanOut[col] = wy;
                            mask |= 1;
                        }
                        if ((mask & 2) == 0 && (defHm & 2) != 0) {
                            hmWorldOut[col] = wy;
                            mask |= 2;
                        }
                    }
                } else if (outKind == 1) {
                    if (schedFluid && ppCount >= postProcessCap) {
                        PILLOW_PAUSE(-1, -1);
                    }
                    flatIds[((wy & 15) << 8) | col] = (uint16_t) waterId;
                    ++nonEmpty;
                    ++fluid;
                    tickFluid += watTickF;
                    PILLOW_RECORD_USED(PILLOW_AQ_USED_WATER);
                    if (mask != 3) {
                        if ((mask & 1) == 0 && (watHm & 1) != 0) {
                            hmOceanOut[col] = wy;
                            mask |= 1;
                        }
                        if ((mask & 2) == 0 && (watHm & 2) != 0) {
                            hmWorldOut[col] = wy;
                            mask |= 2;
                        }
                    }
                    if (schedFluid) {
                        int32_t o = ppCount * 3;
                        postProcessXyz[o] = wx;
                        postProcessXyz[o + 1] = wy;
                        postProcessXyz[o + 2] = wz;
                        ++ppCount;
                    }
                } else if (outKind == 2) {
                    if (schedFluid && ppCount >= postProcessCap) {
                        PILLOW_PAUSE(-1, -1);
                    }
                    flatIds[((wy & 15) << 8) | col] = (uint16_t) lavaId;
                    ++nonEmpty;
                    ++fluid;
                    tickFluid += lavTickF;
                    PILLOW_RECORD_USED(PILLOW_AQ_USED_LAVA);
                    if (mask != 3) {
                        if ((mask & 1) == 0 && (lavHm & 1) != 0) {
                            hmOceanOut[col] = wy;
                            mask |= 1;
                        }
                        if ((mask & 2) == 0 && (lavHm & 2) != 0) {
                            hmWorldOut[col] = wy;
                            mask |= 2;
                        }
                    }
                    if (schedFluid) {
                        int32_t o = ppCount * 3;
                        postProcessXyz[o] = wx;
                        postProcessXyz[o + 1] = wy;
                        postProcessXyz[o + 2] = wz;
                        ++ppCount;
                    }
                }
            }
            hmDone[col] = mask;
        }
    }

#undef PILLOW_ENSURE_CELL
#undef PILLOW_PAUSE
#undef PILLOW_RECORD_USED

    cursorState[0] = 16; cursorState[1] = 0; cursorState[2] = relYStart - 1;
    cursorState[3] = nonEmpty; cursorState[4] = fluid; cursorState[5] = tickBlock;
    cursorState[6] = tickFluid; cursorState[7] = usedOrder; cursorState[8] = ppCount;
    cursorState[9] = -1;
    return 0;
}

/*
 * Wave 20C: Native C11 OreFeature ellipsoid rasterizer + block stamper.
 * Strict IEEE-754 parity with OreFeature.placeVeinSpheres (#pragma STDC FP_CONTRACT OFF).
 *
 * secAirState[slot]: 0 = flat array in secs[slot], 1 = null/all-air, 2 = all-non-air single-value
 * outStatus[0] = placedCount
 * outStatus[1] = 0 (done), >0 (bitmask of single-value section slots needing flat promotion before stamp),
 *                -1 (fallback to Java needed)
 * Return value: 0 = completed, 1 = promote requested (no writes performed), -1 = fallback to Java
 */
static inline int32_t ore_is_neighbor_air(
        int32_t nx, int32_t ny, int32_t nz,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t * const secs[8],
        const int8_t *secAirState,
        const uint8_t *airTable) {
    int32_t ix = ashr_i32(nx, 4) - baseSecX;
    int32_t iy = ashr_i32(ny, 4) - baseSecY;
    int32_t iz = ashr_i32(nz, 4) - baseSecZ;
    if ((uint32_t) ix >= (uint32_t) secSpanX
            || (uint32_t) iy >= (uint32_t) secSpanY
            || (uint32_t) iz >= (uint32_t) secSpanZ) {
        return -1; /* outside loaded box */
    }
    int32_t slot = (ix * secSpanY + iy) * secSpanZ + iz;
    int8_t st = secAirState[slot];
    if (st == 1) return 1;
    if (st == 2) return 0;
    uint16_t *flat = secs[slot];
    if (!flat) return 1;
    uint16_t sid = flat[((ny & 15) << 8) | ((nz & 15) << 4) | (nx & 15)];
    return airTable[sid] != 0 ? 1 : 0;
}

PILLOW_API int32_t pillow_ore_stamp_spheres(
        const double *spheres,
        int32_t oreSize,
        int32_t xStart, int32_t yStart, int32_t zStart,
        int32_t sizeXZ, int32_t sizeY,
        int32_t clampMinX, int32_t clampMaxX,
        int32_t clampMinY, int32_t clampMaxY,
        int32_t clampMinZ, int32_t clampMaxZ,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t *sec0, uint16_t *sec1, uint16_t *sec2, uint16_t *sec3,
        uint16_t *sec4, uint16_t *sec5, uint16_t *sec6, uint16_t *sec7,
        const int32_t *singleSids,
        const int8_t *secAirState,
        const uint16_t *targetSids,
        const uint16_t *replSids,
        const uint8_t *matchIndices,
        int32_t matchCount,
        float discardChance,
        int64_t *rngState,
        const uint8_t *airTable,
        uint8_t *outUsedOrder,
        int32_t *outUsedCount,
        int32_t *outStatus) {
    if (!outStatus) {
        return -1;
    }
    outStatus[0] = 0;
    outStatus[1] = 0;
    const int32_t checkAirExposure = (discardChance > 0.0f) ? 1 : 0;
    const int32_t probabilisticAir = (discardChance > 0.0f && discardChance < 1.0f) ? 1 : 0;
    if (!spheres || !singleSids || !secAirState || !targetSids || !replSids || !matchIndices
            || !outUsedOrder || !outUsedCount || oreSize <= 0 || oreSize > 128
            || matchCount <= 0 || matchCount > 32
            || secSpanX <= 0 || secSpanY <= 0 || secSpanZ <= 0) {
        outStatus[1] = -1;
        return -1;
    }
    for (int32_t m = 0; m < matchCount; ++m) {
        if (matchIndices[m] >= 32u) {
            outStatus[1] = -1;
            return -1;
        }
    }
    if (secSpanX > 8 || secSpanY > 8 || secSpanZ > 8) {
        outStatus[1] = -1;
        return -1;
    }
    const int32_t numSecs = secSpanX * secSpanY * secSpanZ;
    if (numSecs > 8) {
        outStatus[1] = -1;
        return -1;
    }
    if ((checkAirExposure && !airTable) || (probabilisticAir && !rngState)) {
        outStatus[1] = -1;
        return -1;
    }
    const int32_t rowsPerX = sizeY + 1;
    const int32_t rowWords = ((int32_t) ((uint32_t) sizeXZ >> 6)) + 1;
    const int64_t totalWords64 = (int64_t) (sizeXZ + 1) * (int64_t) rowsPerX * (int64_t) rowWords;
    if (totalWords64 <= 0 || totalWords64 > 2048) {
        outStatus[1] = -1;
        return -1;
    }
    const int32_t totalWords = (int32_t) totalWords64;

    /* Defense-in-depth: validate sphere bounds, section box, and aggregate critical downcall work */
    int64_t workEstimate = 0;
    for (int32_t sphere = 0; sphere < oreSize; ++sphere) {
        int32_t b = sphere << 2;
        double radius = spheres[b + 3];
        if (radius < 0.0) continue;
        int32_t minX = wg_floor_int(spheres[b] - radius);
        if (minX < xStart) minX = xStart;
        int32_t minY = wg_floor_int(spheres[b + 1] - radius);
        if (minY < yStart) minY = yStart;
        if (minY < clampMinY) minY = clampMinY;
        int32_t minZ = wg_floor_int(spheres[b + 2] - radius);
        if (minZ < zStart) minZ = zStart;
        int32_t maxX = wg_floor_int(spheres[b] + radius);
        if (maxX < minX) maxX = minX;
        int32_t maxY = wg_floor_int(spheres[b + 1] + radius);
        if (maxY < minY) maxY = minY;
        if (maxY > clampMaxY) maxY = clampMaxY;
        int32_t maxZ = wg_floor_int(spheres[b + 2] + radius);
        if (maxZ < minZ) maxZ = minZ;
        if (minX < clampMinX) minX = clampMinX;
        if (maxX > clampMaxX) maxX = clampMaxX;
        if (minZ < clampMinZ) minZ = clampMinZ;
        if (maxZ > clampMaxZ) maxZ = clampMaxZ;
        if (minX > maxX || minY > maxY || minZ > maxZ) continue;
        if (maxX - xStart > sizeXZ || maxY - yStart > sizeY || maxZ - zStart > sizeXZ
                || (maxZ - minZ + 1) > 128 || (maxY - minY + 1) > 128) {
            outStatus[1] = -1;
            return -1;
        }
        workEstimate += (int64_t) (maxX - minX + 1) * (int64_t) (maxY - minY + 1) * (int64_t) (maxZ - minZ + 1);
        if (workEstimate > PILLOW_MAX_CRITICAL_ORE_WORK) {
            outStatus[1] = -1;
            return -1;
        }
        int32_t pad = checkAirExposure ? 1 : 0;
        if (ashr_i32(minX - pad, 4) < baseSecX || ashr_i32(maxX + pad, 4) >= baseSecX + secSpanX
                || ashr_i32(minY - pad, 4) < baseSecY || ashr_i32(maxY + pad, 4) >= baseSecY + secSpanY
                || ashr_i32(minZ - pad, 4) < baseSecZ || ashr_i32(maxZ + pad, 4) >= baseSecZ + secSpanZ) {
            outStatus[1] = -1;
            return -1;
        }
    }

    uint16_t * const secs[8] = { sec0, sec1, sec2, sec3, sec4, sec5, sec6, sec7 };
    uint32_t usedMask[8] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    int32_t anySingle = 0;
    for (int32_t s = 0; s < numSecs; ++s) {
        outUsedCount[s] = 0;
        if (secs[s] == NULL && singleSids[s] >= 0) {
            anySingle = 1;
        }
    }

    double zSquared[128];
    double ySquared[128];

    /* Read-only pre-pass when any touched section is a matching SingleValuePalette:
     * detect exact slots that will receive an ore block before mutating anything.
     * Note (probabilistic discard): conservatively promotes geometrically intersecting
     * matching single-value sections without consuming RNG draws; if all placements are
     * later discarded by RNG, packFromFlatIds collapses a 1-entry FlatPalette back to
     * SingleValuePalette with identical block contents and RNG state. */
    if (anySingle) {
        int32_t promoteMask = 0;
        for (int32_t sphere = 0; sphere < oreSize; ++sphere) {
            int32_t b = sphere << 2;
            double radius = spheres[b + 3];
            if (radius < 0.0) continue;
            double centerX = spheres[b];
            double centerY = spheres[b + 1];
            double centerZ = spheres[b + 2];
            int32_t minX = wg_floor_int(centerX - radius);
            if (minX < xStart) minX = xStart;
            int32_t minY = wg_floor_int(centerY - radius);
            if (minY < yStart) minY = yStart;
            if (minY < clampMinY) minY = clampMinY;
            int32_t minZ = wg_floor_int(centerZ - radius);
            if (minZ < zStart) minZ = zStart;
            int32_t maxX = wg_floor_int(centerX + radius);
            if (maxX < minX) maxX = minX;
            int32_t maxY = wg_floor_int(centerY + radius);
            if (maxY < minY) maxY = minY;
            if (maxY > clampMaxY) maxY = clampMaxY;
            int32_t maxZ = wg_floor_int(centerZ + radius);
            if (maxZ < minZ) maxZ = minZ;

            if (minX < clampMinX) minX = clampMinX;
            if (maxX > clampMaxX) maxX = clampMaxX;
            if (minZ < clampMinZ) minZ = clampMinZ;
            if (maxZ > clampMaxZ) maxZ = clampMaxZ;
            if (minX > maxX || minY > maxY || minZ > maxZ) continue;

            int32_t width = maxZ - minZ + 1;
            int32_t height = maxY - minY + 1;
            if (width > 128 || height > 128) {
                outStatus[1] = -1;
                return -1;
            }
            for (int32_t i = 0; i < width; ++i) {
                double v = ((double) (minZ + i) + 0.5 - centerZ) / radius;
                zSquared[i] = v * v;
            }
            for (int32_t i = 0; i < height; ++i) {
                double v = ((double) (minY + i) + 0.5 - centerY) / radius;
                ySquared[i] = v * v;
            }
            int32_t zOrigin = minZ;
            if (zSquared[0] >= 1.0) ++minZ;
            if (zSquared[width - 1] >= 1.0) --maxZ;
            if (minZ > maxZ) continue;
            int32_t yOrigin = minY;
            if (ySquared[0] >= 1.0) ++minY;
            if (ySquared[height - 1] >= 1.0) --maxY;
            if (minY > maxY) continue;

            for (int32_t x = minX; x <= maxX; ++x) {
                double dx = ((double) x + 0.5 - centerX) / radius;
                double xSq = dx * dx;
                if (xSq >= 1.0) continue;
                int32_t ix = ashr_i32(x, 4) - baseSecX;
                if ((uint32_t) ix >= (uint32_t) secSpanX) continue;
                for (int32_t y = minY; y <= maxY; ++y) {
                    double xySq = xSq + ySquared[y - yOrigin];
                    if (xySq >= 1.0) continue;
                    int32_t iy = ashr_i32(y, 4) - baseSecY;
                    if ((uint32_t) iy >= (uint32_t) secSpanY) continue;
                    int32_t xySlot = (ix * secSpanY + iy) * secSpanZ;
                    for (int32_t z = minZ; z <= maxZ; ++z) {
                        if (!(xySq + zSquared[z - zOrigin] < 1.0)) continue;
                        int32_t iz = ashr_i32(z, 4) - baseSecZ;
                        if ((uint32_t) iz >= (uint32_t) secSpanZ) continue;
                        int32_t slot = xySlot + iz;
                        if (secs[slot] == NULL && singleSids[slot] >= 0 && (promoteMask & (1 << slot)) == 0) {
                            if (checkAirExposure && !probabilisticAir) {
                                int32_t a0 = ore_is_neighbor_air(x, y - 1, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                                int32_t a1 = ore_is_neighbor_air(x, y + 1, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                                int32_t a2 = ore_is_neighbor_air(x, y, z - 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                                int32_t a3 = ore_is_neighbor_air(x, y, z + 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                                int32_t a4 = ore_is_neighbor_air(x - 1, y, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                                int32_t a5 = ore_is_neighbor_air(x + 1, y, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                                if (a0 < 0 || a1 < 0 || a2 < 0 || a3 < 0 || a4 < 0 || a5 < 0) {
                                    outStatus[1] = -1;
                                    return -1;
                                }
                                if (a0 || a1 || a2 || a3 || a4 || a5) continue;
                            }
                            promoteMask |= (1 << slot);
                        }
                    }
                }
            }
        }
        if (promoteMask != 0) {
            outStatus[1] = promoteMask;
            return 1;
        }
    }

    uint64_t visited[2048];
    memset(visited, 0, (size_t) totalWords * sizeof(uint64_t));

    int32_t placed = 0;
    const uint16_t t0 = targetSids[0];
    const uint16_t r0 = replSids[0];
    const uint8_t m0idx = matchIndices[0];
    const uint32_t m0bit = UINT32_C(1) << (uint32_t) m0idx;
    uint64_t sLo = probabilisticAir ? (uint64_t) rngState[0] : 0ULL;
    uint64_t sHi = probabilisticAir ? (uint64_t) rngState[1] : 0ULL;

    for (int32_t sphere = 0; sphere < oreSize; ++sphere) {
        int32_t b = sphere << 2;
        double radius = spheres[b + 3];
        if (radius < 0.0) continue;
        double centerX = spheres[b];
        double centerY = spheres[b + 1];
        double centerZ = spheres[b + 2];
        int32_t minX = wg_floor_int(centerX - radius);
        if (minX < xStart) minX = xStart;
        int32_t minY = wg_floor_int(centerY - radius);
        if (minY < yStart) minY = yStart;
        if (minY < clampMinY) minY = clampMinY;
        int32_t minZ = wg_floor_int(centerZ - radius);
        if (minZ < zStart) minZ = zStart;
        int32_t maxX = wg_floor_int(centerX + radius);
        if (maxX < minX) maxX = minX;
        int32_t maxY = wg_floor_int(centerY + radius);
        if (maxY < minY) maxY = minY;
        if (maxY > clampMaxY) maxY = clampMaxY;
        int32_t maxZ = wg_floor_int(centerZ + radius);
        if (maxZ < minZ) maxZ = minZ;

        if (minX < clampMinX) minX = clampMinX;
        if (maxX > clampMaxX) maxX = clampMaxX;
        if (minZ < clampMinZ) minZ = clampMinZ;
        if (maxZ > clampMaxZ) maxZ = clampMaxZ;
        if (minX > maxX || minY > maxY || minZ > maxZ) continue;

        int32_t width = maxZ - minZ + 1;
        int32_t height = maxY - minY + 1;
        if (width > 128 || height > 128) {
            outStatus[1] = -1;
            return -1;
        }
        for (int32_t i = 0; i < width; ++i) {
            double v = ((double) (minZ + i) + 0.5 - centerZ) / radius;
            zSquared[i] = v * v;
        }
        for (int32_t i = 0; i < height; ++i) {
            double v = ((double) (minY + i) + 0.5 - centerY) / radius;
            ySquared[i] = v * v;
        }

        int32_t zOrigin = minZ;
        if (zSquared[0] >= 1.0) ++minZ;
        if (zSquared[width - 1] >= 1.0) --maxZ;
        if (minZ > maxZ) continue;
        int32_t yOrigin = minY;
        if (ySquared[0] >= 1.0) ++minY;
        if (ySquared[height - 1] >= 1.0) --maxY;
        if (minY > maxY) continue;

        int32_t firstWord = (int32_t) ((uint32_t) (minZ - zStart) >> 6);
        int32_t lastWord = (int32_t) ((uint32_t) (maxZ - zStart) >> 6);
        uint64_t firstMask = UINT64_MAX << ((minZ - zStart) & 63);
        uint64_t lastMask = UINT64_MAX >> (63 - ((maxZ - zStart) & 63));

        for (int32_t x = minX; x <= maxX; ++x) {
            double dx = ((double) x + 0.5 - centerX) / radius;
            double xSq = dx * dx;
            if (xSq >= 1.0) continue;
            int32_t ix = ashr_i32(x, 4) - baseSecX;
            if ((uint32_t) ix >= (uint32_t) secSpanX) continue;
            int32_t lx = x & 15;
            int32_t xRowBase = (x - xStart) * rowsPerX;

            for (int32_t y = minY; y <= maxY; ++y) {
                double xySq = xSq + ySquared[y - yOrigin];
                if (xySq >= 1.0) continue;
                int32_t iy = ashr_i32(y, 4) - baseSecY;
                if ((uint32_t) iy >= (uint32_t) secSpanY) continue;
                int32_t ly = y & 15;
                int32_t lyShift = ly << 8;
                int32_t xySlot = (ix * secSpanY + iy) * secSpanZ;
                int32_t row = (xRowBase + (y - yStart)) * rowWords;

                for (int32_t word = firstWord; word <= lastWord; ++word) {
                    uint64_t fresh = ~visited[row + word];
                    if (word == firstWord) fresh &= firstMask;
                    if (word == lastWord) fresh &= lastMask;
                    if (fresh == 0ULL) continue;
                    int32_t baseZ = zStart + (word << 6);
                    uint64_t newlyVisited = 0ULL;

                    while (fresh != 0ULL) {
                        int32_t tz = __builtin_ctzll(fresh);
                        uint64_t bit = UINT64_C(1) << tz;
                        fresh &= fresh - 1ULL;
                        int32_t z = baseZ + tz;
                        if (!(xySq + zSquared[z - zOrigin] < 1.0)) continue;
                        newlyVisited |= bit;

                        int32_t iz = ashr_i32(z, 4) - baseSecZ;
                        if ((uint32_t) iz >= (uint32_t) secSpanZ) continue;
                        int32_t slot = xySlot + iz;
                        uint16_t *flat = secs[slot];
                        if (!flat) continue;

                        int32_t lz = z & 15;
                        int32_t index = lyShift | (lz << 4) | lx;
                        uint16_t sid = flat[index];

                        uint16_t repl;
                        uint8_t midx;
                        uint32_t mbit;
                        if (sid == t0) {
                            repl = r0;
                            midx = m0idx;
                            mbit = m0bit;
                        } else {
                            int32_t found = -1;
                            for (int32_t m = 1; m < matchCount; ++m) {
                                if (sid == targetSids[m]) {
                                    found = m;
                                    break;
                                }
                            }
                            if (found < 0) continue;
                            repl = replSids[found];
                            midx = matchIndices[found];
                            mbit = UINT32_C(1) << (uint32_t) midx;
                        }

                        if (checkAirExposure) {
                            int32_t doCheck = 1;
                            if (probabilisticAir) {
                                float rf = (float) (xoro_next_long(&sLo, &sHi) >> 40) * 5.9604645e-8f;
                                doCheck = (rf < discardChance) ? 1 : 0;
                            }
                            if (doCheck) {
                                if (lx > 0 && lx < 15 && ly > 0 && ly < 15 && lz > 0 && lz < 15) {
                                    if (airTable[flat[index - 256]]
                                            || airTable[flat[index + 256]]
                                            || airTable[flat[index - 16]]
                                            || airTable[flat[index + 16]]
                                            || airTable[flat[index - 1]]
                                            || airTable[flat[index + 1]]) {
                                        continue;
                                    }
                                } else {
                                    if ((ly > 0 ? (airTable[flat[index - 256]] != 0) : (ore_is_neighbor_air(x, y - 1, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                            || (ly < 15 ? (airTable[flat[index + 256]] != 0) : (ore_is_neighbor_air(x, y + 1, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                            || (lz > 0 ? (airTable[flat[index - 16]] != 0) : (ore_is_neighbor_air(x, y, z - 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                            || (lz < 15 ? (airTable[flat[index + 16]] != 0) : (ore_is_neighbor_air(x, y, z + 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                            || (lx > 0 ? (airTable[flat[index - 1]] != 0) : (ore_is_neighbor_air(x - 1, y, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                            || (lx < 15 ? (airTable[flat[index + 1]] != 0) : (ore_is_neighbor_air(x + 1, y, z, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))) {
                                        continue;
                                    }
                                }
                            }
                        }

                        flat[index] = repl;
                        if ((usedMask[slot] & mbit) == 0u) {
                            usedMask[slot] |= mbit;
                            int32_t uc = outUsedCount[slot];
                            if (uc < 32) {
                                outUsedOrder[(slot << 5) + uc] = midx;
                                outUsedCount[slot] = uc + 1;
                            }
                        }
                        ++placed;
                    }
                    if (newlyVisited != 0ULL) {
                        visited[row + word] |= newlyVisited;
                    }
                }
            }
        }
    }

    if (probabilisticAir) {
        rngState[0] = (int64_t) sLo;
        rngState[1] = (int64_t) sHi;
    }
    outStatus[0] = placed;
    outStatus[1] = 0;
    return 0;
}

/*
 * Wave 21: Native C11 26.4.1 NoiseChunk + Aquifer evaluator (strict IEEE-754 parity).
 *
 * Evaluates all 256 columns of an X-outer 16 x sizeY x 16 density volume top-down, producing:
 *   - outColumnMaxYs[x + z * 16] : highest non-AIR y index (-1 if column is all AIR)
 *   - outBlocks[y + (z + x * 16) * sizeY] : 0=AIR, 1=SOLID, 2=WATER, 3=LAVA, bit 0x10=fluidUpdate
 *   - outColHasFluids[(x << 4) | z] : 1 if column has any fluidUpdate bit set
 *   - outSectionSolidCounts[((minBlockY + y) >> 4) - minSecY] : count of SOLID blocks per section
 *
 * Surface-shortcut aquifer cells resolve inline without pausing; cells needing 26.4.1 exclusion /
 * deep fluid computation pause cleanly (return 1, cursorState[3] = missingCellIdx) so Java can
 * run exact NoiseBasedAquifer.getAquiferStatus(missingCellIdx) and resume without duplicating work.
 */
static inline int32_t aquifer_try_surface_only_264(
        int32_t cellIdx,
        int32_t x, int32_t y, int32_t z,
        int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind,
        const int32_t *surfaceLevelGrid,
        int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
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
    const int32_t yPlus12 = y + 12;
    const int32_t yMinus12 = y - 12;

    for (int32_t oi = 0; oi < 13; ++oi) {
        int32_t ox = OFFSETS[oi][0];
        int32_t oz = OFFSETS[oi][1];
        int32_t k1 = (int32_t) ((uint32_t) x + (uint32_t) mul16_wrap_i32(ox));
        int32_t l1 = (int32_t) ((uint32_t) z + (uint32_t) mul16_wrap_i32(oz));
        int32_t rx = ashr_i32(k1, 2) - surfMinQX;
        int32_t rz = ashr_i32(l1, 2) - surfMinQZ;
        if ((uint32_t) rx >= (uint32_t) surfSizeX || (uint32_t) rz >= (uint32_t) surfSizeZ) {
            return 0;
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
        if (yPlus12 > j2) {
            int32_t sLevel = (j2 < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
            int8_t sKind = (j2 < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
            if (j2 < sLevel && sKind != 0) {
                aquiferFluidLevel[cellIdx] = sLevel;
                aquiferFluidKind[cellIdx] = sKind;
                return 1;
            }
        }
    }
    return 0;
}

PILLOW_API int32_t pillow_eval_264_aquifer_chunk(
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
        int32_t locX[12];
        int32_t locY[12];
        int32_t locZ[12];
    } NativeCube264;

    NativeCube264 cubeA, cubeB;
    cubeA.gridX = INT32_MIN; cubeA.bandMinY = INT32_MAX; cubeA.bandMaxY = INT32_MIN; cubeA.uniformKind = -1; cubeA.nonUniformConfirmed = 0;
    cubeB.gridX = INT32_MIN; cubeB.bandMinY = INT32_MAX; cubeB.bandMaxY = INT32_MIN; cubeB.uniformKind = -1; cubeB.nonUniformConfirmed = 0;
    NativeCube264 *activeCube = &cubeA;
    int32_t cachedColX = INT32_MIN;
    int32_t cachedColZ = INT32_MIN;
    int32_t cHoriz[12];

#define PILLOW264_PAUSE(retCode, missIdx) do { \
    cursorState[0] = secStep; cursorState[1] = x; cursorState[2] = z; cursorState[3] = ry; cursorState[4] = (missIdx); \
    return (retCode); \
} while (0)

#define PILLOW264_ENSURE_CELL(cellIdxVar, kindVar) do { \
    if ((kindVar) < 0) { \
        if (aquifer_try_surface_only_264((cellIdxVar), \
                aquiferLocX[(cellIdxVar)], aquiferLocY[(cellIdxVar)], aquiferLocZ[(cellIdxVar)], \
                lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind, \
                surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ, \
                aquiferFluidLevel, aquiferFluidKind)) { \
            (kindVar) = aquiferFluidKind[(cellIdxVar)]; \
        } else { \
            PILLOW264_PAUSE(1, (cellIdxVar)); \
        } \
    } \
    if ((kindVar) == 3) { \
        PILLOW264_PAUSE(-1, -1); \
    } \
} while (0)

    /* Section-outer loop keeps each 16-block slice in L1 cache and slashes Voronoi cube rebuilds by ~144x */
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

        /* Whole-section fast paths when starting a fresh section */
        if (secStep > startSecStep || (startX == 0 && startZ == 0 && startY == secHi)) {
            int32_t anyNonPos = 0;
            int32_t anyPos = 0;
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
            if (!anyNonPos) {
                /* 100% SOLID section: fill outBlocks=1 and bump solid count without touching Aquifer */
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
                /* 100% AIR section above airAboveY */
                for (int32_t col = 0; col < 256; ++col) {
                    memset(outBlocks + col * sizeY + secLo, 0, (size_t) sliceH);
                }
                continue;
            }
        }

        const int32_t x0 = (secStep == startSecStep) ? startX : 0;
        for (int32_t x = x0; x < 16; ++x) {
            const int32_t wx = minBlockX + x;
            const int32_t gx = ashr_i32(wx - 5, 4);
            const int32_t z0 = (secStep == startSecStep && x == startX) ? startZ : 0;
            for (int32_t z = z0; z < 16; ++z) {
                const int32_t wz = minBlockZ + z;
                const int32_t gz = ashr_i32(wz - 5, 4);
                const int32_t colXZ = (x << 4) | z;
                const int32_t colBase = colXZ * sizeY;
                const int32_t maxYIdx = x + (z << 4);
                const int32_t ryStart = (secStep == startSecStep && x == startX && z == startZ) ? startY : secHi;

                for (int32_t ry = ryStart; ry >= secLo; --ry) {
                const int32_t wy = minBlockY + ry;
                const float f = raw[colBase + ry];
                if (f > 0.0f) {
                    outBlocks[colBase + ry] = 1;
                    if (outColumnMaxYs[maxYIdx] < ry) {
                        outColumnMaxYs[maxYIdx] = ry;
                    }
                    int32_t sIdx = ashr_i32(wy, 4) - minSecY;
                    if ((uint32_t) sIdx < (uint32_t) secCount) {
                        ++outSectionSolidCounts[sIdx];
                    }
                    continue;
                }
                if (wy > airAboveY) {
                    outBlocks[colBase + ry] = 0;
                    continue;
                }

                int8_t outKind = 0; /* 0=AIR, 1=WATER, 2=LAVA, 4=SOLID */
                int32_t schedFluid = 0;
                const int32_t gLevel = (wy < lavaBoundary) ? lavaFluidLevel : globalFluidLevel;
                const int8_t gKind = (wy < lavaBoundary) ? 2 : (int8_t) globalFluidKind;
                const int8_t gAtY = (wy < gLevel) ? gKind : 0;

                if (wy > skipSamplingAboveY) {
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
                                if (cube->nonUniformConfirmed) {
                                    for (int32_t c = 0; c < 12; ++c) {
                                        uint32_t udx = (uint32_t) cube->locX[c] - (uint32_t) wx;
                                        uint32_t udz = (uint32_t) cube->locZ[c] - (uint32_t) wz;
                                        cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                    }
                                } else {
                                    int32_t i0 = cube->idx[0];
                                    int8_t fk = aquiferFluidKind[i0];
                                    int32_t fl = aquiferFluidLevel[i0];
                                    int32_t allU = (fk >= 0 && fk != 3) && (fk != 1 || (cube->bandMinY > lavaBoundary && globalFluidKind != 2));
                                    for (int32_t c = 0; c < 12; ++c) {
                                        if (allU && c > 0) {
                                            int32_t ci = cube->idx[c];
                                            int8_t sk = aquiferFluidKind[ci];
                                            if (sk < 0 || sk == 3) {
                                                allU = 0;
                                            } else if (sk != fk || aquiferFluidLevel[ci] != fl) {
                                                allU = 0;
                                                cube->nonUniformConfirmed = 1;
                                            }
                                        }
                                        uint32_t udx = (uint32_t) cube->locX[c] - (uint32_t) wx;
                                        uint32_t udz = (uint32_t) cube->locZ[c] - (uint32_t) wz;
                                        cHoriz[c] = (int32_t) (udx * udx + udz * udz);
                                    }
                                    if (allU) {
                                        cube->uniformKind = fk;
                                        cube->uniformLevel = fl;
                                    }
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
                    } else {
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
                        int32_t first = a < xv ? a : xv;
                        int32_t maxAX = a > xv ? a : xv;
                        int32_t minBY = b < yv ? b : yv;
                        int32_t second = maxAX < minBY ? maxAX : minBY;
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
                                    int32_t third = a3 < x3 ? a3 : x3;
                                    int32_t max3 = a3 > x3 ? a3 : x3;
                                    int32_t min3 = b3 < y3 ? b3 : y3;
                                    int32_t fourth = max3 < min3 ? max3 : min3;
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
                    int32_t sIdx = ashr_i32(wy, 4) - minSecY;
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

#undef PILLOW264_ENSURE_CELL
#undef PILLOW264_PAUSE

    cursorState[0] = numSlices; cursorState[1] = 0; cursorState[2] = 0; cursorState[3] = 0; cursorState[4] = -1;
    return 0;
}

static inline int32_t wg_ceil_int(double d) {
    if (!(d > (double) INT32_MIN)) return INT32_MIN;
    if (d >= (double) INT32_MAX) return INT32_MAX;
    int32_t i = (int32_t) d;
    return d > (double) i ? i + 1 : i;
}

/*
 * Wave 21: Native C11 26.4.1 OreFeature sphere pruning + column minY/maxY rasterizer.
 * Strict IEEE-754 parity with OreFeature.doPlace (#pragma STDC FP_CONTRACT OFF).
 */
PILLOW_API int32_t pillow_ore_stamp_columns_264(
        double *coords,
        int32_t oreSize,
        double maxRadius,
        double distPerStep,
        int32_t minWorldY, int32_t maxWorldY,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t *minYCol, int32_t *maxYCol,
        int32_t *outBounds4) {
    if (!coords || !minYCol || !maxYCol || !outBounds4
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
    for (int32_t i = 0; i < colLen; ++i) {
        minYCol[i] = INT32_MAX;
        maxYCol[i] = INT32_MIN;
    }

    int32_t minRelX = sizeXZ;
    int32_t maxRelX = -1;
    int32_t minRelZ = sizeXZ;
    int32_t maxRelZ = -1;

    for (int32_t l3 = 0; l3 < oreSize; ++l3) {
        int32_t b = l3 << 2;
        double d17 = coords[b + 3];
        if (d17 >= 0.0) {
            double d18 = d17 * d17;
            double d19 = coords[b];
            double d20 = coords[b + 1];
            double d21 = coords[b + 2];
            int32_t i4 = wg_floor_int(d19 - d17);
            if (i4 < xStart) i4 = xStart;
            int32_t j4 = wg_floor_int(d21 - d17);
            if (j4 < zStart) j4 = zStart;
            int32_t k4 = wg_floor_int(d19 + d17);
            if (k4 < i4) k4 = i4;
            if (k4 > xEnd) k4 = xEnd;
            int32_t l4 = wg_floor_int(d21 + d17);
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

            for (int32_t i5 = i4; i5 <= k4; ++i5) {
                double d22 = (double) i5 + 0.5 - d19;
                double d23 = d18 - d22 * d22;
                if (d23 > 0.0) {
                    int32_t rowBase = (i5 - xStart) * sizeXZ;
                    for (int32_t k5 = j4; k5 <= l4; ++k5) {
                        double d24 = (double) k5 + 0.5 - d21;
                        double d25 = d23 - d24 * d24;
                        if (d25 > 0.0) {
                            double d26 = sqrt(d25);
                            int64_t l5_64 = (int64_t) wg_floor_int(d20 - 0.5 - d26) + 1;
                            if (l5_64 < (int64_t) minWorldY) l5_64 = (int64_t) minWorldY;
                            int64_t i6_64 = (int64_t) wg_ceil_int(d20 - 0.5 + d26) - 1;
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

    outBounds4[0] = minRelX;
    outBounds4[1] = maxRelX;
    outBounds4[2] = minRelZ;
    outBounds4[3] = maxRelZ;
    return 0;
}

/*
 * Wave 21B: Native C11 26.4.1 OreFeature column block stamper (exact parity with placeVeinColumns).
 */
PILLOW_API int32_t pillow_ore_place_columns_264(
        const int32_t *minYCol, const int32_t *maxYCol,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t minRelX, int32_t maxRelX, int32_t minRelZ, int32_t maxRelZ,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t *sec0, uint16_t *sec1, uint16_t *sec2, uint16_t *sec3,
        uint16_t *sec4, uint16_t *sec5, uint16_t *sec6, uint16_t *sec7,
        const int32_t *singleSids,
        const int8_t *secAirState,
        const uint16_t *targetSids,
        const uint16_t *replSids,
        const uint8_t *matchIndices,
        int32_t matchCount,
        float discardChance,
        int64_t *rngState,
        const uint8_t *airTable,
        uint8_t *outUsedOrder,
        int32_t *outUsedCount,
        int32_t *outStatus) {
    if (!outStatus) {
        return -1;
    }
    outStatus[0] = 0;
    outStatus[1] = 0;
    const int32_t checkAirExposure = (discardChance > 0.0f) ? 1 : 0;
    const int32_t probabilisticAir = (discardChance > 0.0f && discardChance < 1.0f) ? 1 : 0;
    if (!minYCol || !maxYCol || !singleSids || !secAirState
            || !targetSids || !replSids || !matchIndices
            || !outUsedOrder || !outUsedCount
            || sizeXZ <= 0 || sizeXZ > 64
            || minRelX < 0 || maxRelX >= sizeXZ || minRelZ < 0 || maxRelZ >= sizeXZ
            || matchCount <= 0 || matchCount > 32
            || secSpanX <= 0 || secSpanY <= 0 || secSpanZ <= 0
            || secSpanX > 8 || secSpanY > 8 || secSpanZ > 8) {
        outStatus[1] = -1;
        return -1;
    }
    if (minRelX > maxRelX || minRelZ > maxRelZ) {
        return 0;
    }
    const int32_t numSecs = secSpanX * secSpanY * secSpanZ;
    if (numSecs > 8) {
        outStatus[1] = -1;
        return -1;
    }
    if ((checkAirExposure && !airTable) || (probabilisticAir && !rngState)) {
        outStatus[1] = -1;
        return -1;
    }
    for (int32_t m = 0; m < matchCount; ++m) {
        if (matchIndices[m] >= 32u) {
            outStatus[1] = -1;
            return -1;
        }
    }

    uint16_t * const secs[8] = { sec0, sec1, sec2, sec3, sec4, sec5, sec6, sec7 };
    uint32_t usedMask[8] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    int32_t anySingle = 0;
    for (int32_t s = 0; s < numSecs; ++s) {
        outUsedCount[s] = 0;
        if (secs[s] == NULL && singleSids[s] >= 0) {
            anySingle = 1;
        }
    }

    /* Validate column bounds against loaded section box & aggregate work cap */
    const int64_t pad = checkAirExposure ? 1 : 0;
    const int64_t secEndX = (int64_t) baseSecX + (int64_t) secSpanX;
    const int64_t secEndY = (int64_t) baseSecY + (int64_t) secSpanY;
    const int64_t secEndZ = (int64_t) baseSecZ + (int64_t) secSpanZ;
    int64_t workEstimate = 0;
    for (int32_t kx = minRelX; kx <= maxRelX; ++kx) {
        int64_t wx64 = (int64_t) xStart + (int64_t) kx;
        if (wx64 < (int64_t) INT32_MIN + 16 || wx64 > (int64_t) INT32_MAX - 16) {
            outStatus[1] = -1;
            return -1;
        }
        int32_t row = kx * sizeXZ;
        for (int32_t kz = minRelZ; kz <= maxRelZ; ++kz) {
            int32_t y0 = minYCol[row + kz];
            if (y0 == INT32_MAX) continue;
            int32_t y1 = maxYCol[row + kz];
            if (y0 > y1) continue;
            int64_t wz64 = (int64_t) zStart + (int64_t) kz;
            if (wz64 < (int64_t) INT32_MIN + 16 || wz64 > (int64_t) INT32_MAX - 16
                    || y0 < INT32_MIN + 16 || y1 > INT32_MAX - 16) {
                outStatus[1] = -1;
                return -1;
            }
            if (((wx64 - pad) >> 4) < (int64_t) baseSecX || ((wx64 + pad) >> 4) >= secEndX
                    || (((int64_t) y0 - pad) >> 4) < (int64_t) baseSecY || (((int64_t) y1 + pad) >> 4) >= secEndY
                    || ((wz64 - pad) >> 4) < (int64_t) baseSecZ || ((wz64 + pad) >> 4) >= secEndZ) {
                outStatus[1] = -1;
                return -1;
            }
            workEstimate += (int64_t) y1 - (int64_t) y0 + 1;
            if (workEstimate > PILLOW_MAX_CRITICAL_ORE_WORK) {
                outStatus[1] = -1;
                return -1;
            }
        }
    }

    if (anySingle) {
        int32_t promoteMask = 0;
        for (int32_t kx = minRelX; kx <= maxRelX; ++kx) {
            int32_t wx = xStart + kx;
            int32_t ix = ashr_i32(wx, 4) - baseSecX;
            int32_t row = kx * sizeXZ;
            for (int32_t kz = minRelZ; kz <= maxRelZ; ++kz) {
                int32_t y0 = minYCol[row + kz];
                if (y0 == INT32_MAX) continue;
                int32_t y1 = maxYCol[row + kz];
                if (y0 > y1) continue;
                int32_t wz = zStart + kz;
                int32_t iz = ashr_i32(wz, 4) - baseSecZ;
                for (int32_t y = y0; y <= y1; ++y) {
                    int32_t iy = ashr_i32(y, 4) - baseSecY;
                    int32_t slot = (ix * secSpanY + iy) * secSpanZ + iz;
                    if (secs[slot] == NULL && singleSids[slot] >= 0 && (promoteMask & (1 << slot)) == 0) {
                        if (checkAirExposure && !probabilisticAir) {
                            int32_t a0 = ore_is_neighbor_air(wx, y - 1, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                            int32_t a1 = ore_is_neighbor_air(wx, y + 1, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                            int32_t a2 = ore_is_neighbor_air(wx, y, wz - 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                            int32_t a3 = ore_is_neighbor_air(wx, y, wz + 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                            int32_t a4 = ore_is_neighbor_air(wx - 1, y, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                            int32_t a5 = ore_is_neighbor_air(wx + 1, y, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable);
                            if (a0 < 0 || a1 < 0 || a2 < 0 || a3 < 0 || a4 < 0 || a5 < 0) {
                                outStatus[1] = -1;
                                return -1;
                            }
                            if (a0 || a1 || a2 || a3 || a4 || a5) continue;
                        }
                        promoteMask |= (1 << slot);
                    }
                }
            }
        }
        if (promoteMask != 0) {
            outStatus[1] = promoteMask;
            return 1;
        }
    }

    int32_t placed = 0;
    const uint16_t t0 = targetSids[0];
    const uint16_t r0 = replSids[0];
    const uint8_t m0idx = matchIndices[0];
    const uint32_t m0bit = UINT32_C(1) << (uint32_t) m0idx;
    uint64_t sLo = probabilisticAir ? (uint64_t) rngState[0] : 0ULL;
    uint64_t sHi = probabilisticAir ? (uint64_t) rngState[1] : 0ULL;

    for (int32_t kx = minRelX; kx <= maxRelX; ++kx) {
        int32_t wx = xStart + kx;
        int32_t lx = wx & 15;
        int32_t ix = ashr_i32(wx, 4) - baseSecX;
        int32_t row = kx * sizeXZ;
        for (int32_t kz = minRelZ; kz <= maxRelZ; ++kz) {
            int32_t y0 = minYCol[row + kz];
            if (y0 == INT32_MAX) continue;
            int32_t y1 = maxYCol[row + kz];
            if (y0 > y1) continue;
            int32_t wz = zStart + kz;
            int32_t lz = wz & 15;
            int32_t iz = ashr_i32(wz, 4) - baseSecZ;
            int32_t xzOff = (lz << 4) | lx;

            for (int32_t y = y0; y <= y1; ++y) {
                int32_t iy = ashr_i32(y, 4) - baseSecY;
                int32_t slot = (ix * secSpanY + iy) * secSpanZ + iz;
                uint16_t *flat = secs[slot];
                if (!flat) {
                    y = ((ashr_i32(y, 4) + 1) << 4) - 1;
                    continue;
                }
                int32_t ly = y & 15;
                int32_t index = (ly << 8) | xzOff;
                uint16_t sid = flat[index];

                uint16_t repl;
                uint8_t midx;
                uint32_t mbit;
                if (sid == t0) {
                    repl = r0;
                    midx = m0idx;
                    mbit = m0bit;
                } else {
                    int32_t found = -1;
                    for (int32_t m = 1; m < matchCount; ++m) {
                        if (sid == targetSids[m]) {
                            found = m;
                            break;
                        }
                    }
                    if (found < 0) continue;
                    repl = replSids[found];
                    midx = matchIndices[found];
                    mbit = UINT32_C(1) << (uint32_t) midx;
                }

                if (checkAirExposure) {
                    int32_t doCheck = 1;
                    if (probabilisticAir) {
                        float rf = (float) (xoro_next_long(&sLo, &sHi) >> 40) * 5.9604645e-8f;
                        doCheck = (rf < discardChance) ? 1 : 0;
                    }
                    if (doCheck) {
                        if (lx > 0 && lx < 15 && ly > 0 && ly < 15 && lz > 0 && lz < 15) {
                            if (airTable[flat[index - 256]]
                                    || airTable[flat[index + 256]]
                                    || airTable[flat[index - 16]]
                                    || airTable[flat[index + 16]]
                                    || airTable[flat[index - 1]]
                                    || airTable[flat[index + 1]]) {
                                continue;
                            }
                        } else {
                            if ((ly > 0 ? (airTable[flat[index - 256]] != 0) : (ore_is_neighbor_air(wx, y - 1, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                    || (ly < 15 ? (airTable[flat[index + 256]] != 0) : (ore_is_neighbor_air(wx, y + 1, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                    || (lz > 0 ? (airTable[flat[index - 16]] != 0) : (ore_is_neighbor_air(wx, y, wz - 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                    || (lz < 15 ? (airTable[flat[index + 16]] != 0) : (ore_is_neighbor_air(wx, y, wz + 1, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                    || (lx > 0 ? (airTable[flat[index - 1]] != 0) : (ore_is_neighbor_air(wx - 1, y, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))
                                    || (lx < 15 ? (airTable[flat[index + 1]] != 0) : (ore_is_neighbor_air(wx + 1, y, wz, baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ, secs, secAirState, airTable) != 0))) {
                                continue;
                            }
                        }
                    }
                }

                flat[index] = repl;
                if ((usedMask[slot] & mbit) == 0u) {
                    usedMask[slot] |= mbit;
                    int32_t uc = outUsedCount[slot];
                    if (uc < 32) {
                        outUsedOrder[(slot << 5) + uc] = midx;
                        outUsedCount[slot] = uc + 1;
                    }
                }
                ++placed;
            }
        }
    }

    if (probabilisticAir) {
        rngState[0] = (int64_t) sLo;
        rngState[1] = (int64_t) sHi;
    }
    outStatus[0] = placed;
    outStatus[1] = 0;
    return 0;
}
