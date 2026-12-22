package net.minecraft.world.level.levelgen;

import java.util.Arrays;
import java.util.Random;
import java.util.SplittableRandom;
import net.minecraft.util.PillowNativeSimd;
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

    private static void verify() throws ReflectiveOperationException {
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
        samples += verifyMaskedSmearedVolumes();
        verifyNativeSafetyAndNonFinite();
        verifyFusedDensityAndSplines();
        System.out.println("Verified 100000 aquifer rankings and " + samples + " exact noise samples (nativeSimd="
                + net.minecraft.util.PillowNativeSimd.isAvailable() + ":" + net.minecraft.util.PillowNativeSimd.backendName() + ")");
    }

    private static int verifyMaskedSmearedVolumes() {
        var noise = new SmearedPerlinNoise(RandomSource.create(424242L), 0.125);
        var stack = NoiseStack.builder().add(noise, 1.0, -0.42F).build();
        int samples = 0;
        var rng = new Random(9911);
        for (double scale : new double[]{0.03125, 0.125, 0.5, 1.25}) {
            for (int height : new int[]{16, 49, 128}) {
                var volume = new DensityVolume(5, height, 5, -311, -64, 719, 4, 2, 4);
                int total = volume.size();
                float[] mask = new float[total];
                for (int i = 0; i < total; i++) {
                    int col = i / height;
                    mask[i] = (col % 5 == 0 || rng.nextInt(3) == 0) ? 0.0F : 1.0F;
                }
                DensityBuffer out = DensityBuffer.createUnpooled(total);
                out.fill(0.5F);
                stack.addToVolumeMasked(out, volume, 0.031, scale, 1.0F, mask, 0.0F);
                for (int x = 0; x < volume.sizeX(); x++) {
                    for (int z = 0; z < volume.sizeZ(); z++) {
                        for (int y = 0; y < height; y++) {
                            int idx = volume.indexUnchecked(x, y, z);
                            float expected = mask[idx] == 0.0F
                                    ? 0.5F
                                    : 0.5F + -0.42F * noise.get(volume.blockX(x) * 0.031, volume.blockY(y) * scale, volume.blockZ(z) * 0.031);
                            if (Float.floatToRawIntBits(out.get(idx)) != Float.floatToRawIntBits(expected)) {
                                throw new AssertionError("Masked smeared mismatch at " + x + "," + y + "," + z + " scale=" + scale);
                            }
                            samples++;
                        }
                    }
                }
            }
        }
        return samples;
    }

    private static void verifyNativeSafetyAndNonFinite() {
        // 1. Non-finite, huge, and wrap-boundary coordinates in PerlinNoise.addShiftedAtY0 (hits native path at count=128)
        var noise = new PerlinNoise(RandomSource.create(98765L));
        int count = 128;
        double[] xs = new double[count];
        double[] zs = new double[count];
        double[] specials = {
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                0.0, -0.0, 1.0, -1.0, 1e15, -1e15, 1e20, -1e20,
                Double.MAX_VALUE, -Double.MAX_VALUE, Double.MIN_VALUE, -Double.MIN_VALUE,
                (double) (1 << 24) - 0.125, -((double) (1 << 24) - 0.125),
                (double) (1 << 24), -(double) (1 << 24),
                (double) (1 << 24) + 0.375, -((double) (1 << 24) + 0.375),
                (double) Integer.MAX_VALUE + 10.5, (double) Integer.MIN_VALUE - 10.5
        };
        var rng = new Random(0xBADF00DL);
        for (int i = 0; i < count; i++) {
            xs[i] = i < specials.length ? specials[i] : rng.nextDouble(-1e8, 1e8);
            zs[i] = i < specials.length ? specials[(i * 7 + 3) % specials.length] : rng.nextDouble(-1e8, 1e8);
        }
        float[] actual = new float[count];
        Arrays.fill(actual, 0.125F);
        noise.addShiftedAtY0(xs, zs, actual, count, 1.0, -0.5F);
        for (int i = 0; i < count; i++) {
            float expected = 0.125F + -0.5F * noise.getAtY0(xs[i], zs[i]);
            if (Float.floatToRawIntBits(actual[i]) != Float.floatToRawIntBits(expected)) {
                throw new AssertionError("addShiftedAtY0 non-finite/edge mismatch at " + i
                        + " x=" + xs[i] + " z=" + zs[i] + " expected=" + expected + " actual=" + actual[i]);
            }
        }

        // 2. PerlinNoise.addShiftedAtY0 count bounds validation
        noise.addShiftedAtY0(xs, zs, actual, 0, 1.0, 1.0F);
        noise.addShiftedAtY0(xs, zs, actual, -1, 1.0, 1.0F);
        boolean threw = false;
        try {
            noise.addShiftedAtY0(xs, zs, actual, count + 1, 1.0, 1.0F);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        if (!threw) {
            throw new AssertionError("Expected IllegalArgumentException for count > xs.length");
        }

        // 3. PillowNativeSimd FFM entry-point bounds checks (must reject invalid inputs before crossing FFM)
        if (net.minecraft.util.PillowNativeSimd.isAvailable()) {
            int[] p512 = new int[512];
            float[] g512 = new float[512];
            int[] ok1 = new int[1];
            float[] okf1 = new float[1];
            // Short perm512
            expectIae(() -> net.minecraft.util.PillowNativeSimd.perlinVolume3d(
                    new float[1], new int[511], g512, g512, g512, ok1, ok1, okf1, okf1,
                    ok1, okf1, okf1, okf1, okf1, ok1, ok1, 1, 1, 1, 1, 1.0F, false), "short perm512");
            // Exact critical-volume limit check with otherwise-valid arrays (only the critical bound can reject)
            int overVol = net.minecraft.util.PillowNativeSimd.MAX_CRITICAL_VOLUME + 1;
            expectIaeContaining(() -> net.minecraft.util.PillowNativeSimd.perlinVolume3d(
                    new float[overVol], p512, g512, g512, g512, ok1, ok1, okf1, okf1,
                    new int[overVol], new float[overVol], new float[overVol], okf1, okf1, ok1, new int[]{1},
                    1, 1, overVol, 1, 1.0F, false), "critical", "volume > MAX_CRITICAL_VOLUME");
            // Checked integer multiplication overflow check
            boolean overflowed = false;
            try {
                net.minecraft.util.PillowNativeSimd.perlinVolume3d(
                        new float[1], p512, g512, g512, g512, ok1, ok1, okf1, okf1,
                        ok1, okf1, okf1, okf1, okf1, ok1, new int[]{1}, 10000, 10000, 10000, 1, 1.0F, false);
            } catch (ArithmeticException expected) {
                overflowed = true;
            }
            if (!overflowed) {
                throw new AssertionError("Expected ArithmeticException for overflowing volume dimensions");
            }
            // Short output buffer
            expectIae(() -> net.minecraft.util.PillowNativeSimd.perlinVolume3d(
                    new float[7], p512, g512, g512, g512, new int[2], new int[2], new float[2], new float[2],
                    new int[2], new float[2], new float[2], new float[2], new float[2], new int[2], new int[]{2},
                    2, 2, 2, 1, 1.0F, false), "short out volume");
            // Unsorted / invalid runEnd
            expectIae(() -> net.minecraft.util.PillowNativeSimd.perlinVolume3d(
                    new float[8], p512, g512, g512, g512, new int[2], new int[2], new float[2], new float[2],
                    new int[2], new float[2], new float[2], new float[2], new float[2], new int[2], new int[]{3},
                    2, 2, 2, 1, 1.0F, false), "runEnd > sizeY");
            // Masked invalid active count / index
            expectIae(() -> net.minecraft.util.PillowNativeSimd.smearedMasked(
                    new float[8], p512, g512, g512, g512, new int[2], new int[2], new float[2], new float[2],
                    new int[2], new float[2], new float[2], new int[2], new float[2], new float[2],
                    new int[]{3, 0, 0, 0}, new int[8], 2, 2, 2, 1.0F, false), "activeCount > sizeY");
            expectIae(() -> net.minecraft.util.PillowNativeSimd.smearedMasked(
                    new float[8], p512, g512, g512, g512, new int[2], new int[2], new float[2], new float[2],
                    new int[2], new float[2], new float[2], new int[2], new float[2], new float[2],
                    new int[]{1, 0, 0, 0}, new int[]{2, 0, 0, 0, 0, 0, 0, 0}, 2, 2, 2, 1.0F, false), "activeY >= sizeY");
            // Exact critical-shifted limit check with otherwise-valid arrays (only the critical bound can reject)
            int overShift = net.minecraft.util.PillowNativeSimd.MAX_CRITICAL_SHIFTED + 1;
            expectIaeContaining(() -> net.minecraft.util.PillowNativeSimd.perlinShiftedY0(
                    new double[overShift], new double[overShift], new float[overShift], overShift,
                    1.0, 1.0F, 0.0, 0.0, 0.5F, new int[257], new int[257], new float[2048]), "critical", "shifted > MAX_CRITICAL_SHIFTED");

            // 4. Wave 10: PillowNativeSimd.ActiveMask safety (dimension checks, failed repop, accessor confinement, both layouts, bounds, bit-exact parity)
            var activeMask = new net.minecraft.util.PillowNativeSimd.ActiveMask();
            expectIae(() -> activeMask.populate(new float[7], 2, 2, 2, 0.0F), "short ActiveMask input");
            float[] maskVals = new float[256];
            int[] refCounts = new int[16];
            int[] refActiveY = new int[256];
            int expectedActive = 0;
            for (int c = 0; c < 16; ++c) {
                int cnt = 0;
                for (int y = 0; y < 16; ++y) {
                    boolean active = ((c * 31 + y * 17) & 3) != 0;
                    maskVals[c * 16 + y] = active ? 1.0F : 0.0F;
                    if (active) {
                        refActiveY[c * 16 + cnt++] = y;
                        expectedActive++;
                    }
                }
                refCounts[c] = cnt;
            }
            int populated = activeMask.populate(maskVals, 4, 16, 4, 0.0F);
            if (populated != expectedActive || activeMask.totalActive() != expectedActive) {
                throw new AssertionError("ActiveMask totalActive mismatch: " + populated + " vs " + expectedActive);
            }
            // Verify ActiveMask smearedMasked matches raw-array smearedMasked bit-for-bit on BOTH layouts (xOuter=false & xOuter=true)
            int[] perm512 = new int[512];
            float[] pgx = new float[512];
            float[] pgy = new float[512];
            float[] pgz = new float[512];
            for (int i = 0; i < 512; ++i) {
                perm512[i] = (i * 73 + 19) & 255;
                pgx[i] = (i & 1) == 0 ? 1.0F : -1.0F;
                pgy[i] = (i & 2) == 0 ? 1.0F : 0.0F;
                pgz[i] = (i & 4) == 0 ? 0.0F : -1.0F;
            }
            int[] xp0 = new int[4], xp1 = new int[4], zf = new int[4], yf = new int[16];
            float[] xf = new float[4], xs2 = new float[4], zfr = new float[4], zs2 = new float[4], yfu = new float[16], ys2 = new float[16];
            for (int i = 0; i < 4; ++i) {
                xp0[i] = perm512[i]; xp1[i] = perm512[i + 1]; xf[i] = 0.25F * i; xs2[i] = xf[i];
                zf[i] = i; zfr[i] = 0.2F * i; zs2[i] = zfr[i];
            }
            for (int i = 0; i < 16; ++i) {
                yf[i] = i; yfu[i] = 0.05F * i; ys2[i] = yfu[i];
            }
            for (boolean xOuter : new boolean[]{false, true}) {
                float[] outMask = new float[256];
                float[] outRaw = new float[256];
                net.minecraft.util.PillowNativeSimd.smearedMasked(
                        outMask, perm512, pgx, pgy, pgz, xp0, xp1, xf, xs2, zf, zfr, zs2, yf, yfu, ys2,
                        activeMask, 4, 16, 4, 0.75F, xOuter);
                net.minecraft.util.PillowNativeSimd.smearedMasked(
                        outRaw, perm512, pgx, pgy, pgz, xp0, xp1, xf, xs2, zf, zfr, zs2, yf, yfu, ys2,
                        refCounts, refActiveY, 4, 16, 4, 0.75F, xOuter);
                for (int i = 0; i < 256; ++i) {
                    if (Float.floatToRawIntBits(outMask[i]) != Float.floatToRawIntBits(outRaw[i])) {
                        throw new AssertionError("ActiveMask smearedMasked(xOuter=" + xOuter + ") mismatch at " + i + ": " + outMask[i] + " vs " + outRaw[i]);
                    }
                }
            }
            // Dimension mismatch must throw IllegalArgumentException
            float[] outProbe = new float[256];
            expectIae(() -> net.minecraft.util.PillowNativeSimd.smearedMasked(
                    outProbe, perm512, pgx, pgy, pgz, xp0, xp1, xf, xs2, zf, zfr, zs2, yf, yfu, ys2,
                    activeMask, 4, 8, 4, 0.75F, false), "ActiveMask dimension mismatch");
            // Growth & reuse across larger dimensions (> initial 64 cols / 2048 total)
            int gx = 10, gy = 32, gz = 10; // 100 cols, 3200 total
            float[] bigMask = new float[gx * gy * gz];
            for (int i = 0; i < bigMask.length; i += 3) bigMask[i] = 1.0F;
            int bigPop = activeMask.populate(bigMask, gx, gy, gz, 0.0F);
            int c0 = activeMask.activeCount(0);
            if (bigPop != (bigMask.length + 2) / 3 || c0 <= 0 || c0 >= gy || activeMask.activeY(0) != 0) {
                throw new AssertionError("ActiveMask growth/reuse failed: " + bigPop);
            }
            // Out-of-range column and inactive tail slot must reject stale reads
            boolean oobCol = false;
            try { activeMask.activeCount(gx * gz); } catch (IndexOutOfBoundsException expected) { oobCol = true; }
            if (!oobCol) throw new AssertionError("Expected IndexOutOfBoundsException for activeCount(cols)");
            boolean oobSlot = false;
            try { activeMask.activeY(c0); } catch (IndexOutOfBoundsException expected) { oobSlot = true; }
            if (!oobSlot) throw new AssertionError("Expected IndexOutOfBoundsException for inactive activeY tail slot");
            // Failed repopulation must invalidate previous (10, 32, 10) dimensions AND reject stale activeCount/activeY reads
            expectIae(() -> activeMask.populate(new float[10], 4, 16, 4, 0.0F), "failed ActiveMask repopulation");
            if (activeMask.totalActive() != 0) {
                throw new AssertionError("Failed repopulation must reset totalActive to 0");
            }
            boolean invCount = false;
            try { activeMask.activeCount(0); } catch (IllegalStateException expected) { invCount = true; }
            if (!invCount) throw new AssertionError("Expected IllegalStateException for activeCount(0) after failed repopulation");
            boolean invY = false;
            try { activeMask.activeY(0); } catch (IllegalStateException expected) { invY = true; }
            if (!invY) throw new AssertionError("Expected IllegalStateException for activeY(0) after failed repopulation");
            expectIae(() -> net.minecraft.util.PillowNativeSimd.smearedMasked(
                    new float[gx * gy * gz], perm512, pgx, pgy, pgz,
                    new int[gx], new int[gx], new float[gx], new float[gx],
                    new int[gz], new float[gz], new float[gz],
                    new int[gy], new float[gy], new float[gy],
                    activeMask, gx, gy, gz, 0.75F, false), "invalidated ActiveMask after failed repop (same previous dims)");
            // ActiveMask arithmetic overflow and MAX_CRITICAL_VOLUME + 1 boundary
            boolean maskOverflow = false;
            try {
                activeMask.populate(new float[1], 10000, 10000, 10000, 0.0F);
            } catch (ArithmeticException expected) {
                maskOverflow = true;
            }
            if (!maskOverflow) {
                throw new AssertionError("Expected ArithmeticException for overflowing ActiveMask dimensions");
            }
            float[] overMaskVals = new float[overVol];
            overMaskVals[0] = 1.0F;
            activeMask.populate(overMaskVals, 1, 1, overVol, 0.0F);
            expectIaeContaining(() -> net.minecraft.util.PillowNativeSimd.smearedMasked(
                    new float[overVol], p512, g512, g512, g512, ok1, ok1, okf1, okf1,
                    new int[overVol], new float[overVol], new float[overVol], ok1, okf1, okf1,
                    activeMask, 1, 1, overVol, 1.0F, false), "critical", "ActiveMask volume > MAX_CRITICAL_VOLUME");
            // Repopulate valid 4x16x4 and verify cross-thread rejection across populate, all read accessors, AND smearedMasked downcall
            activeMask.populate(maskVals, 4, 16, 4, 0.0F);
            final Throwable[] crossErrs = new Throwable[5];
            Thread other = new Thread(() -> {
                try { activeMask.populate(maskVals, 4, 16, 4, 0.0F); } catch (Throwable t) { crossErrs[0] = t; }
                try { activeMask.activeCount(0); } catch (Throwable t) { crossErrs[1] = t; }
                try { activeMask.activeY(0); } catch (Throwable t) { crossErrs[2] = t; }
                try { activeMask.totalActive(); } catch (Throwable t) { crossErrs[3] = t; }
                try {
                    net.minecraft.util.PillowNativeSimd.smearedMasked(
                            outProbe, perm512, pgx, pgy, pgz, xp0, xp1, xf, xs2, zf, zfr, zs2, yf, yfu, ys2,
                            activeMask, 4, 16, 4, 0.75F, false);
                } catch (Throwable t) { crossErrs[4] = t; }
            });
            other.start();
            try {
                other.join(5000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            String[] opNames = {"populate", "activeCount", "activeY", "totalActive", "smearedMasked"};
            for (int i = 0; i < crossErrs.length; ++i) {
                if (!(crossErrs[i] instanceof IllegalStateException)) {
                    throw new AssertionError("Expected IllegalStateException on cross-thread ActiveMask." + opNames[i] + ", got: " + crossErrs[i]);
                }
            }
        }
        // Wave 11 native SIMD kernels (when available) + SimpleBitStorage 4/5/6/8-bit exact roundtrip & histogram checks
        verifyWave11SimdAndBitStorage();
    }

    private static void verifyWave11SimdAndBitStorage() {
        java.util.Random rng = new java.util.Random(110011L);

        // 1. rangeChoiceBlendConst: NaN, -0.0, +0.0, exact boundary minInc/maxExc, non-multiple-of-8 tail, aliasing in==out, bounds
        if (net.minecraft.util.PillowNativeSimd.hasRangeBlendConst()) {
            int n = 1029; // non-multiple of 8 & 4
            float[] in = new float[n];
            float[] outRef = new float[n];
            float[] outSimd = new float[n];
            for (int i = 0; i < n; ++i) {
                in[i] = rng.nextFloat() * 4.0F - 2.0F;
                outRef[i] = outSimd[i] = rng.nextFloat() * 10.0F - 5.0F;
            }
            in[0] = Float.NaN;
            in[1] = -0.0F;
            in[2] = +0.0F;
            in[3] = -0.5F; // exact minInc (inclusive)
            in[4] = 0.5F;  // exact maxExc (exclusive)
            in[5] = Float.POSITIVE_INFINITY;
            in[6] = Float.NEGATIVE_INFINITY;
            outRef[0] = outSimd[0] = Float.intBitsToFloat(0x7fc12345); // NaN payload preservation
            float minInc = -0.5F, maxExc = 0.5F, inConst = 42.25F;
            for (int i = 0; i < n; ++i) {
                if (in[i] >= minInc && in[i] < maxExc) outRef[i] = inConst;
            }
            net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(in, outSimd, n, minInc, maxExc, inConst);
            for (int i = 0; i < n; ++i) {
                if (Float.floatToRawIntBits(outRef[i]) != Float.floatToRawIntBits(outSimd[i])) {
                    throw new AssertionError("rangeChoiceBlendConst mismatch at " + i + ": " + outRef[i] + " vs " + outSimd[i]);
                }
            }
            // Aliasing in == out must be safe and exact
            float[] aliasRef = in.clone();
            float[] aliasSimd = in.clone();
            for (int i = 0; i < n; ++i) {
                if (aliasRef[i] >= minInc && aliasRef[i] < maxExc) aliasRef[i] = inConst;
            }
            net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(aliasSimd, aliasSimd, n, minInc, maxExc, inConst);
            for (int i = 0; i < n; ++i) {
                if (Float.floatToRawIntBits(aliasRef[i]) != Float.floatToRawIntBits(aliasSimd[i])) {
                    throw new AssertionError("rangeChoiceBlendConst alias mismatch at " + i);
                }
            }
            // NaN bounds must leave output untouched
            float[] nanOut = outRef.clone();
            net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(in, nanOut, n, Float.NaN, maxExc, -99.0F);
            for (int i = 0; i < n; ++i) {
                if (Float.floatToRawIntBits(outRef[i]) != Float.floatToRawIntBits(nanOut[i])) {
                    throw new AssertionError("rangeChoiceBlendConst NaN minInc modified index " + i);
                }
            }
            net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(in, outSimd, 0, minInc, maxExc, inConst);
            int over = net.minecraft.util.PillowNativeSimd.MAX_CRITICAL_VOLUME + 1;
            expectIaeContaining(() -> net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(
                    new float[over], new float[over], over, minInc, maxExc, inConst), "critical", "rangeChoiceBlendConst > MAX_CRITICAL_VOLUME");
            expectIae(() -> net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(
                    new float[4], new float[8], 8, minInc, maxExc, inConst), "rangeChoiceBlendConst short in");
            expectIae(() -> net.minecraft.util.PillowNativeSimd.rangeChoiceBlendConst(
                    new float[8], new float[4], 8, minInc, maxExc, inConst), "rangeChoiceBlendConst short out");
        }

        // 2. trilinearInterp4x8x4: aligned full + non-zero offset sub-region, NaN/+-Inf/-0.0 corners, bounds & alias guards
        if (net.minecraft.util.PillowNativeSimd.hasTrilinear4x8x4()) {
            int cx = 5, cy = 11, cz = 5;
            float[] cells = new float[cx * cy * cz];
            for (int i = 0; i < cells.length; ++i) cells[i] = rng.nextFloat() * 20.0F - 10.0F;
            cells[0] = -0.0F;
            cells[7] = Float.NaN;
            cells[19] = Float.POSITIVE_INFINITY;
            cells[33] = Float.NEGATIVE_INFINITY;
            int[][] cases = {
                    // {outSx, outSy, outSz, k1, l1, i2, offX, offY, offZ}
                    {16, 80, 16, 4, 10, 4, 0, 0, 0},   // aligned full-volume fast path
                    {20, 88, 20, 4, 10, 4, 2, 4, 3}    // non-zero offset sub-region
            };
            for (int[] c : cases) {
                int outSx = c[0], outSy = c[1], outSz = c[2];
                int k1 = c[3], l1 = c[4], i2 = c[5];
                int offX = c[6], offY = c[7], offZ = c[8];
                float[] outRef = new float[outSx * outSy * outSz];
                float[] outSimd = new float[outSx * outSy * outSz];
                java.util.Arrays.fill(outRef, -7.25F);
                java.util.Arrays.fill(outSimd, -7.25F);
                for (int j2 = 0; j2 < i2; ++j2) {
                    int k2 = Math.min(j2 + 1, cz - 1);
                    int zb0 = j2 * cx, zb1 = k2 * cx;
                    for (int l2 = 0; l2 < k1; ++l2) {
                        int i3x = Math.min(l2 + 1, cx - 1);
                        int c00 = (l2 + zb0) * cy, c10 = (i3x + zb0) * cy, c01 = (l2 + zb1) * cy, c11 = (i3x + zb1) * cy;
                        float v000 = cells[c00], v100 = cells[c10], v001 = cells[c01], v101 = cells[c11];
                        int baseL = offX + (l2 << 2), baseJ1 = offZ + (j2 << 2);
                        for (int j3 = 0; j3 < l1; ++j3) {
                            int k3 = Math.min(j3 + 1, cy - 1);
                            float v010 = cells[c00 + k3], v110 = cells[c10 + k3], v011 = cells[c01 + k3], v111 = cells[c11 + k3];
                            int baseI1 = offY + (j3 << 3);
                            for (int i3 = 0; i3 < 4; ++i3) {
                                float f8 = i3 * 0.25F;
                                float f9 = net.minecraft.util.Mth.lerp(f8, v000, v001);
                                float f10 = net.minecraft.util.Mth.lerp(f8, v010, v011);
                                float f11 = net.minecraft.util.Mth.lerp(f8, v100, v101);
                                float f12 = net.minecraft.util.Mth.lerp(f8, v110, v111);
                                for (int x = 0; x < 4; ++x) {
                                    float fx = x * 0.25F;
                                    float a = fx * (f11 - f9) + f9;
                                    float b = fx * (f12 - f10) + f10;
                                    float s = (b - a) * 0.125F;
                                    int idx = baseI1 + (baseL + x + (baseJ1 + i3) * outSx) * outSy;
                                    for (int y = 0; y < 8; ++y) {
                                        outRef[idx + y] = a;
                                        a += s;
                                    }
                                }
                            }
                            v000 = v010; v100 = v110; v001 = v011; v101 = v111;
                        }
                    }
                }
                net.minecraft.util.PillowNativeSimd.trilinearInterp4x8x4(
                        cells, outSimd, outSx, outSy, outSz, cx, cy, cz, k1, l1, i2, offX, offY, offZ);
                for (int i = 0; i < outRef.length; ++i) {
                    boolean bothNaN = Float.isNaN(outRef[i]) && Float.isNaN(outSimd[i]);
                    if (!bothNaN && Float.floatToRawIntBits(outRef[i]) != Float.floatToRawIntBits(outSimd[i])) {
                        throw new AssertionError("trilinearInterp4x8x4 mismatch off=(" + offX + "," + offY + "," + offZ
                                + ") at " + i + ": " + outRef[i] + " vs " + outSimd[i]);
                    }
                }
            }
            int outSx = 20, outSy = 88, outSz = 20, k1 = 4, l1 = 10, i2 = 4, offX = 2, offY = 4, offZ = 3;
            float[] outSimd = new float[outSx * outSy * outSz];
            expectIae(() -> net.minecraft.util.PillowNativeSimd.trilinearInterp4x8x4(
                    outSimd, outSimd, outSx, outSy, outSz, cx, cy, cz, k1, l1, i2, offX, offY, offZ), "trilinear alias");
            expectIae(() -> net.minecraft.util.PillowNativeSimd.trilinearInterp4x8x4(
                    cells, outSimd, outSx, outSy, outSz, cx, cy, cz, k1, l1, i2, outSx - 15, offY, offZ), "trilinear OOB X");
            int overTri = net.minecraft.util.PillowNativeSimd.MAX_CRITICAL_VOLUME + 8;
            expectIaeContaining(() -> net.minecraft.util.PillowNativeSimd.trilinearInterp4x8x4(
                    new float[2 * 2 * 2], new float[overTri], 1, overTri, 1, 2, 2, 2, 1, 1, 1, 0, 0, 0),
                    "critical", "trilinear > MAX_CRITICAL_VOLUME");
        }

        // 3. bitStorageUnpack4 + SimpleBitStorage 4/5/6/8-bit packAll/unpack/countEntries (full & partial last words)
        if (net.minecraft.util.PillowNativeSimd.hasBitStorageUnpack4()) {
            for (int words : new int[]{0, 1, 2, 17, 256}) {
                long[] raw = new long[words];
                for (int w = 0; w < words; ++w) raw[w] = rng.nextLong();
                int[] simdOut = new int[words * 16];
                net.minecraft.util.PillowNativeSimd.bitStorageUnpack4(raw, simdOut, words);
                for (int w = 0; w < words; ++w) {
                    long v = raw[w];
                    for (int k = 0; k < 16; ++k) {
                        int exp = (int) ((v >>> (k << 2)) & 15L);
                        if (simdOut[(w << 4) + k] != exp) {
                            throw new AssertionError("bitStorageUnpack4 mismatch words=" + words + " w=" + w + " k=" + k);
                        }
                    }
                }
            }
            int overWords = (net.minecraft.util.PillowNativeSimd.MAX_CRITICAL_VOLUME / 16) + 1;
            expectIaeContaining(() -> net.minecraft.util.PillowNativeSimd.bitStorageUnpack4(
                    new long[overWords], new int[overWords * 16], overWords), "critical", "bitStorageUnpack4 > MAX_CRITICAL_VOLUME");
            expectIae(() -> net.minecraft.util.PillowNativeSimd.bitStorageUnpack4(
                    new long[4], new int[32], 4), "bitStorageUnpack4 short out");
        }
        for (int bits : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9}) {
            int maxVal = (1 << bits) - 1;
            for (int sz : new int[]{1, 7, 15, 16, 17, 64, 4096, 4099}) {
                int[] src = new int[sz];
                int[] expectedCounts = bits <= 8 ? new int[1 << bits] : null;
                for (int i = 0; i < sz; ++i) {
                    int v = rng.nextInt(maxVal + 1);
                    src[i] = v;
                    if (expectedCounts != null) expectedCounts[v]++;
                }
                net.minecraft.util.SimpleBitStorage sbs = new net.minecraft.util.SimpleBitStorage(bits, sz, src);
                int[] unpacked = new int[sz];
                sbs.unpack(unpacked);
                for (int i = 0; i < sz; ++i) {
                    if (unpacked[i] != src[i] || sbs.get(i) != src[i]) {
                        throw new AssertionError("SimpleBitStorage roundtrip mismatch bits=" + bits + " sz=" + sz + " i=" + i);
                    }
                }
                if (expectedCounts != null) {
                    int[] gotCounts = new int[1 << bits];
                    sbs.countEntries(gotCounts);
                    if (!java.util.Arrays.equals(expectedCounts, gotCounts)) {
                        throw new AssertionError("SimpleBitStorage countEntries mismatch bits=" + bits + " sz=" + sz);
                    }
                }
            }
        }
    }

    private static void expectIae(Runnable r, String label) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException for " + label);
    }

    private static void expectIaeContaining(Runnable r, String needle, String label) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            if (expected.getMessage() != null && expected.getMessage().contains(needle)) {
                return;
            }
            throw new AssertionError("Unexpected IllegalArgumentException message for " + label + ": " + expected.getMessage());
        }
        throw new AssertionError("Expected IllegalArgumentException(" + needle + ") for " + label);
    }

    private static void verifyFusedDensityAndSplines() {
        var ctx = SamplerContext.builder().build();
        var vol = new DensityVolume(5, 33, 5, -17, -32, 43, 4, 4, 4);
        var noise = new PerlinNoise(RandomSource.create(777L));
        net.minecraft.world.level.levelgen.densityfunction.DensityFunction noiseFn = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction() {
            @Override
            public DensitySampler compileSampler(CompileContext c) {
                return new DensitySampler() {
                    @Override public float sampleValue(SamplerContext s, int x, int y, int z) { return noise.get(x * 0.05, y * 0.05, z * 0.05); }
                    @Override public void sampleVolume(SamplerContext s, DensityBuffer o, DensityVolume v) {
                        o.fill(0.0F);
                        noise.addToVolume(o, v, 0.05, 0.05, 1.0F);
                    }
                };
            }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(2.0F); }
            @Override public int domainAxes() { return AXIS_X | AXIS_Y | AXIS_Z; }
            @Override public net.minecraft.world.level.levelgen.densityfunction.DensityFunction rewriteChildren(net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule rule) { return this; }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.densityfunction.DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };

        // 1. Verify fused Squeeze(ConstMul(x, mul)) and ConstAdd(ConstMul(x, mul), add) for positive & negative mul + NaN + metadata
        for (float mul : new float[]{0.64F, -0.64F}) {
            var mulFn = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                    net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.MUL,
                    noiseFn,
                    new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(mul));
            var squeezeMulFn = new net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction(
                    net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction.Type.SQUEEZE, mulFn);
            var sqSampler = squeezeMulFn.compileSampler(null);
            if (sqSampler.isYInvariant(ctx)) {
                throw new AssertionError("SqueezeMul over 3D noise must not be Y-invariant");
            }
            if (sqSampler.highestOutsideNegRangeY(ctx, vol, vol.minBlockY(), -0.5F) != vol.maxBlockY()) {
                throw new AssertionError("Unexpected highestOutsideNegRangeY on SqueezeMul");
            }
            var sqBuf = DensityBuffer.createUnpooled(vol.size());
            sqSampler.sampleVolume(ctx, sqBuf, vol);
            for (int x = 0; x < vol.sizeX(); x++) for (int z = 0; z < vol.sizeZ(); z++) for (int y = 0; y < vol.sizeY(); y++) {
                int bx = vol.blockX(x), by = vol.blockY(y), bz = vol.blockZ(z);
                float base = noise.get(bx * 0.05, by * 0.05, bz * 0.05) * mul;
                float clamped = Math.clamp(base, -1.0F, 1.0F);
                float expected = clamped / 2.0F - clamped * clamped * clamped / 24.0F;
                if (Float.floatToRawIntBits(sqBuf.get(vol.indexUnchecked(x, y, z))) != Float.floatToRawIntBits(expected)
                        || Float.floatToRawIntBits(sqSampler.sampleValue(ctx, bx, by, bz)) != Float.floatToRawIntBits(expected)) {
                    throw new AssertionError("Fused SqueezeMul mismatch for mul=" + mul + " at " + bx + "," + by + "," + bz);
                }
            }

            var affineFn = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                    net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.ADD,
                    mulFn,
                    new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(-0.125F));
            var affSampler = affineFn.compileSampler(null);
            if (affSampler.isYInvariant(ctx)) {
                throw new AssertionError("ConstAffine over 3D noise must not be Y-invariant");
            }
            if (affSampler.highestOutsideNegRangeY(ctx, vol, vol.minBlockY(), -0.5F) != vol.maxBlockY()) {
                throw new AssertionError("Unexpected highestOutsideNegRangeY on ConstAffine");
            }
            var affBuf = DensityBuffer.createUnpooled(vol.size());
            affSampler.sampleVolume(ctx, affBuf, vol);
            for (int x = 0; x < vol.sizeX(); x++) for (int z = 0; z < vol.sizeZ(); z++) for (int y = 0; y < vol.sizeY(); y++) {
                int bx = vol.blockX(x), by = vol.blockY(y), bz = vol.blockZ(z);
                float expected = noise.get(bx * 0.05, by * 0.05, bz * 0.05) * mul + (-0.125F);
                if (Float.floatToRawIntBits(affBuf.get(vol.indexUnchecked(x, y, z))) != Float.floatToRawIntBits(expected)
                        || Float.floatToRawIntBits(affSampler.sampleValue(ctx, bx, by, bz)) != Float.floatToRawIntBits(expected)) {
                    throw new AssertionError("Fused ConstAffine mismatch for mul=" + mul + " at " + bx + "," + by + "," + bz);
                }
            }
        }

        // NaN input + Y-invariant propagation check for SqueezeMul & ConstAffine
        net.minecraft.world.level.levelgen.densityfunction.DensityFunction yInvNanFn = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction() {
            @Override
            public DensitySampler compileSampler(CompileContext c) {
                return new DensitySampler() {
                    @Override public float sampleValue(SamplerContext s, int x, int y, int z) { return (x & 1) == 0 ? Float.NaN : 0.25F; }
                    @Override public void sampleVolume(SamplerContext s, DensityBuffer o, DensityVolume v) {
                        for (int x = 0; x < v.sizeX(); x++) for (int z = 0; z < v.sizeZ(); z++) for (int y = 0; y < v.sizeY(); y++)
                            o.set(v.indexUnchecked(x, y, z), sampleValue(s, v.blockX(x), v.blockY(y), v.blockZ(z)));
                    }
                    @Override public boolean isYInvariant() { return true; }
                    @Override public int highestOutsideNegRangeY(SamplerContext s, DensityVolume v, int minY, float minB) { return v.minBlockY() + 8; }
                };
            }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(1.0F); }
            @Override public int domainAxes() { return AXIS_X; }
            @Override public net.minecraft.world.level.levelgen.densityfunction.DensityFunction rewriteChildren(net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule rule) { return this; }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.densityfunction.DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        var posNanMul = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.MUL,
                yInvNanFn,
                new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(0.5F));
        var posNanSq = new net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction.Type.SQUEEZE, posNanMul).compileSampler(null);
        var nanMul = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.MUL,
                yInvNanFn,
                new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(-0.5F));
        var nanSq = new net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction.Type.SQUEEZE, nanMul).compileSampler(null);
        var nanAff = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.ADD,
                nanMul,
                new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(0.1F)).compileSampler(null);
        if (!nanSq.isYInvariant(ctx) || !nanAff.isYInvariant(ctx)) {
            throw new AssertionError("Y-invariance lost on SqueezeMul/ConstAffine");
        }
        if (posNanSq.highestOutsideNegRangeY(ctx, vol, vol.minBlockY(), Float.NEGATIVE_INFINITY) != vol.minBlockY() + 8) {
            throw new AssertionError("Positive SqueezeMul must delegate highestOutsideNegRangeY(-Inf)");
        }
        if (nanSq.highestOutsideNegRangeY(ctx, vol, vol.minBlockY(), Float.NEGATIVE_INFINITY) != vol.maxBlockY()) {
            throw new AssertionError("Negative SqueezeMul must conservatively return maxBlockY");
        }
        float expNanSq = Math.clamp(Float.NaN, -1.0F, 1.0F);
        expNanSq = expNanSq / 2.0F - expNanSq * expNanSq * expNanSq / 24.0F;
        if (Float.floatToRawIntBits(nanSq.sampleValue(ctx, 0, 0, 0)) != Float.floatToRawIntBits(expNanSq)) {
            throw new AssertionError("NaN SqueezeMul mismatch: got=" + nanSq.sampleValue(ctx, 0, 0, 0) + " exp=" + expNanSq);
        }
        if (!Float.isNaN(nanAff.sampleValue(ctx, 0, 0, 0))) {
            throw new AssertionError("NaN ConstAffine expected NaN");
        }

        // 2. Verify compiled CubicSpline.asSampler (constant leaves, nested leaves, >8-point binary search, NaN, -0.0, exact knots, lazy range)
        net.minecraft.util.BoundedFloatFunction<float[]> coord0 = new net.minecraft.util.BoundedFloatFunction<>() {
            @Override public float apply(float[] in) { return in[0]; }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(2.0F); }
        };
        net.minecraft.util.BoundedFloatFunction<float[]> coord1 = new net.minecraft.util.BoundedFloatFunction<>() {
            @Override public float apply(float[] in) { return in[1]; }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(2.0F); }
        };
        var innerSpline = net.minecraft.util.CubicSpline.builder(coord1)
                .addPoint(-1.0F, 0.2F, 0.5F)
                .addPoint(0.0F, 1.1F, -0.3F)
                .addPoint(1.0F, -0.4F, 0.25F)
                .build();
        var outerSpline = net.minecraft.util.CubicSpline.builder(coord0)
                .addPoint(-0.8F, -0.5F, 0.1F)
                .addPoint(0.0F, innerSpline)
                .addPoint(0.75F, 2.25F, -0.4F)
                .build();
        var compiledSpline = net.minecraft.util.CubicSpline.asSampler(outerSpline);
        if (!compiledSpline.range().equals(outerSpline.range())) {
            throw new AssertionError("CubicSpline range mismatch");
        }
        // 12-point spline (>8 knots) to exercise binary search path and exact knot boundaries
        var bigBuilder = net.minecraft.util.CubicSpline.builder(coord0);
        float[] bigKnots = {-2.0F, -1.5F, -1.0F, -0.5F, -0.1F, 0.0F, 0.1F, 0.4F, 0.75F, 1.1F, 1.6F, 2.2F};
        for (int k = 0; k < bigKnots.length; k++) {
            float val = (k % 3 == 0) ? (0.3F * k - 1.2F) : (-0.2F * k + 0.7F);
            float deriv = (k == 0 || k == bigKnots.length - 1) ? 0.0F : ((k & 1) == 0 ? 0.35F : -0.45F);
            if (k == 5) {
                bigBuilder.addPoint(bigKnots[k], innerSpline);
            } else {
                bigBuilder.addPoint(bigKnots[k], val, deriv);
            }
        }
        var bigSpline = bigBuilder.build();
        var compiledBig = net.minecraft.util.CubicSpline.asSampler(bigSpline);
        float[] edgeCoords = {
                Float.NaN, -0.0F, +0.0F, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY,
                -3.0F, -2.0F, -1.5F, -1.0F, -0.8F, -0.5F, -0.1F, 0.1F, 0.4F, 0.75F, 1.0F, 1.1F, 1.6F, 2.2F, 3.5F
        };
        for (float a : edgeCoords) {
            for (float b : edgeCoords) {
                float[] pt = {a, b};
                float expOuter = net.minecraft.util.CubicSpline.sample(outerSpline, pt);
                float actOuter = compiledSpline.apply(pt);
                if (Float.floatToRawIntBits(actOuter) != Float.floatToRawIntBits(expOuter)) {
                    throw new AssertionError("Outer CubicSpline edge mismatch at " + Arrays.toString(pt)
                            + " exp=" + expOuter + " act=" + actOuter);
                }
                float expBig = net.minecraft.util.CubicSpline.sample(bigSpline, pt);
                float actBig = compiledBig.apply(pt);
                if (Float.floatToRawIntBits(actBig) != Float.floatToRawIntBits(expBig)) {
                    throw new AssertionError("12-point CubicSpline edge mismatch at " + Arrays.toString(pt)
                            + " exp=" + expBig + " act=" + actBig);
                }
            }
        }
        var rng = new Random(12345L);
        for (int i = 0; i < 4096; i++) {
            float[] pt = {rng.nextFloat(-2.5F, 2.5F), rng.nextFloat(-1.5F, 1.5F)};
            float expected = net.minecraft.util.CubicSpline.sample(outerSpline, pt);
            float actual = compiledSpline.apply(pt);
            if (Float.floatToRawIntBits(actual) != Float.floatToRawIntBits(expected)) {
                throw new AssertionError("CubicSpline compiled mismatch at " + Arrays.toString(pt));
            }
            float expBig = net.minecraft.util.CubicSpline.sample(bigSpline, pt);
            float actBig = compiledBig.apply(pt);
            if (Float.floatToRawIntBits(actBig) != Float.floatToRawIntBits(expBig)) {
                throw new AssertionError("12-point CubicSpline random mismatch at " + Arrays.toString(pt));
            }
        }
        // Lazy range() check: compiling must NOT eagerly invoke coordinate.range()
        final int[] rangeCalls = {0};
        net.minecraft.util.BoundedFloatFunction<float[]> lazyCoord = new net.minecraft.util.BoundedFloatFunction<>() {
            @Override public float apply(float[] in) { return in[0]; }
            @Override public net.minecraft.util.Interval range() {
                rangeCalls[0]++;
                return net.minecraft.util.Interval.ofSymmetric(1.0F);
            }
        };
        var lazySpline = net.minecraft.util.CubicSpline.builder(lazyCoord)
                .addPoint(-1.0F, 0.0F, 0.0F)
                .addPoint(1.0F, 1.0F, 0.0F)
                .build();
        var lazyCompiled = net.minecraft.util.CubicSpline.asSampler(lazySpline);
        if (rangeCalls[0] != 0) {
            throw new AssertionError("CubicSpline.asSampler eagerly evaluated range()");
        }
        lazyCompiled.apply(new float[]{0.25F});
        if (rangeCalls[0] != 0) {
            throw new AssertionError("CubicSpline.CompiledMultipoint.apply unexpectedly evaluated range()");
        }
        lazyCompiled.range();
        if (rangeCalls[0] == 0) {
            throw new AssertionError("CubicSpline.CompiledMultipoint.range() did not compute range");
        }

        // 3. Nested reentrant SplineFunction test (exercises pooled PointSplineInput reentrancy fallback)
        var innerSplineFn = new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction(
                net.minecraft.util.CubicSpline.builder(new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction.Coordinate(noiseFn))
                        .addPoint(-1.0F, -0.5F, 0.2F)
                        .addPoint(0.0F, 0.25F, -0.1F)
                        .addPoint(1.0F, 0.9F, 0.3F)
                        .build());
        var outerSplineFn = new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction(
                net.minecraft.util.CubicSpline.builder(new net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction.Coordinate(innerSplineFn))
                        .addPoint(-1.0F, 0.1F, 0.0F)
                        .addPoint(0.25F, 1.2F, 0.5F)
                        .addPoint(1.0F, -0.3F, -0.2F)
                        .build());
        var reentrantSampler = outerSplineFn.compileSampler(null);
        var reBuf = DensityBuffer.createUnpooled(vol.size());
        reentrantSampler.sampleVolume(ctx, reBuf, vol);
        for (int x = 0; x < vol.sizeX(); x++) for (int z = 0; z < vol.sizeZ(); z++) for (int y = 0; y < vol.sizeY(); y++) {
            float sv = reentrantSampler.sampleValue(ctx, vol.blockX(x), vol.blockY(y), vol.blockZ(z));
            float bv = reBuf.get(vol.indexUnchecked(x, y, z));
            if (Float.floatToRawIntBits(sv) != Float.floatToRawIntBits(bv)) {
                throw new AssertionError("Nested reentrant SplineFunction sampleValue/sampleVolume mismatch at " + x + "," + y + "," + z);
            }
        }
        verifyWave13Kernels(ctx, noise, noiseFn, vol);
    }

    private static void verifyWave13Kernels(SamplerContext ctx, PerlinNoise noise,
            net.minecraft.world.level.levelgen.densityfunction.DensityFunction noiseFn,
            DensityVolume vol) {
        try {
            verifyWave13KernelsChecked(ctx, noise, noiseFn, vol);
            verifyWave14NativeKernels(new SplittableRandom(140014L));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void verifyWave13KernelsChecked(SamplerContext ctx, PerlinNoise noise,
            net.minecraft.world.level.levelgen.densityfunction.DensityFunction noiseFn,
            DensityVolume vol) throws Exception {
        // 1. Interleaved permGrad4 exact parity with permGx/permGy/permGz across all 512 slots
        var fGx = net.minecraft.world.level.levelgen.synth.GradientNoise.class.getDeclaredField("permGx");
        var fGy = net.minecraft.world.level.levelgen.synth.GradientNoise.class.getDeclaredField("permGy");
        var fGz = net.minecraft.world.level.levelgen.synth.GradientNoise.class.getDeclaredField("permGz");
        var fG4 = net.minecraft.world.level.levelgen.synth.GradientNoise.class.getDeclaredField("permGrad4");
        fGx.setAccessible(true); fGy.setAccessible(true); fGz.setAccessible(true); fG4.setAccessible(true);
        float[] gx = (float[]) fGx.get(noise), gy = (float[]) fGy.get(noise), gz = (float[]) fGz.get(noise), g4 = (float[]) fG4.get(noise);
        if (g4.length != 512 * 4) throw new AssertionError("permGrad4 length mismatch: " + g4.length);
        for (int i = 0; i < 512; ++i) {
            int o = i << 2;
            if (Float.floatToRawIntBits(g4[o]) != Float.floatToRawIntBits(gx[i])
                    || Float.floatToRawIntBits(g4[o + 1]) != Float.floatToRawIntBits(gy[i])
                    || Float.floatToRawIntBits(g4[o + 2]) != Float.floatToRawIntBits(gz[i])) {
                throw new AssertionError("permGrad4 mismatch at slot " + i);
            }
        }

        // 2. Beardifier precomputed LUTs (BEARD_CONTRIB_THIN_08 & BEARD_CONTRIB_JUNC_04) exact parity
        var beardCls = net.minecraft.world.level.levelgen.Beardifier.class;
        var fThin = beardCls.getDeclaredField("BEARD_CONTRIB_THIN_08");
        var fJunc = beardCls.getDeclaredField("BEARD_CONTRIB_JUNC_04");
        var mContrib = beardCls.getDeclaredMethod("getBeardContribution", int.class, int.class, int.class, int.class);
        fThin.setAccessible(true); fJunc.setAccessible(true); mContrib.setAccessible(true);
        float[] thinLut = (float[]) fThin.get(null);
        float[] juncLut = (float[]) fJunc.get(null);
        if (thinLut.length != 24 * 24 * 24 || juncLut.length != 24 * 24 * 24) {
            throw new AssertionError("Beardifier LUT length mismatch");
        }
        for (int dx = -12; dx < 12; ++dx) {
            for (int dy = -12; dy < 12; ++dy) {
                for (int dz = -12; dz < 12; ++dz) {
                    int idx = (dz + 12) * 24 * 24 + (dx + 12) * 24 + (dy + 12);
                    float raw = (float) mContrib.invoke(null, dx, dy, dz, dy);
                    if (Float.floatToRawIntBits(thinLut[idx]) != Float.floatToRawIntBits(raw * 0.8F)
                            || Float.floatToRawIntBits(juncLut[idx]) != Float.floatToRawIntBits(raw * 0.4F)) {
                        throw new AssertionError("Beardifier LUT mismatch at (" + dx + "," + dy + "," + dz + ")");
                    }
                }
            }
        }

        // 3. BinaryFunction (Min/Max Y-slice early exit, Add left-const), RangeChoiceFunction (Y-slice early exit), UnaryFunction (branchless Squeeze)
        net.minecraft.world.level.levelgen.densityfunction.DensityFunction yGrad = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction() {
            @Override public DensitySampler compileSampler(CompileContext c) {
                return new DensitySampler() {
                    @Override public float sampleValue(SamplerContext s, int x, int y, int z) { return -2.0F + 4.0F * ((y + 64) / 192.0F); }
                    @Override public void sampleVolume(SamplerContext s, DensityBuffer o, DensityVolume v) {
                        for (int x = 0; x < v.sizeX(); x++) for (int z = 0; z < v.sizeZ(); z++) for (int y = 0; y < v.sizeY(); y++)
                            o.set(v.indexUnchecked(x, y, z), sampleValue(s, v.blockX(x), v.blockY(y), v.blockZ(z)));
                    }
                };
            }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(2.0F); }
            @Override public int domainAxes() { return AXIS_Y; }
            @Override public net.minecraft.world.level.levelgen.densityfunction.DensityFunction rewriteChildren(net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule rule) { return this; }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.densityfunction.DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        var addLeftConst = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.ADD,
                new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(0.0F), noiseFn);
        // True non-ConstantFunction AddSampler left-const +0.0F + (-0.0F) == +0.0F signed-zero check
        net.minecraft.world.level.levelgen.densityfunction.DensityFunction dynZeroLeft = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction() {
            @Override public DensitySampler compileSampler(CompileContext c) {
                return new DensitySampler() {
                    @Override public float sampleValue(SamplerContext s, int x, int y, int z) { return 0.0F; }
                    @Override public void sampleVolume(SamplerContext s, DensityBuffer o, DensityVolume v) { o.fill(0.0F); }
                    @Override public float constantValueForVolume(SamplerContext s, DensityVolume v) { return 0.0F; }
                };
            }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(1.0F); }
            @Override public int domainAxes() { return AXIS_X; }
            @Override public net.minecraft.world.level.levelgen.densityfunction.DensityFunction rewriteChildren(net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule rule) { return this; }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.densityfunction.DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        net.minecraft.world.level.levelgen.densityfunction.DensityFunction negZeroRight = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction() {
            @Override public DensitySampler compileSampler(CompileContext c) {
                return new DensitySampler() {
                    @Override public float sampleValue(SamplerContext s, int x, int y, int z) { return (y & 1) == 0 ? -0.0F : 0.5F; }
                    @Override public void sampleVolume(SamplerContext s, DensityBuffer o, DensityVolume v) {
                        for (int i = 0; i < v.size(); ++i) o.set(i, (i & 1) == 0 ? -0.0F : 0.5F);
                    }
                };
            }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(1.0F); }
            @Override public int domainAxes() { return AXIS_Y; }
            @Override public net.minecraft.world.level.levelgen.densityfunction.DensityFunction rewriteChildren(net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule rule) { return this; }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.densityfunction.DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        var dynAdd = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.ADD, dynZeroLeft, negZeroRight).compileSampler(null);
        var szVol = new DensityVolume(2, 8, 2, 0, 0, 0, 1, 1, 1);
        var szBuf = DensityBuffer.createUnpooled(szVol.size());
        dynAdd.sampleVolume(ctx, szBuf, szVol);
        for (int i = 0; i < szVol.size(); ++i) {
            float exp = (i & 1) == 0 ? 0.0F : 0.5F;
            if (Float.floatToRawIntBits(szBuf.get(i)) != Float.floatToRawIntBits(exp)) {
                throw new AssertionError("AddSampler left +0.0F lost signed-zero parity at " + i + ": bits=" + Integer.toHexString(Float.floatToRawIntBits(szBuf.get(i))));
            }
        }

        // RangeChoiceFunction NaN-only-out-of-range regression (unit-step sizeY=64, single NaN at y=32 -> must NOT compute negative outSubSizeY!)
        net.minecraft.world.level.levelgen.densityfunction.DensityFunction nanOnlyOutInput = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction() {
            @Override public DensitySampler compileSampler(CompileContext c) {
                return new DensitySampler() {
                    @Override public float sampleValue(SamplerContext s, int x, int y, int z) { return (x == 0 && z == 0 && y == 32) ? Float.NaN : 0.0F; }
                    @Override public void sampleVolume(SamplerContext s, DensityBuffer o, DensityVolume v) {
                        for (int x = 0; x < v.sizeX(); ++x) for (int z = 0; z < v.sizeZ(); ++z) for (int y = 0; y < v.sizeY(); ++y)
                            o.set(v.indexUnchecked(x, y, z), sampleValue(s, v.blockX(x), v.blockY(y), v.blockZ(z)));
                    }
                };
            }
            @Override public net.minecraft.util.Interval range() { return net.minecraft.util.Interval.ofSymmetric(2.0F); }
            @Override public int domainAxes() { return AXIS_X | AXIS_Y | AXIS_Z; }
            @Override public net.minecraft.world.level.levelgen.densityfunction.DensityFunction rewriteChildren(net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule rule) { return this; }
            @Override public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.densityfunction.DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        var nanRcVol = new DensityVolume(2, 64, 2, 0, 0, 0, 1, 1, 1);
        var nanRcBuf = DensityBuffer.createUnpooled(nanRcVol.size());
        for (var nanRcFn : new net.minecraft.world.level.levelgen.densityfunction.DensityFunction[]{
                new net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction(nanOnlyOutInput, -1.0F, 1.0F, noiseFn, yGrad),
                new net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction(nanOnlyOutInput, -1.0F, 1.0F,
                        new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(0.25F), yGrad),
                new net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction(nanOnlyOutInput, -1.0F, 1.0F,
                        noiseFn, new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(-0.25F))
        }) {
            var s = nanRcFn.compileSampler(null);
            s.sampleVolume(ctx, nanRcBuf, nanRcVol);
            for (int x = 0; x < nanRcVol.sizeX(); ++x) for (int z = 0; z < nanRcVol.sizeZ(); ++z) for (int y = 0; y < nanRcVol.sizeY(); ++y) {
                float sv = s.sampleValue(ctx, nanRcVol.blockX(x), nanRcVol.blockY(y), nanRcVol.blockZ(z));
                float bv = nanRcBuf.get(nanRcVol.indexUnchecked(x, y, z));
                if (Float.floatToRawIntBits(sv) != Float.floatToRawIntBits(bv)) {
                    throw new AssertionError("RangeChoice NaN-out regression mismatch at (" + x + "," + y + "," + z + "): val=" + sv + " vol=" + bv);
                }
            }
        }
        var minFn = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.MIN, yGrad, noiseFn);
        var maxFn = new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.Type.MAX, yGrad, noiseFn);
        var rcBoth = new net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction(
                yGrad, -0.5F, 0.5F, noiseFn,
                new net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction(
                        net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction.Type.SQUEEZE, noiseFn));
        var rcConstIn = new net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction(
                yGrad, -0.5F, 0.5F,
                new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(0.75F), noiseFn);
        var rcConstOut = new net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction(
                yGrad, -0.5F, 0.5F, noiseFn,
                new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(-0.75F));
        var sqFn = new net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction(
                net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction.Type.SQUEEZE, yGrad);
        var w13Vol = new DensityVolume(4, 48, 4, -32, -64, 48, 4, 4, 4);
        var w13Buf = DensityBuffer.createUnpooled(w13Vol.size());
        for (var fn : new net.minecraft.world.level.levelgen.densityfunction.DensityFunction[]{addLeftConst, minFn, maxFn, rcBoth, rcConstIn, rcConstOut, sqFn}) {
            var s = fn.compileSampler(null);
            s.sampleVolume(ctx, w13Buf, w13Vol);
            for (int x = 0; x < w13Vol.sizeX(); ++x) for (int z = 0; z < w13Vol.sizeZ(); ++z) for (int y = 0; y < w13Vol.sizeY(); ++y) {
                float sv = s.sampleValue(ctx, w13Vol.blockX(x), w13Vol.blockY(y), w13Vol.blockZ(z));
                float bv = w13Buf.get(w13Vol.indexUnchecked(x, y, z));
                if (Float.floatToRawIntBits(sv) != Float.floatToRawIntBits(bv)) {
                    throw new AssertionError("Wave 13 DF volume/value mismatch for " + fn.getClass().getSimpleName()
                            + " at " + x + "," + y + "," + z + ": val=" + sv + " vol=" + bv);
                }
            }
        }

        // 4. Batch-parallel ForceLoad entry points present on ServerLevel & ServerChunkCache
        net.minecraft.server.level.ServerLevel.class.getDeclaredMethod("setChunksForcedBatch",
                net.minecraft.world.level.ChunkPos[].class, boolean.class);
        net.minecraft.server.level.ServerChunkCache.class.getDeclaredMethod("loadForcedChunksBatch",
                java.util.List.class);

        // 5. 26.4-specific kernels (CarvingMask section bitmask, PolymorphicUpscaler sequential streaming & PalettedContainer.packIdsUnchecked)
        try {
            var polyCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.PolymorphicUpscaler");
            // 5a. CarvingMask per-column & per-section bitmask + live Column view + applyFilter + reset (26.4+)
            var cmCls = net.minecraft.world.level.chunk.CarvingMask.class;
            var cm = cmCls.getConstructor(int.class, int.class).newInstance(-64, 319);
            var mGetColIf = cmCls.getMethod("getColumnIfCarved", int.class, int.class);
            var mGetCol = cmCls.getMethod("getColumn", int.class, int.class);
            var mCarve = cmCls.getMethod("carve", int.class, int.class, int.class);
            var mReset = cmCls.getMethod("reset", int.class, int.class);
            var filterCls = Class.forName("net.minecraft.world.level.chunk.CarvingMask$Filter");
            var mApplyFilter = cmCls.getMethod("applyFilter", filterCls);
            if (mGetColIf.invoke(cm, 3, 5) != null) throw new AssertionError("Fresh CarvingMask column must be null");
            Object liveCol = mGetCol.invoke(cm, 3, 5);
            var mHasSec = liveCol.getClass().getMethod("hasCarvedInSection", int.class);
            var mIsCarved = liveCol.getClass().getMethod("isCarved", int.class);
            if ((Boolean) mHasSec.invoke(liveCol, -4) || (Boolean) mHasSec.invoke(liveCol, 0)) {
                throw new AssertionError("Uncarved column must report hasCarvedInSection=false");
            }
            mCarve.invoke(cm, 3, -64, 5); // sec -4
            mCarve.invoke(cm, 3, 15, 5);  // sec 0
            mCarve.invoke(cm, 3, 16, 5);  // sec 1
            if (!(Boolean) mHasSec.invoke(liveCol, -4) || (Boolean) mHasSec.invoke(liveCol, -3)
                    || !(Boolean) mHasSec.invoke(liveCol, 0) || !(Boolean) mHasSec.invoke(liveCol, 1)
                    || (Boolean) mHasSec.invoke(liveCol, 2)) {
                throw new AssertionError("CarvingMask.Column live hasCarvedInSection mismatch");
            }
            Object filterGe16 = java.lang.reflect.Proxy.newProxyInstance(filterCls.getClassLoader(), new Class<?>[]{filterCls},
                    (p, m, a) -> ((Integer) a[1]) >= 16);
            mApplyFilter.invoke(cm, filterGe16);
            if ((Boolean) mHasSec.invoke(liveCol, -4) || (Boolean) mHasSec.invoke(liveCol, 0)
                    || !(Boolean) mHasSec.invoke(liveCol, 1)
                    || (Boolean) mIsCarved.invoke(liveCol, -64) || (Boolean) mIsCarved.invoke(liveCol, 15)
                    || !(Boolean) mIsCarved.invoke(liveCol, 16)) {
                throw new AssertionError("CarvingMask.applyFilter failed to update section bits");
            }
            Object filterFalse = java.lang.reflect.Proxy.newProxyInstance(filterCls.getClassLoader(), new Class<?>[]{filterCls},
                    (p, m, a) -> Boolean.FALSE);
            mApplyFilter.invoke(cm, filterFalse);
            if (mGetColIf.invoke(cm, 3, 5) != null || (Boolean) mHasSec.invoke(liveCol, 1)) {
                throw new AssertionError("CarvingMask.applyFilter(false) must clear carved column and section bits");
            }
            mCarve.invoke(cm, 7, 0, 9);
            mReset.invoke(cm, 0, 255);
            if (mGetColIf.invoke(cm, 7, 9) != null || (Boolean) mHasSec.invoke(mGetCol.invoke(cm, 7, 9), 0)) {
                throw new AssertionError("CarvingMask.reset failed to clear carved bits");
            }
            // Tall-world > 32 sections conservative fallback (-1 sectionBits)
            var tallCm = cmCls.getConstructor(int.class, int.class).newInstance(-64, 575);
            mCarve.invoke(tallCm, 1, 560, 2); // relSec = (560>>4) - (-4) = 39 >= 32 -> -1
            Object tallCol = mGetCol.invoke(tallCm, 1, 2);
            if (!(Boolean) mHasSec.invoke(tallCol, 35) || !(Boolean) mIsCarved.invoke(tallCol, 560)) {
                throw new AssertionError("Tall-world CarvingMask conservative section fallback failed");
            }

            // 5b. PolymorphicUpscaler sequential streaming bit-exactness (4x8x4 + signed zero + overflow + 2x4x2 generic + 2D bilinear)
            var planCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.Upscaler$AxisPlan");
            var paramsCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.Upscaler$Parameters");
            var modeCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction$Mode");
            Object linMode = Enum.valueOf((Class<Enum>) modeCls, "INTERPOLATE_LINEAR");
            Object nearMode = Enum.valueOf((Class<Enum>) modeCls, "NEAREST_NEIGHBOR");
            Object params = paramsCls.getConstructor(modeCls, modeCls, modeCls, int.class, int.class, int.class)
                    .newInstance(linMode, linMode, linMode, 4, 8, 4);
            Object upscaler = polyCls.getConstructor(paramsCls).newInstance(params);
            var planCtor = planCls.getConstructor(modeCls, boolean.class, int.class, int.class, int.class, int.class, int.class, int.class);
            Object xPlan = planCtor.newInstance(linMode, false, 5, 0, 4, 4, 0, 4);
            Object yPlan = planCtor.newInstance(linMode, false, 49, -64, 8, 48, 0, 8);
            Object zPlan = planCtor.newInstance(linMode, false, 5, 0, 4, 4, 0, 4);
            var srcVol = new DensityVolume(5, 49, 5, 0, -64, 0, 4, 8, 4);
            var dstVol = new DensityVolume(16, 384, 16, 0, -64, 0, 1, 1, 1);
            var srcBuf = DensityBuffer.createUnpooled(srcVol.size());
            var dstBuf = DensityBuffer.createUnpooled(dstVol.size());
            var r = new Random(26413L);
            for (int i = 0; i < srcVol.size(); ++i) srcBuf.set(i, r.nextFloat(-2.0F, 2.0F));
            // Inject IEEE-754 edge cases:
            // (0,0,0) = -0.0F with negative neighbors (-1.0F) so XZ interpolation preserves f1 == -0.0F (0x80000000),
            // distinguishing vanilla `f1 + f3 * 0.0F` (+0.0F) from `out[pos] = f1` (-0.0F).
            // (2,0,0) = -3e38F -> (2,1,0) = +3e38F (overflow => f3 = +Inf => f3 * 0.0F = NaN at Y=0).
            srcBuf.set(srcVol.indexUnchecked(0, 0, 0), -0.0F);
            srcBuf.set(srcVol.indexUnchecked(1, 0, 0), -1.0F);
            srcBuf.set(srcVol.indexUnchecked(0, 0, 1), -1.0F);
            srcBuf.set(srcVol.indexUnchecked(1, 0, 1), -1.0F);
            srcBuf.set(srcVol.indexUnchecked(0, 1, 0), 1.0F);
            srcBuf.set(srcVol.indexUnchecked(2, 0, 0), -3.0E38F);
            srcBuf.set(srcVol.indexUnchecked(2, 1, 0), 3.0E38F);
            var mUpscale = polyCls.getMethod("doUpscale", planCls, planCls, planCls, DensityBuffer.class, DensityVolume.class, DensityBuffer.class, DensityVolume.class);
            mUpscale.invoke(upscaler, xPlan, yPlan, zPlan, dstBuf, dstVol, srcBuf, srcVol);
            float[] src = srcBuf.rawValues();
            float[] dst = dstBuf.rawValues();
            for (int ix = 0; ix < 16; ++ix) {
                int cx = ix >> 2; float cx2 = (ix & 3) / 4.0F; float cx1 = 1.0F - cx2;
                for (int iz = 0; iz < 16; ++iz) {
                    int cz = iz >> 2; float cz2 = (iz & 3) / 4.0F; float cz1 = 1.0F - cz2;
                    int b00 = srcVol.indexUnchecked(cx, 0, cz);
                    int b10 = srcVol.indexUnchecked(cx + 1, 0, cz);
                    int b01 = srcVol.indexUnchecked(cx, 0, cz + 1);
                    int b11 = srcVol.indexUnchecked(cx + 1, 0, cz + 1);
                    int dBase = dstVol.indexUnchecked(ix, 0, iz);
                    for (int iy = 0; iy < 384; ++iy) {
                        int cy = iy >> 3; int subY = iy & 7;
                        float f1 = cz1 * (cx1 * src[b00 + cy] + cx2 * src[b10 + cy])
                                + cz2 * (cx1 * src[b01 + cy] + cx2 * src[b11 + cy]);
                        float f2 = cz1 * (cx1 * src[b00 + cy + 1] + cx2 * src[b10 + cy + 1])
                                + cz2 * (cx1 * src[b01 + cy + 1] + cx2 * src[b11 + cy + 1]);
                        float f3 = (f2 - f1) * (1.0F / 8.0F);
                        float exp = f1 + f3 * (float) subY;
                        float act = dst[dBase + iy];
                        if (Float.floatToRawIntBits(act) != Float.floatToRawIntBits(exp)) {
                            throw new AssertionError("PolymorphicUpscaler 4x8x4 mismatch at (" + ix + "," + iy + "," + iz + "): got=" + act + " exp=" + exp);
                        }
                    }
                }
            }
            // Explicit raw-bit checks: confirm intermediate f1 is -0.0F (0x80000000) while output is +0.0F (0x00000000),
            // and overflow cell (2,0,0 -> ix=8,iy=0,iz=0) produces NaN.
            float f1NegZeroCheck = 1.0F * (1.0F * src[srcVol.indexUnchecked(0, 0, 0)] + 0.0F * src[srcVol.indexUnchecked(1, 0, 0)])
                    + 0.0F * (1.0F * src[srcVol.indexUnchecked(0, 0, 1)] + 0.0F * src[srcVol.indexUnchecked(1, 0, 1)]);
            if (Float.floatToRawIntBits(f1NegZeroCheck) != 0x80000000) {
                throw new AssertionError("Test setup broken: expected f1 == -0.0F, got bits=" + Integer.toHexString(Float.floatToRawIntBits(f1NegZeroCheck)));
            }
            if (Float.floatToRawIntBits(dst[dstVol.indexUnchecked(0, 0, 0)]) != 0x00000000) {
                throw new AssertionError("4x8x4 -0.0F at Y=0 must canonicalize to +0.0F like vanilla");
            }
            if (!Float.isNaN(dst[dstVol.indexUnchecked(8, 0, 0)])) {
                throw new AssertionError("4x8x4 overflow (-3e38..3e38) at Y=0 must produce NaN like vanilla");
            }
            // Generic aligned 2x4x2 trilinear + 2D bilinear (NEAREST_NEIGHBOR Y=1)
            Object params242 = paramsCls.getConstructor(modeCls, modeCls, modeCls, int.class, int.class, int.class)
                    .newInstance(linMode, linMode, linMode, 2, 4, 2);
            Object upscaler242 = polyCls.getConstructor(paramsCls).newInstance(params242);
            var src242V = new DensityVolume(5, 5, 5, 0, 0, 0, 2, 4, 2);
            var dst242V = new DensityVolume(8, 16, 8, 0, 0, 0, 1, 1, 1);
            var src242B = DensityBuffer.createUnpooled(src242V.size());
            var dst242B = DensityBuffer.createUnpooled(dst242V.size());
            for (int i = 0; i < src242V.size(); ++i) src242B.set(i, r.nextFloat(-2.0F, 2.0F));
            mUpscale.invoke(upscaler242,
                    planCtor.newInstance(linMode, false, 5, 0, 2, 4, 0, 2),
                    planCtor.newInstance(linMode, false, 5, 0, 4, 4, 0, 4),
                    planCtor.newInstance(linMode, false, 5, 0, 2, 4, 0, 2),
                    dst242B, dst242V, src242B, src242V);
            float[] s242 = src242B.rawValues(), d242 = dst242B.rawValues();
            for (int ix = 0; ix < 8; ++ix) for (int iz = 0; iz < 8; ++iz) for (int iy = 0; iy < 16; ++iy) {
                int cx = ix >> 1, cz = iz >> 1, cy = iy >> 2;
                float cx2 = (ix & 1) * 0.5F, cx1 = 1.0F - cx2, cz2 = (iz & 1) * 0.5F, cz1 = 1.0F - cz2;
                int b00 = src242V.indexUnchecked(cx, 0, cz), b10 = src242V.indexUnchecked(cx + 1, 0, cz),
                    b01 = src242V.indexUnchecked(cx, 0, cz + 1), b11 = src242V.indexUnchecked(cx + 1, 0, cz + 1);
                float f1 = cz1 * (cx1 * s242[b00 + cy] + cx2 * s242[b10 + cy]) + cz2 * (cx1 * s242[b01 + cy] + cx2 * s242[b11 + cy]);
                float f2 = cz1 * (cx1 * s242[b00 + cy + 1] + cx2 * s242[b10 + cy + 1]) + cz2 * (cx1 * s242[b01 + cy + 1] + cx2 * s242[b11 + cy + 1]);
                float exp = f1 + ((f2 - f1) * 0.25F) * (float) (iy & 3);
                if (Float.floatToRawIntBits(d242[dst242V.indexUnchecked(ix, iy, iz)]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("PolymorphicUpscaler 2x4x2 mismatch at (" + ix + "," + iy + "," + iz + ")");
                }
            }
            Object params2d = paramsCls.getConstructor(modeCls, modeCls, modeCls, int.class, int.class, int.class)
                    .newInstance(linMode, nearMode, linMode, 4, 1, 4);
            Object upscaler2d = polyCls.getConstructor(paramsCls).newInstance(params2d);
            var src2dV = new DensityVolume(5, 1, 5, 0, 0, 0, 4, 1, 4);
            var dst2dV = new DensityVolume(16, 1, 16, 0, 0, 0, 1, 1, 1);
            var src2dB = DensityBuffer.createUnpooled(src2dV.size());
            var dst2dB = DensityBuffer.createUnpooled(dst2dV.size());
            for (int i = 0; i < src2dV.size(); ++i) src2dB.set(i, r.nextFloat(-2.0F, 2.0F));
            mUpscale.invoke(upscaler2d,
                    planCtor.newInstance(linMode, false, 5, 0, 4, 4, 0, 4),
                    planCtor.newInstance(nearMode, true, 1, 0, 1, 1, 0, 1),
                    planCtor.newInstance(linMode, false, 5, 0, 4, 4, 0, 4),
                    dst2dB, dst2dV, src2dB, src2dV);
            float[] s2d = src2dB.rawValues(), d2d = dst2dB.rawValues();
            for (int ix = 0; ix < 16; ++ix) for (int iz = 0; iz < 16; ++iz) {
                int cx = ix >> 2, cz = iz >> 2;
                float cx2 = (ix & 3) * 0.25F, cx1 = 1.0F - cx2;
                float f = cx1 * s2d[src2dV.indexUnchecked(cx, 0, cz)] + cx2 * s2d[src2dV.indexUnchecked(cx + 1, 0, cz)];
                float f1 = cx1 * s2d[src2dV.indexUnchecked(cx, 0, cz + 1)] + cx2 * s2d[src2dV.indexUnchecked(cx + 1, 0, cz + 1)];
                float exp = f + ((f1 - f) * 0.25F) * (float) (iz & 3);
                if (Float.floatToRawIntBits(d2d[dst2dV.indexUnchecked(ix, 0, iz)]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("PolymorphicUpscaler 2D bilinear mismatch at (" + ix + "," + iz + ")");
                }
            }

            // PalettedContainer.packIdsUnchecked roundtrip across 1/2/3/4/5/6-bit 4096-cell biome containers
            var strategyCls = net.minecraft.world.level.chunk.Strategy.class;
            var mCreateForBiomes = strategyCls.getMethod("createForBiomes", net.minecraft.core.IdMap.class);
            var idMap = new net.minecraft.core.IdMap<String>() {
                private final String[] vals = new String[64];
                { for (int i = 0; i < 64; ++i) vals[i] = "b" + i; }
                @Override public int getId(String v) { for (int i = 0; i < 64; ++i) if (vals[i].equals(v)) return i; return -1; }
                @Override public String byId(int id) { return id >= 0 && id < 64 ? vals[id] : null; }
                @Override public int size() { return 64; }
                @Override public java.util.Iterator<String> iterator() { return java.util.Arrays.asList(vals).iterator(); }
            };
            @SuppressWarnings("unchecked")
            var strat = (net.minecraft.world.level.chunk.Strategy<String>) mCreateForBiomes.invoke(null, idMap);
            var mCanBulk = net.minecraft.world.level.chunk.PalettedContainer.class.getMethod("canBulkPack4096");
            var mIdFor = net.minecraft.world.level.chunk.PalettedContainer.class.getMethod("idForUnchecked", Object.class);
            var mPackIds = net.minecraft.world.level.chunk.PalettedContainer.class.getMethod("packIdsUnchecked", int[].class);
            var mRecreate = net.minecraft.world.level.chunk.PalettedContainer.class.getMethod("recreate", Object.class, int.class);
            var basePc = new net.minecraft.world.level.chunk.PalettedContainer<>(idMap.byId(0), strat);
            for (int bits : new int[]{1, 2, 3, 4, 5, 6}) {
                @SuppressWarnings("unchecked")
                var pc = (net.minecraft.world.level.chunk.PalettedContainer<String>) mRecreate.invoke(basePc, idMap.byId(0), bits);
                if (!((Boolean) mCanBulk.invoke(pc))) {
                    throw new AssertionError("Expected canBulkPack4096() == true for bits=" + bits);
                }
                int distinct = Math.min(1 << bits, 64);
                int[] mappedIds = new int[distinct];
                for (int k = 0; k < distinct; ++k) {
                    mappedIds[k] = (Integer) mIdFor.invoke(pc, idMap.byId(k));
                }
                int[] cells = new int[4096];
                String[] expected = new String[4096];
                for (int idx = 0; idx < 4096; ++idx) {
                    int k = r.nextInt(distinct);
                    cells[idx] = mappedIds[k];
                    expected[idx] = idMap.byId(k);
                }
                mPackIds.invoke(pc, (Object) cells);
                for (int y = 0; y < 16; ++y) for (int z = 0; z < 16; ++z) for (int x = 0; x < 16; ++x) {
                    int idx = (y << 8) | (z << 4) | x;
                    String got = pc.get(x, y, z);
                    if (!expected[idx].equals(got)) {
                        throw new AssertionError("packIdsUnchecked mismatch bits=" + bits + " at (" + x + "," + y + "," + z + "): got=" + got + " exp=" + expected[idx]);
                    }
                }
            }
        } catch (ClassNotFoundException ignored) {
            // 26.3 does not have PolymorphicUpscaler (uses InterpolatedFunction)
        }
    }

    private static void verifyWave14NativeKernels(SplittableRandom r) throws Exception {
        // Always run Java-only Wave 14 parity checks even if native SIMD is disabled
        verifyWave14JavaParity(r);

        boolean requireNative = Boolean.getBoolean("pillowmc.requireNative")
                || !"false".equalsIgnoreCase(System.getProperty("pillowmc.nativeSimd"));
        if (!PillowNativeSimd.isAvailable()) {
            if (requireNative) {
                throw new AssertionError("Expected PillowNativeSimd.isAvailable() == true (pass -Dpillowmc.nativeSimd=false to explicitly skip native tests)");
            }
            return;
        }
        // 1. UnarySqueeze (hasMul=false and hasMul=true, including NaN, -0.0F, +0.0F, ±Inf, ±1, random floats)
        if (!PillowNativeSimd.hasUnarySqueeze()) {
            throw new AssertionError("Expected PillowNativeSimd.hasUnarySqueeze() == true");
        }
        float[] edgeVals = new float[]{
                0.0F, -0.0F, 1.0F, -1.0F, 2.5F, -2.5F, 0.5F, -0.5F,
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                Float.MIN_VALUE, -Float.MIN_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE
        };
        for (boolean hasMul : new boolean[]{false, true}) {
            float mul = hasMul ? 0.64F : 1.0F;
            float[] buf = new float[273];
            for (int i = 0; i < edgeVals.length; ++i) buf[i] = edgeVals[i];
            for (int i = edgeVals.length; i < buf.length; ++i) buf[i] = r.nextFloat(-3.0F, 3.0F);
            float[] ref = buf.clone();
            PillowNativeSimd.unarySqueeze(buf, buf.length, hasMul, mul);
            for (int i = 0; i < buf.length; ++i) {
                float v = hasMul ? (ref[i] * mul) : ref[i];
                float f1 = Math.max(-1.0F, Math.min(1.0F, v));
                float exp = f1 * 0.5F - (f1 * f1 * f1) / 24.0F;
                if (Float.isNaN(exp)) {
                    if (!Float.isNaN(buf[i])) {
                        throw new AssertionError("unarySqueeze NaN lost at i=" + i + " hasMul=" + hasMul + " got=" + buf[i]);
                    }
                } else if (Float.floatToRawIntBits(buf[i]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("unarySqueeze bit mismatch at i=" + i + " hasMul=" + hasMul
                            + " in=" + ref[i] + " got=" + buf[i] + " exp=" + exp);
                }
            }
        }

        // 2. UpscaleTrilinear4x8x4 (aligned + unaligned Y) & UpscaleBilinear2d4x4
        if (!PillowNativeSimd.hasUpscale4x8x4() || !PillowNativeSimd.hasUpscale4x8x4UnalignedY() || !PillowNativeSimd.hasUpscaleBilinear2d4x4()) {
            throw new AssertionError("Expected native upscale kernels available");
        }
        {
            int cx = 4, cy = 48, cz = 4;
            float[] in = new float[(cx + 1) * (cz + 1) * (cy + 1)];
            for (int i = 0; i < in.length; ++i) in[i] = r.nextFloat(-2.0F, 2.0F);
            in[0] = -0.0F; in[1] = -0.0F;
            float[] out = new float[16 * 384 * 16];
            int inSX = (cz + 1) * (cy + 1), inSZ = cy + 1;
            int outSX = 16 * 384, outSZ = 384;
            PillowNativeSimd.upscaleTrilinear4x8x4(in, out, cx, cy, cz, inSX, inSZ, outSX, outSZ);
            for (int ix = 0; ix < 16; ++ix) for (int iz = 0; iz < 16; ++iz) for (int iy = 0; iy < 384; ++iy) {
                int gx = ix >> 2, gz = iz >> 2, gy = iy >> 3;
                float cx2 = (ix & 3) * 0.25F, cx1 = 1.0F - cx2;
                float cz2 = (iz & 3) * 0.25F, cz1 = 1.0F - cz2;
                int b00 = gx * inSX + gz * inSZ, b10 = b00 + inSX, b01 = b00 + inSZ, b11 = b10 + inSZ;
                float f1 = cz1 * (cx1 * in[b00 + gy] + cx2 * in[b10 + gy]) + cz2 * (cx1 * in[b01 + gy] + cx2 * in[b11 + gy]);
                float f2 = cz1 * (cx1 * in[b00 + gy + 1] + cx2 * in[b10 + gy + 1]) + cz2 * (cx1 * in[b01 + gy + 1] + cx2 * in[b11 + gy + 1]);
                float exp = f1 + ((f2 - f1) * 0.125F) * (float) (iy & 7);
                float act = out[ix * outSX + iz * outSZ + iy];
                if (Float.floatToRawIntBits(act) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("native upscaleTrilinear4x8x4 mismatch at (" + ix + "," + iy + "," + iz + ")");
                }
            }
            // Unaligned Y: minCellOutY = -3, outSizeY = 27, cyCount = 4
            int uCy = 4, uOutY = 27, uMinY = -3;
            float[] uIn = new float[5 * 5 * (uCy + 1)];
            for (int i = 0; i < uIn.length; ++i) uIn[i] = r.nextFloat(-2.0F, 2.0F);
            float[] uOut = new float[16 * uOutY * 16];
            int uInSX = 5 * (uCy + 1), uInSZ = uCy + 1;
            int uOutSX = 16 * uOutY, uOutSZ = uOutY;
            PillowNativeSimd.upscaleTrilinear4x8x4UnalignedY(uIn, uOut, 4, uCy, 4, uMinY, uOutY, uInSX, uInSZ, uOutSX, uOutSZ);
            for (int ix = 0; ix < 16; ++ix) for (int iz = 0; iz < 16; ++iz) {
                int gx = ix >> 2, gz = iz >> 2;
                float cx2 = (ix & 3) * 0.25F, cx1 = 1.0F - cx2;
                float cz2 = (iz & 3) * 0.25F, cz1 = 1.0F - cz2;
                int b00 = gx * uInSX + gz * uInSZ, b10 = b00 + uInSX, b01 = b00 + uInSZ, b11 = b10 + uInSZ;
                for (int c = 0; c < uCy; ++c) {
                    int cellOutY = uMinY + c * 8;
                    int y0 = Math.max(0, -cellOutY), y1 = Math.min(8, uOutY - cellOutY) - 1;
                    float f1 = cz1 * (cx1 * uIn[b00 + c] + cx2 * uIn[b10 + c]) + cz2 * (cx1 * uIn[b01 + c] + cx2 * uIn[b11 + c]);
                    float f2 = cz1 * (cx1 * uIn[b00 + c + 1] + cx2 * uIn[b10 + c + 1]) + cz2 * (cx1 * uIn[b01 + c + 1] + cx2 * uIn[b11 + c + 1]);
                    float f3 = (f2 - f1) * 0.125F;
                    for (int iy = y0; iy <= y1; ++iy) {
                        float exp = f1 + f3 * (float) iy;
                        float act = uOut[ix * uOutSX + iz * uOutSZ + cellOutY + iy];
                        if (Float.floatToRawIntBits(act) != Float.floatToRawIntBits(exp)) {
                            throw new AssertionError("native upscaleTrilinear4x8x4UnalignedY mismatch");
                        }
                    }
                }
            }
            // Alias rejection guard
            boolean threwAlias = false;
            try {
                PillowNativeSimd.upscaleTrilinear4x8x4(in, in, 1, 1, 1, 10, 2, 10, 2);
            } catch (IllegalArgumentException expected) {
                threwAlias = true;
            }
            if (!threwAlias) throw new AssertionError("upscaleTrilinear4x8x4 must reject aliased in==out");
        }

        // 3. PackFlatCells (4/5/6/8-bit + out-of-bounds sid safety)
        if (!PillowNativeSimd.hasPackFlatCells()) {
            throw new AssertionError("Expected PillowNativeSimd.hasPackFlatCells() == true");
        }
        {
            short[] cells = new short[4096];
            byte[] index = new byte[128];
            for (int i = 0; i < 128; ++i) index[i] = (byte) (i & 127);
            for (int bits : new int[]{4, 5, 6, 8}) {
                int mask = (1 << bits) - 1;
                for (int i = 0; i < 4096; ++i) cells[i] = (short) (i == 4095 ? 500 : r.nextInt(Math.min(128, 1 << bits)));
                long[] raw = new long[512];
                int words = PillowNativeSimd.packFlatCells(cells, index, raw, bits);
                int perWord = 64 / bits;
                int expWords = (4096 + perWord - 1) / perWord;
                if (words != expWords) throw new AssertionError("packFlatCells word count mismatch bits=" + bits);
                for (int i = 0; i < 4096; ++i) {
                    int w = i / perWord, sh = (i % perWord) * bits;
                    int got = (int) ((raw[w] >>> sh) & mask);
                    int sid = cells[i] & 0xFFFF;
                    int exp = sid < index.length ? (index[sid] & mask) : 0;
                    if (got != exp) throw new AssertionError("packFlatCells mismatch bits=" + bits + " i=" + i);
                }
            }
        }

        // 4. Native Light BFS Drain (pause/resume rc=1..5, mixed+occluded sections, dirMask preservation, Java oracle parity, partial-height guard)
        //    + Production ParallelChunkLighter.packNibbleLayerSlice + FlatBlockStateIndex.emptyShapeByteTable()
        if (!PillowNativeSimd.hasLightBfsDrain() || !PillowNativeSimd.hasPackLightNibbles()) {
            throw new AssertionError("Expected native lighting BFS + nibble packer available");
        }
        {
            // 4a. Partial-height rejection (must require full-section geometry maxLightHeight == lightSecCount << 4)
            boolean threwPartial = false;
            try {
                PillowNativeSimd.lightBfsDrain(
                        new int[16], new int[]{0, 0, 0, -1},
                        new byte[4096], 1, new int[9 * 4], new byte[9 * 4], new int[1],
                        new int[9], new byte[9 * 2], new int[9 * 2], new short[0], 0,
                        new byte[]{1}, new byte[]{1}, new short[]{0},
                        2, 4, 60, 1024);
            } catch (IllegalArgumentException expected) {
                threwPartial = true;
            }
            if (!threwPartial) {
                throw new AssertionError("lightBfsDrain must reject partial maxLightHeight != (lightSecCount << 4)");
            }

            // 4b. Multi-section mixed + occluded + pause/resume (rc=1 NEED_FLAT, rc=2 NEED_QUEUE, rc=3 NEED_LIGHT_SLAB, rc=4 JAVA_FALLBACK, rc=5 SAFEPOINT_YIELD)
            int worldSecs = 2, lightSecs = 4, maxH = lightSecs << 4;
            int[] queue = new int[16]; // intentionally tiny to force rc=2 NEED_QUEUE
            int[] state = new int[]{0, 0, 1, -1};
            int lightSlabCap = 1; // intentionally 1 to force rc=3 NEED_LIGHT_SLAB when crossing section boundary
            byte[] lightSlab = new byte[lightSlabCap * 4096];
            int[] slotToSlab = new int[9 * lightSecs];
            java.util.Arrays.fill(slotToSlab, -1);
            byte[] secFill = new byte[9 * lightSecs];
            int[] dirtySlots = new int[lightSlabCap];
            int[] colTopSec = new int[9];
            java.util.Arrays.fill(colTopSec, lightSecs);
            byte[] secKind = new byte[9 * worldSecs];
            int[] wIdxToFlat = new int[9 * worldSecs];
            java.util.Arrays.fill(wIdxToFlat, -1);
            int flatSlabCap = 0;
            short[] flatSlab = new short[0];

            // State IDs: 0=air(damp=1,empty=1,mask=0), 1=tinted glass(damp=3,empty=1,mask=0),
            // 2=full-west-face blocker(damp=1,empty=0,mask=(1<<4)|(1<<(4+6))), 3=partial-east-face(damp=1,empty=0,mask=(1<<5)),
            // 4=partial-west-face(damp=1,empty=0,mask=(1<<4)) -> pair (3 -> +X -> 4) triggers rc=4 JAVA_FALLBACK!
            byte[] damp = new byte[]{1, 3, 1, 1, 1};
            byte[] emptyB = new byte[]{1, 1, 0, 0, 0};
            short[] faceM = new short[]{0, 0, (short) ((1 << 4) | (1 << 10)), (short) (1 << 5), (short) (1 << 4)};

            // Mark center world section 0 (lsy=1) as mixed (secKind=3) to force rc=1 NEED_FLAT!
            int centerWIdx = 4 * worldSecs + 0;
            secKind[centerWIdx] = 3;
            short[] mixedFlat = new short[4096];
            // Place tinted glass at (14, 8, 8), full west blocker at (13, 8, 8) blocking -X->+X, partial pair at (12, 8, 8)=3 and (13, 8, 8)?
            // Put source near +X section boundary (lx=14, ly=8, lz=8) so light crosses into neighbor section cidx=5 (forcing rc=3)!
            mixedFlat[(8 << 8) | (8 << 4) | 13] = 1; // damp=3 tinted glass at lx=13
            mixedFlat[(8 << 8) | (8 << 4) | 12] = 2; // full-west blocker at lx=12
            mixedFlat[(8 << 8) | (7 << 4) | 14] = 3; // partial-east at (14,8,7)
            mixedFlat[(8 << 8) | (7 << 4) | 15] = 4; // partial-west at (15,8,7) -> triggers rc=4 when propagating +X from (14,8,7) to (15,8,7)

            int centerSlot = 4 * lightSecs + 1;
            slotToSlab[centerSlot] = 0;
            secFill[centerSlot] = 2;
            dirtySlots[0] = centerSlot;
            int srcOff = (8 << 8) | (8 << 4) | 14;
            lightSlab[srcOff] = 10;
            // Source at gx=16+14=30, gz=16+8=24, gy=16+8=24
            queue[0] = (30 & 63) | ((24 & 63) << 6) | ((24 & 511) << 12) | (10 << 21) | (0x3F << 25) | Integer.MIN_VALUE;
            state[1] = 1;

            boolean sawRc1 = false, sawRc2 = false, sawRc3 = false, sawRc4 = false, sawRc5 = false;
            int[] dxD = {0, 0, 0, 0, -1, 1}, dyD = {-1, 1, 0, 0, 0, 0}, dzD = {0, 0, -1, 1, 0, 0};
            int[] skipOpp = {0x3F & ~2, 0x3F & ~1, 0x3F & ~8, 0x3F & ~4, 0x3F & ~32, 0x3F & ~16};
            int iters = 0;
            while (state[0] < state[1]) {
                if (++iters > 50_000) throw new AssertionError("Native lightBfsDrain resume loop did not terminate");
                int rc = PillowNativeSimd.lightBfsDrain(
                        queue, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots,
                        colTopSec, secKind, wIdxToFlat, flatSlab, flatSlabCap,
                        damp, emptyB, faceM, worldSecs, lightSecs, maxH, 4); // maxSteps=4 forces rc=5 SAFEPOINT_YIELD
                if (rc == 0) {
                    break;
                } else if (rc == 1) {
                    sawRc1 = true;
                    int needWIdx = state[3];
                    if (needWIdx != centerWIdx) throw new AssertionError("Unexpected rc=1 wIdx=" + needWIdx);
                    flatSlabCap = 1;
                    flatSlab = new short[4096];
                    System.arraycopy(mixedFlat, 0, flatSlab, 0, 4096);
                    wIdxToFlat[needWIdx] = 0;
                } else if (rc == 2) {
                    sawRc2 = true;
                    queue = java.util.Arrays.copyOf(queue, queue.length * 2);
                } else if (rc == 3) {
                    sawRc3 = true;
                    lightSlabCap *= 2;
                    lightSlab = java.util.Arrays.copyOf(lightSlab, lightSlabCap * 4096);
                    dirtySlots = java.util.Arrays.copyOf(dirtySlots, lightSlabCap);
                } else if (rc == 4) {
                    sawRc4 = true;
                    // Verify mid-entry dirMask cleared directions 0..4 and preserved exact unfinished +X bit (0x20)
                    int e = queue[state[0]++];
                    int remMask = (e >>> 25) & 63;
                    if (remMask != 0x20) {
                        throw new AssertionError("Expected exact unfinished +X dirMask 0x20 on rc=4 pause, got 0x" + Integer.toHexString(remMask));
                    }
                    int gx = e & 63, gz = (e >>> 6) & 63, gy = (e >>> 12) & 511, fLvl = (e >>> 21) & 15;
                    for (int rem = remMask; rem != 0; rem &= rem - 1) {
                        int d = Integer.numberOfTrailingZeros(rem);
                        int nx = gx + dxD[d], ny = gy + dyD[d], nz = gz + dzD[d];
                        if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxH) continue;
                        int tCidx = (nz >> 4) * 3 + (nx >> 4), tLsy = ny >> 4, tSlot = tCidx * lightSecs + tLsy;
                        int nOff = ((ny & 15) << 8) | ((nz & 15) << 4) | (nx & 15);
                        int tW = tLsy - 1, tWIdx = (tW >= 0 && tW < worldSecs) ? (tCidx * worldSecs + tW) : -1;
                        int tSid = (tWIdx == centerWIdx) ? (mixedFlat[nOff] & 0xFFFF) : 0;
                        int nl = fLvl - (damp[tSid] & 0xFF);
                        if (nl <= 0) continue;
                        int sIdx = slotToSlab[tSlot];
                        if (sIdx < 0) {
                            if (state[2] >= lightSlabCap) {
                                lightSlabCap *= 2;
                                lightSlab = java.util.Arrays.copyOf(lightSlab, lightSlabCap * 4096);
                                dirtySlots = java.util.Arrays.copyOf(dirtySlots, lightSlabCap);
                            }
                            sIdx = state[2]++;
                            slotToSlab[tSlot] = sIdx;
                            dirtySlots[sIdx] = tSlot;
                            secFill[tSlot] = 2;
                        }
                        int cur = lightSlab[(sIdx << 12) + nOff] & 0xFF;
                        if (nl > cur) {
                            lightSlab[(sIdx << 12) + nOff] = (byte) nl;
                            if (nl > 1) {
                                if (state[1] >= queue.length) queue = java.util.Arrays.copyOf(queue, queue.length * 2);
                                queue[state[1]++] = (nx & 63) | ((nz & 63) << 6) | ((ny & 511) << 12) | (nl << 21) | (skipOpp[d] << 25) | (emptyB[tSid] != 0 ? Integer.MIN_VALUE : 0);
                            }
                        }
                    }
                } else if (rc == 5) {
                    sawRc5 = true;
                } else {
                    throw new AssertionError("Unexpected rc from lightBfsDrain: " + rc);
                }
            }
            if (!sawRc1 || !sawRc2 || !sawRc3 || !sawRc4 || !sawRc5) {
                throw new AssertionError("Expected all pause/resume codes rc=1..5 to execute: rc1=" + sawRc1
                        + " rc2=" + sawRc2 + " rc3=" + sawRc3 + " rc4=" + sawRc4 + " rc5=" + sawRc5);
            }

            // Independent pure-Java BFS oracle over the exact same mixed+occluded multi-section grid
            byte[] refGrid = new byte[48 * maxH * 48];
            int[] refQ = new int[65536];
            int rHead = 0, rTail = 0;
            refGrid[(24 * 48 + 24) * 48 + 30] = 10;
            refQ[rTail++] = (30 & 63) | ((24 & 63) << 6) | ((24 & 511) << 12) | (10 << 21);
            while (rHead < rTail) {
                int e = refQ[rHead++];
                int gx = e & 63, gz = (e >>> 6) & 63, gy = (e >>> 12) & 511, fLvl = (e >>> 21) & 15;
                if ((refGrid[(gy * 48 + gz) * 48 + gx] & 0xFF) != fLvl) continue;
                int fCidx = (gz >> 4) * 3 + (gx >> 4), fW = (gy >> 4) - 1;
                int fWIdx = (fW >= 0 && fW < worldSecs) ? (fCidx * worldSecs + fW) : -1;
                int fOff = ((gy & 15) << 8) | ((gz & 15) << 4) | (gx & 15);
                int fSid = (fWIdx == centerWIdx) ? (mixedFlat[fOff] & 0xFFFF) : 0;
                for (int d = 0; d < 6; ++d) {
                    int nx = gx + dxD[d], ny = gy + dyD[d], nz = gz + dzD[d];
                    if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= maxH) continue;
                    int tCidx = (nz >> 4) * 3 + (nx >> 4), tW = (ny >> 4) - 1;
                    int tWIdx = (tW >= 0 && tW < worldSecs) ? (tCidx * worldSecs + tW) : -1;
                    int nOff = ((ny & 15) << 8) | ((nz & 15) << 4) | (nx & 15);
                    int tSid = (tWIdx == centerWIdx) ? (mixedFlat[nOff] & 0xFFFF) : 0;
                    int nl = fLvl - (damp[tSid] & 0xFF);
                    if (nl <= 0) continue;
                    int fMask = emptyB[fSid] != 0 ? 0 : (faceM[fSid] & 0xFFFF);
                    int tMask = emptyB[tSid] != 0 ? 0 : (faceM[tSid] & 0xFFFF);
                    if (((fMask & (1 << (d + 6))) != 0) || ((tMask & (1 << ((d ^ 1) + 6))) != 0)) continue;
                    int refIdx = (ny * 48 + nz) * 48 + nx;
                    if (nl > (refGrid[refIdx] & 0xFF)) {
                        refGrid[refIdx] = (byte) nl;
                        if (nl > 1) {
                            if (rTail >= refQ.length) refQ = java.util.Arrays.copyOf(refQ, refQ.length * 2);
                            refQ[rTail++] = (nx & 63) | ((nz & 63) << 6) | ((ny & 511) << 12) | (nl << 21);
                        }
                    }
                }
            }
            for (int gy = 0; gy < maxH; ++gy) for (int gz = 0; gz < 48; ++gz) for (int gx = 0; gx < 48; ++gx) {
                int cidx = (gz >> 4) * 3 + (gx >> 4), lsy = gy >> 4, slot = cidx * lightSecs + lsy;
                int sIdx = slotToSlab[slot];
                int got = sIdx >= 0 ? (lightSlab[(sIdx << 12) + (((gy & 15) << 8) | ((gz & 15) << 4) | (gx & 15))] & 0xFF) : 0;
                int exp = refGrid[(gy * 48 + gz) * 48 + gx] & 0xFF;
                if (got != exp) {
                    throw new AssertionError("Native vs Java light BFS parity mismatch at (" + gx + "," + gy + "," + gz + "): got=" + got + " exp=" + exp);
                }
            }

            // 4c. Production ParallelChunkLighter.packNibbleLayerSlice (using native packLightNibbles with non-zero offset!)
            var mPackSlice = net.minecraft.world.level.lighting.ParallelChunkLighter.class
                    .getDeclaredMethod("packNibbleLayerSlice", byte[].class, int.class, byte[].class);
            mPackSlice.setAccessible(true);
            byte[] packTmp = new byte[2048];
            byte[] twoSlices = new byte[8192];
            System.arraycopy(lightSlab, 0, twoSlices, 4096, 4096);
            var dlNonUni = (net.minecraft.world.level.chunk.DataLayer) mPackSlice.invoke(null, twoSlices, 4096, packTmp);
            if (dlNonUni == null) throw new AssertionError("packNibbleLayerSlice returned null for non-uniform slice");
            for (int ly = 0; ly < 16; ++ly) for (int lz = 0; lz < 16; ++lz) for (int lx = 0; lx < 16; ++lx) {
                int exp = twoSlices[4096 + ((ly << 8) | (lz << 4) | lx)] & 15;
                if (dlNonUni.get(lx, ly, lz) != exp) {
                    throw new AssertionError("packNibbleLayerSlice mismatch at (" + lx + "," + ly + "," + lz + ")");
                }
            }
            java.util.Arrays.fill(twoSlices, 4096, 8192, (byte) 0);
            if (mPackSlice.invoke(null, twoSlices, 4096, packTmp) != null) {
                throw new AssertionError("packNibbleLayerSlice must return null for uniform-0 slice");
            }
            java.util.Arrays.fill(twoSlices, 4096, 8192, (byte) 7);
            var dlUni7 = (net.minecraft.world.level.chunk.DataLayer) mPackSlice.invoke(null, twoSlices, 4096, packTmp);
            if (dlUni7 == null || dlUni7.get(3, 5, 11) != 7) {
                throw new AssertionError("packNibbleLayerSlice must return uniform-7 DataLayer");
            }
            // Alias & invalid offset rejection on packLightNibbles
            boolean threwPackGuard = false;
            try {
                PillowNativeSimd.packLightNibbles(twoSlices, 4097, packTmp);
            } catch (IllegalArgumentException expected) {
                threwPackGuard = true;
            }
            if (!threwPackGuard) throw new AssertionError("packLightNibbles must reject out-of-bounds srcOff");

            // 4d. Out-of-range slotToSlab defensive fallback
            slotToSlab[centerSlot] = 999;
            state[0] = 0; state[1] = 1;
            queue[0] = (30 & 63) | ((24 & 63) << 6) | ((24 & 511) << 12) | (10 << 21) | (0x3F << 25) | Integer.MIN_VALUE;
            int rcCorrupt = PillowNativeSimd.lightBfsDrain(
                    queue, state, lightSlab, lightSlabCap, slotToSlab, secFill, dirtySlots,
                    colTopSec, secKind, wIdxToFlat, flatSlab, flatSlabCap,
                    damp, emptyB, faceM, worldSecs, lightSecs, maxH, 32768);
            if (rcCorrupt != 4) {
                throw new AssertionError("Expected rc=4 fallback on out-of-range slotToSlab, got " + rcCorrupt);
            }
        }

        // 4e. Biome borders against the vanilla formula
        if (PillowNativeSimd.hasFill264Biomes()) {
            verifyBiomeBorders(r);
        }
        // 4f. Bit-parallel light spreading against the queue version, on random worlds with every kind of block
        if (PillowNativeSimd.hasLightSpreadBits()) {
            verifyLightSpreadBits();
        }

        // 5. Native Beardifier volume parity (all 4 modes + JigsawJunction + groundY>bMaxY + EMPTY non-null ints + aggregate critical budget)
        if (!PillowNativeSimd.hasBeardifierVolume()) {
            throw new AssertionError("Expected PillowNativeSimd.hasBeardifierVolume() == true");
        }
        {
            var fPInts = net.minecraft.world.level.levelgen.Beardifier.class.getDeclaredField("nativePieceInts");
            var fJInts = net.minecraft.world.level.levelgen.Beardifier.class.getDeclaredField("nativeJuncInts");
            fPInts.setAccessible(true); fJInts.setAccessible(true);
            if (fPInts.get(net.minecraft.world.level.levelgen.Beardifier.EMPTY) == null
                    || fJInts.get(net.minecraft.world.level.levelgen.Beardifier.EMPTY) == null) {
                throw new AssertionError("Beardifier.EMPTY nativePieceInts/nativeJuncInts must be initialized non-null");
            }
            var rigids = java.util.List.of(
                    new net.minecraft.world.level.levelgen.Beardifier.Rigid(
                            new net.minecraft.world.level.levelgen.structure.BoundingBox(-4, 12, -4, 6, 22, 6),
                            net.minecraft.world.level.levelgen.structure.TerrainAdjustment.BURY, 0),
                    new net.minecraft.world.level.levelgen.Beardifier.Rigid(
                            new net.minecraft.world.level.levelgen.structure.BoundingBox(2, 10, 2, 10, 20, 10),
                            net.minecraft.world.level.levelgen.structure.TerrainAdjustment.BEARD_THIN, 2),
                    new net.minecraft.world.level.levelgen.Beardifier.Rigid(
                            new net.minecraft.world.level.levelgen.structure.BoundingBox(6, 18, 6, 14, 28, 14),
                            net.minecraft.world.level.levelgen.structure.TerrainAdjustment.BEARD_BOX, 2),
                    new net.minecraft.world.level.levelgen.Beardifier.Rigid(
                            new net.minecraft.world.level.levelgen.structure.BoundingBox(6, 10, 6, 14, 14, 14),
                            net.minecraft.world.level.levelgen.structure.TerrainAdjustment.BEARD_BOX, 12),
                    new net.minecraft.world.level.levelgen.Beardifier.Rigid(
                            new net.minecraft.world.level.levelgen.structure.BoundingBox(4, 8, 4, 12, 24, 12),
                            net.minecraft.world.level.levelgen.structure.TerrainAdjustment.ENCAPSULATE, 6));
            var juncs = java.util.List.of(
                    new net.minecraft.world.level.levelgen.structure.pools.JigsawJunction(
                            8, 16, 8, 0, net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool.Projection.RIGID),
                    new net.minecraft.world.level.levelgen.structure.pools.JigsawJunction(
                            4, 22, 12, 0, net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool.Projection.RIGID));
            var affected = new net.minecraft.world.level.levelgen.structure.BoundingBox(-16, -4, -16, 28, 40, 28);
            var beard = new net.minecraft.world.level.levelgen.Beardifier(rigids, juncs, affected);
            var mSampleUnchecked = net.minecraft.world.level.levelgen.Beardifier.class.getDeclaredMethod("sampleValueUnchecked", int.class, int.class, int.class);
            mSampleUnchecked.setAccessible(true);
            var vol = new DensityVolume(5, 10, 5, 0, 4, 0, 4, 4, 4);
            var buf = DensityBuffer.createUnpooled(vol.size());
            beard.sampleVolume(null, buf, vol);
            for (int ix = 0; ix < vol.sizeX(); ++ix) {
                for (int iz = 0; iz < vol.sizeZ(); ++iz) {
                    for (int iy = 0; iy < vol.sizeY(); ++iy) {
                        int idx = vol.indexUnchecked(ix, iy, iz);
                        float expected = (Float) mSampleUnchecked.invoke(beard, vol.blockX(ix), vol.blockY(iy), vol.blockZ(iz));
                        float actual = buf.get(idx);
                        if (Float.floatToRawIntBits(actual) != Float.floatToRawIntBits(expected)) {
                            throw new AssertionError("Beardifier.sampleVolume 0-ULP mismatch at (" + ix + "," + iy + "," + iz
                                    + "): got=" + actual + " exp=" + expected);
                        }
                    }
                }
            }
            var fKernel = net.minecraft.world.level.levelgen.Beardifier.class.getDeclaredField("BEARD_KERNEL");
            var fThin = net.minecraft.world.level.levelgen.Beardifier.class.getDeclaredField("BEARD_CONTRIB_THIN_08");
            var fJunc = net.minecraft.world.level.levelgen.Beardifier.class.getDeclaredField("BEARD_CONTRIB_JUNC_04");
            fKernel.setAccessible(true); fThin.setAccessible(true); fJunc.setAccessible(true);
            float[] kArr = (float[]) fKernel.get(null);
            float[] tArr = (float[]) fThin.get(null);
            float[] jArr = (float[]) fJunc.get(null);
            int[] pInts = (int[]) fPInts.get(beard);
            int[] jInts = (int[]) fJInts.get(beard);
            float[] outTrue = new float[vol.size()];
            float[] outFalse = new float[vol.size()];
            PillowNativeSimd.beardifierVolume(outTrue, 0, 4, 0, 4, 4, 4, 5, 10, 5, true, pInts, 5, jInts, 2, kArr, tArr, jArr);
            PillowNativeSimd.beardifierVolume(outFalse, 0, 4, 0, 4, 4, 4, 5, 10, 5, false, pInts, 5, jInts, 2, kArr, tArr, jArr);
            for (int ix = 0; ix < 5; ++ix) {
                for (int iz = 0; iz < 5; ++iz) {
                    for (int iy = 0; iy < 10; ++iy) {
                        int idxT = (ix * 5 + iz) * 10 + iy;
                        int idxF = (iz * 5 + ix) * 10 + iy;
                        float exp = (Float) mSampleUnchecked.invoke(beard, ix * 4, 4 + iy * 4, iz * 4);
                        if (Float.floatToRawIntBits(outTrue[idxT]) != Float.floatToRawIntBits(exp)
                                || Float.floatToRawIntBits(outFalse[idxF]) != Float.floatToRawIntBits(exp)) {
                            throw new AssertionError("Native beardifierVolume 0-ULP mismatch at (" + ix + "," + iy + "," + iz
                                    + "): true=" + outTrue[idxT] + " false=" + outFalse[idxF] + " exp=" + exp);
                        }
                    }
                }
            }
            // Aggregate critical work budget rejection: 4096 * 300 = 1,228,800 > MAX_CRITICAL_BEARDIFIER_WORK (1,048,576)
            boolean threwBeardBudget = false;
            try {
                PillowNativeSimd.beardifierVolume(new float[4096], 0, 0, 0, 1, 1, 1, 16, 16, 16, true,
                        new int[300 * 8], 300, new int[0], 0, kArr, tArr, jArr);
            } catch (IllegalArgumentException expected) {
                threwBeardBudget = true;
            }
            if (!threwBeardBudget) {
                throw new AssertionError("beardifierVolume must reject aggregate work exceeding MAX_CRITICAL_BEARDIFIER_WORK");
            }
        }

        // 6. Native Climate 5D depth-65 guard & aggregate work budget guard
        if (!PillowNativeSimd.hasClimateCols5d()) {
            throw new AssertionError("Expected PillowNativeSimd.hasClimateCols5d() == true");
        }
        {
            // Synthetic depth-65 linear chain (descending through final/only child at every level) must return false
            int chainLen = 66; // root(0) -> 1 -> 2 -> ... -> 65 (leaf at depth 65 > 64)
            int[] cBounds = new int[chainLen * 12];
            long[] cOff = new long[chainLen];
            int[] cStart = new int[chainLen];
            int[] cEnd = new int[chainLen];
            for (int i = 0; i < chainLen; ++i) {
                int b = i * 12;
                cBounds[b] = 0; cBounds[b + 1] = 0;
                for (int d = 1; d < 6; ++d) { cBounds[b + d * 2] = 0; cBounds[b + d * 2 + 1] = 0; }
                cStart[i] = (i + 1 < chainLen) ? (i + 1) : -1;
                cEnd[i] = (i + 1 < chainLen) ? (i + 2) : -1;
            }
            long[] z1 = new long[]{0L};
            boolean okDeep = PillowNativeSimd.climatePrepareCols5d(
                    cBounds, cOff, cStart, cEnd, chainLen, 0, 10000, 0, new int[0], 0,
                    z1, z1, z1, z1, z1, 1,
                    new int[1], new long[1], new byte[1], new int[1], new long[1], new byte[1],
                    new long[0], new int[]{-1, -1});
            if (okDeep) {
                throw new AssertionError("climatePrepareCols5d must return false when tree depth exceeds 64 (final-child chain)");
            }
            // Aggregate work budget rejection: 512 * 10000 = 5,120,000 > MAX_CRITICAL_CLIMATE_WORK (4,194,304)
            boolean threwClimBudget = false;
            try {
                PillowNativeSimd.climatePrepareCols5d(
                        new int[10000 * 12], new long[10000], new int[10000], new int[10000], 10000,
                        0, 10000, 0, new int[0], 0,
                        new long[512], new long[512], new long[512], new long[512], new long[512], 512,
                        new int[512], new long[512], new byte[512], new int[512], new long[512], new byte[512],
                        new long[0], new int[]{-1, -1});
            } catch (IllegalArgumentException expected) {
                threwClimBudget = true;
            }
            if (!threwClimBudget) {
                throw new AssertionError("climatePrepareCols5d must reject aggregate work exceeding MAX_CRITICAL_CLIMATE_WORK");
            }
        }
    }

    private static void verifyWave14JavaParity(SplittableRandom r) throws Exception {
        // A. FlatBlockStateIndex.emptyShapeByteTable() consistency & dynamic registration mirror
        boolean[] eb = net.minecraft.world.level.chunk.FlatBlockStateIndex.emptyShapeTable();
        byte[] eby = net.minecraft.world.level.chunk.FlatBlockStateIndex.emptyShapeByteTable();
        if (eb.length != eby.length) {
            throw new AssertionError("emptyShapeByteTable length mismatch: " + eby.length + " vs " + eb.length);
        }
        int checkedNonZero = 0;
        for (int i = 0; i < eb.length; ++i) {
            byte exp = eb[i] ? (byte) 1 : (byte) 0;
            if (eby[i] != exp) {
                throw new AssertionError("emptyShapeByteTable mismatch at id=" + i + ": got=" + eby[i] + " exp=" + exp);
            }
            if (exp != 0) checkedNonZero++;
        }
        // Trigger registration of an empty-shape block (AIR) and a shape-occluding block (OAK_SLAB)
        int airId = net.minecraft.world.level.chunk.FlatBlockStateIndex.idOf(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        int slabId = net.minecraft.world.level.chunk.FlatBlockStateIndex.idOf(net.minecraft.world.level.block.Blocks.OAK_SLAB.defaultBlockState());
        if (airId >= 0 && (eby[airId] != 1 || !eb[airId])) {
            throw new AssertionError("AIR must have emptyShapeByteTable == 1 after idOf registration");
        }
        if (slabId >= 0 && (eby[slabId] != 0 || eb[slabId])) {
            throw new AssertionError("OAK_SLAB must have emptyShapeByteTable == 0 after idOf registration");
        }

        // B. Production Climate.RTree 5D column prep + resolver parity (ties, exception leaves, nonzero offset, hints, failed-batch recovery)
        {
            var pt0 = net.minecraft.world.level.biome.Climate.parameters(0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F);
            var pt0TieA = net.minecraft.world.level.biome.Climate.parameters(0.2F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F);
            var pt0TieB = net.minecraft.world.level.biome.Climate.parameters(0.0F, 0.2F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F);
            var pt0Off = net.minecraft.world.level.biome.Climate.parameters(0.5F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.15F);
            var pt1 = net.minecraft.world.level.biome.Climate.parameters(0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F);
            var pt1B = net.minecraft.world.level.biome.Climate.parameters(-0.5F, 0.2F, -0.3F, 0.1F, 1.0F, -0.2F, 0.0F);
            var ptExc = new net.minecraft.world.level.biome.Climate.ParameterPoint(
                    net.minecraft.world.level.biome.Climate.Parameter.point(0.0F),
                    net.minecraft.world.level.biome.Climate.Parameter.point(0.0F),
                    net.minecraft.world.level.biome.Climate.Parameter.point(0.0F),
                    net.minecraft.world.level.biome.Climate.Parameter.point(0.0F),
                    net.minecraft.world.level.biome.Climate.Parameter.span(0.3F, 0.7F),
                    net.minecraft.world.level.biome.Climate.Parameter.point(0.0F),
                    0L);
            var list = new java.util.ArrayList<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, String>>();
            list.add(com.mojang.datafixers.util.Pair.of(pt0, "g0_a"));
            list.add(com.mojang.datafixers.util.Pair.of(pt0TieA, "g0_tie_a"));
            list.add(com.mojang.datafixers.util.Pair.of(pt0TieB, "g0_tie_b"));
            list.add(com.mojang.datafixers.util.Pair.of(pt0Off, "g0_off"));
            list.add(com.mojang.datafixers.util.Pair.of(pt1, "g1_a"));
            list.add(com.mojang.datafixers.util.Pair.of(pt1B, "g1_b"));
            list.add(com.mojang.datafixers.util.Pair.of(ptExc, "exc_mid"));
            // Populate >=32 leaves (>8 per depth group) so findDepthGroups() activates and builds a multi-level RTree
            for (int k = 0; k < 16; ++k) {
                float u = -1.0F + k * 0.05F;
                list.add(com.mojang.datafixers.util.Pair.of(
                        net.minecraft.world.level.biome.Climate.parameters(u, 0.8F, -0.8F, 0.8F, 0.0F, 0.8F, 0.0F), "g0_pad_" + k));
                list.add(com.mojang.datafixers.util.Pair.of(
                        net.minecraft.world.level.biome.Climate.parameters(u, -0.8F, 0.8F, -0.8F, 1.0F, -0.8F, 0.0F), "g1_pad_" + k));
            }
            var tree = new net.minecraft.world.level.biome.Climate.ParameterList<>(list);
            if (!tree.hasColumnDepthGroups() || tree.depthGroupExceptionCount() != 1) {
                throw new AssertionError("Expected 2 depth groups + 1 exception leaf in production Climate.ParameterList");
            }
            // 6 columns: [0]=exact g0_a, [1]=(0.2F,0.2F) exact orthogonal tie between g0_tie_a & g0_tie_b on both 26.4 & 26.3,
            //            [2]=near g0_off (tests offSq>0), [3]=exact g1_b, [4]=repeat g1_b (tests hint reuse), [5]=exc_mid winner at depth 0.5F
            long[] t0 = new long[]{0L, 2000L, 5000L, -5000L, -5000L, 0L};
            long[] t1 = new long[]{0L, 2000L, 0L, 2000L, 2000L, 0L};
            long[] t2 = new long[]{0L, 0L, 0L, -3000L, -3000L, 0L};
            long[] t3 = new long[]{0L, 0L, 0L, 1000L, 1000L, 0L};
            long[] t5 = new long[]{0L, 0L, 0L, -2000L, -2000L, 0L};
            int cols = t0.length;
            int[] jG0N = new int[cols], jG1N = new int[cols];
            long[] jG0D = new long[cols], jG1D = new long[cols], jExcD = new long[cols];
            boolean[] jG0T = new boolean[cols], jG1T = new boolean[cols];
            int[] jHints = new int[]{-1, -1};
            for (int c = 0; c < cols; ++c) {
                tree.prepareColumn5D(c, t0[c], t1[c], t2[c], t3[c], t5[c],
                        jG0N, jG0D, jG0T, jG1N, jG1D, jG1T, jExcD, jHints);
            }
            if (!jG0T[1] && !jG1T[1]) {
                throw new AssertionError("Expected tie flag on column 1 (orthogonal tie between g0_tie_a and g0_tie_b)");
            }
            if (jHints[0] < 0 || jHints[1] < 0) {
                throw new AssertionError("Expected Java prepareColumn5D to populate both group hints");
            }
            // Unconditional Java-prepared lookupPreparedColumn parity (runs even when -Dpillowmc.nativeSimd=false)
            int[] jShHint = new int[]{-1};
            for (int c = 0; c < cols; ++c) {
                for (long depth : new long[]{0L, 5000L, 10000L}) {
                    String resolved = tree.lookupPreparedColumn(c, depth, jG0N, jG0D, jG0T, jG1N, jG1D, jG1T, jExcD, jShHint);
                    String exact = tree.findValueRaw(t0[c], t1[c], t2[c], t3[c], depth, t5[c]);
                    if (resolved != null && !resolved.equals(exact)) {
                        throw new AssertionError("Java lookupPreparedColumn mismatch col=" + c + " depth=" + depth + ": got=" + resolved + " exp=" + exact);
                    }
                    if (c == 1 && depth == 0L && resolved != null) {
                        throw new AssertionError("Expected null (fallback to findValueRaw) on tied column 1 at depth 0 (Java)");
                    }
                    if (c == 5 && depth == 5000L && !"exc_mid".equals(resolved)) {
                        throw new AssertionError("Expected exc_mid exception leaf to win at col=5 depth=5000 (Java), got=" + resolved);
                    }
                }
            }
            if (PillowNativeSimd.hasClimateCols5d()) {
                int[] nG0N = new int[cols], nG1N = new int[cols];
                long[] nG0D = new long[cols], nG1D = new long[cols], nExcD = new long[cols];
                boolean[] nG0T = new boolean[cols], nG1T = new boolean[cols];
                byte[] nG0TB = new byte[cols], nG1TB = new byte[cols];
                int[] nHints = new int[]{-1, -1};
                boolean ok = tree.prepareColumns5DNative(t0, t1, t2, t3, t5, cols,
                        nG0N, nG0D, nG0T, nG0TB, nG1N, nG1D, nG1T, nG1TB, nExcD, nHints);
                if (!ok) throw new AssertionError("prepareColumns5DNative returned false on valid production RTree");
                for (int c = 0; c < cols; ++c) {
                    if (nG0D[c] != jG0D[c] || nG0T[c] != jG0T[c] || nG1D[c] != jG1D[c] || nG1T[c] != jG1T[c] || nExcD[c] != jExcD[c]) {
                        throw new AssertionError("Production Climate 5D native vs Java mismatch at col=" + c);
                    }
                    if (!nG0T[c] && nG0N[c] != jG0N[c]) throw new AssertionError("g0Node mismatch at untied col=" + c);
                    if (!nG1T[c] && nG1N[c] != jG1N[c]) throw new AssertionError("g1Node mismatch at untied col=" + c);
                }
                if (nHints[0] != jHints[0] || nHints[1] != jHints[1]) {
                    throw new AssertionError("Climate 5D hint parity mismatch");
                }
                // Verify lookupPreparedColumn across depths (0, 5000, 10000) matches findValueRaw (and returns null on ties)
                int[] shHint = new int[]{-1};
                for (int c = 0; c < cols; ++c) {
                    for (long depth : new long[]{0L, 5000L, 10000L}) {
                        String resolved = tree.lookupPreparedColumn(c, depth, nG0N, nG0D, nG0T, nG1N, nG1D, nG1T, nExcD, shHint);
                        String exact = tree.findValueRaw(t0[c], t1[c], t2[c], t3[c], depth, t5[c]);
                        if (resolved != null && !resolved.equals(exact)) {
                            throw new AssertionError("lookupPreparedColumn mismatch col=" + c + " depth=" + depth + ": got=" + resolved + " exp=" + exact);
                        }
                        if (c == 1 && depth == 0L && resolved != null) {
                            throw new AssertionError("Expected null (fallback to findValueRaw) on tied column 1 at depth 0");
                        }
                        if (c == 5 && depth == 5000L && !"exc_mid".equals(resolved)) {
                            throw new AssertionError("Expected exc_mid exception leaf to win at col=5 depth=5000, got=" + resolved);
                        }
                    }
                }
                // Verify failed-batch recovery resets g0Node and prevGroupHints to -1 when one column exceeds safe bound
                long[] badT0 = t0.clone();
                badT0[3] = 500_000_001L;
                boolean okBad = tree.prepareColumns5DNative(badT0, t1, t2, t3, t5, cols,
                        nG0N, nG0D, nG0T, nG0TB, nG1N, nG1D, nG1T, nG1TB, nExcD, nHints);
                if (okBad || nHints[0] != -1 || nHints[1] != -1) {
                    throw new AssertionError("Expected failed batch to return false and reset prevGroupHints to -1");
                }
                for (int c = 0; c < cols; ++c) {
                    if (nG0N[c] != -1) throw new AssertionError("Expected failed batch to reset g0Node[" + c + "] to -1");
                }
            }
        }

        // C. 26.4 CarvingMask.Column.hasCarvedInRange (exact boundaries & multi-word crossings) + ChunkTerrainBuilder.fillSurfaceBandUncarved presence
        boolean is264;
        try {
            Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.PolymorphicUpscaler");
            is264 = true;
        } catch (ClassNotFoundException ignored) {
            is264 = false;
        }
        if (is264) {
            var cmCls = net.minecraft.world.level.chunk.CarvingMask.class;
            var cm = new net.minecraft.world.level.chunk.CarvingMask(-64, 319);
            // Carve across word boundaries: Y=-64 (bit 0), Y=-1 (bit 63), Y=0 (bit 64), Y=64 (bit 128), Y=319 (bit 383)
            int[] carvedYs = new int[]{-64, -30, 0, 64, 319};
            for (int cy : carvedYs) cm.carve(3, cy, 5);
            var mGetCol = cmCls.getMethod("getColumnIfCarved", int.class, int.class);
            if (mGetCol.invoke(cm, 4, 5) != null) {
                throw new AssertionError("Uncarved column (4,5) must return null");
            }
            Object col = mGetCol.invoke(cm, 3, 5);
            var mRange = col.getClass().getMethod("hasCarvedInRange", int.class, int.class);
            // Exact inclusive boundary checks & gaps between carved bits
            if (!(Boolean) mRange.invoke(col, -64, -64)) throw new AssertionError("Exact minY=-64 must be true");
            if (!(Boolean) mRange.invoke(col, 319, 319)) throw new AssertionError("Exact maxY=319 must be true");
            if ((Boolean) mRange.invoke(col, -63, -31)) throw new AssertionError("Gap (-63..-31) must be false");
            if (!(Boolean) mRange.invoke(col, -31, -30)) throw new AssertionError("Upper edge -30 must be true");
            if (!(Boolean) mRange.invoke(col, -30, -29)) throw new AssertionError("Lower edge -30 must be true");
            if ((Boolean) mRange.invoke(col, -29, -1)) throw new AssertionError("Gap (-29..-1) before word boundary must be false");
            if (!(Boolean) mRange.invoke(col, -1, 0)) throw new AssertionError("Word-boundary crossing (-1..0) must be true");
            if ((Boolean) mRange.invoke(col, 1, 63)) throw new AssertionError("Gap (1..63) inside word 1 must be false");
            if (!(Boolean) mRange.invoke(col, 63, 64)) throw new AssertionError("Word-boundary crossing (63..64) must be true");
            if ((Boolean) mRange.invoke(col, 65, 318)) throw new AssertionError("Multi-word empty span (65..318) must be false");
            if ((Boolean) mRange.invoke(col, 50, 40)) throw new AssertionError("Inverted range (50..40) must be false");
            // Verify ChunkTerrainBuilder.fillSurfaceBandUncarved exists on 26.4
            boolean foundUncarvedMethod = false;
            Class<?> ctbCls = Class.forName("net.minecraft.world.level.levelgen.ChunkTerrainBuilder");
            for (var m : ctbCls.getDeclaredMethods()) {
                if ("fillSurfaceBandUncarved".equals(m.getName())) {
                    foundUncarvedMethod = true;
                    break;
                }
            }
            if (!foundUncarvedMethod) {
                throw new AssertionError("Expected ChunkTerrainBuilder.fillSurfaceBandUncarved on 26.4");
            }
        }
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

    /** Runs both versions on the same random light sources and blocks, and requires identical light everywhere. */
    private static long lcg(long s, long add) {
        return s * (s * 6364136223846793005L + 1442695040888963407L) + add;
    }

    /** The biome border kernel against vanilla's per-block distance formula, palette order and storage layout. */
    private static void verifyBiomeBorders(SplittableRandom r) {
        // Checkerboards in which two corners are exactly equally far from a block and only double rounding decides.
        long[][] ties = {
            {1330825182042752987L, -870, 13, -507}, {5410552569217310272L, -603, 5, -753}, {-1567416800244174901L, -177, 13, -378},
            {2292041377628088560L, -729, 13, 51}, {-5143871934193433961L, 574, 6, 109}, {-6476462431596716961L, 605, 5, 780}
        };
        int[] cells = new int[216], order = new int[64], size = new int[1];
        long[] words = new long[410];
        double[][] jitter = new double[216][3];
        for (int n = 0; n < 1500; n++) {
            boolean tie = n < ties.length;
            long seed = tie ? ties[n][0] : r.nextLong();
            int sx = tie ? (int) ties[n][1] : r.nextInt(-1875000, 1875000), sz = tie ? (int) ties[n][3] : r.nextInt(-1875000, 1875000);
            int sy = tie ? (int) ties[n][2] : r.nextInt(-8, 32);
            int kinds = tie ? 2 : 2 + r.nextInt(n % 5 == 0 ? 20 : 3), base = tie ? 0 : r.nextInt(40), pattern = r.nextInt(3);
            for (int i = 0; i < 216; i++) {
                int x = i / 36, z = i / 6 % 6, y = i % 6;
                cells[i] = base + (tie ? x + z + y & 1 : pattern == 0 ? r.nextInt(kinds) : pattern == 1 ? (x + 2 * z) / 6 % kinds : (x + y) / 5);
                long s = seed;
                for (int k : new int[]{sx * 4 - 1 + x, sy * 4 - 1 + y, sz * 4 - 1 + z, sx * 4 - 1 + x, sy * 4 - 1 + y, sz * 4 - 1 + z}) s = lcg(s, k);
                for (int a = 0; a < 3; a++, s = lcg(s, seed)) jitter[i][a] = ((double) (s >> 24 & 1023) / 1024.0 - 0.5) * 0.9;
            }
            int[] want = new int[4096], pal = new int[64], ids = new int[64];
            java.util.Arrays.fill(pal, -1);
            int first = cells[43], count = 1;
            pal[first] = 0;
            ids[0] = first;
            // Vanilla visits interpolation cells x, z, y and inside each one blocks x, z, y.
            for (int cell = 0; cell < 125; cell++) {
                int qx = cell / 25, qz = cell / 5 % 5, qy = cell % 5;
                for (int b = 0; b < 64; b++) {
                    int x = qx * 4 - 2 + b / 16, z = qz * 4 - 2 + b / 4 % 4, y = qy * 4 - 2 + b % 4;
                    if (((x | y | z) & ~15) != 0) continue;
                    double best = Double.POSITIVE_INFINITY;
                    int winner = 0;
                    for (int c = 0; c < 8; c++) {
                        double[] j = jitter[((qx + (c >> 2)) * 6 + qz + (c & 1)) * 6 + qy + (c >> 1 & 1)];
                        double dx = b / 16 / 4.0 - (c >> 2) + j[0], dy = b % 4 / 4.0 - (c >> 1 & 1) + j[1], dz = b / 4 % 4 / 4.0 - (c & 1) + j[2];
                        double d = dx * dx + dy * dy + dz * dz;
                        if (best > d) {
                            best = d;
                            winner = cells[((qx + (c >> 2)) * 6 + qz + (c & 1)) * 6 + qy + (c >> 1 & 1)];
                        }
                    }
                    if (pal[winner] < 0) {
                        ids[count] = winner;
                        pal[winner] = count++;
                    }
                    want[y << 8 | z << 4 | x] = pal[winner];
                }
            }
            int bits = Math.max(1, 32 - Integer.numberOfLeadingZeros(count - 1)), perWord = 64 / bits;
            int got = PillowNativeSimd.fill264Biomes(cells, sx * 4 - 1, sy * 4 - 1, sz * 4 - 1, sx * 16, sy * 16, sz * 16,
                    seed, bits, first, order, size, words);
            if (got != (4096 + perWord - 1) / perWord || size[0] != count) throw new AssertionError("Biome border size in round " + n);
            for (int i = 0; i < count; i++) if (order[i] != ids[i]) throw new AssertionError("Biome palette order in round " + n);
            for (int i = 0; i < 4096; i++) {
                if ((words[i / perWord] >>> i % perWord * bits & (1L << bits) - 1) != want[i]) throw new AssertionError("Biome border block " + i + " in round " + n);
            }
        }
    }

    private static void verifyLightSpreadBits() {
        java.util.Random random = new java.util.Random(20261222L);
        int worldSecs = 4, lightSecs = 6, maxH = lightSecs << 4, lTotal = 9 * lightSecs, wTotal = 9 * worldSecs;
        // 0 air, 1 stone, 2 leaves, 3 costs three levels, 4 slab, 5 full west face, 6 partial east face, 7 partial west face
        byte[] damp = new byte[65_536], empty = new byte[65_536], cls = new byte[65_536 + 3];
        short[] faces = new short[65_536];
        java.util.Arrays.fill(cls, (byte) 128);
        int[] costs = {1, 15, 1, 3, 1, 1, 1, 1}, masks = {0, 0, 0, 0, 0x7D, (1 << 4) | (1 << 10), 1 << 5, 1 << 4};
        for (int i = 0; i < 8; ++i) {
            damp[i] = (byte) costs[i];
            empty[i] = (byte) (masks[i] == 0 ? 1 : 0);
            faces[i] = (short) masks[i];
            cls[i] = (byte) ((costs[i] == 1 ? 1 : costs[i] < 15 ? 2 : 0) | (masks[i] == 0 ? 0 : 4));
        }
        int compared = 0, fellBack = 0;
        for (int round = 0; round < 400; ++round) {
            boolean sky = round % 3 != 0;
            // Facing pairs of partial shapes need the exact comparison, which both versions leave to the caller.
            int[] kinds = round % 8 == 7 ? new int[] {0, 1, 2, 3, 4, 5, 6, 7} : round % 2 == 0 ? new int[] {0, 1, 2, 3, 5} : new int[] {0, 1, 2, 3, 6};
            int solid = 5 + random.nextInt(60);
            byte[] kind = new byte[wTotal];
            short[] flat = new short[wTotal * 4096];
            int[] flatIndex = new int[wTotal];
            for (int w = 0; w < wTotal; ++w) {
                int pick = random.nextInt(10);
                kind[w] = (byte) (pick == 0 ? 0 : pick == 1 ? 1 : 3);
                flatIndex[w] = kind[w] == 3 ? w : -1; // only mixed sections have a block table, as in the server
                for (int i = 0; i < 4096; ++i) {
                    flat[(w << 12) + i] = (short) (random.nextInt(100) < solid ? 1 : random.nextInt(4) == 0 ? kinds[random.nextInt(kinds.length)] : 0);
                }
                // Slabs next to each other are always left to the caller, so give each section only one.
                flat[(w << 12) + 0x777 + random.nextInt(2)] = 4;
            }
            int[] tops = new int[9];
            for (int c = 0; c < 9; ++c) tops[c] = 3 + random.nextInt(4);
            tops[4] = lightSecs;
            int[] open = null;
            if (sky) {
                open = new int[9 * 256];
                for (int i = 0; i < open.length; ++i) {
                    open[i] = (i >> 8) == 4 ? Integer.MAX_VALUE : random.nextInt(20) == 0 ? Integer.MIN_VALUE : 30 + random.nextInt(50);
                }
            }
            int sources = 1 + random.nextInt(round % 5 == 0 ? 600 : 40);
            int[][] at = new int[2][];
            byte[][] slabs = new byte[2][], fills = new byte[2][];
            boolean usable = true;
            for (int version = 0; version < 2 && usable; ++version) {
                java.util.Random placed = new java.util.Random(round);
                int cap = version == 0 ? 256 : 24;
                int[] slotToSlab = new int[lTotal], dirty = new int[cap], queue = new int[1 << 21], state = {0, 0, 0, -1};
                java.util.Arrays.fill(slotToSlab, -1);
                byte[] fill = new byte[lTotal], slab = new byte[cap << 12];
                if (sky && round % 4 == 1) fill[4 * lightSecs + 5] = 1; // a fully lit section
                for (int i = 0; i < sources; ++i) {
                    int x = placed.nextInt(16), z = placed.nextInt(16), y = placed.nextInt(sky ? 80 : maxH);
                    int level = sky ? 15 : 1 + placed.nextInt(15);
                    int slot = 4 * lightSecs + (y >> 4), w = 4 * worldSecs + (y >> 4) - 1, off = ((y & 15) << 8) | (z << 4) | x;
                    if (slotToSlab[slot] < 0) {
                        slotToSlab[slot] = state[2];
                        dirty[state[2]++] = slot;
                        fill[slot] = 2;
                    }
                    int cell = (slotToSlab[slot] << 12) + off;
                    if (slab[cell] >= level) continue;
                    slab[cell] = (byte) level;
                    boolean inWorld = y >= 16 && y < 16 + (worldSecs << 4) && kind[w] == 3;
                    boolean plain = !inWorld || empty[flat[(w << 12) + off]] != 0;
                    if (level > 1) queue[state[1]++] = (16 + x) | ((16 + z) << 6) | (y << 12) | (level << 21) | (63 << 25) | (plain ? Integer.MIN_VALUE : 0);
                }
                int seeded = state[1];
                int rc = 0;
                if (version == 0) {
                    while (state[0] < state[1] && (rc = PillowNativeSimd.lightBfsDrain(queue, state, slab, cap, slotToSlab, fill, dirty,
                            tops, kind, flatIndex, flat, wTotal, damp, empty, faces, worldSecs, lightSecs, maxH, 32_768, open)) == 5) {}
                    if (rc != 0) usable = false; // the queue version met a pair of partial shapes
                } else if (seeded > 0) {
                    int[] placedAt = slotToSlab.clone(), dirtyBefore = dirty.clone(), counters = state.clone();
                    byte[] fillBefore = fill.clone(), slabBefore = slab.clone();
                    long[] work = new long[8192];
                    int[] known = new int[wTotal];
                    java.util.Arrays.fill(known, -1);
                    var seg = (java.util.function.Function<Object, java.lang.foreign.MemorySegment>) array -> switch (array) {
                        case int[] v -> java.lang.foreign.MemorySegment.ofArray(v);
                        case byte[] v -> java.lang.foreign.MemorySegment.ofArray(v);
                        case short[] v -> java.lang.foreign.MemorySegment.ofArray(v);
                        case long[] v -> java.lang.foreign.MemorySegment.ofArray(v);
                        default -> throw new AssertionError();
                    };
                    while (true) {
                        rc = PillowNativeSimd.lightSpreadBitsSegments(queue, seg.apply(queue), state, seg.apply(state), slab, seg.apply(slab), cap,
                                slotToSlab, seg.apply(slotToSlab), fill, seg.apply(fill), dirty, seg.apply(dirty), tops, seg.apply(tops),
                                kind, seg.apply(kind), known, seg.apply(known), flat, seg.apply(flat), wTotal, damp, seg.apply(damp),
                                cls, seg.apply(cls), faces, seg.apply(faces), worldSecs, lightSecs, maxH,
                                open, open == null ? java.lang.foreign.MemorySegment.NULL : seg.apply(open), work, seg.apply(work));
                        if (rc == 1) known[state[3]] = state[3];
                        else if (rc == 3) { cap *= 2; slab = java.util.Arrays.copyOf(slab, cap << 12); dirty = java.util.Arrays.copyOf(dirty, cap); }
                        else if (rc == 6) work = java.util.Arrays.copyOf(work, state[3]);
                        else break;
                    }
                    if (rc == 4) {
                        ++fellBack;
                        usable = false;
                        if (!java.util.Arrays.equals(slotToSlab, placedAt) || !java.util.Arrays.equals(fill, fillBefore)
                                || java.util.Arrays.mismatch(slab, 0, slabBefore.length, slabBefore, 0, slabBefore.length) >= 0
                                || java.util.Arrays.mismatch(dirty, 0, dirtyBefore.length, dirtyBefore, 0, dirtyBefore.length) >= 0
                                || java.util.Arrays.mismatch(state, 0, 3, counters, 0, 3) >= 0) {
                            throw new AssertionError("lightSpreadBits changed something before giving up: round=" + round);
                        }
                    }
                    else if (rc != 0) throw new AssertionError("lightSpreadBits returned " + rc);
                }
                at[version] = slotToSlab; slabs[version] = slab; fills[version] = fill;
            }
            if (!usable) continue;
            ++compared;
            for (int slot = 0; slot < lTotal; ++slot) {
                if ((at[0][slot] < 0) != (at[1][slot] < 0) || fills[0][slot] != fills[1][slot]) {
                    throw new AssertionError("lightSpreadBits touched different sections: round=" + round + " slot=" + slot);
                }
                if (at[0][slot] >= 0 && java.util.Arrays.mismatch(slabs[0], at[0][slot] << 12, (at[0][slot] + 1) << 12,
                        slabs[1], at[1][slot] << 12, (at[1][slot] + 1) << 12) >= 0) {
                    throw new AssertionError("lightSpreadBits light differs: round=" + round + " slot=" + slot);
                }
            }
        }
        System.out.println("Light spreading: " + compared + " random worlds identical, " + fellBack + " left to the queue version");
        if (compared < 80) throw new AssertionError("Too few light spreading comparisons: " + compared);
    }
}
