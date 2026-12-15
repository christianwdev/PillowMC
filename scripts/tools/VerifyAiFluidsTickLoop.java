package dev.pillowmc.test;

import com.mojang.datafixers.util.Pair;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.bukkit.craftbukkit.entity.CraftMob;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Stock-vs-PillowMC differential live-server parity verifier for Milestone 20:
 *  - B1: Chunk-section palette hazard mask in WalkNodeEvaluator.checkNeighbourBlocks()
 *  - B2: Compiled 256-bit Brain memory precondition masks in Behavior & GateBehavior + TTL expiry
 *  - B3: Multi-source iterative BFS in FlowingFluid.getSpread() + exact BlockFromToEvent ordering
 *  - B4: Zero-stream PlayerSensor
 *  - B5: O(K) deferred-mutation EntityTickList + Level.tickBlockEntities() bulk compaction + BlockEntityType.isValid
 *  - B6: Concentric Chebyshev-ring early-pruning PoiManager & AcquirePoi with exact tie-breaking
 */
public final class VerifyAiFluidsTickLoop extends JavaPlugin implements Listener {
    private MessageDigest digest;
    private World world;
    private ServerLevel nmsLevel;
    private boolean recordFluidEvents;
    private boolean cancelEastFluidOnce;
    private int fluidEventCount;

    private void hashLong(long v) {
        for (int i = 0; i < 8; i++, v >>>= 8) {
            digest.update((byte) v);
        }
    }

    private void hashInt(int v) {
        hashLong(v);
    }

    private void hashBool(boolean b) {
        digest.update((byte) (b ? 1 : 0));
    }

