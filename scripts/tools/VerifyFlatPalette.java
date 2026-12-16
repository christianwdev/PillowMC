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
        verifyCompactLinear(registry, ids, strategy);
        verifyWidePalettes(registry, ids, strategy);
        verifyBitStorageKernels();
        verifyReentrantScratchIsolation(registry, strategy);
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
        // Use a 10-entry 4-bit LinearPalette (indices 0..9) so both uncompressed fast4BitRaw reuse
        // and 4-bit PackedRows isolation remain exercised alongside duplicate-entry collapsing (a, b, a).
        var paletteList = List.of(a, b, a, entries[4], entries[5], entries[6], entries[7], entries[8], entries[9], entries[10]);
        var live = PalettedContainer.unpackDirect(strategy, paletteList, words);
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
        // Wave 12: verify packFourBitPackedRows collapses uniform-after-overwrite PackedRows to null rawStorage
        long[] uniformWords = new long[256];
        Arrays.fill(uniformWords, 0x5555555555555555L);
        var uniformPackedRows = PalettedContainer.unpackDirect(strategy, palette, uniformWords);
        if (uniformPackedRows == null || uniformPackedRows.packedRows() == null)
            throw new AssertionError("Expected PackedRows for uniform multi-entry palette");
        var fastUniform = uniformPackedRows.takePackedSnapshot(strategy);
        if (fastUniform.rawStorage() != null || fastUniform.paletteEntries().size() != 1
                || fastUniform.paletteEntries().get(0) != entries[5])
            throw new AssertionError("packFourBitPackedRows failed to collapse uniform PackedRows to null storage");
    }

    private static void verifyCompactLinear(Object[] entries, IdMapper<Object> ids, Strategy<Object> strategy) throws Exception {
        // Verify 1/2/3-bit CompactLinear block containers (both PackedRows and SimpleBitStorage, power-of-2 & non-power-of-2 sizes)
        // produce byte-exact 4-bit Vanilla wire packets, 4-bit Anvil disk storage, and Vanilla-identical post-resize wire bytes.
        var dataField = PalettedContainer.class.getDeclaredField("data");
        dataField.setAccessible(true);
        Random rng = new Random(150015L);
        for (int palSize : new int[]{2, 3, 4, 5, 6, 7, 8}) {
            int bits = palSize <= 2 ? 1 : palSize <= 4 ? 2 : 3;
            List<Object> pal = Arrays.asList(entries).subList(0, palSize);
            for (boolean noisy : new boolean[]{false, true}) {
                // Build canonical 4-bit disk raw array
                long[] raw4 = new long[256];
                int[] expectedCells = new int[4096];
                int[] expectedCounts = new int[palSize];
                for (int i = 0; i < 4096; ++i) {
                    int id = noisy ? rng.nextInt(palSize) : ((i >>> 8) + (i & 1)) % palSize;
                    expectedCells[i] = id;
                    expectedCounts[id]++;
                    raw4[i >>> 4] |= ((long) id) << ((i & 15) << 2);
                }
                var loaded = PalettedContainer.unpackDirect(strategy, pal, raw4.clone());
                if (loaded == null) {
                    throw new AssertionError("CompactLinear unpackDirect returned null for palSize=" + palSize);
                }
                if (loaded.bitsPerEntry() != bits) {
                    throw new AssertionError("Expected CompactLinear bits=" + bits + " for palSize=" + palSize + ", got " + loaded.bitsPerEntry());
                }
                Object storageObj = ((PalettedContainer.Data<?>) dataField.get(loaded)).storage();
                if (noisy && !(storageObj instanceof net.minecraft.util.SimpleBitStorage)) {
                    throw new AssertionError("Expected SimpleBitStorage for noisy palSize=" + palSize + ", got " + storageObj.getClass());
                }
                if (!noisy && !(storageObj instanceof PalettedContainer.PackedRows)) {
                    throw new AssertionError("Expected PackedRows for compressible palSize=" + palSize + ", got " + storageObj.getClass());
                }
                // Verify every single one of 4096 cells (including index >= 2540 for 3-bit div21)
                for (int i = 0; i < 4096; ++i) {
                    if (loaded.get(i) != entries[expectedCells[i]]) {
                        throw new AssertionError("CompactLinear get mismatch palSize=" + palSize + " noisy=" + noisy + " idx=" + i);
                    }
                }
                // Verify count() histogram
                int[] gotCounts = new int[palSize];
                loaded.count((v, c) -> gotCounts[pal.indexOf(v)] += c);
                if (!Arrays.equals(expectedCounts, gotCounts)) {
                    throw new AssertionError("CompactLinear count mismatch palSize=" + palSize + " noisy=" + noisy);
                }
                // Build expected Vanilla 4-bit wire packet explicitly
                FriendlyByteBuf refBuf = new FriendlyByteBuf(Unpooled.buffer());
                byte[] refWire;
                try {
                    refBuf.writeByte(4);
                    refBuf.writeVarInt(palSize);
                    for (int p = 0; p < palSize; ++p) refBuf.writeVarInt(ids.getId(pal.get(p)));
                    refBuf.writeFixedSizeLongArray(raw4);
                    refWire = new byte[refBuf.readableBytes()];
                    refBuf.readBytes(refWire);
                } finally {
                    refBuf.release();
                }
                byte[] heapWire = encode(loaded);
                if (loaded.getSerializedSize() != refWire.length || !Arrays.equals(refWire, heapWire)) {
                    throw new AssertionError("CompactLinear heap wire mismatch palSize=" + palSize + " noisy=" + noisy);
                }
                FriendlyByteBuf direct = new FriendlyByteBuf(Unpooled.directBuffer());
                try {
                    loaded.write(direct);
                    byte[] directWire = new byte[direct.readableBytes()];
                    direct.readBytes(directWire);
                    if (!Arrays.equals(refWire, directWire)) {
                        throw new AssertionError("CompactLinear direct wire mismatch palSize=" + palSize + " noisy=" + noisy);
                    }
                } finally {
                    direct.release();
                }
                // Round-trip wire read() back into a fresh container
                var decoded = new PalettedContainer<>(entries[0], strategy);
                FriendlyByteBuf in = new FriendlyByteBuf(Unpooled.wrappedBuffer(heapWire));
                try {
                    decoded.read(in);
                    if (in.isReadable() || !Arrays.equals(refWire, encode(decoded))) {
                        throw new AssertionError("CompactLinear wire read roundtrip mismatch palSize=" + palSize);
                    }
                } finally {
                    in.release();
                }
                // Verify Codec unpack() and copyCompacted() roundtrip + independent Anvil 4-bit storage assertions
                var packed = loaded.pack(strategy);
                if (packed.bitsPerEntry() != 4 || packed.paletteEntries().size() != palSize) {
                    throw new AssertionError("CompactLinear pack bits/palette mismatch for palSize=" + palSize);
                }
                long[] packedWords = packed.storage().orElseThrow().toArray();
                if (packedWords.length != 256) {
                    throw new AssertionError("CompactLinear Anvil storage must be 256 4-bit longs, got " + packedWords.length);
                }
                // Independently verify every packed 4-bit nibble maps back to the exact expected entry
                List<Object> packedPal = packed.paletteEntries();
                for (int i = 0; i < 4096; ++i) {
                    int pid = (int) ((packedWords[i >>> 4] >>> ((i & 15) << 2)) & 0xFL);
                    if (pid >= packedPal.size() || packedPal.get(pid) != entries[expectedCells[i]]) {
                        throw new AssertionError("CompactLinear Anvil 4-bit cell mismatch palSize=" + palSize + " idx=" + i);
                    }
                }
                var codecLoaded = PalettedContainer.unpack(strategy, loaded.pack(strategy)).getOrThrow();
                if (codecLoaded.bitsPerEntry() != bits) {
                    throw new AssertionError("CompactLinear Codec unpack bits mismatch palSize=" + palSize);
                }
                for (int i = 0; i < 4096; ++i) {
                    if (codecLoaded.get(i) != entries[expectedCells[i]]) {
                        throw new AssertionError("CompactLinear Codec unpack cell mismatch palSize=" + palSize + " idx=" + i);
                    }
                }
                var compacted = loaded.copyCompacted();
                if (compacted.bitsPerEntry() != bits || !Arrays.equals(encode(codecLoaded), encode(compacted))) {
                    throw new AssertionError("CompactLinear copyCompacted mismatch palSize=" + palSize);
                }
                // When palette entries appear in canonical 0..palSize-1 order, wire bytes match loaded byte-for-byte too
                if (!noisy && !Arrays.equals(encode(loaded), encode(codecLoaded))) {
                    throw new AssertionError("CompactLinear canonical wire roundtrip mismatch palSize=" + palSize);
                }
                verifyStorage(loaded, strategy);
                // Verify resize out of CompactLinear (up through 5-bit HashMapPalette) matches Vanilla wire bytes
                var grown = loaded.copy();
                var vanillaRef = decoded.copy(); // decoded via wire read() is standard 4-bit FOUR_BITS_LINEAR
                for (int next = palSize; next <= 17; ++next) {
                    grown.set(next & 15, next >>> 8, (next >>> 4) & 15, entries[next]);
                    vanillaRef.set(next & 15, next >>> 8, (next >>> 4) & 15, entries[next]);
                    if (!Arrays.equals(encode(vanillaRef), encode(grown))) {
                        throw new AssertionError("CompactLinear post-resize wire mismatch at palSize=" + palSize + " -> " + next);
                    }
                }
                for (int i = 18; i < 4096; ++i) {
                    if (grown.get(i) != entries[expectedCells[i]]) {
                        throw new AssertionError("CompactLinear resize corrupted untouched cell " + i);
                    }
                }
            }
        }
        // Verify exact PackedRows compression thresholds for 1/2/3-bit (32/33, 80/81, 128/129 unique words)
        int[][] compactThresholds = {{1, 2, 64, 32}, {2, 4, 128, 80}, {3, 8, 196, 128}};
        for (int[] spec : compactThresholds) {
            int bits = spec[0], palSize = spec[1], wordCount = spec[2], limit = spec[3];
            int perWord = 64 / bits;
            List<Object> pal = Arrays.asList(entries).subList(0, palSize);
            for (int unique : new int[]{limit, limit + 1}) {
                long[] raw4 = new long[256];
                for (int w = 0; w < wordCount; ++w) {
                    int pat = w % unique;
                    int cellStart = w * perWord;
                    int cellEnd = Math.min(4096, cellStart + perWord);
                    for (int idx = cellStart, slot = 0; idx < cellEnd; ++idx, ++slot) {
                        int val = (slot < 10) ? ((pat >>> (slot * bits)) & (palSize - 1)) : 0;
                        raw4[idx >>> 4] |= ((long) val) << ((idx & 15) << 2);
                    }
                }
                var c = PalettedContainer.unpackDirect(strategy, pal, raw4);
                Object st = ((PalettedContainer.Data<?>) dataField.get(c)).storage();
                boolean isPacked = st instanceof PalettedContainer.PackedRows;
                if (isPacked != (unique <= limit)) {
                    throw new AssertionError("CompactRows threshold mismatch bits=" + bits + " unique=" + unique + " isPacked=" + isPacked);
                }
            }
        }
        // Verify byte-exact Vanilla wire parity when a full compact palette with overwritten entries grows to 4-bit:
        // Load [A, B], overwrite all A with B, then introduce C -> must retain [A, B, C] just like Vanilla FOUR_BITS_LINEAR!
        long[] abWords = new long[256];
        abWords[0] = 0x0000000000000000L; // cell 0 = A (0), all others = B (1)
        for (int w = 0; w < 256; ++w) abWords[w] = 0x1111111111111111L;
        abWords[0] &= ~0xFL; // cell 0 = A (0)
        var compactAb = PalettedContainer.unpackDirect(strategy, List.of(entries[10], entries[11]), abWords);
        var vanillaAb = new PalettedContainer<>(entries[0], strategy);
        FriendlyByteBuf abIn = new FriendlyByteBuf(Unpooled.wrappedBuffer(encode(compactAb)));
        try {
            vanillaAb.read(abIn); // standard FOUR_BITS_LINEAR with [entries[10], entries[11]]
        } finally {
            abIn.release();
        }
        compactAb.set(0, 0, 0, entries[11]); // overwrite last A with B
        vanillaAb.set(0, 0, 0, entries[11]);
        compactAb.set(1, 0, 0, entries[12]); // introduce C -> promotes CompactLinear(1,4) -> FOUR_BITS_LINEAR
        vanillaAb.set(1, 0, 0, entries[12]);
        if (!Arrays.equals(encode(vanillaAb), encode(compactAb))) {
            throw new AssertionError("CompactLinear growth with overwritten entries diverged from Vanilla wire bytes");
        }
        // Verify out-of-range index in 4-bit disk array throws MissingPaletteEntryException on unpackDirect and fails Codec unpack
        long[] badRaw = new long[256];
        badRaw[100] = 0x2L; // index 2 is out of bounds for 2-entry palette
        boolean threwMissing = false;
        try {
            PalettedContainer.unpackDirect(strategy, List.of(entries[0], entries[1]), badRaw);
        } catch (MissingPaletteEntryException expected) {
            threwMissing = true;
        }
        if (!threwMissing) {
            throw new AssertionError("CompactLinear unpackDirect must throw MissingPaletteEntryException on out-of-range disk index");
        }
        var badCodec = PalettedContainer.unpack(strategy,
                new PalettedContainerRO.PackedData<>(List.of(entries[0], entries[1]), java.util.Optional.of(Arrays.stream(badRaw)), 4));
        if (badCodec.isSuccess()) {
            throw new AssertionError("CompactLinear Codec unpack must reject out-of-range disk palette index");
        }
        // Verify duplicate-object identity collapsing in 2-bit CompactLinear takePackedSnapshot
        Object da = new String("dup"), db = new String("dup");
        long[] dupWords = new long[256];
        Arrays.fill(dupWords, 0x3120312031203120L);
        var dupLive = PalettedContainer.unpackDirect(strategy, List.of(da, db, da, entries[4]), dupWords);
        if (dupLive == null || dupLive.bitsPerEntry() != 2) {
            throw new AssertionError("Expected 2-bit CompactLinear for 4-entry duplicate palette");
        }
        var dupSnap = dupLive.copy().takePackedSnapshot(strategy);
        if (dupSnap.paletteEntries().size() != 3 || dupSnap.paletteEntries().get(0) != da
                || dupSnap.paletteEntries().get(1) != db || dupSnap.rawStorage() == null || dupSnap.rawStorage().length != 256) {
            throw new AssertionError("CompactLinear duplicate collapse mismatch");
        }
        // Verify duplicate-slot promotion wire parity: [A, B, A, C] + D -> must retain
        // all 5 slots [A, B, A, C, D] matching Vanilla FOUR_BITS_LINEAR wire bytes!
        var dupRegLive = PalettedContainer.unpackDirect(strategy, List.of(entries[10], entries[11], entries[10], entries[12]), dupWords);
        if (dupRegLive == null || dupRegLive.bitsPerEntry() != 2) {
            throw new AssertionError("Expected 2-bit CompactLinear for registered duplicate palette");
        }
        var dupVanilla = new PalettedContainer<>(entries[0], strategy);
        FriendlyByteBuf dupIn = new FriendlyByteBuf(Unpooled.wrappedBuffer(encode(dupRegLive)));
        try {
            dupVanilla.read(dupIn);
        } finally {
            dupIn.release();
        }
        var dupGrown = dupRegLive.copy();
        dupGrown.set(0, 0, 0, entries[13]);
        dupVanilla.set(0, 0, 0, entries[13]);
        if (!Arrays.equals(encode(dupVanilla), encode(dupGrown))) {
            throw new AssertionError("CompactLinear duplicate-slot promotion diverged from Vanilla wire bytes");
        }
        // Verify 26.4 4096-entry biome container: a 4-bit biome PackedRows with only 2 live biomes MUST narrow to 1-bit (64 longs) on packFast!
        Strategy<Object> biomeStrategy = Strategy.createForBiomes(ids);
        if (biomeStrategy.entryCount() == 4096) {
            var biomeContainer = new PalettedContainer<>(entries[0], biomeStrategy);
            for (int p = 0; p < 10; ++p) {
                biomeContainer.setUnchecked(p, 0, 0, entries[p]);
            }
            // Overwrite all 4096 cells with only 2 live biomes (indices 0 and 1) and bulk-pack if available (26.4)
            int[] biomeIds = new int[4096];
            for (int i = 0; i < 4096; ++i) {
                biomeIds[i] = (i >>> 8) & 1;
            }
            try {
                var packIdsM = PalettedContainer.class.getMethod("packIdsUnchecked", int[].class);
                packIdsM.invoke(biomeContainer, (Object) biomeIds);
            } catch (NoSuchMethodException ignored) {
                for (int i = 0; i < 4096; ++i) {
                    biomeContainer.setUnchecked(i & 15, i >>> 8, (i >> 4) & 15, entries[biomeIds[i]]);
                }
            }
            Object biomeStorage = ((PalettedContainer.Data<?>) dataField.get(biomeContainer)).storage();
            if (!(biomeStorage instanceof PalettedContainer.PackedRows)) {
                throw new AssertionError("Expected compressible 4-bit 26.4 biome container to pack into PackedRows");
            }
            var biomeFast = biomeContainer.packFast(biomeStrategy);
            var biomeRef = biomeContainer.pack(biomeStrategy);
            if (biomeRef.bitsPerEntry() != 1 || biomeFast.paletteEntries().size() != 2
                    || biomeFast.rawStorage() == null || biomeFast.rawStorage().length != 64) {
                throw new AssertionError("26.4 4-bit biome PackedRows with 2 live biomes must narrow to 64 1-bit longs, got len="
                        + (biomeFast.rawStorage() == null ? "null" : biomeFast.rawStorage().length));
            }
            verifyStorage(biomeContainer, biomeStrategy);
        }
    }

    private static void verifyBitStorageKernels() {
        Random rng = new Random(110019L);
        for (int bits : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9}) {
            int maxVal = (1 << bits) - 1;
            // Covers partial last words, 4-bit SIMD 64-word threshold (1008 < 1024 == 64*16 < 1027), and 4096/4099
            for (int sz : new int[]{1, 7, 15, 16, 17, 64, 1008, 1024, 1027, 4096, 4099}) {
                int[] src = new int[sz];
                int[] expectedCounts = new int[1 << bits];
                for (int i = 0; i < sz; ++i) {
                    int v = rng.nextInt(maxVal + 1);
                    src[i] = v;
                    expectedCounts[v]++;
                }
                net.minecraft.util.SimpleBitStorage sbs = new net.minecraft.util.SimpleBitStorage(bits, sz, src);
                int[] unpacked = new int[sz];
                sbs.unpack(unpacked);
                for (int i = 0; i < sz; ++i) {
                    if (unpacked[i] != src[i] || sbs.get(i) != src[i]) {
                        throw new AssertionError("SimpleBitStorage roundtrip mismatch bits=" + bits + " sz=" + sz + " i=" + i);
                    }
                }
                int[] oversized = new int[sz + 7];
                Arrays.fill(oversized, -42);
                sbs.unpack(oversized);
                for (int i = 0; i < sz; ++i) {
                    if (oversized[i] != src[i]) {
                        throw new AssertionError("SimpleBitStorage oversized unpack mismatch bits=" + bits + " sz=" + sz + " i=" + i);
                    }
                }
                for (int i = sz; i < oversized.length; ++i) {
                    if (oversized[i] != -42) {
                        throw new AssertionError("SimpleBitStorage unpack overwrote tail at " + i);
                    }
                }
                if (sz > 1) {
                    boolean threw = false;
                    try {
                        sbs.unpack(new int[sz - 1]);
                    } catch (ArrayIndexOutOfBoundsException expected) {
                        threw = true;
                    }
                    if (!threw) {
                        throw new AssertionError("SimpleBitStorage.unpack accepted short destination bits=" + bits + " sz=" + sz);
                    }
                }
                int[] gotCounts = new int[1 << bits];
                sbs.countEntries(gotCounts);
                if (!Arrays.equals(expectedCounts, gotCounts)) {
                    throw new AssertionError("SimpleBitStorage countEntries mismatch bits=" + bits + " sz=" + sz);
                }
            }
        }
    }

    private static void verifyReentrantScratchIsolation(Object[] entries, Strategy<Object> blockStrategy) {
        // Build a 4-bit PackedRows container and a 5-bit SimpleBitStorage container for nested count() checks
        List<Object> p16 = Arrays.asList(entries).subList(0, 16);
        long[] rowWords = new long[256];
        int[] expectedRowCounts = new int[16];
        for (int r = 0; r < 256; ++r) {
            long word = 0L;
            int base = r & 7; // 8 distinct rows -> PackedRows
            for (int lane = 0; lane < 16; ++lane) {
                int id = (base + lane) & 15;
                word |= ((long) id) << (lane << 2);
                expectedRowCounts[id]++;
            }
            rowWords[r] = word;
        }
        PalettedContainer<Object> packedContainer = PalettedContainer.unpackDirect(blockStrategy, p16, rowWords.clone());
        if (packedContainer == null || packedContainer.packedRows() == null) {
            throw new AssertionError("Expected PackedRows backing for reentrancy test");
        }
        PalettedContainer<Object> wideContainer = new PalettedContainer<>(entries[0], blockStrategy);
        int[] expectedWideCounts = new int[20];
        for (int i = 0; i < 4096; ++i) {
            int id = i % 20;
            wideContainer.setUnchecked(i & 15, i >>> 8, (i >> 4) & 15, entries[id]);
            expectedWideCounts[id]++;
        }

        // 1. Nested CountConsumer callback inside both PackedRows.count() and SimpleBitStorage.count()
        int[] gotRowCounts = new int[16];
        packedContainer.count((val, cnt) -> {
            int idx = p16.indexOf(val);
            gotRowCounts[idx] += cnt;
            int[] nestedWide = new int[20];
            wideContainer.count((wv, wc) -> {
                for (int k = 0; k < 20; ++k) {
                    if (entries[k] == wv) { nestedWide[k] += wc; break; }
                }
            });
            if (!Arrays.equals(nestedWide, expectedWideCounts)) {
                throw new AssertionError("Nested SimpleBitStorage.count corrupted inside PackedRows.count");
            }
        });
        if (!Arrays.equals(gotRowCounts, expectedRowCounts)) {
            throw new AssertionError("Outer PackedRows.count corrupted by nested CountConsumer callback");
        }

        int[] gotWideCounts = new int[20];
        wideContainer.count((val, cnt) -> {
            for (int k = 0; k < 20; ++k) {
                if (entries[k] == val) { gotWideCounts[k] += cnt; break; }
            }
            int[] nestedRow = new int[16];
            packedContainer.count((rv, rc) -> nestedRow[p16.indexOf(rv)] += rc);
            if (!Arrays.equals(nestedRow, expectedRowCounts)) {
                throw new AssertionError("Nested PackedRows.count corrupted inside SimpleBitStorage.count");
            }
        });
        if (!Arrays.equals(gotWideCounts, expectedWideCounts)) {
            throw new AssertionError("Outer SimpleBitStorage.count corrupted by nested CountConsumer callback");
        }

        // 2. Reentrant GlobalPalette.idFor() during Data.copyFrom() resize (both 256-entry 8-bit -> Global on all
        //    versions AND 8-entry 3-bit -> Global on 64-cell biome strategies).
        final boolean[] triggered = {false};
        final int[] triggerTarget = {255};
        final int mapSize = 512;
        net.minecraft.core.IdMap<Object> reentrantMap = new net.minecraft.core.IdMap<>() {
            @Override
            public int getId(Object value) {
                if (!triggered[0] && value == entries[triggerTarget[0]]) {
                    triggered[0] = true;
                    // Re-enter PackedRows.countEntries() (leases unpack scratch) AND wideContainer.count() (leases count scratch)
                    int[] nestedRow = new int[16];
                    packedContainer.count((rv, rc) -> nestedRow[p16.indexOf(rv)] += rc);
                    if (!Arrays.equals(nestedRow, expectedRowCounts)) {
                        throw new AssertionError("Nested PackedRows.count inside GlobalPalette.idFor corrupted");
                    }
                    int[] nestedWide = new int[20];
                    wideContainer.count((wv, wc) -> {
                        for (int k = 0; k < 20; ++k) {
                            if (entries[k] == wv) { nestedWide[k] += wc; break; }
                        }
                    });
                    if (!Arrays.equals(nestedWide, expectedWideCounts)) {
                        throw new AssertionError("Nested SimpleBitStorage.count inside GlobalPalette.idFor corrupted");
                    }
                }
                for (int i = 0; i < mapSize; ++i) {
                    if (entries[i] == value) return i;
                }
                return -1;
            }

            @Override
            public Object byId(int index) {
                return index >= 0 && index < mapSize ? entries[index] : null;
            }

            @Override
            public int size() {
                return mapSize;
            }

            @Override
            public java.util.Iterator<Object> iterator() {
                return Arrays.asList(entries).subList(0, mapSize).iterator();
            }
        };
        // 2a. 4096-cell block strategy: 256 distinct entries (8-bit HashMapPalette, oldSize == 256) -> GlobalPalette
        Strategy<Object> reentrantBlockStrategy = Strategy.createForBlockStates(reentrantMap);
        PalettedContainer<Object> blockContainer = new PalettedContainer<>(entries[0], reentrantBlockStrategy);
        Object[] expectedBlockCells = new Object[4096];
        for (int i = 0; i < 4096; ++i) {
            Object v = entries[i & 255];
            blockContainer.setUnchecked(i & 15, i >>> 8, (i >> 4) & 15, v);
            expectedBlockCells[i] = v;
        }
        blockContainer.setUnchecked(15, 15, 15, entries[256]);
        expectedBlockCells[4095] = entries[256];
        if (!triggered[0]) {
            throw new AssertionError("Reentrant GlobalPalette.idFor trigger did not execute during 8-bit block resize");
        }
        for (int i = 0; i < 4096; ++i) {
            Object actual = blockContainer.get(i & 15, i >>> 8, (i >> 4) & 15);
            if (actual != expectedBlockCells[i]) {
                throw new AssertionError("Reentrant GlobalPalette resize corrupted block cell " + i);
            }
        }
        // 2b. 64-cell biome strategy on ALL versions: reflectively use createForNoiseBiomes on 26.4+, else createForBiomes
        Strategy<Object> biomeStrategy;
        try {
            @SuppressWarnings("unchecked")
            Strategy<Object> noiseBiomes = (Strategy<Object>) Strategy.class
                    .getMethod("createForNoiseBiomes", net.minecraft.core.IdMap.class)
                    .invoke(null, reentrantMap);
            biomeStrategy = noiseBiomes;
        } catch (NoSuchMethodException legacyBiomes) {
            biomeStrategy = Strategy.createForBiomes(reentrantMap);
        } catch (ReflectiveOperationException roe) {
            throw new AssertionError("Failed to invoke Strategy.createForNoiseBiomes", roe);
        }
        if (biomeStrategy.entryCount() != 64) {
            throw new AssertionError("Expected 64-cell biome strategy, got entryCount=" + biomeStrategy.entryCount());
        }
        triggered[0] = false;
        triggerTarget[0] = 7;
        PalettedContainer<Object> biomeContainer = new PalettedContainer<>(entries[0], biomeStrategy);
        Object[] expectedCells = new Object[64];
        for (int i = 0; i < 64; ++i) {
            Object v = entries[i & 7];
            biomeContainer.setUnchecked(i & 3, (i >> 4) & 3, (i >> 2) & 3, v);
            expectedCells[i] = v;
        }
        biomeContainer.setUnchecked(3, 3, 3, entries[8]);
        expectedCells[63] = entries[8];
        if (!triggered[0]) {
            throw new AssertionError("Reentrant GlobalPalette.idFor trigger did not execute during biome resize");
        }
        for (int i = 0; i < 64; ++i) {
            Object actual = biomeContainer.get(i & 3, (i >> 4) & 3, (i >> 2) & 3);
            if (actual != expectedCells[i]) {
                throw new AssertionError("Reentrant GlobalPalette resize corrupted biome cell " + i);
            }
        }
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
