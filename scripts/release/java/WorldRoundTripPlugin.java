package dev.pillowmc.release;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.BrewingStand;
import org.bukkit.block.Chest;
import org.bukkit.block.Furnace;
import org.bukkit.block.Hopper;
import org.bukkit.block.ShulkerBox;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.sign.Side;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Villager;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.inventory.BrewerInventory;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Pure Bukkit-API three-phase world migration &amp; rollback verifier.
 *
 * <p>Compiled once against Stock Spigot's API JAR and loaded identically across all three boots:
 * <ol>
 *   <li>{@code seed} (Stock Spigot): builds deterministic fixtures across Overworld (negative &amp;
 *       positive coordinates) and Nether, verifies every fixture postcondition, saves, and emits
 *       {@code ROUNDTRIP_SEED_OK}.</li>
 *   <li>{@code mutate} (PillowMC): loads the Stock world, verifies every seeded fixture and the
 *       exact pre-mutation digest ({@code -Dpillow.roundtrip.expectedDigest}), applies deterministic
 *       mutations across both dimensions, verifies every mutated postcondition, saves, and emits
 *       {@code ROUNDTRIP_MUTATE_OK} with a strictly different post-mutation digest.</li>
 *   <li>{@code verify} (Stock Spigot rollback): loads the PillowMC-saved world back on Stock
 *       Spigot, verifies every mutated fixture postcondition explicitly, and asserts the loaded
 *       digest matches {@code -Dpillow.roundtrip.expectedDigest} bit-for-bit.</li>
 * </ol>
 */
public final class WorldRoundTripPlugin extends JavaPlugin {

    // Negative Overworld coordinates exercise signed chunk/region math across chunks (-2,-2)..(-1,-1).
    private static final int NEG_X = -20;
    private static final int BASE_Y = 72;
    private static final int NEG_Z = -18;

    // 24-state diverse palette strictly confined to chunk (-2,-2), section y=4 (72 >> 4 == 4):
    // x in [-20..-17] (-20>>4 == -2, -17>>4 == -2), z in [-24..-19] (-24>>4 == -2, -19>>4 == -2).
    private static final int PALETTE_X = NEG_X;
    private static final int PALETTE_Z = NEG_Z - 6;
    private static final int PALETTE_COLS = 4;
    private static final int PALETTE_ROWS = 6;
    private static final int PALETTE_CHUNK_X = -2;
    private static final int PALETTE_CHUNK_Z = -2;
    private static final int PALETTE_SECTION_Y = BASE_Y >> 4;

    // Negative Overworld scanned volume: x in [NEG_X..NEG_X+8] (9), z in [NEG_Z-6..NEG_Z+8] (15).
    private static final int OW_NEG_MIN_X = NEG_X;
    private static final int OW_NEG_MAX_X = NEG_X + 8;
    private static final int OW_NEG_MIN_Z = PALETTE_Z;
    private static final int OW_NEG_MAX_Z = NEG_Z + 8;
    private static final int OW_NEG_FLOOR_BLOCKS =
            (OW_NEG_MAX_X - OW_NEG_MIN_X + 1) * (OW_NEG_MAX_Z - OW_NEG_MIN_Z + 1); // 9 * 15 = 135
    private static final int OW_ENTITY_MIN_CHUNK_X = -2;
    private static final int OW_ENTITY_MAX_CHUNK_X = -1;
    private static final int OW_ENTITY_MIN_CHUNK_Z = -2;
    private static final int OW_ENTITY_MAX_CHUNK_Z = -1;

    // Positive Overworld fixture group strictly inside chunk (1,1): x in [20..25], z in [18..23].
    private static final int POS_X = 20;
    private static final int POS_Z = 18;
    private static final int POS_CHUNK_X = 1;
    private static final int POS_CHUNK_Z = 1;
    private static final int OW_POS_MIN_X = POS_X;
    private static final int OW_POS_MAX_X = POS_X + 5;
    private static final int OW_POS_MIN_Z = POS_Z;
    private static final int OW_POS_MAX_Z = POS_Z + 5;
    private static final int OW_POS_FLOOR_BLOCKS =
            (OW_POS_MAX_X - OW_POS_MIN_X + 1) * (OW_POS_MAX_Z - OW_POS_MIN_Z + 1); // 6 * 6 = 36

    // Nether fixture group strictly inside chunk (-1,-1): x in [-12..-9], z in [-12..-9].
    private static final int NETHER_X = -12;
    private static final int NETHER_Y = 64;
    private static final int NETHER_Z = -12;
    private static final int NETHER_CHUNK_X = -1;
    private static final int NETHER_CHUNK_Z = -1;
    private static final int NETHER_MIN_X = NETHER_X;
    private static final int NETHER_MAX_X = NETHER_X + 3;
    private static final int NETHER_MIN_Z = NETHER_Z;
    private static final int NETHER_MAX_Z = NETHER_Z + 3;
    private static final int NETHER_FLOOR_BLOCKS =
            (NETHER_MAX_X - NETHER_MIN_X + 1) * (NETHER_MAX_Z - NETHER_MIN_Z + 1); // 4 * 4 = 16

    // 24 distinct block states inside a single 16x16x16 section -> guaranteed >16 states -> 5-bit HashMapPalette.
    private static final Material[] PALETTE_BLOCKS = {
            Material.STONE, Material.GRANITE, Material.DIORITE, Material.ANDESITE,
            Material.COBBLESTONE, Material.OAK_PLANKS, Material.SPRUCE_PLANKS, Material.BIRCH_PLANKS,
            Material.JUNGLE_PLANKS, Material.ACACIA_PLANKS, Material.DARK_OAK_PLANKS, Material.GOLD_BLOCK,
            Material.IRON_BLOCK, Material.DIAMOND_BLOCK, Material.EMERALD_BLOCK, Material.LAPIS_BLOCK,
            Material.REDSTONE_BLOCK, Material.COAL_BLOCK, Material.QUARTZ_BLOCK, Material.BRICKS,
            Material.OBSIDIAN, Material.NETHER_BRICKS, Material.PRISMARINE, Material.END_STONE
    };

    // Exact derived non-air fixture block counts:
    // OW negative: 135 floor + 24 palette + 2 anchor blocks + 6 containers + 1 sign + 4 redstone + 1 rail = 173.
    private static final int EXPECTED_OW_NEG_BLOCKS = OW_NEG_FLOOR_BLOCKS + PALETTE_BLOCKS.length + 2 + 6 + 1 + 4 + 1;
    // OW positive: 36 floor + 3 structural blocks + 1 chest + 1 sign = 41.
    private static final int EXPECTED_OW_POS_BLOCKS = OW_POS_FLOOR_BLOCKS + 3 + 1 + 1;
    // Nether: 16 floor + 3 structural blocks + 1 chest = 20.
    private static final int EXPECTED_NETHER_BLOCKS = NETHER_FLOOR_BLOCKS + 3 + 1;

    private static final int EXPECTED_CONTAINERS = 8; // 6 OW neg + 1 OW pos + 1 Nether
    private static final int EXPECTED_SEEDED_ENTITIES = 6; // 4 OW neg + 1 OW pos + 1 Nether
    private static final int EXPECTED_MUTATED_ENTITIES = 7; // + ow-pig-2-pillow
    private static final int MIN_SEEDED_PDC_ENTRIES = 51;
    private static final int MIN_MUTATED_PDC_ENTRIES = 59;

    private static final int BREW_FUEL_LEVEL = 20;

    private NamespacedKey pdcTagKey;
    private NamespacedKey pdcCounterKey;
    private NamespacedKey pdcEntityIdKey;

