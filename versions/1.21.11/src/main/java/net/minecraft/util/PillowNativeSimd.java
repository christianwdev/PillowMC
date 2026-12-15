package net.minecraft.util;

/**
 * Java 21 compatibility stub for PillowNativeSimd (Java 25 FFM Critical Downcalls
 * are active on 26.1.2+ builds; 1.21.11 uses the pure-Java fallback cleanly).
 */
public final class PillowNativeSimd {
    public static final int MAX_CRITICAL_VOLUME = 131_072;
    public static final int MAX_CRITICAL_SHIFTED = 65_536;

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
}
