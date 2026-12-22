/*
 * Bit-parallel light spreading. Every (y, z) row of the 48x48 column neighbourhood is one 64-bit word, so a
 * whole wavefront moves with shifts instead of visiting blocks through a queue. Levels are settled from 15 down
 * to 1; the first level to reach a block is its final level, so the result equals the queue version exactly.
 * Outputs are written only after the spread has succeeded, so any unsupported input can fall back untouched.
 */
#define LB_ST 50 /* 48 rows plus a zero row on each side */
#define LB_OPEN 0
#define LB_MULT (1 * LB_ST)
#define LB_VIS (2 * LB_ST)
#define LB_F0 (3 * LB_ST)
#define LB_F1 (4 * LB_ST)
#define LB_P0 (5 * LB_ST)
#define LB_KNOWN (9 * LB_ST) /* rows whose block properties have been read */
#define LB_LAYER (10 * LB_ST)
#define LB_SHAPE (12 * LB_ST)
#define LB_PEND_CAP 4096
#define LB_X48 0xFFFFFFFFFFFFULL

typedef struct {
    int32_t started, level, block, cur, yLo, yHi, pendCount, srcShapes;
    int32_t touched[9];
    uint8_t nz[2][516];
    uint16_t shaped[516]; /* 1 + index of the shape planes for this height, or 0 */
    int32_t shapeCount, shapeCap;
    uint32_t pend[LB_PEND_CAP]; /* x | z<<6 | y<<12 | level<<21 */
} PILLOW_FN(LightBitsHead);

/* Reads the light properties of one 16-block row. flat16 == NULL means air. Returns 0, 4 if unsupported, or 6 if more working memory is needed. */
static inline int32_t PILLOW_FN(light_bits_row)(PILLOW_FN(LightBitsHead) *h, uint64_t *L, uint64_t *shapes,
        const uint16_t *row, int32_t y, int32_t z, int32_t sh,
        const uint8_t *classTable, const uint16_t *faceMaskTable) {
    /* classTable: bit 0 = light passes and loses one level, bit 1 = loses more, bit 2 = has a shape, bit 7 = unknown state */
    uint32_t open, mult, shp, unk;
#if defined(PILLOW_USE_AVX512)
    const __m512i ids = _mm512_cvtepu16_epi32(_mm256_loadu_si256((const __m256i *) row));
    const __m512i c = _mm512_i32gather_epi32(ids, classTable, 1);
    open = (uint32_t) _mm512_test_epi32_mask(c, _mm512_set1_epi32(1));
    mult = (uint32_t) _mm512_test_epi32_mask(c, _mm512_set1_epi32(2));
    shp = (uint32_t) _mm512_test_epi32_mask(c, _mm512_set1_epi32(4));
    unk = (uint32_t) _mm512_test_epi32_mask(c, _mm512_set1_epi32(128));
#else
    uint64_t w[2];
    for (int32_t k = 0; k < 2; ++k) {
        const uint16_t *q = row + (k << 3);
        w[k] = (uint64_t) classTable[q[0]] | ((uint64_t) classTable[q[1]] << 8)
                | ((uint64_t) classTable[q[2]] << 16) | ((uint64_t) classTable[q[3]] << 24)
                | ((uint64_t) classTable[q[4]] << 32) | ((uint64_t) classTable[q[5]] << 40)
                | ((uint64_t) classTable[q[6]] << 48) | ((uint64_t) classTable[q[7]] << 56);
    }
#define LB_BITS(b) ((uint32_t) ((((w[0] >> (b)) & 0x0101010101010101ULL) * 0x0102040810204080ULL) >> 56) \
        | ((uint32_t) ((((w[1] >> (b)) & 0x0101010101010101ULL) * 0x0102040810204080ULL) >> 56) << 8))
    open = LB_BITS(0);
    mult = 0u; shp = 0u; unk = 0u;
    if (((w[0] | w[1]) & 0xFEFEFEFEFEFEFEFEULL) != 0) { mult = LB_BITS(1); shp = LB_BITS(2); unk = LB_BITS(7); }
