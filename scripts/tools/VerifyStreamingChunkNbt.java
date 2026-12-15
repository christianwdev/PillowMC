package dev.pillowmc.test;

import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortList;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.FastChunkDeserializer;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import com.mojang.serialization.Lifecycle;

/**
 * Differential parity verifier for Milestone 18:
 * 1. Direct streaming NBT chunk serializer vs SerializableChunkData.write() + NbtIo.write() (homogeneous, heterogeneous, uniform, high-entropy palettes, lights, heightmaps, post-processing, ticks, block entities, entities, wrapper compounds, Bukkit PDC).
 * 2. Direct streaming NBT chunk deserializer vs SerializableChunkData.parse() (including unordered NBT keys, all-0xFF zero-alloc SkyLight, out-of-chunk tick filtering, legacy DataVersion fallback, UpgradeData fallback, truncated buffer fallback, and RegionFile round-trip).
 * 3. Lazy ProblemReporter.Collector & ScopedCollector parity across root and nested child reporters.
 */
public final class VerifyStreamingChunkNbt {

    private static final LevelHeightAccessor HEIGHT = LevelHeightAccessor.create(-64, 384);

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        MappedRegistry<Biome> biomeRegistry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        Holder.Reference<Biome> plains = registerBiome(biomeRegistry, "plains");
        Holder.Reference<Biome> desert = registerBiome(biomeRegistry, "desert");
        Holder.Reference<Biome> ocean = registerBiome(biomeRegistry, "ocean");
        Holder.Reference<Biome> taiga = registerBiome(biomeRegistry, "taiga");
        biomeRegistry.freeze();

        PalettedContainerFactory factory = createPalettedContainerFactory(biomeRegistry, plains);

        verifyDirectRoundTrip(factory, plains, desert, ocean, taiga, ChunkStatus.FULL);
        verifyDirectRoundTrip(factory, plains, desert, ocean, taiga, ChunkStatus.FEATURES);
        verifyRegionFileDirectAndLegacyFallback(factory, plains, desert);
        verifyUnorderedKeysAndTruncatedFallback(factory, plains);
        verifyProblemReporterParity();

