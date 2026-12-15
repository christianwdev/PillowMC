/*
 * Self-contained, bounds-checked, zero-malloc RFC 1950/1951 zlib/DEFLATE encoder
 * with AVX2 / ARM64 NEON match extension and SIMD Adler-32.
 *
 * Included with PILLOW_FN_SUFFIX and PILLOW_USE_AVX2 / PILLOW_USE_SSE2 / PILLOW_USE_NEON.
 */

#include <stdint.h>
#include <stddef.h>
#include <string.h>

#if defined(PILLOW_USE_AVX2)
#  include <immintrin.h>
#elif defined(PILLOW_USE_SSE2)
#  include <emmintrin.h>
#elif defined(PILLOW_USE_NEON)
#  include <arm_neon.h>
#endif

#define PILLOW_DCAT2(a, b) a##b
#define PILLOW_DCAT(a, b) PILLOW_DCAT2(a, b)
#define PILLOW_DFN(name) PILLOW_DCAT(name, PILLOW_FN_SUFFIX)

#define PD_MAX_DIST       32768
#define PD_MAX_DIST_3     4096
#define PD_MIN_MATCH      3
#define PD_MAX_MATCH      258
#define PD_BLOCK_SIZE     65535
#define PD_BUCKET4_BITS   13
#define PD_BUCKET4_SHIFT  (32 - PD_BUCKET4_BITS)
#define PD_BUCKET4_INTS   (4 << PD_BUCKET4_BITS)
#define PD_HASH3_BITS     14
#define PD_HASH3_SIZE     (1 << PD_HASH3_BITS)
#define PD_HASH3_SHIFT    (32 - PD_HASH3_BITS)
#define PD_HASH_MULT      0x1E35A7BDu
#define PD_NUM_LITLEN     286
#define PD_NUM_DIST       30
#define PD_NUM_PRECODE    19
#define PD_MAX_CODE_LEN   15
#define PD_MAX_PRE_LEN    7
#define PD_EPOCH_LIMIT    0x3F000000

static inline uint32_t PILLOW_DFN(load_u32)(const uint8_t *p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return v;
}

static inline uint64_t PILLOW_DFN(load_u64)(const uint8_t *p) {
    uint64_t v;
    memcpy(&v, p, 8);
    return v;
}

static inline void PILLOW_DFN(store_u64)(uint8_t *p, uint64_t v) {
    memcpy(p, &v, 8);
}

static inline int32_t PILLOW_DFN(ctz32)(uint32_t v) {
    return __builtin_ctz(v);
}

static inline int32_t PILLOW_DFN(ctz64)(uint64_t v) {
    return __builtin_ctzll(v);
}

/* SIMD-accelerated Adler-32 (RFC 1950) */
static uint32_t PILLOW_DFN(adler32)(const uint8_t *data, int32_t len) {
    uint32_t s1 = 1;
    uint32_t s2 = 0;
    int32_t i = 0;

    while (i < len) {
        int32_t chunk = len - i;
        if (chunk > 5552) chunk = 5552;
        int32_t chunkEnd = i + chunk;

#if defined(PILLOW_USE_AVX2)
        if (chunkEnd - i >= 32) {
            const __m256i vzero = _mm256_setzero_si256();
            const __m256i vones16 = _mm256_set1_epi16(1);
            const __m256i vw = _mm256_setr_epi8(
                    32, 31, 30, 29, 28, 27, 26, 25, 24, 23, 22, 21, 20, 19, 18, 17,
                    16, 15, 14, 13, 12, 11, 10,  9,  8,  7,  6,  5,  4,  3,  2,  1);
            __m256i vs1 = _mm256_setzero_si256();
            __m256i vs2 = _mm256_setzero_si256();
            __m256i vs1_acc = _mm256_setzero_si256();
            int32_t n32 = (chunkEnd - i) / 32;
            s2 += s1 * (uint32_t)(n32 * 32);
            for (int32_t b = 0; b < n32; ++b) {
                __m256i bytes = _mm256_loadu_si256((const __m256i *)(data + i));
                i += 32;
                vs1_acc = _mm256_add_epi32(vs1_acc, vs1);
                __m256i sad = _mm256_sad_epu8(bytes, vzero);
                vs1 = _mm256_add_epi32(vs1, sad);
                __m256i mad = _mm256_maddubs_epi16(bytes, vw);
                __m256i mad32 = _mm256_madd_epi16(mad, vones16);
                vs2 = _mm256_add_epi32(vs2, mad32);
            }
            vs2 = _mm256_add_epi32(vs2, _mm256_slli_epi32(vs1_acc, 5));
            uint32_t t1[8], t2[8];
            _mm256_storeu_si256((__m256i *)t1, vs1);
            _mm256_storeu_si256((__m256i *)t2, vs2);
            s1 += t1[0] + t1[2] + t1[4] + t1[6];
            for (int32_t k = 0; k < 8; ++k) s2 += t2[k];
        }
#elif defined(PILLOW_USE_NEON)
        if (chunkEnd - i >= 16) {
            static const uint8_t weights[16] = {16,15,14,13,12,11,10,9,8,7,6,5,4,3,2,1};
            const uint8x8_t wLo = vld1_u8(weights);
            const uint8x8_t wHi = vld1_u8(weights + 8);
            uint32x4_t vs1 = vdupq_n_u32(0);
            uint32x4_t vs2 = vdupq_n_u32(0);
            uint32x4_t vs1_acc = vdupq_n_u32(0);
            int32_t n16 = (chunkEnd - i) / 16;
            s2 += s1 * (uint32_t)(n16 * 16);
            for (int32_t b = 0; b < n16; ++b) {
                uint8x16_t bytes = vld1q_u8(data + i);
                i += 16;
                vs1_acc = vaddq_u32(vs1_acc, vs1);
                uint16x8_t pairSum = vpaddlq_u8(bytes);
                vs1 = vpadalq_u16(vs1, pairSum);
                uint16x8_t p0 = vmull_u8(vget_low_u8(bytes), wLo);
                p0 = vmlal_u8(p0, vget_high_u8(bytes), wHi);
                vs2 = vpadalq_u16(vs2, p0);
            }
            vs2 = vaddq_u32(vs2, vshlq_n_u32(vs1_acc, 4));
            s1 += vaddvq_u32(vs1);
            s2 += vaddvq_u32(vs2);
        }
#endif
        while (i < chunkEnd) {
            s1 += data[i++];
            s2 += s1;
        }
        s1 %= 65521u;
        s2 %= 65521u;
    }
    return (s2 << 16) | s1;
}

