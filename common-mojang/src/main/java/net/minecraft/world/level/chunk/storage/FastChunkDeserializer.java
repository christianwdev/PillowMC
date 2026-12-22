package net.minecraft.world.level.chunk.storage;

import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortList;
import java.io.DataOutput;
import java.io.EOFException;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.jspecify.annotations.Nullable;

/**
 * Fork optimization: Zero-DFU fast serializer/deserializer for Anvil chunk sections (block_states, biomes)
 * and direct streaming NBT wire codec bypassing intermediate CompoundTag/ListTag/LongArrayTag AST trees.
 * Returns null/false on any malformed, legacy, or unexpected entry so callers seamlessly fall back
 * to stock NbtIo + DataFixerUpper codecs for 100% 1:1 parity.
 */
public final class FastChunkDeserializer {

    private static final byte TAG_END = 0;
    private static final byte TAG_BYTE = 1;
    private static final byte TAG_SHORT = 2;
    private static final byte TAG_INT = 3;
    private static final byte TAG_LONG = 4;
    private static final byte TAG_BYTE_ARRAY = 7;
    private static final byte TAG_STRING = 8;
    private static final byte TAG_LIST = 9;
    private static final byte TAG_COMPOUND = 10;
    private static final byte TAG_LONG_ARRAY = 12;

    private static volatile @Nullable Map<String, Block> BLOCK_BY_NAME;
    private static volatile @Nullable Map<String, Fluid> FLUID_BY_NAME;
    private static volatile @Nullable Map<String, ChunkStatus> STATUS_BY_NAME;
    private static final Map<String, Heightmap.Types> HEIGHTMAP_BY_KEY;
    // PillowMC: reload-safe single-entry biome lookup cache avoids pinning old registries across reloads
    private record BiomeLookupCache(IdMap<Holder<Biome>> idMap, Map<String, Holder<Biome>> lookup) {}
    private static volatile @Nullable BiomeLookupCache LAST_BIOME_CACHE;
    // PillowMC: JMM-safe acquire/release NBT palette tag cache per BlockState and immutable Identifier->StringTag biome cache
    private static final Tag[] BLOCK_STATE_TAG_CACHE = new Tag[65536];
    private static final VarHandle TAG_CACHE_HANDLE = MethodHandles.arrayElementVarHandle(Tag[].class);
    private static final ConcurrentHashMap<BlockState, Tag> BLOCK_STATE_TAG_OVERFLOW = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Identifier, StringTag> BIOME_TAG_CACHE = new ConcurrentHashMap<>();

    // PillowMC: pre-encoded NBT wire bytes per BlockState (both raw and MC 26.3 heterogeneous ListTag compound-wrapped)
    private record EncodedBlockState(boolean isString, byte[] rawPayload, byte @Nullable [] wrappedCompound) {}
    private static final EncodedBlockState[] BLOCK_STATE_WIRE_CACHE = new EncodedBlockState[65536];
    private static final VarHandle WIRE_CACHE_HANDLE = MethodHandles.arrayElementVarHandle(EncodedBlockState[].class);
    private static final ConcurrentHashMap<BlockState, EncodedBlockState> BLOCK_STATE_WIRE_OVERFLOW = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Identifier, byte[]> BIOME_UTF_CACHE = new ConcurrentHashMap<>();

    private static final byte[] KEY_DATA_VERSION = encodeTagHeader(TAG_INT, "DataVersion");
    private static final byte[] KEY_X_POS = encodeTagHeader(TAG_INT, "xPos");
    private static final byte[] KEY_Y_POS = encodeTagHeader(TAG_INT, "yPos");
    private static final byte[] KEY_Z_POS = encodeTagHeader(TAG_INT, "zPos");
    private static final byte[] KEY_LAST_UPDATE = encodeTagHeader(TAG_LONG, "LastUpdate");
    private static final byte[] KEY_INHABITED_TIME = encodeTagHeader(TAG_LONG, "InhabitedTime");
    private static final byte[] KEY_STATUS = encodeTagHeader(TAG_STRING, FastChunkFormatBridge.STATUS_KEY);
    private static final byte[] KEY_SECTIONS = encodeTagHeader(TAG_LIST, "sections");
    private static final byte[] KEY_BLOCK_STATES = encodeTagHeader(TAG_COMPOUND, "block_states");
    private static final byte[] KEY_BIOMES = encodeTagHeader(TAG_COMPOUND, "biomes");
    private static final byte[] KEY_PALETTE = encodeTagHeader(TAG_LIST, "palette");
    private static final byte[] KEY_DATA = encodeTagHeader(TAG_LONG_ARRAY, "data");
    private static final byte[] KEY_BLOCK_LIGHT = encodeTagHeader(TAG_BYTE_ARRAY, "BlockLight");
    private static final byte[] KEY_SKY_LIGHT = encodeTagHeader(TAG_BYTE_ARRAY, "SkyLight");
    private static final byte[] KEY_Y = encodeTagHeader(TAG_BYTE, "Y");
    private static final byte[] KEY_IS_LIGHT_ON = encodeTagHeader(TAG_BYTE, "isLightOn");
    private static final byte[] KEY_BLOCK_ENTITIES = encodeTagHeader(TAG_LIST, "block_entities");
    private static final byte[] KEY_ENTITIES = encodeTagHeader(TAG_LIST, "entities");
    private static final byte[] KEY_BLOCK_TICKS = encodeTagHeader(TAG_LIST, "block_ticks");
    private static final byte[] KEY_FLUID_TICKS = encodeTagHeader(TAG_LIST, "fluid_ticks");
    private static final byte[] KEY_POST_PROCESSING = encodeTagHeader(TAG_LIST, "PostProcessing");
    private static final byte[] KEY_HEIGHTMAPS = encodeTagHeader(TAG_COMPOUND, "Heightmaps");
    private static final byte[] KEY_STRUCTURES = encodeTagHeader(TAG_COMPOUND, "structures");
    private static final byte[] KEY_TICK_I = encodeTagHeader(TAG_STRING, "i");
    private static final byte[] KEY_TICK_X = encodeTagHeader(TAG_INT, "x");
    private static final byte[] KEY_TICK_Y = encodeTagHeader(TAG_INT, "y");
    private static final byte[] KEY_TICK_Z = encodeTagHeader(TAG_INT, "z");
    private static final byte[] KEY_TICK_T = encodeTagHeader(TAG_INT, "t");
    private static final byte[] KEY_TICK_P = encodeTagHeader(TAG_INT, "p");
    private static final byte[][] HEIGHTMAP_KEY_HEADERS;
    // PillowMC: probe the running JVM's CompoundTag (HashMap) exact iteration order per presence-mask once at startup
    // so direct streaming NBT matches NbtIo.write(snapshot.write()) literally byte-for-byte for every key subset.
    private static final int[][] ROOT_WRITE_ORDERS = new int[8][];
    private static final int[][] SECTION_WRITE_ORDERS = new int[8][];
    private static final boolean DATA_BEFORE_PALETTE;
    private static final int[] TICK_WRITE_ORDER;
    private static final Heightmap.Types[][] HEIGHTMAP_WRITE_ORDERS;

