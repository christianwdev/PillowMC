/*
 * PillowMC Native SIMD Dispatcher (x86-64 runtime AVX-512/AVX2/SSE2 CPUID + ARM64 NEON).
 *
 * Separate translation units compile AVX-512 vs AVX2 vs SSE2 on x86-64 so baseline CPUs
 * never execute unsupported vector instructions.
 */
#include "pillow_simd.h"

#if defined(__x86_64__) || defined(_M_X64)

#include <cpuid.h>

#define PILLOW_DECL_ARCH(sfx) \
extern void pillow_perlin_volume_3d_##sfx( \
        float*, const int32_t*, const float*, const float*, const float*, \
        const int32_t*, const int32_t*, const float*, const float*, \
        const int32_t*, const float*, const float*, const float*, const float*, \
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, int32_t, float, int32_t); \
extern void pillow_smeared_masked_##sfx( \
        float*, const int32_t*, const float*, const float*, const float*, \
        const int32_t*, const int32_t*, const float*, const float*, \
        const int32_t*, const float*, const float*, const int32_t*, const float*, const float*, \
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, float, int32_t); \
extern void pillow_perlin_shifted_y0_##sfx( \
        const double*, const double*, float*, int32_t, double, float, double, double, float, \
        const int32_t*, const int32_t*, const float*); \
extern void pillow_range_choice_blend_const_##sfx( \
        const float*, float*, int32_t, float, float, float); \
extern void pillow_trilinear_interp_4x8x4_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern void pillow_trilinear_interp_4x8x4_clipped_y_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern void pillow_bitstorage_unpack_4_##sfx( \
        const int64_t*, int32_t*, int32_t); \
extern void pillow_upscale_trilinear_4x8x4_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern void pillow_upscale_trilinear_4x8x4_unaligned_y_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern void pillow_upscale_trilinear_4x8x4_squeeze_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, float); \
extern void pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, float); \
extern void pillow_upscale_bilinear_2d_4x4_##sfx( \
        const float*, float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern void pillow_unary_squeeze_##sfx( \
        float*, int32_t, int32_t, float); \
extern void pillow_noise_stack_volume_##sfx( \
        float*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, double, double, float, int32_t, int32_t); \
extern void pillow_noise_stack_volume_masked_##sfx( \
        float*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, double, double, float, const int32_t*, const int32_t*, int32_t, int32_t); \
extern int32_t pillow_lerp_smeared_stacks_##sfx( \
        float*, const void*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, double, double, float, int32_t); \
extern void pillow_noise_stack_shifted_y0_##sfx( \
        const double*, const double*, float*, int32_t, const void*); \
extern int32_t pillow_eval_264_aquifer_chunk_##sfx( \
        const float*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int64_t, int64_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t*, int32_t*, int32_t*, int32_t*, int8_t*, \
        const int32_t*, int32_t, int32_t, int32_t, int32_t, \
        const void*, double, double, \
        const void*, const void*, const void*, const void*, const void*, \
        const double*, int32_t, int32_t, int32_t, int32_t, \
        int32_t*, uint8_t*, uint8_t*, int32_t*, int32_t*); \
extern int32_t pillow_fill_264_biomes_##sfx( \
        const int32_t*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int64_t, int32_t, int32_t, int32_t*, int32_t*, uint64_t*); \
extern void pillow_density_minmax_##sfx( \
        float*, const float*, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern void pillow_density_lerp_##sfx( \
        float*, const float*, const float*, int32_t, int32_t, int32_t, int32_t, int32_t, float); \
extern void pillow_range_choice_blend_shrunk_##sfx( \
        const float*, const float*, float*, int32_t, int32_t, int32_t, int32_t, float, float, int32_t); \
extern void pillow_range_scan_y_##sfx( \
        const float*, int32_t, int32_t, float, float, int32_t*); \
extern int32_t pillow_ore_stamp_columns_264_clipped_##sfx( \
        double*, int32_t, double, double, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t*, int32_t*, int32_t*); \
extern int32_t pillow_fill_sub_section_264_##sfx( \
        uint16_t*, const uint8_t*, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, const double*, \
        int64_t, int64_t, int32_t, int32_t, \
        int32_t, const float*, const uint8_t*, const double*, const double*, const uint16_t*, \
        int32_t*, int32_t*, int32_t*); \
extern void pillow_normal_noise_y_slice_d_##sfx( \
        double*, const void*, double, double, int32_t, int32_t, int32_t, double); \
extern void pillow_blended_noise_y_slice_d_##sfx( \
        double*, const void*, int32_t, int32_t, int32_t, int32_t, int32_t); \
extern int32_t pillow_light_bfs_drain_v2_##sfx( \
        int32_t*, int32_t, int32_t*, uint8_t*, int32_t, int32_t*, uint8_t*, int32_t*, \
        const int32_t*, const uint8_t*, const int32_t*, const uint16_t*, int32_t, \
        const uint8_t*, const uint8_t*, const uint16_t*, int32_t, int32_t, int32_t, int32_t, int32_t, const int32_t*); \
extern int32_t pillow_light_spread_bits_##sfx( \
        const int32_t*, int32_t*, uint8_t*, int32_t, int32_t*, uint8_t*, int32_t*, const int32_t*, \
        const uint8_t*, const int32_t*, const uint16_t*, int32_t, const uint8_t*, const uint8_t*, const uint16_t*, \
        int32_t, int32_t, int32_t, const int32_t*, uint64_t*, int64_t); \
extern int32_t pillow_light_sky_self_sources_##sfx( \
        const int32_t*, const int32_t*, const int32_t*, const int32_t*, const int32_t*, \
        int32_t, int32_t, int32_t, const uint16_t*, const uint8_t*, const uint8_t*, int32_t, \
        uint8_t*, int32_t, int32_t*, int32_t, int32_t, int32_t*); \
extern int32_t pillow_lz4_compress_framed_##sfx( \
        const uint8_t*, int32_t, uint8_t*, int32_t, int32_t); \
extern int32_t pillow_ore_place_columns_264_##sfx( \
        const int32_t*, const int32_t*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        uint16_t*, uint16_t*, uint16_t*, uint16_t*, uint16_t*, uint16_t*, uint16_t*, uint16_t*, \
        const int32_t*, const int8_t*, const uint16_t*, const uint16_t*, const uint8_t*, int32_t, \
        float, int64_t*, const uint8_t*, uint8_t*, int32_t*, int32_t*); \