static inline int32_t PILLOW_DFN(extend_match)(
        const uint8_t *in, int32_t pos, int32_t ref, int32_t matched, int32_t maxLen) {
    int32_t len = matched;
#if defined(PILLOW_USE_AVX2)
    while (len + 32 <= maxLen) {
        __m256i a = _mm256_loadu_si256((const __m256i *)(in + pos + len));
        __m256i b = _mm256_loadu_si256((const __m256i *)(in + ref + len));
        uint32_t eq = (uint32_t)_mm256_movemask_epi8(_mm256_cmpeq_epi8(a, b));
        if (eq != 0xFFFFFFFFu) {
            return len + PILLOW_DFN(ctz32)(~eq);
        }
        len += 32;
    }
#elif defined(PILLOW_USE_NEON)
    while (len + 16 <= maxLen) {
        uint8x16_t a = vld1q_u8(in + pos + len);
        uint8x16_t b = vld1q_u8(in + ref + len);
        uint8x16_t diff = veorq_u8(a, b);
        uint64_t lo = vgetq_lane_u64(vreinterpretq_u64_u8(diff), 0);
        if (lo != 0ULL) {
            return len + (PILLOW_DFN(ctz64)(lo) >> 3);
        }
        uint64_t hi = vgetq_lane_u64(vreinterpretq_u64_u8(diff), 1);
        if (hi != 0ULL) {
            return len + 8 + (PILLOW_DFN(ctz64)(hi) >> 3);
        }
        len += 16;
    }
#endif
    while (len + 8 <= maxLen) {
        uint64_t diff = PILLOW_DFN(load_u64)(in + pos + len) ^ PILLOW_DFN(load_u64)(in + ref + len);
        if (diff != 0ULL) {
            return len + (PILLOW_DFN(ctz64)(diff) >> 3);
        }
        len += 8;
    }
    while (len < maxLen && in[pos + len] == in[ref + len]) {
        ++len;
    }
    return len;
}

typedef struct {
    uint8_t *out;
    int32_t outPos;
    int32_t outEnd;
    uint64_t bitBuf;
    int32_t bitCount;
    int32_t overflow;
} PILLOW_DFN(bitwriter_t);

static inline void PILLOW_DFN(bw_flush)(PILLOW_DFN(bitwriter_t) *bw) {
    if (bw->overflow) return;
    if (bw->bitCount >= 32) {
        if (bw->outEnd - bw->outPos < 4) {
            bw->overflow = 1;
            return;
        }
        uint32_t lo = (uint32_t)bw->bitBuf;
        memcpy(bw->out + bw->outPos, &lo, 4);
        bw->outPos += 4;
        bw->bitBuf >>= 32;
        bw->bitCount -= 32;
    }
}

static inline void PILLOW_DFN(bw_put)(PILLOW_DFN(bitwriter_t) *bw, uint32_t bits, int32_t count) {
    if (bw->overflow) return;
    bw->bitBuf |= ((uint64_t)bits) << bw->bitCount;
    bw->bitCount += count;
    if (bw->bitCount >= 32) {
        PILLOW_DFN(bw_flush)(bw);
    }
}

static inline void PILLOW_DFN(bw_align)(PILLOW_DFN(bitwriter_t) *bw) {
    if (bw->overflow) return;
    while (bw->bitCount >= 8) {
        if (bw->outPos >= bw->outEnd) { bw->overflow = 1; return; }
        bw->out[bw->outPos++] = (uint8_t)bw->bitBuf;
        bw->bitBuf >>= 8;
        bw->bitCount -= 8;
    }
    if (bw->bitCount > 0) {
        if (bw->outPos >= bw->outEnd) { bw->overflow = 1; return; }
        bw->out[bw->outPos++] = (uint8_t)bw->bitBuf;
        bw->bitBuf = 0;
        bw->bitCount = 0;
    }
}

/* Shared read-only tables declared once per TU via static helper or inline */
static const uint16_t PILLOW_DFN(LEN_BASE)[29] = {
    3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,
    35,43,51,59,67,83,99,115,131,163,195,227,258
};
static const uint8_t PILLOW_DFN(LEN_EXTRA)[29] = {
    0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0
};
static const uint16_t PILLOW_DFN(DIST_BASE)[30] = {
    1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,
    257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577
};
static const uint8_t PILLOW_DFN(DIST_EXTRA)[30] = {
    0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13
};
static const uint8_t PILLOW_DFN(PRECODE_ORDER)[19] = {
    16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15
};

