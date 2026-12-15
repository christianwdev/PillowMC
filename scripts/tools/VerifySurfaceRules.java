package net.minecraft.world.level.levelgen.material.rule;

import java.util.Random;
import java.util.concurrent.Executors;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

/** Compare compiled subsurface gradients with the original position-seeded scalar rule. */
public final class VerifySurfaceRules {
    private record Gradient(int bottom, int top, PositionalRandomFactory random, BlockState state) {
        RuleEvaluator compile() throws Exception {
            var type = Class.forName(ConditionRule.class.getName() + "$GradientBlockEvaluator");
            var ctor = type.getDeclaredConstructor(int.class, int.class, PositionalRandomFactory.class, BlockState.class);
            ctor.setAccessible(true);
            return (RuleEvaluator) ctor.newInstance(bottom, top, random, state);
        }

        BlockState scalar(int x, int y, int z) {
            if (y <= bottom) return state;
            if (y >= top) return null;
            double chance = Mth.map((double)y, (double)bottom, (double)top, 1.0, 0.0);
            return random.at(x, y, z).nextFloat() < chance ? state : null;
        }
    }

    private static RuleEvaluator combine(Gradient first, Gradient second) throws Exception {
        var type = Class.forName(SequenceRule.class.getName() + "$FlatSequenceEvaluator");
        var ctor = type.getDeclaredConstructor(RuleEvaluator[].class);
        ctor.setAccessible(true);
        // NEVER models a surface-only rule filtered out of the subsurface sequence.
        var sequence = (RuleEvaluator) ctor.newInstance((Object)new RuleEvaluator[]{
                first.compile(), RuleEvaluator.NEVER, second.compile()});
        return sequence.subSurfaceEvaluator();
    }

    private static int verify(long seed) throws Exception {
        var rnd = new Random(seed);
        int checked = 0;
        for (int[] bounds : new int[][]{{-64,-59,0,8}, {-64,-59,-61,-55}, {4,4,0,1},
                {10,3,3,-7}, {-10,-6,-6,10}, {-2048,-2024,105,201}, {-64,-60,0,256}}) {
            for (int rng = 0; rng < 2; rng++) {
                var factory = rng == 0 ? new LegacyRandomSource(seed).forkPositional()
                        : new XoroshiroRandomSource(seed).forkPositional();
                Gradient first = new Gradient(bounds[0], bounds[1], factory, Blocks.BEDROCK.defaultBlockState());
                Gradient second = new Gradient(bounds[2], bounds[3], factory.fromSeed(seed + 5).forkPositional(),
                        Blocks.DEEPSLATE.defaultBlockState());
                RuleEvaluator eval = combine(first, second);
                if (eval.usesDepthOrWater() || eval.requiresAbovePreliminarySurface())
                    throw new AssertionError("Unexpected dependencies");
                for (int i = 0; i < 12000; i++) {
                    int x = rnd.nextInt(-30000000, 30000000);
                    int z = rnd.nextInt(-30000000, 30000000);
                    int y = i % 3 == 0 ? rnd.nextInt(-2048, 2048) : bounds[i % 4] + rnd.nextInt(-12, 13);
                    BlockState expected = first.scalar(x, y, z);
                    if (expected == null) expected = second.scalar(x, y, z);
                    if (expected != eval.tryApply(x, y, z)) throw new AssertionError("Rule mismatch at " + x + "," + y + "," + z);
                    BlockState constant = eval.constantStateForYRange(y - i % 17, y + i % 9);
                    if (constant != null && constant != expected) throw new AssertionError("Unsafe range shortcut at " + y);
                    if (expected != null && y > eval.maxActiveY()) throw new AssertionError("Pruned an active row");
                    checked++;
                }
            }
        }
        return checked;
    }

