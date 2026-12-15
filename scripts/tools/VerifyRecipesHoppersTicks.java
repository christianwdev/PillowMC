import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CookingBookCategory;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeMap;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.SignalGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

/**
 * Differential parity verifier for Milestone 13:
 * - LevelTicks earliestTriggerTick + ticking/non-ticking chunks + clearArea + removeContainer + count
 * - LevelChunkTicks inline singleTick fast path -> multi-tick promotion -> drain -> pack/unpack -> removeIf
 * - Ingredient.testOptionalIngredient
 * - SignalGetter.hasNeighborSignal (6-side order & short-circuit)
 * - RecipeMap addRecipe / removeRecipe / SPIGOT-4638 reverse-order priority
 */
public final class VerifyRecipesHoppersTicks {

    private static final class Hasher {
        private final MessageDigest md;
        private final ByteBuffer buf = ByteBuffer.allocate(8);

        Hasher() throws Exception {
            this.md = MessageDigest.getInstance("SHA-256");
        }

        void addInt(int v) {
            this.buf.clear();
            this.buf.putInt(v);
            this.md.update(this.buf.array(), 0, 4);
        }

        void addLong(long v) {
            this.buf.clear();
            this.buf.putLong(v);
            this.md.update(this.buf.array(), 0, 8);
        }

        void addBool(boolean b) {
            this.md.update((byte) (b ? 1 : 0));
        }

        void addString(String s) {
            byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.addInt(b.length);
            this.md.update(b);
        }

        String hex() {
            return HexFormat.of().formatHex(this.md.digest());
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        DataComponentMap defaultComps = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        BuiltInRegistries.ITEM.listElements().forEach(r -> {
            if (!r.areComponentsBound()) {
                r.bindComponents(defaultComps);
            }
        });

        Hasher h = new Hasher();
        verifyLevelChunkTicks(h);
        verifyLevelTicks(h);
        verifyIngredients(h);
        verifySignalGetter(h);
        verifyRecipeMap(h);

        System.out.println("RECIPES_HOPPERS_TICKS_OK " + h.hex());
    }

    private static void verifyLevelChunkTicks(Hasher h) {
        LevelChunkTicks<Block> ct = new LevelChunkTicks<>();
        BlockPos p1 = new BlockPos(1, 64, 2);
        BlockPos p2 = new BlockPos(3, 64, 4);
        BlockPos p3 = new BlockPos(1, 64, 2); // same pos as p1, different block

        // 1. Single-tick inline path: schedule, duplicate reject, hasScheduledTick, peek, pack, poll
        ct.schedule(new ScheduledTick<>(Blocks.STONE, p1, 10L, TickPriority.NORMAL, 1L));
        ct.schedule(new ScheduledTick<>(Blocks.STONE, p1, 20L, TickPriority.HIGH, 2L)); // duplicate pos+type ignored!
        h.addInt(ct.count());
        h.addBool(ct.hasScheduledTick(p1, Blocks.STONE));
        h.addBool(ct.hasScheduledTick(p1, Blocks.DIRT));
        h.addBool(ct.hasScheduledTick(p2, Blocks.STONE));
        h.addLong(ct.peek().triggerTick());
        List<SavedTick<Block>> packed1 = ct.pack(5L);
        h.addInt(packed1.size());
        h.addInt(packed1.get(0).delay());
        ScheduledTick<Block> polled1 = ct.poll();
        h.addLong(polled1.triggerTick());
        h.addInt(ct.count());
        h.addBool(ct.peek() == null);
        h.addBool(ct.hasScheduledTick(p1, Blocks.STONE));

        // 2. Single-tick removeIf
        ct.schedule(new ScheduledTick<>(Blocks.SAND, p1, 15L, TickPriority.NORMAL, 3L));
        ct.removeIf(t -> t.type() == Blocks.SAND);
        h.addInt(ct.count());
        h.addBool(ct.peek() == null);

        // 3. Promotion from singleTick -> multi-tick queue + same-pos different-type + pack/unpack round-trip
        ct.schedule(new ScheduledTick<>(Blocks.STONE, p1, 30L, TickPriority.NORMAL, 10L));
        ct.schedule(new ScheduledTick<>(Blocks.DIRT, p3, 25L, TickPriority.HIGH, 11L));
        ct.schedule(new ScheduledTick<>(Blocks.GRAVEL, p2, 25L, TickPriority.NORMAL, 12L));
        ct.schedule(new ScheduledTick<>(Blocks.DIRT, p3, 5L, TickPriority.EXTREMELY_HIGH, 13L)); // duplicate ignored!
        h.addInt(ct.count());
        h.addBool(ct.hasScheduledTick(p1, Blocks.STONE));
        h.addBool(ct.hasScheduledTick(p1, Blocks.DIRT));
        h.addBool(ct.hasScheduledTick(p2, Blocks.GRAVEL));

        List<SavedTick<Block>> packedMulti = ct.pack(20L);
        h.addInt(packedMulti.size());
        for (SavedTick<Block> st : packedMulti) {
            h.addLong(st.pos().asLong());
            h.addInt(st.delay());
            h.addInt(st.priority().getValue());
        }

        // Unpack into a fresh container and drain in order
        LevelChunkTicks<Block> ct2 = new LevelChunkTicks<>(packedMulti);
        h.addInt(ct2.count());
        h.addBool(ct2.hasScheduledTick(p1, Blocks.DIRT));
        ct2.unpack(20L);
        while (ct2.peek() != null) {
            ScheduledTick<Block> t = ct2.poll();
            h.addLong(t.pos().asLong());
            h.addLong(t.triggerTick());
            h.addInt(t.priority().getValue());
        }
        h.addInt(ct2.count());
    }

