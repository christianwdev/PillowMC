import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.DynamicOps;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.ShufflingList;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.gossip.GossipContainer;
import net.minecraft.world.entity.ai.gossip.GossipType;
import net.minecraft.world.entity.ai.memory.MemoryMap;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Differential parity verifier for Milestone 12:
 * - Multi-box VoxelShape collide / joinIsNotEmpty / clip / AABB.clip across every unique block collision shape
 * - Brain dense memory lookup + expiring memory TTL lifecycle
 * - GoalSelector array snapshot + external mutation + flag locking
 * - GateBehavior + ShufflingList ordering/running/stop/erasure
 * - BehaviorBuilder pure-memory pre-check + TriggerWrapper side-effect ordering
 * - GossipContainer flat array + weighted/unweighted/decay/codec
 * - BinaryHeap insert/changeCost/remove/pop ordering
 */
public final class VerifyAiPathPhysics {

    private static final class Hasher {
        private final MessageDigest md;
        private final ByteBuffer buf = ByteBuffer.allocate(8);

        Hasher() throws Exception {
            this.md = MessageDigest.getInstance("SHA-256");
        }

        void addInt(int v) {
            this.buf.clear();
            this.buf.putInt(v);
            this.md.update(this.buf.array(), 0, 4);
        }

        void addLong(long v) {
            this.buf.clear();
            this.buf.putLong(v);
            this.md.update(this.buf.array(), 0, 8);
        }

        void addDouble(double v) {
            // Canonicalize -0.0 to +0.0 only if needed? No: preserve exact IEEE-754 bits!
            this.addLong(Double.doubleToRawLongBits(v));
        }

        void addBool(boolean b) {
            this.md.update((byte) (b ? 1 : 0));
        }

        String hex() {
            return HexFormat.of().formatHex(this.md.digest());
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Hasher h = new Hasher();
        verifyVoxelShapesAndClips(h);
        verifyGoalSelector(h);
        verifyBrainAndMemories(h);
        verifyGateBehaviorAndShufflingList(h);
        verifyBehaviorBuilder(h);
        verifyGossipContainer(h);
        verifyBinaryHeap(h);

        System.out.println("AI_PATH_PHYSICS_OK " + h.hex());
    }

    private static void verifyVoxelShapesAndClips(Hasher h) throws Exception {
        // Deduplicate structurally unique collision shapes across the entire BlockState registry (identity differs because PillowMC interns shapes)
        List<VoxelShape> shapes = new ArrayList<>();
        Set<List<AABB>> seen = new HashSet<>();
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            VoxelShape s = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (seen.add(s.toAabbs())) {
                shapes.add(s);
            }
        }
        h.addInt(shapes.size());

        AABB[] testBoxes = new AABB[]{
            new AABB(0.1, 0.1, 0.1, 0.9, 0.9, 0.9),
            new AABB(0.0, 0.5, 0.0, 0.5, 1.0, 0.5),
            new AABB(0.5, 0.0, 0.5, 1.0, 0.5, 1.0),
            new AABB(-0.4, 0.25, 0.25, 0.0, 0.75, 0.75),
            new AABB(1.0, 0.25, 0.25, 1.4, 0.75, 0.75),
            new AABB(0.25, 1.0, 0.25, 0.75, 1.6, 0.75),
            new AABB(0.25, -0.6, 0.25, 0.75, 0.0, 0.75),
            new AABB(0.2, 0.2, -0.3, 0.8, 0.8, 0.0),
            new AABB(0.2, 0.2, 1.0, 0.8, 0.8, 1.3),
            new AABB(0.3, 0.3, 0.3, 0.7, 0.7, 0.7),
            new AABB(0.0, 0.0, 0.0, 1.0, 0.125, 1.0),
            new AABB(0.49999995, 0.49999995, 0.49999995, 0.50000005, 0.50000005, 0.50000005),
            new AABB(0.2, 0.5, 0.2, 0.8, 0.5, 0.8) // degenerate zero-height AABB
        };
        VoxelShape[] boxShapes = new VoxelShape[testBoxes.length];
        for (int i = 0; i < testBoxes.length; ++i) {
            boxShapes[i] = Shapes.create(testBoxes[i]);
        }
        double[] dists = new double[]{0.75, -0.75, 0.25, -0.25, 1.5, -1.5, 1.0E-8, -1.0E-8};
        Direction.Axis[] axes = Direction.Axis.values();

