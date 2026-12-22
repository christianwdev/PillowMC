package net.minecraft.world.level.levelgen.densityfunction;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import java.io.*;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.*;
import net.minecraft.tags.*;
import net.minecraft.util.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.*;
import net.minecraft.world.level.chunk.storage.*;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.op.*;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import net.minecraft.world.ticks.*;
import org.spigotmc.PillowCommand;

/** Faults at real storage, generation, placement, registry and density-buffer boundaries. */
public final class VerifyChunkIoWorldgenAudit {
    private static final ChunkPos POS = new ChunkPos(0, 0);
    private static final LevelHeightAccessor HEIGHT = LevelHeightAccessor.create(0, 16);
    private static RegionStorageInfo info;
    private static PalettedContainerFactory factory;
    private static HolderLookup.Provider registries;
    private static ServerLevel level;
    private static Holder<Biome> plains;

    public static void main(String[] args) throws Exception {
        System.setProperty("MC_DEBUG_ENABLED", "true");
        System.setProperty("MC_DEBUG_FEATURE_COUNT", "true");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            info = new RegionStorageInfo("audit", Level.OVERWORLD, "chunk");
            registries = VanillaRegistries.createWorldLookup();
            plains = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
            var ids = new IdMapper<Holder<Biome>>();
            ids.add(plains);
            factory = createPalettedContainerFactory(ids, plains);
            level = shell(ServerLevel.class);
            field(Level.class, "palettedContainerFactory").set(level, factory);
            field(Level.class, "dimensionTypeRegistration").set(level,
                    registries.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD));
            regions();
            damagedFiles();
            unreadableEntities();
            unreadableSections();
            generationOrder();
            sharedFiles();
            legacyReads();
            sections();
            generation();
            palettesAndTicks();
            savesAndUnload();
            density();
            biomes();
            placement();
            mixedTerrain();
            aquifer();
            reloadTags();
            System.out.println("CHUNK_IO_WORLDGEN_AUDIT_OK");
        } finally {
            Util.shutdownExecutors();
        }
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    private interface Action { void run() throws Exception; }

    private static void expect(Class<? extends Throwable> type, Action action) throws Exception {
        try {
            action.run();
        } catch (Throwable failure) {
            if (type.isInstance(failure instanceof InvocationTargetException ? failure.getCause() : failure)) return;
            throw failure;
        }
        throw new AssertionError("Expected " + type);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Method method(Class<?> owner, String name) {
        Method method = Arrays.stream(owner.getDeclaredMethods()).filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
        method.setAccessible(true);
        return method;
    }

    // Avoid starting a network server. Only populate the world/manager fields used by the tested operations.
    private static <T> T shell(Class<T> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field(unsafe, "theUnsafe").get(null), type));
    }

    /** Damage that needs more than freeing one slot, and cases where nothing may be overwritten. */
    private static void damagedFiles() throws Exception {
        Path dir = Files.createTempDirectory("pillow-damaged");
        byte[] record = RegionFile.tryCompressChunk(new CompoundTag());
        var salvage = method(RegionFile.class, "salvage");

        // A file shorter than its header is moved aside whole.
        Path truncated = dir.resolve("r.0.0.mca");
        Files.write(truncated, new byte[5000]);
        try (var storage = new RegionFileStorage(info, dir, false)) {
            method(RegionFileStorage.class, "salvage").invoke(storage, POS);
            check(!Files.exists(truncated), "truncated region left in place");
            check(copies(dir, "r.0.0.mca").size() == 1 && Files.size(copies(dir, "r.0.0.mca").getFirst()) == 5000, "truncated region not kept");
            check(storage.read(POS) == null, "truncated region still unreadable");
        }
        Files.delete(copies(dir, "r.0.0.mca").getFirst());

        // An external record is copied before it is dropped.
        ByteBuffer external = ByteBuffer.allocate(3 * 4096);
        external.putInt(2 << 8 | 1);
        external.position(2 * 4096).putInt(1).put((byte) (2 | 128));
        Files.write(truncated, external.array());
        Path mcc = dir.resolve("c.0.0.mcc");
        byte[] damaged = {1, 2, 3, 4};
        Files.write(mcc, damaged);
        try (var region = new RegionFile(info, truncated, dir, false)) {
            expect(IOException.class, () -> region.readChunkNbt(POS));
            salvage.invoke(region, POS);
            check(!region.hasChunk(POS), "external slot still occupied");
            check(copies(dir, "c.0.0.mcc").size() == 1
                    && Arrays.equals(damaged, Files.readAllBytes(copies(dir, "c.0.0.mcc").getFirst())), "external record not kept");
        }

        // Without a backup, the slot must stay as it is.
        try (var region = new RegionFile(info, truncated, dir, false)) {
            region.writePrecompressed(POS, record);
            field(RegionFile.class, "headerRepairFailed").setBoolean(region, true);
            expect(IOException.class, () -> salvage.invoke(region, POS));
            field(RegionFile.class, "headerRepairFailed").setBoolean(region, false);
            Path away = dir.resolve("away");
            Files.move(truncated, away);
            expect(IOException.class, () -> salvage.invoke(region, POS));
            check(region.hasChunk(POS), "slot freed although its backup failed");
            Files.move(away, truncated);
        }

        var worker = shellWorker(dir);
        worker.close();
        var late = (CompletableFuture<?>) method(IOWorker.class, "salvage").invoke(worker, POS);
        check(late.handle((ignored, failure) -> failure instanceof IOException).join(), "salvage during shutdown reported success");

        // Only I/O errors are worth a second read, and an Error must not discard the record.
        for (Throwable failure : new Throwable[]{new IOException("disk"), new IllegalStateException("codec"), new StackOverflowError()}) {
            int[] calls = new int[3];
            try (var storage = new SimpleRegionStorage(info, dir, net.minecraft.util.datafix.DataFixers.getDataFixer(), false,
                    net.minecraft.util.datafix.DataFixTypes.ENTITY_CHUNK) {
                @Override public CompletableFuture<Optional<CompoundTag>> read(ChunkPos pos) {
                    ++calls[0];
                    return CompletableFuture.failedFuture(failure);
                }
                @Override public CompletableFuture<Void> salvage(ChunkPos pos) {
                    ++calls[1];
                    return CompletableFuture.completedFuture(null);
                }
            }) {
                var result = storage.readOrSalvage(POS, cause -> {
                    check(cause == failure, "wrong failure reported");
                    ++calls[2];
                });
                check(result.isCompletedExceptionally() == failure instanceof Error, "wrong result after " + failure);
            }
            check(calls[0] == (failure instanceof IOException ? 2 : 1) && calls[1] == (failure instanceof Error ? 0 : 1) && calls[2] == 1,
                    failure + ": reads, salvages and reports were " + Arrays.toString(calls));
        }
    }

    private static List<Path> copies(Path dir, String name) throws IOException {
        try (var paths = Files.list(dir)) {
            return paths.filter(path -> path.getFileName().toString().startsWith(name + ".corrupt-")).toList();
        }
    }

    private static IOWorker shellWorker(Path dir) throws Exception {
        var constructor = IOWorker.class.getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(info, dir, false);
    }

    /** Entities that could not be read must not block saving, and must not be replaced by an empty list on disk. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void unreadableEntities() throws Exception {
        var manager = net.minecraft.world.level.entity.PersistentEntitySectionManager.class;
        var storageType = field(manager, "permanentStorage").getType();
        int[] stored = {0};
        boolean[] broken = {true};
        Object storage = Proxy.newProxyInstance(storageType.getClassLoader(), new Class<?>[]{storageType}, (proxy, called, args) -> {
            if (called.getName().equals("storeEntities")) ++stored[0];
            if (!called.getName().equals("loadEntities")) return null;
            return broken[0] ? CompletableFuture.failedFuture(new IOException("no backup possible"))
                    : CompletableFuture.completedFuture(new net.minecraft.world.level.entity.ChunkEntities<>(POS, List.of()));
        });
        var instance = manager.getConstructors()[0].newInstance(net.minecraft.world.entity.Entity.class, null, storage);
        var statuses = (Map<Long, Object>) field(manager, "chunkLoadStatuses").get(instance);
        var loaded = Arrays.stream(field(manager, "chunkLoadStatuses").get(instance).getClass().getClassLoader()
                .loadClass(manager.getName() + "$ChunkLoadStatus").getEnumConstants()).filter(value -> value.toString().equals("LOADED")).findFirst().orElseThrow();
        var store = manager.getDeclaredMethod("storeChunkSections", long.class, Consumer.class);
        store.setAccessible(true);
        for (int expected = 0; expected < 2; ++expected) {
            method(manager, "requestChunkLoad").invoke(instance, 0L);
            check(((Queue) field(manager, "loadingInbox").get(instance)).poll() != null, "failed entity load left the chunk pending");
            statuses.put(0L, loaded);
            check((boolean) store.invoke(instance, 0L, (Consumer<Object>) ignored -> {}), "unreadable entity chunk blocks saving");
            check(stored[0] == expected, "stored " + stored[0] + " entity lists, expected " + expected);
            broken[0] = false;
        }
    }

    /** A section record that can be neither read nor copied aside must stay on disk. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void unreadableSections() throws Exception {
        Path dir = Files.createTempDirectory("pillow-sections");
        boolean[] copied = {false};
        int[] written = {0};
        try (var storage = new SimpleRegionStorage(info, dir, net.minecraft.util.datafix.DataFixers.getDataFixer(), false,
                net.minecraft.util.datafix.DataFixTypes.POI_CHUNK) {
            @Override public CompletableFuture<Optional<CompoundTag>> read(ChunkPos pos) {
                return CompletableFuture.failedFuture(new IOException("damaged"));
            }
            @Override public CompletableFuture<Void> salvage(ChunkPos pos) {
                return copied[0] ? CompletableFuture.completedFuture(null) : CompletableFuture.failedFuture(new IOException("disk full"));
            }
            @Override public CompletableFuture<Void> write(ChunkPos pos, CompoundTag tag) {
                ++written[0];
                return CompletableFuture.completedFuture(null);
            }
        }) {
            var constructor = SectionStorage.class.getConstructors()[0];
            Object[] args = new Object[constructor.getParameterCount()];
            for (int i = 0; i < args.length; ++i) {
                Class<?> type = constructor.getParameterTypes()[i];
                args[i] = type == SimpleRegionStorage.class ? storage
                        : type == Codec.class ? Codec.INT
                        : type == LevelHeightAccessor.class ? LevelHeightAccessor.create(0, 16)
                        : type.getSimpleName().equals("Provider") ? registries
                        : Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, called, values) ->
                                called.getReturnType() == Optional.class ? Optional.empty()
                                        : called.isDefault() ? InvocationHandler.invokeDefault(proxy, called, values) : null);
            }
            var sections = constructor.newInstance(args);
            var read = method(SectionStorage.class, "tryRead");
            var write = SectionStorage.class.getDeclaredMethod("writeChunk", ChunkPos.class);
            write.setAccessible(true);
            for (int expected = 0; expected < 2; ++expected) {
                ((CompletableFuture<?>) read.invoke(sections, POS)).join();
                write.invoke(sections, POS);
                check(written[0] == expected, "wrote " + written[0] + " section records, expected " + expected);
                copied[0] = true;
            }
        } finally {
            try (var files = Files.list(dir)) { for (Path file : files.toList()) Files.delete(file); }
            Files.delete(dir);
        }
    }

    private static void generationOrder() throws Exception {
        Class<?> type = Class.forName("net.minecraft.server.level.GenerationTaskQueue");
        var constructor = type.getDeclaredConstructor(int.class);
        constructor.setAccessible(true);
        Object queue = constructor.newInstance(47);
        var submit = method(type, "submit");
        var poll = method(type, "poll");
        var setLevel = method(type, "setLevel");
        var setUrgent = method(type, "setUrgent");
        check(poll.invoke(queue) == null, "empty queue returned a task");
        submit.invoke(queue, 1L, 40, "far");
        submit.invoke(queue, 2L, 33, "near");
        submit.invoke(queue, 3L, 40, "far2");
        submit.invoke(queue, 4L, 1000, "unloaded");
        submit.invoke(queue, 2L, 33, "near2");
        submit.invoke(queue, 5L, 45, "urgent");
        submit.invoke(queue, 6L, 44, "raised");
        setUrgent.invoke(queue, 5L, true);
        setLevel.invoke(queue, 6L, 31);
        setLevel.invoke(queue, 7L, 31);
        var order = new ArrayList<Object>();
        for (Object task; (task = poll.invoke(queue)) != null; ) order.add(task);
        check(order.equals(List.of("urgent", "raised", "near", "near2", "far", "far2", "unloaded")), "wrong order " + order);
        submit.invoke(queue, 8L, 20, "next");
        submit.invoke(queue, 5L, 45, "still urgent");
        setUrgent.invoke(queue, 5L, false);
        check("next".equals(poll.invoke(queue)) && "still urgent".equals(poll.invoke(queue)) && poll.invoke(queue) == null, "urgency not cleared");

        // Every submitted task must be taken exactly once when many threads poll.
        var taken = ConcurrentHashMap.<Object>newKeySet();
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 20_000; ++i) {
                int id = i;
                submit.invoke(queue, (long) (i % 500), i % 45, id);
                if (i % 7 == 0) setLevel.invoke(queue, (long) (i % 500), i % 11);
                pool.execute(() -> {
                    try {
                        check(taken.add(poll.invoke(queue)), "task taken twice");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
            }
        }
        check(taken.size() == 20_000 && poll.invoke(queue) == null, "tasks lost: " + taken.size());
    }

    /** Replacing a file must keep its link and permissions, and cleanup must delete only abandoned library copies. */
    private static void sharedFiles() throws Exception {
        Path dir = Files.createTempDirectory("pillow-files");
        Path real = dir.resolve("real.yml");
        Path link = dir.resolve("pillow.yml");
        Files.writeString(real, "config-version: 2\n");
        boolean posix = Files.getFileStore(dir).supportsFileAttributeView("posix");
        if (posix) Files.setPosixFilePermissions(real, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException notPermitted) {
            link = real; // Windows needs a privilege for this
        }
        org.spigotmc.PillowConfig.init(link.toFile());
        check(Files.size(real) > 100 && (link == real || Files.isSymbolicLink(link)), "saving the configuration replaced a link");
        if (posix) check(Files.getPosixFilePermissions(real).size() == 5, "configuration permissions changed");
        try (var files = Files.list(dir)) {
            check(files.count() == (link == real ? 1 : 2), "temporary configuration files left behind");
        }

        String lib = "lib.test";
        Path current = Files.createDirectory(dir.resolve("pillowmc-native-1"));
        Path old = Files.createDirectory(dir.resolve("pillowmc-native-2"));
        Path recent = Files.createDirectory(dir.resolve("pillowmc-native-3"));
        Path foreign = Files.createDirectory(dir.resolve("pillowmc-native-4"));
        for (Path copy : List.of(current, old, recent, foreign)) Files.write(copy.resolve(lib), new byte[1]);
        Files.write(foreign.resolve("other"), new byte[1]);
        var hourAgo = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3_600_000L);
        for (Path copy : List.of(current, old, foreign)) Files.setLastModifiedTime(copy, hourAgo);
        method(PillowNativeSimd.class, "deleteAbandonedCopies").invoke(null, current, lib);
        check(Files.exists(current.resolve(lib)) && Files.exists(recent.resolve(lib)), "cleanup deleted a library in use");
        check(!Files.exists(old) && Files.exists(foreign.resolve("other")), "cleanup missed an abandoned copy or deleted another file");
    }

    private static ProtoChunk proto() {
        return new ProtoChunk(POS, UpgradeData.EMPTY, HEIGHT, factory, null);
    }

    private static final class FaultChannel extends FileChannel {
        final FileChannel disk;
        boolean failHeader, failPayload;
        Path requiredExternal;
        FaultChannel(FileChannel disk) { this.disk = disk; }

        public int write(ByteBuffer src, long offset) throws IOException {
            if (offset == 0 && failHeader) {
                if (requiredExternal != null) {
                    check(Files.isRegularFile(requiredExternal), "header published before external payload");
                    requiredExternal = null;
                }
                failHeader = false;
                disk.write(src.slice(0, 4100), 0);
                throw new IOException("partial header");
            }
            if (offset >= 8192 && failPayload) {
                failPayload = false;
                throw new IOException("payload");
            }
            return disk.write(src, offset);
        }
        public int read(ByteBuffer b, long p) throws IOException { return disk.read(b, p); }
        public void force(boolean metadata) throws IOException { disk.force(metadata); }
        public long size() throws IOException { return disk.size(); }
        protected void implCloseChannel() throws IOException { disk.close(); }
        public int read(ByteBuffer b) { throw new UnsupportedOperationException(); }
        public int write(ByteBuffer b) { throw new UnsupportedOperationException(); }
        public long read(ByteBuffer[] b, int o, int n) { throw new UnsupportedOperationException(); }
        public long write(ByteBuffer[] b, int o, int n) { throw new UnsupportedOperationException(); }
        public long position() { throw new UnsupportedOperationException(); }
        public FileChannel position(long p) { throw new UnsupportedOperationException(); }
        public FileChannel truncate(long s) { throw new UnsupportedOperationException(); }
        public long transferTo(long p, long n, WritableByteChannel c) { throw new UnsupportedOperationException(); }
        public long transferFrom(ReadableByteChannel c, long p, long n) { throw new UnsupportedOperationException(); }
        public MappedByteBuffer map(MapMode m, long p, long n) { throw new UnsupportedOperationException(); }
        public FileLock lock(long p, long s, boolean shared) { throw new UnsupportedOperationException(); }
        public FileLock tryLock(long p, long s, boolean shared) { throw new UnsupportedOperationException(); }
    }

    private static void regions() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "region");
        Path file = dir.resolve("r.0.0.mca");
        Path external = dir.resolve("c.0.0.mcc");
        CompoundTag tag = new CompoundTag();
        tag.putInt("value", 17);
        byte[] small = RegionFile.tryCompressChunk(tag);
        byte[] entropy = new byte[1200000];
        new Random(71).nextBytes(entropy);
        CompoundTag large = new CompoundTag();
        large.putByteArray("bytes", entropy);
        byte[] big = RegionFile.tryCompressChunk(large);
        try (RegionFile region = new RegionFile(info, file, dir, false)) {
            check(region.readChunkNbt(POS) == null, "empty region");
            region.writePrecompressed(POS, small);
            Field channel = field(RegionFile.class, "file");
            var fault = new FaultChannel((FileChannel) channel.get(region));
            channel.set(region, fault);
            var bitmap = (RegionBitmap) field(RegionFile.class, "usedSectors").get(region);
            var offsets = (IntBuffer) field(RegionFile.class, "offsets").get(region);
            var timestamps = (IntBuffer) field(RegionFile.class, "timestamps").get(region);
            timestamps.put(0, 42);
            fault.disk.write(ByteBuffer.allocate(4).putInt(0, 42), 4096);
            int original = offsets.get(0);
            var allocated = bitmap.getUsed();
            Action[] operations = {() -> region.writePrecompressed(POS, big), () -> region.clear(POS),
                    () -> region.writePrecompressed(POS, small), () -> region.writePrecompressed(POS, small)};
            fault.requiredExternal = external;
            for (int i = 0; i < operations.length; i++) {
                fault.failHeader = i != 3;
                fault.failPayload = i == 3;
                expect(IOException.class, operations[i]);
                check(!fault.failHeader && !fault.failPayload, "fault was not reached");
                check(offsets.get(0) == original && timestamps.get(0) == 42, "live header rollback");
                ByteBuffer header = ByteBuffer.wrap(Files.readAllBytes(file));
                check(header.getInt(0) == original && header.getInt(4096) == 42, "disk header rollback");
                check(bitmap.getUsed().equals(allocated) && tag.equals(region.readChunkNbt(POS)), "allocation rollback");
                check(!Files.exists(external), "uncommitted external payload");
            }
            Files.createDirectory(external);
            expect(IOException.class, () -> region.writePrecompressed(POS, big));
            check(bitmap.getUsed().equals(allocated) && tag.equals(region.readChunkNbt(POS)), "external move rollback");
            Files.delete(external);
            region.writePrecompressed(POS, big);
            large.putInt("value", 33);
            fault.failHeader = true;
            expect(IOException.class, () -> region.writePrecompressed(POS, RegionFile.tryCompressChunk(large)));
            large.remove("value");
            check(large.equals(region.readChunkNbt(POS)), "old external payload lost");
            try (var paths = Files.list(dir)) { check(paths.count() == 2, "orphan staging files"); }
            Files.delete(external);
            expect(IOException.class, () -> region.readChunkNbt(POS));
            region.writePrecompressed(POS, small);
            fault.disk.truncate((long) (offsets.get(0) >>> 8) * 4096 + 6);
            expect(IOException.class, () -> region.readChunkNbt(POS));
            expect(IOException.class, () -> region.readChunkDirect(POS, HEIGHT, factory, 0));
            expect(IOException.class, () -> region.getChunkDataInputStream(POS));
            expect(IOException.class, () -> region.doesChunkExist(POS));
            expect(IOException.class, () -> region.scanChunkNbt(POS, new net.minecraft.nbt.visitors.CollectToTag()));
        }
        Files.write(file, new byte[8191]);
        expect(EOFException.class, () -> new RegionFile(info, file, dir, false).close());
        // Slots 0/1 alias, 2 is healthy, 3 has an invalid extended length,
        // 4 is out of bounds, 5 uses unsupported custom compression.
        ByteBuffer bad = ByteBuffer.allocate(6 * 4096);
        bad.putInt(2 << 8 | 1).putInt(2 << 8 | 1).putInt(3 << 8 | 1)
                .putInt(4 << 8 | 255).putInt(999 << 8 | 1).putInt(5 << 8 | 1);
        bad.position(2 * 4096).put(small);
        bad.position(3 * 4096).put(small);
        bad.position(4 * 4096).putInt(Integer.MAX_VALUE);
        bad.position(5 * 4096).putInt(2).put((byte) 127).put((byte) 0);
        Files.write(file, bad.array());
        ChunkPos healthy = new ChunkPos(2, 0);
        var closed = new RegionFile(info, file, dir, false);
        try (var region = closed) {
            for (int slot : new int[]{0, 1, 3, 4}) {
                ChunkPos pos = new ChunkPos(slot, 0);
                expect(IOException.class, () -> region.readChunkNbt(pos));
                expect(IOException.class, () -> region.doesChunkExist(pos));
                expect(IOException.class, () -> region.hasChunk(pos));
                expect(IOException.class, () -> region.writePrecompressed(pos, small));
                expect(IOException.class, () -> region.clear(pos));
                expect(IOException.class, () -> method(RegionFile.class, "writePrecompressedBatch")
                        .invoke(region, List.of(pos), List.of(small)));
                check(!(boolean) method(RegionFile.class, "tryIsChunkAbsent").invoke(region, pos), "corrupt slot considered absent");
            }
            expect(IOException.class, () -> region.doesChunkExist(new ChunkPos(5, 0)));
            check(region.doesChunkExist(healthy) && tag.equals(region.readChunkNbt(healthy)), "healthy record quarantined");
            tag.putInt("value", 29);
            region.writePrecompressed(healthy, RegionFile.tryCompressChunk(tag));
        }
        try {
            closed.doesChunkExist(healthy);
            throw new AssertionError("closed region accepted");
        } catch (IOException failure) {
            check(failure == field(RegionFile.class, "CLOSED_SENTINEL").get(null), "wrapped closed sentinel");
        }
        try (var region = new RegionFile(info, file, dir, false)) {
            check(tag.equals(region.readChunkNbt(healthy)), "healthy update lost");
            expect(IOException.class, () -> region.readChunkNbt(POS));
            check(Arrays.equals(small, Arrays.copyOfRange(Files.readAllBytes(file), 8192, 8192 + small.length)), "overlap overwritten");
        }
        try (var region = new RegionFile(info, file, dir, false)) {
            // Salvage keeps the damaged bytes, then frees only the requested slot.
            byte[] damaged = Files.readAllBytes(file);
            var salvage = method(RegionFile.class, "salvage");
            for (int slot : new int[]{0, 3, 4, 5}) {
                ChunkPos pos = new ChunkPos(slot, 0);
                salvage.invoke(region, pos);
                check(!region.hasChunk(pos) && region.readChunkNbt(pos) == null, "salvaged slot still occupied");
                region.writePrecompressed(pos, small);
                check(region.readChunkNbt(pos) != null, "salvaged slot not writable");
            }
            expect(IOException.class, () -> region.readChunkNbt(new ChunkPos(1, 0)));
            check(tag.equals(region.readChunkNbt(healthy)), "salvage changed a healthy record");
            salvage.invoke(region, new ChunkPos(9, 9));
            List<Path> copies;
            try (var paths = Files.list(dir)) {
                copies = paths.filter(path -> path.getFileName().toString().contains(".corrupt-")).toList();
            }
            check(copies.size() == 1 && java.util.Arrays.equals(damaged, Files.readAllBytes(copies.getFirst())),
                    "salvage must keep exactly one copy of the damaged file, found " + copies);
            Files.delete(copies.getFirst());
        }
        tag.putInt("value", 17);

        expect(IOException.class, () -> RegionFile.decompressPrecompressedChunk(Arrays.copyOf(small, small.length - 2)));
        var bomb = new ByteArrayOutputStream();
        bomb.write(new byte[5]);
        try (var deflater = new DeflaterOutputStream(bomb)) {
            byte[] zeros = new byte[1 << 20];
            for (int i = 0; i < 129; ++i) deflater.write(zeros);
        }
        try {
            RegionFile.decompressPrecompressedChunk(bomb.toByteArray());
            throw new AssertionError("unbounded inflation");
        } catch (IOException expected) {
            check(expected.getMessage().contains("inflate limit"), "inflated past quota");
        }
        var scratch = ((IdleScratch<?>) field(RegionFile.class, "READ_SCRATCH").get(null)).get();
        check(((byte[]) field(scratch.getClass(), "inflatedBuf").get(scratch)).length <= 1048576, "retained inflate buffer");
        check(tag.equals(RegionFile.decompressPrecompressedChunk(small)), "inflater did not recover");
    }

    private static void legacyReads() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "legacy");
        var fixer = (com.mojang.datafixers.DataFixer) Proxy.newProxyInstance(VerifyChunkIoWorldgenAudit.class.getClassLoader(),
                new Class<?>[]{com.mojang.datafixers.DataFixer.class}, (proxy, method, args) -> args[1]);
        try (var storage = new SimpleRegionStorage(info, dir, fixer, false, net.minecraft.util.datafix.DataFixTypes.CHUNK)) {
            CompoundTag old = new CompoundTag(), data = new CompoundTag();
            old.putInt("DataVersion", 1465);
            data.putBoolean("TerrainPopulated", true);
            old.put("Level", data);
            for (int x = -1; x <= 0; x++) for (int z = -1; z <= 0; z++)
                storage.write(new ChunkPos(x, z), old.copy()).get(10, TimeUnit.SECONDS);
            ExecutorService pool = (ExecutorService) field(IOWorker.class, "PARALLEL_READ_POOL").get(null);
            int workers = ((ThreadPoolExecutor) pool).getCorePoolSize();
            CountDownLatch ready = new CountDownLatch(workers), go = new CountDownLatch(1);
            for (int i = 0; i < workers; i++) pool.execute(() -> {
                ready.countDown();
                try { go.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            check(ready.await(10, TimeUnit.SECONDS), "reader saturation");
            List<CompletableFuture<?>> reads = new ArrayList<>();
            AtomicInteger upgrades = new AtomicInteger();
            java.util.function.Function<CompoundTag, SerializableChunkData> upgrade = tag -> {
                check(!Thread.currentThread().getName().startsWith("ChunkIO-Reader-"), "legacy upgrade on reader");
                CompoundTag upgraded = storage.upgradeChunkTag(tag, -1, null, 1466, POS, null);
                check(upgraded.getCompoundOrEmpty("Level").getBooleanOr("LightPopulated", false), "neighbours not read");
                upgrades.incrementAndGet();
                throw new CancellationException("stop before modern conversion");
            };
            for (int i = 0; i < workers; i++) {
                var read = (CompletableFuture<?>) method(SimpleRegionStorage.class, "readChunkData")
                        .invoke(storage, POS, HEIGHT, factory, 1466, upgrade);
                reads.add(read.handle((result, error) -> {
                    check(error instanceof CompletionException && error.getCause() instanceof CancellationException, "upgrade " + error);
                    return null;
                }));
            }
            go.countDown();
            CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
            check(upgrades.get() == workers, "stranded legacy reads");
        }
    }

    private static void sections() throws Exception {
        var first = new CompletableFuture<Void>();
        AtomicInteger attempts = new AtomicInteger(), reports = new AtomicInteger();
        var storage = new SimpleRegionStorage(info, Files.createTempDirectory(Path.of("."), "poi"), null, false, null) {
            public CompletableFuture<Void> write(ChunkPos pos, CompoundTag value) {
                int attempt = attempts.incrementAndGet();
                if (persistent) {
                    if (synchronous) throw new IllegalStateException("serialization failed");
                    return CompletableFuture.failedFuture(new IOException("read-only region"));
                }
                return attempt == 1 ? first : super.write(pos, value);
            }
            boolean persistent, synchronous;
        };
        var reporter = new ChunkIOErrorReporter() {
            public void reportChunkLoadFailure(Throwable error, RegionStorageInfo i, ChunkPos pos) { throw new AssertionError(error); }
            public void reportChunkSaveFailure(Throwable error, RegionStorageInfo i, ChunkPos pos) { reports.incrementAndGet(); }
        };
        try (var sections = new SectionStorage<Integer, Integer>(storage, Codec.INT, n -> n, (n, dirty) -> n,
                dirty -> 77, RegistryAccess.EMPTY, reporter, HEIGHT) {
            void change() { getOrCreate(0); setDirty(0); }
            void drain() {
                int ticks = 0;
                while (hasWork()) {
                    check(++ticks <= 4, "persistent POI failure blocked shutdown");
                    tick(() -> true);
                }
            }
        }) {
            sections.change();
            sections.flushAll();
            check(!sections.hasWork() && attempts.get() == 1, "write submission");
            CompletableFuture.runAsync(() -> first.completeExceptionally(new IOException("disk full"))).join();
            check(sections.hasWork() && reports.get() == 1, "lost section write");
            sections.flush(POS);
            var saved = storage.read(POS).join().orElseThrow();
            check(saved.getCompoundOrEmpty("Sections").getIntOr("0", 0) == 77 && !sections.hasWork(), "section retry");
            for (boolean synchronous : new boolean[]{false, true}) {
                int before = attempts.get(), errors = reports.get();
                storage.persistent = true;
                storage.synchronous = synchronous;
                sections.change();
                sections.drain();
                check(attempts.get() == before + 2 && reports.get() == errors + 2, "unbounded or missing POI retry");
                sections.flushAll();
                sections.drain();
                check(attempts.get() == before + 3, "flush restarted shutdown loop");
                storage.persistent = false;
                sections.flushAll();
                check(attempts.get() == before + 4 && !sections.hasWork(), "deferred POI write lost");
            }
        }
    }

    private static class GenerationHolder extends GenerationChunkHolder {
        CompletableFuture<?> claim;
        GenerationHolder(ChunkPos pos) { super(pos); updateHighestAllowedStatus(null); }
        protected void addSaveDependency(CompletableFuture<?> future) { claim = future; }
        public int getTicketLevel() { return 31; }
        public int getQueueLevel() { return 31; }
    }

    @SuppressWarnings("unchecked")
    private static void generation() throws Exception {
        var holders = new ArrayList<GenerationHolder>();
        var delayed = new CompletableFuture<ChunkAccess>();
        var scheduler = new GeneratingChunkMap() {
            boolean async;
            GenerationChunkHolder failedHolder;
            public GenerationChunkHolder acquireGeneration(long key) {
                var holder = new GenerationHolder(ChunkPos.unpack(key));
                holders.add(holder);
                holder.increaseGenerationRefCount();
                return holder;
            }
            public void releaseGeneration(GenerationChunkHolder holder) { holder.decreaseGenerationRefCount(); }
            public CompletableFuture<ChunkAccess> applyStep(GenerationChunkHolder holder, ChunkStep step, StaticCache2D<GenerationChunkHolder> cache) {
                failedHolder = holder;
                if (async) return delayed;
                throw new IllegalStateException("step failed");
            }
            public ChunkGenerationTask scheduleGenerationTask(ChunkStatus status, ChunkPos pos) { throw new AssertionError(); }
            public void runGenerationTasks() { throw new AssertionError(); }
        };
        var task = ChunkGenerationTask.create(scheduler, ChunkStatus.FULL, POS);
        var center = task.getCenter();
        ((AtomicReference<ChunkGenerationTask>) field(GenerationChunkHolder.class, "task").get(center)).set(task);
        var full = center.scheduleChunkGenerationTask(ChunkStatus.FULL, null);
        var empty = center.scheduleChunkGenerationTask(ChunkStatus.EMPTY, null);
        expect(IllegalStateException.class, task::runUntilWait);
        check(holders.size() > 1 && holders.stream().allMatch(h -> h.claim.isDone()), "stranded generation claims");
        check(full.isCompletedExceptionally() && empty.isCompletedExceptionally(), "pending generation futures");

        checkFailedLookups(scheduler.failedHolder);
        scheduler.async = true;
        var asyncTask = ChunkGenerationTask.create(scheduler, ChunkStatus.EMPTY, POS);
        var asyncCenter = asyncTask.getCenter();
        var pendingStep = asyncTask.runUntilWait();
        check(pendingStep != null && !pendingStep.isDone(), "async generation never started");
        CompletableFuture.runAsync(() -> delayed.completeExceptionally(deepIoException(15))).join();
        check(pendingStep.isCompletedExceptionally(), "lost async failure");
        checkFailedLookups(asyncCenter);
        expect(CompletionException.class, asyncTask::runUntilWait);
        check(holders.stream().allMatch(h -> h.claim.isDone()), "async generation claim stranded");

        // Failed promotions feed into ChunkHolder.saveSync. Its completion must
        // still queue the unload, and the failed step must be safe to inspect.
        var map = shell(ChunkMap.class);
        var unloading = new ChunkHolder(POS, 31, HEIGHT, null, null, null);
        var unloads = new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<ChunkHolder>();
        var queue = new ConcurrentLinkedQueue<Runnable>();
        field(ChunkMap.class, "pendingUnloads").set(map, unloads);
        field(ChunkMap.class, "unloadQueue").set(map, queue);
        unloads.put(POS.pack(), unloading);
        method(GenerationChunkHolder.class, "updateHighestAllowedStatus").invoke(unloading, map);
        scheduler.async = false;
        expect(IllegalStateException.class, () -> method(GenerationChunkHolder.class, "applyStep").invoke(
                unloading, ChunkPyramid.LOADING_PYRAMID.getStepTo(ChunkStatus.EMPTY), scheduler, null));
        var dependency = unloading.scheduleChunkGenerationTask(ChunkStatus.EMPTY, null);
        check(dependency.isCompletedExceptionally(), "missing failed unload dependency");
        method(ChunkHolder.class, "addSaveDependency").invoke(unloading, dependency);
        method(ChunkMap.class, "scheduleUnload").invoke(map, POS.pack(), unloading);
        check(queue.size() == 1, "failed dependency skipped unload");
        queue.remove().run();
        check(unloads.isEmpty(), "failed generation stranded pending unload");

        var holder = new GenerationHolder(POS);
        var proto = proto();
        var promoted = new LevelChunk(level, POS);
        var wrapper = createImposterProtoChunk(promoted, false);
        Method publish = method(GenerationChunkHolder.class, "completeFuture");
        for (ChunkStatus status : ChunkStatus.getStatusList()) {
            if (status != ChunkStatus.FULL && status != ChunkStatus.EMPTY) publish.invoke(holder, status, proto);
        }
        var waiter = (CompletableFuture<?>) method(GenerationChunkHolder.class, "getOrCreateFuture").invoke(holder, ChunkStatus.EMPTY);
        var promotion = waiter.thenRun(() -> holder.replaceProtoChunk(wrapper));
        publish.invoke(holder, ChunkStatus.EMPTY, proto);
        promotion.join();
        publish.invoke(holder, ChunkStatus.FULL, promoted);
        check(holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY) == wrapper &&
                holder.getChunkIfPresentUnchecked(ChunkStatus.FULL) == promoted, "late proto publication");
    }

    private static void checkFailedLookups(GenerationChunkHolder holder) {
        check(holder.getAllFutures().get(ChunkStatus.EMPTY.getIndex()).getSecond().isCompletedExceptionally(), "missing failed step");
        check(holder.getLatestChunk() == null, "failed latest chunk");
        check(holder.getPersistedStatus() == null, "failed persisted status");
        check(holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY) == null, "failed status lookup");
    }

    private static void palettesAndTicks() throws Exception {
        var bits = new SimpleBitStorage(4, 17);
        bits.set(16, 15);
        for (int bad : new int[]{-1, 17, 31}) {
            expect(IllegalArgumentException.class, () -> bits.get(bad));
            expect(IllegalArgumentException.class, () -> bits.set(bad, 0));
            expect(IllegalArgumentException.class, () -> bits.getAndSet(bad, 1));
        }
        for (int bad : new int[]{-1, 16, Integer.MAX_VALUE}) {
            expect(IllegalArgumentException.class, () -> bits.set(16, bad));
            expect(IllegalArgumentException.class, () -> bits.getAndSet(16, bad));
        }
        check(bits.get(16) == 15, "failed set modified storage");
        var strategy = factory.blockStatesStrategy();
        var states = List.of(Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState());
        long[] raw = new long[256];
        raw[255] = 15L << 60;
        expect(MissingPaletteEntryException.class, () -> PalettedContainer.unpackDirect(strategy, states, raw));
        CompoundTag tag = new CompoundTag();
        ListTag palette = new ListTag();
        palette.add(StringTag.valueOf("minecraft:air"));
        palette.add(StringTag.valueOf("minecraft:stone"));
        tag.put("palette", palette);
        tag.putLongArray("data", raw);
        expect(MissingPaletteEntryException.class, () -> method(FastChunkDeserializer.class, "parseBlockStates").invoke(null, factory, tag));
        var container = factory.createForBlockStates();
        container.set(0, 0, 0, states.getLast());
        container.fast4BitRawOrNull()[0] = 15;
        expect(MissingPaletteEntryException.class, () -> container.get(0, 0, 0));
        expect(MissingPaletteEntryException.class, () -> container.count((state, count) -> {}));
        expect(MissingPaletteEntryException.class, () -> container.pack(strategy));

        for (BlockPos pos : List.of(BlockPos.ZERO, new BlockPos(2, 4096, 4))) {
            var first = new SavedTick<>("water", pos, 5, TickPriority.HIGH);
            var duplicate = new SavedTick<>("water", pos, 1, TickPriority.LOW);
            var other = new SavedTick<>("lava", pos, 6, TickPriority.NORMAL);
            var ticks = new LevelChunkTicks<>(List.of(first, duplicate, other));
            check(ticks.pack(0).equals(List.of(first, other)), "persisted duplicates");
            ticks.unpack(10);
            check(ticks.poll().triggerTick() == 15 && !ticks.hasScheduledTick(pos, "water") && ticks.count() == 1, "tick index diverged");
        }
        ChunkMap map = shell(ChunkMap.class);
        field(ChunkMap.class, "updatingChunkMap").set(map, new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>());
        long previous = TicketType.pluginTimeout;
        try {
            TicketType.pluginTimeout = 0;
            check(!TicketType.PLUGIN.hasTimeout(), "zero plugin timeout");
            TicketType.pluginTimeout = 2;
            check(TicketType.PLUGIN.hasTimeout(), "dynamic plugin timeout ignored");
            var storage = new TicketStorage();
            var plugin = new Ticket(TicketType.PLUGIN, 31);
            storage.addTicket(0, plugin);
            storage.purgeStaleTickets(map);
            storage.addTicket(0, plugin);
            storage.purgeStaleTickets(map);
            storage.purgeStaleTickets(map);
            check(storage.getTickets(0).size() == 1, "renewed plugin ticket expired early");
            storage.purgeStaleTickets(map);
            check(storage.getTickets(0).isEmpty() && !storage.shouldKeepDimensionActive(), "plugin ticket never expired");
        } finally {
            TicketType.pluginTimeout = previous;
        }
    }

    // Supply the two boundaries unrelated to the lifecycle under test. The
    // probe's worker belongs to SimpleRegionStorage and is closed by its owner.
    private static class ProbeMap extends ChunkMap {
        ProbeMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override public void close() {}
    }

    private static class ProbeCache extends ServerChunkCache {
        ProbeCache() { super(null, null, null, null, null, null, 0, 0, false, null); }
        boolean flushed;
        @Override public void save(boolean flush) { flushed = flush; }
    }

    @SuppressWarnings("unchecked")
    private static void savesAndUnload() throws Exception {
        ProtoChunk chunk = proto();
        chunk.tryMarkSaved();
        chunk.persistentDataContainer.set(new org.bukkit.NamespacedKey("audit", "saved"),
                org.bukkit.persistence.PersistentDataType.INTEGER, 7);
        check(chunk.isUnsaved() && chunk.tryMarkSaved() && !chunk.isUnsaved() && !chunk.tryMarkSaved(), "PDC-only save");
        Heightmap heights = new Heightmap(chunk, Heightmap.Types.WORLD_SURFACE_WG);
        method(Heightmap.class, "setHeight").invoke(heights, 7, 5, 49153);
        check(heights.getFirstAvailable(7, 5) == 49153, "unsigned height");

        var map = shell(ProbeMap.class);
        var cache = shell(ProbeCache.class);
        var tickets = new TicketStorage();
        field(ServerLevel.class, "chunkSource").set(level, cache);
        field(ServerLevel.class, "server").set(level, shell(net.minecraft.server.dedicated.DedicatedServer.class));
        field(Level.class, "dimension").set(level, Level.OVERWORLD);
        field(ServerChunkCache.class, "level").set(cache, level);
        field(ServerChunkCache.class, "chunkMap").set(cache, map);
        field(ServerChunkCache.class, "ticketStorage").set(cache, tickets);
        field(ChunkMap.class, "level").set(map, level);
        AtomicInteger active = new AtomicInteger();
        field(ChunkMap.class, "activeChunkWrites").set(map, active);
        var jobType = PillowCommand.PregenJob.class;
        var ctor = jobType.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        var job = (PillowCommand.PregenJob) ctor.newInstance(level, "audit", 0, 0, 1, 1, null, null);
        var current = (AtomicReference<PillowCommand.PregenJob>) field(PillowCommand.class, "ACTIVE_JOB").get(null);
        current.set(job);
        Object tile = method(jobType, "tileAt").invoke(job, 0);
        ((List<Object>) field(jobType, "inFlightTiles").get(job)).add(tile);
        method(tile.getClass(), "setTickets").invoke(tile, cache, true);
        check(tickets.getTickets(0).size() == 1, "missing pregen ticket");
        var failure = (AtomicReference<?>) field(jobType, "writeFailure").get(job);
        PillowCommand.trackPregenWrite(level, new ChunkPos(5, 0), CompletableFuture.failedFuture(new IOException()));
        check(failure.get() == null, "unrelated save failed pregen");
        var write = new CompletableFuture<Void>();
        var error = new IOException("target write failed");
        var reported = new AtomicReference<Throwable>();
        var reporter = new ChunkIOErrorReporter() {
            public void reportChunkLoadFailure(Throwable e, RegionStorageInfo i, ChunkPos p) { throw new AssertionError(); }
            public void reportChunkSaveFailure(Throwable e, RegionStorageInfo i, ChunkPos p) { reported.set(e); }
        };
        method(ChunkMap.class, "trackWrite").invoke(map, chunk, false, write, reporter, info);
        check(active.get() == 1 && !chunk.isUnsaved(), "pending save");
        CompletableFuture.runAsync(() -> write.completeExceptionally(error)).join();
        check(chunk.isUnsaved() && active.get() == 0 && reported.get() == error && failure.get() == error, "lost save error");
        PillowCommand.cancelPregenOnUnload(shell(ServerLevel.class));
        check(current.get() == job, "wrong world cancelled");
        PillowCommand.cancelPregenOnUnload(level);
        method(jobType, "pump").invoke(job);
        check(job.isFinished() && current.get() == null && tickets.tickets.isEmpty(), "unload left active job or tickets");

        var completed = new AtomicBoolean();
        var finishing = (PillowCommand.PregenJob) ctor.newInstance(level, "flush", 0, 0, 1, 1, null,
                (Runnable) () -> completed.set(true));
        current.set(finishing);
        var last = new CompletableFuture<Void>();
        PillowCommand.trackPregenWrite(level, POS, CompletableFuture.failedFuture(error));
        PillowCommand.trackPregenWrite(level, POS, last);
        var logged = new AtomicReference<Throwable>();
        var logger = new java.util.logging.Logger("audit", null) {
            @Override public void log(java.util.logging.Level severity, String message, Throwable thrown) {
                if (severity == java.util.logging.Level.SEVERE && message.contains("failed")) logged.set(thrown);
            }
        };
        Field server = field(org.bukkit.Bukkit.class, "server");
        Object previous = server.get(null);
        server.set(null, Proxy.newProxyInstance(org.bukkit.Server.class.getClassLoader(), new Class<?>[]{org.bukkit.Server.class},
                (p, m, args) -> {
                    if (m.getName().equals("getLogger")) return logger;
                    throw new AssertionError(m);
                }));
        try (var executor = Executors.newSingleThreadExecutor()) {
            int initial = last.getNumberOfDependents();
            var finish = executor.submit(() -> method(jobType, "finishAndFlush").invoke(finishing));
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!finish.isDone() && last.getNumberOfDependents() == initial && System.nanoTime() < deadline) Thread.yield();
                check(last.getNumberOfDependents() > initial && !finishing.isFinished() && logged.get() == null, "flush skipped pending write");
            } finally {
                last.complete(null);
            }
            finish.get(5, TimeUnit.SECONDS);
            check(cache.flushed && finishing.isFinished() && current.get() == null && logged.get() == error && !completed.get(),
                    "failed pregen reported success");
        } finally {
            server.set(null, previous);
        }

        var loads = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        field(ServerChunkCache.class, "inFlightAsyncLoads").set(cache, loads);
        field(ServerChunkCache.class, "mainThread").set(cache, Thread.currentThread());
        Field processor = field(ServerChunkCache.class, "mainThreadProcessor");
        var processorCtor = processor.getType().getDeclaredConstructors()[0];
        processorCtor.setAccessible(true);
        processor.set(cache, processorCtor.newInstance(cache, level));
        map.visibleChunkMap = new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>();
        field(ChunkMap.class, "pendingUnloads").set(map, new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>());
        field(ChunkMap.class, "unloadedSinceProbe").set(map, new it.unimi.dsi.fastutil.longs.LongOpenHashSet());
        var probes = new AtomicInteger();
        var joined = new AtomicReference<CompletableFuture<?>>();
        var load = method(ServerChunkCache.class, "getChunkAtAsyncMainThread");
        field(ChunkMap.class, "updatingChunkMap").set(map, new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<ChunkHolder>() {
            public ChunkHolder get(long key) {
                check(loads.containsKey(key) && probes.incrementAndGet() == 1, "duplicate or unregistered existence probe");
                try {
                    joined.set((CompletableFuture<?>) load.invoke(cache, 0, 0, false, false));
                } catch (Exception e) { throw new AssertionError(e); }
                return null;
            }
        });
        try (var storage = new SimpleRegionStorage(info, Files.createTempDirectory(Path.of("."), "probe"), null, false, null)) {
            storage.read(POS).join();
            Field worker = field(SimpleRegionStorage.class, "worker");
            worker.set(map, worker.get(storage));
            var result = (CompletableFuture<?>) load.invoke(cache, 0, 0, false, false);
            var pending = (Queue<Runnable>) field(net.minecraft.util.thread.BlockableEventLoop.class, "pendingRunnables").get(processor.get(cache));
            check(!result.isDone() && !joined.get().isDone() && pending.size() == 1, "probe must remain registered until callback");
            pending.remove().run();
            check(result.get(5, TimeUnit.SECONDS) == null && joined.get().isDone() && probes.get() == 1 && loads.isEmpty(), "existence single flight");

            // A LevelChunk listener mutates the owner's save set. Ensure the I/O thread
            // reports failure but never runs that listener itself.
            field(ChunkMap.class, "mainThreadExecutor").set(map, processor.get(cache));
            var full = new LevelChunk(level, POS);
            full.tryMarkSaved();
            var callback = new AtomicReference<Thread>();
            full.setUnsavedListener(pos -> callback.set(Thread.currentThread()));
            var failed = new CompletableFuture<Void>();
            method(ChunkMap.class, "trackWrite").invoke(map, full, false, failed, reporter, info);
            CompletableFuture.runAsync(() -> failed.completeExceptionally(error)).join();
            check(callback.get() == null && pending.size() == 1, "off-thread eager-save mutation");
            pending.remove().run();
            check(callback.get() == Thread.currentThread() && full.isUnsaved(), "failed LevelChunk lost its retry");

            var closedJob = (PillowCommand.PregenJob) ctor.newInstance(level, "closed", 0, 0, 1, 1, null, null);
            current.set(closedJob);
            probes.set(0);
            var probing = cache.getChunkAtAsync(0, 0, false, false);
            var generating = cache.getChunkAtAsync(0, 0, true, false);
            check(!probing.isDone() && !generating.isDone() && loads.size() == 1 && pending.size() == 1, "missing shared probe");
            field(ServerChunkCache.class, "pendingAsyncFutures").set(cache, ConcurrentHashMap.newKeySet());
            field(ServerChunkCache.class, "savedDataStorage").set(cache, new net.minecraft.world.level.storage.SavedDataStorage(
                    Files.createTempDirectory(Path.of("."), "saved"), null, registries));
            field(ServerChunkCache.class, "lightEngine").set(cache, shell(ThreadedLevelLightEngine.class));
            cache.close(false);
            check(probing.get(2, TimeUnit.SECONDS) == null && generating.get(2, TimeUnit.SECONDS) == null
                    && joined.get().isDone() && loads.isEmpty() && pending.size() == 1, "unload stranded generating probe join");
            method(jobType, "pump").invoke(closedJob);
            check(current.get() == null && closedJob.isFinished(), "closed cache left active job");
        }
    }

    private record Constant(float value) implements DensitySampler {
        public float sampleValue(SamplerContext ctx, int x, int y, int z) { return value; }
        public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) { out.fill(value); }
        public float constantValueForVolume(SamplerContext ctx, DensityVolume volume) { return value; }
        public boolean isYInvariant() { return true; }
        public int highestOutsideNegRangeY(SamplerContext ctx, DensityVolume volume, int y, float bound) { return -999; }
    }

    private static final class CountingArena implements DensityBufferArena {
        final Set<ScopedDensityBuffer> live = Collections.newSetFromMap(new IdentityHashMap<>());
        int acquired;
        public ScopedDensityBuffer acquire(int size) {
            acquired++;
            var buffer = new ScopedDensityBuffer(this, size, size);
            live.add(buffer);
            return buffer;
        }
        public void release(ScopedDensityBuffer b) { check(live.remove(b), "unexpected release"); }
        void verify() { check(acquired != 0 && live.isEmpty(), "outstanding buffers " + live.size()); }
    }

    private static void density() throws Exception {
        var arena = new CountingArena();
        var ctx = SamplerContext.builder().enableCaches().useBufferArena(arena).build();
        var volume = new DensityVolume(4, 64, 4, 0, -32, 0, 1, 1, 1);
        var zero = new Constant(0);
        var negative = new Constant(-1);
        var nan = new Constant(Float.NaN);
        for (float value : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            var mul = new BinaryFunction.MulSampler(zero, new Constant(value));
            check(Float.isNaN(mul.sampleValue(ctx, 0, 0, 0)), "scalar zero product");
            try (var buffer = ctx.acquireBuffer(volume)) {
                mul.sampleVolume(ctx, buffer, volume);
                for (int i = 0; i < volume.size(); i++) check(Float.isNaN(buffer.get(i)), "zero volume product");
            }
        }
        var add = new BinaryFunction.AddSampler(nan, negative, -1, -1);
        check(add.highestOutsideNegRangeY(ctx, volume, 5, -4) == volume.maxBlockY(), "NaN pruned");
        for (DensitySampler s : List.<DensitySampler>of(new BinaryFunction.AddSampler(zero, negative, -1, -1),
                new BinaryFunction.AddSampler(negative, zero, 0, 0), new LerpFunction.ConstFirstSampler(new Constant(1), 0, negative, true),
                new LerpFunction.ConstFirstSampler(zero, -1, negative, true))) {
            check(s.highestOutsideNegRangeY(ctx, volume, 5, -4) == 5, "delegation below sub-volume " + s);
        }
        try {
            var ctor = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction$Sampler")
                    .getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            var interpolated = (DensitySampler) ctor.newInstance(nan, 4, 8, .25f, .125f);
            check(interpolated.checkRangeCoarse(ctx, volume, -2, 2) == 0, "NaN coarse range");
            check(interpolated.highestOutsideNegRangeY(ctx, volume, 5, -4) >= 5, "coarse delegation");
        } catch (ClassNotFoundException ignored) {
            // InterpolatedFunction replaced by UpscaleFunction in 26.4+
        }
        ctx.releaseCachedBuffers();
        arena.verify();
    }

    private static void biomes() throws Exception {
        var random = createRandomState(registries.lookupOrThrow(Registries.NOISE), 114L,
                registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value());
        var volume = new DensityVolume(2, 2, 2, 0, 0, 0, 1, 1, 1);
        var arena = new CountingArena();
        var inject = field(SamplerContext.class, "bufferArena");
        boolean[] sourceBroken = new boolean[1];
        Class<?> resolverType = BiomeSource.class.getMethod("createResolver", Climate.Sampler.class).getReturnType();
        BiomeSource source = createStubBiomeSource(plains, sampler -> {
            SamplerContext ctx = sampler.temperature().context();
            try { inject.set(ctx, arena); } catch (Exception e) { throw new AssertionError(e); }
            ctx.getOrSampleCoarse(new Constant(5), volume);
            if (sourceBroken[0]) throw new IllegalStateException("resolver creation");
            return Proxy.newProxyInstance(resolverType.getClassLoader(), new Class<?>[]{resolverType},
                    (p, m, a) -> switch (m.getName()) {
                        case "getNoiseBiome", "getBiome" -> plains;
                        case "getBiomesWithin" -> Set.of(plains);
                        case "toString" -> "StubBiomeResolver";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> throw new UnsupportedOperationException(m.getName());
                    });
        });
        for (boolean closest : new boolean[]{false, true}) {
            for (boolean broken : new boolean[]{false, true}) {
                int before = arena.acquired;
                sourceBroken[0] = broken;
                Action query = () -> check(source.findBiomeHorizontal(0, 0, 0, 16, 1, h -> true,
                        RandomSource.create(1L), closest, random) != null, "empty biome search");
                if (broken) expect(IllegalStateException.class, query);
                else query.run();
                check(arena.acquired > before, "biome did not sample");
                arena.verify();
            }
        }
        for (boolean broken : new boolean[]{false, true}) {
            sourceBroken[0] = broken;
            int before = arena.acquired;
            Action query = () -> check(source.findClosestBiome3d(BlockPos.ZERO, 16, 4, 4, h -> true, random, level)
                    .getSecond() == plains, "3D biome search");
            if (broken) expect(IllegalStateException.class, query);
            else query.run();
            check(arena.acquired > before, "3D search did not sample");
            arena.verify();
        }
        sourceBroken[0] = false;
        var structure = new Structure(new Structure.StructureSettings(HolderSet.direct(plains))) {
            boolean broken;
            protected Optional<GenerationStub> findGenerationPoint(GenerationContext context) {
                context.climateSampler().temperature().context().getOrSampleCoarse(new Constant(2), volume);
                if (broken) throw new IllegalStateException("generation point");
                return Optional.empty();
            }
            public StructureType<?> type() { throw new UnsupportedOperationException(); }
        };
        var checker = new StructureCheck(null, RegistryAccess.EMPTY, null, Level.OVERWORLD, shell(net.minecraft.world.level.levelgen.DebugLevelSource.class), random, HEIGHT, source, 1L, null);
        for (boolean broken : new boolean[]{false, true}) {
            int before = arena.acquired;
            structure.broken = broken;
            Action query = () -> method(StructureCheck.class, "canCreateStructure").invoke(checker, POS, structure);
            if (broken) expect(IllegalStateException.class, query);
            else query.run();
            check(arena.acquired > before, "structure did not sample");
            arena.verify();
        }

        var multi = MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(List.of(
                Pair.of(Climate.parameters(0, 0, 0, 0, 0, 0, 0), plains))));
        var ctx = SamplerContext.builder().enableCaches().useBufferArena(arena).build();
        var channel = new DensitySampler() {
            boolean broken;
            public boolean isYInvariant() { return true; }
            public float sampleValue(SamplerContext c, int x, int y, int z) { return 0; }
            public void sampleVolume(SamplerContext c, DensityBuffer out, DensityVolume vol) {
                c.getOrSampleCoarse(new Constant(1), vol);
                if (broken) throw new IllegalStateException("channel");
                out.fill(0);
            }
        };
        var bound = channel.bind(ctx);
        var climate = new Climate.Sampler(bound, bound, bound, bound, bound, bound);
        for (int height : new int[]{1, 16}) {
            channel.broken = true;
            expect(IllegalStateException.class, () -> multi.createScopedResolverForChunk(climate, 0, 0, 0, 4, height, 4));
            arena.verify();
            expect(IllegalStateException.class, () -> multi.createResolverForChunk(climate, 0, 0, 0, 4, height, 4));
            arena.verify();
            channel.broken = false;
            check(multi.createResolverForChunk(climate, 0, 0, 0, 4, height, 4).getNoiseBiome(0, 0, 0) == plains, "unscoped resolver");
            arena.verify();
            var first = multi.createScopedResolverForChunk(climate, 0, 0, 0, 4, height, 4);
            check(first.getNoiseBiome(0, 0, 0) == plains, "biome");
            first.close();
            arena.verify();
            try (var second = multi.createScopedResolverForChunk(climate, 0, 0, 0, 4, height, 4)) {
                first.close();
                if (height > 1) {
                    Object pooled = ((IdleScratch<?>) field(MultiNoiseBiomeSource.class, "COLUMN_SCRATCH").get(null)).get();
                    check(field(pooled.getClass(), "inUse").getBoolean(pooled), "double-close released a newer lease");
                }
                check(second.getNoiseBiome(0, 0, 0) == plains, "stale lease");
            }
            arena.verify();
        }
    }

    private static void placement() throws Exception {
        var generator = new FlatLevelSource(FlatLevelGeneratorSettings.getDefault(
                registries.lookupOrThrow(Registries.BIOME), registries.lookupOrThrow(Registries.STRUCTURE_SET),
                registries.lookupOrThrow(Registries.PLACED_FEATURE)));
        // A valid structure must be installed without consulting Bukkit when no
        // listeners exist. An unguarded event would dereference the absent world.
        var structure = new Structure(new Structure.StructureSettings(HolderSet.direct(plains))) {
            protected Optional<GenerationStub> findGenerationPoint(GenerationContext context) {
                return Optional.of(new GenerationStub(BlockPos.ZERO, pieces -> pieces.addPiece(
                        new net.minecraft.world.level.levelgen.structure.structures.DesertPyramidPiece(context.random(), 0, 0))));
            }
            public StructureType<?> type() { throw new UnsupportedOperationException(); }
        };
        var chunk = proto();
        check(org.bukkit.event.world.AsyncStructureSpawnEvent.getHandlerList().getRegisteredListeners().length == 0, "unexpected listeners");
        java.lang.reflect.Method tryGen = null;
        for (var m : ChunkGenerator.class.getDeclaredMethods()) {
            if (m.getName().equals("tryGenerateStructure")) { tryGen = m; break; }
        }
        if (tryGen != null) {
            tryGen.setAccessible(true);
            check((boolean) tryGen.invoke(generator,
                    StructureSet.entry(Holder.direct(structure)), new StructureManager(null, null, null), RegistryAccess.EMPTY,
                    null, null, 123L, chunk, POS, Level.OVERWORLD, null) && isStructureStartValid(chunk.getStartForStructure(structure)),
                    "listener-free structure generation");
        } else {
            var randomState = createRandomState(registries.lookupOrThrow(Registries.NOISE), 123L,
                    registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value());
            var state = shell(ChunkGeneratorStructureState.class);
            field(ChunkGeneratorStructureState.class, "randomState").set(state, randomState);
            field(ChunkGeneratorStructureState.class, "levelSeed").setLong(state, 123L);
            field(ChunkGeneratorStructureState.class, "concentricRingsSeed").setLong(state, 123L);
            var set = new StructureSet(List.of(StructureSet.entry(Holder.direct(structure))),
                    new net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement(1, 0, net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType.LINEAR, 0));
            method(ChunkGenerator.class, "createStructuresForSets").invoke(generator,
                    List.of(Holder.direct(set)), registries, state, new StructureManager(null, null, null), chunk, null, Level.OVERWORLD);
            check(isStructureStartValid(chunk.getStartForStructure(structure)), "listener-free structure generation");
        }

        var placer = new FeaturePlacer(level, generator);
        var visited = new ArrayList<BlockPos>();
        Feature feature = new Feature() {
            public MapCodec<? extends Feature> codec() { throw new UnsupportedOperationException(); }
            public boolean place(WorldGenLevel w, ChunkGenerator g, RandomSource r, BlockPos p) { return visited.add(p); }
        };
        check(SharedConstants.DEBUG_FEATURE_COUNT, "feature counting disabled");
        var counts = (com.google.common.cache.LoadingCache<?, ?>) field(
                net.minecraft.world.level.levelgen.feature.FeatureCountTracker.class, "data").get(null);
        check(counts.getIfPresent(level) == null, "unexpected feature counts");
        check(new PlacedFeature(Holder.direct(feature), List.of()).place(level, generator, RandomSource.create(17), BlockPos.ZERO)
                && visited.equals(List.of(BlockPos.ZERO)) && counts.getIfPresent(level) != null, "missing debug feature count");
        visited.clear();
        class Branch implements PlacementModifier {
            boolean broken;
            public MapCodec<? extends PlacementModifier> codec() { throw new UnsupportedOperationException(); }
            public InclusiveRange<Integer> modifyXzDomain(InclusiveRange<Integer> d) { return d; }
            public void modify(PlacementContext c, RandomSource r, BlockPos p, Consumer<BlockPos> emit) {
                emit.accept(p);
                if (broken) throw new IllegalStateException("modifier");
                emit.accept(p.above());
            }
        }
        var bad = new Branch();
        bad.broken = true;
        var placed = new PlacedFeature(Holder.direct(feature), List.of(new Branch(), bad));
        var random = RandomSource.create(17);
        // The only retained biome supplies the feature, but the queried chunk also
        // contains a biome that the generator excluded from possibleBiomes().
        var retained = new BiomeGenerationSettings[]{BiomeGenerationSettings.EMPTY};
        Method shortcut = method(ChunkGenerator.class, "allBiomesHaveFeature");
        check((boolean) shortcut.invoke(null, false, retained, placed), "sole eligible biome");
        boolean skip = (boolean) shortcut.invoke(null, true, retained, placed);
        var queried = new AtomicInteger();
        var mixed = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getMinY" -> 0;
                    case "getHeight" -> 16;
                    case "getBiome" -> { queried.incrementAndGet(); yield plains; }
                    default -> throw new AssertionError(m);
                });
        var context = new PlacementContext(mixed, generator, Optional.of(placed), skip, 0, 0);
        check(!BiomeFilter.biome().shouldPlace(context, random, BlockPos.ZERO) && queried.get() == 1, "filtered biome bypass");
        expect(IllegalStateException.class, () -> placer.place(placed, random, BlockPos.ZERO));
        boolean hasPrimitiveStack = false;
        for (var f : FeaturePlacer.class.getDeclaredFields()) {
            if (f.getName().equals("stackSize")) { hasPrimitiveStack = true; break; }
        }
        if (hasPrimitiveStack) {
            check(field(FeaturePlacer.class, "stackSize").getInt(placer) == 0, "retained stackSize");
            check(((Collection<?>) field(FeaturePlacer.class, "modifiedPositions").get(placer)).isEmpty(), "retained modifiedPositions");
        } else {
            for (String stack : List.of("positions", "modifiedPositions", "modifierIndices"))
                check(((Collection<?>) field(FeaturePlacer.class, stack).get(placer)).isEmpty(), "retained " + stack);
        }
        bad.broken = false;
        placer.place(placed, random, BlockPos.ZERO);
        check(visited.equals(List.of(BlockPos.ZERO, BlockPos.ZERO.above(), BlockPos.ZERO.above(), BlockPos.ZERO.above(2))), "dirty placement stack");
    }

    private static void mixedTerrain() throws Exception {
        boolean hasFastFill = false;
        for (var m : NoiseBasedChunkGenerator.class.getDeclaredMethods()) {
            if (m.getName().equals("doFillMixedSectionFast")) { hasFastFill = true; break; }
        }
        if (!hasFastFill) return; // 26.4+ uses ChunkTerrainBuilder
        for (boolean flat : new boolean[]{false, true}) {
            var chunk = proto();
            var section = new LevelChunkSection(factory.createForBlockStates(), factory.createForBiomes());
            if (flat) section.enableFlatStaging();
            var surface = new Heightmap(chunk, Heightmap.Types.WORLD_SURFACE_WG);
            var floor = new Heightmap(chunk, Heightmap.Types.OCEAN_FLOOR_WG);
            var state = new BlockState(Blocks.WATER, new net.minecraft.world.level.block.state.properties.Property<?>[]{LiquidBlock.LEVEL},
                    new Comparable<?>[]{0});
            state.initCache();
            check(FlatBlockStateIndex.idOf(state) < 0 && !state.getFluidState().isEmpty(), "unregistered fluid");
            var picker = new Aquifer() {
                public BlockState computeSubstance(int x, int y, int z, double density) {
                    if (x == 1 && z == 0 && y == 15) return state;
                    if (!flat && x == 0 && z == 0 && y > 0) return Blocks.OAK_STAIRS.getStateDefinition().getPossibleStates().get(y);
                    return Blocks.AIR.defaultBlockState();
                }
                public boolean shouldScheduleFluidUpdate() { return true; }
            };
            float[] raw = new float[4096];
            raw[15] = 1;
            check((boolean) method(NoiseBasedChunkGenerator.class, "doFillMixedSectionFast").invoke(null, chunk, section, picker,
                    Blocks.STONE.defaultBlockState(), floor, surface, raw, 16, 0, 0, 0, 0, 15, 15, new byte[256], new BlockPos.MutableBlockPos()), "fill");
            check(surface.getFirstAvailable(1, 0) == 16, "fallback height flat=" + flat);
            check(chunk.getPostProcessing()[0] != null && chunk.getPostProcessing()[0].contains(
                    ProtoChunk.packOffsetCoordinates(new BlockPos(1, 15, 0))), "missing fallback fluid flat=" + flat);
        }
    }

    private static void aquifer() throws Exception {
        var config = new Aquifer.Config(null, null, null, null, null, null);
        var water = new Aquifer.FluidStatus(80, Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 2));
        var lava = new Aquifer.FluidStatus(80, Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 2));
        var volume = new DensityVolume(16, 64, 16, 0, 0, 0, 1, 1, 1);
        var sampler = new Constant(64).bind(SamplerContext.EMPTY_UNCACHED);
        var aquifer = config.create(f -> sampler, new XoroshiroRandomSource(31L).forkPositional(), volume,
                (x, y, z) -> y == 30 ? lava : water);
        check(aquifer.computeSubstance(0, 30, 0, -1) == Blocks.LAVA.defaultBlockState(), "flowing lava");
        Arrays.fill((Aquifer.FluidStatus[]) field(aquifer.getClass(), "aquiferCache").get(aquifer), water);
        int scheduled = 0;
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            check(aquifer.computeSubstance(x, 31, z, -1) == water.fluidType(), "water changed");
            if (aquifer.shouldScheduleFluidUpdate()) scheduled++;
        }
        check(scheduled > 0 && scheduled < 256, "custom lava boundary ignored distance " + scheduled);
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var picker = (Aquifer.FluidPicker) method(NoiseBasedChunkGenerator.class, "createFluidPicker").invoke(null, settings);
        var standard = config.create(f -> sampler, new XoroshiroRandomSource(31L).forkPositional(), volume, picker);
        var ocean = picker.computeFluid(0, 31, 0);
        Arrays.fill((Aquifer.FluidStatus[]) field(standard.getClass(), "aquiferCache").get(standard), ocean);
        check(standard.computeSubstance(0, 31, 0, -1) == ocean.fluidType() && !standard.shouldScheduleFluidUpdate(), "ocean fluid");
        Object cube = field(standard.getClass(), "activeCube").get(standard);
        check(field(cube.getClass(), "uniformStatus").get(cube) == ocean, "uniform ocean fast path disabled");
        check((double) method(aquifer.getClass(), "calculatePressure").invoke(aquifer, 1, 30, 2, water, lava) == 2.0, "flowing pressure");
    }

    private static void reloadTags() throws Exception {
        TagKey<Block> tag = TagKey.create(Registries.BLOCK, Identifier.withDefaultNamespace("audit"));
        // Register one persistent Named instance so reload actually rebinds the
        // list between size() and stream(), instead of replacing the whole tag.
        var named = method(MappedRegistry.class, "getOrCreateTagForRegistration").invoke(BuiltInRegistries.BLOCK, tag);
        var test = new TagMatchTest(tag);
        var stone = Blocks.STONE.defaultBlockState();
        List<Holder<Block>> small = List.of(Blocks.STONE.builtInRegistryHolder());
        List<Holder<Block>> large = List.of(Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.SAND, Blocks.GRAVEL, Blocks.CLAY,
                Blocks.COBBLESTONE, Blocks.SNOW, Blocks.ICE, Blocks.OAK_LOG, Blocks.BEDROCK).stream()
                .<Holder<Block>>map(Block::builtInRegistryHolder).toList();
        Consumer<List<Holder<Block>>> reload = values -> {
            BuiltInRegistries.BLOCK.prepareTagReload(new TagLoader.LoadResult<>(Registries.BLOCK, Map.of(tag, values))).apply();
            FlatBlockStateIndex.bumpTagEpoch();
            check(BuiltInRegistries.BLOCK.get(tag).orElseThrow() == named, "tag not rebound in place");
        };
        reload.accept(small);
        check(test.test(stone, BlockPos.ZERO, null), "initial small tag");
        Field cached = field(TagMatchTest.class, "cachedTag");
        Field blocks = field(cached.get(test).getClass(), "blocks");
        var stop = new AtomicBoolean();
        var ready = new CountDownLatch(4);
        var reads = new LongAdder();
        try (var pool = Executors.newFixedThreadPool(5)) {
            var readers = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) readers.add(pool.submit(() -> {
                ready.countDown();
                while (!stop.get()) {
                    for (int n = 0; n < 64; n++) {
                        test.test(stone, BlockPos.ZERO, null);
                        check(!test.test(Blocks.GLASS.defaultBlockState(), BlockPos.ZERO, null), "foreign tag member");
                        check(((Block[]) blocks.get(cached.get(test))).length <= 8, "oversized tag cached");
                    }
                    reads.increment();
                    FlatBlockStateIndex.bumpTagEpoch();
                }
                return null;
            }));
            try {
                pool.submit(() -> {
                    check(ready.await(5, TimeUnit.SECONDS), "missing readers");
                    for (int round = 0; round < 100; round++) reload.accept((round & 1) == 0 ? large : small);
                    return null;
                }).get(30, TimeUnit.SECONDS);
            } finally {
                stop.set(true);
            }
            for (var reader : readers) reader.get();
            check(reads.sum() > 0, "no concurrent tag reads");
        }
        reload.accept(large);
        check(!test.test(stone, BlockPos.ZERO, null) && test.test(Blocks.BEDROCK.defaultBlockState(), BlockPos.ZERO, null),
                "large tag fallback");
        check(((Block[]) blocks.get(cached.get(test))).length <= 8, "large tag cached");
        reload.accept(small);
        check(test.test(stone, BlockPos.ZERO, null) && !test.test(Blocks.BEDROCK.defaultBlockState(), BlockPos.ZERO, null),
                "stale tag after shrinking");
        Object snapshot = cached.get(test);
        check(field(snapshot.getClass(), "epoch").getInt(snapshot) == FlatBlockStateIndex.tagEpoch()
                && Arrays.equals((Block[]) blocks.get(snapshot), new Block[]{Blocks.STONE}), "epoch/content mismatch");
    }

    private static PalettedContainerFactory createPalettedContainerFactory(
            IdMap<Holder<Biome>> ids, Holder<Biome> defaultBiome) throws Exception {
        var ctor = PalettedContainerFactory.class.getDeclaredConstructors()[0];
        var blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        var biomeStrategy = Strategy.createForBiomes(ids);
        if (ctor.getParameterCount() == 7) {
            return (PalettedContainerFactory) ctor.newInstance(
                    blockStrategy, Blocks.AIR.defaultBlockState(), null, biomeStrategy, defaultBiome, null, null);
        }
        Object noiseBiomeStrategy = Strategy.class
                .getMethod("createForNoiseBiomes", IdMap.class)
                .invoke(null, ids);
        return (PalettedContainerFactory) ctor.newInstance(
                blockStrategy, Blocks.AIR.defaultBlockState(), null, defaultBiome,
                noiseBiomeStrategy, null, biomeStrategy, null, null);
    }

    private static ImposterProtoChunk createImposterProtoChunk(LevelChunk chunk, boolean allowWrites) throws Exception {
        try {
            return ImposterProtoChunk.class.getConstructor(LevelChunk.class, boolean.class).newInstance(chunk, allowWrites);
        } catch (NoSuchMethodException e) {
            return ImposterProtoChunk.class.getConstructor(LevelChunk.class).newInstance(chunk);
        }
    }

    private static RandomState createRandomState(
            HolderGetter<net.minecraft.world.level.levelgen.synth.NormalNoise> noises,
            long seed, NoiseGeneratorSettings settings) throws Exception {
        try {
            return (RandomState) RandomState.class
                    .getMethod("create", HolderGetter.class, long.class, NoiseGeneratorSettings.class)
                    .invoke(null, noises, seed, settings);
        } catch (NoSuchMethodException e) {
            return (RandomState) RandomState.class
                    .getMethod("createForTesting", HolderGetter.class, long.class, NoiseGeneratorSettings.class)
                    .invoke(null, noises, seed, settings);
        }
    }

    private static boolean isStructureStartValid(StructureStart start) throws Exception {
        if (start == null) return false;
        try {
            return (boolean) StructureStart.class.getMethod("isValid").invoke(start);
        } catch (NoSuchMethodException e) {
            return !start.getPieces().isEmpty();
        }
    }

    public static final class BiomeSourceBridge {
        private final Holder<Biome> biome;
        private final java.util.function.Function<Climate.Sampler, Object> onCreateResolver;

        public BiomeSourceBridge(Holder<Biome> biome, java.util.function.Function<Climate.Sampler, Object> onCreateResolver) {
            this.biome = biome;
            this.onCreateResolver = onCreateResolver;
        }

        public java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() {
            return java.util.stream.Stream.of(biome);
        }

        public Object createResolver(Climate.Sampler sampler) {
            return onCreateResolver.apply(sampler);
        }
    }

    private static BiomeSource createStubBiomeSource(
            Holder<Biome> biome, java.util.function.Function<Climate.Sampler, Object> onCreateResolver) throws Exception {
        Class<?> resolverType = BiomeSource.class.getMethod("createResolver", Climate.Sampler.class).getReturnType();
        var thisDesc = java.lang.constant.ClassDesc.of(
                "net.minecraft.world.level.levelgen.densityfunction", "VerifyChunkIoWorldgenAudit$DynBiomeSource");
        var superDesc = java.lang.constant.ClassDesc.ofDescriptor(BiomeSource.class.descriptorString());
        var bridgeDesc = java.lang.constant.ClassDesc.ofDescriptor(BiomeSourceBridge.class.descriptorString());
        var resolverDesc = java.lang.constant.ClassDesc.ofDescriptor(resolverType.descriptorString());
        var samplerDesc = java.lang.constant.ClassDesc.ofDescriptor(Climate.Sampler.class.descriptorString());
        var streamDesc = java.lang.constant.ClassDesc.ofDescriptor(java.util.stream.Stream.class.descriptorString());
        var codecDesc = java.lang.constant.ClassDesc.ofDescriptor(MapCodec.class.descriptorString());
        var uoeDesc = java.lang.constant.ClassDesc.ofDescriptor(UnsupportedOperationException.class.descriptorString());

        byte[] bytes = java.lang.classfile.ClassFile.of().build(thisDesc, cb -> {
            cb.withFlags(AccessFlag.PUBLIC, AccessFlag.FINAL);
            cb.withSuperclass(superDesc);
            cb.withField("bridge", bridgeDesc, java.lang.classfile.ClassFile.ACC_PRIVATE | java.lang.classfile.ClassFile.ACC_FINAL);
            cb.withMethodBody("<init>", java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, bridgeDesc),
                    java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                        cob.aload(0);
                        cob.invokespecial(superDesc, "<init>", java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void));
                        cob.aload(0);
                        cob.aload(1);
                        cob.putfield(thisDesc, "bridge", bridgeDesc);
                        cob.return_();
                    });
            cb.withMethodBody("codec", java.lang.constant.MethodTypeDesc.of(codecDesc),
                    java.lang.classfile.ClassFile.ACC_PROTECTED, cob -> {
                        cob.new_(uoeDesc);
                        cob.dup();
                        cob.invokespecial(uoeDesc, "<init>", java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void));
                        cob.athrow();
                    });
            cb.withMethodBody("collectPossibleBiomes", java.lang.constant.MethodTypeDesc.of(streamDesc),
                    java.lang.classfile.ClassFile.ACC_PROTECTED, cob -> {
                        cob.aload(0);
                        cob.getfield(thisDesc, "bridge", bridgeDesc);
                        cob.invokevirtual(bridgeDesc, "collectPossibleBiomes", java.lang.constant.MethodTypeDesc.of(streamDesc));
                        cob.areturn();
                    });
            cb.withMethodBody("createResolver", java.lang.constant.MethodTypeDesc.of(resolverDesc, samplerDesc),
                    java.lang.classfile.ClassFile.ACC_PUBLIC, cob -> {
                        cob.aload(0);
                        cob.getfield(thisDesc, "bridge", bridgeDesc);
                        cob.aload(1);
                        cob.invokevirtual(bridgeDesc, "createResolver",
                                java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_Object, samplerDesc));
                        cob.checkcast(resolverDesc);
                        cob.areturn();
                    });
        });
        Class<?> hidden = java.lang.invoke.MethodHandles.lookup()
                .defineHiddenClass(bytes, true, java.lang.invoke.MethodHandles.Lookup.ClassOption.NESTMATE)
                .lookupClass();
        return (BiomeSource) hidden.getDeclaredConstructor(BiomeSourceBridge.class)
                .newInstance(new BiomeSourceBridge(biome, onCreateResolver));
    }

    private static IOException deepIoException(int depth) {
        if (depth > 0) {
            return deepIoException(depth - 1);
        }
        return new IOException("step failed");
    }
}