extern int32_t pillow_carve_cave_branch_##sfx( \
        const double*, const int32_t*, int32_t, int32_t, int32_t, float, double, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        uint64_t*, int32_t, uint64_t*, int32_t*, int32_t*); \
extern int32_t pillow_apply_carving_overlay_264_##sfx( \
        uint16_t*, const uint8_t*, int32_t, const uint8_t*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        const uint64_t*, int32_t, const uint64_t*, const int32_t*, int32_t, int32_t, int32_t, int32_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int64_t, int64_t, \
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, \
        int32_t*, int32_t*, int32_t*, int32_t*, int8_t*, \
        const int32_t*, int32_t, int32_t, int32_t, int32_t, \
        const void*, double, double, const void*, const void*, const void*, const void*, const void*, \
        const double*, int32_t, int32_t, int32_t*, int32_t*);

PILLOW_DECL_ARCH(avx512)
PILLOW_DECL_ARCH(avx2)
PILLOW_DECL_ARCH(sse2)
#undef PILLOW_DECL_ARCH

static int32_t detect_x86_isa(void) {
    int32_t mask = PILLOW_ISA_SSE2;
    unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
    if (!__get_cpuid(1, &eax, &ebx, &ecx, &edx)) return mask;
    /* OSXSAVE (bit 27) and AVX (bit 28) */
    if ((ecx & ((1u << 27) | (1u << 28))) != ((1u << 27) | (1u << 28))) return mask;
    unsigned int xcr0_lo = 0, xcr0_hi = 0;
    __asm__ __volatile__("xgetbv" : "=a"(xcr0_lo), "=d"(xcr0_hi) : "c"(0));
    if ((xcr0_lo & 6u) != 6u) return mask;
    if (!__get_cpuid_count(7, 0, &eax, &ebx, &ecx, &edx)) return mask;
    if ((ebx & (1u << 5)) != 0u) {
        mask |= PILLOW_ISA_AVX2;
        /* AVX-512F (16), DQ (17), BW (30), VL (31) + XCR0 OPMASK/ZMM_Hi256/Hi16_ZMM (0xE6) */
        const unsigned int req512 = (1u << 16) | (1u << 17) | (1u << 30) | (1u << 31);
        if ((xcr0_lo & 0xE6u) == 0xE6u && (ebx & req512) == req512) {
            mask |= PILLOW_ISA_AVX512;
        }
    }
    return mask;
}

static int32_t g_isa_mask = 0;

static inline int32_t x86_isa_mask(void) {
    int32_t v = __atomic_load_n(&g_isa_mask, __ATOMIC_RELAXED);
    if (v == 0) {
        v = detect_x86_isa();
        __atomic_store_n(&g_isa_mask, v, __ATOMIC_RELAXED);
    }
    return v;
}

#define PILLOW_DISPATCH_VOID(fn, ...) do { \
    int32_t _isa = x86_isa_mask(); \
    if ((_isa & PILLOW_ISA_AVX512) != 0) { \
        fn##_avx512(__VA_ARGS__); \
    } else if ((_isa & PILLOW_ISA_AVX2) != 0) { \
        fn##_avx2(__VA_ARGS__); \
    } else { \
        fn##_sse2(__VA_ARGS__); \
    } \
} while (0)

#define PILLOW_DISPATCH_RET(fn, ...) do { \
    int32_t _isa = x86_isa_mask(); \
    if ((_isa & PILLOW_ISA_AVX512) != 0) { \
        return fn##_avx512(__VA_ARGS__); \
    } else if ((_isa & PILLOW_ISA_AVX2) != 0) { \
        return fn##_avx2(__VA_ARGS__); \
    } else { \
        return fn##_sse2(__VA_ARGS__); \
    } \
} while (0)

PILLOW_API int32_t pillow_simd_info(void) {
    return x86_isa_mask();
}

PILLOW_API void pillow_perlin_volume_3d(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const float *yFrac, const float *ySmooth,
        const int32_t *runYFloor, const int32_t *runEnd, int32_t sizeX, int32_t sizeY, int32_t sizeZ, int32_t runCount, float amplitude, int32_t xOuter) {
    PILLOW_DISPATCH_VOID(pillow_perlin_volume_3d,
            raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd, sizeX, sizeY, sizeZ, runCount, amplitude, xOuter);
}

PILLOW_API void pillow_smeared_masked(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const int32_t *yFloorArr, const float *yFudged, const float *ySmooth,
        const int32_t *colActiveCount, const int32_t *colActiveY, int32_t sizeX, int32_t sizeY, int32_t sizeZ, float amplitude, int32_t xOuter) {
    PILLOW_DISPATCH_VOID(pillow_smeared_masked,
            raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, colActiveCount, colActiveY, sizeX, sizeY, sizeZ, amplitude, xOuter);
}

PILLOW_API void pillow_perlin_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, double freq, float amp,
        double offsetX, double offsetZ, float y0Smooth, const int32_t *p0, const int32_t *p1, const float *g4) {
    PILLOW_DISPATCH_VOID(pillow_perlin_shifted_y0,
            xs, zs, out, count, freq, amp, offsetX, offsetZ, y0Smooth, p0, p1, g4);
}

PILLOW_API void pillow_range_choice_blend_const(
        const float *in, float *out, int32_t count, float minInc, float maxExc, float inConst) {
    PILLOW_DISPATCH_VOID(pillow_range_choice_blend_const, in, out, count, minInc, maxExc, inConst);
}

