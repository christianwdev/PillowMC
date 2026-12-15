package net.minecraft.util;

/**
 * Java 21 compatible stub for bundled native SIMD kernels.
 * FFM ({@code java.lang.foreign}) is unavailable on the Java 21 release target,
 * so 1.21.11 uses the pure-Java {@link FastDeflater} fallback.
 */
public final class PillowNativeSimd {

    public static final int MAX_CRITICAL_VOLUME = 131_072;
    public static final int MAX_CRITICAL_SHIFTED = 65_536;
    public static final int MAX_CRITICAL_DEFLATE = 131_072;

    private PillowNativeSimd() {}

    public static boolean isAvailable() {
        return false;
    }

    public static int isaMask() {
        return 0;
    }

    public static String backendName() {
        return "java-scalar (Java 21)";
    }

    public static int deflateZlib(
            byte[] in, int inOff, int inLen,
            byte[] out, int outOff, int outMax,
            int level, int[] b4, int[] h3, int[] tokens, int[] epochInOut) {
        return -1;
    }
}
