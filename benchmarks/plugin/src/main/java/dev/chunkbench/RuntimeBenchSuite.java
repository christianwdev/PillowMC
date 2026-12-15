package dev.chunkbench;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Repeater;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Deterministic runtime performance & 1:1 parity harness for Stock Spigot vs PillowMC.
 * Covers: (1) Mob AI / Brain / GoalSelector / PathFinder, (2) Entity collisions & spatial queries,
 * (3) Chunk+Light packet serialization, (4) Random chunk ticks, fluids & redstone circuits.
 */
public final class RuntimeBenchSuite {

    private RuntimeBenchSuite() {}

    public static void runBench(JavaPlugin plugin) {
        String label = System.getProperty("bench.label", "unknown");
        String suite = System.getProperty("bench.runtimeSuite", "all");
        String outFile = System.getProperty("bench.out", "runtime_bench.json");
        long seed = Long.getLong("bench.seed", 114862964781274189L);

        if (suite.equals("live_server")) {
            runLiveServerBench(plugin, label, outFile, seed);
            return;
        }

        try {
            StringBuilder json = new StringBuilder();
            json.append("{\n");
            json.append("  \"label\": \"").append(label).append("\",\n");
            json.append("  \"suite\": \"").append(suite).append("\",\n");

            boolean first = true;
            if (suite.equals("all") || suite.equals("mob_ai")) {
                BenchMetrics m = benchMobAi(plugin, seed);
                if (!first) json.append(",\n");
                first = false;
                appendMetrics(json, "mob_ai", m);
                plugin.getLogger().info(String.format(Locale.ROOT,
                        "[ChunkBench] [%s] RUNTIME mob_ai: %.2f mspt mean (p95=%.2f, max=%.2f) | total=%.3fs | CPU=%.2fs | GC=%d (%dms) | Alloc=%.1f MB | detail=%s",
                        label, m.meanMspt, m.p95Mspt, m.maxMspt, m.wallSec, m.cpuSec, m.gcCount, m.gcMs, m.allocMb, m.detail));
            }
            if (suite.equals("all") || suite.equals("entity_collision")) {
                BenchMetrics m = benchEntityCollision(plugin, seed);
                if (!first) json.append(",\n");
                first = false;
                appendMetrics(json, "entity_collision", m);
                plugin.getLogger().info(String.format(Locale.ROOT,
                        "[ChunkBench] [%s] RUNTIME entity_collision: %.2f mspt mean (p95=%.2f, max=%.2f) | total=%.3fs | CPU=%.2fs | GC=%d (%dms) | Alloc=%.1f MB | detail=%s",
                        label, m.meanMspt, m.p95Mspt, m.maxMspt, m.wallSec, m.cpuSec, m.gcCount, m.gcMs, m.allocMb, m.detail));
            }
            if (suite.equals("all") || suite.equals("netcode_packets")) {
                BenchMetrics m = benchNetcodePackets(plugin, seed);
                if (!first) json.append(",\n");
                first = false;
                appendMetrics(json, "netcode_packets", m);
                plugin.getLogger().info(String.format(Locale.ROOT,
                        "[ChunkBench] [%s] RUNTIME netcode_packets: %.1f pkts/s | total=%.3fs | CPU=%.2fs | GC=%d (%dms) | Alloc=%.1f MB | detail=%s",
                        label, m.opsPerSec, m.wallSec, m.cpuSec, m.gcCount, m.gcMs, m.allocMb, m.detail));
            }
            if (suite.equals("all") || suite.equals("block_ticks")) {
                BenchMetrics m = benchBlockTicks(plugin, seed);
                if (!first) json.append(",\n");
                first = false;
                appendMetrics(json, "block_ticks", m);
                plugin.getLogger().info(String.format(Locale.ROOT,
                        "[ChunkBench] [%s] RUNTIME block_ticks: %.2f mspt mean (p95=%.2f, max=%.2f) | total=%.3fs | CPU=%.2fs | GC=%d (%dms) | Alloc=%.1f MB | detail=%s",
                        label, m.meanMspt, m.p95Mspt, m.maxMspt, m.wallSec, m.cpuSec, m.gcCount, m.gcMs, m.allocMb, m.detail));
            }

            json.append("\n}\n");
            Path outPath = Path.of(outFile);
            if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
            Files.writeString(outPath, json.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            plugin.getLogger().severe("[ChunkBench] RUNTIME BENCH FAILED: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    public static void runParity(JavaPlugin plugin) {
        String outFile = System.getProperty("bench.parityOut", "runtime_parity.txt");
        long seed = Long.getLong("bench.seed", 114862964781274189L);
        try {
            World world = createFlatBenchWorld("rt_parity", seed);
            ServerLevel level = ((CraftWorld) world).getHandle();
            forceLoadRadius(level, 0, 0, 5);
            configureDeterministicRules(level, 0);

            awaitTickingArea(level, 4);
            ChunkBenchPlugin.awaitRegionLight(level, 0, 0, 5);

            // Build deterministic obstacle maze for PathFinder + BlockCollisions + Redstone + Fluids
            buildMazeArena(world, 0, 0, 48);

            // 1. Exact PathFinder parity: 80 deterministic A* path queries across obstacle maze
            String pathSha = verifyPathFinderParity(world, level);

            // 2. Exact BlockCollisions parity: 600 entity AABB collision queries (full cubes, slabs, stairs, air, walls)
            String blockColSha = verifyBlockCollisionsParity(level);

            // 3. Exact EntitySectionStorage spatial query parity: 120 static entities + 400 AABB queries
            String entityQuerySha = verifyEntityQueryParity(world, level);

            // 4. Exact Redstone + Fluid tick parity: 8 circuits + 6 water cascades ticked 80 times
            String redstoneFluidSha = verifyRedstoneAndFluidParity(world, level);

            // 5. Exact Chunk+Light Packet serialization parity across 9x9 = 81 deterministic chunks
            String packetSha = verifyPacketParity(level, 0, 0, 4);
            verifyPacketBuffers(level, level.getChunkSource().getChunkNow(-2, 1));

            String summary = "PATHFINDER=" + pathSha + "\n"
                    + "BLOCK_COLLISIONS=" + blockColSha + "\n"
                    + "ENTITY_QUERIES=" + entityQuerySha + "\n"
                    + "REDSTONE_FLUID=" + redstoneFluidSha + "\n"
                    + "CHUNK_PACKETS=" + packetSha + "\n";

            Path outPath = Path.of(outFile);
            if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
            Files.writeString(outPath, summary, StandardCharsets.UTF_8);
            plugin.getLogger().info("[ChunkBench] RUNTIME-PARITY:\n" + summary);
        } catch (Exception e) {
            plugin.getLogger().severe("[ChunkBench] RUNTIME PARITY FAILED: " + e);
            e.printStackTrace();
            throw new RuntimeException(e);
        } finally {
            Bukkit.shutdown();
        }
    }

    /**
     * Realistic live-ticking SMP server benchmark running on the real MinecraftServer tick loop
     * (natural game ticks ENABLED via vanilla /tick sprint, NO frozen ticks):
     * - Real Overworld terrain (81-chunk SMP hub, vanilla randomTickSpeed=3)
     * - 320 active mixed mobs (Zombies, Skeletons, Villagers w/ POIs, Cows, Sheep, Iron Golems)
     * - 120 active hoppers (chest chains, hopper-to-hopper loops, open-top item-sucking hoppers + 80 Item entities)
     * - 16 live redstone clocks + 8 flowing water cascades
     * - Concurrent async Overworld chunk exploration + packet encoding + trailing chunk unloads/saves
     */
    private static void runLiveServerBench(JavaPlugin plugin, String label, String outFile, long seed) {
        World world = Bukkit.getWorlds().get(0);
        ServerLevel level = ((CraftWorld) world).getHandle();
        ServerChunkCache chunkSource = level.getChunkSource();
        net.minecraft.server.MinecraftServer server = level.getServer();

        // Real vanilla game cycle ENABLED (not frozen!), vanilla randomTickSpeed=3
        server.tickRateManager().setFrozen(false);
        world.setTime(18000L); // Midnight so undead mobs don't immediately burn in sunlight
        level.getGameRules().set(GameRules.ADVANCE_WEATHER, false, level);
        level.getGameRules().set(GameRules.SPAWN_MOBS, false, level);
        level.getGameRules().set(GameRules.MAX_ENTITY_CRAMMING, 0, level);
        level.getGameRules().set(GameRules.RANDOM_TICK_SPEED, 3, level);

        // Load 9x9 = 81 chunk SMP hub around (0, 0)
        forceLoadRadius(level, 0, 0, 4);

        // 1. Place workstations/beds (POIs) & 16 live redstone clocks + 8 water cascades on real Overworld surface
        for (int i = 0; i < 16; i++) {
            int ox = -48 + (i % 4) * 24;
            int oz = -48 + (i / 4) * 24;
            int oy = Math.max(64, world.getHighestBlockYAt(ox + 3, oz + 1) + 4);
            buildRedstoneClock(world, ox, oy, oz);
            world.getBlockAt(ox + 1, oy, oz + 3).setType((i & 1) == 0 ? Material.COMPOSTER : Material.LECTERN, false);
        }
        for (int i = 0; i < 8; i++) {
            int wx = -42 + i * 12;
            int wz = 52;
            int wy = Math.max(66, world.getHighestBlockYAt(wx, wz) + 5);
            world.getBlockAt(wx, wy, wz).setType(Material.WATER, true);
        }

        // 2. Build 120 active hoppers (40 hopper->chest, 40 hopper<->hopper loops, 40 open item-sucking hoppers + 80 Item entities)
        List<Entity> allEntities = new ArrayList<>(420);
        int baseY = Math.max(68, world.getHighestBlockYAt(0, 0) + 12);
        // Platform for hopper farm at (x = -30..30, z = -30..-10)
        for (int i = 0; i < 40; i++) {
            int hx = -28 + (i % 10) * 6;
            int hz = -28 + (i / 10) * 4;
            // Hopper -> Chest chain
            org.bukkit.block.Block chestBlk = world.getBlockAt(hx + 1, baseY, hz);
            chestBlk.setType(Material.CHEST, false);
            org.bukkit.block.Block hopBlk = world.getBlockAt(hx, baseY, hz);
            hopBlk.setType(Material.HOPPER, false);
            var hData = (org.bukkit.block.data.type.Hopper) hopBlk.getBlockData();
            hData.setFacing(BlockFace.EAST);
            hopBlk.setBlockData(hData, false);
            if (hopBlk.getState() instanceof org.bukkit.block.Hopper hopState) {
                hopState.getInventory().setItem(0, new ItemStack(Material.COBBLESTONE, 64));
                hopState.getInventory().setItem(1, new ItemStack(Material.IRON_INGOT, 64));
            }

            // Hopper <-> Hopper loop (2 hoppers facing each other)
            org.bukkit.block.Block hA = world.getBlockAt(hx + 3, baseY, hz);
            org.bukkit.block.Block hB = world.getBlockAt(hx + 4, baseY, hz);
            hA.setType(Material.HOPPER, false);
            hB.setType(Material.HOPPER, false);
            var dA = (org.bukkit.block.data.type.Hopper) hA.getBlockData();
            dA.setFacing(BlockFace.EAST);
            hA.setBlockData(dA, false);
            var dB = (org.bukkit.block.data.type.Hopper) hB.getBlockData();
            dB.setFacing(BlockFace.WEST);
            hB.setBlockData(dB, false);
            if (hA.getState() instanceof org.bukkit.block.Hopper sA) {
                sA.getInventory().setItem(0, new ItemStack(Material.GOLD_INGOT, 32));
            }
            if (hB.getState() instanceof org.bukkit.block.Hopper sB) {
                sB.getInventory().setItem(0, new ItemStack(Material.REDSTONE, 32));
            }

            // Open-top item-collection hopper with 2 un-suckable/full-inventory Item entities resting above it
            org.bukkit.block.Block hOpen = world.getBlockAt(hx, baseY, hz + 2);
            hOpen.setType(Material.HOPPER, false);
            if (hOpen.getState() instanceof org.bukkit.block.Hopper sOpen) {
                // Fill all 5 slots with non-stackable stone swords so hopper continuously scans items above every tick!
                for (int sl = 0; sl < 5; sl++) {
                    sOpen.getInventory().setItem(sl, new ItemStack(Material.WOODEN_SWORD, 1));
                }
            }
            for (int k = 0; k < 2; k++) {
                Item item = world.dropItem(new Location(world, hx + 0.35 + k * 0.3, baseY + 1.15, hz + 2.5), new ItemStack(Material.DIAMOND, 1));
                item.setUnlimitedLifetime(true);
                item.setPickupDelay(999999);
                allEntities.add(((CraftEntity) item).getHandle());
            }
        }

        // 3. Spawn 320 active mixed mobs across real Overworld terrain
        Random rng = new Random(seed ^ 0x51A1E57L);
        EntityType[] mix = {
            EntityType.ZOMBIE, EntityType.ZOMBIE, EntityType.ZOMBIE,
            EntityType.SKELETON, EntityType.SKELETON,
            EntityType.VILLAGER, EntityType.VILLAGER, EntityType.VILLAGER,
            EntityType.SHEEP, EntityType.SHEEP,
            EntityType.COW, EntityType.IRON_GOLEM
        };
        for (int i = 0; i < 320; i++) {
            int bx = -44 + rng.nextInt(89);
            int bz = -44 + rng.nextInt(89);
            int by = Math.max(64, world.getHighestBlockYAt(bx, bz) + 1);
            org.bukkit.entity.Entity e = world.spawnEntity(new Location(world, bx + 0.5, by, bz + 0.5), mix[i % mix.length]);
            if (e instanceof LivingEntity le) {
                le.setRemoveWhenFarAway(false);
                le.setPersistent(true);
            }
            allEntities.add(((CraftEntity) e).getHandle());
        }

        final int warmupTicks = 40;
        final int measureTicks = 200;
        final long[] tickNs = new long[measureTicks];
        final int[] step = {0};
        final int[] exploreIdx = {0};
        final int[] prevExplore = {Integer.MIN_VALUE, Integer.MIN_VALUE};
        final int exploreR = 3; // 7x7 = 49 chunks per moving player window
        final AtomicInteger liveChunksLoaded = new AtomicInteger();
        final AtomicInteger livePacketsEncoded = new AtomicInteger();
        final long[] startMetrics = new long[4]; // wall0, cpu0, alloc0, gcCount0
        final long[] gcTime0 = new long[1];

        // Start real natural game sprint (runs full MinecraftServer.tickServer() loop without idle 50ms sleep)
        server.tickRateManager().requestGameToSprint(warmupTicks + measureTicks + 10);

        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            int cur = step[0];
            keepAllActive(allEntities);

            if (cur == warmupTicks) {
                GcSnapshot gc0 = GcSnapshot.capture();
                startMetrics[0] = System.nanoTime();
                startMetrics[1] = totalCpuNanos();
                startMetrics[2] = totalAllocatedBytes();
                startMetrics[3] = gc0.count;
                gcTime0[0] = gc0.timeMs;
            } else if (cur > warmupTicks && cur <= warmupTicks + measureTicks) {
                long[] ring = server.getTickTimesNanos();
                int prevSlot = Math.floorMod(server.getTickCount() - 1, ring.length);
                tickNs[cur - warmupTicks - 1] = ring[prevSlot];
            }

            // Concurrent live Overworld chunk exploration + packet encoding every 15 ticks during measured window
            if (cur >= warmupTicks && cur < warmupTicks + measureTicks && ((cur - warmupTicks) % 15 == 0)) {
                int idx = exploreIdx[0]++;
                int ex = 40 + idx * 4;
                int ez = 40 + (idx & 1) * 4;
                if (prevExplore[0] != Integer.MIN_VALUE) {
                    chunkSource.removeTicketWithRadius(TicketType.FORCED, new ChunkPos(prevExplore[0], prevExplore[1]), exploreR);
                }
                prevExplore[0] = ex;
                prevExplore[1] = ez;
                CompletableFuture<?> f = chunkSource.addTicketAndLoadWithRadius(TicketType.FORCED, new ChunkPos(ex, ez), exploreR);
                f.whenComplete((v, err) -> {
                    if (err != null) return;
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        LevelLightEngine lightEngine = chunkSource.getLightEngine();
                        ByteBuf rawBuf = Unpooled.buffer(65536);
                        RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());
                        try {
                            for (int cx = ex - exploreR; cx <= ex + exploreR; cx++) {
                                for (int cz = ez - exploreR; cz <= ez + exploreR; cz++) {
                                    LevelChunk lc = chunkSource.getChunkNow(cx, cz);
                                    if (lc != null) {
                                        liveChunksLoaded.incrementAndGet();
                                        rawBuf.clear();
                                        ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(lc, lightEngine, null, null);
                                        ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(regBuf, pkt);
                                        livePacketsEncoded.incrementAndGet();
                                    }
                                }
                            }
                        } finally {
                            rawBuf.release();
                        }
                    });
                });
            }

            step[0] = cur + 1;
            if (cur >= warmupTicks + measureTicks) {
                task.cancel();
                long wallNs = System.nanoTime() - startMetrics[0];
                long cpuNs = totalCpuNanos() - startMetrics[1];
                long allocBytes = totalAllocatedBytes() - startMetrics[2];
                GcSnapshot gc1 = GcSnapshot.capture();
                if (prevExplore[0] != Integer.MIN_VALUE) {
                    chunkSource.removeTicketWithRadius(TicketType.FORCED, new ChunkPos(prevExplore[0], prevExplore[1]), exploreR);
                }
                int alive = 0;
                for (Entity e : allEntities) {
                    if (!e.isRemoved()) alive++;
                }
                String detail = "ticks=" + measureTicks + ",alive=" + alive + "/" + allEntities.size()
                        + ",hoppers=120,liveChunks=" + liveChunksLoaded.get() + ",livePkts=" + livePacketsEncoded.get();
                BenchMetrics m = BenchMetrics.fromTicks(tickNs, wallNs, cpuNs, allocBytes,
                        gc1.count - startMetrics[3], gc1.timeMs - gcTime0[0], detail);
                plugin.getLogger().info(String.format(Locale.ROOT,
                        "[ChunkBench] [%s] LIVE_SERVER: %.2f mspt mean (p95=%.2f, max=%.2f, capTPS=%.1f) | total=%.3fs | CPU=%.2fs | GC=%d (%dms) | Alloc=%.1f MB | %s",
                        label, m.meanMspt, m.p95Mspt, m.maxMspt, Math.min(20.0, m.opsPerSec),
                        m.wallSec, m.cpuSec, m.gcCount, m.gcMs, m.allocMb, m.detail));
                try {
                    StringBuilder json = new StringBuilder();
                    json.append("{\n  \"label\": \"").append(label).append("\",\n  \"suite\": \"live_server\",\n");
                    appendMetrics(json, "live_server", m);
                    json.append("\n}\n");
                    Path outPath = Path.of(outFile);
                    if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
                    Files.writeString(outPath, json.toString(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    plugin.getLogger().severe("[ChunkBench] Failed writing live_server report: " + e);
                }
                Bukkit.shutdown();
            }
        }, 1L, 1L);
    }

