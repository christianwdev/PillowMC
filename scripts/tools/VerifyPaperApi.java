package dev.pillowmc.verify;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pig;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.SimplePluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.spigotmc.CustomTimingsHandler;

public final class VerifyPaperApi extends JavaPlugin {

    public static class TestEvent extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;
        public final int value;

        public TestEvent(int value) {
            this.value = value;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void setCancelled(boolean cancel) {
            this.cancelled = cancel;
        }

        @Override
        public HandlerList getHandlers() {
            return HANDLERS;
        }

        public static HandlerList getHandlerList() {
            return HANDLERS;
        }
    }

    public static final class SubTestEvent extends TestEvent {
        public SubTestEvent(int value) {
            super(value);
        }
    }

    // Superclass that intentionally does NOT implement Listener
    public static class BaseNonListener {
        int baseHits = 0;

        @EventHandler
        public void onBaseEvent(TestEvent event) {
            baseHits += event.value;
        }
    }

    public static final class InheritedListener extends BaseNonListener implements Listener {
        int subHits = 0;
        int subOnlyHits = 0;
        int nonVoidHits = 0;
        int ignoreCancelledHits = 0;
        int listenCancelledHits = 0;
        static int staticHits = 0;

        @EventHandler
        public void onPublic(TestEvent event) {
            subHits += event.value;
        }

        @EventHandler
        public void onSubOnly(SubTestEvent event) {
            subOnlyHits += event.value;
        }

        @EventHandler
        public boolean onNonVoid(TestEvent event) {
            nonVoidHits += event.value;
            return true;
        }

        @EventHandler
        public static void onStatic(TestEvent event) {
            staticHits += event.value;
        }

        @EventHandler(ignoreCancelled = true)
        public void onIgnoreCancelled(TestEvent event) {
            ignoreCancelledHits += event.value;
        }

        @EventHandler(ignoreCancelled = false)
        public void onListenCancelled(TestEvent event) {
            listenCancelledHits += event.value;
        }
    }

    private static final class PrivateInnerListener implements Listener {
        int privateHits = 0;

        @EventHandler
        private void onPrivate(TestEvent event) {
            privateHits += event.value;
        }
    }

    public static final class ThrowingListener implements Listener {
        @EventHandler
        public void onChecked(TestEvent event) throws IOException {
            if (event.value == 1) {
                throw new IOException("checked-boom");
            }
            if (event.value == 2) {
                throw new IllegalStateException("unchecked-boom");
            }
        }
    }

    private static final class DynamicIgnoreRegisteredListener extends RegisteredListener {
        boolean dynamicIgnore;
        int ignoreChecks;

        DynamicIgnoreRegisteredListener(Listener listener, EventExecutor executor, Plugin plugin) {
            super(listener, executor, EventPriority.NORMAL, plugin, false);
        }

        @Override
        public boolean isIgnoringCancelled() {
            ignoreChecks++;
            return dynamicIgnore;
        }
    }

