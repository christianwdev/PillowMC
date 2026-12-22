package org.spigotmc;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    public static final int CONFIG_VERSION = 2;

    /** Metadata describing one configuration key in {@code pillow.yml}. */
    public record SettingInfo(
            String key,
            String type,
            String defaultValue,
            boolean hotReloadable,
            boolean commandEditable,
            String systemProperty,
            String description
    ) {}

    /** Result of a live {@link #setAndSave(String, String)} update from {@code /pillow config set}. */
    public record ConfigUpdateResult(
            boolean success,
            boolean restartRequired,
            boolean overriddenBySystemProperty,
            String message
    ) {}

    private static final String HEADER =
            "This is the main configuration file for PillowMC.\n"
            + "All defaults preserve strict Vanilla and Spigot parity.\n"
            + "JVM system properties (-Dpillowmc.*) always take precedence over values in this file.\n"
            + "Commands:\n"
            + "  /pillow status  - TPS, MSPT percentiles, memory, GC, worlds, and active settings\n"
            + "  /pillow doctor  - Automated JVM, hardware, and configuration health check\n"
            + "  /pillow config  - Inspect or update pillow.yml settings live\n"
            + "  /pillow reload  - Reload hot-reloadable settings from pillow.yml\n"
            + "Documentation: https://pillowmc.net/wiki\n";

    private static final Map<String, SettingInfo> SETTINGS = new LinkedHashMap<>();
    static {
        reg("settings.compression.fast-deflate", "boolean", "true", true, true, "pillowmc.fastDeflate",
                "Use PillowMC's pure-Java HT4 FastDeflater (~3.8x faster than JDK Deflater, 0 native deps)");
        reg("settings.compression.packet-deflate-level", "int(-1..9)", String.valueOf(Deflater.DEFAULT_COMPRESSION), true, true, "pillowmc.packetDeflateLevel",
                "Packet compression level (-1=auto-tiered L1/L4/L6 for native libdeflate or L6 for FastDeflater, 0=store, 1..9=fixed)");
        reg("settings.compression.chunk-deflate-level", "int(-1..9)", String.valueOf(Deflater.DEFAULT_COMPRESSION), true, true, "pillowmc.deflateLevel",
                "Anvil chunk zlib compression level (-1=default, 0..9)");
        reg("settings.compression.adaptive-chunk-deflate", "boolean", "false", true, true, "pillowmc.adaptiveDeflate",
                "Adapt chunk compression level based on payload compressibility");
        reg("settings.compression.native-packets", "boolean", "true", true, true, "pillowmc.nativePackets",
                "Use bundled native MIT libdeflate for network packets when available");
        reg("settings.compression.libdeflate-path", "string", "", false, false, "pillowmc.libdeflate",
                "Optional path to native libdeflate shared library (filesystem/JVM-property only, restart required)");
        reg("settings.worldgen.serial-features", "boolean", "false", false, true, "pillowmc.serialFeatures",
                "Serialize feature decoration across chunks for strict ordering (restart required)");
        reg("settings.worldgen.parallel-lighting", "boolean", "true", true, true, "pillowmc.parallelLighting",
                "Use PillowMC's parallel chunk lighting worker during generation");
        reg("settings.worldgen.high-core-scaling", "boolean", "false", false, true, "pillowmc.highCoreScaling",
                "Opt-in high-core worker & pregen tile scaling for dedicated 32+ CPU hosts with >=4 GiB heap (restart required)");
        reg("settings.networking.tick-packet-batching", "boolean", "true", true, true, "pillowmc.tickPacketBatching",
                "Coalesce per-tick outbound packet writes to reduce Netty event-loop overhead");
        reg("settings.storage.auto-truncate-regions", "boolean", "true", true, true, "pillowmc.autoTruncateRegions",
                "Automatically trim trailing unused sectors when saving Anvil .mca files");
        reg("settings.storage.auto-compact-slack-percent", "int(0..90)", "25", true, true, "pillowmc.autoCompactSlackPercent",
                "Minimum internal slack percentage before online region auto-compaction triggers (0=off)");
        reg("settings.storage.parallel-region-io-threads", "int(1..8)", "1", false, true, "pillowmc.parallelRegionIoThreads",
                "Opt-in sharded parallel Anvil .mca region write threads per dimension (1=default single-threaded, 2..8=NVMe/high-core, restart required)");
        reg("settings.storage.region-batch-size", "int(16..1024)", "128", true, true, "pillowmc.regionBatchSize",
                "Maximum same-region chunks coalesced into one single-header .mca write batch (16..1024, default 128)");
        reg("settings.pregen.max-in-flight-tiles", "int(0..16)", "0", true, true, "pillowmc.pregenMaxInFlightTiles",
                "Concurrent pregeneration tiles (0=auto based on CPU count, max 16)");
        reg("settings.pregen.progress-interval-seconds", "int(1..300)", "2", true, true, "pillowmc.pregenProgressIntervalSeconds",
                "Seconds between /pillow pregen progress updates");
        reg("settings.memory.idle-scratch-sweep-ticks", "int(20..6000)", "20", true, true, "pillowmc.idleScratchSweepTicks",
                "Server ticks between idle worker scratch buffer sweeps");
        reg("settings.diagnostics.slow-tick-warning-ms", "int(0..60000)", "0", true, true, "pillowmc.slowTickWarningMs",
                "Log a rate-limited warning when a single tick exceeds this many milliseconds (0=off)");
        reg("settings.diagnostics.startup-summary", "boolean", "true", true, true, "pillowmc.startupSummary",
                "Print a concise PillowMC runtime summary once the server finishes starting");
    }

    private static void reg(String key, String type, String def, boolean hot, boolean editable, String prop, String desc) {
        SETTINGS.put(key, new SettingInfo(key, type, def, hot, editable, prop, desc));
    }

    private static volatile File configFile;
    public static volatile YamlConfiguration config;
    private static volatile List<String> lastValidationWarnings = Collections.emptyList();

    // Backing values from pillow.yml (initialized to production defaults so unit tests without init() match exactly).
    private static volatile boolean cfgFastDeflate = true;
    private static volatile int cfgPacketDeflateLevel = Deflater.DEFAULT_COMPRESSION;
    private static volatile int cfgChunkDeflateLevel = Deflater.DEFAULT_COMPRESSION;
    private static volatile boolean cfgAdaptiveChunkDeflate = false;
    private static volatile boolean cfgNativePackets = true;
    private static volatile String cfgLibdeflatePath = "";
    private static volatile boolean cfgSerialFeatures = false;
    private static volatile boolean cfgSerialFeaturesLatched = false;
    private static volatile boolean cfgParallelLighting = true;
    private static volatile boolean cfgHighCoreScaling = false;
    private static volatile boolean cfgHighCoreScalingLatched = false;
    private static volatile boolean cfgTickPacketBatching = true;
    private static volatile boolean cfgAutoTruncateRegions = true;
    private static volatile int cfgAutoCompactSlackPercent = 25;
    private static volatile int cfgParallelRegionIoThreads = 1;
    private static volatile boolean cfgParallelRegionIoThreadsLatched = false;
    private static volatile int cfgRegionBatchSize = 128;
    private static volatile int cfgPregenMaxInFlightTiles = 0;
    private static volatile int cfgPregenProgressIntervalSeconds = 2;
    private static volatile int cfgIdleScratchSweepTicks = 20;
    private static volatile int cfgSlowTickWarningMs = 0;
    private static volatile boolean cfgStartupSummary = true;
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
        applyAndSave(loaded, file, true, false);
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
        applyAndSave(loaded, file, false, false);
        return true;
    }

    private static boolean applyAndSave(YamlConfiguration yaml, File file, boolean startup, boolean requireSaveBeforePublish) {
        yaml.options().header(HEADER);
        yaml.options().copyDefaults(true);

        yaml.addDefault("config-version", CONFIG_VERSION);
        yaml.set("config-version", CONFIG_VERSION);

        List<String> warnings = new ArrayList<>();

        boolean fastDeflateVal = getBoolean(yaml, "settings.compression.fast-deflate", true);
        int rawPacketLevel = getInt(yaml, "settings.compression.packet-deflate-level", Deflater.DEFAULT_COMPRESSION);
        int packetLevelVal = clampPacketLevel(rawPacketLevel);
        if (packetLevelVal != rawPacketLevel) {
            warnings.add("settings.compression.packet-deflate-level=" + rawPacketLevel + " out of range -1..9 (using " + packetLevelVal + ")");
        }
        int rawChunkLevel = getInt(yaml, "settings.compression.chunk-deflate-level", Deflater.DEFAULT_COMPRESSION);
        int chunkLevelVal = clampChunkLevel(rawChunkLevel);
        if (chunkLevelVal != rawChunkLevel) {
            warnings.add("settings.compression.chunk-deflate-level=" + rawChunkLevel + " out of range -1..9 (using " + chunkLevelVal + ")");
        }
        boolean adaptiveDeflateVal = getBoolean(yaml, "settings.compression.adaptive-chunk-deflate", false);
        boolean nativePacketsVal = getBoolean(yaml, "settings.compression.native-packets", true);
        String libdeflateVal = getString(yaml, "settings.compression.libdeflate-path", "").trim();

        boolean serialFeaturesVal = getBoolean(yaml, "settings.worldgen.serial-features", false);
        boolean parallelLightingVal = getBoolean(yaml, "settings.worldgen.parallel-lighting", true);
        boolean highCoreScalingVal = getBoolean(yaml, "settings.worldgen.high-core-scaling", false);

        boolean tickBatchingVal = getBoolean(yaml, "settings.networking.tick-packet-batching", true);
        boolean autoTruncateVal = getBoolean(yaml, "settings.storage.auto-truncate-regions", true);
        int rawCompactSlack = getInt(yaml, "settings.storage.auto-compact-slack-percent", 25);
        int autoCompactSlackVal = clampSlackPercent(rawCompactSlack);
        if (autoCompactSlackVal != rawCompactSlack) {
            warnings.add("settings.storage.auto-compact-slack-percent=" + rawCompactSlack + " out of range 0..90 (using " + autoCompactSlackVal + ")");
        }
        int rawParallelIo = getInt(yaml, "settings.storage.parallel-region-io-threads", 1);
        int parallelIoVal = clampParallelRegionIoThreads(rawParallelIo);
        if (parallelIoVal != rawParallelIo) {
            warnings.add("settings.storage.parallel-region-io-threads=" + rawParallelIo + " out of range 1..8 (using " + parallelIoVal + ")");
        }
        int rawRegionBatch = getInt(yaml, "settings.storage.region-batch-size", 128);
        int regionBatchVal = clampRegionBatchSize(rawRegionBatch);
        if (regionBatchVal != rawRegionBatch) {
            warnings.add("settings.storage.region-batch-size=" + rawRegionBatch + " out of range 16..1024 (using " + regionBatchVal + ")");
        }
        int rawPregenTiles = getInt(yaml, "settings.pregen.max-in-flight-tiles", 0);
        int pregenTilesVal = clampPregenTiles(rawPregenTiles);
        if (pregenTilesVal != rawPregenTiles) {
            warnings.add("settings.pregen.max-in-flight-tiles=" + rawPregenTiles + " out of range 0..16 (using " + pregenTilesVal + ")");
        }
        int rawPregenInterval = getInt(yaml, "settings.pregen.progress-interval-seconds", 2);
        int pregenIntervalVal = clampPregenProgressInterval(rawPregenInterval);
        if (pregenIntervalVal != rawPregenInterval) {
            warnings.add("settings.pregen.progress-interval-seconds=" + rawPregenInterval + " out of range 1..300 (using " + pregenIntervalVal + ")");
        }
        int rawSweepTicks = getInt(yaml, "settings.memory.idle-scratch-sweep-ticks", 20);
        int sweepTicksVal = clampIdleScratchSweepTicks(rawSweepTicks);
        if (sweepTicksVal != rawSweepTicks) {
            warnings.add("settings.memory.idle-scratch-sweep-ticks=" + rawSweepTicks + " out of range 20..6000 (using " + sweepTicksVal + ")");
        }
        int rawSlowTickMs = getInt(yaml, "settings.diagnostics.slow-tick-warning-ms", 0);
        int slowTickMsVal = clampSlowTickWarningMs(rawSlowTickMs);
        if (slowTickMsVal != rawSlowTickMs) {
            warnings.add("settings.diagnostics.slow-tick-warning-ms=" + rawSlowTickMs + " out of range 0..60000 (using " + slowTickMsVal + ")");
        }
        boolean startupSummaryVal = getBoolean(yaml, "settings.diagnostics.startup-summary", true);

        boolean saved = saveAtomic(yaml, file);
        if (!saved && requireSaveBeforePublish) {
            return false;
        }

        // Publish validated snapshot atomically per field after persistence succeeds (or best-effort on startup/reload).
        // serial-features is latched at startup only to avoid racing with in-flight parallel worldgen workers.
        cfgFastDeflate = fastDeflateVal;
        cfgPacketDeflateLevel = packetLevelVal;
        cfgChunkDeflateLevel = chunkLevelVal;
        cfgAdaptiveChunkDeflate = adaptiveDeflateVal;
        cfgNativePackets = nativePacketsVal;
        cfgLibdeflatePath = libdeflateVal;
        if (!cfgSerialFeaturesLatched) {
            cfgSerialFeatures = serialFeaturesVal;
            cfgSerialFeaturesLatched = true;
        }
        cfgParallelLighting = parallelLightingVal;
        if (!cfgHighCoreScalingLatched) {
            cfgHighCoreScaling = highCoreScalingVal;
            cfgHighCoreScalingLatched = true;
        }
        cfgTickPacketBatching = tickBatchingVal;
        cfgAutoTruncateRegions = autoTruncateVal;
        cfgAutoCompactSlackPercent = autoCompactSlackVal;
        if (!cfgParallelRegionIoThreadsLatched) {
            cfgParallelRegionIoThreads = parallelIoVal;
            cfgParallelRegionIoThreadsLatched = true;
        }
        cfgRegionBatchSize = regionBatchVal;
        cfgPregenMaxInFlightTiles = pregenTilesVal;
        cfgPregenProgressIntervalSeconds = pregenIntervalVal;
        cfgIdleScratchSweepTicks = sweepTicksVal;
        cfgSlowTickWarningMs = slowTickMsVal;
        cfgStartupSummary = startupSummaryVal;
        lastValidationWarnings = warnings.isEmpty() ? Collections.emptyList() : List.copyOf(warnings);
        config = yaml;

        for (String w : warnings) {
            log(Level.WARNING, "Config warning: " + w, null);
        }
        return saved;
    }

    private static boolean saveAtomic(YamlConfiguration yaml, File file) {
        java.nio.file.Path target = file.toPath().toAbsolutePath();
        java.nio.file.Path parent = target.getParent();
        java.nio.file.Path tmp = null;
        try {
            if (parent != null) {
                java.nio.file.Files.createDirectories(parent);
            }
            if (java.nio.file.Files.isDirectory(target)) {
                throw new IOException("Target configuration path is a directory: " + target);
            }
            boolean exists = java.nio.file.Files.exists(target);
            if (exists) {
                target = target.toRealPath(); // replace the file a symbolic link points to, not the link
            }
            String content = yaml.saveToString();
            // Not createTempFile, which makes files that only this user can read.
            java.nio.file.Path created = target.resolveSibling(target.getFileName() + "." + java.util.UUID.randomUUID() + ".tmp");
            tmp = created;
            java.nio.file.Files.writeString(created, content, java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
            if (exists) {
                copyFilePermissions(target, created);
            }
            replaceFileSafely(tmp, target, false);
            tmp = null;
            return true;
        } catch (IOException | RuntimeException ex) {
            log(Level.WARNING, "Could not save " + file, ex);
            return false;
        } finally {
            if (tmp != null) {
                try {
                    java.nio.file.Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** Gives {@code to} the owner, group and permissions of {@code from}, as far as this user may. No-op on Windows. */
    public static void copyFilePermissions(java.nio.file.Path from, java.nio.file.Path to) {
        try {
            var source = java.nio.file.Files.getFileAttributeView(from, java.nio.file.attribute.PosixFileAttributeView.class);
            var target = java.nio.file.Files.getFileAttributeView(to, java.nio.file.attribute.PosixFileAttributeView.class);
            if (source == null || target == null) {
                return;
            }
            var wanted = source.readAttributes();
            var actual = target.readAttributes();
            try {
                if (!wanted.group().equals(actual.group())) target.setGroup(wanted.group());
                if (!wanted.owner().equals(actual.owner())) target.setOwner(wanted.owner());
            } catch (IOException notPermitted) {
                // Only root can change the owner.
            }
            target.setPermissions(wanted.permissions());
        } catch (IOException | RuntimeException ex) {
            log(Level.WARNING, "Could not copy the permissions of " + from, ex);
        }
    }

    /**
     * Replaces {@code target} with {@code tmp} using atomic rename when supported, or a backup-and-restore
     * fallback when {@link java.nio.file.AtomicMoveNotSupportedException} is encountered so an existing
     * configuration file is never lost on a failed non-atomic replacement.
     */
    static void replaceFileSafely(java.nio.file.Path tmp, java.nio.file.Path target, boolean forceNonAtomicFallback) throws IOException {
        if (!forceNonAtomicFallback) {
            try {
                java.nio.file.Files.move(tmp, target,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                // Fall through to backup-protected non-atomic replacement below.
            }
        }
        java.nio.file.Path parent = target.getParent();
        java.nio.file.Path backup = null;
        boolean hadOriginal = java.nio.file.Files.isRegularFile(target);
        if (hadOriginal) {
            backup = java.nio.file.Files.createTempFile(parent, target.getFileName().toString() + ".", ".bak");
            java.nio.file.Files.copy(target, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        boolean deleteBackup = true;
        try {
            java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException moveErr) {
            if (backup != null) {
                try {
                    java.nio.file.Files.copy(backup, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable restoreErr) {
                    deleteBackup = false;
                    moveErr.addSuppressed(restoreErr);
                    log(Level.WARNING, "Preserved original configuration backup at " + backup, restoreErr);
                }
            }
            throw moveErr;
        } finally {
            if (backup != null && deleteBackup) {
                try {
                    java.nio.file.Files.deleteIfExists(backup);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** Returns all registered {@code pillow.yml} settings in stable display order. */
    public static List<SettingInfo> allSettings() {
        return List.copyOf(SETTINGS.values());
    }

    /** Looks up metadata for a setting key (full path or short leaf name). */
    public static SettingInfo findSetting(String keyOrShort) {
        if (keyOrShort == null || keyOrShort.isEmpty()) {
            return null;
        }
        String norm = keyOrShort.trim().toLowerCase(Locale.ROOT);
        SettingInfo exact = SETTINGS.get(norm);
        if (exact != null) {
            return exact;
        }
        SettingInfo matched = null;
        for (SettingInfo info : SETTINGS.values()) {
            if (info.key().endsWith("." + norm)) {
                if (matched != null) {
                    return null; // ambiguous short name
                }
                matched = info;
            }
        }
        return matched;
    }

    public static List<String> validationWarnings() {
        return lastValidationWarnings;
    }

    public static boolean isOverriddenBySystemProperty(String key) {
        SettingInfo info = findSetting(key);
        return info != null && System.getProperty(info.systemProperty()) != null;
    }

    /** Returns the effective runtime value for a registered setting key, or {@code null} if unknown. */
    public static String getEffectiveValue(String key) {
        SettingInfo info = findSetting(key);
        if (info == null) {
            return null;
        }
        return switch (info.key()) {
            case "settings.compression.fast-deflate" -> String.valueOf(fastDeflate());
            case "settings.compression.packet-deflate-level" -> String.valueOf(packetDeflateLevel());
            case "settings.compression.chunk-deflate-level" -> String.valueOf(chunkDeflateLevel());
            case "settings.compression.adaptive-chunk-deflate" -> String.valueOf(adaptiveChunkDeflate());
            case "settings.compression.native-packets" -> String.valueOf(nativePackets());
            case "settings.compression.libdeflate-path" -> libdeflatePath() != null ? libdeflatePath() : "";
            case "settings.worldgen.serial-features" -> String.valueOf(serialFeatures());
            case "settings.worldgen.parallel-lighting" -> String.valueOf(parallelLighting());
            case "settings.worldgen.high-core-scaling" -> String.valueOf(highCoreScaling());
            case "settings.networking.tick-packet-batching" -> String.valueOf(tickPacketBatching());
            case "settings.storage.auto-truncate-regions" -> String.valueOf(autoTruncateRegions());
            case "settings.storage.auto-compact-slack-percent" -> String.valueOf(autoCompactSlackPercent());
            case "settings.storage.parallel-region-io-threads" -> String.valueOf(parallelRegionIoThreads());
            case "settings.storage.region-batch-size" -> String.valueOf(regionBatchSize());
            case "settings.pregen.max-in-flight-tiles" -> String.valueOf(pregenMaxInFlightTiles());
            case "settings.pregen.progress-interval-seconds" -> String.valueOf(pregenProgressIntervalSeconds());
            case "settings.memory.idle-scratch-sweep-ticks" -> String.valueOf(idleScratchSweepTicks());
            case "settings.diagnostics.slow-tick-warning-ms" -> String.valueOf(slowTickWarningMs());
            case "settings.diagnostics.startup-summary" -> String.valueOf(startupSummary());
            default -> null;
        };
    }

    /**
     * Validates, updates, saves {@code pillow.yml}, and applies hot-reloadable settings live.
     */
    public static synchronized ConfigUpdateResult setAndSave(String keyOrShort, String rawValue) {
        SettingInfo info = findSetting(keyOrShort);
        if (info == null) {
            return new ConfigUpdateResult(false, false, false, "Unknown setting: " + keyOrShort);
        }
        if (!info.commandEditable()) {
            return new ConfigUpdateResult(false, true, false,
                    info.key() + " cannot be changed via command; edit pillow.yml directly on disk or pass -D" + info.systemProperty() + ".");
        }
        File file = configFile;
        if (file == null) {
            return new ConfigUpdateResult(false, false, false, "pillow.yml has not been initialized yet.");
        }
        Object parsed;
        String trimmed = rawValue == null ? "" : rawValue.trim();
        if (info.type().equals("boolean")) {
            if ("true".equalsIgnoreCase(trimmed)) {
                parsed = Boolean.TRUE;
            } else if ("false".equalsIgnoreCase(trimmed)) {
                parsed = Boolean.FALSE;
            } else {
                return new ConfigUpdateResult(false, false, false, info.key() + " expects a boolean (true/false).");
            }
        } else if (info.type().startsWith("int(")) {
            int val;
            try {
                val = Integer.parseInt(trimmed);
            } catch (NumberFormatException ex) {
                return new ConfigUpdateResult(false, false, false, info.key() + " expects an integer (" + info.type() + ").");
            }
            if (!isIntInRange(info.key(), val)) {
                return new ConfigUpdateResult(false, false, false, info.key() + " out of range; expected " + info.type() + ".");
            }
            parsed = val;
        } else {
            parsed = trimmed;
        }

        YamlConfiguration yaml = new YamlConfiguration();
        if (file.isFile()) {
            try {
                yaml.load(file);
            } catch (IOException | InvalidConfigurationException | RuntimeException ex) {
                return new ConfigUpdateResult(false, false, false, "Existing pillow.yml has invalid YAML syntax; fix it before using '/pillow config set'.");
            }
        }
        yaml.set(info.key(), parsed);
        if (!applyAndSave(yaml, file, false, true)) {
            return new ConfigUpdateResult(false, false, false, "Failed to persist " + file.getName() + "; previous settings were kept.");
        }
        boolean overridden = System.getProperty(info.systemProperty()) != null;
        boolean restartReq = !info.hotReloadable();
        String eff = getEffectiveValue(info.key());
        String msg = "Updated " + info.key() + " = " + parsed + " (effective: " + eff + ")";
        return new ConfigUpdateResult(true, restartReq, overridden, msg);
    }

    private static boolean isIntInRange(String key, int val) {
        return switch (key) {
            case "settings.compression.packet-deflate-level" -> val >= -1 && val <= 9;
            case "settings.compression.chunk-deflate-level" -> val >= -1 && val <= 9;
            case "settings.storage.auto-compact-slack-percent" -> val >= 0 && val <= 90;
            case "settings.storage.parallel-region-io-threads" -> val >= 1 && val <= 8;
            case "settings.storage.region-batch-size" -> val >= 16 && val <= 1024;
            case "settings.pregen.max-in-flight-tiles" -> val >= 0 && val <= 16;
            case "settings.pregen.progress-interval-seconds" -> val >= 1 && val <= 300;
            case "settings.memory.idle-scratch-sweep-ticks" -> val >= 20 && val <= 6000;
            case "settings.diagnostics.slow-tick-warning-ms" -> val >= 0 && val <= 60000;
            default -> true;
        };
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
        return (level == Deflater.DEFAULT_COMPRESSION || (level >= 0 && level <= 9))
                ? level : Deflater.DEFAULT_COMPRESSION;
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

    private static int clampParallelRegionIoThreads(int threads) {
        if (threads < 1) return 1;
        return Math.min(threads, 8);
    }

    private static int clampRegionBatchSize(int size) {
        if (size < 16) return 16;
        return Math.min(size, 1024);
    }

    private static int clampPregenProgressInterval(int sec) {
        if (sec < 1) return 1;
        return Math.min(sec, 300);
    }

    private static int clampIdleScratchSweepTicks(int ticks) {
        if (ticks < 20) return 20;
        return Math.min(ticks, 6000);
    }

    private static int clampSlowTickWarningMs(int ms) {
        if (ms <= 0) return 0;
        return Math.min(ms, 60000);
    }

    private static void log(Level level, String msg, Throwable ex) {
        try {
            if (ex != null) {
                Bukkit.getLogger().log(level, "[PillowMC] " + msg, ex);
            } else {
                Bukkit.getLogger().log(level, "[PillowMC] " + msg);
            }
        } catch (Throwable ignored) {
            System.err.println("[PillowMC] " + msg + (ex != null ? ": " + ex : ""));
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

    public static boolean highCoreScaling() {
        String prop = System.getProperty("pillowmc.highCoreScaling");
        if (prop != null) {
            return Boolean.parseBoolean(prop);
        }
        return cfgHighCoreScaling;
    }

    /**
     * Early bootstrap probe called from {@code Util} static initialization before {@link #init(File)} runs,
     * so {@code settings.worldgen.high-core-scaling: true} in {@code pillow.yml} takes effect when building
     * the background/lighting/save executors and stays latched identically across {@link #init(File)} and reloads.
     */
    public static synchronized boolean latchHighCoreScalingEarly() {
        String prop = System.getProperty("pillowmc.highCoreScaling");
        if (prop != null) {
            boolean val = Boolean.parseBoolean(prop);
            if (!cfgHighCoreScalingLatched) {
                cfgHighCoreScaling = val;
                cfgHighCoreScalingLatched = true;
            }
            return val;
        }
        if (cfgHighCoreScalingLatched) {
            return cfgHighCoreScaling;
        }
        boolean val = false;
        File candidate = configFile != null ? configFile : new File("pillow.yml");
        if (candidate.isFile()) {
            try {
                YamlConfiguration loaded = new YamlConfiguration();
                loaded.load(candidate);
                val = loaded.getBoolean("settings.worldgen.high-core-scaling", false);
            } catch (IOException | InvalidConfigurationException | RuntimeException ignored) {
                val = false;
            }
        }
        cfgHighCoreScaling = val;
        cfgHighCoreScalingLatched = true;
        return val;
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

    public static int parallelRegionIoThreads() {
        Integer prop = Integer.getInteger("pillowmc.parallelRegionIoThreads");
        if (prop != null) {
            return clampParallelRegionIoThreads(prop);
        }
        return cfgParallelRegionIoThreads;
    }

    public static int regionBatchSize() {
        Integer prop = Integer.getInteger("pillowmc.regionBatchSize");
        if (prop != null) {
            return clampRegionBatchSize(prop);
        }
        return cfgRegionBatchSize;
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
        return resolvePregenMaxInFlight(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory(), highCoreScaling());
    }

    static int resolvePregenMaxInFlight(int cpus, long maxHeap) {
        return resolvePregenMaxInFlight(cpus, maxHeap, false);
    }

    static int resolvePregenMaxInFlight(int cpus, long maxHeap, boolean highCore) {
        int safeCpus = Math.max(1, cpus);
        int min;
        int cap;
        if (maxHeap <= 640L * 1024L * 1024L) {
            min = 1;
            cap = 2;
        } else if (maxHeap <= 1024L * 1024L * 1024L) {
            min = 2;
            cap = 3;
        } else if (maxHeap <= 2304L * 1024L * 1024L) {
            min = 2;
            cap = 4;
        } else if (maxHeap < 3840L * 1024L * 1024L) {
            min = 2;
            cap = 8;
        } else if (highCore && safeCpus > 24) {
            min = 2;
            cap = Math.min(32, Math.max(12, safeCpus / 2));
        } else {
            min = 2;
            cap = 12;
        }
        return (int) Math.clamp(((long) safeCpus + 1L) / 2L, min, cap);
    }

    public static int pregenProgressIntervalSeconds() {
        Integer prop = Integer.getInteger("pillowmc.pregenProgressIntervalSeconds");
        if (prop != null) {
            return clampPregenProgressInterval(prop);
        }
        return cfgPregenProgressIntervalSeconds;
    }

    public static int idleScratchSweepTicks() {
        Integer prop = Integer.getInteger("pillowmc.idleScratchSweepTicks");
        if (prop != null) {
            return clampIdleScratchSweepTicks(prop);
        }
        return cfgIdleScratchSweepTicks;
    }

    public static int slowTickWarningMs() {
        Integer prop = Integer.getInteger("pillowmc.slowTickWarningMs");
        if (prop != null) {
            return clampSlowTickWarningMs(prop);
        }
        return cfgSlowTickWarningMs;
    }

    public static boolean startupSummary() {
        String prop = System.getProperty("pillowmc.startupSummary");
        if (prop != null) {
            return !"false".equalsIgnoreCase(prop);
        }
        return cfgStartupSummary;
    }
}