PILLOW_API void pillow_trilinear_interp_4x8x4(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    PILLOW_DISPATCH_VOID(pillow_trilinear_interp_4x8x4, cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
}

PILLOW_API void pillow_trilinear_interp_4x8x4_clipped_y(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    PILLOW_DISPATCH_VOID(pillow_trilinear_interp_4x8x4_clipped_y, cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
}

PILLOW_API void pillow_bitstorage_unpack_4(const int64_t *raw, int32_t *out, int32_t wordCount) {
    PILLOW_DISPATCH_VOID(pillow_bitstorage_unpack_4, raw, out, wordCount);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    PILLOW_DISPATCH_VOID(pillow_upscale_trilinear_4x8x4, in, out, cxCount, cyCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t minCellOutY, int32_t outSizeY,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    PILLOW_DISPATCH_VOID(pillow_upscale_trilinear_4x8x4_unaligned_y, in, out, cxCount, cyCount, czCount,
            minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_squeeze(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ,
        int32_t hasMul, float mul) {
    PILLOW_DISPATCH_VOID(pillow_upscale_trilinear_4x8x4_squeeze, in, out, cxCount, cyCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ, hasMul, mul);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t minCellOutY, int32_t outSizeY,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ,
        int32_t hasMul, float mul) {
    PILLOW_DISPATCH_VOID(pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze, in, out, cxCount, cyCount, czCount,
            minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ, hasMul, mul);
}

PILLOW_API void pillow_upscale_bilinear_2d_4x4(
        const float *in, float *out,
        int32_t cxCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    PILLOW_DISPATCH_VOID(pillow_upscale_bilinear_2d_4x4, in, out, cxCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_unary_squeeze(float *buf, int32_t count, int32_t hasMul, float mul) {
    PILLOW_DISPATCH_VOID(pillow_unary_squeeze, buf, count, hasMul, mul);
}

PILLOW_API void pillow_noise_stack_volume(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter, int32_t zeroFirst) {
    PILLOW_DISPATCH_VOID(pillow_noise_stack_volume, raw, stackDesc, minBX, stepBX, sizeX,
            minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude, xOuter, zeroFirst);
}

PILLOW_API void pillow_noise_stack_volume_masked(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t xOuter, int32_t zeroFirst) {
    PILLOW_DISPATCH_VOID(pillow_noise_stack_volume_masked, raw, stackDesc, minBX, stepBX, sizeX,
            minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude,
            colActiveCount, colActiveY, xOuter, zeroFirst);
}

PILLOW_API int32_t pillow_lerp_smeared_stacks(
        float *alphaOut, const void *firstDesc, const void *secondDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter) {
    PILLOW_DISPATCH_RET(pillow_lerp_smeared_stacks, alphaOut, firstDesc, secondDesc,
            minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
            xzScale, yScale, amplitude, xOuter);
}

PILLOW_API void pillow_noise_stack_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, const void *stackDesc) {
    PILLOW_DISPATCH_VOID(pillow_noise_stack_shifted_y0, xs, zs, out, count, stackDesc);
}

PILLOW_API int32_t pillow_eval_264_aquifer_chunk(
        const float *raw, int32_t sizeY,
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
        const void *barrierStack, double barrierXzScale, double barrierYScale,
        const void *floodedStack, const void *spreadStack, const void *lavaStack,
        const void *shiftStack, const void *erosionStack,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t minSecY, int32_t secCount,
        int32_t *outColumnMaxYs, uint8_t *outBlocks, uint8_t *outColHasFluids,
        int32_t *outSectionSolidCounts, int32_t *cursorState) {
    PILLOW_DISPATCH_RET(pillow_eval_264_aquifer_chunk,
            raw, sizeY, minBlockX, minBlockY, minBlockZ, airAboveY, skipSamplingAboveY,
            lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind,
            rngSeedLo, rngSeedHi, minGridX, minGridY, minGridZ,
            gridSizeX, gridSizeY, gridSizeZ,
            aquiferLocX, aquiferLocY, aquiferLocZ, aquiferFluidLevel, aquiferFluidKind,
            surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ,
            barrierStack, barrierXzScale, barrierYScale,
            floodedStack, spreadStack, lavaStack, shiftStack, erosionStack,
            fluidScales8, wayBelowMinY, exclMode, minSecY, secCount,
            outColumnMaxYs, outBlocks, outColHasFluids, outSectionSolidCounts, cursorState);
}

PILLOW_API int32_t pillow_fill_264_biomes(
        const int32_t *cellBiomeIdx,
        int32_t minQuartX, int32_t secMinQuartY, int32_t minQuartZ,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int64_t fiddleSeed, int32_t origBits, int32_t initialBiomeIdx,
        int32_t *outPaletteOrder, int32_t *outPaletteSize, uint64_t *outRawLongs) {
    PILLOW_DISPATCH_RET(pillow_fill_264_biomes,
            cellBiomeIdx, minQuartX, secMinQuartY, minQuartZ,
            minBlockX, minBlockY, minBlockZ, fiddleSeed, origBits, initialBiomeIdx,
            outPaletteOrder, outPaletteSize, outRawLongs);
}

PILLOW_API void pillow_density_minmax(
        float *out, const float *rhs, int32_t columns, int32_t sizeY, int32_t y0, int32_t subSizeY, int32_t isMax) {
    PILLOW_DISPATCH_VOID(pillow_density_minmax, out, rhs, columns, sizeY, y0, subSizeY, isMax);
}

PILLOW_API void pillow_density_lerp(
        float *out, const float *b1, const float *b2,
        int32_t columns, int32_t sizeY, int32_t y0, int32_t subSizeY, int32_t mode, float constVal) {
    PILLOW_DISPATCH_VOID(pillow_density_lerp, out, b1, b2, columns, sizeY, y0, subSizeY, mode, constVal);
}

PILLOW_API void pillow_range_choice_blend_shrunk(
        const float *in, const float *subVals, float *out,
        int32_t columns, int32_t sizeY, int32_t y0, int32_t subSizeY,
        float minInc, float maxExc, int32_t writeWhenInRange) {
    PILLOW_DISPATCH_VOID(pillow_range_choice_blend_shrunk,
            in, subVals, out, columns, sizeY, y0, subSizeY, minInc, maxExc, writeWhenInRange);
}

PILLOW_API void pillow_range_scan_y(
        const float *in, int32_t columns, int32_t sizeY, float minInc, float maxExc, int32_t *out4) {
    PILLOW_DISPATCH_VOID(pillow_range_scan_y, in, columns, sizeY, minInc, maxExc, out4);
}

PILLOW_API int32_t pillow_ore_stamp_columns_264_clipped(
        double *coords, int32_t oreSize, double maxRadius, double distPerStep,
        int32_t minWorldY, int32_t maxWorldY,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t clipMinX, int32_t clipMaxX, int32_t clipMinZ, int32_t clipMaxZ,
        int32_t *minYCol, int32_t *maxYCol, int32_t *outBounds11) {
    PILLOW_DISPATCH_RET(pillow_ore_stamp_columns_264_clipped,
            coords, oreSize, maxRadius, distPerStep, minWorldY, maxWorldY,
            xStart, zStart, sizeXZ, clipMinX, clipMaxX, clipMinZ, clipMaxZ,
            minYCol, maxYCol, outBounds11);
}

PILLOW_API int32_t pillow_fill_sub_section_264(
        uint16_t *flat, const uint8_t *nativeBlocks,
        int32_t nativeSizeY, int32_t secRelY, int32_t fbSid, int32_t waterSid,
        int32_t hasGrad, int32_t gradSid, int32_t gradBeforeBands,
        int32_t secBot, int32_t trueY, int32_t falseY, const double *gradProbs16,
        int64_t rngSeedLo, int64_t rngSeedHi, int32_t chunkMinX, int32_t chunkMinZ,
        int32_t bandCount, const float *bandNoise, const uint8_t *bandBiomeMask,
        const double *bandMin, const double *bandMax, const uint16_t *bandSid,
        int32_t *outLavaIdx, int32_t *outFluidIdx, int32_t *outStats) {
    PILLOW_DISPATCH_RET(pillow_fill_sub_section_264,
            flat, nativeBlocks, nativeSizeY, secRelY, fbSid, waterSid,
            hasGrad, gradSid, gradBeforeBands, secBot, trueY, falseY, gradProbs16,
            rngSeedLo, rngSeedHi, chunkMinX, chunkMinZ,
            bandCount, bandNoise, bandBiomeMask, bandMin, bandMax, bandSid,
            outLavaIdx, outFluidIdx, outStats);
}

PILLOW_API void pillow_normal_noise_y_slice_d(
        double *out, const void *descPtr, double baseX, double baseZ,
        int32_t y0, int32_t yStep, int32_t count, double yScale) {
    PILLOW_DISPATCH_VOID(pillow_normal_noise_y_slice_d, out, descPtr, baseX, baseZ, y0, yStep, count, yScale);
}

PILLOW_API void pillow_blended_noise_y_slice_d(
        double *out, const void *descPtr, int32_t blockX, int32_t blockZ,
        int32_t y0, int32_t yStep, int32_t count) {
    PILLOW_DISPATCH_VOID(pillow_blended_noise_y_slice_d, out, descPtr, blockX, blockZ, y0, yStep, count);
}

PILLOW_API int32_t pillow_light_bfs_drain_v2(
        int32_t *queue, int32_t queueCap, int32_t *state, uint8_t *lightSlab, int32_t lightSlabCap,
        int32_t *slotToSlab, uint8_t *secFill, int32_t *dirtySlots, const int32_t *colTopSec,
        const uint8_t *secKind, const int32_t *wIdxToFlatSlab, const uint16_t *flatSlab, int32_t flatSlabCap,
        const uint8_t *dampTable, const uint8_t *emptyShapeTable, const uint16_t *faceMaskTable,
        int32_t tableLen, int32_t worldSecCount, int32_t lightSecCount, int32_t maxLightHeight,
        int32_t maxSteps, const int32_t *neighborSkyMinY) {
    PILLOW_DISPATCH_RET(pillow_light_bfs_drain_v2,
            queue, queueCap, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots, colTopSec,
            secKind, wIdxToFlatSlab, flatSlab, flatSlabCap, dampTable, emptyShapeTable, faceMaskTable,
            tableLen, worldSecCount, lightSecCount, maxLightHeight, maxSteps, neighborSkyMinY);
}

PILLOW_API int32_t pillow_light_spread_bits(
        const int32_t *queue, int32_t *state, uint8_t *lightSlab, int32_t lightSlabCap,
        int32_t *slotToSlab, uint8_t *secFill, int32_t *dirtySlots, const int32_t *colTopSec,
        const uint8_t *secKind, const int32_t *wIdxToFlatSlab, const uint16_t *flatSlab, int32_t flatSlabCap,
        const uint8_t *dampTable, const uint8_t *classTable, const uint16_t *faceMaskTable,
        int32_t worldSecCount, int32_t lightSecCount, int32_t maxLightHeight,
        const int32_t *neighborSkyMinY, uint64_t *work, int64_t workLen) {
    /* Block light jobs are small, and without AVX-512 the queue version finishes them sooner. */
    if (!neighborSkyMinY && (x86_isa_mask() & PILLOW_ISA_AVX512) == 0) return 4;
    PILLOW_DISPATCH_RET(pillow_light_spread_bits,
            queue, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots, colTopSec,
            secKind, wIdxToFlatSlab, flatSlab, flatSlabCap, dampTable, classTable, faceMaskTable,
            worldSecCount, lightSecCount, maxLightHeight, neighborSkyMinY, work, workLen);
}

PILLOW_API int32_t pillow_light_sky_self_sources(
        const int32_t *centerH256, const int32_t *northEdge16, const int32_t *southEdge16,
        const int32_t *westEdge16, const int32_t *eastEdge16,
        int32_t secMinY, int32_t minLightY, int32_t secAir,
        const uint16_t *wFlat4096, const uint8_t *dampTable, const uint8_t *emptyShapeTable, int32_t tableLen,
        uint8_t *lightSlab, int32_t slabBaseOff, int32_t *queue, int32_t queueCap, int32_t qTail, int32_t *outState) {
    PILLOW_DISPATCH_RET(pillow_light_sky_self_sources,
            centerH256, northEdge16, southEdge16, westEdge16, eastEdge16,
            secMinY, minLightY, secAir, wFlat4096, dampTable, emptyShapeTable, tableLen,
            lightSlab, slabBaseOff, queue, queueCap, qTail, outState);
}

PILLOW_API int32_t pillow_lz4_compress_framed(
        const uint8_t *src, int32_t srcLen, uint8_t *dst, int32_t dstOff, int32_t dstCap) {
    PILLOW_DISPATCH_RET(pillow_lz4_compress_framed, src, srcLen, dst, dstOff, dstCap);
}

PILLOW_API int32_t pillow_ore_place_columns_264(
        const int32_t *minYCol, const int32_t *maxYCol,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t minRelX, int32_t maxRelX, int32_t minRelZ, int32_t maxRelZ,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t *sec0, uint16_t *sec1, uint16_t *sec2, uint16_t *sec3,
        uint16_t *sec4, uint16_t *sec5, uint16_t *sec6, uint16_t *sec7,
        const int32_t *singleSids, const int8_t *secAirState,
        const uint16_t *targetSids, const uint16_t *replSids, const uint8_t *matchIndices, int32_t matchCount,
        float discardChance, int64_t *rngState, const uint8_t *airTable,
        uint8_t *outUsedOrder, int32_t *outUsedCount, int32_t *outStatus) {
    PILLOW_DISPATCH_RET(pillow_ore_place_columns_264,
            minYCol, maxYCol, xStart, zStart, sizeXZ, minRelX, maxRelX, minRelZ, maxRelZ,
            baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ,
            sec0, sec1, sec2, sec3, sec4, sec5, sec6, sec7,
            singleSids, secAirState, targetSids, replSids, matchIndices, matchCount,
            discardChance, rngState, airTable, outUsedOrder, outUsedCount, outStatus);
}

PILLOW_API int32_t pillow_carve_cave_branch(
        const double *coords, const int32_t *stepIndices, int32_t count, int32_t mode,
        int32_t dist, float thickness, double branchFloorLevel,
        int32_t chunkX, int32_t chunkZ, int32_t maskMinY, int32_t maskMaxY, int32_t maskHeight, int32_t maskMinSecY,
        uint64_t *maskWords, int32_t maskWordsLen, uint64_t *carvedColumns, int32_t *carvedSectionBits, int32_t *outMeta) {
    PILLOW_DISPATCH_RET(pillow_carve_cave_branch,
            coords, stepIndices, count, mode, dist, thickness, branchFloorLevel,
            chunkX, chunkZ, maskMinY, maskMaxY, maskHeight, maskMinSecY,
            maskWords, maskWordsLen, carvedColumns, carvedSectionBits, outMeta);
}

PILLOW_API int32_t pillow_apply_carving_overlay_264(
        uint16_t *flat, const uint8_t *plainSolidTable, int32_t plainTableLen,
        const uint8_t *nativeBlocks, int32_t nativeSizeY, int32_t secRelY, int32_t secBot,
        int32_t chunkMinX, int32_t chunkMinZ, int32_t uncarvableSid,
        const uint64_t *maskWords, int32_t maskWordsLen, const uint64_t *carvedColumns, const int32_t *carvedSectionBits,
        int32_t maskMinY, int32_t maskHeight, int32_t maskMinSecY, int32_t secY,
        int32_t skipSamplingAboveY, int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind, int64_t rngSeedLo, int64_t rngSeedHi,
        int32_t minGridX, int32_t minGridY, int32_t minGridZ,
        int32_t gridSizeX, int32_t gridSizeY, int32_t gridSizeZ,
        int32_t *aquiferLocX, int32_t *aquiferLocY, int32_t *aquiferLocZ,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind,
        const int32_t *surfaceLevelGrid, int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const void *barrierStackPtr, double barrierXzScale, double barrierYScale,
        const void *floodedStackPtr, const void *spreadStackPtr, const void *lavaStackPtr,
        const void *shiftStackPtr, const void *erosionStackPtr,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t *outFluidIdx, int32_t *outState) {
    PILLOW_DISPATCH_RET(pillow_apply_carving_overlay_264,
            flat, plainSolidTable, plainTableLen, nativeBlocks, nativeSizeY, secRelY, secBot,
            chunkMinX, chunkMinZ, uncarvableSid,
            maskWords, maskWordsLen, carvedColumns, carvedSectionBits, maskMinY, maskHeight, maskMinSecY, secY,
            skipSamplingAboveY, lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind, rngSeedLo, rngSeedHi,
            minGridX, minGridY, minGridZ, gridSizeX, gridSizeY, gridSizeZ,
            aquiferLocX, aquiferLocY, aquiferLocZ, aquiferFluidLevel, aquiferFluidKind,
            surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ,
            barrierStackPtr, barrierXzScale, barrierYScale,
            floodedStackPtr, spreadStackPtr, lavaStackPtr, shiftStackPtr, erosionStackPtr,
            fluidScales8, wayBelowMinY, exclMode, outFluidIdx, outState);
}

#elif defined(__aarch64__) || defined(_M_ARM64)

#define PILLOW_USE_NEON 1
#define PILLOW_FN_SUFFIX _neon
#include "pillow_noise_impl.h"

PILLOW_API int32_t pillow_simd_info(void) {
    return PILLOW_ISA_NEON;
}

PILLOW_API void pillow_perlin_volume_3d(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const float *yFrac, const float *ySmooth,
        const int32_t *runYFloor, const int32_t *runEnd, int32_t sizeX, int32_t sizeY, int32_t sizeZ, int32_t runCount, float amplitude, int32_t xOuter) {
    pillow_perlin_volume_3d_neon(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd, sizeX, sizeY, sizeZ, runCount, amplitude, xOuter);
}

PILLOW_API void pillow_smeared_masked(
        float *raw, const int32_t *perm512, const float *permGx, const float *permGy, const float *permGz,
        const int32_t *xPerm0, const int32_t *xPerm1, const float *xFrac, const float *xSmooth,
        const int32_t *zFloor, const float *zFrac, const float *zSmooth, const int32_t *yFloorArr, const float *yFudged, const float *ySmooth,
        const int32_t *colActiveCount, const int32_t *colActiveY, int32_t sizeX, int32_t sizeY, int32_t sizeZ, float amplitude, int32_t xOuter) {
    pillow_smeared_masked_neon(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
            zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, colActiveCount, colActiveY, sizeX, sizeY, sizeZ, amplitude, xOuter);
}

PILLOW_API void pillow_perlin_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, double freq, float amp,
        double offsetX, double offsetZ, float y0Smooth, const int32_t *p0, const int32_t *p1, const float *g4) {
    pillow_perlin_shifted_y0_neon(xs, zs, out, count, freq, amp, offsetX, offsetZ, y0Smooth, p0, p1, g4);
}

PILLOW_API void pillow_range_choice_blend_const(
        const float *in, float *out, int32_t count, float minInc, float maxExc, float inConst) {
    pillow_range_choice_blend_const_neon(in, out, count, minInc, maxExc, inConst);
}

PILLOW_API void pillow_trilinear_interp_4x8x4(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    pillow_trilinear_interp_4x8x4_neon(cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
}

PILLOW_API void pillow_trilinear_interp_4x8x4_clipped_y(
        const float *cells, float *out,
        int32_t outSizeX, int32_t outSizeY, int32_t outSizeZ,
        int32_t cellSizeXCount, int32_t cellSizeYCount, int32_t cellSizeZCount,
        int32_t k1, int32_t l1, int32_t i2,
        int32_t offX, int32_t offY, int32_t offZ) {
    pillow_trilinear_interp_4x8x4_clipped_y_neon(cells, out, outSizeX, outSizeY, outSizeZ,
            cellSizeXCount, cellSizeYCount, cellSizeZCount, k1, l1, i2, offX, offY, offZ);
}

PILLOW_API void pillow_bitstorage_unpack_4(const int64_t *raw, int32_t *out, int32_t wordCount) {
    pillow_bitstorage_unpack_4_neon(raw, out, wordCount);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    pillow_upscale_trilinear_4x8x4_neon(in, out, cxCount, cyCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t minCellOutY, int32_t outSizeY,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    pillow_upscale_trilinear_4x8x4_unaligned_y_neon(in, out, cxCount, cyCount, czCount,
            minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_squeeze(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ,
        int32_t hasMul, float mul) {
    pillow_upscale_trilinear_4x8x4_squeeze_neon(in, out, cxCount, cyCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ, hasMul, mul);
}

PILLOW_API void pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze(
        const float *in, float *out,
        int32_t cxCount, int32_t cyCount, int32_t czCount,
        int32_t minCellOutY, int32_t outSizeY,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ,
        int32_t hasMul, float mul) {
    pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze_neon(in, out, cxCount, cyCount, czCount,
            minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ, hasMul, mul);
}

PILLOW_API void pillow_upscale_bilinear_2d_4x4(
        const float *in, float *out,
        int32_t cxCount, int32_t czCount,
        int32_t inStrideX, int32_t inStrideZ,
        int32_t outStrideX, int32_t outStrideZ) {
    pillow_upscale_bilinear_2d_4x4_neon(in, out, cxCount, czCount,
            inStrideX, inStrideZ, outStrideX, outStrideZ);
}

PILLOW_API void pillow_unary_squeeze(float *buf, int32_t count, int32_t hasMul, float mul) {
    pillow_unary_squeeze_neon(buf, count, hasMul, mul);
}

PILLOW_API void pillow_noise_stack_volume(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter, int32_t zeroFirst) {
    pillow_noise_stack_volume_neon(raw, stackDesc, minBX, stepBX, sizeX,
            minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude, xOuter, zeroFirst);
}

PILLOW_API void pillow_noise_stack_volume_masked(
        float *raw, const void *stackDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude,
        const int32_t *colActiveCount, const int32_t *colActiveY,
        int32_t xOuter, int32_t zeroFirst) {
    pillow_noise_stack_volume_masked_neon(raw, stackDesc, minBX, stepBX, sizeX,
            minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ, xzScale, yScale, amplitude,
            colActiveCount, colActiveY, xOuter, zeroFirst);
}

PILLOW_API int32_t pillow_lerp_smeared_stacks(
        float *alphaOut, const void *firstDesc, const void *secondDesc,
        int32_t minBX, int32_t stepBX, int32_t sizeX,
        int32_t minBY, int32_t stepBY, int32_t sizeY,
        int32_t minBZ, int32_t stepBZ, int32_t sizeZ,
        double xzScale, double yScale, float amplitude, int32_t xOuter) {
    return pillow_lerp_smeared_stacks_neon(alphaOut, firstDesc, secondDesc,
            minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
            xzScale, yScale, amplitude, xOuter);
}

PILLOW_API void pillow_noise_stack_shifted_y0(
        const double *xs, const double *zs, float *out, int32_t count, const void *stackDesc) {
    pillow_noise_stack_shifted_y0_neon(xs, zs, out, count, stackDesc);
}

PILLOW_API int32_t pillow_eval_264_aquifer_chunk(
        const float *raw, int32_t sizeY,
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
        const void *barrierStack, double barrierXzScale, double barrierYScale,
        const void *floodedStack, const void *spreadStack, const void *lavaStack,
        const void *shiftStack, const void *erosionStack,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t minSecY, int32_t secCount,
        int32_t *outColumnMaxYs, uint8_t *outBlocks, uint8_t *outColHasFluids,
        int32_t *outSectionSolidCounts, int32_t *cursorState) {
    return pillow_eval_264_aquifer_chunk_neon(
            raw, sizeY, minBlockX, minBlockY, minBlockZ, airAboveY, skipSamplingAboveY,
            lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind,
            rngSeedLo, rngSeedHi, minGridX, minGridY, minGridZ,
            gridSizeX, gridSizeY, gridSizeZ,
            aquiferLocX, aquiferLocY, aquiferLocZ, aquiferFluidLevel, aquiferFluidKind,
            surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ,
            barrierStack, barrierXzScale, barrierYScale,
            floodedStack, spreadStack, lavaStack, shiftStack, erosionStack,
            fluidScales8, wayBelowMinY, exclMode, minSecY, secCount,
            outColumnMaxYs, outBlocks, outColHasFluids, outSectionSolidCounts, cursorState);
}

PILLOW_API int32_t pillow_fill_264_biomes(
        const int32_t *cellBiomeIdx,
        int32_t minQuartX, int32_t secMinQuartY, int32_t minQuartZ,
        int32_t minBlockX, int32_t minBlockY, int32_t minBlockZ,
        int64_t fiddleSeed, int32_t origBits, int32_t initialBiomeIdx,
        int32_t *outPaletteOrder, int32_t *outPaletteSize, uint64_t *outRawLongs) {
    return pillow_fill_264_biomes_neon(
            cellBiomeIdx, minQuartX, secMinQuartY, minQuartZ,
            minBlockX, minBlockY, minBlockZ, fiddleSeed, origBits, initialBiomeIdx,
            outPaletteOrder, outPaletteSize, outRawLongs);
}

PILLOW_API void pillow_density_minmax(
        float *out, const float *rhs, int32_t columns, int32_t sizeY, int32_t y0, int32_t subSizeY, int32_t isMax) {
    pillow_density_minmax_neon(out, rhs, columns, sizeY, y0, subSizeY, isMax);
}

PILLOW_API void pillow_density_lerp(
        float *out, const float *b1, const float *b2,
        int32_t columns, int32_t sizeY, int32_t y0, int32_t subSizeY, int32_t mode, float constVal) {
    pillow_density_lerp_neon(out, b1, b2, columns, sizeY, y0, subSizeY, mode, constVal);
}

PILLOW_API void pillow_range_choice_blend_shrunk(
        const float *in, const float *subVals, float *out,
        int32_t columns, int32_t sizeY, int32_t y0, int32_t subSizeY,
        float minInc, float maxExc, int32_t writeWhenInRange) {
    pillow_range_choice_blend_shrunk_neon(
            in, subVals, out, columns, sizeY, y0, subSizeY, minInc, maxExc, writeWhenInRange);
}

PILLOW_API void pillow_range_scan_y(
        const float *in, int32_t columns, int32_t sizeY, float minInc, float maxExc, int32_t *out4) {
    pillow_range_scan_y_neon(in, columns, sizeY, minInc, maxExc, out4);
}

PILLOW_API int32_t pillow_ore_stamp_columns_264_clipped(
        double *coords, int32_t oreSize, double maxRadius, double distPerStep,
        int32_t minWorldY, int32_t maxWorldY,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t clipMinX, int32_t clipMaxX, int32_t clipMinZ, int32_t clipMaxZ,
        int32_t *minYCol, int32_t *maxYCol, int32_t *outBounds11) {
    return pillow_ore_stamp_columns_264_clipped_neon(
            coords, oreSize, maxRadius, distPerStep, minWorldY, maxWorldY,
            xStart, zStart, sizeXZ, clipMinX, clipMaxX, clipMinZ, clipMaxZ,
            minYCol, maxYCol, outBounds11);
}

PILLOW_API int32_t pillow_fill_sub_section_264(
        uint16_t *flat, const uint8_t *nativeBlocks,
        int32_t nativeSizeY, int32_t secRelY, int32_t fbSid, int32_t waterSid,
        int32_t hasGrad, int32_t gradSid, int32_t gradBeforeBands,
        int32_t secBot, int32_t trueY, int32_t falseY, const double *gradProbs16,
        int64_t rngSeedLo, int64_t rngSeedHi, int32_t chunkMinX, int32_t chunkMinZ,
        int32_t bandCount, const float *bandNoise, const uint8_t *bandBiomeMask,
        const double *bandMin, const double *bandMax, const uint16_t *bandSid,
        int32_t *outLavaIdx, int32_t *outFluidIdx, int32_t *outStats) {
    return pillow_fill_sub_section_264_neon(
            flat, nativeBlocks, nativeSizeY, secRelY, fbSid, waterSid,
            hasGrad, gradSid, gradBeforeBands, secBot, trueY, falseY, gradProbs16,
            rngSeedLo, rngSeedHi, chunkMinX, chunkMinZ,
            bandCount, bandNoise, bandBiomeMask, bandMin, bandMax, bandSid,
            outLavaIdx, outFluidIdx, outStats);
}

PILLOW_API void pillow_normal_noise_y_slice_d(
        double *out, const void *descPtr, double baseX, double baseZ,
        int32_t y0, int32_t yStep, int32_t count, double yScale) {
    pillow_normal_noise_y_slice_d_neon(out, descPtr, baseX, baseZ, y0, yStep, count, yScale);
}

PILLOW_API void pillow_blended_noise_y_slice_d(
        double *out, const void *descPtr, int32_t blockX, int32_t blockZ,
        int32_t y0, int32_t yStep, int32_t count) {
    pillow_blended_noise_y_slice_d_neon(out, descPtr, blockX, blockZ, y0, yStep, count);
}

PILLOW_API int32_t pillow_light_bfs_drain_v2(
        int32_t *queue, int32_t queueCap, int32_t *state, uint8_t *lightSlab, int32_t lightSlabCap,
        int32_t *slotToSlab, uint8_t *secFill, int32_t *dirtySlots, const int32_t *colTopSec,
        const uint8_t *secKind, const int32_t *wIdxToFlatSlab, const uint16_t *flatSlab, int32_t flatSlabCap,
        const uint8_t *dampTable, const uint8_t *emptyShapeTable, const uint16_t *faceMaskTable,
        int32_t tableLen, int32_t worldSecCount, int32_t lightSecCount, int32_t maxLightHeight,
        int32_t maxSteps, const int32_t *neighborSkyMinY) {
    return pillow_light_bfs_drain_v2_neon(
            queue, queueCap, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots, colTopSec,
            secKind, wIdxToFlatSlab, flatSlab, flatSlabCap, dampTable, emptyShapeTable, faceMaskTable,
            tableLen, worldSecCount, lightSecCount, maxLightHeight, maxSteps, neighborSkyMinY);
}

PILLOW_API int32_t pillow_light_spread_bits(
        const int32_t *queue, int32_t *state, uint8_t *lightSlab, int32_t lightSlabCap,
        int32_t *slotToSlab, uint8_t *secFill, int32_t *dirtySlots, const int32_t *colTopSec,
        const uint8_t *secKind, const int32_t *wIdxToFlatSlab, const uint16_t *flatSlab, int32_t flatSlabCap,
        const uint8_t *dampTable, const uint8_t *classTable, const uint16_t *faceMaskTable,
        int32_t worldSecCount, int32_t lightSecCount, int32_t maxLightHeight,
        const int32_t *neighborSkyMinY, uint64_t *work, int64_t workLen) {
    if (!neighborSkyMinY) return 4; /* block light jobs are small; the queue version finishes them sooner */
    return pillow_light_spread_bits_neon(
            queue, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots, colTopSec,
            secKind, wIdxToFlatSlab, flatSlab, flatSlabCap, dampTable, classTable, faceMaskTable,
            worldSecCount, lightSecCount, maxLightHeight, neighborSkyMinY, work, workLen);
}

PILLOW_API int32_t pillow_light_sky_self_sources(
        const int32_t *centerH256, const int32_t *northEdge16, const int32_t *southEdge16,
        const int32_t *westEdge16, const int32_t *eastEdge16,
        int32_t secMinY, int32_t minLightY, int32_t secAir,
        const uint16_t *wFlat4096, const uint8_t *dampTable, const uint8_t *emptyShapeTable, int32_t tableLen,
        uint8_t *lightSlab, int32_t slabBaseOff, int32_t *queue, int32_t queueCap, int32_t qTail, int32_t *outState) {
    return pillow_light_sky_self_sources_neon(
            centerH256, northEdge16, southEdge16, westEdge16, eastEdge16,
            secMinY, minLightY, secAir, wFlat4096, dampTable, emptyShapeTable, tableLen,
            lightSlab, slabBaseOff, queue, queueCap, qTail, outState);
}

PILLOW_API int32_t pillow_lz4_compress_framed(
        const uint8_t *src, int32_t srcLen, uint8_t *dst, int32_t dstOff, int32_t dstCap) {
    return pillow_lz4_compress_framed_neon(src, srcLen, dst, dstOff, dstCap);
}

PILLOW_API int32_t pillow_ore_place_columns_264(
        const int32_t *minYCol, const int32_t *maxYCol,
        int32_t xStart, int32_t zStart, int32_t sizeXZ,
        int32_t minRelX, int32_t maxRelX, int32_t minRelZ, int32_t maxRelZ,
        int32_t baseSecX, int32_t baseSecY, int32_t baseSecZ,
        int32_t secSpanX, int32_t secSpanY, int32_t secSpanZ,
        uint16_t *sec0, uint16_t *sec1, uint16_t *sec2, uint16_t *sec3,
        uint16_t *sec4, uint16_t *sec5, uint16_t *sec6, uint16_t *sec7,
        const int32_t *singleSids, const int8_t *secAirState,
        const uint16_t *targetSids, const uint16_t *replSids, const uint8_t *matchIndices, int32_t matchCount,
        float discardChance, int64_t *rngState, const uint8_t *airTable,
        uint8_t *outUsedOrder, int32_t *outUsedCount, int32_t *outStatus) {
    return pillow_ore_place_columns_264_neon(
            minYCol, maxYCol, xStart, zStart, sizeXZ, minRelX, maxRelX, minRelZ, maxRelZ,
            baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ,
            sec0, sec1, sec2, sec3, sec4, sec5, sec6, sec7,
            singleSids, secAirState, targetSids, replSids, matchIndices, matchCount,
            discardChance, rngState, airTable, outUsedOrder, outUsedCount, outStatus);
}

PILLOW_API int32_t pillow_carve_cave_branch(
        const double *coords, const int32_t *stepIndices, int32_t count, int32_t mode,
        int32_t dist, float thickness, double branchFloorLevel,
        int32_t chunkX, int32_t chunkZ, int32_t maskMinY, int32_t maskMaxY, int32_t maskHeight, int32_t maskMinSecY,
        uint64_t *maskWords, int32_t maskWordsLen, uint64_t *carvedColumns, int32_t *carvedSectionBits, int32_t *outMeta) {
    return pillow_carve_cave_branch_neon(
            coords, stepIndices, count, mode, dist, thickness, branchFloorLevel,
            chunkX, chunkZ, maskMinY, maskMaxY, maskHeight, maskMinSecY,
            maskWords, maskWordsLen, carvedColumns, carvedSectionBits, outMeta);
}

PILLOW_API int32_t pillow_apply_carving_overlay_264(
        uint16_t *flat, const uint8_t *plainSolidTable, int32_t plainTableLen,
        const uint8_t *nativeBlocks, int32_t nativeSizeY, int32_t secRelY, int32_t secBot,
        int32_t chunkMinX, int32_t chunkMinZ, int32_t uncarvableSid,
        const uint64_t *maskWords, int32_t maskWordsLen, const uint64_t *carvedColumns, const int32_t *carvedSectionBits,
        int32_t maskMinY, int32_t maskHeight, int32_t maskMinSecY, int32_t secY,
        int32_t skipSamplingAboveY, int32_t lavaBoundary, int32_t lavaFluidLevel,
        int32_t globalFluidLevel, int32_t globalFluidKind, int64_t rngSeedLo, int64_t rngSeedHi,
        int32_t minGridX, int32_t minGridY, int32_t minGridZ,
        int32_t gridSizeX, int32_t gridSizeY, int32_t gridSizeZ,
        int32_t *aquiferLocX, int32_t *aquiferLocY, int32_t *aquiferLocZ,
        int32_t *aquiferFluidLevel, int8_t *aquiferFluidKind,
        const int32_t *surfaceLevelGrid, int32_t surfMinQX, int32_t surfMinQZ, int32_t surfSizeX, int32_t surfSizeZ,
        const void *barrierStackPtr, double barrierXzScale, double barrierYScale,
        const void *floodedStackPtr, const void *spreadStackPtr, const void *lavaStackPtr,
        const void *shiftStackPtr, const void *erosionStackPtr,
        const double *fluidScales8, int32_t wayBelowMinY, int32_t exclMode,
        int32_t *outFluidIdx, int32_t *outState) {
    return pillow_apply_carving_overlay_264_neon(
            flat, plainSolidTable, plainTableLen, nativeBlocks, nativeSizeY, secRelY, secBot,
            chunkMinX, chunkMinZ, uncarvableSid,
            maskWords, maskWordsLen, carvedColumns, carvedSectionBits, maskMinY, maskHeight, maskMinSecY, secY,
            skipSamplingAboveY, lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind, rngSeedLo, rngSeedHi,
            minGridX, minGridY, minGridZ, gridSizeX, gridSizeY, gridSizeZ,
            aquiferLocX, aquiferLocY, aquiferLocZ, aquiferFluidLevel, aquiferFluidKind,
            surfaceLevelGrid, surfMinQX, surfMinQZ, surfSizeX, surfSizeZ,
            barrierStackPtr, barrierXzScale, barrierYScale,
            floodedStackPtr, spreadStackPtr, lavaStackPtr, shiftStackPtr, erosionStackPtr,
            fluidScales8, wayBelowMinY, exclMode, outFluidIdx, outState);
}

#else
#  error "Unsupported architecture for pillow_simd"
#endif
