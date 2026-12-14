package org.spigotmc;

import java.io.File;
import java.io.IOException;
import java.util.logging.Level;
import java.util.zip.Deflater;
import net.minecraft.util.FastDeflater;
import org.bukkit.Bukkit;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Central configuration for PillowMC ({@code pillow.yml}).
 *
 * <p>All defaults preserve strict Vanilla and Spigot gameplay parity. Explicit JVM system
 * properties ({@code -Dpillowmc.*}) always take precedence over {@code pillow.yml} so launch
 * scripts, benchmarks, and automated tests remain deterministic.
 */
public final class PillowConfig {

    public static final int CONFIG_VERSION = 1;

    private static final String HEADER =
            "This is the main configuration file for PillowMC.\n"
            + "All defaults preserve strict Vanilla and Spigot parity.\n"
            + "JVM system properties (-Dpillowmc.*) always take precedence over values in this file.\n"
            + "Use '/pillow reload' to reload hot-reloadable settings, or '/pillow status' to inspect live state.\n";

    private static volatile File configFile;
    public static volatile YamlConfiguration config;

    // Backing values from pillow.yml (initialized to production defaults so unit tests without init() match exactly).
    private static volatile boolean cfgFastDeflate = true;
    private static volatile int cfgPacketDeflateLevel = FastDeflater.DEFAULT_LEVEL;
    private static volatile int cfgChunkDeflateLevel = Deflater.DEFAULT_COMPRESSION;
    private static volatile boolean cfgAdaptiveChunkDeflate = false;
    private static volatile boolean cfgNativePackets = false;
    private static volatile String cfgLibdeflatePath = "";
    private static volatile boolean cfgSerialFeatures = false;
    private static volatile boolean cfgSerialFeaturesLatched = false;
    private static volatile boolean cfgParallelLighting = true;
    private static volatile boolean cfgTickPacketBatching = true;
    private static volatile boolean cfgAutoTruncateRegions = true;
    private static volatile int cfgAutoCompactSlackPercent = 25;
    private static volatile int cfgPregenMaxInFlightTiles = 0;
    private static volatile boolean libdeflateLoaded = false;

    private PillowConfig() {}

    /**
     * Loads (or creates) {@code pillow.yml} during server startup. Throws {@link IllegalStateException}
     * on invalid YAML syntax so startup errors are surfaced immediately like {@code spigot.yml}.
     */
    public static synchronized void init(File file) {
        configFile = file;
        YamlConfiguration loaded = new YamlConfiguration();
        if (file.isFile()) {
            try {
                loaded.load(file);
            } catch (IOException ex) {
                log(Level.WARNING, "Could not read " + file.getName() + ", using defaults", ex);
            } catch (InvalidConfigurationException | RuntimeException ex) {
                log(Level.SEVERE, "Could not load " + file.getName() + ", please fix your YAML syntax", ex);
                throw new IllegalStateException("Invalid " + file.getName(), ex);
            }
        }
        applyAndSave(loaded, file, true);
    }

    /**
     * Safely reloads {@code pillow.yml} from disk without crashing a live server on syntax errors.
     *
     * @return {@code true} if reload succeeded; {@code false} if no file was initialized or loading failed
     */
    public static synchronized boolean reload() {
        File file = configFile;
        if (file == null) {
            return false;
        }
        YamlConfiguration loaded = new YamlConfiguration();
        if (file.isFile()) {
            try {
                loaded.load(file);
            } catch (IOException | InvalidConfigurationException | RuntimeException ex) {
                log(Level.SEVERE, "Failed to reload " + file.getName() + "; keeping previous settings", ex);
                return false;
            }
        }
        applyAndSave(loaded, file, false);
        return true;
    }

