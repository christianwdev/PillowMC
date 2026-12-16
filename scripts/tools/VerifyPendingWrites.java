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
            verifyInterleavedBatchAndBacklogDrain(path);
            verifyRegionFileBatchCoalescing(path);
            verifyTrackWriteNoUnloadingPin();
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

    private static void verifyInterleavedBatchAndBacklogDrain(Path root) throws Exception {
        Path dir = Files.createDirectories(root.resolve("interleaved"));
        RegionStorageInfo info = new RegionStorageInfo("interleaved", null, "chunk");
        int regions = 4;
        int perRegion = 80; // 320 total > BACKLOG_TOTAL_FLUSH_THRESHOLD (256) and 80 > BACKLOG_REGION_FLUSH_THRESHOLD (64)
        java.util.Map<ChunkPos, Integer> expected = new java.util.LinkedHashMap<>();
        try (IOWorker worker = new IOWorker(info, dir, true)) {
            List<CompletableFuture<Void>> futures = new ArrayList<>(regions * perRegion + 16);
            // Interleave across 4 regions in round-robin order (like diagonal flight)
            for (int i = 0; i < perRegion; i++) {
                for (int r = 0; r < regions; r++) {
                    int rx = (r & 1);
                    int rz = (r >>> 1);
                    ChunkPos pos = new ChunkPos((rx << 5) + (i & 31), (rz << 5) + (i >>> 5));
                    int ver = 10000 + r * 1000 + i;
                    expected.put(pos, ver);
                    CompoundTag tag = version(ver);
                    byte[] pre = RegionFile.tryCompressChunk(tag);
                    futures.add(worker.storePrecompressed(pos, () -> new IOWorker.PrecompressedChunk(pre != null ? null : tag, pre)));
                }
            }
            // Exercise overwrites on pending entries: precompressed -> CompoundTag-only -> precompressed, and precompressed -> delete
            ChunkPos overwriteTagPos = new ChunkPos(0, 0);
            expected.put(overwriteTagPos, 77777);
            futures.add(worker.store(overwriteTagPos, version(77777)));

            ChunkPos overwritePrePos = new ChunkPos(1, 0);
            futures.add(worker.store(overwritePrePos, version(88881)));
            expected.put(overwritePrePos, 88882);
            CompoundTag v88882 = version(88882);
            byte[] pre88882 = RegionFile.tryCompressChunk(v88882);
            futures.add(worker.storePrecompressed(overwritePrePos, () -> new IOWorker.PrecompressedChunk(pre88882 != null ? null : v88882, pre88882)));

            ChunkPos deletePos = new ChunkPos(2, 0);
            expected.put(deletePos, null);
            futures.add(worker.store(deletePos, IOWorker.STORE_EMPTY));

            for (CompletableFuture<Void> f : futures) {
                await(f);
            }
            await(worker.synchronize(true));

            var pwField = IOWorker.class.getDeclaredField("pendingWrites");
            pwField.setAccessible(true);
            var prField = IOWorker.class.getDeclaredField("pendingByRegion");
            prField.setAccessible(true);
            if (!((java.util.Map<?, ?>) pwField.get(worker)).isEmpty()) {
                throw new AssertionError("pendingWrites not empty after synchronize");
            }
            if (!((java.util.Map<?, ?>) prField.get(worker)).isEmpty()) {
                throw new AssertionError("pendingByRegion leaked entries after synchronize");
            }
        }
        // Reopen fresh IOWorker and verify every single chunk persisted cleanly on disk
        try (IOWorker worker = new IOWorker(info, dir, true)) {
            for (var e : expected.entrySet()) {
                var got = await(worker.loadAsync(e.getKey()));
                if (e.getValue() == null) {
                    if (got.isPresent()) throw new AssertionError("Deleted interleaved chunk reappeared at " + e.getKey());
                } else {
                    if (!version(e.getValue()).equals(got.orElse(null))) {
                        throw new AssertionError("Interleaved batch mismatch at " + e.getKey() + ": expected=" + e.getValue() + " got=" + got);
                    }
                }
            }
        }
        System.out.println("Interleaved 4-region batching, backlog drain & overwrite parity passed");
    }

    private static void verifyRegionFileBatchCoalescing(Path root) throws Exception {
        Path dir = Files.createDirectories(root.resolve("coalesce"));
        RegionStorageInfo info = new RegionStorageInfo("coalesce", null, "chunk");
        Path mca = dir.resolve("r.0.0.mca");
        java.util.Random rng = new java.util.Random(4242);
        java.util.Map<ChunkPos, CompoundTag> expected = new java.util.LinkedHashMap<>();

        try (RegionFile rf = new RegionFile(info, mca, dir, true)) {
            // Seed 4 chunks then clear slot 1 to create an interior 1-sector hole
            for (int i = 0; i < 4; i++) {
                ChunkPos cp = new ChunkPos(i, 0);
                CompoundTag tag = version(500 + i);
                expected.put(cp, tag);
                rf.writePrecompressed(cp, java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(tag)));
            }
            rf.clear(new ChunkPos(1, 0));
            expected.remove(new ChunkPos(1, 0));

            // Now submit a 42-chunk batch: chunk 0 fills the interior hole (non-contiguous),
            // chunks 1..39 allocate contiguously (coalesced multi-chunk writeFully),
            // chunk 40 is oversized (>64 sectors of incompressible random bytes -> single-run path),
            // chunk 41 allocates contiguously after it.
            List<ChunkPos> positions = new ArrayList<>(42);
            List<byte[]> payloads = new ArrayList<>(42);
            for (int i = 0; i < 42; i++) {
                ChunkPos cp = (i == 0) ? new ChunkPos(1, 0) : new ChunkPos(i, 1);
                CompoundTag tag = version(2000 + i);
                if (i == 40) {
                    byte[] rnd = new byte[300 * 1024]; // ~74 sectors uncompressed/random -> exceeds LOW_HEAP 64-sector cap
                    rng.nextBytes(rnd);
                    tag.putByteArray("blob", rnd);
                } else {
                    byte[] small = new byte[512 + (i * 197) % 6000];
                    rng.nextBytes(small);
                    tag.putByteArray("blob", small);
                }
                byte[] pre = java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(tag));
                positions.add(cp);
                payloads.add(pre);
                expected.put(cp, tag);
            }
            if (!rf.writePrecompressedBatch(positions, payloads)) {
                throw new AssertionError("writePrecompressedBatch unexpectedly returned false");
            }
        }
        // Reopen from disk and verify every record reads back identically
        try (RegionFile rf = new RegionFile(info, mca, dir, true)) {
            for (var e : expected.entrySet()) {
                CompoundTag actual = rf.readChunkNbt(e.getKey());
                if (!e.getValue().equals(actual)) {
                    throw new AssertionError("Coalesced RegionFile readback mismatch at " + e.getKey());
                }
            }
        }
        System.out.println("RegionFile contiguous batch coalescing (hole + multi-run + oversized) passed");
    }

    private static void verifyTrackWriteNoUnloadingPin() throws Exception {
        // Verify ChunkMap.trackWrite(chunk, unloading=true, ...) does not pin the ChunkAccess across pending disk I/O,
        // while unloading=false still invokes markUnsaved() on write failure if the chunk remains strongly reachable.
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);

        Class<?> chunkMapClass = net.minecraft.server.level.ChunkMap.class;
        Object cm = unsafe.allocateInstance(chunkMapClass);
        var activeField = chunkMapClass.getDeclaredField("activeChunkWrites");
        activeField.setAccessible(true);
        java.util.concurrent.atomic.AtomicInteger activeWrites = new java.util.concurrent.atomic.AtomicInteger();
        activeField.set(cm, activeWrites);

        var trackMethod = chunkMapClass.getDeclaredMethod(
                "trackWrite",
                net.minecraft.world.level.chunk.ChunkAccess.class,
                boolean.class,
                CompletableFuture.class,
                ChunkIOErrorReporter.class,
                RegionStorageInfo.class);
        trackMethod.setAccessible(true);

        RegionStorageInfo info = new RegionStorageInfo("track", null, "chunk");
        java.util.concurrent.atomic.AtomicInteger reportedFailures = new java.util.concurrent.atomic.AtomicInteger();
        ChunkIOErrorReporter reporter = new ChunkIOErrorReporter() {
            @Override public void reportChunkLoadFailure(Throwable throwable, RegionStorageInfo storageInfo, ChunkPos pos) {}
            @Override public void reportChunkSaveFailure(Throwable throwable, RegionStorageInfo storageInfo, ChunkPos pos) {
                reportedFailures.incrementAndGet();
            }
        };

        // 1) unloading = true: ChunkAccess must become GC-collectible while write future is still incomplete
        CompletableFuture<Void> unloadWrite = new CompletableFuture<>();
        java.lang.ref.WeakReference<Object> weakUnloading = registerDummyTrackWrite(unsafe, trackMethod, cm, true, unloadWrite, reporter, info);
        if (activeWrites.get() != 1) throw new AssertionError("activeChunkWrites did not increment for unloading write");
        for (int attempt = 0; attempt < 25 && weakUnloading.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }
        if (weakUnloading.get() != null) {
            throw new AssertionError("trackWrite(unloading=true) pinned unloaded ChunkAccess across pending disk I/O!");
        }
        unloadWrite.completeExceptionally(new java.io.IOException("simulated unload save failure"));
        if (activeWrites.get() != 0 || reportedFailures.get() != 1) {
            throw new AssertionError("unloading write failure did not decrement/report properly");
        }

        // 2) unloading = false: strongly held ChunkAccess must be marked unsaved on write failure
        CompletableFuture<Void> eagerWrite = new CompletableFuture<>();
        net.minecraft.world.level.chunk.ProtoChunk liveProto = (net.minecraft.world.level.chunk.ProtoChunk)
                unsafe.allocateInstance(net.minecraft.world.level.chunk.ProtoChunk.class);
        var posField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("chunkPos");
        posField.setAccessible(true);
        posField.set(liveProto, new ChunkPos(7, 9));
        var unsavedField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("unsaved");
        unsavedField.setAccessible(true);
        unsavedField.setBoolean(liveProto, false);

        trackMethod.invoke(cm, liveProto, false, eagerWrite, reporter, info);
        if (activeWrites.get() != 1) throw new AssertionError("activeChunkWrites did not increment for eager write");
        eagerWrite.completeExceptionally(new java.io.IOException("simulated eager save failure"));
        if (activeWrites.get() != 0 || reportedFailures.get() != 2 || !unsavedField.getBoolean(liveProto)) {
            throw new AssertionError("trackWrite(unloading=false) failed to re-mark live chunk unsaved on failure");
        }
        System.out.println("ChunkMap.trackWrite weak-ref / zero-unloading-pin verification passed");
    }

    private static java.lang.ref.WeakReference<Object> registerDummyTrackWrite(
            sun.misc.Unsafe unsafe,
            java.lang.reflect.Method trackMethod,
            Object cm,
            boolean unloading,
            CompletableFuture<Void> write,
            ChunkIOErrorReporter reporter,
            RegionStorageInfo info) throws Exception {
        net.minecraft.world.level.chunk.ProtoChunk proto = (net.minecraft.world.level.chunk.ProtoChunk)
                unsafe.allocateInstance(net.minecraft.world.level.chunk.ProtoChunk.class);
        var posField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("chunkPos");
        posField.setAccessible(true);
        posField.set(proto, new ChunkPos(3, 5));
        trackMethod.invoke(cm, proto, unloading, write, reporter, info);
        return new java.lang.ref.WeakReference<>(proto);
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