static inline int32_t PILLOW_DFN(len_to_sym)(int32_t len, int32_t *extraBits, int32_t *extraVal) {
    if (len == 258) { *extraBits = 0; *extraVal = 0; return 285; }
    if (len <= 10) { *extraBits = 0; *extraVal = 0; return 254 + len; }
    int32_t v = len - 3;
    int32_t msb = 31 - __builtin_clz((uint32_t)v);
    int32_t eb = msb - 2;
    int32_t sym = 257 + (eb << 2) + ((v >> eb) & 3) + 4;
    int32_t base = PILLOW_DFN(LEN_BASE)[sym - 257];
    *extraBits = eb;
    *extraVal = len - base;
    return sym;
}

static inline int32_t PILLOW_DFN(dist_to_sym)(int32_t dist) {
    if (dist <= 4) return dist - 1;
    uint32_t d = (uint32_t)(dist - 1);
    int32_t msb = 31 - __builtin_clz(d);
    return (msb << 1) + (int32_t)((d >> (msb - 1)) & 1u);
}

static inline uint32_t PILLOW_DFN(rev_bits)(uint32_t code, int32_t len) {
    uint32_t r = 0;
    for (int32_t i = 0; i < len; ++i) {
        r = (r << 1) | (code & 1u);
        code >>= 1;
    }
    return r;
}

static void PILLOW_DFN(assign_canonical_codes)(
        const uint8_t *lens, int32_t numSyms, int32_t maxBits, uint32_t *codes) {
    int32_t blCount[17];
    int32_t nextCode[17];
    memset(blCount, 0, sizeof(blCount));
    for (int32_t i = 0; i < numSyms; ++i) {
        if (lens[i] > 0) blCount[lens[i]]++;
    }
    int32_t code = 0;
    blCount[0] = 0;
    for (int32_t bits = 1; bits <= maxBits; ++bits) {
        code = (code + blCount[bits - 1]) << 1;
        nextCode[bits] = code;
    }
    for (int32_t i = 0; i < numSyms; ++i) {
        int32_t len = lens[i];
        codes[i] = len == 0 ? 0u : PILLOW_DFN(rev_bits)((uint32_t)nextCode[len]++, len);
    }
}

/* Exact Kraft-complete length-limited Huffman code-length builder (maxBits <= 15) */
static void PILLOW_DFN(build_huffman_lens)(
        const int32_t *freqs, int32_t numSyms, int32_t maxBits, uint8_t *lens) {
    memset(lens, 0, (size_t)numSyms);

    int32_t active[PD_NUM_LITLEN];
    int32_t count = 0;
    for (int32_t s = 0; s < numSyms; ++s) {
        if (freqs[s] > 0) active[count++] = s;
    }
    if (count == 0) return;
    if (count == 1) {
        lens[active[0]] = 1;
        return;
    }
    if (count == 2) {
        lens[active[0]] = 1;
        lens[active[1]] = 1;
        return;
    }

    /* Sort active symbols by (freq ascending, sym ascending) */
    for (int32_t i = 1; i < count; ++i) {
        int32_t key = active[i];
        int32_t kf = freqs[key];
        int32_t j = i - 1;
        while (j >= 0 && (freqs[active[j]] > kf || (freqs[active[j]] == kf && active[j] > key))) {
            active[j + 1] = active[j];
            --j;
        }
        active[j + 1] = key;
    }

    /* Moffat-Katajainen in-place O(n) Huffman tree construction */
    int64_t A[PD_NUM_LITLEN];
    for (int32_t i = 0; i < count; ++i) A[i] = freqs[active[i]];

    int32_t leaf = 0, root = 0;
    for (int32_t next = 0; next < count - 1; ++next) {
        if (leaf >= count || (root < next && A[root] < A[leaf])) {
            A[next] = A[root];
            A[root++] = next;
        } else {
            A[next] = A[leaf++];
        }
        if (leaf >= count || (root < next && A[root] < A[leaf])) {
            A[next] += A[root];
            A[root++] = next;
        } else {
            A[next] += A[leaf++];
        }
    }

    /* Convert parent pointers to depths */
    A[count - 2] = 0;
    for (int32_t next = count - 3; next >= 0; --next) {
        A[next] = A[A[next]] + 1;
    }

    /* Count leaves at each depth */
    int32_t blCount[32];
    memset(blCount, 0, sizeof(blCount));
    int32_t avail = 1, used = 0, depth = 0;
    root = count - 2;
    int32_t maxDepth = 0;
    while (avail > 0) {
        while (root >= 0 && A[root] == depth) {
            used++;
            root--;
        }
        while (avail > used) {
            int32_t d = depth;
            if (d > 31) d = 31;
            blCount[d]++;
            if (d > maxDepth) maxDepth = d;
            avail--;
        }
        avail = 2 * used;
        depth++;
        used = 0;
    }

    /* Enforce maxBits limit while maintaining exact Kraft sum == 2^maxBits.
     * Replacing 1 code at d (< maxBits) with 2 at d+1 and removing 1 at maxBits
     * preserves total symbol count and decreases Kraft sum by exactly 1. */
    if (maxDepth > maxBits) {
        int32_t overflow = 0;
        for (int32_t d = maxDepth; d > maxBits; --d) {
            overflow += blCount[d];
            blCount[d] = 0;
        }
        blCount[maxBits] += overflow;

        int32_t kraft = 0;
        int32_t limit = 1 << maxBits;
        for (int32_t d = 1; d <= maxBits; ++d) {
            kraft += blCount[d] << (maxBits - d);
        }
        while (kraft > limit) {
            int32_t d = maxBits - 1;
            while (d > 0 && blCount[d] == 0) --d;
            blCount[d]--;
            blCount[d + 1] += 2;
            blCount[maxBits]--;
            kraft--;
        }
    }

    /* Assign lengths: highest-frequency symbols get shortest lengths */
    int32_t idx = count - 1;
    for (int32_t d = 1; d <= maxBits; ++d) {
        for (int32_t c = 0; c < blCount[d]; ++c) {
            lens[active[idx--]] = (uint8_t)d;
        }
    }
}