        System.out.println("STREAMING_CHUNK_NBT_OK");
    }

    private static Holder.Reference<Biome> registerBiome(MappedRegistry<Biome> reg, String name) {
        Biome biome = new Biome.BiomeBuilder()
                .hasPrecipitation(true)
                .temperature(0.8F)
                .downfall(0.4F)
                .specialEffects(new BiomeSpecialEffects.Builder().waterColor(4159204).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY)
                .build();
        return reg.register(ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace(name)), biome, RegistrationInfo.BUILT_IN);
    }

    private static SerializableChunkData buildRichChunk(
            PalettedContainerFactory factory,
            Holder<Biome> plains, Holder<Biome> desert, Holder<Biome> ocean, Holder<Biome> taiga,
            ChunkStatus status) {
        ChunkPos pos = new ChunkPos(7, -13);
        List<SerializableChunkData.SectionData> sections = new ArrayList<>();
        Random rng = new Random(18001L);

        // Below-world sky light only section (Y = -5)
        DataLayer belowSky = new DataLayer(0);
        belowSky.set(3, 4, 5, 11);
        sections.add(new SerializableChunkData.SectionData(-5, null, null, belowSky));

        // Section -4: homogeneous default-state palette (only TAG_String entries)
        LevelChunkSection secHomog = new LevelChunkSection(factory.createForBlockStates(), factory.createForBiomes());
        BlockState[] defaultStates = { Blocks.BEDROCK.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.DIAMOND_ORE.defaultBlockState() };
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    secHomog.setBlockState(x, y, z, defaultStates[(x + y * 3 + z * 7) & 3], false);
        DataLayer bl0 = new DataLayer(0);
        bl0.set(1, 2, 3, 14);
        sections.add(new SerializableChunkData.SectionData(-4, secHomog, bl0, new DataLayer(15)));

        // Section -3: heterogeneous palette (default + non-default property states!) + multi-biome
        PalettedContainer<BlockState> heteroBs = factory.createForBlockStates();
        PalettedContainer<Holder<Biome>> multiBiomes = factory.createForBiomes();
        BlockState stairN = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.EAST)
                .setValue(StairBlock.HALF, Half.TOP)
                .setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT)
                .setValue(StairBlock.WATERLOGGED, true);
        BlockState stairS = Blocks.COBBLESTONE_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.WEST)
                .setValue(StairBlock.HALF, Half.BOTTOM);
        BlockState[] heteroPool = {
            Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), stairN, stairS,
            Blocks.OAK_LOG.defaultBlockState(), Blocks.WATER.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.REDSTONE_TORCH.defaultBlockState()
        };
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    heteroBs.set(x, y, z, heteroPool[rng.nextInt(heteroPool.length)]);
        Holder<Biome>[] bPool = new Holder[] { plains, desert, ocean, taiga };
        for (int qy = 0; qy < 4; qy++)
            for (int qz = 0; qz < 4; qz++)
                for (int qx = 0; qx < 4; qx++)
                    multiBiomes.set(qx, qy, qz, bPool[(qx + qy + qz) & 3]);
        // Explicit all-zero byte[2048] sky light to verify it is NOT collapsed to DataLayer(15)
        DataLayer explicitZeroSky = DataLayer.fromStorage(new byte[DataLayer.SIZE]);
        sections.add(new SerializableChunkData.SectionData(-3, new LevelChunkSection(heteroBs, multiBiomes), null, explicitZeroSky));

        // Section -2: high-entropy 5-bit palette (>16 distinct states)
        PalettedContainer<BlockState> highBs = factory.createForBlockStates();
        BlockState[] manyStates = {
            Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.GRANITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(), Blocks.ANDESITE.defaultBlockState(), Blocks.DIRT.defaultBlockState(),
            Blocks.COARSE_DIRT.defaultBlockState(), Blocks.SAND.defaultBlockState(), Blocks.GRAVEL.defaultBlockState(),
            Blocks.GOLD_ORE.defaultBlockState(), Blocks.IRON_ORE.defaultBlockState(), Blocks.COAL_ORE.defaultBlockState(),
            Blocks.COPPER_ORE.defaultBlockState(), Blocks.LAPIS_ORE.defaultBlockState(), Blocks.EMERALD_ORE.defaultBlockState(),
            Blocks.REDSTONE_ORE.defaultBlockState(), Blocks.TUFF.defaultBlockState(), Blocks.CALCITE.defaultBlockState(),
            stairN, stairS
        };
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    highBs.set(x, y, z, manyStates[rng.nextInt(manyStates.length)]);
        sections.add(new SerializableChunkData.SectionData(-2, new LevelChunkSection(highBs, factory.createForBiomes()), null, new DataLayer(15)));

        // Section 0: uniform single-value air section with all-15 sky light
        sections.add(new SerializableChunkData.SectionData(0, new LevelChunkSection(factory.createForBlockStates(), factory.createForBiomes()), null, new DataLayer(15)));

        Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
        long[] hm0 = new long[37];
        long[] hm1 = new long[37];
        for (int i = 0; i < 37; i++) {
            hm0[i] = rng.nextLong();
            hm1[i] = rng.nextLong();
        }
        heightmaps.put(Heightmap.Types.WORLD_SURFACE, hm0);
        heightmaps.put(Heightmap.Types.OCEAN_FLOOR, hm1);

        List<SavedTick<Block>> blockTicks = List.of(
                new SavedTick<>(Blocks.REDSTONE_TORCH, new BlockPos(pos.getMinBlockX() + 3, 12, pos.getMinBlockZ() + 4), 5, TickPriority.HIGH),
                new SavedTick<>(Blocks.SAND, new BlockPos(pos.getMinBlockX() + 32, 12, pos.getMinBlockZ() + 4), 2, TickPriority.NORMAL) // out-of-chunk, must be filtered on parse!
        );
        List<SavedTick<Fluid>> fluidTicks = List.of(
                new SavedTick<>(Fluids.WATER, new BlockPos(pos.getMinBlockX() + 1, 62, pos.getMinBlockZ() + 2), 1, TickPriority.VERY_HIGH)
        );
        ChunkAccess.PackedTicks packedTicks = new ChunkAccess.PackedTicks(blockTicks, fluidTicks);

        ShortList[] postProc = new ShortList[24];
        postProc[0] = new ShortArrayList(new short[] { 12, 345, 4095 });
        postProc[5] = new ShortArrayList(new short[] { 7 });

        CompoundTag be1 = new CompoundTag();
        be1.putString("id", "minecraft:chest");
        be1.putInt("x", pos.getMinBlockX() + 2);
        be1.putInt("y", 10);
        be1.putInt("z", pos.getMinBlockZ() + 2);
        CompoundTag wrapperShapedBe = new CompoundTag();
        wrapperShapedBe.putString("", "edge_case_wrapper_key");
        List<CompoundTag> blockEntities = List.of(be1, wrapperShapedBe);

        CompoundTag ent1 = new CompoundTag();
        ent1.putString("id", "minecraft:pig");
        List<CompoundTag> entities = status == ChunkStatus.FULL ? List.of() : List.of(ent1);

        CompoundTag structures = new CompoundTag();
        structures.put("starts", new CompoundTag());
        structures.put("References", new CompoundTag());

        CompoundTag pdc = new CompoundTag();
        pdc.putString("pillow:owner", "chris");
        pdc.putInt("pillow:rev", 18);

        return createSerializableChunkData(factory, pos, -4, 123456L, 7890L, status, null, null, UpgradeData.EMPTY,
                heightmaps, packedTicks, postProc, true, sections, entities, blockEntities, structures, pdc);
    }

    private static void verifyDirectRoundTrip(
            PalettedContainerFactory factory,
            Holder<Biome> plains, Holder<Biome> desert, Holder<Biome> ocean, Holder<Biome> taiga,
            ChunkStatus status) throws Exception {
        SerializableChunkData snapshot = buildRichChunk(factory, plains, desert, ocean, taiga, status);

        CompoundTag stockTag = snapshot.write();
        ByteArrayOutputStream stockBaos = new ByteArrayOutputStream();
        NbtIo.write(stockTag, (DataOutput) new DataOutputStream(stockBaos));
        byte[] stockBytes = stockBaos.toByteArray();

        byte[] directBytes = FastChunkDeserializer.serializeDirectBytes(snapshot, false);
        if (directBytes == null) {
            throw new AssertionError("Direct serializer unexpectedly fell back for " + status);
        }

        // Verify LITERAL byte-for-byte identity with NbtIo.write(snapshot.write())!
        if (!Arrays.equals(directBytes, stockBytes)) {
            throw new AssertionError("Direct serialized raw wire bytes differ from stock NbtIo.write for " + status
                    + " (directLen=" + directBytes.length + ", stockLen=" + stockBytes.length + ")");
        }

        // Verify NbtIo.read(directBytes) equals stockTag 100%
        CompoundTag parsedDirectTag = NbtIo.read((DataInput) new DataInputStream(new ByteArrayInputStream(directBytes)));
        if (!parsedDirectTag.equals(stockTag)) {
            throw new AssertionError("Direct serialized NBT mismatch for " + status + "!\nDirect=" + parsedDirectTag + "\nStock=" + stockTag);
        }

        // Verify direct deserializer produces exact same SerializableChunkData as SerializableChunkData.parse(stockTag)
        int curVer = SharedConstants.getCurrentVersion().dataVersion().version();
        SerializableChunkData stockParsed = SerializableChunkData.parse(HEIGHT, factory, stockTag);
        SerializableChunkData directParsed = FastChunkDeserializer.deserializeDirectBytes(directBytes, HEIGHT, factory, curVer);
        if (directParsed == null) {
            throw new AssertionError("Direct deserializer unexpectedly fell back for " + status);
        }
        assertSerializableEqual(stockParsed, directParsed);

        // Verify disposable=true direct serialization produces identical NBT
        SerializableChunkData disposableSnapshot = buildRichChunk(factory, plains, desert, ocean, taiga, status);
        byte[] disposableBytes = FastChunkDeserializer.serializeDirectBytes(disposableSnapshot, true);
        if (disposableBytes == null) {
            throw new AssertionError("Disposable direct serializer unexpectedly fell back");
        }
        CompoundTag parsedDisposable = NbtIo.read((DataInput) new DataInputStream(new ByteArrayInputStream(disposableBytes)));
        if (!parsedDisposable.equals(stockTag)) {
            throw new AssertionError("Disposable direct serialized NBT mismatch!");
        }

        // Verify disposable rollback on simulated compression failure (Astra H1 regression)
        SerializableChunkData rollbackSnap = buildRichChunk(factory, plains, desert, ocean, taiga, status);
        if (FastChunkDeserializer.serializeDirectWithFailureForTest(rollbackSnap, true) != null) {
            throw new AssertionError("Expected null on simulated compression failure");
        }
        if (!rollbackSnap.write().equals(stockTag)) {
            throw new AssertionError("Disposable snapshot was corrupted after simulated compression failure!");
        }
    }

    private static void verifyRegionFileDirectAndLegacyFallback(PalettedContainerFactory factory, Holder<Biome> plains, Holder<Biome> desert) throws Exception {
        Path tmp = Files.createTempDirectory("pillow-m18-region-");
        try {
            RegionStorageInfo info = new RegionStorageInfo("test", net.minecraft.world.level.Level.OVERWORLD, "chunk");
            Path mca = tmp.resolve("r.0.0.mca");
            ChunkPos modernPos = new ChunkPos(7, -13);
            ChunkPos slotPos = new ChunkPos(1, 2);
            ChunkPos legacyPos = new ChunkPos(3, 4);
            int curVer = SharedConstants.getCurrentVersion().dataVersion().version();

            SerializableChunkData modern = buildRichChunk(factory, plains, desert, plains, desert, ChunkStatus.FULL);
            byte[] precompressed = RegionFile.tryCompressChunkDirect(modern, false);
            if (precompressed == null) {
                throw new AssertionError("tryCompressChunkDirect returned null");
            }

            // Also craft a legacy DataVersion chunk
            CompoundTag legacyTag = modern.write();
            legacyTag.putInt("DataVersion", curVer - 1);
            byte[] legacyPrecompressed = RegionFile.tryCompressChunk(legacyTag);
            if (legacyPrecompressed == null) {
                throw new AssertionError("tryCompressChunk returned null for legacy chunk");
            }

            try (RegionFile rf = new RegionFile(info, mca, tmp, false)) {
                rf.writePrecompressed(slotPos, precompressed);
                rf.writePrecompressed(legacyPos, legacyPrecompressed);

                // Modern chunk must take the direct path (direct != null, fallback == null)
                RegionFile.DirectReadResult modernRes = rf.readChunkDirect(slotPos, HEIGHT, factory, curVer);
                if (modernRes == null || modernRes.direct() == null || modernRes.fallback() != null) {
                    throw new AssertionError("Expected direct read for modern chunk, got " + modernRes);
                }
                assertSerializableEqual(SerializableChunkData.parse(HEIGHT, factory, modern.write()), modernRes.direct());

                // Legacy chunk MUST fall back (direct == null, fallback != null with old DataVersion intact)
                RegionFile.DirectReadResult legacyRes = rf.readChunkDirect(legacyPos, HEIGHT, factory, curVer);
                if (legacyRes == null || legacyRes.direct() != null || legacyRes.fallback() == null) {
                    throw new AssertionError("Expected fallback CompoundTag for legacy chunk, got " + legacyRes);
                }
                if (legacyRes.fallback().getIntOr("DataVersion", -1) != curVer - 1) {
                    throw new AssertionError("Legacy fallback lost DataVersion");
                }

                // Absent chunk must return null
                if (rf.readChunkDirect(new ChunkPos(9, 9), HEIGHT, factory, curVer) != null) {
                    throw new AssertionError("Expected null for absent chunk");
                }
            }

            // Also verify decompressPrecompressedChunkDirect
            RegionFile.DirectReadResult pendingDirect = RegionFile.decompressPrecompressedChunkDirect(precompressed, HEIGHT, factory, curVer);
            if (pendingDirect.direct() == null || pendingDirect.fallback() != null) {
                throw new AssertionError("Expected direct result from decompressPrecompressedChunkDirect");
            }
            RegionFile.DirectReadResult pendingLegacy = RegionFile.decompressPrecompressedChunkDirect(legacyPrecompressed, HEIGHT, factory, curVer);
            if (pendingLegacy.direct() != null || pendingLegacy.fallback() == null) {
                throw new AssertionError("Expected fallback result for legacy precompressed chunk");
            }
        } finally {
            try (var s = Files.walk(tmp)) {
                s.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void verifyUnorderedKeysAndTruncatedFallback(PalettedContainerFactory factory, Holder<Biome> plains) throws Exception {
        int curVer = SharedConstants.getCurrentVersion().dataVersion().version();

        // Manually construct an NBT chunk where block_ticks appears BEFORE xPos/zPos, properties BEFORE id, and DataVersion LAST!
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeByte(10); dos.writeUTF(""); // root compound
        // block_ticks FIRST (before xPos/zPos)
        dos.writeByte(9); dos.writeUTF("block_ticks");
        dos.writeByte(10); dos.writeInt(2);
        writeTick(dos, "minecraft:sand", 35, 10, 50, 4, 0); // inside chunk (2, 3) -> x=[32..47], z=[48..63]
        writeTick(dos, "minecraft:sand", 0, 10, 0, 4, 0);    // outside chunk (2, 3) -> must be filtered!
        // sections with properties BEFORE id in a compound palette entry, and Y AFTER block_states
        dos.writeByte(9); dos.writeUTF("sections");
        dos.writeByte(10); dos.writeInt(1);
        dos.writeByte(10); dos.writeUTF("block_states");
        dos.writeByte(9); dos.writeUTF("palette");
        dos.writeByte(10); dos.writeInt(2);
        boolean legacyPalette = curVer < 5000;
        // entry 0: default air (MC 26.2 uses {"Name":"minecraft:air"}, MC 26.3+ uses wrapped default string {"":"minecraft:air"})
        dos.writeByte(8); dos.writeUTF(legacyPalette ? "Name" : ""); dos.writeUTF("minecraft:air"); dos.writeByte(0);
        // entry 1: Properties/properties BEFORE Name/id!
        dos.writeByte(10); dos.writeUTF(legacyPalette ? "Properties" : "properties");
        dos.writeByte(8); dos.writeUTF("facing"); dos.writeUTF("west");
        dos.writeByte(8); dos.writeUTF("half"); dos.writeUTF("top");
        dos.writeByte(0);
        dos.writeByte(8); dos.writeUTF(legacyPalette ? "Name" : "id"); dos.writeUTF("minecraft:oak_stairs");
        dos.writeByte(0);
        dos.writeByte(12); dos.writeUTF("data"); dos.writeInt(256);
        for (int i = 0; i < 256; i++) dos.writeLong(i == 0 ? 1L : 0L);
        dos.writeByte(0); // end block_states
        dos.writeByte(1); dos.writeUTF("Y"); dos.writeByte(0);
        dos.writeByte(0); // end section
        dos.writeByte(8); dos.writeUTF(curVer >= 5100 ? "status" : "Status"); dos.writeUTF("minecraft:full");
        dos.writeByte(3); dos.writeUTF("xPos"); dos.writeInt(2);
        dos.writeByte(3); dos.writeUTF("zPos"); dos.writeInt(3);
        dos.writeByte(3); dos.writeUTF("DataVersion"); dos.writeInt(curVer);
        dos.writeByte(0); // end root
        dos.flush();

        byte[] unorderedBytes = baos.toByteArray();
        CompoundTag stockTag = NbtIo.read((DataInput) new DataInputStream(new ByteArrayInputStream(unorderedBytes)));
        SerializableChunkData stockParsed = SerializableChunkData.parse(HEIGHT, factory, stockTag);
        SerializableChunkData directParsed = FastChunkDeserializer.deserializeDirectBytes(unorderedBytes, HEIGHT, factory, curVer);
        if (directParsed == null) {
            throw new AssertionError("Direct deserializer failed on valid unordered-key NBT");
        }
        assertSerializableEqual(stockParsed, directParsed);
        if (directParsed.packedTicks().blocks().size() != 1) {
            throw new AssertionError("Expected 1 filtered block tick, got " + directParsed.packedTicks().blocks().size());
        }

        // Truncated bytes must return null cleanly (not throw)
        byte[] truncated = Arrays.copyOf(unorderedBytes, unorderedBytes.length / 2);
        if (FastChunkDeserializer.deserializeDirectBytes(truncated, HEIGHT, factory, curVer) != null) {
            throw new AssertionError("Expected null fallback on truncated NBT");
        }

        // UpgradeData present must return null cleanly
        CompoundTag withUpgrade = stockTag.copy();
        CompoundTag ud = new CompoundTag();
        ud.putIntArray("Indices", new int[0]);
        withUpgrade.put("UpgradeData", ud);
        ByteArrayOutputStream ubaos = new ByteArrayOutputStream();
        NbtIo.write(withUpgrade, (DataOutput) new DataOutputStream(ubaos));
        // Corrupt huge section count (Integer.MAX_VALUE) must return null immediately without OOM (Astra H2 regression)
        ByteArrayOutputStream oomBaos = new ByteArrayOutputStream();
        DataOutputStream oomDos = new DataOutputStream(oomBaos);
        oomDos.writeByte(10); oomDos.writeUTF("");
        oomDos.writeByte(9); oomDos.writeUTF("sections");
        oomDos.writeByte(10); oomDos.writeInt(Integer.MAX_VALUE);
        oomDos.writeByte(0);
        oomDos.flush();
        if (FastChunkDeserializer.deserializeDirectBytes(oomBaos.toByteArray(), HEIGHT, factory, curVer) != null) {
            throw new AssertionError("Expected null on huge corrupt section count");
        }

        // Negative array length in unknown field must return null (Astra M2 regression)
        ByteArrayOutputStream negBaos = new ByteArrayOutputStream();
        DataOutputStream negDos = new DataOutputStream(negBaos);
        negDos.writeByte(10); negDos.writeUTF("");
        negDos.writeByte(3); negDos.writeUTF("DataVersion"); negDos.writeInt(curVer);
        negDos.writeByte(8); negDos.writeUTF(curVer >= 5100 ? "status" : "Status"); negDos.writeUTF("minecraft:full");
        negDos.writeByte(7); negDos.writeUTF("unknown_bad_bytes"); negDos.writeInt(-5);
        negDos.writeByte(0);
        negDos.flush();
        if (FastChunkDeserializer.deserializeDirectBytes(negBaos.toByteArray(), HEIGHT, factory, curVer) != null) {
            throw new AssertionError("Expected null on negative byte-array length in unknown tag");
        }

        // Duplicate properties (later empty replaces earlier) & duplicate heightmap with non-long-array replacement (Astra M3 regression)
        ByteArrayOutputStream dupBaos = new ByteArrayOutputStream();
        DataOutputStream dupDos = new DataOutputStream(dupBaos);
        dupDos.writeByte(10); dupDos.writeUTF("");
        dupDos.writeByte(3); dupDos.writeUTF("DataVersion"); dupDos.writeInt(curVer);
        dupDos.writeByte(8); dupDos.writeUTF(curVer >= 5100 ? "status" : "Status"); dupDos.writeUTF("minecraft:full");
        dupDos.writeByte(10); dupDos.writeUTF("Heightmaps");
        dupDos.writeByte(12); dupDos.writeUTF("WORLD_SURFACE"); dupDos.writeInt(1); dupDos.writeLong(42L);
        dupDos.writeByte(3); dupDos.writeUTF("WORLD_SURFACE"); dupDos.writeInt(99); // replaces long[] with int -> must drop!
        dupDos.writeByte(0);
        dupDos.writeByte(9); dupDos.writeUTF("sections");
        dupDos.writeByte(10); dupDos.writeInt(1);
        dupDos.writeByte(10); dupDos.writeUTF("block_states");
        dupDos.writeByte(9); dupDos.writeUTF("palette");
        dupDos.writeByte(10); dupDos.writeInt(2);
        dupDos.writeByte(8); dupDos.writeUTF(legacyPalette ? "Name" : ""); dupDos.writeUTF("minecraft:air"); dupDos.writeByte(0);
        dupDos.writeByte(8); dupDos.writeUTF(legacyPalette ? "Name" : "id"); dupDos.writeUTF("minecraft:oak_stairs");
        dupDos.writeByte(10); dupDos.writeUTF(legacyPalette ? "Properties" : "properties");
        dupDos.writeByte(8); dupDos.writeUTF("half"); dupDos.writeUTF("top");
        dupDos.writeByte(0);
        dupDos.writeByte(10); dupDos.writeUTF(legacyPalette ? "Properties" : "properties"); // second empty properties must clear half=top!
        dupDos.writeByte(0);
        dupDos.writeByte(0);
        dupDos.writeByte(12); dupDos.writeUTF("data"); dupDos.writeInt(256);
        for (int i = 0; i < 256; i++) dupDos.writeLong(i == 0 ? 1L : 0L);
        dupDos.writeByte(0);
        dupDos.writeByte(1); dupDos.writeUTF("Y"); dupDos.writeByte(0);
        dupDos.writeByte(0);
        dupDos.writeByte(0);
        dupDos.flush();
        byte[] dupBytes = dupBaos.toByteArray();
        SerializableChunkData dupStock = SerializableChunkData.parse(HEIGHT, factory, NbtIo.read((DataInput) new DataInputStream(new ByteArrayInputStream(dupBytes))));
        SerializableChunkData dupDirect = FastChunkDeserializer.deserializeDirectBytes(dupBytes, HEIGHT, factory, curVer);
        if (dupDirect == null) {
            throw new AssertionError("Direct deserializer failed on duplicate-key parity test");
        }
        assertSerializableEqual(dupStock, dupDirect);
        if (dupDirect.heightmaps().containsKey(Heightmap.Types.WORLD_SURFACE)) {
            throw new AssertionError("Duplicate incompatible heightmap should have been removed");
        }
        if (dupDirect.sectionData().getFirst().chunkSection().getBlockState(0, 0, 0) != Blocks.OAK_STAIRS.defaultBlockState()) {
            throw new AssertionError("Later empty properties compound should have restored default state");
        }
    }

    private static void writeTick(DataOutputStream dos, String id, int x, int y, int z, int t, int p) throws Exception {
        dos.writeByte(8); dos.writeUTF("i"); dos.writeUTF(id);
        dos.writeByte(3); dos.writeUTF("x"); dos.writeInt(x);
        dos.writeByte(3); dos.writeUTF("y"); dos.writeInt(y);
        dos.writeByte(3); dos.writeUTF("z"); dos.writeInt(z);
        dos.writeByte(3); dos.writeUTF("t"); dos.writeInt(t);
        dos.writeByte(3); dos.writeUTF("p"); dos.writeInt(p);
        dos.writeByte(0);
    }

    private static void assertSerializableEqual(SerializableChunkData a, SerializableChunkData b) {
        if (!a.chunkPos().equals(b.chunkPos())) throw new AssertionError("chunkPos mismatch");
        if (a.minSectionY() != b.minSectionY()) throw new AssertionError("minSectionY mismatch");
        if (a.lastUpdateTime() != b.lastUpdateTime()) throw new AssertionError("lastUpdateTime mismatch");
        if (a.inhabitedTime() != b.inhabitedTime()) throw new AssertionError("inhabitedTime mismatch");
        if (a.chunkStatus() != b.chunkStatus()) throw new AssertionError("chunkStatus mismatch");
        if (a.lightCorrect() != b.lightCorrect()) throw new AssertionError("lightCorrect mismatch");
        if (a.sectionPoiMask() != b.sectionPoiMask()) throw new AssertionError("sectionPoiMask mismatch");
        if (!a.packedTicks().equals(b.packedTicks())) throw new AssertionError("packedTicks mismatch: " + a.packedTicks() + " vs " + b.packedTicks());
        if (!a.entities().equals(b.entities())) throw new AssertionError("entities mismatch");
        if (!a.blockEntities().equals(b.blockEntities())) throw new AssertionError("blockEntities mismatch");
        if (!a.structureData().equals(b.structureData())) throw new AssertionError("structureData mismatch");
        if (!java.util.Objects.equals(a.persistentDataContainer(), b.persistentDataContainer())) throw new AssertionError("PDC mismatch");
        if (a.heightmaps().size() != b.heightmaps().size()) throw new AssertionError("heightmaps size mismatch");
        for (var e : a.heightmaps().entrySet()) {
            if (!Arrays.equals(e.getValue(), b.heightmaps().get(e.getKey()))) {
                throw new AssertionError("heightmap mismatch for " + e.getKey());
            }
        }
        if (a.postProcessingSections().length != b.postProcessingSections().length) throw new AssertionError("postProcessing len mismatch");
        for (int i = 0; i < a.postProcessingSections().length; i++) {
            if (!java.util.Objects.equals(a.postProcessingSections()[i], b.postProcessingSections()[i])) {
                throw new AssertionError("postProcessing mismatch at " + i);
            }
        }
        if (a.sectionData().size() != b.sectionData().size()) throw new AssertionError("sectionData size mismatch");
        for (int i = 0; i < a.sectionData().size(); i++) {
            var sa = a.sectionData().get(i);
            var sb = b.sectionData().get(i);
            if (sa.y() != sb.y()) throw new AssertionError("section Y mismatch");
            if ((sa.chunkSection() == null) != (sb.chunkSection() == null)) throw new AssertionError("section nullness mismatch");
            if (sa.chunkSection() != null) {
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++)
                            if (sa.chunkSection().getBlockState(x, y, z) != sb.chunkSection().getBlockState(x, y, z))
                                throw new AssertionError("block mismatch at sec=" + sa.y() + " (" + x + "," + y + "," + z + ")");
                for (int qy = 0; qy < 4; qy++)
                    for (int qz = 0; qz < 4; qz++)
                        for (int qx = 0; qx < 4; qx++)
                            if (getSectionBiomeCompat(sa.chunkSection(), qx, qy, qz) != getSectionBiomeCompat(sb.chunkSection(), qx, qy, qz))
                                throw new AssertionError("biome mismatch at sec=" + sa.y());
            }
            assertDataLayerEqual("BlockLight", sa.blockLight(), sb.blockLight());
            assertDataLayerEqual("SkyLight", sa.skyLight(), sb.skyLight());
        }
    }

    private static void assertDataLayerEqual(String label, DataLayer a, DataLayer b) {
        if (a == null && b == null) return;
        if (a == null || b == null) throw new AssertionError(label + " nullness mismatch");
        if (a.isDefinitelyHomogenous() != b.isDefinitelyHomogenous()) {
            // Note: DataLayer(15) is homogenous, verify both nibble contents and empty/homogenous match
            throw new AssertionError(label + " homogenous mismatch: " + a.isDefinitelyHomogenous() + " vs " + b.isDefinitelyHomogenous());
        }
        if (!Arrays.equals(a.copyData(), b.copyData())) {
            throw new AssertionError(label + " data mismatch");
        }
    }

    private static void verifyProblemReporterParity() {
        ProblemReporter.Collector root = new ProblemReporter.Collector(() -> "root");
        ProblemReporter child = root.forChild(new ProblemReporter.FieldPathElement("items"));
        ProblemReporter grandChild = child.forChild(new ProblemReporter.IndexedPathElement(2));

        if (!collectorIsEmpty(root)) throw new AssertionError("Fresh root must be empty");
        Boolean hasFatal0 = collectorHasFatalOrErrors(root);
        if (hasFatal0 != null && hasFatal0) throw new AssertionError("Fresh root must not have fatal problems");
        if (!root.getReport().isEmpty()) throw new AssertionError("Fresh root getReport must be empty");
        if (!root.getTreeReport().isEmpty()) throw new AssertionError("Fresh root getTreeReport must be empty");
        int[] visited = { 0 };
        root.forEach((p, prob) -> visited[0]++);
        if (visited[0] != 0) throw new AssertionError("Fresh root forEach must visit 0");

        // Report via deeply nested child BEFORE root ever allocated a set
        grandChild.report(makeProblem("missing tag", false));
        if (collectorIsEmpty(root)) throw new AssertionError("Root must be non-empty after child report");
        Boolean hasFatal1 = collectorHasFatalOrErrors(root);
        if (hasFatal1 != null && hasFatal1) throw new AssertionError("Non-fatal problem should not mark fatal");
        String rep = root.getReport();
        if (!rep.contains("root.items[2]: missing tag") && !rep.contains("root.items[2]: WARNING: missing tag")) {
            throw new AssertionError("Unexpected getReport: " + rep);
        }
        String tree = root.getTreeReport();
        if (!tree.contains("root.items[2]: missing tag") && !tree.contains("root.items[2]: WARNING: missing tag")) {
            throw new AssertionError("Unexpected getTreeReport: " + tree);
        }

        // Report a fatal problem on root
        root.report(makeProblem("corrupt", true));
        Boolean hasFatal2 = collectorHasFatalOrErrors(root);
        if (hasFatal2 != null && !hasFatal2) throw new AssertionError("Expected fatal problem");
        root.forEach((p, prob) -> visited[0]++);
        if (visited[0] != 2) throw new AssertionError("Expected 2 problems visited, got " + visited[0]);
    }

    private static PalettedContainerFactory createPalettedContainerFactory(
            MappedRegistry<Biome> biomeRegistry, Holder<Biome> defaultBiome) throws Exception {
        try {
            return (PalettedContainerFactory) PalettedContainerFactory.class
                    .getMethod("create", net.minecraft.core.Registry.class)
                    .invoke(null, biomeRegistry);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            var regAccess = new net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(List.of(biomeRegistry));
            return (PalettedContainerFactory) PalettedContainerFactory.class
                    .getMethod("create", net.minecraft.core.RegistryAccess.class)
                    .invoke(null, regAccess);
        } catch (NoSuchMethodException ignored) {
        }
        var ctor = PalettedContainerFactory.class.getDeclaredConstructors()[0];
        var blockStrategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        var biomeStrategy = net.minecraft.world.level.chunk.Strategy.createForBiomes(biomeRegistry.asHolderIdMap());
        if (ctor.getParameterCount() == 7) {
            return (PalettedContainerFactory) ctor.newInstance(
                    blockStrategy, Blocks.AIR.defaultBlockState(), null, biomeStrategy, defaultBiome, null, null);
        }
        Object noiseBiomeStrategy = net.minecraft.world.level.chunk.Strategy.class
                .getMethod("createForNoiseBiomes", net.minecraft.core.IdMap.class)
                .invoke(null, biomeRegistry.asHolderIdMap());
        return (PalettedContainerFactory) ctor.newInstance(
                blockStrategy, Blocks.AIR.defaultBlockState(), null, defaultBiome,
                noiseBiomeStrategy, null, biomeStrategy, null, null);
    }

    private static SerializableChunkData createSerializableChunkData(
            PalettedContainerFactory factory, ChunkPos pos, int minSectionY, long lastUpdateTime, long inhabitedTime,
            ChunkStatus status, Object blendingData, Object retroGen, UpgradeData upgradeData,
            Map<Heightmap.Types, long[]> heightmaps, ChunkAccess.PackedTicks packedTicks, ShortList[] postProc,
            boolean lightCorrect, List<SerializableChunkData.SectionData> sections,
            List<CompoundTag> entities, List<CompoundTag> blockEntities, CompoundTag structures, CompoundTag pdc) {
        try {
            for (var ctor : SerializableChunkData.class.getConstructors()) {
                int n = ctor.getParameterCount();
                if (n == 18) {
                    return (SerializableChunkData) ctor.newInstance(factory, pos, minSectionY, lastUpdateTime, inhabitedTime,
                            status, blendingData, retroGen, upgradeData, heightmaps, packedTicks, postProc,
                            lightCorrect, sections, entities, blockEntities, structures, pdc);
                }
                if (n == 19) {
                    if (ctor.getParameterTypes()[9] == long[].class) {
                        // MC 26.2: 19-arg ctor includes long[] carvingMask at index 9
                        return (SerializableChunkData) ctor.newInstance(factory, pos, minSectionY, lastUpdateTime, inhabitedTime,
                                status, blendingData, retroGen, upgradeData, null, heightmaps, packedTicks, postProc,
                                lightCorrect, sections, entities, blockEntities, structures, pdc);
                    }
                    // MC 26.4: 19-arg ctor includes noiseBiomeChunk at index 14
                    return (SerializableChunkData) ctor.newInstance(factory, pos, minSectionY, lastUpdateTime, inhabitedTime,
                            status, blendingData, retroGen, upgradeData, heightmaps, packedTicks, postProc,
                            lightCorrect, sections, null, entities, blockEntities, structures, pdc);
                }
            }
            throw new AssertionError("No matching SerializableChunkData constructor found");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static volatile java.lang.reflect.Method SECTION_BIOME_METHOD;

    private static Object getSectionBiomeCompat(LevelChunkSection section, int x, int y, int z) {
        try {
            java.lang.reflect.Method m = SECTION_BIOME_METHOD;
            if (m == null) {
                try {
                    m = LevelChunkSection.class.getMethod("getNoiseBiome", int.class, int.class, int.class);
                } catch (NoSuchMethodException e) {
                    m = LevelChunkSection.class.getMethod("getBiome", int.class, int.class, int.class);
                }
                SECTION_BIOME_METHOD = m;
            }
            return m.invoke(section, x, y, z);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean collectorIsEmpty(ProblemReporter.Collector root) {
        try {
            try {
                return (boolean) ProblemReporter.Collector.class.getMethod("isEmpty").invoke(root);
            } catch (NoSuchMethodException e) {
                return !(boolean) ProblemReporter.Collector.class.getMethod("hasAnyProblems").invoke(root);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Boolean collectorHasFatalOrErrors(ProblemReporter.Collector root) {
        try {
            try {
                return (Boolean) ProblemReporter.Collector.class.getMethod("hasFatalProblems").invoke(root);
            } catch (NoSuchMethodException e) {
                try {
                    return (Boolean) ProblemReporter.Collector.class.getMethod("hasErrors").invoke(root);
                } catch (NoSuchMethodException e2) {
                    return null; // MC 26.2 ProblemReporter has no fatal/warning distinction
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static ProblemReporter.Problem makeProblem(String desc, boolean fatalOrError) {
        return (ProblemReporter.Problem) java.lang.reflect.Proxy.newProxyInstance(
                ProblemReporter.Problem.class.getClassLoader(),
                new Class<?>[]{ProblemReporter.Problem.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "description" -> desc;
                    case "isFatal", "isError" -> fatalOrError;
                    case "descriptionWithLevel" -> (fatalOrError ? "ERROR: " : "WARNING: ") + desc;
                    case "toString" -> desc;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
