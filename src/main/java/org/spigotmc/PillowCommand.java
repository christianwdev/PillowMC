package org.spigotmc;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * PillowMC built-in server command (/pillow, alias /pillowmc).
 *
 * Provides a bounded-memory, region-clustered async disk-saving chunk pregenerator
 * (/pillow pregen <centerX> <centerZ> <radiusBlocks> [world]) that runs on PillowMC's
 * parallel worldgen & parallel-compression RegionFile save pipeline while keeping
 * live server ticking active and 100% vanilla parity.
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
        PregenJob started = startPregen(level, bukkitWorld.getName(), centerBlockX, centerBlockZ, radiusBlocks, sender, null);
        if (started == null) {
            sender.sendMessage(ChatColor.RED + "[PillowMC] A pregen job is already running. Use '/pillow pregen cancel' first.");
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
        job.start();
        return job;
    }

    public static final class PregenJob {
        private static final int TILE_RADIUS = 6; // 13x13 = 169 chunks per tile (lower halo overlap)
        private static final int TILE_STRIDE = TILE_RADIUS * 2 + 1;

        private final ServerLevel level;
        private final String worldName;
        private final int minCx, minCz, maxCx, maxCz;
        private final int totalTargetChunks;
        private final CommandSender sender;
        private final Runnable onComplete;
        private final Queue<Tile> pendingTiles = new ArrayDeque<>();
        private final List<Tile> inFlightTiles = new ArrayList<>();
        private final int maxInFlight;

        private volatile boolean cancelled;
        private volatile boolean finished;
        private long startNs;
        private long lastLogNs;
        private int completedTiles;
        private int totalTiles;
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
            this.totalTargetChunks = (maxCx - minCx + 1) * (maxCz - minCz + 1);
            this.sender = sender;
            this.onComplete = onComplete;
            int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
            // Keep ~350-1,350 chunks in flight so workers stay saturated while peak RSS stays bounded
            this.maxInFlight = Math.max(2, Math.min(8, (cpus + 1) / 2));
            buildTiles();
        }

        private void buildTiles() {
            int spanX = maxCx - minCx + 1;
            int spanZ = maxCz - minCz + 1;
            if (spanX <= TILE_STRIDE && spanZ <= TILE_STRIDE) {
                int r = Math.max((spanX - 1) / 2, (spanZ - 1) / 2);
                int cx = (minCx + maxCx) / 2;
                int cz = (minCz + maxCz) / 2;
                int count = countTargetChunksInTile(cx, cz, r);
                pendingTiles.add(new Tile(cx, cz, r, count));
                this.totalTiles = 1;
                return;
            }
            // Region-clustered serpentine ordering so chunks targeting the same .mca region complete together
            List<Tile> tiles = new ArrayList<>();
            for (int x0 = minCx; x0 <= maxCx; x0 += TILE_STRIDE) {
                int x1 = Math.min(x0 + TILE_STRIDE - 1, maxCx);
                int cx = (x0 + x1) / 2;
                int rx = Math.max(cx - x0, x1 - cx);
                for (int z0 = minCz; z0 <= maxCz; z0 += TILE_STRIDE) {
                    int z1 = Math.min(z0 + TILE_STRIDE - 1, maxCz);
                    int cz = (z0 + z1) / 2;
                    int rz = Math.max(cz - z0, z1 - cz);
                    int r = Math.max(rx, rz);
                    int count = (x1 - x0 + 1) * (z1 - z0 + 1);
                    tiles.add(new Tile(cx, cz, r, count));
                }
            }
            tiles.sort((a, b) -> {
                int arx = a.cx >> 5, brx = b.cx >> 5;
                if (arx != brx) return Integer.compare(arx, brx);
                int arz = a.cz >> 5, brz = b.cz >> 5;
                if (arz != brz) return Integer.compare(arz, brz);
                if (a.cx != b.cx) return Integer.compare(a.cx, b.cx);
                return Integer.compare(a.cz, b.cz);
            });
            this.pendingTiles.addAll(tiles);
            this.totalTiles = tiles.size();
        }

        private int countTargetChunksInTile(int cx, int cz, int r) {
            int x0 = Math.max(minCx, cx - r);
            int x1 = Math.min(maxCx, cx + r);
            int z0 = Math.max(minCz, cz - r);
            int z1 = Math.min(maxCz, cz + r);
            return Math.max(0, x1 - x0 + 1) * Math.max(0, z1 - z0 + 1);
        }

        private static void runOnMainNext(Runnable r) {
            MinecraftServer srv = MinecraftServer.getServer();
            srv.schedule(new TickTask(srv.getTickCount(), r));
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
            this.cancelled = true;
            runOnMainNext(this::cleanupCancelled);
        }

        private void cleanupCancelled() {
            ServerChunkCache cache = this.level.getChunkSource();
            for (Tile t : this.inFlightTiles) {
                cache.removeTicketWithRadius(TicketType.FORCED, new ChunkPos(t.cx, t.cz), t.radius);
            }
            this.inFlightTiles.clear();
            this.pendingTiles.clear();
            this.finished = true;
            ACTIVE_JOB.compareAndSet(this, null);
        }

        private void pump() {
            if (this.cancelled || this.finished) {
                return;
            }
            ServerChunkCache cache = this.level.getChunkSource();
            while (this.inFlightTiles.size() < this.maxInFlight && !this.pendingTiles.isEmpty()) {
                Tile tile = this.pendingTiles.poll();
                this.inFlightTiles.add(tile);
                CompletableFuture<?> future = cache.addTicketAndLoadWithRadius(
                        TicketType.FORCED, new ChunkPos(tile.cx, tile.cz), tile.radius);
                future.whenComplete((res, ex) -> runOnMainNext(() -> onTileComplete(tile, ex)));
            }
            if (this.inFlightTiles.isEmpty() && this.pendingTiles.isEmpty()) {
                finishAndFlush();
            }
        }

        private void onTileComplete(Tile tile, Throwable ex) {
            if (this.cancelled || this.finished) {
                return;
            }
            ServerChunkCache cache = this.level.getChunkSource();
            this.inFlightTiles.remove(tile);
            // Immediately release temporary ticket and propagate ticket removal so finished chunks stream out to .mca disk
            cache.removeTicketWithRadius(TicketType.FORCED, new ChunkPos(tile.cx, tile.cz), tile.radius);
            cache.pollTask();
            cache.chunkMap.drainUnloads(() -> false);

            if (ex != null) {
                Bukkit.getLogger().warning("[PillowMC] Pregen tile (" + tile.cx + "," + tile.cz + ") error: " + ex);
            }
            this.completedTiles++;
            this.completedChunks = Math.min(this.totalTargetChunks, this.completedChunks + tile.targetChunks);

            long now = System.nanoTime();
            if (now - this.lastLogNs >= 2_000_000_000L && !this.pendingTiles.isEmpty()) {
                this.lastLogNs = now;
                notifySender(formatStatus());
            }
            pump();
        }

        private void finishAndFlush() {
            if (this.finished) {
                return;
            }
            ServerChunkCache cache = this.level.getChunkSource();
            // Propagate final ticket removals, save all chunks, drain unloads, and flush RegionFile IOWorker to disk
            cache.pollTask();
            cache.save(true);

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

        private record Tile(int cx, int cz, int radius, int targetChunks) {}
    }
}
