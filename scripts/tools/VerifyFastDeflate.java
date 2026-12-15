package net.minecraft.util;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Inflater;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Exhaustive unit, RFC 1950/1951 compliance, Huffman length-limit, adversarial DoS/exploit,
 * differential fuzz, and concurrency test suite for {@link FastDeflater}.
 */
public final class VerifyFastDeflate {
    private static final int HASH4_MULT = 0x1E35A7BD;
    private static final int HASH4_SHIFT = 32 - 15;
    // Modular multiplicative inverse of 0x1E35A7BD mod 2^32 (verified at runtime)
    private static final int HASH4_INV = modInverse32(HASH4_MULT);

    private static int modInverse32(int a) {
        int x = 1;
        for (int i = 0; i < 5; i++) {
            x *= 2 - a * x;
        }
        if (a * x != 1) throw new AssertionError("Bad mod inverse");
        return x;
    }

    public static void main(String[] args) throws Exception {
        int fuzzCount = args.length >= 1 ? Integer.parseInt(args[0]) : 10_000;
        boolean checkNative = NativeDeflater.available();

        try (Arena nativeArena = checkNative ? Arena.ofConfined() : null) {
            NativeDeflater.Inflater nativeInflater = checkNative ? createNativeInflaterCompat(nativeArena) : null;
            MemorySegment nativeIn = checkNative ? nativeArena.allocate(512 * 1024) : null;
            MemorySegment nativeOut = checkNative ? nativeArena.allocate(512 * 1024) : null;
            MemorySegment nativeActual = checkNative ? nativeArena.allocate(8L, 8L) : null;

            verifyHuffmanLimits();
            verifyEdgeCases(nativeInflater, nativeIn, nativeOut, nativeActual);
            verifySliceGuardsAndOverflow();
            verifyEpochWraparound();
            verifyAdversarialDos(nativeInflater, nativeIn, nativeOut, nativeActual);
            verifyFuzz(fuzzCount, nativeInflater, nativeIn, nativeOut, nativeActual);
            verifyNativeSimdDeflateStress();
            verifyConcurrency();

            System.out.println("FAST_DEFLATE_OK fuzz=" + fuzzCount + " nativeCrossCheck=" + (nativeInflater != null)
                    + " pillowSimd=" + PillowNativeSimd.isAvailable() + ":" + PillowNativeSimd.backendName());
        }
    }

    private static void verifyZlibRoundTrip(
            FastDeflater def, byte[] input, int inOff, int inLen,
            NativeDeflater.Inflater nativeInflater,
            MemorySegment nativeIn, MemorySegment nativeOut, MemorySegment nativeActual) throws Exception {
        int maxOut = FastDeflater.maxCompressedSize(inLen);
        byte[] out = new byte[maxOut];
        int written = def.compressZlib(input, inOff, inLen, out, 0, out.length);
        if (written < 6 || written > maxOut) {
            throw new AssertionError("Invalid compressed size " + written + " for inLen=" + inLen + " max=" + maxOut);
        }
        // RFC 1950 header check
        int cmf = out[0] & 0xFF;
        int flg = out[1] & 0xFF;
        if ((cmf & 0x0F) != 8 || (cmf >>> 4) > 7 || ((cmf << 8) | flg) % 31 != 0 || (flg & 0x20) != 0) {
            throw new AssertionError("Invalid zlib header: " + Integer.toHexString((cmf << 8) | flg));
        }
        // JDK Inflater check (exact length, finished, zero trailing bytes, exact byte equality)
        byte[] decoded = new byte[inLen + 1];
        Inflater inf = new Inflater();
        try {
            inf.setInput(out, 0, written);
            int got = inf.inflate(decoded, 0, decoded.length);
            if (got != inLen || !inf.finished() || inf.getRemaining() != 0) {
                throw new AssertionError("JDK Inflater mismatch: got=" + got + " expected=" + inLen
                        + " finished=" + inf.finished() + " remaining=" + inf.getRemaining()
                        + " level=" + def.level());
            }
        } finally {
            inf.end();
        }
        if (!Arrays.equals(input, inOff, inOff + inLen, decoded, 0, inLen)) {
            throw new AssertionError("Payload mismatch after JDK inflate, inLen=" + inLen + " level=" + def.level());
        }
        // Independent libdeflate C decompressor cross-check when available
        if (nativeInflater != null && written <= nativeIn.byteSize() && inLen <= nativeOut.byteSize()) {
            MemorySegment.copy(out, 0, nativeIn, JAVA_BYTE, 0, written);
            long nGot = nativeDecompressCompat(nativeInflater, nativeIn, written, nativeOut, nativeActual);
            if (nGot != inLen) {
                throw new AssertionError("libdeflate decompress failed: got=" + nGot + " expected=" + inLen
                        + " level=" + def.level());
            }
            byte[] nDec = new byte[inLen];
            MemorySegment.copy(nativeOut, JAVA_BYTE, 0, nDec, 0, inLen);
            if (!Arrays.equals(input, inOff, inOff + inLen, nDec, 0, inLen)) {
                throw new AssertionError("Payload mismatch after libdeflate decompress");
            }
        }
    }