    private static void verifyLevelTicks(Hasher h) {
        // Chunk (0,0) ticks always; chunk (1,0) starts non-ticking and turns ticking at tick 12!
        boolean[] chunk1Active = new boolean[]{false};
        LevelTicks<Block> lt = new LevelTicks<>(chunkKey -> chunkKey == ChunkPos.pack(0, 0) || (chunkKey == ChunkPos.pack(1, 0) && chunk1Active[0]));
        LevelChunkTicks<Block> c0 = new LevelChunkTicks<>();
        LevelChunkTicks<Block> c1 = new LevelChunkTicks<>();
        lt.addContainer(new ChunkPos(0, 0), c0);
        lt.addContainer(new ChunkPos(1, 0), c1);

        // Schedule future ticks (none due at ticks 0..4, tests earliestTriggerTick skip!)
        lt.schedule(new ScheduledTick<>(Blocks.STONE, new BlockPos(2, 64, 2), 5L, TickPriority.NORMAL, 1L));
        lt.schedule(new ScheduledTick<>(Blocks.DIRT, new BlockPos(18, 64, 2), 6L, TickPriority.NORMAL, 2L)); // in inactive chunk (1,0)
        lt.schedule(new ScheduledTick<>(Blocks.SAND, new BlockPos(3, 64, 3), 10L, TickPriority.HIGH, 3L));
        lt.schedule(new ScheduledTick<>(Blocks.GRAVEL, new BlockPos(4, 64, 4), 10L, TickPriority.NORMAL, 4L));
        lt.schedule(new ScheduledTick<>(Blocks.GLASS, new BlockPos(5, 64, 5), 14L, TickPriority.NORMAL, 5L));

        h.addInt(lt.count());

        for (long t = 0L; t <= 16L; ++t) {
            if (t == 12L) {
                chunk1Active[0] = true; // chunk (1,0)'s overdue tick at t=6 MUST now fire at t=12!
            }
            if (t == 13L) {
                // Clear area containing (5,64,5) before it fires at t=14
                lt.clearArea(new BoundingBox(5, 64, 5, 5, 64, 5));
            }
            long cur = t;
            lt.tick(t, 65536, (pos, blk) -> {
                h.addLong(cur);
                h.addLong(pos.asLong());
                h.addInt(Block.getId(blk.defaultBlockState()));
                // Reschedule chain tick from inside tick callback
                if (blk == Blocks.STONE) {
                    lt.schedule(new ScheduledTick<>(Blocks.OAK_PLANKS, pos, cur + 3L, TickPriority.NORMAL, 100L));
                }
            });
            h.addInt(lt.count());
        }
        lt.removeContainer(new ChunkPos(0, 0));
        lt.removeContainer(new ChunkPos(1, 0));
        h.addInt(lt.count());
    }

