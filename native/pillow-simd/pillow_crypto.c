/*
 * PillowMC Native Hardware AES-128/CFB8 wrapper around upstream Mbed TLS 3.6 LTS (Apache-2.0).
 *
 * Security invariants:
 * - Key schedule expansion and key zeroization are delegated to audited Mbed TLS 3.6 LTS
 *   (mbedtls_aes_setkey_enc, mbedtls_aes_free, mbedtls_platform_zeroize).
 * - Activates ONLY when constant-time hardware AES instructions (x86-64 AES-NI or ARMv8 Crypto CE)
 *   are detected at runtime, avoiding software T-table cache-timing side channels.
 * - Supports both disjoint buffers and exact in-place (in == out) encryption/decryption.
 */
#include "pillow_simd.h"
#include "mbedtls/aes.h"
#include "mbedtls/platform_util.h"
#include "aesni.h"
#include "aesce.h"

#include <stdlib.h>
#include <string.h>

#if defined(__x86_64__) || defined(_M_X64)
#  include <wmmintrin.h>
#  include <emmintrin.h>
#elif defined(__aarch64__) || defined(_M_ARM64)
#  include <arm_neon.h>
#endif

typedef struct {
    mbedtls_aes_context aes;
    uint8_t iv[16];
} pillow_aes128_ctx_t;

PILLOW_API int32_t pillow_aes_hw_available(void) {
#if defined(MBEDTLS_AESNI_C) && defined(MBEDTLS_AESNI_HAVE_CODE)
    return mbedtls_aesni_has_support(MBEDTLS_AESNI_AES) ? 1 : 0;
#elif defined(MBEDTLS_AESCE_C) && defined(MBEDTLS_AESCE_HAVE_CODE)
    return MBEDTLS_AESCE_HAS_SUPPORT() ? 1 : 0;
#else
    return 0;
#endif
}

PILLOW_API void *pillow_aes128_cfb8_alloc(const uint8_t *key16, const uint8_t *iv16) {
    if (!pillow_aes_hw_available() || key16 == NULL || iv16 == NULL) {
        return NULL;
    }
    pillow_aes128_ctx_t *ctx = (pillow_aes128_ctx_t *)calloc(1, sizeof(pillow_aes128_ctx_t));
    if (ctx == NULL) {
        return NULL;
    }
    mbedtls_aes_init(&ctx->aes);
    if (mbedtls_aes_setkey_enc(&ctx->aes, key16, 128) != 0) {
        mbedtls_aes_free(&ctx->aes);
        mbedtls_platform_zeroize(ctx, sizeof(*ctx));
        free(ctx);
        return NULL;
    }
    memcpy(ctx->iv, iv16, 16);
    return ctx;
}

#if defined(MBEDTLS_AESNI_C) && defined(MBEDTLS_AESNI_HAVE_CODE)

__attribute__((target("aes,sse2")))
static void aesni_cfb8_encrypt(const uint32_t *rk_ptr, uint8_t iv[16], const uint8_t *in, uint8_t *out, int32_t len) {
    const __m128i *rk = (const __m128i *)rk_ptr;
    const __m128i k0  = _mm_loadu_si128(rk + 0);
    const __m128i k1  = _mm_loadu_si128(rk + 1);
    const __m128i k2  = _mm_loadu_si128(rk + 2);
    const __m128i k3  = _mm_loadu_si128(rk + 3);
    const __m128i k4  = _mm_loadu_si128(rk + 4);
    const __m128i k5  = _mm_loadu_si128(rk + 5);
    const __m128i k6  = _mm_loadu_si128(rk + 6);
    const __m128i k7  = _mm_loadu_si128(rk + 7);
    const __m128i k8  = _mm_loadu_si128(rk + 8);
    const __m128i k9  = _mm_loadu_si128(rk + 9);
    const __m128i k10 = _mm_loadu_si128(rk + 10);

    __m128i state = _mm_loadu_si128((const __m128i *)iv);
    for (int32_t i = 0; i < len; ++i) {
        __m128i b = _mm_xor_si128(state, k0);
        b = _mm_aesenc_si128(b, k1);
        b = _mm_aesenc_si128(b, k2);
        b = _mm_aesenc_si128(b, k3);
        b = _mm_aesenc_si128(b, k4);
        b = _mm_aesenc_si128(b, k5);
        b = _mm_aesenc_si128(b, k6);
        b = _mm_aesenc_si128(b, k7);
        b = _mm_aesenc_si128(b, k8);
        b = _mm_aesenc_si128(b, k9);
        b = _mm_aesenclast_si128(b, k10);

        uint8_t c = (uint8_t)(_mm_cvtsi128_si32(b) ^ in[i]);
        out[i] = c;
        /* Shift IV left by 1 byte (towards byte 0) and insert ciphertext byte at byte 15 */
        state = _mm_or_si128(_mm_srli_si128(state, 1), _mm_slli_si128(_mm_cvtsi32_si128((int)c), 15));
    }
    _mm_storeu_si128((__m128i *)iv, state);
}

