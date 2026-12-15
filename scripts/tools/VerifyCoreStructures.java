import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import com.mojang.serialization.Lifecycle;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Differential Stock-vs-Pillow parity verifier for M9 core data structures, RNG, DataComponents, Tags, States & Attributes. */
public final class VerifyCoreStructures {

    private static final MessageDigest SHA = initSha();

    private static MessageDigest initSha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void mixInt(int v) {
        SHA.update((byte) (v >>> 24));
        SHA.update((byte) (v >>> 16));
        SHA.update((byte) (v >>> 8));
        SHA.update((byte) v);
    }

    private static void mixLong(long v) {
        mixInt((int) (v >>> 32));
        mixInt((int) v);
    }

    private static void mixDouble(double v) {
        mixLong(Double.doubleToLongBits(v));
    }

    private static void mixBool(boolean v) {
        SHA.update((byte) (v ? 1 : 0));
    }

    private static void check(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        verifyLegacyRandom();
        verifyDataComponentsAndItems();
        verifyHoldersAndRegistries();
        verifyStatesAndFluids();
        verifyAttributes();
        verifyMathAndGeometry();

        String hex = HexFormat.of().formatHex(SHA.digest());
        System.out.println("CORE_STRUCTURES_OK " + hex);
    }

    private static void verifyLegacyRandom() {
        LegacyRandomSource rng = new LegacyRandomSource(0x5DEECE66DL);
        int[] bounds = {1, 2, 3, 4, 7, 16, 17, 100, 1024, Integer.MAX_VALUE};
        for (int i = 0; i < 2000; i++) {
            mixInt(rng.nextInt());
            mixInt(rng.nextInt(bounds[i % bounds.length]));
            mixLong(rng.nextLong());
            mixBool(rng.nextBoolean());
            mixInt(Float.floatToRawIntBits(rng.nextFloat()));
            mixDouble(rng.nextDouble());
            if ((i & 7) == 0) {
                mixDouble(rng.nextGaussian());
            }
            if (i == 500) {
                rng.setSeed(-987654321012345L);
            }
        }
        var forked = rng.fork();
        for (int i = 0; i < 100; i++) {
            mixLong(forked.nextLong());
        }
        var posFactory = rng.forkPositional();
        for (int x = -3; x <= 3; x++) {
            var rAt = posFactory.at(x * 17, x * 5, -x * 23);
            mixLong(rAt.nextLong());
            mixDouble(rAt.nextGaussian());
        }
        mixLong(posFactory.fromHashOf("pillow_rng_test").nextLong());

        // Verify WorldgenRandom (subclass overriding next(int)) produces identical sequence & count!
        WorldgenRandom wgr = new WorldgenRandom(new LegacyRandomSource(123456789L));
        wgr.setLargeFeatureSeed(987654321L, 12, -34);
        for (int i = 0; i < 500; i++) {
            mixInt(wgr.nextInt());
            mixInt(wgr.nextInt(13));
            mixLong(wgr.nextLong());
            mixDouble(wgr.nextDouble());
            mixInt(Float.floatToRawIntBits(wgr.nextFloat()));
            mixBool(wgr.nextBoolean());
        }
        mixInt(wgr.getCount());
    }

    private static void verifyDataComponentsAndItems() {
        // Test both small (<8) and large (>=8) DataComponentMap prototypes + PatchedDataComponentMap
        DataComponentMap smallProto = DataComponentMap.builder()
                .set(DataComponents.MAX_STACK_SIZE, 64)
                .set(DataComponents.REPAIR_COST, 0)
                .set(DataComponents.DAMAGE, 0)
                .build();
        DataComponentMap largeProto = DataComponentMap.builder()
                .set(DataComponents.MAX_STACK_SIZE, 1)
                .set(DataComponents.MAX_DAMAGE, 1561)
                .set(DataComponents.DAMAGE, 0)
                .set(DataComponents.REPAIR_COST, 0)
                .set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, false)
                .set(DataComponents.ITEM_NAME, Component.literal("Sword"))
                .set(DataComponents.CUSTOM_NAME, Component.literal("Base"))
                .set(DataComponents.RARITY, net.minecraft.world.item.Rarity.RARE)
                .set(DataComponents.INTANGIBLE_PROJECTILE, net.minecraft.util.Unit.INSTANCE)
                .build();

