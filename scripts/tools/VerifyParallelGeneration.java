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
                states++;
            }
            checkClaims();
            System.out.println("Verified support and collision shapes for " + states
                    + " states, 1000 claim cycles and all generation stages with " + WORKERS + " workers");
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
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
