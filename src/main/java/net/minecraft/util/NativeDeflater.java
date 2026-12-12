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

    private record Bindings(MethodHandle allocate, MethodHandle compress, MethodHandle free) {
        void release(MemorySegment compressor) {
            try {
                free.invokeExact(compressor);
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }
    }

    private static @Nullable Bindings load() {
        String path = System.getProperty("pillowmc.libdeflate");
        if (path == null) return null;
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
                    FunctionDescriptor.ofVoid(ADDRESS)));
            LogUtils.getLogger().info("Loaded libdeflate for Anvil chunk saves from {}", file);
            return bindings;
        } catch (RuntimeException | LinkageError failure) {
            LogUtils.getLogger().warn("Cannot load libdeflate, using JDK compression", failure);
            return null;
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