    private static NativeDeflater.Inflater createNativeInflaterCompat(Arena arena) throws Exception {
        return (NativeDeflater.Inflater) NativeDeflater.Inflater.class.getMethod("create", Arena.class).invoke(null, arena);
    }

    private static long nativeDecompressCompat(NativeDeflater.Inflater inf, MemorySegment in, int len, MemorySegment out, MemorySegment actual) throws Exception {
        return (long) NativeDeflater.Inflater.class.getMethod("decompress", MemorySegment.class, int.class, MemorySegment.class, MemorySegment.class)
                .invoke(inf, in, len, out, actual);
    }

    private static void verifyHuffmanLimits() throws Exception {
        FastDeflater def = new FastDeflater(6);
        byte[] lens = new byte[286];
        int[] codes = new int[286];

        // 1. Degenerate cases: 0, 1, 2 symbols
        for (int maxBits : new int[]{7, 15}) {
            int n = maxBits == 7 ? 19 : 286;
            int[] freq = new int[n];
            checkHuffmanTree(def, freq, n, maxBits, lens, codes, "empty");
            for (int single : new int[]{0, 1, n - 1}) {
                Arrays.fill(freq, 0);
                freq[single] = 42;
                checkHuffmanTree(def, freq, n, maxBits, lens, codes, "single-" + single);
            }
            Arrays.fill(freq, 0);
            freq[0] = 1;
            freq[n - 1] = 65000;
            checkHuffmanTree(def, freq, n, maxBits, lens, codes, "pair");
        }

        // 2. Fibonacci distribution forcing naive Huffman depth > 15 (depth 22!)
        {
            int[] freq = new int[286];
            int a = 1, b = 1;
            for (int i = 0; i < 23; i++) {
                freq[i] = a;
                int next = a + b;
                a = b;
                b = next;
            }
            checkHuffmanTree(def, freq, 286, 15, lens, codes, "fibonacci-15");
        }

        // 3. Fibonacci distribution forcing naive precode depth > 7 (depth 17!)
        {
            int[] freq = new int[19];
            int a = 1, b = 1;
            for (int i = 0; i < 19; i++) {
                freq[i] = a;
                int next = a + b;
                a = b;
                b = next;
            }
            checkHuffmanTree(def, freq, 19, 7, lens, codes, "fibonacci-7");
        }

        // 4. All 286 litlen symbols active with skewed weights & equal weights
        {
            int[] freq = new int[286];
            Arrays.fill(freq, 1);
            checkHuffmanTree(def, freq, 286, 15, lens, codes, "all-286-equal");
            for (int i = 0; i < 286; i++) freq[i] = (i == 285) ? 50000 : (i % 7) + 1;
            checkHuffmanTree(def, freq, 286, 15, lens, codes, "all-286-skewed");
        }

        // 5. Randomized stress of 5,000 arbitrary frequency distributions for both maxBits=7 and maxBits=15
        Random rng = new Random(0xC0DE_BEEFL);
        for (int t = 0; t < 5000; t++) {
            int maxBits = (t & 1) == 0 ? 15 : 7;
            int n = maxBits == 7 ? 19 : (t % 3 == 0 ? 30 : 286);
            int[] freq = new int[n];
            int k = rng.nextInt(n + 1);
            int budget = 65536;
            for (int j = 0; j < k && budget > 0; j++) {
                int sym = rng.nextInt(n);
                int w = rng.nextBoolean() ? 1 : (1 << rng.nextInt(Math.min(16, 32 - Integer.numberOfLeadingZeros(budget))));
                w = Math.min(w, budget);
                freq[sym] += w;
                budget -= w;
            }
            checkHuffmanTree(def, freq, n, maxBits, lens, codes, "rand-" + t);
        }

        // 6. Real byte payload with Fibonacci symbol frequencies compressed end-to-end
        byte[] fibPayload = new byte[65500];
        int p = 0;
        int fa = 1, fb = 1;
        for (int sym = 0; sym < 22 && p < fibPayload.length; sym++) {
            int count = Math.min(fa, fibPayload.length - p);
            Arrays.fill(fibPayload, p, p + count, (byte) sym);
            p += count;
            int next = fa + fb;
            fa = fb;
            fb = next;
        }
        // Shuffle to prevent RLE from collapsing the frequencies!
        for (int i = p - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            byte tmp = fibPayload[i];
            fibPayload[i] = fibPayload[j];
            fibPayload[j] = tmp;
        }
        for (int lvl : new int[]{1, 4, 6, 9}) {
            verifyZlibRoundTrip(new FastDeflater(lvl), fibPayload, 0, p, null, null, null, null);
        }
    }

