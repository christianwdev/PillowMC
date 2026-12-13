package dev.pillowmc.test;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import org.bukkit.Bukkit;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Benchmarks Bukkit PluginManager.callEvent() dispatch through real PluginClassLoader-loaded
 * listener classes:
 *  - single: 1 listener on a cancellable event
 *  - multi8: 8 distinct listener classes across priorities + ignoreCancelled (megamorphic)
 * Runs identically on Stock Spigot and PillowMC.
 */
public final class VerifyEventDispatch extends JavaPlugin {
    public static final class SingleBenchEvent extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;
        int acc;

        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    public static final class MultiBenchEvent extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;
        int acc;

        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    public static final class SingleListener implements Listener {
        @EventHandler(priority = EventPriority.NORMAL)
        public void onSingle(SingleBenchEvent e) {
            e.acc += 3;
        }
    }

    public static final class MultiListener1 implements Listener {
        @EventHandler(priority = EventPriority.LOWEST)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 1; }
    }

    public static final class MultiListener2 implements Listener {
        @EventHandler(priority = EventPriority.LOW)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 2; }
    }

    public static final class MultiListener3 implements Listener {
        @EventHandler(priority = EventPriority.LOW)
        public void onEvent(MultiBenchEvent e) {
            e.acc = (e.acc * 31) ^ 3;
            if ((e.acc & 7) == 0) e.setCancelled(true);
        }
    }

    public static final class MultiListener4 implements Listener {
        @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 4; }
    }

    public static final class MultiListener5 implements Listener {
        @EventHandler(priority = EventPriority.NORMAL)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 5; }
    }

    public static final class MultiListener6 implements Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 6; }
    }

    public static final class MultiListener7 implements Listener {
        @EventHandler(priority = EventPriority.HIGHEST)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 7; }
    }

    public static final class MultiListener8 implements Listener {
        @EventHandler(priority = EventPriority.MONITOR)
        public void onEvent(MultiBenchEvent e) { e.acc = (e.acc * 31) ^ 8; }
    }

    private final int singleCalls = Integer.getInteger("probe.singleCalls", 2_000_000);
    private final int multiCalls = Integer.getInteger("probe.multiCalls", 500_000);
    private final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    @Override
    public void onEnable() {
        PluginManager pm = Bukkit.getPluginManager();
        pm.registerEvents(new SingleListener(), this);
        pm.registerEvents(new MultiListener1(), this);
        pm.registerEvents(new MultiListener2(), this);
        pm.registerEvents(new MultiListener3(), this);
        pm.registerEvents(new MultiListener4(), this);
        pm.registerEvents(new MultiListener5(), this);
        pm.registerEvents(new MultiListener6(), this);
        pm.registerEvents(new MultiListener7(), this);
        pm.registerEvents(new MultiListener8(), this);
        Bukkit.getScheduler().runTaskLater(this, this::runBench, 2L);
    }

    private void runBench() {
        PluginManager pm = Bukkit.getPluginManager();
        SingleBenchEvent single = new SingleBenchEvent();
        MultiBenchEvent multi = new MultiBenchEvent();

        // Warmup for C2 JIT compilation
        for (int i = 0; i < 200_000; i++) {
            single.setCancelled(false);
            pm.callEvent(single);
        }
        for (int i = 0; i < 100_000; i++) {
            multi.setCancelled(false);
            pm.callEvent(multi);
        }

        single.acc = 0;
        long sBytes0 = bean.getCurrentThreadAllocatedBytes();
        long sStart = System.nanoTime();
        for (int i = 0; i < singleCalls; i++) {
            single.setCancelled(false);
            pm.callEvent(single);
        }
        long sNs = System.nanoTime() - sStart;
        long sBytes = bean.getCurrentThreadAllocatedBytes() - sBytes0;
        if (single.acc != singleCalls * 3) {
            throw new AssertionError("Single listener count mismatch: " + single.acc);
        }

        multi.acc = 17;
        long mBytes0 = bean.getCurrentThreadAllocatedBytes();
        long mStart = System.nanoTime();
        for (int i = 0; i < multiCalls; i++) {
            multi.setCancelled(false);
            pm.callEvent(multi);
        }
        long mNs = System.nanoTime() - mStart;
        long mBytes = bean.getCurrentThreadAllocatedBytes() - mBytes0;

        getLogger().info("EVENTS_OK singleCalls=" + singleCalls + " singleNs=" + sNs + " singleBytes=" + sBytes
            + " multiCalls=" + multiCalls + " multiNs=" + mNs + " multiBytes=" + mBytes
            + " checksum=" + Integer.toHexString(multi.acc));
        Bukkit.shutdown();
    }
}