    private static void applyAndSave(YamlConfiguration yaml, File file, boolean startup) {
        yaml.options().header(HEADER);
        yaml.options().copyDefaults(true);

        yaml.addDefault("config-version", CONFIG_VERSION);
        yaml.set("config-version", CONFIG_VERSION);

        boolean fastDeflateVal = getBoolean(yaml, "settings.compression.fast-deflate", true);
        int packetLevelVal = clampPacketLevel(getInt(yaml, "settings.compression.packet-deflate-level", FastDeflater.DEFAULT_LEVEL));
        int chunkLevelVal = clampChunkLevel(getInt(yaml, "settings.compression.chunk-deflate-level", Deflater.DEFAULT_COMPRESSION));
        boolean adaptiveDeflateVal = getBoolean(yaml, "settings.compression.adaptive-chunk-deflate", false);
        boolean nativePacketsVal = getBoolean(yaml, "settings.compression.native-packets", false);
        String libdeflateVal = getString(yaml, "settings.compression.libdeflate-path", "").trim();

        boolean serialFeaturesVal = getBoolean(yaml, "settings.worldgen.serial-features", false);
        boolean parallelLightingVal = getBoolean(yaml, "settings.worldgen.parallel-lighting", true);

        boolean tickBatchingVal = getBoolean(yaml, "settings.networking.tick-packet-batching", true);
        boolean autoTruncateVal = getBoolean(yaml, "settings.storage.auto-truncate-regions", true);
        int autoCompactSlackVal = clampSlackPercent(getInt(yaml, "settings.storage.auto-compact-slack-percent", 25));
        int pregenTilesVal = clampPregenTiles(getInt(yaml, "settings.pregen.max-in-flight-tiles", 0));

        // Publish validated snapshot atomically per field.
        // serial-features is latched at startup only to avoid racing with in-flight parallel worldgen workers.
        cfgFastDeflate = fastDeflateVal;
        cfgPacketDeflateLevel = packetLevelVal;
        cfgChunkDeflateLevel = chunkLevelVal;
        cfgAdaptiveChunkDeflate = adaptiveDeflateVal;
        cfgNativePackets = nativePacketsVal;
        cfgLibdeflatePath = libdeflateVal;
        if (startup || !cfgSerialFeaturesLatched) {
            cfgSerialFeatures = serialFeaturesVal;
            cfgSerialFeaturesLatched = true;
        }
        cfgParallelLighting = parallelLightingVal;
        cfgTickPacketBatching = tickBatchingVal;
        cfgAutoTruncateRegions = autoTruncateVal;
        cfgAutoCompactSlackPercent = autoCompactSlackVal;
        cfgPregenMaxInFlightTiles = pregenTilesVal;
        config = yaml;

        try {
            yaml.save(file);
        } catch (IOException ex) {
            log(Level.WARNING, "Could not save " + file, ex);
        }
    }

    private static boolean getBoolean(YamlConfiguration yaml, String path, boolean def) {
        yaml.addDefault(path, def);
        return yaml.getBoolean(path, def);
    }

    private static int getInt(YamlConfiguration yaml, String path, int def) {
        yaml.addDefault(path, def);
        return yaml.getInt(path, def);
    }

    private static String getString(YamlConfiguration yaml, String path, String def) {
        yaml.addDefault(path, def);
        String value = yaml.getString(path, def);
        return value != null ? value : def;
    }

    private static int clampPacketLevel(int level) {
        return level >= 0 && level <= 9 ? level : FastDeflater.DEFAULT_LEVEL;
    }

    private static int clampChunkLevel(int level) {
        return (level == Deflater.DEFAULT_COMPRESSION || (level >= 0 && level <= 9))
                ? level : Deflater.DEFAULT_COMPRESSION;
    }

    private static int clampPregenTiles(int tiles) {
        if (tiles <= 0) return 0;
        return Math.min(tiles, 16);
    }

    private static int clampSlackPercent(int pct) {
        if (pct <= 0) return 0;
        return Math.min(pct, 90);
    }

    private static void log(Level level, String msg, Throwable ex) {
        try {
            Bukkit.getLogger().log(level, "[PillowMC] " + msg, ex);
        } catch (Throwable ignored) {
            System.err.println("[PillowMC] " + msg + ": " + ex);
        }
    }