#endif
    if (unk != 0u) return 4;
    if (shp != 0u) {
        if (!h->shaped[y]) {
            if (h->shapeCount >= h->shapeCap) return 6;
            memset(shapes + (size_t) h->shapeCount * LB_SHAPE, 0, LB_SHAPE * 8);
            h->shaped[y] = (uint16_t) ++h->shapeCount;
        }
        uint64_t *Sx = shapes + (size_t) (h->shaped[y] - 1) * LB_SHAPE;
        for (; shp != 0u; shp &= shp - 1u) {
            const int32_t i = __builtin_ctz(shp);
            for (uint32_t f = faceMaskTable[row[i]] & 0xFFFu; f != 0u; f &= f - 1u) {
                Sx[__builtin_ctz(f) * LB_ST + 1 + z] |= 1ULL << (sh + i);
            }
        }
    }
    L[LB_OPEN + 1 + z] |= (uint64_t) open << sh;
    L[LB_MULT + 1 + z] |= (uint64_t) mult << sh;
    return 0;
}

/*
 * Clear work[0] before a new job; keep the contents between calls of the same job.
 * 0 = settled, 1 = supply section state[3] and call again, 3 = grow the light slab and call again,
 * 4 = nothing was written, use the queue version, 6 = grow work to state[3] longs (keeping its contents) and call again.
 */