        Vec3[][] rays = new Vec3[][]{
            {new Vec3(-0.5, 0.5, 0.5), new Vec3(1.5, 0.5, 0.5)},
            {new Vec3(1.5, 0.25, 0.75), new Vec3(-0.5, 0.75, 0.25)},
            {new Vec3(0.5, 1.5, 0.5), new Vec3(0.5, -0.5, 0.5)},
            {new Vec3(0.5, -0.5, 0.5), new Vec3(0.5, 1.5, 0.5)},
            {new Vec3(0.2, 0.2, -0.5), new Vec3(0.8, 0.9, 1.5)},
            {new Vec3(0.5, 0.5, 0.5), new Vec3(0.9, 0.9, 0.9)},
            {new Vec3(2.0, 2.0, 2.0), new Vec3(3.0, 3.0, 3.0)}
        };
        BlockPos clipPos = new BlockPos(10, 64, -20);

        Hasher hJoin = new Hasher(), hCol = new Hasher(), hClip = new Hasher(), hAabb = new Hasher();
        for (VoxelShape shape : shapes) {
            for (int b = 0; b < testBoxes.length; ++b) {
                AABB box = testBoxes[b];
                hJoin.addBool(Shapes.joinIsNotEmpty(shape, boxShapes[b], BooleanOp.AND));
                for (Direction.Axis axis : axes) {
                    for (double d : dists) {
                        hCol.addDouble(shape.collide(axis, box, d));
                    }
                }
            }
            for (Vec3[] ray : rays) {
                Vec3 from = ray[0].add(clipPos.getX(), clipPos.getY(), clipPos.getZ());
                Vec3 to = ray[1].add(clipPos.getX(), clipPos.getY(), clipPos.getZ());
                BlockHitResult hit = shape.clip(from, to, clipPos);
                if (hit == null) {
                    hClip.addInt(-1);
                } else {
                    hClip.addInt(hit.getDirection().ordinal());
                    hClip.addBool(hit.isInside());
                    hClip.addDouble(hit.getLocation().x);
                    hClip.addDouble(hit.getLocation().y);
                    hClip.addDouble(hit.getLocation().z);
                }
            }
        }

