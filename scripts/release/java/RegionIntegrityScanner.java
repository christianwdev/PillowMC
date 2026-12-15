import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Independent pre-reboot disk integrity scanner for crash-recovery validation.
 *
 * <p>Validates Anvil {@code .mca} region files (terrain, entities, POI) across both legacy
 * ({@code region/}, {@code DIM-1/}) and Minecraft 26.3+ ({@code dimensions/minecraft/...}) world
 * layouts, plus optional YAML configuration durability checks, using only standard JDK 21 APIs
 * (with optional reflection hooks for {@code net.jpountz.lz4.LZ4BlockInputStream} and
 * {@code org.yaml.snakeyaml.Yaml} when present on the classpath).
 *
 * <p>Usage:
 * <pre>
 * java RegionIntegrityScanner --world &lt;worldDir&gt;
 *     [--yaml &lt;pillow.yml&gt; [--sentinel-key &lt;key&gt; --sentinel-values &lt;v1,v2&gt;] [--expected-yaml &lt;file&gt;]...]
 *     [--min-chunks &lt;N&gt;]
 *     [--require-chunk &lt;dim:cx,cz&gt;]...
 *     [--require-dimension &lt;overworld|nether&gt;]...
 *     [--no-zero-mca]
 * </pre>
 */
public final class RegionIntegrityScanner {

    private static final int SECTOR_BYTES = 4096;
    private static final int HEADER_BYTES = 8192;
    private static final int HEADER_ENTRIES = 1024;
    private static final int MAX_NBT_DEPTH = 512;
    private static final int MAX_DECOMPRESSED_CHUNK_BYTES = 64 * 1024 * 1024;
    private static final int MAX_REPORTED_VIOLATIONS = 50;

    private static final int COMPRESSION_GZIP = 1;
    private static final int COMPRESSION_ZLIB = 2;
    private static final int COMPRESSION_NONE = 3;
    private static final int COMPRESSION_LZ4 = 4;

    private static final int TAG_END = 0;
    private static final int TAG_BYTE = 1;
    private static final int TAG_SHORT = 2;
    private static final int TAG_INT = 3;
    private static final int TAG_LONG = 4;
    private static final int TAG_FLOAT = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

    private static final Pattern MCA_FILENAME = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

    private RegionIntegrityScanner() {}

    private enum RegionKind {
        TERRAIN,
        ENTITIES,
        POI
    }

    private record ScanTarget(String dimension, RegionKind kind, Path directory) {}

    private record ChunkKey(String dimension, int x, int z) {
        @Override
        public String toString() {
            return dimension + ":" + x + "," + z;
        }
    }

    private record CliOptions(
            Path worldDir,
            Path yamlPath,
            String sentinelKey,
            Set<String> sentinelValues,
            List<Path> expectedYamlPaths,
            int minChunks,
            List<ChunkKey> requiredChunks,
            List<String> requiredDimensions,
            boolean noZeroMca) {}

    private static final class ScanReport {
        int mcaFiles;
        int terrainChunks;
        int entityChunks;
        int poiChunks;
        boolean yamlOk;
        final Set<ChunkKey> verifiedTerrainChunks = new HashSet<>();
        final Map<ChunkKey, RootNbtMetadata> verifiedTerrainMeta = new HashMap<>();
        final Set<ChunkKey> verifiedEntityChunks = new HashSet<>();
        final Set<ChunkKey> verifiedPoiChunks = new HashSet<>();
        final Set<String> verifiedTerrainDimensions = new HashSet<>();
        final List<Path> orphanedTmpFiles = new ArrayList<>();
        final List<String> violations = new ArrayList<>();
        int suppressedViolations;

        void addViolation(String message) {
            if (violations.size() < MAX_REPORTED_VIOLATIONS) {
                violations.add(message);
            } else {
                suppressedViolations++;
            }
        }

        boolean hasViolations() {
            return !violations.isEmpty();
        }
    }

    private static final class RootNbtMetadata {
        boolean hasXPos;
        int xPosTagType;
        int xPos;
        boolean hasZPos;
        int zPosTagType;
        int zPos;
        boolean hasStatus;
        boolean hasInvalidStatusType;
        String statusValue;
        boolean hasSections;
        int sectionsTagType;
        int sectionsElemType;
        int sectionsCount;
        boolean hasPosition;
        int positionTagType;
        int[] position;
        boolean hasEntities;
        int entitiesTagType;
        boolean hasPoiSections;
        int poiSectionsTagType;
    }

    public static void main(String[] args) {
        CliOptions options;
        try {
            options = parseArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("USAGE_ERROR: " + e.getMessage());
            printUsage();
            System.exit(2);
            return;
        }

        if (options == null) {
            printUsage();
            System.exit(0);
            return;
        }

        ScanReport report = new ScanReport();
        try {
            runScan(options, report);
        } catch (Exception e) {
            report.addViolation("Unexpected scanner failure: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        if (!report.orphanedTmpFiles.isEmpty()) {
            System.err.println("DIAGNOSTIC: Found " + report.orphanedTmpFiles.size()
                    + " orphaned .tmp file(s) (non-fatal):");
            for (Path tmp : report.orphanedTmpFiles) {
                System.err.println("  [tmp] " + tmp);
            }
        }

        if (report.hasViolations()) {
            System.err.println("REGION_INTEGRITY_FAILED violations="
                    + (report.violations.size() + report.suppressedViolations)
                    + " mcaFiles=" + report.mcaFiles
                    + " terrainChunks=" + report.terrainChunks
                    + " entityChunks=" + report.entityChunks
                    + " poiChunks=" + report.poiChunks
                    + " yamlOk=" + report.yamlOk);
            for (String violation : report.violations) {
                System.err.println("  - " + violation);
            }
            if (report.suppressedViolations > 0) {
                System.err.println("  ... and " + report.suppressedViolations + " more violation(s) suppressed");
            }
            System.exit(1);
            return;
        }

        System.out.println("REGION_INTEGRITY_OK"
                + " mcaFiles=" + report.mcaFiles
                + " terrainChunks=" + report.terrainChunks
                + " entityChunks=" + report.entityChunks
                + " poiChunks=" + report.poiChunks
                + " yamlOk=" + report.yamlOk);
    }

    private static void printUsage() {
        System.err.println("Usage: java RegionIntegrityScanner --world <worldDir>"
                + " [--yaml <pillow.yml> [--sentinel-key <key> --sentinel-values <v1,v2>] [--expected-yaml <file>]...]"
                + " [--min-chunks <N>]"
                + " [--require-chunk <dim:cx,cz>]..."
                + " [--require-dimension <overworld|nether>]..."
                + " [--no-zero-mca]");
    }

    private static CliOptions parseArgs(String[] args) {
        Path worldDir = null;
        Path yamlPath = null;
        String sentinelKey = null;
        Set<String> sentinelValues = null;
        List<Path> expectedYamlPaths = new ArrayList<>();
        int minChunks = 0;
        List<ChunkKey> requiredChunks = new ArrayList<>();
        List<String> requiredDimensions = new ArrayList<>();
        boolean noZeroMca = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> {
                    return null;
                }
                case "--world" -> worldDir = Path.of(requireNextArg(args, ++i, "--world"));
                case "--yaml" -> yamlPath = Path.of(requireNextArg(args, ++i, "--yaml"));
                case "--sentinel-key" -> sentinelKey = requireNextArg(args, ++i, "--sentinel-key").trim();
                case "--sentinel-values" -> {
                    String raw = requireNextArg(args, ++i, "--sentinel-values");
                    sentinelValues = parseSentinelValues(raw);
                }
                case "--expected-yaml" -> expectedYamlPaths.add(Path.of(requireNextArg(args, ++i, "--expected-yaml")));
                case "--min-chunks" -> {
                    String raw = requireNextArg(args, ++i, "--min-chunks");
                    try {
                        minChunks = Integer.parseInt(raw);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("Invalid integer for --min-chunks: " + raw);
                    }
                    if (minChunks < 0) {
                        throw new IllegalArgumentException("--min-chunks must be >= 0, got: " + minChunks);
                    }
                }
                case "--require-chunk" -> {
                    String raw = requireNextArg(args, ++i, "--require-chunk");
                    requiredChunks.add(parseChunkKey(raw));
                }
                case "--require-dimension" -> {
                    String raw = requireNextArg(args, ++i, "--require-dimension");
                    requiredDimensions.add(normalizeDimension(raw));
                }
                case "--no-zero-mca" -> noZeroMca = true;
                default -> throw new IllegalArgumentException("Unknown argument: " + arg);
            }
        }

        if (worldDir == null) {
            throw new IllegalArgumentException("Missing required argument: --world <worldDir>");
        }
        if ((sentinelKey != null) != (sentinelValues != null)) {
            throw new IllegalArgumentException("--sentinel-key and --sentinel-values must be provided together");
        }
        if (sentinelKey != null && yamlPath == null) {
            throw new IllegalArgumentException("--sentinel-key/--sentinel-values require --yaml <path>");
        }
        if (!expectedYamlPaths.isEmpty() && yamlPath == null) {
            throw new IllegalArgumentException("--expected-yaml requires --yaml <path>");
        }
        if (sentinelKey != null && sentinelKey.isEmpty()) {
            throw new IllegalArgumentException("--sentinel-key must not be blank");
        }
        if (sentinelValues != null && sentinelValues.isEmpty()) {
            throw new IllegalArgumentException("--sentinel-values must contain at least one value");
        }

