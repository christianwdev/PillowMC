import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Standalone checks against a built server, including concurrent generation claims. */
public final class VerifyParallelGeneration {
    private static final int WORKERS = 8;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            int states = 0;
            for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
                checkShape(state.getBlockSupportShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
                checkShape(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
                VoxelShape shape = state.getOcclusionShape();
                for (Direction face : Direction.values()) {
                    VoxelShape expected = shape.isEmpty() ? Shapes.empty()
                            : Block.isShapeFullBlock(shape) ? Shapes.block() : shape.getFaceShape(face);
                    if (state.getFaceOcclusionShape(face) != expected) throw new AssertionError("Occlusion " + state + face);
                    for (var type : net.minecraft.world.level.block.SupportType.values()) {
                        boolean direct = type.isSupporting(state, EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face);
                        if (direct != state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face, type))
                            throw new AssertionError("Support " + state + face + type);
                    }
                }
                states++;
            }
            // Race the first population of each face on a nontrivial shape.
            VoxelShape cold = Shapes.or(Shapes.box(0,0,0,0.5,1,0.25), Shapes.box(0,0,0,1,0.5,1));
            var faces = new java.util.concurrent.atomic.AtomicReferenceArray<VoxelShape>(6);
            java.util.stream.IntStream.range(0, 4096).parallel().forEach(i -> {
                Direction face = Direction.values()[i % 6];
                VoxelShape got = cold.getFaceShape(face);
                faces.compareAndSet(face.ordinal(), null, got);
                if (got != faces.get(face.ordinal())) throw new AssertionError("Racing face " + face);
            });
            checkRowScans();
            checkClaims();
            System.out.println("Verified support and collision shapes for " + states
                    + " states, 1000 claim cycles and all generation stages with " + WORKERS + " workers");
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void checkRowScans() throws Exception {
        // Use a 9-entry palette so BlockScanUtils's 4-bit PackedRows scan path is exercised (2..8 entries use CompactLinear 1..3-bit).
        var palette = java.util.List.of(Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                Blocks.DIRT.defaultBlockState(), Blocks.WATER.defaultBlockState(),
                Blocks.SAND.defaultBlockState(), Blocks.GRAVEL.defaultBlockState(),
                Blocks.OAK_LOG.defaultBlockState(), Blocks.COBBLESTONE.defaultBlockState(),
                Blocks.GRANITE.defaultBlockState());
        var strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        var raw = new long[256];
        for (int i = 0; i < 4096; i++) {
            int id = (i ^ (i >> 4) ^ (i >> 8)) & 3;
            raw[i >> 4] |= (long) id << ((i & 15) * 4);
        }
        var states = PalettedContainer.unpackDirect(strategy, palette, raw);
        if (states.packedRows() == null) throw new AssertionError("Expected row dictionary");
        var section = new LevelChunkSection(states, null);
        BlockPos origin = new BlockPos(-48, -64, 160);
        Class<?> scanUtilsClass = null;
        Class<?> consumerClass = null;
        Method findInSection = null;
        Method abortIfMethod = null;
        try {
            scanUtilsClass = Class.forName("net.minecraft.world.level.blockscan.BlockScanUtils");
            consumerClass = Class.forName("net.minecraft.world.level.blockscan.BlockStateConsumer");
            findInSection = scanUtilsClass.getMethod("findBlocksInSection",
                    LevelChunkSection.class, BlockPos.class,
                    int.class, int.class, int.class, int.class, int.class, int.class,
                    java.util.function.Predicate.class, consumerClass);
            abortIfMethod = Class.forName("net.minecraft.util.Continuation").getMethod("abortIf", boolean.class);
        } catch (ClassNotFoundException ignored) {
            // MC 26.2 does not have BlockScanUtils / Continuation
        }
        for (boolean changed : new boolean[]{false, true}) {
            if (changed) {
                section.setBlockState(3, 2, 1, Blocks.STONE.defaultBlockState());
                if (states.packedRows() != null) throw new AssertionError("Row edit did not expand");
            }
            if (findInSection == null) continue;
            final Method abortIf = abortIfMethod;
            for (int mask = 0; mask < 16; mask++) {
                int selected = mask;
                java.util.function.Predicate<BlockState> match = state -> (selected & (1 << palette.indexOf(state))) != 0;
                var expected = new ArrayList<BlockPos>();
                for (int y = 2; y <= 14; y++) for (int z = 1; z <= 15; z++) for (int x = 3; x <= 13; x++) {
                    if (match.test(section.getBlockState(x,y,z))) expected.add(origin.offset(x,y,z));
                }
                for (int limit : new int[]{7,4097}) {
                    int[] seen = {0};
                    Object consumer = java.lang.reflect.Proxy.newProxyInstance(
                            consumerClass.getClassLoader(),
                            new Class<?>[]{consumerClass},
                            (proxy, method, args) -> {
                                if (args != null && args.length == 2 && args[0] instanceof BlockPos pos && args[1] instanceof BlockState state) {
                                    if (!expected.get(seen[0]++).equals(pos) || state != section.getBlockState(
                                            pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15))
                                        throw new AssertionError("Incorrect row traversal");
                                    return abortIf.invoke(null, seen[0] == limit);
                                }
                                return null;
                            });
                    boolean stopped = (Boolean) findInSection.invoke(null, section, origin, 3, 2, 1, 13, 14, 15, match, consumer);
                    if (stopped != (expected.size() >= limit) || seen[0] != Math.min(limit, expected.size()))
                        throw new AssertionError("Scan termination");
                }
            }
        }
    }