    private static BenchMetrics benchMobAi(JavaPlugin plugin, long seed) {
        World world = createFlatBenchWorld("rt_mob_ai", seed);
        ServerLevel level = ((CraftWorld) world).getHandle();
        forceLoadRadius(level, 0, 0, 5);
        configureDeterministicRules(level, 0);
        world.setTime(18000L); // Midnight so undead mobs don't burn
        buildMazeArena(world, 0, 0, 48);

        AtomicInteger targetEvents = new AtomicInteger();
        Listener listener = new Listener() {
            @EventHandler
            public void onTarget(EntityTargetEvent e) {
                targetEvents.incrementAndGet();
            }
        };
        Bukkit.getPluginManager().registerEvents(listener, plugin);

        Random rng = new Random(seed ^ 0xA1B2C3D4L);
        List<Entity> nmsEntities = new ArrayList<>(480);
        EntityType[] mix = {
            EntityType.ZOMBIE, EntityType.ZOMBIE, EntityType.ZOMBIE,
            EntityType.SKELETON, EntityType.SKELETON,
            EntityType.VILLAGER, EntityType.VILLAGER, EntityType.VILLAGER,
            EntityType.SHEEP, EntityType.SHEEP,
            EntityType.COW, EntityType.IRON_GOLEM
        };
        for (int i = 0; i < 480; i++) {
            int bx = -40 + rng.nextInt(81);
            int bz = -40 + rng.nextInt(81);
            int by = world.getHighestBlockYAt(bx, bz) + 1;
            EntityType type = mix[i % mix.length];
            org.bukkit.entity.Entity e = world.spawnEntity(new Location(world, bx + 0.5, by, bz + 0.5), type);
            if (e instanceof LivingEntity le) {
                le.setRemoveWhenFarAway(false);
                le.setPersistent(true);
            }
            nmsEntities.add(((CraftEntity) e).getHandle());
        }

        // Warmup 25 ticks
        for (int t = 0; t < 25; t++) {
            keepAllActive(nmsEntities);
            level.tick(() -> true);
        }

        System.gc();
        try { Thread.sleep(100); } catch (InterruptedException ignored) {}

        int ticks = 150;
        long[] tickNs = new long[ticks];
        GcSnapshot gc0 = GcSnapshot.capture();
        long cpu0 = totalCpuNanos();
        long alloc0 = totalAllocatedBytes();
        long tStart = System.nanoTime();
        for (int t = 0; t < ticks; t++) {
            keepAllActive(nmsEntities);
            long t0 = System.nanoTime();
            level.tick(() -> true);
            tickNs[t] = System.nanoTime() - t0;
        }
        long wallNs = System.nanoTime() - tStart;
        long cpuNs = totalCpuNanos() - cpu0;
        long allocBytes = totalAllocatedBytes() - alloc0;
        GcSnapshot gc1 = GcSnapshot.capture();

        int alive = 0;
        for (Entity e : nmsEntities) {
            if (!e.isRemoved()) {
                if (!Double.isFinite(e.getX()) || !Double.isFinite(e.getY()) || !Double.isFinite(e.getZ())) {
                    throw new IllegalStateException("Non-finite entity position in mob_ai!");
                }
                alive++;
            }
        }
        String detail = "alive=" + alive + "/480,targetEvents=" + targetEvents.get();
        return BenchMetrics.fromTicks(tickNs, wallNs, cpuNs, allocBytes, gc1.count - gc0.count, gc1.timeMs - gc0.timeMs, detail);
    }

