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

    /**
     * Strict upper bounds on work per {@code Linker.Option.critical(true)} downcall
     * so native calls remain short (~tens of microseconds) and never stall JVM safepoints.
     * Larger inputs fall back cleanly to pure-Java safepoint-polled paths.
     */
    public static final int MAX_CRITICAL_VOLUME = 131_072;
    public static final int MAX_CRITICAL_SHIFTED = 65_536;
    public static final long MAX_CRITICAL_BEARDIFIER_WORK = 1_048_576L;
    public static final long MAX_CRITICAL_CLIMATE_WORK = 4_194_304L;

    private static final boolean AVAILABLE;
    private static final int ISA_MASK;
    private static final String ACTIVE_BACKEND;
    private static final @org.jspecify.annotations.Nullable SymbolLookup SYMBOL_LOOKUP;

    private static final MethodHandle MH_PERLIN_VOL_3D;
    private static final MethodHandle MH_SMEARED_MASKED;
    private static final MethodHandle MH_PERLIN_SHIFTED_Y0;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_RANGE_BLEND_CONST;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_TRILINEAR_4X8X4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_BITSTORAGE_UNPACK4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_4X8X4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_4X8X4_UNALIGNED_Y;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UPSCALE_2D_4X4;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_UNARY_SQUEEZE;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_BEARDIFIER_VOL;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_PACK_FLAT_CELLS;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_CLIMATE_COLS_5D;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_LIGHT_BFS_DRAIN;
    private static final @org.jspecify.annotations.Nullable MethodHandle MH_PACK_LIGHT_NIBBLES;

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
        MethodHandle mhUnpack4 = null;
        MethodHandle mhUpscale484 = null;
        MethodHandle mhUpscale484Unal = null;
        MethodHandle mhUpscale2d = null;
        MethodHandle mhSqueeze = null;
        MethodHandle mhBeard = null;
        MethodHandle mhPackFlat = null;
        MethodHandle mhClimate5d = null;
        MethodHandle mhLightBfs = null;
        MethodHandle mhPackLight = null;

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

                        MemorySegment packLightSym = lookup.find("pillow_pack_light_nibbles").orElse(null);
                        if (packLightSym != null) {
                            mhPackLight = linker.downcallHandle(packLightSym, FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, // src
                                    ValueLayout.JAVA_INT, // srcOff
                                    ValueLayout.ADDRESS // dst
                            ), criticalHeap);
                        }

                        resolvedLookup = lookup;
                        ok = true;
                        if ((isa & ISA_AVX2) != 0) {
                            backend = "native-avx2";
                        } else if ((isa & ISA_NEON) != 0) {
                            backend = "native-neon";
                        } else {
                            backend = "native-sse2";
                        }
                    }
                }
            } catch (Throwable ignored) {
                ok = false;
                resolvedLookup = null;
                mhRangeBlend = null;
                mhTrilinear = null;
                mhUnpack4 = null;
                mhUpscale484 = null;
                mhUpscale484Unal = null;
                mhUpscale2d = null;
                mhSqueeze = null;
                mhBeard = null;
                mhPackFlat = null;
                mhClimate5d = null;
                mhLightBfs = null;
                mhPackLight = null;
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
        MH_BITSTORAGE_UNPACK4 = mhUnpack4;
        MH_UPSCALE_4X8X4 = mhUpscale484;
        MH_UPSCALE_4X8X4_UNALIGNED_Y = mhUpscale484Unal;
        MH_UPSCALE_2D_4X4 = mhUpscale2d;
        MH_UNARY_SQUEEZE = mhSqueeze;
        MH_BEARDIFIER_VOL = mhBeard;
        MH_PACK_FLAT_CELLS = mhPackFlat;
        MH_CLIMATE_COLS_5D = mhClimate5d;
        MH_LIGHT_BFS_DRAIN = mhLightBfs;
        MH_PACK_LIGHT_NIBBLES = mhPackLight;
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

    /**
     * Profile-guided gate: AVX2 delivers ~2.1x over Java C2 for 4x8x4 trilinear interpolation,
     * while ARM64 Cortex-A72 NEON is memory-bound near parity (~0.97x) so non-AVX2 stays in Java.
     */
    public static boolean preferTrilinear4x8x4() {
        return AVAILABLE && MH_TRILINEAR_4X8X4 != null && (ISA_MASK & ISA_AVX2) != 0;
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

    public static boolean hasLightBfsDrain() {
        return AVAILABLE && MH_LIGHT_BFS_DRAIN != null;
    }

    public static boolean hasPackLightNibbles() {
        return AVAILABLE && MH_PACK_LIGHT_NIBBLES != null;
    }

    public static int isaMask() {
        return ISA_MASK;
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
            for (int a = 0; a < cnt; ++a) {
                int y = colActiveY[base + a];
                if (y < 0 || y >= sizeY) {
                    throw new IllegalArgumentException("Invalid colActiveY[" + (base + a) + "]: " + y);
                }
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

    public static int packFlatCells(short[] flatIds, byte[] index, long[] rawLongs, int memBits) {
        if (!AVAILABLE || MH_PACK_FLAT_CELLS == null) {
            throw new IllegalStateException("PillowNativeSimd packFlatCells is not available");
        }
        Objects.requireNonNull(flatIds, "flatIds");
        Objects.requireNonNull(index, "index");
        Objects.requireNonNull(rawLongs, "rawLongs");
        int needWords = switch (memBits) {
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

    public static int lightBfsDrain(
            int[] queue, int[] state,
            byte[] lightSlab, int lightSlabCap,
            int[] slotToSlab, byte[] secFill, int[] dirtySlots,
            int[] colTopSec, byte[] secKind,
            int[] wIdxToFlatSlab, short[] flatSlab, int flatSlabCap,
            byte[] dampTable, byte[] emptyShapeTable, short[] faceMaskTable,
            int worldSecCount, int lightSecCount, int maxLightHeight, int maxSteps) {
        if (!AVAILABLE || MH_LIGHT_BFS_DRAIN == null) {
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
                || colTopSec.length < 9 || secKind.length < wTotal || wIdxToFlatSlab.length < wTotal) {
            throw new IllegalArgumentException("Array length too small for lightBfsDrain");
        }
        try {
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
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_light_bfs_drain failed", t);
        }
    }

    public static int packLightNibbles(byte[] src, byte[] dst) {
        return packLightNibbles(src, 0, dst);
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
                    return null;
                }
            }
            Path target = privateDir.resolve(libFile);
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            if (!posixPermissions && !restrictToOwnerAcl(target)) {
                Files.deleteIfExists(target);
                Files.deleteIfExists(privateDir);
                return null;
            }
            if (Files.isSymbolicLink(target) || Files.size(target) != bytes.length) {
                Files.deleteIfExists(target);
                Files.deleteIfExists(privateDir);
                return null;
            }
            target.toFile().deleteOnExit();
            privateDir.toFile().deleteOnExit();
            return target;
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
