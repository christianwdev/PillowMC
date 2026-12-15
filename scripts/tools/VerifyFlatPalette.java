package net.minecraft.world.level.chunk;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.ReportedException;
import net.minecraft.core.IdMapper;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.ThreadingDetector;

/** Check both wire and Anvil encoding, including overwritten and unused entries. */
public final class VerifyFlatPalette {
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Object[] registry = new Object[65536];
        IdMapper<Object> ids = new IdMapper<>();
        for (int i = 0; i < registry.length; i++) ids.add(registry[i] = new Object());
        Strategy<Object> strategy = Strategy.createForBlockStates(ids);
        verifyUniform(registry, strategy, 15);
        verifyUniform(registry, Strategy.createForBiomes(ids), 3);
        verifyConcurrent(registry, strategy);
        verifyConflict(registry, strategy);
        verifySnapshot(registry, strategy, false);
        verifySnapshot(registry, strategy, true);
        verifyRows(registry, strategy);
        verifyWidePalettes(registry, ids, strategy);
        Random rng = new Random(54321);
        for (int count : new int[] {1, 2, 16, 17, 32, 33, 64, 65, 128, 129, 256, 257, 1024}) {
            for (int span : new int[] {1, 13, 4096}) {
                var reference = new PalettedContainer<>(registry[0], strategy);
                var staged = new PalettedContainer<>(registry[0], strategy);
                var order = new PalettedContainer.FlatPalette((short) 0);
                short[] cells = new short[4096];
                for (int i = 0; i < 16384; i++) {
                    int cell = rng.nextInt(span);
                    int id = ((i < count ? i : rng.nextInt(count)) * 40503) & 65535;
                    reference.setUnchecked(cell & 15, cell >>> 8, cell >> 4 & 15, registry[id]);
                    order.include((short) id, cells);
                    cells[cell] = (short) id;
                }
                staged.packFromFlatIds(cells, registry, order);
                if (!Arrays.equals(encode(reference), encode(staged))) {
                    throw new AssertionError("Wire mismatch for " + count + " states and " + span + " cells");
                }
                verifyStorage(staged, strategy);
            }
        }
        // Populate all sixteen IDs before overwriting. Cover uniform sections with
        // unused entries, opposite nibble orders, repeated rows and noisy data.
        for (int live = 1; live <= 16; ++live) {
            var section = new PalettedContainer<>(registry[0], strategy);
            for (int i = 0; i < 16; ++i) section.setUnchecked(i, 0, 0, registry[i]);
            for (int pattern = 0; pattern < 4; ++pattern) {
                for (int i = 0; i < 4096; ++i) {
                    int id = switch (pattern) {
                        case 0 -> i % live;
                        case 1 -> (i / 256) % live;
                        case 2 -> ((i & 1) == 0 ? i / 32 : i / 2) % live;
                        default -> rng.nextInt(live);
                    };
                    section.setUnchecked(i & 15, i >>> 8, i >> 4 & 15, registry[15 - id]);
                }
                verifyStorage(section, strategy);
            }
        }
        System.out.println("39 wire and 107 Anvil palette comparisons passed, including uniform copies and access conflicts, plus isolated save snapshots");
        if (Arrays.asList(args).contains("--bench")) benchmarkPacking(registry, strategy);
    }

    private static void verifySnapshot(Object[] entries, Strategy<Object> strategy, boolean compact) throws Exception {
        // Equal objects are distinct registry values. Duplicate IDs for the same
        // object must collapse. The first two input words need the same remap.
        Object a = new String("same"), b = new String("same");
        long[] words = new long[256];
        Arrays.fill(words, 0x3120312031203120L);
        words[255] = 0x0000000000000002L;
        if (!compact) {
            // Keep the original disposable-array ownership check on an uncompressed section.
            for (int i = 2; i < 255; i++) words[i] = (i & 3) | ((i & 12) << 2) | ((i & 48) << 4) | ((i & 192) << 6);
        }
        var live = PalettedContainer.unpackDirect(strategy, List.of(a, b, a, entries[4]), words);
        var snapshot = live.copy();
        if ((snapshot.packedRows() != null) != compact) throw new AssertionError("Unexpected snapshot representation");
        var field = PalettedContainer.class.getDeclaredField("data");
        field.setAccessible(true);
        long[] owned = ((PalettedContainer.Data<?>) field.get(snapshot)).storage().getRaw();
        if (owned == words) throw new AssertionError("Save aliases live storage");
        var expected = live.pack(strategy);
        long[] reference = expected.storage().orElseThrow().toArray();
        live.set(0, 0, 0, entries[99]);
        var packed = CompletableFuture.supplyAsync(() -> snapshot.takePackedSnapshot(strategy)).join();
        // A dictionary owns no flat array. getRaw must return an isolated expansion.
        if ((packed.rawStorage() == owned) == compact || packed.paletteEntries().size() != 3
                || packed.paletteEntries().get(0) != a || packed.paletteEntries().get(1) != b
                || !Arrays.equals(reference, packed.rawStorage())) throw new AssertionError("Snapshot reindexing");
        snapshot.set(0, 0, 0, entries[7]);
        if (live.get(0, 0, 0) != entries[99] || !Arrays.equals(reference, packed.rawStorage()))
            throw new AssertionError("Snapshot leaked into live section or saved NBT");
        var restored = PalettedContainer.unpackDirect(strategy, packed.paletteEntries(), packed.rawStorage());
        verifyStorage(restored, strategy);
        packed.rawStorage()[0] = 0;
        if (live.get(0, 0, 0) != entries[99]) throw new AssertionError("NBT mutation reached live chunk");
    }

    private static void verifyWidePalettes(Object[] entries, IdMapper<Object> ids, Strategy<Object> strategy) {
        Random random = new Random(63547);
        for (int bits = 5; bits <= 8; bits++) {
            int size = 1 << bits;
            int perWord = 64 / bits;
            for (boolean noisy : new boolean[]{false, true}) {
                var palette = new ArrayList<>(Arrays.asList(entries).subList(0, size));
                long[] raw = new long[(4095 / perWord) + 1];
                var plain = new PalettedContainer<>(entries[0], strategy);
                for (int i = 0; i < size; i++) plain.setUnchecked(i & 15, i >> 8, i >> 4 & 15, entries[i]);
                int[] counts = new int[size];
                for (int i = 0; i < 4096; i++) {
                    int id = noisy ? random.nextInt(size) : (i % perWord + i / perWord % 19) % size;
                    raw[i / perWord] |= (long) id << (i % perWord * bits);
                    counts[id]++;
                    plain.setUnchecked(i & 15, i >> 8, i >> 4 & 15, entries[id]);
                }
                var loaded = PalettedContainer.unpackDirect(strategy, palette, raw.clone());
                palette.clear();
                if (loaded == null || loaded.packedRows() != null) throw new AssertionError("Wrong wide representation");
                byte[] wire = encode(plain);
                if (wire.length != loaded.getSerializedSize() || !Arrays.equals(wire, encode(loaded)))
                    throw new AssertionError("Wide wire " + bits);
                for (int i = 0; i < 4096; i++) {
                    if (loaded.get(i) != plain.get(i)) throw new AssertionError("Wide read " + i);
                }
                loaded.count((v, n) -> counts[ids.getId(v)] -= n);
                if (!Arrays.equals(counts, new int[size])) throw new AssertionError("Wide histogram");
                verifyStorage(loaded, strategy);
                var copy = loaded.copy();
                var old = copy.getAndSet(3, 1, 2, entries[size - 1]);
                if (old != plain.getAndSet(3, 1, 2, entries[size - 1])) throw new AssertionError("Old wide value");
                copy.set(1, 1, 1, entries[size]);
                plain.set(1, 1, 1, entries[size]);
                if (!Arrays.equals(encode(plain), encode(copy)) || !Arrays.equals(encode(loaded), wire))
                    throw new AssertionError("Wide resize " + bits);
                verifyStorage(copy, strategy);
                var replaced = loaded.copy();
                var input = new FriendlyByteBuf(Unpooled.wrappedBuffer(wire));
                try {
                    replaced.read(input);
                    if (input.isReadable() || !Arrays.equals(encode(replaced), wire)) throw new AssertionError("Wide read");
                } finally { input.release(); }
                // High padding bits and the last partial word must survive unchanged on the wire.
                raw[raw.length - 1] |= Long.MIN_VALUE;
                var padded = PalettedContainer.unpackDirect(strategy, Arrays.asList(entries).subList(0, size), raw);
                wire[wire.length - 8] |= (byte) 128;
                if (!Arrays.equals(wire, encode(padded))) throw new AssertionError("Lost padding");
            }
        }
        Object a = new String("same"), b = new String("same");
        var list = List.of(a, b, a);
        var saved = new HashMapPalette<>(5, list);
        var twin = saved.copy();
        if (saved.getSize() != 3 || saved.valueFor(2) != a || saved.idFor(a, PaletteResize.noResizeExpected()) != 0
                || saved.idFor(b, PaletteResize.noResizeExpected()) != 1 || !saved.maybeHas(x -> x == b))
            throw new AssertionError("Palette identity");
        saved.idFor("new", PaletteResize.noResizeExpected());
        if (twin.getSize() != 3 || twin.valueFor(1) != b || saved.getSize() != 4)
            throw new AssertionError("Palette copy");
    }

    private static void verifyRows(Object[] entries, Strategy<Object> strategy) {
        List<Object> palette = Arrays.asList(entries).subList(0, 16);
        for (int count : new int[]{1, 2, 15, 63, 127, 128, 129, 159, 160, 161, 255, 256}) {
            long[] raw = new long[256];
            for (int r = 0; r < 256; r++) {
                long v = (r * 157) % count;
                raw[r] = v ^ (v << 32) ^ 0xfedcba9876543210L; // colliding Long.hashCode, signed words
            }
            var loaded = PalettedContainer.unpackDirect(strategy, palette, raw.clone());
            if ((loaded.packedRows() != null) != (count <= 160)) throw new AssertionError("Row threshold " + count);
            var plain = new PalettedContainer<>(entries[0], strategy);
            for (int i = 0; i < 16; i++) plain.setUnchecked(i,0,0,entries[i]);
            int[] counts = new int[16];
            for (int i = 0; i < 4096; i++) {
                int id = (int) (raw[i >> 4] >>> ((i & 15) * 4)) & 15;
                counts[id]++;
                plain.setUnchecked(i & 15, i >> 8, i >> 4 & 15, entries[id]);
                if (loaded.get(i) != entries[id]) throw new AssertionError("Row index " + i);
            }
            loaded.count((v, n) -> counts[palette.indexOf(v)] -= n);
            if (!Arrays.equals(counts, new int[16])) throw new AssertionError("Row histogram");
            byte[] wire = encode(plain);
            if (wire.length != loaded.getSerializedSize() || !Arrays.equals(wire, encode(loaded)))
                throw new AssertionError("Row wire " + count);
            FriendlyByteBuf direct = new FriendlyByteBuf(Unpooled.directBuffer());
            try {
                loaded.write(direct);
                byte[] bytes = new byte[direct.readableBytes()];
                direct.readBytes(bytes);
                if (!Arrays.equals(wire, bytes)) throw new AssertionError("Direct wire");
            } finally { direct.release(); }
            verifyStorage(loaded, strategy);
            var copy = loaded.copy();
            var replaced = loaded.copy();
            var input = new FriendlyByteBuf(Unpooled.wrappedBuffer(wire));
            try {
                replaced.read(input);
                if (input.isReadable() || !Arrays.equals(encode(replaced), wire)) throw new AssertionError("Row read");
            } finally { input.release(); }
            Object before = loaded.get(1,2,3);
            if (copy.getAndSet(1,2,3,entries[6]) != before || copy.get(1,2,3) != entries[6])
                throw new AssertionError("Previous block");
            var filled = loaded.copy();
            filled.fillWithExistingPalette(entries[2]);
            if (filled.get(15,15,15) != entries[2]) throw new AssertionError("Fill");
            var unchecked = loaded.copy();
            unchecked.setUnchecked(15,15,15,entries[7]);
            if (unchecked.get(4095) != entries[7]) throw new AssertionError("Unchecked write");
            var resize = loaded.copy();
            resize.set(0,0,0,entries[16]);
            plain.set(0,0,0,entries[16]);
            if (!Arrays.equals(encode(plain), encode(resize)) || !Arrays.equals(encode(loaded), wire))
                throw new AssertionError("Row snapshot or resize");
            verifyStorage(resize, strategy);
        }
        if (PalettedContainer.unpackDirect(strategy, palette, new long[255]) != null)
            throw new AssertionError("Short row data accepted");
    }

    private static void verifyUniform(Object[] entries, Strategy<Object> strategy, int max) throws ReflectiveOperationException {
        var original = new PalettedContainer<>(entries[0], strategy);
        var twin = PalettedContainer.unpackDirect(strategy, List.of(entries[0]), null);
        var copy = original.copy();
        var data = PalettedContainer.class.getDeclaredField("data");
        data.setAccessible(true);
        Object shared = data.get(original);
        if (shared != data.get(copy) || shared != data.get(twin))
            throw new AssertionError("Uniform containers duplicated their backing storage");
        byte[] expected = encode(original);
        var input = new FriendlyByteBuf(Unpooled.wrappedBuffer(encode(new PalettedContainer<>(entries[7], strategy))));
        try {
            copy.read(input);
            if (input.isReadable() || copy.get(max,max,max) != entries[7]) throw new AssertionError("Uniform read");
        } finally {
            input.release();
        }
        if (shared == data.get(copy) || original.get(0,0,0) != entries[0] || twin.get(max,max,max) != entries[0])
            throw new AssertionError("Reading a copy changed another section");
        if (twin.getAndSet(max,max,max,entries[2]) != entries[0] || twin.get(0,0,0) != entries[0])
            throw new AssertionError("Resize lost a uniform cell");
        twin.fillAll(entries[3]);
        var recreated = twin.recreate();
        twin.set(0,0,0,entries[4]);
        if (recreated.get(0,0,0) != entries[3] || !Arrays.equals(expected, encode(original)))
            throw new AssertionError("Mutation escaped into a different section");
        verifyStorage(original, strategy);
        verifyStorage(twin, strategy);
    }

    private static void verifyConcurrent(Object[] entries, Strategy<Object> strategy) {
        var jobs = new CompletableFuture<?>[8];
        for (int i = 0; i < jobs.length; i++) {
            int worker = i;
            jobs[i] = CompletableFuture.runAsync(() -> {
                for (int j = 0; j < 4096; j++) {
                    Object value = entries[(j * 31 + worker) & 4095];
                    var a = new PalettedContainer<>(value, strategy);
                    var b = a.copy();
                    b.set(0,0,0,entries[4096]);
                    if (a.get(0,0,0) != value || b.get(0,0,0) != entries[4096] || b.get(1,0,0) != value)
                        throw new AssertionError("Cache collision changed a section");
                }
            });
        }
        CompletableFuture.allOf(jobs).join();
    }

    private static void verifyConflict(Object[] entries, Strategy<Object> strategy) throws Exception {
        // Only the intentional crash report should be quiet. The harness rejects error logs.
        var logger = org.apache.logging.log4j.LogManager.getLogger(ThreadingDetector.class);
        var old = logger.getLevel();
        org.apache.logging.log4j.core.config.Configurator.setLevel(logger.getName(), org.apache.logging.log4j.Level.OFF);
        try {
            var section = new PalettedContainer<>(entries[0], strategy);
            var other = new AtomicReference<Throwable>();
            section.acquire();
            Thread contender = Thread.ofPlatform().daemon().start(() -> {
                try {
                    section.set(0,0,0,entries[1]);
                } catch (Throwable error) {
                    other.set(error);
                }
            });
            long until = System.nanoTime() + 5_000_000_000L;
            while (contender.isAlive() && contender.getState() != Thread.State.WAITING && System.nanoTime() < until)
                Thread.sleep(1);
            try {
                section.release();
                throw new AssertionError("Concurrent write went undetected");
            } catch (ReportedException expected) {
                contender.join(5000);
                if (contender.isAlive() || other.get() != expected || section.get(0,0,0) != entries[0])
                    throw new AssertionError("Lost crash report or concurrent write", other.get());
            }
        } finally {
            org.apache.logging.log4j.core.config.Configurator.setLevel(logger.getName(), old);
        }
    }

    // Let the output escape as it does when added to a real section's NBT.
    private static volatile PalettedContainer.FastPacked<Object> packed;

    private static void benchmarkPacking(Object[] registry, Strategy<Object> strategy) {
        var sections = new ArrayList<PalettedContainer<Object>>();
        Random random = new Random(561);
        for (int j = 0; j < 256; ++j) {
            int states = 2 << (j % 4);
            var section = new PalettedContainer<>(registry[0], strategy);
            for (int i = 0; i < 4096; ++i) {
                int id = switch (j / 64) {
                    case 0 -> (i / 256) % states;
                    case 1 -> random.nextInt(24) == 0 ? random.nextInt(states) : 1;
                    case 2 -> random.nextInt(4) == 0 ? random.nextInt(states) : 1;
                    default -> random.nextInt(states);
                };
                section.setUnchecked(i & 15, i >>> 8, i >> 4 & 15, registry[id]);
            }
            verifyStorage(section, strategy);
            sections.add(section);
        }
        // Visit every section 256 times, consuming a different word per pass.
        long[] nanos = new long[5];
        long checksum = 0;
        for (int run = -2; run < nanos.length; ++run) {
            long sum = 0;
            long start = System.nanoTime();
            for (int i = 0; i < 65536; ++i) {
                var result = sections.get(i & 255).packFast(strategy);
                packed = result;
                sum += result.rawStorage()[i >>> 8];
            }
            long elapsed = System.nanoTime() - start;
            if (run >= 0) nanos[run] = elapsed / 65536;
            if (run != -2 && sum != checksum) throw new AssertionError("Packing checksum changed");
            checksum = sum;
        }
        System.out.println("Packing ns/section " + Arrays.toString(nanos) + " checksum " + checksum);
    }

    private static void verifyStorage(PalettedContainer<Object> section, Strategy<Object> strategy) {
        var reference = section.pack(strategy);
        var fast = section.packFast(strategy);
        var snapshot = section.copy().takePackedSnapshot(strategy);
        long[] words = reference.storage().map(stream -> stream.toArray()).orElse(null);
        if (!reference.paletteEntries().equals(fast.paletteEntries()) || !Arrays.equals(words, fast.rawStorage())
                || !reference.paletteEntries().equals(snapshot.paletteEntries()) || !Arrays.equals(words, snapshot.rawStorage())) {
            throw new AssertionError("Anvil mismatch for " + reference.paletteEntries().size() + " live states");
        }
    }

    private static byte[] encode(PalettedContainer<Object> container) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            container.write(buffer);
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.readBytes(bytes);
            return bytes;
        } finally {
            buffer.release();
        }
    }
}
