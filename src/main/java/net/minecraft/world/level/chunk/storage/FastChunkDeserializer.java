package net.minecraft.world.level.chunk.storage;

import java.util.ArrayList;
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
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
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
    private static final ConcurrentHashMap<IdMap<Holder<Biome>>, Map<String, Holder<Biome>>> BIOME_CACHE = new ConcurrentHashMap<>();

    private FastChunkDeserializer() {}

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
        return BIOME_CACHE.computeIfAbsent(globalMap, (idMap) -> {
            Map<String, Holder<Biome>> built = new HashMap<>(128);
            for (Holder<Biome> holder : idMap) {
                String name = holder.getRegisteredName();
                built.put(name, holder);
                if (name.startsWith("minecraft:")) {
                    built.put(name.substring(10), holder);
                }
            }
            return built;
        });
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
}
