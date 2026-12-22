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

    private static void idleWorkers() throws Exception {
        var cache = new net.minecraft.util.IdleScratch<>(() -> new int[16]);
        int[] first = cache.get();
        first[0] = 13;
        // The overflow is shared across threads. Expiring the slot must not
        // clear a queue still held by an operation that started before the sweep.
        var shared = net.minecraft.util.IdleScratch.shared(java.util.concurrent.ConcurrentLinkedQueue<Integer>::new);
        var queue = shared.get();
        java.util.stream.IntStream.range(0, 1024).parallel().forEach(i -> {
            if (shared.get() != queue) throw new AssertionError("Split active overflow");
            shared.get().offer(i);
        });
        var pool = DensityBufferArena.GLOBAL;
        var held = pool.acquire(4096);
        held.rawValues()[0] = 73;
        var returned = pool.acquire(4096);
        returned.close();
        for (int i = 0; i < 4; i++) {
            net.minecraft.util.IdleScratch.sweep();
            if (cache.get() != first) throw new AssertionError("Active cache evicted");
        }
        if (shared.get() == queue || !shared.get().isEmpty() || queue.size() != 1024)
            throw new AssertionError("Overflow expired unsafely");
        if (held.rawValues()[0] != 73) throw new AssertionError("Active values modified");
        var other = pool.acquire(4096);
        if (other == held || other == returned) throw new AssertionError("Expired or checked out buffer reused");
        other.close();
        held.close();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var all = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 1; t <= 8; t++) {
                int owner = t;
                all.add(workers.submit(() -> {
                    for (int i = 0; i < 10000; i++) {
                        int[] a = cache.get();
                        if (a[0] != 0 && a[0] != owner) throw new AssertionError("Worker alias");
                        a[0] = owner;
                        try (var outer = pool.acquire(96); var inner = pool.acquire(96)) {
                            if (outer == inner) throw new AssertionError("Aliased scratch");
                            outer.rawValues()[0] = i;
                            inner.rawValues()[0] = -1;
                            if (outer.rawValues()[0] != i) throw new AssertionError("Mutable alias");
                        }
                    }
                }));
            }
            for (int i = 0; i < 500; i++) net.minecraft.util.IdleScratch.sweep();
            for (var job : all) job.get();
        }
        if (cache.get() == first || first[0] != 13) throw new AssertionError("Idle detachment");
    }

    private static float noise(int x, int y, int z) {
        return Float.intBitsToFloat(0x3f800000 | ((x * 73428767 ^ y * 912931 ^ z * 42317861) * 0x9E3779B1 >>> 9));
    }

    /** Border columns taken from neighbours must match a full sample, and chunk-specific values must never be shared. */
    private static void sharedEdges() {
        var beard = net.minecraft.util.context.ContextKey.<DensitySampler>vanilla("beardifier");
        var sampled = new java.util.concurrent.atomic.AtomicLong();
        for (boolean cached : new boolean[]{false, true}) {
            var chunkSpecific = new ContextBoundSampler(beard, new Constant(0));
            DensitySampler inner = cached ? new CachingDensitySampler(0, chunkSpecific) : chunkSpecific;
            var input = new DensitySampler() {
                public float sampleValue(SamplerContext c, int x, int y, int z) { throw new AssertionError("Unexpected point"); }
                public void sampleVolume(SamplerContext c, DensityBuffer out, DensityVolume v) {
                    sampled.addAndGet(v.sizeX() * v.sizeZ());
                    inner.sampleVolume(c, out, v);
                    for (int x = 0; x < v.sizeX(); x++) for (int z = 0; z < v.sizeZ(); z++) for (int y = 0; y < v.sizeY(); y++) {
                        int i = v.indexUnchecked(x, y, z);
                        out.set(i, out.get(i) + noise(v.blockX(x), v.blockY(y), v.blockZ(z)));
                    }
                    // Stay above the cost limit below which grids are not shared.
                    for (long end = System.nanoTime() + 60_000; System.nanoTime() < end; ) Thread.onSpinWait();
                }
            };
            var edges = new CoarseEdgeCache();
            var random = new java.util.Random(7);
            sampled.set(0);
            for (int n = 0; n < 3000; n++) {
                // Wraps around the table, and mixes heights so that short entries cannot serve taller grids.
                int cx = random.nextInt(12) - 6 + random.nextInt(2) * 32, cz = random.nextInt(12) - 6;
                boolean specific = n >= 2000 && n % 3 == 0;
                float add = specific ? 1 + n : 0;
                var fields = net.minecraft.util.context.ContextMap.builder();
                if (specific) fields.set(beard, new Constant(add));
                var context = SamplerContext.builder().setUserFields(fields.build()).enableCaches().shareEdges(edges).build();
                // The chunk-specific value is often read, and cached, before the shared grid is sampled.
                var volume = new DensityVolume(5, n % 5 == 0 ? 33 : 49, 5, cx * 16, -64, cz * 16, 4, 8, 4);
                if (specific) {
                    // Half the time the neighbours' plain copies are there, and must not be used.
                    if (n % 4 < 2) edges = new CoarseEdgeCache();
                    context = SamplerContext.builder().setUserFields(fields.build()).enableCaches().shareEdges(edges).build();
                    if (n % 2 == 0) inner.sampleVolume(context, DensityBuffer.createUnpooled(volume.size()), volume);
                }
                float[] got = context.getOrSampleCoarse(input, volume);
                for (int x = 0; x < 5; x++) for (int z = 0; z < 5; z++) for (int y = 0; y < volume.sizeY(); y++) {
                    float want = add + noise(volume.blockX(x), volume.blockY(y), volume.blockZ(z));
                    if (Float.floatToRawIntBits(got[volume.indexUnchecked(x, y, z)]) != Float.floatToRawIntBits(want))
                        throw new AssertionError("Shared edge differs at " + x + "," + y + "," + z + " in round " + n);
                }
                context.releaseCachedBuffers();
                if (specific && n % 4 < 2) {
                    // The next chunk is a neighbour without the field: it must not see any of those values.
                    var next = SamplerContext.builder().enableCaches().shareEdges(edges).build();
                    long before = sampled.get();
                    next.getOrSampleCoarse(input, new DensityVolume(5, 33, 5, cx * 16 + 16, -64, cz * 16, 4, 8, 4));
                    if (sampled.get() - before != 25) throw new AssertionError("Chunk-specific values were shared");
                    next.releaseCachedBuffers();
                }
                if (n == 1999 && sampled.get() >= 2000 * 25 * 0.9) throw new AssertionError("Edges were not shared: " + sampled.get());
            }
        }
        // Asking about a chunk-specific value counts as using it, even if the answer makes sampling unnecessary.
        var answers = new DensitySampler() {
            public float sampleValue(SamplerContext c, int x, int y, int z) { return 0; }
            public void sampleVolume(SamplerContext c, DensityBuffer out, DensityVolume v) { out.fill(0); }
            public int checkRangeCoarse(SamplerContext c, DensityVolume v, float min, float max) { return 1; }
        };
        var asked = SamplerContext.builder().setUserFields(net.minecraft.util.context.ContextMap.builder().set(beard, answers).build())
                .enableCaches().shareEdges(new CoarseEdgeCache()).build();
        new ContextBoundSampler(beard, new Constant(0)).checkRangeCoarse(asked, VOLUME, 0, 1);
        if (!asked.usesChunkFields()) throw new AssertionError("A range check on a chunk-specific value went unnoticed");
        System.out.println("Verified shared noise edges");
    }

    public static void main(String[] args) throws Exception {
        idleWorkers();
        sharedEdges();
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
