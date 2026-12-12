package net.minecraft.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public final class VerifyPacketCompression {
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final java.util.concurrent.atomic.AtomicInteger different = new java.util.concurrent.atomic.AtomicInteger();

    private static byte[] reference(byte[] input, int threshold) {
        var result = new ByteArrayOutputStream();
        int length = input.length < threshold ? 0 : input.length;
        while (length >= 128) {
            result.write(length | 128);
            length >>>= 7;
        }
        result.write(length);
        if (input.length < threshold) {
            result.writeBytes(input);
        } else {
            byte[] scratch = new byte[8192];
            try (var compressor = new Deflater()) {
                compressor.setInput(input);
                compressor.finish();
                while (!compressor.finished()) {
                    int n = compressor.deflate(scratch);
                    result.write(scratch, 0, n);
                }
            }
        }
        return result.toByteArray();
    }

    private static ByteBuf input(byte[] data, int kind) {
        int len = data.length;
        return switch (kind) {
            case 0 -> Unpooled.buffer(len + 16).writeZero(7).writeBytes(data).readerIndex(7);
            case 1 -> Unpooled.directBuffer(len + 16).writeZero(5).writeBytes(data).readerIndex(5);
            case 2 -> Unpooled.buffer(len + 20).writeZero(11).writeBytes(data).slice(8, len + 3).readerIndex(3);
            case 3 -> Unpooled.wrappedBuffer(data).asReadOnly();
            case 4 -> Unpooled.wrappedBuffer(Unpooled.wrappedBuffer(data, 0, len / 2),
                    Unpooled.directBuffer(len - len / 2).writeBytes(data, len / 2, len - len / 2));
            default -> throw new AssertionError();
        };
    }

    private static void check(CompressionEncoder encoder, byte[] data, int kind, int threshold,
                              boolean exact) throws Exception {
        encoder.setThreshold(threshold);
        if (encoder.getThreshold() != threshold) throw new AssertionError("Threshold changed");
        ByteBuf source = input(data, kind);
        ByteBuf target = Unpooled.buffer(1).writeByte(42);
        try {
            encoder.encode(null, source, target);
            if (source.isReadable() || target.readByte() != 42) throw new AssertionError("Invalid buffer indices");
            byte[] bytes = new byte[target.readableBytes()];
            target.getBytes(target.readerIndex(), bytes);
            if (!Arrays.equals(bytes, reference(data, threshold))) {
                if (exact || data.length < 1024 || data.length > 131072)
                    throw new AssertionError("Different compressed bytes for kind=" + kind + " length=" + data.length);
                different.incrementAndGet();
            }
            int n = VarInt.read(target);
            byte[] payload = new byte[target.readableBytes()];
            target.readBytes(payload);
            if (data.length < threshold) {
                if (n != 0 || !Arrays.equals(data, payload)) throw new AssertionError("Changed raw packet");
            } else {
                if (n != data.length) throw new AssertionError("Wrong length");
                try (var inflater = new Inflater()) {
                    inflater.setInput(payload);
                    byte[] copy = new byte[n + 1];
                    if (inflater.inflate(copy) != n || !inflater.finished() || inflater.getRemaining() != 0
                            || !Arrays.equals(data, 0, n, copy, 0, n)) throw new AssertionError("Bad zlib stream");
                }
            }
        } finally {
            source.release();
            target.release();
        }
    }

    private static void failedWrite(CompressionEncoder encoder, Random random, boolean exact) throws Exception {
        // The second frame must never inherit deflate state from a failed downstream write.
        byte[] data = new byte[131073];
        random.nextBytes(data);
        ByteBuf source = input(data, 1);
        ByteBuf target = Unpooled.buffer(4, 4);
        try {
            encoder.encode(null, source, target);
            throw new AssertionError("Write exceeded fixed capacity");
        } catch (IndexOutOfBoundsException expected) {
            if (source.isReadable() || target.writerIndex() != 3) throw new AssertionError("Failed before deflate");
        } finally {
            target.release();
            source.release();
        }
        check(encoder, new byte[257], 1, 256, exact);
    }

    private static int cases(int seed, boolean exact) throws Exception {
        int count = 0;
        var random = new Random(seed);
        var encoder = new CompressionEncoder(256);
        var channel = new EmbeddedChannel(encoder);
        try {
            for (int len : new int[]{0,1,127,128,255,256,257,8191,8192,8193,32768,65536,131071,131072,131073}) {
                byte[] bytes = new byte[len];
                for (int type = 0; type < 2; type++) {
                    if (type == 1) random.nextBytes(bytes);
                    for (int kind = 0; kind < 5; kind++) {
                        check(encoder, bytes, kind, 256, exact);
                        check(encoder, bytes, kind, 0, exact);
                        count += 2;
                    }
                }
            }
            if (seed == 0) {
                check(encoder, new byte[LIMIT], 1, 256, exact);
                var large = Unpooled.buffer(LIMIT + 1).writeZero(LIMIT + 1);
                ByteBuf out = Unpooled.buffer();
                try {
                    encoder.encode(null, large, out);
                    throw new AssertionError("Accepted oversized packet");
                } catch (IllegalArgumentException expected) {
                    if (large.readerIndex() != 0 || out.isReadable()) throw new AssertionError("Consumed oversized input");
                } finally {
                    large.release();
                    out.release();
                }
            }
            if (!Boolean.getBoolean("pillow.test.stock")) failedWrite(encoder, random, exact);
            if (!channel.writeOutbound(input(new byte[9000], 1))) throw new AssertionError("Missing outbound");
            ByteBuf message = channel.readOutbound();
            message.release();
            channel.pipeline().remove(encoder);
        } finally {
            channel.finishAndReleaseAll();
        }
        return count;
    }

    private static void profile(Path path, boolean exact) throws Exception {
        var inputs = new ArrayList<ByteBuf>();
        var output = Unpooled.directBuffer(262144);
        var encoder = new CompressionEncoder(256);
        var channel = new EmbeddedChannel(encoder);
        try (var file = new DataInputStream(Files.newInputStream(path))) {
            for (int i = 0; i < 225; i++) {
                int n = file.readInt();
                if (n < 256 || n > LIMIT) throw new AssertionError("Invalid corpus length");
                byte[] bytes = new byte[n];
                file.readFully(bytes);
                check(encoder, bytes, 1, 256, exact);
                inputs.add(Unpooled.directBuffer(n).writeBytes(bytes));
            }
            if (file.read() != -1) throw new AssertionError("Unexpected extra data");
            if (!exact && different.get() == 0) throw new AssertionError("No native output observed");
            var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            for (int pass = -1; pass < 5; pass++) {
                long total = 0, allocated = bean.getCurrentThreadAllocatedBytes(), cpu = bean.getCurrentThreadCpuTime();
                long start = System.nanoTime();
                for (int round = 0; round < 12; round++) for (var source : inputs) {
                    encoder.encode(null, source.readerIndex(0), output.clear());
                    if (source.isReadable()) throw new AssertionError("Incomplete input");
                    total += output.readableBytes();
                }
                long elapsed = System.nanoTime() - start;
                cpu = bean.getCurrentThreadCpuTime() - cpu;
                allocated = bean.getCurrentThreadAllocatedBytes() - allocated;
                System.out.println("ZLIB pass=" + pass + " packets=2700 bytes=" + total + " ns=" + elapsed
                    + " cpu_ns=" + cpu + " allocated=" + allocated);
            }
        } finally {
            for (var input : inputs) input.release();
            output.release();
            channel.finishAndReleaseAll();
        }
    }

    public static void main(String[] args) throws Exception {
        boolean exact = !Boolean.getBoolean("pillow.test.nativePackets");
        if (args.length == 1) {
            profile(Path.of(args[0]), exact);
            return;
        }
        try (var pool = Executors.newFixedThreadPool(4)) {
            int total = 0;
            var results = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 4; i++) {
                int seed = i;
                results.add(pool.submit(() -> cases(seed, exact)));
            }
            for (var result : results) total += result.get();
            if (!exact && different.get() == 0) throw new AssertionError("No native output observed");
            System.out.println("Verified " + total + " compression cases, limit and pipeline removal, exact=" + exact);
        }
    }
}
