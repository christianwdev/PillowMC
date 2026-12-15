package dev.pillowmc.api.event.server;

import org.bukkit.event.HandlerList;
import org.bukkit.event.server.ServerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * Called on the primary server thread at the end of each completed active server tick,
 * after world simulation and autosave work finish.
 *
 * <p>This event is not fired while the server is paused in empty-server idle mode,
 * nor if a tick terminates abnormally. When no listeners are registered, PillowMC
 * skips event allocation completely.
 */
public final class ServerTickEndEvent extends ServerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final int tickNumber;
    private final double tickDuration;
    private final long timeRemaining;

    public ServerTickEndEvent(int tickNumber, double tickDuration, long timeRemaining) {
        super(false);
        this.tickNumber = tickNumber;
        this.tickDuration = tickDuration;
        this.timeRemaining = timeRemaining;
    }

    /**
     * Gets the monotonic server tick number for the tick that just finished.
     *
     * @return completed tick number
     */
    public int getTickNumber() {
        return this.tickNumber;
    }

    /**
     * Gets the duration of the completed tick in milliseconds.
     *
     * @return tick duration in milliseconds
     */
    public double getTickDuration() {
        return this.tickDuration;
    }

    /**
     * Gets the remaining time budget in nanoseconds until the next tick deadline.
     *
     * <p>A negative value indicates that the tick overran its target budget.
     *
     * @return remaining time in nanoseconds (may be negative)
     */
    public long getTimeRemaining() {
        return this.timeRemaining;
    }

    @NotNull
    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    @NotNull
    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
