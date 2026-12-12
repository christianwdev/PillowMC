package net.minecraft.world.level.levelgen.synth;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;

/**
 * Vector API noise kernels. Keep each subtraction, multiplication and addition
 * separate to preserve the scalar rounding order. The class name predates width selection.
 */
public final class Avx2NoiseVectorKernel implements NoiseVectorOps.Kernel {

    private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;
    private static final VectorSpecies<Float> CELL = FloatVector.SPECIES_256;
    private static final FloatVector Y_STEPS_8 = FloatVector.fromArray(CELL, new float[] {
        0.0F, 0.125F, 0.25F, 0.375F, 0.5F, 0.625F, 0.75F, 0.875F
    }, 0);

    public Avx2NoiseVectorKernel() {}

    // PerlinNoise rounds each run down to complete vectors. A vector may
    // never straddle the next run, which has different lattice corners.
    static void addRun(float[] raw, int base, int start, int end, float[] frac, float[] smooth,
            float fx, float fz, float amplitude, float f1, float f2, float f3, float f4,
            float f5, float f6, float f7, float f8, float f9, float f10, float f11, float f12,
            float f13, float f14, float f15, float f16) {
        for (int i = start; i < end; i += SPECIES.length()) {
            FloatVector y = FloatVector.fromArray(SPECIES, frac, i);
            FloatVector ys = FloatVector.fromArray(SPECIES, smooth, i);
            FloatVector ym1 = y.sub(1.0F);
            FloatVector a0 = y.mul(f9).add(f1);
            FloatVector a1 = y.mul(f10).add(f2);
            FloatVector a2 = ym1.mul(f11).add(f3);
            FloatVector a3 = ym1.mul(f12).add(f4);
            FloatVector a4 = y.mul(f13).add(f5);
            FloatVector a5 = y.mul(f14).add(f6);
            FloatVector a6 = ym1.mul(f15).add(f7);
            FloatVector a7 = ym1.mul(f16).add(f8);
            FloatVector x0 = a0.add(a1.sub(a0).mul(fx));
            FloatVector x1 = a2.add(a3.sub(a2).mul(fx));
            FloatVector x2 = a4.add(a5.sub(a4).mul(fx));
            FloatVector x3 = a6.add(a7.sub(a6).mul(fx));
            FloatVector y0 = x0.add(ys.mul(x1.sub(x0)));
            FloatVector y1 = x2.add(ys.mul(x3.sub(x2)));
            FloatVector value = y0.add(y1.sub(y0).mul(fz)).mul(amplitude);
            FloatVector.fromArray(SPECIES, raw, base + i).add(value).intoArray(raw, base + i);
        }
    }

    // An eight-lane JVM uses addRun8 for the entire run. Keeping its fixed
    // stride lets HotSpot inline the loop on JDK 25. Wider JVMs use it for tails.
    static int preferredPrefix(int count) {
        return SPECIES.length() == 8 ? 0 : SPECIES.loopBound(count);
    }

    // Keep this specialization separate. A shared helper taking a variable
    // species boxes vectors when HotSpot declines to inline it.
    static void addRun8(float[] raw, int base, int start, int end, float[] frac, float[] smooth,
            float fx, float fz, float amplitude, float f1, float f2, float f3, float f4,
            float f5, float f6, float f7, float f8, float f9, float f10, float f11, float f12,
            float f13, float f14, float f15, float f16) {
        for (int i = start; i < end; i += 8) {
            FloatVector y = FloatVector.fromArray(CELL, frac, i);
            FloatVector ys = FloatVector.fromArray(CELL, smooth, i);
            FloatVector ym1 = y.sub(1.0F);
            FloatVector a0 = y.mul(f9).add(f1);
            FloatVector a1 = y.mul(f10).add(f2);
            FloatVector a2 = ym1.mul(f11).add(f3);
            FloatVector a3 = ym1.mul(f12).add(f4);
            FloatVector a4 = y.mul(f13).add(f5);
            FloatVector a5 = y.mul(f14).add(f6);
            FloatVector a6 = ym1.mul(f15).add(f7);
            FloatVector a7 = ym1.mul(f16).add(f8);
            FloatVector x0 = a0.add(a1.sub(a0).mul(fx));
            FloatVector x1 = a2.add(a3.sub(a2).mul(fx));
            FloatVector x2 = a4.add(a5.sub(a4).mul(fx));
            FloatVector x3 = a6.add(a7.sub(a6).mul(fx));
            FloatVector y0 = x0.add(ys.mul(x1.sub(x0)));
            FloatVector y1 = x2.add(ys.mul(x3.sub(x2)));
            FloatVector value = y0.add(y1.sub(y0).mul(fz)).mul(amplitude);
            FloatVector.fromArray(CELL, raw, base + i).add(value).intoArray(raw, base + i);
        }
    }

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
        for (; i < upper; i += SPECIES.length()) {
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
        // A cell is always eight floats, independent of the preferred CPU width.
        FloatVector vv0 = FloatVector.broadcast(CELL, v0);
        FloatVector vd = FloatVector.broadcast(CELL, v1 - v0);
        vv0.add(Y_STEPS_8.mul(vd)).intoArray(out, outBase);
        out[outBase] = v0; // Match the scalar endpoint, including negative zero.
    }
}
