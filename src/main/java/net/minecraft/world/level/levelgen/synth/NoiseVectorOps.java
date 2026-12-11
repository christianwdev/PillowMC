package net.minecraft.world.level.levelgen.synth;

/**
 * PillowMC: Optional JDK 25 Vector API (256-bit AVX2 FloatVector) dispatch for noise & density kernels.
 * Loads Avx2NoiseVectorKernel reflectively so plain `java -jar spigot.jar` works with zero extra JVM flags,
 * while `--add-modules jdk.incubator.vector` automatically activates 8-wide SIMD acceleration.
 */
public final class NoiseVectorOps {

    public interface Kernel {
        void trilinearLerpAdd(
                float[] raw, int colBase, int sizeY,
                float[] av0, float[] av1, float[] av2, float[] av3,
                float[] av4, float[] av5, float[] av6, float[] av7,
                float[] ySmooth, float fx, float fz, float amplitude);

        void fillCell8(
                float[] out, int outBase,
                float v0, float v1);
    }

    private static final Kernel KERNEL = initKernel();
    public static final boolean AVX2_ACTIVE = !(KERNEL instanceof ScalarKernel);

    private static Kernel initKernel() {
        try {
            Class<?> cls = Class.forName("net.minecraft.world.level.levelgen.synth.Avx2NoiseVectorKernel");
            Kernel k = (Kernel) cls.getDeclaredConstructor().newInstance();
            // Smoke-test species availability
            float[] dummy = new float[8];
            k.fillCell8(dummy, 0, 0.0F, 1.0F);
            return k;
        } catch (Throwable ignored) {
            return new ScalarKernel();
        }
    }

    private NoiseVectorOps() {}

    public static void trilinearLerpAdd(
            float[] raw, int colBase, int sizeY,
            float[] av0, float[] av1, float[] av2, float[] av3,
            float[] av4, float[] av5, float[] av6, float[] av7,
            float[] ySmooth, float fx, float fz, float amplitude) {
        KERNEL.trilinearLerpAdd(raw, colBase, sizeY, av0, av1, av2, av3, av4, av5, av6, av7, ySmooth, fx, fz, amplitude);
    }

    public static void fillCell8(float[] out, int outBase, float v0, float v1) {
        KERNEL.fillCell8(out, outBase, v0, v1);
    }

    private static final class ScalarKernel implements Kernel {
        @Override
        public void trilinearLerpAdd(
                float[] raw, int colBase, int sizeY,
                float[] av0, float[] av1, float[] av2, float[] av3,
                float[] av4, float[] av5, float[] av6, float[] av7,
                float[] ySmooth, float fx, float fz, float amplitude) {
            for (int i = 0; i < sizeY; ++i) {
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
            float d = v1 - v0;
            out[outBase] = v0;
            out[outBase + 1] = v0 + 0.125F * d;
            out[outBase + 2] = v0 + 0.25F * d;
            out[outBase + 3] = v0 + 0.375F * d;
            out[outBase + 4] = v0 + 0.5F * d;
            out[outBase + 5] = v0 + 0.625F * d;
            out[outBase + 6] = v0 + 0.75F * d;
            out[outBase + 7] = v0 + 0.875F * d;
        }
    }
}