    static {
        Heightmap.Types[] hmTypes = Heightmap.Types.values();
        HEIGHTMAP_BY_KEY = new HashMap<>(hmTypes.length * 2);
        HEIGHTMAP_KEY_HEADERS = new byte[hmTypes.length][];
        for (Heightmap.Types t : hmTypes) {
            String k = t.getSerializationKey();
            HEIGHTMAP_BY_KEY.put(k, t);
            HEIGHTMAP_KEY_HEADERS[t.ordinal()] = encodeTagHeader(TAG_LONG_ARRAY, k);
        }
        int hmCombos = 1 << hmTypes.length;
        HEIGHTMAP_WRITE_ORDERS = new Heightmap.Types[hmCombos][];
        for (int mask = 0; mask < hmCombos; ++mask) {
            CompoundTag hmProbe = new CompoundTag();
            for (int bit = 0; bit < hmTypes.length; ++bit) {
                if ((mask & (1 << bit)) != 0) {
                    hmProbe.putByte(hmTypes[bit].getSerializationKey(), (byte) 0);
                }
            }
            Heightmap.Types[] order = new Heightmap.Types[hmProbe.size()];
            int hi = 0;
            for (String k : hmProbe.keySet()) {
                order[hi++] = HEIGHTMAP_BY_KEY.get(k);
            }
            HEIGHTMAP_WRITE_ORDERS[mask] = order;
        }

        // Probe root CompoundTag order for all 8 combinations of (isLightOn, entities, ChunkBukkitValues)
        String[] rootKeys = {
            "DataVersion", "xPos", "yPos", "zPos", "LastUpdate", "InhabitedTime", FastChunkFormatBridge.STATUS_KEY,
            "sections", "isLightOn", "block_entities", "entities", "block_ticks", "fluid_ticks",
            "PostProcessing", "Heightmaps", "structures", "ChunkBukkitValues"
        };
        Map<String, Integer> rootIdx = new HashMap<>();
        for (int i = 0; i < rootKeys.length; ++i) {
            rootIdx.put(rootKeys[i], i);
        }
        for (int mask = 0; mask < 8; ++mask) {
            CompoundTag rootProbe = new CompoundTag();
            for (int i = 0; i < rootKeys.length; ++i) {
                if (i == 8 && (mask & 1) == 0) continue;
                if (i == 10 && (mask & 2) == 0) continue;
                if (i == 16 && (mask & 4) == 0) continue;
                rootProbe.putByte(rootKeys[i], (byte) 0);
            }
            int[] order = new int[rootProbe.size()];
            int ri = 0;
            for (String k : rootProbe.keySet()) {
                order[ri++] = rootIdx.get(k);
            }
            ROOT_WRITE_ORDERS[mask] = order;
        }

        // Probe section CompoundTag order for all 8 combinations of (hasSec, hasBlockLight, hasSkyLight)
        String[] secKeys = { "block_states", "biomes", "BlockLight", "SkyLight", "Y" };
        Map<String, Integer> secIdx = new HashMap<>();
        for (int i = 0; i < secKeys.length; ++i) {
            secIdx.put(secKeys[i], i);
        }
        for (int mask = 0; mask < 8; ++mask) {
            CompoundTag secProbe = new CompoundTag();
            if ((mask & 4) != 0) {
                secProbe.putByte("block_states", (byte) 0);
                secProbe.putByte("biomes", (byte) 0);
            }
            if ((mask & 2) != 0) {
                secProbe.putByte("BlockLight", (byte) 0);
            }
            if ((mask & 1) != 0) {
                secProbe.putByte("SkyLight", (byte) 0);
            }
            if (mask != 0) {
                secProbe.putByte("Y", (byte) 0);
            }
            int[] order = new int[secProbe.size()];
            int si = 0;
            for (String k : secProbe.keySet()) {
                order[si++] = secIdx.get(k);
            }
            SECTION_WRITE_ORDERS[mask] = order;
        }

        // Probe block_states / biomes CompoundTag order (2 keys -> table size 4)
        CompoundTag bsProbe = new CompoundTag();
        bsProbe.putByte("palette", (byte) 0);
        bsProbe.putByte("data", (byte) 0);
        DATA_BEFORE_PALETTE = "data".equals(bsProbe.keySet().iterator().next());

        // Probe SavedTick CompoundTag order (always 6 keys)
        String[] tickKeys = { "i", "x", "y", "z", "t", "p" };
        CompoundTag tickProbe = new CompoundTag();
        Map<String, Integer> tickIdx = new HashMap<>();
        for (int i = 0; i < tickKeys.length; ++i) {
            tickProbe.putByte(tickKeys[i], (byte) 0);
            tickIdx.put(tickKeys[i], i);
        }
        TICK_WRITE_ORDER = new int[tickKeys.length];
        int ti = 0;
        for (String k : tickProbe.keySet()) {
            TICK_WRITE_ORDER[ti++] = tickIdx.get(k);
        }
    }

    private FastChunkDeserializer() {}

