package dev.pillowmc.test;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.ai.goal.Goal;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPig;
import org.bukkit.entity.Pig;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityAirChangeEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Passive mobs with their normal AI plus a flagless, every-tick goal. Runs on stock too. */
public final class VerifyActiveMobs extends JavaPlugin implements Listener {
    private static final class Counter extends Goal {
        int ticks;
        public boolean canUse() { return true; }
        public boolean requiresUpdateEveryTick() { return true; }
        public void tick() { ticks++; }
    }

    private final int count = Integer.getInteger("probe.mobs", 64);
    private final int warmup = count >= 512 ? 120 : 20;
    private final int measured = count >= 512 ? 100 : 30;
    private final Pig[] pigs = new Pig[count];
    private final Counter[] goals = new Counter[count];
    private final int[] first = new int[count];
    private final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private int tick, events;
    private long allocated;
    private Pig changing;

    @Override public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::step, 1L, 1L);
    }

    @EventHandler public void air(EntityAirChangeEvent event) {
        if (changing == null) return;
        if (event.getEntity() != changing || event.getAmount() != 250) throw new AssertionError("air callback");
        if ((events++ & 1) == 0) event.setCancelled(true);
        else event.setAmount(299);
    }

    private void step() {
        if (tick == 0) {
            World world = Bukkit.getWorlds().getFirst();
            for (int x = -3; x <= 2; x++) for (int z = -3; z <= 2; z++) world.setChunkForceLoaded(x, z, true);
        } else if (tick == 5) {
            World world = Bukkit.getWorlds().getFirst();
            for (int i = 0; i < count; i++) {
                Pig pig = world.spawn(new Location(world, (i % 32 - 16) * 0.75, -60, (i / 32 - 10) * 0.75), Pig.class);
                pigs[i] = pig;
                var mob = ((CraftPig) pig).getHandle();
                if (!pig.isValid() || !mob.defaultActivationState || !pig.hasAI()) throw new AssertionError("inactive pig");
                mob.goalSelector.addGoal(0, goals[i] = new Counter());
            }
        } else if (tick >= 5 + warmup) {
            int pass = tick - 5 - warmup;
            if (pass == measured) {
                long bytes = bean.getCurrentThreadAllocatedBytes() - allocated;
                for (int i = 0; i < count; i++) {
                    if (!pigs[i].isValid() || goals[i].ticks - first[i] != measured)
                        throw new AssertionError("skipped AI " + i + " ran " + (goals[i].ticks - first[i]));
                }
                if (events != count * measured) throw new AssertionError("missing callbacks " + events);
                long[] times = MinecraftServer.getServer().getTickTimesNanos().clone();
                Arrays.sort(times);
                getLogger().info("MOBS_OK count=" + count + " ticks=" + measured + " events=" + events +
                    " bytes=" + bytes + " tick50=" + times[49] + " tick95=" + times[94]);
                Bukkit.shutdown();
                tick++;
                return;
            }
            if (pass > measured) return;
            if (pass == 0) {
                for (int i = 0; i < count; i++) first[i] = goals[i].ticks;
                allocated = bean.getCurrentThreadAllocatedBytes();
            }
            for (Pig pig : pigs) {
                int expected = (events & 1) == 0 ? pig.getRemainingAir() : 299;
                changing = pig;
                pig.setRemainingAir(250);
                changing = null;
                if (pig.getRemainingAir() != expected) throw new AssertionError("air write " + pig.getRemainingAir());
            }
        }
        tick++;
    }
}
