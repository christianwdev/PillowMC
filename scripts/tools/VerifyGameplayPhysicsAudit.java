import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.DataResult;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.NonNullList;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.TemptGoal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.CookingBookCategory;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeMap;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.FireBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.HopperBatch;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.command.CraftCommandMap;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.craftbukkit.inventory.RecipeIterator;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry;
import org.bukkit.craftbukkit.persistence.DirtyCraftPersistentDataContainer;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.inventory.BrewingStandFuelEvent;
import org.bukkit.event.inventory.FurnaceSmeltEvent;
import org.bukkit.event.inventory.FurnaceStartSmeltEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.SimplePluginManager;
import org.spigotmc.SpigotWorldConfig;

/**
 * Targeted regression verifier for the Gameplay, Entities, Physics, VoxelShapes, AI,
 * Hoppers, Furnaces, BrewingStands, Explosions, CraftEntity, PoiManager, TemptGoal,
 * Recipes, PDC copyTo, and Collections audit fixes.
 */
public final class VerifyGameplayPhysicsAudit {

    private static sun.misc.Unsafe UNSAFE;
    private static MinecraftServer STUB_CONSOLE;
    private static CraftServer STUB_SERVER;
    private static SimplePluginManager PLUGIN_MANAGER;
    private static Plugin STUB_PLUGIN;
    private static Map<UUID, org.bukkit.World> SERVER_WORLDS;

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static RegistryAccess.Frozen stubRegistryAccess() {
        return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    }

    private static Class<?> stubDedicatedServerClass() throws Exception {
        var dedDesc = java.lang.constant.ClassDesc.of("net.minecraft.server.dedicated.DedicatedServer");
        var regAccessDesc = java.lang.constant.ClassDesc.of("net.minecraft.core.RegistryAccess$Frozen");
        var ownerDesc = java.lang.constant.ClassDesc.of(VerifyGameplayPhysicsAudit.class.getName());
        var stubDesc = java.lang.constant.ClassDesc.of(VerifyGameplayPhysicsAudit.class.getName() + "$StubDedicatedServerDyn");
        byte[] bytes = java.lang.classfile.ClassFile.of().build(stubDesc, cb -> {
            cb.withSuperclass(dedDesc);
            cb.withMethodBody("registryAccess",
                    java.lang.constant.MethodTypeDesc.of(regAccessDesc),
                    java.lang.reflect.AccessFlag.PUBLIC.mask(),
                    cob -> {
                        cob.invokestatic(ownerDesc, "stubRegistryAccess", java.lang.constant.MethodTypeDesc.of(regAccessDesc));
                        cob.areturn();
                    });
        });
        return java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
    }

    private static EntityType<?> entityTypeCompat(String name) throws Exception {
        try {
            return (EntityType<?>) Class.forName("net.minecraft.world.entity.EntityTypes").getField(name).get(null);
        } catch (ClassNotFoundException e) {
            return (EntityType<?>) EntityType.class.getField(name).get(null);
        }
    }

    private static void initStubBukkitServer() throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        UNSAFE = (sun.misc.Unsafe) theUnsafe.get(null);

        MinecraftServer stubConsole = (MinecraftServer) UNSAFE.allocateInstance(stubDedicatedServerClass());
        STUB_CONSOLE = stubConsole;
        Field srvThread = MinecraftServer.class.getDeclaredField("serverThread");
        srvThread.setAccessible(true);
        srvThread.set(stubConsole, Thread.currentThread());
        Field debugSubF = MinecraftServer.class.getDeclaredField("debugSubscribers");
        debugSubF.setAccessible(true);
        debugSubF.set(stubConsole, new net.minecraft.util.debug.ServerDebugSubscribers(stubConsole));

        STUB_SERVER = (CraftServer) UNSAFE.allocateInstance(CraftServer.class);
        Field regF = CraftServer.class.getDeclaredField("registries");
        regF.setAccessible(true);
        regF.set(STUB_SERVER, new HashMap<Class<?>, org.bukkit.Registry<?>>() {
            @Override
            public org.bukkit.Registry<?> computeIfAbsent(Class<?> key, java.util.function.Function<? super Class<?>, ? extends org.bukkit.Registry<?>> mappingFunction) {
                org.bukkit.Registry<?> existing = get(key);
                if (existing != null) {
                    return existing;
                }
                try {
                    return super.computeIfAbsent(key, mappingFunction);
                } catch (Throwable ignored) {
                    org.bukkit.Registry<?> empty = new org.bukkit.Registry<org.bukkit.Keyed>() {
                        @Override public org.bukkit.Keyed get(NamespacedKey k) { return null; }
                        @Override public org.bukkit.Keyed getOrThrow(NamespacedKey k) { throw new IllegalArgumentException(String.valueOf(k)); }
                        @Override public java.util.stream.Stream<org.bukkit.Keyed> stream() { return java.util.stream.Stream.empty(); }
                        @Override public java.util.Iterator<org.bukkit.Keyed> iterator() { return java.util.Collections.emptyIterator(); }
                    };
                    put(key, empty);
                    return empty;
                }
            }
        });
        Field consoleF = CraftServer.class.getDeclaredField("console");
        consoleF.setAccessible(true);
        consoleF.set(STUB_SERVER, stubConsole);

        Field loggerF = CraftServer.class.getDeclaredField("logger");
        loggerF.setAccessible(true);
        loggerF.set(STUB_SERVER, Logger.getLogger("VerifyGameplayPhysicsAudit"));

        CraftCommandMap cmdMap = new CraftCommandMap(STUB_SERVER);
        Field cmdMapF = CraftServer.class.getDeclaredField("commandMap");
        cmdMapF.setAccessible(true);
        cmdMapF.set(STUB_SERVER, cmdMap);

        PLUGIN_MANAGER = new SimplePluginManager(STUB_SERVER, cmdMap);
        Field pmF = CraftServer.class.getDeclaredField("pluginManager");
        pmF.setAccessible(true);
        pmF.set(STUB_SERVER, PLUGIN_MANAGER);

        SERVER_WORLDS = new HashMap<>();
        Field worldsF = CraftServer.class.getDeclaredField("worlds");
        worldsF.setAccessible(true);
        worldsF.set(STUB_SERVER, new HashMap<String, org.bukkit.World>());

        // Install STUB_SERVER on Bukkit via reflection so Bukkit.isPrimaryThread() / Bukkit.getServer() work
        Field bukkitServer = Bukkit.class.getDeclaredField("server");
        bukkitServer.setAccessible(true);
        bukkitServer.set(null, STUB_SERVER);

        PluginDescriptionFile desc = new PluginDescriptionFile("AuditProbe", "1.0", "AuditProbe");
        STUB_PLUGIN = (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isEnabled" -> true;
                    case "getName" -> "AuditProbe";
                    case "getDescription" -> desc;
                    case "getLogger" -> Logger.getLogger("AuditProbe");
                    case "toString" -> "AuditProbe";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static <T extends Event> void registerListener(Class<T> eventClass, java.util.function.Consumer<T> handler) {
        Listener dummy = new Listener() {};
        PLUGIN_MANAGER.registerEvent(
                eventClass, dummy, EventPriority.NORMAL,
                (l, event) -> {
                    if (eventClass.isInstance(event)) {
                        handler.accept(eventClass.cast(event));
                    }
                },
                STUB_PLUGIN);
    }

    private static void setSpigotConfig(Level level, SpigotWorldConfig cfg) throws Exception {
        Field f = Level.class.getDeclaredField("spigotConfig");
        f.setAccessible(true);
        f.set(level, cfg);
    }

    private static SpigotWorldConfig newSpigotConfig() throws Exception {
        SpigotWorldConfig cfg = (SpigotWorldConfig) UNSAFE.allocateInstance(SpigotWorldConfig.class);
        cfg.hopperAmount = 1;
        cfg.hopperTransfer = 8;
        cfg.hopperCheck = 1;
        cfg.hopperCanLoadChunks = false;
        return cfg;
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        DataComponentMap defaultComps = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        BuiltInRegistries.ITEM.listElements().forEach(r -> {
            if (!r.areComponentsBound()) {
                r.bindComponents(defaultComps);
            }
        });
        initStubBukkitServer();
        try {
            verifyEntityEquipmentCountZeroGrow();
            verifyBlockCollisionsMaxIntWraparound();
            verifyVoxelShapeAuditFixes();
            verifyBlockGetterAndEntityInsideBlocks();
            verifyPersistentDataContainerCopyTo();
            verifyHopperLimitsAndEvents();
            verifyFurnaceBurnAuditFixes();
            verifyRecipeIteratorByKeySync();
            verifyBrainMidTickActivitySwitch();
            verifyEntitySectionCallbackMutation();
            verifyGoalSelectorGuardsAndMutators();
            verifyBlockScanUtilsMutationSafety();
            verifyClassInstanceMultiMapUnmodifiableRaw();
            verifyFireBlockRngParity();
            verifyServerExplosionAuditFixes();
            verifyCraftEntityCrossWorldTeleportYawPitch();
            verifyBrewingStandItemsReplacement();
            verifyPoiManagerPrunedChunkUnpacking();
            verifyTemptGoalRangeCap();
            System.out.println("GAMEPLAY_PHYSICS_AUDIT_OK 19_suites_passed");
        } finally {
            HandlerList.unregisterAll();
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    // 1. EntityEquipment count-0 stack mask bug (Inventory.addResource pattern + tick() + real enchantment visitor)
    private static void verifyEntityEquipmentCountZeroGrow() throws Exception {
        EntityEquipment eq = new EntityEquipment();
        check(eq.isEmpty(), "Fresh EntityEquipment must be empty");

        // Build a real synthetic Enchantment on the offhand diamond sword
        Enchantment testEnchant = new Enchantment(
                Component.literal("AuditTestEnchant"),
                Enchantment.definition(
                        HolderSet.direct(Items.DIAMOND_SWORD.builtInRegistryHolder()),
                        1, 5, Enchantment.constantCost(1), Enchantment.constantCost(10), 1,
                        EquipmentSlotGroup.OFFHAND),
                HolderSet.empty(),
                DataComponentMap.EMPTY);
        Holder<Enchantment> enchantHolder = Holder.direct(testEnchant);

        // Install count-0 stack, tick() while empty, then grow(1) in place
        ItemStack stack = new ItemStack(Items.DIAMOND_SWORD, 1);
        stack.setCount(0);
        check(stack.isEmpty(), "Zero-count stack should report isEmpty()");
        eq.set(EquipmentSlot.OFFHAND, stack);

        // Prepare LivingEntity stub & call eq.tick(dummy) WHILE count==0!
        // Must NOT clear the mask bit for the non-canonical count-0 stack.
        List<ItemStack> dropped = new ArrayList<>();
        LivingEntity dummy = allocateLivingEntityStub(eq, dropped);
        eq.tick(dummy);
        int offhandBit = 1 << EquipmentSlot.OFFHAND.ordinal();
        check((eq.getNonEmptyMask() & offhandBit) != 0,
                "EntityEquipment.tick() must NOT clear nonEmptyMask bit for count-0 non-canonical stack");

        // Even after checking isEmpty() while count==0, the mask must keep tracking the non-canonical stack!
        check(eq.isEmpty(), "Equipment with count-0 stack must still report isEmpty()");
        DataResult<Tag> emptyEncoded = EntityEquipment.CODEC.encodeStart(NbtOps.INSTANCE, eq);
        check(emptyEncoded.isSuccess(), "CODEC encode of count-0 equipment must succeed");
        check(((CompoundTag) emptyEncoded.getOrThrow()).isEmpty(), "CODEC must not serialize count-0 stack");

        // Now grow in place
        stack.grow(1);
        check(!stack.isEmpty() && stack.getCount() == 1, "Stack grew to 1");
        check(!eq.isEmpty(), "EntityEquipment.isEmpty() must be false after in-place grow(1)");
        check((eq.getNonEmptyMask() & offhandBit) != 0, "nonEmptyMask must include OFFHAND after grow(1)");
        check(eq.get(EquipmentSlot.OFFHAND) == stack, "get(OFFHAND) must return the grown stack");

        // CODEC must now serialize OFFHAND (previously dropped on save!)
        DataResult<Tag> nonEmptyEncoded = EntityEquipment.CODEC.encodeStart(NbtOps.INSTANCE, eq);
        check(nonEmptyEncoded.isSuccess(), "CODEC encode after grow(1) must succeed: " + nonEmptyEncoded);
        CompoundTag encodedTag = (CompoundTag) nonEmptyEncoded.getOrThrow();
        check(encodedTag.contains("offhand"), "CODEC must serialize grown OFFHAND stack: " + encodedTag);

        check((dummy.getNonEmptyEquipmentMask() & offhandBit) != 0, "LivingEntity.getNonEmptyEquipmentMask() must include OFFHAND");

        // Attach a real Enchantment on a count-0 stack, tick() while empty, grow(1), and verify
        // EnchantmentHelper.runIterationOnEquipment ACTUALLY delivers that enchantment to the visitor!
        ItemEnchantments.Mutable mutEnch = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        mutEnch.set(enchantHolder, 3);
        stack.set(DataComponents.ENCHANTMENTS, mutEnch.toImmutable());
        stack.setCount(0);
        eq.tick(dummy);
        stack.grow(1);
        List<String> receivedEnchants = new ArrayList<>();
        Class<?> visitorIface = Class.forName("net.minecraft.world.item.enchantment.EnchantmentHelper$EnchantmentInSlotVisitor");
        Method runIter = EnchantmentHelper.class.getDeclaredMethod("runIterationOnEquipment", LivingEntity.class, visitorIface);
        runIter.setAccessible(true);
        Object recordingVisitor = Proxy.newProxyInstance(
                visitorIface.getClassLoader(), new Class<?>[]{visitorIface}, (p, m, a) -> {
                    if ("accept".equals(m.getName())) {
                        receivedEnchants.add(a[0] + "@" + a[1]);
                    }
                    return null;
                });
        runIter.invoke(null, dummy, recordingVisitor);
        check(receivedEnchants.size() == 1 && receivedEnchants.get(0).endsWith("@3"),
                "EnchantmentHelper.runIterationOnEquipment must deliver real OFFHAND enchantment level 3, got " + receivedEnchants);

        // Verify collectEquipmentChanges reports the grown OFFHAND item
        @SuppressWarnings("unchecked")
        Map<EquipmentSlot, ItemStack> changes;
        try {
            Field lastEquipField = LivingEntity.class.getDeclaredField("lastEquipmentItems");
            lastEquipField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<EquipmentSlot, ItemStack> lastItems = (Map<EquipmentSlot, ItemStack>) lastEquipField.get(dummy);
            Method collectChanges = LivingEntity.class.getDeclaredMethod("collectEquipmentChanges", Map.class);
            collectChanges.setAccessible(true);
            changes = (Map<EquipmentSlot, ItemStack>) collectChanges.invoke(dummy, lastItems);
        } catch (NoSuchMethodException | NoSuchFieldException legacy) {
            Method collectChanges = LivingEntity.class.getDeclaredMethod("collectEquipmentChanges");
            collectChanges.setAccessible(true);
            changes = (Map<EquipmentSlot, ItemStack>) collectChanges.invoke(dummy);
        }
        check(changes != null && changes.containsKey(EquipmentSlot.OFFHAND) && changes.get(EquipmentSlot.OFFHAND) == stack,
                "collectEquipmentChanges() must report grown OFFHAND item");

        // Verify dropAll drops the grown OFFHAND stack
        eq.dropAll(dummy);
        check(dropped.size() == 1 && dropped.get(0) == stack, "dropAll() must drop grown OFFHAND item");
        check(eq.isEmpty() && eq.getNonEmptyMask() == 0, "dropAll() must clear equipment and mask");
    }

    private static final class DummyLiving extends LivingEntity {
        List<ItemStack> dropped;
        protected DummyLiving() { super(null, null); }
        // 26.3+: EntityEquipment.dropAll calls createItemStackToDrop
        public ItemEntity createItemStackToDrop(ItemStack stack, boolean dropAround, boolean includeThrowerName) {
            dropped.add(stack);
            return null;
        }
        // 26.2: EntityEquipment.dropAll calls drop(ItemStack, boolean, boolean)
        public ItemEntity drop(ItemStack stack, boolean dropAround, boolean includeThrowerName) {
            dropped.add(stack);
            return null;
        }
        @Override public net.minecraft.world.entity.HumanoidArm getMainArm() { return net.minecraft.world.entity.HumanoidArm.RIGHT; }
    }

    private static final class ProbeEntity extends Entity {
        final List<BlockPos> insideBlocks = new ArrayList<>();
        protected ProbeEntity() { super(null, null); }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override public boolean hurtServer(ServerLevel level, net.minecraft.world.damagesource.DamageSource s, float f) { return false; }
        @Override protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput i) {}
        @Override protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput o) {}
        @Override protected boolean isAffectedByBlocks() { return true; }
        @Override public boolean isAlive() { return true; }
        @Override public boolean isOnFire() { return false; }
        @Override public int getTicksFrozen() { return 0; }
        @Override public void setTicksFrozen(int ticks) {}
        @Override public boolean isInWaterOrRain() { return false; }
        protected void onInsideBlock(BlockState state) {
            // Track via custom level or state hook; see ProbeBlockLevel
        }
        protected void onInsideBlock(BlockState state, java.util.function.BooleanSupplier isCancelled) {
            // 26.4+ signature
        }
        void runApply() {
            super.applyEffectsFromBlocks();
        }
    }

    public interface StubServerLevelHost {
        StubServerLevelState stubState();
    }

    public static final class StubServerLevelState {
        RecipeManager stubRecipeManager;
        Map<BlockPos, BlockState> blocks;
        List<ServerPlayer> stubPlayers;
        AtomicReference<BlockState> lastSetBlock;
        AtomicBoolean denyUnloadedChunk;
        Runnable onComparatorUpdate;
        java.util.function.Function<BlockPos, BlockEntity> beLookup;
        java.util.function.Predicate<BlockPos> chunkLoadedPred;
        java.util.function.Consumer<BlockPos> onGetBlockState;
        java.util.function.Predicate<Entity> onAddEntity;
        LevelChunk fixedChunk;
        int minY, maxY;

        void initFields() {
            this.blocks = new HashMap<>();
            this.stubPlayers = new ArrayList<>();
            this.lastSetBlock = new AtomicReference<>();
            this.denyUnloadedChunk = new AtomicBoolean(false);
            this.minY = -64;
            this.maxY = 319;
        }
        public long getGameTime() { return 1L; }
        public int getMinY() { return minY; }
        public int getMaxY() { return maxY; }
        public int getHeight() { return maxY - minY + 1; }
        public boolean isOutsideBuildHeight(int y) { return y < minY || y > maxY; }
        public CraftServer getCraftServer() { return STUB_SERVER; }
        public MinecraftServer getServer() { return STUB_CONSOLE; }
        public boolean isRaining() { return false; }
        public RecipeManager recipeAccess() { return stubRecipeManager; }
        public List<ServerPlayer> players() { return stubPlayers; }
        public boolean hasChunkAt(BlockPos pos) {
            if (chunkLoadedPred != null) return chunkLoadedPred.test(pos);
            return !denyUnloadedChunk.get();
        }
        public LevelChunk getChunk(int cx, int cz) {
            if (denyUnloadedChunk.get()) {
                throw new AssertionError("Attempted to load unloaded chunk (" + cx + "," + cz + ")!");
            }
            return fixedChunk;
        }
        public BlockEntity getBlockEntity(BlockPos pos) {
            if (beLookup != null) return beLookup.apply(pos);
            return null;
        }
        public BlockState getBlockState(BlockPos pos) {
            if (denyUnloadedChunk.get()) {
                throw new AssertionError("Attempted getBlockState on unloaded chunk at " + pos);
            }
            if (onGetBlockState != null) onGetBlockState.accept(pos);
            return blocks.getOrDefault(pos.immutable(), Blocks.AIR.defaultBlockState());
        }
        public boolean addFreshEntity(Entity entity) {
            if (onAddEntity != null) return onAddEntity.test(entity);
            return true;
        }
        public boolean setBlock(BlockPos pos, BlockState state, int flags) {
            blocks.put(pos.immutable(), state);
            lastSetBlock.set(state);
            return true;
        }
        public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
            return setBlock(pos, state, flags);
        }
        public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {}
        public void updateNeighbourForOutputSignal(BlockPos pos, Block block) {
            if (onComparatorUpdate != null) {
                onComparatorUpdate.run();
            }
        }
        public void blockEntityChanged(BlockPos pos) {}
        @Override public String toString() { return "StubServerLevel"; }
    }

    private static volatile Class<?> STUB_SERVER_LEVEL_CLASS;
    private static volatile Field STUB_STATE_FIELD;
    private static volatile Class<?> STONE_LEVEL_CLASS;