    private static BenchMetrics benchEntityCollision(JavaPlugin plugin, long seed) {
        World world = createFlatBenchWorld("rt_collision", seed);
        ServerLevel level = ((CraftWorld) world).getHandle();
        forceLoadRadius(level, 0, 0, 4);
        configureDeterministicRules(level, 0);
        level.getGameRules().set(GameRules.MAX_ENTITY_CRAMMING, 0, level);

        // Enclosed 24x24 stone pen with mixed slabs/stairs floor inside
        for (int x = -12; x <= 12; x++) {
            for (int z = -12; z <= 12; z++) {
                boolean wall = (x == -12 || x == 12 || z == -12 || z == 12);
                if (wall) {
                    for (int y = 65; y <= 68; y++) {
                        world.getBlockAt(x, y, z).setType(Material.STONE, false);
                    }
                } else if (((x + z) & 7) == 0) {
                    world.getBlockAt(x, 65, z).setType(Material.STONE_SLAB, false);
                }
            }
        }

        Random rng = new Random(seed ^ 0xC0111DEEL);
        List<Entity> nmsEntities = new ArrayList<>(500);
        for (int i = 0; i < 400; i++) {
            double x = -10.5 + rng.nextDouble() * 21.0;
            double z = -10.5 + rng.nextDouble() * 21.0;
            EntityType type = (i % 2 == 0) ? EntityType.COW : EntityType.SHEEP;
            org.bukkit.entity.Entity e = world.spawnEntity(new Location(world, x, 66.0, z), type);
            if (e instanceof LivingEntity le) {
                le.setRemoveWhenFarAway(false);
                le.setPersistent(true);
            }
            nmsEntities.add(((CraftEntity) e).getHandle());
        }
        for (int i = 0; i < 100; i++) {
            double x = -10.5 + rng.nextDouble() * 21.0;
            double z = -10.5 + rng.nextDouble() * 21.0;
            Item item = world.dropItem(new Location(world, x, 66.5, z), new ItemStack(Material.DIAMOND, 1));
            item.setUnlimitedLifetime(true);
            item.setPickupDelay(999999);
            nmsEntities.add(((CraftEntity) item).getHandle());
        }

        // Precompute 1,000 deterministic spatial query AABBs
        AABB[] queryBoxes = new AABB[1000];
        for (int i = 0; i < queryBoxes.length; i++) {
            double cx = -11.0 + rng.nextDouble() * 22.0;
            double cz = -11.0 + rng.nextDouble() * 22.0;
            double rad = 1.5 + rng.nextDouble() * 6.0;
            queryBoxes[i] = new AABB(cx - rad, 64.0, cz - rad, cx + rad, 70.0, cz + rad);
        }

        for (int t = 0; t < 20; t++) {
            keepAllActive(nmsEntities);
            level.tick(() -> true);
        }

        System.gc();
        try { Thread.sleep(100); } catch (InterruptedException ignored) {}

        int ticks = 120;
        long[] tickNs = new long[ticks];
        long queryHits = 0;
        GcSnapshot gc0 = GcSnapshot.capture();
        long cpu0 = totalCpuNanos();
        long alloc0 = totalAllocatedBytes();
        long tStart = System.nanoTime();
        for (int t = 0; t < ticks; t++) {
            keepAllActive(nmsEntities);
            long t0 = System.nanoTime();
            level.tick(() -> true);
            // Also exercise EntitySectionStorage.getEntities heavily
            for (int q = 0; q < 40; q++) {
                queryHits += level.getEntities((Entity) null, queryBoxes[(t * 40 + q) % queryBoxes.length]).size();
            }
            tickNs[t] = System.nanoTime() - t0;
        }
        long wallNs = System.nanoTime() - tStart;
        long cpuNs = totalCpuNanos() - cpu0;
        long allocBytes = totalAllocatedBytes() - alloc0;
        GcSnapshot gc1 = GcSnapshot.capture();

        int alive = 0;
        for (Entity e : nmsEntities) {
            if (!e.isRemoved()) alive++;
        }
        String detail = "alive=" + alive + "/500,queryHits=" + queryHits;
        return BenchMetrics.fromTicks(tickNs, wallNs, cpuNs, allocBytes, gc1.count - gc0.count, gc1.timeMs - gc0.timeMs, detail);
    }