    private static byte[] encodeTagHeader(byte tagType, String name) {
        RegionFile.FastByteArrayDataOutput out = new RegionFile.FastByteArrayDataOutput(3 + name.length());
        out.writeByte(tagType);
        try {
            out.writeUTF(name);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static byte[] encodeUtfBytes(String s) {
        RegionFile.FastByteArrayDataOutput out = new RegionFile.FastByteArrayDataOutput(2 + s.length());
        try {
            out.writeUTF(s);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static final byte[] FULL_SKY = new byte[DataLayer.SIZE];
    static {
        Arrays.fill(FULL_SKY, (byte) 0xff);
    }

    static DataLayer readSkyLight(byte[] bytes) {
        // Never collapse an explicit all-zero array. Empty layers have a different packet mask.
        return Arrays.equals(bytes, FULL_SKY) ? new DataLayer(15) : DataLayer.fromStorage(bytes);
    }

    private static Map<String, Block> getBlockLookup() {
        Map<String, Block> map = BLOCK_BY_NAME;
        if (map == null) {
            Map<String, Block> built = new HashMap<>(2048);
            for (Block block : BuiltInRegistries.BLOCK) {
                Identifier key = BuiltInRegistries.BLOCK.getKey(block);
                if (key != null) {
                    built.put(key.toString(), block);
                    if ("minecraft".equals(key.getNamespace())) {
                        built.put(key.getPath(), block);
                    }
                }
            }
            BLOCK_BY_NAME = built;
            map = built;
        }
        return map;
    }

    private static Map<String, Fluid> getFluidLookup() {
        Map<String, Fluid> map = FLUID_BY_NAME;
        if (map == null) {
            Map<String, Fluid> built = new HashMap<>(32);
            for (Fluid fluid : BuiltInRegistries.FLUID) {
                Identifier key = BuiltInRegistries.FLUID.getKey(fluid);
                if (key != null) {
                    built.put(key.toString(), fluid);
                    if ("minecraft".equals(key.getNamespace())) {
                        built.put(key.getPath(), fluid);
                    }
                }
            }
            FLUID_BY_NAME = built;
            map = built;
        }
        return map;
    }

    private static Map<String, ChunkStatus> getStatusLookup() {
        Map<String, ChunkStatus> map = STATUS_BY_NAME;
        if (map == null) {
            Map<String, ChunkStatus> built = new HashMap<>(32);
            for (ChunkStatus status : BuiltInRegistries.CHUNK_STATUS) {
                Identifier key = BuiltInRegistries.CHUNK_STATUS.getKey(status);
                if (key != null) {
                    built.put(key.toString(), status);
                    if ("minecraft".equals(key.getNamespace())) {
                        built.put(key.getPath(), status);
                    }
                }
            }
            STATUS_BY_NAME = built;
            map = built;
        }
        return map;
    }

    private static Map<String, Holder<Biome>> getBiomeLookup(Strategy<Holder<Biome>> strategy) {
        IdMap<Holder<Biome>> globalMap = strategy.globalMap();
        BiomeLookupCache cached = LAST_BIOME_CACHE;
        if (cached != null && cached.idMap == globalMap) {
            return cached.lookup;
        }
        Map<String, Holder<Biome>> built = new HashMap<>(128);
        for (Holder<Biome> holder : globalMap) {
            String name = holder.getRegisteredName();
            built.put(name, holder);
            if (name.startsWith("minecraft:")) {
                built.put(name.substring(10), holder);
            }
        }
        LAST_BIOME_CACHE = new BiomeLookupCache(globalMap, built);
        return built;
    }

    static @Nullable ChunkStatus parseStatus(String raw) {
        return getStatusLookup().get(raw);
    }

    // ==================== Direct Streaming Chunk NBT Serializer ====================

    private static @Nullable EncodedBlockState getOrCreateBlockStateWire(BlockState state) {
        int id = net.minecraft.world.level.chunk.FlatBlockStateIndex.idOf(state);
        EncodedBlockState cached = (id >= 0 && id < BLOCK_STATE_WIRE_CACHE.length)
                ? (EncodedBlockState) WIRE_CACHE_HANDLE.getAcquire(BLOCK_STATE_WIRE_CACHE, id)
                : BLOCK_STATE_WIRE_OVERFLOW.get(state);
        if (cached != null) {
            return cached;
        }
        Block block = state.getBlock();
        Identifier key = BuiltInRegistries.BLOCK.getKey(block);
        if (key == null) {
            return null;
        }
        EncodedBlockState built;
        if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && state == block.defaultBlockState()) {
            byte[] utf = encodeUtfBytes(key.toString());
            // MC 26.3+ heterogeneous ListTag wraps StringTag as CompoundTag{"": StringTag}
            byte[] wrapped = new byte[4 + utf.length];
            wrapped[0] = TAG_STRING;
            wrapped[1] = 0;
            wrapped[2] = 0;
            System.arraycopy(utf, 0, wrapped, 3, utf.length);
            wrapped[3 + utf.length] = TAG_END;
            built = new EncodedBlockState(true, utf, wrapped);
        } else {
            CompoundTag ct = new CompoundTag();
            ct.putString(FastChunkFormatBridge.BLOCK_STATE_ID_TAG, key.toString());
            if (!state.isSingletonState()) {
                CompoundTag props = new CompoundTag();
                for (Property<?> prop : state.getProperties()) {
                    props.putString(prop.getName(), net.minecraft.util.Util.getPropertyName(prop, state.getValue(prop)));
                }
                ct.put(StateHolder.PROPERTIES_TAG, props);
            }
            RegionFile.FastByteArrayDataOutput tmp = new RegionFile.FastByteArrayDataOutput(64);
            try {
                ct.write(tmp);
            } catch (IOException e) {
                return null;
            }
            built = new EncodedBlockState(false, tmp.toByteArray(), null);
        }
        if (id >= 0 && id < BLOCK_STATE_WIRE_CACHE.length) {
            WIRE_CACHE_HANDLE.setRelease(BLOCK_STATE_WIRE_CACHE, id, built);
        } else {
            BLOCK_STATE_WIRE_OVERFLOW.put(state, built);
        }
        return built;
    }

    private static byte @Nullable [] getOrCreateBiomeUtf(Holder<Biome> holder) {
        Optional<net.minecraft.resources.ResourceKey<Biome>> keyOpt = holder.unwrapKey();
        if (keyOpt.isEmpty()) {
            return null;
        }
        Identifier id = keyOpt.get().identifier();
        byte[] bytes = BIOME_UTF_CACHE.get(id);
        if (bytes == null) {
            bytes = encodeUtfBytes(id.toString());
            BIOME_UTF_CACHE.put(id, bytes);
        }
        return bytes;
    }

    private static <T> boolean areAllTicksRegistered(List<SavedTick<T>> ticks, Registry<T> registry) {
        T prev = null;
        for (int i = 0, n = ticks.size(); i < n; ++i) {
            T type = ticks.get(i).type();
            if (type != prev) {
                if (!(registry.wrapAsHolder(type) instanceof Holder.Reference<T>)) {
                    return false;
                }
                prev = type;
            }
        }
        return true;
    }

    @FunctionalInterface
    interface DirectCompressor {
        byte[] finish() throws IOException;
    }

    /**
     * Test/verification helper: serialize SerializableChunkData directly to raw uncompressed NBT bytes (or null if fallback required).
     */
    public static byte @Nullable [] serializeDirectBytes(SerializableChunkData snapshot, boolean disposable) throws IOException {
        RegionFile.FastByteArrayDataOutput out = new RegionFile.FastByteArrayDataOutput(32768);
        NbtIo.StringFallbackDataOutput fallbackOut = new NbtIo.StringFallbackDataOutput(out);
        return tryWriteAndCompressDirect(snapshot, disposable, out, fallbackOut, out::toByteArray);
    }

    /**
     * Test/verification helper: simulate a post-serialization compression failure on a disposable snapshot to verify atomic rollback.
     */
    public static byte @Nullable [] serializeDirectWithFailureForTest(SerializableChunkData snapshot, boolean disposable) {
        RegionFile.FastByteArrayDataOutput out = new RegionFile.FastByteArrayDataOutput(32768);
        NbtIo.StringFallbackDataOutput fallbackOut = new NbtIo.StringFallbackDataOutput(out);
        return tryWriteAndCompressDirect(snapshot, disposable, out, fallbackOut, () -> {
            throw new IOException("Simulated compression failure");
        });
    }

    /**
     * Test/verification helper: deserialize raw uncompressed NBT bytes directly into SerializableChunkData (or null if fallback required).
     */
    public static @Nullable SerializableChunkData deserializeDirectBytes(byte[] nbtBytes, LevelHeightAccessor levelHeight, PalettedContainerFactory containerFactory, int targetVersion) throws IOException {
        RegionFile.FastByteArrayDataInput in = new RegionFile.FastByteArrayDataInput();
        in.reset(nbtBytes, 0, nbtBytes.length);
        return readChunkDirect(in, levelHeight, containerFactory, targetVersion);
    }

    /**
     * PillowMC: stream SerializableChunkData directly into NBT wire format and invoke compressor without allocating CompoundTag ASTs.
     * Validates all sections and atomically restores any taken disposable snapshots if validation, streaming, OR compression fails.
     */
    @SuppressWarnings("unchecked")
    static byte @Nullable [] tryWriteAndCompressDirect(SerializableChunkData snapshot, boolean disposable, RegionFile.FastByteArrayDataOutput out, DataOutput fallbackOut, DirectCompressor compressor) {
        if (FastChunkFormatBridge.hasUnsupportedSnapshotFields(snapshot)) {
            return null;
        }
        Identifier statusKey = BuiltInRegistries.CHUNK_STATUS.getKey(snapshot.chunkStatus());
        if (statusKey == null) {
            return null;
        }
        ChunkAccess.PackedTicks packedTicks = snapshot.packedTicks();
        List<SavedTick<Block>> blockTicks = packedTicks.blocks();
        List<SavedTick<Fluid>> fluidTicks = packedTicks.fluids();
        if (!blockTicks.isEmpty() && !areAllTicksRegistered(blockTicks, BuiltInRegistries.BLOCK)) {
            return null;
        }
        if (!fluidTicks.isEmpty() && !areAllTicksRegistered(fluidTicks, BuiltInRegistries.FLUID)) {
            return null;
        }

        List<SerializableChunkData.SectionData> sections = snapshot.sectionData();
        int secCount = sections.size();
        PalettedContainerFactory factory = snapshot.containerFactory();
        Strategy<BlockState> bsStrategy = factory.blockStatesStrategy();
        Strategy<Holder<Biome>> biomeStrategy = factory.biomeStrategy();

        // Pre-pack and validate all sections inside the rollback boundary so any failure atomically restores disposable snapshots
        SavePackScratch saveScratch = secCount <= 32 ? SAVE_PACK_SCRATCH.get() : null;
        if (saveScratch != null && saveScratch.inUse) saveScratch = null;
        if (saveScratch != null) saveScratch.inUse = true;
        PalettedContainer.FastPacked<BlockState>[] bsPacked = saveScratch != null ? saveScratch.bsPacked : new PalettedContainer.FastPacked[secCount];
        PalettedContainer.FastPacked<Holder<Biome>>[] biomePacked = saveScratch != null ? saveScratch.biomePacked : new PalettedContainer.FastPacked[secCount];
        long[][] bsRawScratch = saveScratch != null ? saveScratch.bsRaw : null;
        long[][] biomeRawScratch = saveScratch != null ? saveScratch.biomeRaw : null;

        try {
            int nonEmptySections = prePackAndValidateSections(sections, bsStrategy, biomeStrategy, bsPacked, biomePacked, bsRawScratch, biomeRawScratch, disposable);
            if (nonEmptySections < 0) {
                return null;
            }
            // Root unnamed CompoundTag header (matches NbtIo.writeUnnamedTag)
            out.writeByte(TAG_COMPOUND);
            out.writeShort(0);

            Tag pdc = snapshot.persistentDataContainer();
            boolean hasPdc = pdc != null && pdc.getId() != TAG_END;
            int rootMask = (snapshot.lightCorrect() ? 1 : 0)
                    | (snapshot.chunkStatus().getChunkType() == ChunkType.PROTOCHUNK ? 2 : 0)
                    | (hasPdc ? 4 : 0);

            for (int field : ROOT_WRITE_ORDERS[rootMask]) {
                switch (field) {
                    case 0 -> {
                        out.write(KEY_DATA_VERSION);
                        out.writeInt(SharedConstants.getCurrentVersion().dataVersion().version());
                    }
                    case 1 -> {
                        out.write(KEY_X_POS);
                        out.writeInt(snapshot.chunkPos().x());
                    }
                    case 2 -> {
                        out.write(KEY_Y_POS);
                        out.writeInt(snapshot.minSectionY());
                    }
                    case 3 -> {
                        out.write(KEY_Z_POS);
                        out.writeInt(snapshot.chunkPos().z());
                    }
                    case 4 -> {
                        out.write(KEY_LAST_UPDATE);
                        out.writeLong(snapshot.lastUpdateTime());
                    }
                    case 5 -> {
                        out.write(KEY_INHABITED_TIME);
                        out.writeLong(snapshot.inhabitedTime());
                    }
                    case 6 -> {
                        out.write(KEY_STATUS);
                        out.writeUTF(statusKey.toString());
                    }
                    case 7 -> writeSectionsListDirect(out, sections, bsPacked, biomePacked, nonEmptySections);
                    case 8 -> {
                        out.write(KEY_IS_LIGHT_ON);
                        out.writeByte(1);
                    }
                    case 9 -> writeCompoundListDirect(out, fallbackOut, KEY_BLOCK_ENTITIES, snapshot.blockEntities());
                    case 10 -> writeCompoundListDirect(out, fallbackOut, KEY_ENTITIES, snapshot.entities());
                    case 11 -> writeTickListDirect(out, KEY_BLOCK_TICKS, blockTicks, BuiltInRegistries.BLOCK);
                    case 12 -> writeTickListDirect(out, KEY_FLUID_TICKS, fluidTicks, BuiltInRegistries.FLUID);
                    case 13 -> writePostProcessingDirect(out, snapshot.postProcessingSections());
                    case 14 -> writeHeightmapsDirect(out, snapshot.heightmaps());
                    case 15 -> {
                        out.write(KEY_STRUCTURES);
                        snapshot.structureData().write(fallbackOut);
                    }
                    case 16 -> {
                        out.writeByte(pdc.getId());
                        out.writeUTF("ChunkBukkitValues");
                        pdc.write(fallbackOut);
                    }
                }
            }

            out.writeByte(TAG_END); // end root compound
            return compressor.finish();
        } catch (IOException | RuntimeException e) {
            restoreTaken(sections, bsPacked, bsStrategy, secCount, disposable);
            return null;
        } finally {
            if (saveScratch != null) {
                Arrays.fill(saveScratch.bsPacked, 0, secCount, null);
                Arrays.fill(saveScratch.biomePacked, 0, secCount, null);
                saveScratch.inUse = false;
            }
        }
    }

    private static final class SavePackScratch {
        @SuppressWarnings("unchecked")
        final PalettedContainer.FastPacked<BlockState>[] bsPacked = new PalettedContainer.FastPacked[32];
        @SuppressWarnings("unchecked")
        final PalettedContainer.FastPacked<Holder<Biome>>[] biomePacked = new PalettedContainer.FastPacked[32];
        final long[][] bsRaw = new long[32][512];
        final long[][] biomeRaw = new long[32][256];
        boolean inUse;
    }

    private static final net.minecraft.util.IdleScratch<SavePackScratch> SAVE_PACK_SCRATCH =
            new net.minecraft.util.IdleScratch<>(SavePackScratch::new);

    private static int prePackAndValidateSections(
            List<SerializableChunkData.SectionData> sections,
            Strategy<BlockState> bsStrategy,
            Strategy<Holder<Biome>> biomeStrategy,
            PalettedContainer.FastPacked<BlockState>[] bsPacked,
            PalettedContainer.FastPacked<Holder<Biome>>[] biomePacked,
            long @Nullable [][] bsRawScratch,
            long @Nullable [][] biomeRawScratch,
            boolean disposable) {
        int secCount = sections.size();
        int nonEmptySections = 0;
        for (int i = 0; i < secCount; ++i) {
            SerializableChunkData.SectionData sd = sections.get(i);
            LevelChunkSection sec = sd.chunkSection();
            if (sec != null) {
                if (!(sec.getBiomes() instanceof PalettedContainer<Holder<Biome>> biomePc)) {
                    restoreTaken(sections, bsPacked, bsStrategy, i, disposable);
                    return -1;
                }
                PalettedContainer<BlockState> states = sec.getStates();
                long[] bsOut = bsRawScratch != null ? bsRawScratch[i] : null;
                PalettedContainer.FastPacked<BlockState> packedBs = states.packFastInto(bsStrategy, disposable, bsOut);
                bsPacked[i] = packedBs;
                List<BlockState> bsEntries = packedBs.paletteEntries();
                for (int j = 0, m = bsEntries.size(); j < m; ++j) {
                    if (getOrCreateBlockStateWire(bsEntries.get(j)) == null) {
                        restoreTaken(sections, bsPacked, bsStrategy, i + 1, disposable);
                        return -1;
                    }
                }
                long[] biomeOut = biomeRawScratch != null ? biomeRawScratch[i] : null;
                PalettedContainer.FastPacked<Holder<Biome>> packedBiomes = biomePc.packFastInto(biomeStrategy, false, biomeOut);
                biomePacked[i] = packedBiomes;
                List<Holder<Biome>> biomeEntries = packedBiomes.paletteEntries();
                for (int j = 0, m = biomeEntries.size(); j < m; ++j) {
                    if (getOrCreateBiomeUtf(biomeEntries.get(j)) == null) {
                        restoreTaken(sections, bsPacked, bsStrategy, i + 1, disposable);
                        return -1;
                    }
                }
                ++nonEmptySections;
            } else if (sd.blockLight() != null || sd.skyLight() != null) {
                ++nonEmptySections;
            }
        }
        return nonEmptySections;
    }

    private static final net.minecraft.util.IdleScratch<byte[]> LIGHT_WRITE_SCRATCH =
            new net.minecraft.util.IdleScratch<>(() -> new byte[DataLayer.SIZE]);

    private static void writeSectionsListDirect(
            RegionFile.FastByteArrayDataOutput out,
            List<SerializableChunkData.SectionData> sections,
            PalettedContainer.FastPacked<BlockState>[] bsPacked,
            PalettedContainer.FastPacked<Holder<Biome>>[] biomePacked,
            int nonEmptySections) {
        out.write(KEY_SECTIONS);
        if (nonEmptySections == 0) {
            out.writeByte(TAG_END);
            out.writeInt(0);
            return;
        }
        out.writeByte(TAG_COMPOUND);
        out.writeInt(nonEmptySections);
        byte[] lightBuf = null;
        for (int i = 0, secCount = sections.size(); i < secCount; ++i) {
            SerializableChunkData.SectionData sd = sections.get(i);
            LevelChunkSection sec = sd.chunkSection();
            DataLayer blockLight = sd.blockLight();
            DataLayer skyLight = sd.skyLight();
            int secMask = (sec != null ? 4 : 0) | (blockLight != null ? 2 : 0) | (skyLight != null ? 1 : 0);
            if (secMask == 0) {
                continue;
            }
            for (int sf : SECTION_WRITE_ORDERS[secMask]) {
                switch (sf) {
                    case 0 -> {
                        out.write(KEY_BLOCK_STATES);
                        writeBlockStatesContainerDirect(out, bsPacked[i]);
                        out.writeByte(TAG_END);
                    }
                    case 1 -> {
                        out.write(KEY_BIOMES);
                        writeBiomesContainerDirect(out, biomePacked[i]);
                        out.writeByte(TAG_END);
                    }
                    case 2 -> {
                        out.write(KEY_BLOCK_LIGHT);
                        if (lightBuf == null) lightBuf = LIGHT_WRITE_SCRATCH.get();
                        blockLight.copyInto(lightBuf);
                        out.writeByteArrayPayload(lightBuf);
                    }
                    case 3 -> {
                        out.write(KEY_SKY_LIGHT);
                        if (lightBuf == null) lightBuf = LIGHT_WRITE_SCRATCH.get();
                        skyLight.copyInto(lightBuf);
                        out.writeByteArrayPayload(lightBuf);
                    }
                    case 4 -> {
                        out.write(KEY_Y);
                        out.writeByte((byte) sd.y());
                    }
                }
            }
            out.writeByte(TAG_END); // end section compound
        }
    }

    private static void writePostProcessingDirect(RegionFile.FastByteArrayDataOutput out, ShortList[] postProc) {
        out.write(KEY_POST_PROCESSING);
        if (postProc.length == 0) {
            out.writeByte(TAG_END);
            out.writeInt(0);
            return;
        }
        out.writeByte(TAG_LIST);
        out.writeInt(postProc.length);
        for (ShortList sl : postProc) {
            if (sl == null || sl.isEmpty()) {
                out.writeByte(TAG_END);
                out.writeInt(0);
            } else {
                int n = sl.size();
                out.writeByte(TAG_SHORT);
                out.writeInt(n);
                for (int k = 0; k < n; ++k) {
                    out.writeShort(sl.getShort(k));
                }
            }
        }
    }

    private static void writeHeightmapsDirect(RegionFile.FastByteArrayDataOutput out, Map<Heightmap.Types, long[]> hms) {
        out.write(KEY_HEIGHTMAPS);
        if (!hms.isEmpty()) {
            int hmMask = 0;
            for (Heightmap.Types ht : hms.keySet()) {
                hmMask |= (1 << ht.ordinal());
            }
            for (Heightmap.Types ht : HEIGHTMAP_WRITE_ORDERS[hmMask]) {
                out.write(HEIGHTMAP_KEY_HEADERS[ht.ordinal()]);
                out.writeLongArrayPayload(hms.get(ht));
            }
        }
        out.writeByte(TAG_END);
    }

    private static void writeBlockStatesContainerDirect(RegionFile.FastByteArrayDataOutput out, PalettedContainer.FastPacked<BlockState> pbs) {
        long[] bsRaw = pbs.rawStorage();
        if (DATA_BEFORE_PALETTE && bsRaw != null) {
            out.write(KEY_DATA);
            out.writeLongArrayPayload(bsRaw, pbs.rawLength());
        }
        List<BlockState> bsEntries = pbs.paletteEntries();
        int bsSize = bsEntries.size();
        out.write(KEY_PALETTE);
        if (bsSize == 0) {
            out.writeByte(TAG_END);
            out.writeInt(0);
        } else {
            boolean allStrings = true;
            for (int j = 0; j < bsSize; ++j) {
                if (!getOrCreateBlockStateWire(bsEntries.get(j)).isString) {
                    allStrings = false;
                    break;
                }
            }
            if (allStrings) {
                out.writeByte(TAG_STRING);
                out.writeInt(bsSize);
                for (int j = 0; j < bsSize; ++j) {
                    out.write(getOrCreateBlockStateWire(bsEntries.get(j)).rawPayload);
                }
            } else {
                out.writeByte(TAG_COMPOUND);
                out.writeInt(bsSize);
                for (int j = 0; j < bsSize; ++j) {
                    EncodedBlockState enc = getOrCreateBlockStateWire(bsEntries.get(j));
                    out.write(enc.isString ? enc.wrappedCompound : enc.rawPayload);
                }
            }
        }
        if (!DATA_BEFORE_PALETTE && bsRaw != null) {
            out.write(KEY_DATA);
            out.writeLongArrayPayload(bsRaw, pbs.rawLength());
        }
    }

    private static void writeBiomesContainerDirect(RegionFile.FastByteArrayDataOutput out, PalettedContainer.FastPacked<Holder<Biome>> pbi) {
        long[] biRaw = pbi.rawStorage();
        if (DATA_BEFORE_PALETTE && biRaw != null) {
            out.write(KEY_DATA);
            out.writeLongArrayPayload(biRaw, pbi.rawLength());
        }
        List<Holder<Biome>> biEntries = pbi.paletteEntries();
        int biSize = biEntries.size();
        out.write(KEY_PALETTE);
        if (biSize == 0) {
            out.writeByte(TAG_END);
            out.writeInt(0);
        } else {
            out.writeByte(TAG_STRING);
            out.writeInt(biSize);
            for (int j = 0; j < biSize; ++j) {
                out.write(getOrCreateBiomeUtf(biEntries.get(j)));
            }
        }
        if (!DATA_BEFORE_PALETTE && biRaw != null) {
            out.write(KEY_DATA);
            out.writeLongArrayPayload(biRaw, pbi.rawLength());
        }
    }

    private static void restoreTaken(List<SerializableChunkData.SectionData> sections, PalettedContainer.FastPacked<BlockState>[] bsPacked, Strategy<BlockState> strategy, int limit, boolean disposable) {
        if (!disposable) {
            return;
        }
        for (int k = 0; k < limit; ++k) {
            if (bsPacked[k] != null) {
                LevelChunkSection sec = sections.get(k).chunkSection();
                if (sec != null) {
                    sec.getStates().restoreFromPacked(strategy, bsPacked[k]);
                }
            }
        }
    }

    private static void writeCompoundListDirect(RegionFile.FastByteArrayDataOutput out, DataOutput fallbackOut, byte[] keyHeader, List<CompoundTag> list) throws IOException {
        out.write(keyHeader);
        int size = list.size();
        if (size == 0) {
            out.writeByte(TAG_END);
            out.writeInt(0);
            return;
        }
        out.writeByte(TAG_COMPOUND);
        out.writeInt(size);
        for (int i = 0; i < size; ++i) {
            CompoundTag ct = list.get(i);
            // Match ListTag.wrapIfNeeded(10, ct): wrap compounds that look like an unwrapped "" wrapper
            if (ct.size() == 1 && ct.contains("")) {
                out.writeByte(TAG_COMPOUND);
                out.writeShort(0);
                ct.write(fallbackOut);
                out.writeByte(TAG_END);
            } else {
                ct.write(fallbackOut);
            }
        }
    }

    private static <T> void writeTickListDirect(RegionFile.FastByteArrayDataOutput out, byte[] keyHeader, List<SavedTick<T>> ticks, Registry<T> registry) throws IOException {
        out.write(keyHeader);
        int size = ticks.size();
        if (size == 0) {
            out.writeByte(TAG_END);
            out.writeInt(0);
            return;
        }
        out.writeByte(TAG_COMPOUND);
        out.writeInt(size);
        T prev = null;
        String id = null;
        for (int i = 0; i < size; ++i) {
            SavedTick<T> tick = ticks.get(i);
            if (tick.type() != prev || id == null) {
                Holder.Reference<T> ref = (Holder.Reference<T>) registry.wrapAsHolder(tick.type());
                prev = tick.type();
                id = ref.key().identifier().toString();
            }
            BlockPos pos = tick.pos();
            for (int tf : TICK_WRITE_ORDER) {
                switch (tf) {
                    case 0 -> { out.write(KEY_TICK_I); out.writeUTF(id); }
                    case 1 -> { out.write(KEY_TICK_X); out.writeInt(pos.getX()); }
                    case 2 -> { out.write(KEY_TICK_Y); out.writeInt(pos.getY()); }
                    case 3 -> { out.write(KEY_TICK_Z); out.writeInt(pos.getZ()); }
                    case 4 -> { out.write(KEY_TICK_T); out.writeInt(tick.delay()); }
                    case 5 -> { out.write(KEY_TICK_P); out.writeInt(tick.priority().getValue()); }
                }
            }
            out.writeByte(TAG_END);
        }
    }

    // ==================== Direct Streaming Chunk NBT Deserializer ====================

    /**
     * PillowMC: single-pass direct streaming NBT parser from inflated bytes into SerializableChunkData.
     * Bypasses intermediate CompoundTag/ListTag/LongArrayTag/ByteArrayTag/ShortTag allocations and long[] clones.
     * Returns null on legacy DataVersion < targetVersion, UpgradeData/blending/retrogen, or any unsupported/malformed layout
     * so caller rewinds and invokes exact Vanilla NbtIo.read -> upgradeChunkTag -> SerializableChunkData.parse.
     */
    static @Nullable SerializableChunkData readChunkDirect(RegionFile.FastByteArrayDataInput input, LevelHeightAccessor levelHeight, PalettedContainerFactory containerFactory, int targetVersion) throws IOException {
        try {
            byte rootType = input.readByte();
            if (rootType != TAG_COMPOUND) {
                return null;
            }
            StringTag.skipString(input);

            NbtAccounter accounter = RegionFile.chunkAccounter();
            boolean sawDataVersion = false;
            int dataVersion = Integer.MIN_VALUE;
            int xPos = 0;
            int zPos = 0;
            long lastUpdate = 0L;
            long inhabitedTime = 0L;
            String statusStr = null;
            boolean isLightOn = false;
            Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
            List<SavedTick<Block>> blockTicks = List.of();
            List<SavedTick<Fluid>> fluidTicks = List.of();
            ShortList[] postProcessing = new ShortList[0];
            List<CompoundTag> entities = List.of();
            List<CompoundTag> blockEntities = List.of();
            CompoundTag structureData = null;
            Tag persistentDataContainer = null;
            List<SerializableChunkData.SectionData> sectionData = List.of();

            int minSecY = levelHeight.getMinSectionY();
            int maxSecY = levelHeight.getMaxSectionY();
            Map<String, Block> blockLookup = getBlockLookup();
            Map<String, Holder<Biome>> biomeLookup = getBiomeLookup(containerFactory.biomeStrategy());

            byte tagId;
            while ((tagId = input.readByte()) != TAG_END) {
                String key = input.readUTF();
                switch (key) {
                    case "DataVersion" -> {
                        if (tagId != TAG_INT) return null;
                        dataVersion = input.readInt();
                        sawDataVersion = true;
                        if (dataVersion < targetVersion) return null;
                    }
                    case "blending_data", "below_zero_retrogen", "UpgradeData" -> {
                        return null;
                    }
                    case "retrogen" -> {
                        if (FastChunkFormatBridge.REJECT_RETROGEN) return null;
                        if (!skipTagChecked(tagId, input, 1)) return null;
                    }
                    case "carving_mask" -> {
                        if (FastChunkFormatBridge.REJECT_CARVING_MASK) return null;
                        if (!skipTagChecked(tagId, input, 1)) return null;
                    }
                    case "xPos" -> {
                        if (tagId != TAG_INT) return null;
                        xPos = input.readInt();
                    }
                    case "zPos" -> {
                        if (tagId != TAG_INT) return null;
                        zPos = input.readInt();
                    }
                    case "LastUpdate" -> {
                        if (tagId != TAG_LONG) return null;
                        lastUpdate = input.readLong();
                    }
                    case "InhabitedTime" -> {
                        if (tagId != TAG_LONG) return null;
                        inhabitedTime = input.readLong();
                    }
                    case FastChunkFormatBridge.STATUS_KEY -> {
                        if (tagId != TAG_STRING) return null;
                        statusStr = input.readUTF();
                    }
                    case "isLightOn" -> {
                        if (tagId != TAG_BYTE) return null;
                        isLightOn = input.readByte() != 0;
                    }
                    case "Heightmaps" -> {
                        if (tagId != TAG_COMPOUND) return null;
                        heightmaps.clear();
                        byte hmTagId;
                        while ((hmTagId = input.readByte()) != TAG_END) {
                            String hmKey = input.readUTF();
                            Heightmap.Types hmType = HEIGHTMAP_BY_KEY.get(hmKey);
                            if (hmType != null && hmTagId == TAG_LONG_ARRAY) {
                                int len = input.readInt();
                                heightmaps.put(hmType, input.readLongArrayPayload(len));
                            } else {
                                // Match CompoundTag last-key-wins semantics if a duplicate key replaces a long array with another tag type
                                if (hmType != null) {
                                    heightmaps.remove(hmType);
                                }
                                if (!skipTagChecked(hmTagId, input, 2)) {
                                    return null;
                                }
                            }
                        }
                    }
                    case "sections" -> {
                        if (tagId != TAG_LIST) return null;
                        sectionData = readSectionsDirect(input, containerFactory, minSecY, maxSecY, blockLookup, biomeLookup);
                        if (sectionData == null) return null;
                    }
                    case "PostProcessing" -> {
                        if (tagId != TAG_LIST) return null;
                        postProcessing = readPostProcessingDirect(input, accounter);
                        if (postProcessing == null) return null;
                    }
                    case "block_ticks" -> {
                        if (tagId != TAG_LIST) return null;
                        blockTicks = readTickListDirect(input, blockLookup);
                        if (blockTicks == null) return null;
                    }
                    case "fluid_ticks" -> {
                        if (tagId != TAG_LIST) return null;
                        fluidTicks = readTickListDirect(input, getFluidLookup());
                        if (fluidTicks == null) return null;
                    }
                    case "entities" -> {
                        if (tagId != TAG_LIST) return null;
                        entities = readCompoundListDirect(input, accounter);
                        if (entities == null) return null;
                    }
                    case "block_entities" -> {
                        if (tagId != TAG_LIST) return null;
                        blockEntities = readCompoundListDirect(input, accounter);
                        if (blockEntities == null) return null;
                    }
                    case "structures" -> {
                        if (tagId != TAG_COMPOUND) return null;
                        accounter.pushDepth();
                        try {
                            structureData = CompoundTag.TYPE.load(input, accounter);
                        } finally {
                            accounter.popDepth();
                        }
                    }
                    case "ChunkBukkitValues" -> {
                        if (tagId < 1 || tagId > 12) return null;
                        accounter.pushDepth();
                        try {
                            persistentDataContainer = TagTypes.getType(tagId).load(input, accounter);
                        } finally {
                            accounter.popDepth();
                        }
                    }
                    default -> {
                        if (!skipTagChecked(tagId, input, 1)) return null;
                    }
                }
            }

            if (!sawDataVersion || dataVersion < targetVersion || statusStr == null) {
                return null;
            }
            ChunkStatus chunkStatus = parseStatus(statusStr);
            if (chunkStatus == null) {
                return null;
            }
            ChunkPos chunkPos = new ChunkPos(xPos, zPos);
            List<SavedTick<Block>> filteredBlocks = blockTicks.isEmpty() ? List.of() : SavedTick.filterTickListForChunk(blockTicks, chunkPos);
            List<SavedTick<Fluid>> filteredFluids = fluidTicks.isEmpty() ? List.of() : SavedTick.filterTickListForChunk(fluidTicks, chunkPos);
            ChunkAccess.PackedTicks packedTicks = new ChunkAccess.PackedTicks(filteredBlocks, filteredFluids);
            if (structureData == null) {
                structureData = new CompoundTag();
            }

            // Precompute ChunkSkyLightSources & POI mask identically to SerializableChunkData.parse
            net.minecraft.world.level.lighting.ChunkSkyLightSources precomputedSky = null;
            long poiMask = 0L;
            int secCount = levelHeight.getSectionsCount();
            boolean useMask = secCount <= 64;
            if (!useMask) {
                poiMask = -1L;
            }
            LevelChunkSection[] sectionsArr = chunkStatus.getChunkType() == ChunkType.LEVELCHUNK ? new LevelChunkSection[secCount] : null;
            for (int idx = 0, sz = sectionData.size(); idx < sz; ++idx) {
                SerializableChunkData.SectionData sd = sectionData.get(idx);
                if (sd.chunkSection() != null) {
                    int secIdx = levelHeight.getSectionIndexFromSectionY(sd.y());
                    if (sectionsArr != null) {
                        sectionsArr[secIdx] = sd.chunkSection();
                    }
                    if (useMask && !sd.chunkSection().hasOnlyAir() && sd.chunkSection().maybeHas(net.minecraft.world.entity.ai.village.poi.PoiTypes::hasPoi)) {
                        poiMask |= (1L << secIdx);
                    }
                }
            }
            if (sectionsArr != null) {
                precomputedSky = new net.minecraft.world.level.lighting.ChunkSkyLightSources(levelHeight);
                precomputedSky.fillFromSections(sectionsArr, levelHeight);
            }

            return FastChunkFormatBridge.newSerializableChunkData(containerFactory, chunkPos, minSecY, lastUpdate, inhabitedTime, chunkStatus, heightmaps, packedTicks, postProcessing, isLightOn, sectionData, entities, blockEntities, structureData, persistentDataContainer, precomputedSky, poiMask);
        } catch (IOException | IllegalArgumentException | net.minecraft.nbt.NbtException | net.minecraft.nbt.ReportedNbtException e) {
            return null;
        }
    }

    private static @Nullable List<SerializableChunkData.SectionData> readSectionsDirect(
            RegionFile.FastByteArrayDataInput input,
            PalettedContainerFactory factory,
            int minSecY,
            int maxSecY,
            Map<String, Block> blockLookup,
            Map<String, Holder<Biome>> biomeLookup) throws IOException {
        byte elemType = input.readByte();
        int count = input.readInt();
        if (count < 0 || count > 256 || count > input.remaining()) return null;
        if (count == 0) {
            return new ArrayList<>(0);
        }
        if (elemType != TAG_COMPOUND) {
            return null;
        }
        List<SerializableChunkData.SectionData> list = new ArrayList<>(Math.min(count, 32));
        for (int i = 0; i < count; ++i) {
            int secY = 0;
            boolean hasBs = false;
            PalettedContainer<BlockState> blockStates = null;
            boolean hasBi = false;
            PalettedContainer<Holder<Biome>> biomes = null;
            DataLayer blockLight = null;
            DataLayer skyLight = null;

            byte fieldType;
            while ((fieldType = input.readByte()) != TAG_END) {
                String fieldName = input.readUTF();
                switch (fieldName) {
                    case "" -> {
                        return null;
                    }
                    case "Y" -> {
                        if (fieldType != TAG_BYTE) return null;
                        secY = input.readByte();
                    }
                    case "block_states" -> {
                        if (fieldType != TAG_COMPOUND) return null;
                        hasBs = true;
                        blockStates = readBlockStatesDirect(input, factory, blockLookup);
                        if (blockStates == null) return null;
                    }
                    case "biomes" -> {
                        if (fieldType != TAG_COMPOUND) return null;
                        hasBi = true;
                        biomes = readBiomesDirect(input, factory, biomeLookup);
                        if (biomes == null) return null;
                    }
                    case "noise_biomes" -> {
                        if (FastChunkFormatBridge.REJECT_NOISE_BIOMES) return null;
                        if (!skipTagChecked(fieldType, input, 3)) return null;
                    }
                    case "BlockLight" -> {
                        if (fieldType != TAG_BYTE_ARRAY) return null;
                        int len = input.readInt();
                        if (len != DataLayer.SIZE) return null;
                        blockLight = DataLayer.fromStorage(input.readByteArrayPayload(len));
                    }
                    case "SkyLight" -> {
                        if (fieldType != TAG_BYTE_ARRAY) return null;
                        int len = input.readInt();
                        if (len != DataLayer.SIZE) return null;
                        // Zero-allocation fast path for all-15 sky light sections
                        skyLight = input.tryConsumeAllFF(len)
                                ? new DataLayer(15)
                                : DataLayer.fromStorage(input.readByteArrayPayload(len));
                    }
                    default -> {
                        if (!skipTagChecked(fieldType, input, 3)) return null;
                    }
                }
            }

            LevelChunkSection section;
            if (secY >= minSecY && secY <= maxSecY) {
                PalettedContainer<BlockState> bs = hasBs ? blockStates : factory.createForBlockStates();
                PalettedContainer<Holder<Biome>> bi = hasBi ? biomes : factory.createForBiomes();
                section = new LevelChunkSection(bs, bi);
            } else {
                section = null;
            }
            list.add(new SerializableChunkData.SectionData(secY, section, blockLight, skyLight));
        }
        return list;
    }

    private static @Nullable PalettedContainer<BlockState> readBlockStatesDirect(
            RegionFile.FastByteArrayDataInput input,
            PalettedContainerFactory factory,
            Map<String, Block> blockLookup) throws IOException {
        List<BlockState> palette = null;
        long[] rawData = null;

        byte fieldType;
        while ((fieldType = input.readByte()) != TAG_END) {
            String fieldName = input.readUTF();
            if ("palette".equals(fieldName)) {
                if (fieldType != TAG_LIST) return null;
                byte elemType = input.readByte();
                int size = input.readInt();
                if (size <= 0 || size > 4096) return null;
                if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && elemType == TAG_STRING) {
                    if (size > (input.remaining() >>> 1)) return null;
                    if (size == 1) {
                        Block b = blockLookup.get(input.readUTF());
                        if (b == null) return null;
                        palette = List.of(b.defaultBlockState());
                    } else {
                        List<BlockState> entries = new ArrayList<>(size);
                        for (int i = 0; i < size; ++i) {
                            Block b = blockLookup.get(input.readUTF());
                            if (b == null) return null;
                            entries.add(b.defaultBlockState());
                        }
                        palette = entries;
                    }
                } else if (elemType == TAG_COMPOUND) {
                    if (size > input.remaining()) return null;
                    List<BlockState> entries = new ArrayList<>(size);
                    for (int i = 0; i < size; ++i) {
                        BlockState bs = readPaletteBlockStateCompound(input, blockLookup);
                        if (bs == null) return null;
                        entries.add(bs);
                    }
                    palette = entries;
                } else {
                    return null;
                }
            } else if ("data".equals(fieldName)) {
                if (fieldType != TAG_LONG_ARRAY) return null;
                int len = input.readInt();
                rawData = input.readLongArrayPayload(len);
            } else if (!skipTagChecked(fieldType, input, 4)) {
                return null;
            }
        }

        if (palette == null || palette.isEmpty()) {
            return null;
        }
        if (palette.size() == 1) {
            return new PalettedContainer<>(palette.getFirst(), factory.blockStatesStrategy());
        }
        if (rawData == null) {
            return null;
        }
        return PalettedContainer.unpackDirect(factory.blockStatesStrategy(), palette, rawData);
    }

    private static @Nullable BlockState readPaletteBlockStateCompound(
            RegionFile.FastByteArrayDataInput input,
            Map<String, Block> blockLookup) throws IOException {
        int entryCount = 0;
        String wrappedDefaultName = null;
        String idName = null;
        List<String> propKeys = null;
        List<String> propVals = null;

        byte t;
        while ((t = input.readByte()) != TAG_END) {
            String k = input.readUTF();
            ++entryCount;
            if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && k.isEmpty()) {
                if (t != TAG_STRING) return null;
                wrappedDefaultName = input.readUTF();
            } else if (FastChunkFormatBridge.BLOCK_STATE_ID_TAG.equals(k)) {
                if (t != TAG_STRING) return null;
                idName = input.readUTF();
            } else if (StateHolder.PROPERTIES_TAG.equals(k)) {
                if (t != TAG_COMPOUND) return null;
                // Match CompoundTag last-key-wins semantics if duplicate "properties" compounds appear
                if (propKeys != null) {
                    propKeys.clear();
                    propVals.clear();
                }
                byte pt;
                while ((pt = input.readByte()) != TAG_END) {
                    String pk = input.readUTF();
                    if (pt != TAG_STRING) return null;
                    String pv = input.readUTF();
                    if (propKeys == null) {
                        propKeys = new ArrayList<>(4);
                        propVals = new ArrayList<>(4);
                    }
                    propKeys.add(pk);
                    propVals.add(pv);
                }
            } else if (!skipTagChecked(t, input, 6)) {
                return null;
            }
        }

        // MC 26.3+ heterogeneous ListTag wrapped StringTag: single entry {"": "minecraft:stone"}
        if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && entryCount == 1 && wrappedDefaultName != null) {
            Block b = blockLookup.get(wrappedDefaultName);
            return b == null ? null : b.defaultBlockState();
        }
        if (idName == null) {
            return null;
        }
        Block block = blockLookup.get(idName);
        if (block == null) {
            return null;
        }
        StateDefinition<Block, BlockState> def = block.getStateDefinition();
        BlockState state = block.defaultBlockState();
        if (!def.isSingletonState() && propKeys != null) {
            for (int i = 0, n = propKeys.size(); i < n; ++i) {
                Property<?> property = def.getProperty(propKeys.get(i));
                if (property == null) return null;
                BlockState updated = setPropertyValue(state, property, propVals.get(i));
                if (updated == null) return null;
                state = updated;
            }
        }
        return state;
    }

