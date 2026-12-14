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
}
