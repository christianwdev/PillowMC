package net.minecraft.world.level.chunk.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.visitors.CollectToTag;
import net.minecraft.util.IdleScratch;
import net.minecraft.world.level.ChunkPos;

/** Hold the writer while issuing reads from the caller in a temporary region. */
public final class VerifyPendingWrites {
    private static CompoundTag version(int id) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("version", id);
        return tag;
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Path path = Files.createTempDirectory("pillow-io-");
        try {
            verify(path);
            verifyConcurrentRegionEviction(path);
            verifyIdleScratchEpochs();
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
            try (var walk = Files.walk(path)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void verify(Path path) throws Exception {
        RegionStorageInfo info = new RegionStorageInfo("test", null, "chunk");
        ChunkPos pos = new ChunkPos(-1, 42);
        try (IOWorker worker = new IOWorker(info, path, false)) {
            await(worker.store(pos, version(1)));
            var release = new CompletableFuture<Void>();
            var entered = new CompletableFuture<Void>();
            var save = worker.storePrecompressed(pos, () -> {
                entered.complete(null);
                release.join();
                CompoundTag tag = version(2);
                byte[] pre = RegionFile.tryCompressChunk(tag);
                // Exercise tagless precompressed PendingStore (must inflate on intervening load/scan)
                return new IOWorker.PrecompressedChunk(pre != null ? null : tag, pre);
            });
            try {
                await(entered);
                var load = worker.loadAsync(pos);
                var visitor = new CollectToTag();
                var scan = worker.scanChunk(pos, visitor);
                // An unrelated read must be able to complete while the writer is paused.
                await(worker.loadAsync(new ChunkPos(2, 42)));
                if (load.isDone() || scan.isDone()) throw new AssertionError("Read bypassed a queued save");
                var latest = worker.store(pos, version(3));
                // Cancelling a wait must not hide the queued data from later readers.
                if (!latest.cancel(false)) throw new AssertionError("Write completed while the writer was paused");
                var second = worker.loadAsync(pos);
                release.complete(null);
                await(scan);
                if (!version(2).equals(await(load).orElseThrow()) || !version(2).equals(visitor.getResult())) {
                    throw new AssertionError("Lost the snapshot between two writes");
                }
                if (!version(3).equals(await(second).orElseThrow())) throw new AssertionError("Stale second read");
                await(save);
                await(worker.synchronize(true));
            } finally {
                release.complete(null);
            }
        }
        try (IOWorker worker = new IOWorker(info, path, false)) {
            if (!version(3).equals(await(worker.loadAsync(pos)).orElseThrow())) throw new AssertionError("Stale disk read");
            var diskScan = new CollectToTag();
            await(worker.scanChunk(pos, diskScan));
            if (!version(3).equals(diskScan.getResult())) throw new AssertionError("Disk scanChunkNbt mismatch");
            // Verify tagless precompressed write persists to disk and reads/scans back cleanly
            CompoundTag v4 = version(4);
            byte[] pre4 = RegionFile.tryCompressChunk(v4);
            await(worker.storePrecompressed(pos, () -> new IOWorker.PrecompressedChunk(pre4 != null ? null : v4, pre4)));
            await(worker.synchronize(true));
        }
        try (IOWorker worker = new IOWorker(info, path, false)) {
            if (!version(4).equals(await(worker.loadAsync(pos)).orElseThrow())) throw new AssertionError("Tagless precompressed disk read mismatch");
            var delete = worker.store(pos, IOWorker.STORE_EMPTY);
            if (await(worker.loadAsync(pos)).isPresent()) throw new AssertionError("Pending deletion ignored");
            await(delete);
            await(worker.synchronize(true));
        }
        try (IOWorker worker = new IOWorker(info, path, false)) {
            if (await(worker.loadAsync(pos)).isPresent()) throw new AssertionError("Deleted chunk reappeared on disk");
        }
        System.out.println("Pending loads, scans, overwrites, cancellation, flush, reopen and deletion passed");
    }

    private static void verifyConcurrentRegionEviction(Path root) throws Exception {
        Path evictDir = Files.createDirectories(root.resolve("evict"));
        RegionStorageInfo info = new RegionStorageInfo("evict", null, "chunk");
        int regionCount = 272; // Exceeds MAX_CACHE_SIZE (256) to force active LRU evictions & closes
        try (RegionFileStorage storage = new RegionFileStorage(info, evictDir, false)) {
            for (int r = 0; r < regionCount; r++) {
                ChunkPos cp = new ChunkPos(r << 5, 0);
                CompoundTag tag = version(1000 + r);
                storage.writePrecompressed(cp, null, RegionFile.tryCompressChunk(tag));
            }
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<?>> futures = new ArrayList<>(8);
                for (int t = 0; t < 8; t++) {
                    final int tid = t;
                    futures.add(pool.submit(() -> {
                        try {
                            for (int i = 0; i < 600; i++) {
                                // Alternate hot regions (0..7) and sweeping regions (0..271) to trigger eviction races
                                int r = (i % 3 == 0) ? (tid & 7) : ((i * 17 + tid * 31) % regionCount);
                                ChunkPos cp = new ChunkPos(r << 5, 0);
                                CompoundTag expected = version(1000 + r);
                                if ((i & 1) == 0) {
                                    CompoundTag actual = storage.read(cp);
                                    if (!expected.equals(actual)) {
                                        throw new AssertionError("Eviction read mismatch at region " + r + ": " + actual);
                                    }
                                } else {
                                    CollectToTag vis = new CollectToTag();
                                    storage.scanChunk(cp, vis);
                                    if (!expected.equals(vis.getResult())) {
                                        throw new AssertionError("Eviction scan mismatch at region " + r + ": " + vis.getResult());
                                    }
                                }
                            }
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static void verifyIdleScratchEpochs() {
        IdleScratch<Object> fast = new IdleScratch<>(Object::new);
        IdleScratch<Object> slow = new IdleScratch<>(Object::new, 10);
        Object a = fast.get();
        Object b = slow.get();
        Object replacement = new Object();
        fast.set(replacement);
        if (fast.get() != replacement) throw new AssertionError("IdleScratch.set failed");
        for (int i = 0; i < 4; i++) IdleScratch.sweep();
        if (fast.get() == replacement) throw new AssertionError("3-epoch IdleScratch did not sweep");
        if (slow.get() != b) throw new AssertionError("10-epoch IdleScratch swept too early");
        for (int i = 0; i < 11; i++) IdleScratch.sweep();
        if (slow.get() == b) throw new AssertionError("10-epoch IdleScratch did not sweep after 11 epochs");
    }
}
