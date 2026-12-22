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
        // 1) Gated 4-region interleaved drain + pre-drain overwrite type transitions
        Path dir = Files.createDirectories(root.resolve("interleaved"));
        RegionStorageInfo info = new RegionStorageInfo("interleaved", null, "chunk");
        int regions = 4;
        int perRegion = 70; // 280 total > BACKLOG_TOTAL_FLUSH_THRESHOLD (256), while each region < 128 -> exercises global FIFO threshold
        java.util.Map<ChunkPos, Integer> expected = new java.util.LinkedHashMap<>();
        try (IOWorker worker = new IOWorker(info, dir, true)) {
            List<CompletableFuture<Void>> futures = new ArrayList<>(regions * perRegion + 16);
            CompletableFuture<Void> entered = new CompletableFuture<>();
            CompletableFuture<Void> gate = new CompletableFuture<>();
            ChunkPos gatePos = new ChunkPos(0, 0);
            CompoundTag gateTag = version(9999);
            byte[] gatePre = RegionFile.tryCompressChunk(gateTag);
            futures.add(worker.storePrecompressed(gatePos, () -> {
                entered.complete(null);
                gate.join();
                return new IOWorker.PrecompressedChunk(gatePre != null ? null : gateTag, gatePre);
            }));
            try {
                await(entered);
                // First exercise pre-drain overwrite transitions while count << 128 so they are guaranteed to mutate
                // pendingWrites & pendingByRegion BEFORE any foreground flush runs.
                ChunkPos overwriteTagPos = new ChunkPos(0, 0);
                ChunkPos overwritePrePos = new ChunkPos(1, 0);
                ChunkPos deletePos = new ChunkPos(2, 0);
                CompoundTag preInit1 = version(1111);
                byte[] preInitBytes1 = RegionFile.tryCompressChunk(preInit1);
                futures.add(worker.storePrecompressed(overwritePrePos, () -> new IOWorker.PrecompressedChunk(preInitBytes1 != null ? null : preInit1, preInitBytes1)));
                CompoundTag preInit2 = version(2222);
                byte[] preInitBytes2 = RegionFile.tryCompressChunk(preInit2);
                futures.add(worker.storePrecompressed(deletePos, () -> new IOWorker.PrecompressedChunk(preInitBytes2 != null ? null : preInit2, preInitBytes2)));
                // Pre-drain overwrites: precompressed -> CompoundTag-only, precompressed -> tag -> precompressed, precompressed -> delete
                expected.put(overwriteTagPos, 77777);
                futures.add(worker.store(overwriteTagPos, version(77777)));
                futures.add(worker.store(overwritePrePos, version(88881)));
                expected.put(overwritePrePos, 88882);
                CompoundTag v88882 = version(88882);
                byte[] pre88882 = RegionFile.tryCompressChunk(v88882);
                futures.add(worker.storePrecompressed(overwritePrePos, () -> new IOWorker.PrecompressedChunk(pre88882 != null ? null : v88882, pre88882)));
                expected.put(deletePos, null);
                futures.add(worker.store(deletePos, IOWorker.STORE_EMPTY));

                // Next queue 280 interleaved writes across 4 regions (skipping the 3 overwrite positions)
                for (int i = 0; i < perRegion; i++) {
                    for (int r = 0; r < regions; r++) {
                        int rx = (r & 1);
                        int rz = (r >>> 1);
                        ChunkPos pos = new ChunkPos((rx << 5) + (i & 31), (rz << 5) + (i >>> 5));
                        if (pos.equals(overwriteTagPos) || pos.equals(overwritePrePos) || pos.equals(deletePos)) {
                            continue;
                        }
                        int ver = 10000 + r * 1000 + i;
                        expected.put(pos, ver);
                        CompoundTag tag = version(ver);
                        byte[] pre = RegionFile.tryCompressChunk(tag);
                        futures.add(worker.storePrecompressed(pos, () -> new IOWorker.PrecompressedChunk(pre != null ? null : tag, pre)));
                    }
                }
            } finally {
                gate.complete(null);
            }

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

        // 2) Repeated overwrite of < 64 positions must NOT starve a quiet region even while FOREGROUND stays saturated
        Path starvDir = Files.createDirectories(root.resolve("starvation"));
        try (IOWorker worker = new IOWorker(info, starvDir, false)) {
            CompletableFuture<Void> headEntered = new CompletableFuture<>();
            CompletableFuture<Void> headGate = new CompletableFuture<>();
            CompletableFuture<Void> tailGate = new CompletableFuture<>();
            ChunkPos quietPos = new ChunkPos(64, 64); // region (2, 2)
            CompoundTag qTag = version(424242);
            byte[] qPre = RegionFile.tryCompressChunk(qTag);
            CompletableFuture<Void> quietFuture = worker.storePrecompressed(quietPos, () -> {
                headEntered.complete(null);
                headGate.join();
                return new IOWorker.PrecompressedChunk(qPre != null ? null : qTag, qPre);
            });
            try {
                await(headEntered);
                // Overwrite just 4 hot positions in region (0, 0) 140 times (> BACKLOG_STORES_FLUSH_THRESHOLD=128)
                for (int i = 0; i < 140; i++) {
                    ChunkPos hot = new ChunkPos(i & 3, 0);
                    CompoundTag t = version(5000 + i);
                    byte[] p = RegionFile.tryCompressChunk(t);
                    worker.storePrecompressed(hot, () -> new IOWorker.PrecompressedChunk(p != null ? null : t, p));
                }
                // Queue a blocking FOREGROUND task at the tail so BACKGROUND cannot run until tailGate opens
                worker.store(new ChunkPos(0, 1), () -> {
                    tailGate.join();
                    return version(1);
                });
                headGate.complete(null);
                // quietFuture MUST flush via FIFO foreground progress BEFORE tailGate is ever released!
                await(quietFuture);
            } finally {
                headGate.complete(null);
                tailGate.complete(null);
            }
            await(worker.synchronize(true));
        }

        // 3) Foreground draining MUST NOT hide write failures from a queued synchronize(true), nor leak to a later sync,
        //    and a supplier Error must complete the returned future exceptionally instead of hanging.
        Path failDir = Files.createDirectories(root.resolve("syncfail"));
        // Place a directory at r.5.5.mca so RegionFile opening deterministically fails with IOException
        Files.createDirectories(failDir.resolve("r.5.5.mca"));
        // Silence expected IOWorker/Util error logs for this intentional failure-injection case so harness log scanning stays clean.
        org.apache.logging.log4j.Level prevIoWorkerLevel =
                org.apache.logging.log4j.LogManager.getLogger(IOWorker.class.getName()).getLevel();
        org.apache.logging.log4j.Level prevUtilLevel =
                org.apache.logging.log4j.LogManager.getLogger(net.minecraft.util.Util.class.getName()).getLevel();
        org.apache.logging.log4j.core.config.Configurator.setLevel(
                IOWorker.class.getName(), org.apache.logging.log4j.Level.OFF);
        org.apache.logging.log4j.core.config.Configurator.setLevel(
                net.minecraft.util.Util.class.getName(), org.apache.logging.log4j.Level.OFF);
        try (IOWorker worker = new IOWorker(info, failDir, false)) {
            CompletableFuture<Void> gateEntered = new CompletableFuture<>();
            CompletableFuture<Void> gate = new CompletableFuture<>();
            CompletableFuture<Void> syncFuture;
            try {
                worker.storePrecompressed(new ChunkPos(5 << 5, 5 << 5), () -> {
                    gateEntered.complete(null);
                    gate.join();
                    CompoundTag t = version(1);
                    byte[] p = RegionFile.tryCompressChunk(t);
                    return new IOWorker.PrecompressedChunk(p != null ? null : t, p);
                });
                await(gateEntered);
                // Queue exactly 128 total failing same-region stores (1 gated + 127 queued) so the 128th store's
                // foreground drain empties pendingWrites completely BEFORE synchronize(true) snapshots pendingWrites.
                for (int i = 1; i < 128; i++) {
                    ChunkPos cp = new ChunkPos((5 << 5) + (i & 31), (5 << 5) + (i >>> 5));
                    CompoundTag t = version(100 + i);
                    byte[] p = RegionFile.tryCompressChunk(t);
                    worker.storePrecompressed(cp, () -> new IOWorker.PrecompressedChunk(p != null ? null : t, p));
                }
                syncFuture = worker.synchronize(true);
            } finally {
                gate.complete(null);
            }
            boolean failedAsExpected = false;
            try {
                await(syncFuture);
            } catch (java.util.concurrent.ExecutionException expectedEx) {
                failedAsExpected = true;
            }
            if (!failedAsExpected) {
                throw new AssertionError("synchronize(true) hid a foreground-drained write failure!");
            }
            // Subsequent healthy write + synchronize(true) must succeed (no leaked failure state)
            await(worker.store(new ChunkPos(0, 0), version(777)));
            await(worker.synchronize(true));

            // Supplier Error must complete write future exceptionally rather than hanging
            CompletableFuture<Void> errFuture = worker.storePrecompressed(new ChunkPos(1, 1), () -> {
                throw new AssertionError("injected supplier error");
            });
            boolean caughtErr = false;
            try {
                await(errFuture);
            } catch (java.util.concurrent.ExecutionException expectedErr) {
                caughtErr = expectedErr.getCause() instanceof AssertionError;
            }
            if (!caughtErr) {
                throw new AssertionError("Supplier Error did not complete storePrecompressed future exceptionally");
            }
        } finally {
            // Allow the dying IO-Worker thread's uncaught-exception handler from the injected Error to finish before restoring Util logging.
            Thread.sleep(100);
            org.apache.logging.log4j.core.config.Configurator.setLevel(
                    IOWorker.class.getName(), prevIoWorkerLevel);
            org.apache.logging.log4j.core.config.Configurator.setLevel(
                    net.minecraft.util.Util.class.getName(), prevUtilLevel);
        }

        // 4) Sustained sparse-region FOREGROUND saturation (1 chunk per distinct region) MUST remain strictly
        //    bounded at <= BACKLOG_HARD_FLUSH_THRESHOLD (512) even while BACKGROUND never gets a turn!
        Path sparseDir = Files.createDirectories(root.resolve("sparse_bound"));
        var pwFieldSparse = IOWorker.class.getDeclaredField("pendingWrites");
        pwFieldSparse.setAccessible(true);
        try (IOWorker worker = new IOWorker(info, sparseDir, false)) {
            CompletableFuture<Void> headEntered = new CompletableFuture<>();
            CompletableFuture<Void> headGate = new CompletableFuture<>();
            CompletableFuture<Void> probeEntered = new CompletableFuture<>();
            CompletableFuture<Void> tailGate = new CompletableFuture<>();
            worker.store(new ChunkPos(0, 0), () -> {
                headEntered.complete(null);
                headGate.join();
                return version(1);
            });
            int observedPending = -1;
            try {
                await(headEntered);
                // Queue 650 distinct regions (1 uncompressed store per region -> each drain retires 1 entry)
                for (int r = 1; r <= 650; r++) {
                    worker.store(new ChunkPos(r << 5, 0), version(r));
                }
                // Probe task runs at FOREGROUND right after all 650 stores, BEFORE BACKGROUND can ever run!
                java.util.concurrent.atomic.AtomicInteger measured = new java.util.concurrent.atomic.AtomicInteger(-1);
                worker.store(new ChunkPos(999 << 5, 0), () -> {
                    try {
                        measured.set(((java.util.Map<?, ?>) pwFieldSparse.get(worker)).size());
                    } catch (IllegalAccessException e) {
                        throw new AssertionError(e);
                    }
                    probeEntered.complete(null);
                    tailGate.join();
                    return version(999);
                });
                headGate.complete(null);
                await(probeEntered);
                observedPending = measured.get();
                if (observedPending < 0 || observedPending > 512) {
                    throw new AssertionError("Sparse FOREGROUND saturation grew pendingWrites unbounded: " + observedPending);
                }
            } finally {
                headGate.complete(null);
                tailGate.complete(null);
            }
            // Syncs 651 region files, which takes far longer than the usual limit on a slow disk.
            worker.synchronize(true).get(120, TimeUnit.SECONDS);
        }
        System.out.println("Interleaved 4-region batching, FIFO anti-starvation, sparse backlog cap, sync-failure propagation & error handling passed");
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

            // Submit a 42-chunk same-region batch:
            //  - i=0 fills the interior hole (non-contiguous single-chunk run)
            //  - i=1..39 allocate contiguously (coalesced multi-chunk writeFully runs)
            //  - i=40 is truly oversized (>128 sectors of incompressible random bytes -> bypasses normal & low-heap cap)
            //  - i=41 is an isolated final record after the oversized chunk
            List<ChunkPos> positions = new ArrayList<>(42);
            List<byte[]> payloads = new ArrayList<>(42);
            for (int i = 0; i < 42; i++) {
                ChunkPos cp = (i == 0) ? new ChunkPos(1, 0) : new ChunkPos(i & 31, 1 + (i >>> 5));
                CompoundTag tag = version(2000 + i);
                if (i == 40) {
                    byte[] rnd = new byte[540 * 1024]; // ~132 sectors incompressible -> exceeds BOTH 64 and 128 sector caps
                    rng.nextBytes(rnd);
                    tag.putByteArray("blob", rnd);
                } else {
                    byte[] small = new byte[512 + (i * 197) % 6000];
                    rng.nextBytes(small);
                    tag.putByteArray("blob", small);
                }
                byte[] pre = java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(tag));
                if (i == 40 && (pre.length + 4095) / 4096 <= 128) {
                    throw new AssertionError("Oversized fixture did not exceed 128 sectors: " + pre.length);
                }
                positions.add(cp);
                payloads.add(pre);
                expected.put(cp, tag);
            }
            if (!rf.writePrecompressedBatch(positions, payloads)) {
                throw new AssertionError("writePrecompressedBatch unexpectedly returned false");
            }
        }
        // Reopen from disk and verify every record reads back identically, then verify reopened 1-sector
        // mayBeExternalSlots and genuine .mcc -> inline transitions stay on the coalesced batch path!
        var mayBeExtField = RegionFile.class.getDeclaredField("mayBeExternalSlots");
        mayBeExtField.setAccessible(true);
        try (RegionFile rf = new RegionFile(info, mca, dir, true)) {
            for (var e : expected.entrySet()) {
                CompoundTag actual = rf.readChunkNbt(e.getKey());
                if (!e.getValue().equals(actual)) {
                    throw new AssertionError("Coalesced RegionFile readback mismatch at " + e.getKey());
                }
            }
            java.util.BitSet mayBeExt = (java.util.BitSet) mayBeExtField.get(rf);
            ChunkPos r1 = new ChunkPos(0, 0);
            ChunkPos r2 = new ChunkPos(2, 0);
            int s1 = r1.getRegionLocalX() + r1.getRegionLocalZ() * 32;
            int s2 = r2.getRegionLocalX() + r2.getRegionLocalZ() * 32;
            if (!mayBeExt.get(s1) || !mayBeExt.get(s2)) {
                throw new AssertionError("Expected loadHeader() to mark reopened 1-sector target slots s1=" + s1 + ", s2=" + s2);
            }
            // Overwrite reopened 1-sector slots (0,0) and (2,0) in a coalesced batch -> MUST return true & clear bits!
            CompoundTag t1 = version(71001);
            CompoundTag t2 = version(71002);
            List<ChunkPos> reopenPos = List.of(r1, r2);
            List<byte[]> reopenPayloads = List.of(
                    java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(t1)),
                    java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(t2)));
            if (!rf.writePrecompressedBatch(reopenPos, reopenPayloads)) {
                throw new AssertionError("writePrecompressedBatch bailed out on reopened 1-sector mayBeExternalSlots");
            }
            if (mayBeExt.get(s1) || mayBeExt.get(s2)) {
                throw new AssertionError("writePrecompressedBatch did not clear mayBeExternalSlots after inline commit");
            }
            expected.put(r1, t1);
            expected.put(r2, t2);
        }
        // Reopen mca again and verify the reopened-batch replacements persisted cleanly!
        try (RegionFile rf = new RegionFile(info, mca, dir, true)) {
            for (var e : expected.entrySet()) {
                CompoundTag actual = rf.readChunkNbt(e.getKey());
                if (!e.getValue().equals(actual)) {
                    throw new AssertionError("Post-reopen batch readback mismatch at " + e.getKey());
                }
            }
        }

        // Verify genuine external .mcc chunk -> inline transition inside writePrecompressedBatch deletes obsolete .mcc!
        Path extMca = dir.resolve("r.2.0.mca");
        ChunkPos extPos = new ChunkPos(64, 0);
        ChunkPos peerPos = new ChunkPos(65, 0);
        Path mccPath = dir.resolve("c.64.0.mcc");
        try (RegionFile rf = new RegionFile(info, extMca, dir, true)) {
            CompoundTag huge = version(80001);
            byte[] rndHuge = new byte[1060 * 1024]; // > 255 sectors incompressible -> forces external .mcc
            rng.nextBytes(rndHuge);
            huge.putByteArray("huge", rndHuge);
            rf.writePrecompressed(extPos, java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(huge)));
            if (!Files.isRegularFile(mccPath)) {
                throw new AssertionError("Expected external .mcc file to exist: " + mccPath);
            }
        }
        CompoundTag smallReplacement = version(80002);
        CompoundTag peerTag = version(80003);
        try (RegionFile rf = new RegionFile(info, extMca, dir, true)) {
            if (!rf.writePrecompressedBatch(
                    List.of(extPos, peerPos),
                    List.of(java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(smallReplacement)),
                            java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(peerTag))))) {
                throw new AssertionError("writePrecompressedBatch bailed out on external .mcc -> inline transition");
            }
            if (Files.exists(mccPath)) {
                throw new AssertionError("writePrecompressedBatch left obsolete .mcc file behind after inline commit");
            }
        }
        try (RegionFile rf = new RegionFile(info, extMca, dir, true)) {
            if (!smallReplacement.equals(rf.readChunkNbt(extPos)) || !peerTag.equals(rf.readChunkNbt(peerPos))) {
                throw new AssertionError("Readback mismatch after external .mcc -> inline batch transition");
            }
        }
        // Verify injected write failure rolls back cleanly without corrupting committed records
        Path rollbackMca = dir.resolve("r.1.0.mca");
        ChunkPos basePos = new ChunkPos(32, 0);
        CompoundTag baseTag = version(9001);
        RegionFile rfFail = new RegionFile(info, rollbackMca, dir, true);
        try {
            rfFail.writePrecompressed(basePos, java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(baseTag)));
            var fileField = RegionFile.class.getDeclaredField("file");
            fileField.setAccessible(true);
            ((java.nio.channels.FileChannel) fileField.get(rfFail)).close();
            List<ChunkPos> failPos = List.of(new ChunkPos(33, 0), new ChunkPos(34, 0));
            List<byte[]> failPayloads = List.of(
                    java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(version(9002))),
                    java.util.Objects.requireNonNull(RegionFile.tryCompressChunk(version(9003))));
            boolean threw = false;
            try {
                rfFail.writePrecompressedBatch(failPos, failPayloads);
            } catch (java.io.IOException expectedIo) {
                threw = true;
            }
            if (!threw) {
                throw new AssertionError("writePrecompressedBatch did not throw on closed channel");
            }
        } finally {
            try {
                rfFail.close();
            } catch (java.io.IOException ignored) {
                // Expected because the underlying FileChannel was intentionally closed to inject write failure.
            }
        }
        try (RegionFile rf = new RegionFile(info, rollbackMca, dir, true)) {
            if (!baseTag.equals(rf.readChunkNbt(basePos))) {
                throw new AssertionError("Baseline record corrupted after failed batch write");
            }
            if (rf.readChunkNbt(new ChunkPos(33, 0)) != null || rf.readChunkNbt(new ChunkPos(34, 0)) != null) {
                throw new AssertionError("Uncommitted batch record visible after failed batch write");
            }
        }
        System.out.println("RegionFile contiguous batch coalescing (hole + multi-run + >128-sector + final + rollback) passed");
    }

    private static void verifyTrackWriteNoUnloadingPin() throws Exception {
        // Verify ChunkMap.trackWrite(chunk, unloading=true, ...) does not pin ChunkAccess across pending disk I/O,
        // while unloading=false invokes markUnsaved() on failure (inline for ProtoChunk, deferred via mainThreadExecutor for LevelChunk).
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);

        Class<?> chunkMapClass = net.minecraft.server.level.ChunkMap.class;
        Object cm = unsafe.allocateInstance(chunkMapClass);
        var activeField = chunkMapClass.getDeclaredField("activeChunkWrites");
        activeField.setAccessible(true);
        java.util.concurrent.atomic.AtomicInteger activeWrites = new java.util.concurrent.atomic.AtomicInteger();
        activeField.set(cm, activeWrites);

        java.util.Queue<Runnable> scheduledMainTasks = new java.util.concurrent.ConcurrentLinkedQueue<>();
        // Allocate the production ServerChunkCache$MainThreadExecutor via Unsafe so this compiles identically on 1.21.11 and 26.x.
        Class<?> mteClass = Class.forName("net.minecraft.server.level.ServerChunkCache$MainThreadExecutor");
        Object fakeMainLoop = unsafe.allocateInstance(mteClass);
        var outerField = mteClass.getDeclaredField("this$0");
        outerField.setAccessible(true);
        outerField.set(fakeMainLoop, unsafe.allocateInstance(net.minecraft.server.level.ServerChunkCache.class));
        var pendingRunnablesField = net.minecraft.util.thread.BlockableEventLoop.class.getDeclaredField("pendingRunnables");
        pendingRunnablesField.setAccessible(true);
        pendingRunnablesField.set(fakeMainLoop, scheduledMainTasks);
        var mainExecField = chunkMapClass.getDeclaredField("mainThreadExecutor");
        mainExecField.setAccessible(true);
        mainExecField.set(cm, fakeMainLoop);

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
        java.lang.ref.WeakReference<byte[]> gcControl = new java.lang.ref.WeakReference<>(new byte[1024 * 1024]);
        if (activeWrites.get() != 1) throw new AssertionError("activeChunkWrites did not increment for unloading write");
        for (int attempt = 0; attempt < 25 && (weakUnloading.get() != null || gcControl.get() != null); attempt++) {
            System.gc();
            Thread.sleep(20);
        }
        if (gcControl.get() != null) {
            System.out.println("Explicit GC control not collected (explicit GC disabled?); skipping retention assertion");
        } else if (weakUnloading.get() != null) {
            throw new AssertionError("trackWrite(unloading=true) pinned unloaded ChunkAccess across pending disk I/O!");
        }
        unloadWrite.completeExceptionally(new java.io.IOException("simulated unload save failure"));
        if (activeWrites.get() != 0 || reportedFailures.get() != 1) {
            throw new AssertionError("unloading write failure did not decrement/report properly");
        }

        // 2) unloading = false (ProtoChunk): strongly held ProtoChunk must be marked unsaved inline on failure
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
        if (activeWrites.get() != 1) throw new AssertionError("activeChunkWrites did not increment for eager ProtoChunk write");
        eagerWrite.completeExceptionally(new java.io.IOException("simulated eager proto failure"));
        if (activeWrites.get() != 0 || reportedFailures.get() != 2 || !unsavedField.getBoolean(liveProto) || !scheduledMainTasks.isEmpty()) {
            throw new AssertionError("trackWrite(unloading=false) failed to re-mark live ProtoChunk unsaved inline");
        }

        // 3) unloading = false (LevelChunk): strongly held LevelChunk must defer markUnsaved() onto mainThreadExecutor
        CompletableFuture<Void> eagerLevelWrite = new CompletableFuture<>();
        net.minecraft.world.level.chunk.LevelChunk liveLevel = (net.minecraft.world.level.chunk.LevelChunk)
                unsafe.allocateInstance(net.minecraft.world.level.chunk.LevelChunk.class);
        ChunkPos levelPos = new ChunkPos(8, 10);
        posField.set(liveLevel, levelPos);
        unsavedField.setBoolean(liveLevel, false);
        var pdcField = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("persistentDataContainer");
        pdcField.setAccessible(true);
        pdcField.set(liveLevel, new org.bukkit.craftbukkit.persistence.DirtyCraftPersistentDataContainer(
                new org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry()));
        List<ChunkPos> unsavedNotified = new ArrayList<>();
        var listenerField = net.minecraft.world.level.chunk.LevelChunk.class.getDeclaredField("unsavedListener");
        listenerField.setAccessible(true);
        listenerField.set(liveLevel, (net.minecraft.world.level.chunk.LevelChunk.UnsavedListener) unsavedNotified::add);

        trackMethod.invoke(cm, liveLevel, false, eagerLevelWrite, reporter, info);
        if (activeWrites.get() != 1) throw new AssertionError("activeChunkWrites did not increment for eager LevelChunk write");
        eagerLevelWrite.completeExceptionally(new java.io.IOException("simulated eager LevelChunk failure"));
        if (activeWrites.get() != 0 || reportedFailures.get() != 3 || unsavedField.getBoolean(liveLevel)
                || !unsavedNotified.isEmpty() || scheduledMainTasks.size() != 1) {
            throw new AssertionError("trackWrite(unloading=false) did not defer LevelChunk.markUnsaved() onto mainThreadExecutor");
        }
        scheduledMainTasks.poll().run();
        if (!unsavedField.getBoolean(liveLevel) || !unsavedNotified.equals(List.of(levelPos))) {
            throw new AssertionError("Deferred LevelChunk.markUnsaved() task did not set unsaved=true and notify unsavedListener");
        }
        System.out.println("ChunkMap.trackWrite weak-ref / zero-unloading-pin / LevelChunk deferred retry passed");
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