    private static void verifyIngredients(Hasher h) {
        Ingredient ironIng = Ingredient.of(Items.IRON_INGOT);
        Optional<Ingredient> present = Optional.of(ironIng);
        Optional<Ingredient> empty = Optional.empty();
        ItemStack iron = new ItemStack(Items.IRON_INGOT);
        ItemStack gold = new ItemStack(Items.GOLD_INGOT);
        ItemStack air = ItemStack.EMPTY;

        h.addBool(Ingredient.testOptionalIngredient(present, iron));
        h.addBool(Ingredient.testOptionalIngredient(present, gold));
        h.addBool(Ingredient.testOptionalIngredient(present, air));
        h.addBool(Ingredient.testOptionalIngredient(empty, iron));
        h.addBool(Ingredient.testOptionalIngredient(empty, air));
    }

    private static void verifySignalGetter(Hasher h) {
        List<BlockPos> observed = new ArrayList<>();
        SignalGetter getter = (SignalGetter) java.lang.reflect.Proxy.newProxyInstance(
            SignalGetter.class.getClassLoader(),
            new Class<?>[]{SignalGetter.class},
            (proxy, method, args) -> {
                if (method.getName().equals("getSignal")) {
                    BlockPos p = (BlockPos) args[0];
                    Direction d = (Direction) args[1];
                    observed.add(p);
                    h.addInt(p.getX());
                    h.addInt(p.getY());
                    h.addInt(p.getZ());
                    h.addInt(d.ordinal());
                    // Trigger true on specific direction per probe to verify exact short-circuit order
                    return (p.getX() + p.getY() * 3 + p.getZ() * 7 + d.ordinal()) % 5 == 0 ? 15 : 0;
                }
                return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
            }
        );
        for (int i = -100; i < 100; ++i) {
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos(i * 13, (i & 31) - 10, -i * 17);
            h.addBool(getter.hasNeighborSignal(mp));
            mp.set(0, 0, 0);
        }
        // Verify all retained BlockPos instances remained immutable
        for (BlockPos p : observed) {
            h.addLong(p.asLong());
        }
    }

