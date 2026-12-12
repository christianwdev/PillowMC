package dev.pillowmc.compat;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.world.block.BlockTypes;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag.State;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.ryanhamshire.GriefPrevention.GriefPrevention;
import net.coreprotect.CoreProtect;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.node.Node;
import net.luckperms.api.util.Tristate;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.WorldType;
import org.bukkit.plugin.java.JavaPlugin;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.options.CreateWorldOptions;

/** Installed in a disposable server alongside real plugins. Two separate JVMs share one world. */
public final class PluginProbe extends JavaPlugin {
    private static final UUID OWNER = UUID.fromString("995c6ea6-6cc9-4a84-8f70-3aa02d42a645");
    private static final UUID NEIGHBOR = UUID.fromString("5a50c294-8628-4670-bfb0-b3d4bcf0032a");
    private static final String SECOND = "probe_flat";
    private static final long SEED = 34172245L;
    private static final String GROUP = "probe-builders";
    private static final String NODE = "pillowprobe.build";
    private boolean read;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    @Override public void onEnable() {
        String phase = System.getProperty("probe.phase");
        check(List.of("write", "read").contains(phase), "Missing phase");
        read = phase.equals("read");
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                for (String name : getDescription().getDepend()) {
                    var plugin = Bukkit.getPluginManager().getPlugin(name);
                    check(plugin != null && plugin.isEnabled(), name + " is disabled");
                    getLogger().info("PROBE_VERSION " + name + " " + plugin.getDescription().getVersion());
                }
                World world = Bukkit.getWorld("world");
                check(world != null && world.getSeed() == 114862964781274189L, "Wrong seed");
                edit(world);
                protection(world);
                claims(world);
                multiverse();
                placeholders(world);
                permissions();
                audit(world);
            } catch (Throwable failure) {
                fail(failure);
            }
        }, 40);
    }

    private void fail(Throwable error) {
        getLogger().log(java.util.logging.Level.SEVERE, "PROBE_FAILED", error);
        Bukkit.shutdown();
    }

    private void edit(World world) throws Exception {
        var adapter = BukkitAdapter.adapt(world);
        var area = new CuboidRegion(adapter, BlockVector3.at(-17, 63, -1), BlockVector3.at(16, 66, 16));
        var we = WorldEdit.getInstance();
        if (!read) {
            verifyBlocks(world, Material.AIR);
            var edit = we.newEditSession(adapter);
            try (edit) {
                check(edit.setBlocks(area, BlockTypes.STONE.getDefaultState()) == 2448, "Initial fill");
            }
            verifyBlocks(world, Material.STONE);
            try (var undo = we.newEditSession(adapter)) {
                edit.undo(undo);
            }
            verifyBlocks(world, Material.AIR);
            try (var redo = we.newEditSession(adapter)) {
                edit.redo(redo);
            }
        }
        verifyBlocks(world, Material.STONE);
        check(world.getBlockAt(-18, 63, 0).getType() == Material.AIR, "Outside edit changed");
        getLogger().info("PROBE_OK WorldEdit 2448");
    }

    private static void verifyBlocks(World world, Material material) {
        for (int x = -17; x <= 16; x++) {
            for (int y = 63; y <= 66; y++) {
                for (int z = -1; z <= 16; z++) {
                    check(world.getBlockAt(x, y, z).getType() == material, "Edit mismatch " + x + "," + y + "," + z);
                }
            }
        }
    }

    private void protection(World world) throws Exception {
        var manager = WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(world));
        check(manager != null, "No region manager");
        if (!read) {
            var outer = new ProtectedCuboidRegion("outer", BlockVector3.at(-17, 0, -17), BlockVector3.at(16, 100, 16));
            outer.setFlag(Flags.PVP, State.DENY);
            manager.addRegion(outer);
            var inner = new ProtectedCuboidRegion("inner", BlockVector3.at(-1, 50, -1), BlockVector3.at(1, 70, 1));
            inner.setPriority(10);
            inner.setFlag(Flags.PVP, State.ALLOW);
            manager.addRegion(inner);
            manager.saveChanges();
        }
        for (int x = -18; x <= 17; x++) {
            var regions = manager.getApplicableRegions(BlockVector3.at(x, 64, 0));
            State expected = x < -17 || x > 16 ? null : Math.abs(x) <= 1 ? State.ALLOW : State.DENY;
            check(regions.queryState(null, Flags.PVP) == expected, "Region priority at " + x);
        }
        getLogger().info("PROBE_OK WorldGuard 36");
    }

    private void claims(World world) {
        var store = ((GriefPrevention) Bukkit.getPluginManager().getPlugin("GriefPrevention")).dataStore;
        if (!read) {
            var result = store.createClaim(world, 80, 112, 0, 90, -40, -16, OWNER, null, null, null);
            check(result.succeeded, "Create claim");
            check(!store.createClaim(world, 110, 140, 0, 90, -40, -16, NEIGHBOR, null, null, null).succeeded,
                    "Overlapping claim accepted");
        }
        for (int x = 79; x <= 113; ++x) {
            var claim = store.getClaimAt(new Location(world, x, 64, -25), false, null);
            check(x == 79 || x == 113 ? claim == null : claim != null && OWNER.equals(claim.getOwnerID()), "Claim at " + x);
        }
        getLogger().info("PROBE_OK GriefPrevention 35");
    }

    private void multiverse() {
        var manager = MultiverseCoreApi.get().getWorldManager();
        if (!read) {
            var result = manager.createWorld(CreateWorldOptions.worldName(SECOND).seed(SEED)
                    .worldType(WorldType.FLAT).generateStructures(false)
                    .generatorSettings("{\"biome\":\"minecraft:plains\",\"layers\":[{\"block\":\"minecraft:stone\",\"height\":4}]}"));
            if (result.isFailure()) throw new AssertionError("Create world " + result.getFailureReason());
        }
        World world = Bukkit.getWorld(SECOND);
        check(manager.isWorld(SECOND) && world != null && world.getSeed() == SEED, "Multiverse registration or seed");
        var block = world.getBlockAt(-17, 80, 16);
        if (!read) block.setType(Material.EMERALD_BLOCK, false);
        check(block.getType() == Material.EMERALD_BLOCK, "Lost second-world edit");
        getLogger().info("PROBE_OK Multiverse-Core 1");
    }

    private void placeholders(World world) {
        var expansion = new PlaceholderExpansion() {
            public String getIdentifier() { return "pillowprobe"; }
            public String getAuthor() { return "PillowMC"; }
            public String getVersion() { return "1"; }
            @Override public String onRequest(OfflinePlayer ignored, String parameter) {
                return parameter.equals("block") ? world.getBlockAt(-17, 63, -1).getType().name() : null;
            }
        };
        check(expansion.register(), "Expansion registration");
        String key = "%pillowprobe_block%";
        check(PlaceholderAPI.setPlaceholders((OfflinePlayer) null, key + "/%pillowprobe_missing%")
                .equals("STONE/%pillowprobe_missing%"), "Placeholder resolution");
        check(expansion.unregister(), "Expansion removal");
        check(PlaceholderAPI.setPlaceholders((OfflinePlayer) null, key).equals(key), "Stale expansion");
        getLogger().info("PROBE_OK PlaceholderAPI 3");
    }

    private void permissions() throws Exception {
        var manager = LuckPermsProvider.get().getGroupManager();
        var group = read ? manager.loadGroup(GROUP).get(10, TimeUnit.SECONDS).orElseThrow()
                : manager.createAndLoadGroup(GROUP).get(10, TimeUnit.SECONDS);
        if (!read) {
            group.data().add(Node.builder(NODE).build());
            group.data().add(Node.builder(NODE + ".deny").value(false).build());
            manager.saveGroup(group).get(10, TimeUnit.SECONDS);
        }
        var permissions = group.getCachedData().getPermissionData();
        check(permissions.checkPermission(NODE) == Tristate.TRUE, "Lost grant");
        check(permissions.checkPermission(NODE + ".deny") == Tristate.FALSE, "Lost denial");
        check(permissions.checkPermission("pillowprobe.unknown") == Tristate.UNDEFINED, "Unknown node");
        getLogger().info("PROBE_OK LuckPerms 3");
    }

    private void audit(World world) {
        var api = ((CoreProtect) Bukkit.getPluginManager().getPlugin("CoreProtect")).getAPI();
        var block = world.getBlockAt(-32, 71, 32);
        if (!read) {
            block.setType(Material.GOLD_BLOCK, false);
            check(api.logPlacement("ProbeActor", block.getState()), "Placement refused");
            check(api.logRemoval("ProbeActor", block.getState()), "Removal refused");
            block.setType(Material.AIR, false);
            finish();
            return;
        }
        check(block.getType() == Material.AIR, "Removal lost");
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                int placed = 0, removed = 0;
                for (String[] raw : api.blockLookup(block, 3600)) {
                    var row = api.parseResult(raw);
                    if (!row.getPlayer().equalsIgnoreCase("ProbeActor") || row.getType() != Material.GOLD_BLOCK) continue;
                    check(row.getX() == -32 && row.getY() == 71 && row.getZ() == 32, "Audit coordinates");
                    if (row.getActionId() == 1) placed++;
                    if (row.getActionId() == 0) removed++;
                }
                check(placed == 1 && removed == 1, "Audit rows " + placed + "/" + removed);
                Bukkit.getScheduler().runTask(this, this::finish);
            } catch (Throwable failure) {
                Bukkit.getScheduler().runTask(this, () -> fail(failure));
            }
        });
    }

    private void finish() {
        getLogger().info("PROBE_OK CoreProtect 2");
        getLogger().info("PROBE_COMPLETE " + (read ? "read" : "write"));
        Bukkit.getScheduler().runTaskLater(this, Bukkit::shutdown, 40);
    }
}