static void PILLOW_DFN(emit_stored_block)(
        PILLOW_DFN(bitwriter_t) *bw, const uint8_t *in, int32_t start, int32_t len, int32_t isFinal) {
    PILLOW_DFN(bw_put)(bw, isFinal ? 1u : 0u, 3);
    PILLOW_DFN(bw_align)(bw);
    if (bw->overflow || len < 0 || len > 65535 || bw->outEnd - bw->outPos < 4 + len) {
        bw->overflow = 1;
        return;
    }
    uint16_t ulen = (uint16_t)len;
    uint16_t nlen = (uint16_t)(~ulen);
    bw->out[bw->outPos++] = (uint8_t)(ulen & 0xFF);
    bw->out[bw->outPos++] = (uint8_t)(ulen >> 8);
    bw->out[bw->outPos++] = (uint8_t)(nlen & 0xFF);
    bw->out[bw->outPos++] = (uint8_t)(nlen >> 8);
    if (len > 0) {
        memcpy(bw->out + bw->outPos, in + start, (size_t)len);
        bw->outPos += len;
    }
}

static void PILLOW_DFN(emit_tokens)(
        PILLOW_DFN(bitwriter_t) *bw, const int32_t *toks, int32_t tokCount,
        const uint32_t *llCodes, const uint8_t *llLens,
        const uint32_t *dCodes, const uint8_t *dLens) {
    for (int32_t i = 0; i < tokCount; ++i) {
        int32_t t = toks[i];
        if (t >= 0) {
            PILLOW_DFN(bw_put)(bw, llCodes[t], llLens[t]);
        } else {
            int32_t len = (t >> 16) & 0x7FFF;
            int32_t dist = t & 0xFFFF;
            int32_t leb, lev;
            int32_t lsym = PILLOW_DFN(len_to_sym)(len, &leb, &lev);
            PILLOW_DFN(bw_put)(bw, llCodes[lsym], llLens[lsym]);
            if (leb > 0) PILLOW_DFN(bw_put)(bw, (uint32_t)lev, leb);
            int32_t dsym = PILLOW_DFN(dist_to_sym)(dist);
            PILLOW_DFN(bw_put)(bw, dCodes[dsym], dLens[dsym]);
            int32_t deb = PILLOW_DFN(DIST_EXTRA)[dsym];
            if (deb > 0) PILLOW_DFN(bw_put)(bw, (uint32_t)(dist - PILLOW_DFN(DIST_BASE)[dsym]), deb);
        }
        if (bw->overflow) return;
    }
    PILLOW_DFN(bw_put)(bw, llCodes[256], llLens[256]);
}