    private static BenchMetrics benchNetcodePackets(JavaPlugin plugin, long seed) throws Exception {
        World world = Bukkit.getWorlds().get(0);
        ServerLevel level = ((CraftWorld) world).getHandle();
        ServerChunkCache chunkSource = level.getChunkSource();
        int radius = 7; // 15x15 = 225 real vanilla Overworld chunks
        int cx0 = Integer.getInteger("bench.packetCenter", 30), cz0 = cx0;
        int passes = Integer.getInteger("bench.packetPasses", 80);
        if (passes < 1 || passes > 10000) throw new IllegalArgumentException("Invalid packet pass count");
        forceLoadRadius(level, cx0, cz0, radius);

        List<LevelChunk> chunks = new ArrayList<>((2 * radius + 1) * (2 * radius + 1));
        for (int cx = cx0 - radius; cx <= cx0 + radius; cx++) {
            for (int cz = cz0 - radius; cz <= cz0 + radius; cz++) {
                LevelChunk lc = chunkSource.getChunkNow(cx, cz);
                if (lc == null || lc.getPos().x() != cx || lc.getPos().z() != cz)
                    throw new IllegalStateException("Missing or misplaced packet chunk " + cx + "," + cz);
                chunks.add(lc);
            }
        }

        String digest = verifyPacketParity(level, cx0, cz0, radius);
        ByteBuf buffer = Unpooled.buffer(131072);
        try {
            return timePackets(level, chunks, passes, digest, buffer);
        } finally {
            buffer.release();
        }
    }

    private static BenchMetrics timePackets(ServerLevel level, List<LevelChunk> chunks, int passes,
                                            String digest, ByteBuf rawBuf) throws Exception {
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());

