package net.minecraft.util;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-config automatic memory governance for PillowMC (Java 21+ compatible).
 *
 * <p>Applies safe runtime defaults without requiring operators to pass JVM flags:
 * <ul>
 *   <li>Caps Netty pooled allocator arenas and chunk order before Netty initializes.</li>
 *   <li>Tunes HotSpot manageable G1 heap-free ratios ({@code MinHeapFreeRatio=5},
 *       {@code MaxHeapFreeRatio=20}) and adaptive {@code G1PeriodicGCInterval} via
 *       {@link HotSpotDiagnosticMXBean} so committed heap shrinks back to the OS once idle
 *       while pausing periodic GC automatically under heavy tick load.</li>
 *   <li>Invokes Linux glibc {@code malloc_trim(0)} off-thread via Panama FFM reflection when
 *       running on Java 22+ to reclaim native allocator arenas automatically.</li>
 * </ul>
 *
 * <p>Explicit JVM CLI flags and system properties always take precedence. Set
 * {@code -Dpillowmc.autoMemory=false} to disable automatic memory governance completely.
 */
public final class PillowMemoryGovernor {

    private static final String DISABLE_PROP = "pillowmc.autoMemory";
    private static final String PERIODIC_MS_ACTIVE = "2000";
    private static final long NATIVE_TRIM_MIN_INTERVAL_NANOS = 10_000_000_000L; // 10s
    private static final long WORLDGEN_BURST_WINDOW_NANOS = 2_000_000_000L; // 2s
    private static final long WORLDGEN_BURST_COOLDOWN_NANOS = 10_000_000_000L; // 10s
    private static final int WORLDGEN_BURST_THRESHOLD = 4;

    private static final Object GC_LOCK = new Object();
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean READY_GC_APPLIED = new AtomicBoolean(false);
    private static final AtomicBoolean TRIM_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicInteger ACTIVE_WORLDGEN = new AtomicInteger(0);

    private static volatile boolean enabled;
    private static volatile boolean gcManaged;
    private static volatile boolean minFreeManaged;
    private static volatile boolean maxFreeManaged;
    private static volatile int appliedMinFree = 5;
    private static volatile int appliedMaxFree = 20;
    private static volatile boolean periodicManaged;
    private static volatile boolean periodicPaused;
    private static volatile boolean worldgenBurstRelaxed;
    private static volatile long lastWorldgenEndNanos;
    private static long burstWindowStartNanos;
    private static int burstWindowCount;
    private static volatile boolean nettyCapped;
    private static volatile boolean nativeTrimAvailable;
    private static volatile @org.jspecify.annotations.Nullable MethodHandle mallocTrimHandle;
    private static volatile boolean hasNativeTrimmed;
    private static volatile long lastNativeTrimNanos;
    private static volatile @org.jspecify.annotations.Nullable ExecutorService trimExecutor;

    private PillowMemoryGovernor() {}