int32_t PILLOW_FN(pillow_light_spread_bits)(
        const int32_t *queue, int32_t *state, uint8_t *lightSlab, int32_t lightSlabCap,
        int32_t *slotToSlab, uint8_t *secFill, int32_t *dirtySlots, const int32_t *colTopSec,
        const uint8_t *secKind, const int32_t *wIdxToFlatSlab, const uint16_t *flatSlab, int32_t flatSlabCap,
        const uint8_t *dampTable, const uint8_t *classTable, const uint16_t *faceMaskTable,
        int32_t worldSecCount, int32_t lightSecCount, int32_t maxLightHeight,
        const int32_t *neighborSkyMinY, uint64_t *work, int64_t workLen) {
    PILLOW_FN(LightBitsHead) *h = (PILLOW_FN(LightBitsHead) *) work;
    if (lightSecCount <= 0 || lightSecCount > 32 || maxLightHeight != (lightSecCount << 4)) return 4;
    const int32_t qHead = state[0], qTail = state[1], dirty0 = state[2];
    const size_t headWords = (sizeof(*h) + 7) / 8;
    if (!h->started) {
        int32_t mn = INT32_MAX, mx = INT32_MIN;
        for (int32_t i = qHead; i < qTail; ++i) {
            const int32_t y = (queue[i] >> 12) & 511;
            if (y < mn) mn = y;
            if (y > mx) mx = y;
        }
        h->yLo = mn - 14 < 0 ? 0 : mn - 14;
        h->yHi = mx + 14 >= maxLightHeight ? maxLightHeight - 1 : mx + 14;
        if (h->yLo > h->yHi || mx >= maxLightHeight) return 4;
    }
    const int32_t yLo = h->yLo, yHi = h->yHi;
    const size_t nLayers = (size_t) (yHi - yLo + 3);
    uint64_t *layers = work + headWords;
    uint64_t *shapes = layers + nLayers * LB_LAYER;
    int32_t rc = 0;
    if ((int64_t) (headWords + nLayers * LB_LAYER) > workLen) {
        state[3] = (int32_t) (headWords + nLayers * LB_LAYER + 16 * LB_SHAPE);
        return 6;
    }
    h->shapeCap = (int32_t) ((workLen - (int64_t) (headWords + nLayers * LB_LAYER)) / LB_SHAPE);
#define LB_L(y) (layers + (size_t) ((y) - yLo + 1) * LB_LAYER)
#define LB_S(y) (shapes + (size_t) (h->shaped[y] - 1) * LB_SHAPE)
    if (!h->started) {
        memset(layers, 0, nLayers * LB_LAYER * 8);
        memset(h->touched, 0, sizeof(h->touched));
        memset(h->nz, 0, sizeof(h->nz));
        memset(h->shaped, 0, sizeof(h->shaped));
        h->pendCount = 0;
        h->shapeCount = 0;
        h->cur = 0;
        /* Blocks that must never be written: open sky in neighbours and everything above a column's top section. */
        for (int32_t c = 0; c < 9; ++c) {
            const int32_t sh = (c % 3) << 4, zb = ((c / 3) << 4) + 1, top = colTopSec[c] << 4;
            const int32_t *sky = (neighborSkyMinY != NULL && c != 4) ? neighborSkyMinY + (c << 8) : NULL;
            if (sky == NULL) {
                const int32_t t = top < yLo ? yLo : top;
                if (t <= yHi) for (int32_t z = 0; z < 16; ++z) LB_L(t)[LB_VIS + zb + z] |= 0xFFFFULL << sh;
                continue;
            }
            for (int32_t z = 0; z < 16; ++z) {
                for (int32_t x = 0; x < 16; ++x) {
                    int32_t s = top;
                    if (sky[(z << 4) | x] < s) s = sky[(z << 4) | x];
                    if (s < yLo) s = yLo;
                    if (s <= yHi) LB_L(s)[LB_VIS + zb + z] |= 1ULL << (sh + x);
                }
            }
        }
        for (int32_t y = yLo + 1; y <= yHi; ++y) {
            const uint64_t *a = LB_L(y - 1) + LB_VIS;
            uint64_t *b = LB_L(y) + LB_VIS;
            for (int32_t i = 1; i <= 48; ++i) b[i] |= a[i];
        }
        for (int32_t c = 0; c < 9; ++c) {
            const int32_t sh = (c % 3) << 4, zb = ((c / 3) << 4) + 1;
            for (int32_t s = yLo >> 4; s <= (yHi >> 4); ++s) {
                const int32_t slot = c * lightSecCount + s;
                if (secFill[slot] != 1 && slotToSlab[slot] < 0) continue;
                if (slotToSlab[slot] >= lightSlabCap) return 4;
                const int32_t a = (s << 4) < yLo ? yLo : (s << 4), b = (s << 4) + 15 > yHi ? yHi : (s << 4) + 15;
                const uint8_t *buf = secFill[slot] == 1 ? NULL : lightSlab + ((size_t) slotToSlab[slot] << 12);
                for (int32_t y = a; y <= b; ++y) {
                    uint64_t *v = LB_L(y) + LB_VIS;
                    for (int32_t z = 0; z < 16; ++z) {
                        uint32_t m = 0xFFFFu;
                        if (buf != NULL) {
                            const uint8_t *r = buf + (((y & 15) << 8) | (z << 4));
#if defined(__SSE2__)
                            m = (uint32_t) _mm_movemask_epi8(_mm_cmpeq_epi8(_mm_loadu_si128((const __m128i *) r), _mm_set1_epi8(15)));
#else
                            m = 0u;
                            for (int32_t x = 0; x < 16; ++x) m |= (uint32_t) (r[x] == 15) << x;
#endif
                        }
                        v[zb + z] |= (uint64_t) m << sh;
                    }
                }
            }
        }
        for (int32_t i = qHead; i < qTail; ++i) {
            const uint32_t e = (uint32_t) queue[i];
            const int32_t x = e & 63, z = (e >> 6) & 63, y = (e >> 12) & 511, l = (e >> 21) & 15;
            if (x >= 48 || z >= 48 || y >= maxLightHeight || l == 0) return 4;
            if (l == 15) {
                uint64_t *L = LB_L(y);
                L[LB_F0 + 1 + z] |= 1ULL << x;
                L[LB_VIS + 1 + z] |= 1ULL << x;
                h->nz[0][y] = 1;
            } else {
                if (h->pendCount >= LB_PEND_CAP) return 4;
                h->pend[h->pendCount++] = e & 0x1FFFFFFu;
            }
        }
        h->level = 15;
        h->block = yLo >> 4;
        h->started = 1;
        h->srcShapes = 1;
    }
    if (h->srcShapes) {
        /* Sources with a shape block some of their own faces, so their rows are needed up front. */
        for (int32_t i = qHead; i < qTail; ++i) {
            const uint32_t e = (uint32_t) queue[i];
            if ((int32_t) e < 0) continue;
            const int32_t x = e & 63, z = (e >> 6) & 63, y = (e >> 12) & 511, ws = (y >> 4) - 1, sh = x & 48;
            const int32_t w = ((z >> 4) * 3 + (x >> 4)) * worldSecCount + ws;
            uint64_t *L = LB_L(y);
            if ((L[LB_KNOWN + 1 + z] >> x) & 1u) continue;
            if (ws < 0 || ws >= worldSecCount || secKind[w] == 0) continue;
            const int32_t fi = wIdxToFlatSlab[w];
            if (fi == -1) { state[3] = w; return 1; }
            if (fi < 0 || fi >= flatSlabCap) return 4;
            rc = PILLOW_FN(light_bits_row)(h, L, shapes, flatSlab + ((size_t) fi << 12) + (((y & 15) << 8) | ((z & 15) << 4)),
                    y, z, sh, classTable, faceMaskTable);
            if (rc != 0) goto stopped;
            L[LB_KNOWN + 1 + z] |= 0xFFFFULL << sh;
        }
        h->srcShapes = 0;
    }

    uint64_t R[16][48];
    for (; h->level >= 1; --h->level) {
        const int32_t lv = h->level;
        const int32_t FC = h->cur ? LB_F1 : LB_F0, FN = h->cur ? LB_F0 : LB_F1;
        uint8_t *nzC = h->nz[h->cur], *nzN = h->nz[h->cur ^ 1];
        if (h->block == (yLo >> 4)) {
            /* Weaker sources and light that lost several levels in one block join at their own level. */
            for (int32_t i = 0; i < h->pendCount; ++i) {
                const uint32_t e = h->pend[i];
                if ((int32_t) (e >> 21) != lv) continue;
                const int32_t x = e & 63, z = (e >> 6) & 63, y = (e >> 12) & 511;
                uint64_t *L = LB_L(y);
                const uint64_t b = 1ULL << x;
                if (L[LB_VIS + 1 + z] & b) { if (!(L[FC + 1 + z] & b)) continue; }
                L[LB_VIS + 1 + z] |= b;
                L[FC + 1 + z] |= b;
                for (int32_t p = 0; p < 4; ++p) if ((lv >> p) & 1) L[LB_P0 + p * LB_ST + 1 + z] |= b;
                nzC[y] = 1;
                h->touched[(z >> 4) * 3 + (x >> 4)] |= (int32_t) (1u << (y >> 4));
            }
        }
        if (lv == 1) break;
        const int32_t nl = lv - 1;
        for (; h->block <= (yHi >> 4); ++h->block) {
            const int32_t s = h->block;
            const int32_t a = (s << 4) < yLo ? yLo : (s << 4), b = (s << 4) + 15 > yHi ? yHi : (s << 4) + 15;
            uint32_t act = 0, unk = 0;
            for (int32_t y = a; y <= b; ++y) {
                if (!(nzC[y] | (y > yLo ? nzC[y - 1] : 0) | (y < yHi ? nzC[y + 1] : 0))) continue;
                act |= 1u << (y - a);
                const uint64_t *L = LB_L(y);
                const uint64_t *c = L + FC + 1, *d = c - LB_LAYER, *u = c + LB_LAYER, *v = L + LB_VIS + 1;
                const uint64_t *k = L + LB_KNOWN + 1;
                uint64_t *r = R[y - a];
                uint64_t o = 0, un = 0;
                {
                    for (int32_t z = 0; z < 48; ++z) {
                        const uint64_t t = ((c[z] << 1) | (c[z] >> 1) | c[z - 1] | c[z + 1] | d[z] | u[z]) & ~v[z];
                        r[z] = t;
                        o |= t;
                        un |= t & ~k[z];
                    }
                }
                if (o == 0) act &= ~(1u << (y - a));
                if (un & LB_X48) unk |= 1u << (y - a);
            }
            if (act == 0u) continue;
            for (; unk != 0u; unk &= unk - 1u) {
                const int32_t y = a + __builtin_ctz(unk), ws = s - 1;
                uint64_t *L = LB_L(y);
                const uint64_t *r = R[y - a];
                for (int32_t z = 0; z < 48; ++z) {
                    for (uint64_t need = r[z] & ~L[LB_KNOWN + 1 + z] & LB_X48; need != 0;) {
                        const int32_t cx = __builtin_ctzll(need) >> 4, sh = cx << 4;
                        const uint64_t field = 0xFFFFULL << sh;
                        need &= ~field;
                        const int32_t w = ((z >> 4) * 3 + cx) * worldSecCount + ws;
                        const uint8_t kind = (ws >= 0 && ws < worldSecCount) ? secKind[w] : 0;
                        if (kind == 0) {
                            L[LB_OPEN + 1 + z] |= field;
                        } else if (kind != 1) {
                            const int32_t fi = wIdxToFlatSlab[w];
                            if (fi == -1) { state[3] = w; return 1; }
                            if (fi < 0 || fi >= flatSlabCap) return 4;
                            rc = PILLOW_FN(light_bits_row)(h, L, shapes,
                                    flatSlab + ((size_t) fi << 12) + (((y & 15) << 8) | ((z & 15) << 4)),
                                    y, z, sh, classTable, faceMaskTable);
                            if (rc != 0) goto stopped;
                        }
                        L[LB_KNOWN + 1 + z] |= field;
                    }
                }
            }
            uint64_t tch[3] = { 0, 0, 0 };
            for (uint32_t am = act; am != 0u; am &= am - 1u) {
                const int32_t y = a + __builtin_ctz(am);
                uint64_t *L = LB_L(y);
                uint64_t *r = R[y - a];
                if (h->shapeCount != 0 && (h->shaped[y] | (y > yLo ? h->shaped[y - 1] : 0) | (y < yHi ? h->shaped[y + 1] : 0))) {
                    /* faces: 0 down, 1 up, 2 north, 3 south, 4 west, 5 east; planes 0-5 touch a face, 6-11 cover it */
                    static const uint64_t ZERO[LB_SHAPE] = { 0 };
                    const uint64_t *Sc = h->shaped[y] ? LB_S(y) + 1 : ZERO + 1;
                    const uint64_t *Sd = (y > yLo && h->shaped[y - 1]) ? LB_S(y - 1) + 1 : ZERO + 1;
                    const uint64_t *Su = (y < yHi && h->shaped[y + 1]) ? LB_S(y + 1) + 1 : ZERO + 1;
                    const uint64_t *c = L + FC + 1, *d = c - LB_LAYER, *u = c + LB_LAYER;
                    const uint64_t *op = L + LB_OPEN + 1, *mu = L + LB_MULT + 1;
                    uint64_t bad = 0;
#define FULL(S, f) (S)[(6 + (f)) * LB_ST + z]
#define PART(S, f) (S)[(f) * LB_ST + z]
                    for (int32_t z = 0; z < 48; ++z) {
                        uint64_t ok = 0, amb = 0, src, t;
                        /* moving down from y+1 */
                        src = u[z] & ~FULL(Su, 0) & ~FULL(Sc, 1); t = src & PART(Su, 0) & PART(Sc, 1); ok |= src & ~t; amb |= t;
                        src = d[z] & ~FULL(Sd, 1) & ~FULL(Sc, 0); t = src & PART(Sd, 1) & PART(Sc, 0); ok |= src & ~t; amb |= t;
                        /* moving north from z+1, south from z-1 */
                        src = c[z + 1] & ~Sc[(6 + 2) * LB_ST + z + 1] & ~FULL(Sc, 3); t = src & Sc[2 * LB_ST + z + 1] & PART(Sc, 3); ok |= src & ~t; amb |= t;
                        src = c[z - 1] & ~Sc[(6 + 3) * LB_ST + z - 1] & ~FULL(Sc, 2); t = src & Sc[3 * LB_ST + z - 1] & PART(Sc, 2); ok |= src & ~t; amb |= t;
                        /* moving west from x+1, east from x-1 */
                        src = ((c[z] & ~FULL(Sc, 4)) >> 1) & ~FULL(Sc, 5); t = src & (PART(Sc, 4) >> 1) & PART(Sc, 5); ok |= src & ~t; amb |= t;
                        src = ((c[z] & ~FULL(Sc, 5)) << 1) & ~FULL(Sc, 4); t = src & (PART(Sc, 5) << 1) & PART(Sc, 4); ok |= src & ~t; amb |= t;
                        bad |= amb & ~ok & r[z] & (op[z] | mu[z]);
                        r[z] &= ok;
                    }
                    if (bad) return 4; /* two partial shapes face each other: needs the exact shape comparison */
                }
                uint64_t *restrict v = L + LB_VIS + 1, *restrict n = L + FN + 1;
                const uint64_t *restrict op = L + LB_OPEN + 1;
                uint64_t *restrict mu = L + LB_MULT + 1;
                uint64_t anyN = 0, anyM = 0;
                for (int32_t g = 0; g < 3; ++g) {
                    uint64_t o = 0;
                    for (int32_t z = g << 4; z < (g << 4) + 16; ++z) {
                        const uint64_t t = r[z] & op[z];
                        anyM |= r[z] & mu[z];
                        v[z] |= t;
                        n[z] |= t;
                        o |= t;
                    }
                    tch[g] |= o;
                    anyN |= o;
                }
                if (anyN) {
                    nzN[y] = 1;
                    for (int32_t p = 0; p < 4; ++p) {
                        if (!((nl >> p) & 1)) continue;
                        uint64_t *restrict P = L + LB_P0 + p * LB_ST + 1;
                        for (int32_t z = 0; z < 48; ++z) P[z] |= r[z] & op[z];
                    }
                }
                if (anyM) {
                    for (int32_t z = 0; z < 48; ++z) {
                        uint64_t t = r[z] & mu[z];
                        mu[z] &= ~t; /* the strongest light arrives first */
                        for (; t; t &= t - 1) {
                            const int32_t x = __builtin_ctzll(t), c = (z >> 4) * 3 + (x >> 4);
                            const uint16_t *flat = flatSlab + ((size_t) wIdxToFlatSlab[c * worldSecCount + s - 1] << 12);
                            const int32_t l = lv - (int32_t) dampTable[flat[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)]];
                            if (l <= 0) continue;
                            if (h->pendCount >= LB_PEND_CAP) return 4;
                            h->pend[h->pendCount++] = (uint32_t) (x | (z << 6) | (y << 12) | (l << 21));
                        }
                    }
                }
            }
            for (int32_t g = 0; g < 3; ++g)
                for (int32_t cx = 0; cx < 3; ++cx)
                    if ((tch[g] >> (cx << 4)) & 0xFFFFu) h->touched[g * 3 + cx] |= (int32_t) (1u << s);
        }
        for (int32_t y = yLo; y <= yHi; ++y) {
            if (nzC[y]) { memset(LB_L(y) + FC, 0, LB_ST * 8); nzC[y] = 0; }
        }
        h->cur ^= 1;
        h->block = yLo >> 4;
    }

    int32_t dirty = dirty0;
    for (int32_t c = 0; c < 9; ++c)
        for (int32_t t = h->touched[c]; t != 0; t &= t - 1)
            if (slotToSlab[c * lightSecCount + __builtin_ctz((uint32_t) t)] < 0) ++dirty;
    if (dirty > lightSlabCap) return 3; /* the caller grows the slab and calls again; the settled levels are kept */
    dirty = dirty0;
    for (int32_t c = 0; c < 9; ++c) {
        const int32_t sh = (c % 3) << 4, zb = ((c / 3) << 4) + 1;
        for (int32_t t = h->touched[c]; t != 0; t &= t - 1) {
            const int32_t s = __builtin_ctz((uint32_t) t), slot = c * lightSecCount + s;
            if (secFill[slot] == 1) continue;
            int32_t slab = slotToSlab[slot];
            const int32_t fresh = slab < 0;
            if (fresh) {
                slab = dirty;
                dirtySlots[dirty++] = slot;
                slotToSlab[slot] = slab;
                secFill[slot] = 2;
            }
            uint8_t *buf = lightSlab + ((size_t) slab << 12);
            for (int32_t ly = 0; ly < 16; ++ly) {
                const int32_t y = (s << 4) + ly;
                uint8_t *dst = buf + (ly << 8);
                if (y < yLo || y > yHi) { if (fresh) memset(dst, 0, 256); continue; }
                const uint64_t *P = LB_L(y) + LB_P0 + zb;
#if defined(PILLOW_USE_AVX512)
                for (int32_t z = 0; z < 16; z += 4) {
#define LB_M(p) ( ((P[(p) * LB_ST + z] >> sh) & 0xFFFFu) | (((P[(p) * LB_ST + z + 1] >> sh) & 0xFFFFu) << 16) \
        | (((P[(p) * LB_ST + z + 2] >> sh) & 0xFFFFu) << 32) | ((P[(p) * LB_ST + z + 3] >> sh) << 48) )
                    const __m512i o = _mm512_or_si512(
                            _mm512_or_si512(_mm512_maskz_set1_epi8(LB_M(0), 1), _mm512_maskz_set1_epi8(LB_M(1), 2)),
                            _mm512_or_si512(_mm512_maskz_set1_epi8(LB_M(2), 4), _mm512_maskz_set1_epi8(LB_M(3), 8)));
                    _mm512_storeu_si512(dst + (z << 4), fresh ? o : _mm512_max_epu8(o, _mm512_loadu_si512(dst + (z << 4))));
                }
#else
                for (int32_t z = 0; z < 16; ++z) {
                    for (int32_t half = 0; half < 2; ++half) {
                        uint64_t o = 0;
                        for (int32_t p = 0; p < 4; ++p) {
                            const uint64_t m = (P[p * LB_ST + z] >> (sh + (half << 3))) & 0xFFu;
                            /* spread 8 bits to 8 bytes */
                            uint64_t w = (m * 0x0101010101010101ULL) & 0x8040201008040201ULL;
                            w = ((w + 0x7F7F7F7F7F7F7F7FULL) >> 7) & 0x0101010101010101ULL;
                            if (m >> 7) w |= 0x0100000000000000ULL;
                            o |= w << p;
                        }
                        uint8_t *q = dst + (z << 4) + (half << 3);
                        uint64_t old = 0;
                        if (!fresh) memcpy(&old, q, 8);
                        if (old == 0) memcpy(q, &o, 8);
                        else for (int32_t k = 0; k < 8; ++k) { const uint8_t nv = (uint8_t) (o >> (k << 3)); if (nv > q[k]) q[k] = nv; }
                    }
                }
#endif
            }
        }
    }
    state[0] = qTail; state[2] = dirty; state[3] = -1;
    return 0;
stopped:
    if (rc == 6) state[3] = (int32_t) (workLen + 32 * LB_SHAPE);
    return rc;
#undef LB_L
#undef LB_S
#undef FULL
#undef PART
#undef LB_M
}

