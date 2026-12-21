package dev.pillowmc.soak;

import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Chest;
import org.bukkit.block.Hopper;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.IronGolem;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.entity.Skeleton;
import org.bukkit.entity.Spider;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Zombie;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * Deep Multi-Subsystem Soak & Reboot Integrity Plugin for PillowMC (1.21.11 .. 26.4).
 *
 * <p>Compiles strictly against Spigot-API + Netty + authlib so the exact same plugin runs in:
 * <ul>
 *   <li>{@code soak} mode on PillowMC (all 5 versions): spawns live {@code EmbeddedChannel}
 *       {@code ServerPlayer} bots with real {@code PacketEncoder} + {@code CompressionEncoder(256)}
 *       + {@code CipherEncoder}/{@code CipherDecoder} (Mbed TLS {@code PillowNativeAes} AES-CFB8,
 *       including 26.4 directional inbound/outbound keys &amp; IVs), flying across Overworld, Nether,
 *       and The End at survival sprint, Elytra (30 blk/t), Riptide 100 (75.75 blk/t), and
 *       Hyper-Riptide (200 blk/t) while exercising village POIs, mob combat/arrows, fluid/item/XP
 *       interactions, cross-chunk boats &amp; minecarts, cross-chunk redstone/pistons, dynamic
 *       section/chunk lighting, sculk catalysts, closed 8-hopper exact item conservation,
 *       {@code World.getChunkAtAsync}, {@code /pillow pregen} + cancel, {@code /pillow compact},
 *       and unload/reload biome+heightmap+PDC verification.</li>
 *   <li>{@code verify} mode on BOTH PillowMC reboot AND Stock Spigot world-compatibility round-trip:
 *       pure Bukkit-API verification of exact hopper item conservation, all PDC sentinels across
 *       Overworld/Nether/End, and chunk biome/heightmap/block digests.</li>
 * </ul>
 */
public final class DeepSoakPlugin extends JavaPlugin {

    // Arena placed at chunk (20,20)..(23,23) => x in [320..383], z in [320..383], well outside spawn chunks!
    // Hopper loop straddles chunk boundary x=335 (chunk 20) <-> x=336 (chunk 21).
    private static final int ARENA_BASE_X = 320;
    private static final int ARENA_BASE_Z = 320;
    private static final int ARENA_Y = 180;

    private static final int HOPPER_Y = ARENA_Y + 1;
    private static final int[][] HOPPER_RING = {
            {ARENA_BASE_X + 14, ARENA_BASE_Z + 6}, // 334, 326 -> EAST
            {ARENA_BASE_X + 15, ARENA_BASE_Z + 6}, // 335, 326 -> EAST (crosses chunk 20 -> 21)
            {ARENA_BASE_X + 16, ARENA_BASE_Z + 6}, // 336, 326 -> EAST
            {ARENA_BASE_X + 17, ARENA_BASE_Z + 6}, // 337, 326 -> SOUTH
            {ARENA_BASE_X + 17, ARENA_BASE_Z + 7}, // 337, 327 -> WEST
            {ARENA_BASE_X + 16, ARENA_BASE_Z + 7}, // 336, 327 -> WEST (crosses chunk 21 -> 20)
            {ARENA_BASE_X + 15, ARENA_BASE_Z + 7}, // 335, 327 -> WEST
            {ARENA_BASE_X + 14, ARENA_BASE_Z + 7}, // 334, 327 -> NORTH
    };
    private static final BlockFace[] HOPPER_FACES = {
            BlockFace.EAST, BlockFace.EAST, BlockFace.EAST, BlockFace.SOUTH,
            BlockFace.WEST, BlockFace.WEST, BlockFace.WEST, BlockFace.NORTH
    };
    private static final int EXPECTED_HOPPER_ITEMS = 192;

    // Distant sentinel chunks (well outside spawn chunks so they unload & reload cleanly from disk)
    private static final int OW_SENT_1_CX = 60, OW_SENT_1_CZ = 60;
    private static final int OW_SENT_2_CX = -60, OW_SENT_2_CZ = -60;
    private static final int NETHER_SENT_CX = 20, NETHER_SENT_CZ = -20;
    private static final int END_SENT_CX = 20, END_SENT_CZ = 20;

    private static final int COMPRESSION_THRESHOLD = 256;

    private NamespacedKey keyLoopItem;
    private NamespacedKey keySentinelTag;
    private NamespacedKey keySentinelSeq;
    private NamespacedKey keyEntityRole;

    private String mode;
    private int durationSec;
    private int botCount;
    private int protocol;
    private boolean expectNativeAes;
    private String stateFile;
    private boolean lowHeapMode;

    private World overworld;
    private World nether;
    private World theEnd;

    private NmsBridge nms;
    private final List<EmbeddedBot> bots = new ArrayList<>();
    private final Map<String, String> baselineDigests = new HashMap<>();

    private BukkitTask mainTask;
    private long startMillis;
    private int soakTick;
    private boolean finishing;
    private boolean arenaBuilt;

    // Counters
    private final AtomicInteger asyncChunksSubmitted = new AtomicInteger();
    private final AtomicInteger asyncChunksCompleted = new AtomicInteger();
    private final AtomicInteger asyncChunksFailed = new AtomicInteger();
    private long revisitsOk;
    private long pdcChecksOk;
    private long hopperChecksOk;
    private long arenaUnloadsObserved;
    private long sculkBursts;
    private long lightToggles;
    private long pregenCycles;
    private long compactCycles;
    private long totalErrors;
    private boolean lightState;
    private boolean redstoneState;
    private boolean pregenCancelPending;
    private int pregenCancelTick;
    private int arenaAwayUntilTick = -1;
    private boolean arenaCheckPending;
    private double tickDurationSumMs;
    private double tickDurationMaxMs;
    private int tickDurationCount;

    @Override
    public void onEnable() {
        keyLoopItem = new NamespacedKey("pillow_soak", "loop_item");
        keySentinelTag = new NamespacedKey("pillow_soak", "sentinel_tag");
        keySentinelSeq = new NamespacedKey("pillow_soak", "sentinel_seq");
        keyEntityRole = new NamespacedKey("pillow_soak", "entity_role");

        mode = System.getProperty("pillow.soak.mode", "soak");
        durationSec = Integer.getInteger("pillow.soak.durationSec", 1200);
        botCount = Integer.getInteger("pillow.soak.bots", 4);
        protocol = Integer.getInteger("pillow.soak.protocol", detectProtocolFromVersion());
        expectNativeAes = Boolean.parseBoolean(System.getProperty("pillow.soak.expectNativeAes", "true"));
        stateFile = System.getProperty("pillow.soak.stateFile", "soak-state.properties");
        lowHeapMode = Boolean.parseBoolean(System.getProperty("pillow.soak.lowHeap", "false"));

        getLogger().info("DEEP_SOAK_INIT mode=" + mode + " durationSec=" + durationSec
                + " bots=" + botCount + " protocol=" + protocol
                + " expectNativeAes=" + expectNativeAes + " lowHeap=" + lowHeapMode
                + " bukkitVersion=" + Bukkit.getBukkitVersion());

        if ("verify".equals(mode)) {
            Bukkit.getScheduler().runTaskLater(this, this::runVerifyMode, 20L);
        } else if ("soak".equals(mode)) {
            Bukkit.getScheduler().runTaskLater(this, this::startSoakMode, 20L);
        } else {
            throw new IllegalArgumentException("Unknown pillow.soak.mode: " + mode);
        }
    }

    @Override
    public void onDisable() {
        if (mainTask != null) {
            mainTask.cancel();
            mainTask = null;
        }
        teardownBotsQuietly();
    }

    private int detectProtocolFromVersion() {
        String v = Bukkit.getBukkitVersion();
        if (v.startsWith("26.4.1")) return 779;
        if (v.startsWith("26.4")) return 778;
        if (v.startsWith("26.3")) return 777;
        if (v.startsWith("26.2")) return 776;
        if (v.startsWith("26.1")) return 775;
        if (v.startsWith("1.21.11")) return 774;
        return 779;
    }

