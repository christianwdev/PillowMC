package net.minecraft.server.level;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import org.jspecify.annotations.Nullable;

/**
 * PillowMC: priority order for chunk tasks that run in parallel. Every submitted task is paired with one
 * worker execution, which takes the most important task at that moment instead of the one submitted with it.
 * Lower levels run first, urgent chunks run before all others, and equal levels keep submission order.
 * Tasks that need no priority should skip this queue: strict ordering makes bulk generation about 4% slower.
 */
final class GenerationTaskQueue<T> {
    private static final class Entry<T> {
        final ArrayDeque<T> tasks = new ArrayDeque<>(2);
        int level;
        int bucket;
    }

    private final LongLinkedOpenHashSet[] buckets; // 0 is urgent, others are level + 1
    private final Long2ObjectOpenHashMap<Entry<T>> entries = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet urgent = new LongOpenHashSet();
    private int firstBucket;
    private volatile boolean empty = true;
    private volatile boolean anyUrgent;

    GenerationTaskQueue(int levelCount) {
        this.buckets = new LongLinkedOpenHashSet[levelCount + 1];
        for (int i = 0; i < this.buckets.length; ++i) {
            this.buckets[i] = new LongLinkedOpenHashSet();
        }
        this.firstBucket = this.buckets.length;
    }

    synchronized void submit(long pos, int level, T task) {
        Entry<T> entry = this.entries.get(pos);
        if (entry == null) {
            entry = new Entry<>();
            entry.level = level;
            this.entries.put(pos, entry);
            this.insert(pos, entry);
            this.empty = false;
        }
        entry.tasks.add(task);
    }

    boolean isEmpty() {
        return this.empty;
    }

    boolean hasUrgent() {
        return this.anyUrgent;
    }

    synchronized @Nullable T poll() {
        while (this.firstBucket < this.buckets.length && this.buckets[this.firstBucket].isEmpty()) {
            ++this.firstBucket;
        }
        if (this.firstBucket == this.buckets.length) {
            return null;
        }
        LongLinkedOpenHashSet bucket = this.buckets[this.firstBucket];
        long pos = bucket.firstLong();
        Entry<T> entry = this.entries.get(pos);
        T task = entry.tasks.poll();
        if (entry.tasks.isEmpty()) {
            bucket.removeFirstLong();
            this.entries.remove(pos);
            this.empty = this.entries.isEmpty();
        }
        return task;
    }

    void setLevel(long pos, int level) {
        // A task submitted concurrently reads the new level itself.
        if (this.empty) return;
        synchronized (this) {
            Entry<T> entry = this.entries.get(pos);
            if (entry != null && entry.level != level) {
                entry.level = level;
                this.move(pos, entry);
            }
        }
    }

    synchronized void setUrgent(long pos, boolean value) {
        if (value ? this.urgent.add(pos) : this.urgent.remove(pos)) {
            this.anyUrgent = !this.urgent.isEmpty();
            Entry<T> entry = this.entries.get(pos);
            if (entry != null) this.move(pos, entry);
        }
    }

    private void move(long pos, Entry<T> entry) {
        this.buckets[entry.bucket].remove(pos);
        this.insert(pos, entry);
    }

    private void insert(long pos, Entry<T> entry) {
        entry.bucket = this.urgent.contains(pos) ? 0 : Math.clamp(entry.level, 0, this.buckets.length - 2) + 1;
        this.buckets[entry.bucket].add(pos);
        this.firstBucket = Math.min(this.firstBucket, entry.bucket);
    }
}