    private static void checkHuffmanTree(
            FastDeflater def, int[] freq, int n, int maxBits, byte[] lens, int[] codes, String label) {
        def.buildHuffman(freq, n, maxBits, lens, codes);
        int kraft = 0;
        int target = 1 << maxBits;
        for (int s = 0; s < n; s++) {
            int l = lens[s];
            if (freq[s] > 0 && (l < 1 || l > maxBits)) {
                throw new AssertionError("Invalid length " + l + " for active symbol " + s + " in " + label);
            }
            if (l < 0 || l > maxBits) {
                throw new AssertionError("Out-of-range length " + l + " in " + label);
            }
            if (l > 0) {
                kraft += 1 << (maxBits - l);
                if ((codes[s] & ~((1 << l) - 1)) != 0) {
                    throw new AssertionError("Code bits exceed length " + l + " for sym " + s + " in " + label);
                }
            }
        }
        if (kraft != target) {
            throw new AssertionError("Kraft sum mismatch in " + label + ": got=" + kraft + " expected=" + target);
        }
        // Explicitly verify prefix-freeness and uniqueness across all assigned canonical codes
        int[] usedPrefixes = new int[target];
        int filled = 0;
        for (int s = 0; s < n; s++) {
            int l = lens[s];
            if (l == 0) continue;
            // Un-reverse LSB-first DEFLATE code back to MSB-first prefix for trie coverage check
            int rev = codes[s];
            int msb = 0;
            for (int b = 0; b < l; b++) {
                msb = (msb << 1) | ((rev >>> b) & 1);
            }
            int shift = maxBits - l;
            int start = msb << shift;
            int span = 1 << shift;
            for (int k = 0; k < span; k++) {
                if (usedPrefixes[start + k] != 0) {
                    throw new AssertionError("Prefix collision in " + label + " for sym " + s);
                }
                usedPrefixes[start + k] = s + 1;
                filled++;
            }
        }
        if (filled != target) {
            throw new AssertionError("Incomplete prefix code in " + label + ": filled=" + filled + " target=" + target);
        }
    }

    private static void verifyEdgeCases(
            NativeDeflater.Inflater nativeInf, MemorySegment nIn, MemorySegment nOut, MemorySegment nAct) throws Exception {
        int[] lengths = {
            0, 1, 2, 3, 4, 5, 15, 16, 17, 18, 31, 32, 63, 64, 127, 128,
            255, 256, 257, 258, 259, 511, 512, 1023, 1024, 1025,
            4095, 4096, 4097, 8191, 8192, 16384,
            32767, 32768, 32769, 65534, 65535, 65536, 65537,
            131071, 131072, 131073, 200000
        };
        Random rng = new Random(0x51A7_E001L);
        for (int level = 0; level <= 9; level++) {
            FastDeflater def = new FastDeflater(level);
            for (int len : lengths) {
                // 1. All zeros
                verifyZlibRoundTrip(def, new byte[len], 0, len, nativeInf, nIn, nOut, nAct);
                // 2. Random incompressible
                byte[] rand = new byte[len];
                rng.nextBytes(rand);
                verifyZlibRoundTrip(def, rand, 0, len, nativeInf, nIn, nOut, nAct);
                // 3. Repeating period matching exact boundary distances
                if (len <= 70000) {
                    byte[] periodic = new byte[len];
                    int period = (len % 5) + 1;
                    for (int i = 0; i < len; i++) periodic[i] = (byte) (i % period);
                    verifyZlibRoundTrip(def, periodic, 0, len, nativeInf, nIn, nOut, nAct);
                }
            }

            // Exact distance boundary tests: matches at distances 1, 2, 3, 4, 255, 256, 257, 32767, 32768, 32769
            for (int dist : new int[]{1, 2, 3, 4, 255, 256, 257, 4096, 32767, 32768, 32769}) {
                byte[] buf = new byte[dist + 300];
                rng.nextBytes(buf);
                int copyLen = Math.min(260, dist);
                System.arraycopy(buf, 0, buf, dist, copyLen);
                verifyZlibRoundTrip(def, buf, 0, buf.length, nativeInf, nIn, nOut, nAct);
            }
        }
    }

    private static void verifySliceGuardsAndOverflow() throws Exception {
        FastDeflater def = new FastDeflater(6);
        Random rng = new Random(0x9988_7766L);
        byte[] raw = new byte[4096];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) ((i < 2048) ? (i & 15) : rng.nextInt());

