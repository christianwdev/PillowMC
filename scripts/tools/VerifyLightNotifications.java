package net.minecraft.world.level.lighting;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.FlatBlockStateIndex;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.ticks.ProtoChunkTicks;

/** Standalone differential checks against a built server. */
public final class VerifyLightNotifications implements LightChunkGetter {
    private final BlockLightSectionStorage storage = new BlockLightSectionStorage(this);
    private final LongOpenHashSet expected = new LongOpenHashSet();

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            var test = new VerifyLightNotifications();
            test.checkNotifications();
            test.checkSectionTransitions();
            checkSources();
            System.out.println("Verified 4096 local positions, cache collisions, reuse, section transitions and ordered light sources");
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    public LightChunk getChunkForLighting(int x, int z) { return null; }
    public BlockGetter getLevel() { return EmptyBlockGetter.INSTANCE; }

    public void onLightUpdate(LightLayer layer, SectionPos pos) {
        if (layer != LightLayer.BLOCK || !expected.remove(pos.asLong())) {
            throw new AssertionError("Unexpected update " + pos);
        }
    }

    private void mark(int x, int y, int z) {
        long node = BlockPos.asLong(x, y, z);
        SectionPos.aroundAndAtBlockPos(node, expected::add);
        for (int i = 0; i < 3; i++) {
            storage.markAffectedFast(SectionPos.blockToSection(node), x & 15, y & 15, z & 15, node);
        }
    }

    private void publish() {
        if (!storage.sectionsAffectedByLightUpdates.equals(expected)) throw new AssertionError("Wrong affected set");
        storage.swapSectionMap();
        if (!expected.isEmpty()) throw new AssertionError("Missing update");
    }

    private void checkNotifications() {
        for (int i = 0; i < 4096; i++) {
            mark((i & 15) - 16, (i >> 8) - 64, (i >> 4) & 15);
            publish();
        }
        Random random = new Random(421);
        for (int batch = 0; batch < 16; batch++) {
            for (int i = 0; i < 8192; i++) {
                mark(random.nextInt(-30000000, 30000000), random.nextInt(-64, 320), random.nextInt(32));
                mark(0, 0, 0);
            }
            publish();
        }
        storage.updatingSectionData.setLayer(0, new DataLayer());
        if (storage.getDataLayerToWrite(0) == null) throw new AssertionError("Missing layer");
        mark(0, 0, 0);
        storage.clearForReuse();
        expected.clear();
        if (storage.getDataLayerToWrite(0) != null) throw new AssertionError("Stale layer");
        mark(0, 0, 0);
        publish();
    }

    private record Source(long position, BlockState state) {}

    private void checkSectionTransitions() {
        // A solid 3x3x3 cube needs light storage in a 5x5x5 cube, and
        // initializing that storage notifies the surrounding 7x7x7 cube.
        var sections = new ArrayList<Long>();
        for (int x = -3; x <= 3; ++x) {
            for (int y = -3; y <= 3; ++y) {
                for (int z = -3; z <= 3; ++z) {
                    long key = SectionPos.asLong(x, y, z);
                    expected.add(key);
                    if (Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z))) <= 1) sections.add(key);
                }
            }
        }
        for (long key : sections) {
            storage.updateSectionStatus(key, false);
            storage.updateSectionStatus(key, false);
        }
        storage.markNewInconsistencies(null);
        for (long key : sections) {
            if (storage.getDataLayerToWrite(key) == null) throw new AssertionError("Layer missing before unload");
        }
        storage.updatingSectionData.clearCache(); // invalidate without touching the array
        mark(0, 0, 0);
        mark(-1, -1, -1);
        publish();
        java.util.Collections.shuffle(sections, new Random(107));
        while (!sections.isEmpty()) {
            int nonzero = 0;
            for (int x = -2; x <= 2; ++x) {
                for (int y = -2; y <= 2; ++y) {
                    for (int z = -2; z <= 2; ++z) {
                        long key = SectionPos.asLong(x, y, z);
                        int state = 0;
                        for (long other : sections) {
                            if (key == other) state |= 32;
                            else if (Math.abs(x - SectionPos.x(other)) <= 1 && Math.abs(y - SectionPos.y(other)) <= 1
                                    && Math.abs(z - SectionPos.z(other)) <= 1) state++;
                        }
                        if (state != 0) nonzero++;
                        if (storage.sectionStates.get(key) != state) throw new AssertionError("Incorrect neighbor count");
                    }
                }
            }
            if (storage.sectionStates.size() != nonzero) throw new AssertionError("Unexpected section keys");
            long removed = sections.removeLast();
            storage.updateSectionStatus(removed, true);
            storage.updateSectionStatus(removed, true);
        }
        if (!storage.sectionStates.isEmpty()) throw new AssertionError("Section counts retained");
        storage.markNewInconsistencies(null);
        if (!storage.updatingSectionData.map.isEmpty()) throw new AssertionError("Unloaded layers retained");
        checkReleased(DataLayerStorageMap.class, storage.updatingSectionData, "lastSections");
        checkReleased(LayerLightSectionStorage.class, storage, "writeCacheLayers");
    }

    private static void checkReleased(Class<?> type, Object owner, String field) {
        try {
            var access = type.getDeclaredField(field);
            access.setAccessible(true);
            for (DataLayer layer : (DataLayer[]) access.get(owner)) {
                if (layer != null) throw new AssertionError("Unloaded light data still reachable via " + field);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void checkSources() {
        var sections = new LevelChunkSection[3];
        var air = Blocks.AIR.defaultBlockState();
        for (int i = 0; i < sections.length; i++) {
            sections[i] = new LevelChunkSection(new PalettedContainer<>(air,
                    Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
            sections[i].enableFlatStaging();
        }
        var chunk = new ProtoChunk(new ChunkPos(-117, 31), UpgradeData.EMPTY, sections, new ProtoChunkTicks<>(),
                new ProtoChunkTicks<>(), LevelHeightAccessor.create(-32, 48), null, null);
        var section = sections[0];
        short[] cells = section.beginFastFlatFill(air);
        compare(chunk);
        short lava = (short) FlatBlockStateIndex.idOf(Blocks.LAVA.defaultBlockState());
        section.setFlatId(cells, 4095, lava);
        compare(chunk);
        section.setFlatId(cells, 4095, (short) FlatBlockStateIndex.idOf(air));
        compare(chunk);
        int index = 0;
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            section.setFlatId(cells, index, (short) FlatBlockStateIndex.idOf(state));
            if (++index == 512) break;
        }
        for (; index < 4096; index += 3) section.setFlatId(cells, index, lava);
        sections[2].setBlockState(15, 12, 1, Blocks.TORCH.defaultBlockState());
        compare(chunk);
        chunk.packFlatSections(false);
        compare(chunk);
    }

    private static void compare(ProtoChunk chunk) {
        var reference = new ArrayList<Source>();
        var actual = new ArrayList<Source>();
        chunk.findBlocks(state -> state.getLightEmission() != 0, (p, s) -> reference.add(new Source(p.asLong(), s)));
        chunk.findBlockLightSources((p, s) -> actual.add(new Source(p.asLong(), s)));
        if (!reference.equals(actual)) throw new AssertionError("Light source mismatch");
    }
}
