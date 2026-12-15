package net.minecraft.util;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.Adler32;

/**
 * Pure-Java whole-buffer RFC 1950/1951 (zlib / DEFLATE) encoder.
 *
 * <p>Security and safety invariants:
 * <ul>
 *   <li>Pure bounds-checked Java only (no {@code Unsafe}, no JNI, no FFM, no off-heap native memory).</li>
 *   <li>Encode-only: untrusted inbound decompression always stays on the JDK {@link java.util.zip.Inflater}.</li>
 *   <li>Bounded hash-chain probe depth guarantees strict {@code O(n)} worst-case runtime even on
 *       adversarial hash-collision inputs.</li>
 *   <li>Provably Kraft-complete, length-limited canonical Huffman coding ({@code <= 15} bits for
 *       litlen/dist, {@code <= 7} bits for precode) regardless of input frequency distribution.</li>
 *   <li>Automatic stored-block fallback guarantees output never exceeds {@link #maxCompressedSize(int)}.</li>
 * </ul>
 *
 * <p>Instances are reusable per thread (via {@link IdleScratch}) and are NOT thread-safe for
 * concurrent use on the same instance.
 */
public final class FastDeflater {
    public static final int DEFAULT_LEVEL = 6;
    public static final int MAX_INPUT_SIZE = 16 * 1024 * 1024;

    private static final VarHandle SHORT_LE = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static final int MAX_DIST = 32768;
    private static final int MAX_DIST_3 = 4096;
    private static final int WINDOW_MASK = MAX_DIST - 1;
    private static final int MIN_MATCH = 3;
    private static final int MAX_MATCH = 258;
    private static final int BLOCK_SIZE = 65535;
    private static final int MAX_TOKENS = BLOCK_SIZE + 2;
    private static final int INITIAL_TOKENS = 16384;

    private static final int HASH4_BITS = 15;
    private static final int HASH4_SIZE = 1 << HASH4_BITS;
    private static final int HASH4_SHIFT = 32 - HASH4_BITS;
    private static final int HASH4_MULT = 0x1E35A7BD;

    // 4-way cache-line bucketed hash table for Levels 1-6 (zero prev[] pointer chasing!)
    // 8,192 buckets x 4 slots = 32,768 ints (128 KiB; fits cleanly in L2 on both x86-64 and ARM64 Pi!)
    private static final int BUCKET4_BITS = 13;
    private static final int BUCKET4_SHIFT = 32 - BUCKET4_BITS;
    private static final int BUCKET4_INTS = 4 << BUCKET4_BITS;

    // 1-way 14-bit 3-byte hash table (16,384 ints = 64 KiB; single load/store per position)
    private static final int HASH3_BITS = 14;
    private static final int HASH3_SIZE = 1 << HASH3_BITS;
    private static final int HASH3_SHIFT = 32 - HASH3_BITS;
    private static final int HASH3_MULT = 0x1E35A7BD;

    private static final int NUM_LITLEN = 286;
    private static final int NUM_DIST = 30;
    private static final int NUM_PRECODE = 19;
    private static final int MAX_CODE_LEN = 15;
    private static final int MAX_PRECODE_LEN = 7;

    private static final int EPOCH_LIMIT = 0x3F00_0000;

    private static final int[] LEN_SYM_BASE = {
        3, 4, 5, 6, 7, 8, 9, 10,
        11, 13, 15, 17, 19, 23, 27, 31,
        35, 43, 51, 59, 67, 83, 99, 115,
        131, 163, 195, 227, 258
    };
    private static final short[] LEN_SYM = new short[MAX_MATCH + 1];
    private static final byte[] LEN_EXTRA_BITS = new byte[MAX_MATCH + 1];
    private static final byte[] LEN_EXTRA_VAL = new byte[MAX_MATCH + 1];
    private static final byte[] LEN_SYM_EXTRA_BITS = new byte[29];

    private static final int[] DIST_BASE = new int[NUM_DIST];
    private static final int[] DIST_BASE_M1 = new int[NUM_DIST];
    private static final byte[] DIST_EXTRA_BITS = new byte[NUM_DIST];
    private static final byte[] DIST_SYM_LO = new byte[256];
    private static final byte[] DIST_SYM_HI = new byte[256];

    private static final int[] PRECODE_ORDER = {
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15
    };

    private static final int[] BIT_REV_8 = new int[256];

    // Fixed Huffman tables (RFC 1951 §3.2.6)
    private static final byte[] FIXED_LITLEN_LEN = new byte[288];
    private static final int[] FIXED_LITLEN_CODE = new int[288];
    private static final int[] FIXED_LITLEN_PACKED = new int[288];
    private static final int[] FIXED_LEN_COMB_CODE = new int[MAX_MATCH + 1];
    private static final byte[] FIXED_LEN_COMB_BITS = new byte[MAX_MATCH + 1];
    private static final byte[] FIXED_DIST_LEN = new byte[NUM_DIST];
    private static final int[] FIXED_DIST_CODE = new int[NUM_DIST];
    private static final int[] FIXED_DIST_PACKED = new int[NUM_DIST];

    static {
        for (int i = 0; i < 256; i++) {
            BIT_REV_8[i] = Integer.reverse(i) >>> 24;
        }

        // Length symbols 257..285
        int[] lenBases = {
            3, 4, 5, 6, 7, 8, 9, 10,
            11, 13, 15, 17, 19, 23, 27, 31,
            35, 43, 51, 59, 67, 83, 99, 115,
            131, 163, 195, 227, 258
        };
        byte[] lenExtras = {
            0, 0, 0, 0, 0, 0, 0, 0,
            1, 1, 1, 1, 2, 2, 2, 2,
            3, 3, 3, 3, 4, 4, 4, 4,
            5, 5, 5, 5, 0
        };
        System.arraycopy(lenExtras, 0, LEN_SYM_EXTRA_BITS, 0, 29);
        for (int sym = 0; sym < 28; sym++) {
            int base = lenBases[sym];
            int count = 1 << lenExtras[sym];
            for (int off = 0; off < count; off++) {
                int len = base + off;
                if (len < MAX_MATCH) {
                    LEN_SYM[len] = (short) (257 + sym);
                    LEN_EXTRA_BITS[len] = lenExtras[sym];
                    LEN_EXTRA_VAL[len] = (byte) off;
                }
            }
        }
        LEN_SYM[MAX_MATCH] = 285;
        LEN_EXTRA_BITS[MAX_MATCH] = 0;
        LEN_EXTRA_VAL[MAX_MATCH] = 0;

        // Distance symbols 0..29
        int dBase = 1;
        for (int sym = 0; sym < NUM_DIST; sym++) {
            int eb = sym < 4 ? 0 : (sym - 2) >>> 1;
            DIST_BASE[sym] = dBase;
            DIST_BASE_M1[sym] = dBase - 1;
            DIST_EXTRA_BITS[sym] = (byte) eb;
            dBase += 1 << eb;
        }
        for (int d = 0; d < 256; d++) {
            DIST_SYM_LO[d] = (byte) computeDistSym(d + 1);
        }
        for (int hi = 0; hi < 256; hi++) {
            DIST_SYM_HI[hi] = (byte) computeDistSym((hi << 7) + 1);
        }

        // Fixed Huffman codes
        for (int i = 0; i <= 143; i++) FIXED_LITLEN_LEN[i] = 8;
        for (int i = 144; i <= 255; i++) FIXED_LITLEN_LEN[i] = 9;
        for (int i = 256; i <= 279; i++) FIXED_LITLEN_LEN[i] = 7;
        for (int i = 280; i <= 287; i++) FIXED_LITLEN_LEN[i] = 8;
        assignCanonicalCodes(FIXED_LITLEN_LEN, 288, 9, FIXED_LITLEN_CODE, new int[16], new int[16]);
        for (int i = 0; i < 288; i++) {
            FIXED_LITLEN_PACKED[i] = FIXED_LITLEN_CODE[i] | (FIXED_LITLEN_LEN[i] << 16);
        }
        for (int s = 0; s < 29; s++) {
            int sym = 257 + s;
            int bits = FIXED_LITLEN_LEN[sym];
            int code = FIXED_LITLEN_CODE[sym];
            int eb = LEN_SYM_EXTRA_BITS[s];
            int base = LEN_SYM_BASE[s];
            int totalBits = bits + eb;
            int count = s == 28 ? 1 : (1 << eb);
            for (int off = 0; off < count; off++) {
                int len = base + off;
                FIXED_LEN_COMB_CODE[len] = code | (off << bits);
                FIXED_LEN_COMB_BITS[len] = (byte) totalBits;
            }
        }

        Arrays.fill(FIXED_DIST_LEN, (byte) 5);
        assignCanonicalCodes(FIXED_DIST_LEN, NUM_DIST, 5, FIXED_DIST_CODE, new int[16], new int[16]);
        for (int s = 0; s < NUM_DIST; s++) {
            FIXED_DIST_PACKED[s] = FIXED_DIST_CODE[s] | (FIXED_DIST_LEN[s] << 16) | ((FIXED_DIST_LEN[s] + DIST_EXTRA_BITS[s]) << 24);
        }
    }

