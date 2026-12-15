package net.minecraft.util;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Worker-local scratch with no strong registry of threads or values. The server
 * advances an epoch roughly once a second, including when no players are online.
 * A sweep detaches the reference and optionally notifies an eviction callback so
 * native-backed scratch holders can release resources deterministically once idle.
 */
public final class IdleScratch<T> {
    private static final int DEFAULT_IDLE_EPOCHS = 3;
    private static final ConcurrentLinkedQueue<WeakReference<Slot<?>>> SLOTS = new ConcurrentLinkedQueue<>();
    private static volatile long epoch;

    private static final class Slot<T> {
        final int idleEpochs;
        final @Nullable Consumer<T> onEvict;
        volatile long lastUse;
        volatile T value;

        Slot(int idleEpochs, @Nullable Consumer<T> onEvict) {
            this.idleEpochs = idleEpochs;
            this.onEvict = onEvict;
        }

        void evict() {
            T old = this.value;
            if (old != null) {
                this.value = null;
                if (this.onEvict != null) {
                    this.onEvict.accept(old);
                }
            }
        }
    }

    private final Supplier<T> factory;
    private final ThreadLocal<Slot<T>> local;

    private static <V> Slot<V> register(int idleEpochs, @Nullable Consumer<V> onEvict) {
        Slot<V> slot = new Slot<>(idleEpochs, onEvict);
        SLOTS.add(new WeakReference<>(slot));
        return slot;
    }

    /** Shared overflow must itself be thread-safe. Only cold initialization takes the lock. */
    public static <V> Supplier<V> shared(Supplier<V> factory) {
        Slot<V> slot = register(DEFAULT_IDLE_EPOCHS, null);
        return () -> {
            long now = epoch;
            if (slot.lastUse != now) slot.lastUse = now;
            V value = slot.value;
            if (value != null) return value;
            synchronized (slot) {
                value = slot.value;
                if (value == null) slot.value = value = factory.get();
                return value;
            }
        };
    }

    public IdleScratch(Supplier<T> factory) {
        this(factory, DEFAULT_IDLE_EPOCHS, null);
    }

    public IdleScratch(Supplier<T> factory, int idleEpochs) {
        this(factory, idleEpochs, null);
    }

    public IdleScratch(Supplier<T> factory, int idleEpochs, @Nullable Consumer<T> onEvict) {
        this.factory = factory;
        int epochs = Math.max(1, idleEpochs);
        this.local = ThreadLocal.withInitial(() -> register(epochs, onEvict));
    }

    public T get() {
        Slot<T> slot = this.local.get();
        long now = epoch;
        if (slot.lastUse != now) slot.lastUse = now;
        T value = slot.value;
        if (value == null) slot.value = value = this.factory.get();
        return value;
    }

    public void set(T value) {
        Slot<T> slot = this.local.get();
        long now = epoch;
        if (slot.lastUse != now) slot.lastUse = now;
        slot.value = value;
    }

    public static void sweep() {
        long now = ++epoch;
        SLOTS.removeIf(ref -> {
            Slot<?> slot = ref.get();
            if (slot == null) return true;
            if (now - slot.lastUse >= slot.idleEpochs && slot.value != null) slot.evict();
            return false;
        });
    }

    /** Immediately detaches all cached scratch buffers (e.g. right after spawn generation). */
    public static void evictAll() {
        ++epoch;
        SLOTS.removeIf(ref -> {
            Slot<?> slot = ref.get();
            if (slot == null) return true;
            if (slot.value != null) slot.evict();
            return false;
        });
    }
}
