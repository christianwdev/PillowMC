import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.lighting.LeveledPriorityQueue;

/** Differential Stock-vs-Pillow parity verifier for M11 multiplayer scaling primitives (ChunkTrackingView, LeveledPriorityQueue, TicketStorage). */
public final class VerifyMultiplayerScaling {

    private static final MessageDigest SHA = initSha();

    private static MessageDigest initSha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void mixInt(int v) {
        SHA.update((byte) (v >>> 24));
        SHA.update((byte) (v >>> 16));
        SHA.update((byte) (v >>> 8));
        SHA.update((byte) v);
    }

    private static void mixLong(long v) {
        for (int s = 56; s >= 0; s -= 8) {
            SHA.update((byte) (v >>> s));
        }
    }

    private static void mixBool(boolean v) {
        SHA.update((byte) (v ? 1 : 0));
    }

    private static void check(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        verifyChunkTrackingView();
        verifyLeveledPriorityQueue();
        verifyTicketStorage();

        String hex = HexFormat.of().formatHex(SHA.digest());
        System.out.println("MULTIPLAYER_SCALING_OK " + hex);
    }

    private static void verifyChunkTrackingView() {
        int[][] cases = {
            // cx0, cz0, vd0, cx1, cz1, vd1
            {0, 0, 2, 1, 0, 2},
            {0, 0, 2, 1, 1, 2},
            {0, 0, 6, 1, 0, 6},
            {0, 0, 10, -2, 3, 10},
            {-50, 75, 12, -49, 74, 12},
            {1000, -2000, 16, 1003, -1997, 16},
            {0, 0, 32, 1, 0, 32},
            {0, 0, 32, 0, -1, 32},
            {5, 5, 10, 5, 5, 6},      // shrink radius
            {5, 5, 6, 5, 5, 12},      // grow radius
            {5, 5, 8, 8, 9, 5},       // shift + shrink
            {0, 0, 4, 20, 20, 4},     // disjoint
            {0, 0, 4, 9, 0, 4},       // touching bounding box, disjoint circles
            {0, 0, 1, 0, 1, 1},       // tiny radius 1
            {0, 0, 0, 0, 0, 4},       // vd0 == 0
            {0, 0, 4, 0, 0, 4},       // identical
        };

        for (int[] c : cases) {
            ChunkTrackingView from = ChunkTrackingView.of(new ChunkPos(c[0], c[1]), c[2]);
            ChunkTrackingView to = ChunkTrackingView.of(new ChunkPos(c[3], c[4]), c[5]);
            List<Long> events = new ArrayList<>();
            ChunkTrackingView.difference(from, to,
                pos -> {
                    check(to.contains(pos) && !from.contains(pos), "enter must be in to and not from: " + pos);
                    events.add((pos.pack() << 1) | 1L);
                },
                pos -> {
                    check(from.contains(pos) && !to.contains(pos), "leave must be in from and not to: " + pos);
                    events.add(pos.pack() << 1);
                }
            );
            mixInt(events.size());
            for (long ev : events) {
                mixLong(ev);
            }
        }

        // Also test EMPTY <-> Positioned
        ChunkTrackingView posView = ChunkTrackingView.of(new ChunkPos(-3, 7), 5);
        ChunkTrackingView.difference(ChunkTrackingView.EMPTY, posView, p -> mixLong(p.pack()), p -> { throw new AssertionError("unexpected leave"); });
        ChunkTrackingView.difference(posView, ChunkTrackingView.EMPTY, p -> { throw new AssertionError("unexpected enter"); }, p -> mixLong(p.pack()));
    }

    private static void verifyLeveledPriorityQueue() {
        for (int levelCount : new int[]{16, 35, 64, 70}) {
            LeveledPriorityQueue q = new LeveledPriorityQueue(levelCount, 16);
            check(q.isEmpty(), "initial empty");

            // Enqueue across various levels including boundaries 0 and levelCount-1
            for (int i = 0; i < 200; i++) {
                int lvl = (i * 13 + 7) % levelCount;
                q.enqueue(ChunkPos.pack(i, -i), lvl);
            }
            check(!q.isEmpty(), "non-empty after enqueue");

            // Dequeue specific nodes from lowest and middle levels
            for (int i = 0; i < 60; i += 3) {
                int lvl = (i * 13 + 7) % levelCount;
                q.dequeue(ChunkPos.pack(i, -i), lvl, levelCount);
            }

            // Drain all remaining elements and mix exact pop order
            int popped = 0;
            while (!q.isEmpty()) {
                mixLong(q.removeFirstLong());
                popped++;
            }
            check(popped == 180, "expected 180 remaining popped, got " + popped);
            check(q.isEmpty(), "empty after drain");

            // Test upperBound clamping on dequeue
            q.enqueue(101L, 2);
            q.enqueue(102L, 10);
            q.dequeue(101L, 2, 8); // upperBound=8 < 10 -> firstQueuedLevel becomes 8
            q.enqueue(103L, 5);
            mixLong(q.removeFirstLong());
            mixLong(q.removeFirstLong());
            check(q.isEmpty(), "empty after upperBound drain");
        }
    }

    private static void verifyTicketStorage() {
        TicketStorage ts = new TicketStorage();
        check(!ts.hasTickets(), "fresh empty");
        check(!ts.shouldKeepDimensionActive(), "fresh inactive");

        long c1 = ChunkPos.pack(1, 2);
        long c2 = ChunkPos.pack(-5, 9);
        long c3 = ChunkPos.pack(10, -10);

        // Add permanent forced ticket (keeps dimension active)
        check(ts.addTicket(c1, new Ticket(TicketType.FORCED, 31)), "add forced");
        check(ts.shouldKeepDimensionActive(), "forced keeps active");
        check(ts.getForceLoadedChunks().contains(c1), "forced set contains c1");
        // Duplicate returns false
        check(!ts.addTicket(c1, new Ticket(TicketType.FORCED, 31)), "dup forced returns false");

        // Add non-forced player loading ticket + expiring unknown ticket
        check(ts.addTicket(c2, new Ticket(TicketType.PLAYER_LOADING, 31)), "add player loading");
        check(ts.addTicket(c2, new Ticket(TicketType.UNKNOWN, 33)), "add unknown expiring");
        check(ts.addTicket(c3, new Ticket(TicketType.PORTAL, 30)), "add portal expiring+active");
        check(ts.shouldKeepDimensionActive(), "still active");
        mixInt(ts.getTicketLevelAt(c1, false));
        mixInt(ts.getTicketLevelAt(c2, false));
        mixInt(ts.getTicketLevelAt(c3, false));

        // Remove forced ticket -> portal still keeps dimension active!
        check(ts.removeTicket(c1, new Ticket(TicketType.FORCED, 31)), "remove forced");
        check(!ts.getForceLoadedChunks().contains(c1), "forced set updated");
        check(ts.shouldKeepDimensionActive(), "portal still keeps active");

        // Remove portal via removeTicketIf -> dimension now inactive!
        ts.removeTicketIf((t, k) -> t.getType() == TicketType.PORTAL, null);
        check(!ts.shouldKeepDimensionActive(), "inactive after portal removed");
        mixBool(ts.shouldKeepDimensionActive());

        // Deactivate and reactivate
        ts.deactivateTicketsOnClosing();
        check(ts.getTickets(c2).size() == 1 && ts.getTickets(c2).get(0).getType() == TicketType.UNKNOWN, "unknown stays on deactivate");
        ts.activateAllDeactivatedTickets();
        check(ts.getTickets(c2).size() == 2, "reactivated player loading");
        mixInt(ts.getTickets(c2).size());
    }
}