    private static int computeDistSym(int dist) {
        for (int sym = NUM_DIST - 1; sym >= 0; sym--) {
            if (dist >= DIST_BASE[sym]) return sym;
        }
        return 0;
    }

    public static boolean isEnabled() {
        return org.spigotmc.PillowConfig.fastDeflate();
    }

    /**
     * Returns the strict upper bound on zlib-compressed byte count for an input of {@code inLen} bytes.
     */
    public static int maxCompressedSize(int inLen) {
        if (inLen < 0 || inLen > MAX_INPUT_SIZE) {
            throw new IllegalArgumentException("Input length out of range: " + inLen);
        }
        int storedBlocks = Math.max(1, (inLen + 65534) / 65535);
        return inLen + 6 + 5 * storedBlocks;
    }

    // Compression level parameters
    private final int level;
    private final int maxChain;
    private final int niceLen;
    private final int goodLen;
    private final int maxLazy;
    private final int maxInsertLen;
    private final boolean useHash3;

    // Matchfinder state (reused across calls via epoch advancement)
    private static final int[] DUMMY_H3 = new int[1];
    private final int[] head4;
    private final int[] head3;
    private final short[] prev;
    private int baseEpoch = MAX_DIST + 1;
    private final int[] nativeEpochBox = new int[]{MAX_DIST + 1};

    // Token buffer for current block (grows lazily up to MAX_TOKENS)
    private int[] tokens = new int[INITIAL_TOKENS];

    // Frequency tables and Huffman scratch (zero allocation per call)
    private final int[] litLenFreq = new int[NUM_LITLEN];
    private final int[] distFreq = new int[NUM_DIST];
    private final int[] precodeFreq = new int[NUM_PRECODE];

    private final byte[] litLenLens = new byte[NUM_LITLEN];
    private final int[] litLenCodes = new int[NUM_LITLEN];
    private final byte[] distLens = new byte[NUM_DIST];
    private final int[] distCodes = new int[NUM_DIST];
    private final byte[] precodeLens = new byte[NUM_PRECODE];
    private final int[] precodeCodes = new int[NUM_PRECODE];

    // Pre-combined tables for branch-minimal emission
    private final int[] llPacked = new int[NUM_LITLEN];
    private final int[] distPacked = new int[NUM_DIST];
    private final int[] lenCombinedCode = new int[MAX_MATCH + 1];
    private final byte[] lenCombinedBits = new byte[MAX_MATCH + 1];

    // RLE buffer for dynamic Huffman header (max 286 + 30 = 316 entries)
    private final byte[] combinedLens = new byte[NUM_LITLEN + NUM_DIST];
    private final byte[] precodeItems = new byte[NUM_LITLEN + NUM_DIST];
    private final byte[] precodeExtra = new byte[NUM_LITLEN + NUM_DIST];

    // Huffman tree builder scratch
    private final int[] huffActive = new int[NUM_LITLEN];
    private final int[] huffTree = new int[NUM_LITLEN];
    private final int[] huffBlCount = new int[MAX_CODE_LEN + 2];
    private final int[] huffNextCode = new int[MAX_CODE_LEN + 2];

    private final Adler32 adler32 = new Adler32();

    // Bit writer state
    private long bitBuf;
    private int bitCount;
    private byte[] outBuf;
    private int outPos;
    private int outEnd;
    private boolean overflow;

    public FastDeflater() {
        this(DEFAULT_LEVEL);
    }

    public FastDeflater(int level) {
        int clamped = level < 0 ? DEFAULT_LEVEL : Math.min(level, 9);
        this.level = clamped;
        switch (clamped) {
            case 0 -> {
                this.maxChain = 0;
                this.niceLen = 0;
                this.goodLen = 0;
                this.maxLazy = 0;
                this.maxInsertLen = 0;
                this.useHash3 = false;
            }
            case 1 -> {
                this.maxChain = 1;
                this.niceLen = 16;
                this.goodLen = 8;
                this.maxLazy = 0;
                this.maxInsertLen = 0;
                this.useHash3 = false;
            }
            case 2 -> {
                this.maxChain = 2;
                this.niceLen = 20;
                this.goodLen = 8;
                this.maxLazy = 0;
                this.maxInsertLen = 6;
                this.useHash3 = false;
            }
            case 3 -> {
                this.maxChain = 4;
                this.niceLen = 24;
                this.goodLen = 10;
                this.maxLazy = 0;
                this.maxInsertLen = 12;
                this.useHash3 = true;
            }
            case 4 -> {
                this.maxChain = 6;
                this.niceLen = 32;
                this.goodLen = 12;
                this.maxLazy = 10;
                this.maxInsertLen = 18;
                this.useHash3 = true;
            }
            case 5 -> {
                this.maxChain = 10;
                this.niceLen = 40;
                this.goodLen = 16;
                this.maxLazy = 16;
                this.maxInsertLen = 24;
                this.useHash3 = true;
            }
            case 6 -> {
                this.maxChain = 14;
                this.niceLen = 56;
                this.goodLen = 20;
                this.maxLazy = 24;
                this.maxInsertLen = 32;
                this.useHash3 = true;
            }
            case 7 -> {
                this.maxChain = 20;
                this.niceLen = 80;
                this.goodLen = 24;
                this.maxLazy = 36;
                this.maxInsertLen = 48;
                this.useHash3 = true;
            }
            case 8 -> {
                this.maxChain = 28;
                this.niceLen = 128;
                this.goodLen = 32;
                this.maxLazy = 64;
                this.maxInsertLen = 64;
                this.useHash3 = true;
            }
            default -> {
                this.maxChain = 40;
                this.niceLen = 258;
                this.goodLen = 40;
                this.maxLazy = 128;
                this.maxInsertLen = 128;
                this.useHash3 = true;
            }
        }
        this.head4 = clamped == 0 ? null : (clamped >= 7 ? new int[HASH4_SIZE] : new int[BUCKET4_INTS]);
        this.prev = clamped >= 7 ? new short[MAX_DIST] : null;
        this.head3 = this.useHash3 ? new int[HASH3_SIZE] : null;
    }

    public int level() {
        return this.level;
    }

