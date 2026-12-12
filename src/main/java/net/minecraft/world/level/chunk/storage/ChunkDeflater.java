package net.minecraft.world.level.chunk.storage;

import com.mojang.logging.LogUtils;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.zip.Deflater;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Optional libdeflate zlib writer. One workspace per region compression thread. */
final class ChunkDeflater {
    private static final int LIMIT = 128 * 1024;
    private static final int HEADER = 5;
    private static final int SECTOR = 4096;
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
            if (!ChunkDeflater.class.getModule().isNativeAccessEnabled() || ADDRESS.byteSize() != 8) {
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

    static @Nullable ChunkDeflater create(int level) {
        if (LIBRARY == null) return null;
        boolean adaptive = level == Deflater.DEFAULT_COMPRESSION && Boolean.getBoolean("pillowmc.adaptiveDeflate");
        int primary = level == Deflater.DEFAULT_COMPRESSION ? (adaptive ? 4 : 6) : level;
        try {
            Arena arena = Arena.ofAuto();
            MemorySegment handle = allocate(LIBRARY, arena, primary);
            if (handle == null) return null;
            MemorySegment retry = adaptive ? allocate(LIBRARY, arena, 6) : null;
            if (adaptive && retry == null) return null;
            return new ChunkDeflater(arena, handle, retry, LIBRARY);
        } catch (Throwable failure) {
            if (failure instanceof Error error) throw error;
            LogUtils.getLogger().warn("Cannot allocate libdeflate compressor, using JDK compression", failure);
        }
        return null;
    }

    private static @Nullable MemorySegment allocate(Bindings bindings, Arena arena, int level) throws Throwable {
        MemorySegment handle = (MemorySegment) bindings.allocate.invokeExact(level);
        return handle.equals(MemorySegment.NULL) ? null : handle.reinterpret(arena, bindings::release);
    }

    private final MemorySegment compressor;
    private final @Nullable MemorySegment retryCompressor;
    private final MemorySegment input;
    private final MemorySegment output;
    private final MemorySegment retryOutput;
    private final MethodHandle compress;

    private ChunkDeflater(Arena arena, MemorySegment handle, @Nullable MemorySegment retry, Bindings bindings) {
        // Keep the compressor and both buffers alive for the same lifetime. Ordinary
        // downcalls avoid pinning the Java heap during compression and delaying GC.
        compressor = handle;
        retryCompressor = retry;
        input = arena.allocate(LIMIT);
        output = arena.allocate(LIMIT);
        retryOutput = retry == null ? MemorySegment.NULL : arena.allocate(LIMIT);
        compress = bindings.compress;
        if (retry != null) LogUtils.getLogger().debug("Adaptive Anvil compression enabled for this writer");
    }

    // The length field and compression ID also consume space in the last sector.
    // A record ending exactly on a boundary has no spill into another sector.
    static boolean shouldRetry(int payload) {
        int record = payload + HEADER;
        int spill = record & (SECTOR - 1);
        return record > SECTOR && spill != 0 && spill <= record / 16;
    }

    /** Returns space for the Anvil header followed by a zlib stream, or null for JDK fallback. */
    byte @Nullable [] compress(byte[] source, int length) {
        if (length > LIMIT) return null;
        MemorySegment.copy(source, 0, input, JAVA_BYTE, 0, length);
        long size;
        MemorySegment best = output;
        try {
            size = (long) compress.invokeExact(compressor, input, (long) length, output, (long) LIMIT);
            if (retryCompressor != null && shouldRetry((int) size)) {
                long retry = (long) compress.invokeExact(retryCompressor, input, (long) length, retryOutput, (long) LIMIT);
                if (retry > 0 && retry < size) {
                    best = retryOutput;
                    size = retry;
                }
            }
        } catch (Throwable failure) {
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException(failure);
        }
        if (size == 0) return null;
        byte[] result = new byte[HEADER + (int) size];
        MemorySegment.copy(best, JAVA_BYTE, 0, result, HEADER, (int) size);
        return result;
    }
}
