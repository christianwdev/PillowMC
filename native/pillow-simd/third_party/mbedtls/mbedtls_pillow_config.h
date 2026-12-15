/*
 * Minimal Mbed TLS 3.6 LTS configuration for PillowMC.
 * Enables ONLY hardware-accelerated AES-128/CFB8 and compiler-barrier-proof zeroization.
 */
#ifndef MBEDTLS_PILLOW_CONFIG_H
#define MBEDTLS_PILLOW_CONFIG_H

#define MBEDTLS_PLATFORM_C
#define MBEDTLS_AES_C
#define MBEDTLS_CIPHER_MODE_CFB
#define MBEDTLS_AES_FEWER_TABLES
#define MBEDTLS_HAVE_ASM

#if defined(__x86_64__) || defined(_M_X64)
#  define MBEDTLS_AESNI_C
#endif

#if defined(__aarch64__) || defined(_M_ARM64)
#  define MBEDTLS_AESCE_C
#endif

#endif /* MBEDTLS_PILLOW_CONFIG_H */