    @Override
    public void onEnable() {
        pdcTagKey = new NamespacedKey("pillow_rt", "tag");
        pdcCounterKey = new NamespacedKey("pillow_rt", "counter");
        pdcEntityIdKey = new NamespacedKey("pillow_rt", "fixture_id");

        String mode = System.getProperty("pillow.roundtrip.mode", "seed");
        String expected = System.getProperty("pillow.roundtrip.expectedDigest", "");

        Bukkit.getScheduler().runTask(this, () -> {
            World ow = findWorld(World.Environment.NORMAL);
            World ne = findWorld(World.Environment.NETHER);
            if (ow != null) {
                for (int cx = OW_ENTITY_MIN_CHUNK_X; cx <= OW_ENTITY_MAX_CHUNK_X; cx++) {
                    for (int cz = OW_ENTITY_MIN_CHUNK_Z; cz <= OW_ENTITY_MAX_CHUNK_Z; cz++) {
                        ow.setChunkForceLoaded(cx, cz, true);
                        ow.getChunkAt(cx, cz).getEntities();
                    }
                }
                ow.setChunkForceLoaded(POS_CHUNK_X, POS_CHUNK_Z, true);
                ow.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z).getEntities();
            }
            if (ne != null) {
                ne.setChunkForceLoaded(NETHER_CHUNK_X, NETHER_CHUNK_Z, true);
                ne.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z).getEntities();
            }
            Bukkit.getScheduler().runTaskLater(this, () -> {
                try {
                    runPhase(mode, expected);
                } catch (Throwable t) {
                    getLogger().severe("ROUNDTRIP_FAIL mode=" + mode + " error=" + t);
                    t.printStackTrace();
                } finally {
                    Bukkit.shutdown();
                }
            }, 20L);
        });
    }

    private void runPhase(String mode, String expected) throws Exception {
        World overworld = findWorld(World.Environment.NORMAL);
        World nether = findWorld(World.Environment.NETHER);
        check(overworld != null, "Missing Overworld");
        check(nether != null, "Missing Nether (allow-nether must be true)");

        switch (mode) {
            case "seed" -> {
                seedOverworld(overworld);
                seedNether(nether);
                forceSaveAll(overworld, nether);
                assertSeededState(overworld, nether);
                DigestResult res = computeDigest(overworld, nether);
                assertSeededCounts(res);
                getLogger().info("ROUNDTRIP_SEED_OK digest=" + res.sha256
                        + " owBlocks=" + (res.owNegBlocks + res.owPosBlocks)
                        + " owNegBlocks=" + res.owNegBlocks
                        + " owPosBlocks=" + res.owPosBlocks
                        + " netherBlocks=" + res.netherBlocks
                        + " containers=" + res.containers
                        + " entities=" + res.entities
                        + " pdc=" + res.pdcEntries);
            }
            case "mutate" -> {
                check(!expected.isEmpty(), "mutate mode requires -Dpillow.roundtrip.expectedDigest");
                assertSeededState(overworld, nether);
                DigestResult before = computeDigest(overworld, nether);
                assertSeededCounts(before);
                check(expected.equals(before.sha256),
                        "Stock->PillowMC digest mismatch! expected=" + expected + " actual=" + before.sha256);

                mutateOverworld(overworld);
                mutateNether(nether);
                forceSaveAll(overworld, nether);
                assertMutatedState(overworld, nether);

                DigestResult after = computeDigest(overworld, nether);
                assertMutatedCounts(after);
                check(!before.sha256.equals(after.sha256),
                        "Post-PillowMC digest did not change after mutations");
                getLogger().info("ROUNDTRIP_MUTATE_OK before=" + before.sha256
                        + " after=" + after.sha256
                        + " owBlocks=" + (after.owNegBlocks + after.owPosBlocks)
                        + " owNegBlocks=" + after.owNegBlocks
                        + " owPosBlocks=" + after.owPosBlocks
                        + " netherBlocks=" + after.netherBlocks
                        + " containers=" + after.containers
                        + " entities=" + after.entities
                        + " pdc=" + after.pdcEntries);
            }
            case "verify" -> {
                check(!expected.isEmpty(), "verify mode requires -Dpillow.roundtrip.expectedDigest");
                assertMutatedState(overworld, nether);
                DigestResult rollback = computeDigest(overworld, nether);
                assertMutatedCounts(rollback);
                check(expected.equals(rollback.sha256),
                        "PillowMC->Stock rollback digest mismatch! expected=" + expected + " actual=" + rollback.sha256);
                getLogger().info("ROUNDTRIP_VERIFY_OK digest=" + rollback.sha256
                        + " owBlocks=" + (rollback.owNegBlocks + rollback.owPosBlocks)
                        + " owNegBlocks=" + rollback.owNegBlocks
                        + " owPosBlocks=" + rollback.owPosBlocks
                        + " netherBlocks=" + rollback.netherBlocks
                        + " containers=" + rollback.containers
                        + " entities=" + rollback.entities
                        + " pdc=" + rollback.pdcEntries);
            }
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private void assertSeededCounts(DigestResult res) {
        check(res.owNegBlocks == EXPECTED_OW_NEG_BLOCKS,
                "Unexpected Overworld negative block count: expected=" + EXPECTED_OW_NEG_BLOCKS + " actual=" + res.owNegBlocks);
        check(res.owPosBlocks == EXPECTED_OW_POS_BLOCKS,
                "Unexpected Overworld positive block count: expected=" + EXPECTED_OW_POS_BLOCKS + " actual=" + res.owPosBlocks);
        check(res.netherBlocks == EXPECTED_NETHER_BLOCKS,
                "Unexpected Nether block count: expected=" + EXPECTED_NETHER_BLOCKS + " actual=" + res.netherBlocks);
        check(res.containers == EXPECTED_CONTAINERS,
                "Unexpected container count: expected=" + EXPECTED_CONTAINERS + " actual=" + res.containers);
        check(res.entities == EXPECTED_SEEDED_ENTITIES,
                "Unexpected seeded entity count: expected=" + EXPECTED_SEEDED_ENTITIES + " actual=" + res.entities);
        check(res.pdcEntries >= MIN_SEEDED_PDC_ENTRIES,
                "Too few seeded PDC entries: expected>=" + MIN_SEEDED_PDC_ENTRIES + " actual=" + res.pdcEntries);
    }

    private void assertMutatedCounts(DigestResult res) {
        check(res.owNegBlocks == EXPECTED_OW_NEG_BLOCKS,
                "Unexpected mutated Overworld negative block count: expected=" + EXPECTED_OW_NEG_BLOCKS + " actual=" + res.owNegBlocks);
        check(res.owPosBlocks == EXPECTED_OW_POS_BLOCKS,
                "Unexpected mutated Overworld positive block count: expected=" + EXPECTED_OW_POS_BLOCKS + " actual=" + res.owPosBlocks);
        check(res.netherBlocks == EXPECTED_NETHER_BLOCKS,
                "Unexpected mutated Nether block count: expected=" + EXPECTED_NETHER_BLOCKS + " actual=" + res.netherBlocks);
        check(res.containers == EXPECTED_CONTAINERS,
                "Unexpected mutated container count: expected=" + EXPECTED_CONTAINERS + " actual=" + res.containers);
        check(res.entities == EXPECTED_MUTATED_ENTITIES,
                "Unexpected mutated entity count: expected=" + EXPECTED_MUTATED_ENTITIES + " actual=" + res.entities);
        check(res.pdcEntries >= MIN_MUTATED_PDC_ENTRIES,
                "Too few mutated PDC entries: expected>=" + MIN_MUTATED_PDC_ENTRIES + " actual=" + res.pdcEntries);
    }

    private World findWorld(World.Environment env) {
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == env) return w;
        }
        return null;
    }

    private void seedOverworld(World world) {
        ensureOverworldEntityChunksLoaded(world);

        // Clear negative fixture volume across chunk boundary (-2,-2)..(-1,-1) so terrain is deterministic.
        for (int x = OW_NEG_MIN_X - 2; x <= OW_NEG_MAX_X + 2; x++) {
            for (int z = OW_NEG_MIN_Z - 2; z <= OW_NEG_MAX_Z + 2; z++) {
                for (int y = BASE_Y - 2; y <= BASE_Y + 6; y++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
                world.getBlockAt(x, BASE_Y - 1, z).setType(Material.STONE, false);
            }
        }
        clearFixtureEntities(world, OW_NEG_MIN_X - 2, BASE_Y - 2, OW_NEG_MIN_Z - 2,
                OW_NEG_MAX_X + 4, BASE_Y + 8, OW_NEG_MAX_Z + 4);

        // Clear positive fixture volume inside chunk (1,1).
        for (int x = OW_POS_MIN_X - 1; x <= OW_POS_MAX_X + 1; x++) {
            for (int z = OW_POS_MIN_Z - 1; z <= OW_POS_MAX_Z + 1; z++) {
                for (int y = BASE_Y - 2; y <= BASE_Y + 6; y++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
                world.getBlockAt(x, BASE_Y - 1, z).setType(Material.STONE, false);
            }
        }
        clearFixtureEntities(world, OW_POS_MIN_X - 2, BASE_Y - 2, OW_POS_MIN_Z - 2,
                OW_POS_MAX_X + 2, BASE_Y + 8, OW_POS_MAX_Z + 2);

        // 24-state diverse palette strictly inside chunk (-2,-2), section y=4 -> guarantees 5-bit HashMapPalette.
        check(PALETTE_BLOCKS.length == PALETTE_COLS * PALETTE_ROWS, "Palette dimensions mismatch");
        for (int i = 0; i < PALETTE_BLOCKS.length; i++) {
            int x = PALETTE_X + (i % PALETTE_COLS);
            int z = PALETTE_Z + (i / PALETTE_COLS);
            check((x >> 4) == PALETTE_CHUNK_X && (z >> 4) == PALETTE_CHUNK_Z && (BASE_Y >> 4) == PALETTE_SECTION_Y,
                    "Palette block escaped target section: " + x + "," + BASE_Y + "," + z);
            world.getBlockAt(x, BASE_Y, z).setType(PALETTE_BLOCKS[i], false);
        }

        // Cross-chunk anchor blocks (mutated on PillowMC to NETHERITE_BLOCK and COPPER_BLOCK).
        world.getBlockAt(NEG_X, BASE_Y, NEG_Z).setType(Material.GOLD_BLOCK, false);
        world.getBlockAt(NEG_X + 7, BASE_Y, NEG_Z + 2).setType(Material.IRON_BLOCK, false);

        // Containers (populate getSnapshotInventory(), apply PDC, assert update(true, false), then reacquire & verify!).
        Block chestBlock = world.getBlockAt(NEG_X, BASE_Y, NEG_Z + 4);
        chestBlock.setType(Material.CHEST, false);
        Chest chest = (Chest) chestBlock.getState();
        chest.getSnapshotInventory().setItem(0, taggedItem(Material.DIAMOND_SWORD, 1, "Relic Blade", "seed-sword", 101));
        chest.getSnapshotInventory().setItem(5, taggedItem(Material.GOLDEN_APPLE, 12, "Golden Ration", "seed-apple", 102));
        chest.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-chest-v1");
        chest.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 42);
        check(chest.update(true, false), "state.update failed for overworld negative chest");
        verifySeededOwNegChest(world);

        Block barrelBlock = world.getBlockAt(NEG_X + 2, BASE_Y, NEG_Z + 4);
        barrelBlock.setType(Material.BARREL, false);
        Barrel barrel = (Barrel) barrelBlock.getState();
        barrel.getSnapshotInventory().setItem(0, taggedItem(Material.EMERALD, 32, "Trade Gem", "seed-gem", 103));
        barrel.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-barrel-v1");
        check(barrel.update(true, false), "state.update failed for overworld barrel");
        verifyOwBarrel(world);

        // Hopper isolated with no container above/below and no item entities nearby -> deterministic contents.
        Block hopperBlock = world.getBlockAt(NEG_X + 4, BASE_Y + 1, NEG_Z + 4);
        hopperBlock.setType(Material.HOPPER, false);
        Hopper hopper = (Hopper) hopperBlock.getState();
        hopper.getSnapshotInventory().setItem(0, taggedItem(Material.IRON_INGOT, 7, "Hopper Ingot", "seed-iron", 104));
        hopper.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-hopper-v1");
        check(hopper.update(true, false), "state.update failed for overworld hopper");
        verifyOwHopper(world);

        // Furnace with NO fuel in fuel slot so smelting cannot tick across boots.
        Block furnaceBlock = world.getBlockAt(NEG_X + 6, BASE_Y, NEG_Z + 4);
        furnaceBlock.setType(Material.FURNACE, false);
        Furnace furnace = (Furnace) furnaceBlock.getState();
        FurnaceInventory furnaceSnap = furnace.getSnapshotInventory();
        furnaceSnap.setSmelting(new ItemStack(Material.RAW_IRON, 5));
        furnaceSnap.setResult(taggedItem(Material.IRON_INGOT, 3, "Smelted Bar", "seed-bar", 105));
        furnace.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-furnace-v1");
        check(furnace.update(true, false), "state.update failed for overworld furnace");
        verifyOwFurnace(world);

        // BrewingStand with pre-charged fuelLevel=20, BLAZE_POWDER fuel, NO ingredient & NO bottles -> zero tick drift.
        Block brewBlock = world.getBlockAt(NEG_X + 8, BASE_Y, NEG_Z + 4);
        brewBlock.setType(Material.BREWING_STAND, false);
        BrewingStand brew = (BrewingStand) brewBlock.getState();
        BrewerInventory brewSnap = brew.getSnapshotInventory();
        brewSnap.setFuel(new ItemStack(Material.BLAZE_POWDER, 4));
        brew.setFuelLevel(BREW_FUEL_LEVEL);
        brew.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-brew-v1");
        check(brew.update(true, false), "state.update failed for overworld brewing stand");
        verifyOwBrewingStand(world);

        Block shulkerBlock = world.getBlockAt(NEG_X + 8, BASE_Y, NEG_Z + 6);
        shulkerBlock.setType(Material.BLUE_SHULKER_BOX, false);
        ShulkerBox shulker = (ShulkerBox) shulkerBlock.getState();
        shulker.getSnapshotInventory().setItem(0, taggedItem(Material.ENDER_PEARL, 8, "Warp Pearl", "seed-pearl", 106));
        shulker.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-shulker-v1");
        check(shulker.update(true, false), "state.update failed for overworld shulker box");
        verifyOwShulkerBox(world);

        // Negative Sign with front & back text + PDC.
        Block signBlock = world.getBlockAt(NEG_X, BASE_Y, NEG_Z + 6);
        signBlock.setType(Material.OAK_SIGN, false);
        Sign sign = (Sign) signBlock.getState();
        sign.getSide(Side.FRONT).setLine(0, "PillowMC RC");
        sign.getSide(Side.FRONT).setLine(1, "RoundTrip-v1");
        sign.getSide(Side.BACK).setLine(0, "RollbackSafe");
        sign.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-sign-v1");
        check(sign.update(true, false), "state.update failed for overworld negative sign");

        // Static redstone line with applyPhysics=false.
        world.getBlockAt(NEG_X + 2, BASE_Y, NEG_Z + 6).setType(Material.REDSTONE_WIRE, false);
        world.getBlockAt(NEG_X + 3, BASE_Y, NEG_Z + 6).setType(Material.REPEATER, false);
        world.getBlockAt(NEG_X + 4, BASE_Y, NEG_Z + 6).setType(Material.COMPARATOR, false);
        world.getBlockAt(NEG_X + 5, BASE_Y, NEG_Z + 6).setType(Material.OBSERVER, false);

        // Positive Overworld fixture group in chunk (1,1): blocks, tagged Chest, Sign, Chunk PDC, force-load, frozen Pig.
        world.getBlockAt(POS_X, BASE_Y, POS_Z).setType(Material.QUARTZ_BLOCK, false);
        world.getBlockAt(POS_X + 1, BASE_Y, POS_Z).setType(Material.EMERALD_BLOCK, false);
        world.getBlockAt(POS_X + 2, BASE_Y, POS_Z).setType(Material.DIAMOND_BLOCK, false);

        Block posChestBlock = world.getBlockAt(POS_X, BASE_Y, POS_Z + 2);
        posChestBlock.setType(Material.CHEST, false);
        Chest posChest = (Chest) posChestBlock.getState();
        posChest.getSnapshotInventory().setItem(0, taggedItem(Material.GOLDEN_CARROT, 9, "Positive Ration", "seed-pos-carrot", 109));
        posChest.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-pos-chest-v1");
        posChest.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 21);
        check(posChest.update(true, false), "state.update failed for overworld positive chest");
        verifySeededOwPosChest(world);

        Block posSignBlock = world.getBlockAt(POS_X + 2, BASE_Y, POS_Z + 2);
        posSignBlock.setType(Material.OAK_SIGN, false);
        Sign posSign = (Sign) posSignBlock.getState();
        posSign.getSide(Side.FRONT).setLine(0, "PosChunk-1-1");
        posSign.getSide(Side.FRONT).setLine(1, "SeedPos-v1");
        posSign.getSide(Side.BACK).setLine(0, "PositiveSafe");
        posSign.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-pos-sign-v1");
        check(posSign.update(true, false), "state.update failed for overworld positive sign");

        // World PDC + negative & positive Chunk PDC + force-loaded flags.
        world.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "world-ow-v1");
        world.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 1);

        Chunk negChunk = world.getChunkAt(PALETTE_CHUNK_X, PALETTE_CHUNK_Z);
        negChunk.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "chunk-ow-v1");
        negChunk.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 7);
        world.setChunkForceLoaded(negChunk.getX(), negChunk.getZ(), true);

        Chunk posChunk = world.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z);
        posChunk.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "chunk-ow-pos-v1");
        posChunk.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 11);
        world.setChunkForceLoaded(posChunk.getX(), posChunk.getZ(), true);

        // Frozen, persistent entities in negative Overworld chunks (-2,-1) and (-1,-1).
        Villager villager = (Villager) world.spawnEntity(new Location(world, NEG_X + 1.5, BASE_Y, NEG_Z + 8.5), EntityType.VILLAGER);
        freezeLiving(villager, "ow-villager-1");
        villager.setProfession(Villager.Profession.LIBRARIAN);
        villager.setVillagerLevel(3);
        villager.setVillagerExperience(10);
        villager.setCustomName("Archivist");

        Pig pig = (Pig) world.spawnEntity(new Location(world, NEG_X + 3.5, BASE_Y, NEG_Z + 8.5), EntityType.PIG);
        freezeLiving(pig, "ow-pig-1");
        pig.setSaddle(true);
        pig.setCustomName("Truffle");

        ArmorStand stand = (ArmorStand) world.spawnEntity(new Location(world, NEG_X + 5.5, BASE_Y, NEG_Z + 8.5), EntityType.ARMOR_STAND);
        stand.setGravity(false);
        stand.setInvulnerable(true);
        stand.setPersistent(true);
        stand.setSilent(true);
        EntityEquipment standEquip = stand.getEquipment();
        check(standEquip != null, "Missing ArmorStand equipment");
        standEquip.setItem(EquipmentSlot.HEAD, taggedItem(Material.DIAMOND_HELMET, 1, "Crown", "seed-helm", 107));
        stand.getPersistentDataContainer().set(pdcEntityIdKey, PersistentDataType.STRING, "ow-stand-1");
        stand.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "stand-v1");

        // Minecart on rail with inventory.
        world.getBlockAt(NEG_X + 7, BASE_Y, NEG_Z + 8).setType(Material.RAIL, false);
        StorageMinecart cart = (StorageMinecart) world.spawnEntity(
                new Location(world, NEG_X + 7.5, BASE_Y + 0.0625, NEG_Z + 8.5), EntityType.CHEST_MINECART);
        cart.setGravity(false);
        cart.setInvulnerable(true);
        cart.setPersistent(true);
        cart.getInventory().setItem(0, taggedItem(Material.COAL, 16, "Minecart Fuel", "seed-coal", 108));
        cart.getPersistentDataContainer().set(pdcEntityIdKey, PersistentDataType.STRING, "ow-cart-1");

        // Frozen Pig in positive Overworld chunk (1,1).
        Pig posPig = (Pig) world.spawnEntity(new Location(world, POS_X + 4.5, BASE_Y, POS_Z + 4.5), EntityType.PIG);
        freezeLiving(posPig, "ow-pos-pig-1");
        posPig.setSaddle(false);
        posPig.setCustomName("PosPig");
    }

    private void seedNether(World nether) {
        ensureNetherEntityChunksLoaded(nether);

        for (int x = NETHER_MIN_X - 1; x <= NETHER_MAX_X + 1; x++) {
            for (int z = NETHER_MIN_Z - 1; z <= NETHER_MAX_Z + 1; z++) {
                for (int y = NETHER_Y - 1; y <= NETHER_Y + 4; y++) {
                    nether.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
                nether.getBlockAt(x, NETHER_Y - 1, z).setType(Material.NETHER_BRICKS, false);
            }
        }
        clearFixtureEntities(nether, NETHER_MIN_X - 2, NETHER_Y - 2, NETHER_MIN_Z - 2,
                NETHER_MAX_X + 2, NETHER_Y + 6, NETHER_MAX_Z + 2);

        nether.getBlockAt(NETHER_X, NETHER_Y, NETHER_Z).setType(Material.ANCIENT_DEBRIS, false);
        nether.getBlockAt(NETHER_X + 1, NETHER_Y, NETHER_Z).setType(Material.CRYING_OBSIDIAN, false);
        nether.getBlockAt(NETHER_X + 2, NETHER_Y, NETHER_Z).setType(Material.GOLD_BLOCK, false);

        Block netherChestBlock = nether.getBlockAt(NETHER_X, NETHER_Y, NETHER_Z + 2);
        netherChestBlock.setType(Material.CHEST, false);
        Chest netherChest = (Chest) netherChestBlock.getState();
        netherChest.getSnapshotInventory().setItem(0, taggedItem(Material.NETHERITE_INGOT, 2, "Netherite Core", "seed-netherite", 201));
        netherChest.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "nether-chest-v1");
        check(netherChest.update(true, false), "state.update failed for nether chest");
        verifySeededNetherChest(nether);

        nether.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "world-nether-v1");
        Chunk nChunk = nether.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z);
        nChunk.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "chunk-nether-v1");
        nether.setChunkForceLoaded(nChunk.getX(), nChunk.getZ(), true);

        ArmorStand nStand = (ArmorStand) nether.spawnEntity(
                new Location(nether, NETHER_X + 2.5, NETHER_Y, NETHER_Z + 2.5), EntityType.ARMOR_STAND);
        nStand.setGravity(false);
        nStand.setInvulnerable(true);
        nStand.setPersistent(true);
        nStand.setSilent(true);
        nStand.getPersistentDataContainer().set(pdcEntityIdKey, PersistentDataType.STRING, "nether-stand-1");
        nStand.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "nether-stand-v1");
    }

    private void mutateOverworld(World world) {
        // Mutate block states across negative chunk boundary (-2,-2) & (-1,-1) and positive chunk (1,1).
        world.getBlockAt(NEG_X, BASE_Y, NEG_Z).setType(Material.NETHERITE_BLOCK, false);
        world.getBlockAt(NEG_X + 7, BASE_Y, NEG_Z + 2).setType(Material.COPPER_BLOCK, false);
        world.getBlockAt(POS_X, BASE_Y, POS_Z).setType(Material.AMETHYST_BLOCK, false);

        // Mutate negative Chest inventory & PDC via getSnapshotInventory().
        Chest chest = (Chest) world.getBlockAt(NEG_X, BASE_Y, NEG_Z + 4).getState();
        chest.getSnapshotInventory().setItem(1, taggedItem(Material.BOOK, 3, "Pillow Ledger", "mut-book", 301));
        chest.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-chest-v2-pillow");
        chest.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 99);
        check(chest.update(true, false), "state.update failed for mutated overworld negative chest");
        verifyMutatedOwNegChest(world);

        // Mutate negative Sign text & PDC.
        Sign sign = (Sign) world.getBlockAt(NEG_X, BASE_Y, NEG_Z + 6).getState();
        sign.getSide(Side.FRONT).setLine(2, "SavedByPillow");
        sign.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-sign-v2-pillow");
        check(sign.update(true, false), "state.update failed for mutated overworld negative sign");

        // Mutate positive Chest inventory & PDC via getSnapshotInventory().
        Chest posChest = (Chest) world.getBlockAt(POS_X, BASE_Y, POS_Z + 2).getState();
        posChest.getSnapshotInventory().setItem(1, taggedItem(Material.COMPASS, 1, "Positive Compass", "mut-pos-compass", 303));
        posChest.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-pos-chest-v2-pillow");
        posChest.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 22);
        check(posChest.update(true, false), "state.update failed for mutated overworld positive chest");
        verifyMutatedOwPosChest(world);

        // Mutate positive Sign text & PDC.
        Sign posSign = (Sign) world.getBlockAt(POS_X + 2, BASE_Y, POS_Z + 2).getState();
        posSign.getSide(Side.FRONT).setLine(2, "PosMutPillow");
        posSign.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "ow-pos-sign-v2-pillow");
        check(posSign.update(true, false), "state.update failed for mutated overworld positive sign");

        // Mutate World + negative & positive Chunk PDC.
        world.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 2);
        Chunk negChunk = world.getChunkAt(PALETTE_CHUNK_X, PALETTE_CHUNK_Z);
        negChunk.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 14);
        Chunk posChunk = world.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z);
        posChunk.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "chunk-ow-pos-v2-pillow");
        posChunk.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, 22);

        // Add one new frozen entity on PillowMC to verify PillowMC-created entity NBT loads cleanly on Stock.
        Pig pig2 = (Pig) world.spawnEntity(new Location(world, NEG_X + 4.5, BASE_Y, NEG_Z + 8.5), EntityType.PIG);
        freezeLiving(pig2, "ow-pig-2-pillow");
        pig2.setSaddle(false);
        pig2.setCustomName("PillowPig");
    }

    private void mutateNether(World nether) {
        nether.getBlockAt(NETHER_X + 2, NETHER_Y, NETHER_Z).setType(Material.GILDED_BLACKSTONE, false);
        Chest netherChest = (Chest) nether.getBlockAt(NETHER_X, NETHER_Y, NETHER_Z + 2).getState();
        netherChest.getSnapshotInventory().setItem(1, taggedItem(Material.QUARTZ, 11, "Nether Quartz", "mut-quartz", 302));
        netherChest.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "nether-chest-v2-pillow");
        check(netherChest.update(true, false), "state.update failed for mutated nether chest");
        verifyMutatedNetherChest(nether);

        nether.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "world-nether-v2-pillow");
    }

    // ---- Immediate container live-state verifiers (reacquire fresh state after update) ----

    private void verifySeededOwNegChest(World world) {
        Chest live = requireState(world.getBlockAt(NEG_X, BASE_Y, NEG_Z + 4), Chest.class, "ow-neg-chest");
        Inventory inv = live.getSnapshotInventory();
        assertTaggedItem(inv.getItem(0), Material.DIAMOND_SWORD, 1, "Relic Blade", "seed-sword", 101,
                Enchantment.UNBREAKING, 3, "ow-neg-chest slot 0");
        assertEmptyItem(inv.getItem(1), "ow-neg-chest slot 1 (seeded)");
        assertTaggedItem(inv.getItem(5), Material.GOLDEN_APPLE, 12, "Golden Ration", "seed-apple", 102,
                null, 0, "ow-neg-chest slot 5");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-chest-v1", "ow-neg-chest pdc tag");
        assertPdcInt(live.getPersistentDataContainer(), pdcCounterKey, 42, "ow-neg-chest pdc counter");
    }

    private void verifyMutatedOwNegChest(World world) {
        Chest live = requireState(world.getBlockAt(NEG_X, BASE_Y, NEG_Z + 4), Chest.class, "ow-neg-chest");
        Inventory inv = live.getSnapshotInventory();
        assertTaggedItem(inv.getItem(0), Material.DIAMOND_SWORD, 1, "Relic Blade", "seed-sword", 101,
                Enchantment.UNBREAKING, 3, "ow-neg-chest slot 0");
        assertTaggedItem(inv.getItem(1), Material.BOOK, 3, "Pillow Ledger", "mut-book", 301,
                null, 0, "ow-neg-chest slot 1 (mutated)");
        assertTaggedItem(inv.getItem(5), Material.GOLDEN_APPLE, 12, "Golden Ration", "seed-apple", 102,
                null, 0, "ow-neg-chest slot 5");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-chest-v2-pillow", "ow-neg-chest pdc tag");
        assertPdcInt(live.getPersistentDataContainer(), pdcCounterKey, 99, "ow-neg-chest pdc counter");
    }

    private void verifyOwBarrel(World world) {
        Barrel live = requireState(world.getBlockAt(NEG_X + 2, BASE_Y, NEG_Z + 4), Barrel.class, "ow-barrel");
        assertTaggedItem(live.getSnapshotInventory().getItem(0), Material.EMERALD, 32, "Trade Gem", "seed-gem", 103,
                null, 0, "ow-barrel slot 0");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-barrel-v1", "ow-barrel pdc tag");
    }

    private void verifyOwHopper(World world) {
        Hopper live = requireState(world.getBlockAt(NEG_X + 4, BASE_Y + 1, NEG_Z + 4), Hopper.class, "ow-hopper");
        assertTaggedItem(live.getSnapshotInventory().getItem(0), Material.IRON_INGOT, 7, "Hopper Ingot", "seed-iron", 104,
                null, 0, "ow-hopper slot 0");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-hopper-v1", "ow-hopper pdc tag");
    }

    private void verifyOwFurnace(World world) {
        Furnace live = requireState(world.getBlockAt(NEG_X + 6, BASE_Y, NEG_Z + 4), Furnace.class, "ow-furnace");
        FurnaceInventory inv = live.getSnapshotInventory();
        assertPlainItem(inv.getSmelting(), Material.RAW_IRON, 5, "ow-furnace smelting");
        assertEmptyItem(inv.getFuel(), "ow-furnace fuel");
        assertTaggedItem(inv.getResult(), Material.IRON_INGOT, 3, "Smelted Bar", "seed-bar", 105,
                null, 0, "ow-furnace result");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-furnace-v1", "ow-furnace pdc tag");
    }

    private void verifyOwBrewingStand(World world) {
        BrewingStand live = requireState(world.getBlockAt(NEG_X + 8, BASE_Y, NEG_Z + 4), BrewingStand.class, "ow-brew");
        BrewerInventory inv = live.getSnapshotInventory();
        assertPlainItem(inv.getFuel(), Material.BLAZE_POWDER, 4, "ow-brew fuel");
        assertEmptyItem(inv.getIngredient(), "ow-brew ingredient");
        for (int slot = 0; slot < 3; slot++) {
            assertEmptyItem(inv.getItem(slot), "ow-brew bottle slot " + slot);
        }
        check(live.getFuelLevel() == BREW_FUEL_LEVEL,
                "ow-brew fuelLevel mismatch: expected=" + BREW_FUEL_LEVEL + " actual=" + live.getFuelLevel());
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-brew-v1", "ow-brew pdc tag");
    }

    private void verifyOwShulkerBox(World world) {
        ShulkerBox live = requireState(world.getBlockAt(NEG_X + 8, BASE_Y, NEG_Z + 6), ShulkerBox.class, "ow-shulker");
        assertTaggedItem(live.getSnapshotInventory().getItem(0), Material.ENDER_PEARL, 8, "Warp Pearl", "seed-pearl", 106,
                null, 0, "ow-shulker slot 0");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-shulker-v1", "ow-shulker pdc tag");
    }

    private void verifySeededOwPosChest(World world) {
        Chest live = requireState(world.getBlockAt(POS_X, BASE_Y, POS_Z + 2), Chest.class, "ow-pos-chest");
        Inventory inv = live.getSnapshotInventory();
        assertTaggedItem(inv.getItem(0), Material.GOLDEN_CARROT, 9, "Positive Ration", "seed-pos-carrot", 109,
                null, 0, "ow-pos-chest slot 0");
        assertEmptyItem(inv.getItem(1), "ow-pos-chest slot 1 (seeded)");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-pos-chest-v1", "ow-pos-chest pdc tag");
        assertPdcInt(live.getPersistentDataContainer(), pdcCounterKey, 21, "ow-pos-chest pdc counter");
    }

    private void verifyMutatedOwPosChest(World world) {
        Chest live = requireState(world.getBlockAt(POS_X, BASE_Y, POS_Z + 2), Chest.class, "ow-pos-chest");
        Inventory inv = live.getSnapshotInventory();
        assertTaggedItem(inv.getItem(0), Material.GOLDEN_CARROT, 9, "Positive Ration", "seed-pos-carrot", 109,
                null, 0, "ow-pos-chest slot 0");
        assertTaggedItem(inv.getItem(1), Material.COMPASS, 1, "Positive Compass", "mut-pos-compass", 303,
                null, 0, "ow-pos-chest slot 1 (mutated)");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "ow-pos-chest-v2-pillow", "ow-pos-chest pdc tag");
        assertPdcInt(live.getPersistentDataContainer(), pdcCounterKey, 22, "ow-pos-chest pdc counter");
    }

    private void verifySeededNetherChest(World nether) {
        Chest live = requireState(nether.getBlockAt(NETHER_X, NETHER_Y, NETHER_Z + 2), Chest.class, "nether-chest");
        Inventory inv = live.getSnapshotInventory();
        assertTaggedItem(inv.getItem(0), Material.NETHERITE_INGOT, 2, "Netherite Core", "seed-netherite", 201,
                null, 0, "nether-chest slot 0");
        assertEmptyItem(inv.getItem(1), "nether-chest slot 1 (seeded)");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "nether-chest-v1", "nether-chest pdc tag");
    }

    private void verifyMutatedNetherChest(World nether) {
        Chest live = requireState(nether.getBlockAt(NETHER_X, NETHER_Y, NETHER_Z + 2), Chest.class, "nether-chest");
        Inventory inv = live.getSnapshotInventory();
        assertTaggedItem(inv.getItem(0), Material.NETHERITE_INGOT, 2, "Netherite Core", "seed-netherite", 201,
                null, 0, "nether-chest slot 0");
        assertTaggedItem(inv.getItem(1), Material.QUARTZ, 11, "Nether Quartz", "mut-quartz", 302,
                null, 0, "nether-chest slot 1 (mutated)");
        assertPdcString(live.getPersistentDataContainer(), pdcTagKey, "nether-chest-v2-pillow", "nether-chest pdc tag");
    }

    // ---- Independent explicit postcondition assertions (M1) ----

    private void assertSeededState(World overworld, World nether) {
        ensureFixtureEntityChunksLoaded(overworld, nether);
        assertStaticFixtures(overworld, nether);

        // World & Chunk PDC.
        assertPdcString(overworld.getPersistentDataContainer(), pdcTagKey, "world-ow-v1", "ow world pdc tag");
        assertPdcInt(overworld.getPersistentDataContainer(), pdcCounterKey, 1, "ow world pdc counter (seeded)");
        Chunk negChunk = overworld.getChunkAt(PALETTE_CHUNK_X, PALETTE_CHUNK_Z);
        assertPdcString(negChunk.getPersistentDataContainer(), pdcTagKey, "chunk-ow-v1", "ow neg chunk pdc tag");
        assertPdcInt(negChunk.getPersistentDataContainer(), pdcCounterKey, 7, "ow neg chunk pdc counter (seeded)");
        Chunk posChunk = overworld.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z);
        assertPdcString(posChunk.getPersistentDataContainer(), pdcTagKey, "chunk-ow-pos-v1", "ow pos chunk pdc tag");
        assertPdcInt(posChunk.getPersistentDataContainer(), pdcCounterKey, 11, "ow pos chunk pdc counter (seeded)");

        assertPdcString(nether.getPersistentDataContainer(), pdcTagKey, "world-nether-v1", "nether world pdc tag (seeded)");
        Chunk nChunk = nether.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z);
        assertPdcString(nChunk.getPersistentDataContainer(), pdcTagKey, "chunk-nether-v1", "nether chunk pdc tag");

        // Mutable anchor blocks in seeded state.
        assertBlockType(overworld, NEG_X, BASE_Y, NEG_Z, Material.GOLD_BLOCK, "ow neg anchor 1 (seeded)");
        assertBlockType(overworld, NEG_X + 7, BASE_Y, NEG_Z + 2, Material.IRON_BLOCK, "ow neg anchor 2 (seeded)");
        assertBlockType(overworld, POS_X, BASE_Y, POS_Z, Material.QUARTZ_BLOCK, "ow pos anchor (seeded)");
        assertBlockType(nether, NETHER_X + 2, NETHER_Y, NETHER_Z, Material.GOLD_BLOCK, "nether anchor (seeded)");

        // Mutable containers in seeded state.
        verifySeededOwNegChest(overworld);
        verifySeededOwPosChest(overworld);
        verifySeededNetherChest(nether);

        // Signs in seeded state.
        assertSign(overworld, NEG_X, BASE_Y, NEG_Z + 6,
                "PillowMC RC", "RoundTrip-v1", "", "RollbackSafe", "ow-sign-v1", "ow-neg-sign (seeded)");
        assertSign(overworld, POS_X + 2, BASE_Y, POS_Z + 2,
                "PosChunk-1-1", "SeedPos-v1", "", "PositiveSafe", "ow-pos-sign-v1", "ow-pos-sign (seeded)");

        // Entities in seeded state.
        Map<String, Entity> owEntities = indexFixtureEntities(overworld);
        check(owEntities.size() == 5,
                "Expected 5 seeded Overworld fixture entities, got " + owEntities.size() + ": " + owEntities.keySet());
        check(!owEntities.containsKey("ow-pig-2-pillow"), "ow-pig-2-pillow must not exist in seeded state");
        assertSeededCoreEntities(owEntities, indexFixtureEntities(nether));
    }

    private void assertMutatedState(World overworld, World nether) {
        ensureFixtureEntityChunksLoaded(overworld, nether);
        assertStaticFixtures(overworld, nether);

        // World & Chunk PDC after PillowMC mutations.
        assertPdcString(overworld.getPersistentDataContainer(), pdcTagKey, "world-ow-v1", "ow world pdc tag");
        assertPdcInt(overworld.getPersistentDataContainer(), pdcCounterKey, 2, "ow world pdc counter (mutated)");
        Chunk negChunk = overworld.getChunkAt(PALETTE_CHUNK_X, PALETTE_CHUNK_Z);
        assertPdcString(negChunk.getPersistentDataContainer(), pdcTagKey, "chunk-ow-v1", "ow neg chunk pdc tag");
        assertPdcInt(negChunk.getPersistentDataContainer(), pdcCounterKey, 14, "ow neg chunk pdc counter (mutated)");
        Chunk posChunk = overworld.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z);
        assertPdcString(posChunk.getPersistentDataContainer(), pdcTagKey, "chunk-ow-pos-v2-pillow", "ow pos chunk pdc tag (mutated)");
        assertPdcInt(posChunk.getPersistentDataContainer(), pdcCounterKey, 22, "ow pos chunk pdc counter (mutated)");

        assertPdcString(nether.getPersistentDataContainer(), pdcTagKey, "world-nether-v2-pillow", "nether world pdc tag (mutated)");
        Chunk nChunk = nether.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z);
        assertPdcString(nChunk.getPersistentDataContainer(), pdcTagKey, "chunk-nether-v1", "nether chunk pdc tag");

        // Mutated blocks across negative OW, positive OW, and Nether.
        assertBlockType(overworld, NEG_X, BASE_Y, NEG_Z, Material.NETHERITE_BLOCK, "ow neg anchor 1 (mutated)");
        assertBlockType(overworld, NEG_X + 7, BASE_Y, NEG_Z + 2, Material.COPPER_BLOCK, "ow neg anchor 2 (mutated)");
        assertBlockType(overworld, POS_X, BASE_Y, POS_Z, Material.AMETHYST_BLOCK, "ow pos anchor (mutated)");
        assertBlockType(nether, NETHER_X + 2, NETHER_Y, NETHER_Z, Material.GILDED_BLACKSTONE, "nether anchor (mutated)");

        // Mutated containers.
        verifyMutatedOwNegChest(overworld);
        verifyMutatedOwPosChest(overworld);
        verifyMutatedNetherChest(nether);

        // Mutated Signs.
        assertSign(overworld, NEG_X, BASE_Y, NEG_Z + 6,
                "PillowMC RC", "RoundTrip-v1", "SavedByPillow", "RollbackSafe", "ow-sign-v2-pillow", "ow-neg-sign (mutated)");
        assertSign(overworld, POS_X + 2, BASE_Y, POS_Z + 2,
                "PosChunk-1-1", "SeedPos-v1", "PosMutPillow", "PositiveSafe", "ow-pos-sign-v2-pillow", "ow-pos-sign (mutated)");

        // Entities after PillowMC mutation (original 5 + ow-pig-2-pillow in OW, 1 in Nether).
        Map<String, Entity> owEntities = indexFixtureEntities(overworld);
        check(owEntities.size() == 6,
                "Expected 6 mutated Overworld fixture entities, got " + owEntities.size() + ": " + owEntities.keySet());
        assertSeededCoreEntities(owEntities, indexFixtureEntities(nether));

        Entity pig2Raw = owEntities.get("ow-pig-2-pillow");
        check(pig2Raw instanceof Pig, "Missing or wrong type for ow-pig-2-pillow: " + pig2Raw);
        Pig pig2 = (Pig) pig2Raw;
        check(!pig2.hasSaddle(), "ow-pig-2-pillow should not have saddle");
        check("PillowPig".equals(pig2.getCustomName()), "ow-pig-2-pillow name mismatch: " + pig2.getCustomName());
        assertPdcString(pig2.getPersistentDataContainer(), pdcTagKey, "frozen-ow-pig-2-pillow", "ow-pig-2-pillow pdc tag");
    }

    private void assertStaticFixtures(World overworld, World nether) {
        // Force-loaded flags on negative OW, positive OW, and Nether chunks.
        check(overworld.isChunkForceLoaded(PALETTE_CHUNK_X, PALETTE_CHUNK_Z),
                "Overworld negative chunk (-2,-2) not force-loaded");
        check(overworld.isChunkForceLoaded(POS_CHUNK_X, POS_CHUNK_Z),
                "Overworld positive chunk (1,1) not force-loaded");
        check(nether.isChunkForceLoaded(NETHER_CHUNK_X, NETHER_CHUNK_Z),
                "Nether chunk (-1,-1) not force-loaded");

        // 24-state palette intact inside single chunk section (-2,-2), y=4.
        for (int i = 0; i < PALETTE_BLOCKS.length; i++) {
            int x = PALETTE_X + (i % PALETTE_COLS);
            int z = PALETTE_Z + (i / PALETTE_COLS);
            assertBlockType(overworld, x, BASE_Y, z, PALETTE_BLOCKS[i], "palette[" + i + "]");
        }

        // Static redstone, rail, positive structural blocks, and Nether structural blocks.
        assertBlockType(overworld, NEG_X + 2, BASE_Y, NEG_Z + 6, Material.REDSTONE_WIRE, "redstone wire");
        assertBlockType(overworld, NEG_X + 3, BASE_Y, NEG_Z + 6, Material.REPEATER, "repeater");
        assertBlockType(overworld, NEG_X + 4, BASE_Y, NEG_Z + 6, Material.COMPARATOR, "comparator");
        assertBlockType(overworld, NEG_X + 5, BASE_Y, NEG_Z + 6, Material.OBSERVER, "observer");
        assertBlockType(overworld, NEG_X + 7, BASE_Y, NEG_Z + 8, Material.RAIL, "minecart rail");
        assertBlockType(overworld, POS_X + 1, BASE_Y, POS_Z, Material.EMERALD_BLOCK, "ow pos emerald");
        assertBlockType(overworld, POS_X + 2, BASE_Y, POS_Z, Material.DIAMOND_BLOCK, "ow pos diamond");
        assertBlockType(nether, NETHER_X, NETHER_Y, NETHER_Z, Material.ANCIENT_DEBRIS, "nether ancient debris");
        assertBlockType(nether, NETHER_X + 1, NETHER_Y, NETHER_Z, Material.CRYING_OBSIDIAN, "nether crying obsidian");

        // Unchanged containers.
        verifyOwBarrel(overworld);
        verifyOwHopper(overworld);
        verifyOwFurnace(overworld);
        verifyOwBrewingStand(overworld);
        verifyOwShulkerBox(overworld);
    }

    private void assertSeededCoreEntities(Map<String, Entity> owEntities, Map<String, Entity> neEntities) {
        Entity villagerRaw = owEntities.get("ow-villager-1");
        check(villagerRaw instanceof Villager, "Missing or wrong type for ow-villager-1: " + villagerRaw);
        Villager villager = (Villager) villagerRaw;
        check(Villager.Profession.LIBRARIAN.equals(villager.getProfession()),
                "ow-villager-1 profession mismatch: " + villager.getProfession());
        check(villager.getVillagerLevel() == 3,
                "ow-villager-1 level mismatch: " + villager.getVillagerLevel());
        check("Archivist".equals(villager.getCustomName()),
                "ow-villager-1 name mismatch: " + villager.getCustomName());
        assertPdcString(villager.getPersistentDataContainer(), pdcTagKey, "frozen-ow-villager-1", "ow-villager-1 pdc");

        Entity pigRaw = owEntities.get("ow-pig-1");
        check(pigRaw instanceof Pig, "Missing or wrong type for ow-pig-1: " + pigRaw);
        Pig pig = (Pig) pigRaw;
        check(pig.hasSaddle(), "ow-pig-1 lost saddle");
        check("Truffle".equals(pig.getCustomName()), "ow-pig-1 name mismatch: " + pig.getCustomName());
        assertPdcString(pig.getPersistentDataContainer(), pdcTagKey, "frozen-ow-pig-1", "ow-pig-1 pdc");

        Entity standRaw = owEntities.get("ow-stand-1");
        check(standRaw instanceof ArmorStand, "Missing or wrong type for ow-stand-1: " + standRaw);
        ArmorStand stand = (ArmorStand) standRaw;
        EntityEquipment standEquip = stand.getEquipment();
        check(standEquip != null, "ow-stand-1 equipment null");
        assertTaggedItem(standEquip.getItem(EquipmentSlot.HEAD), Material.DIAMOND_HELMET, 1, "Crown", "seed-helm", 107,
                null, 0, "ow-stand-1 helmet");
        assertPdcString(stand.getPersistentDataContainer(), pdcTagKey, "stand-v1", "ow-stand-1 pdc");

        Entity cartRaw = owEntities.get("ow-cart-1");
        check(cartRaw instanceof StorageMinecart, "Missing or wrong type for ow-cart-1: " + cartRaw);
        StorageMinecart cart = (StorageMinecart) cartRaw;
        assertTaggedItem(cart.getInventory().getItem(0), Material.COAL, 16, "Minecart Fuel", "seed-coal", 108,
                null, 0, "ow-cart-1 slot 0");

        Entity posPigRaw = owEntities.get("ow-pos-pig-1");
        check(posPigRaw instanceof Pig, "Missing or wrong type for ow-pos-pig-1: " + posPigRaw);
        Pig posPig = (Pig) posPigRaw;
        check(!posPig.hasSaddle(), "ow-pos-pig-1 unexpected saddle");
        check("PosPig".equals(posPig.getCustomName()), "ow-pos-pig-1 name mismatch: " + posPig.getCustomName());
        assertPdcString(posPig.getPersistentDataContainer(), pdcTagKey, "frozen-ow-pos-pig-1", "ow-pos-pig-1 pdc");

        check(neEntities.size() == 1,
                "Expected 1 Nether fixture entity, got " + neEntities.size() + ": " + neEntities.keySet());
        Entity nStandRaw = neEntities.get("nether-stand-1");
        check(nStandRaw instanceof ArmorStand, "Missing or wrong type for nether-stand-1: " + nStandRaw);
        assertPdcString(nStandRaw.getPersistentDataContainer(), pdcTagKey, "nether-stand-v1", "nether-stand-1 pdc");
    }

    private List<Entity> collectFixtureEntities(World world) {
        Map<java.util.UUID, Entity> unique = new java.util.LinkedHashMap<>();
        if (world.getEnvironment() == World.Environment.NORMAL) {
            for (int cx = OW_ENTITY_MIN_CHUNK_X; cx <= OW_ENTITY_MAX_CHUNK_X; cx++) {
                for (int cz = OW_ENTITY_MIN_CHUNK_Z; cz <= OW_ENTITY_MAX_CHUNK_Z; cz++) {
                    for (Entity e : world.getChunkAt(cx, cz).getEntities()) {
                        if (e.getPersistentDataContainer().has(pdcEntityIdKey, PersistentDataType.STRING)) {
                            unique.put(e.getUniqueId(), e);
                        }
                    }
                }
            }
            for (Entity e : world.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z).getEntities()) {
                if (e.getPersistentDataContainer().has(pdcEntityIdKey, PersistentDataType.STRING)) {
                    unique.put(e.getUniqueId(), e);
                }
            }
        } else if (world.getEnvironment() == World.Environment.NETHER) {
            for (Entity e : world.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z).getEntities()) {
                if (e.getPersistentDataContainer().has(pdcEntityIdKey, PersistentDataType.STRING)) {
                    unique.put(e.getUniqueId(), e);
                }
            }
        }
        return new ArrayList<>(unique.values());
    }

    private Map<String, Entity> indexFixtureEntities(World world) {
        Map<String, Entity> byId = new HashMap<>();
        for (Entity e : collectFixtureEntities(world)) {
            String id = e.getPersistentDataContainer().get(pdcEntityIdKey, PersistentDataType.STRING);
            if (id != null) {
                Entity prev = byId.put(id, e);
                check(prev == null, "Duplicate fixture entity id in " + world.getName() + ": " + id);
            }
        }
        return byId;
    }

    private void assertBlockType(World world, int x, int y, int z, Material expected, String label) {
        Material actual = world.getBlockAt(x, y, z).getType();
        check(actual == expected, label + " at (" + x + "," + y + "," + z + ") mismatch: expected=" + expected + " actual=" + actual);
    }

    private void assertSign(World world, int x, int y, int z,
            String front0, String front1, String front2, String back0, String pdcTag, String label) {
        Sign sign = requireState(world.getBlockAt(x, y, z), Sign.class, label);
        check(front0.equals(sign.getSide(Side.FRONT).getLine(0)),
                label + " front[0] mismatch: expected=" + front0 + " actual=" + sign.getSide(Side.FRONT).getLine(0));
        check(front1.equals(sign.getSide(Side.FRONT).getLine(1)),
                label + " front[1] mismatch: expected=" + front1 + " actual=" + sign.getSide(Side.FRONT).getLine(1));
        check(front2.equals(sign.getSide(Side.FRONT).getLine(2)),
                label + " front[2] mismatch: expected=" + front2 + " actual=" + sign.getSide(Side.FRONT).getLine(2));
        check(back0.equals(sign.getSide(Side.BACK).getLine(0)),
                label + " back[0] mismatch: expected=" + back0 + " actual=" + sign.getSide(Side.BACK).getLine(0));
        assertPdcString(sign.getPersistentDataContainer(), pdcTagKey, pdcTag, label + " pdc tag");
    }

    private <T extends BlockState> T requireState(Block block, Class<T> type, String label) {
        BlockState state = block.getState();
        check(type.isInstance(state), label + " state mismatch: expected=" + type.getSimpleName() + " actual=" + state.getClass().getSimpleName());
        return type.cast(state);
    }

    private void assertTaggedItem(ItemStack item, Material mat, int amount, String displayName, String tag, int counter,
            Enchantment expectedEnchant, int expectedEnchantLevel, String label) {
        check(item != null && !item.getType().isAir(), label + " missing item");
        check(item.getType() == mat, label + " material mismatch: expected=" + mat + " actual=" + item.getType());
        check(item.getAmount() == amount, label + " amount mismatch: expected=" + amount + " actual=" + item.getAmount());
        ItemMeta meta = item.getItemMeta();
        check(meta != null, label + " missing ItemMeta");
        check(meta.hasDisplayName() && displayName.equals(meta.getDisplayName()),
                label + " displayName mismatch: expected=" + displayName + " actual=" + (meta.hasDisplayName() ? meta.getDisplayName() : "<none>"));
        if (expectedEnchant != null) {
            int actualLevel = meta.getEnchantLevel(expectedEnchant);
            check(actualLevel == expectedEnchantLevel,
                    label + " enchant " + expectedEnchant.getKeyOrThrow() + " mismatch: expected=" + expectedEnchantLevel + " actual=" + actualLevel);
        }
        assertPdcString(meta.getPersistentDataContainer(), pdcTagKey, tag, label + " item pdc tag");
        assertPdcInt(meta.getPersistentDataContainer(), pdcCounterKey, counter, label + " item pdc counter");
    }

    private void assertPlainItem(ItemStack item, Material mat, int amount, String label) {
        check(item != null && !item.getType().isAir(), label + " missing item");
        check(item.getType() == mat, label + " material mismatch: expected=" + mat + " actual=" + item.getType());
        check(item.getAmount() == amount, label + " amount mismatch: expected=" + amount + " actual=" + item.getAmount());
    }

    private void assertEmptyItem(ItemStack item, String label) {
        check(item == null || item.getType().isAir(),
                label + " expected empty slot, found " + (item == null ? "null" : item.getType() + "x" + item.getAmount()));
    }

    private void assertPdcString(PersistentDataContainer pdc, NamespacedKey key, String expected, String label) {
        String actual = pdc.get(key, PersistentDataType.STRING);
        check(expected.equals(actual), label + " mismatch: expected=" + expected + " actual=" + actual);
    }

    private void assertPdcInt(PersistentDataContainer pdc, NamespacedKey key, int expected, String label) {
        Integer actual = pdc.get(key, PersistentDataType.INTEGER);
        check(actual != null && actual == expected, label + " mismatch: expected=" + expected + " actual=" + actual);
    }

    // ---- Entity chunk loading & helpers (M2) ----

    private void ensureOverworldEntityChunksLoaded(World overworld) {
        for (int cx = OW_ENTITY_MIN_CHUNK_X; cx <= OW_ENTITY_MAX_CHUNK_X; cx++) {
            for (int cz = OW_ENTITY_MIN_CHUNK_Z; cz <= OW_ENTITY_MAX_CHUNK_Z; cz++) {
                overworld.getChunkAt(cx, cz).getEntities();
            }
        }
        overworld.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z).getEntities();
    }

    private void ensureNetherEntityChunksLoaded(World nether) {
        nether.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z).getEntities();
    }

    private void ensureFixtureEntityChunksLoaded(World overworld, World nether) {
        ensureOverworldEntityChunksLoaded(overworld);
        ensureNetherEntityChunksLoaded(nether);
    }

    private void freezeLiving(LivingEntity entity, String fixtureId) {
        entity.setAI(false);
        entity.setGravity(false);
        entity.setInvulnerable(true);
        entity.setPersistent(true);
        entity.setSilent(true);
        entity.setRemoveWhenFarAway(false);
        entity.getPersistentDataContainer().set(pdcEntityIdKey, PersistentDataType.STRING, fixtureId);
        entity.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, "frozen-" + fixtureId);
    }

    private ItemStack taggedItem(Material mat, int amount, String displayName, String tag, int counter) {
        ItemStack stack = new ItemStack(mat, amount);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(displayName);
            if (mat == Material.DIAMOND_SWORD) {
                meta.addEnchant(Enchantment.UNBREAKING, 3, true);
            }
            meta.getPersistentDataContainer().set(pdcTagKey, PersistentDataType.STRING, tag);
            meta.getPersistentDataContainer().set(pdcCounterKey, PersistentDataType.INTEGER, counter);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private void clearFixtureEntities(World world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        for (Entity e : new ArrayList<>(world.getEntities())) {
            Location loc = e.getLocation();
            if (loc.getBlockX() >= minX && loc.getBlockX() <= maxX
                    && loc.getBlockY() >= minY && loc.getBlockY() <= maxY
                    && loc.getBlockZ() >= minZ && loc.getBlockZ() <= maxZ) {
                if (e.getPersistentDataContainer().has(pdcEntityIdKey, PersistentDataType.STRING)) {
                    e.remove();
                }
            }
        }
    }

    private void forceSaveAll(World overworld, World nether) {
        overworld.save();
        nether.save();
    }

    // ---- Deterministic Digest Computation ----

    private record DigestResult(
            String sha256,
            int owNegBlocks,
            int owPosBlocks,
            int netherBlocks,
            int containers,
            int entities,
            int pdcEntries) {}

    private DigestResult computeDigest(World overworld, World nether) throws Exception {
        // Synchronously load entity storage for EVERY fixture chunk before scanning entities (M2).
        ensureFixtureEntityChunksLoaded(overworld, nether);

        StringBuilder sb = new StringBuilder(16384);
        int[] counts = new int[6]; // [owNegBlocks, owPosBlocks, netherBlocks, containers, entities, pdcEntries]

        // Overworld World PDC + Negative Chunk (-2,-2) + Positive Chunk (1,1).
        sb.append("WORLD_OW_PDC=").append(encodePdc(overworld.getPersistentDataContainer(), counts)).append('\n');

        Chunk owNegChunk = overworld.getChunkAt(PALETTE_CHUNK_X, PALETTE_CHUNK_Z);
        sb.append("CHUNK_OW_NEG_FORCED=").append(overworld.isChunkForceLoaded(owNegChunk.getX(), owNegChunk.getZ())).append('\n');
        sb.append("CHUNK_OW_NEG_PDC=").append(encodePdc(owNegChunk.getPersistentDataContainer(), counts)).append('\n');

        Chunk owPosChunk = overworld.getChunkAt(POS_CHUNK_X, POS_CHUNK_Z);
        sb.append("CHUNK_OW_POS_FORCED=").append(overworld.isChunkForceLoaded(owPosChunk.getX(), owPosChunk.getZ())).append('\n');
        sb.append("CHUNK_OW_POS_PDC=").append(encodePdc(owPosChunk.getPersistentDataContainer(), counts)).append('\n');

        // Overworld Negative blocks + tile states in deterministic coordinate order.
        for (int x = OW_NEG_MIN_X; x <= OW_NEG_MAX_X; x++) {
            for (int y = BASE_Y - 1; y <= BASE_Y + 1; y++) {
                for (int z = OW_NEG_MIN_Z; z <= OW_NEG_MAX_Z; z++) {
                    Block b = overworld.getBlockAt(x, y, z);
                    BlockData data = b.getBlockData();
                    if (b.getType() != Material.AIR) counts[0]++;
                    sb.append("OWB_NEG ").append(x).append(',').append(y).append(',').append(z)
                            .append('=').append(data.getAsString(true)).append('\n');
                    encodeBlockState(sb, b.getState(), counts);
                }
            }
        }

        // Overworld Positive blocks + tile states in deterministic coordinate order.
        for (int x = OW_POS_MIN_X; x <= OW_POS_MAX_X; x++) {
            for (int y = BASE_Y - 1; y <= BASE_Y + 1; y++) {
                for (int z = OW_POS_MIN_Z; z <= OW_POS_MAX_Z; z++) {
                    Block b = overworld.getBlockAt(x, y, z);
                    BlockData data = b.getBlockData();
                    if (b.getType() != Material.AIR) counts[1]++;
                    sb.append("OWB_POS ").append(x).append(',').append(y).append(',').append(z)
                            .append('=').append(data.getAsString(true)).append('\n');
                    encodeBlockState(sb, b.getState(), counts);
                }
            }
        }

        encodeFixtureEntities(sb, "OWE", overworld, counts);

        // Nether World PDC + Chunk (-1,-1).
        sb.append("WORLD_NE_PDC=").append(encodePdc(nether.getPersistentDataContainer(), counts)).append('\n');
        Chunk neChunk = nether.getChunkAt(NETHER_CHUNK_X, NETHER_CHUNK_Z);
        sb.append("CHUNK_NE_FORCED=").append(nether.isChunkForceLoaded(neChunk.getX(), neChunk.getZ())).append('\n');
        sb.append("CHUNK_NE_PDC=").append(encodePdc(neChunk.getPersistentDataContainer(), counts)).append('\n');

        for (int x = NETHER_MIN_X; x <= NETHER_MAX_X; x++) {
            for (int y = NETHER_Y - 1; y <= NETHER_Y + 1; y++) {
                for (int z = NETHER_MIN_Z; z <= NETHER_MAX_Z; z++) {
                    Block b = nether.getBlockAt(x, y, z);
                    if (b.getType() != Material.AIR) counts[2]++;
                    sb.append("NEB ").append(x).append(',').append(y).append(',').append(z)
                            .append('=').append(b.getBlockData().getAsString(true)).append('\n');
                    encodeBlockState(sb, b.getState(), counts);
                }
            }
        }
        encodeFixtureEntities(sb, "NEE", nether, counts);

        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) hex.append(String.format("%02x", b & 0xFF));
        return new DigestResult(hex.toString(), counts[0], counts[1], counts[2], counts[3], counts[4], counts[5]);
    }

    private void encodeBlockState(StringBuilder sb, BlockState state, int[] counts) {
        if (state instanceof Chest c) {
            counts[3]++;
            sb.append("  TILE_CHEST pdc=").append(encodePdc(c.getPersistentDataContainer(), counts))
                    .append(" inv=").append(encodeInventory(c.getSnapshotInventory(), counts)).append('\n');
        } else if (state instanceof Barrel b) {
            counts[3]++;
            sb.append("  TILE_BARREL pdc=").append(encodePdc(b.getPersistentDataContainer(), counts))
                    .append(" inv=").append(encodeInventory(b.getSnapshotInventory(), counts)).append('\n');
        } else if (state instanceof Hopper h) {
            counts[3]++;
            sb.append("  TILE_HOPPER pdc=").append(encodePdc(h.getPersistentDataContainer(), counts))
                    .append(" inv=").append(encodeInventory(h.getSnapshotInventory(), counts)).append('\n');
        } else if (state instanceof Furnace f) {
            counts[3]++;
            sb.append("  TILE_FURNACE pdc=").append(encodePdc(f.getPersistentDataContainer(), counts))
                    .append(" inv=").append(encodeInventory(f.getSnapshotInventory(), counts)).append('\n');
        } else if (state instanceof BrewingStand br) {
            counts[3]++;
            sb.append("  TILE_BREW pdc=").append(encodePdc(br.getPersistentDataContainer(), counts))
                    .append(" fuelLevel=").append(br.getFuelLevel())
                    .append(" inv=").append(encodeInventory(br.getSnapshotInventory(), counts)).append('\n');
        } else if (state instanceof ShulkerBox sh) {
            counts[3]++;
            sb.append("  TILE_SHULKER pdc=").append(encodePdc(sh.getPersistentDataContainer(), counts))
                    .append(" inv=").append(encodeInventory(sh.getSnapshotInventory(), counts)).append('\n');
        } else if (state instanceof Sign s) {
            sb.append("  TILE_SIGN pdc=").append(encodePdc(s.getPersistentDataContainer(), counts))
                    .append(" front=").append(String.join("|", s.getSide(Side.FRONT).getLines()))
                    .append(" back=").append(String.join("|", s.getSide(Side.BACK).getLines())).append('\n');
        }
    }

    private void encodeFixtureEntities(StringBuilder sb, String prefix, World world, int[] counts) {
        List<Entity> fixtures = collectFixtureEntities(world);
        fixtures.sort(Comparator.comparing(e -> e.getPersistentDataContainer().get(pdcEntityIdKey, PersistentDataType.STRING)));
        for (Entity e : fixtures) {
            counts[4]++;
            String id = e.getPersistentDataContainer().get(pdcEntityIdKey, PersistentDataType.STRING);
            Location loc = e.getLocation();
            sb.append(prefix).append(' ').append(id)
                    .append(" type=").append(e.getType().name())
                    .append(" pos=").append(Math.round(loc.getX() * 100.0)).append(',')
                    .append(Math.round(loc.getY() * 100.0)).append(',')
                    .append(Math.round(loc.getZ() * 100.0))
                    .append(" name=").append(e.getCustomName())
                    .append(" pdc=").append(encodePdc(e.getPersistentDataContainer(), counts));
            if (e instanceof Villager v) {
                sb.append(" prof=").append(v.getProfession().getKeyOrThrow()).append(" lvl=").append(v.getVillagerLevel());
            } else if (e instanceof Pig p) {
                sb.append(" saddle=").append(p.hasSaddle());
            } else if (e instanceof ArmorStand a) {
                EntityEquipment eq = a.getEquipment();
                sb.append(" helm=").append(encodeItem(eq == null ? null : eq.getItem(EquipmentSlot.HEAD), counts));
            } else if (e instanceof StorageMinecart m) {
                sb.append(" inv=").append(encodeInventory(m.getInventory(), counts));
            }
            sb.append('\n');
        }
    }

    private String encodeInventory(Inventory inv, int[] counts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (item != null && !item.getType().isAir()) {
                sb.append(i).append(':').append(encodeItem(item, counts)).append(';');
            }
        }
        return sb.toString();
    }

    private String encodeItem(ItemStack item, int[] counts) {
        if (item == null || item.getType().isAir()) return "EMPTY";
        StringBuilder sb = new StringBuilder();
        sb.append(item.getType().name()).append('x').append(item.getAmount());
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (meta.hasDisplayName()) sb.append("[name=").append(meta.getDisplayName()).append(']');
            if (meta.hasEnchants()) {
                TreeMap<String, Integer> sorted = new TreeMap<>();
                for (Map.Entry<Enchantment, Integer> en : meta.getEnchants().entrySet()) {
                    sorted.put(en.getKey().getKeyOrThrow().toString(), en.getValue());
                }
                sb.append("[ench=").append(sorted).append(']');
            }
            String pdc = encodePdc(meta.getPersistentDataContainer(), counts);
            if (!pdc.isEmpty()) sb.append("[pdc=").append(pdc).append(']');
        }
        return sb.toString();
    }

    private String encodePdc(PersistentDataContainer pdc, int[] counts) {
        List<NamespacedKey> keys = new ArrayList<>(pdc.getKeys());
        keys.sort(Comparator.comparing(NamespacedKey::toString));
        StringBuilder sb = new StringBuilder();
        for (NamespacedKey k : keys) {
            counts[5]++;
            String val;
            if (pdc.has(k, PersistentDataType.STRING)) {
                val = "S:" + pdc.get(k, PersistentDataType.STRING);
            } else if (pdc.has(k, PersistentDataType.INTEGER)) {
                val = "I:" + pdc.get(k, PersistentDataType.INTEGER);
            } else {
                val = "?";
            }
            sb.append(k).append('=').append(val).append(',');
        }
        return sb.toString();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
