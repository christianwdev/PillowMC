import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ProtoChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

/** Run the same mixed sequences with the stock and patched tick containers. */
public final class VerifyTickQueues {
    private final MessageDigest digest = MessageDigest.getInstance("SHA-256");
    private final Random random = new Random(19467);
    private final String[] types = {"water", new String("water"), "lava"};
    private int callbacks;

    private VerifyTickQueues() throws Exception {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        new VerifyTickQueues().run();
    }

    private void record(Object value) {
        digest.update((value + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private ScheduledTick<String> next(int i) {
        return new ScheduledTick<>(types[random.nextInt(types.length)],
                new BlockPos(random.nextInt(12), -32, random.nextInt(8)), random.nextInt(4),
                TickPriority.values()[random.nextInt(TickPriority.values().length)], i % 5);
    }

    private void run() {
        for (int pass = 0; pass < 100; pass++) {
            var proto = new ProtoChunkTicks<String>();
            var empty = new LevelChunkTicks<String>();
            if (proto.hasScheduledTick(BlockPos.ZERO, types[0]) || empty.hasScheduledTick(BlockPos.ZERO, types[0])
                    || empty.peek() != null || empty.poll() != null || empty.getAll().count() != 0)
                throw new AssertionError("Nonempty initial queue");
            empty.removeIf(t -> { throw new AssertionError("Empty removal"); });
            for (int i = 0; i < pass * 3; i++) {
                var tick = next(i);
                proto.schedule(tick);
                proto.schedule(tick);
                if (!proto.hasScheduledTick(tick.pos(), tick.type())) throw new AssertionError("Missing tick");
            }
            var saved = proto.scheduledTicks();
            if (!ProtoChunkTicks.load(saved).pack(60).equals(saved)) throw new AssertionError("Proto round trip");
            record(saved);
            var queue = pass % 3 == 0 ? empty : new LevelChunkTicks<>(saved);
            queue.setOnTickAdded((q, tick) -> {
                if (q != queue) throw new AssertionError("Callback owner");
                callbacks++;
                record(tick);
            });
            record(queue.count());
            record(queue.pack(60));
            queue.unpack(60);
            queue.unpack(61);
            for (int i = 0; i < 500; i++) {
                var tick = next(i);
                record(queue.hasScheduledTick(tick.pos(), tick.type()));
                switch (random.nextInt(12)) {
                    case 0 -> queue.removeIf(t -> t.pos().getX() == tick.pos().getX());
                    case 1, 2 -> record(queue.poll());
                    case 3 -> record(queue.peek());
                    case 4 -> record(queue.count());
                    default -> queue.schedule(tick);
                }
            }
            record(queue.getAll().toList());
            record(queue.pack(77));
            while (queue.peek() != null) record(queue.poll());
            if (queue.count() != 0) throw new AssertionError("Failed to drain");
            for (var type : types) queue.schedule(new ScheduledTick<>(type, BlockPos.ZERO, 0, TickPriority.NORMAL, 0));
            if (queue.count() != types.length) throw new AssertionError("Identity or reuse");
        }
        verifyLevelTicks();
        System.out.println("TICK_QUEUES_OK " + callbacks + " " + HexFormat.of().formatHex(digest.digest()));
    }

    private void verifyLevelTicks() {
        var levelTicks = new LevelTicks<String>(chunkKey -> (chunkKey & 3L) != 3L);
        var chunks = new ChunkPos[]{new ChunkPos(0, 0), new ChunkPos(1, 0), new ChunkPos(0, 1), new ChunkPos(-1, -1)};
        for (ChunkPos cp : chunks) {
            levelTicks.addContainer(cp, new LevelChunkTicks<>());
        }
        // Empty tick must be a clean no-op
        levelTicks.tick(0L, 64, (pos, type) -> { throw new AssertionError("Unexpected tick on empty LevelTicks"); });

        long order = 0L;
        for (long t = 1L; t <= 40L; t++) {
            // Alternate single-container and multi-container ticks, plus identity-distinct types at same pos
            int chunkCount = (t % 3 == 0) ? 1 : chunks.length;
            for (int c = 0; c < chunkCount; c++) {
                ChunkPos cp = chunks[c];
                int n = 1 + random.nextInt(5);
                for (int i = 0; i < n; i++) {
                    BlockPos bp = new BlockPos(cp.getMinBlockX() + random.nextInt(4), 64 + random.nextInt(2), cp.getMinBlockZ() + random.nextInt(4));
                    String type = types[random.nextInt(types.length)];
                    long trigger = t + random.nextInt(3);
                    TickPriority prio = TickPriority.values()[random.nextInt(TickPriority.values().length)];
                    levelTicks.schedule(new ScheduledTick<>(type, bp, trigger, prio, order++));
                    record(levelTicks.hasScheduledTick(bp, type));
                }
            }
            final long curTick = t;
            int maxToRun = (t % 5 == 0) ? 3 : 64;
            int[] ran = {0};
            long[] nextOrder = {order};
            levelTicks.tick(curTick, maxToRun, (pos, type) -> {
                ran[0]++;
                record(pos.asLong());
                record(type);
                record(levelTicks.willTickThisTick(pos, type));
                record(levelTicks.willTickThisTick(pos, types[0]));
                record(levelTicks.willTickThisTick(pos, types[1]));
                record(levelTicks.hasScheduledTick(pos, type));
                // Re-schedule some ticks during execution (exercises active container retention vs idle release)
                if ((ran[0] & 3) == 1) {
                    levelTicks.schedule(new ScheduledTick<>(type, pos, curTick + 1L, TickPriority.HIGH, nextOrder[0]++));
                }
            });
            order = nextOrder[0];
            record(levelTicks.count());
            if (t == 20L) {
                levelTicks.clearArea(new BoundingBox(0, 60, 0, 15, 70, 15));
                record(levelTicks.count());
            } else if (t == 30L) {
                levelTicks.copyArea(new BoundingBox(0, 60, 0, 15, 70, 15), new Vec3i(16, 0, 0));
                record(levelTicks.count());
            }
        }
        // Drain completely and re-schedule after idle release
        for (long t = 41L; t <= 50L; t++) {
            levelTicks.tick(t, 256, (pos, type) -> {
                record(pos.asLong());
                record(type);
            });
        }
        BlockPos reuse = new BlockPos(2, 65, 2);
        for (String type : types) {
            levelTicks.schedule(new ScheduledTick<>(type, reuse, 60L, TickPriority.NORMAL, order++));
        }
        int[] afterReuse = {0};
        levelTicks.tick(60L, 64, (pos, type) -> {
            afterReuse[0]++;
            record(pos.asLong());
            record(type);
        });
        if (afterReuse[0] != types.length) throw new AssertionError("LevelTicks reuse mismatch: " + afterReuse[0]);
    }
}
