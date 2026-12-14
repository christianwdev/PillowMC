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

/** One single-threaded libdeflate compressor per writer. The owning arena releases the native handle. */
public final class NativeDeflater {
    private static final @Nullable Bindings LIBRARY = load();

    private record Bindings(
            MethodHandle allocate, MethodHandle compress, MethodHandle free,
            MethodHandle allocDecompressor, MethodHandle decompress, MethodHandle freeDecompressor) {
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
        String path = org.spigotmc.PillowConfig.libdeflatePath();
        if (path == null || path.isEmpty()) return null;
        try {
            if (!NativeDeflater.class.getModule().isNativeAccessEnabled() || ADDRESS.byteSize() != 8) {
                throw new IllegalStateException("Requires a 64-bit JVM with --enable-native-access=ALL-UNNAMED");
            }
            Path file = Path.of(path);
            if (!file.isAbsolute()) throw new IllegalArgumentException("Expected an absolute library path");
            Linker linker = Linker.nativeLinker();
            SymbolLookup lib = SymbolLookup.libraryLookup(file, Arena.global());
            Bindings bindings = new Bindings(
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
                linker.downcallHandle(lib.findOrThrow("libdeflate_free_decompressor"),
                    FunctionDescriptor.ofVoid(ADDRESS)));
            LogUtils.getLogger().info("Loaded libdeflate for Anvil chunk I/O from {}", file);
            org.spigotmc.PillowConfig.markLibdeflateLoaded();
            return bindings;
        } catch (RuntimeException | LinkageError failure) {
            LogUtils.getLogger().warn("Cannot load libdeflate, using JDK compression", failure);
            return null;
        }
    }

    /** Single-threaded libdeflate decompressor bound to an Arena lifetime. */
    public static final class Inflater {
        private final MemorySegment decompressor;
        private final MethodHandle decompress;

        private Inflater(MemorySegment decompressor, MethodHandle decompress) {
            this.decompressor = decompressor;
            this.decompress = decompress;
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
                return new Inflater(owned, LIBRARY.decompress);
            } catch (Throwable failure) {
                if (failure instanceof Error error) throw error;
                LogUtils.getLogger().warn("Cannot allocate libdeflate decompressor, using JDK Inflater", failure);
                return null;
            }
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
                return status == 0 ? actualOutSize.get(JAVA_LONG, 0L) : -1L;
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
            LogUtils.getLogger().warn("Cannot allocate libdeflate compressor, using JDK compression", failure);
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