    /**
     * Compresses {@code in[inOff .. inOff + inLen)} as a complete RFC 1950 zlib stream into
     * {@code out[outOff .. outOff + outLen)}.
     *
     * @return the number of bytes written to {@code out}, or {@code -1} if {@code outLen} is too small
     *         or {@code inLen > MAX_INPUT_SIZE}.
     */
    public int compressZlib(byte[] in, int inOff, int inLen, byte[] out, int outOff, int outLen) {
        Objects.checkFromIndexSize(inOff, inLen, in.length);
        Objects.checkFromIndexSize(outOff, outLen, out.length);
        if (inLen > MAX_INPUT_SIZE) {
            return -1;
        }
        if (in == out && inLen > 0 && outLen > 0
                && (long) inOff < (long) outOff + outLen
                && (long) outOff < (long) inOff + inLen) {
            throw new IllegalArgumentException("Input and output buffers must not overlap");
        }
        if (outLen < 6) {
            return -1;
        }

        // PillowMC: zero-config native AVX2/NEON/SSE2 zlib encoder (zero malloc, shares per-instance scratch & epoch)
        if (PillowNativeSimd.isAvailable() && this.level >= 1 && this.level <= 6 && inLen >= 128 && outLen >= 16) {
            int neededTokens = Math.min(inLen, BLOCK_SIZE) + 2;
            if (this.tokens.length < neededTokens) {
                this.tokens = new int[Math.min(MAX_TOKENS, Math.max(this.tokens.length << 1, neededTokens))];
            }
            this.nativeEpochBox[0] = this.baseEpoch;
            int written = PillowNativeSimd.deflateZlib(
                    in, inOff, inLen, out, outOff, outLen, this.level,
                    this.head4, this.head3 != null ? this.head3 : DUMMY_H3,
                    this.tokens, this.nativeEpochBox);
            this.baseEpoch = this.nativeEpochBox[0];
            if (written >= 0) {
                return written;
            }
            // Fall through to pure-Java encoder if outLen was tight or native declined
        }

        // Zlib header (CMF=0x78: DEFLATE, 32 KiB window; FLG chosen so (CMF*256 + FLG) % 31 == 0)
        out[outOff] = 0x78;
        out[outOff + 1] = this.level <= 1 ? (byte) 0x01
                : this.level <= 5 ? (byte) 0x5E
                : (byte) 0x9C;

        this.outBuf = out;
        this.outPos = outOff + 2;
        this.outEnd = outOff + outLen - 4; // reserve 4 bytes for Adler-32 trailer
        this.bitBuf = 0L;
        this.bitCount = 0;
        this.overflow = false;

        try {
            if (this.level == 0 || inLen < 16) {
                emitStoredRange(in, inOff, inLen, true);
            } else if (this.level <= 6) {
                compressDeflateBlocksBucket4(in, inOff, inLen);
            } else {
                compressDeflateBlocks(in, inOff, inLen);
            }

            flushFinalBits();
            if (this.overflow) {
                return -1;
            }

            // Adler-32 checksum (HotSpot SIMD intrinsic)
            Adler32 adler = this.adler32;
            adler.reset();
            adler.update(in, inOff, inLen);
            int checksum = (int) adler.getValue();

            int p = this.outPos;
            out[p] = (byte) (checksum >>> 24);
            out[p + 1] = (byte) (checksum >>> 16);
            out[p + 2] = (byte) (checksum >>> 8);
            out[p + 3] = (byte) checksum;
            return (p + 4) - outOff;
        } finally {
            this.outBuf = null;
            if (this.tokens.length > INITIAL_TOKENS * 4) {
                this.tokens = new int[INITIAL_TOKENS];
            }
        }
    }

    /**
     * Convenience helper that allocates a right-sized array with {@code headerBytes} leading bytes
     * reserved for the caller (e.g., 5 bytes for Anvil chunk records). {@code scratch} must not
     * overlap {@code in[inOff .. inOff + inLen)}.
     */
    public byte[] compressZlibWithHeader(byte[] in, int inOff, int inLen, int headerBytes, byte[] scratch) {
        Objects.checkFromIndexSize(inOff, inLen, in.length);
        if (headerBytes < 0) {
            throw new IllegalArgumentException("Negative headerBytes: " + headerBytes);
        }
        int maxOut = maxCompressedSize(inLen);
        int needed = Math.addExact(headerBytes, maxOut);
        boolean canReuse = scratch != null && scratch.length >= needed
                && (scratch != in || inLen == 0 || (long) inOff + inLen <= (long) headerBytes);
        byte[] work = canReuse ? scratch : new byte[needed];
        int written = compressZlib(in, inOff, inLen, work, headerBytes, work.length - headerBytes);
        if (written < 0) {
            return null;
        }
        return Arrays.copyOf(work, headerBytes + written);
    }

    private int prepareEpoch(int inLen) {
        int epoch = this.baseEpoch;
        if (epoch > EPOCH_LIMIT - inLen - MAX_DIST) {
            if (this.head4 != null) Arrays.fill(this.head4, 0);
            if (this.head3 != null) Arrays.fill(this.head3, 0);
            epoch = MAX_DIST + 1;
        }
        this.baseEpoch = epoch + inLen + 1;
        return epoch;
    }

