package dev.pillowmc.test;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.InsideBlockEffectApplier.StepBasedCollector;
import net.minecraft.world.entity.InsideBlockEffectType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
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
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Team;

/** Identical plugin for both servers, including listener changes within one tick. */
public final class VerifyGameplay extends JavaPlugin implements Listener {
    private final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private long trace = 1;
    private int physics, redstone, filtered, observed, air;
    private boolean cancel, limit;
    private World world;

    private void record(int value) { trace = trace * 1000003 + value; }
    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    @Override public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            world = Bukkit.getWorlds().getFirst();
            for (int x = -2; x <= 1; x++) for (int z = -1; z <= 0; z++) world.setChunkForceLoaded(x, z, true);
            Bukkit.getScheduler().runTaskLater(this, this::runChecks, 10L);
        });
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
        Pig pig = world.spawn(new Location(world, -16, 80, 0), Pig.class);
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
        Pig pig = world.spawn(new Location(world, 4, -60, 4), Pig.class);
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
        Pig probe = world.spawn(new Location(world, -14.0, 64.0, 14.5), Pig.class, p -> p.setAI(false));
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
        Pig walled = world.spawn(new Location(world, -9.5, 64.0, 14.5), Pig.class, p -> p.setAI(false));
        check(((CraftEntity) walled).getHandle().isInWall(), "walled pig isInWall");
        check(!nmsProbe.isInWall(), "open pig !isInWall");
        record(nmsProbe.getBlockPosBelowThatAffectsMyMovement().getY());

        // 5. ItemEntity & ExperienceOrb merge parity (tick 4x synchronously via tick())
        Location dropLoc = new Location(world, -10.5, 65.0, 10.5);
        world.getBlockAt(-11, 64, 10).setType(Material.STONE, false);
        Item i1 = world.dropItem(dropLoc, new org.bukkit.inventory.ItemStack(Material.COBBLESTONE, 20));
        Item i2 = world.dropItem(dropLoc, new org.bukkit.inventory.ItemStack(Material.COBBLESTONE, 20));
        Item i3 = world.dropItem(dropLoc, new org.bukkit.inventory.ItemStack(Material.DIAMOND, 5));
        i1.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        i2.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        i3.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        for (int t = 0; t < 4; t++) {
            ((CraftEntity) i1).getHandle().tick();
            ((CraftEntity) i2).getHandle().tick();
            ((CraftEntity) i3).getHandle().tick();
        }
        int cobbleTotal = (i1.isValid() ? i1.getItemStack().getAmount() : 0) + (i2.isValid() ? i2.getItemStack().getAmount() : 0);
        check(cobbleTotal == 40 && i3.isValid() && i3.getItemStack().getAmount() == 5, "item merge parity");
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

    private void runChecks() {
        heightmaps();
        blockContacts();
        blockEffects();
        entityPhysicsParity();
        Pig a = world.spawn(new Location(world, -0.25, -60, -0.25), Pig.class);
        Pig b = world.spawn(new Location(world, 0.25, -60, -0.25), Pig.class);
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
        getLogger().info("GAMEPLAY_OK trace=" + Long.toHexString(trace) + " physics=" + physics +
                " redstone=" + redstone + " air=" + air);
        Bukkit.shutdown();
    }
}