    private World findWorld(World.Environment env) {
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == env) return w;
        }
        return null;
    }

    // =========================================================================
    // SOAK MODE
    // =========================================================================

    private void startSoakMode() {
        try {
            overworld = findWorld(World.Environment.NORMAL);
            nether = findWorld(World.Environment.NETHER);
            theEnd = findWorld(World.Environment.THE_END);
            check(overworld != null, "Missing Overworld");
            check(nether != null, "Missing Nether (allow-nether must be true)");
            check(theEnd != null, "Missing The End (allow-end must be true in bukkit.yml)");

            nms = new NmsBridge(protocol, expectNativeAes, getLogger());

            buildSoakArena();
            seedAllSentinels();
            spawnEmbeddedBots();

            startMillis = System.currentTimeMillis();
            soakTick = 0;
            getLogger().info("DEEP_SOAK_STARTED bots=" + bots.size()
                    + " aesMode=" + nms.aesModeDescription
                    + " nativeAesActive=" + nms.nativeAesVerifiedCount
                    + " nativeDeflate=" + nms.nativeDeflateActive
                    + " hopperItems=" + countHopperLoopItems());

            mainTask = Bukkit.getScheduler().runTaskTimer(this, this::tickSoak, 1L, 1L);
        } catch (Throwable t) {
            totalErrors++;
            getLogger().severe("DEEP_SOAK_FATAL_INIT " + t);
            t.printStackTrace();
            Bukkit.shutdown();
        }
    }

    private void buildSoakArena() {
        // Force-load arena chunks (20..23, 20..23) temporarily during construction, then release force-load!
        for (int cx = 20; cx <= 23; cx++) {
            for (int cz = 20; cz <= 23; cz++) {
                overworld.setChunkForceLoaded(cx, cz, true);
                overworld.getChunkAt(cx, cz);
            }
        }

        // Clear sky deck at ARENA_Y-1..ARENA_Y+10 over 60x60 so normal terrain/structures below stay untouched.
        for (int dx = 0; dx < 56; dx++) {
            for (int dz = 0; dz < 56; dz++) {
                int x = ARENA_BASE_X + dx;
                int z = ARENA_BASE_Z + dz;
                overworld.getBlockAt(x, ARENA_Y - 1, z).setType(Material.STONE_BRICKS, false);
                for (int dy = 0; dy <= 9; dy++) {
                    overworld.getBlockAt(x, ARENA_Y + dy, z).setType(Material.AIR, false);
                }
            }
        }

        // 1. Sealed 8-Hopper Conservation Loop straddling chunk boundary x=335 <-> x=336
        for (int x = ARENA_BASE_X + 13; x <= ARENA_BASE_X + 18; x++) {
            for (int z = ARENA_BASE_Z + 5; z <= ARENA_BASE_Z + 8; z++) {
                overworld.getBlockAt(x, ARENA_Y, z).setType(Material.STONE, false);
                overworld.getBlockAt(x, ARENA_Y + 2, z).setType(Material.GLASS, false);
                if (x == ARENA_BASE_X + 13 || x == ARENA_BASE_X + 18 || z == ARENA_BASE_Z + 5 || z == ARENA_BASE_Z + 8) {
                    overworld.getBlockAt(x, HOPPER_Y, z).setType(Material.STONE, false);
                }
            }
        }
        for (int i = 0; i < HOPPER_RING.length; i++) {
            Block b = overworld.getBlockAt(HOPPER_RING[i][0], HOPPER_Y, HOPPER_RING[i][1]);
            b.setType(Material.HOPPER, false);
            org.bukkit.block.data.type.Hopper hd = (org.bukkit.block.data.type.Hopper) b.getBlockData();
            hd.setFacing(HOPPER_FACES[i]);
            hd.setEnabled(true);
            b.setBlockData(hd, false);
        }
        // Seed exactly 192 tagged items across 6 hoppers
        seedHopperItems(0, Material.EMERALD, 32);
        seedHopperItems(1, Material.EMERALD, 32);
        seedHopperItems(2, Material.EMERALD, 32);
        seedHopperItems(3, Material.EMERALD, 32);
        seedHopperItems(4, Material.DIAMOND, 32);
        seedHopperItems(6, Material.DIAMOND, 32);
        int initialHoppers = countHopperLoopItems();
        check(initialHoppers == EXPECTED_HOPPER_ITEMS, "Initial hopper count mismatch: " + initialHoppers);

        // 2. Redstone Clocks + Sticky Pistons + Lamps crossing chunk boundary x=335 <-> x=336
        for (int row = 0; row < 3; row++) {
            int z = ARENA_BASE_Z + 11 + row * 2;
            for (int x = ARENA_BASE_X + 11; x <= ARENA_BASE_X + 19; x++) {
                overworld.getBlockAt(x, ARENA_Y, z).setType(Material.REDSTONE_WIRE, false);
            }
            // Sticky piston at x=335 facing EAST pushing iron block into x=336 (crosses chunk border!)
            Block piston = overworld.getBlockAt(ARENA_BASE_X + 15, ARENA_Y, z + 1);
            piston.setType(Material.STICKY_PISTON, false);
            Directional pd = (Directional) piston.getBlockData();
            pd.setFacing(BlockFace.EAST);
            piston.setBlockData(pd, false);
            overworld.getBlockAt(ARENA_BASE_X + 16, ARENA_Y, z + 1).setType(Material.IRON_BLOCK, false);
            overworld.getBlockAt(ARENA_BASE_X + 19, ARENA_Y, z + 1).setType(Material.REDSTONE_LAMP, false);
        }

        // 3. Dynamic Lighting Rig across section boundary y=175 (sec 10) <-> y=176 (sec 11) and chunk x=335 <-> 336
        for (int x = ARENA_BASE_X + 14; x <= ARENA_BASE_X + 17; x++) {
            for (int z = ARENA_BASE_Z + 19; z <= ARENA_BASE_Z + 22; z++) {
                overworld.getBlockAt(x, 174, z).setType(Material.STONE, false);
                overworld.getBlockAt(x, 175, z).setType(Material.AIR, false);
                overworld.getBlockAt(x, 176, z).setType(Material.AIR, false);
            }
        }

        // 4. Sculk Catalyst Pad (x=342..348, z=326..332)
        for (int x = ARENA_BASE_X + 22; x <= ARENA_BASE_X + 28; x++) {
            for (int z = ARENA_BASE_Z + 6; z <= ARENA_BASE_Z + 12; z++) {
                overworld.getBlockAt(x, ARENA_Y - 1, z).setType(Material.DEEPSLATE, false);
                if (x == ARENA_BASE_X + 22 || x == ARENA_BASE_X + 28 || z == ARENA_BASE_Z + 6 || z == ARENA_BASE_Z + 12) {
                    overworld.getBlockAt(x, ARENA_Y, z).setType(Material.GLASS, false);
                    overworld.getBlockAt(x, ARENA_Y + 1, z).setType(Material.GLASS, false);
                }
            }
        }
        overworld.getBlockAt(ARENA_BASE_X + 25, ARENA_Y - 1, ARENA_BASE_Z + 9).setType(Material.SCULK_CATALYST, false);

        // 5. Live Village (x=322..334, z=344..358) with Beds, Workstations (POIs), Bell, and Villagers
        buildEnclosure(ARENA_BASE_X + 2, ARENA_BASE_X + 14, ARENA_BASE_Z + 24, ARENA_BASE_Z + 38, 3, false);
        Material[] workstations = {
                Material.LECTERN, Material.COMPOSTER, Material.BARREL,
                Material.SMITHING_TABLE, Material.LOOM, Material.BLAST_FURNACE
        };
        for (int i = 0; i < 10; i++) {
            int bx = ARENA_BASE_X + 3 + (i % 5) * 2;
            int bz = ARENA_BASE_Z + 25 + (i / 5) * 4;
            placeBed(bx, ARENA_Y, bz);
            overworld.getBlockAt(bx, ARENA_Y, bz + 2).setType(workstations[i % workstations.length], false);
        }
        overworld.getBlockAt(ARENA_BASE_X + 8, ARENA_Y, ARENA_BASE_Z + 35).setType(Material.BELL, false);
        int villagerCount = lowHeapMode ? 6 : 12;
        for (int i = 0; i < villagerCount; i++) {
            Villager v = (Villager) overworld.spawnEntity(
                    new Location(overworld, ARENA_BASE_X + 4.5 + (i % 6), ARENA_Y, ARENA_BASE_Z + 32.5 + (i / 6)),
                    EntityType.VILLAGER);
            v.setPersistent(true);
            v.getPersistentDataContainer().set(keyEntityRole, PersistentDataType.STRING, "soak_villager");
        }

        // 6. Hostile Mob & Arrow Combat Arena (x=340..356, z=344..358) with roof & obstacles for WalkNodeEvaluator
        buildEnclosure(ARENA_BASE_X + 20, ARENA_BASE_X + 36, ARENA_BASE_Z + 24, ARENA_BASE_Z + 38, 4, true);
        // Add interior pillars/fences/slabs to force non-trivial WalkNodeEvaluator paths
        for (int x = ARENA_BASE_X + 24; x <= ARENA_BASE_X + 32; x += 4) {
            overworld.getBlockAt(x, ARENA_Y, ARENA_BASE_Z + 29).setType(Material.OAK_FENCE, false);
            overworld.getBlockAt(x, ARENA_Y, ARENA_BASE_Z + 33).setType(Material.STONE_SLAB, false);
        }
        topUpHostileArena();

        // 7. Flowing Water + Lava Fluid & Item/XP Merge Arena (x=358..370, z=326..338)
        buildEnclosure(ARENA_BASE_X + 38, ARENA_BASE_X + 50, ARENA_BASE_Z + 6, ARENA_BASE_Z + 18, 3, false);
        // Water channel pushing east (z=327..331)
        for (int z = ARENA_BASE_Z + 7; z <= ARENA_BASE_Z + 11; z++) {
            overworld.getBlockAt(ARENA_BASE_X + 39, ARENA_Y, z).setType(Material.WATER, true);
        }
        // Contained lava channel separated by stone wall at z=333 (z=334..337)
        for (int x = ARENA_BASE_X + 39; x <= ARENA_BASE_X + 49; x++) {
            overworld.getBlockAt(x, ARENA_Y, ARENA_BASE_Z + 13).setType(Material.STONE_BRICKS, false);
            overworld.getBlockAt(x, ARENA_Y + 1, ARENA_BASE_Z + 13).setType(Material.STONE_BRICKS, false);
        }
        overworld.getBlockAt(ARENA_BASE_X + 39, ARENA_Y, ARENA_BASE_Z + 15).setType(Material.LAVA, true);
        for (int i = 0; i < (lowHeapMode ? 3 : 6); i++) {
            Pig pig = (Pig) overworld.spawnEntity(
                    new Location(overworld, ARENA_BASE_X + 41.5 + i, ARENA_Y + 0.5, ARENA_BASE_Z + 8.5 + (i % 3)),
                    EntityType.PIG);
            pig.setInvulnerable(true);
            pig.setPersistent(true);
            pig.getPersistentDataContainer().set(keyEntityRole, PersistentDataType.STRING, "soak_fluid_pig");
        }

        // 8. Boats & Minecarts Crossing Chunk Boundary x=335 <-> x=336
        // 8a. Powered rail oval loop (x=330..342, z=362..366)
        for (int x = ARENA_BASE_X + 10; x <= ARENA_BASE_X + 22; x++) {
            for (int z = ARENA_BASE_Z + 42; z <= ARENA_BASE_Z + 46; z++) {
                boolean border = (x == ARENA_BASE_X + 10 || x == ARENA_BASE_X + 22 || z == ARENA_BASE_Z + 42 || z == ARENA_BASE_Z + 46);
                if (!border) continue;
                boolean corner = (x == ARENA_BASE_X + 10 || x == ARENA_BASE_X + 22) && (z == ARENA_BASE_Z + 42 || z == ARENA_BASE_Z + 46);
                if (corner) {
                    overworld.getBlockAt(x, ARENA_Y, z).setType(Material.RAIL, true);
                } else {
                    overworld.getBlockAt(x, ARENA_Y - 1, z).setType(Material.REDSTONE_BLOCK, false);
                    overworld.getBlockAt(x, ARENA_Y, z).setType(Material.POWERED_RAIL, true);
                }
            }
        }
        for (int i = 0; i < 3; i++) {
            StorageMinecart cart = (StorageMinecart) overworld.spawnEntity(
                    new Location(overworld, ARENA_BASE_X + 12.5 + i * 3, ARENA_Y + 0.1, ARENA_BASE_Z + 42.5),
                    EntityType.CHEST_MINECART);
            cart.setInvulnerable(true);
            cart.setPersistent(true);
            cart.setVelocity(new Vector(0.4, 0, 0));
            cart.getPersistentDataContainer().set(keyEntityRole, PersistentDataType.STRING, "soak_cart");
        }

        // 8b. Water canal crossing chunk boundary x=335 <-> x=336 (x=330..342, z=368..372)
        buildEnclosure(ARENA_BASE_X + 9, ARENA_BASE_X + 23, ARENA_BASE_Z + 48, ARENA_BASE_Z + 53, 2, false);
        for (int x = ARENA_BASE_X + 10; x <= ARENA_BASE_X + 22; x++) {
            for (int z = ARENA_BASE_Z + 49; z <= ARENA_BASE_Z + 52; z++) {
                overworld.getBlockAt(x, ARENA_Y, z).setType(Material.WATER, false);
            }
        }
        for (int i = 0; i < 3; i++) {
            Entity boat = overworld.spawnEntity(
                    new Location(overworld, ARENA_BASE_X + 12.5 + i * 3, ARENA_Y + 0.5, ARENA_BASE_Z + 50.5),
                    EntityType.OAK_BOAT);
            boat.setInvulnerable(true);
            boat.setPersistent(true);
            boat.getPersistentDataContainer().set(keyEntityRole, PersistentDataType.STRING, "soak_boat");
            Pig rider = (Pig) overworld.spawnEntity(boat.getLocation(), EntityType.PIG);
            rider.setInvulnerable(true);
            rider.setPersistent(true);
            boat.addPassenger(rider);
        }

        // 9. Arena Sentinel PDC (Chunk (21,20) + Chest + ArmorStand)
        Chunk arenaChunk = overworld.getChunkAt(21, 20);
        arenaChunk.getPersistentDataContainer().set(keySentinelTag, PersistentDataType.STRING, "arena-chunk-21-20");
        arenaChunk.getPersistentDataContainer().set(keySentinelSeq, PersistentDataType.INTEGER, 1001);
        placeSentinelChestAndStand(overworld, ARENA_BASE_X + 18, ARENA_Y, ARENA_BASE_Z + 2, "arena-sent", 1001);

        // Release force-load on arena chunks so Bot 0's real player tickets manage them & unload/reload actually unloads them!
        for (int cx = 20; cx <= 23; cx++) {
            for (int cz = 20; cz <= 23; cz++) {
                overworld.setChunkForceLoaded(cx, cz, false);
            }
        }
        arenaBuilt = true;
    }

    private void buildEnclosure(int minX, int maxX, int minZ, int maxZ, int height, boolean roof) {
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                boolean wall = (x == minX || x == maxX || z == minZ || z == maxZ);
                if (wall) {
                    for (int dy = 0; dy < height; dy++) {
                        overworld.getBlockAt(x, ARENA_Y + dy, z).setType(Material.STONE_BRICKS, false);
                    }
                }
                if (roof) {
                    overworld.getBlockAt(x, ARENA_Y + height, z).setType(Material.STONE_BRICKS, false);
                }
            }
        }
    }

    private void placeBed(int x, int y, int z) {
        Block foot = overworld.getBlockAt(x, y, z);
        Block head = overworld.getBlockAt(x, y, z + 1);
        foot.setType(Material.RED_BED, false);
        Bed footData = (Bed) foot.getBlockData();
        footData.setPart(Bed.Part.FOOT);
        footData.setFacing(BlockFace.SOUTH);
        foot.setBlockData(footData, false);

        head.setType(Material.RED_BED, false);
        Bed headData = (Bed) head.getBlockData();
        headData.setPart(Bed.Part.HEAD);
        headData.setFacing(BlockFace.SOUTH);
        head.setBlockData(headData, false);
    }

    private void seedHopperItems(int idx, Material mat, int amount) {
        Block b = overworld.getBlockAt(HOPPER_RING[idx][0], HOPPER_Y, HOPPER_RING[idx][1]);
        Hopper h = (Hopper) b.getState();
        ItemStack stack = new ItemStack(mat, amount);
        ItemMeta meta = stack.getItemMeta();
        meta.setDisplayName("SoakLoop-" + idx);
        meta.getPersistentDataContainer().set(keyLoopItem, PersistentDataType.INTEGER, 1);
        stack.setItemMeta(meta);
        h.getInventory().setItem(0, stack);
    }

    private int countHopperLoopItems() {
        int total = 0;
        for (int[] pos : HOPPER_RING) {
            Block b = overworld.getBlockAt(pos[0], HOPPER_Y, pos[1]);
            check(b.getType() == Material.HOPPER, "Hopper missing at " + pos[0] + "," + pos[1]);
            Hopper h = (Hopper) b.getState();
            for (ItemStack item : h.getInventory().getContents()) {
                if (item == null || item.getType().isAir()) continue;
                ItemMeta meta = item.getItemMeta();
                if (meta != null && Integer.valueOf(1).equals(
                        meta.getPersistentDataContainer().get(keyLoopItem, PersistentDataType.INTEGER))) {
                    total += item.getAmount();
                }
            }
        }
        return total;
    }

    private void topUpHostileArena() {
        Location center = new Location(overworld, ARENA_BASE_X + 28, ARENA_Y + 1, ARENA_BASE_Z + 31);
        int golems = 0, zombies = 0, skeletons = 0, spiders = 0;
        for (Entity e : overworld.getNearbyEntities(center, 9, 4, 8)) {
            if (!e.isValid() || e.isDead()) continue;
            if (e instanceof IronGolem) golems++;
            else if (e instanceof Zombie) zombies++;
            else if (e instanceof Skeleton) skeletons++;
            else if (e instanceof Spider) spiders++;
        }
        int targetGolems = lowHeapMode ? 1 : 2;
        int targetZombies = lowHeapMode ? 3 : 6;
        int targetSkeletons = lowHeapMode ? 2 : 4;
        int targetSpiders = lowHeapMode ? 1 : 2;
        while (golems++ < targetGolems) {
            overworld.spawnEntity(new Location(overworld, ARENA_BASE_X + 28.5, ARENA_Y, ARENA_BASE_Z + 31.5), EntityType.IRON_GOLEM);
        }
        while (zombies++ < targetZombies) {
            overworld.spawnEntity(new Location(overworld, ARENA_BASE_X + 22.5 + (zombies % 4), ARENA_Y, ARENA_BASE_Z + 26.5), EntityType.ZOMBIE);
        }
        while (skeletons++ < targetSkeletons) {
            overworld.spawnEntity(new Location(overworld, ARENA_BASE_X + 33.5, ARENA_Y, ARENA_BASE_Z + 26.5 + skeletons), EntityType.SKELETON);
        }
        while (spiders++ < targetSpiders) {
            overworld.spawnEntity(new Location(overworld, ARENA_BASE_X + 24.5 + spiders * 2, ARENA_Y, ARENA_BASE_Z + 35.5), EntityType.SPIDER);
        }
    }

    // ---- Sentinel PDC + Biome/Heightmap Digests ----

    private void seedAllSentinels() {
        seedDimensionSentinel(overworld, OW_SENT_1_CX, OW_SENT_1_CZ, 190, "ow-pos-60-60", 2001);
        seedDimensionSentinel(overworld, OW_SENT_2_CX, OW_SENT_2_CZ, 190, "ow-neg-60-60", 2002);
        seedDimensionSentinel(nether, NETHER_SENT_CX, NETHER_SENT_CZ, 110, "nether-20-m20", 2003);
        seedDimensionSentinel(theEnd, END_SENT_CX, END_SENT_CZ, 120, "end-20-20", 2004);
    }

    private void seedDimensionSentinel(World world, int cx, int cz, int y, String tag, int seq) {
        Chunk chunk = world.getChunkAt(cx, cz);
        int bx = (cx << 4) + 8;
        int bz = (cz << 4) + 8;
        // Clear small 3x3 platform at y so chest & armor stand are safe and deterministic
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(bx + dx, y - 1, bz + dz).setType(Material.OBSIDIAN, false);
                world.getBlockAt(bx + dx, y, bz + dz).setType(Material.AIR, false);
                world.getBlockAt(bx + dx, y + 1, bz + dz).setType(Material.AIR, false);
            }
        }
        chunk.getPersistentDataContainer().set(keySentinelTag, PersistentDataType.STRING, tag);
        chunk.getPersistentDataContainer().set(keySentinelSeq, PersistentDataType.INTEGER, seq);
        placeSentinelChestAndStand(world, bx, y, bz, tag, seq);

        String digest = computeChunkDigest(world, cx, cz, y);
        baselineDigests.put(tag, digest);
        getLogger().info("DEEP_SOAK_SENTINEL_SEEDED tag=" + tag + " chunk=" + cx + "," + cz + " digest=" + digest.substring(0, 16));
    }

    private void placeSentinelChestAndStand(World world, int bx, int y, int bz, String tag, int seq) {
        Block cb = world.getBlockAt(bx, y, bz);
        cb.setType(Material.CHEST, false);
        Chest chest = (Chest) cb.getState();
        ItemStack relic = new ItemStack(Material.NETHERITE_INGOT, 4);
        ItemMeta meta = relic.getItemMeta();
        meta.setDisplayName("Sentinel-" + tag);
        meta.getPersistentDataContainer().set(keySentinelTag, PersistentDataType.STRING, tag);
        meta.getPersistentDataContainer().set(keySentinelSeq, PersistentDataType.INTEGER, seq);
        relic.setItemMeta(meta);
        chest.getSnapshotInventory().setItem(0, relic);
        chest.getPersistentDataContainer().set(keySentinelTag, PersistentDataType.STRING, tag);
        chest.getPersistentDataContainer().set(keySentinelSeq, PersistentDataType.INTEGER, seq);
        check(chest.update(true, false), "Chest update failed for " + tag);

        // Clear any old sentinel armor stands nearby before spawning
        for (Entity e : world.getNearbyEntities(new Location(world, bx + 1.5, y, bz + 0.5), 2, 2, 2)) {
            if (e instanceof ArmorStand && tag.equals(e.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING))) {
                e.remove();
            }
        }
        ArmorStand stand = (ArmorStand) world.spawnEntity(new Location(world, bx + 1.5, y, bz + 0.5), EntityType.ARMOR_STAND);
        stand.setGravity(false);
        stand.setInvulnerable(true);
        stand.setPersistent(true);
        stand.setSilent(true);
        stand.setCustomName("Sent-" + tag);
        stand.getPersistentDataContainer().set(keySentinelTag, PersistentDataType.STRING, tag);
        stand.getPersistentDataContainer().set(keySentinelSeq, PersistentDataType.INTEGER, seq);
    }

    private String computeChunkDigest(World world, int cx, int cz, int sentinelY) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            int baseX = cx << 4;
            int baseZ = cz << 4;
            // Sample biomes + heightmap + representative blocks across the entire 16x16 chunk
            for (int lx = 0; lx < 16; lx += 2) {
                for (int lz = 0; lz < 16; lz += 2) {
                    int wx = baseX + lx;
                    int wz = baseZ + lz;
                    String biome = world.getBiome(wx, 64, wz).toString();
                    int topY = world.getHighestBlockYAt(wx, wz);
                    String topMat = world.getBlockAt(wx, Math.max(world.getMinHeight(), topY), wz).getType().name();
                    String sentMat = world.getBlockAt(wx, sentinelY, wz).getType().name();
                    String line = lx + "," + lz + ":" + biome + ":" + topY + ":" + topMat + ":" + sentMat + "\n";
                    md.update(line.getBytes(StandardCharsets.UTF_8));
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void verifyDimensionSentinel(World world, int cx, int cz, int y, String tag, int seq, String expectedDigest) {
        Chunk chunk = world.getChunkAt(cx, cz);
        // Ensure chunk entities are loaded
        chunk.getEntities();
        String cTag = chunk.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING);
        Integer cSeq = chunk.getPersistentDataContainer().get(keySentinelSeq, PersistentDataType.INTEGER);
        check(tag.equals(cTag), "Chunk PDC tag mismatch for " + tag + ": got " + cTag);
        check(Integer.valueOf(seq).equals(cSeq), "Chunk PDC seq mismatch for " + tag + ": got " + cSeq);

        int bx = (cx << 4) + 8;
        int bz = (cz << 4) + 8;
        Block cb = world.getBlockAt(bx, y, bz);
        check(cb.getType() == Material.CHEST, "Sentinel chest missing for " + tag + " got " + cb.getType());
        Chest chest = (Chest) cb.getState();
        check(tag.equals(chest.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING)),
                "Chest PDC tag mismatch for " + tag);
        check(Integer.valueOf(seq).equals(chest.getPersistentDataContainer().get(keySentinelSeq, PersistentDataType.INTEGER)),
                "Chest PDC seq mismatch for " + tag);
        ItemStack relic = chest.getSnapshotInventory().getItem(0);
        check(relic != null && relic.getType() == Material.NETHERITE_INGOT && relic.getAmount() == 4,
                "Sentinel chest item mismatch for " + tag + ": " + relic);
        check(tag.equals(relic.getItemMeta().getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING)),
                "Sentinel item PDC mismatch for " + tag);

        boolean foundStand = false;
        // Check both world.getNearbyEntities and chunk.getEntities() so we also get full diagnostics
        for (Entity e : world.getNearbyEntities(new Location(world, bx + 1.5, y, bz + 0.5), 3, 3, 3)) {
            if (e instanceof ArmorStand
                    && tag.equals(e.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING))
                    && Integer.valueOf(seq).equals(e.getPersistentDataContainer().get(keySentinelSeq, PersistentDataType.INTEGER))) {
                foundStand = true;
                break;
            }
        }
        if (!foundStand) {
            for (Entity e : chunk.getEntities()) {
                if (e instanceof ArmorStand
                        && tag.equals(e.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING))
                        && Integer.valueOf(seq).equals(e.getPersistentDataContainer().get(keySentinelSeq, PersistentDataType.INTEGER))) {
                    foundStand = true;
                    break;
                }
            }
        }
        check(foundStand, "Sentinel ArmorStand missing for " + tag
                + " (isLoaded=" + chunk.isLoaded()
                + " isEntitiesLoaded=" + chunk.isEntitiesLoaded()
                + " chunkEntCount=" + chunk.getEntities().length + ")");

        check(expectedDigest != null && expectedDigest.matches("[0-9a-f]{64}"),
                "Missing or malformed expected SHA-256 digest for " + tag + ": " + expectedDigest);
        String actualDigest = computeChunkDigest(world, cx, cz, y);
        check(expectedDigest.equals(actualDigest),
                "Biome/Heightmap/Block digest mismatch for " + tag + ": expected=" + expectedDigest + " actual=" + actualDigest);
        pdcChecksOk++;
    }

    // ---- EmbeddedChannel Bot Fleet ----

    private void spawnEmbeddedBots() throws Exception {
        int count = Math.max(2, Math.min(botCount, 6));
        for (int i = 0; i < count; i++) {
            String name = switch (i) {
                case 0 -> "SoakArena";
                case 1 -> "SoakOverworld";
                case 2 -> "SoakNether";
                case 3 -> "SoakEnd";
                default -> "SoakBot" + i;
            };
            World spawnWorld = switch (i) {
                case 2 -> nether;
                case 3 -> theEnd;
                default -> overworld;
            };
            Location startLoc = switch (i) {
                case 0 -> new Location(overworld, ARENA_BASE_X + 20.5, ARENA_Y + 6, ARENA_BASE_Z + 20.5);
                case 1 -> new Location(overworld, 100.5, 195.0, 100.5);
                case 2 -> new Location(nether, 64.5, 118.0, 64.5);
                case 3 -> new Location(theEnd, 1280.5, 130.0, 0.5);
                default -> new Location(overworld, -200.5 * i, 195.0, 200.5 * i);
            };
            EmbeddedBot bot = nms.spawnBot(name, i, spawnWorld, startLoc);
            bots.add(bot);
        }
    }

    private void tickSoak() {
        if (finishing) return;
        long t0 = System.nanoTime();
        soakTick++;
        try {
            long elapsedSec = (System.currentTimeMillis() - startMillis) / 1000L;

            // 1. Tick all EmbeddedChannel bots (real Netty pipeline + AES-CFB8 + libdeflate + movement)
            for (EmbeddedBot bot : bots) {
                check(bot.bukkitPlayer.isOnline(), "Embedded bot went offline: " + bot.name);
                nms.tickBotConnection(bot);
                bot.drainAndVerifyOutbound();
                bot.sendInboundTickEnd();
                moveBot(bot, soakTick);
            }

            // 2. Arena Subsystem Torture (when Bot 0 is in the arena)
            if (arenaBuilt && arenaAwayUntilTick < 0) {
                tickArenaSubsystems();
            } else if (arenaAwayUntilTick > 0) {
                if (!overworld.isChunkLoaded(20, 20) && !overworld.isChunkLoaded(21, 20)) {
                    arenaUnloadsObserved++;
                }
                if (soakTick >= arenaAwayUntilTick) {
                    // Return Bot 0 to arena and verify exact 192 hopper item conservation after unload/reload!
                    arenaAwayUntilTick = -1;
                    EmbeddedBot arenaBot = bots.get(0);
                    nms.moveBotSameWorld(arenaBot, ARENA_BASE_X + 20.5, ARENA_Y + 6, ARENA_BASE_Z + 20.5);
                    arenaCheckPending = true;
                }
            }
            if (arenaCheckPending && soakTick % 20 == 5) {
                arenaCheckPending = false;
                int items = countHopperLoopItems();
                check(items == EXPECTED_HOPPER_ITEMS,
                        "HOPPER ITEM CONSERVATION FAILED after unload/reload! expected=" + EXPECTED_HOPPER_ITEMS + " actual=" + items);
                hopperChecksOk++;
                verifyArenaSentinel();
            }

            // 3. Periodic World.getChunkAtAsync across Overworld, Nether, and The End (every 60 ticks)
            if (soakTick % 60 == 15) {
                fireAsyncChunkProbes();
            }

            // 4. Periodic /pillow pregen + mid-flight cancel + /pillow compact (every 2400 ticks = 2 min)
            if (soakTick % 2400 == 600 && elapsedSec + 30 < durationSec) {
                int px = ((soakTick / 2400) % 4) * 512 + 1024;
                int pz = -(((soakTick / 2400) % 4) * 512 + 1024);
                int pregenRadius = lowHeapMode ? 192 : 512;
                // Keeps pregen actively in-flight so mid-flight cancel exercises live cancellation
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow pregen " + px + " " + pz + " " + pregenRadius + " world");
                pregenCancelPending = true;
                pregenCancelTick = soakTick + 25;
                pregenCycles++;
            }
            if (pregenCancelPending && soakTick >= pregenCancelTick) {
                pregenCancelPending = false;
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow pregen cancel");
            }
            if (soakTick % 2400 == 1800 && elapsedSec + 30 < durationSec) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow compact");
                compactCycles++;
            }

            // 5. Periodic arena unload/reload cycle (first at tick 2000, then every 2400 ticks)
            if (soakTick > 0 && soakTick % 2400 == 2000 && elapsedSec + 45 < durationSec) {
                // First assert hopper conservation before leaving
                int before = countHopperLoopItems();
                check(before == EXPECTED_HOPPER_ITEMS,
                        "Pre-unload hopper count mismatch: expected=" + EXPECTED_HOPPER_ITEMS + " actual=" + before);
                hopperChecksOk++;
                // Fly Bot 0 far away for 15s (300 ticks) so arena chunks unload to disk
                nms.moveBotSameWorld(bots.get(0), -3000.5, 190.0, -3000.5);
                arenaAwayUntilTick = soakTick + 300;
                getLogger().info("DEEP_SOAK_ARENA_UNLOAD_CYCLE tick=" + soakTick + " hopperBefore=" + before);
            }

            // 6. Telemetry every 200 ticks (10s)
            if (soakTick % 200 == 0) {
                logTelemetry(elapsedSec);
            }

            // 7. Completion check
            if (elapsedSec >= durationSec) {
                finishSoak();
            }
        } catch (Throwable t) {
            totalErrors++;
            getLogger().severe("DEEP_SOAK_ERROR tick=" + soakTick + " err=" + t);
            t.printStackTrace();
            finishing = true;
            if (mainTask != null) mainTask.cancel();
            teardownBotsQuietly();
            Bukkit.shutdown();
        } finally {
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            tickDurationSumMs += ms;
            if (ms > tickDurationMaxMs) tickDurationMaxMs = ms;
            tickDurationCount++;
        }
    }

    private void tickArenaSubsystems() {
        // Redstone clocks + cross-chunk sticky pistons (every 10 ticks)
        if (soakTick % 10 == 0) {
            redstoneState = !redstoneState;
            Material src = redstoneState ? Material.REDSTONE_BLOCK : Material.AIR;
            for (int row = 0; row < 3; row++) {
                int z = ARENA_BASE_Z + 11 + row * 2;
                overworld.getBlockAt(ARENA_BASE_X + 10, ARENA_Y, z).setType(src, true);
            }
        }

        // Dynamic light placement/removal across section boundary (y=175 <-> 176) & chunk boundary (x=335 <-> 336)
        if (soakTick % 20 == 0) {
            lightState = !lightState;
            Material lm = lightState ? Material.GLOWSTONE : Material.AIR;
            Material lm2 = lightState ? Material.AIR : Material.SEA_LANTERN;
            for (int x = ARENA_BASE_X + 14; x <= ARENA_BASE_X + 17; x++) {
                for (int z = ARENA_BASE_Z + 19; z <= ARENA_BASE_Z + 22; z++) {
                    boolean even = ((x + z) & 1) == 0;
                    overworld.getBlockAt(x, 175, z).setType(even ? lm : lm2, false);
                    overworld.getBlockAt(x, 176, z).setType(even ? lm2 : lm, false);
                }
            }
            // Toggle skylight roof shutter at y=188
            Material shutter = lightState ? Material.STONE : Material.AIR;
            for (int x = ARENA_BASE_X + 14; x <= ARENA_BASE_X + 17; x++) {
                overworld.getBlockAt(x, 188, ARENA_BASE_Z + 20).setType(shutter, false);
            }
            lightToggles++;
        }

        // ItemEntity & ExperienceOrb bursts into flowing water (every 40 ticks)
        if (soakTick % 40 == 10) {
            Location dropLoc = new Location(overworld, ARENA_BASE_X + 40.5, ARENA_Y + 1.2, ARENA_BASE_Z + 9.5);
            for (int i = 0; i < 6; i++) {
                overworld.dropItem(dropLoc, new ItemStack(Material.COBBLESTONE, 1));
            }
            for (int i = 0; i < 4; i++) {
                ExperienceOrb orb = (ExperienceOrb) overworld.spawnEntity(dropLoc, EntityType.EXPERIENCE_ORB);
                orb.setExperience(3);
            }
            // Keep boats & minecarts moving smoothly across chunk boundary x=335 <-> 336
            Location transportCenter = new Location(overworld, ARENA_BASE_X + 16, ARENA_Y + 0.5, ARENA_BASE_Z + 47);
            for (Entity e : overworld.getNearbyEntities(transportCenter, 10, 3, 8)) {
                String role = e.getPersistentDataContainer().get(keyEntityRole, PersistentDataType.STRING);
                if ("soak_boat".equals(role)) {
                    double dx = e.getLocation().getX() - (ARENA_BASE_X + 16.0);
                    double dz = e.getLocation().getZ() - (ARENA_BASE_Z + 50.5);
                    // Orbit smoothly around the water canal crossing x=335 <-> 336
                    e.setVelocity(new Vector(-dz * 0.12 + (dx > 5 ? -0.25 : dx < -5 ? 0.25 : 0.15), 0, dx * 0.04));
                } else if ("soak_cart".equals(role)) {
                    if (e.getVelocity().lengthSquared() < 0.04) {
                        e.setVelocity(new Vector(0.35, 0, 0));
                    }
                }
            }
        }

        // Sculk Catalyst burst (every 80 ticks): credit Bot 0 so XP drops and triggers genuine SculkSpreader propagation!
        if (soakTick % 80 == 30 && !bots.isEmpty()) {
            Location pad = new Location(overworld, ARENA_BASE_X + 25.5, ARENA_Y + 0.5, ARENA_BASE_Z + 9.5);
            Zombie victim = (Zombie) overworld.spawnEntity(pad, EntityType.ZOMBIE);
            victim.damage(1000.0, bots.get(0).bukkitPlayer);
            sculkBursts++;
        }

        // Top up hostile combat arena (every 100 ticks)
        if (soakTick % 100 == 50) {
            topUpHostileArena();
        }
    }

    private void moveBot(EmbeddedBot bot, int tick) throws Exception {
        if (bot.index == 0) {
            // Arena patrol bot (when not on unload excursion)
            if (arenaAwayUntilTick > 0) return;
            double angle = tick * 0.03;
            double nx = ARENA_BASE_X + 24.0 + Math.cos(angle) * 18.0;
            double nz = ARENA_BASE_Z + 24.0 + Math.sin(angle) * 18.0;
            nms.moveBotSameWorld(bot, nx, ARENA_Y + 6.0, nz);
            return;
        }

        // Multi-phase speed rotation: 900 ticks (45s) per full cycle:
        //   0..199   : Survival sprint (0.28 blk/t)
        //   200..449 : Elytra flight (30.0 blk/t)
        //   450..699 : Riptide 100 (75.75 blk/t)
        //   700..799 : Hyper-Riptide burst (200.0 blk/t)
        //   800..899 : Revisit previously unloaded sentinel chunk & verify PDC + biome/heightmap digest!
        int phaseTick = (tick + bot.index * 173) % 900;
        int cycleNum = (tick + bot.index * 173) / 900;
        if (phaseTick == 0) {
            bot.revisitDoneForCycle = false;
        }

        // In 2-bot low-heap mode, Bot 1 rotates dimensions every cycle: Overworld -> Nether -> End -> Overworld
        if (lowHeapMode && bot.index == 1 && phaseTick == 0 && tick > 10) {
            World target = switch (cycleNum % 3) {
                case 0 -> overworld;
                case 1 -> nether;
                default -> theEnd;
            };
            if (bot.bukkitPlayer.getWorld() != target) {
                Location loc = target == overworld ? new Location(overworld, 100.5, 195, 100.5)
                        : target == nether ? new Location(nether, 64.5, 118, 64.5)
                        : new Location(theEnd, 1280.5, 130, 0.5);
                check(bot.bukkitPlayer.teleport(loc), "Dimension rotation teleport failed to " + target.getName());
                bot.x = loc.getX();
                bot.y = loc.getY();
                bot.z = loc.getZ();
                bot.heading = cycleNum * 1.1;
                return;
            }
        }

        World w = bot.bukkitPlayer.getWorld();
        if (phaseTick == 800) {
            // Revisit sentinel chunk in this bot's current dimension
            if (w == overworld) {
                boolean first = (cycleNum & 1) == 0;
                int cx = first ? OW_SENT_1_CX : OW_SENT_2_CX;
                int cz = first ? OW_SENT_1_CZ : OW_SENT_2_CZ;
                bot.x = (cx << 4) + 8.5;
                bot.y = 195.0;
                bot.z = (cz << 4) + 8.5;
                nms.moveBotSameWorld(bot, bot.x, bot.y, bot.z);
            } else if (w == nether) {
                bot.x = (NETHER_SENT_CX << 4) + 8.5;
                bot.y = 115.0;
                bot.z = (NETHER_SENT_CZ << 4) + 8.5;
                nms.moveBotSameWorld(bot, bot.x, bot.y, bot.z);
            } else if (w == theEnd) {
                bot.x = (END_SENT_CX << 4) + 8.5;
                bot.y = 126.0;
                bot.z = (END_SENT_CZ << 4) + 8.5;
                nms.moveBotSameWorld(bot, bot.x, bot.y, bot.z);
            }
            return;
        }
        if (phaseTick >= 840 && phaseTick <= 895 && !bot.revisitDoneForCycle) {
            // Wait until entity section has finished async load before verifying sentinel chunk!
            Chunk targetChunk = null;
            if (w == overworld) {
                boolean first = (cycleNum & 1) == 0;
                targetChunk = overworld.getChunkAt(first ? OW_SENT_1_CX : OW_SENT_2_CX, first ? OW_SENT_1_CZ : OW_SENT_2_CZ);
            } else if (w == nether) {
                targetChunk = nether.getChunkAt(NETHER_SENT_CX, NETHER_SENT_CZ);
            } else if (w == theEnd) {
                targetChunk = theEnd.getChunkAt(END_SENT_CX, END_SENT_CZ);
            }
            if (targetChunk != null && (targetChunk.isEntitiesLoaded() || phaseTick == 895)) {
                bot.revisitDoneForCycle = true;
                if (w == overworld) {
                    boolean first = (cycleNum & 1) == 0;
                    String tag = first ? "ow-pos-60-60" : "ow-neg-60-60";
                    verifyDimensionSentinel(overworld, first ? OW_SENT_1_CX : OW_SENT_2_CX,
                            first ? OW_SENT_1_CZ : OW_SENT_2_CZ, 190, tag, first ? 2001 : 2002, baselineDigests.get(tag));
                } else if (w == nether) {
                    verifyDimensionSentinel(nether, NETHER_SENT_CX, NETHER_SENT_CZ, 110,
                            "nether-20-m20", 2003, baselineDigests.get("nether-20-m20"));
                } else if (w == theEnd) {
                    verifyDimensionSentinel(theEnd, END_SENT_CX, END_SENT_CZ, 120,
                            "end-20-20", 2004, baselineDigests.get("end-20-20"));
                }
                revisitsOk++;
                bot.heading = (cycleNum * 2.39996 + bot.index * 1.3);
            }
            return;
        }
        if (phaseTick > 800) {
            // Hover gently near sentinel during revisit verification
            nms.moveBotSameWorld(bot, bot.x + Math.sin(phaseTick * 0.2) * 0.2, bot.y, bot.z);
            return;
        }

        double speed;
        if (phaseTick < 240) speed = 0.28;        // Survival sprint
        else if (phaseTick < 520) speed = 30.0;   // Elytra
        else if (phaseTick < 740) speed = 75.75;  // Riptide 100
        else speed = lowHeapMode ? 75.75 : 200.0; // Hyper-Riptide burst (60 ticks = 12,000 blocks!)

        // Gentle curve + bounce inside bounded exploration box (keeps disk usage sane over 1-2h soaks
        // while covering hundreds of regions and exercising continuous unload + disk reload cycles!)
        double maxCoord = lowHeapMode ? 1600.0 : (w == overworld ? 3200.0 : 2200.0);
        bot.heading += 0.006;
        double nx = bot.x + Math.cos(bot.heading) * speed;
        double nz = bot.z + Math.sin(bot.heading) * speed;
        if (Math.abs(nx) > maxCoord) {
            bot.heading = Math.PI - bot.heading;
            nx = Math.copySign(maxCoord - 64.0, nx);
        }
        if (Math.abs(nz) > maxCoord) {
            bot.heading = -bot.heading;
            nz = Math.copySign(maxCoord - 64.0, nz);
        }
        // Keep End explorers outside central dragon island when exploring
        if (w == theEnd && Math.abs(nx) < 1100.0 && Math.abs(nz) < 1100.0) {
            nx = nx >= 0 ? 1200.0 : -1200.0;
        }
        bot.x = nx;
        bot.z = nz;
        nms.moveBotSameWorld(bot, bot.x, bot.y, bot.z);
    }

    private void fireAsyncChunkProbes() {
        int base = (soakTick / 60) % 64;
        callGetChunkAtAsync(overworld, 80 + base, -80 - base);
        callGetChunkAtAsync(overworld, -80 - base, 80 + base);
        callGetChunkAtAsync(nether, 30 + (base % 24), 30 + (base % 24));
        callGetChunkAtAsync(theEnd, 80 + (base % 24), -80 - (base % 24));
    }

    @SuppressWarnings("unchecked")
    private void callGetChunkAtAsync(World world, int cx, int cz) {
        try {
            asyncChunksSubmitted.incrementAndGet();
            Method m = world.getClass().getMethod("getChunkAtAsync", int.class, int.class);
            CompletableFuture<Chunk> fut = (CompletableFuture<Chunk>) m.invoke(world, cx, cz);
            fut.whenComplete((chunk, err) -> {
                if (err != null || chunk == null) {
                    asyncChunksFailed.incrementAndGet();
                    totalErrors++;
                    getLogger().severe("DEEP_SOAK_ASYNC_CHUNK_FAIL world=" + world.getName()
                            + " cx=" + cx + " cz=" + cz + " err=" + err);
                } else {
                    asyncChunksCompleted.incrementAndGet();
                }
            });
        } catch (Throwable t) {
            asyncChunksFailed.incrementAndGet();
            totalErrors++;
            getLogger().severe("DEEP_SOAK_ASYNC_INVOKE_FAIL " + t);
        }
    }

    private void verifyArenaSentinel() {
        Chunk arenaChunk = overworld.getChunkAt(21, 20);
        arenaChunk.getEntities();
        check("arena-chunk-21-20".equals(arenaChunk.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING)),
                "Arena chunk PDC tag mismatch");
        check(Integer.valueOf(1001).equals(arenaChunk.getPersistentDataContainer().get(keySentinelSeq, PersistentDataType.INTEGER)),
                "Arena chunk PDC seq mismatch");
        Block cb = overworld.getBlockAt(ARENA_BASE_X + 18, ARENA_Y, ARENA_BASE_Z + 2);
        check(cb.getType() == Material.CHEST, "Arena sentinel chest missing");
        Chest chest = (Chest) cb.getState();
        check("arena-sent".equals(chest.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING)),
                "Arena chest PDC mismatch");
        boolean found = false;
        for (Entity e : overworld.getNearbyEntities(new Location(overworld, ARENA_BASE_X + 19.5, ARENA_Y, ARENA_BASE_Z + 2.5), 3, 3, 3)) {
            if (e instanceof ArmorStand && "arena-sent".equals(e.getPersistentDataContainer().get(keySentinelTag, PersistentDataType.STRING))) {
                found = true;
                break;
            }
        }
        check(found, "Arena sentinel ArmorStand missing");
        pdcChecksOk++;
    }

    private void logTelemetry(long elapsedSec) {
        long outPkts = 0, outBytes = 0, outComp = 0, inPkts = 0, chunksSent = 0, keepAlives = 0;
        for (EmbeddedBot b : bots) {
            outPkts += b.outPackets;
            outBytes += b.outBytes;
            outComp += b.outCompressedPackets;
            inPkts += b.inPackets;
            chunksSent += b.chunksReceived;
            keepAlives += b.keepAlivesAcked;
        }
        double avgMs = tickDurationCount > 0 ? (tickDurationSumMs / tickDurationCount) : 0.0;
        double maxMs = tickDurationMaxMs;
        tickDurationSumMs = 0;
        tickDurationMaxMs = 0;
        tickDurationCount = 0;

        getLogger().info(String.format(
                "DEEP_SOAK_TELEMETRY elapsedSec=%d bots=%d outPkts=%d outMB=%.1f outComp=%d inPkts=%d chunksSent=%d keepAlives=%d asyncOk=%d asyncFail=%d revisitsOk=%d pdcOk=%d hopperChecks=%d sculk=%d light=%d pregen=%d compact=%d pluginTickAvgMs=%.2f pluginTickMaxMs=%.2f errors=%d",
                elapsedSec, bots.size(), outPkts, outBytes / (1024.0 * 1024.0), outComp, inPkts, chunksSent,
                keepAlives, asyncChunksCompleted.get(), asyncChunksFailed.get(), revisitsOk, pdcChecksOk,
                hopperChecksOk, sculkBursts, lightToggles, pregenCycles, compactCycles, avgMs, maxMs, totalErrors));
    }

    private void setSentinelChunksForceLoaded(boolean forced) {
        overworld.setChunkForceLoaded(20, 20, forced);
        overworld.setChunkForceLoaded(21, 20, forced);
        overworld.setChunkForceLoaded(OW_SENT_1_CX, OW_SENT_1_CZ, forced);
        overworld.setChunkForceLoaded(OW_SENT_2_CX, OW_SENT_2_CZ, forced);
        nether.setChunkForceLoaded(NETHER_SENT_CX, NETHER_SENT_CZ, forced);
        theEnd.setChunkForceLoaded(END_SENT_CX, END_SENT_CZ, forced);
        if (forced) {
            overworld.getChunkAt(20, 20).getEntities();
            overworld.getChunkAt(21, 20).getEntities();
            overworld.getChunkAt(OW_SENT_1_CX, OW_SENT_1_CZ).getEntities();
            overworld.getChunkAt(OW_SENT_2_CX, OW_SENT_2_CZ).getEntities();
            nether.getChunkAt(NETHER_SENT_CX, NETHER_SENT_CZ).getEntities();
            theEnd.getChunkAt(END_SENT_CX, END_SENT_CZ).getEntities();
        }
    }

    private boolean areAllSentinelEntitiesLoaded() {
        return overworld.getChunkAt(20, 20).isEntitiesLoaded()
                && overworld.getChunkAt(21, 20).isEntitiesLoaded()
                && overworld.getChunkAt(OW_SENT_1_CX, OW_SENT_1_CZ).isEntitiesLoaded()
                && overworld.getChunkAt(OW_SENT_2_CX, OW_SENT_2_CZ).isEntitiesLoaded()
                && nether.getChunkAt(NETHER_SENT_CX, NETHER_SENT_CZ).isEntitiesLoaded()
                && theEnd.getChunkAt(END_SENT_CX, END_SENT_CZ).isEntitiesLoaded();
    }

    private void waitForSentinelEntitiesLoaded(Runnable onReady, int maxTicks) {
        final int[] waited = {0};
        Bukkit.getScheduler().runTaskTimer(this, task -> {
            waited[0] += 5;
            // Re-touch getEntities() in case chunk was in transition
            overworld.getChunkAt(OW_SENT_1_CX, OW_SENT_1_CZ).getEntities();
            overworld.getChunkAt(OW_SENT_2_CX, OW_SENT_2_CZ).getEntities();
            nether.getChunkAt(NETHER_SENT_CX, NETHER_SENT_CZ).getEntities();
            theEnd.getChunkAt(END_SENT_CX, END_SENT_CZ).getEntities();
            if (areAllSentinelEntitiesLoaded() || waited[0] >= maxTicks) {
                task.cancel();
                onReady.run();
            }
        }, 5L, 5L);
    }

    private void finishSoak() throws Exception {
        finishing = true;
        if (mainTask != null) {
            mainTask.cancel();
            mainTask = null;
        }
        // Cancel any active pregen before final verification
        if (pregenCancelPending) {
            pregenCancelPending = false;
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillow pregen cancel");
        }
        // Prime entity chunk loading for all sentinel + arena chunks and poll isEntitiesLoaded()
        // so PersistentEntitySectionManager finishes async entity .mca loads before assertions!
        setSentinelChunksForceLoaded(true);
        waitForSentinelEntitiesLoaded(() -> {
            try {
                completeFinishSoak();
            } catch (Throwable t) {
                totalErrors++;
                getLogger().severe("DEEP_SOAK_ERROR finish err=" + t);
                t.printStackTrace();
                teardownBotsQuietly();
                Bukkit.shutdown();
            }
        }, 400);
    }

    private void completeFinishSoak() throws Exception {
        long elapsedSec = (System.currentTimeMillis() - startMillis) / 1000L;

        // Verify ALL sentinels + exact 192 hopper items
        int finalHoppers = countHopperLoopItems();
        check(finalHoppers == EXPECTED_HOPPER_ITEMS,
                "FINAL HOPPER CONSERVATION FAILED! expected=" + EXPECTED_HOPPER_ITEMS + " actual=" + finalHoppers);
        hopperChecksOk++;

        verifyArenaSentinel();
        verifyDimensionSentinel(overworld, OW_SENT_1_CX, OW_SENT_1_CZ, 190, "ow-pos-60-60", 2001, baselineDigests.get("ow-pos-60-60"));
        verifyDimensionSentinel(overworld, OW_SENT_2_CX, OW_SENT_2_CZ, 190, "ow-neg-60-60", 2002, baselineDigests.get("ow-neg-60-60"));
        verifyDimensionSentinel(nether, NETHER_SENT_CX, NETHER_SENT_CZ, 110, "nether-20-m20", 2003, baselineDigests.get("nether-20-m20"));
        verifyDimensionSentinel(theEnd, END_SENT_CX, END_SENT_CZ, 120, "end-20-20", 2004, baselineDigests.get("end-20-20"));
        setSentinelChunksForceLoaded(false);

        check(asyncChunksFailed.get() == 0, "Async chunk failures: " + asyncChunksFailed.get());
        int submitted = asyncChunksSubmitted.get();
        int completed = asyncChunksCompleted.get();
        check(completed >= 4 && completed * 100 >= submitted * 85,
                "Too few async chunk completions: completed=" + completed + " submitted=" + submitted);
        check(totalErrors == 0, "Non-zero soak error count: " + totalErrors);
        if (durationSec >= 120) {
            check(revisitsOk >= 1, "Expected >= 1 sentinel revisit/reload check during soak, got " + revisitsOk);
        }
        if (durationSec >= 300) {
            check(arenaUnloadsObserved >= 1, "Expected >= 1 observed arena chunk unload during soak, got " + arenaUnloadsObserved);
        }

        long outPkts = 0, outComp = 0, inPkts = 0, chunksSent = 0;
        for (EmbeddedBot b : bots) {
            outPkts += b.outPackets;
            outComp += b.outCompressedPackets;
            inPkts += b.inPackets;
            chunksSent += b.chunksReceived;
        }
        check(outPkts >= 100, "Too few outbound packets verified: " + outPkts);
        check(outComp >= 10, "Too few compressed outbound packets verified: " + outComp);
        check(inPkts >= 50, "Too few inbound encrypted packets processed: " + inPkts);
        check(chunksSent >= 50, "Too few chunk packets sent: " + chunksSent);

        // Save state file for reboot & Stock Spigot verify mode
        Properties props = new Properties();
        props.setProperty("hopperItems", String.valueOf(finalHoppers));
        for (Map.Entry<String, String> e : baselineDigests.entrySet()) {
            props.setProperty("digest." + e.getKey(), e.getValue());
        }
        try (FileOutputStream fos = new FileOutputStream(stateFile)) {
            props.store(fos, "PillowMC DeepSoak state for reboot & Stock Spigot verification");
        }

        // Teardown all EmbeddedChannel bots and assert native AES ciphers closed cleanly
        int closedNativeCiphers = teardownBotsAndVerifyClose();

        // Final save-all flush before shutdown
        overworld.save();
        nether.save();
        theEnd.save();
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush");

        getLogger().info("DEEP_SOAK_COMPLETE elapsedSec=" + elapsedSec
                + " outPkts=" + outPkts
                + " outComp=" + outComp
                + " inPkts=" + inPkts
                + " chunksSent=" + chunksSent
                + " asyncOk=" + asyncChunksCompleted.get()
                + " revisitsOk=" + revisitsOk
                + " pdcChecksOk=" + pdcChecksOk
                + " hopperItems=" + finalHoppers
                + " closedNativeCiphers=" + closedNativeCiphers
                + " errors=" + totalErrors);

        Bukkit.getScheduler().runTaskLater(this, Bukkit::shutdown, 20L);
    }

    private int teardownBotsAndVerifyClose() {
        int closed = 0;
        for (EmbeddedBot b : bots) {
            try {
                // Final drain before teardown so no truncated outbound frame is silently dropped!
                nms.tickBotConnection(b);
                b.drainAndVerifyOutbound();
                check(b.rxPlain.size() == 0,
                        "Truncated/incomplete trailing outbound frame on teardown for " + b.name + " bytes=" + b.rxPlain.size());
                if (nms.nativeDeflateActive && protocol >= 775) {
                    nms.assertNoJdkDeflaterFallback(b);
                }
                nms.removeBot(b);
                b.closeChannelAndVerify();
                if (b.nativeEncCipher != null) {
                    check(nms.isNativeCipherClosed(b.nativeEncCipher), "Native enc cipher NOT closed on teardown for " + b.name);
                    closed++;
                }
                if (b.nativeDecCipher != null) {
                    check(nms.isNativeCipherClosed(b.nativeDecCipher), "Native dec cipher NOT closed on teardown for " + b.name);
                    closed++;
                }
            } catch (Throwable t) {
                totalErrors++;
                getLogger().severe("DEEP_SOAK_TEARDOWN_ERR bot=" + b.name + " err=" + t);
                throw new RuntimeException(t);
            }
        }
        bots.clear();
        return closed;
    }

    private void teardownBotsQuietly() {
        for (EmbeddedBot b : bots) {
            try {
                if (nms != null) nms.removeBot(b);
            } catch (Throwable ignored) {}
            try {
                b.closeChannelAndVerify();
            } catch (Throwable ignored) {}
        }
        bots.clear();
    }

    // =========================================================================
    // VERIFY MODE (Pure Bukkit API — runs on PillowMC reboot AND Stock Spigot!)
    // =========================================================================

    private void runVerifyMode() {
        try {
            overworld = findWorld(World.Environment.NORMAL);
            nether = findWorld(World.Environment.NETHER);
            theEnd = findWorld(World.Environment.THE_END);
            check(overworld != null && nether != null && theEnd != null, "Missing dimension(s) in verify mode");
            // Trigger async entity loading on all sentinel + arena chunks and poll isEntitiesLoaded()
            setSentinelChunksForceLoaded(true);
            waitForSentinelEntitiesLoaded(this::completeVerifyMode, 400);
        } catch (Throwable t) {
            getLogger().severe("DEEP_SOAK_VERIFY_FAILED " + t);
            t.printStackTrace();
            Bukkit.getScheduler().runTaskLater(this, Bukkit::shutdown, 20L);
        }
    }

    private void completeVerifyMode() {
        try {
            Properties props = new Properties();
            try (FileInputStream fis = new FileInputStream(stateFile)) {
                props.load(fis);
            }

            int hoppers = countHopperLoopItems();
            check(hoppers == EXPECTED_HOPPER_ITEMS,
                    "REBOOT HOPPER CONSERVATION FAILED! expected=" + EXPECTED_HOPPER_ITEMS + " actual=" + hoppers);

            verifyArenaSentinel();
            int digestsVerified = 0;
            verifyDimensionSentinel(overworld, OW_SENT_1_CX, OW_SENT_1_CZ, 190, "ow-pos-60-60", 2001,
                    props.getProperty("digest.ow-pos-60-60"));
            digestsVerified++;
            verifyDimensionSentinel(overworld, OW_SENT_2_CX, OW_SENT_2_CZ, 190, "ow-neg-60-60", 2002,
                    props.getProperty("digest.ow-neg-60-60"));
            digestsVerified++;
            verifyDimensionSentinel(nether, NETHER_SENT_CX, NETHER_SENT_CZ, 110, "nether-20-m20", 2003,
                    props.getProperty("digest.nether-20-m20"));
            digestsVerified++;
            verifyDimensionSentinel(theEnd, END_SENT_CX, END_SENT_CZ, 120, "end-20-20", 2004,
                    props.getProperty("digest.end-20-20"));
            digestsVerified++;
            setSentinelChunksForceLoaded(false);

            overworld.save();
            nether.save();
            theEnd.save();
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush");

            getLogger().info("DEEP_SOAK_VERIFY_OK hopperItems=" + hoppers
                    + " pdcSentinels=5 digestsVerified=" + digestsVerified);
        } catch (Throwable t) {
            getLogger().severe("DEEP_SOAK_VERIFY_FAILED " + t);
            t.printStackTrace();
        } finally {
            Bukkit.getScheduler().runTaskLater(this, Bukkit::shutdown, 20L);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    // =========================================================================
    // Cross-Version Reflection NMS Bridge (1.21.11 .. 26.4)
    // =========================================================================

    private static final class NmsBridge {
        final int protocol;
        final boolean expectNativeAes;
        final java.util.logging.Logger log;

        final Object mcServer;
        final Object playerList;
        final Class<?> connClass;
        final Class<?> packetFlowClass;
        final Object serverboundFlow;
        final Method configureSerialization;
        final Method setupCompression;
        final Method setEnc6Arg;
        final Method setEnc3Arg;
        final Method setEnc2Arg;
        final Method setupOutboundProtocol;
        final Method connTick;
        final Method resumeTickFlush;
        final Method getClientboundProtocol;
        final Class<?> serverPlayerClass;
        final Constructor<?> serverPlayerCtor;
        final Method placeNewPlayer;
        final Method removePlayer;
        final Method getCraftWorldHandle;
        final Method getBukkitEntity;
        final Method snapPosition;
        final Method getChunkSource;
        final Method chunkSourceMove;
        final Method clientInfoDefault;
        final Method cookieCreateInitial;
        final Class<?> nativeAesCipherClass;
        final Method nativeCipherIsClosed;
        final Constructor<?> unconfiguredInboundCtor;

        final String aesModeDescription;
        final boolean nativeDeflateActive;
        int nativeAesVerifiedCount;

        NmsBridge(int protocol, boolean expectNativeAes, java.util.logging.Logger log) throws Exception {
            this.protocol = protocol;
            this.expectNativeAes = expectNativeAes;
            this.log = log;

            Object craftServer = Bukkit.getServer();
            this.mcServer = craftServer.getClass().getMethod("getServer").invoke(craftServer);
            this.playerList = craftServer.getClass().getMethod("getHandle").invoke(craftServer);

            this.connClass = firstClass("net.minecraft.network.Connection", "net.minecraft.network.NetworkManager");
            this.packetFlowClass = firstClass("net.minecraft.network.protocol.PacketFlow", "net.minecraft.network.protocol.EnumProtocolDirection");
            this.serverboundFlow = findEnumConstant(packetFlowClass, "SERVERBOUND", "a");

            // configureSerialization(ChannelPipeline, PacketFlow, boolean, BandwidthDebugMonitor)
            this.configureSerialization = findMethodByParams(connClass, true,
                    ChannelPipeline.class, packetFlowClass, boolean.class, null);
            this.setupCompression = findMethodByParams(connClass, false, int.class, boolean.class);
            this.setEnc6Arg = findMethodOrNull(connClass, SecretKey.class, IvParameterSpec.class,
                    SecretKey.class, IvParameterSpec.class, Cipher.class, Cipher.class);
            this.setEnc3Arg = findMethodOrNull(connClass, SecretKey.class, Cipher.class, Cipher.class);
            this.setEnc2Arg = findMethodOrNull(connClass, Cipher.class, Cipher.class);
            this.aesModeDescription = setEnc6Arg != null ? "6-arg-directional-key-iv"
                    : (setEnc3Arg != null ? "3-arg-secretkey" : "2-arg-cipher");
            if (expectNativeAes && protocol >= 778) {
                check(setEnc6Arg != null, "Expected 6-arg directional Connection.setEncryptionKey on 26.4 (protocol 778)");
            } else if (expectNativeAes && protocol >= 775) {
                check(setEnc3Arg != null, "Expected 3-arg SecretKey Connection.setEncryptionKey on 26.1.2-26.3");
            }
            boolean natDef = false;
            try {
                Class<?> ndCls = Class.forName("net.minecraft.util.NativeDeflater");
                boolean avail = Boolean.TRUE.equals(ndCls.getMethod("available").invoke(null));
                Class<?> cfgCls = Class.forName("org.spigotmc.PillowConfig");
                boolean enabled = Boolean.TRUE.equals(cfgCls.getMethod("nativePackets").invoke(null));
                Class<?> pdCls = Class.forName("net.minecraft.network.PacketDeflater");
                Method tryEnc = pdCls.getDeclaredMethod("tryEncode", ByteBuf.class, ByteBuf.class, int.class);
                tryEnc.setAccessible(true);
                ByteBuf sampleIn = Unpooled.directBuffer(1024);
                ByteBuf sampleOut = Unpooled.directBuffer(1024);
                byte[] heapArr = new byte[1024];
                for (int i = 0; i < 1024; i++) {
                    byte v = (byte) ((i * 17) & 63);
                    sampleIn.writeByte(v);
                    heapArr[i] = v;
                }
                ByteBuf heapIn = Unpooled.wrappedBuffer(heapArr);
                ByteBuf heapOut = Unpooled.buffer(1024);
                try {
                    boolean encodedDirect = Boolean.TRUE.equals(tryEnc.invoke(null, sampleIn, sampleOut, 1024));
                    boolean encodedHeap = Boolean.TRUE.equals(tryEnc.invoke(null, heapIn, heapOut, 1024));
                    natDef = avail && enabled && encodedDirect && encodedHeap
                            && sampleOut.readableBytes() > 0 && heapOut.readableBytes() > 0;
                } finally {
                    sampleIn.release();
                    sampleOut.release();
                    heapIn.release();
                    heapOut.release();
                }
            } catch (Throwable ignored) {}
            if (expectNativeAes && protocol >= 775) {
                check(natDef, "Expected bundled NativeDeflater + PacketDeflater.tryEncode native packet compression active on protocol " + protocol);
            }
            this.nativeDeflateActive = natDef;

            Class<?> protocolInfoClass = Class.forName("net.minecraft.network.ProtocolInfo");
            this.setupOutboundProtocol = findMethodByParams(connClass, false, protocolInfoClass);

            Method tickM = findNamedMethodOrNull(connClass, "tick");
            if (tickM == null) tickM = findNamedMethodOrNull(connClass, "b");
            check(tickM != null, "Could not locate Connection.tick()");
            this.connTick = tickM;
            this.resumeTickFlush = findNamedMethodOrNull(connClass, "resumeTickFlushAndFlush");

            this.getClientboundProtocol = mcServer.getClass().getMethod("getPillowClientboundGameProtocol");

            this.serverPlayerClass = firstClass("net.minecraft.server.level.ServerPlayer", "net.minecraft.server.level.EntityPlayer");
            Class<?> serverLevelClass = firstClass("net.minecraft.server.level.ServerLevel", "net.minecraft.server.level.WorldServer");
            Class<?> clientInfoClass = Class.forName("net.minecraft.server.level.ClientInformation");
            Class<?> cookieClass = Class.forName("net.minecraft.server.network.CommonListenerCookie");

            this.serverPlayerCtor = serverPlayerClass.getConstructor(
                    Class.forName("net.minecraft.server.MinecraftServer"),
                    serverLevelClass, GameProfile.class, clientInfoClass);
            this.placeNewPlayer = findMethodByParams(playerList.getClass(), false, connClass, serverPlayerClass, cookieClass);
            this.removePlayer = findNamedMethodOrNull(playerList.getClass(), "remove", serverPlayerClass);
            check(removePlayer != null, "Could not locate PlayerList.remove");

            World anyWorld = Bukkit.getWorlds().get(0);
            this.getCraftWorldHandle = anyWorld.getClass().getMethod("getHandle");
            this.getBukkitEntity = serverPlayerClass.getMethod("getBukkitEntity");

            Method snap = findNamedMethodOrNull(serverPlayerClass, "absSnapTo",
                    double.class, double.class, double.class, float.class, float.class);
            if (snap == null) {
                snap = findNamedMethodOrNull(serverPlayerClass, "forceSetPositionRotation",
                        double.class, double.class, double.class, float.class, float.class);
            }
            check(snap != null, "Could not locate ServerPlayer position snap method");
            this.snapPosition = snap;

            Class<?> chunkSourceClass = firstClass("net.minecraft.server.level.ServerChunkCache", "net.minecraft.server.level.ChunkProviderServer");
            this.getChunkSource = findMethodByReturnType(serverLevelClass, chunkSourceClass);
            Method csMove = findNamedMethodOrNull(chunkSourceClass, "move", serverPlayerClass);
            if (csMove == null) csMove = findMethodByParams(chunkSourceClass, false, serverPlayerClass);
            this.chunkSourceMove = csMove;

            this.clientInfoDefault = findMethodByReturnType(clientInfoClass, clientInfoClass, true);
            this.cookieCreateInitial = findMethodByParams(cookieClass, true, GameProfile.class, boolean.class);

            Class<?> natCls = null;
            Method natClosed = null;
            try {
                natCls = Class.forName("net.minecraft.util.PillowNativeAes$Cfb8Cipher");
                natClosed = natCls.getMethod("isClosed");
            } catch (Throwable ignored) {}
            this.nativeAesCipherClass = natCls;
            this.nativeCipherIsClosed = natClosed;

            Constructor<?> inboundCtor = null;
            Class<?> unconfCls = Class.forName("net.minecraft.network.UnconfiguredPipelineHandler");
            for (Class<?> inner : unconfCls.getDeclaredClasses()) {
                if (io.netty.channel.ChannelDuplexHandler.class.isAssignableFrom(inner)) {
                    inboundCtor = inner.getDeclaredConstructor();
                    inboundCtor.setAccessible(true);
                    break;
                }
            }
            check(inboundCtor != null, "Could not locate UnconfiguredPipelineHandler.Inbound");
            this.unconfiguredInboundCtor = inboundCtor;
        }

        EmbeddedBot spawnBot(String name, int index, World world, Location startLoc) throws Exception {
            Random rng = new Random(0x50A4_B07L + index * 9973L);
            byte[] inKeyBytes = new byte[16];
            byte[] inIvBytes = new byte[16];
            byte[] outKeyBytes = new byte[16];
            byte[] outIvBytes = new byte[16];
            rng.nextBytes(inKeyBytes);
            rng.nextBytes(inIvBytes);
            rng.nextBytes(outKeyBytes);
            rng.nextBytes(outIvBytes);

            byte[] effOutKey = setEnc6Arg != null ? outKeyBytes : inKeyBytes;
            byte[] effOutIv = setEnc6Arg != null ? outIvBytes : inKeyBytes;
            byte[] effInIv = setEnc6Arg != null ? inIvBytes : inKeyBytes;

            SecretKey inKey = new SecretKeySpec(inKeyBytes, "AES");
            SecretKey outKey = new SecretKeySpec(effOutKey, "AES");
            IvParameterSpec inIv = new IvParameterSpec(effInIv);
            IvParameterSpec outIv = new IvParameterSpec(effOutIv);

            Cipher serverDec = Cipher.getInstance("AES/CFB8/NoPadding");
            serverDec.init(Cipher.DECRYPT_MODE, inKey, inIv);
            Cipher serverEnc = Cipher.getInstance("AES/CFB8/NoPadding");
            serverEnc.init(Cipher.ENCRYPT_MODE, outKey, outIv);

            // Independent peer ciphers matching the bot's client side!
            Cipher peerEnc = Cipher.getInstance("AES/CFB8/NoPadding");
            peerEnc.init(Cipher.ENCRYPT_MODE, inKey, inIv);
            Cipher peerDec = Cipher.getInstance("AES/CFB8/NoPadding");
            peerDec.init(Cipher.DECRYPT_MODE, outKey, outIv);

            EmbeddedChannel ch = new EmbeddedChannel();
            Constructor<?> connCtor = connClass.getConstructor(packetFlowClass);
            Object conn = connCtor.newInstance(serverboundFlow);

            configureSerialization.invoke(null, ch.pipeline(), serverboundFlow, false, null);
            // Replace initial handshake decoder with UnconfiguredPipelineHandler.Inbound so
            // PlayerList.placeNewPlayer's setupInboundProtocol(GameProtocols.SERVERBOUND) installs PLAY decoder cleanly!
            ch.pipeline().replace("decoder", "inbound_config", (ChannelHandler) unconfiguredInboundCtor.newInstance());
            ch.pipeline().addLast("packet_handler", (ChannelHandler) conn);
            ch.pipeline().fireChannelActive();
            ch.runPendingTasks();

            // Enable REAL AES-CFB8 encryption (6-arg directional on 26.4, 3-arg on 26.1.2..26.3, 2-arg on 1.21.11)
            if (setEnc6Arg != null) {
                setEnc6Arg.invoke(conn, inKey, inIv, outKey, outIv, serverDec, serverEnc);
            } else if (setEnc3Arg != null) {
                setEnc3Arg.invoke(conn, inKey, serverDec, serverEnc);
            } else if (setEnc2Arg != null) {
                setEnc2Arg.invoke(conn, serverDec, serverEnc);
            } else {
                throw new AssertionError("No setEncryptionKey overload found on " + connClass.getName());
            }
            ch.runPendingTasks();

            // Inspect installed native AES cipher handles (required on 26.1.2..26.4 PillowMC with AES-NI / ARMv8 Crypto)
            Object natDec = extractNativeCipher(ch.pipeline().get("decrypt"));
            Object natEnc = extractNativeCipher(ch.pipeline().get("encrypt"));
            if (expectNativeAes && protocol >= 775) {
                check(natDec != null && natEnc != null,
                        "Expected PillowNativeAes active on bot " + name + " (dec=" + natDec + ", enc=" + natEnc + ")");
                nativeAesVerifiedCount++;
            }

            // Enable REAL packet compression (threshold=256 -> bundled libdeflate v1.27!)
            setupCompression.invoke(conn, COMPRESSION_THRESHOLD, true);
            ch.runPendingTasks();

            // Configure outbound Game protocol BEFORE placeNewPlayer
            Object cbProto = getClientboundProtocol.invoke(mcServer);
            setupOutboundProtocol.invoke(conn, cbProto);
            ch.runPendingTasks();

            UUID uuid = UUID.nameUUIDFromBytes(("PillowDeepSoak:" + name).getBytes(StandardCharsets.UTF_8));
            GameProfile profile = new GameProfile(uuid, name);
            Object clientInfo = buildClientInfoWithViewDistance(10);
            Object cookie = cookieCreateInitial.invoke(null, profile, false);
            Object serverLevel = getCraftWorldHandle.invoke(world);
            Object sp = serverPlayerCtor.newInstance(mcServer, serverLevel, profile, clientInfo);

            placeNewPlayer.invoke(playerList, conn, sp, cookie);
            ch.runPendingTasks();

            Player bukkitPlayer = (Player) getBukkitEntity.invoke(sp);
            bukkitPlayer.setInvulnerable(true);
            bukkitPlayer.setAllowFlight(true);
            bukkitPlayer.setFlying(true);
            snapPosition.invoke(sp, startLoc.getX(), startLoc.getY(), startLoc.getZ(), startLoc.getYaw(), startLoc.getPitch());
            Object chunkSource = getChunkSource.invoke(serverLevel);
            chunkSourceMove.invoke(chunkSource, sp);

            EmbeddedBot bot = new EmbeddedBot(name, index, ch, conn, sp, bukkitPlayer,
                    peerEnc, peerDec, natEnc, natDec, protocol, startLoc.getX(), startLoc.getY(), startLoc.getZ());
            // Drain initial login burst & send PlayerLoaded
            bot.drainAndVerifyOutbound();
            bot.sendInboundPlayerLoaded();
            return bot;
        }

        private Object buildClientInfoWithViewDistance(int vd) throws Exception {
            Object def = clientInfoDefault.invoke(null);
            // Try reconstructing record with viewDistance = vd
            for (Constructor<?> c : def.getClass().getConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length >= 6 && p[0] == String.class && p[1] == int.class) {
                    Object[] args = new Object[p.length];
                    Field[] fields = def.getClass().getDeclaredFields();
                    int fi = 0;
                    for (Field f : fields) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        f.setAccessible(true);
                        args[fi++] = f.get(def);
                    }
                    args[1] = vd;
                    return c.newInstance(args);
                }
            }
            return def;
        }

        private Object extractNativeCipher(ChannelHandler handler) {
            if (handler == null || nativeAesCipherClass == null) return null;
            try {
                for (Field f : handler.getClass().getDeclaredFields()) {
                    f.setAccessible(true);
                    Object val = f.get(handler);
                    if (val == null) continue;
                    for (Field inner : val.getClass().getDeclaredFields()) {
                        if (nativeAesCipherClass.isAssignableFrom(inner.getType())) {
                            inner.setAccessible(true);
                            return inner.get(val);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return null;
        }

        boolean isNativeCipherClosed(Object cipher) throws Exception {
            return nativeCipherIsClosed != null && Boolean.TRUE.equals(nativeCipherIsClosed.invoke(cipher));
        }

        void assertNoJdkDeflaterFallback(EmbeddedBot bot) throws Exception {
            ChannelHandler comp = bot.channel.pipeline().get("compress");
            check(comp != null, "Missing compress handler in Netty pipeline for " + bot.name);
            Field defField = comp.getClass().getDeclaredField("deflater");
            defField.setAccessible(true);
            check(defField.get(comp) == null,
                    "CompressionEncoder unexpectedly fell back to JDK Deflater on " + bot.name);
        }

        void tickBotConnection(EmbeddedBot bot) throws Exception {
            connTick.invoke(bot.connection);
            if (resumeTickFlush != null) {
                resumeTickFlush.invoke(bot.connection);
            }
            bot.channel.runPendingTasks();
        }

        void moveBotSameWorld(EmbeddedBot bot, double x, double y, double z) throws Exception {
            bot.x = x;
            bot.y = y;
            bot.z = z;
            snapPosition.invoke(bot.serverPlayer, x, y, z, 0.0F, 0.0F);
            Object serverLevel = getCraftWorldHandle.invoke(bot.bukkitPlayer.getWorld());
            Object chunkSource = getChunkSource.invoke(serverLevel);
            chunkSourceMove.invoke(chunkSource, bot.serverPlayer);
        }

        void removeBot(EmbeddedBot bot) throws Exception {
            removePlayer.invoke(playerList, bot.serverPlayer);
            bot.channel.runPendingTasks();
        }

        private static Class<?> firstClass(String... names) throws ClassNotFoundException {
            for (String n : names) {
                try {
                    return Class.forName(n);
                } catch (ClassNotFoundException ignored) {}
            }
            throw new ClassNotFoundException(Arrays.toString(names));
        }

        private static Object findEnumConstant(Class<?> enumCls, String... names) {
            Object[] constants = enumCls.getEnumConstants();
            for (String target : names) {
                for (Object c : constants) {
                    if (((Enum<?>) c).name().equals(target)) return c;
                }
            }
            throw new AssertionError("Enum constant not found in " + enumCls.getName() + ": " + Arrays.toString(names));
        }

        private static Method findMethodByParams(Class<?> cls, boolean isStatic, Class<?>... params) {
            Method found = findMethodOrNull(cls, isStatic, params);
            if (found == null) {
                throw new AssertionError("Method not found on " + cls.getName() + " params=" + Arrays.toString(params));
            }
            return found;
        }

        private static Method findMethodOrNull(Class<?> cls, Class<?>... params) {
            return findMethodOrNull(cls, false, params);
        }

        private static Method findMethodOrNull(Class<?> cls, boolean isStatic, Class<?>... params) {
            for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) != isStatic) continue;
                    Class<?>[] mp = m.getParameterTypes();
                    if (mp.length != params.length) continue;
                    boolean ok = true;
                    for (int i = 0; i < params.length; i++) {
                        if (params[i] != null && !mp[i].equals(params[i])) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
            return null;
        }

        private static Method findNamedMethodOrNull(Class<?> cls, String name, Class<?>... params) {
            for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
                try {
                    Method m = cur.getDeclaredMethod(name, params);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {}
            }
            return null;
        }

        private static Method findMethodByReturnType(Class<?> cls, Class<?> retType) {
            return findMethodByReturnType(cls, retType, false);
        }

        private static Method findMethodByReturnType(Class<?> cls, Class<?> retType, boolean isStatic) {
            for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) != isStatic) continue;
                    if (m.getParameterCount() == 0 && m.getReturnType().equals(retType)) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
            throw new AssertionError("No 0-arg method returning " + retType.getName() + " on " + cls.getName());
        }
    }

    // =========================================================================
    // Live EmbeddedChannel Bot with Full AES-CFB8 + libdeflate Wire Verification
    // =========================================================================

    private static final class EmbeddedBot {
        final String name;
        final int index;
        final EmbeddedChannel channel;
        final Object connection;
        final Object serverPlayer;
        final Player bukkitPlayer;
        final Cipher peerEnc;
        final Cipher peerDec;
        final Object nativeEncCipher;
        final Object nativeDecCipher;
        final int protocol;

        // Protocol packet IDs matching scripts/tests/client.mjs
        final int sbAcceptTp, sbBatchAck, sbTickEnd, sbKeepAlive, sbPlayerLoaded;
        final int cbBatchDone, cbKeepAlive, cbChunk, cbPlayerPos;

        final ByteArrayOutputStream rxPlain = new ByteArrayOutputStream(65536);
        final Inflater inflater = new Inflater();
        final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);

        double x, y, z;
        double heading;
        boolean revisitDoneForCycle;
        long outPackets;
        long outBytes;
        long outCompressedPackets;
        long inPackets;
        long chunksReceived;
        long keepAlivesAcked;

        EmbeddedBot(String name, int index, EmbeddedChannel channel, Object connection, Object serverPlayer,
                    Player bukkitPlayer, Cipher peerEnc, Cipher peerDec, Object nativeEncCipher,
                    Object nativeDecCipher, int protocol, double x, double y, double z) {
            this.name = name;
            this.index = index;
            this.channel = channel;
            this.connection = connection;
            this.serverPlayer = serverPlayer;
            this.bukkitPlayer = bukkitPlayer;
            this.peerEnc = peerEnc;
            this.peerDec = peerDec;
            this.nativeEncCipher = nativeEncCipher;
            this.nativeDecCipher = nativeDecCipher;
            this.protocol = protocol;
            this.x = x;
            this.y = y;
            this.z = z;
            this.heading = index * 1.57;

            if (protocol == 778 || protocol == 779) {
                sbAcceptTp = 0; sbBatchAck = 11; sbTickEnd = 13; sbKeepAlive = 28; sbPlayerLoaded = 44;
                cbBatchDone = 12; cbKeepAlive = 46; cbChunk = 47; cbPlayerPos = 74;
            } else if (protocol == 777) {
                sbAcceptTp = 0; sbBatchAck = 11; sbTickEnd = 13; sbKeepAlive = 28; sbPlayerLoaded = 44;
                cbBatchDone = 11; cbKeepAlive = 45; cbChunk = 46; cbPlayerPos = 73;
            } else if (protocol == 776 || protocol == 775) {
                sbAcceptTp = 0; sbBatchAck = 11; sbTickEnd = 13; sbKeepAlive = 28; sbPlayerLoaded = 44;
                cbBatchDone = 11; cbKeepAlive = 44; cbChunk = 45; cbPlayerPos = 72;
            } else if (protocol == 774) {
                sbAcceptTp = 0; sbBatchAck = 10; sbTickEnd = 12; sbKeepAlive = 27; sbPlayerLoaded = 43;
                cbBatchDone = 11; cbKeepAlive = 43; cbChunk = 44; cbPlayerPos = 70;
            } else {
                throw new IllegalArgumentException("Unsupported protocol: " + protocol);
            }
        }

        void drainAndVerifyOutbound() throws Exception {
            Object msg;
            while ((msg = channel.readOutbound()) != null) {
                if (!(msg instanceof ByteBuf buf)) continue;
                try {
                    int n = buf.readableBytes();
                    if (n == 0) continue;
                    byte[] ct = new byte[n];
                    buf.readBytes(ct);
                    outBytes += n;
                    byte[] pt = peerDec.update(ct);
                    if (pt != null && pt.length > 0) {
                        rxPlain.write(pt);
                    }
                } finally {
                    buf.release();
                }
            }
            if (rxPlain.size() == 0) return;

            byte[] data = rxPlain.toByteArray();
            int pos = 0;
            while (pos < data.length) {
                int[] lenRes = readVarInt(data, pos, data.length);
                if (lenRes == null) break; // incomplete VarInt
                int frameLen = lenRes[0];
                int frameStart = lenRes[1];
                check(frameLen > 0 && frameLen <= 8_388_608,
                        "Invalid decrypted outbound frameLen=" + frameLen + " on " + name);
                if (frameStart + frameLen > data.length) break; // wait for rest of frame

                parseCompressedFrame(data, frameStart, frameLen);
                pos = frameStart + frameLen;
            }
            rxPlain.reset();
            if (pos < data.length) {
                rxPlain.write(data, pos, data.length - pos);
            }
        }

        private void parseCompressedFrame(byte[] buf, int off, int len) throws Exception {
            int end = off + len;
            int[] sizeRes = readVarInt(buf, off, end);
            check(sizeRes != null, "Truncated compression header on " + name);
            int uncompSize = sizeRes[0];
            int payloadOff = sizeRes[1];
            int payloadLen = end - payloadOff;

            byte[] body;
            int bodyOff;
            int bodyLen;
            if (uncompSize == 0) {
                check(payloadLen < COMPRESSION_THRESHOLD,
                        "Uncompressed frame >= threshold (" + payloadLen + ") on " + name);
                body = buf;
                bodyOff = payloadOff;
                bodyLen = payloadLen;
            } else {
                check(uncompSize >= COMPRESSION_THRESHOLD && uncompSize <= 8_388_608,
                        "Invalid declared uncompressed size=" + uncompSize + " on " + name);
                inflater.reset();
                inflater.setInput(buf, payloadOff, payloadLen);
                byte[] out = new byte[uncompSize];
                int got = inflater.inflate(out);
                check(got == uncompSize && inflater.finished() && inflater.getRemaining() == 0,
                        "Corrupt zlib/libdeflate outbound packet on " + name
                                + " expected=" + uncompSize + " got=" + got + " rem=" + inflater.getRemaining());
                body = out;
                bodyOff = 0;
                bodyLen = uncompSize;
                outCompressedPackets++;
            }

            outPackets++;
            int[] idRes = readVarInt(body, bodyOff, bodyOff + bodyLen);
            check(idRes != null, "Missing packet ID on " + name);
            int pktId = idRes[0];
            int pOff = idRes[1];
            int pLen = (bodyOff + bodyLen) - pOff;

            if (pktId == cbChunk) {
                chunksReceived++;
            } else if (pktId == cbBatchDone) {
                // Acknowledge chunk batch with desiredChunksPerTick = 24.0f through encrypted inbound pipeline
                byte[] ack = new byte[4];
                int bits = Float.floatToIntBits(24.0F);
                ack[0] = (byte) (bits >>> 24);
                ack[1] = (byte) (bits >>> 16);
                ack[2] = (byte) (bits >>> 8);
                ack[3] = (byte) bits;
                sendEncryptedInbound(sbBatchAck, ack, 0, 4);
            } else if (pktId == cbKeepAlive) {
                check(pLen == 8, "Unexpected keepAlive payload len=" + pLen);
                sendEncryptedInbound(sbKeepAlive, body, pOff, 8);
                keepAlivesAcked++;
            } else if (pktId == cbPlayerPos) {
                int[] tpRes = readVarInt(body, pOff, pOff + pLen);
                if (tpRes != null) {
                    ByteArrayOutputStream tpOut = new ByteArrayOutputStream(40);
                    writeVarInt(tpOut, tpRes[0]);
                    if (protocol >= 777 && tpRes[1] + 24 <= pOff + pLen) {
                        tpOut.write(body, tpRes[1], 24);
                        tpOut.write(new byte[8]);
                    }
                    byte[] tpBytes = tpOut.toByteArray();
                    sendEncryptedInbound(sbAcceptTp, tpBytes, 0, tpBytes.length);
                }
            }
        }

        void sendInboundPlayerLoaded() throws Exception {
            sendEncryptedInbound(sbPlayerLoaded, null, 0, 0);
        }

        void sendInboundTickEnd() throws Exception {
            sendEncryptedInbound(sbTickEnd, null, 0, 0);
        }

        void sendEncryptedInbound(int packetId, byte[] payload, int off, int len) throws Exception {
            ByteArrayOutputStream rawBody = new ByteArrayOutputStream(len + 8);
            writeVarInt(rawBody, packetId);
            if (payload != null && len > 0) rawBody.write(payload, off, len);
            byte[] bodyBytes = rawBody.toByteArray();

            ByteArrayOutputStream compFrame = new ByteArrayOutputStream(bodyBytes.length + 16);
            if (bodyBytes.length < COMPRESSION_THRESHOLD) {
                writeVarInt(compFrame, 0);
                compFrame.write(bodyBytes);
            } else {
                writeVarInt(compFrame, bodyBytes.length);
                deflater.reset();
                deflater.setInput(bodyBytes);
                deflater.finish();
                byte[] tmp = new byte[bodyBytes.length + 64];
                int n = deflater.deflate(tmp);
                compFrame.write(tmp, 0, n);
            }
            byte[] framed = compFrame.toByteArray();

            ByteArrayOutputStream wire = new ByteArrayOutputStream(framed.length + 8);
            writeVarInt(wire, framed.length);
            wire.write(framed);
            byte[] plainWire = wire.toByteArray();

            byte[] ct = peerEnc.update(plainWire);
            ByteBuf buf = Unpooled.directBuffer(ct.length);
            buf.writeBytes(ct);
            channel.writeInbound(buf);
            // Server packet_handler MUST consume every decoded inbound packet; any leftover indicates pipeline failure!
            Object leftover = channel.readInbound();
            if (leftover != null) {
                if (leftover instanceof ByteBuf lb) lb.release();
                throw new AssertionError("Unconsumed inbound object left in pipeline for " + name + ": " + leftover);
            }
            inPackets++;
        }

        void closeChannelAndVerify() {
            try {
                channel.finishAndReleaseAll();
            } finally {
                inflater.end();
                deflater.end();
            }
        }

        private static int[] readVarInt(byte[] data, int pos, int limit) {
            int num = 0;
            int shift = 0;
            while (pos < limit) {
                int b = data[pos++] & 0xFF;
                num |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return new int[]{num, pos};
                shift += 7;
                if (shift >= 35) throw new AssertionError("Malformed VarInt");
            }
            return null;
        }

        private static void writeVarInt(ByteArrayOutputStream out, int value) {
            while (true) {
                if ((value & ~0x7F) == 0) {
                    out.write(value);
                    return;
                }
                out.write((value & 0x7F) | 0x80);
                value >>>= 7;
            }
        }
    }
}
