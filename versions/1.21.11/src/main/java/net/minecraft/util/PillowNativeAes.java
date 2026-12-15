package net.minecraft.util;

import org.jspecify.annotations.Nullable;

/**
 * Java 21 compatibility stub for PillowNativeAes (1.21.11 uses JDK JCA Cipher cleanly).
 */
public final class PillowNativeAes {
    private PillowNativeAes() {}

    public static boolean isAvailable() {
        return false;
    }

    public static final class Cfb8Cipher implements AutoCloseable {
        public static @Nullable Cfb8Cipher create(byte[] key16, byte[] iv16, boolean encrypt) {
            return null;
        }

        public boolean isClosed() {
            return true;
        }

        @Override
        public void close() {}
    }
}
