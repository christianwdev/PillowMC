import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.SignalGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Compare exact visitor order, early exits and geometric results on both jars. */
public final class VerifyMovement {
    private final MessageDigest digest;
    private VerifyMovement() throws Exception {
        digest = MessageDigest.getInstance("SHA-256");
    }

    private void add(long value) {
        for (int i = 0; i < 8; i++, value >>>= 8) digest.update((byte) value);
    }

    private void walk(Vec3 from, Vec3 to, AABB box, int limit, boolean nested) {
        int[] calls = {0};
        boolean complete = BlockGetter.forEachBlockIntersectedBetween(from, to, box, (pos, step) -> {
            add(pos.asLong());
            add(step);
            if (++calls[0] == 2 && nested) {
                walk(to, from, box.move(from.subtract(to)), 8, false);
                RuntimeException stop = new RuntimeException();
                try {
                    BlockGetter.forEachBlockIntersectedBetween(from, to, box, (p, s) -> { throw stop; });
                    throw new AssertionError("swallowed exception");
                } catch (RuntimeException e) {
                    if (e != stop) throw e;
                }
            }
            return calls[0] != limit;
        });
        add(calls[0]);
        add(complete ? 1 : 0);
    }

    private void signals() {
        var held = new java.util.ArrayList<BlockPos>();
        SignalGetter getter = (SignalGetter) java.lang.reflect.Proxy.newProxyInstance(
            SignalGetter.class.getClassLoader(), new Class<?>[]{SignalGetter.class}, (proxy, method, args) -> {
                if (method.getName().equals("getSignal") || method.getName().equals("getDirectSignal")) {
                    BlockPos pos = (BlockPos) args[0];
                    held.add(pos);
                    add(pos.getX()); add(pos.getY()); add(pos.getZ());
                    add(((Direction) args[1]).ordinal());
                    return pos.hashCode() & 15;
                }
                return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
            });
        for (int i = -512; i < 512; i++) {
            var pos = new BlockPos.MutableBlockPos(i * 1024, i % 320, -i * 31);
            add(getter.getBestNeighborSignal(pos));
            add(getter.getDirectSignalTo(pos));
            pos.set(0, 0, 0);
        }
        for (BlockPos pos : held) {
            add(pos.getX()); add(pos.getY()); add(pos.getZ());
        }
    }

    private void run() {
        signals();
        Random random = new Random(71829);
        VoxelShape slab = Shapes.box(0, 0, 0, 1, 0.5, 1);
        VoxelShape corner = Shapes.or(slab, Shapes.box(0, 0, 0, 0.5, 1, 1));
        VoxelShape[] shapes = {Shapes.block(), slab, corner, Shapes.empty()};
        double[] offsets = {0, -1, 1, -0.125, 1.0E-6, -1.0E-5, 0.875, -2.375};
        for (int i = 0; i < 4096; i++) {
            int x = random.nextInt(-4096, 4097), y = random.nextInt(-64, 321), z = random.nextInt(-4096, 4097);
            Vec3 to = new Vec3(x, y, z);
            Vec3 from = switch (i % 6) {
                case 0 -> to;
                case 1 -> to.add(offsets[(i / 6) % offsets.length], 0, 0);
                case 2 -> to.add(-1, 1, -1);
                default -> to.add(random.nextDouble() * 5 - 2, random.nextDouble() - 0.5, i % 17 == 0 ? 100 : -0.4);
            };
            double radius = i % 97 == 0 ? 6 : i % 2 == 0 ? 0.5 : 0.45;
            AABB box = new AABB(x-radius, y, z-radius, x+radius, y+1.8, z+radius);
            walk(from, to, box, i % 3 == 0 ? i % 7 + 1 : 0, i % 13 == 0);
            VoxelShape shape = shapes[i % shapes.length].move(new BlockPos(x, y, z));
            shape.forAllBoxes((a,b,c,d,e,f) -> {
                for (double v : new double[]{a,b,c,d,e,f}) add(Double.doubleToRawLongBits(v));
            });
            for (double offset : offsets) {
                AABB moving = box.move(offset, offset, offset);
                add(Shapes.joinIsNotEmpty(shape, Shapes.create(moving), BooleanOp.AND) ? 1 : 0);
                for (Direction.Axis axis : Direction.Axis.values()) {
                    for (double distance : new double[]{-2, 0, 1.0E-8, 2})
                        add(Double.doubleToRawLongBits(shape.collide(axis, moving, distance)));
                }
            }
        }
        // Exercise simultaneous cache misses and replacement without invalidating existing shapes.
        IntStream.range(0, 8192).parallel().forEach(i -> {
            int x = (i % 513 - 256) * 1024;
            VoxelShape a = Shapes.block().move(new BlockPos(x, 4, -x));
            VoxelShape b = Shapes.block().move(new BlockPos(-x, 4, x));
            if (a == b || a.min(Direction.Axis.X) != x || a.max(Direction.Axis.Z) != 1.0 - x ||
                    b.max(Direction.Axis.X) != 1.0 - x) throw new AssertionError("coordinate alias");
        });
        System.out.println("MOVEMENT_OK " + HexFormat.of().formatHex(digest.digest()));
    }

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        try { new VerifyMovement().run(); }
        finally { net.minecraft.util.Util.shutdownExecutors(); }
    }
}
