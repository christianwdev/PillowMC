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
