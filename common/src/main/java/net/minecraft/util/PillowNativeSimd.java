package net.minecraft.util;

import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Zero-config bundled native SIMD kernels (AVX2/SSE2 on x86-64, NEON on ARM64)
 * invoked via Java 25 Panama FFM Critical Downcalls (zero-copy heap array pinning).
 *
 * <p>All floating-point noise kernels are compiled with {@code -ffp-contract=off}
 * ({@code #pragma STDC FP_CONTRACT OFF}) to preserve bit-exact IEEE-754 Vanilla scalar rounding
 * ({@code 0.0} ULP difference). Set {@code -Dpillowmc.nativeSimd=false} to disable and use
 * the pure-Java fallback exclusively.
 */
public final class PillowNativeSimd {

    private static final String DISABLE_PROP = "pillowmc.nativeSimd";
    private static final int ISA_AVX2 = 2;
    private static final int ISA_NEON = 4;
    private static final int ISA_AVX512 = 8;

    /**
     * Strict upper bounds on work per {@code Linker.Option.critical(true)} downcall
     * so native calls remain short (~tens of microseconds) and never stall JVM safepoints.
     * Larger inputs fall back cleanly to pure-Java safepoint-polled paths.
     */
    public static final int MAX_CRITICAL_VOLUME = 131_072;
    public static final int MAX_CRITICAL_SHIFTED = 65_536;
    public static final long MAX_CRITICAL_BEARDIFIER_WORK = 1_048_576L;
    public static final long MAX_CRITICAL_CLIMATE_WORK = 4_194_304L;
    public static final int MAX_NOISE_STACK_OCTAVES = 64;
    public static final long MAX_CRITICAL_NOISE_STACK_WORK = 1_048_576L;
    public static final long MAX_CRITICAL_SHIFTED_WORK = 524_288L;
    public static final long MAX_CRITICAL_ORE_WORK = 131_072L;
    public static final int MAX_CRITICAL_LZ4_LEN = 512 * 1024;
    public static final int AQUIFER_CURSOR_LEN = 10;
    public static final int AQUIFER_USED_DEFAULT = 1;
    public static final int AQUIFER_USED_WATER = 2;
    public static final int AQUIFER_USED_LAVA = 3;
    public static final int AQUIFER_MAX_STACK_OCTAVES = 16;
    private static final int NOISE_FLAG_PURE_PERLIN = 1;
    private static final int NOISE_FLAG_STD_GRAD = 2;
    private static final int[] STD_GRAD_X_BITS = {
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F),
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F),
        Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F),
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(0.0F)
    };
    private static final int[] STD_GRAD_Y_BITS = {
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(-1.0F),
        Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F),
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F),
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F)
    };
    private static final int[] STD_GRAD_Z_BITS = {
        Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(0.0F),
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(-1.0F),
        Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(-1.0F), Float.floatToRawIntBits(-1.0F),
        Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(1.0F), Float.floatToRawIntBits(0.0F), Float.floatToRawIntBits(-1.0F)
    };

    private static final boolean AVAILABLE;
    private static final int ISA_MASK;
    private static final String ACTIVE_BACKEND;
    private static final @org.jspecify.annotations.Nullable SymbolLookup SYMBOL_LOOKUP;

    private static final MethodHandle MH_PERLIN_VOL_3D;
    private static final MethodHandle MH_SMEARED_MASKED;
    private static final MethodHandle MH_PERLIN_SHIFTED_Y0;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_RANGE_BLEND_CONST;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_TRILINEAR_4X8X4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_TRILINEAR_4X8X4_CLIPPED_Y;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_BITSTORAGE_UNPACK4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_4X8X4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_4X8X4_UNALIGNED_Y;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_4X8X4_SQUEEZE;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_4X8X4_UNALIGNED_Y_SQUEEZE;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_2D_4X4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UNARY_SQUEEZE;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_BEARDIFIER_VOL;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_PACK_FLAT_CELLS;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_CLIMATE_COLS_5D;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_CLIMATE_RESOLVE_GRID_264;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LIGHT_BFS_DRAIN;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LIGHT_BFS_DRAIN_V2;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LIGHT_SPREAD_BITS;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LIGHT_SKY_SELF_SOURCES;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_PACK_LIGHT_NIBBLES;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_NOISE_STACK_VOL;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_NOISE_STACK_VOL_MASKED;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LERP_SMEARED_STACKS;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_NOISE_STACK_SHIFTED_Y0;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_FILL_MIXED_AQUIFER;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_ORE_STAMP_SPHERES;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_EVAL_264_AQUIFER_CHUNK;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_ORE_STAMP_COLS_264;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_ORE_STAMP_COLS_264_CLIPPED;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_ORE_PLACE_COLS_264;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_CARVE_CAVE_BRANCH;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_APPLY_CARVING_OVERLAY_264;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_FILL_264_BIOMES;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_FILL_SUB_SEC_264;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_DENSITY_MINMAX;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_DENSITY_LERP;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_RANGE_BLEND_SHRUNK;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_RANGE_SCAN_Y;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LEGACY_NORMAL_Y_SLICE_D;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LEGACY_BLENDED_Y_SLICE_D;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LZ4_COMPRESS_FRAMED;

    static {
        boolean ok = false;
        int isa = 0;
        String backend = "java-scalar";
        SymbolLookup resolvedLookup = null;
        MethodHandle mhVol = null;
        MethodHandle mhMask = null;
        MethodHandle mhShift = null;
        MethodHandle mhRangeBlend = null;
        MethodHandle mhTrilinear = null;
        MethodHandle mhTrilinearClippedY = null;
        MethodHandle mhUnpack4 = null;
        MethodHandle mhUpscale484 = null;
        MethodHandle mhUpscale484Unal = null;
        MethodHandle mhUpscale484Sq = null;
        MethodHandle mhUpscale484UnalSq = null;
        MethodHandle mhUpscale2d = null;
        MethodHandle mhSqueeze = null;
        MethodHandle mhBeard = null;
        MethodHandle mhPackFlat = null;
        MethodHandle mhClimate5d = null;
        MethodHandle mhClimateGrid264 = null;
        MethodHandle mhLightBfs = null;
        MethodHandle mhLightBfsV2 = null;
        MethodHandle mhLightSpreadBits = null;
        MethodHandle mhLightSkySelfSources = null;
        MethodHandle mhPackLight = null;
        MethodHandle mhNoiseStackVol = null;
        MethodHandle mhNoiseStackVolMasked = null;
        MethodHandle mhLerpSmearedStacks = null;
        MethodHandle mhNoiseStackShift = null;
        MethodHandle mhFillMixedAq = null;
        MethodHandle mhOreStamp = null;
        MethodHandle mhEval264Aq = null;
        MethodHandle mhOreCols264 = null;
        MethodHandle mhOreCols264Clipped = null;
        MethodHandle mhOrePlaceCols264 = null;
        MethodHandle mhCarveCaveBranch = null;
        MethodHandle mhApplyCarvingOverlay264 = null;
        MethodHandle mhFill264Biomes = null;
        MethodHandle mhFillSubSec264 = null;
        MethodHandle mhDensityMinMax = null;
        MethodHandle mhDensityLerp = null;
        MethodHandle mhRangeBlendShrunk = null;
        MethodHandle mhRangeScanY = null;
        MethodHandle mhLegacyNormalYSliceD = null;
        MethodHandle mhLegacyBlendedYSliceD = null;
        MethodHandle mhLz4CompressFramed = null;

        if (!"false".equalsIgnoreCase(System.getProperty(DISABLE_PROP))) {
            try {
                Path libPath = resolveBundledLibrary();
                if (libPath != null) {
                    SymbolLookup lookup = SymbolLookup.libraryLookup(libPath, Arena.global());
                    Linker linker = Linker.nativeLinker();
                    Linker.Option criticalHeap = Linker.Option.critical(true);

                    MemorySegment infoSym = lookup.find("pillow_simd_info").orElse(null);
                    MemorySegment volSym = lookup.find("pillow_perlin_volume_3d").orElse(null);
                    MemorySegment maskSym = lookup.find("pillow_smeared_masked").orElse(null);
                    MemorySegment shiftSym = lookup.find("pillow_perlin_shifted_y0").orElse(null);

                    if (infoSym != null && volSym != null && maskSym != null && shiftSym != null) {
                        MethodHandle mhInfo = linker.downcallHandle(infoSym, FunctionDescriptor.of(ValueLayout.JAVA_INT));
                        isa = (int) mhInfo.invokeExact();

                        mhVol = linker.downcallHandle(volSym, FunctionDescriptor.ofVoid(
                                ValueLayout.ADDRESS, // raw
                                ValueLayout.ADDRESS, // perm512
                                ValueLayout.ADDRESS, // permGx
                                ValueLayout.ADDRESS, // permGy
                                ValueLayout.ADDRESS, // permGz
                                ValueLayout.ADDRESS, // xPerm0
                                ValueLayout.ADDRESS, // xPerm1
                                ValueLayout.ADDRESS, // xFrac
                                ValueLayout.ADDRESS, // xSmooth
                                ValueLayout.ADDRESS, // zFloor
                                ValueLayout.ADDRESS, // zFrac
                                ValueLayout.ADDRESS, // zSmooth
                                ValueLayout.ADDRESS, // yFrac
                                ValueLayout.ADDRESS, // ySmooth
                                ValueLayout.ADDRESS, // runYFloor
                                ValueLayout.ADDRESS, // runEnd
                                ValueLayout.JAVA_INT, // sizeX
                                ValueLayout.JAVA_INT, // sizeY
                                ValueLayout.JAVA_INT, // sizeZ
                                ValueLayout.JAVA_INT, // runCount
                                ValueLayout.JAVA_FLOAT, // amplitude
                                ValueLayout.JAVA_INT // xOuter
                        ), criticalHeap);

                        mhMask = linker.downcallHandle(maskSym, FunctionDescriptor.ofVoid(
                                ValueLayout.ADDRESS, // raw
                                ValueLayout.ADDRESS, // perm512
                                ValueLayout.ADDRESS, // permGx
                                ValueLayout.ADDRESS, // permGy
                                ValueLayout.ADDRESS, // permGz
                                ValueLayout.ADDRESS, // xPerm0
                                ValueLayout.ADDRESS, // xPerm1
                                ValueLayout.ADDRESS, // xFrac
                                ValueLayout.ADDRESS, // xSmooth
                                ValueLayout.ADDRESS, // zFloor
                                ValueLayout.ADDRESS, // zFrac
                                ValueLayout.ADDRESS, // zSmooth
                                ValueLayout.ADDRESS, // yFloorArr
                                ValueLayout.ADDRESS, // yFudged
                                ValueLayout.ADDRESS, // ySmooth
                                ValueLayout.ADDRESS, // colActiveCount
                                ValueLayout.ADDRESS, // colActiveY
                                ValueLayout.JAVA_INT, // sizeX
                                ValueLayout.JAVA_INT, // sizeY
                                ValueLayout.JAVA_INT, // sizeZ
                                ValueLayout.JAVA_FLOAT, // amplitude
                                ValueLayout.JAVA_INT // xOuter
                        ), criticalHeap);

                        mhShift = linker.downcallHandle(shiftSym, FunctionDescriptor.ofVoid(
                                ValueLayout.ADDRESS, // xs
                                ValueLayout.ADDRESS, // zs
                                ValueLayout.ADDRESS, // out
                                ValueLayout.JAVA_INT, // count
                                ValueLayout.JAVA_DOUBLE, // freq
                                ValueLayout.JAVA_FLOAT, // amp
                                ValueLayout.JAVA_DOUBLE, // offsetX
                                ValueLayout.JAVA_DOUBLE, // offsetZ
                                ValueLayout.JAVA_FLOAT, // y0Smooth
                                ValueLayout.ADDRESS, // p0
                                ValueLayout.ADDRESS, // p1
                                ValueLayout.ADDRESS // g4
                        ), criticalHeap);

                        MemorySegment rangeSym = lookup.find("pillow_range_choice_blend_const").orElse(null);
                        if (rangeSym != null) {
                            mhRangeBlend = linker.downcallHandle(rangeSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // in
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // count
                                    ValueLayout.JAVA_FLOAT, // minInc
                                    ValueLayout.JAVA_FLOAT, // maxExc
                                    ValueLayout.JAVA_FLOAT // inConst
                            ), criticalHeap);
                        }

                        MemorySegment triSym = lookup.find("pillow_trilinear_interp_4x8x4").orElse(null);
                        if (triSym != null) {
                            mhTrilinear = linker.downcallHandle(triSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // cells
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // outSizeX
                                    ValueLayout.JAVA_INT, // outSizeY
                                    ValueLayout.JAVA_INT, // outSizeZ
                                    ValueLayout.JAVA_INT, // cellSizeXCount
                                    ValueLayout.JAVA_INT, // cellSizeYCount
                                    ValueLayout.JAVA_INT, // cellSizeZCount
                                    ValueLayout.JAVA_INT, // k1
                                    ValueLayout.JAVA_INT, // l1
                                    ValueLayout.JAVA_INT, // i2
                                    ValueLayout.JAVA_INT, // offX
                                    ValueLayout.JAVA_INT, // offY
                                    ValueLayout.JAVA_INT // offZ
                            ), criticalHeap);
                        }

                        MemorySegment triClipSym = lookup.find("pillow_trilinear_interp_4x8x4_clipped_y").orElse(null);
                        if (triClipSym != null) {
                            mhTrilinearClippedY = linker.downcallHandle(triClipSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // cells
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // outSizeX
                                    ValueLayout.JAVA_INT, // outSizeY
                                    ValueLayout.JAVA_INT, // outSizeZ
                                    ValueLayout.JAVA_INT, // cellSizeXCount
                                    ValueLayout.JAVA_INT, // cellSizeYCount
                                    ValueLayout.JAVA_INT, // cellSizeZCount
                                    ValueLayout.JAVA_INT, // k1
                                    ValueLayout.JAVA_INT, // l1
                                    ValueLayout.JAVA_INT, // i2
                                    ValueLayout.JAVA_INT, // offX
                                    ValueLayout.JAVA_INT, // offY
                                    ValueLayout.JAVA_INT // offZ
                            ), criticalHeap);
                        }

                        MemorySegment unpack4Sym = lookup.find("pillow_bitstorage_unpack_4").orElse(null);
                        if (unpack4Sym != null) {
                            mhUnpack4 = linker.downcallHandle(unpack4Sym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // raw
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT // wordCount
                            ), criticalHeap);
                        }

                        MemorySegment up484Sym = lookup.find("pillow_upscale_trilinear_4x8x4").orElse(null);
                        if (up484Sym != null) {
                            mhUpscale484 = linker.downcallHandle(up484Sym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // in
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // cxCount
                                    ValueLayout.JAVA_INT, // cyCount
                                    ValueLayout.JAVA_INT, // czCount
                                    ValueLayout.JAVA_INT, // inStrideX
                                    ValueLayout.JAVA_INT, // inStrideZ
                                    ValueLayout.JAVA_INT, // outStrideX
                                    ValueLayout.JAVA_INT // outStrideZ
                            ), criticalHeap);
                        }

                        MemorySegment up484UnalSym = lookup.find("pillow_upscale_trilinear_4x8x4_unaligned_y").orElse(null);
                        if (up484UnalSym != null) {
                            mhUpscale484Unal = linker.downcallHandle(up484UnalSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // in
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // cxCount
                                    ValueLayout.JAVA_INT, // cyCount
                                    ValueLayout.JAVA_INT, // czCount
                                    ValueLayout.JAVA_INT, // minCellOutY
                                    ValueLayout.JAVA_INT, // outSizeY
                                    ValueLayout.JAVA_INT, // inStrideX
                                    ValueLayout.JAVA_INT, // inStrideZ
                                    ValueLayout.JAVA_INT, // outStrideX
                                    ValueLayout.JAVA_INT // outStrideZ
                            ), criticalHeap);
                        }

                        MemorySegment up484SqSym = lookup.find("pillow_upscale_trilinear_4x8x4_squeeze").orElse(null);
                        if (up484SqSym != null) {
                            mhUpscale484Sq = linker.downcallHandle(up484SqSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT
                            ), criticalHeap);
                        }

                        MemorySegment up484UnalSqSym = lookup.find("pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze").orElse(null);
                        if (up484UnalSqSym != null) {
                            mhUpscale484UnalSq = linker.downcallHandle(up484UnalSqSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT
                            ), criticalHeap);
                        }

                        MemorySegment up2dSym = lookup.find("pillow_upscale_bilinear_2d_4x4").orElse(null);
                        if (up2dSym != null) {
                            mhUpscale2d = linker.downcallHandle(up2dSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // in
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // cxCount
                                    ValueLayout.JAVA_INT, // czCount
                                    ValueLayout.JAVA_INT, // inStrideX
                                    ValueLayout.JAVA_INT, // inStrideZ
                                    ValueLayout.JAVA_INT, // outStrideX
                                    ValueLayout.JAVA_INT // outStrideZ
                            ), criticalHeap);
                        }

                        MemorySegment squeezeSym = lookup.find("pillow_unary_squeeze").orElse(null);
                        if (squeezeSym != null) {
                            mhSqueeze = linker.downcallHandle(squeezeSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // buf
                                    ValueLayout.JAVA_INT, // count
                                    ValueLayout.JAVA_INT, // hasMul
                                    ValueLayout.JAVA_FLOAT // mul
                            ), criticalHeap);
                        }

                        MemorySegment beardSym = lookup.find("pillow_beardifier_volume").orElse(null);
                        if (beardSym != null) {
                            mhBeard = linker.downcallHandle(beardSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // raw
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // volMin
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // step
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // size
                                    ValueLayout.JAVA_INT, // xOuter
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // pieces, pieceCount
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // juncs, juncCount
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS // LUTs
                            ), criticalHeap);
                        }

                        MemorySegment packFlatSym = lookup.find("pillow_pack_flat_cells").orElse(null);
                        if (packFlatSym != null) {
                            mhPackFlat = linker.downcallHandle(packFlatSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // flatIds
                                    ValueLayout.ADDRESS, // index
                                    ValueLayout.JAVA_INT, // indexLen
                                    ValueLayout.ADDRESS, // rawLongs
                                    ValueLayout.JAVA_INT // memBits
                            ), criticalHeap);
                        }

                        MemorySegment climSym = lookup.find("pillow_climate_prepare_cols_5d").orElse(null);
                        if (climSym != null) {
                            mhClimate5d = linker.downcallHandle(climSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // bounds
                                    ValueLayout.ADDRESS, // offSq
                                    ValueLayout.ADDRESS, // childStart
                                    ValueLayout.ADDRESS, // childEnd
                                    ValueLayout.JAVA_INT, // nodeCount
                                    ValueLayout.JAVA_INT, // targetDepth0
                                    ValueLayout.JAVA_INT, // targetDepth1
                                    ValueLayout.JAVA_INT, // depthHiDelta
                                    ValueLayout.ADDRESS, // exceptions
                                    ValueLayout.JAVA_INT, // excLen
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // t0..t5
                                    ValueLayout.JAVA_INT, // colCount
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // g0
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // g1
                                    ValueLayout.ADDRESS, // excD5
                                    ValueLayout.ADDRESS // prevGroupHints
                            ), criticalHeap);
                        }

                        MemorySegment climGridSym = lookup.find("pillow_climate_resolve_grid_264").orElse(null);
                        if (climGridSym != null) {
                            mhClimateGrid264 = linker.downcallHandle(climGridSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // bounds
                                    ValueLayout.ADDRESS, // offSq
                                    ValueLayout.ADDRESS, // childStart
                                    ValueLayout.ADDRESS, // childEnd
                                    ValueLayout.JAVA_INT, // nodeCount
                                    ValueLayout.JAVA_INT, // targetDepth0
                                    ValueLayout.JAVA_INT, // targetDepth1
                                    ValueLayout.JAVA_INT, // depthHiDelta
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // exceptions, excLo, excHi, excLen
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // b0..b5
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // colCount, sizeY, depth2D
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // t0..t5
                                    ValueLayout.ADDRESS, // outNodeIdx
                                    ValueLayout.ADDRESS // prevGroupHints
                            ), criticalHeap);
                        }

                        MemorySegment bfsSym = lookup.find("pillow_light_bfs_drain").orElse(null);
                        if (bfsSym != null) {
                            mhLightBfs = linker.downcallHandle(bfsSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // queue, queueCap
                                    ValueLayout.ADDRESS, // state
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // lightSlab, lightSlabCap
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // slotToSlab, secFill, dirtySlots
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // colTopSec, secKind
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // wIdxToFlatSlab, flatSlab, flatSlabCap
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // tables, tableLen
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT // counts, maxSteps
                            ), criticalHeap);
                        }

                        MemorySegment bfsV2Sym = lookup.find("pillow_light_bfs_drain_v2").orElse(null);
                        if (bfsV2Sym != null) {
                            mhLightBfsV2 = linker.downcallHandle(bfsV2Sym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // queue, queueCap
                                    ValueLayout.ADDRESS, // state
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // lightSlab, lightSlabCap
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // slotToSlab, secFill, dirtySlots
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // colTopSec, secKind
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // wIdxToFlatSlab, flatSlab, flatSlabCap
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // tables, tableLen
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // counts, maxSteps
                                    ValueLayout.ADDRESS // neighborSkyMinY (nullable)
                            ), criticalHeap);
                        }

                        MemorySegment spreadBitsSym = lookup.find("pillow_light_spread_bits").orElse(null);
                        if (spreadBitsSym != null) {
                            mhLightSpreadBits = linker.downcallHandle(spreadBitsSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // queue, state
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // lightSlab, lightSlabCap
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // slotToSlab, secFill, dirtySlots
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // colTopSec, secKind
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // wIdxToFlatSlab, flatSlab, flatSlabCap
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // damp, light class and face tables
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // counts
                                    ValueLayout.ADDRESS, // neighborSkyMinY (nullable)
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_LONG // work, workLen
                            ), criticalHeap);
                        }

                        MemorySegment packLightSym = lookup.find("pillow_pack_light_nibbles").orElse(null);
                        if (packLightSym != null) {
                            mhPackLight = linker.downcallHandle(packLightSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // src
                                    ValueLayout.JAVA_INT, // srcOff
                                    ValueLayout.ADDRESS // dst
                            ), criticalHeap);
                        }

                        MemorySegment nsVolSym = lookup.find("pillow_noise_stack_volume").orElse(null);
                        if (nsVolSym != null) {
                            mhNoiseStackVol = linker.downcallHandle(nsVolSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // raw
                                    ValueLayout.ADDRESS, // stackDesc
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBX, stepBX, sizeX
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBY, stepBY, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBZ, stepBZ, sizeZ
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // xzScale, yScale
                                    ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT // amplitude, xOuter, zeroFirst
                            ), criticalHeap);
                        }

                        MemorySegment nsVolMaskSym = lookup.find("pillow_noise_stack_volume_masked").orElse(null);
                        if (nsVolMaskSym != null) {
                            mhNoiseStackVolMasked = linker.downcallHandle(nsVolMaskSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // raw
                                    ValueLayout.ADDRESS, // stackDesc
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBX, stepBX, sizeX
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBY, stepBY, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBZ, stepBZ, sizeZ
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // xzScale, yScale
                                    ValueLayout.JAVA_FLOAT, // amplitude
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // colActiveCount, colActiveY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT // xOuter, zeroFirst
                            ), criticalHeap);
                        }

                        MemorySegment lerpSmearedSym = lookup.find("pillow_lerp_smeared_stacks").orElse(null);
                        if (lerpSmearedSym != null) {
                            mhLerpSmearedStacks = linker.downcallHandle(lerpSmearedSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // alphaOut
                                    ValueLayout.ADDRESS, // firstDesc
                                    ValueLayout.ADDRESS, // secondDesc
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBX, stepBX, sizeX
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBY, stepBY, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBZ, stepBZ, sizeZ
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // xzScale, yScale
                                    ValueLayout.JAVA_FLOAT, // amplitude
                                    ValueLayout.JAVA_INT // xOuter
                            ), criticalHeap);
                        }

                        MemorySegment nsShiftSym = lookup.find("pillow_noise_stack_shifted_y0").orElse(null);
                        if (nsShiftSym != null) {
                            mhNoiseStackShift = linker.downcallHandle(nsShiftSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // xs
                                    ValueLayout.ADDRESS, // zs
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.JAVA_INT, // count
                                    ValueLayout.ADDRESS // stackDesc
                            ), criticalHeap);
                        }

                        MemorySegment oreSym = lookup.find("pillow_ore_stamp_spheres").orElse(null);
                        if (oreSym != null) {
                            mhOreStamp = linker.downcallHandle(oreSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // spheres, oreSize
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // xStart, yStart, zStart
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // sizeXZ, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // clampMinX, clampMaxX
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // clampMinY, clampMaxY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // clampMinZ, clampMaxZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // baseSecX/Y/Z
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // secSpanX/Y/Z
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // sec0..3
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // sec4..7
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // singleSids, secAirState
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // targetSids, replSids, matchIndices, matchCount
                                    ValueLayout.JAVA_FLOAT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // discardChance, rngState, airTable
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS // outUsedOrder, outUsedCount, outStatus
                            ), criticalHeap);
                        }

                        MemorySegment aqFillSym = lookup.find("pillow_fill_mixed_section_aquifer").orElse(null);
                        if (aqFillSym != null) {
                            mhFillMixedAq = linker.downcallHandle(aqFillSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // flatIds
                                    ValueLayout.ADDRESS, // raw
                                    ValueLayout.JAVA_INT, // sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBlockX/Y/Z
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // relYStart, relYEnd
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // airAboveY, skipSamplingAboveY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // defaultId, waterId, lavaId
                                    ValueLayout.JAVA_INT, // fluidFlags
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // lavaBoundary, lavaFluidLevel
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // globalFluidLevel, globalFluidKind, wayBelowMinY
                                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, // rngSeedLo, rngSeedHi
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minGridX/Y/Z
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // gridSizeX/Y/Z
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // aquiferLocX/Y/Z
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // aquiferFluidLevel, aquiferFluidKind
                                    ValueLayout.ADDRESS, // surfaceLevelGrid
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // surfMinQX/Z, surfSizeX/Z
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // barrierStack, xzScale, yScale
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // floodedStack, xzScale, yScale
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // spreadStack, xzScale, yScale
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // lavaStack, xzScale, yScale
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // hmDone, hmOceanOut, hmWorldOut
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // postProcessXyz, postProcessCap
                                    ValueLayout.ADDRESS // cursorState
                            ), criticalHeap);
                        }

                        MemorySegment aq264Sym = lookup.find("pillow_eval_264_aquifer_chunk").orElse(null);
                        if (aq264Sym != null) {
                            mhEval264Aq = linker.downcallHandle(aq264Sym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // raw, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBlockX/Y/Z
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // airAboveY, skipSamplingAboveY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // lavaBoundary, lavaFluidLevel
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // globalFluidLevel, globalFluidKind
                                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, // rngSeedLo, rngSeedHi
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minGridX/Y/Z
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // gridSizeX/Y/Z
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // aquiferLocX/Y/Z
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // aquiferFluidLevel, aquiferFluidKind
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // surfaceLevelGrid + dims
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // barrierStack + scales
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // floodedStack, spreadStack, lavaStack
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // shiftStack, erosionStack
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // fluidScales8, wayBelowMinY, exclMode
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minSecY, secCount
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // outColumnMaxYs, outBlocks, outColHasFluids, outSectionSolidCounts
                                    ValueLayout.ADDRESS // cursorState
                            ), criticalHeap);
                        }

                        MemorySegment ore264Sym = lookup.find("pillow_ore_stamp_columns_264").orElse(null);
                        if (ore264Sym != null) {
                            mhOreCols264 = linker.downcallHandle(ore264Sym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // coords, oreSize
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // maxRadius, distPerStep
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minWorldY, maxWorldY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // xStart, zStart, sizeXZ
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // minYCol, maxYCol
                                    ValueLayout.ADDRESS // outBounds4
                            ), criticalHeap);
                        }

                        MemorySegment orePlace264Sym = lookup.find("pillow_ore_place_columns_264").orElse(null);
                        if (orePlace264Sym != null) {
                            mhOrePlaceCols264 = linker.downcallHandle(orePlace264Sym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // minYCol, maxYCol
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // xStart, zStart, sizeXZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minRelX..maxRelZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // baseSecX/Y/Z
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // secSpanX/Y/Z
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // sec0..3
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // sec4..7
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // singleSids, secAirState
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // targetSids, replSids, matchIndices, matchCount
                                    ValueLayout.JAVA_FLOAT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // discardChance, rngState, airTable
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS // outUsedOrder, outUsedCount, outStatus
                            ), criticalHeap);
                        }

                        MemorySegment ore264ClipSym = lookup.find("pillow_ore_stamp_columns_264_clipped").orElse(null);
                        if (ore264ClipSym != null) {
                            mhOreCols264Clipped = linker.downcallHandle(ore264ClipSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, // coords, oreSize
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // maxRadius, distPerStep
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minWorldY, maxWorldY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // xStart, zStart, sizeXZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // clipMinX, clipMaxX
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // clipMinZ, clipMaxZ
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // minYCol, maxYCol
                                    ValueLayout.ADDRESS // outBounds11
                            ), criticalHeap);
                        }

                        MemorySegment biomes264Sym = lookup.find("pillow_fill_264_biomes").orElse(null);
                        if (biomes264Sym != null) {
                            mhFill264Biomes = linker.downcallHandle(biomes264Sym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // cellBiomeIdx
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minQuartX, secMinQuartY, minQuartZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // minBlockX, minBlockY, minBlockZ
                                    ValueLayout.JAVA_LONG, // fiddleSeed
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // origBits, initialBiomeIdx
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS // outPaletteOrder, outPaletteSize, outRawLongs
                            ), criticalHeap);
                        }

                        MemorySegment fillSub264Sym = lookup.find("pillow_fill_sub_section_264").orElse(null);
                        if (fillSub264Sym != null) {
                            mhFillSubSec264 = linker.downcallHandle(fillSub264Sym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // flat, nativeBlocks
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // nativeSizeY, secRelY, fbSid, waterSid
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // hasGrad, gradSid, gradBeforeBands
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, // secBot, trueY, falseY, gradProbs16
                                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // rngSeedLo, rngSeedHi, chunkMinX, chunkMinZ
                                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // bandCount, bandNoise, bandBiomeMask
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // bandMin, bandMax, bandSid
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS // outLavaIdx, outFluidIdx, outStats
                            ), criticalHeap);
                        }

                        MemorySegment minmaxSym = lookup.find("pillow_density_minmax").orElse(null);
                        if (minmaxSym != null) {
                            mhDensityMinMax = linker.downcallHandle(minmaxSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, // out, rhs
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // columns, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // y0, subSizeY
                                    ValueLayout.JAVA_INT // isMax
                            ), criticalHeap);
                        }

                        MemorySegment lerpSym = lookup.find("pillow_density_lerp").orElse(null);
                        if (lerpSym != null) {
                            mhDensityLerp = linker.downcallHandle(lerpSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // out, b1, b2
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // columns, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // y0, subSizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT // mode, constVal
                            ), criticalHeap);
                        }

                        MemorySegment rangeShrunkSym = lookup.find("pillow_range_choice_blend_shrunk").orElse(null);
                        if (rangeShrunkSym != null) {
                            mhRangeBlendShrunk = linker.downcallHandle(rangeShrunkSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, // in, subVals, out
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // columns, sizeY
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // y0, subSizeY
                                    ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_INT // minInc, maxExc, writeWhenInRange
                            ), criticalHeap);
                        }

                        MemorySegment rangeScanSym = lookup.find("pillow_range_scan_y").orElse(null);
                        if (rangeScanSym != null) {
                            mhRangeScanY = linker.downcallHandle(rangeScanSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // in
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // columns, sizeY
                                    ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, // minInc, maxExc
                                    ValueLayout.ADDRESS // out4
                            ), criticalHeap);
                        }

                        MemorySegment legacyNormSym = lookup.find("pillow_normal_noise_y_slice_d").orElse(null);
                        if (legacyNormSym != null) {
                            mhLegacyNormalYSliceD = linker.downcallHandle(legacyNormSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.ADDRESS, // descPtr
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, // baseX, baseZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // y0, yStep, count
                                    ValueLayout.JAVA_DOUBLE // yScale
                            ), criticalHeap);
                        }

                        MemorySegment legacyBlendSym = lookup.find("pillow_blended_noise_y_slice_d").orElse(null);
                        if (legacyBlendSym != null) {
                            mhLegacyBlendedYSliceD = linker.downcallHandle(legacyBlendSym, FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS, // out
                                    ValueLayout.ADDRESS, // descPtr
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // blockX, blockZ
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT // y0, yStep, count
                            ), criticalHeap);
                        }

                        MemorySegment carveCaveSym = lookup.find("pillow_carve_cave_branch").orElse(null);
                        if (carveCaveSym != null) {
                            mhCarveCaveBranch = linker.downcallHandle(carveCaveSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_DOUBLE,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS
                            ), criticalHeap);
                        }

                        MemorySegment carveOverlaySym = lookup.find("pillow_apply_carving_overlay_264").orElse(null);
                        if (carveOverlaySym != null) {
                            mhApplyCarvingOverlay264 = linker.downcallHandle(carveOverlaySym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS
                            ), criticalHeap);
                        }

                        MemorySegment lz4CompSym = lookup.find("pillow_lz4_compress_framed").orElse(null);
                        if (lz4CompSym != null) {
                            mhLz4CompressFramed = linker.downcallHandle(lz4CompSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT
                            ), criticalHeap);
                        }

                        MemorySegment lightSkySym = lookup.find("pillow_light_sky_self_sources").orElse(null);
                        if (lightSkySym != null) {
                            mhLightSkySelfSources = linker.downcallHandle(lightSkySym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS
                            ), criticalHeap);
                        }

                        resolvedLookup = lookup;
                        ok = true;
                        if ((isa & ISA_AVX512) != 0) {
                            backend = "native-avx512";
                        } else if ((isa & ISA_AVX2) != 0) {
                            backend = "native-avx2";
                        } else if ((isa & ISA_NEON) != 0) {
                            backend = "native-neon";
                        } else {
                            backend = "native-sse2";
                        }
                    }
                }
            } catch (Throwable t) {
                com.mojang.logging.LogUtils.getLogger().warn("Cannot use the bundled native library, so slower Java code runs instead. If the temporary folder does not allow programs to run, set -Djava.io.tmpdir to one that does", t);
                ok = false;
                isa = 0;
                resolvedLookup = null;
                mhVol = null;
                mhMask = null;
                mhShift = null;
                mhClimateGrid264 = null;
                mhRangeBlend = null;
                mhTrilinear = null;
                mhTrilinearClippedY = null;
                mhUnpack4 = null;
                mhUpscale484 = null;
                mhUpscale484Unal = null;
                mhUpscale484Sq = null;
                mhUpscale484UnalSq = null;
                mhUpscale2d = null;
                mhSqueeze = null;
                mhBeard = null;
                mhPackFlat = null;
                mhClimate5d = null;
                mhLightBfs = null;
                mhLightBfsV2 = null;
                mhLightSpreadBits = null;
                mhLightSkySelfSources = null;
                mhPackLight = null;
                mhNoiseStackVol = null;
                mhNoiseStackVolMasked = null;
                mhLerpSmearedStacks = null;
                mhNoiseStackShift = null;
                mhFillMixedAq = null;
                mhOreStamp = null;
                mhEval264Aq = null;
                mhOreCols264 = null;
                mhOreCols264Clipped = null;
                mhOrePlaceCols264 = null;
                mhCarveCaveBranch = null;
                mhApplyCarvingOverlay264 = null;
                mhFill264Biomes = null;
                mhFillSubSec264 = null;
                mhDensityMinMax = null;
                mhDensityLerp = null;
                mhRangeBlendShrunk = null;
                mhRangeScanY = null;
                mhLegacyNormalYSliceD = null;
                mhLegacyBlendedYSliceD = null;
                mhLz4CompressFramed = null;
            }
        }

        AVAILABLE = ok;
        ISA_MASK = isa;
        ACTIVE_BACKEND = backend;
        SYMBOL_LOOKUP = resolvedLookup;
        MH_PERLIN_VOL_3D = mhVol;
        MH_SMEARED_MASKED = mhMask;
        MH_PERLIN_SHIFTED_Y0 = mhShift;
        MH_RANGE_BLEND_CONST = mhRangeBlend;
        MH_TRILINEAR_4X8X4 = mhTrilinear;
        MH_TRILINEAR_4X8X4_CLIPPED_Y = mhTrilinearClippedY;
        MH_BITSTORAGE_UNPACK4 = mhUnpack4;
        MH_UPSCALE_4X8X4 = mhUpscale484;
        MH_UPSCALE_4X8X4_UNALIGNED_Y = mhUpscale484Unal;
        MH_UPSCALE_4X8X4_SQUEEZE = mhUpscale484Sq;
        MH_UPSCALE_4X8X4_UNALIGNED_Y_SQUEEZE = mhUpscale484UnalSq;
        MH_UPSCALE_2D_4X4 = mhUpscale2d;
        MH_UNARY_SQUEEZE = mhSqueeze;
        MH_BEARDIFIER_VOL = mhBeard;
        MH_PACK_FLAT_CELLS = mhPackFlat;
        MH_CLIMATE_COLS_5D = mhClimate5d;
        MH_CLIMATE_RESOLVE_GRID_264 = mhClimateGrid264;
        MH_LIGHT_BFS_DRAIN = mhLightBfs;
        MH_LIGHT_BFS_DRAIN_V2 = mhLightBfsV2;
        MH_LIGHT_SPREAD_BITS = mhLightSpreadBits;
        MH_LIGHT_SKY_SELF_SOURCES = mhLightSkySelfSources;
        MH_PACK_LIGHT_NIBBLES = mhPackLight;
        MH_NOISE_STACK_VOL = mhNoiseStackVol;
        MH_NOISE_STACK_VOL_MASKED = mhNoiseStackVolMasked;
        MH_LERP_SMEARED_STACKS = mhLerpSmearedStacks;
        MH_NOISE_STACK_SHIFTED_Y0 = mhNoiseStackShift;
        MH_FILL_MIXED_AQUIFER = mhFillMixedAq;
        MH_ORE_STAMP_SPHERES = mhOreStamp;
        MH_EVAL_264_AQUIFER_CHUNK = mhEval264Aq;
        MH_ORE_STAMP_COLS_264 = mhOreCols264;
        MH_ORE_STAMP_COLS_264_CLIPPED = mhOreCols264Clipped;
        MH_ORE_PLACE_COLS_264 = mhOrePlaceCols264;
        MH_CARVE_CAVE_BRANCH = mhCarveCaveBranch;
        MH_APPLY_CARVING_OVERLAY_264 = mhApplyCarvingOverlay264;
        MH_FILL_264_BIOMES = mhFill264Biomes;
        MH_FILL_SUB_SEC_264 = mhFillSubSec264;
        MH_DENSITY_MINMAX = mhDensityMinMax;
        MH_DENSITY_LERP = mhDensityLerp;
        MH_RANGE_BLEND_SHRUNK = mhRangeBlendShrunk;
        MH_RANGE_SCAN_Y = mhRangeScanY;
        MH_LEGACY_NORMAL_Y_SLICE_D = mhLegacyNormalYSliceD;
        MH_LEGACY_BLENDED_Y_SLICE_D = mhLegacyBlendedYSliceD;
        MH_LZ4_COMPRESS_FRAMED = mhLz4CompressFramed;
    }

    static @org.jspecify.annotations.Nullable SymbolLookup symbolLookup() {
        return SYMBOL_LOOKUP;
    }

    private PillowNativeSimd() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static boolean hasRangeBlendConst() {
        return AVAILABLE && MH_RANGE_BLEND_CONST != null;
    }

    public static boolean hasTrilinear4x8x4() {
        return AVAILABLE && MH_TRILINEAR_4X8X4 != null;
    }

    public static boolean hasTrilinear4x8x4ClippedY() {
        return AVAILABLE && MH_TRILINEAR_4X8X4_CLIPPED_Y != null;
    }

    /**
     * Profile-guided gate: AVX2 delivers ~2.1x over Java C2 for 4x8x4 trilinear interpolation,
     * while ARM64 Cortex-A72 NEON is memory-bound near parity (~0.97x) so non-AVX2 stays in Java.
     */
    public static boolean preferTrilinear4x8x4() {
        return AVAILABLE && MH_TRILINEAR_4X8X4 != null && (ISA_MASK & ISA_AVX2) != 0;
    }

    public static boolean preferTrilinear4x8x4ClippedY() {
        return AVAILABLE && MH_TRILINEAR_4X8X4_CLIPPED_Y != null && (ISA_MASK & ISA_AVX2) != 0;
    }

    public static boolean hasBitStorageUnpack4() {
        return AVAILABLE && MH_BITSTORAGE_UNPACK4 != null;
    }

    public static boolean hasUpscale4x8x4() {
        return AVAILABLE && MH_UPSCALE_4X8X4 != null;
    }

    public static boolean hasUpscale4x8x4UnalignedY() {
        return AVAILABLE && MH_UPSCALE_4X8X4_UNALIGNED_Y != null;
    }

    public static boolean hasUpscale4x8x4Squeeze() {
        return AVAILABLE && MH_UPSCALE_4X8X4_SQUEEZE != null;
    }

    public static boolean hasUpscale4x8x4UnalignedYSqueeze() {
        return AVAILABLE && MH_UPSCALE_4X8X4_UNALIGNED_Y_SQUEEZE != null;
    }

    public static boolean hasCarveCaveBranch() {
        return AVAILABLE && MH_CARVE_CAVE_BRANCH != null;
    }

    public static boolean hasApplyCarvingOverlay264() {
        return AVAILABLE && MH_APPLY_CARVING_OVERLAY_264 != null;
    }

    public static boolean hasLz4CompressFramed() {
        return AVAILABLE && MH_LZ4_COMPRESS_FRAMED != null;
    }

    public static boolean hasUpscaleBilinear2d4x4() {
        return AVAILABLE && MH_UPSCALE_2D_4X4 != null;
    }

    public static boolean hasUnarySqueeze() {
        return AVAILABLE && MH_UNARY_SQUEEZE != null;
    }

    public static boolean hasBeardifierVolume() {
        return AVAILABLE && MH_BEARDIFIER_VOL != null;
    }

    public static boolean hasPackFlatCells() {
        return AVAILABLE && MH_PACK_FLAT_CELLS != null;
    }

    public static boolean hasClimateCols5d() {
        return AVAILABLE && MH_CLIMATE_COLS_5D != null;
    }

    public static boolean hasClimateResolveGrid264() {
        return AVAILABLE && MH_CLIMATE_RESOLVE_GRID_264 != null;
    }

    public static boolean hasLightBfsDrain() {
        return AVAILABLE && MH_LIGHT_BFS_DRAIN != null;
    }

    public static boolean hasLightSpreadBits() {
        return AVAILABLE && MH_LIGHT_SPREAD_BITS != null;
    }

    public static boolean hasLightSkySelfSources() {
        return AVAILABLE && MH_LIGHT_SKY_SELF_SOURCES != null;
    }

    public static boolean hasPackLightNibbles() {
        return AVAILABLE && MH_PACK_LIGHT_NIBBLES != null;
    }

    public static boolean hasNoiseStackVolume() {
        return AVAILABLE && MH_NOISE_STACK_VOL != null;
    }

    public static boolean hasNoiseStackVolumeMasked() {
        return AVAILABLE && MH_NOISE_STACK_VOL_MASKED != null;
    }

    public static boolean hasLerpSmearedStacks() {
        return AVAILABLE && MH_LERP_SMEARED_STACKS != null;
    }

    public static boolean hasNoiseStackShiftedY0() {
        return AVAILABLE && MH_NOISE_STACK_SHIFTED_Y0 != null;
    }

    public static boolean hasFillMixedSectionAquifer() {
        return AVAILABLE && MH_FILL_MIXED_AQUIFER != null;
    }

    public static boolean hasOreStampSpheres() {
        return AVAILABLE && MH_ORE_STAMP_SPHERES != null;
    }

    public static boolean hasEval264AquiferChunk() {
        return AVAILABLE && MH_EVAL_264_AQUIFER_CHUNK != null;
    }

    public static boolean hasOreStampColumns264() {
        return AVAILABLE && MH_ORE_STAMP_COLS_264 != null;
    }

    public static boolean hasOrePlaceColumns264() {
        return AVAILABLE && MH_ORE_PLACE_COLS_264 != null;
    }

    public static boolean hasOreStampColumns264Clipped() {
        return AVAILABLE && MH_ORE_STAMP_COLS_264_CLIPPED != null;
    }

    public static boolean hasFill264Biomes() {
        return AVAILABLE && MH_FILL_264_BIOMES != null;
    }

    public static boolean hasFillSubSection264() {
        return AVAILABLE && MH_FILL_SUB_SEC_264 != null;
    }

    public static boolean hasDensityMinMax() {
        return AVAILABLE && MH_DENSITY_MINMAX != null;
    }

    public static boolean hasDensityLerp() {
        return AVAILABLE && MH_DENSITY_LERP != null;
    }

    public static boolean hasRangeChoiceBlendShrunk() {
        return AVAILABLE && MH_RANGE_BLEND_SHRUNK != null;
    }

    public static boolean hasRangeScanY() {
        return AVAILABLE && MH_RANGE_SCAN_Y != null;
    }

    private static final long OCTAVE_STRIDE_BYTES = 20544L;

    /**
     * Opaque, immutable, GC-managed off-heap descriptor for multi-octave native noise stacks.
     * Allocated on {@link Arena#ofAuto()} so native memory is automatically reclaimed when
     * worlds unload or reload, and wrapped read-only after validating all permutation tables.
     */
    public static final class NoiseStackDesc {
        private final MemorySegment segment;
        private final int octaveCount;
        private final boolean purePerlin;

        private NoiseStackDesc(MemorySegment segment, int octaveCount, boolean purePerlin) {
            this.segment = segment;
            this.octaveCount = octaveCount;
            this.purePerlin = purePerlin;
        }

        public int octaveCount() {
            return this.octaveCount;
        }

        public boolean isPurePerlin() {
            return this.purePerlin;
        }
    }

    public static @org.jspecify.annotations.Nullable NoiseStackDesc allocateNoiseStackDesc(
            int octaveCount,
            double[] freqs, float[] amps,
            double[] offX, double[] offY, double[] offZ,
            float[] y0Smooth, int[] y0Floor,
            int[][] perm512, float[][] permGx, float[][] permGy, float[][] permGz,
            int[][] p0, int[][] p1, float[][] g4) {
        return allocateNoiseStackDesc(octaveCount, freqs, amps, offX, offY, offZ, null,
                y0Smooth, y0Floor, perm512, permGx, permGy, permGz, p0, p1, g4);
    }

    public static @org.jspecify.annotations.Nullable NoiseStackDesc allocateNoiseStackDesc(
            int octaveCount,
            double[] freqs, float[] amps,
            double[] offX, double[] offY, double[] offZ,
            double @org.jspecify.annotations.Nullable [] fudgeYScales,
            float[] y0Smooth, int[] y0Floor,
            int[][] perm512, float[][] permGx, float[][] permGy, float[][] permGz,
            int[][] p0, int[][] p1, float[][] g4) {
        if (!AVAILABLE || octaveCount <= 0 || octaveCount > MAX_NOISE_STACK_OCTAVES) {
            return null;
        }
        Objects.requireNonNull(freqs, "freqs");
        Objects.requireNonNull(amps, "amps");
        Objects.requireNonNull(offX, "offX");
        Objects.requireNonNull(offY, "offY");
        Objects.requireNonNull(offZ, "offZ");
        Objects.requireNonNull(y0Smooth, "y0Smooth");
        Objects.requireNonNull(y0Floor, "y0Floor");
        Objects.requireNonNull(perm512, "perm512");
        Objects.requireNonNull(permGx, "permGx");
        Objects.requireNonNull(permGy, "permGy");
        Objects.requireNonNull(permGz, "permGz");
        Objects.requireNonNull(p0, "p0");
        Objects.requireNonNull(p1, "p1");
        Objects.requireNonNull(g4, "g4");
        if (freqs.length < octaveCount || amps.length < octaveCount
                || offX.length < octaveCount || offY.length < octaveCount || offZ.length < octaveCount
                || (fudgeYScales != null && fudgeYScales.length < octaveCount)
                || y0Smooth.length < octaveCount || y0Floor.length < octaveCount
                || perm512.length < octaveCount || permGx.length < octaveCount
                || permGy.length < octaveCount || permGz.length < octaveCount
                || p0.length < octaveCount || p1.length < octaveCount || g4.length < octaveCount) {
            throw new IllegalArgumentException("Octave array lengths too small for allocateNoiseStackDesc");
        }
        long totalBytes = 8L + (long) octaveCount * OCTAVE_STRIDE_BYTES;
        MemorySegment seg = Arena.ofAuto().allocate(totalBytes, 16L);
        seg.set(ValueLayout.JAVA_INT, 0L, octaveCount);
        boolean purePerlin = true;
        boolean stdGrad = true;
        // Single-pass copy-and-validate into private off-heap memory eliminates any TOCTOU concurrent mutation window.
        for (int o = 0; o < octaveCount; ++o) {
            int[] p512 = Objects.requireNonNull(perm512[o], "perm512[o]");
            float[] gx = Objects.requireNonNull(permGx[o], "permGx[o]");
            float[] gy = Objects.requireNonNull(permGy[o], "permGy[o]");
            float[] gz = Objects.requireNonNull(permGz[o], "permGz[o]");
            int[] tp0 = Objects.requireNonNull(p0[o], "p0[o]");
            int[] tp1 = Objects.requireNonNull(p1[o], "p1[o]");
            float[] tg4 = Objects.requireNonNull(g4[o], "g4[o]");
            if (p512.length < 512 || gx.length < 512 || gy.length < 512 || gz.length < 512
                    || tp0.length < 257 || tp1.length < 257 || tg4.length < 2048) {
                throw new IllegalArgumentException("Octave table too small at octave " + o);
            }
            double fudgeVal = fudgeYScales != null ? fudgeYScales[o] : 0.0D;
            if (!(fudgeVal == 0.0D)) {
                purePerlin = false;
            }
            long base = 8L + (long) o * OCTAVE_STRIDE_BYTES;
            seg.set(ValueLayout.JAVA_DOUBLE, base + 0L, freqs[o]);
            seg.set(ValueLayout.JAVA_DOUBLE, base + 8L, offX[o]);
            seg.set(ValueLayout.JAVA_DOUBLE, base + 16L, offY[o]);
            seg.set(ValueLayout.JAVA_DOUBLE, base + 24L, offZ[o]);
            seg.set(ValueLayout.JAVA_DOUBLE, base + 32L, fudgeVal);
            seg.set(ValueLayout.JAVA_FLOAT, base + 40L, amps[o]);
            seg.set(ValueLayout.JAVA_FLOAT, base + 44L, y0Smooth[o]);
            seg.set(ValueLayout.JAVA_INT, base + 48L, y0Floor[o]);
            seg.set(ValueLayout.JAVA_INT, base + 52L, 0);
            for (int i = 0; i < 512; ++i) {
                int v = p512[i];
                if ((v & ~255) != 0) {
                    throw new IllegalArgumentException("perm512 value out of [0..255] at octave " + o + " index " + i);
                }
                if (stdGrad) {
                    int h = v & 15;
                    if (Float.floatToRawIntBits(gx[i]) != STD_GRAD_X_BITS[h]
                            || Float.floatToRawIntBits(gy[i]) != STD_GRAD_Y_BITS[h]
                            || Float.floatToRawIntBits(gz[i]) != STD_GRAD_Z_BITS[h]) {
                        stdGrad = false;
                    }
                }
                seg.set(ValueLayout.JAVA_INT, base + 56L + ((long) i << 2), v);
            }
            MemorySegment.copy(gx, 0, seg, ValueLayout.JAVA_FLOAT, base + 2104L, 512);
            MemorySegment.copy(gy, 0, seg, ValueLayout.JAVA_FLOAT, base + 4152L, 512);
            MemorySegment.copy(gz, 0, seg, ValueLayout.JAVA_FLOAT, base + 6200L, 512);
            for (int i = 0; i < 257; ++i) {
                int v0 = tp0[i];
                int v1 = tp1[i];
                if ((v0 & ~255) != 0 || (v1 & ~255) != 0) {
                    throw new IllegalArgumentException("p0/p1 value out of [0..255] at octave " + o + " index " + i);
                }
                seg.set(ValueLayout.JAVA_INT, base + 8248L + ((long) i << 2), v0);
                seg.set(ValueLayout.JAVA_INT, base + 9276L + ((long) i << 2), v1);
            }
            MemorySegment.copy(tg4, 0, seg, ValueLayout.JAVA_FLOAT, base + 10304L, 2048);
            // Wave 10A: paired perm512 entries ((p[i]&255) | ((p[i+1]&255)<<8)) halve AVX-512 gathers from 12 -> 6!
            for (int i = 0; i < 512; ++i) {
                int pair = (p512[i] & 255) | (i < 511 ? ((p512[i + 1] & 255) << 8) : 0);
                seg.set(ValueLayout.JAVA_INT, base + 18496L + ((long) i << 2), pair);
            }
        }
        seg.set(ValueLayout.JAVA_INT, 4L, (purePerlin ? NOISE_FLAG_PURE_PERLIN : 0) | (stdGrad ? NOISE_FLAG_STD_GRAD : 0));
        return new NoiseStackDesc(seg.asReadOnly(), octaveCount, purePerlin);
    }

    public static void noiseStackVolume(
            float[] raw, NoiseStackDesc stackDesc,
            int minBX, int stepBX, int sizeX,
            int minBY, int stepBY, int sizeY,
            int minBZ, int stepBZ, int sizeZ,
            double xzScale, double yScale, float amplitude, boolean xOuter) {
        noiseStackVolume(raw, stackDesc, minBX, stepBX, sizeX, minBY, stepBY, sizeY, minBZ, stepBZ, sizeZ,
                xzScale, yScale, amplitude, xOuter, false);
    }

    public static void noiseStackVolumeSegments(
            float[] raw, MemorySegment rawSeg, NoiseStackDesc stackDesc,
            int minBX, int stepBX, int sizeX,
            int minBY, int stepBY, int sizeY,
            int minBZ, int stepBZ, int sizeZ,
            double xzScale, double yScale, float amplitude, boolean xOuter, boolean zeroFirst) {
        if (!AVAILABLE || MH_NOISE_STACK_VOL == null) {
            throw new IllegalStateException("PillowNativeSimd noiseStackVolume is not available");
        }
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || sizeX > 64 || sizeZ > 64 || sizeY > 512) {
            throw new IllegalArgumentException("Invalid noiseStackVolume dimensions");
        }
        long vol = (long) sizeX * (long) sizeY * (long) sizeZ;
        if (vol > raw.length || vol > MAX_CRITICAL_VOLUME
                || vol * (long) stackDesc.octaveCount > MAX_CRITICAL_NOISE_STACK_WORK) {
            throw new IllegalArgumentException("Volume or octave work exceeds bounds: vol=" + vol + " octaves=" + stackDesc.octaveCount);
        }
        try {
            MH_NOISE_STACK_VOL.invokeExact(
                    rawSeg, stackDesc.segment,
                    minBX, stepBX, sizeX,
                    minBY, stepBY, sizeY,
                    minBZ, stepBZ, sizeZ,
                    xzScale, yScale, amplitude, xOuter ? 1 : 0, zeroFirst ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_noise_stack_volume failed", t);
        }
    }

    public static void noiseStackVolume(
            float[] raw, NoiseStackDesc stackDesc,
            int minBX, int stepBX, int sizeX,
            int minBY, int stepBY, int sizeY,
            int minBZ, int stepBZ, int sizeZ,
            double xzScale, double yScale, float amplitude, boolean xOuter, boolean zeroFirst) {
        if (!AVAILABLE || MH_NOISE_STACK_VOL == null) {
            throw new IllegalStateException("PillowNativeSimd noiseStackVolume is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(stackDesc, "stackDesc");
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || sizeX > 64 || sizeZ > 64 || sizeY > 512) {
            throw new IllegalArgumentException("Invalid noiseStackVolume dimensions");
        }
        long vol = (long) sizeX * (long) sizeY * (long) sizeZ;
        if (vol > raw.length || vol > MAX_CRITICAL_VOLUME
                || vol * (long) stackDesc.octaveCount > MAX_CRITICAL_NOISE_STACK_WORK) {
            throw new IllegalArgumentException("Volume or octave work exceeds bounds: vol=" + vol + " octaves=" + stackDesc.octaveCount);
        }
        try {
            MH_NOISE_STACK_VOL.invokeExact(
                    MemorySegment.ofArray(raw), stackDesc.segment,
                    minBX, stepBX, sizeX,
                    minBY, stepBY, sizeY,
                    minBZ, stepBZ, sizeZ,
                    xzScale, yScale, amplitude, xOuter ? 1 : 0, zeroFirst ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_noise_stack_volume failed", t);
        }
    }

    public static void noiseStackVolumeMaskedSegments(
            float[] raw, MemorySegment rawSeg, NoiseStackDesc stackDesc,
            int minBX, int stepBX, int sizeX,
            int minBY, int stepBY, int sizeY,
            int minBZ, int stepBZ, int sizeZ,
            double xzScale, double yScale, float amplitude,
            ActiveMask activeMask, boolean xOuter, boolean zeroFirst) {
        if (!AVAILABLE || MH_NOISE_STACK_VOL_MASKED == null) {
            throw new IllegalStateException("PillowNativeSimd noiseStackVolumeMasked is not available");
        }
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || sizeX > 64 || sizeZ > 64 || sizeY > 512) {
            throw new IllegalArgumentException("Invalid noiseStackVolumeMasked dimensions");
        }
        if (Thread.currentThread() != activeMask.owner) {
            throw new IllegalStateException("ActiveMask is thread-confined");
        }
        if (activeMask.sizeX != sizeX || activeMask.sizeY != sizeY || activeMask.sizeZ != sizeZ) {
            throw new IllegalArgumentException("ActiveMask dimensions do not match volume");
        }
        long vol = (long) sizeX * (long) sizeY * (long) sizeZ;
        if (vol > raw.length || vol > MAX_CRITICAL_VOLUME
                || vol * (long) stackDesc.octaveCount > MAX_CRITICAL_NOISE_STACK_WORK) {
            throw new IllegalArgumentException("Masked volume or octave work exceeds bounds: vol=" + vol + " octaves=" + stackDesc.octaveCount);
        }
        try {
            MH_NOISE_STACK_VOL_MASKED.invokeExact(
                    rawSeg, stackDesc.segment,
                    minBX, stepBX, sizeX,
                    minBY, stepBY, sizeY,
                    minBZ, stepBZ, sizeZ,
                    xzScale, yScale, amplitude,
                    MemorySegment.ofArray(activeMask.counts),
                    MemorySegment.ofArray(activeMask.activeY),
                    xOuter ? 1 : 0, zeroFirst ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_noise_stack_volume_masked failed", t);
        }
    }

    public static int lerpSmearedStacksSegments(
            float[] alphaOut, MemorySegment alphaOutSeg,
            NoiseStackDesc firstDesc, NoiseStackDesc secondDesc,
            int minBX, int stepBX, int sizeX,
            int minBY, int stepBY, int sizeY,
            int minBZ, int stepBZ, int sizeZ,
            double xzScale, double yScale, float amplitude, boolean xOuter) {
        if (!AVAILABLE || MH_LERP_SMEARED_STACKS == null) {
            return -1;
        }
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || sizeX > 64 || sizeZ > 64 || sizeY > 512) {
            return -1;
        }
        int cols = sizeX * sizeZ;
        long vol = (long) cols * (long) sizeY;
        if (cols > 256 || vol <= 0L || vol > 2048L || vol > alphaOut.length) {
            return -1;
        }
        try {
            return (int) MH_LERP_SMEARED_STACKS.invokeExact(
                    alphaOutSeg, firstDesc.segment, secondDesc.segment,
                    minBX, stepBX, sizeX,
                    minBY, stepBY, sizeY,
                    minBZ, stepBZ, sizeZ,
                    xzScale, yScale, amplitude, xOuter ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_lerp_smeared_stacks failed", t);
        }
    }

    public static void noiseStackVolumeMasked(
            float[] raw, NoiseStackDesc stackDesc,
            int minBX, int stepBX, int sizeX,
            int minBY, int stepBY, int sizeY,
            int minBZ, int stepBZ, int sizeZ,
            double xzScale, double yScale, float amplitude,
            ActiveMask activeMask, boolean xOuter, boolean zeroFirst) {
        if (!AVAILABLE || MH_NOISE_STACK_VOL_MASKED == null) {
            throw new IllegalStateException("PillowNativeSimd noiseStackVolumeMasked is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(stackDesc, "stackDesc");
        Objects.requireNonNull(activeMask, "activeMask");
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || sizeX > 64 || sizeZ > 64 || sizeY > 512) {
            throw new IllegalArgumentException("Invalid noiseStackVolumeMasked dimensions");
        }
        if (Thread.currentThread() != activeMask.owner) {
            throw new IllegalStateException("ActiveMask is thread-confined");
        }
        if (activeMask.sizeX != sizeX || activeMask.sizeY != sizeY || activeMask.sizeZ != sizeZ) {
            throw new IllegalArgumentException("ActiveMask dimensions do not match volume");
        }
        long vol = (long) sizeX * (long) sizeY * (long) sizeZ;
        if (vol > raw.length || vol > MAX_CRITICAL_VOLUME
                || vol * (long) stackDesc.octaveCount > MAX_CRITICAL_NOISE_STACK_WORK) {
            throw new IllegalArgumentException("Masked volume or octave work exceeds bounds: vol=" + vol + " octaves=" + stackDesc.octaveCount);
        }
        try {
            MH_NOISE_STACK_VOL_MASKED.invokeExact(
                    MemorySegment.ofArray(raw), stackDesc.segment,
                    minBX, stepBX, sizeX,
                    minBY, stepBY, sizeY,
                    minBZ, stepBZ, sizeZ,
                    xzScale, yScale, amplitude,
                    MemorySegment.ofArray(activeMask.counts),
                    MemorySegment.ofArray(activeMask.activeY),
                    xOuter ? 1 : 0, zeroFirst ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_noise_stack_volume_masked failed", t);
        }
    }

    public static int oreStampSpheres(
            double[] spheres, int oreSize,
            int xStart, int yStart, int zStart, int sizeXZ, int sizeY,
            int clampMinX, int clampMaxX, int clampMinY, int clampMaxY, int clampMinZ, int clampMaxZ,
            int baseSecX, int baseSecY, int baseSecZ, int secSpanX, int secSpanY, int secSpanZ,
            short @org.jspecify.annotations.Nullable [][] secFlats,
            int[] singleSids, byte[] secAirState,
            short[] targetSids, short[] replSids, byte[] matchIndices, int matchCount,
            float discardChance, long @org.jspecify.annotations.Nullable [] rngState,
            byte @org.jspecify.annotations.Nullable [] airTable,
            byte[] outUsedOrder, int[] outUsedCount, int[] outStatus) {
        if (!AVAILABLE || MH_ORE_STAMP_SPHERES == null) {
            throw new IllegalStateException("PillowNativeSimd oreStampSpheres is not available");
        }
        Objects.requireNonNull(spheres, "spheres");
        Objects.requireNonNull(secFlats, "secFlats");
        Objects.requireNonNull(singleSids, "singleSids");
        Objects.requireNonNull(secAirState, "secAirState");
        Objects.requireNonNull(targetSids, "targetSids");
        Objects.requireNonNull(replSids, "replSids");
        Objects.requireNonNull(matchIndices, "matchIndices");
        Objects.requireNonNull(outUsedOrder, "outUsedOrder");
        Objects.requireNonNull(outUsedCount, "outUsedCount");
        Objects.requireNonNull(outStatus, "outStatus");
        boolean checkAirExposure = discardChance > 0.0F;
        boolean probabilisticAir = discardChance > 0.0F && discardChance < 1.0F;
        if (oreSize <= 0 || oreSize > 128 || spheres.length < oreSize * 4
                || sizeXZ < 0 || sizeXZ > 64 || sizeY < 0 || sizeY > 512
                || matchCount <= 0 || matchCount > 32
                || targetSids.length < matchCount || replSids.length < matchCount || matchIndices.length < matchCount
                || secFlats.length < 8 || singleSids.length < 8 || secAirState.length < 8
                || outUsedOrder.length < 256 || outUsedCount.length < 8 || outStatus.length < 2
                || (checkAirExposure && (airTable == null || airTable.length < 65536))
                || (probabilisticAir && (rngState == null || rngState.length < 2))) {
            throw new IllegalArgumentException("Invalid arguments for oreStampSpheres");
        }
        for (int m = 0; m < matchCount; ++m) {
            int mi = matchIndices[m] & 0xFF;
            if (mi >= 32) {
                throw new IllegalArgumentException("matchIndices[" + m + "] out of range [0..31]: " + mi);
            }
        }
        if (secSpanX <= 0 || secSpanY <= 0 || secSpanZ <= 0) {
            throw new IllegalArgumentException("Invalid non-positive section span for oreStampSpheres");
        }
        int numSecs = Math.multiplyExact(Math.multiplyExact(secSpanX, secSpanY), secSpanZ);
        if (numSecs > 8) {
            throw new IllegalArgumentException("Invalid section span for oreStampSpheres: " + numSecs);
        }
        for (int s = 0; s < numSecs; ++s) {
            if (secFlats[s] != null && secFlats[s].length < 4096) {
                throw new IllegalArgumentException("Flat section array too small: " + secFlats[s].length);
            }
            if (singleSids[s] < -1 || singleSids[s] > 65534) {
                throw new IllegalArgumentException("Invalid singleSids[" + s + "]: " + singleSids[s]);
            }
        }
        MemorySegment s0 = secFlats[0] != null ? MemorySegment.ofArray(secFlats[0]) : MemorySegment.NULL;
        MemorySegment s1 = secFlats[1] != null ? MemorySegment.ofArray(secFlats[1]) : MemorySegment.NULL;
        MemorySegment s2 = secFlats[2] != null ? MemorySegment.ofArray(secFlats[2]) : MemorySegment.NULL;
        MemorySegment s3 = secFlats[3] != null ? MemorySegment.ofArray(secFlats[3]) : MemorySegment.NULL;
        MemorySegment s4 = secFlats[4] != null ? MemorySegment.ofArray(secFlats[4]) : MemorySegment.NULL;
        MemorySegment s5 = secFlats[5] != null ? MemorySegment.ofArray(secFlats[5]) : MemorySegment.NULL;
        MemorySegment s6 = secFlats[6] != null ? MemorySegment.ofArray(secFlats[6]) : MemorySegment.NULL;
        MemorySegment s7 = secFlats[7] != null ? MemorySegment.ofArray(secFlats[7]) : MemorySegment.NULL;
        MemorySegment rngSeg = probabilisticAir ? MemorySegment.ofArray(rngState) : MemorySegment.NULL;
        MemorySegment airSeg = checkAirExposure ? MemorySegment.ofArray(airTable) : MemorySegment.NULL;
        try {
            return (int) MH_ORE_STAMP_SPHERES.invokeExact(
                    MemorySegment.ofArray(spheres), oreSize,
                    xStart, yStart, zStart, sizeXZ, sizeY,
                    clampMinX, clampMaxX, clampMinY, clampMaxY, clampMinZ, clampMaxZ,
                    baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ,
                    s0, s1, s2, s3, s4, s5, s6, s7,
                    MemorySegment.ofArray(singleSids),
                    MemorySegment.ofArray(secAirState),
                    MemorySegment.ofArray(targetSids),
                    MemorySegment.ofArray(replSids),
                    MemorySegment.ofArray(matchIndices),
                    matchCount,
                    discardChance,
                    rngSeg,
                    airSeg,
                    MemorySegment.ofArray(outUsedOrder),
                    MemorySegment.ofArray(outUsedCount),
                    MemorySegment.ofArray(outStatus));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_ore_stamp_spheres failed", t);
        }
    }

    public static void noiseStackShiftedY0Segments(
            double[] xs, MemorySegment xsSeg,
            double[] zs, MemorySegment zsSeg,
            float[] out, MemorySegment outSeg,
            int count, NoiseStackDesc stackDesc) {
        if (!AVAILABLE || MH_NOISE_STACK_SHIFTED_Y0 == null) {
            throw new IllegalStateException("PillowNativeSimd noiseStackShiftedY0 is not available");
        }
        if (count <= 0 || count > xs.length || count > zs.length || count > out.length
                || count > MAX_CRITICAL_SHIFTED
                || (long) count * (long) stackDesc.octaveCount > MAX_CRITICAL_SHIFTED_WORK) {
            throw new IllegalArgumentException("Invalid count or octave work for noiseStackShiftedY0Segments: count=" + count + " octaves=" + stackDesc.octaveCount);
        }
        try {
            MH_NOISE_STACK_SHIFTED_Y0.invokeExact(xsSeg, zsSeg, outSeg, count, stackDesc.segment);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_noise_stack_shifted_y0 failed", t);
        }
    }

    public static void noiseStackShiftedY0(
            double[] xs, double[] zs, float[] out, int count, NoiseStackDesc stackDesc) {
        if (!AVAILABLE || MH_NOISE_STACK_SHIFTED_Y0 == null) {
            throw new IllegalStateException("PillowNativeSimd noiseStackShiftedY0 is not available");
        }
        Objects.requireNonNull(xs, "xs");
        Objects.requireNonNull(zs, "zs");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(stackDesc, "stackDesc");
        if (count <= 0 || count > xs.length || count > zs.length || count > out.length
                || count > MAX_CRITICAL_SHIFTED
                || (long) count * (long) stackDesc.octaveCount > MAX_CRITICAL_SHIFTED_WORK) {
            throw new IllegalArgumentException("Invalid count or octave work for noiseStackShiftedY0: count=" + count + " octaves=" + stackDesc.octaveCount);
        }
        try {
            MH_NOISE_STACK_SHIFTED_Y0.invokeExact(
                    MemorySegment.ofArray(xs), MemorySegment.ofArray(zs), MemorySegment.ofArray(out),
                    count, stackDesc.segment);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_noise_stack_shifted_y0 failed", t);
        }
    }

    public static int fillMixedSectionAquifer(
            short[] flatIds, float[] raw, int sizeY,
            int minBlockX, int minBlockY, int minBlockZ,
            int relYStart, int relYEnd, int airAboveY, int skipSamplingAboveY,
            int defaultId, int waterId, int lavaId, int fluidFlags,
            int lavaBoundary, int lavaFluidLevel, int globalFluidLevel, int globalFluidKind,
            int wayBelowMinY,
            long rngSeedLo, long rngSeedHi,
            int minGridX, int minGridY, int minGridZ,
            int gridSizeX, int gridSizeY, int gridSizeZ,
            int[] aquiferLocX, int[] aquiferLocY, int[] aquiferLocZ,
            int[] aquiferFluidLevel, byte[] aquiferFluidKind,
            int @org.jspecify.annotations.Nullable [] surfaceLevelGrid,
            int surfMinQX, int surfMinQZ, int surfSizeX, int surfSizeZ,
            NoiseStackDesc barrierStack, double barrierXzScale, double barrierYScale,
            @org.jspecify.annotations.Nullable NoiseStackDesc floodedStack, double floodedXzScale, double floodedYScale,
            @org.jspecify.annotations.Nullable NoiseStackDesc spreadStack, double spreadXzScale, double spreadYScale,
            @org.jspecify.annotations.Nullable NoiseStackDesc lavaStack, double lavaXzScale, double lavaYScale,
            byte[] hmDone, int[] hmOceanOut, int[] hmWorldOut,
            int[] postProcessXyz, int postProcessCap, int[] cursorState) {
        if (!AVAILABLE || MH_FILL_MIXED_AQUIFER == null) {
            throw new IllegalStateException("PillowNativeSimd fillMixedSectionAquifer is not available");
        }
        Objects.requireNonNull(flatIds, "flatIds");
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(aquiferLocX, "aquiferLocX");
        Objects.requireNonNull(aquiferLocY, "aquiferLocY");
        Objects.requireNonNull(aquiferLocZ, "aquiferLocZ");
        Objects.requireNonNull(aquiferFluidLevel, "aquiferFluidLevel");
        Objects.requireNonNull(aquiferFluidKind, "aquiferFluidKind");
        Objects.requireNonNull(barrierStack, "barrierStack");
        Objects.requireNonNull(hmDone, "hmDone");
        Objects.requireNonNull(hmOceanOut, "hmOceanOut");
        Objects.requireNonNull(hmWorldOut, "hmWorldOut");
        Objects.requireNonNull(postProcessXyz, "postProcessXyz");
        Objects.requireNonNull(cursorState, "cursorState");
        if (flatIds.length < 4096 || sizeY <= 0 || relYStart < 0 || relYEnd >= sizeY || relYStart > relYEnd
                || (relYEnd - relYStart) >= 16
                || (Math.addExact(minBlockY, relYStart) >> 4) != (Math.addExact(minBlockY, relYEnd) >> 4)
                || Math.multiplyExact(256, sizeY) > raw.length
                || defaultId < 0 || defaultId > 65535 || waterId < 0 || waterId > 65535 || lavaId < 0 || lavaId > 65535
                || globalFluidKind < 0 || globalFluidKind > 2
                || hmDone.length < 256 || hmOceanOut.length < 256 || hmWorldOut.length < 256
                || postProcessCap < 0 || Math.multiplyExact(postProcessCap, 3) > postProcessXyz.length
                || cursorState.length < AQUIFER_CURSOR_LEN) {
            throw new IllegalArgumentException("Invalid buffer bounds for fillMixedSectionAquifer");
        }
        if (!barrierStack.purePerlin || barrierStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES) {
            throw new IllegalArgumentException("barrierStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (floodedStack != null && (!floodedStack.purePerlin || floodedStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("floodedStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (spreadStack != null && (!spreadStack.purePerlin || spreadStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("spreadStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (lavaStack != null && (!lavaStack.purePerlin || lavaStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("lavaStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (gridSizeX <= 0 || gridSizeY <= 0 || gridSizeZ <= 0) {
            throw new IllegalArgumentException("Invalid non-positive aquifer grid dimensions");
        }
        int gridTotal = Math.multiplyExact(Math.multiplyExact(gridSizeX, gridSizeY), gridSizeZ);
        if (gridTotal > aquiferLocX.length || gridTotal > aquiferLocY.length
                || gridTotal > aquiferLocZ.length || gridTotal > aquiferFluidLevel.length
                || gridTotal > aquiferFluidKind.length) {
            throw new IllegalArgumentException("Invalid aquifer grid bounds");
        }
        // Validate mutable cursorState before passing to critical native code
        int cz = cursorState[0];
        int cx = cursorState[1];
        int cry = cursorState[2];
        int cNonEmpty = cursorState[3];
        int cFluid = cursorState[4];
        int cTickB = cursorState[5];
        int cTickF = cursorState[6];
        int cUsedOrder = cursorState[7];
        int cPpCount = cursorState[8];
        if (cz < 0 || cz >= 16 || cx < 0 || cx >= 16 || cry < relYStart || cry > relYEnd
                || cNonEmpty < 0 || cNonEmpty > 4096 || cFluid < 0 || cFluid > 4096
                || cTickB < 0 || cTickB > 4096 || cTickF < 0 || cTickF > 4096
                || cPpCount < 0 || cPpCount > postProcessCap
                || (cUsedOrder & ~0xFFFF) != 0) {
            throw new IllegalArgumentException("Invalid cursorState for fillMixedSectionAquifer");
        }
        int ucnt = cUsedOrder & 15;
        if (ucnt > 3) {
            throw new IllegalArgumentException("Invalid cursorState usedOrder count: " + ucnt);
        }
        int uSeen = 0;
        for (int ui = 0; ui < 3; ++ui) {
            int uk = (cUsedOrder >>> (4 + ui * 4)) & 15;
            if (ui < ucnt) {
                if (uk < AQUIFER_USED_DEFAULT || uk > AQUIFER_USED_LAVA || (uSeen & (1 << uk)) != 0) {
                    throw new IllegalArgumentException("Invalid cursorState usedOrder entry: " + uk);
                }
                uSeen |= (1 << uk);
            } else if (uk != 0) {
                throw new IllegalArgumentException("Non-zero trailing nibble in cursorState usedOrder");
            }
        }
        MemorySegment surfSeg = MemorySegment.NULL;
        int effSurfSizeX = 0;
        int effSurfSizeZ = 0;
        if (surfaceLevelGrid != null) {
            if (surfSizeX <= 0 || surfSizeZ <= 0 || Math.multiplyExact(surfSizeX, surfSizeZ) > surfaceLevelGrid.length) {
                throw new IllegalArgumentException("Invalid surfaceLevelGrid dimensions");
            }
            surfSeg = MemorySegment.ofArray(surfaceLevelGrid);
            effSurfSizeX = surfSizeX;
            effSurfSizeZ = surfSizeZ;
        }
        MemorySegment fSeg = floodedStack != null ? floodedStack.segment : MemorySegment.NULL;
        MemorySegment sSeg = spreadStack != null ? spreadStack.segment : MemorySegment.NULL;
        MemorySegment lSeg = lavaStack != null ? lavaStack.segment : MemorySegment.NULL;
        try {
            return (int) MH_FILL_MIXED_AQUIFER.invokeExact(
                    MemorySegment.ofArray(flatIds), MemorySegment.ofArray(raw), sizeY,
                    minBlockX, minBlockY, minBlockZ,
                    relYStart, relYEnd, airAboveY, skipSamplingAboveY,
                    defaultId, waterId, lavaId, fluidFlags,
                    lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind, wayBelowMinY,
                    rngSeedLo, rngSeedHi,
                    minGridX, minGridY, minGridZ,
                    gridSizeX, gridSizeY, gridSizeZ,
                    MemorySegment.ofArray(aquiferLocX), MemorySegment.ofArray(aquiferLocY), MemorySegment.ofArray(aquiferLocZ),
                    MemorySegment.ofArray(aquiferFluidLevel), MemorySegment.ofArray(aquiferFluidKind),
                    surfSeg, surfMinQX, surfMinQZ, effSurfSizeX, effSurfSizeZ,
                    barrierStack.segment, barrierXzScale, barrierYScale,
                    fSeg, floodedXzScale, floodedYScale,
                    sSeg, spreadXzScale, spreadYScale,
                    lSeg, lavaXzScale, lavaYScale,
                    MemorySegment.ofArray(hmDone), MemorySegment.ofArray(hmOceanOut), MemorySegment.ofArray(hmWorldOut),
                    MemorySegment.ofArray(postProcessXyz), postProcessCap, MemorySegment.ofArray(cursorState));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_fill_mixed_section_aquifer failed", t);
        }
    }

    public static int eval264AquiferChunkSegments(
            float[] raw, MemorySegment rawSeg, int sizeY,
            int minBlockX, int minBlockY, int minBlockZ,
            int airAboveY, int skipSamplingAboveY,
            int lavaBoundary, int lavaFluidLevel, int globalFluidLevel, int globalFluidKind,
            long rngSeedLo, long rngSeedHi,
            int minGridX, int minGridY, int minGridZ,
            int gridSizeX, int gridSizeY, int gridSizeZ,
            int[] aquiferLocX, MemorySegment locXSeg,
            int[] aquiferLocY, MemorySegment locYSeg,
            int[] aquiferLocZ, MemorySegment locZSeg,
            int[] aquiferFluidLevel, MemorySegment fLevelSeg,
            byte[] aquiferFluidKind, MemorySegment fKindSeg,
            int @org.jspecify.annotations.Nullable [] surfaceLevelGrid, MemorySegment surfSeg,
            int surfMinQX, int surfMinQZ, int surfSizeX, int surfSizeZ,
            NoiseStackDesc barrierStack, double barrierXzScale, double barrierYScale,
            @org.jspecify.annotations.Nullable NoiseStackDesc floodedStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc spreadStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc lavaStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc shiftStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc erosionStack,
            double @org.jspecify.annotations.Nullable [] fluidScales8, MemorySegment scalesSeg,
            int wayBelowMinY, int exclMode,
            int minSecY, int secCount,
            int[] outColumnMaxYs, MemorySegment outColMaxYsSeg,
            byte[] outBlocks, MemorySegment outBlocksSeg,
            byte[] outColHasFluids, MemorySegment outColHasFluidsSeg,
            int[] outSectionSolidCounts, MemorySegment outSectionSolidCountsSeg,
            int[] cursorState, MemorySegment cursorStateSeg) {
        if (!AVAILABLE || MH_EVAL_264_AQUIFER_CHUNK == null) {
            throw new IllegalStateException("PillowNativeSimd eval264AquiferChunk is not available");
        }
        if (sizeY <= 0 || sizeY > 512
                || globalFluidKind < 0 || globalFluidKind > 2
                || secCount <= 0 || secCount > 64
                || outColumnMaxYs.length < 256
                || outColHasFluids.length < 256
                || outSectionSolidCounts.length < secCount
                || cursorState.length < 5) {
            throw new IllegalArgumentException("Invalid buffer bounds for eval264AquiferChunk");
        }
        int totalBlocks = Math.multiplyExact(256, sizeY);
        if (totalBlocks > raw.length || totalBlocks > outBlocks.length) {
            throw new IllegalArgumentException("raw/outBlocks too small for 256*" + sizeY);
        }
        if (!barrierStack.purePerlin || barrierStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES) {
            throw new IllegalArgumentException("barrierStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (floodedStack != null && (!floodedStack.purePerlin || floodedStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("floodedStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (spreadStack != null && (!spreadStack.purePerlin || spreadStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("spreadStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (lavaStack != null && (!lavaStack.purePerlin || lavaStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("lavaStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (shiftStack != null && (!shiftStack.purePerlin || shiftStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("shiftStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (erosionStack != null && (!erosionStack.purePerlin || erosionStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("erosionStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (fluidScales8 != null && fluidScales8.length < 8) {
            throw new IllegalArgumentException("fluidScales8 too small: " + fluidScales8.length);
        }
        if (gridSizeX <= 0 || gridSizeY <= 0 || gridSizeZ <= 0) {
            throw new IllegalArgumentException("Invalid non-positive aquifer grid dimensions");
        }
        int gridTotal = Math.multiplyExact(Math.multiplyExact(gridSizeX, gridSizeY), gridSizeZ);
        if (gridTotal > aquiferLocX.length || gridTotal > aquiferLocY.length
                || gridTotal > aquiferLocZ.length || gridTotal > aquiferFluidLevel.length
                || gridTotal > aquiferFluidKind.length) {
            throw new IllegalArgumentException("Invalid aquifer grid bounds");
        }
        int maxBlockY = Math.addExact(minBlockY, sizeY - 1);
        int topSecWorld = maxBlockY >> 4;
        int botSecWorld = minBlockY >> 4;
        int numSlices = topSecWorld - botSecWorld + 1;
        if (numSlices <= 0 || numSlices > 64
                || cursorState[0] < 0 || cursorState[0] >= numSlices
                || cursorState[1] < 0 || cursorState[1] >= 16
                || cursorState[2] < 0 || cursorState[2] >= 16
                || cursorState[3] < 0 || cursorState[3] >= sizeY) {
            throw new IllegalArgumentException("Invalid cursorState for eval264AquiferChunk");
        }
        int firstSecWorldY = topSecWorld - cursorState[0];
        int firstSecLo = Math.max(0, (firstSecWorldY << 4) - minBlockY);
        int firstSecHi = Math.min(sizeY - 1, ((firstSecWorldY << 4) + 15) - minBlockY);
        if (cursorState[3] < firstSecLo || cursorState[3] > firstSecHi) {
            throw new IllegalArgumentException("cursorState[3] outside slice range [" + firstSecLo + ".." + firstSecHi + "]: " + cursorState[3]);
        }
        MemorySegment effSurfSeg = MemorySegment.NULL;
        int effSurfSizeX = 0;
        int effSurfSizeZ = 0;
        if (surfaceLevelGrid != null) {
            if (surfSizeX <= 0 || surfSizeZ <= 0 || Math.multiplyExact(surfSizeX, surfSizeZ) > surfaceLevelGrid.length) {
                throw new IllegalArgumentException("Invalid surfaceLevelGrid dimensions");
            }
            effSurfSeg = surfSeg;
            effSurfSizeX = surfSizeX;
            effSurfSizeZ = surfSizeZ;
        }
        MemorySegment fSeg = floodedStack != null ? floodedStack.segment : MemorySegment.NULL;
        MemorySegment sSeg = spreadStack != null ? spreadStack.segment : MemorySegment.NULL;
        MemorySegment lSeg = lavaStack != null ? lavaStack.segment : MemorySegment.NULL;
        MemorySegment shSeg = shiftStack != null ? shiftStack.segment : MemorySegment.NULL;
        MemorySegment erSeg = erosionStack != null ? erosionStack.segment : MemorySegment.NULL;
        MemorySegment effScalesSeg = fluidScales8 != null ? scalesSeg : MemorySegment.NULL;
        try {
            return (int) MH_EVAL_264_AQUIFER_CHUNK.invokeExact(
                    rawSeg, sizeY,
                    minBlockX, minBlockY, minBlockZ,
                    airAboveY, skipSamplingAboveY,
                    lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind,
                    rngSeedLo, rngSeedHi,
                    minGridX, minGridY, minGridZ,
                    gridSizeX, gridSizeY, gridSizeZ,
                    locXSeg, locYSeg, locZSeg,
                    fLevelSeg, fKindSeg,
                    effSurfSeg, surfMinQX, surfMinQZ, effSurfSizeX, effSurfSizeZ,
                    barrierStack.segment, barrierXzScale, barrierYScale,
                    fSeg, sSeg, lSeg, shSeg, erSeg, effScalesSeg, wayBelowMinY, exclMode,
                    minSecY, secCount,
                    outColMaxYsSeg, outBlocksSeg,
                    outColHasFluidsSeg, outSectionSolidCountsSeg,
                    cursorStateSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_eval_264_aquifer_chunk failed", t);
        }
    }

    public static int eval264AquiferChunk(
            float[] raw, int sizeY,
            int minBlockX, int minBlockY, int minBlockZ,
            int airAboveY, int skipSamplingAboveY,
            int lavaBoundary, int lavaFluidLevel, int globalFluidLevel, int globalFluidKind,
            long rngSeedLo, long rngSeedHi,
            int minGridX, int minGridY, int minGridZ,
            int gridSizeX, int gridSizeY, int gridSizeZ,
            int[] aquiferLocX, int[] aquiferLocY, int[] aquiferLocZ,
            int[] aquiferFluidLevel, byte[] aquiferFluidKind,
            int @org.jspecify.annotations.Nullable [] surfaceLevelGrid,
            int surfMinQX, int surfMinQZ, int surfSizeX, int surfSizeZ,
            NoiseStackDesc barrierStack, double barrierXzScale, double barrierYScale,
            @org.jspecify.annotations.Nullable NoiseStackDesc floodedStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc spreadStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc lavaStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc shiftStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc erosionStack,
            double @org.jspecify.annotations.Nullable [] fluidScales8,
            int wayBelowMinY, int exclMode,
            int minSecY, int secCount,
            int[] outColumnMaxYs, byte[] outBlocks, byte[] outColHasFluids,
            int[] outSectionSolidCounts, int[] cursorState) {
        if (!AVAILABLE || MH_EVAL_264_AQUIFER_CHUNK == null) {
            throw new IllegalStateException("PillowNativeSimd eval264AquiferChunk is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(aquiferLocX, "aquiferLocX");
        Objects.requireNonNull(aquiferLocY, "aquiferLocY");
        Objects.requireNonNull(aquiferLocZ, "aquiferLocZ");
        Objects.requireNonNull(aquiferFluidLevel, "aquiferFluidLevel");
        Objects.requireNonNull(aquiferFluidKind, "aquiferFluidKind");
        Objects.requireNonNull(barrierStack, "barrierStack");
        Objects.requireNonNull(outColumnMaxYs, "outColumnMaxYs");
        Objects.requireNonNull(outBlocks, "outBlocks");
        Objects.requireNonNull(outColHasFluids, "outColHasFluids");
        Objects.requireNonNull(outSectionSolidCounts, "outSectionSolidCounts");
        Objects.requireNonNull(cursorState, "cursorState");
        if (sizeY <= 0 || sizeY > 512
                || globalFluidKind < 0 || globalFluidKind > 2
                || secCount <= 0 || secCount > 64
                || outColumnMaxYs.length < 256
                || outColHasFluids.length < 256
                || outSectionSolidCounts.length < secCount
                || cursorState.length < 5) {
            throw new IllegalArgumentException("Invalid buffer bounds for eval264AquiferChunk");
        }
        int totalBlocks = Math.multiplyExact(256, sizeY);
        if (totalBlocks > raw.length || totalBlocks > outBlocks.length) {
            throw new IllegalArgumentException("raw/outBlocks too small for 256*" + sizeY);
        }
        if (!barrierStack.purePerlin || barrierStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES) {
            throw new IllegalArgumentException("barrierStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (floodedStack != null && (!floodedStack.purePerlin || floodedStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("floodedStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (spreadStack != null && (!spreadStack.purePerlin || spreadStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("spreadStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (lavaStack != null && (!lavaStack.purePerlin || lavaStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("lavaStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (shiftStack != null && (!shiftStack.purePerlin || shiftStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("shiftStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (erosionStack != null && (!erosionStack.purePerlin || erosionStack.octaveCount > AQUIFER_MAX_STACK_OCTAVES)) {
            throw new IllegalArgumentException("erosionStack must be pure Perlin with <= " + AQUIFER_MAX_STACK_OCTAVES + " octaves");
        }
        if (fluidScales8 != null && fluidScales8.length < 8) {
            throw new IllegalArgumentException("fluidScales8 too small: " + fluidScales8.length);
        }
        if (gridSizeX <= 0 || gridSizeY <= 0 || gridSizeZ <= 0) {
            throw new IllegalArgumentException("Invalid non-positive aquifer grid dimensions");
        }
        int gridTotal = Math.multiplyExact(Math.multiplyExact(gridSizeX, gridSizeY), gridSizeZ);
        if (gridTotal > aquiferLocX.length || gridTotal > aquiferLocY.length
                || gridTotal > aquiferLocZ.length || gridTotal > aquiferFluidLevel.length
                || gridTotal > aquiferFluidKind.length) {
            throw new IllegalArgumentException("Invalid aquifer grid bounds");
        }
        int maxBlockY = Math.addExact(minBlockY, sizeY - 1);
        int topSecWorld = maxBlockY >> 4;
        int botSecWorld = minBlockY >> 4;
        int numSlices = topSecWorld - botSecWorld + 1;
        if (numSlices <= 0 || numSlices > 64
                || cursorState[0] < 0 || cursorState[0] >= numSlices
                || cursorState[1] < 0 || cursorState[1] >= 16
                || cursorState[2] < 0 || cursorState[2] >= 16
                || cursorState[3] < 0 || cursorState[3] >= sizeY) {
            throw new IllegalArgumentException("Invalid cursorState for eval264AquiferChunk");
        }
        int firstSecWorldY = topSecWorld - cursorState[0];
        int firstSecLo = Math.max(0, (firstSecWorldY << 4) - minBlockY);
        int firstSecHi = Math.min(sizeY - 1, ((firstSecWorldY << 4) + 15) - minBlockY);
        if (cursorState[3] < firstSecLo || cursorState[3] > firstSecHi) {
            throw new IllegalArgumentException("cursorState[3] outside slice range [" + firstSecLo + ".." + firstSecHi + "]: " + cursorState[3]);
        }
        MemorySegment surfSeg = MemorySegment.NULL;
        int effSurfSizeX = 0;
        int effSurfSizeZ = 0;
        if (surfaceLevelGrid != null) {
            if (surfSizeX <= 0 || surfSizeZ <= 0 || Math.multiplyExact(surfSizeX, surfSizeZ) > surfaceLevelGrid.length) {
                throw new IllegalArgumentException("Invalid surfaceLevelGrid dimensions");
            }
            surfSeg = MemorySegment.ofArray(surfaceLevelGrid);
            effSurfSizeX = surfSizeX;
            effSurfSizeZ = surfSizeZ;
        }
        MemorySegment fSeg = floodedStack != null ? floodedStack.segment : MemorySegment.NULL;
        MemorySegment sSeg = spreadStack != null ? spreadStack.segment : MemorySegment.NULL;
        MemorySegment lSeg = lavaStack != null ? lavaStack.segment : MemorySegment.NULL;
        MemorySegment shSeg = shiftStack != null ? shiftStack.segment : MemorySegment.NULL;
        MemorySegment erSeg = erosionStack != null ? erosionStack.segment : MemorySegment.NULL;
        MemorySegment scSeg = fluidScales8 != null ? MemorySegment.ofArray(fluidScales8) : MemorySegment.NULL;
        try {
            return (int) MH_EVAL_264_AQUIFER_CHUNK.invokeExact(
                    MemorySegment.ofArray(raw), sizeY,
                    minBlockX, minBlockY, minBlockZ,
                    airAboveY, skipSamplingAboveY,
                    lavaBoundary, lavaFluidLevel, globalFluidLevel, globalFluidKind,
                    rngSeedLo, rngSeedHi,
                    minGridX, minGridY, minGridZ,
                    gridSizeX, gridSizeY, gridSizeZ,
                    MemorySegment.ofArray(aquiferLocX), MemorySegment.ofArray(aquiferLocY), MemorySegment.ofArray(aquiferLocZ),
                    MemorySegment.ofArray(aquiferFluidLevel), MemorySegment.ofArray(aquiferFluidKind),
                    surfSeg, surfMinQX, surfMinQZ, effSurfSizeX, effSurfSizeZ,
                    barrierStack.segment, barrierXzScale, barrierYScale,
                    fSeg, sSeg, lSeg, shSeg, erSeg, scSeg, wayBelowMinY, exclMode,
                    minSecY, secCount,
                    MemorySegment.ofArray(outColumnMaxYs), MemorySegment.ofArray(outBlocks),
                    MemorySegment.ofArray(outColHasFluids), MemorySegment.ofArray(outSectionSolidCounts),
                    MemorySegment.ofArray(cursorState));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_eval_264_aquifer_chunk failed", t);
        }
    }

    public static int oreStampColumns264(
            double[] coords, int oreSize, double maxRadius, double distPerStep,
            int minWorldY, int maxWorldY, int xStart, int zStart, int sizeXZ,
            int[] minYCol, int[] maxYCol, int[] outBounds4) {
        if (!AVAILABLE || MH_ORE_STAMP_COLS_264 == null) {
            throw new IllegalStateException("PillowNativeSimd oreStampColumns264 is not available");
        }
        Objects.requireNonNull(coords, "coords");
        Objects.requireNonNull(minYCol, "minYCol");
        Objects.requireNonNull(maxYCol, "maxYCol");
        Objects.requireNonNull(outBounds4, "outBounds4");
        if (oreSize <= 0 || oreSize > 128 || coords.length < oreSize * 4
                || sizeXZ <= 0 || sizeXZ > 64
                || minWorldY > maxWorldY
                || minYCol.length < sizeXZ * sizeXZ || maxYCol.length < sizeXZ * sizeXZ
                || outBounds4.length < 4) {
            throw new IllegalArgumentException("Invalid arguments for oreStampColumns264");
        }
        try {
            return (int) MH_ORE_STAMP_COLS_264.invokeExact(
                    MemorySegment.ofArray(coords), oreSize, maxRadius, distPerStep,
                    minWorldY, maxWorldY, xStart, zStart, sizeXZ,
                    MemorySegment.ofArray(minYCol), MemorySegment.ofArray(maxYCol),
                    MemorySegment.ofArray(outBounds4));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_ore_stamp_columns_264 failed", t);
        }
    }

    public static int orePlaceColumns264(
            int[] minYCol, int[] maxYCol,
            int xStart, int zStart, int sizeXZ,
            int minRelX, int maxRelX, int minRelZ, int maxRelZ,
            int baseSecX, int baseSecY, int baseSecZ,
            int secSpanX, int secSpanY, int secSpanZ,
            short @org.jspecify.annotations.Nullable [][] secFlats,
            int[] singleSids, byte[] secAirState,
            short[] targetSids, short[] replSids, byte[] matchIndices, int matchCount,
            float discardChance, long @org.jspecify.annotations.Nullable [] rngState,
            byte @org.jspecify.annotations.Nullable [] airTable,
            byte[] outUsedOrder, int[] outUsedCount, int[] outStatus) {
        if (!AVAILABLE || MH_ORE_PLACE_COLS_264 == null) {
            throw new IllegalStateException("PillowNativeSimd orePlaceColumns264 is not available");
        }
        Objects.requireNonNull(minYCol, "minYCol");
        Objects.requireNonNull(maxYCol, "maxYCol");
        Objects.requireNonNull(secFlats, "secFlats");
        Objects.requireNonNull(singleSids, "singleSids");
        Objects.requireNonNull(secAirState, "secAirState");
        Objects.requireNonNull(targetSids, "targetSids");
        Objects.requireNonNull(replSids, "replSids");
        Objects.requireNonNull(matchIndices, "matchIndices");
        Objects.requireNonNull(outUsedOrder, "outUsedOrder");
        Objects.requireNonNull(outUsedCount, "outUsedCount");
        Objects.requireNonNull(outStatus, "outStatus");
        boolean checkAirExposure = discardChance > 0.0F;
        boolean probabilisticAir = discardChance > 0.0F && discardChance < 1.0F;
        if (sizeXZ <= 0 || sizeXZ > 64
                || minYCol.length < sizeXZ * sizeXZ || maxYCol.length < sizeXZ * sizeXZ
                || minRelX < 0 || maxRelX >= sizeXZ || minRelZ < 0 || maxRelZ >= sizeXZ
                || matchCount <= 0 || matchCount > 32
                || targetSids.length < matchCount || replSids.length < matchCount || matchIndices.length < matchCount
                || secFlats.length < 8 || singleSids.length < 8 || secAirState.length < 8
                || outUsedOrder.length < 256 || outUsedCount.length < 8 || outStatus.length < 2
                || (checkAirExposure && (airTable == null || airTable.length < 65536))
                || (probabilisticAir && (rngState == null || rngState.length < 2))) {
            throw new IllegalArgumentException("Invalid arguments for orePlaceColumns264");
        }
        for (int m = 0; m < matchCount; ++m) {
            int mi = matchIndices[m] & 0xFF;
            if (mi >= 32) {
                throw new IllegalArgumentException("matchIndices[" + m + "] out of range [0..31]: " + mi);
            }
        }
        if (secSpanX <= 0 || secSpanY <= 0 || secSpanZ <= 0) {
            throw new IllegalArgumentException("Invalid non-positive section span for orePlaceColumns264");
        }
        int numSecs = Math.multiplyExact(Math.multiplyExact(secSpanX, secSpanY), secSpanZ);
        if (numSecs > 8) {
            throw new IllegalArgumentException("Invalid section span for orePlaceColumns264: " + numSecs);
        }
        for (int s = 0; s < numSecs; ++s) {
            if (secFlats[s] != null && secFlats[s].length < 4096) {
                throw new IllegalArgumentException("Flat section array too small: " + secFlats[s].length);
            }
            if (singleSids[s] < -1 || singleSids[s] > 65534) {
                throw new IllegalArgumentException("Invalid singleSids[" + s + "]: " + singleSids[s]);
            }
        }
        MemorySegment s0 = secFlats[0] != null ? MemorySegment.ofArray(secFlats[0]) : MemorySegment.NULL;
        MemorySegment s1 = secFlats[1] != null ? MemorySegment.ofArray(secFlats[1]) : MemorySegment.NULL;
        MemorySegment s2 = secFlats[2] != null ? MemorySegment.ofArray(secFlats[2]) : MemorySegment.NULL;
        MemorySegment s3 = secFlats[3] != null ? MemorySegment.ofArray(secFlats[3]) : MemorySegment.NULL;
        MemorySegment s4 = secFlats[4] != null ? MemorySegment.ofArray(secFlats[4]) : MemorySegment.NULL;
        MemorySegment s5 = secFlats[5] != null ? MemorySegment.ofArray(secFlats[5]) : MemorySegment.NULL;
        MemorySegment s6 = secFlats[6] != null ? MemorySegment.ofArray(secFlats[6]) : MemorySegment.NULL;
        MemorySegment s7 = secFlats[7] != null ? MemorySegment.ofArray(secFlats[7]) : MemorySegment.NULL;
        MemorySegment rngSeg = probabilisticAir ? MemorySegment.ofArray(rngState) : MemorySegment.NULL;
        MemorySegment airSeg = checkAirExposure ? MemorySegment.ofArray(airTable) : MemorySegment.NULL;
        try {
            return (int) MH_ORE_PLACE_COLS_264.invokeExact(
                    MemorySegment.ofArray(minYCol), MemorySegment.ofArray(maxYCol),
                    xStart, zStart, sizeXZ, minRelX, maxRelX, minRelZ, maxRelZ,
                    baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ,
                    s0, s1, s2, s3, s4, s5, s6, s7,
                    MemorySegment.ofArray(singleSids), MemorySegment.ofArray(secAirState),
                    MemorySegment.ofArray(targetSids), MemorySegment.ofArray(replSids),
                    MemorySegment.ofArray(matchIndices), matchCount,
                    discardChance, rngSeg, airSeg,
                    MemorySegment.ofArray(outUsedOrder), MemorySegment.ofArray(outUsedCount),
                    MemorySegment.ofArray(outStatus));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_ore_place_columns_264 failed", t);
        }
    }

    // PillowMC: pre-wrapped MemorySegment variant eliminates repeated HeapSession allocations in OreFeature hot loops
    public static int orePlaceColumns264Segments(
            int[] minYCol, MemorySegment minYColSeg, int[] maxYCol, MemorySegment maxYColSeg,
            int xStart, int zStart, int sizeXZ,
            int minRelX, int maxRelX, int minRelZ, int maxRelZ,
            int baseSecX, int baseSecY, int baseSecZ,
            int secSpanX, int secSpanY, int secSpanZ,
            short @org.jspecify.annotations.Nullable [][] secFlats,
            int[] singleSids, MemorySegment singleSidsSeg, byte[] secAirState, MemorySegment secAirStateSeg,
            short[] targetSids, MemorySegment targetSidsSeg,
            short[] replSids, MemorySegment replSidsSeg,
            byte[] matchIndices, MemorySegment matchIndicesSeg, int matchCount,
            float discardChance,
            long @org.jspecify.annotations.Nullable [] rngState, MemorySegment rngSeg,
            byte @org.jspecify.annotations.Nullable [] airTable, MemorySegment airSeg,
            byte[] outUsedOrder, MemorySegment outUsedOrderSeg,
            int[] outUsedCount, MemorySegment outUsedCountSeg,
            int[] outStatus, MemorySegment outStatusSeg) {
        return orePlaceColumns264Segments(
                minYCol, minYColSeg, maxYCol, maxYColSeg,
                xStart, zStart, sizeXZ, minRelX, maxRelX, minRelZ, maxRelZ,
                baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ,
                secFlats, null,
                singleSids, singleSidsSeg, secAirState, secAirStateSeg,
                targetSids, targetSidsSeg, replSids, replSidsSeg,
                matchIndices, matchIndicesSeg, matchCount,
                discardChance, rngState, rngSeg, airTable, airSeg,
                outUsedOrder, outUsedOrderSeg, outUsedCount, outUsedCountSeg, outStatus, outStatusSeg);
    }

    public static int orePlaceColumns264Segments(
            int[] minYCol, MemorySegment minYColSeg, int[] maxYCol, MemorySegment maxYColSeg,
            int xStart, int zStart, int sizeXZ,
            int minRelX, int maxRelX, int minRelZ, int maxRelZ,
            int baseSecX, int baseSecY, int baseSecZ,
            int secSpanX, int secSpanY, int secSpanZ,
            short @org.jspecify.annotations.Nullable [][] secFlats,
            MemorySegment @org.jspecify.annotations.Nullable [] secFlatSegs,
            int[] singleSids, MemorySegment singleSidsSeg, byte[] secAirState, MemorySegment secAirStateSeg,
            short[] targetSids, MemorySegment targetSidsSeg,
            short[] replSids, MemorySegment replSidsSeg,
            byte[] matchIndices, MemorySegment matchIndicesSeg, int matchCount,
            float discardChance,
            long @org.jspecify.annotations.Nullable [] rngState, MemorySegment rngSeg,
            byte @org.jspecify.annotations.Nullable [] airTable, MemorySegment airSeg,
            byte[] outUsedOrder, MemorySegment outUsedOrderSeg,
            int[] outUsedCount, MemorySegment outUsedCountSeg,
            int[] outStatus, MemorySegment outStatusSeg) {
        if (!AVAILABLE || MH_ORE_PLACE_COLS_264 == null) {
            throw new IllegalStateException("PillowNativeSimd orePlaceColumns264 is not available");
        }
        boolean checkAirExposure = discardChance > 0.0F;
        boolean probabilisticAir = discardChance > 0.0F && discardChance < 1.0F;
        if (sizeXZ <= 0 || sizeXZ > 64
                || minYCol.length < sizeXZ * sizeXZ || maxYCol.length < sizeXZ * sizeXZ
                || minRelX < 0 || maxRelX >= sizeXZ || minRelZ < 0 || maxRelZ >= sizeXZ
                || matchCount <= 0 || matchCount > 32
                || targetSids.length < matchCount || replSids.length < matchCount || matchIndices.length < matchCount
                || secFlats.length < 8 || (secFlatSegs != null && secFlatSegs.length < 8)
                || singleSids.length < 8 || secAirState.length < 8
                || outUsedOrder.length < 256 || outUsedCount.length < 8 || outStatus.length < 2
                || (checkAirExposure && (airTable == null || airTable.length < 65536))
                || (probabilisticAir && (rngState == null || rngState.length < 2))) {
            throw new IllegalArgumentException("Invalid arguments for orePlaceColumns264Segments");
        }
        if (secSpanX <= 0 || secSpanY <= 0 || secSpanZ <= 0) {
            throw new IllegalArgumentException("Invalid non-positive section span for orePlaceColumns264Segments");
        }
        int numSecs = Math.multiplyExact(Math.multiplyExact(secSpanX, secSpanY), secSpanZ);
        if (numSecs > 8) {
            throw new IllegalArgumentException("Invalid section span for orePlaceColumns264Segments: " + numSecs);
        }
        for (int s = 0; s < numSecs; ++s) {
            if (secFlats[s] != null && secFlats[s].length < 4096) {
                throw new IllegalArgumentException("Flat section array too small: " + secFlats[s].length);
            }
            if (singleSids[s] < -1 || singleSids[s] > 65534) {
                throw new IllegalArgumentException("Invalid singleSids[" + s + "]: " + singleSids[s]);
            }
        }
        MemorySegment s0 = secFlats[0] != null ? (secFlatSegs != null && secFlatSegs[0] != null ? secFlatSegs[0] : MemorySegment.ofArray(secFlats[0])) : MemorySegment.NULL;
        MemorySegment s1 = secFlats[1] != null ? (secFlatSegs != null && secFlatSegs[1] != null ? secFlatSegs[1] : MemorySegment.ofArray(secFlats[1])) : MemorySegment.NULL;
        MemorySegment s2 = secFlats[2] != null ? (secFlatSegs != null && secFlatSegs[2] != null ? secFlatSegs[2] : MemorySegment.ofArray(secFlats[2])) : MemorySegment.NULL;
        MemorySegment s3 = secFlats[3] != null ? (secFlatSegs != null && secFlatSegs[3] != null ? secFlatSegs[3] : MemorySegment.ofArray(secFlats[3])) : MemorySegment.NULL;
        MemorySegment s4 = secFlats[4] != null ? (secFlatSegs != null && secFlatSegs[4] != null ? secFlatSegs[4] : MemorySegment.ofArray(secFlats[4])) : MemorySegment.NULL;
        MemorySegment s5 = secFlats[5] != null ? (secFlatSegs != null && secFlatSegs[5] != null ? secFlatSegs[5] : MemorySegment.ofArray(secFlats[5])) : MemorySegment.NULL;
        MemorySegment s6 = secFlats[6] != null ? (secFlatSegs != null && secFlatSegs[6] != null ? secFlatSegs[6] : MemorySegment.ofArray(secFlats[6])) : MemorySegment.NULL;
        MemorySegment s7 = secFlats[7] != null ? (secFlatSegs != null && secFlatSegs[7] != null ? secFlatSegs[7] : MemorySegment.ofArray(secFlats[7])) : MemorySegment.NULL;
        MemorySegment rSeg = probabilisticAir ? rngSeg : MemorySegment.NULL;
        MemorySegment aSeg = checkAirExposure ? airSeg : MemorySegment.NULL;
        try {
            return (int) MH_ORE_PLACE_COLS_264.invokeExact(
                    minYColSeg, maxYColSeg,
                    xStart, zStart, sizeXZ, minRelX, maxRelX, minRelZ, maxRelZ,
                    baseSecX, baseSecY, baseSecZ, secSpanX, secSpanY, secSpanZ,
                    s0, s1, s2, s3, s4, s5, s6, s7,
                    singleSidsSeg, secAirStateSeg,
                    targetSidsSeg, replSidsSeg,
                    matchIndicesSeg, matchCount,
                    discardChance, rSeg, aSeg,
                    outUsedOrderSeg, outUsedCountSeg, outStatusSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_ore_place_columns_264 failed", t);
        }
    }

    public static int oreStampColumns264ClippedSegments(
            double[] coords, MemorySegment coordsSeg, int oreSize, double maxRadius, double distPerStep,
            int minWorldY, int maxWorldY, int xStart, int zStart, int sizeXZ,
            int clipMinX, int clipMaxX, int clipMinZ, int clipMaxZ,
            int[] minYCol, MemorySegment minYColSeg, int[] maxYCol, MemorySegment maxYColSeg,
            int[] outBounds11, MemorySegment outBounds11Seg) {
        if (!AVAILABLE || MH_ORE_STAMP_COLS_264_CLIPPED == null) {
            throw new IllegalStateException("PillowNativeSimd oreStampColumns264Clipped is not available");
        }
        if (oreSize <= 0 || oreSize > 128 || coords.length < oreSize * 4
                || sizeXZ <= 0 || sizeXZ > 64
                || minWorldY > maxWorldY
                || minYCol.length < sizeXZ * sizeXZ || maxYCol.length < sizeXZ * sizeXZ
                || outBounds11.length < 11) {
            throw new IllegalArgumentException("Invalid arguments for oreStampColumns264ClippedSegments");
        }
        try {
            return (int) MH_ORE_STAMP_COLS_264_CLIPPED.invokeExact(
                    coordsSeg, oreSize, maxRadius, distPerStep,
                    minWorldY, maxWorldY, xStart, zStart, sizeXZ,
                    clipMinX, clipMaxX, clipMinZ, clipMaxZ,
                    minYColSeg, maxYColSeg,
                    outBounds11Seg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_ore_stamp_columns_264_clipped failed", t);
        }
    }

    public static int oreStampColumns264Clipped(
            double[] coords, int oreSize, double maxRadius, double distPerStep,
            int minWorldY, int maxWorldY, int xStart, int zStart, int sizeXZ,
            int clipMinX, int clipMaxX, int clipMinZ, int clipMaxZ,
            int[] minYCol, int[] maxYCol, int[] outBounds11) {
        if (!AVAILABLE || MH_ORE_STAMP_COLS_264_CLIPPED == null) {
            throw new IllegalStateException("PillowNativeSimd oreStampColumns264Clipped is not available");
        }
        Objects.requireNonNull(coords, "coords");
        Objects.requireNonNull(minYCol, "minYCol");
        Objects.requireNonNull(maxYCol, "maxYCol");
        Objects.requireNonNull(outBounds11, "outBounds11");
        if (oreSize <= 0 || oreSize > 128 || coords.length < oreSize * 4
                || sizeXZ <= 0 || sizeXZ > 64
                || minWorldY > maxWorldY
                || minYCol.length < sizeXZ * sizeXZ || maxYCol.length < sizeXZ * sizeXZ
                || outBounds11.length < 11) {
            throw new IllegalArgumentException("Invalid arguments for oreStampColumns264Clipped");
        }
        try {
            return (int) MH_ORE_STAMP_COLS_264_CLIPPED.invokeExact(
                    MemorySegment.ofArray(coords), oreSize, maxRadius, distPerStep,
                    minWorldY, maxWorldY, xStart, zStart, sizeXZ,
                    clipMinX, clipMaxX, clipMinZ, clipMaxZ,
                    MemorySegment.ofArray(minYCol), MemorySegment.ofArray(maxYCol),
                    MemorySegment.ofArray(outBounds11));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_ore_stamp_columns_264_clipped failed", t);
        }
    }

    public static int fill264BiomesSegments(
            int[] cellBiomeIdx, MemorySegment cellBiomeIdxSeg,
            int minQuartX, int secMinQuartY, int minQuartZ,
            int minBlockX, int minBlockY, int minBlockZ,
            long fiddleSeed, int origBits, int initialBiomeIdx,
            int[] outPaletteOrder, MemorySegment outPaletteOrderSeg,
            int[] outPaletteSize, MemorySegment outPaletteSizeSeg,
            long[] outRawLongs, MemorySegment outRawLongsSeg) {
        if (!AVAILABLE || MH_FILL_264_BIOMES == null) {
            throw new IllegalStateException("PillowNativeSimd fill264Biomes is not available");
        }
        if (cellBiomeIdx.length < 216
                || origBits < 1 || origBits > 6
                || initialBiomeIdx < 0 || initialBiomeIdx >= 64
                || outPaletteOrder.length < 64
                || outPaletteSize.length < 1
                || outRawLongs.length < 410) {
            throw new IllegalArgumentException("Invalid arguments for fill264BiomesSegments");
        }
        try {
            return (int) MH_FILL_264_BIOMES.invokeExact(
                    cellBiomeIdxSeg,
                    minQuartX, secMinQuartY, minQuartZ,
                    minBlockX, minBlockY, minBlockZ,
                    fiddleSeed, origBits, initialBiomeIdx,
                    outPaletteOrderSeg,
                    outPaletteSizeSeg,
                    outRawLongsSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_fill_264_biomes failed", t);
        }
    }

    public static int fill264Biomes(
            int[] cellBiomeIdx,
            int minQuartX, int secMinQuartY, int minQuartZ,
            int minBlockX, int minBlockY, int minBlockZ,
            long fiddleSeed, int origBits, int initialBiomeIdx,
            int[] outPaletteOrder, int[] outPaletteSize, long[] outRawLongs) {
        if (!AVAILABLE || MH_FILL_264_BIOMES == null) {
            throw new IllegalStateException("PillowNativeSimd fill264Biomes is not available");
        }
        Objects.requireNonNull(cellBiomeIdx, "cellBiomeIdx");
        Objects.requireNonNull(outPaletteOrder, "outPaletteOrder");
        Objects.requireNonNull(outPaletteSize, "outPaletteSize");
        Objects.requireNonNull(outRawLongs, "outRawLongs");
        if (cellBiomeIdx.length < 216
                || origBits < 1 || origBits > 6
                || initialBiomeIdx < 0 || initialBiomeIdx >= 64
                || outPaletteOrder.length < 64
                || outPaletteSize.length < 1
                || outRawLongs.length < 410) {
            throw new IllegalArgumentException("Invalid arguments for fill264Biomes");
        }
        try {
            return (int) MH_FILL_264_BIOMES.invokeExact(
                    MemorySegment.ofArray(cellBiomeIdx),
                    minQuartX, secMinQuartY, minQuartZ,
                    minBlockX, minBlockY, minBlockZ,
                    fiddleSeed, origBits, initialBiomeIdx,
                    MemorySegment.ofArray(outPaletteOrder),
                    MemorySegment.ofArray(outPaletteSize),
                    MemorySegment.ofArray(outRawLongs));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_fill_264_biomes failed", t);
        }
    }

    public static int fillSubSection264Segments(
            short[] flat, MemorySegment flatSeg,
            byte[] nativeBlocks, MemorySegment nativeBlocksSeg,
            int nativeSizeY, int secRelY, int fbSid, int waterSid,
            boolean hasGrad, int gradSid, boolean gradBeforeBands,
            int secBot, int trueY, int falseY,
            double @org.jspecify.annotations.Nullable [] gradProbs16, MemorySegment gradProbsSeg,
            long rngSeedLo, long rngSeedHi, int chunkMinX, int chunkMinZ,
            int bandCount,
            float @org.jspecify.annotations.Nullable [] bandNoise, MemorySegment bandNoiseSeg,
            byte @org.jspecify.annotations.Nullable [] bandBiomeMask, MemorySegment bandBiomeSeg,
            double @org.jspecify.annotations.Nullable [] bandMin, MemorySegment bandMinSeg,
            double @org.jspecify.annotations.Nullable [] bandMax, MemorySegment bandMaxSeg,
            short @org.jspecify.annotations.Nullable [] bandSid, MemorySegment bandSidSeg,
            int[] outLavaIdx, MemorySegment outLavaSeg,
            int[] outFluidIdx, MemorySegment outFluidSeg,
            int[] outStats, MemorySegment outStatsSeg) {
        if (!AVAILABLE || MH_FILL_SUB_SEC_264 == null) {
            throw new IllegalStateException("PillowNativeSimd fillSubSection264 is not available");
        }
        Objects.requireNonNull(flat, "flat");
        Objects.requireNonNull(nativeBlocks, "nativeBlocks");
        Objects.requireNonNull(outLavaIdx, "outLavaIdx");
        Objects.requireNonNull(outFluidIdx, "outFluidIdx");
        Objects.requireNonNull(outStats, "outStats");
        if (flat.length < 4096 || nativeSizeY <= 0 || nativeSizeY > 512 || secRelY < 0 || secRelY > nativeSizeY - 16
                || nativeBlocks.length < Math.multiplyExact(256, nativeSizeY)
                || fbSid <= 0 || fbSid > 65535
                || outLavaIdx.length < 4096 || outFluidIdx.length < 4096 || outStats.length < 24
                || bandCount < 0 || bandCount > 8) {
            throw new IllegalArgumentException("Invalid arguments for fillSubSection264Segments");
        }
        if (hasGrad && (gradSid <= 0 || gradSid > 65535 || gradProbs16 == null || gradProbs16.length < 16)) {
            throw new IllegalArgumentException("Invalid gradient arguments for fillSubSection264Segments");
        }
        if (bandCount > 0) {
            if (bandNoise == null || bandNoise.length < 4096
                    || bandMin == null || bandMin.length < bandCount
                    || bandMax == null || bandMax.length < bandCount
                    || bandSid == null || bandSid.length < bandCount
                    || (bandBiomeMask != null && bandBiomeMask.length < 4096)) {
                throw new IllegalArgumentException("Invalid band3d arguments for fillSubSection264Segments");
            }
        }
        try {
            MemorySegment fSeg = flatSeg != null ? flatSeg : MemorySegment.ofArray(flat);
            MemorySegment nbSeg = nativeBlocksSeg != null ? nativeBlocksSeg : MemorySegment.ofArray(nativeBlocks);
            MemorySegment gpSeg = hasGrad ? (gradProbsSeg != null ? gradProbsSeg : MemorySegment.ofArray(gradProbs16)) : MemorySegment.NULL;
            MemorySegment bnSeg = bandCount > 0 ? (bandNoiseSeg != null ? bandNoiseSeg : MemorySegment.ofArray(bandNoise)) : MemorySegment.NULL;
            MemorySegment bbSeg = (bandCount > 0 && bandBiomeMask != null) ? (bandBiomeSeg != null ? bandBiomeSeg : MemorySegment.ofArray(bandBiomeMask)) : MemorySegment.NULL;
            MemorySegment bminSeg = bandCount > 0 ? (bandMinSeg != null ? bandMinSeg : MemorySegment.ofArray(bandMin)) : MemorySegment.NULL;
            MemorySegment bmaxSeg = bandCount > 0 ? (bandMaxSeg != null ? bandMaxSeg : MemorySegment.ofArray(bandMax)) : MemorySegment.NULL;
            MemorySegment bsidSeg = bandCount > 0 ? (bandSidSeg != null ? bandSidSeg : MemorySegment.ofArray(bandSid)) : MemorySegment.NULL;
            MemorySegment lSeg = outLavaSeg != null ? outLavaSeg : MemorySegment.ofArray(outLavaIdx);
            MemorySegment flSeg = outFluidSeg != null ? outFluidSeg : MemorySegment.ofArray(outFluidIdx);
            MemorySegment stSeg = outStatsSeg != null ? outStatsSeg : MemorySegment.ofArray(outStats);
            return (int) MH_FILL_SUB_SEC_264.invokeExact(
                    fSeg,
                    nbSeg,
                    nativeSizeY, secRelY, fbSid, waterSid,
                    hasGrad ? 1 : 0, gradSid, gradBeforeBands ? 1 : 0,
                    secBot, trueY, falseY,
                    gpSeg,
                    rngSeedLo, rngSeedHi, chunkMinX, chunkMinZ,
                    bandCount,
                    bnSeg,
                    bbSeg,
                    bminSeg,
                    bmaxSeg,
                    bsidSeg,
                    lSeg,
                    flSeg,
                    stSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_fill_sub_section_264 failed", t);
        }
    }

    public static int lightSkySelfSourcesSegments(
            int[] centerH256, MemorySegment centerHSeg,
            int[] northEdge16, MemorySegment northSeg,
            int[] southEdge16, MemorySegment southSeg,
            int[] westEdge16, MemorySegment westSeg,
            int[] eastEdge16, MemorySegment eastSeg,
            int secMinY, int minLightY, boolean secAir,
            short @org.jspecify.annotations.Nullable [] wFlat, MemorySegment wFlatSeg,
            byte[] dampTable, MemorySegment dampSeg,
            byte[] emptyShapeTable, MemorySegment emptySeg,
            byte[] lightSlab, MemorySegment lightSlabSeg, int slabBaseOff,
            int[] queue, MemorySegment queueSeg, int qTail,
            int[] outState, MemorySegment outStateSeg) {
        if (!AVAILABLE || MH_LIGHT_SKY_SELF_SOURCES == null) {
            throw new IllegalStateException("PillowNativeSimd lightSkySelfSources is not available");
        }
        int tableLen = Math.min(dampTable.length, emptyShapeTable.length);
        if (centerH256.length < 256 || northEdge16.length < 16 || southEdge16.length < 16
                || westEdge16.length < 16 || eastEdge16.length < 16
                || (wFlat != null && wFlat.length < 4096)
                || tableLen <= 0
                || slabBaseOff < 0 || slabBaseOff > lightSlab.length - 4096
                || qTail < 0 || qTail > queue.length || queue.length - qTail < 4096
                || outState.length < 3) {
            throw new IllegalArgumentException("Invalid arguments for lightSkySelfSourcesSegments");
        }
        try {
            MemorySegment wfSeg = (wFlat != null && wFlatSeg != null) ? wFlatSeg : MemorySegment.NULL;
            return (int) MH_LIGHT_SKY_SELF_SOURCES.invokeExact(
                    centerHSeg, northSeg, southSeg, westSeg, eastSeg,
                    secMinY, minLightY, secAir ? 1 : 0,
                    wfSeg,
                    dampSeg, emptySeg, tableLen,
                    lightSlabSeg, slabBaseOff,
                    queueSeg, queue.length, qTail,
                    outStateSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_light_sky_self_sources failed", t);
        }
    }

    public static int fillSubSection264(
            short[] flat, byte[] nativeBlocks,
            int nativeSizeY, int secRelY, int fbSid, int waterSid,
            boolean hasGrad, int gradSid, boolean gradBeforeBands,
            int secBot, int trueY, int falseY, double @org.jspecify.annotations.Nullable [] gradProbs16,
            long rngSeedLo, long rngSeedHi, int chunkMinX, int chunkMinZ,
            int bandCount, float @org.jspecify.annotations.Nullable [] bandNoise,
            byte @org.jspecify.annotations.Nullable [] bandBiomeMask,
            double @org.jspecify.annotations.Nullable [] bandMin,
            double @org.jspecify.annotations.Nullable [] bandMax,
            short @org.jspecify.annotations.Nullable [] bandSid,
            int[] outLavaIdx, int[] outFluidIdx, int[] outStats) {
        if (!AVAILABLE || MH_FILL_SUB_SEC_264 == null) {
            throw new IllegalStateException("PillowNativeSimd fillSubSection264 is not available");
        }
        Objects.requireNonNull(flat, "flat");
        Objects.requireNonNull(nativeBlocks, "nativeBlocks");
        Objects.requireNonNull(outLavaIdx, "outLavaIdx");
        Objects.requireNonNull(outFluidIdx, "outFluidIdx");
        Objects.requireNonNull(outStats, "outStats");
        if (flat.length < 4096 || nativeSizeY <= 0 || nativeSizeY > 512 || secRelY < 0 || secRelY > nativeSizeY - 16
                || nativeBlocks.length < Math.multiplyExact(256, nativeSizeY)
                || fbSid <= 0 || fbSid > 65535
                || outLavaIdx.length < 4096 || outFluidIdx.length < 4096 || outStats.length < 24
                || bandCount < 0 || bandCount > 8) {
            throw new IllegalArgumentException("Invalid arguments for fillSubSection264");
        }
        if (hasGrad && (gradSid <= 0 || gradSid > 65535 || gradProbs16 == null || gradProbs16.length < 16)) {
            throw new IllegalArgumentException("Invalid gradient arguments for fillSubSection264");
        }
        if (bandCount > 0) {
            if (bandNoise == null || bandNoise.length < 4096
                    || bandMin == null || bandMin.length < bandCount
                    || bandMax == null || bandMax.length < bandCount
                    || bandSid == null || bandSid.length < bandCount
                    || (bandBiomeMask != null && bandBiomeMask.length < 4096)) {
                throw new IllegalArgumentException("Invalid band3d arguments for fillSubSection264");
            }
        }
        try {
            MemorySegment gradProbsSeg = hasGrad ? MemorySegment.ofArray(gradProbs16) : MemorySegment.NULL;
            MemorySegment bandNoiseSeg = bandCount > 0 ? MemorySegment.ofArray(bandNoise) : MemorySegment.NULL;
            MemorySegment bandBiomeSeg = (bandCount > 0 && bandBiomeMask != null) ? MemorySegment.ofArray(bandBiomeMask) : MemorySegment.NULL;
            MemorySegment bandMinSeg = bandCount > 0 ? MemorySegment.ofArray(bandMin) : MemorySegment.NULL;
            MemorySegment bandMaxSeg = bandCount > 0 ? MemorySegment.ofArray(bandMax) : MemorySegment.NULL;
            MemorySegment bandSidSeg = bandCount > 0 ? MemorySegment.ofArray(bandSid) : MemorySegment.NULL;
            return (int) MH_FILL_SUB_SEC_264.invokeExact(
                    MemorySegment.ofArray(flat),
                    MemorySegment.ofArray(nativeBlocks),
                    nativeSizeY, secRelY, fbSid, waterSid,
                    hasGrad ? 1 : 0, gradSid, gradBeforeBands ? 1 : 0,
                    secBot, trueY, falseY,
                    gradProbsSeg,
                    rngSeedLo, rngSeedHi, chunkMinX, chunkMinZ,
                    bandCount,
                    bandNoiseSeg,
                    bandBiomeSeg,
                    bandMinSeg,
                    bandMaxSeg,
                    bandSidSeg,
                    MemorySegment.ofArray(outLavaIdx),
                    MemorySegment.ofArray(outFluidIdx),
                    MemorySegment.ofArray(outStats));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_fill_sub_section_264 failed", t);
        }
    }

    public static void densityMinMax(
            float[] out, float[] rhs, int columns, int sizeY, int y0, int subSizeY, boolean isMax) {
        if (!AVAILABLE || MH_DENSITY_MINMAX == null) {
            throw new IllegalStateException("PillowNativeSimd densityMinMax is not available");
        }
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(rhs, "rhs");
        if (columns <= 0 || sizeY <= 0 || subSizeY <= 0 || y0 < 0 || Math.addExact(y0, subSizeY) > sizeY) {
            throw new IllegalArgumentException("Invalid bounds for densityMinMax");
        }
        int totalOut = Math.multiplyExact(columns, sizeY);
        int totalSub = Math.multiplyExact(columns, subSizeY);
        if (totalOut > out.length || totalOut > MAX_CRITICAL_VOLUME || totalSub > rhs.length) {
            throw new IllegalArgumentException("Array length or critical bound exceeded for densityMinMax");
        }
        try {
            MH_DENSITY_MINMAX.invokeExact(
                    MemorySegment.ofArray(out), MemorySegment.ofArray(rhs),
                    columns, sizeY, y0, subSizeY, isMax ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_density_minmax failed", t);
        }
    }

    public static void densityLerpSegments(
            float[] out, MemorySegment outSeg,
            float @org.jspecify.annotations.Nullable [] b1, MemorySegment b1Seg,
            float @org.jspecify.annotations.Nullable [] b2, MemorySegment b2Seg,
            int columns, int sizeY, int y0, int subSizeY, int mode, float constVal) {
        if (!AVAILABLE || MH_DENSITY_LERP == null) {
            throw new IllegalStateException("PillowNativeSimd densityLerp is not available");
        }
        if (mode < 0 || mode > 2 || columns <= 0 || sizeY <= 0 || subSizeY <= 0
                || y0 < 0 || Math.addExact(y0, subSizeY) > sizeY) {
            throw new IllegalArgumentException("Invalid bounds for densityLerpSegments");
        }
        int totalOut = Math.multiplyExact(columns, sizeY);
        int totalSub = Math.multiplyExact(columns, subSizeY);
        if (totalOut > out.length || totalOut > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("out length or critical bound exceeded for densityLerpSegments");
        }
        if (mode == 0 && (b1 == null || b2 == null || b1.length < totalSub || b2.length < totalSub || y0 != 0 || subSizeY != sizeY)) {
            throw new IllegalArgumentException("Invalid buffers for general densityLerpSegments");
        }
        if (mode == 1 && (b2 == null || b2.length < totalSub)) {
            throw new IllegalArgumentException("Invalid b2 buffer for ConstFirst densityLerpSegments");
        }
        if (mode == 2 && (b1 == null || b1.length < totalSub)) {
            throw new IllegalArgumentException("Invalid b1 buffer for ConstSecond densityLerpSegments");
        }
        MemorySegment s1 = (mode == 1 || b1 == null) ? MemorySegment.NULL : b1Seg;
        MemorySegment s2 = (mode == 2 || b2 == null) ? MemorySegment.NULL : b2Seg;
        try {
            MH_DENSITY_LERP.invokeExact(
                    outSeg, s1, s2,
                    columns, sizeY, y0, subSizeY, mode, constVal);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_density_lerp failed", t);
        }
    }

    public static void densityLerp(
            float[] out, float @org.jspecify.annotations.Nullable [] b1, float @org.jspecify.annotations.Nullable [] b2,
            int columns, int sizeY, int y0, int subSizeY, int mode, float constVal) {
        if (!AVAILABLE || MH_DENSITY_LERP == null) {
            throw new IllegalStateException("PillowNativeSimd densityLerp is not available");
        }
        Objects.requireNonNull(out, "out");
        if (mode < 0 || mode > 2 || columns <= 0 || sizeY <= 0 || subSizeY <= 0
                || y0 < 0 || Math.addExact(y0, subSizeY) > sizeY) {
            throw new IllegalArgumentException("Invalid bounds for densityLerp");
        }
        int totalOut = Math.multiplyExact(columns, sizeY);
        int totalSub = Math.multiplyExact(columns, subSizeY);
        if (totalOut > out.length || totalOut > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("out length or critical bound exceeded for densityLerp");
        }
        if (mode == 0 && (b1 == null || b2 == null || b1.length < totalSub || b2.length < totalSub || y0 != 0 || subSizeY != sizeY)) {
            throw new IllegalArgumentException("Invalid buffers for general densityLerp");
        }
        if (mode == 1 && (b2 == null || b2.length < totalSub)) {
            throw new IllegalArgumentException("Invalid b2 buffer for ConstFirst densityLerp");
        }
        if (mode == 2 && (b1 == null || b1.length < totalSub)) {
            throw new IllegalArgumentException("Invalid b1 buffer for ConstSecond densityLerp");
        }
        MemorySegment s1 = (mode == 1 || b1 == null) ? MemorySegment.NULL : MemorySegment.ofArray(b1);
        MemorySegment s2 = (mode == 2 || b2 == null) ? MemorySegment.NULL : MemorySegment.ofArray(b2);
        try {
            MH_DENSITY_LERP.invokeExact(
                    MemorySegment.ofArray(out), s1, s2,
                    columns, sizeY, y0, subSizeY, mode, constVal);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_density_lerp failed", t);
        }
    }

    public static void rangeChoiceBlendShrunk(
            float[] in, float[] subVals, float[] out,
            int columns, int sizeY, int y0, int subSizeY,
            float minInc, float maxExc, boolean writeWhenInRange) {
        if (!AVAILABLE || MH_RANGE_BLEND_SHRUNK == null) {
            throw new IllegalStateException("PillowNativeSimd rangeChoiceBlendShrunk is not available");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(subVals, "subVals");
        Objects.requireNonNull(out, "out");
        if (columns <= 0 || sizeY <= 0 || subSizeY <= 0 || y0 < 0 || Math.addExact(y0, subSizeY) > sizeY) {
            throw new IllegalArgumentException("Invalid bounds for rangeChoiceBlendShrunk");
        }
        int totalOut = Math.multiplyExact(columns, sizeY);
        int totalSub = Math.multiplyExact(columns, subSizeY);
        if (totalOut > in.length || totalOut > out.length || totalOut > MAX_CRITICAL_VOLUME || totalSub > subVals.length) {
            throw new IllegalArgumentException("Array length or critical bound exceeded for rangeChoiceBlendShrunk");
        }
        try {
            MH_RANGE_BLEND_SHRUNK.invokeExact(
                    MemorySegment.ofArray(in), MemorySegment.ofArray(subVals), MemorySegment.ofArray(out),
                    columns, sizeY, y0, subSizeY, minInc, maxExc, writeWhenInRange ? 1 : 0);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_range_choice_blend_shrunk failed", t);
        }
    }

    public static void rangeScanY(
            float[] in, int columns, int sizeY, float minInc, float maxExc, int[] out4) {
        if (!AVAILABLE || MH_RANGE_SCAN_Y == null) {
            throw new IllegalStateException("PillowNativeSimd rangeScanY is not available");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out4, "out4");
        if (columns <= 0 || sizeY <= 0 || out4.length < 4) {
            throw new IllegalArgumentException("Invalid bounds for rangeScanY");
        }
        int total = Math.multiplyExact(columns, sizeY);
        if (total > in.length || total > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("Array length or critical bound exceeded for rangeScanY");
        }
        try {
            MH_RANGE_SCAN_Y.invokeExact(
                    MemorySegment.ofArray(in), columns, sizeY, minInc, maxExc, MemorySegment.ofArray(out4));
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_range_scan_y failed", t);
        }
    }

    public static int isaMask() {
        return ISA_MASK;
    }

    public static void upscaleTrilinear4x8x4SqueezeSegments(
            float[] in, MemorySegment inSeg, float[] out, MemorySegment outSeg,
            int cxCount, int cyCount, int czCount,
            int inStrideX, int inStrideZ, int outStrideX, int outStrideZ,
            boolean hasMul, float mul) {
        if (!AVAILABLE || MH_UPSCALE_4X8X4_SQUEEZE == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleTrilinear4x8x4Squeeze is not available");
        }
        if (cxCount <= 0 || cyCount <= 0 || czCount <= 0) {
            return;
        }
        try {
            MH_UPSCALE_4X8X4_SQUEEZE.invokeExact(inSeg, outSeg, cxCount, cyCount, czCount,
                    inStrideX, inStrideZ, outStrideX, outStrideZ, hasMul ? 1 : 0, mul);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_upscale_trilinear_4x8x4_squeeze failed", t);
        }
    }

    public static void upscaleTrilinear4x8x4UnalignedYSqueezeSegments(
            float[] in, MemorySegment inSeg, float[] out, MemorySegment outSeg,
            int cxCount, int cyCount, int czCount, int minCellOutY, int outSizeY,
            int inStrideX, int inStrideZ, int outStrideX, int outStrideZ,
            boolean hasMul, float mul) {
        if (!AVAILABLE || MH_UPSCALE_4X8X4_UNALIGNED_Y_SQUEEZE == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleTrilinear4x8x4UnalignedYSqueeze is not available");
        }
        if (cxCount <= 0 || cyCount <= 0 || czCount <= 0 || outSizeY <= 0) {
            return;
        }
        try {
            MH_UPSCALE_4X8X4_UNALIGNED_Y_SQUEEZE.invokeExact(inSeg, outSeg, cxCount, cyCount, czCount,
                    minCellOutY, outSizeY, inStrideX, inStrideZ, outStrideX, outStrideZ, hasMul ? 1 : 0, mul);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_upscale_trilinear_4x8x4_unaligned_y_squeeze failed", t);
        }
    }

    public static int carveCaveBranchSegments(
            double[] coords, MemorySegment coordsSeg,
            int @org.jspecify.annotations.Nullable [] stepIndices, MemorySegment stepIndicesSeg,
            int count, int mode, int dist, float thickness, double branchFloorLevel,
            int chunkX, int chunkZ, int maskMinY, int maskMaxY, int maskHeight, int maskMinSecY,
            long[] maskWords, MemorySegment maskWordsSeg,
            long[] carvedColumns, MemorySegment carvedColumnsSeg,
            int[] carvedSectionBits, MemorySegment carvedSectionBitsSeg,
            int[] outMeta, MemorySegment outMetaSeg) {
        if (!AVAILABLE || MH_CARVE_CAVE_BRANCH == null) {
            return -1;
        }
        MemorySegment effStepsSeg = stepIndices != null ? stepIndicesSeg : MemorySegment.NULL;
        try {
            return (int) MH_CARVE_CAVE_BRANCH.invokeExact(
                    coordsSeg, effStepsSeg,
                    count, mode, dist, thickness, branchFloorLevel,
                    chunkX, chunkZ, maskMinY, maskMaxY, maskHeight, maskMinSecY,
                    maskWordsSeg, maskWords.length, carvedColumnsSeg, carvedSectionBitsSeg, outMetaSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_carve_cave_branch failed", t);
        }
    }

    public static int applyCarvingOverlay264Segments(
            short[] flat, MemorySegment flatSeg,
            byte[] plainSolidBytes, MemorySegment plainSolidBytesSeg,
            byte[] nativeBlocks, MemorySegment nativeBlocksSeg,
            int nativeSizeY, int secRelY, int secBot, int chunkMinX, int chunkMinZ, int uncarvableSid,
            long[] maskWords, MemorySegment maskWordsSeg,
            long[] carvedColumns, MemorySegment carvedColumnsSeg,
            int[] carvedSectionBits, MemorySegment carvedSectionBitsSeg,
            int maskMinY, int maskHeight, int maskMinSecY, int secY,
            int skipSamplingAboveY, int lavaBoundary, int lavaFluidLevel,
            int globalFluidLevel, int globalFluidKind, long rngSeedLo, long rngSeedHi,
            int minGridX, int minGridY, int minGridZ,
            int gridSizeX, int gridSizeY, int gridSizeZ,
            int[] aquiferLocX, MemorySegment locXSeg,
            int[] aquiferLocY, MemorySegment locYSeg,
            int[] aquiferLocZ, MemorySegment locZSeg,
            int[] aquiferFluidLevel, MemorySegment fLevelSeg,
            byte[] aquiferFluidKind, MemorySegment fKindSeg,
            int @org.jspecify.annotations.Nullable [] surfaceLevelGrid, MemorySegment surfSeg,
            int surfMinQX, int surfMinQZ, int surfSizeX, int surfSizeZ,
            NoiseStackDesc barrierStack, double barrierXzScale, double barrierYScale,
            @org.jspecify.annotations.Nullable NoiseStackDesc floodedStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc spreadStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc lavaStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc shiftStack,
            @org.jspecify.annotations.Nullable NoiseStackDesc erosionStack,
            double @org.jspecify.annotations.Nullable [] fluidScales8, MemorySegment scalesSeg,
            int wayBelowMinY, int exclMode,
            int[] outFluidIdx, MemorySegment outFluidIdxSeg,
            int[] outState, MemorySegment outStateSeg) {
        if (!AVAILABLE || MH_APPLY_CARVING_OVERLAY_264 == null) {
            return -1;
        }
        MemorySegment effSurfSeg = surfaceLevelGrid != null ? surfSeg : MemorySegment.NULL;
        int effSurfX = surfaceLevelGrid != null ? surfSizeX : 0;
        int effSurfZ = surfaceLevelGrid != null ? surfSizeZ : 0;
        MemorySegment fSeg = floodedStack != null ? floodedStack.segment : MemorySegment.NULL;
        MemorySegment sSeg = spreadStack != null ? spreadStack.segment : MemorySegment.NULL;
        MemorySegment lSeg = lavaStack != null ? lavaStack.segment : MemorySegment.NULL;
        MemorySegment shSeg = shiftStack != null ? shiftStack.segment : MemorySegment.NULL;
        MemorySegment erSeg = erosionStack != null ? erosionStack.segment : MemorySegment.NULL;
        MemorySegment effScalesSeg = fluidScales8 != null ? scalesSeg : MemorySegment.NULL;
        try {
            return (int) MH_APPLY_CARVING_OVERLAY_264.invokeExact(
                    flatSeg, plainSolidBytesSeg, plainSolidBytes.length,
                    nativeBlocksSeg, nativeSizeY, secRelY, secBot, chunkMinX, chunkMinZ, uncarvableSid,
                    maskWordsSeg, maskWords.length, carvedColumnsSeg, carvedSectionBitsSeg,
                    maskMinY, maskHeight, maskMinSecY, secY,
                    skipSamplingAboveY, lavaBoundary, lavaFluidLevel,
                    globalFluidLevel, globalFluidKind, rngSeedLo, rngSeedHi,
                    minGridX, minGridY, minGridZ, gridSizeX, gridSizeY, gridSizeZ,
                    locXSeg, locYSeg, locZSeg, fLevelSeg, fKindSeg,
                    effSurfSeg, surfMinQX, surfMinQZ, effSurfX, effSurfZ,
                    barrierStack.segment, barrierXzScale, barrierYScale,
                    fSeg, sSeg, lSeg, shSeg, erSeg, effScalesSeg, wayBelowMinY, exclMode,
                    outFluidIdxSeg, outStateSeg);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_apply_carving_overlay_264 failed", t);
        }
    }

    public static int lz4CompressFramedSegments(
            byte[] src, MemorySegment srcSeg, int srcLen,
            byte[] dst, MemorySegment dstSeg, int dstOff) {
        if (!AVAILABLE || MH_LZ4_COMPRESS_FRAMED == null
                || srcLen < 0 || srcLen > MAX_CRITICAL_LZ4_LEN || srcLen > src.length
                || dstOff < 0 || dstOff > dst.length) {
            return -1;
        }
        try {
            return (int) MH_LZ4_COMPRESS_FRAMED.invokeExact(srcSeg, srcLen, dstSeg, dstOff, dst.length);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_lz4_compress_framed failed", t);
        }
    }

    public static String backendName() {
        return ACTIVE_BACKEND;
    }

    public static void perlinVolume3d(
            float[] raw,
            int[] perm512, float[] permGx, float[] permGy, float[] permGz,
            int[] xPerm0, int[] xPerm1, float[] xFrac, float[] xSmooth,
            int[] zFloor, float[] zFrac, float[] zSmooth,
            float[] yFrac, float[] ySmooth,
            int[] runYFloor, int[] runEnd,
            int sizeX, int sizeY, int sizeZ, int runCount, float amplitude) {
        perlinVolume3d(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFrac, ySmooth, runYFloor, runEnd,
                sizeX, sizeY, sizeZ, runCount, amplitude, false);
    }

    public static void perlinVolume3d(
            float[] raw,
            int[] perm512, float[] permGx, float[] permGy, float[] permGz,
            int[] xPerm0, int[] xPerm1, float[] xFrac, float[] xSmooth,
            int[] zFloor, float[] zFrac, float[] zSmooth,
            float[] yFrac, float[] ySmooth,
            int[] runYFloor, int[] runEnd,
            int sizeX, int sizeY, int sizeZ, int runCount, float amplitude, boolean xOuter) {
        if (!AVAILABLE) {
            throw new IllegalStateException("PillowNativeSimd is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(perm512, "perm512");
        Objects.requireNonNull(permGx, "permGx");
        Objects.requireNonNull(permGy, "permGy");
        Objects.requireNonNull(permGz, "permGz");
        Objects.requireNonNull(xPerm0, "xPerm0");
        Objects.requireNonNull(xPerm1, "xPerm1");
        Objects.requireNonNull(xFrac, "xFrac");
        Objects.requireNonNull(xSmooth, "xSmooth");
        Objects.requireNonNull(zFloor, "zFloor");
        Objects.requireNonNull(zFrac, "zFrac");
        Objects.requireNonNull(zSmooth, "zSmooth");
        Objects.requireNonNull(yFrac, "yFrac");
        Objects.requireNonNull(ySmooth, "ySmooth");
        Objects.requireNonNull(runYFloor, "runYFloor");
        Objects.requireNonNull(runEnd, "runEnd");
        if (sizeX < 0 || sizeY < 0 || sizeZ < 0 || runCount < 0 || runCount > sizeY) {
            throw new IllegalArgumentException("Invalid volume dimensions");
        }
        int total = Math.multiplyExact(Math.multiplyExact(sizeX, sizeZ), sizeY);
        if (total == 0 || runCount == 0) {
            return;
        }
        if (total > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("Volume exceeds critical downcall bound: " + total);
        }
        if (raw.length < total
                || perm512.length < 512 || permGx.length < 512 || permGy.length < 512 || permGz.length < 512
                || xPerm0.length < sizeX || xPerm1.length < sizeX || xFrac.length < sizeX || xSmooth.length < sizeX
                || zFloor.length < sizeZ || zFrac.length < sizeZ || zSmooth.length < sizeZ
                || yFrac.length < sizeY || ySmooth.length < sizeY
                || runYFloor.length < runCount || runEnd.length < runCount) {
            throw new IllegalArgumentException("Array length too small for perlinVolume3d");
        }
        int prevEnd = 0;
        for (int r = 0; r < runCount; ++r) {
            int end = runEnd[r];
            if (end < prevEnd || end > sizeY) {
                throw new IllegalArgumentException("Invalid runEnd[" + r + "]: " + end);
            }
            prevEnd = end;
        }
        try {
            MH_PERLIN_VOL_3D.invokeExact(
                    MemorySegment.ofArray(raw),
                    MemorySegment.ofArray(perm512),
                    MemorySegment.ofArray(permGx),
                    MemorySegment.ofArray(permGy),
                    MemorySegment.ofArray(permGz),
                    MemorySegment.ofArray(xPerm0),
                    MemorySegment.ofArray(xPerm1),
                    MemorySegment.ofArray(xFrac),
                    MemorySegment.ofArray(xSmooth),
                    MemorySegment.ofArray(zFloor),
                    MemorySegment.ofArray(zFrac),
                    MemorySegment.ofArray(zSmooth),
                    MemorySegment.ofArray(yFrac),
                    MemorySegment.ofArray(ySmooth),
                    MemorySegment.ofArray(runYFloor),
                    MemorySegment.ofArray(runEnd),
                    sizeX, sizeY, sizeZ, runCount, amplitude, xOuter ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_perlin_volume_3d failed", t);
        }
    }

    /**
     * Thread-confined, pre-validated active-Y mask for multi-octave {@link #smearedMasked} calls.
     * Arrays are private and exclusively populated by {@link #populate} on the owning thread so
     * callers can validate once per volume instead of re-scanning all active entries on every octave.
     */
    public static final class ActiveMask {
        private final Thread owner = Thread.currentThread();
        private int[] counts = new int[64];
        private int[] activeY = new int[2048];
        private int sizeX = -1;
        private int sizeY = -1;
        private int sizeZ = -1;
        private int totalActive;

        public int populate(float[] mask, int sizeX, int sizeY, int sizeZ, float skipValue) {
            if (Thread.currentThread() != this.owner) {
                throw new IllegalStateException("ActiveMask is thread-confined");
            }
            this.sizeX = -1;
            this.sizeY = -1;
            this.sizeZ = -1;
            this.totalActive = 0;
            Objects.requireNonNull(mask, "mask");
            if (sizeX < 0 || sizeY < 0 || sizeZ < 0) {
                throw new IllegalArgumentException("Invalid masked volume dimensions");
            }
            int cols = Math.multiplyExact(sizeX, sizeZ);
            int total = Math.multiplyExact(cols, sizeY);
            if (mask.length < total) {
                throw new IllegalArgumentException("Mask array too small: " + mask.length + " < " + total);
            }
            if (this.counts.length < cols) {
                this.counts = new int[Math.max(cols, this.counts.length << 1)];
            }
            if (this.activeY.length < total) {
                this.activeY = new int[Math.max(total, this.activeY.length << 1)];
            }
            final int[] cArr = this.counts;
            final int[] yArr = this.activeY;
            int totalAct = 0;
            int colBase = 0;
            for (int c = 0; c < cols; ++c) {
                int cnt = 0;
                for (int y = 0; y < sizeY; ++y) {
                    if (mask[colBase + y] != skipValue) {
                        yArr[colBase + cnt++] = y;
                    }
                }
                cArr[c] = cnt;
                totalAct += cnt;
                colBase += sizeY;
            }
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.totalActive = totalAct;
            return totalAct;
        }

        public int activeCount(int col) {
            if (Thread.currentThread() != this.owner) {
                throw new IllegalStateException("ActiveMask is thread-confined");
            }
            if (this.sizeX < 0 || this.sizeY < 0 || this.sizeZ < 0) {
                throw new IllegalStateException("ActiveMask is unpopulated or invalidated");
            }
            int cols = this.sizeX * this.sizeZ;
            if (col < 0 || col >= cols) {
                throw new IndexOutOfBoundsException("ActiveMask column out of bounds: " + col + " (cols=" + cols + ")");
            }
            return this.counts[col];
        }

        public int activeY(int index) {
            if (Thread.currentThread() != this.owner) {
                throw new IllegalStateException("ActiveMask is thread-confined");
            }
            if (this.sizeX < 0 || this.sizeY < 0 || this.sizeZ < 0) {
                throw new IllegalStateException("ActiveMask is unpopulated or invalidated");
            }
            int total = this.sizeX * this.sizeY * this.sizeZ;
            if (index < 0 || index >= total) {
                throw new IndexOutOfBoundsException("ActiveMask index out of bounds: " + index + " (total=" + total + ")");
            }
            int col = index / this.sizeY;
            int slot = index - col * this.sizeY;
            if (slot >= this.counts[col]) {
                throw new IndexOutOfBoundsException("ActiveMask inactive slot: col=" + col + " slot=" + slot + " count=" + this.counts[col]);
            }
            return this.activeY[index];
        }

        public int totalActive() {
            if (Thread.currentThread() != this.owner) {
                throw new IllegalStateException("ActiveMask is thread-confined");
            }
            return this.totalActive;
        }
    }

    public static void smearedMasked(
            float[] raw,
            int[] perm512, float[] permGx, float[] permGy, float[] permGz,
            int[] xPerm0, int[] xPerm1, float[] xFrac, float[] xSmooth,
            int[] zFloor, float[] zFrac, float[] zSmooth,
            int[] yFloorArr, float[] yFudged, float[] ySmooth,
            ActiveMask activeMask,
            int sizeX, int sizeY, int sizeZ, float amplitude) {
        smearedMasked(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, activeMask,
                sizeX, sizeY, sizeZ, amplitude, false);
    }

    public static void smearedMasked(
            float[] raw,
            int[] perm512, float[] permGx, float[] permGy, float[] permGz,
            int[] xPerm0, int[] xPerm1, float[] xFrac, float[] xSmooth,
            int[] zFloor, float[] zFrac, float[] zSmooth,
            int[] yFloorArr, float[] yFudged, float[] ySmooth,
            ActiveMask activeMask,
            int sizeX, int sizeY, int sizeZ, float amplitude, boolean xOuter) {
        if (!AVAILABLE) {
            throw new IllegalStateException("PillowNativeSimd is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(perm512, "perm512");
        Objects.requireNonNull(permGx, "permGx");
        Objects.requireNonNull(permGy, "permGy");
        Objects.requireNonNull(permGz, "permGz");
        Objects.requireNonNull(xPerm0, "xPerm0");
        Objects.requireNonNull(xPerm1, "xPerm1");
        Objects.requireNonNull(xFrac, "xFrac");
        Objects.requireNonNull(xSmooth, "xSmooth");
        Objects.requireNonNull(zFloor, "zFloor");
        Objects.requireNonNull(zFrac, "zFrac");
        Objects.requireNonNull(zSmooth, "zSmooth");
        Objects.requireNonNull(yFloorArr, "yFloorArr");
        Objects.requireNonNull(yFudged, "yFudged");
        Objects.requireNonNull(ySmooth, "ySmooth");
        Objects.requireNonNull(activeMask, "activeMask");
        if (Thread.currentThread() != activeMask.owner) {
            throw new IllegalStateException("ActiveMask is thread-confined");
        }
        if (sizeX < 0 || sizeY < 0 || sizeZ < 0) {
            throw new IllegalArgumentException("Invalid masked volume dimensions");
        }
        if (activeMask.sizeX != sizeX || activeMask.sizeY != sizeY || activeMask.sizeZ != sizeZ) {
            throw new IllegalArgumentException("ActiveMask dimensions do not match volume");
        }
        int cols = Math.multiplyExact(sizeX, sizeZ);
        int total = Math.multiplyExact(cols, sizeY);
        if (total == 0 || activeMask.totalActive == 0) {
            return;
        }
        if (total > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("Masked volume exceeds critical downcall bound: " + total);
        }
        if (raw.length < total
                || perm512.length < 512 || permGx.length < 512 || permGy.length < 512 || permGz.length < 512
                || xPerm0.length < sizeX || xPerm1.length < sizeX || xFrac.length < sizeX || xSmooth.length < sizeX
                || zFloor.length < sizeZ || zFrac.length < sizeZ || zSmooth.length < sizeZ
                || yFloorArr.length < sizeY || yFudged.length < sizeY || ySmooth.length < sizeY) {
            throw new IllegalArgumentException("Array length too small for smearedMasked");
        }
        try {
            MH_SMEARED_MASKED.invokeExact(
                    MemorySegment.ofArray(raw),
                    MemorySegment.ofArray(perm512),
                    MemorySegment.ofArray(permGx),
                    MemorySegment.ofArray(permGy),
                    MemorySegment.ofArray(permGz),
                    MemorySegment.ofArray(xPerm0),
                    MemorySegment.ofArray(xPerm1),
                    MemorySegment.ofArray(xFrac),
                    MemorySegment.ofArray(xSmooth),
                    MemorySegment.ofArray(zFloor),
                    MemorySegment.ofArray(zFrac),
                    MemorySegment.ofArray(zSmooth),
                    MemorySegment.ofArray(yFloorArr),
                    MemorySegment.ofArray(yFudged),
                    MemorySegment.ofArray(ySmooth),
                    MemorySegment.ofArray(activeMask.counts),
                    MemorySegment.ofArray(activeMask.activeY),
                    sizeX, sizeY, sizeZ, amplitude, xOuter ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_smeared_masked failed", t);
        }
    }

    public static void smearedMasked(
            float[] raw,
            int[] perm512, float[] permGx, float[] permGy, float[] permGz,
            int[] xPerm0, int[] xPerm1, float[] xFrac, float[] xSmooth,
            int[] zFloor, float[] zFrac, float[] zSmooth,
            int[] yFloorArr, float[] yFudged, float[] ySmooth,
            int[] colActiveCount, int[] colActiveY,
            int sizeX, int sizeY, int sizeZ, float amplitude) {
        smearedMasked(raw, perm512, permGx, permGy, permGz, xPerm0, xPerm1, xFrac, xSmooth,
                zFloor, zFrac, zSmooth, yFloorArr, yFudged, ySmooth, colActiveCount, colActiveY,
                sizeX, sizeY, sizeZ, amplitude, false);
    }

    public static void smearedMasked(
            float[] raw,
            int[] perm512, float[] permGx, float[] permGy, float[] permGz,
            int[] xPerm0, int[] xPerm1, float[] xFrac, float[] xSmooth,
            int[] zFloor, float[] zFrac, float[] zSmooth,
            int[] yFloorArr, float[] yFudged, float[] ySmooth,
            int[] colActiveCount, int[] colActiveY,
            int sizeX, int sizeY, int sizeZ, float amplitude, boolean xOuter) {
        if (!AVAILABLE) {
            throw new IllegalStateException("PillowNativeSimd is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(perm512, "perm512");
        Objects.requireNonNull(permGx, "permGx");
        Objects.requireNonNull(permGy, "permGy");
        Objects.requireNonNull(permGz, "permGz");
        Objects.requireNonNull(xPerm0, "xPerm0");
        Objects.requireNonNull(xPerm1, "xPerm1");
        Objects.requireNonNull(xFrac, "xFrac");
        Objects.requireNonNull(xSmooth, "xSmooth");
        Objects.requireNonNull(zFloor, "zFloor");
        Objects.requireNonNull(zFrac, "zFrac");
        Objects.requireNonNull(zSmooth, "zSmooth");
        Objects.requireNonNull(yFloorArr, "yFloorArr");
        Objects.requireNonNull(yFudged, "yFudged");
        Objects.requireNonNull(ySmooth, "ySmooth");
        Objects.requireNonNull(colActiveCount, "colActiveCount");
        Objects.requireNonNull(colActiveY, "colActiveY");
        if (sizeX < 0 || sizeY < 0 || sizeZ < 0) {
            throw new IllegalArgumentException("Invalid masked volume dimensions");
        }
        int cols = Math.multiplyExact(sizeX, sizeZ);
        int total = Math.multiplyExact(cols, sizeY);
        if (total == 0) {
            return;
        }
        if (total > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("Masked volume exceeds critical downcall bound: " + total);
        }
        if (raw.length < total
                || perm512.length < 512 || permGx.length < 512 || permGy.length < 512 || permGz.length < 512
                || xPerm0.length < sizeX || xPerm1.length < sizeX || xFrac.length < sizeX || xSmooth.length < sizeX
                || zFloor.length < sizeZ || zFrac.length < sizeZ || zSmooth.length < sizeZ
                || yFloorArr.length < sizeY || yFudged.length < sizeY || ySmooth.length < sizeY
                || colActiveCount.length < cols || colActiveY.length < total) {
            throw new IllegalArgumentException("Array length too small for smearedMasked");
        }
        for (int c = 0; c < cols; ++c) {
            int cnt = colActiveCount[c];
            if (cnt < 0 || cnt > sizeY) {
                throw new IllegalArgumentException("Invalid colActiveCount[" + c + "]: " + cnt);
            }
            int base = c * sizeY;
            int prevY = -1;
            for (int a = 0; a < cnt; ++a) {
                int y = colActiveY[base + a];
                if (y < 0 || y >= sizeY || y <= prevY) {
                    throw new IllegalArgumentException("Invalid or non-monotonic colActiveY[" + (base + a) + "]: " + y);
                }
                prevY = y;
            }
        }
        try {
            MH_SMEARED_MASKED.invokeExact(
                    MemorySegment.ofArray(raw),
                    MemorySegment.ofArray(perm512),
                    MemorySegment.ofArray(permGx),
                    MemorySegment.ofArray(permGy),
                    MemorySegment.ofArray(permGz),
                    MemorySegment.ofArray(xPerm0),
                    MemorySegment.ofArray(xPerm1),
                    MemorySegment.ofArray(xFrac),
                    MemorySegment.ofArray(xSmooth),
                    MemorySegment.ofArray(zFloor),
                    MemorySegment.ofArray(zFrac),
                    MemorySegment.ofArray(zSmooth),
                    MemorySegment.ofArray(yFloorArr),
                    MemorySegment.ofArray(yFudged),
                    MemorySegment.ofArray(ySmooth),
                    MemorySegment.ofArray(colActiveCount),
                    MemorySegment.ofArray(colActiveY),
                    sizeX, sizeY, sizeZ, amplitude, xOuter ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_smeared_masked failed", t);
        }
    }

    public static void perlinShiftedY0(
            double[] xs, double[] zs, float[] out, int count,
            double freq, float amp, double offsetX, double offsetZ, float y0Smooth,
            int[] p0, int[] p1, float[] g4) {
        if (!AVAILABLE) {
            throw new IllegalStateException("PillowNativeSimd is not available");
        }
        Objects.requireNonNull(xs, "xs");
        Objects.requireNonNull(zs, "zs");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(p0, "p0");
        Objects.requireNonNull(p1, "p1");
        Objects.requireNonNull(g4, "g4");
        if (count < 0) {
            throw new IllegalArgumentException("Negative count for perlinShiftedY0: " + count);
        }
        if (count > MAX_CRITICAL_SHIFTED) {
            throw new IllegalArgumentException("Shifted count exceeds critical downcall bound: " + count);
        }
        if (xs.length < count || zs.length < count || out.length < count
                || p0.length < 257 || p1.length < 257 || g4.length < 2048) {
            throw new IllegalArgumentException("Invalid array lengths for perlinShiftedY0");
        }
        if (count == 0) {
            return;
        }
        try {
            MH_PERLIN_SHIFTED_Y0.invokeExact(
                    MemorySegment.ofArray(xs),
                    MemorySegment.ofArray(zs),
                    MemorySegment.ofArray(out),
                    count, freq, amp, offsetX, offsetZ, y0Smooth,
                    MemorySegment.ofArray(p0),
                    MemorySegment.ofArray(p1),
                    MemorySegment.ofArray(g4));
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_perlin_shifted_y0 failed", t);
        }
    }

    public static void rangeChoiceBlendConst(
            float[] in, float[] out, int count, float minInc, float maxExc, float inConst) {
        if (!AVAILABLE || MH_RANGE_BLEND_CONST == null) {
            throw new IllegalStateException("PillowNativeSimd rangeChoiceBlendConst is not available");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        if (count < 0) {
            throw new IllegalArgumentException("Negative count for rangeChoiceBlendConst: " + count);
        }
        if (count > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("rangeChoiceBlendConst count exceeds critical downcall bound: " + count);
        }
        if (in.length < count || out.length < count) {
            throw new IllegalArgumentException("Array length too small for rangeChoiceBlendConst");
        }
        if (count == 0) {
            return;
        }
        try {
            MH_RANGE_BLEND_CONST.invokeExact(
                    MemorySegment.ofArray(in),
                    MemorySegment.ofArray(out),
                    count, minInc, maxExc, inConst);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_range_choice_blend_const failed", t);
        }
    }

    public static void trilinearInterp4x8x4(
            float[] cells, float[] out,
            int outSizeX, int outSizeY, int outSizeZ,
            int cellSizeXCount, int cellSizeYCount, int cellSizeZCount,
            int k1, int l1, int i2,
            int offX, int offY, int offZ) {
        if (!AVAILABLE || MH_TRILINEAR_4X8X4 == null) {
            throw new IllegalStateException("PillowNativeSimd trilinearInterp4x8x4 is not available");
        }
        Objects.requireNonNull(cells, "cells");
        Objects.requireNonNull(out, "out");
        if (cells == out) {
            throw new IllegalArgumentException("cells and out arrays must not alias");
        }
        if (outSizeX < 0 || outSizeY < 0 || outSizeZ < 0
                || cellSizeXCount < 0 || cellSizeYCount < 0 || cellSizeZCount < 0
                || k1 < 0 || l1 < 0 || i2 < 0
                || offX < 0 || offY < 0 || offZ < 0) {
            throw new IllegalArgumentException("Negative dimension or offset for trilinearInterp4x8x4");
        }
        if (k1 == 0 || l1 == 0 || i2 == 0) {
            return;
        }
        if (k1 > cellSizeXCount || l1 > cellSizeYCount || i2 > cellSizeZCount) {
            throw new IllegalArgumentException("Cell counts exceed cell grid dimensions");
        }
        int cellTotal = Math.multiplyExact(Math.multiplyExact(cellSizeXCount, cellSizeYCount), cellSizeZCount);
        int outTotal = Math.multiplyExact(Math.multiplyExact(outSizeX, outSizeY), outSizeZ);
        if (outTotal > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("Trilinear volume exceeds critical downcall bound: " + outTotal);
        }
        if (cells.length < cellTotal || out.length < outTotal) {
            throw new IllegalArgumentException("Array length too small for trilinearInterp4x8x4");
        }
        if ((long) offX + (long) k1 * 4L > (long) outSizeX
                || (long) offY + (long) l1 * 8L > (long) outSizeY
                || (long) offZ + (long) i2 * 4L > (long) outSizeZ) {
            throw new IllegalArgumentException("Trilinear cell region out of output bounds");
        }
        try {
            MH_TRILINEAR_4X8X4.invokeExact(
                    MemorySegment.ofArray(cells),
                    MemorySegment.ofArray(out),
                    outSizeX, outSizeY, outSizeZ,
                    cellSizeXCount, cellSizeYCount, cellSizeZCount,
                    k1, l1, i2, offX, offY, offZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_trilinear_interp_4x8x4 failed", t);
        }
    }

    public static void trilinearInterp4x8x4ClippedY(
            float[] cells, float[] out,
            int outSizeX, int outSizeY, int outSizeZ,
            int cellSizeXCount, int cellSizeYCount, int cellSizeZCount,
            int k1, int l1, int i2,
            int offX, int offY, int offZ) {
        if (!AVAILABLE || MH_TRILINEAR_4X8X4_CLIPPED_Y == null) {
            throw new IllegalStateException("PillowNativeSimd trilinearInterp4x8x4ClippedY is not available");
        }
        Objects.requireNonNull(cells, "cells");
        Objects.requireNonNull(out, "out");
        if (cells == out) {
            throw new IllegalArgumentException("cells and out arrays must not alias");
        }
        if (outSizeX < 0 || outSizeY < 0 || outSizeZ < 0
                || cellSizeXCount < 0 || cellSizeYCount < 0 || cellSizeZCount < 0
                || k1 < 0 || l1 < 0 || i2 < 0
                || offX < 0 || offY < -7 || offY > outSizeY || offZ < 0) {
            throw new IllegalArgumentException("Invalid dimension or offset for trilinearInterp4x8x4ClippedY");
        }
        if (k1 == 0 || l1 == 0 || i2 == 0) {
            return;
        }
        if (k1 > cellSizeXCount || l1 > cellSizeYCount || i2 > cellSizeZCount) {
            throw new IllegalArgumentException("Cell counts exceed cell grid dimensions");
        }
        int cellTotal = Math.multiplyExact(Math.multiplyExact(cellSizeXCount, cellSizeYCount), cellSizeZCount);
        int outTotal = Math.multiplyExact(Math.multiplyExact(outSizeX, outSizeY), outSizeZ);
        if (outTotal > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("Trilinear clipped volume exceeds critical downcall bound: " + outTotal);
        }
        if (cells.length < cellTotal || out.length < outTotal) {
            throw new IllegalArgumentException("Array length too small for trilinearInterp4x8x4ClippedY");
        }
        if ((long) offX + (long) k1 * 4L > (long) outSizeX
                || (long) offY + (long) l1 * 8L > (long) outSizeY + 7L
                || (long) offZ + (long) i2 * 4L > (long) outSizeZ) {
            throw new IllegalArgumentException("Trilinear clipped cell region out of output bounds");
        }
        try {
            MH_TRILINEAR_4X8X4_CLIPPED_Y.invokeExact(
                    MemorySegment.ofArray(cells),
                    MemorySegment.ofArray(out),
                    outSizeX, outSizeY, outSizeZ,
                    cellSizeXCount, cellSizeYCount, cellSizeZCount,
                    k1, l1, i2, offX, offY, offZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_trilinear_interp_4x8x4_clipped_y failed", t);
        }
    }

    public static void bitStorageUnpack4(long[] raw, int[] out, int wordCount) {
        if (!AVAILABLE || MH_BITSTORAGE_UNPACK4 == null) {
            throw new IllegalStateException("PillowNativeSimd bitStorageUnpack4 is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(out, "out");
        if (wordCount < 0) {
            throw new IllegalArgumentException("Negative wordCount for bitStorageUnpack4: " + wordCount);
        }
        int outLen = Math.multiplyExact(wordCount, 16);
        if (outLen > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("bitStorageUnpack4 output exceeds critical downcall bound: " + outLen);
        }
        if (raw.length < wordCount || out.length < outLen) {
            throw new IllegalArgumentException("Array length too small for bitStorageUnpack4");
        }
        if (wordCount == 0) {
            return;
        }
        try {
            MH_BITSTORAGE_UNPACK4.invokeExact(
                    MemorySegment.ofArray(raw),
                    MemorySegment.ofArray(out),
                    wordCount);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_bitstorage_unpack_4 failed", t);
        }
    }

    public static void upscaleTrilinear4x8x4(
            float[] in, float[] out,
            int cxCount, int cyCount, int czCount,
            int inStrideX, int inStrideZ,
            int outStrideX, int outStrideZ) {
        if (!AVAILABLE || MH_UPSCALE_4X8X4 == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleTrilinear4x8x4 is not available");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        if (in == out) {
            throw new IllegalArgumentException("in and out arrays must not alias");
        }
        if (cxCount < 0 || cyCount < 0 || czCount < 0
                || inStrideX < 0 || inStrideZ < 0 || outStrideX < 0 || outStrideZ < 0) {
            throw new IllegalArgumentException("Negative dimensions or strides for upscaleTrilinear4x8x4");
        }
        if (cxCount == 0 || cyCount == 0 || czCount == 0) {
            return;
        }
        long outElems = (long) cxCount * 4L * (long) cyCount * 8L * (long) czCount * 4L;
        if (outElems > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("upscaleTrilinear4x8x4 exceeds critical downcall bound: " + outElems);
        }
        long maxInIdx = (long) cxCount * inStrideX + (long) czCount * inStrideZ + (long) cyCount;
        long maxOutIdx = ((long) cxCount * 4L - 1L) * outStrideX + ((long) czCount * 4L - 1L) * outStrideZ + ((long) cyCount * 8L - 1L);
        if (maxInIdx < 0 || maxInIdx >= in.length || maxOutIdx < 0 || maxOutIdx >= out.length) {
            throw new IllegalArgumentException("Array length too small for upscaleTrilinear4x8x4");
        }
        try {
            MH_UPSCALE_4X8X4.invokeExact(
                    MemorySegment.ofArray(in),
                    MemorySegment.ofArray(out),
                    cxCount, cyCount, czCount,
                    inStrideX, inStrideZ, outStrideX, outStrideZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_upscale_trilinear_4x8x4 failed", t);
        }
    }

    public static void upscaleTrilinear4x8x4Segments(
            float[] in, MemorySegment inSeg, float[] out, MemorySegment outSeg,
            int cxCount, int cyCount, int czCount,
            int inStrideX, int inStrideZ,
            int outStrideX, int outStrideZ) {
        if (!AVAILABLE || MH_UPSCALE_4X8X4 == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleTrilinear4x8x4 is not available");
        }
        if (in == out) {
            throw new IllegalArgumentException("in and out arrays must not alias");
        }
        if (cxCount < 0 || cyCount < 0 || czCount < 0
                || inStrideX < 0 || inStrideZ < 0 || outStrideX < 0 || outStrideZ < 0) {
            throw new IllegalArgumentException("Negative dimensions or strides for upscaleTrilinear4x8x4");
        }
        if (cxCount == 0 || cyCount == 0 || czCount == 0) {
            return;
        }
        long outElems = (long) cxCount * 4L * (long) cyCount * 8L * (long) czCount * 4L;
        if (outElems > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("upscaleTrilinear4x8x4 exceeds critical downcall bound: " + outElems);
        }
        long maxInIdx = (long) cxCount * inStrideX + (long) czCount * inStrideZ + (long) cyCount;
        long maxOutIdx = ((long) cxCount * 4L - 1L) * outStrideX + ((long) czCount * 4L - 1L) * outStrideZ + ((long) cyCount * 8L - 1L);
        if (maxInIdx < 0 || maxInIdx >= in.length || maxOutIdx < 0 || maxOutIdx >= out.length) {
            throw new IllegalArgumentException("Array length too small for upscaleTrilinear4x8x4");
        }
        try {
            MH_UPSCALE_4X8X4.invokeExact(
                    inSeg, outSeg,
                    cxCount, cyCount, czCount,
                    inStrideX, inStrideZ, outStrideX, outStrideZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_upscale_trilinear_4x8x4 failed", t);
        }
    }

    public static void upscaleTrilinear4x8x4UnalignedYSegments(
            float[] in, MemorySegment inSeg, float[] out, MemorySegment outSeg,
            int cxCount, int cyCount, int czCount,
            int minCellOutY, int outSizeY,
            int inStrideX, int inStrideZ,
            int outStrideX, int outStrideZ) {
        if (!AVAILABLE || MH_UPSCALE_4X8X4_UNALIGNED_Y == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleTrilinear4x8x4UnalignedY is not available");
        }
        if (in == out) {
            throw new IllegalArgumentException("in and out arrays must not alias");
        }
        if (cxCount < 0 || cyCount < 0 || czCount < 0 || outSizeY < 0
                || inStrideX < 0 || inStrideZ < 0 || outStrideX < 0 || outStrideZ < 0) {
            throw new IllegalArgumentException("Negative dimensions or strides for upscaleTrilinear4x8x4UnalignedY");
        }
        if (cxCount == 0 || cyCount == 0 || czCount == 0 || outSizeY == 0) {
            return;
        }
        long maxCellOutY = (long) minCellOutY + ((long) (cyCount - 1) << 3);
        if (maxCellOutY < (long) Integer.MIN_VALUE + 64L || maxCellOutY > (long) Integer.MAX_VALUE - 64L
                || minCellOutY < Integer.MIN_VALUE + 64 || minCellOutY > Integer.MAX_VALUE - 64) {
            throw new IllegalArgumentException("minCellOutY out of safe range for upscaleTrilinear4x8x4UnalignedY: " + minCellOutY);
        }
        long outElems = (long) cxCount * 4L * (long) outSizeY * (long) czCount * 4L;
        if (outElems > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("upscaleTrilinear4x8x4UnalignedY exceeds critical downcall bound: " + outElems);
        }
        long maxInIdx = (long) cxCount * inStrideX + (long) czCount * inStrideZ + (long) cyCount;
        long maxOutIdx = ((long) cxCount * 4L - 1L) * outStrideX + ((long) czCount * 4L - 1L) * outStrideZ + ((long) outSizeY - 1L);
        if (maxInIdx < 0 || maxInIdx >= in.length || maxOutIdx < 0 || maxOutIdx >= out.length) {
            throw new IllegalArgumentException("Array length too small for upscaleTrilinear4x8x4UnalignedY");
        }
        try {
            MH_UPSCALE_4X8X4_UNALIGNED_Y.invokeExact(
                    inSeg, outSeg,
                    cxCount, cyCount, czCount,
                    minCellOutY, outSizeY,
                    inStrideX, inStrideZ, outStrideX, outStrideZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_upscale_trilinear_4x8x4_unaligned_y failed", t);
        }
    }

    public static void upscaleTrilinear4x8x4UnalignedY(
            float[] in, float[] out,
            int cxCount, int cyCount, int czCount,
            int minCellOutY, int outSizeY,
            int inStrideX, int inStrideZ,
            int outStrideX, int outStrideZ) {
        if (!AVAILABLE || MH_UPSCALE_4X8X4_UNALIGNED_Y == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleTrilinear4x8x4UnalignedY is not available");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        if (in == out) {
            throw new IllegalArgumentException("in and out arrays must not alias");
        }
        if (cxCount < 0 || cyCount < 0 || czCount < 0 || outSizeY < 0
                || inStrideX < 0 || inStrideZ < 0 || outStrideX < 0 || outStrideZ < 0) {
            throw new IllegalArgumentException("Negative dimensions or strides for upscaleTrilinear4x8x4UnalignedY");
        }
        if (cxCount == 0 || cyCount == 0 || czCount == 0 || outSizeY == 0) {
            return;
        }
        long maxCellOutY = (long) minCellOutY + ((long) (cyCount - 1) << 3);
        if (maxCellOutY < (long) Integer.MIN_VALUE + 64L || maxCellOutY > (long) Integer.MAX_VALUE - 64L
                || minCellOutY < Integer.MIN_VALUE + 64 || minCellOutY > Integer.MAX_VALUE - 64) {
            throw new IllegalArgumentException("minCellOutY out of safe range for upscaleTrilinear4x8x4UnalignedY: " + minCellOutY);
        }
        long outElems = (long) cxCount * 4L * (long) outSizeY * (long) czCount * 4L;
        if (outElems > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("upscaleTrilinear4x8x4UnalignedY exceeds critical downcall bound: " + outElems);
        }
        long maxInIdx = (long) cxCount * inStrideX + (long) czCount * inStrideZ + (long) cyCount;
        long maxOutIdx = ((long) cxCount * 4L - 1L) * outStrideX + ((long) czCount * 4L - 1L) * outStrideZ + ((long) outSizeY - 1L);
        if (maxInIdx < 0 || maxInIdx >= in.length || maxOutIdx < 0 || maxOutIdx >= out.length) {
            throw new IllegalArgumentException("Array length too small for upscaleTrilinear4x8x4UnalignedY");
        }
        try {
            MH_UPSCALE_4X8X4_UNALIGNED_Y.invokeExact(
                    MemorySegment.ofArray(in),
                    MemorySegment.ofArray(out),
                    cxCount, cyCount, czCount,
                    minCellOutY, outSizeY,
                    inStrideX, inStrideZ, outStrideX, outStrideZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_upscale_trilinear_4x8x4_unaligned_y failed", t);
        }
    }

    public static void upscaleBilinear2d4x4(
            float[] in, float[] out,
            int cxCount, int czCount,
            int inStrideX, int inStrideZ,
            int outStrideX, int outStrideZ) {
        if (!AVAILABLE || MH_UPSCALE_2D_4X4 == null) {
            throw new IllegalStateException("PillowNativeSimd upscaleBilinear2d4x4 is not available");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        if (in == out) {
            throw new IllegalArgumentException("in and out arrays must not alias");
        }
        if (cxCount < 0 || czCount < 0 || inStrideX < 0 || inStrideZ < 0 || outStrideX < 0 || outStrideZ < 0) {
            throw new IllegalArgumentException("Negative dimensions or strides for upscaleBilinear2d4x4");
        }
        if (cxCount == 0 || czCount == 0) {
            return;
        }
        long outElems = (long) cxCount * 4L * (long) czCount * 4L;
        if (outElems > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("upscaleBilinear2d4x4 exceeds critical downcall bound: " + outElems);
        }
        long maxInIdx = (long) cxCount * inStrideX + (long) czCount * inStrideZ;
        long maxOutIdx = ((long) cxCount * 4L - 1L) * outStrideX + ((long) czCount * 4L - 1L) * outStrideZ;
        if (maxInIdx < 0 || maxInIdx >= in.length || maxOutIdx < 0 || maxOutIdx >= out.length) {
            throw new IllegalArgumentException("Array length too small for upscaleBilinear2d4x4");
        }
        try {
            MH_UPSCALE_2D_4X4.invokeExact(
                    MemorySegment.ofArray(in),
                    MemorySegment.ofArray(out),
                    cxCount, czCount,
                    inStrideX, inStrideZ, outStrideX, outStrideZ);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_upscale_bilinear_2d_4x4 failed", t);
        }
    }

    public static void unarySqueeze(float[] buf, int count, boolean hasMul, float mul) {
        if (!AVAILABLE || MH_UNARY_SQUEEZE == null) {
            throw new IllegalStateException("PillowNativeSimd unarySqueeze is not available");
        }
        Objects.requireNonNull(buf, "buf");
        if (count < 0) {
            throw new IllegalArgumentException("Negative count for unarySqueeze: " + count);
        }
        if (count > MAX_CRITICAL_VOLUME) {
            throw new IllegalArgumentException("unarySqueeze count exceeds critical downcall bound: " + count);
        }
        if (buf.length < count) {
            throw new IllegalArgumentException("Array length too small for unarySqueeze");
        }
        if (count == 0) {
            return;
        }
        try {
            MH_UNARY_SQUEEZE.invokeExact(
                    MemorySegment.ofArray(buf),
                    count, hasMul ? 1 : 0, mul);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_unary_squeeze failed", t);
        }
    }

    public static void beardifierVolume(
            float[] raw,
            int volMinX, int volMinY, int volMinZ,
            int stepX, int stepY, int stepZ,
            int sizeX, int sizeY, int sizeZ,
            boolean xOuter,
            int[] pieces, int pieceCount,
            int[] juncs, int juncCount,
            float[] beardKernel, float[] beardThin08, float[] beardJunc04) {
        if (!AVAILABLE || MH_BEARDIFIER_VOL == null) {
            throw new IllegalStateException("PillowNativeSimd beardifierVolume is not available");
        }
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(pieces, "pieces");
        Objects.requireNonNull(juncs, "juncs");
        Objects.requireNonNull(beardKernel, "beardKernel");
        Objects.requireNonNull(beardThin08, "beardThin08");
        Objects.requireNonNull(beardJunc04, "beardJunc04");
        if (stepX <= 0 || stepY <= 0 || stepZ <= 0
                || sizeX < 0 || sizeY < 0 || sizeZ < 0
                || pieceCount < 0 || juncCount < 0) {
            throw new IllegalArgumentException("Invalid dimensions for beardifierVolume");
        }
        int total = Math.multiplyExact(Math.multiplyExact(sizeX, sizeZ), sizeY);
        if (total == 0 || (pieceCount == 0 && juncCount == 0)) {
            return;
        }
        long aggregateWork = (long) total * ((long) pieceCount + (long) juncCount);
        if (total > MAX_CRITICAL_VOLUME || pieceCount > 4096 || juncCount > 4096
                || aggregateWork > MAX_CRITICAL_BEARDIFIER_WORK) {
            throw new IllegalArgumentException("beardifierVolume exceeds critical downcall bound");
        }
        if (raw.length < total
                || pieces.length < Math.multiplyExact(pieceCount, 8)
                || juncs.length < Math.multiplyExact(juncCount, 3)
                || beardKernel.length < 13824 || beardThin08.length < 13824 || beardJunc04.length < 13824) {
            throw new IllegalArgumentException("Array length too small for beardifierVolume");
        }
        try {
            MH_BEARDIFIER_VOL.invokeExact(
                    MemorySegment.ofArray(raw),
                    volMinX, volMinY, volMinZ,
                    stepX, stepY, stepZ,
                    sizeX, sizeY, sizeZ,
                    xOuter ? 1 : 0,
                    MemorySegment.ofArray(pieces), pieceCount,
                    MemorySegment.ofArray(juncs), juncCount,
                    MemorySegment.ofArray(beardKernel),
                    MemorySegment.ofArray(beardThin08),
                    MemorySegment.ofArray(beardJunc04));
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_beardifier_volume failed", t);
        }
    }

    public static int packFlatCellsSegments(
            short[] flatIds, MemorySegment flatIdsSeg,
            byte[] index, MemorySegment indexSeg,
            long[] rawLongs, MemorySegment rawLongsSeg,
            int memBits) {
        if (!AVAILABLE || MH_PACK_FLAT_CELLS == null) {
            throw new IllegalStateException("PillowNativeSimd packFlatCells is not available");
        }
        int needWords = switch (memBits) {
            case 1 -> 64;
            case 2 -> 128;
            case 3 -> 196;
            case 4 -> 256;
            case 5 -> 342;
            case 6 -> 410;
            case 8 -> 512;
            default -> throw new IllegalArgumentException("Unsupported memBits for packFlatCellsSegments: " + memBits);
        };
        if (flatIds.length < 4096 || index.length == 0 || rawLongs.length < needWords) {
            throw new IllegalArgumentException("Array length too small for packFlatCellsSegments");
        }
        try {
            return (int) MH_PACK_FLAT_CELLS.invokeExact(
                    flatIdsSeg, indexSeg, index.length, rawLongsSeg, memBits);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_pack_flat_cells failed", t);
        }
    }

    public static int packFlatCells(short[] flatIds, byte[] index, long[] rawLongs, int memBits) {
        if (!AVAILABLE || MH_PACK_FLAT_CELLS == null) {
            throw new IllegalStateException("PillowNativeSimd packFlatCells is not available");
        }
        Objects.requireNonNull(flatIds, "flatIds");
        Objects.requireNonNull(index, "index");
        Objects.requireNonNull(rawLongs, "rawLongs");
        int needWords = switch (memBits) {
            case 1 -> 64;
            case 2 -> 128;
            case 3 -> 196;
            case 4 -> 256;
            case 5 -> 342;
            case 6 -> 410;
            case 8 -> 512;
            default -> throw new IllegalArgumentException("Unsupported memBits for packFlatCells: " + memBits);
        };
        if (flatIds.length < 4096 || index.length == 0 || rawLongs.length < needWords) {
            throw new IllegalArgumentException("Array length too small for packFlatCells");
        }
        try {
            return (int) MH_PACK_FLAT_CELLS.invokeExact(
                    MemorySegment.ofArray(flatIds),
                    MemorySegment.ofArray(index),
                    index.length,
                    MemorySegment.ofArray(rawLongs),
                    memBits);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_pack_flat_cells failed", t);
        }
    }

    public static boolean climatePrepareCols5d(
            int[] bounds, long[] offSq, int[] childStart, int[] childEnd, int nodeCount,
            int targetDepth0, int targetDepth1, int depthHiDelta, int[] exceptions, int excLen,
            long[] t0Arr, long[] t1Arr, long[] t2Arr, long[] t3Arr, long[] t5Arr, int colCount,
            int[] g0Node, long[] g0D5, byte[] g0Tied,
            int[] g1Node, long[] g1D5, byte[] g1Tied,
            long[] excD5, int[] prevGroupHints) {
        if (!AVAILABLE || MH_CLIMATE_COLS_5D == null) {
            throw new IllegalStateException("PillowNativeSimd climatePrepareCols5d is not available");
        }
        Objects.requireNonNull(bounds, "bounds");
        Objects.requireNonNull(offSq, "offSq");
        Objects.requireNonNull(childStart, "childStart");
        Objects.requireNonNull(childEnd, "childEnd");
        Objects.requireNonNull(exceptions, "exceptions");
        Objects.requireNonNull(t0Arr, "t0Arr");
        Objects.requireNonNull(t1Arr, "t1Arr");
        Objects.requireNonNull(t2Arr, "t2Arr");
        Objects.requireNonNull(t3Arr, "t3Arr");
        Objects.requireNonNull(t5Arr, "t5Arr");
        Objects.requireNonNull(g0Node, "g0Node");
        Objects.requireNonNull(g0D5, "g0D5");
        Objects.requireNonNull(g0Tied, "g0Tied");
        Objects.requireNonNull(g1Node, "g1Node");
        Objects.requireNonNull(g1D5, "g1D5");
        Objects.requireNonNull(g1Tied, "g1Tied");
        Objects.requireNonNull(excD5, "excD5");
        Objects.requireNonNull(prevGroupHints, "prevGroupHints");
        if (nodeCount <= 0 || colCount <= 0 || excLen < 0 || colCount > 1024 || nodeCount > 262_144) {
            throw new IllegalArgumentException("Invalid sizes for climatePrepareCols5d");
        }
        long aggregateWork = (long) colCount * ((long) nodeCount + (long) excLen);
        if (aggregateWork > MAX_CRITICAL_CLIMATE_WORK) {
            throw new IllegalArgumentException("climatePrepareCols5d exceeds critical downcall bound: " + aggregateWork);
        }
        int boundsLen = Math.multiplyExact(nodeCount, 12);
        int excTotal = Math.multiplyExact(colCount, excLen);
        if (bounds.length < boundsLen || offSq.length < nodeCount
                || childStart.length < nodeCount || childEnd.length < nodeCount
                || exceptions.length < excLen
                || t0Arr.length < colCount || t1Arr.length < colCount || t2Arr.length < colCount
                || t3Arr.length < colCount || t5Arr.length < colCount
                || g0Node.length < colCount || g0D5.length < colCount || g0Tied.length < colCount
                || g1Node.length < colCount || g1D5.length < colCount || g1Tied.length < colCount
                || excD5.length < excTotal || prevGroupHints.length < 2) {
            throw new IllegalArgumentException("Array length too small for climatePrepareCols5d");
        }
        try {
            int ok = (int) MH_CLIMATE_COLS_5D.invokeExact(
                    MemorySegment.ofArray(bounds),
                    MemorySegment.ofArray(offSq),
                    MemorySegment.ofArray(childStart),
                    MemorySegment.ofArray(childEnd),
                    nodeCount,
                    targetDepth0, targetDepth1, depthHiDelta,
                    MemorySegment.ofArray(exceptions), excLen,
                    MemorySegment.ofArray(t0Arr),
                    MemorySegment.ofArray(t1Arr),
                    MemorySegment.ofArray(t2Arr),
                    MemorySegment.ofArray(t3Arr),
                    MemorySegment.ofArray(t5Arr),
                    colCount,
                    MemorySegment.ofArray(g0Node),
                    MemorySegment.ofArray(g0D5),
                    MemorySegment.ofArray(g0Tied),
                    MemorySegment.ofArray(g1Node),
                    MemorySegment.ofArray(g1D5),
                    MemorySegment.ofArray(g1Tied),
                    MemorySegment.ofArray(excD5),
                    MemorySegment.ofArray(prevGroupHints));
            return ok != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_climate_prepare_cols_5d failed", t);
        }
    }

    public static int climateResolveGrid264Segments(
            int[] bounds, MemorySegment boundsSeg,
            long[] offSq, MemorySegment offSqSeg,
            int[] childStart, MemorySegment childStartSeg,
            int[] childEnd, MemorySegment childEndSeg,
            int nodeCount,
            int targetDepth0, int targetDepth1, int depthHiDelta,
            int[] exceptions, MemorySegment excSeg,
            int[] excLo, MemorySegment excLoSeg,
            int[] excHi, MemorySegment excHiSeg,
            int excLen,
            float[] b0, MemorySegment b0Seg,
            float[] b1, MemorySegment b1Seg,
            float[] b2, MemorySegment b2Seg,
            float[] b3, MemorySegment b3Seg,
            float[] b4, MemorySegment b4Seg,
            float[] b5, MemorySegment b5Seg,
            int colCount, int sizeY, boolean depth2D,
            long[] t0Arr, MemorySegment t0Seg,
            long[] t1Arr, MemorySegment t1Seg,
            long[] t2Arr, MemorySegment t2Seg,
            long[] t3Arr, MemorySegment t3Seg,
            long[] t5Arr, MemorySegment t5Seg,
            int[] outNodeIdx, MemorySegment outNodeIdxSeg,
            int[] prevGroupHints, MemorySegment prevGroupHintsSeg) {
        if (!AVAILABLE || MH_CLIMATE_RESOLVE_GRID_264 == null) {
            throw new IllegalStateException("PillowNativeSimd climateResolveGrid264 is not available");
        }
        if (nodeCount <= 0 || colCount <= 0 || sizeY <= 0 || excLen < 0 || excLen > 8
                || colCount > 1024 || nodeCount > 262_144) {
            throw new IllegalArgumentException("Invalid sizes for climateResolveGrid264Segments");
        }
        int gridCells = depth2D ? colCount : Math.multiplyExact(colCount, sizeY);
        long aggregateWork = (long) colCount * ((long) nodeCount + (long) excLen) + (long) gridCells;
        if (aggregateWork > MAX_CRITICAL_CLIMATE_WORK) {
            throw new IllegalArgumentException("climateResolveGrid264Segments exceeds critical downcall bound: " + aggregateWork);
        }
        int boundsLen = Math.multiplyExact(nodeCount, 12);
        if (bounds.length < boundsLen || offSq.length < nodeCount
                || childStart.length < nodeCount || childEnd.length < nodeCount
                || exceptions.length < excLen || excLo.length < excLen || excHi.length < excLen
                || b0.length < colCount || b1.length < colCount || b2.length < colCount
                || b3.length < colCount || b4.length < gridCells || b5.length < colCount
                || t0Arr.length < colCount || t1Arr.length < colCount || t2Arr.length < colCount
                || t3Arr.length < colCount || t5Arr.length < colCount
                || outNodeIdx.length < gridCells || prevGroupHints.length < 2) {
            throw new IllegalArgumentException("Array length too small for climateResolveGrid264Segments");
        }
        try {
            return (int) MH_CLIMATE_RESOLVE_GRID_264.invokeExact(
                    boundsSeg, offSqSeg, childStartSeg, childEndSeg,
                    nodeCount, targetDepth0, targetDepth1, depthHiDelta,
                    excSeg, excLoSeg, excHiSeg, excLen,
                    b0Seg, b1Seg, b2Seg, b3Seg, b4Seg, b5Seg,
                    colCount, sizeY, depth2D ? 1 : 0,
                    t0Seg, t1Seg, t2Seg, t3Seg, t5Seg,
                    outNodeIdxSeg, prevGroupHintsSeg);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_climate_resolve_grid_264 failed", t);
        }
    }

    /**
     * Bit-parallel light spreading with the same inputs and results as {@link #lightBfsDrainSegments}.
     * Clear {@code work[0]} before a new job and keep its contents while the call asks to be repeated.
     *
     * @return 0 when settled, 1 to supply block section {@code state[3]}, 3 to grow the light slab, 4 when nothing
     *     was written and the queue version must be used, 6 to grow {@code work} to {@code state[3]} longs
     */
    public static int lightSpreadBitsSegments(
            int[] queue, MemorySegment queueSeg,
            int[] state, MemorySegment stateSeg,
            byte[] lightSlab, MemorySegment lightSlabSeg, int lightSlabCap,
            int[] slotToSlab, MemorySegment slotToSlabSeg,
            byte[] secFill, MemorySegment secFillSeg,
            int[] dirtySlots, MemorySegment dirtySlotsSeg,
            int[] colTopSec, MemorySegment colTopSecSeg,
            byte[] secKind, MemorySegment secKindSeg,
            int[] wIdxToFlatSlab, MemorySegment wIdxToFlatSlabSeg,
            short[] flatSlab, MemorySegment flatSlabSeg, int flatSlabCap,
            byte[] dampTable, MemorySegment dampSeg,
            byte[] classTable, MemorySegment classSeg,
            short[] faceMaskTable, MemorySegment faceMaskSeg,
            int worldSecCount, int lightSecCount, int maxLightHeight,
            int @org.jspecify.annotations.Nullable [] neighborSkyMinY, MemorySegment neighborSkyMinYSeg,
            long[] work, MemorySegment workSeg) {
        if (!AVAILABLE || MH_LIGHT_SPREAD_BITS == null) {
            throw new IllegalStateException("PillowNativeSimd lightSpreadBits is not available");
        }
        int wTotal = 9 * worldSecCount;
        int lTotal = 9 * lightSecCount;
        // The tables are indexed by any 16-bit state ID, and rows are read four bytes at a time.
        if (worldSecCount <= 0 || lightSecCount <= 0 || lightSecCount > 32
                || maxLightHeight != (lightSecCount << 4)
                || lightSlabCap < 0 || flatSlabCap < 0
                || dampTable.length < 65_536 || classTable.length < 65_536 + 3 || faceMaskTable.length < 65_536
                || work.length < 8192 || state.length < 4
                || state[0] < 0 || state[1] < state[0] || state[1] > queue.length
                || state[2] < 0 || state[2] > lightSlabCap
                || lightSlab.length < Math.multiplyExact(lightSlabCap, 4096)
                || flatSlab.length < Math.multiplyExact(flatSlabCap, 4096)
                || dirtySlots.length < lightSlabCap
                || slotToSlab.length < lTotal || secFill.length < lTotal
                || colTopSec.length < 9 || secKind.length < wTotal || wIdxToFlatSlab.length < wTotal
                || (neighborSkyMinY != null && neighborSkyMinY.length < 9 * 256)) {
            throw new IllegalArgumentException("Invalid bounds for lightSpreadBitsSegments");
        }
        try {
            return (int) MH_LIGHT_SPREAD_BITS.invokeExact(
                    queueSeg, stateSeg,
                    lightSlabSeg, lightSlabCap,
                    slotToSlabSeg, secFillSeg, dirtySlotsSeg,
                    colTopSecSeg, secKindSeg,
                    wIdxToFlatSlabSeg, flatSlabSeg, flatSlabCap,
                    dampSeg, classSeg, faceMaskSeg,
                    worldSecCount, lightSecCount, maxLightHeight,
                    neighborSkyMinYSeg,
                    workSeg, (long) work.length);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_light_spread_bits failed", t);
        }
    }

    public static int lightBfsDrainSegments(
            int[] queue, MemorySegment queueSeg,
            int[] state, MemorySegment stateSeg,
            byte[] lightSlab, MemorySegment lightSlabSeg, int lightSlabCap,
            int[] slotToSlab, MemorySegment slotToSlabSeg,
            byte[] secFill, MemorySegment secFillSeg,
            int[] dirtySlots, MemorySegment dirtySlotsSeg,
            int[] colTopSec, MemorySegment colTopSecSeg,
            byte[] secKind, MemorySegment secKindSeg,
            int[] wIdxToFlatSlab, MemorySegment wIdxToFlatSlabSeg,
            short[] flatSlab, MemorySegment flatSlabSeg, int flatSlabCap,
            byte[] dampTable, MemorySegment dampSeg,
            byte[] emptyShapeTable, MemorySegment emptyShapeSeg,
            short[] faceMaskTable, MemorySegment faceMaskSeg,
            int worldSecCount, int lightSecCount, int maxLightHeight, int maxSteps,
            int @org.jspecify.annotations.Nullable [] neighborSkyMinY, MemorySegment neighborSkyMinYSeg) {
        if (!AVAILABLE || (MH_LIGHT_BFS_DRAIN == null && MH_LIGHT_BFS_DRAIN_V2 == null)) {
            throw new IllegalStateException("PillowNativeSimd lightBfsDrain is not available");
        }
        if (worldSecCount <= 0 || lightSecCount <= 0 || lightSecCount > 32
                || maxLightHeight != (lightSecCount << 4)
                || lightSlabCap < 0 || flatSlabCap < 0
                || maxSteps <= 0 || maxSteps > 65_536) {
            throw new IllegalArgumentException("Invalid bounds for lightBfsDrainSegments");
        }
        int wTotal = 9 * worldSecCount;
        int lTotal = 9 * lightSecCount;
        int tableLen = Math.min(dampTable.length, Math.min(emptyShapeTable.length, faceMaskTable.length));
        if (state.length < 4
                || state[0] < 0 || state[1] < state[0] || state[1] > queue.length
                || state[2] < 0 || state[2] > lightSlabCap
                || lightSlab.length < Math.multiplyExact(lightSlabCap, 4096)
                || flatSlab.length < Math.multiplyExact(flatSlabCap, 4096)
                || dirtySlots.length < lightSlabCap
                || slotToSlab.length < lTotal || secFill.length < lTotal
                || colTopSec.length < 9 || secKind.length < wTotal || wIdxToFlatSlab.length < wTotal
                || (neighborSkyMinY != null && neighborSkyMinY.length < 9 * 256)) {
            throw new IllegalArgumentException("Array length too small for lightBfsDrainSegments");
        }
        try {
            if (neighborSkyMinY != null && MH_LIGHT_BFS_DRAIN_V2 != null) {
                return (int) MH_LIGHT_BFS_DRAIN_V2.invokeExact(
                        queueSeg, queue.length,
                        stateSeg,
                        lightSlabSeg, lightSlabCap,
                        slotToSlabSeg,
                        secFillSeg,
                        dirtySlotsSeg,
                        colTopSecSeg,
                        secKindSeg,
                        wIdxToFlatSlabSeg,
                        flatSlabSeg, flatSlabCap,
                        dampSeg,
                        emptyShapeSeg,
                        faceMaskSeg,
                        tableLen,
                        worldSecCount, lightSecCount, maxLightHeight, maxSteps,
                        neighborSkyMinYSeg);
            }
            if (MH_LIGHT_BFS_DRAIN != null) {
                return (int) MH_LIGHT_BFS_DRAIN.invokeExact(
                        queueSeg, queue.length,
                        stateSeg,
                        lightSlabSeg, lightSlabCap,
                        slotToSlabSeg,
                        secFillSeg,
                        dirtySlotsSeg,
                        colTopSecSeg,
                        secKindSeg,
                        wIdxToFlatSlabSeg,
                        flatSlabSeg, flatSlabCap,
                        dampSeg,
                        emptyShapeSeg,
                        faceMaskSeg,
                        tableLen,
                        worldSecCount, lightSecCount, maxLightHeight, maxSteps);
            }
            return (int) MH_LIGHT_BFS_DRAIN_V2.invokeExact(
                    queueSeg, queue.length,
                    stateSeg,
                    lightSlabSeg, lightSlabCap,
                    slotToSlabSeg,
                    secFillSeg,
                    dirtySlotsSeg,
                    colTopSecSeg,
                    secKindSeg,
                    wIdxToFlatSlabSeg,
                    flatSlabSeg, flatSlabCap,
                    dampSeg,
                    emptyShapeSeg,
                    faceMaskSeg,
                    tableLen,
                    worldSecCount, lightSecCount, maxLightHeight, maxSteps,
                    MemorySegment.NULL);
        } catch (Throwable t) {
            throw new RuntimeException("Native pillow_light_bfs_drain failed", t);
        }
    }

    public static int lightBfsDrain(
            int[] queue, int[] state,
            byte[] lightSlab, int lightSlabCap,
            int[] slotToSlab, byte[] secFill, int[] dirtySlots,
            int[] colTopSec, byte[] secKind,
            int[] wIdxToFlatSlab, short[] flatSlab, int flatSlabCap,
            byte[] dampTable, byte[] emptyShapeTable, short[] faceMaskTable,
            int worldSecCount, int lightSecCount, int maxLightHeight, int maxSteps) {
        return lightBfsDrain(queue, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots,
                colTopSec, secKind, wIdxToFlatSlab, flatSlab, flatSlabCap,
                dampTable, emptyShapeTable, faceMaskTable,
                worldSecCount, lightSecCount, maxLightHeight, maxSteps, null);
    }

    public static int lightBfsDrain(
            int[] queue, int[] state,
            byte[] lightSlab, int lightSlabCap,
            int[] slotToSlab, byte[] secFill, int[] dirtySlots,
            int[] colTopSec, byte[] secKind,
            int[] wIdxToFlatSlab, short[] flatSlab, int flatSlabCap,
            byte[] dampTable, byte[] emptyShapeTable, short[] faceMaskTable,
            int worldSecCount, int lightSecCount, int maxLightHeight, int maxSteps,
            int @org.jspecify.annotations.Nullable [] neighborSkyMinY) {
        if (!AVAILABLE || (MH_LIGHT_BFS_DRAIN == null && MH_LIGHT_BFS_DRAIN_V2 == null)) {
            throw new IllegalStateException("PillowNativeSimd lightBfsDrain is not available");
        }
        Objects.requireNonNull(queue, "queue");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(lightSlab, "lightSlab");
        Objects.requireNonNull(slotToSlab, "slotToSlab");
        Objects.requireNonNull(secFill, "secFill");
        Objects.requireNonNull(dirtySlots, "dirtySlots");
        Objects.requireNonNull(colTopSec, "colTopSec");
        Objects.requireNonNull(secKind, "secKind");
        Objects.requireNonNull(wIdxToFlatSlab, "wIdxToFlatSlab");
        Objects.requireNonNull(flatSlab, "flatSlab");
        Objects.requireNonNull(dampTable, "dampTable");
        Objects.requireNonNull(emptyShapeTable, "emptyShapeTable");
        Objects.requireNonNull(faceMaskTable, "faceMaskTable");
        if (worldSecCount <= 0 || lightSecCount <= 0 || lightSecCount > 32
                || maxLightHeight != (lightSecCount << 4)
                || lightSlabCap < 0 || flatSlabCap < 0
                || maxSteps <= 0 || maxSteps > 65_536) {
            throw new IllegalArgumentException("Invalid bounds for lightBfsDrain");
        }
        int wTotal = 9 * worldSecCount;
        int lTotal = 9 * lightSecCount;
        int tableLen = Math.min(dampTable.length, Math.min(emptyShapeTable.length, faceMaskTable.length));
        if (state.length < 4
                || state[0] < 0 || state[1] < state[0] || state[1] > queue.length
                || state[2] < 0 || state[2] > lightSlabCap
                || lightSlab.length < Math.multiplyExact(lightSlabCap, 4096)
                || flatSlab.length < Math.multiplyExact(flatSlabCap, 4096)
                || dirtySlots.length < lightSlabCap
                || slotToSlab.length < lTotal || secFill.length < lTotal
                || colTopSec.length < 9 || secKind.length < wTotal || wIdxToFlatSlab.length < wTotal
                || (neighborSkyMinY != null && neighborSkyMinY.length < 9 * 256)) {
            throw new IllegalArgumentException("Array length too small for lightBfsDrain");
        }
        try {
            if (neighborSkyMinY != null && MH_LIGHT_BFS_DRAIN_V2 != null) {
                return (int) MH_LIGHT_BFS_DRAIN_V2.invokeExact(
                        MemorySegment.ofArray(queue), queue.length,
                        MemorySegment.ofArray(state),
                        MemorySegment.ofArray(lightSlab), lightSlabCap,
                        MemorySegment.ofArray(slotToSlab),
                        MemorySegment.ofArray(secFill),
                        MemorySegment.ofArray(dirtySlots),
                        MemorySegment.ofArray(colTopSec),
                        MemorySegment.ofArray(secKind),
                        MemorySegment.ofArray(wIdxToFlatSlab),
                        MemorySegment.ofArray(flatSlab), flatSlabCap,
                        MemorySegment.ofArray(dampTable),
                        MemorySegment.ofArray(emptyShapeTable),
                        MemorySegment.ofArray(faceMaskTable),
                        tableLen,
                        worldSecCount, lightSecCount, maxLightHeight, maxSteps,
                        MemorySegment.ofArray(neighborSkyMinY));
            }
            if (MH_LIGHT_BFS_DRAIN != null) {
                return (int) MH_LIGHT_BFS_DRAIN.invokeExact(
                        MemorySegment.ofArray(queue), queue.length,
                        MemorySegment.ofArray(state),
                        MemorySegment.ofArray(lightSlab), lightSlabCap,
                        MemorySegment.ofArray(slotToSlab),
                        MemorySegment.ofArray(secFill),
                        MemorySegment.ofArray(dirtySlots),
                        MemorySegment.ofArray(colTopSec),
                        MemorySegment.ofArray(secKind),
                        MemorySegment.ofArray(wIdxToFlatSlab),
                        MemorySegment.ofArray(flatSlab), flatSlabCap,
                        MemorySegment.ofArray(dampTable),
                        MemorySegment.ofArray(emptyShapeTable),
                        MemorySegment.ofArray(faceMaskTable),
                        tableLen,
                        worldSecCount, lightSecCount, maxLightHeight, maxSteps);
            }
            return (int) MH_LIGHT_BFS_DRAIN_V2.invokeExact(
                    MemorySegment.ofArray(queue), queue.length,
                    MemorySegment.ofArray(state),
                    MemorySegment.ofArray(lightSlab), lightSlabCap,
                    MemorySegment.ofArray(slotToSlab),
                    MemorySegment.ofArray(secFill),
                    MemorySegment.ofArray(dirtySlots),
                    MemorySegment.ofArray(colTopSec),
                    MemorySegment.ofArray(secKind),
                    MemorySegment.ofArray(wIdxToFlatSlab),
                    MemorySegment.ofArray(flatSlab), flatSlabCap,
                    MemorySegment.ofArray(dampTable),
                    MemorySegment.ofArray(emptyShapeTable),
                    MemorySegment.ofArray(faceMaskTable),
                    tableLen,
                    worldSecCount, lightSecCount, maxLightHeight, maxSteps,
                    MemorySegment.NULL);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_light_bfs_drain failed", t);
        }
    }

    public static int packLightNibbles(byte[] src, byte[] dst) {
        return packLightNibbles(src, 0, dst);
    }

    public static int packLightNibblesSegments(byte[] src, MemorySegment srcSeg, int srcOff, byte[] dst, MemorySegment dstSeg) {
        if (!AVAILABLE || MH_PACK_LIGHT_NIBBLES == null) {
            throw new IllegalStateException("PillowNativeSimd packLightNibbles is not available");
        }
        if (src == dst) {
            throw new IllegalArgumentException("src and dst arrays must not alias");
        }
        if (srcOff < 0 || src.length - srcOff < 4096 || dst.length < 2048) {
            throw new IllegalArgumentException("Array length or offset invalid for packLightNibbles");
        }
        try {
            return (int) MH_PACK_LIGHT_NIBBLES.invokeExact(srcSeg, srcOff, dstSeg);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_pack_light_nibbles failed", t);
        }
    }

    public static int packLightNibbles(byte[] src, int srcOff, byte[] dst) {
        if (!AVAILABLE || MH_PACK_LIGHT_NIBBLES == null) {
            throw new IllegalStateException("PillowNativeSimd packLightNibbles is not available");
        }
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(dst, "dst");
        if (src == dst) {
            throw new IllegalArgumentException("src and dst arrays must not alias");
        }
        if (srcOff < 0 || src.length - srcOff < 4096 || dst.length < 2048) {
            throw new IllegalArgumentException("Array length or offset invalid for packLightNibbles");
        }
        try {
            return (int) MH_PACK_LIGHT_NIBBLES.invokeExact(
                    MemorySegment.ofArray(src),
                    srcOff,
                    MemorySegment.ofArray(dst));
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_pack_light_nibbles failed", t);
        }
    }

    public static final int LEGACY_MAX_Y_COUNT = 512;
    public static final int LEGACY_MAX_OCTAVES = 32;

    public static boolean hasLegacyNormalYSliceD() {
        return AVAILABLE && MH_LEGACY_NORMAL_Y_SLICE_D != null;
    }

    public static boolean hasLegacyBlendedYSliceD() {
        return AVAILABLE && MH_LEGACY_BLENDED_Y_SLICE_D != null;
    }

    public static final class LegacyNormalDesc {
        final MemorySegment segment;
        final int totalOctaves;

        private LegacyNormalDesc(MemorySegment segment, int totalOctaves) {
            this.segment = segment;
            this.totalOctaves = totalOctaves;
        }
    }

    public static final class LegacyBlendedDesc {
        final MemorySegment segment;

        private LegacyBlendedDesc(MemorySegment segment) {
            this.segment = segment;
        }
    }

    public static @org.jspecify.annotations.Nullable LegacyNormalDesc createLegacyNormalDesc(
            int firstCount,
            int secondCount,
            double valueFactor,
            double secondInputScale,
            double[] xo,
            double[] yo,
            double[] zo,
            double[] inputFactors,
            double[] amplitudes,
            double[] valueFactors,
            int[][] perms512) {
        if (!hasLegacyNormalYSliceD()) {
            return null;
        }
        int total = firstCount + secondCount;
        if (firstCount < 0 || firstCount > LEGACY_MAX_OCTAVES
                || secondCount < 0 || secondCount > LEGACY_MAX_OCTAVES
                || total <= 0 || xo == null || yo == null || zo == null
                || inputFactors == null || amplitudes == null || valueFactors == null || perms512 == null
                || xo.length < total || yo.length < total || zo.length < total
                || inputFactors.length < total || amplitudes.length < total
                || valueFactors.length < total || perms512.length < total) {
            return null;
        }
        final long octaveStride = 560L;
        final long totalBytes = 24L + (long) total * octaveStride;
        MemorySegment seg = Arena.ofAuto().allocate(totalBytes, 8L);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0L, firstCount);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4L, secondCount);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 8L, valueFactor);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 16L, secondInputScale);
        for (int o = 0; o < total; ++o) {
            int[] p = perms512[o];
            if (p == null || p.length < 512) {
                return null;
            }
            long base = 24L + (long) o * octaveStride;
            seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base, xo[o]);
            seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 8L, yo[o]);
            seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 16L, zo[o]);
            seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 24L, inputFactors[o]);
            seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 32L, amplitudes[o]);
            seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 40L, valueFactors[o]);
            for (int i = 0; i < 512; ++i) {
                seg.set(ValueLayout.JAVA_BYTE, base + 48L + i, (byte) (p[i] & 0xFF));
            }
        }
        return new LegacyNormalDesc(seg, total);
    }

    public static @org.jspecify.annotations.Nullable LegacyBlendedDesc createLegacyBlendedDesc(
            double xzMultiplier,
            double yMultiplier,
            double xzFactor,
            double yFactor,
            double smearYMultiplier,
            double mainSmearYMultiplier,
            int mainMask,
            int minMask,
            int maxMask,
            double[] xo40,
            double[] yo40,
            double[] zo40,
            int[][] perms40) {
        if (!hasLegacyBlendedYSliceD()) {
            return null;
        }
        if (xo40 == null || yo40 == null || zo40 == null || perms40 == null
                || xo40.length < 40 || yo40.length < 40 || zo40.length < 40 || perms40.length < 40) {
            return null;
        }
        final long octaveStride = 536L;
        final long totalBytes = 64L + 40L * octaveStride;
        MemorySegment seg = Arena.ofAuto().allocate(totalBytes, 8L);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 0L, xzMultiplier);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 8L, yMultiplier);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 16L, xzFactor);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 24L, yFactor);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 32L, smearYMultiplier);
        seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, 40L, mainSmearYMultiplier);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 48L, mainMask);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 52L, minMask);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 56L, maxMask);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 60L, 0);
        for (int o = 0; o < 40; ++o) {
            long base = 64L + (long) o * octaveStride;
            int[] p = perms40[o];
            boolean enabled = (o < 8)
                    ? ((mainMask & (1 << o)) != 0)
                    : (o < 24 ? ((minMask & (1 << (o - 8))) != 0) : ((maxMask & (1 << (o - 24))) != 0));
            if (enabled && p == null) {
                return null;
            }
            if (p != null) {
                if (p.length < 512) {
                    return null;
                }
                seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base, xo40[o]);
                seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 8L, yo40[o]);
                seg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED, base + 16L, zo40[o]);
                for (int i = 0; i < 512; ++i) {
                    seg.set(ValueLayout.JAVA_BYTE, base + 24L + i, (byte) (p[i] & 0xFF));
                }
            }
        }
        return new LegacyBlendedDesc(seg);
    }

    public static void legacyNormalYSliceD(
            double[] out,
            LegacyNormalDesc desc,
            double baseX,
            double baseZ,
            int y0,
            int yStep,
            int count,
            double yScale) {
        if (!hasLegacyNormalYSliceD()) {
            throw new IllegalStateException("pillow_normal_noise_y_slice_d unavailable");
        }
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(desc, "desc");
        if (count <= 0 || count > LEGACY_MAX_Y_COUNT || out.length < count) {
            throw new IllegalArgumentException("Invalid count/out length for legacyNormalYSliceD: " + count);
        }
        try {
            MH_LEGACY_NORMAL_Y_SLICE_D.invokeExact(
                    MemorySegment.ofArray(out),
                    desc.segment,
                    baseX,
                    baseZ,
                    y0,
                    yStep,
                    count,
                    yScale);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_normal_noise_y_slice_d failed", t);
        }
    }

    public static void legacyBlendedYSliceD(
            double[] out,
            LegacyBlendedDesc desc,
            int blockX,
            int blockZ,
            int y0,
            int yStep,
            int count) {
        if (!hasLegacyBlendedYSliceD()) {
            throw new IllegalStateException("pillow_blended_noise_y_slice_d unavailable");
        }
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(desc, "desc");
        if (count <= 0 || count > LEGACY_MAX_Y_COUNT || out.length < count) {
            throw new IllegalArgumentException("Invalid count/out length for legacyBlendedYSliceD: " + count);
        }
        try {
            MH_LEGACY_BLENDED_Y_SLICE_D.invokeExact(
                    MemorySegment.ofArray(out),
                    desc.segment,
                    blockX,
                    blockZ,
                    y0,
                    yStep,
                    count);
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_blended_noise_y_slice_d failed", t);
        }
    }

    private static Path resolveBundledLibrary() throws Exception {
        String override = System.getProperty("pillowmc.nativeSimdPath");
        if (override != null && !override.isEmpty()) {
            Path p = Path.of(override).toAbsolutePath();
            return Files.isRegularFile(p) ? p : null;
        }

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String platformDir;
        String libFile;
        if (os.contains("win") && (arch.equals("amd64") || arch.equals("x86_64"))) {
            platformDir = "windows-x86_64";
            libFile = "pillow_simd.dll";
        } else if (os.contains("linux") && (arch.equals("amd64") || arch.equals("x86_64"))) {
            platformDir = "linux-x86_64";
            libFile = "libpillow_simd.so";
        } else if (os.contains("linux") && (arch.equals("aarch64") || arch.equals("arm64"))) {
            platformDir = "linux-aarch64";
            libFile = "libpillow_simd.so";
        } else if ((os.contains("mac") || os.contains("darwin")) && (arch.equals("aarch64") || arch.equals("arm64"))) {
            platformDir = "macos-aarch64";
            libFile = "libpillow_simd.dylib";
        } else {
            return null;
        }

        String resourcePath = "/META-INF/pillow-native/" + platformDir + "/" + libFile;
        try (InputStream is = PillowNativeSimd.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                return null;
            }
            byte[] bytes = is.readAllBytes();
            // Create an exclusively owned, owner-private per-process directory so untrusted users
            // sharing temp storage cannot pre-create symlinks or substitute native code.
            Path privateDir;
            boolean posixPermissions = true;
            try {
                privateDir = Files.createTempDirectory("pillowmc-native-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (UnsupportedOperationException nonPosix) {
                posixPermissions = false;
                privateDir = Files.createTempDirectory("pillowmc-native-");
                if (!restrictToOwnerAcl(privateDir)) {
                    Files.deleteIfExists(privateDir);
                    throw new java.io.IOException("Cannot make " + privateDir + " private to this user");
                }
            }
            Path target = privateDir.resolve(libFile);
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            if (!posixPermissions && !restrictToOwnerAcl(target)) {
                Files.deleteIfExists(target);
                Files.deleteIfExists(privateDir);
                throw new java.io.IOException("Cannot make " + target + " private to this user");
            }
            if (Files.isSymbolicLink(target) || Files.size(target) != bytes.length) {
                Files.deleteIfExists(target);
                Files.deleteIfExists(privateDir);
                throw new java.io.IOException(target + " was changed while it was being written");
            }
            target.toFile().deleteOnExit();
            privateDir.toFile().deleteOnExit();
            Path current = privateDir;
            String copiedFile = libFile;
            Thread sweeper = new Thread(() -> deleteAbandonedCopies(current, copiedFile), "PillowMC native library cleanup");
            sweeper.setDaemon(true);
            sweeper.setPriority(Thread.MIN_PRIORITY);
            sweeper.start();
            return target;
        }
    }

    /**
     * Deletes copies left by processes that were killed, and on Windows by every process, since a loaded DLL cannot
     * be deleted. Copies still in use survive: Windows refuses to delete them and other systems keep the mapping.
     */
    static void deleteAbandonedCopies(Path current, String libFile) {
        long newest = System.currentTimeMillis() - 600_000L; // another server may be about to load a newer one
        try (java.nio.file.DirectoryStream<Path> copies = Files.newDirectoryStream(current.getParent(), "pillowmc-native-*")) {
            Object owner = Files.getOwner(current);
            for (Path copy : copies) {
                try {
                    if (!copy.equals(current) && Files.isDirectory(copy, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(copy).toMillis() < newest && Files.getOwner(copy).equals(owner)) {
                        Files.deleteIfExists(copy.resolve(libFile));
                        Files.delete(copy); // fails if it holds anything else
                    }
                } catch (Exception inUse) {
                    // Try again at the next start.
                }
            }
        } catch (Exception ignored) {
            // Only disk space is lost.
        }
    }

    private static boolean restrictToOwnerAcl(Path path) {
        try {
            AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class);
            if (aclView == null) {
                return false;
            }
            AclEntry ownerOnly = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(aclView.getOwner())
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .build();
            aclView.setAcl(List.of(ownerOnly));
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
