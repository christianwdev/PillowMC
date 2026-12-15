package net.minecraft.world.level.lighting;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;

/** Stock-compatible packet oracle using the public single-section reader. */
public final class VerifyLightPackets implements LightChunkGetter {
    public LightChunk getChunkForLighting(int x, int z) { return null; }
    public BlockGetter getLevel() { return EmptyBlockGetter.INSTANCE; }
    private static ChunkPos POS;
    private static final int MIN = -5;

    private static final java.lang.reflect.Method M_SKY_Y_MASK = pktAccessor("skyYMask", "getSkyYMask");
    private static final java.lang.reflect.Method M_EMPTY_SKY_Y_MASK = pktAccessor("emptySkyYMask", "getEmptySkyYMask");
    private static final java.lang.reflect.Method M_SKY_UPDATES = pktAccessor("skyUpdates", "getSkyUpdates");
    private static final java.lang.reflect.Method M_BLOCK_Y_MASK = pktAccessor("blockYMask", "getBlockYMask");
    private static final java.lang.reflect.Method M_EMPTY_BLOCK_Y_MASK = pktAccessor("emptyBlockYMask", "getEmptyBlockYMask");
    private static final java.lang.reflect.Method M_BLOCK_UPDATES = pktAccessor("blockUpdates", "getBlockUpdates");

