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
 *       {@code MaxHeapFreeRatio=20} while idle; relaxed to {@code 25%/50%} while players are
 *       connected and {@code 40%/70%} during small-heap or low-core active worldgen bursts)
 *       and adaptive {@code G1PeriodicGCInterval} ({@code 2s} idle, {@code 30s} active players,
 *       paused under load or worldgen bursts) via {@link HotSpotDiagnosticMXBean}.</li>
 *   <li>Invokes Linux glibc {@code malloc_trim(0)} off-thread via Panama FFM reflection when
 *       running on Java 22+ to reclaim native allocator arenas automatically while idle.</li>
 * </ul>
 *
 * <p>Explicit JVM CLI flags and system properties always take precedence. Set
 * {@code -Dpillowmc.autoMemory=false} to disable automatic memory governance completely.
 */
public final class PillowMemoryGovernor {

    private static final String DISABLE_PROP = "pillowmc.autoMemory";
    private static final String WORKER_NICE_PROP = "pillowmc.workerNice";
    private static final int DEFAULT_WORKER_NICE = 10;
    private static final int LINUX_PRIO_PROCESS = 0;
    private static final String PERIODIC_MS_IDLE = "2000";
    private static final String PERIODIC_MS_ACTIVE_PLAYERS = "30000";
    private static final int IDLE_MIN_FREE = 5;
    private static final int IDLE_MAX_FREE = 20;
    private static final int ACTIVE_MIN_FREE = 25;
    private static final int ACTIVE_MAX_FREE = 50;
    private static final int BURST_MIN_FREE = 40;
    private static final int BURST_MAX_FREE = 70;
    private static final long NATIVE_TRIM_MIN_INTERVAL_NANOS = 10_000_000_000L; // 10s
    private static final long WORLDGEN_BURST_WINDOW_NANOS = 2_000_000_000L; // 2s
    private static final long WORLDGEN_BURST_COOLDOWN_NANOS = 10_000_000_000L; // 10s
    private static final long PLAYER_COOLDOWN_NANOS = 15_000_000_000L; // 15s
    private static final int WORLDGEN_BURST_THRESHOLD = 4;

    private static final Object GC_LOCK = new Object();
    private static final Object OS_PRIO_LOCK = new Object();
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean READY_GC_APPLIED = new AtomicBoolean(false);
    private static final AtomicBoolean TRIM_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicInteger ACTIVE_WORLDGEN = new AtomicInteger(0);

    private static volatile boolean enabled;
    private static volatile boolean gcManaged;
    private static volatile boolean minFreeManaged;
    private static volatile boolean maxFreeManaged;
    private static volatile int appliedMinFree = IDLE_MIN_FREE;
    private static volatile int appliedMaxFree = IDLE_MAX_FREE;
    private static volatile boolean periodicManaged;
    private static volatile boolean periodicPaused;
    private static volatile String appliedPeriodic = "";
    private static volatile boolean playersActive;
    private static volatile boolean lastTickHadPlayers;
    private static volatile long lastPlayerSeenNanos;
    private static volatile boolean worldgenBurstRelaxed;
    private static volatile boolean pregenActive;
    private static volatile long lastWorldgenEndNanos;
    private static long burstWindowStartNanos;
    private static int burstWindowCount;
    private static volatile boolean nettyCapped;
    private static volatile boolean nativeTrimAvailable;
    private static volatile @org.jspecify.annotations.Nullable MethodHandle mallocTrimHandle;
    private static volatile @org.jspecify.annotations.Nullable MethodHandle getPriorityHandle;
    private static volatile @org.jspecify.annotations.Nullable MethodHandle setPriorityHandle;
    private static volatile boolean osPrioInitialized;
    private static volatile boolean osPriorityAvailable;
    private static volatile boolean hasNativeTrimmed;
    private static volatile long lastNativeTrimNanos;
    private static volatile @org.jspecify.annotations.Nullable ExecutorService trimExecutor;

    private PillowMemoryGovernor() {}

