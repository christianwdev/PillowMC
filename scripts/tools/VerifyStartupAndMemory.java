package dev.pillowmc.test;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSyntaxException;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayInputStream;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.CriterionTriggerInstance;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.advancements.triggers.Criterion;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.advancements.triggers.ImpossibleTrigger;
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
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Verifier for Wave 5 (RAM & throughput) and Wave 6 (startup speed) optimizations:
 * parallel BlockState cache parity, PlayerAdvancements lazy/CoW/save/SPIGOT-7734 parity,
 * PacketEncoder/CompressionEncoder shared wire-frame exactness & plugin pipeline safety,
 * StrictJsonParser stream parity, Language streaming parity, Biome.getTemperature parity,
 * MultifaceBlock.pack parity, BulkSectionAccess reset/close parity, and ReloadableServerResources parity.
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
        int multifaceChecks = verifyMultifacePack();
        int bulkChecks = verifyBulkSectionAccess(level);
        int resourceChecks = verifyReloadableServerResources(server);

        return "states=" + blockStatesChecked
                + " adv=" + advChecks
                + " packets=" + packetChecks
                + " json=" + jsonChecks
                + " lang=" + langChecks
                + " biomes=" + biomeChecks
                + " multiface=" + multifaceChecks
                + " bulk=" + bulkChecks
                + " resources=" + resourceChecks;
    }

    // 1. Parallel BlockState Cache Parity
    private int verifyParallelBlockStateCacheParity() throws Exception {
        int totalStates = Block.BLOCK_STATE_REGISTRY.size();
        check(totalStates > 30000, "Expected > 30000 block states, got " + totalStates);
        for (int id = 0; id < totalStates; ++id) {
            BlockState s = Block.BLOCK_STATE_REGISTRY.byId(id);
            check(s != null, "Null state at id " + id);
            check(Block.BLOCK_STATE_REGISTRY.getId(s) == id, "Non-contiguous state id at " + id);
        }

        // Verify deferred parallel init completed and bootstrap intern caches were released
        Field completedField = Blocks.PillowDeferredCache.class.getDeclaredField("completed");
        completedField.setAccessible(true);
        check(completedField.getBoolean(null), "Blocks.PillowDeferredCache.completed must be true");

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
                        || Shapes.joinIsNotEmpty(actualCollision, expectedCollision, net.minecraft.world.phys.shapes.BooleanOp.NOT_SAME) == false,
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
        return checked;
    }

    // 2. PlayerAdvancements Lazy + CoW Isolation + Save/Reload + SPIGOT-7734 Mutation
    @SuppressWarnings("unchecked")
    private int verifyPlayerAdvancements(MinecraftServer server, ServerLevel level) throws Exception {
        ServerAdvancementManager manager = server.getAdvancements();
        Path tmpDir = Files.createTempDirectory("pillow-adv-verify");
        Identifier syntheticId = Identifier.fromNamespaceAndPath("pillow", "synthetic_spigot7734_test");
        Field progressField = PlayerAdvancements.class.getDeclaredField("progress");
        progressField.setAccessible(true);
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
            CriterionTrigger<CriterionTriggerInstance> targetTrigger = null;
            for (AdvancementHolder h : manager.getAllAdvancements()) {
                Advancement a = h.value();
                if (a.criteria().isEmpty() || a.requirements().isEmpty()) continue;
                Set<String> reqNames = a.requirements().names();
                for (Map.Entry<String, Criterion<?>> e : a.criteria().entrySet()) {
                    if (!reqNames.contains(e.getKey())) continue;
                    CriterionTrigger<CriterionTriggerInstance> trig = (CriterionTrigger<CriterionTriggerInstance>) e.getValue().trigger();
                    Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> m = advA.getTriggerMapForType(trig);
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

            Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> mapA0 = advA.getTriggerMapForType(targetTrigger);
            Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> mapB0 = advB.getTriggerMapForType(targetTrigger);
            check(mapA0 != null && mapA0 == mapB0, "Fresh players must share identical default trigger map reference (==)");

            // Verify LinkedHashMap exact Vanilla iteration order matches manager.getAllAdvancements()
            List<PlayerAdvancements.TriggerInstanceKey> expectedOrder = new ArrayList<>();
            for (AdvancementHolder h : manager.getAllAdvancements()) {
                Advancement a = h.value();
                if (a.criteria().isEmpty() || a.requirements().isEmpty()) continue;
                Set<String> reqNames = a.requirements().names();
                for (Map.Entry<String, Criterion<?>> e : a.criteria().entrySet()) {
                    if (reqNames.contains(e.getKey()) && e.getValue().trigger() == targetTrigger) {
                        expectedOrder.add(new PlayerAdvancements.TriggerInstanceKey(h, e.getKey()));
                    }
                }
            }
            List<PlayerAdvancements.TriggerInstanceKey> actualOrder = new ArrayList<>(mapA0.keySet());
            check(actualOrder.equals(expectedOrder), "Shared default trigger map iteration order diverged from Vanilla");

            // Award criterion on Player A -> CoW isolation + order preservation
            PlayerAdvancements.TriggerInstanceKey targetKey = new PlayerAdvancements.TriggerInstanceKey(targetHolder, targetCriterion);
            check(advA.award(targetHolder, targetCriterion), "Awarding criterion on Player A must succeed");
            Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> mapA1 = advA.getTriggerMapForType(targetTrigger);
            Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> mapB1 = advB.getTriggerMapForType(targetTrigger);
            check(mapA1 != mapB1, "Player A trigger map must diverge via CoW from Player B");
            check(mapB1 == mapB0, "Player B trigger map must remain shared untouched");
            check(mapA1 instanceof LinkedHashMap, "Detached CoW trigger map must be LinkedHashMap to preserve iteration order");
            check(!mapA1.containsKey(targetKey), "Player A trigger map must no longer contain awarded criterion");
            check(mapB1.containsKey(targetKey), "Player B trigger map must STILL contain criterion");
            check(progB.isEmpty(), "Player B progress map must remain lazy empty");
            check(progA.size() == 1, "Player A progress map should have size 1, got " + progA.size());

            // Verify relative order preserved after CoW removal
            List<PlayerAdvancements.TriggerInstanceKey> expectedAfterAward = new ArrayList<>(expectedOrder);
            expectedAfterAward.remove(targetKey);
            check(new ArrayList<>(mapA1.keySet()).equals(expectedAfterAward), "CoW trigger map did not preserve iteration order");

            // Revoke on Player A -> trigger must re-register
            check(advA.revoke(targetHolder, targetCriterion), "Revoking criterion on Player A must succeed");
            Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> mapA2 = advA.getTriggerMapForType(targetTrigger);
            check(mapA2 != null && mapA2.containsKey(targetKey), "Revoked criterion must re-register listener on Player A");

            // Re-award, save to JSON, reload into fresh PlayerAdvancements, verify round-trip + laziness
            check(advA.award(targetHolder, targetCriterion), "Re-awarding criterion must succeed");
            advA.save();
            check(Files.isRegularFile(pathA), "Saved advancement JSON file must exist");

            PlayerAdvancements advAReloaded = new PlayerAdvancements(server.getFixerUpper(), server.getPlayerList(), manager, pathA, playerA);
            Map<AdvancementHolder, AdvancementProgress> progReloaded = (Map<AdvancementHolder, AdvancementProgress>) progressField.get(advAReloaded);
            check(progReloaded.size() == 1, "Reloaded player must remain lazy for unstarted advancements (size=1), got " + progReloaded.size());
            check(advAReloaded.getOrStartProgress(targetHolder).getCriterion(targetCriterion).isDone(),
                    "Reloaded player must preserve granted criterion");
            Map<PlayerAdvancements.TriggerInstanceKey, CriterionTriggerInstance> mapReloaded = advAReloaded.getTriggerMapForType(targetTrigger);
            check(mapReloaded != null && !mapReloaded.containsKey(targetKey),
                    "Reloaded player must unregister listener for already-completed criterion");

            // SPIGOT-7734 mutation check: mutate manager.advancements directly, reload, assert SharedDefaults invalidates
            Object oldDefaults = sharedDefaultsField.get(manager);
            check(oldDefaults != null, "ServerAdvancementManager.pillowSharedDefaults must be populated");
            AdvancementHolder syntheticHolder = Advancement.Builder.advancement()
                    .addCriterion("synth_c", CriteriaTriggers.IMPOSSIBLE.createCriterion(new ImpossibleTrigger.TriggerInstance()))
                    .build(syntheticId);
            manager.advancements.put(syntheticId, syntheticHolder);
            advB.reload(manager);
            Object newDefaults = sharedDefaultsField.get(manager);
            check(newDefaults != null && newDefaults != oldDefaults,
                    "SPIGOT-7734 mutation of manager.advancements must invalidate pillowSharedDefaults");
            Map<PlayerAdvancements.TriggerInstanceKey, ImpossibleTrigger.TriggerInstance> impMap =
                    advB.getTriggerMapForType(CriteriaTriggers.IMPOSSIBLE);
            PlayerAdvancements.TriggerInstanceKey synthKey = new PlayerAdvancements.TriggerInstanceKey(syntheticHolder, "synth_c");
            check(impMap != null && impMap.containsKey(synthKey),
                    "Reloaded player must see synthetic SPIGOT-7734 advancement trigger");

            return 8;
        } finally {
            manager.advancements.remove(syntheticId);
            sharedDefaultsField.set(manager, null);
            try (Stream<Path> walk = Files.walk(tmpDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    // 3. PacketEncoder + CompressionEncoder Shared Frame Byte-Exactness + Plugin Pipeline Safety + Concurrency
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

        // 3b. Real chunk packet across stock vs plugin-mid vs plugin-after pipelines
        LevelChunk chunk = level.getChunk(0, 0);
        ProtocolInfo<ClientGamePacketListener> proto = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
                RegistryFriendlyByteBuf.decorator(server.registryAccess()));

        ClientboundLevelChunkWithLightPacket unsharedPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        ClientboundLevelChunkWithLightPacket sharedPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        sharedPacket.chunkData().markPillowShared(sharedPacket);
        check(sharedPacket.chunkData().isPillowShared(sharedPacket), "isPillowShared must be true for owner");
        check(!sharedPacket.chunkData().isPillowShared(unsharedPacket), "isPillowShared must be false for different packet");

        byte[] unsharedBytes = encodeOnStockPipeline(proto, unsharedPacket, 256);
        byte[] stockBytes = encodeOnStockPipeline(proto, sharedPacket, 256);
        check(stockBytes.length > 0, "Stock encoded chunk frame must be non-empty");
        check(Arrays.equals(stockBytes, unsharedBytes), "Shared wire-cache frame must match unshared frame byte-for-byte");

        // Verify isStockPipeline reflection helper
        Method isStockMethod = PacketEncoder.class.getDeclaredMethod("isStockPipeline", ChannelPipeline.class);
        isStockMethod.setAccessible(true);

        // Plugin handler between compress and encoder: must be invoked with uncompressed ByteBuf
        AtomicBoolean pluginMidInvoked = new AtomicBoolean(false);
        AtomicInteger pluginMidBytes = new AtomicInteger(-1);
        EmbeddedChannel midCh = new EmbeddedChannel();
        midCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        midCh.pipeline().addLast("compress", new CompressionEncoder(256));
        midCh.pipeline().addLast("plugin_mid", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                pluginMidInvoked.set(true);
                check(msg instanceof ByteBuf, "plugin_mid must receive uncompressed ByteBuf");
                pluginMidBytes.set(((ByteBuf) msg).readableBytes());
                super.write(ctx, msg, promise);
            }
        });
        midCh.pipeline().addLast("encoder", new PacketEncoder<>(proto));
        check(!(Boolean) isStockMethod.invoke(null, midCh.pipeline()), "isStockPipeline must be false with plugin_mid");
        byte[] midFrame = writeAndDrain(midCh, sharedPacket);
        check(pluginMidInvoked.get(), "plugin_mid handler must be invoked (not bypassed!)");
        check(pluginMidBytes.get() == sharedPacket.chunkData().getPillowEncodedLength(proto),
                "plugin_mid must see exact uncompressed encoded length");
        check(Arrays.equals(midFrame, stockBytes), "plugin_mid pipeline frame must match stock bytes");

        // Plugin handler AFTER encoder: isStockPipeline must be false, must not bypass, exact bytes
        AtomicBoolean pluginAfterInvoked = new AtomicBoolean(false);
        EmbeddedChannel afterCh = new EmbeddedChannel();
        afterCh.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        afterCh.pipeline().addLast("compress", new CompressionEncoder(256));
        afterCh.pipeline().addLast("encoder", new PacketEncoder<>(proto));
        afterCh.pipeline().addLast("plugin_after", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                pluginAfterInvoked.set(true);
                super.write(ctx, msg, promise);
            }
        });
        check(!(Boolean) isStockMethod.invoke(null, afterCh.pipeline()), "isStockPipeline must be false with plugin_after");
        byte[] afterFrame = writeAndDrain(afterCh, sharedPacket);
        check(pluginAfterInvoked.get(), "plugin_after handler must be invoked");
        check(Arrays.equals(afterFrame, stockBytes), "plugin_after pipeline frame must match stock bytes");

        // 3c. Concurrency stress: 8 threads concurrently encoding a fresh shared packet (50 iterations each)
        ClientboundLevelChunkWithLightPacket concurrentPacket =
                new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null);
        concurrentPacket.chunkData().markPillowShared(concurrentPacket);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Integer>> jobs = new ArrayList<>();
            for (int t = 0; t < 8; ++t) {
                jobs.add(() -> {
                    for (int iter = 0; iter < 50; ++iter) {
                        byte[] frame = encodeOnStockPipeline(proto, concurrentPacket, 256);
                        if (!Arrays.equals(frame, stockBytes)) {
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
        } finally {
            pool.shutdownNow();
        }
        return sizes.length + 403;
    }

    private static byte[] encodeOnStockPipeline(ProtocolInfo<ClientGamePacketListener> proto,
            ClientboundLevelChunkWithLightPacket packet, int threshold) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        ch.pipeline().addLast("compress", new CompressionEncoder(threshold));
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

    // 4. StrictJsonParser.parse(InputStream) Parity
    private int verifyStrictJsonParser() {
        StringBuilder big = new StringBuilder(40 * 1024);
        big.append("{\"items\":[");
        for (int i = 0; i < 1200; ++i) {
            if (i > 0) big.append(',');
            big.append("{\"id\":").append(i).append(",\"label\":\"entry_").append(i).append("_padding_value_xyz\"}");
        }
        big.append("]}");
        check(big.toString().getBytes(StandardCharsets.UTF_8).length > 32 * 1024, "Oversized test JSON must exceed 32 KiB");

        String[] validCases = {
            "{\"a\":1,\"b\":[true,false,null,\"hello\"]}",
            "{\"utf8\":\"日本語🚀éàüΩ\"}",
            big.toString()
        };
        for (String json : validCases) {
            byte[] raw = json.getBytes(StandardCharsets.UTF_8);
            JsonElement fromStream = StrictJsonParser.parse(new ByteArrayInputStream(raw));
            JsonElement fromReader = StrictJsonParser.parse(new InputStreamReader(new ByteArrayInputStream(raw), StandardCharsets.UTF_8));
            check(fromStream.equals(fromReader), "StrictJsonParser stream vs reader mismatch for len=" + raw.length);
        }

        // UTF-8 BOM parity (must behave identically between parse(InputStream) and parse(Reader))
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

        // Trailing garbage must throw JsonSyntaxException
        boolean trailingThrew = false;
        try {
            StrictJsonParser.parse(new ByteArrayInputStream("{\"a\":1} garbage".getBytes(StandardCharsets.UTF_8)));
        } catch (JsonSyntaxException expected) {
            trailingThrew = true;
        }
        check(trailingThrew, "Trailing garbage must throw JsonSyntaxException");

        // Malformed JSON must throw JsonSyntaxException
        boolean malformedThrew = false;
        try {
            StrictJsonParser.parse(new ByteArrayInputStream("{\"a\":".getBytes(StandardCharsets.UTF_8)));
        } catch (JsonSyntaxException expected) {
            malformedThrew = true;
        }
        check(malformedThrew, "Malformed JSON must throw JsonSyntaxException");

        return validCases.length + 3;
    }

    // 5. Language.loadFromJson Parity
    private int verifyLanguageLoadFromJson() {
        check(Language.getInstance().has("block.minecraft.stone"), "Default Language instance must have stone key");

        String sample = "{\"plain\":\"Stone\",\"s\":\"Hello %s\",\"d\":\"Count %1$d\",\"f\":\"Val %2$.2f\",\"mix\":\"%1$s has %2$d and %3$.1f\",\"num\":42,\"bool\":true}";
        Map<String, String> out = new LinkedHashMap<>();
        Language.loadFromJson(new ByteArrayInputStream(sample.getBytes(StandardCharsets.UTF_8)), out::put);
        check("Stone".equals(out.get("plain")), "plain mismatch: " + out.get("plain"));
        check("Hello %s".equals(out.get("s")), "%s mismatch: " + out.get("s"));
        check("Count %1$s".equals(out.get("d")), "%1$d mismatch: " + out.get("d"));
        check("Val %2$s".equals(out.get("f")), "%2$.2f mismatch: " + out.get("f"));
        check("%1$s has %2$s and %3$s".equals(out.get("mix")), "mix mismatch: " + out.get("mix"));
        check("42".equals(out.get("num")), "num mismatch: " + out.get("num"));
        check("true".equals(out.get("bool")), "bool mismatch: " + out.get("bool"));

        String[] invalid = {"[1,2]", "{\"k\":{\"nested\":1}}", "{\"k\":null}", "{\"k\":", "{\"k\":\"v\"} trailing"};
        for (String bad : invalid) {
            boolean threw = false;
            try {
                Language.loadFromJson(new ByteArrayInputStream(bad.getBytes(StandardCharsets.UTF_8)), (k, v) -> {});
            } catch (JsonParseException expected) {
                threw = true;
            }
            check(threw, "Language.loadFromJson must throw JsonParseException on invalid input: " + bad);
        }
        return out.size() + invalid.length;
    }

    // 6. Biome.getTemperature Parity
    private int verifyBiomeTemperature(MinecraftServer server) throws Exception {
        Registry<Biome> biomeRegistry = server.registryAccess().lookupOrThrow(Registries.BIOME);
        Method refMethod = Biome.class.getDeclaredMethod("getHeightAdjustedTemperature", BlockPos.class, int.class);
        refMethod.setAccessible(true);

        int[] ys = {-64, 0, 64, 80, 81, 128, 256};
        int[] seaLevels = {63, 0};
        int checks = 0;

        for (Holder.Reference<Biome> ref : biomeRegistry.listElements().toList()) {
            Biome biome = ref.value();
            for (int pass = 0; pass < 2; ++pass) { // pass 0 populates cache, pass 1 exercises cache hits
                for (int seaLevel : seaLevels) {
                    for (int y : ys) {
                        BlockPos pos = new BlockPos(123 + y, y, -456 + seaLevel);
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
        check(checks > 500, "Expected > 500 biome temperature checks, got " + checks);
        return checks;
    }

    // 7. MultifaceBlock.pack Parity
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

    // 8. BulkSectionAccess.reset() & close() Parity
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
        // Probe 6 distinct sections (4 inline + 2 overflow)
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

        // Reset and reuse
        access.reset(level);
        for (BlockPos p : probes) {
            check(access.getBlockState(p) == level.getBlockState(p), "BulkSectionAccess reuse mismatch at " + p);
        }
        access.close();
        check(levelField.get(access) == null, "BulkSectionAccess second close() must clear level ref");
        return probes.length * 2;
    }

    // 9. ReloadableServerResources Parity
    private int verifyReloadableServerResources(MinecraftServer server) {
        int recipes = server.getRecipeManager().getRecipes().size();
        int advancements = server.getAdvancements().getAllAdvancements().size();
        int commands = server.getCommands().getDispatcher().getRoot().getChildren().size();
        long blockTags = BuiltInRegistries.BLOCK.getTags().count();
        check(recipes > 1000, "Expected > 1000 recipes, got " + recipes);
        check(advancements > 1000, "Expected > 1000 advancements, got " + advancements);
        check(commands > 30, "Expected > 30 root commands, got " + commands);
        check(blockTags > 50, "Expected > 50 block tags, got " + blockTags);
        return recipes + advancements + commands + (int) blockTags;
    }
}
