import com.mojang.serialization.MapCodec;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.OffsetPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/** Compare the iterative placer to depth-first traversal of the public modifier API. */
public final class VerifyFeaturePlacement {
    private record Visit(BlockPos pos, int draw) {}

    private static final class Recorder implements Feature {
        final List<Visit> visits = new ArrayList<>();

        public MapCodec<? extends Feature> codec() { throw new UnsupportedOperationException(); }

        public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos pos) {
            int draw = random.nextInt();
            visits.add(new Visit(pos, draw));
            return draw < 0;
        }
    }

    private static final class Branch implements PlacementModifier {
        public MapCodec<? extends PlacementModifier> codec() { throw new UnsupportedOperationException(); }

        public net.minecraft.util.InclusiveRange<Integer> modifyXzDomain(net.minecraft.util.InclusiveRange<Integer> domain) {
            return domain;
        }

        public void modify(PlacementContext context, RandomSource random, BlockPos origin, Consumer<BlockPos> output) {
            int count = random.nextInt(4);
            for (int i = 0; i < count; ++i) output.accept(origin.offset(i, random.nextInt(7), -i));
        }
    }

    private static WorldGenLevel placementLevel(PlacementContext context) {
        try {
            try {
                return (WorldGenLevel) PlacementContext.class.getMethod("getLevel").invoke(context);
            } catch (NoSuchMethodException e) {
                return (WorldGenLevel) PlacementContext.class.getMethod("level").invoke(context);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean visit(PlacementContext context, List<PlacementModifier> path, int i,
                                 BlockPos pos, RandomSource random, Recorder recorder) {
        if (i == path.size()) return recorder.place(placementLevel(context), context.generator(), random, pos);
        var children = new ArrayList<BlockPos>();
        path.get(i).modify(context, random, pos, children::add);
        boolean placed = false;
        for (BlockPos child : children) placed |= visit(context, path, i + 1, child, random, recorder);
        return placed;
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            verify();
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void verify() {
        var registries = VanillaRegistries.createWorldLookup();
        var generator = new FlatLevelSource(FlatLevelGeneratorSettings.getDefault(
                registries.lookupOrThrow(Registries.BIOME), registries.lookupOrThrow(Registries.STRUCTURE_SET),
                registries.lookupOrThrow(Registries.PLACED_FEATURE)));
        var level = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMinY" -> -64;
                    case "getHeight" -> 384;
                    default -> throw new AssertionError(method);
                });
        var context = new PlacementContext(level, generator, Optional.empty());
        var placer = new FeaturePlacer(level, generator);
        // A custom subclass must still get its own modify call before a height modifier.
        InSquarePlacement custom = new InSquarePlacement() {
            @Override
            public void modify(PlacementContext context, RandomSource random, BlockPos origin, Consumer<BlockPos> output) {
                output.accept(origin.offset(-17, 0, random.nextInt(32)));
            }
        };
        PlacementModifier[] choices = {new Branch(), InSquarePlacement.spread(),
                HeightRangePlacement.uniform(VerticalAnchor.absolute(-64), VerticalAnchor.absolute(319)),
                OffsetPlacement.ofTriangle(8, 5), new Branch(), custom};
        var rng = new Random(33177);
        int visits = 0, pairs = 0;
        for (int trial = 0; trial < 10000; ++trial) {
            var path = new ArrayList<PlacementModifier>();
            for (int i = trial % 10; i > 0; --i) path.add(choices[rng.nextInt(choices.length)]);
            if (trial % 3 == 0) {
                path.add(choices[1]);
                path.add(choices[2]);
                ++pairs;
            }
            BlockPos origin = new BlockPos(rng.nextInt(60000000) - 30000000, rng.nextInt(384) - 64,
                    rng.nextInt(60000000) - 30000000);
            long seed = rng.nextLong();
            RandomSource a = RandomSource.create(seed), b = RandomSource.create(seed);
            Recorder expected = new Recorder(), actual = new Recorder();
            boolean first = visit(context, path, 0, origin, a, expected);
            boolean second = placer.place(new PlacedFeature(Holder.direct(actual), path), b, origin);
            if (first != second || !expected.visits.equals(actual.visits) || a.nextLong() != b.nextLong()) {
                throw new AssertionError("Placement or RNG mismatch on trial " + trial);
            }
            visits += actual.visits.size();
        }
        System.out.println("10000 modifier chains passed, " + pairs + " forced square/height pairs, " + visits + " placements");
    }
}