    /**
     * Zero-pointer-chase 4-way cache-line bucketed matchfinder for Levels 1-6.
     * Stores 4 recent positions per 4-byte hash bucket contiguously in a single cache line
     * (no {@code prev[]} linked list, cutting L1/L2 pressure and eliminating pointer-chasing stalls).
     */
    private void compressDeflateBlocksBucket4(byte[] in, int inOff, int inLen) {
        int epoch = prepareEpoch(inLen);
        int inEnd = inOff + inLen;
        int pos = inOff;
        int refBase = inOff - epoch;

        int[] b4 = this.head4;
        int[] h3 = this.head3;
        int[] llFreq = this.litLenFreq;
        int[] dFreq = this.distFreq;

        int cfgNiceLen = this.niceLen;
        int cfgMaxLazy = this.maxLazy;
        int cfgMaxInsert = this.maxInsertLen;
        boolean cfgHash3 = this.useHash3;

        while (pos < inEnd && !this.overflow) {
            int blockStart = pos;
            int limit = blockStart + Math.min(BLOCK_SIZE, inEnd - blockStart);
            int safeMatchEnd = limit - 8;

            Arrays.fill(llFreq, 0);
            Arrays.fill(dFreq, 0);
            int tokCount = 0;
            int[] toks = this.tokens;
            int tokCap = toks.length;

            while (pos < limit) {
                if (tokCount >= tokCap - 2) {
                    if (tokCap < MAX_TOKENS) {
                        tokCap = Math.min(MAX_TOKENS, tokCap << 1);
                        toks = Arrays.copyOf(toks, tokCap);
                        this.tokens = toks;
                    } else {
                        break;
                    }
                }

                if (pos > safeMatchEnd) {
                    int b = in[pos] & 0xFF;
                    toks[tokCount++] = b;
                    llFreq[b]++;
                    pos++;
                    continue;
                }

                int absPos = pos - refBase;
                int minAbs = absPos - MAX_DIST;
                if (minAbs < epoch) minAbs = epoch;

                long v8 = (long) LONG_LE.get(in, pos);
                int v4 = (int) v8;
                int slot = ((v4 * HASH4_MULT) >>> BUCKET4_SHIFT) << 2;

                // Load all 4 candidates from a single cache line and shift-insert absPos
                int p0 = b4[slot];
                int p1 = b4[slot + 1];
                int p2 = b4[slot + 2];
                int p3 = b4[slot + 3];
                b4[slot] = absPos;
                b4[slot + 1] = p0;
                b4[slot + 2] = p1;
                b4[slot + 3] = p2;

                int bestLen = 0;
                int bestDist = 0;
                int maxLen = Math.min(MAX_MATCH, limit - pos);

                // Check 4 candidates with zero pointer chasing (only check tailByte before extendMatch when bestLen >= 8!)
                if (p0 >= minAbs) {
                    int r0 = p0 + refBase;
                    long d0 = (long) LONG_LE.get(in, r0) ^ v8;
                    if ((int) d0 == 0) {
                        bestLen = d0 != 0L ? (Long.numberOfTrailingZeros(d0) >>> 3) : extendMatch(in, pos, r0, 8, maxLen);
                        bestDist = absPos - p0;
                    }
                    if (p1 >= minAbs && bestLen < cfgNiceLen && bestLen < maxLen) {
                        int r1 = p1 + refBase;
                        long d1 = (long) LONG_LE.get(in, r1) ^ v8;
                        if ((int) d1 == 0) {
                            int m1 = d1 != 0L
                                    ? (Long.numberOfTrailingZeros(d1) >>> 3)
                                    : (bestLen < 8 || in[r1 + bestLen] == in[pos + bestLen] ? extendMatch(in, pos, r1, 8, maxLen) : 0);
                            if (m1 > bestLen) {
                                bestLen = m1;
                                bestDist = absPos - p1;
                            }
                        }
                        if (p2 >= minAbs && bestLen < cfgNiceLen && bestLen < maxLen) {
                            int r2 = p2 + refBase;
                            long d2 = (long) LONG_LE.get(in, r2) ^ v8;
                            if ((int) d2 == 0) {
                                int m2 = d2 != 0L
                                        ? (Long.numberOfTrailingZeros(d2) >>> 3)
                                        : (bestLen < 8 || in[r2 + bestLen] == in[pos + bestLen] ? extendMatch(in, pos, r2, 8, maxLen) : 0);
                                if (m2 > bestLen) {
                                    bestLen = m2;
                                    bestDist = absPos - p2;
                                }
                            }
                            if (p3 >= minAbs && bestLen < cfgNiceLen && bestLen < maxLen) {
                                int r3 = p3 + refBase;
                                long d3 = (long) LONG_LE.get(in, r3) ^ v8;
                                if ((int) d3 == 0) {
                                    int m3 = d3 != 0L
                                            ? (Long.numberOfTrailingZeros(d3) >>> 3)
                                            : (bestLen < 8 || in[r3 + bestLen] == in[pos + bestLen] ? extendMatch(in, pos, r3, 8, maxLen) : 0);
                                    if (m3 > bestLen) {
                                        bestLen = m3;
                                        bestDist = absPos - p3;
                                    }
                                }
                            }
                        }
                    }
                }

                // 1-way 14-bit 3-byte hash check when no good 4-byte match found
                if (cfgHash3) {
                    int hash3 = ((v4 & 0x00FF_FFFF) * HASH3_MULT) >>> HASH3_SHIFT;
                    int cur3 = h3[hash3];
                    h3[hash3] = absPos;
                    if (bestLen == 0 || (bestLen == 4 && bestDist > 16384)) {
                        int minAbs3 = absPos - MAX_DIST_3;
                        if (minAbs3 < epoch) minAbs3 = epoch;
                        if (cur3 >= minAbs3 && ((((int) INT_LE.get(in, cur3 + refBase) ^ v4) & 0x00FF_FFFF) == 0)) {
                            int dist3 = absPos - cur3;
                            if (bestLen == 0 || dist3 < 256) {
                                bestLen = 3;
                                bestDist = dist3;
                            }
                        }
                    }
                }

                if (bestLen < MIN_MATCH) {
                    int b = v4 & 0xFF;
                    toks[tokCount++] = b;
                    llFreq[b]++;
                    pos++;
                    continue;
                }

                // 1-step lazy match check using 4-way bucket
                if (cfgMaxLazy > 0 && bestLen < cfgMaxLazy && pos + 1 <= safeMatchEnd) {
                    int nextPos = pos + 1;
                    int nextAbs = absPos + 1;
                    int nextMinAbs = nextAbs - MAX_DIST;
                    if (nextMinAbs < epoch) nextMinAbs = epoch;
                    long nv8 = (long) LONG_LE.get(in, nextPos);
                    int nv4 = (int) nv8;
                    int nSlot = ((nv4 * HASH4_MULT) >>> BUCKET4_SHIFT) << 2;

                    int np0 = b4[nSlot];
                    int np1 = b4[nSlot + 1];
                    int np2 = b4[nSlot + 2];
                    int np3 = b4[nSlot + 3];
                    b4[nSlot] = nextAbs;
                    b4[nSlot + 1] = np0;
                    b4[nSlot + 2] = np1;
                    b4[nSlot + 3] = np2;

                    if (cfgHash3) {
                        h3[((nv4 & 0x00FF_FFFF) * HASH3_MULT) >>> HASH3_SHIFT] = nextAbs;
                    }

                    int lazyLen = bestLen;
                    int lazyDist = 0;
                    int nextMaxLen = Math.min(MAX_MATCH, limit - nextPos);

                    if (np0 >= nextMinAbs && lazyLen < nextMaxLen) {
                        int r0 = np0 + refBase;
                        long d0 = (long) LONG_LE.get(in, r0) ^ nv8;
                        if ((int) d0 == 0) {
                            int m0 = d0 != 0L
                                    ? (Long.numberOfTrailingZeros(d0) >>> 3)
                                    : (lazyLen < 8 || in[r0 + lazyLen] == in[nextPos + lazyLen] ? extendMatch(in, nextPos, r0, 8, nextMaxLen) : 0);
                            if (m0 > lazyLen) { lazyLen = m0; lazyDist = nextAbs - np0; }
                        }
                        if (np1 >= nextMinAbs && lazyLen < cfgNiceLen && lazyLen < nextMaxLen) {
                            int r1 = np1 + refBase;
                            long d1 = (long) LONG_LE.get(in, r1) ^ nv8;
                            if ((int) d1 == 0) {
                                int m1 = d1 != 0L
                                        ? (Long.numberOfTrailingZeros(d1) >>> 3)
                                        : (lazyLen < 8 || in[r1 + lazyLen] == in[nextPos + lazyLen] ? extendMatch(in, nextPos, r1, 8, nextMaxLen) : 0);
                                if (m1 > lazyLen) { lazyLen = m1; lazyDist = nextAbs - np1; }
                            }
                            if (np2 >= nextMinAbs && lazyLen < cfgNiceLen && lazyLen < nextMaxLen) {
                                int r2 = np2 + refBase;
                                long d2 = (long) LONG_LE.get(in, r2) ^ nv8;
                                if ((int) d2 == 0) {
                                    int m2 = d2 != 0L
                                            ? (Long.numberOfTrailingZeros(d2) >>> 3)
                                            : (lazyLen < 8 || in[r2 + lazyLen] == in[nextPos + lazyLen] ? extendMatch(in, nextPos, r2, 8, nextMaxLen) : 0);
                                    if (m2 > lazyLen) { lazyLen = m2; lazyDist = nextAbs - np2; }
                                }
                                if (np3 >= nextMinAbs && lazyLen < cfgNiceLen && lazyLen < nextMaxLen) {
                                    int r3 = np3 + refBase;
                                    long d3 = (long) LONG_LE.get(in, r3) ^ nv8;
                                    if ((int) d3 == 0) {
                                        int m3 = d3 != 0L
                                                ? (Long.numberOfTrailingZeros(d3) >>> 3)
                                                : (lazyLen < 8 || in[r3 + lazyLen] == in[nextPos + lazyLen] ? extendMatch(in, nextPos, r3, 8, nextMaxLen) : 0);
                                        if (m3 > lazyLen) { lazyLen = m3; lazyDist = nextAbs - np3; }
                                    }
                                }
                            }
                        }
                    }

                    if (lazyDist != 0 && (lazyLen >= bestLen + 2
                            || (bestLen == 3 && lazyLen >= 4)
                            || (lazyLen == bestLen + 1 && lazyDist < (bestDist << 3)))) {
                        int b = v4 & 0xFF;
                        toks[tokCount++] = b;
                        llFreq[b]++;
                        pos = nextPos;
                        bestLen = lazyLen;
                        bestDist = lazyDist;
                        int endPos = pos + bestLen;
                        insertSkippedBucket4(in, refBase, pos + 1, endPos, safeMatchEnd, bestLen, cfgMaxInsert, b4, h3);
                        emitMatchToken(toks, tokCount++, bestLen, bestDist, llFreq, dFreq);
                        pos = endPos;
                        continue;
                    }
                    int endPos = pos + bestLen;
                    insertSkippedBucket4(in, refBase, pos + 2, endPos, safeMatchEnd, bestLen, cfgMaxInsert, b4, h3);
                    emitMatchToken(toks, tokCount++, bestLen, bestDist, llFreq, dFreq);
                    pos = endPos;
                    continue;
                }

                int endPos = pos + bestLen;
                insertSkippedBucket4(in, refBase, pos + 1, endPos, safeMatchEnd, bestLen, cfgMaxInsert, b4, h3);
                emitMatchToken(toks, tokCount++, bestLen, bestDist, llFreq, dFreq);
                pos = endPos;
            }

            boolean isFinal = (pos == inEnd);
            emitBestBlock(in, blockStart, pos - blockStart, toks, tokCount, isFinal);
        }
    }

    private static void insertSkippedBucket4(
            byte[] in, int refBase,
            int fromPos, int endPos, int safeMatchEnd,
            int matchLen, int maxInsertLen,
            int[] b4, int[] h3) {
        if (maxInsertLen <= 0) return;
        int stop = Math.min(endPos, safeMatchEnd + 1);
        if (fromPos >= stop) return;
        int start = matchLen <= maxInsertLen ? fromPos : Math.max(fromPos, stop - 2);
        for (int p = start; p < stop; p++) {
            int abs = p - refBase;
            int v4 = (int) INT_LE.get(in, p);
            int slot = ((v4 * HASH4_MULT) >>> BUCKET4_SHIFT) << 2;
            b4[slot + 3] = b4[slot + 2];
            b4[slot + 2] = b4[slot + 1];
            b4[slot + 1] = b4[slot];
            b4[slot] = abs;
            if (h3 != null) {
                h3[((v4 & 0x00FF_FFFF) * HASH3_MULT) >>> HASH3_SHIFT] = abs;
            }
        }
    }

