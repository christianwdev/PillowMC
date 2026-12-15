package dev.pillowmc.api;

import com.google.common.base.Preconditions;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.Bukkit;
import org.jetbrains.annotations.NotNull;

/**
 * Runtime metadata and capability discovery for PillowMC servers.
 *
 * <p>Plugins can use this class to check for staged PillowMC developer features across
 * Minecraft versions without relying on reflection or spoofed fork markers.
 *
 * <p>All read methods on this class are thread-safe.
 */
public final class PillowApi {

    /** Core PillowMC zero-boilerplate Bukkit/Spigot developer API extensions. */
    public static final String FEATURE_DEVELOPER_API = "developer-api";

    /** Paper-compatible async chunk loading, async teleportation, and TPS/tick APIs. */
    public static final String FEATURE_PAPER_ASYNC = "paper-async";

    /** Bounded, transactional binary ItemStack and PersistentDataContainer serialization. */
    public static final String FEATURE_BINARY_SERIALIZATION = "binary-serialization";

    /** Zero-steady-state-overhead PillowMC lifecycle and player DX events. */
    public static final String FEATURE_DX_EVENTS = "dx-events";

    private static final AtomicReference<Set<String>> REGISTERED_FEATURES = new AtomicReference<>();

    private PillowApi() {
    }

    /**
     * Initializes the immutable set of supported PillowMC features during server startup.
     *
     * <p>This method is intended for internal server bootstrap use only. Subsequent calls
     * after initial registration are ignored.
     *
     * @param features non-null collection of feature identifiers supported by this runtime
     * @return {@code true} if this call performed initial registration, {@code false} if already initialized
     */
    public static boolean registerServerFeatures(@NotNull Set<String> features) {
        Preconditions.checkArgument(features != null, "features cannot be null");
        Set<String> normalized = new LinkedHashSet<>(features.size());
        for (String feature : features) {
            if (feature != null && !feature.isEmpty()) {
                normalized.add(feature);
            }
        }
        return REGISTERED_FEATURES.compareAndSet(null, Collections.unmodifiableSet(normalized));
    }

    /**
     * Returns an unmodifiable set of PillowMC feature identifiers active on this server.
     *
     * @return unmodifiable set of supported feature identifiers
     */
    @NotNull
    public static Set<String> getSupportedFeatures() {
        Set<String> features = REGISTERED_FEATURES.get();
        return features != null ? features : Collections.emptySet();
    }

    /**
     * Checks whether a specific PillowMC feature identifier is supported by this server build.
     *
     * @param feature feature identifier (for example {@link #FEATURE_DEVELOPER_API})
     * @return {@code true} if the feature is active on this server
     */
    public static boolean isFeatureSupported(@NotNull String feature) {
        Preconditions.checkArgument(feature != null, "feature cannot be null");
        return getSupportedFeatures().contains(feature);
    }

    /**
     * Returns the underlying Minecraft version string reported by the active server (e.g. {@code "26.3"}).
     *
     * @return Minecraft version string
     * @throws IllegalStateException if no Bukkit server is currently initialized
     */
    @NotNull
    public static String getMinecraftVersion() {
        if (Bukkit.getServer() == null) {
            throw new IllegalStateException("Bukkit server is not initialized");
        }
        return Bukkit.getMinecraftVersion();
    }
}
