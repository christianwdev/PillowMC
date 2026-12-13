package dev.pillowmc.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkWorldgenLock;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/**
 * Verifies Milestone 16 worldgen scaling primitives:
 * 1. DataLayer.mergeMaxFrom 64-bit SWAR nibble-max parity across all representations (empty, uniform, dense, compact).
 * 2. IOWorker / RegionFileStorage.isDefinitelyAbsent linearizability across missing regions, pending writes, flushed chunks, and deletions.
 * 3. ChunkWorldgenLock intrusive waiter/ready chains under heavy concurrent r=0 and r=1 contention (zero overlaps, zero lost wakeups).
 */
public final class VerifyWorldgenScaling {

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        verifyDataLayerMergeMax();
        verifyIsDefinitelyAbsent();
        verifyChunkWorldgenLockStress();
        System.out.println("WORLDGEN_SCALING_OK");
    }

    private static void verifyDataLayerMergeMax() {
        Random rng = new Random(0x16_5CA1E1L);

        // 1. Exhaustive random dense-vs-dense SWAR nibble-max check (200 trials x 4096 nibbles)
        for (int t = 0; t < 200; t++) {
            byte[] aBytes = new byte[2048];
            byte[] bBytes = new byte[2048];
            rng.nextBytes(aBytes);
            rng.nextBytes(bBytes);
            DataLayer a = new DataLayer(aBytes.clone());
            DataLayer b = new DataLayer(bBytes.clone());
            DataLayer refA = new DataLayer(aBytes.clone());
            a.mergeMaxFrom(b);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int exp = Math.max(refA.get(x, y, z), b.get(x, y, z));
                        int got = a.get(x, y, z);
                        if (got != exp) {
                            throw new AssertionError("Dense mergeMax mismatch at trial " + t + " (" + x + "," + y + "," + z + "): exp=" + exp + " got=" + got);
                        }
                    }
                }
            }
        }

        // 2. Uniform / empty / full-15 / compact fromStorage combinations
        byte[] denseBytes = new byte[2048];
        for (int i = 0; i < 2048; i++) {
            denseBytes[i] = (byte) ((i & 15) | (((i * 7) & 15) << 4));
        }
        // Compact trimmed & indexed DataLayers
        byte[] trimmedSrc = new byte[2048];
        for (int i = 512; i < 768; i++) trimmedSrc[i] = (byte) 0xA5;
        DataLayer compactTrimmed = DataLayer.fromStorage(trimmedSrc);

        byte[] indexedSrc = new byte[2048];
        for (int row = 0; row < 256; row++) {
            byte v = (row & 1) == 0 ? (byte) 0x3C : (byte) 0xD2;
            for (int k = 0; k < 8; k++) indexedSrc[row * 8 + k] = v;
        }
        DataLayer compactIndexed = DataLayer.fromStorage(indexedSrc);

        DataLayer[] candidates = {
            new DataLayer(0),
            new DataLayer(7),
            new DataLayer(15),
            new DataLayer(denseBytes.clone()),
            compactTrimmed,
            compactIndexed
        };

        for (int i = 0; i < candidates.length; i++) {
            for (int j = 0; j < candidates.length; j++) {
                DataLayer dst = cloneLayer(candidates[i]);
                DataLayer src = cloneLayer(candidates[j]);
                DataLayer refDst = cloneLayer(candidates[i]);
                dst.mergeMaxFrom(src);
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            int exp = Math.max(refDst.get(x, y, z), src.get(x, y, z));
                            int got = dst.get(x, y, z);
                            if (got != exp) {
                                throw new AssertionError("Combo (" + i + "," + j + ") mismatch at (" + x + "," + y + "," + z + "): exp=" + exp + " got=" + got);
                            }
                        }
                    }
                }
            }
        }
    }

    private static DataLayer cloneLayer(DataLayer orig) {
        if (orig.isEmpty()) return new DataLayer(0);
        if (orig.isDefinitelyFilledWith(15)) return new DataLayer(15);
        if (orig.isDefinitelyFilledWith(7)) return new DataLayer(7);
        return DataLayer.fromStorage(orig.copyData());
    }

    private static void verifyIsDefinitelyAbsent() throws Exception {
        Path tmp = Files.createTempDirectory("pillow-m16-io-");
        try {
            RegionStorageInfo info = new RegionStorageInfo("test", Level.OVERWORLD, "region");
            try (IOWorker worker = new IOWorker(info, tmp, false) {}) {
                ChunkPos p0 = new ChunkPos(0, 0);
                ChunkPos p1 = new ChunkPos(1, 0);
                ChunkPos pFar = new ChunkPos(64, 64);

                // Uncached region -> must NOT claim absent yet
                if (worker.isDefinitelyAbsent(p0)) {
                    throw new AssertionError("Uncached region should not report definitely absent");
                }
                // After first read miss, missing region is cached as Optional.empty() -> definitely absent
                if (worker.loadAsync(p0).join().isPresent()) {
                    throw new AssertionError("Missing chunk unexpectedly present");
                }
                if (!worker.isDefinitelyAbsent(p0) || !worker.isDefinitelyAbsent(p1)) {
                    throw new AssertionError("Cached missing region should report definitely absent");
                }
                if (worker.isDefinitelyAbsent(pFar)) {
                    throw new AssertionError("Uncached far region should not report definitely absent");
                }

                // Queue a write -> MUST immediately stop reporting absent while pending AND after flush
                CompoundTag tag = new CompoundTag();
                tag.putInt("DataVersion", 4786);
                tag.putInt("xPos", 0);
                tag.putInt("zPos", 0);
                CompletableFuture<Void> storeFut = worker.store(p0, tag);
                if (worker.isDefinitelyAbsent(p0)) {
                    throw new AssertionError("Pending write must not report definitely absent");
                }
                storeFut.join();
                worker.synchronize(true).join();

                if (worker.isDefinitelyAbsent(p0)) {
                    throw new AssertionError("Flushed chunk must not report definitely absent");
                }
                if (!worker.isDefinitelyAbsent(p1)) {
                    throw new AssertionError("Unwritten sibling slot in open RegionFile should report definitely absent");
                }
                CompoundTag loaded = worker.loadAsync(p0).join().orElseThrow();
                if (loaded.getIntOr("DataVersion", -1) != 4786) {
                    throw new AssertionError("Round-trip DataVersion mismatch");
                }

                // Delete chunk -> must report absent again after flush
                worker.store(p0, (CompoundTag) null).join();
                worker.synchronize(true).join();
                if (!worker.isDefinitelyAbsent(p0)) {
                    throw new AssertionError("Deleted chunk should report definitely absent after flush");
                }
                if (worker.loadAsync(p0).join().isPresent()) {
                    throw new AssertionError("Deleted chunk unexpectedly loaded");
                }

                // H4 check: failed replacement write must NOT lose or hide prior pending write!
                CompoundTag goodTag = new CompoundTag();
                goodTag.putInt("DataVersion", 4786);
                goodTag.putInt("marker", 999);
                CompletableFuture<Void> w1 = worker.store(p0, goodTag);
                CompletableFuture<Void> w2 = worker.store(p0, () -> {
                    throw new RuntimeException("simulated replacement supplier failure");
                });
                if (worker.isDefinitelyAbsent(p0)) {
                    throw new AssertionError("Failed replacement write must not expose false absence");
                }
                try {
                    w2.join();
                    throw new AssertionError("Expected w2 to fail");
                } catch (Exception expected) {}
                w1.join();
                worker.synchronize(true).join();
                CompoundTag survived = worker.loadAsync(p0).join().orElseThrow();
                if (survived.getIntOr("marker", -1) != 999) {
                    throw new AssertionError("Prior pending write lost after replacement supplier failure!");
                }
            }
        } finally {
            try (var s = Files.walk(tmp)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void verifyChunkWorldgenLockStress() throws Exception {
        ChunkWorldgenLock lock = new ChunkWorldgenLock();
        final int grid = 6; // coords 0..5, padded to -1..6 -> 8x8
        final int span = grid + 2;
        final AtomicInteger[] cellState = new AtomicInteger[span * span];
        for (int i = 0; i < cellState.length; i++) cellState[i] = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            int totalOps = 3000;
            List<CompletableFuture<?>> futures = new ArrayList<>(totalOps);
            Random rng = new Random(0x16_10C4L);
            for (int i = 0; i < totalOps; i++) {
                final int cx = rng.nextInt(grid);
                final int cz = rng.nextInt(grid);
                final int radius = rng.nextBoolean() ? 1 : 0;
                final boolean write = rng.nextInt(3) == 0;
                CompletableFuture<?> f = write
                        ? lock.runWithWriteLock(cx, cz, radius, pool, () -> {
                            for (int x = cx - radius; x <= cx + radius; x++) {
                                for (int z = cz - radius; z <= cz + radius; z++) {
                                    int prev = cellState[(z + 1) * span + (x + 1)].getAndAdd(-1000);
                                    if (prev != 0) throw new AssertionError("Write overlap! prev=" + prev);
                                }
                            }
                            Thread.yield();
                            for (int x = cx - radius; x <= cx + radius; x++) {
                                for (int z = cz - radius; z <= cz + radius; z++) {
                                    int after = cellState[(z + 1) * span + (x + 1)].addAndGet(1000);
                                    if (after != 0) throw new AssertionError("Write corrupt on release! after=" + after);
                                }
                            }
                            return null;
                        })
                        : lock.runWithReadLock(cx, cz, radius, pool, () -> {
                            for (int x = cx - radius; x <= cx + radius; x++) {
                                for (int z = cz - radius; z <= cz + radius; z++) {
                                    int now = cellState[(z + 1) * span + (x + 1)].incrementAndGet();
                                    if (now <= 0) throw new AssertionError("Read overlapped writer! now=" + now);
                                }
                            }
                            Thread.yield();
                            for (int x = cx - radius; x <= cx + radius; x++) {
                                for (int z = cz - radius; z <= cz + radius; z++) {
                                    int now = cellState[(z + 1) * span + (x + 1)].decrementAndGet();
                                    if (now < 0) throw new AssertionError("Read corrupt on release! now=" + now);
                                }
                            }
                            return null;
                        });
                futures.add(f);
            }
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
            for (AtomicInteger c : cellState) {
                if (c.get() != 0) {
                    throw new AssertionError("Non-zero cell state after lock stress: " + c.get());
                }
            }

            // M4 check: rejected executor submission must release spatial lock so subsequent tasks succeed
            java.util.concurrent.Executor rejecting = r -> { throw new java.util.concurrent.RejectedExecutionException("test reject"); };
            CompletableFuture<?> rejected = lock.runWithWriteLock(2, 2, 1, rejecting, () -> null);
            if (!rejected.isCompletedExceptionally()) {
                throw new AssertionError("Rejected task should complete exceptionally");
            }
            lock.runWithWriteLock(2, 2, 1, pool, () -> null).get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