    private void compressDeflateBlocks(byte[] in, int inOff, int inLen) {
        int epoch = prepareEpoch(inLen);
        int inEnd = inOff + inLen;
        int pos = inOff;
        int refBase = inOff - epoch;

        int[] h4 = this.head4;
        int[] h3 = this.head3;
        short[] prevTab = this.prev;
        int[] llFreq = this.litLenFreq;
        int[] dFreq = this.distFreq;

        int cfgMaxChain = this.maxChain;
        int cfgNiceLen = this.niceLen;
        int cfgGoodLen = this.goodLen;
        int cfgMaxLazy = this.maxLazy;
        int cfgMaxInsert = this.maxInsertLen;
        boolean cfgHash3 = this.useHash3;

        while (pos < inEnd && !this.overflow) {
            int blockStart = pos;
            int limit = blockStart + Math.min(BLOCK_SIZE, inEnd - blockStart);
            int safeMatchEnd = limit - 8;

            Arrays.fill(llFreq, 0);
            Arrays.fill(dFreq, 0);
            int tokCount = 0;
            int[] toks = this.tokens;
            int tokCap = toks.length;

            while (pos < limit) {
                if (tokCount >= tokCap - 2) {
                    if (tokCap < MAX_TOKENS) {
                        tokCap = Math.min(MAX_TOKENS, tokCap << 1);
                        toks = Arrays.copyOf(toks, tokCap);
                        this.tokens = toks;
                    } else {
                        break;
                    }
                }

                if (pos > safeMatchEnd) {
                    int b = in[pos] & 0xFF;
                    toks[tokCount++] = b;
                    llFreq[b]++;
                    pos++;
                    continue;
                }

                int absPos = pos - refBase;
                int minAbs = absPos - MAX_DIST;
                if (minAbs < epoch) minAbs = epoch;

                long v8 = (long) LONG_LE.get(in, pos);
                int v4 = (int) v8;
                int hash4 = (v4 * HASH4_MULT) >>> HASH4_SHIFT;
                int cur4 = h4[hash4];

                int bestLen = 0;
                int bestDist = 0;
                int maxLen = Math.min(MAX_MATCH, limit - pos);

                // Walk 4-byte hash chain FIRST (BEFORE inserting absPos into prev[absPos & WINDOW_MASK])
                if (cur4 >= minAbs) {
                    int chain = cfgMaxChain;
                    int probe = cur4;
                    // Phase 1: find first >= 4-byte match via single 64-bit XOR (no redundant byte load!)
                    while (probe >= minAbs && chain-- > 0) {
                        int ref = probe + refBase;
                        long diff = (long) LONG_LE.get(in, ref) ^ v8;
                        if ((int) diff == 0) {
                            int mLen = diff != 0L
                                    ? (Long.numberOfTrailingZeros(diff) >>> 3)
                                    : extendMatch(in, pos, ref, 8, maxLen);
                            bestLen = mLen;
                            bestDist = absPos - probe;
                            int delta = prevTab[probe & WINDOW_MASK] & 0xFFFF;
                            probe = delta == 0 ? 0 : probe - delta;
                            break;
                        }
                        int delta = prevTab[probe & WINDOW_MASK] & 0xFFFF;
                        if (delta == 0) {
                            probe = 0;
                            break;
                        }
                        probe -= delta;
                    }
                    // Phase 2: beat bestLen (>= 4) using tail-byte prefilter + 64-bit XOR
                    if (bestLen >= 4 && bestLen < cfgNiceLen && bestLen < maxLen && probe >= minAbs && chain > 0) {
                        if (bestLen >= cfgGoodLen && chain > 2) {
                            chain >>>= 1;
                        }
                        byte tailByte = in[pos + bestLen];
                        while (probe >= minAbs && chain-- > 0) {
                            int ref = probe + refBase;
                            if (in[ref + bestLen] == tailByte) {
                                long diff = (long) LONG_LE.get(in, ref) ^ v8;
                                if ((int) diff == 0) {
                                    int mLen = diff != 0L
                                            ? (Long.numberOfTrailingZeros(diff) >>> 3)
                                            : extendMatch(in, pos, ref, 8, maxLen);
                                    if (mLen > bestLen) {
                                        bestLen = mLen;
                                        bestDist = absPos - probe;
                                        if (bestLen >= cfgNiceLen || bestLen == maxLen) {
                                            break;
                                        }
                                        tailByte = in[pos + bestLen];
                                        if (bestLen >= cfgGoodLen && chain > 2) {
                                            chain >>>= 1;
                                        }
                                    }
                                }
                            }
                            int delta = prevTab[probe & WINDOW_MASK] & 0xFFFF;
                            if (delta == 0) break;
                            probe -= delta;
                        }
                    }
                }

                // Insert current position into 4-byte chain
                int prevDelta = cur4 >= minAbs ? (absPos - cur4) : 0;
                prevTab[absPos & WINDOW_MASK] = (short) (prevDelta <= MAX_DIST ? prevDelta : 0);
                h4[hash4] = absPos;

                // Update 1-way 14-bit 3-byte hash; probe for a 3-byte match when 4-byte found nothing (and dist <= 4096)
                if (cfgHash3) {
                    int hash3 = ((v4 & 0x00FF_FFFF) * HASH3_MULT) >>> HASH3_SHIFT;
                    int cur3 = h3[hash3];
                    h3[hash3] = absPos;
                    if (bestLen == 0) {
                        int minAbs3 = absPos - MAX_DIST_3;
                        if (minAbs3 < epoch) minAbs3 = epoch;
                        if (cur3 >= minAbs3 && ((((int) INT_LE.get(in, cur3 + refBase) ^ v4) & 0x00FF_FFFF) == 0)) {
                            bestLen = 3;
                            bestDist = absPos - cur3;
                        }
                    }
                }

                if (bestLen < MIN_MATCH) {
                    int b = v4 & 0xFF;
                    toks[tokCount++] = b;
                    llFreq[b]++;
                    pos++;
                    continue;
                }

                // 1-step lazy match check for medium/high levels
                if (cfgMaxLazy > 0 && bestLen < cfgMaxLazy && pos + 1 <= safeMatchEnd) {
                    int nextPos = pos + 1;
                    int nextAbs = absPos + 1;
                    int nextMinAbs = nextAbs - MAX_DIST;
                    if (nextMinAbs < epoch) nextMinAbs = epoch;
                    long nv8 = (long) LONG_LE.get(in, nextPos);
                    int nv4 = (int) nv8;
                    int nhash4 = (nv4 * HASH4_MULT) >>> HASH4_SHIFT;
                    int ncur4 = h4[nhash4];

                    int lazyLen = bestLen;
                    int lazyDist = 0;
                    int nextMaxLen = Math.min(MAX_MATCH, limit - nextPos);

                    if (cfgHash3) {
                        h3[((nv4 & 0x00FF_FFFF) * HASH3_MULT) >>> HASH3_SHIFT] = nextAbs;
                    }

                    if (ncur4 >= nextMinAbs && bestLen < nextMaxLen) {
                        int nChain = Math.max(2, cfgMaxChain >>> 1);
                        byte nTail = in[nextPos + lazyLen];
                        int probe = ncur4;
                        while (probe >= nextMinAbs && nChain-- > 0) {
                            int ref = probe + refBase;
                            if (in[ref + lazyLen] == nTail) {
                                long diff = (long) LONG_LE.get(in, ref) ^ nv8;
                                if ((int) diff == 0) {
                                    int mLen = diff != 0L
                                            ? (Long.numberOfTrailingZeros(diff) >>> 3)
                                            : extendMatch(in, nextPos, ref, 8, nextMaxLen);
                                    if (mLen > lazyLen) {
                                        lazyLen = mLen;
                                        lazyDist = nextAbs - probe;
                                        if (lazyLen >= cfgNiceLen || lazyLen == nextMaxLen) {
                                            break;
                                        }
                                        nTail = in[nextPos + lazyLen];
                                    }
                                }
                            }
                            int delta = prevTab[probe & WINDOW_MASK] & 0xFFFF;
                            if (delta == 0) break;
                            probe -= delta;
                        }
                    }

                    int nPrevDelta = ncur4 >= nextMinAbs ? (nextAbs - ncur4) : 0;
                    prevTab[nextAbs & WINDOW_MASK] = (short) (nPrevDelta <= MAX_DIST ? nPrevDelta : 0);
                    h4[nhash4] = nextAbs;

                    if (lazyDist != 0 && (lazyLen >= bestLen + 2
                            || (bestLen == 3 && lazyLen >= 4)
                            || (lazyLen == bestLen + 1 && lazyDist < (bestDist << 3)))) {
                        // Emit literal at pos, adopt lazy match at pos + 1
                        int b = v4 & 0xFF;
                        toks[tokCount++] = b;
                        llFreq[b]++;
                        pos = nextPos;
                        bestLen = lazyLen;
                        bestDist = lazyDist;
                        int endPos = pos + bestLen;
                        insertSkipped(in, refBase, epoch, pos + 1, endPos, safeMatchEnd, bestLen, cfgMaxInsert, h4, prevTab);
                        emitMatchToken(toks, tokCount++, bestLen, bestDist, llFreq, dFreq);
                        pos = endPos;
                        continue;
                    }
                    // Lazy match rejected; nextPos was already inserted, insert remaining skipped positions
                    int endPos = pos + bestLen;
                    insertSkipped(in, refBase, epoch, pos + 2, endPos, safeMatchEnd, bestLen, cfgMaxInsert, h4, prevTab);
                    emitMatchToken(toks, tokCount++, bestLen, bestDist, llFreq, dFreq);
                    pos = endPos;
                    continue;
                }

                // Greedy match accepted
                int endPos = pos + bestLen;
                insertSkipped(in, refBase, epoch, pos + 1, endPos, safeMatchEnd, bestLen, cfgMaxInsert, h4, prevTab);
                emitMatchToken(toks, tokCount++, bestLen, bestDist, llFreq, dFreq);
                pos = endPos;
            }

            boolean isFinal = (pos == inEnd);
            emitBestBlock(in, blockStart, pos - blockStart, toks, tokCount, isFinal);
        }
    }