    private static void thresholds() throws Exception {
        class Probe implements PositionalRandomFactory {
            float value;
            int calls;
            public float nextFloatAt(int x, int y, int z) { calls++; return value; }
            public net.minecraft.util.RandomSource at(int x, int y, int z) { throw new AssertionError(); }
            public net.minecraft.util.RandomSource fromSeed(long seed) { throw new AssertionError(); }
            public net.minecraft.util.RandomSource fromHashOf(String key) { throw new AssertionError(); }
            public void parityConfigString(StringBuilder out) {}
        }
        var probe = new Probe();
        for (int low : new int[]{Integer.MIN_VALUE, -64, 0, 1001, Integer.MAX_VALUE - 66}) {
            for (int span = 0; span <= 66; span++) {
                int high = low + span;
                var rule = new Gradient(low, high, probe, Blocks.STONE.defaultBlockState()).compile();
                probe.calls = 0;
                if (rule.tryApply(0, low, 0) == null || (span > 0 && rule.tryApply(0, high, 0) != null) || probe.calls != 0)
                    throw new AssertionError("Endpoint sampled randomness");
                for (int off = 1; off < span; off++) {
                    int y = low + off;
                    double p = Mth.map((double)y, (double)low, (double)high, 1.0, 0.0);
                    for (float sample : new float[]{Math.nextDown((float)p), (float)p, Math.nextUp((float)p)}) {
                        probe.value = sample;
                        if ((rule.tryApply(0, y, 0) != null) != (sample < p)) throw new AssertionError("Threshold " + p);
                    }
                }
                if (probe.calls != 3 * Math.max(span - 1, 0)) throw new AssertionError("Random draw count");
            }
        }
    }

    private static void profile() throws Exception {
        var rng = new XoroshiroRandomSource(9012L);
        var eval = combine(new Gradient(-64, -59, rng.forkPositional(), Blocks.BEDROCK.defaultBlockState()),
                new Gradient(0, 8, rng.forkPositional(), Blocks.DEEPSLATE.defaultBlockState()));
        for (int run = -2; run < 5; run++) {
            long hash = 0, start = System.nanoTime();
            for (int x = -512; x < 512; x++) for (int z = -512; z < 512; z++) {
                for (int y = 7; y >= -64; y = y == 0 ? -49 : y - 1) {
                    BlockState state = eval.tryApply(x, y, z);
                    hash += state == null ? 0 : state.is(Blocks.BEDROCK) ? y : x;
                }
            }
            System.out.println("Gradient pass " + run + " ns=" + (System.nanoTime() - start) + " checksum=" + hash);
        }
    }

    private static void verifyBiomeSpecAllowlist() throws Exception {
        java.lang.reflect.Method m;
        try {
            m = net.minecraft.world.level.levelgen.material.MaterialSystem.class
                    .getDeclaredMethod("isSpecializableRule", MaterialRule.class, int.class);
            m.setAccessible(true);
        } catch (NoSuchMethodException ignored) {
            return;
        }
        MaterialRule builtin = new SequenceRule(java.util.List.of(
                new ConditionRule(
                        new net.minecraft.world.level.levelgen.material.condition.NotCondition(
                                net.minecraft.world.level.levelgen.material.condition.SteepCondition.INSTANCE),
                        new BlockRule(Blocks.STONE.defaultBlockState())),
                BandlandsRule.INSTANCE));
        if (!Boolean.TRUE.equals(m.invoke(null, builtin, 0))) {
            throw new AssertionError("Built-in rule tree should be specializable");
        }
        MaterialRule customRule = new MaterialRule() {
            @Override public RuleEvaluator compile(net.minecraft.world.level.levelgen.material.MaterialRuleContext ctx) { return RuleEvaluator.NEVER; }
            @Override public com.mojang.serialization.MapCodec<? extends MaterialRule> codec() { throw new UnsupportedOperationException(); }
        };
        if (Boolean.TRUE.equals(m.invoke(null, new SequenceRule(java.util.List.of(builtin, customRule)), 0))) {
            throw new AssertionError("Custom MaterialRule must NOT be specializable");
        }
        net.minecraft.world.level.levelgen.material.condition.MaterialCondition customCond = new net.minecraft.world.level.levelgen.material.condition.MaterialCondition() {
            @Override public net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator compile(net.minecraft.world.level.levelgen.material.MaterialRuleContext ctx) {
                return net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator.ALWAYS_FALSE;
            }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.material.condition.MaterialCondition> codec() { throw new UnsupportedOperationException(); }
        };
        if (Boolean.TRUE.equals(m.invoke(null, new ConditionRule(customCond, new BlockRule(Blocks.STONE.defaultBlockState())), 0))) {
            throw new AssertionError("Custom MaterialCondition must NOT be specializable");
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try (var pool = Executors.newFixedThreadPool(4)) {
            thresholds();
            verifyBiomeSpecAllowlist();
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (long seed : new long[]{Long.MIN_VALUE, -17, 0, 114862964781274189L}) {
                futures.add(pool.submit(() -> verify(seed)));
            }
            int count = 0;
            for (var future : futures) count += future.get();
            System.out.println("Verified " + count + " surface gradient decisions with two random factories");
            if (args.length > 0 && args[0].equals("profile")) profile();
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }
}