        return new CliOptions(
                worldDir,
                yamlPath,
                sentinelKey,
                sentinelValues,
                expectedYamlPaths,
                minChunks,
                requiredChunks,
                requiredDimensions,
                noZeroMca);
    }

    private static String requireNextArg(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static Set<String> parseSentinelValues(String raw) {
        Set<String> values = new LinkedHashSet<>();
        for (String part : raw.split(",", -1)) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }

    private static ChunkKey parseChunkKey(String spec) {
        int colon = spec.lastIndexOf(':');
        if (colon <= 0 || colon == spec.length() - 1) {
            throw new IllegalArgumentException("Invalid --require-chunk format (expected dim:cx,cz): " + spec);
        }
        String dim = normalizeDimension(spec.substring(0, colon));
        String coords = spec.substring(colon + 1);
        int comma = coords.indexOf(',');
        if (comma <= 0 || comma == coords.length() - 1 || coords.indexOf(',', comma + 1) != -1) {
            throw new IllegalArgumentException("Invalid chunk coordinates in --require-chunk (expected cx,cz): " + spec);
        }
        try {
            int cx = Integer.parseInt(coords.substring(0, comma).trim());
            int cz = Integer.parseInt(coords.substring(comma + 1).trim());
            return new ChunkKey(dim, cx, cz);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer coordinates in --require-chunk: " + spec);
        }
    }

    private static String normalizeDimension(String rawDim) {
        String norm = rawDim.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "overworld", "world", "minecraft:overworld" -> "overworld";
            case "nether", "the_nether", "minecraft:the_nether", "dim-1", "world_nether" -> "nether";
            default -> throw new IllegalArgumentException(
                    "Unsupported dimension (expected overworld or nether): " + rawDim);
        };
    }

    private static void runScan(CliOptions options, ScanReport report) {
        Path worldDir = options.worldDir().toAbsolutePath().normalize();
        if (!Files.exists(worldDir) || !Files.isDirectory(worldDir)) {
            report.addViolation("World directory does not exist or is not a directory: " + worldDir);
        } else {
            List<ScanTarget> targets = discoverScanTargets(worldDir);
            for (ScanTarget target : targets) {
                scanRegionDirectory(target, options.noZeroMca(), report);
            }
            for (ChunkKey required : options.requiredChunks()) {
                if (!report.verifiedTerrainChunks.contains(required)) {
                    report.addViolation("Required terrain chunk missing or failed verification: " + required);
                } else {
                    RootNbtMetadata meta = report.verifiedTerrainMeta.get(required);
                    String status = meta == null || meta.statusValue == null ? "" : meta.statusValue.trim().toLowerCase(Locale.ROOT);
                    if (!"minecraft:full".equals(status) && !"full".equals(status)) {
                        report.addViolation("Required terrain chunk is not FULL (" + required + ", status=" + status + ")");
                    }
                    if (meta == null || meta.sectionsCount <= 0) {
                        report.addViolation("Required terrain chunk has empty sections list (" + required + ")");
                    }
                }
            }
            for (String requiredDim : options.requiredDimensions()) {
                if (!report.verifiedTerrainDimensions.contains(requiredDim)) {
                    report.addViolation("Required dimension has no verified terrain chunks: " + requiredDim);
                }
            }
            if (report.terrainChunks < options.minChunks()) {
                report.addViolation("Verified terrain chunks (" + report.terrainChunks
                        + ") is below --min-chunks (" + options.minChunks() + ")");
            }
        }

        if (options.yamlPath() != null) {
            boolean ok = verifyYamlFile(
                    options.yamlPath(),
                    options.sentinelKey(),
                    options.sentinelValues(),
                    options.expectedYamlPaths(),
                    report);
            report.yamlOk = ok;
        }
    }

    private static List<ScanTarget> discoverScanTargets(Path worldDir) {
        List<ScanTarget> candidates = new ArrayList<>();

        // Overworld: legacy layout + Minecraft 26.3+ dimensions layout
        addDimensionTargets(candidates, "overworld", worldDir);
        addDimensionTargets(candidates, "overworld", worldDir.resolve("dimensions").resolve("minecraft").resolve("overworld"));

        // Nether inside worldDir: legacy DIM-1 + Minecraft 26.3+ dimensions layout
        addDimensionTargets(candidates, "nether", worldDir.resolve("DIM-1"));
        addDimensionTargets(candidates, "nether", worldDir.resolve("dimensions").resolve("minecraft").resolve("the_nether"));

        // Spigot sibling <world>_nether layout (e.g. world_nether/DIM-1 or world_nether/dimensions/minecraft/the_nether)
        Path parent = worldDir.getParent();
        Path worldName = worldDir.getFileName();
        if (parent != null && worldName != null) {
            Path siblingNether = parent.resolve(worldName.toString() + "_nether");
            if (Files.isDirectory(siblingNether)) {
                addDimensionTargets(candidates, "nether", siblingNether.resolve("DIM-1"));
                addDimensionTargets(candidates, "nether",
                        siblingNether.resolve("dimensions").resolve("minecraft").resolve("the_nether"));
            }
        }

        List<ScanTarget> resolved = new ArrayList<>();
        Set<Path> seenRealDirs = new HashSet<>();
        for (ScanTarget candidate : candidates) {
            if (!Files.isDirectory(candidate.directory())) {
                continue;
            }
            Path realDir;
            try {
                realDir = candidate.directory().toRealPath();
            } catch (IOException e) {
                realDir = candidate.directory().toAbsolutePath().normalize();
            }
            if (seenRealDirs.add(realDir)) {
                resolved.add(new ScanTarget(candidate.dimension(), candidate.kind(), candidate.directory()));
            }
        }
        return resolved;
    }

    private static void addDimensionTargets(List<ScanTarget> list, String dimension, Path baseDir) {
        list.add(new ScanTarget(dimension, RegionKind.TERRAIN, baseDir.resolve("region")));
        list.add(new ScanTarget(dimension, RegionKind.ENTITIES, baseDir.resolve("entities")));
        list.add(new ScanTarget(dimension, RegionKind.POI, baseDir.resolve("poi")));
    }

    private static void scanRegionDirectory(ScanTarget target, boolean noZeroMca, ScanReport report) {
        List<Path> mcaFiles = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(target.directory())) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".tmp")) {
                    report.orphanedTmpFiles.add(entry);
                } else if (name.endsWith(".mca") && Files.isRegularFile(entry)) {
                    mcaFiles.add(entry);
                }
            }
        } catch (IOException e) {
            report.addViolation("Failed to list directory " + target.directory() + ": " + e.getMessage());
            return;
        }

        mcaFiles.sort(Comparator.comparing(p -> p.getFileName().toString()));
        for (Path mcaFile : mcaFiles) {
            scanMcaFile(target, mcaFile, noZeroMca, report);
        }
    }

    private static void scanMcaFile(ScanTarget target, Path mcaPath, boolean noZeroMca, ScanReport report) {
        report.mcaFiles++;

        String fileName = mcaPath.getFileName().toString();
        Matcher matcher = MCA_FILENAME.matcher(fileName);
        if (!matcher.matches()) {
            report.addViolation(mcaPath + ": Invalid .mca filename (expected r.<rx>.<rz>.mca)");
            return;
        }

        final int regionX;
        final int regionZ;
        try {
            regionX = Integer.parseInt(matcher.group(1));
            regionZ = Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            report.addViolation(mcaPath + ": Region coordinates out of 32-bit int range");
            return;
        }

        try (FileChannel channel = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            long fileLength = channel.size();
            if (fileLength == 0L) {
                if (noZeroMca) {
                    report.addViolation(mcaPath + ": Region file is 0 bytes (--no-zero-mca enabled)");
                }
                return;
            }
            if (fileLength < HEADER_BYTES) {
                report.addViolation(mcaPath + ": Truncated region header (length=" + fileLength
                        + " bytes, must be 0 or >= " + HEADER_BYTES + ")");
                return;
            }

            byte[] header = new byte[HEADER_BYTES];
            readFully(channel, 0L, header);

            int[] offsets = new int[HEADER_ENTRIES];
            int[] lengths = new int[HEADER_ENTRIES];
            int[] rawSchemes = new int[HEADER_ENTRIES];
            int[] timestamps = new int[HEADER_ENTRIES];
            Map<Integer, Integer> sectorOwners = new HashMap<>();
            boolean[] slotHeaderValid = new boolean[HEADER_ENTRIES];
            byte[] chunkPrefix = new byte[5];

            // Pass 1: exact Anvil / Spigot RegionFile header, effective sector count, EOF, and overlap checks.
            for (int idx = 0; idx < HEADER_ENTRIES; idx++) {
                int entry = readIntBE(header, idx * 4);
                timestamps[idx] = readIntBE(header, SECTOR_BYTES + idx * 4);
                int offset = (entry >>> 8) & 0xFFFFFF;
                int count = entry & 0xFF;

                if (offset == 0 && count == 0) {
                    continue;
                }

                int expectedX = regionX * 32 + (idx & 31);
                int expectedZ = regionZ * 32 + (idx >> 5);
                String slotDesc = mcaPath + " slot=" + idx + " chunk=(" + expectedX + "," + expectedZ + ")";

                if (offset < 2) {
                    report.addViolation(slotDesc + ": Sector offset " + offset
                            + " overlaps 8 KiB region header (entry=0x" + Integer.toHexString(entry) + ")");
                    continue;
                }
                if (count == 0) {
                    report.addViolation(slotDesc + ": Non-zero sector offset " + offset
                            + " has zero sector count");
                    continue;
                }

                long byteOffset = (long) offset * SECTOR_BYTES;
                if (byteOffset + 5L > fileLength) {
                    report.addViolation(slotDesc + ": Chunk header at byte offset " + byteOffset
                            + " exceeds file length " + fileLength
                            + " (offset=" + offset + ", count=" + count + ", timestamp=" + timestamps[idx] + ")");
                    continue;
                }

                readFully(channel, byteOffset, chunkPrefix);
                int length = readIntBE(chunkPrefix, 0);
                int rawScheme = chunkPrefix[4] & 0xFF;
                boolean external = (rawScheme & 0x80) != 0;

                if (length < 1) {
                    report.addViolation(slotDesc + ": Invalid chunk payload length " + length + " (must be >= 1)");
                    continue;
                }

                final int effectiveCount;
                if (external) {
                    if (length != 1) {
                        report.addViolation(slotDesc + ": External chunk descriptor (.mcc) must have length == 1, got "
                                + length);
                        continue;
                    }
                    effectiveCount = count;
                } else {
                    if (length == 1) {
                        report.addViolation(slotDesc + ": Inline chunk has empty compressed payload (length=1)");
                        continue;
                    }
                    if (count == 255) {
                        // Legacy Spigot oversized chunk record: count=255 escapes to true sector span derived from length.
                        long neededSectors = (4L + (long) length + (SECTOR_BYTES - 1L)) / SECTOR_BYTES;
                        effectiveCount = Math.max(255, (int) neededSectors);
                    } else {
                        long sectorCapacity = (long) count * SECTOR_BYTES;
                        if (4L + (long) length > sectorCapacity) {
                            report.addViolation(slotDesc + ": Chunk length " + length
                                    + " (+4 header bytes) exceeds allocated "
                                    + count + " sector(s) (" + sectorCapacity + " bytes)");
                            continue;
                        }
                        effectiveCount = count;
                    }
                }

                long lastSectorStart = ((long) offset + effectiveCount - 1L) * SECTOR_BYTES;
                if (lastSectorStart >= fileLength) {
                    report.addViolation(slotDesc + ": Declared sector allocation [" + offset + ".."
                            + (offset + effectiveCount - 1) + "] extends past EOF (lastSectorStart="
                            + lastSectorStart + ", fileLength=" + fileLength + ")");
                    continue;
                }
                if (byteOffset + 4L + (long) length > fileLength) {
                    report.addViolation(slotDesc + ": Chunk payload end (" + (byteOffset + 4L + (long) length)
                            + ") exceeds file length " + fileLength);
                    continue;
                }

                boolean overlapDetected = false;
                for (int s = 0; s < effectiveCount; s++) {
                    int sector = offset + s;
                    Integer previousSlot = sectorOwners.putIfAbsent(sector, idx);
                    if (previousSlot != null) {
                        slotHeaderValid[previousSlot] = false;
                        if (!overlapDetected) {
                            int prevX = regionX * 32 + (previousSlot & 31);
                            int prevZ = regionZ * 32 + (previousSlot >> 5);
                            report.addViolation(slotDesc + ": Sector " + sector
                                    + " overlaps with slot=" + previousSlot + " chunk=(" + prevX + "," + prevZ + ")");
                            overlapDetected = true;
                        }
                    }
                }
                if (overlapDetected) {
                    continue;
                }

                offsets[idx] = offset;
                lengths[idx] = length;
                rawSchemes[idx] = rawScheme;
                slotHeaderValid[idx] = true;
            }

            // Pass 2: bounded payload read, full codec consumption, and strict NBT structural checks.
            for (int idx = 0; idx < HEADER_ENTRIES; idx++) {
                if (!slotHeaderValid[idx]) {
                    continue;
                }

                int offset = offsets[idx];
                int length = lengths[idx];
                int rawScheme = rawSchemes[idx];
                int expectedX = regionX * 32 + (idx & 31);
                int expectedZ = regionZ * 32 + (idx >> 5);
                String slotDesc = mcaPath + " slot=" + idx + " chunk=(" + expectedX + "," + expectedZ + ")";
                long byteOffset = (long) offset * SECTOR_BYTES;

                boolean external = (rawScheme & 0x80) != 0;
                int scheme = rawScheme & 0x7F;
                byte[] compressedPayload;

                if (external) {
                    Path mccPath = mcaPath.getParent().resolve("c." + expectedX + "." + expectedZ + ".mcc");
                    if (!Files.isRegularFile(mccPath)) {
                        report.addViolation(slotDesc + ": External chunk bit set (0x"
                                + Integer.toHexString(rawScheme) + ") but external file is missing: " + mccPath);
                        continue;
                    }
                    long mccSize = Files.size(mccPath);
                    if (mccSize <= 0L) {
                        report.addViolation(slotDesc + ": External chunk file is empty: " + mccPath);
                        continue;
                    }
                    if (mccSize > MAX_DECOMPRESSED_CHUNK_BYTES) {
                        report.addViolation(slotDesc + ": External chunk file exceeds safety limit of "
                                + MAX_DECOMPRESSED_CHUNK_BYTES + " bytes (size=" + mccSize + "): " + mccPath);
                        continue;
                    }
                    compressedPayload = Files.readAllBytes(mccPath);
                } else {
                    int payloadLen = length - 1;
                    if (payloadLen > MAX_DECOMPRESSED_CHUNK_BYTES) {
                        String kindLabel = (scheme == COMPRESSION_NONE) ? "Raw (uncompressed)" : "Inline compressed";
                        report.addViolation(slotDesc + ": " + kindLabel + " chunk payload (" + payloadLen
                                + " bytes) exceeds safety limit of " + MAX_DECOMPRESSED_CHUNK_BYTES + " bytes");
                        continue;
                    }
                    compressedPayload = new byte[payloadLen];
                    readFully(channel, byteOffset + 5L, compressedPayload);
                }

                byte[] nbtBytes;
                try {
                    nbtBytes = decompress(compressedPayload, scheme);
                } catch (Exception e) {
                    report.addViolation(slotDesc + ": Decompression failed (scheme=" + scheme
                            + (external ? ", external=.mcc" : "") + "): " + e.getMessage());
                    continue;
                }

                RootNbtMetadata meta;
                try {
                    meta = parseAndValidateRootNbt(nbtBytes);
                } catch (Exception e) {
                    report.addViolation(slotDesc + ": NBT validation failed: " + e.getMessage());
                    continue;
                }

                ChunkKey chunkKey = new ChunkKey(target.dimension(), expectedX, expectedZ);
                if (target.kind() == RegionKind.TERRAIN) {
                    if (!meta.hasXPos || meta.xPosTagType != TAG_INT || !meta.hasZPos || meta.zPosTagType != TAG_INT) {
                        report.addViolation(slotDesc + ": Terrain chunk root compound missing xPos or zPos TAG_Int");
                        continue;
                    }
                    if (meta.xPos != expectedX || meta.zPos != expectedZ) {
                        report.addViolation(slotDesc + ": Terrain chunk coordinate mismatch: NBT has ("
                                + meta.xPos + "," + meta.zPos + "), expected (" + expectedX + "," + expectedZ + ")");
                        continue;
                    }
                    if (!meta.hasStatus || meta.hasInvalidStatusType
                            || meta.statusValue == null || meta.statusValue.trim().isEmpty()) {
                        report.addViolation(slotDesc
                                + ": Terrain chunk root compound missing non-empty Status/status TAG_String");
                        continue;
                    }
                    if (!meta.hasSections || meta.sectionsTagType != TAG_LIST) {
                        report.addViolation(slotDesc
                                + ": Terrain chunk root compound missing sections TAG_List");
                        continue;
                    }
                    if (meta.sectionsCount > 0 && meta.sectionsElemType != TAG_COMPOUND) {
                        report.addViolation(slotDesc
                                + ": Terrain chunk sections TAG_List has non-compound element type " + meta.sectionsElemType);
                        continue;
                    }
                    if (report.verifiedTerrainChunks.add(chunkKey)) {
                        report.terrainChunks++;
                    }
                    report.verifiedTerrainMeta.put(chunkKey, meta);
                    report.verifiedTerrainDimensions.add(target.dimension());
                } else if (target.kind() == RegionKind.ENTITIES) {
                    if (!meta.hasPosition || meta.positionTagType != TAG_INT_ARRAY) {
                        report.addViolation(slotDesc
                                + ": Entity chunk root compound missing Position TAG_Int_Array");
                        continue;
                    }
                    if (meta.position == null || meta.position.length != 2) {
                        report.addViolation(slotDesc + ": Entity chunk Position tag is not an IntArray of length 2");
                        continue;
                    }
                    if (meta.position[0] != expectedX || meta.position[1] != expectedZ) {
                        report.addViolation(slotDesc + ": Entity chunk Position mismatch: NBT has ["
                                + meta.position[0] + "," + meta.position[1]
                                + "], expected [" + expectedX + "," + expectedZ + "]");
                        continue;
                    }
                    if (!meta.hasEntities || meta.entitiesTagType != TAG_LIST) {
                        report.addViolation(slotDesc
                                + ": Entity chunk root compound missing Entities TAG_List");
                        continue;
                    }
                    if (report.verifiedEntityChunks.add(chunkKey)) {
                        report.entityChunks++;
                    }
                } else {
                    if (!meta.hasPoiSections || meta.poiSectionsTagType != TAG_COMPOUND) {
                        report.addViolation(slotDesc
                                + ": POI chunk root compound missing Sections TAG_Compound");
                        continue;
                    }
                    if (report.verifiedPoiChunks.add(chunkKey)) {
                        report.poiChunks++;
                    }
                }
            }
        } catch (IOException e) {
            report.addViolation(mcaPath + ": I/O error reading region file: " + e.getMessage());
        }
    }

    private static void readFully(FileChannel channel, long position, byte[] dst) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(dst);
        long pos = position;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) {
                throw new EOFException("Unexpected EOF at offset " + pos + " while reading " + dst.length + " bytes");
            }
            pos += n;
        }
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static byte[] decompress(byte[] compressed, int scheme) throws IOException {
        return switch (scheme) {
            case COMPRESSION_GZIP -> decompressGzip(compressed);
            case COMPRESSION_ZLIB -> decompressZlib(compressed);
            case COMPRESSION_NONE -> {
                if (compressed.length > MAX_DECOMPRESSED_CHUNK_BYTES) {
                    throw new IOException("Raw (uncompressed) chunk exceeded safety limit of "
                            + MAX_DECOMPRESSED_CHUNK_BYTES + " bytes");
                }
                yield compressed;
            }
            case COMPRESSION_LZ4 -> decompressLz4ViaReflection(compressed);
            default -> throw new IOException("Unsupported or invalid compression scheme: " + scheme);
        };
    }

    private static byte[] decompressZlib(byte[] compressed) throws IOException {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buffer = new byte[8192];
            int total = 0;
            while (!inflater.finished()) {
                int n;
                try {
                    n = inflater.inflate(buffer);
                } catch (DataFormatException e) {
                    throw new IOException("Corrupt ZLIB stream: " + e.getMessage(), e);
                }
                if (n > 0) {
                    total += n;
                    if (total > MAX_DECOMPRESSED_CHUNK_BYTES) {
                        throw new IOException("Decompressed chunk exceeded safety limit of "
                                + MAX_DECOMPRESSED_CHUNK_BYTES + " bytes");
                    }
                    out.write(buffer, 0, n);
                } else if (inflater.needsDictionary()) {
                    throw new IOException("ZLIB stream requires a preset dictionary (unsupported)");
                } else if (inflater.needsInput()) {
                    throw new EOFException("ZLIB stream did not reach clean end-of-stream (truncated)");
                } else {
                    throw new IOException("ZLIB inflater made no progress");
                }
            }
            int remaining = inflater.getRemaining();
            if (remaining != 0) {
                throw new IOException("Trailing garbage after ZLIB end-of-stream ("
                        + remaining + " unconsumed byte(s))");
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static byte[] decompressGzip(byte[] compressed) throws IOException {
        if (compressed.length < 18) {
            throw new EOFException("Truncated GZIP stream (length=" + compressed.length + ", minimum=18)");
        }
        int id1 = compressed[0] & 0xFF;
        int id2 = compressed[1] & 0xFF;
        if (id1 != 0x1F || id2 != 0x8B) {
            throw new IOException("Invalid GZIP magic bytes: 0x" + Integer.toHexString(id1)
                    + " 0x" + Integer.toHexString(id2));
        }
        int cm = compressed[2] & 0xFF;
        if (cm != 8) {
            throw new IOException("Unsupported GZIP compression method: " + cm);
        }
        int flg = compressed[3] & 0xFF;
        if ((flg & 0xE0) != 0) {
            throw new IOException("Invalid GZIP header flags (reserved bits set): 0x" + Integer.toHexString(flg));
        }

        int pos = 10;
        if ((flg & 0x04) != 0) { // FEXTRA
            if (pos + 2 > compressed.length) {
                throw new EOFException("Truncated GZIP FEXTRA length");
            }
            int xlen = (compressed[pos] & 0xFF) | ((compressed[pos + 1] & 0xFF) << 8);
            pos += 2;
            if (pos + xlen > compressed.length) {
                throw new EOFException("Truncated GZIP FEXTRA payload");
            }
            pos += xlen;
        }
        if ((flg & 0x08) != 0) { // FNAME
            pos = skipNullTerminated(compressed, pos, "GZIP FNAME");
        }
        if ((flg & 0x10) != 0) { // FCOMMENT
            pos = skipNullTerminated(compressed, pos, "GZIP FCOMMENT");
        }
        if ((flg & 0x02) != 0) { // FHCRC
            if (pos + 2 > compressed.length) {
                throw new EOFException("Truncated GZIP FHCRC");
            }
            CRC32 headerCrc = new CRC32();
            headerCrc.update(compressed, 0, pos);
            int expectedCrc16 = (int) (headerCrc.getValue() & 0xFFFFL);
            int actualCrc16 = (compressed[pos] & 0xFF) | ((compressed[pos + 1] & 0xFF) << 8);
            if (actualCrc16 != expectedCrc16) {
                throw new IOException("GZIP header CRC16 mismatch");
            }
            pos += 2;
        }

        if (pos + 8 > compressed.length) {
            throw new EOFException("Truncated GZIP stream after header");
        }

        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(compressed, pos, compressed.length - pos);
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buffer = new byte[8192];
            CRC32 crc = new CRC32();
            int total = 0;

            while (!inflater.finished()) {
                int n;
                try {
                    n = inflater.inflate(buffer);
                } catch (DataFormatException e) {
                    throw new IOException("Corrupt GZIP deflate stream: " + e.getMessage(), e);
                }
                if (n > 0) {
                    total += n;
                    if (total > MAX_DECOMPRESSED_CHUNK_BYTES) {
                        throw new IOException("Decompressed chunk exceeded safety limit of "
                                + MAX_DECOMPRESSED_CHUNK_BYTES + " bytes");
                    }
                    crc.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                } else if (inflater.needsInput()) {
                    throw new EOFException("GZIP deflate stream did not reach clean end-of-stream (truncated)");
                } else if (inflater.needsDictionary()) {
                    throw new IOException("GZIP deflate stream requested dictionary (invalid)");
                } else {
                    throw new IOException("GZIP inflater made no progress");
                }
            }

            int remaining = inflater.getRemaining();
            if (remaining < 8) {
                throw new EOFException("Truncated GZIP trailer (remaining=" + remaining + " bytes, expected 8)");
            }
            if (remaining > 8) {
                throw new IOException("Trailing garbage after GZIP end-of-stream ("
                        + (remaining - 8) + " unconsumed byte(s))");
            }

            int trailerPos = compressed.length - 8;
            long expectedCrc32 = Integer.toUnsignedLong(readIntLE(compressed, trailerPos));
            long expectedIsize = Integer.toUnsignedLong(readIntLE(compressed, trailerPos + 4));
            if (crc.getValue() != expectedCrc32) {
                throw new IOException("GZIP CRC32 mismatch (computed=0x" + Long.toHexString(crc.getValue())
                        + ", trailer=0x" + Long.toHexString(expectedCrc32) + ")");
            }
            if (Integer.toUnsignedLong(total) != expectedIsize) {
                throw new IOException("GZIP ISIZE mismatch (computed=" + total + ", trailer=" + expectedIsize + ")");
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static int skipNullTerminated(byte[] data, int start, String fieldName) throws IOException {
        for (int i = start; i < data.length; i++) {
            if (data[i] == 0) {
                return i + 1;
            }
        }
        throw new EOFException("Unterminated " + fieldName);
    }

    private static byte[] decompressLz4ViaReflection(byte[] compressed) throws IOException {
        Class<?> lz4Class;
        try {
            lz4Class = Class.forName("net.jpountz.lz4.LZ4BlockInputStream");
        } catch (ClassNotFoundException e) {
            throw new IOException("Encountered LZ4-compressed chunk (scheme=4) but net.jpountz.lz4.LZ4BlockInputStream"
                    + " is not on the classpath; add lz4-java to the classpath to validate LZ4 regions");
        }

        try {
            Constructor<?> ctor = lz4Class.getConstructor(InputStream.class);
            ByteArrayInputStream bais = new ByteArrayInputStream(compressed);
            byte[] out;
            try (InputStream lz4Stream = (InputStream) ctor.newInstance(bais)) {
                out = readBounded(lz4Stream);
            }
            int remaining = bais.available();
            if (remaining != 0) {
                throw new IOException("Trailing garbage after LZ4 end-of-stream ("
                        + remaining + " unconsumed byte(s))");
            }
            return out;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("LZ4 decompression error: " + cause.getMessage(), cause);
        } catch (ReflectiveOperationException e) {
            throw new IOException("Failed to invoke net.jpountz.lz4.LZ4BlockInputStream: " + e.getMessage(), e);
        }
    }

    private static byte[] readBounded(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buffer = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > MAX_DECOMPRESSED_CHUNK_BYTES) {
                throw new IOException("Decompressed chunk exceeded safety limit of "
                        + MAX_DECOMPRESSED_CHUNK_BYTES + " bytes");
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    // =========================================================================
    // Self-contained Binary NBT Reader (Tags 0..12)
    // =========================================================================

    private static RootNbtMetadata parseAndValidateRootNbt(byte[] nbtBytes) throws IOException {
        if (nbtBytes.length == 0) {
            throw new EOFException("Empty decompressed NBT payload");
        }

        ByteArrayInputStream bais = new ByteArrayInputStream(nbtBytes);
        DataInputStream dis = new DataInputStream(bais);

        int rootType = dis.readUnsignedByte();
        if (rootType != TAG_COMPOUND) {
            throw new IOException("Expected root TAG_Compound (10), got tag type " + rootType);
        }
        // Root tag name (typically empty string "")
        dis.readUTF();

        RootNbtMetadata meta = new RootNbtMetadata();
        readCompound(dis, bais, 0, meta);

        int trailing = bais.available();
        if (trailing != 0) {
            throw new IOException("Trailing garbage after root TAG_Compound end (" + trailing + " extra byte(s))");
        }
        return meta;
    }

    private static void readCompound(DataInputStream dis, ByteArrayInputStream bais, int depth, RootNbtMetadata rootMeta)
            throws IOException {
        if (depth > MAX_NBT_DEPTH) {
            throw new IOException("NBT nesting depth exceeded limit (" + MAX_NBT_DEPTH + ")");
        }

        Set<String> seenKeys = new HashSet<>();
        while (true) {
            int tagType = dis.readUnsignedByte();
            if (tagType == TAG_END) {
                return;
            }
            if (tagType > TAG_LONG_ARRAY) {
                throw new IOException("Unknown NBT tag type: " + tagType);
            }
            String name = dis.readUTF();
            if (!seenKeys.add(name)) {
                throw new IOException("Duplicate key '" + name + "' inside TAG_Compound at depth " + depth);
            }
            if (depth == 0 && rootMeta != null) {
                if ("xPos".equals(name)) {
                    rootMeta.hasXPos = true;
                    rootMeta.xPosTagType = tagType;
                    if (tagType == TAG_INT) {
                        rootMeta.xPos = dis.readInt();
                        continue;
                    }
                } else if ("zPos".equals(name)) {
                    rootMeta.hasZPos = true;
                    rootMeta.zPosTagType = tagType;
                    if (tagType == TAG_INT) {
                        rootMeta.zPos = dis.readInt();
                        continue;
                    }
                } else if ("Status".equals(name) || "status".equals(name)) {
                    rootMeta.hasStatus = true;
                    if (tagType == TAG_STRING) {
                        String val = dis.readUTF();
                        if (rootMeta.statusValue == null || rootMeta.statusValue.trim().isEmpty()) {
                            rootMeta.statusValue = val;
                        }
                        continue;
                    } else {
                        rootMeta.hasInvalidStatusType = true;
                    }
                } else if ("sections".equals(name)) {
                    rootMeta.hasSections = true;
                    rootMeta.sectionsTagType = tagType;
                    if (tagType == TAG_LIST) {
                        int elemType = dis.readUnsignedByte();
                        int len = dis.readInt();
                        if (len < 0) {
                            throw new IOException("Negative sections TAG_List length: " + len);
                        }
                        if (elemType > TAG_LONG_ARRAY || (elemType == TAG_END && len > 0)) {
                            throw new IOException("Invalid sections TAG_List element type " + elemType + " for length " + len);
                        }
                        rootMeta.sectionsElemType = elemType;
                        rootMeta.sectionsCount = len;
                        for (int i = 0; i < len; i++) {
                            readPayload(elemType, dis, bais, depth + 2);
                        }
                        continue;
                    }
                } else if ("Position".equals(name)) {
                    rootMeta.hasPosition = true;
                    rootMeta.positionTagType = tagType;
                    if (tagType == TAG_INT_ARRAY) {
                        rootMeta.position = readIntArray(dis, bais);
                        continue;
                    }
                } else if ("Entities".equals(name)) {
                    rootMeta.hasEntities = true;
                    rootMeta.entitiesTagType = tagType;
                } else if ("Sections".equals(name)) {
                    rootMeta.hasPoiSections = true;
                    rootMeta.poiSectionsTagType = tagType;
                }
            }
            readPayload(tagType, dis, bais, depth + 1);
        }
    }

    private static void readPayload(int tagType, DataInputStream dis, ByteArrayInputStream bais, int depth)
            throws IOException {
        switch (tagType) {
            case TAG_BYTE -> dis.readByte();
            case TAG_SHORT -> dis.readShort();
            case TAG_INT -> dis.readInt();
            case TAG_LONG -> dis.readLong();
            case TAG_FLOAT -> dis.readFloat();
            case TAG_DOUBLE -> dis.readDouble();
            case TAG_BYTE_ARRAY -> {
                int len = dis.readInt();
                if (len < 0) {
                    throw new IOException("Negative TAG_Byte_Array length: " + len);
                }
                skipExact(bais, len, "TAG_Byte_Array");
            }
            case TAG_STRING -> dis.readUTF();
            case TAG_LIST -> {
                if (depth > MAX_NBT_DEPTH) {
                    throw new IOException("NBT nesting depth exceeded limit (" + MAX_NBT_DEPTH + ")");
                }
                int elemType = dis.readUnsignedByte();
                int len = dis.readInt();
                if (len < 0) {
                    throw new IOException("Negative TAG_List length: " + len);
                }
                if (elemType > TAG_LONG_ARRAY) {
                    throw new IOException("Unknown TAG_List element type: " + elemType);
                }
                if (elemType == TAG_END) {
                    if (len > 0) {
                        throw new IOException("TAG_List has TAG_End element type with non-zero length " + len);
                    }
                    return;
                }
                int minBytesPerElem = minElementBytes(elemType);
                if ((long) len * minBytesPerElem > bais.available()) {
                    throw new EOFException("Truncated TAG_List (elemType=" + elemType + ", len=" + len
                            + ", remaining=" + bais.available() + ")");
                }
                for (int i = 0; i < len; i++) {
                    readPayload(elemType, dis, bais, depth + 1);
                }
            }
            case TAG_COMPOUND -> readCompound(dis, bais, depth, null);
            case TAG_INT_ARRAY -> {
                int len = dis.readInt();
                if (len < 0) {
                    throw new IOException("Negative TAG_Int_Array length: " + len);
                }
                skipExact(bais, (long) len * 4L, "TAG_Int_Array");
            }
            case TAG_LONG_ARRAY -> {
                int len = dis.readInt();
                if (len < 0) {
                    throw new IOException("Negative TAG_Long_Array length: " + len);
                }
                skipExact(bais, (long) len * 8L, "TAG_Long_Array");
            }
            default -> throw new IOException("Unsupported NBT tag type: " + tagType);
        }
    }

    private static int[] readIntArray(DataInputStream dis, ByteArrayInputStream bais) throws IOException {
        int len = dis.readInt();
        if (len < 0) {
            throw new IOException("Negative TAG_Int_Array length: " + len);
        }
        long byteLen = (long) len * 4L;
        if (byteLen > bais.available()) {
            throw new EOFException("Truncated TAG_Int_Array (len=" + len + ", remaining=" + bais.available() + ")");
        }
        int[] values = new int[len];
        for (int i = 0; i < len; i++) {
            values[i] = dis.readInt();
        }
        return values;
    }

    private static void skipExact(ByteArrayInputStream bais, long bytesToSkip, String tagName) throws IOException {
        if (bytesToSkip < 0L || bytesToSkip > bais.available()) {
            throw new EOFException("Truncated " + tagName + " (need " + bytesToSkip
                    + " bytes, remaining=" + bais.available() + ")");
        }
        long skipped = bais.skip(bytesToSkip);
        if (skipped != bytesToSkip) {
            throw new EOFException("Short skip in " + tagName + " (expected " + bytesToSkip + ", skipped " + skipped + ")");
        }
    }

    private static int minElementBytes(int tagType) {
        return switch (tagType) {
            case TAG_BYTE, TAG_COMPOUND -> 1;
            case TAG_SHORT, TAG_STRING -> 2;
            case TAG_INT, TAG_FLOAT, TAG_BYTE_ARRAY, TAG_INT_ARRAY, TAG_LONG_ARRAY -> 4;
            case TAG_LIST -> 5;
            case TAG_LONG, TAG_DOUBLE -> 8;
            default -> 1;
        };
    }

    // =========================================================================
    // Pre-Reboot YAML Durability Verification
    // =========================================================================

    private static boolean verifyYamlFile(
            Path yamlPath,
            String sentinelKey,
            Set<String> sentinelValues,
            List<Path> expectedYamlPaths,
            ScanReport report) {
        Path normalized = yamlPath.toAbsolutePath().normalize();
        recordOrphanedYamlTmpFiles(normalized, report);

        Map<?, ?> rootMap = readAndParseYamlFile(normalized, "YAML file", report);
        if (rootMap == null) {
            return false;
        }

        if (!rootMap.containsKey("config-version")) {
            report.addViolation("YAML file missing required integer key 'config-version': " + normalized);
            return false;
        }
        Object configVersion = rootMap.get("config-version");
        if (!(configVersion instanceof Integer)) {
            String desc = configVersion == null
                    ? "null"
                    : configVersion.getClass().getSimpleName() + " (" + configVersion + ")";
            report.addViolation("YAML key 'config-version' must be an Integer, got " + desc + ": " + normalized);
            return false;
        }

        if (sentinelKey != null) {
            String[] segments = sentinelKey.split("\\.");
            Object current = rootMap;
            StringBuilder walked = new StringBuilder();
            for (int i = 0; i < segments.length; i++) {
                String seg = segments[i];
                if (i > 0) {
                    walked.append('.');
                }
                walked.append(seg);

                if (!(current instanceof Map<?, ?> map)) {
                    report.addViolation("YAML sentinel path '" + sentinelKey + "' failed at '" + walked
                            + "': parent is not a mapping");
                    return false;
                }
                if (!map.containsKey(seg)) {
                    report.addViolation("YAML sentinel key missing at '" + walked + "' in " + normalized);
                    return false;
                }
                current = map.get(seg);
            }

            if (current == null) {
                report.addViolation("YAML sentinel key '" + sentinelKey + "' is null in " + normalized);
                return false;
            }
            if (current instanceof Map<?, ?> || current instanceof List<?> || current instanceof Iterable<?>) {
                report.addViolation("YAML sentinel key '" + sentinelKey + "' must be a scalar, got "
                        + current.getClass().getSimpleName() + " in " + normalized);
                return false;
            }
            if (!(current instanceof String || current instanceof Number || current instanceof Boolean)) {
                report.addViolation("YAML sentinel key '" + sentinelKey + "' has unsupported non-scalar type "
                        + current.getClass().getSimpleName() + " in " + normalized);
                return false;
            }
            if (current instanceof String s && s.isEmpty()) {
                report.addViolation("YAML sentinel key '" + sentinelKey + "' is an empty string in " + normalized);
                return false;
            }

            String actualValue = String.valueOf(current);
            if (!sentinelValues.contains(actualValue)) {
                report.addViolation("YAML sentinel key '" + sentinelKey + "' has unexpected value '" + actualValue
                        + "' (type=" + current.getClass().getSimpleName()
                        + ", allowed=" + sentinelValues + ") in " + normalized);
                return false;
            }
        }

        if (expectedYamlPaths != null && !expectedYamlPaths.isEmpty()) {
            List<Map<?, ?>> expectedMaps = new ArrayList<>(expectedYamlPaths.size());
            for (Path expectedPath : expectedYamlPaths) {
                Path normExpected = expectedPath.toAbsolutePath().normalize();
                Map<?, ?> expectedMap = readAndParseYamlFile(normExpected, "Expected YAML file", report);
                if (expectedMap == null) {
                    return false;
                }
                expectedMaps.add(expectedMap);
            }

            boolean matched = false;
            String firstDiff = null;
            for (int i = 0; i < expectedMaps.size(); i++) {
                String diff = describeFirstYamlDiff("$", rootMap, expectedMaps.get(i));
                if (diff == null) {
                    matched = true;
                    break;
                }
                if (firstDiff == null) {
                    firstDiff = expectedYamlPaths.get(i).getFileName() + ": " + diff;
                }
            }

            if (!matched) {
                report.addViolation("YAML file " + normalized + " does not semantically match any of the "
                        + expectedMaps.size() + " expected complete document(s) (first diff vs " + firstDiff + ")");
                return false;
            }
        }

        return true;
    }

    private static Map<?, ?> readAndParseYamlFile(Path normalized, String label, ScanReport report) {
        if (!Files.exists(normalized) || !Files.isRegularFile(normalized)) {
            report.addViolation(label + " missing or not a regular file: " + normalized);
            return null;
        }

        byte[] raw;
        try {
            raw = Files.readAllBytes(normalized);
        } catch (IOException e) {
            report.addViolation("Failed to read " + label + " " + normalized + ": " + e.getMessage());
            return null;
        }

        if (raw.length == 0) {
            report.addViolation(label + " is empty (0 bytes): " + normalized);
            return null;
        }

        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == 0) {
                report.addViolation(label + " contains NUL byte (0x00) at offset " + i + ": " + normalized);
                return null;
            }
        }

        String content;
        try {
            content = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            report.addViolation(label + " is not valid UTF-8 (" + e.getMessage() + "): " + normalized);
            return null;
        }

        Map<?, ?> rootMap;
        try {
            rootMap = parseYamlToMap(content);
        } catch (Exception e) {
            report.addViolation(label + " parse failed for " + normalized + ": " + e.getMessage());
            return null;
        }

        if (rootMap == null || rootMap.isEmpty()) {
            report.addViolation(label + " parsed to an empty or non-mapping document: " + normalized);
            return null;
        }

        return rootMap;
    }

    private static String describeFirstYamlDiff(String path, Object actual, Object expected) {
        if (actual == null && expected == null) {
            return null;
        }
        if (actual == null || expected == null) {
            return "at " + path + " expected " + describeYamlValue(expected) + " but got " + describeYamlValue(actual);
        }
        if (actual instanceof Map<?, ?> actualMap && expected instanceof Map<?, ?> expectedMap) {
            for (Map.Entry<?, ?> entry : expectedMap.entrySet()) {
                Object key = entry.getKey();
                if (!actualMap.containsKey(key)) {
                    return "missing key '" + key + "' at " + path;
                }
                String childDiff = describeFirstYamlDiff(path + "." + key, actualMap.get(key), entry.getValue());
                if (childDiff != null) {
                    return childDiff;
                }
            }
            for (Object key : actualMap.keySet()) {
                if (!expectedMap.containsKey(key)) {
                    return "unexpected extra key '" + key + "' at " + path;
                }
            }
            return null;
        }
        if (actual instanceof List<?> actualList && expected instanceof List<?> expectedList) {
            if (actualList.size() != expectedList.size()) {
                return "list length mismatch at " + path + " (expected " + expectedList.size()
                        + ", got " + actualList.size() + ")";
            }
            for (int i = 0; i < expectedList.size(); i++) {
                String childDiff = describeFirstYamlDiff(path + "[" + i + "]", actualList.get(i), expectedList.get(i));
                if (childDiff != null) {
                    return childDiff;
                }
            }
            return null;
        }
        if (!actual.getClass().equals(expected.getClass()) || !Objects.equals(actual, expected)) {
            return "value mismatch at " + path + " (expected " + describeYamlValue(expected)
                    + ", got " + describeYamlValue(actual) + ")";
        }
        return null;
    }

    private static String describeYamlValue(Object v) {
        if (v == null) {
            return "null";
        }
        return v.getClass().getSimpleName() + "(" + v + ")";
    }

    private static void recordOrphanedYamlTmpFiles(Path yamlPath, ScanReport report) {
        Path parent = yamlPath.getParent();
        Path fileName = yamlPath.getFileName();
        if (parent == null || fileName == null || !Files.isDirectory(parent)) {
            return;
        }
        String baseName = fileName.toString();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(parent)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".tmp") && name.startsWith(baseName)) {
                    report.orphanedTmpFiles.add(entry);
                }
            }
        } catch (IOException ignored) {
            // Diagnostic only.
        }
    }

    private static Map<?, ?> parseYamlToMap(String content) throws IOException {
        Map<?, ?> snakeResult = tryParseWithSnakeYaml(content);
        if (snakeResult != null) {
            return snakeResult;
        }
        return SimpleYamlParser.parse(content);
    }

    private static Map<?, ?> tryParseWithSnakeYaml(String content) throws IOException {
        Class<?> yamlClass;
        try {
            yamlClass = Class.forName("org.yaml.snakeyaml.Yaml");
        } catch (ClassNotFoundException e) {
            return null;
        }

        try {
            Object yaml = instantiateStrictSnakeYaml(yamlClass);
            Method loadMethod = yamlClass.getMethod("load", String.class);
            Object parsed = loadMethod.invoke(yaml, content);
            if (parsed == null) {
                throw new IOException("SnakeYAML returned null (empty document)");
            }
            if (!(parsed instanceof Map<?, ?> map)) {
                throw new IOException("SnakeYAML root is not a Map (got " + parsed.getClass().getSimpleName() + ")");
            }
            return map;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IOException("SnakeYAML error: " + cause.getMessage(), cause);
        } catch (ReflectiveOperationException e) {
            throw new IOException("Failed to invoke SnakeYAML: " + e.getMessage(), e);
        }
    }

    private static Object instantiateStrictSnakeYaml(Class<?> yamlClass) throws ReflectiveOperationException {
        Class<?> loaderOptionsClass = Class.forName("org.yaml.snakeyaml.LoaderOptions");
        Object loaderOptions = loaderOptionsClass.getDeclaredConstructor().newInstance();
        Method setAllowDuplicateKeys = loaderOptionsClass.getMethod("setAllowDuplicateKeys", boolean.class);
        setAllowDuplicateKeys.invoke(loaderOptions, Boolean.FALSE);

        try {
            Class<?> baseCtorClass = Class.forName("org.yaml.snakeyaml.constructor.BaseConstructor");
            Class<?> safeCtorClass = Class.forName("org.yaml.snakeyaml.constructor.SafeConstructor");
            Constructor<?> safeCtor = safeCtorClass.getConstructor(loaderOptionsClass);
            Object safeConstructor = safeCtor.newInstance(loaderOptions);
            Constructor<?> yamlCtor = yamlClass.getConstructor(baseCtorClass);
            return yamlCtor.newInstance(safeConstructor);
        } catch (NoSuchMethodException | ClassNotFoundException ignored) {
            Constructor<?> yamlCtor = yamlClass.getConstructor(loaderOptionsClass);
            return yamlCtor.newInstance(loaderOptions);
        }
    }

    /**
     * Strict, zero-dependency indentation-aware YAML subset parser used when SnakeYAML is absent.
     * Supports nested block mappings, block sequences, quoted/unquoted scalars, block scalars
     * ({@code |} / {@code >}), comments, and inline flow collections ({@code []} / {@code {}}),
     * while rejecting truncated lines, unclosed quotes/brackets, tab indentation, and broken nesting.
     */
    private static final class SimpleYamlParser {

        private static final Pattern INTEGER_SCALAR = Pattern.compile("^[+-]?(?:0|[1-9][0-9]*)$");
        private static final Pattern FLOAT_SCALAR = Pattern.compile(
                "^[+-]?(?:[0-9]+\\.[0-9]*(?:[eE][+-]?[0-9]+)?|\\.[0-9]+(?:[eE][+-]?[0-9]+)?|[0-9]+[eE][+-]?[0-9]+)$");

        private record Frame(int indent, boolean isMap, Map<String, Object> map, List<Object> list) {}

        private record PendingKey(Map<String, Object> map, String key, int indent) {}

        private static Map<String, Object> parse(String content) throws IOException {
            // Strip optional UTF-8 BOM
            String normalized = content.startsWith("\uFEFF") ? content.substring(1) : content;
            String[] lines = normalized.split("\\r?\\n", -1);

            Map<String, Object> root = new LinkedHashMap<>();
            Deque<Frame> stack = new ArrayDeque<>();
            PendingKey pendingKey = null;
            int blockScalarParentIndent = -1;
            StringBuilder blockScalarBuffer = null;
            Map<String, Object> blockScalarTargetMap = null;
            String blockScalarTargetKey = null;

            for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
                int lineNo = lineIdx + 1;
                String rawLine = lines[lineIdx];

                // Reject illegal ASCII control characters (allow \t inside content/comments, never as indentation).
                for (int c = 0; c < rawLine.length(); c++) {
                    char ch = rawLine.charAt(c);
                    if ((ch < 0x20 && ch != '\t') || ch == 0x7F) {
                        throw new IOException("Illegal control character (0x" + Integer.toHexString(ch)
                                + ") at line " + lineNo);
                    }
                }

                // Active block scalar (| or >) consumes blank lines and deeper-indented lines verbatim.
                if (blockScalarParentIndent >= 0) {
                    if (rawLine.trim().isEmpty()) {
                        blockScalarBuffer.append('\n');
                        continue;
                    }
                    int indent = countLeadingSpacesAllowingTabsCheck(rawLine, lineNo, false);
                    if (indent > blockScalarParentIndent) {
                        if (blockScalarBuffer.length() > 0) {
                            blockScalarBuffer.append('\n');
                        }
                        blockScalarBuffer.append(rawLine.substring(Math.min(indent, rawLine.length())));
                        continue;
                    }
                    blockScalarTargetMap.put(blockScalarTargetKey, blockScalarBuffer.toString());
                    blockScalarParentIndent = -1;
                    blockScalarBuffer = null;
                    blockScalarTargetMap = null;
                    blockScalarTargetKey = null;
                }

                String trimmed = rawLine.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if ("---".equals(trimmed) || "...".equals(trimmed)) {
                    continue;
                }

                int indent = countLeadingSpacesAllowingTabsCheck(rawLine, lineNo, true);
                String body = rawLine.substring(indent);
                boolean isSeqItem = body.equals("-") || body.startsWith("- ");

                if (stack.isEmpty()) {
                    if (isSeqItem) {
                        throw new IOException("Root YAML document must be a mapping, found sequence at line " + lineNo);
                    }
                    stack.push(new Frame(indent, true, root, null));
                }

                if (pendingKey != null) {
                    if (isSeqItem && indent >= pendingKey.indent()) {
                        List<Object> childList = new ArrayList<>();
                        pendingKey.map().put(pendingKey.key(), childList);
                        stack.push(new Frame(indent, false, null, childList));
                        pendingKey = null;
                    } else if (!isSeqItem && indent > pendingKey.indent()) {
                        Map<String, Object> childMap = new LinkedHashMap<>();
                        pendingKey.map().put(pendingKey.key(), childMap);
                        stack.push(new Frame(indent, true, childMap, null));
                        pendingKey = null;
                    } else {
                        pendingKey = null;
                    }
                }

                while (stack.size() > 1 && stack.peek().indent() > indent) {
                    stack.pop();
                }
                if (!isSeqItem && stack.size() > 1 && !stack.peek().isMap() && stack.peek().indent() == indent) {
                    stack.pop();
                }

                Frame current = stack.peek();
                if (current == null || current.indent() != indent) {
                    throw new IOException("Invalid YAML indentation at line " + lineNo
                            + " (indent=" + indent + ", expected=" + (current == null ? 0 : current.indent()) + ")");
                }

                if (isSeqItem) {
                    if (current.isMap()) {
                        throw new IOException("Unexpected sequence item inside mapping at line " + lineNo);
                    }
                    String afterDash = body.length() <= 1 ? "" : body.substring(1);
                    int leadingSpacesAfterDash = 0;
                    while (leadingSpacesAfterDash < afterDash.length() && afterDash.charAt(leadingSpacesAfterDash) == ' ') {
                        leadingSpacesAfterDash++;
                    }
                    String itemText = afterDash.trim();
                    if (itemText.isEmpty() || itemText.startsWith("#")) {
                        current.list().add(null);
                        continue;
                    }
                    int colonIdx = findMappingColon(itemText, lineNo);
                    if (colonIdx > 0) {
                        // Inline mapping entry starting on the sequence dash line: "- key: value"
                        Map<String, Object> itemMap = new LinkedHashMap<>();
                        current.list().add(itemMap);
                        int itemMapIndent = indent + 1 + leadingSpacesAfterDash;
                        stack.push(new Frame(itemMapIndent, true, itemMap, null));
                        PendingKey maybePending = parseMappingLine(itemText, colonIdx, itemMapIndent, itemMap, lineNo);
                        if (maybePending != null) {
                            pendingKey = maybePending;
                        }
                    } else {
                        String cleanedItem = stripInlineComment(itemText, lineNo);
                        current.list().add(cleanedItem.isEmpty() ? null : parseScalarOrFlow(cleanedItem, lineNo));
                    }
                } else {
                    if (!current.isMap()) {
                        throw new IOException("Expected sequence item '-' at line " + lineNo);
                    }
                    int colonIdx = findMappingColon(body, lineNo);
                    if (colonIdx <= 0) {
                        throw new IOException("Malformed YAML mapping entry (missing ':') at line " + lineNo
                                + ": " + truncateForMessage(body));
                    }
                    String rawVal = body.substring(colonIdx + 1).trim();
                    String strippedVal = stripInlineComment(rawVal, lineNo);
                    if (isBlockScalarIndicator(strippedVal)) {
                        String key = parseKey(body.substring(0, colonIdx), lineNo);
                        if (current.map().containsKey(key)) {
                            throw new IOException("Duplicate YAML mapping key '" + key + "' at line " + lineNo);
                        }
                        current.map().put(key, "");
                        blockScalarParentIndent = indent;
                        blockScalarBuffer = new StringBuilder();
                        blockScalarTargetMap = current.map();
                        blockScalarTargetKey = key;
                    } else {
                        pendingKey = parseMappingLine(body, colonIdx, indent, current.map(), lineNo);
                    }
                }
            }

            if (blockScalarParentIndent >= 0) {
                blockScalarTargetMap.put(blockScalarTargetKey, blockScalarBuffer.toString());
            }

            return root;
        }

        private static int countLeadingSpacesAllowingTabsCheck(String line, int lineNo, boolean rejectTabs)
                throws IOException {
            int i = 0;
            while (i < line.length()) {
                char ch = line.charAt(i);
                if (ch == ' ') {
                    i++;
                } else if (ch == '\t') {
                    if (rejectTabs) {
                        throw new IOException("Tab character used in YAML indentation at line " + lineNo);
                    }
                    break;
                } else {
                    break;
                }
            }
            return i;
        }

        private static PendingKey parseMappingLine(
                String line, int colonIdx, int indent, Map<String, Object> targetMap, int lineNo) throws IOException {
            String key = parseKey(line.substring(0, colonIdx), lineNo);
            if (targetMap.containsKey(key)) {
                throw new IOException("Duplicate YAML mapping key '" + key + "' at line " + lineNo);
            }
            String rawVal = line.substring(colonIdx + 1).trim();
            String cleaned = stripInlineComment(rawVal, lineNo);
            if (cleaned.isEmpty()) {
                targetMap.put(key, null);
                return new PendingKey(targetMap, key, indent);
            }
            Object parsedValue = parseScalarOrFlow(cleaned, lineNo);
            targetMap.put(key, parsedValue);
            return null;
        }

        private static String parseKey(String rawKey, int lineNo) throws IOException {
            String trimmed = rawKey.trim();
            if (trimmed.isEmpty()) {
                throw new IOException("Empty YAML mapping key at line " + lineNo);
            }
            if (trimmed.startsWith("\"") || trimmed.startsWith("'")) {
                return parseQuotedString(trimmed, lineNo);
            }
            return trimmed;
        }

        private static int findMappingColon(String text, int lineNo) throws IOException {
            boolean inSingle = false;
            boolean inDouble = false;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (inSingle) {
                    if (ch == '\'') {
                        if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                            i++;
                        } else {
                            inSingle = false;
                        }
                    }
                    continue;
                }
                if (inDouble) {
                    if (ch == '\\' && i + 1 < text.length()) {
                        i++;
                    } else if (ch == '"') {
                        inDouble = false;
                    }
                    continue;
                }
                if (ch == '\'') {
                    inSingle = true;
                } else if (ch == '"') {
                    inDouble = true;
                } else if (ch == ':') {
                    if (i + 1 == text.length() || text.charAt(i + 1) == ' ' || text.charAt(i + 1) == '\t') {
                        return i;
                    }
                } else if (ch == '#' && (i == 0 || text.charAt(i - 1) == ' ' || text.charAt(i - 1) == '\t')) {
                    break;
                }
            }
            if (inSingle || inDouble) {
                throw new IOException("Unterminated quoted string at line " + lineNo);
            }
            return -1;
        }

        private static String stripInlineComment(String value, int lineNo) throws IOException {
            boolean inSingle = false;
            boolean inDouble = false;
            for (int i = 0; i < value.length(); i++) {
                char ch = value.charAt(i);
                if (inSingle) {
                    if (ch == '\'') {
                        if (i + 1 < value.length() && value.charAt(i + 1) == '\'') {
                            i++;
                        } else {
                            inSingle = false;
                        }
                    }
                    continue;
                }
                if (inDouble) {
                    if (ch == '\\' && i + 1 < value.length()) {
                        i++;
                    } else if (ch == '"') {
                        inDouble = false;
                    }
                    continue;
                }
                if (ch == '\'') {
                    inSingle = true;
                } else if (ch == '"') {
                    inDouble = true;
                } else if (ch == '#' && (i == 0 || value.charAt(i - 1) == ' ' || value.charAt(i - 1) == '\t')) {
                    return value.substring(0, i).trim();
                }
            }
            if (inSingle || inDouble) {
                throw new IOException("Unterminated quoted value at line " + lineNo);
            }
            return value.trim();
        }

        private static boolean isBlockScalarIndicator(String val) {
            if (val.isEmpty()) {
                return false;
            }
            char first = val.charAt(0);
            if (first != '|' && first != '>') {
                return false;
            }
            for (int i = 1; i < val.length(); i++) {
                char ch = val.charAt(i);
                if (ch != '-' && ch != '+' && (ch < '1' || ch > '9')) {
                    return false;
                }
            }
            return true;
        }

        private static Object parseScalarOrFlow(String val, int lineNo) throws IOException {
            if (val.startsWith("\"") || val.startsWith("'")) {
                return parseQuotedString(val, lineNo);
            }
            if (val.startsWith("[")) {
                return parseFlowList(val, lineNo);
            }
            if (val.startsWith("{")) {
                return parseFlowMap(val, lineNo);
            }
            return parseUnquotedScalar(val);
        }

        private static Object parseUnquotedScalar(String val) {
            if ("null".equals(val) || "Null".equals(val) || "NULL".equals(val) || "~".equals(val)) {
                return null;
            }
            if ("true".equals(val) || "True".equals(val) || "TRUE".equals(val)) {
                return Boolean.TRUE;
            }
            if ("false".equals(val) || "False".equals(val) || "FALSE".equals(val)) {
                return Boolean.FALSE;
            }
            if (INTEGER_SCALAR.matcher(val).matches()) {
                try {
                    long parsed = Long.parseLong(val);
                    if (parsed >= Integer.MIN_VALUE && parsed <= Integer.MAX_VALUE) {
                        return Integer.valueOf((int) parsed);
                    }
                    return Long.valueOf(parsed);
                } catch (NumberFormatException ignored) {
                    return val;
                }
            }
            if (FLOAT_SCALAR.matcher(val).matches()) {
                try {
                    return Double.valueOf(Double.parseDouble(val));
                } catch (NumberFormatException ignored) {
                    return val;
                }
            }
            return val;
        }

        private static String parseQuotedString(String val, int lineNo) throws IOException {
            char quote = val.charAt(0);
            StringBuilder out = new StringBuilder();
            int i = 1;
            boolean closed = false;
            while (i < val.length()) {
                char ch = val.charAt(i);
                if (quote == '\'') {
                    if (ch == '\'') {
                        if (i + 1 < val.length() && val.charAt(i + 1) == '\'') {
                            out.append('\'');
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    out.append(ch);
                    i++;
                } else {
                    if (ch == '\\') {
                        if (i + 1 >= val.length()) {
                            throw new IOException("Trailing escape in double-quoted string at line " + lineNo);
                        }
                        char esc = val.charAt(i + 1);
                        switch (esc) {
                            case 'n' -> out.append('\n');
                            case 'r' -> out.append('\r');
                            case 't' -> out.append('\t');
                            case '"' -> out.append('"');
                            case '\\' -> out.append('\\');
                            default -> out.append(esc);
                        }
                        i += 2;
                        continue;
                    }
                    if (ch == '"') {
                        closed = true;
                        i++;
                        break;
                    }
                    out.append(ch);
                    i++;
                }
            }
            if (!closed) {
                throw new IOException("Unterminated quoted string at line " + lineNo);
            }
            String trailing = val.substring(i).trim();
            if (!trailing.isEmpty()) {
                throw new IOException("Unexpected trailing tokens after quoted string at line " + lineNo
                        + ": " + truncateForMessage(trailing));
            }
            return out.toString();
        }

        private static List<Object> parseFlowList(String val, int lineNo) throws IOException {
            if (!val.endsWith("]")) {
                throw new IOException("Unclosed inline flow sequence '[' at line " + lineNo);
            }
            String inner = val.substring(1, val.length() - 1).trim();
            List<Object> list = new ArrayList<>();
            if (inner.isEmpty()) {
                return list;
            }
            for (String item : splitFlowElements(inner, lineNo)) {
                list.add(parseScalarOrFlow(item, lineNo));
            }
            return list;
        }

        private static Map<String, Object> parseFlowMap(String val, int lineNo) throws IOException {
            if (!val.endsWith("}")) {
                throw new IOException("Unclosed inline flow mapping '{' at line " + lineNo);
            }
            String inner = val.substring(1, val.length() - 1).trim();
            Map<String, Object> map = new LinkedHashMap<>();
            if (inner.isEmpty()) {
                return map;
            }
            for (String entry : splitFlowElements(inner, lineNo)) {
                int colon = findMappingColon(entry, lineNo);
                if (colon <= 0) {
                    throw new IOException("Malformed inline flow mapping entry at line " + lineNo + ": " + entry);
                }
                String k = parseKey(entry.substring(0, colon), lineNo);
                if (map.containsKey(k)) {
                    throw new IOException("Duplicate YAML mapping key '" + k + "' in flow mapping at line " + lineNo);
                }
                String v = entry.substring(colon + 1).trim();
                map.put(k, v.isEmpty() ? null : parseScalarOrFlow(v, lineNo));
            }
            return map;
        }

        private static List<String> splitFlowElements(String inner, int lineNo) throws IOException {
            List<String> parts = new ArrayList<>();
            int depth = 0;
            boolean inSingle = false;
            boolean inDouble = false;
            int start = 0;
            for (int i = 0; i < inner.length(); i++) {
                char ch = inner.charAt(i);
                if (inSingle) {
                    if (ch == '\'') {
                        if (i + 1 < inner.length() && inner.charAt(i + 1) == '\'') {
                            i++;
                        } else {
                            inSingle = false;
                        }
                    }
                    continue;
                }
                if (inDouble) {
                    if (ch == '\\' && i + 1 < inner.length()) {
                        i++;
                    } else if (ch == '"') {
                        inDouble = false;
                    }
                    continue;
                }
                if (ch == '\'') {
                    inSingle = true;
                } else if (ch == '"') {
                    inDouble = true;
                } else if (ch == '[' || ch == '{') {
                    depth++;
                } else if (ch == ']' || ch == '}') {
                    depth--;
                    if (depth < 0) {
                        throw new IOException("Unbalanced closing bracket/brace in flow collection at line " + lineNo);
                    }
                } else if (ch == ',' && depth == 0) {
                    parts.add(inner.substring(start, i).trim());
                    start = i + 1;
                }
            }
            if (depth != 0 || inSingle || inDouble) {
                throw new IOException("Unbalanced flow collection or quote at line " + lineNo);
            }
            String tail = inner.substring(start).trim();
            if (!tail.isEmpty()) {
                parts.add(tail);
            }
            return parts;
        }

        private static String truncateForMessage(String text) {
            return text.length() <= 80 ? text : text.substring(0, 80) + "...";
        }
    }
}
