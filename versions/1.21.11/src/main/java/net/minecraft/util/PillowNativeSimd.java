package net.minecraft.util;

/**
 * Java 21 compatibility stub for PillowNativeSimd (Java 25 FFM Critical Downcalls
 * are active on 26.1.2+ builds; 1.21.11 uses the pure-Java fallback cleanly).
 */
public final class PillowNativeSimd {
    public static final int MAX_CRITICAL_VOLUME = 131_072;
    public static final int MAX_CRITICAL_SHIFTED = 65_536;
    public static final long MAX_CRITICAL_BEARDIFIER_WORK = 1_048_576L;
    public static final long MAX_CRITICAL_CLIMATE_WORK = 4_194_304L;

    private PillowNativeSimd() {}

    public static boolean isAvailable() {
        return false;
    }

    public static boolean hasLightBfsDrain() {
        return false;
    }

    public static boolean hasPackLightNibbles() {
        return false;
    }

    public static boolean hasPackFlatCells() {
        return false;
    }

    public static int lightBfsDrain(
            int[] queue, int[] state,
            byte[] lightSlab, int lightSlabCap,
            int[] slotToSlab, byte[] secFill, int[] dirtySlots,
            int[] colTopSec, byte[] secKind,
            int[] wIdxToFlatSlab, short[] flatSlab, int flatSlabCap,
            byte[] dampTable, byte[] emptyShapeTable, short[] faceMaskTable,
            int worldSecCount, int lightSecCount, int maxLightHeight, int maxSteps) {
        throw new IllegalStateException("PillowNativeSimd is not available on Java 21");
    }

    public static int packLightNibbles(byte[] src, byte[] dst) {
        throw new IllegalStateException("PillowNativeSimd is not available on Java 21");
    }

    public static int packLightNibbles(byte[] src, int srcOff, byte[] dst) {
        throw new IllegalStateException("PillowNativeSimd is not available on Java 21");
    }

    public static int packFlatCells(short[] flatIds, byte[] index, long[] rawLongs, int memBits) {
        throw new IllegalStateException("PillowNativeSimd is not available on Java 21");
    }

    public static int isaMask() {
        return 0;
    }

    public static String backendName() {
        return "java-scalar (Java 21)";
    }
}