        // Embed input in larger array with sentinel guard bytes
        byte[] paddedIn = new byte[raw.length + 32];
        Arrays.fill(paddedIn, (byte) 0xAA);
        System.arraycopy(raw, 0, paddedIn, 13, raw.length);

        int maxOut = FastDeflater.maxCompressedSize(raw.length);
        byte[] paddedOut = new byte[maxOut + 32];
        Arrays.fill(paddedOut, (byte) 0x55);
        int written = def.compressZlib(paddedIn, 13, raw.length, paddedOut, 17, maxOut);
        if (written <= 0) throw new AssertionError("Slice compression failed");
        for (int i = 0; i < 17; i++) {
            if (paddedOut[i] != 0x55) throw new AssertionError("Overwrote leading guard byte at " + i);
        }
        for (int i = 17 + written; i < paddedOut.length; i++) {
            if (paddedOut[i] != 0x55) throw new AssertionError("Overwrote trailing guard byte at " + i);
        }

        // Verify short output buffers return -1 cleanly and never corrupt guards or subsequent calls
        for (int shortLen = 0; shortLen < written; shortLen++) {
            byte[] tight = new byte[shortLen + 16];
            Arrays.fill(tight, (byte) 0x5A);
            int res = def.compressZlib(raw, 0, raw.length, tight, 8, shortLen);
            if (res != -1) {
                throw new AssertionError("Expected overflow (-1) for outLen=" + shortLen + " needed=" + written + " got=" + res);
            }
            for (int i = 0; i < 8; i++) {
                if (tight[i] != 0x5A) throw new AssertionError("Short buffer overwrote leading guard");
            }
            for (int i = 8 + shortLen; i < tight.length; i++) {
                if (tight[i] != 0x5A) throw new AssertionError("Short buffer overwrote trailing guard");
            }
        }

        // Immediate recovery after overflow
        verifyZlibRoundTrip(def, raw, 0, raw.length, null, null, null, null);

        // Bounds exceptions on invalid offsets/lengths
        try {
            def.compressZlib(raw, -1, 10, new byte[100], 0, 100);
            throw new AssertionError("Accepted negative inOff");
        } catch (IndexOutOfBoundsException expected) {}
        try {
            def.compressZlib(raw, 0, raw.length + 1, new byte[100], 0, 100);
            throw new AssertionError("Accepted out-of-range inLen");
        } catch (IndexOutOfBoundsException expected) {}
        try {
            def.compressZlib(raw, 0, 10, new byte[100], 95, 10);
            throw new AssertionError("Accepted out-of-range outLen");
        } catch (IndexOutOfBoundsException expected) {}

        // M2: Reject overlapping in/out ranges without mutating input; allow disjoint slices in same array
        byte[] shared = new byte[10000];
        System.arraycopy(raw, 0, shared, 100, raw.length);
        byte[] snap = shared.clone();
        for (int[] pair : new int[][]{{100, 100}, {100, 0}, {100, 4195}, {100, 50}}) {
            int oOff = pair[1];
            int oLen = Math.min(shared.length - oOff, FastDeflater.maxCompressedSize(raw.length));
            try {
                def.compressZlib(shared, pair[0], raw.length, shared, oOff, oLen);
                throw new AssertionError("Accepted overlapping in/out at outOff=" + oOff);
            } catch (IllegalArgumentException expected) {
                if (!Arrays.equals(shared, snap)) {
                    throw new AssertionError("Mutated overlapping buffer before rejecting");
                }
            }
        }
        // Disjoint slice in same backing array must succeed
        int disjointOut = 100 + raw.length;
        int dWritten = def.compressZlib(shared, 100, raw.length, shared, disjointOut, shared.length - disjointOut);
        if (dWritten <= 0) throw new AssertionError("Disjoint slice compression failed");
        byte[] dDec = new byte[raw.length];
        Inflater dInf = new Inflater();
        try {
            dInf.setInput(shared, disjointOut, dWritten);
            int got = dInf.inflate(dDec);
            if (got != raw.length || !dInf.finished() || dInf.getRemaining() != 0 || !Arrays.equals(raw, dDec)) {
                throw new AssertionError("Disjoint slice decode mismatch");
            }
        } finally {
            dInf.end();
        }
        // compressZlibWithHeader with overlapping scratch == in must not corrupt input
        byte[] hdrSnap = shared.clone();
        byte[] hdrOut = def.compressZlibWithHeader(shared, 100, raw.length, 5, shared);
        if (hdrOut == null || !Arrays.equals(shared, hdrSnap)) {
            throw new AssertionError("compressZlibWithHeader corrupted overlapping scratch/input");
        }
        Inflater hInf = new Inflater();
        try {
            hInf.setInput(hdrOut, 5, hdrOut.length - 5);
            int got = hInf.inflate(dDec);
            if (got != raw.length || !hInf.finished() || hInf.getRemaining() != 0 || !Arrays.equals(raw, dDec)) {
                throw new AssertionError("compressZlibWithHeader decode mismatch");
            }
        } finally {
            hInf.end();
        }