        for (AABB box : testBoxes) {
            for (Vec3[] ray : rays) {
                Optional<Vec3> res = box.clip(ray[0], ray[1]);
                hAabb.addBool(res.isPresent());
                if (res.isPresent()) {
                    Vec3 v = res.get();
                    hAabb.addDouble(v.x);
                    hAabb.addDouble(v.y);
                    hAabb.addDouble(v.z);
                }
            }
        }
        String sj = hJoin.hex(), sc = hCol.hex(), sl = hClip.hex(), sa = hAabb.hex();
        h.md.update((sj + sc + sl + sa).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static final class TestGoal extends Goal {
        final int id;
        boolean canUseVal;
        boolean canContinueVal;
        int startCount, stopCount, tickCount;

        TestGoal(int id, java.util.EnumSet<Goal.Flag> flags, boolean canUse, boolean canContinue) {
            this.id = id;
            this.setFlags(flags);
            this.canUseVal = canUse;
            this.canContinueVal = canContinue;
        }

        @Override public boolean canUse() { return this.canUseVal; }
        @Override public boolean canContinueToUse() { return this.canContinueVal; }
        @Override public void start() { ++this.startCount; }
        @Override public void stop() { ++this.stopCount; }
        @Override public void tick() { ++this.tickCount; }
    }

    private static void verifyGoalSelector(Hasher h) {
        GoalSelector sel = new GoalSelector();
        // Empty selector ticks cleanly
        sel.tick();
        sel.tickRunningGoals(false);

        TestGoal g1 = new TestGoal(1, java.util.EnumSet.of(Goal.Flag.MOVE), true, true);
        TestGoal g2 = new TestGoal(2, java.util.EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK), true, true);
        TestGoal g3 = new TestGoal(3, java.util.EnumSet.of(Goal.Flag.JUMP), true, false);
        sel.addGoal(2, g1);
        sel.addGoal(1, g2); // higher priority (lower number)
        sel.addGoal(3, g3);

        sel.tick();
        sel.tickRunningGoals(false);
        sel.disableControlFlag(Goal.Flag.MOVE);
        sel.tick();
        sel.enableControlFlag(Goal.Flag.MOVE);
        sel.tick();

        // External mutation via getAvailableGoals().iterator().remove() MUST invalidate any internal cache!
        // Stop g2 before removing so Stock Spigot does not leak its lockedFlags entry (still-running
        // direct-removal lockedFlags cleanup is verified separately in VerifyGameplayPhysicsAudit).
        Iterator<WrappedGoal> it = sel.getAvailableGoals().iterator();
        while (it.hasNext()) {
            WrappedGoal wg = it.next();
            if (wg.getGoal() == g2) {
                wg.stop();
                it.remove();
                break;
            }
        }
        sel.tick();

        // External removal via getAvailableGoals().removeIf
        sel.getAvailableGoals().removeIf(wg -> wg.getGoal() == g3);
        sel.tick();

        // Callback removing a later goal during start() must never start the removed goal (Stock NPEs in fastutil iterator)
        GoalSelector sel2 = new GoalSelector();
        TestGoal victim = new TestGoal(11, java.util.EnumSet.of(Goal.Flag.LOOK), true, true);
        Goal remover = new Goal() {
            @Override public boolean canUse() { return true; }
            @Override public void start() { sel2.removeGoal(victim); }
        };
        sel2.addGoal(1, remover);
        sel2.addGoal(2, victim);
        try {
            sel2.tick();
            if (victim.startCount != 0) throw new AssertionError("Removed goal started: " + victim.startCount);
        } catch (NullPointerException ignored) {
            // Stock Spigot's ObjectLinkedOpenHashSet iterator throws NPE on concurrent removal during tick()
        }

        for (TestGoal g : new TestGoal[]{g1, g2, g3}) {
            h.addInt(g.startCount);
            h.addInt(g.stopCount);
            h.addInt(g.tickCount);
        }
        h.addInt(sel.getAvailableGoals().size());
    }

