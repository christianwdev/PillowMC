package net.minecraft.world.level.chunk.storage;

import it.unimi.dsi.fastutil.shorts.ShortList;
import java.util.List;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.jspecify.annotations.Nullable;

/**
 * Per-version format constants and record factory bridge for {@link FastChunkDeserializer} (MC 26.4.1).
 */
final class FastChunkFormatBridge {

    static final String STATUS_KEY = "status";
    static final String BLOCK_STATE_ID_TAG = StateHolder.ID_TAG;
    static final boolean COMPACT_DEFAULT_BLOCK_STATES = true;
    static final boolean REJECT_RETROGEN = true;
    static final boolean REJECT_CARVING_MASK = false;
    static final boolean REJECT_NOISE_BIOMES = true;

    private FastChunkFormatBridge() {}

    static boolean hasUnsupportedSnapshotFields(SerializableChunkData snapshot) {
        return snapshot.blendingData() != null
                || snapshot.retroGen() != null
                || snapshot.noiseBiomeChunk() != null
                || !snapshot.upgradeData().isEmpty();
    }

    static int maxBiomePaletteSize(PalettedContainerFactory factory) {
        return factory.biomeStrategy().entryCount();
    }

    static SerializableChunkData newSerializableChunkData(
            PalettedContainerFactory containerFactory,
            ChunkPos chunkPos,
            int minSecY,
            long lastUpdate,
            long inhabitedTime,
            ChunkStatus chunkStatus,
            Map<Heightmap.Types, long[]> heightmaps,
            ChunkAccess.PackedTicks packedTicks,
            ShortList[] postProcessing,
            boolean isLightOn,
            List<SerializableChunkData.SectionData> sectionData,
            List<CompoundTag> entities,
            List<CompoundTag> blockEntities,
            CompoundTag structureData,
            @Nullable Tag persistentDataContainer,
            @Nullable ChunkSkyLightSources precomputedSky,
            long poiMask) {
        return new SerializableChunkData(
                containerFactory, chunkPos, minSecY, lastUpdate, inhabitedTime, chunkStatus,
                null, null, UpgradeData.EMPTY, heightmaps, packedTicks, postProcessing,
                isLightOn, sectionData, null, entities, blockEntities, structureData,
                persistentDataContainer, precomputedSky, poiMask);
    }
}