        // L2: Integer overflow in headerBytes + maxCompressedSize must throw ArithmeticException, not NegativeArraySizeException
        try {
            def.compressZlibWithHeader(new byte[0], 0, 0, Integer.MAX_VALUE, null);
            throw new AssertionError("Accepted overflowing headerBytes");
        } catch (ArithmeticException expected) {}

        // I3: Exact MAX_INPUT_SIZE (16 MiB) accepted; MAX_INPUT_SIZE + 1 rejected cleanly
        byte[] maxInput = new byte[FastDeflater.MAX_INPUT_SIZE];
        for (int i = 0; i < maxInput.length; i += 4096) maxInput[i] = (byte) (i >>> 12);
        byte[] maxOutBuf = new byte[FastDeflater.maxCompressedSize(maxInput.length)];
        int maxWritten = def.compressZlib(maxInput, 0, maxInput.length, maxOutBuf, 0, maxOutBuf.length);
        if (maxWritten <= 0) throw new AssertionError("Failed on exact 16 MiB input");
        Inflater maxInf = new Inflater();
        try {
            maxInf.setInput(maxOutBuf, 0, maxWritten);
            byte[] chunk = new byte[65536];
            int pos = 0;
            while (!maxInf.finished()) {
                int n = maxInf.inflate(chunk);
                if (n <= 0) throw new AssertionError("Stalled inflating 16 MiB stream");
                if (!Arrays.equals(maxInput, pos, pos + n, chunk, 0, n)) {
                    throw new AssertionError("16 MiB payload mismatch at " + pos);
                }
                pos += n;
            }
            if (pos != maxInput.length || maxInf.getRemaining() != 0) {
                throw new AssertionError("16 MiB length/remaining mismatch");
            }
        } finally {
            maxInf.end();
        }
        byte[] overMax = new byte[FastDeflater.MAX_INPUT_SIZE + 1];
        if (def.compressZlib(overMax, 0, overMax.length, maxOutBuf, 0, maxOutBuf.length) != -1) {
            throw new AssertionError("Accepted MAX_INPUT_SIZE + 1 input");
        }
        try {
            FastDeflater.maxCompressedSize(FastDeflater.MAX_INPUT_SIZE + 1);
            throw new AssertionError("maxCompressedSize accepted MAX_INPUT_SIZE + 1");
        } catch (IllegalArgumentException expected) {}
        try {
            FastDeflater.maxCompressedSize(-1);
            throw new AssertionError("maxCompressedSize accepted -1");
        } catch (IllegalArgumentException expected) {}