static void PILLOW_DFN(emit_best_block)(
        PILLOW_DFN(bitwriter_t) *bw, const uint8_t *in, int32_t blockStart, int32_t blockLen,
        const int32_t *toks, int32_t tokCount, int32_t *llFreq, int32_t *dFreq, int32_t isFinal) {
    llFreq[256] = 1;

    uint8_t llLens[288];
    uint32_t llCodes[288];
    uint8_t dLens[30];
    uint32_t dCodes[30];
    PILLOW_DFN(build_huffman_lens)(llFreq, PD_NUM_LITLEN, PD_MAX_CODE_LEN, llLens);
    PILLOW_DFN(build_huffman_lens)(dFreq, PD_NUM_DIST, PD_MAX_CODE_LEN, dLens);

    int32_t hasDist = 0;
    for (int32_t i = 0; i < PD_NUM_DIST; ++i) {
        if (dLens[i] != 0) { hasDist = 1; break; }
    }
    if (!hasDist) dLens[0] = 1;

    int32_t hlit = PD_NUM_LITLEN;
    while (hlit > 257 && llLens[hlit - 1] == 0) --hlit;
    int32_t hdist = PD_NUM_DIST;
    while (hdist > 1 && dLens[hdist - 1] == 0) --hdist;

    /* RLE encode combined code lengths */
    uint8_t combined[PD_NUM_LITLEN + PD_NUM_DIST];
    memcpy(combined, llLens, (size_t)hlit);
    memcpy(combined + hlit, dLens, (size_t)hdist);
    int32_t totalLens = hlit + hdist;

    uint8_t preItems[PD_NUM_LITLEN + PD_NUM_DIST];
    uint8_t preExtra[PD_NUM_LITLEN + PD_NUM_DIST];
    int32_t preFreq[PD_NUM_PRECODE];
    memset(preFreq, 0, sizeof(preFreq));
    int32_t rleCount = 0;

    for (int32_t i = 0; i < totalLens; ) {
        int32_t len = combined[i];
        int32_t run = 1;
        while (i + run < totalLens && combined[i + run] == len) ++run;
        if (len == 0) {
            int32_t rem = run;
            while (rem >= 11) {
                int32_t take = rem > 138 ? 138 : rem;
                preItems[rleCount] = 18;
                preExtra[rleCount++] = (uint8_t)(take - 11);
                preFreq[18]++;
                rem -= take;
            }
            if (rem >= 3) {
                preItems[rleCount] = 17;
                preExtra[rleCount++] = (uint8_t)(rem - 3);
                preFreq[17]++;
                rem = 0;
            }
            while (rem-- > 0) {
                preItems[rleCount] = 0;
                preExtra[rleCount++] = 0;
                preFreq[0]++;
            }
        } else {
            preItems[rleCount] = (uint8_t)len;
            preExtra[rleCount++] = 0;
            preFreq[len]++;
            int32_t rem = run - 1;
            while (rem >= 3) {
                int32_t take = rem > 6 ? 6 : rem;
                preItems[rleCount] = 16;
                preExtra[rleCount++] = (uint8_t)(take - 3);
                preFreq[16]++;
                rem -= take;
            }
            while (rem-- > 0) {
                preItems[rleCount] = (uint8_t)len;
                preExtra[rleCount++] = 0;
                preFreq[len]++;
            }
        }
        i += run;
    }

    uint8_t preLens[PD_NUM_PRECODE];
    uint32_t preCodes[PD_NUM_PRECODE];
    PILLOW_DFN(build_huffman_lens)(preFreq, PD_NUM_PRECODE, PD_MAX_PRE_LEN, preLens);
    PILLOW_DFN(assign_canonical_codes)(preLens, PD_NUM_PRECODE, PD_MAX_PRE_LEN, preCodes);

    int32_t hclen = PD_NUM_PRECODE;
    while (hclen > 4 && preLens[PILLOW_DFN(PRECODE_ORDER)[hclen - 1]] == 0) --hclen;

    /* Compute exact bit costs for stored vs fixed vs dynamic */
    int32_t alignPad = (8 - ((bw->bitCount + 3) & 7)) & 7;
    int64_t storedBits = 3LL + alignPad + 32LL + (int64_t)blockLen * 8LL;

    int64_t dynBits = 3LL + 5LL + 5LL + 4LL + 3LL * hclen;
    for (int32_t i = 0; i < PD_NUM_PRECODE; ++i) {
        if (preFreq[i] > 0) {
            int32_t eb = i == 16 ? 2 : (i == 17 ? 3 : (i == 18 ? 7 : 0));
            dynBits += (int64_t)preFreq[i] * (preLens[i] + eb);
        }
    }

    int64_t fixedBits = 3LL;
    for (int32_t s = 0; s <= 256; ++s) {
        int32_t f = llFreq[s];
        if (f > 0) {
            int32_t fl = s <= 143 ? 8 : (s <= 255 ? 9 : 7);
            fixedBits += (int64_t)f * fl;
            dynBits += (int64_t)f * llLens[s];
        }
    }
    for (int32_t s = 257; s < PD_NUM_LITLEN; ++s) {
        int32_t f = llFreq[s];
        if (f > 0) {
            int32_t fl = s <= 279 ? 7 : 8;
            int32_t eb = PILLOW_DFN(LEN_EXTRA)[s - 257];
            fixedBits += (int64_t)f * (fl + eb);
            dynBits += (int64_t)f * (llLens[s] + eb);
        }
    }
    for (int32_t s = 0; s < PD_NUM_DIST; ++s) {
        int32_t f = dFreq[s];
        if (f > 0) {
            int32_t eb = PILLOW_DFN(DIST_EXTRA)[s];
            fixedBits += (int64_t)f * (5 + eb);
            dynBits += (int64_t)f * (dLens[s] + eb);
        }
    }

    if (storedBits <= fixedBits && storedBits <= dynBits) {
        PILLOW_DFN(emit_stored_block)(bw, in, blockStart, blockLen, isFinal);
    } else if (fixedBits <= dynBits) {
        uint8_t fixLlLens[288];
        uint32_t fixLlCodes[288];
        uint8_t fixDLens[30];
        uint32_t fixDCodes[30];
        for (int32_t i = 0; i <= 143; ++i) fixLlLens[i] = 8;
        for (int32_t i = 144; i <= 255; ++i) fixLlLens[i] = 9;
        for (int32_t i = 256; i <= 279; ++i) fixLlLens[i] = 7;
        for (int32_t i = 280; i <= 287; ++i) fixLlLens[i] = 8;
        memset(fixDLens, 5, sizeof(fixDLens));
        PILLOW_DFN(assign_canonical_codes)(fixLlLens, 288, 9, fixLlCodes);
        PILLOW_DFN(assign_canonical_codes)(fixDLens, 30, 5, fixDCodes);
        PILLOW_DFN(bw_put)(bw, isFinal ? 3u : 2u, 3);
        PILLOW_DFN(emit_tokens)(bw, toks, tokCount, fixLlCodes, fixLlLens, fixDCodes, fixDLens);
    } else {
        PILLOW_DFN(assign_canonical_codes)(llLens, PD_NUM_LITLEN, PD_MAX_CODE_LEN, llCodes);
        PILLOW_DFN(assign_canonical_codes)(dLens, PD_NUM_DIST, PD_MAX_CODE_LEN, dCodes);
        PILLOW_DFN(bw_put)(bw, isFinal ? 5u : 4u, 3);
        PILLOW_DFN(bw_put)(bw, (uint32_t)(hlit - 257), 5);
        PILLOW_DFN(bw_put)(bw, (uint32_t)(hdist - 1), 5);
        PILLOW_DFN(bw_put)(bw, (uint32_t)(hclen - 4), 4);
        for (int32_t i = 0; i < hclen; ++i) {
            PILLOW_DFN(bw_put)(bw, preLens[PILLOW_DFN(PRECODE_ORDER)[i]], 3);
        }
        for (int32_t i = 0; i < rleCount && !bw->overflow; ++i) {
            uint8_t sym = preItems[i];
            PILLOW_DFN(bw_put)(bw, preCodes[sym], preLens[sym]);
            if (sym == 16) PILLOW_DFN(bw_put)(bw, preExtra[i], 2);
            else if (sym == 17) PILLOW_DFN(bw_put)(bw, preExtra[i], 3);
            else if (sym == 18) PILLOW_DFN(bw_put)(bw, preExtra[i], 7);
        }
        if (!bw->overflow) {
            PILLOW_DFN(emit_tokens)(bw, toks, tokCount, llCodes, llLens, dCodes, dLens);
        }
    }
}

