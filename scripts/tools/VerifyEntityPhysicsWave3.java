package dev.pillowmc.test;

import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedStoneOreBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.bukkit.entity.Boat;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Shulker;
import org.bukkit.entity.Zombie;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Stock-vs-PillowMC differential parity verifier for Milestone 19 entity physics & fluid breakthroughs:
 *  - B1: O(1) hard-collidable entity index & zero-lambda entity section queries
 *  - B2: Static BlockState collision shapes, lazy EntityCollisionContext, X-span air-skip
 *  - B3: O(1) no-op block fast-skip in checkInsideBlocks (with multi-step flushing) & stepOn
 *  - B4: Section-cached EntityFluidInteraction, primitive CurrentAccumulator & FlowingFluid.computeFlow
 *  - B5: Dual-slot Entity.Movement, applyEffectsFromBlocksForLastMovements, speed/jump factor dedup
 */
public final class VerifyEntityPhysicsWave3 extends JavaPlugin {
    private MessageDigest digest;
    private World world;
    private ServerLevel nmsLevel;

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

    private void hashDouble(double d) {
        hashLong(Double.doubleToRawLongBits(d == 0.0D ? 0.0D : d));
    }

    private void hashVec3(Vec3 v) {
        hashDouble(v.x);
        hashDouble(v.y);
        hashDouble(v.z);
    }