    private static @Nullable PalettedContainer<Holder<Biome>> readBiomesDirect(
            RegionFile.FastByteArrayDataInput input,
            PalettedContainerFactory factory,
            Map<String, Holder<Biome>> biomeLookup) throws IOException {
        List<Holder<Biome>> palette = null;
        long[] rawData = null;

        byte fieldType;
        while ((fieldType = input.readByte()) != TAG_END) {
            String fieldName = input.readUTF();
            if ("palette".equals(fieldName)) {
                if (fieldType != TAG_LIST) return null;
                byte elemType = input.readByte();
                int size = input.readInt();
                if (size <= 0 || size > FastChunkFormatBridge.maxBiomePaletteSize(factory) || size > (input.remaining() >>> 1)) return null;
                if (elemType == TAG_STRING) {
                    if (size == 1) {
                        Holder<Biome> h = biomeLookup.get(input.readUTF());
                        if (h == null) return null;
                        palette = List.of(h);
                    } else {
                        List<Holder<Biome>> entries = new ArrayList<>(size);
                        for (int i = 0; i < size; ++i) {
                            Holder<Biome> h = biomeLookup.get(input.readUTF());
                            if (h == null) return null;
                            entries.add(h);
                        }
                        palette = entries;
                    }
                } else {
                    return null;
                }
            } else if ("data".equals(fieldName)) {
                if (fieldType != TAG_LONG_ARRAY) return null;
                int len = input.readInt();
                rawData = input.readLongArrayPayload(len);
            } else if (!skipTagChecked(fieldType, input, 4)) {
                return null;
            }
        }

        if (palette == null || palette.isEmpty()) {
            return null;
        }
        Strategy<Holder<Biome>> strategy = factory.biomeStrategy();
        if (palette.size() == 1) {
            return new PalettedContainer<>(palette.getFirst(), strategy);
        }
        if (rawData == null) {
            return null;
        }
        return PalettedContainer.unpackDirect(strategy, palette, rawData);
    }

