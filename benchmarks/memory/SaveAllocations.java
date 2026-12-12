package net.minecraft.world.level.chunk.storage;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.Strategy;

/** Isolate the block container copy and packing step on the memory fixture's center region. */
public final class SaveAllocations {
    private static volatile PalettedContainer.FastPacked<BlockState> output;

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !List.of("copy", "take").contains(args[1])) {
            throw new IllegalArgumentException("Supply r.32.32.mca and copy or take");
        }
        boolean take = args[1].equals("take");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            var strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            var sections = readSections(Path.of(args[0]), strategy);
            int fourBit = 0;
            for (var section : sections) {
                var reference = section.pack(strategy);
                var result = pack(section, strategy, take);
                if (!reference.paletteEntries().equals(result.paletteEntries())
                        || !Arrays.equals(reference.storage().map(s -> s.toArray()).orElse(null), result.rawStorage())) {
                    throw new AssertionError("Anvil palette or word mismatch");
                }
                if (section.bitsPerEntry() == 4) fourBit++;
            }
            ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
            if (!bean.isThreadAllocatedMemoryEnabled()) throw new IllegalStateException("Allocation counter unavailable");
            long[] samples = new long[9];
            for (int pass = -5; pass < samples.length; pass++) {
                long start = bean.getCurrentThreadAllocatedBytes();
                for (var section : sections) output = pack(section, strategy, take);
                long bytes = bean.getCurrentThreadAllocatedBytes() - start;
                if (bytes <= 0) throw new AssertionError("Invalid allocation count");
                if (pass >= 0) samples[pass] = bytes;
            }
            System.out.println("SAVE_ALLOC " + args[1] + " " + sections.size() + " " + fourBit + " " + Arrays.toString(samples));
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static PalettedContainer.FastPacked<BlockState> pack(PalettedContainer<BlockState> section,
            Strategy<BlockState> strategy, boolean take) {
        var copy = section.copy();
        return take ? copy.takePackedSnapshot(strategy) : copy.packFast(strategy);
    }

    private static List<PalettedContainer<BlockState>> readSections(Path source, Strategy<BlockState> strategy) throws Exception {
        // RegionFile opens read/write. Never open the original fixture with it.
        Path dir = Files.createTempDirectory("save-alloc-");
        Path path = dir.resolve("r.32.32.mca");
        var sections = new ArrayList<PalettedContainer<BlockState>>(24576);
        var info = new RegionStorageInfo("allocation", null, "chunk");
        var factory = new PalettedContainerFactory(strategy, Blocks.AIR.defaultBlockState(), null, null, null, null, null);
        try {
            Files.copy(source, path);
            try (var region = new RegionFile(info, path, dir, false)) {
                for (int z = 1024; z < 1056; z++) {
                    for (int x = 1024; x < 1056; x++) {
                        var chunk = region.readChunkNbt(new ChunkPos(x, z));
                        if (chunk == null || chunk.getIntOr("xPos", -1) != x || chunk.getIntOr("zPos", -1) != z
                                || !"minecraft:full".equals(chunk.getStringOr("Status", ""))) {
                            throw new AssertionError("Missing or incomplete fixture chunk " + x + "," + z);
                        }
                        int mask = 0;
                        for (var entry : chunk.getListOrEmpty("sections")) {
                            var section = (CompoundTag) entry;
                            if (!section.contains("block_states")) continue;
                            int index = section.getByteOr("Y", Byte.MIN_VALUE) + 4;
                            if (index < 0 || index >= 24 || (mask & (1 << index)) != 0) throw new AssertionError("Bad section");
                            mask |= 1 << index;
                            var blocks = FastChunkDeserializer.parseBlockStates(factory, section.getCompoundOrEmpty("block_states"));
                            if (blocks == null) throw new AssertionError("Unrecognized block palette");
                            sections.add(blocks);
                        }
                        if (mask != 0xffffff) throw new AssertionError("Incomplete column");
                    }
                }
            }
        } finally {
            Files.deleteIfExists(path);
            Files.delete(dir);
        }
        return sections;
    }
}
