package net.minecraft.world.level.biome;

import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Compare actual leaf identities with the recursive tree, including consecutive ties. */
public final class VerifyBiomeLookup {
    public static void main(String[] args) throws ReflectiveOperationException {
        List<Pair<Climate.ParameterPoint, Integer>> leaves = new ArrayList<>();
        new OverworldBiomeBuilder().addBiomes(pair -> leaves.add(Pair.of(pair.getFirst(), leaves.size())));
        check(new Climate.ParameterList<>(leaves));
        checkColumns(leaves);
        // Overlapping, duplicate and offset biomes, as a data pack may add them: these must not end a search early.
        List<Pair<Climate.ParameterPoint, Integer>> crowded = new ArrayList<>(leaves);
        for (int i = 0; i < 40; i++) {
            var p = leaves.get(i * 97).getFirst();
            var q = leaves.get(i * 97 + 2).getFirst();
            crowded.add(Pair.of(new Climate.ParameterPoint(i % 2 == 0 ? p.temperature() : new Climate.Parameter(-3000, 3000), p.humidity(),
                    p.continentalness(), i % 3 == 0 ? p.erosion() : q.erosion(), p.depth(), p.weirdness(), i % 4 == 3 ? 50 : 0), crowded.size()));
        }
        checkColumns(crowded);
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

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /** The native column search, with its shortcut for boxes no other biome reaches into, against every biome in turn. */
    private static void checkColumns(List<Pair<Climate.ParameterPoint, Integer>> leaves) throws ReflectiveOperationException {
        if (!net.minecraft.util.PillowNativeSimd.hasClimateCols5d()) return;
        var params = new Climate.ParameterList<>(leaves);
        if (!params.hasColumnDepthGroups()) throw new AssertionError("Depth groups not found");
        Object index = field(params, "index"), groups = field(index, "depthGroups");
        Object[] values = (Object[]) field(index, "flatLeaves");
        int[] start = (int[]) field(index, "flatChildStart"), end = (int[]) field(index, "flatChildEnd");
        long lone = java.util.stream.IntStream.range(0, start.length).filter(i -> start[i] < 0 && end[i] == -2).count();
        if (lone < values.length / 2) throw new AssertionError("Only " + lone + " of " + values.length + " biomes stand alone");
        int[] depth = {(int) field(groups, "first"), (int) field(groups, "second")};
        int exceptions = ((int[]) field(groups, "exceptions")).length;
        Random rng = new Random(4471);
        final int n = 64;
        long[][] at = new long[5][n], dist = new long[2][n];
        int[][] node = new int[2][n];
        boolean[][] tied = new boolean[2][n];
        int[] hints = {-1, -1};
        long[] walk = new long[5];
        for (int round = 0; round < 60; round++) {
            for (int col = 0; col < n; col++) {
                var edge = leaves.get(rng.nextInt(leaves.size())).getFirst();
                var box = new Climate.Parameter[]{edge.temperature(), edge.humidity(), edge.continentalness(), edge.erosion(), edge.weirdness()};
                for (int d = 0; d < 5; d++) {
                    if (round % 3 == 0) walk[d] = rng.nextInt(26001) - 13000;
                    else if (round % 3 == 1) walk[d] = col == 0 ? rng.nextInt(20001) - 10000 : walk[d] + rng.nextInt(121) - 60;
                    else walk[d] = (rng.nextBoolean() ? box[d].min() : box[d].max()) + rng.nextInt(3) - 1;
                    at[d][col] = walk[d];
                }
            }
            if (!params.prepareColumns5DNative(at[0], at[1], at[2], at[3], at[4], n, node[0], dist[0], tied[0], new byte[n],
                    node[1], dist[1], tied[1], new byte[n], new long[n * Math.max(1, exceptions)], hints)) throw new AssertionError("Native search refused");
            for (int col = 0; col < n; col++) for (int g = 0; g < 2; g++) {
                long best = Long.MAX_VALUE;
                int winner = -1, winners = 0;
                for (int i = 0; i < leaves.size(); i++) {
                    var p = leaves.get(i).getFirst();
                    if (p.depth().min() != depth[g] || p.depth().max() != depth[g]) continue;
                    long offset = new Climate.Parameter(p.offset(), p.offset()).distance(0L), sum = offset * offset;
                    long a = p.temperature().distance(at[0][col]), b = p.humidity().distance(at[1][col]), c = p.continentalness().distance(at[2][col]);
                    long e = p.erosion().distance(at[3][col]), w = p.weirdness().distance(at[4][col]);
                    sum += a * a + b * b + c * c + e * e + w * w;
                    if (sum < best) {
                        best = sum;
                        winner = i;
                        winners = 1;
                    } else if (sum == best) winners++;
                }
                if (dist[g][col] != best || tied[g][col] != winners > 1 || winners == 1 && !values[~start[node[g][col]]].equals(winner)) {
                    throw new AssertionError("Column biome differs in round " + round + " column " + col + ": distance " + dist[g][col] + ", expected " + best
                            + ", tied " + tied[g][col] + ", expected " + winners);
                }
            }
        }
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