    /**
     * Must be invoked as early as possible (before Netty, Log4j, or Minecraft bootstrap).
     * Idempotent across bootstrap and main entrypoints.
     *
     * <p>Note: On heaps &lt;= 1 GiB or low-core hosts (&lt;= 4 CPUs), HotSpot G1 heap-free ratios and
     * periodic GC are deferred until {@link #onServerReady()} so startup allocations do not thrash G1
     * evacuation pauses; on &gt;= 5-CPU, &gt;= 1.5 GiB G1 heaps, the direct launcher injects 5%/20%
     * with {@code -Dpillowmc.autoG1Ratios=true} so this governor can still relax ratios when players join.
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
            boolean launcherOwnedPair = isLauncherOwnedRatioPair(hs, vmArgs);
            try {
                if (launcherOwnedPair || isOptionAutomaticallyManageable(hs, vmArgs, "MinHeapFreeRatio")) {
                    int effectiveMax = readIntOption(hs, "MaxHeapFreeRatio", 70);
                    if (effectiveMax >= IDLE_MIN_FREE) {
                        hs.setVMOption("MinHeapFreeRatio", Integer.toString(IDLE_MIN_FREE));
                        minManaged = true;
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                if (launcherOwnedPair || isOptionAutomaticallyManageable(hs, vmArgs, "MaxHeapFreeRatio")) {
                    int effectiveMin = readIntOption(hs, "MinHeapFreeRatio", 40);
                    if (effectiveMin <= IDLE_MAX_FREE) {
                        hs.setVMOption("MaxHeapFreeRatio", Integer.toString(IDLE_MAX_FREE));
                        maxManaged = true;
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                if (isG1Active(hs) && isOptionAutomaticallyManageable(hs, vmArgs, "G1PeriodicGCInterval")) {
                    hs.setVMOption("G1PeriodicGCInterval", PERIODIC_MS_IDLE);
                    periodicOk = true;
                }
            } catch (Throwable ignored) {
            }

            // Write periodicPaused BEFORE publishing periodicManaged so concurrent onServerTick
            // cannot observe periodicManaged=true and have its pause overwritten by false.
            minFreeManaged = minManaged;
            maxFreeManaged = maxManaged;
            appliedMinFree = IDLE_MIN_FREE;
            appliedMaxFree = IDLE_MAX_FREE;
            appliedPeriodic = periodicOk ? PERIODIC_MS_IDLE : "";
            periodicPaused = false;
            playersActive = false;
            lastTickHadPlayers = false;
            worldgenBurstRelaxed = false;
            periodicManaged = periodicOk;
            gcManaged = minManaged || maxManaged || periodicOk;
        }
    }

    private static boolean isLauncherOwnedRatioPair(HotSpotDiagnosticMXBean hs, List<String> vmArgs) {
        // When PillowMC's own direct launcher injected the exact 5%/20% G1 ratio pair (verified by
        // directLaunched + autoG1Ratios + exact unique CLI flags + exact live values for BOTH bounds),
        // retain governor ownership so ratios can still relax when real players connect.
        // Requiring both bounds together prevents mixed operator flags (e.g. Min=5, Max=45) from being reclaimed.
        if (!Boolean.getBoolean("pillowmc.directLaunched") || !Boolean.getBoolean("pillowmc.autoG1Ratios")) {
            return false;
        }
        return matchesExactSingleLiveFlag(hs, vmArgs, "MinHeapFreeRatio", IDLE_MIN_FREE)
                && matchesExactSingleLiveFlag(hs, vmArgs, "MaxHeapFreeRatio", IDLE_MAX_FREE);
    }

    private static boolean matchesExactSingleLiveFlag(HotSpotDiagnosticMXBean hs, List<String> vmArgs, String optionName, int expectedInt) {
        String needle = "-XX:" + optionName + "=";
        String expectedVal = Integer.toString(expectedInt);
        String expectedFlag = needle + expectedVal;
        int matches = 0;
        for (String arg : vmArgs) {
            if (arg.startsWith(needle)) {
                if (!expectedFlag.equals(arg)) {
                    return false;
                }
                matches++;
            }
        }
        if (matches != 1) {
            return false;
        }
        VMOption opt = hs.getVMOption(optionName);
        return opt != null && expectedVal.equals(opt.getValue() != null ? opt.getValue().trim() : null);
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
     * Parses {@code -Dpillowmc.workerNice} (default {@code 10}, valid {@code 1..19}; {@code 0} or
     * {@code false} disables Linux OS worker priority lowering).
     */
    static int computeWorkerNiceTarget(String rawProp) {
        if (rawProp == null || rawProp.isBlank()) {
            return DEFAULT_WORKER_NICE;
        }
        String trimmed = rawProp.trim().toLowerCase(Locale.ROOT);
        if ("false".equals(trimmed) || "off".equals(trimmed) || "0".equals(trimmed)) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed <= 0) {
                return 0;
            }
            return Math.min(19, parsed);
        } catch (NumberFormatException ignored) {
            return DEFAULT_WORKER_NICE;
        }
    }

    private static void ensureOsPriorityHandles() {
        if (osPrioInitialized) {
            return;
        }
        synchronized (OS_PRIO_LOCK) {
            if (osPrioInitialized) {
                return;
            }
            try {
                if (Runtime.version().feature() < 22) {
                    return;
                }
                String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
                if (!os.contains("linux")) {
                    return;
                }
                Class<?> linkerClass = Class.forName("java.lang.foreign.Linker");
                Class<?> memSegClass = Class.forName("java.lang.foreign.MemorySegment");
                Class<?> funcDescClass = Class.forName("java.lang.foreign.FunctionDescriptor");
                Class<?> memLayoutClass = Class.forName("java.lang.foreign.MemoryLayout");
                Class<?> valueLayoutClass = Class.forName("java.lang.foreign.ValueLayout");
                Class<?> optionArrayClass = Class.forName("[Ljava.lang.foreign.Linker$Option;");
                Class<?> symbolLookupClass = Class.forName("java.lang.foreign.SymbolLookup");

                Object linker = linkerClass.getMethod("nativeLinker").invoke(null);
                Object lookup = linkerClass.getMethod("defaultLookup").invoke(linker);
                Method findMethod = symbolLookupClass.getMethod("find", String.class);
                Optional<?> getSym = (Optional<?>) findMethod.invoke(lookup, "getpriority");
                Optional<?> setSym = (Optional<?>) findMethod.invoke(lookup, "setpriority");
                if (getSym.isPresent() && setSym.isPresent()) {
                    Object javaInt = valueLayoutClass.getField("JAVA_INT").get(null);
                    Method ofMethod = funcDescClass.getMethod("of", memLayoutClass, java.lang.reflect.Array.newInstance(memLayoutClass, 0).getClass());
                    Object emptyOpts = java.lang.reflect.Array.newInstance(optionArrayClass.getComponentType(), 0);
                    Method downcall = linkerClass.getMethod("downcallHandle", memSegClass, funcDescClass, optionArrayClass);

                    Object getArgs = java.lang.reflect.Array.newInstance(memLayoutClass, 2);
                    java.lang.reflect.Array.set(getArgs, 0, javaInt);
                    java.lang.reflect.Array.set(getArgs, 1, javaInt);
                    Object getDesc = ofMethod.invoke(null, javaInt, getArgs);

                    Object setArgs = java.lang.reflect.Array.newInstance(memLayoutClass, 3);
                    java.lang.reflect.Array.set(setArgs, 0, javaInt);
                    java.lang.reflect.Array.set(setArgs, 1, javaInt);
                    java.lang.reflect.Array.set(setArgs, 2, javaInt);
                    Object setDesc = ofMethod.invoke(null, javaInt, setArgs);

                    getPriorityHandle = (MethodHandle) downcall.invoke(linker, getSym.get(), getDesc, emptyOpts);
                    setPriorityHandle = (MethodHandle) downcall.invoke(linker, setSym.get(), setDesc, emptyOpts);
                    osPriorityAvailable = true;
                }
            } catch (Throwable ignored) {
                osPriorityAvailable = false;
            } finally {
                osPrioInitialized = true;
            }
        }
    }

    /**
     * Lowers ONLY the calling thread's Linux CFS scheduling priority (default nice {@code +10},
     * ~9.3x lower weight than the nice-0 Server thread) via unprivileged {@code setpriority(PRIO_PROCESS, 0, nice)}.
     * Safe to invoke from background worker thread {@code onStart()} before {@link #initEarly()}.
     * Never raises priority if the process/thread already runs at an equal or higher nice value.
     */
    public static boolean lowerCurrentThreadOsPriority() {
        int targetNice = computeWorkerNiceTarget(System.getProperty(WORKER_NICE_PROP));
        if (targetNice <= 0) {
            return false;
        }
        ensureOsPriorityHandles();
        MethodHandle getMh = getPriorityHandle;
        MethodHandle setMh = setPriorityHandle;
        if (!osPriorityAvailable || getMh == null || setMh == null) {
            return false;
        }
        try {
            int currentNice = readCurrentThreadOsNice(getMh);
            if (currentNice == Integer.MIN_VALUE) {
                return false;
            }
            if (currentNice >= targetNice) {
                return true;
            }
            int rc = (int) setMh.invokeExact(LINUX_PRIO_PROCESS, 0, targetNice);
            return rc == 0;
        } catch (Throwable ignored) {
            osPriorityAvailable = false;
            getPriorityHandle = null;
            setPriorityHandle = null;
            return false;
        }
    }

    /**
     * Returns the calling thread's Linux nice value via {@code getpriority(PRIO_PROCESS, 0)},
     * disambiguating {@code -1} against {@code /proc/thread-self/stat}, or
     * {@link Integer#MIN_VALUE} when unavailable or on syscall error.
     */
    public static int getCurrentThreadOsNice() {
        ensureOsPriorityHandles();
        MethodHandle getMh = getPriorityHandle;
        if (!osPriorityAvailable || getMh == null) {
            return Integer.MIN_VALUE;
        }
        try {
            return readCurrentThreadOsNice(getMh);
        } catch (Throwable ignored) {
            return Integer.MIN_VALUE;
        }
    }

    private static int readCurrentThreadOsNice(MethodHandle getMh) throws Throwable {
        int raw = (int) getMh.invokeExact(LINUX_PRIO_PROCESS, 0);
        if (raw != -1) {
            return raw;
        }
        // getpriority(2) returns -1 on both error and a legitimate nice value of -1.
        // Confirm against /proc/thread-self/stat (field 19) so errors never masquerade as -1.
        return resolveAmbiguousLinuxNice();
    }

    private static int resolveAmbiguousLinuxNice() {
        try {
            String stat = java.nio.file.Files.readString(
                    java.nio.file.Path.of("/proc/thread-self/stat"),
                    java.nio.charset.StandardCharsets.US_ASCII
            );
            int parsed = parseLinuxProcStatNice(stat);
            return parsed == -1 ? -1 : Integer.MIN_VALUE;
        } catch (Throwable ignored) {
            return Integer.MIN_VALUE;
        }
    }

    static int parseLinuxProcStatNice(String statLine) {
        if (statLine == null) {
            return Integer.MIN_VALUE;
        }
        int closeParen = statLine.lastIndexOf(')');
        if (closeParen < 0 || closeParen + 2 >= statLine.length()) {
            return Integer.MIN_VALUE;
        }
        String[] fields = statLine.substring(closeParen + 2).trim().split("\\s+");
        if (fields.length <= 16) {
            return Integer.MIN_VALUE;
        }
        try {
            return Integer.parseInt(fields[16]);
        } catch (NumberFormatException ignored) {
            return Integer.MIN_VALUE;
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
     * worldgen begins, pauses periodic GC and relaxes governor-owned G1 ratios on small heaps
     * (&lt;= 1 GiB) or low-core hosts (&lt;= 4 CPUs) with active players, then restores once idle.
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

    private static void applyMinFreeLocked(HotSpotDiagnosticMXBean hs, int targetMin) {
        if (!minFreeManaged) {
            return;
        }
        int effMax = readIntOption(hs, "MaxHeapFreeRatio", 70);
        int nextMin = Math.min(targetMin, effMax);
        if (setVmOption(hs, "MinHeapFreeRatio", Integer.toString(nextMin))) {
            appliedMinFree = nextMin;
        } else {
            appliedMinFree = readIntOption(hs, "MinHeapFreeRatio", appliedMinFree);
        }
    }

    private static void applyMaxFreeLocked(HotSpotDiagnosticMXBean hs, int targetMax) {
        if (!maxFreeManaged) {
            return;
        }
        int effMin = readIntOption(hs, "MinHeapFreeRatio", IDLE_MIN_FREE);
        int nextMax = Math.max(targetMax, effMin);
        if (setVmOption(hs, "MaxHeapFreeRatio", Integer.toString(nextMax))) {
            appliedMaxFree = nextMax;
        } else {
            appliedMaxFree = readIntOption(hs, "MaxHeapFreeRatio", appliedMaxFree);
        }
    }

    /**
     * Reconciles HotSpot manageable G1 options against the current (playersActive,
     * worldgenBurstRelaxed, periodicPaused) state. Caller must hold {@link #GC_LOCK}.
     */
    private static void applyDesiredGcStateLocked(HotSpotDiagnosticMXBean hs) {
        if (hs == null || !gcManaged) {
            return;
        }
        final boolean largeHeap = Runtime.getRuntime().maxMemory() > 1024L * 1024L * 1024L;
        final boolean lowCoreHost = Runtime.getRuntime().availableProcessors() <= 4;
        final boolean relaxForBurst = pregenActive || (worldgenBurstRelaxed && (!largeHeap || (playersActive && lowCoreHost)));
        final int targetMin;
        final int targetMax;
        if (relaxForBurst) {
            targetMin = BURST_MIN_FREE;
            targetMax = BURST_MAX_FREE;
        } else if (playersActive) {
            targetMin = ACTIVE_MIN_FREE;
            targetMax = ACTIVE_MAX_FREE;
        } else {
            targetMin = IDLE_MIN_FREE;
            targetMax = IDLE_MAX_FREE;
        }

        // Preserve MinHeapFreeRatio <= MaxHeapFreeRatio at every intermediate step using LIVE VM
        // bounds (not cached values) so external jcmd ratio changes still reconcile cleanly to target:
        // if targetMax >= liveMax (or targetMin > liveMax), raise Max before Min; else lower Min before Max.
        int liveMax = readIntOption(hs, "MaxHeapFreeRatio", appliedMaxFree);
        if (targetMax >= liveMax || targetMin > liveMax) {
            applyMaxFreeLocked(hs, targetMax);
            applyMinFreeLocked(hs, targetMin);
        } else {
            applyMinFreeLocked(hs, targetMin);
            applyMaxFreeLocked(hs, targetMax);
        }

        if (periodicManaged) {
            final String targetPeriodic = (worldgenBurstRelaxed || periodicPaused)
                    ? "0"
                    : (playersActive ? PERIODIC_MS_ACTIVE_PLAYERS : PERIODIC_MS_IDLE);
            if (!targetPeriodic.equals(appliedPeriodic)) {
                if (setVmOption(hs, "G1PeriodicGCInterval", targetPeriodic)) {
                    appliedPeriodic = targetPeriodic;
                }
            }
        }
    }

    private static void enterWorldgenBurst() {
        synchronized (GC_LOCK) {
            if (worldgenBurstRelaxed || !READY_GC_APPLIED.get() || !gcManaged) {
                return;
            }
            lastWorldgenEndNanos = System.nanoTime();
            worldgenBurstRelaxed = true;
            burstWindowCount = 0;
            applyDesiredGcStateLocked(getHotSpotBean());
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
            // to immediately re-enter burst once we finish restoring settings.
            worldgenBurstRelaxed = false;
            if (ACTIVE_WORLDGEN.get() > 0
                    || (System.nanoTime() - lastWorldgenEndNanos) < WORLDGEN_BURST_COOLDOWN_NANOS) {
                worldgenBurstRelaxed = true;
                return;
            }
            applyDesiredGcStateLocked(getHotSpotBean());
            burstWindowCount = 0;
            exited = true;
        }
        if (exited && nativeTrimAvailable && !playersActive) {
            requestNativeTrimAsync();
        }
    }

    private static void enterActivePlayers() {
        lastPlayerSeenNanos = System.nanoTime();
        synchronized (GC_LOCK) {
            if (playersActive || !READY_GC_APPLIED.get()) {
                return;
            }
            playersActive = true;
            lastPlayerSeenNanos = System.nanoTime();
            if (gcManaged) {
                applyDesiredGcStateLocked(getHotSpotBean());
            }
        }
    }

    private static void tryExitActivePlayers(long nowNanos) {
        if ((nowNanos - lastPlayerSeenNanos) < PLAYER_COOLDOWN_NANOS) {
            return;
        }
        boolean exited = false;
        synchronized (GC_LOCK) {
            if (!playersActive || (System.nanoTime() - lastPlayerSeenNanos) < PLAYER_COOLDOWN_NANOS) {
                return;
            }
            playersActive = false;
            if (gcManaged) {
                applyDesiredGcStateLocked(getHotSpotBean());
            }
            exited = true;
        }
        if (exited && nativeTrimAvailable && !worldgenBurstRelaxed) {
            requestNativeTrimAsync();
        }
    }

    /**
     * Relaxes G1 heap-free ratios during an explicit {@code /pillow pregen} job so large-heap hosts
     * do not thrash GC pauses while generating chunks at full speed; {@link #onPregenFinished()}
     * immediately restores tight idle ratios and trims native arenas when the job finishes.
     */
    public static void onPregenStarted() {
        if (!enabled) {
            return;
        }
        synchronized (GC_LOCK) {
            pregenActive = true;
            if (READY_GC_APPLIED.get() && gcManaged) {
                applyDesiredGcStateLocked(getHotSpotBean());
            }
        }
    }

    /**
     * PillowMC: immediately reclaims transient worldgen scratch and restores steady-state heap ratios
     * when a /pillow pregen job finishes and flushes, avoiding a 10+ second post-pregen RSS tail.
     */
    public static void onPregenFinished() {
        IdleScratch.evictAll();
        if (!enabled || !READY_GC_APPLIED.get()) {
            pregenActive = false;
            return;
        }
        boolean exited = false;
        synchronized (GC_LOCK) {
            boolean wasPregen = pregenActive;
            pregenActive = false;
            if (worldgenBurstRelaxed && ACTIVE_WORLDGEN.get() == 0) {
                worldgenBurstRelaxed = false;
                if (ACTIVE_WORLDGEN.get() > 0) {
                    worldgenBurstRelaxed = true;
                } else {
                    burstWindowCount = 0;
                    exited = true;
                }
            }
            if (wasPregen || exited) {
                applyDesiredGcStateLocked(getHotSpotBean());
            }
        }
        if ((exited || !worldgenBurstRelaxed) && nativeTrimAvailable && !playersActive) {
            requestNativeTrimAsync();
        }
    }

    /**
     * Backwards-compatible 2-arg tick hook (assumes 0 connected players).
     */
    public static void onServerTick(float smoothedTickMs, int tickCount) {
        onServerTick(smoothedTickMs, tickCount, 0);
    }

    /**
     * Lightweight per-tick hook. Zero allocations after server ready.
     * Immediately relaxes GC headroom when the first player connects, pauses periodic G1 cycles
     * under heavy tick load, and restores tight idle heap ratios once players disconnect and worldgen cools down.
     */
    public static void onServerTick(float smoothedTickMs, int tickCount, int onlinePlayers) {
        if (!enabled || !READY_GC_APPLIED.get()) {
            return;
        }
        boolean hasPlayers = onlinePlayers > 0;
        if (hasPlayers) {
            if (!playersActive) {
                enterActivePlayers();
            } else if (!lastTickHadPlayers) {
                // Reconnect during disconnect cooldown immediately resets the 15s idle timer
                // even on non-32nd ticks.
                lastPlayerSeenNanos = System.nanoTime();
            }
            lastTickHadPlayers = true;
        } else {
            lastTickHadPlayers = false;
            if (playersActive) {
                // Check disconnect cooldown BEFORE the (tickCount & 31) sampling gate so
                // pause-when-empty-seconds freezing this.tickCount cannot trap active-player ratios forever.
                tryExitActivePlayers(System.nanoTime());
            }
        }
        if (worldgenBurstRelaxed && ACTIVE_WORLDGEN.get() == 0) {
            // Also check burst cooldown before the tickCount sampling gate in case tickCount pauses while empty.
            tryExitWorldgenBurst(System.nanoTime());
        }
        if ((tickCount & 31) != 0) {
            return;
        }
        if (hasPlayers) {
            lastPlayerSeenNanos = System.nanoTime();
        }
        if (periodicManaged) {
            if (!periodicPaused && smoothedTickMs >= 25.0F) {
                synchronized (GC_LOCK) {
                    if (!periodicPaused) {
                        periodicPaused = true;
                        applyDesiredGcStateLocked(getHotSpotBean());
                    }
                }
            } else if (periodicPaused && smoothedTickMs <= 18.0F) {
                synchronized (GC_LOCK) {
                    if (periodicPaused) {
                        periodicPaused = false;
                        applyDesiredGcStateLocked(getHotSpotBean());
                    }
                }
            }
        }
        if (nativeTrimAvailable && !worldgenBurstRelaxed && !playersActive && smoothedTickMs <= 20.0F && tickCount > 0 && (tickCount & 255) == 0) {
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

    public static boolean isPlayersActive() {
        return playersActive;
    }

    public static String statusSummary() {
        if (!enabled) {
            return "off";
        }
        boolean burst = worldgenBurstRelaxed;
        boolean active = playersActive;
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
            sb.append(burst ? "periodic=burst"
                    : (periodicPaused ? "periodic=paused"
                    : (active ? "periodic=30s" : "periodic=2s")));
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
