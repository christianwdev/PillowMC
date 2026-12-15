package net.minecraft.util;

import com.mojang.logging.LogUtils;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Single-threaded libdeflate zlib compressor/decompressor bound to an {@link Arena} lifetime.
 *
 * <p>Uses PillowMC's bundled upstream MIT {@code libdeflate v1.27} via {@link PillowNativeSimd}
 * by default with zero configuration, or an administrator-configured {@code libdeflate-path}
 * when explicitly specified in {@code pillow.yml} / {@code -Dpillowmc.libdeflate}.
 */
public final class NativeDeflater {
    public static final int LIBDEFLATE_SUCCESS = 0;
    public static final int LIBDEFLATE_BAD_DATA = 1;
    public static final int LIBDEFLATE_SHORT_OUTPUT = 2;
    public static final int LIBDEFLATE_INSUFFICIENT_SPACE = 3;

    private static final @Nullable Bindings LIBRARY = load();

    private record Bindings(
            boolean bundled,
            MethodHandle allocate, MethodHandle compress, MethodHandle free,
            MethodHandle allocDecompressor, MethodHandle decompress,
            @Nullable MethodHandle decompressEx, MethodHandle freeDecompressor) {
        void release(MemorySegment compressor) {
            try {
                free.invokeExact(compressor);
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }

        void releaseDecompressor(MemorySegment decompressor) {
            try {
                freeDecompressor.invokeExact(decompressor);
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }
    }

    private static @Nullable Bindings load() {
        if (ADDRESS.byteSize() != 8) {
            return null;
        }
        String path = org.spigotmc.PillowConfig.libdeflatePath();
        if (path != null && !path.isEmpty()) {
            try {
                if (!NativeDeflater.class.getModule().isNativeAccessEnabled()) {
                    throw new IllegalStateException("Requires a 64-bit JVM with --enable-native-access=ALL-UNNAMED");
                }
                Path file = Path.of(path);
                if (!file.isAbsolute()) {
                    throw new IllegalArgumentException("Expected an absolute library path");
                }
                SymbolLookup lib = SymbolLookup.libraryLookup(file, Arena.global());
                Bindings bindings = bind(lib, false);
                LogUtils.getLogger().info("Loaded external libdeflate for chunk and packet I/O from {}", file);
                org.spigotmc.PillowConfig.markLibdeflateLoaded();
                return bindings;
            } catch (RuntimeException | LinkageError failure) {
                LogUtils.getLogger().warn("Cannot load external libdeflate, using Java fallback", failure);
                return null;
            }
        }

        // Zero-config default: reuse upstream MIT libdeflate v1.27 statically linked into PillowNativeSimd
        SymbolLookup bundled = PillowNativeSimd.symbolLookup();
        if (bundled == null) {
            return null;
        }
        try {
            Bindings bindings = bind(bundled, true);
            LogUtils.getLogger().info("Loaded bundled MIT libdeflate v1.27 via PillowNativeSimd ({})", PillowNativeSimd.backendName());
            org.spigotmc.PillowConfig.markLibdeflateLoaded();
            return bindings;
        } catch (RuntimeException | LinkageError failure) {
            LogUtils.getLogger().warn("Cannot bind bundled libdeflate, using Java fallback", failure);
            return null;
        }
    }

    private static Bindings bind(SymbolLookup lib, boolean bundled) {
        Linker linker = Linker.nativeLinker();
        MethodHandle decompEx = lib.find("libdeflate_zlib_decompress_ex")
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS)))
                .orElse(null);
        return new Bindings(
                bundled,
                linker.downcallHandle(lib.findOrThrow("libdeflate_alloc_compressor"),
                        FunctionDescriptor.of(ADDRESS, JAVA_INT)),
                linker.downcallHandle(lib.findOrThrow("libdeflate_zlib_compress"),
                        FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG)),
                linker.downcallHandle(lib.findOrThrow("libdeflate_free_compressor"),
                        FunctionDescriptor.ofVoid(ADDRESS)),
                linker.downcallHandle(lib.findOrThrow("libdeflate_alloc_decompressor"),
                        FunctionDescriptor.of(ADDRESS)),
                linker.downcallHandle(lib.findOrThrow("libdeflate_zlib_decompress"),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS)),
                decompEx,
                linker.downcallHandle(lib.findOrThrow("libdeflate_free_decompressor"),
                        FunctionDescriptor.ofVoid(ADDRESS)));
    }

    /** Single-threaded libdeflate decompressor bound to an Arena lifetime. */
    public static final class Inflater {
        private final MemorySegment decompressor;
        private final MethodHandle decompress;
        private final @Nullable MethodHandle decompressEx;

        private Inflater(MemorySegment decompressor, MethodHandle decompress, @Nullable MethodHandle decompressEx) {
            this.decompressor = decompressor;
            this.decompress = decompress;
            this.decompressEx = decompressEx;
        }

        public static @Nullable Inflater create(Arena arena) {
            if (LIBRARY == null) return null;
            try {
                MemorySegment handle = (MemorySegment) LIBRARY.allocDecompressor.invokeExact();
                if (handle.equals(MemorySegment.NULL)) return null;
                MemorySegment owned;
                try {
                    owned = handle.reinterpret(arena, LIBRARY::releaseDecompressor);
                } catch (Throwable failure) {
                    LIBRARY.releaseDecompressor(handle);
                    throw failure;
                }
                return new Inflater(owned, LIBRARY.decompress, LIBRARY.decompressEx);
            } catch (Throwable failure) {
                if (failure instanceof Error error) throw error;
                LogUtils.getLogger().warn("Cannot allocate libdeflate decompressor, using JDK Inflater", failure);
                return null;
            }
        }

        public boolean supportsExactDecompress() {
            return this.decompressEx != null;
        }

        /** Returns decompressed byte count on LIBDEFLATE_SUCCESS (0), or -1 on any fallback/error status. */
        public long decompress(MemorySegment input, long length, MemorySegment output, MemorySegment actualOutSize) {
            java.util.Objects.checkFromIndexSize(0L, length, input.byteSize());
            if (!input.isNative() || !output.isNative() || output.isReadOnly() || !actualOutSize.isNative()
                    || actualOutSize.isReadOnly() || actualOutSize.byteSize() < 8L
                    || input.asOverlappingSlice(output).isPresent()) {
                throw new IllegalArgumentException("Expected separate native buffers and writable output");
            }
            try {
                int status = (int) decompress.invokeExact(decompressor, input, length, output, output.byteSize(), actualOutSize);
                return status == LIBDEFLATE_SUCCESS ? actualOutSize.get(JAVA_LONG, 0L) : -1L;
            } catch (Throwable failure) {
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException(failure);
            }
        }

        /**
         * Exact zlib decompression via {@code libdeflate_zlib_decompress_ex}, returning the raw
         * {@code libdeflate_result} status and populating both {@code actualInSize} and {@code actualOutSize}.
         * Returns {@code -1} if {@code libdeflate_zlib_decompress_ex} is unavailable.
         */
        public int decompressExact(
                MemorySegment input, long inLength,
                MemorySegment output, long outLength,
                MemorySegment actualInSize, MemorySegment actualOutSize) {
            if (this.decompressEx == null) {
                return -1;
            }
            java.util.Objects.checkFromIndexSize(0L, inLength, input.byteSize());
            java.util.Objects.checkFromIndexSize(0L, outLength, output.byteSize());
            if (!input.isNative() || !output.isNative() || output.isReadOnly()
                    || !actualInSize.isNative() || actualInSize.isReadOnly() || actualInSize.byteSize() < 8L
                    || !actualOutSize.isNative() || actualOutSize.isReadOnly() || actualOutSize.byteSize() < 8L
                    || input.asOverlappingSlice(output).isPresent()) {
                throw new IllegalArgumentException("Expected separate native buffers and writable outputs");
            }
            try {
                return (int) decompressEx.invokeExact(
                        decompressor, input, inLength, output, outLength, actualInSize, actualOutSize);
            } catch (Throwable failure) {
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException(failure);
            }
        }
    }

    private final MemorySegment compressor;
    private final MethodHandle compress;

    private NativeDeflater(MemorySegment compressor, MethodHandle compress) {
        this.compressor = compressor;
        this.compress = compress;
    }

    public static boolean available() {
        return LIBRARY != null;
    }

    public static boolean isBundled() {
        return LIBRARY != null && LIBRARY.bundled();
    }

    public static @Nullable NativeDeflater create(Arena arena, int level) {
        if (LIBRARY == null) return null;
        try {
            MemorySegment handle = (MemorySegment) LIBRARY.allocate.invokeExact(level);
            if (handle.equals(MemorySegment.NULL)) return null;
            MemorySegment owned;
            try {
                owned = handle.reinterpret(arena, LIBRARY::release);
            } catch (Throwable failure) {
                LIBRARY.release(handle);
                throw failure;
            }
            return new NativeDeflater(owned, LIBRARY.compress);
        } catch (Throwable failure) {
            if (failure instanceof Error error) throw error;
            LogUtils.getLogger().warn("Cannot allocate libdeflate compressor, using Java compression", failure);
            return null;
        }
    }

    /** Returns zero when the compressed stream would exceed the output capacity. */
    public long compress(MemorySegment input, long length, MemorySegment output) {
        java.util.Objects.checkFromIndexSize(0L, length, input.byteSize());
        if (!input.isNative() || !output.isNative() || output.isReadOnly() || input.asOverlappingSlice(output).isPresent()) {
            throw new IllegalArgumentException("Expected separate native buffers and writable output");
        }
        try {
            return (long) compress.invokeExact(compressor, input, length, output, output.byteSize());
        } catch (Throwable failure) {
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException(failure);
        }
    }
}