    private static ShortList @Nullable [] readPostProcessingDirect(RegionFile.FastByteArrayDataInput input, NbtAccounter accounter) throws IOException {
        byte outerType = input.readByte();
        int outerLen = input.readInt();
        if (outerLen < 0 || outerLen > input.remaining() / 5) return null;
        accounter.accountBytes(36L);
        accounter.accountBytes(4L, outerLen);
        if (outerLen == 0) {
            return new ShortList[0];
        }
        if (outerType != TAG_LIST) {
            return null;
        }
        ShortList[] out = new ShortList[outerLen];
        for (int i = 0; i < outerLen; ++i) {
            byte innerType = input.readByte();
            int innerLen = input.readInt();
            if (innerLen < 0) return null;
            accounter.accountBytes(36L);
            accounter.accountBytes(4L, innerLen);
            if (innerLen == 0) {
                continue;
            }
            if (innerType != TAG_SHORT || innerLen > (input.remaining() >>> 1)) {
                return null;
            }
            accounter.accountBytes(10L, innerLen);
            ShortList sl = new ShortArrayList(Math.min(innerLen, 64));
            for (int j = 0; j < innerLen; ++j) {
                sl.add(input.readShort());
            }
            out[i] = sl;
        }
        return out;
    }

    private static <T> @Nullable List<SavedTick<T>> readTickListDirect(RegionFile.FastByteArrayDataInput input, Map<String, T> lookup) throws IOException {
        byte elemType = input.readByte();
        int count = input.readInt();
        // Each SavedTick compound requires at least 47 wire bytes (6 tagged fields + TAG_END)
        if (count < 0 || (long) count * 47L > input.remaining()) return null;
        if (count == 0) {
            return List.of();
        }
        if (elemType != TAG_COMPOUND) {
            return null;
        }
        List<SavedTick<T>> list = new ArrayList<>(Math.min(count, 64));
        for (int i = 0; i < count; ++i) {
            T typeVal = null;
            int x = 0, y = 0, z = 0, delay = 0, prioVal = 0;
            int mask = 0;
            byte ft;
            while ((ft = input.readByte()) != TAG_END) {
                String fk = input.readUTF();
                switch (fk) {
                    case "i" -> {
                        if (ft != TAG_STRING) return null;
                        typeVal = lookup.get(input.readUTF());
                        if (typeVal == null) return null;
                        mask |= 1;
                    }
                    case "x" -> {
                        if (ft != TAG_INT) return null;
                        x = input.readInt();
                        mask |= 2;
                    }
                    case "y" -> {
                        if (ft != TAG_INT) return null;
                        y = input.readInt();
                        mask |= 4;
                    }
                    case "z" -> {
                        if (ft != TAG_INT) return null;
                        z = input.readInt();
                        mask |= 8;
                    }
                    case "t" -> {
                        if (ft != TAG_INT) return null;
                        delay = input.readInt();
                        mask |= 16;
                    }
                    case "p" -> {
                        if (ft != TAG_INT) return null;
                        prioVal = input.readInt();
                        if (prioVal < -3 || prioVal > 3) return null;
                        mask |= 32;
                    }
                    default -> {
                        return null;
                    }
                }
            }
            if (mask != 63) {
                return null;
            }
            list.add(new SavedTick<>(typeVal, new BlockPos(x, y, z), delay, TickPriority.byValue(prioVal)));
        }
        return list;
    }

