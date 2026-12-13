package dev.pillowmc.test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.InflaterInputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.java.JavaPlugin;

/** Hold worker tasks until after real Bukkit edits, then serialize the oldest version last. */
public final class VerifySaveSnapshots extends JavaPlugin {
    @Override public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                verify((CraftWorld) Bukkit.getWorlds().getFirst());
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                Bukkit.shutdown();
            }
        });
    }

    private void verify(CraftWorld world) throws Exception {
        var level = world.getHandle();
        var chunk = level.getChunk(-1, 0);
        var tasks = new ArrayList<Runnable>();
        var expected = new ArrayList<byte[]>();
        var pending = new ArrayList<CompletableFuture<IOWorker.PrecompressedChunk>>();
        var materials = new Material[]{Material.STONE, Material.GRANITE, Material.DIRT, Material.OBSIDIAN,
                Material.SANDSTONE, Material.BRICKS, Material.GOLD_BLOCK, Material.IRON_BLOCK,
                Material.DIAMOND_BLOCK, Material.COAL_BLOCK, Material.COPPER_BLOCK, Material.REDSTONE_BLOCK,
                Material.LAPIS_BLOCK, Material.QUARTZ_BLOCK, Material.AMETHYST_BLOCK, Material.GLASS, Material.TUFF};
        for (int i = 0; i < materials.length; i++) {
            world.getBlockAt(-1 - (i & 15), 64, i >> 4).setType(materials[i], false);
            var reference = SerializableChunkData.copyOf(level, chunk);
            byte[] bytes = encode(reference.write());
            if (!Arrays.equals(bytes, encode(reference.write()))) throw new AssertionError("Repeat write changed NBT");
            if (!expected.isEmpty() && Arrays.equals(bytes, expected.getLast())) throw new AssertionError("Missing edit");
            expected.add(bytes);
            pending.add(SerializableChunkData.saveAsync(level, chunk, tasks::add));
        }
        world.getBlockAt(-1, 64, 0).setType(Material.CHEST, false);
        if (tasks.size() != materials.length || pending.stream().anyMatch(CompletableFuture::isDone))
            throw new AssertionError("Worker did not wait for release");
        Collections.reverse(tasks);
        try (var worker = Executors.newSingleThreadExecutor()) {
            tasks.forEach(worker::execute);
            for (int i = 0; i < pending.size(); i++) {
                var saved = pending.get(i).get(15, TimeUnit.SECONDS);
                byte[] data = saved.compressed();
                if (data == null || data.length < 6 || data[4] != 2) throw new AssertionError("Missing zlib record");
                if (saved.tag() != null) throw new AssertionError("Precompressed snapshot retained raw CompoundTag " + i);
                CompoundTag inflated = RegionFile.decompressPrecompressedChunk(data);
                if (inflated == null || !Arrays.equals(expected.get(i), encode(inflated))) throw new AssertionError("Changed snapshot " + i);
                try (var in = new InflaterInputStream(new ByteArrayInputStream(data, 5, data.length - 5))) {
                    if (!Arrays.equals(expected.get(i), in.readAllBytes())) throw new AssertionError("Changed bytes " + i);
                }
            }
        }
        if (world.getBlockAt(-1, 64, 0).getType() != Material.CHEST) throw new AssertionError("Live chunk changed");
        getLogger().info("SAVE_SNAPSHOTS_OK " + expected.size() + " reverse-order saves");
    }

    private static byte[] encode(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(bytes));
        return bytes.toByteArray();
    }
}
