package org.spigotmc;

import java.io.File;
import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.FastDeflater;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scheduler.BukkitWorker;

/**
 * PillowMC built-in server command (/pillow, alias /pillowmc).
 *
 * Provides a bounded-memory, tiled async disk-saving chunk pregenerator
 * (/pillow pregen <centerX> <centerZ> <radiusBlocks> [world]) that runs on PillowMC's
 * parallel worldgen & parallel-compression RegionFile save pipeline while keeping
 * the server tick loop active.
 */
public class PillowCommand extends Command {

    private static final AtomicReference<PregenJob> ACTIVE_JOB = new AtomicReference<>();

    public static boolean isPregenActive() {
        return ACTIVE_JOB.get() != null;
    }
    private static final AtomicBoolean COMPACTING = new AtomicBoolean(false);
    private static final AtomicBoolean DUMPING = new AtomicBoolean(false);
    private static final DateTimeFormatter DUMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT);
    /** Single-threaded FIFO executor serializing all /pillow config set and /pillow reload I/O off the main thread. */
    private static final ExecutorService CONFIG_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PillowMC-Config-IO");
        t.setDaemon(true);
        return t;
    });

    /** Gracefully drains any in-flight /pillow config set or reload I/O during server shutdown. */
    public static void shutdownConfigIo() {
        CONFIG_IO_EXECUTOR.shutdown();
        try {
            CONFIG_IO_EXECUTOR.awaitTermination(3L, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** Snapshot of tick-ring MSPT statistics computed from {@link MinecraftServer#getTickTimesNanos()}. */
    public record TickStats(int samples, double meanMs, double p50Ms, double p95Ms, double p99Ms, double maxMs) {}

    public PillowCommand(String name) {
        super(name);
        this.description = "PillowMC diagnostics, doctor, plugins, config, memory, worlds, dumps, AOT, region compaction, and pregen";
        this.usageMessage = "/pillow <status | worlds [world] | plugins [plugin] | memory | doctor | config [list|get|set] | dump | reload | aot | compact [world] | pregen ...>";
        this.setAliases(List.of("pillowmc"));
    }

    private static boolean requireSubPermission(CommandSender sender, String perm) {
        if (sender.hasPermission(perm) || sender.hasPermission("pillowmc.admin")) {
            return true;
        }
        sender.sendMessage(ChatColor.RED + "I'm sorry, but you do not have permission to perform this command.");
        return false;
    }

    private static boolean hasAnyPermission(CommandSender sender) {
        return sender.hasPermission("pillowmc.admin")
                || sender.hasPermission("pillowmc.pregen")
                || sender.hasPermission("pillowmc.status")
                || sender.hasPermission("pillowmc.reload")
                || sender.hasPermission("pillowmc.config")
                || sender.hasPermission("pillowmc.dump")
                || sender.hasPermission("pillowmc.compact");
    }

    @Override
    public boolean execute(CommandSender sender, String commandLabel, String[] args) {
        if (args.length < 1 || args[0].equalsIgnoreCase("help")) {
            if (!hasAnyPermission(sender)) {
                sender.sendMessage(ChatColor.RED + "I'm sorry, but you do not have permission to perform this command.");
                return true;
            }
            sender.sendMessage(ChatColor.GOLD + "[PillowMC] Commands:");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow status" + ChatColor.GRAY + " - TPS, MSPT percentiles, memory, GC, worlds, and active config");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow worlds [world]" + ChatColor.GRAY + " - Per-world chunks, entities, distances, and entity breakdown");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow plugins [plugin]" + ChatColor.GRAY + " - Inspect loaded plugins, registered listeners, and scheduler tasks");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow memory" + ChatColor.GRAY + " - Heap pools, off-heap buffers, GC pauses, and low-RAM status");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow doctor" + ChatColor.GRAY + " - Automated JVM, hardware, and pillow.yml health check");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow config [list|get <key>|set <key> <val>]" + ChatColor.GRAY + " - Inspect or live-edit pillow.yml");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow dump" + ChatColor.GRAY + " - Write a sanitized diagnostics report to pillow-dumps/");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow reload" + ChatColor.GRAY + " - Reload pillow.yml without restarting");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow aot" + ChatColor.GRAY + " - Inspect Java 25 AOT Cache status and setup commands");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow compact [world]" + ChatColor.GRAY + " - Defragment Anvil .mca region files asynchronously");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow pregen <cx> <cz> <radius> [world] | status | cancel" + ChatColor.GRAY + " - Async pregen");
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("status")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executeStatus(sender);
            return true;
        }
        if (sub.equals("worlds") || sub.equals("world")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executeWorlds(sender, args);
            return true;
        }
        if (sub.equals("plugins") || sub.equals("plugin")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executePlugins(sender, args);
            return true;
        }
        if (sub.equals("memory") || sub.equals("mem")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executeMemory(sender);
            return true;
        }
        if (sub.equals("doctor")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executeDoctor(sender);
            return true;
        }
        if (sub.equals("config")) {
            if (!requireSubPermission(sender, "pillowmc.config")) return true;
            executeConfig(sender, args);
            return true;
        }
        if (sub.equals("dump")) {
            if (!requireSubPermission(sender, "pillowmc.dump")) return true;
            executeDump(sender);
            return true;
        }
        if (sub.equals("reload")) {
            if (!requireSubPermission(sender, "pillowmc.reload")) return true;
            executeReload(sender);
            return true;
        }
        if (sub.equals("aot")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executeAot(sender);
            return true;
        }
        if (sub.equals("compact")) {
            if (!requireSubPermission(sender, "pillowmc.compact")) return true;
            executeCompact(sender, args);
            return true;
        }
        if (!sub.equals("pregen")) {
            if (!hasAnyPermission(sender)) {
                sender.sendMessage(ChatColor.RED + "I'm sorry, but you do not have permission to perform this command.");
                return true;
            }
            sender.sendMessage(ChatColor.YELLOW + "Usage: " + this.usageMessage);
            return true;
        }
        if (!requireSubPermission(sender, "pillowmc.pregen")) {
            return true;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("status")) {
            PregenJob job = ACTIVE_JOB.get();
            if (job == null) {
                sender.sendMessage(ChatColor.GRAY + "[PillowMC] No active pregen job.");
            } else {
                sender.sendMessage(ChatColor.AQUA + job.formatStatus());
            }
            return true;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("cancel")) {
            PregenJob job = ACTIVE_JOB.get();
            if (job == null) {
                sender.sendMessage(ChatColor.GRAY + "[PillowMC] No active pregen job to cancel.");
            } else {
                job.cancel();
                sender.sendMessage(ChatColor.YELLOW + "[PillowMC] Cancelled pregen job.");
            }
            return true;
        }
        if (args.length < 4 || args.length > 5) {
            sender.sendMessage(ChatColor.RED + "Usage: " + this.usageMessage);
            return true;
        }

        int centerBlockX;
        int centerBlockZ;
        int radiusBlocks;
        try {
            centerBlockX = Integer.parseInt(args[1]);
            centerBlockZ = Integer.parseInt(args[2]);
            radiusBlocks = Integer.parseInt(args[3]);
        } catch (NumberFormatException e) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] centerX, centerZ, and radiusBlocks must be integers.");
            return true;
        }
        if (radiusBlocks < 0) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] radiusBlocks must be >= 0.");
            return true;
        }

        World bukkitWorld;
        if (args.length == 5) {
            bukkitWorld = Bukkit.getWorld(args[4]);
            if (bukkitWorld == null) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] Unknown world: " + args[4]);
                return true;
            }
        } else {
            List<World> worlds = Bukkit.getWorlds();
            if (worlds.isEmpty()) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] No loaded worlds.");
                return true;
            }
            bukkitWorld = worlds.get(0);
        }

        ServerLevel level = ((CraftWorld) bukkitWorld).getHandle();
        try {
            if (startPregen(level, bukkitWorld.getName(), centerBlockX, centerBlockZ, radiusBlocks, sender, null) == null) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] A pregen job is already running. Use '/pillow pregen cancel' first.");
            }
        } catch (IllegalArgumentException e) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] " + e.getMessage());
        }
        return true;
    }

    @Override
    public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        boolean admin = sender.hasPermission("pillowmc.admin");
        boolean canStatus = admin || sender.hasPermission("pillowmc.status");
        boolean canReload = admin || sender.hasPermission("pillowmc.reload");
        boolean canConfig = admin || sender.hasPermission("pillowmc.config");
        boolean canDump = admin || sender.hasPermission("pillowmc.dump");
        boolean canCompact = admin || sender.hasPermission("pillowmc.compact");
        boolean canPregen = admin || sender.hasPermission("pillowmc.pregen");

        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            if (canStatus && "status".startsWith(prefix)) out.add("status");
            if (canStatus && "worlds".startsWith(prefix)) out.add("worlds");
            if (canStatus && "plugins".startsWith(prefix)) out.add("plugins");
            if (canStatus && "memory".startsWith(prefix)) out.add("memory");
            if (canStatus && "doctor".startsWith(prefix)) out.add("doctor");
            if (canConfig && "config".startsWith(prefix)) out.add("config");
            if (canDump && "dump".startsWith(prefix)) out.add("dump");
            if (canReload && "reload".startsWith(prefix)) out.add("reload");
            if (canStatus && "aot".startsWith(prefix)) out.add("aot");
            if (canCompact && "compact".startsWith(prefix)) out.add("compact");
            if (canPregen && "pregen".startsWith(prefix)) out.add("pregen");
            if ((canStatus || canReload || canConfig || canDump || canCompact || canPregen) && "help".startsWith(prefix)) out.add("help");
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("compact") && canCompact
                || (args[0].equalsIgnoreCase("worlds") || args[0].equalsIgnoreCase("world")) && canStatus)) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (World world : Bukkit.getWorlds()) {
                if (world.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(world.getName());
                }
            }
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("plugins") || args[0].equalsIgnoreCase("plugin")) && canStatus) {
            if (Bukkit.getServer() != null) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                for (Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
                    if (plugin.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                        out.add(plugin.getName());
                    }
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("config") && canConfig) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (String opt : List.of("list", "get", "set")) {
                if (opt.startsWith(prefix)) out.add(opt);
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("config") && canConfig
                && (args[1].equalsIgnoreCase("get") || args[1].equalsIgnoreCase("set"))) {
            String prefix = args[2].toLowerCase(Locale.ROOT);
            boolean forSet = args[1].equalsIgnoreCase("set");
            for (PillowConfig.SettingInfo info : PillowConfig.allSettings()) {
                if (forSet && !info.commandEditable()) {
                    continue;
                }
                String shortKey = info.key().substring(info.key().lastIndexOf('.') + 1);
                if (info.key().startsWith(prefix)) {
                    out.add(info.key());
                } else if (shortKey.startsWith(prefix)) {
                    out.add(shortKey);
                }
            }
        } else if (args.length == 4 && args[0].equalsIgnoreCase("config") && canConfig
                && args[1].equalsIgnoreCase("set")) {
            PillowConfig.SettingInfo info = PillowConfig.findSetting(args[2]);
            if (info != null && info.commandEditable() && info.type().equals("boolean")) {
                String prefix = args[3].toLowerCase(Locale.ROOT);
                if ("true".startsWith(prefix)) out.add("true");
                if ("false".startsWith(prefix)) out.add("false");
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("pregen") && canPregen) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (String opt : List.of("status", "cancel", "0")) {
                if (opt.startsWith(prefix)) {
                    out.add(opt);
                }
            }
        } else if (args.length == 5 && args[0].equalsIgnoreCase("pregen") && canPregen) {
            String prefix = args[4].toLowerCase(Locale.ROOT);
            for (World world : Bukkit.getWorlds()) {
                if (world.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(world.getName());
                }
            }
        }
        return out;
    }

    /** Computes mean, p50, p95, p99, and max MSPT from the server's 100-entry tick time ring. */
    public static TickStats computeTickStats(long[] ring, int tickCount) {
        if (ring == null || ring.length == 0 || tickCount <= 0) {
            return new TickStats(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
        int n = Math.min(ring.length, tickCount);
        long[] copy = new long[n];
        long sum = 0L;
        for (int j = 0; j < n; ++j) {
            int idx = Math.floorMod(tickCount - j, ring.length);
            long v = Math.max(0L, ring[idx]);
            copy[j] = v;
            sum += v;
        }
        Arrays.sort(copy);
        double meanMs = (sum / (double) n) / 1_000_000.0;
        double p50Ms = copy[percentileIdx(n, 50)] / 1_000_000.0;
        double p95Ms = copy[percentileIdx(n, 95)] / 1_000_000.0;
        double p99Ms = copy[percentileIdx(n, 99)] / 1_000_000.0;
        double maxMs = copy[n - 1] / 1_000_000.0;
        return new TickStats(n, meanMs, p50Ms, p95Ms, p99Ms, maxMs);
    }

    private static int percentileIdx(int n, int pct) {
        int rank = (int) Math.ceil((pct / 100.0) * n) - 1;
        return Math.max(0, Math.min(n - 1, rank));
    }

    private static final java.util.regex.Pattern SENSITIVE_KEY_PATTERN = java.util.regex.Pattern.compile(
            "(?:pass|pwd|secret|token|auth|cred|cookie|session|bearer|jwt|oauth|webhook|private|dsn|apikey|(?:access|signing|master|encryption|hmac|license|client)[._:-]?key(?:id)?|(?:^|[._:-])key(?:$|[._:-]))",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern SENSITIVE_CAMEL_KEY_PATTERN = java.util.regex.Pattern.compile(
            "[a-z]Key(?:Id)?(?:$|[._:-])");
    private static final java.util.regex.Pattern URL_CREDS_PATTERN = java.util.regex.Pattern.compile(
            "(://)([^/@?#;\\s]+)@");
    private static final java.util.regex.Pattern BEARER_VALUE_PATTERN = java.util.regex.Pattern.compile(
            "(?i)\\b(Bearer\\s+)\\S+");
    private static final java.util.regex.Pattern SENSITIVE_PARAM_KEY_PATTERN = java.util.regex.Pattern.compile(
            "(^|[?&;,#\\s])((?:[A-Za-z0-9_.:-]*(?:pass|pwd|secret|token|auth|cred|cookie|session|bearer|jwt|oauth|webhook|private|dsn|apikey)[A-Za-z0-9_.:-]*|(?:[A-Za-z0-9_.:-]*[._:-])?key(?:[._:-][A-Za-z0-9_.:-]*)?)=)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Scrubs sensitive JVM property values (passwords, tokens, secrets, API keys, embedded URL credentials, and URL/JDBC secret params) before writing diagnostics dumps. */
    public static String sanitizeJvmArg(String arg) {
        if (arg == null) return "";
        int eq = arg.indexOf('=');
        if (eq > 0) {
            String key = arg.substring(0, eq);
            String keyNorm = key.startsWith("-D") ? key.substring(2) : key;
            if (SENSITIVE_KEY_PATTERN.matcher(keyNorm).find() || SENSITIVE_CAMEL_KEY_PATTERN.matcher(keyNorm).find()) {
                return key + "=<redacted>";
            }
            String val = arg.substring(eq + 1);
            String scrubbedVal = scrubInlineSecrets(val);
            return scrubbedVal.equals(val) ? arg : (key + "=" + scrubbedVal);
        }
        return scrubInlineSecrets(arg);
    }

    private static String scrubInlineSecrets(String value) {
        String s = URL_CREDS_PATTERN.matcher(value).replaceAll("$1<redacted>@");
        s = BEARER_VALUE_PATTERN.matcher(s).replaceAll("$1<redacted>");
        java.util.regex.Matcher m = SENSITIVE_PARAM_KEY_PATTERN.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int cursor = 0;
        do {
            out.append(s, cursor, m.end());
            out.append("<redacted>");
            String delim = m.group(1);
            char d = delim.isEmpty() ? '\0' : delim.charAt(0);
            int pos = m.end();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (Character.isWhitespace(c)) break;
                if (d == ';') {
                    if (c == ';') break;
                } else if (d == '?' || d == '&') {
                    if (c == '&' || c == '#') break;
                } else if (d == '#') {
                    if (c == '&') break;
                } else if (d == ',') {
                    if (c == ',' || c == ';') break;
                } else {
                    if (c == '&' || c == ';') break;
                }
                pos++;
            }
            cursor = pos;
        } while (m.find(cursor));
        out.append(s, cursor, s.length());
        return out.toString();
    }

    /** Logs a concise 1-line PillowMC startup summary once the server finishes starting. */
    public static void logStartupSummary(MinecraftServer srv) {
        if (!PillowConfig.startupSummary()) {
            return;
        }
        try {
            List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
            long maxMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
            boolean compactHeaders = hasJvmArg(jvmArgs, "+UseCompactObjectHeaders");
            boolean aot = findJvmArgValue(jvmArgs, "-XX:AOTCache=") != null;
            boolean vectorApi = hasJvmArg(jvmArgs, "jdk.incubator.vector");
            String deflateMode = PillowConfig.isLibdeflateLoaded() ? "libdeflate"
                    : (FastDeflater.isEnabled() ? "FastDeflater-HT4" : "JDK-Deflater");
            Bukkit.getLogger().info(String.format(Locale.ROOT,
                    "[PillowMC] Ready on Java %s (%s, %d CPUs, %d MiB max heap) | deflate=%s | CompactHeaders=%s | AOT=%s | VectorAPI=%s | Run '/pillow doctor' for health check.",
                    System.getProperty("java.version", "?"),
                    System.getProperty("os.arch", "?"),
                    Runtime.getRuntime().availableProcessors(),
                    maxMb, deflateMode,
                    compactHeaders ? "on" : "off",
                    aot ? "on" : "off",
                    vectorApi ? "on" : "off"));
        } catch (Throwable ignored) {
        }
    }

    private static void executeStatus(CommandSender sender) {
        MinecraftServer srv = MinecraftServer.getServer();
        double[] tps = srv != null ? srv.recentTps : new double[]{20.0, 20.0, 20.0};
        TickStats stats = srv != null
                ? computeTickStats(srv.getTickTimesNanos(), srv.pillowCompletedTickCount)
                : new TickStats(0, 0.0, 0.0, 0.0, 0.0, 0.0);

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        long heapUsedMb = heap.getUsed() / (1024L * 1024L);
        long heapCommittedMb = heap.getCommitted() / (1024L * 1024L);
        long heapMaxMb = heap.getMax() > 0 ? heap.getMax() / (1024L * 1024L) : (Runtime.getRuntime().maxMemory() / (1024L * 1024L));
        long nonHeapUsedMb = nonHeap.getUsed() / (1024L * 1024L);

        long gcCount = 0;
        long gcTimeMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0) gcCount += c;
            if (t > 0) gcTimeMs += t;
        }

        int totalChunks = 0;
        int totalEntities = 0;
        List<World> worlds = Bukkit.getWorlds();
        for (World w : worlds) {
            if (w instanceof CraftWorld cw) {
                ServerLevel sl = cw.getHandle();
                totalChunks += sl.getChunkSource().getLoadedChunksCount();
                for (net.minecraft.world.entity.Entity ignored : sl.getAllEntities()) {
                    totalEntities++;
                }
            } else {
                totalChunks += w.getLoadedChunks().length;
                totalEntities += w.getEntities().size();
            }
        }
        int players = Bukkit.getOnlinePlayers().size();

        List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
        boolean compactHeaders = hasJvmArg(jvmArgs, "+UseCompactObjectHeaders");
        String aotCache = findJvmArgValue(jvmArgs, "-XX:AOTCache=");
        boolean vectorApi = hasJvmArg(jvmArgs, "jdk.incubator.vector");
        String libdeflateStatus = PillowConfig.isLibdeflateLoaded() ? "loaded"
                : (PillowConfig.libdeflatePath() != null ? "configured" : "off");

        sender.sendMessage(ChatColor.GOLD + "[PillowMC] Server Status");
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  TPS (1m/5m/15m): %s%.2f, %.2f, %.2f",
                ChatColor.GRAY, ChatColor.GREEN,
                Math.min(tps[0], 20.0), Math.min(tps[1], 20.0), Math.min(tps[2], 20.0)));
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  MSPT (%d ticks): %smean %.2f ms%s | p50 %.2f | p95 %.2f | p99 %.2f | max %.2f",
                ChatColor.GRAY, stats.samples(), ChatColor.AQUA,
                stats.meanMs(), ChatColor.GRAY, stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs()));
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Memory: %s%d/%d MiB%s (max %d MiB, non-heap %d MiB) | GC: %d runs (%d ms)",
                ChatColor.GRAY, ChatColor.WHITE, heapUsedMb, heapCommittedMb, ChatColor.GRAY,
                heapMaxMb, nonHeapUsedMb, gcCount, gcTimeMs));
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Worlds: %s%d%s | Players: %s%d%s | Loaded chunks: %s%d%s | Entities: %s%d",
                ChatColor.GRAY, ChatColor.WHITE, worlds.size(), ChatColor.GRAY,
                ChatColor.WHITE, players, ChatColor.GRAY,
                ChatColor.WHITE, totalChunks, ChatColor.GRAY,
                ChatColor.WHITE, totalEntities));
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Runtime: Java %s (%s) | %d CPUs | CompactHeaders=%s | AOT=%s | VectorAPI=%s | libdeflate=%s",
                ChatColor.GRAY, System.getProperty("java.version", "?"),
                System.getProperty("os.arch", "?"),
                Runtime.getRuntime().availableProcessors(),
                compactHeaders ? "on" : "off",
                aotCache != null ? "configured" : "off",
                vectorApi ? "on" : "off",
                libdeflateStatus));
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Config: fastDeflate=%s (pktLvl=%d, chunkLvl=%d, adaptive=%s, nativePkt=%s) | parallelLight=%s | serialFeat=%s | tickBatch=%s | autoTruncate=%s (compact=%d%%) | pregenTiles=%d",
                ChatColor.GRAY,
                FastDeflater.isEnabled(), PillowConfig.packetDeflateLevel(), PillowConfig.chunkDeflateLevel(),
                PillowConfig.adaptiveChunkDeflate(), PillowConfig.nativePackets(),
                PillowConfig.parallelLighting(), PillowConfig.serialFeatures(),
                PillowConfig.tickPacketBatching(), PillowConfig.autoTruncateRegions(),
                PillowConfig.autoCompactSlackPercent(),
                PillowConfig.resolvePregenMaxInFlight()));

        List<String> warnings = PillowConfig.validationWarnings();
        if (!warnings.isEmpty()) {
            sender.sendMessage(ChatColor.YELLOW + "  Config warnings: " + warnings.size() + " (run '/pillow doctor' for details)");
        }

        PregenJob job = ACTIVE_JOB.get();
        if (job != null) {
            sender.sendMessage(ChatColor.AQUA + "  " + job.formatStatus());
        }
    }

    private static void executeWorlds(CommandSender sender, String[] args) {
        if (args.length > 2) {
            sender.sendMessage(ChatColor.RED + "Usage: /pillow worlds [world]");
            return;
        }
        if (args.length == 2) {
            World w = Bukkit.getWorld(args[1]);
            if (w == null) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] Unknown world: " + args[1]);
                return;
            }
            sender.sendMessage(ChatColor.GOLD + "[PillowMC] World Details: " + w.getName());
            int loaded = 0;
            int forced = 0;
            int entities = 0;
            Map<String, Integer> byType = new HashMap<>();
            if (w instanceof CraftWorld cw) {
                ServerLevel sl = cw.getHandle();
                loaded = sl.getChunkSource().getLoadedChunksCount();
                forced = sl.getForceLoadedChunks().size();
                for (net.minecraft.world.entity.Entity e : sl.getAllEntities()) {
                    entities++;
                    String key = e.getType().toShortString();
                    byType.merge(key, 1, Integer::sum);
                }
            } else {
                loaded = w.getLoadedChunks().length;
                forced = w.getForceLoadedChunks().size();
                for (org.bukkit.entity.Entity e : w.getEntities()) {
                    entities++;
                    byType.merge(e.getType().name().toLowerCase(Locale.ROOT), 1, Integer::sum);
                }
            }
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  Environment: %s%s%s | Players: %s%d%s | Loaded chunks: %s%d%s (forced: %d) | Entities: %s%d",
                    ChatColor.GRAY, ChatColor.WHITE, w.getEnvironment().name(), ChatColor.GRAY,
                    ChatColor.WHITE, w.getPlayers().size(), ChatColor.GRAY,
                    ChatColor.WHITE, loaded, ChatColor.GRAY, forced,
                    ChatColor.WHITE, entities));
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  View/Sim distance: %s%d / %d%s | Border: %.0f | Difficulty: %s",
                    ChatColor.GRAY, ChatColor.WHITE, w.getViewDistance(), w.getSimulationDistance(), ChatColor.GRAY,
                    w.getWorldBorder().getSize(), w.getDifficulty().name()));
            if (!byType.isEmpty()) {
                List<Map.Entry<String, Integer>> top = new ArrayList<>(byType.entrySet());
                top.sort(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()));
                StringBuilder sb = new StringBuilder();
                int limit = Math.min(8, top.size());
                for (int i = 0; i < limit; ++i) {
                    if (i > 0) sb.append(", ");
                    sb.append(top.get(i).getKey()).append('=').append(top.get(i).getValue());
                }
                sender.sendMessage(ChatColor.GRAY + "  Top entities: " + ChatColor.WHITE + sb);
            }
            return;
        }

        sender.sendMessage(ChatColor.GOLD + "[PillowMC] Worlds (" + Bukkit.getWorlds().size() + ")");
        for (World w : Bukkit.getWorlds()) {
            int loaded;
            int forced;
            int entities = 0;
            if (w instanceof CraftWorld cw) {
                ServerLevel sl = cw.getHandle();
                loaded = sl.getChunkSource().getLoadedChunksCount();
                forced = sl.getForceLoadedChunks().size();
                for (net.minecraft.world.entity.Entity ignored : sl.getAllEntities()) {
                    entities++;
                }
            } else {
                loaded = w.getLoadedChunks().length;
                forced = w.getForceLoadedChunks().size();
                entities = w.getEntities().size();
            }
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  %-18s%s chunks=%d (forced=%d) | entities=%d | players=%d | vd=%d sim=%d",
                    ChatColor.YELLOW, w.getName(), ChatColor.GRAY,
                    loaded, forced, entities, w.getPlayers().size(),
                    w.getViewDistance(), w.getSimulationDistance()));
        }
        sender.sendMessage(ChatColor.GRAY + "  Tip: Run '/pillow worlds <world>' for top entity types.");
    }

    private static void executePlugins(CommandSender sender, String[] args) {
        if (Bukkit.getServer() == null) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] Server is not initialized.");
            return;
        }
        Plugin[] allPlugins = Bukkit.getPluginManager().getPlugins();
        List<BukkitTask> pendingTasks = Bukkit.getScheduler().getPendingTasks();
        List<BukkitWorker> activeWorkers = Bukkit.getScheduler().getActiveWorkers();

        if (args.length >= 2) {
            String query = args[1];
            Plugin target = Bukkit.getPluginManager().getPlugin(query);
            if (target == null) {
                for (Plugin candidate : allPlugins) {
                    if (candidate.getName().equalsIgnoreCase(query)) {
                        target = candidate;
                        break;
                    }
                }
            }
            if (target == null) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] Unknown plugin: " + query);
                return;
            }
            PluginDescriptionFile desc = target.getDescription();
            List<RegisteredListener> listeners = HandlerList.getRegisteredListeners(target);
            Map<String, Integer> listenersByClass = new HashMap<>();
            for (RegisteredListener rl : listeners) {
                listenersByClass.merge(rl.getListener().getClass().getName(), 1, Integer::sum);
            }
            int syncTasks = 0;
            int asyncTasks = 0;
            for (BukkitTask task : pendingTasks) {
                if (target.equals(task.getOwner())) {
                    if (task.isSync()) {
                        syncTasks++;
                    } else {
                        asyncTasks++;
                    }
                }
            }
            int runningWorkers = 0;
            for (BukkitWorker worker : activeWorkers) {
                if (target.equals(worker.getOwner())) {
                    runningWorkers++;
                }
            }

            String stateColor = target.isEnabled() ? ChatColor.GREEN.toString() : ChatColor.RED.toString();
            sender.sendMessage(ChatColor.GOLD + "[PillowMC] Plugin: " + stateColor + target.getName()
                    + ChatColor.GRAY + " v" + desc.getVersion()
                    + " (" + (target.isEnabled() ? "enabled" : "disabled") + ")");
            sender.sendMessage(ChatColor.GRAY + "  Main: " + ChatColor.WHITE + desc.getMain()
                    + ChatColor.GRAY + " | API: " + ChatColor.WHITE + (desc.getAPIVersion() != null ? desc.getAPIVersion() : "legacy")
                    + ChatColor.GRAY + " | Loader: " + ChatColor.WHITE + target.getClass().getClassLoader().getClass().getSimpleName());
            if (!desc.getAuthors().isEmpty()) {
                sender.sendMessage(ChatColor.GRAY + "  Authors: " + ChatColor.WHITE + String.join(", ", desc.getAuthors()));
            }
            if (!desc.getDepend().isEmpty() || !desc.getSoftDepend().isEmpty()) {
                sender.sendMessage(ChatColor.GRAY + "  Depend: " + ChatColor.WHITE
                        + (desc.getDepend().isEmpty() ? "-" : String.join(", ", desc.getDepend()))
                        + ChatColor.GRAY + " | Soft: " + ChatColor.WHITE
                        + (desc.getSoftDepend().isEmpty() ? "-" : String.join(", ", desc.getSoftDepend())));
            }
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  Listeners: %s%d%s (%d classes) | Tasks: %s%d sync, %d async%s | Active workers: %s%d",
                    ChatColor.GRAY, ChatColor.WHITE, listeners.size(), ChatColor.GRAY, listenersByClass.size(),
                    ChatColor.WHITE, syncTasks, asyncTasks, ChatColor.GRAY, ChatColor.WHITE, runningWorkers));
            if (!listenersByClass.isEmpty()) {
                List<Map.Entry<String, Integer>> top = new ArrayList<>(listenersByClass.entrySet());
                top.sort((a, b) -> {
                    int cmp = Integer.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
                });
                StringBuilder sb = new StringBuilder();
                int limit = Math.min(5, top.size());
                for (int i = 0; i < limit; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(top.get(i).getKey()).append('(').append(top.get(i).getValue()).append(')');
                }
                sender.sendMessage(ChatColor.GRAY + "  Top listeners: " + ChatColor.WHITE + sb);
            }
            if (!desc.getCommands().isEmpty()) {
                List<String> cmds = new ArrayList<>(desc.getCommands().keySet());
                cmds.sort(String.CASE_INSENSITIVE_ORDER);
                sender.sendMessage(ChatColor.GRAY + "  Commands (" + cmds.size() + "): " + ChatColor.WHITE + String.join(", ", cmds));
            }
            return;
        }

        Map<Plugin, Integer> syncTaskCounts = new HashMap<>();
        Map<Plugin, Integer> asyncTaskCounts = new HashMap<>();
        for (BukkitTask task : pendingTasks) {
            Plugin owner = task.getOwner();
            if (owner != null) {
                if (task.isSync()) {
                    syncTaskCounts.merge(owner, 1, Integer::sum);
                } else {
                    asyncTaskCounts.merge(owner, 1, Integer::sum);
                }
            }
        }
        Map<Plugin, Integer> workerCounts = new HashMap<>();
        for (BukkitWorker worker : activeWorkers) {
            Plugin owner = worker.getOwner();
            if (owner != null) {
                workerCounts.merge(owner, 1, Integer::sum);
            }
        }

        // Aggregate listeners by plugin owner in a single traversal of all HandlerLists
        Map<Plugin, Integer> listenerCounts = new HashMap<>();
        int totalListeners = 0;
        for (HandlerList hl : HandlerList.getHandlerLists()) {
            for (RegisteredListener rl : hl.getRegisteredListeners()) {
                Plugin owner = rl.getPlugin();
                if (owner != null) {
                    listenerCounts.merge(owner, 1, Integer::sum);
                    totalListeners++;
                }
            }
        }

        Plugin[] sorted = Arrays.copyOf(allPlugins, allPlugins.length);
        Arrays.sort(sorted, Comparator.comparing(Plugin::getName, String.CASE_INSENSITIVE_ORDER));
        int enabledCount = 0;
        for (Plugin p : sorted) {
            if (p.isEnabled()) enabledCount++;
        }
        sender.sendMessage(String.format(Locale.ROOT,
                "%s[PillowMC] Plugins (%d enabled / %d total) | Pending tasks: %d | Active workers: %d",
                ChatColor.GOLD, enabledCount, sorted.length, pendingTasks.size(), activeWorkers.size()));
        for (Plugin p : sorted) {
            int lCount = listenerCounts.getOrDefault(p, 0);
            int sTasks = syncTaskCounts.getOrDefault(p, 0);
            int aTasks = asyncTaskCounts.getOrDefault(p, 0);
            int wCount = workerCounts.getOrDefault(p, 0);
            ChatColor color = p.isEnabled() ? ChatColor.GREEN : ChatColor.RED;
            sender.sendMessage(String.format(Locale.ROOT,
                    "  %s%-20s%s v%-12s | listeners=%d | tasks=%ds/%da | workers=%d",
                    color, p.getName(), ChatColor.GRAY, p.getDescription().getVersion(),
                    lCount, sTasks, aTasks, wCount));
        }
        sender.sendMessage(ChatColor.GRAY + "  Total listeners: " + totalListeners
                + " | Tip: Run '/pillow plugins <name>' for detailed classloader, listener, and command breakdown.");
    }

    private static void executeMemory(CommandSender sender) {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        long heapUsedMb = heap.getUsed() / (1024L * 1024L);
        long heapCommMb = heap.getCommitted() / (1024L * 1024L);
        long heapMaxMb = heap.getMax() > 0 ? heap.getMax() / (1024L * 1024L) : (Runtime.getRuntime().maxMemory() / (1024L * 1024L));
        double heapPct = heapMaxMb > 0 ? (100.0 * heapUsedMb / heapMaxMb) : 0.0;
        boolean lowHeapMode = heapMaxMb <= 1024L;

        sender.sendMessage(ChatColor.GOLD + "[PillowMC] Memory & GC Diagnostics");
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Heap: %s%d / %d MiB%s committed (max %d MiB, %.1f%% used) | Low-heap pools: %s%s",
                ChatColor.GRAY, ChatColor.WHITE, heapUsedMb, heapCommMb, ChatColor.GRAY,
                heapMaxMb, heapPct, lowHeapMode ? ChatColor.GREEN : ChatColor.GRAY,
                lowHeapMode ? "active (<=1 GiB)" : "standard"));
        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Non-heap: %s%d / %d MiB%s (Metaspace + CodeCache)",
                ChatColor.GRAY, ChatColor.WHITE, nonHeap.getUsed() / (1024L * 1024L),
                nonHeap.getCommitted() / (1024L * 1024L), ChatColor.GRAY));

        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage u = pool.getUsage();
            if (u != null && u.getUsed() >= 1024L * 1024L) {
                sender.sendMessage(String.format(Locale.ROOT,
                        "%s    %-28s %6.1f MiB / %6.1f MiB committed",
                        ChatColor.GRAY, pool.getName(), u.getUsed() / (1024.0 * 1024.0), u.getCommitted() / (1024.0 * 1024.0)));
            }
        }
        for (BufferPoolMXBean bp : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  Buffer pool %-10s count=%d | used=%.2f MiB | capacity=%.2f MiB",
                    ChatColor.GRAY, bp.getName() + ":", bp.getCount(),
                    bp.getMemoryUsed() / (1024.0 * 1024.0), bp.getTotalCapacity() / (1024.0 * 1024.0)));
        }
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = Math.max(0L, gc.getCollectionCount());
            long t = Math.max(0L, gc.getCollectionTime());
            double avg = c > 0 ? ((double) t / c) : 0.0;
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  GC %-24s runs=%d | total=%d ms | avg=%.2f ms",
                    ChatColor.GRAY, gc.getName() + ":", c, t, avg));
        }
    }

    private static void executeDoctor(CommandSender sender) {
        sender.sendMessage(ChatColor.GOLD + "[PillowMC] Server Health Check (/pillow doctor)");
        int warnings = 0;
        int tips = 0;

        int javaMajor = Runtime.version().feature();
        if (javaMajor >= 25) {
            sender.sendMessage(ChatColor.GREEN + "  [OK]   " + ChatColor.GRAY + "Java " + System.getProperty("java.version", "?") + " detected.");
        } else {
            warnings++;
            sender.sendMessage(ChatColor.RED + "  [WARN] " + ChatColor.GRAY + "Running Java " + javaMajor + "; PillowMC is built and tuned for Java 25+.");
        }

        List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
        boolean compactHeaders = hasJvmArg(jvmArgs, "+UseCompactObjectHeaders");
        String aotCache = findJvmArgValue(jvmArgs, "-XX:AOTCache=");
        boolean vectorApi = hasJvmArg(jvmArgs, "jdk.incubator.vector");
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean isArm64 = arch.contains("aarch64") || arch.contains("arm64");

        if (compactHeaders) {
            sender.sendMessage(ChatColor.GREEN + "  [OK]   " + ChatColor.GRAY + "-XX:+UseCompactObjectHeaders is enabled (lower RAM & better cache density).");
        } else {
            tips++;
            sender.sendMessage(ChatColor.YELLOW + "  [TIP]  " + ChatColor.GRAY + "Add -XX:+UseCompactObjectHeaders on Java 25 to cut object RAM overhead.");
        }

        if (aotCache != null && vectorApi) {
            warnings++;
            sender.sendMessage(ChatColor.RED + "  [WARN] " + ChatColor.GRAY + "Both -XX:AOTCache and --add-modules=jdk.incubator.vector are set; Java 25 cannot use AOT with incubator modules.");
        } else if (isArm64 && vectorApi) {
            tips++;
            sender.sendMessage(ChatColor.YELLOW + "  [TIP]  " + ChatColor.GRAY + "ARM64 host with Vector API enabled: scalar mode (no jdk.incubator.vector) uses ~140 MiB less peak RSS and matches speed on Cortex-A72.");
        } else if (aotCache != null) {
            sender.sendMessage(ChatColor.GREEN + "  [OK]   " + ChatColor.GRAY + "Java 25 AOT cache configured (" + aotCache + ").");
        } else {
            tips++;
            sender.sendMessage(ChatColor.YELLOW + "  [TIP]  " + ChatColor.GRAY + "Run '/pillow aot' to generate a Java 25 AOT cache (~31% faster restarts).");
        }

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long heapMaxMb = heap.getMax() > 0 ? heap.getMax() / (1024L * 1024L) : (Runtime.getRuntime().maxMemory() / (1024L * 1024L));
        long heapUsedMb = heap.getUsed() / (1024L * 1024L);
        double heapPct = heapMaxMb > 0 ? (100.0 * heapUsedMb / heapMaxMb) : 0.0;
        if (heapPct > 85.0) {
            warnings++;
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  [WARN] %sHeap usage is high (%.1f%% of %d MiB). Consider raising -Xmx or reducing view-distance.",
                    ChatColor.RED, ChatColor.GRAY, heapPct, heapMaxMb));
        } else if (heapMaxMb <= 1024L) {
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  [OK]   %sLow-RAM profile active (%d MiB max heap, %.1f%% used). Adaptive pool caps enabled.",
                    ChatColor.GREEN, ChatColor.GRAY, heapMaxMb, heapPct));
        } else {
            sender.sendMessage(String.format(Locale.ROOT,
                    "%s  [OK]   %sHeap headroom healthy (%d / %d MiB, %.1f%% used).",
                    ChatColor.GREEN, ChatColor.GRAY, heapUsedMb, heapMaxMb, heapPct));
        }

        if (FastDeflater.isEnabled() || PillowConfig.isLibdeflateLoaded()) {
            sender.sendMessage(ChatColor.GREEN + "  [OK]   " + ChatColor.GRAY + "Fast compression active ("
                    + (PillowConfig.isLibdeflateLoaded() ? "native libdeflate" : "pure-Java FastDeflater HT4") + ").");
        } else {
            tips++;
            sender.sendMessage(ChatColor.YELLOW + "  [TIP]  " + ChatColor.GRAY + "settings.compression.fast-deflate is false; enabling it speeds up chunk packet compression ~3.8x.");
        }

        MinecraftServer srv = MinecraftServer.getServer();
        if (srv != null) {
            TickStats stats = computeTickStats(srv.getTickTimesNanos(), srv.pillowCompletedTickCount);
            if (stats.samples() > 0 && stats.p95Ms() > 50.0) {
                warnings++;
                sender.sendMessage(String.format(Locale.ROOT,
                        "%s  [WARN] %sTick p95 is %.2f ms (> 50 ms budget). Run '/pillow worlds' and check heavy plugins/farms.",
                        ChatColor.RED, ChatColor.GRAY, stats.p95Ms()));
            } else {
                sender.sendMessage(String.format(Locale.ROOT,
                        "%s  [OK]   %sTick latency healthy (mean %.2f ms, p95 %.2f ms).",
                        ChatColor.GREEN, ChatColor.GRAY, stats.meanMs(), stats.p95Ms()));
            }
            if (srv.forceSynchronousWrites()) {
                tips++;
                sender.sendMessage(ChatColor.YELLOW + "  [TIP]  " + ChatColor.GRAY + "server.properties has sync-chunk-writes=true (can stall saves on SD cards / HDDs).");
            }
        }

        List<String> cfgWarns = PillowConfig.validationWarnings();
        if (cfgWarns.isEmpty()) {
            sender.sendMessage(ChatColor.GREEN + "  [OK]   " + ChatColor.GRAY + "pillow.yml has no validation warnings.");
        } else {
            for (String w : cfgWarns) {
                warnings++;
                sender.sendMessage(ChatColor.RED + "  [WARN] " + ChatColor.GRAY + w);
            }
        }

        sender.sendMessage(String.format(Locale.ROOT,
                "%s  Summary: %d warning(s), %d tip(s). Docs: https://christianwdev.github.io/PillowMC/wiki/",
                warnings > 0 ? ChatColor.YELLOW : ChatColor.GREEN, warnings, tips));
    }

    private static void executeConfig(CommandSender sender, String[] args) {
        if (args.length == 1 || (args.length == 2 && args[1].equalsIgnoreCase("list"))) {
            sender.sendMessage(ChatColor.GOLD + "[PillowMC] Configuration (pillow.yml)");
            for (PillowConfig.SettingInfo info : PillowConfig.allSettings()) {
                String eff = PillowConfig.getEffectiveValue(info.key());
                boolean ov = PillowConfig.isOverriddenBySystemProperty(info.key());
                String shortKey = info.key().substring(info.key().lastIndexOf('.') + 1);
                sender.sendMessage(String.format(Locale.ROOT,
                        "%s  %-30s%s = %s%s%s %s",
                        ChatColor.YELLOW, shortKey, ChatColor.GRAY,
                        ChatColor.WHITE, eff, ChatColor.GRAY,
                        (ov ? "(JVM override -D" + info.systemProperty() + ")" : (info.hotReloadable() ? "" : "(restart-only)"))));
            }
            sender.sendMessage(ChatColor.GRAY + "  Use '/pillow config get <key>' or '/pillow config set <key> <value>'.");
            return;
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (action.equals("get") && args.length == 3) {
            PillowConfig.SettingInfo info = PillowConfig.findSetting(args[2]);
            if (info == null) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] Unknown or ambiguous setting: " + args[2]);
                return;
            }
            String eff = PillowConfig.getEffectiveValue(info.key());
            boolean ov = PillowConfig.isOverriddenBySystemProperty(info.key());
            sender.sendMessage(ChatColor.GOLD + "[PillowMC] " + info.key());
            sender.sendMessage(ChatColor.GRAY + "  Effective value: " + ChatColor.WHITE + eff
                    + (ov ? ChatColor.YELLOW + " (overridden by -D" + info.systemProperty() + ")" : ""));
            sender.sendMessage(ChatColor.GRAY + "  Type: " + info.type() + " | Default: " + info.defaultValue()
                    + " | Reload: " + (info.hotReloadable() ? "hot" : "restart-only"));
            sender.sendMessage(ChatColor.GRAY + "  " + info.description());
            return;
        }
        if (action.equals("set") && args.length == 4) {
            String keyArg = args[2];
            String valArg = args[3];
            CompletableFuture.supplyAsync(() -> PillowConfig.setAndSave(keyArg, valArg), CONFIG_IO_EXECUTOR).whenComplete((res, err) -> {
                if (err != null) {
                    Bukkit.getLogger().log(java.util.logging.Level.WARNING, "[PillowMC] Failed to update pillow.yml", err);
                    deliverAsyncMessage(sender, ChatColor.RED + "[PillowMC] Failed to update pillow.yml (check console log).");
                    return;
                }
                if (!res.success()) {
                    deliverAsyncMessage(sender, ChatColor.RED + "[PillowMC] " + res.message());
                    return;
                }
                StringBuilder out = new StringBuilder();
                out.append(ChatColor.GREEN).append("[PillowMC] ").append(res.message());
                if (res.overriddenBySystemProperty()) {
                    out.append('\n').append(ChatColor.YELLOW)
                            .append("[PillowMC] Note: A -Dpillowmc.* JVM property currently overrides this key until restart.");
                } else if (res.restartRequired()) {
                    out.append('\n').append(ChatColor.YELLOW)
                            .append("[PillowMC] Note: This setting requires a server restart to take effect.");
                }
                deliverAsyncMessage(sender, out.toString());
            });
            return;
        }
        sender.sendMessage(ChatColor.YELLOW + "Usage: /pillow config [list | get <key> | set <key> <value>]");
    }

    private static void executeDump(CommandSender sender) {
        if (!DUMPING.compareAndSet(false, true)) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] A diagnostics dump is already in progress.");
            return;
        }
        try {
            // Capture main-thread server snapshot cleanly, then write file asynchronously so I/O never stalls ticks.
            String report = buildDiagnosticsReport();
            String fileName = "pillow-dump-" + DUMP_FMT.format(LocalDateTime.now()) + ".txt";
            File cfgFile = PillowConfig.getConfigFile();
            Path baseDir = (cfgFile != null && cfgFile.getParentFile() != null)
                    ? cfgFile.getParentFile().toPath() : Path.of(".");
            Path target = baseDir.resolve("pillow-dumps").resolve(fileName);
            CompletableFuture.runAsync(() -> {
                try {
                    Files.createDirectories(target.getParent());
                    Files.writeString(target, report, StandardCharsets.UTF_8);
                    String ok = ChatColor.GREEN + "[PillowMC] Diagnostics dump written to " + target.toAbsolutePath();
                    deliverAsyncMessage(sender, ok);
                } catch (IOException ex) {
                    Bukkit.getLogger().log(java.util.logging.Level.WARNING, "[PillowMC] Failed to write diagnostics dump", ex);
                    deliverAsyncMessage(sender, ChatColor.RED + "[PillowMC] Failed to write diagnostics dump (check console log).");
                } finally {
                    DUMPING.set(false);
                }
            });
        } catch (Throwable t) {
            DUMPING.set(false);
            throw t;
        }
    }

    private static void deliverAsyncMessage(CommandSender sender, String message) {
        if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
            Bukkit.getLogger().info(ChatColor.stripColor(message));
        }
        MinecraftServer srv = MinecraftServer.getServer();
        if (srv != null && srv.isRunning() && !srv.isStopped()) {
            try {
                srv.execute(() -> sender.sendMessage(message));
                return;
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }
        if (sender instanceof org.bukkit.command.ConsoleCommandSender) {
            Bukkit.getLogger().info(ChatColor.stripColor(message));
        }
    }

    /** Builds a sanitized plain-text diagnostics report safe to share in bug reports. */
    public static String buildDiagnosticsReport() {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("=== PillowMC Diagnostics Dump ===\n");
        sb.append("Generated: ").append(LocalDateTime.now()).append('\n');
        try {
            sb.append("Server: ").append(Bukkit.getVersion()).append(" (API ").append(Bukkit.getBukkitVersion()).append(")\n");
        } catch (Throwable ignored) {
        }
        sb.append("Java: ").append(System.getProperty("java.version", "?"))
                .append(" (").append(System.getProperty("java.vm.name", "?")).append(")\n");
        sb.append("OS: ").append(System.getProperty("os.name", "?"))
                .append(' ').append(System.getProperty("os.version", "?"))
                .append(" (").append(System.getProperty("os.arch", "?")).append(")\n");
        sb.append("CPUs: ").append(Runtime.getRuntime().availableProcessors()).append('\n');

        sb.append("\n[JVM Arguments (sanitized)]\n");
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            sb.append("  ").append(sanitizeJvmArg(arg)).append('\n');
        }

        MinecraftServer srv = MinecraftServer.getServer();
        if (srv != null) {
            double[] tps = srv.recentTps;
            TickStats stats = computeTickStats(srv.getTickTimesNanos(), srv.pillowCompletedTickCount);
            sb.append("\n[Tick Performance]\n");
            sb.append(String.format(Locale.ROOT, "  TPS (1m/5m/15m): %.2f, %.2f, %.2f%n",
                    Math.min(tps[0], 20.0), Math.min(tps[1], 20.0), Math.min(tps[2], 20.0)));
            sb.append(String.format(Locale.ROOT, "  MSPT (%d ticks): mean=%.2f p50=%.2f p95=%.2f p99=%.2f max=%.2f%n",
                    stats.samples(), stats.meanMs(), stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs()));
        }

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        sb.append("\n[Memory & GC]\n");
        sb.append(String.format(Locale.ROOT, "  Heap: %d / %d MiB committed (max %d MiB)%n",
                heap.getUsed() / (1024L * 1024L), heap.getCommitted() / (1024L * 1024L),
                (heap.getMax() > 0 ? heap.getMax() : Runtime.getRuntime().maxMemory()) / (1024L * 1024L)));
        sb.append(String.format(Locale.ROOT, "  Non-heap: %d / %d MiB%n",
                nonHeap.getUsed() / (1024L * 1024L), nonHeap.getCommitted() / (1024L * 1024L)));
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            sb.append(String.format(Locale.ROOT, "  GC %s: runs=%d time=%d ms%n",
                    gc.getName(), Math.max(0L, gc.getCollectionCount()), Math.max(0L, gc.getCollectionTime())));
        }

        sb.append("\n[pillow.yml Effective Settings]\n");
        for (PillowConfig.SettingInfo info : PillowConfig.allSettings()) {
            sb.append("  ").append(info.key()).append(" = ").append(PillowConfig.getEffectiveValue(info.key()));
            if (PillowConfig.isOverriddenBySystemProperty(info.key())) {
                sb.append(" [overridden by -D").append(info.systemProperty()).append(']');
            }
            sb.append('\n');
        }
        if (!PillowConfig.validationWarnings().isEmpty()) {
            sb.append("  Warnings:\n");
            for (String w : PillowConfig.validationWarnings()) {
                sb.append("    - ").append(w).append('\n');
            }
        }

        try {
            sb.append("\n[Worlds]\n");
            for (World w : Bukkit.getWorlds()) {
                int chunks;
                int forced;
                if (w instanceof CraftWorld cw) {
                    ServerLevel sl = cw.getHandle();
                    chunks = sl.getChunkSource().getLoadedChunksCount();
                    forced = sl.getForceLoadedChunks().size();
                } else {
                    chunks = w.getLoadedChunks().length;
                    forced = w.getForceLoadedChunks().size();
                }
                sb.append(String.format(Locale.ROOT, "  %s (%s): chunks=%d forced=%d players=%d vd=%d sim=%d%n",
                        w.getName(), w.getEnvironment().name(), chunks, forced,
                        w.getPlayers().size(), w.getViewDistance(), w.getSimulationDistance()));
            }
            Plugin[] plugins = Bukkit.getPluginManager().getPlugins();
            sb.append("\n[Plugins (").append(plugins.length).append(")]\n");
            for (Plugin p : plugins) {
                sb.append("  ").append(p.getName()).append(' ')
                        .append(p.getDescription().getVersion())
                        .append(p.isEnabled() ? " [enabled]" : " [disabled]").append('\n');
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static void executeReload(CommandSender sender) {
        CompletableFuture.supplyAsync(() -> {
            String prevLib = PillowConfig.libdeflatePath();
            if (!PillowConfig.reload()) {
                return ChatColor.RED + "[PillowMC] Failed to reload pillow.yml (check console log; previous settings kept).";
            }
            String newLib = PillowConfig.libdeflatePath();
            boolean libChanged = !java.util.Objects.equals(prevLib, newLib);
            StringBuilder out = new StringBuilder();
            out.append(String.format(Locale.ROOT,
                    "%s[PillowMC] Reloaded pillow.yml (fastDeflate=%s, pktLvl=%d, chunkLvl=%d, parallelLight=%s, tickBatch=%s, autoTruncate=%s, autoCompact=%d%%, pregenTiles=%d).",
                    ChatColor.GREEN,
                    FastDeflater.isEnabled(), PillowConfig.packetDeflateLevel(), PillowConfig.chunkDeflateLevel(),
                    PillowConfig.parallelLighting(), PillowConfig.tickPacketBatching(),
                    PillowConfig.autoTruncateRegions(), PillowConfig.autoCompactSlackPercent(),
                    PillowConfig.resolvePregenMaxInFlight()));
            if (libChanged) {
                out.append('\n').append(ChatColor.YELLOW)
                        .append("[PillowMC] Note: settings.compression.libdeflate-path changes require a server restart.");
            }
            if (PillowConfig.configuredSerialFeaturesInYaml() != PillowConfig.serialFeatures()
                    && System.getProperty("pillowmc.serialFeatures") == null) {
                out.append('\n').append(ChatColor.YELLOW)
                        .append("[PillowMC] Note: settings.worldgen.serial-features changes require a server restart.");
            }
            return out.toString();
        }, CONFIG_IO_EXECUTOR).whenComplete((msg, err) -> {
            if (err != null) {
                Bukkit.getLogger().log(java.util.logging.Level.WARNING, "[PillowMC] Failed to reload pillow.yml", err);
                deliverAsyncMessage(sender, ChatColor.RED + "[PillowMC] Failed to reload pillow.yml (check console log; previous settings kept).");
                return;
            }
            deliverAsyncMessage(sender, msg);
        });
    }

    private static void executeAot(CommandSender sender) {
        int major = Runtime.version().feature();
        List<String> jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
        String aotCache = findJvmArgValue(jvmArgs, "-XX:AOTCache=");
        boolean vectorApi = hasJvmArg(jvmArgs, "jdk.incubator.vector");

        sender.sendMessage(ChatColor.GOLD + "[PillowMC] Java 25 AOT Cache Status");
        if (major < 25) {
            sender.sendMessage(ChatColor.RED + "  Status: Unsupported (running Java " + major + "; JDK 25+ required).");
        } else if (aotCache != null && vectorApi) {
            sender.sendMessage(ChatColor.YELLOW + "  Status: Conflict (-XX:AOTCache=" + aotCache
                    + " cannot archive boot layer with --add-modules=jdk.incubator.vector).");
        } else if (aotCache != null) {
            sender.sendMessage(ChatColor.GREEN + "  Status: Configured (-XX:AOTCache=" + aotCache
                    + ") - pass -Xlog:aot=info to confirm 'Using AOT-linked classes: true'.");
        } else {
            sender.sendMessage(ChatColor.GRAY + "  Status: Not configured (standard JIT startup)");
        }
        sender.sendMessage(ChatColor.GRAY + "  Linux/macOS: ./scripts/pillow-aot.sh --jar pillow.jar --accept-eula");
        sender.sendMessage(ChatColor.GRAY + "  Windows:     .\\scripts\\pillow-aot.ps1 -Jar pillow.jar -AcceptEula");
        sender.sendMessage(ChatColor.GRAY + "  Note: Rebuild pillow.aot after updating PillowMC or Java; do not combine with jdk.incubator.vector.");
    }

    private static void executeCompact(CommandSender sender, String[] args) {
        if (args.length > 2) {
            sender.sendMessage(ChatColor.RED + "Usage: /pillow compact [world]");
            return;
        }
        World bukkitWorld;
        if (args.length == 2) {
            bukkitWorld = Bukkit.getWorld(args[1]);
            if (bukkitWorld == null) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] Unknown world: " + args[1]);
                return;
            }
        } else {
            List<World> worlds = Bukkit.getWorlds();
            if (worlds.isEmpty()) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] No loaded worlds.");
                return;
            }
            bukkitWorld = worlds.get(0);
        }
        if (!(bukkitWorld instanceof CraftWorld cw)) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] Cannot compact non-CraftWorld: " + bukkitWorld.getName());
            return;
        }
        if (!COMPACTING.compareAndSet(false, true)) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] A region compaction job is already running.");
            return;
        }
        try {
            String worldName = bukkitWorld.getName();
            long startNs = System.nanoTime();
            sender.sendMessage(ChatColor.AQUA + "[PillowMC] Compacting Anvil region files for " + worldName + " asynchronously...");
            cw.getHandle().getChunkSource().chunkMap.compactRegions().whenComplete((summary, error) -> {
                COMPACTING.set(false);
                double elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;
                String message;
                if (error != null) {
                    Bukkit.getLogger().log(java.util.logging.Level.WARNING, "[PillowMC] Region compaction failed for " + worldName, error);
                    message = ChatColor.RED + "[PillowMC] Region compaction failed for " + worldName + " (check server log).";
                } else {
                    long saved = Math.max(0L, summary.bytesBefore() - summary.bytesAfter());
                    double beforeMiB = summary.bytesBefore() / (1024.0 * 1024.0);
                    double afterMiB = summary.bytesAfter() / (1024.0 * 1024.0);
                    double savedMiB = saved / (1024.0 * 1024.0);
                    double pct = summary.bytesBefore() > 0L ? (100.0 * saved / summary.bytesBefore()) : 0.0;
                    message = String.format(Locale.ROOT,
                            "%s[PillowMC] Compacted %s: %d/%d region files (%d chunks, %d skipped), reclaimed %.2f MiB (%.2f -> %.2f MiB, -%.1f%%) in %.2fs.",
                            ChatColor.GREEN, worldName, summary.compactedFiles(), summary.scannedFiles(),
                            summary.liveChunks(), summary.skippedFiles(), savedMiB, beforeMiB, afterMiB, pct, elapsedSec);
                }
                if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
                    Bukkit.getLogger().info(ChatColor.stripColor(message));
                }
                MinecraftServer srv = MinecraftServer.getServer();
                if (srv != null && srv.isRunning() && !srv.isStopped()) {
                    try {
                        srv.execute(() -> sender.sendMessage(message));
                        return;
                    } catch (java.util.concurrent.RejectedExecutionException ignored) {
                    }
                }
                if (sender instanceof org.bukkit.command.ConsoleCommandSender) {
                    Bukkit.getLogger().info(ChatColor.stripColor(message));
                }
            });
        } catch (Throwable t) {
            COMPACTING.set(false);
            throw t;
        }
    }

    private static boolean hasJvmArg(List<String> args, String needle) {
        for (String arg : args) {
            if (arg != null && arg.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String findJvmArgValue(List<String> args, String prefix) {
        for (String arg : args) {
            if (arg != null && arg.startsWith(prefix)) {
                return arg.substring(prefix.length());
            }
        }
        return null;
    }

    /**
     * Programmatic entry point for starting a bounded-memory disk-saving pregen job.
     */
    public static PregenJob startPregen(
            ServerLevel level,
            String worldName,
            int centerBlockX,
            int centerBlockZ,
            int radiusBlocks,
            CommandSender sender,
            Runnable onComplete
    ) {
        if (radiusBlocks < 0 || Math.max(Math.abs((long) centerBlockX), Math.abs((long) centerBlockZ)) + radiusBlocks >= 30_000_000L) {
            throw new IllegalArgumentException("Invalid radius or area outside Minecraft world bounds.");
        }
        int minCx = Math.floorDiv(centerBlockX - radiusBlocks, 16);
        int maxCx = Math.floorDiv(centerBlockX + radiusBlocks, 16);
        int minCz = Math.floorDiv(centerBlockZ - radiusBlocks, 16);
        int maxCz = Math.floorDiv(centerBlockZ + radiusBlocks, 16);
        return startPregenChunkBox(level, worldName, minCx, minCz, maxCx, maxCz, sender, onComplete);
    }

    public static PregenJob startPregenChunkBox(
            ServerLevel level,
            String worldName,
            int minCx,
            int minCz,
            int maxCx,
            int maxCz,
            CommandSender sender,
            Runnable onComplete
    ) {
        PregenJob job = new PregenJob(level, worldName, minCx, minCz, maxCx, maxCz, sender, onComplete);
        if (!ACTIVE_JOB.compareAndSet(null, job)) {
            return null;
        }
        try {
            job.start();
            return job;
        } catch (Throwable t) {
            ACTIVE_JOB.compareAndSet(job, null);
            throw t;
        }
    }

    public static void cancelPregenOnUnload(ServerLevel level) {
        PregenJob job = ACTIVE_JOB.get();
        if (job != null && job.level == level) {
            job.cancelled = true;
            job.releaseTickets(true);
        }
    }

    public static void cancelAllOnShutdown() {
        PregenJob job = ACTIVE_JOB.get();
        if (job != null) {
            job.cancelled = true;
            job.releaseTickets(true);
        }
    }

    public static void trackPregenWrite(ServerLevel level, ChunkPos pos, CompletableFuture<?> write) {
        PregenJob job = ACTIVE_JOB.get();
        if (job != null && job.level == level && pos.x() >= job.minCx && pos.x() <= job.maxCx
                && pos.z() >= job.minCz && pos.z() <= job.maxCz) {
            job.writes.add(write);
            write.whenComplete((ignored, failure) -> {
                if (failure != null) job.writeFailure.compareAndSet(null, failure);
                job.writes.remove(write);
            });
        }
    }

    public static final class PregenJob {
        private final java.util.Set<CompletableFuture<?>> writes = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        private static final int TILE_SIZE = 13;
        // Private, non-persistent FULL tickets. Do not simulate remote chunks or touch /forceload tickets.
        private static final TicketType PREGEN = new TicketType(TicketType.NO_TIMEOUT,
                TicketType.FLAG_LOADING | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);

        private final ServerLevel level;
        private final String worldName;
        private final int minCx, minCz, maxCx, maxCz;
        private final int totalTargetChunks;
        private final CommandSender sender;
        private final Runnable onComplete;
        private final int columns, rows, totalTiles;
        private int nextTile;
        private final List<Tile> inFlightTiles = new ArrayList<>();
        private final int maxInFlight;

        private volatile boolean cancelled;
        private volatile boolean finished;
        private long startNs;
        private long lastLogNs;
        private int completedTiles;
        private int completedChunks;
        private double finalWallSec;

        PregenJob(ServerLevel level, String worldName, int minCx, int minCz, int maxCx, int maxCz,
                  CommandSender sender, Runnable onComplete) {
            this.level = level;
            this.worldName = worldName;
            this.minCx = minCx;
            this.minCz = minCz;
            this.maxCx = maxCx;
            this.maxCz = maxCz;
            if (minCx > maxCx || minCz > maxCz || minCx < -1_875_000 || minCz < -1_875_000
                    || maxCx >= 1_875_000 || maxCz >= 1_875_000) {
                throw new IllegalArgumentException("Invalid chunk box or area outside Minecraft world bounds.");
            }
            int width = maxCx - minCx + 1;
            int depth = maxCz - minCz + 1;
            if ((long) width * depth > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Area too large. Split it into smaller pregen jobs.");
            }
            this.totalTargetChunks = width * depth;
            this.columns = Math.ceilDiv(width, TILE_SIZE);
            this.rows = Math.ceilDiv(depth, TILE_SIZE);
            this.totalTiles = columns * rows;
            this.sender = sender;
            this.onComplete = onComplete;
            this.maxInFlight = PillowConfig.resolvePregenMaxInFlight();
        }

        // Keep the active window compact even for very wide worlds. Traverse narrow strips
        // in alternating directions so each new tile can reuse its neighbors' dependencies.
        private Tile tileAt(int index) {
            int stripWidth = Math.min(columns, 4);
            int strip = index / (rows * stripWidth);
            int firstCol = strip * stripWidth;
            int width = Math.min(columns - firstCol, stripWidth);
            int local = index - firstCol * rows;
            int row = local / width;
            int col = local % width;
            if ((row & 1) != 0) col = width - 1 - col;
            if ((strip & 1) != 0) row = rows - 1 - row;
            int x = minCx + (firstCol + col) * TILE_SIZE;
            int z = minCz + row * TILE_SIZE;
            return new Tile(x, z, Math.min(maxCx, x + TILE_SIZE - 1), Math.min(maxCz, z + TILE_SIZE - 1));
        }

        private void runOnMainNext(Runnable r) {
            MinecraftServer srv = MinecraftServer.getServer();
            if (srv == null || !srv.isRunning() || srv.isStopped()) {
                this.cancelled = true;
                if (srv != null && srv.isSameThread()) {
                    cancelAllOnShutdown();
                } else {
                    ACTIVE_JOB.compareAndSet(this, null);
                }
                return;
            }
            try {
                srv.schedule(new TickTask(srv.getTickCount(), r));
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                this.cancelled = true;
                if (srv.isSameThread()) {
                    cancelAllOnShutdown();
                } else {
                    ACTIVE_JOB.compareAndSet(this, null);
                }
            }
        }

        void start() {
            net.minecraft.util.PillowMemoryGovernor.onPregenStarted();
            this.startNs = System.nanoTime();
            this.lastLogNs = this.startNs;
            String msg = String.format(Locale.ROOT,
                    "[PillowMC] Pregen %s started: %d chunks ([%d..%d, %d..%d], %d tiles, maxInFlight=%d)",
                    worldName, totalTargetChunks, minCx, maxCx, minCz, maxCz, totalTiles, maxInFlight);
            notifySender(msg);
            runOnMainNext(this::pump);
        }

        public void cancel() {
            if (!finished && !cancelled) {
                cancelled = true;
                runOnMainNext(() -> releaseTickets(false));
            }
        }

        private final java.util.concurrent.atomic.AtomicBoolean terminalCleanupDone = new java.util.concurrent.atomic.AtomicBoolean(false);

        private boolean isWorldOpenAndActive() {
            MinecraftServer srv = this.level.getServer();
            ServerChunkCache cache = this.level.getChunkSource();
            return cache != null && !cache.isClosed()
                    && (srv == null || (srv.isRunning() && !srv.isStopped() && srv.getLevel(this.level.dimension()) == this.level));
        }

        private void finishTerminalMemoryCleanupNow(boolean allowTrim) {
            if (!terminalCleanupDone.compareAndSet(false, true)) {
                return;
            }
            if (ACTIVE_JOB.get() != null) {
                return;
            }
            if (allowTrim) {
                try {
                    if (isWorldOpenAndActive()) {
                        this.level.getChunkSource().chunkMap.trimUnloadedMapsIfIdle();
                    }
                } catch (Throwable ignored) {
                }
            }
            net.minecraft.util.PillowMemoryGovernor.onPregenFinished();
        }

        private void drainPostCancelAndCleanup() {
            if (terminalCleanupDone.get() || ACTIVE_JOB.get() != null) {
                return;
            }
            if (!isWorldOpenAndActive()) {
                finishTerminalMemoryCleanupNow(false);
                return;
            }
            try {
                ServerChunkCache cache = this.level.getChunkSource();
                cache.pollTask();
                if (!isWorldOpenAndActive() || ACTIVE_JOB.get() != null) {
                    finishTerminalMemoryCleanupNow(false);
                    return;
                }
                cache.chunkMap.drainUnloads(() -> true);
                if (!isWorldOpenAndActive() || ACTIVE_JOB.get() != null) {
                    finishTerminalMemoryCleanupNow(false);
                    return;
                }
                var pending = cache.chunkMap.pendingPregenUnloads(minCx, minCz, maxCx, maxCz);
                if (pending == null) {
                    finishTerminalMemoryCleanupNow(true);
                    return;
                }
                pending.whenComplete((ignored, err) -> {
                    MinecraftServer s = this.level.getServer();
                    if (s == null || !s.isRunning() || s.isStopped()) {
                        finishTerminalMemoryCleanupNow(false);
                        return;
                    }
                    try {
                        s.schedule(new TickTask(s.getTickCount(), this::drainPostCancelAndCleanup));
                    } catch (java.util.concurrent.RejectedExecutionException ignored2) {
                        finishTerminalMemoryCleanupNow(false);
                    }
                });
            } catch (Throwable ignored) {
                finishTerminalMemoryCleanupNow(false);
            }
        }

        private synchronized void releaseTickets(boolean teardown) {
            if (finished) return;
            ServerChunkCache cache = level.getChunkSource();
            try {
                if (cache != null && !cache.isClosed()) {
                    for (Tile tile : inFlightTiles) tile.setTickets(cache, false);
                }
            } finally {
                inFlightTiles.clear();
                writes.clear();
                finished = true;
                ACTIVE_JOB.compareAndSet(this, null);
                if (teardown) {
                    finishTerminalMemoryCleanupNow(false);
                } else {
                    drainPostCancelAndCleanup();
                }
            }
        }

        private void fail(Throwable error) {
            releaseTickets(false);
            Bukkit.getLogger().log(java.util.logging.Level.SEVERE,
                    "[PillowMC] Pregen " + worldName + " failed after " + completedChunks + " chunks", error);
            if (sender != null && !(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
                sender.sendMessage(ChatColor.RED + "[PillowMC] Pregen failed. Check the server log.");
            }
        }

        private synchronized void pump() {
            if (cancelled || finished) return;
            ServerChunkCache cache = level.getChunkSource();
            try {
                MinecraftServer srv = level.getServer();
                if (cache == null || cache.isClosed() || (srv != null && (!srv.isRunning() || srv.isStopped() || srv.getLevel(level.dimension()) != level))) {
                    cancelPregenOnUnload(level);
                    return;
                }
                if (writeFailure.get() != null) {
                    fail(writeFailure.get());
                    return;
                }
                int firstNew = inFlightTiles.size();
                while (inFlightTiles.size() < maxInFlight && nextTile < totalTiles) {
                    Tile tile = tileAt(nextTile++);
                    inFlightTiles.add(tile);
                    tile.setTickets(cache, true);
                }

                // Propagate arrivals and departures together, retaining shared generation dependencies.
                cache.pollTask();
                // Re-check immediately after pollTask since ChunkLoad/UnloadEvent listeners may unload the world or cancel pregen
                if (!isWorldOpenAndActive()) {
                    cancelPregenOnUnload(level);
                    return;
                }
                if (finished) {
                    return;
                }
                if (cancelled) {
                    releaseTickets(false);
                    return;
                }
                cache.chunkMap.drainUnloads(inFlightTiles::isEmpty);
                // Re-check again after drainUnloads for ChunkUnloadEvent listeners
                if (!isWorldOpenAndActive()) {
                    cancelPregenOnUnload(level);
                    return;
                }
                if (finished) {
                    return;
                }
                if (cancelled) {
                    releaseTickets(false);
                    return;
                }
                for (int i = firstNew; i < inFlightTiles.size(); ++i) {
                    Tile tile = inFlightTiles.get(i);
                    tile.awaitFull(cache).whenComplete((result, error) ->
                            runOnMainNext(() -> onTileComplete(tile, error)));
                }
                if (inFlightTiles.isEmpty()) {
                    // Save dependencies can finish off-thread and queue more unloads.
                    // Drain again on the main thread before flushing the region files.
                    var pending = cache.chunkMap.pendingPregenUnloads(minCx, minCz, maxCx, maxCz);
                    if (pending == null) {
                        finishAndFlush();
                    } else {
                        pending.whenComplete((ignored, error) -> runOnMainNext(() -> {
                            if (cancelled || finished) return;
                            if (error != null) fail(error);
                            else pump();
                        }));
                    }
                }
            } catch (Throwable t) {
                if (finished) {
                    if (t instanceof RuntimeException re) throw re;
                    if (t instanceof Error err) throw err;
                    throw new RuntimeException(t);
                }
                fail(t);
                if (t instanceof Error err) throw err;
            }
        }

        private synchronized void onTileComplete(Tile tile, Throwable error) {
            if (cancelled || finished) return;
            MinecraftServer srv = level.getServer();
            if ((srv != null && (!srv.isRunning() || srv.isStopped())) || level.getChunkSource().isClosed()) {
                cancelPregenOnUnload(level);
                return;
            }
            if (error != null) {
                fail(error);
                return;
            }
            tile.setTickets(level.getChunkSource(), false);
            inFlightTiles.remove(tile);
            completedTiles++;
            completedChunks += tile.size();

            long now = System.nanoTime();
            long intervalNs = PillowConfig.pregenProgressIntervalSeconds() * 1_000_000_000L;
            if (now - lastLogNs >= intervalNs && completedTiles < totalTiles) {
                lastLogNs = now;
                notifySender(formatStatus());
            }
            pump();
        }

        private void finishAndFlush() {
            if (cancelled || finished) return;
            try {
                level.getChunkSource().save(true);
                // IOWorker.synchronize only observes writes still queued at flush time; await any remaining tracked writes.
                CompletableFuture<?>[] pendingWrites = writes.toArray(CompletableFuture[]::new);
                if (pendingWrites.length == 0) {
                    completeAfterFlush(null);
                    return;
                }
                CompletableFuture<Void> allWrites = CompletableFuture.allOf(pendingWrites);
                MinecraftServer srv = MinecraftServer.getServer();
                if (srv == null) {
                    // Unit-test harness without a live MinecraftServer loop: await completion synchronously.
                    Throwable flushErr = null;
                    try {
                        allWrites.join();
                    } catch (java.util.concurrent.CompletionException ce) {
                        flushErr = ce.getCause() != null ? ce.getCause() : ce;
                    }
                    completeAfterFlush(flushErr);
                    return;
                }
                allWrites.whenComplete((ignored, err) ->
                        runOnMainNext(() -> completeAfterFlush(err)));
            } catch (Throwable t) {
                fail(t);
                if (t instanceof Error err) throw err;
            }
        }

        private synchronized void completeAfterFlush(Throwable flushError) {
            if (cancelled || finished) return;
            Throwable failure = writeFailure.get();
            if (failure == null) failure = flushError;
            if (failure != null) {
                fail(failure);
                return;
            }
            this.finalWallSec = (System.nanoTime() - this.startNs) / 1e9;
            this.finished = true;
            ACTIVE_JOB.compareAndSet(this, null);
            finishTerminalMemoryCleanupNow(true);

            double cps = this.totalTargetChunks / Math.max(1e-6, this.finalWallSec);
            String doneMsg = String.format(Locale.ROOT,
                    "[PillowMC] Pregen %s done: %d chunks in %.3fs (%.1f chunks/s)",
                    this.worldName, this.totalTargetChunks, this.finalWallSec, cps);
            notifySender(doneMsg);
            if (this.onComplete != null) {
                this.onComplete.run();
            }
        }

        private void notifySender(String msg) {
            Bukkit.getLogger().info(msg);
            if (this.sender != null && !(this.sender instanceof org.bukkit.command.ConsoleCommandSender)) {
                this.sender.sendMessage(ChatColor.GREEN + msg);
            }
        }

        public String formatStatus() {
            double sec = (System.nanoTime() - this.startNs) / 1e9;
            double cps = this.completedChunks / Math.max(1e-6, sec);
            double pct = (100.0 * this.completedChunks) / Math.max(1, this.totalTargetChunks);
            String eta = "";
            if (this.completedChunks > 0 && this.completedChunks < this.totalTargetChunks && cps > 0.01) {
                double remSec = (this.totalTargetChunks - this.completedChunks) / cps;
                eta = String.format(Locale.ROOT, " | ETA %.0fs", remSec);
            }
            return String.format(Locale.ROOT,
                    "[PillowMC] Pregen %s: %d/%d chunks (%.1f%%) | %.1f c/s | %.1fs%s | tiles %d/%d (inFlight=%d)",
                    worldName, completedChunks, totalTargetChunks, pct, cps, sec, eta, completedTiles, totalTiles, inFlightTiles.size());
        }

        public boolean isFinished() {
            return this.finished;
        }

        public int getTotalTargetChunks() {
            return this.totalTargetChunks;
        }

        public double getFinalWallSec() {
            return this.finalWallSec;
        }

        private static final class Tile {
            final int minX, minZ, maxX, maxZ;
            private ChunkPos[] cachedPositions;

            Tile(int minX, int minZ, int maxX, int maxZ) {
                this.minX = minX;
                this.minZ = minZ;
                this.maxX = maxX;
                this.maxZ = maxZ;
            }

            int size() {
                return (maxX - minX + 1) * (maxZ - minZ + 1);
            }

            void setTickets(ServerChunkCache cache, boolean add) {
                ChunkPos[] arr = this.cachedPositions;
                if (arr == null) {
                    arr = new ChunkPos[size()];
                    int idx = 0;
                    for (int z = minZ; z <= maxZ; ++z) {
                        for (int x = minX; x <= maxX; ++x) {
                            arr[idx++] = new ChunkPos(x, z);
                        }
                    }
                    if (add) {
                        this.cachedPositions = arr;
                    }
                }
                if (add) {
                    for (int i = 0; i < arr.length; ++i) {
                        cache.addTicketWithRadius(PREGEN, arr[i], 0);
                    }
                } else {
                    for (int i = 0; i < arr.length; ++i) {
                        cache.removeTicketWithRadius(PREGEN, arr[i], 0);
                    }
                    this.cachedPositions = null;
                }
            }

            @Override
            public String toString() {
                return "Tile[minX=" + minX + ", minZ=" + minZ + ", maxX=" + maxX + ", maxZ=" + maxZ + "]";
            }

            CompletableFuture<Void> awaitFull(ServerChunkCache cache) {
                // DistanceManager already requested FULL for each ticket. Reuse those futures,
                // including the normal CraftBukkit load callbacks and neighbor dependencies.
                List<CompletableFuture<ChunkResult<LevelChunk>>> futures = new ArrayList<>(size());
                for (int z = minZ; z <= maxZ; ++z) {
                    for (int x = minX; x <= maxX; ++x) {
                        ChunkHolder holder = cache.chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(x, z));
                        if (holder == null) throw new IllegalStateException("Missing pregen holder at " + x + ", " + z);
                        futures.add(holder.getFullChunkFuture());
                    }
                }
                return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenRun(() -> {
                    for (var future : futures) {
                        ChunkResult<LevelChunk> result = future.join();
                        if (!result.isSuccess()) throw new IllegalStateException(this + ": " + result.getError());
                    }
                });
            }
        }
    }
}
