package org.spigotmc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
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

    public PillowCommand(String name) {
        super(name);
        this.description = "PillowMC management and async world pregeneration commands";
        this.usageMessage = "/pillow pregen <centerX> <centerZ> <radiusBlocks> [world] | status | cancel";
        this.setAliases(List.of("pillowmc"));
        this.setPermission("pillowmc.pregen");
    }

    @Override
    public boolean execute(CommandSender sender, String commandLabel, String[] args) {
        if (!testPermission(sender)) {
            return true;
        }
        if (args.length < 1 || !args[0].equalsIgnoreCase("pregen")) {
            sender.sendMessage(ChatColor.YELLOW + "Usage: " + this.usageMessage);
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
            int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
            this.maxInFlight = Math.clamp((cpus + 1) / 2, 2, 8);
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
