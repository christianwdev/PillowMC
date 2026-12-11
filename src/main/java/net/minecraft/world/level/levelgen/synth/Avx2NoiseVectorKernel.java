package net.minecraft.world.level.levelgen.synth;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;

/**
 * PillowMC: Bit-exact IEEE-754 256-bit (8-wide AVX2) FloatVector kernel for PerlinNoise / SmearedPerlinNoise
 * and InterpolatedFunction (uses sub/mul/add rather than FMA to preserve 100% bit-for-bit vanilla float parity).
 */
public final class Avx2NoiseVectorKernel implements NoiseVectorOps.Kernel {

    private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;
    private static final FloatVector Y_STEPS_8 = FloatVector.fromArray(SPECIES, new float[] {
        0.0F, 0.125F, 0.25F, 0.375F, 0.5F, 0.625F, 0.75F, 0.875F
    }, 0);

    public Avx2NoiseVectorKernel() {}

    @Override
    public void trilinearLerpAdd(
            float[] raw, int colBase, int sizeY,
            float[] av0, float[] av1, float[] av2, float[] av3,
            float[] av4, float[] av5, float[] av6, float[] av7,
            float[] ySmooth, float fx, float fz, float amplitude) {
        final FloatVector vfx = FloatVector.broadcast(SPECIES, fx);
        final FloatVector vfz = FloatVector.broadcast(SPECIES, fz);
        final FloatVector vamp = FloatVector.broadcast(SPECIES, amplitude);
        final int upper = SPECIES.loopBound(sizeY);

        int i = 0;
        for (; i < upper; i += 8) {
            FloatVector ys = FloatVector.fromArray(SPECIES, ySmooth, i);
            FloatVector a0 = FloatVector.fromArray(SPECIES, av0, i);
            FloatVector a1 = FloatVector.fromArray(SPECIES, av1, i);
            FloatVector a2 = FloatVector.fromArray(SPECIES, av2, i);
            FloatVector a3 = FloatVector.fromArray(SPECIES, av3, i);
            FloatVector a4 = FloatVector.fromArray(SPECIES, av4, i);
            FloatVector a5 = FloatVector.fromArray(SPECIES, av5, i);
            FloatVector a6 = FloatVector.fromArray(SPECIES, av6, i);
            FloatVector a7 = FloatVector.fromArray(SPECIES, av7, i);

            FloatVector x0 = a0.add(vfx.mul(a1.sub(a0)));
            FloatVector x1 = a2.add(vfx.mul(a3.sub(a2)));
            FloatVector x2 = a4.add(vfx.mul(a5.sub(a4)));
            FloatVector x3 = a6.add(vfx.mul(a7.sub(a6)));

            FloatVector y0 = x0.add(ys.mul(x1.sub(x0)));
            FloatVector y1 = x2.add(ys.mul(x3.sub(x2)));
            FloatVector res = y0.add(vfz.mul(y1.sub(y0))).mul(vamp);

            FloatVector cur = FloatVector.fromArray(SPECIES, raw, colBase + i);
            cur.add(res).intoArray(raw, colBase + i);
        }
        for (; i < sizeY; ++i) {
            float ys = ySmooth[i];
            float a0 = av0[i];
            float a2 = av2[i];
            float a4 = av4[i];
            float a6 = av6[i];
            float x0 = a0 + fx * (av1[i] - a0);
            float x1 = a2 + fx * (av3[i] - a2);
            float x2 = a4 + fx * (av5[i] - a4);
            float x3 = a6 + fx * (av7[i] - a6);
            float y0 = x0 + ys * (x1 - x0);
            float y1 = x2 + ys * (x3 - x2);
            raw[colBase + i] += amplitude * (y0 + fz * (y1 - y0));
        }
    }

    @Override
    public void fillCell8(float[] out, int outBase, float v0, float v1) {
        FloatVector vv0 = FloatVector.broadcast(SPECIES, v0);
        FloatVector vd = FloatVector.broadcast(SPECIES, v1 - v0);
        vv0.add(Y_STEPS_8.mul(vd)).intoArray(out, outBase);
    }
}
