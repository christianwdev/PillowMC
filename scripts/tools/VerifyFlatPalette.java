package net.minecraft.world.level.chunk;

import io.netty.buffer.Unpooled;
import java.util.Arrays;
import java.util.Random;
import net.minecraft.core.IdMapper;
import net.minecraft.network.FriendlyByteBuf;

/** Compare staged writes against the normal palette, including overwritten and unused entries. */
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
            }
        }
        System.out.println("39 palette comparisons passed");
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