        // Out-of-range level clamping
        for (int badLvl : new int[]{Integer.MIN_VALUE, -1, 10, Integer.MAX_VALUE}) {
            FastDeflater clamped = new FastDeflater(badLvl);
            verifyZlibRoundTrip(clamped, raw, 0, raw.length, null, null, null, null);
        }
    }

    private static void verifyEpochWraparound() throws Exception {
        FastDeflater def = new FastDeflater(6);
        Field epochField = FastDeflater.class.getDeclaredField("baseEpoch");
        epochField.setAccessible(true);

        byte[] a = new byte[4096];
        Arrays.fill(a, (byte) 0x41);
        byte[] b = new byte[4096];
        Arrays.fill(b, (byte) 0x42);

        verifyZlibRoundTrip(def, a, 0, a.length, null, null, null, null);
        // Force epoch right at wraparound threshold
        epochField.setInt(def, 0x3EFF_0000);
        verifyZlibRoundTrip(def, b, 0, b.length, null, null, null, null);
        verifyZlibRoundTrip(def, a, 0, a.length, null, null, null, null);
    }

    /**
     * Adversarial DoS resistance tests:
     * 1. 100% 4-byte hash collision payload (every 4-byte aligned window hashes to the exact same bucket).
     * 2. Worst-case 1 MiB all-zeros and repeating-substring payloads.
     * 3. Incompressible CSPRNG expansion bound check.
     */
    private static void verifyAdversarialDos(
            NativeDeflater.Inflater nativeInf, MemorySegment nIn, MemorySegment nOut, MemorySegment nAct) throws Exception {
        // Craft a 128 KiB payload where EVERY 4-byte chunk hashes to bucket 0x1234, yet all words are distinct!
        int size = 128 * 1024;
        byte[] collisionPayload = new byte[size];
        ByteBuffer bb = ByteBuffer.wrap(collisionPayload).order(ByteOrder.LITTLE_ENDIAN);
        int targetBucket = 0x1234 << HASH4_SHIFT;
        for (int i = 0; i < size / 4; i++) {
            // Choose distinct low 17 bits so hash4((v * MULT) >>> 17) == 0x1234 for every single word!
            int desiredProduct = targetBucket | (i & ((1 << HASH4_SHIFT) - 1));
            int word = desiredProduct * HASH4_INV;
            if (((word * HASH4_MULT) >>> HASH4_SHIFT) != 0x1234) {
                throw new AssertionError("Collision construction failed");
            }
            bb.putInt(i * 4, word);
        }

        // Also craft a single-byte-shifted sliding collision with 0x00 prefixes & repeated 3-byte prefixes
        byte[] chainPayload = new byte[size];
        for (int i = 0; i < size; i++) {
            // Repeating 3 bytes followed by varying 4th byte: triggers hash3 + hash4 chains heavily
            chainPayload[i] = (i % 4 == 3) ? (byte) ((i / 4) * 31) : (byte) 0x2A;
        }

        // Random reference of same size
        byte[] randomPayload = new byte[size];
        new SecureRandom().nextBytes(randomPayload);

        // 1 MiB all-zeros & alternating pattern
        byte[] oneMegZeros = new byte[1024 * 1024];
        byte[] oneMegAlt = new byte[1024 * 1024];
        for (int i = 0; i < oneMegAlt.length; i++) oneMegAlt[i] = (byte) ((i & 3) == 0 ? 0x11 : (i & 3));

        FastDeflater def = new FastDeflater(6);
        byte[] out = new byte[FastDeflater.maxCompressedSize(oneMegZeros.length)];

        // Warmup JIT
        for (int w = 0; w < 20; w++) {
            def.compressZlib(collisionPayload, 0, size, out, 0, out.length);
            def.compressZlib(chainPayload, 0, size, out, 0, out.length);
            def.compressZlib(randomPayload, 0, size, out, 0, out.length);
        }

        long tRand = timeNanos(def, randomPayload, out, 10);
        long tColl = timeNanos(def, collisionPayload, out, 10);
        long tChain = timeNanos(def, chainPayload, out, 10);
        long tZeros = timeNanos(def, oneMegZeros, out, 3);
        long tAlt = timeNanos(def, oneMegAlt, out, 3);

        // Verify strict O(n) bounded runtime: adversarial payloads must finish quickly (no quadratic stall)
        double collMs = tColl / 1e6 / 10.0;
        double chainMs = tChain / 1e6 / 10.0;
        double randMs = tRand / 1e6 / 10.0;
        double zerosMs = tZeros / 1e6 / 3.0;
        double altMs = tAlt / 1e6 / 3.0;
        System.out.printf("DoS timings (level 6): 128KiB rand=%.2fms collision=%.2fms chain=%.2fms | 1MiB zeros=%.2fms alt=%.2fms%n",
                randMs, collMs, chainMs, zerosMs, altMs);

        if (collMs > Math.max(250.0, randMs * 8.0) || chainMs > Math.max(250.0, randMs * 8.0) || zerosMs > 500.0 || altMs > 500.0) {
            throw new AssertionError("Adversarial DoS slowdown detected: coll=" + collMs
                    + "ms chain=" + chainMs + "ms zeros=" + zerosMs + "ms alt=" + altMs + "ms");
        }

        // Verify correctness on all adversarial payloads
        verifyZlibRoundTrip(def, collisionPayload, 0, size, nativeInf, nIn, nOut, nAct);
        verifyZlibRoundTrip(def, chainPayload, 0, size, nativeInf, nIn, nOut, nAct);
        verifyZlibRoundTrip(def, randomPayload, 0, size, nativeInf, nIn, nOut, nAct);
        verifyZlibRoundTrip(def, oneMegZeros, 0, oneMegZeros.length, null, null, null, null);
        verifyZlibRoundTrip(def, oneMegAlt, 0, oneMegAlt.length, null, null, null, null);
    }

    private static long timeNanos(FastDeflater def, byte[] input, byte[] out, int iters) {
        long start = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            int n = def.compressZlib(input, 0, input.length, out, 0, out.length);
            if (n <= 0) throw new AssertionError("Compression failed in timing");
        }
        return System.nanoTime() - start;
    }

    private static void verifyFuzz(
            int count, NativeDeflater.Inflater nativeInf,
            MemorySegment nIn, MemorySegment nOut, MemorySegment nAct) throws Exception {
        Random rng = new Random(0xF022_2026L);
        FastDeflater[] defs = new FastDeflater[10];
        for (int i = 0; i <= 9; i++) defs[i] = new FastDeflater(i);

        for (int i = 0; i < count; i++) {
            int level = i % 10;
            int len = switch (rng.nextInt(6)) {
                case 0 -> rng.nextInt(32);
                case 1 -> rng.nextInt(512);
                case 2 -> rng.nextInt(4096);
                case 3 -> rng.nextInt(36000);
                case 4 -> 65500 + rng.nextInt(400);
                default -> rng.nextInt(100000);
            };
            byte[] buf = new byte[len + 16];
            int off = rng.nextInt(16);
            int mode = rng.nextInt(6);
            if (mode == 0) {
                // Random bytes
                for (int j = 0; j < len; j++) buf[off + j] = (byte) rng.nextInt(256);
            } else if (mode == 1) {
                // Small alphabet (highly compressible, exercises dynamic Huffman)
                int alpha = 1 + rng.nextInt(16);
                for (int j = 0; j < len; j++) buf[off + j] = (byte) rng.nextInt(alpha);
            } else if (mode == 2) {
                // Mixed runs + random blocks + back-references (pseudo-NBT)
                int p = 0;
                while (p < len) {
                    int chunk = Math.min(len - p, 1 + rng.nextInt(64));
                    int kind = rng.nextInt(4);
                    if (kind == 0) {
                        Arrays.fill(buf, off + p, off + p + chunk, (byte) rng.nextInt(8));
                    } else if (kind == 1 && p > 0) {
                        int dist = 1 + rng.nextInt(Math.min(p, 32768));
                        for (int k = 0; k < chunk; k++) buf[off + p + k] = buf[off + p + k - dist];
                    } else {
                        for (int k = 0; k < chunk; k++) buf[off + p + k] = (byte) rng.nextInt(256);
                    }
                    p += chunk;
                }
            } else if (mode == 3) {
                // Skewed geometric distribution
                for (int j = 0; j < len; j++) {
                    buf[off + j] = (byte) Integer.numberOfTrailingZeros(rng.nextInt() | 0x8000_0000);
                }
            } else if (mode == 4) {
                // Exact long-distance matches across 32 KiB window boundary
                for (int j = 0; j < len; j++) buf[off + j] = (byte) rng.nextInt(256);
                if (len > 33000) {
                    int span = Math.min(300, len - 32768);
                    System.arraycopy(buf, off, buf, off + 32768, span);
                }
            } else {
                // Text-like ASCII
                for (int j = 0; j < len; j++) buf[off + j] = (byte) (32 + rng.nextInt(95));
            }
            // Cross-check EVERY fuzz iteration (all levels 0..9) against libdeflate when available
            verifyZlibRoundTrip(defs[level], buf, off, len, nativeInf, nIn, nOut, nAct);
        }
    }

    private static void verifyNativeSimdDeflateStress() throws Exception {
        // 1. Fibonacci-skewed frequencies (forces Huffman tree depth > 15 bits -> Kraft clamping!)
        int[] fib = new int[22];
        fib[0] = 1;
        fib[1] = 1;
        for (int i = 2; i < fib.length; i++) fib[i] = fib[i - 1] + fib[i - 2];
        int totalFib = 0;
        for (int f : fib) totalFib += f;
        byte[] fibData = new byte[totalFib];
        int pos = 0;
        for (int sym = 0; sym < fib.length; sym++) {
            Arrays.fill(fibData, pos, pos + fib[sym], (byte) sym);
            pos += fib[sym];
        }
        // Shuffle to prevent RLE from collapsing all frequencies
        Random rng = new Random(0xF1B0L);
        for (int i = fibData.length - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            byte tmp = fibData[i]; fibData[i] = fibData[j]; fibData[j] = tmp;
        }
        for (int lvl = 1; lvl <= 6; lvl++) {
            FastDeflater def = new FastDeflater(lvl);
            verifyZlibRoundTrip(def, fibData, 0, fibData.length, null, null, null, null);
        }

        // 2. Interleaved short (<128B Java path) and long (>=128B native SIMD path) calls on ONE FastDeflater (epoch coherence)
        FastDeflater mixed = new FastDeflater(4);
        byte[] tiny = "short-nbt-payload-under-128-bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] big = new byte[65536];
        for (int i = 0; i < big.length; i++) big[i] = (byte) ((i * 7 + (i >> 6)) & 63);
        for (int iter = 0; iter < 50; iter++) {
            verifyZlibRoundTrip(mixed, tiny, 0, tiny.length, null, null, null, null);
            verifyZlibRoundTrip(mixed, big, 0, big.length, null, null, null, null);
        }

        // 3. Direct PillowNativeSimd.deflateZlib round-trip, overflow (>16B outMax), bounds rejection, and >MAX_CRITICAL_DEFLATE Java fallback
        if (PillowNativeSimd.isAvailable()) {
            int[] b4 = new int[1 << 15];
            int[] h3 = new int[1 << 14];
            int[] tok = new int[65537];
            int[] ep = {32769};
            // Direct positive round-trip across levels 1..6 (null h3 for levels 1..2, non-null for 3..6)
            for (int lvl = 1; lvl <= 6; lvl++) {
                byte[] out = new byte[FastDeflater.maxCompressedSize(big.length)];
                int[] useH3 = lvl >= 3 ? h3 : null;
                int written = PillowNativeSimd.deflateZlib(big, 0, big.length, out, 0, out.length, lvl, b4, useH3, tok, ep);
                if (written < 6 || written > out.length) {
                    throw new AssertionError("Direct PillowNativeSimd.deflateZlib failed at level " + lvl + ": written=" + written);
                }
                int cmf = out[0] & 0xFF;
                int flg = out[1] & 0xFF;
                if ((cmf & 0x0F) != 8 || ((cmf << 8) | flg) % 31 != 0) {
                    throw new AssertionError("Direct native zlib header invalid at level " + lvl);
                }
                byte[] decoded = new byte[big.length + 1];
                Inflater inf = new Inflater();
                try {
                    inf.setInput(out, 0, written);
                    int got = inf.inflate(decoded, 0, decoded.length);
                    if (got != big.length || !inf.finished() || inf.getRemaining() != 0 || !Arrays.equals(big, 0, big.length, decoded, 0, big.length)) {
                        throw new AssertionError("Direct native deflateZlib round-trip mismatch at level " + lvl);
                    }
                } finally {
                    inf.end();
                }
            }
            // Tight outMax BOTH below and above the 16-byte entry guard (exercises bitwriter & stored-block overflow paths)
            byte[] rnd = new byte[4096];
            rng.nextBytes(rnd);
            for (int tightMax : new int[]{12, 64, 512, 4096}) {
                byte[] tightOut = new byte[tightMax];
                int res = PillowNativeSimd.deflateZlib(rnd, 0, rnd.length, tightOut, 0, tightOut.length, 4, b4, h3, tok, ep);
                if (res != -1) {
                    throw new AssertionError("Expected -1 on insufficient outMax=" + tightMax + ", got " + res);
                }
            }
            // Invalid scratch sizes, null h3 at level >= 3, & >MAX_CRITICAL_DEFLATE rejected cleanly (-1) before crossing FFM
            if (PillowNativeSimd.deflateZlib(rnd, 0, rnd.length, new byte[4120], 0, 4120, 4, new int[16], h3, tok, ep) != -1) {
                throw new AssertionError("Expected -1 for short bucket4 scratch");
            }
            if (PillowNativeSimd.deflateZlib(rnd, 0, rnd.length, new byte[4120], 0, 4120, 4, b4, null, tok, ep) != -1) {
                throw new AssertionError("Expected -1 for null h3 at level 4");
            }
            byte[] huge = new byte[PillowNativeSimd.MAX_CRITICAL_DEFLATE + 32768];
            for (int i = 0; i < huge.length; i++) huge[i] = (byte) ((i * 13 + (i >> 7)) & 127);
            if (PillowNativeSimd.deflateZlib(huge, 0, huge.length, new byte[FastDeflater.maxCompressedSize(huge.length)], 0,
                    FastDeflater.maxCompressedSize(huge.length), 4, b4, h3, tok, ep) != -1) {
                throw new AssertionError("Expected -1 for inLen > MAX_CRITICAL_DEFLATE");
            }
            // >MAX_CRITICAL_DEFLATE (160 KiB) must cleanly take pure-Java path in FastDeflater
            verifyZlibRoundTrip(new FastDeflater(4), huge, 0, huge.length, null, null, null, null);
        }
    }

    private static void verifyConcurrency() throws Exception {
        IdleScratch<FastDeflater> scratch = new IdleScratch<>(() -> new FastDeflater(6), 1);
        AtomicBoolean stopSweeper = new AtomicBoolean(false);
        Thread sweeper = new Thread(() -> {
            while (!stopSweeper.get()) {
                IdleScratch.sweep();
                Thread.yield();
            }
        });
        sweeper.setDaemon(true);
        sweeper.start();

        int threads = 16;
        int perThread = 500;
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var futures = new ArrayList<Future<Void>>();
            for (int t = 0; t < threads; t++) {
                int tid = t;
                futures.add(pool.submit(() -> {
                    Random rng = new Random(0x1000L + tid);
                    for (int i = 0; i < perThread; i++) {
                        int len = 64 + rng.nextInt(24576);
                        byte[] data = new byte[len];
                        if ((i & 1) == 0) {
                            for (int j = 0; j < len; j++) data[j] = (byte) ((j + tid) & 31);
                        } else {
                            rng.nextBytes(data);
                        }
                        verifyZlibRoundTrip(scratch.get(), data, 0, len, null, null, null, null);
                    }
                    return null;
                }));
            }
            for (var f : futures) f.get();
        } finally {
            stopSweeper.set(true);
            sweeper.join(2000);
        }
    }
}