    public static void markLibdeflateLoaded() {
        libdeflateLoaded = true;
    }

    /** Side-effect-free check: returns true only if NativeDeflater has already loaded libdeflate. */
    public static boolean isLibdeflateLoaded() {
        return libdeflateLoaded;
    }

    public static File getConfigFile() {
        return configFile;
    }

    // ---- Effective runtime accessors (-Dpillowmc.* always overrides pillow.yml) ----

    public static boolean fastDeflate() {
        String prop = System.getProperty("pillowmc.fastDeflate");
        if (prop != null) {
            return !"false".equalsIgnoreCase(prop);
        }
        return cfgFastDeflate;
    }

    public static int packetDeflateLevel() {
        Integer prop = Integer.getInteger("pillowmc.packetDeflateLevel");
        if (prop != null) {
            return clampPacketLevel(prop);
        }
        return cfgPacketDeflateLevel;
    }

    public static int chunkDeflateLevel() {
        Integer prop = Integer.getInteger("pillowmc.deflateLevel");
        if (prop != null) {
            return clampChunkLevel(prop);
        }
        return cfgChunkDeflateLevel;
    }

    public static boolean adaptiveChunkDeflate() {
        String prop = System.getProperty("pillowmc.adaptiveDeflate");
        if (prop != null) {
            return Boolean.parseBoolean(prop);
        }
        return cfgAdaptiveChunkDeflate;
    }

    public static boolean nativePackets() {
        String prop = System.getProperty("pillowmc.nativePackets");
        if (prop != null) {
            return Boolean.parseBoolean(prop);
        }
        return cfgNativePackets;
    }

    public static String libdeflatePath() {
        String prop = System.getProperty("pillowmc.libdeflate");
        if (prop != null) {
            return prop.isEmpty() ? null : prop;
        }
        String cfg = cfgLibdeflatePath;
        return cfg != null && !cfg.isEmpty() ? cfg : null;
    }

    public static boolean configuredSerialFeaturesInYaml() {
        YamlConfiguration yaml = config;
        return yaml != null && yaml.getBoolean("settings.worldgen.serial-features", cfgSerialFeatures);
    }

    public static boolean serialFeatures() {
        String prop = System.getProperty("pillowmc.serialFeatures");
        if (prop != null) {
            return Boolean.parseBoolean(prop);
        }
        return cfgSerialFeatures;
    }

    public static boolean parallelLighting() {
        String prop = System.getProperty("pillowmc.parallelLighting");
        if (prop != null) {
            return !"false".equalsIgnoreCase(prop);
        }
        return cfgParallelLighting;
    }

    public static boolean tickPacketBatching() {
        String prop = System.getProperty("pillowmc.tickPacketBatching");
        if (prop != null) {
            return !"false".equalsIgnoreCase(prop);
        }
        return cfgTickPacketBatching;
    }

    public static boolean autoTruncateRegions() {
        String prop = System.getProperty("pillowmc.autoTruncateRegions");
        if (prop != null) {
            return !"false".equalsIgnoreCase(prop);
        }
        return cfgAutoTruncateRegions;
    }

    public static int autoCompactSlackPercent() {
        Integer prop = Integer.getInteger("pillowmc.autoCompactSlackPercent");
        if (prop != null) {
            return clampSlackPercent(prop);
        }
        return cfgAutoCompactSlackPercent;
    }

    public static int pregenMaxInFlightTiles() {
        Integer prop = Integer.getInteger("pillowmc.pregenMaxInFlightTiles");
        if (prop != null) {
            return clampPregenTiles(prop);
        }
        return cfgPregenMaxInFlightTiles;
    }

    public static int resolvePregenMaxInFlight() {
        int configured = pregenMaxInFlightTiles();
        if (configured > 0) {
            return configured;
        }
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        return Math.clamp((cpus + 1) / 2, 2, 8);
    }
}
