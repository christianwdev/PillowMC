package net.minecraft.world.level.chunk;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import net.minecraft.core.IdMapper;
import net.minecraft.network.FriendlyByteBuf;

/** Check both wire and Anvil encoding, including overwritten and unused entries. */
public final class VerifyFlatPalette {
    public static void main(String[] args) {
        Object[] registry = new Object[65536];
        IdMapper<Object> ids = new IdMapper<>();
        for (int i = 0; i < registry.length; i++) ids.add(registry[i] = new Object());
        Strategy<Object> strategy = Strategy.createForBlockStates(ids);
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
        System.out.println("39 wire and 103 Anvil palette comparisons passed");
        if (Arrays.asList(args).contains("--bench")) benchmarkPacking(registry, strategy);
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
        long[] words = reference.storage().map(stream -> stream.toArray()).orElse(null);
        if (!reference.paletteEntries().equals(fast.paletteEntries()) || !Arrays.equals(words, fast.rawStorage())) {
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