    private void hashShapes(List<VoxelShape> shapes) {
        hashInt(shapes.size());
        for (VoxelShape s : shapes) {
            AABB b = s.bounds();
            hashDouble(b.minX);
            hashDouble(b.minY);
            hashDouble(b.minZ);
            hashDouble(b.maxX);
            hashDouble(b.maxY);
            hashDouble(b.maxZ);
        }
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

    // Every spawn passes randomizeData=false: a random chicken jockey would add an entity to the results.
    private void testHardCollidableIndex() {
        int bx = 100, by = 64, bz = 100;
        clearArea(bx - 4, by, bz - 4, bx + 56, by + 6, bz + 8);
        fillFloor(bx - 4, by - 1, bz - 4, bx + 56, bz + 8, Material.STONE);

        // Phase 1: 0 hard-collidable entities, 12 normal mobs
        Zombie[] zombies = new Zombie[12];
        for (int i = 0; i < zombies.length; i++) {
            zombies[i] = (Zombie) world.spawnEntity(new Location(world, bx + 0.5 + (i % 4) * 0.6, by, bz + 0.5 + (i / 4) * 0.6), EntityType.ZOMBIE, false);
            zombies[i].setAdult();
            zombies[i].setAI(false);
            zombies[i].setSilent(true);
            zombies[i].setCanPickupItems(false);
            zombies[i].getEquipment().clear();
        }
        Entity z0 = ((CraftEntity) zombies[0]).getHandle();
        AABB queryBox = new AABB(bx - 2, by - 1, bz - 2, bx + 6, by + 3, bz + 6);
        List<VoxelShape> none1 = nmsLevel.getEntityCollisions(z0, queryBox);
        List<VoxelShape> none2 = nmsLevel.getEntityCollisions(null, queryBox);
        if (!none1.isEmpty() || !none2.isEmpty()) {
            throw new AssertionError("Expected 0 hard colliders with only zombies, got " + none1.size() + "/" + none2.size());
        }
        hashShapes(none1);
        hashShapes(none2);
        // Pushable query still finds all nearby zombies
        hashInt(nmsLevel.getPushableEntities(z0, queryBox).size());

        // Phase 2: Spawn Boat + Shulker -> hard colliders must be detected!
        Boat boat = (Boat) world.spawnEntity(new Location(world, bx + 2.5, by, bz + 1.5), EntityType.OAK_BOAT, false);
        Shulker shulker = (Shulker) world.spawnEntity(new Location(world, bx + 4.5, by, bz + 1.5), EntityType.SHULKER, false);
        shulker.setAI(false);

        List<VoxelShape> withHard = nmsLevel.getEntityCollisions(z0, queryBox);
        List<VoxelShape> withHardNull = nmsLevel.getEntityCollisions(null, queryBox);
        if (withHard.size() != 2 || withHardNull.size() != 2) {
            throw new AssertionError("Expected 2 hard colliders (boat+shulker), got " + withHard.size() + "/" + withHardNull.size());
        }
        hashShapes(withHard);
        hashShapes(withHardNull);

        // Zombie moving into the boat should be stopped by the boat
        z0.setPos(bx + 0.8, by, bz + 1.5);
        z0.move(MoverType.SELF, new Vec3(2.5, 0.0, 0.0));
        hashVec3(z0.position());

        // Minecart overrides canCollideWith -> must collide with pushable mobs & other minecarts too, not only hard colliders!
        Pig pushablePig = (Pig) world.spawnEntity(new Location(world, bx + 1.5, by, bz + 2.5), EntityType.PIG, false);
        pushablePig.setAdult();
        Minecart cart = (Minecart) world.spawnEntity(new Location(world, bx + 1.0, by, bz + 1.0), EntityType.MINECART, false);
        Entity nmsCart = ((CraftEntity) cart).getHandle();
        List<VoxelShape> cartColliders = nmsLevel.getEntityCollisions(nmsCart, queryBox);
        if (cartColliders.size() < 14) {
            throw new AssertionError("Minecart must detect boat, shulker, pig and zombies, got " + cartColliders.size());
        }
        hashShapes(cartColliders);
        pushablePig.remove();

        // Move boat to another chunk section (+48 X) and verify section index updates cleanly
        boat.teleport(new Location(world, bx + 48.5, by, bz + 1.5));
        List<VoxelShape> afterMoveOld = nmsLevel.getEntityCollisions(z0, queryBox);
        List<VoxelShape> afterMoveNew = nmsLevel.getEntityCollisions(z0, new AABB(bx + 46, by - 1, bz - 1, bx + 51, by + 3, bz + 4));
        if (afterMoveOld.size() != 1 || afterMoveNew.size() != 1) {
            throw new AssertionError("Section move mismatch: old=" + afterMoveOld.size() + " new=" + afterMoveNew.size());
        }
        hashShapes(afterMoveOld);
        hashShapes(afterMoveNew);

        // Remove boat & shulker -> count must return to 0!
        boat.remove();
        shulker.remove();
        cart.remove();
        List<VoxelShape> afterRemove = nmsLevel.getEntityCollisions(z0, queryBox);
        if (!afterRemove.isEmpty()) {
            throw new AssertionError("Expected 0 hard colliders after removal, got " + afterRemove.size());
        }
        hashShapes(afterRemove);
        for (Zombie z : zombies) {
            z.remove();
        }
    }

    private void testBlockCollisionsAndContext() {
        // Test across chunk boundaries including an all-air middle chunk (X-span air-skip!)
        int bx = 192, by = 64, bz = 192;
        clearArea(bx - 2, by, bz - 2, bx + 40, by + 6, bz + 12);
        fillFloor(bx - 2, by - 1, bz - 2, bx + 40, bz + 12, Material.STONE);

        // Pure static & custom-shape blocks
        world.getBlockAt(bx + 1, by, bz + 1).setType(Material.OAK_SLAB, false);
        world.getBlockAt(bx + 2, by, bz + 1).setType(Material.OAK_FENCE, false);
        world.getBlockAt(bx + 3, by, bz + 1).setType(Material.COBBLESTONE_WALL, false);
        world.getBlockAt(bx + 4, by, bz + 1).setType(Material.SOUL_SAND, false);
        world.getBlockAt(bx + 5, by, bz + 1).setType(Material.HONEY_BLOCK, false);
        world.getBlockAt(bx + 6, by, bz + 1).setType(Material.SNOW, false);
        world.getBlockAt(bx + 7, by, bz + 1).setType(Material.MUD, false);
        // Context-dependent blocks: scaffolding, powder snow, water, lava
        world.getBlockAt(bx + 1, by, bz + 4).setType(Material.SCAFFOLDING, false);
        world.getBlockAt(bx + 3, by, bz + 4).setType(Material.POWDER_SNOW, false);
        world.getBlockAt(bx + 5, by, bz + 4).setType(Material.WATER, false);
        world.getBlockAt(bx + 7, by, bz + 4).setType(Material.LAVA, false);
        // Dynamic shape block: bamboo
        world.getBlockAt(bx + 9, by, bz + 4).setType(Material.BAMBOO, false);

        // Wide X-span across 3 chunks: left block at bx+1, middle chunk (bx+16..bx+31) completely air at y=by+2, right block at bx+34
        world.getBlockAt(bx + 1, by + 2, bz + 8).setType(Material.STONE, false);
        world.getBlockAt(bx + 34, by + 2, bz + 8).setType(Material.OAK_FENCE, false);

        Zombie z = (Zombie) world.spawnEntity(new Location(world, bx + 1.5, by + 1.0, bz + 4.5), EntityType.ZOMBIE, false);
        z.setAdult();
        z.setAI(false);
        z.setSilent(true);
        z.setCanPickupItems(false);
        z.getEquipment().clear();
        Entity nmsZ = ((CraftEntity) z).getHandle();

        // 1. Scaffolding: standing above (not descending) -> solid; descending -> pass through!
        nmsZ.setPos(bx + 1.5, by + 1.0, bz + 4.5);
        nmsZ.setShiftKeyDown(false);
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.0, -0.5, 0.0), nmsZ.getBoundingBox(), nmsLevel, List.of()));
        nmsZ.setShiftKeyDown(true);
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.0, -0.5, 0.0), nmsZ.getBoundingBox(), nmsLevel, List.of()));
        nmsZ.setShiftKeyDown(false);

        // 2. Powder snow: bare feet falls through; leather boots stands on top (unless descending)!
        nmsZ.setPos(bx + 3.5, by + 1.0, bz + 4.5);
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.0, -0.5, 0.0), nmsZ.getBoundingBox(), nmsLevel, List.of()));
        ((CraftLivingEntity) z).getHandle().setItemSlot(EquipmentSlot.FEET, new ItemStack(Items.LEATHER_BOOTS));
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.0, -0.5, 0.0), nmsZ.getBoundingBox(), nmsLevel, List.of()));
        nmsZ.setShiftKeyDown(true);
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.0, -0.5, 0.0), nmsZ.getBoundingBox(), nmsLevel, List.of()));
        nmsZ.setShiftKeyDown(false);
        ((CraftLivingEntity) z).getHandle().setItemSlot(EquipmentSlot.FEET, ItemStack.EMPTY);

        // 3. LiquidBlock with alwaysCollideWithFluids = false vs true
        AABB waterProbe = new AABB(bx + 5.2, by + 0.1, bz + 4.2, bx + 5.8, by + 0.9, bz + 4.8);
        hashBool(nmsLevel.noBlockCollision(nmsZ, waterProbe, false));
        hashBool(nmsLevel.noBlockCollision(nmsZ, waterProbe, true));
        hashBool(nmsLevel.noBlockCollision(null, waterProbe, false));
        hashBool(nmsLevel.noBlockCollision(null, waterProbe, true));

        // 4. Static & dynamic blocks collision + findSupportingBlock + suffocation
        for (int dx = 1; dx <= 7; dx++) {
            nmsZ.setPos(bx + dx + 0.5, by + 1.0, bz + 1.5);
            hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.0, -1.2, 0.0), nmsZ.getBoundingBox(), nmsLevel, List.of()));
            Optional<BlockPos> sup = nmsLevel.findSupportingBlock(nmsZ, nmsZ.getBoundingBox().move(0.0, -0.05, 0.0));
            hashBool(sup.isPresent());
            if (sup.isPresent()) {
                hashLong(sup.get().asLong());
            }
            hashBool(nmsLevel.collidesWithSuffocatingBlock(nmsZ, new AABB(bx + dx + 0.2, by + 0.1, bz + 1.2, bx + dx + 0.8, by + 0.8, bz + 1.8)));
        }
        // Bamboo (dynamicShape)
        nmsZ.setPos(bx + 9.5, by, bz + 4.5);
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(0.6, 0.0, 0.6), nmsZ.getBoundingBox(), nmsLevel, List.of()));

        // 5. Step-up onto slab and stone
        nmsZ.setPos(bx + 0.4, by, bz + 1.5);
        nmsZ.setOnGround(true);
        nmsZ.move(MoverType.SELF, new Vec3(0.8, 0.0, 0.0));
        hashVec3(nmsZ.position());

        // 6. Wide X-span air-skip across unloaded/air middle chunk
        AABB wideAir = new AABB(bx + 3.0, by + 2.2, bz + 8.2, bx + 32.0, by + 2.8, bz + 8.8);
        AABB wideHitRight = new AABB(bx + 3.0, by + 2.2, bz + 8.2, bx + 34.6, by + 2.8, bz + 8.8);
        hashBool(nmsLevel.noBlockCollision(nmsZ, wideAir, false));
        hashBool(nmsLevel.noBlockCollision(nmsZ, wideHitRight, false));
        hashVec3(Entity.collideBoundingBox(nmsZ, new Vec3(33.0, 0.0, 0.0),
                new AABB(bx + 2.2, by + 2.2, bz + 8.2, bx + 2.8, by + 2.8, bz + 8.8), nmsLevel, List.of()));

        // 7. Minecart collision context
        Minecart cart = (Minecart) world.spawnEntity(new Location(world, bx + 1.5, by + 1.0, bz + 1.5), EntityType.MINECART, false);
        Entity nmsCart = ((CraftEntity) cart).getHandle();
        hashVec3(Entity.collideBoundingBox(nmsCart, new Vec3(0.0, -1.0, 0.0), nmsCart.getBoundingBox(), nmsLevel, List.of()));

        cart.remove();
        z.remove();
    }

    private void testCheckInsideBlocksAndStepOn() throws Exception {
        int bx = 260, by = 64, bz = 260;
        clearArea(bx - 2, by, bz - 2, bx + 14, by + 5, bz + 10);
        fillFloor(bx - 2, by - 1, bz - 2, bx + 14, bz + 10, Material.STONE);

        // Multi-step movement sequence: FIRE -> SHORT_GRASS (no-op) -> DANDELION (no-op) -> WATER
        world.getBlockAt(bx + 1, by - 1, bz + 1).setType(Material.NETHERRACK, false);
        world.getBlockAt(bx + 1, by, bz + 1).setType(Material.FIRE, false);
        world.getBlockAt(bx + 2, by - 1, bz + 1).setType(Material.GRASS_BLOCK, false);
        world.getBlockAt(bx + 2, by, bz + 1).setType(Material.SHORT_GRASS, false);
        world.getBlockAt(bx + 3, by - 1, bz + 1).setType(Material.GRASS_BLOCK, false);
        world.getBlockAt(bx + 3, by, bz + 1).setType(Material.DANDELION, false);
        world.getBlockAt(bx + 4, by, bz + 1).setType(Material.WATER, false);

        // Separate corridor: FIRE -> SHORT_GRASS -> DANDELION (should stay ignited!)
        world.getBlockAt(bx + 1, by - 1, bz + 4).setType(Material.NETHERRACK, false);
        world.getBlockAt(bx + 1, by, bz + 4).setType(Material.FIRE, false);
        world.getBlockAt(bx + 2, by - 1, bz + 4).setType(Material.GRASS_BLOCK, false);
        world.getBlockAt(bx + 2, by, bz + 4).setType(Material.SHORT_GRASS, false);
        world.getBlockAt(bx + 3, by - 1, bz + 4).setType(Material.GRASS_BLOCK, false);
        world.getBlockAt(bx + 3, by, bz + 4).setType(Material.DANDELION, false);

        Method applyEffects = Entity.class.getDeclaredMethod("applyEffectsFromBlocks");
        applyEffects.setAccessible(true);
        Method applyLast = Entity.class.getDeclaredMethod("applyEffectsFromBlocksForLastMovements");
        applyLast.setAccessible(true);

        // Corridor 1: fire -> no-op grass -> no-op carpet -> water (must ignite then extinguish!)
        Pig pig1 = (Pig) world.spawnEntity(new Location(world, bx + 0.5, by, bz + 1.5), EntityType.PIG, false);
        pig1.setAdult();
        pig1.setAI(false);
        Entity nmsPig1 = ((CraftEntity) pig1).getHandle();
        nmsPig1.move(MoverType.SELF, new Vec3(4.0, 0.0, 0.0));
        applyEffects.invoke(nmsPig1);
        hashBool(nmsPig1.isOnFire());
        hashInt(nmsPig1.getRemainingFireTicks());
        if (nmsPig1.isOnFire()) {
            throw new AssertionError("Pig walking Fire->Grass->Carpet->Water should be extinguished");
        }

        // Corridor 2: fire -> no-op grass -> no-op carpet (must stay on fire!)
        Pig pig2 = (Pig) world.spawnEntity(new Location(world, bx + 0.5, by, bz + 4.5), EntityType.PIG, false);
        pig2.setAdult();
        pig2.setAI(false);
        Entity nmsPig2 = ((CraftEntity) pig2).getHandle();
        nmsPig2.move(MoverType.SELF, new Vec3(3.0, 0.0, 0.0));
        applyEffects.invoke(nmsPig2);
        hashBool(nmsPig2.isOnFire());
        hashInt(nmsPig2.getRemainingFireTicks());
        if (!nmsPig2.isOnFire()) {
            throw new AssertionError("Pig walking Fire->Grass->Carpet should remain ignited");
        }

        // Verify stepOn() on REDSTONE_ORE (sets LIT=true) and MAGMA_BLOCK (damages entity)
        BlockPos orePos = new BlockPos(bx + 8, by - 1, bz + 1);
        nmsLevel.setBlock(orePos, Blocks.REDSTONE_ORE.defaultBlockState(), 2);
        Pig pig3 = (Pig) world.spawnEntity(new Location(world, bx + 8.5, by, bz + 1.5), EntityType.PIG, false);
        pig3.setAdult();
        pig3.setAI(false);
        Entity nmsPig3 = ((CraftEntity) pig3).getHandle();
        nmsPig3.setOnGround(true);
        nmsPig3.move(MoverType.SELF, new Vec3(0.0, -0.05, 0.0));
        applyEffects.invoke(nmsPig3);
        BlockState oreAfter = nmsLevel.getBlockState(orePos);
        boolean lit = oreAfter.getValue(RedStoneOreBlock.LIT);
        hashBool(lit);
        if (!lit) {
            throw new AssertionError("Redstone ore must light up via stepOn()");
        }

        // Magma block stepOn damage
        world.getBlockAt(bx + 10, by - 1, bz + 1).setType(Material.MAGMA_BLOCK, false);
        Pig pig4 = (Pig) world.spawnEntity(new Location(world, bx + 10.5, by, bz + 1.5), EntityType.PIG, false);
        pig4.setAdult();
        pig4.setAI(false);
        Entity nmsPig4 = ((CraftEntity) pig4).getHandle();
        double hpBefore = pig4.getHealth();
        nmsPig4.setOnGround(true);
        nmsPig4.move(MoverType.SELF, new Vec3(0.0, -0.05, 0.0));
        applyEffects.invoke(nmsPig4);
        hashDouble(pig4.getHealth());
        if (!(pig4.getHealth() < hpBefore)) {
            throw new AssertionError("Magma block must damage pig via stepOn()");
        }

        // Dual-slot Movement + applyEffectsFromBlocksForLastMovements() replay safety
        Pig pig5 = (Pig) world.spawnEntity(new Location(world, bx + 0.5, by, bz + 7.5), EntityType.PIG, false);
        pig5.setAdult();
        pig5.setAI(false);
        Entity nmsPig5 = ((CraftEntity) pig5).getHandle();
        world.getBlockAt(bx + 2, by, bz + 7).setType(Material.COBWEB, false);
        for (int t = 0; t < 5; t++) {
            nmsPig5.move(MoverType.SELF, new Vec3(0.4, 0.0, 0.0));
            applyEffects.invoke(nmsPig5);
            hashVec3(nmsPig5.position());
            hashVec3(nmsPig5.getDeltaMovement());
        }
        // Multiple movements in one tick (>2 slots) + replay last movements
        nmsPig5.setPos(bx + 0.5, by, bz + 4.5);
        nmsPig5.clearFire();
        nmsPig5.move(MoverType.SELF, new Vec3(0.5, 0.0, 0.0));
        nmsPig5.move(MoverType.SELF, new Vec3(0.5, 0.0, 0.0));
        nmsPig5.move(MoverType.SELF, new Vec3(0.5, 0.0, 0.0));
        applyEffects.invoke(nmsPig5);
        boolean fire1 = nmsPig5.isOnFire();
        nmsPig5.clearFire();
        // Record a new movement without finalizing yet -> finalMovementsThisTick must still hold the fire walk!
        nmsPig5.move(MoverType.SELF, new Vec3(0.1, 0.0, 0.0));
        applyLast.invoke(nmsPig5);
        boolean fireReplay = nmsPig5.isOnFire();
        hashBool(fire1);
        hashBool(fireReplay);
        if (!fire1 || !fireReplay) {
            throw new AssertionError("Dual-slot Movement corrupted finalMovementsThisTick: fire1=" + fire1 + " replay=" + fireReplay);
        }

        // Speed & jump factor deduplication (Soul Sand, Honey Block, Stone, Water)
        world.getBlockAt(bx + 6, by - 1, bz + 7).setType(Material.SOUL_SAND, false);
        world.getBlockAt(bx + 8, by - 1, bz + 7).setType(Material.HONEY_BLOCK, false);
        world.getBlockAt(bx + 10, by, bz + 7).setType(Material.WATER, false);
        for (double[] coords : new double[][]{{bx + 6.5, by - 0.125, bz + 7.5}, {bx + 8.5, by, bz + 7.5}, {bx + 10.5, by, bz + 7.5}, {bx + 12.5, by, bz + 7.5}}) {
            nmsPig5.setPos(coords[0], coords[1], coords[2]);
            nmsPig5.setDeltaMovement(0.5, 0.0, 0.0);
            nmsPig5.setOnGround(true);
            nmsPig5.move(MoverType.SELF, new Vec3(0.1, -0.05, 0.0));
            hashVec3(nmsPig5.getDeltaMovement());
        }

        pig1.remove();
        pig2.remove();
        pig3.remove();
        pig4.remove();
        pig5.remove();
    }

    private void testFluidInteraction() throws Exception {
        Method updateFluid = Entity.class.getDeclaredMethod("updateFluidInteraction");
        updateFluid.setAccessible(true);
        int bx = 340, by = 64, bz = 340;
        clearArea(bx - 2, by - 2, bz - 2, bx + 14, by + 6, bz + 10);
        fillFloor(bx - 2, by - 1, bz - 2, bx + 14, bz + 10, Material.STONE);

        // Build walled flowing water channel with explicit flowing levels 7..2 flowing East
        for (int x = bx; x <= bx + 9; x++) {
            world.getBlockAt(x, by, bz).setType(Material.STONE, false);
            world.getBlockAt(x, by, bz + 2).setType(Material.STONE, false);
        }
        world.getBlockAt(bx, by, bz + 1).setType(Material.STONE, false);
        nmsLevel.setBlock(new BlockPos(bx + 1, by, bz + 1), fluidSourceCompat(Fluids.WATER, false).createLegacyBlock(), 2);
        for (int dx = 2; dx <= 7; dx++) {
            int lvl = 9 - dx; // 7, 6, 5, 4, 3, 2
            nmsLevel.setBlock(new BlockPos(bx + dx, by, bz + 1), fluidFlowingCompat(Fluids.WATER, lvl, false).createLegacyBlock(), 2);
        }

        // Build waterfall against solid wall at (bx+2, by..by+3, bz+5) with explicit falling water (FALLING=true)
        for (int dy = 0; dy <= 3; dy++) {
            world.getBlockAt(bx + 2, by + dy, bz + 4).setType(Material.STONE, false);
        }
        nmsLevel.setBlock(new BlockPos(bx + 2, by + 3, bz + 5), fluidSourceCompat(Fluids.WATER, false).createLegacyBlock(), 2);
        for (int dy = 0; dy <= 2; dy++) {
            nmsLevel.setBlock(new BlockPos(bx + 2, by + dy, bz + 5), fluidFlowingCompat(Fluids.WATER, 8, true).createLegacyBlock(), 2);
        }

        // Build lava pool at (bx+6..8, by, bz+5..7)
        for (int x = bx + 6; x <= bx + 8; x++) {
            for (int z = bz + 5; z <= bz + 7; z++) {
                world.getBlockAt(x, by, z).setType(Material.LAVA, false);
            }
        }

        Pig waterPig = (Pig) world.spawnEntity(new Location(world, bx + 3.5, by, bz + 1.5), EntityType.PIG, false);
        waterPig.setAdult();
        waterPig.setAI(false);
        Entity nmsWaterPig = ((CraftEntity) waterPig).getHandle();

        Zombie fallZombie = (Zombie) world.spawnEntity(new Location(world, bx + 2.5, by + 0.5, bz + 5.5), EntityType.ZOMBIE, false);
        fallZombie.setAdult();
        fallZombie.setAI(false);
        fallZombie.setCanPickupItems(false);
        fallZombie.getEquipment().clear();
        Entity nmsFallZombie = ((CraftEntity) fallZombie).getHandle();

        Pig lavaPig = (Pig) world.spawnEntity(new Location(world, bx + 7.5, by, bz + 6.5), EntityType.PIG, false);
        lavaPig.setAdult();
        lavaPig.setAI(false);
        Entity nmsLavaPig = ((CraftEntity) lavaPig).getHandle();

        Entity[] entities = {nmsWaterPig, nmsFallZombie, nmsLavaPig};
        for (int t = 0; t < 10; t++) {
            for (Entity e : entities) {
                updateFluid.invoke(e);
                hashBool(e.isInWater());
                hashBool(e.isInLava());
                hashDouble(e.getFluidHeight(FluidTags.WATER));
                hashDouble(e.getFluidHeight(FluidTags.LAVA));
                hashBool(e.isEyeInFluid(FluidTags.WATER));
                hashVec3(e.getDeltaMovement());
                hashLong(e.lastLavaContact == null ? 0L : e.lastLavaContact.asLong());
                e.move(MoverType.SELF, e.getDeltaMovement());
                hashVec3(e.position());
            }
        }
        if (nmsWaterPig.getX() <= bx + 3.5) {
            throw new AssertionError("Water current did not push pig east: x=" + nmsWaterPig.getX());
        }
        if (nmsLavaPig.lastLavaContact == null) {
            throw new AssertionError("Lava contact position not recorded");
        }

        waterPig.remove();
        fallZombie.remove();
        lavaPig.remove();
    }

    @Override
    public void onEnable() {
        World w = Bukkit.getWorlds().get(0);
        w.setDifficulty(org.bukkit.Difficulty.NORMAL);
        w.setChunkForceLoaded(100 >> 4, 100 >> 4, true);
        w.setChunkForceLoaded(148 >> 4, 100 >> 4, true);
        scheduleWhenReady(0);
    }

    private void scheduleWhenReady(int waitedTicks) {
        World w = Bukkit.getWorlds().get(0);
        ServerLevel level = ((CraftWorld) w).getHandle();
        boolean ready = w.isChunkLoaded(100 >> 4, 100 >> 4)
                && w.isChunkLoaded(148 >> 4, 100 >> 4)
                && level.isPositionEntityTicking(new BlockPos(100, 64, 100))
                && level.isPositionEntityTicking(new BlockPos(148, 64, 100));
        if (!ready && waitedTicks < 200) {
            Bukkit.getScheduler().runTaskLater(this, () -> scheduleWhenReady(waitedTicks + 1), 1L);
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                digest = MessageDigest.getInstance("SHA-256");
                world = Bukkit.getWorlds().get(0);
                world.setDifficulty(org.bukkit.Difficulty.NORMAL);
                nmsLevel = ((CraftWorld) world).getHandle();
                StringBuilder sb = new StringBuilder();
                digest.reset();
                testHardCollidableIndex();
                sb.append("h1=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));
                digest.reset();
                testBlockCollisionsAndContext();
                sb.append(" h2=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));
                digest.reset();
                testCheckInsideBlocksAndStepOn();
                sb.append(" h3=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));
                digest.reset();
                testFluidInteraction();
                sb.append(" h4=").append(HexFormat.of().formatHex(digest.digest()).substring(0, 12));
                String summary = sb.toString();
                digest.reset();
                digest.update(summary.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                getLogger().info("ENTITY_PHYSICS_WAVE3_SECTIONS " + summary);
                getLogger().info("ENTITY_PHYSICS_WAVE3_OK " + HexFormat.of().formatHex(digest.digest()));
            } catch (Throwable t) {
                getLogger().severe("ENTITY_PHYSICS_WAVE3_FAIL " + t);
                t.printStackTrace();
            } finally {
                Bukkit.shutdown();
            }
        }, 2L);
    }

    private static net.minecraft.world.level.material.FluidState fluidSourceCompat(
            net.minecraft.world.level.material.FlowingFluid fluid, boolean falling) throws Exception {
        try {
            return (net.minecraft.world.level.material.FluidState) net.minecraft.world.level.material.FlowingFluid.class
                    .getMethod("getSource", boolean.class).invoke(fluid, falling);
        } catch (NoSuchMethodException e) {
            return (net.minecraft.world.level.material.FluidState) net.minecraft.world.level.material.FlowingFluid.class
                    .getMethod("getSource").invoke(fluid);
        }
    }

    private static net.minecraft.world.level.material.FluidState fluidFlowingCompat(
            net.minecraft.world.level.material.FlowingFluid fluid, int level, boolean falling) throws Exception {
        try {
            return (net.minecraft.world.level.material.FluidState) net.minecraft.world.level.material.FlowingFluid.class
                    .getMethod("getFlowing", int.class, boolean.class).invoke(fluid, level, falling);
        } catch (NoSuchMethodException e) {
            return (net.minecraft.world.level.material.FluidState) net.minecraft.world.level.material.FlowingFluid.class
                    .getMethod("getFlowing", int.class).invoke(fluid, level);
        }
    }
}
