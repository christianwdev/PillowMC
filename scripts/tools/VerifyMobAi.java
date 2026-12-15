import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.Goal.Flag;
import net.minecraft.world.entity.ai.goal.GoalSelector;

/** Run unchanged against stock and PillowMC. Exercise mutations between and inside callbacks. */
public final class VerifyMobAi {
    private static class Probe extends Goal {
        int starts, stops, ticks;
        boolean usable = true;
        @Override public boolean canUse() { return usable; }
        @Override public void start() { starts++; }
        @Override public void stop() { stops++; }
        @Override public void tick() { ticks++; }
    }

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            for (var flag : Flag.values()) verifyFlag(flag);
            verifyVisibility();
            verifySelectorGrowth();
            verifyMemorySlotCompat();

            var key = Attributes.MAX_HEALTH;
            var defaults = AttributeSupplier.builder().add(key, 20).build();
            var map = new AttributeMap(defaults);
            check(map.hasAttribute(key) && map.getValue(key) == 20, "Supplier lookup");
            var instance = map.getInstance(key);
            instance.setBaseValue(37);
            check(map.getInstance(key) == instance && map.getBaseValue(key) == 37, "Lost live instance");
            check(defaults.getBaseValue(key) == 20 && new AttributeMap(defaults).getValue(key) == 20, "Shared mutation");
            check(map.getInstance(Attributes.ARMOR) == null && !map.hasAttribute(Attributes.ARMOR), "Missing attribute");
            System.out.println("Verified " + Flag.values().length + " goal flags, callback mutations, memory expiry and attributes");
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void verifyVisibility() {
        var storage = new EntityPersistentStorage<Entity>() {
            public java.util.concurrent.CompletableFuture<ChunkEntities<Entity>> loadEntities(ChunkPos pos) {
                return new java.util.concurrent.CompletableFuture<>();
            }
            public void storeEntities(ChunkEntities<Entity> chunk) { throw new AssertionError(); }
            public void flush(boolean sync) { throw new AssertionError(); }
        };
        var manager = new PersistentEntitySectionManager<>(Entity.class, null, storage);
        var random = new java.util.Random(303);
        boolean[] ticking = new boolean[256];
        for (int i = 0; i < 8192; i++) {
            int slot = random.nextInt(256);
            var pos = new ChunkPos((slot % 16 - 8) * 64, slot / 16 - 8);
            var status = Visibility.values()[random.nextInt(3)];
            manager.updateChunkStatus(pos, status);
            ticking[slot] = status.isTicking();
            for (int probe : new int[]{slot, random.nextInt(256), slot}) {
                var other = new ChunkPos((probe % 16 - 8) * 64, probe / 16 - 8);
                var block = new BlockPos(other.getMinBlockX() + 15, -5, other.getMinBlockZ());
                check(manager.canPositionTick(other) == ticking[probe], "Chunk visibility " + i);
                check(manager.canPositionTick(block) == ticking[probe], "Block visibility " + i);
            }
        }
    }

    private static void verifySelectorGrowth() {
        var selector = new GoalSelector();
        selector.tick();
        selector.tickRunningGoals(false);
        var probes = new Probe[96];
        var order = new java.util.ArrayList<Integer>();
        for (int i = 0; i < probes.length; i++) {
            int index = i;
            probes[i] = new Probe() {
                @Override public void tick() { order.add(index); }
                @Override public boolean requiresUpdateEveryTick() { return index % 2 == 0; }
            };
            selector.addGoal(i, probes[i]);
        }
        selector.tick();
        check(order.equals(java.util.stream.IntStream.range(0, 96).boxed().toList()), "Goal order after growth");
        order.clear();
        selector.tickRunningGoals(false);
        check(order.equals(java.util.stream.IntStream.range(0, 48).map(i -> 2 * i).boxed().toList()), "Reduced tick");
        boolean stopsOnRemoveAll = SharedConstants.getCurrentVersion().dataVersion().version() >= 4800;
        selector.removeAllGoals(goal -> true);
        selector.tick();
        for (Probe p : probes) check(p.starts == 1 && p.stops == (stopsOnRemoveAll ? 1 : 0), "Removal after growth");
        selector.addGoal(1, probes[0]);
        selector.tick();
        check(probes[0].starts == 2, "Reuse after clear");
    }

