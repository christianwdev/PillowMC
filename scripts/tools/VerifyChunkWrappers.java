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
        for (boolean writable : new boolean[]{false, true}) {
            var view = new ImposterProtoChunk(chunk, writable);
            var twin = new ImposterProtoChunk(chunk, writable);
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

            var original = chunk.getNoiseBiome(-1, 25, 0);
            var visible = new HashSet<Holder<Biome>>();
            view.collectBiomesInPalette(visible);
            if (visible.contains(forest) || visible.isEmpty()) throw new AssertionError("Unexpected starting palette");
            view.setBiome(-1, 25, 0, forest);
            var edited = new HashSet<Holder<Biome>>();
            view.collectBiomesInPalette(edited);
            visible.add(forest);
            if (!visible.equals(edited) || view.getNoiseBiome(-1, 25, 0) != original
                    || chunk.getNoiseBiome(-1, 25, 0) != original) throw new AssertionError("Biome delegation");
            var untouched = new HashSet<Holder<Biome>>();
            twin.collectBiomesInPalette(untouched);
            visible.remove(forest);
            if (!visible.equals(untouched)) throw new AssertionError("Shared placeholder palette");
        }
    }
}