    private void clearArea(int x0, int y0, int z0, int x1, int y1, int z1) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
            }
        }
    }

    private void fillFloor(int x0, int y, int z0, int x1, int z1, Material mat) {
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                world.getBlockAt(x, y, z).setType(mat, false);
            }
        }
    }

    @EventHandler
    public void onFluidSpread(BlockFromToEvent event) {
        if (!recordFluidEvents) {
            return;
        }
        fluidEventCount++;
        hashInt(event.getBlock().getX());
        hashInt(event.getBlock().getY());
        hashInt(event.getBlock().getZ());
        hashInt(event.getFace().ordinal());
        if (cancelEastFluidOnce && event.getFace() == org.bukkit.block.BlockFace.EAST) {
            cancelEastFluidOnce = false;
            event.setCancelled(true);
        }
    }

    private void testSectionPaletteHazardMask() {
        // Chunk (8, 8) = x:128..143, z:128..143 (hazard-free); Chunk (9, 8) = x:144..159 (hazards on boundary!)
        int x0 = 128, y0 = 64, z0 = 128;
        clearArea(x0, y0, z0, x0 + 31, y0 + 5, z0 + 15);
        fillFloor(x0, y0 - 1, z0, x0 + 31, z0 + 15, Material.STONE);

        // Place hazards right on the chunk border (x = 144) and inside chunk (9, 8)
        world.getBlockAt(144, y0, z0 + 2).setType(Material.CACTUS, false);
        world.getBlockAt(144, y0 - 1, z0 + 5).setType(Material.NETHERRACK, false);
        world.getBlockAt(144, y0, z0 + 5).setType(Material.FIRE, false);
        world.getBlockAt(144, y0, z0 + 8).setType(Material.WATER, false);
        world.getBlockAt(144, y0, z0 + 11).setType(Material.LAVA, false);
        world.getBlockAt(146, y0, z0 + 4).setType(Material.SWEET_BERRY_BUSH, false);
        world.getBlockAt(146, y0 - 1, z0 + 7).setType(Material.GRASS_BLOCK, false);
        world.getBlockAt(146, y0, z0 + 7).setType(Material.WITHER_ROSE, false);

        Pig pig = (Pig) world.spawnEntity(new Location(world, 135.5, y0, z0 + 5.5), EntityType.PIG);
        pig.setAI(false);
        net.minecraft.world.entity.Mob nmsMob = ((CraftMob) pig).getHandle();

        PathNavigationRegion region = new PathNavigationRegion(nmsLevel, new BlockPos(x0, y0 - 2, z0), new BlockPos(x0 + 31, y0 + 5, z0 + 15));
        PathfindingContext ctx = new PathfindingContext(region, nmsMob);
        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

        // Probe interior of hazard-free chunk (129..142), border (143), and hazard chunk (144..148)
        for (int x = 130; x <= 148; x++) {
            for (int z = z0 + 1; z <= z0 + 13; z++) {
                PathType pt = WalkNodeEvaluator.getPathTypeStatic(ctx, probe.set(x, y0, z));
                hashInt(pt.ordinal());
            }
        }
        // Verify border block (143, y0, z0+2) sees CACTUS at (144, y0, z0+2) across chunk boundary!
        if (WalkNodeEvaluator.getPathTypeStatic(ctx, probe.set(143, y0, z0 + 2)) != PathType.DAMAGING_IN_NEIGHBOR) {
            throw new AssertionError("Cross-chunk cactus hazard missed at x=143");
        }
        if (WalkNodeEvaluator.getPathTypeStatic(ctx, probe.set(135, y0, z0 + 5)) != PathType.WALKABLE) {
            throw new AssertionError("Hazard-free interior expected WALKABLE");
        }

        // Now dynamically place FIRE into previously hazard-free chunk (8, 8) -> must invalidate cachedPathHazardState!
        world.getBlockAt(136, y0 - 1, z0 + 5).setType(Material.NETHERRACK, false);
        world.getBlockAt(136, y0, z0 + 5).setType(Material.FIRE, false);
        nmsLevel.getPathTypeCache().invalidate(new BlockPos(136, y0, z0 + 5));
        PathType afterFire = WalkNodeEvaluator.getPathTypeStatic(ctx, probe.set(135, y0, z0 + 5));
        hashInt(afterFire.ordinal());
        if (afterFire != PathType.FIRE_IN_NEIGHBOR) {
            throw new AssertionError("Dynamic fire placement failed to invalidate section hazard cache: " + afterFire);
        }

        // Remove FIRE -> must return to WALKABLE
        world.getBlockAt(136, y0, z0 + 5).setType(Material.AIR, false);
        nmsLevel.getPathTypeCache().invalidate(new BlockPos(136, y0, z0 + 5));
        PathType afterClear = WalkNodeEvaluator.getPathTypeStatic(ctx, probe.set(135, y0, z0 + 5));
        hashInt(afterClear.ordinal());
        if (afterClear != PathType.WALKABLE) {
            throw new AssertionError("Expected WALKABLE after clearing fire: " + afterClear);
        }

        pig.remove();
    }

    private void testBrainMemoryMasks() {
        Pig pig = (Pig) world.spawnEntity(new Location(world, 10.5, 64, 10.5), EntityType.PIG);
        pig.setAI(false);
        LivingEntity nmsPig = ((CraftLivingEntity) pig).getHandle();
        @SuppressWarnings("unchecked")
        Brain<LivingEntity> brain = (Brain<LivingEntity>) nmsPig.getBrain();

        // Build behaviors with immutable Map.of, empty Map.of, and mutable HashMap entryConditions
        int[] starts = new int[4];
        Behavior<LivingEntity> immBehavior = new Behavior<>(Map.of(
                MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, MemoryStatus.VALUE_PRESENT,
                MemoryModuleType.HOME, MemoryStatus.VALUE_ABSENT
        ), 5, 5) {
            @Override
            protected void start(ServerLevel l, LivingEntity e, long t) { starts[0]++; }
        };
        Behavior<LivingEntity> emptyBehavior = new Behavior<>(Map.of(), 1, 1) {
            @Override
            protected void start(ServerLevel l, LivingEntity e, long t) { starts[1]++; }
        };
        Map<MemoryModuleType<?>, MemoryStatus> mutableCond = new HashMap<>();
        mutableCond.put(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, MemoryStatus.VALUE_PRESENT);
        Behavior<LivingEntity> mutBehavior = new Behavior<>(mutableCond, 1, 1) {
            @Override
            protected void start(ServerLevel l, LivingEntity e, long t) { starts[2]++; }
        };
        GateBehavior<LivingEntity> gate = new GateBehavior<>(
                Map.of(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, MemoryStatus.VALUE_PRESENT),
                Set.of(),
                GateBehavior.OrderPolicy.ORDERED,
                GateBehavior.RunningPolicy.TRY_ALL,
                List.of(Pair.of(new Behavior<>(Map.of(), 1, 1) {
                    @Override
                    protected void start(ServerLevel l, LivingEntity e, long t) { starts[3]++; }
                }, 1))
        );

        // Register both memories via addActivity
        brain.addActivity(net.minecraft.world.entity.schedule.Activity.CORE,
                com.google.common.collect.ImmutableList.of(
                        Pair.of(0, immBehavior),
                        Pair.of(1, emptyBehavior),
                        Pair.of(2, mutBehavior),
                        Pair.of(3, gate)
                ),
                Set.of(),
                Set.of());

        long t = nmsLevel.getGameTime();
        // 1. Neither set: only emptyBehavior should start
        hashBool(immBehavior.tryStart(nmsLevel, nmsPig, t));
        hashBool(emptyBehavior.tryStart(nmsLevel, nmsPig, t));
        hashBool(mutBehavior.tryStart(nmsLevel, nmsPig, t));
        hashBool(gate.tryStart(nmsLevel, nmsPig, t));
        emptyBehavior.doStop(nmsLevel, nmsPig, t);

        // 2. Set CANT_REACH_WALK_TARGET_SINCE with TTL=2 -> immBehavior, mutBehavior, gate should ALL start!
        brain.setMemoryWithExpiry(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, 123L, 2L);
        hashBool(immBehavior.tryStart(nmsLevel, nmsPig, t + 1));
        hashBool(mutBehavior.tryStart(nmsLevel, nmsPig, t + 1));
        hashBool(gate.tryStart(nmsLevel, nmsPig, t + 1));
        immBehavior.doStop(nmsLevel, nmsPig, t + 1);
        mutBehavior.doStop(nmsLevel, nmsPig, t + 1);
        gate.doStop(nmsLevel, nmsPig, t + 1);

        // 3. Mutate mutableCond to require HOME present -> mutBehavior must fail while immBehavior still passes!
        mutableCond.put(MemoryModuleType.HOME, MemoryStatus.VALUE_PRESENT);
        hashBool(immBehavior.tryStart(nmsLevel, nmsPig, t + 2));
        hashBool(mutBehavior.tryStart(nmsLevel, nmsPig, t + 2));
        immBehavior.doStop(nmsLevel, nmsPig, t + 2);

        // 4. Tick brain 3 times so TTL=2 expires -> presMask must clear automatically!
        brain.tick(nmsLevel, nmsPig);
        brain.tick(nmsLevel, nmsPig);
        brain.tick(nmsLevel, nmsPig);
        immBehavior.doStop(nmsLevel, nmsPig, t + 5);
        gate.doStop(nmsLevel, nmsPig, t + 5);
        boolean afterExpiry = immBehavior.tryStart(nmsLevel, nmsPig, t + 6);
        hashBool(afterExpiry);
        if (afterExpiry) {
            throw new AssertionError("immBehavior started after expiring memory cleared!");
        }

        // 5. Re-set then clearMemories() -> presMask must clear!
        brain.setMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, 456L);
        brain.clearMemories();
        boolean afterClear = immBehavior.tryStart(nmsLevel, nmsPig, t + 7);
        hashBool(afterClear);
        if (afterClear) {
            throw new AssertionError("immBehavior started after clearMemories()!");
        }
        for (int s : starts) {
            hashInt(s);
        }
        pig.remove();
    }

    private void testFluidSpreadBfs() {
        int bx = 224, by = 66, bz = 224;
        clearArea(bx - 2, by - 3, bz - 2, bx + 42, by + 3, bz + 20);
        fillFloor(bx - 2, by - 1, bz - 2, bx + 42, bz + 20, Material.STONE);
        fillFloor(bx - 2, by - 2, bz - 2, bx + 42, bz + 20, Material.STONE);

        // Arena A (bx+4, bz+4): flat open 4-way spread -> tests exact BlockFromToEvent order
        // Arena B (bx+16, bz+4): hole 3 blocks West around a stone wall at (bx+15, by, bz+4)
        world.getBlockAt(bx + 15, by, bz + 4).setType(Material.STONE, false);
        world.getBlockAt(bx + 13, by - 1, bz + 4).setType(Material.AIR, false);
        // Arena C (bx+28, bz+4): two equidistant holes at dist=2 (North+East & South+West)
        world.getBlockAt(bx + 29, by - 1, bz + 3).setType(Material.AIR, false);
        world.getBlockAt(bx + 27, by - 1, bz + 5).setType(Material.AIR, false);
        // Arena D (bx+16, bz+14): lava with hole 2 blocks South
        world.getBlockAt(bx + 16, by - 1, bz + 16).setType(Material.AIR, false);

        recordFluidEvents = true;
        cancelEastFluidOnce = true;
        fluidEventCount = 0;

        world.getBlockAt(bx + 4, by, bz + 4).setType(Material.WATER, true);
        world.getBlockAt(bx + 16, by, bz + 4).setType(Material.WATER, true);
        world.getBlockAt(bx + 28, by, bz + 4).setType(Material.WATER, true);
        world.getBlockAt(bx + 16, by, bz + 14).setType(Material.LAVA, true);

        long baseTime = nmsLevel.getGameTime();
        for (int t = 1; t <= 40; t++) {
            nmsLevel.getFluidTicks().tick(baseTime + t * 5L, 65536, (pos, fluid) -> {
                BlockState st = nmsLevel.getBlockState(pos);
                st.getFluidState().tick(nmsLevel, pos, st);
            });
        }
        recordFluidEvents = false;
        hashInt(fluidEventCount);
        if (fluidEventCount < 10) {
            throw new AssertionError("Expected >=10 BlockFromToEvents, got " + fluidEventCount);
        }

        // Hash every fluid block state across all 4 arenas
        for (int x = bx; x <= bx + 34; x++) {
            for (int y = by - 1; y <= by; y++) {
                for (int z = bz; z <= bz + 18; z++) {
                    FluidState fs = nmsLevel.getFluidState(new BlockPos(x, y, z));
                    hashInt(fs.isEmpty() ? 0 : (fs.getAmount() | (fs.isSource() ? 16 : 0)));
                }
            }
        }
    }

    private void testEntityTickListAndBlockEntityTicking() {
        // 1. Direct EntityTickList deferred mutation parity
        EntityTickList list = new EntityTickList();
        List<Pig> pigs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Pig p = (Pig) world.spawnEntity(new Location(world, 30 + i, 64, 30), EntityType.PIG);
            p.setAI(false);
            pigs.add(p);
        }
        Entity[] nms = new Entity[12];
        for (int i = 0; i < 12; i++) {
            nms[i] = ((CraftEntity) pigs.get(i)).getHandle();
        }
        for (int i = 0; i < 10; i++) {
            list.add(nms[i]);
        }

        List<Integer> pass1 = new ArrayList<>();
        list.forEach((e) -> {
            pass1.add(indexOf(nms, e));
            if (e == nms[0]) {
                // Remove later entity (must STILL be visited in pass1, while contains() immediately becomes false!)
                list.remove(nms[5]);
                hashBool(list.contains(nms[5]));
                // Add new entity (must NOT be visited in pass1, while contains() immediately becomes true!)
                list.add(nms[10]);
                hashBool(list.contains(nms[10]));
                // Remove & re-add nms[2] -> moves nms[2] to tail in pass2!
                list.remove(nms[2]);
                list.add(nms[2]);
                // Add then remove nms[11] -> absent in pass2!
                list.add(nms[11]);
                list.remove(nms[11]);
                hashBool(list.contains(nms[11]));
                // Nested forEach must throw UnsupportedOperationException
                boolean threw = false;
                try {
                    list.forEach((x) -> {});
                } catch (UnsupportedOperationException ex) {
                    threw = true;
                }
                hashBool(threw);
                if (!threw) {
                    throw new AssertionError("Nested EntityTickList.forEach must throw UnsupportedOperationException");
                }
            }
        });
        for (int idx : pass1) {
            hashInt(idx);
        }
        if (pass1.size() != 10) {
            throw new AssertionError("Pass 1 must visit all 10 initial entities, got " + pass1.size());
        }

        List<Integer> pass2 = new ArrayList<>();
        list.forEach((e) -> pass2.add(indexOf(nms, e)));
        for (int idx : pass2) {
            hashInt(idx);
        }
        // Expected pass2 order: 0, 1, 3, 4, 6, 7, 8, 9, 10, 2 (size 10, nms[5] removed, nms[10] added, nms[2] moved to tail!)
        if (pass2.size() != 10 || pass2.get(pass2.size() - 1) != 2 || pass2.contains(5) || pass2.contains(11)) {
            throw new AssertionError("Unexpected pass2 EntityTickList order: " + pass2);
        }
        for (Pig p : pigs) {
            p.remove();
        }

        // 2. BlockEntityType.isValid fast-path & Level.tickBlockEntities bulk removal compaction
        BlockEntityType<?> hopperType = blockEntityTypeCompat("HOPPER");
        BlockEntityType<?> furnaceType = blockEntityTypeCompat("FURNACE");
        BlockEntityType<?> signType = blockEntityTypeCompat("SIGN");
        hashBool(hopperType.isValid(Blocks.HOPPER.defaultBlockState()));
        hashBool(hopperType.isValid(Blocks.STONE.defaultBlockState()));
        hashBool(furnaceType.isValid(Blocks.FURNACE.defaultBlockState()));
        hashBool(furnaceType.isValid(Blocks.BLAST_FURNACE.defaultBlockState()));
        hashBool(signType.isValid(Blocks.OAK_SIGN.defaultBlockState()));
        hashBool(signType.isValid(Blocks.SPRUCE_SIGN.defaultBlockState()));
        hashBool(signType.isValid(Blocks.STONE.defaultBlockState()));

        int tx = 64, ty = 64, tz = 64;
        for (int i = 0; i < 40; i++) {
            world.getBlockAt(tx + (i % 10), ty, tz + (i / 10)).setType(Material.HOPPER, false);
        }
        nmsLevel.tickBlockEntities();
        // Remove a contiguous run of 25 hoppers, then tick again (exercises bulk subList.clear compaction!)
        for (int i = 5; i < 30; i++) {
            world.getBlockAt(tx + (i % 10), ty, tz + (i / 10)).setType(Material.AIR, false);
        }
        nmsLevel.tickBlockEntities();
        for (int i = 0; i < 40; i++) {
            world.getBlockAt(tx + (i % 10), ty, tz + (i / 10)).setType(Material.AIR, false);
        }
        nmsLevel.tickBlockEntities();
    }

    private static int indexOf(Entity[] arr, Entity target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }

    private void testPoiConcentricRingAndAcquirePoi() {
        // Place blast furnaces (ARMORER POIs) across rings 0, 1, 2 with exact equidistant ties across chunks
        int cx = 408, cy = 64, cz = 408;
        BlockPos center = new BlockPos(cx, cy, cz);
        BlockPos[] poiPositions = new BlockPos[]{
                new BlockPos(cx + 20, cy, cz),      // ring 1 (+20, 0) dist^2 = 400
                new BlockPos(cx - 20, cy, cz),      // ring 1 (-20, 0) dist^2 = 400 (exact tie!)
                new BlockPos(cx, cy, cz + 20),      // ring 1 (0, +20) dist^2 = 400 (exact tie!)
                new BlockPos(cx, cy, cz - 20),      // ring 1 (0, -20) dist^2 = 400 (exact tie!)
                new BlockPos(cx + 3, cy, cz + 4),   // ring 0 dist^2 = 25 (closest!)
                new BlockPos(cx - 3, cy, cz - 4),   // ring 0 dist^2 = 25 (exact tie!)
                new BlockPos(cx + 35, cy, cz + 2),  // ring 2 dist^2 = 1229
                new BlockPos(cx - 35, cy, cz - 2)   // ring 2 dist^2 = 1229
        };
        PoiManager pm = nmsLevel.getPoiManager();
        for (BlockPos p : poiPositions) {
            world.getBlockAt(p.getX(), p.getY(), p.getZ()).setType(Material.BLAST_FURNACE, false);
        }

        // Compare findClosest & findAllClosestFirstWithType (limit 5)
        Optional<BlockPos> closest = pm.findClosest((h) -> h.is(PoiTypes.ARMORER), center, 48, PoiManager.Occupancy.HAS_SPACE);
        hashBool(closest.isPresent());
        if (closest.isPresent()) {
            hashLong(closest.get().asLong());
        }
        List<Pair<Holder<PoiType>, BlockPos>> top5 = pm.findAllClosestFirstWithType(
                (h) -> h.is(PoiTypes.ARMORER), (p) -> true, center, 48, PoiManager.Occupancy.HAS_SPACE).limit(5).toList();
        hashInt(top5.size());
        for (Pair<Holder<PoiType>, BlockPos> pair : top5) {
            hashLong(pair.getSecond().asLong());
        }
        if (top5.size() != 5) {
            throw new AssertionError("Expected 5 armorer POIs, got " + top5.size());
        }

        // Also run a real Villager tick to exercise PlayerSensor (0 players) & AcquirePoi
        Villager v = (Villager) world.spawnEntity(new Location(world, cx + 0.5, cy, cz + 0.5), EntityType.VILLAGER);
        for (int t = 0; t < 25; t++) {
            ((CraftEntity) v).getHandle().tick();
        }
        hashBool(((CraftLivingEntity) v).getHandle().getBrain().hasMemoryValue(MemoryModuleType.NEAREST_PLAYERS));

        v.remove();
        for (BlockPos p : poiPositions) {
            world.getBlockAt(p.getX(), p.getY(), p.getZ()).setType(Material.AIR, false);
        }
    }

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        World w = Bukkit.getWorlds().get(0);
        w.setDifficulty(Difficulty.NORMAL);
        // Force-load fluid and POI test chunks so scheduled fluid ticks and POI sections are active
        for (int cx = 13; cx <= 17; cx++) {
            for (int cz = 13; cz <= 16; cz++) {
                w.setChunkForceLoaded(cx, cz, true);
            }
        }
        for (int cx = 23; cx <= 28; cx++) {
            for (int cz = 23; cz <= 28; cz++) {
                w.setChunkForceLoaded(cx, cz, true);
            }
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                digest = MessageDigest.getInstance("SHA-256");
                world = Bukkit.getWorlds().get(0);
                nmsLevel = ((CraftWorld) world).getHandle();
                StringBuilder sb = new StringBuilder();

                digest.reset();
                testSectionPaletteHazardMask();
                sb.append("b1=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));

                digest.reset();
                testBrainMemoryMasks();
                sb.append(" b2=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));

                digest.reset();
                testFluidSpreadBfs();
                sb.append(" b3=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));

                digest.reset();
                testEntityTickListAndBlockEntityTicking();
                sb.append(" b5=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));

                digest.reset();
                testPoiConcentricRingAndAcquirePoi();
                sb.append(" b6=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));

                String summary = sb.toString();
                digest.reset();
                digest.update(summary.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                getLogger().info("AI_FLUIDS_TICKLOOP_SECTIONS " + summary);
                getLogger().info("AI_FLUIDS_TICKLOOP_OK " + HexFormat.of().formatHex(digest.digest()));
            } catch (Throwable t) {
                getLogger().severe("AI_FLUIDS_TICKLOOP_FAIL " + t);
                t.printStackTrace();
            } finally {
                HandlerList.unregisterAll((Listener) this);
                Bukkit.shutdown();
            }
        }, 2L);
    }

    private static BlockEntityType<?> blockEntityTypeCompat(String name) {
        try {
            try {
                return (BlockEntityType<?>) Class.forName("net.minecraft.world.level.block.entity.BlockEntityTypes").getField(name).get(null);
            } catch (ClassNotFoundException e) {
                return (BlockEntityType<?>) BlockEntityType.class.getField(name).get(null);
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
