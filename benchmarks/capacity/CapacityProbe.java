package dev.pillowmc.capacity;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.world.block.BlockTypes;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag.State;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import jdk.jfr.Recording;
import java.util.Arrays;
import java.util.UUID;
import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.ryanhamshire.GriefPrevention.GriefPrevention;
import net.coreprotect.CoreProtect;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.node.Node;
import net.luckperms.api.util.Tristate;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.entity.Husk;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.mvplugins.multiverse.core.MultiverseCoreApi;

/** Only installed by the disposable loopback runner. All world work is on the server thread. */
public final class CapacityProbe extends JavaPlugin implements Listener {
    private final int count = Integer.getInteger("capacity.players");
    private final int warmup = Integer.getInteger("capacity.warmup");
    private final int ticks = Integer.getInteger("capacity.ticks");
    private final boolean heavy = Boolean.getBoolean("capacity.heavy");
    private final int circuits = Integer.getInteger("capacity.circuits", 0);
    private final boolean balanced = Boolean.getBoolean("capacity.balanced");
    private final Player[] players = new Player[count];
    private final int[] moves = new int[count];
    private final Station[] stations = new Station[count / 4];
    private final long[] durations = new long[ticks], intervals = new long[ticks];
    private final ThreadMXBean memory = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    private final OperatingSystemMXBean os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private final UUID owner = UUID.fromString("ce76671d-9952-4395-a99a-638c2f44c320");
    private World world;
    private RegionManager regions;
    private GriefPrevention claims;
    private CoreProtect audit;
    private ExtraWork extra;
    private int pending, step = -1, startTick, hits, pulses, edits, logs, queries, generated;
    private long last, allocated, edges, threadCpu, processCpu, startGcCount, startGcTimeMs;
    private int scans;
    private boolean measuring;
    private Recording recording;

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    @Override public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        int settle = Integer.getInteger("capacity.settle", 0);
        if (settle > 0) Bukkit.getScheduler().runTaskLater(this,
                () -> getLogger().info("CAPACITY_LOGIN"), settle);
        Bukkit.getScheduler().runTaskTimer(this, task -> {
            try {
                if (step < 0) {
                    for (Player player : Bukkit.getOnlinePlayers()) player.sendExperienceChange(0.5F, 7);
                    if (Bukkit.getOnlinePlayers().size() != count) return;
                    if (++pending == 1 && balanced) {
                        // Some stations start outside the spawn view. Load them before spawning
                        // persistent fixtures, without depending on the first teleport's tickets.
                        World level = Bukkit.getWorld("world");
                        for (int g = 0; g < stations.length; g++) for (int x = -2; x <= 0; x++)
                            check(level.addPluginChunkTicket(x,g,this), "station ticket");
                    }
                    if (pending < 40) return;
                    setup();
                    step = 0;
                } else if (++pending <= 80) {
                    for (Player player : players) player.sendExperienceChange(0.5F, 7);
                } else if (runTick()) {
                    task.cancel();
                }
            } catch (Throwable error) {
                task.cancel();
                getLogger().log(java.util.logging.Level.SEVERE, "CAPACITY_FAILED", error);
                Bukkit.shutdown();
            }
        }, 1L, 1L);
    }

    // Only the full stack compiles and loads the additional plugin APIs.
    interface ExtraWork {
        void tick(Player[] players, int step, boolean measuring) throws Exception;
        String counters();
    }

    private void setup() throws Exception {
        if (Boolean.getBoolean("capacity.sample")) {
            recording = new Recording();
            recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(4)).withStackTrace();
        }
        world = Bukkit.getWorld("world");
        check(world != null && world.getSeed() == 114862964781274189L, "wrong world");
        check(memory.isThreadAllocatedMemoryEnabled(), "allocation counter disabled");
        check(memory.isThreadCpuTimeEnabled() && os.getProcessCpuTime() >= 0, "CPU counters disabled");
        var tasks = Bukkit.getScheduler().getPendingTasks();
        check(Bukkit.getPluginManager().getPlugins().length == getDescription().getDepend().size() + 1, "extra plugins");
        for (String name : getDescription().getDepend()) {
            var plugin = Bukkit.getPluginManager().getPlugin(name);
            check(plugin != null && plugin.isEnabled(), name);
            getLogger().info("CAPACITY_PLUGIN " + name + " " + plugin.getDescription().getVersion());
            getLogger().info("CAPACITY_HOOKS " + name + " " + HandlerList.getRegisteredListeners(plugin).size()
                    + " " + tasks.stream().filter(t -> t.getOwner() == plugin).count());
        }
        claims = (GriefPrevention) Bukkit.getPluginManager().getPlugin("GriefPrevention");
        audit = (CoreProtect) Bukkit.getPluginManager().getPlugin("CoreProtect");
        check(claims.dataStore.createClaim(world, 64, 79, 0, 300, 0, 15, owner, null, null, null).succeeded, "claim");
        regions = WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(world));
        var region = new ProtectedCuboidRegion("capacity", BlockVector3.at(64, 0, 0), BlockVector3.at(79, 300, 15));
        region.setFlag(Flags.PVP, State.DENY);
        regions.addRegion(region);
        check(new PlaceholderExpansion() {
            public String getIdentifier() { return "capacity"; }
            public String getAuthor() { return "PillowMC"; }
            public String getVersion() { return "1"; }
            @Override public String onRequest(OfflinePlayer player, String key) {
                return key.equals("name") ? player.getName() : null;
            }
        }.register(), "placeholder registration");
        for (int i = 0; i < count; i++) {
            Player p = players[i] = Bukkit.getPlayerExact("Load" + i);
            check(p != null && p.isOnline(), "missing client " + i);
            var user = LuckPermsProvider.get().getUserManager().getUser(p.getUniqueId());
            user.transientData().add(Node.builder("capacity.member").build());
        }
        for (int g = 0; g < stations.length; g++) stations[g] = new Station(g);
        if (Boolean.getBoolean("capacity.full")) {
            extra = (ExtraWork) Class.forName("dev.pillowmc.capacity.FullWork")
                    .getDeclaredConstructor(World.class, int.class).newInstance(world, stations.length);
        }
        getLogger().info("CAPACITY_READY");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void move(PlayerMoveEvent e) {
        if (!measuring || e.getFrom().getX() == e.getTo().getX()) return;
        int i = Integer.parseInt(e.getPlayer().getName().substring(4));
        if (e.getPlayer() == players[i]) moves[i]++;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void hit(EntityDamageByEntityEvent e) {
        if (measuring && e.getDamager() instanceof Player && e.getEntity() instanceof Husk && e.getFinalDamage() > 0) hits++;
    }

    @EventHandler public void loaded(ChunkLoadEvent e) {
        if (measuring && e.getWorld() == world && e.isNewChunk()) generated++;
    }

    private void query(Player p, int index) {
        int x = 64 + (index & 15);
        int z = (index >> 4) & 15;
        var claim = claims.dataStore.getClaimAt(new Location(world, x, 260, z), false, null);
        check(claim != null && owner.equals(claim.getOwnerID()), "claim lookup");
        check(regions.getApplicableRegions(BlockVector3.at(x, 260, z)).queryState(null, Flags.PVP) == State.DENY, "region flag");
        check(MultiverseCoreApi.get().getWorldManager().isWorld(world.getName()), "multiverse");
        var user = LuckPermsProvider.get().getUserManager().getUser(p.getUniqueId());
        check(user.getCachedData().getPermissionData().checkPermission("capacity.member") == Tristate.TRUE, "permission");
        check(PlaceholderAPI.setPlaceholders(p, "%capacity_name%").equals(p.getName()), "placeholder");
        if (measuring) queries++;
    }

    // A group of four shares a farm and combat target. One flies east while three walk short lanes.
    private final class Station {
        final int base, z;
        final Husk target;
        final Container output;
        final Pig[] pigs = new Pig[balanced ? 128 : circuits > 0 ? 48 : 6];
        final Inventory[] bins = new Inventory[balanced ? 512 : 0];
        final Inventory[] feeds = new Inventory[bins.length];
        final int[] initial = new int[bins.length];
        final int[] transfers = new int[bins.length + 1];
        final Location[] pens = new Location[4];
        final Block[] inputs = new Block[circuits], ends = new Block[circuits];
        int previous, previousBarrel;
        boolean stone;

        Station(int group) {
            base = group * 4;
            z = group * 16;
            for (int x = -6; x <= 6; x++) for (int j = 0; j < 16; j++)
                world.getBlockAt(x, 259, z + j).setType(Material.STONE, false);
            for (int i = 0; i < 4; i++) {
                Player p = players[base + i];
                p.setGameMode(GameMode.SURVIVAL);
                p.setAllowFlight(i == 0);
                if (i == 0) p.setFlying(true);
                check(p.teleport(new Location(world, 0.5, i == 0 ? 280 : 260, z + 1.5 + i * 2)), "teleport");
            }
            target = world.spawn(new Location(world, 0.5, 260, z + 5), Husk.class, h -> {
                h.setAI(false);
                h.setGravity(false);
                h.setRemoveWhenFarAway(false);
            });
            for (int x = -5; x <= 0; x++) for (int j = 9; j <= 14; j++)
                if (x == -5 || x == 0 || j == 9 || j == 14)
                    world.getBlockAt(x, 260, z + j).setType(Material.OAK_FENCE, true);
            if (balanced) setupFarm();
            else {
                int width = circuits > 0 ? 4 : 3;
                for (int i = 0; i < pigs.length; i++)
                    pigs[i] = world.spawn(new Location(world, -3.5 + i % width, 260, z + 10.5 + i / width % 4), Pig.class);
            }
            world.getBlockAt(3, 260, z + 11).setType(Material.BARREL);
            world.getBlockAt(3, 261, z + 11).setType(Material.HOPPER);
            world.getBlockAt(3, 262, z + 11).setType(Material.BARREL);
            output = (Container) world.getBlockAt(3, 260, z + 11).getState();
            var input = ((Container) world.getBlockAt(3, 262, z + 11).getState()).getInventory();
            for (int slot = 0; slot < input.getSize(); slot++) input.setItem(slot, new ItemStack(Material.COBBLESTONE, 64));
            for (int x = -4; x <= 5; x++) world.getBlockAt(x, 260, z + 8).setType(Material.REDSTONE_WIRE);
            // Leave one empty row between lines and one air layer between decks.
            for (int i = 0; i < circuits; i++) {
                int y = 260 + 3 * (i / 8), row = z + 2 * (i % 8);
                for (int x = -24; x <= -12; x++) {
                    world.getBlockAt(x, y - 1, row).setType(Material.STONE, false);
                    if (x > -24) world.getBlockAt(x, y, row).setType(Material.REDSTONE_WIRE);
                }
                inputs[i] = world.getBlockAt(-24, y, row);
                ends[i] = world.getBlockAt(-12, y, row);
                if (i % 2 == 1) inputs[i].setType(Material.REDSTONE_BLOCK);
            }
        }

        private void setupFarm() {
            // Four separate pens, within simulation range of the walking clients.
            for (int pen = 0; pen < 4; pen++) {
                int x = -8 + (pen % 2) * 8, row = z + (pen / 2) * 8;
                pens[pen] = new Location(world,x+4,250,row+4);
                for (int i = 0; i < 8; i++) for (int j = 0; j < 8; j++) {
                    world.getBlockAt(x+i,249,row+j).setType(Material.STONE, false);
                    if (i == 0 || j == 0 || i == 7 || j == 7)
                        world.getBlockAt(x+i,250,row+j).setType(Material.OAK_FENCE, false);
                }
                for (int i = 0; i < 32; i++)
                    pigs[pen*32+i] = world.spawn(new Location(world,x+1.5+i%6,250,row+1.5+i/6), Pig.class);
            }
            for (int i = 0; i < bins.length; i++) {
                int x = i%16-8, y = 234 + 4*(i/256), row = z + i/16%16;
                Block bin = world.getBlockAt(x,y,row), hopper = world.getBlockAt(x,y+1,row);
                bin.setType(Material.BARREL, false);
                hopper.setType(Material.HOPPER, false);
                bins[i] = ((Container) bin.getState()).getInventory();
                feeds[i] = ((Container) hopper.getState()).getInventory();
            }
        }

        void scan() {
            // Prime one eighth of the feeders per warmup tick, spreading transfers over the cooldown.
            if (step < 8) for (int i = step; i < feeds.length; i += 8) {
                for (int slot = 0; slot < feeds[i].getSize(); slot++)
                    feeds[i].setItem(slot, new ItemStack(Material.STONE,64));
            }
            for (Location pen : pens) {
                check(!world.getNearbyEntities(pen, 4, 3, 4, e -> e instanceof Pig).isEmpty(), "empty pen");
                if (measuring) scans++;
            }
        }

        int items(boolean finish) {
            int count = Arrays.stream(output.getInventory().getContents()).filter(s -> s != null).mapToInt(ItemStack::getAmount).sum();
            if (!finish) previousBarrel = count;
            else transfers[bins.length] = count - previousBarrel;
            for (int i = 0; i < bins.length; i++) {
                int amount = 0;
                for (var item : bins[i].getContents()) if (item != null) amount += item.getAmount();
                if (!finish) initial[i] = amount;
                else transfers[i] = amount - initial[i];
                count += amount;
            }
            return count;
        }

        void run() throws Exception {
            if (balanced) scan();
            if (step % 20 == 0) {
                check(target.isValid(), "combat target at station " + base/4 + " tick " + step);
                target.setHealth(20);
                target.teleport(new Location(world, 0.5, 260, z + 5));
                players[base + 1].attack(target);
                var power = world.getBlockAt(-5, 260, z + 8);
                var end = world.getBlockAt(5, 260, z + 8);
                power.setType(Material.REDSTONE_BLOCK, true);
                check(end.getBlockPower() > 0, "wire off");
                power.setType(Material.AIR, true);
                check(end.getBlockPower() == 0, "wire stuck");
                if (measuring) pulses++;
            }
            switchLines();
            if (step % (circuits > 0 ? 1 : heavy ? 5 : 100) == 0) edit();
        }

        void switchLines() {
            for (int i = 0; i < circuits; i++) {
                boolean on = (step + i) % 2 == 0;
                inputs[i].setType(on ? Material.REDSTONE_BLOCK : Material.AIR, true);
                check((ends[i].getBlockPower() > 0) == on, "circuit failed to switch");
                if (!balanced) query(players[base + (i + step) % 4], step + i);
                if (measuring) edges++;
            }
        }

        void edit() throws Exception {
            var adapter = BukkitAdapter.adapt(world);
            var area = balanced ? new CuboidRegion(adapter, BlockVector3.at(-8, 290, z), BlockVector3.at(7, 291, z + 15))
                    : new CuboidRegion(adapter, BlockVector3.at(-4, 265, z), BlockVector3.at(3, 265, z + 7));
            int volume = balanced ? 512 : 64;
            stone = !stone;
            var type = stone ? BlockTypes.STONE : balanced ? BlockTypes.ANDESITE : BlockTypes.GLASS;
            try (var edit = WorldEdit.getInstance().newEditSession(adapter)) {
                check(edit.setBlocks(area, type.getDefaultState()) == volume, "edit count");
            }
            check(world.getBlockAt(3, balanced ? 290 : 265, z + 7).getType() ==
                    (stone ? Material.STONE : balanced ? Material.ANDESITE : Material.GLASS), "edit result");
            var block = world.getBlockAt(5, 262, z + 10);
            var api = audit.getAPI();
            String name = players[base + 2].getName();
            block.setType(Material.GOLD_BLOCK, false);
            check(api.logPlacement(name, block.getState()) && api.logRemoval(name, block.getState()), "audit queue");
            block.setType(Material.AIR, false);
            if (measuring) { edits += volume; logs += 2; }
        }
    }

    private boolean runTick() throws Exception {
        int sample = step - warmup;
        var server = MinecraftServer.getServer();
        int tick = server.getTickCount();
        long now = System.nanoTime();
        if (sample == 0) {
            if (recording != null) recording.start();
            for (Station station : stations) station.previous = station.items(false);
            startTick = tick;
            measuring = true;
            getLogger().info("CAPACITY_MEASURING");
            processCpu = os.getProcessCpuTime();
            threadCpu = memory.getCurrentThreadCpuTime();
            allocated = memory.getCurrentThreadAllocatedBytes();
            long gcC = 0, gcT = 0;
            for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long c = gc.getCollectionCount(), t = gc.getCollectionTime();
                if (c > 0) gcC += c;
                if (t > 0) gcT += t;
            }
            startGcCount = gcC;
            startGcTimeMs = gcT;
        } else if (sample > 0) {
            check(tick == startTick + sample, "missing tick");
            long[] ring = server.getTickTimesNanos();
            durations[sample - 1] = ring[Math.floorMod(tick - 1, ring.length)];
            intervals[sample - 1] = now - last;
            if (sample == ticks) {
                measuring = false;
                threadCpu = memory.getCurrentThreadCpuTime() - threadCpu;
                processCpu = os.getProcessCpuTime() - processCpu;
                finish(memory.getCurrentThreadAllocatedBytes() - allocated);
                return true;
            }
        }
        last = now;
        for (int i = 0; i < count; i++) {
            Player p = players[i];
            check(p.isOnline() && !p.isDead() && p.getWorld() == world, "lost player " + i);
            p.sendExperienceChange(0.5F, 1000 + step);
            if (heavy || (step + i) % 20 == 0) query(p, step + i);
        }
        for (Station station : stations) station.run();
        if (extra != null) extra.tick(players, step, measuring);
        step++;
        return false;
    }

    private void finish(long bytes) throws Exception {
        if (recording != null) {
            recording.stop();
            recording.dump(Path.of("measurement.jfr"));
            recording.close();
        }
        StringBuilder data = new StringBuilder();
        for (int i = 0; i < ticks; i++) data.append(durations[i]).append('\t').append(intervals[i]).append('\n');
        Files.writeString(Path.of("ticks.tsv"), data);
        Files.writeString(Path.of("moves.txt"), Arrays.toString(moves));
        int transferred = 0;
        for (Station station : stations) {
            int delta = station.items(true) - station.previous;
            if (!balanced) check(delta > 0, "idle hopper");
            transferred += delta;
            for (Pig pig : station.pigs) check(pig.isValid() && pig.hasAI(), "lost farm mob");
        }
        if (balanced) {
            // Preserve every station even when the tick budget starves a feeder.
            int[][] counts = Arrays.stream(stations).map(s -> s.transfers).toArray(int[][]::new);
            Files.writeString(Path.of("feeders.json"), Arrays.deepToString(counts));
            int slow = 0, min = Integer.MAX_VALUE;
            for (int[] station : counts) for (int moved : station) {
                if (moved < ticks / 10) slow++;
                min = Math.min(min, moved);
            }
            check(slow == 0, slow + " slow hoppers, minimum " + min + ", required " + ticks / 10);
        }
        check(Bukkit.getOnlinePlayers().size() == count, "player count");
        for (int i = 0; i < count; i++) {
            check(players[i].isOnline() && !players[i].isDead(), "client gone");
            if (i % 4 == 0) check(players[i].getLocation().getX() > (warmup + ticks) * 0.7, "explorer stopped");
        }
        for (String name : getDescription().getDepend()) check(Bukkit.getPluginManager().isPluginEnabled(name), name);
        long endGcCount = 0, endGcTimeMs = 0;
        for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount(), t = gc.getCollectionTime();
            if (c > 0) endGcCount += c;
            if (t > 0) endGcTimeMs += t;
        }
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        var nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        getLogger().info("CAPACITY_MEM heapUsed=" + heap.getUsed() + " heapCommitted=" + heap.getCommitted()
                + " heapMax=" + heap.getMax() + " nonHeapUsed=" + nonHeap.getUsed()
                + " gcCount=" + (endGcCount - startGcCount) + " gcTimeMs=" + (endGcTimeMs - startGcTimeMs));
        getLogger().info("CAPACITY_OK players=" + count + " ticks=" + ticks + " hits=" + hits + " pulses=" + pulses
                + " transferred=" + transferred + " queries=" + queries + " edits=" + edits + " logs=" + logs
                + " generated=" + generated + " bytes=" + bytes
                + " threadCpuNs=" + threadCpu + " processCpuNs=" + processCpu
                + " edges=" + edges + " pigs=" + (stations.length * stations[0].pigs.length)
                + (balanced ? " scans=" + scans + " hoppers=" + (stations.length * (1 + stations[0].bins.length)) : "")
                + (extra == null ? "" : extra.counters()));
    }
}