    private static java.lang.reflect.Method pktAccessor(String v263, String v262) {
        try {
            return ClientboundLightUpdatePacketData.class.getMethod(v263);
        } catch (NoSuchMethodException ignored) {
            try {
                return ClientboundLightUpdatePacketData.class.getMethod(v262);
            } catch (NoSuchMethodException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T invokePkt(java.lang.reflect.Method m, ClientboundLightUpdatePacketData pkt) {
        try {
            return (T) m.invoke(pkt);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static BitSet skyYMask(ClientboundLightUpdatePacketData p) { return invokePkt(M_SKY_Y_MASK, p); }
    private static BitSet emptySkyYMask(ClientboundLightUpdatePacketData p) { return invokePkt(M_EMPTY_SKY_Y_MASK, p); }
    private static List<byte[]> skyUpdates(ClientboundLightUpdatePacketData p) { return invokePkt(M_SKY_UPDATES, p); }
    private static BitSet blockYMask(ClientboundLightUpdatePacketData p) { return invokePkt(M_BLOCK_Y_MASK, p); }
    private static BitSet emptyBlockYMask(ClientboundLightUpdatePacketData p) { return invokePkt(M_EMPTY_BLOCK_Y_MASK, p); }
    private static List<byte[]> blockUpdates(ClientboundLightUpdatePacketData p) { return invokePkt(M_BLOCK_UPDATES, p); }

    private LevelLightEngine engine(boolean sky, boolean block, int count) {
        return new LevelLightEngine(this, block, sky) {
            public int getMinLightSection() { return MIN; }
            public int getLightSectionCount() { return count; }
        };
    }

    private static LayerLightSectionStorage<?> storage(LevelLightEngine engine, LightLayer layer) {
        return ((LightEngine<?, ?>) engine.getLayerListener(layer)).storage;
    }

    private static void publish(LayerLightSectionStorage<?> storage, int index, DataLayer value) {
        long key = SectionPos.of(POS, MIN + index).asLong();
        if (value == null) storage.updatingSectionData.removeLayer(key);
        else storage.updatingSectionData.setLayer(key, value);
        storage.changedSections.add(key);
    }

    private static void check(LevelLightEngine engine, ChunkPos chunk, LightLayer kind, BitSet filter,
                              BitSet mask, BitSet empty, List<byte[]> data) {
        BitSet values = new BitSet(), zeros = new BitSet();
        int cursor = 0;
        for (int i = 0; i < engine.getLightSectionCount(); i++) {
            if (filter != null && !filter.get(i)) continue;
            var original = engine.getLayerListener(kind).getDataLayerData(SectionPos.of(chunk, MIN + i));
            if (original == null) continue;
            if (original.isEmpty()) {
                zeros.set(i);
                continue;
            }
            values.set(i);
            byte[] snapshot = data.get(cursor++);
            byte[] expected = original.copy().getData();
            if (!Arrays.equals(snapshot, expected)) throw new AssertionError("Wrong data at " + kind + i);
            snapshot[i] ^= 1;
            if (!Arrays.equals(original.copy().getData(), expected)) throw new AssertionError("Aliased packet");
        }
        if (!values.equals(mask) || !zeros.equals(empty) || cursor != data.size())
            throw new AssertionError("Incorrect mask or count for " + kind);
    }

    private static BitSet filter(Random random, int count, int cycle) {
        if (cycle == 0) return null;
        BitSet bits = new BitSet();
        if (cycle == 1) return bits;
        for (int i = 0; i < count + 8; i++) if (random.nextBoolean()) bits.set(i);
        return bits;
    }

    private void differential() {
        Random random = new Random(124);
        for (int count : new int[]{1, 26, 65, 129}) {
            for (int enabled = 0; enabled < 4; enabled++) {
                var engine = engine((enabled & 1) != 0, (enabled & 2) != 0, count);
                for (int cycle = 0; cycle < 64; cycle++) {
                    for (LightLayer kind : new LightLayer[]{LightLayer.BLOCK, LightLayer.SKY}) {
                        if (!(engine.getLayerListener(kind) instanceof LightEngine<?, ?>)) continue;
                        var storage = storage(engine, kind);
                        for (int i = 0; i < count; i++) {
                            var layer = switch (random.nextInt(4)) {
                                case 0 -> (DataLayer) null;
                                case 1 -> new DataLayer();
                                case 2 -> new DataLayer(random.nextInt(1, 16));
                                default -> {
                                    byte[] raw = new byte[2048];
                                    random.nextBytes(raw);
                                    yield new DataLayer(raw);
                                }
                            };
                            publish(storage, i, layer);
                            engine.queueSectionData(kind, SectionPos.of(POS, MIN + i),
                                cycle % 3 == 0 && i % 3 == 0 ? new DataLayer(11) : null);
                        }
                        storage.swapSectionMap();
                    }
                    var sky = filter(random, count, cycle % 5);
                    var block = filter(random, count, (cycle / 5) % 5);
                    var pkt = new ClientboundLightUpdatePacketData(POS, engine, sky, block);
                    check(engine, POS, LightLayer.SKY, sky, skyYMask(pkt), emptySkyYMask(pkt), skyUpdates(pkt));
                    check(engine, POS, LightLayer.BLOCK, block, blockYMask(pkt), emptyBlockYMask(pkt), blockUpdates(pkt));
                }
            }
        }
    }

    // A saved void world can omit all eight sky columns around a single nonempty
    // section. In 26.3 the stock result depends on which columns are enabled when
    // that section is installed. Cover every possible subset, including a second
    // publication after all columns are enabled. Do not normalize missing layers.
    private void voidReload() {
        var neighbors = new java.util.ArrayList<ChunkPos>();
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
            if (x != 0 || z != 0) neighbors.add(new ChunkPos(x, z));
        for (int mask = 0; mask < 256; mask++) {
            var level = engine(true, true, 26);
            for (int i = 0; i < 8; i++)
                if ((mask & (1 << i)) != 0) level.setLightEnabled(neighbors.get(i), true);
            level.updateSectionStatus(SectionPos.of(0, 4, 0), false);
            level.runLightUpdates();
            for (int i = 0; i < 8; i++)
                if ((mask & (1 << i)) == 0) level.setLightEnabled(neighbors.get(i), true);
            level.runLightUpdates();
            for (int i = 0; i < 8; i++) {
                var pos = neighbors.get(i);
                int expected = (mask & (1 << i)) != 0 ? 15 : 0;
                for (int y = 2; y <= 6; y++) {
                    var data = level.getLayerListener(LightLayer.SKY).getDataLayerData(SectionPos.of(pos, y));
                    if (y == 2 || y == 6) {
                        if (data != null) throw new AssertionError("Unexpected sky padding");
                    } else if (data == null || !data.isDefinitelyFilledWith(expected)) {
                        throw new AssertionError("Unexpected sky for order " + mask + " at " + pos + " y=" + y);
                    }
                }
                var pkt = new ClientboundLightUpdatePacketData(pos, level, null, null);
                check(level, pos, LightLayer.SKY, null, skyYMask(pkt), emptySkyYMask(pkt), skyUpdates(pkt));
                check(level, pos, LightLayer.BLOCK, null, blockYMask(pkt), emptyBlockYMask(pkt), blockUpdates(pkt));
            }
        }
    }

    private void concurrent() throws Exception {
        var engine = engine(false, true, 26);
        var storage = storage(engine, LightLayer.BLOCK);
        for (int i = 0; i < 26; i++) publish(storage, i, new DataLayer(1));
        storage.swapSectionMap();
        var start = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var writer = pool.submit(() -> {
                start.await();
                for (int k = 0; k < 2000; k++) {
                    int i = k % 26;
                    publish(storage, i, new DataLayer(1 + k % 14));
                    storage.swapSectionMap();
                    engine.queueSectionData(LightLayer.BLOCK, SectionPos.of(POS, MIN + i),
                            k % 3 == 0 ? null : new DataLayer(15));
                }
                return true;
            });
            java.util.concurrent.Callable<Boolean> reader = () -> {
                start.await();
                for (int round = 0; round < 1000; round++) {
                    var pkt = new ClientboundLightUpdatePacketData(POS, engine, null, null);
                    List<byte[]> updates = blockUpdates(pkt);
                    if (updates.size() != 26 || blockYMask(pkt).cardinality() != 26)
                        throw new AssertionError("Missing concurrent light");
                    for (byte[] bytes : updates) {
                        if (bytes.length != 2048 || bytes[0] == 0 || (bytes[0] & 255) % 17 != 0)
                            throw new AssertionError("Invalid layer");
                        for (byte b : bytes) if (b != bytes[0]) throw new AssertionError("Torn light");
                    }
                }
                return true;
            };
            var first = pool.submit(reader);
            var second = pool.submit(reader);
            for (var task : List.of(writer, first, second)) task.get(25, TimeUnit.SECONDS);
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        POS = new ChunkPos(-1874999, 1874998);
        try {
            var test = new VerifyLightPackets();
            test.differential();
            test.voidReload();
            test.concurrent();
            System.out.println("Verified 1024 filtered light packets and 2000 concurrent snapshots, 256 void reload orders");
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }
}