        // Export input to the separate compression verifier only on explicit fixture runs.
        String corpus = System.getProperty("bench.packetCorpus");
        if (corpus != null) {
            try (var file = new java.io.DataOutputStream(new java.io.BufferedOutputStream(
                    Files.newOutputStream(Path.of(corpus), java.nio.file.StandardOpenOption.CREATE_NEW)))) {
                for (LevelChunk chunk : chunks) {
                    rawBuf.clear();
                    regBuf.writeVarInt(46); // GameProtocols clientbound chunk with light, 26.3
                    ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(regBuf,
                            new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null));
                    file.writeInt(rawBuf.readableBytes());
                    rawBuf.readBytes(file, rawBuf.readableBytes());
                }
            }
        }
        // Establish the byte count before timing. The complete codec includes the two coordinates.
        long onePass = 0;
        for (int pass = 0; pass < 15; pass++) {
            for (LevelChunk lc : chunks) {
                rawBuf.clear();
                ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(lc, lightEngine, null, null);
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(regBuf, pkt);
                if (pass == 14) {
                    onePass += rawBuf.readableBytes();
                    var decoded = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(regBuf);
                    if (rawBuf.isReadable() || ChunkBenchPlugin.packetXOf(decoded) != ChunkBenchPlugin.packetXOf(pkt) || ChunkBenchPlugin.packetZOf(decoded) != ChunkBenchPlugin.packetZOf(pkt))
                        throw new IllegalStateException("Bad packet framing for " + lc.getPos());
                }
            }
        }

        System.gc();
        try { Thread.sleep(100); } catch (InterruptedException ignored) {}

        long totalBytes = 0;
        int totalPackets = passes * chunks.size();
        GcSnapshot gc0 = GcSnapshot.capture();
        long cpu0 = totalCpuNanos();
        long alloc0 = totalAllocatedBytes();
        long tStart = System.nanoTime();
        for (int pass = 0; pass < passes; pass++) {
            for (LevelChunk lc : chunks) {
                rawBuf.clear();
                ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(lc, lightEngine, null, null);
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(regBuf, pkt);
                totalBytes += rawBuf.readableBytes();
            }
        }
        long wallNs = System.nanoTime() - tStart;
        long cpuNs = totalCpuNanos() - cpu0;
        long allocBytes = totalAllocatedBytes() - alloc0;
        GcSnapshot gc1 = GcSnapshot.capture();
        if (onePass <= 0 || totalBytes != passes * onePass)
            throw new IllegalStateException("Packet payload size changed during measurement");

        double wallSec = wallNs / 1e9;
        double pktsPerSec = totalPackets / wallSec;
        String detail = "chunks=" + chunks.size() + ",packets=" + totalPackets + ",bytes=" + totalBytes + "," + digest + ",wireMB=" + String.format(Locale.ROOT, "%.1f", totalBytes / (1024.0 * 1024.0));
        return new BenchMetrics(0, 0, 0, pktsPerSec, wallSec, cpuNs / 1e9, allocBytes / (1024.0 * 1024.0), gc1.count - gc0.count, gc1.timeMs - gc0.timeMs, detail);
    }

    private static BenchMetrics benchBlockTicks(JavaPlugin plugin, long seed) {
        World world = createFlatBenchWorld("rt_block_ticks", seed);
        ServerLevel level = ((CraftWorld) world).getHandle();
        forceLoadRadius(level, 0, 0, 7); // 15x15 = 225 chunks!
        configureDeterministicRules(level, 40); // High randomTickSpeed = 40 hammers ServerLevel.tickChunk

        // Populate random-ticking crops, saplings, grass, leaves across 9x9 chunks + 16 redstone circuits + water cascades
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                int bx = cx << 4;
                int bz = cz << 4;
                for (int lx = 0; lx < 16; lx += 2) {
                    for (int lz = 0; lz < 16; lz += 2) {
                        if (lx == 8 && lz == 8) {
                            world.getBlockAt(bx + lx, 64, bz + lz).setType(Material.WATER, false);
                        } else if ((lx + lz) % 4 == 0) {
                            world.getBlockAt(bx + lx, 64, bz + lz).setType(Material.FARMLAND, false);
                            world.getBlockAt(bx + lx, 65, bz + lz).setType(Material.WHEAT, false);
                        } else {
                            world.getBlockAt(bx + lx, 65, bz + lz).setType(Material.OAK_LEAVES, false);
                        }
                    }
                }
            }
        }
        // Build 16 active redstone repeater loops + lamps at y=72
        for (int c = 0; c < 16; c++) {
            int ox = -64 + (c % 4) * 32;
            int oz = -64 + (c / 4) * 32;
            buildRedstoneClock(world, ox, 72, oz);
        }
        // Trigger 12 water cascades at y=80
        for (int w = 0; w < 12; w++) {
            int wx = -48 + (w % 4) * 28;
            int wz = -48 + (w / 4) * 28;
            world.getBlockAt(wx, 80, wz).setType(Material.WATER, true);
        }

        // Warmup 20 ticks
        for (int t = 0; t < 20; t++) {
            level.tick(() -> true);
        }

        System.gc();
        try { Thread.sleep(100); } catch (InterruptedException ignored) {}

        int ticks = 150;
        long[] tickNs = new long[ticks];
        GcSnapshot gc0 = GcSnapshot.capture();
        long cpu0 = totalCpuNanos();
        long alloc0 = totalAllocatedBytes();
        long tStart = System.nanoTime();
        for (int t = 0; t < ticks; t++) {
            long t0 = System.nanoTime();
            level.tick(() -> true);
            tickNs[t] = System.nanoTime() - t0;
        }
        long wallNs = System.nanoTime() - tStart;
        long cpuNs = totalCpuNanos() - cpu0;
        long allocBytes = totalAllocatedBytes() - alloc0;
        GcSnapshot gc1 = GcSnapshot.capture();

        return BenchMetrics.fromTicks(tickNs, wallNs, cpuNs, allocBytes, gc1.count - gc0.count, gc1.timeMs - gc0.timeMs, "chunks=225,rts=40,clocks=16");
    }

    // ---- Parity Verification Helpers ----

    private static String verifyPathFinderParity(World world, ServerLevel level) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        ByteBuffer buf = ByteBuffer.allocate(16);
        // Natural spawn finalization randomizes age, equipment and follow range.
        // Use the default adult dimensions and search budget on both servers.
        Mob mob = new net.minecraft.world.entity.monster.zombie.Zombie(level);
        Random rng = new Random(0x9A7AF1AD1234L);

        int pathsFound = 0;
        for (int i = 0; i < 80; i++) {
            int sx = -32 + rng.nextInt(65);
            int sz = -32 + rng.nextInt(65);
            int gx = -32 + rng.nextInt(65);
            int gz = -32 + rng.nextInt(65);
            int sy = world.getHighestBlockYAt(sx, sz) + 1;
            int gy = world.getHighestBlockYAt(gx, gz) + 1;
            mob.setPos(sx + 0.5, sy, sz + 0.5);
            // Direct placement never runs a physics tick. GroundPathNavigation
            // otherwise rejects every request before the pathfinder runs.
            mob.setOnGround(true);
            net.minecraft.world.level.pathfinder.Path path = mob.getNavigation().createPath(new BlockPos(gx, gy, gz), 1);
            if (path != null) {
                pathsFound++;
                buf.clear();
                buf.putInt(path.getNodeCount());
                buf.putInt(path.canReach() ? 1 : 0);
                md.update(buf.array(), 0, 8);
                for (int n = 0; n < path.getNodeCount(); n++) {
                    Node node = path.getNode(n);
                    buf.clear();
                    buf.putInt(node.x);
                    buf.putInt(node.y);
                    buf.putInt(node.z);
                    md.update(buf.array(), 0, 12);
                }
            } else {
                md.update((byte) 0xFF);
            }
        }
        if (pathsFound != 80) throw new AssertionError("Expected 80 maze paths, found " + pathsFound);
        return HexFormat.of().formatHex(md.digest()) + " (found=" + pathsFound + "/80)";
    }

    private static String verifyBlockCollisionsParity(ServerLevel level) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        ByteBuffer buf = ByteBuffer.allocate(32);
        Random rng = new Random(0xB10CC011L);
        long totalShapes = 0;
        for (int i = 0; i < 600; i++) {
            double x = -40.0 + rng.nextDouble() * 80.0;
            double y = 63.0 + rng.nextDouble() * 6.0;
            double z = -40.0 + rng.nextDouble() * 80.0;
            double w = 0.3 + rng.nextDouble() * 0.9;
            double h = 0.5 + rng.nextDouble() * 1.6;
            AABB box = new AABB(x - w, y, z - w, x + w, y + h, z + w);
            int count = 0;
            for (VoxelShape shape : level.getBlockCollisions(null, box)) {
                AABB b = shape.bounds();
                buf.clear();
                buf.putDouble(b.minX);
                buf.putDouble(b.minY);
                buf.putDouble(b.minZ);
                buf.putDouble(b.maxX);
                md.update(buf.array(), 0, 32);
                buf.clear();
                buf.putDouble(b.maxY);
                buf.putDouble(b.maxZ);
                md.update(buf.array(), 0, 16);
                count++;
                totalShapes++;
            }
            buf.clear();
            buf.putInt(count);
            md.update(buf.array(), 0, 4);
        }
        return HexFormat.of().formatHex(md.digest()) + " (shapes=" + totalShapes + ")";
    }

    private static String verifyEntityQueryParity(World world, ServerLevel level) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        ByteBuffer buf = ByteBuffer.allocate(16);
        Random rng = new Random(0xE17171E5L);
        List<org.bukkit.entity.Entity> spawned = new ArrayList<>(120);
        for (int i = 0; i < 120; i++) {
            double x = -30.0 + rng.nextDouble() * 60.0;
            double z = -30.0 + rng.nextDouble() * 60.0;
            int y = world.getHighestBlockYAt((int) Math.floor(x), (int) Math.floor(z)) + 1;
            org.bukkit.entity.Entity e = world.spawnEntity(new Location(world, x, y, z), (i % 2 == 0) ? EntityType.COW : EntityType.ARMOR_STAND);
            if (e instanceof LivingEntity le) {
                le.setAI(false);
                le.setGravity(false);
            }
            spawned.add(e);
        }
        long totalFound = 0;
        for (int q = 0; q < 400; q++) {
            double x = -32.0 + rng.nextDouble() * 64.0;
            double z = -32.0 + rng.nextDouble() * 64.0;
            double r = 1.0 + rng.nextDouble() * 12.0;
            AABB box = new AABB(x - r, 63.0, z - r, x + r, 72.0, z + r);
            List<Entity> found = level.getEntities((Entity) null, box);
            // Sort deterministically by position so section iteration order never causes spurious diffs
            found.sort((a, b) -> {
                int c = Double.compare(a.getX(), b.getX());
                if (c != 0) return c;
                c = Double.compare(a.getY(), b.getY());
                if (c != 0) return c;
                return Double.compare(a.getZ(), b.getZ());
            });
            buf.clear();
            buf.putInt(found.size());
            md.update(buf.array(), 0, 4);
            for (Entity e : found) {
                buf.clear();
                buf.putInt((int) Math.round(e.getX() * 100.0));
                buf.putInt((int) Math.round(e.getZ() * 100.0));
                md.update(buf.array(), 0, 8);
                totalFound++;
            }
        }
        for (org.bukkit.entity.Entity e : spawned) e.remove();
        return HexFormat.of().formatHex(md.digest()) + " (hits=" + totalFound + ")";
    }

    // A FULL chunk can still be waiting for its entity data. Scheduled block and
    // fluid ticks skip such chunks, so never start the fixture in a partial view.
    private static void awaitTickingArea(ServerLevel level, int radius) {
        long start = System.nanoTime();
        // EntityStorage deserializes on the server executor, not the chunk queue.
        level.getServer().managedBlock(() -> {
            level.entityManager.processPendingLoads();
            for (int z = -radius; z <= radius; z++) {
                for (int x = -radius; x <= radius; x++) {
                    if (!level.isPositionTickingWithEntitiesLoaded(ChunkPos.pack(x, z))) {
                        if (System.nanoTime() - start > 15_000_000_000L) {
                            throw new IllegalStateException("Runtime chunk not ticking at " + x + "," + z);
                        }
                        return false;
                    }
                }
            }
            return true;
        });
    }

    private static String verifyRedstoneAndFluidParity(World world, ServerLevel level) throws Exception {
        for (int c = 0; c < 8; c++) {
            int ox = -48 + (c % 4) * 24;
            int oz = -48 + (c / 4) * 24;
            buildRedstoneClock(world, ox, 75, oz);
        }
        for (int w = 0; w < 6; w++) {
            int wx = -40 + (w % 3) * 24;
            int wz = 24 + (w / 3) * 20;
            world.getBlockAt(wx, 75, wz).setType(Material.STONE, false);
            world.getBlockAt(wx, 76, wz).setType(Material.WATER, true);
        }
        // Manual ticks run back-to-back. Let light from this tick propagate before
        // the next wave of fluid and redstone edits, including the neighbor ring.
        ChunkBenchPlugin.awaitRegionLight(level, 0, 0, 5);
        for (int t = 0; t < 80; t++) {
            level.tick(() -> true);
            ChunkBenchPlugin.awaitRegionLight(level, 0, 0, 5);
        }
        // Equal hashes are insufficient if neither world processed scheduled fluid ticks.
        for (int w = 0; w < 6; w++) {
            int wx = -40 + (w % 3) * 24;
            int wz = 24 + (w / 3) * 20;
            if (world.getBlockAt(wx + 1, 75, wz).getType() != Material.WATER) {
                throw new AssertionError("Water cascade did not flow at " + wx + "," + wz);
            }
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        ByteBuffer buf = ByteBuffer.allocate(4);
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = 64; y <= 78; y++) {
            for (int z = -52; z <= 52; z++) {
                for (int x = -52; x <= 52; x++) {
                    int id = Block.getId(level.getBlockState(mpos.set(x, y, z)));
                    buf.clear();
                    buf.putInt(id);
                    md.update(buf.array(), 0, 4);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static byte[] sectionPayload(ClientboundLevelChunkPacketData packet) {
        var input = packet.getReadBuffer();
        try {
            byte[] payload = new byte[input.readableBytes()];
            input.readBytes(payload);
            return payload;
        } finally {
            input.release();
        }
    }

    // Exercise growth beyond a normal terrain packet and reuse after shrinkage. Only
    // the disposable parity world is used, on the server thread with no intervening ticks.
    private static void verifyPacketBuffers(ServerLevel level, LevelChunk chunk) {
        var sections = chunk.getSections();
        var saved = sections.clone();
        var packets = new ArrayList<ClientboundLevelChunkPacketData>();
        var expected = new ArrayList<byte[]>();
        try {
            for (int entries : new int[]{1, 2, 16, 17, 32, 33, 128, 256, 257, 4096, 1, 17}) {
                var section = new net.minecraft.world.level.chunk.LevelChunkSection(level.palettedContainerFactory());
                for (int i = 0; i < 4096; i++) {
                    section.setBlockState(i & 15, i >> 8, i >> 4 & 15, Block.stateById(i % entries));
                }
                Arrays.fill(sections, section);
                int length = sections.length * section.getSerializedSize();
                if (entries == 4096 && length <= 131072) throw new AssertionError("Missing dense section case");
                var reference = new net.minecraft.network.FriendlyByteBuf(Unpooled.buffer(length, length));
                try {
                    for (var part : sections) part.write(reference);
                    if (reference.readableBytes() != length) throw new AssertionError("Section length mismatch");
                    byte[] bytes = new byte[length];
                    reference.readBytes(bytes);
                    expected.add(bytes);
                } finally {
                    reference.release();
                }
                packets.add(new ClientboundLevelChunkPacketData(chunk));
                for (int i = 0; i < packets.size(); i++) {
                    if (!Arrays.equals(expected.get(i), sectionPayload(packets.get(i))))
                        throw new AssertionError("Section payload overwritten at " + entries + " entries");
                }
            }
        } finally {
            System.arraycopy(saved, 0, sections, 0, sections.length);
        }
    }

    private static String verifyPacketParity(ServerLevel level, int cx0, int cz0, int radius) throws Exception {
        ServerChunkCache chunkSource = level.getChunkSource();
        net.minecraft.server.level.ThreadedLevelLightEngine lightEngine = chunkSource.getLightEngine();
        ChunkBenchPlugin.awaitRegionLight(level, cx0, cz0, radius);

        MessageDigest mdChunk = MessageDigest.getInstance("SHA-256");
        MessageDigest mdLight = MessageDigest.getInstance("SHA-256");
        ByteBuf rawBuf = Unpooled.buffer(131072);
        RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());
        ByteBuffer intBuf = ByteBuffer.allocate(8);
        var biomeRegistry = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
        var palettedFactory = level.palettedContainerFactory();
        for (int cx = cx0 - radius; cx <= cx0 + radius; cx++) {
            for (int cz = cz0 - radius; cz <= cz0 + radius; cz++) {
                LevelChunk lc = chunkSource.getChunkNow(cx, cz);
                if (lc == null) throw new IllegalStateException("Missing chunk " + cx + "," + cz);
                rawBuf.clear();
                ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(lc, lightEngine, null, null);
                ClientboundLevelChunkPacketData decoded = ChunkBenchPlugin.roundTripChunkData(regBuf, ChunkBenchPlugin.chunkDataOf(pkt), cx, cz);
                // Hash canonical heightmaps (EnumMap order)
                for (var entry : decoded.getHeightmaps().entrySet()) {
                    intBuf.clear();
                    intBuf.putInt(entry.getKey().ordinal());
                    mdChunk.update(intBuf.array(), 0, 4);
                    for (long v : entry.getValue()) {
                        intBuf.clear();
                        intBuf.putLong(v);
                        mdChunk.update(intBuf.array(), 0, 8);
                    }
                }
                // Decode every section from the wire buffer (verifies exact wire framing + every block/biome regardless of palette slot ordering)
                net.minecraft.network.FriendlyByteBuf secBuf = decoded.getReadBuffer();
                int numSections = lc.getSections().length;
                for (int s = 0; s < numSections; s++) {
                    net.minecraft.world.level.chunk.LevelChunkSection tmpSec = new net.minecraft.world.level.chunk.LevelChunkSection(palettedFactory);
                    tmpSec.read(secBuf);
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                intBuf.clear();
                                intBuf.putInt(Block.getId(tmpSec.getBlockState(x, y, z)));
                                mdChunk.update(intBuf.array(), 0, 4);
                            }
                        }
                    }
                    for (int by = 0; by < 4; by++) {
                        for (int bz = 0; bz < 4; bz++) {
                            for (int bx = 0; bx < 4; bx++) {
                                intBuf.clear();
                                intBuf.putInt(biomeRegistry.getId(ChunkBenchPlugin.getSectionBiomeAtQuart(tmpSec, bx, by, bz).value()));
                                mdChunk.update(intBuf.array(), 0, 4);
                            }
                        }
                    }
                }
                if (secBuf.readableBytes() != 0) {
                    throw new IllegalStateException("Trailing chunk section bytes: " + secBuf.readableBytes());
                }
                ChunkBenchPlugin.forEachBlockEntityTagCompat(decoded, cx, cz, (bp, type, tag) -> {
                    intBuf.clear();
                    intBuf.putLong(bp.asLong());
                    mdChunk.update(intBuf.array(), 0, 8);
                    if (tag != null) {
                        mdChunk.update(tag.toString().getBytes(StandardCharsets.UTF_8));
                    }
                });

                rawBuf.clear();
                ChunkBenchPlugin.encodeLightData(regBuf, ChunkBenchPlugin.lightDataOf(pkt));
                byte[] lightBytes = new byte[rawBuf.readableBytes()];
                rawBuf.readBytes(lightBytes);
                mdLight.update(lightBytes);
            }
        }
        rawBuf.release();
        return "chunk=" + HexFormat.of().formatHex(mdChunk.digest()) + " light=" + HexFormat.of().formatHex(mdLight.digest());
    }

    // ---- Shared World & Arena Builders ----

    private static World createFlatBenchWorld(String name, long seed) {
        World w = new WorldCreator(name)
                .seed(seed)
                .type(WorldType.FLAT)
                .generatorSettings("""
                        {"biome":"minecraft:plains","layers":[
                          {"block":"minecraft:bedrock","height":1},
                          {"block":"minecraft:dirt","height":2},
                          {"block":"minecraft:grass_block","height":1}]}
                        """)
                .generator(new DeterministicFlatGenerator())
                .createWorld();
        if (w == null) throw new IllegalStateException("Failed creating runtime bench world " + name);
        return w;
    }

    private static void configureDeterministicRules(ServerLevel level, int randomTickSpeed) {
        var rules = level.getGameRules();
        rules.set(GameRules.ADVANCE_TIME, false, level);
        rules.set(GameRules.ADVANCE_WEATHER, false, level);
        rules.set(GameRules.SPAWN_MOBS, false, level);
        rules.set(GameRules.RANDOM_TICK_SPEED, randomTickSpeed, level);
    }

    private static void forceLoadRadius(ServerLevel level, int cx0, int cz0, int radius) {
        ServerChunkCache chunkSource = level.getChunkSource();
        CompletableFuture<?> f = chunkSource.addTicketAndLoadWithRadius(TicketType.FORCED, new ChunkPos(cx0, cz0), radius);
        while (!f.isDone()) {
            if (!chunkSource.pollTask()) Thread.onSpinWait();
        }
        f.join();
        while (chunkSource.pollTask()) {}
    }

    private static void buildMazeArena(World world, int ox, int oz, int halfSize) {
        for (int x = ox - halfSize; x <= ox + halfSize; x++) {
            for (int z = oz - halfSize; z <= oz + halfSize; z++) {
                boolean border = (x == ox - halfSize || x == ox + halfSize || z == oz - halfSize || z == oz + halfSize);
                if (border) {
                    for (int y = 65; y <= 68; y++) {
                        world.getBlockAt(x, y, z).setType(Material.STONE_BRICKS, false);
                    }
                    continue;
                }
                int mx = Math.floorMod(x, 8);
                int mz = Math.floorMod(z, 8);
                // Periodic obstacle walls with gaps, slabs, stairs, water pools, and villager workstations
                if (mx == 0 && mz >= 2 && mz <= 6) {
                    world.getBlockAt(x, 65, z).setType(Material.COBBLESTONE, false);
                    world.getBlockAt(x, 66, z).setType(Material.COBBLESTONE, false);
                } else if (mz == 0 && mx >= 2 && mx <= 5) {
                    world.getBlockAt(x, 65, z).setType(mx == 3 ? Material.STONE_SLAB : Material.OAK_STAIRS, false);
                } else if (mx == 4 && mz == 4) {
                    int kind = Math.floorMod((x >> 3) * 7 + (z >> 3) * 13, 5);
                    if (kind == 0) world.getBlockAt(x, 65, z).setType(Material.COMPOSTER, false);
                    else if (kind == 1) world.getBlockAt(x, 65, z).setType(Material.LECTERN, false);
                    else if (kind == 2) world.getBlockAt(x, 64, z).setType(Material.WATER, false);
                    else if (kind == 3) world.getBlockAt(x, 65, z).setType(Material.OAK_FENCE, false);
                }
            }
        }
    }

    private static void buildRedstoneClock(World world, int ox, int y, int oz) {
        // 4x4 stone platform + 4-repeater ring clock driving a redstone lamp + dust line
        for (int dx = 0; dx < 8; dx++) {
            for (int dz = 0; dz < 4; dz++) {
                world.getBlockAt(ox + dx, y - 1, oz + dz).setType(Material.STONE, false);
            }
        }
        world.getBlockAt(ox + 0, y, oz + 0).setType(Material.REDSTONE_WIRE, false);
        world.getBlockAt(ox + 2, y, oz + 0).setType(Material.REDSTONE_WIRE, false);
        world.getBlockAt(ox + 2, y, oz + 2).setType(Material.REDSTONE_WIRE, false);
        world.getBlockAt(ox + 0, y, oz + 2).setType(Material.REDSTONE_WIRE, false);

        setRepeater(world, ox + 1, y, oz + 0, BlockFace.WEST, 2);
        setRepeater(world, ox + 2, y, oz + 1, BlockFace.NORTH, 2);
        setRepeater(world, ox + 1, y, oz + 2, BlockFace.EAST, 2);
        setRepeater(world, ox + 0, y, oz + 1, BlockFace.SOUTH, 2);

        for (int dx = 3; dx <= 6; dx++) {
            world.getBlockAt(ox + dx, y, oz + 0).setType(Material.REDSTONE_WIRE, false);
        }
        world.getBlockAt(ox + 7, y, oz + 0).setType(Material.REDSTONE_LAMP, false);

        // Pulse clock once with a redstone torch then remove it
        world.getBlockAt(ox + 0, y, oz + 3).setType(Material.REDSTONE_TORCH, true);
        world.getBlockAt(ox + 0, y, oz + 3).setType(Material.AIR, true);
    }

    private static void setRepeater(World world, int x, int y, int z, BlockFace facing, int delay) {
        org.bukkit.block.Block b = world.getBlockAt(x, y, z);
        b.setType(Material.REPEATER, false);
        Repeater rep = (Repeater) b.getBlockData();
        rep.setFacing(facing);
        rep.setDelay(delay);
        b.setBlockData(rep, false);
    }

    private static void keepAllActive(List<Entity> entities) {
        for (int i = 0, n = entities.size(); i < n; i++) {
            Entity e = entities.get(i);
            e.activatedTick = Long.MAX_VALUE;
        }
    }

    private static final class DeterministicFlatGenerator extends ChunkGenerator {
        @Override
        public void generateNoise(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    chunkData.setBlock(x, 60, z, Material.BEDROCK);
                    for (int y = 61; y <= 63; y++) {
                        chunkData.setBlock(x, y, z, Material.DIRT);
                    }
                    chunkData.setBlock(x, 64, z, Material.GRASS_BLOCK);
                }
            }
        }
    }

    private record BenchMetrics(double meanMspt, double p95Mspt, double maxMspt, double opsPerSec,
                                double wallSec, double cpuSec, double allocMb, long gcCount, long gcMs, String detail) {
        static BenchMetrics fromTicks(long[] tickNs, long wallNs, long cpuNs, long allocBytes, long gcCount, long gcMs, String detail) {
            long[] sorted = tickNs.clone();
            Arrays.sort(sorted);
            long sum = 0;
            for (long v : sorted) sum += v;
            double mean = (sum / (double) sorted.length) / 1e6;
            double p95 = sorted[(int) Math.min(sorted.length - 1, Math.floor(sorted.length * 0.95))] / 1e6;
            double max = sorted[sorted.length - 1] / 1e6;
            return new BenchMetrics(mean, p95, max, 1000.0 / Math.max(0.0001, mean),
                    wallNs / 1e9, cpuNs / 1e9, allocBytes / (1024.0 * 1024.0), gcCount, gcMs, detail);
        }
    }

    private static void appendMetrics(StringBuilder sb, String name, BenchMetrics m) {
        sb.append("  \"").append(name).append("\": {\n")
          .append(String.format(Locale.ROOT, "    \"mean_mspt\": %.4f,\n", m.meanMspt))
          .append(String.format(Locale.ROOT, "    \"p95_mspt\": %.4f,\n", m.p95Mspt))
          .append(String.format(Locale.ROOT, "    \"max_mspt\": %.4f,\n", m.maxMspt))
          .append(String.format(Locale.ROOT, "    \"ops_per_sec\": %.2f,\n", m.opsPerSec))
          .append(String.format(Locale.ROOT, "    \"wall_sec\": %.4f,\n", m.wallSec))
          .append(String.format(Locale.ROOT, "    \"cpu_sec\": %.4f,\n", m.cpuSec))
          .append(String.format(Locale.ROOT, "    \"alloc_mb\": %.2f,\n", m.allocMb))
          .append(String.format(Locale.ROOT, "    \"gc_count\": %d,\n", m.gcCount))
          .append(String.format(Locale.ROOT, "    \"gc_ms\": %d,\n", m.gcMs))
          .append("    \"detail\": \"").append(m.detail).append("\"\n")
          .append("  }");
    }

    private static long totalCpuNanos() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean.isThreadCpuTimeSupported()) {
            if (!bean.isThreadCpuTimeEnabled()) bean.setThreadCpuTimeEnabled(true);
            long sum = 0;
            for (long id : bean.getAllThreadIds()) {
                long t = bean.getThreadCpuTime(id);
                if (t > 0) sum += t;
            }
            return sum;
        }
        return 0L;
    }

    private static long totalAllocatedBytes() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sunBean && sunBean.isThreadAllocatedMemorySupported()) {
            long[] ids = bean.getAllThreadIds();
            long[] bytes = sunBean.getThreadAllocatedBytes(ids);
            long sum = 0;
            for (long b : bytes) if (b > 0) sum += b;
            return sum;
        }
        return 0L;
    }

    private record GcSnapshot(long count, long timeMs) {
        static GcSnapshot capture() {
            long count = 0, time = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long c = gc.getCollectionCount();
                long t = gc.getCollectionTime();
                if (c > 0) count += c;
                if (t > 0) time += t;
            }
            return new GcSnapshot(count, time);
        }
    }
}