    private static void checkShape(VoxelShape shape) {
        checkFull(shape);
        for (Direction face : Direction.values()) checkFull(shape.getFaceShape(face));
    }

    private static void checkFull(VoxelShape shape) {
        boolean expected = !Shapes.joinIsNotEmpty(Shapes.block(), shape, BooleanOp.NOT_SAME);
        if (Block.isShapeFullBlock(shape) != expected) throw new AssertionError("Shape mismatch " + shape);
    }

    private static final class Holder extends GenerationChunkHolder {
        int dependencies;
        CompletableFuture<?> pending = CompletableFuture.completedFuture(null);

        Holder() { super(new ChunkPos(0, 0)); }
        @Override public int getTicketLevel() { return 31; }
        @Override public int getQueueLevel() { return 31; }

        @Override protected void addSaveDependency(CompletableFuture<?> next) {
            if (!pending.isDone() || next.isDone()) throw new AssertionError("Save dependency replaced");
            pending = next;
            dependencies++;
        }
    }

    private static void checkClaims() throws Exception {
        Holder holder = new Holder();
        CyclicBarrier start = new CyclicBarrier(WORKERS);
        Method bump = GenerationChunkHolder.class.getDeclaredMethod("acquireStatusBump", ChunkStatus.class);
        bump.setAccessible(true);
        try (var pool = Executors.newFixedThreadPool(WORKERS)) {
            var claims = new ArrayList<Future<?>>();
            for (int id = 0; id < WORKERS; id++) {
                boolean last = id == 0;
                claims.add(pool.submit(() -> {
                    for (int round = 1; round <= 1000; round++) {
                        holder.increaseGenerationRefCount();
                        start.await(10, TimeUnit.SECONDS);
                        if (!last) holder.decreaseGenerationRefCount();
                        start.await(10, TimeUnit.SECONDS);
                        if (last) {
                            if (holder.dependencies != round || holder.pending.isDone()) throw new AssertionError("Early save");
                            holder.decreaseGenerationRefCount();
                            if (!holder.pending.isDone()) throw new AssertionError("Lost save");
                        }
                        start.await(10, TimeUnit.SECONDS);
                    }
                    return null;
                }));
            }
            for (Future<?> claim : claims) claim.get();
            for (ChunkStatus status : ChunkStatus.getStatusList()) {
                var attempts = new ArrayList<Future<Boolean>>();
                for (int i = 0; i < WORKERS; i++) {
                    attempts.add(pool.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return (Boolean) bump.invoke(holder, status);
                    }));
                }
                int owners = 0;
                for (var attempt : attempts) if (attempt.get()) owners++;
                if (owners != 1) throw new AssertionError("Stage owners " + owners + " for " + status);
                if ((Boolean) bump.invoke(holder, ChunkStatus.EMPTY)) throw new AssertionError("Repeated earlier stage");
            }
        }
    }
}
