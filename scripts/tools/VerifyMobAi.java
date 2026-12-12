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
import net.minecraft.world.entity.ai.memory.MemorySlot;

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

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            for (var flag : Flag.values()) verifyFlag(flag);
            var memory = MemorySlot.<Object>create();
            var value = new Object();
            memory.set(value, 1);
            memory.tick();
            check(memory.value() == value && memory.hasExpired(), "Expiry boundary");
            memory.set(value, 2);
            memory.tick();
            check(memory.timeToLive() == 1, "Refresh same reference");
            memory.tick();
            memory.tick();
            check(!memory.hasValue() && memory.value() == null, "Expired value retained");
            memory.set(value);
            memory.tick();
            check(!memory.canExpire() && memory.value() == value, "Permanent memory lost");
            memory.clear();
            check(memory.value() == null, "Stale memory after clear");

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
        var calls = new AtomicInteger();
        selector.removeAllGoals(goal -> { calls.incrementAndGet(); return goal == replacement; });
        check(calls.get() == 4 && replacement.stops == 1, "Removal callbacks differ from stock");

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
}