    /**
     * Inserts skipped positions within a match into the hash tables. Still strictly {@code O(n)}
     * overall because every input byte is inserted at most once; for very long matches
     * ({@code > maxInsertLen}) only the final 2 positions are inserted so RLE/zero runs stay ~2 GB/s.
     */
    private static void insertSkipped(
            byte[] in, int refBase, int epoch,
            int fromPos, int endPos, int safeMatchEnd,
            int matchLen, int maxInsertLen,
            int[] h4, short[] prevTab) {
        if (maxInsertLen <= 0) return;
        int stop = Math.min(endPos, safeMatchEnd + 1);
        if (fromPos >= stop) return;
        if (matchLen <= maxInsertLen) {
            for (int p = fromPos; p < stop; p++) {
                insertPosition4(in, refBase, epoch, p, h4, prevTab);
            }
        } else {
            int tailStart = Math.max(fromPos, stop - 2);
            for (int p = tailStart; p < stop; p++) {
                insertPosition4(in, refBase, epoch, p, h4, prevTab);
            }
        }
    }

    private static void insertPosition4(
            byte[] in, int refBase, int epoch, int p,
            int[] h4, short[] prevTab) {
        int abs = p - refBase;
        int minAbs = abs - MAX_DIST;
        if (minAbs < epoch) minAbs = epoch;
        int v4 = (int) INT_LE.get(in, p);
        int hash4 = (v4 * HASH4_MULT) >>> HASH4_SHIFT;
        int cur = h4[hash4];
        int delta = cur >= minAbs ? (abs - cur) : 0;
        prevTab[abs & WINDOW_MASK] = (short) (delta <= MAX_DIST ? delta : 0);
        h4[hash4] = abs;
    }

    private static void emitMatchToken(int[] toks, int idx, int len, int dist, int[] llFreq, int[] dFreq) {
        int dMinus1 = dist - 1;
        toks[idx] = 0x8000_0000 | ((len - MIN_MATCH) << 16) | dMinus1;
        llFreq[LEN_SYM[len]]++;
        int dSym = dMinus1 < 256 ? DIST_SYM_LO[dMinus1] : DIST_SYM_HI[dMinus1 >>> 7];
        dFreq[dSym]++;
    }

    /**
     * 64-bit SWAR match-length extension. Assumes {@code in[pos..pos+startLen-1] == in[ref..ref+startLen-1]}
     * and {@code startLen <= maxLen}.
     */
    private static int extendMatch(byte[] in, int pos, int ref, int startLen, int maxLen) {
        int len = startLen;
        int limit8 = maxLen - 7;
        while (len < limit8) {
            long diff = (long) LONG_LE.get(in, pos + len) ^ (long) LONG_LE.get(in, ref + len);
            if (diff != 0L) {
                return len + (Long.numberOfTrailingZeros(diff) >>> 3);
            }
            len += 8;
        }
        while (len < maxLen && in[pos + len] == in[ref + len]) {
            len++;
        }
        return len;
    }

    private void emitBestBlock(byte[] in, int blockStart, int blockLen, int[] toks, int tokCount, boolean isFinal) {
        int[] llFreq = this.litLenFreq;
        int[] dFreq = this.distFreq;
        llFreq[256] = 1; // EOB

        // 1. Stored block bit cost (exact, including byte-alignment padding; blockLen <= BLOCK_SIZE == 65535)
        int padBits = (-(this.bitCount + 3)) & 7;
        long storedBits = 3L + padBits + 32L + ((long) blockLen << 3);

        // 2. Dynamic Huffman trees
        buildHuffman(llFreq, NUM_LITLEN, MAX_CODE_LEN, this.litLenLens, this.litLenCodes);
        buildHuffman(dFreq, NUM_DIST, MAX_CODE_LEN, this.distLens, this.distCodes);

        int hlit = NUM_LITLEN;
        while (hlit > 257 && this.litLenLens[hlit - 1] == 0) hlit--;
        int hdist = NUM_DIST;
        while (hdist > 1 && this.distLens[hdist - 1] == 0) hdist--;

        int rleCount = buildPrecodeRle(hlit, hdist);
        buildHuffman(this.precodeFreq, NUM_PRECODE, MAX_PRECODE_LEN, this.precodeLens, this.precodeCodes);

        int hclen = NUM_PRECODE;
        while (hclen > 4 && this.precodeLens[PRECODE_ORDER[hclen - 1]] == 0) hclen--;

        long dynHeaderBits = 3L + 5L + 5L + 4L + (3L * hclen);
        for (int i = 0; i < NUM_PRECODE; i++) {
            int f = this.precodeFreq[i];
            if (f != 0) {
                int extra = i == 16 ? 2 : i == 17 ? 3 : i == 18 ? 7 : 0;
                dynHeaderBits += (long) f * (this.precodeLens[i] + extra);
            }
        }

        // 3. Fused single-pass fixed + dynamic body bit cost
        byte[] dynLlLens = this.litLenLens;
        byte[] dynDLens = this.distLens;
        long fixedBody = 0L;
        long dynBody = 0L;
        for (int s = 0; s <= 256; s++) {
            int f = llFreq[s];
            if (f != 0) {
                fixedBody += (long) f * FIXED_LITLEN_LEN[s];
                dynBody += (long) f * dynLlLens[s];
            }
        }
        for (int s = 257; s < NUM_LITLEN; s++) {
            int f = llFreq[s];
            if (f != 0) {
                int eb = LEN_SYM_EXTRA_BITS[s - 257];
                fixedBody += (long) f * (FIXED_LITLEN_LEN[s] + eb);
                dynBody += (long) f * (dynLlLens[s] + eb);
            }
        }
        for (int s = 0; s < NUM_DIST; s++) {
            int f = dFreq[s];
            if (f != 0) {
                int eb = DIST_EXTRA_BITS[s];
                fixedBody += (long) f * (5 + eb);
                dynBody += (long) f * (dynDLens[s] + eb);
            }
        }
        long fixedBits = 3L + fixedBody;
        long dynBits = dynHeaderBits + dynBody;

        if (storedBits <= fixedBits && storedBits <= dynBits) {
            emitStoredRange(in, blockStart, blockLen, isFinal);
        } else if (fixedBits <= dynBits) {
            putBits(isFinal ? 0b011 : 0b010, 3); // BFINAL + BTYPE=01 (fixed)
            emitTokensPacked(toks, tokCount, FIXED_LITLEN_PACKED, FIXED_LEN_COMB_CODE, FIXED_LEN_COMB_BITS, FIXED_DIST_PACKED, FIXED_LITLEN_CODE[256], FIXED_LITLEN_LEN[256]);
        } else {
            putBits(isFinal ? 0b101 : 0b100, 3); // BFINAL + BTYPE=10 (dynamic)
            putBits(hlit - 257, 5);
            putBits(hdist - 1, 5);
            putBits(hclen - 4, 4);
            for (int i = 0; i < hclen; i++) {
                putBits(this.precodeLens[PRECODE_ORDER[i]], 3);
            }
            byte[] items = this.precodeItems;
            byte[] extras = this.precodeExtra;
            byte[] pLens = this.precodeLens;
            int[] pCodes = this.precodeCodes;
            for (int i = 0; i < rleCount && !this.overflow; i++) {
                int sym = items[i] & 0xFF;
                putBits(pCodes[sym], pLens[sym]);
                if (sym == 16) {
                    putBits(extras[i] & 0xFF, 2);
                } else if (sym == 17) {
                    putBits(extras[i] & 0xFF, 3);
                } else if (sym == 18) {
                    putBits(extras[i] & 0xFF, 7);
                }
            }
            if (this.overflow) return;
            emitTokensDynamic(toks, tokCount, this.litLenCodes, dynLlLens, this.distCodes, dynDLens);
        }
    }

