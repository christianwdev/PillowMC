package net.minecraft.server.level;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Non-blocking asynchronous 2D spatial read/write lock scheduler for parallel chunk generation.
 *
 * Acquires all chunk coordinates in [cx - radius .. cx + radius, cz - radius .. cz + radius]
 * atomically (all-or-nothing) under a brief mutex (~100-300ns) so deadlocks and lost wakeups
 * are impossible and worker threads are never parked waiting on spatial contention.
 * Uses intrusive singly-linked waiter/ready chains for zero collection allocations under contention.
 */
public final class ChunkWorldgenLock {

    private final ReentrantLock guard = new ReentrantLock();
    // 0 (absent) = unlocked, -1 = exclusive write lock, >0 = shared read lock count
    private final Long2IntOpenHashMap lockState = new Long2IntOpenHashMap(4096);
    private final Long2ObjectOpenHashMap<PendingTask> waiters = new Long2ObjectOpenHashMap<>(1024);

    public ChunkWorldgenLock() {
        this.lockState.defaultReturnValue(0);
    }

    private static long packChunkPos(int x, int z) {
        return ((long) x & 4294967295L) | (((long) z & 4294967295L) << 32);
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
        if (task.radius == 0) {
            long key = packChunkPos(task.cx, task.cz);
            int cur = this.lockState.get(key);
            if (task.write) {
                if (cur != 0) {
                    this.parkLocked(key, task);
                    return false;
                }
                this.lockState.put(key, -1);
            } else {
                if (cur < 0) {
                    this.parkLocked(key, task);
                    return false;
                }
                this.lockState.put(key, cur + 1);
            }
            return true;
        }
        final int minX = task.cx - task.radius;
        final int maxX = task.cx + task.radius;
        final int minZ = task.cz - task.radius;
        final int maxZ = task.cz + task.radius;

        if (task.write) {
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = packChunkPos(x, z);
                    if (this.lockState.get(key) != 0) {
                        this.parkLocked(key, task);
                        return false;
                    }
                }
            }
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    this.lockState.put(packChunkPos(x, z), -1);
                }
            }
        } else {
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = packChunkPos(x, z);
                    if (this.lockState.get(key) < 0) {
                        this.parkLocked(key, task);
                        return false;
                    }
                }
            }
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    long key = packChunkPos(x, z);
                    this.lockState.put(key, this.lockState.get(key) + 1);
                }
            }
        }
        return true;
    }

    private void parkLocked(long conflictKey, PendingTask task) {
        task.nextWaiter = this.waiters.put(conflictKey, task);
    }

    // Reverse a prepended stack chain into FIFO submission order.
    private static PendingTask reverseChain(PendingTask head) {
        PendingTask prev = null;
        while (head != null) {
            PendingTask next = head.nextWaiter;
            head.nextWaiter = prev;
            prev = head;
            head = next;
        }
        return prev;
    }

    private void releaseAndWake(PendingTask task) {
        this.dispatchChain(this.releaseLockedOnly(task));
    }

    private void dispatch(PendingTask task) {
        task.nextReady = null;
        this.dispatchChain(task);
    }

    // Iterative dispatch loop prevents StackOverflowError during executor shutdown rejection cascades.
    private void dispatchChain(PendingTask head) {
        PendingTask tail = head;
        if (tail != null) {
            while (tail.nextReady != null) {
                tail = tail.nextReady;
            }
        }
        while (head != null) {
            PendingTask task = head;
            head = task.nextReady;
            task.nextReady = null;
            if (head == null) {
                tail = null;
            }
            try {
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
                            if (inner == null) {
                                throw new NullPointerException("ChunkWorldgenLock async supplier returned null at (" + task.cx + "," + task.cz + ")");
                            }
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
            } catch (Throwable reject) {
                PendingTask newlyReady = this.releaseLockedOnly(task);
                if (newlyReady != null) {
                    if (head == null) {
                        head = newlyReady;
                        tail = newlyReady;
                    } else {
                        tail.nextReady = newlyReady;
                    }
                    while (tail.nextReady != null) {
                        tail = tail.nextReady;
                    }
                }
                task.future.completeExceptionally(reject);
            }
        }
    }

    private PendingTask releaseLockedOnly(PendingTask task) {
        PendingTask readyHead = null;
        PendingTask readyTail = null;
        this.guard.lock();
        try {
            PendingTask candHead = null;
            PendingTask candTail = null;
            if (task.radius == 0) {
                long key = packChunkPos(task.cx, task.cz);
                if (task.write) {
                    this.lockState.remove(key);
                } else {
                    int cur = this.lockState.get(key);
                    if (cur <= 1) {
                        this.lockState.remove(key);
                    } else {
                        this.lockState.put(key, cur - 1);
                    }
                }
                if (this.lockState.get(key) == 0) {
                    PendingTask waiting = this.waiters.remove(key);
                    if (waiting != null) {
                        candHead = reverseChain(waiting);
                    }
                }
            } else {
                final int minX = task.cx - task.radius;
                final int maxX = task.cx + task.radius;
                final int minZ = task.cz - task.radius;
                final int maxZ = task.cz + task.radius;
                for (int x = minX; x <= maxX; ++x) {
                    for (int z = minZ; z <= maxZ; ++z) {
                        long key = packChunkPos(x, z);
                        int nextState;
                        if (task.write) {
                            this.lockState.remove(key);
                            nextState = 0;
                        } else {
                            int cur = this.lockState.get(key);
                            if (cur <= 1) {
                                this.lockState.remove(key);
                                nextState = 0;
                            } else {
                                nextState = cur - 1;
                                this.lockState.put(key, nextState);
                            }
                        }
                        if (nextState == 0) {
                            PendingTask waiting = this.waiters.remove(key);
                            if (waiting != null) {
                                waiting = reverseChain(waiting);
                                if (candHead == null) {
                                    candHead = waiting;
                                    candTail = waiting;
                                } else {
                                    candTail.nextWaiter = waiting;
                                }
                                while (candTail.nextWaiter != null) {
                                    candTail = candTail.nextWaiter;
                                }
                            }
                        }
                    }
                }
            }
            PendingTask cur = candHead;
            while (cur != null) {
                PendingTask next = cur.nextWaiter;
                cur.nextWaiter = null;
                if (this.tryAcquireOrParkLocked(cur)) {
                    cur.nextReady = null;
                    if (readyHead == null) {
                        readyHead = cur;
                        readyTail = cur;
                    } else {
                        readyTail.nextReady = cur;
                        readyTail = cur;
                    }
                }
                cur = next;
            }
            if (this.lockState.isEmpty() && this.waiters.isEmpty()) {
                this.lockState.trim(4096);
                this.waiters.trim(1024);
            }
        } finally {
            this.guard.unlock();
        }
        return readyHead;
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
        PendingTask nextWaiter;
        PendingTask nextReady;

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
