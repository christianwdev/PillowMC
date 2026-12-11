package net.minecraft.world.level.chunk.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.visitors.CollectToTag;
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
        Path path = Files.createTempDirectory("pillow-io-");
        try {
            verify(path);
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
            Files.deleteIfExists(path.resolve("r.-1.1.mca"));
            Files.delete(path);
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
                return new IOWorker.PrecompressedChunk(tag, RegionFile.tryCompressChunk(tag));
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
            var delete = worker.store(pos, IOWorker.STORE_EMPTY);
            if (await(worker.loadAsync(pos)).isPresent()) throw new AssertionError("Pending deletion ignored");
            await(delete);
        }
        System.out.println("Pending loads, scans, overwrites, cancellation, flush, reopen and deletion passed");
    }
}
