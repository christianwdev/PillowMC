package net.minecraft.world.level.levelgen.densityfunction;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Exercise nested coarse sampling, eviction, error cleanup and end-of-chunk release. */
public final class VerifyDensityBuffers {
    private static final DensityVolume VOLUME = new DensityVolume(4, 4, 4, 0, 0, 0, 1, 1, 1);

    private record Constant(float value) implements DensitySampler {
        public float sampleValue(SamplerContext context, int x, int y, int z) { return value; }
        public void sampleVolume(SamplerContext context, DensityBuffer out, DensityVolume volume) {
            out.fill(value);
        }
    }

    public static void main(String[] args) {
        Set<ScopedDensityBuffer> live = Collections.newSetFromMap(new IdentityHashMap<>());
        var arena = new DensityBufferArena() {
            public ScopedDensityBuffer acquire(int size) {
                var buf = new ScopedDensityBuffer(this, size, size);
                if (!live.add(buf)) throw new AssertionError("Active buffer acquired twice");
                return buf;
            }
            public void release(ScopedDensityBuffer buf) {
                if (!live.remove(buf)) throw new AssertionError("Duplicate release");
            }
        };
        var context = SamplerContext.builder().enableCaches().useBufferArena(arena).build();
        var out = DensityBuffer.createUnpooled(VOLUME.size());
        var nested = new DensitySampler() {
            public float sampleValue(SamplerContext c, int x, int y, int z) { return 7; }
            public void sampleVolume(SamplerContext c, DensityBuffer buf, DensityVolume volume) {
                float[] child = c.getOrSampleCoarse(new Constant(7), volume);
                if (child == buf.rawValues()) throw new AssertionError("Aliased child");
                buf.fill(child[0]);
            }
        };
        var failure = new IllegalArgumentException("expected sampler failure");
        var broken = new DensitySampler() {
            public float sampleValue(SamplerContext c, int x, int y, int z) { throw failure; }
            public void sampleVolume(SamplerContext c, DensityBuffer buf, DensityVolume volume) { throw failure; }
        };
        for (int n = 0; n < 1000; n++) {
            context.sampleVolumeCached(0, new Constant(n), out, VOLUME);
            if (out.get(0) != n) throw new AssertionError("Stale volume");
            context.getOrSampleCoarse(new Constant(2), VOLUME);
            context.getOrSampleCoarse(new Constant(3), VOLUME);
            float[] result = context.getOrSampleCoarse(nested, VOLUME);
            if (result[0] != 7 || result != context.getOrSampleCoarse(nested, VOLUME) || live.size() != 3) {
                throw new AssertionError("Nested cache ownership");
            }
            try {
                context.getOrSampleCoarse(broken, VOLUME);
                throw new AssertionError("Missed coarse sampler failure");
            } catch (IllegalArgumentException expected) {
                if (expected != failure || live.size() != 3) throw new AssertionError("Coarse buffer leak");
            }
            try {
                context.sampleVolumeCached(1, broken, out, VOLUME);
                throw new AssertionError("Missed volume sampler failure");
            } catch (IllegalArgumentException expected) {
                if (expected != failure || live.size() != 3) throw new AssertionError("Volume buffer leak");
            }
            context.releaseCachedBuffers();
            context.releaseCachedBuffers();
            if (!live.isEmpty()) throw new AssertionError("Leaked buffers");
        }
        System.out.println("Verified 1000 nested density cache lifetimes");
    }
}
