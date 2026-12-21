package dev.pillowmc.test;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import com.mojang.serialization.MapCodec;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Interval;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.FlatBlockStateIndex;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/**
 * Differential parity verifier for Milestone 17 worldgen 1T CPU & allocation breakthroughs:
 * 1. InterpolatedFunction interleaved 4x8x4 fillCellRaw exact IEEE-754 float-bit parity vs scalar math.
 * 2. SmearedPerlinNoise masked precomputed SIMD run path bit-exact parity vs full volume sampling.
 * 3. PalettedContainer direct scratch -> PackedRows compaction from flatIds (4-bit, 5-bit, high-entropy).
 */
public final class VerifyWorldgenCpuBreakthroughs {

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        MessageDigest md = MessageDigest.getInstance("SHA-256");

        verifyInterpolated4x8x4(md);
        verifySmearedMaskedRuns(md);
        verifyDirectFlatPackedRows(md);
        verifyWave20Hardening();

        System.out.println("WORLDGEN_CPU_OK " + HexFormat.of().formatHex(md.digest()));
    }

    @SuppressWarnings("deprecation")
    private static void verifyInterpolated4x8x4(MessageDigest md) throws Exception {
        PerlinNoise noise = new PerlinNoise(new LegacyRandomSource(17001L));
        DensitySampler inner = new DensitySampler() {
            @Override
            public void sampleVolume(SamplerContext context, DensityBuffer outputBuffer, DensityVolume volume) {
                DensitySampler.sampleVolumeNaive(context, outputBuffer, volume, this);
            }

            @Override
            public float sampleValue(SamplerContext context, int bx, int by, int bz) {
                return noise.get(bx * 0.017, by * 0.023, bz * 0.019);
            }
        };
        DensityFunction innerFn = new DensityFunction() {
            @Override public DensitySampler compileSampler(CompileContext context) { return inner; }
            @Override public DensityFunction rewriteChildren(DfRewriteRule rule) { return this; }
            @Override public Interval range() { return Interval.of(-2.0F, 2.0F); }
            @Override public int domainAxes() { return 7; }
            @Override public MapCodec<? extends DensityFunction> codec() { throw new UnsupportedOperationException(); }
        };
        Class<?> interpCls;
        try {
            interpCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction");
        } catch (ClassNotFoundException e) {
            return; // Replaced by UpscaleFunction in 26.4+
        }
        DensityFunction interpFn = (DensityFunction) interpCls
                .getConstructor(DensityFunction.class, int.class, int.class)
                .newInstance(innerFn, 4, 8);
        DensitySampler sampler = interpFn.compileSampler(null);
        DensityVolume vol = new DensityVolume(16, 64, 16, 64, -32, -48, 1, 1, 1);
        DensityBuffer buf = DensityBuffer.createUnpooled(vol.size());
        SamplerContext ctx = SamplerContext.builder().build();
        sampler.sampleVolume(ctx, buf, vol);

        float[] raw = buf.rawValues();
        ByteBuffer bb = ByteBuffer.allocate(4);
        for (int z = 0; z < 16; z += 4) {
            for (int x = 0; x < 16; x += 4) {
                for (int y = 0; y < 64; y += 8) {
                    float v000 = inner.sampleValue(ctx, 64 + x, -32 + y, -48 + z);
                    float v100 = inner.sampleValue(ctx, 64 + x + 4, -32 + y, -48 + z);
                    float v010 = inner.sampleValue(ctx, 64 + x, -32 + y + 8, -48 + z);
                    float v110 = inner.sampleValue(ctx, 64 + x + 4, -32 + y + 8, -48 + z);
                    float v001 = inner.sampleValue(ctx, 64 + x, -32 + y, -48 + z + 4);
                    float v101 = inner.sampleValue(ctx, 64 + x + 4, -32 + y, -48 + z + 4);
                    float v011 = inner.sampleValue(ctx, 64 + x, -32 + y + 8, -48 + z + 4);
                    float v111 = inner.sampleValue(ctx, 64 + x + 4, -32 + y + 8, -48 + z + 4);
                    for (int dz = 0; dz < 4; dz++) {
                        float f8 = dz * 0.25F;
                        float f9 = f8 * (v001 - v000) + v000;
                        float f10 = f8 * (v011 - v010) + v010;
                        float f11 = f8 * (v101 - v100) + v100;
                        float f12 = f8 * (v111 - v110) + v110;
                        for (int dx = 0; dx < 4; dx++) {
                            float f13 = dx * 0.25F;
                            float f14 = f13 * (f11 - f9) + f9;
                            float f15 = f13 * (f12 - f10) + f10;
                            float step = (f15 - f14) * 0.125F;
                            float cur = f14;
                            int base = y + (x + dx + (z + dz) * 16) * 64;
                            for (int dy = 0; dy < 8; dy++) {
                                if (Float.floatToRawIntBits(raw[base + dy]) != Float.floatToRawIntBits(cur)) {
                                    throw new AssertionError("Interpolated 4x8x4 bit mismatch at (" + (x + dx) + "," + (y + dy) + "," + (z + dz)
                                            + "): got=" + raw[base + dy] + " exp=" + cur);
                                }
                                bb.clear();
                                bb.putFloat(raw[base + dy]);
                                md.update(bb.array());
                                cur += step;
                            }
                        }
                    }
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void verifySmearedMaskedRuns(MessageDigest md) throws Exception {
        SmearedPerlinNoise smeared = new SmearedPerlinNoise(new XoroshiroRandomSource(17002L, 9917002L), 1.0D);
        NoiseStack stack = NoiseStack.builder().add(smeared, 1.0D, 1.0F).build();
        DensityVolume vol = new DensityVolume(5, 48, 5, 16, -64, 32, 4, 4, 4);

        float[] mask = new float[vol.size()];
        Random rng = new Random(17003L);
        for (int c = 0; c < 25; c++) {
            int base = c * 48;
            if (c % 3 == 0) {
                Arrays.fill(mask, base, base + 8, 1.0F);
                Arrays.fill(mask, base + 8, base + 40, 0.0F);
                Arrays.fill(mask, base + 40, base + 48, 1.0F);
            } else if (c % 3 == 1) {
                for (int y = 0; y < 48; y++) mask[base + y] = (y >= 4 && y < 13) || (y >= 17 && y < 35) || (y % 5 == 0) ? 0.0F : 1.0F;
            } else {
                for (int y = 0; y < 48; y++) mask[base + y] = rng.nextInt(3) == 0 ? 1.0F : 0.0F;
            }
        }

        DensityBuffer stackFull = DensityBuffer.createUnpooled(vol.size());
        stackFull.fill(0.0F);
        stack.addToVolume(stackFull, vol, 0.0625D, 0.03125D, 1.0F);
        DensityBuffer stackMasked = DensityBuffer.createUnpooled(vol.size());
        stackMasked.fill(0.0F);
        stack.addToVolumeMasked(stackMasked, vol, 0.0625D, 0.03125D, 1.0F, mask, 1.0F);

        // Also verify high yScale where (yFloor & 255) wraps mod 256 over 7 steps (Astra H3 regression test)
        double wrapYScale = (256.0D / 7.0D) / 4.0D;
        DensityBuffer wrapFull = DensityBuffer.createUnpooled(vol.size());
        wrapFull.fill(0.0F);
        stack.addToVolume(wrapFull, vol, 0.0625D, wrapYScale, 1.0F);
        DensityBuffer wrapMasked = DensityBuffer.createUnpooled(vol.size());
        wrapMasked.fill(0.0F);
        stack.addToVolumeMasked(wrapMasked, vol, 0.0625D, wrapYScale, 1.0F, mask, 1.0F);
        float[] wf = wrapFull.rawValues();
        float[] wm = wrapMasked.rawValues();
        for (int i = 0; i < vol.size(); i++) {
            if (mask[i] != 1.0F) {
                if (Float.floatToRawIntBits(wf[i]) != Float.floatToRawIntBits(wm[i])) {
                    throw new AssertionError("Smeared masked wrap-yScale mismatch at idx=" + i + ": got=" + wm[i] + " exp=" + wf[i]);
                }
            } else if (wm[i] != 0.0F) {
                throw new AssertionError("Skipped wrap-yScale masked index written at idx=" + i);
            }
        }

        float[] fArr = stackFull.rawValues();
        float[] mArr = stackMasked.rawValues();
        ByteBuffer bb = ByteBuffer.allocate(4);
        for (int i = 0; i < vol.size(); i++) {
            if (mask[i] != 1.0F) {
                if (Float.floatToRawIntBits(fArr[i]) != Float.floatToRawIntBits(mArr[i])) {
                    throw new AssertionError("Smeared masked SIMD mismatch at idx=" + i + ": got=" + mArr[i] + " exp=" + fArr[i]);
                }
                bb.clear();
                bb.putFloat(mArr[i]);
                md.update(bb.array());
            } else if (mArr[i] != 0.0F) {
                throw new AssertionError("Skipped masked index written at idx=" + i);
            }
        }
    }

    private static void verifyDirectFlatPackedRows(MessageDigest md) {
        BlockState[] palette = {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.COAL_ORE.defaultBlockState(),
            Blocks.IRON_ORE.defaultBlockState(),
            Blocks.COPPER_ORE.defaultBlockState(),
            Blocks.GOLD_ORE.defaultBlockState(),
            Blocks.DIAMOND_ORE.defaultBlockState(),
            Blocks.REDSTONE_ORE.defaultBlockState(),
            Blocks.LAPIS_ORE.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(),
            Blocks.TUFF.defaultBlockState(),
            Blocks.CALCITE.defaultBlockState()
        };
        for (BlockState st : palette) FlatBlockStateIndex.idOf(st);

        int[] counts = { 4, 18, 12 };
        boolean[] highEntropy = { false, false, true };
        Random rng = new Random(17004L);

        for (int c = 0; c < counts.length; c++) {
            int distinct = counts[c];
            LevelChunkSection flatSec = new LevelChunkSection(
                    new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY)),
                    null);
            flatSec.enableFlatStaging();
            BlockState[] expected = new BlockState[4096];
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int pick = highEntropy[c] ? rng.nextInt(distinct) : ((y + (z & 1)) % distinct);
                        BlockState st = palette[pick];
                        flatSec.setBlockState(x, y, z, st, false);
                        expected[(y << 8) | (z << 4) | x] = st;
                    }
                }
            }
            flatSec.packFlatStates(true);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState got = flatSec.getBlockState(x, y, z);
                        BlockState exp = expected[(y << 8) | (z << 4) | x];
                        if (got != exp) {
                            throw new AssertionError("FlatPackedRows mismatch case " + c + " at (" + x + "," + y + "," + z + ")");
                        }
                        md.update((byte) FlatBlockStateIndex.idOf(got));
                    }
                }
            }
        }
    }

    private static void verifyWave20Hardening() {
        // 1. M1: BinaryFunction MinSampler & MaxSampler NaN and signed-zero parity (both full AND shrunken sub-volume paths!)
        {
            final float[] lhsVals = { +0.0F, -0.0F, 1.5F, Float.NaN, -2.0F, 0.5F };
            final float[] rhsVals = { -0.0F, +0.0F, Float.NaN, 1.5F, -2.0F, Float.NaN };
            DensityVolume vol = new DensityVolume(1, lhsVals.length, 1, 0, 0, 0, 1, 1, 1);
            DensitySampler lhsS = new DensitySampler() {
                @Override public void sampleVolume(SamplerContext c, DensityBuffer b, DensityVolume v) {
                    int baseY = v.minBlockY();
                    for (int i = 0; i < v.sizeY(); i++) b.rawValues()[i] = lhsVals[baseY + i];
                }
                @Override public float sampleValue(SamplerContext c, int x, int y, int z) { return lhsVals[y]; }
            };
            DensitySampler rhsS = new DensitySampler() {
                @Override public void sampleVolume(SamplerContext c, DensityBuffer b, DensityVolume v) {
                    int baseY = v.minBlockY();
                    for (int i = 0; i < v.sizeY(); i++) b.rawValues()[i] = rhsVals[baseY + i];
                }
                @Override public float sampleValue(SamplerContext c, int x, int y, int z) { return rhsVals[y]; }
            };
            DensityBuffer minBuf = DensityBuffer.createUnpooled(lhsVals.length);
            new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.MinSampler(lhsS, rhsS, -10.0F, -10.0F)
                    .sampleVolume(SamplerContext.EMPTY_UNCACHED, minBuf, vol);
            for (int i = 0; i < lhsVals.length; i++) {
                float exp = rhsVals[i] < lhsVals[i] ? rhsVals[i] : lhsVals[i];
                if (Float.floatToRawIntBits(minBuf.rawValues()[i]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("MinSampler full NaN/-0.0F mismatch at i=" + i + ": got=" + minBuf.rawValues()[i] + " exp=" + exp);
                }
            }
            DensityBuffer maxBuf = DensityBuffer.createUnpooled(lhsVals.length);
            new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.MaxSampler(lhsS, rhsS, -10.0F, 10.0F)
                    .sampleVolume(SamplerContext.EMPTY_UNCACHED, maxBuf, vol);
            for (int i = 0; i < lhsVals.length; i++) {
                float exp = rhsVals[i] > lhsVals[i] ? rhsVals[i] : lhsVals[i];
                if (Float.floatToRawIntBits(maxBuf.rawValues()[i]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("MaxSampler full NaN/-0.0F mismatch at i=" + i + ": got=" + maxBuf.rawValues()[i] + " exp=" + exp);
                }
            }

            // Shrunken path (sizeY=48, stepY=1, active window only in y=18..23 so subSizeY <= sizeY - 16 triggers shrinking)
            final int shrinkSizeY = 48;
            final float[] sMinLhs = new float[shrinkSizeY];
            final float[] sMaxLhs = new float[shrinkSizeY];
            final float[] sRhs = new float[shrinkSizeY];
            Arrays.fill(sMinLhs, -100.0F); // <= rMin=-5 -> inactive outside window
            Arrays.fill(sMaxLhs, 100.0F);  // >= rMax=5 -> inactive outside window
            Arrays.fill(sRhs, 0.0F);
            for (int k = 0; k < lhsVals.length; k++) {
                sMinLhs[18 + k] = lhsVals[k];
                sMaxLhs[18 + k] = lhsVals[k];
                sRhs[18 + k] = rhsVals[k];
            }
            final int[] shrunkenCalls = new int[2];
            DensityVolume sVol = new DensityVolume(1, shrinkSizeY, 1, 0, 0, 0, 1, 1, 1);
            DensitySampler sRhsSampler = new DensitySampler() {
                @Override public void sampleVolume(SamplerContext c, DensityBuffer b, DensityVolume v) {
                    if (v.sizeY() < shrinkSizeY) shrunkenCalls[0]++;
                    int baseY = v.minBlockY();
                    for (int i = 0; i < v.sizeY(); i++) b.rawValues()[i] = sRhs[baseY + i];
                }
                @Override public float sampleValue(SamplerContext c, int x, int y, int z) { return sRhs[y]; }
            };
            DensityBuffer sMinOut = DensityBuffer.createUnpooled(shrinkSizeY);
            new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.MinSampler(
                    new DensitySampler() {
                        @Override public void sampleVolume(SamplerContext c, DensityBuffer b, DensityVolume v) {
                            System.arraycopy(sMinLhs, v.minBlockY(), b.rawValues(), 0, v.sizeY());
                        }
                        @Override public float sampleValue(SamplerContext c, int x, int y, int z) { return sMinLhs[y]; }
                    }, sRhsSampler, -100.0F, -5.0F).sampleVolume(SamplerContext.EMPTY_UNCACHED, sMinOut, sVol);
            if (shrunkenCalls[0] != 1) {
                throw new AssertionError("Expected MinSampler shrunken path to execute");
            }
            for (int i = 0; i < shrinkSizeY; i++) {
                float exp = (i >= 16 && i <= 23 && sRhs[i] < sMinLhs[i]) ? sRhs[i] : sMinLhs[i];
                if (Float.floatToRawIntBits(sMinOut.rawValues()[i]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("MinSampler shrunken NaN/-0.0F mismatch at y=" + i);
                }
            }
            DensityBuffer sMaxOut = DensityBuffer.createUnpooled(shrinkSizeY);
            new net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction.MaxSampler(
                    new DensitySampler() {
                        @Override public void sampleVolume(SamplerContext c, DensityBuffer b, DensityVolume v) {
                            System.arraycopy(sMaxLhs, v.minBlockY(), b.rawValues(), 0, v.sizeY());
                        }
                        @Override public float sampleValue(SamplerContext c, int x, int y, int z) { return sMaxLhs[y]; }
                    }, sRhsSampler, -100.0F, 5.0F).sampleVolume(SamplerContext.EMPTY_UNCACHED, sMaxOut, sVol);
            if (shrunkenCalls[0] != 2) {
                throw new AssertionError("Expected MaxSampler shrunken path to execute");
            }
            for (int i = 0; i < shrinkSizeY; i++) {
                float exp = (i >= 16 && i <= 23 && sRhs[i] > sMaxLhs[i]) ? sRhs[i] : sMaxLhs[i];
                if (Float.floatToRawIntBits(sMaxOut.rawValues()[i]) != Float.floatToRawIntBits(exp)) {
                    throw new AssertionError("MaxSampler shrunken NaN/-0.0F mismatch at y=" + i);
                }
            }
        }

        // 2. M6: XoroshiroRandomSource.pillowAdvanceRaw preserves cached Marsaglia Gaussian AND subsequent RNG stream
        {
            XoroshiroRandomSource ref = new XoroshiroRandomSource(123456789L);
            XoroshiroRandomSource test = new XoroshiroRandomSource(123456789L);
            double g1Ref = ref.nextGaussian();
            double g1Test = test.nextGaussian();
            if (Double.doubleToRawLongBits(g1Ref) != Double.doubleToRawLongBits(g1Test)) {
                throw new AssertionError("Initial Gaussian mismatch");
            }
            ref.nextFloat();
            test.pillowAdvanceRaw(ref.pillowSeedLo(), ref.pillowSeedHi());
            double g2Ref = ref.nextGaussian();
            double g2Test = test.nextGaussian();
            if (Double.doubleToRawLongBits(g2Ref) != Double.doubleToRawLongBits(g2Test)) {
                throw new AssertionError("pillowAdvanceRaw clobbered cached second Gaussian: got=" + g2Test + " exp=" + g2Ref);
            }
            if (ref.nextLong() != test.nextLong()
                    || Double.doubleToRawLongBits(ref.nextGaussian()) != Double.doubleToRawLongBits(test.nextGaussian())) {
                throw new AssertionError("pillowAdvanceRaw diverged subsequent RNG stream");
            }
        }

        // 3. C1 + H1 + C2 + H5: Native SIMD boundary safety & 0.0-ULP clipped trilinear check
        if (net.minecraft.util.PillowNativeSimd.isAvailable()) {
            // C1: aligned trilinearInterp4x8x4 must reject negative offY
            float[] cells = new float[2 * 2 * 2];
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    int c = (x + z * 2) * 2;
                    cells[c] = 1.0F;
                    cells[c + 1] = 0.2F;
                }
            }
            float[] out = new float[4 * 6 * 4];
            boolean rejectedNegOffY = false;
            try {
                net.minecraft.util.PillowNativeSimd.trilinearInterp4x8x4(cells, out, 4, 6, 4, 2, 2, 2, 1, 1, 1, 0, -2, 0);
            } catch (IllegalArgumentException expected) {
                rejectedNegOffY = true;
            }
            if (!rejectedNegOffY) {
                throw new AssertionError("Aligned trilinearInterp4x8x4 failed to reject negative offY=-2");
            }
            // H1: clipped trilinearInterp4x8x4ClippedY must match Vanilla Java 0.0 ULP on f14=1.0F, f15=0.2F, yLo=2
            if (net.minecraft.util.PillowNativeSimd.hasTrilinear4x8x4ClippedY()) {
                net.minecraft.util.PillowNativeSimd.trilinearInterp4x8x4ClippedY(cells, out, 4, 6, 4, 2, 2, 2, 1, 1, 1, 0, -2, 0);
                float f16 = (0.2F - 1.0F) * 0.125F;
                float expectedFirst = 1.0F + f16 * 2.0F;
                if (Float.floatToRawIntBits(out[0]) != Float.floatToRawIntBits(expectedFirst)) {
                    throw new AssertionError("Clipped trilinear 0.0-ULP mismatch: got=" + out[0] + " exp=" + expectedFirst);
                }
            }

            // H5: NoiseStackDesc rejects invalid perm512, invalid p0/p1, short tables, oversized octave counts, and tracks purePerlin
            int[] okPerm = new int[512];
            int[] okP = new int[257];
            float[] okG512 = new float[512];
            float[] okG4 = new float[2048];
            int[][] badCases = { new int[]{ 0, 256 }, new int[]{ 0, -1 }, new int[]{ 1, 256 }, new int[]{ 2, -1 } };
            for (int[] bc : badCases) {
                int[] p512 = okPerm.clone();
                int[] tp0 = okP.clone();
                int[] tp1 = okP.clone();
                if (bc[0] == 0) p512[17] = bc[1];
                else if (bc[0] == 1) tp0[12] = bc[1];
                else tp1[12] = bc[1];
                boolean rejected = false;
                try {
                    net.minecraft.util.PillowNativeSimd.allocateNoiseStackDesc(
                            1, new double[]{1.0}, new float[]{1.0F},
                            new double[]{0.0}, new double[]{0.0}, new double[]{0.0},
                            new float[]{0.0F}, new int[]{0},
                            new int[][]{p512}, new float[][]{okG512}, new float[][]{okG512}, new float[][]{okG512},
                            new int[][]{tp0}, new int[][]{tp1}, new float[][]{okG4});
                } catch (IllegalArgumentException expected) {
                    rejected = true;
                }
                if (!rejected) {
                    throw new AssertionError("allocateNoiseStackDesc failed to reject bad table case kind=" + bc[0] + " val=" + bc[1]);
                }
            }
            boolean rejectedShortTable = false;
            try {
                net.minecraft.util.PillowNativeSimd.allocateNoiseStackDesc(
                        1, new double[]{1.0}, new float[]{1.0F},
                        new double[]{0.0}, new double[]{0.0}, new double[]{0.0},
                        new float[]{0.0F}, new int[]{0},
                        new int[][]{okPerm}, new float[][]{new float[100]}, new float[][]{okG512}, new float[][]{okG512},
                        new int[][]{okP}, new int[][]{okP}, new float[][]{okG4});
            } catch (IllegalArgumentException expected) {
                rejectedShortTable = true;
            }
            if (!rejectedShortTable) {
                throw new AssertionError("allocateNoiseStackDesc failed to reject short permGx array");
            }
            if (net.minecraft.util.PillowNativeSimd.allocateNoiseStackDesc(
                    net.minecraft.util.PillowNativeSimd.MAX_NOISE_STACK_OCTAVES + 1,
                    new double[0], new float[0], new double[0], new double[0], new double[0],
                    new float[0], new int[0], new int[0][], new float[0][], new float[0][], new float[0][],
                    new int[0][], new int[0][], new float[0][]) != null) {
                throw new AssertionError("allocateNoiseStackDesc failed to return null for octaveCount > MAX");
            }
            NoiseStack pureStack = NoiseStack.builder().add(new PerlinNoise(new LegacyRandomSource(42L)), 1.0, 1.0F).build();
            NoiseStack smearedStack = NoiseStack.builder().add(new SmearedPerlinNoise(new LegacyRandomSource(42L), 1.0), 1.0, 1.0F).build();
            net.minecraft.util.PillowNativeSimd.NoiseStackDesc pureDesc = pureStack.nativeDesc();
            net.minecraft.util.PillowNativeSimd.NoiseStackDesc smearedDesc = smearedStack.nativeDesc();
            if (pureDesc == null || !pureDesc.isPurePerlin() || smearedDesc == null || smearedDesc.isPurePerlin()) {
                throw new AssertionError("NoiseStackDesc purePerlin flag mismatch");
            }

            // C2: fillMixedSectionAquifer rejects bad cursor, multi-section Y span, ppCap overflow, bad surface dims, malformed nibbles, and smeared stack
            if (net.minecraft.util.PillowNativeSimd.hasFillMixedSectionAquifer()) {
                short[] flat = new short[4096];
                float[] raw = new float[256 * 32];
                int[] aqInt = new int[27];
                byte[] aqByte = new byte[27];
                int[] surf = new int[16];
                byte[] hmDone = new byte[256];
                int[] hmOut = new int[256];
                int[] ppXyz = new int[1536];
                Runnable[] invalidAquiferCalls = {
                    () -> { int[] c = new int[10]; c[0] = 16; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 15, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); },
                    () -> { int[] c = new int[10]; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 16, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); },
                    () -> { int[] c = new int[10]; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 8, 0, 0, 10, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); },
                    () -> { int[] c = new int[10]; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 15, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, Integer.MAX_VALUE / 3 + 1, c); },
                    () -> { int[] c = new int[10]; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 15, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, surf, 0, 0, -1, 4, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); },
                    () -> { int[] c = new int[10]; c[7] = 0x112; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 15, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); },
                    () -> { int[] c = new int[10]; c[7] = 0x10000; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 15, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); },
                    () -> { int[] c = new int[10]; net.minecraft.util.PillowNativeSimd.fillMixedSectionAquifer(flat, raw, 32, 0, 0, 0, 0, 15, 32, 32, 1, 2, 3, 0, -54, -54, 63, 1, -100, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, smearedDesc, 1.0, 1.0, null, 0.0, 0.0, null, 0.0, 0.0, null, 0.0, 0.0, hmDone, hmOut, hmOut, ppXyz, 512, c); }
                };
                for (int idx = 0; idx < invalidAquiferCalls.length; idx++) {
                    boolean rejected = false;
                    try {
                        invalidAquiferCalls[idx].run();
                    } catch (IllegalArgumentException | ArithmeticException expected) {
                        rejected = true;
                    }
                    if (!rejected) {
                        throw new AssertionError("fillMixedSectionAquifer failed to reject invalid case #" + idx);
                    }
                }
            }

            // Wave 21: eval264AquiferChunk, oreStampColumns264, and orePlaceColumns264 bounds + exact parity checks
            if (net.minecraft.util.PillowNativeSimd.hasEval264AquiferChunk()) {
                float[] raw = new float[256 * 32];
                int[] aqInt = new int[27];
                byte[] aqByte = new byte[27];
                int[] colMax = new int[256];
                byte[] outBlk = new byte[256 * 32];
                byte[] colFl = new byte[256];
                int[] secSol = new int[2];
                Runnable[] badAq264 = {
                    () -> { int[] c = new int[4]; net.minecraft.util.PillowNativeSimd.eval264AquiferChunk(raw, 32, 0, 0, 0, 32, 32, -54, -54, 63, 1, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, null, null, null, null, null, -1024, 0, 0, 2, colMax, outBlk, colFl, secSol, c); },
                    () -> { int[] c = {2, 0, 0, 31, -1}; net.minecraft.util.PillowNativeSimd.eval264AquiferChunk(raw, 32, 0, 0, 0, 32, 32, -54, -54, 63, 1, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, null, null, null, null, null, -1024, 0, 0, 2, colMax, outBlk, colFl, secSol, c); },
                    () -> { int[] c = {1, 0, 0, 31, -1}; net.minecraft.util.PillowNativeSimd.eval264AquiferChunk(raw, 32, 0, 0, 0, 32, 32, -54, -54, 63, 1, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, null, null, null, null, null, -1024, 0, 0, 2, colMax, outBlk, colFl, secSol, c); },
                    () -> { int[] c = {0, 0, 0, 31, -1}; net.minecraft.util.PillowNativeSimd.eval264AquiferChunk(raw, 32, 0, 0, 0, 32, 32, -54, -54, 63, 1, 1L, 1L, 0, 0, 0, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte, null, 0, 0, 0, 0, smearedDesc, 1.0, 1.0, null, null, null, null, null, null, -1024, 0, 0, 2, colMax, outBlk, colFl, secSol, c); }
                };
                for (int idx = 0; idx < badAq264.length; idx++) {
                    boolean rejected = false;
                    try {
                        badAq264[idx].run();
                    } catch (IllegalArgumentException | ArithmeticException expected) {
                        rejected = true;
                    }
                    if (!rejected) {
                        throw new AssertionError("eval264AquiferChunk failed to reject invalid case #" + idx);
                    }
                }
                // All-solid whole-section fast path verifies exact 4096 solid counts per section and columnMaxYs == 31
                java.util.Arrays.fill(raw, 1.0F);
                java.util.Arrays.fill(colMax, -1);
                java.util.Arrays.fill(secSol, 0);
                int[] cur = {0, 0, 0, 31, -1};
                int rc = net.minecraft.util.PillowNativeSimd.eval264AquiferChunk(
                        raw, 32, 0, 0, 0, 32, 32, -54, -54, 63, 1, 1L, 1L,
                        -1, -1, -1, 3, 3, 3, aqInt, aqInt, aqInt, aqInt, aqByte,
                        null, 0, 0, 0, 0, pureDesc, 1.0, 1.0, null, null, null, null, null, null, -1024, 0,
                        0, 2, colMax, outBlk, colFl, secSol, cur);
                if (rc != 0 || secSol[0] != 4096 || secSol[1] != 4096 || colMax[0] != 31 || colMax[255] != 31 || outBlk[0] != 1) {
                    throw new AssertionError("eval264AquiferChunk all-solid mismatch rc=" + rc + " sol=" + secSol[0] + "," + secSol[1]);
                }
            }
            if (net.minecraft.util.PillowNativeSimd.hasOreStampColumns264()) {
                double[] coords = {8.5, 24.5, 8.5, 2.25, 10.2, 25.1, 9.8, 1.75};
                int[] nMin = new int[16 * 16];
                int[] nMax = new int[16 * 16];
                int[] bounds = new int[4];
                int rc = net.minecraft.util.PillowNativeSimd.oreStampColumns264(coords.clone(), 2, 2.25, 1.1, -64, 319, 0, 0, 16, nMin, nMax, bounds);
                if (rc != 0 || bounds[0] > bounds[1] || bounds[2] > bounds[3]) {
                    throw new AssertionError("oreStampColumns264 failed rc=" + rc);
                }
                double[] nanCoords = {Double.NaN, 24.5, 8.5, 2.25};
                if (net.minecraft.util.PillowNativeSimd.oreStampColumns264(nanCoords, 1, 2.25, 1.0, -64, 319, 0, 0, 16, nMin, nMax, bounds) != -1) {
                    throw new AssertionError("oreStampColumns264 failed to reject NaN coords");
                }
                if (net.minecraft.util.PillowNativeSimd.hasOrePlaceColumns264()) {
                    short[] secFlat = new short[4096];
                    java.util.Arrays.fill(secFlat, (short) 1);
                    short[][] secFlats = new short[8][];
                    secFlats[0] = secFlat;
                    int[] singleSids = {-1, -1, -1, -1, -1, -1, -1, -1};
                    byte[] airState = {0, 1, 1, 1, 1, 1, 1, 1};
                    short[] tSids = {1};
                    short[] rSids = {42};
                    byte[] mIdx = {0};
                    byte[] usedOrder = new byte[256];
                    int[] usedCount = new int[8];
                    int[] status = new int[2];
                    int prc = net.minecraft.util.PillowNativeSimd.orePlaceColumns264(
                            nMin, nMax, 0, 0, 16, bounds[0], bounds[1], bounds[2], bounds[3],
                            0, 1, 0, 1, 1, 1, secFlats, singleSids, airState,
                            tSids, rSids, mIdx, 1, 0.0F, null, null, usedOrder, usedCount, status);
                    if (prc != 0 || status[0] <= 0 || usedCount[0] != 1 || usedOrder[0] != 0) {
                        throw new AssertionError("orePlaceColumns264 failed prc=" + prc + " placed=" + status[0]);
                    }
                    int count42 = 0;
                    for (short v : secFlat) if (v == 42) count42++;
                    if (count42 != status[0]) {
                        throw new AssertionError("orePlaceColumns264 placed count mismatch: " + count42 + " vs " + status[0]);
                    }
                }
            }
        }
        // Wave 21 Java parity regressions (always run regardless of nativeSimd availability; gated to 26.4.1+ via UpscaleFunction):
        boolean is264Plus = false;
        try {
            Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction");
            is264Plus = true;
        } catch (ClassNotFoundException ignored263) {
            // 26.3 does not define UpscaleFunction or 26.4.1 native aquifer helpers
        }
        if (is264Plus) {
            try {
                Class<?> pickerCls = Class.forName("net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator$LayeredFluidPicker");
                Class<?> aqCls = Class.forName("net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer");
                java.lang.reflect.Method encodeFluid = aqCls.getDeclaredMethod("encodeFluidKind", BlockState.class);
                encodeFluid.setAccessible(true);
                BlockState flowWater = Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 1);
                BlockState flowLava = Blocks.LAVA.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 1);
                byte kAir = (byte) encodeFluid.invoke(null, Blocks.AIR.defaultBlockState());
                byte kWater = (byte) encodeFluid.invoke(null, Blocks.WATER.defaultBlockState());
                byte kLava = (byte) encodeFluid.invoke(null, Blocks.LAVA.defaultBlockState());
                byte kCaveAir = (byte) encodeFluid.invoke(null, Blocks.CAVE_AIR.defaultBlockState());
                byte kVoidAir = (byte) encodeFluid.invoke(null, Blocks.VOID_AIR.defaultBlockState());
                byte kFlowWater = (byte) encodeFluid.invoke(null, flowWater);
                byte kFlowLava = (byte) encodeFluid.invoke(null, flowLava);
                if (kAir != 0 || kWater != 1 || kLava != 2 || kCaveAir != 3 || kVoidAir != 3 || kFlowWater != 3 || kFlowLava != 3) {
                    throw new AssertionError("encodeFluidKind custom fluid state mismatch: "
                            + kAir + "," + kWater + "," + kLava + "," + kCaveAir + "," + kVoidAir + "," + kFlowWater + "," + kFlowLava);
                }
                // Verify NoiseBasedAquifer.canUseNativeChunkEval() rejects non-default LayeredFluidPicker states
                Class<?> statusCls = Class.forName("net.minecraft.world.level.levelgen.Aquifer$FluidStatus");
                java.lang.reflect.Constructor<?> statusCtor = statusCls.getDeclaredConstructor(int.class, BlockState.class);
                statusCtor.setAccessible(true);
                java.lang.reflect.Constructor<?> pickerCtor = pickerCls.getDeclaredConstructor(int.class, statusCls, statusCls, statusCls);
                pickerCtor.setAccessible(true);
                Object defAirSt = statusCtor.newInstance(-128, Blocks.AIR.defaultBlockState());
                Object defLavaSt = statusCtor.newInstance(-54, Blocks.LAVA.defaultBlockState());
                Object defWaterSt = statusCtor.newInstance(63, Blocks.WATER.defaultBlockState());
                Object flowWaterSt = statusCtor.newInstance(63, flowWater);
                Object flowLavaSt = statusCtor.newInstance(-54, flowLava);
                Object caveAirSt = statusCtor.newInstance(63, Blocks.CAVE_AIR.defaultBlockState());
                Object defPicker = pickerCtor.newInstance(-54, defLavaSt, defWaterSt, defAirSt);
                Object flowWaterPicker = pickerCtor.newInstance(-54, defLavaSt, flowWaterSt, defAirSt);
                Object flowLavaPicker = pickerCtor.newInstance(-54, flowLavaSt, defWaterSt, defAirSt);
                Object cavePicker = pickerCtor.newInstance(-54, defLavaSt, caveAirSt, defAirSt);
                java.lang.reflect.Method canUse = aqCls.getDeclaredMethod("canUseNativeChunkEval");
                canUse.setAccessible(true);
                java.lang.reflect.Field uf = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
                uf.setAccessible(true);
                sun.misc.Unsafe unsafe = (sun.misc.Unsafe) uf.get(null);
                Object aqStub = unsafe.allocateInstance(aqCls);
                java.lang.reflect.Field fPicker = aqCls.getDeclaredField("globalFluidPicker");
                java.lang.reflect.Field fDesc = aqCls.getDeclaredField("nativeBarrierDesc");
                java.lang.reflect.Field fXoro = aqCls.getDeclaredField("xoroshiroFactory");
                fPicker.setAccessible(true);
                fDesc.setAccessible(true);
                fXoro.setAccessible(true);
                NoiseStack pureStack = NoiseStack.builder().add(new PerlinNoise(new LegacyRandomSource(7L)), 1.0, 1.0F).build();
                fDesc.set(aqStub, pureStack.nativeDesc());
                fXoro.set(aqStub, new net.minecraft.world.level.levelgen.XoroshiroRandomSource(1L, 2L).forkPositional());
                fPicker.set(aqStub, flowWaterPicker);
                if ((boolean) canUse.invoke(aqStub)) {
                    throw new AssertionError("canUseNativeChunkEval accepted flowing WATER state");
                }
                fPicker.set(aqStub, flowLavaPicker);
                if ((boolean) canUse.invoke(aqStub)) {
                    throw new AssertionError("canUseNativeChunkEval accepted flowing LAVA state");
                }
                fPicker.set(aqStub, cavePicker);
                if ((boolean) canUse.invoke(aqStub)) {
                    throw new AssertionError("canUseNativeChunkEval accepted CAVE_AIR state");
                }
                fPicker.set(aqStub, defPicker);
                boolean expectedDefault = net.minecraft.util.PillowNativeSimd.hasEval264AquiferChunk() && pureStack.nativeDesc() != null;
                if ((boolean) canUse.invoke(aqStub) != expectedDefault) {
                    throw new AssertionError("canUseNativeChunkEval mismatch for default WATER/LAVA picker: expected=" + expectedDefault);
                }
            } catch (Exception e) {
                throw new AssertionError("Aquifer custom fluid state parity check failed", e);
            }
        }
        if (is264Plus) {
            try {
                Class<?> dsCls = net.minecraft.world.level.levelgen.densityfunction.DensitySampler.class;
            java.lang.reflect.Method h5 = dsCls.getMethod(
                    "highestOutsideNegRangeY",
                    net.minecraft.world.level.levelgen.densityfunction.SamplerContext.class,
                    net.minecraft.world.level.levelgen.densityfunction.DensityVolume.class,
                    int.class, float.class, float.class);
            Class<?> modeCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction$Mode");
            Class<?> axisCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction$Axis");
            Class<?> samplerCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction$Sampler");
            Class<?> upscalerCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.Upscaler");
            Class<?> cacheCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.upscale.Upscaler$Cache");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object linearMode = Enum.valueOf((Class<Enum>) modeCls, "INTERPOLATE_LINEAR");
            Object axis3 = axisCls.getDeclaredConstructor(modeCls, int.class).newInstance(linearMode, 3);
            Object axis8 = axisCls.getDeclaredConstructor(modeCls, int.class).newInstance(linearMode, 8);
            java.lang.reflect.Constructor<?> sCtor = samplerCls.getDeclaredConstructor(
                    dsCls, upscalerCls, axisCls, axisCls, axisCls, cacheCls);
            sCtor.setAccessible(true);
            net.minecraft.world.level.levelgen.densityfunction.DensityVolume vol =
                    new net.minecraft.world.level.levelgen.densityfunction.DensityVolume(16, 384, 16, 0, -64, 0, 1, 1, 1);
            net.minecraft.world.level.levelgen.densityfunction.SamplerContext emptyCtx =
                    net.minecraft.world.level.levelgen.densityfunction.SamplerContext.EMPTY_UNCACHED;

            // Helper factory: proxy DensitySampler whose 5-arg highestOutsideNegRangeY checks an exact vertex interval [vMin, vMax]
            java.util.function.BiFunction<Float, Float, net.minecraft.world.level.levelgen.densityfunction.DensitySampler> makeVertexProxy =
                    (vMin, vMax) -> (net.minecraft.world.level.levelgen.densityfunction.DensitySampler) java.lang.reflect.Proxy.newProxyInstance(
                            dsCls.getClassLoader(), new Class<?>[]{dsCls}, (proxy, method, mArgs) -> {
                                String name = method.getName();
                                if ("highestOutsideNegRangeY".equals(name)) {
                                    net.minecraft.world.level.levelgen.densityfunction.DensityVolume v =
                                            (net.minecraft.world.level.levelgen.densityfunction.DensityVolume) mArgs[1];
                                    float lo = (Float) mArgs[3];
                                    float hi = mArgs.length == 5 ? (Float) mArgs[4] : 0.0F;
                                    boolean ok = Float.isFinite(vMin) && Float.isFinite(vMax)
                                            && !Float.isNaN(lo) && !Float.isNaN(hi)
                                            && vMin >= lo && vMax <= hi;
                                    return ok ? v.minBlockY() : v.maxBlockY();
                                }
                                if ("sampleVolume".equals(name)) {
                                    ((net.minecraft.world.level.levelgen.densityfunction.DensityBuffer) mArgs[1]).fill(vMin);
                                    return null;
                                }
                                if ("sampleValue".equals(name)) return vMin;
                                if ("constantValueForVolume".equals(name)) return Float.NaN;
                                if ("checkRangeCoarse".equals(name)) return 0;
                                if ("isYInvariant".equals(name)) return false;
                                return null;
                            });

            // Always-pruning child distinguishes UpscaleFunction's own pre-guards (NaN / near-zero / inverted bounds)
            net.minecraft.world.level.levelgen.densityfunction.DensitySampler alwaysPruneChild =
                    (net.minecraft.world.level.levelgen.densityfunction.DensitySampler) java.lang.reflect.Proxy.newProxyInstance(
                            dsCls.getClassLoader(), new Class<?>[]{dsCls}, (proxy, method, mArgs) -> {
                                if ("highestOutsideNegRangeY".equals(method.getName())) {
                                    return ((net.minecraft.world.level.levelgen.densityfunction.DensityVolume) mArgs[1]).minBlockY();
                                }
                                if ("constantValueForVolume".equals(method.getName())) return Float.NaN;
                                return 0;
                            });
            Object upAlways = sCtor.newInstance(alwaysPruneChild, null, axis3, axis8, axis3, null);
            if ((int) h5.invoke(upAlways, emptyCtx, vol, 0, Float.NaN, 0.0F) != vol.maxBlockY()) {
                throw new AssertionError("UpscaleFunction failed to reject NaN minBound against always-pruning child");
            }
            if ((int) h5.invoke(upAlways, emptyCtx, vol, 0, -1.0E-35F, 0.0F) != vol.maxBlockY()) {
                throw new AssertionError("UpscaleFunction failed to reject near-zero minBound against always-pruning child");
            }
            if ((int) h5.invoke(upAlways, emptyCtx, vol, 0, -1.0F, 0.5F) != vol.maxBlockY()) {
                throw new AssertionError("UpscaleFunction failed to reject positive maxBound against always-pruning child");
            }

            // 1. Subnormal overshoot guard: vertices [-5*MIN_VALUE, 0.0F] overshoot to +2*MIN_VALUE under PolymorphicUpscaler
            Object upSubnormal = sCtor.newInstance(makeVertexProxy.apply(-5.0F * Float.MIN_VALUE, 0.0F), null, axis3, axis8, axis3, null);
            if ((int) h5.invoke(upSubnormal, emptyCtx, vol, 0, Float.NEGATIVE_INFINITY, 0.0F) != vol.maxBlockY()) {
                throw new AssertionError("UpscaleFunction pruned subnormal [-5u, 0] vertices that can overshoot > 0");
            }

            // 2. Finite threshold rounding guard: vertices at -0.3F must NOT prune for minBound=-0.3F, MUST prune for minBound=-1.0F
            Object upEdge = sCtor.newInstance(makeVertexProxy.apply(-0.3F, -0.3F), null, axis3, axis8, axis3, null);
            if ((int) h5.invoke(upEdge, emptyCtx, vol, 0, -0.3F, 0.0F) != vol.maxBlockY()) {
                throw new AssertionError("UpscaleFunction pruned coarse vertices right at finite minBound -0.3F");
            }
            if ((int) h5.invoke(upEdge, emptyCtx, vol, 0, -1.0F, 0.0F) >= vol.maxBlockY()) {
                throw new AssertionError("UpscaleFunction failed to prune safe coarse vertices -0.3F for minBound -1.0F");
            }

            // 3. Nested ConstMulSampler infinity-overflow guard & AddSampler -Infinity rejection:
            Class<?> addCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction$AddSampler");
            Class<?> mulCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction$ConstMulSampler");
            java.lang.reflect.Constructor<?> addCtor = addCls.getDeclaredConstructor(dsCls, dsCls, float.class, float.class);
            java.lang.reflect.Constructor<?> mulCtor = mulCls.getDeclaredConstructor(dsCls, float.class);
            addCtor.setAccessible(true);
            mulCtor.setAccessible(true);
            // ConstMulSampler(alwaysPruneChild, 0.25F) under UpscaleFunction(-Infinity): childMinBound=-MAX_VALUE*0.5F / 0.25F overflows -> must NOT prune!
            Object mulUnderflow = mulCtor.newInstance(alwaysPruneChild, 0.25F);
            Object upMulOverflow = sCtor.newInstance(mulUnderflow, null, axis3, axis8, axis3, null);
            if ((int) h5.invoke(upMulOverflow, emptyCtx, vol, 0, Float.NEGATIVE_INFINITY, 0.0F) != vol.maxBlockY()) {
                throw new AssertionError("ConstMulSampler failed to guard finite-to-infinity division overflow under UpscaleFunction");
            }
            // AddSampler with -Infinity left samples on a <=4096-sample coarse volume must enter the scan loop and reject -Infinity
            net.minecraft.world.level.levelgen.densityfunction.DensityVolume smallCoarseVol =
                    new net.minecraft.world.level.levelgen.densityfunction.DensityVolume(5, 49, 5, 0, -64, 0, 4, 8, 4);
            net.minecraft.world.level.levelgen.densityfunction.DensitySampler negInfLeft = makeVertexProxy.apply(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
            net.minecraft.world.level.levelgen.densityfunction.DensitySampler nonConstZeroRight = makeVertexProxy.apply(0.0F, 0.0F);
            Object addNegInf = addCtor.newInstance(negInfLeft, nonConstZeroRight, 0.0F, 0.0F);
            if ((int) h5.invoke(addNegInf, emptyCtx, smallCoarseVol, 0, Float.NEGATIVE_INFINITY, 0.0F) != smallCoarseVol.maxBlockY()) {
                throw new AssertionError("AddSampler accepted -Infinity sample during sky pruning");
            }
            // Same <=4096-sample volume with finite -0.5F left MUST prune (proving AddSampler's scan loop executed)
            Object addSafeSky = addCtor.newInstance(makeVertexProxy.apply(-0.5F, -0.5F), nonConstZeroRight, 0.0F, 0.0F);
            if ((int) h5.invoke(addSafeSky, emptyCtx, smallCoarseVol, 0, Float.NEGATIVE_INFINITY, 0.0F) >= smallCoarseVol.maxBlockY()) {
                throw new AssertionError("AddSampler failed to prune safe finite volume on smallCoarseVol");
            }
            // And normal sky AddSampler (-0.5F left, right in [0, 0]) under UpscaleFunction MUST still prune!
            Object upSafeSky = sCtor.newInstance(addSafeSky, null, axis3, axis8, axis3, null);
                if ((int) h5.invoke(upSafeSky, emptyCtx, vol, 0, -1000000.0F, 0.0F) >= vol.maxBlockY()) {
                    throw new AssertionError("UpscaleFunction + AddSampler failed to prune safe sky volume");
                }
            } catch (Exception e) {
                throw new AssertionError("UpscaleFunction / BinaryFunction sky pruning parity check failed", e);
            }
        }
    }
}