    /**
     * Must be invoked as early as possible (before Netty, Log4j, or Minecraft bootstrap).
     * Idempotent across bootstrap and main entrypoints.
     *
     * <p>Note: On heaps &lt;= 1 GiB (or when direct launch is bypassed), HotSpot G1 heap-free ratios and
     * periodic GC are deferred until {@link #onServerReady()} so startup allocations do not thrash G1
     * evacuation pauses; on &gt;= 1.5 GiB G1 heaps, the direct launcher injects 5%/20% at JVM startup
     * unless overridden by operator flags.
     */
    public static void initEarly() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        if ("false".equalsIgnoreCase(System.getProperty(DISABLE_PROP))) {
            enabled = false;
            return;
        }
        enabled = true;
        applyNettyAndLoggingCaps();
        initNativeTrimHandle();
    }

    private static void applyNettyAndLoggingCaps() {
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        int arenas = Math.max(2, Math.min(4, cpus / 4));
        boolean changed = false;
        changed |= setDefaultProp("io.netty.allocator.numDirectArenas", Integer.toString(arenas));
        changed |= setDefaultProp("io.netty.allocator.numHeapArenas", Integer.toString(arenas));
        // maxOrder=9 -> 2 MiB pool chunks instead of Netty's 16 MiB default (pageSize=8 KiB << 9)
        changed |= setDefaultProp("io.netty.allocator.maxOrder", "9");
        // Avoid pinning per-thread ByteBuf caches on 50+ non-Netty worker threads
        changed |= setDefaultProp("io.netty.allocator.useCacheForAllThreads", "false");
        setDefaultProp("log4j2.disable.jmx", "true");
        nettyCapped = changed;
    }

    private static boolean setDefaultProp(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
            return true;
        }
        return false;
    }

    private static void applyHotSpotManageableOptions() {
        List<String> vmArgs;
        HotSpotDiagnosticMXBean hs;
        try {
            vmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
            hs = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        } catch (Throwable ignored) {
            return;
        }
        if (hs == null) {
            return;
        }
        synchronized (GC_LOCK) {
            boolean minManaged = false;
            boolean maxManaged = false;
            boolean periodicOk = false;

            // Apply MinHeapFreeRatio BEFORE MaxHeapFreeRatio so 40/70 -> 5/20 never violates Min <= Max,
            // and check each proposed value against the effective opposite bound with per-option isolation.
            try {
                if (isOptionAutomaticallyManageable(hs, vmArgs, "MinHeapFreeRatio")) {
                    int effectiveMax = readIntOption(hs, "MaxHeapFreeRatio", 70);
                    if (effectiveMax >= 5) {
                        hs.setVMOption("MinHeapFreeRatio", "5");
                        minManaged = true;
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                if (isOptionAutomaticallyManageable(hs, vmArgs, "MaxHeapFreeRatio")) {
                    int effectiveMin = readIntOption(hs, "MinHeapFreeRatio", 40);
                    if (effectiveMin <= 20) {
                        hs.setVMOption("MaxHeapFreeRatio", "20");
                        maxManaged = true;
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                if (isG1Active(hs) && isOptionAutomaticallyManageable(hs, vmArgs, "G1PeriodicGCInterval")) {
                    hs.setVMOption("G1PeriodicGCInterval", PERIODIC_MS_ACTIVE);
                    periodicOk = true;
                }
            } catch (Throwable ignored) {
            }

            // Write periodicPaused BEFORE publishing periodicManaged so concurrent onServerTick
            // cannot observe periodicManaged=true and have its pause overwritten by false.
            minFreeManaged = minManaged;
            maxFreeManaged = maxManaged;
            appliedMinFree = 5;
            appliedMaxFree = 20;
            periodicPaused = false;
            worldgenBurstRelaxed = false;
            periodicManaged = periodicOk;
            gcManaged = minManaged || maxManaged || periodicOk;
        }
    }

    private static boolean isOptionAutomaticallyManageable(HotSpotDiagnosticMXBean hs, List<String> vmArgs, String optionName) {
        if (hasVmFlag(vmArgs, optionName)) {
            return false;
        }
        VMOption opt = hs.getVMOption(optionName);
        if (opt == null) {
            return false;
        }
        VMOption.Origin origin = opt.getOrigin();
        return origin == VMOption.Origin.DEFAULT || origin == VMOption.Origin.ERGONOMIC;
    }

    private static int readIntOption(HotSpotDiagnosticMXBean hs, String optionName, int fallback) {
        try {
            VMOption opt = hs.getVMOption(optionName);
            if (opt != null && opt.getValue() != null) {
                return Integer.parseInt(opt.getValue().trim());
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static boolean isG1Active(HotSpotDiagnosticMXBean hs) {
        try {
            VMOption opt = hs.getVMOption("UseG1GC");
            return opt != null && "true".equalsIgnoreCase(opt.getValue());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasVmFlag(List<String> vmArgs, String optionName) {
        String needle = "-XX:" + optionName + "=";
        for (String arg : vmArgs) {
            if (arg.startsWith(needle)) {
                return true;
            }
        }
        return false;
    }

    private static void initNativeTrimHandle() {
        if (Runtime.version().feature() < 22) {
            return;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) {
            return;
        }
        try {
            Class<?> linkerClass = Class.forName("java.lang.foreign.Linker");
            Class<?> memSegClass = Class.forName("java.lang.foreign.MemorySegment");
            Class<?> funcDescClass = Class.forName("java.lang.foreign.FunctionDescriptor");
            Class<?> memLayoutClass = Class.forName("java.lang.foreign.MemoryLayout");
            Class<?> valueLayoutClass = Class.forName("java.lang.foreign.ValueLayout");
            Class<?> optionArrayClass = Class.forName("[Ljava.lang.foreign.Linker$Option;");

            Class<?> symbolLookupClass = Class.forName("java.lang.foreign.SymbolLookup");
            Object linker = linkerClass.getMethod("nativeLinker").invoke(null);
            Object lookup = linkerClass.getMethod("defaultLookup").invoke(linker);
            Optional<?> sym = (Optional<?>) symbolLookupClass.getMethod("find", String.class).invoke(lookup, "malloc_trim");
            if (sym.isPresent()) {
                Object javaInt = valueLayoutClass.getField("JAVA_INT").get(null);
                Object javaLong = valueLayoutClass.getField("JAVA_LONG").get(null);
                Object layoutArr = java.lang.reflect.Array.newInstance(memLayoutClass, 1);
                java.lang.reflect.Array.set(layoutArr, 0, javaLong);
                Method ofMethod = funcDescClass.getMethod("of", memLayoutClass, layoutArr.getClass());
                Object desc = ofMethod.invoke(null, javaInt, layoutArr);
                Object emptyOpts = java.lang.reflect.Array.newInstance(optionArrayClass.getComponentType(), 0);
                Method downcall = linkerClass.getMethod("downcallHandle", memSegClass, funcDescClass, optionArrayClass);
                mallocTrimHandle = (MethodHandle) downcall.invoke(linker, sym.get(), desc, emptyOpts);
                nativeTrimAvailable = true;
            }
        } catch (Throwable ignored) {
            // Native access disabled, Java 21, or non-glibc (e.g. musl); stay silent and safe.
            nativeTrimAvailable = false;
        }
    }

    /**
     * Called once the server finishes spawn preparation and enters its ready state.
     * Immediately drops spawn-generation scratch buffers before G1 locks in steady-state sizing.
     */
    public static void onServerReady() {
        if (!enabled) {
            return;
        }
        IdleScratch.evictAll();
        net.minecraft.server.packs.VanillaPackResources.pillowEvictJarListingCaches();
        if (READY_GC_APPLIED.compareAndSet(false, true)) {
            applyHotSpotManageableOptions();
        }
        requestNativeTrimAsync();
    }

    /**
     * Lightweight hook called around terrain generation tasks. When sustained or concurrent
     * worldgen begins, temporarily relaxes governor-owned G1 ratios (5%/20%/2s -> 40%/70%/0)
     * to prevent evacuation-pause thrashing on small heaps, then snaps back once idle.
     */
    public static boolean onWorldgenChunkStart() {
        if (!enabled) {
            return false;
        }
        int active = ACTIVE_WORLDGEN.incrementAndGet();
        if (READY_GC_APPLIED.get() && gcManaged && !worldgenBurstRelaxed) {
            if (active >= 2 || recordWorldgenBurstStart()) {
                enterWorldgenBurst();
            }
        }
        return true;
    }

    public static void onWorldgenChunkEnd(boolean tracked) {
        if (!tracked) {
            return;
        }
        // Record timestamp BEFORE seq-cst decrement so any thread observing ACTIVE_WORLDGEN == 0
        // is guaranteed to observe the fresh completion time.
        lastWorldgenEndNanos = System.nanoTime();
        ACTIVE_WORLDGEN.decrementAndGet();
    }

    private static boolean recordWorldgenBurstStart() {
        long now = System.nanoTime();
        synchronized (GC_LOCK) {
            if (worldgenBurstRelaxed) {
                return false;
            }
            if (burstWindowCount == 0 || (now - burstWindowStartNanos) > WORLDGEN_BURST_WINDOW_NANOS) {
                burstWindowStartNanos = now;
                burstWindowCount = 1;
                return false;
            }
            return ++burstWindowCount >= WORLDGEN_BURST_THRESHOLD;
        }
    }

    private static void enterWorldgenBurst() {
        synchronized (GC_LOCK) {
            if (worldgenBurstRelaxed || !READY_GC_APPLIED.get() || !gcManaged) {
                return;
            }
            HotSpotDiagnosticMXBean hs = getHotSpotBean();
            if (hs == null) {
                return;
            }
            if (periodicManaged) {
                setVmOption(hs, "G1PeriodicGCInterval", "0");
            }
            // Raise MaxHeapFreeRatio BEFORE MinHeapFreeRatio so Min <= Max always holds.
            // On >1 GiB heaps, keep the 5%/20% free-ratio targets during worldgen bursts (only pausing periodic GC)
            // so G1GC does not over-commit 400+ MiB of empty heap headroom; keep 40%/70% relaxation on <=1 GiB heaps.
            final boolean largeHeap = Runtime.getRuntime().maxMemory() > 1024L * 1024L * 1024L;
            if (!largeHeap) {
                if (maxFreeManaged) {
                    if (setVmOption(hs, "MaxHeapFreeRatio", "70")) {
                        appliedMaxFree = 70;
                    } else {
                        appliedMaxFree = readIntOption(hs, "MaxHeapFreeRatio", appliedMaxFree);
                    }
                }
                if (minFreeManaged) {
                    int effMax = readIntOption(hs, "MaxHeapFreeRatio", 70);
                    int nextMin = Math.min(40, effMax);
                    if (setVmOption(hs, "MinHeapFreeRatio", Integer.toString(nextMin))) {
                        appliedMinFree = nextMin;
                    } else {
                        appliedMinFree = readIntOption(hs, "MinHeapFreeRatio", appliedMinFree);
                    }
                }
            }
            lastWorldgenEndNanos = System.nanoTime();
            worldgenBurstRelaxed = true;
            burstWindowCount = 0;
        }
    }

    private static void tryExitWorldgenBurst(long nowNanos) {
        if (ACTIVE_WORLDGEN.get() > 0 || (nowNanos - lastWorldgenEndNanos) < WORLDGEN_BURST_COOLDOWN_NANOS) {
            return;
        }
        boolean exited = false;
        synchronized (GC_LOCK) {
            if (!worldgenBurstRelaxed || ACTIVE_WORLDGEN.get() > 0
                    || (nowNanos - lastWorldgenEndNanos) < WORLDGEN_BURST_COOLDOWN_NANOS) {
                return;
            }
            // Dekker publish-then-recheck: clear worldgenBurstRelaxed BEFORE re-reading ACTIVE_WORLDGEN.
            // Any concurrent onWorldgenChunkStart() either incremented ACTIVE_WORLDGEN before this read
            // (so we abort the exit) or observes worldgenBurstRelaxed == false and waits on GC_LOCK
            // to immediately re-enter burst once we finish restoring idle settings.
            worldgenBurstRelaxed = false;
            if (ACTIVE_WORLDGEN.get() > 0
                    || (System.nanoTime() - lastWorldgenEndNanos) < WORLDGEN_BURST_COOLDOWN_NANOS) {
                worldgenBurstRelaxed = true;
                return;
            }
            HotSpotDiagnosticMXBean hs = getHotSpotBean();
            if (hs != null) {
                // Lower MinHeapFreeRatio BEFORE MaxHeapFreeRatio so Min <= Max always holds.
                if (minFreeManaged) {
                    if (setVmOption(hs, "MinHeapFreeRatio", "5")) {
                        appliedMinFree = 5;
                    } else {
                        appliedMinFree = readIntOption(hs, "MinHeapFreeRatio", appliedMinFree);
                    }
                }
                if (maxFreeManaged) {
                    int effMin = readIntOption(hs, "MinHeapFreeRatio", 5);
                    int nextMax = Math.max(20, effMin);
                    if (setVmOption(hs, "MaxHeapFreeRatio", Integer.toString(nextMax))) {
                        appliedMaxFree = nextMax;
                    } else {
                        appliedMaxFree = readIntOption(hs, "MaxHeapFreeRatio", appliedMaxFree);
                    }
                }
                if (periodicManaged && !periodicPaused) {
                    setVmOption(hs, "G1PeriodicGCInterval", PERIODIC_MS_ACTIVE);
                }
            }
            burstWindowCount = 0;
            exited = true;
        }
        if (exited && nativeTrimAvailable) {
            requestNativeTrimAsync();
        }
    }

    /**
     * PillowMC: immediately reclaims transient worldgen scratch and restores tight idle heap ratios
     * when a /pillow pregen job finishes and flushes, avoiding a 10+ second post-pregen RSS tail.
     */
    public static void onPregenFinished() {
        IdleScratch.evictAll();
        if (!enabled || !READY_GC_APPLIED.get()) {
            return;
        }
        boolean exited = false;
        if (worldgenBurstRelaxed && ACTIVE_WORLDGEN.get() == 0) {
            synchronized (GC_LOCK) {
                if (worldgenBurstRelaxed && ACTIVE_WORLDGEN.get() == 0) {
                    worldgenBurstRelaxed = false;
                    if (ACTIVE_WORLDGEN.get() > 0) {
                        worldgenBurstRelaxed = true;
                    } else {
                        HotSpotDiagnosticMXBean hs = getHotSpotBean();
                        if (hs != null) {
                            if (minFreeManaged) {
                                if (setVmOption(hs, "MinHeapFreeRatio", "5")) {
                                    appliedMinFree = 5;
                                } else {
                                    appliedMinFree = readIntOption(hs, "MinHeapFreeRatio", appliedMinFree);
                                }
                            }
                            if (maxFreeManaged) {
                                int effMin = readIntOption(hs, "MinHeapFreeRatio", 5);
                                int nextMax = Math.max(20, effMin);
                                if (setVmOption(hs, "MaxHeapFreeRatio", Integer.toString(nextMax))) {
                                    appliedMaxFree = nextMax;
                                } else {
                                    appliedMaxFree = readIntOption(hs, "MaxHeapFreeRatio", appliedMaxFree);
                                }
                            }
                            if (periodicManaged && !periodicPaused) {
                                setVmOption(hs, "G1PeriodicGCInterval", PERIODIC_MS_ACTIVE);
                            }
                        }
                        burstWindowCount = 0;
                        exited = true;
                    }
                }
            }
        }
        if ((exited || !worldgenBurstRelaxed) && nativeTrimAvailable) {
            requestNativeTrimAsync();
        }
    }

    /**
     * Lightweight per-tick hook. Runs only once every 32 ticks with zero allocations after server ready.
     * Pauses periodic G1 uncommit cycles during heavy tick load and restores tight heap ratios after worldgen bursts.
     */
    public static void onServerTick(float smoothedTickMs, int tickCount) {
        if (!enabled || !READY_GC_APPLIED.get() || (tickCount & 31) != 0) {
            return;
        }
        if (worldgenBurstRelaxed) {
            tryExitWorldgenBurst(System.nanoTime());
        }
        if (periodicManaged) {
            if (!periodicPaused && smoothedTickMs >= 30.0F) {
                synchronized (GC_LOCK) {
                    if (!periodicPaused) {
                        setPeriodicGcInterval("0");
                        periodicPaused = true;
                    }
                }
            } else if (periodicPaused && smoothedTickMs <= 20.0F) {
                synchronized (GC_LOCK) {
                    if (periodicPaused) {
                        periodicPaused = false;
                        if (!worldgenBurstRelaxed) {
                            setPeriodicGcInterval(PERIODIC_MS_ACTIVE);
                        }
                    }
                }
            }
        }
        if (nativeTrimAvailable && !worldgenBurstRelaxed && smoothedTickMs <= 20.0F && tickCount > 0 && (tickCount & 255) == 0) {
            requestNativeTrimAsync();
        }
    }

    private static @org.jspecify.annotations.Nullable HotSpotDiagnosticMXBean getHotSpotBean() {
        try {
            return ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean setVmOption(HotSpotDiagnosticMXBean hs, String option, String value) {
        try {
            hs.setVMOption(option, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setPeriodicGcInterval(String value) {
        HotSpotDiagnosticMXBean hs = getHotSpotBean();
        if (hs != null) {
            setVmOption(hs, "G1PeriodicGCInterval", value);
        }
    }

    public static void requestNativeTrimAsync() {
        MethodHandle mh = mallocTrimHandle;
        if (!nativeTrimAvailable || mh == null) {
            return;
        }
        long now = System.nanoTime();
        if (hasNativeTrimmed && now - lastNativeTrimNanos < NATIVE_TRIM_MIN_INTERVAL_NANOS) {
            return;
        }
        if (!TRIM_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        lastNativeTrimNanos = now;
        hasNativeTrimmed = true;
        try {
            ExecutorService exec = getTrimExecutor();
            exec.execute(() -> {
                try {
                    int ignored = (int) mh.invokeExact(0L);
                } catch (Throwable t) {
                    nativeTrimAvailable = false;
                    mallocTrimHandle = null;
                } finally {
                    TRIM_IN_FLIGHT.set(false);
                }
            });
        } catch (Throwable submitError) {
            TRIM_IN_FLIGHT.set(false);
        }
    }

    private static ExecutorService getTrimExecutor() {
        ExecutorService exec = trimExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (PillowMemoryGovernor.class) {
            if (trimExecutor == null) {
                trimExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "PillowMC-MemTrim");
                    t.setDaemon(true);
                    return t;
                });
            }
            return trimExecutor;
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static boolean isGcManaged() {
        return gcManaged;
    }

    public static boolean isNettyCapped() {
        return nettyCapped;
    }

    public static boolean isNativeTrimAvailable() {
        return nativeTrimAvailable;
    }

    public static boolean isWorldgenBurstRelaxed() {
        return worldgenBurstRelaxed;
    }

    public static String statusSummary() {
        if (!enabled) {
            return "off";
        }
        boolean burst = worldgenBurstRelaxed;
        int curMin = appliedMinFree;
        int curMax = appliedMaxFree;
        StringBuilder sb = new StringBuilder("on(");
        boolean wrotePart = false;
        if (minFreeManaged && maxFreeManaged) {
            sb.append(curMin).append("%/").append(curMax).append('%');
            wrotePart = true;
        } else if (minFreeManaged) {
            sb.append("min=").append(curMin).append('%');
            wrotePart = true;
        } else if (maxFreeManaged) {
            sb.append("max=").append(curMax).append('%');
            wrotePart = true;
        }
        if (periodicManaged) {
            if (wrotePart) {
                sb.append(',');
            }
            sb.append(burst ? "periodic=burst" : (periodicPaused ? "periodic=paused" : "periodic=2s"));
            wrotePart = true;
        }
        if (!wrotePart) {
            sb.append("custom-gc");
        }
        if (nettyCapped) {
            sb.append(",netty-capped");
        }
        if (nativeTrimAvailable) {
            sb.append(",glibc-trim");
        }
        sb.append(')');
        return sb.toString();
    }
}
