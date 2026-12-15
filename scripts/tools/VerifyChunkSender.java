package dev.pillowmc.test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Runs only on a disposable server. Supply actual ticking chunks to the production sender. */
public final class VerifyChunkSender extends JavaPlugin implements Listener {
    private boolean testedLateReady;
    @Override public void onEnable() {
        if (Boolean.getBoolean("probe.flight")) {
            Bukkit.getPluginManager().registerEvents(this, this);
            return;
        }
        var world = (CraftWorld) Bukkit.getWorlds().getFirst();
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) world.setChunkForceLoaded(x, z, true);
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                verify(world.getHandle().getChunkSource().chunkMap);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            } finally {
                Bukkit.shutdown();
            }
        }, 60);
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        var player = ((CraftPlayer) event.getPlayer()).getHandle();
        int multiplier = Integer.getInteger("probe.multiplier", 20);
        player.getAbilities().flyingSpeed = 0.05F * multiplier;
        player.onUpdateAbilities();
        // A packet per server tick lets the client pace flight even during a long generation stall.
        Bukkit.getScheduler().runTaskTimer(this, task -> {
            if (!event.getPlayer().isOnline()) {
                task.cancel();
                return;
            }
            event.getPlayer().sendExperienceChange(0.5F, 7);
            if (!testedLateReady) verifyDelayedReady(player);
        }, 1, 1);
        getLogger().info("FLIGHT_SPEED_" + multiplier + "X");
    }

    private static long chunkKey(ChunkPos pos) {
        try {
            return (Long) ChunkPos.class.getMethod("pack").invoke(pos);
        } catch (NoSuchMethodException ignored) {
            try {
                return (Long) ChunkPos.class.getMethod("toLong").invoke(pos);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // A completed sendSync future makes the holder readable before its main-thread
    // continuation runs. Replay that continuation after delivery to the real client.
    private void verifyDelayedReady(ServerPlayer player) {
        var pos = player.chunkPosition();
        var sender = player.connection.chunkSender;
        if (!player.getChunkTrackingView().contains(pos) || sender.isPending(chunkKey(pos))) return;
        var map = player.level().getChunkSource().chunkMap;
        var holder = map.getUpdatingChunkIfPresent(chunkKey(pos));
        if (holder == null || holder.getChunkToSend() == null) return;
        testedLateReady = true;
        try {
            var ready = ChunkMap.class.getDeclaredMethod("onChunkReadyToSend", ChunkHolder.class, LevelChunk.class);
            ready.setAccessible(true);
            ready.invoke(map, holder, holder.getChunkToSend());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        if (sender.isPending(chunkKey(pos))) throw new AssertionError("Late readiness requeued " + pos);
        getLogger().info("LATE_READY_OK " + pos);
    }

    @SuppressWarnings("unchecked")
    private static List<LevelChunk> collect(Method method, PlayerChunkSender sender, ChunkMap map, ChunkPos pos)
            throws ReflectiveOperationException {
        return (List<LevelChunk>) method.invoke(sender, map, pos);
    }

    private void verify(ChunkMap map) throws ReflectiveOperationException {
        var method = PlayerChunkSender.class.getDeclaredMethod("collectChunksToSend", ChunkMap.class, ChunkPos.class);
        method.setAccessible(true);
        var quota = PlayerChunkSender.class.getDeclaredField("batchQuota");
        quota.setAccessible(true);
        var ready = new ArrayList<ChunkPos>();
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            var pos = new ChunkPos(x, z);
            if (map.getChunkToSend(chunkKey(pos)) == null) throw new AssertionError("Fixture not ready " + pos);
            ready.add(pos);
        }
        var random = new Random(114862L);
        for (int trial = 0; trial < 500; trial++) {
            boolean memory = trial % 11 == 0;
            var sender = new PlayerChunkSender(memory);
            var center = new ChunkPos(100 + random.nextInt(40), -100 - random.nextInt(40));
            if (map.getChunkToSend(chunkKey(center)) != null) throw new AssertionError("Fixture unexpectedly loaded");
            // This unavailable position is nearer than every ready chunk. It must not use a slot.
            sender.markChunkPendingToSend(center);
            Collections.shuffle(ready, random);
            for (var pos : ready) {
                sender.markChunkPendingToSend(pos);
                sender.markChunkPendingToSend(map.getChunkToSend(chunkKey(pos)));
            }
            int cap = trial % 32;
            quota.setFloat(sender, cap + 0.5F);
            var sent = collect(method, sender, map, center);
            var expected = ready.stream().mapToInt(center::distanceSquared).sorted()
                    .limit(memory ? ready.size() : cap).boxed().toList();
            var actual = sent.stream().map(chunk -> center.distanceSquared(chunk.getPos())).toList();
            if (!expected.equals(actual)) throw new AssertionError("Trial " + trial + " expected " + expected + " got " + actual);
            var delivered = new HashSet<ChunkPos>();
            for (var chunk : sent) {
                if (!delivered.add(chunk.getPos())) throw new AssertionError("Duplicate " + chunk.getPos());
            }
            for (var pos : ready) {
                if (sender.isPending(chunkKey(pos)) == delivered.contains(pos)) throw new AssertionError("Queue mismatch " + pos);
            }
            quota.setFloat(sender, 64);
            var rest = collect(method, sender, map, center);
            if (rest.size() != ready.size() - sent.size()) throw new AssertionError("Missing remainder");
            if (!sender.isPending(chunkKey(center))) throw new AssertionError("Dropped waiting chunk");
            sender.dropChunk(null, center); // Pending drops must never dereference the connection.
            if (sender.isPending(chunkKey(center))) throw new AssertionError("Stale after drop");
        }
        getLogger().info("SENDER_OK 500 batches, unavailable nearest, ties, duplicates, quotas, retry and drop");
    }
}
