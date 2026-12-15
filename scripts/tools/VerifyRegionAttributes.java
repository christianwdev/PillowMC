package dev.pillowmc.verify;

import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.generator.CraftLimitedRegion;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.java.JavaPlugin;

/** Test-only plugin for a fresh disposable world. See the benchmark guide. */
public final class VerifyRegionAttributes extends JavaPlugin {
    @Override
    public void onEnable() {
        if (Boolean.getBoolean("pillowmc.verifyRegionAttributes")) {
            Bukkit.getScheduler().runTask(this, this::verify);
        }
    }

    private void verify() {
        World world = Bukkit.getWorlds().getFirst();
        var comparisons = new AtomicInteger();
        var failure = new AtomicReference<Throwable>();
        BlockPopulator probe = new BlockPopulator() {
            @Override
            public void populate(WorldInfo info, Random random, int x, int z, LimitedRegion region) {
                if (failure.get() != null) return;
                try {
                    var level = ((CraftLimitedRegion) region).getHandle();
                    var actual = level.environmentAttributes();
                    if (actual != level.environmentAttributes()) throw new AssertionError("Unstable attribute reader");
                    var expected = expectedAttributesCompat(level);
                    // Cross section and chunk edges while remaining inside the region.
                    for (int i = -1; i <= 16; i++) {
                        var pos = new BlockPos(x * 16 + i, 32 + i * 4, z * 16 + 15 - i);
                        for (var attribute : BuiltInRegistries.ENVIRONMENT_ATTRIBUTE) {
                            if (!Objects.equals(actual.getValue(attribute, pos), expected.getValue(attribute, pos))) {
                                throw new AssertionError("Attribute mismatch at " + pos + " for " + attribute);
                            }
                            comparisons.incrementAndGet();
                        }
                    }
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            }
        };
        world.getPopulators().add(probe);
        try {
            world.getChunkAt(-62500, 62500);
            world.getChunkAt(62500, -62500);
            if (failure.get() != null) throw new AssertionError(failure.get());
            if (comparisons.get() == 0) throw new AssertionError("No fresh population callbacks");
            getLogger().info("Verified " + comparisons.get() + " region attribute queries");
        } finally {
            world.getPopulators().remove(probe);
        }
    }

    private static net.minecraft.world.attribute.EnvironmentAttributeReader expectedAttributesCompat(
            net.minecraft.world.level.WorldGenLevel level) throws Exception {
        var builder = EnvironmentAttributeSystem.builder();
        try {
            var addStatic = builder.getClass().getMethod("addStaticLayers", net.minecraft.world.level.LevelAccessor.class);
            addStatic.invoke(builder, level);
            return builder.build();
        } catch (NoSuchMethodException ignored) {
            // MC 26.2 WorldGenRegion.environmentAttributes() returns EnvironmentAttributeReader.EMPTY
            return net.minecraft.world.attribute.EnvironmentAttributeReader.EMPTY;
        }
    }
}
