package dev.pillowmc.api.event.player;

import com.google.common.base.Preconditions;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * Called on the primary server thread when an eligible player is about to pick up
 * an {@link ExperienceOrb}, before pickup cooldown, animation, Mending repair,
 * experience grant, or orb removal take place.
 *
 * <p>Cancelling this event leaves the orb untouched in the world and skips all
 * pickup side effects.
 */
public final class PlayerPickupExperienceEvent extends PlayerEvent implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final ExperienceOrb experienceOrb;
    private boolean cancelled;

    public PlayerPickupExperienceEvent(@NotNull Player player, @NotNull ExperienceOrb experienceOrb) {
        super(player);
        Preconditions.checkArgument(experienceOrb != null, "experienceOrb cannot be null");
        this.experienceOrb = experienceOrb;
    }

    /**
     * Gets the experience orb being picked up.
     *
     * @return experience orb
     */
    @NotNull
    public ExperienceOrb getExperienceOrb() {
        return this.experienceOrb;
    }

    @Override
    public boolean isCancelled() {
        return this.cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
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