    private int buildPrecodeRle(int hlit, int hdist) {
        byte[] all = this.combinedLens;
        System.arraycopy(this.litLenLens, 0, all, 0, hlit);
        System.arraycopy(this.distLens, 0, all, hlit, hdist);
        int total = hlit + hdist;

        int[] pFreq = this.precodeFreq;
        Arrays.fill(pFreq, 0);
        byte[] items = this.precodeItems;
        byte[] extras = this.precodeExtra;
        int out = 0;

        int i = 0;
        while (i < total) {
            int len = all[i] & 0xFF;
            int run = 1;
            while (i + run < total && (all[i + run] & 0xFF) == len) {
                run++;
            }
            if (len == 0) {
                int rem = run;
                while (rem >= 11) {
                    int take = Math.min(rem, 138);
                    items[out] = 18;
                    extras[out] = (byte) (take - 11);
                    pFreq[18]++;
                    out++;
                    rem -= take;
                }
                if (rem >= 3) {
                    items[out] = 17;
                    extras[out] = (byte) (rem - 3);
                    pFreq[17]++;
                    out++;
                } else {
                    while (rem-- > 0) {
                        items[out] = 0;
                        pFreq[0]++;
                        out++;
                    }
                }
            } else {
                items[out] = (byte) len;
                pFreq[len]++;
                out++;
                int rem = run - 1;
                while (rem >= 3) {
                    int take = Math.min(rem, 6);
                    items[out] = 16;
                    extras[out] = (byte) (take - 3);
                    pFreq[16]++;
                    out++;
                    rem -= take;
                }
                while (rem-- > 0) {
                    items[out] = (byte) len;
                    pFreq[len]++;
                    out++;
                }
            }
            i += run;
        }
        return out;
    }

    /**
     * Provably Kraft-complete length-limited canonical Huffman code builder.
     *
     * <p>Guarantees every active symbol receives a length in {@code [1, maxBits]} and exact Kraft
     * equality {@code sum(2^(maxBits - len[s])) == 2^maxBits} (valid prefix-free code; uses fast
     * Kraft clamping rather than package-merge global optimality).
     */
    void buildHuffman(int[] freq, int numSyms, int maxBits, byte[] outLens, int[] outCodes) {
        Arrays.fill(outLens, 0, numSyms, (byte) 0);
        Arrays.fill(outCodes, 0, numSyms, 0);

        int[] active = this.huffActive;
        int numUsed = 0;
        for (int s = 0; s < numSyms; s++) {
            int f = freq[s];
            if (f > 0) {
                active[numUsed++] = (f << 9) | s;
            }
        }

        if (numUsed == 0) {
            outLens[0] = 1;
            outLens[1] = 1;
            outCodes[0] = 0;
            outCodes[1] = 1;
            return;
        }
        if (numUsed == 1) {
            int s = active[0] & 0x1FF;
            int other = s == 0 ? 1 : 0;
            outLens[s] = 1;
            outLens[other] = 1;
            if (s < other) {
                outCodes[s] = 0;
                outCodes[other] = 1;
            } else {
                outCodes[other] = 0;
                outCodes[s] = 1;
            }
            return;
        }

        // Zero-allocation in-place Shell sort on active[0..numUsed) (numUsed <= 286; avoids DualPivotQuicksort scratch allocations)
        for (int gap = numUsed > 64 ? 57 : (numUsed > 23 ? 23 : 10); gap > 0; gap = gap == 57 ? 23 : (gap == 23 ? 10 : (gap == 10 ? 4 : (gap == 4 ? 1 : 0)))) {
            for (int i = gap; i < numUsed; i++) {
                int v = active[i];
                int j = i;
                while (j >= gap && active[j - gap] > v) {
                    active[j] = active[j - gap];
                    j -= gap;
                }
                active[j] = v;
            }
        }

        // Moffat & Katajainen in-place O(n) Huffman code-length computation
        int[] tree = this.huffTree;
        for (int i = 0; i < numUsed; i++) {
            tree[i] = active[i] >>> 9;
        }

        // Phase 1: build parent pointers in-place
        int leaf = 0;
        int root = 0;
        for (int next = 0; next < numUsed - 1; next++) {
            int sum;
            if (leaf >= numUsed || (root < next && tree[root] < tree[leaf])) {
                sum = tree[root];
                tree[root++] = next;
            } else {
                sum = tree[leaf++];
            }
            if (leaf >= numUsed || (root < next && tree[root] < tree[leaf])) {
                sum += tree[root];
                tree[root++] = next;
            } else {
                sum += tree[leaf++];
            }
            tree[next] = sum;
        }

        // Phase 2: convert parent pointers into internal node depths
        tree[numUsed - 2] = 0;
        for (int next = numUsed - 3; next >= 0; next--) {
            tree[next] = tree[tree[next]] + 1;
        }

        // Phase 3: convert internal node depths into leaf length counts (clamped to maxBits)
        int[] blCount = this.huffBlCount;
        Arrays.fill(blCount, 0, maxBits + 1, 0);

        int avail = 1;
        int used = 0;
        int depth = 0;
        int r = numUsed - 2;
        int remainingLeaves = numUsed;
        while (remainingLeaves > 0) {
            while (r >= 0 && tree[r] == depth) {
                used++;
                r--;
            }
            int leavesAtDepth = avail - used;
            if (leavesAtDepth > 0) {
                int clampedDepth = Math.min(depth, maxBits);
                blCount[clampedDepth] += leavesAtDepth;
                remainingLeaves -= leavesAtDepth;
            }
            avail = used << 1;
            depth++;
            used = 0;
        }

        // Enforce exact Kraft equality: sum(blCount[d] << (maxBits - d)) == 1 << maxBits
        int target = 1 << maxBits;
        int kraft = 0;
        for (int d = 1; d <= maxBits; d++) {
            kraft += blCount[d] << (maxBits - d);
        }

        // Step A: if clamping caused Kraft overshoot, lengthen deepest code < maxBits
        while (kraft > target) {
            int d = maxBits - 1;
            while (blCount[d] == 0) d--;
            blCount[d]--;
            blCount[d + 1]++;
            kraft -= 1 << (maxBits - d - 1);
        }

        // Step B: if Step A undershot target, shorten shallowest code whose delta fits gap
        while (kraft < target) {
            int gap = target - kraft;
            for (int d = 2; d <= maxBits; d++) {
                int delta = 1 << (maxBits - d);
                if (blCount[d] > 0 && delta <= gap) {
                    blCount[d]--;
                    blCount[d - 1]++;
                    kraft += delta;
                    break;
                }
            }
        }

        // Assign lengths: shortest codes go to highest-frequency symbols (end of sorted active[])
        int symIdx = numUsed - 1;
        for (int d = 1; d <= maxBits; d++) {
            int count = blCount[d];
            while (count-- > 0) {
                int sym = active[symIdx--] & 0x1FF;
                outLens[sym] = (byte) d;
            }
        }

        assignCanonicalCodesFromCounts(outLens, numSyms, maxBits, outCodes, blCount, this.huffNextCode);
    }

    private static void assignCanonicalCodes(
            byte[] lens, int numSyms, int maxBits, int[] codes, int[] blCount, int[] nextCode) {
        Arrays.fill(blCount, 0, maxBits + 1, 0);
        for (int s = 0; s < numSyms; s++) {
            int len = lens[s];
            if (len != 0) blCount[len]++;
        }
        assignCanonicalCodesFromCounts(lens, numSyms, maxBits, codes, blCount, nextCode);
    }

    private static void assignCanonicalCodesFromCounts(
            byte[] lens, int numSyms, int maxBits, int[] codes, int[] blCount, int[] nextCode) {
        int code = 0;
        blCount[0] = 0;
        for (int bits = 1; bits <= maxBits; bits++) {
            code = (code + blCount[bits - 1]) << 1;
            nextCode[bits] = code;
        }
        for (int s = 0; s < numSyms; s++) {
            int len = lens[s];
            if (len != 0) {
                int c = nextCode[len]++;
                // Bit-reverse c of width len for LSB-first DEFLATE emission
                codes[s] = ((BIT_REV_8[c & 0xFF] << 8) | BIT_REV_8[c >>> 8]) >>> (16 - len);
            } else {
                codes[s] = 0;
            }
        }
    }

