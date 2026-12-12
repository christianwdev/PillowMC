package dev.pillowmc.test;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.lighting.ParallelChunkLighter;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.java.JavaPlugin;

/** Direct exercise of the optional lighter without enabling it for world generation. */
public final class VerifyParallelLight extends JavaPlugin {
    @Override public void onEnable() {
        var world = (CraftWorld) Bukkit.getWorlds().getFirst();
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                    world.setChunkForceLoaded(x, z, true);
                    world.getChunkAt(x, z);
                }
                verify(world);
            } finally {
                Bukkit.shutdown();
            }
        });
    }

    private void verify(CraftWorld world) {
        var source = world.getHandle().getChunkSource();
        var engine = source.getLightEngine();
        var center = source.getChunk(0, 0, true);
        StaticCache2D.Initializer<GenerationChunkHolder> lookup =
                (x, z) -> source.chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(x, z));
        if (ParallelChunkLighter.lightChunk(engine, StaticCache2D.create(0, 0, 0, lookup), center) != null) {
            throw new AssertionError("Missing neighbors should request fallback");
        }
        var grid = StaticCache2D.create(0, 0, 1, lookup);
        int checked = 0;
        // Reuse the same worker with a local source, a negative neighbor, then no source.
        for (int sx : new int[]{8, -1, -32}) {
            if (sx != -32) world.getBlockAt(sx, 64, 8).setType(Material.GLOWSTONE, false);
            var result = ParallelChunkLighter.lightChunk(engine, grid, center);
            if (result == null || result.minLightSec != -5) throw new AssertionError("No full light result");
            for (int y = 48; y < 80; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int section = (y >> 4) - result.minLightSec;
                var layer = result.blockLayers == null ? null : result.blockLayers[section];
                int actual = layer == null ? 0 : layer.get(x, y & 15, z);
                int expected = Math.max(0, 15 - Math.abs(x - sx) - Math.abs(y - 64) - Math.abs(z - 8));
                if (actual != expected) {
                    throw new AssertionError("Source " + sx + " at " + x + "," + y + "," + z
                            + " expected " + expected + ", got " + actual);
                }
                if (sx != -32 && y > 64 && result.skyLayers[section].get(x, y & 15, z) != 15) {
                    throw new AssertionError("Open sky dimmed at " + x + "," + y + "," + z);
                }
                checked++;
            }
            if (sx != -32) world.getBlockAt(sx, 64, 8).setType(Material.AIR, false);
        }
        getLogger().info("PARALLEL_LIGHT_OK " + checked + " cells, fallback, cross-border and source removal");
    }
}
