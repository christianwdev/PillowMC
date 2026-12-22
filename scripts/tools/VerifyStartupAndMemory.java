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
        int[] govSummary = verifyWave7MemoryGovernorAndLauncher();
        int rtreeChecks = verifyWave7ClimateRTreeParity();
        int commodoreChecks = verifyWave7LazyCommodore();
        int snbtChecks = verifyWave7SnbtSharedRule(server);
        int idChecks = verifyWave7IdentifierParity();
        int w12Checks = verifyWave12MemoryAndDataLayer(level);
        int w18Checks = verifyWave18WorkerNiceAndTickBudget();
        int w19Checks = verifyWave19IncrementalAutoSave(level);

        return "states=" + blockStatesChecked
                + " adv=" + advChecks
                + " packets=" + packetChecks
                + " json=" + jsonChecks
                + " lang=" + langChecks
                + " biomes=" + biomeChecks
                + " geode=" + geodeChecks
                + " multiface=" + multifaceChecks
                + " bulk=" + bulkChecks
                + " resources=" + resourceChecks
                + " gov=" + govSummary[0]
                + " govProbes=" + govSummary[1]
                + " launcher=" + (govSummary[2] > 0)
                + " rtree=" + rtreeChecks
                + " commodore=" + commodoreChecks
                + " snbt=" + snbtChecks
                + " id=" + idChecks
                + " w12=" + w12Checks
                + " w18=" + w18Checks
                + " w19=" + w19Checks;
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
            new BlockPos(0, 80, 0),
            new BlockPos(0, 96, 0),
            new BlockPos(0, 112, 0),
            new BlockPos(0, 128, 0),
            new BlockPos(0, 144, 0)
        };
        for (BlockPos p : probes) {
            check(access.getBlockState(p) == level.getBlockState(p), "BulkSectionAccess mismatch at " + p);
            int cx = p.getX() >> 4, sy = p.getY() >> 4, cz = p.getZ() >> 4;
            net.minecraft.world.level.chunk.LevelChunkSection expectedSec =
                    level.getChunk(cx, cz).getSection(level.getSectionIndexFromSectionY(sy));
            check(access.getSectionBySectionCoords(cx, sy, cz) == expectedSec,
                    "getSectionBySectionCoords independent section mismatch at " + p);
        }
        // Negative coordinates & out-of-world Y bounds checks
        BlockPos negPos = new BlockPos(-17, 16, -33);
        int negCx = Math.floorDiv(negPos.getX(), 16);
        int negSy = Math.floorDiv(negPos.getY(), 16);
        int negCz = Math.floorDiv(negPos.getZ(), 16);
        check(access.getSectionBySectionCoords(negCx, negSy, negCz)
                        == level.getChunk(negCx, negCz).getSection(level.getSectionIndexFromSectionY(negSy)),
                "getSectionBySectionCoords negative-coord mismatch");
        check(access.getSectionBySectionCoords(0, level.getMinSectionY() - 1, 0) == null,
                "getSectionBySectionCoords below minSectionY must return null");
        check(access.getSectionBySectionCoords(0, level.getMaxSectionY() + 1, 0) == null,
                "getSectionBySectionCoords above maxSectionY must return null");
        access.close();
        check(levelField.get(access) == null, "BulkSectionAccess.close() must clear level ref");
        check(inlineCountField.getInt(access) == 0, "BulkSectionAccess.close() must zero inlineCount");
        check(lastSectionField.get(access) == null, "BulkSectionAccess.close() must clear lastSection");
        Object[] inlineArr = (Object[]) inlineSectionsField.get(access);
        check(inlineArr.length == 8, "Expected BulkSectionAccess inline cache capacity == 8, got " + inlineArr.length);
        for (int i = 0; i < inlineArr.length; ++i) {
            check(inlineArr[i] == null, "BulkSectionAccess.close() must clear inlineSections[" + i + "]");
        }
        Map<?, ?> overflow = (Map<?, ?>) acquiredSectionsField.get(access);
        check(overflow == null || overflow.isEmpty(), "BulkSectionAccess.close() must clear acquiredSections");

        // Reset after close and acquire all probes again (exercises 8 inline slots + 2 overflow map slots)
        access.reset(level);
        for (BlockPos p : probes) {
            check(access.getBlockState(p) == level.getBlockState(p), "BulkSectionAccess reuse mismatch at " + p);
        }
        check(inlineCountField.getInt(access) == 8,
                "Expected 8 inline acquisitions before live reset");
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

    // 16. Wave 12: DataLayer.copyInto/mergeMaxFrom zero-alloc parity, SectionStorage/PoiManager empty-entry leak fix,
    //     and PillowMemoryGovernor.onPregenFinished() immediate burst recovery
    private int verifyWave12MemoryAndDataLayer(ServerLevel level) throws Exception {
        int checks = 0;

        // 16a. DataLayer.copyInto() across all 5 representations against independent ground-truth byte arrays
        byte[] emptyTruth = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
        byte[] full15Truth = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
        java.util.Arrays.fill(full15Truth, (byte) 0xFF);

        byte[] indexedSrc = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
        for (int row = 0; row < 256; ++row) {
            byte pat = (byte) ((row & 3) * 0x21 + 0x13);
            java.util.Arrays.fill(indexedSrc, row * 8, row * 8 + 8, pat);
        }
        net.minecraft.world.level.chunk.DataLayer indexedLayer = net.minecraft.world.level.chunk.DataLayer.fromStorage(indexedSrc.clone());

        // 128 distinct 8-byte rows in [512..1536) (> 64 INDEXED dictionary cap) with uniform prefix & suffix -> forces trimmed!
        byte[] trimmedSrc = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
        java.util.Arrays.fill(trimmedSrc, 0, 512, (byte) 0x33);
        for (int row = 64; row < 192; ++row) {
            int base = row * 8;
            trimmedSrc[base] = (byte) (row & 0xFF);
            trimmedSrc[base + 1] = (byte) ((row * 7 + 3) & 0xFF);
            trimmedSrc[base + 2] = (byte) ((row * 13 + 5) & 0xFF);
            trimmedSrc[base + 3] = (byte) ((row * 29 + 11) & 0xFF);
            trimmedSrc[base + 4] = (byte) ((row ^ 0x5A) & 0xFF);
            trimmedSrc[base + 5] = (byte) (((row * 3) ^ 0xA5) & 0xFF);
            trimmedSrc[base + 6] = (byte) ((row + 91) & 0xFF);
            trimmedSrc[base + 7] = (byte) ((255 - row) & 0xFF);
        }
        java.util.Arrays.fill(trimmedSrc, 1536, 2048, (byte) 0xCC);
        net.minecraft.world.level.chunk.DataLayer trimmedLayer = net.minecraft.world.level.chunk.DataLayer.fromStorage(trimmedSrc.clone());

        Field dlDataField = net.minecraft.world.level.chunk.DataLayer.class.getDeclaredField("data");
        Field dlStartField = net.minecraft.world.level.chunk.DataLayer.class.getDeclaredField("start");
        dlDataField.setAccessible(true);
        dlStartField.setAccessible(true);
        byte[] indexedBacking = (byte[]) dlDataField.get(indexedLayer);
        byte[] trimmedBacking = (byte[]) dlDataField.get(trimmedLayer);
        check(indexedBacking != null && indexedBacking.length < 2048 && dlStartField.getShort(indexedLayer) == -1,
                "indexedLayer must use INDEXED compact representation");
        check(trimmedBacking != null && trimmedBacking.length < 2048 && dlStartField.getShort(trimmedLayer) > 0,
                "trimmedLayer must use trimmed (non-INDEXED) compact representation, start=" + dlStartField.getShort(trimmedLayer));
        checks += 2;

        byte[] denseSrc = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
        java.util.Random rng = new java.util.Random(120012L);
        rng.nextBytes(denseSrc);
        net.minecraft.world.level.chunk.DataLayer denseLayer = new net.minecraft.world.level.chunk.DataLayer(denseSrc.clone());

        net.minecraft.world.level.chunk.DataLayer[] layers = {
            new net.minecraft.world.level.chunk.DataLayer(0),
            new net.minecraft.world.level.chunk.DataLayer(15),
            indexedLayer,
            trimmedLayer,
            denseLayer
        };
        byte[][] truths = { emptyTruth, full15Truth, indexedSrc, trimmedSrc, denseSrc };
        byte[] dst = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
        for (int li = 0; li < layers.length; ++li) {
            java.util.Arrays.fill(dst, (byte) 0xA5);
            layers[li].copyInto(dst);
            check(java.util.Arrays.equals(dst, truths[li]), "DataLayer.copyInto mismatch on representation #" + li);
            checks++;
        }
        boolean shortRejected = false;
        try {
            indexedLayer.copyInto(new byte[net.minecraft.world.level.chunk.DataLayer.SIZE - 1]);
        } catch (IllegalArgumentException expected) {
            shortRejected = true;
        }
        check(shortRejected, "DataLayer.copyInto must reject buffers shorter than 2048 bytes");
        checks++;

        // 16b. DataLayer.mergeMaxFrom() zero-alloc paths, self-merge, source preservation & no-op return values
        net.minecraft.world.level.chunk.DataLayer[] compactOthers = { indexedLayer, trimmedLayer };
        byte[][] compactTruths = { indexedSrc, trimmedSrc };
        byte[][] compactBackings = { indexedBacking, trimmedBacking };
        for (int ci = 0; ci < compactOthers.length; ++ci) {
            net.minecraft.world.level.chunk.DataLayer compactOther = compactOthers[ci];
            byte[] otherTruth = compactTruths[ci];
            byte[] baseArr = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
            rng.nextBytes(baseArr);
            net.minecraft.world.level.chunk.DataLayer target = new net.minecraft.world.level.chunk.DataLayer(baseArr.clone());
            boolean expChanged = false;
            byte[] expected = baseArr.clone();
            for (int i = 0; i < 2048; ++i) {
                int aLo = expected[i] & 0xF, aHi = (expected[i] >>> 4) & 0xF;
                int bLo = otherTruth[i] & 0xF, bHi = (otherTruth[i] >>> 4) & 0xF;
                int mLo = Math.max(aLo, bLo), mHi = Math.max(aHi, bHi);
                byte m = (byte) (mLo | (mHi << 4));
                if (m != expected[i]) expChanged = true;
                expected[i] = m;
            }
            boolean gotChanged = target.mergeMaxFrom(compactOther);
            check(gotChanged == expChanged, "DataLayer.mergeMaxFrom changed flag mismatch");
            check(java.util.Arrays.equals(target.getData(), expected), "DataLayer.mergeMaxFrom nibble parity mismatch");
            // Merging again into the same result must report unchanged (false)
            check(!target.mergeMaxFrom(compactOther), "Second identical mergeMaxFrom must return false");
            // Source compact layer must remain untouched & unexpanded (both reference and contents)
            check(dlDataField.get(compactOther) == compactBackings[ci], "mergeMaxFrom must not expand/mutate source backing");
            byte[] srcAfter = new byte[net.minecraft.world.level.chunk.DataLayer.SIZE];
            compactOther.copyInto(srcAfter);
            check(java.util.Arrays.equals(srcAfter, otherTruth), "mergeMaxFrom must preserve source contents");
            // Self-merge must return false and keep compact backing & contents intact
            check(!compactOther.mergeMaxFrom(compactOther), "Self mergeMaxFrom must return false");
            check(dlDataField.get(compactOther) == compactBackings[ci], "Self mergeMaxFrom must keep compact backing");
            compactOther.copyInto(srcAfter);
            check(java.util.Arrays.equals(srcAfter, otherTruth), "Self mergeMaxFrom must preserve source contents");
            checks += 8;
        }
        // No-op return-value edge cases: explicit all-0xFF + uniform 15, and empty + explicit all-0
        net.minecraft.world.level.chunk.DataLayer explicitFull15 = new net.minecraft.world.level.chunk.DataLayer(full15Truth.clone());
        check(!explicitFull15.mergeMaxFrom(new net.minecraft.world.level.chunk.DataLayer(15)),
                "Explicit all-0xFF merged with uniform 15 must return false");
        net.minecraft.world.level.chunk.DataLayer emptyDst = new net.minecraft.world.level.chunk.DataLayer(0);
        net.minecraft.world.level.chunk.DataLayer explicitZero = new net.minecraft.world.level.chunk.DataLayer(emptyTruth.clone());
        check(!emptyDst.mergeMaxFrom(explicitZero),
                "Empty DataLayer merged with explicit all-0 must return false");
        checks += 2;

        // 16c. SectionStorage / PoiManager: zero Optional.empty() bloat, out-of-range parity, eviction, reload & prefetch eviction
        net.minecraft.world.entity.ai.village.poi.PoiManager poi = level.getPoiManager();
        Field storageField = net.minecraft.world.level.chunk.storage.SectionStorage.class.getDeclaredField("storage");
        storageField.setAccessible(true);
        java.util.Map<?, ?> poiStorage = (java.util.Map<?, ?>) storageField.get(poi);
        Method getSectionM = net.minecraft.world.level.chunk.storage.SectionStorage.class.getDeclaredMethod("get", long.class);
        getSectionM.setAccessible(true);
        int storageBefore = poiStorage.size();
        // Far unloaded empty chunk coordinate
        int testCx = 51234, testCz = -51234;
        long testCk = (testCx & 0xFFFFFFFFL) | ((testCz & 0xFFFFFFFFL) << 32);
        long testSecKey = net.minecraft.core.SectionPos.asLong(testCx, level.getMinSectionY(), testCz);
        long outOfRangeSecKey = net.minecraft.core.SectionPos.asLong(testCx, level.getMinSectionY() - 1, testCz);
        check(getSectionM.invoke(poi, testSecKey) == null, "Unloaded far POI section must return null before unpack");
        boolean hasData = poi.ensureChunkUnpackedHasData(new net.minecraft.world.level.ChunkPos(testCx, testCz));
        check(!hasData, "Far empty chunk should have no POI data");
        check(poiStorage.size() == storageBefore,
                "Unpacking empty POI chunk must NOT insert Optional.empty() entries into SectionStorage.storage");
        Object unpackedOpt = getSectionM.invoke(poi, testSecKey);
        check(unpackedOpt instanceof java.util.Optional<?> o && o.isEmpty(),
                "SectionStorage.get() must return Optional.empty() for unpacked empty chunk");
        check(getSectionM.invoke(poi, outOfRangeSecKey) == null,
                "SectionStorage.get() must return null for out-of-range section Y even on unpacked chunk");
        check(poi.evictCleanEmptyChunk(testCk), "evictCleanEmptyChunk must evict clean empty far chunk");
        check(getSectionM.invoke(poi, testSecKey) == null,
                "Evicted clean empty POI section must return null until re-unpacked");
        // Re-read after eviction must cleanly restore Optional.empty()
        check(!poi.ensureChunkUnpackedHasData(new net.minecraft.world.level.ChunkPos(testCx, testCz)),
                "Re-unpack after eviction must still report empty");
        check(getSectionM.invoke(poi, testSecKey) instanceof java.util.Optional<?> o2 && o2.isEmpty(),
                "Re-unpack after eviction must restore Optional.empty()");
        check(poi.evictCleanEmptyChunk(testCk), "Second eviction must succeed");
        // Completed empty prefetch followed immediately by eviction must evict cleanly
        poi.prefetch(new net.minecraft.world.level.ChunkPos(testCx, testCz)).join();
        check(poi.evictCleanEmptyChunk(testCk), "Completed empty prefetch must evict immediately on unload");
        check(getSectionM.invoke(poi, testSecKey) == null, "Evicted prefetched empty chunk must return null");
        // In-flight prefetch followed by unload must defer eviction and drop when future completes empty
        int inflightCx = 51235, inflightCz = -51235;
        long inflightCk = (inflightCx & 0xFFFFFFFFL) | ((inflightCz & 0xFFFFFFFFL) << 32);
        long inflightSecKey = net.minecraft.core.SectionPos.asLong(inflightCx, level.getMinSectionY(), inflightCz);
        Field pendingLoadsField = net.minecraft.world.level.chunk.storage.SectionStorage.class.getDeclaredField("pendingLoads");
        Field loadLockField = net.minecraft.world.level.chunk.storage.SectionStorage.class.getDeclaredField("loadLock");
        Method unpackPendingM = net.minecraft.world.level.chunk.storage.SectionStorage.class.getDeclaredMethod("unpackPendingLoads");
        pendingLoadsField.setAccessible(true);
        loadLockField.setAccessible(true);
        unpackPendingM.setAccessible(true);
        java.util.concurrent.CompletableFuture<java.util.Optional<?>> inflightFut = new java.util.concurrent.CompletableFuture<>();
        synchronized (loadLockField.get(poi)) {
            ((it.unimi.dsi.fastutil.longs.Long2ObjectMap) pendingLoadsField.get(poi)).put(inflightCk, inflightFut);
        }
        check(!poi.evictCleanEmptyChunk(inflightCk), "In-flight prefetch must defer eviction");
        inflightFut.complete(java.util.Optional.empty());
        unpackPendingM.invoke(poi);
        check(getSectionM.invoke(poi, inflightSecKey) == null,
                "Deferred in-flight empty prefetch must be evicted upon completion");
        level.getChunkSource().chunkMap.trimUnloadedMapsIfIdle();
        checks += 14;

        // 16d. StructureCheck: resident empty chunk survives real 32,768 rollover and clears on unload
        Field scField = ServerLevel.class.getDeclaredField("structureCheck");
        scField.setAccessible(true);
        net.minecraft.world.level.levelgen.structure.StructureCheck sc =
                (net.minecraft.world.level.levelgen.structure.StructureCheck) scField.get(level);
        Field resEmptyField = net.minecraft.world.level.levelgen.structure.StructureCheck.class.getDeclaredField("residentEmptyChunks");
        Field emptyLoadedField = net.minecraft.world.level.levelgen.structure.StructureCheck.class.getDeclaredField("emptyLoadedChunks");
        Field cacheLockField = net.minecraft.world.level.levelgen.structure.StructureCheck.class.getDeclaredField("cacheLock");
        resEmptyField.setAccessible(true);
        emptyLoadedField.setAccessible(true);
        cacheLockField.setAccessible(true);
        net.minecraft.world.level.chunk.LevelChunk residentChunk = level.getChunk(0, 0);
        check(residentChunk.getAllStarts().isEmpty(), "Flat test world (0,0) must have no structure starts");
        net.minecraft.world.level.ChunkPos residentPos = residentChunk.getPos();
        long residentKey = (0L & 0xFFFFFFFFL);
        sc.onStructureLoad(residentPos, residentChunk.getAllStarts());
        it.unimi.dsi.fastutil.longs.LongOpenHashSet resSet = (it.unimi.dsi.fastutil.longs.LongOpenHashSet) resEmptyField.get(sc);
        it.unimi.dsi.fastutil.longs.LongOpenHashSet emptySet = (it.unimi.dsi.fastutil.longs.LongOpenHashSet) emptyLoadedField.get(sc);
        check(resSet.contains(residentKey), "Resident empty chunk must be tracked in residentEmptyChunks");
        // Fill emptyLoadedChunks to the 32,768 rollover limit and trigger rollover via a non-resident empty chunk
        synchronized (cacheLockField.get(sc)) {
            emptySet.clear();
            for (int k = 0; k < 32768; ++k) {
                emptySet.add((((long) (900000 + k)) & 0xFFFFFFFFL) | (((long) -900000) << 32));
            }
        }
        sc.onStructureLoad(new net.minecraft.world.level.ChunkPos(999999, -999999), java.util.Collections.emptyMap());
        synchronized (cacheLockField.get(sc)) {
            check(emptySet.size() == 1, "emptyLoadedChunks must roll over at 32,768 entries, got " + emptySet.size());
            check(resSet.contains(residentKey), "Resident empty chunk must survive emptyLoadedChunks rollover");
            emptySet.clear();
        }
        sc.onChunkUnload(residentKey);
        check(!resSet.contains(residentKey), "onChunkUnload must remove chunk from residentEmptyChunks");
        sc.onStructureLoad(residentPos, residentChunk.getAllStarts());
        checks += 5;

        // 16e. PillowMemoryGovernor.onPregenFinished(): immediate exit when active==0, no premature exit while active>0
        boolean activeToken = net.minecraft.util.PillowMemoryGovernor.onWorldgenChunkStart();
        boolean activeToken2 = net.minecraft.util.PillowMemoryGovernor.onWorldgenChunkStart();
        try {
            if (net.minecraft.util.PillowMemoryGovernor.isGcManaged()) {
                check(net.minecraft.util.PillowMemoryGovernor.isWorldgenBurstRelaxed(),
                        "Expected worldgen burst relaxation with 2 active workers");
                net.minecraft.util.PillowMemoryGovernor.onPregenFinished();
                check(net.minecraft.util.PillowMemoryGovernor.isWorldgenBurstRelaxed(),
                        "onPregenFinished() must NOT exit burst while worldgen workers are active");
                checks += 2;
            }
        } finally {
            net.minecraft.util.PillowMemoryGovernor.onWorldgenChunkEnd(activeToken2);
            net.minecraft.util.PillowMemoryGovernor.onWorldgenChunkEnd(activeToken);
        }
        net.minecraft.util.PillowMemoryGovernor.onPregenFinished();
        check(!net.minecraft.util.PillowMemoryGovernor.isWorldgenBurstRelaxed(),
                "onPregenFinished() must immediately exit worldgen burst when active workers == 0");
        checks++;

        return checks;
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

    // 11. Wave 7: Deferred PillowMemoryGovernor + Launcher Boot Ergonomics
    private int[] verifyWave7MemoryGovernorAndLauncher() throws Exception {
        int checks = 0;
        int probesRun = 0;
        int launcherChecks = 0;
        com.sun.management.HotSpotDiagnosticMXBean hs =
                java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);

        // 11a. Live server governor state + repeated onServerReady() must not undo periodic pause
        check(net.minecraft.util.PillowMemoryGovernor.isEnabled(), "PillowMemoryGovernor must be enabled on live server");
        if (hs != null && "true".equalsIgnoreCase(hs.getVMOption("UseG1GC").getValue())) {
            String summaryReady = net.minecraft.util.PillowMemoryGovernor.statusSummary();
            check(summaryReady.startsWith("on("), "Unexpected governor statusSummary: " + summaryReady);
            if (summaryReady.contains("periodic=")) {
                // Governor owns G1PeriodicGCInterval -> verify load pause, idempotent ready, and healthy resume
                net.minecraft.util.PillowMemoryGovernor.onServerTick(40.0F, 32);
                check("0".equals(hs.getVMOption("G1PeriodicGCInterval").getValue()),
                        "Heavy tick load must pause G1PeriodicGCInterval to 0");
                // Repeated onServerReady() MUST NOT undo the load-induced periodic pause
                net.minecraft.util.PillowMemoryGovernor.onServerReady();
                check("0".equals(hs.getVMOption("G1PeriodicGCInterval").getValue()),
                        "Repeated onServerReady() must not undo load-induced G1PeriodicGCInterval pause");
                // Healthy tick resumes periodic GC
                net.minecraft.util.PillowMemoryGovernor.onServerTick(10.0F, 64);
                check("2000".equals(hs.getVMOption("G1PeriodicGCInterval").getValue()),
                        "Healthy tick load must resume G1PeriodicGCInterval to 2000");
                checks += 4;
            } else {
                // Explicit user/profile flag (e.g. small-linux.args / elastic-linux.args) -> governor must preserve it!
                String explicitVal = hs.getVMOption("G1PeriodicGCInterval").getValue();
                net.minecraft.util.PillowMemoryGovernor.onServerTick(40.0F, 32);
                net.minecraft.util.PillowMemoryGovernor.onServerReady();
                net.minecraft.util.PillowMemoryGovernor.onServerTick(10.0F, 64);
                check(explicitVal.equals(hs.getVMOption("G1PeriodicGCInterval").getValue()),
                        "Governor must preserve explicit G1PeriodicGCInterval=" + explicitVal);
                checks += 2;
            }
        }

        // 11b. Forked-JVM matrix verifying initEarly() defers GC tuning and onServerReady() honors constraints/overrides
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
        String cp = buildGovernorProbeClasspath();
        Path probeDir = Files.createTempDirectory("pillow-gov-probe-");
        try {
            Path probeSrc = probeDir.resolve("GovProbe.java");
            Files.writeString(probeSrc,
                    "import com.sun.management.HotSpotDiagnosticMXBean;\n"
                  + "import java.lang.management.ManagementFactory;\n"
                  + "import net.minecraft.util.PillowMemoryGovernor;\n"
                  + "public class GovProbe {\n"
                  + "  public static void main(String[] args) {\n"
                  + "    HotSpotDiagnosticMXBean hs = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);\n"
                  + "    PillowMemoryGovernor.initEarly();\n"
                  + "    // Pre-ready tick 0 must be a no-op (must not touch G1 options or throttle ready trim)\n"
                  + "    PillowMemoryGovernor.onServerTick(40.0F, 0);\n"
                  + "    String bMin = hs.getVMOption(\"MinHeapFreeRatio\").getValue();\n"
                  + "    String bMax = hs.getVMOption(\"MaxHeapFreeRatio\").getValue();\n"
                  + "    String bPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    boolean bGc = PillowMemoryGovernor.isGcManaged();\n"
                  + "    PillowMemoryGovernor.onServerReady();\n"
                  + "    String aMin = hs.getVMOption(\"MinHeapFreeRatio\").getValue();\n"
                  + "    String aMax = hs.getVMOption(\"MaxHeapFreeRatio\").getValue();\n"
                  + "    String aPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    boolean aGc = PillowMemoryGovernor.isGcManaged();\n"
                  + "    String readySummary = PillowMemoryGovernor.statusSummary();\n"
                  + "    String postReadyMax = System.getProperty(\"pillow.test.postReadyMax\");\n"
                  + "    if (postReadyMax != null) { hs.setVMOption(\"MaxHeapFreeRatio\", postReadyMax); }\n"
                  + "    PillowMemoryGovernor.onServerTick(40.0F, 32);\n"
                  + "    String pPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    PillowMemoryGovernor.onServerReady();\n"
                  + "    String pPerAfterReady = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    PillowMemoryGovernor.onServerTick(10.0F, 64);\n"
                  + "    String rPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    boolean t1 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "    boolean t2 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "    boolean burstOn = PillowMemoryGovernor.isWorldgenBurstRelaxed();\n"
                  + "    String wMin = hs.getVMOption(\"MinHeapFreeRatio\").getValue();\n"
                  + "    String wMax = hs.getVMOption(\"MaxHeapFreeRatio\").getValue();\n"
                  + "    String wPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    String burstSummary = PillowMemoryGovernor.statusSummary();\n"
                  + "    // Cooldown elapsed while active generation is still running MUST NOT exit burst\n"
                  + "    try {\n"
                  + "      java.lang.reflect.Field f = PillowMemoryGovernor.class.getDeclaredField(\"lastWorldgenEndNanos\");\n"
                  + "      f.setAccessible(true);\n"
                  + "      f.setLong(null, System.nanoTime() - 15_000_000_000L);\n"
                  + "    } catch (Throwable ignored) {}\n"
                  + "    PillowMemoryGovernor.onServerTick(10.0F, 96);\n"
                  + "    boolean stillBurstWhileActive = !burstOn || PillowMemoryGovernor.isWorldgenBurstRelaxed();\n"
                  + "    // Exceptional cleanup pattern must still decrement ACTIVE_WORLDGEN\n"
                  + "    boolean t3 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "    try { throw new RuntimeException(\"simulated-wg-fail\"); } catch (RuntimeException ignored) {} finally { PillowMemoryGovernor.onWorldgenChunkEnd(t3); }\n"
                  + "    // Tick-load periodic pause overlapping burst exit must keep G1PeriodicGCInterval=0 until healthy tick\n"
                  + "    PillowMemoryGovernor.onServerTick(40.0F, 128);\n"
                  + "    PillowMemoryGovernor.onWorldgenChunkEnd(t2);\n"
                  + "    PillowMemoryGovernor.onWorldgenChunkEnd(t1);\n"
                  + "    try {\n"
                  + "      java.lang.reflect.Field f = PillowMemoryGovernor.class.getDeclaredField(\"lastWorldgenEndNanos\");\n"
                  + "      f.setAccessible(true);\n"
                  + "      f.setLong(null, System.nanoTime() - 15_000_000_000L);\n"
                  + "    } catch (Throwable ignored) {}\n"
                  + "    PillowMemoryGovernor.onServerTick(40.0F, 160);\n"
                  + "    String overlapPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    PillowMemoryGovernor.onServerTick(10.0F, 192);\n"
                  + "    boolean burstOff = !PillowMemoryGovernor.isWorldgenBurstRelaxed();\n"
                  + "    String eMin = hs.getVMOption(\"MinHeapFreeRatio\").getValue();\n"
                  + "    String eMax = hs.getVMOption(\"MaxHeapFreeRatio\").getValue();\n"
                  + "    String ePer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    // Concurrent burst start/exit race stress (4 workers + tick exit loop + worker exception & premature-exit checks)\n"
                  + "    boolean concOk = true;\n"
                  + "    try {\n"
                  + "      java.util.concurrent.atomic.AtomicReference<Throwable> workerErr = new java.util.concurrent.atomic.AtomicReference<>();\n"
                  + "      Thread[] workers = new Thread[4];\n"
                  + "      java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);\n"
                  + "      for (int w = 0; w < 4; ++w) {\n"
                  + "        workers[w] = new Thread(() -> {\n"
                  + "          try {\n"
                  + "            startGate.await();\n"
                  + "            for (int k = 0; k < 200; ++k) {\n"
                  + "              boolean tr = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "              try {\n"
                  + "                Thread.yield();\n"
                  + "              } finally {\n"
                  + "                PillowMemoryGovernor.onWorldgenChunkEnd(tr);\n"
                  + "              }\n"
                  + "            }\n"
                  + "          } catch (Throwable t) {\n"
                  + "            workerErr.compareAndSet(null, t);\n"
                  + "          }\n"
                  + "        });\n"
                  + "        workers[w].start();\n"
                  + "      }\n"
                  + "      startGate.countDown();\n"
                  + "      for (int k = 0; k < 40; ++k) {\n"
                  + "        PillowMemoryGovernor.onServerTick(10.0F, 224 + (k << 5));\n"
                  + "      }\n"
                  + "      for (Thread wt : workers) {\n"
                  + "        wt.join(5000L);\n"
                  + "        if (wt.isAlive()) concOk = false;\n"
                  + "      }\n"
                  + "      if (workerErr.get() != null) concOk = false;\n"
                  + "      // Freshly finished burst (<10s cooldown) MUST stay relaxed when ticked without aging timestamp\n"
                  + "      if (burstOn && !PillowMemoryGovernor.isWorldgenBurstRelaxed()) concOk = false;\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 2048);\n"
                  + "      if (burstOn && !PillowMemoryGovernor.isWorldgenBurstRelaxed()) concOk = false;\n"
                  + "      // Aging past 10s cooldown with active=0 MUST cleanly exit burst\n"
                  + "      java.lang.reflect.Field fLast = PillowMemoryGovernor.class.getDeclaredField(\"lastWorldgenEndNanos\");\n"
                  + "      fLast.setAccessible(true);\n"
                  + "      fLast.setLong(null, System.nanoTime() - 15_000_000_000L);\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 2080);\n"
                  + "      if (PillowMemoryGovernor.isWorldgenBurstRelaxed()) concOk = false;\n"
                  + "      java.lang.reflect.Field af = PillowMemoryGovernor.class.getDeclaredField(\"ACTIVE_WORLDGEN\");\n"
                  + "      af.setAccessible(true);\n"
                  + "      int rem = ((java.util.concurrent.atomic.AtomicInteger) af.get(null)).get();\n"
                  + "      if (rem != 0) concOk = false;\n"
                  + "      // Immediate onPregenFinished() restoration without waiting 10s cooldown\n"
                  + "      boolean pt1 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "      boolean pt2 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "      boolean pt3 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "      boolean pt4 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "      PillowMemoryGovernor.onWorldgenChunkEnd(pt4);\n"
                  + "      PillowMemoryGovernor.onWorldgenChunkEnd(pt3);\n"
                  + "      PillowMemoryGovernor.onWorldgenChunkEnd(pt2);\n"
                  + "      PillowMemoryGovernor.onWorldgenChunkEnd(pt1);\n"
                  + "      PillowMemoryGovernor.onPregenFinished();\n"
                  + "      if (PillowMemoryGovernor.isWorldgenBurstRelaxed()) concOk = false;\n"
                  + "      if (!eMin.equals(hs.getVMOption(\"MinHeapFreeRatio\").getValue())) concOk = false;\n"
                  + "      if (!eMax.equals(hs.getVMOption(\"MaxHeapFreeRatio\").getValue())) concOk = false;\n"
                  + "      if (!ePer.equals(hs.getVMOption(\"G1PeriodicGCInterval\").getValue())) concOk = false;\n"
                  + "      if (!readySummary.equals(PillowMemoryGovernor.statusSummary())) concOk = false;\n"
                  + "    } catch (Throwable t) { concOk = false; }\n"
                  + "    // Wave 17: active-player relaxation (immediate on tick 1), external high-ratio reconciliation,\n"
                  + "    // overlapping player+worldgen burst, reconnect-during-cooldown, and frozen non-32 tickCount exit\n"
                  + "    boolean pJoinOn = false, pStillOn = false, pReconnectHeld = false, pOverlapOk = false, pOffFrozenTick = false;\n"
                  + "    String pJoinMin = \"\", pJoinMax = \"\", pJoinPer = \"\", pPausePer = \"\", pResPer = \"\", pEndMin = \"\", pEndMax = \"\", pEndPer = \"\", pJoinSummary = \"\";\n"
                  + "    if (Boolean.getBoolean(\"pillow.test.players\")) {\n"
                  + "      if (Boolean.getBoolean(\"pillow.test.externalHigh\")) {\n"
                  + "        hs.setVMOption(\"MaxHeapFreeRatio\", \"80\");\n"
                  + "        hs.setVMOption(\"MinHeapFreeRatio\", \"60\");\n"
                  + "      }\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 1, 1);\n"
                  + "      pJoinOn = PillowMemoryGovernor.isPlayersActive();\n"
                  + "      pJoinMin = hs.getVMOption(\"MinHeapFreeRatio\").getValue();\n"
                  + "      pJoinMax = hs.getVMOption(\"MaxHeapFreeRatio\").getValue();\n"
                  + "      pJoinPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "      pJoinSummary = PillowMemoryGovernor.statusSummary();\n"
                  + "      PillowMemoryGovernor.onServerTick(30.0F, 2112, 1);\n"
                  + "      pPausePer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 2144, 1);\n"
                  + "      pResPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "      // Overlapping player + worldgen burst: periodic pauses to 0, then exits on non-32 tick back to 30000 (not 2000)\n"
                  + "      boolean ob1 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "      boolean ob2 = PillowMemoryGovernor.onWorldgenChunkStart();\n"
                  + "      boolean obPaused = \"0\".equals(hs.getVMOption(\"G1PeriodicGCInterval\").getValue());\n"
                  + "      PillowMemoryGovernor.onWorldgenChunkEnd(ob2);\n"
                  + "      PillowMemoryGovernor.onWorldgenChunkEnd(ob1);\n"
                  + "      try {\n"
                  + "        java.lang.reflect.Field fw = PillowMemoryGovernor.class.getDeclaredField(\"lastWorldgenEndNanos\");\n"
                  + "        fw.setAccessible(true);\n"
                  + "        fw.setLong(null, System.nanoTime() - 15_000_000_000L);\n"
                  + "      } catch (Throwable ignored) {}\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 2145, 1);\n"
                  + "      pOverlapOk = obPaused && !PillowMemoryGovernor.isWorldgenBurstRelaxed() && \"30000\".equals(hs.getVMOption(\"G1PeriodicGCInterval\").getValue());\n"
                  + "      // Disconnect + reconnect during cooldown on non-32 tick must reset cooldown\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 2176, 0);\n"
                  + "      pStillOn = PillowMemoryGovernor.isPlayersActive();\n"
                  + "      try {\n"
                  + "        java.lang.reflect.Field fp = PillowMemoryGovernor.class.getDeclaredField(\"lastPlayerSeenNanos\");\n"
                  + "        fp.setAccessible(true);\n"
                  + "        long backdatedTs = System.nanoTime() - 14_000_000_000L;\n"
                  + "        fp.setLong(null, backdatedTs);\n"
                  + "        PillowMemoryGovernor.onServerTick(10.0F, 2177, 1);\n"
                  + "        long refreshedTs = fp.getLong(null);\n"
                  + "        PillowMemoryGovernor.onServerTick(10.0F, 2178, 0);\n"
                  + "        pReconnectHeld = PillowMemoryGovernor.isPlayersActive() && refreshedTs > backdatedTs;\n"
                  + "      } catch (Throwable ignored) {}\n"
                  + "      // Frozen non-32 tickCount (simulating pause-when-empty-seconds) MUST still exit after 15s cooldown\n"
                  + "      try {\n"
                  + "        java.lang.reflect.Field fp = PillowMemoryGovernor.class.getDeclaredField(\"lastPlayerSeenNanos\");\n"
                  + "        fp.setAccessible(true);\n"
                  + "        fp.setLong(null, System.nanoTime() - 20_000_000_000L);\n"
                  + "      } catch (Throwable ignored) {}\n"
                  + "      PillowMemoryGovernor.onServerTick(10.0F, 2179, 0);\n"
                  + "      pOffFrozenTick = !PillowMemoryGovernor.isPlayersActive();\n"
                  + "      pEndMin = hs.getVMOption(\"MinHeapFreeRatio\").getValue();\n"
                  + "      pEndMax = hs.getVMOption(\"MaxHeapFreeRatio\").getValue();\n"
                  + "      pEndPer = hs.getVMOption(\"G1PeriodicGCInterval\").getValue();\n"
                  + "    }\n"
                  + "    System.out.println(\"PROBE|\" + bMin + \"|\" + bMax + \"|\" + bPer + \"|\" + bGc + \"|\" + aMin + \"|\" + aMax + \"|\" + aPer + \"|\" + aGc + \"|\" + pPer + \"|\" + pPerAfterReady + \"|\" + rPer + \"|\" + readySummary + \"|BURST|\" + burstOn + \"|\" + wMin + \"|\" + wMax + \"|\" + wPer + \"|\" + stillBurstWhileActive + \"|\" + overlapPer + \"|\" + burstOff + \"|\" + eMin + \"|\" + eMax + \"|\" + ePer + \"|\" + concOk + \"|\" + burstSummary + \"|PLAYERS|\" + pJoinOn + \"|\" + pJoinMin + \"|\" + pJoinMax + \"|\" + pJoinPer + \"|\" + pPausePer + \"|\" + pResPer + \"|\" + pOverlapOk + \"|\" + pStillOn + \"|\" + pReconnectHeld + \"|\" + pOffFrozenTick + \"|\" + pEndMin + \"|\" + pEndMax + \"|\" + pEndPer + \"|\" + pJoinSummary);\n"
                  + "  }\n"
                  + "}\n",
                    StandardCharsets.UTF_8);
            javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
            check(compiler != null, "System JavaCompiler must be available to run forked PillowMemoryGovernor probes");
            int rc = compiler.run(null, null, null, "-cp", cp, "-d", probeDir.toString(), probeSrc.toString());
            check(rc == 0, "Failed to compile GovProbe helper");
            String probeCp = probeDir.toString() + java.io.File.pathSeparator + cp;

            // Case 1: Default G1 -> deferred before ready (40/70/0), applied after ready (5/20/2000), pauses/resumes on tick,
            // relaxes to 40/70/0 during worldgen burst, stays relaxed while active, preserves tick-pause overlap, and snaps back to 5/20/2000 after cooldown.
            String r1 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC"));
            check(r1.startsWith("PROBE|40|70|0|false|5|20|2000|true|0|0|2000|on(5%/20%,periodic=2s"),
                    "Default G1 deferred governor mismatch: " + r1);
            check(r1.contains("|BURST|true|40|70|0|true|0|true|5|20|2000|true|on(40%/70%,periodic=burst"),
                    "Default G1 worldgen burst relax/restore/overlap/concurrency mismatch: " + r1);
            probesRun++;

            // Case 2: Explicit MinHeapFreeRatio=30 -> MaxHeapFreeRatio must stay 70 (30 > 20!), periodic still set to 2000 & pauses in burst
            String r2 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=30"));
            check(r2.startsWith("PROBE|30|70|0|false|30|70|2000|true|0|0|2000|on(periodic=2s"),
                    "Explicit MinHeapFreeRatio=30 governor mismatch: " + r2);
            check(r2.contains("|BURST|true|30|70|0|true|0|true|30|70|2000|true|on(periodic=burst"),
                    "Explicit MinHeapFreeRatio=30 burst mismatch: " + r2);
            probesRun++;

            // Case 3: Valid explicit 5/10 pair -> both preserved across ready & burst, periodic set to 2000
            String r3 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=5", "-XX:MaxHeapFreeRatio=10"));
            check(r3.startsWith("PROBE|5|10|0|false|5|10|2000|true|0|0|2000|on(periodic=2s"),
                    "Explicit 5/10 pair governor mismatch: " + r3);
            check(r3.contains("|BURST|true|5|10|0|true|0|true|5|10|2000|true|on(periodic=burst"),
                    "Explicit 5/10 burst mismatch: " + r3);
            probesRun++;

            // Case 4: Explicit G1PeriodicGCInterval=0 -> ratios applied (5/20), relax to 40/70 in burst, periodic untouched (0)
            String r4 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-XX:G1PeriodicGCInterval=0"));
            check(r4.startsWith("PROBE|40|70|0|false|5|20|0|true|0|0|0|on(5%/20%"),
                    "Explicit G1PeriodicGCInterval=0 governor mismatch: " + r4);
            check(r4.contains("|BURST|true|40|70|0|true|0|true|5|20|0|true|on(40%/70%"),
                    "Explicit G1PeriodicGCInterval=0 burst mismatch: " + r4);
            check(!r4.contains("periodic="), "statusSummary must not report periodic when user fixed it to 0: " + r4);
            probesRun++;

            // Case 5: Explicit G1PeriodicGCInterval=5000 (Linux memory profile) -> preserved across ready, ticks & burst
            String r5 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-XX:G1PeriodicGCInterval=5000"));
            check(r5.startsWith("PROBE|40|70|5000|false|5|20|5000|true|5000|5000|5000|on(5%/20%"),
                    "Explicit G1PeriodicGCInterval=5000 governor mismatch: " + r5);
            check(r5.contains("|BURST|true|40|70|5000|true|5000|true|5|20|5000|true|on(40%/70%"),
                    "Explicit G1PeriodicGCInterval=5000 burst mismatch: " + r5);
            check(!r5.contains("periodic="), "statusSummary must not claim periodic ownership for explicit 5000ms: " + r5);
            probesRun++;

            // Case 6: autoMemory=false -> completely disabled across ready & burst
            String r6 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-Dpillowmc.autoMemory=false"));
            check(r6.startsWith("PROBE|40|70|0|false|40|70|0|false|0|0|0|off|BURST|false|40|70|0|true|0|true|40|70|0|true|off|PLAYERS|"),
                    "autoMemory=false governor mismatch: " + r6);
            probesRun++;

            // Case 7: Non-G1 collector (SerialGC) -> ratios applied (5/20), relax to 40/70 in burst, G1 periodic NOT set
            String r7 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseSerialGC"));
            check(r7.startsWith("PROBE|40|70|0|false|5|20|0|true|0|0|0|on(5%/20%"),
                    "Non-G1 SerialGC governor mismatch: " + r7);
            check(r7.contains("|BURST|true|40|70|0|true|0|true|5|20|0|true|on(40%/70%"),
                    "Non-G1 SerialGC burst mismatch: " + r7);
            check(!r7.contains("periodic="), "Non-G1 statusSummary must not report periodic: " + r7);
            probesRun++;

            // Case 8 (Wave 15): Large heap (> 1 GiB, -Xmx2G) -> ratios stay 5/20 during worldgen burst (no 40/70 expansion),
            // while G1PeriodicGCInterval still pauses to 0 during burst and resumes to 2000 after cooldown.
            String r8 = runForkedProbe(javaBin, probeCp, List.of("-Xmx2G", "-XX:+UseG1GC"));
            check(r8.startsWith("PROBE|40|70|0|false|5|20|2000|true|0|0|2000|on(5%/20%,periodic=2s"),
                    "Large-heap G1 deferred governor mismatch: " + r8);
            check(r8.contains("|BURST|true|5|20|0|true|0|true|5|20|2000|true|on(5%/20%,periodic=burst"),
                    "Large-heap G1 burst must keep 5%/20% ratios while pausing periodic GC: " + r8);
            probesRun++;

            // Case 9 (Wave 15): Production launcher-injected large heap (-Xmx2G + explicit 5/20) -> governor relinquishes
            // ratio ownership and manages periodic GC independently across ready, burst, cooldown, and onPregenFinished().
            String r9 = runForkedProbe(javaBin, probeCp, List.of("-Xmx2G", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=5", "-XX:MaxHeapFreeRatio=20"));
            check(r9.startsWith("PROBE|5|20|0|false|5|20|2000|true|0|0|2000|on(periodic=2s"),
                    "Launcher-injected large-heap governor mismatch: " + r9);
            check(r9.contains("|BURST|true|5|20|0|true|0|true|5|20|2000|true|on(periodic=burst"),
                    "Launcher-injected large-heap burst mismatch: " + r9);
            probesRun++;

            // Case 10 (Wave 15): Min-only managed on small heap (-Xmx256m, explicit Max=45, then operator lowers Max=15)
            // -> burst clamps Min to 15 and statusSummary() accurately reports min=15% (not min=40%), then restores to min=5%.
            String r10 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-XX:MaxHeapFreeRatio=45", "-Dpillow.test.postReadyMax=15"));
            check(r10.startsWith("PROBE|40|45|0|false|5|45|2000|true|0|0|2000|on(min=5%,periodic=2s"),
                    "Small-heap min-only governor mismatch: " + r10);
            check(r10.contains("|BURST|true|15|15|0|true|0|true|5|15|2000|true|on(min=15%,periodic=burst"),
                    "Small-heap min-only burst must clamp and report min=15%: " + r10);
            probesRun++;

            // Case 11 (Wave 15): Min-only managed on large heap (-Xmx2G, explicit Max=45) -> stays min=5% during burst.
            String r11 = runForkedProbe(javaBin, probeCp, List.of("-Xmx2G", "-XX:+UseG1GC", "-XX:MaxHeapFreeRatio=45"));
            check(r11.startsWith("PROBE|40|45|0|false|5|45|2000|true|0|0|2000|on(min=5%,periodic=2s"),
                    "Large-heap min-only governor mismatch: " + r11);
            check(r11.contains("|BURST|true|5|45|0|true|0|true|5|45|2000|true|on(min=5%,periodic=burst"),
                    "Large-heap min-only burst must stay min=5%: " + r11);
            probesRun++;

            // Case 12 (Wave 15): Max-only managed on small heap (-Xmx256m, explicit Min=10) -> max=20% ready, max=70% burst, max=20% restored.
            String r12 = runForkedProbe(javaBin, probeCp, List.of("-Xmx256m", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=10"));
            check(r12.startsWith("PROBE|10|70|0|false|10|20|2000|true|0|0|2000|on(max=20%,periodic=2s"),
                    "Small-heap max-only governor mismatch: " + r12);
            check(r12.contains("|BURST|true|10|70|0|true|0|true|10|20|2000|true|on(max=70%,periodic=burst"),
                    "Small-heap max-only burst mismatch: " + r12);
            probesRun++;

            // Case 13 (Wave 15): Max-only managed on large heap (-Xmx2G, explicit Min=10) -> stays max=20% during burst.
            String r13 = runForkedProbe(javaBin, probeCp, List.of("-Xmx2G", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=10"));
            check(r13.startsWith("PROBE|10|70|0|false|10|20|2000|true|0|0|2000|on(max=20%,periodic=2s"),
                    "Large-heap max-only governor mismatch: " + r13);
            check(r13.contains("|BURST|true|10|20|0|true|0|true|10|20|2000|true|on(max=20%,periodic=burst"),
                    "Large-heap max-only burst must stay max=20%: " + r13);
            probesRun++;

            // Case 14 (Wave 17): Default G1 on 2 GiB heap with active players -> immediately relaxes to 25%/50% and periodic=30s,
            // pauses periodic on 30ms tick & overlapping worldgen burst, resets cooldown on reconnect, and exits on frozen non-32 tickCount.
            String r14 = runForkedProbe(javaBin, probeCp, List.of("-Xmx2G", "-XX:+UseG1GC", "-Dpillow.test.players=true"));
            check(r14.contains("|PLAYERS|true|25|50|30000|0|30000|true|true|true|true|5|20|2000|on(25%/50%,periodic=30s"),
                    "Active-player relaxation/overlap/reconnect/frozen-tick mismatch: " + r14);
            probesRun++;

            // Case 15 (Wave 17): Direct launcher-owned 5%/20% pair (-Dpillowmc.directLaunched=true -Dpillowmc.autoG1Ratios=true)
            // -> governor retains ratio ownership and relaxes 5/20 -> 25/50 when players join, then restores to 5/20.
            String r15 = runForkedProbe(javaBin, probeCp, List.of(
                    "-Xmx2G", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=5", "-XX:MaxHeapFreeRatio=20",
                    "-Dpillowmc.directLaunched=true", "-Dpillowmc.autoG1Ratios=true", "-Dpillow.test.players=true"));
            check(r15.startsWith("PROBE|5|20|0|false|5|20|2000|true|0|0|2000|on(5%/20%,periodic=2s"),
                    "Launcher-owned autoG1Ratios ready mismatch: " + r15);
            check(r15.contains("|PLAYERS|true|25|50|30000|0|30000|true|true|true|true|5|20|2000|on(25%/50%,periodic=30s"),
                    "Launcher-owned autoG1Ratios active-player mismatch: " + r15);
            probesRun++;

            // Case 16 (Wave 17): Spoofed autoG1Ratios with operator MinHeapFreeRatio=30 -> governor must NOT clobber operator's 30!
            String r16 = runForkedProbe(javaBin, probeCp, List.of(
                    "-Xmx2G", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=30",
                    "-Dpillowmc.directLaunched=true", "-Dpillowmc.autoG1Ratios=true", "-Dpillow.test.players=true"));
            check(r16.startsWith("PROBE|30|70|0|false|30|70|2000|true|0|0|2000|on(periodic=2s"),
                    "Operator MinHeapFreeRatio=30 must not be overridden even with autoG1Ratios: " + r16);
            check(r16.contains("|PLAYERS|true|30|70|30000|0|30000|true|true|true|true|30|70|2000|on(periodic=30s"),
                    "Operator MinHeapFreeRatio=30 active-player mismatch: " + r16);
            probesRun++;

            // Case 17 (Wave 17): Spoofed autoG1Ratios with mixed operator pair (Min=5, Max=45) -> MUST NOT reclaim Min=5!
            String r17 = runForkedProbe(javaBin, probeCp, List.of(
                    "-Xmx2G", "-XX:+UseG1GC", "-XX:MinHeapFreeRatio=5", "-XX:MaxHeapFreeRatio=45",
                    "-Dpillowmc.directLaunched=true", "-Dpillowmc.autoG1Ratios=true", "-Dpillow.test.players=true"));
            check(r17.startsWith("PROBE|5|45|0|false|5|45|2000|true|0|0|2000|on(periodic=2s"),
                    "Mixed operator pair (5/45) must not reclaim Min=5 even with autoG1Ratios: " + r17);
            check(r17.contains("|PLAYERS|true|5|45|30000|0|30000|true|true|true|true|5|45|2000|on(periodic=30s"),
                    "Mixed operator pair (5/45) must stay 5/45 across player join: " + r17);
            probesRun++;

            // Case 18 (Wave 17): External VM change to 60/80 before player join -> MUST reconcile to exact 25/50 (not 25/60)!
            String r18 = runForkedProbe(javaBin, probeCp, List.of(
                    "-Xmx2G", "-XX:+UseG1GC", "-Dpillow.test.players=true", "-Dpillow.test.externalHigh=true"));
            check(r18.contains("|PLAYERS|true|25|50|30000|0|30000|true|true|true|true|5|20|2000|on(25%/50%,periodic=30s"),
                    "External 60/80 ratio change must reconcile cleanly to exact 25/50: " + r18);
            probesRun++;
            checks += 36;
        } finally {
            try (Stream<Path> walk = Files.walk(probeDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }

        // 11c. Launcher pure-helper unit tests (always exercised, falling back to bootstrapJar if direct-launched)
        java.net.URLClassLoader bootLoader = null;
        try {
            Class<?> bootMain = null;
            try {
                bootMain = Class.forName("org.bukkit.craftbukkit.bootstrap.Main");
            } catch (ClassNotFoundException directLaunch) {
                String bootJar = System.getProperty("pillow.test.bootstrapJar");
                if (bootJar != null && !bootJar.isEmpty() && Files.isRegularFile(Path.of(bootJar))) {
                    bootLoader = new java.net.URLClassLoader(
                            new java.net.URL[]{Path.of(bootJar).toUri().toURL()},
                            ClassLoader.getPlatformClassLoader());
                    bootMain = Class.forName("org.bukkit.craftbukkit.bootstrap.Main", false, bootLoader);
                }
            }
            check(bootMain != null,
                    "org.bukkit.craftbukkit.bootstrap.Main must be loadable directly or via -Dpillow.test.bootstrapJar");
            Method limitM = bootMain.getDeclaredMethod("shouldLimitCompilerThreads",
                    int.class, boolean.class, boolean.class, boolean.class, boolean.class, int.class, int.class, boolean.class);
            Method initM = bootMain.getDeclaredMethod("computeBootInitialHeapMb",
                    long.class, long.class, boolean.class, boolean.class);
            Method appendM = bootMain.getDeclaredMethod("appendBootTuningFlags",
                    List.class, StringBuilder.class, boolean.class, long.class);
            Method originM = bootMain.getDeclaredMethod("isVmOptionDefaultOrErgonomic",
                    com.sun.management.HotSpotDiagnosticMXBean.class, String.class);
            Method optTrueM = bootMain.getDeclaredMethod("isOptionalVmFlagTrue",
                    com.sun.management.HotSpotDiagnosticMXBean.class, String.class);
            Method readBoolM = bootMain.getDeclaredMethod("readBoolVmOptionOrNull",
                    com.sun.management.HotSpotDiagnosticMXBean.class, String.class);
            Method readLongM = bootMain.getDeclaredMethod("readLongVmOptionOrNull",
                    com.sun.management.HotSpotDiagnosticMXBean.class, String.class);
            Method fpM = bootMain.getDeclaredMethod("computeAotFingerprint",
                    String.class, String.class, boolean.class);
            Method platM = null;
            Method shouldDirectM = null;
            boolean requireDirectLaunchHelpers = Runtime.version().feature() >= 25;
            try {
                platM = bootMain.getDeclaredMethod("isDirectExecPlatform",
                        boolean.class, boolean.class, boolean.class, boolean.class);
                shouldDirectM = bootMain.getDeclaredMethod("shouldLaunchDirectOnPlatform",
                        boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, int.class, int.class);
            } catch (NoSuchMethodException missingOnLegacyJava) {
                if (requireDirectLaunchHelpers) {
                    throw missingOnLegacyJava;
                }
            }
            limitM.setAccessible(true);
            initM.setAccessible(true);
            appendM.setAccessible(true);
            originM.setAccessible(true);
            optTrueM.setAccessible(true);
            readBoolM.setAccessible(true);
            readLongM.setAccessible(true);
            fpM.setAccessible(true);
            int launcherCount = 0;
            if (platM != null && shouldDirectM != null) {
                platM.setAccessible(true);
                shouldDirectM.setAccessible(true);

                Method reexecM = bootMain.getDeclaredMethod("isWindowsReexecEnabled", String.class);
                reexecM.setAccessible(true);
                check(!(Boolean) reexecM.invoke(null, (Object) null), "Windows relaunch must be off by default"); launcherCount++;
                check(!(Boolean) reexecM.invoke(null, "false"), "windowsReexec=false must disable the relaunch"); launcherCount++;
                check((Boolean) reexecM.invoke(null, "true"), "windowsReexec=true must enable the relaunch"); launcherCount++;

                // Windows Auto-AOT & direct launch gating (POSIX unchanged; Windows gated by windowsReexec + autoAot + Java 25+ + cp len)
                check((Boolean) platM.invoke(null, true, false, false, false), "Linux must allow direct exec"); launcherCount++;
                check((Boolean) platM.invoke(null, false, true, false, false), "macOS must allow direct exec"); launcherCount++;
                check((Boolean) platM.invoke(null, false, false, true, true), "Windows with windowsReexec=true must allow direct launch"); launcherCount++;
                check(!(Boolean) platM.invoke(null, false, false, true, false), "Windows with windowsReexec=false must disable direct launch"); launcherCount++;
                check(!(Boolean) platM.invoke(null, false, false, false, true), "Unknown OS must not allow direct launch"); launcherCount++;
                check((Boolean) shouldDirectM.invoke(null, true, false, false, false, false, 21, 50_000), "Linux must always execve regardless of autoAot/cpLen"); launcherCount++;
                check((Boolean) shouldDirectM.invoke(null, false, true, false, false, false, 21, 50_000), "macOS must always execve regardless of autoAot/cpLen"); launcherCount++;
                check((Boolean) shouldDirectM.invoke(null, false, false, true, true, true, 25, 8_000), "Windows Java 25 autoAot=true normal cp must launch direct"); launcherCount++;
                check((Boolean) shouldDirectM.invoke(null, false, false, true, true, true, 25, 24_000), "Windows Java 25 exact 24_000 cp boundary must launch direct"); launcherCount++;
                check(!(Boolean) shouldDirectM.invoke(null, false, false, true, true, false, 25, 8_000), "Windows autoAot=false must stay in-process"); launcherCount++;
                check(!(Boolean) shouldDirectM.invoke(null, false, false, true, true, true, 21, 8_000), "Windows Java 21 must stay in-process"); launcherCount++;
                check(!(Boolean) shouldDirectM.invoke(null, false, false, true, true, true, 25, 24_001), "Windows oversized classpath must fall back in-process"); launcherCount++;
            }

            // Chunk packets are mutable, so they may only be shared with players whose pipeline is untouched by plugins.
            var embedded = new io.netty.channel.embedded.EmbeddedChannel();
            var sharedConnection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
            check(!sharedConnection.pillowHasStockPipeline(), "A connection without a channel must not share packets"); launcherCount++;
            sharedConnection.channel = embedded;
            check(sharedConnection.pillowHasStockPipeline(), "An unmodified pipeline must allow packet sharing"); launcherCount++;
            embedded.pipeline().addLast("plugin", new io.netty.channel.ChannelDuplexHandler());
            check(!sharedConnection.pillowHasStockPipeline(), "A plugin handler must disable packet sharing"); launcherCount++;
            embedded.pipeline().remove("plugin");
            sharedConnection.flushChannel();
            embedded.write(io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{1}));
            sharedConnection.flushChannel();
            check(embedded.outboundMessages().size() == 1, "Data a plugin wrote to the channel must be flushed"); launcherCount++;
            embedded.finishAndReleaseAll();

            Method ownJvmM = bootMain.getDeclaredMethod("belongsToThisJvm", String.class);
            ownJvmM.setAccessible(true);
            for (String arg : new String[]{"-Dcom.sun.management.jmxremote.port=9010", "-Dcom.sun.management.jmxremote", "-javaagent:a.jar",
                    "-agentlib:jdwp=server=y", "-agentpath:/a.so", "-Xrunjdwp:server=y", "-XX:StartFlightRecording=filename=a.jfr"}) {
                check((Boolean) ownJvmM.invoke(null, arg), arg + " must prevent a relaunch"); launcherCount++;
            }
            check(!(Boolean) ownJvmM.invoke(null, "-Xmx4G"), "Ordinary options must allow a relaunch"); launcherCount++;

            Method envM = bootMain.getDeclaredMethod("withoutEnvironmentOptions", java.util.List.class, java.util.Map.class);
            envM.setAccessible(true);
            check(envM.invoke(null, java.util.List.of("-Da=1", "-Db=x y", "-Xmx4G", "-Da=1", "-Xmx2G"),
                    java.util.Map.of("JAVA_TOOL_OPTIONS", " -Da=1  '-Db=x y' -Dmissing", "_JAVA_OPTIONS", "-Xmx2G", "OTHER", "-Xmx4G"))
                    .equals(java.util.List.of("-Xmx4G", "-Da=1")), "Options the new JVM reads from its environment must not be passed twice"); launcherCount++;
            check(envM.invoke(null, java.util.List.of("-Xmx4G"), java.util.Map.of()).equals(java.util.List.of("-Xmx4G")), "Other options must be kept"); launcherCount++;

            Method headroomM = bootMain.getDeclaredMethod("hasAotTrainingHeadroom", long.class, long.class, long.class);
            headroomM.setAccessible(true);
            long gib = 1L << 30;
            check((Boolean) headroomM.invoke(null, 0L, 8 * gib, gib), "Unknown memory must allow AOT training"); launcherCount++;
            check((Boolean) headroomM.invoke(null, 10 * gib, 8 * gib, gib / 2), "8 GiB heap fits in 10 GiB"); launcherCount++;
            check(!(Boolean) headroomM.invoke(null, 10 * gib - 1, 8 * gib, gib / 2), "Training needs 2 GiB beyond an 8 GiB heap"); launcherCount++;
            check(!(Boolean) headroomM.invoke(null, 16 * gib, 8 * gib, 8 * gib), "Training starts with the same initial heap"); launcherCount++;
            check((Boolean) headroomM.invoke(null, 2 * gib, gib / 2, 0L), "A small heap needs little headroom"); launcherCount++;
            check(!(Boolean) headroomM.invoke(null, 8 * gib, Long.MAX_VALUE, gib), "An unlimited heap must not overflow"); launcherCount++;

            // Fail-closed when diagnostic MXBean is unavailable
            check(!(Boolean) originM.invoke(null, null, "InitialHeapSize"),
                    "Null HotSpotDiagnosticMXBean must fail closed (treat option origin as unknown)"); launcherCount++;
            check(!(Boolean) optTrueM.invoke(null, null, "UseJVMCICompiler"),
                    "Null HotSpotDiagnosticMXBean must return false for optional VM flags"); launcherCount++;
            check(readBoolM.invoke(null, null, "UseCompiler") == null,
                    "Null HotSpotDiagnosticMXBean must return null for readBoolVmOptionOrNull"); launcherCount++;
            check(readLongM.invoke(null, null, "InitialHeapSize") == null,
                    "Null HotSpotDiagnosticMXBean must return null for readLongVmOptionOrNull"); launcherCount++;

            // CPU counts 1/4/5, JVMCI, and flag overrides
            check((Boolean) limitM.invoke(null, 1, true, false, true, true, 4, 3, false), "1-core default should limit compilers"); launcherCount++;
            check((Boolean) limitM.invoke(null, 4, true, false, true, true, 4, 3, false), "4-core default should limit compilers"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 5, true, false, true, true, 4, 3, false), "5-core must NOT limit compilers"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, false, false, true, true, 4, 3, false), "autoMemory=false must NOT limit compilers"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, true, true, true, true, 4, 3, false), "Explicit compiler flag must NOT be overridden"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, true, false, false, true, 4, 3, false), "-Xint/UseCompiler=false must NOT limit compilers"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, true, false, true, false, 4, 3, false), "-XX:-TieredCompilation must NOT limit compilers"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, true, false, true, true, 1, 3, false), "TieredStopAtLevel=1 must NOT limit compilers"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, true, false, true, true, 4, 2, false), "Already <=2 compiler threads must NOT inject flag"); launcherCount++;
            check(!(Boolean) limitM.invoke(null, 4, true, false, true, true, 4, 3, true), "Active JVMCI must NOT inject CICompilerCount=2"); launcherCount++;

            // Heap maxima 255/256/512/1024 MiB, unknown negative initial heap, & never shrinking larger ergonomic initial heap
            long mib = 1_048_576L;
            check((Long) initM.invoke(null, 255L * mib, 16L * mib, true, false) == 0L, "255 MiB max must skip initial heap"); launcherCount++;
            check((Long) initM.invoke(null, 256L * mib, 16L * mib, true, false) == 128L, "256 MiB max must target 128 MiB"); launcherCount++;
            check((Long) initM.invoke(null, 512L * mib, 16L * mib, true, false) == 256L, "512 MiB max must target 256 MiB"); launcherCount++;
            check((Long) initM.invoke(null, 1024L * mib, 16L * mib, true, false) == 256L, "1024 MiB max must clamp to 256 MiB"); launcherCount++;
            check((Long) initM.invoke(null, 1024L * mib, 300L * mib, true, false) == 0L, "Must never shrink larger ergonomic initial heap on <=1 GiB"); launcherCount++;
            check((Long) initM.invoke(null, 1536L * mib, 1024L * mib, true, false) == 256L, "Large heap (>=1.5 GiB) with oversized ergonomic initial heap must cap to 256 MiB"); launcherCount++;
            check((Long) initM.invoke(null, 8192L * mib, 1024L * mib, true, true) == 0L, "Explicit initial heap on large heap must NOT be overridden"); launcherCount++;
            check((Long) initM.invoke(null, 8192L * mib, 256L * mib, true, false) == 0L, "Already 256 MiB initial heap on large heap must skip injection"); launcherCount++;
            check((Long) initM.invoke(null, 1024L * mib, -1L, true, false) == 0L, "Unknown negative initial heap must fail closed"); launcherCount++;
            check((Long) initM.invoke(null, 1024L * mib, 16L * mib, false, false) == 0L, "autoMemory=false must skip initial heap"); launcherCount++;
            check((Long) initM.invoke(null, 1024L * mib, 16L * mib, true, true) == 0L, "Explicit initial heap must skip injection"); launcherCount++;

            // Actual argument & gcSig construction + AOT fingerprint sensitivity (InitialHeapSize, CompactObjectHeaders, heap-layout flags)
            List<String> cmdA = new ArrayList<>();
            StringBuilder sigA = new StringBuilder("-Xmx1G+StrDedup");
            appendM.invoke(null, cmdA, sigA, true, 256L);
            check(cmdA.equals(List.of("-XX:CICompilerCount=2", "-XX:InitialHeapSize=256m")),
                    "Unexpected appended boot tuning flags: " + cmdA); launcherCount++;
            check(sigA.toString().contains("-XX:InitialHeapSize=256m"),
                    "gcSig must include injected InitialHeapSize: " + sigA); launcherCount++;
            check(!sigA.toString().contains("CICompilerCount"),
                    "gcSig should not invalidate AOT archive on CICompilerCount alone: " + sigA); launcherCount++;

            List<String> cmdB = new ArrayList<>();
            StringBuilder sigB = new StringBuilder("-Xmx1G+StrDedup");
            appendM.invoke(null, cmdB, sigB, false, 128L);
            String fpA = (String) fpM.invoke(null, "jarhash", sigA.toString(), false);
            String fpA2 = (String) fpM.invoke(null, "jarhash", sigA.toString(), false);
            String fpACompact = (String) fpM.invoke(null, "jarhash", sigA.toString(), true);
            String fpB = (String) fpM.invoke(null, "jarhash", sigB.toString(), false);
            check(fpA.equals(fpA2), "AOT fingerprint must be deterministic"); launcherCount++;
            check(!fpA.equals(fpB), "AOT fingerprint must reflect injected InitialHeapSize changes"); launcherCount++;
            check(!fpA.equals(fpACompact), "AOT fingerprint must distinguish +UseCompactObjectHeaders from -UseCompactObjectHeaders"); launcherCount++;

            // Wave 15 / Wave 17: low-RSS G1GC sizing (gated to >=5 CPUs so <=4-core Pi/VPS avoids GCTimeRatio=1 thrashing)
            // and high-core GC thread cap helpers
            Method lowRssM = bootMain.getDeclaredMethod("shouldTuneG1LowRss",
                    int.class, long.class, boolean.class, boolean.class, boolean.class, boolean.class);
            Method capGcM = bootMain.getDeclaredMethod("shouldCapHighCoreG1Threads",
                    int.class, long.class, boolean.class, boolean.class, boolean.class, boolean.class);
            Method appendLowRssM = bootMain.getDeclaredMethod("appendLowRssG1Flags",
                    List.class, StringBuilder.class, boolean.class, boolean.class);
            lowRssM.setAccessible(true);
            capGcM.setAccessible(true);
            appendLowRssM.setAccessible(true);
            check(!(Boolean) lowRssM.invoke(null, 8, 1024L * mib, true, true, true, false), "1 GiB heap must skip low-RSS G1 sizing"); launcherCount++;
            check(!(Boolean) lowRssM.invoke(null, 4, 2048L * mib, true, true, true, false), "4-core Pi/VPS must skip aggressive GCTimeRatio=1 G1 sizing"); launcherCount++;
            check((Boolean) lowRssM.invoke(null, 5, 1536L * mib, true, true, true, false), "5+ CPU 1.5 GiB G1 heap must enable low-RSS G1 sizing"); launcherCount++;
            check(!(Boolean) lowRssM.invoke(null, 12, 8192L * mib, false, true, true, false), "autoMemory=false must skip low-RSS G1 sizing"); launcherCount++;
            check(!(Boolean) lowRssM.invoke(null, 12, 8192L * mib, true, false, true, false), "lowRssGc=false must skip low-RSS G1 sizing"); launcherCount++;
            check(!(Boolean) lowRssM.invoke(null, 12, 8192L * mib, true, true, false, false), "Non-G1 collector must skip low-RSS G1 sizing"); launcherCount++;
            check(!(Boolean) lowRssM.invoke(null, 12, 8192L * mib, true, true, true, true), "Explicit G1 sizing flag must skip low-RSS G1 sizing"); launcherCount++;

            check(!(Boolean) capGcM.invoke(null, 15, 8192L * mib, true, true, true, false), "15 CPUs must not cap GC threads"); launcherCount++;
            check((Boolean) capGcM.invoke(null, 16, 8192L * mib, true, true, true, false), "16+ CPUs on >=1.5 GiB G1 heap must cap GC threads"); launcherCount++;
            check(!(Boolean) capGcM.invoke(null, 24, 1024L * mib, true, true, true, false), "1 GiB heap must not cap GC threads"); launcherCount++;
            check(!(Boolean) capGcM.invoke(null, 24, 8192L * mib, true, true, true, true), "Explicit GC thread flag must not be overridden"); launcherCount++;

            List<String> lowCmd = new ArrayList<>();
            StringBuilder lowSig = new StringBuilder("-Xmx8G");
            appendLowRssM.invoke(null, lowCmd, lowSig, true, true);
            check(lowCmd.equals(List.of(
                    "-XX:MinHeapFreeRatio=5",
                    "-XX:MaxHeapFreeRatio=20",
                    "-XX:GCTimeRatio=1",
                    "-XX:G1ReservePercent=5",
                    "-XX:InitiatingHeapOccupancyPercent=10",
                    "-XX:G1HeapWastePercent=2",
                    "-Dpillowmc.autoG1Ratios=true",
                    "-XX:ParallelGCThreads=8",
                    "-XX:ConcGCThreads=2"
            )), "Unexpected Wave 17 low-RSS G1 flags: " + lowCmd); launcherCount++;
            check(lowSig.toString().contains("+LowRss2") && lowSig.toString().contains("+Gc8_2"),
                    "Wave 17 gcSig must include +LowRss2 and +Gc8_2: " + lowSig); launcherCount++;

            // Independent sizing-only vs thread-only AOT fingerprints
            List<String> sizeOnlyCmd = new ArrayList<>();
            StringBuilder sizeOnlySig = new StringBuilder("-Xmx8G");
            appendLowRssM.invoke(null, sizeOnlyCmd, sizeOnlySig, true, false);
            List<String> threadOnlyCmd = new ArrayList<>();
            StringBuilder threadOnlySig = new StringBuilder("-Xmx8G");
            appendLowRssM.invoke(null, threadOnlyCmd, threadOnlySig, false, true);
            String fpBase = (String) fpM.invoke(null, "jarhash", "-Xmx8G", true);
            String fpSizeOnly = (String) fpM.invoke(null, "jarhash", sizeOnlySig.toString(), true);
            String fpThreadOnly = (String) fpM.invoke(null, "jarhash", threadOnlySig.toString(), true);
            String fpBoth = (String) fpM.invoke(null, "jarhash", lowSig.toString(), true);
            check(sizeOnlyCmd.size() == 7 && threadOnlyCmd.size() == 2
                    && !fpBase.equals(fpSizeOnly) && !fpBase.equals(fpThreadOnly)
                    && !fpSizeOnly.equals(fpThreadOnly) && !fpSizeOnly.equals(fpBoth) && !fpThreadOnly.equals(fpBoth),
                    "AOT fingerprint must independently distinguish +LowRss2, +Gc8_2, and both"); launcherCount++;

            // Argument classification helpers (including -Xmn and experimental G1 young-gen options)
            Method initArgM = bootMain.getDeclaredMethod("hasExplicitInitialHeapArg", List.class);
            Method g1ArgM = bootMain.getDeclaredMethod("hasExplicitG1SizingArg", List.class);
            Method gcThreadArgM = bootMain.getDeclaredMethod("hasExplicitGcThreadArg", List.class);
            Method optOriginM = bootMain.getDeclaredMethod("isOptionalVmOptionDefaultOrErgonomic",
                    com.sun.management.HotSpotDiagnosticMXBean.class, String.class);
            initArgM.setAccessible(true);
            g1ArgM.setAccessible(true);
            gcThreadArgM.setAccessible(true);
            optOriginM.setAccessible(true);

            check((Boolean) initArgM.invoke(null, List.of("-Xmx8G", "-Xmn512m")), "-Xmn must be detected as explicit initial-heap arg"); launcherCount++;
            check((Boolean) initArgM.invoke(null, List.of("-Xmx8G", "-XX:NewSize=256m")), "-XX:NewSize must be detected as explicit initial-heap arg"); launcherCount++;
            check(!(Boolean) initArgM.invoke(null, List.of("-Xmx8G", "-XX:+UseG1GC")), "-Xmx8G alone must not mark initial heap explicit"); launcherCount++;

            check((Boolean) g1ArgM.invoke(null, List.of("-Xmx8G", "-Xmn512m")), "-Xmn must be detected as explicit G1 sizing arg"); launcherCount++;
            check((Boolean) g1ArgM.invoke(null, List.of("-Xmx8G", "-XX:G1NewSizePercent=10")), "G1NewSizePercent must be detected as explicit G1 sizing arg"); launcherCount++;
            check((Boolean) g1ArgM.invoke(null, List.of("-Xmx8G", "-XX:G1MaxNewSizePercent=30")), "G1MaxNewSizePercent must be detected as explicit G1 sizing arg"); launcherCount++;
            check(!(Boolean) g1ArgM.invoke(null, List.of("-Xmx8G", "-XX:ParallelGCThreads=8")), "ParallelGCThreads alone must not disable G1 sizing"); launcherCount++;

            check((Boolean) gcThreadArgM.invoke(null, List.of("-XX:ParallelGCThreads=8"))
                    && (Boolean) gcThreadArgM.invoke(null, List.of("-XX:ConcGCThreads=2"))
                    && !(Boolean) gcThreadArgM.invoke(null, List.of("-Xmx8G", "-Xmn512m")),
                    "GC thread arg scanner must detect ParallelGCThreads/ConcGCThreads only"); launcherCount++;

            check(!(Boolean) optOriginM.invoke(null, null, "G1NewSizePercent"),
                    "Null MXBean must fail closed for optional VM options"); launcherCount++;
            if (hs != null) {
                // Locked experimental options without UnlockExperimentalVMOptions must not disable normal G1 tuning
                check((Boolean) optOriginM.invoke(null, hs, "G1NewSizePercent")
                        && (Boolean) optOriginM.invoke(null, hs, "G1MaxNewSizePercent"),
                        "Untouched/locked experimental G1NewSizePercent/G1MaxNewSizePercent must report default/untouched"); launcherCount++;
            }

            // Wave 15: Util.maxAllowedExecutorThreads high-SMT cap & explicit -Dmax.bg.threads precedence
            String prevBgProp = System.getProperty("max.bg.threads");
            try {
                System.clearProperty("max.bg.threads");
                int defaultBg = net.minecraft.util.Util.maxAllowedExecutorThreads();
                int hostCpus = Runtime.getRuntime().availableProcessors();
                long hostMaxHeap = Runtime.getRuntime().maxMemory();
                if (hostMaxHeap > 768L * mib && hostCpus > 16) {
                    int expectedBg = Math.min(16, Math.max(12, hostCpus / 2));
                    check(defaultBg == expectedBg,
                            "Expected high-SMT default worker cap=" + expectedBg + " on " + hostCpus + " CPUs, got " + defaultBg);
                } else {
                    int maxReserve = Math.max(1, hostCpus - 1);
                    check(defaultBg >= 1 && defaultBg <= maxReserve,
                            "Default worker count must reserve 1 core for Server thread (<= " + maxReserve + "), got " + defaultBg);
                }
                launcherCount++;
                System.setProperty("max.bg.threads", "1");
                check(net.minecraft.util.Util.maxAllowedExecutorThreads() == 1,
                        "Explicit -Dmax.bg.threads=1 must override default cap"); launcherCount++;
                // Wave 17: deterministic low-core & high-SMT worker-cap verification independent of test host CPU count
                Method execLimitM = net.minecraft.util.Util.class.getDeclaredMethod("computeDefaultExecutorThreads", int.class, long.class);
                execLimitM.setAccessible(true);
                check((Integer) execLimitM.invoke(null, 1, 2048L * mib) == 1, "1-CPU host must get 1 worker");
                check((Integer) execLimitM.invoke(null, 2, 2048L * mib) == 1, "2-CPU host must reserve 1 core -> 1 worker");
                check((Integer) execLimitM.invoke(null, 3, 2048L * mib) == 2, "3-CPU host must reserve 1 core -> 2 workers");
                check((Integer) execLimitM.invoke(null, 4, 2048L * mib) == 3, "4-CPU Pi 4 (2 GiB) must reserve 1 core -> 3 workers");
                check((Integer) execLimitM.invoke(null, 4, 512L * mib) == 2, "4-CPU small heap (512 MiB) must cap to 2 workers");
                check((Integer) execLimitM.invoke(null, 8, 4096L * mib) == 7, "8-CPU host must get 7 workers");
                check((Integer) execLimitM.invoke(null, 24, 1536L * mib) == 12, "24-CPU <2 GiB host must cap to 12 workers");
                check((Integer) execLimitM.invoke(null, 48, 1536L * mib) == 16, "48-CPU <2 GiB host must cap to 16 workers");
                check((Integer) execLimitM.invoke(null, 24, 8192L * mib) == 20, "24-CPU >=2 GiB host must scale to 20 workers");
                check((Integer) execLimitM.invoke(null, 48, 8192L * mib) == 20, "48-CPU >=2 GiB host must cap to 20 workers");
                launcherCount++;
            } finally {
                if (prevBgProp == null) {
                    System.clearProperty("max.bg.threads");
                } else {
                    System.setProperty("max.bg.threads", prevBgProp);
                }
            }

            // Wave 14: JDK 25 Auto-AOT JEP 515 worldgen flags (workaround for AOTInvokeDynamicLinking 256 KiB humongous abort + eager AOT replay)
            Method aotFlagsM = null;
            try {
                aotFlagsM = bootMain.getDeclaredMethod("appendAutoAotFlags",
                        List.class, Path.class, boolean.class, boolean.class);
            } catch (NoSuchMethodException missingOnLegacyJava) {
                if (requireDirectLaunchHelpers) {
                    throw missingOnLegacyJava;
                }
            }
            if (aotFlagsM != null) {
                aotFlagsM.setAccessible(true);
                Path dummyAot = Path.of("bundler", "pillow-test.aot").toAbsolutePath();

                List<String> createTuned = new ArrayList<>();
                aotFlagsM.invoke(null, createTuned, dummyAot, false, true);
                check(createTuned.equals(List.of(
                        "-XX:+UnlockDiagnosticVMOptions",
                        "-XX:+AOTAdapterCaching",
                        "-XX:+AOTStubCaching",
                        "-XX:-AOTInvokeDynamicLinking",
                        "-XX:AOTCacheOutput=" + dummyAot)),
                        "Unexpected tuned AOT create flags: " + createTuned); launcherCount++;

                List<String> replayTuned = new ArrayList<>();
                aotFlagsM.invoke(null, replayTuned, dummyAot, true, true);
                check(replayTuned.equals(List.of(
                        "-XX:+UnlockDiagnosticVMOptions",
                        "-XX:+AOTAdapterCaching",
                        "-XX:+AOTStubCaching",
                        "-XX:+UnlockExperimentalVMOptions",
                        "-XX:+AOTCompileEagerly",
                        "-XX:AOTCache=" + dummyAot)),
                        "Unexpected tuned AOT replay flags: " + replayTuned); launcherCount++;

                List<String> createUntuned = new ArrayList<>();
                aotFlagsM.invoke(null, createUntuned, dummyAot, false, false);
                check(createUntuned.equals(List.of("-XX:AOTCacheOutput=" + dummyAot)),
                        "Unexpected untuned AOT create flags: " + createUntuned); launcherCount++;

                List<String> replayUntuned = new ArrayList<>();
                aotFlagsM.invoke(null, replayUntuned, dummyAot, true, false);
                check(replayUntuned.equals(List.of("-XX:AOTCache=" + dummyAot)),
                        "Unexpected untuned AOT replay flags: " + replayUntuned); launcherCount++;

                verifyAotRetraining(bootMain);
                launcherCount++;
                Method isUserAotM = bootMain.getDeclaredMethod("isUserAotArg", String.class);
                isUserAotM.setAccessible(true);
                check((Boolean) isUserAotM.invoke(null, "-XX:AOTCache=/tmp/x.aot")
                        && (Boolean) isUserAotM.invoke(null, "-XX:AOTMode=off")
                        && (Boolean) isUserAotM.invoke(null, "-XX:+AOTAdapterCaching")
                        && (Boolean) isUserAotM.invoke(null, "-XX:-AOTClassLinking")
                        && (Boolean) isUserAotM.invoke(null, "-XX:SharedArchiveFile=/tmp/x.jsa")
                        && !((Boolean) isUserAotM.invoke(null, "-Xmx4G"))
                        && !((Boolean) isUserAotM.invoke(null, "-XX:+UseG1GC")),
                        "isUserAotArg must detect all -XX:AOT / -XX:+AOT / -XX:-AOT / -XX:SharedArchiveFile forms");
                launcherCount++;
            }

            launcherChecks = launcherCount;
            checks += launcherChecks;
        } finally {
            if (bootLoader != null) {
                bootLoader.close();
            }
        }
        return new int[]{checks, probesRun, launcherChecks};
    }

    private static String buildGovernorProbeClasspath() throws Exception {
        java.util.LinkedHashSet<String> entries = new java.util.LinkedHashSet<>();
        String sysCp = System.getProperty("java.class.path", "");
        if (!sysCp.isEmpty()) {
            for (String p : sysCp.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
                if (!p.isEmpty()) entries.add(p);
            }
        }
        ClassLoader cl = net.minecraft.util.PillowMemoryGovernor.class.getClassLoader();
        while (cl != null) {
            if (cl instanceof java.net.URLClassLoader ucl) {
                for (java.net.URL u : ucl.getURLs()) {
                    try {
                        entries.add(Path.of(u.toURI()).toString());
                    } catch (Exception ignored) {
                    }
                }
            }
            cl = cl.getParent();
        }
        java.security.CodeSource cs = net.minecraft.util.PillowMemoryGovernor.class.getProtectionDomain().getCodeSource();
        if (cs != null && cs.getLocation() != null) {
            entries.add(Path.of(cs.getLocation().toURI()).toString());
        }
        return String.join(java.io.File.pathSeparator, entries);
    }

    private static String runForkedProbe(String javaBin, String cp, List<String> vmFlags) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.addAll(vmFlags);
        cmd.add("-cp");
        cmd.add(cp);
        cmd.add("GovProbe");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        Thread drainer = new Thread(() -> {
            try (InputStream is = proc.getInputStream()) {
                is.transferTo(baos);
            } catch (IOException ignored) {
            }
        }, "GovProbe-Drainer");
        drainer.setDaemon(true);
        drainer.start();
        try {
            boolean finished = proc.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(5, TimeUnit.SECONDS);
                drainer.join(2000);
                throw new AssertionError("GovProbe timed out for " + vmFlags + ": " + baos.toString(StandardCharsets.UTF_8));
            }
            drainer.join(5000);
            String output = baos.toString(StandardCharsets.UTF_8);
            check(proc.exitValue() == 0, "GovProbe failed (exit=" + proc.exitValue() + ") for " + vmFlags + ": " + output);
            for (String line : output.split("\\R")) {
                if (line.startsWith("PROBE|")) {
                    return line.trim();
                }
            }
            throw new AssertionError("GovProbe produced no PROBE line for " + vmFlags + ": " + output);
        } finally {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    // 12. Wave 7: Climate.RTree Zero-Waste Construction Differential Parity vs Reference Vanilla Builder
    @SuppressWarnings({"unchecked", "rawtypes"})
    private int verifyWave7ClimateRTreeParity() throws Exception {
        Class<?> rtreeClass = Class.forName("net.minecraft.world.level.biome.Climate$RTree");
        Class<?> nodeClass = Class.forName("net.minecraft.world.level.biome.Climate$RTree$Node");
        Class<?> leafClass = Class.forName("net.minecraft.world.level.biome.Climate$RTree$Leaf");
        Class<?> subTreeClass = Class.forName("net.minecraft.world.level.biome.Climate$RTree$SubTree");

        java.lang.reflect.Constructor<?> rtreeCtor = rtreeClass.getDeclaredConstructor(nodeClass);
        rtreeCtor.setAccessible(true);
        java.lang.reflect.Constructor<?> leafCtor = leafClass.getDeclaredConstructor(
                net.minecraft.world.level.biome.Climate.ParameterPoint.class, Object.class);
        leafCtor.setAccessible(true);
        java.lang.reflect.Constructor<?> subTreeListCtor = subTreeClass.getDeclaredConstructor(List.class);
        subTreeListCtor.setAccessible(true);
        Field psField = nodeClass.getDeclaredField("parameterSpace");
        psField.setAccessible(true);
        Field childrenField = subTreeClass.getDeclaredField("children");
        childrenField.setAccessible(true);

        Field flatBoundsField = rtreeClass.getDeclaredField("flatBounds");
        Field flatBoundsIntField = rtreeClass.getDeclaredField("flatBoundsInt");
        Field flatOffsetSqField = rtreeClass.getDeclaredField("flatOffsetSq");
        Field flatChildStartField = rtreeClass.getDeclaredField("flatChildStart");
        Field flatChildEndField = rtreeClass.getDeclaredField("flatChildEnd");
        Field flatLeavesField = rtreeClass.getDeclaredField("flatLeaves");
        flatBoundsField.setAccessible(true);
        flatBoundsIntField.setAccessible(true);
        flatOffsetSqField.setAccessible(true);
        flatChildStartField.setAccessible(true);
        flatChildEndField.setAccessible(true);
        flatLeavesField.setAccessible(true);

        Method createWithFanout = rtreeClass.getDeclaredMethod("create", List.class, int.class);
        createWithFanout.setAccessible(true);
        Method searchFast = rtreeClass.getDeclaredMethod("searchFast",
                long.class, long.class, long.class, long.class, long.class, long.class);
        searchFast.setAccessible(true);

        Method paramSpaceMethod = net.minecraft.world.level.biome.Climate.ParameterPoint.class.getDeclaredMethod("parameterSpace");
        paramSpaceMethod.setAccessible(true);

        int checks = 0;
        Random rng = new Random(0xC11BA7E7L);
        int[] sizes = {1, 2, 18, 19, 20, 360, 361, 362, 1200};
        int[] fanouts = {3, 7, 19};

        for (int sz : sizes) {
            List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, Integer>> pts = new ArrayList<>(sz);
            for (int i = 0; i < sz; ++i) {
                if (i % 17 == 0 && i > 0) {
                    // Duplicate identical parameter point to verify sort stability
                    pts.add(com.mojang.datafixers.util.Pair.of(pts.get(i - 1).getFirst(), i));
                    continue;
                }
                net.minecraft.world.level.biome.Climate.Parameter[] p = new net.minecraft.world.level.biome.Climate.Parameter[6];
                for (int d = 0; d < 6; ++d) {
                    long a = (i % 5 == 0) ? (-3L - rng.nextInt(50)) : (rng.nextInt(40001) - 20000);
                    long b = a + rng.nextInt(4000);
                    p[d] = new net.minecraft.world.level.biome.Climate.Parameter(a, b);
                }
                long off = rng.nextInt(10000);
                pts.add(com.mojang.datafixers.util.Pair.of(
                        new net.minecraft.world.level.biome.Climate.ParameterPoint(p[0], p[1], p[2], p[3], p[4], p[5], off), i));
            }
            for (int fanout : fanouts) {
                if (sz > 400 && fanout == 3) continue;
                Object actualTree = createWithFanout.invoke(null, pts, fanout);
                List<Object> refLeaves = new ArrayList<>(sz);
                for (var pair : pts) {
                    Object leaf = leafCtor.newInstance(pair.getFirst(), pair.getSecond());
                    if (fanout == 19) {
                        net.minecraft.world.level.biome.Climate.Parameter[] leafPs =
                                (net.minecraft.world.level.biome.Climate.Parameter[]) psField.get(leaf);
                        List<net.minecraft.world.level.biome.Climate.Parameter> expectedPs =
                                (List<net.minecraft.world.level.biome.Climate.Parameter>) paramSpaceMethod.invoke(pair.getFirst());
                        check(Arrays.asList(leafPs).equals(expectedPs),
                                "Generated Leaf.parameterSpace diverged from ParameterPoint.parameterSpace() at sz=" + sz);
                    }
                    refLeaves.add(leaf);
                }
                Object refRoot = refVanillaBuildRTree(7, refLeaves, fanout, psField, childrenField, subTreeListCtor);
                Object refTree = rtreeCtor.newInstance(refRoot);

                check(Arrays.equals((int[]) flatBoundsIntField.get(actualTree), (int[]) flatBoundsIntField.get(refTree)),
                        "flatBoundsInt diverged at size=" + sz + " fanout=" + fanout);
                check(Arrays.equals((long[]) flatBoundsField.get(actualTree), (long[]) flatBoundsField.get(refTree)),
                        "flatBounds diverged at size=" + sz + " fanout=" + fanout);
                check(Arrays.equals((long[]) flatOffsetSqField.get(actualTree), (long[]) flatOffsetSqField.get(refTree)),
                        "flatOffsetSq diverged at size=" + sz + " fanout=" + fanout);
                check(Arrays.equals((int[]) flatChildStartField.get(actualTree), (int[]) flatChildStartField.get(refTree)),
                        "flatChildStart diverged at size=" + sz + " fanout=" + fanout);
                check(Arrays.equals((int[]) flatChildEndField.get(actualTree), (int[]) flatChildEndField.get(refTree)),
                        "flatChildEnd diverged at size=" + sz + " fanout=" + fanout);
                check(Arrays.equals((Object[]) flatLeavesField.get(actualTree), (Object[]) flatLeavesField.get(refTree)),
                        "flatLeaves diverged at size=" + sz + " fanout=" + fanout);

                for (int q = 0; q < 20; ++q) {
                    long t0 = rng.nextInt(50000) - 25000;
                    long t1 = rng.nextInt(50000) - 25000;
                    long t2 = rng.nextInt(50000) - 25000;
                    long t3 = rng.nextInt(50000) - 25000;
                    long t4 = rng.nextInt(50000) - 25000;
                    long t5 = rng.nextInt(50000) - 25000;
                    Object aRes = searchFast.invoke(actualTree, t0, t1, t2, t3, t4, t5);
                    Object rRes = searchFast.invoke(refTree, t0, t1, t2, t3, t4, t5);
                    check(aRes.equals(rRes), "searchFast diverged at size=" + sz + " fanout=" + fanout);
                }
                checks++;
            }
        }

        // Edge case: all dimensions produce exact Long.MAX_VALUE cost -> must throw NullPointerException identically to Vanilla
        List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, Integer>> maxCostPts = new ArrayList<>();
        net.minecraft.world.level.biome.Climate.Parameter zero = new net.minecraft.world.level.biome.Climate.Parameter(0L, 0L);
        net.minecraft.world.level.biome.Climate.Parameter one = new net.minecraft.world.level.biome.Climate.Parameter(1L, 1L);
        net.minecraft.world.level.biome.Climate.Parameter fullMaxSpan = new net.minecraft.world.level.biome.Climate.Parameter(0L, Long.MAX_VALUE);
        for (int i = 0; i < 4; ++i) {
            maxCostPts.add(com.mojang.datafixers.util.Pair.of(
                    new net.minecraft.world.level.biome.Climate.ParameterPoint(zero, zero, zero, zero, zero, zero, 0L), i));
        }
        maxCostPts.add(com.mojang.datafixers.util.Pair.of(
                new net.minecraft.world.level.biome.Climate.ParameterPoint(fullMaxSpan, one, one, one, one, one, 1L), 4));
        List<Object> refMaxLeaves = new ArrayList<>();
        for (var pair : maxCostPts) {
            refMaxLeaves.add(leafCtor.newInstance(pair.getFirst(), pair.getSecond()));
        }
        boolean vanillaThrewNpe = false;
        try {
            refVanillaBuildRTree(7, refMaxLeaves, 2, psField, childrenField, subTreeListCtor);
        } catch (NullPointerException expected) {
            vanillaThrewNpe = true;
        }
        check(vanillaThrewNpe, "Reference Vanilla builder must throw NPE on all-Long.MAX_VALUE cost split");
        boolean threwNpe = false;
        try {
            createWithFanout.invoke(null, maxCostPts, 2);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            threwNpe = (ite.getCause() instanceof NullPointerException);
        }
        check(threwNpe, "All-Long.MAX_VALUE cost split must throw NullPointerException identically to Vanilla");

        // Independent Leaf parameterSpace parity (6 distinct dimensions!) against ParameterPoint.parameterSpace() + brute-force nonzero-offset check
        net.minecraft.world.level.biome.Climate.ParameterPoint offsetPtA = net.minecraft.world.level.biome.Climate.parameters(
                0.05F, -0.10F, 0.20F, -0.25F, 0.30F, -0.35F, 0.10F);
        net.minecraft.world.level.biome.Climate.ParameterPoint offsetPtB = net.minecraft.world.level.biome.Climate.parameters(
                0.20F, -0.10F, 0.20F, -0.25F, 0.30F, -0.35F, 0.00F);
        Object leafA = leafCtor.newInstance(offsetPtA, "A");
        net.minecraft.world.level.biome.Climate.Parameter[] leafAPs =
                (net.minecraft.world.level.biome.Climate.Parameter[]) psField.get(leafA);
        List<net.minecraft.world.level.biome.Climate.Parameter> expectedSpaceA =
                (List<net.minecraft.world.level.biome.Climate.Parameter>) paramSpaceMethod.invoke(offsetPtA);
        check(Arrays.asList(leafAPs).equals(expectedSpaceA),
                "Leaf.parameterSpace diverged from ParameterPoint.parameterSpace(): " + Arrays.toString(leafAPs) + " vs " + expectedSpaceA);
        // At (0.05, -0.10, 0.20, -0.25, 0.30, -0.35): offsetPtA dist^2 = 1000^2 = 1_000_000; offsetPtB dist^2 = 1500^2 = 2_250_000 -> A MUST win!
        // (Double-quantizing offset would give A dist^2 = 10_000_000^2 = 10^14 and wrongly pick B!)
        var offsetList = new net.minecraft.world.level.biome.Climate.ParameterList<>(List.of(
                com.mojang.datafixers.util.Pair.of(offsetPtA, "A"),
                com.mojang.datafixers.util.Pair.of(offsetPtB, "B")));
        var probeTarget = net.minecraft.world.level.biome.Climate.target(0.05F, -0.10F, 0.20F, -0.25F, 0.30F, -0.35F);
        String indexedWinner = offsetList.findValue(probeTarget);
        String bruteWinner = offsetList.findValueBruteForce(probeTarget);
        check("A".equals(bruteWinner) && "A".equals(indexedWinner),
                "Nonzero offset lookup diverged from brute-force: indexed=" + indexedWinner + " brute=" + bruteWinner);

        // Signed-overflow coordinate bounds differential check against reference Vanilla builder
        List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, Integer>> overflowPts = new ArrayList<>();
        long[] extremes = {Long.MIN_VALUE / 2L, -1_000_000_000_000L, -3L, 0L, 3L, 1_000_000_000_000L, Long.MAX_VALUE / 2L};
        for (int i = 0; i < 24; ++i) {
            net.minecraft.world.level.biome.Climate.Parameter[] ep = new net.minecraft.world.level.biome.Climate.Parameter[6];
            for (int d = 0; d < 6; ++d) {
                long lo = extremes[(i + d) % extremes.length];
                long hi = (lo < Long.MAX_VALUE / 2L) ? (lo + (1L << 40)) : Long.MAX_VALUE;
                ep[d] = new net.minecraft.world.level.biome.Climate.Parameter(lo, hi);
            }
            overflowPts.add(com.mojang.datafixers.util.Pair.of(
                    new net.minecraft.world.level.biome.Climate.ParameterPoint(ep[0], ep[1], ep[2], ep[3], ep[4], ep[5], (i % 3) * 500L), i));
        }
        Object actualOverflowTree = createWithFanout.invoke(null, overflowPts, 7);
        List<Object> refOverflowLeaves = new ArrayList<>();
        for (var pair : overflowPts) {
            refOverflowLeaves.add(leafCtor.newInstance(pair.getFirst(), pair.getSecond()));
        }
        Object refOverflowTree = rtreeCtor.newInstance(refVanillaBuildRTree(7, refOverflowLeaves, 7, psField, childrenField, subTreeListCtor));
        check(Arrays.equals((long[]) flatBoundsField.get(actualOverflowTree), (long[]) flatBoundsField.get(refOverflowTree)),
                "Signed-overflow RTree flatBounds diverged from Vanilla");
        check(Arrays.equals((Object[]) flatLeavesField.get(actualOverflowTree), (Object[]) flatLeavesField.get(refOverflowTree)),
                "Signed-overflow RTree flatLeaves diverged from Vanilla");
        checks += 4;
        return checks;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object refVanillaBuildRTree(
            int dimensions, List<Object> children, int childrenPerNode,
            Field psField, Field childrenField, java.lang.reflect.Constructor<?> subTreeListCtor) throws Exception {
        if (children.size() == 1) return children.get(0);
        if (children.size() <= childrenPerNode) {
            children.sort(Comparator.comparingLong(n -> {
                try {
                    net.minecraft.world.level.biome.Climate.Parameter[] ps = (net.minecraft.world.level.biome.Climate.Parameter[]) psField.get(n);
                    long k = 0L;
                    for (int l = 0; l < dimensions; ++l) {
                        k += Math.abs((ps[l].min() + ps[l].max()) / 2L);
                    }
                    return k;
                } catch (Exception e) { throw new RuntimeException(e); }
            }));
            return subTreeListCtor.newInstance(children);
        }
        long k = Long.MAX_VALUE;
        int l = -1;
        List<Object> bestBuckets = null;
        int step = (int) Math.pow((double) childrenPerNode, Math.floor(Math.log((double) children.size() - 0.01D) / Math.log((double) childrenPerNode)));
        for (int i1 = 0; i1 < dimensions; ++i1) {
            refVanillaSortRTree(children, dimensions, i1, false, psField);
            List<Object> buckets = new ArrayList<>();
            List<Object> cur = new ArrayList<>();
            for (Object node : children) {
                cur.add(node);
                if (cur.size() >= step) {
                    buckets.add(subTreeListCtor.newInstance(cur));
                    cur = new ArrayList<>();
                }
            }
            if (!cur.isEmpty()) buckets.add(subTreeListCtor.newInstance(cur));
            long j1 = 0L;
            for (Object st : buckets) {
                net.minecraft.world.level.biome.Climate.Parameter[] ps = (net.minecraft.world.level.biome.Climate.Parameter[]) psField.get(st);
                for (var p : ps) j1 += Math.abs(p.max() - p.min());
            }
            if (k > j1) {
                k = j1;
                l = i1;
                bestBuckets = buckets;
            }
        }
        refVanillaSortRTree(bestBuckets, dimensions, l, true, psField);
        List<Object> built = new ArrayList<>(bestBuckets.size());
        for (Object st : bestBuckets) {
            Object[] arr = (Object[]) childrenField.get(st);
            built.add(refVanillaBuildRTree(dimensions, new ArrayList<>(Arrays.asList(arr)), childrenPerNode, psField, childrenField, subTreeListCtor));
        }
        return subTreeListCtor.newInstance(built);
    }

    private static void refVanillaSortRTree(List<Object> children, int dimensions, int dimension, boolean absolute, Field psField) {
        children.sort((a, b) -> {
            try {
                net.minecraft.world.level.biome.Climate.Parameter[] pa = (net.minecraft.world.level.biome.Climate.Parameter[]) psField.get(a);
                net.minecraft.world.level.biome.Climate.Parameter[] pb = (net.minecraft.world.level.biome.Climate.Parameter[]) psField.get(b);
                for (int k = 0; k < dimensions; ++k) {
                    int d = dimension + k;
                    if (d >= dimensions) d -= dimensions;
                    long va = (pa[d].min() + pa[d].max()) / 2L;
                    long vb = (pb[d].min() + pb[d].max()) / 2L;
                    if (absolute) { va = Math.abs(va); vb = Math.abs(vb); }
                    int cmp = Long.compare(va, vb);
                    if (cmp != 0) return cmp;
                }
                return 0;
            } catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    // 13. Wave 7: Lazy Commodore Reroute Snapshot, Concurrency & Bytecode Equivalence
    private int verifyWave7LazyCommodore() throws Exception {
        // 13a. No-arg Commodore returns empty mutable list and leaves rerouteState null
        org.bukkit.craftbukkit.util.Commodore emptyC = new org.bukkit.craftbukkit.util.Commodore();
        check(emptyC.getReroutes().isEmpty(), "No-arg Commodore.getReroutes() must be empty");

        // 13b. Null checks throw immediately
        boolean threwNullEager = false;
        try { emptyC.updateReroute(null); } catch (NullPointerException expected) { threwNullEager = true; }
        check(threwNullEager, "updateReroute(null) must throw NPE immediately");
        boolean threwNullLazy = false;
        try { emptyC.updateRerouteLazy(null); } catch (NullPointerException expected) { threwNullLazy = true; }
        check(threwNullLazy, "updateRerouteLazy(null) must throw NPE immediately");

        // 13c. Snapshot isolation: mutating caller Set after updateRerouteLazy MUST NOT affect lazy build
        Field stateField = org.bukkit.craftbukkit.util.Commodore.class.getDeclaredField("rerouteState");
        stateField.setAccessible(true);
        java.util.HashSet<String> mutableCompat = new java.util.HashSet<>();
        mutableCompat.add("allow-old-keys-in-registry");
        mutableCompat.add("enum-compatibility-mode");
        org.bukkit.craftbukkit.util.Commodore lazyC = new org.bukkit.craftbukkit.util.Commodore();
        lazyC.updateRerouteLazy(mutableCompat);
        check(stateField.get(lazyC) == null, "updateRerouteLazy must defer building rerouteState until first use");
        // Mutate caller set BEFORE first convert()!
        mutableCompat.clear();

        org.bukkit.craftbukkit.util.Commodore eagerC = new org.bukkit.craftbukkit.util.Commodore(
                Set.of("allow-old-keys-in-registry", "enum-compatibility-mode")::contains);

        // Build a synthetic class with MULTIPLE gated calls (two Registry.get(NamespacedKey) calls in separate methods
        // so any mid-conversion snapshot tear between methods produces mixed/corrupt bytecode)
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, "test/DummyPlugin", null, "java/lang/Object", null);
        for (String methodName : new String[]{"call1", "call2"}) {
            org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_STATIC,
                    methodName, "(Lorg/bukkit/Registry;Lorg/bukkit/NamespacedKey;)Lorg/bukkit/Keyed;", null, null);
            mv.visitCode();
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 1);
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEINTERFACE, "org/bukkit/Registry", "get",
                    "(Lorg/bukkit/NamespacedKey;)Lorg/bukkit/Keyed;", true);
            mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
            mv.visitMaxs(2, 2);
            mv.visitEnd();
        }
        cw.visitEnd();
        byte[] dummyBytes = cw.toByteArray();

        Set<String> compatSnap = Set.of("allow-old-keys-in-registry", "enum-compatibility-mode");
        org.bukkit.craftbukkit.util.ApiVersion[] versions = {
            org.bukkit.craftbukkit.util.ApiVersion.NONE,
            org.bukkit.craftbukkit.util.ApiVersion.getOrCreateVersion("1.20.6"),
            org.bukkit.craftbukkit.util.ApiVersion.CURRENT
        };
        for (org.bukkit.craftbukkit.util.ApiVersion ver : versions) {
            byte[] expected = eagerC.convert(dummyBytes, "Dummy", ver, compatSnap);
            byte[] actual = lazyC.convert(dummyBytes, "Dummy", ver, compatSnap);
            check(Arrays.equals(expected, actual), "Lazy Commodore bytecode diverged from eager for version " + ver);
        }
        check(stateField.get(lazyC) != null, "rerouteState must be populated after first convert()");
        check(lazyC.getReroutes().size() == 2, "Expected 2 reroutes after materialization");

        // 13d. Concurrent first conversion + reload race
        org.bukkit.craftbukkit.util.Commodore raceC = new org.bukkit.craftbukkit.util.Commodore();
        raceC.updateRerouteLazy(compatSnap);
        byte[] refBytes = eagerC.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatSnap);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<byte[]>> futs = new ArrayList<>();
            for (int t = 0; t < 8; ++t) {
                futs.add(pool.submit(() -> {
                    start.await();
                    return raceC.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatSnap);
                }));
            }
            start.countDown();
            for (Future<byte[]> f : futs) {
                check(Arrays.equals(refBytes, f.get(15, TimeUnit.SECONDS)), "Concurrent lazy Commodore conversion mismatch");
            }
            // Concurrent reload + convert + getReroutes race alternating two DISTINCT compatibility snapshots
            Set<String> compatOff = Set.of();
            org.bukkit.craftbukkit.util.Commodore eagerOff = new org.bukkit.craftbukkit.util.Commodore(compatOff::contains);
            byte[] refBytesOff = eagerOff.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatOff);
            check(!Arrays.equals(refBytes, refBytesOff),
                    "Synthetic Registry.get test fixture must produce distinct bytecode with/without allow-old-keys-in-registry");
            CountDownLatch start2 = new CountDownLatch(1);
            List<Future<?>> raceFuts = new ArrayList<>();
            for (int t = 0; t < 3; ++t) {
                final int tid = t;
                raceFuts.add(pool.submit(() -> {
                    start2.await();
                    for (int k = 0; k < 10; ++k) {
                        raceC.updateRerouteLazy(((tid + k) & 1) == 0 ? compatSnap : compatOff);
                    }
                    return null;
                }));
                raceFuts.add(pool.submit(() -> {
                    start2.await();
                    for (int k = 0; k < 15; ++k) {
                        byte[] out = raceC.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatSnap);
                        check(Arrays.equals(refBytes, out) || Arrays.equals(refBytesOff, out),
                                "Reload-race Commodore conversion produced mixed/corrupt bytecode");
                        List<?> inspected = raceC.getReroutes();
                        check(inspected.size() == 2, "getReroutes() during reload race must always return materialized size 2, got " + inspected.size());
                    }
                    return null;
                }));
            }
            start2.countDown();
            for (Future<?> f : raceFuts) {
                f.get(30, TimeUnit.SECONDS);
            }
            // Deterministic post-reload assertions proving EVERY reload actually updates converted bytecode
            raceC.updateRerouteLazy(compatOff);
            check(Arrays.equals(refBytesOff, raceC.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatOff)),
                    "Deterministic reload to compatOff did not take effect");
            raceC.updateRerouteLazy(compatSnap);
            check(Arrays.equals(refBytes, raceC.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatSnap)),
                    "Deterministic reload to compatSnap did not take effect");
            raceC.updateRerouteLazy(compatOff);
            check(Arrays.equals(refBytesOff, raceC.convert(dummyBytes, "Dummy", org.bukkit.craftbukkit.util.ApiVersion.NONE, compatOff)),
                    "Second deterministic reload to compatOff did not take effect");
        } finally {
            pool.shutdownNow();
        }

        // 13e. Forced RerouteInitializationException propagation through CraftMagicNumbers.processClass
        java.lang.reflect.Constructor<org.bukkit.craftbukkit.util.CraftMagicNumbers> cmnCtor =
                org.bukkit.craftbukkit.util.CraftMagicNumbers.class.getDeclaredConstructor();
        cmnCtor.setAccessible(true);
        org.bukkit.craftbukkit.util.CraftMagicNumbers isolatedMagic = cmnCtor.newInstance();
        org.bukkit.craftbukkit.util.Commodore failingCommodore = isolatedMagic.getCommodore();
        failingCommodore.updateRerouteLazy(compatSnap);
        Field pendingPredField = org.bukkit.craftbukkit.util.Commodore.class.getDeclaredField("pendingCompatibilityPresent");
        pendingPredField.setAccessible(true);
        IllegalStateException boom = new IllegalStateException("forced-reroute-init-failure");
        pendingPredField.set(failingCommodore, (java.util.function.Predicate<String>) s -> { throw boom; });
        org.bukkit.plugin.PluginDescriptionFile pdf = new org.bukkit.plugin.PluginDescriptionFile("FailTest", "1.0", "test.Main");
        boolean propagated = false;
        try {
            isolatedMagic.processClass(pdf, "test/DummyPlugin.class", dummyBytes);
        } catch (org.bukkit.craftbukkit.util.Commodore.RerouteInitializationException expected) {
            propagated = (expected.getCause() == boom);
        }
        check(propagated, "CraftMagicNumbers.processClass must rethrow Commodore.RerouteInitializationException without swallowing it");
        return 16;
    }

    private static Object parseGrammarForCommands(Object grammar, String input) throws Exception {
        com.mojang.brigadier.StringReader reader = new com.mojang.brigadier.StringReader(input);
        try {
            Method m = null;
            for (Method cand : grammar.getClass().getMethods()) {
                if ("parseForCommands".equals(cand.getName()) && cand.getParameterCount() == 1) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                throw new NoSuchMethodException("parseForCommands(1) not found on " + grammar.getClass());
            }
            Class<?> paramType = m.getParameterTypes()[0];
            Object arg;
            if (paramType.isAssignableFrom(com.mojang.brigadier.StringReader.class)) {
                arg = reader;
            } else {
                Method simple = paramType.getMethod("simple", com.mojang.brigadier.StringReader.class);
                arg = simple.invoke(null, reader);
            }
            return m.invoke(grammar, arg);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw ite;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<com.mojang.brigadier.suggestion.Suggestion> parseGrammarForSuggestions(MinecraftServer server, Object grammar, String partial) throws Exception {
        com.mojang.brigadier.suggestion.SuggestionsBuilder builder =
                new com.mojang.brigadier.suggestion.SuggestionsBuilder(partial, 0);
        try {
            Method m = null;
            for (Method cand : grammar.getClass().getMethods()) {
                if ("parseForSuggestions".equals(cand.getName())) {
                    m = cand;
                    break;
                }
            }
            if (m == null) {
                throw new NoSuchMethodException("parseForSuggestions not found on " + grammar.getClass());
            }
            java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> fut;
            if (m.getParameterCount() == 1) {
                fut = (java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions>) m.invoke(grammar, builder);
            } else {
                Class<?> factoryClass = m.getParameterTypes()[1];
                Class<?> stateClass = Class.forName("net.minecraft.util.parsing.packrat.commands.CommandParserState");
                Method simpleReader = stateClass.getMethod("simple", com.mojang.brigadier.StringReader.class);
                Method simpleStr = stateClass.getMethod("simple", String.class);
                Object factory = java.lang.reflect.Proxy.newProxyInstance(
                        factoryClass.getClassLoader(),
                        new Class<?>[]{factoryClass},
                        (proxy, method, args) -> {
                            if ("create".equals(method.getName()) && args != null && args.length == 2) {
                                return (args[1] instanceof com.mojang.brigadier.StringReader)
                                        ? simpleReader.invoke(null, args[1])
                                        : simpleStr.invoke(null, args[1]);
                            }
                            return null;
                        });
                Class<?> parseCtxClass = Class.forName("net.minecraft.commands.ParseContext");
                Object parseCtx = parseCtxClass.getMethod("of", net.minecraft.commands.CommandSourceStack.class)
                        .invoke(null, server.createCommandSourceStack());
                var cmdCtx = new com.mojang.brigadier.context.CommandContext<>(
                        parseCtx, partial, Map.of(), null, null, List.of(),
                        com.mojang.brigadier.context.StringRange.at(0), null, null, false);
                fut = (java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions>)
                        m.invoke(grammar, cmdCtx, factory, builder);
            }
            return fut.get(5, TimeUnit.SECONDS).getList();
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw ite;
        }
    }

    // 14. Wave 7: Shared SNBT Top Rule Immutability, Fresh Empty Containers & Concurrency
    private int verifyWave7SnbtSharedRule(MinecraftServer server) throws Exception {
        var gLoot = net.minecraft.commands.arguments.ResourceOrIdArgument.createGrammar(
                Registries.LOOT_TABLE, net.minecraft.nbt.NbtOps.INSTANCE);
        var gPred = net.minecraft.commands.arguments.ResourceOrIdArgument.createGrammar(
                Registries.PREDICATE, net.minecraft.nbt.NbtOps.INSTANCE);
        var gJava = net.minecraft.commands.arguments.ResourceOrIdArgument.createGrammar(
                Registries.LOOT_TABLE, com.mojang.serialization.JavaOps.INSTANCE);
        var freshNbt = net.minecraft.nbt.SnbtGrammar.createParser(net.minecraft.nbt.NbtOps.INSTANCE);

        // Parse empty containers, mutate them aggressively, then re-parse across BOTH registries!
        var r1 = parseGrammarForCommands(gLoot, "{}");
        net.minecraft.nbt.CompoundTag emptyMap1 = (net.minecraft.nbt.CompoundTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) r1).value();
        check(emptyMap1.isEmpty(), "First {} must be empty");
        emptyMap1.putInt("poison", 999);

        var r2 = parseGrammarForCommands(gPred, "{}");
        net.minecraft.nbt.CompoundTag emptyMap2 = (net.minecraft.nbt.CompoundTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) r2).value();
        check(emptyMap2 != emptyMap1 && emptyMap2.isEmpty(), "Second {} across registries must be a fresh empty CompoundTag");

        var l1 = parseGrammarForCommands(gLoot, "[]");
        net.minecraft.nbt.ListTag emptyList1 = (net.minecraft.nbt.ListTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) l1).value();
        check(emptyList1.isEmpty(), "First [] must be empty");
        emptyList1.add(net.minecraft.nbt.IntTag.valueOf(42));

        var l2 = parseGrammarForCommands(gPred, "[]");
        net.minecraft.nbt.ListTag emptyList2 = (net.minecraft.nbt.ListTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) l2).value();
        check(emptyList2 != emptyList1 && emptyList2.isEmpty(), "Second [] across registries must be a fresh empty ListTag");

        // Nested empty containers
        var n1 = parseGrammarForCommands(gLoot, "{a:{},b:[{},[]]}");
        net.minecraft.nbt.CompoundTag nested1 = (net.minecraft.nbt.CompoundTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) n1).value();
        ((net.minecraft.nbt.CompoundTag) nested1.get("a")).putString("k", "mut");
        net.minecraft.nbt.ListTag bList1 = (net.minecraft.nbt.ListTag) nested1.get("b");
        ((net.minecraft.nbt.CompoundTag) bList1.get(0)).putInt("x", 1);
        ((net.minecraft.nbt.ListTag) bList1.get(1)).add(net.minecraft.nbt.IntTag.valueOf(7));

        var n2 = parseGrammarForCommands(gPred, "{a:{},b:[{},[]]}");
        net.minecraft.nbt.CompoundTag nested2 = (net.minecraft.nbt.CompoundTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) n2).value();
        check(((net.minecraft.nbt.CompoundTag) nested2.get("a")).isEmpty(), "Nested {} must not be poisoned");
        net.minecraft.nbt.ListTag bList2 = (net.minecraft.nbt.ListTag) nested2.get("b");
        check(((net.minecraft.nbt.CompoundTag) bList2.get(0)).isEmpty(), "Nested [{}] must not be poisoned");
        check(((net.minecraft.nbt.ListTag) bList2.get(1)).isEmpty(), "Nested [[]] must not be poisoned");

        // Non-NBT ops grammar still works and produces the expected JavaOps map/value
        var jRes = parseGrammarForCommands(gJava, "{k:123}");
        check(jRes instanceof net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>,
                "Non-NBT JavaOps grammar must still parse inline SNBT");
        Object jVal = ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) jRes).value();
        check(jVal instanceof Map<?, ?> jMap && Integer.valueOf(123).equals(jMap.get("k")),
                "Non-NBT JavaOps parsed value mismatch: " + jVal);

        // ReferenceResult parsing parity (ResourceLocation / Identifier branch)
        var refRes = parseGrammarForCommands(gLoot, "minecraft:blocks/stone");
        check(refRes instanceof net.minecraft.commands.arguments.ResourceOrIdArgument.ReferenceResult<?, ?>,
                "ResourceOrIdArgument grammar must parse resource reference: " + refRes);
        var refKey = ((net.minecraft.commands.arguments.ResourceOrIdArgument.ReferenceResult<?, ?>) refRes).key();
        check(refKey.equals(net.minecraft.resources.ResourceKey.create(Registries.LOOT_TABLE, Identifier.parse("minecraft:blocks/stone"))),
                "ReferenceResult ResourceKey mismatch: " + refKey);

        // Error cursor, message & syntax parity vs fresh SnbtGrammar.createParser + float/double suffixes + [B;] empty byte array
        var fRes = parseGrammarForCommands(gLoot, "{f:1.5f,d:1.5d,def:1.5,ba:[B;]}");
        net.minecraft.nbt.CompoundTag fTag = (net.minecraft.nbt.CompoundTag)
                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) fRes).value();
        check(fTag.get("f") instanceof net.minecraft.nbt.FloatTag && ((net.minecraft.nbt.FloatTag) fTag.get("f")).floatValue() == 1.5F,
                "SNBT float suffix 1.5f mismatch: " + fTag.get("f"));
        check(fTag.get("d") instanceof net.minecraft.nbt.DoubleTag && ((net.minecraft.nbt.DoubleTag) fTag.get("d")).doubleValue() == 1.5D,
                "SNBT double suffix 1.5d mismatch: " + fTag.get("d"));
        check(fTag.get("def") instanceof net.minecraft.nbt.DoubleTag && ((net.minecraft.nbt.DoubleTag) fTag.get("def")).doubleValue() == 1.5D,
                "SNBT unsuffixed float 1.5 mismatch: " + fTag.get("def"));
        check(fTag.get("ba") instanceof net.minecraft.nbt.ByteArrayTag && ((net.minecraft.nbt.ByteArrayTag) fTag.get("ba")).getAsByteArray().length == 0,
                "SNBT empty [B;] byte array mismatch: " + fTag.get("ba"));

        // Invalid float-with-byte suffix {f:1.5b} + malformed container {a:[1,2,} cursor & message parity
        for (String badSnbt : new String[]{"{f:1.5b}", "{a:[1,2,}"}) {
            int expectedCursor = -1;
            String expectedMsg = null;
            try { parseGrammarForCommands(freshNbt, badSnbt); }
            catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                expectedCursor = e.getCursor();
                expectedMsg = e.getMessage();
            }
            int actualCursor = -2;
            String actualMsg = null;
            try { parseGrammarForCommands(gLoot, badSnbt); }
            catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                actualCursor = e.getCursor();
                actualMsg = e.getMessage();
            }
            check(expectedCursor >= 0 && actualCursor == expectedCursor,
                    "SNBT syntax error cursor diverged for '" + badSnbt + "': " + actualCursor + " vs " + expectedCursor);
            check(expectedMsg != null && expectedMsg.equals(actualMsg),
                    "SNBT syntax error message diverged for '" + badSnbt + "': " + actualMsg + " vs " + expectedMsg);
        }

        // Tab-suggestion parity between shared-rule grammar (NbtOps) and unshared Vanilla createGrammar (JavaOps)
        for (String partial : new String[]{"{a:", "[B;", "tr", "{a:tr", "{a:[1,"}) {
            var expectedSugg = parseGrammarForSuggestions(server, gJava, partial);
            var actualSugg = parseGrammarForSuggestions(server, gLoot, partial);
            check(expectedSugg.equals(actualSugg),
                    "SNBT parseForSuggestions diverged for '" + partial + "': " + actualSugg + " vs " + expectedSugg);
        }

        // Concurrent parsing + mutation across 8 threads
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futs = new ArrayList<>();
            for (int t = 0; t < 8; ++t) {
                final int tid = t;
                futs.add(pool.submit(() -> {
                    var g = (tid % 2 == 0) ? gLoot : gPred;
                    for (int i = 0; i < 40; ++i) {
                        var res = parseGrammarForCommands(g, "{a:{},b:[]}");
                        net.minecraft.nbt.CompoundTag tag = (net.minecraft.nbt.CompoundTag)
                                ((net.minecraft.commands.arguments.ResourceOrIdArgument.InlineResult<?, ?>) res).value();
                        net.minecraft.nbt.CompoundTag a = (net.minecraft.nbt.CompoundTag) tag.get("a");
                        net.minecraft.nbt.ListTag b = (net.minecraft.nbt.ListTag) tag.get("b");
                        check(a.isEmpty() && b.isEmpty(), "Concurrent SNBT parse saw mutated empty container");
                        a.putInt("t", tid);
                        b.add(net.minecraft.nbt.IntTag.valueOf(i));
                    }
                    return null;
                }));
            }
            for (Future<?> f : futs) {
                f.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        return 11;
    }

    // 15. Wave 7: Identifier Exhaustive 65,536-char Table & Default-Namespace Fast-Path Parity
    private int verifyWave7IdentifierParity() throws Exception {
        // Exhaustive 65,536 char validation against exact Vanilla predicates
        for (int ci = 0; ci <= 0xFFFF; ++ci) {
            char c = (char) ci;
            boolean expectedPath = (c == '_' || c == '-' || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '/' || c == '.');
            boolean expectedNs = (c == '_' || c == '-' || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.');
            boolean expectedId = ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || c == '_' || c == ':' || c == '/' || c == '.' || c == '-');
            check(Identifier.validPathChar(c) == expectedPath, "validPathChar mismatch for U+" + Integer.toHexString(ci));
            check(Identifier.isValidPath(String.valueOf(c)) == expectedPath, "isValidPath mismatch for U+" + Integer.toHexString(ci));
            check(Identifier.isValidNamespace(String.valueOf(c)) == expectedNs, "isValidNamespace mismatch for U+" + Integer.toHexString(ci));
            check(Identifier.isAllowedInIdentifier(c) == expectedId, "isAllowedInIdentifier mismatch for U+" + Integer.toHexString(ci));
        }

        // Default-namespace zero-alloc identity fast path (for ':' and custom separators)
        Identifier p1 = Identifier.parse("minecraft:stone/smooth");
        check(p1.getNamespace() == Identifier.DEFAULT_NAMESPACE && p1.getPath().equals("stone/smooth"),
                "parse(minecraft:*) must reuse DEFAULT_NAMESPACE");
        Identifier p2 = Identifier.tryParse("minecraft:stone/smooth");
        check(p2 != null && p2.getNamespace() == Identifier.DEFAULT_NAMESPACE && p2.getPath().equals("stone/smooth"),
                "tryParse(minecraft:*) must reuse DEFAULT_NAMESPACE");
        Identifier p3 = Identifier.bySeparator("minecraft|oak_planks", '|');
        check(p3.getNamespace() == Identifier.DEFAULT_NAMESPACE && p3.getPath().equals("oak_planks"),
                "bySeparator custom separator fast path mismatch");
        Identifier p4 = Identifier.tryBySeparator("minecraft|oak_planks", '|');
        check(p4 != null && p4.getNamespace() == Identifier.DEFAULT_NAMESPACE && p4.getPath().equals("oak_planks"),
                "tryBySeparator custom separator fast path mismatch");

        // Edge cases: empty components, "..", case sensitivity, invalid path/namespace order & exception text
        check(Identifier.parse("").getNamespace().equals("minecraft") && Identifier.parse("").getPath().isEmpty(), "Empty parse mismatch");
        check(Identifier.parse(":stone").getNamespace().equals("minecraft") && Identifier.parse(":stone").getPath().equals("stone"), "Leading colon mismatch");
        check(Identifier.parse("minecraft:").getNamespace() == Identifier.DEFAULT_NAMESPACE && Identifier.parse("minecraft:").getPath().isEmpty(), "Trailing colon mismatch");
        boolean rejectsDotDotNamespace = net.minecraft.SharedConstants.getProtocolVersion() >= 775;
        if (rejectsDotDotNamespace) {
            check(!Identifier.isValidNamespace(".."), "'..' must be rejected as namespace");
            check(Identifier.tryParse("..:stone") == null, "tryParse('..:stone') must be null");
        } else {
            check(Identifier.isValidNamespace(".."), "1.21.11 Vanilla allows '..' as namespace");
            check(Identifier.tryParse("..:stone") != null, "1.21.11 Vanilla allows tryParse('..:stone')");
        }
        check(Identifier.isValidPath(".."), "'..' must be allowed as path");
        check(Identifier.tryParse("minecraft:..") != null, "tryParse('minecraft:..') must succeed");
        check(Identifier.tryParse("Minecraft:stone") == null, "Case-sensitive namespace must reject 'Minecraft'");
        check(Identifier.tryParse("minecraft:BAD") == null, "Invalid path with default namespace must return null");

        // Exact full IdentifierException text parity (namespace-first & path)
        String errMsg = null;
        try { Identifier.parse("BAD:ALSO_BAD"); }
        catch (net.minecraft.IdentifierException ex) { errMsg = ex.getMessage(); }
        String expectedNsErr = rejectsDotDotNamespace
                ? "Non [a-z0-9_.-] character in namespace of identifier: BAD:ALSO_BAD"
                : "Non [a-z0-9_.-] character in namespace of location: BAD:ALSO_BAD";
        check(expectedNsErr.equals(errMsg),
                "Namespace-first exception text mismatch: " + errMsg);
        String pathErrMsg = null;
        try { Identifier.parse("minecraft:BAD"); }
        catch (net.minecraft.IdentifierException ex) { pathErrMsg = ex.getMessage(); }
        check("Non [a-z0-9/._-] character in path of location: minecraft:BAD".equals(pathErrMsg),
                "Path exception text mismatch: " + pathErrMsg);

        // Invalid-input parity for withDefaultNamespace, fromNamespaceAndPath, and tryBuild
        boolean threwDefaultBad = false;
        try { Identifier.withDefaultNamespace("BAD"); }
        catch (net.minecraft.IdentifierException ex) {
            threwDefaultBad = "Non [a-z0-9/._-] character in path of location: minecraft:BAD".equals(ex.getMessage());
        }
        check(threwDefaultBad, "withDefaultNamespace('BAD') must throw expected IdentifierException");
        boolean threwNsBad = false;
        try { Identifier.fromNamespaceAndPath("BAD", "ok"); }
        catch (net.minecraft.IdentifierException ex) {
            threwNsBad = (rejectsDotDotNamespace
                    ? "Non [a-z0-9_.-] character in namespace of identifier: BAD:ok"
                    : "Non [a-z0-9_.-] character in namespace of location: BAD:ok").equals(ex.getMessage());
        }
        check(threwNsBad, "fromNamespaceAndPath('BAD', 'ok') must throw expected IdentifierException");
        boolean threwPathBad = false;
        try { Identifier.fromNamespaceAndPath("ok", "BAD"); }
        catch (net.minecraft.IdentifierException ex) {
            threwPathBad = "Non [a-z0-9/._-] character in path of location: ok:BAD".equals(ex.getMessage());
        }
        check(threwPathBad, "fromNamespaceAndPath('ok', 'BAD') must throw expected IdentifierException");
        check(Identifier.tryBuild("BAD", "ok") == null && Identifier.tryBuild("ok", "BAD") == null,
                "tryBuild must return null on invalid namespace or path");

        // StringReader cursor restoration on invalid read
        com.mojang.brigadier.StringReader sr = new com.mojang.brigadier.StringReader(
                rejectsDotDotNamespace ? "..:stone rest" : "a:b:c rest");
        boolean readFailed = false;
        try { Identifier.read(sr); }
        catch (com.mojang.brigadier.exceptions.CommandSyntaxException expected) { readFailed = true; }
        check(readFailed && sr.getCursor() == 0, "Identifier.read must restore cursor on invalid input, cursor=" + sr.getCursor());

        return 65536 + 19;
    }

    // 16. Wave 18: Linux Worker Nice (+10) & Bounded Post-Tick Delayed-Task Overrun
    private int verifyWave18WorkerNiceAndTickBudget() throws Exception {
        int checks = 0;

        // 16a. PillowMemoryGovernor.computeWorkerNiceTarget parsing & bounds
        Method niceTarget = net.minecraft.util.PillowMemoryGovernor.class.getDeclaredMethod("computeWorkerNiceTarget", String.class);
        niceTarget.setAccessible(true);
        check(((Integer) niceTarget.invoke(null, new Object[]{null})) == 10, "null workerNice must default to 10");
        check(((Integer) niceTarget.invoke(null, "")) == 10, "empty workerNice must default to 10");
        check(((Integer) niceTarget.invoke(null, "   ")) == 10, "blank workerNice must default to 10");
        check(((Integer) niceTarget.invoke(null, "false")) == 0, "false workerNice must disable (0)");
        check(((Integer) niceTarget.invoke(null, "FALSE")) == 0, "FALSE workerNice must disable (0)");
        check(((Integer) niceTarget.invoke(null, "off")) == 0, "off workerNice must disable (0)");
        check(((Integer) niceTarget.invoke(null, "0")) == 0, "0 workerNice must disable (0)");
        check(((Integer) niceTarget.invoke(null, "-5")) == 0, "negative workerNice must disable (0)");
        check(((Integer) niceTarget.invoke(null, "5")) == 5, "workerNice=5 mismatch");
        check(((Integer) niceTarget.invoke(null, " 12 ")) == 12, "trimmed workerNice=12 mismatch");
        check(((Integer) niceTarget.invoke(null, "19")) == 19, "workerNice=19 mismatch");
        check(((Integer) niceTarget.invoke(null, "99")) == 19, "workerNice=99 must clamp to 19");
        check(((Integer) niceTarget.invoke(null, "notanumber")) == 10, "invalid workerNice must fallback to 10");
        checks += 13;

        // 16b. PillowMemoryGovernor.parseLinuxProcStatNice (-1 disambiguation parser)
        Method parseStat = net.minecraft.util.PillowMemoryGovernor.class.getDeclaredMethod("parseLinuxProcStatNice", String.class);
        parseStat.setAccessible(true);
        check(((Integer) parseStat.invoke(null,
                "1234 (Server thread) R 1 1 1 0 -1 4194304 91 0 0 0 0 0 0 0 20 0 1 0")) == 0,
                "parseLinuxProcStatNice nice=0 mismatch");
        check(((Integer) parseStat.invoke(null,
                "1235 (Worker-Main-1) S 1 1 1 0 -1 4194304 91 0 0 0 0 0 0 0 30 10 1 0")) == 10,
                "parseLinuxProcStatNice nice=10 mismatch");
        check(((Integer) parseStat.invoke(null,
                "1236 (weird (name) with ) parens) R 1 1 1 0 -1 0 0 0 0 0 0 0 0 0 19 -1 1 0")) == -1,
                "parseLinuxProcStatNice nice=-1 with nested parens mismatch");
        check(((Integer) parseStat.invoke(null, new Object[]{null})) == Integer.MIN_VALUE,
                "parseLinuxProcStatNice null must return MIN_VALUE");
        check(((Integer) parseStat.invoke(null, "1234 no_parens R 1 2 3")) == Integer.MIN_VALUE,
                "parseLinuxProcStatNice missing parens must return MIN_VALUE");
        check(((Integer) parseStat.invoke(null, "1234 (short) R 1 2 3")) == Integer.MIN_VALUE,
                "parseLinuxProcStatNice truncated line must return MIN_VALUE");
        check(((Integer) parseStat.invoke(null,
                "1234 (bad) R 1 1 1 0 -1 0 0 0 0 0 0 0 0 0 20 NaN 1 0")) == Integer.MIN_VALUE,
                "parseLinuxProcStatNice non-integer nice must return MIN_VALUE");
        checks += 7;

        // 16c. MinecraftServer.computeDelayedTasksMaxNextTickTimeNanos exact deadline calculation
        Method deadlineFn = MinecraftServer.class.getDeclaredMethod(
                "computeDelayedTasksMaxNextTickTimeNanos", long.class, long.class, long.class, int.class, boolean.class);
        deadlineFn.setAccessible(true);
        long t0 = 1_000_000_000L;
        long nextTick = t0 + 50_000_000L;
        long interval = 50_000_000L;
        // Healthy tick at 20ms elapsed with players: preserves full 30ms spare time up to nextTick (no overrun past 50ms)
        check(((Long) deadlineFn.invoke(null, t0 + 20_000_000L, nextTick, interval, 1, false)) == nextTick,
                "20ms elapsed with players must stop at nextTick (30ms spare)");
        // Near-deadline tick at 48ms elapsed with players: bounded to +5ms overrun (53ms, not Vanilla's 98ms)
        check(((Long) deadlineFn.invoke(null, t0 + 48_000_000L, nextTick, interval, 1, false)) == t0 + 53_000_000L,
                "48ms elapsed with players must bound overrun to +5ms (53ms)");
        // Overloaded tick at 60ms elapsed with players: bounded to +5ms overrun (65ms, not Vanilla's 110ms)
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, interval, 25, false)) == t0 + 65_000_000L,
                "60ms elapsed with players must bound overrun to +5ms (65ms)");
        // Empty server (headless pregen / idle) at 20ms and 60ms: preserves exact Vanilla now + 50ms
        check(((Long) deadlineFn.invoke(null, t0 + 20_000_000L, nextTick, interval, 0, false)) == t0 + 70_000_000L,
                "20ms elapsed with 0 players must preserve Vanilla now + 50ms");
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, interval, 0, false)) == t0 + 110_000_000L,
                "60ms elapsed with 0 players must preserve Vanilla now + 50ms");
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, interval, -1, false)) == t0 + 110_000_000L,
                "negative players must preserve Vanilla now + 50ms");
        // Sprinting: preserves full interval (or 0 when interval==0)
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, interval, 1, true)) == t0 + 110_000_000L,
                "sprinting must preserve full interval");
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, 0L, 1, true)) == t0 + 60_000_000L,
                "sprinting with 0 interval must return max(now, nextTick)");
        // Sub-5ms interval and negative interval
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, 2_000_000L, 1, false)) == t0 + 62_000_000L,
                "sub-5ms interval must not inflate budget");
        check(((Long) deadlineFn.invoke(null, t0 + 60_000_000L, nextTick, -100L, 1, false)) == t0 + 60_000_000L,
                "negative interval with players must clamp interval to 0");
        check(((Long) deadlineFn.invoke(null, t0 + 20_000_000L, nextTick, -100L, 0, false)) == nextTick,
                "negative interval before deadline must return nextTick");
        checks += 11;

        // 16d. Live worker thread names, Java priority, and Linux per-thread OS nice verification
        Field lightThreadsField = net.minecraft.util.Util.class.getDeclaredField("LIGHT_THREADS");
        lightThreadsField.setAccessible(true);
        int lightThreads = lightThreadsField.getInt(null);

        Object[] bgInfo = java.util.concurrent.CompletableFuture.supplyAsync(() -> new Object[]{
                Thread.currentThread().getName(),
                Thread.currentThread().getPriority(),
                net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice()
        }, net.minecraft.util.Util.backgroundExecutor()).get(10, TimeUnit.SECONDS);
        check(((String) bgInfo[0]).startsWith("Worker-Main-"),
                "Unexpected background worker thread name: " + bgInfo[0]);
        check(((Integer) bgInfo[1]) == Thread.NORM_PRIORITY - 1,
                "Worker-Main thread must have priority NORM_PRIORITY - 1, got " + bgInfo[1]);
        checks += 2;

        Object[] lightInfo = java.util.concurrent.CompletableFuture.supplyAsync(() -> new Object[]{
                Thread.currentThread().getName(),
                Thread.currentThread().getPriority(),
                net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice()
        }, net.minecraft.util.Util.lightExecutor(net.minecraft.util.Util.backgroundExecutor())).get(10, TimeUnit.SECONDS);
        String expectedLightPrefix = lightThreads > 0 ? "Light-" : "Worker-Main-";
        check(((String) lightInfo[0]).startsWith(expectedLightPrefix),
                "Unexpected light worker thread name (LIGHT_THREADS=" + lightThreads + "): " + lightInfo[0]);
        check(((Integer) lightInfo[1]) == Thread.NORM_PRIORITY - 1,
                "Light worker thread must have priority NORM_PRIORITY - 1, got " + lightInfo[1]);
        checks += 2;

        Object[] blockLightInfo = java.util.concurrent.CompletableFuture.supplyAsync(() -> new Object[]{
                Thread.currentThread().getName(),
                Thread.currentThread().getPriority(),
                net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice()
        }, net.minecraft.util.Util.blockLightExecutor()).get(10, TimeUnit.SECONDS);
        String expectedBlockLightPrefix = lightThreads > 0 ? "BlockLight-" : "Worker-Main-";
        check(((String) blockLightInfo[0]).startsWith(expectedBlockLightPrefix),
                "Unexpected block-light worker thread name (LIGHT_THREADS=" + lightThreads + "): " + blockLightInfo[0]);
        check(((Integer) blockLightInfo[1]) == Thread.NORM_PRIORITY - 1,
                "BlockLight worker thread must have priority NORM_PRIORITY - 1, got " + blockLightInfo[1]);
        checks += 2;

        String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (osName.contains("linux")) {
            int javaFeature = Runtime.version().feature();
            int configuredTarget = (Integer) niceTarget.invoke(null, System.getProperty("pillowmc.workerNice"));
            if (javaFeature < 22) {
                // Java 21 runtime: FFM native priority handles are intentionally skipped
                check(net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice() == Integer.MIN_VALUE,
                        "Java < 22 must return Integer.MIN_VALUE from getCurrentThreadOsNice");
                check(!net.minecraft.util.PillowMemoryGovernor.lowerCurrentThreadOsPriority(),
                        "Java < 22 must return false from lowerCurrentThreadOsPriority");
                checks += 2;
            } else {
                int serverNiceBefore = net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice();
                boolean nativeAccessDenied = java.lang.management.ManagementFactory.getRuntimeMXBean()
                        .getInputArguments().stream()
                        .anyMatch(a -> "--illegal-native-access=deny".equals(a));
                if (nativeAccessDenied && serverNiceBefore == Integer.MIN_VALUE) {
                    check(!net.minecraft.util.PillowMemoryGovernor.lowerCurrentThreadOsPriority(),
                            "Denied native access must fail gracefully without throwing");
                    checks += 1;
                } else {
                    check(serverNiceBefore != Integer.MIN_VALUE,
                            "Linux Java 22+ host must resolve getpriority via Panama FFM");
                    checks += 1;
                    if (configuredTarget > 0) {
                        int expectedWorkerFloor = Math.max(serverNiceBefore, configuredTarget);
                        check(((Integer) bgInfo[2]) >= expectedWorkerFloor,
                                "Worker-Main Linux nice must be >= " + expectedWorkerFloor + ", got " + bgInfo[2]);
                        check(((Integer) lightInfo[2]) >= expectedWorkerFloor,
                                "Light worker Linux nice must be >= " + expectedWorkerFloor + ", got " + lightInfo[2]);
                        check(((Integer) blockLightInfo[2]) >= expectedWorkerFloor,
                                "BlockLight worker Linux nice must be >= " + expectedWorkerFloor + ", got " + blockLightInfo[2]);
                        checks += 3;
                    }

                    // Spawn dedicated thread to verify per-thread lowering never lowers Server thread
                    int[] probeResult = new int[3]; // [before, lowered(1/0), after]
                    Thread t1 = new Thread(() -> {
                        probeResult[0] = net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice();
                        probeResult[1] = net.minecraft.util.PillowMemoryGovernor.lowerCurrentThreadOsPriority() ? 1 : 0;
                        probeResult[2] = net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice();
                    }, "wave18-nice-probe");
                    t1.start();
                    t1.join(5000);
                    check(!t1.isAlive(), "wave18-nice-probe thread did not finish");
                    check(probeResult[0] == serverNiceBefore,
                            "Fresh thread must start at server nice " + serverNiceBefore + ", got " + probeResult[0]);
                    if (configuredTarget > 0) {
                        int expectedWorkerFloor = Math.max(serverNiceBefore, configuredTarget);
                        check(probeResult[1] == 1 && probeResult[2] >= expectedWorkerFloor,
                                "lowerCurrentThreadOsPriority failed on dedicated thread: lowered=" + probeResult[1] + " after=" + probeResult[2]);
                    } else {
                        check(probeResult[1] == 0 && probeResult[2] == serverNiceBefore,
                                "Disabled workerNice must leave dedicated thread untouched: lowered=" + probeResult[1] + " after=" + probeResult[2]);
                    }
                    int serverNiceAfter = net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice();
                    check(serverNiceAfter == serverNiceBefore,
                            "Server thread nice MUST remain unchanged (" + serverNiceBefore + "), got " + serverNiceAfter);
                    checks += 4;

                    // Verify -Dpillowmc.workerNice=0 opt-out when currently enabled
                    if (configuredTarget > 0) {
                        String prevProp = System.getProperty("pillowmc.workerNice");
                        int[] optOutResult = new int[2];
                        try {
                            System.setProperty("pillowmc.workerNice", "0");
                            Thread t2 = new Thread(() -> {
                                optOutResult[0] = net.minecraft.util.PillowMemoryGovernor.lowerCurrentThreadOsPriority() ? 1 : 0;
                                optOutResult[1] = net.minecraft.util.PillowMemoryGovernor.getCurrentThreadOsNice();
                            }, "wave18-nice-optout");
                            t2.start();
                            t2.join(5000);
                            check(!t2.isAlive(), "wave18-nice-optout thread did not finish");
                        } finally {
                            if (prevProp == null) {
                                System.clearProperty("pillowmc.workerNice");
                            } else {
                                System.setProperty("pillowmc.workerNice", prevProp);
                            }
                        }
                        check(optOutResult[0] == 0 && optOutResult[1] == serverNiceBefore,
                                "workerNice=0 opt-out must return false and preserve nice " + serverNiceBefore + ", got " + optOutResult[0] + "/" + optOutResult[1]);
                        checks += 2;
                    }
                }
            }
        }

        return checks;
    }

    // 17. Wave 19: Crash-Consistent Incremental Periodic Entity & Chunk Auto-Save
    private int verifyWave19IncrementalAutoSave(ServerLevel level) throws Exception {
        int checks = 0;

        // 17a. MinecraftServer.shouldUseIncrementalAutoSave policy & DedicatedServer notification delivery
        Method shouldInc = MinecraftServer.class.getDeclaredMethod("shouldUseIncrementalAutoSave", int.class);
        shouldInc.setAccessible(true);
        check(!((Boolean) shouldInc.invoke(null, -1)), "negative players must not use incremental autosave");
        check(!((Boolean) shouldInc.invoke(null, 0)), "0 players must use synchronous autosave");
        check((Boolean) shouldInc.invoke(null, 1), "1 player must use incremental autosave");
        check((Boolean) shouldInc.invoke(null, 100), "100 players must use incremental autosave");
        boolean hasPrivateSaveAllChunks4 = false;
        for (Method m : MinecraftServer.class.getDeclaredMethods()) {
            if ("saveAllChunks".equals(m.getName()) && m.getParameterCount() == 4) {
                hasPrivateSaveAllChunks4 = true;
            }
        }
        check(!hasPrivateSaveAllChunks4, "MinecraftServer must preserve virtual 3-arg saveAllChunks dispatch for DedicatedServer notifications");
        // Verify DedicatedServer.saveAllChunks actually delivers serverSaveStarted & serverSaveCompleted during incremental autoSave(true)
        AtomicInteger saveStartedHits = new AtomicInteger(0);
        AtomicInteger saveCompletedHits = new AtomicInteger(0);
        Object notifMgr = level.getServer().notificationManager();
        Field servicesField = notifMgr.getClass().getDeclaredField("notificationServices");
        servicesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Object> notifServices = (List<Object>) servicesField.get(notifMgr);
        Class<?> notifSvcClass = Class.forName("net.minecraft.server.notifications.NotificationService");
        Object spyProxy = java.lang.reflect.Proxy.newProxyInstance(
                notifSvcClass.getClassLoader(),
                new Class<?>[]{notifSvcClass},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("equals".equals(name)) return proxy == args[0];
                    if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                    if ("toString".equals(name)) return "SpyNotificationService";
                    if ("serverSaveStarted".equals(name)) saveStartedHits.incrementAndGet();
                    else if ("serverSaveCompleted".equals(name)) saveCompletedHits.incrementAndGet();
                    return null;
                });
        Method autoSaveBool = MinecraftServer.class.getDeclaredMethod("autoSave", boolean.class);
        autoSaveBool.setAccessible(true);
        notifServices.add(spyProxy);
        try {
            autoSaveBool.invoke(level.getServer(), true);
        } finally {
            notifServices.remove(spyProxy);
        }
        check(saveStartedHits.get() == 1 && saveCompletedHits.get() == 1,
                "DedicatedServer must deliver serverSaveStarted & serverSaveCompleted during incremental autoSave: started=" + saveStartedHits.get() + " completed=" + saveCompletedHits.get());
        checks += 6;

        // 17b. Standalone PersistentEntitySectionManager tests
        AtomicInteger storedCalls = new AtomicInteger(0);
        AtomicBoolean slowStore = new AtomicBoolean(false);
        AtomicBoolean triggerReentrant = new AtomicBoolean(false);
        AtomicBoolean triggerReentrantTick = new AtomicBoolean(false);
        AtomicBoolean triggerClose = new AtomicBoolean(false);
        AtomicBoolean throwOnStore = new AtomicBoolean(false);
        AtomicInteger reentrantResult = new AtomicInteger(-99);
        AtomicInteger postCloseStores = new AtomicInteger(0);
        AtomicInteger flushCalls = new AtomicInteger(0);
        AtomicReference<Runnable> onFlushHook = new AtomicReference<>(null);
        AtomicBoolean storageClosed = new AtomicBoolean(false);
        List<Long> storedOrder = new ArrayList<>();
        List<Integer> storedEntityCounts = new ArrayList<>();
        AtomicReference<net.minecraft.world.level.entity.PersistentEntitySectionManager<net.minecraft.world.level.entity.EntityAccess>> mgrRef = new AtomicReference<>();

        net.minecraft.world.level.entity.LevelCallback<net.minecraft.world.level.entity.EntityAccess> noopCb =
                new net.minecraft.world.level.entity.LevelCallback<>() {
                    @Override public void onCreated(net.minecraft.world.level.entity.EntityAccess e) {}
                    @Override public void onDestroyed(net.minecraft.world.level.entity.EntityAccess e) {}
                    @Override public void onTickingStart(net.minecraft.world.level.entity.EntityAccess e) {}
                    @Override public void onTickingEnd(net.minecraft.world.level.entity.EntityAccess e) {}
                    @Override public void onTrackingStart(net.minecraft.world.level.entity.EntityAccess e) {}
                    @Override public void onTrackingEnd(net.minecraft.world.level.entity.EntityAccess e) {}
                    @Override public void onSectionChange(net.minecraft.world.level.entity.EntityAccess e) {}
                };

        Class<?> emClass = net.minecraft.world.level.entity.PersistentEntitySectionManager.class;
        Method drainFn = emClass.getDeclaredMethod("drainIncrementalAutoSave", long.class);
        drainFn.setAccessible(true);
        Method pendingFn = emClass.getDeclaredMethod("pendingIncrementalAutoSaveCount");
        pendingFn.setAccessible(true);
        Field loadStatusesField = emClass.getDeclaredField("chunkLoadStatuses");
        loadStatusesField.setAccessible(true);
        Field unloadField = emClass.getDeclaredField("chunksToUnload");
        unloadField.setAccessible(true);
        Field visibilityField = emClass.getDeclaredField("chunkVisibility");
        visibilityField.setAccessible(true);
        Field queueField = emClass.getDeclaredField("incrementalAutoSaveQueue");
        queueField.setAccessible(true);
        Field prioQueueField = emClass.getDeclaredField("incrementalAutoSavePriorityQueue");
        prioQueueField.setAccessible(true);
        Field pendingSetField = emClass.getDeclaredField("incrementalAutoSavePending");
        pendingSetField.setAccessible(true);
        Field savedSetField = emClass.getDeclaredField("incrementalAutoSaveSaved");
        savedSetField.setAccessible(true);
        Field retriesField = emClass.getDeclaredField("incrementalAutoSaveRetries");
        retriesField.setAccessible(true);
        Field reconcilesField = emClass.getDeclaredField("incrementalAutoSaveReconciles");
        reconcilesField.setAccessible(true);
        Field fallbackSyncField = emClass.getDeclaredField("incrementalAutoSaveFallbackSync");
        fallbackSyncField.setAccessible(true);
        Method promoteFn = emClass.getDeclaredMethod("promoteDeferredIncrementalRetries");
        promoteFn.setAccessible(true);
        Field drainingField = emClass.getDeclaredField("drainingIncrementalAutoSave");
        drainingField.setAccessible(true);

        Class<?> loadStatusEnum = Class.forName("net.minecraft.world.level.entity.PersistentEntitySectionManager$ChunkLoadStatus");
        @SuppressWarnings("unchecked")
        Object loadedStatus = Enum.valueOf((Class<? extends Enum>) loadStatusEnum, "LOADED");
        @SuppressWarnings("unchecked")
        Object pendingStatus = Enum.valueOf((Class<? extends Enum>) loadStatusEnum, "PENDING");

        net.minecraft.world.level.entity.EntityPersistentStorage<net.minecraft.world.level.entity.EntityAccess> mockStorage =
                new net.minecraft.world.level.entity.EntityPersistentStorage<>() {
                    @Override
                    public java.util.concurrent.CompletableFuture<net.minecraft.world.level.entity.ChunkEntities<net.minecraft.world.level.entity.EntityAccess>> loadEntities(net.minecraft.world.level.ChunkPos pos) {
                        return java.util.concurrent.CompletableFuture.completedFuture(
                                new net.minecraft.world.level.entity.ChunkEntities<>(pos, java.util.List.of()));
                    }
                    @Override
                    public void storeEntities(net.minecraft.world.level.entity.ChunkEntities<net.minecraft.world.level.entity.EntityAccess> data) {
                        if (storageClosed.get()) {
                            postCloseStores.incrementAndGet();
                            throw new IllegalStateException("storeEntities called after close");
                        }
                        storedCalls.incrementAndGet();
                        int cx;
                        int cz;
                        try {
                            cx = chunkCoord(data.getPos(), "x");
                            cz = chunkCoord(data.getPos(), "z");
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                        storedOrder.add(((long) cx & 0xFFFFFFFFL) | (((long) cz & 0xFFFFFFFFL) << 32));
                        storedEntityCounts.add((int) data.getEntities().count());
                        if (triggerReentrant.compareAndSet(true, false)) {
                            try {
                                reentrantResult.set((Integer) drainFn.invoke(mgrRef.get(), 4_000_000L));
                            } catch (Exception ex) {
                                throw new RuntimeException(ex);
                            }
                        }
                        if (triggerReentrantTick.compareAndSet(true, false)) {
                            mgrRef.get().tick();
                        }
                        if (triggerClose.compareAndSet(true, false)) {
                            try {
                                mgrRef.get().close(false);
                            } catch (Exception ex) {
                                throw new RuntimeException(ex);
                            }
                            return;
                        }
                        if (throwOnStore.compareAndSet(true, false)) {
                            throw new RuntimeException("simulated-entity-store-error");
                        }
                        if (slowStore.get()) {
                            long end = System.nanoTime() + 6_000_000L;
                            while (System.nanoTime() < end) {
                                Thread.onSpinWait();
                            }
                        }
                    }
                    @Override public void flush(boolean sync) {
                        flushCalls.incrementAndGet();
                        Runnable hook = onFlushHook.getAndSet(null);
                        if (hook != null) hook.run();
                    }
                    @Override public void close() { storageClosed.set(true); }
                };

        var mgr = new net.minecraft.world.level.entity.PersistentEntitySectionManager<>(
                net.minecraft.world.level.entity.EntityAccess.class, noopCb, mockStorage);
        mgrRef.set(mgr);
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.longs.Long2ObjectMap<Object> loadMap =
                (it.unimi.dsi.fastutil.longs.Long2ObjectMap<Object>) loadStatusesField.get(mgr);
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.world.level.entity.Visibility> visMap =
                (it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.world.level.entity.Visibility>) visibilityField.get(mgr);

        for (int cx = 0; cx < 8; cx++) {
            long key = Integer.toUnsignedLong(cx);
            loadMap.put(key, loadedStatus);
            visMap.put(key, net.minecraft.world.level.entity.Visibility.TICKING);
        }

        // Budget enforcement: 6ms store exceeds 4ms budget -> stops after 1 chunk, leaving 7 pending
        slowStore.set(true);
        mgr.scheduleIncrementalAutoSave();
        check(storedCalls.get() == 1, "Budgeted scheduleIncrementalAutoSave must stop after 1 slow chunk, got " + storedCalls.get());
        check(((Integer) pendingFn.invoke(mgr)) == 7, "Expected 7 remaining pending chunks, got " + pendingFn.invoke(mgr));
        checks += 2;

        // /save-off pause & Bukkit 0-arg tick() safety (CraftChunk.getEntities must never drain autosaves!)
        slowStore.set(false);
        mgr.tick(false);
        mgr.tick();
        check(storedCalls.get() == 1 && ((Integer) pendingFn.invoke(mgr)) == 7,
                "tick(false) and 0-arg tick() must never drain incremental autosaves");
        checks++;

        // Single-chunk step via drainIncrementalAutoSave(0L)
        int stepped = (Integer) drainFn.invoke(mgr, 0L);
        check(stepped == 1 && storedCalls.get() == 2 && ((Integer) pendingFn.invoke(mgr)) == 6,
                "drainIncrementalAutoSave(0L) must process exactly 1 chunk");
        checks++;

        // Reentrancy guard + deduplication
        triggerReentrant.set(true);
        slowStore.set(true);
        mgr.scheduleIncrementalAutoSave();
        check(reentrantResult.get() == 0, "Reentrant drainIncrementalAutoSave must return 0, got " + reentrantResult.get());
        check(((Integer) pendingFn.invoke(mgr)) == 7, "Overlapping schedule must deduplicate to 7 pending, got " + pendingFn.invoke(mgr));
        checks += 2;

        // Exception safety: failed store MUST preserve chunk in pending queue for retry AND reset draining flag
        slowStore.set(false);
        throwOnStore.set(true);
        boolean caught = false;
        try {
            drainFn.invoke(mgr, 0L);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            caught = ex.getCause() instanceof RuntimeException && "simulated-entity-store-error".equals(ex.getCause().getMessage());
        }
        check(caught, "Expected simulated-entity-store-error propagation");
        check(!drainingField.getBoolean(mgr), "drainingIncrementalAutoSave must reset to false after exception");
        check(((Integer) pendingFn.invoke(mgr)) == 7, "Failed store must re-queue chunk for retry (expected 7 pending), got " + pendingFn.invoke(mgr));
        checks += 3;

        // Deferred PENDING chunk next-tick retry (must NOT burn retries within a single 4ms drain; recovers once LOADED; drops after MAX_INCREMENTAL_RETRIES ticks)
        mgr.autoSave();
        check(((Integer) pendingFn.invoke(mgr)) == 0, "Synchronous autoSave() must clear pending queue");
        long deferredKey = Integer.toUnsignedLong(10);
        long stuckKey = Integer.toUnsignedLong(11);
        loadMap.put(deferredKey, pendingStatus);
        visMap.put(deferredKey, net.minecraft.world.level.entity.Visibility.TICKING);
        loadMap.put(stuckKey, pendingStatus);
        visMap.put(stuckKey, net.minecraft.world.level.entity.Visibility.TICKING);
        var q = (it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue) queueField.get(mgr);
        var pq = (it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue) prioQueueField.get(mgr);
        var pSet = (it.unimi.dsi.fastutil.longs.LongSet) pendingSetField.get(mgr);
        var retryMap = (it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap) retriesField.get(mgr);
        pSet.add(deferredKey);
        pq.enqueue(deferredKey); // test priority-preserved retry!
        pSet.add(Integer.toUnsignedLong(1));
        pq.enqueue(Integer.toUnsignedLong(1)); // priority sibling behind deferredKey MUST NOT be drained on same tick!
        pSet.add(Integer.toUnsignedLong(0));
        q.enqueue(Integer.toUnsignedLong(0)); // normal chunk MUST wait while deferredPriority is non-empty!
        int beforeDeferred = storedCalls.get();
        mgr.tick(true); // full tick(true) -> must defer deferredKey once and block BOTH priority sibling AND normal queue!
        check(((Integer) pendingFn.invoke(mgr)) == 3 && retryMap.get(deferredKey) == 1 && storedCalls.get() == beforeDeferred,
                "Deferred PENDING priority chunk must consume 1 retry and block remaining priority/normal queues in tick(true), got retries="
                        + retryMap.get(deferredKey) + " stores=" + (storedCalls.get() - beforeDeferred));
        promoteFn.invoke(mgr);
        check(!pq.isEmpty(), "Failed priority chunk must promote back to priority queue, not normal queue");
        loadMap.put(deferredKey, loadedStatus);
        int beforeRecover = storedCalls.get();
        drainFn.invoke(mgr, 4_000_000L); // now LOADED -> succeeds and unblocks priority sibling + normal chunk (3 stores total)
        check(storedCalls.get() == beforeRecover + 3 && ((Integer) pendingFn.invoke(mgr)) == 0,
                "Deferred priority chunk must save cleanly once LOADED and unblock remaining queues");
        pSet.add(stuckKey);
        pq.enqueue(stuckKey); // priority retry exhaustion must preserve stuckKey, arm fallbackSync, and hold source across stalled loads!
        pSet.add(Integer.toUnsignedLong(0));
        q.enqueue(Integer.toUnsignedLong(0));
        for (int attempt = 0; attempt < 4; attempt++) {
            promoteFn.invoke(mgr);
            drainFn.invoke(mgr, 4_000_000L);
        }
        check(fallbackSyncField.getBoolean(mgr) && ((Integer) pendingFn.invoke(mgr)) == 2,
                "Exhausted priority chunk must preserve pending destination and arm fallbackSync, got pending=" + pendingFn.invoke(mgr));
        // Stalled load: flush(false) does NOT resolve stuckKey yet -> fallback MUST keep stuckKey pending and NOT save source empty!
        // Also verify 0-arg tick() (CraftChunk.getEntities) does NOT bypass unload protection while priority destination is unresolved!
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.longs.LongSet unloadSet = (it.unimi.dsi.fastutil.longs.LongSet) unloadField.get(mgr);
        long hiddenSrcKey = Integer.toUnsignedLong(2);
        visMap.put(hiddenSrcKey, net.minecraft.world.level.entity.Visibility.HIDDEN);
        unloadSet.add(hiddenSrcKey);
        storedOrder.clear();
        int flushBeforeStall = flushCalls.get();
        mgr.tick(true);
        mgr.tick(); // 0-arg tick() MUST NOT unload hiddenSrcKey while fallbackSync/priority destination is unresolved!
        check(fallbackSyncField.getBoolean(mgr) && ((Integer) pendingFn.invoke(mgr)) == 2
                && flushCalls.get() > flushBeforeStall && storedOrder.isEmpty() && unloadSet.contains(hiddenSrcKey),
                "Stalled fallback and 0-arg tick() must preserve unresolved destination and block hidden source unloads, got stores=" + storedOrder);
        unloadSet.remove(hiddenSrcKey);
        visMap.put(hiddenSrcKey, net.minecraft.world.level.entity.Visibility.TICKING);
        // Once flush(false) resolves stuckKey to LOADED -> fallback MUST persist stuckKey FIRST, then finish cycle cleanly!
        int flushBefore = flushCalls.get();
        onFlushHook.set(() -> loadMap.put(stuckKey, loadedStatus));
        mgr.tick(true);
        check(!fallbackSyncField.getBoolean(mgr) && ((Integer) pendingFn.invoke(mgr)) == 0
                && flushCalls.get() > flushBefore && !storedOrder.isEmpty() && storedOrder.get(0) == stuckKey,
                "Resolved fallback tick(true) must persist priority destination FIRST and clear fallbackSync, got order=" + storedOrder);
        loadMap.put(stuckKey, pendingStatus);
        pSet.add(stuckKey);
        q.enqueue(stuckKey);
        for (int attempt = 0; attempt < 4; attempt++) {
            promoteFn.invoke(mgr);
            drainFn.invoke(mgr, 4_000_000L);
        }
        check(((Integer) pendingFn.invoke(mgr)) == 0 && !fallbackSyncField.getBoolean(mgr),
                "Permanently PENDING normal chunk must stop retrying after MAX_INCREMENTAL_RETRIES without fallbackSync");
        loadMap.remove(deferredKey);
        loadMap.remove(stuckKey);
        // Priority drain inside tick(true) must also respect the unified 4ms tick budget!
        slowStore.set(true);
        int beforePrioBudget = storedCalls.get();
        for (int cx = 0; cx < 3; cx++) {
            long k = Integer.toUnsignedLong(cx);
            pSet.add(k);
            pq.enqueue(k);
        }
        mgr.tick(true);
        check(storedCalls.get() == beforePrioBudget + 1 && ((Integer) pendingFn.invoke(mgr)) == 2,
                "Priority drain in tick(true) must obey 4ms budget (expected 1 store / 2 pending), got stores="
                        + (storedCalls.get() - beforePrioBudget) + " pending=" + pendingFn.invoke(mgr));
        slowStore.set(false);
        mgr.autoSave();
        checks += 9;

        // 17c. Crash-consistent cross-chunk entity movement reconciliation (lost-entity AND duplicate-entity prevention)
        AtomicReference<BlockPos> entPos = new AtomicReference<>(new BlockPos(8, 64, 8)); // chunk (0, 0) = key 0
        AtomicReference<net.minecraft.world.level.entity.EntityInLevelCallback> entCb = new AtomicReference<>(net.minecraft.world.level.entity.EntityInLevelCallback.NULL);
        UUID entUuid = UUID.randomUUID();
        net.minecraft.world.level.entity.EntityAccess mockEntity = new net.minecraft.world.level.entity.EntityAccess() {
            @Override public int getId() { return 424242; }
            @Override public UUID getUUID() { return entUuid; }
            @Override public BlockPos blockPosition() { return entPos.get(); }
            @Override public net.minecraft.world.phys.AABB getBoundingBox() { return new net.minecraft.world.phys.AABB(entPos.get()); }
            @Override public void setLevelCallback(net.minecraft.world.level.entity.EntityInLevelCallback cb) { entCb.set(cb); }
            @Override public Stream<? extends net.minecraft.world.level.entity.EntityAccess> getSelfAndPassengers() { return Stream.of(this); }
            @Override public Stream<? extends net.minecraft.world.level.entity.EntityAccess> getPassengersAndSelf() { return Stream.of(this); }
            @Override public void setRemoved(net.minecraft.world.entity.Entity.RemovalReason r) {}
            @Override public boolean isRemoved() { return false; }
            @Override public boolean shouldBeSaved() { return true; }
            @Override public boolean isAlwaysTicking() { return false; }
        };
        check(mgr.addNewEntity(mockEntity), "Mock persistent entity must add cleanly to chunk (0,0)");
        // Lost-entity scenario: chunk B (1,0) saved empty -> entity moves A (0,0) -> B (1,0) -> B MUST re-save BEFORE A!
        storedOrder.clear();
        storedEntityCounts.clear();
        long keyA = Integer.toUnsignedLong(0);
        long keyB = Integer.toUnsignedLong(1);
        pSet.add(keyB); q.enqueue(keyB);
        pSet.add(keyA); q.enqueue(keyA);
        drainFn.invoke(mgr, 0L); // saves B empty
        check(storedOrder.size() == 1 && storedOrder.get(0) == keyB && storedEntityCounts.get(0) == 0,
                "Step 1 must save chunk B empty");
        entPos.set(new BlockPos(24, 64, 8)); // move into chunk B (1, 0)
        entCb.get().onMove();
        drainFn.invoke(mgr, 0L); // MUST save B (priority) WITH entity BEFORE A!
        check(storedOrder.size() == 2 && storedOrder.get(1) == keyB && storedEntityCounts.get(1) == 1,
                "Cross-chunk move A->B after B saved must priority-save B WITH entity before A! order=" + storedOrder + " counts=" + storedEntityCounts);
        drainFn.invoke(mgr, 0L); // now saves A empty
        check(storedOrder.size() == 3 && storedOrder.get(2) == keyA && storedEntityCounts.get(2) == 0
                && ((Integer) pendingFn.invoke(mgr)) == 0 && ((it.unimi.dsi.fastutil.longs.LongSet) savedSetField.get(mgr)).isEmpty(),
                "Cycle must finish by saving A empty and clearing saved set");
        // Duplicate-entity scenario: chunk B saved WITH entity -> entity moves B -> A -> A saved WITH entity, then B re-saved empty!
        storedOrder.clear();
        storedEntityCounts.clear();
        pSet.add(keyB); q.enqueue(keyB);
        pSet.add(keyA); q.enqueue(keyA);
        drainFn.invoke(mgr, 0L); // saves B with 1 entity
        check(storedOrder.size() == 1 && storedOrder.get(0) == keyB && storedEntityCounts.get(0) == 1,
                "Dup-test step 1 must save B with 1 entity");
        entPos.set(new BlockPos(8, 64, 8)); // move back to chunk A (0, 0)
        entCb.get().onMove();
        drainFn.invoke(mgr, 0L); // saves A with 1 entity
        drainFn.invoke(mgr, 0L); // re-saves B empty
        check(storedOrder.size() == 3 && storedOrder.get(1) == keyA && storedEntityCounts.get(1) == 1
                && storedOrder.get(2) == keyB && storedEntityCounts.get(2) == 0,
                "Cross-chunk move B->A after B saved must save A(1) then re-save B(0)! order=" + storedOrder + " counts=" + storedEntityCounts);

        // Multi-hop chain A -> B -> C where C was loaded AFTER scheduling (neither in saved nor pending):
        // C MUST be priority-saved WITH entity before B and A save empty!
        long keyC = Integer.toUnsignedLong(12);
        loadMap.put(keyC, loadedStatus);
        visMap.put(keyC, net.minecraft.world.level.entity.Visibility.TICKING);
        storedOrder.clear();
        storedEntityCounts.clear();
        pSet.add(keyA); q.enqueue(keyA);
        pSet.add(keyB); q.enqueue(keyB);
        drainFn.invoke(mgr, 0L); // saves A with 1 entity (A in saved, B in pending, C in neither)
        entPos.set(new BlockPos(24, 64, 8)); // move A -> B
        entCb.get().onMove();
        entPos.set(new BlockPos(12 * 16 + 8, 64, 8)); // move B -> C before draining!
        entCb.get().onMove();
        drainFn.invoke(mgr, 0L); // MUST save C with 1 entity FIRST!
        drainFn.invoke(mgr, 0L); // saves B empty
        drainFn.invoke(mgr, 0L); // saves A empty
        check(storedOrder.size() == 4
                && storedOrder.get(1) == keyC && storedEntityCounts.get(1) == 1
                && storedOrder.get(2) == keyB && storedEntityCounts.get(2) == 0
                && storedOrder.get(3) == keyA && storedEntityCounts.get(3) == 0,
                "Multi-hop move A->B->C must save C(1) before B(0) and A(0)! order=" + storedOrder + " counts=" + storedEntityCounts);
        entPos.set(new BlockPos(8, 64, 8)); // restore entity to chunk A for subsequent test
        entCb.get().onMove();
        loadMap.remove(keyC);

        // Deferred priority B + movement B -> C before next tick: newer destination C MUST stay strictly AHEAD of deferred B!
        loadMap.put(keyC, loadedStatus);
        visMap.put(keyC, net.minecraft.world.level.entity.Visibility.TICKING);
        storedOrder.clear();
        storedEntityCounts.clear();
        entPos.set(new BlockPos(24, 64, 8)); // place entity in chunk B (1, 0)
        entCb.get().onMove();
        loadMap.put(keyB, pendingStatus); // B is PENDING when attempted in tick(true) -> defers!
        pSet.add(keyB); pq.enqueue(keyB);
        mgr.tick(true); // B defers at front of priorityQueue
        check(storedOrder.isEmpty() && ((Integer) pendingFn.invoke(mgr)) == 1,
                "Deferred B must save 0 chunks before movement");
        entPos.set(new BlockPos(12 * 16 + 8, 64, 8)); // entity moves B -> C while B is deferred!
        entCb.get().onMove();
        loadMap.put(keyB, loadedStatus); // B finishes loading before next tick
        mgr.tick(true); // MUST save C(1) BEFORE B(0) (never reversed by retry promotion)!
        check(storedOrder.size() == 2
                && storedOrder.get(0) == keyC && storedEntityCounts.get(0) == 1
                && storedOrder.get(1) == keyB && storedEntityCounts.get(1) == 0,
                "Deferred B followed by B->C must save C(1) strictly BEFORE B(0)! order=" + storedOrder + " counts=" + storedEntityCounts);
        entPos.set(new BlockPos(8, 64, 8)); // restore entity to chunk A for subsequent test
        entCb.get().onMove();
        loadMap.remove(keyC);

        // Reentrant 0-arg tick() during the final priority save MUST NOT unload hidden sources while drainingIncrementalAutoSave is true!
        visMap.put(hiddenSrcKey, net.minecraft.world.level.entity.Visibility.HIDDEN);
        unloadSet.add(hiddenSrcKey);
        storedOrder.clear();
        pSet.add(keyA); pq.enqueue(keyA); // final (only) priority chunk -> pq becomes empty before storeEntities runs!
        triggerReentrantTick.set(true);
        drainFn.invoke(mgr, 4_000_000L);
        check(unloadSet.contains(hiddenSrcKey) && !storedOrder.contains(hiddenSrcKey),
                "Reentrant tick() during final priority save must NOT unload hidden source while drainingIncrementalAutoSave is true");
        unloadSet.remove(hiddenSrcKey);
        visMap.put(hiddenSrcKey, net.minecraft.world.level.entity.Visibility.TICKING);

        // Newly added persistent entity into an already-saved chunk triggers priority re-save; reconcile cap triggers fallbackSync
        storedOrder.clear();
        storedEntityCounts.clear();
        pSet.add(keyB); q.enqueue(keyB);
        pSet.add(keyA); q.enqueue(keyA);
        drainFn.invoke(mgr, 0L); // saves B empty (now B is in saved set, A still pending)
        reconcilesField.setInt(mgr, 255);
        UUID newEntUuid = UUID.randomUUID();
        net.minecraft.world.level.entity.EntityAccess addedEntity = new net.minecraft.world.level.entity.EntityAccess() {
            @Override public int getId() { return 424243; }
            @Override public UUID getUUID() { return newEntUuid; }
            @Override public BlockPos blockPosition() { return new BlockPos(24, 64, 8); } // chunk B (1, 0)
            @Override public net.minecraft.world.phys.AABB getBoundingBox() { return new net.minecraft.world.phys.AABB(new BlockPos(24, 64, 8)); }
            @Override public void setLevelCallback(net.minecraft.world.level.entity.EntityInLevelCallback cb) {}
            @Override public Stream<? extends net.minecraft.world.level.entity.EntityAccess> getSelfAndPassengers() { return Stream.of(this); }
            @Override public Stream<? extends net.minecraft.world.level.entity.EntityAccess> getPassengersAndSelf() { return Stream.of(this); }
            @Override public void setRemoved(net.minecraft.world.entity.Entity.RemovalReason r) {}
            @Override public boolean isRemoved() { return false; }
            @Override public boolean shouldBeSaved() { return true; }
            @Override public boolean isAlwaysTicking() { return false; }
        };
        check(mgr.addNewEntity(addedEntity), "New persistent entity must add cleanly to already-saved chunk B");
        check(fallbackSyncField.getBoolean(mgr) && !pq.isEmpty(),
                "Adding persistent entity to already-saved chunk at cap must enqueue priority re-save and arm fallbackSync");
        mgr.tick(true); // fallbackSync runs synchronous autoSave -> clears everything cleanly!
        check(((Integer) pendingFn.invoke(mgr)) == 0 && !fallbackSyncField.getBoolean(mgr),
                "fallbackSync tick(true) must synchronously finish cycle and reset fallback flag");
        checks += 13;

        // 17d. Reentrant close(false) during active drain AND during synchronous saveAll() must halt immediately
        var saveAllMgrRef = new AtomicReference<net.minecraft.world.level.entity.PersistentEntitySectionManager<net.minecraft.world.level.entity.EntityAccess>>();
        AtomicBoolean saveAllClosed = new AtomicBoolean(false);
        AtomicInteger saveAllPostClose = new AtomicInteger(0);
        AtomicBoolean saveAllTriggerClose = new AtomicBoolean(true);
        var saveAllStorage = new net.minecraft.world.level.entity.EntityPersistentStorage<net.minecraft.world.level.entity.EntityAccess>() {
            @Override public java.util.concurrent.CompletableFuture<net.minecraft.world.level.entity.ChunkEntities<net.minecraft.world.level.entity.EntityAccess>> loadEntities(net.minecraft.world.level.ChunkPos pos) {
                return java.util.concurrent.CompletableFuture.completedFuture(new net.minecraft.world.level.entity.ChunkEntities<>(pos, List.of()));
            }
            @Override public void storeEntities(net.minecraft.world.level.entity.ChunkEntities<net.minecraft.world.level.entity.EntityAccess> data) {
                if (saveAllClosed.get()) { saveAllPostClose.incrementAndGet(); return; }
                if (saveAllTriggerClose.compareAndSet(true, false)) {
                    try { saveAllMgrRef.get().close(false); } catch (Exception ex) { throw new RuntimeException(ex); }
                }
            }
            @Override public void flush(boolean sync) {}
            @Override public void close() { saveAllClosed.set(true); }
        };
        var saveAllMgr = new net.minecraft.world.level.entity.PersistentEntitySectionManager<>(
                net.minecraft.world.level.entity.EntityAccess.class, noopCb, saveAllStorage);
        saveAllMgrRef.set(saveAllMgr);
        @SuppressWarnings("unchecked")
        var saveAllLoadMap = (it.unimi.dsi.fastutil.longs.Long2ObjectMap<Object>) loadStatusesField.get(saveAllMgr);
        @SuppressWarnings("unchecked")
        var saveAllVisMap = (it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.world.level.entity.Visibility>) visibilityField.get(saveAllMgr);
        for (int cx = 0; cx < 3; cx++) {
            long k = Integer.toUnsignedLong(cx);
            saveAllLoadMap.put(k, loadedStatus);
            saveAllVisMap.put(k, net.minecraft.world.level.entity.Visibility.TICKING);
        }
        saveAllMgr.saveAll(); // must terminate cleanly without hanging or writing post-close!
        check(saveAllClosed.get() && saveAllPostClose.get() == 0,
                "Reentrant close(false) during saveAll() must terminate cleanly with 0 post-close writes");

        slowStore.set(false);
        for (int cx = 0; cx < 4; cx++) {
            long key = Integer.toUnsignedLong(cx);
            pSet.add(key);
            q.enqueue(key);
        }
        triggerClose.set(true);
        drainFn.invoke(mgr, 4_000_000L);
        check(storageClosed.get() && postCloseStores.get() == 0 && ((Integer) pendingFn.invoke(mgr)) == 0
                && q.isEmpty() && ((it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue) prioQueueField.get(mgr)).isEmpty(),
                "Reentrant close(false) during drain must halt immediately with 0 post-close writes");
        checks += 2;

        // 17e. Live ServerLevel: non-starving periodic chunk save when haveTime=false + selective flush preservation
        var chunkMap = level.getChunkSource().chunkMap;
        Field eagerField = net.minecraft.server.level.ChunkMap.class.getDeclaredField("chunksToEagerlySave");
        eagerField.setAccessible(true);
        Field periodicField = net.minecraft.server.level.ChunkMap.class.getDeclaredField("periodicAutoSaveChunks");
        periodicField.setAccessible(true);
        Method saveEagerlyFn = net.minecraft.server.level.ChunkMap.class
                .getDeclaredMethod("saveChunksEagerly", java.util.function.BooleanSupplier.class);
        saveEagerlyFn.setAccessible(true);
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.longs.LongSet eagerSet = (it.unimi.dsi.fastutil.longs.LongSet) eagerField.get(chunkMap);
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.longs.LongSet periodicSet = (it.unimi.dsi.fastutil.longs.LongSet) periodicField.get(chunkMap);

        LevelChunk dirtyChunk = level.getChunk(0, 0);
        dirtyChunk.markUnsaved();
        level.save(null, false, false, true);
        int periodicBefore = periodicSet.size();
        check(periodicBefore >= 1 && dirtyChunk.isUnsaved(), "Incremental ServerLevel save must enqueue dirty chunk into periodicAutoSaveChunks");
        // Continuously exhausted tick time (haveTime = () -> false) MUST actually save >= 1 periodic chunk!
        saveEagerlyFn.invoke(chunkMap, (java.util.function.BooleanSupplier) () -> false);
        check(periodicSet.size() < periodicBefore && !dirtyChunk.isUnsaved(),
                "Periodic chunk autosave must actually save dirty chunk even when haveTime=false (before=" + periodicBefore + " after=" + periodicSet.size() + " unsaved=" + dirtyChunk.isUnsaved() + ")");
        // Selective flush preservation: an unsaved loaded chunk skipped by the flush pass must NOT be wiped by saveAllChunks(true)
        LevelChunk extraDirty = level.getChunk(1, 0);
        extraDirty.markUnsaved();
        long extraKey = Integer.toUnsignedLong(1);
        Field visibleMapField = net.minecraft.server.level.ChunkMap.class.getDeclaredField("visibleChunkMap");
        visibleMapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.server.level.ChunkHolder> visChunkMap =
                (it.unimi.dsi.fastutil.longs.Long2ObjectMap<net.minecraft.server.level.ChunkHolder>) visibleMapField.get(chunkMap);
        net.minecraft.server.level.ChunkHolder extraHolder = visChunkMap.get(extraKey);
        Field wasAccField = net.minecraft.server.level.ChunkHolder.class.getDeclaredField("wasAccessibleSinceLastSave");
        wasAccField.setAccessible(true);
        boolean origAcc = wasAccField.getBoolean(extraHolder);
        eagerSet.add(extraKey);
        wasAccField.setBoolean(extraHolder, false);
        try {
            level.save(null, true, false, true);
            check(((Integer) pendingFn.invoke(level.entityManager)) == 0,
                    "Live ServerLevel flush=true save must leave 0 pending incremental entity autosaves");
            check(eagerSet.contains(extraKey),
                    "ChunkMap.saveAllChunks(true) must remove saved keys selectively without wiping unrelated dirty entries");
        } finally {
            wasAccField.setBoolean(extraHolder, origAcc);
            eagerSet.remove(extraKey);
        }
        checks += 4;

        return checks;
    }

    /** A cache recorded by a quiet session is replaced after a busy one, and never by a worse or incomplete one. */
    private static void verifyAotRetraining(Class<?> bootMain) throws Exception {
        Method adopt = bootMain.getDeclaredMethod("adoptRetrainedAotCache", Path.class);
        Method nextOf = bootMain.getDeclaredMethod("retrainedAotFile", Path.class);
        Method finish = Class.forName("org.spigotmc.PillowAotTraining").getDeclaredMethod("finishSession", Path.class, boolean.class, long.class);
        for (Method m : List.of(adopt, nextOf, finish)) m.setAccessible(true);
        Path dir = Files.createTempDirectory("pillow-aot-retrain");
        try {
            Path cache = dir.resolve("pillow-test.aot");
            Path chunks = dir.resolve("pillow-test.aot.chunks");
            Path retrain = dir.resolve("pillow-test.aot.retrain");
            Path next = (Path) nextOf.invoke(null, cache);
            Path nextChunks = dir.resolve(next.getFileName() + ".chunks");
            byte[] old = new byte[2 << 20];
            byte[] recorded = new byte[2 << 20];
            old[0] = 1;
            recorded[0] = 2;

            check(!(Boolean) adopt.invoke(null, cache), "nothing to adopt without a recording");
            Method complete = bootMain.getDeclaredMethod("isCompleteAotFile", Path.class);
            complete.setAccessible(true);
            Method eula = bootMain.getDeclaredMethod("isEulaAccepted", Path.class);
            eula.setAccessible(true);
            Path eulaFile = dir.resolve("eula.txt");
            check(!(Boolean) eula.invoke(null, eulaFile), "no startup cache may be recorded before the EULA exists");
            Files.writeString(eulaFile, "#comment\neula=false\n");
            check(!(Boolean) eula.invoke(null, eulaFile), "no startup cache may be recorded before the EULA is accepted");
            Files.writeString(eulaFile, "#comment\neula=TRUE\n");
            check((Boolean) eula.invoke(null, eulaFile), "an accepted EULA must be recognized");
            check(!(Boolean) complete.invoke(null, cache), "a missing cache is not ready");
            Files.write(cache, new byte[2 << 20]);
            check(!(Boolean) complete.invoke(null, cache), "a cache whose writer was killed must be recorded again");
            Files.write(cache, old);
            check((Boolean) complete.invoke(null, cache), "a finished cache must be used");
            finish.invoke(null, cache, true, 300L);
            check(Files.readString(chunks).equals("300"), "recording must store its chunk count");
            finish.invoke(null, cache, false, 500L);
            check(!Files.exists(retrain), "a quiet session must not ask for a new cache");
            finish.invoke(null, cache, false, 50_000L);
            check(Files.exists(retrain), "a busy session on a weak cache must ask for a new one");
            Files.delete(retrain);

            Files.write(next, recorded);
            finish.invoke(null, next, true, 200L);
            check(!(Boolean) adopt.invoke(null, cache) && Files.readAllBytes(cache)[0] == 1 && !Files.exists(next) && !Files.exists(nextChunks),
                    "a cache that learned from less must be discarded");
            Files.write(next, new byte[2 << 20]);
            finish.invoke(null, next, true, 50_000L);
            check(!(Boolean) adopt.invoke(null, cache) && Files.readAllBytes(cache)[0] == 1, "an incomplete recording must be discarded");
            Files.write(next, recorded);
            check(!(Boolean) adopt.invoke(null, cache) && Files.readAllBytes(cache)[0] == 1, "a recording from a killed server must be discarded");
            Files.write(next, recorded);
            finish.invoke(null, next, true, 50_000L);
            check((Boolean) adopt.invoke(null, cache) && Files.readAllBytes(cache)[0] == 2 && Files.readString(chunks).equals("50000")
                    && !Files.exists(next) && !Files.exists(nextChunks), "a better recording must replace the cache");
            finish.invoke(null, cache, false, 90_000L);
            check(!Files.exists(retrain), "a cache that learned from half as much must be kept");
            Files.writeString(chunks, "20000");
            finish.invoke(null, cache, false, 40_000L);
            check(!Files.exists(retrain), "a slightly busier session must not ask for a new cache");
            finish.invoke(null, cache, false, 70_000L);
            check(Files.exists(retrain), "a much busier session must ask for a new cache");
            Files.delete(retrain);
            Files.writeString(chunks, "70000");
            finish.invoke(null, cache, false, 1_000_000L);
            check(!Files.exists(retrain), "a well trained cache must never be recorded again");
            Files.delete(chunks);
            finish.invoke(null, cache, false, 90_000L);
            check(Files.exists(retrain), "a cache of unknown origin counts as weak");
        } finally {
            try (var files = Files.list(dir)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(dir);
        }
    }
}
