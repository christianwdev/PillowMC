package net.minecraft.util;

/**
 * Java 21 compatible stub for optional native libdeflate compression.
 * FFM (java.lang.foreign) is unavailable on the Java 21 release target, so
 * chunk and packet compression use pure-Java FastDeflater / JDK Deflater.
 */
public final class NativeDeflater {

    private NativeDeflater() {}

    public static boolean available() {
        return false;
    }

    public static boolean isAvailable() {
        return false;
    }

    public static String libraryName() {
        return "unavailable (Java 21)";
    }

    public static String status() {
        return "unavailable (Java 21)";
    }

    public static final class Inflater {
        private Inflater() {}
    }
}