    private static @Nullable List<CompoundTag> readCompoundListDirect(RegionFile.FastByteArrayDataInput input, NbtAccounter accounter) throws IOException {
        byte elemType = input.readByte();
        int count = input.readInt();
        if (count < 0 || count > input.remaining()) return null;
        if (count == 0) {
            return List.of();
        }
        if (elemType != TAG_COMPOUND) {
            // Non-compound list: checked-skip elements and return empty list (matches ListTag::compoundStream)
            for (int i = 0; i < count; ++i) {
                if (!skipTagChecked(elemType, input, 2)) return null;
            }
            return List.of();
        }
        accounter.accountBytes(36L);
        accounter.accountBytes(4L, count);
        List<CompoundTag> list = new ArrayList<>(Math.min(count, 64));
        accounter.pushDepth(); // account for enclosing ListTag + root depth
        accounter.pushDepth();
        try {
            for (int i = 0; i < count; ++i) {
                CompoundTag ct = CompoundTag.TYPE.load(input, accounter);
                // Match ListTag.tryUnwrap + ListTag::compoundStream
                if (ct.size() == 1 && ct.contains("")) {
                    Tag unwrapped = ct.get("");
                    if (unwrapped instanceof CompoundTag innerCt) {
                        list.add(innerCt);
                    }
                } else {
                    list.add(ct);
                }
            }
        } finally {
            accounter.popDepth();
            accounter.popDepth();
        }
        return list;
    }

