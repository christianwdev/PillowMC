package dev.pillowmc.test;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSyntaxException;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementRequirements;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.locale.Language;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.StrictJsonParser;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.SupportType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.feature.GeodeFeature;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Verifier for Wave 5 (RAM & throughput) and Wave 6 (startup speed) optimizations:
 * parallel BlockState cache parity + state machine, PlayerAdvancements lazy/CoW/HashMap-order/AND-OR/SPIGOT-7734 parity,
 * PacketEncoder/CompressionEncoder canonical protocol sharing + bypass + mutation safety,
 * StrictJsonParser boundary/split-UTF8/throttled/reentrant/IO-recovery parity,
 * Language whole-doc validation + duplicate-key + stream-ownership parity,
 * Biome.getTemperature seaLevel & collision parity, Geode bounds normalization,
 * MultifaceBlock.pack parity, BulkSectionAccess live-reset/close parity, and ReloadableServerResources reload parity.
 */
public final class VerifyStartupAndMemory extends JavaPlugin {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("VerifyStartupAndMemory failed: " + msg);
        }
    }

    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                String summary = runAllSuites();
                getLogger().info("STARTUP_AND_MEMORY_OK " + summary);
            } catch (Throwable t) {
                getLogger().severe("VerifyStartupAndMemory failed: " + t);
                t.printStackTrace();
            } finally {
                Bukkit.shutdown();
            }
        }, 5L);
    }

    private String runAllSuites() throws Exception {
        MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
        ServerLevel level = ((CraftWorld) Bukkit.getWorlds().getFirst()).getHandle();

        int blockStatesChecked = verifyParallelBlockStateCacheParity();
        int advChecks = verifyPlayerAdvancements(server, level);
        int packetChecks = verifySharedChunkPacketEncoding(server, level);
        int jsonChecks = verifyStrictJsonParser();
        int langChecks = verifyLanguageLoadFromJson();
        int biomeChecks = verifyBiomeTemperature(server);
        int geodeChecks = verifyGeodeBoundsNormalization(server, level);
        int multifaceChecks = verifyMultifacePack();
        int bulkChecks = verifyBulkSectionAccess(level);
        int resourceChecks = verifyReloadableServerResources(server);

        return "states=" + blockStatesChecked
                + " adv=" + advChecks
                + " packets=" + packetChecks
                + " json=" + jsonChecks
                + " lang=" + langChecks
                + " biomes=" + biomeChecks
                + " geode=" + geodeChecks
                + " multiface=" + multifaceChecks
                + " bulk=" + bulkChecks
                + " resources=" + resourceChecks;
    }

    // 1. Parallel BlockState Cache Parity & State Machine
    private int verifyParallelBlockStateCacheParity() throws Exception {
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        check(totalStates > 25000, "Expected > 25000 block states, got " + totalStates);
        for (int id = 0; id < totalStates; ++id) {
            BlockState s = Block.BLOCK_STATE_REGISTRY.byId(id);
            check(s != null, "Null state at id " + id);
            check(Block.BLOCK_STATE_REGISTRY.getId(s) == id, "Non-contiguous state id at " + id);
        }

        // Prove the deferred parallel branch actually ran during Bootstrap.bootStrap()
        check(Blocks.PillowDeferredCache.wasDeferred(), "Blocks.PillowDeferredCache.wasDeferred() must be true");
        check(Blocks.PillowDeferredCache.isCompleted(), "Blocks.PillowDeferredCache.isCompleted() must be true");
        check(!Blocks.PillowDeferredCache.isWorkerThread(), "Main thread must not be marked as initCache worker");

        Class<?> cacheClass = Class.forName("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase$Cache");
        Field activeField = cacheClass.getDeclaredField("bootstrapInternActive");
        activeField.setAccessible(true);
        check(!activeField.getBoolean(null), "Cache.bootstrapInternActive must be false after bootstrap");
        Field internMapField = cacheClass.getDeclaredField("BOOTSTRAP_CACHE_INTERN");
        internMapField.setAccessible(true);
        check(((Map<?, ?>) internMapField.get(null)).isEmpty(), "BOOTSTRAP_CACHE_INTERN must be empty after release");
        Field supportMapField = cacheClass.getDeclaredField("BOOTSTRAP_SUPPORT_MASKS");
        supportMapField.setAccessible(true);
        check(((Map<?, ?>) supportMapField.get(null)).isEmpty(), "BOOTSTRAP_SUPPORT_MASKS must be empty after release");

        // Verify ALL live bootstrapped states BEFORE exercising runParallelInit so bootstrap defects cannot be repaired first
        Method calcSolid = BlockBehaviour.BlockStateBase.class.getDeclaredMethod("calculateSolid");
        calcSolid.setAccessible(true);
        Field canOccludeField = BlockBehaviour.BlockStateBase.class.getDeclaredField("canOcclude");
        canOccludeField.setAccessible(true);
        Method getOcclusionShape = BlockBehaviour.class.getDeclaredMethod("getOcclusionShape", BlockState.class);
        getOcclusionShape.setAccessible(true);
        Method getCollisionShape = BlockBehaviour.class.getDeclaredMethod(
                "getCollisionShape", BlockState.class, net.minecraft.world.level.BlockGetter.class, BlockPos.class, CollisionContext.class);
        getCollisionShape.setAccessible(true);
        Method getFluidState = BlockBehaviour.class.getDeclaredMethod("getFluidState", BlockState.class);
        getFluidState.setAccessible(true);
        Method isRandomlyTicking = BlockBehaviour.class.getDeclaredMethod("isRandomlyTicking", BlockState.class);
        isRandomlyTicking.setAccessible(true);
        Method propagatesSkylightDown = BlockBehaviour.class.getDeclaredMethod("propagatesSkylightDown", BlockState.class);
        propagatesSkylightDown.setAccessible(true);

        Block[] diverse = {
            Blocks.STONE, Blocks.AIR, Blocks.WATER, Blocks.LAVA,
            Blocks.OAK_STAIRS, Blocks.OAK_SLAB, Blocks.OAK_FENCE, Blocks.COBBLESTONE_WALL,
            Blocks.OAK_DOOR, Blocks.OAK_TRAPDOOR, Blocks.SNOW, Blocks.LIGHT,
            Blocks.SCAFFOLDING, Blocks.SHULKER_BOX, Blocks.PISTON, Blocks.GLASS,
            Blocks.OAK_LEAVES, Blocks.FIRE, Blocks.CHEST,
            BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace("red_bed")),
            Blocks.CANDLE, Blocks.SOUL_SAND, Blocks.HONEY_BLOCK, Blocks.SLIME_BLOCK, Blocks.MUD
        };
        Direction[] dirs = Direction.values();
        SupportType[] supportTypes = SupportType.values();
        int checked = 0;

        for (Block block : diverse) {
            boolean dynamic = block.hasDynamicShape();
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                VoxelShape expectedCollision = (VoxelShape) getCollisionShape.invoke(
                        block, state, EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty());
                VoxelShape actualCollision = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                check(actualCollision == expectedCollision
                        || !Shapes.joinIsNotEmpty(actualCollision, expectedCollision, net.minecraft.world.phys.shapes.BooleanOp.NOT_SAME),
                        "collisionShape mismatch for " + state);

                boolean expectedFull = Block.isShapeFullBlock(expectedCollision);
                check(state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) == expectedFull,
                        "isCollisionShapeFullBlock mismatch for " + state);

                boolean expectedLarge = dynamic || (!expectedCollision.isEmpty() && (
                        expectedCollision.min(Direction.Axis.X) < 0.0D || expectedCollision.max(Direction.Axis.X) > 1.0D
                        || expectedCollision.min(Direction.Axis.Y) < 0.0D || expectedCollision.max(Direction.Axis.Y) > 1.0D
                        || expectedCollision.min(Direction.Axis.Z) < 0.0D || expectedCollision.max(Direction.Axis.Z) > 1.0D));
                check(state.hasLargeCollisionShape() == expectedLarge,
                        "hasLargeCollisionShape mismatch for " + state);

                boolean canOcclude = canOccludeField.getBoolean(state);
                VoxelShape expectedOcclusion = canOcclude ? (VoxelShape) getOcclusionShape.invoke(block, state) : Shapes.empty();
                VoxelShape actualOcclusion = state.getOcclusionShape();
                check(actualOcclusion == expectedOcclusion
                        || !Shapes.joinIsNotEmpty(actualOcclusion, expectedOcclusion, net.minecraft.world.phys.shapes.BooleanOp.NOT_SAME),
                        "occlusionShape mismatch for " + state);

                boolean expectedSolidRender = expectedOcclusion == Shapes.block()
                        || (expectedOcclusion != Shapes.empty() && Block.isShapeFullBlock(expectedOcclusion));
                check(state.isSolidRender() == expectedSolidRender, "solidRender mismatch for " + state);

                boolean expectedSkylight = (Boolean) propagatesSkylightDown.invoke(block, state);
                check(state.propagatesSkylightDown() == expectedSkylight, "propagatesSkylightDown mismatch for " + state);

                boolean expectedLegacySolid = (Boolean) calcSolid.invoke(state);
                check(state.isSolid() == expectedLegacySolid, "legacySolid mismatch for " + state);

                check(state.getFluidState().equals(getFluidState.invoke(block, state)), "fluidState mismatch for " + state);
                check(state.isRandomlyTicking() == (Boolean) isRandomlyTicking.invoke(block, state), "isRandomlyTicking mismatch for " + state);

                for (Direction d : dirs) {
                    for (SupportType st : supportTypes) {
                        boolean expectedSturdy = st.isSupporting(state, EmptyBlockGetter.INSTANCE, BlockPos.ZERO, d);
                        boolean actualSturdy = state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, d, st);
                        check(actualSturdy == expectedSturdy,
                                "isFaceSturdy(" + d + "," + st + ") mismatch for " + state);
                    }
                }
                checked++;
            }
        }

        // Exercise isolated StateMachine directly across DEFERRED, RUNNING, COMPLETED, FAILED, owner exemption, and worker draining
        verifyDeferredStateMachine();
        return checked;
    }

    private static void verifyDeferredStateMachine() throws Exception {
        // 1a. External reader blocks immediately upon enter() (BEFORE registration/markDeferred), owner does not, unblocks on COMPLETED
        Blocks.PillowDeferredCache.StateMachine smDeferred = new Blocks.PillowDeferredCache.StateMachine();
        smDeferred.enter();
        smDeferred.ensureReady(); // owner thread must not block during registration
        CountDownLatch readerEntered = new CountDownLatch(1);
        CountDownLatch readerDone = new CountDownLatch(1);
        Thread extReader1 = new Thread(() -> {
            readerEntered.countDown();
            smDeferred.ensureReady();
            readerDone.countDown();
        }, "PillowTest-DeferredReader");
        extReader1.start();
        check(readerEntered.await(5, TimeUnit.SECONDS), "Deferred reader failed to start");
        check(!readerDone.await(40, TimeUnit.MILLISECONDS), "External reader must block immediately after enter() during registration");
        smDeferred.markDeferred();
        check(!readerDone.await(20, TimeUnit.MILLISECONDS), "External reader must remain blocked in DEFERRED");
        smDeferred.markCompleted();
        check(readerDone.await(5, TimeUnit.SECONDS), "External reader must unblock on COMPLETED");
        smDeferred.exitScope(null);

        // 1b. External reader blocks during RUNNING and unblocks on COMPLETED
        Blocks.PillowDeferredCache.StateMachine smRunning = new Blocks.PillowDeferredCache.StateMachine();
        smRunning.enter();
        smRunning.markDeferred();
        smRunning.markRunning();
        CountDownLatch runEntered = new CountDownLatch(1);
        CountDownLatch runDone = new CountDownLatch(1);
        Thread extReader2 = new Thread(() -> {
            runEntered.countDown();
            smRunning.ensureReady();
            runDone.countDown();
        }, "PillowTest-RunningReader");
        extReader2.start();
        check(runEntered.await(5, TimeUnit.SECONDS), "Running reader failed to start");
        check(!runDone.await(40, TimeUnit.MILLISECONDS), "External reader must block while state is RUNNING");
        smRunning.markCompleted();
        check(runDone.await(5, TimeUnit.SECONDS), "External reader must unblock after RUNNING -> COMPLETED");
        smRunning.exitScope(null);

        // 1c. Early bootstrap failure (after enter(), before markDeferred/finish) wakes blocked external readers with cause
        Blocks.PillowDeferredCache.StateMachine smFailed = new Blocks.PillowDeferredCache.StateMachine();
        smFailed.enter();
        CountDownLatch failEntered = new CountDownLatch(1);
        CountDownLatch failDone = new CountDownLatch(1);
        AtomicReference<Throwable> readerErr = new AtomicReference<>();
        Thread extReader3 = new Thread(() -> {
            failEntered.countDown();
            try {
                smFailed.ensureReady();
            } catch (Throwable t) {
                readerErr.set(t);
            } finally {
                failDone.countDown();
            }
        }, "PillowTest-FailedReader");
        extReader3.start();
        check(failEntered.await(5, TimeUnit.SECONDS), "Failed reader failed to start");
        check(!failDone.await(40, TimeUnit.MILLISECONDS), "External reader must block before early failure");
        RuntimeException rootBoom = new RuntimeException("early-registration-boom");
        smFailed.exitScope(rootBoom);
        check(failDone.await(5, TimeUnit.SECONDS), "External reader must wake up on FAILED");
        check(readerErr.get() instanceof IllegalStateException && readerErr.get().getCause() == rootBoom,
                "Failed reader must observe IllegalStateException wrapping root failure, got " + readerErr.get());

        // 1d. Partial executor rejection must drain already-accepted workers before throwing (prove via suppressed worker NPE)
        Blocks.PillowDeferredCache.StateMachine smDrain = new Blocks.PillowDeferredCache.StateMachine();
        Block[] sampleBlocks = {Blocks.STONE, Blocks.OAK_STAIRS, Blocks.WATER, Blocks.GLASS};
        Block[] drainPoisonBlocks = {null, Blocks.OAK_STAIRS, Blocks.WATER, Blocks.GLASS};
        AtomicInteger submissions = new AtomicInteger(0);
        ExecutorService backingPool = Executors.newFixedThreadPool(2);
        try {
            IllegalStateException caughtReject = null;
            try {
                smDrain.runParallelInit(drainPoisonBlocks, 4, (r) -> {
                    int idx = submissions.getAndIncrement();
                    if (idx == 0) {
                        backingPool.execute(() -> {
                            try {
                                Thread.sleep(40);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            r.run();
                        });
                    } else {
                        throw new IllegalStateException("second-submission-rejected");
                    }
                });
            } catch (IllegalStateException ex) {
                caughtReject = ex;
            }
            check(caughtReject != null && "second-submission-rejected".equals(caughtReject.getMessage()),
                    "Expected second-submission-rejected exception");
            boolean suppressedNpeFound = false;
            for (Throwable sup : caughtReject.getSuppressed()) {
                if (sup instanceof NullPointerException) {
                    suppressedNpeFound = true;
                    break;
                }
            }
            check(suppressedNpeFound, "Accepted worker 0 must finish and attach its suppressed NPE BEFORE runParallelInit throws");

            // 1e. Actual in-worker exception (NullPointerException inside worker slice) propagates cleanly
            Block[] poisonedBlocks = {null, Blocks.STONE};
            boolean inWorkerFailed = false;
            try {
                smDrain.runParallelInit(poisonedBlocks, 2, backingPool);
            } catch (NullPointerException expected) {
                inWorkerFailed = true;
            }
            check(inWorkerFailed, "Actual in-worker NullPointerException must propagate from runParallelInit");

            // 1f. Single-worker and multi-worker normal paths succeed
            smDrain.runParallelInit(sampleBlocks, 1, Runnable::run);
            smDrain.runParallelInit(sampleBlocks, 4, backingPool);
        } finally {
            backingPool.shutdownNow();
        }
    }

    // 2. PlayerAdvancements Lazy + CoW + Stock HashMap/HashSet Order + AND/OR/Sole/Empty + Same-Size SPIGOT-7734
    private static boolean hasMethod(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private int verifyPlayerAdvancements(MinecraftServer server, ServerLevel level) throws Exception {
        if (hasMethod(PlayerAdvancements.class, "getTriggerMapForType")) {
            return verifyPlayerAdvancementsActiveTriggers(server, level);
        }
        return verifyPlayerAdvancementsSimpleTriggers(server, level);
    }

    @SuppressWarnings("unchecked")
    private int verifyPlayerAdvancementsActiveTriggers(MinecraftServer server, ServerLevel level) throws Exception {
        ServerAdvancementManager manager = server.getAdvancements();
        Path tmpDir = Files.createTempDirectory("pillow-adv-verify");
        Identifier syntheticId = Identifier.fromNamespaceAndPath("pillow", "synthetic_spigot7734_test");
        Identifier andId = Identifier.fromNamespaceAndPath("pillow", "synthetic_and_test");
        Identifier orId = Identifier.fromNamespaceAndPath("pillow", "synthetic_or_test");
        Identifier emptyReqId = Identifier.fromNamespaceAndPath("pillow", "synthetic_empty_req_test");

        Class<?> criterionClass = Class.forName("net.minecraft.advancements.triggers.Criterion");
        Class<?> triggerClass = Class.forName("net.minecraft.advancements.triggers.CriterionTrigger");
        Class<?> impossibleClass = Class.forName("net.minecraft.advancements.triggers.ImpossibleTrigger");
        Class<?> impossibleInstClass = Class.forName("net.minecraft.advancements.triggers.ImpossibleTrigger$TriggerInstance");
        Class<?> triggersRegClass = Class.forName("net.minecraft.advancements.triggers.CriteriaTriggers");
        Class<?> keyClass = Class.forName("net.minecraft.server.PlayerAdvancements$TriggerInstanceKey");
        java.lang.reflect.Constructor<?> keyCtor = keyClass.getConstructor(AdvancementHolder.class, String.class);
        Method critTrigger = criterionClass.getMethod("trigger");
        Method critInstance = criterionClass.getMethod("triggerInstance");
        Method createCriterion = triggerClass.getMethod("createCriterion", Class.forName("net.minecraft.advancements.CriterionTriggerInstance"));
        Method addCriterion = Advancement.Builder.class.getMethod("addCriterion", String.class, criterionClass);
        Method getTriggerMap = PlayerAdvancements.class.getMethod("getTriggerMapForType", triggerClass);
        Method clearTriggers = PlayerAdvancements.class.getMethod("clearTriggers");
        Object impossibleSingleton = triggersRegClass.getField("IMPOSSIBLE").get(null);

        Field progressField = PlayerAdvancements.class.getDeclaredField("progress");
        progressField.setAccessible(true);
        Field activeTriggersField = PlayerAdvancements.class.getDeclaredField("activeTriggers");
        activeTriggersField.setAccessible(true);
        Field emptySentinelField = PlayerAdvancements.class.getDeclaredField("EMPTY_TRIGGER_MAP");
        emptySentinelField.setAccessible(true);
        Object emptySentinel = emptySentinelField.get(null);
        Field sharedDefaultsField = ServerAdvancementManager.class.getDeclaredField("pillowSharedDefaults");
        sharedDefaultsField.setAccessible(true);

        try {
            ServerPlayer playerA = new ServerPlayer(server, level,
                    new GameProfile(UUID.randomUUID(), "PillowAdvA"), ClientInformation.createDefault());
            ServerPlayer playerB = new ServerPlayer(server, level,
                    new GameProfile(UUID.randomUUID(), "PillowAdvB"), ClientInformation.createDefault());

            Path pathA = tmpDir.resolve("a.json");
            Path pathB = tmpDir.resolve("b.json");
            PlayerAdvancements advA = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathA, playerA);
            PlayerAdvancements advB = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathB, playerB);

            Map<AdvancementHolder, AdvancementProgress> progA = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advA);
            Map<AdvancementHolder, AdvancementProgress> progB = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advB);
            check(progA.isEmpty(), "Fresh PlayerAdvancements A must have lazy empty progress map, got size " + progA.size());
            check(progB.isEmpty(), "Fresh PlayerAdvancements B must have lazy empty progress map, got size " + progB.size());

            // Pick a real advancement with a non-empty requirement and a trigger with multiple listeners
            AdvancementHolder targetHolder = null;
            String targetCriterion = null;
            Object targetTrigger = null;
            for (AdvancementHolder h : manager.getAllAdvancements()) {
                Advancement a = h.value();
                if (a.criteria().isEmpty() || a.requirements().isEmpty()) continue;
                Set<String> reqNames = a.requirements().names();
                for (Map.Entry<String, ?> e : a.criteria().entrySet()) {
                    if (!reqNames.contains(e.getKey())) continue;
                    Object trig = critTrigger.invoke(e.getValue());
                    Map<Object, Object> m = (Map<Object, Object>) getTriggerMap.invoke(advA, trig);
                    if (m != null && m.size() >= 2) {
                        targetHolder = h;
                        targetCriterion = e.getKey();
                        targetTrigger = trig;
                        break;
                    }
                }
                if (targetHolder != null) break;
            }
            check(targetHolder != null && targetTrigger != null, "Could not find suitable advancement with >=2 listeners");

            Map<Object, Object> mapA0 = (Map<Object, Object>) getTriggerMap.invoke(advA, targetTrigger);
            Map<Object, Object> mapB0 = (Map<Object, Object>) getTriggerMap.invoke(advB, targetTrigger);
            check(mapA0 != null && mapA0 == mapB0, "Fresh players must share identical default trigger map reference (==)");

            // Compare against an independently constructed stock HashMap (exact Vanilla traversal order!)
            HashMap<Object, Object> stockHashMap = new HashMap<>();
            for (AdvancementHolder h : manager.getAllAdvancements()) {
                Advancement a = h.value();
                if (a.criteria().isEmpty() || a.requirements().isEmpty()) continue;
                Set<String> reqNames = a.requirements().names();
                for (Map.Entry<String, ?> e : a.criteria().entrySet()) {
                    if (reqNames.contains(e.getKey()) && critTrigger.invoke(e.getValue()) == targetTrigger) {
                        stockHashMap.put(keyCtor.newInstance(h, e.getKey()), critInstance.invoke(e.getValue()));
                    }
                }
            }
            check(new ArrayList<>(mapA0.keySet()).equals(new ArrayList<>(stockHashMap.keySet())),
                    "Shared default trigger map iteration order diverged from stock HashMap");

            // Award criterion on Player A -> CoW isolation + stock HashMap semantics
            Object targetKey = keyCtor.newInstance(targetHolder, targetCriterion);
            check(advA.award(targetHolder, targetCriterion), "Awarding criterion on Player A must succeed");
            Map<Object, Object> mapA1 = (Map<Object, Object>) getTriggerMap.invoke(advA, targetTrigger);
            Map<Object, Object> mapB1 = (Map<Object, Object>) getTriggerMap.invoke(advB, targetTrigger);
            check(mapA1 != mapB1, "Player A trigger map must diverge via CoW from Player B");
            check(mapB1 == mapB0, "Player B trigger map must remain shared untouched");
            check(mapA1.getClass() == HashMap.class, "Detached CoW trigger map must be HashMap, got " + mapA1.getClass());
            check(!mapA1.containsKey(targetKey), "Player A trigger map must no longer contain awarded criterion");
            check(mapB1.containsKey(targetKey), "Player B trigger map must STILL contain criterion");
            check(progB.isEmpty(), "Player B progress map must remain lazy empty");
            check(progA.size() == 1, "Player A progress map should have size 1, got " + progA.size());

            // Verify CoW HashMap matches Vanilla in-place removal on the reference default-capacity HashMap
            stockHashMap.remove(targetKey);
            check(new ArrayList<>(mapA1.keySet()).equals(new ArrayList<>(stockHashMap.keySet())),
                    "CoW detached trigger map diverged from stock in-place HashMap removal");

            // Revoke on Player A -> trigger must re-register, and save must omit empty progress
            check(advA.revoke(targetHolder, targetCriterion), "Revoking criterion on Player A must succeed");
            Map<Object, Object> mapA2 = (Map<Object, Object>) getTriggerMap.invoke(advA, targetTrigger);
            check(mapA2 != null && mapA2.containsKey(targetKey), "Revoked criterion must re-register listener on Player A");
            advA.save();
            String emptyJson = Files.readString(pathA, StandardCharsets.UTF_8);
            check(!emptyJson.contains(targetHolder.id().toString()),
                    "Empty advancement progress must not be serialized to JSON");

            // Re-award, save to JSON, reload into fresh PlayerAdvancements, verify round-trip + laziness
            check(advA.award(targetHolder, targetCriterion), "Re-awarding criterion must succeed");
            advA.save();
            check(Files.isRegularFile(pathA), "Saved advancement JSON file must exist");

            PlayerAdvancements advAReloaded = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathA, playerA);
            Map<AdvancementHolder, AdvancementProgress> progReloaded = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advAReloaded);
            check(progReloaded.size() == 1, "Reloaded player must remain lazy for unstarted advancements (size=1), got " + progReloaded.size());
            check(advAReloaded.getOrStartProgress(targetHolder).getCriterion(targetCriterion).isDone(),
                    "Reloaded player must preserve granted criterion");
            Map<Object, Object> mapReloaded = (Map<Object, Object>) getTriggerMap.invoke(advAReloaded, targetTrigger);
            check(mapReloaded != null && !mapReloaded.containsKey(targetKey),
                    "Reloaded player must unregister listener for already-completed criterion");

            // Deterministic AND / OR / Empty-requirements / Sole-listener sentinel / SPIGOT-7734 same-size replacement
            Object oldDefaults = sharedDefaultsField.get(manager);
            check(oldDefaults != null, "ServerAdvancementManager.pillowSharedDefaults must be populated");

            Object dedicatedSoleTrigger = impossibleClass.getDeclaredConstructor().newInstance();
            Object inst1 = impossibleInstClass.getDeclaredConstructor().newInstance();
            Advancement.Builder soleBuilder = Advancement.Builder.advancement();
            addCriterion.invoke(soleBuilder, "sole_c", createCriterion.invoke(dedicatedSoleTrigger, inst1));
            AdvancementHolder soleHolder = soleBuilder.build(syntheticId);
            manager.advancements.put(syntheticId, soleHolder);
            advB.reload(manager);
            Object defaultsWithSole = sharedDefaultsField.get(manager);
            check(defaultsWithSole != null && defaultsWithSole != oldDefaults,
                    "SPIGOT-7734 add must invalidate pillowSharedDefaults");
            Map<Object, Object> soleMap = (Map<Object, Object>) getTriggerMap.invoke(advB, dedicatedSoleTrigger);
            Object soleKey = keyCtor.newInstance(soleHolder, "sole_c");
            check(soleMap != null && soleMap.size() == 1 && soleMap.containsKey(soleKey),
                    "Dedicated sole trigger must have exact size 1");
            check(advB.award(soleHolder, "sole_c"), "Awarding sole synthetic criterion must succeed");
            Map<Object, ?> rawActive = (Map<Object, ?>) activeTriggersField.get(advB);
            check(rawActive.get(dedicatedSoleTrigger) == emptySentinel,
                    "Removing sole shared listener must install EMPTY_TRIGGER_MAP sentinel");
            check(getTriggerMap.invoke(advB, dedicatedSoleTrigger) == null,
                    "getTriggerMapForType must return null for EMPTY_TRIGGER_MAP sentinel");
            check(advB.revoke(soleHolder, "sole_c"), "Revoking sole criterion must succeed");
            Map<Object, Object> soleAfterRevoke = (Map<Object, Object>) getTriggerMap.invoke(advB, dedicatedSoleTrigger);
            check(soleAfterRevoke != null && soleAfterRevoke.containsKey(soleKey),
                    "Revoking sole criterion must restore listener");

            // Exact Vanilla default-capacity HashMap traversal order on 3-entry CoW detach (pillow:order with a, b, g)
            Object orderTrigger = impossibleClass.getDeclaredConstructor().newInstance();
            Identifier orderId = Identifier.fromNamespaceAndPath("pillow", "order");
            Advancement.Builder orderBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.AND);
            addCriterion.invoke(orderBuilder, "a", createCriterion.invoke(orderTrigger, impossibleInstClass.getDeclaredConstructor().newInstance()));
            addCriterion.invoke(orderBuilder, "b", createCriterion.invoke(orderTrigger, impossibleInstClass.getDeclaredConstructor().newInstance()));
            addCriterion.invoke(orderBuilder, "g", createCriterion.invoke(orderTrigger, impossibleInstClass.getDeclaredConstructor().newInstance()));
            AdvancementHolder orderHolder = orderBuilder.build(orderId);
            manager.advancements.put(orderId, orderHolder);
            try {
                advB.reload(manager);
                HashMap<Object, Object> vanillaOrderRef = new HashMap<>();
                for (Map.Entry<String, ?> e : orderHolder.value().criteria().entrySet()) {
                    vanillaOrderRef.put(keyCtor.newInstance(orderHolder, e.getKey()), critInstance.invoke(e.getValue()));
                }
                check(advB.award(orderHolder, "b"), "Awarding pillow:order 'b' must succeed");
                vanillaOrderRef.remove(keyCtor.newInstance(orderHolder, "b"));
                List<Object> actualOrderAfterB =
                        new ArrayList<>(((Map<Object, Object>) getTriggerMap.invoke(advB, orderTrigger)).keySet());
                List<Object> expectedOrderAfterB = new ArrayList<>(vanillaOrderRef.keySet());
                check(actualOrderAfterB.equals(expectedOrderAfterB),
                        "3-entry CoW detach diverged from Vanilla 16-bucket HashMap order: actual=" + actualOrderAfterB + " expected=" + expectedOrderAfterB);

                // Saved progress reducing >12-entry trigger (32 buckets) down to 3 entries (16 buckets) on reload
                Object shrinkTrigger = impossibleClass.getDeclaredConstructor().newInstance();
                Identifier shrinkId = Identifier.fromNamespaceAndPath("pillow", "shrink_capacity");
                Advancement.Builder shrinkBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.AND);
                for (int k = 0; k < 14; ++k) {
                    addCriterion.invoke(shrinkBuilder, "k" + k, createCriterion.invoke(shrinkTrigger, impossibleInstClass.getDeclaredConstructor().newInstance()));
                }
                AdvancementHolder shrinkHolder = shrinkBuilder.build(shrinkId);
                manager.advancements.put(shrinkId, shrinkHolder);
                try {
                    Path shrinkPath = tmpDir.resolve("shrink.json");
                    PlayerAdvancements advShrink = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, shrinkPath, playerB);
                    for (int k = 0; k < 11; ++k) {
                        check(advShrink.award(shrinkHolder, "k" + k), "Awarding shrink k" + k);
                    }
                    advShrink.save();
                    PlayerAdvancements advShrinkReloaded = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, shrinkPath, playerB);
                    HashMap<Object, Object> vanillaShrinkRef = new HashMap<>();
                    for (Map.Entry<String, ?> e : shrinkHolder.value().criteria().entrySet()) {
                        if (e.getKey().equals("k11") || e.getKey().equals("k12") || e.getKey().equals("k13")) {
                            vanillaShrinkRef.put(keyCtor.newInstance(shrinkHolder, e.getKey()), critInstance.invoke(e.getValue()));
                        }
                    }
                    List<Object> actualReloadedShrink =
                            new ArrayList<>(((Map<Object, Object>) getTriggerMap.invoke(advShrinkReloaded, shrinkTrigger)).keySet());
                    check(actualReloadedShrink.equals(new ArrayList<>(vanillaShrinkRef.keySet())),
                            "Reloaded shrunk trigger map diverged from Vanilla 16-bucket HashMap order: " + actualReloadedShrink);
                } finally {
                    manager.advancements.remove(shrinkId);
                }
            } finally {
                manager.advancements.remove(orderId);
            }

            // Same-size SPIGOT-7734 replacement
            advB.reload(manager);
            int sizeBeforeReplace = manager.advancements.size();
            Object defaultsBeforeReplace = sharedDefaultsField.get(manager);
            check(defaultsBeforeReplace != null, "Clean pillowSharedDefaults must be populated before same-size replacement");

            Object inst2 = impossibleInstClass.getDeclaredConstructor().newInstance();
            Advancement.Builder repBuilder = Advancement.Builder.advancement();
            addCriterion.invoke(repBuilder, "sole_c", createCriterion.invoke(dedicatedSoleTrigger, inst2));
            AdvancementHolder replacedHolder = repBuilder.build(syntheticId);
            manager.advancements.put(syntheticId, replacedHolder);
            check(manager.advancements.size() == sizeBeforeReplace, "Replacement must keep collection size identical");
            advB.reload(manager);
            Object defaultsAfterReplace = sharedDefaultsField.get(manager);
            check(defaultsAfterReplace != null && defaultsAfterReplace != defaultsBeforeReplace,
                    "Same-size SPIGOT-7734 holder replacement must invalidate pillowSharedDefaults even when collection size is unchanged");
            Map<Object, Object> impAfterReplace = (Map<Object, Object>) getTriggerMap.invoke(advB, dedicatedSoleTrigger);
            Object replacedKey = keyCtor.newInstance(replacedHolder, "sole_c");
            check(impAfterReplace != null && impAfterReplace.get(replacedKey) == inst2,
                    "Reloaded player must see updated trigger instance after same-size replacement");

            // Deterministic AND / OR criteria + missing-progress empty requirements visibility check
            Advancement.Builder andBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.AND);
            addCriterion.invoke(andBuilder, "c1", createCriterion.invoke(impossibleSingleton, impossibleInstClass.getDeclaredConstructor().newInstance()));
            addCriterion.invoke(andBuilder, "c2", createCriterion.invoke(impossibleSingleton, impossibleInstClass.getDeclaredConstructor().newInstance()));
            AdvancementHolder andHolder = andBuilder.build(andId);
            Advancement.Builder orBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.OR);
            addCriterion.invoke(orBuilder, "o1", createCriterion.invoke(impossibleSingleton, impossibleInstClass.getDeclaredConstructor().newInstance()));
            addCriterion.invoke(orBuilder, "o2", createCriterion.invoke(impossibleSingleton, impossibleInstClass.getDeclaredConstructor().newInstance()));
            AdvancementHolder orHolder = orBuilder.build(orId);
            Advancement.Builder emptyBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.EMPTY);
            addCriterion.invoke(emptyBuilder, "unused", createCriterion.invoke(impossibleSingleton, impossibleInstClass.getDeclaredConstructor().newInstance()));
            AdvancementHolder emptyReqHolder = emptyBuilder.build(emptyReqId);

            manager.advancements.put(andId, andHolder);
            manager.advancements.put(orId, orHolder);
            manager.advancements.put(emptyReqId, emptyReqHolder);
            advB.reload(manager);

            Map<AdvancementHolder, AdvancementProgress> progBNow = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advB);
            check(!progBNow.containsKey(emptyReqHolder), "emptyReqHolder must have missing (lazy) progress before visibility check");
            Method updateVis = PlayerAdvancements.class.getDeclaredMethod("updateTreeVisibility",
                    net.minecraft.advancements.AdvancementNode.class, Set.class, Set.class);
            updateVis.setAccessible(true);
            net.minecraft.advancements.AdvancementNode emptyNode = new net.minecraft.advancements.AdvancementNode(emptyReqHolder, null);
            Set<Object> addedVis = new java.util.HashSet<>();
            Set<Identifier> removedVis = new java.util.HashSet<>();
            updateVis.invoke(advB, emptyNode, addedVis, removedVis);
            check(addedVis.isEmpty(), "Missing progress on empty-requirement hidden advancement must evaluate isDone()==false");
            check(!advB.getOrStartProgress(emptyReqHolder).isDone(),
                    "Empty AdvancementRequirements must NOT be treated as done");

            // AND partial completion
            check(advB.award(andHolder, "c1"), "Awarding AND c1 must succeed");
            check(!advB.getOrStartProgress(andHolder).isDone(), "AND advancement must not be done after only c1");
            Map<Object, Object> impAnd = (Map<Object, Object>) getTriggerMap.invoke(advB, impossibleSingleton);
            check(impAnd != null && !impAnd.containsKey(keyCtor.newInstance(andHolder, "c1"))
                    && impAnd.containsKey(keyCtor.newInstance(andHolder, "c2")),
                    "AND partial completion must remove c1 while keeping c2");
            check(advB.award(andHolder, "c2"), "Awarding AND c2 must succeed");
            check(advB.getOrStartProgress(andHolder).isDone(), "AND advancement must be done after c1+c2");
            Map<Object, Object> impAnd2 = (Map<Object, Object>) getTriggerMap.invoke(advB, impossibleSingleton);
            check(impAnd2 == null || !impAnd2.containsKey(keyCtor.newInstance(andHolder, "c2")),
                    "AND completion must unregister c2");

            // OR completion
            check(advB.award(orHolder, "o1"), "Awarding OR o1 must succeed");
            check(advB.getOrStartProgress(orHolder).isDone(), "OR advancement must be done after o1");
            Map<Object, Object> impOr = (Map<Object, Object>) getTriggerMap.invoke(advB, impossibleSingleton);
            check(impOr == null
                    || (!impOr.containsKey(keyCtor.newInstance(orHolder, "o1"))
                    && !impOr.containsKey(keyCtor.newInstance(orHolder, "o2"))),
                    "OR completion must unregister both o1 and o2");

            // clearTriggers() clears all triggers
            clearTriggers.invoke(advB);
            check(getTriggerMap.invoke(advB, targetTrigger) == null, "clearTriggers() must clear targetTrigger");
            check(getTriggerMap.invoke(advB, impossibleSingleton) == null, "clearTriggers() must clear IMPOSSIBLE");

            return 16;
        } finally {
            manager.advancements.remove(syntheticId);
            manager.advancements.remove(andId);
            manager.advancements.remove(orId);
            manager.advancements.remove(emptyReqId);
            sharedDefaultsField.set(manager, null);
            try (Stream<Path> walk = Files.walk(tmpDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    @SuppressWarnings("unchecked")
    private int verifyPlayerAdvancementsSimpleTriggers(MinecraftServer server, ServerLevel level) throws Exception {
        ServerAdvancementManager manager = server.getAdvancements();
        Path tmpDir = Files.createTempDirectory("pillow-adv-verify");
        Identifier syntheticId = Identifier.fromNamespaceAndPath("pillow", "synthetic_spigot7734_test");
        Identifier andId = Identifier.fromNamespaceAndPath("pillow", "synthetic_and_test");
        Identifier orId = Identifier.fromNamespaceAndPath("pillow", "synthetic_or_test");
        Identifier emptyReqId = Identifier.fromNamespaceAndPath("pillow", "synthetic_empty_req_test");

        Class<?> criterionClass = Class.forName("net.minecraft.advancements.Criterion");
        Class<?> triggerClass = Class.forName("net.minecraft.advancements.CriterionTrigger");
        Class<?> listenerClass = Class.forName("net.minecraft.advancements.CriterionTrigger$Listener");
        Class<?> simpleTriggerClass = Class.forName("net.minecraft.advancements.criterion.SimpleCriterionTrigger");
        Class<?> playerTriggerClass = Class.forName("net.minecraft.advancements.criterion.PlayerTrigger");
        Class<?> playerTrigInstClass = Class.forName("net.minecraft.advancements.criterion.PlayerTrigger$TriggerInstance");
        Class<?> instInterface = Class.forName("net.minecraft.advancements.CriterionTriggerInstance");
        java.lang.reflect.Constructor<?> listenerCtor = listenerClass.getConstructor(instInterface, AdvancementHolder.class, String.class);
        java.lang.reflect.Constructor<?> playerTrigInstCtor = playerTrigInstClass.getConstructor(java.util.Optional.class);
        Method critTrigger = criterionClass.getMethod("trigger");
        Method critInstance = criterionClass.getMethod("triggerInstance");
        Method createCriterion = triggerClass.getMethod("createCriterion", instInterface);
        Method addCriterion = Advancement.Builder.class.getMethod("addCriterion", String.class, criterionClass);
        Method getListeners = simpleTriggerClass.getMethod("pillowGetListeners", PlayerAdvancements.class);
        Method stopListening = PlayerAdvancements.class.getMethod("stopListening");

        Field progressField = PlayerAdvancements.class.getDeclaredField("progress");
        progressField.setAccessible(true);
        Field playersField = simpleTriggerClass.getDeclaredField("players");
        playersField.setAccessible(true);
        Field emptySentinelField = simpleTriggerClass.getDeclaredField("EMPTY_SET");
        emptySentinelField.setAccessible(true);
        Object emptySentinel = emptySentinelField.get(null);
        Field sharedDefaultsField = ServerAdvancementManager.class.getDeclaredField("pillowSharedDefaults");
        sharedDefaultsField.setAccessible(true);

        try {
            ServerPlayer playerA = new ServerPlayer(server, level,
                    new GameProfile(UUID.randomUUID(), "PillowAdvA"), ClientInformation.createDefault());
            ServerPlayer playerB = new ServerPlayer(server, level,
                    new GameProfile(UUID.randomUUID(), "PillowAdvB"), ClientInformation.createDefault());

            Path pathA = tmpDir.resolve("a.json");
            Path pathB = tmpDir.resolve("b.json");
            PlayerAdvancements advA = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathA, playerA);
            PlayerAdvancements advB = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathB, playerB);

            Map<AdvancementHolder, AdvancementProgress> progA = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advA);
            Map<AdvancementHolder, AdvancementProgress> progB = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advB);
            check(progA.isEmpty(), "Fresh PlayerAdvancements A must have lazy empty progress map, got size " + progA.size());
            check(progB.isEmpty(), "Fresh PlayerAdvancements B must have lazy empty progress map, got size " + progB.size());

            // Pick a real advancement with a SimpleCriterionTrigger having >=2 listeners
            AdvancementHolder targetHolder = null;
            String targetCriterion = null;
            Object targetTrigger = null;
            Object targetInst = null;
            for (AdvancementHolder h : manager.getAllAdvancements()) {
                Advancement a = h.value();
                if (a.criteria().isEmpty() || a.requirements().isEmpty()) continue;
                Set<String> reqNames = a.requirements().names();
                for (Map.Entry<String, ?> e : a.criteria().entrySet()) {
                    if (!reqNames.contains(e.getKey())) continue;
                    Object trig = critTrigger.invoke(e.getValue());
                    if (!simpleTriggerClass.isInstance(trig)) continue;
                    Set<Object> s = (Set<Object>) getListeners.invoke(trig, advA);
                    if (s != null && s.size() >= 2) {
                        targetHolder = h;
                        targetCriterion = e.getKey();
                        targetTrigger = trig;
                        targetInst = critInstance.invoke(e.getValue());
                        break;
                    }
                }
                if (targetHolder != null) break;
            }
            check(targetHolder != null && targetTrigger != null, "Could not find suitable SimpleCriterionTrigger advancement with >=2 listeners");

            Set<Object> setA0 = (Set<Object>) getListeners.invoke(targetTrigger, advA);
            Set<Object> setB0 = (Set<Object>) getListeners.invoke(targetTrigger, advB);
            check(setA0 != null && setA0 == setB0, "Fresh players must share identical default listener set reference (==)");
            Map<PlayerAdvancements, ?> rawPlayers = (Map<PlayerAdvancements, ?>) playersField.get(targetTrigger);
            check(!rawPlayers.containsKey(advA) && !rawPlayers.containsKey(advB),
                    "Fresh players must not allocate local per-player HashSet entries in SimpleCriterionTrigger.players");

            // Compare against independently constructed stock HashSet (exact Vanilla traversal order)
            java.util.HashSet<Object> stockHashSet = new java.util.HashSet<>();
            for (AdvancementHolder h : manager.getAllAdvancements()) {
                Advancement a = h.value();
                if (a.criteria().isEmpty() || a.requirements().isEmpty()) continue;
                Set<String> reqNames = a.requirements().names();
                for (Map.Entry<String, ?> e : a.criteria().entrySet()) {
                    if (reqNames.contains(e.getKey()) && critTrigger.invoke(e.getValue()) == targetTrigger) {
                        stockHashSet.add(listenerCtor.newInstance(critInstance.invoke(e.getValue()), h, e.getKey()));
                    }
                }
            }
            check(new ArrayList<>(setA0).equals(new ArrayList<>(stockHashSet)),
                    "Shared default listener set iteration order diverged from stock HashSet");

            // Award criterion on Player A -> CoW isolation + stock HashSet order
            Object targetListener = listenerCtor.newInstance(targetInst, targetHolder, targetCriterion);
            check(advA.award(targetHolder, targetCriterion), "Awarding criterion on Player A must succeed");
            Set<Object> setA1 = (Set<Object>) getListeners.invoke(targetTrigger, advA);
            Set<Object> setB1 = (Set<Object>) getListeners.invoke(targetTrigger, advB);
            check(setA1 != setB1, "Player A listener set must diverge via CoW from Player B");
            check(setB1 == setB0, "Player B listener set must remain shared untouched");
            check(setA1.getClass() == java.util.HashSet.class, "Detached CoW listener set must be HashSet, got " + setA1.getClass());
            check(!setA1.contains(targetListener), "Player A listener set must no longer contain awarded criterion");
            check(setB1.contains(targetListener), "Player B listener set must STILL contain criterion");
            check(progB.isEmpty(), "Player B progress map must remain lazy empty");
            check(progA.size() == 1, "Player A progress map should have size 1, got " + progA.size());

            stockHashSet.remove(targetListener);
            check(new ArrayList<>(setA1).equals(new ArrayList<>(stockHashSet)),
                    "CoW detached listener set diverged from stock in-place HashSet removal");

            // Revoke on Player A -> listener re-registers, save omits empty progress
            check(advA.revoke(targetHolder, targetCriterion), "Revoking criterion on Player A must succeed");
            Set<Object> setA2 = (Set<Object>) getListeners.invoke(targetTrigger, advA);
            check(setA2 != null && setA2.contains(targetListener), "Revoked criterion must re-register listener on Player A");
            advA.save();
            String emptyJson = Files.readString(pathA, StandardCharsets.UTF_8);
            check(!emptyJson.contains(targetHolder.id().toString()),
                    "Empty advancement progress must not be serialized to JSON");

            // Re-award, save, reload into fresh PlayerAdvancements
            check(advA.award(targetHolder, targetCriterion), "Re-awarding criterion must succeed");
            advA.save();
            check(Files.isRegularFile(pathA), "Saved advancement JSON file must exist");

            PlayerAdvancements advAReloaded = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathA, playerA);
            Map<AdvancementHolder, AdvancementProgress> progReloaded = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advAReloaded);
            check(progReloaded.size() == 1, "Reloaded player must remain lazy for unstarted advancements (size=1), got " + progReloaded.size());
            check(advAReloaded.getOrStartProgress(targetHolder).getCriterion(targetCriterion).isDone(),
                    "Reloaded player must preserve granted criterion");
            Set<Object> setReloaded = (Set<Object>) getListeners.invoke(targetTrigger, advAReloaded);
            check(setReloaded != null && !setReloaded.contains(targetListener),
                    "Reloaded player must unregister listener for already-completed criterion");

            // Sole-listener sentinel on dedicated synthetic SimpleCriterionTrigger (PlayerTrigger)
            Object oldDefaults = sharedDefaultsField.get(manager);
            check(oldDefaults != null, "ServerAdvancementManager.pillowSharedDefaults must be populated");

            Object dedicatedSoleTrigger = playerTriggerClass.getDeclaredConstructor().newInstance();
            Object inst1 = playerTrigInstCtor.newInstance(java.util.Optional.empty());
            Advancement.Builder soleBuilder = Advancement.Builder.advancement();
            addCriterion.invoke(soleBuilder, "sole_c", createCriterion.invoke(dedicatedSoleTrigger, inst1));
            AdvancementHolder soleHolder = soleBuilder.build(syntheticId);
            manager.advancements.put(syntheticId, soleHolder);
            advB.reload(manager);
            Object defaultsWithSole = sharedDefaultsField.get(manager);
            check(defaultsWithSole != null && defaultsWithSole != oldDefaults,
                    "SPIGOT-7734 add must invalidate pillowSharedDefaults");
            Set<Object> soleSet = (Set<Object>) getListeners.invoke(dedicatedSoleTrigger, advB);
            Object soleListener = listenerCtor.newInstance(inst1, soleHolder, "sole_c");
            check(soleSet != null && soleSet.size() == 1 && soleSet.contains(soleListener),
                    "Dedicated sole trigger must have exact size 1");
            check(advB.award(soleHolder, "sole_c"), "Awarding sole synthetic criterion must succeed");
            Map<PlayerAdvancements, ?> soleRaw = (Map<PlayerAdvancements, ?>) playersField.get(dedicatedSoleTrigger);
            check(soleRaw.get(advB) == emptySentinel,
                    "Removing sole shared listener must install EMPTY_SET sentinel");
            check(getListeners.invoke(dedicatedSoleTrigger, advB) == null,
                    "pillowGetListeners must return null for EMPTY_SET sentinel");
            check(advB.revoke(soleHolder, "sole_c"), "Revoking sole criterion must succeed");
            Set<Object> soleAfterRevoke = (Set<Object>) getListeners.invoke(dedicatedSoleTrigger, advB);
            check(soleAfterRevoke != null && soleAfterRevoke.contains(soleListener),
                    "Revoking sole criterion must restore listener");

            // Exact Vanilla 16-bucket HashSet order on 3-entry CoW detach + shrink-capacity reload
            Object orderTrigger = playerTriggerClass.getDeclaredConstructor().newInstance();
            Identifier orderId = Identifier.fromNamespaceAndPath("pillow", "order");
            Advancement.Builder orderBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.AND);
            addCriterion.invoke(orderBuilder, "a", createCriterion.invoke(orderTrigger, playerTrigInstCtor.newInstance(java.util.Optional.empty())));
            addCriterion.invoke(orderBuilder, "b", createCriterion.invoke(orderTrigger, playerTrigInstCtor.newInstance(java.util.Optional.empty())));
            addCriterion.invoke(orderBuilder, "g", createCriterion.invoke(orderTrigger, playerTrigInstCtor.newInstance(java.util.Optional.empty())));
            AdvancementHolder orderHolder = orderBuilder.build(orderId);
            manager.advancements.put(orderId, orderHolder);
            try {
                advB.reload(manager);
                java.util.HashSet<Object> vanillaOrderRef = new java.util.HashSet<>();
                for (Map.Entry<String, ?> e : orderHolder.value().criteria().entrySet()) {
                    vanillaOrderRef.add(listenerCtor.newInstance(critInstance.invoke(e.getValue()), orderHolder, e.getKey()));
                }
                check(advB.award(orderHolder, "b"), "Awarding pillow:order 'b' must succeed");
                vanillaOrderRef.remove(listenerCtor.newInstance(critInstance.invoke(orderHolder.value().criteria().get("b")), orderHolder, "b"));
                List<Object> actualOrderAfterB = new ArrayList<>((Set<Object>) getListeners.invoke(orderTrigger, advB));
                check(actualOrderAfterB.equals(new ArrayList<>(vanillaOrderRef)),
                        "3-entry CoW detach diverged from Vanilla 16-bucket HashSet order");

                Object shrinkTrigger = playerTriggerClass.getDeclaredConstructor().newInstance();
                Identifier shrinkId = Identifier.fromNamespaceAndPath("pillow", "shrink_capacity");
                Advancement.Builder shrinkBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.AND);
                for (int k = 0; k < 14; ++k) {
                    addCriterion.invoke(shrinkBuilder, "k" + k, createCriterion.invoke(shrinkTrigger, playerTrigInstCtor.newInstance(java.util.Optional.empty())));
                }
                AdvancementHolder shrinkHolder = shrinkBuilder.build(shrinkId);
                manager.advancements.put(shrinkId, shrinkHolder);
                try {
                    Path shrinkPath = tmpDir.resolve("shrink.json");
                    PlayerAdvancements advShrink = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, shrinkPath, playerB);
                    for (int k = 0; k < 11; ++k) {
                        check(advShrink.award(shrinkHolder, "k" + k), "Awarding shrink k" + k);
                    }
                    advShrink.save();
                    PlayerAdvancements advShrinkReloaded = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, shrinkPath, playerB);
                    java.util.HashSet<Object> vanillaShrinkRef = new java.util.HashSet<>();
                    for (Map.Entry<String, ?> e : shrinkHolder.value().criteria().entrySet()) {
                        if (e.getKey().equals("k11") || e.getKey().equals("k12") || e.getKey().equals("k13")) {
                            vanillaShrinkRef.add(listenerCtor.newInstance(critInstance.invoke(e.getValue()), shrinkHolder, e.getKey()));
                        }
                    }
                    List<Object> actualReloadedShrink = new ArrayList<>((Set<Object>) getListeners.invoke(shrinkTrigger, advShrinkReloaded));
                    check(actualReloadedShrink.equals(new ArrayList<>(vanillaShrinkRef)),
                            "Reloaded shrunk listener set diverged from Vanilla 16-bucket HashSet order");
                    stopListening.invoke(advShrink);
                    stopListening.invoke(advShrinkReloaded);
                } finally {
                    manager.advancements.remove(shrinkId);
                }
            } finally {
                manager.advancements.remove(orderId);
            }

            // Same-size SPIGOT-7734 replacement
            advB.reload(manager);
            int sizeBeforeReplace = manager.advancements.size();
            Object defaultsBeforeReplace = sharedDefaultsField.get(manager);
            check(defaultsBeforeReplace != null, "Clean pillowSharedDefaults must be populated before same-size replacement");

            Object inst2 = playerTrigInstCtor.newInstance(java.util.Optional.empty());
            Advancement.Builder repBuilder = Advancement.Builder.advancement();
            addCriterion.invoke(repBuilder, "sole_c", createCriterion.invoke(dedicatedSoleTrigger, inst2));
            AdvancementHolder replacedHolder = repBuilder.build(syntheticId);
            manager.advancements.put(syntheticId, replacedHolder);
            check(manager.advancements.size() == sizeBeforeReplace, "Replacement must keep collection size identical");
            advB.reload(manager);
            Object defaultsAfterReplace = sharedDefaultsField.get(manager);
            check(defaultsAfterReplace != null && defaultsAfterReplace != defaultsBeforeReplace,
                    "Same-size SPIGOT-7734 holder replacement must invalidate pillowSharedDefaults");
            Set<Object> setAfterReplace = (Set<Object>) getListeners.invoke(dedicatedSoleTrigger, advB);
            Object replacedListener = listenerCtor.newInstance(inst2, replacedHolder, "sole_c");
            check(setAfterReplace != null && setAfterReplace.contains(replacedListener),
                    "Reloaded player must see updated listener after same-size replacement");

            // Deterministic AND / OR criteria + missing-progress empty requirements visibility check
            Object andOrTrigger = playerTriggerClass.getDeclaredConstructor().newInstance();
            Object andInst1 = playerTrigInstCtor.newInstance(java.util.Optional.empty());
            Object andInst2 = playerTrigInstCtor.newInstance(java.util.Optional.empty());
            Advancement.Builder andBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.AND);
            addCriterion.invoke(andBuilder, "c1", createCriterion.invoke(andOrTrigger, andInst1));
            addCriterion.invoke(andBuilder, "c2", createCriterion.invoke(andOrTrigger, andInst2));
            AdvancementHolder andHolder = andBuilder.build(andId);

            Object orInst1 = playerTrigInstCtor.newInstance(java.util.Optional.empty());
            Object orInst2 = playerTrigInstCtor.newInstance(java.util.Optional.empty());
            Advancement.Builder orBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.Strategy.OR);
            addCriterion.invoke(orBuilder, "o1", createCriterion.invoke(andOrTrigger, orInst1));
            addCriterion.invoke(orBuilder, "o2", createCriterion.invoke(andOrTrigger, orInst2));
            AdvancementHolder orHolder = orBuilder.build(orId);

            Advancement.Builder emptyBuilder = Advancement.Builder.advancement().requirements(AdvancementRequirements.EMPTY);
            addCriterion.invoke(emptyBuilder, "unused", createCriterion.invoke(andOrTrigger, playerTrigInstCtor.newInstance(java.util.Optional.empty())));
            AdvancementHolder emptyReqHolder = emptyBuilder.build(emptyReqId);

            manager.advancements.put(andId, andHolder);
            manager.advancements.put(orId, orHolder);
            manager.advancements.put(emptyReqId, emptyReqHolder);
            advB.reload(manager);

            Map<AdvancementHolder, AdvancementProgress> progBNow = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advB);
            check(!progBNow.containsKey(emptyReqHolder), "emptyReqHolder must have missing (lazy) progress before visibility check");
            Method updateVis = PlayerAdvancements.class.getDeclaredMethod("updateTreeVisibility",
                    net.minecraft.advancements.AdvancementNode.class, Set.class, Set.class);
            updateVis.setAccessible(true);
            net.minecraft.advancements.AdvancementNode emptyNode = new net.minecraft.advancements.AdvancementNode(emptyReqHolder, null);
            Set<Object> addedVis = new java.util.HashSet<>();
            Set<Identifier> removedVis = new java.util.HashSet<>();
            updateVis.invoke(advB, emptyNode, addedVis, removedVis);
            check(addedVis.isEmpty(), "Missing progress on empty-requirement hidden advancement must evaluate isDone()==false");
            check(!advB.getOrStartProgress(emptyReqHolder).isDone(),
                    "Empty AdvancementRequirements must NOT be treated as done");

            // AND partial completion
            check(advB.award(andHolder, "c1"), "Awarding AND c1 must succeed");
            check(!advB.getOrStartProgress(andHolder).isDone(), "AND advancement must not be done after only c1");
            Set<Object> andListeners = (Set<Object>) getListeners.invoke(andOrTrigger, advB);
            check(andListeners != null
                    && !andListeners.contains(listenerCtor.newInstance(andInst1, andHolder, "c1"))
                    && andListeners.contains(listenerCtor.newInstance(andInst2, andHolder, "c2")),
                    "AND partial completion must remove c1 while keeping c2");
            check(advB.award(andHolder, "c2"), "Awarding AND c2 must succeed");
            check(advB.getOrStartProgress(andHolder).isDone(), "AND advancement must be done after c1+c2");
            Set<Object> andListeners2 = (Set<Object>) getListeners.invoke(andOrTrigger, advB);
            check(andListeners2 == null || !andListeners2.contains(listenerCtor.newInstance(andInst2, andHolder, "c2")),
                    "AND completion must unregister c2");

            // OR completion
            check(advB.award(orHolder, "o1"), "Awarding OR o1 must succeed");
            check(advB.getOrStartProgress(orHolder).isDone(), "OR advancement must be done after o1");
            Set<Object> orListeners = (Set<Object>) getListeners.invoke(andOrTrigger, advB);
            check(orListeners == null
                    || (!orListeners.contains(listenerCtor.newInstance(orInst1, orHolder, "o1"))
                    && !orListeners.contains(listenerCtor.newInstance(orInst2, orHolder, "o2"))),
                    "OR completion must unregister both o1 and o2");

            // stopListening() clears all triggers & sharedDefaults
            stopListening.invoke(advB);
            stopListening.invoke(advA);
            stopListening.invoke(advAReloaded);
            check(getListeners.invoke(targetTrigger, advB) == null, "stopListening() must clear targetTrigger");
            check(getListeners.invoke(andOrTrigger, advB) == null, "stopListening() must clear synthetic trigger");

            return 16;
        } finally {
            manager.advancements.remove(syntheticId);
            manager.advancements.remove(andId);
            manager.advancements.remove(orId);
            manager.advancements.remove(emptyReqId);
            sharedDefaultsField.set(manager, null);
            try (Stream<Path> walk = Files.walk(tmpDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    // 3. PacketEncoder + CompressionEncoder Canonical Protocol Sharing + Bypass + Mutation Safety + Concurrency
    private int verifySharedChunkPacketEncoding(MinecraftServer server, ServerLevel level) throws Exception {
        // 3a. CompressionEncoder.encodeSharedToBytes vs CompressionEncoder.encode byte-exactness across 6 sizes + oversized
        int[] sizes = {16, 255, 256, 257, 4096, 32768};
        Random rng = new Random(0x51A7E263L);
        Method encodeMethod = CompressionEncoder.class.getDeclaredMethod("encode", ChannelHandlerContext.class, ByteBuf.class, ByteBuf.class);
        encodeMethod.setAccessible(true);

        for (int sz : sizes) {
            byte[] payload = new byte[sz];
            for (int i = 0; i < sz; ++i) {
                payload[i] = (byte) ((i % 7 == 0) ? rng.nextInt(256) : (i & 31));
            }
            byte[] shared = CompressionEncoder.encodeSharedToBytes(payload, 256);
            check(shared != null, "encodeSharedToBytes returned null for size " + sz);

            CompressionEncoder enc = new CompressionEncoder(256);
            ByteBuf in = Unpooled.wrappedBuffer(payload);
            ByteBuf out = Unpooled.buffer(sz + 64);
            try {
                encodeMethod.invoke(enc, null, in, out);
                byte[] ref = new byte[out.readableBytes()];
                out.readBytes(ref);
                check(Arrays.equals(shared, ref), "encodeSharedToBytes diverged from encode() at size " + sz);
            } finally {
                out.release();
                in.release();
            }
        }
        check(CompressionEncoder.encodeSharedToBytes(new byte[8388609], 256) == null,
                "Oversized packet (> 8388608) must return null to trigger standard exception path");

        // 3b. Canonical server protocol reuse across multiple independent connections (PROVES cross-player hit!)
        ProtocolInfo<ClientGamePacketListener> canonicalProto1 = server.getPillowClientboundGameProtocol();
        ProtocolInfo<ClientGamePacketListener> canonicalProto2 = server.getPillowClientboundGameProtocol();
        check(canonicalProto1 == canonicalProto2,
                "MinecraftServer.getPillowClientboundGameProtocol() must return identical canonical instance");

        LevelChunk chunk = level.getChunk(0, 0);
        ClientboundLevelChunkWithLightPacket unsharedPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        ClientboundLevelChunkWithLightPacket sharedPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(sharedPacket).markPillowShared(sharedPacket);
        check(getChunkData(sharedPacket).isPillowShared(sharedPacket), "isPillowShared must be true for owner");
        check(!getChunkData(sharedPacket).isPillowShared(unsharedPacket), "isPillowShared must be false for different packet");

        byte[] unsharedBytes256 = encodeOnStockPipeline(canonicalProto1, unsharedPacket, 256);
        byte[] stockBytesCh1 = encodeOnStockPipeline(canonicalProto1, sharedPacket, 256);
        byte[] stockBytesCh2 = encodeOnStockPipeline(canonicalProto2, sharedPacket, 256);
        check(stockBytesCh1.length > 0, "Stock encoded chunk frame must be non-empty");
        check(Arrays.equals(stockBytesCh1, unsharedBytes256), "Shared wire-cache frame must match unshared frame byte-for-byte");
        check(Arrays.equals(stockBytesCh2, unsharedBytes256), "Second player channel frame must match unshared frame byte-for-byte");
        check(getChunkData(sharedPacket).getPillowEncodeCount() == 1,
                "Two stock channels sharing canonical protocol must encode exactly ONCE, got " + getChunkData(sharedPacket).getPillowEncodeCount());
        check(getChunkData(sharedPacket).getPillowCompressCount() == 1,
                "Two stock channels sharing canonical protocol must compress exactly ONCE, got " + getChunkData(sharedPacket).getPillowCompressCount());

        // Alternating threshold (128) reuses encoded bytes, rebuilds compressed once, then hits cache on repeat
        byte[] unsharedBytes128 = encodeOnStockPipeline(canonicalProto1, unsharedPacket, 128);
        byte[] stockBytes128a = encodeOnStockPipeline(canonicalProto1, sharedPacket, 128);
        byte[] stockBytes128b = encodeOnStockPipeline(canonicalProto2, sharedPacket, 128);
        check(Arrays.equals(stockBytes128a, unsharedBytes128) && Arrays.equals(stockBytes128b, unsharedBytes128),
                "Alternating threshold 128 frame mismatch");
        check(getChunkData(sharedPacket).getPillowEncodeCount() == 1,
                "Changing compression threshold must reuse cached encoded bytes (encodeCount=1), got " + getChunkData(sharedPacket).getPillowEncodeCount());
        check(getChunkData(sharedPacket).getPillowCompressCount() == 2,
                "Changing threshold to 128 then repeating must compress once more (compressCount=2), got " + getChunkData(sharedPacket).getPillowCompressCount());

        // Uncompressed stock pipeline (no CompressionEncoder) reuses cached encoded bytes without re-encoding
        byte[] unsharedUncomp = encodeOnUncompressedStockPipeline(canonicalProto1, unsharedPacket);
        byte[] sharedUncomp = encodeOnUncompressedStockPipeline(canonicalProto2, sharedPacket);
        check(Arrays.equals(sharedUncomp, unsharedUncomp), "Uncompressed stock frame mismatch");
        check(getChunkData(sharedPacket).getPillowEncodeCount() == 1,
                "Uncompressed stock pipeline must reuse cached encoded bytes, got " + getChunkData(sharedPacket).getPillowEncodeCount());

        // Independently bound protocol (incompatible identity) must isolate and re-encode safely
        ProtocolInfo<ClientGamePacketListener> customProto = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
                RegistryFriendlyByteBuf.decorator(server.registryAccess()));
        check(customProto != canonicalProto1, "Independently bound protocol must have distinct identity");
        byte[] customProtoBytes = encodeOnStockPipeline(customProto, sharedPacket, 256);
        check(Arrays.equals(customProtoBytes, unsharedBytes256), "Independently bound protocol output mismatch");
        check(getChunkData(sharedPacket).getPillowEncodeCount() == 2,
                "Distinct protocol identity must isolate cache and re-encode (encodeCount=2), got " + getChunkData(sharedPacket).getPillowEncodeCount());

        // Restore canonical 256 cache state on a fresh packet for plugin bypass tests
        ClientboundLevelChunkWithLightPacket bypassPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(bypassPacket).markPillowShared(bypassPacket);

        Method isStockMethod = PacketEncoder.class.getDeclaredMethod("isStockPipeline", ChannelPipeline.class);
        isStockMethod.setAccessible(true);

        // 3c. Plugin handler BEFORE prepender: isStockPipeline == false, invoked, cache bypassed (encodeCount stays 0!)
        AtomicBoolean pluginBeforeInvoked = new AtomicBoolean(false);
        EmbeddedChannel beforeCh = new EmbeddedChannel();
        beforeCh.pipeline().addLast("plugin_before", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                pluginBeforeInvoked.set(true);
                super.write(ctx, msg, promise);
            }
        });
        beforeCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        beforeCh.pipeline().addLast("compress", new CompressionEncoder(256));
        beforeCh.pipeline().addLast("encoder", new PacketEncoder<>(canonicalProto1));
        check(!(Boolean) isStockMethod.invoke(null, beforeCh.pipeline()), "isStockPipeline must be false with plugin_before");
        byte[] beforeFrame = writeAndDrain(beforeCh, bypassPacket);
        check(pluginBeforeInvoked.get(), "plugin_before handler must be invoked");
        check(Arrays.equals(beforeFrame, unsharedBytes256), "plugin_before frame mismatch");
        check(getChunkData(bypassPacket).getPillowEncodeCount() == 0,
                "plugin_before pipeline must bypass shared cache completely (encodeCount=0)");

        // Plugin handler BETWEEN compress and encoder
        AtomicBoolean pluginMidInvoked = new AtomicBoolean(false);
        EmbeddedChannel midCh = new EmbeddedChannel();
        midCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        midCh.pipeline().addLast("compress", new CompressionEncoder(256));
        midCh.pipeline().addLast("plugin_mid", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                pluginMidInvoked.set(true);
                check(msg instanceof ByteBuf, "plugin_mid must receive uncompressed ByteBuf");
                super.write(ctx, msg, promise);
            }
        });
        midCh.pipeline().addLast("encoder", new PacketEncoder<>(canonicalProto1));
        check(!(Boolean) isStockMethod.invoke(null, midCh.pipeline()), "isStockPipeline must be false with plugin_mid");
        byte[] midFrame = writeAndDrain(midCh, bypassPacket);
        check(pluginMidInvoked.get(), "plugin_mid handler must be invoked");
        check(Arrays.equals(midFrame, unsharedBytes256), "plugin_mid frame mismatch");
        check(getChunkData(bypassPacket).getPillowEncodeCount() == 0,
                "plugin_mid pipeline must bypass shared cache completely (encodeCount=0)");

        // Plugin handler AFTER encoder
        AtomicBoolean pluginAfterInvoked = new AtomicBoolean(false);
        EmbeddedChannel afterCh = new EmbeddedChannel();
        afterCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        afterCh.pipeline().addLast("compress", new CompressionEncoder(256));
        afterCh.pipeline().addLast("encoder", new PacketEncoder<>(canonicalProto1));
        afterCh.pipeline().addLast("plugin_after", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                pluginAfterInvoked.set(true);
                super.write(ctx, msg, promise);
            }
        });
        check(!(Boolean) isStockMethod.invoke(null, afterCh.pipeline()), "isStockPipeline must be false with plugin_after");
        byte[] afterFrame = writeAndDrain(afterCh, bypassPacket);
        check(pluginAfterInvoked.get(), "plugin_after handler must be invoked");
        check(Arrays.equals(afterFrame, unsharedBytes256), "plugin_after frame mismatch");
        check(getChunkData(bypassPacket).getPillowEncodeCount() == 0,
                "plugin_after pipeline must bypass shared cache completely (encodeCount=0)");

        // Inbound-only custom handler: must still disqualify stock pipeline
        EmbeddedChannel inboundCh = new EmbeddedChannel();
        inboundCh.pipeline().addLast("plugin_inbound", new ChannelInboundHandlerAdapter());
        inboundCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        inboundCh.pipeline().addLast("compress", new CompressionEncoder(256));
        inboundCh.pipeline().addLast("encoder", new PacketEncoder<>(canonicalProto1));
        check(!(Boolean) isStockMethod.invoke(null, inboundCh.pipeline()), "isStockPipeline must be false with inbound-only plugin");
        byte[] inboundFrame = writeAndDrain(inboundCh, bypassPacket);
        check(Arrays.equals(inboundFrame, unsharedBytes256), "inbound-only plugin frame mismatch");
        check(getChunkData(bypassPacket).getPillowEncodeCount() == 0,
                "inbound-only plugin pipeline must bypass shared cache completely (encodeCount=0)");

        // Stock handler subclass (subclass of CompressionEncoder): must disqualify stock pipeline!
        EmbeddedChannel subCh = new EmbeddedChannel();
        subCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        subCh.pipeline().addLast("compress", new CompressionEncoder(256) {});
        subCh.pipeline().addLast("encoder", new PacketEncoder<>(canonicalProto1));
        check(!(Boolean) isStockMethod.invoke(null, subCh.pipeline()), "isStockPipeline must reject CompressionEncoder subclass");
        byte[] subFrame = writeAndDrain(subCh, bypassPacket);
        check(Arrays.equals(subFrame, unsharedBytes256), "CompressionEncoder subclass frame mismatch");
        check(getChunkData(bypassPacket).getPillowEncodeCount() == 0,
                "CompressionEncoder subclass pipeline must bypass shared cache completely (encodeCount=0)");

        // Packet-mutating handler: appends a marker byte and must NOT contaminate a subsequent stock channel
        EmbeddedChannel mutCh = new EmbeddedChannel();
        mutCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        mutCh.pipeline().addLast("plugin_mutator", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                if (msg instanceof ByteBuf buf) {
                    ByteBuf tagged = Unpooled.buffer(buf.readableBytes() + 1);
                    tagged.writeBytes(buf);
                    tagged.writeByte(0x5A);
                    buf.release();
                    super.write(ctx, tagged, promise);
                    return;
                }
                super.write(ctx, msg, promise);
            }
        });
        mutCh.pipeline().addLast("compress", new CompressionEncoder(256));
        mutCh.pipeline().addLast("encoder", new PacketEncoder<>(canonicalProto1));
        byte[] mutatedFrame = writeAndDrain(mutCh, bypassPacket);
        check(!Arrays.equals(mutatedFrame, unsharedBytes256), "Mutating handler must alter outbound frame");
        byte[] cleanStockAfterMut = encodeOnStockPipeline(canonicalProto1, bypassPacket, 256);
        check(Arrays.equals(cleanStockAfterMut, unsharedBytes256),
                "Stock channel after mutating plugin channel must remain uncontaminated");

        // 3d. Escaping mutable views via getHeightmaps() / getReadBuffer() must disable sharing immediately
        ClientboundLevelChunkWithLightPacket mutEscapePacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(mutEscapePacket).markPillowShared(mutEscapePacket);
        encodeOnStockPipeline(canonicalProto1, mutEscapePacket, 256);
        check(getChunkData(mutEscapePacket).isPillowShared(mutEscapePacket), "Packet should be shared before escape");
        getChunkData(mutEscapePacket).getHeightmaps().clear();
        check(!getChunkData(mutEscapePacket).isPillowShared(mutEscapePacket),
                "Calling getHeightmaps() must immediately disable shared wire cache");
        byte[] afterClearFrame = encodeOnStockPipeline(canonicalProto1, mutEscapePacket, 256);
        check(!Arrays.equals(afterClearFrame, unsharedBytes256),
                "Clearing heightmaps after prior cached encode must re-encode reflecting the mutation");

        ClientboundLevelChunkWithLightPacket bufEscapePacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(bufEscapePacket).markPillowShared(bufEscapePacket);
        getChunkData(bufEscapePacket).getReadBuffer();
        check(!getChunkData(bufEscapePacket).isPillowShared(bufEscapePacket),
                "Calling getReadBuffer() must immediately disable shared wire cache");

        ClientboundLevelChunkWithLightPacket beEscapePacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(beEscapePacket).markPillowShared(beEscapePacket);
        triggerBlockEntityTagEscape(getChunkData(beEscapePacket), chunkCoord(chunk.getPos(), "x"), chunkCoord(chunk.getPos(), "z"));
        check(!getChunkData(beEscapePacket).isPillowShared(beEscapePacket),
                "Calling forEachBlockEntityTag() must immediately disable shared wire cache");

        // Post-cache lightData mutations (skyYMask flip + light update byte array flip) must NOT serve stale wire bytes
        ClientboundLevelChunkWithLightPacket lightMutPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(lightMutPacket).markPillowShared(lightMutPacket);
        byte[] beforeLightMut = encodeOnStockPipeline(canonicalProto1, lightMutPacket, 256);
        check(Arrays.equals(beforeLightMut, unsharedBytes256), "Initial lightMutPacket frame mismatch");
        check(getChunkData(lightMutPacket).getPillowEncodeCount() == 1, "Initial lightMutPacket encodeCount must be 1");
        getLightSkyYMask(getLightData(lightMutPacket)).flip(0);
        byte[] afterMaskFlip = encodeOnStockPipeline(canonicalProto1, lightMutPacket, 256);
        check(!Arrays.equals(afterMaskFlip, beforeLightMut),
                "Mutating lightData().skyYMask() after caching must NOT return stale cached frame");
        check(getChunkData(lightMutPacket).getPillowEncodeCount() == 2,
                "Mutating lightData().skyYMask() must trigger re-encode (encodeCount=2), got " + getChunkData(lightMutPacket).getPillowEncodeCount());
        if (!getLightSkyUpdates(getLightData(lightMutPacket)).isEmpty()) {
            getLightSkyUpdates(getLightData(lightMutPacket)).get(0)[0] ^= 0x5A;
            byte[] afterArrayMut = encodeOnStockPipeline(canonicalProto1, lightMutPacket, 256);
            check(!Arrays.equals(afterArrayMut, afterMaskFlip),
                    "Mutating lightData().skyUpdates() byte[] after caching must NOT return stale cached frame");
            check(getChunkData(lightMutPacket).getPillowEncodeCount() == 3,
                    "Mutating lightData().skyUpdates() must trigger re-encode (encodeCount=3), got " + getChunkData(lightMutPacket).getPillowEncodeCount());
        }

        // Verify PillowCompressedFrame.writeTo and writePillowEncoded never pass private byte[] to overridable writeBytes(byte[])
        net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.PillowCompressedFrame frameObj =
                getChunkData(sharedPacket).getOrBuildPillowCompressed(canonicalProto1, sharedPacket, 256);
        check(frameObj != null && frameObj.compressedLength() > 0, "PillowCompressedFrame must be non-null");
        AtomicBoolean byteArrayMethodCalled = new AtomicBoolean(false);
        AtomicBoolean readOnlyByteBufferSeen = new AtomicBoolean(false);
        ByteBuf hostileDst = new net.minecraft.network.FriendlyByteBuf(Unpooled.buffer(frameObj.compressedLength())) {
            @Override
            public net.minecraft.network.FriendlyByteBuf writeBytes(byte[] src) {
                byteArrayMethodCalled.set(true);
                return super.writeBytes(src);
            }

            @Override
            public net.minecraft.network.FriendlyByteBuf writeBytes(byte[] src, int srcIndex, int length) {
                byteArrayMethodCalled.set(true);
                return super.writeBytes(src, srcIndex, length);
            }

            @Override
            public net.minecraft.network.FriendlyByteBuf writeBytes(java.nio.ByteBuffer src) {
                check(src.isReadOnly() && !src.hasArray(), "Destination must receive read-only ByteBuffer with hasArray()==false");
                readOnlyByteBufferSeen.set(true);
                return super.writeBytes(src);
            }
        };
        ByteBuf copy2 = Unpooled.buffer(frameObj.compressedLength());
        try {
            frameObj.writeTo(hostileDst);
            check(!byteArrayMethodCalled.get() && readOnlyByteBufferSeen.get(),
                    "PillowCompressedFrame.writeTo must use read-only ByteBuffer (never expose private byte[])");
            hostileDst.setByte(0, hostileDst.getByte(0) ^ 0xFF);
            frameObj.writeTo(copy2);
            check(hostileDst.getByte(0) != copy2.getByte(0), "Mutating destination ByteBuf must NOT corrupt PillowCompressedFrame");
            readOnlyByteBufferSeen.set(false);
            hostileDst.clear();
            getChunkData(sharedPacket).writePillowEncoded(canonicalProto1, sharedPacket, hostileDst);
            check(!byteArrayMethodCalled.get() && readOnlyByteBufferSeen.get(),
                    "writePillowEncoded must use read-only ByteBuffer (never expose private byte[])");
        } finally {
            hostileDst.release();
            copy2.release();
        }

        // 3e. Concurrency stress: 8 threads x 50 encodes using canonical protocol -> encodeCount==1 && compressCount==1
        ClientboundLevelChunkWithLightPacket concurrentPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        getChunkData(concurrentPacket).markPillowShared(concurrentPacket);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Integer>> jobs = new ArrayList<>();
            for (int t = 0; t < 8; ++t) {
                jobs.add(() -> {
                    ProtocolInfo<ClientGamePacketListener> threadProto = server.getPillowClientboundGameProtocol();
                    for (int iter = 0; iter < 50; ++iter) {
                        byte[] frame = encodeOnStockPipeline(threadProto, concurrentPacket, 256);
                        if (!Arrays.equals(frame, unsharedBytes256)) {
                            throw new AssertionError("Concurrent shared frame mismatch on iter " + iter);
                        }
                    }
                    return 50;
                });
            }
            int total = 0;
            for (Future<Integer> f : pool.invokeAll(jobs)) {
                total += f.get();
            }
            check(total == 400, "Expected 400 concurrent encodes, got " + total);
            check(getChunkData(concurrentPacket).getPillowEncodeCount() == 1,
                    "400 concurrent encodes on canonical protocol must encode ONCE, got "
                            + getChunkData(concurrentPacket).getPillowEncodeCount());
            check(getChunkData(concurrentPacket).getPillowCompressCount() == 1,
                    "400 concurrent encodes on canonical protocol must compress ONCE, got "
                            + getChunkData(concurrentPacket).getPillowCompressCount());
        } finally {
            pool.shutdownNow();
        }
        return sizes.length + 415;
    }

    private static byte[] encodeOnStockPipeline(ProtocolInfo<ClientGamePacketListener> proto,
            ClientboundLevelChunkWithLightPacket packet, int threshold) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        ch.pipeline().addLast("compress", new CompressionEncoder(threshold));
        ch.pipeline().addLast("encoder", new PacketEncoder<>(proto));
        return writeAndDrain(ch, packet);
    }

    private static byte[] encodeOnUncompressedStockPipeline(ProtocolInfo<ClientGamePacketListener> proto,
            ClientboundLevelChunkWithLightPacket packet) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        ch.pipeline().addLast("encoder", new PacketEncoder<>(proto));
        return writeAndDrain(ch, packet);
    }

    private static byte[] writeAndDrain(EmbeddedChannel ch, Object packet) {
        try {
            check(ch.writeOutbound(packet), "writeOutbound returned false");
            ByteBuf out = ch.readOutbound();
            check(out != null, "readOutbound returned null");
            try {
                byte[] bytes = new byte[out.readableBytes()];
                out.readBytes(bytes);
                check(ch.readOutbound() == null, "Unexpected extra outbound frame");
                return bytes;
            } finally {
                out.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static int chunkCoord(Object chunkPos, String name) throws Exception {
        try {
            return (Integer) chunkPos.getClass().getMethod(name).invoke(chunkPos);
        } catch (NoSuchMethodException ignored) {
            return chunkPos.getClass().getField(name).getInt(chunkPos);
        }
    }

    // 4. StrictJsonParser.parse(InputStream) Parity (Boundaries, Split UTF-8, Throttled, Reentrant, I/O Recovery)
    private int verifyStrictJsonParser() {
        StringBuilder big = new StringBuilder(40 * 1024);
        big.append("{\"items\":[");
        for (int i = 0; i < 1200; ++i) {
            if (i > 0) big.append(',');
            big.append("{\"id\":").append(i).append(",\"label\":\"entry_").append(i).append("_padding_value_xyz\"}");
        }
        big.append("]}");
        check(big.toString().getBytes(StandardCharsets.UTF_8).length > 32 * 1024, "Oversized test JSON must exceed 32 KiB");

        // Exact boundary byte lengths around 16,384 (16383, 16384, 16385)
        String b16383 = makeExactLengthJson(16383);
        String b16384 = makeExactLengthJson(16384);
        String b16385 = makeExactLengthJson(16385);
        check(b16383.getBytes(StandardCharsets.UTF_8).length == 16383, "b16383 exact byte length");
        check(b16384.getBytes(StandardCharsets.UTF_8).length == 16384, "b16384 exact byte length");
        check(b16385.getBytes(StandardCharsets.UTF_8).length == 16385, "b16385 exact byte length");

        // 4-byte UTF-8 emoji straddling the 16,384-byte inline buffer boundary (bytes 16382..16385)
        StringBuilder splitEmoji = new StringBuilder(16420);
        splitEmoji.append("{\"s\":\"");
        while (splitEmoji.length() < 16382) {
            splitEmoji.append('a');
        }
        splitEmoji.append("\uD83D\uDE80tail\"}");
        byte[] splitEmojiBytes = splitEmoji.toString().getBytes(StandardCharsets.UTF_8);
        check(splitEmojiBytes.length == 16382 + 4 + 6, "splitEmoji exact boundary alignment");

        String[] validCases = {
            "{\"a\":1,\"b\":[true,false,null,\"hello\"]}",
            "{\"utf8\":\"日本語🚀éàüΩ\"}",
            b16383,
            b16384,
            b16385,
            splitEmoji.toString(),
            big.toString()
        };
        for (String json : validCases) {
            byte[] raw = json.getBytes(StandardCharsets.UTF_8);
            AtomicBoolean closed = new AtomicBoolean(false);
            InputStream tracked = new FilterInputStream(new ByteArrayInputStream(raw)) {
                @Override
                public void close() throws IOException {
                    closed.set(true);
                    super.close();
                }
            };
            JsonElement fromStream = StrictJsonParser.parse(tracked);
            check(!closed.get(), "StrictJsonParser.parse(InputStream) must NOT close caller-owned stream for len=" + raw.length);
            JsonElement fromReader = StrictJsonParser.parse(new InputStreamReader(new ByteArrayInputStream(raw), StandardCharsets.UTF_8));
            check(fromStream.equals(fromReader), "StrictJsonParser stream vs reader mismatch for len=" + raw.length);
        }

        // Throttled 1-byte-at-a-time InputStream across 16385-byte payload
        byte[] throttledRaw = b16385.getBytes(StandardCharsets.UTF_8);
        InputStream oneByteStream = new ByteArrayInputStream(throttledRaw) {
            @Override
            public int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(1, len));
            }
        };
        JsonElement throttledParsed = StrictJsonParser.parse(oneByteStream);
        check(throttledParsed.equals(StrictJsonParser.parse(b16385)), "Throttled 1-byte InputStream mismatch");

        // Nested reentrant parse() inside custom InputStream.read()
        AtomicBoolean nestedRan = new AtomicBoolean(false);
        InputStream reentrantStream = new ByteArrayInputStream("{\"outer\":1}".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public int read(byte[] b, int off, int len) {
                if (nestedRan.compareAndSet(false, true)) {
                    JsonElement inner = StrictJsonParser.parse(new ByteArrayInputStream("{\"inner\":99}".getBytes(StandardCharsets.UTF_8)));
                    check(inner.getAsJsonObject().get("inner").getAsInt() == 99, "Nested reentrant parse failed");
                }
                return super.read(b, off, len);
            }
        };
        JsonElement outerParsed = StrictJsonParser.parse(reentrantStream);
        check(nestedRan.get() && outerParsed.getAsJsonObject().get("outer").getAsInt() == 1, "Reentrant parse mismatch");

        // Injected IOException mid-stream followed by scratch recovery
        InputStream failingStream = new InputStream() {
            private int count;
            @Override
            public int read() throws IOException {
                if (count++ > 2) throw new IOException("injected-io-boom");
                return '{';
            }
        };
        boolean ioThrew = false;
        try {
            StrictJsonParser.parse(failingStream);
        } catch (JsonParseException expected) {
            ioThrew = expected.getCause() instanceof IOException;
        }
        check(ioThrew, "Injected IOException must throw JsonParseException wrapping IOException");
        JsonElement recovered = StrictJsonParser.parse(new ByteArrayInputStream("{\"recovered\":true}".getBytes(StandardCharsets.UTF_8)));
        check(recovered.getAsJsonObject().get("recovered").getAsBoolean(), "Scratch buffer must recover cleanly after IOException");

        // UTF-8 BOM parity
        byte[] bomBytes = "\uFEFF{\"bom\":42}".getBytes(StandardCharsets.UTF_8);
        JsonElement bomStream = null;
        Throwable bomStreamErr = null;
        try {
            bomStream = StrictJsonParser.parse(new ByteArrayInputStream(bomBytes));
        } catch (Throwable t) {
            bomStreamErr = t;
        }
        JsonElement bomReader = null;
        Throwable bomReaderErr = null;
        try {
            bomReader = StrictJsonParser.parse(new InputStreamReader(new ByteArrayInputStream(bomBytes), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            bomReaderErr = t;
        }
        if (bomReaderErr != null) {
            check(bomStreamErr != null && bomStreamErr.getClass() == bomReaderErr.getClass(),
                    "BOM error parity mismatch: stream=" + bomStreamErr + " reader=" + bomReaderErr);
        } else {
            check(bomStreamErr == null && bomReader.equals(bomStream), "BOM parsed element parity mismatch");
        }

        // Trailing garbage & malformed JSON
        boolean trailingThrew = false;
        try {
            StrictJsonParser.parse(new ByteArrayInputStream("{\"a\":1} garbage".getBytes(StandardCharsets.UTF_8)));
        } catch (JsonSyntaxException expected) {
            trailingThrew = true;
        }
        check(trailingThrew, "Trailing garbage must throw JsonSyntaxException");

        boolean malformedThrew = false;
        try {
            StrictJsonParser.parse(new ByteArrayInputStream("{\"a\":".getBytes(StandardCharsets.UTF_8)));
        } catch (JsonSyntaxException expected) {
            malformedThrew = true;
        }
        check(malformedThrew, "Malformed JSON must throw JsonSyntaxException");

        return validCases.length + 6;
    }

    private static String makeExactLengthJson(int byteLen) {
        String prefix = "{\"p\":\"";
        String suffix = "\"}";
        int fill = byteLen - prefix.length() - suffix.length();
        char[] chars = new char[fill];
        Arrays.fill(chars, 'x');
        return prefix + new String(chars) + suffix;
    }

    // 5. Language.loadFromJson Parity (Whole-doc validation, Duplicate-key last-wins, Stream ownership)
    private int verifyLanguageLoadFromJson() {
        check(Language.getInstance().has("block.minecraft.stone"), "Default Language instance must have stone key");

        String sample = "{\"plain\":\"Stone\",\"s\":\"Hello %s\",\"d\":\"Count %1$d\",\"f\":\"Val %2$.2f\",\"mix\":\"%1$s has %2$d and %3$.1f\",\"num\":42,\"bool\":true}";
        Map<String, String> out = new LinkedHashMap<>();
        AtomicBoolean streamClosed = new AtomicBoolean(false);
        InputStream trackedOk = new FilterInputStream(new ByteArrayInputStream(sample.getBytes(StandardCharsets.UTF_8))) {
            @Override
            public void close() throws IOException {
                streamClosed.set(true);
                super.close();
            }
        };
        Language.loadFromJson(trackedOk, out::put);
        check(!streamClosed.get(), "Language.loadFromJson must NOT close caller-owned InputStream");
        check("Stone".equals(out.get("plain")), "plain mismatch: " + out.get("plain"));
        check("Hello %s".equals(out.get("s")), "%s mismatch: " + out.get("s"));
        check("Count %1$s".equals(out.get("d")), "%1$d mismatch: " + out.get("d"));
        check("Val %2$s".equals(out.get("f")), "%2$.2f mismatch: " + out.get("f"));
        check("%1$s has %2$s and %3$s".equals(out.get("mix")), "mix mismatch: " + out.get("mix"));
        check("42".equals(out.get("num")), "num mismatch: " + out.get("num"));
        check("true".equals(out.get("bool")), "bool mismatch: " + out.get("bool"));

        // Duplicate keys: must emit final value ONCE, including when earlier duplicate had non-string JSON (Gson JsonObject parity)
        String dupJson = "{\"dup\":\"first\",\"other\":\"ok\",\"dup\":\"second\"}";
        List<String> dupEvents = new ArrayList<>();
        Language.loadFromJson(new ByteArrayInputStream(dupJson.getBytes(StandardCharsets.UTF_8)), (k, v) -> dupEvents.add(k + "=" + v));
        check(dupEvents.equals(List.of("dup=second", "other=ok")),
                "Duplicate keys must retain final value with single callback, got " + dupEvents);

        String dupNullOverwritten = "{\"k\":null,\"k\":\"valid\"}";
        List<String> dupNullEvents = new ArrayList<>();
        Language.loadFromJson(new ByteArrayInputStream(dupNullOverwritten.getBytes(StandardCharsets.UTF_8)), (k, v) -> dupNullEvents.add(k + "=" + v));
        check(dupNullEvents.equals(List.of("k=valid")),
                "Overwritten null duplicate key must match Gson JsonObject parity, got " + dupNullEvents);

        // Malformed / trailing inputs: must throw JsonParseException with ZERO consumer side effects and NOT close stream
        String[] invalid = {"[1,2]", "{\"k\":{\"nested\":1}}", "{\"k\":null}", "{\"k\":\"valid\",\"k\":null}", "{\"ok\":\"1\",\"k\":", "{\"ok\":\"1\"} trailing"};
        for (String bad : invalid) {
            AtomicInteger callbacks = new AtomicInteger(0);
            AtomicBoolean badClosed = new AtomicBoolean(false);
            InputStream trackedBad = new FilterInputStream(new ByteArrayInputStream(bad.getBytes(StandardCharsets.UTF_8))) {
                @Override
                public void close() throws IOException {
                    badClosed.set(true);
                    super.close();
                }
            };
            boolean threw = false;
            try {
                Language.loadFromJson(trackedBad, (k, v) -> callbacks.incrementAndGet());
            } catch (JsonParseException expected) {
                threw = true;
            }
            check(threw, "Language.loadFromJson must throw JsonParseException on invalid input: " + bad);
            check(callbacks.get() == 0, "Malformed/trailing language JSON must invoke consumer 0 times, got " + callbacks.get() + " for " + bad);
            check(!badClosed.get(), "Language.loadFromJson must not close caller stream on error for " + bad);
        }
        return out.size() + invalid.length + 2;
    }

    // 6. Biome.getTemperature Parity (Constant coords + varying seaLevel + forced slot collisions)
    private int verifyBiomeTemperature(MinecraftServer server) throws Exception {
        Registry<Biome> biomeRegistry = server.registryAccess().lookupOrThrow(Registries.BIOME);
        Method refMethod = Biome.class.getDeclaredMethod("getHeightAdjustedTemperature", BlockPos.class, int.class);
        refMethod.setAccessible(true);

        List<Holder.Reference<Biome>> allBiomes = biomeRegistry.listElements().toList();
        int[] ys = {-64, 0, 64, 80, 81, 128, 256};
        int[] seaLevels = {63, 0, 32, 100};
        int checks = 0;

        for (Holder.Reference<Biome> ref : allBiomes) {
            Biome biome = ref.value();
            for (int pass = 0; pass < 2; ++pass) {
                for (int seaLevel : seaLevels) {
                    for (int y : ys) {
                        // Hold coordinates constant across seaLevel values to verify seaLevel cache key isolation
                        BlockPos pos = new BlockPos(123 + y, y, -456);
                        float actual = biome.getTemperature(pos, seaLevel);
                        float expected = (Float) refMethod.invoke(biome, pos, seaLevel);
                        check(Float.floatToRawIntBits(actual) == Float.floatToRawIntBits(expected),
                                "Biome " + ref.key().identifier() + " temp mismatch at y=" + y + " sea=" + seaLevel
                                        + " actual=" + actual + " expected=" + expected);
                        checks++;
                    }
                }
            }
        }

        // Force direct-mapped slot collisions between two distinct biomes with different base temperatures
        Biome b1 = null;
        Biome b2 = null;
        for (Holder.Reference<Biome> ref : allBiomes) {
            Biome b = ref.value();
            if (b1 == null) {
                b1 = b;
            } else if (Float.floatToRawIntBits(b.getBaseTemperature()) != Float.floatToRawIntBits(b1.getBaseTemperature())) {
                b2 = b;
                break;
            }
        }
        check(b1 != null && b2 != null, "Need two distinct biomes for collision test");
        BlockPos p1 = new BlockPos(100, 140, 100);
        int slot1 = tempCacheSlot(b1, p1, 63);
        BlockPos p2 = null;
        for (int dy = 0; dy < 1024; ++dy) {
            BlockPos cand = new BlockPos(100, 100 + dy, 200);
            if (tempCacheSlot(b2, cand, 63) == slot1) {
                p2 = cand;
                break;
            }
        }
        check(p2 != null, "Could not find direct-mapped slot collision coordinate");
        float e1 = (Float) refMethod.invoke(b1, p1, 63);
        float e2 = (Float) refMethod.invoke(b2, p2, 63);
        for (int iter = 0; iter < 8; ++iter) {
            check(Float.floatToRawIntBits(b1.getTemperature(p1, 63)) == Float.floatToRawIntBits(e1),
                    "Slot collision corrupted b1 temperature");
            check(Float.floatToRawIntBits(b2.getTemperature(p2, 63)) == Float.floatToRawIntBits(e2),
                    "Slot collision corrupted b2 temperature");
            checks += 2;
        }
        check(checks > 1000, "Expected > 1000 biome temperature checks, got " + checks);
        return checks;
    }

    private static int tempCacheSlot(Biome biome, BlockPos pos, int seaLevel) {
        long key = pos.asLong();
        int hash = System.identityHashCode(biome) ^ (int) (key ^ (key >>> 32)) ^ (seaLevel * 0x9E3779B9);
        hash ^= (hash >>> 16);
        return hash & 1023;
    }

    // 7. GeodeFeature Real End-to-End Reversed Bounds Parity & Integer.MAX_VALUE Overflow Safety
    private static Object invokeNoArg(Object target, String primary, String fallback) throws Exception {
        try {
            Method m = target.getClass().getMethod(primary);
            return m.invoke(target);
        } catch (NoSuchMethodException e) {
            Method m = target.getClass().getMethod(fallback);
            return m.invoke(target);
        }
    }

    private static net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData getChunkData(ClientboundLevelChunkWithLightPacket pkt) {
        try {
            return (net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData) invokeNoArg(pkt, "chunkData", "getChunkData");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData getLightData(ClientboundLevelChunkWithLightPacket pkt) {
        try {
            return (net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData) invokeNoArg(pkt, "lightData", "getLightData");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static BitSet getLightSkyYMask(net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData light) {
        try {
            return (BitSet) invokeNoArg(light, "skyYMask", "getSkyYMask");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<byte[]> getLightSkyUpdates(net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData light) {
        try {
            return (List<byte[]>) invokeNoArg(light, "skyUpdates", "getSkyUpdates");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void triggerBlockEntityTagEscape(net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData data, int cx, int cz) {
        try {
            net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput noop = (p, t, tag) -> {};
            try {
                Method m = data.getClass().getMethod("forEachBlockEntityTag", int.class, int.class,
                        net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput.class);
                m.invoke(data, cx, cz, noop);
            } catch (NoSuchMethodException e) {
                Method m = data.getClass().getMethod("getBlockEntitiesTagsConsumer", int.class, int.class);
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput> c =
                        (java.util.function.Consumer<net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.BlockEntityTagOutput>) m.invoke(data, cx, cz);
                c.accept(noop);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private interface GeodeRunner {
        boolean place(ServerLevel level, LegacyRandomSource rng, BlockPos origin) throws Exception;
    }

    private static GeodeRunner makeGeodeRunner(MinecraftServer server, int minOff, int maxOff) throws Exception {
        if (GeodeFeature.class.isRecord()) {
            Field featKeyField = Registries.class.getField("FEATURE");
            @SuppressWarnings("unchecked")
            net.minecraft.resources.ResourceKey<Registry<Object>> featKey =
                    (net.minecraft.resources.ResourceKey<Registry<Object>>) featKeyField.get(null);
            Registry<Object> featureReg = server.registryAccess().lookupOrThrow(featKey);
            Object stock = featureReg.getValue(Identifier.withDefaultNamespace("amethyst_geode"));
            check(stock instanceof GeodeFeature, "Expected amethyst_geode Feature to be GeodeFeature, got " + stock);
            java.lang.reflect.Constructor<?> ctor = GeodeFeature.class.getDeclaredConstructors()[0];
            Object geode = ctor.newInstance(
                    GeodeFeature.class.getMethod("blockSettings").invoke(stock),
                    GeodeFeature.class.getMethod("layerSettings").invoke(stock),
                    GeodeFeature.class.getMethod("crackSettings").invoke(stock),
                    GeodeFeature.class.getMethod("usePotentialPlacementsChance").invoke(stock),
                    GeodeFeature.class.getMethod("useAlternateLayer0Chance").invoke(stock),
                    GeodeFeature.class.getMethod("placementsRequireLayer0Alternate").invoke(stock),
                    GeodeFeature.class.getMethod("outerWallDistance").invoke(stock),
                    GeodeFeature.class.getMethod("distributionPoints").invoke(stock),
                    GeodeFeature.class.getMethod("pointOffset").invoke(stock),
                    minOff, maxOff,
                    GeodeFeature.class.getMethod("noiseMultiplier").invoke(stock),
                    64);
            Method placeM = GeodeFeature.class.getMethod("place",
                    net.minecraft.world.level.WorldGenLevel.class,
                    net.minecraft.world.level.chunk.ChunkGenerator.class,
                    net.minecraft.util.RandomSource.class,
                    BlockPos.class);
            return (lvl, rng, orig) -> (Boolean) placeM.invoke(geode, lvl, lvl.getChunkSource().getGenerator(), rng, orig);
        } else {
            Field cfKeyField = Registries.class.getField("CONFIGURED_FEATURE");
            @SuppressWarnings("unchecked")
            net.minecraft.resources.ResourceKey<Registry<Object>> cfKey =
                    (net.minecraft.resources.ResourceKey<Registry<Object>>) cfKeyField.get(null);
            Registry<Object> cfReg = server.registryAccess().lookupOrThrow(cfKey);
            Object cf = cfReg.getValue(Identifier.withDefaultNamespace("amethyst_geode"));
            check(cf != null, "Expected configured amethyst_geode feature");
            Object geodeFeature = cf.getClass().getMethod("feature").invoke(cf);
            Object stockCfg = cf.getClass().getMethod("config").invoke(cf);
            check(geodeFeature instanceof GeodeFeature, "Expected GeodeFeature, got " + geodeFeature);
            Class<?> cfgClass = stockCfg.getClass();
            java.lang.reflect.Constructor<?> cfgCtor = cfgClass.getDeclaredConstructors()[0];
            java.util.function.Function<String, Object> readCfg = (prop) -> {
                try {
                    try {
                        return cfgClass.getMethod(prop).invoke(stockCfg);
                    } catch (NoSuchMethodException e) {
                        return cfgClass.getField(prop).get(stockCfg);
                    }
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            };
            Object customCfg = cfgCtor.newInstance(
                    readCfg.apply("geodeBlockSettings"),
                    readCfg.apply("geodeLayerSettings"),
                    readCfg.apply("geodeCrackSettings"),
                    readCfg.apply("usePotentialPlacementsChance"),
                    readCfg.apply("useAlternateLayer0Chance"),
                    readCfg.apply("placementsRequireLayer0Alternate"),
                    readCfg.apply("outerWallDistance"),
                    readCfg.apply("distributionPoints"),
                    readCfg.apply("pointOffset"),
                    minOff, maxOff,
                    readCfg.apply("noiseMultiplier"),
                    64);
            Class<?> fpcClass = Class.forName("net.minecraft.world.level.levelgen.feature.FeaturePlaceContext");
            java.lang.reflect.Constructor<?> fpcCtor = fpcClass.getDeclaredConstructors()[0];
            Method placeM = GeodeFeature.class.getMethod("place", fpcClass);
            return (lvl, rng, orig) -> {
                Object ctx = fpcCtor.newInstance(java.util.Optional.empty(), lvl, lvl.getChunkSource().getGenerator(), rng, orig, customCfg);
                return (Boolean) placeM.invoke(geodeFeature, ctx);
            };
        }
    }

    private int verifyGeodeBoundsNormalization(MinecraftServer server, ServerLevel level) throws Exception {
        // 7a. Real GeodeFeature.place() differential check: normal (-4, 4) vs reversed (4, -4) offsets
        GeodeRunner normalGeode = makeGeodeRunner(server, -4, 4);
        GeodeRunner reversedGeode = makeGeodeRunner(server, 4, -4);

        BlockPos origin = new BlockPos(32, 32, 32);
        int radius = 5;
        int span = radius * 2 + 1;
        BlockState[] normalSnap = new BlockState[span * span * span];
        BlockState[] reversedSnap = new BlockState[span * span * span];

        // Fill box with stone, run normalGeode
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dy = -radius; dy <= radius; ++dy) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    level.setBlock(origin.offset(dx, dy, dz), Blocks.STONE.defaultBlockState(), 2);
                }
            }
        }
        LegacyRandomSource rngNormal = new LegacyRandomSource(0x6E0DE263L);
        check(normalGeode.place(level, rngNormal, origin),
                "normalGeode.place() must return true");
        long rngAfterNormal = rngNormal.nextLong();
        int nonStoneCount = 0;
        int idx = 0;
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dy = -radius; dy <= radius; ++dy) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    BlockState s = level.getBlockState(origin.offset(dx, dy, dz));
                    normalSnap[idx++] = s;
                    if (s != Blocks.STONE.defaultBlockState()) nonStoneCount++;
                }
            }
        }
        check(nonStoneCount > 0, "normalGeode must place non-stone blocks");

        // Refill same box with stone, run reversedGeode with identical RNG seed
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dy = -radius; dy <= radius; ++dy) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    level.setBlock(origin.offset(dx, dy, dz), Blocks.STONE.defaultBlockState(), 2);
                }
            }
        }
        LegacyRandomSource rngReversed = new LegacyRandomSource(0x6E0DE263L);
        check(reversedGeode.place(level, rngReversed, origin),
                "reversedGeode.place() must return true");
        long rngAfterReversed = rngReversed.nextLong();
        check(rngAfterReversed == rngAfterNormal,
                "Reversed geode offsets diverged in RNG consumption: " + rngAfterReversed + " vs " + rngAfterNormal);
        idx = 0;
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dy = -radius; dy <= radius; ++dy) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    reversedSnap[idx++] = level.getBlockState(origin.offset(dx, dy, dz));
                }
            }
        }
        check(Arrays.equals(normalSnap, reversedSnap),
                "Reversed geode offsets (4, -4) must produce identical block placement to (-4, 4)");

        // 7b. Overflowing 32-bit int volume (1023, -1024 -> 2048^3 == 0 in int) must match Vanilla 0-iteration return instantly
        GeodeRunner overflowGeode = makeGeodeRunner(server, 1023, -1024);
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dy = -radius; dy <= radius; ++dy) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    level.setBlock(origin.offset(dx, dy, dz), Blocks.STONE.defaultBlockState(), 2);
                }
            }
        }
        long t0 = System.nanoTime();
        check(overflowGeode.place(level, new LegacyRandomSource(0x6E0DE263L), origin),
                "overflowGeode.place() must return true like Vanilla");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        check(elapsedMs < 2000L, "overflowGeode(1023, -1024) must finish instantly (Vanilla 0-iteration wrap), took " + elapsedMs + "ms");
        int overflowPlaced = 0;
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dy = -radius; dy <= radius; ++dy) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    if (level.getBlockState(origin.offset(dx, dy, dz)) != Blocks.STONE.defaultBlockState()) {
                        overflowPlaced++;
                    }
                }
            }
        }
        check(overflowPlaced == 0, "overflowGeode(1023, -1024) must place 0 blocks (Vanilla int volume wrap), placed " + overflowPlaced);

        // 7c. Exact BlockPos.betweenClosed + Integer.MAX_VALUE boundary termination check
        int[][] cases = {
            {10, 20, 30, -2, 2},
            {10, 20, 30, 2, -2},
            {10, 20, 30, 0, 0},
            {Integer.MAX_VALUE - 1, Integer.MAX_VALUE - 1, Integer.MAX_VALUE - 1, 0, 1}
        };
        int visited = nonStoneCount;
        for (int[] c : cases) {
            int ox = c[0], oy = c[1], oz = c[2], minOff = c[3], maxOff = c[4];
            BlockPos o = new BlockPos(ox, oy, oz);
            List<BlockPos> expected = new ArrayList<>();
            for (BlockPos p : BlockPos.betweenClosed(o.offset(minOff, minOff, minOff), o.offset(maxOff, maxOff, maxOff))) {
                expected.add(p.immutable());
            }
            int minX = Math.min(ox + minOff, ox + maxOff);
            int maxX = Math.max(ox + minOff, ox + maxOff);
            int minY = Math.min(oy + minOff, oy + maxOff);
            int maxY = Math.max(oy + minOff, oy + maxOff);
            int minZ = Math.min(oz + minOff, oz + maxOff);
            int maxZ = Math.max(oz + minOff, oz + maxOff);
            List<BlockPos> actual = new ArrayList<>();
            for (int z = minZ; ; ++z) {
                for (int y = minY; ; ++y) {
                    for (int x = minX; ; ++x) {
                        actual.add(new BlockPos(x, y, z));
                        if (x == maxX) break;
                    }
                    if (y == maxY) break;
                }
                if (z == maxZ) break;
            }
            check(actual.equals(expected), "Geode normalized bounds diverged from BlockPos.betweenClosed for case " + Arrays.toString(c));
            visited += actual.size();
        }
        return visited;
    }

    // 8. MultifaceBlock.pack Parity
    private int verifyMultifacePack() {
        Direction[] dirs = Direction.values();
        for (int mask = 0; mask < 64; ++mask) {
            EnumSet<Direction> enumSet = EnumSet.noneOf(Direction.class);
            List<Direction> list = new ArrayList<>();
            for (int i = 0; i < 6; ++i) {
                if ((mask & (1 << i)) != 0) {
                    enumSet.add(dirs[i]);
                    list.add(dirs[i]);
                }
            }
            byte packedEnum = MultifaceBlock.pack(enumSet);
            byte packedList = MultifaceBlock.pack(list);
            check(packedEnum == packedList, "MultifaceBlock.pack mismatch for mask=" + mask);
            check(MultifaceBlock.unpack(packedEnum).equals(enumSet), "MultifaceBlock.unpack mismatch for mask=" + mask);
        }
        return 64;
    }

    // 9. BulkSectionAccess.reset() (including live unclosed reset) & close() Parity
    private int verifyBulkSectionAccess(ServerLevel level) throws Exception {
        Field levelField = BulkSectionAccess.class.getDeclaredField("level");
        Field inlineCountField = BulkSectionAccess.class.getDeclaredField("inlineCount");
        Field inlineSectionsField = BulkSectionAccess.class.getDeclaredField("inlineSections");
        Field lastSectionField = BulkSectionAccess.class.getDeclaredField("lastSection");
        Field acquiredSectionsField = BulkSectionAccess.class.getDeclaredField("acquiredSections");
        levelField.setAccessible(true);
        inlineCountField.setAccessible(true);
        inlineSectionsField.setAccessible(true);
        lastSectionField.setAccessible(true);
        acquiredSectionsField.setAccessible(true);

        BulkSectionAccess access = new BulkSectionAccess(level);
        BlockPos[] probes = {
            new BlockPos(0, 0, 0),
            new BlockPos(0, 16, 0),
            new BlockPos(0, 32, 0),
            new BlockPos(0, 48, 0),
            new BlockPos(0, 64, 0),
            new BlockPos(0, 80, 0)
        };
        for (BlockPos p : probes) {
            check(access.getBlockState(p) == level.getBlockState(p), "BulkSectionAccess mismatch at " + p);
        }
        access.close();
        check(levelField.get(access) == null, "BulkSectionAccess.close() must clear level ref");
        check(inlineCountField.getInt(access) == 0, "BulkSectionAccess.close() must zero inlineCount");
        check(lastSectionField.get(access) == null, "BulkSectionAccess.close() must clear lastSection");
        Object[] inlineArr = (Object[]) inlineSectionsField.get(access);
        for (int i = 0; i < inlineArr.length; ++i) {
            check(inlineArr[i] == null, "BulkSectionAccess.close() must clear inlineSections[" + i + "]");
        }
        Map<?, ?> overflow = (Map<?, ?>) acquiredSectionsField.get(access);
        check(overflow == null || overflow.isEmpty(), "BulkSectionAccess.close() must clear acquiredSections");

        // Reset after close and acquire 6 sections again
        access.reset(level);
        for (BlockPos p : probes) {
            check(access.getBlockState(p) == level.getBlockState(p), "BulkSectionAccess reuse mismatch at " + p);
        }
        check(inlineCountField.getInt(access) == 4, "Expected 4 inline acquisitions before live reset");
        Map<?, ?> overflowBeforeLiveReset = (Map<?, ?>) acquiredSectionsField.get(access);
        check(overflowBeforeLiveReset != null && overflowBeforeLiveReset.size() == 2,
                "Expected 2 overflow acquisitions before live reset");

        // Live reset WITHOUT prior close(): must release prior acquisitions and clear overflow map cleanly
        access.reset(level);
        check(inlineCountField.getInt(access) == 0, "Live reset() must zero inlineCount");
        for (int i = 0; i < inlineArr.length; ++i) {
            check(inlineArr[i] == null, "Live reset() must clear inlineSections[" + i + "]");
        }
        check(overflowBeforeLiveReset.isEmpty(), "Live reset() must clear overflow acquiredSections");
        for (BlockPos p : probes) {
            check(access.getBlockState(p) == level.getBlockState(p), "BulkSectionAccess post-live-reset mismatch at " + p);
        }
        access.close();
        check(levelField.get(access) == null, "BulkSectionAccess final close() must clear level ref");
        return probes.length * 3;
    }

    private static int getCommandRootCount(Commands cmds) throws Exception {
        com.mojang.brigadier.CommandDispatcher<?> dispatcher;
        try {
            Method m = Commands.class.getMethod("getDispatcher");
            dispatcher = (com.mojang.brigadier.CommandDispatcher<?>) m.invoke(cmds);
        } catch (NoSuchMethodException e) {
            Field f = Commands.class.getField("dispatcher");
            dispatcher = (com.mojang.brigadier.CommandDispatcher<?>) f.get(cmds);
        }
        return dispatcher.getRoot().getChildren().size();
    }

    private static Commands createVanillaDedicatedCommands(Object lookup, Object enabledFeatures) throws Exception {
        try {
            Method simple1 = CommandBuildContext.class.getMethod("simple", net.minecraft.world.flag.FeatureFlagSet.class);
            CommandBuildContext ctx = (CommandBuildContext) simple1.invoke(null, enabledFeatures);
            Method createVanilla = Commands.class.getMethod("createVanilla", Commands.CommandSelection.class, CommandBuildContext.class);
            return (Commands) createVanilla.invoke(null, Commands.CommandSelection.DEDICATED, ctx);
        } catch (NoSuchMethodException e) {
            Method simple2 = CommandBuildContext.class.getMethod("simple", net.minecraft.core.HolderLookup.Provider.class, net.minecraft.world.flag.FeatureFlagSet.class);
            CommandBuildContext ctx = (CommandBuildContext) simple2.invoke(null, lookup, enabledFeatures);
            return Commands.class.getConstructor(Commands.CommandSelection.class, CommandBuildContext.class)
                    .newInstance(Commands.CommandSelection.DEDICATED, ctx);
        }
    }

    // 10. ReloadableServerResources Real Parallel Composition Parity (single-thread executor deadlock check)
    private int verifyReloadableServerResources(MinecraftServer server) throws Exception {
        int recipes = server.getRecipeManager().getRecipes().size();
        int advancements = server.getAdvancements().getAllAdvancements().size();
        int commands = getCommandRootCount(server.getCommands());
        long blockTags = BuiltInRegistries.BLOCK.getTags().count();
        check(recipes > 1000, "Expected > 1000 recipes, got " + recipes);
        check(advancements > 1000, "Expected > 1000 advancements, got " + advancements);
        check(commands > 30, "Expected > 30 root commands, got " + commands);
        check(blockTags > 100, "Expected > 100 block tags, got " + blockTags);

        // Execute real ReloadableServerResources.loadResources() on a single-thread executor to prove no nested blocking joins
        ExecutorService singleExec = Executors.newSingleThreadExecutor();
        try {
            ReloadableServerResources reloaded = ReloadableServerResources.loadResources(
                    server.getResourceManager(),
                    server.registries(),
                    List.of(),
                    server.getWorldData().enabledFeatures(),
                    Commands.CommandSelection.DEDICATED,
                    LevelBasedPermissionSet.GAMEMASTER,
                    singleExec,
                    Runnable::run
            ).get(30, TimeUnit.SECONDS);
            check(reloaded.getRecipeManager() != null && reloaded.getCommands() != null && reloaded.getAdvancements() != null,
                    "ReloadableServerResources.loadResources() produced null subsystem");
            int expectedVanillaCommands = getCommandRootCount(createVanillaDedicatedCommands(
                    reloaded.fullRegistries().lookup(), server.getWorldData().enabledFeatures()));
            int actualReloadedCommands = getCommandRootCount(reloaded.getCommands());
            check(actualReloadedCommands == expectedVanillaCommands,
                    "Reloaded vanilla commands root count diverged: "
                            + actualReloadedCommands + " vs " + expectedVanillaCommands);
        } finally {
            singleExec.shutdownNow();
        }
        return recipes + advancements + commands + (int) blockTags;
    }
}
