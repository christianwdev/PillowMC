package net.minecraft.util;

import com.mojang.logging.LogUtils;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Cleaner;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Zero-config hardware-accelerated AES-128/CFB8 backed by upstream Apache-2.0 Mbed TLS 3.6 LTS
 * bundled inside {@link PillowNativeSimd}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Activates ONLY when constant-time hardware AES instructions (x86-64 AES-NI or ARMv8 Crypto CE)
 *       are detected at runtime; CPUs without hardware AES automatically stay on JDK JCA {@code Cipher}.</li>
 *   <li>All native key schedules and IV state are explicitly zeroed via {@code mbedtls_platform_zeroize}
 *       on {@link Cfb8Cipher#close()} (with a {@link Cleaner} safety net).</li>
 *   <li>Temporary key/IV marshaling segments are wiped in {@code finally} before returning.</li>
 *   <li>Synchronized close/crypt prevents use-after-free even under concurrent channel teardown.</li>
 * </ul>
 */
public final class PillowNativeAes {
    private static final String DISABLE_PROP = "pillowmc.nativeCrypto";
    private static final Cleaner CLEANER = Cleaner.create();
    private static final int HEAP_CHUNK = 32 * 1024;

    private static final @Nullable Bindings BINDINGS = load();

    private record Bindings(
            MethodHandle alloc,
            MethodHandle crypt,
            MethodHandle free) {
        void release(MemorySegment ctx) {
            try {
                free.invokeExact(ctx);
            } catch (Throwable t) {
                throw new IllegalStateException("pillow_aes128_cfb8_free failed", t);
            }
        }
    }

    private static @Nullable Bindings load() {
        if ("false".equalsIgnoreCase(System.getProperty(DISABLE_PROP))) {
            return null;
        }
        if (ADDRESS.byteSize() != 8) {
            return null;
        }
        SymbolLookup lib = PillowNativeSimd.symbolLookup();
        if (lib == null) {
            return null;
        }
        try {
            Linker linker = Linker.nativeLinker();
            MemorySegment hwSym = lib.find("pillow_aes_hw_available").orElse(null);
            MemorySegment allocSym = lib.find("pillow_aes128_cfb8_alloc").orElse(null);
            MemorySegment cryptSym = lib.find("pillow_aes128_cfb8_crypt").orElse(null);
            MemorySegment freeSym = lib.find("pillow_aes128_cfb8_free").orElse(null);
            if (hwSym == null || allocSym == null || cryptSym == null || freeSym == null) {
                return null;
            }
            MethodHandle hw = linker.downcallHandle(hwSym, FunctionDescriptor.of(JAVA_INT));
            if ((int) hw.invokeExact() != 1) {
                return null;
            }
            Bindings b = new Bindings(
                    linker.downcallHandle(allocSym, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS)),
                    linker.downcallHandle(cryptSym, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)),
                    linker.downcallHandle(freeSym, FunctionDescriptor.ofVoid(ADDRESS)));
            LogUtils.getLogger().info("Enabled hardware AES-128/CFB8 via bundled Mbed TLS 3.6 LTS ({})", PillowNativeSimd.backendName());
            return b;
        } catch (Throwable t) {
            if (t instanceof Error err) throw err;
            LogUtils.getLogger().warn("Cannot initialize native hardware AES-128/CFB8, using JDK Cipher", t);
            return null;
        }
    }

    private PillowNativeAes() {}

    public static boolean isAvailable() {
        return BINDINGS != null;
    }

    /** Single-connection stateful AES-128/CFB8 cipher (encrypt OR decrypt). */
    public static final class Cfb8Cipher implements AutoCloseable {
        private final Arena arena;
        private final MemorySegment ctx;
        private final int encryptFlag;
        private final MethodHandle cryptHandle;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Cleaner.Cleanable cleanable;
        private @Nullable MemorySegment heapScratch;

        private Cfb8Cipher(Arena arena, MemorySegment ctx, boolean encrypt, MethodHandle cryptHandle) {
            this.arena = arena;
            this.ctx = ctx;
            this.encryptFlag = encrypt ? 1 : 0;
            this.cryptHandle = cryptHandle;
            AtomicBoolean closedRef = this.closed;
            this.cleanable = CLEANER.register(this, () -> {
                if (closedRef.compareAndSet(false, true)) {
                    arena.close();
                }
            });
        }

        public static @Nullable Cfb8Cipher create(byte[] key16, byte[] iv16, boolean encrypt) {
            Bindings b = BINDINGS;
            if (b == null) {
                return null;
            }
            Objects.requireNonNull(key16, "key16");
            Objects.requireNonNull(iv16, "iv16");
            if (key16.length != 16 || iv16.length != 16) {
                throw new IllegalArgumentException("AES-128/CFB8 requires 16-byte key and 16-byte IV");
            }
            Arena owner = Arena.ofShared();
            try (Arena initArena = Arena.ofConfined()) {
                MemorySegment kSeg = initArena.allocate(16L);
                MemorySegment ivSeg = initArena.allocate(16L);
                try {
                    MemorySegment.copy(key16, 0, kSeg, JAVA_BYTE, 0, 16);
                    MemorySegment.copy(iv16, 0, ivSeg, JAVA_BYTE, 0, 16);
                    MemorySegment rawHandle = (MemorySegment) b.alloc.invokeExact(kSeg, ivSeg);
                    if (rawHandle.equals(MemorySegment.NULL)) {
                        owner.close();
                        return null;
                    }
                    MemorySegment owned;
                    try {
                        owned = rawHandle.reinterpret(owner, b::release);
                    } catch (Throwable t) {
                        b.release(rawHandle);
                        throw t;
                    }
                    return new Cfb8Cipher(owner, owned, encrypt, b.crypt);
                } finally {
                    kSeg.fill((byte) 0);
                    ivSeg.fill((byte) 0);
                }
            } catch (Throwable t) {
                owner.close();
                if (t instanceof Error err) throw err;
                if (t instanceof RuntimeException re) throw re;
                throw new IllegalStateException("Failed to create native AES-128/CFB8 cipher", t);
            }
        }

        /**
         * Encrypts or decrypts {@code length} bytes from {@code input} to {@code output}.
         * Supports both disjoint native buffers and exact in-place ({@code input.address() == output.address()}).
         */
        public synchronized void crypt(MemorySegment input, MemorySegment output, int length) {
            if (this.closed.get()) {
                throw new IllegalStateException("Cfb8Cipher is closed");
            }
            if (length < 0) {
                throw new IllegalArgumentException("Negative length: " + length);
            }
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(output, "output");
            if (!input.isNative() || !output.isNative() || output.isReadOnly()) {
                throw new IllegalArgumentException("Expected native input and writable native output");
            }
            if ((long) length > input.byteSize() || (long) length > output.byteSize()) {
                throw new IllegalArgumentException("Length exceeds segment bounds: " + length);
            }
            if (length == 0) {
                return;
            }
            if (input.address() != output.address() && input.asOverlappingSlice(output).isPresent()) {
                throw new IllegalArgumentException("Partially overlapping native segments are not allowed");
            }
            try {
                int rc = (int) this.cryptHandle.invokeExact(this.ctx, this.encryptFlag, input, output, length);
                if (rc != 0) {
                    throw new IllegalStateException("pillow_aes128_cfb8_crypt failed with rc=" + rc);
                }
            } catch (Throwable t) {
                if (t instanceof Error err) throw err;
                if (t instanceof RuntimeException re) throw re;
                throw new IllegalStateException("pillow_aes128_cfb8_crypt failed", t);
            }
        }

        /**
         * Encrypts or decrypts {@code length} bytes between Java byte arrays using a bounded off-heap
         * chunk buffer owned by this cipher's arena (never grows unbounded).
         */
        public synchronized void cryptHeap(byte[] in, int inOff, byte[] out, int outOff, int length) {
            if (this.closed.get()) {
                throw new IllegalStateException("Cfb8Cipher is closed");
            }
            Objects.checkFromIndexSize(inOff, length, in.length);
            Objects.checkFromIndexSize(outOff, length, out.length);
            if (length == 0) {
                return;
            }
            MemorySegment scratch = this.heapScratch;
            if (scratch == null) {
                scratch = this.arena.allocate(HEAP_CHUNK);
                this.heapScratch = scratch;
            }
            int pos = 0;
            while (pos < length) {
                int n = Math.min(HEAP_CHUNK, length - pos);
                MemorySegment.copy(in, inOff + pos, scratch, JAVA_BYTE, 0, n);
                try {
                    int rc = (int) this.cryptHandle.invokeExact(this.ctx, this.encryptFlag, scratch, scratch, n);
                    if (rc != 0) {
                        throw new IllegalStateException("pillow_aes128_cfb8_crypt failed with rc=" + rc);
                    }
                } catch (Throwable t) {
                    if (t instanceof Error err) throw err;
                    if (t instanceof RuntimeException re) throw re;
                    throw new IllegalStateException("pillow_aes128_cfb8_crypt failed", t);
                }
                MemorySegment.copy(scratch, JAVA_BYTE, 0, out, outOff + pos, n);
                pos += n;
            }
        }

        public boolean isClosed() {
            return this.closed.get();
        }

        @Override
        public synchronized void close() {
            if (this.closed.compareAndSet(false, true)) {
                this.heapScratch = null;
                this.cleanable.clean();
                try {
                    this.arena.close();
                } catch (IllegalStateException ignored) {
                }
            }
        }
    }
}
