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
    public static final int MAX_CRITICAL_DEFLATE = 131_072;

    private static final int B4_MIN_INTS = 1 << 15;
    private static final int H3_MIN_INTS = 1 << 14;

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

    public static int deflateZlib(
            byte[] in, int inOff, int inLen,
            byte[] out, int outOff, int outMax,
            int level, int[] b4, int[] h3, int[] tokens, int[] epochInOut) {
        if (!AVAILABLE || in == null || out == null || b4 == null || tokens == null || epochInOut == null) {
            return -1;
        }
        if (inOff < 0 || inLen < 0 || inLen > MAX_CRITICAL_DEFLATE || inOff > in.length - inLen) {
            return -1;
        }
        if (outOff < 0 || outMax < 16 || outOff > out.length - outMax) {
            return -1;
        }
        int neededTokens = Math.min(inLen, 65535) + 2;
        if (b4.length < B4_MIN_INTS || tokens.length < neededTokens || epochInOut.length < 1) {
            return -1;
        }
        if (level >= 3 && (h3 == null || h3.length < H3_MIN_INTS)) {
            return -1;
        }
        if (h3 != null && h3.length < H3_MIN_INTS) {
            return -1;
        }
        final MemorySegment h3Seg = h3 != null ? MemorySegment.ofArray(h3) : MemorySegment.NULL;
        try {
            return (int) MH_DEFLATE_ZLIB.invokeExact(
                    MemorySegment.ofArray(in), inOff, inLen,
                    MemorySegment.ofArray(out), outOff, outMax,
                    level,
                    MemorySegment.ofArray(b4),
                    h3Seg,
                    MemorySegment.ofArray(tokens),
                    MemorySegment.ofArray(epochInOut));
        } catch (Throwable t) {
            throw new IllegalStateException("pillow_deflate_zlib failed", t);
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
