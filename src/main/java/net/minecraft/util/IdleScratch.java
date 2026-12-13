package net.minecraft.util;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * Worker-local scratch with no strong registry of threads or values. The server
 * advances an epoch roughly once a second, including when no players are online.
 * A sweep only detaches the reference. A racing worker retains its own strong
 * reference for the entire operation and can at worst get a cold cache next time.
 */
public final class IdleScratch<T> {
    private static final int DEFAULT_IDLE_EPOCHS = 3;
    private static final ConcurrentLinkedQueue<WeakReference<Slot<?>>> SLOTS = new ConcurrentLinkedQueue<>();
    private static volatile long epoch;

    private static final class Slot<T> {
        final int idleEpochs;
        volatile long lastUse;
        volatile T value;

        Slot(int idleEpochs) {
            this.idleEpochs = idleEpochs;
        }
    }

    private final Supplier<T> factory;
    private final ThreadLocal<Slot<T>> local;

    private static <V> Slot<V> register(int idleEpochs) {
        Slot<V> slot = new Slot<>(idleEpochs);
        SLOTS.add(new WeakReference<>(slot));
        return slot;
    }

    /** Shared overflow must itself be thread-safe. Only cold initialization takes the lock. */
    public static <V> Supplier<V> shared(Supplier<V> factory) {
        Slot<V> slot = register(DEFAULT_IDLE_EPOCHS);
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
        this(factory, DEFAULT_IDLE_EPOCHS);
    }

    public IdleScratch(Supplier<T> factory, int idleEpochs) {
        this.factory = factory;
        int epochs = Math.max(1, idleEpochs);
        this.local = ThreadLocal.withInitial(() -> register(epochs));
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
            if (now - slot.lastUse >= slot.idleEpochs && slot.value != null) slot.value = null;
            return false;
        });
    }
}
