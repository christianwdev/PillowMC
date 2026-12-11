package net.minecraft.server.level;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Non-blocking asynchronous 2D spatial read/write lock scheduler for parallel chunk generation.
 *
 * Acquires all chunk coordinates in [cx - radius .. cx + radius, cz - radius .. cz + radius]
 * atomically (all-or-nothing) under a brief mutex (~100-300ns) so deadlocks and lost wakeups
 * are impossible and worker threads are never parked waiting on spatial contention.
 */
public final class ChunkWorldgenLock {

    private final ReentrantLock guard = new ReentrantLock();
    // 0 (absent) = unlocked, -1 = exclusive write lock, >0 = shared read lock count
    private final Long2IntOpenHashMap lockState = new Long2IntOpenHashMap(4096);
    private final Long2ObjectOpenHashMap<ArrayList<PendingTask>> waiters = new Long2ObjectOpenHashMap<>(1024);

    public ChunkWorldgenLock() {
        this.lockState.defaultReturnValue(0);
    }

    public CompletableFuture<ChunkAccess> runWithWriteLock(int cx, int cz, int radius, Executor executor, Supplier<ChunkAccess> work) {
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        PendingTask task = new PendingTask(cx, cz, radius, true, executor, work, null, future);
        this.submit(task);
        return future;
    }

    public CompletableFuture<ChunkAccess> runWithReadLock(int cx, int cz, int radius, Executor executor, Supplier<ChunkAccess> work) {
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        PendingTask task = new PendingTask(cx, cz, radius, false, executor, work, null, future);
        this.submit(task);
        return future;
    }

    public CompletableFuture<ChunkAccess> runWithWriteLockAsync(int cx, int cz, int radius, Executor executor, Supplier<CompletableFuture<ChunkAccess>> asyncWork) {
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        PendingTask task = new PendingTask(cx, cz, radius, true, executor, null, asyncWork, future);
        this.submit(task);
        return future;
    }

    public CompletableFuture<ChunkAccess> runWithReadLockAsync(int cx, int cz, int radius, Executor executor, Supplier<CompletableFuture<ChunkAccess>> asyncWork) {
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        PendingTask task = new PendingTask(cx, cz, radius, false, executor, null, asyncWork, future);
        this.submit(task);
        return future;
    }

    private void submit(PendingTask task) {
        boolean acquired;
        this.guard.lock();
        try {
            acquired = this.tryAcquireOrParkLocked(task);
        } finally {
            this.guard.unlock();
        }
        if (acquired) {
            this.dispatch(task);
        }
    }

    private boolean tryAcquireOrParkLocked(PendingTask task) {
        final int minX = task.cx - task.radius;
        final int maxX = task.cx + task.radius;
        final int minZ = task.cz - task.radius;
        final int maxZ = task.cz + task.radius;

        if (task.write) {
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = ChunkPos.pack(x, z);
                    if (this.lockState.get(key) != 0) {
                        this.parkLocked(key, task);
                        return false;
                    }
                }
            }
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    this.lockState.put(ChunkPos.pack(x, z), -1);
                }
            }
        } else {
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = ChunkPos.pack(x, z);
                    if (this.lockState.get(key) < 0) {
                        this.parkLocked(key, task);
                        return false;
                    }
                }
            }
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = ChunkPos.pack(x, z);
                    this.lockState.put(key, this.lockState.get(key) + 1);
                }
            }
        }
        return true;
    }

    private void parkLocked(long conflictKey, PendingTask task) {
        ArrayList<PendingTask> list = this.waiters.get(conflictKey);
        if (list == null) {
            list = new ArrayList<>(4);
            this.waiters.put(conflictKey, list);
        }
        list.add(task);
    }

    private void releaseAndWake(PendingTask task) {
        List<PendingTask> ready = null;
        this.guard.lock();
        try {
            final int minX = task.cx - task.radius;
            final int maxX = task.cx + task.radius;
            final int minZ = task.cz - task.radius;
            final int maxZ = task.cz + task.radius;

            ArrayList<PendingTask> candidates = null;

            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = ChunkPos.pack(x, z);
                    boolean becameFree;
                    if (task.write) {
                        this.lockState.remove(key);
                        becameFree = true;
                    } else {
                        int cur = this.lockState.get(key) - 1;
                        if (cur <= 0) {
                            this.lockState.remove(key);
                            becameFree = true;
                        } else {
                            this.lockState.put(key, cur);
                            becameFree = false;
                        }
                    }
                    if (becameFree) {
                        ArrayList<PendingTask> waiting = this.waiters.remove(key);
                        if (waiting != null && !waiting.isEmpty()) {
                            if (candidates == null) {
                                candidates = waiting;
                            } else {
                                candidates.addAll(waiting);
                            }
                        }
                    }
                }
            }

            if (candidates != null) {
                for (int i = 0, len = candidates.size(); i < len; ++i) {
                    PendingTask candidate = candidates.get(i);
                    if (this.tryAcquireOrParkLocked(candidate)) {
                        if (ready == null) {
                            ready = new ArrayList<>(4);
                        }
                        ready.add(candidate);
                    }
                }
            }
        } finally {
            this.guard.unlock();
        }

        if (ready != null) {
            for (int i = 0, len = ready.size(); i < len; ++i) {
                this.dispatch(ready.get(i));
            }
        }
    }

    private void dispatch(PendingTask task) {
        task.executor.execute(() -> {
            if (task.syncWork != null) {
                ChunkAccess result = null;
                Throwable error = null;
                try {
                    result = task.syncWork.get();
                } catch (Throwable t) {
                    error = t;
                } finally {
                    this.releaseAndWake(task);
                }
                if (error != null) {
                    com.mojang.logging.LogUtils.getLogger().error("[PillowMC] ChunkWorldgenLock sync task failed at ({},{})", task.cx, task.cz, error);
                    task.future.completeExceptionally(error);
                } else {
                    task.future.complete(result);
                }
            } else {
                CompletableFuture<ChunkAccess> inner;
                try {
                    inner = task.asyncWork.get();
                } catch (Throwable t) {
                    com.mojang.logging.LogUtils.getLogger().error("[PillowMC] ChunkWorldgenLock async task failed at ({},{})", task.cx, task.cz, t);
                    this.releaseAndWake(task);
                    task.future.completeExceptionally(t);
                    return;
                }
                inner.whenComplete((res, ex) -> {
                    this.releaseAndWake(task);
                    if (ex != null) {
                        task.future.completeExceptionally(ex);
                    } else {
                        task.future.complete(res);
                    }
                });
            }
        });
    }

    private static final class PendingTask {
        final int cx;
        final int cz;
        final int radius;
        final boolean write;
        final Executor executor;
        final Supplier<ChunkAccess> syncWork;
        final Supplier<CompletableFuture<ChunkAccess>> asyncWork;
        final CompletableFuture<ChunkAccess> future;

        PendingTask(int cx, int cz, int radius, boolean write, Executor executor,
                    Supplier<ChunkAccess> syncWork,
                    Supplier<CompletableFuture<ChunkAccess>> asyncWork,
                    CompletableFuture<ChunkAccess> future) {
            this.cx = cx;
            this.cz = cz;
            this.radius = radius;
            this.write = write;
            this.executor = executor;
            this.syncWork = syncWork;
            this.asyncWork = asyncWork;
            this.future = future;
        }
    }
}
