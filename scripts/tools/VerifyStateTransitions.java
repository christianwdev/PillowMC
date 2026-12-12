import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import net.minecraft.SharedConstants;
import net.minecraft.core.IdMapper;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.Fluid;

/** Run against both jars. All transitions must resolve to canonical registry instances. */
public final class VerifyStateTransitions {
    private static final MessageDigest digest;
    private static int transitions;

    static {
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            int blocks = check(Block.BLOCK_STATE_REGISTRY);
            int fluids = check(Fluid.FLUID_STATE_REGISTRY);
            var air = Blocks.AIR.defaultBlockState();
            if (air.trySetValue(BlockStateProperties.POWER, 1) != air) throw new AssertionError("Unknown property");
            invalid(() -> air.setValue(BlockStateProperties.POWER, 1));
            var wire = Blocks.REDSTONE_WIRE.defaultBlockState();
            invalid(() -> wire.setValue(BlockStateProperties.POWER, -1));
            invalid(() -> wire.trySetValue(BlockStateProperties.POWER, 16));
            if (blocks < 35000 || fluids < 10 || transitions < 300000) throw new AssertionError("Incomplete registry");
            System.out.println("TRANSITIONS_OK " + blocks + " " + fluids + " " + transitions + " "
                    + HexFormat.of().formatHex(digest.digest()));
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void invalid(Runnable call) {
        try {
            call.run();
            throw new AssertionError("Expected invalid property or value");
        } catch (IllegalArgumentException expected) {
            digest.update(expected.getMessage().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static <S extends StateHolder<?, S>> int check(IdMapper<S> registry) {
        int count = 0;
        for (S state : registry) {
            if (registry.getId(state) != count++) throw new AssertionError("Registry order");
            // Fluid.toString() includes a process-specific identity hash.
            String label = state instanceof net.minecraft.world.level.material.FluidState fluid
                    ? net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(fluid.getType()) + state.getValues().toList().toString()
                    : state.toString();
            digest.update(label.getBytes(StandardCharsets.UTF_8));
            for (Property<?> key : state.getProperties()) checkProperty(registry, state, key);
        }
        return count;
    }

    private static <S extends StateHolder<?, S>, T extends Comparable<T>> void checkProperty(
            IdMapper<S> registry, S state, Property<T> key) {
        T current = state.getValue(key);
        var possible = key.getPossibleValues();
        T next = possible.get((possible.indexOf(current) + 1) % possible.size());
        if (state.cycle(key) != state.setValue(key, next)) throw new AssertionError("Cycle " + state);
        for (T value : possible) {
            S result = state.setValue(key, value);
            int id = registry.getId(result);
            if (id < 0 || registry.byId(id) != result || state.trySetValue(key, value) != result
                    || !result.getValue(key).equals(value) || result.setValue(key, current) != state) {
                throw new AssertionError("Bad transition " + state + " " + key + "=" + value);
            }
            for (Property<?> other : state.getProperties()) {
                if (other != key && !state.getValue(other).equals(result.getValue(other))) {
                    throw new AssertionError("Unexpected change to " + other);
                }
            }
            for (int shift = 0; shift < 32; shift += 8) digest.update((byte) (id >>> shift));
            transitions++;
        }
    }
}
