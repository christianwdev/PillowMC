package net.minecraft.world.level.levelgen;

import java.util.Arrays;
import java.util.Random;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/** Check ties, the second aquifer search, partial vectors and non-unit volume strides. */
public final class VerifyTerrainKernels {
    public static void main(String[] args) {
        if (System.getProperty("pillow.test.expectVector") != null &&
                net.minecraft.world.level.levelgen.synth.NoiseVectorOps.AVX2_ACTIVE != Boolean.getBoolean("pillow.test.expectVector")) {
            throw new AssertionError("Wrong noise kernel, expected vector=" + Boolean.getBoolean("pillow.test.expectVector"));
        }
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        try {
            verify();
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void verify() {
        Random rng = new Random(53);
        int[] ranks = new int[12];
        for (int n = 0; n < 100000; n++) {
            for (int i = 0; i < 12; i++) ranks[i] = (rng.nextInt(1 + n % 128) << 4) | (15 - i);
            int[] sorted = ranks.clone();
            Arrays.sort(sorted);
            for (int start = 0; start <= 2; start += 2) {
                long pair = Aquifer.NoiseBasedAquifer.nearestPair(ranks);
                if ((pair >>> 32) != sorted[start] || (int) pair != sorted[start + 1]) {
                    throw new AssertionError("Incorrect aquifer rank");
                }
                for (int j = start; j < start + 2; ++j) ranks[15 - (sorted[j] & 15)] = Integer.MAX_VALUE;
            }
        }
        int samples = 0;
        var noise = new PerlinNoise(RandomSource.create(1923));
        for (double scale : new double[]{0.001, 0.03125, 0.07, 0.125, 0.25, 0.7}) {
            for (int height : new int[]{1, 7, 8, 9, 15, 16, 17, 65, 160, 383}) {
                for (int step = 1; step <= 3; ++step) {
                    var volume = new DensityVolume(5, height, 7, -9745, -65, 12435, 2, step, 3);
                    DensityBuffer output = DensityBuffer.createUnpooled(volume.size());
                    output.fill(0.25F);
                    noise.addToVolume(output, volume, 0.031, scale, -0.37F);
                    int i = 0;
                    for (int z = 0; z < 7; z++) for (int x = 0; x < 5; x++) for (int y = 0; y < height; y++) {
                        float expected = 0.25F + -0.37F * noise.get(volume.blockX(x) * 0.031,
                                volume.blockY(y) * scale, volume.blockZ(z) * 0.031);
                        if (Float.floatToRawIntBits(output.get(i++)) != Float.floatToRawIntBits(expected)) {
                            throw new AssertionError("Noise mismatch at " + x + "," + y + "," + z + " scale " + scale);
                        }
                        samples++;
                    }
                }
            }
        }
        System.out.println("Verified 100000 aquifer rankings and " + samples + " exact noise samples");
    }
}