__attribute__((target("aes,sse2")))
static void aesni_cfb8_decrypt(const uint32_t *rk_ptr, uint8_t iv[16], const uint8_t *in, uint8_t *out, int32_t len) {
    const __m128i *rk = (const __m128i *)rk_ptr;
    const __m128i k0  = _mm_loadu_si128(rk + 0);
    const __m128i k1  = _mm_loadu_si128(rk + 1);
    const __m128i k2  = _mm_loadu_si128(rk + 2);
    const __m128i k3  = _mm_loadu_si128(rk + 3);
    const __m128i k4  = _mm_loadu_si128(rk + 4);
    const __m128i k5  = _mm_loadu_si128(rk + 5);
    const __m128i k6  = _mm_loadu_si128(rk + 6);
    const __m128i k7  = _mm_loadu_si128(rk + 7);
    const __m128i k8  = _mm_loadu_si128(rk + 8);
    const __m128i k9  = _mm_loadu_si128(rk + 9);
    const __m128i k10 = _mm_loadu_si128(rk + 10);

    /* 4-way parallel AES-NI CFB8 decryption: all input ciphertext bytes are known ahead of time */
    uint8_t win[20];
    memcpy(win, iv, 16);
    int32_t i = 0;
    for (; i + 4 <= len; i += 4) {
        uint8_t c0 = in[i + 0];
        uint8_t c1 = in[i + 1];
        uint8_t c2 = in[i + 2];
        uint8_t c3 = in[i + 3];
        win[16] = c0;
        win[17] = c1;
        win[18] = c2;
        win[19] = c3;

        __m128i b0 = _mm_xor_si128(_mm_loadu_si128((const __m128i *)(win + 0)), k0);
        __m128i b1 = _mm_xor_si128(_mm_loadu_si128((const __m128i *)(win + 1)), k0);
        __m128i b2 = _mm_xor_si128(_mm_loadu_si128((const __m128i *)(win + 2)), k0);
        __m128i b3 = _mm_xor_si128(_mm_loadu_si128((const __m128i *)(win + 3)), k0);

        #define AESNI_R4(K) do { \
            b0 = _mm_aesenc_si128(b0, (K)); \
            b1 = _mm_aesenc_si128(b1, (K)); \
            b2 = _mm_aesenc_si128(b2, (K)); \
            b3 = _mm_aesenc_si128(b3, (K)); \
        } while (0)
        AESNI_R4(k1); AESNI_R4(k2); AESNI_R4(k3);
        AESNI_R4(k4); AESNI_R4(k5); AESNI_R4(k6);
        AESNI_R4(k7); AESNI_R4(k8); AESNI_R4(k9);
        #undef AESNI_R4

        b0 = _mm_aesenclast_si128(b0, k10);
        b1 = _mm_aesenclast_si128(b1, k10);
        b2 = _mm_aesenclast_si128(b2, k10);
        b3 = _mm_aesenclast_si128(b3, k10);

        out[i + 0] = (uint8_t)(_mm_cvtsi128_si32(b0) ^ c0);
        out[i + 1] = (uint8_t)(_mm_cvtsi128_si32(b1) ^ c1);
        out[i + 2] = (uint8_t)(_mm_cvtsi128_si32(b2) ^ c2);
        out[i + 3] = (uint8_t)(_mm_cvtsi128_si32(b3) ^ c3);

        /* Advance sliding window by 4 bytes */
        _mm_storeu_si128((__m128i *)win, _mm_loadu_si128((const __m128i *)(win + 4)));
    }
    __m128i state = _mm_loadu_si128((const __m128i *)win);
    for (; i < len; ++i) {
        __m128i b = _mm_xor_si128(state, k0);
        b = _mm_aesenc_si128(b, k1);
        b = _mm_aesenc_si128(b, k2);
        b = _mm_aesenc_si128(b, k3);
        b = _mm_aesenc_si128(b, k4);
        b = _mm_aesenc_si128(b, k5);
        b = _mm_aesenc_si128(b, k6);
        b = _mm_aesenc_si128(b, k7);
        b = _mm_aesenc_si128(b, k8);
        b = _mm_aesenc_si128(b, k9);
        b = _mm_aesenclast_si128(b, k10);

        uint8_t c = in[i];
        out[i] = (uint8_t)(_mm_cvtsi128_si32(b) ^ c);
        state = _mm_or_si128(_mm_srli_si128(state, 1), _mm_slli_si128(_mm_cvtsi32_si128((int)c), 15));
    }
    _mm_storeu_si128((__m128i *)iv, state);
}