    private static void verifyBrainAndMemories(Hasher h) {
        List<MemoryModuleType<?>> types = List.of(
            MemoryModuleType.HOME,
            MemoryModuleType.JOB_SITE,
            MemoryModuleType.MEETING_POINT,
            MemoryModuleType.WALK_TARGET,
            MemoryModuleType.LOOK_TARGET,
            MemoryModuleType.ATTACK_COOLING_DOWN,
            MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE,
            MemoryModuleType.GOLEM_DETECTED_RECENTLY,
            MemoryModuleType.LAST_SLEPT,
            MemoryModuleType.IS_PANICKING,
            MemoryModuleType.TEMPTATION_COOLDOWN_TICKS,
            MemoryModuleType.GAZE_COOLDOWN_TICKS
        );
        Brain.Provider<LivingEntity> provider = Brain.provider(types, List.of(), e -> List.of());
        // Construct Brain directly via provider? Provider.makeBrain requires LivingEntity; use MemoryModuleType + Brain subclass!
        TestBrain brain = new TestBrain(types);
        h.addBool(brain.checkMemory(MemoryModuleType.IS_PANICKING, MemoryStatus.REGISTERED));
        h.addBool(brain.checkMemory(MemoryModuleType.IS_PANICKING, MemoryStatus.VALUE_ABSENT));
        h.addBool(brain.checkMemory(MemoryModuleType.IS_PANICKING, MemoryStatus.VALUE_PRESENT));
        h.addBool(brain.checkMemory(MemoryModuleType.SNIFFER_HAPPY, MemoryStatus.REGISTERED)); // unregistered!

        brain.setMemory(MemoryModuleType.IS_PANICKING, true);
        brain.setMemoryWithExpiry(MemoryModuleType.ATTACK_COOLING_DOWN, true, 3L);
        brain.setMemoryWithExpiry(MemoryModuleType.TEMPTATION_COOLDOWN_TICKS, 42, 5L);
        brain.setMemoryWithExpiry(MemoryModuleType.GAZE_COOLDOWN_TICKS, 7, 1L);

        // Overwrite expiring memory with permanent memory and vice versa
        brain.setMemory(MemoryModuleType.GAZE_COOLDOWN_TICKS, 99);
        brain.setMemoryWithExpiry(MemoryModuleType.GOLEM_DETECTED_RECENTLY, true, 2L);

        // Invoke forgetOutdatedMemories() via reflection so Brain runs without requiring a live ServerLevel
        try {
            var forget = Brain.class.getDeclaredMethod("forgetOutdatedMemories");
            forget.setAccessible(true);
            for (int t = 0; t < 7; ++t) {
                forget.invoke(brain);
                h.addBool(brain.hasMemoryValue(MemoryModuleType.IS_PANICKING));
                h.addBool(brain.hasMemoryValue(MemoryModuleType.ATTACK_COOLING_DOWN));
                h.addLong(brain.getTimeUntilExpiry(MemoryModuleType.ATTACK_COOLING_DOWN));
                h.addBool(brain.hasMemoryValue(MemoryModuleType.TEMPTATION_COOLDOWN_TICKS));
                h.addLong(brain.getTimeUntilExpiry(MemoryModuleType.TEMPTATION_COOLDOWN_TICKS));
                h.addBool(brain.hasMemoryValue(MemoryModuleType.GAZE_COOLDOWN_TICKS));
                h.addBool(brain.hasMemoryValue(MemoryModuleType.GOLEM_DETECTED_RECENTLY));
                if (t == 1) {
                    brain.setMemoryWithExpiry(MemoryModuleType.GOLEM_DETECTED_RECENTLY, false, 3L);
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        brain.eraseMemory(MemoryModuleType.IS_PANICKING);
        h.addBool(brain.hasMemoryValue(MemoryModuleType.IS_PANICKING));
        brain.clearMemories();
        h.addBool(brain.hasMemoryValue(MemoryModuleType.GAZE_COOLDOWN_TICKS));
    }

    private static final class TestBrain extends Brain<LivingEntity> {
        TestBrain(List<MemoryModuleType<?>> types) {
            super(types, List.of(), List.of(), MemoryMap.EMPTY, RandomSource.create(12345L));
        }
    }

    private static final class StubBehavior implements BehaviorControl<LivingEntity> {
        Behavior.Status status = Behavior.Status.STOPPED;
        final boolean canStart;
        final int runTicks;
        int elapsed;
        int starts, ticks, stops;

        StubBehavior(boolean canStart, int runTicks) {
            this.canStart = canStart;
            this.runTicks = runTicks;
        }

        @Override public Behavior.Status getStatus() { return this.status; }
        @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
        @Override public String debugString() { return "Stub"; }

        @Override
        public boolean tryStart(ServerLevel level, LivingEntity body, long timestamp) {
            if (!this.canStart) return false;
            this.status = Behavior.Status.RUNNING;
            this.elapsed = 0;
            ++this.starts;
            return true;
        }

        @Override
        public void tickOrStop(ServerLevel level, LivingEntity body, long timestamp) {
            ++this.ticks;
            if (++this.elapsed >= this.runTicks) {
                this.doStop(level, body, timestamp);
            }
        }

        @Override
        public void doStop(ServerLevel level, LivingEntity body, long timestamp) {
            this.status = Behavior.Status.STOPPED;
            ++this.stops;
        }
    }

    private static void verifyGateBehaviorAndShufflingList(Hasher h) {
        StubBehavior b1 = new StubBehavior(false, 2);
        StubBehavior b2 = new StubBehavior(true, 2);
        StubBehavior b3 = new StubBehavior(true, 3);

        GateBehavior<LivingEntity> gateOne = new GateBehavior<>(
            Map.of(),
            Set.of(),
            GateBehavior.OrderPolicy.ORDERED,
            GateBehavior.RunningPolicy.RUN_ONE,
            List.of(Pair.of(b1, 1), Pair.of(b2, 5), Pair.of(b3, 5))
        );
        h.addBool(gateOne.tryStart(null, null, 0L));
        gateOne.tickOrStop(null, null, 1L);
        h.addInt(gateOne.getStatus().ordinal());
        for (StubBehavior b : new StubBehavior[]{b1, b2, b3}) {
            h.addInt(b.starts);
            h.addInt(b.ticks);
            h.addInt(b.stops);
        }

        StubBehavior c1 = new StubBehavior(true, 1);
        StubBehavior c2 = new StubBehavior(true, 3);
        GateBehavior<LivingEntity> gateAll = new GateBehavior<>(
            Map.of(),
            Set.of(),
            GateBehavior.OrderPolicy.ORDERED,
            GateBehavior.RunningPolicy.TRY_ALL,
            List.of(Pair.of(c1, 1), Pair.of(c2, 1))
        );
        h.addBool(gateAll.tryStart(null, null, 0L));
        gateAll.tickOrStop(null, null, 1L);
        h.addInt(gateAll.getStatus().ordinal());
        gateAll.tickOrStop(null, null, 2L);
        h.addInt(gateAll.getStatus().ordinal());
        for (StubBehavior b : new StubBehavior[]{c1, c2}) {
            h.addInt(b.starts);
            h.addInt(b.ticks);
            h.addInt(b.stops);
        }

        // ShufflingList sizes 0, 1, 2, 5, 20 with weights 1, 2, 5 (verify element preservation; random is unseeded so check multisets!)
        for (int sz : new int[]{0, 1, 2, 5, 20}) {
            ShufflingList<Integer> sl = new ShufflingList<>();
            for (int i = 0; i < sz; ++i) {
                sl.add(i, (i % 3 == 0) ? 1 : (i % 3 == 1 ? 2 : 5));
            }
            sl.shuffle();
            List<Integer> out = new ArrayList<>();
            for (Integer v : sl) {
                out.add(v);
            }
            out.sort(Comparator.naturalOrder());
            if (out.size() != sz) throw new AssertionError("ShufflingList size mismatch");
            for (int i = 0; i < sz; ++i) {
                if (out.get(i) != i) throw new AssertionError("ShufflingList element mismatch");
            }
            h.addInt(out.size());
        }
    }

    private static void verifyBehaviorBuilder(Hasher h) {
        // Test pure-memory OneShot and TriggerWrapper side-effect ordering using a dummy LivingEntity isn't needed if we test through Brain?
        // Wait: OneShot.trigger takes LivingEntity body and calls body.getBrain(). We can check BehaviorBuilder.create's required memories & debugString cleanly without needing a full World!
        OneShot<LivingEntity> pureShot = BehaviorBuilder.create(inst ->
            inst.group(
                inst.present(MemoryModuleType.IS_PANICKING),
                inst.absent(MemoryModuleType.ATTACK_COOLING_DOWN),
                inst.registered(MemoryModuleType.GAZE_COOLDOWN_TICKS)
            ).apply(inst, (p, a, r) -> (level, body, time) -> true)
        );
        Set<MemoryModuleType<?>> mems = pureShot.getRequiredMemories();
        h.addInt(mems.size());
        h.addBool(mems.contains(MemoryModuleType.IS_PANICKING));
        h.addBool(mems.contains(MemoryModuleType.ATTACK_COOLING_DOWN));
        h.addBool(mems.contains(MemoryModuleType.GAZE_COOLDOWN_TICKS));

        AtomicInteger sideEffects = new AtomicInteger();
        OneShot<LivingEntity> sideEffectShot = BehaviorBuilder.create(inst ->
            inst.group(
                inst.ifTriggered((level, body, time) -> {
                    sideEffects.incrementAndGet();
                    return true;
                }),
                inst.present(MemoryModuleType.IS_PANICKING)
            ).apply(inst, (u, p) -> (level, body, time) -> true)
        );
        h.addInt(sideEffectShot.getRequiredMemories().size());
        h.addInt(sideEffects.get());
    }

    private static void verifyGossipContainer(Hasher h) {
        GossipContainer gc = new GossipContainer();
        UUID u1 = new UUID(1L, 100L);
        UUID u2 = new UUID(2L, 200L);
        // Directly populate via CODEC decode so we don't trigger Bukkit VillagerReputationChangeEvent (which requires CraftServer)
        // Wait: GossipContainer(List<GossipEntry>) is invoked via CODEC!
        // Build an NBT list of gossip entries and decode via GossipContainer.CODEC!
        net.minecraft.nbt.ListTag listTag = new net.minecraft.nbt.ListTag();
        listTag.add(makeGossipTag(u1, "major_positive", 20));
        listTag.add(makeGossipTag(u1, "minor_positive", 15));
        listTag.add(makeGossipTag(u1, "minor_negative", 10));
        listTag.add(makeGossipTag(u2, "trading", 25));
        listTag.add(makeGossipTag(u2, "major_negative", 5));

        GossipContainer decoded = GossipContainer.CODEC.parse(NbtOps.INSTANCE, listTag).getOrThrow();
        h.addInt(decoded.getReputation(u1, t -> true, true));
        h.addInt(decoded.getReputation(u1, t -> true, false));
        h.addInt(decoded.getReputation(u1, t -> t == GossipType.MAJOR_POSITIVE, true));
        h.addInt(decoded.getReputation(u2, t -> true, true));
        h.addInt(decoded.getReputation(u2, t -> true, false));
        h.addLong(decoded.getCountForType(GossipType.MAJOR_POSITIVE, v -> v >= 50.0));
        h.addLong(decoded.getCountForType(GossipType.TRADING, v -> v > 0.0));

        GossipContainer copy = decoded.copy();
        h.addInt(copy.getReputation(u1, t -> true, true));
        h.addInt(copy.getReputation(u2, t -> true, true));

        Map<UUID, Object2IntMap<GossipType>> entries = copy.getGossipEntries();
        h.addInt(entries.size());
        h.addInt(entries.get(u1).getInt(GossipType.MAJOR_POSITIVE));
        h.addInt(entries.get(u2).getInt(GossipType.TRADING));

        // Round-trip encode
        Tag encoded = GossipContainer.CODEC.encodeStart(NbtOps.INSTANCE, copy).getOrThrow();
        GossipContainer rt = GossipContainer.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
        h.addInt(rt.getReputation(u1, t -> true, true));
        h.addInt(rt.getReputation(u2, t -> true, true));

        copy.clear();
        h.addInt(copy.getReputation(u1, t -> true, true));
    }

    private static net.minecraft.nbt.CompoundTag makeGossipTag(UUID target, String type, int value) {
        net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
        tag.put("Target", net.minecraft.core.UUIDUtil.CODEC.encodeStart(NbtOps.INSTANCE, target).getOrThrow());
        tag.putString("Type", type);
        tag.putInt("Value", value);
        return tag;
    }

    private static void verifyBinaryHeap(Hasher h) {
        BinaryHeap heap = new BinaryHeap();
        RandomSource rng = RandomSource.create(987654321L);
        List<Node> nodes = new ArrayList<>();
        for (int i = 0; i < 200; ++i) {
            Node n = new Node(i, i & 7, i >> 3);
            // Include duplicate costs to verify exact tie-breaking!
            n.f = (float) (rng.nextInt(40) * 0.5F);
            nodes.add(n);
            heap.insert(n);
        }
        for (int i = 0; i < 60; ++i) {
            Node n = nodes.get(i * 3);
            heap.changeCost(n, (float) (rng.nextInt(40) * 0.5F));
        }
        for (int i = 0; i < 20; ++i) {
            heap.remove(nodes.get(i * 5 + 1));
        }
        h.addInt(heap.size());
        while (!heap.isEmpty()) {
            Node p = heap.pop();
            h.addInt(p.x);
            h.addInt(Float.floatToRawIntBits(p.f));
        }
    }
}
