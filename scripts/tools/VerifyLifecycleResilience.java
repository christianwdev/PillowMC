package dev.pillowmc.verify;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pig;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.spigotmc.PillowCommand;

/**
 * Live-server lifecycle, concurrency, and failure-resilience verifier:
 *  1. Cross-world teleportAsync safety (dying health==0 mob rejected, live mob succeeds)
 *  2. Concurrent off-thread ChunkMap.visibleChunkMap iteration/clone/containsValue during live chunk churn
 *  3. Live Bukkit.unloadWorld() with active pillow pregen + in-flight getChunkAtAsync + CraftBlock cache invalidation + zero Windows FD leak
 *  4. Clean /stop while a large pillow pregen job is actively running
 */
public final class VerifyLifecycleResilience extends JavaPlugin implements Listener {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                runAllChecks();
            } catch (Throwable t) {
                getLogger().log(java.util.logging.Level.SEVERE, "LIFECYCLE_RESILIENCE_FAILED", t);
                Bukkit.shutdown();
            }
        }, 5L);
    }

    private void runAllChecks() throws Exception {
        World mainWorld = Bukkit.getWorlds().get(0);

        // 1. Create a disposable flat secondary world
        String tempName = "pillow_lifecycle_test";
        WorldCreator wc = new WorldCreator(tempName)
                .type(WorldType.FLAT)
                .generatorSettings("{\"biome\":\"minecraft:plains\",\"layers\":[{\"block\":\"minecraft:bedrock\",\"height\":1},{\"block\":\"minecraft:dirt\",\"height\":2},{\"block\":\"minecraft:grass_block\",\"height\":1}]}")
                .generateStructures(false);
        World tempWorld = Bukkit.createWorld(wc);
        check(tempWorld != null, "failed to create temp world");
        Path tempWorldFolder = tempWorld.getWorldFolder().toPath();

        // 2. Verify CraftBlock has NO strong cachedStates PalettedContainer field (no heap pinning after unload)
        boolean hasCachedStatesField = false;
        for (Field f : CraftBlock.class.getDeclaredFields()) {
            if (f.getName().equals("cachedStates")) hasCachedStatesField = true;
        }
        check(!hasCachedStatesField, "CraftBlock must not retain strong cachedStates PalettedContainer reference");

        // 3. Cross-world teleportAsync: dying mob (health==0) must return false; live mob must succeed!
        Location spawnLoc = new Location(mainWorld, 8.5, 65.0, 8.5);
        Location targetLoc = new Location(tempWorld, 48.5, 65.0, 48.5);
        Pig dyingPig = (Pig) mainWorld.spawnEntity(spawnLoc, EntityType.PIG);
        dyingPig.setHealth(0.0);
        CompletableFuture<Boolean> dyingTp = dyingPig.teleportAsync(targetLoc, TeleportCause.PLUGIN);

        Pig livePig = (Pig) mainWorld.spawnEntity(spawnLoc, EntityType.PIG);
        CompletableFuture<Boolean> liveTp = livePig.teleportAsync(targetLoc, TeleportCause.PLUGIN);

        // 4. Off-thread ChunkMap.visibleChunkMap concurrency hammer while loading/unloading chunks on main thread
        ServerLevel nmsTemp = ((CraftWorld) tempWorld).getHandle();
        ChunkMap cm = nmsTemp.getChunkSource().chunkMap;
        AtomicBoolean stopHammer = new AtomicBoolean(false);
        AtomicReference<Throwable> hammerErr = new AtomicReference<>();
        AtomicInteger offThreadScans = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch hammerStarted = new CountDownLatch(4);
        for (int t = 0; t < 4; t++) {
            pool.execute(() -> {
                hammerStarted.countDown();
                try {
                    while (!stopHammer.get()) {
                        int sz = cm.visibleChunkMap.size();
                        boolean empty = cm.visibleChunkMap.isEmpty();
                        if (sz == 0 && !empty) throw new AssertionError("size/isEmpty mismatch");
                        int c = 0;
                        for (ChunkHolder h : cm.visibleChunkMap.values()) {
                            if (h != null) c++;
                        }
                        cm.visibleChunkMap.containsValue(null);
                        var snap = cm.visibleChunkMap.clone();
                        if (snap == cm.visibleChunkMap) throw new AssertionError("off-thread clone returned live map");
                        offThreadScans.incrementAndGet();
                    }
                } catch (Throwable ex) {
                    hammerErr.compareAndSet(null, ex);
                }
            });
        }
        check(hammerStarted.await(5, TimeUnit.SECONDS), "hammer threads did not start");

        // Churn chunks on main thread while off-thread hammer runs
        List<Chunk> churned = new ArrayList<>();
        for (int cx = 10; cx < 18; cx++) {
            for (int cz = 10; cz < 14; cz++) {
                Chunk ch = tempWorld.getChunkAt(cx, cz);
                ch.getBlock(0, 64, 0).setType(Material.STONE, false);
                churned.add(ch);
            }
        }
        for (Chunk ch : churned) {
            tempWorld.unloadChunk(ch.getX(), ch.getZ(), true);
        }
        stopHammer.set(true);
        pool.shutdown();
        check(pool.awaitTermination(5, TimeUnit.SECONDS), "hammer pool did not stop");
        if (hammerErr.get() != null) {
            throw new AssertionError("Off-thread IncrementalVisibleChunkMap race!", hammerErr.get());
        }
        check(offThreadScans.get() > 20, "expected >20 off-thread scans, got " + offThreadScans.get());

        // Populate retained CraftBlock cache on tempWorld before unload
        Block retainedBlock = tempWorld.getBlockAt(32, 64, 32);
        retainedBlock.setType(Material.GOLD_BLOCK, false);
        check(retainedBlock.getType() == Material.GOLD_BLOCK, "expected GOLD_BLOCK");
        long verBeforeUnload = nmsTemp.pillowBlockChangeCount;

        // Fire async chunk loads & start live pillow pregen on tempWorld, then verify teleportAsync + unloadWorld next tick!
        List<CompletableFuture<Chunk>> inFlight = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            inFlight.add(tempWorld.getChunkAtAsync(40 + i, 40 + i, true, true));
        }
        AtomicBoolean callbackOnMain = new AtomicBoolean(false);
        tempWorld.getChunkAtAsync(40, 40, true, true, c -> {
            callbackOnMain.set(Bukkit.isPrimaryThread());
        });

        // Verify pillow.yml was initialized alongside spigot.yml and /pillow status|aot|reload|help succeed cleanly
        java.io.File pillowYml = org.spigotmc.PillowConfig.getConfigFile();
        check(pillowYml != null && pillowYml.isFile(), "pillow.yml must exist on live server startup");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow status"), "/pillow status failed");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow aot"), "/pillow aot failed");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow reload"), "/pillow reload failed");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow help"), "/pillow help failed");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow compact " + mainWorld.getName()), "/pillow compact failed");

        // Start a live pregen job on tempWorld! (syntax: /pillow pregen <cx> <cz> <radius> [world])
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow pregen 0 0 256 " + tempName);

        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                // Verify teleportAsync results
                check(dyingTp.isDone() && Boolean.FALSE.equals(dyingTp.getNow(null)),
                        "dying mob (health==0) must NOT teleport across worlds!");
                check(liveTp.get(5, TimeUnit.SECONDS), "live mob cross-world teleportAsync must succeed");
                check(livePig.getWorld().equals(tempWorld), "live mob did not arrive in tempWorld");

                Field activeJobF = PillowCommand.class.getDeclaredField("ACTIVE_JOB");
                activeJobF.setAccessible(true);
                // Unload tempWorld WHILE pregen & async loads are active!
                boolean unloaded = Bukkit.unloadWorld(tempWorld, true);
                check(unloaded, "Bukkit.unloadWorld(tempWorld, true) returned false");
                check(nmsTemp.pillowBlockChangeCount > verBeforeUnload,
                        "chunk/world unload must bump pillowBlockChangeCount to invalidate retained CraftBlocks");

                // Verify pregen job was cancelled and cleared by world unload
                Object activeJob = ((AtomicReference<?>) activeJobF.get(null)).get();
                check(activeJob == null, "unloadWorld must cancel and clear active pregen job on that world");

                // Verify every in-flight getChunkAtAsync settles cleanly (no hangs!)
                CompletableFuture.allOf(inFlight.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);

                // Verify ZERO leaked FileChannel handles: delete the entire temp world folder (including all .mca files) immediately on Windows!
                deleteTree(tempWorldFolder);
                check(!Files.exists(tempWorldFolder), "temp world folder still exists after delete (possible FD leak!)");

                // 5. Start a large pregen job on main world RIGHT before /stop -> must shut down cleanly without deadlock!
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow pregen 0 0 1024 " + mainWorld.getName());
                check(((AtomicReference<?>) activeJobF.get(null)).get() != null, "large pregen job must be active before /stop");
                getLogger().info("LIFECYCLE_RESILIENCE_OK scans=" + offThreadScans.get()
                        + " callbackMain=" + callbackOnMain.get());
                Bukkit.shutdown();
            } catch (Throwable t) {
                getLogger().log(java.util.logging.Level.SEVERE, "LIFECYCLE_RESILIENCE_FAILED", t);
                Bukkit.shutdown();
            }
        }, 15L);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