        for (DataComponentMap proto : new DataComponentMap[]{smallProto, largeProto}) {
            PatchedDataComponentMap a = new PatchedDataComponentMap(proto);
            PatchedDataComponentMap b = new PatchedDataComponentMap(proto);
            check(a.equals(b) && a.hashCode() == b.hashCode(), "fresh map equality & hash");
            mixInt(a.size());
            mixBool(a.has(DataComponents.MAX_STACK_SIZE));
            mixBool(a.has(DataComponents.DAMAGE));
            mixBool(a.has(DataComponents.CUSTOM_NAME));

            Integer origMax = a.get(DataComponents.MAX_STACK_SIZE);
            a.set(DataComponents.CUSTOM_NAME, Component.literal("Blade"));
            check(!a.equals(b), "mutated differs");
            mixInt(a.size());
            mixInt(a.asPatch().size());
            PatchedDataComponentMap cow = a.copy();
            check(a.equals(cow) && a.hashCode() == cow.hashCode(), "cow copy equals & hash");

            cow.set(DataComponents.REPAIR_COST, 9);
            check(!a.equals(cow), "cow isolated");
            check(Integer.valueOf(0).equals(a.get(DataComponents.REPAIR_COST)), "orig intact");

            // Revert a to prototype default
            a.set(DataComponents.CUSTOM_NAME, proto.get(DataComponents.CUSTOM_NAME));
            check(a.equals(b) && a.hashCode() == b.hashCode(), "reverted equals fresh");

            // Remove prototype component and restore
            a.remove(DataComponents.MAX_STACK_SIZE);
            check(!a.has(DataComponents.MAX_STACK_SIZE) && !a.equals(b), "removed prototype component");
            a.set(DataComponents.MAX_STACK_SIZE, origMax);
            check(a.equals(b) && a.hashCode() == b.hashCode(), "restored prototype matches");

            // H3: in-place MutableComponent mutation must keep hashCode & equals consistent!
            var mutName = Component.literal("Orig");
            a.set(DataComponents.CUSTOM_NAME, mutName);
            PatchedDataComponentMap mutCopy = a.copy();
            int hashBefore = a.hashCode();
            mutName.append("Plus");
            check(a.equals(mutCopy) && a.hashCode() == mutCopy.hashCode(), "mutable component hash/equals parity");
            mixBool(a.hashCode() != hashBefore);

            // M1: reusing DataComponentPatch.Builder after restorePatch must not corrupt restored map!
            DataComponentPatch.Builder pb = DataComponentPatch.builder().set(DataComponents.REPAIR_COST, 7);
            DataComponentPatch p1 = pb.build();
            a.restorePatch(p1);
            pb.set(DataComponents.REPAIR_COST, 99);
            check(Integer.valueOf(7).equals(a.get(DataComponents.REPAIR_COST)), "restorePatch defensive copy");

            // applyPatch / restorePatch / clearPatch
            DataComponentPatch patch = DataComponentPatch.builder()
                    .set(DataComponents.CUSTOM_NAME, Component.literal("Patched"))
                    .set(DataComponents.REPAIR_COST, 5)
                    .build();
            a.applyPatch(patch);
            check(a.hasNonDefault(DataComponents.CUSTOM_NAME), "applyPatch present");
            mixInt(a.size());
            mixInt(a.asPatch().size());
            a.clearPatch();
            check(a.equals(b) && a.hashCode() == b.hashCode(), "clearPatch matches empty");
            a.restorePatch(patch);
            check(a.hasNonDefault(DataComponents.REPAIR_COST), "restorePatch present");
            mixInt(a.get(DataComponents.REPAIR_COST));
        }
    }

    private static void verifyHoldersAndRegistries() throws Exception {
        TagKey<Block> nonInternedLogs = new TagKey<>(Registries.BLOCK, Identifier.withDefaultNamespace("logs"));
        List<Holder.Reference<Block>> sampleHolders = new ArrayList<>();
        int count = 0;
        for (Holder.Reference<Block> ref : BuiltInRegistries.BLOCK.listElements().toList()) {
            if (count < 200) {
                sampleHolders.add(ref);
            }
            count++;
        }
        // BuiltInRegistries.BLOCK is frozen with empty tag sets bound: is(TagKey) returns false cleanly
        check(!sampleHolders.get(0).is(BlockTags.LOGS), "Frozen BuiltInRegistries empty tags returns false");
        check(!sampleHolders.get(0).is(nonInternedLogs), "Frozen BuiltInRegistries non-interned tag returns false");

        // Fresh standalone Holder.Reference without bindTags() MUST throw IllegalStateException
        ResourceKey<Block> fakeKey = ResourceKey.create(Registries.BLOCK, Identifier.withDefaultNamespace("unbound_probe"));
        Holder.Reference<Block> unbound = Holder.Reference.createStandAlone(BuiltInRegistries.BLOCK, fakeKey);
        boolean threwUnbound = false;
        try {
            unbound.is(BlockTags.LOGS);
        } catch (IllegalStateException expected) {
            threwUnbound = true;
        }
        check(threwUnbound, "Unbound Holder.Reference.is(TagKey) must throw IllegalStateException");

        // Synthetic MappedRegistry with real bound tags (0, 1, 2, 5, 17, 64 tags per holder) + non-interned TagKey + concurrency
        ResourceKey<net.minecraft.core.Registry<String>> regKey = ResourceKey.createRegistryKey(Identifier.withDefaultNamespace("pillow_tag_test"));
        MappedRegistry<String> synth = new MappedRegistry<>(regKey, Lifecycle.stable(), false);
        int[] tagCounts = {0, 1, 2, 5, 17, 64};
        List<Holder.Reference<String>> synthRefs = new ArrayList<>();
        for (int i = 0; i < tagCounts.length; i++) {
            ResourceKey<String> k = ResourceKey.create(regKey, Identifier.withDefaultNamespace("entry_" + i));
            synthRefs.add(synth.register(k, "val_" + i, RegistrationInfo.BUILT_IN));
        }
        List<TagKey<String>> allSynthTags = new ArrayList<>();
        for (int t = 0; t < 70; t++) {
            allSynthTags.add(TagKey.create(regKey, Identifier.withDefaultNamespace("tag_" + t)));
        }
        Map<TagKey<String>, List<Holder<String>>> pending = new HashMap<>();
        for (int i = 0; i < tagCounts.length; i++) {
            for (int t = 0; t < tagCounts[i]; t++) {
                pending.computeIfAbsent(allSynthTags.get(t), unused -> new ArrayList<>()).add(synthRefs.get(i));
            }
        }
        synth.bindTags(pending);
        synth.freeze();
        boolean identityTags = false;
        try {
            java.lang.reflect.Field tf = Holder.Reference.class.getDeclaredField("tags");
            identityTags = it.unimi.dsi.fastutil.objects.ReferenceSet.class.isAssignableFrom(tf.getType());
        } catch (NoSuchFieldException ignored) {}
        for (int i = 0; i < tagCounts.length; i++) {
            Holder.Reference<String> r = synthRefs.get(i);
            check(r.tags().count() == tagCounts[i], "tags().count() mismatch for " + i);
            for (int t = 0; t < 70; t++) {
                boolean expected = t < tagCounts[i];
                check(r.is(allSynthTags.get(t)) == expected, "Holder.Reference.is(TagKey) mismatch i=" + i + " t=" + t);
                TagKey<String> nonInterned = new TagKey<>(regKey, Identifier.withDefaultNamespace("tag_" + t));
                check(r.is(nonInterned) == (!identityTags && expected), "non-interned TagKey mismatch i=" + i + " t=" + t);
                mixBool(expected);
            }
            check(synth.byId(i).equals("val_" + i), "frozen MappedRegistry.byId parity");
        }
        check(synth.byId(-1) == null && synth.byId(tagCounts.length) == null, "MappedRegistry.byId out of bounds");

        // Test HolderSet.Direct sizes 0, 1, 2, 4, 5, 16
        for (int sz : new int[]{0, 1, 2, 4, 5, 16}) {
            List<Holder<Block>> sub = new ArrayList<>(sz);
            for (int i = 0; i < sz; i++) {
                sub.add(sampleHolders.get(i));
            }
            HolderSet.Direct<Block> hs = HolderSet.direct(sub);
            for (int i = 0; i < 20; i++) {
                boolean c = hs.contains(sampleHolders.get(i));
                check(c == (i < sz), "HolderSet.Direct contains mismatch size=" + sz + " i=" + i);
                mixBool(c);
            }
            check(!hs.contains(Holder.direct(Blocks.DIAMOND_BLOCK)), "Direct non-member");
        }
        // Concurrent reads on MappedRegistry, Holder.Reference.is(TagKey) & HolderSet.Direct
        HolderSet.Direct<Block> sharedDirect = HolderSet.direct(new ArrayList<>(sampleHolders.subList(0, 16)));
        CountDownLatch latch = new CountDownLatch(4);
        AtomicReference<Throwable> err = new AtomicReference<>();
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            Thread.ofPlatform().start(() -> {
                try {
                    for (int i = 0; i < 5000; i++) {
                        int idx = (i + tid * 7) % 32;
                        Block b = BuiltInRegistries.BLOCK.byId(idx);
                        check(b != null && BuiltInRegistries.BLOCK.getValue(BuiltInRegistries.BLOCK.getResourceKey(b).orElseThrow()) == b, "registry lookup");
                        check(sharedDirect.contains(sampleHolders.get(idx)) == (idx < 16), "concurrent HolderSet.Direct");
                        int si = i % tagCounts.length;
                        int ti = (i + tid * 13) % 70;
                        check(synthRefs.get(si).is(allSynthTags.get(ti)) == (ti < tagCounts[si]), "concurrent TagLookup");
                    }
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await();
        if (err.get() != null) {
            throw new AssertionError("Concurrent registry/HolderSet/TagLookup failure", err.get());
        }
        mixInt(BuiltInRegistries.BLOCK.size());
        mixInt(BuiltInRegistries.ITEM.size());
    }

    private static java.lang.reflect.Method EMISSIVE_RENDERING_METHOD;
    private static boolean EMISSIVE_RENDERING_TWO_ARGS;

    private static boolean emissiveRenderingCompat(BlockState state) {
        try {
            if (EMISSIVE_RENDERING_METHOD == null) {
                try {
                    EMISSIVE_RENDERING_METHOD = state.getClass().getMethod("emissiveRendering");
                    EMISSIVE_RENDERING_TWO_ARGS = false;
                } catch (NoSuchMethodException e) {
                    EMISSIVE_RENDERING_METHOD = state.getClass().getMethod("emissiveRendering", net.minecraft.world.level.BlockGetter.class, BlockPos.class);
                    EMISSIVE_RENDERING_TWO_ARGS = true;
                }
            }
            return EMISSIVE_RENDERING_TWO_ARGS
                    ? (boolean) EMISSIVE_RENDERING_METHOD.invoke(state, EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                    : (boolean) EMISSIVE_RENDERING_METHOD.invoke(state);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void verifyStatesAndFluids() {
        int blockStatesChecked = 0;
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            mixBool(state.isPathfindable(PathComputationType.LAND));
            mixBool(state.isPathfindable(PathComputationType.AIR));
            mixBool(state.hasBlockEntity());
            mixBool(state.hasAnalogOutputSignal());
            mixBool(emissiveRenderingCompat(state));
            mixBool(state.isRedstoneConductor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
            // Exercise getValue / setValue / trySetValue round-trip on first property
            for (Property prop : state.getProperties()) {
                Comparable val = state.getValue(prop);
                mixInt(val.toString().hashCode());
                BlockState same = state.setValue(prop, val);
                check(same == state, "setValue same identity");
                BlockState cycled = state.cycle(prop);
                check(cycled.setValue(prop, val) == state, "cycle+restore identity");
                break;
            }
            blockStatesChecked++;
        }
        check(blockStatesChecked > 20000, "checked block states: " + blockStatesChecked);
        mixInt(blockStatesChecked);

        int fluidStatesChecked = 0;
        for (Fluid fluid : BuiltInRegistries.FLUID) {
            for (FluidState fs : fluid.getStateDefinition().getPossibleStates()) {
                mixBool(fs.isEmpty());
                mixBool(fs.isSource());
                mixBool(fs.isSourceOfType(fluid));
                mixBool(fs.isFull());
                mixInt(fs.getAmount());
                mixInt(Float.floatToRawIntBits(fs.getOwnHeight()));
                mixBool(fs.isRandomlyTicking());
                fluidStatesChecked++;
            }
        }
        check(fluidStatesChecked > 20, "checked fluid states: " + fluidStatesChecked);
        mixInt(fluidStatesChecked);
    }

    private static void verifyAttributes() {
        AttributeSupplier supplier = AttributeSupplier.builder()
                .add(Attributes.MAX_HEALTH, 20.0D)
                .add(Attributes.MOVEMENT_SPEED, 0.25D)
                .add(Attributes.ARMOR, 2.0D)
                .add(Attributes.ATTACK_DAMAGE, 3.0D)
                .build();

        AttributeMap map = new AttributeMap(supplier);
        // Unmodified fast paths + live mutable dirty sets (M5)
        var syncView = map.getAttributesToSync();
        var updateView = map.getAttributesToUpdate();
        check(syncView.isEmpty() && updateView.isEmpty(), "empty dirty views");
        check(map.getValue(Attributes.MAX_HEALTH) == 20.0D, "default health");
        check(map.getBaseValue(Attributes.MOVEMENT_SPEED) == 0.25D, "default speed");
        check(map.hasAttribute(Attributes.ARMOR), "has armor");
        check(map.pack().isEmpty(), "empty pack");
        check(map.getSyncableAttributes().isEmpty(), "empty syncable");
        map.getSyncableAttributes().add(null); // must be mutable like vanilla
        map.pack().clear();
        syncView.clear();
        updateView.clear();

        AttributeInstance speed = map.getInstance(Attributes.MOVEMENT_SPEED);
        check(speed != null && speed.getValue() == 0.25D, "initial speed instance");
        Identifier m1 = Identifier.withDefaultNamespace("test_add");
        Identifier m2 = Identifier.withDefaultNamespace("test_base");
        Identifier m3 = Identifier.withDefaultNamespace("test_total");
        speed.addTransientModifier(new AttributeModifier(m1, 0.1D, AttributeModifier.Operation.ADD_VALUE));
        speed.addPermanentModifier(new AttributeModifier(m2, 0.2D, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
        speed.addTransientModifier(new AttributeModifier(m3, 0.5D, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
        mixDouble(speed.getValue());
        check(syncView.contains(speed), "live sync view updated");
        check(updateView.contains(speed), "live update view updated");

        // Update transient modifier changing operation
        speed.addOrUpdateTransientModifier(new AttributeModifier(m1, 0.25D, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
        mixDouble(speed.getValue());
        check(speed.removeModifier(m3), "remove m3");
        mixDouble(speed.getValue());

        // Copy & pack/apply round-trip
        AttributeMap copy = new AttributeMap(supplier);
        copy.assignAllValues(map);
        check(Double.compare(copy.getValue(Attributes.MOVEMENT_SPEED), map.getValue(Attributes.MOVEMENT_SPEED)) == 0, "assignAllValues parity");
        AttributeMap loaded = new AttributeMap(supplier);
        loaded.apply(map.pack());
        mixDouble(loaded.getValue(Attributes.MOVEMENT_SPEED));
        check(copy.resetBaseValue(Attributes.MOVEMENT_SPEED), "resetBaseValue");
        mixDouble(copy.getValue(Attributes.MOVEMENT_SPEED));
    }

    private static void verifyMathAndGeometry() {
        int[] testInts = {
            Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -100, -1, 0, 1, 2, 3, 4, 5, 7, 8, 9,
            15, 16, 17, 63, 64, 65, 255, 256, 257, 65535, 65536, 65537,
            0x3FFFFFFF, 0x40000000, 0x40000001, Integer.MAX_VALUE
        };
        for (int v : testInts) {
            mixInt(Mth.ceillog2(v));
            mixInt(Mth.log2(v));
        }

        int[][] coords = {{0, 0, 0}, {-30000000, -2048, 30000000}, {123456, 319, -654321}, {-1, -64, -1}};
        for (int[] c : coords) {
            BlockPos p = new BlockPos(c[0], c[1], c[2]);
            long packed = p.asLong();
            mixLong(packed);
            check(BlockPos.of(packed).equals(p), "BlockPos pack roundtrip");
            for (Direction d : Direction.values()) {
                BlockPos r = switch (d) {
                    case UP -> p.above();
                    case DOWN -> p.below();
                    case NORTH -> p.north();
                    case SOUTH -> p.south();
                    case WEST -> p.west();
                    case EAST -> p.east();
                };
                check(r.equals(p.relative(d)), "direct cardinal offset parity: " + d);
                mixLong(r.asLong());
            }
        }

        // H2: MutableBlockPos.above(0) etc. must return immutable copy!
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(1, 2, 3);
        BlockPos[] zeroSnapshots = {
            cursor.above(0), cursor.below(0), cursor.north(0),
            cursor.south(0), cursor.west(0), cursor.east(0)
        };
        cursor.set(8, 9, 10);
        for (BlockPos snap : zeroSnapshots) {
            check(snap.getX() == 1 && snap.getY() == 2 && snap.getZ() == 3, "MutableBlockPos zero-step immutability");
        }

        // L1: AABB(BlockPos) & encapsulatingFullBlocks at Integer.MAX_VALUE must normalize bounds identically to vanilla!
        AABB overflowPos = new AABB(new BlockPos(Integer.MAX_VALUE, 0, Integer.MAX_VALUE));
        AABB overflowEncap = AABB.encapsulatingFullBlocks(new BlockPos(Integer.MAX_VALUE, 0, 0), new BlockPos(Integer.MAX_VALUE, 1, 0));
        check(overflowPos.minX <= overflowPos.maxX && overflowEncap.minX <= overflowEncap.maxX, "AABB overflow normalization");
        mixDouble(overflowPos.minX); mixDouble(overflowPos.maxX);
        mixDouble(overflowEncap.minX); mixDouble(overflowEncap.maxX);

        AABB box = new AABB(1.5D, -2.0D, 3.25D, 4.5D, 1.0D, 6.25D);
        AABB moved = box.move(-10.0D, 5.5D, 2.0D);
        AABB exp = moved.expandTowards(-1.2D, 3.4D, -0.5D);
        AABB infPos = exp.inflate(0.5D, 1.0D, 0.25D);
        AABB infNeg = infPos.inflate(-50.0D, 0.1D, -0.1D); // tests negative inversion normalization!
        AABB unit = AABB.unitCubeFromLowerCorner(new Vec3(-3.0D, 64.0D, 12.0D));
        AABB merged = infNeg.minmax(unit);
        for (AABB b : new AABB[]{moved, exp, infPos, infNeg, unit, merged}) {
            check(b.minX <= b.maxX && b.minY <= b.maxY && b.minZ <= b.maxZ, "AABB invariant");
            mixDouble(b.minX); mixDouble(b.minY); mixDouble(b.minZ);
            mixDouble(b.maxX); mixDouble(b.maxY); mixDouble(b.maxZ);
        }
    }
}
