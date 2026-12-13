package net.minecraft.world.level.chunk.storage;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/**
 * Fork optimization: Zero-DFU fast deserializer for Anvil chunk sections (block_states, biomes)
 * and common chunk metadata. Returns null on any malformed or unexpected entry so callers
 * seamlessly fall back to stock DataFixerUpper codecs for 100% 1:1 parity.
 */
final class FastChunkDeserializer {

    private static volatile @Nullable Map<String, Block> BLOCK_BY_NAME;
    private static volatile @Nullable Map<String, ChunkStatus> STATUS_BY_NAME;
    // PillowMC: reload-safe single-entry biome lookup cache avoids pinning old registries across reloads
    private record BiomeLookupCache(IdMap<Holder<Biome>> idMap, Map<String, Holder<Biome>> lookup) {}
    private static volatile @Nullable BiomeLookupCache LAST_BIOME_CACHE;
    // PillowMC: JMM-safe acquire/release NBT palette tag cache per BlockState and immutable Identifier->StringTag biome cache
    private static final Tag[] BLOCK_STATE_TAG_CACHE = new Tag[65536];
    private static final VarHandle TAG_CACHE_HANDLE = MethodHandles.arrayElementVarHandle(Tag[].class);
    private static final ConcurrentHashMap<BlockState, Tag> BLOCK_STATE_TAG_OVERFLOW = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Identifier, StringTag> BIOME_TAG_CACHE = new ConcurrentHashMap<>();

    private FastChunkDeserializer() {}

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

    static @Nullable PalettedContainer<BlockState> parseBlockStates(PalettedContainerFactory factory, CompoundTag tag) {
        Tag paletteTag = tag.get("palette");
        if (!(paletteTag instanceof ListTag paletteList) || paletteList.isEmpty()) {
            return null;
        }
        int paletteSize = paletteList.size();
        Map<String, Block> blockLookup = getBlockLookup();
        if (paletteSize == 1 && paletteList.getFirst() instanceof StringTag name) {
            Block block = blockLookup.get(name.value());
            return block == null ? null : new PalettedContainer<>(block.defaultBlockState(), factory.blockStatesStrategy());
        }
        List<BlockState> entries = new ArrayList<>(paletteSize);

        for (int i = 0; i < paletteSize; ++i) {
            Tag item = paletteList.get(i);
            // Minecraft 26.3 BlockState.CODEC encodes default block states directly as StringTag!
            if (item instanceof StringTag strTag) {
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
            Tag idTag = entryTag.get(StateHolder.ID_TAG);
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
        if (state == block.defaultBlockState()) {
            built = StringTag.valueOf(key.toString());
        } else {
            CompoundTag ct = new CompoundTag();
            ct.putString(StateHolder.ID_TAG, key.toString());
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
