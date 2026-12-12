package net.minecraft.world.level.biome;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Compare actual leaf identities with the recursive tree, including consecutive ties. */
public final class VerifyBiomeLookup {
    public static void main(String[] args) {
        List<Pair<Climate.ParameterPoint, Integer>> leaves = new ArrayList<>();
        new OverworldBiomeBuilder().addBiomes(pair -> leaves.add(Pair.of(pair.getFirst(), leaves.size())));
        check(new Climate.ParameterList<>(leaves));
        for (int i = 0; i < 15; i++) {
            var p = leaves.get(i).getFirst();
            var depth = new Climate.Parameter(-1000 + i, 9000 - i);
            var custom = new Climate.ParameterPoint(p.temperature(), p.humidity(), p.continentalness(),
                    p.erosion(), depth, p.weirdness(), 200);
            leaves.add(Pair.of(custom, leaves.size()));
        }
        check(new Climate.ParameterList<>(leaves));
        System.out.println("Verified 320000 biome queries against recursive search");
    }

    private static void check(Climate.ParameterList<Integer> params) {
        Random rng = new Random(152);
        for (int col = 0; col < 2000; col++) {
            int t = rng.nextInt(24001) - 12000, h = rng.nextInt(24001) - 12000;
            int c = rng.nextInt(24001) - 12000, e = rng.nextInt(24001) - 12000, w = rng.nextInt(24001) - 12000;
            for (int depth = -5000; depth < 15000; depth += 250) {
                var target = new Climate.TargetPoint(t, h, c, e, depth, w);
                int expected = params.findValueIndex(target, Climate.RTree.Node::distance);
                if (params.findValue(target) != expected) throw new AssertionError("Wrong leaf at " + target);
            }
        }
    }
}