    private static void verifyRecipeMap(Hasher h) {
        // Construct a real RecipeManager backed by an empty registry lookup so we exercise RecipeManager.getRecipeFor directly on Stock and PillowMC
        net.minecraft.core.HolderLookup.RegistryLookup<Recipe<?>> emptyLookup = new net.minecraft.core.HolderLookup.RegistryLookup.Delegate<Recipe<?>>() {
            @Override public net.minecraft.core.HolderLookup.RegistryLookup<Recipe<?>> parent() { return null; }
            @Override public java.util.stream.Stream<net.minecraft.core.Holder.Reference<Recipe<?>>> listElements() { return java.util.stream.Stream.empty(); }
        };
        net.minecraft.core.HolderLookup.Provider provider = new net.minecraft.core.HolderLookup.Provider() {
            @Override public java.util.stream.Stream<ResourceKey<? extends net.minecraft.core.Registry<?>>> listRegistryKeys() { return java.util.stream.Stream.of(Registries.RECIPE); }
            @SuppressWarnings("unchecked")
            @Override public <T> Optional<net.minecraft.core.HolderLookup.RegistryLookup<T>> lookup(ResourceKey<? extends net.minecraft.core.Registry<? extends T>> key) {
                return Registries.RECIPE.equals(key) ? Optional.of((net.minecraft.core.HolderLookup.RegistryLookup<T>) emptyLookup) : Optional.empty();
            }
        };
        RecipeManager mgr = new RecipeManager(provider);
        try {
            // 26.1.2 / 26.2: RecipeMap.EMPTY uses ImmutableMultimap; RecipeMap.create(Iterable) creates a mutable map
            mgr.recipes = (RecipeMap) RecipeMap.class.getMethod("create", Iterable.class).invoke(null, java.util.List.of());
        } catch (NoSuchMethodException ignored) {
            // 26.3+: RecipeManager already initializes a mutable RecipeMap
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        RecipeMap map = mgr.recipes;

        // L2: empty recipe type lookup (twice to verify no broken cache state)
        SingleRecipeInput rawIron = new SingleRecipeInput(new ItemStack(Items.RAW_IRON));
        SingleRecipeInput rawGold = new SingleRecipeInput(new ItemStack(Items.RAW_GOLD));
        SingleRecipeInput dirt = new SingleRecipeInput(new ItemStack(Items.DIRT));
        SingleRecipeInput cobble = new SingleRecipeInput(new ItemStack(Items.COBBLESTONE));
        h.addBool(mgr.getRecipeFor(RecipeType.BLASTING, rawIron, null).isPresent());
        h.addBool(mgr.getRecipeFor(RecipeType.BLASTING, rawIron, null).isPresent());

        ResourceKey<Recipe<?>> k1 = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "smelt_iron_1"));
        ResourceKey<Recipe<?>> k2 = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "smelt_iron_2"));
        ResourceKey<Recipe<?>> k3 = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "smelt_gold"));
        ResourceKey<Recipe<?>> kCustom = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("pillow", "smelt_custom_sub"));

        var common = new Recipe.CommonInfo(true);
        var book = new net.minecraft.world.item.crafting.AbstractCookingRecipe.CookingBookInfo(CookingBookCategory.MISC, "");
        RecipeHolder<SmeltingRecipe> r1 = new RecipeHolder<>(k1, new SmeltingRecipe(common, book, Ingredient.of(Items.RAW_IRON), new ItemStackTemplate(Items.IRON_INGOT), 0.7F, 200));
        RecipeHolder<SmeltingRecipe> r2 = new RecipeHolder<>(k2, new SmeltingRecipe(common, book, Ingredient.of(Items.RAW_IRON), new ItemStackTemplate(Items.DIAMOND), 1.0F, 100));
        RecipeHolder<SmeltingRecipe> r3 = new RecipeHolder<>(k3, new SmeltingRecipe(common, book, Ingredient.of(Items.RAW_GOLD), new ItemStackTemplate(Items.GOLD_INGOT), 1.0F, 200));
        // H1: custom SmeltingRecipe subclass that overrides matches() to also accept COBBLESTONE (not declared in input())
        RecipeHolder<SmeltingRecipe> rCustom = new RecipeHolder<>(kCustom, new SmeltingRecipe(common, book, Ingredient.of(Items.RAW_IRON), new ItemStackTemplate(Items.EMERALD), 0.5F, 50) {
            @Override
            public boolean matches(SingleRecipeInput input, net.minecraft.world.level.Level level) {
                return input.item().is(Items.COBBLESTONE) || super.matches(input, level);
            }
        });

        map.addRecipe(r1);
        map.addRecipe(r2);
        map.addRecipe(r3);

        // SPIGOT-4638: r2 wins for RAW_IRON
        Optional<RecipeHolder<SmeltingRecipe>> hit1 = mgr.getRecipeFor(RecipeType.SMELTING, rawIron, null);
        h.addBool(hit1.isPresent());
        h.addString(hit1.get().id().identifier().toString());
        h.addBool(mgr.getRecipeFor(RecipeType.SMELTING, dirt, null).isPresent());
        h.addBool(mgr.getRecipeFor(RecipeType.SMELTING, cobble, null).isPresent());

        // Add custom subclass AFTER r2 -> must win for BOTH RAW_IRON and COBBLESTONE!
        map.addRecipe(rCustom);
        Optional<RecipeHolder<SmeltingRecipe>> customIron = mgr.getRecipeFor(RecipeType.SMELTING, rawIron, null);
        Optional<RecipeHolder<SmeltingRecipe>> customCobble = mgr.getRecipeFor(RecipeType.SMELTING, cobble, null);
        h.addString(customIron.map(r -> r.id().identifier().toString()).orElse("none"));
        h.addString(customCobble.map(r -> r.id().identifier().toString()).orElse("none"));

        // Remove rCustom and r2 -> r1 must now win for RAW_IRON, COBBLESTONE misses
        h.addBool(map.removeRecipe(kCustom));
        h.addBool(map.removeRecipe(k2));
        h.addBool(map.removeRecipe(k2)); // second remove returns false
        h.addString(mgr.getRecipeFor(RecipeType.SMELTING, rawIron, null).map(r -> r.id().identifier().toString()).orElse("none"));
        h.addString(mgr.getRecipeFor(RecipeType.SMELTING, rawGold, null).map(r -> r.id().identifier().toString()).orElse("none"));
        h.addBool(mgr.getRecipeFor(RecipeType.SMELTING, cobble, null).isPresent());
        h.addBool(mgr.getRecipeFor(RecipeType.SMELTING, dirt, null).isPresent());
    }
}