    private static void verifyFlag(Flag flag) {
        var selector = new GoalSelector();
        var first = new Probe();
        first.getFlags().add(flag);
        selector.addGoal(3, first);
        selector.disableControlFlag(flag);
        selector.tick();
        check(first.starts == 0, "Mutated flag ignored " + flag);
        selector.enableControlFlag(flag);
        selector.tick();
        check(first.starts == 1 && first.ticks == 1, "Enabled goal did not start");
        var replacement = new Probe() {
            @Override public EnumSet<Flag> getFlags() { return EnumSet.of(flag); }
        };
        selector.addGoal(1, replacement);
        selector.tick();
        check(first.stops == 1 && replacement.ticks == 1, "Overridden flags ignored");
        boolean stopsOnRemoveAll = SharedConstants.getCurrentVersion().dataVersion().version() >= 4800;
        var calls = new AtomicInteger();
        selector.removeAllGoals(goal -> { calls.incrementAndGet(); return goal == replacement; });
        if (stopsOnRemoveAll) {
            check(calls.get() == 4 && replacement.stops == 1, "Removal callbacks differ from stock");
        } else {
            check(calls.get() == 2 && replacement.stops == 0, "Removal callbacks differ from stock");
        }

        var changing = new GoalSelector();
        changing.addGoal(1, new Probe() {
            @Override public void start() { changing.disableControlFlag(flag); }
        });
        var later = new Probe();
        later.setFlags(EnumSet.of(flag));
        changing.addGoal(2, later);
        changing.tick();
        check(later.starts == 0, "Disabled flag snapshot survived a callback");

        var lateFlags = new GoalSelector();
        var claiming = new Probe() {
            @Override public boolean canUse() { setFlags(EnumSet.of(flag)); return true; }
        };
        lateFlags.addGoal(1, claiming);
        lateFlags.addGoal(2, later);
        lateFlags.tick();
        check(later.starts == 0, "Flag acquired in canUse was not locked");
    }

    private static void verifyMemorySlotCompat() throws Exception {
        Class<?> slotCls;
        try {
            slotCls = Class.forName("net.minecraft.world.entity.ai.memory.MemorySlot");
        } catch (ClassNotFoundException e) {
            return; // MemorySlot introduced in 26.1
        }
        Object memory = slotCls.getMethod("create").invoke(null);
        Object value = new Object();
        var setTtl = slotCls.getMethod("set", Object.class, long.class);
        var setPerm = slotCls.getMethod("set", Object.class);
        var tick = slotCls.getMethod("tick");
        var getVal = slotCls.getMethod("value");
        var hasExp = slotCls.getMethod("hasExpired");
        var ttl = slotCls.getMethod("timeToLive");
        var hasVal = slotCls.getMethod("hasValue");
        var canExp = slotCls.getMethod("canExpire");
        setTtl.invoke(memory, value, 1L);
        tick.invoke(memory);
        check(getVal.invoke(memory) == value && (boolean) hasExp.invoke(memory), "Expiry boundary");
        setTtl.invoke(memory, value, 2L);
        tick.invoke(memory);
        check((long) ttl.invoke(memory) == 1L, "Refresh same reference");
        tick.invoke(memory);
        tick.invoke(memory);
        check(!(boolean) hasVal.invoke(memory) && getVal.invoke(memory) == null, "Expired value retained");
        setPerm.invoke(memory, value);
        tick.invoke(memory);
        check(!(boolean) canExp.invoke(memory) && getVal.invoke(memory) == value, "Permanent memory lost");
        slotCls.getMethod("clear").invoke(memory);
        check(getVal.invoke(memory) == null, "Stale memory after clear");
    }
}
