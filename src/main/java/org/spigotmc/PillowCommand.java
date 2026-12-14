package org.spigotmc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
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
    private static final AtomicBoolean COMPACTING = new AtomicBoolean(false);

    public PillowCommand(String name) {
        super(name);
        this.description = "PillowMC diagnostics, configuration reload, AOT status, region compaction, and async world pregeneration";
        this.usageMessage = "/pillow <status | reload | aot | compact [world] | pregen <centerX> <centerZ> <radiusBlocks> [world] | pregen status | pregen cancel>";
        this.setAliases(List.of("pillowmc"));
    }

    private static boolean requireSubPermission(CommandSender sender, String perm) {
        if (sender.hasPermission(perm) || sender.hasPermission("pillowmc.admin")) {
            return true;
        }
        sender.sendMessage(ChatColor.RED + "I'm sorry, but you do not have permission to perform this command.");
        return false;
    }

    @Override
    public boolean execute(CommandSender sender, String commandLabel, String[] args) {
        if (args.length < 1 || args[0].equalsIgnoreCase("help")) {
            if (!sender.hasPermission("pillowmc.admin")
                    && !sender.hasPermission("pillowmc.pregen")
                    && !sender.hasPermission("pillowmc.status")
                    && !sender.hasPermission("pillowmc.reload")
                    && !sender.hasPermission("pillowmc.compact")) {
                sender.sendMessage(ChatColor.RED + "I'm sorry, but you do not have permission to perform this command.");
                return true;
            }
            sender.sendMessage(ChatColor.GOLD + "[PillowMC] Commands:");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow status" + ChatColor.GRAY + " - Server TPS, MSPT, memory, GC, worlds, and active config");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow reload" + ChatColor.GRAY + " - Reload pillow.yml without restarting");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow aot" + ChatColor.GRAY + " - Inspect Java 25 AOT Cache status and setup commands");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow compact [world]" + ChatColor.GRAY + " - Defragment Anvil .mca region files asynchronously");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow pregen <centerX> <centerZ> <radiusBlocks> [world]" + ChatColor.GRAY + " - Start async pregen");
            sender.sendMessage(ChatColor.YELLOW + "  /pillow pregen status | cancel" + ChatColor.GRAY + " - Inspect or stop active pregen");
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("status")) {
            if (!requireSubPermission(sender, "pillowmc.status")) return true;
            executeStatus(sender);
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
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            boolean admin = sender.hasPermission("pillowmc.admin");
            boolean canStatus = admin || sender.hasPermission("pillowmc.status");
            boolean canReload = admin || sender.hasPermission("pillowmc.reload");
            boolean canCompact = admin || sender.hasPermission("pillowmc.compact");
            boolean canPregen = admin || sender.hasPermission("pillowmc.pregen");
            if (canStatus && "status".startsWith(prefix)) out.add("status");
            if (canReload && "reload".startsWith(prefix)) out.add("reload");
            if (canStatus && "aot".startsWith(prefix)) out.add("aot");
            if (canCompact && "compact".startsWith(prefix)) out.add("compact");
            if (canPregen && "pregen".startsWith(prefix)) out.add("pregen");
            if ((canStatus || canReload || canCompact || canPregen) && "help".startsWith(prefix)) out.add("help");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("compact")
                && (sender.hasPermission("pillowmc.compact") || sender.hasPermission("pillowmc.admin"))) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (World world : Bukkit.getWorlds()) {
                if (world.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(world.getName());
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("pregen")
                && (sender.hasPermission("pillowmc.pregen") || sender.hasPermission("pillowmc.admin"))) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (String opt : List.of("status", "cancel", "0")) {
                if (opt.startsWith(prefix)) {
                    out.add(opt);
                }
            }
        } else if (args.length == 5 && args[0].equalsIgnoreCase("pregen")
                && (sender.hasPermission("pillowmc.pregen") || sender.hasPermission("pillowmc.admin"))) {
            String prefix = args[4].toLowerCase(Locale.ROOT);
            for (World world : Bukkit.getWorlds()) {
                if (world.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    out.add(world.getName());
                }
            }
        }
        return out;
    }

    private static void executeStatus(CommandSender sender) {
        MinecraftServer srv = MinecraftServer.getServer();
        double[] tps = srv != null ? srv.recentTps : new double[]{20.0, 20.0, 20.0};
        double mspt = srv != null ? (srv.getAverageTickTimeNanos() / 1_000_000.0) : 0.0;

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
                "%s  TPS (1m/5m/15m): %s%.2f, %.2f, %.2f%s | Avg MSPT: %s%.2f ms",
                ChatColor.GRAY, ChatColor.GREEN,
                Math.min(tps[0], 20.0), Math.min(tps[1], 20.0), Math.min(tps[2], 20.0),
                ChatColor.GRAY, ChatColor.AQUA, mspt));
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
                "%s  Runtime: Java %s | %d CPUs | CompactHeaders=%s | AOT=%s | VectorAPI=%s | libdeflate=%s",
                ChatColor.GRAY, System.getProperty("java.version", "?"),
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

        PregenJob job = ACTIVE_JOB.get();
        if (job != null) {
            sender.sendMessage(ChatColor.AQUA + "  " + job.formatStatus());
        }
    }

    private static void executeReload(CommandSender sender) {
        String prevLib = PillowConfig.libdeflatePath();
        if (!PillowConfig.reload()) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] Failed to reload pillow.yml (check console log; previous settings kept).");
            return;
        }
        String newLib = PillowConfig.libdeflatePath();
        boolean libChanged = !java.util.Objects.equals(prevLib, newLib);
        sender.sendMessage(String.format(Locale.ROOT,
                "%s[PillowMC] Reloaded pillow.yml (fastDeflate=%s, pktLvl=%d, chunkLvl=%d, parallelLight=%s, tickBatch=%s, autoTruncate=%s, autoCompact=%d%%, pregenTiles=%d).",
                ChatColor.GREEN,
                FastDeflater.isEnabled(), PillowConfig.packetDeflateLevel(), PillowConfig.chunkDeflateLevel(),
                PillowConfig.parallelLighting(), PillowConfig.tickPacketBatching(),
                PillowConfig.autoTruncateRegions(), PillowConfig.autoCompactSlackPercent(),
                PillowConfig.resolvePregenMaxInFlight()));
        if (libChanged) {
            sender.sendMessage(ChatColor.YELLOW + "[PillowMC] Note: settings.compression.libdeflate-path changes require a server restart.");
        }
        if (PillowConfig.configuredSerialFeaturesInYaml() != PillowConfig.serialFeatures()
                && System.getProperty("pillowmc.serialFeatures") == null) {
            sender.sendMessage(ChatColor.YELLOW + "[PillowMC] Note: settings.worldgen.serial-features changes require a server restart.");
        }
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
        } catch (RuntimeException e) {
            ACTIVE_JOB.compareAndSet(job, null);
            throw e;
        }
    }

    public static void cancelPregenOnUnload(ServerLevel level) {
        PregenJob job = ACTIVE_JOB.get();
        if (job != null && job.level == level) {
            job.cancelled = true;
            job.releaseTickets();
        }
    }

    public static void cancelAllOnShutdown() {
        PregenJob job = ACTIVE_JOB.get();
        if (job != null) {
            job.cancelled = true;
            job.releaseTickets();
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
                }
                return;
            }
            try {
                srv.schedule(new TickTask(srv.getTickCount(), r));
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                this.cancelled = true;
                if (srv.isSameThread()) {
                    cancelAllOnShutdown();
                }
            }
        }

        void start() {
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
                runOnMainNext(this::releaseTickets);
            }
        }

        private synchronized void releaseTickets() {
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
            }
        }

        private void fail(Throwable error) {
            releaseTickets();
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
                cache.chunkMap.drainUnloads(inFlightTiles::isEmpty);
                // Re-check after pollTask/drainUnloads since ChunkLoad/UnloadEvent listeners may cancel pregen or unload the world
                if (cancelled || finished || cache.isClosed() || (srv != null && (!srv.isRunning() || srv.isStopped()))) {
                    cancelPregenOnUnload(level);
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
            } catch (RuntimeException e) {
                if (finished) throw e;
                fail(e);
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
            if (now - lastLogNs >= 2_000_000_000L && completedTiles < totalTiles) {
                lastLogNs = now;
                notifySender(formatStatus());
            }
            pump();
        }

        private void finishAndFlush() {
            if (cancelled || finished) return;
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
            return String.format(Locale.ROOT,
                    "[PillowMC] Pregen %s: %d/%d chunks (%.1f%%) | %.1f c/s | %.1fs | tiles %d/%d (inFlight=%d)",
                    worldName, completedChunks, totalTargetChunks, pct, cps, sec, completedTiles, totalTiles, inFlightTiles.size());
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

        private record Tile(int minX, int minZ, int maxX, int maxZ) {
            int size() {
                return (maxX - minX + 1) * (maxZ - minZ + 1);
            }

            void setTickets(ServerChunkCache cache, boolean add) {
                for (int z = minZ; z <= maxZ; ++z) {
                    for (int x = minX; x <= maxX; ++x) {
                        ChunkPos pos = new ChunkPos(x, z);
                        if (add) cache.addTicketWithRadius(PREGEN, pos, 0);
                        else cache.removeTicketWithRadius(PREGEN, pos, 0);
                    }
                }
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