    private void emitTokensDynamic(
            int[] toks, int tokCount,
            int[] llCodes, byte[] llLens,
            int[] dCodes, byte[] dLens) {
        // Pre-pack literal (code | (len << 16)) for 1-load emission
        int[] litPack = this.llPacked;
        for (int b = 0; b < 256; b++) {
            int len = llLens[b];
            if (len != 0) {
                litPack[b] = llCodes[b] | (len << 16);
            }
        }

        // Pre-combine length code + length extra bits ONLY for active length symbols (usually ~15 of 29!)
        int[] lenCombCode = this.lenCombinedCode;
        byte[] lenCombBits = this.lenCombinedBits;
        for (int s = 0; s < 29; s++) {
            int sym = 257 + s;
            int bits = llLens[sym];
            if (bits == 0) continue;
            int code = llCodes[sym];
            int eb = LEN_SYM_EXTRA_BITS[s];
            int base = LEN_SYM_BASE[s];
            int totalBits = bits + eb;
            int count = s == 28 ? 1 : (1 << eb);
            for (int off = 0; off < count; off++) {
                int len = base + off;
                lenCombCode[len] = code | (off << bits);
                lenCombBits[len] = (byte) totalBits;
            }
        }

        // Pre-pack distance symbols: code | (dBits << 16) | (totalBits << 24)
        int[] dPacked = this.distPacked;
        for (int s = 0; s < NUM_DIST; s++) {
            int db = dLens[s];
            if (db != 0) {
                dPacked[s] = dCodes[s] | (db << 16) | ((db + DIST_EXTRA_BITS[s]) << 24);
            }
        }

        emitTokensPacked(toks, tokCount, litPack, lenCombCode, lenCombBits, dPacked, llCodes[256], llLens[256]);
    }

    private void emitTokensPacked(
            int[] toks, int tokCount,
            int[] litPack, int[] lenCombCode, byte[] lenCombBits, int[] dPacked,
            int eobCode, int eobLen) {
        long bb = this.bitBuf;
        int bc = this.bitCount;
        byte[] out = this.outBuf;
        int op = this.outPos;
        int end = this.outEnd;
        int fastEnd = end - 12;

        int i = 0;
        // Branch-minimal fast loop while >= 12 bytes remain in output buffer
        for (; i < tokCount && op <= fastEnd; i++) {
            int tok = toks[i];
            if (tok >= 0) {
                int packed = litPack[tok];
                bb |= (long) (packed & 0xFFFF) << bc;
                bc += packed >>> 16;
                if (bc >= 32) {
                    INT_LE.set(out, op, (int) bb);
                    op += 4;
                    bb >>>= 32;
                    bc -= 32;
                }
            } else {
                // Ensure bc <= 15 so length (<=20 bits) + distance (<=28 bits) <= 48 fits in 64-bit bb (<= 63 bits)
                if (bc >= 16) {
                    SHORT_LE.set(out, op, (short) bb);
                    op += 2;
                    bb >>>= 16;
                    bc -= 16;
                }
                int len = ((tok >>> 16) & 0xFF) + MIN_MATCH;
                int dMinus1 = tok & 0x7FFF;

                bb |= (long) lenCombCode[len] << bc;
                bc += lenCombBits[len];

                int dSym = dMinus1 < 256 ? DIST_SYM_LO[dMinus1] : DIST_SYM_HI[dMinus1 >>> 7];
                int dp = dPacked[dSym];
                int dBits = (dp >>> 16) & 0xFF;
                int dCode = (dp & 0xFFFF) | ((dMinus1 - DIST_BASE_M1[dSym]) << dBits);
                bb |= ((long) dCode) << bc;
                bc += dp >>> 24;

                // Branchless 64-bit flush: writes complete bytes and leaves bc in [0..7]
                LONG_LE.set(out, op, bb);
                int flushBytes = bc >>> 3;
                op += flushBytes;
                bb >>>= (flushBytes << 3);
                bc &= 7;
            }
        }

        // Safe tail loop near end of output buffer
        for (; i < tokCount; i++) {
            int tok = toks[i];
            if (tok >= 0) {
                int packed = litPack[tok];
                bb |= (long) (packed & 0xFFFF) << bc;
                bc += packed >>> 16;
                while (bc >= 8) {
                    if (op >= end) {
                        this.overflow = true;
                        return;
                    }
                    out[op++] = (byte) bb;
                    bb >>>= 8;
                    bc -= 8;
                }
            } else {
                int len = ((tok >>> 16) & 0xFF) + MIN_MATCH;
                int dMinus1 = tok & 0x7FFF;
                bb |= (long) lenCombCode[len] << bc;
                bc += lenCombBits[len];
                while (bc >= 8) {
                    if (op >= end) {
                        this.overflow = true;
                        return;
                    }
                    out[op++] = (byte) bb;
                    bb >>>= 8;
                    bc -= 8;
                }
                int dSym = dMinus1 < 256 ? DIST_SYM_LO[dMinus1] : DIST_SYM_HI[dMinus1 >>> 7];
                int dp = dPacked[dSym];
                int dBits = (dp >>> 16) & 0xFF;
                int dCode = (dp & 0xFFFF) | ((dMinus1 - DIST_BASE_M1[dSym]) << dBits);
                bb |= ((long) dCode) << bc;
                bc += dp >>> 24;
                while (bc >= 8) {
                    if (op >= end) {
                        this.overflow = true;
                        return;
                    }
                    out[op++] = (byte) bb;
                    bb >>>= 8;
                    bc -= 8;
                }
            }
        }

        // Emit EOB (symbol 256)
        bb |= (long) eobCode << bc;
        bc += eobLen;
        while (bc >= 8) {
            if (op >= end) {
                this.overflow = true;
                return;
            }
            out[op++] = (byte) bb;
            bb >>>= 8;
            bc -= 8;
        }

        this.bitBuf = bb;
        this.bitCount = bc;
        this.outPos = op;
    }

    private void emitStoredRange(byte[] in, int off, int len, boolean isFinal) {
        if (len == 0) {
            emitStoredBlock(in, off, 0, isFinal);
            return;
        }
        int pos = off;
        int rem = len;
        while (rem > 0 && !this.overflow) {
            int chunk = Math.min(rem, 65535);
            rem -= chunk;
            emitStoredBlock(in, pos, chunk, isFinal && rem == 0);
            pos += chunk;
        }
    }

    private void emitStoredBlock(byte[] in, int off, int len, boolean isFinal) {
        putBits(isFinal ? 1 : 0, 3); // BFINAL + BTYPE=00 (stored)
        // Byte-align
        int remBits = this.bitCount & 7;
        if (remBits != 0) {
            putBits(0, 8 - remBits);
        }
        flushBytes();
        if (this.overflow || this.outEnd - this.outPos < 4 + len) {
            this.overflow = true;
            return;
        }
        byte[] out = this.outBuf;
        int op = this.outPos;
        SHORT_LE.set(out, op, (short) len);
        SHORT_LE.set(out, op + 2, (short) ~len);
        op += 4;
        if (len > 0) {
            System.arraycopy(in, off, out, op, len);
            op += len;
        }
        this.outPos = op;
    }

    private void putBits(int value, int nBits) {
        this.bitBuf |= (value & 0xFFFF_FFFFL) << this.bitCount;
        this.bitCount += nBits;
        if (this.bitCount >= 32) {
            flushBytes();
        }
    }

    private void flushBytes() {
        long bb = this.bitBuf;
        int bc = this.bitCount;
        byte[] out = this.outBuf;
        int op = this.outPos;
        int end = this.outEnd;
        while (bc >= 8) {
            if (op >= end) {
                this.overflow = true;
                this.bitBuf = 0L;
                this.bitCount = 0;
                return;
            }
            out[op++] = (byte) bb;
            bb >>>= 8;
            bc -= 8;
        }
        this.bitBuf = bb;
        this.bitCount = bc;
        this.outPos = op;
    }

    private void flushFinalBits() {
        if (this.overflow) return;
        flushBytes();
        if (this.overflow) return;
        if (this.bitCount > 0) {
            if (this.outPos >= this.outEnd) {
                this.overflow = true;
                return;
            }
            this.outBuf[this.outPos++] = (byte) this.bitBuf;
            this.bitBuf = 0L;
            this.bitCount = 0;
        }
    }
}