static inline void PILLOW_DFN(insert_skipped)(
        const uint8_t *in, int32_t refBase, int32_t fromPos, int32_t endPos,
        int32_t safeMatchEnd, int32_t matchLen, int32_t maxInsertLen,
        int32_t *b4, int32_t *h3, int32_t useHash3) {
    if (maxInsertLen <= 0) return;
    int32_t stop = endPos < safeMatchEnd + 1 ? endPos : safeMatchEnd + 1;
    if (fromPos >= stop) return;
    int32_t start = matchLen <= maxInsertLen ? fromPos : (stop - 2 > fromPos ? stop - 2 : fromPos);
    for (int32_t p = start; p < stop; ++p) {
        int32_t abs = p - refBase;
        uint32_t v4 = PILLOW_DFN(load_u32)(in + p);
        int32_t slot = (int32_t)((v4 * PD_HASH_MULT) >> PD_BUCKET4_SHIFT) << 2;
        b4[slot + 3] = b4[slot + 2];
        b4[slot + 2] = b4[slot + 1];
        b4[slot + 1] = b4[slot];
        b4[slot] = abs;
        if (useHash3) {
            h3[((v4 & 0x00FFFFFFu) * PD_HASH_MULT) >> PD_HASH3_SHIFT] = abs;
        }
    }
}