#elif defined(MBEDTLS_AESCE_C) && defined(MBEDTLS_AESCE_HAVE_CODE)

__attribute__((target("aes")))
static void aesce_cfb8_encrypt(const uint32_t *rk_ptr, uint8_t iv[16], const uint8_t *in, uint8_t *out, int32_t len) {
    const uint8_t *rk = (const uint8_t *)rk_ptr;
    const uint8x16_t k0  = vld1q_u8(rk + 0);
    const uint8x16_t k1  = vld1q_u8(rk + 16);
    const uint8x16_t k2  = vld1q_u8(rk + 32);
    const uint8x16_t k3  = vld1q_u8(rk + 48);
    const uint8x16_t k4  = vld1q_u8(rk + 64);
    const uint8x16_t k5  = vld1q_u8(rk + 80);
    const uint8x16_t k6  = vld1q_u8(rk + 96);
    const uint8x16_t k7  = vld1q_u8(rk + 112);
    const uint8x16_t k8  = vld1q_u8(rk + 128);
    const uint8x16_t k9  = vld1q_u8(rk + 144);
    const uint8x16_t k10 = vld1q_u8(rk + 160);

    uint8x16_t state = vld1q_u8(iv);
    for (int32_t i = 0; i < len; ++i) {
        uint8x16_t b = state;
        b = vaesmcq_u8(vaeseq_u8(b, k0));
        b = vaesmcq_u8(vaeseq_u8(b, k1));
        b = vaesmcq_u8(vaeseq_u8(b, k2));
        b = vaesmcq_u8(vaeseq_u8(b, k3));
        b = vaesmcq_u8(vaeseq_u8(b, k4));
        b = vaesmcq_u8(vaeseq_u8(b, k5));
        b = vaesmcq_u8(vaeseq_u8(b, k6));
        b = vaesmcq_u8(vaeseq_u8(b, k7));
        b = vaesmcq_u8(vaeseq_u8(b, k8));
        b = veorq_u8(vaeseq_u8(b, k9), k10);

        uint8_t c = (uint8_t)(vgetq_lane_u8(b, 0) ^ in[i]);
        out[i] = c;
        state = vextq_u8(state, vdupq_n_u8(c), 1);
    }
    vst1q_u8(iv, state);
}

