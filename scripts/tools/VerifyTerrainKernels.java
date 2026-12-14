package net.minecraft.world.level.levelgen;

import java.util.Arrays;
import java.util.Random;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.NoiseVectorOps;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/** Check ties, the second aquifer search, partial vectors and non-unit volume strides. */
public final class VerifyTerrainKernels {
    public static void main(String[] args) throws ReflectiveOperationException {
        if (System.getProperty("pillow.test.expectVector") != null &&
                NoiseVectorOps.AVX2_ACTIVE != Boolean.getBoolean("pillow.test.expectVector")) {
            throw new AssertionError("Wrong noise kernel, expected vector=" + Boolean.getBoolean("pillow.test.expectVector"));
        }
        if (NoiseVectorOps.AVX2_ACTIVE) verifySpecies();
        verifyInterpolation();
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        try {
            verify();
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    // Keep Vector API references out of the scalar launch.
    private static void verifySpecies() throws ReflectiveOperationException {
        var field = Class.forName(NoiseVectorOps.class.getPackageName() + ".Avx2NoiseVectorKernel")
                .getDeclaredField("SPECIES");
        field.setAccessible(true);
        var expected = jdk.incubator.vector.FloatVector.SPECIES_PREFERRED;
        if (!expected.equals(field.get(null))) throw new AssertionError("Expected " + expected + ", got " + field.get(null));
        System.out.println("Noise vector lanes: " + expected.length());
    }

    private static void verifyInterpolation() {
        var random = new Random(49);
        for (int length = 0; length <= 65; ++length) {
            float[][] a = new float[9][length];
            for (float[] row : a) for (int i = 0; i < length; ++i) row[i] = random.nextFloat(-1, 1);
            float[] out = new float[length + 6];
            Arrays.fill(out, 0.375F);
            float[] expected = out.clone();
            float fx = random.nextFloat(), fz = random.nextFloat(), amp = -0.37F;
            for (int i = 0; i < length; ++i) {
                float x0 = a[0][i] + fx * (a[1][i] - a[0][i]);
                float x1 = a[2][i] + fx * (a[3][i] - a[2][i]);
                float x2 = a[4][i] + fx * (a[5][i] - a[4][i]);
                float x3 = a[6][i] + fx * (a[7][i] - a[6][i]);
                float y0 = x0 + a[8][i] * (x1 - x0);
                float y1 = x2 + a[8][i] * (x3 - x2);
                expected[3 + i] += amp * (y0 + fz * (y1 - y0));
            }
            NoiseVectorOps.trilinearLerpAdd(out, 3, length, a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7],
                    a[8], fx, fz, amp);
            if (!Arrays.equals(expected, out)) throw new AssertionError("Interpolation length " + length);
        }
        for (float start : new float[]{-0.0F, 0.1F, -8.25F}) {
            float[] cell = new float[14];
            Arrays.fill(cell, 42F);
            float[] expected = cell.clone();
            expected[3] = start;
            for (int i = 1; i < 8; ++i) expected[3 + i] = start + i * 0.125F * (1.5F - start);
            NoiseVectorOps.fillCell8(cell, 3, start, 1.5F);
            if (!Arrays.equals(expected, cell)) throw new AssertionError("Cell width or first value " + start);
        }
    }

    private static void verifySlices() {
        var noise = new PerlinNoise(RandomSource.create(613));
        double[] xs = new double[4096], zs = new double[xs.length];
        float[] expected = new float[xs.length];
        var random = new Random(882);
        for (int i = 0; i < xs.length; i++) {
            xs[i] = random.nextDouble(-3.0E7, 3.0E7);
            zs[i] = random.nextDouble(-3.0E7, 3.0E7);
            // Bypass the zero fast path. This delta rounds away at the nonzero noise offset.
            expected[i] = noise.get(xs[i], Double.MIN_VALUE, zs[i]);
        }
        var gate = new java.util.concurrent.CyclicBarrier(8);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < 8; t++) {
                boolean batch = t % 2 == 0;
                tasks.add(pool.submit(() -> {
                    float[] output = new float[xs.length];
                    gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    if (batch) noise.addShiftedAtY0(xs, zs, output, xs.length, 1.0, 1.0F);
                    for (int i = 0; i < xs.length; i++) {
                        float value = batch ? output[i] : noise.getAtY0(xs[i], zs[i]);
                        if (Float.floatToRawIntBits(value) != Float.floatToRawIntBits(expected[i]))
                            throw new AssertionError("Y=0 mismatch at " + i);
                    }
                    return null;
                }));
            }
            for (var task : tasks) task.get();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private record Shift(float amount) implements DensitySampler {
        public float sampleValue(SamplerContext c, int x, int y, int z) { return amount * ((x * 37 + z) & 15); }
        public void sampleVolume(SamplerContext c, DensityBuffer output, DensityVolume volume) {
            float[] raw = output.rawValues();
            for (int x = 0; x < volume.sizeX(); x++) for (int z = 0; z < volume.sizeZ(); z++)
                for (int y = 0; y < volume.sizeY(); y++)
                    raw[volume.indexUnchecked(x, y, z)] = sampleValue(c, volume.blockX(x), volume.blockY(y), volume.blockZ(z));
        }
    }

    private static void verifyShiftedVolumes() {
        var random = RandomSource.create(492);
        var stack = NoiseStack.builder().add(new PerlinNoise(random), 1.0, 0.5F)
                .add(new PerlinNoise(random), 0.25, -0.25F).build();
        var sampler = new NoiseFunction.ShiftedXzSampler(new Shift(-0.125F), new Shift(0.25F), stack, 0.031, 0, true);
        var context = SamplerContext.builder().build();
        for (int side : new int[]{2, 5, 16, 17, 64, 65, 3, 32, 4, 257}) {
            for (int height : new int[]{1, 3}) {
                var volume = new DensityVolume(side, height, side, -73, 9, 37, 2, 1, 3);
                var out = DensityBuffer.createUnpooled(volume.size());
                sampler.sampleVolume(context, out, volume);
                for (int x = 0; x < side; x++) for (int z = 0; z < side; z++) for (int y = 0; y < height; y++) {
                    float expected = sampler.sampleValue(context, volume.blockX(x), volume.blockY(y), volume.blockZ(z));
                    if (Float.floatToRawIntBits(expected) != Float.floatToRawIntBits(out.get(volume.indexUnchecked(x, y, z))))
                        throw new AssertionError("Shifted column mismatch at side " + side + ", height " + height);
                }
            }
        }
    }

    private static void verify() {
        verifyShiftedVolumes();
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
        verifySlices();
        int samples = 0;
        for (var noise : new PerlinNoise[]{new PerlinNoise(RandomSource.create(1923)),
                new SmearedPerlinNoise(RandomSource.create(1923), 0.125)}) {
            samples += verifyVolumes(noise);
        }
        System.out.println("Verified 100000 aquifer rankings and " + samples + " exact noise samples");
    }

    private static int verifyVolumes(PerlinNoise noise) {
        int samples = 0;
        for (double scale : new double[]{0.001, 0.03125, 0.07, 0.125, 0.25, 0.7, 1.25}) {
            for (int height : new int[]{1, 7, 8, 9, 15, 16, 17, 24, 31, 32, 33, 47, 48, 49, 65, 160, 383}) {
                for (int step = 1; step <= 3; ++step) {
                    var volume = new DensityVolume(5, height, 7, -9745, -65, 12435, 2, step, 3);
                    DensityBuffer output = DensityBuffer.createUnpooled(volume.size());
                    output.fill(0.25F);
                    noise.addToVolume(output, volume, 0.031, scale, -0.37F);
                    for (int x = 0; x < 5; x++) for (int z = 0; z < 7; z++) for (int y = 0; y < height; y++) {
                        float expected = 0.25F + -0.37F * noise.get(volume.blockX(x) * 0.031,
                                volume.blockY(y) * scale, volume.blockZ(z) * 0.031);
                        if (Float.floatToRawIntBits(output.get(volume.indexUnchecked(x, y, z))) != Float.floatToRawIntBits(expected)) {
                            throw new AssertionError("Noise mismatch at " + x + "," + y + "," + z + " scale " + scale);
                        }
                        samples++;
                    }
                }
            }
        }
        return samples;
    }
}