    /**
     * PillowMC: overflow-safe, exact-length, depth-checked NBT tag skipper (prevents negative-length or silent-clamp bypasses).
     */
    private static boolean skipTagChecked(byte tagId, RegionFile.FastByteArrayDataInput input, int depth) throws IOException {
        return switch (tagId) {
            case 1 -> input.skipExact(1); // Byte
            case 2 -> input.skipExact(2); // Short
            case 3, 5 -> input.skipExact(4); // Int, Float
            case 4, 6 -> input.skipExact(8); // Long, Double
            case 7 -> { // ByteArray
                int n = input.readInt();
                yield n >= 0 && input.skipExact(n);
            }
            case 8 -> { // String
                int n = input.readUnsignedShort();
                yield input.skipExact(n);
            }
            case 9 -> { // List
                if (depth >= 512) yield false;
                byte et = input.readByte();
                int n = input.readInt();
                if (n < 0) yield false;
                if (n == 0) yield true;
                yield switch (et) {
                    case 1 -> input.skipExact(n);
                    case 2 -> n <= (input.remaining() >>> 1) && input.skipExact(n << 1);
                    case 3, 5 -> n <= (input.remaining() >>> 2) && input.skipExact(n << 2);
                    case 4, 6 -> n <= (input.remaining() >>> 3) && input.skipExact(n << 3);
                    case 7, 8, 9, 10, 11, 12 -> {
                        for (int i = 0; i < n; ++i) {
                            if (!skipTagChecked(et, input, depth + 1)) yield false;
                        }
                        yield true;
                    }
                    default -> false;
                };
            }
            case 10 -> { // Compound
                if (depth >= 512) yield false;
                byte t;
                while ((t = input.readByte()) != TAG_END) {
                    int keyLen = input.readUnsignedShort();
                    if (!input.skipExact(keyLen)) yield false;
                    if (!skipTagChecked(t, input, depth + 1)) yield false;
                }
                yield true;
            }
            case 11 -> { // IntArray
                int n = input.readInt();
                yield n >= 0 && n <= (input.remaining() >>> 2) && input.skipExact(n << 2);
            }
            case 12 -> { // LongArray
                int n = input.readInt();
                yield n >= 0 && n <= (input.remaining() >>> 3) && input.skipExact(n << 3);
            }
            default -> false;
        };
    }

