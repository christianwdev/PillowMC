import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.ticks.LevelChunkTicks;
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
        System.out.println("TICK_QUEUES_OK " + callbacks + " " + HexFormat.of().formatHex(digest.digest()));
    }
}
