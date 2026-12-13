package dev.pillowmc.test;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;

/** Run unmodified on stock and PillowMC. Every viewer has a real loopback connection. */
public final class VerifyTracking extends JavaPlugin {
    private final int count = Integer.getInteger("probe.players", 2);
    private final int size = Integer.getInteger("probe.stands", 32);
    private final int warm = size >= 512 ? 80 : 5;
    private final int runs = size >= 512 ? 100 : 10;
    private final boolean measureMemory = Boolean.getBoolean("probe.memory");
    private final ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final List<ServerPlayer> players = new ArrayList<>();
    private final List<ArmorStand> stands = new ArrayList<>();
    private final BoundingBox box = new BoundingBox(-10, 85, -10, 10, 100, 10);
    private CraftWorld world;
    private ChunkMap map;
    private Location home;
    private ArmorStand target;
    private Player viewer;
    private int tick;
    private long nanos, bytes, queryNanos, queryBytes, hits;

    public void onEnable() {
        String launch = System.getProperty("probe.launch");
        if (launch != null) {
            int cpus = Integer.getInteger("probe.cpus");
            boolean c2 = launch.equals("c2");
            var vm = ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            long maxHeap = (cpus == 2 ? 512L : 4096L) << 20;
            if (Runtime.getRuntime().availableProcessors() != cpus || Runtime.getRuntime().maxMemory() != maxHeap
                    || Boolean.parseBoolean(vm.getVMOption("TieredCompilation").getValue()) == c2
                    || Boolean.parseBoolean(vm.getVMOption("UseCompactObjectHeaders").getValue()) != (cpus == 2)
                    || !java.util.Objects.equals(System.getenv("MALLOC_ARENA_MAX"),
                            launch.equals("control") ? null : (cpus == 2 ? "2" : "4")))
                throw new AssertionError("Wrong launch settings for " + launch);
        }
        if (Boolean.getBoolean("probe.elastic")) {
            long max = Runtime.getRuntime().maxMemory();
            if (max != 4L * 1024 * 1024 * 1024 || !"4".equals(System.getenv("MALLOC_ARENA_MAX"))) {
                throw new AssertionError("Expected 4 GiB heap and MALLOC_ARENA_MAX=4");
            }
            getLogger().info("Verified 4 GiB heap limit and glibc arena setting");
        }
        if (Boolean.getBoolean("probe.small")) {
            long max = Runtime.getRuntime().maxMemory();
            int cpus = Runtime.getRuntime().availableProcessors();
            if (max != 512L * 1024 * 1024 || cpus != 2) throw new AssertionError("Budget " + max + " bytes, " + cpus + " CPUs");
            getLogger().info("Verified 512 MiB heap limit and two logical CPUs");
        }
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            try { step(); }
            catch (Exception e) { throw new AssertionError(e); }
        }, 1L, 1L);
    }

    private ArmorStand spawn(double x, double z) {
        return world.spawn(new Location(world, x, 90, z), ArmorStand.class, stand -> {
            stand.setGravity(false);
            stand.setInvulnerable(true);
        });
    }

    private void sweep() {
        for (ServerPlayer player : players) map.move(player);
    }

    private void verify(boolean first) {
        sweep();
        var tracked = target.getTrackedBy();
        for (ServerPlayer player : players) {
            var p = player.getBukkitEntity();
            if (tracked.contains(p) != (first || !p.equals(viewer))) throw new AssertionError("viewers at " + tick + ": " + tracked);
        }
    }

    private int range(Entity e) throws Exception {
        var tracker = map.entityMap.get(e.getEntityId());
        Method method = tracker.getClass().getDeclaredMethod("getEffectiveRange");
        method.setAccessible(true);
        return (int) method.invoke(tracker);
    }

    private void passengers() throws Exception {
        int base = range(target);
        var seat = spawn(1, 1);
        var rider = world.spawn(home, org.bukkit.entity.Pig.class, pig -> pig.setAI(false));
        if (!target.addPassenger(seat) || !seat.addPassenger(rider)) throw new AssertionError("mount");
        int expected = base;
        for (Entity e : List.of(seat, rider)) {
            int distance = ((CraftEntity) e).getHandle().getType().clientTrackingRange() * 16;
            expected = Math.max(expected, MinecraftServer.getServer().getScaledTrackingDistance(distance));
        }
        if (expected <= base || range(target) != expected) throw new AssertionError("nested range " + base + "/" + expected);
        verify(true);
        rider.remove();
        seat.remove();
        if (range(target) != base) throw new AssertionError("stale range");
    }

    private void checkQueryOrder() {
        var markers = new ArrayList<ArmorStand>();
        for (int x : new int[]{-1, 1}) for (int z : new int[]{-1, 1}) for (int y : new int[]{-1, 1}) {
            ArmorStand stand = spawn(x, z);
            if (!stand.teleport(new Location(world, x, y, z))) throw new AssertionError("marker");
            markers.add(stand);
        }
        // Stock walks a sorted set of packed section keys. X is signed, Z and Y are unsigned.
        markers.sort(java.util.Comparator.comparingLong(e ->
            net.minecraft.core.SectionPos.asLong(e.getLocation().getBlockX() >> 4,
                e.getLocation().getBlockY() >> 4, e.getLocation().getBlockZ() >> 4)));
        var bounds = new BoundingBox(-2, -2, -2, 2, 5, 2);
        var visited = new ArrayList<Entity>();
        var results = world.getNearbyEntities(bounds, e -> {
            if (!markers.contains(e)) return false;
            visited.add(e);
            if (visited.size() == 1) {
                if (!world.getNearbyEntities(bounds).containsAll(markers)) throw new AssertionError("reentrant query");
                markers.getLast().remove();
            }
            return visited.size() % 2 == 0;
        });
        if (!visited.equals(markers) || !new ArrayList<>(results).equals(List.of(
                markers.get(1), markers.get(3), markers.get(5), markers.get(7)))) throw new AssertionError("query order " +
                visited.stream().map(markers::indexOf).toList());
        results.clear();
        var sentinel = new IllegalStateException("filter failure");
        try {
            world.getNearbyEntities(bounds, e -> { throw sentinel; });
            throw new AssertionError("swallowed filter failure");
        } catch (IllegalStateException expected) {
            if (expected != sentinel) throw expected;
        }
        if (!new ArrayList<>(world.getNearbyEntities(bounds)).equals(markers.subList(0, 7)))
            throw new AssertionError("stale query after filter failure");
        markers.forEach(Entity::remove);
    }

    private void step() throws Exception {
        if (tick == 0 && Bukkit.getOnlinePlayers().size() != count) return;
        if (Bukkit.getOnlinePlayers().size() != count) throw new AssertionError("lost client");
        tick++;
        if (tick == 6) {
            world = (CraftWorld) Bukkit.getWorlds().getFirst();
            // Plugin-managed worlds can put our overlapping clients in survival.
            if (Boolean.getBoolean("probe.preventCramming") && !world.setGameRule(org.bukkit.GameRule.MAX_ENTITY_CRAMMING, 0))
                throw new AssertionError("could not configure test world cramming");
            map = world.getHandle().getChunkSource().chunkMap;
            home = new Location(world, -0.5, 90, -0.5);
            for (int i = 0; i < count; i++) {
                var player = (CraftPlayer) Bukkit.getPlayerExact("View" + i);
                if (!player.teleport(home)) throw new AssertionError("teleport");
                players.add(player.getHandle());
            }
            viewer = players.getFirst().getBukkitEntity();
            target = spawn(0, 0);
            if (!target.isValid()) throw new AssertionError("test entity spawn cancelled");
            getLogger().info("TARGET " + target.getEntityId());
        } else if (tick == 30) {
            verify(true);
            passengers();
            // Verify ChunkMap.getPlayers(ChunkPos, false/true), SynchedEntityData/ServerEntity lazy trackedDataValues, and PlayerList vanish privacy
            var targetChunk = new net.minecraft.world.level.ChunkPos(0, 0);
            var chunkPlayers = map.getPlayers(targetChunk, false);
            for (ServerPlayer sp : players) {
                if (!chunkPlayers.contains(sp)) throw new AssertionError("getPlayers missing " + sp.getScoreboardName());
            }
            target.setCustomName("PillowMetaCheck");
            target.setCustomNameVisible(true);
            var nmsTarget = ((CraftEntity) target).getHandle();
            var dirty = nmsTarget.getEntityData().packDirty();
            if (dirty == null || dirty.isEmpty()) throw new AssertionError("expected dirty entity data");
            if (nmsTarget.getEntityData().packDirty() != null) throw new AssertionError("expected clean after packDirty");
            viewer.hideEntity(this, target);
            verify(false);
        } else if (tick == 32) {
            viewer.showEntity(this, target);
            verify(true);
            if (!"PillowMetaCheck".equals(target.getCustomName())) throw new AssertionError("lost custom name after re-pair");
            if (players.size() >= 2) {
                Player other = players.get(1).getBukkitEntity();
                viewer.hidePlayer(this, other);
                if (viewer.canSee(other)) throw new AssertionError("vanished player visible");
                MinecraftServer.getServer().getPlayerList().tick();
                viewer.showPlayer(this, other);
                if (!viewer.canSee(other)) throw new AssertionError("unvanished player hidden");
            }
        } else if (tick == 34) {
            viewer.teleport(home.clone().add(-128, 0, 0));
            verify(false);
        } else if (tick == 38) {
            viewer.teleport(home);
        } else if (tick == 65) {
            verify(true);
            target.remove();
            checkQueryOrder();
            for (int i = 0; i < size; i++) {
                // Half in range and half outside the default 64-block armor stand range.
                stands.add(spawn((i % 16) - 8 + ((i & 16) == 0 ? 0 : 76), (i / 32 % 16) - 8));
            }
        } else if (tick > 70 && tick <= 70 + warm + runs) {
            if (tick == 71) checkField();
            long startBytes = bean.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            sweep();
            long time = System.nanoTime() - start;
            long allocated = bean.getCurrentThreadAllocatedBytes() - startBytes;
            long qStart = System.nanoTime();
            int found = 0;
            for (int i = 0; i < count; i++) found += world.getNearbyEntities(box, e -> e instanceof ArmorStand).size();
            long elapsed = System.nanoTime() - qStart;
            long qAllocated = bean.getCurrentThreadAllocatedBytes() - startBytes - allocated;
            if (found != size / 2 * count) throw new AssertionError("nearby " + found);
            if (tick > 70 + warm) {
                nanos += time;
                bytes += allocated;
                queryNanos += elapsed;
                queryBytes += qAllocated;
                hits += found;
                if (measureMemory && tick >= 210 && tick % 5 == 0) getLogger().info("TRACKING_SAMPLE " + tick);
            }
        } else if (tick == 71 + warm + runs) {
            checkField();
            long[] samples = MinecraftServer.getServer().getTickTimesNanos().clone();
            Arrays.sort(samples);
            getLogger().info("TRACKING_OK players=" + count + " stands=" + size + " runs=" + runs +
                " ns=" + nanos + " bytes=" + bytes + " queryNs=" + queryNanos + " queryBytes=" + queryBytes +
                " hits=" + hits + " tick50=" + samples[49] + " tick95=" + samples[94]);
        }
    }

    private void checkField() {
        for (ServerPlayer player : players) {
            if (!player.isAlive()) throw new AssertionError("dead test client " + player.getScoreboardName());
        }
        String required = System.getProperty("probe.plugins", "");
        if (!required.isEmpty()) {
            for (String name : required.split(",")) {
                if (!Bukkit.getPluginManager().isPluginEnabled(name)) throw new AssertionError("disabled " + name);
            }
            getLogger().info("ENABLED " + required);
        }
        sweep();
        for (int i = 0; i < size; i++) {
            int actual = stands.get(i).getTrackedBy().size();
            if (actual != ((i & 16) == 0 ? count : 0)) throw new AssertionError("stand " + i + " tracked by " + actual);
        }
    }
}
