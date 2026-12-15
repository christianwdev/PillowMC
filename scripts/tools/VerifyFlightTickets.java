import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.TicketStorage;
import org.spigotmc.AsyncCatcher;

/** Standalone regression for rapid view changes while the ticket dispatcher is busy. */
public final class VerifyFlightTickets {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        AsyncCatcher.enabled = false;
        try {
            FlightManager.verify();
        } finally {
            AsyncCatcher.enabled = true;
            net.minecraft.util.Util.shutdownExecutors();
        }
    }
}

final class FlightManager extends DistanceManager {
    private final Object tracker;

    private FlightManager(TicketStorage storage, Executor dispatcher) throws Exception {
        super(storage, dispatcher, Runnable::run);
        var field = DistanceManager.class.getDeclaredField("playerTicketManager");
        field.setAccessible(true);
        tracker = field.get(this);
        updatePlayerTickets(2);
    }

    // Run the distance graph without a world, chunk generation or actual player entities.
    private void update() throws Exception {
        var method = tracker.getClass().getDeclaredMethod("runAllUpdates");
        method.setAccessible(true);
        method.invoke(tracker);
    }

    private static boolean loaded(TicketStorage storage, SectionPos pos) {
        return storage.getTickets((((long) pos.x()) & 4294967295L) | ((((long) pos.z()) & 4294967295L) << 32)).stream()
                .anyMatch(ticket -> ticket.getType() == TicketType.PLAYER_LOADING);
    }

    static void verify() throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var storage = new TicketStorage();
        var test = new FlightManager(storage, queue::add);
        SectionPos home = SectionPos.of(-1, 0, 0);
        SectionPos away = SectionPos.of(6, 0, 0);
        test.addPlayer(home, null);
        test.update();
        while (!queue.isEmpty()) queue.remove().run();
        if (!loaded(storage, home)) throw new AssertionError("Initial ticket missing");

        // Depart and return before the dispatcher processes either move.
        test.removePlayer(home, null);
        test.addPlayer(away, null);
        test.update();
        test.removePlayer(away, null);
        test.addPlayer(home, null);
        test.update();
        while (!queue.isEmpty()) queue.remove().run();
        if (!loaded(storage, home)) throw new AssertionError("Return lost the player loading ticket");
        if (loaded(storage, away)) throw new AssertionError("Abandoned ticket");
        test.removePlayer(home, null);
        test.update();
        while (!queue.isEmpty()) queue.remove().run();
        if (loaded(storage, home)) throw new AssertionError("Departure leaked a ticket");
        System.out.println("Verified loading tickets on rapid departure, return and disconnect");
    }

    @Override protected boolean isChunkToRemove(long key) { return false; }
    @Override protected ChunkHolder getChunk(long key) { return null; }
    @Override protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder chunk, int oldLevel) {
        throw new AssertionError();
    }
}
