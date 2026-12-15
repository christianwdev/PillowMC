package dev.pillowmc.test;

import java.util.HashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.java.JavaPlugin;

/** Stock Spigot delegates section reads but keeps the inherited biome edits private. */
public final class VerifyChunkWrappers extends JavaPlugin {
    @Override public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                verify((CraftWorld) Bukkit.getWorlds().getFirst());
                getLogger().info("WRAPPERS_OK both modes and independent biomes");
            } finally {
                Bukkit.shutdown();
            }
        });
    }

    private void verify(CraftWorld world) {
        var level = world.getHandle();
        var chunk = level.getChunk(-1, 0);
        var forest = level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.FOREST);
        boolean hasWritableCtor = hasWritableImposterCtor();
        boolean[] modes = hasWritableCtor ? new boolean[]{false, true} : new boolean[]{false};
        boolean useQuartBiome = hasNoiseBiomeMethod(chunk.getClass());
        int bx = useQuartBiome ? -1 : -4;
        int by = useQuartBiome ? 25 : 100;
        int bz = 0;
        for (boolean writable : modes) {
            var view = newImposterProtoChunk(chunk, writable);
            var twin = newImposterProtoChunk(chunk, writable);
            if (view.getSections() != chunk.getSections() || view.getSkyLightSources() != chunk.getSkyLightSources())
                throw new AssertionError("Detached sections or lighting");
            for (int i = 0; i < chunk.getSections().length; ++i) {
                if (view.getSection(i) != chunk.getSection(i)) throw new AssertionError("Wrong section " + i);
            }
            if ((view.getBlockTicks() == chunk.getBlockTicks()) != writable
                    || (view.getFluidTicks() == chunk.getFluidTicks()) != writable) throw new AssertionError("Ticks");
            var pos = new BlockPos(-4, 100, 0);
            var before = chunk.getBlockState(pos);
            var changed = Blocks.DIAMOND_BLOCK.defaultBlockState();
            view.setBlockState(pos, changed, 0);
            if (chunk.getBlockState(pos) != (writable ? changed : before)) throw new AssertionError("Block edit");
            if (writable) view.setBlockState(pos, before, 0);

            var original = getBiomeCompat(chunk, useQuartBiome, bx, by, bz);
            var collectBiomes = findCollectBiomesInPalette();
            if (collectBiomes != null) {
                var visible = new HashSet<Holder<Biome>>();
                invokeCollectBiomes(collectBiomes, view, visible);
                if (visible.contains(forest) || visible.isEmpty()) throw new AssertionError("Unexpected starting palette");
                view.setBiome(bx, by, bz, forest);
                var edited = new HashSet<Holder<Biome>>();
                invokeCollectBiomes(collectBiomes, view, edited);
                visible.add(forest);
                if (!visible.equals(edited) || getBiomeCompat(view, useQuartBiome, bx, by, bz) != original
                        || getBiomeCompat(chunk, useQuartBiome, bx, by, bz) != original) throw new AssertionError("Biome delegation");
                var untouched = new HashSet<Holder<Biome>>();
                invokeCollectBiomes(collectBiomes, twin, untouched);
                visible.remove(forest);
                if (!visible.equals(untouched)) throw new AssertionError("Shared placeholder palette");
            } else {
                view.setBiome(bx, by, bz, forest);
                if (getBiomeCompat(view, useQuartBiome, bx, by, bz) != original
                        || getBiomeCompat(chunk, useQuartBiome, bx, by, bz) != original) throw new AssertionError("Biome delegation");
            }
        }
    }

    private static void invokeCollectBiomes(java.lang.reflect.Method method, ImposterProtoChunk view, HashSet<Holder<Biome>> out) {
        try {
            method.invoke(view, out);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static java.lang.reflect.Method findCollectBiomesInPalette() {
        try {
            return ImposterProtoChunk.class.getMethod("collectBiomesInPalette", java.util.Set.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static boolean hasWritableImposterCtor() {
        try {
            ImposterProtoChunk.class.getConstructor(net.minecraft.world.level.chunk.LevelChunk.class, boolean.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static ImposterProtoChunk newImposterProtoChunk(net.minecraft.world.level.chunk.LevelChunk chunk, boolean writable) {
        try {
            try {
                return ImposterProtoChunk.class.getConstructor(net.minecraft.world.level.chunk.LevelChunk.class, boolean.class)
                        .newInstance(chunk, writable);
            } catch (NoSuchMethodException e) {
                return ImposterProtoChunk.class.getConstructor(net.minecraft.world.level.chunk.LevelChunk.class)
                        .newInstance(chunk);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean hasNoiseBiomeMethod(Class<?> cls) {
        try {
            cls.getMethod("getNoiseBiome", int.class, int.class, int.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Holder<Biome> getBiomeCompat(Object target, boolean useQuartBiome, int x, int y, int z) {
        try {
            String name = useQuartBiome ? "getNoiseBiome" : "getBiome";
            return (Holder<Biome>) target.getClass().getMethod(name, int.class, int.class, int.class).invoke(target, x, y, z);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