__attribute__((target("aes")))
static void aesce_cfb8_decrypt(const uint32_t *rk_ptr, uint8_t iv[16], const uint8_t *in, uint8_t *out, int32_t len) {
    const uint8_t *rk = (const uint8_t *)rk_ptr;
    const uint8x16_t k0  = vld1q_u8(rk + 0);
    const uint8x16_t k1  = vld1q_u8(rk + 16);
    const uint8x16_t k2  = vld1q_u8(rk + 32);
    const uint8x16_t k3  = vld1q_u8(rk + 48);
    const uint8x16_t k4  = vld1q_u8(rk + 64);
    const uint8x16_t k5  = vld1q_u8(rk + 80);
    const uint8x16_t k6  = vld1q_u8(rk + 96);
    const uint8x16_t k7  = vld1q_u8(rk + 112);
    const uint8x16_t k8  = vld1q_u8(rk + 128);
    const uint8x16_t k9  = vld1q_u8(rk + 144);
    const uint8x16_t k10 = vld1q_u8(rk + 160);

    uint8_t win[20];
    memcpy(win, iv, 16);
    int32_t i = 0;
    for (; i + 4 <= len; i += 4) {
        uint8_t c0 = in[i + 0];
        uint8_t c1 = in[i + 1];
        uint8_t c2 = in[i + 2];
        uint8_t c3 = in[i + 3];
        win[16] = c0;
        win[17] = c1;
        win[18] = c2;
        win[19] = c3;

        uint8x16_t b0 = vld1q_u8(win + 0);
        uint8x16_t b1 = vld1q_u8(win + 1);
        uint8x16_t b2 = vld1q_u8(win + 2);
        uint8x16_t b3 = vld1q_u8(win + 3);

        #define AESCE_R4(K) do { \
            b0 = vaesmcq_u8(vaeseq_u8(b0, (K))); \
            b1 = vaesmcq_u8(vaeseq_u8(b1, (K))); \
            b2 = vaesmcq_u8(vaeseq_u8(b2, (K))); \
            b3 = vaesmcq_u8(vaeseq_u8(b3, (K))); \
        } while (0)
        AESCE_R4(k0); AESCE_R4(k1); AESCE_R4(k2);
        AESCE_R4(k3); AESCE_R4(k4); AESCE_R4(k5);
        AESCE_R4(k6); AESCE_R4(k7); AESCE_R4(k8);
        #undef AESCE_R4

        b0 = veorq_u8(vaeseq_u8(b0, k9), k10);
        b1 = veorq_u8(vaeseq_u8(b1, k9), k10);
        b2 = veorq_u8(vaeseq_u8(b2, k9), k10);
        b3 = veorq_u8(vaeseq_u8(b3, k9), k10);

        out[i + 0] = (uint8_t)(vgetq_lane_u8(b0, 0) ^ c0);
        out[i + 1] = (uint8_t)(vgetq_lane_u8(b1, 0) ^ c1);
        out[i + 2] = (uint8_t)(vgetq_lane_u8(b2, 0) ^ c2);
        out[i + 3] = (uint8_t)(vgetq_lane_u8(b3, 0) ^ c3);

        vst1q_u8(win, vld1q_u8(win + 4));
    }
    uint8x16_t state = vld1q_u8(win);
    for (; i < len; ++i) {
        uint8x16_t b = state;
        b = vaesmcq_u8(vaeseq_u8(b, k0));
        b = vaesmcq_u8(vaeseq_u8(b, k1));
        b = vaesmcq_u8(vaeseq_u8(b, k2));
        b = vaesmcq_u8(vaeseq_u8(b, k3));
        b = vaesmcq_u8(vaeseq_u8(b, k4));
        b = vaesmcq_u8(vaeseq_u8(b, k5));
        b = vaesmcq_u8(vaeseq_u8(b, k6));
        b = vaesmcq_u8(vaeseq_u8(b, k7));
        b = vaesmcq_u8(vaeseq_u8(b, k8));
        b = veorq_u8(vaeseq_u8(b, k9), k10);

        uint8_t c = in[i];
        out[i] = (uint8_t)(vgetq_lane_u8(b, 0) ^ c);
        state = vextq_u8(state, vdupq_n_u8(c), 1);
    }
    vst1q_u8(iv, state);
}

#endif

PILLOW_API int32_t pillow_aes128_cfb8_crypt(
        void *handle, int32_t encrypt, const uint8_t *in, uint8_t *out, int32_t len) {
    if (handle == NULL || len < 0) {
        return -1;
    }
    if (len == 0) {
        return 0;
    }
    if (in == NULL || out == NULL) {
        return -1;
    }
    pillow_aes128_ctx_t *ctx = (pillow_aes128_ctx_t *)handle;
#if defined(MBEDTLS_AESNI_C) && defined(MBEDTLS_AESNI_HAVE_CODE)
    if (ctx->aes.MBEDTLS_PRIVATE(nr) == 10 && mbedtls_aesni_has_support(MBEDTLS_AESNI_AES)) {
        const uint32_t *rk = ctx->aes.MBEDTLS_PRIVATE(buf) + ctx->aes.MBEDTLS_PRIVATE(rk_offset);
        if (encrypt) {
            aesni_cfb8_encrypt(rk, ctx->iv, in, out, len);
        } else {
            aesni_cfb8_decrypt(rk, ctx->iv, in, out, len);
        }
        return 0;
    }
#elif defined(MBEDTLS_AESCE_C) && defined(MBEDTLS_AESCE_HAVE_CODE)
    if (ctx->aes.MBEDTLS_PRIVATE(nr) == 10 && MBEDTLS_AESCE_HAS_SUPPORT()) {
        const uint32_t *rk = ctx->aes.MBEDTLS_PRIVATE(buf) + ctx->aes.MBEDTLS_PRIVATE(rk_offset);
        if (encrypt) {
            aesce_cfb8_encrypt(rk, ctx->iv, in, out, len);
        } else {
            aesce_cfb8_decrypt(rk, ctx->iv, in, out, len);
        }
        return 0;
    }
#endif
    int mode = encrypt ? MBEDTLS_AES_ENCRYPT : MBEDTLS_AES_DECRYPT;
    return mbedtls_aes_crypt_cfb8(&ctx->aes, mode, (size_t)len, ctx->iv, in, out) == 0 ? 0 : -1;
}

PILLOW_API void pillow_aes128_cfb8_free(void *handle) {
    if (handle == NULL) {
        return;
    }
    pillow_aes128_ctx_t *ctx = (pillow_aes128_ctx_t *)handle;
    mbedtls_aes_free(&ctx->aes);
    mbedtls_platform_zeroize(ctx, sizeof(*ctx));
    free(ctx);
}
