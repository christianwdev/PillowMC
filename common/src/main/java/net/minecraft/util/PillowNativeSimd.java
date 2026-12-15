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
import java.nio.file.StandardCopyOption;
import java.util.Locale;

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

    private static final boolean AVAILABLE;
    private static final int ISA_MASK;
    private static final String ACTIVE_BACKEND;

    private static final MethodHandle MH_PERLIN_VOL_3D;
    private static final MethodHandle MH_SMEARED_MASKED;
    private static final MethodHandle MH_PERLIN_SHIFTED_Y0;
    private static final MethodHandle MH_DEFLATE_ZLIB;

    static {
        boolean ok = false;
        int isa = 0;
        String backend = "java-scalar";
        MethodHandle mhVol = null;
        MethodHandle mhMask = null;
        MethodHandle mhShift = null;
        MethodHandle mhDeflate = null;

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
                    MemorySegment defSym = lookup.find("pillow_deflate_zlib").orElse(null);

                    if (infoSym != null && volSym != null && maskSym != null && shiftSym != null && defSym != null) {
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

                        mhDeflate = linker.downcallHandle(defSym, FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS, // in
                                ValueLayout.JAVA_INT, // inOff
                                ValueLayout.JAVA_INT, // inLen
                                ValueLayout.ADDRESS, // out
                                ValueLayout.JAVA_INT, // outOff
                                ValueLayout.JAVA_INT, // outMax
                                ValueLayout.JAVA_INT, // level
                                ValueLayout.ADDRESS, // b4
                                ValueLayout.ADDRESS, // h3
                                ValueLayout.ADDRESS, // tokens
                                ValueLayout.ADDRESS // epochInOut
                        ), criticalHeap);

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
            }
        }

        AVAILABLE = ok;
        ISA_MASK = isa;
        ACTIVE_BACKEND = backend;
        MH_PERLIN_VOL_3D = mhVol;
        MH_SMEARED_MASKED = mhMask;
        MH_PERLIN_SHIFTED_Y0 = mhShift;
        MH_DEFLATE_ZLIB = mhDeflate;
    }

    private PillowNativeSimd() {}

    public static boolean isAvailable() {
        return AVAILABLE;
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

    public static int deflateZlib(
            byte[] in, int inOff, int inLen,
            byte[] out, int outOff, int outMax,
            int level, int[] b4, int[] h3, int[] tokens, int[] epochInOut) {
        try {
            return (int) MH_DEFLATE_ZLIB.invokeExact(
                    MemorySegment.ofArray(in), inOff, inLen,
                    MemorySegment.ofArray(out), outOff, outMax,
                    level,
                    MemorySegment.ofArray(b4),
                    MemorySegment.ofArray(h3),
                    MemorySegment.ofArray(tokens),
                    MemorySegment.ofArray(epochInOut));
        } catch (Throwable t) {
            return -1;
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
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; ++i) {
                hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
            }
            Path cacheDir = Path.of(System.getProperty("java.io.tmpdir"), "pillowmc-native-" + hex);
            Files.createDirectories(cacheDir);
            Path target = cacheDir.resolve(libFile);
            if (!Files.isRegularFile(target) || Files.size(target) != bytes.length) {
                Path tmp = Files.createTempFile(cacheDir, "pillow-", ".tmp");
                try {
                    Files.write(tmp, bytes);
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception moveEx) {
                    try {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    } catch (Exception ignored) {
                        Files.deleteIfExists(tmp);
                        if (!Files.isRegularFile(target)) {
                            throw moveEx;
                        }
                    }
                }
            }
            return target;
        }
    }
}