int32_t PILLOW_DFN(pillow_deflate_zlib)(
        const uint8_t *in, int32_t inOff, int32_t inLen,
        uint8_t *out, int32_t outOff, int32_t outMax,
        int32_t level, int32_t *b4, int32_t *h3, int32_t *tokens, int32_t *epochInOut) {
    if (inOff < 0 || outOff < 0 || inLen < 0 || inLen > 16 * 1024 * 1024 || outMax < 16 || outOff > INT32_MAX - outMax) return -1;
    if (level >= 3 && h3 == NULL) return -1;

    PILLOW_DFN(bitwriter_t) bw;
    bw.out = out;
    bw.outPos = outOff;
    bw.outEnd = outOff + outMax - 4; /* Reserve 4 bytes for Adler-32 trailer */
    bw.bitBuf = 0;
    bw.bitCount = 0;
    bw.overflow = 0;

    /* RFC 1950 zlib header */
    int32_t flevel = level <= 1 ? 0 : (level <= 5 ? 1 : (level == 6 ? 2 : 3));
    int32_t cmf = 0x78;
    int32_t flg = flevel << 6;
    int32_t rem = ((cmf << 8) | flg) % 31;
    if (rem != 0) flg += 31 - rem;
    bw.out[bw.outPos++] = (uint8_t)cmf;
    bw.out[bw.outPos++] = (uint8_t)flg;

    if (inLen == 0) {
        PILLOW_DFN(emit_stored_block)(&bw, in, inOff, 0, 1);
    } else if (level <= 0) {
        int32_t pos = inOff;
        int32_t inEnd = inOff + inLen;
        while (pos < inEnd && !bw.overflow) {
            int32_t chunk = inEnd - pos;
            if (chunk > PD_BLOCK_SIZE) chunk = PD_BLOCK_SIZE;
            PILLOW_DFN(emit_stored_block)(&bw, in, pos, chunk, pos + chunk == inEnd);
            pos += chunk;
        }
    } else {
        int32_t cfgNice = level <= 1 ? 16 : (level <= 3 ? 32 : (level <= 5 ? 64 : 128));
        int32_t cfgLazy = level <= 2 ? 0 : (level <= 4 ? 8 : (level <= 6 ? 16 : 32));
        int32_t cfgMaxInsert = level <= 1 ? 8 : (level <= 3 ? 16 : (level <= 5 ? 24 : 32));
        int32_t cfgHash3 = level >= 3 ? 1 : 0;

        int32_t epoch = *epochInOut;
        if (epoch < PD_MAX_DIST + 1 || epoch + inLen + PD_MAX_DIST + 16 >= PD_EPOCH_LIMIT) {
            memset(b4, 0, sizeof(int32_t) * PD_BUCKET4_INTS);
            if (h3 != NULL) memset(h3, 0, sizeof(int32_t) * PD_HASH3_SIZE);
            epoch = PD_MAX_DIST + 1;
        }
        *epochInOut = epoch + inLen + 1;

        int32_t inEnd = inOff + inLen;
        int32_t pos = inOff;
        int32_t refBase = inOff - epoch;

        int32_t llFreq[PD_NUM_LITLEN];
        int32_t dFreq[PD_NUM_DIST];

        while (pos < inEnd && !bw.overflow) {
            int32_t blockStart = pos;
            int32_t limit = blockStart + ((inEnd - blockStart) < PD_BLOCK_SIZE ? (inEnd - blockStart) : PD_BLOCK_SIZE);
            int32_t safeMatchEnd = limit - 8;

            memset(llFreq, 0, sizeof(llFreq));
            memset(dFreq, 0, sizeof(dFreq));
            int32_t tokCount = 0;

            while (pos < limit) {
                if (pos > safeMatchEnd) {
                    int32_t b = in[pos++];
                    tokens[tokCount++] = b;
                    llFreq[b]++;
                    continue;
                }

                int32_t absPos = pos - refBase;
                int32_t minAbs = absPos - PD_MAX_DIST;
                if (minAbs < epoch) minAbs = epoch;

                uint64_t v8 = PILLOW_DFN(load_u64)(in + pos);
                uint32_t v4 = (uint32_t)v8;
                int32_t slot = (int32_t)((v4 * PD_HASH_MULT) >> PD_BUCKET4_SHIFT) << 2;

                int32_t p0 = b4[slot];
                int32_t p1 = b4[slot + 1];
                int32_t p2 = b4[slot + 2];
                int32_t p3 = b4[slot + 3];
                b4[slot] = absPos;
                b4[slot + 1] = p0;
                b4[slot + 2] = p1;
                b4[slot + 3] = p2;

                int32_t bestLen = 0;
                int32_t bestDist = 0;
                int32_t maxLen = (limit - pos) < PD_MAX_MATCH ? (limit - pos) : PD_MAX_MATCH;

                if (p0 >= minAbs) {
                    int32_t r0 = p0 + refBase;
                    uint64_t d0 = PILLOW_DFN(load_u64)(in + r0) ^ v8;
                    if ((uint32_t)d0 == 0u) {
                        bestLen = d0 != 0ULL ? (PILLOW_DFN(ctz64)(d0) >> 3)
                                             : PILLOW_DFN(extend_match)(in, pos, r0, 8, maxLen);
                        bestDist = absPos - p0;
                    }
                    if (p1 >= minAbs && bestLen < cfgNice && bestLen < maxLen) {
                        int32_t r1 = p1 + refBase;
                        uint64_t d1 = PILLOW_DFN(load_u64)(in + r1) ^ v8;
                        if ((uint32_t)d1 == 0u) {
                            int32_t m1 = d1 != 0ULL ? (PILLOW_DFN(ctz64)(d1) >> 3)
                                                    : ((bestLen < 8 || in[r1 + bestLen] == in[pos + bestLen])
                                                       ? PILLOW_DFN(extend_match)(in, pos, r1, 8, maxLen) : 0);
                            if (m1 > bestLen) { bestLen = m1; bestDist = absPos - p1; }
                        }
                        if (p2 >= minAbs && bestLen < cfgNice && bestLen < maxLen) {
                            int32_t r2 = p2 + refBase;
                            uint64_t d2 = PILLOW_DFN(load_u64)(in + r2) ^ v8;
                            if ((uint32_t)d2 == 0u) {
                                int32_t m2 = d2 != 0ULL ? (PILLOW_DFN(ctz64)(d2) >> 3)
                                                        : ((bestLen < 8 || in[r2 + bestLen] == in[pos + bestLen])
                                                           ? PILLOW_DFN(extend_match)(in, pos, r2, 8, maxLen) : 0);
                                if (m2 > bestLen) { bestLen = m2; bestDist = absPos - p2; }
                            }
                            if (p3 >= minAbs && bestLen < cfgNice && bestLen < maxLen) {
                                int32_t r3 = p3 + refBase;
                                uint64_t d3 = PILLOW_DFN(load_u64)(in + r3) ^ v8;
                                if ((uint32_t)d3 == 0u) {
                                    int32_t m3 = d3 != 0ULL ? (PILLOW_DFN(ctz64)(d3) >> 3)
                                                            : ((bestLen < 8 || in[r3 + bestLen] == in[pos + bestLen])
                                                               ? PILLOW_DFN(extend_match)(in, pos, r3, 8, maxLen) : 0);
                                    if (m3 > bestLen) { bestLen = m3; bestDist = absPos - p3; }
                                }
                            }
                        }
                    }
                }

                if (cfgHash3) {
                    int32_t hash3 = (int32_t)(((v4 & 0x00FFFFFFu) * PD_HASH_MULT) >> PD_HASH3_SHIFT);
                    int32_t cur3 = h3[hash3];
                    h3[hash3] = absPos;
                    if (bestLen == 0 || (bestLen == 4 && bestDist > 16384)) {
                        int32_t minAbs3 = absPos - PD_MAX_DIST_3;
                        if (minAbs3 < epoch) minAbs3 = epoch;
                        if (cur3 >= minAbs3) {
                            int32_t idx3 = cur3 + refBase;
                            if (((PILLOW_DFN(load_u32)(in + idx3) ^ v4) & 0x00FFFFFFu) == 0u) {
                                int32_t dist3 = absPos - cur3;
                                if (bestLen == 0 || dist3 < 256) {
                                    bestLen = 3;
                                    bestDist = dist3;
                                }
                            }
                        }
                    }
                }

                if (bestLen < PD_MIN_MATCH) {
                    int32_t b = (int32_t)(v4 & 0xFFu);
                    tokens[tokCount++] = b;
                    llFreq[b]++;
                    pos++;
                    continue;
                }

                /* 1-step lazy match check */
                if (cfgLazy > 0 && bestLen < cfgLazy && pos + 1 <= safeMatchEnd) {
                    int32_t nextPos = pos + 1;
                    int32_t nextAbs = absPos + 1;
                    int32_t nextMinAbs = nextAbs - PD_MAX_DIST;
                    if (nextMinAbs < epoch) nextMinAbs = epoch;
                    uint64_t nv8 = PILLOW_DFN(load_u64)(in + nextPos);
                    uint32_t nv4 = (uint32_t)nv8;
                    int32_t nSlot = (int32_t)((nv4 * PD_HASH_MULT) >> PD_BUCKET4_SHIFT) << 2;
                    int32_t np0 = b4[nSlot], np1 = b4[nSlot + 1], np2 = b4[nSlot + 2], np3 = b4[nSlot + 3];
                    b4[nSlot] = nextAbs; b4[nSlot + 1] = np0; b4[nSlot + 2] = np1; b4[nSlot + 3] = np2;
                    if (cfgHash3) h3[((nv4 & 0x00FFFFFFu) * PD_HASH_MULT) >> PD_HASH3_SHIFT] = nextAbs;

                    int32_t lazyLen = bestLen;
                    int32_t lazyDist = 0;
                    int32_t nextMaxLen = (limit - nextPos) < PD_MAX_MATCH ? (limit - nextPos) : PD_MAX_MATCH;
                    int32_t cand[4] = { np0, np1, np2, np3 };
                    for (int32_t ci = 0; ci < 4; ++ci) {
                        int32_t cp = cand[ci];
                        if (cp < nextMinAbs || lazyLen >= cfgNice || lazyLen >= nextMaxLen) break;
                        int32_t cr = cp + refBase;
                        uint64_t cd = PILLOW_DFN(load_u64)(in + cr) ^ nv8;
                        if ((uint32_t)cd == 0u) {
                            int32_t cm = cd != 0ULL ? (PILLOW_DFN(ctz64)(cd) >> 3)
                                                    : ((lazyLen < 8 || in[cr + lazyLen] == in[nextPos + lazyLen])
                                                       ? PILLOW_DFN(extend_match)(in, nextPos, cr, 8, nextMaxLen) : 0);
                            if (cm > lazyLen) { lazyLen = cm; lazyDist = nextAbs - cp; }
                        }
                    }

                    if (lazyDist != 0 && (lazyLen >= bestLen + 2
                            || (bestLen == 3 && lazyLen >= 4)
                            || (lazyLen == bestLen + 1 && lazyDist < (bestDist << 3)))) {
                        int32_t b = (int32_t)(v4 & 0xFFu);
                        tokens[tokCount++] = b;
                        llFreq[b]++;
                        pos = nextPos;
                        bestLen = lazyLen;
                        bestDist = lazyDist;
                        int32_t endPos = pos + bestLen;
                        PILLOW_DFN(insert_skipped)(in, refBase, pos + 1, endPos, safeMatchEnd, bestLen, cfgMaxInsert, b4, h3, cfgHash3);
                        int32_t eb, ev;
                        llFreq[PILLOW_DFN(len_to_sym)(bestLen, &eb, &ev)]++;
                        dFreq[PILLOW_DFN(dist_to_sym)(bestDist)]++;
                        tokens[tokCount++] = (int32_t)(0x80000000u | ((uint32_t)bestLen << 16) | (uint32_t)bestDist);
                        pos = endPos;
                        continue;
                    }
                    int32_t endPos = pos + bestLen;
                    PILLOW_DFN(insert_skipped)(in, refBase, pos + 2, endPos, safeMatchEnd, bestLen, cfgMaxInsert, b4, h3, cfgHash3);
                    int32_t eb, ev;
                    llFreq[PILLOW_DFN(len_to_sym)(bestLen, &eb, &ev)]++;
                    dFreq[PILLOW_DFN(dist_to_sym)(bestDist)]++;
                    tokens[tokCount++] = (int32_t)(0x80000000u | ((uint32_t)bestLen << 16) | (uint32_t)bestDist);
                    pos = endPos;
                    continue;
                }

                int32_t endPos = pos + bestLen;
                PILLOW_DFN(insert_skipped)(in, refBase, pos + 1, endPos, safeMatchEnd, bestLen, cfgMaxInsert, b4, h3, cfgHash3);
                int32_t eb, ev;
                llFreq[PILLOW_DFN(len_to_sym)(bestLen, &eb, &ev)]++;
                dFreq[PILLOW_DFN(dist_to_sym)(bestDist)]++;
                tokens[tokCount++] = (int32_t)(0x80000000u | ((uint32_t)bestLen << 16) | (uint32_t)bestDist);
                pos = endPos;
            }

            PILLOW_DFN(emit_best_block)(&bw, in, blockStart, pos - blockStart, tokens, tokCount, llFreq, dFreq, pos == inEnd);
        }
    }

    PILLOW_DFN(bw_align)(&bw);
    if (bw.overflow) return -1;

    uint32_t adler = PILLOW_DFN(adler32)(in + inOff, inLen);
    bw.out[bw.outPos++] = (uint8_t)(adler >> 24);
    bw.out[bw.outPos++] = (uint8_t)(adler >> 16);
    bw.out[bw.outPos++] = (uint8_t)(adler >> 8);
    bw.out[bw.outPos++] = (uint8_t)adler;
    return bw.outPos - outOff;
}

#undef PILLOW_DFN
#undef PILLOW_DCAT
#undef PILLOW_DCAT2
