package dev.pillowmc.api.event.server;

import org.bukkit.event.HandlerList;
import org.bukkit.event.server.ServerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * Called on the primary server thread at the start of each active server tick,
 * immediately after the monotonic tick counter increments and before world
 * simulation or scheduled tasks execute.
 *
 * <p>This event is not fired while the server is paused in empty-server idle mode.
 * When no listeners are registered, PillowMC skips event allocation completely.
 */
public final class ServerTickStartEvent extends ServerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final int tickNumber;

    public ServerTickStartEvent(int tickNumber) {
        super(false);
        this.tickNumber = tickNumber;
    }

    /**
     * Gets the monotonic server tick number for the tick that is starting.
     *
     * @return current tick number
     */
    public int getTickNumber() {
        return this.tickNumber;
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