    private static Class<?> stubServerLevelClass() throws Exception {
        Class<?> cls = STUB_SERVER_LEVEL_CLASS;
        if (cls != null) return cls;
        var thisDesc = java.lang.constant.ClassDesc.of("VerifyGameplayPhysicsAudit$DynStubServerLevel");
        var superDesc = java.lang.constant.ClassDesc.ofDescriptor(ServerLevel.class.descriptorString());
        var hostDesc = java.lang.constant.ClassDesc.ofDescriptor(StubServerLevelHost.class.descriptorString());
        var stateDesc = java.lang.constant.ClassDesc.ofDescriptor(StubServerLevelState.class.descriptorString());
        byte[] bytes = java.lang.classfile.ClassFile.of().build(thisDesc, cb -> {
            cb.withFlags(java.lang.reflect.AccessFlag.PUBLIC, java.lang.reflect.AccessFlag.FINAL);
            cb.withSuperclass(superDesc);
            cb.withInterfaceSymbols(hostDesc);
            cb.withField("state", stateDesc, java.lang.classfile.ClassFile.ACC_PUBLIC);
            cb.withMethodBody("stubState", java.lang.constant.MethodTypeDesc.of(stateDesc),
                    java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                        cob.aload(0);
                        cob.getfield(thisDesc, "state", stateDesc);
                        cob.areturn();
                    });
            try {
                Class<?> pbCls = Class.forName("net.minecraft.world.item.alchemy.PotionBrewing");
                var pbDesc = java.lang.constant.ClassDesc.ofDescriptor(pbCls.descriptorString());
                cb.withMethodBody("potionBrewing", java.lang.constant.MethodTypeDesc.of(pbDesc),
                        java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                            cob.getstatic(pbDesc, "EMPTY", pbDesc);
                            cob.areturn();
                        });
            } catch (ClassNotFoundException ignored) {
                // MC 26.3+ removed PotionBrewing
            }
            for (Method m : StubServerLevelState.class.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge() || !java.lang.reflect.Modifier.isPublic(m.getModifiers())) continue;
                var retType = m.getReturnType();
                var paramTypes = m.getParameterTypes();
                var paramDescs = new java.lang.constant.ClassDesc[paramTypes.length];
                for (int i = 0; i < paramTypes.length; i++) {
                    paramDescs[i] = java.lang.constant.ClassDesc.ofDescriptor(paramTypes[i].descriptorString());
                }
                var mtd = java.lang.constant.MethodTypeDesc.of(
                        java.lang.constant.ClassDesc.ofDescriptor(retType.descriptorString()), paramDescs);
                cb.withMethodBody(m.getName(), mtd, java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                    cob.aload(0);
                    cob.getfield(thisDesc, "state", stateDesc);
                    int slot = 1;
                    for (Class<?> pt : paramTypes) {
                        if (pt == int.class || pt == boolean.class || pt == byte.class || pt == short.class || pt == char.class) {
                            cob.iload(slot++);
                        } else if (pt == long.class) {
                            cob.lload(slot);
                            slot += 2;
                        } else if (pt == float.class) {
                            cob.fload(slot++);
                        } else if (pt == double.class) {
                            cob.dload(slot);
                            slot += 2;
                        } else {
                            cob.aload(slot++);
                        }
                    }
                    cob.invokevirtual(stateDesc, m.getName(), mtd);
                    if (retType == void.class) cob.return_();
                    else if (retType == int.class || retType == boolean.class || retType == byte.class || retType == short.class || retType == char.class) cob.ireturn();
                    else if (retType == long.class) cob.lreturn();
                    else if (retType == float.class) cob.freturn();
                    else if (retType == double.class) cob.dreturn();
                    else cob.areturn();
                });
            }
        });
        cls = java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
        STUB_STATE_FIELD = cls.getField("state");
        STUB_SERVER_LEVEL_CLASS = cls;
        return cls;
    }

    private static ServerLevel allocateRawStubLevel() throws Exception {
        Class<?> cls = stubServerLevelClass();
        ServerLevel lvl = (ServerLevel) UNSAFE.allocateInstance(cls);
        STUB_STATE_FIELD.set(lvl, new StubServerLevelState());
        return lvl;
    }

    private static StubServerLevelState stub(ServerLevel lvl) {
        return ((StubServerLevelHost) lvl).stubState();
    }

    public static BlockState stoneLevelGetBlockState(BlockPos pos) {
        return Blocks.STONE.defaultBlockState();
    }

    private static Class<?> stoneLevelClass() throws Exception {
        Class<?> cls = STONE_LEVEL_CLASS;
        if (cls != null) return cls;
        var thisDesc = java.lang.constant.ClassDesc.of("VerifyGameplayPhysicsAudit$DynStoneLevel");
        var superDesc = java.lang.constant.ClassDesc.ofDescriptor(ServerLevel.class.descriptorString());
        var ownerDesc = java.lang.constant.ClassDesc.ofDescriptor(VerifyGameplayPhysicsAudit.class.descriptorString());
        var posDesc = java.lang.constant.ClassDesc.ofDescriptor(BlockPos.class.descriptorString());
        var stateDesc = java.lang.constant.ClassDesc.ofDescriptor(BlockState.class.descriptorString());
        var mtd = java.lang.constant.MethodTypeDesc.of(stateDesc, posDesc);
        byte[] bytes = java.lang.classfile.ClassFile.of().build(thisDesc, cb -> {
            cb.withFlags(java.lang.reflect.AccessFlag.PUBLIC, java.lang.reflect.AccessFlag.FINAL);
            cb.withSuperclass(superDesc);
            cb.withMethodBody("getBlockState", mtd, java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                cob.aload(1);
                cob.invokestatic(ownerDesc, "stoneLevelGetBlockState", mtd);
                cob.areturn();
            });
        });
        cls = java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
        STONE_LEVEL_CLASS = cls;
        return cls;
    }

    private static RecipeManager newEmptyRecipeManager() {
        HolderLookup.RegistryLookup<Recipe<?>> emptyLookup = new HolderLookup.RegistryLookup.Delegate<Recipe<?>>() {
            @Override public HolderLookup.RegistryLookup<Recipe<?>> parent() { return null; }
            @Override public java.util.stream.Stream<Holder.Reference<Recipe<?>>> listElements() { return java.util.stream.Stream.empty(); }
        };
        HolderLookup.Provider provider = new HolderLookup.Provider() {
            @Override public java.util.stream.Stream<ResourceKey<? extends Registry<?>>> listRegistryKeys() { return java.util.stream.Stream.of(Registries.RECIPE); }
            @SuppressWarnings("unchecked")
            @Override public <T> Optional<HolderLookup.RegistryLookup<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
                return Registries.RECIPE.equals(key) ? Optional.of((HolderLookup.RegistryLookup<T>) emptyLookup) : Optional.empty();
            }
        };
        RecipeManager mgr = new RecipeManager(provider);
        try {
            // MC 26.2 initializes RecipeManager.recipes to immutable RecipeMap.EMPTY
            Method createIterable = RecipeMap.class.getMethod("create", Iterable.class);
            mgr.recipes = (RecipeMap) createIterable.invoke(null, List.of());
        } catch (NoSuchMethodException ignored) {
            // MC 26.3+ RecipeManager(provider) already initializes a mutable RecipeMap
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        return mgr;
    }

    private static ServerLevel newStubLevel() throws Exception {
        ServerLevel lvl = allocateRawStubLevel();
        StubServerLevelState st = stub(lvl);
        st.initFields();
        st.stubRecipeManager = newEmptyRecipeManager();
        setSpigotConfig(lvl, newSpigotConfig());
        Field randomF = Level.class.getDeclaredField("random");
        randomF.setAccessible(true);
        randomF.set(lvl, new net.minecraft.world.level.levelgen.LegacyRandomSource(42L));
        ServerChunkCache nullScc = allocateChunkNowStubCache(null);
        Field csF = ServerLevel.class.getDeclaredField("chunkSource");
        csF.setAccessible(true);
        csF.set(lvl, nullScc);
        Field capTeF = Level.class.getDeclaredField("capturedTileEntities");
        capTeF.setAccessible(true);
        capTeF.set(lvl, new HashMap<>());
        return lvl;
    }

    @SuppressWarnings("unchecked")
    private static LivingEntity allocateLivingEntityStub(EntityEquipment eq, List<ItemStack> dropped) throws Exception {
        DummyLiving dummy = (DummyLiving) UNSAFE.allocateInstance(DummyLiving.class);
        dummy.dropped = dropped;
        Field eqField = LivingEntity.class.getDeclaredField("equipment");
        eqField.setAccessible(true);
        eqField.set(dummy, eq);
        Field lastField = LivingEntity.class.getDeclaredField("lastEquipmentItems");
        lastField.setAccessible(true);
        EnumMap<EquipmentSlot, ItemStack> lastMap = new EnumMap<>(EquipmentSlot.class);
        for (EquipmentSlot s : EquipmentSlot.values()) {
            lastMap.put(s, ItemStack.EMPTY);
        }
        lastField.set(dummy, lastMap);
        Field attrField = LivingEntity.class.getDeclaredField("attributes");
        attrField.setAccessible(true);
        attrField.set(dummy, new net.minecraft.world.entity.ai.attributes.AttributeMap(
                net.minecraft.world.entity.ai.attributes.AttributeSupplier.builder().build()));
        Field activeLocEnchF = LivingEntity.class.getDeclaredField("activeLocationDependentEnchantments");
        activeLocEnchF.setAccessible(true);
        activeLocEnchF.set(dummy, new EnumMap<>(EquipmentSlot.class));
        Field levelField = Entity.class.getDeclaredField("level");
        levelField.setAccessible(true);
        levelField.set(dummy, newStubLevel());
        return dummy;
    }

    private static CollisionGetter singleBlockCollisionGetter(BlockPos solidPos, boolean rejectNegativeCoords) {
        BlockGetter chunk = new BlockGetter() {
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
            @Override public BlockState getBlockState(BlockPos pos) {
                if (rejectNegativeCoords && (pos.getX() < 0 || pos.getY() < 0 || pos.getZ() < 0)) {
                    throw new AssertionError("Observed wrapped negative block coordinate: " + pos);
                }
                return (solidPos != null && pos.equals(solidPos))
                        ? Blocks.STONE.defaultBlockState()
                        : Blocks.AIR.defaultBlockState();
            }
            @Override public FluidState getFluidState(BlockPos pos) { return Fluids.EMPTY.defaultFluidState(); }
            @Override public int getHeight() { return 384; }
            @Override public int getMinY() { return -64; }
        };
        return new CollisionGetter() {
            @Override public WorldBorder getWorldBorder() { return new WorldBorder(); }
            @Override public BlockGetter getChunkForCollisions(int cx, int cz) {
                if (rejectNegativeCoords && (cx < 0 || cz < 0)) {
                    throw new AssertionError("Observed wrapped negative chunk coordinate: (" + cx + "," + cz + ")");
                }
                return chunk;
            }
            @Override public List<VoxelShape> getEntityCollisions(Entity entity, AABB box) { return List.of(); }
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
            @Override public BlockState getBlockState(BlockPos pos) { return chunk.getBlockState(pos); }
            @Override public FluidState getFluidState(BlockPos pos) { return Fluids.EMPTY.defaultFluidState(); }
            @Override public int getHeight() { return 384; }
            @Override public int getMinY() { return -64; }
        };
    }

    // 2. BlockCollisions Integer.MAX_VALUE/MIN_VALUE wraparound, boundary-block padding, 3-axis volume overflow,
    //    findSupportingBlock, and BlockGetter stationary traversal wraparound
    private static void verifyBlockCollisionsMaxIntWraparound() throws Exception {
        Method hasCol = BlockCollisions.class.getDeclaredMethod("hasBlockCollision", CollisionGetter.class, CollisionContext.class, AABB.class, boolean.class);
        hasCol.setAccessible(true);

        // Case A: Upper bound 2147483646.25 -> old Mth.floor(2147483646.25 + 1e-7) + 1 == Integer.MAX_VALUE!
        // Use Y/Z >= 20 so legitimate -1 padding stays strictly positive; any negative coord is genuine wraparound.
        CollisionGetter throwOnNeg = singleBlockCollisionGetter(null, true);
        AABB triggerWrapX = new AABB(2147483645.25, 20.25, 20.25, 2147483646.25, 20.75, 20.75);
        AABB triggerWrapAll = new AABB(2147483645.25, 2147483645.25, 2147483645.25, 2147483646.25, 2147483646.25, 2147483646.25);
        for (AABB box : new AABB[]{triggerWrapX, triggerWrapAll}) {
            BlockCollisions<BlockPos> iter = new BlockCollisions<>(throwOnNeg, CollisionContext.empty(), box, false, (pos, shape) -> pos.immutable());
            check(!iter.hasNext(), "Empty getter near 2147483646.25 must return 0 collisions without negative wrap");
            check(!(boolean) hasCol.invoke(null, throwOnNeg, CollisionContext.empty(), box, false),
                    "hasBlockCollision near 2147483646.25 must terminate without negative wrap");
            Vec3 moved = BlockCollisions.collideBoundingBox(throwOnNeg, null, CollisionContext.empty(), new Vec3(0.2, 0.0, 0.0), box, List.of(), false);
            check(moved.x == 0.2 && moved.y == 0.0 && moved.z == 0.0, "collideBoundingBox near 2147483646.25 must succeed");
        }

        // Case B: Solid block AT Integer.MAX_VALUE MUST NOT be discarded as padding!
        BlockPos maxPos = new BlockPos(Integer.MAX_VALUE, 20, 20);
        CollisionGetter maxSolidGetter = singleBlockCollisionGetter(maxPos, true);
        AABB hitMaxBox = new AABB(2147483646.5, 20.25, 20.25, 2147483647.5, 20.75, 20.75);

        BlockCollisions<BlockPos> maxIter = new BlockCollisions<>(maxSolidGetter, CollisionContext.empty(), hitMaxBox, false, (pos, shape) -> pos.immutable());
        List<BlockPos> maxHits = new ArrayList<>();
        while (maxIter.hasNext()) {
            maxHits.add(maxIter.next());
        }
        check(maxHits.equals(List.of(maxPos)), "BlockCollisions must NOT discard actual solid block at Integer.MAX_VALUE as padding! got=" + maxHits);
        check((boolean) hasCol.invoke(null, maxSolidGetter, CollisionContext.empty(), hitMaxBox, false),
                "hasBlockCollision must detect solid block at Integer.MAX_VALUE");

        // Swept collision into solid block at Integer.MAX_VALUE must stop at x=2147483647.0
        AABB beforeMax = new AABB(2147483646.25, 20.25, 20.25, 2147483646.75, 20.75, 20.75);
        Vec3 sweptIntoMax = BlockCollisions.collideBoundingBox(maxSolidGetter, null, CollisionContext.empty(), new Vec3(0.75, 0.0, 0.0), beforeMax, List.of(), false);
        check(Math.abs(sweptIntoMax.x - 0.25) < 1e-6, "collideBoundingBox must collide with solid block at Integer.MAX_VALUE, got dx=" + sweptIntoMax.x);

        // findSupportingBlock at Integer.MAX_VALUE
        ProbeEntity supportProbe = (ProbeEntity) UNSAFE.allocateInstance(ProbeEntity.class);
        Field posField = Entity.class.getDeclaredField("position");
        posField.setAccessible(true);
        posField.set(supportProbe, new Vec3(2147483647.25, 21.0, 20.5));
        Optional<BlockPos> sup = BlockCollisions.findSupportingBlock(
                maxSolidGetter, supportProbe,
                2147483646.75, 20.999, 20.25, 2147483647.5, 21.0, 20.75, null);
        check(sup.equals(Optional.of(maxPos)), "findSupportingBlock must find solid block at Integer.MAX_VALUE, got=" + sup);

        // Case C: Solid block AT Integer.MIN_VALUE MUST NOT be discarded as padding!
        BlockPos minPos = new BlockPos(Integer.MIN_VALUE, 0, 0);
        CollisionGetter minSolidGetter = singleBlockCollisionGetter(minPos, false);
        AABB hitMinBox = new AABB(-2147483648.0, 0.25, 0.25, -2147483647.2, 0.75, 0.75);
        BlockCollisions<BlockPos> minIter = new BlockCollisions<>(minSolidGetter, CollisionContext.empty(), hitMinBox, false, (pos, shape) -> pos.immutable());
        List<BlockPos> minHits = new ArrayList<>();
        while (minIter.hasNext()) {
            minHits.add(minIter.next());
        }
        check(minHits.equals(List.of(minPos)), "BlockCollisions must NOT discard actual solid block at Integer.MIN_VALUE as padding! got=" + minHits);
        check((boolean) hasCol.invoke(null, minSolidGetter, CollisionContext.empty(), hitMinBox, false),
                "hasBlockCollision must detect solid block at Integer.MIN_VALUE");

        // Case D: 3-axis product volume overflow (width=height=depth=2^32 -> product overflows long to 0 in old code!)
        BlockPos minCorner = new BlockPos(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE);
        CollisionGetter hugeGetter = singleBlockCollisionGetter(minCorner, false);
        AABB hugeBox = new AABB(-2147483648.0, -2147483648.0, -2147483648.0, 2147483647.5, 2147483647.5, 2147483647.5);
        BlockCollisions<BlockPos> hugeIter = new BlockCollisions<>(hugeGetter, CollisionContext.empty(), hugeBox, false, (pos, shape) -> pos.immutable());
        check(hugeIter.hasNext(), "BlockCollisions with 2^32^3 span must NOT overflow volume counter to 0!");
        check(hugeIter.next().equals(minCorner), "First hit of full-range BlockCollisions must be minCorner");

        // Case E: BlockGetter stationary traversal at Integer.MAX_VALUE (old int loop wrapped ++x to Integer.MIN_VALUE!)
        List<BlockPos> statVisited = new ArrayList<>();
        boolean statOk = BlockGetter.forEachBlockIntersectedBetween(
                2147483647.5, 0.5, 0.5,
                2147483647.5, 0.5, 0.5,
                2147483647.1, 0.1, 0.1,
                2147483647.9, 0.9, 0.9,
                (pos, iter) -> {
                    if (pos.getX() < 0 || statVisited.size() > 8) {
                        throw new AssertionError("BlockGetter stationary loop wrapped at Integer.MAX_VALUE: " + pos);
                    }
                    statVisited.add(pos.immutable());
                    return true;
                });
        check(statOk && statVisited.equals(List.of(new BlockPos(Integer.MAX_VALUE, 0, 0))),
                "BlockGetter stationary traversal at Integer.MAX_VALUE failed: " + statVisited);

        // Case F: BlockGetter MOVING traversal crossing into Integer.MAX_VALUE on X, Y, and Z
        // (old (double)(i + 1) wrapped Integer.MAX_VALUE + 1 to Integer.MIN_VALUE in AABB.clip!)
        int shift = Integer.MAX_VALUE - 1001; // maps cell 1000 -> MAX-1, cell 1001 -> MAX
        double[][] movingCases = {
            // {fromX, fromY, fromZ, toX, toY, toZ, minX, minY, minZ, maxX, maxY, maxZ, shiftX, shiftY, shiftZ}
            // X-axis into Integer.MAX_VALUE
            {999.25, 20.5, 20.5, 1001.75, 20.5, 20.5, 1001.5, 20.25, 20.25, 1001.875, 20.75, 20.75, 1, 0, 0},
            // Y-axis into Integer.MAX_VALUE
            {20.5, 999.25, 20.5, 20.5, 1001.75, 20.5, 20.25, 1001.5, 20.25, 20.75, 1001.875, 20.75, 0, 1, 0},
            // Z-axis into Integer.MAX_VALUE
            {20.5, 20.5, 999.25, 20.5, 20.5, 1001.75, 20.25, 20.25, 1001.5, 20.75, 20.75, 1001.875, 0, 0, 1},
            // 3D diagonal into (Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE)
            {1000.25, 1000.25, 1000.25, 1001.75, 1001.75, 1001.75, 1001.5, 1001.5, 1001.5, 1001.875, 1001.875, 1001.875, 1, 1, 1},
            // Orthogonal travel while holding one axis inside the Integer.MAX_VALUE cell (rotated X, Y, Z):
            // Under the old (double)(i + 1) bug, AABB.clip wrapped Integer.MAX_VALUE + 1 -> Integer.MIN_VALUE
            // and skipped intermediate cells 21 and 22, visiting only [20, 23] instead of [20, 21, 22, 23]!
            {1001.5, 20.5, 20.5, 1001.5, 23.5, 20.5, 1001.25, 23.25, 20.25, 1001.75, 23.75, 20.75, 1, 0, 0},
            {20.5, 1001.5, 20.5, 20.5, 1001.5, 23.5, 20.25, 1001.25, 23.25, 20.75, 1001.75, 23.75, 0, 1, 0},
            {20.5, 20.5, 1001.5, 23.5, 20.5, 1001.5, 23.25, 20.25, 1001.25, 23.75, 20.75, 1001.75, 0, 0, 1},
        };
        for (int c = 0; c < movingCases.length; ++c) {
            double[] mc = movingCases[c];
            int sx = (int) mc[12] * shift;
            int sy = (int) mc[13] * shift;
            int sz = (int) mc[14] * shift;
            List<String> control = new ArrayList<>();
            boolean okCtrl = BlockGetter.forEachBlockIntersectedBetween(
                    mc[0], mc[1], mc[2], mc[3], mc[4], mc[5],
                    mc[6], mc[7], mc[8], mc[9], mc[10], mc[11],
                    (pos, iter) -> {
                        control.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + iter);
                        return true;
                    });
            List<String> shifted = new ArrayList<>();
            List<Integer> orthoCoords = new ArrayList<>();
            int movingAxis = c - 4; // 0 -> Y (hold X), 1 -> Z (hold Y), 2 -> X (hold Z)
            boolean okShift = BlockGetter.forEachBlockIntersectedBetween(
                    mc[0] + sx, mc[1] + sy, mc[2] + sz, mc[3] + sx, mc[4] + sy, mc[5] + sz,
                    mc[6] + sx, mc[7] + sy, mc[8] + sz, mc[9] + sx, mc[10] + sy, mc[11] + sz,
                    (pos, iter) -> {
                        if (pos.getX() < 0 || pos.getY() < 0 || pos.getZ() < 0 || shifted.size() > 64) {
                            throw new AssertionError("BlockGetter moving loop wrapped near Integer.MAX_VALUE: " + pos);
                        }
                        int ux = pos.getX() - sx;
                        int uy = pos.getY() - sy;
                        int uz = pos.getZ() - sz;
                        shifted.add(ux + "," + uy + "," + uz + "@" + iter);
                        if (movingAxis == 0) {
                            orthoCoords.add(uy);
                        } else if (movingAxis == 1) {
                            orthoCoords.add(uz);
                        } else if (movingAxis == 2) {
                            orthoCoords.add(ux);
                        }
                        return true;
                    });
            check(okCtrl && okShift && control.equals(shifted),
                    "BlockGetter moving traversal near Integer.MAX_VALUE case=" + c + " mismatch! expected=" + control + " actual=" + shifted);
            if (movingAxis >= 0) {
                check(orthoCoords.equals(List.of(20, 21, 22, 23)),
                        "BlockGetter orthogonal moving traversal inside Integer.MAX_VALUE cell (case=" + c
                                + ") must visit all 4 cells [20, 21, 22, 23], got=" + orthoCoords);
            }
        }
    }

    // 3. VoxelShape phasing (multi-cell kind==2), NaN bounds, and differential exact-epsilon overlap parity
    private static void verifyVoxelShapeAuditFixes() {
        VoxelShape multiCellZ = Shapes.joinUnoptimized(
                Shapes.box(0.375, 0.0, 0.0, 0.625, 1.5, 0.5),
                Shapes.box(0.375, 0.0, 0.5, 0.625, 1.5, 1.0),
                BooleanOp.OR);
        VoxelShape multiCellY = Shapes.joinUnoptimized(
                Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0),
                Shapes.box(0.0, 0.5, 0.0, 1.0, 1.0, 1.0),
                BooleanOp.OR);
        double[] dst = new double[6];
        AABB overlapping = new AABB(0.2, 0.1, 0.2, 0.8, 0.9, 0.8);
        check(multiCellZ.extractMovedSingleBox(0, 0, 0, overlapping, dst, 0) == 0,
                "Multi-cell Z kind==2 shape must NOT extract as single box");
        check(multiCellY.extractMovedSingleBox(0, 0, 0, overlapping, dst, 0) == 0,
                "Multi-cell Y kind==2 shape must NOT extract as single box");

        VoxelShape slab = Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0);
        check(slab.extractMovedSingleBox(5.0, 10.0, 15.0, new AABB(5.2, 10.1, 15.2, 5.8, 10.4, 15.8), dst, 0) == 1,
                "Single-cell slab should still use single-box fast path");
        check(dst[0] == 5.0 && dst[1] == 10.0 && dst[2] == 15.0 && dst[3] == 6.0 && dst[4] == 10.5 && dst[5] == 16.0,
                "Extracted slab bounds mismatch");

        // NaN bounds must never return false positive
        for (AABB nanBox : new AABB[]{
                new AABB(Double.NaN, 0.0, 0.0, 1.0, 1.0, 1.0),
                new AABB(0.0, Double.NaN, 0.0, 1.0, 1.0, 1.0),
                new AABB(0.0, 0.0, Double.NaN, 1.0, 1.0, 1.0)}) {
            check(Shapes.block().testMovedIntersectsAABB(0, 0, 0, nanBox) < 0, "NaN testMovedIntersectsAABB must return < 0");
            check(slab.extractMovedSingleBox(0, 0, 0, nanBox, dst, 0) < 0, "NaN extractMovedSingleBox must return < 0");
            check(!Shapes.joinIsNotEmpty(Shapes.block(), Shapes.create(nanBox), BooleanOp.AND), "NaN joinIsNotEmpty must be false");
        }
        check(slab.testMovedIntersectsAABB(Double.NaN, 0, 0, overlapping) <= 0, "NaN offset testMovedIntersectsAABB must be <= 0");
        check(slab.extractMovedSingleBox(Double.NaN, 0, 0, overlapping, dst, 0) <= 0, "NaN offset extractMovedSingleBox must be <= 0");
        check(!Shapes.block().containsMoved(0, 0, 0, Double.NaN, 0.5, 0.5), "NaN containsMoved must be false");

        // Differential parity matrix against Shapes.joinUnoptimized(a, b, BooleanOp.AND).isEmpty()!
        // Critically includes thin-within-enclosing exact-epsilon box: [0, 1e-7] inside [-1, 1].
        VoxelShape thin = Shapes.box(0.0, 0.0, 0.0, 1.0E-7D, 1.0, 1.0);
        VoxelShape thinCopy = Shapes.box(0.0, 0.0, 0.0, 1.0E-7D, 1.0, 1.0);
        VoxelShape enclosing = Shapes.box(-1.0, 0.0, 0.0, 1.0, 1.0, 1.0);
        VoxelShape thin2e7 = Shapes.box(0.0, 0.0, 0.0, 2.0E-7D, 1.0, 1.0);
        VoxelShape multiWithThin = Shapes.joinUnoptimized(
                Shapes.box(0.0, 0.0, 0.0, 1.0E-7D, 0.5, 1.0),
                Shapes.box(5.0, 0.0, 0.0, 6.0, 1.0, 1.0),
                BooleanOp.OR);
        VoxelShape[] pairsA = {
            thin, enclosing, thin, thin, multiWithThin, enclosing,
            Shapes.box(0, 0, 0, 1, 1, 1),
            Shapes.box(0, 0, 0, 1.0 + 0.5E-7D, 1, 1),
            Shapes.box(0, 0, 0, 1.0 + 1.0E-7D, 1, 1),
            Shapes.box(0, 0, 0, 1.0 + 2.0E-7D, 1, 1),
        };
        VoxelShape[] pairsB = {
            enclosing, thin, thinCopy, thin2e7, enclosing, multiWithThin,
            Shapes.box(1, 0, 0, 2, 1, 1),
            Shapes.box(1, 0, 0, 2, 1, 1),
            Shapes.box(1, 0, 0, 2, 1, 1),
            Shapes.box(1, 0, 0, 2, 1, 1),
        };
        for (int i = 0; i < pairsA.length; ++i) {
            boolean vanillaNonEmpty = !Shapes.joinUnoptimized(pairsA[i], pairsB[i], BooleanOp.AND).isEmpty();
            boolean fastNonEmpty = Shapes.joinIsNotEmpty(pairsA[i], pairsB[i], BooleanOp.AND);
            check(fastNonEmpty == vanillaNonEmpty,
                    "joinIsNotEmpty mismatch at pair " + i + ": fast=" + fastNonEmpty + " vanilla=" + vanillaNonEmpty);
        }
        // Explicitly verify thin-within-enclosing collapses to empty in vanilla IndirectMerger AND in joinIsNotEmpty / testMovedIntersectsAABB!
        check(!Shapes.joinIsNotEmpty(thin, enclosing, BooleanOp.AND),
                "Thin [0,1e-7] inside enclosing [-1,1] must match vanilla joinUnoptimized (false)");
        check(thin.testMovedIntersectsAABB(0, 0, 0, new AABB(-1, 0, 0, 1, 1, 1)) <= 0,
                "testMovedIntersectsAABB on [0,1e-7] inside [-1,1] must NOT return 1 (must defer to exact merger)");
        check(enclosing.testMovedIntersectsAABB(0, 0, 0, new AABB(0, 0, 0, 1.0E-7D, 1, 1)) <= 0,
                "testMovedIntersectsAABB on [-1,1] vs [0,1e-7] must NOT return 1");
        check(thin.extractMovedSingleBox(0, 0, 0, new AABB(-1, 0, 0, 1, 1, 1), dst, 0) <= 0,
                "extractMovedSingleBox on [0,1e-7] inside [-1,1] must NOT return 1");
    }

    // 4. Entity applyEffectsFromBlocks (xOld/yOld/zOld across X, Y, Z with isAffectedByBlocks()==true)
    //    & entity-side zero-size deflated bounds normalization
    private static void verifyBlockGetterAndEntityInsideBlocks() throws Exception {
        double eps = (double) (-1.0E-5F);
        double rawMinX = 10.0 - eps, rawMaxX = 10.0 + eps;
        double rawMinY = 64.0 - eps, rawMaxY = 64.0 + eps;
        double rawMinZ = 10.0 - eps, rawMaxZ = 10.0 + eps;
        check(rawMinX > rawMaxX, "Precondition: raw deflated bounds are inverted");

        AABB normalizedBox = new AABB(rawMinX, rawMinY, rawMinZ, rawMaxX, rawMaxY, rawMaxZ);
        Vec3 from = new Vec3(8.0, 64.0, 10.0);
        Vec3 to = new Vec3(10.0, 64.0, 10.0);

        List<String> expected = new ArrayList<>();
        BlockGetter.forEachBlockIntersectedBetween(from, to, normalizedBox, (pos, iter) -> {
            expected.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + iter);
            return true;
        });

        List<String> actual = new ArrayList<>();
        BlockGetter.forEachBlockIntersectedBetween(
                from.x, from.y, from.z, to.x, to.y, to.z,
                rawMinX, rawMinY, rawMinZ, rawMaxX, rawMaxY, rawMaxZ,
                (pos, iter) -> {
                    actual.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + iter);
                    return true;
                });
        check(expected.equals(actual), "Inverted deflated bounds DDA mismatch: expected=" + expected + " actual=" + actual);

        // Set up a real LevelChunk-backed ServerLevel with non-air COBWEB blocks along X, Y, Z
        // so Entity.checkInsideBlocks actually walks blocks with isAffectedByBlocks() == true!
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        LevelChunkSection[] sections = new LevelChunkSection[24];
        for (int s = 0; s < sections.length; ++s) {
            sections[s] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy), null);
        }
        LevelChunk fakeChunk = (LevelChunk) UNSAFE.allocateInstance(LevelChunk.class);
        Field sectionsF = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("sections");
        sectionsF.setAccessible(true);
        sectionsF.set(fakeChunk, sections);
        Field heightAccF = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("levelHeightAccessor");
        heightAccF.setAccessible(true);

        ServerLevel walkLevel = newStubLevel();
        stub(walkLevel).fixedChunk = fakeChunk;
        heightAccF.set(fakeChunk, walkLevel);

        // Place unique COBWEB blocks along X=(3,64,5), Y=(5,66,5), Z=(5,68,7), and zero-size target (9,64,10)
        // COBWEB has entityInside & full block shape!
        int secY64 = fakeChunk.getSectionIndex(64);
        BlockState cobweb = Blocks.COBWEB.defaultBlockState();
        sections[secY64].setBlockState(3, 64 & 15, 5, cobweb, false);
        sections[secY64].setBlockState(5, 66 & 15, 5, cobweb, false);
        sections[secY64].setBlockState(5, 68 & 15, 7, cobweb, false);
        sections[secY64].setBlockState(9, 64 & 15, 10, cobweb, false);
        stub(walkLevel).blocks.put(new BlockPos(3, 64, 5), cobweb);
        stub(walkLevel).blocks.put(new BlockPos(5, 66, 5), cobweb);
        stub(walkLevel).blocks.put(new BlockPos(5, 68, 7), cobweb);
        stub(walkLevel).blocks.put(new BlockPos(9, 64, 10), cobweb);

        // Entity subclass that tracks every block where entityInside / onInsideBlock triggered via makeStuckInBlock!
        ProbeEntity probe = (ProbeEntity) UNSAFE.allocateInstance(ProbeEntity.class);
        Field supPosF = Entity.class.getDeclaredField("mainSupportingBlockPos");
        supPosF.setAccessible(true);
        supPosF.set(probe, Optional.empty());
        Field fluidIntF = Entity.class.getDeclaredField("fluidInteraction");
        fluidIntF.setAccessible(true);
        try {
            fluidIntF.set(probe, net.minecraft.world.entity.EntityFluidInteraction.class.getDeclaredConstructor().newInstance());
        } catch (NoSuchMethodException ignored) {
            fluidIntF.set(probe, net.minecraft.world.entity.EntityFluidInteraction.class.getDeclaredConstructor(java.util.Set.class).newInstance(java.util.Set.of()));
        }
        Field movThisTick = Entity.class.getDeclaredField("movementThisTick");
        movThisTick.setAccessible(true);
        movThisTick.set(probe, new java.util.ArrayDeque<>());
        List<Object> finalMovList = new ArrayList<>();
        Field finalMov = Entity.class.getDeclaredField("finalMovementsThisTick");
        finalMov.setAccessible(true);
        finalMov.set(probe, finalMovList);
        Field visitedBlocksF = Entity.class.getDeclaredField("visitedBlocks");
        visitedBlocksF.setAccessible(true);
        visitedBlocksF.set(probe, new it.unimi.dsi.fastutil.longs.LongOpenHashSet());
        Field insideCollector = Entity.class.getDeclaredField("insideEffectCollector");
        insideCollector.setAccessible(true);
        insideCollector.set(probe, new net.minecraft.world.entity.InsideBlockEffectApplier.StepBasedCollector());
        Field levelF = Entity.class.getDeclaredField("level");
        levelF.setAccessible(true);
        levelF.set(probe, walkLevel);
        Field probeTypeF = Entity.class.getDeclaredField("type");
        probeTypeF.setAccessible(true);
        probeTypeF.set(probe, entityTypeCompat("COW"));
        Field dimsF = Entity.class.getDeclaredField("dimensions");
        dimsF.setAccessible(true);
        dimsF.set(probe, EntityDimensions.fixed(0.6F, 1.8F));
        Field posField = Entity.class.getDeclaredField("position");
        posField.setAccessible(true);
        Field stuckF = Entity.class.getDeclaredField("stuckSpeedMultiplier");
        stuckF.setAccessible(true);

        // Sweep across X, Y, and Z after absSnapTo() (xo/yo/zo == pos, xOld/yOld/zOld != pos!)
        double[][] moves = {
            {1.5, 64.0, 5.5, 5.5, 64.0, 5.5}, // crosses X=(3,64,5)
            {5.5, 64.0, 5.5, 5.5, 68.0, 5.5}, // crosses Y=(5,66,5)
            {5.5, 68.0, 5.5, 5.5, 68.0, 9.5}, // crosses Z=(5,68,7)
        };
        for (int idx = 0; idx < moves.length; ++idx) {
            double[] m = moves[idx];
            finalMovList.clear();
            stuckF.set(probe, Vec3.ZERO);
            posField.set(probe, new Vec3(m[3], m[4], m[5]));
            probe.xo = m[3]; probe.yo = m[4]; probe.zo = m[5]; // absSnapTo() synced xo/yo/zo!
            probe.xOld = m[0]; probe.yOld = m[1]; probe.zOld = m[2]; // previous pos!
            probe.runApply();
            Vec3 stuck = (Vec3) stuckF.get(probe);
            check(!stuck.equals(Vec3.ZERO),
                    "applyEffectsFromBlocks() axis=" + idx + " must sweep from xOld/yOld/zOld and hit COBWEB even when xo/yo/zo==pos!");
        }

        // Entity-side zero-size AABB deflation through Entity.applyEffectsFromBlocks (dimensions = 0x0!)
        dimsF.set(probe, EntityDimensions.fixed(0.0F, 0.0F));
        finalMovList.clear();
        stuckF.set(probe, Vec3.ZERO);
        posField.set(probe, new Vec3(10.5, 64.5, 10.5));
        probe.xo = 10.5; probe.yo = 64.5; probe.zo = 10.5;
        probe.xOld = 8.5; probe.yOld = 64.5; probe.zOld = 10.5;
        probe.runApply();
        Vec3 stuckZero = (Vec3) stuckF.get(probe);
        check(!stuckZero.equals(Vec3.ZERO),
                "Zero-size entity (0x0) applyEffectsFromBlocks must normalize deflated bounds and hit COBWEB at (9,64,10)!");
    }

    // 5. CraftPersistentDataContainer.copyTo() into DirtyCraftPersistentDataContainer
    private static void verifyPersistentDataContainerCopyTo() {
        CraftPersistentDataTypeRegistry reg = new CraftPersistentDataTypeRegistry();
        CraftPersistentDataContainer src = new CraftPersistentDataContainer(reg);
        NamespacedKey k1 = NamespacedKey.fromString("pillow:key1");
        NamespacedKey k2 = NamespacedKey.fromString("pillow:key2");
        src.set(k1, PersistentDataType.STRING, "hello");
        src.set(k2, PersistentDataType.INTEGER, 42);

        DirtyCraftPersistentDataContainer dstReplace = new DirtyCraftPersistentDataContainer(reg);
        check(!dstReplace.dirty(), "Fresh DirtyPDC must not be dirty");
        src.copyTo(dstReplace, true);
        check(dstReplace.dirty(), "copyTo(replace=true) must mark DirtyPDC dirty");
        check("hello".equals(dstReplace.get(k1, PersistentDataType.STRING)), "copyTo(replace=true) copied k1");
        check(Integer.valueOf(42).equals(dstReplace.get(k2, PersistentDataType.INTEGER)), "copyTo(replace=true) copied k2");

        DirtyCraftPersistentDataContainer dstNoReplace = new DirtyCraftPersistentDataContainer(reg);
        dstNoReplace.set(k1, PersistentDataType.STRING, "existing");
        dstNoReplace.dirty(false);
        src.copyTo(dstNoReplace, false);
        check(dstNoReplace.dirty(), "copyTo(replace=false) copying missing k2 must mark DirtyPDC dirty");
        check("existing".equals(dstNoReplace.get(k1, PersistentDataType.STRING)), "copyTo(replace=false) must preserve existing k1");
        check(Integer.valueOf(42).equals(dstNoReplace.get(k2, PersistentDataType.INTEGER)), "copyTo(replace=false) must copy missing k2");

        dstNoReplace.dirty(false);
        src.copyTo(dstNoReplace, false);
        check(!dstNoReplace.dirty(), "copyTo(replace=false) with no new keys must not mark DirtyPDC dirty");
    }

    // 6. Hopper rollback (plugin-replaced diamond), modified amount debit, comparator-registered listener,
    //    hopperCanLoadChunks=false, stack-limited remainder, and HopperBatch positive/negative merge & release
    private static void verifyHopperLimitsAndEvents() throws Exception {
        // 6.0 Stack-limited container (maxStackSize = 1, 2 slots)
        SimpleContainer limited = new SimpleContainer(2) {
            @Override public int getMaxStackSize() { return 1; }
        };
        ItemStack remainder = HopperBlockEntity.addItem(null, limited, new ItemStack(Items.STONE, 5), null);
        check(limited.getItem(0).getCount() == 1 && limited.getItem(1).getCount() == 1,
                "Slots must respect container maxStackSize=1");
        check(!remainder.isEmpty() && remainder.getCount() == 3, "Remainder of 3 must be returned, got " + remainder.getCount());
        ItemStack remainder2 = HopperBlockEntity.addItem(null, limited, new ItemStack(Items.STONE, 3), null);
        check(limited.getItem(0).getCount() == 1 && limited.getItem(1).getCount() == 1 && remainder2.getCount() == 3,
                "Full stack-limited container must not overfill on merge");

        // Prepare stub Level with SpigotWorldConfig for real ejectItems / tryTakeInItemFromSlot calls
        ServerLevel level = newStubLevel();

        Method tryTake = HopperBlockEntity.class.getDeclaredMethod(
                "tryTakeInItemFromSlot",
                net.minecraft.world.level.block.entity.Hopper.class,
                Container.class, int.class, Direction.class, Level.class);
        tryTake.setAccessible(true);

        // Helper to make a HopperBlockEntity whose getOwner() returns a CraftInventory without needing a full world
        class TestHopper extends HopperBlockEntity {
            TestHopper(BlockPos pos) {
                super(pos, Blocks.HOPPER.defaultBlockState());
                this.setLevel(level);
            }
            @Override public InventoryHolder getOwner() {
                return () -> new CraftInventory(this);
            }
        }
        class TestSimpleContainer extends SimpleContainer {
            TestSimpleContainer(int size) { super(size); }
            @Override public InventoryHolder getOwner() {
                return () -> new CraftInventory(this);
            }
        }

        // 6a (PULL): Source has 8 stone; hopper extracts 1 leaving 7; InventoryMoveItemEvent listener replaces
        // remaining source slot 0 with 1 DIAMOND; destination hopper is FULL -> rejects transfer!
        // Source slot 0 MUST keep the DIAMOND (must NOT be overwritten with 8 stone!).
        HandlerList.unregisterAll();
        try {
            TestSimpleContainer srcPull = new TestSimpleContainer(1);
            srcPull.setItem(0, new ItemStack(Items.STONE, 8));
            TestHopper dstFullHopper = new TestHopper(new BlockPos(0, 64, 0));
            for (int s = 0; s < 5; ++s) {
                dstFullHopper.setItem(s, new ItemStack(Items.DIRT, 64));
            }
            registerListener(InventoryMoveItemEvent.class, e -> {
                srcPull.setItem(0, new ItemStack(Items.DIAMOND, 1));
            });
            boolean pulled = (boolean) tryTake.invoke(null, dstFullHopper, srcPull, 0, Direction.DOWN, level);
            check(!pulled, "Pull into full hopper must return false");
            check(srcPull.getItem(0).is(Items.DIAMOND) && srcPull.getItem(0).getCount() == 1,
                    "Hopper pull rollback MUST NOT overwrite plugin-replaced diamond! got=" + srcPull.getItem(0));

            // Also test full extraction (count==1 -> emptied -> listener inserts diamond -> rejected):
            srcPull.setItem(0, new ItemStack(Items.STONE, 1));
            boolean pulledFull = (boolean) tryTake.invoke(null, dstFullHopper, srcPull, 0, Direction.DOWN, level);
            check(!pulledFull, "Full-extract pull into full hopper must return false");
            check(srcPull.getItem(0).is(Items.DIAMOND) && srcPull.getItem(0).getCount() == 1,
                    "Hopper full-extract pull rollback MUST NOT overwrite plugin-replaced diamond! got=" + srcPull.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // 6a (PUSH): ejectItems with source hopper holding 8 stone; listener replaces slot 0 with DIAMOND;
        // destination chest is full -> rejects transfer! Source slot 0 MUST keep DIAMOND!
        try {
            TestHopper srcPush = new TestHopper(new BlockPos(0, 65, 0));
            srcPush.setItem(0, new ItemStack(Items.STONE, 8));
            ChestBlockEntity dstChest = new ChestBlockEntity(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState()) {
                @Override public InventoryHolder getOwner() { return () -> new CraftInventory(this); }
            };
            dstChest.setLevel(level);
            // Make chest accept nothing (fill all slots with 64 dirt except slot 0 has 1 dirt & maxStackSize=1?
            // Wait: isFullContainer checks count < item.getMaxStackSize(), so put 63 dirt + 1 non-stackable or use custom container!)
            // Use a 1-slot container with 1 stone where canPlaceItem returns false (so isFullContainer==false, addItem rejects all!)
            SimpleContainer rejectingDst = new SimpleContainer(1) {
                @Override public boolean canPlaceItem(int slot, ItemStack stack) { return false; }
                @Override public InventoryHolder getOwner() { return () -> new CraftInventory(this); }
            };
            // Hook getAttachedContainer via StubServerLevel: actually ejectItems calls getAttachedContainer -> getContainerAt -> getBlockEntity
            ServerLevel pushLevel = newStubLevel();
            stub(pushLevel).beLookup = pos -> pos.equals(new BlockPos(0, 64, 0)) ? dstChest : null;
            stub(pushLevel).blocks.put(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState());
            // Put 1 item in slot 0 of dstChest and override maxStackSize=1 so isFullContainer() is false (1 < 64)
            // yet addItem() rejects ALL stone!
            dstChest.setMaxStackSize(1);
            for (int s = 0; s < 27; ++s) {
                dstChest.setItem(s, new ItemStack(Items.DIRT, 1));
            }
            dstChest.setLevel(pushLevel);
            srcPush.setLevel(pushLevel);

            registerListener(InventoryMoveItemEvent.class, e -> {
                srcPush.setItem(0, new ItemStack(Items.DIAMOND, 1));
            });
            Method ejectItems = HopperBlockEntity.class.getDeclaredMethod("ejectItems", Level.class, BlockPos.class, HopperBlockEntity.class);
            ejectItems.setAccessible(true);
            boolean pushed = (boolean) ejectItems.invoke(null, pushLevel, new BlockPos(0, 65, 0), srcPush);
            check(!pushed, "Push into maxStackSize=1 full chest must return false");
            check(srcPush.getItem(0).is(Items.DIAMOND) && srcPush.getItem(0).getCount() == 1,
                    "Hopper push rollback MUST NOT overwrite plugin-replaced diamond! got=" + srcPush.getItem(0));
            // Also test push full-extraction (count==1 -> emptied -> listener puts diamond -> rejected)
            srcPush.setItem(0, new ItemStack(Items.STONE, 1));
            boolean pushedFull = (boolean) ejectItems.invoke(null, pushLevel, new BlockPos(0, 65, 0), srcPush);
            check(!pushedFull && srcPush.getItem(0).is(Items.DIAMOND) && srcPush.getItem(0).getCount() == 1,
                    "Hopper push full-extract rollback MUST NOT overwrite plugin-replaced diamond! got=" + srcPush.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // 6a-2: Comparator callback during ChestBlockEntity.removeItem() replacing remaining 7 stone with 1 diamond
        // (or 1 stone) followed by destination rejection MUST NOT duplicate or grow the replacement!
        try {
            check(InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length == 0, "Must start with 0 listeners");
            ServerLevel dupeLevel = newStubLevel();
            ChestBlockEntity srcChest = new ChestBlockEntity(new BlockPos(0, 65, 0), Blocks.CHEST.defaultBlockState());
            srcChest.setLevel(dupeLevel);
            // Populate chest BEFORE installing comparator hook!
            srcChest.setItem(0, new ItemStack(Items.STONE, 8));

            AtomicBoolean replacedDuringRemove = new AtomicBoolean(false);
            stub(dupeLevel).onComparatorUpdate = () -> {
                if (replacedDuringRemove.compareAndSet(false, true)) {
                    srcChest.setItem(0, new ItemStack(Items.DIAMOND, 1));
                }
            };
            TestHopper fullDstHopper = new TestHopper(new BlockPos(0, 64, 0));
            fullDstHopper.setLevel(dupeLevel);
            for (int s = 0; s < 5; ++s) {
                fullDstHopper.setItem(s, new ItemStack(Items.DIRT, 64));
            }
            check(InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length == 0,
                    "Must have 0 InventoryMoveItemEvent listeners right before comparator-dupe tryTake");
            boolean resDupe = (boolean) tryTake.invoke(null, fullDstHopper, srcChest, 0, Direction.DOWN, dupeLevel);
            check(!resDupe, "Pull into full hopper must fail");
            check(replacedDuringRemove.get(), "Comparator callback during removeItem() must have fired");
            check(srcChest.getItem(0).is(Items.DIAMOND) && srcChest.getItem(0).getCount() == 1,
                    "Rollback after comparator replacement MUST NOT duplicate diamond to count 2! got=" + srcChest.getItem(0));

            // Same-item count change during removeItem() (7 remaining stone replaced with 1 stone -> must stay 1, NOT 2)
            stub(dupeLevel).onComparatorUpdate = null;
            srcChest.setItem(0, new ItemStack(Items.STONE, 8));
            AtomicBoolean shrunkDuringRemove = new AtomicBoolean(false);
            stub(dupeLevel).onComparatorUpdate = () -> {
                if (shrunkDuringRemove.compareAndSet(false, true)) {
                    srcChest.setItem(0, new ItemStack(Items.STONE, 1));
                }
            };
            boolean resCountChange = (boolean) tryTake.invoke(null, fullDstHopper, srcChest, 0, Direction.DOWN, dupeLevel);
            check(!resCountChange && shrunkDuringRemove.get(), "Same-item comparator replacement must fire");
            check(srcChest.getItem(0).is(Items.STONE) && srcChest.getItem(0).getCount() == 1,
                    "Rollback after comparator count change must keep count 1 (not grow to 2), got=" + srcChest.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // 6a-3: Cancelled InventoryMoveItemEvent after listener replaces source slot -> MUST NOT overwrite replacement!
        try {
            TestSimpleContainer cancelSrcPull = new TestSimpleContainer(1);
            TestHopper cancelDstHopper = new TestHopper(new BlockPos(0, 64, 0));
            registerListener(InventoryMoveItemEvent.class, e -> {
                cancelSrcPull.setItem(0, new ItemStack(Items.DIAMOND, 1));
                e.setCancelled(true);
            });
            // Pull partial extraction (count=8 -> remaining 7 -> replaced with diamond -> cancelled)
            cancelSrcPull.setItem(0, new ItemStack(Items.STONE, 8));
            boolean pullCancelPartial = (boolean) tryTake.invoke(null, cancelDstHopper, cancelSrcPull, 0, Direction.DOWN, level);
            check(!pullCancelPartial && cancelSrcPull.getItem(0).is(Items.DIAMOND) && cancelSrcPull.getItem(0).getCount() == 1,
                    "Cancelled pull (partial) MUST NOT overwrite plugin-replaced diamond! got=" + cancelSrcPull.getItem(0));
            // Pull full extraction (count=1 -> emptied -> replaced with diamond -> cancelled)
            cancelSrcPull.setItem(0, new ItemStack(Items.STONE, 1));
            boolean pullCancelFull = (boolean) tryTake.invoke(null, cancelDstHopper, cancelSrcPull, 0, Direction.DOWN, level);
            check(!pullCancelFull && cancelSrcPull.getItem(0).is(Items.DIAMOND) && cancelSrcPull.getItem(0).getCount() == 1,
                    "Cancelled pull (full) MUST NOT overwrite plugin-replaced diamond! got=" + cancelSrcPull.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }
        try {
            ServerLevel cancelPushLevel = newStubLevel();
            TestHopper cancelSrcPush = new TestHopper(new BlockPos(0, 65, 0));
            cancelSrcPush.setLevel(cancelPushLevel);
            ChestBlockEntity cancelDstChest = new ChestBlockEntity(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState()) {
                @Override public InventoryHolder getOwner() { return () -> new CraftInventory(this); }
            };
            cancelDstChest.setLevel(cancelPushLevel);
            stub(cancelPushLevel).beLookup = pos -> pos.equals(new BlockPos(0, 64, 0)) ? cancelDstChest : null;
            stub(cancelPushLevel).blocks.put(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState());
            registerListener(InventoryMoveItemEvent.class, e -> {
                cancelSrcPush.setItem(0, new ItemStack(Items.DIAMOND, 1));
                e.setCancelled(true);
            });
            Method ejectItems = HopperBlockEntity.class.getDeclaredMethod("ejectItems", Level.class, BlockPos.class, HopperBlockEntity.class);
            ejectItems.setAccessible(true);
            // Push partial extraction (count=8)
            cancelSrcPush.setItem(0, new ItemStack(Items.STONE, 8));
            boolean pushCancelPartial = (boolean) ejectItems.invoke(null, cancelPushLevel, new BlockPos(0, 65, 0), cancelSrcPush);
            check(!pushCancelPartial && cancelSrcPush.getItem(0).is(Items.DIAMOND) && cancelSrcPush.getItem(0).getCount() == 1,
                    "Cancelled push (partial) MUST NOT overwrite plugin-replaced diamond! got=" + cancelSrcPush.getItem(0));
            // Push full extraction (count=1)
            cancelSrcPush.setItem(0, new ItemStack(Items.STONE, 1));
            boolean pushCancelFull = (boolean) ejectItems.invoke(null, cancelPushLevel, new BlockPos(0, 65, 0), cancelSrcPush);
            check(!pushCancelFull && cancelSrcPush.getItem(0).is(Items.DIAMOND) && cancelSrcPush.getItem(0).getCount() == 1,
                    "Cancelled push (full) MUST NOT overwrite plugin-replaced diamond! got=" + cancelSrcPush.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // 6a-4: Same-type, same-count replacement (new ItemStack(STONE, 7) replacing remaining 7 stone)
        // is what inventory.setContents(inventory.getContents()) does, so the extracted item MUST be returned (count 8)
        // after both failed insertion and a cancelled InventoryMoveItemEvent (pull & push, plus comparator callbacks).
        try {
            // Pull failed insertion with listener replacing remaining 7 stone with a new ItemStack(STONE, 7)
            TestSimpleContainer sameSrcPull = new TestSimpleContainer(1);
            TestHopper sameFullDst = new TestHopper(new BlockPos(0, 64, 0));
            for (int s = 0; s < 5; ++s) {
                sameFullDst.setItem(s, new ItemStack(Items.DIRT, 64));
            }
            AtomicReference<ItemStack> pullFailedReplacement = new AtomicReference<>();
            registerListener(InventoryMoveItemEvent.class, e -> {
                ItemStack rep = new ItemStack(Items.STONE, 7);
                pullFailedReplacement.set(rep);
                sameSrcPull.setItem(0, rep);
            });
            sameSrcPull.setItem(0, new ItemStack(Items.STONE, 8));
            boolean pullSameFailed = (boolean) tryTake.invoke(null, sameFullDst, sameSrcPull, 0, Direction.DOWN, level);
            check(!pullSameFailed, "Pull into full hopper with same-type/count replacement must fail");
            check(sameSrcPull.getItem(0) == pullFailedReplacement.get() && sameSrcPull.getItem(0).getCount() == 8,
                    "Pull failed-insertion rollback lost an item after an equal replacement! got=" + sameSrcPull.getItem(0));
            HandlerList.unregisterAll();

            // Pull cancelled InventoryMoveItemEvent with listener replacing remaining 7 stone with new ItemStack(STONE, 7)
            TestHopper sameEmptyDst = new TestHopper(new BlockPos(0, 64, 0));
            AtomicReference<ItemStack> pullCancelReplacement = new AtomicReference<>();
            registerListener(InventoryMoveItemEvent.class, e -> {
                ItemStack rep = new ItemStack(Items.STONE, 7);
                pullCancelReplacement.set(rep);
                sameSrcPull.setItem(0, rep);
                e.setCancelled(true);
            });
            sameSrcPull.setItem(0, new ItemStack(Items.STONE, 8));
            boolean pullSameCancelled = (boolean) tryTake.invoke(null, sameEmptyDst, sameSrcPull, 0, Direction.DOWN, level);
            check(!pullSameCancelled, "Cancelled pull with same-type/count replacement must return false");
            check(sameSrcPull.getItem(0) == pullCancelReplacement.get() && sameSrcPull.getItem(0).getCount() == 8,
                    "Pull cancelled-event rollback lost an item after an equal replacement! got=" + sameSrcPull.getItem(0));
            HandlerList.unregisterAll();

            // Comparator callback during ChestBlockEntity.removeItem() (0 listeners) replacing remaining 7 stone with new ItemStack(STONE, 7)
            ServerLevel sameCompLevel = newStubLevel();
            ChestBlockEntity sameCompChest = new ChestBlockEntity(new BlockPos(0, 65, 0), Blocks.CHEST.defaultBlockState());
            sameCompChest.setLevel(sameCompLevel);
            sameCompChest.setItem(0, new ItemStack(Items.STONE, 8));
            AtomicReference<ItemStack> compReplacement = new AtomicReference<>();
            stub(sameCompLevel).onComparatorUpdate = () -> {
                if (compReplacement.get() == null) {
                    ItemStack rep = new ItemStack(Items.STONE, 7);
                    compReplacement.set(rep);
                    sameCompChest.setItem(0, rep);
                }
            };
            TestHopper sameCompFullDst = new TestHopper(new BlockPos(0, 64, 0));
            sameCompFullDst.setLevel(sameCompLevel);
            for (int s = 0; s < 5; ++s) {
                sameCompFullDst.setItem(s, new ItemStack(Items.DIRT, 64));
            }
            boolean compSameFailed = (boolean) tryTake.invoke(null, sameCompFullDst, sameCompChest, 0, Direction.DOWN, sameCompLevel);
            check(!compSameFailed && compReplacement.get() != null, "Comparator same-type/count replacement test must run");
            check(sameCompChest.getItem(0) == compReplacement.get() && sameCompChest.getItem(0).getCount() == 8,
                    "Comparator replacement rollback lost an item after an equal replacement! got=" + sameCompChest.getItem(0));

            // Push failed insertion & cancelled event with listener replacing remaining 7 stone with new ItemStack(STONE, 7)
            ServerLevel samePushLevel = newStubLevel();
            TestHopper sameSrcPush = new TestHopper(new BlockPos(0, 65, 0));
            sameSrcPush.setLevel(samePushLevel);
            ChestBlockEntity sameDstChest = new ChestBlockEntity(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState()) {
                @Override public InventoryHolder getOwner() { return () -> new CraftInventory(this); }
            };
            sameDstChest.setLevel(samePushLevel);
            sameDstChest.setMaxStackSize(1);
            for (int s = 0; s < 27; ++s) {
                sameDstChest.setItem(s, new ItemStack(Items.DIRT, 1));
            }
            stub(samePushLevel).beLookup = pos -> pos.equals(new BlockPos(0, 64, 0)) ? sameDstChest : null;
            stub(samePushLevel).blocks.put(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState());
            Method ejectItems = HopperBlockEntity.class.getDeclaredMethod("ejectItems", Level.class, BlockPos.class, HopperBlockEntity.class);
            ejectItems.setAccessible(true);

            AtomicReference<ItemStack> pushFailedReplacement = new AtomicReference<>();
            registerListener(InventoryMoveItemEvent.class, e -> {
                ItemStack rep = new ItemStack(Items.STONE, 7);
                pushFailedReplacement.set(rep);
                sameSrcPush.setItem(0, rep);
            });
            sameSrcPush.setItem(0, new ItemStack(Items.STONE, 8));
            boolean pushSameFailed = (boolean) ejectItems.invoke(null, samePushLevel, new BlockPos(0, 65, 0), sameSrcPush);
            check(!pushSameFailed, "Push failed insertion with same-type/count replacement must fail");
            check(sameSrcPush.getItem(0) == pushFailedReplacement.get() && sameSrcPush.getItem(0).getCount() == 8,
                    "Push failed-insertion rollback lost an item after an equal replacement! got=" + sameSrcPush.getItem(0));
            HandlerList.unregisterAll();

            AtomicReference<ItemStack> pushCancelReplacement = new AtomicReference<>();
            registerListener(InventoryMoveItemEvent.class, e -> {
                ItemStack rep = new ItemStack(Items.STONE, 7);
                pushCancelReplacement.set(rep);
                sameSrcPush.setItem(0, rep);
                e.setCancelled(true);
            });
            sameSrcPush.setItem(0, new ItemStack(Items.STONE, 8));
            boolean pushSameCancelled = (boolean) ejectItems.invoke(null, samePushLevel, new BlockPos(0, 65, 0), sameSrcPush);
            check(!pushSameCancelled, "Cancelled push with same-type/count replacement must return false");
            check(sameSrcPush.getItem(0) == pushCancelReplacement.get() && sameSrcPush.getItem(0).getCount() == 8,
                    "Push cancelled-event rollback lost an item after an equal replacement! got=" + sameSrcPush.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // 6a-5: Partial cancellation/rollback MUST call source.setChanged() so comparators/observers see the restored count!
        try {
            ServerLevel notifyLevel = newStubLevel();
            ChestBlockEntity notifyChest = new ChestBlockEntity(new BlockPos(0, 65, 0), Blocks.CHEST.defaultBlockState()) {
                @Override public InventoryHolder getOwner() { return () -> new CraftInventory(this); }
            };
            notifyChest.setLevel(notifyLevel);
            notifyChest.setItem(0, new ItemStack(Items.STONE, 8));

            List<Integer> observedCounts = new ArrayList<>();
            stub(notifyLevel).onComparatorUpdate = () -> observedCounts.add(notifyChest.getItem(0).getCount());

            // Pull partial cancellation: removeItem() notifies count 7, then restoreUnmovedItems() grows back to 8 & calls setChanged()!
            TestHopper notifyDstHopper = new TestHopper(new BlockPos(0, 64, 0));
            notifyDstHopper.setLevel(notifyLevel);
            registerListener(InventoryMoveItemEvent.class, e -> e.setCancelled(true));
            boolean cancelNotifyRes = (boolean) tryTake.invoke(null, notifyDstHopper, notifyChest, 0, Direction.DOWN, notifyLevel);
            check(!cancelNotifyRes, "Cancelled pull must return false");
            check(notifyChest.getItem(0).getCount() == 8, "Cancelled partial pull must restore count to 8, got " + notifyChest.getItem(0));
            check(observedCounts.equals(List.of(7, 8)),
                    "Cancelled partial pull must fire setChanged() on extraction (7) AND rollback (8), got=" + observedCounts);
            HandlerList.unregisterAll();

            // Pull partial failed insertion (0 listeners): removeItem() notifies count 7, failed addItem restores 8 & calls setChanged()!
            observedCounts.clear();
            for (int s = 0; s < 5; ++s) {
                notifyDstHopper.setItem(s, new ItemStack(Items.DIRT, 64));
            }
            boolean failNotifyRes = (boolean) tryTake.invoke(null, notifyDstHopper, notifyChest, 0, Direction.DOWN, notifyLevel);
            check(!failNotifyRes, "Failed pull into full hopper must return false");
            check(notifyChest.getItem(0).getCount() == 8, "Failed partial pull must restore count to 8, got " + notifyChest.getItem(0));
            check(observedCounts.equals(List.of(7, 8)),
                    "Failed partial pull rollback must fire setChanged() on extraction (7) AND rollback (8), got=" + observedCounts);
        } finally {
            HandlerList.unregisterAll();
        }

        // 6b: Modified InventoryMoveItemEvent amount + partial acceptance debit
        try {
            level.spigotConfig.hopperAmount = 4;
            TestSimpleContainer srcMod = new TestSimpleContainer(1);
            srcMod.setItem(0, new ItemStack(Items.STONE, 8));
            TestHopper dstOneSlot = new TestHopper(new BlockPos(0, 64, 0));
            dstOneSlot.setMaxStackSize(1);
            for (int s = 1; s < 5; ++s) {
                dstOneSlot.setItem(s, new ItemStack(Items.DIRT, 1));
            }
            registerListener(InventoryMoveItemEvent.class, e -> {
                e.setItem(new org.bukkit.inventory.ItemStack(Material.STONE, 2));
            });
            boolean moved = (boolean) tryTake.invoke(null, dstOneSlot, srcMod, 0, Direction.DOWN, level);
            check(!moved, "Partial acceptance (1 of 2) leaves remainder so tryTake returns false");
            check(dstOneSlot.getItem(0).is(Items.STONE) && dstOneSlot.getItem(0).getCount() == 1,
                    "Destination must receive 1 stone, got " + dstOneSlot.getItem(0));
            check(srcMod.getItem(0).is(Items.STONE) && srcMod.getItem(0).getCount() == 7,
                    "Source must be debited by accepted=1 (8-1=7), got " + srcMod.getItem(0));
        } finally {
            level.spigotConfig.hopperAmount = 1;
            HandlerList.unregisterAll();
        }

        // 6c: Listener registered DURING ChestBlockEntity.removeItem() (via BaseContainerBlockEntity.setChanged() -> comparator)
        // MUST be observed! (Populate chest BEFORE installing comparator hook so 0 listeners exist right before tryTake!)
        try {
            check(InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length == 0, "Must start with 0 listeners");
            AtomicBoolean lateListenerFired = new AtomicBoolean(false);
            AtomicBoolean lateListenerRegistered = new AtomicBoolean(false);
            ServerLevel compLevel = newStubLevel();
            // Real ChestBlockEntity (exact class ChestBlockEntity.class!) populated BEFORE installing hook!
            ChestBlockEntity chest = new ChestBlockEntity(new BlockPos(0, 65, 0), Blocks.CHEST.defaultBlockState());
            chest.setLevel(compLevel);
            chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 3));
            // Install comparator hook AFTER chest.setItem(...) so setChanged() during setup does NOT pre-register!
            stub(compLevel).onComparatorUpdate = () -> {
                if (lateListenerRegistered.compareAndSet(false, true)) {
                    registerListener(InventoryMoveItemEvent.class, ev -> {
                        lateListenerFired.set(true);
                        ev.setCancelled(true);
                    });
                }
            };
            // Give compLevel a fake chunk & block state so getFastBukkitInventory works without CraftBlockEntityState
            Strategy<BlockState> st = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            LevelChunkSection[] secs = new LevelChunkSection[24];
            for (int s = 0; s < secs.length; ++s) secs[s] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), st), null);
            LevelChunk chunk = (LevelChunk) UNSAFE.allocateInstance(LevelChunk.class);
            Field secsF = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("sections");
            secsF.setAccessible(true);
            secsF.set(chunk, secs);
            Field haF = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("levelHeightAccessor");
            haF.setAccessible(true);
            haF.set(chunk, compLevel);
            Field lcLevelF = LevelChunk.class.getDeclaredField("level");
            lcLevelF.setAccessible(true);
            lcLevelF.set(chunk, compLevel);
            secs[chunk.getSectionIndex(65)].setBlockState(0, 65 & 15, 0, Blocks.CHEST.defaultBlockState(), false);
            Field beMapF = net.minecraft.world.level.chunk.ChunkAccess.class.getDeclaredField("blockEntities");
            beMapF.setAccessible(true);
            Map<BlockPos, BlockEntity> beMap = new HashMap<>();
            beMap.put(new BlockPos(0, 65, 0), chest);
            beMapF.set(chunk, beMap);

            ServerChunkCache stubScc = allocateChunkNowStubCache(chunk);
            Field chunkSourceF = ServerLevel.class.getDeclaredField("chunkSource");
            chunkSourceF.setAccessible(true);
            chunkSourceF.set(compLevel, stubScc);

            TestHopper dstPullHopper = new TestHopper(new BlockPos(0, 64, 0));
            dstPullHopper.setLevel(compLevel);

            check(InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length == 0,
                    "Must STILL have 0 InventoryMoveItemEvent listeners immediately before calling tryTake!");
            boolean res = (boolean) tryTake.invoke(null, dstPullHopper, chest, 0, Direction.DOWN, compLevel);
            check(!res, "Cancelled late-registered listener must cancel transfer");
            check(lateListenerRegistered.get() && lateListenerFired.get(),
                    "InventoryMoveItemEvent listener registered during ChestBlockEntity.removeItem()->setChanged() MUST be observed!");
            check(chest.getItem(0).is(Items.GOLD_INGOT) && chest.getItem(0).getCount() == 3,
                    "Cancelled late listener must restore original 3 gold ingots, got " + chest.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // 6d: hopperCanLoadChunks=false must NOT load unloaded chunks
        level.spigotConfig.hopperCanLoadChunks = false;
        stub(level).denyUnloadedChunk.set(true);
        TestHopper edgeHopper = new TestHopper(new BlockPos(1000, 64, 1000));
        check(!HopperBlockEntity.suckInItems(level, edgeHopper), "suckInItems must return false without loading unloaded chunk");
        check(HopperBlockEntity.getContainerAt(level, new BlockPos(1000, 65, 1000)) == null,
                "getContainerAt must return null without loading unloaded chunk");
        // Double chest whose neighbor half is in an unloaded chunk:
        BlockState leftChest = Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.TYPE, ChestType.LEFT)
                .setValue(ChestBlock.FACING, Direction.NORTH);
        // ChestBlock.getContainer(..., allowChunkLoad=false) checks hasChunkAt(neighborPos) before reading neighbor!
        // Override hasChunkAt to return true ONLY for origin pos (15,64,0), false for neighbor (16,64,0)!
        ServerLevel borderChestLevel = newStubLevel();
        stub(borderChestLevel).chunkLoadedPred = pos -> (pos.getX() >> 4) == 0 && (pos.getZ() >> 4) == 0;
        stub(borderChestLevel).onGetBlockState = pos -> {
            if ((pos.getX() >> 4) != 0) {
                throw new AssertionError("ChestBlock loaded unloaded neighbor chunk at " + pos);
            }
        };
        stub(borderChestLevel).blocks.put(new BlockPos(15, 64, 0), leftChest);
        stub(borderChestLevel).beLookup = pos -> {
            if ((pos.getX() >> 4) != 0) {
                throw new AssertionError("ChestBlock loaded neighbor BlockEntity in unloaded chunk at " + pos);
            }
            return new ChestBlockEntity(pos, leftChest);
        };
        Container unloadedNeighbor = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, leftChest, borderChestLevel, new BlockPos(15, 64, 0), true, false);
        check(unloadedNeighbor == null,
                "ChestBlock.getContainer(loadNeighborChunk=false) must return null without loading neighbor chunk, got " + unloadedNeighbor);
        stub(level).denyUnloadedChunk.set(false);

        // 6e: HopperBatch positive merge control + maxStackSize=1 cap + release transfer
        BarrelBlockEntity limitedBarrel = new BarrelBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        limitedBarrel.setMaxStackSize(1);
        BarrelBlockEntity normalBarrel = new BarrelBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        normalBarrel.setMaxStackSize(64);
        Class<?> slotsClass = Class.forName("net.minecraft.world.level.block.entity.HopperBatch$Slots");
        Constructor<?> slotsCtor = slotsClass.getDeclaredConstructor(int.class);
        slotsCtor.setAccessible(true);
        Object srcSlots = slotsCtor.newInstance(5);
        Object dstSlots = slotsCtor.newInstance(27);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> srcList = (NonNullList<ItemStack>) srcSlots;
        @SuppressWarnings("unchecked") NonNullList<ItemStack> dstList = (NonNullList<ItemStack>) dstSlots;
        srcList.set(0, new ItemStack(Items.STONE, 10));
        dstList.set(0, new ItemStack(Items.STONE, 1));
        Field ownedField = slotsClass.getDeclaredField("owned");
        ownedField.setAccessible(true);
        ownedField.setBoolean(srcSlots, true);
        ownedField.setBoolean(dstSlots, true);

        Method privateLimit = HopperBatch.class.getDeclaredMethod("privateLimit", slotsClass, slotsClass, BarrelBlockEntity.class);
        privateLimit.setAccessible(true);
        check((int) privateLimit.invoke(null, srcSlots, dstSlots, limitedBarrel) == 0,
                "HopperBatch.privateLimit must return 0 when barrel is at maxStackSize=1");
        check((int) privateLimit.invoke(null, srcSlots, dstSlots, normalBarrel) == 9,
                "HopperBatch.privateLimit positive control (10->1, cap 64) must return 9");
        dstList.set(0, ItemStack.EMPTY);
        ownedField.setBoolean(dstSlots, true);
        check((int) privateLimit.invoke(null, srcSlots, dstSlots, limitedBarrel) == 1,
                "HopperBatch.privateLimit must cap at maxStackSize=1 for empty barrel");

        Constructor<HopperBatch> batchCtor = HopperBatch.class.getDeclaredConstructor(int.class, boolean.class);
        batchCtor.setAccessible(true);
        HopperBatch batch = batchCtor.newInstance(1, false);
        Field barrelsF = HopperBatch.class.getDeclaredField("barrels"); barrelsF.setAccessible(true);
        Field sourcesF = HopperBatch.class.getDeclaredField("sources"); sourcesF.setAccessible(true);
        Field destsF = HopperBatch.class.getDeclaredField("destinations"); destsF.setAccessible(true);
        Method mergeMethod = HopperBatch.class.getDeclaredMethod("merge", int.class); mergeMethod.setAccessible(true);

        // Positive merge control (normal barrel maxStackSize=64)
        ItemStack srcPos = new ItemStack(Items.STONE, 10);
        ItemStack dstPos = new ItemStack(Items.STONE, 1);
        ((BarrelBlockEntity[]) barrelsF.get(batch))[0] = normalBarrel;
        ((ItemStack[]) sourcesF.get(batch))[0] = srcPos;
        ((ItemStack[]) destsF.get(batch))[0] = dstPos;
        check((boolean) mergeMethod.invoke(batch, 0) && srcPos.getCount() == 9 && dstPos.getCount() == 2,
                "HopperBatch.merge positive control must move 1 item into maxStackSize=64 barrel");

        // Negative merge control (limited barrel maxStackSize=1)
        ItemStack dstLim = new ItemStack(Items.STONE, 1);
        ((BarrelBlockEntity[]) barrelsF.get(batch))[0] = limitedBarrel;
        ((ItemStack[]) destsF.get(batch))[0] = dstLim;
        check(!(boolean) mergeMethod.invoke(batch, 0) && dstLim.getCount() == 1,
                "HopperBatch.merge must NOT overfill barrel past maxStackSize=1");

        // 6e-2: Actual HopperBatch deferred/release transfer (partial prefix release + forSave + read-triggered auto-release)
        Field hoppersF = HopperBatch.class.getDeclaredField("hoppers"); hoppersF.setAccessible(true);
        Field sharedLimitF = HopperBatch.class.getDeclaredField("sharedLimit"); sharedLimitF.setAccessible(true);
        Field movedF = HopperBatch.class.getDeclaredField("moved"); movedF.setAccessible(true);
        Field cooldownF = HopperBatch.class.getDeclaredField("cooldown"); cooldownF.setAccessible(true);
        Field lastTickF = HopperBatch.class.getDeclaredField("lastTick"); lastTickF.setAccessible(true);
        Field hopperBatchF = HopperBlockEntity.class.getDeclaredField("batch"); hopperBatchF.setAccessible(true);
        Field hopperCooldownF = HopperBlockEntity.class.getDeclaredField("cooldownTime"); hopperCooldownF.setAccessible(true);
        Field hopperLastTickF = HopperBlockEntity.class.getDeclaredField("tickedGameTime"); hopperLastTickF.setAccessible(true);
        Field hopperItemsF = HopperBlockEntity.class.getDeclaredField("items"); hopperItemsF.setAccessible(true);
        Field barrelItemsF = BarrelBlockEntity.class.getDeclaredField("items"); barrelItemsF.setAccessible(true);
        Field slotsBatchF = slotsClass.getDeclaredField("batch"); slotsBatchF.setAccessible(true);
        Field slotsBarrelIdxF = slotsClass.getDeclaredField("barrelIndex"); slotsBarrelIdxF.setAccessible(true);
        Method forSaveMethod = slotsClass.getDeclaredMethod("forSave", NonNullList.class); forSaveMethod.setAccessible(true);
        Method releasePartial = HopperBatch.class.getDeclaredMethod("release", int.class, int.class, long.class); releasePartial.setAccessible(true);

        HopperBatch deferredBatch = batchCtor.newInstance(2, false);
        HopperBlockEntity hb0 = new HopperBlockEntity(new BlockPos(0, 65, 0), Blocks.HOPPER.defaultBlockState());
        HopperBlockEntity hb1 = new HopperBlockEntity(new BlockPos(1, 65, 0), Blocks.HOPPER.defaultBlockState());
        BarrelBlockEntity bb0 = new BarrelBlockEntity(new BlockPos(0, 64, 0), Blocks.BARREL.defaultBlockState());
        BarrelBlockEntity bb1 = new BarrelBlockEntity(new BlockPos(1, 64, 0), Blocks.BARREL.defaultBlockState());
        @SuppressWarnings("unchecked") NonNullList<ItemStack> h0Slots = (NonNullList<ItemStack>) hopperItemsF.get(hb0);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> h1Slots = (NonNullList<ItemStack>) hopperItemsF.get(hb1);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> b0Slots = (NonNullList<ItemStack>) barrelItemsF.get(bb0);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> b1Slots = (NonNullList<ItemStack>) barrelItemsF.get(bb1);
        ItemStack h0Stack = new ItemStack(Items.STONE, 10);
        ItemStack h1Stack = new ItemStack(Items.STONE, 10);
        ItemStack b1Stack = new ItemStack(Items.STONE, 2);
        h0Slots.set(0, h0Stack);
        h1Slots.set(0, h1Stack);
        b1Slots.set(0, b1Stack);
        ownedField.setBoolean(h0Slots, true);
        ownedField.setBoolean(h1Slots, true);
        ownedField.setBoolean(b0Slots, true);
        ownedField.setBoolean(b1Slots, true);

        HopperBlockEntity[] bHoppers = (HopperBlockEntity[]) hoppersF.get(deferredBatch);
        BarrelBlockEntity[] bBarrels = (BarrelBlockEntity[]) barrelsF.get(deferredBatch);
        ItemStack[] bSources = (ItemStack[]) sourcesF.get(deferredBatch);
        ItemStack[] bDests = (ItemStack[]) destsF.get(deferredBatch);
        bHoppers[0] = hb0; bHoppers[1] = hb1;
        bBarrels[0] = bb0; bBarrels[1] = bb1;
        bSources[0] = h0Stack; bSources[1] = h1Stack;
        bDests[0] = ItemStack.EMPTY; bDests[1] = b1Stack;
        sharedLimitF.setInt(deferredBatch, 5);
        movedF.setInt(deferredBatch, 3);
        cooldownF.setInt(deferredBatch, 4);
        lastTickF.setLong(deferredBatch, 50L);
        hopperBatchF.set(hb0, deferredBatch); hopperBatchF.set(hb1, deferredBatch);
        slotsBatchF.set(h0Slots, deferredBatch); slotsBatchF.set(h1Slots, deferredBatch);
        slotsBatchF.set(b0Slots, deferredBatch); slotsBarrelIdxF.setInt(b0Slots, 0);
        slotsBatchF.set(b1Slots, deferredBatch); slotsBarrelIdxF.setInt(b1Slots, 1);

        // Verify forSave snapshots reflect deferred moved=3 WITHOUT releasing or mutating live stacks!
        @SuppressWarnings("unchecked") NonNullList<ItemStack> savedH0 = (NonNullList<ItemStack>) forSaveMethod.invoke(null, h0Slots);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> savedB0 = (NonNullList<ItemStack>) forSaveMethod.invoke(null, b0Slots);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> savedB1 = (NonNullList<ItemStack>) forSaveMethod.invoke(null, b1Slots);
        check(savedH0.get(0).getCount() == 7 && savedB0.get(0).is(Items.STONE) && savedB0.get(0).getCount() == 3 && savedB1.get(0).getCount() == 5,
                "HopperBatch.Slots.forSave must project deferred transfers (7,3,5)");
        check(hopperBatchF.get(hb0) == deferredBatch && h0Stack.getCount() == 10 && b1Stack.getCount() == 2,
                "forSave must NOT release batch or mutate live stacks");

        // Release with partial prefix processed=1 (pair 0 gets 3+1=4 transfers + new clock; pair 1 gets 3 transfers + old clock)
        releasePartial.invoke(deferredBatch, 1, 8, 100L);
        check(hopperBatchF.get(hb0) == null && hopperBatchF.get(hb1) == null, "release() must detach batch from hoppers");
        check(hb0.getItem(0).getCount() == 6 && bb0.getItem(0).is(Items.STONE) && bb0.getItem(0).getCount() == 4,
                "HopperBatch deferred release pair 0 (empty barrel) expected 6->4, got " + hb0.getItem(0) + " / " + bb0.getItem(0));
        check(hb1.getItem(0).getCount() == 7 && bb1.getItem(0).is(Items.STONE) && bb1.getItem(0).getCount() == 5,
                "HopperBatch deferred release pair 1 (merge barrel) expected 7->5, got " + hb1.getItem(0) + " / " + bb1.getItem(0));
        check(hopperCooldownF.getInt(hb0) == 8 && hopperLastTickF.getLong(hb0) == 100L
                && hopperCooldownF.getInt(hb1) == 4 && hopperLastTickF.getLong(hb1) == 50L,
                "HopperBatch partial release must apply new clock only to completed prefix");

        // Auto-release triggered on direct slot-0 read!
        HopperBatch autoBatch = batchCtor.newInstance(1, false);
        HopperBlockEntity hbAuto = new HopperBlockEntity(new BlockPos(2, 65, 0), Blocks.HOPPER.defaultBlockState());
        BarrelBlockEntity bbAuto = new BarrelBlockEntity(new BlockPos(2, 64, 0), Blocks.BARREL.defaultBlockState());
        @SuppressWarnings("unchecked") NonNullList<ItemStack> haSlots = (NonNullList<ItemStack>) hopperItemsF.get(hbAuto);
        @SuppressWarnings("unchecked") NonNullList<ItemStack> baSlots = (NonNullList<ItemStack>) barrelItemsF.get(bbAuto);
        ItemStack haStack = new ItemStack(Items.COBBLESTONE, 10);
        haSlots.set(0, haStack);
        ownedField.setBoolean(haSlots, true);
        ownedField.setBoolean(baSlots, true);
        ((HopperBlockEntity[]) hoppersF.get(autoBatch))[0] = hbAuto;
        ((BarrelBlockEntity[]) barrelsF.get(autoBatch))[0] = bbAuto;
        ((ItemStack[]) sourcesF.get(autoBatch))[0] = haStack;
        ((ItemStack[]) destsF.get(autoBatch))[0] = ItemStack.EMPTY;
        sharedLimitF.setInt(autoBatch, 5);
        movedF.setInt(autoBatch, 2);
        hopperBatchF.set(hbAuto, autoBatch);
        slotsBatchF.set(haSlots, autoBatch);
        slotsBatchF.set(baSlots, autoBatch);
        slotsBarrelIdxF.setInt(baSlots, 0);
        ItemStack readSlot0 = hbAuto.getItem(0); // triggers Slots.get(0) -> autoBatch.release()!
        check(hopperBatchF.get(hbAuto) == null && readSlot0.getCount() == 8 && bbAuto.getItem(0).is(Items.COBBLESTONE) && bbAuto.getItem(0).getCount() == 2,
                "Reading slot 0 on deferred HopperBatch must auto-release and flush 2 items, got " + readSlot0 + " / " + bbAuto.getItem(0));
    }

    private static volatile Class<?> CHUNK_NOW_STUB_CACHE_CLASS;

    private static ServerChunkCache allocateChunkNowStubCache(LevelChunk onlyChunk) throws Exception {
        Class<?> cls = CHUNK_NOW_STUB_CACHE_CLASS;
        if (cls == null) {
            var thisDesc = java.lang.constant.ClassDesc.of("VerifyGameplayPhysicsAudit$DynChunkNowStubCache");
            var superDesc = java.lang.constant.ClassDesc.ofDescriptor(ServerChunkCache.class.descriptorString());
            var chunkDesc = java.lang.constant.ClassDesc.ofDescriptor(LevelChunk.class.descriptorString());
            byte[] bytes = java.lang.classfile.ClassFile.of().build(thisDesc, cb -> {
                cb.withFlags(java.lang.reflect.AccessFlag.PUBLIC, java.lang.reflect.AccessFlag.FINAL);
                cb.withSuperclass(superDesc);
                cb.withField("onlyChunk", chunkDesc, java.lang.classfile.ClassFile.ACC_PUBLIC);
                cb.withMethodBody("getChunkNow",
                        java.lang.constant.MethodTypeDesc.of(chunkDesc, java.lang.constant.ConstantDescs.CD_int, java.lang.constant.ConstantDescs.CD_int),
                        java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                            var retNull = cob.newLabel();
                            cob.iload(1);
                            cob.ifne(retNull);
                            cob.iload(2);
                            cob.ifne(retNull);
                            cob.aload(0);
                            cob.getfield(thisDesc, "onlyChunk", chunkDesc);
                            cob.areturn();
                            cob.labelBinding(retNull);
                            cob.aconst_null();
                            cob.areturn();
                        });
            });
            cls = java.lang.invoke.MethodHandles.lookup()
                    .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                    .lookupClass();
            CHUNK_NOW_STUB_CACHE_CLASS = cls;
        }
        ServerChunkCache scc = (ServerChunkCache) UNSAFE.allocateInstance(cls);
        cls.getField("onlyChunk").set(scc, onlyChunk);
        return scc;
    }

    // 7. Furnace burn() & serverTick(): FurnaceStartSmeltEvent mirror mutation, FurnaceSmeltEvent mirror/input/output
    //    replacement, lowered maxStackSize, int overflow guard, and replaced entity.items
    private static void verifyFurnaceBurnAuditFixes() throws Exception {
        Method burnMethod = AbstractFurnaceBlockEntity.class.getDeclaredMethod(
                "burn", AbstractFurnaceBlockEntity.class, AbstractCookingRecipe.class, ItemStack.class, ItemStack.class, Level.class, BlockPos.class);
        burnMethod.setAccessible(true);
        Field itemsField = AbstractFurnaceBlockEntity.class.getDeclaredField("items");
        itemsField.setAccessible(true);

        ServerLevel level = newStubLevel();
        BlockPos pos = new BlockPos(0, 64, 0);

        ResourceKey<Recipe<?>> ironSmeltKey = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "audit_iron_smelt"));
        SmeltingRecipe ironSmeltRecipe = new SmeltingRecipe(
                new Recipe.CommonInfo(true),
                new AbstractCookingRecipe.CookingBookInfo(CookingBookCategory.MISC, ""),
                Ingredient.of(Items.RAW_IRON),
                new ItemStackTemplate(Items.IRON_INGOT),
                0.7F, 200) {
            @Override
            public org.bukkit.inventory.Recipe toBukkitRecipe(NamespacedKey id) {
                return new org.bukkit.inventory.FurnaceRecipe(id, new org.bukkit.inventory.ItemStack(Material.IRON_INGOT), Material.RAW_IRON, 0.7F, 200);
            }
        };
        stub(level).stubRecipeManager.recipes.addRecipe(new RecipeHolder<>(ironSmeltKey, ironSmeltRecipe));

        // Case A: FurnaceSmeltEvent replaces input slot 0 with unrelated DIAMOND -> MUST NOT consume diamond or emit output!
        HandlerList.unregisterAll();
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
            furnace.setItem(0, rawIron);
            registerListener(FurnaceSmeltEvent.class, e -> {
                furnace.setItem(0, new ItemStack(Items.DIAMOND, 1));
            });
            boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
            check(!burned, "Furnace burn() must return false when FurnaceSmeltEvent replaced input with unrelated diamond");
            check(furnace.getItem(0).is(Items.DIAMOND) && furnace.getItem(0).getCount() == 1,
                    "Furnace must NOT consume replacement diamond, got " + furnace.getItem(0));
            check(furnace.getItem(2).isEmpty(), "Furnace must NOT produce iron ingot when input was replaced");
        } finally {
            HandlerList.unregisterAll();
        }

        // Case B: FurnaceSmeltEvent lowers maxStackSize to 1 while output already has 1 -> MUST reject without overfilling!
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
            furnace.setItem(0, rawIron);
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 1));
            furnace.setMaxStackSize(64);
            registerListener(FurnaceSmeltEvent.class, e -> furnace.setMaxStackSize(1));
            boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
            check(!burned, "Furnace burn() must re-read lowered maxStackSize=1 after callback and return false");
            check(furnace.getItem(2).getCount() == 1 && furnace.getItem(0).getCount() == 2,
                    "Furnace must not overfill output or consume input after maxStackSize lowered");
        } finally {
            HandlerList.unregisterAll();
        }

        // Case C: Huge plugin result count (Integer.MAX_VALUE) when output has 1 -> capped at the largest stack that can be saved.
        // Refusing it would burn fuel forever, because canBurn() only sees the recipe result.
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
            furnace.setItem(0, rawIron);
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 1));
            registerListener(FurnaceSmeltEvent.class, e -> {
                org.bukkit.inventory.ItemStack huge = new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 1);
                huge.setAmount(Integer.MAX_VALUE);
                e.setResult(huge);
            });
            boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
            check(burned, "Furnace burn() must accept an oversized plugin result");
            check(furnace.getItem(2).getCount() == 99 && furnace.getItem(0).getCount() == 1,
                    "Oversized result must be capped at 99 and consume one input, got " + furnace.getItem(2) + " and " + furnace.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }

        // Case C2: a doubled result that no longer fits is stacked as in stock Spigot, but a full slot still stops the furnace.
        try {
            for (int existing : new int[]{62, 63, 64}) {
                FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
                furnace.setLevel(level);
                ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
                furnace.setItem(0, rawIron);
                furnace.setItem(2, new ItemStack(Items.IRON_INGOT, existing));
                HandlerList.unregisterAll();
                registerListener(FurnaceSmeltEvent.class, e -> e.setResult(new org.bukkit.inventory.ItemStack(Material.IRON_INGOT, 2)));
                boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
                int expected = existing == 64 ? 64 : existing + 2;
                check(burned == (existing < 64) && furnace.getItem(2).getCount() == expected && furnace.getItem(0).getCount() == (burned ? 1 : 2),
                        "Doubled result on " + existing + " gave " + furnace.getItem(2) + " and " + furnace.getItem(0));
            }
        } finally {
            HandlerList.unregisterAll();
        }

        // Case D: FurnaceSmeltEvent replaces entity.items with a brand-new NonNullList -> writes to NEW list, not detached old list!
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            @SuppressWarnings("unchecked") NonNullList<ItemStack> oldItems = (NonNullList<ItemStack>) itemsField.get(furnace);
            ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
            oldItems.set(0, rawIron);
            NonNullList<ItemStack> newItems = NonNullList.withSize(3, ItemStack.EMPTY);
            newItems.set(0, new ItemStack(Items.RAW_IRON, 5));
            registerListener(FurnaceSmeltEvent.class, e -> {
                try {
                    itemsField.set(furnace, newItems);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
            check(burned, "Furnace burn() must succeed on replaced entity.items holding matching RAW_IRON");
            check(newItems.get(2).is(Items.IRON_INGOT) && newItems.get(2).getCount() == 1,
                    "Output must be written to live replaced entity.items, got " + newItems.get(2));
            check(newItems.get(0).getCount() == 4, "Live replaced input must be debited 5->4, got " + newItems.get(0));
            check(oldItems.get(2).isEmpty() && oldItems.get(0).getCount() == 2,
                    "Detached old entity.items must NOT be modified");
        } finally {
            HandlerList.unregisterAll();
        }

        // Case E: FurnaceStartSmeltEvent mutates live mirror source in-place to DIAMOND + setTotalCookTime(1)
        // -> MUST NOT consume DIAMOND or produce pre-calculated IRON_INGOT!
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            furnace.setItem(0, new ItemStack(Items.RAW_IRON, 2));
            furnace.litTimeRemaining = 100;
            getField(AbstractFurnaceBlockEntity.class, "litTotalTime").setInt(furnace, 100);
            furnace.cookingTimer = 0;
            furnace.cookingTotalTime = 200;
            AtomicBoolean startEventFired = new AtomicBoolean(false);
            registerListener(FurnaceStartSmeltEvent.class, e -> {
                startEventFired.set(true);
                e.getSource().setType(Material.DIAMOND);
                e.setTotalCookTime(1);
            });
            BlockState litState = Blocks.FURNACE.defaultBlockState().setValue(AbstractFurnaceBlock.LIT, true);
            AbstractFurnaceBlockEntity.serverTick(level, pos, litState, furnace);
            check(startEventFired.get(), "FurnaceStartSmeltEvent must fire during serverTick");
            check(furnace.getItem(0).is(Items.DIAMOND) && furnace.getItem(0).getCount() == 2,
                    "FurnaceStartSmeltEvent mirror-mutated DIAMOND must NOT be consumed! got=" + furnace.getItem(0));
            check(furnace.getItem(2).isEmpty(),
                    "FurnaceStartSmeltEvent mirror-mutated DIAMOND must NOT produce IRON_INGOT! got=" + furnace.getItem(2));
        } finally {
            HandlerList.unregisterAll();
        }

        // Case F: FurnaceSmeltEvent mutates live mirror source in-place to DIAMOND -> MUST NOT consume or output!
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
            furnace.setItem(0, rawIron);
            registerListener(FurnaceSmeltEvent.class, e -> {
                e.getSource().setType(Material.DIAMOND);
            });
            boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
            check(!burned, "Furnace burn() must return false when FurnaceSmeltEvent mutated live source mirror to DIAMOND");
            check(furnace.getItem(0).is(Items.DIAMOND) && furnace.getItem(0).getCount() == 2,
                    "FurnaceSmeltEvent mirror-mutated DIAMOND must NOT be consumed! got=" + furnace.getItem(0));
            check(furnace.getItem(2).isEmpty(), "FurnaceSmeltEvent mirror mutation must NOT emit output");
        } finally {
            HandlerList.unregisterAll();
        }

        // Case G: Direct output-slot replacement during FurnaceSmeltEvent -> MUST NOT overwrite output or consume input!
        try {
            FurnaceBlockEntity furnace = new FurnaceBlockEntity(pos, Blocks.FURNACE.defaultBlockState());
            furnace.setLevel(level);
            ItemStack rawIron = new ItemStack(Items.RAW_IRON, 2);
            furnace.setItem(0, rawIron);
            registerListener(FurnaceSmeltEvent.class, e -> {
                furnace.setItem(2, new ItemStack(Items.DIAMOND, 1));
            });
            boolean burned = (boolean) burnMethod.invoke(null, furnace, ironSmeltRecipe, rawIron, new ItemStack(Items.IRON_INGOT, 1), level, pos);
            check(!burned, "Furnace burn() must return false when FurnaceSmeltEvent replaced output slot with incompatible DIAMOND");
            check(furnace.getItem(2).is(Items.DIAMOND) && furnace.getItem(2).getCount() == 1,
                    "Furnace must NOT overwrite output-slot DIAMOND replaced during FurnaceSmeltEvent! got=" + furnace.getItem(2));
            check(furnace.getItem(0).is(Items.RAW_IRON) && furnace.getItem(0).getCount() == 2,
                    "Furnace must NOT consume input when replaced output slot rejected result, got=" + furnace.getItem(0));
        } finally {
            HandlerList.unregisterAll();
        }
    }

    // 8. RecipeIterator.remove() invalidates warmed CachedCheck + type index + byKey atomically
    private static void verifyRecipeIteratorByKeySync() throws Exception {
        HolderLookup.RegistryLookup<Recipe<?>> emptyLookup = new HolderLookup.RegistryLookup.Delegate<Recipe<?>>() {
            @Override public HolderLookup.RegistryLookup<Recipe<?>> parent() { return null; }
            @Override public java.util.stream.Stream<Holder.Reference<Recipe<?>>> listElements() { return java.util.stream.Stream.empty(); }
        };
        HolderLookup.Provider provider = new HolderLookup.Provider() {
            @Override public java.util.stream.Stream<ResourceKey<? extends Registry<?>>> listRegistryKeys() { return java.util.stream.Stream.of(Registries.RECIPE); }
            @SuppressWarnings("unchecked")
            @Override public <T> Optional<HolderLookup.RegistryLookup<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
                return Registries.RECIPE.equals(key) ? Optional.of((HolderLookup.RegistryLookup<T>) emptyLookup) : Optional.empty();
            }
        };
        RecipeManager mgr = newEmptyRecipeManager();
        RecipeMap map = mgr.recipes;

        ResourceKey<Recipe<?>> k1 = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "iter_smelt_1"));
        ResourceKey<Recipe<?>> k2 = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "iter_smelt_2"));
        var common = new Recipe.CommonInfo(true);
        var book = new AbstractCookingRecipe.CookingBookInfo(CookingBookCategory.MISC, "");
        map.addRecipe(new RecipeHolder<>(k1, new SmeltingRecipe(common, book, Ingredient.of(Items.RAW_IRON), new ItemStackTemplate(Items.IRON_INGOT), 0.7F, 200) {
            @Override public org.bukkit.inventory.Recipe toBukkitRecipe(NamespacedKey id) { return () -> null; }
        }));
        map.addRecipe(new RecipeHolder<>(k2, new SmeltingRecipe(common, book, Ingredient.of(Items.RAW_GOLD), new ItemStackTemplate(Items.GOLD_INGOT), 1.0F, 200) {
            @Override public org.bukkit.inventory.Recipe toBukkitRecipe(NamespacedKey id) { return () -> null; }
        }));

        // Warm BOTH RecipeManager.createCheck() cache AND RecipeMap type index BEFORE removal!
        ServerLevel stubLevel = newStubLevel();
        stub(stubLevel).stubRecipeManager = mgr;
        RecipeManager.CachedCheck<SingleRecipeInput, SmeltingRecipe> cachedCheck = RecipeManager.createCheck(RecipeType.SMELTING);
        SingleRecipeInput ironIn = new SingleRecipeInput(new ItemStack(Items.RAW_IRON));
        SingleRecipeInput goldIn = new SingleRecipeInput(new ItemStack(Items.RAW_GOLD));
        check(cachedCheck.getRecipeFor(ironIn, stubLevel).isPresent(), "CachedCheck must warm on k1 before removal");
        check(mgr.getRecipeFor(RecipeType.SMELTING, ironIn, stubLevel).isPresent(), "Type index must warm on k1 before removal");

        int verBefore = map.pillowVersion();
        RecipeIterator iter = new RecipeIterator(map);
        check(iter.hasNext(), "RecipeIterator must see recipes");
        iter.next();
        iter.remove();

        check(map.pillowVersion() != verBefore, "RecipeIterator.remove() must bump RecipeMap version");
        check(map.byKey(k1) == null && map.byKey(k2) != null, "byKey must drop k1 and retain k2");
        check(mgr.byKey(k1).isEmpty(), "RecipeManager.byKey(k1) must be empty");
        check(cachedCheck.getRecipeFor(ironIn, stubLevel).isEmpty(),
                "Warmed RecipeManager.CachedCheck must NO LONGER return removed recipe k1!");
        check(mgr.getRecipeFor(RecipeType.SMELTING, ironIn, stubLevel).isEmpty(),
                "Warmed type index must NO LONGER return removed recipe k1!");
        check(cachedCheck.getRecipeFor(goldIn, stubLevel).isPresent(),
                "Remaining recipe k2 must still match CachedCheck");
    }

    // 9. Brain.startEachNonRunningBehavior() mid-tick activity switch WITH same-priority vanilla parity
    private static void verifyBrainMidTickActivitySwitch() throws Exception {
        Brain<LivingEntity> brain = new Brain<>();
        AtomicInteger aStarts = new AtomicInteger();
        AtomicInteger samePrioIdleStarts = new AtomicInteger();
        AtomicInteger nextPrioIdleStarts = new AtomicInteger();
        AtomicInteger workStarts = new AtomicInteger();

        BehaviorControl<LivingEntity> behaviorA = new BehaviorControl<>() {
            private Behavior.Status status = Behavior.Status.STOPPED;
            @Override public Behavior.Status getStatus() { return status; }
            @Override public Set<net.minecraft.world.entity.ai.memory.MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
            @Override public boolean tryStart(ServerLevel level, LivingEntity body, long time) {
                aStarts.incrementAndGet();
                status = Behavior.Status.RUNNING;
                brain.setActiveActivityIfPossible(Activity.WORK);
                return true;
            }
            @Override public void tickOrStop(ServerLevel level, LivingEntity body, long time) {}
            @Override public void doStop(ServerLevel level, LivingEntity body, long time) { status = Behavior.Status.STOPPED; }
            @Override public String debugString() { return "A"; }
        };
        BehaviorControl<LivingEntity> behaviorSamePrioIdle = simpleBehavior("SamePrioIdle", samePrioIdleStarts);
        BehaviorControl<LivingEntity> behaviorNextPrioIdle = simpleBehavior("NextPrioIdle", nextPrioIdleStarts);
        BehaviorControl<LivingEntity> behaviorWork = simpleBehavior("Work", workStarts);

        brain.setCoreActivities(Set.of(Activity.CORE));
        brain.setDefaultActivity(Activity.IDLE);
        brain.addActivity(Activity.IDLE, ImmutableList.of(
                Pair.of(0, behaviorA),
                Pair.of(0, behaviorSamePrioIdle), // SAME priority (0) & SAME activity (IDLE) -> MUST still run!
                Pair.of(1, behaviorNextPrioIdle)  // NEXT priority (1) & IDLE -> must NOT run!
        ), Set.of(), Set.of());
        brain.addActivity(Activity.WORK, ImmutableList.of(Pair.of(1, behaviorWork)), Set.of(), Set.of());
        brain.useDefaultActivity();
        check(brain.isActive(Activity.IDLE), "Brain should start in IDLE");

        ServerLevel stubLevel = allocateRawStubLevel();
        Method startNonRunning = Brain.class.getDeclaredMethod("startEachNonRunningBehavior", ServerLevel.class, LivingEntity.class);
        startNonRunning.setAccessible(true);
        startNonRunning.invoke(brain, stubLevel, null);

        check(aStarts.get() == 1, "IDLE behavior A must start");
        check(brain.isActive(Activity.WORK) && !brain.isActive(Activity.IDLE), "Activity must have switched to WORK");
        check(samePrioIdleStarts.get() == 1,
                "Vanilla parity: behavior in the SAME already-entered (prio=0, IDLE) set MUST still run after A switches activity!");
        check(nextPrioIdleStarts.get() == 0,
                "Stale IDLE behavior in subsequent priority (prio=1) must NOT start after mid-tick switch to WORK");
        check(workStarts.get() == 1, "Newly active WORK behavior MUST start in the same tick");
    }

    private static BehaviorControl<LivingEntity> simpleBehavior(String name, AtomicInteger starts) {
        return new BehaviorControl<>() {
            private Behavior.Status status = Behavior.Status.STOPPED;
            @Override public Behavior.Status getStatus() { return status; }
            @Override public Set<net.minecraft.world.entity.ai.memory.MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
            @Override public boolean tryStart(ServerLevel level, LivingEntity body, long time) {
                starts.incrementAndGet();
                status = Behavior.Status.RUNNING;
                return true;
            }
            @Override public void tickOrStop(ServerLevel level, LivingEntity body, long time) {}
            @Override public void doStop(ServerLevel level, LivingEntity body, long time) { status = Behavior.Status.STOPPED; }
            @Override public String debugString() { return name; }
        };
    }

    // 10. EntitySection callback mutation across ALL 8 scan methods including tryCast returning null & collectPushableEntities
    private static void verifyEntitySectionCallbackMutation() throws Exception {
        record StubAccess(int id, UUID uuid, AABB box) implements EntityAccess {
            @Override public int getId() { return id; }
            @Override public UUID getUUID() { return uuid; }
            @Override public BlockPos blockPosition() { return BlockPos.ZERO; }
            @Override public AABB getBoundingBox() { return box; }
            @Override public void setLevelCallback(EntityInLevelCallback cb) {}
            @Override public java.util.stream.Stream<? extends EntityAccess> getSelfAndPassengers() { return java.util.stream.Stream.of(this); }
            @Override public java.util.stream.Stream<? extends EntityAccess> getPassengersAndSelf() { return java.util.stream.Stream.of(this); }
            @Override public void setRemoved(Entity.RemovalReason reason) {}
            @Override public boolean isRemoved() { return false; }
            @Override public boolean shouldBeSaved() { return false; }
            @Override public boolean isAlwaysTicking() { return false; }
        }
        class ContainerStubAccess implements EntityAccess, Container {
            final int id; final UUID uuid; final AABB box;
            ContainerStubAccess(int id, AABB box) { this.id = id; this.uuid = UUID.randomUUID(); this.box = box; }
            @Override public int getId() { return id; }
            @Override public UUID getUUID() { return uuid; }
            @Override public BlockPos blockPosition() { return BlockPos.ZERO; }
            @Override public AABB getBoundingBox() { return box; }
            @Override public void setLevelCallback(EntityInLevelCallback cb) {}
            @Override public java.util.stream.Stream<? extends EntityAccess> getSelfAndPassengers() { return java.util.stream.Stream.of(this); }
            @Override public java.util.stream.Stream<? extends EntityAccess> getPassengersAndSelf() { return java.util.stream.Stream.of(this); }
            @Override public void setRemoved(Entity.RemovalReason reason) {}
            @Override public boolean isRemoved() { return false; }
            @Override public boolean shouldBeSaved() { return false; }
            @Override public boolean isAlwaysTicking() { return false; }
            @Override public int getContainerSize() { return 0; }
            @Override public boolean isEmpty() { return true; }
            @Override public ItemStack getItem(int slot) { return ItemStack.EMPTY; }
            @Override public ItemStack removeItem(int slot, int count) { return ItemStack.EMPTY; }
            @Override public ItemStack removeItemNoUpdate(int slot) { return ItemStack.EMPTY; }
            @Override public void setItem(int slot, ItemStack stack) {}
            @Override public void setChanged() {}
            @Override public boolean stillValid(Player player) { return false; }
            @Override public void clearContent() {}
            @Override public List<ItemStack> getContents() { return List.of(); }
            @Override public void onOpen(org.bukkit.craftbukkit.entity.CraftHumanEntity who) {}
            @Override public void onClose(org.bukkit.craftbukkit.entity.CraftHumanEntity who) {}
            @Override public List<org.bukkit.entity.HumanEntity> getViewers() { return List.of(); }
            @Override public InventoryHolder getOwner() { return null; }
            @Override public int getMaxStackSize() { return 64; }
            @Override public void setMaxStackSize(int size) {}
            @Override public org.bukkit.Location getLocation() { return null; }
        }

        AABB unit = new AABB(0, 0, 0, 1, 1, 1);
        StubAccess e1 = new StubAccess(1, UUID.randomUUID(), unit);
        StubAccess e2 = new StubAccess(2, UUID.randomUUID(), unit);
        StubAccess e3 = new StubAccess(3, UUID.randomUUID(), unit);
        StubAccess e4 = new StubAccess(4, UUID.randomUUID(), unit);

        // 1. forEachEntity: (a) remove A + add D, (b) remove multiple preceding, (c) callback add bounded
        EntitySection<EntityAccess> secA = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        secA.add(e1); secA.add(e2); secA.add(e3);
        List<Integer> seen = new ArrayList<>();
        secA.forEachEntity(0, 0, 0, 2, 2, 2, e -> {
            seen.add(e.getId());
            if (e.getId() == 1) {
                secA.remove(e1);
                secA.add(e4);
            }
        });
        check(seen.equals(List.of(1, 2, 3)),
                "forEachEntity remove-A + Add-D must visit [1,2,3] without skipping B(2), seen=" + seen);

        EntitySection<EntityAccess> secB = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        secB.add(e1); secB.add(e2); secB.add(e3); secB.add(e4);
        seen.clear();
        secB.forEachEntity(0, 0, 0, 2, 2, 2, e -> {
            seen.add(e.getId());
            if (e.getId() == 3) {
                secB.remove(e1);
                secB.remove(e2);
            }
        });
        check(seen.equals(List.of(1, 2, 3, 4)),
                "Removing multiple preceding elements must visit [1,2,3,4], seen=" + seen);

        EntitySection<EntityAccess> addSec = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        addSec.add(e1); addSec.add(e2);
        AtomicInteger nextId = new AtomicInteger(100);
        seen.clear();
        addSec.forEachEntity(0, 0, 0, 2, 2, 2, e -> {
            seen.add(e.getId());
            if (seen.size() > 20) {
                throw new AssertionError("EntitySection.forEachEntity infinite loop on callback add!");
            }
            addSec.add(new StubAccess(nextId.incrementAndGet(), UUID.randomUUID(), unit));
        });
        check(seen.equals(List.of(1, 2)), "Adding matching entities during forEachEntity must terminate on original snapshot, seen=" + seen);

        // 2. getEntities(AABB)
        EntitySection<EntityAccess> sec2 = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        sec2.add(e1); sec2.add(e2); sec2.add(e3);
        seen.clear();
        sec2.getEntities(new AABB(0, 0, 0, 2, 2, 2), AbortableIterationConsumer.forConsumer(e -> {
            seen.add(e.getId());
            if (e.getId() == 1) { sec2.remove(e1); sec2.add(e4); }
        }));
        check(seen.equals(List.of(1, 2, 3)), "getEntities(AABB) remove-A+add-D must visit [1,2,3], seen=" + seen);

        // 3. getEntities(EntityTypeTest): (a) callback add bounded, (b) custom tryCast removing A and returning null on [A,B,C]!
        EntitySection<EntityAccess> sec3 = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        sec3.add(e1); sec3.add(e2);
        seen.clear();
        sec3.getEntities(EntityTypeTest.forClass(StubAccess.class), new AABB(0, 0, 0, 2, 2, 2), AbortableIterationConsumer.forConsumer(e -> {
            seen.add(e.getId());
            if (seen.size() > 20) throw new AssertionError("Infinite loop in getEntities(TypeTest)!");
            sec3.add(new StubAccess(nextId.incrementAndGet(), UUID.randomUUID(), unit));
        }));
        check(seen.equals(List.of(1, 2)), "getEntities(TypeTest) callback-add must terminate in bounded steps, seen=" + seen);

        EntitySection<EntityAccess> secTryCast = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        secTryCast.add(e1); secTryCast.add(e2); secTryCast.add(e3);
        seen.clear();
        EntityTypeTest<EntityAccess, StubAccess> mutatingTypeTest = new EntityTypeTest<>() {
            @Override
            public StubAccess tryCast(EntityAccess entity) {
                if (entity == e1) {
                    secTryCast.remove(e1);
                    return null; // Mutates section AND returns null -> old code skipped B or threw IOOBE!
                }
                return entity instanceof StubAccess sa ? sa : null;
            }
            @Override
            public Class<? extends EntityAccess> getBaseClass() {
                return StubAccess.class;
            }
        };
        secTryCast.getEntities(mutatingTypeTest, new AABB(0, 0, 0, 2, 2, 2), AbortableIterationConsumer.forConsumer(e -> {
            seen.add(e.getId());
        }));
        check(seen.equals(List.of(2, 3)),
                "getEntities(EntityTypeTest) where tryCast(A) removes A and returns null must still visit [2,3] with zero IOOBE! seen=" + seen);

        // 4. collectMatchingEntities
        EntitySection<EntityAccess> sec4 = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        sec4.add(e1); sec4.add(e2); sec4.add(e3);
        List<EntityAccess> matched = new ArrayList<>();
        sec4.collectMatchingEntities(null, 0, 0, 0, 2, 2, 2, e -> {
            if (e.getId() == 1) { sec4.remove(e1); sec4.add(e4); }
            return true;
        }, matched);
        check(matched.size() == 3 && matched.get(1).getId() == 2 && matched.get(2).getId() == 3,
                "collectMatchingEntities remove-A+add-D must not skip e2/e3");

        // 5. forEachActivationEntity: remove-A+add-D AND callback-add bounded termination
        EntitySection<EntityAccess> secAct = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        secAct.add(e1); secAct.add(e2); secAct.add(e3);
        seen.clear();
        secAct.forEachActivationEntity(0, 0, 0, 2, 2, 2, 10, e -> {
            seen.add(e.getId());
            if (e.getId() == 1) { secAct.remove(e1); secAct.add(e4); }
        });
        check(seen.equals(List.of(1, 2, 3)), "forEachActivationEntity remove-A+add-D must visit [1,2,3], seen=" + seen);

        // 6. forEachContainerEntity: remove-A+add-D AND callback-add bounded termination
        EntitySection<EntityAccess> secCont = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        ContainerStubAccess c1 = new ContainerStubAccess(11, unit);
        ContainerStubAccess c2 = new ContainerStubAccess(12, unit);
        ContainerStubAccess c3 = new ContainerStubAccess(13, unit);
        ContainerStubAccess c4 = new ContainerStubAccess(14, unit);
        secCont.add(c1); secCont.add(c2); secCont.add(c3);
        check(secCont.hasContainerEntity() && secCont.containerEntityCount() == 3, "Container index must track 3 entities");
        seen.clear();
        secCont.forEachContainerEntity(0, 0, 0, 2, 2, 2, e -> {
            seen.add(e.getId());
            if (e.getId() == 11) { secCont.remove(c1); secCont.add(c4); }
        });
        check(seen.equals(List.of(11, 12, 13)), "forEachContainerEntity remove-A+add-D must visit [11,12,13], seen=" + seen);

        // 7. forEachHardCollidableEntity: remove-A+add-D AND callback-add bounded termination
        EntitySection<Entity> secHard = new EntitySection<>(Entity.class, Visibility.TICKING);
        HardCollidableProbeEntity h1 = newHardCollidableProbe(21, unit);
        HardCollidableProbeEntity h2 = newHardCollidableProbe(22, unit);
        HardCollidableProbeEntity h3 = newHardCollidableProbe(23, unit);
        HardCollidableProbeEntity h4 = newHardCollidableProbe(24, unit);
        secHard.add(h1); secHard.add(h2); secHard.add(h3);
        check(secHard.hasHardCollidable() && secHard.hardCollidableCount() == 3, "HardCollidable index must track 3 entities");
        seen.clear();
        secHard.forEachHardCollidableEntity(0, 0, 0, 2, 2, 2, e -> {
            seen.add(e.getId());
            if (e.getId() == 21) { secHard.remove(h1); secHard.add(h4); }
        });
        check(seen.equals(List.of(21, 22, 23)), "forEachHardCollidableEntity remove-A+add-D must visit [21,22,23], seen=" + seen);

        // 8. collectPushableEntities: (a) callback adding entities terminates in bounded steps, (b) callback removing self returns false without skipping B/C!
        EntitySection<Entity> secPushAdd = new EntitySection<>(Entity.class, Visibility.TICKING);
        PushProbeEntity pusher = newPushProbe(999, unit, null);
        AtomicInteger pushAddCount = new AtomicInteger(0);
        PushProbeEntity p1 = newPushProbe(31, unit, () -> {
            if (pushAddCount.incrementAndGet() > 20) throw new AssertionError("Infinite loop in collectPushableEntities on callback add!");
            try {
                secPushAdd.add(newPushProbe(nextId.incrementAndGet(), unit, null));
            } catch (Exception ex) { throw new RuntimeException(ex); }
            return true;
        });
        PushProbeEntity p2 = newPushProbe(32, unit, () -> {
            if (pushAddCount.incrementAndGet() > 20) throw new AssertionError("Infinite loop in collectPushableEntities on callback add!");
            try {
                secPushAdd.add(newPushProbe(nextId.incrementAndGet(), unit, null));
            } catch (Exception ex) { throw new RuntimeException(ex); }
            return true;
        });
        secPushAdd.add(p1); secPushAdd.add(p2);
        ArrayList<Entity> pushedAddOut = secPushAdd.collectPushableEntities(pusher, true, false, 0L, 0, 0, 0, 2, 2, 2, null);
        check(pushedAddOut != null && pushedAddOut.size() == 2 && pushedAddOut.get(0) == p1 && pushedAddOut.get(1) == p2,
                "collectPushableEntities where callback adds entities must terminate on original snapshot [p1,p2], got=" + pushedAddOut);

        EntitySection<Entity> secPushRem = new EntitySection<>(Entity.class, Visibility.TICKING);
        PushProbeEntity[] r1Ref = new PushProbeEntity[1];
        PushProbeEntity r1 = newPushProbe(41, unit, () -> {
            secPushRem.remove(r1Ref[0]);
            return false; // removes A and returns false -> B and C must STILL be collected with zero IOOBE!
        });
        r1Ref[0] = r1;
        PushProbeEntity r2 = newPushProbe(42, unit, () -> true);
        PushProbeEntity r3 = newPushProbe(43, unit, () -> true);
        secPushRem.add(r1); secPushRem.add(r2); secPushRem.add(r3);
        ArrayList<Entity> pushedRemOut = secPushRem.collectPushableEntities(pusher, true, false, 0L, 0, 0, 0, 2, 2, 2, null);
        check(pushedRemOut != null && pushedRemOut.size() == 2 && pushedRemOut.get(0) == r2 && pushedRemOut.get(1) == r3,
                "collectPushableEntities where A removes itself & returns false must still visit [r2,r3], got=" + pushedRemOut);

        // The specialized NO_SPECTATORS scan must also survive a mutating output list.
        List<Entity> visible = new ArrayList<>() {
            @Override public boolean add(Entity e) {
                if (e == r2) secPushRem.remove(r2);
                return super.add(e);
            }
        };
        secPushRem.collectMatchingEntities(null, 0, 0, 0, 2, 2, 2, net.minecraft.world.entity.EntitySelector.NO_SPECTATORS, visible);
        check(visible.size() == 2 && visible.get(0) == r2 && visible.get(1) == r3,
                "NO_SPECTATORS must still visit r3 when the output list removes r2");
    }

    private static final class HardCollidableProbeEntity extends Entity {
        int probeId;
        HardCollidableProbeEntity() { super(null, null); }
        @Override public int getId() { return probeId; }
        @Override public boolean canBeCollidedWith(Entity entity) { return true; }
        @Override public String toString() { return "HardProbe(" + probeId + ")"; }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override public boolean hurtServer(ServerLevel level, net.minecraft.world.damagesource.DamageSource s, float f) { return false; }
        @Override protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput i) {}
        @Override protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput o) {}
    }

    private static HardCollidableProbeEntity newHardCollidableProbe(int id, AABB box) throws Exception {
        HardCollidableProbeEntity e = (HardCollidableProbeEntity) UNSAFE.allocateInstance(HardCollidableProbeEntity.class);
        e.probeId = id;
        e.setBoundingBox(box);
        return e;
    }

    private static final class PushProbeEntity extends Entity {
        int probeId;
        java.util.function.BooleanSupplier onCanCollide;
        PushProbeEntity() { super(null, null); }
        @Override public int getId() { return probeId; }
        @Override public boolean isSpectator() { return false; }
        @Override public boolean canCollideWithBukkit(Entity entity) {
            return onCanCollide != null ? onCanCollide.getAsBoolean() : true;
        }
        @Override public String toString() { return "PushProbe(" + probeId + ")"; }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override public boolean hurtServer(ServerLevel level, net.minecraft.world.damagesource.DamageSource s, float f) { return false; }
        @Override protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput i) {}
        @Override protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput o) {}
    }

    private static PushProbeEntity newPushProbe(int id, AABB box, java.util.function.BooleanSupplier onCanCollide) throws Exception {
        PushProbeEntity e = (PushProbeEntity) UNSAFE.allocateInstance(PushProbeEntity.class);
        // allocateInstance skips Entity's initializer. Populate the pushable index using the real class flags.
        Field cache = Entity.class.getDeclaredField("PILLOW_PUSHABLE_FLAGS");
        cache.setAccessible(true);
        Field flags = Entity.class.getDeclaredField("pillowPushableFlags");
        flags.setAccessible(true);
        flags.set(e, ((ClassValue<?>) cache.get(null)).get(e.getClass()));
        e.probeId = id;
        e.setBoundingBox(box);
        e.onCanCollide = onCanCollide;
        return e;
    }

    // 11. GoalSelector: direct removal of STILL-RUNNING WrappedGoal via getAvailableGoals(),
    //     lockedFlags cleanup allowing replacement goal, and addOrGet() cache invalidation
    private static void verifyGoalSelectorGuardsAndMutators() {
        // Test A: Direct removal of STILL-RUNNING WrappedGoal in goalCleanup (NOT removeGoal()!) + lockedFlags cleanup!
        GoalSelector cleanupSel = new GoalSelector();
        AtomicInteger g2ContinueCalls = new AtomicInteger();
        AtomicInteger g3Starts = new AtomicInteger();
        Goal g2 = new Goal() {
            { setFlags(EnumSet.of(Goal.Flag.MOVE)); }
            @Override public boolean isInterruptable() { return false; }
            @Override public boolean canUse() { return true; }
            @Override public boolean canContinueToUse() { g2ContinueCalls.incrementAndGet(); return true; }
        };
        Goal g3 = new Goal() {
            { setFlags(EnumSet.of(Goal.Flag.MOVE)); }
            @Override public boolean canUse() { return true; }
            @Override public void start() { g3Starts.incrementAndGet(); }
        };
        WrappedGoal[] w2Ref = new WrappedGoal[1];
        boolean[] g1Continue = {true};
        Goal g1 = new Goal() {
            @Override public boolean canUse() { return true; }
            @Override public boolean canContinueToUse() { return g1Continue[0]; }
            @Override public void stop() {
                // Direct removal via getAvailableGoals() while w2 is STILL RUNNING!
                cleanupSel.getAvailableGoals().remove(w2Ref[0]);
                check(w2Ref[0].isRunning(), "Precondition: w2 MUST still have isRunning()==true right after direct removal!");
            }
        };
        cleanupSel.addGoal(0, g1);
        cleanupSel.addGoal(1, g2);
        cleanupSel.addGoal(5, g3); // Lower priority MOVE goal blocked while g2 holds MOVE
        for (WrappedGoal w : cleanupSel.getAvailableGoals()) {
            if (w.getGoal() == g2) w2Ref[0] = w;
        }
        cleanupSel.tick(); // starts g1 and g2; g3 blocked by g2's uninterruptable MOVE lock
        check(w2Ref[0].isRunning() && g3Starts.get() == 0, "g2 must be running and blocking g3");

        g1Continue[0] = false;
        g2ContinueCalls.set(0);
        cleanupSel.tick(); // g1 stops -> directly removes still-running w2 -> g2.canContinueToUse() skipped AND g3 MUST start!
        check(w2Ref[0].isRunning(), "Directly removed w2 was never stopped (isRunning()==true)");
        check(g2ContinueCalls.get() == 0, "Directly removed still-running w2 must NOT have canContinueToUse() called in goalCleanup");
        check(g3Starts.get() == 1,
                "Replacement goal g3 sharing Goal.Flag.MOVE MUST start after still-running w2 was directly removed (lockedFlags cleared!)");

        // Test B: Direct removal of STILL-RUNNING WrappedGoal during tickRunningGoals!
        GoalSelector tickSel = new GoalSelector();
        AtomicInteger t2Ticks = new AtomicInteger();
        Goal t2 = new Goal() {
            @Override public boolean canUse() { return true; }
            @Override public boolean requiresUpdateEveryTick() { return true; }
            @Override public void tick() { t2Ticks.incrementAndGet(); }
        };
        WrappedGoal[] wt2Ref = new WrappedGoal[1];
        Goal t1 = new Goal() {
            @Override public boolean canUse() { return true; }
            @Override public boolean requiresUpdateEveryTick() { return true; }
            @Override public void tick() {
                tickSel.getAvailableGoals().remove(wt2Ref[0]);
                check(wt2Ref[0].isRunning(), "Precondition: wt2 MUST still be running right after direct removal!");
            }
        };
        tickSel.addGoal(1, t1);
        tickSel.addGoal(2, t2);
        for (WrappedGoal w : tickSel.getAvailableGoals()) {
            if (w.getGoal() == t2) wt2Ref[0] = w;
        }
        tickSel.tick();
        check(t2Ticks.get() == 0, "Directly removed still-running wt2 must NOT be ticked in tickRunningGoals");

        // Test C: fastutil mutators on availableGoals INCLUDING addOrGet()!
        GoalSelector mutSel = new GoalSelector();
        List<String> order = new ArrayList<>();
        Goal ga = new Goal() { @Override public boolean canUse() { return true; } @Override public boolean requiresUpdateEveryTick() { return true; } @Override public void tick() { order.add("A"); } };
        Goal gb = new Goal() { @Override public boolean canUse() { return true; } @Override public boolean requiresUpdateEveryTick() { return true; } @Override public void tick() { order.add("B"); } };
        Goal gc = new Goal() { @Override public boolean canUse() { return true; } @Override public boolean requiresUpdateEveryTick() { return true; } @Override public void tick() { order.add("C"); } };
        Goal gd = new Goal() { @Override public boolean canUse() { return true; } @Override public boolean requiresUpdateEveryTick() { return true; } @Override public void tick() { order.add("D"); } };
        mutSel.addGoal(1, ga);
        mutSel.addGoal(2, gb);
        mutSel.addGoal(3, gc);
        mutSel.tick();
        check(order.equals(List.of("A", "B", "C")), "Initial order must be A,B,C, got " + order);

        ObjectLinkedOpenHashSet<WrappedGoal> set = (ObjectLinkedOpenHashSet<WrappedGoal>) mutSel.getAvailableGoals();
        // Test addOrGet() cache invalidation (fastutil inserts without calling add()!)
        set.addOrGet(new WrappedGoal(4, gd));
        order.clear();
        mutSel.tick(); // starts D and ticks A,B,C,D!
        check(order.equals(List.of("A", "B", "C", "D")), "addOrGet() must invalidate goalsCache, got " + order);
        set.removeLast(); // remove D back out

        WrappedGoal wa = set.first();
        WrappedGoal wc = set.last();
        set.addAndMoveToFirst(wc);
        order.clear();
        mutSel.tickRunningGoals(true);
        check(order.equals(List.of("C", "A", "B")), "addAndMoveToFirst must invalidate goalsCache, got " + order);

        set.addAndMoveToLast(wc);
        order.clear();
        mutSel.tickRunningGoals(true);
        check(order.equals(List.of("A", "B", "C")), "addAndMoveToLast must invalidate goalsCache, got " + order);

        set.removeFirst();
        order.clear();
        mutSel.tickRunningGoals(true);
        check(order.equals(List.of("B", "C")), "removeFirst must invalidate goalsCache, got " + order);

        set.removeLast();
        order.clear();
        mutSel.tickRunningGoals(true);
        check(order.equals(List.of("B")), "removeLast must invalidate goalsCache, got " + order);

        set.add(wa);
        mutSel.tick();
        var itFrom = set.iterator(set.first());
        check(itFrom.hasNext(), "iterator(fromElement) must have next");
        itFrom.next();
        itFrom.remove();
        order.clear();
        mutSel.tickRunningGoals(true);
        check(order.equals(List.of("B")), "iterator(fromElement).remove() must invalidate goalsCache, got " + order);
    }

    // 12. BlockScanUtils: SingleValuePalette, SEPARATE same-palette row refresh, SEPARATE palette-growth, and flat-array path
    private static void verifyBlockScanUtilsMutationSafety() throws Exception {
        Class<?> scanUtilsClass;
        Class<?> consumerClass;
        Method findInSection;
        Object contContinue;
        try {
            scanUtilsClass = Class.forName("net.minecraft.world.level.blockscan.BlockScanUtils");
            consumerClass = Class.forName("net.minecraft.world.level.blockscan.BlockStateConsumer");
            findInSection = scanUtilsClass.getMethod("findBlocksInSection",
                    LevelChunkSection.class, BlockPos.class,
                    int.class, int.class, int.class, int.class, int.class, int.class,
                    java.util.function.Predicate.class, consumerClass);
            contContinue = Class.forName("net.minecraft.util.Continuation").getField("CONTINUE").get(null);
        } catch (ClassNotFoundException ignored) {
            // MC 26.2 does not have BlockScanUtils / Continuation
            return;
        }
        java.util.function.Function<java.util.function.BiConsumer<BlockPos, BlockState>, Object> wrapConsumer =
                cb -> Proxy.newProxyInstance(consumerClass.getClassLoader(), new Class<?>[]{consumerClass},
                        (proxy, method, args) -> {
                            if (args != null && args.length == 2 && args[0] instanceof BlockPos p && args[1] instanceof BlockState s) {
                                cb.accept(p, s);
                                return contContinue;
                            }
                            return null;
                        });
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);

        // Case 1: SingleValuePalette mutated mid-scan
        PalettedContainer<BlockState> singleContainer = new PalettedContainer<>(Blocks.STONE.defaultBlockState(), strategy);
        LevelChunkSection singleSec = new LevelChunkSection(singleContainer, null);
        check(singleSec.getSingleBlockState() == Blocks.STONE.defaultBlockState(), "Expected SingleValuePalette");
        List<BlockPos> visitedSingle = new ArrayList<>();
        findInSection.invoke(null, singleSec, BlockPos.ZERO, 0, 0, 0, 3, 0, 0,
                (java.util.function.Predicate<BlockState>) bs -> bs.is(Blocks.STONE),
                wrapConsumer.apply((pos, bs) -> {
                    visitedSingle.add(pos.immutable());
                    if (pos.getX() == 0) {
                        singleSec.setBlockState(1, 0, 0, Blocks.AIR.defaultBlockState(), false);
                    }
                }));
        check(visitedSingle.equals(List.of(new BlockPos(0, 0, 0), new BlockPos(2, 0, 0), new BlockPos(3, 0, 0))),
                "SingleValuePalette scan must observe consumer mutation at (1,0,0), got " + visitedSingle);

        // Case 2a (SEPARATE): 4-bit SWAR row scan with SAME-PALETTE mutation ONLY (palSize MUST NOT change -> tests row refresh!)
        PalettedContainer<BlockState> samePalContainer = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        LevelChunkSection samePalSec = new LevelChunkSection(samePalContainer, null);
        samePalSec.setBlockState(0, 0, 0, Blocks.STONE.defaultBlockState(), false);
        samePalSec.setBlockState(1, 0, 0, Blocks.STONE.defaultBlockState(), false);
        samePalSec.setBlockState(2, 0, 0, Blocks.STONE.defaultBlockState(), false);
        samePalSec.setBlockState(4, 0, 0, Blocks.DIRT.defaultBlockState(), false);
        int palSizeBefore = samePalContainer.fastPaletteSize();
        List<BlockPos> visitedSamePal = new ArrayList<>();
        findInSection.invoke(null, samePalSec, BlockPos.ZERO, 0, 0, 0, 4, 0, 0,
                (java.util.function.Predicate<BlockState>) bs -> bs.is(Blocks.STONE),
                wrapConsumer.apply((pos, bs) -> {
                    visitedSamePal.add(pos.immutable());
                    if (pos.getX() == 0) {
                        // Mutate (1,0,0) to existing palette entry DIRT (no palette growth!)
                        samePalSec.setBlockState(1, 0, 0, Blocks.DIRT.defaultBlockState(), false);
                    }
                }));
        check(samePalContainer.fastPaletteSize() == palSizeBefore, "Same-palette test must NOT grow palette");
        check(visitedSamePal.equals(List.of(new BlockPos(0, 0, 0), new BlockPos(2, 0, 0))),
                "4-bit SWAR same-palette row refresh must observe mutation at (1,0,0), got " + visitedSamePal);

        // Case 2b (SEPARATE): 4-bit SWAR row scan with PALETTE-GROWTH mutation
        PalettedContainer<BlockState> growPalContainer = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        LevelChunkSection growPalSec = new LevelChunkSection(growPalContainer, null);
        growPalSec.setBlockState(0, 0, 0, Blocks.STONE.defaultBlockState(), false);
        growPalSec.setBlockState(1, 0, 0, Blocks.STONE.defaultBlockState(), false);
        growPalSec.setBlockState(2, 0, 0, Blocks.STONE.defaultBlockState(), false);
        int palSizeGrowBefore = growPalContainer.fastPaletteSize();
        List<BlockPos> visitedGrowPal = new ArrayList<>();
        findInSection.invoke(null, growPalSec, BlockPos.ZERO, 0, 0, 0, 3, 0, 0,
                (java.util.function.Predicate<BlockState>) bs -> bs.is(Blocks.STONE),
                wrapConsumer.apply((pos, bs) -> {
                    visitedGrowPal.add(pos.immutable());
                    if (pos.getX() == 0) {
                        growPalSec.setBlockState(1, 0, 0, Blocks.GOLD_BLOCK.defaultBlockState(), false);
                    }
                }));
        check(growPalContainer.fastPaletteSize() > palSizeGrowBefore, "Palette-growth test must actually grow palette");
        check(visitedGrowPal.equals(List.of(new BlockPos(0, 0, 0), new BlockPos(2, 0, 0))),
                "4-bit SWAR palette-growth fallback must observe mutation at (1,0,0), got " + visitedGrowPal);

        // Case 3: Flat-array (short[4096]) path with in-place mutation AND flat->packed transition mid-scan!
        PalettedContainer<BlockState> flatContainer = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        LevelChunkSection flatSec = new LevelChunkSection(flatContainer, null);
        flatSec.enableFlatStaging();
        flatSec.setBlockState(0, 0, 0, Blocks.STONE.defaultBlockState(), false);
        flatSec.setBlockState(1, 0, 0, Blocks.STONE.defaultBlockState(), false);
        flatSec.setBlockState(2, 0, 0, Blocks.STONE.defaultBlockState(), false);
        flatSec.setBlockState(3, 0, 0, Blocks.STONE.defaultBlockState(), false);
        check(flatSec.getFlatIdsOrNull() != null, "Expected active flat short[4096] staging array");
        List<BlockPos> visitedFlat = new ArrayList<>();
        findInSection.invoke(null, flatSec, BlockPos.ZERO, 0, 0, 0, 3, 0, 0,
                (java.util.function.Predicate<BlockState>) bs -> bs.is(Blocks.STONE),
                wrapConsumer.apply((pos, bs) -> {
                    visitedFlat.add(pos.immutable());
                    if (pos.getX() == 0) {
                        flatSec.setBlockState(1, 0, 0, Blocks.DIRT.defaultBlockState(), false);
                        // Force packing out of flat array mid-scan via getStates()!
                        flatSec.getStates();
                        check(flatSec.getFlatIdsOrNull() == null, "getStates() must pack flat array");
                        flatSec.setBlockState(2, 0, 0, Blocks.GOLD_BLOCK.defaultBlockState(), false);
                    }
                }));
        check(visitedFlat.equals(List.of(new BlockPos(0, 0, 0), new BlockPos(3, 0, 0))),
                "Flat-array scan must observe mutations and flat->packed transition, got " + visitedFlat);
    }

    // 13. ClassInstanceMultiMap unmodifiable raw views
    private static void verifyClassInstanceMultiMapUnmodifiableRaw() {
        ClassInstanceMultiMap<Number> map = new ClassInstanceMultiMap<>(Number.class);
        map.add(1);
        map.add(2L);
        List<Number> allRaw = map.getAllInstancesRaw();
        List<Integer> intRaw = map.findRaw(Integer.class);
        check(allRaw.size() == 2 && intRaw.size() == 1 && intRaw.get(0) == 1, "Raw views must expose live elements");

        boolean threwAll = false;
        try { allRaw.clear(); } catch (UnsupportedOperationException e) { threwAll = true; }
        check(threwAll, "getAllInstancesRaw() must reject external mutation");

        boolean threwFind = false;
        try { intRaw.add(99); } catch (UnsupportedOperationException e) { threwFind = true; }
        check(threwFind, "findRaw() must reject external mutation");

        map.add(3);
        check(allRaw.size() == 3 && intRaw.size() == 2, "Unmodifiable views must stay live across internal add()");
    }

    // 14. FireBlock.checkBurnOut preserves RNG draw when burnOdds == 0
    private static void verifyFireBlockRngParity() throws Exception {
        Level stoneLevel = (Level) UNSAFE.allocateInstance(stoneLevelClass());
        AtomicInteger rngDraws = new AtomicInteger();
        RandomSource countingRng = new net.minecraft.world.level.levelgen.LegacyRandomSource(12345L) {
            @Override public int nextInt(int bound) {
                rngDraws.incrementAndGet();
                return super.nextInt(bound);
            }
        };

        FireBlock fire = (FireBlock) Blocks.FIRE;
        Method checkBurnOut = FireBlock.class.getDeclaredMethod("checkBurnOut", Level.class, BlockPos.class, int.class, RandomSource.class, int.class, BlockPos.class);
        checkBurnOut.setAccessible(true);
        checkBurnOut.invoke(fire, stoneLevel, BlockPos.ZERO, 300, countingRng, 0, BlockPos.ZERO);
        check(rngDraws.get() == 1, "FireBlock.checkBurnOut must still draw from RandomSource when burnOdds==0, got " + rngDraws.get());
    }

    // 15. ServerExplosion: post-TNTPrimeEvent block replacement & ±30M world bounds check
    private static void verifyServerExplosionAuditFixes() throws Exception {
        // Part A: ±30M bounds check in calculateExplodedPositions()
        ServerLevel boundsLevel = newStubLevel();
        stub(boundsLevel).onGetBlockState = pos -> {
            if (pos.getX() < -30000000 || pos.getX() >= 30000000 || pos.getZ() < -30000000 || pos.getZ() >= 30000000) {
                throw new AssertionError("ServerExplosion queried block outside ±30M bounds: " + pos);
            }
        };

        net.minecraft.world.damagesource.DamageSource dummyDmg =
                (net.minecraft.world.damagesource.DamageSource) UNSAFE.allocateInstance(net.minecraft.world.damagesource.DamageSource.class);
        ServerExplosion edgeExplosion = new ServerExplosion(
                boundsLevel, null, dummyDmg, new ExplosionDamageCalculator(),
                new Vec3(29999999.5, 64.0, 0.5), 4.0F, false, Explosion.BlockInteraction.DESTROY);
        Method calcPos = ServerExplosion.class.getDeclaredMethod("calculateExplodedPositions");
        calcPos.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<BlockPos> exploded = (List<BlockPos>) calcPos.invoke(edgeExplosion);
        check(!exploded.isEmpty(), "Explosion at x=29999999.5 must hit in-bounds blocks");
        for (BlockPos bp : exploded) {
            check(bp.getX() >= -30000000 && bp.getX() < 30000000 && bp.getZ() >= -30000000 && bp.getZ() < 30000000,
                    "Explosion returned out-of-±30M-bounds BlockPos: " + bp);
        }

        // Part B: Post-TNTPrimeEvent block replacement -> must re-read live blockstate and NOT prime stale TNT!
        HandlerList.unregisterAll();
        try {
            AtomicBoolean primedEntitySpawned = new AtomicBoolean(false);
            ServerLevel tntLevel = newStubLevel();
            stub(tntLevel).onAddEntity = entity -> {
                primedEntitySpawned.set(true);
                return true;
            };
            BlockPos tntPos = new BlockPos(0, 64, 0);
            stub(tntLevel).blocks.put(tntPos, Blocks.TNT.defaultBlockState());

            AtomicBoolean primeEventFired = new AtomicBoolean(false);
            registerListener(TNTPrimeEvent.class, e -> {
                primeEventFired.set(true);
                // Replace TNT with BEDROCK/OBSIDIAN/AIR during TNTPrimeEvent (without cancelling)!
                stub(tntLevel).blocks.put(tntPos, Blocks.AIR.defaultBlockState());
            });

            ServerExplosion tntExp = new ServerExplosion(
                    tntLevel, null, dummyDmg, new ExplosionDamageCalculator(),
                    new Vec3(0.5, 64.5, 0.5), 4.0F, false, Explosion.BlockInteraction.DESTROY);
            Method interact = ServerExplosion.class.getDeclaredMethod("interactWithBlocks", List.class);
            interact.setAccessible(true);
            List<BlockPos> targets = new ArrayList<>();
            targets.add(tntPos);
            interact.invoke(tntExp, targets);

            check(primeEventFired.get(), "TNTPrimeEvent must fire for TNT block");
            check(!primedEntitySpawned.get(),
                    "Replacing TNT block during TNTPrimeEvent must NOT execute stale TntBlock.onExplosionHit / spawn PrimedTnt!");
        } finally {
            HandlerList.unregisterAll();
        }
    }

    // 16. CraftEntity cross-world teleportAsync: distinct yaw (123.5f) vs pitch (-45.25f) in TeleportTransition
    private static void verifyCraftEntityCrossWorldTeleportYawPitch() throws Exception {
        UUID srcUid = UUID.randomUUID();
        UUID dstUid = UUID.randomUUID();

        ServerLevel srcLevel = newStubLevel();
        ServerLevel dstLevel = newStubLevel();

        // Allocate StubCraftWorld via Unsafe to avoid CraftWorld constructor side effects
        StubCraftWorld srcW = (StubCraftWorld) UNSAFE.allocateInstance(StubCraftWorld.class);
        srcW.uid = srcUid;
        StubCraftWorld dstW = (StubCraftWorld) UNSAFE.allocateInstance(StubCraftWorld.class);
        dstW.uid = dstUid;
        Field cwWorldF = CraftWorld.class.getDeclaredField("world");
        cwWorldF.setAccessible(true);
        cwWorldF.set(srcW, srcLevel);
        cwWorldF.set(dstW, dstLevel);
        @SuppressWarnings("unchecked")
        Map<String, org.bukkit.World> worldsMap = (Map<String, org.bukkit.World>) getField(CraftServer.class, "worlds").get(STUB_SERVER);
        worldsMap.put("src_tp_audit", srcW);
        worldsMap.put("dst_tp_audit", dstW);
        try {
            AtomicReference<TeleportTransition> captured = new AtomicReference<>();
            Entity fakeEntity = (Entity) UNSAFE.allocateInstance(TeleportCaptureEntity.class);
            ((TeleportCaptureEntity) fakeEntity).captured = captured;
            Field levelF = Entity.class.getDeclaredField("level");
            levelF.setAccessible(true);
            levelF.set(fakeEntity, srcLevel);
            Field worldF = Level.class.getDeclaredField("world");
            worldF.setAccessible(true);
            worldF.set(srcLevel, srcW);
            worldF.set(dstLevel, dstW);

            CraftEntity ce = (CraftEntity) UNSAFE.allocateInstance(StubCraftEntity.class);
            Field ceServerF = CraftEntity.class.getDeclaredField("server");
            ceServerF.setAccessible(true);
            ceServerF.set(ce, STUB_SERVER);
            Field ceEntityF = CraftEntity.class.getDeclaredField("entity");
            ceEntityF.setAccessible(true);
            ceEntityF.set(ce, fakeEntity);

            Location target = new Location(dstW, 10.0, 70.0, 20.0, 123.5f, -45.25f);
            Method perfTp = CraftEntity.class.getDeclaredMethod(
                    "performTeleportAsyncMainThread", Location.class, PlayerTeleportEvent.TeleportCause.class);
            perfTp.setAccessible(true);
            boolean ok = (boolean) perfTp.invoke(ce, target, PlayerTeleportEvent.TeleportCause.PLUGIN);
            check(ok && captured.get() != null, "Cross-world performTeleportAsyncMainThread must invoke entity.teleport(TeleportTransition)");
            check(captured.get().yRot() == 123.5f && captured.get().xRot() == -45.25f,
                    "TeleportTransition yaw/pitch mismatch (swapped?): yRot=" + captured.get().yRot() + " xRot=" + captured.get().xRot());
        } finally {
            worldsMap.remove("src_tp_audit");
            worldsMap.remove("dst_tp_audit");
        }
    }

    private static Field getField(Class<?> cls, String name) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static final class StubCraftWorld extends CraftWorld {
        UUID uid;
        StubCraftWorld(ServerLevel level, UUID uid) throws Exception {
            super(level, null, null, null);
            this.uid = uid;
        }
        @Override public UUID getUID() { return uid; }
        @Override public boolean equals(Object other) { return this == other; }
        @Override public int hashCode() { return uid.hashCode(); }
    }

    private static final class StubCraftEntity extends CraftEntity {
        StubCraftEntity() { super(null, null); }
    }

    private static final class TeleportCaptureEntity extends Entity {
        AtomicReference<TeleportTransition> captured;
        TeleportCaptureEntity() { super(null, null); }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override public boolean hurtServer(ServerLevel l, net.minecraft.world.damagesource.DamageSource s, float f) { return false; }
        @Override protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput i) {}
        @Override protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput o) {}
        @Override public boolean isVehicle() { return false; }
        @Override public void stopRiding() {}
        @Override public Entity teleport(TeleportTransition transition) {
            captured.set(transition);
            return this;
        }
    }

    // 17. BrewingStandBlockEntity.serverTick: re-reads live entity.items after BrewingStandFuelEvent for HAS_BOTTLE mask
    private static void verifyBrewingStandItemsReplacement() throws Exception {
        HandlerList.unregisterAll();
        try {
            ServerLevel brewLevel = newStubLevel();
            BlockPos pos = new BlockPos(0, 64, 0);
            BlockState standState = Blocks.BREWING_STAND.defaultBlockState();
            BrewingStandBlockEntity stand = createBrewingStandCompat(pos, standState);
            stand.setLevel(brewLevel);
            stand.fuel = 0;
            stand.brewTime = 0;

            ItemStack fuelStack = new ItemStack(Items.BLAZE_POWDER, 1);
            attachBrewingFuelCompat(fuelStack);

            Field itemsF = BrewingStandBlockEntity.class.getDeclaredField("items");
            itemsF.setAccessible(true);
            NonNullList<ItemStack> oldItems = NonNullList.withSize(5, ItemStack.EMPTY);
            oldItems.set(1, new ItemStack(Items.POTION, 1)); // old mask = 0b010 (slot 1 only)
            oldItems.set(4, fuelStack);
            itemsF.set(stand, oldItems);

            NonNullList<ItemStack> newItems = NonNullList.withSize(5, ItemStack.EMPTY);
            newItems.set(0, new ItemStack(Items.POTION, 1));
            newItems.set(2, new ItemStack(Items.POTION, 1)); // new mask = 0b101 (slots 0 & 2!)
            newItems.set(4, ItemStack.EMPTY);

            AtomicBoolean eventFired = new AtomicBoolean(false);
            registerListener(BrewingStandFuelEvent.class, e -> {
                eventFired.set(true);
                try {
                    itemsF.set(stand, newItems);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });

            BrewingStandBlockEntity.serverTick(brewLevel, pos, standState, stand);
            check(eventFired.get(), "BrewingStandFuelEvent must fire");
            BlockState updated = stub(brewLevel).lastSetBlock.get();
            check(updated != null, "BrewingStand must update HAS_BOTTLE block state");
            check(updated.getValue(BrewingStandBlock.HAS_BOTTLE[0])
                    && !updated.getValue(BrewingStandBlock.HAS_BOTTLE[1])
                    && updated.getValue(BrewingStandBlock.HAS_BOTTLE[2]),
                    "BrewingStand HAS_BOTTLE must reflect replaced live entity.items (T,F,T), got " + updated);
        } finally {
            HandlerList.unregisterAll();
        }
    }

    // 18. PoiManager: pruned chunks in findClosestNWithType / findClosestWithType / find still unpack via ensureSquareUnpacked
    private static void verifyPoiManagerPrunedChunkUnpacking() throws Exception {
        Path tmpDir = Files.createTempDirectory("pillow-poi-audit");
        try {
            LevelHeightAccessor height = LevelHeightAccessor.create(-64, 384);
            RegionStorageInfo info = new RegionStorageInfo("audit", Level.OVERWORLD, "poi");
            PoiManager poi = createPoiManagerCompat(info, tmpDir, height);
            try {
                Field loadedChunksF = SectionStorage.class.getDeclaredField("loadedChunks");
                loadedChunksF.setAccessible(true);
                LongSet loaded = (LongSet) loadedChunksF.get(poi);

                // Put a matching POI right at (0, 64, 0) in chunk (0, 0)
                Holder<net.minecraft.world.entity.ai.village.poi.PoiType> home = resolvePoiTypeCompat(PoiTypes.HOME);
                poi.add(new BlockPos(0, 64, 0), home);

                // Query radius=32 (j = 32/16 + 1 = 3 -> chunks [-3..+3] x [-3..+3]).
                // Chunk (3, 3) has minChunkDistSq2D = 48^2 + 48^2 = 4608 > 32^2 = 1024 AND ring=3 is pruned by limit=1!
                var res = poi.findClosestNWithType(h -> h.equals(home), new BlockPos(0, 64, 0), 32, PoiManager.Occupancy.ANY, 1);
                check(res.size() == 1 && res.get(0).getSecond().equals(new BlockPos(0, 64, 0)),
                        "findClosestNWithType must find POI at (0,64,0)");
                check(loaded.contains(ChunkPos.pack(3, 3)) && loaded.contains(ChunkPos.pack(-3, -3)),
                        "findClosestNWithType must still unpack pruned outer chunks (3,3) and (-3,-3)!");

                // Also test findClosestWithType at a fresh center (160, 64, 160) -> chunk (10, 10), radius=32 -> pruned corner (13, 13)
                poi.add(new BlockPos(160, 64, 160), home);
                var res2 = poi.findClosestWithType(h -> h.equals(home), new BlockPos(160, 64, 160), 32, PoiManager.Occupancy.ANY);
                check(res2.isPresent() && loaded.contains(ChunkPos.pack(13, 13)),
                        "findClosestWithType must unpack pruned outer chunk (13,13)!");

                // Also test find() at a fresh center (320, 64, 320) -> chunk (20, 20), radius=32 -> corner (17, 17) is BEFORE (20, 20) and pruned by minChunkDistSq2D!
                var res3 = poi.find(h -> h.equals(home), p -> true, new BlockPos(320, 64, 320), 32, PoiManager.Occupancy.ANY);
                check(res3.isEmpty() && loaded.contains(ChunkPos.pack(17, 17)),
                        "find() must unpack corner chunk (17,17) even when pruned by minChunkDistSq2D!");
            } finally {
                poi.close();
            }
        } finally {
            try (var s = Files.walk(tmpDir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static PoiManager createPoiManagerCompat(RegionStorageInfo info, Path tmpDir, LevelHeightAccessor height) throws Exception {
        RegistryAccess regAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        for (Constructor<?> ctor : PoiManager.class.getConstructors()) {
            if (ctor.getParameterCount() == 7) {
                var reporter = new net.minecraft.world.level.chunk.storage.ChunkIOErrorReporter() {
                    @Override public void reportChunkLoadFailure(Throwable t, RegionStorageInfo s, ChunkPos p) {}
                    @Override public void reportChunkSaveFailure(Throwable t, RegionStorageInfo s, ChunkPos p) {}
                };
                return (PoiManager) ctor.newInstance(info, tmpDir, null, true, regAccess, reporter, height);
            }
            if (ctor.getParameterCount() == 6) {
                return (PoiManager) ctor.newInstance(info, tmpDir, null, true, regAccess, newStubLevel());
            }
        }
        throw new AssertionError("No matching PoiManager constructor found");
    }

    @SuppressWarnings("unchecked")
    private static Holder<net.minecraft.world.entity.ai.village.poi.PoiType> resolvePoiTypeCompat(Object raw) {
        if (raw instanceof Holder<?> h) {
            return (Holder<net.minecraft.world.entity.ai.village.poi.PoiType>) h;
        }
        return BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(
                (ResourceKey<net.minecraft.world.entity.ai.village.poi.PoiType>) raw);
    }

    // 19. TemptGoal: apply the 10x cap only for finite visibility and the unit bound for empty equipment.
    private static void verifyTemptGoalRangeCap() throws Exception {
        ServerLevel level = newStubLevel();

        Mob mob = (Mob) UNSAFE.allocateInstance(net.minecraft.world.entity.animal.cow.Cow.class);
        Field posF = Entity.class.getDeclaredField("position");
        posF.setAccessible(true);
        posF.set(mob, new Vec3(0.0, 64.0, 0.0));
        Field typeF = Entity.class.getDeclaredField("type");
        typeF.setAccessible(true);
        EntityType<?> cowType = entityTypeCompat("COW");
        typeF.set(mob, cowType);

        // Allocate an exact ServerPlayer (so candidate.getClass() == ServerPlayer.class!)
        ServerPlayer player = (ServerPlayer) UNSAFE.allocateInstance(ServerPlayer.class);
        EntityEquipment playerEq = new EntityEquipment();
        // Give player WHEAT in main hand AND (on 26.3+) a helmet with MOB_VISIBILITY = 6.0F for COW!
        playerEq.set(EquipmentSlot.MAINHAND, new ItemStack(Items.WHEAT, 1));
        ItemStack visHelmet = new ItemStack(Items.LEATHER_HELMET, 1);
        visHelmet.set(DataComponents.EQUIPPABLE, Equippable.builder(EquipmentSlot.HEAD).build());
        boolean hasMobVisibility = setMobVisibilityCompat(visHelmet, HolderSet.direct(cowType.builtInRegistryHolder()), 6.0F);
        playerEq.set(EquipmentSlot.HEAD, visHelmet);

        Field eqF = LivingEntity.class.getDeclaredField("equipment");
        eqF.setAccessible(true);
        eqF.set(player, playerEq);
        Field invF = Player.class.getDeclaredField("inventory");
        invF.setAccessible(true);
        // Set player.inventory so getMainHandItem() / getItemBySlot() work seamlessly!
        net.minecraft.world.entity.player.Inventory inv = (net.minecraft.world.entity.player.Inventory) UNSAFE.allocateInstance(
                net.minecraft.world.entity.player.Inventory.class);
        Field invItemsF = net.minecraft.world.entity.player.Inventory.class.getDeclaredField("items");
        invItemsF.setAccessible(true);
        NonNullList<ItemStack> hotbar = NonNullList.withSize(36, ItemStack.EMPTY);
        hotbar.set(0, new ItemStack(Items.WHEAT, 1));
        invItemsF.set(inv, hotbar);
        Field invEqF = net.minecraft.world.entity.player.Inventory.class.getDeclaredField("equipment");
        invEqF.setAccessible(true);
        invEqF.set(inv, playerEq);
        invF.set(player, inv);

        // Make canBeSeenByAnyone() return true (!isSpectator() && isAlive()) -> set health > 0 and gameMode = SURVIVAL
        Field synchedF = Entity.class.getDeclaredField("entityData");
        synchedF.setAccessible(true);
        // ServerPlayer.canBeSeenByAnyone() checks !isSpectator() && isAlive():
        // Let's initialize gameMode and health cleanly via ServerPlayerGameMode + SynchedEntityData!
        net.minecraft.server.level.ServerPlayerGameMode gm = (net.minecraft.server.level.ServerPlayerGameMode) UNSAFE.allocateInstance(
                net.minecraft.server.level.ServerPlayerGameMode.class);
        Field gmModeF = net.minecraft.server.level.ServerPlayerGameMode.class.getDeclaredField("gameModeForPlayer");
        gmModeF.setAccessible(true);
        gmModeF.set(gm, net.minecraft.world.level.GameType.SURVIVAL);
        Field playerGmF = ServerPlayer.class.getDeclaredField("gameMode");
        playerGmF.setAccessible(true);
        playerGmF.set(player, gm);

        // Populate SynchedEntityData itemsById directly for sharedFlags (0) & health (20.0F)
        Field sharedFlagsF = Entity.class.getDeclaredField("DATA_SHARED_FLAGS_ID");
        sharedFlagsF.setAccessible(true);
        @SuppressWarnings("unchecked")
        var sharedFlagsKey = (net.minecraft.network.syncher.EntityDataAccessor<Byte>) sharedFlagsF.get(null);
        Field healthIdF = LivingEntity.class.getDeclaredField("DATA_HEALTH_ID");
        healthIdF.setAccessible(true);
        @SuppressWarnings("unchecked")
        var healthKey = (net.minecraft.network.syncher.EntityDataAccessor<Float>) healthIdF.get(null);
        var synchedData = (net.minecraft.network.syncher.SynchedEntityData) UNSAFE.allocateInstance(
                net.minecraft.network.syncher.SynchedEntityData.class);
        int maxDataId = Math.max(sharedFlagsKey.id(), healthKey.id()) + 1;
        net.minecraft.network.syncher.SynchedEntityData.DataItem<?>[] dataItems =
                new net.minecraft.network.syncher.SynchedEntityData.DataItem<?>[maxDataId];
        dataItems[sharedFlagsKey.id()] = new net.minecraft.network.syncher.SynchedEntityData.DataItem<>(sharedFlagsKey, (byte) 0);
        dataItems[healthKey.id()] = new net.minecraft.network.syncher.SynchedEntityData.DataItem<>(healthKey, 20.0F);
        Field itemsByIdF = net.minecraft.network.syncher.SynchedEntityData.class.getDeclaredField("itemsById");
        itemsByIdF.setAccessible(true);
        itemsByIdF.set(synchedData, dataItems);
        synchedF.set(player, synchedData);
        Field pLevelF = Entity.class.getDeclaredField("level");
        pLevelF.setAccessible(true);
        pLevelF.set(player, level);
        org.bukkit.craftbukkit.entity.CraftPlayer cp =
                (org.bukkit.craftbukkit.entity.CraftPlayer) UNSAFE.allocateInstance(org.bukkit.craftbukkit.entity.CraftPlayer.class);
        cp.setRealHealth(20.0D);
        Field bukkitEntF = Entity.class.getDeclaredField("bukkitEntity");
        bukkitEntF.setAccessible(true);
        bukkitEntF.set(player, cp);

        stub(level).stubPlayers.add(player);

        AtomicInteger predicateCalls = new AtomicInteger();
        Constructor<TemptGoal> tgCtor = TemptGoal.class.getDeclaredConstructor(
                Mob.class, double.class, java.util.function.Predicate.class, boolean.class, double.class);
        tgCtor.setAccessible(true);
        TemptGoal goal = tgCtor.newInstance(mob, 1.0D, (java.util.function.Predicate<ItemStack>) st -> {
            predicateCalls.incrementAndGet();
            return st.is(Items.WHEAT);
        }, false, 2.5D);
        Method findNearest = TemptGoal.class.getDeclaredMethod("findNearestTemptingPlayer", ServerLevel.class, double.class);
        findNearest.setAccessible(true);

        // Case 1: Equipped player at x=105 (> 10 * range=100) -> MUST be rejected BEFORE calling item predicate!
        posF.set(player, new Vec3(105.0, 64.0, 0.0));
        predicateCalls.set(0);
        Player farResult = (Player) findNearest.invoke(goal, level, 10.0D);
        check(farResult == null && predicateCalls.get() == 0,
                "TemptGoal must reject equipped ServerPlayer beyond 10*range BEFORE invoking item predicate! calls=" + predicateCalls.get());

        if (hasMobVisibility) {
            // Case 2: Equipped player at x=50 (between range=10 and 6*range=60) -> MUST be tempted via MOB_VISIBILITY=6.0!
            posF.set(player, new Vec3(50.0, 64.0, 0.0));
            predicateCalls.set(0);
            Player midResult = (Player) findNearest.invoke(goal, level, 10.0D);
            check(midResult == player && predicateCalls.get() > 0,
                    "TemptGoal must tempt equipped ServerPlayer at 50 blocks with MOB_VISIBILITY=6.0! matched=" + (midResult == player) + " calls=" + predicateCalls.get());

            posF.set(player, new Vec3(61.0, 64.0, 0.0));
            check(findNearest.invoke(goal, level, 10.0D) == null,
                    "TemptGoal must still enforce the actual 6x visibility range inside the 10x bound");
        }

        // Case 3 & 4: Unequipped ServerPlayer (real PlayerEquipment with empty hands/armor -> getNonEmptyEquipmentMask() == 0)
        // Must be capped at max(range, 2.0) BEFORE calling item predicate, and NOT rejected inside max(range, 2.0)!
        net.minecraft.world.entity.player.PlayerEquipment emptyPlayerEq = new net.minecraft.world.entity.player.PlayerEquipment(player);
        hotbar.set(0, ItemStack.EMPTY);
        eqF.set(player, emptyPlayerEq);
        invEqF.set(inv, emptyPlayerEq);
        check(player.getNonEmptyEquipmentMask() == 0, "Precondition: unequipped ServerPlayer must have nonEmptyEquipmentMask == 0");

        AtomicInteger unequipPredCalls = new AtomicInteger();
        TemptGoal anyItemGoal = tgCtor.newInstance(mob, 1.0D, (java.util.function.Predicate<ItemStack>) st -> {
            unequipPredCalls.incrementAndGet();
            return true; // Even a custom predicate that accepts empty hand must be bypassed past max(range, 2.0)!
        }, false, 2.5D);

        // At x=15 (> max(range=10, 2)=10, < 10*range=100) -> rejected BEFORE calling item predicate!
        posF.set(player, new Vec3(15.0, 64.0, 0.0));
        unequipPredCalls.set(0);
        Player unequipFar = (Player) findNearest.invoke(anyItemGoal, level, 10.0D);
        check(unequipFar == null && unequipPredCalls.get() == 0,
                "TemptGoal must reject unequipped ServerPlayer beyond max(range, 2) BEFORE item predicate! calls=" + unequipPredCalls.get());

        // At x=8 (<= range=10) -> reaches predicate and tempts!
        posF.set(player, new Vec3(8.0, 64.0, 0.0));
        unequipPredCalls.set(0);
        Player unequipNear = (Player) findNearest.invoke(anyItemGoal, level, 10.0D);
        check(unequipNear == player && unequipPredCalls.get() > 0,
                "TemptGoal must tempt unequipped ServerPlayer within range=10! matched=" + (unequipNear == player));

        // At x=1.5 with range=1.0 (<= max(1.0, 2.0)=2.0) -> still tempted due to 2.0 minimum floor!
        posF.set(player, new Vec3(1.5, 64.0, 0.0));
        unequipPredCalls.set(0);
        Player unequipMinFloor = (Player) findNearest.invoke(anyItemGoal, level, 1.0D);
        check(unequipMinFloor == player && unequipPredCalls.get() > 0,
                "TemptGoal must honor max(range, 2.0) minimum distance floor for unequipped player!");

        if (hasMobVisibility) {
            // Construct this last because MobVisibility tracks non-finite components for the lifetime of the JVM.
            setMobVisibilityCompat(visHelmet, HolderSet.direct(cowType.builtInRegistryHolder()), Float.NaN);
            emptyPlayerEq.set(EquipmentSlot.HEAD, visHelmet);
            posF.set(player, new Vec3(105.0, 64.0, 0.0));
            check(Double.isNaN(getVisibilityPercentCompat(player, level, mob)), "Expected NaN visibility from the equipped helmet");
            check(findNearest.invoke(anyItemGoal, level, 10.0D) == player,
                    "TemptGoal must preserve the vanilla distance comparison for NaN visibility beyond 10x range");
        }
    }

    private static BrewingStandBlockEntity createBrewingStandCompat(BlockPos pos, BlockState state) throws Exception {
        Class<?> fuelCls;
        try {
            fuelCls = Class.forName("net.minecraft.world.item.component.BrewingFuel");
        } catch (ClassNotFoundException ignored) {
            return new BrewingStandBlockEntity(pos, state);
        }
        var thisDesc = java.lang.constant.ClassDesc.of("VerifyGameplayPhysicsAudit$DynBrewingStand");
        var superDesc = java.lang.constant.ClassDesc.ofDescriptor(BrewingStandBlockEntity.class.descriptorString());
        var posDesc = java.lang.constant.ClassDesc.ofDescriptor(BlockPos.class.descriptorString());
        var stateDesc = java.lang.constant.ClassDesc.ofDescriptor(BlockState.class.descriptorString());
        var levelDesc = java.lang.constant.ClassDesc.ofDescriptor(ServerLevel.class.descriptorString());
        var fuelDesc = java.lang.constant.ClassDesc.ofDescriptor(fuelCls.descriptorString());
        byte[] bytes = java.lang.classfile.ClassFile.of().build(thisDesc, cb -> {
            cb.withFlags(java.lang.reflect.AccessFlag.PUBLIC, java.lang.reflect.AccessFlag.FINAL);
            cb.withSuperclass(superDesc);
            cb.withMethodBody("<init>",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, posDesc, stateDesc),
                    java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                        cob.aload(0);
                        cob.aload(1);
                        cob.aload(2);
                        cob.invokespecial(superDesc, "<init>",
                                java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, posDesc, stateDesc));
                        cob.return_();
                    });
            cb.withMethodBody("getUses",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_int, levelDesc, fuelDesc),
                    java.lang.classfile.ClassFile.ACC_PROTECTED, cob -> {
                        cob.bipush(20);
                        cob.ireturn();
                    });
            cb.withMethodBody("getSpeedMultiplier",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_float, levelDesc, fuelDesc),
                    java.lang.classfile.ClassFile.ACC_PROTECTED, cob -> {
                        cob.fconst_1();
                        cob.freturn();
                    });
        });
        Class<?> cls = java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
        return (BrewingStandBlockEntity) cls.getConstructor(BlockPos.class, BlockState.class).newInstance(pos, state);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void attachBrewingFuelCompat(ItemStack fuelStack) throws Exception {
        try {
            Class<?> fuelCls = Class.forName("net.minecraft.world.item.component.BrewingFuel");
            net.minecraft.core.component.DataComponentType type =
                    (net.minecraft.core.component.DataComponentType) DataComponents.class.getField("BREWING_FUEL").get(null);
            fuelStack.set(type, UNSAFE.allocateInstance(fuelCls));
        } catch (ClassNotFoundException | NoSuchFieldException ignored) {
            // MC 26.2 checks ItemTags.BREWING_FUEL; bind the tag on BLAZE_POWDER for standalone runs without datapacks
            Object tagKey = net.minecraft.tags.ItemTags.class.getField("BREWING_FUEL").get(null);
            Holder.Reference<?> holder = Items.BLAZE_POWDER.builtInRegistryHolder();
            Method bindTags = Holder.Reference.class.getDeclaredMethod("bindTags", java.util.Collection.class);
            bindTags.setAccessible(true);
            bindTags.invoke(holder, List.of(tagKey));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean setMobVisibilityCompat(ItemStack stack, HolderSet<?> types, float multiplier) throws Exception {
        try {
            Class<?> visCls = Class.forName("net.minecraft.world.item.component.MobVisibility");
            net.minecraft.core.component.DataComponentType type =
                    (net.minecraft.core.component.DataComponentType) DataComponents.class.getField("MOB_VISIBILITY").get(null);
            Object vis = visCls.getConstructor(HolderSet.class, float.class).newInstance(types, multiplier);
            stack.set(type, vis);
            return true;
        } catch (ClassNotFoundException | NoSuchFieldException ignored) {
            return false;
        }
    }

    private static double getVisibilityPercentCompat(LivingEntity target, ServerLevel level, Entity looking) throws Exception {
        try {
            return (Double) LivingEntity.class.getMethod("getVisibilityPercent", ServerLevel.class, Entity.class)
                    .invoke(target, level, looking);
        } catch (NoSuchMethodException ignored) {
            return (Double) LivingEntity.class.getMethod("getVisibilityPercent", Entity.class)
                    .invoke(target, looking);
        }
    }
}