    private static void check(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError("VerifyPaperApi failed: " + msg);
        }
    }

    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                runVerification();
            } catch (Throwable t) {
                getLogger().severe("VerifyPaperApi failed: " + t);
                t.printStackTrace();
                Bukkit.shutdown();
            }
        }, 2L);
    }

    private void runVerification() throws Exception {
        // 1. Verify NO PaperConfig spoofing
        assertMissingClass("com.destroystokyo.paper.PaperConfig");
        assertMissingClass("io.papermc.paper.configuration.Configuration");

        // 2. Verify Server / Bukkit TPS & tick-time APIs
        Server server = Bukkit.getServer();
        double[] tps1 = Bukkit.getTPS();
        check(tps1 != null && tps1.length == 3, "getTPS length");
        for (double v : tps1) {
            check(Double.isFinite(v) && v > 0.0, "getTPS finite positive: " + v);
        }
        double origTps0 = tps1[0];
        tps1[0] = -999.0;
        check(server.getTPS()[0] == origTps0, "getTPS must return defensive copy");

        long[] times1 = Bukkit.getTickTimes();
        check(times1 != null && times1.length == 100, "getTickTimes length");
        long origTime0 = times1[0];
        times1[0] = -123456L;
        check(server.getTickTimes()[0] == origTime0, "getTickTimes must return defensive copy");

        double avgMs = Bukkit.getAverageTickTime();
        check(Double.isFinite(avgMs) && avgMs >= 0.0 && avgMs < 60_000.0, "getAverageTickTime range: " + avgMs);
        final int tickBefore = Bukkit.getCurrentTick();
        check(tickBefore > 0 && tickBefore == server.getCurrentTick(), "getCurrentTick positive: " + tickBefore);

        // 3. Verify EventExecutor (LambdaMetafactory + fallbacks) & RegisteredListener & CustomTimingsHandler
        verifyEventDispatchAndTimings();

        // 4. Verify World.getChunkAtAsync + Entity.teleportAsync asynchronously across ticks
        World world = Bukkit.getWorlds().get(0);
        check(world != null, "overworld present");
        verifyAsyncChunksAndTeleport(world, tickBefore);
    }

    private void assertMissingClass(String name) {
        try {
            Class.forName(name);
            throw new AssertionError("Spoofed Paper class must not exist: " + name);
        } catch (ClassNotFoundException expected) {
            // expected
        }
    }

    private void verifyEventDispatchAndTimings() throws Exception {
        InheritedListener.staticHits = 0;
        InheritedListener l1 = new InheritedListener();
        InheritedListener l2 = new InheritedListener(); // tests ClassValue cache hit
        PrivateInnerListener priv = new PrivateInnerListener();

        Bukkit.getPluginManager().registerEvents(l1, this);
        Bukkit.getPluginManager().registerEvents(l2, this);
        Bukkit.getPluginManager().registerEvents(priv, this);

        // Normal event
        TestEvent e1 = new TestEvent(7);
        Bukkit.getPluginManager().callEvent(e1);
        check(l1.baseHits == 7, "base non-listener superclass hit: " + l1.baseHits);
        check(l1.subHits == 7, "public handler hit");
        check(l1.subOnlyHits == 0, "subclass-only handler must not fire on parent event");
        check(l1.nonVoidHits == 7, "non-void handler fallback hit");
        check(l1.ignoreCancelledHits == 7, "ignoreCancelled hit on uncancelled");
        check(l1.listenCancelledHits == 7, "listenCancelled hit on uncancelled");
        check(l2.subHits == 7 && l2.baseHits == 7, "second instance (ClassValue cache) hit");
        check(InheritedListener.staticHits == 14, "static handler fallback hit (2 instances): " + InheritedListener.staticHits);
        check(priv.privateHits == 7, "private inner listener hit: " + priv.privateHits);

        // Cancelled SubTestEvent
        SubTestEvent e2 = new SubTestEvent(11);
        e2.setCancelled(true);
        Bukkit.getPluginManager().callEvent(e2);
        check(l1.subHits == 18, "parent handler fires on subclass event");
        check(l1.subOnlyHits == 11, "subclass handler fires on subclass event");
        check(l1.ignoreCancelledHits == 7, "ignoreCancelled=true skips cancelled event");
        check(l1.listenCancelledHits == 18, "ignoreCancelled=false receives cancelled event");
        check(priv.privateHits == 18, "private handler fires on subclass event");

        // Verify DirectEventExecutor vs ReflectiveEventExecutor selection on real PluginClassLoader-loaded listeners (H1)
        Field execField = RegisteredListener.class.getDeclaredField("executor");
        execField.setAccessible(true);
        Map<Class<? extends Event>, Set<RegisteredListener>> inhMap = getPluginLoader().createRegisteredListeners(l1, this);
        int directCount = 0;
        int reflectiveCount = 0;
        EventExecutor sampleDirect = null;
        for (Set<RegisteredListener> rls : inhMap.values()) {
            for (RegisteredListener r : rls) {
                EventExecutor ex = (EventExecutor) execField.get(r);
                String sn = ex.getClass().getSimpleName();
                if ("DirectEventExecutor".equals(sn)) {
                    directCount++;
                    if (sampleDirect == null) {
                        sampleDirect = ex;
                    }
                } else if ("ReflectiveEventExecutor".equals(sn)) {
                    reflectiveCount++;
                }
            }
        }
        // InheritedListener has 5 direct void instance handlers (onBaseEvent, onPublic, onSubOnly, onIgnoreCancelled, onListenCancelled)
        // and 2 fallback handlers (onNonVoid, onStatic).
        check(directCount == 5, "expected 5 DirectEventExecutors on PluginClassLoader listener, got " + directCount);
        check(reflectiveCount == 2, "expected 2 ReflectiveEventExecutors (static + non-void), got " + reflectiveCount);

        Map<Class<? extends Event>, Set<RegisteredListener>> privMap = getPluginLoader().createRegisteredListeners(priv, this);
        EventExecutor privExec = (EventExecutor) execField.get(privMap.get(TestEvent.class).iterator().next());
        check("DirectEventExecutor".equals(privExec.getClass().getSimpleName()),
                "private inner plugin handler must use DirectEventExecutor, got " + privExec.getClass().getSimpleName());

        // Incompatible non-null receiver, null listener, and null event exception parity (L2)
        try {
            privExec.execute(l1, new TestEvent(1));
            throw new AssertionError("Expected EventException(IllegalArgumentException) for incompatible receiver");
        } catch (EventException ex) {
            check(ex.getCause() instanceof IllegalArgumentException,
                    "incompatible receiver cause must be IllegalArgumentException, got " + ex.getCause());
        }
        try {
            privExec.execute(null, new TestEvent(1));
            throw new AssertionError("Expected EventException(NullPointerException) for null listener");
        } catch (EventException ex) {
            check(ex.getCause() instanceof NullPointerException,
                    "null listener cause must be NullPointerException, got " + ex.getCause());
        }
        try {
            privExec.execute(priv, null);
            throw new AssertionError("Expected EventException(NullPointerException) for null event");
        } catch (EventException ex) {
            check(ex.getCause() instanceof NullPointerException,
                    "null event cause must be NullPointerException, got " + ex.getCause());
        }

        // Dynamic RegisteredListener.isIgnoringCancelled override (L1: must NOT be called on uncancelled events)
        AtomicInteger dynamicCount = new AtomicInteger();
        DynamicIgnoreRegisteredListener dyn = new DynamicIgnoreRegisteredListener(
                l1,
                (listener, event) -> dynamicCount.incrementAndGet(),
                this
        );
        TestEvent uncancelled = new TestEvent(1);
        dyn.dynamicIgnore = true;
        dyn.callEvent(uncancelled);
        check(dynamicCount.get() == 1 && dyn.ignoreChecks == 0,
                "custom RegisteredListener must not call isIgnoringCancelled() on uncancelled event (checks=" + dyn.ignoreChecks + ")");
        TestEvent cancelled = new TestEvent(1);
        cancelled.setCancelled(true);
        dyn.dynamicIgnore = false;
        dyn.callEvent(cancelled);
        check(dynamicCount.get() == 2 && dyn.ignoreChecks == 1, "dynamic ignore=false should execute");
        dyn.dynamicIgnore = true;
        dyn.callEvent(cancelled);
        check(dynamicCount.get() == 2 && dyn.ignoreChecks == 2, "dynamic ignore=true should skip cancelled");

        // Exception wrapping parity (checked IOException & unchecked IllegalStateException)
        ThrowingListener thrower = new ThrowingListener();
        Map<Class<? extends Event>, Set<RegisteredListener>> created =
                getPluginLoader().createRegisteredListeners(thrower, this);
        Set<RegisteredListener> set = created.get(TestEvent.class);
        check(set != null && set.size() == 1, "throwing listener created");
        RegisteredListener rl = set.iterator().next();
        try {
            rl.callEvent(new TestEvent(1));
            throw new AssertionError("Expected EventException for checked IOException");
        } catch (EventException ex) {
            check(ex.getCause() instanceof IOException && "checked-boom".equals(ex.getCause().getMessage()),
                    "checked IOException cause: " + ex.getCause());
        }
        try {
            rl.callEvent(new TestEvent(2));
            throw new AssertionError("Expected EventException for unchecked IllegalStateException");
        } catch (EventException ex) {
            check(ex.getCause() instanceof IllegalStateException && "unchecked-boom".equals(ex.getCause().getMessage()),
                    "unchecked IllegalStateException cause: " + ex.getCause());
        }

        HandlerList.unregisterAll(l1);
        HandlerList.unregisterAll(l2);
        HandlerList.unregisterAll(priv);

        // CustomTimingsHandler toggle parity
        SimplePluginManager spm = (SimplePluginManager) Bukkit.getPluginManager();
        boolean prevTimings = spm.useTimings();
        String timerName = "PillowTestTimer-M21";
        CustomTimingsHandler timer = new CustomTimingsHandler(timerName);
        try {
            spm.useTimings(false);
            timer.reset();
            timer.startTiming();
            timer.stopTiming();
            check(!dumpTimings().contains(timerName), "timings OFF must not record counts");

            spm.useTimings(true);
            timer.startTiming();
            timer.stopTiming();
            String lineOn = findTimerLine(dumpTimings(), timerName);
            check(lineOn != null && lineOn.contains("Count: 1 "),
                    "timings ON must record Count: 1 on exact timer line, got: " + lineOn);

            spm.useTimings(false);
            timer.startTiming();
            timer.stopTiming();
            String lineOffAgain = findTimerLine(dumpTimings(), timerName);
            check(lineOffAgain != null && lineOffAgain.contains("Count: 1 "),
                    "timings OFF again must stop incrementing count on exact timer line, got: " + lineOffAgain);
        } finally {
            spm.useTimings(prevTimings);
        }
    }

    private static String findTimerLine(String dump, String timerName) {
        String prefix = "    " + timerName + " Time:";
        for (String line : dump.split("\\r?\\n")) {
            if (line.startsWith(prefix)) {
                return line;
            }
        }
        return null;
    }

    private static String dumpTimings() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CustomTimingsHandler.printTimings(new PrintStream(baos, true, StandardCharsets.UTF_8));
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static int countAsyncLoadTickets(World world, int cx, int cz) {
        ServerChunkCache source = ((CraftWorld) world).getHandle().getChunkSource();
        List<Ticket> tickets = source.ticketStorage.getTickets(ChunkPos.pack(cx, cz));
        int count = 0;
        for (Ticket t : tickets) {
            if (t.getType() == TicketType.ASYNC_LOAD) {
                count++;
            }
        }
        return count;
    }

    private void verifyAsyncChunksAndTeleport(World world, int tickBefore) throws Exception {
        // 4a. Already-loaded chunk fast path on main thread
        world.getChunkAt(0, 0);
        CompletableFuture<Chunk> loadedFast = world.getChunkAtAsync(0, 0);
        check(loadedFast.isDone(), "already-loaded chunk on main thread must complete immediately");
        Chunk c0 = loadedFast.get();
        check(c0 != null && c0.getX() == 0 && c0.getZ() == 0 && c0.isLoaded(), "loaded chunk valid");

        // 4b. Ungenerated chunk with gen=false must return null and NOT generate
        final int absentX = 512, absentZ = 512;
        check(!world.isChunkLoaded(absentX, absentZ), "absent chunk not loaded initially");
        AtomicBoolean absentCbRan = new AtomicBoolean(false);
        AtomicBoolean absentCbOnMain = new AtomicBoolean(false);
        AtomicReference<Chunk> absentCbVal = new AtomicReference<>(c0);
        CompletableFuture<Chunk> absentFuture = world.getChunkAtAsync(absentX, absentZ, false);
        world.getChunkAtAsync(absentX, absentZ, false, chunk -> {
            absentCbOnMain.set(Bukkit.isPrimaryThread());
            absentCbVal.set(chunk);
            absentCbRan.set(true);
        });

        // 4c. Coalesced concurrent gen=true + urgent + cancelled copy + ChunkLoadEvent order
        final int genX = 400, genZ = 400;
        AtomicBoolean loadEventSeenBeforeCallback = new AtomicBoolean(false);
        AtomicBoolean loadEventFired = new AtomicBoolean(false);
        Listener loadWatcher = new Listener() {
            @EventHandler
            public void onChunkLoad(ChunkLoadEvent event) {
                if (event.getChunk().getX() == genX && event.getChunk().getZ() == genZ) {
                    loadEventFired.set(true);
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(loadWatcher, this);

        CompletableFuture<Chunk> f1 = world.getChunkAtAsync(genX, genZ);
        CompletableFuture<Chunk> f2 = world.getChunkAtAsyncUrgently(genX, genZ);
        CompletableFuture<Chunk> f3 = world.getChunkAtAsync(new Location(world, (genX << 4) + 5, 64, (genZ << 4) + 7));
        CompletableFuture<Chunk> fCancelled = world.getChunkAtAsync(genX, genZ);
        fCancelled.cancel(true); // cancelling one caller's copy MUST NOT break f1/f2/f3 or leak ticket

        AtomicBoolean f1OnMain = new AtomicBoolean(false);
        AtomicBoolean f1LoadedInsideCb = new AtomicBoolean(false);
        CompletableFuture<Void> f1Check = f1.thenAccept(chunk -> {
            f1OnMain.set(Bukkit.isPrimaryThread());
            f1LoadedInsideCb.set(chunk != null && chunk.isLoaded());
            loadEventSeenBeforeCallback.set(loadEventFired.get());
        });

        // 4d. Off-thread getChunkAtAsync (both unloaded & already loaded) + off-thread Consumer primary-thread affinity (H4)
        final int offX = 401, offZ = 401;
        CompletableFuture<Chunk> offUnloaded = CompletableFuture.supplyAsync(() -> world.getChunkAtAsync(offX, offZ, true))
                .thenCompose(f -> f);
        CompletableFuture<Chunk> offLoaded = CompletableFuture.supplyAsync(() -> world.getChunkAtAsync(0, 0, true))
                .thenCompose(f -> f);
        CompletableFuture<Boolean> offConsumerOnMain = new CompletableFuture<>();
        CompletableFuture.runAsync(() -> world.getChunkAtAsync(0, 0, true, chunk ->
                offConsumerOnMain.complete(Bukkit.isPrimaryThread() && chunk != null && chunk.getX() == 0 && chunk.getZ() == 0)
        ));

        // 4d2. Proto-chunk on disk must NOT generate when gen=false (H3)
        final int protoX = 520, protoZ = 520;
        check(!world.isChunkGenerated(protoX, protoZ), "proto test coord must be unused");
        CompoundTag protoTag = new CompoundTag();
        int dataVersion = net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version();
        protoTag.putInt("DataVersion", dataVersion);
        protoTag.putInt("xPos", protoX);
        protoTag.putInt("zPos", protoZ);
        protoTag.putInt("yPos", -4);
        protoTag.putString(dataVersion >= 5100 ? "status" : "Status", "minecraft:structure_starts");
        ((CraftWorld) world).getHandle().getChunkSource().chunkMap.write(new ChunkPos(protoX, protoZ), protoTag).join();
        CompletableFuture<Chunk> protoNoGenFuture = world.getChunkAtAsync(protoX, protoZ, false);

        // 4d3. Stale positive chunkTypeCache entry + absent disk chunk (H3):
        // Must enter scheduleChunkLoad, reject without crashing via GenerationChunkHolder, return null,
        // NOT generate the chunk, and allow a subsequent gen=true load on the same coords to succeed cleanly!
        final int staleX = 530, staleZ = 530;
        check(!world.isChunkGenerated(staleX, staleZ), "stale cache test coord must be unused");
        net.minecraft.server.level.ChunkMap chunkMap = ((CraftWorld) world).getHandle().getChunkSource().chunkMap;
        Field cacheField = net.minecraft.server.level.ChunkMap.class.getDeclaredField("chunkTypeCache");
        cacheField.setAccessible(true);
        Field cacheLockField = net.minecraft.server.level.ChunkMap.class.getDeclaredField("chunkTypeCacheLock");
        cacheLockField.setAccessible(true);
        synchronized (cacheLockField.get(chunkMap)) {
            ((it.unimi.dsi.fastutil.longs.Long2ByteMap) cacheField.get(chunkMap)).put(ChunkPos.pack(staleX, staleZ), (byte) 1);
        }
        CompletableFuture<Chunk> staleNoGenFuture = world.getChunkAtAsync(staleX, staleZ, false);

        // 4e. Entity.teleportAsync with defensive Location clone & invalid argument checks
        world.setChunkForceLoaded(0, 0, true);
        Pig pig = (Pig) world.spawnEntity(new Location(world, 2.5, 65.0, 2.5), EntityType.PIG);
        pig.setInvulnerable(true);
        try {
            pig.teleportAsync(null);
            throw new AssertionError("Expected IAE for null location");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            pig.teleportAsync(new Location(world, Double.NaN, 65.0, 0.0));
            throw new AssertionError("Expected IAE for NaN location");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        final int tpX = 405, tpZ = 405;
        final double targetX = (tpX << 4) + 8.5;
        final double targetY = 70.0;
        final double targetZ = (tpZ << 4) + 8.5;
        Location mutableLoc = new Location(world, targetX, targetY, targetZ, 45.0f, 10.0f);
        CompletableFuture<Boolean> tpFuture = pig.teleportAsync(mutableLoc, TeleportCause.PLUGIN);
        // Phase 2 reuses the pig. Keep its new chunk loaded, or it may unload with the pig before then.
        tpFuture.thenRun(() -> world.setChunkForceLoaded(tpX, tpZ, true));
        // Mutate immediately after call to prove defensive clone
        mutableLoc.setX(0.0);
        mutableLoc.setZ(0.0);
        mutableLoc.setYaw(0.0f);

        // Removed entity teleportAsync -> false
        Pig deadPig = (Pig) world.spawnEntity(new Location(world, 3.5, 65.0, 3.5), EntityType.PIG);
        deadPig.remove();
        CompletableFuture<Boolean> deadTpFuture = deadPig.teleportAsync(new Location(world, 4.5, 65.0, 4.5));

        CompletableFuture<Void> phase1 = CompletableFuture.allOf(
                absentFuture, f1Check, f2, f3, offUnloaded, offLoaded, offConsumerOnMain, protoNoGenFuture, staleNoGenFuture, tpFuture, deadTpFuture
        );

        phase1.whenComplete((ignored, err) -> Bukkit.getScheduler().runTask(this, () -> {
            HandlerList.unregisterAll(loadWatcher);
            try {
                check(err == null, "phase1 error: " + err);
                check(Bukkit.getCurrentTick() > tickBefore, "getCurrentTick advanced across ticks");

                // Validate absent chunk (gen=false)
                check(absentFuture.getNow(c0) == null, "absent chunk gen=false must be null");
                check(absentCbRan.get() && absentCbOnMain.get() && absentCbVal.get() == null, "absent consumer callback");
                check(!world.isChunkLoaded(absentX, absentZ) && !world.isChunkGenerated(absentX, absentZ),
                        "gen=false must not generate absent chunk");
                check(countAsyncLoadTickets(world, absentX, absentZ) == 0, "no leaked ticket on absent chunk");

                // Validate coalesced gen=true + cancelled copy
                Chunk c1 = f1.getNow(null);
                Chunk c2 = f2.getNow(null);
                Chunk c3 = f3.getNow(null);
                check(c1 != null && c2 != null && c3 != null, "coalesced chunks non-null");
                check(c1.getX() == genX && c1.getZ() == genZ, "coalesced coords match");
                check(f1OnMain.get(), "getChunkAtAsync callback must run on primary thread");
                check(f1LoadedInsideCb.get(), "chunk must be loaded during callback");
                check(loadEventSeenBeforeCallback.get(), "ChunkLoadEvent must fire before async callback");
                check(countAsyncLoadTickets(world, genX, genZ) == 0, "no leaked ASYNC_LOAD ticket on gen chunk");

                // Validate off-thread loads + Consumer primary-thread affinity + proto-chunk no-gen
                Chunk co1 = offUnloaded.getNow(null);
                Chunk co0 = offLoaded.getNow(null);
                check(co1 != null && co1.getX() == offX && co1.getZ() == offZ, "off-thread unloaded chunk valid");
                check(co0 != null && co0.getX() == 0 && co0.getZ() == 0, "off-thread loaded chunk valid");
                check(Boolean.TRUE.equals(offConsumerOnMain.getNow(Boolean.FALSE)),
                        "off-thread Consumer<Chunk> callback must execute on primary thread");
                check(countAsyncLoadTickets(world, offX, offZ) == 0, "no leaked ASYNC_LOAD ticket on off-thread chunk");
                check(protoNoGenFuture.getNow(c0) == null, "proto-chunk on disk must return null for gen=false");
                check(!world.isChunkLoaded(protoX, protoZ), "proto-chunk must not be promoted to FULL by gen=false");
                check(countAsyncLoadTickets(world, protoX, protoZ) == 0, "no leaked ASYNC_LOAD ticket on proto chunk");
                check(staleNoGenFuture.getNow(c0) == null, "stale chunkTypeCache gen=false must reject cleanly with null");
                check(!world.isChunkLoaded(staleX, staleZ) && !world.isChunkGenerated(staleX, staleZ),
                        "stale chunkTypeCache gen=false must never generate chunk");
                check(countAsyncLoadTickets(world, staleX, staleZ) == 0, "no leaked ASYNC_LOAD ticket on stale chunk");

                // Validate teleportAsync
                check(Boolean.TRUE.equals(tpFuture.getNow(Boolean.FALSE)),
                        "teleportAsync succeeded (valid=" + pig.isValid() + ", dead=" + pig.isDead() + ")");
                Location actualLoc = pig.getLocation();
                check(Math.abs(actualLoc.getX() - targetX) < 1e-4
                        && Math.abs(actualLoc.getY() - targetY) < 1e-4
                        && Math.abs(actualLoc.getZ() - targetZ) < 1e-4
                        && Math.abs(actualLoc.getYaw() - 45.0f) < 1e-3
                        && Math.abs(actualLoc.getPitch() - 10.0f) < 1e-3,
                        "teleportAsync defensive clone location: " + actualLoc);
                check(Boolean.FALSE.equals(deadTpFuture.getNow(Boolean.TRUE)), "removed entity teleportAsync must return false");
                check(countAsyncLoadTickets(world, tpX, tpZ) == 0, "no leaked ASYNC_LOAD ticket on teleport chunk");

                // Phase 2: Save + unload (genX, genZ), reload with gen=false, off-thread teleportAsync,
                // and cross-world EntityTeleportEvent cancellation returning false (M2)
                world.setChunkForceLoaded(tpX, tpZ, true);
                boolean unloaded = world.unloadChunk(genX, genZ, true);
                check(unloaded && !world.isChunkLoaded(genX, genZ), "chunk unloaded for gen=false disk reload test");

                final int tp2X = 406, tp2Z = 406;
                CompletableFuture<Chunk> reloadExisting = world.getChunkAtAsync(genX, genZ, false);
                CompletableFuture<Chunk> staleThenGenerate = world.getChunkAtAsync(staleX, staleZ, true);
                CompletableFuture<Boolean> offThreadTp = CompletableFuture.supplyAsync(() ->
                        pig.teleportAsync(new Location(world, (tp2X << 4) + 4.5, 72.0, (tp2Z << 4) + 4.5))
                ).thenCompose(f -> f);

                World otherWorld = null;
                for (World w : Bukkit.getWorlds()) {
                    if (!w.equals(world)) {
                        otherWorld = w;
                        break;
                    }
                }
                check(otherWorld != null, "second dimension must exist to verify cross-world teleportAsync cancellation");
                final AtomicBoolean crossWorldEventFired = new AtomicBoolean(false);
                final Listener cancelCrossWorld = new Listener() {
                    @EventHandler
                    public void onTeleport(EntityTeleportEvent event) {
                        if (event.getEntity().equals(pig)) {
                            crossWorldEventFired.set(true);
                            event.setCancelled(true);
                        }
                    }
                };
                final World crossWorldTarget = otherWorld;
                Bukkit.getPluginManager().registerEvents(cancelCrossWorld, this);
                CompletableFuture<Boolean> cancelledCrossWorldTp = offThreadTp.thenCompose(ok ->
                        pig.teleportAsync(new Location(crossWorldTarget, 8.5, 70.0, 8.5), TeleportCause.COMMAND)
                );

                CompletableFuture.allOf(reloadExisting, staleThenGenerate, offThreadTp, cancelledCrossWorldTp).whenComplete((ignored2, err2) ->
                        Bukkit.getScheduler().runTask(this, () -> {
                            HandlerList.unregisterAll(cancelCrossWorld);
                            try {
                                check(err2 == null, "phase2 error: " + err2);
                                Chunk reloaded = reloadExisting.getNow(null);
                                check(reloaded != null && reloaded.getX() == genX && reloaded.getZ() == genZ,
                                        "gen=false must load existing saved chunk from disk");
                                check(countAsyncLoadTickets(world, genX, genZ) == 0, "no leaked ticket after disk reload");
                                Chunk recovered = staleThenGenerate.getNow(null);
                                check(recovered != null && recovered.getX() == staleX && recovered.getZ() == staleZ,
                                        "gen=true after rejected gen=false must generate cleanly");
                                check(countAsyncLoadTickets(world, staleX, staleZ) == 0, "no leaked ticket after stale recovery");
                                check(Boolean.TRUE.equals(offThreadTp.getNow(Boolean.FALSE)), "off-thread teleportAsync succeeded (valid=" + pig.isValid() + ", dead=" + pig.isDead() + ")");
                                check(Math.abs(pig.getLocation().getX() - ((tp2X << 4) + 4.5)) < 1e-4, "off-thread teleportAsync moved pig");
                                check(countAsyncLoadTickets(world, tp2X, tp2Z) == 0, "no leaked ticket after off-thread tp");
                                check(crossWorldEventFired.get(), "cross-world EntityTeleportEvent must fire");
                                check(Boolean.FALSE.equals(cancelledCrossWorldTp.getNow(Boolean.TRUE)),
                                        "cancelled cross-world teleportAsync must return false");
                                check(pig.getWorld().equals(world), "cancelled cross-world pig stayed in overworld");

                                pig.remove();
                                world.setChunkForceLoaded(0, 0, false);
                                world.setChunkForceLoaded(tpX, tpZ, false);
                                getLogger().info("PAPER_API_OK tps=" + String.format("%.2f", Bukkit.getTPS()[0])
                                        + " avgMs=" + String.format("%.3f", Bukkit.getAverageTickTime())
                                        + " tick=" + Bukkit.getCurrentTick());
                            } catch (Throwable t) {
                                getLogger().severe("VerifyPaperApi phase2 failed: " + t);
                                t.printStackTrace();
                            } finally {
                                Bukkit.shutdown();
                            }
                        })
                );
            } catch (Throwable t) {
                getLogger().severe("VerifyPaperApi phase1 failed: " + t);
                t.printStackTrace();
                Bukkit.shutdown();
            }
        }));
    }
}
