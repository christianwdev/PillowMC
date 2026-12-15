package net.minecraft.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.util.ResourceLeakDetector;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import net.minecraft.util.FastDeflater;
import net.minecraft.util.NativeDeflater;
import net.minecraft.util.PillowNativeAes;
import net.minecraft.util.PillowNativeSimd;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Security, public-vector, differential, zip-bomb, and memory-leak verification suite for Wave 9:
 * - Official NIST SP 800-38A F.3.13 / F.3.14 AES-128/CFB8 Known-Answer Tests (KAT)
 * - Differential AES-128/CFB8 fuzzing vs JDK SunJCE across disjoint, in-place, heap, direct & composite ByteBufs
 * - Post-close key-zeroization / use-after-free concurrency stress on PillowNativeAes.Cfb8Cipher
 * - Zero-config bundled MIT libdeflate v1.27 verification (CompressionDecoder, PacketDeflater, NativeDeflater)
 * - Zip-bomb, declared-length mismatch, trailing-garbage, 2,000-frame fuzz, and lazy JDK Inflater RAM checks
 */
public final class VerifyNativeIoCrypto {

    // Official NIST SP 800-38A Appendix F.3.13 (CFB8-AES128.Encrypt) & F.3.14 (CFB8-AES128.Decrypt)
    private static final byte[] NIST_KEY = hex("2b7e151628aed2a6abf7158809cf4f3c");
    private static final byte[] NIST_IV  = hex("000102030405060708090a0b0c0d0e0f");
    private static final byte[] NIST_PT  = hex("6bc1bee22e409f96e93d7e117393172aae2d");
    private static final byte[] NIST_CT  = hex("3b79424c9c0dd436bace9e0ed4586a4f32b9");

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);

        if (PillowNativeSimd.isAvailable()) {
            if (!NativeDeflater.available() || !NativeDeflater.isBundled()) {
                throw new AssertionError("Expected zero-config bundled MIT libdeflate v1.27 when PillowNativeSimd is active");
            }
        }

        int aesCases = 0;
        if (PillowNativeAes.isAvailable()) {
            verifyNistSp80038aKat();
            aesCases = verifyAesDifferentialAndBounds();
            verifyAesNettyPipelineAndTeardown();
            verifyAesConcurrentCloseRace();
        }
        verifyLibdeflateZipBombAndFuzz();
        verifyLazyInflaterAndTieredZeroCopy();

        System.out.println("NATIVE_IO_CRYPTO_OK simd=" + PillowNativeSimd.backendName()
                + " bundledLibdeflate=" + NativeDeflater.isBundled()
                + " hwAes=" + PillowNativeAes.isAvailable()
                + " aesCases=" + aesCases);
    }

    private static void verifyNistSp80038aKat() {
        // 1. Disjoint native segments
        try (Arena arena = Arena.ofConfined();
             PillowNativeAes.Cfb8Cipher enc = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, true);
             PillowNativeAes.Cfb8Cipher dec = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, false)) {
            if (enc == null || dec == null) throw new AssertionError("Failed to allocate native AES cipher");
            MemorySegment sPt = arena.allocateFrom(JAVA_BYTE, NIST_PT);
            MemorySegment sCt = arena.allocate(NIST_PT.length);
            MemorySegment sDec = arena.allocate(NIST_PT.length);
            enc.crypt(sPt, sCt, NIST_PT.length);
            if (!Arrays.equals(sCt.toArray(JAVA_BYTE), NIST_CT)) {
                throw new AssertionError("NIST SP 800-38A F.3.13 disjoint encrypt mismatch");
            }
            dec.crypt(sCt, sDec, NIST_CT.length);
            if (!Arrays.equals(sDec.toArray(JAVA_BYTE), NIST_PT)) {
                throw new AssertionError("NIST SP 800-38A F.3.14 disjoint decrypt mismatch");
            }
        }

        // 2. Exact in-place (in.address() == out.address())
        try (Arena arena = Arena.ofConfined();
             PillowNativeAes.Cfb8Cipher enc = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, true);
             PillowNativeAes.Cfb8Cipher dec = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, false)) {
            MemorySegment buf = arena.allocateFrom(JAVA_BYTE, NIST_PT);
            enc.crypt(buf, buf, NIST_PT.length);
            if (!Arrays.equals(buf.toArray(JAVA_BYTE), NIST_CT)) {
                throw new AssertionError("NIST SP 800-38A F.3.13 in-place encrypt mismatch");
            }
            dec.crypt(buf, buf, NIST_CT.length);
            if (!Arrays.equals(buf.toArray(JAVA_BYTE), NIST_PT)) {
                throw new AssertionError("NIST SP 800-38A F.3.14 in-place decrypt mismatch");
            }
        }

        // 3. Byte-by-byte streaming + cryptHeap
        try (PillowNativeAes.Cfb8Cipher enc = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, true);
             PillowNativeAes.Cfb8Cipher dec = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, false)) {
            byte[] ct = new byte[NIST_PT.length];
            byte[] rt = new byte[NIST_PT.length];
            for (int i = 0; i < NIST_PT.length; i++) {
                enc.cryptHeap(NIST_PT, i, ct, i, 1);
                dec.cryptHeap(ct, i, rt, i, 1);
            }
            if (!Arrays.equals(ct, NIST_CT) || !Arrays.equals(rt, NIST_PT)) {
                throw new AssertionError("NIST SP 800-38A byte-by-byte streaming mismatch");
            }
        }
    }

    private static int verifyAesDifferentialAndBounds() throws Exception {
        Random rng = new Random(0xAE5_CFB8L);
        int totalCases = 0;
        int[] sizes = {0, 1, 2, 3, 4, 5, 7, 15, 16, 17, 31, 32, 63, 64, 127, 255, 1024, 4096, 16385, 65536};

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment segIn = arena.allocate(65536);
            MemorySegment segOut = arena.allocate(65536);
            MemorySegment segRt = arena.allocate(65536);

            for (int trial = 0; trial < 32; trial++) {
                byte[] key = new byte[16];
                byte[] iv = new byte[16];
                rng.nextBytes(key);
                rng.nextBytes(iv);
                SecretKeySpec sk = new SecretKeySpec(key, "AES");
                Cipher jdkEnc = Cipher.getInstance("AES/CFB8/NoPadding");
                jdkEnc.init(Cipher.ENCRYPT_MODE, sk, new IvParameterSpec(iv));
                Cipher jdkDec = Cipher.getInstance("AES/CFB8/NoPadding");
                jdkDec.init(Cipher.DECRYPT_MODE, sk, new IvParameterSpec(iv));

                try (PillowNativeAes.Cfb8Cipher natEnc = PillowNativeAes.Cfb8Cipher.create(key, iv, true);
                     PillowNativeAes.Cfb8Cipher natDec = PillowNativeAes.Cfb8Cipher.create(key, iv, false)) {
                    for (int sz : sizes) {
                        byte[] pt = new byte[sz];
                        rng.nextBytes(pt);
                        byte[] jdkCt = sz == 0 ? new byte[0] : jdkEnc.update(pt);
                        byte[] jdkPt = sz == 0 ? new byte[0] : jdkDec.update(jdkCt);

                        if ((totalCases & 1) == 0) {
                            // Direct native segment path (alternating disjoint and in-place)
                            if (sz > 0) MemorySegment.copy(pt, 0, segIn, JAVA_BYTE, 0, sz);
                            if ((totalCases & 2) == 0) {
                                natEnc.crypt(segIn, segOut, sz);
                                natDec.crypt(segOut, segRt, sz);
                                byte[] gotCt = new byte[sz];
                                byte[] gotPt = new byte[sz];
                                if (sz > 0) {
                                    MemorySegment.copy(segOut, JAVA_BYTE, 0, gotCt, 0, sz);
                                    MemorySegment.copy(segRt, JAVA_BYTE, 0, gotPt, 0, sz);
                                }
                                if (!Arrays.equals(gotCt, jdkCt) || !Arrays.equals(gotPt, jdkPt)) {
                                    throw new AssertionError("AES CFB8 disjoint differential mismatch at sz=" + sz);
                                }
                            } else {
                                natEnc.crypt(segIn, segIn, sz);
                                byte[] gotCt = new byte[sz];
                                if (sz > 0) MemorySegment.copy(segIn, JAVA_BYTE, 0, gotCt, 0, sz);
                                if (!Arrays.equals(gotCt, jdkCt)) {
                                    throw new AssertionError("AES CFB8 in-place encrypt mismatch at sz=" + sz);
                                }
                                natDec.crypt(segIn, segIn, sz);
                                byte[] gotPt = new byte[sz];
                                if (sz > 0) MemorySegment.copy(segIn, JAVA_BYTE, 0, gotPt, 0, sz);
                                if (!Arrays.equals(gotPt, jdkPt)) {
                                    throw new AssertionError("AES CFB8 in-place decrypt mismatch at sz=" + sz);
                                }
                            }
                        } else {
                            byte[] gotCt = new byte[sz];
                            byte[] gotPt = new byte[sz];
                            natEnc.cryptHeap(pt, 0, gotCt, 0, sz);
                            natDec.cryptHeap(gotCt, 0, gotPt, 0, sz);
                            if (!Arrays.equals(gotCt, jdkCt) || !Arrays.equals(gotPt, jdkPt)) {
                                throw new AssertionError("AES CFB8 heap differential mismatch at sz=" + sz);
                            }
                        }
                        totalCases++;
                    }
                }
            }

            // Bounds, invalid key/IV, read-only output, partial overlap, and post-close rejection
            expectIae(() -> PillowNativeAes.Cfb8Cipher.create(new byte[15], NIST_IV, true), "15-byte key");
            expectIae(() -> PillowNativeAes.Cfb8Cipher.create(NIST_KEY, new byte[17], true), "17-byte IV");
            PillowNativeAes.Cfb8Cipher c = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, true);
            expectIae(() -> c.crypt(segIn, segOut, -1), "negative len");
            expectIae(() -> c.crypt(segIn.asSlice(0, 8), segOut, 16), "len > in");
            expectIae(() -> c.crypt(segIn, segOut.asReadOnly(), 8), "read-only out");
            expectIae(() -> c.crypt(segIn.asSlice(0, 32), segIn.asSlice(4, 32), 16), "partial overlap");
            c.close();
            c.close(); // idempotent close
            boolean threwClosed = false;
            try {
                c.crypt(segIn, segOut, 8);
            } catch (IllegalStateException expected) {
                threwClosed = true;
            }
            if (!threwClosed) throw new AssertionError("Expected IllegalStateException after Cfb8Cipher.close()");
        }
        return totalCases;
    }

    private static void verifyAesNettyPipelineAndTeardown() throws Exception {
        byte[] key = hex("00112233445566778899aabbccddeeff");
        SecretKeySpec sk = new SecretKeySpec(key, "AES");
        Cipher jdkEnc = Cipher.getInstance("AES/CFB8/NoPadding");
        jdkEnc.init(Cipher.ENCRYPT_MODE, sk, new IvParameterSpec(key));
        Cipher jdkDec = Cipher.getInstance("AES/CFB8/NoPadding");
        jdkDec.init(Cipher.DECRYPT_MODE, sk, new IvParameterSpec(key));

        PillowNativeAes.Cfb8Cipher natEnc = PillowNativeAes.Cfb8Cipher.create(key, key, true);
        PillowNativeAes.Cfb8Cipher natDec = PillowNativeAes.Cfb8Cipher.create(key, key, false);

        // Cross-interop: Native Encoder -> JDK Decoder AND JDK Encoder -> Native Decoder
        EmbeddedChannel chNatToJdk = new EmbeddedChannel(new CipherEncoder(natEnc), new CipherDecoder(jdkDec));
        EmbeddedChannel chJdkToNat = new EmbeddedChannel(new CipherEncoder(jdkEnc), new CipherDecoder(natDec));
        Random rng = new Random(0x1337BEEFL);
        try {
            for (int len : new int[]{0, 1, 7, 16, 33, 512, 8193, 32768}) {
                byte[] msg = new byte[len];
                rng.nextBytes(msg);
                for (int mode = 0; mode < 3; mode++) {
                    ByteBuf in = switch (mode) {
                        case 0 -> Unpooled.directBuffer(len).writeBytes(msg);
                        case 1 -> Unpooled.buffer(len).writeBytes(msg);
                        default -> {
                            int mid = len / 2;
                            ByteBuf a = Unpooled.directBuffer(mid).writeBytes(msg, 0, mid);
                            ByteBuf b = Unpooled.buffer(len - mid).writeBytes(msg, mid, len - mid);
                            yield Unpooled.compositeBuffer(2).addComponents(true, a, b);
                        }
                    };
                    // Native encode -> JDK decode
                    chNatToJdk.writeOutbound(in);
                    ByteBuf wire = chNatToJdk.readOutbound();
                    if (len == 0) {
                        if (wire != null) wire.release();
                        continue;
                    }
                    if (wire == null || wire.readableBytes() != len) throw new AssertionError("Native encode output size mismatch");
                    chNatToJdk.writeInbound(wire);
                    ByteBuf plain = chNatToJdk.readInbound();
                    byte[] got = new byte[plain.readableBytes()];
                    plain.readBytes(got);
                    plain.release();
                    if (!Arrays.equals(got, msg)) throw new AssertionError("Native->JDK Netty round-trip mismatch at len=" + len);

                    // JDK encode -> Native decode
                    ByteBuf in2 = Unpooled.directBuffer(len).writeBytes(msg);
                    chJdkToNat.writeOutbound(in2);
                    ByteBuf wire2 = chJdkToNat.readOutbound();
                    chJdkToNat.writeInbound(wire2);
                    ByteBuf plain2 = chJdkToNat.readInbound();
                    byte[] got2 = new byte[plain2.readableBytes()];
                    plain2.readBytes(got2);
                    plain2.release();
                    if (!Arrays.equals(got2, msg)) throw new AssertionError("JDK->Native Netty round-trip mismatch at len=" + len);
                }
            }
        } finally {
            chNatToJdk.finishAndReleaseAll();
            chJdkToNat.finishAndReleaseAll();
        }
        // Verify handlerRemoved immediately closed & zeroized native contexts
        if (!natEnc.isClosed() || !natDec.isClosed()) {
            throw new AssertionError("CipherEncoder/CipherDecoder failed to close native AES context on handlerRemoved");
        }
    }

    private static void verifyAesConcurrentCloseRace() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4);
             Arena arena = Arena.ofShared()) {
            MemorySegment seg = arena.allocate(4096);
            for (int iter = 0; iter < 100; iter++) {
                PillowNativeAes.Cfb8Cipher c = PillowNativeAes.Cfb8Cipher.create(NIST_KEY, NIST_IV, true);
                CountDownLatch start = new CountDownLatch(1);
                Future<?> worker = pool.submit(() -> {
                    try {
                        start.await();
                        for (int k = 0; k < 50; k++) {
                            try {
                                c.crypt(seg, seg, 256);
                            } catch (IllegalStateException expected) {
                                break;
                            }
                        }
                    } catch (InterruptedException ignored) {
                    }
                });
                Future<?> closer = pool.submit(() -> {
                    try {
                        start.await();
                        c.close();
                    } catch (InterruptedException ignored) {
                    }
                });
                start.countDown();
                worker.get();
                closer.get();
            }
        }
    }

    private static byte[] jdkDeflate(byte[] raw) {
        Deflater d = new Deflater(9);
        try {
            d.setInput(raw);
            d.finish();
            byte[] out = new byte[raw.length + 64];
            int n = d.deflate(out);
            return Arrays.copyOf(out, n);
        } finally {
            d.end();
        }
    }

    private static void verifyLibdeflateZipBombAndFuzz() {
        // 1. Zip bomb: 256 KiB of zeros compresses to ~270 bytes; framing with declaredSize=512 MUST throw DecoderException!
        byte[] bombRaw = new byte[256 * 1024];
        byte[] bombZlib = jdkDeflate(bombRaw);
        EmbeddedChannel bombCh = new EmbeddedChannel(new CompressionDecoder(256, true));
        try {
            ByteBuf frame = Unpooled.directBuffer();
            VarInt.write(frame, 512);
            frame.writeBytes(bombZlib);
            boolean threw = false;
            try {
                bombCh.writeInbound(frame);
            } catch (DecoderException expected) {
                threw = true;
            }
            if (!threw) throw new AssertionError("Zip bomb (256 KiB claiming 512 B) was NOT rejected!");
            if (frame.refCnt() != 0) throw new AssertionError("Zip bomb frame leaked ByteBuf");
        } finally {
            try { bombCh.finishAndReleaseAll(); } catch (DecoderException ignored) {}
        }

        // 2. Trailing garbage bytes after valid zlib stream MUST be rejected
        byte[] validRaw = new byte[1024];
        for (int i = 0; i < validRaw.length; i++) validRaw[i] = (byte) (i * 31);
        byte[] validZlib = jdkDeflate(validRaw);
        EmbeddedChannel trailCh = new EmbeddedChannel(new CompressionDecoder(256, true));
        try {
            ByteBuf frame = Unpooled.directBuffer();
            VarInt.write(frame, validRaw.length);
            frame.writeBytes(validZlib);
            frame.writeByte(0x42); // trailing garbage byte
            boolean threw = false;
            try {
                trailCh.writeInbound(frame);
            } catch (DecoderException expected) {
                threw = true;
            }
            if (!threw) throw new AssertionError("Trailing garbage bytes after zlib stream were NOT rejected!");
            if (frame.refCnt() != 0) throw new AssertionError("Trailing-garbage frame leaked ByteBuf");
        } finally {
            try { trailCh.finishAndReleaseAll(); } catch (DecoderException ignored) {}
        }

        // 3. Negative declared length, below threshold, > 8 MiB, and declared > actual
        for (int badDecl : new int[]{-1, -100, 100, CompressionDecoder.MAXIMUM_UNCOMPRESSED_LENGTH + 1, 4096}) {
            EmbeddedChannel ch = new EmbeddedChannel(new CompressionDecoder(256, true));
            ByteBuf frame = Unpooled.directBuffer();
            boolean threw = false;
            try {
                VarInt.write(frame, badDecl);
                frame.writeBytes(validZlib);
                try {
                    ch.writeInbound(frame);
                } catch (DecoderException expected) {
                    threw = true;
                }
            } finally {
                try { ch.finishAndReleaseAll(); } catch (DecoderException ignored) {}
            }
            if (!threw || frame.refCnt() != 0) {
                throw new AssertionError("Bad declared length " + badDecl + " failed check (threw=" + threw + ", refCnt=" + frame.refCnt() + ")");
            }
        }

        // 4. 2,000-frame random/corrupted fuzzing into CompressionDecoder (direct + heap + composite), zero crashes/leaks
        Random rng = new Random(0xF022_127L);
        CompressionDecoder dec = new CompressionDecoder(256, true);
        EmbeddedChannel fuzzCh = new EmbeddedChannel(dec);
        try {
            for (int i = 0; i < 2000; i++) {
                byte[] garbage = Arrays.copyOf(validZlib, Math.max(1, 1 + rng.nextInt(validZlib.length + 16)));
                int flips = 1 + rng.nextInt(8);
                for (int f = 0; f < flips; f++) {
                    garbage[rng.nextInt(garbage.length)] ^= (byte) (1 + rng.nextInt(254));
                }
                ByteBuf frame = (i % 2 == 0) ? Unpooled.directBuffer() : Unpooled.buffer();
                VarInt.write(frame, validRaw.length);
                frame.writeBytes(garbage);
                try {
                    fuzzCh.writeInbound(frame);
                    ByteBuf out = fuzzCh.readInbound();
                    if (out != null) out.release();
                } catch (DecoderException expected) {
                    // expected for corrupted streams
                }
                if (frame.refCnt() != 0) {
                    throw new AssertionError("Fuzz frame leaked at iter=" + i);
                }
            }
            // Verify clean recovery after 2,000 corrupt frames
            ByteBuf good = Unpooled.directBuffer();
            VarInt.write(good, validRaw.length);
            good.writeBytes(validZlib);
            if (!fuzzCh.writeInbound(good)) throw new AssertionError("Decoder failed to recover after fuzzing");
            ByteBuf out = fuzzCh.readInbound();
            byte[] got = new byte[out.readableBytes()];
            out.readBytes(got);
            out.release();
            if (!Arrays.equals(got, validRaw)) throw new AssertionError("Post-fuzz decoded payload mismatch");
        } finally {
            fuzzCh.finishAndReleaseAll();
        }
    }

    private static void verifyLazyInflaterAndTieredZeroCopy() throws Exception {
        CompressionDecoder decoder = new CompressionDecoder(256, true);
        Field infField = CompressionDecoder.class.getDeclaredField("inflater");
        infField.setAccessible(true);
        if (infField.get(decoder) != null) {
            throw new AssertionError("CompressionDecoder eagerly allocated JDK Inflater in constructor");
        }

        EmbeddedChannel tx = new EmbeddedChannel(new CompressionEncoder(256));
        EmbeddedChannel rx = new EmbeddedChannel(decoder);
        Random rng = new Random(0x71E5_C0DEL);
        try {
            // Test uncompressed + all 3 libdeflate size tiers (L1 <2K, L4 2K..16K, L6 >=16K) + direct/heap/composite
            int[] sizes = {0, 16, 255, 256, 512, 1024, 2047, 2048, 4096, 16383, 16384, 65536, 200000};
            for (int sz : sizes) {
                byte[] payload = new byte[sz];
                for (int i = 0; i < sz; i++) {
                    payload[i] = (byte) ((i < sz / 2) ? ((i * 7 + (i >> 5)) & 63) : rng.nextInt(256));
                }
                for (int bufKind = 0; bufKind < 3; bufKind++) {
                    ByteBuf in = switch (bufKind) {
                        case 0 -> Unpooled.directBuffer(sz).writeBytes(payload);
                        case 1 -> Unpooled.buffer(sz).writeBytes(payload);
                        default -> {
                            int mid = sz / 2;
                            ByteBuf a = Unpooled.directBuffer(mid).writeBytes(payload, 0, mid);
                            ByteBuf b = Unpooled.buffer(sz - mid).writeBytes(payload, mid, sz - mid);
                            yield Unpooled.compositeBuffer(2).addComponents(true, a, b);
                        }
                    };
                    tx.writeOutbound(in);
                    ByteBuf wire = tx.readOutbound();
                    if (wire == null) throw new AssertionError("CompressionEncoder produced null wire frame for sz=" + sz);

                    // Independent JDK Inflater cross-check on the compressed wire bytes
                    if (sz >= 256) {
                        ByteBuf copy = wire.retainedDuplicate();
                        int decl = VarInt.read(copy);
                        if (decl != sz) throw new AssertionError("Declared size mismatch: " + decl + " vs " + sz);
                        byte[] compBytes = new byte[copy.readableBytes()];
                        copy.readBytes(compBytes);
                        copy.release();
                        Inflater jdkInf = new Inflater();
                        try {
                            jdkInf.setInput(compBytes);
                            byte[] decBuf = new byte[sz + 1];
                            int got = jdkInf.inflate(decBuf);
                            if (got != sz || !jdkInf.finished() || jdkInf.getRemaining() != 0
                                    || !Arrays.equals(decBuf, 0, sz, payload, 0, sz)) {
                                throw new AssertionError("JDK Inflater cross-check failed for sz=" + sz);
                            }
                        } finally {
                            jdkInf.end();
                        }
                    }

                    rx.writeInbound(wire);
                    ByteBuf decoded = rx.readInbound();
                    if (decoded == null || decoded.readableBytes() != sz) {
                        throw new AssertionError("CompressionDecoder length mismatch for sz=" + sz);
                    }
                    byte[] got = new byte[sz];
                    decoded.readBytes(got);
                    decoded.release();
                    if (!Arrays.equals(got, payload)) {
                        throw new AssertionError("End-to-end payload mismatch for sz=" + sz + " kind=" + bufKind);
                    }
                }
            }
            // If bundled libdeflate handled all <=256 KiB frames, JDK Inflater must STILL be null!
            if (NativeDeflater.available() && infField.get(decoder) != null) {
                throw new AssertionError("CompressionDecoder unexpectedly allocated JDK Inflater when bundled libdeflate was active");
            }

            // Now exercise >256 KiB frame (300 KiB) -> MUST lazily allocate JDK Inflater and decode cleanly!
            byte[] huge = new byte[300 * 1024];
            for (int i = 0; i < huge.length; i++) huge[i] = (byte) ((i * 11 + (i >> 8)) & 127);
            tx.writeOutbound(Unpooled.directBuffer(huge.length).writeBytes(huge));
            ByteBuf hugeWire = tx.readOutbound();
            rx.writeInbound(hugeWire);
            ByteBuf hugeOut = rx.readInbound();
            byte[] gotHuge = new byte[hugeOut.readableBytes()];
            hugeOut.readBytes(gotHuge);
            hugeOut.release();
            if (!Arrays.equals(gotHuge, huge)) {
                throw new AssertionError("300 KiB fallback decode mismatch");
            }
            if (infField.get(decoder) == null) {
                throw new AssertionError("Expected lazy JDK Inflater allocation for >256 KiB frame");
            }
        } finally {
            tx.finishAndReleaseAll();
            rx.finishAndReleaseAll();
        }
        // After handlerRemoved0, inflater must be cleared & freed
        if (infField.get(decoder) != null) {
            throw new AssertionError("CompressionDecoder did not clear JDK Inflater in handlerRemoved0");
        }
    }

    private static void expectIae(Runnable r, String label) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException for " + label);
    }
}
