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
    private static final ConcurrentLinkedQueue<WeakReference<Slot<?>>> SLOTS = new ConcurrentLinkedQueue<>();
    private static volatile long epoch;

    private static final class Slot<T> {
        volatile long lastUse;
        volatile T value;
    }

    private final Supplier<T> factory;
    private static <V> Slot<V> register() {
        Slot<V> slot = new Slot<>();
        SLOTS.add(new WeakReference<>(slot));
        return slot;
    }

    private final ThreadLocal<Slot<T>> local = ThreadLocal.withInitial(IdleScratch::register);

    /** Shared overflow must itself be thread-safe. Only cold initialization takes the lock. */
    public static <V> Supplier<V> shared(Supplier<V> factory) {
        Slot<V> slot = register();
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
        this.factory = factory;
    }

    public T get() {
        Slot<T> slot = this.local.get();
        long now = epoch;
        if (slot.lastUse != now) slot.lastUse = now;
        T value = slot.value;
        if (value == null) slot.value = value = this.factory.get();
        return value;
    }

    public static void sweep() {
        long now = ++epoch;
        SLOTS.removeIf(ref -> {
            Slot<?> slot = ref.get();
            if (slot == null) return true;
            if (now - slot.lastUse >= 3 && slot.value != null) slot.value = null;
            return false;
        });
    }
}
