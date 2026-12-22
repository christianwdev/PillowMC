package dev.pillowmc.test;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.InsideBlockEffectApplier.StepBasedCollector;
import net.minecraft.world.entity.InsideBlockEffectType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.NearestItemSensor;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.entity.ai.sensing.SecondaryPoiSensor;
import net.minecraft.world.entity.ai.sensing.VillagerHostilesSensor;
import net.minecraft.world.entity.ai.util.LandRandomPos;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.pathfinder.PathType;
import org.bukkit.entity.Dolphin;
import org.bukkit.entity.Villager;
import org.bukkit.event.block.BlockFromToEvent;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.AnaloguePowerable;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.bukkit.craftbukkit.entity.CraftPig;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Boat;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Item;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Shulker;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.entity.EntityAirChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Team;

/** Identical plugin for both servers, including listener changes within one tick. */
public final class VerifyGameplay extends JavaPlugin implements Listener {
    private final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private long trace = 1;
    private int physics, redstone, filtered, observed, air;
    private boolean cancel, limit;
    private World world;

    private final StringBuilder recorded = new StringBuilder();
    private void record(int value) {
        trace = trace * 1000003 + value;
        int line = StackWalker.getInstance().walk(frames -> frames.skip(1).findFirst().orElseThrow().getLineNumber());
        recorded.append(line).append(' ').append(value).append('\n');
    }
    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    @Override public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            world = Bukkit.getWorlds().getFirst();
            for (int x = -2; x <= 1; x++) for (int z = -1; z <= 0; z++) world.setChunkForceLoaded(x, z, true);
            waitForForcedChunks(0);
        });
    }

    private void waitForForcedChunks(int waitedTicks) {
        var level = ((CraftWorld) world).getHandle();
        boolean ready = true;
        for (int x = -2; x <= 1 && ready; x++) {
            for (int z = -1; z <= 0 && ready; z++) {
                if (!world.isChunkLoaded(x, z) || !level.isPositionEntityTicking(new BlockPos((x << 4) + 8, 64, (z << 4) + 8))) {
                    ready = false;
                }
            }
        }
        if (!ready && waitedTicks < 200) {
            Bukkit.getScheduler().runTaskLater(this, () -> waitForForcedChunks(waitedTicks + 1), 1L);
            return;
        }
        // Fog color follows the time of day, and the servers need different numbers of ticks to get here.
        world.setTime(6000L);
        Bukkit.getScheduler().runTaskLater(this, this::runChecks, 2L);
    }

    @EventHandler(priority = EventPriority.LOWEST) public void physics(BlockPhysicsEvent e) {
        physics++;
        Block b = e.getBlock();
        record(b.getX()); record(b.getY()); record(b.getZ()); record(e.getChangedType().ordinal());
        if (cancel) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true) public void filtered(BlockPhysicsEvent e) { filtered++; }
    @EventHandler(priority = EventPriority.MONITOR) public void observe(BlockPhysicsEvent e) {
        check(e.isCancelled() == cancel, "physics cancellation");
        observed++;
    }

    @EventHandler public void power(BlockRedstoneEvent e) {
        redstone++;
        record(e.getBlock().getX()); record(e.getOldCurrent()); record(e.getNewCurrent());
        if (limit && e.getNewCurrent() > 0) e.setNewCurrent(0);
    }

    @EventHandler public void air(EntityAirChangeEvent e) {
        air++;
        if (e.getAmount() == 201) e.setCancelled(true);
        else e.setAmount(e.getAmount() + 1);
    }

    private int power(int x) {
        return ((AnaloguePowerable) world.getBlockAt(x, 70, -1).getBlockData()).getPower();
    }

    private void pulse(Block input, int count) {
        for (int i = 0; i < count; i++) {
            input.setType(Material.REDSTONE_BLOCK, true);
            int output = power(3);
            if (output != (limit ? 0 : 4)) throw new AssertionError("wire output " + output);
            input.setType(Material.AIR, true);
            check(power(3) == 0, "wire stuck");
        }
    }

    private void collision(Pig a, Pig b) {
        var first = ((CraftPig) a).getHandle();
        var second = ((CraftPig) b).getHandle();
        var level = first.level();
        check(first.isPushable() && second.isPushable(), "inactive collision fixture");
        var team = Bukkit.getScoreboardManager().getMainScoreboard().registerNewTeam("probe");
        team.addEntry(b.getUniqueId().toString());
        for (int n = 0; n < 128; n++) {
            a.setCollidable((n & 1) == 0);
            b.setCollidable((n & 2) == 0);
            a.getCollidableExemptions().clear();
            b.getCollidableExemptions().clear();
            if ((n & 4) != 0) a.getCollidableExemptions().add(b.getUniqueId());
            if ((n & 8) != 0) b.getCollidableExemptions().add(a.getUniqueId());
            if ((n & 16) != 0) team.addEntry(a.getUniqueId().toString());
            else team.removeEntry(a.getUniqueId().toString());
            team.setOption(Team.Option.COLLISION_RULE, Team.OptionStatus.values()[n >> 5]);
            boolean expected = EntitySelector.pushableBy(first).test(second);
            var found = level.getPushableEntities(first, first.getBoundingBox());
            check(expected == found.contains(second) && !found.contains(first), "pushability " + n);
            record(found.size()); record(first.canCollideWithBukkit(second) ? 1 : 0);
        }
        team.unregister();
        a.setCollidable(true); b.setCollidable(true);
        a.getCollidableExemptions().clear(); b.getCollidableExemptions().clear();
        check(level.getPushableEntities(first, first.getBoundingBox()).equals(List.of(second)), "reset");
    }

    private void dynamicListeners(Block input) {
        int[] calls = new int[2];
        Listener once = new Listener() {
            @EventHandler public void physics(BlockPhysicsEvent event) {
                ++calls[1];
                HandlerList.unregisterAll(this);
            }
        };
        Listener install = new Listener() {
            @EventHandler public void redstone(BlockRedstoneEvent event) {
                ++calls[0];
                HandlerList.unregisterAll(this);
                Bukkit.getPluginManager().registerEvents(once, VerifyGameplay.this);
            }
        };
        Bukkit.getPluginManager().registerEvents(install, this);
        pulse(input, 1);
        check(calls[0] == 1 && calls[1] == 1, "mid-update registration");
        check(BlockPhysicsEvent.getHandlerList().getRegisteredListeners().length == 0
                && BlockRedstoneEvent.getHandlerList().getRegisteredListeners().length == 0, "listeners left installed");
    }

    private void checkThread(Pig pig) {
        var result = new java.util.concurrent.CompletableFuture<Throwable>();
        Thread.ofPlatform().start(() -> {
            try {
                pig.setRemainingAir(198);
                result.complete(null);
            } catch (Throwable t) {
                result.complete(t);
            }
        });
        Throwable thrown = result.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        check(thrown instanceof IllegalStateException && thrown.getMessage().contains("EntityAirChangeEvent")
                && pig.getRemainingAir() == 200, "async dispatch " + thrown);
    }

    private void heightmaps() {
        var chunk = ((CraftWorld) world).getHandle().getChunk(0, 0);
        var random = new java.util.Random(391L);
        for (var type : Heightmap.Types.values()) {
            Heightmap map = new Heightmap(chunk, type);
            var values = new net.minecraft.util.SimpleBitStorage(net.minecraft.util.Mth.ceillog2(chunk.getHeight()+1), 256);
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < 256; i++) values.set(i, random.nextInt(chunk.getHeight() / 2));
                long[] input = values.getRaw().clone();
                map.setRawData(chunk, type, input);
                java.util.Arrays.fill(input, -1L);
                for (int i = 0; i < 256; i++) {
                    int x = i & 15, z = i >> 4;
                    check(map.getFirstAvailable(x, z) == values.get(i) + chunk.getMinY(), "height load " + type);
                    if ((i + round) % 3 == 0) {
                        int y = chunk.getHeight() - 1 - i % 32;
                        check(map.update(x, chunk.getMinY() + y, z, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()),
                                "height change " + type);
                        values.set(i, y + 1);
                    }
                }
                check(java.util.Arrays.equals(values.getRaw(), map.getRawData()), "height pack " + type);
                record(java.util.Arrays.hashCode(map.getRawData()));
            }
        }
    }

    private void recordDouble(double value) {
        long bits = Double.doubleToRawLongBits(value);
        record((int) (bits >>> 32));
        record((int) bits);
    }

    private void blockContacts() {
        var level = ((CraftWorld) world).getHandle();
        Pig pig = world.spawn(new Location(world, -16, 80, 0), Pig.class, p -> p.setAdult());
        var mob = ((CraftPig) pig).getHandle();
        AABB feet = new AABB(-16.4, 79.999999, -0.4, -15.6, 80, 0.4);
        check(level.findSupportingBlock(mob, feet).isEmpty(), "unsupported");
        for (int x = -17; x <= -16; x++) for (int z = -1; z <= 0; z++)
            world.getBlockAt(x, 79, z).setType(Material.STONE, false);
        var tied = level.findSupportingBlock(mob, feet).orElseThrow();
        check(tied.equals(new BlockPos(-16, 79, 0)), "support tie " + tied);
        check(!mob.isInWall(), "clear eye");
        Block eye = world.getBlockAt(-17, 80, -1);
        eye.setType(Material.STONE, false);
        check(mob.isInWall(), "eye across chunk corner");
        mob.noPhysics = true;
        check(!mob.isInWall(), "no physics");
        mob.noPhysics = false;
        eye.setType(Material.AIR, false);
        check(!mob.isInWall(), "removed suffocating block");

        // Exercise both horizontal orders, Y-first sliding, near-touching faces and multi-box shapes.
        var random = new java.util.Random(0xC0111DE);
        Material[] materials = {Material.AIR, Material.STONE, Material.OAK_SLAB, Material.OAK_STAIRS,
                Material.OAK_FENCE, Material.COBBLESTONE_WALL, Material.WHITE_CARPET, Material.GLASS};
        double[] offsets = {-0.5, -1e-6, -1e-8, 0, 1e-8, 1e-6, 0.5};
        for (int i = 0; i < 512; i++) {
            world.getBlockAt(-17 + i % 2, 80 + i % 3, -1 + i / 2 % 2)
                    .setType(materials[random.nextInt(materials.length)], false);
            double x = -16 + offsets[i % 7], z = offsets[i / 7 % 7], y = 80 + offsets[i / 49 % 7];
            mob.setPos(x, y, z);
            record(mob.isInWall() ? 1 : 0);
            AABB box = mob.getBoundingBox();
            var pos = level.findSupportingBlock(mob, box).orElse(null);
            record(pos == null ? 0 : pos.hashCode());
            var hits = new BlockCollisions<BlockPos>(level, mob, box, false, (p, shape) -> {
                check(!shape.isEmpty(), "empty contact");
                recordDouble(shape.bounds().minX);
                return p.immutable();
            });
            while (hits.hasNext()) record(hits.next().hashCode());
            record(level.collidesWithSuffocatingBlock(mob, box) ? 1 : 0);
            Vec3 step = new Vec3(offsets[random.nextInt(7)], offsets[random.nextInt(7)], offsets[random.nextInt(7)]);
            Vec3 result = Entity.collideBoundingBox(mob, step, box, level, List.of());
            recordDouble(result.x); recordDouble(result.y); recordDouble(result.z);
        }
        check(tied.equals(new BlockPos(-16, 79, 0)), "retained mutable support position");
        pig.remove();
    }

    private void blockEffects() {
        Pig pig = world.spawn(new Location(world, 4, -60, 4), Pig.class, p -> p.setAdult());
        var mob = ((CraftPig) pig).getHandle();
        var effects = new StepBasedCollector();
        var freeze = InsideBlockEffectType.FREEZE;
        var clear = InsideBlockEffectType.CLEAR_FREEZE;
        var calls = new StringBuilder();
        effects.advanceStep(0);
        effects.advanceStep(1);
        effects.applyAndClear(mob);
        effects.advanceStep(0);
        effects.runAfter(clear, e -> calls.append('C').append(e.getTicksFrozen()));
        effects.apply(clear);
        effects.runBefore(freeze, e -> calls.append('A').append(e.getTicksFrozen()));
        effects.runBefore(freeze, e -> calls.append('B'));
        effects.apply(freeze);
        effects.advanceStep(0);
        effects.apply(freeze);
        effects.runAfter(freeze, e -> calls.append('F').append(e.getTicksFrozen()));
        effects.advanceStep(1);
        effects.apply(freeze);
        effects.advanceStep(2);
        effects.apply(freeze);
        effects.runAfter(clear, e -> calls.append('D').append(e.getTicksFrozen()));
        check(calls.isEmpty(), "premature effect");
        effects.applyAndClear(mob);
        check(calls.toString().equals("A0BF1C0D2"), "effect order or duplicate " + calls);
        effects.applyAndClear(mob);
        effects.runBefore(clear, e -> {
            calls.append('E');
            effects.runAfter(freeze, next -> calls.append('N'));
        });
        effects.applyAndClear(mob);
        check(calls.toString().endsWith("D2E"), "reentrant effect timing");
        effects.applyAndClear(mob);
        effects.runAfter(freeze, e -> pig.remove());
        effects.runAfter(freeze, e -> calls.append('X'));
        effects.applyAndClear(mob);
        check(!mob.isAlive() && calls.toString().equals("A0BF1C0D2EN"), "reuse or removal " + calls);
        record(calls.toString().hashCode());
    }

    private void entityPhysicsParity() {
        var level = ((CraftWorld) world).getHandle();
        Difficulty prevDiff = world.getDifficulty();
        world.setDifficulty(Difficulty.NORMAL);
        world.setStorm(false);

        // 1. EntityEquipment direct array + conservative bitmask + shrunk-to-zero parity
        EntityEquipment eq = new EntityEquipment();
        check(eq.isEmpty(), "new equipment empty");
        ItemStack stick = new ItemStack(Items.STICK, 3);
        check(eq.set(EquipmentSlot.MAINHAND, stick).isEmpty(), "prev empty");
        check(!eq.isEmpty() && eq.get(EquipmentSlot.MAINHAND) == stick, "set/get identity");
        EntityEquipment copy = new EntityEquipment();
        copy.setAll(eq);
        check(!copy.isEmpty() && copy.get(EquipmentSlot.MAINHAND) == stick, "setAll parity");
        stick.setCount(0);
        check(eq.isEmpty(), "shrunk stack reports empty");
        copy.clear();
        check(copy.isEmpty(), "cleared equipment empty");

        // 2. LivingEntity equipment changes, EnchantmentHelper, Allay, potion effects, frost, onPos/isInWall
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(dx, 63, 14 + dz).setType(Material.STONE, false);
                world.getBlockAt(dx, 64, 14 + dz).setType(Material.AIR, false);
                world.getBlockAt(dx, 65, 14 + dz).setType(Material.AIR, false);
                world.getBlockAt(dx, 68, 14 + dz).setType(Material.STONE, false);
            }
        }
        Zombie z = world.spawn(new Location(world, 0.5, 64.0, 14.5), Zombie.class, mob -> {
            mob.setAdult();
            mob.setAI(false);
            mob.setCanPickupItems(false);
            mob.getEquipment().clear();
        });
        org.bukkit.entity.Allay allay = world.spawn(new Location(world, 1.5, 65.0, 14.5), org.bukkit.entity.Allay.class, mob -> mob.setAI(false));
        LivingEntity nmsZ = ((CraftLivingEntity) z).getHandle();
        var generic = level.damageSources().generic();
        record((int) Math.round(nmsZ.getAttributeValue(Attributes.ARMOR) * 100));
        record((int) Math.round(EnchantmentHelper.getDamageProtection(level, nmsZ, generic) * 100));
        check(!nmsZ.hasEffect(MobEffects.SPEED) && nmsZ.getEffect(MobEffects.SPEED) == null, "empty effects");
        check(nmsZ.getTicksFrozen() == 0, "unfrozen ticks");
        check(!nmsZ.getAttributes().hasModifier(Attributes.MOVEMENT_SPEED, net.minecraft.resources.Identifier.withDefaultNamespace("powder_snow")), "no frost modifier");

        var chest = new org.bukkit.inventory.ItemStack(Material.DIAMOND_CHESTPLATE);
        chest.addUnsafeEnchantment(Enchantment.PROTECTION, 4);
        z.getEquipment().setChestplate(chest);
        z.getEquipment().setItemInMainHand(new org.bukkit.inventory.ItemStack(Material.DIAMOND_SWORD));
        allay.getEquipment().setItemInMainHand(new org.bukkit.inventory.ItemStack(Material.COOKIE));
        nmsZ.detectEquipmentUpdatesPublic();
        ((CraftLivingEntity) allay).getHandle().detectEquipmentUpdatesPublic();
        record((int) Math.round(nmsZ.getAttributeValue(Attributes.ARMOR) * 100));
        record((int) Math.round(nmsZ.getAttributeValue(Attributes.ATTACK_DAMAGE) * 100));
        record((int) Math.round(EnchantmentHelper.getDamageProtection(level, nmsZ, generic) * 100));
        nmsZ.addEffect(new MobEffectInstance(MobEffects.SPEED, 10, 1));
        check(nmsZ.hasEffect(MobEffects.SPEED) && nmsZ.getEffect(MobEffects.SPEED).getAmplifier() == 1, "active effect");
        z.getEquipment().clear();
        allay.getEquipment().clear();
        nmsZ.detectEquipmentUpdatesPublic();
        ((CraftLivingEntity) allay).getHandle().detectEquipmentUpdatesPublic();
        record((int) Math.round(nmsZ.getAttributeValue(Attributes.ARMOR) * 100));
        record((int) Math.round(EnchantmentHelper.getDamageProtection(level, nmsZ, generic) * 100));

        // 3. Entity collisions (Boat + Shulker) & EntityTypeTest cache parity
        Shulker shulker = world.spawn(new Location(world, -14.5, 64.0, 14.5), Shulker.class, s -> s.setAI(false));
        Boat boat = (Boat) world.spawnEntity(new Location(world, -13.5, 64.0, 14.5), EntityType.OAK_BOAT);
        Pig probe = world.spawn(new Location(world, -14.0, 64.0, 14.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        Entity nmsProbe = ((CraftEntity) probe).getHandle();
        AABB colBox = new AABB(-16, 63, 13, -12, 66, 16);
        record(level.getEntityCollisions(nmsProbe, colBox).size());
        record(level.getEntityCollisions(null, colBox).size());
        EntityTypeTest<Entity, net.minecraft.world.entity.animal.pig.Pig> pigTest = EntityTypeTest.forClass(net.minecraft.world.entity.animal.pig.Pig.class);
        EntityTypeTest<Entity, net.minecraft.world.entity.animal.pig.Pig> exactPig = EntityTypeTest.forExactClass(net.minecraft.world.entity.animal.pig.Pig.class);
        check(pigTest.tryCast(nmsProbe) == nmsProbe && exactPig.tryCast(nmsProbe) == nmsProbe, "EntityTypeTest match");
        check(pigTest.tryCast(((CraftEntity) shulker).getHandle()) == null, "EntityTypeTest reject");

        // 4. Entity.isInWall + getOnPos fence vs stone + oldPosition
        world.getBlockAt(-10, 64, 14).setType(Material.STONE, false);
        world.getBlockAt(-10, 65, 14).setType(Material.STONE, false);
        Pig walled = world.spawn(new Location(world, -9.5, 64.0, 14.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        check(((CraftEntity) walled).getHandle().isInWall(), "walled pig isInWall");
        check(!nmsProbe.isInWall(), "open pig !isInWall");
        record(nmsProbe.getBlockPosBelowThatAffectsMyMovement().getY());

        // 5. ItemEntity & ExperienceOrb merge parity (tick 4x synchronously via tick())
        Location dropLoc = new Location(world, -10.5, 65.0, 10.5);
        world.getBlockAt(-11, 64, 10).setType(Material.STONE, false);
        world.getBlockAt(-11, 65, 10).setType(Material.AIR, false);
        Item i1 = world.dropItem(dropLoc, new org.bukkit.inventory.ItemStack(Material.COBBLESTONE, 20));
        Item i2 = world.dropItem(dropLoc, new org.bukkit.inventory.ItemStack(Material.COBBLESTONE, 20));
        Item i3 = world.dropItem(dropLoc, new org.bukkit.inventory.ItemStack(Material.DIAMOND, 5));
        i1.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        i2.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        i3.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        for (int t = 0; t < 4; t++) {
            if (i1.isValid()) ((CraftEntity) i1).getHandle().tick();
            if (i2.isValid()) ((CraftEntity) i2).getHandle().tick();
            if (i3.isValid()) ((CraftEntity) i3).getHandle().tick();
        }
        int cobbleTotal = (i1.isValid() ? i1.getItemStack().getAmount() : 0) + (i2.isValid() ? i2.getItemStack().getAmount() : 0);
        check(cobbleTotal == 40 && i3.isValid() && i3.getItemStack().getAmount() == 5,
                "item merge parity cobble=" + cobbleTotal + " i1=" + i1.isValid() + " i2=" + i2.isValid()
                        + " i3=" + i3.isValid() + " d=" + i3.getItemStack().getAmount()
                        + " ticking=" + level.isPositionEntityTicking(new BlockPos(-11, 65, 10)));
        record(cobbleTotal);

        ExperienceOrb o1 = world.spawn(dropLoc, ExperienceOrb.class, o -> o.setExperience(10));
        ExperienceOrb o2 = world.spawn(dropLoc, ExperienceOrb.class, o -> o.setExperience(10));
        ((CraftEntity) o1).getHandle().tick();
        ((CraftEntity) o2).getHandle().tick();
        int xpTotal = (o1.isValid() ? o1.getExperience() : 0) + (o2.isValid() ? o2.getExperience() : 0);
        check(xpTotal == 20, "xp orb merge parity");
        record(xpTotal);

        z.remove(); allay.remove(); shulker.remove(); boat.remove(); probe.remove(); walled.remove();
        i1.remove(); i2.remove(); i3.remove(); o1.remove(); o2.remove();
        world.setDifficulty(prevDiff);
    }

    private void mobAiAndFluidParity() {
        var level = ((CraftWorld) world).getHandle();
        Difficulty prevDiff = world.getDifficulty();
        world.setDifficulty(Difficulty.NORMAL);

        // 1. Villager SecondaryPoiSensor (non-farmer empty fast path vs farmer farmland scan)
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                world.getBlockAt(10 + dx, 63, -10 + dz).setType(Material.STONE, false);
                world.getBlockAt(10 + dx, 64, -10 + dz).setType(Material.AIR, false);
                world.getBlockAt(10 + dx, 65, -10 + dz).setType(Material.AIR, false);
            }
        }
        world.getBlockAt(12, 63, -10).setType(Material.FARMLAND, false);
        world.getBlockAt(8, 63, -11).setType(Material.FARMLAND, false);
        Villager librarian = world.spawn(new Location(world, 10.5, 64.0, -10.5), Villager.class, v -> {
            v.setAdult();
            v.setAI(false);
            v.setProfession(Villager.Profession.LIBRARIAN);
        });
        Villager farmer = world.spawn(new Location(world, 10.5, 64.0, -10.5), Villager.class, v -> {
            v.setAdult();
            v.setAI(false);
            v.setProfession(Villager.Profession.FARMER);
        });
        var nmsLib = (net.minecraft.world.entity.npc.villager.Villager) ((CraftEntity) librarian).getHandle();
        var nmsFarm = (net.minecraft.world.entity.npc.villager.Villager) ((CraftEntity) farmer).getHandle();
        var secSensorLib = new SecondaryPoiSensor();
        var secSensorFarm = new SecondaryPoiSensor();
        for (int t = 0; t < 45; t++) {
            secSensorLib.tick(level, nmsLib);
            secSensorFarm.tick(level, nmsFarm);
        }
        check(nmsLib.getBrain().getMemory(MemoryModuleType.SECONDARY_JOB_SITE).isEmpty(), "librarian secondaryPoi");
        var farmSites = nmsFarm.getBrain().getMemory(MemoryModuleType.SECONDARY_JOB_SITE).orElse(List.of());
        check(farmSites.size() == 2, "farmer secondaryPoi count=" + farmSites.size());
        for (var gp : farmSites) {
            record(gp.pos().getX()); record(gp.pos().getY()); record(gp.pos().getZ());
        }

        // 2. NearestLivingEntitySensor, NearestVisibleLivingEntities, VillagerHostilesSensor, NearestItemSensor
        Zombie hostile = world.spawn(new Location(world, 14.5, 64.0, -10.5), Zombie.class, z -> {
            z.setAdult(); z.setAI(false); z.setCanPickupItems(false); z.getEquipment().clear();
        });
        Item bread = world.dropItem(new Location(world, 12.5, 64.2, -10.5), new org.bukkit.inventory.ItemStack(Material.BREAD, 2));
        bread.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        var livingSensor = new NearestLivingEntitySensor<LivingEntity>();
        var hostileSensor = new VillagerHostilesSensor();
        var itemSensor = new NearestItemSensor();
        for (int t = 0; t < 21; t++) {
            livingSensor.tick(level, nmsFarm);
            hostileSensor.tick(level, nmsFarm);
            itemSensor.tick(level, nmsFarm);
        }
        var vis = nmsFarm.getBrain().getMemory(MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES).orElse(NearestVisibleLivingEntities.empty());
        int nearbyCount;
        try {
            try {
                nearbyCount = ((List<?>) NearestVisibleLivingEntities.class.getMethod("nearbyEntities").invoke(vis)).size();
            } catch (NoSuchMethodException ignored) {
                var f = NearestVisibleLivingEntities.class.getDeclaredField("nearbyEntities");
                f.setAccessible(true);
                nearbyCount = ((List<?>) f.get(vis)).size();
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        record(nearbyCount);
        check(nmsFarm.getBrain().getMemory(MemoryModuleType.NEAREST_HOSTILE).isPresent(), "hostile detected");
        check(nmsFarm.getBrain().getMemory(MemoryModuleType.NEAREST_VISIBLE_WANTED_ITEM).isPresent(), "wanted bread detected");

        // 3. LookControl, SmoothSwimmingLookControl, MoveControl, Mob.pathfindingMalus, LandRandomPos, BehaviorUtils
        Dolphin dolphin = world.spawn(new Location(world, 10.5, 65.0, -14.5), Dolphin.class, d -> { d.setAdult(); d.setAI(false); });
        Mob nmsDolphin = (Mob) ((CraftEntity) dolphin).getHandle();
        nmsFarm.getLookControl().setLookAt(14.5, 65.5, -10.5);
        nmsDolphin.getLookControl().setLookAt(14.5, 65.5, -10.5);
        nmsFarm.getMoveControl().setWantedPosition(12.5, 64.0, -10.5, 0.5D);
        for (int t = 0; t < 5; t++) {
            nmsFarm.getLookControl().tick();
            nmsDolphin.getLookControl().tick();
            nmsFarm.getMoveControl().tick();
        }
        record(Float.floatToIntBits(nmsFarm.yHeadRot));
        record(Float.floatToIntBits(nmsFarm.getXRot()));
        record(Float.floatToIntBits(nmsDolphin.yHeadRot));
        record(Float.floatToIntBits(nmsDolphin.getXRot()));

        nmsFarm.setPathfindingMalus(PathType.WATER, 4.5F);
        check(nmsFarm.getPathfindingMalus(PathType.WATER) == 4.5F, "malus set/get");
        check(nmsFarm.getPathfindingMalus(PathType.WALKABLE) == PathType.WALKABLE.getMalus(), "malus default");

        // Seeded LandRandomPos exact parity
        var pig = world.spawn(new Location(world, 10.5, 64.0, -10.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        PathfinderMob nmsPig = (PathfinderMob) ((CraftEntity) pig).getHandle();
        nmsPig.getRandom().setSeed(0xCAFEBABEL);
        for (int i = 0; i < 8; i++) {
            Vec3 p = LandRandomPos.getPos(nmsPig, 6, 3);
            if (p != null) {
                record((int) Math.floor(p.x)); record((int) Math.floor(p.y)); record((int) Math.floor(p.z));
            } else {
                record(-9999);
            }
            Vec3 away = LandRandomPos.getPosAway(nmsPig, 6, 3, new Vec3(14.5, 64.0, -10.5));
            if (away != null) {
                record((int) Math.floor(away.x)); record((int) Math.floor(away.y)); record((int) Math.floor(away.z));
            } else {
                record(-8888);
            }
        }
        SectionPos closest = BehaviorUtils.findSectionClosestToVillage(level, SectionPos.of(new BlockPos(10, 64, -10)), 2);
        record(closest.x()); record(closest.y()); record(closest.z());

        // 4. FlowingFluid DFS branch-and-bound + SpreadContext + OCCLUSION_CACHE + BlockFromToEvent order
        int fx = -20, fy = 70, fz = -10;
        for (int dx = -6; dx <= 6; dx++) {
            for (int dz = -6; dz <= 6; dz++) {
                world.getBlockAt(fx + dx, fy - 2, fz + dz).setType(Material.STONE, false);
                world.getBlockAt(fx + dx, fy - 1, fz + dz).setType(Material.STONE, false);
                world.getBlockAt(fx + dx, fy, fz + dz).setType(Material.AIR, false);
                world.getBlockAt(fx + dx, fy + 1, fz + dz).setType(Material.AIR, false);
            }
        }
        // Carve two holes at different distances (dist 2 east, dist 3 west) + an oak stair wall
        world.getBlockAt(fx + 2, fy - 1, fz).setType(Material.AIR, false);
        world.getBlockAt(fx - 3, fy - 1, fz).setType(Material.AIR, false);
        world.getBlockAt(fx, fy, fz + 1).setType(Material.OAK_STAIRS, false);
        List<String> flowEvents = new java.util.ArrayList<>();
        Listener flowListener = new Listener() {
            @EventHandler public void onFromTo(BlockFromToEvent e) {
                flowEvents.add(e.getBlock().getX() + "," + e.getBlock().getY() + "," + e.getBlock().getZ() + "->" + e.getFace().name());
            }
        };
        Bukkit.getPluginManager().registerEvents(flowListener, this);
        try {
            BlockPos src = new BlockPos(fx, fy, fz);
            world.getBlockAt(fx, fy, fz).setType(Material.WATER, false);
            var st = level.getBlockState(src);
            Fluids.WATER.tick(level, src, st, st.getFluidState());
            // Also tick the newly spread east block
            BlockPos east = src.east();
            var eastSt = level.getBlockState(east);
            if (!eastSt.getFluidState().isEmpty()) {
                eastSt.getFluidState().tick(level, east, eastSt);
            }
            // Test getFlow vector on flowing water
            Vec3 flowVec = eastSt.getFluidState().getFlow(level, east);
            record((int) Math.round(flowVec.x * 1000));
            record((int) Math.round(flowVec.y * 1000));
            record((int) Math.round(flowVec.z * 1000));
            check(!flowEvents.isEmpty(), "expected BlockFromToEvent");
            for (String ev : flowEvents) record(ev.hashCode());
        } finally {
            HandlerList.unregisterAll(flowListener);
        }

        librarian.remove(); farmer.remove(); hostile.remove(); bread.remove(); dolphin.remove(); pig.remove();
        world.setDifficulty(prevDiff);
    }

    private void ticksRedstoneExplosionsParity() {
        var level = ((CraftWorld) world).getHandle();

        // 1. ServerExplosion parity: without listener, with block-filtering listener, with cancel listener
        int ex = -24, ey = 72, ez = 10;
        for (int pass = 0; pass < 3; pass++) {
            for (int dx = -4; dx <= 4; dx++) {
                for (int dy = -2; dy <= 3; dy++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        Material m = Material.AIR;
                        if (dy == -2) m = Material.OBSIDIAN;
                        else if (dy == -1) m = Material.STONE;
                        else if (Math.abs(dx) == 2 && dy >= 0 && dy <= 1 && Math.abs(dz) <= 2) {
                            m = ((dx + dz) & 1) == 0 ? Material.DIRT : Material.GLASS;
                        } else if (dx == 0 && dy == 0 && dz == 2) {
                            m = Material.WATER;
                        }
                        world.getBlockAt(ex + dx, ey + dy, ez + dz).setType(m, false);
                    }
                }
            }
            var tnt = world.spawn(new Location(world, ex + 0.5, ey + 0.5, ez + 0.5), org.bukkit.entity.TNTPrimed.class);
            var nmsTnt = ((CraftEntity) tnt).getHandle();
            int[] explodeEvents = new int[1];
            final int currentPass = pass;
            Listener expListener = new Listener() {
                @EventHandler public void onExplode(EntityExplodeEvent e) {
                    explodeEvents[0]++;
                    record(e.blockList().size());
                    if (currentPass == 1) {
                        e.blockList().removeIf(b -> b.getType() == Material.GLASS);
                    } else if (currentPass == 2) {
                        e.setCancelled(true);
                    }
                }
            };
            if (pass > 0) Bukkit.getPluginManager().registerEvents(expListener, this);
            try {
                level.getRandom().setSeed(0xE010D3L + pass);
                var explosion = new net.minecraft.world.level.ServerExplosion(
                        level, nmsTnt, null, null, new Vec3(ex + 0.5, ey + 0.5, ez + 0.5),
                        3.5F, false, net.minecraft.world.level.Explosion.BlockInteraction.DESTROY_WITH_DECAY);
                explosion.explode();
            } finally {
                if (pass > 0) HandlerList.unregisterAll(expListener);
                tnt.remove();
            }
            int remaining = 0;
            for (int dx = -4; dx <= 4; dx++) {
                for (int dy = -1; dy <= 2; dy++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        Material m = world.getBlockAt(ex + dx, ey + dy, ez + dz).getType();
                        if (m != Material.AIR) remaining++;
                        record(m.ordinal());
                    }
                }
            }
            if (pass == 0) check(remaining < 90, "explosion destroyed blocks");
            if (pass == 1) check(explodeEvents[0] == 1, "explosion filter listener fired");
            if (pass == 2) check(explodeEvents[0] == 1 && remaining > 90, "explosion cancel preserved blocks");
            // Remove dropped items from explosion
            for (var ent : world.getNearbyEntities(new Location(world, ex, ey, ez), 8, 8, 8)) {
                if (ent instanceof Item) ent.remove();
            }
        }

        // 2. Redstone: Comparator (chest + subtract), RedstoneTorch burnout, Piston, Repeater/Observer
        int rx = 4, ry = 70, rz = 4;
        for (int dx = -2; dx <= 8; dx++) {
            for (int dz = -2; dz <= 4; dz++) {
                world.getBlockAt(rx + dx, ry - 1, rz + dz).setType(Material.STONE, false);
                world.getBlockAt(rx + dx, ry, rz + dz).setType(Material.AIR, false);
                world.getBlockAt(rx + dx, ry + 1, rz + dz).setType(Material.AIR, false);
            }
        }
        Block chestBlk = world.getBlockAt(rx, ry, rz);
        chestBlk.setType(Material.CHEST, false);
        ((org.bukkit.block.Chest) chestBlk.getState()).getBlockInventory().setItem(0, new org.bukkit.inventory.ItemStack(Material.STONE, 64));
        Block compBlk = world.getBlockAt(rx + 1, ry, rz);
        compBlk.setType(Material.COMPARATOR, false);
        var compData = (org.bukkit.block.data.type.Comparator) compBlk.getBlockData();
        compData.setFacing(org.bukkit.block.BlockFace.WEST);
        compBlk.setBlockData(compData, true);
        BlockPos compPos = new BlockPos(rx + 1, ry, rz);
        level.getBlockState(compPos).tick(level, compPos, level.getRandom());
        record(((org.bukkit.block.data.type.Comparator) compBlk.getBlockData()).isPowered() ? 1 : 0);
        check(((org.bukkit.block.data.type.Comparator) compBlk.getBlockData()).isPowered(), "comparator powered by chest");

        // Redstone torch burnout (9 rapid toggles within 60 ticks)
        Block support = world.getBlockAt(rx + 4, ry, rz);
        support.setType(Material.STONE, false);
        Block torchBlk = world.getBlockAt(rx + 4, ry + 1, rz);
        torchBlk.setType(Material.REDSTONE_TORCH, false);
        BlockPos torchPos = new BlockPos(rx + 4, ry + 1, rz);
        Block leverBlock = world.getBlockAt(rx + 5, ry, rz);
        for (int i = 0; i < 10; i++) {
            leverBlock.setType((i & 1) == 0 ? Material.REDSTONE_BLOCK : Material.AIR, false);
            var st = level.getBlockState(torchPos);
            st.tick(level, torchPos, level.getRandom());
            record(((org.bukkit.block.data.Lightable) torchBlk.getBlockData()).isLit() ? 1 : 0);
        }

        // Piston neighbor signal check
        Block pistonBlk = world.getBlockAt(rx + 7, ry, rz);
        pistonBlk.setType(Material.PISTON, false);
        world.getBlockAt(rx + 7, ry, rz + 1).setType(Material.REDSTONE_BLOCK, true);
        record(((org.bukkit.block.data.type.Piston) pistonBlk.getBlockData()).isExtended() ? 1 : 0);

        // 3. Double chest ChestBlock.getContainer (open vs blocked above half)
        Block c1 = world.getBlockAt(rx, ry, rz + 2);
        Block c2 = world.getBlockAt(rx + 1, ry, rz + 2);
        c1.setType(Material.CHEST, false);
        c2.setType(Material.CHEST, false);
        var cd1 = (org.bukkit.block.data.type.Chest) c1.getBlockData();
        var cd2 = (org.bukkit.block.data.type.Chest) c2.getBlockData();
        cd1.setFacing(org.bukkit.block.BlockFace.NORTH); cd1.setType(org.bukkit.block.data.type.Chest.Type.LEFT);
        cd2.setFacing(org.bukkit.block.BlockFace.NORTH); cd2.setType(org.bukkit.block.data.type.Chest.Type.RIGHT);
        c1.setBlockData(cd1, false); c2.setBlockData(cd2, false);
        BlockPos c1Pos = new BlockPos(rx, ry, rz + 2);
        var chestBlock = (net.minecraft.world.level.block.ChestBlock) net.minecraft.world.level.block.Blocks.CHEST;
        var openCont = net.minecraft.world.level.block.ChestBlock.getContainer(chestBlock, level.getBlockState(c1Pos), level, c1Pos, false);
        check(openCont != null && openCont.getContainerSize() == 54, "double chest open container");
        world.getBlockAt(rx + 1, ry + 1, rz + 2).setType(Material.STONE, false);
        var blockedCont = net.minecraft.world.level.block.ChestBlock.getContainer(chestBlock, level.getBlockState(c1Pos), level, c1Pos, false);
        check(blockedCont == null, "double chest blocked by stone above other half");
        var ignoredBlock = net.minecraft.world.level.block.ChestBlock.getContainer(chestBlock, level.getBlockState(c1Pos), level, c1Pos, true);
        check(ignoredBlock != null && ignoredBlock.getContainerSize() == 54, "double chest ignoreBlocked");
        world.getBlockAt(rx + 1, ry + 1, rz + 2).setType(Material.AIR, false);

        // 4. Hopper pull & item pickup without/with listeners (allow + cancel)
        Block srcChest = world.getBlockAt(rx, ry + 1, rz + 2);
        srcChest.setType(Material.BARREL, false);
        ((org.bukkit.block.Barrel) srcChest.getState()).getInventory().setItem(0, new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 5));
        Block hopBlk = world.getBlockAt(rx, ry, rz + 2);
        hopBlk.setType(Material.HOPPER, false);
        var hopBe = (net.minecraft.world.level.block.entity.HopperBlockEntity) level.getBlockEntity(new BlockPos(rx, ry, rz + 2));
        check(net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(level, hopBe), "hopper pull no listener");
        check(hopBe.getItem(0).getCount() == 1, "hopper pulled 1 ingot");
        int[] moveCount = new int[1];
        Listener hopListener = new Listener() {
            @EventHandler public void onMove(InventoryMoveItemEvent e) {
                moveCount[0]++;
                e.setCancelled(true);
            }
            @EventHandler public void onPickup(InventoryPickupItemEvent e) {
                moveCount[0] += 10;
                e.setCancelled(true);
            }
        };
        Bukkit.getPluginManager().registerEvents(hopListener, this);
        try {
            check(!net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(level, hopBe), "hopper pull cancelled");
            check(moveCount[0] == 1 && hopBe.getItem(0).getCount() == 1, "hopper move listener fired and cancelled");
            srcChest.setType(Material.AIR, false);
            Item dropped = world.dropItem(new Location(world, rx + 0.5, ry + 1.1, rz + 2.5), new org.bukkit.inventory.ItemStack(Material.GOLD_INGOT, 1));
            dropped.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
            check(!net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(level, hopBe), "hopper pickup cancelled");
            check(moveCount[0] == 11 && dropped.isValid(), "hopper pickup listener fired and cancelled");
            HandlerList.unregisterAll(hopListener);
            check(net.minecraft.world.level.block.entity.HopperBlockEntity.suckInItems(level, hopBe), "hopper pickup no listener");
            check(!dropped.isValid(), "hopper picked up gold ingot");
            record(hopBe.getItem(1).getCount());
        } finally {
            HandlerList.unregisterAll(hopListener);
        }

        // 5. Random block ticks: Grass spread, Crops, Leaves distance, Fire
        int bx = -6, by = 70, bz = 12;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(bx + dx, by, bz + dz).setType(Material.DIRT, false);
                world.getBlockAt(bx + dx, by + 1, bz + dz).setType(Material.AIR, false);
            }
        }
        world.getBlockAt(bx, by, bz).setType(Material.GRASS_BLOCK, false);
        var grassPos = new BlockPos(bx, by, bz);
        var seeded = net.minecraft.util.RandomSource.create(0x6BA55L);
        for (int i = 0; i < 6; i++) {
            level.getBlockState(grassPos).randomTick(level, grassPos, seeded);
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                record(world.getBlockAt(bx + dx, by, bz + dz).getType().ordinal());
            }
        }
        // Leaves distance update
        world.getBlockAt(bx + 3, by, bz).setType(Material.OAK_LOG, false);
        for (int i = 1; i <= 4; i++) {
            world.getBlockAt(bx + 3 + i, by, bz).setType(Material.OAK_LEAVES, false);
        }
        for (int i = 1; i <= 4; i++) {
            BlockPos lp = new BlockPos(bx + 3 + i, by, bz);
            level.getBlockState(lp).tick(level, lp, level.getRandom());
            record(((org.bukkit.block.data.type.Leaves) world.getBlockAt(bx + 3 + i, by, bz).getBlockData()).getDistance());
        }

        // 6. BrewingStand & Beacon BlockEntity parity
        Block brewBlk = world.getBlockAt(rx + 2, ry, rz + 2);
        brewBlk.setType(Material.BREWING_STAND, false);
        BlockPos brewPos = new BlockPos(rx + 2, ry, rz + 2);
        var brewBe = (net.minecraft.world.level.block.entity.BrewingStandBlockEntity) level.getBlockEntity(brewPos);
        net.minecraft.world.level.block.entity.BrewingStandBlockEntity.serverTick(level, brewPos, level.getBlockState(brewPos), brewBe);
        brewBe.setItem(0, new ItemStack(Items.POTION, 1));
        net.minecraft.world.level.block.entity.BrewingStandBlockEntity.serverTick(level, brewPos, level.getBlockState(brewPos), brewBe);
        var bsData = (org.bukkit.block.data.type.BrewingStand) brewBlk.getBlockData();
        check(bsData.hasBottle(0) && !bsData.hasBottle(1) && !bsData.hasBottle(2), "brewing stand HAS_BOTTLE mask");
        record(bsData.getBottles().size());

        // Beacon 3x3 iron base + beam check
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(rx + 5 + dx, ry - 1, rz + 3 + dz).setType(Material.IRON_BLOCK, false);
                world.getBlockAt(rx + 5 + dx, ry, rz + 3 + dz).setType(Material.AIR, false);
                world.getBlockAt(rx + 5 + dx, ry + 1, rz + 3 + dz).setType(Material.AIR, false);
            }
        }
        Block beaconBlk = world.getBlockAt(rx + 5, ry, rz + 3);
        beaconBlk.setType(Material.BEACON, false);
        world.getBlockAt(rx + 5, ry + 1, rz + 3).setType(Material.RED_STAINED_GLASS, false);
        BlockPos beaconPos = new BlockPos(rx + 5, ry, rz + 3);
        var beaconBe = (net.minecraft.world.level.block.entity.BeaconBlockEntity) level.getBlockEntity(beaconPos);
        for (int t = 0; t < 4; t++) {
            net.minecraft.world.level.block.entity.BeaconBlockEntity.tick(level, beaconPos, level.getBlockState(beaconPos), beaconBe);
        }
        record(beaconBe.getBeamSections().size());

        // 7. PoiManager find / take / findClosest / findClosestWithType parity
        var poiMgr = level.getPoiManager();
        var poiType = resolvePoiType(level.registryAccess(), net.minecraft.world.entity.ai.village.poi.PoiTypes.ARMORER);
        BlockPos pA = new BlockPos(-10, 72, -10);
        BlockPos pB = new BlockPos(-6, 72, -10);
        BlockPos pC = new BlockPos(-26, 72, -10);
        poiMgr.add(pA, poiType);
        poiMgr.add(pB, poiType);
        poiMgr.add(pC, poiType);
        BlockPos origin = new BlockPos(-8, 72, -10);
        var foundFirst = poiMgr.find(h -> h.equals(poiType), p -> true, origin, 32, net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy.ANY);
        check(foundFirst.isPresent(), "poi find");
        record(foundFirst.get().getX());
        var closest = poiMgr.findClosest(h -> h.equals(poiType), new BlockPos(-7, 72, -10), 32, net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy.ANY);
        check(closest.isPresent() && closest.get().equals(pB), "poi findClosest " + closest);
        var closestTie = poiMgr.findClosest(h -> h.equals(poiType), origin, 32, net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy.ANY);
        check(closestTie.isPresent(), "poi findClosest tie");
        record(closestTie.get().getX());
        var taken = poiMgr.take(h -> h.equals(poiType), (h, p) -> p.equals(pB), origin, 32);
        check(taken.isPresent() && taken.get().equals(pB), "poi take");
        var takenAgain = poiMgr.take(h -> h.equals(poiType), (h, p) -> p.equals(pB), origin, 32);
        check(takenAgain.isEmpty(), "poi take exhausted ticket");
        poiMgr.remove(pA); poiMgr.remove(pB); poiMgr.remove(pC);
    }

    private void craftBukkitSpigotParity() {
        var level = ((CraftWorld) world).getHandle();

        // 1. CraftChunk.getChunkSnapshot() full parity + mutation isolation (including CAVE_AIR, biomes, light, heightmap)
        world.getBlockAt(2, 70, 2).setType(Material.DIAMOND_BLOCK, false);
        world.getBlockAt(3, 70, 2).setType(Material.CAVE_AIR, false);
        world.getBlockAt(4, 70, 2).setType(Material.CHEST, false);
        org.bukkit.Chunk bukkitChunk = world.getChunkAt(0, 0);
        org.bukkit.ChunkSnapshot snap = bukkitChunk.getChunkSnapshot(true, true, true);
        // Mutate live chunk AFTER snapshot to verify complete deep-copy isolation
        world.getBlockAt(2, 70, 2).setType(Material.DIRT, false);
        world.getBlockAt(3, 70, 2).setType(Material.STONE, false);
        check(snap.getBlockType(2, 70, 2) == Material.DIAMOND_BLOCK, "snapshot diamond isolation");
        check(snap.contains(Material.DIAMOND_BLOCK.createBlockData()), "snapshot contains diamond");
        check(snap.getBlockType(3, 70, 2) == Material.CAVE_AIR, "snapshot CAVE_AIR parity");
        check(snap.getBlockType(4, 70, 2) == Material.CHEST, "snapshot chest parity");
        // Verify compacted snapshot does NOT falsely report removed blocks as present
        org.bukkit.ChunkSnapshot snapAfterRemove = bukkitChunk.getChunkSnapshot(false, false, false);
        check(!snapAfterRemove.contains(Material.DIAMOND_BLOCK.createBlockData()), "snapshot compacted contains removed block");
        record(snap.getHighestBlockYAt(2, 2));
        record(snap.getBiome(2, 70, 2).hashCode());
        record(snap.getBlockSkyLight(2, 71, 2));
        record(snap.getBlockEmittedLight(2, 71, 2));
        check(bukkitChunk.getTileEntities().length >= 1, "getTileEntities parity");
        check(world.getLoadedChunks().length >= 1, "getLoadedChunks parity");

        // 2. CraftEntity lazy PDC identity + getNearbyEntities + getPose + Villager.canBreed + ActivationRange
        Pig p1 = world.spawn(new Location(world, 2.5, 72.0, 2.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        Pig p2 = world.spawn(new Location(world, 3.5, 72.0, 2.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        var pdc1 = p1.getPersistentDataContainer();
        check(pdc1 == p1.getPersistentDataContainer(), "PDC instance identity");
        var key = new org.bukkit.NamespacedKey(this, "m6_key");
        pdc1.set(key, org.bukkit.persistence.PersistentDataType.INTEGER, 42);
        check(Integer.valueOf(42).equals(p1.getPersistentDataContainer().get(key, org.bukkit.persistence.PersistentDataType.INTEGER)), "PDC readback");
        check(p1.getPose() == org.bukkit.entity.Pose.STANDING, "getPose parity");
        var near = p1.getNearbyEntities(3.0, 3.0, 3.0);
        check(near.contains(p2) && !near.contains(p1), "CraftEntity.getNearbyEntities parity");
        record(near.size());

        Villager v = world.spawn(new Location(world, 2.5, 72.0, 4.5), Villager.class, vil -> { vil.setAdult(); vil.setAI(false); });
        var nmsV = (net.minecraft.world.entity.npc.villager.Villager) ((CraftEntity) v).getHandle();
        check(!nmsV.canBreed(), "empty villager !canBreed");
        nmsV.getInventory().addItem(new ItemStack(Items.BREAD, 4));
        check(nmsV.canBreed(), "fed villager canBreed");
        nmsV.setAge(-100);
        check(!nmsV.canBreed(), "baby villager !canBreed");
        record(org.spigotmc.ActivationRange.checkEntityImmunities(nmsV) ? 1 : 0);
        p1.remove(); p2.remove(); v.remove();

        // 3. CraftScheduler indexed min-heap: FIFO order, O(log N) cancelTask, CraftFuture, concurrent thread-safety
        var sched = (org.bukkit.craftbukkit.scheduler.CraftScheduler) Bukkit.getScheduler();
        List<Integer> order = new java.util.ArrayList<>();
        int[] ids = new int[20];
        for (int i = 0; i < 20; i++) {
            final int idx = i;
            ids[i] = sched.runTaskLater(this, () -> order.add(idx), (idx % 4)).getTaskId();
        }
        // Cancel odd tasks before they run
        for (int i = 1; i < 20; i += 2) {
            sched.cancelTask(ids[i]);
        }
        // Schedule a CraftFuture and cancel another
        var futDone = sched.callSyncMethod(this, () -> 1337);
        var futCancel = sched.callSyncMethod(this, () -> 9999);
        check(futCancel.cancel(false), "CraftFuture cancel");
        // Concurrent schedule+cancel from 4 worker threads (verifies SpigotTimings thread safety & lock-free queue)
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(4);
        java.util.concurrent.atomic.AtomicReference<Throwable> asyncErr = new java.util.concurrent.atomic.AtomicReference<>();
        for (int th = 0; th < 4; th++) {
            Thread.ofPlatform().start(() -> {
                try {
                    for (int j = 0; j < 40; j++) {
                        var t = sched.runTaskLater(this, () -> {}, 100L);
                        sched.cancelTask(t.getTaskId());
                    }
                } catch (Throwable t) {
                    asyncErr.compareAndSet(null, t);
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            check(latch.await(10, java.util.concurrent.TimeUnit.SECONDS), "concurrent scheduler latch");
            if (asyncErr.get() != null) throw new AssertionError("concurrent scheduler error", asyncErr.get());
            for (int t = 0; t < 5; t++) sched.mainThreadHeartbeat();
            check(futDone.isDone() && futDone.get() == 1337, "CraftFuture result");
            check(futCancel.isCancelled(), "CraftFuture cancelled");
        } catch (Exception e) {
            throw new AssertionError("scheduler parity", e);
        }
        check(order.size() == 10, "cancelled odd tasks skipped count=" + order.size());
        for (int idx : order) {
            check((idx & 1) == 0, "odd task ran: " + idx);
            record(idx);
        }
        // Cancel long-delay async task after parsePending() and verify it is removed cleanly
        var asyncLong = sched.runTaskLaterAsynchronously(this, () -> {}, 10000L);
        sched.mainThreadHeartbeat();
        check(sched.isQueued(asyncLong.getTaskId()), "async task queued");
        sched.cancelTask(asyncLong.getTaskId());
        sched.mainThreadHeartbeat();
        check(asyncLong.isCancelled() && !sched.isQueued(asyncLong.getTaskId()), "async task cancelled and dequeued");

        // 4. Live-server ItemStack.OPTIONAL_STREAM_CODEC (empty-patch fast path vs patched) + bound datapack Holder.Reference.is(TagKey)
        var regBuf = new net.minecraft.network.RegistryFriendlyByteBuf(io.netty.buffer.Unpooled.buffer(), level.registryAccess());
        try {
            ItemStack emptyPatch = new ItemStack(Items.DIAMOND, 17);
            ItemStack patched = new ItemStack(Items.DIAMOND_SWORD, 1);
            patched.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("PillowBlade"));
            patched.set(net.minecraft.core.component.DataComponents.DAMAGE, 42);
            ItemStack.OPTIONAL_STREAM_CODEC.encode(regBuf, ItemStack.EMPTY);
            ItemStack.OPTIONAL_STREAM_CODEC.encode(regBuf, emptyPatch);
            ItemStack.OPTIONAL_STREAM_CODEC.encode(regBuf, patched);
            ItemStack decEmpty = ItemStack.OPTIONAL_STREAM_CODEC.decode(regBuf);
            ItemStack decPlain = ItemStack.OPTIONAL_STREAM_CODEC.decode(regBuf);
            ItemStack decPatched = ItemStack.OPTIONAL_STREAM_CODEC.decode(regBuf);
            check(decEmpty.isEmpty(), "decoded empty ItemStack");
            check(ItemStack.isSameItemSameComponents(emptyPatch, decPlain) && decPlain.getCount() == 17, "decoded empty-patch ItemStack parity");
            check(ItemStack.isSameItemSameComponents(patched, decPatched) && decPatched.getDamageValue() == 42, "decoded patched ItemStack parity");
            check(ItemStack.isSameItemSameComponents(emptyPatch, emptyPatch), "identity isSameItemSameComponents");
            record(decPlain.getCount() + decPatched.getDamageValue());
        } finally {
            regBuf.release();
        }
        var nonInternedLogs = new net.minecraft.tags.TagKey<>(net.minecraft.core.registries.Registries.BLOCK, net.minecraft.resources.Identifier.withDefaultNamespace("logs"));
        check(net.minecraft.world.level.block.Blocks.OAK_LOG.builtInRegistryHolder().is(net.minecraft.tags.BlockTags.LOGS), "bound datapack OAK_LOG is LOGS");
        boolean expectNonInterned = net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version() < 5100;
        boolean gotNonInterned = net.minecraft.world.level.block.Blocks.OAK_LOG.builtInRegistryHolder().is(nonInternedLogs);
        check(gotNonInterned == expectNonInterned, "bound datapack non-interned TagKey");
        record(gotNonInterned ? 1 : 0);
        check(!net.minecraft.world.level.block.Blocks.STONE.builtInRegistryHolder().is(net.minecraft.tags.BlockTags.LOGS), "bound datapack STONE !LOGS");
        record(net.minecraft.world.level.block.Blocks.OAK_LOG.builtInRegistryHolder().tags().count() > 0 ? 1 : 0);

        // 5. Live-server M10 parity: uniform biome lookup, EnvironmentAttributeSystem, NaturalSpawner, GameEventDispatcher & Sculk Sensor VibrationSystem
        for (int bx = 0; bx <= 16; bx += 2) {
            for (int bz = 0; bz <= 16; bz += 4) {
                BlockPos bp = new BlockPos(bx, 70, bz);
                var biome = level.getBiome(bp);
                record(biome.unwrapKey().map(k -> k.identifier().hashCode()).orElse(0));
                record(verifyEnvAttributeParityCompat(level, bp));
            }
        }

        // NaturalSpawner.createState + LocalMobCapCalculator + PotentialCalculator
        var localCap = new net.minecraft.world.level.LocalMobCapCalculator(level.getChunkSource().chunkMap);
        var beforeSpawnState = createSpawnStateCompat(1, level, (ck, cb) -> {
            var ch = level.getChunkSource().getChunkNow(net.minecraft.world.level.ChunkPos.getX(ck), net.minecraft.world.level.ChunkPos.getZ(ck));
            if (ch != null) cb.accept(ch);
        }, localCap);
        int creaturesBefore = beforeSpawnState.getMobCategoryCounts().getInt(net.minecraft.world.entity.MobCategory.CREATURE);
        Pig spPig1 = world.spawn(new Location(world, 6.5, 72.0, 6.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        Pig spPig2 = world.spawn(new Location(world, 7.5, 72.0, 6.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        var spawnState = createSpawnStateCompat(1, level, (ck, cb) -> {
            var ch = level.getChunkSource().getChunkNow(net.minecraft.world.level.ChunkPos.getX(ck), net.minecraft.world.level.ChunkPos.getZ(ck));
            if (ch != null) cb.accept(ch);
        }, localCap);
        int creaturesDelta = spawnState.getMobCategoryCounts().getInt(net.minecraft.world.entity.MobCategory.CREATURE) - creaturesBefore;
        check(creaturesDelta == 2, "NaturalSpawner counted pigs delta=" + creaturesDelta);
        record(creaturesDelta);
        spPig1.remove();
        spPig2.remove();

        // GameEventDispatcher + GenericGameEvent + Sculk Sensor + BlockReceiveGameEvent + wool occlusion
        int sx = 8, sy = 73, sz = 8;
        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -1; dy <= 3; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    world.getBlockAt(sx + dx, sy + dy, sz + dz).setType(dy == -1 ? Material.STONE : Material.AIR, false);
                }
            }
        }
        // Zero-listener fast path must not throw and must work cleanly
        level.gameEvent(net.minecraft.world.level.gameevent.GameEvent.STEP, new BlockPos(sx, sy, sz), net.minecraft.world.level.gameevent.GameEvent.Context.of((net.minecraft.world.entity.Entity) null));

        // Register GenericGameEvent + BlockReceiveGameEvent listeners and verify exact delivery, cancellation & wool occlusion
        final int[] geCount = {0};
        final int[] brgeCount = {0};
        org.bukkit.event.Listener geListener = new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler
            public void onGeneric(org.bukkit.event.world.GenericGameEvent e) {
                geCount[0]++;
            }
            @org.bukkit.event.EventHandler
            public void onReceive(org.bukkit.event.block.BlockReceiveGameEvent e) {
                brgeCount[0]++;
            }
        };
        Bukkit.getPluginManager().registerEvents(geListener, this);
        try {
            world.getBlockAt(sx, sy, sz).setType(Material.SCULK_SENSOR, false);
            BlockPos sensorPos = new BlockPos(sx, sy, sz);
            var sensorBe = (net.minecraft.world.level.block.entity.SculkSensorBlockEntity) level.getBlockEntity(sensorPos);
            check(sensorBe != null, "sculk sensor block entity created");

            // Unoccluded step event 3 blocks away -> must fire GenericGameEvent & BlockReceiveGameEvent & schedule vibration
            level.gameEvent(net.minecraft.world.level.gameevent.GameEvent.STEP, new BlockPos(sx + 3, sy, sz), net.minecraft.world.level.gameevent.GameEvent.Context.of((net.minecraft.world.entity.Entity) null));
            check(geCount[0] >= 1, "GenericGameEvent fired with listener");
            check(brgeCount[0] >= 1, "BlockReceiveGameEvent fired for sculk sensor");
            // Clear pending vibration, place wool wall between source and sensor, re-post -> must be occluded!
            sensorBe.getVibrationData().setCurrentVibration(null);
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    world.getBlockAt(sx + 1, sy + dy, sz + dz).setType(Material.WHITE_WOOL, false);
                }
            }
            // Also verify VibrationSystem handles zero-listener BlockReceiveGameEvent cleanly
            HandlerList.unregisterAll(geListener);
            sensorBe.getVibrationData().getSelectionStrategy().startOver();
            level.gameEvent(net.minecraft.world.level.gameevent.GameEvent.STEP, new BlockPos(sx + 3, sy, sz), net.minecraft.world.level.gameevent.GameEvent.Context.of((net.minecraft.world.entity.Entity) null));
            check(sensorBe.getVibrationData().getSelectionStrategy().chosenCandidate(level.getGameTime() + 1L).isEmpty(), "wool occluded vibration");
            // Remove wool and verify vibration schedules with 0 Bukkit listeners!
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    world.getBlockAt(sx + 1, sy + dy, sz + dz).setType(dy == -1 ? Material.STONE : Material.AIR, false);
                }
            }
            level.gameEvent(net.minecraft.world.level.gameevent.GameEvent.STEP, new BlockPos(sx + 3, sy, sz), net.minecraft.world.level.gameevent.GameEvent.Context.of((net.minecraft.world.entity.Entity) null));
            check(sensorBe.getVibrationData().getSelectionStrategy().chosenCandidate(level.getGameTime() + 1L).isPresent(), "unoccluded vibration scheduled with 0 Bukkit listeners");
            record(geCount[0] > 0 && brgeCount[0] > 0 ? 1 : 0);
            world.getBlockAt(sx, sy, sz).setType(Material.AIR, false);
        } finally {
            HandlerList.unregisterAll(geListener);
        }
    }

    private void structuresAndSerializationParity() {
        var level = ((CraftWorld) world).getHandle();

        // 1. StructureTemplate.Palette compact storage + Bukkit StructureManager + save/load round-trip + BoundingBox clipping + negative/large coords
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 3; y++) {
                for (int z = 0; z < 4; z++) {
                    Material m = (y == 0) ? Material.STONE : (x == 1 && y == 1 && z == 1) ? Material.CHEST : (x == 2 && y == 1 && z == 2) ? Material.CAVE_AIR : Material.OAK_PLANKS;
                    world.getBlockAt(30 + x, 70 + y, 30 + z).setType(m, false);
                }
            }
        }
        var chestState = (org.bukkit.block.Chest) world.getBlockAt(31, 71, 31).getState();
        chestState.getBlockInventory().setItem(0, new org.bukkit.inventory.ItemStack(Material.EMERALD, 7));

        org.bukkit.structure.Structure bukkitStruct = Bukkit.getStructureManager().createStructure();
        bukkitStruct.fill(new Location(world, 30, 70, 30), new org.bukkit.util.BlockVector(4, 3, 4), false);
        check(bukkitStruct.getPaletteCount() == 1, "structure palette count");
        check(bukkitStruct.getPalettes().get(0).getBlockCount() == 48, "structure block count");
        record(bukkitStruct.getPalettes().get(0).getBlockCount());

        var nmsTemplate = ((org.bukkit.craftbukkit.structure.CraftStructure) bukkitStruct).getHandle();
        var savedTag = nmsTemplate.save(new net.minecraft.nbt.CompoundTag());
        var reloaded = loadStructureTemplate(level.holderLookup(net.minecraft.core.registries.Registries.BLOCK), savedTag);
        check(reloaded.palettes.size() == 1 && reloaded.palettes.get(0).blocks().size() == 48, "reloaded palette size");
        check(reloaded.palettes.get(0).blocks(net.minecraft.world.level.block.Blocks.CHEST).size() == 1, "palette block filter chest");
        check(reloaded.palettes.get(0).blocks(net.minecraft.world.level.block.Blocks.DIAMOND_BLOCK).isEmpty(), "palette block filter absent");

        // Place with BoundingBox clipping + rotation + mirror and verify exact block placement
        var settings = new net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings()
                .setRotation(net.minecraft.world.level.block.Rotation.CLOCKWISE_90)
                .setMirror(net.minecraft.world.level.block.Mirror.LEFT_RIGHT)
                .setBoundingBox(new net.minecraft.world.level.levelgen.structure.BoundingBox(40, 70, 30, 42, 72, 32));
        reloaded.placeInWorld(level, new BlockPos(40, 70, 30), new BlockPos(40, 70, 30), settings, net.minecraft.util.RandomSource.create(12345L), 2);
        for (int x = 36; x <= 44; x++) {
            for (int y = 70; y <= 72; y++) {
                for (int z = 26; z <= 34; z++) {
                    record(world.getBlockAt(x, y, z).getType().ordinal());
                }
            }
        }

        // Negative & large coords (>512) fallback test (packedPosLong path)
        var negBlocks = new net.minecraft.nbt.ListTag();
        var negEntry = new net.minecraft.nbt.CompoundTag();
        var negPosList = new net.minecraft.nbt.ListTag();
        negPosList.add(net.minecraft.nbt.IntTag.valueOf(-700));
        negPosList.add(net.minecraft.nbt.IntTag.valueOf(600));
        negPosList.add(net.minecraft.nbt.IntTag.valueOf(-800));
        negEntry.put("pos", negPosList);
        negEntry.putInt("state", 0);
        negBlocks.add(negEntry);
        var negPal = new net.minecraft.nbt.ListTag();
        negPal.add(net.minecraft.nbt.NbtUtils.writeBlockState(net.minecraft.world.level.block.Blocks.GOLD_BLOCK.defaultBlockState()));
        var negTag = new net.minecraft.nbt.CompoundTag();
        negTag.put("blocks", negBlocks);
        negTag.put("palette", negPal);
        var negSize = new net.minecraft.nbt.ListTag();
        negSize.add(net.minecraft.nbt.IntTag.valueOf(1)); negSize.add(net.minecraft.nbt.IntTag.valueOf(1)); negSize.add(net.minecraft.nbt.IntTag.valueOf(1));
        negTag.put("size", negSize);
        var negTemplate = loadStructureTemplate(level.holderLookup(net.minecraft.core.registries.Registries.BLOCK), negTag);
        var negInfo = negTemplate.palettes.get(0).blocks().get(0);
        check(negInfo.pos().equals(new BlockPos(-700, 600, -800)), "negative/large coord palette parity: " + negInfo.pos());
        check(negInfo.state().is(net.minecraft.world.level.block.Blocks.GOLD_BLOCK), "negative/large coord state parity");

        // 2. JigsawPlacement.addPieces exact piece-list parity across Village, Ancient City, Trial Chambers, Bastion
        var regAccess = level.registryAccess();
        var poolReg = regAccess.lookupOrThrow(net.minecraft.core.registries.Registries.TEMPLATE_POOL);
        var chunkGen = level.getChunkSource().getGenerator();
        var randomState = level.getChunkSource().randomState();
        var tplMgr = getStructureTemplateManagerCompat(level);
        String[][] jigsawCases = {
            {"minecraft:village/plains/town_centers", "6", "128"},
            {"minecraft:ancient_city/city_center", "7", "116"},
            {"minecraft:trial_chambers/corridor", "7", "116"},
            {"minecraft:bastion/starts", "6", "80"}
        };
        for (int ci = 0; ci < jigsawCases.length; ci++) {
            var poolKey = net.minecraft.resources.ResourceKey.create(
                    net.minecraft.core.registries.Registries.TEMPLATE_POOL,
                    net.minecraft.resources.Identifier.parse(jigsawCases[ci][0]));
            var poolOpt = poolReg.get(poolKey);
            check(poolOpt.isPresent(), "jigsaw pool present: " + jigsawCases[ci][0]);
            int depth = Integer.parseInt(jigsawCases[ci][1]);
            int maxDist = Integer.parseInt(jigsawCases[ci][2]);
            var wgr = new net.minecraft.world.level.levelgen.WorldgenRandom(new net.minecraft.world.level.levelgen.LegacyRandomSource(0L));
            wgr.setLargeFeatureSeed(987654321L + ci * 1337L, ci * 4, -ci * 3);
            var genCtx = createGenerationContextCompat(
                    regAccess, chunkGen, chunkGen.getBiomeSource(),
                    randomState, tplMgr, 987654321L, new net.minecraft.world.level.ChunkPos(ci * 4, -ci * 3), level, b -> true);
            var stubOpt = net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement.addPieces(
                    genCtx, poolOpt.get(), java.util.Optional.empty(), depth, new BlockPos(ci * 64, 64, -ci * 48),
                    ci == 0, java.util.Optional.empty(),
                    new net.minecraft.world.level.levelgen.structure.structures.JigsawStructure.MaxDistance(maxDist),
                    net.minecraft.world.level.levelgen.structure.pools.alias.PoolAliasLookup.EMPTY,
                    net.minecraft.world.level.levelgen.structure.structures.JigsawStructure.DEFAULT_DIMENSION_PADDING,
                    net.minecraft.world.level.levelgen.structure.structures.JigsawStructure.DEFAULT_LIQUID_SETTINGS);
            check(stubOpt.isPresent(), "jigsaw stub present: " + jigsawCases[ci][0]);
            var pieces = stubOpt.get().getPiecesBuilder().build().pieces();
            check(pieces.size() > 1, "jigsaw generated pieces: " + jigsawCases[ci][0] + " count=" + pieces.size());
            record(pieces.size());
            for (var piece : pieces) {
                var bb = piece.getBoundingBox();
                record(bb.minX()); record(bb.minY()); record(bb.minZ());
                record(bb.maxX()); record(bb.maxY()); record(bb.maxZ());
                if (piece instanceof net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece pp) {
                    record(pp.getRotation().ordinal());
                    record(pp.getGroundLevelDelta());
                    record(pp.getPosition().hashCode());
                    record(pp.getJunctions().size());
                }
            }
        }

        // 3. CompoundTag binary round-trip, copy, merge, sizeInBytes, equals/hashCode parity
        var tagA = new net.minecraft.nbt.CompoundTag();
        tagA.putInt("k1", 100);
        tagA.putString("k2", "pillow");
        var nested = new net.minecraft.nbt.CompoundTag();
        nested.putLong("n1", 0x123456789ABCL);
        tagA.put("sub", nested);
        var tagB = tagA.copy();
        check(tagA.equals(tagB) && tagA.hashCode() == tagB.hashCode(), "CompoundTag copy equals/hashCode");
        check(tagA.sizeInBytes() == tagB.sizeInBytes(), "CompoundTag sizeInBytes");
        var mergeSrc = new net.minecraft.nbt.CompoundTag();
        var mergeSub = new net.minecraft.nbt.CompoundTag();
        mergeSub.putInt("n2", 77);
        mergeSrc.put("sub", mergeSub);
        mergeSrc.putBoolean("flag", true);
        tagB.merge(mergeSrc);
        check(tagB.getCompoundOrEmpty("sub").getLongOr("n1", 0L) == 0x123456789ABCL
                && tagB.getCompoundOrEmpty("sub").getIntOr("n2", 0) == 77
                && tagB.getBooleanOr("flag", false), "CompoundTag merge parity");
        try {
            var baos = new java.io.ByteArrayOutputStream();
            net.minecraft.nbt.NbtIo.write(tagB, new java.io.DataOutputStream(baos));
            var decoded = net.minecraft.nbt.NbtIo.read(new java.io.DataInputStream(new java.io.ByteArrayInputStream(baos.toByteArray())));
            check(tagB.equals(decoded), "CompoundTag NbtIo round-trip");
            record(decoded.sizeInBytes());
        } catch (java.io.IOException e) {
            throw new AssertionError("CompoundTag NbtIo failed", e);
        }

        // 4. SerializableChunkData.copyOf() bulk light read + repeatable write() parity
        var nmsChunk = level.getChunk(0, 0);
        var snapData = net.minecraft.world.level.chunk.storage.SerializableChunkData.copyOf(level, nmsChunk);
        var w1 = snapData.write();
        var w2 = snapData.write();
        check(w1.equals(w2), "SerializableChunkData repeatable write()");
        record(w1.getListOrEmpty("sections").size());
    }

    private static void flushLight(net.minecraft.server.level.ThreadedLevelLightEngine lightEngine) {
        for (int pass = 0; pass < 64; pass++) {
            var f = java.util.concurrent.CompletableFuture.allOf(
                    lightEngine.waitForPendingTasks(0, 0),
                    lightEngine.waitForPendingTasks(1, 0),
                    lightEngine.waitForPendingTasks(0, 1),
                    lightEngine.waitForPendingTasks(1, 1)
            );
            while (!f.isDone()) {
                lightEngine.tryScheduleUpdate();
                java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
            }
            f.join();
            if (!lightEngine.hasLightWork()) break;
        }
    }

    private void lightingDecreaseAndTreeParity() {
        var level = ((CraftWorld) world).getHandle();
        var lightEngine = level.getChunkSource().getLightEngine();
        for (int cx = 0; cx <= 1; cx++) {
            for (int cz = 0; cz <= 1; cz++) {
                world.getChunkAt(cx, cz);
            }
        }
        flushLight(lightEngine);

        // 1. Dynamic BlockLight increase + partial-face slab/stair occlusion + mass torch/glowstone decrease across section borders
        int bx0 = 12, by0 = 60, bz0 = 12;
        for (int x = bx0; x <= bx0 + 8; x++) {
            for (int y = by0; y <= by0 + 8; y++) {
                for (int z = bz0; z <= bz0 + 8; z++) {
                    boolean wall = (x == bx0 || x == bx0 + 8 || y == by0 || y == by0 + 8 || z == bz0 || z == bz0 + 8);
                    world.getBlockAt(x, y, z).setType(wall ? Material.STONE : Material.AIR, false);
                }
            }
        }
        // Add slabs (partial face occlusion) spanning section border x=15..16, y=63..64
        world.getBlockAt(15, 63, 15).setType(Material.OAK_SLAB, false);
        world.getBlockAt(16, 64, 15).setType(Material.OAK_SLAB, false);
        world.getBlockAt(15, 64, 16).setType(Material.GLOWSTONE, false);
        world.getBlockAt(17, 62, 16).setType(Material.TORCH, false);
        world.getBlockAt(14, 65, 14).setType(Material.LANTERN, false);
        world.getBlockAt(18, 66, 18).setType(Material.GLOWSTONE, false);
        flushLight(lightEngine);
        for (int x = bx0 + 1; x < bx0 + 8; x++) {
            for (int y = by0 + 1; y < by0 + 8; y++) {
                for (int z = bz0 + 1; z < bz0 + 8; z++) {
                    var bp = new BlockPos(x, y, z);
                    record(lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.BLOCK).getLightValue(bp));
                }
            }
        }
        // Mass remove 3 of 4 light sources -> triggers deep BlockLightEngine.propagateDecrease + re-lit boundary from remaining lantern
        world.getBlockAt(15, 64, 16).setType(Material.AIR, false);
        world.getBlockAt(17, 62, 16).setType(Material.AIR, false);
        world.getBlockAt(18, 66, 18).setType(Material.AIR, false);
        flushLight(lightEngine);
        for (int x = bx0 + 1; x < bx0 + 8; x++) {
            for (int y = by0 + 1; y < by0 + 8; y++) {
                for (int z = bz0 + 1; z < bz0 + 8; z++) {
                    var bp = new BlockPos(x, y, z);
                    record(lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.BLOCK).getLightValue(bp));
                }
            }
        }
        // Remove last lantern -> should drop interior to 0
        world.getBlockAt(14, 65, 14).setType(Material.AIR, false);
        flushLight(lightEngine);
        check(lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.BLOCK).getLightValue(new BlockPos(15, 65, 15)) == 0, "block light cleared to 0");

        // 2. Dynamic SkyLight decrease (roof close across section border x=15..16, y=64..80) + roof open
        for (int x = 11; x <= 20; x++) {
            for (int z = 11; z <= 20; z++) {
                world.getBlockAt(x, 82, z).setType(Material.STONE, false);
            }
        }
        flushLight(lightEngine);
        for (int x = 12; x <= 19; x++) {
            for (int y = 70; y <= 81; y += 3) {
                for (int z = 12; z <= 19; z++) {
                    record(lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.SKY).getLightValue(new BlockPos(x, y, z)));
                }
            }
        }
        // Break open a 4x4 skylight hole across x=14..17, z=14..17
        for (int x = 14; x <= 17; x++) {
            for (int z = 14; z <= 17; z++) {
                world.getBlockAt(x, 82, z).setType(Material.AIR, false);
            }
        }
        flushLight(lightEngine);
        for (int x = 12; x <= 19; x++) {
            for (int y = 70; y <= 81; y += 3) {
                for (int z = 12; z <= 19; z++) {
                    record(lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.SKY).getLightValue(new BlockPos(x, y, z)));
                }
            }
        }
        // Clean up roof
        for (int x = 11; x <= 20; x++) {
            for (int z = 11; z <= 20; z++) {
                world.getBlockAt(x, 82, z).setType(Material.AIR, false);
            }
        }
        flushLight(lightEngine);

        // 3. TreeFeature.updateLeaves overlapping-canopy parity (2 adjacent oak trees + leaf DISTANCE verification)
        int tx0 = -48, ty0 = 64, tz0 = -48;
        for (int x = tx0 - 8; x <= tx0 + 12; x++) {
            for (int z = tz0 - 8; z <= tz0 + 12; z++) {
                world.getBlockAt(x, ty0 - 1, z).setType(Material.DIRT, false);
                for (int y = ty0; y <= ty0 + 14; y++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
            }
        }
        var treeRng = new java.util.Random(777777L);
        check(world.generateTree(new Location(world, tx0, ty0, tz0), treeRng, org.bukkit.TreeType.TREE), "tree1 placed");
        check(world.generateTree(new Location(world, tx0 + 3, ty0, tz0 + 2), treeRng, org.bukkit.TreeType.TREE), "tree2 overlapping placed");
        int leafCount = 0;
        for (int x = tx0 - 6; x <= tx0 + 10; x++) {
            for (int y = ty0; y <= ty0 + 12; y++) {
                for (int z = tz0 - 6; z <= tz0 + 10; z++) {
                    var st = level.getBlockState(new BlockPos(x, y, z));
                    if (st.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.DISTANCE)) {
                        leafCount++;
                        record(st.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.DISTANCE));
                    } else if (!st.isAir()) {
                        record(net.minecraft.world.level.block.Block.getId(st));
                    }
                }
            }
        }
        check(leafCount > 20, "overlapping oak leaves placed: " + leafCount);
    }

    private void aiPathPhysicsLiveParity() {
        var level = ((CraftWorld) world).getHandle();
        // 1. Stuck arrow in full stone & multi-box oak stairs (tests VoxelShape.containsMoved)
        world.getBlockAt(30, 64, 30).setType(Material.STONE, false);
        world.getBlockAt(32, 64, 30).setType(Material.OAK_STAIRS, false);
        org.bukkit.entity.Arrow arrowStone = world.spawn(new Location(world, 30.5, 64.5, 30.5), org.bukkit.entity.Arrow.class);
        org.bukkit.entity.Arrow arrowStair = world.spawn(new Location(world, 32.5, 64.2, 30.5), org.bukkit.entity.Arrow.class);
        var nmsArrowStone = (net.minecraft.world.entity.projectile.arrow.AbstractArrow) ((CraftEntity) arrowStone).getHandle();
        var nmsArrowStair = (net.minecraft.world.entity.projectile.arrow.AbstractArrow) ((CraftEntity) arrowStair).getHandle();
        nmsArrowStone.tick();
        nmsArrowStair.tick();
        check(nmsArrowStone.isInGround(), "arrow in stone should be inGround");
        check(nmsArrowStair.isInGround(), "arrow in stair bottom half should be inGround");
        record(nmsArrowStone.isInGround() ? 1 : 0);
        record(nmsArrowStair.isInGround() ? 1 : 0);

        // 2. Boat ground friction on stone vs blue ice (tests AbstractBoat.getGroundFriction)
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(36 + dx, 63, 30 + dz).setType(Material.BLUE_ICE, false);
                world.getBlockAt(36 + dx, 64, 30 + dz).setType(Material.AIR, false);
            }
        }
        Boat iceBoat = (Boat) world.spawnEntity(new Location(world, 36.5, 64.0, 30.5), EntityType.OAK_BOAT);
        var nmsIceBoat = (net.minecraft.world.entity.vehicle.boat.AbstractBoat) ((CraftEntity) iceBoat).getHandle();
        record(Float.floatToRawIntBits(nmsIceBoat.getGroundFriction()));

        // 3. Villager gossip add/decay + VillagerReputationChangeEvent + Sensing 4-target overflow
        Villager v = world.spawn(new Location(world, 36.5, 64.0, 34.5), Villager.class, vil -> { vil.setAdult(); vil.setAI(false); });
        var nmsVil = (net.minecraft.world.entity.npc.villager.Villager) ((CraftEntity) v).getHandle();
        java.util.UUID fakePlayer = new java.util.UUID(42L, 99L);
        int[] repEvents = new int[]{0};
        Listener repListener = new Listener() {
            @EventHandler
            public void onRep(org.bukkit.event.entity.VillagerReputationChangeEvent e) {
                repEvents[0]++;
            }
        };
        Bukkit.getPluginManager().registerEvents(repListener, this);
        try {
            nmsVil.getGossips().add(fakePlayer, net.minecraft.world.entity.ai.gossip.GossipType.MAJOR_POSITIVE, 20);
            nmsVil.getGossips().add(fakePlayer, net.minecraft.world.entity.ai.gossip.GossipType.MINOR_POSITIVE, 10);
            record(nmsVil.getGossips().getReputation(fakePlayer, t -> true));
            nmsVil.getGossips().decay();
            record(nmsVil.getGossips().getReputation(fakePlayer, t -> true));
            check(repEvents[0] >= 3, "VillagerReputationChangeEvent fired=" + repEvents[0]);
            record(repEvents[0]);
        } finally {
            HandlerList.unregisterAll(repListener);
        }

        // 4. Sensing 2-slot + overflow cache & LivingEntity.getVisibilityPercent
        Pig p1 = world.spawn(new Location(world, 36.5, 64.0, 36.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        Pig p2 = world.spawn(new Location(world, 37.5, 64.0, 36.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        Pig p3 = world.spawn(new Location(world, 38.5, 64.0, 36.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        var sensing = nmsVil.getSensing();
        sensing.tick();
        for (Pig tp : new Pig[]{p1, p2, p3}) {
            var nmsTp = ((CraftEntity) tp).getHandle();
            boolean first = sensing.hasLineOfSight(nmsTp);
            boolean second = sensing.hasLineOfSight(nmsTp);
            check(first == second, "sensing cache mismatch");
            record(first ? 1 : 0);
        }
        record((int) Math.round(getVisibilityPercentCompat(nmsVil, level, ((CraftEntity) p1).getHandle()) * 1000));

        // 5. GateBehavior doStop/exitErasedMemories + BehaviorBuilder pure-memory vs TriggerWrapper side-effect parity on live Villager
        nmsVil.getBrain().setMemory(MemoryModuleType.HEARD_BELL_TIME, 123L);
        var exitGate = new net.minecraft.world.entity.ai.behavior.GateBehavior<net.minecraft.world.entity.LivingEntity>(
            java.util.Map.of(MemoryModuleType.HEARD_BELL_TIME, net.minecraft.world.entity.ai.memory.MemoryStatus.VALUE_PRESENT),
            java.util.Set.of(MemoryModuleType.HEARD_BELL_TIME),
            net.minecraft.world.entity.ai.behavior.GateBehavior.OrderPolicy.ORDERED,
            net.minecraft.world.entity.ai.behavior.GateBehavior.RunningPolicy.RUN_ONE,
            java.util.List.of()
        );
        check(exitGate.tryStart(level, nmsVil, 10L), "exitGate tryStart");
        exitGate.tickOrStop(level, nmsVil, 11L);
        check(exitGate.getStatus() == net.minecraft.world.entity.ai.behavior.Behavior.Status.STOPPED, "exitGate stopped");
        check(!nmsVil.getBrain().hasMemoryValue(MemoryModuleType.HEARD_BELL_TIME), "exitGate erased memory");
        int[] sideEffectHits = new int[]{0};
        var sideShot = net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder.<net.minecraft.world.entity.LivingEntity>create(inst ->
            inst.group(
                inst.ifTriggered((lvl, b, ts) -> { sideEffectHits[0]++; return true; }),
                inst.present(MemoryModuleType.HEARD_BELL_TIME)
            ).apply(inst, (u, p) -> (lvl, b, ts) -> true)
        );
        check(!sideShot.trigger(level, nmsVil, 12L) && sideEffectHits[0] == 1, "BehaviorBuilder TriggerWrapper side effect");
        var pureShot = net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder.<net.minecraft.world.entity.LivingEntity>create(inst ->
            inst.group(
                inst.present(MemoryModuleType.HEARD_BELL_TIME),
                inst.absent(MemoryModuleType.GOLEM_DETECTED_RECENTLY)
            ).apply(inst, (p, a) -> (lvl, b, ts) -> true)
        );
        check(!pureShot.trigger(level, nmsVil, 12L), "BehaviorBuilder pureShot absent");
        nmsVil.getBrain().setMemory(MemoryModuleType.HEARD_BELL_TIME, 456L);
        check(pureShot.trigger(level, nmsVil, 13L), "BehaviorBuilder pureShot present");
        record(sideEffectHits[0]);

        // 6. Minecart VehicleEntityCollisionEvent listener parity
        int[] cartEvents = new int[]{0};
        Listener cartListener = new Listener() {
            @EventHandler
            public void onCart(org.bukkit.event.vehicle.VehicleEntityCollisionEvent e) {
                cartEvents[0]++;
                e.setCancelled(true);
            }
        };
        org.bukkit.entity.Minecart c1 = world.spawn(new Location(world, 36.5, 64.0, 38.5), org.bukkit.entity.Minecart.class);
        org.bukkit.entity.Minecart c2 = world.spawn(new Location(world, 36.6, 64.0, 38.5), org.bukkit.entity.Minecart.class);
        Bukkit.getPluginManager().registerEvents(cartListener, this);
        try {
            ((CraftEntity) c1).getHandle().tick();
            check(cartEvents[0] > 0, "VehicleEntityCollisionEvent did not fire");
            record(1);
        } finally {
            HandlerList.unregisterAll(cartListener);
        }

        arrowStone.remove(); arrowStair.remove(); iceBoat.remove(); v.remove();
        p1.remove(); p2.remove(); p3.remove(); c1.remove(); c2.remove();
    }

    private void recipesHoppersWorldBorderLiveParity() {
        var level = ((CraftWorld) world).getHandle();
        var rm = level.recipeAccess();
        // 1. Live RecipeManager.getRecipeFor + CachedCheck (hit, miss, negative cache, dynamic override SPIGOT-4638)
        var check = net.minecraft.world.item.crafting.RecipeManager.createCheck(net.minecraft.world.item.crafting.RecipeType.SMELTING);
        var rawIron = new net.minecraft.world.item.crafting.SingleRecipeInput(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.RAW_IRON));
        var dirt = new net.minecraft.world.item.crafting.SingleRecipeInput(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT));
        var hit1 = check.getRecipeFor(rawIron, level);
        var hit2 = check.getRecipeFor(rawIron, level);
        var miss1 = check.getRecipeFor(dirt, level);
        var miss2 = check.getRecipeFor(dirt, level);
        check(hit1.isPresent() && hit2.isPresent() && hit1.get().id().equals(hit2.get().id()), "smelt cached hit");
        check(miss1.isEmpty() && miss2.isEmpty(), "smelt negative cache miss");
        record(hit1.get().id().identifier().toString().hashCode());

        // Dynamic Bukkit addRecipe + SPIGOT-4638 priority + removeRecipe invalidation
        var customKey = new org.bukkit.NamespacedKey(this, "pillow_m13_iron_override");
        Bukkit.addRecipe(new org.bukkit.inventory.FurnaceRecipe(customKey, new org.bukkit.inventory.ItemStack(Material.EMERALD), Material.RAW_IRON, 1.0f, 100));
        try {
            var overrideHit = check.getRecipeFor(rawIron, level);
            check(overrideHit.isPresent(), "override recipe present");
            var overrideDirect = rm.getRecipeFor(net.minecraft.world.item.crafting.RecipeType.SMELTING, rawIron, level);
            check(overrideDirect.isPresent() && overrideDirect.get().id().identifier().getPath().equals("pillow_m13_iron_override"),
                "SPIGOT-4638 last-recipe priority failed: " + overrideDirect);
            record(overrideDirect.get().id().identifier().toString().hashCode());
        } finally {
            Bukkit.removeRecipe(customKey);
        }
        var restored = rm.getRecipeFor(net.minecraft.world.item.crafting.RecipeType.SMELTING, rawIron, level);
        check(restored.isPresent() && restored.get().id().equals(hit1.get().id()), "smelt restored after removeRecipe");
        record(restored.get().id().identifier().toString().hashCode());

        // 2. ServerLevel.getWorldBorder() cached identity + live resize parity
        var wb1 = level.getWorldBorder();
        var wb2 = level.getWorldBorder();
        check(wb1 == wb2, "WorldBorder identity");
        double oldSize = wb1.getSize();
        wb1.setSize(1234.0D);
        check(level.getWorldBorder().getSize() == 1234.0D, "WorldBorder live size");
        wb1.setSize(oldSize);
        record((int) Math.round(level.getWorldBorder().getSize()));

        // 3. Double-chest hopper transfer (54 slots!) + comparator updateNeighbourForOutputSignal
        world.getBlockAt(44, 64, 30).setType(Material.CHEST, false);
        world.getBlockAt(45, 64, 30).setType(Material.CHEST, false);
        var leftChest = (org.bukkit.block.data.type.Chest) world.getBlockAt(44, 64, 30).getBlockData();
        var rightChest = (org.bukkit.block.data.type.Chest) world.getBlockAt(45, 64, 30).getBlockData();
        leftChest.setType(org.bukkit.block.data.type.Chest.Type.LEFT);
        rightChest.setType(org.bukkit.block.data.type.Chest.Type.RIGHT);
        world.getBlockAt(44, 64, 30).setBlockData(leftChest, false);
        world.getBlockAt(45, 64, 30).setBlockData(rightChest, false);
        world.getBlockAt(44, 65, 30).setType(Material.HOPPER, false);
        var hopperState = (org.bukkit.block.Hopper) world.getBlockAt(44, 65, 30).getState();
        hopperState.getInventory().setItem(0, new org.bukkit.inventory.ItemStack(Material.DIAMOND, 4));
        var nmsHopper = (net.minecraft.world.level.block.entity.HopperBlockEntity) level.getBlockEntity(new BlockPos(44, 65, 30));
        net.minecraft.world.level.block.entity.HopperBlockEntity.pushItemsTick(level, new BlockPos(44, 65, 30), level.getBlockState(new BlockPos(44, 65, 30)), nmsHopper);
        var chestInv = ((org.bukkit.block.Chest) world.getBlockAt(44, 64, 30).getState()).getInventory();
        check(chestInv.getSize() == 54 && chestInv.contains(Material.DIAMOND, 1), "double chest 54-slot hopper transfer");
        record(chestInv.getSize());
        record(chestInv.first(Material.DIAMOND));
        world.getBlockAt(44, 65, 30).setType(Material.AIR, false);
        world.getBlockAt(44, 64, 30).setType(Material.AIR, false);
        world.getBlockAt(45, 64, 30).setType(Material.AIR, false);
    }

    private void networkCraftBukkitLiveParity() {
        net.minecraft.server.level.ServerLevel level = ((CraftWorld) world).getHandle();

        // 1. CraftItemStack.isSimilar (plain, matching patched, mismatched patched, Bukkit vs CraftItemStack)
        org.bukkit.inventory.ItemStack plain1 = org.bukkit.craftbukkit.inventory.CraftItemStack.asCraftCopy(new org.bukkit.inventory.ItemStack(Material.DIAMOND_SWORD, 1));
        org.bukkit.inventory.ItemStack plain2 = org.bukkit.craftbukkit.inventory.CraftItemStack.asCraftCopy(new org.bukkit.inventory.ItemStack(Material.DIAMOND_SWORD, 1));
        check(plain1.isSimilar(plain2), "plain CraftItemStack isSimilar");
        var meta1 = plain1.getItemMeta();
        meta1.setDisplayName("PillowBlade");
        meta1.addEnchant(org.bukkit.enchantments.Enchantment.SHARPNESS, 5, true);
        plain1.setItemMeta(meta1);
        check(!plain1.isSimilar(plain2) && !plain2.isSimilar(plain1), "patched vs plain !isSimilar");
        plain2.setItemMeta(meta1);
        check(plain1.isSimilar(plain2) && plain2.isSimilar(plain1), "matching patched CraftItemStack isSimilar");
        org.bukkit.inventory.ItemStack bukkitCopy = new org.bukkit.inventory.ItemStack(Material.DIAMOND_SWORD, 1);
        bukkitCopy.setItemMeta(meta1);
        check(plain1.isSimilar(bukkitCopy) && bukkitCopy.isSimilar(plain1), "CraftItemStack vs Bukkit ItemStack isSimilar");
        record(plain1.isSimilar(plain2) ? 1 : 0);

        // 2. CraftInventory zero-alloc Material/ItemStack operations (Custom GUI + Chest + Crafting)
        org.bukkit.inventory.Inventory gui = Bukkit.createInventory(null, 54, "M14Parity");
        check(gui.isEmpty() && gui.firstEmpty() == 0 && !gui.contains(Material.DIAMOND), "empty gui");
        check(!gui.contains(Material.AIR) && gui.first(Material.AIR) == -1, "gui AIR checks");
        gui.setItem(3, new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 10));
        gui.setItem(7, new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 20));
        gui.setItem(12, plain1);
        check(gui.contains(Material.IRON_INGOT), "gui contains IRON_INGOT");
        check(gui.contains(Material.IRON_INGOT, 30) && !gui.contains(Material.IRON_INGOT, 31), "gui contains amount");
        check(gui.first(Material.IRON_INGOT) == 3 && gui.firstEmpty() == 0, "gui first & firstEmpty");
        check(gui.first(plain2) == 12, "gui first(ItemStack) matching patched");
        var addLeft = gui.addItem(new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 60));
        check(addLeft.isEmpty() && gui.getItem(3).getAmount() == 64 && gui.getItem(7).getAmount() == 26, "gui addItem partial merge");
        var remLeft = gui.removeItem(new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 70));
        check(remLeft.isEmpty() && gui.getItem(3) == null && gui.getItem(7).getAmount() == 20, "gui removeItem");
        gui.remove(Material.IRON_INGOT);
        check(!gui.contains(Material.IRON_INGOT), "gui remove(Material)");
        record(gui.firstEmpty());
        record(gui.first(plain2));

        // 3. CraftRegistry reverse lookup parity (Biome, Sound, Enchantment, Attribute, PotionEffectType)
        for (int i = 0; i < 4; i++) {
            var b = org.bukkit.craftbukkit.block.CraftBiome.minecraftHolderToBukkit(level.getBiome(new BlockPos(0, 64, 0)));
            var s = org.bukkit.craftbukkit.CraftSound.minecraftToBukkit(net.minecraft.sounds.SoundEvents.EXPERIENCE_ORB_PICKUP);
            var a = org.bukkit.craftbukkit.attribute.CraftAttribute.minecraftHolderToBukkit(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH);
            var e = org.bukkit.craftbukkit.potion.CraftPotionEffectType.minecraftHolderToBukkit(net.minecraft.world.effect.MobEffects.SPEED);
            check(b != null && s != null && a != null && e != null, "CraftRegistry reverse lookup");
            record(b.getKey().hashCode() ^ s.getKey().hashCode() ^ a.getKey().hashCode() ^ e.getKey().hashCode());
        }

        // 4. CraftBlock.setType fast path + non-block Material exception + CraftBlockData.fromData
        Block tb = world.getBlockAt(48, 64, 30);
        tb.setType(Material.OAK_STAIRS, false);
        check(tb.getType() == Material.OAK_STAIRS && tb.getBlockData() instanceof org.bukkit.block.data.type.Stairs, "setType + fromData");
        String nonBlockEx = "none";
        try {
            tb.setType(Material.DIAMOND, false);
        } catch (RuntimeException ex) {
            nonBlockEx = ex.getClass().getName();
        }
        check(!nonBlockEx.equals("none"), "setType non-block throws");
        tb.setType(Material.AIR, false);
        record(nonBlockEx.hashCode());

        // 5. ServerLevel.sendParticles (0 players -> 0 sent) + SpigotTimings ClassValue populates public map
        int sent = level.sendParticles(net.minecraft.core.particles.ParticleTypes.FLAME, 0.5, 65.5, 0.5, 5, 0.1, 0.1, 0.1, 0.01);
        check(sent == 0, "sendParticles with 0 players");
        Pig tp = world.spawn(new Location(world, 48.5, 65.0, 30.5), Pig.class, p -> { p.setAdult(); p.setAI(false); });
        var nmsPig = ((CraftEntity) tp).getHandle();
        var pigTiming = org.bukkit.craftbukkit.SpigotTimings.getEntityTimings(nmsPig);
        check(pigTiming != null && org.bukkit.craftbukkit.SpigotTimings.entityTypeTimingMap.get(nmsPig.getClass().getName()) == pigTiming, "SpigotTimings map parity");
        tp.remove();
        record(sent);
    }

    private void runChecks() {
        heightmaps();
        blockContacts();
        blockEffects();
        entityPhysicsParity();
        mobAiAndFluidParity();
        ticksRedstoneExplosionsParity();
        craftBukkitSpigotParity();
        structuresAndSerializationParity();
        lightingDecreaseAndTreeParity();
        aiPathPhysicsLiveParity();
        recipesHoppersWorldBorderLiveParity();
        networkCraftBukkitLiveParity();
        for (var existing : world.getNearbyEntities(new Location(world, 0, -60, 0), 4, 4, 4)) {
            if (!(existing instanceof org.bukkit.entity.Player)) existing.remove();
        }
        Pig a = world.spawn(new Location(world, -0.25, -60, -0.25), Pig.class, p -> p.setAdult());
        Pig b = world.spawn(new Location(world, 0.25, -60, -0.25), Pig.class, p -> p.setAdult());
        collision(a, b);
        Block input = world.getBlockAt(-9, 70, -1);
        for (int x = -9; x <= 3; x++) world.getBlockAt(x, 69, -1).setType(Material.STONE, false);
        for (int x = -8; x <= 3; x++) world.getBlockAt(x, 70, -1).setType(Material.REDSTONE_WIRE, true);
        pulse(input, 2);
        a.setRemainingAir(200);
        check(a.getRemainingAir() == 200, "initial air");
        checkThread(a);
        dynamicListeners(input);
        Bukkit.getPluginManager().registerEvents(this, this);
        a.setRemainingAir(201);
        check(a.getRemainingAir() == 200, "cancelled air");
        a.setRemainingAir(202);
        check(a.getRemainingAir() == 203 && air == 2, "modified air");
        limit = true;
        pulse(input, 1);
        check(redstone > 0 && observed == physics && filtered == physics, "listener order");
        limit = false;
        cancel = true;
        int before = filtered;
        world.getBlockAt(-18, 70, -1).setType(Material.STONE, true);
        check(filtered == before && physics > before && physics == observed, "ignoreCancelled");
        cancel = false;
        pulse(input, 2);
        HandlerList.unregisterAll((Listener) this);
        int calls = physics + redstone;
        a.setRemainingAir(201);
        pulse(input, 2);
        check(air == 2 && a.getRemainingAir() == 201 && calls == physics + redstone, "unregistration");

        int repeats = Integer.getInteger("probe.pulses", 0);
        if (repeats > 0) {
            boolean listen = Boolean.getBoolean("probe.listen");
            if (listen) Bukkit.getPluginManager().registerEvents(this, this);
            pulse(input, 512);
            int p = physics, r = redstone;
            long startBytes = bean.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            pulse(input, repeats);
            long nanos = System.nanoTime() - start;
            long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
            check((physics > p && redstone > r) == listen, "listener state");
            getLogger().info("PULSES listen=" + listen + " count=" + repeats + " ns=" + nanos +
                    " bytes=" + bytes + " physics=" + (physics - p) + " redstone=" + (redstone - r));
        }
        try {
            // Compare this file between servers to find where their traces differ.
            java.nio.file.Files.writeString(java.nio.file.Path.of("trace.txt"), recorded);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        getLogger().info("GAMEPLAY_OK trace=" + Long.toHexString(trace) + " physics=" + physics +
                " redstone=" + redstone + " air=" + air);
        Bukkit.shutdown();
    }

    @SuppressWarnings("unchecked")
    private static net.minecraft.core.Holder<net.minecraft.world.entity.ai.village.poi.PoiType> resolvePoiType(
            net.minecraft.core.RegistryAccess access, Object raw) {
        if (raw instanceof net.minecraft.core.Holder<?> h) {
            return (net.minecraft.core.Holder<net.minecraft.world.entity.ai.village.poi.PoiType>) h;
        }
        return access.lookupOrThrow(net.minecraft.core.registries.Registries.POINT_OF_INTEREST_TYPE)
                .getOrThrow((net.minecraft.resources.ResourceKey<net.minecraft.world.entity.ai.village.poi.PoiType>) raw);
    }

    private static net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate loadStructureTemplate(
            net.minecraft.core.HolderGetter<net.minecraft.world.level.block.Block> blocks,
            net.minecraft.nbt.CompoundTag tag) {
        try {
            Class<net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate> cls =
                    net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.class;
            java.lang.reflect.Method loadM = cls.getMethod("load", net.minecraft.core.HolderGetter.class, net.minecraft.nbt.CompoundTag.class);
            if (java.lang.reflect.Modifier.isStatic(loadM.getModifiers())) {
                return (net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate) loadM.invoke(null, blocks, tag);
            }
            var ctor = cls.getDeclaredConstructor();
            ctor.setAccessible(true);
            var tpl = ctor.newInstance();
            loadM.invoke(tpl, blocks, tag);
            return tpl;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int verifyEnvAttributeParityCompat(net.minecraft.server.level.ServerLevel level, BlockPos bp) {
        try {
            java.lang.reflect.Field f = net.minecraft.world.attribute.EnvironmentAttributes.class.getField("NATURAL_MOB_SPAWNS");
            net.minecraft.world.attribute.EnvironmentAttribute attr = (net.minecraft.world.attribute.EnvironmentAttribute) f.get(null);
            Object spawnsPos = level.environmentAttributes().getValue(attr, bp);
            Object spawnsVec = level.environmentAttributes().getValue(attr, net.minecraft.world.phys.Vec3.atCenterOf(bp));
            check(spawnsPos.equals(spawnsVec), "EnvironmentAttributeSystem BlockPos vs Vec3 parity");
            Object weighted = spawnsPos.getClass().getMethod("getMobsToSpawn", net.minecraft.world.entity.MobCategory.class)
                    .invoke(spawnsPos, net.minecraft.world.entity.MobCategory.MONSTER);
            java.util.List<?> unwrapped = (java.util.List<?>) weighted.getClass().getMethod("unwrap").invoke(weighted);
            return unwrapped.size();
        } catch (NoSuchFieldException ignored) {
            // MC 26.2 does not define NATURAL_MOB_SPAWNS; verify BlockPos vs Vec3 parity on FOG_COLOR
            var fogPos = level.environmentAttributes().getValue(net.minecraft.world.attribute.EnvironmentAttributes.FOG_COLOR, bp);
            var fogVec = level.environmentAttributes().getValue(net.minecraft.world.attribute.EnvironmentAttributes.FOG_COLOR, net.minecraft.world.phys.Vec3.atCenterOf(bp));
            check(java.util.Objects.equals(fogPos, fogVec), "EnvironmentAttributeSystem BlockPos vs Vec3 parity");
            return fogPos != null ? fogPos.hashCode() : 0;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static net.minecraft.world.level.NaturalSpawner.SpawnState createSpawnStateCompat(
            int spawnableChunkCount,
            net.minecraft.server.level.ServerLevel level,
            net.minecraft.world.level.NaturalSpawner.ChunkGetter chunkGetter,
            net.minecraft.world.level.LocalMobCapCalculator localCap) {
        try {
            try {
                java.lang.reflect.Method m = net.minecraft.world.level.NaturalSpawner.class.getMethod(
                        "createState", int.class, net.minecraft.server.level.ServerLevel.class,
                        net.minecraft.world.level.NaturalSpawner.ChunkGetter.class,
                        net.minecraft.world.level.LocalMobCapCalculator.class);
                return (net.minecraft.world.level.NaturalSpawner.SpawnState) m.invoke(null, spawnableChunkCount, level, chunkGetter, localCap);
            } catch (NoSuchMethodException ignored) {
                java.lang.reflect.Method m = net.minecraft.world.level.NaturalSpawner.class.getMethod(
                        "createState", int.class, Iterable.class,
                        net.minecraft.world.level.NaturalSpawner.ChunkGetter.class,
                        net.minecraft.world.level.LocalMobCapCalculator.class);
                return (net.minecraft.world.level.NaturalSpawner.SpawnState) m.invoke(null, spawnableChunkCount, level.getAllEntities(), chunkGetter, localCap);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager getStructureTemplateManagerCompat(
            net.minecraft.server.level.ServerLevel level) {
        try {
            try {
                return (net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager)
                        net.minecraft.server.level.ServerLevel.class.getMethod("getStructureTemplateManager").invoke(level);
            } catch (NoSuchMethodException ignored) {
                return (net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager)
                        net.minecraft.server.level.ServerLevel.class.getMethod("getStructureManager").invoke(level);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static net.minecraft.world.level.levelgen.structure.Structure.GenerationContext createGenerationContextCompat(
            net.minecraft.core.RegistryAccess regAccess,
            net.minecraft.world.level.chunk.ChunkGenerator chunkGen,
            net.minecraft.world.level.biome.BiomeSource biomeSource,
            net.minecraft.world.level.levelgen.RandomState randomState,
            net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager tplMgr,
            long seed,
            net.minecraft.world.level.ChunkPos chunkPos,
            net.minecraft.world.level.LevelHeightAccessor heightAccessor,
            java.util.function.Predicate<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> validBiome) {
        try {
            Class<net.minecraft.world.level.levelgen.structure.Structure.GenerationContext> cls =
                    net.minecraft.world.level.levelgen.structure.Structure.GenerationContext.class;
            for (Class<?> accessType : new Class<?>[]{net.minecraft.core.HolderGetter.Provider.class, net.minecraft.core.RegistryAccess.class}) {
                try {
                    java.lang.reflect.Constructor<net.minecraft.world.level.levelgen.structure.Structure.GenerationContext> ctor10 =
                            cls.getConstructor(
                                    accessType,
                                    net.minecraft.world.level.chunk.ChunkGenerator.class,
                                    net.minecraft.world.level.biome.BiomeSource.class,
                                    net.minecraft.world.level.biome.Climate.Sampler.class,
                                    net.minecraft.world.level.levelgen.RandomState.class,
                                    net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager.class,
                                    long.class,
                                    net.minecraft.world.level.ChunkPos.class,
                                    net.minecraft.world.level.LevelHeightAccessor.class,
                                    java.util.function.Predicate.class);
                    return ctor10.newInstance(regAccess, chunkGen, biomeSource, createClimateSamplerCompat(randomState),
                            randomState, tplMgr, seed, chunkPos, heightAccessor, validBiome);
                } catch (NoSuchMethodException ignored) {}
            }
            java.lang.reflect.Constructor<net.minecraft.world.level.levelgen.structure.Structure.GenerationContext> ctor9 =
                    cls.getConstructor(
                            net.minecraft.core.RegistryAccess.class,
                            net.minecraft.world.level.chunk.ChunkGenerator.class,
                            net.minecraft.world.level.biome.BiomeSource.class,
                            net.minecraft.world.level.levelgen.RandomState.class,
                            net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager.class,
                            long.class,
                            net.minecraft.world.level.ChunkPos.class,
                            net.minecraft.world.level.LevelHeightAccessor.class,
                            java.util.function.Predicate.class);
            return ctor9.newInstance(regAccess, chunkGen, biomeSource,
                    randomState, tplMgr, seed, chunkPos, heightAccessor, validBiome);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static net.minecraft.world.level.biome.Climate.Sampler createClimateSamplerCompat(
            net.minecraft.world.level.levelgen.RandomState randomState) {
        try {
            try {
                Class<?> ctxCls = Class.forName("net.minecraft.world.level.levelgen.densityfunction.SamplerContext");
                Object emptyUncached = ctxCls.getField("EMPTY_UNCACHED").get(null);
                return (net.minecraft.world.level.biome.Climate.Sampler)
                        net.minecraft.world.level.levelgen.RandomState.class.getMethod("createClimateSampler", ctxCls)
                                .invoke(randomState, emptyUncached);
            } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                return (net.minecraft.world.level.biome.Climate.Sampler)
                        net.minecraft.world.level.levelgen.RandomState.class.getMethod("sampler").invoke(randomState);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static double getVisibilityPercentCompat(
            net.minecraft.world.entity.LivingEntity target,
            net.minecraft.server.level.ServerLevel level,
            net.minecraft.world.entity.Entity lookingEntity) {
        try {
            try {
                java.lang.reflect.Method m = net.minecraft.world.entity.LivingEntity.class.getMethod(
                        "getVisibilityPercent", net.minecraft.server.level.ServerLevel.class, net.minecraft.world.entity.Entity.class);
                return (Double) m.invoke(target, level, lookingEntity);
            } catch (NoSuchMethodException ignored) {
                java.lang.reflect.Method m = net.minecraft.world.entity.LivingEntity.class.getMethod(
                        "getVisibilityPercent", net.minecraft.world.entity.Entity.class);
                return (Double) m.invoke(target, lookingEntity);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
