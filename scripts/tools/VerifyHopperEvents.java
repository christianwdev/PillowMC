package dev.pillowmc.test;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Barrel;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.HopperInventorySearchEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.java.JavaPlugin;

/** Integration test for an isolated, disposable Spigot server. */
public final class VerifyHopperEvents extends JavaPlugin implements Listener {
    private int pushes, sources, destinations;
    private boolean cancel;
    private Inventory redirect;

    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                verify();
                getLogger().info("HOPPER_CHECK_OK");
            } finally {
                Bukkit.shutdown();
            }
        });
    }

    @EventHandler
    public void search(HopperInventorySearchEvent event) {
        if (event.getContainerType() == HopperInventorySearchEvent.ContainerType.DESTINATION) {
            destinations++;
            if (redirect != null) event.setInventory(redirect);
        } else {
            sources++;
        }
    }

    @EventHandler
    public void move(InventoryMoveItemEvent event) {
        if (event.getSource().getType() == org.bukkit.event.inventory.InventoryType.HOPPER) {
            pushes++;
            if (cancel) event.setCancelled(true);
            else event.setItem(new org.bukkit.inventory.ItemStack(Material.DIAMOND));
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void tick(ServerLevel level, HopperBlockEntity hopper, int times) {
        BlockPos pos = hopper.getBlockPos();
        for (int i = 0; i < times; i++) {
            HopperBlockEntity.pushItemsTick(level, pos, level.getBlockState(pos), hopper);
        }
    }

    private void verify() {
        CraftWorld world = (CraftWorld) Bukkit.getWorlds().getFirst();
        ServerLevel level = world.getHandle();
        BlockPos pos = new BlockPos(7, 140, 7);
        level.setBlock(pos.below(), Blocks.BARREL.defaultBlockState(), 2);
        level.setBlock(pos, Blocks.HOPPER.defaultBlockState(), 2);
        HopperBlockEntity hopper = (HopperBlockEntity) level.getBlockEntity(pos);
        Container barrel = (Container) level.getBlockEntity(pos.below());
        hopper.setItem(0, new ItemStack(Items.STONE, 8));
        tick(level, hopper, 1);
        check(barrel.getItem(0).getCount() == 1 && hopper.getItem(0).getCount() == 7, "initial insert");
        tick(level, hopper, 7);
        check(barrel.getItem(0).getCount() == 1, "cooldown");
        tick(level, hopper, 1);
        check(barrel.getItem(0).getCount() == 2, "merge");

        Bukkit.getPluginManager().registerEvents(this, this);
        try {
            cancel = true;
            tick(level, hopper, 8);
            check(pushes == 1 && destinations == 1 && sources == 1, "callbacks after registration");
            check(barrel.getItem(0).getCount() == 2 && hopper.getItem(0).getCount() == 6, "cancellation");
            cancel = false;
            level.setBlock(pos.east(3), Blocks.BARREL.defaultBlockState(), 2);
            redirect = ((Barrel) world.getBlockAt(10, 140, 7).getState()).getInventory();
            tick(level, hopper, 8);
            check(pushes == 2 && destinations == 2 && sources == 2, "callback counts");
            check(redirect.contains(Material.DIAMOND) && hopper.getItem(0).getCount() == 5
                    && barrel.getItem(0).getCount() == 2, "redirection and item replacement");
        } finally {
            HandlerList.unregisterAll((Listener) this);
        }
        tick(level, hopper, 8);
        check(pushes == 2 && destinations == 2 && sources == 2 && barrel.getItem(0).getCount() == 3, "unregister");

        int amount = level.spigotConfig.hopperAmount;
        try {
            level.spigotConfig.hopperAmount = 3;
            for (int i = 0; i < barrel.getContainerSize(); i++) barrel.setItem(i, new ItemStack(Items.STONE, 64));
            barrel.getItem(0).setCount(63);
            tick(level, hopper, 8);
            check(barrel.getItem(0).getCount() == 64 && hopper.getItem(0).getCount() == 3, "partial transfer");
            tick(level, hopper, 8);
            check(hopper.getItem(0).getCount() == 3, "full destination");
        } finally {
            level.spigotConfig.hopperAmount = amount;
        }

        for (int x : new int[]{7, 14, 15}) {
            BlockPos source = new BlockPos(x, 145, x - 2);
            BlockPos comparator = source.east(2);
            level.setBlock(source, Blocks.BARREL.defaultBlockState(), 2);
            level.setBlock(source.east(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(comparator.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(comparator, Blocks.COMPARATOR.defaultBlockState().setValue(ComparatorBlock.FACING, Direction.WEST), 2);
            Container input = (Container) level.getBlockEntity(source);
            check(!level.getBlockTicks().hasScheduledTick(comparator, Blocks.COMPARATOR), "comparator setup");
            input.setItem(0, new ItemStack(Items.STONE, 32));
            input.setChanged();
            check(level.getBlockTicks().hasScheduledTick(comparator, Blocks.COMPARATOR), "comparator at " + comparator);
        }
    }
}
