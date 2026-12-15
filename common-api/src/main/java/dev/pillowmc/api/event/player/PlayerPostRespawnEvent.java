package dev.pillowmc.api.event.player;

import com.google.common.base.Preconditions;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.jetbrains.annotations.NotNull;

/**
 * Called on the primary server thread after a player has completed a genuine respawn,
 * has been placed at their destination location, has had player state synchronized,
 * and after any cross-world {@link org.bukkit.event.player.PlayerChangedWorldEvent} has fired.
 *
 * <p>Unlike {@link PlayerRespawnEvent}, plugins listening to this event can safely inspect
 * the player's live post-respawn location, apply potion effects, or perform follow-up
 * teleports without scheduling a 1-tick delayed task.
 *
 * <p>This event is never fired for ordinary cross-world teleports.
 */
public final class PlayerPostRespawnEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Location respawnedLocation;
    private final PlayerRespawnEvent.RespawnReason respawnReason;
    private final boolean isBedSpawn;
    private final boolean isAnchorSpawn;

    public PlayerPostRespawnEvent(
            @NotNull Player player,
            @NotNull Location respawnedLocation,
            @NotNull PlayerRespawnEvent.RespawnReason respawnReason,
            boolean isBedSpawn,
            boolean isAnchorSpawn
    ) {
        super(player);
        Preconditions.checkArgument(respawnedLocation != null, "respawnedLocation cannot be null");
        Preconditions.checkArgument(respawnReason != null, "respawnReason cannot be null");
        this.respawnedLocation = respawnedLocation.clone();
        this.respawnReason = respawnReason;
        this.isBedSpawn = isBedSpawn;
        this.isAnchorSpawn = isAnchorSpawn;
    }

    /**
     * Gets a defensive copy of the location where the player respawned.
     *
     * @return copy of the respawned location
     */
    @NotNull
    public Location getRespawnedLocation() {
        return this.respawnedLocation.clone();
    }

    /**
     * Gets the reason this respawn occurred.
     *
     * @return respawn reason
     */
    @NotNull
    public PlayerRespawnEvent.RespawnReason getRespawnReason() {
        return this.respawnReason;
    }

    /**
     * Gets whether this respawn used the player's bed spawn point.
     *
     * @return {@code true} if respawned at a bed
     */
    public boolean isBedSpawn() {
        return this.isBedSpawn;
    }

    /**
     * Gets whether this respawn used the player's respawn anchor.
     *
     * @return {@code true} if respawned at a respawn anchor
     */
    public boolean isAnchorSpawn() {
        return this.isAnchorSpawn;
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