    // ==================== Existing CompoundTag-Based Helpers ====================

    static @Nullable PalettedContainer<BlockState> parseBlockStates(PalettedContainerFactory factory, CompoundTag tag) {
        Tag paletteTag = tag.get("palette");
        if (!(paletteTag instanceof ListTag paletteList) || paletteList.isEmpty()) {
            return null;
        }
        int paletteSize = paletteList.size();
        Map<String, Block> blockLookup = getBlockLookup();
        if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && paletteSize == 1 && paletteList.getFirst() instanceof StringTag name) {
            Block block = blockLookup.get(name.value());
            return block == null ? null : new PalettedContainer<>(block.defaultBlockState(), factory.blockStatesStrategy());
        }
        List<BlockState> entries = new ArrayList<>(paletteSize);

        for (int i = 0; i < paletteSize; ++i) {
            Tag item = paletteList.get(i);
            // Minecraft 26.3+ BlockState.CODEC encodes default block states directly as StringTag!
            if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && item instanceof StringTag strTag) {
                Block block = blockLookup.get(strTag.value());
                if (block == null) {
                    return null;
                }
                entries.add(block.defaultBlockState());
                continue;
            }
            if (!(item instanceof CompoundTag entryTag)) {
                return null;
            }
            Tag idTag = entryTag.get(FastChunkFormatBridge.BLOCK_STATE_ID_TAG);
            if (!(idTag instanceof StringTag idStr)) {
                return null;
            }
            Block block = blockLookup.get(idStr.value());
            if (block == null) {
                return null;
            }
            StateDefinition<Block, BlockState> def = block.getStateDefinition();
            BlockState state = block.defaultBlockState();
            if (!def.isSingletonState()) {
                Tag propsTag = entryTag.get(StateHolder.PROPERTIES_TAG);
                if (propsTag instanceof CompoundTag props && !props.isEmpty()) {
                    for (String propName : props.keySet()) {
                        Property<?> property = def.getProperty(propName);
                        if (property == null) {
                            return null;
                        }
                        Tag valTag = props.get(propName);
                        if (!(valTag instanceof StringTag valStr)) {
                            return null;
                        }
                        BlockState updated = setPropertyValue(state, property, valStr.value());
                        if (updated == null) {
                            return null;
                        }
                        state = updated;
                    }
                }
            }
            entries.add(state);
        }

        long[] rawData = null;
        if (paletteSize > 1) {
            Tag dataTag = tag.get("data");
            if (!(dataTag instanceof LongArrayTag longArrayTag)) {
                return null;
            }
            // Clone to match DFU LongStream.toArray() defensive copy semantics (never alias NBT array)
            rawData = longArrayTag.getAsLongArray().clone();
        }

        return PalettedContainer.unpackDirect(factory.blockStatesStrategy(), entries, rawData);
    }

    static @Nullable PalettedContainer<Holder<Biome>> parseBiomes(PalettedContainerFactory factory, CompoundTag tag) {
        Tag paletteTag = tag.get("palette");
        if (!(paletteTag instanceof ListTag paletteList) || paletteList.isEmpty()) {
            return null;
        }
        int paletteSize = paletteList.size();
        Strategy<Holder<Biome>> strategy = factory.biomeStrategy();
        Map<String, Holder<Biome>> biomeLookup = getBiomeLookup(strategy);
        if (paletteSize == 1 && paletteList.getFirst() instanceof StringTag name) {
            Holder<Biome> biome = biomeLookup.get(name.value());
            return biome == null ? null : new PalettedContainer<>(biome, strategy);
        }
        List<Holder<Biome>> entries = new ArrayList<>(paletteSize);

        for (int i = 0; i < paletteSize; ++i) {
            Tag item = paletteList.get(i);
            if (!(item instanceof StringTag strTag)) {
                return null;
            }
            Holder<Biome> holder = biomeLookup.get(strTag.value());
            if (holder == null) {
                return null;
            }
            entries.add(holder);
        }

        long[] rawData = null;
        if (paletteSize > 1) {
            Tag dataTag = tag.get("data");
            if (!(dataTag instanceof LongArrayTag longArrayTag)) {
                return null;
            }
            rawData = longArrayTag.getAsLongArray().clone();
        }

        return PalettedContainer.unpackDirect(strategy, entries, rawData);
    }

    private static <T extends Comparable<T>> @Nullable BlockState setPropertyValue(BlockState state, Property<T> property, String valueName) {
        Optional<T> val = property.getValue(valueName);
        return val.isPresent() ? state.setValue(property, val.get()) : null;
    }

    private static @Nullable Tag getOrCreateBlockStateTag(BlockState state) {
        int id = net.minecraft.world.level.chunk.FlatBlockStateIndex.idOf(state);
        Tag cached = (id >= 0 && id < BLOCK_STATE_TAG_CACHE.length)
                ? (Tag) TAG_CACHE_HANDLE.getAcquire(BLOCK_STATE_TAG_CACHE, id)
                : BLOCK_STATE_TAG_OVERFLOW.get(state);
        if (cached != null) {
            return cached instanceof CompoundTag ct ? ct.copy() : cached;
        }
        Block block = state.getBlock();
        Identifier key = BuiltInRegistries.BLOCK.getKey(block);
        if (key == null) {
            return null;
        }
        Tag built;
        if (FastChunkFormatBridge.COMPACT_DEFAULT_BLOCK_STATES && state == block.defaultBlockState()) {
            built = StringTag.valueOf(key.toString());
        } else {
            CompoundTag ct = new CompoundTag();
            ct.putString(FastChunkFormatBridge.BLOCK_STATE_ID_TAG, key.toString());
            if (!state.isSingletonState()) {
                CompoundTag props = new CompoundTag();
                for (Property<?> prop : state.getProperties()) {
                    props.putString(prop.getName(), net.minecraft.util.Util.getPropertyName(prop, state.getValue(prop)));
                }
                ct.put(StateHolder.PROPERTIES_TAG, props);
            }
            built = ct;
        }
        if (id >= 0 && id < BLOCK_STATE_TAG_CACHE.length) {
            TAG_CACHE_HANDLE.setRelease(BLOCK_STATE_TAG_CACHE, id, built);
        } else {
            BLOCK_STATE_TAG_OVERFLOW.put(state, built);
        }
        return built instanceof CompoundTag ct ? ct.copy() : built;
    }

    static @Nullable CompoundTag writeBlockStates(PalettedContainer.FastPacked<BlockState> packed) {
        List<BlockState> entries = packed.paletteEntries();
        int size = entries.size();
        ListTag paletteTag = new ListTag(new ArrayList<>(size));
        for (int i = 0; i < size; ++i) {
            Tag encoded = getOrCreateBlockStateTag(entries.get(i));
            if (encoded == null) {
                return null;
            }
            paletteTag.add(encoded);
        }
        CompoundTag out = new CompoundTag();
        out.put("palette", paletteTag);
        long[] raw = packed.rawStorage();
        if (raw != null) {
            out.put("data", new LongArrayTag(raw));
        }
        return out;
    }

    static @Nullable CompoundTag writeBiomes(PalettedContainerFactory factory, PalettedContainerRO<Holder<Biome>> container) {
        if (!(container instanceof PalettedContainer<Holder<Biome>> pc)) {
            return null;
        }
        PalettedContainer.FastPacked<Holder<Biome>> packed = pc.packFast(factory.biomeStrategy());
        List<Holder<Biome>> entries = packed.paletteEntries();
        int size = entries.size();
        ListTag paletteTag = new ListTag(new ArrayList<>(size));
        for (int i = 0; i < size; ++i) {
            Holder<Biome> holder = entries.get(i);
            Optional<net.minecraft.resources.ResourceKey<Biome>> keyOpt = holder.unwrapKey();
            if (keyOpt.isEmpty()) {
                return null;
            }
            Identifier id = keyOpt.get().identifier();
            StringTag tag = BIOME_TAG_CACHE.get(id);
            if (tag == null) {
                tag = StringTag.valueOf(id.toString());
                BIOME_TAG_CACHE.put(id, tag);
            }
            paletteTag.add(tag);
        }
        CompoundTag out = new CompoundTag();
        out.put("palette", paletteTag);
        long[] raw = packed.rawStorage();
        if (raw != null) {
            out.put("data", new LongArrayTag(raw));
        }
        return out;
    }
}
