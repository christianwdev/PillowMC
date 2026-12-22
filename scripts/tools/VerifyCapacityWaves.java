package dev.pillowmc.test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.pathfinder.Path;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Hopper;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.util.CraftMagicNumbers;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.inventory.BrewerInventory;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.loot.LootTables;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/** Stock-vs-PillowMC parity verifier for 40-player capacity optimization waves (Waves A-D). */
public final class VerifyCapacityWaves extends JavaPlugin implements Listener {

    private final List<String> moveTrace = new ArrayList<>();
    private final List<String> physicsTrace = new ArrayList<>();
    private Block physicsMutateTarget;

    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            org.bukkit.World world = Bukkit.getWorlds().getFirst();
            for (int cx = 1; cx <= 11; cx++) {
                for (int cz = 0; cz <= 2; cz++) {
                    world.setChunkForceLoaded(cx, cz, true);
                    world.getChunkAt(cx, cz).getEntities();
                }
            }
            Bukkit.getScheduler().runTaskLater(this, () -> verifyWhenTicking(world, 600), 20L);
        });
    }

    /** Entities placed in a chunk that isn't ticking yet can't be found or pushed, and a busy machine may need more than 20 ticks. */
    private void verifyWhenTicking(org.bukkit.World world, int ticksLeft) {
        for (int cx = 1; cx <= 11; cx++) {
            for (int cz = 0; cz <= 2; cz++) {
                if (ticksLeft > 0 && world.getChunkAt(cx, cz).getLoadLevel() != org.bukkit.Chunk.LoadLevel.ENTITY_TICKING) {
                    Bukkit.getScheduler().runTaskLater(this, () -> verifyWhenTicking(world, ticksLeft - 1), 1L);
                    return;
                }
            }
        }
        try {
            String hash = verify();
            getLogger().info("CAPACITY_WAVES_OK " + hash);
        } finally {
            Bukkit.shutdown();
        }
    }

    @EventHandler
    public void onMove(InventoryMoveItemEvent event) {
        InventoryHolder src = event.getSource().getHolder();
        InventoryHolder dst = event.getDestination().getHolder();
        String srcName = src == null ? "null" : src.getClass().getSimpleName();
        String dstName = dst == null ? "null" : dst.getClass().getSimpleName();
        moveTrace.add(srcName + "->" + dstName + ":" + event.getDestination().getClass().getSimpleName()
                + ":" + event.getItem().getType().name() + "x" + event.getItem().getAmount());
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onPhysicsLow(BlockPhysicsEvent event) {
        if (physicsMutateTarget != null && event.getBlock().equals(physicsMutateTarget)) {
            Material before = event.getBlock().getType();
            Material changed = event.getChangedType();
            event.getBlock().setType(Material.DIAMOND_BLOCK, false);
            Material after = event.getBlock().getType();
            physicsTrace.add("LOW:" + before + ":" + changed + ":" + after);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPhysicsHigh(BlockPhysicsEvent event) {
        if (physicsMutateTarget != null && event.getBlock().equals(physicsMutateTarget)) {
            physicsTrace.add("HIGH:" + event.getBlock().getType() + ":" + event.getChangedType());
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void tickHopper(ServerLevel level, HopperBlockEntity hopper, int ticks) {
        BlockPos pos = hopper.getBlockPos();
        for (int i = 0; i < ticks; i++) {
            HopperBlockEntity.pushItemsTick(level, pos, level.getBlockState(pos), hopper);
        }
    }

    private String verify() {
        CraftWorld world = (CraftWorld) Bukkit.getWorlds().getFirst();
        ServerLevel level = world.getHandle();
        StringBuilder out = new StringBuilder();

        // 1. Container snapshot parity across all 6 fast-cloned container types + edge cases
        Material[] containers = {
            Material.HOPPER, Material.BARREL, Material.CHEST,
            Material.TRAPPED_CHEST, Material.DISPENSER, Material.DROPPER
        };
        NamespacedKey pdcKey = new NamespacedKey(this, "tag");
        for (int idx = 0; idx < containers.length; idx++) {
            Block b = world.getBlockAt(20 + idx * 3, 120, 20);
            b.setType(containers[idx], false);
            Container c = (Container) b.getState();
            c.getSnapshotInventory().setItem(0, new ItemStack(Material.COBBLESTONE, 17));
            c.getSnapshotInventory().setItem(2, new ItemStack(Material.IRON_INGOT, 5));
            c.getPersistentDataContainer().set(pdcKey, PersistentDataType.STRING, "v" + idx);
            c.update();

            // Fresh snapshot + isolation check
            CraftBlockEntityState<?> snap = (CraftBlockEntityState<?>) b.getState();
            CompoundTag snapNbt = snap.getSnapshotNBT();
            out.append("C").append(idx).append("=").append(snapNbt.toString()).append('\n');

            // Mutate live inventory and live PDC; snapshot must remain untouched
            ((Container) b.getState()).getInventory().setItem(0, new ItemStack(Material.GOLD_INGOT, 3));
            Container live2 = (Container) b.getState();
            live2.getPersistentDataContainer().set(pdcKey, PersistentDataType.STRING, "mutated");
            live2.update();

            Container snapC = (Container) snap;
            check(snapC.getSnapshotInventory().getItem(0).getType() == Material.COBBLESTONE
                    && snapC.getSnapshotInventory().getItem(0).getAmount() == 17, "snapshot item isolated " + idx);
            check("v".concat(Integer.toString(idx)).equals(snap.getPersistentDataContainer().get(pdcKey, PersistentDataType.STRING)),
                    "snapshot pdc isolated " + idx);

            // Edge cases: custom name, lock, loot table, enchanted item
            Container edge = (Container) b.getState();
            edge.setCustomName("Box-" + idx);
            edge.setLock("Key-" + idx);
            ItemStack sword = new ItemStack(Material.DIAMOND_SWORD, 1);
            ItemMeta meta = sword.getItemMeta();
            meta.setDisplayName("Blade-" + idx);
            meta.addEnchant(Enchantment.SHARPNESS, 3, true);
            sword.setItemMeta(meta);
            edge.getSnapshotInventory().setItem(1, sword);
            edge.update();
            CraftBlockEntityState<?> edgeRead = (CraftBlockEntityState<?>) b.getState();
            out.append("E").append(idx).append("=").append(edgeRead.getSnapshotNBT().toString()).append('\n');

            if (edgeRead instanceof org.bukkit.loot.Lootable lootable) {
                lootable.setLootTable(LootTables.SIMPLE_DUNGEON.getLootTable());
                lootable.setSeed(12345L + idx);
                edgeRead.update();
                CraftBlockEntityState<?> lootRead = (CraftBlockEntityState<?>) b.getState();
                out.append("L").append(idx).append("=").append(lootRead.getSnapshotNBT().toString()).append('\n');
            }
        }

        // 2. Hopper events across Barrel, Single Chest, Double Chest, Furnace, Brewing Stand, and StorageMinecart
        Bukkit.getPluginManager().registerEvents(this, this);
        try {
            // 2a. Hopper -> Barrel
            setupHopperPair(world, level, 60, 120, 20, Material.BARREL, new ItemStack(Material.STONE, 2));
            // 2b. Hopper -> Single Chest
            setupHopperPair(world, level, 64, 120, 20, Material.CHEST, new ItemStack(Material.STONE, 2));
            // 2c. Hopper -> Double Chest
            Block dc1 = world.getBlockAt(68, 119, 20);
            Block dc2 = world.getBlockAt(69, 119, 20);
            dc1.setType(Material.CHEST, false);
            dc2.setType(Material.CHEST, false);
            org.bukkit.block.data.type.Chest d1 = (org.bukkit.block.data.type.Chest) dc1.getBlockData();
            org.bukkit.block.data.type.Chest d2 = (org.bukkit.block.data.type.Chest) dc2.getBlockData();
            d1.setType(org.bukkit.block.data.type.Chest.Type.LEFT);
            d2.setType(org.bukkit.block.data.type.Chest.Type.RIGHT);
            dc1.setBlockData(d1, false);
            dc2.setBlockData(d2, false);
            Block dh = world.getBlockAt(68, 120, 20);
            dh.setType(Material.HOPPER, false);
            ((Hopper) dh.getState()).getInventory().setItem(0, new ItemStack(Material.DIRT, 2));
            tickHopper(level, (HopperBlockEntity) level.getBlockEntity(new BlockPos(68, 120, 20)), 1);
            check(((Chest) dc1.getState()).getInventory().getHolder() instanceof DoubleChest, "double chest holder");

            // 2d. Hopper -> Furnace & Brewing Stand
            setupHopperPair(world, level, 74, 120, 20, Material.FURNACE, new ItemStack(Material.RAW_IRON, 2));
            setupHopperPair(world, level, 78, 120, 20, Material.BREWING_STAND, new ItemStack(Material.NETHER_WART, 2));
            check(((Container) world.getBlockAt(74, 119, 20).getState()).getInventory() instanceof FurnaceInventory, "furnace inv");
            check(((Container) world.getBlockAt(78, 119, 20).getState()).getInventory() instanceof BrewerInventory, "brewer inv");

            // 2e. Hopper sucking from StorageMinecart (tests EntitySection containerEntities index)
            Block mh = world.getBlockAt(84, 120, 20);
            world.getBlockAt(84, 121, 20).setType(Material.AIR, false);
            mh.setType(Material.HOPPER, false);
            StorageMinecart cart = (StorageMinecart) world.spawnEntity(new Location(world, 84.5, 121.0, 20.5), EntityType.CHEST_MINECART);
            cart.getInventory().setItem(0, new ItemStack(Material.GOLD_INGOT, 3));
            HopperBlockEntity mhNms = (HopperBlockEntity) level.getBlockEntity(new BlockPos(84, 120, 20));
            tickHopper(level, mhNms, 1);
            check(mhNms.getItem(0).getCount() == 1, "minecart suck failed: " + mhNms.getItem(0));
            cart.remove();
            check(HopperBlockEntity.getContainerAt(level, new BlockPos(84, 121, 20)) == null,
                    "minecart container still visible after removal");
            tickHopper(level, mhNms, 9);
            out.append("MC=").append(mhNms.getItem(0)).append('\n');

            // 3. CraftBlock version-validated cache invalidation mid-BlockPhysicsEvent
            Block phys = world.getBlockAt(100, 120, 20);
            phys.setType(Material.SAND, false);
            physicsMutateTarget = phys;
            world.getBlockAt(100, 120, 21).setType(Material.STONE, true);
            physicsMutateTarget = null;
            check(physicsTrace.size() >= 2, "physics listeners did not fire: " + physicsTrace);
            check(physicsTrace.get(0).equals("LOW:SAND:SAND:DIAMOND_BLOCK"), "LOW physics mismatch: " + physicsTrace.get(0));
            check(physicsTrace.get(1).equals("HIGH:DIAMOND_BLOCK:SAND"), "HIGH physics saw stale CraftBlock cache: " + physicsTrace.get(1));
        } finally {
            HandlerList.unregisterAll((Listener) this);
        }

        // 4. CraftMagicNumbers fast lookups (normal, legacy, null)
        check(CraftMagicNumbers.getMaterial((net.minecraft.world.level.block.Block) null) == null, "null block");
        check(CraftMagicNumbers.getBlock((Material) null) == null, "null mat block");
        check(CraftMagicNumbers.getItem((Material) null) == null, "null mat item");
        check(CraftMagicNumbers.getMaterial(Blocks.REDSTONE_WIRE) == Material.REDSTONE_WIRE, "redstone wire mat");
        check(CraftMagicNumbers.getBlock(Material.HOPPER) == Blocks.HOPPER, "hopper block");

        // 5. ServerLevel.sendBlockUpdated active-path spatial buckets (short path + long path)
        for (int x = 120; x <= 165; x++) {
            for (int z = 18; z <= 22; z++) {
                world.getBlockAt(x, 119, z).setType(Material.STONE, false);
                world.getBlockAt(x, 120, z).setType(Material.AIR, false);
                world.getBlockAt(x, 121, z).setType(Material.AIR, false);
            }
        }
        org.bukkit.entity.Pig pig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 122.5, 120.0, 20.5), EntityType.PIG);
        Pig nmsPig = ((org.bukkit.craftbukkit.entity.CraftPig) pig).getHandle();
        nmsPig.setOnGround(true);
        PathNavigation nav = nmsPig.getNavigation();
        Path shortPath = nav.createPath(new BlockPos(130, 120, 20), 0);
        check(shortPath != null && nav.moveTo(shortPath, 1.0D), "short path setup");
        // Block the path -> sendBlockUpdated must flag recomputation
        world.getBlockAt(126, 120, 20).setType(Material.STONE, true);
        boolean recomputedShort = !nav.shouldRecomputePath(new BlockPos(126, 120, 20));
        check(recomputedShort, "short path was not invalidated by sendBlockUpdated");

        // Long path (> 20 nodes) -> longActivePathNavigations fallback
        world.getBlockAt(126, 120, 20).setType(Material.AIR, false);
        nav.stop();
        nmsPig.setOnGround(true);
        Path longPath = nav.createPath(new BlockPos(155, 120, 20), 0, 48);
        check(longPath != null && longPath.getNodeCount() > 20 && nav.moveTo(longPath, 1.0D), "long path setup");
        world.getBlockAt(140, 120, 20).setType(Material.STONE, true);
        boolean recomputedLong = !nav.shouldRecomputePath(new BlockPos(140, 120, 20));
        check(recomputedLong, "long path was not invalidated by sendBlockUpdated");

        // Same-world teleport of short-path mob must promote bucket so midpoint updates still invalidate
        world.getBlockAt(140, 120, 20).setType(Material.AIR, false);
        nav.stop();
        nmsPig.setOnGround(true);
        Path tpShort = nav.createPath(new BlockPos(130, 120, 20), 0);
        check(tpShort != null && nav.moveTo(tpShort, 1.0D), "tp short path setup");
        pig.teleport(new Location(world, 122.5 + 80.0, 120.0, 20.5));
        // Midpoint between (202.5, 120, 20.5) and end (130, 120, 20) is ~(166, 120, 20) -> outside 32-block bucket of end!
        world.getBlockAt(166, 120, 20).setType(Material.STONE, true);
        check(!nav.shouldRecomputePath(new BlockPos(166, 120, 20)), "teleported short path was not invalidated");
        world.getBlockAt(166, 120, 20).setType(Material.AIR, false);
        pig.teleport(new Location(world, 122.5, 120.0, 20.5));

        // Null safety for CraftBlockStates.createNewTileEntity(null)
        check(org.bukkit.craftbukkit.block.CraftBlockStates.createNewTileEntity(null) == null, "null tile entity");

        // 6. LivingEntity collidable + collidableExemptions parity
        org.bukkit.entity.Pig pig2 = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 122.5, 120.0, 20.5), EntityType.PIG);
        net.minecraft.world.entity.LivingEntity nmsPig2 = ((org.bukkit.craftbukkit.entity.CraftPig) pig2).getHandle();
        boolean c1 = nmsPig.canCollideWithBukkit(nmsPig2);
        pig.setCollidable(false);
        boolean c2 = nmsPig.canCollideWithBukkit(nmsPig2);
        pig.getCollidableExemptions().add(pig2.getUniqueId());
        boolean c3 = nmsPig.canCollideWithBukkit(nmsPig2);
        pig.setCollidable(true);
        boolean c4 = nmsPig.canCollideWithBukkit(nmsPig2);
        out.append("COLLIDE=").append(c1).append(',').append(c2).append(',').append(c3).append(',').append(c4).append('\n');
        pig.remove();
        pig2.remove();

        // 7. SimulationChunkTracker level consistency + Wave H section special counts & PlayerChunkSender bloom parity
        ChunkPos cp = new ChunkPos(7, 1);
        out.append("SIM=").append(level.getChunkSource().chunkMap.getDistanceManager().inBlockTickingRange(cp.pack())).append('\n');

        // 8. Wave H: section special block counts (signal, direct signal, large collision, comparator) across add/remove/noop
        Block rb = world.getBlockAt(160, 120, 40);
        Block adj = world.getBlockAt(161, 120, 40);
        Block cmp = world.getBlockAt(162, 120, 40);
        rb.setType(Material.AIR, false);
        adj.setType(Material.AIR, false);
        cmp.setType(Material.AIR, false);
        boolean s0 = level.hasNeighborSignal(new BlockPos(161, 120, 40));
        rb.setType(Material.REDSTONE_BLOCK, false);
        rb.setType(Material.REDSTONE_BLOCK, false); // no-op write
        boolean s1 = level.hasNeighborSignal(new BlockPos(161, 120, 40));
        rb.setType(Material.AIR, false);
        boolean s2 = level.hasNeighborSignal(new BlockPos(161, 120, 40));
        // Comparator update parity
        adj.setType(Material.BARREL, false);
        cmp.setType(Material.COMPARATOR, false);
        ((org.bukkit.block.Barrel) adj.getState()).getInventory().setItem(0, new ItemStack(Material.STONE, 64));
        level.updateNeighbourForOutputSignal(new BlockPos(161, 120, 40), Blocks.BARREL);
        // Large collision shape (fence) toggle parity
        Block fence = world.getBlockAt(160, 120, 44);
        fence.setType(Material.OAK_FENCE, false);
        boolean fc1 = level.noCollision(new net.minecraft.world.phys.AABB(160.2, 121.1, 44.2, 160.8, 121.4, 44.8));
        fence.setType(Material.AIR, false);
        boolean fc2 = level.noCollision(new net.minecraft.world.phys.AABB(160.2, 121.1, 44.2, 160.8, 121.4, 44.8));
        adj.setType(Material.AIR, false);
        cmp.setType(Material.AIR, false);
        out.append("SECCOUNT=").append(s0).append(',').append(s1).append(',').append(s2).append(',').append(fc1).append(',').append(fc2).append('\n');

        // 9. Wave H/I: PlayerChunkSender 4096-bit bloom filter across >768 threshold (plus stock LevelChunk overload)
        net.minecraft.server.network.PlayerChunkSender pcs = new net.minecraft.server.network.PlayerChunkSender(false);
        net.minecraft.world.level.chunk.LevelChunk c0 = level.getChunk(0, 0);
        pcs.markChunkPendingToSend(c0);
        check(pcs.isPending(c0.getPos().pack()), "PlayerChunkSender LevelChunk pending");
        check(!pcs.isPending(ChunkPos.pack(999, 999)), "PlayerChunkSender non-pending");
        try {
            java.lang.reflect.Method markPos = net.minecraft.server.network.PlayerChunkSender.class
                    .getMethod("markChunkPendingToSend", ChunkPos.class);
            net.minecraft.server.network.PlayerChunkSender pcs2 = new net.minecraft.server.network.PlayerChunkSender(false);
            for (int i = 0; i < 800; i++) {
                markPos.invoke(pcs2, new ChunkPos(i - 400, i * 3 - 1000));
            }
            int pendingHits = 0, pendingMisses = 0;
            for (int i = 0; i < 800; i++) {
                if (pcs2.isPending(ChunkPos.pack(i - 400, i * 3 - 1000))) pendingHits++;
                if (pcs2.isPending(ChunkPos.pack(i + 5000, i - 5000))) pendingMisses++;
            }
            check(pendingHits == 800 && pendingMisses == 0, "PlayerChunkSender bloom mismatch: " + pendingHits + "/" + pendingMisses);
        } catch (NoSuchMethodException ignored) {
            // Stock Spigot only exposes markChunkPendingToSend(LevelChunk)
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        out.append("PCS=").append(pcs.isPending(c0.getPos().pack())).append('\n');

        // 10. Wave I: BlockCollisions across y%16==0 section boundary (floor y=127, entity at y=128.0) + large collision shape
        for (int x = 168; x <= 172; x++) {
            for (int z = 40; z <= 44; z++) {
                world.getBlockAt(x, 127, z).setType(Material.STONE, false);
                world.getBlockAt(x, 128, z).setType(Material.AIR, false);
                world.getBlockAt(x, 129, z).setType(Material.AIR, false);
            }
        }
        org.bukkit.entity.Pig boundaryPig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 170.5, 128.0, 42.5), EntityType.PIG);
        Pig nmsBoundaryPig = ((org.bukkit.craftbukkit.entity.CraftPig) boundaryPig).getHandle();
        nmsBoundaryPig.move(net.minecraft.world.entity.MoverType.SELF, new net.minecraft.world.phys.Vec3(0.2, -0.1, 0.2));
        BlockPos sup1 = nmsBoundaryPig.mainSupportingBlockPos.orElse(null);
        // Place a fence at y=127 (large collision shape reaching y=128.5 into section 8!)
        world.getBlockAt(171, 127, 42).setType(Material.OAK_FENCE, false);
        nmsBoundaryPig.setPos(170.5, 128.0, 42.5);
        nmsBoundaryPig.move(net.minecraft.world.entity.MoverType.SELF, new net.minecraft.world.phys.Vec3(0.6, 0.0, 0.0));
        double blockedX = Math.round(nmsBoundaryPig.getX() * 1000.0) / 1000.0;
        boundaryPig.remove();
        for (int x = 168; x <= 172; x++) {
            for (int z = 40; z <= 44; z++) {
                world.getBlockAt(x, 127, z).setType(Material.AIR, false);
            }
        }
        out.append("BOUNDARY=").append(sup1).append(',').append(blockedX).append('\n');

        // 11. Wave J: LivingEntity health sync (define/set/equiv-accessor/heal/damage/zero), PalettedContainer+LinearPalette shrink & negative-size read, ServerChunkCache post-purge ticket renewal, mounted vehicle & Entity chunkPos mirror
        org.bukkit.entity.Pig hpPig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 170.5, 130.0, 42.5), EntityType.PIG);
        Pig nmsHpPig = ((org.bukkit.craftbukkit.entity.CraftPig) hpPig).getHandle();
        float h0 = nmsHpPig.getHealth();
        nmsHpPig.setHealth(6.5F);
        float h1 = nmsHpPig.getHealth();
        // Equivalent EntityDataAccessor (same numeric ID, distinct instance) must update health mirror
        net.minecraft.network.syncher.EntityDataAccessor<Float> equivHealth =
                new net.minecraft.network.syncher.EntityDataAccessor<>(
                        net.minecraft.world.entity.LivingEntity.DATA_HEALTH_ID.id(),
                        net.minecraft.network.syncher.EntityDataSerializers.FLOAT);
        nmsHpPig.getEntityData().set(equivHealth, 4.25F);
        float hEq = nmsHpPig.getHealth();
        check(hEq == 4.25F, "Equivalent health accessor mismatch: " + hEq);
        nmsHpPig.heal(2.0F);
        float h2 = nmsHpPig.getHealth();
        nmsHpPig.hurtServer(level, level.damageSources().generic(), 1.5F);
        float hDmg = nmsHpPig.getHealth();
        nmsHpPig.setHealth(0.0F);
        float h3 = nmsHpPig.getHealth();
        boolean alive3 = nmsHpPig.isAlive();
        nmsHpPig.setPos(195.5, 130.0, 75.5);
        long movedChunk = nmsHpPig.chunkPosition().pack();
        try {
            java.lang.reflect.Field packedField = net.minecraft.world.entity.Entity.class.getField("pillowChunkPosPacked");
            check(packedField.getLong(nmsHpPig) == movedChunk, "pillowChunkPosPacked mismatch after setPos");
        } catch (NoSuchFieldException ignored) {
            // Stock Spigot does not declare pillowChunkPosPacked
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        // Mounted vehicle tracking parity (Pig riding a Boat inside force-loaded chunk (0, 0) so ChunkMap tracks it)
        world.setChunkForceLoaded(0, 0, true);
        level.getChunk(0, 0);
        level.entityManager.tick();
        org.bukkit.entity.Boat riderBoat = (org.bukkit.entity.Boat) world.spawnEntity(new Location(world, 8.5, 130.0, 8.5), EntityType.OAK_BOAT);
        org.bukkit.entity.Pig riderPig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 8.5, 130.0, 8.5), EntityType.PIG);
        net.minecraft.world.entity.Entity nmsBoat = ((org.bukkit.craftbukkit.entity.CraftEntity) riderBoat).getHandle();
        net.minecraft.world.entity.Entity nmsRider = ((org.bukkit.craftbukkit.entity.CraftEntity) riderPig).getHandle();
        boolean mounted = nmsRider.startRiding(nmsBoat, true, false);
        int indirectCount = 0;
        for (net.minecraft.world.entity.Entity ignoredRider : nmsBoat.getIndirectPassengers()) {
            indirectCount++;
        }
        check(mounted && indirectCount == 1, "Pig must mount Boat and appear in getIndirectPassengers: mounted=" + mounted + " count=" + indirectCount);
        Object boatTracker = level.getChunkSource().chunkMap.entityMap.get(nmsBoat.getId());
        check(boatTracker != null, "Boat must have an active ChunkMap.TrackedEntity");
        int mountedRange;
        try {
            java.lang.reflect.Method effRangeMethod = boatTracker.getClass().getDeclaredMethod("getEffectiveRange");
            effRangeMethod.setAccessible(true);
            mountedRange = (Integer) effRangeMethod.invoke(boatTracker);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        check(mountedRange > 0, "Mounted Boat getEffectiveRange() must be positive: " + mountedRange);
        nmsBoat.setPos(35.5, 130.0, 35.5);
        long boatChunk = nmsBoat.chunkPosition().pack();
        riderPig.remove();
        riderBoat.remove();
        hpPig.remove();
        // PalettedContainer 4-bit fast read after LinearPalette shrink (5 -> 2 states) and negative size
        net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.world.level.block.state.BlockState> pc4 =
                new net.minecraft.world.level.chunk.PalettedContainer<>(
                        Blocks.AIR.defaultBlockState(),
                        net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY));
        pc4.set(0, 0, 0, Blocks.AIR.defaultBlockState());
        pc4.set(1, 0, 0, Blocks.STONE.defaultBlockState());
        pc4.set(2, 0, 0, Blocks.DIRT.defaultBlockState());
        pc4.set(3, 0, 0, Blocks.SAND.defaultBlockState());
        pc4.set(4, 0, 0, Blocks.OAK_PLANKS.defaultBlockState());
        io.netty.buffer.ByteBuf rawBuf = io.netty.buffer.Unpooled.buffer();
        net.minecraft.network.FriendlyByteBuf fbuf = new net.minecraft.network.FriendlyByteBuf(rawBuf);
        pc4.write(fbuf);
        // Overwrite palette in-place via FriendlyByteBuf read with 2 entries, then check pc4.get(x, 0, 0) fast path
        io.netty.buffer.ByteBuf shrinkBuf = io.netty.buffer.Unpooled.buffer();
        net.minecraft.network.FriendlyByteBuf sfbuf = new net.minecraft.network.FriendlyByteBuf(shrinkBuf);
        sfbuf.writeByte(4); // bits
        sfbuf.writeVarInt(2); // palette size = 2
        sfbuf.writeVarInt(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState()));
        sfbuf.writeVarInt(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(Blocks.COBBLESTONE.defaultBlockState()));
        // 4096 entries * 4 bits = 256 longs: set slot 0 -> id 0, slot 1 -> id 1, slot 2 -> stale id 2
        long[] words = new long[256];
        words[0] = (0L) | (1L << 4) | (2L << 8);
        sfbuf.writeFixedSizeLongArray(words);
        pc4.read(sfbuf);
        boolean shrinkValid = pc4.get(0, 0, 0) == Blocks.AIR.defaultBlockState()
                && pc4.get(1, 0, 0) == Blocks.COBBLESTONE.defaultBlockState();
        boolean shrinkThrows = false;
        try {
            pc4.get(2, 0, 0);
        } catch (net.minecraft.world.level.chunk.MissingPaletteEntryException expected) {
            shrinkThrows = true;
        }
        // Negative palette size must also clear previous entries so fast read rejects index 0
        io.netty.buffer.ByteBuf negBuf = io.netty.buffer.Unpooled.buffer();
        net.minecraft.network.FriendlyByteBuf nfbuf = new net.minecraft.network.FriendlyByteBuf(negBuf);
        nfbuf.writeByte(4);
        nfbuf.writeVarInt(-1);
        nfbuf.writeFixedSizeLongArray(new long[256]);
        pc4.read(nfbuf);
        boolean negThrows = false;
        try {
            pc4.get(0, 0, 0);
        } catch (net.minecraft.world.level.chunk.MissingPaletteEntryException expected) {
            negThrows = true;
        }
        rawBuf.release();
        shrinkBuf.release();
        negBuf.release();
        // ServerChunkCache getChunk + double purgeStaleTickets (ticksLeft 1->0->-1 removes UNKNOWN) + evict 4-entry cache + getChunkNow + ticket renewal parity
        // Force-load (0, 0) so expiring UNKNOWN does not mark the chunk currentlyUnloading (MC 26.3 has no permanent spawn chunks)
        world.setChunkForceLoaded(0, 0, true);
        net.minecraft.server.level.ServerChunkCache scc = level.getChunkSource();
        long c00Key = ChunkPos.pack(0, 0);
        net.minecraft.world.level.chunk.LevelChunk c00a = (net.minecraft.world.level.chunk.LevelChunk) scc.getChunk(0, 0, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
        boolean hasUnknown1 = hasUnknownTicket(scc.ticketStorage, c00Key);
        check(hasUnknown1, "UNKNOWN ticket must be present after generating getChunk");
        scc.ticketStorage.purgeStaleTickets(scc.chunkMap);
        scc.ticketStorage.purgeStaleTickets(scc.chunkMap);
        boolean hasUnknownAfterPurge = hasUnknownTicket(scc.ticketStorage, c00Key);
        check(!hasUnknownAfterPurge, "UNKNOWN ticket must expire after two purges");
        net.minecraft.world.level.chunk.LevelChunk c00b = scc.getChunkNow(0, 0);
        boolean hasUnknownAfterNow = hasUnknownTicket(scc.ticketStorage, c00Key);
        check(!hasUnknownAfterNow, "getChunkNow must not add UNKNOWN ticket");
        // Evict (0, 0) from the 4-entry lastChunk[] cache using 4 untouched unloaded chunks (guaranteed 4 misses -> 4 shifts)
        for (int ox = 201; ox <= 204; ox++) {
            scc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        try {
            java.lang.reflect.Field lastPosField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("lastChunkPos");
            lastPosField.setAccessible(true);
            long[] lastPos = (long[]) lastPosField.get(scc);
            for (long p : lastPos) {
                check(p != c00Key, "(0, 0) must be evicted from 4-entry lastChunkPos[] before renewal");
            }
            try {
                java.lang.reflect.Field fastPosField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullChunkPos");
                java.lang.reflect.Field fastChunksField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullChunks");
                java.lang.reflect.Field fastGenField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullChunkGen");
                java.lang.reflect.Field fastEpochField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullCacheEpoch");
                fastPosField.setAccessible(true);
                fastChunksField.setAccessible(true);
                fastGenField.setAccessible(true);
                fastEpochField.setAccessible(true);
                long[] fastPos = (long[]) fastPosField.get(scc);
                Object[] fastChunks = (Object[]) fastChunksField.get(scc);
                int[] fastGen = (int[]) fastGenField.get(scc);
                int fastEpoch = fastEpochField.getInt(scc);
                check(fastPos[0] == c00Key && fastChunks[0] == c00a && fastGen[0] == fastEpoch,
                        "(0, 0) must remain resident in fastFullChunks[0] across purge and 4-entry eviction");
            } catch (NoSuchFieldException ignored) {
                // Stock Spigot does not have fastFullChunks
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        net.minecraft.world.level.chunk.LevelChunk c00c = (net.minecraft.world.level.chunk.LevelChunk) scc.getChunk(0, 0, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
        boolean hasUnknownRenewed = hasUnknownTicket(scc.ticketStorage, c00Key);
        check(hasUnknownRenewed, "UNKNOWN ticket must be renewed on generating getChunk after expiry");
        world.setChunkForceLoaded(0, 0, false);
        boolean c00Same = (c00a != null && c00a == c00b && c00a == c00c);
        out.append("WAVEJ=").append(h0).append(',').append(h1).append(',').append(hEq).append(',').append(h2)
                .append(',').append(hDmg).append(',').append(h3).append(',').append(alive3)
                .append(',').append(movedChunk).append(',').append(indirectCount).append(',').append(mountedRange).append(',').append(boatChunk)
                .append(',').append(shrinkValid).append(',').append(shrinkThrows).append(',').append(negThrows)
                .append(',').append(c00Same).append(',').append(hasUnknown1).append(',').append(hasUnknownAfterPurge)
                .append(',').append(hasUnknownAfterNow).append(',').append(hasUnknownRenewed).append('\n');

        // 12. Wave K: AttributeMap waypoint range cache (default/modified/reset), BlockCollisions Shapes.empty() (short grass) + pushable climbable parity
        net.minecraft.world.entity.ai.attributes.AttributeSupplier wpSupplier =
                net.minecraft.world.entity.player.Player.createAttributes().build();
        net.minecraft.world.entity.ai.attributes.AttributeMap wpMap = new net.minecraft.world.entity.ai.attributes.AttributeMap(wpSupplier);
        double wpTx0 = wpMap.getValue(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_TRANSMIT_RANGE);
        double wpRx0 = wpMap.getValue(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_RECEIVE_RANGE);
        wpMap.getInstance(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_TRANSMIT_RANGE).setBaseValue(123.5D);
        wpMap.getInstance(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_RECEIVE_RANGE).setBaseValue(456.25D);
        double wpTx1 = wpMap.getValue(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_TRANSMIT_RANGE);
        double wpRx1 = wpMap.getValue(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_RECEIVE_RANGE);
        wpMap.resetBaseValue(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_TRANSMIT_RANGE);
        double wpTx2 = wpMap.getValue(net.minecraft.world.entity.ai.attributes.Attributes.WAYPOINT_TRANSMIT_RANGE);
        check(wpTx1 == 123.5D && wpRx1 == 456.25D && wpTx2 == wpTx0, "AttributeMap waypoint range cache mismatch");
        // Shapes.empty() (short grass) on solid stone floor must not block movement or alter supporting block
        for (int x = 176; x <= 180; x++) {
            for (int z = 40; z <= 44; z++) {
                world.getBlockAt(x, 127, z).setType(Material.GRASS_BLOCK, false);
                world.getBlockAt(x, 128, z).setType(Material.SHORT_GRASS, false);
                world.getBlockAt(x, 129, z).setType(Material.AIR, false);
            }
        }
        org.bukkit.entity.Pig grassPig1 = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 178.5, 128.0, 42.5), EntityType.PIG);
        org.bukkit.entity.Pig grassPig2 = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 178.6, 128.0, 42.5), EntityType.PIG);
        Pig nmsGrass1 = ((org.bukkit.craftbukkit.entity.CraftPig) grassPig1).getHandle();
        Pig nmsGrass2 = ((org.bukkit.craftbukkit.entity.CraftPig) grassPig2).getHandle();
        nmsGrass1.move(net.minecraft.world.entity.MoverType.SELF, new net.minecraft.world.phys.Vec3(0.4, -0.1, 0.2));
        BlockPos grassSup = nmsGrass1.mainSupportingBlockPos.orElse(null);
        check(grassSup != null && grassSup.getY() == 127, "Supporting block through SHORT_GRASS must be y=127: " + grassSup);
        // Pushable check with cached non-climbable inBlockState, same-block replacement (stale cache parity), and fresh ladder lookup across block boundary
        int pushCountGrass = level.getPushableEntities(nmsGrass1, nmsGrass1.getBoundingBox().inflate(1.0)).size();
        check(pushCountGrass == 1, "Pig in short grass must be pushable: " + pushCountGrass);
        world.getBlockAt(178, 128, 42).setType(Material.LADDER, false);
        nmsGrass2.setPos(178.5, 128.0, 42.5);
        int pushCountSameBlock = level.getPushableEntities(nmsGrass1, nmsGrass1.getBoundingBox().inflate(1.0)).size();
        nmsGrass2.setPos(179.5, 128.0, 42.5);
        nmsGrass2.setPos(178.5, 128.0, 42.5);
        int pushCountLadderFresh = level.getPushableEntities(nmsGrass1, nmsGrass1.getBoundingBox().inflate(1.0)).size();
        check(pushCountLadderFresh == 0, "Pig on ladder after fresh block lookup must not be pushable: " + pushCountLadderFresh);
        grassPig1.remove();
        grassPig2.remove();
        for (int x = 176; x <= 180; x++) {
            for (int z = 40; z <= 44; z++) {
                world.getBlockAt(x, 128, z).setType(Material.AIR, false);
                world.getBlockAt(x, 127, z).setType(Material.AIR, false);
            }
        }
        out.append("WAVEK=").append(wpTx0).append(',').append(wpRx0).append(',').append(wpTx1).append(',').append(wpRx1)
                .append(',').append(wpTx2).append(',').append(grassSup).append(',').append(pushCountGrass)
                .append(',').append(pushCountSameBlock).append(',').append(pushCountLadderFresh).append('\n');

        // 13. Wave L: 5-bit HashMapPalette PalettedContainer.get parity, active HopperBatch Barrel snapshot copy parity, PersistentEntitySectionManager visibility aliasing/invalidation, ChunkMap spawning boundary
        net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.world.level.block.state.BlockState> pc5 =
                new net.minecraft.world.level.chunk.PalettedContainer<>(
                        Blocks.AIR.defaultBlockState(),
                        net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY));
        net.minecraft.world.level.block.state.BlockState[] states5 = new net.minecraft.world.level.block.state.BlockState[] {
                Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.DIRT.defaultBlockState(),
                Blocks.COBBLESTONE.defaultBlockState(), Blocks.OAK_PLANKS.defaultBlockState(), Blocks.SAND.defaultBlockState(),
                Blocks.GRAVEL.defaultBlockState(), Blocks.GOLD_ORE.defaultBlockState(), Blocks.IRON_ORE.defaultBlockState(),
                Blocks.COAL_ORE.defaultBlockState(), Blocks.OAK_LOG.defaultBlockState(), Blocks.GLASS.defaultBlockState(),
                Blocks.LAPIS_ORE.defaultBlockState(), Blocks.SANDSTONE.defaultBlockState(), Blocks.CLAY.defaultBlockState(),
                Blocks.GOLD_BLOCK.defaultBlockState(), Blocks.IRON_BLOCK.defaultBlockState(), Blocks.BRICKS.defaultBlockState(),
                Blocks.OBSIDIAN.defaultBlockState(), Blocks.DIAMOND_BLOCK.defaultBlockState()
        };
        for (int idx = 0; idx < states5.length; idx++) {
            pc5.set(idx & 15, idx >> 4, 0, states5[idx]);
        }
        int pc5Matches = 0;
        for (int idx = 0; idx < states5.length; idx++) {
            if (pc5.get(idx & 15, idx >> 4, 0) == states5[idx]) pc5Matches++;
        }
        check(pc5Matches == states5.length, "5-bit HashMapPalette read mismatch: " + pc5Matches);
        // Active HopperBatch snapshot: unregister InventoryMoveItemEvent listener (all earlier moveTrace tests are done) so HopperBatch activates,
        // build 44 hopper->barrel pairs in already force-loaded chunk (2, 1), tick via level.tickBlockEntities() so batch forms with moved > 0, then snapshot mid-batch
        org.bukkit.event.HandlerList.unregisterAll((org.bukkit.plugin.Plugin) this);
        int batchCount = 44;
        for (int i = 0; i < batchCount; i++) {
            int bx = 34 + (i % 11);
            int bz = 18 + (i / 11);
            world.getBlockAt(bx, 127, bz).setType(Material.BARREL, false);
            world.getBlockAt(bx, 128, bz).setType(Material.HOPPER, false);
            ((Hopper) world.getBlockAt(bx, 128, bz).getState()).getInventory().setItem(0, new ItemStack(Material.IRON_INGOT, 32));
            ((org.bukkit.block.Barrel) world.getBlockAt(bx, 127, bz).getState()).getInventory().setItem(13, new ItemStack(Material.GOLD_INGOT, 9));
        }
        for (int t = 0; t < 24; t++) {
            level.tickBlockEntities();
        }
        int midIdx = 20;
        int midBx = 34 + (midIdx % 11);
        int midBz = 18 + (midIdx / 11);
        // On PillowMC, assert that HopperBatch actually formed before taking mid-batch snapshots
        try {
            java.lang.reflect.Field batchField = HopperBlockEntity.class.getDeclaredField("batch");
            batchField.setAccessible(true);
            Object activeBatch = batchField.get(level.getBlockEntity(new BlockPos(midBx, 128, midBz)));
            check(activeBatch != null, "Expected active HopperBatch to form on PillowMC before mid-batch snapshot");
        } catch (NoSuchFieldException ignored) {
            // Stock Spigot does not have HopperBatch
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        Hopper hopSnap = (Hopper) world.getBlockAt(midBx, 128, midBz).getState();
        org.bukkit.block.Barrel dstSnap = (org.bukkit.block.Barrel) world.getBlockAt(midBx, 127, midBz).getState();
        int snapHop0 = hopSnap.getSnapshotInventory().getItem(0) != null ? hopSnap.getSnapshotInventory().getItem(0).getAmount() : 0;
        int snapDst0 = dstSnap.getSnapshotInventory().getItem(0) != null ? dstSnap.getSnapshotInventory().getItem(0).getAmount() : 0;
        int snapDst13 = dstSnap.getSnapshotInventory().getItem(13) != null ? dstSnap.getSnapshotInventory().getItem(13).getAmount() : 0;
        boolean snapDst5Empty = dstSnap.getSnapshotInventory().getItem(5) == null;
        check(snapDst13 == 9 && snapDst5Empty && snapHop0 + snapDst0 == 32 && snapDst0 > 0,
                "Active-batch hopper/barrel snapshot mismatch: hop0=" + snapHop0 + " dst0=" + snapDst0 + " dst13=" + snapDst13);
        for (int i = 0; i < batchCount; i++) {
            int bx = 34 + (i % 11);
            int bz = 18 + (i / 11);
            world.getBlockAt(bx, 128, bz).setType(Material.AIR, false);
            world.getBlockAt(bx, 127, bz).setType(Material.AIR, false);
        }
        // PersistentEntitySectionManager.canPositionTick: repeated hit, 64-chunk aliasing (220 vs 284), and status transition
        ChunkPos aliasA = new ChunkPos(220, 0);
        ChunkPos aliasB = new ChunkPos(284, 0);
        level.entityManager.updateChunkStatus(aliasA, net.minecraft.server.level.FullChunkStatus.ENTITY_TICKING);
        boolean visA1 = level.entityManager.canPositionTick(aliasA);
        boolean visA2 = level.entityManager.canPositionTick(aliasA);
        boolean visB1 = level.entityManager.canPositionTick(aliasB);
        boolean visA3 = level.entityManager.canPositionTick(aliasA);
        level.entityManager.updateChunkStatus(aliasA, net.minecraft.server.level.FullChunkStatus.FULL);
        boolean visAAfter = level.entityManager.canPositionTick(aliasA);
        level.entityManager.updateChunkStatus(aliasA, net.minecraft.server.level.FullChunkStatus.INACCESSIBLE);
        check(visA1 && visA2 && visA3 && !visB1 && !visAAfter,
                "Visibility cache alias/repeat/transition mismatch: " + visA1 + "," + visA2 + "," + visA3 + "," + visB1 + "," + visAAfter);
        // ChunkMap.getPlayersCloseForSpawning (ordered) & LocalMobCapCalculator (unordered) extreme-coord boundary check (Integer.MIN_VALUE must not overflow)
        ChunkPos minCoordPos = new ChunkPos(Integer.MIN_VALUE, Integer.MIN_VALUE);
        int minCoordPlayers = level.getChunkSource().chunkMap.getPlayersCloseForSpawning(minCoordPos).size();
        net.minecraft.world.level.LocalMobCapCalculator capCalc = new net.minecraft.world.level.LocalMobCapCalculator(level.getChunkSource().chunkMap);
        capCalc.addMob(minCoordPos, net.minecraft.world.entity.MobCategory.MONSTER);
        boolean minCoordCanSpawn = capCalc.canSpawn(net.minecraft.world.entity.MobCategory.MONSTER, minCoordPos);
        out.append("WAVEL=").append(pc5Matches).append(',').append(snapHop0).append(',').append(snapDst13)
                .append(',').append(snapDst5Empty).append(',').append(snapDst0)
                .append(',').append(visA1).append(',').append(visB1).append(',').append(visA3).append(',').append(visAAfter)
                .append(',').append(minCoordPlayers).append(',').append(minCoordCanSpawn).append('\n');

        // 14. Wave M: redstone vertical section-boundary (y=64 ly=0 & y=79 ly=15) signals/connections, empty-chunk BE lookup, 6-bit HashMapPalette, and patched-item snapshot fallback
        // 14a. Redstone wire at y=64 (ly=0) stepping down to y=63, and at y=79 (ly=15) stepping up to y=80, plus dot vs cross getSignal across all 4 horizontal dirs
        StringBuilder rsM = new StringBuilder();
        int rsX = 54, rsZ = 22; // chunk (3,1) lx=6, lz=6 (already force-loaded)
        // Clear 7x20x7 box around (rsX, 62..82, rsZ)
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = 62; dy <= 81; dy++) {
                    world.getBlockAt(rsX + dx, dy, rsZ + dz).setType(Material.AIR, false);
                }
            }
        }
        // Build stone floor at y=63 with step-down gap at (rsX+2, 63, rsZ) and floor at y=62
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                world.getBlockAt(rsX + dx, 62, rsZ + dz).setType(Material.STONE, false);
                world.getBlockAt(rsX + dx, 63, rsZ + dz).setType(Material.STONE, false);
            }
        }
        world.getBlockAt(rsX + 2, 63, rsZ).setType(Material.AIR, false);
        world.getBlockAt(rsX - 1, 64, rsZ).setType(Material.REDSTONE_BLOCK, true);
        world.getBlockAt(rsX, 64, rsZ).setType(Material.REDSTONE_WIRE, true);
        world.getBlockAt(rsX + 1, 64, rsZ).setType(Material.REDSTONE_WIRE, true);
        world.getBlockAt(rsX + 2, 63, rsZ).setType(Material.REDSTONE_WIRE, true); // steps DOWN across y=64 -> y=63!
        BlockPos p64 = new BlockPos(rsX + 1, 64, rsZ);
        BlockPos p63 = new BlockPos(rsX + 2, 63, rsZ);
        rsM.append(level.getBlockState(p64).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBlockState(p63).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBestNeighborSignal(p64)).append(':')
           .append(level.getDirectSignalTo(new BlockPos(rsX + 1, 63, rsZ))).append('|');
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            rsM.append(level.getBlockState(p64).getSignal(level, p64, d)).append(',');
        }
        // Isolated redstone dot at y=64 (power=12, all sides NONE) vs cross at y=64: test getSignal in all 4 directions
        BlockPos dotPos = new BlockPos(rsX, 64, rsZ + 2);
        net.minecraft.world.level.block.state.BlockState dotState = net.minecraft.world.level.block.Blocks.REDSTONE_WIRE.defaultBlockState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER, 12);
        level.setBlock(dotPos, dotState, 2);
        rsM.append('|');
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            rsM.append(dotState.getSignal(level, dotPos, d)).append(',');
        }
        // Step-UP across y=79 (ly=15) -> y=80 (ly=0 of next section!)
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                world.getBlockAt(rsX + dx, 78, rsZ + dz).setType(Material.STONE, false);
            }
        }
        world.getBlockAt(rsX + 2, 79, rsZ).setType(Material.STONE, false);
        world.getBlockAt(rsX - 1, 79, rsZ).setType(Material.REDSTONE_BLOCK, true);
        world.getBlockAt(rsX, 79, rsZ).setType(Material.REDSTONE_WIRE, true);
        world.getBlockAt(rsX + 1, 79, rsZ).setType(Material.REDSTONE_WIRE, true);
        world.getBlockAt(rsX + 2, 80, rsZ).setType(Material.REDSTONE_WIRE, true); // steps UP across y=79 -> y=80!
        BlockPos p79 = new BlockPos(rsX + 1, 79, rsZ);
        BlockPos p80 = new BlockPos(rsX + 2, 80, rsZ);
        rsM.append('|')
           .append(level.getBlockState(p79).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBlockState(p80).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBestNeighborSignal(p80)).append(':')
           .append(level.getDirectSignalTo(new BlockPos(rsX + 2, 79, rsZ)));
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = 62; dy <= 81; dy++) {
                    world.getBlockAt(rsX + dx, dy, rsZ + dz).setType(Material.AIR, false);
                }
            }
        }
        // 14b. Empty-chunk LevelChunk.getBlockEntity & Level.getBlockEntity fast path vs populated BE
        BlockPos emptyBePos = new BlockPos(148, 80, 20); // chunk (9, 1) - no BEs
        boolean emptyBeNull = level.getChunk(9, 1).getBlockEntity(emptyBePos) == null && level.getBlockEntity(emptyBePos) == null;
        world.getBlockAt(148, 80, 20).setType(Material.BARREL, false);
        org.bukkit.block.Barrel patchedBarrel = (org.bukkit.block.Barrel) world.getBlockAt(148, 80, 20).getState();
        ItemStack namedSword = new ItemStack(Material.DIAMOND_SWORD, 1);
        org.bukkit.inventory.meta.ItemMeta meta = namedSword.getItemMeta();
        meta.setDisplayName("WaveM-Patched");
        namedSword.setItemMeta(meta);
        patchedBarrel.getInventory().setItem(0, new ItemStack(Material.COAL, 17));
        patchedBarrel.getInventory().setItem(4, namedSword);
        boolean popBeNonNull = level.getChunk(9, 1).getBlockEntity(emptyBePos) != null;
        boolean bloomMissSameChunk = level.getChunk(9, 1).getBlockEntity(new BlockPos(149, 81, 21)) == null
                && level.getChunk(9, 1).getBlockEntity(new BlockPos(148, 81, 20)) == null
                && level.getChunk(9, 1).getBlockEntity(new BlockPos(149, 80, 20)) == null;
        boolean vec3iHit = level.getChunk(9, 1).blockEntities.get(new net.minecraft.core.Vec3i(148, 80, 20)) != null
                && level.getChunk(9, 1).blockEntities.containsKey(new net.minecraft.core.Vec3i(148, 80, 20));
        // World-height extrema (minY and inclusive maxY) redstone signal boundary checks
        BlockPos minYPos = new BlockPos(rsX, level.getMinY(), rsZ);
        BlockPos maxYPos = new BlockPos(rsX, level.getMaxY(), rsZ);
        int extremaSig = level.getBestNeighborSignal(minYPos) + level.getDirectSignalTo(minYPos)
                + level.getBestNeighborSignal(maxYPos) + level.getDirectSignalTo(maxYPos);
        org.bukkit.block.Barrel patchedSnap = (org.bukkit.block.Barrel) world.getBlockAt(148, 80, 20).getState();
        String snapName = patchedSnap.getSnapshotInventory().getItem(4).getItemMeta().getDisplayName();
        int snapCoal = patchedSnap.getSnapshotInventory().getItem(0).getAmount();
        world.getBlockAt(148, 80, 20).setType(Material.AIR, false);
        check(emptyBeNull && popBeNonNull && bloomMissSameChunk && vec3iHit && extremaSig == 0 && "WaveM-Patched".equals(snapName) && snapCoal == 17,
                "Wave M BE/snapshot mismatch: " + emptyBeNull + "," + popBeNonNull + "," + bloomMissSameChunk + "," + vec3iHit + "," + extremaSig + "," + snapName + "," + snapCoal);
        // 14c. 6-bit HashMapPalette reads (36 distinct states)
        net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.world.level.block.state.BlockState> pc6 =
                new net.minecraft.world.level.chunk.PalettedContainer<>(
                        net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                        net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY));
        net.minecraft.world.level.block.state.BlockState[] states6 = new net.minecraft.world.level.block.state.BlockState[36];
        int s6i = 0;
        for (net.minecraft.world.level.block.state.BlockState st : net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY) {
            states6[s6i++] = st;
            if (s6i == states6.length) break;
        }
        for (int i = 0; i < states6.length; i++) {
            pc6.set(i & 15, (i >> 4) & 15, 0, states6[i]);
        }
        int pc6Matches = 0;
        for (int i = 0; i < states6.length; i++) {
            if (pc6.get(i & 15, (i >> 4) & 15, 0) == states6[i]) pc6Matches++;
        }
        check(pc6Matches == states6.length, "6-bit HashMapPalette read mismatch: " + pc6Matches);
        out.append("WAVEM=").append(rsM).append(',').append(emptyBeNull).append(',').append(popBeNonNull)
                .append(',').append(snapName).append(',').append(snapCoal).append(',').append(pc6Matches).append('\n');

        // 15. Wave N: chunk X/Z border & corner redstone, SimulationChunkTracker multi-chunk cache, areEntitiesLoaded cache, and fenced-pen scanSupportingBlock
        // 15a. Redstone wire crossing chunk X border (x=63 lx=15 -> x=64 lx=0) and corner (x=63, z=31 -> z=32) at y=64 (ly=0!)
        StringBuilder rsN = new StringBuilder();
        for (int bx = 61; bx <= 66; bx++) {
            for (int bz = 29; bz <= 34; bz++) {
                for (int by = 62; by <= 66; by++) {
                    world.getBlockAt(bx, by, bz).setType(Material.AIR, false);
                }
                world.getBlockAt(bx, 63, bz).setType(Material.STONE, false);
            }
        }
        world.getBlockAt(62, 64, 31).setType(Material.REDSTONE_BLOCK, true);
        world.getBlockAt(63, 64, 31).setType(Material.REDSTONE_WIRE, true); // corner (lx=15, lz=15) of chunk (3,1)
        world.getBlockAt(64, 64, 31).setType(Material.REDSTONE_WIRE, true); // lx=0 of chunk (4,1)
        world.getBlockAt(63, 64, 32).setType(Material.REDSTONE_WIRE, true); // lz=0 of chunk (3,2)
        BlockPos cornerPos = new BlockPos(63, 64, 31);
        BlockPos eastChunkPos = new BlockPos(64, 64, 31);
        BlockPos southChunkPos = new BlockPos(63, 64, 32);
        rsN.append(level.getBlockState(cornerPos).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBlockState(eastChunkPos).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBlockState(southChunkPos).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER)).append(':')
           .append(level.getBestNeighborSignal(cornerPos)).append(':')
           .append(level.getBestNeighborSignal(eastChunkPos)).append(':')
           .append(level.getDirectSignalTo(new BlockPos(63, 63, 31)));
        for (int bx = 61; bx <= 66; bx++) {
            for (int bz = 29; bz <= 34; bz++) {
                for (int by = 62; by <= 66; by++) {
                    world.getBlockAt(bx, by, bz).setType(Material.AIR, false);
                }
            }
        }
        // 15b. SimulationChunkTracker 4096-slot cache: L1 hit, L2 hit after non-aliasing eviction, 64-chunk aliasing, and live promotion/demotion
        net.minecraft.server.level.DistanceManager dm = level.getChunkSource().chunkMap.getDistanceManager();
        long simA = ChunkPos.pack(2, 1);
        long simC = ChunkPos.pack(3, 1); // non-aliasing chunk to evict L1 scalar slot while leaving L2 intact
        long simB = ChunkPos.pack(66, 1); // aliases slot with (2, 1) mod 64
        boolean simA1 = dm.inEntityTickingRange(simA);
        boolean simA1L1 = dm.inEntityTickingRange(simA);
        boolean simC1 = dm.inEntityTickingRange(simC);
        boolean simA2L2 = dm.inEntityTickingRange(simA); // L2 hit after L1 eviction
        boolean simB1 = dm.inEntityTickingRange(simB);
        boolean simA3 = dm.inEntityTickingRange(simA);
        // Live simulation-level demotion & re-promotion on an isolated force-loaded chunk (221, 1)
        long simTransKey = ChunkPos.pack(221, 1);
        boolean simTransBefore = dm.inEntityTickingRange(simTransKey);
        world.setChunkForceLoaded(221, 1, true);
        level.getChunk(221, 1);
        level.getChunkSource().tick(() -> true, false);
        boolean simTransOn = dm.inEntityTickingRange(simTransKey);
        world.setChunkForceLoaded(221, 1, false);
        level.getChunkSource().tick(() -> true, false);
        boolean simTransOff = dm.inEntityTickingRange(simTransKey);
        // areEntitiesLoaded cache positive hit, non-aliasing hit, and 64-chunk aliasing
        boolean entA1 = level.areEntitiesLoaded(simA);
        boolean entC1 = level.areEntitiesLoaded(simC);
        boolean entA2 = level.areEntitiesLoaded(simA);
        boolean entB1 = level.areEntitiesLoaded(simB);
        boolean entA3 = level.areEntitiesLoaded(simA);
        check(simA1 && simA1L1 && simC1 && simA2L2 && !simB1 && simA3
                && !simTransBefore && simTransOn && !simTransOff
                && entA1 && entC1 && entA2 && !entB1 && entA3,
                "Wave N sim/entityLoaded cache mismatch: " + simA1 + "," + simA2L2 + "," + simB1
                        + "," + simTransBefore + "," + simTransOn + "," + simTransOff + "," + entA1 + "," + entB1);
        // 15c. Fenced pig pen on y=64 (exercises single-chunk hasLarge == true scanSupportingBlock path!)
        int penX = 86, penZ = 22; // chunk (5,1), interior lx=6, lz=6
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                world.getBlockAt(penX + dx, 63, penZ + dz).setType(Material.STONE, false);
                world.getBlockAt(penX + dx, 64, penZ + dz).setType((Math.abs(dx) == 2 || Math.abs(dz) == 2) ? Material.OAK_FENCE : Material.AIR, false);
            }
        }
        org.bukkit.entity.Pig penPig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, penX + 0.5D, 64.0D, penZ + 0.5D), org.bukkit.entity.EntityType.PIG);
        net.minecraft.world.entity.Entity nmsPenPig = ((org.bukkit.craftbukkit.entity.CraftEntity) penPig).getHandle();
        java.util.Optional<BlockPos> penSup1 = level.findSupportingBlock(nmsPenPig, nmsPenPig.getBoundingBox().move(0.0D, -1.0E-6D, 0.0D));
        // Stand right against the fence (exercises l==1 large collision shape interaction!)
        nmsPenPig.setPos(penX + 1.35D, 64.0D, penZ + 0.5D);
        java.util.Optional<BlockPos> penSup2 = level.findSupportingBlock(nmsPenPig, nmsPenPig.getBoundingBox().move(0.0D, -1.0E-6D, 0.0D));
        penPig.remove();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                world.getBlockAt(penX + dx, 63, penZ + dz).setType(Material.AIR, false);
                world.getBlockAt(penX + dx, 64, penZ + dz).setType(Material.AIR, false);
            }
        }
        check(penSup1.isPresent() && penSup1.get().equals(new BlockPos(penX, 63, penZ)) && penSup2.isPresent(),
                "Wave N fenced-pen scanSupportingBlock mismatch: " + penSup1 + " / " + penSup2);
        out.append("WAVEN=").append(rsN).append(',').append(simA1).append(',').append(simB1)
                .append(',').append(entA1).append(',').append(entB1)
                .append(',').append(penSup1.get().toShortString()).append(',').append(penSup2.get().toShortString()).append('\n');

        // 16. Wave O: non-generating ChunkStatus.FULL/BIOMES parity, ServerLevel.getNoiseBiome fast path, CraftBlock.getNMS single-lookup miss & invalidation, and redstone power parity
        net.minecraft.world.level.chunk.ChunkAccess biomesHit = level.getChunk(2, 1, net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES, false);
        net.minecraft.world.level.chunk.ChunkAccess biomesMiss = level.getChunk(999, 999, net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES, false);
        net.minecraft.world.level.BlockGetter collHit = level.getChunkForCollisions(2, 1);
        net.minecraft.world.level.BlockGetter collMiss = level.getChunkForCollisions(999, 999);
        boolean biomeExact = biomesHit != null && getNoiseBiomeCompat(level, 8, 16, 4).equals(getNoiseBiomeCompat(biomesHit, 8, 16, 4));
        check(biomesHit != null && !(biomesHit instanceof net.minecraft.world.level.chunk.LevelChunk)
                && collHit instanceof net.minecraft.world.level.chunk.LevelChunk
                && biomesMiss == null && collMiss == null && biomeExact,
                "Wave O non-generating getChunk/getNoiseBiome parity mismatch");
        Block cbTest = world.getBlockAt(36, 70, 20);
        cbTest.setType(Material.IRON_BLOCK, false);
        org.bukkit.block.Block freshRel = world.getBlockAt(35, 70, 20).getRelative(org.bukkit.block.BlockFace.EAST);
        Material m1 = freshRel.getType();
        Material m2 = freshRel.getType(); // cached hit
        cbTest.setType(Material.GOLD_BLOCK, false);
        Material m3 = freshRel.getType(); // invalidated miss -> fresh read
        cbTest.setType(Material.AIR, false);
        check(m1 == Material.IRON_BLOCK && m2 == Material.IRON_BLOCK && m3 == Material.GOLD_BLOCK,
                "Wave O CraftBlock.getNMS single-lookup mismatch: " + m1 + "," + m2 + "," + m3);
        // Fresh CraftBlock read after UNKNOWN ticket purge must renew UNKNOWN ticket (exact parity with level.getBlockState)
        net.minecraft.server.level.ServerChunkCache waveOScc = level.getChunkSource();
        world.setChunkForceLoaded(2, 1, true);
        level.getChunk(2, 1);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        // Evict (2, 1) from Stock Spigot's 4-entry lastChunk[] cache without touching PillowMC's fastFullChunks[(2,1)]
        for (int ox = 205; ox <= 208; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        boolean hadUnknownBeforeCb = hasUnknownTicket(waveOScc.ticketStorage, ChunkPos.pack(2, 1));
        Material freshAfterPurge = world.getBlockAt(36, 70, 20).getType();
        boolean hadUnknownAfterCb = hasUnknownTicket(waveOScc.ticketStorage, ChunkPos.pack(2, 1));
        check(!hadUnknownBeforeCb && hadUnknownAfterCb && freshAfterPurge == Material.AIR,
                "Wave O CraftBlock UNKNOWN ticket renewal mismatch: " + hadUnknownBeforeCb + "," + hadUnknownAfterCb + "," + freshAfterPurge);
        // Demotion via DistanceManager.runAllUpdates must invalidate fast FULL cache even without ServerChunkCache.clearCache()
        // Warm both L1 (lastFastChunk) and L2 (fastFullChunks) explicitly, evict Stock's 4-entry lastChunk[], and assert residency before demotion
        net.minecraft.world.level.chunk.LevelChunk demoteLoaded =
                (net.minecraft.world.level.chunk.LevelChunk) waveOScc.getChunk(18, 18, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
        check(demoteLoaded != null, "Wave O demotion test chunk (18, 18) failed to load");
        // First evict lastChunk[] so getChunkNow(18, 18) misses lastChunk[] and populates both L1 and L2 fast caches on PillowMC
        for (int ox = 209; ox <= 212; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        check(waveOScc.getChunkNow(18, 18) == demoteLoaded, "Wave O demotion warm-up getChunkNow(18, 18) mismatch");
        // Evict Stock Spigot's 4-entry lastChunk[] again while leaving PillowMC's L1/L2 fast caches populated
        for (int ox = 213; ox <= 216; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        try {
            java.lang.reflect.Field lastFastField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("lastFastChunk");
            java.lang.reflect.Field fastChunksField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullChunks");
            java.lang.reflect.Field fastPosField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullChunkPos");
            java.lang.reflect.Field fastGenField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullChunkGen");
            java.lang.reflect.Field fastEpochField = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("fastFullCacheEpoch");
            lastFastField.setAccessible(true);
            fastChunksField.setAccessible(true);
            fastPosField.setAccessible(true);
            fastGenField.setAccessible(true);
            fastEpochField.setAccessible(true);
            Object[] fastChunks = (Object[]) fastChunksField.get(waveOScc);
            long[] fastPos = (long[]) fastPosField.get(waveOScc);
            int[] fastGen = (int[]) fastGenField.get(waveOScc);
            int fastEpoch = fastEpochField.getInt(waveOScc);
            int side = (int) Math.sqrt(fastChunks.length);
            int mask = side - 1;
            int bits = Integer.numberOfTrailingZeros(side);
            int slot18 = (18 & mask) | ((18 & mask) << bits);
            check(lastFastField.get(waveOScc) == demoteLoaded
                    && fastChunks[slot18] == demoteLoaded
                    && fastPos[slot18] == ChunkPos.pack(18, 18)
                    && fastGen[slot18] == fastEpoch,
                    "Wave O demotion test must have (18, 18) resident in both L1 and L2 fast caches before runAllUpdates");
        } catch (NoSuchFieldException ignored) {
            // Stock Spigot does not have L1/L2 fast FULL chunk caches
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        final boolean[] unloadSawChunk = new boolean[1];
        Listener unloadProbe = new Listener() {
            @EventHandler
            public void onUnload(org.bukkit.event.world.ChunkUnloadEvent event) {
                if (event.getChunk().getX() == 18 && event.getChunk().getZ() == 18) {
                    unloadSawChunk[0] = waveOScc.hasChunk(18, 18);
                }
            }
        };
        getServer().getPluginManager().registerEvents(unloadProbe, this);
        try {
            waveOScc.chunkMap.getDistanceManager().runAllUpdates(waveOScc.chunkMap);
        } finally {
            org.bukkit.event.HandlerList.unregisterAll(unloadProbe);
        }
        net.minecraft.world.level.chunk.ChunkAccess afterDemoteGet =
                waveOScc.getChunk(18, 18, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        net.minecraft.world.level.chunk.LevelChunk afterDemoteNow = waveOScc.getChunkNow(18, 18);
        check(unloadSawChunk[0] && afterDemoteGet == null && afterDemoteNow == null,
                "Wave O demotion fast-cache invalidation mismatch: saw=" + unloadSawChunk[0]
                        + ", get=" + (afterDemoteGet != null) + ", now=" + (afterDemoteNow != null));
        // Validate cached redstone wire power via signal consumer (ownSignal/getSignal) + reflective pillowRedstonePower check on PillowMC
        int wirePowerSum = 0;
        java.lang.reflect.Field powerField = null;
        try {
            powerField = net.minecraft.world.level.block.state.BlockBehaviour.BlockStateBase.class.getDeclaredField("pillowRedstonePower");
            powerField.setAccessible(true);
            byte stonePower = powerField.getByte(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
            check(stonePower == -1, "Non-wire pillowRedstonePower must be -1: " + stonePower);
        } catch (NoSuchFieldException ignored) {
            // Stock Spigot does not have pillowRedstonePower
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        BlockPos sigPos = new BlockPos(36, 70, 20);
        for (int p = 0; p <= 15; p++) {
            net.minecraft.world.level.block.state.BlockState ws = net.minecraft.world.level.block.Blocks.REDSTONE_WIRE.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER, p);
            int upSig = ws.getSignal(level, sigPos, net.minecraft.core.Direction.UP);
            check(upSig == p, "Wave O RedstoneWireBlock.getSignal(UP) mismatch for power " + p + ": " + upSig);
            if (powerField != null) {
                try {
                    byte cachedP = powerField.getByte(ws);
                    check(cachedP == p, "Wave O pillowRedstonePower mismatch for power " + p + ": " + cachedP);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
            wirePowerSum += upSig;
        }
        check(wirePowerSum == 120, "Wave O wire power sum mismatch: " + wirePowerSum);
        out.append("WAVEO=").append(biomeExact).append(',').append(m1).append(',').append(m3)
                .append(',').append(hadUnknownAfterCb).append(',').append(unloadSawChunk[0])
                .append(',').append(afterDemoteGet == null).append(',').append(afterDemoteNow == null)
                .append(',').append(wirePowerSum).append('\n');

        // 17. Wave P: updateShape flag parity, StructureManager fast loaded lookup, Entity.setBoundingBox/bb-reflection parity, Connection tick-batch FIFO ordering
        // 17a. updateShape override classification + live fence shape update parity
        try {
            java.lang.reflect.Method overridesShape = net.minecraft.world.level.block.state.BlockBehaviour.BlockStateBase.class.getDeclaredMethod("pillowOverridesUpdateShape");
            boolean stoneUpd = (Boolean) overridesShape.invoke(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
            boolean airUpd = (Boolean) overridesShape.invoke(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            boolean fenceUpd = (Boolean) overridesShape.invoke(net.minecraft.world.level.block.Blocks.OAK_FENCE.defaultBlockState());
            boolean wireUpd = (Boolean) overridesShape.invoke(net.minecraft.world.level.block.Blocks.REDSTONE_WIRE.defaultBlockState());
            check(!stoneUpd && !airUpd && fenceUpd && wireUpd,
                    "Wave P pillowOverridesUpdateShape classification mismatch: " + stoneUpd + "," + airUpd + "," + fenceUpd + "," + wireUpd);
        } catch (NoSuchMethodException ignored) {
            // Stock Spigot does not have pillowOverridesUpdateShape
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        Block fenceBlk = world.getBlockAt(38, 70, 20);
        Block adjStone = world.getBlockAt(39, 70, 20);
        fenceBlk.setType(Material.OAK_FENCE, true);
        boolean fenceEastBefore = level.getBlockState(new BlockPos(38, 70, 20)).getValue(net.minecraft.world.level.block.FenceBlock.EAST);
        adjStone.setType(Material.STONE, true);
        boolean fenceEastAfter = level.getBlockState(new BlockPos(38, 70, 20)).getValue(net.minecraft.world.level.block.FenceBlock.EAST);
        fenceBlk.setType(Material.AIR, false);
        adjStone.setType(Material.AIR, false);
        check(!fenceEastBefore && fenceEastAfter, "Wave P live fence shape update mismatch: " + fenceEastBefore + "," + fenceEastAfter);

        // 17b. StructureManager.getAllStructuresAt & NaturalSpawner.isInNetherFortressBounds ticket & unloading parity
        int structRefLevel = net.minecraft.server.level.ChunkLevel.byStatus(net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_REFERENCES);
        int fullLevel = net.minecraft.server.level.ChunkLevel.byStatus(net.minecraft.world.level.chunk.status.ChunkStatus.FULL);
        world.setChunkForceLoaded(2, 1, true);
        waveOScc.getChunkNow(2, 1); // warm L1/L2 on PillowMC
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        for (int ox = 217; ox <= 220; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        boolean hadRefBefore = hasUnknownTicketAtLevel(waveOScc.ticketStorage, ChunkPos.pack(2, 1), structRefLevel);
        int structCountLoaded = level.structureManager().getAllStructuresAt(new BlockPos(36, 70, 20)).size();
        boolean hadRefAfter = hasUnknownTicketAtLevel(waveOScc.ticketStorage, ChunkPos.pack(2, 1), structRefLevel);
        check(!hadRefBefore && hadRefAfter,
                "Wave P StructureManager STRUCTURE_REFERENCES UNKNOWN ticket renewal mismatch: " + hadRefBefore + "," + hadRefAfter);
        // Verify NaturalSpawner.isInNetherFortressBounds renews FULL UNKNOWN ticket after purge + eviction
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        for (int ox = 221; ox <= 224; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        boolean hadFullBeforeFort = hasUnknownTicketAtLevel(waveOScc.ticketStorage, ChunkPos.pack(2, 1), fullLevel);
        world.getBlockAt(36, 69, 20).setType(Material.NETHER_BRICKS, false);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        for (int ox = 225; ox <= 228; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        boolean hadFullBeforeFort2 = hasUnknownTicketAtLevel(waveOScc.ticketStorage, ChunkPos.pack(2, 1), fullLevel);
        boolean fortressStone = net.minecraft.world.level.NaturalSpawner.isInNetherFortressBounds(
                new BlockPos(36, 70, 20), level, net.minecraft.world.entity.MobCategory.MONSTER, level.structureManager());
        boolean hadFullAfterFort = hasUnknownTicketAtLevel(waveOScc.ticketStorage, ChunkPos.pack(2, 1), fullLevel);
        world.getBlockAt(36, 69, 20).setType(Material.AIR, false);
        check(!hadFullBeforeFort && !hadFullBeforeFort2 && hadFullAfterFort,
                "Wave P NaturalSpawner.isInNetherFortressBounds FULL UNKNOWN ticket renewal mismatch: "
                        + hadFullBeforeFort + "," + hadFullBeforeFort2 + "," + hadFullAfterFort);
        // Verify StructureManager.getAllStructuresAt inside ChunkUnloadEvent does NOT add an UNKNOWN ticket to an unloading chunk
        net.minecraft.world.level.chunk.LevelChunk unloadStructChunk =
                (net.minecraft.world.level.chunk.LevelChunk) waveOScc.getChunk(19, 19, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
        check(unloadStructChunk != null, "Wave P chunk (19, 19) failed to load");
        for (int ox = 229; ox <= 232; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        waveOScc.getChunkNow(19, 19); // warm L1/L2
        for (int ox = 233; ox <= 236; ox++) {
            waveOScc.getChunk(ox, 200, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
        }
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        waveOScc.ticketStorage.purgeStaleTickets(waveOScc.chunkMap);
        final boolean[] unloadStructNoTicket = new boolean[1];
        Listener structUnloadProbe = new Listener() {
            @EventHandler
            public void onUnload(org.bukkit.event.world.ChunkUnloadEvent event) {
                if (event.getChunk().getX() == 19 && event.getChunk().getZ() == 19) {
                    level.structureManager().getAllStructuresAt(new BlockPos(19 * 16 + 4, 70, 19 * 16 + 4));
                    unloadStructNoTicket[0] = !hasUnknownTicket(waveOScc.ticketStorage, ChunkPos.pack(19, 19));
                }
            }
        };
        getServer().getPluginManager().registerEvents(structUnloadProbe, this);
        try {
            waveOScc.chunkMap.getDistanceManager().runAllUpdates(waveOScc.chunkMap);
        } finally {
            org.bukkit.event.HandlerList.unregisterAll(structUnloadProbe);
        }
        check(unloadStructNoTicket[0], "Wave P StructureManager must not add UNKNOWN ticket to unloading chunk");

        // 17c. Entity.setBoundingBox clamping + direct LivingEntity.pushEntities (collectPushableEntities) & ActivationRange (forEachActivationEntity)
        org.bukkit.entity.Pig bbPigA = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 38.5D, 64.0D, 22.5D), org.bukkit.entity.EntityType.PIG);
        org.bukkit.entity.Pig bbPigB = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 42.5D, 64.0D, 22.5D), org.bukkit.entity.EntityType.PIG);
        net.minecraft.world.entity.LivingEntity nmsBbA = (net.minecraft.world.entity.LivingEntity) ((org.bukkit.craftbukkit.entity.CraftEntity) bbPigA).getHandle();
        net.minecraft.world.entity.LivingEntity nmsBbB = (net.minecraft.world.entity.LivingEntity) ((org.bukkit.craftbukkit.entity.CraftEntity) bbPigB).getHandle();
        nmsBbA.setBoundingBox(new net.minecraft.world.phys.AABB(10.0D, 64.0D, 10.0D, 110.0D, 164.0D, 110.0D));
        net.minecraft.world.phys.AABB clampedBb = nmsBbA.getBoundingBox();
        boolean clampOk = clampedBb.maxX == 74.0D && clampedBb.maxY == 128.0D && clampedBb.maxZ == 74.0D;
        nmsBbA.setBoundingBox(new net.minecraft.world.phys.AABB(38.0D, 64.0D, 22.0D, 39.0D, 65.0D, 23.0D));
        nmsBbA.setDeltaMovement(0.0D, 0.0D, 0.0D);
        // Overwrite nmsBbB.bb directly via reflection to overlap nmsBbA without calling setBoundingBox
        try {
            java.lang.reflect.Field bbField = net.minecraft.world.entity.Entity.class.getDeclaredField("bb");
            bbField.setAccessible(true);
            bbField.set(nmsBbB, new net.minecraft.world.phys.AABB(38.2D, 64.0D, 22.2D, 38.8D, 65.0D, 22.8D));
            java.lang.reflect.Method pushEntitiesMethod = net.minecraft.world.entity.LivingEntity.class.getDeclaredMethod("pushEntities");
            pushEntitiesMethod.setAccessible(true);
            pushEntitiesMethod.invoke(nmsBbA);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        boolean pushHitB = nmsBbA.getDeltaMovement().lengthSqr() > 0.0D;
        // Also exercise EntitySection.forEachActivationEntity directly (with reflectively overwritten nmsBbB.bb)
        boolean activationHitB = false;
        try {
            java.lang.reflect.Field secStorageField = net.minecraft.world.level.entity.PersistentEntitySectionManager.class.getDeclaredField("sectionStorage");
            secStorageField.setAccessible(true);
            net.minecraft.world.level.entity.EntitySectionStorage<?> secStorage =
                    (net.minecraft.world.level.entity.EntitySectionStorage<?>) secStorageField.get(level.entityManager);
            long secKey = net.minecraft.core.SectionPos.asLong(nmsBbA.blockPosition());
            net.minecraft.world.level.entity.EntitySection<?> sec = secStorage.getSection(secKey);
            check(sec != null, "Wave P EntitySection for bbPigA missing");
            final boolean[] foundB = new boolean[1];
            int probeTick = net.minecraft.server.MinecraftServer.currentTick + 1000;
            nmsBbB.activatedTick = Integer.MIN_VALUE;
            try {
                java.lang.reflect.Method actMethod = net.minecraft.world.level.entity.EntitySection.class.getDeclaredMethod(
                        "forEachActivationEntity", double.class, double.class, double.class, double.class, double.class, double.class, int.class, java.util.function.Consumer.class);
                actMethod.invoke(sec, 38.0D, 64.0D, 22.0D, 39.0D, 65.0D, 23.0D, probeTick, (java.util.function.Consumer<Object>) (e) -> {
                    if (e == nmsBbB) {
                        foundB[0] = true;
                        nmsBbB.activatedTick = probeTick;
                    }
                });
            } catch (NoSuchMethodException ignored) {
                // Stock Spigot does not have forEachActivationEntity; run equivalent section AABB query for parity
                sec.getEntities(new net.minecraft.world.phys.AABB(38.0D, 64.0D, 22.0D, 39.0D, 65.0D, 23.0D),
                        net.minecraft.util.AbortableIterationConsumer.forConsumer((e) -> {
                            if (e == nmsBbB) {
                                foundB[0] = true;
                                nmsBbB.activatedTick = probeTick;
                            }
                        }));
            }
            activationHitB = foundB[0] && nmsBbB.activatedTick == probeTick;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        bbPigA.remove();
        bbPigB.remove();
        check(clampOk && pushHitB && activationHitB,
                "Wave P Entity.setBoundingBox/collectPushableEntities/forEachActivationEntity parity mismatch: clamp="
                        + clampOk + ", pushHit=" + pushHitB + ", actHit=" + activationHitB);

        // 17d. Connection tick-batching: sequential FIFO + pending async listener barrier + explicit resume flush + cross-thread producer + non-owner flush + overflow disconnect + EmbeddedChannel
        io.netty.channel.DefaultEventLoop connLoop = new io.netty.channel.DefaultEventLoop();
        io.netty.channel.local.LocalChannel localCh = new io.netty.channel.local.LocalChannel();
        final java.util.concurrent.CopyOnWriteArrayList<Long> sentIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger flushCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger flushesAtListener = new java.util.concurrent.atomic.AtomicInteger(-1);
        final java.util.concurrent.atomic.AtomicBoolean listenerDone = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean saw74BeforeListener = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<io.netty.channel.ChannelPromise> promise73 = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.CountDownLatch wrote73 = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch listenerFired = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch allSeqSent = new java.util.concurrent.CountDownLatch(76);
        final java.util.concurrent.CountDownLatch crossThreadSent = new java.util.concurrent.CountDownLatch(2);
        final java.util.concurrent.CountDownLatch nonOwnerSent = new java.util.concurrent.CountDownLatch(1);
        int wavePConnCount = 0;
        try {
            localCh.pipeline().addLast("capture", new io.netty.channel.ChannelOutboundHandlerAdapter() {
                @Override
                public void write(io.netty.channel.ChannelHandlerContext ctx, Object msg, io.netty.channel.ChannelPromise promise) {
                    if (msg instanceof net.minecraft.network.protocol.common.ClientboundKeepAlivePacket ka) {
                        long id = ka.getId();
                        if ((id == 74L || id == 75L) && !listenerDone.get()) {
                            saw74BeforeListener.set(true);
                        }
                        sentIds.add(id);
                        if (id < 76L) {
                            allSeqSent.countDown();
                        } else if (id == 100L || id == 101L) {
                            crossThreadSent.countDown();
                        } else if (id == 102L) {
                            nonOwnerSent.countDown();
                        }
                        if (id == 73L) {
                            // Hold promise deterministically until 74..75 are published and drain task has run
                            promise73.set(promise);
                            wrote73.countDown();
                            return;
                        }
                    }
                    promise.trySuccess();
                }

                @Override
                public void flush(io.netty.channel.ChannelHandlerContext ctx) {
                    flushCalls.incrementAndGet();
                }
            });
            connLoop.register(localCh).syncUninterruptibly();
            net.minecraft.network.Connection testConn = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
            testConn.channel = localCh;
            java.lang.reflect.Method setSusp = null;
            java.lang.reflect.Method resumeAndFlush = null;
            try {
                setSusp = net.minecraft.network.Connection.class.getDeclaredMethod("setTickFlushSuspended", boolean.class);
                resumeAndFlush = net.minecraft.network.Connection.class.getDeclaredMethod("resumeTickFlushAndFlush");
            } catch (NoSuchMethodException ignored) {
                // Stock Spigot does not have tick-batching helpers
            }
            if (setSusp != null) {
                setSusp.invoke(testConn, true);
            }
            for (int pi = 0; pi < 70; pi++) {
                testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(pi), null, false);
            }
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(70), null, true);
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(71), null, false);
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(72), null, false);
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(73), (f) -> {
                flushesAtListener.set(flushCalls.get());
                listenerDone.set(true);
                listenerFired.countDown();
            }, true);
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(74), null, false);
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(75), null, false);
            // Publish 74..75 while 73's promise is deterministically held pending
            if (resumeAndFlush != null) {
                resumeAndFlush.invoke(testConn);
            } else {
                testConn.flushChannel();
            }
            check(wrote73.await(5, java.util.concurrent.TimeUnit.SECONDS), "Wave P packet 73 write timed out");
            connLoop.submit(() -> {}).syncUninterruptibly();
            if (setSusp != null) {
                check(!listenerDone.get() && !saw74BeforeListener.get() && sentIds.size() == 74,
                        "Wave P pending listener barrier failed to hold 74..75: done=" + listenerDone.get()
                                + ", early74=" + saw74BeforeListener.get() + ", size=" + sentIds.size());
            }
            // Now deterministically release 73's promise on the event loop
            connLoop.execute(() -> promise73.get().trySuccess());
            boolean gotListener = listenerFired.await(5, java.util.concurrent.TimeUnit.SECONDS);
            boolean gotAll = allSeqSent.await(5, java.util.concurrent.TimeUnit.SECONDS);
            connLoop.submit(() -> {}).syncUninterruptibly();
            // On PillowMC, 74..75 must not be written before 73's listener finishes, and resume must flush after 73's listener
            check(gotAll && gotListener && sentIds.size() == 76 && flushesAtListener.get() >= 1
                    && (setSusp == null ? flushCalls.get() >= 2 : (flushCalls.get() > flushesAtListener.get() && !saw74BeforeListener.get())),
                    "Wave P Connection sequential batch mismatch: all=" + gotAll + ", listener=" + gotListener
                            + ", count=" + sentIds.size() + ", flushesAtListener=" + flushesAtListener.get()
                            + ", flushesFinal=" + flushCalls.get() + ", saw74Early=" + saw74BeforeListener.get());
            for (int pi = 0; pi < 76; pi++) {
                check(sentIds.get(pi) == (long) pi, "Wave P Connection FIFO order mismatch at " + pi + ": " + sentIds.get(pi));
            }

            // Competing off-thread producer (H1): main thread buffers 100 (flush=false), worker sends 101 (flush=true) -> must arrive [100, 101]
            if (setSusp != null) {
                setSusp.invoke(testConn, true);
            }
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(100), null, false);
            Thread otherProducer = new Thread(() -> {
                testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(101), null, true);
            }, "WaveP-Producer");
            otherProducer.start();
            otherProducer.join(5000L);
            check(!otherProducer.isAlive() && crossThreadSent.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Wave P cross-thread producer delivery timed out");
            connLoop.submit(() -> {}).syncUninterruptibly();
            check(sentIds.size() == 78 && sentIds.get(76) == 100L && sentIds.get(77) == 101L,
                    "Wave P cross-thread FIFO mismatch: " + sentIds.subList(76, sentIds.size()));

            // Non-owner flush (H1): main thread (still suspended) buffers 102 (flush=false), worker calls flushChannel()
            int flushesBeforeNonOwner = flushCalls.get();
            testConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(102), null, false);
            Thread otherFlusher = new Thread(testConn::flushChannel, "WaveP-Flusher");
            otherFlusher.start();
            otherFlusher.join(5000L);
            check(!otherFlusher.isAlive() && nonOwnerSent.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Wave P non-owner flush delivery timed out");
            connLoop.submit(() -> {}).syncUninterruptibly();
            check(sentIds.size() == 79 && sentIds.get(78) == 102L && flushCalls.get() > flushesBeforeNonOwner,
                    "Wave P non-owner flush mismatch: size=" + sentIds.size() + ", flushes=" + flushesBeforeNonOwner + "->" + flushCalls.get());
            if (resumeAndFlush != null) {
                resumeAndFlush.invoke(testConn);
            }
            wavePConnCount = sentIds.size();

            // Overflow-drain disconnect test (M3): 64 flush=false packets drain without flushing; disconnect() must flush before close
            io.netty.channel.local.LocalChannel discCh = new io.netty.channel.local.LocalChannel();
            final java.util.concurrent.CountDownLatch drained64 = new java.util.concurrent.CountDownLatch(64);
            final java.util.concurrent.atomic.AtomicInteger discFlushes = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicBoolean flushedBeforeClose = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                discCh.pipeline().addLast("discCapture", new io.netty.channel.ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(io.netty.channel.ChannelHandlerContext ctx, Object msg, io.netty.channel.ChannelPromise promise) {
                        if (msg instanceof net.minecraft.network.protocol.common.ClientboundKeepAlivePacket) {
                            drained64.countDown();
                        }
                        promise.trySuccess();
                    }

                    @Override
                    public void flush(io.netty.channel.ChannelHandlerContext ctx) {
                        discFlushes.incrementAndGet();
                    }

                    @Override
                    public void close(io.netty.channel.ChannelHandlerContext ctx, io.netty.channel.ChannelPromise promise) throws Exception {
                        flushedBeforeClose.set(discFlushes.get() >= 1);
                        super.close(ctx, promise);
                    }
                });
                connLoop.register(discCh).syncUninterruptibly();
                net.minecraft.network.Connection discConn = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
                discConn.channel = discCh;
                if (setSusp != null) {
                    setSusp.invoke(discConn, true);
                }
                for (int pi = 0; pi < 64; pi++) {
                    discConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(pi), null, false);
                }
                check(drained64.await(5, java.util.concurrent.TimeUnit.SECONDS), "Wave P 64-packet overflow drain timed out");
                connLoop.submit(() -> {}).syncUninterruptibly();
                discConn.disconnect(net.minecraft.network.chat.Component.literal("wave-p-close"));
                discCh.closeFuture().syncUninterruptibly();
                if (setSusp != null) {
                    check(flushedBeforeClose.get(), "Wave P M3 disconnect must flush already-drained 64-packet batch before close");
                }
            } finally {
                if (discCh.isOpen()) {
                    discCh.close().syncUninterruptibly();
                }
            }

            // Same-thread EmbeddedChannel test
            io.netty.channel.embedded.EmbeddedChannel embCh = new io.netty.channel.embedded.EmbeddedChannel();
            try {
                net.minecraft.network.Connection embConn = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
                embConn.channel = embCh;
                if (setSusp != null) {
                    setSusp.invoke(embConn, true);
                }
                embConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(200), null, false);
                embConn.send(new net.minecraft.network.protocol.common.ClientboundKeepAlivePacket(201), null, false);
                if (resumeAndFlush != null) {
                    resumeAndFlush.invoke(embConn);
                } else {
                    embConn.flushChannel();
                }
                embCh.runPendingTasks();
                Object e0 = embCh.readOutbound();
                Object e1 = embCh.readOutbound();
                check(e0 instanceof net.minecraft.network.protocol.common.ClientboundKeepAlivePacket k0 && k0.getId() == 200L
                        && e1 instanceof net.minecraft.network.protocol.common.ClientboundKeepAlivePacket k1 && k1.getId() == 201L,
                        "Wave P EmbeddedChannel order mismatch: " + e0 + ", " + e1);
            } finally {
                embCh.finishAndReleaseAll();
            }
        } catch (Exception e) {
            throw new IllegalStateException("Wave P Connection test failed", e);
        } finally {
            localCh.close().syncUninterruptibly();
            connLoop.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).syncUninterruptibly();
        }
        out.append("WAVEP=").append(fenceEastAfter).append(',').append(structCountLoaded).append(',').append(hadRefAfter)
                .append(',').append(fortressStone).append(',').append(hadFullAfterFort).append(',').append(unloadStructNoTicket[0])
                .append(',').append(clampOk).append(',').append(pushHitB).append(',').append(activationHitB)
                .append(',').append(wavePConnCount).append('\n');

        // 18. Wave Q: SimplePluginManager flattened DirectEventExecutor dispatch, PersistentEntitySectionManager L1+byte[] L2 cache, ChunkMap.TrackedEntity inline section coords
        // 18a. Flattened DirectEventExecutor dispatch: exact class, subclass, ignoreCancelled, mid-event useTimings toggle, custom RegisteredListener subclass
        final StringBuilder evTrace = new StringBuilder();
        final boolean[] toggleTimingsInNormal = new boolean[1];
        Listener waveQListener = new Listener() {
            @EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
            public void onLowest(WaveQBaseEvent e) {
                evTrace.append('L');
                if (e.shouldCancel) {
                    e.setCancelled(true);
                }
            }

            @EventHandler(priority = org.bukkit.event.EventPriority.NORMAL, ignoreCancelled = true)
            public void onNormal(WaveQBaseEvent e) {
                evTrace.append('N');
                if (toggleTimingsInNormal[0] && getServer().getPluginManager() instanceof org.bukkit.plugin.SimplePluginManager spm) {
                    spm.useTimings(true);
                }
            }

            @EventHandler(priority = org.bukkit.event.EventPriority.HIGH)
            public void onHighSub(WaveQSubEvent e) {
                evTrace.append(getServer().getPluginManager().useTimings() ? 'T' : 'H');
            }
        };
        org.bukkit.plugin.RegisteredListener customSubReg = new org.bukkit.plugin.RegisteredListener(
                waveQListener, (l, ev) -> evTrace.append('C'), org.bukkit.event.EventPriority.MONITOR, this, false) {
        };
        // Custom RegisteredListener subclass constructed with enabled JavaPlugin `this` whose getPlugin() returns a disabled Plugin (M1)
        final org.bukkit.plugin.Plugin disabledProxy = (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (proxy, method, args) -> {
                    if ("isEnabled".equals(method.getName())) return Boolean.FALSE;
                    if ("getDescription".equals(method.getName())) return VerifyCapacityWaves.this.getDescription();
                    if ("getName".equals(method.getName())) return "DisabledProxy";
                    return null;
                });
        org.bukkit.plugin.RegisteredListener disabledOverrideReg = new org.bukkit.plugin.RegisteredListener(
                waveQListener, (l, ev) -> evTrace.append('X'), org.bukkit.event.EventPriority.MONITOR, this, false) {
            @Override
            public org.bukkit.plugin.Plugin getPlugin() {
                return disabledProxy;
            }
        };
        getServer().getPluginManager().registerEvents(waveQListener, this);
        WaveQBaseEvent.getHandlerList().register(customSubReg);
        WaveQBaseEvent.getHandlerList().register(disabledOverrideReg);
        long highTimingsBefore = 0L;
        long highTimingsAfter = 0L;
        try {
            // Confirm PillowMC's RegisteredListener extracted pillowDirectInvoker on the registered DirectEventExecutor listeners
            try {
                java.lang.reflect.Field invField = org.bukkit.plugin.RegisteredListener.class.getDeclaredField("pillowDirectInvoker");
                invField.setAccessible(true);
                int directHits = 0;
                for (org.bukkit.plugin.RegisteredListener rl : WaveQBaseEvent.getHandlerList().getRegisteredListeners()) {
                    if (rl.getListener() == waveQListener && rl != customSubReg && rl != disabledOverrideReg && invField.get(rl) != null) {
                        directHits++;
                    }
                }
                check(directHits == 3, "Wave Q RegisteredListener must extract pillowDirectInvoker for all 3 @EventHandler methods: " + directHits);
            } catch (NoSuchFieldException ignored) {
                // Stock Spigot does not have pillowDirectInvoker
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            // Locate CustomTimingsHandler for onHighSub to verify real timing counter increment on mid-event useTimings(true) toggle (M2)
            org.spigotmc.CustomTimingsHandler highTimings = null;
            java.lang.reflect.Field countField;
            try {
                java.lang.reflect.Field handlersField = org.spigotmc.CustomTimingsHandler.class.getDeclaredField("HANDLERS");
                java.lang.reflect.Field nameField = org.spigotmc.CustomTimingsHandler.class.getDeclaredField("name");
                countField = org.spigotmc.CustomTimingsHandler.class.getDeclaredField("count");
                handlersField.setAccessible(true);
                nameField.setAccessible(true);
                countField.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Queue<org.spigotmc.CustomTimingsHandler> allTimings =
                        (java.util.Queue<org.spigotmc.CustomTimingsHandler>) handlersField.get(null);
                for (org.spigotmc.CustomTimingsHandler h : allTimings) {
                    String n = (String) nameField.get(h);
                    if (n != null && n.contains("onHighSub")) {
                        highTimings = h;
                    }
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            check(highTimings != null, "Wave Q could not locate CustomTimingsHandler for onHighSub");
            // Base uncancelled: L, N, C (HighSub skipped; disabledOverrideReg skipped)
            getServer().getPluginManager().callEvent(new WaveQBaseEvent(false));
            evTrace.append('|');
            // Sub uncancelled: L, N, H, C (useTimings=false -> timings count stays unchanged)
            getServer().getPluginManager().callEvent(new WaveQSubEvent(false));
            evTrace.append('|');
            // Sub cancelled: L, H, C (N skipped due to ignoreCancelled=true)
            getServer().getPluginManager().callEvent(new WaveQSubEvent(true));
            evTrace.append('|');
            try {
                highTimingsBefore = countField.getLong(highTimings);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            // Mid-event useTimings(true) toggle in NORMAL: L, N, T, C AND highTimings.count must increment!
            toggleTimingsInNormal[0] = true;
            getServer().getPluginManager().callEvent(new WaveQSubEvent(false));
            try {
                highTimingsAfter = countField.getLong(highTimings);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        } finally {
            if (getServer().getPluginManager() instanceof org.bukkit.plugin.SimplePluginManager spm) {
                spm.useTimings(false);
            }
            org.bukkit.event.HandlerList.unregisterAll(waveQListener);
            WaveQBaseEvent.getHandlerList().unregister(customSubReg);
            WaveQBaseEvent.getHandlerList().unregister(disabledOverrideReg);
        }
        check("LNC|LNHC|LHC|LNTC".equals(evTrace.toString()) && highTimingsAfter == highTimingsBefore + 1L,
                "Wave Q event dispatch/timings mismatch: trace=" + evTrace
                        + ", timings=" + highTimingsBefore + "->" + highTimingsAfter);

        // Throwing Cancellable.isCancelled() must be caught per registration so subsequent listeners still run (H1)
        final java.util.logging.Logger silentLogger = java.util.logging.Logger.getAnonymousLogger();
        silentLogger.setUseParentHandlers(false);
        final boolean[] ranAfterCancelThrow = new boolean[1];
        org.bukkit.Server dummyServer = (org.bukkit.Server) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (proxy, method, args) -> {
                    if ("isPrimaryThread".equals(method.getName())) return Boolean.TRUE;
                    if ("getLogger".equals(method.getName())) return silentLogger;
                    return null;
                });
        org.bukkit.plugin.SimplePluginManager isolatedPm = new org.bukkit.plugin.SimplePluginManager(dummyServer, null);
        org.bukkit.plugin.RegisteredListener throwCancelFirst = new org.bukkit.plugin.RegisteredListener(
                waveQListener, (l, ev) -> {}, org.bukkit.event.EventPriority.LOWEST, this, true);
        org.bukkit.plugin.RegisteredListener afterThrowSecond = new org.bukkit.plugin.RegisteredListener(
                waveQListener, (l, ev) -> ranAfterCancelThrow[0] = true, org.bukkit.event.EventPriority.HIGH, this, false);
        WaveQThrowingCancelEvent.getHandlerList().register(throwCancelFirst);
        WaveQThrowingCancelEvent.getHandlerList().register(afterThrowSecond);
        try {
            isolatedPm.callEvent(new WaveQThrowingCancelEvent());
        } finally {
            WaveQThrowingCancelEvent.getHandlerList().unregister(throwCancelFirst);
            WaveQThrowingCancelEvent.getHandlerList().unregister(afterThrowSecond);
        }
        check(ranAfterCancelThrow[0], "Wave Q throwing Cancellable.isCancelled() escaped dispatch and blocked subsequent listener");

        // 18b. PersistentEntitySectionManager L1 + byte[] L2 repeated hits, alias, transition & load-status checks
        ChunkPos qVisA = new ChunkPos(221, 1);
        ChunkPos qVisB = new ChunkPos(285, 1); // 64-chunk alias of (221, 1)
        level.entityManager.updateChunkStatus(qVisA, net.minecraft.server.level.FullChunkStatus.ENTITY_TICKING);
        boolean qv1 = level.entityManager.canPositionTick(qVisA); // miss -> L1+L2
        boolean qv2 = level.entityManager.canPositionTick(qVisA); // L1 hit
        boolean qv3 = level.entityManager.canPositionTick(qVisB); // alias miss -> overwrites L1+L2
        boolean qv4 = level.entityManager.canPositionTick(qVisA); // repopulates L1+L2
        level.entityManager.updateChunkStatus(qVisA, net.minecraft.server.level.FullChunkStatus.FULL); // invalidates L1+L2
        boolean qv5 = level.entityManager.canPositionTick(qVisA); // must observe false!
        level.entityManager.updateChunkStatus(qVisA, net.minecraft.server.level.FullChunkStatus.INACCESSIBLE);
        long qLoadKeyLoaded = ChunkPos.pack(2, 1);
        long qLoadKeyMissing = ChunkPos.pack(999, 999);
        boolean ql1 = level.entityManager.areEntitiesLoaded(qLoadKeyLoaded);
        boolean ql2 = level.entityManager.areEntitiesLoaded(qLoadKeyLoaded); // L1 hit
        boolean qlMiss1 = level.entityManager.areEntitiesLoaded(qLoadKeyMissing);
        boolean qlMiss2 = level.entityManager.areEntitiesLoaded(qLoadKeyMissing); // L1 hit
        check(qv1 && qv2 && !qv3 && qv4 && !qv5 && ql1 && ql2 && !qlMiss1 && !qlMiss2,
                "Wave Q entityManager L1/L2 cache mismatch: " + qv1 + "," + qv2 + "," + qv3 + "," + qv4 + "," + qv5
                        + "," + ql1 + "," + ql2 + "," + qlMiss1 + "," + qlMiss2);

        // 18c. ChunkMap.TrackedEntity inline section coords, reflective lastSectionPos resync, cached second tick & passenger sync
        org.bukkit.entity.Pig trackPig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 40.5D, 64.0D, 24.5D), org.bukkit.entity.EntityType.PIG);
        org.bukkit.entity.Pig qRiderPig = (org.bukkit.entity.Pig) world.spawnEntity(new Location(world, 40.5D, 64.0D, 24.5D), org.bukkit.entity.EntityType.PIG);
        net.minecraft.world.entity.Entity nmsTrackPig = ((org.bukkit.craftbukkit.entity.CraftEntity) trackPig).getHandle();
        boolean trackResyncOk = false;
        boolean passengerSyncOk = false;
        try {
            net.minecraft.server.level.ChunkMap cm = level.getChunkSource().chunkMap;
            net.minecraft.server.level.ChunkMap.TrackedEntity te = cm.entityMap.get(nmsTrackPig.getId());
            check(te != null, "Wave Q TrackedEntity for trackPig missing");
            java.lang.reflect.Field lspField = net.minecraft.server.level.ChunkMap.TrackedEntity.class.getDeclaredField("lastSectionPos");
            lspField.setAccessible(true);
            net.minecraft.core.SectionPos expectedSec = net.minecraft.core.SectionPos.of(nmsTrackPig.blockPosition());
            lspField.set(te, net.minecraft.core.SectionPos.of(expectedSec.x() + 5, expectedSec.y(), expectedSec.z() + 5));
            java.lang.reflect.Method tickCm = net.minecraft.server.level.ChunkMap.class.getDeclaredMethod("tick");
            tickCm.setAccessible(true);
            tickCm.invoke(cm); // resyncs reflected lastSectionPos
            boolean firstResync = expectedSec.equals(lspField.get(te));
            tickCm.invoke(cm); // steady-state cached-coord tick
            boolean secondSteady = expectedSec.equals(lspField.get(te));
            trackResyncOk = firstResync && secondSteady;
            // Exercise ServerEntity passenger list identity + change sync
            trackPig.addPassenger(qRiderPig);
            tickCm.invoke(cm);
            boolean hadPassenger = !nmsTrackPig.getPassengers().isEmpty();
            trackPig.eject();
            tickCm.invoke(cm);
            boolean clearedPassenger = nmsTrackPig.getPassengers().isEmpty();
            passengerSyncOk = hadPassenger && clearedPassenger;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        } finally {
            qRiderPig.remove();
            trackPig.remove();
        }
        check(trackResyncOk && passengerSyncOk,
                "Wave Q TrackedEntity/ServerEntity mismatch: resync=" + trackResyncOk + ", pass=" + passengerSyncOk);
        out.append("WAVEQ=").append(evTrace).append(',').append(ranAfterCancelThrow[0]).append(',').append(qv1).append(',').append(qv5)
                .append(',').append(ql1).append(',').append(qlMiss1).append(',').append(trackResyncOk).append(',').append(passengerSyncOk).append('\n');

        out.append("MOVES=").append(moveTrace).append('\n');
        out.append("PHYSICS=").append(physicsTrace).append('\n');

        return sha256(out.toString());
    }

    private static boolean hasUnknownTicket(net.minecraft.world.level.TicketStorage ts, long chunkKey) {
        List<net.minecraft.server.level.Ticket> list = ts.getTickets(chunkKey);
        for (net.minecraft.server.level.Ticket t : list) {
            if (t.getType() == net.minecraft.server.level.TicketType.UNKNOWN) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasUnknownTicketAtLevel(net.minecraft.world.level.TicketStorage ts, long chunkKey, int ticketLevel) {
        List<net.minecraft.server.level.Ticket> list = ts.getTickets(chunkKey);
        for (net.minecraft.server.level.Ticket t : list) {
            if (t.getType() == net.minecraft.server.level.TicketType.UNKNOWN && t.getTicketLevel() == ticketLevel) {
                return true;
            }
        }
        return false;
    }

    private static void setupHopperPair(CraftWorld world, ServerLevel level, int x, int y, int z, Material destMat, ItemStack item) {
        Block dst = world.getBlockAt(x, y - 1, z);
        Block src = world.getBlockAt(x, y, z);
        dst.setType(destMat, false);
        src.setType(Material.HOPPER, false);
        ((Hopper) src.getState()).getInventory().setItem(0, item);
        tickHopper(level, (HopperBlockEntity) level.getBlockEntity(new BlockPos(x, y, z)), 1);
    }

    private static class WaveQBaseEvent extends org.bukkit.event.Event implements org.bukkit.event.Cancellable {
        private static final org.bukkit.event.HandlerList HANDLERS = new org.bukkit.event.HandlerList();
        final boolean shouldCancel;
        private boolean cancelled;

        WaveQBaseEvent(boolean shouldCancel) {
            this.shouldCancel = shouldCancel;
        }

        @Override
        public boolean isCancelled() {
            return this.cancelled;
        }

        @Override
        public void setCancelled(boolean cancel) {
            this.cancelled = cancel;
        }

        @Override
        public org.bukkit.event.HandlerList getHandlers() {
            return HANDLERS;
        }

        public static org.bukkit.event.HandlerList getHandlerList() {
            return HANDLERS;
        }
    }

    private static final class WaveQSubEvent extends WaveQBaseEvent {
        WaveQSubEvent(boolean shouldCancel) {
            super(shouldCancel);
        }
    }

    private static final class WaveQThrowingCancelEvent extends org.bukkit.event.Event implements org.bukkit.event.Cancellable {
        private static final org.bukkit.event.HandlerList HANDLERS = new org.bukkit.event.HandlerList();
        private int cancelCalls;

        @Override
        public boolean isCancelled() {
            if (++this.cancelCalls == 1) {
                throw new RuntimeException("intentional-cancel-throw");
            }
            return false;
        }

        @Override
        public void setCancelled(boolean cancel) {
        }

        @Override
        public org.bukkit.event.HandlerList getHandlers() {
            return HANDLERS;
        }

        public static org.bukkit.event.HandlerList getHandlerList() {
            return HANDLERS;
        }
    }

    private static Object getNoiseBiomeCompat(Object target, int qx, int qy, int qz) {
        try {
            try {
                return target.getClass().getMethod("getNoiseBiome", int.class, int.class, int.class).invoke(target, qx, qy, qz);
            } catch (NoSuchMethodException e) {
                return target.getClass().getMethod("getBiome", int.class, int.class, int.class).invoke(target, qx << 2, qy << 2, qz << 2);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static String sha256(String s) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(dig.length * 2);
            for (byte b : dig) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
