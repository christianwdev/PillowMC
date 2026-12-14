package dev.pillowmc.test;

import java.lang.reflect.Field;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.storage.TagValueInput;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockCookEvent;
import org.bukkit.event.inventory.FurnaceStartSmeltEvent;
import org.bukkit.event.inventory.HopperInventorySearchEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Run alone on a disposable flat server. The same tests also run on stock Spigot. */
public final class VerifyHopperBatches extends JavaPlugin implements Listener {
    private final HopperBlockEntity[] hoppers = new HopperBlockEntity[100];
    private final BarrelBlockEntity[] barrels = new BarrelBlockEntity[100];
    private ServerLevel level;
    private int searches;
    private int moves;
    private int checks;

    @Override
    public void onEnable() {
        CraftWorld world = (CraftWorld) Bukkit.getWorlds().getFirst();
        level = world.getHandle();
        world.setChunkForceLoaded(0, 0, true);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                verify();
                getLogger().info("BATCH_CHECK_OK " + checks);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            } finally {
                Bukkit.shutdown();
            }
        }, 50);
    }

    @EventHandler
    public void search(HopperInventorySearchEvent event) {
        searches++;
    }

    @EventHandler
    public void move(InventoryMoveItemEvent event) {
        moves++;
        event.setCancelled(true);
    }

    private void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private void tick(int count) {
        for (int i = 0; i < count; i++) level.tickBlockEntities();
    }

    private int savedCooldown(HopperBlockEntity hopper) {
        return hopper.saveWithoutMetadata(level.registryAccess()).getIntOr("TransferCooldown", -99);
    }

    private void field(int expected, int cooldown) {
        for (int i = 0; i < hoppers.length; i++) {
            check(barrels[i].getItem(0).getCount() == expected, "destination " + i + " expected " + expected);
            check(hoppers[i].getItem(0).getCount() == 64 - expected, "source " + i);
            check(savedCooldown(hoppers[i]) == cooldown, "saved cooldown " + i + " expected " + cooldown);
        }
    }

    private void grouped() throws Exception {
        if (!Boolean.getBoolean("pillow.test.expectBatch")) return;
        Field field = HopperBlockEntity.class.getDeclaredField("batch");
        field.setAccessible(true);
        if (field.get(hoppers[50]) == null) throw new AssertionError("Batch was not exercised");
    }

    private void verify() throws Exception {
        for (int i = 0; i < hoppers.length; i++) {
            BlockPos pos = new BlockPos(2 + i % 10, 143, 2 + i / 10);
            level.setBlock(pos.below(), Blocks.BARREL.defaultBlockState(), 2);
            level.setBlock(pos, Blocks.HOPPER.defaultBlockState(), 2);
            hoppers[i] = (HopperBlockEntity) level.getBlockEntity(pos);
            barrels[i] = (BarrelBlockEntity) level.getBlockEntity(pos.below());
            hoppers[i].setItem(0, new ItemStack(Items.STONE, 64));
        }
        tick(1);
        field(1, 8);
        tick(4);
        grouped();
        field(1, 4);
        tick(4);
        grouped();
        field(2, 8);
        tick(3);
        Bukkit.getPluginManager().registerEvents(this, this);
        try {
            tick(5);
            check(moves == 100 && searches == 200, "late registration " + moves + "/" + searches);
            field(2, 8);
        } finally {
            HandlerList.unregisterAll((Listener) this);
        }
        tick(8);
        field(3, 8);
        grouped();
        // A live reference becomes full partway through a group. Earlier pairs
        // must not be processed twice when the suffix returns to Spigot.
        ItemStack destination = barrels[50].getItem(0);
        destination.setCount(64);
        tick(8);
        check(barrels[50].getItem(1).getCount() == 1, "slot transition");
        destination.setCount(4);
        barrels[50].getContents().set(1, ItemStack.EMPTY);
        field(4, 8);
        tick(2);
        grouped();
        ItemStack old = hoppers[50].getItem(0);
        hoppers[50].getContents().set(0, old.copy());
        tick(6);
        check(old.getCount() == 60, "stale source");
        field(5, 8);
        tick(2);
        grouped();
        ItemStack previous = barrels[50].getItem(0);
        barrels[50].getContents().set(0, previous.copy());
        tick(6);
        check(previous.getCount() == 5, "stale barrel");
        field(6, 8);

        tick(3);
        grouped();
        BlockPos pos = hoppers[50].getBlockPos();
        level.setBlock(pos.above(), Blocks.BARREL.defaultBlockState(), 2);
        BarrelBlockEntity above = (BarrelBlockEntity) level.getBlockEntity(pos.above());
        above.setItem(0, new ItemStack(Items.COAL, 1));
        tick(5);
        check(above.isEmpty() && hoppers[50].getItem(1).is(Items.COAL), "new source");
        level.setBlock(pos.above(), Blocks.AIR.defaultBlockState(), 2);
        field(7, 8);

        tick(2);
        grouped();
        level.setBlock(pos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.ENABLED, false), 2);
        tick(6);
        check(barrels[50].getItem(0).getCount() == 7 && savedCooldown(hoppers[50]) == 0, "disabled");
        check(barrels[51].getItem(0).getCount() == 8, "neighbor of disabled hopper");
        level.setBlock(pos, Blocks.HOPPER.defaultBlockState(), 2);
        tick(1);
        check(barrels[50].getItem(0).getCount() == 8, "re-enabled");

        // The first 40+ pairs can regroup even with a neighboring hopper out of phase.
        tick(2);
        BlockPos source = hoppers[20].getBlockPos();
        BlockPos comparator = source.west();
        level.setBlock(comparator.below(), Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(comparator, Blocks.COMPARATOR.defaultBlockState().setValue(ComparatorBlock.FACING, Direction.EAST), 2);
        check(!level.getBlockTicks().hasScheduledTick(comparator, Blocks.COMPARATOR), "comparator setup");
        tick(5);
        check(level.getBlockTicks().hasScheduledTick(comparator, Blocks.COMPARATOR), "new comparator");
        check(barrels[20].getItem(0).getCount() == 9, "comparator source");
        level.setBlock(comparator, Blocks.AIR.defaultBlockState(), 2);
        tick(2);
        BlockPos below = source.below();
        level.setBlock(below, Blocks.AIR.defaultBlockState(), 2);
        level.setBlock(below, Blocks.BARREL.defaultBlockState(), 2);
        tick(6);
        check(((BarrelBlockEntity) level.getBlockEntity(below)).getItem(0).getCount() == 1, "barrel replacement");
        verifyIdle();
        verifyLoaded();
        verifyCooking();
    }

    private void verifyIdle() throws Exception {
        for (int i = 0; i < hoppers.length; i++) {
            BlockPos pos = new BlockPos(2 + i % 10, 180, 2 + i / 10);
            level.setBlock(pos.below(), Blocks.BARREL.defaultBlockState(), 2);
            level.setBlock(pos, Blocks.HOPPER.defaultBlockState(), 2);
            hoppers[i] = (HopperBlockEntity) level.getBlockEntity(pos);
            barrels[i] = (BarrelBlockEntity) level.getBlockEntity(pos.below());
        }
        tick(3);
        grouped();
        for (HopperBlockEntity hopper : hoppers) check(savedCooldown(hopper) == 0, "idle cooldown");

        hoppers[99].getContents().set(4, new ItemStack(Items.IRON_INGOT));
        tick(1);
        check(barrels[99].getItem(0).is(Items.IRON_INGOT), "inserted into last slot");
        tick(1);
        grouped();
        BlockPos pos = hoppers[95].getBlockPos();
        level.setBlock(pos.above(), Blocks.BARREL.defaultBlockState(), 2);
        BarrelBlockEntity above = (BarrelBlockEntity) level.getBlockEntity(pos.above());
        above.setItem(0, new ItemStack(Items.DIAMOND));
        tick(1);
        check(above.isEmpty() && hoppers[95].getItem(0).is(Items.DIAMOND), "new inventory above idle hopper");
        tick(1);
        grouped();
        BlockPos pickup = hoppers[50].getBlockPos();
        var item = level.getWorld().dropItem(new org.bukkit.Location(level.getWorld(),
                pickup.getX() + 0.5, pickup.getY() + 1.1, pickup.getZ() + 0.5),
                new org.bukkit.inventory.ItemStack(org.bukkit.Material.COAL));
        tick(1);
        check(item.isDead() && hoppers[50].getItem(0).is(Items.COAL), "item entering an idle group");
        check(savedCooldown(hoppers[50]) == 8, "pickup cooldown");
    }

    private void loadField(int count, int cooldown) {
        HopperBlockEntity example = new HopperBlockEntity(BlockPos.ZERO, Blocks.HOPPER.defaultBlockState());
        example.setItem(0, new ItemStack(Items.STONE, count));
        var data = example.saveWithoutMetadata(level.registryAccess());
        data.putInt("TransferCooldown", cooldown);
        for (int i = 0; i < hoppers.length; i++) {
            hoppers[i].loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), data));
            barrels[i].clearContent();
        }
    }

    private void shared(int moved) throws Exception {
        if (!Boolean.getBoolean("pillow.test.expectBatch")) return;
        Field group = HopperBlockEntity.class.getDeclaredField("batch");
        group.setAccessible(true);
        Object batch = group.get(hoppers[50]);
        if (batch == null) throw new AssertionError("Missing private group");
        Field amount = batch.getClass().getDeclaredField("moved");
        amount.setAccessible(true);
        if (amount.getInt(batch) != moved) throw new AssertionError("Wrong shared count");
    }

    private void verifyLoaded() throws Exception {
        // Reuse the idle field after removing the inventory above it.
        level.setBlock(hoppers[95].getBlockPos().above(), Blocks.AIR.defaultBlockState(), 2);
        loadField(64, -1);
        tick(20);
        shared(3);
        var saved = barrels[50].saveWithoutMetadata(level.registryAccess());
        check(saved.getListOrEmpty("Items").getCompoundOrEmpty(0).getIntOr("count", 0) == 3, "barrel saved first");
        shared(3);
        field(3, 5);

        loadField(64, 0);
        tick(18);
        shared(3);
        var hopperSave = hoppers[50].saveWithoutMetadata(level.registryAccess());
        check(hopperSave.getListOrEmpty("Items").getCompoundOrEmpty(0).getIntOr("count", 0) == 61, "hopper saved first");
        check(hopperSave.getIntOr("TransferCooldown", 0) == 7, "saved private clock");
        tick(7);
        shared(4);
        field(4, 8);

        loadField(64, -1);
        var contents = barrels[50].getContents();
        tick(17);
        shared(3);
        ItemStack retained = contents.getFirst();
        check(retained.getCount() == 3, "read through previously obtained list");
        tick(8);
        check(retained.getCount() == 4, "retained reference after direct read");
        field(4, 8);

        loadField(64, -1);
        ItemStack before = hoppers[50].getItem(0);
        tick(17);
        check(before.getCount() == 61, "retained reference before grouping");
        field(3, 8);

        loadField(64, -1);
        tick(17);
        shared(3);
        ItemStack old = hoppers[50].getContents().set(0, new ItemStack(Items.STONE, 61));
        check(old.getCount() == 61, "replacement returns the current count");
        tick(8);
        check(old.getCount() == 61, "old reference detached");
        field(4, 8);

        // Clearing a destination barrel or source hopper with a live deferred batch must release it
        loadField(64, -1);
        tick(17);
        shared(3);
        barrels[50].clearContent();
        check(barrels[50].getItem(0).isEmpty(), "cleared barrel is empty");
        tick(8);
        check(barrels[50].getItem(0).getCount() == 1, "cleared barrel only receives post-clear transfer");
        check(hoppers[50].getItem(0).getCount() == 60, "source reflects pre-clear + post-clear transfers");

        loadField(64, -1);
        tick(17);
        shared(3);
        hoppers[50].clearContent();
        check(hoppers[50].getItem(0).isEmpty(), "cleared hopper is empty");
        tick(8);
        check(hoppers[50].getItem(0).isEmpty(), "cleared hopper stays empty");
        check(barrels[50].getItem(0).getCount() == 3, "barrel keeps only pre-clear transfers");

        loadField(64, -1);
        tick(10);
        shared(2);
        BlockPos above = hoppers[51].getBlockPos().above();
        level.setBlock(above, Blocks.STONE.defaultBlockState(), 2);
        tick(7);
        field(3, 8);
        level.setBlock(above, Blocks.AIR.defaultBlockState(), 2);

        loadField(64, -1);
        BarrelBlockEntity example = new BarrelBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        example.setItem(0, new ItemStack(Items.STONE, 62));
        var initialBarrel = example.saveWithoutMetadata(level.registryAccess());
        for (BarrelBlockEntity barrel : barrels) {
            barrel.loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), initialBarrel));
        }
        tick(9);
        shared(2);
        var full = barrels[50].saveWithoutMetadata(level.registryAccess());
        check(full.getListOrEmpty("Items").getCompoundOrEmpty(0).getIntOr("count", 0) == 64, "full barrel snapshot");
        tick(8);
        check(barrels[50].getItem(0).getCount() == 64 && barrels[50].getItem(1).getCount() == 1, "next slot");
        check(hoppers[50].getItem(0).getCount() == 61, "source after full stack");

        loadField(64, -1);
        tick(10);
        shared(2);
        Bukkit.getPluginManager().registerEvents(this, this);
        try {
            tick(7);
            field(2, 8);
        } finally {
            HandlerList.unregisterAll((Listener) this);
        }

        loadField(3, -1);
        tick(9);
        shared(2);
        tick(8);
        for (int i = 0; i < hoppers.length; i++) {
            check(hoppers[i].isEmpty(), "last item left source " + i);
            check(barrels[i].getItem(0).getCount() == 3, "last item reached barrel " + i);
            check(savedCooldown(hoppers[i]) == 8, "last item cooldown " + i);
        }
    }

    private static final class CookingListener implements Listener {
        int starts;
        int finishes;

        @EventHandler
        public void start(FurnaceStartSmeltEvent event) {
            starts++;
            event.setTotalCookTime(2);
        }

        @EventHandler
        public void finish(BlockCookEvent event) {
            if (++finishes == 1) {
                event.setCancelled(true);
            } else {
                event.setResult(new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIAMOND, 2));
            }
        }
    }

    private void verifyCooking() {
        BlockPos pos = new BlockPos(5, 210, 5);
        level.setBlock(pos, Blocks.FURNACE.defaultBlockState(), 2);
        AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) level.getBlockEntity(pos);
        furnace.setItem(0, new ItemStack(Items.COBBLESTONE, 6));
        furnace.setItem(1, new ItemStack(Items.COAL, 2));
        CookingListener listener = new CookingListener();
        Bukkit.getPluginManager().registerEvents(listener, this);
        try {
            tick(2);
            check(listener.starts == 1 && listener.finishes == 1, "cooking callbacks");
            check(furnace.getItem(2).isEmpty() && furnace.getItem(0).getCount() == 6, "cancelled smelt");
            tick(2);
            check(listener.starts == 2 && listener.finishes == 2, "retry callbacks");
            check(furnace.getItem(2).is(Items.DIAMOND) && furnace.getItem(2).getCount() == 2, "custom output");
            check(furnace.getItem(0).getCount() == 5, "custom smelt input");
        } finally {
            HandlerList.unregisterAll(listener);
        }
        furnace.setItem(2, ItemStack.EMPTY);
        tick(1);
        check(furnace.cookingTimer == 1 && furnace.cookingTotalTime == 200, "cooking after listener removal");
        furnace.cookingTimer = 199;
        tick(1);
        check(furnace.getItem(2).is(Items.STONE) && furnace.getItem(2).getCount() == 1, "normal output");
        check(listener.starts == 2 && listener.finishes == 2, "no stale cooking listeners");
    }
}
