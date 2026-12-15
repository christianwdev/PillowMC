package net.minecraft.world.level.block.entity;

import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.AABB;
import org.bukkit.event.inventory.HopperInventorySearchEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.spigotmc.TickLimiter;

/**
 * A consecutive run of hoppers sharing one cooldown. A private pair of stacks
 * can also share a transfer counter until either stack is read. Only a merge
 * with no observable intermediate callbacks can bypass the ordinary ticker.
 * Everything else resumes in list order at the first miss.
 */
public final class HopperBatch {
    // Group only long, local runs. Spigot checks its block entity budget every ten tickers.
    private static final int STRIDE = 10;
    private static final int MAX_SPAN = 128;
    private static final int CHUNKS_PER_AXIS = 1 + MAX_SPAN / 16;
    private static final int MIN = 40;
    private static final int MAX = 2000;
    private final HopperBlockEntity[] hoppers;
    private final boolean idle;
    private final BarrelBlockEntity[] barrels;
    private final int[] intakes;
    private final LevelChunk[] owners;
    private final LevelChunk[] chunks;
    private final int[] firstInChunk;
    private final ItemStack[] sources;
    private final ItemStack[] destinations;
    private DataComponentMap previousComponents;
    private int stackLimit;
    private int sharedLimit;
    private int moved;
    private int chunkCount;
    private int minX, minY, minZ, maxX, maxY, maxZ;
    private AABB intakeBounds;
    int cooldown;
    long lastTick;

    private HopperBatch(int size, boolean idle) {
        this.idle = idle;
        this.hoppers = new HopperBlockEntity[size];
        this.barrels = new BarrelBlockEntity[idle ? 0 : size];
        this.intakes = new int[size];
        this.owners = new LevelChunk[size];
        this.sources = new ItemStack[idle ? 0 : size];
        this.destinations = new ItemStack[idle ? 0 : size];
        this.chunks = new LevelChunk[Math.min(size, CHUNKS_PER_AXIS * CHUNKS_PER_AXIS)];
        this.firstInChunk = new int[chunks.length];
    }

    // Container#getContents exposes a mutable list, so watching setItem alone
    // would miss replacements through a list view, iterator or clear().
    static final class Slots extends NonNullList<ItemStack> {
        private HopperBatch batch;
        // Only a newly decoded or internally split stack can be private. A caller
        // may retain the exact object returned by get() or passed to set().
        private boolean owned;
        private int barrelIndex = -1;

        private static ItemStack[] filledEmpty(int size) {
            ItemStack[] arr = new ItemStack[size];
            Arrays.fill(arr, ItemStack.EMPTY);
            return arr;
        }

        Slots(int size) {
            super(filledEmpty(size), ItemStack.EMPTY);
        }

        void loaded(ValueInput input) {
            owned = input.getClass() == TagValueInput.class
                    && peek() != ItemStack.EMPTY;
        }

        @Override
        public void clear() {
            if (batch != null) batch.release();
            owned = false;
            super.clear();
        }

        @Override
        public ItemStack get(int index) {
            if (index == 0) {
                if (batch != null && batch.sharedLimit > 0) batch.release();
                owned = false;
            }
            return super.get(index);
        }

        static NonNullList<ItemStack> forSave(NonNullList<ItemStack> items) {
            if (!(items instanceof Slots slots)) return items;
            // Saving must neither expose a private stack nor change any live
            // inventory. An initially empty barrel takes its type from its source.
            int moved = slots.batch == null ? 0 : slots.batch.moved;
            if (!slots.owned && moved == 0) return items;
            ItemStack first = slots.peek();
            int count = first.getCount() + (slots.barrelIndex < 0 ? -moved : moved);
            if (first == ItemStack.EMPTY && moved > 0) first = slots.batch.sources[slots.barrelIndex];
            NonNullList<ItemStack> snapshot = NonNullList.withSize(items.size(), ItemStack.EMPTY);
            snapshot.set(0, first.copyWithCount(count));
            for (int i = 1; i < items.size(); i++) snapshot.set(i, items.get(i));
            return snapshot;
        }

        private ItemStack peek() {
            return super.get(0);
        }

        private void insertFirst(ItemStack stack) {
            super.set(0, stack);
            owned = true;
        }

        @Override
        public ItemStack set(int index, ItemStack stack) {
            if (batch != null && (batch.idle || index == 0)) batch.release();
            if (index == 0) owned = false;
            return super.set(index, stack);
        }

        static void detach(NonNullList<ItemStack> list) {
            if (list instanceof Slots slots && slots.batch != null) slots.batch.release();
        }

        // PillowMC: direct snapshot copy for plain container items (avoids Codec/NBT round-trip while preserving HopperBatch isolation)
        static boolean copyFastForSnapshot(NonNullList<ItemStack> src, NonNullList<ItemStack> dst) {
            int size = src.size();
            if (size != dst.size()) {
                return false;
            }
            int start = 0;
            if (src instanceof Slots slots) {
                int moved = slots.batch == null ? 0 : slots.batch.moved;
                ItemStack first = slots.peek();
                int count = (first == ItemStack.EMPTY ? 0 : first.getCount()) + (slots.barrelIndex < 0 ? -moved : moved);
                if (first == ItemStack.EMPTY && moved > 0) {
                    first = slots.batch.sources[slots.barrelIndex];
                }
                if (count > 0) {
                    ItemStack copy0 = first.pillowCopyPlainForSnapshotWithCount(count);
                    if (copy0 == null) {
                        return false;
                    }
                    dst.set(0, copy0);
                } else if (count < 0) {
                    return false;
                }
                start = 1;
            }
            for (int i = start; i < size; i++) {
                ItemStack stack = src.get(i);
                if (stack == ItemStack.EMPTY) {
                    continue;
                }
                ItemStack copy = stack.pillowCopyPlainForSnapshot();
                if (copy == null) {
                    return false;
                }
                if (copy != ItemStack.EMPTY) {
                    dst.set(i, copy);
                }
            }
            return true;
        }
    }

    private static final java.lang.invoke.@Nullable MethodHandle LEVEL_IS_DEBUG = resolveIsDebug();

    private static java.lang.invoke.@Nullable MethodHandle resolveIsDebug() {
        try {
            return java.lang.invoke.MethodHandles.lookup().findVirtual(
                    Level.class, "isDebug", java.lang.invoke.MethodType.methodType(boolean.class));
        } catch (ReflectiveOperationException e) {
            return null; // Removed in Minecraft 26.4+
        }
    }

    private static boolean isDebugLevel(ServerLevel level) {
        java.lang.invoke.MethodHandle mh = LEVEL_IS_DEBUG;
        if (mh == null) return false;
        try {
            return (boolean) mh.invokeExact((Level) level);
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean enabled(ServerLevel level) {
        return level.spigotConfig.hopperAmount == 1 && level.spigotConfig.hopperTransfer > 1
                && !level.captureBlockStates && !level.captureTreeGeneration && level.capturedTileEntities.isEmpty()
                && !isDebugLevel(level) && InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length == 0
                && HopperInventorySearchEvent.getHandlerList().getRegisteredListeners().length == 0;
    }

    private static boolean candidate(HopperBlockEntity hopper, int cooldown) {
        return hopper != null && hopper.batch == null && hopper.cooldownTime == cooldown
                && hopper.getBlockState() == Blocks.HOPPER.defaultBlockState() && !hopper.isRemoved();
    }

    /**
     * Returns the number of tickers processed. Zero hands this ticker to Spigot.
     * A negative result leaves the entire run to Spigot and hints how many
     * tickers to pass before trying to form another group.
     */
    public static int tick(Level world, List<TickingBlockEntity> tickers, int start, int remaining, TickLimiter limiter) {
        HopperBlockEntity first = LevelChunk.pillowHopper(tickers.get(start));
        if (first == null || !(world instanceof ServerLevel level)) return 0;
        if (level.getCraftServer().getPluginManager().useTimings()) return 0;
        HopperBatch batch = first.batch;
        int available = Math.min(remaining, tickers.size() - start);
        if (batch == null) {
            if (available < MIN || first.cooldownTime == 1 || !candidate(first, first.cooldownTime)
                    || !enabled(level)) return 0;
            if (!(first.getItems() instanceof Slots slots)) return 0;
            boolean idle = first.cooldownTime == 0 && slots.peek() == ItemStack.EMPTY && plainEmpty(first);
            if (!idle && first.cooldownTime <= 0 && !slots.owned) return 0;
            if (idle && level.spigotConfig.hopperCheck > 1) return 0;
            int count = 1;
            int limit = Math.min(MAX, available);
            while (count < limit && candidate(LevelChunk.pillowHopper(tickers.get(start + count)), first.cooldownTime)) {
                count++;
            }
            if (count < MIN) return -count;
            batch = new HopperBatch(count - count % STRIDE, idle);
            if (!batch.bind(level, tickers, start, first)) return -count;
        }
        int size = batch.hoppers.length;
        if (batch.hoppers[0] != first || size > available || batch.hoppers[size - 1] != LevelChunk.pillowHopper(tickers.get(start + size - 1))
                || !batch.ticking(level)) {
            batch.release();
            return -size;
        }

        // One clock update, with no per-member work or callbacks. The enclosing
        // loop checks the tile budget before this run and again at its end.
        if (batch.cooldown > 1) {
            batch.cooldown--;
            batch.lastTick = level.getGameTime();
            return size;
        }
        boolean transfer = !batch.idle;
        if ((batch.sharedLimit > 0 && batch.moved == batch.sharedLimit) || !enabled(level) || !batch.clearSurroundings(level)) {
            batch.release();
            return -size;
        }

        int next = transfer ? level.spigotConfig.hopperTransfer : 0;
        long now = level.getGameTime();
        int processed = batch.sharedLimit > 0 ? batch.validatePairs(limiter) : batch.tickIndividual(limiter);
        if (transfer) batch.markChanged(processed);
        if (processed != size) {
            batch.release(processed, next, now);
        } else {
            if (batch.sharedLimit > 0) batch.moved++;
            batch.cooldown = next;
            batch.lastTick = now;
        }
        return processed;
    }

    // The three independent reads are intentional. There are no callbacks in
    // this loop and every successful pair shares the same one-item increment.
    private int validatePairs(TickLimiter limiter) {
        for (int i = 0; i < hoppers.length; i += STRIDE) {
            if (i > 0 && !limiter.shouldContinue()) return i;
            for (int j = i; j < i + STRIDE; j++) {
                if ((hoppers[j].getLootTable() != null) | (barrels[j].getLootTable() != null) | !clearIntake(j)) return j;
            }
        }
        return hoppers.length;
    }

    private int tickIndividual(TickLimiter limiter) {
        for (int i = 0; i < hoppers.length; i += STRIDE) {
            if (i > 0 && !limiter.shouldContinue()) return i;
            for (int j = i; j < i + STRIDE; j++) {
                if (hoppers[j].getLootTable() != null || !clearIntake(j) || (!idle && !merge(j))) return j;
            }
        }
        return hoppers.length;
    }

    private static boolean plainEmpty(HopperBlockEntity hopper) {
        // A zero-count mutable stack can be grown through a retained reference.
        // Only canonical EMPTY slots are guaranteed to stay empty until replaced.
        if (hopper.getLootTable() != null) return false;
        for (int i = 0; i < hopper.getContainerSize(); i++) {
            if (hopper.getItems().get(i) != ItemStack.EMPTY) return false;
        }
        return true;
    }

    private boolean bind(ServerLevel level, List<TickingBlockEntity> tickers, int start, HopperBlockEntity first) {
        this.cooldown = first.cooldownTime;
        this.lastTick = first.tickedGameTime;
        BlockPos origin = first.getBlockPos();
        minX = maxX = origin.getX();
        minY = maxY = origin.getY();
        minZ = maxZ = origin.getZ();
        sharedLimit = idle ? 0 : Integer.MAX_VALUE;
        for (int i = 0; i < hoppers.length; i++) {
            HopperBlockEntity hopper = LevelChunk.pillowHopper(tickers.get(start + i));
            BlockPos pos = hopper.getBlockPos();
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
            if (maxX - minX > MAX_SPAN || maxZ - minZ > MAX_SPAN || maxY - minY > 64) return false;
            LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null || hopper.getLevel() != level || hopper.tickedGameTime != lastTick
                    || chunk.getBlockEntities().get(pos) != hopper || chunk.getBlockState(pos) != hopper.getBlockState()
                    || !chunk.getBlockState(pos.above()).isAir()
                    || !(hopper.getItems() instanceof Slots source) || source.batch != null) return false;
            if (idle) {
                if (!plainEmpty(hopper)) return false;
            } else {
                if (!(chunk.getBlockEntities().get(pos.below()) instanceof BarrelBlockEntity barrel)
                        || barrel.getClass() != BarrelBlockEntity.class || barrel.isRemoved() || barrel.getLevel() != level
                        || !chunk.getBlockState(pos.below()).is(Blocks.BARREL)
                        || !(barrel.getItems() instanceof Slots destination) || destination.batch != null) return false;
                sources[i] = source.peek();
                destinations[i] = destination.peek();
                if (sharedLimit > 0) sharedLimit = Math.min(sharedLimit, privateLimit(source, destination, barrel));
                if (cooldown <= 0 && sharedLimit == 0) return false;
                barrels[i] = barrel;
            }
            hoppers[i] = hopper;
            // Chunk-relative Y followed by local Z and X. The high bits select the section.
            intakes[i] = ((pos.getY() + 1 - (level.getMinSectionY() << 4)) << 8) | ((pos.getZ() & 15) << 4) | (pos.getX() & 15);
            owners[i] = chunk;
            int c = 0;
            while (c < chunkCount && chunks[c] != chunk) c++;
            if (c == chunkCount) {
                firstInChunk[c] = i;
                chunks[chunkCount++] = chunk;
            }
        }
        intakeBounds = new AABB(minX, minY, minZ, maxX + 1, maxY + 2, maxZ + 1);
        for (int i = 0; i < hoppers.length; i++) {
            hoppers[i].batch = this;
            ((Slots) hoppers[i].getItems()).batch = this;
            if (!idle) {
                Slots destination = (Slots) barrels[i].getItems();
                destination.batch = this;
                destination.barrelIndex = i;
            }
        }
        return true;
    }

    private boolean ticking(ServerLevel level) {
        if (!level.getWorldBorder().isWithinBounds(minX, minZ) || !level.getWorldBorder().isWithinBounds(maxX, maxZ)) return false;
        for (int i = 0; i < chunkCount; i++) {
            if (!chunks[i].pillowCanTickHoppers()) return false;
        }
        return true;
    }

    private boolean clearSurroundings(ServerLevel level) {
        // Both the pickup box and the container-entity search are inside this box.
        if (!level.getEntities((Entity) null, intakeBounds, entity -> entity instanceof ItemEntity || entity instanceof Container).isEmpty()) return false;
        if (idle) return level.spigotConfig.hopperCheck <= 1;
        for (int x = (minX - 2) >> 4; x <= (maxX + 2) >> 4; x++) {
            for (int z = (minZ - 2) >> 4; z <= (maxZ + 2) >> 4; z++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) return false;
                for (int y = level.getSectionIndex(minY - 1); y <= level.getSectionIndex(maxY); y++) {
                    if (chunk.getSection(y).maybeHas(state -> state.is(Blocks.COMPARATOR))) return false;
                }
            }
        }
        return true;
    }

    private boolean clearIntake(int i) {
        int index = intakes[i];
        var sections = owners[i].getSections();
        if ((index >>> 12) >= sections.length) return true;
        var section = sections[index >>> 12];
        return section.hasOnlyAir() || section.getBlockState(index & 15, (index >>> 8) & 15, (index >>> 4) & 15).isAir();
    }

    // Both inventories have exclusive ownership until a slot is read or
    // replaced. Stop before the source empties or another slot is needed.
    private static int privateLimit(Slots source, Slots destination, BarrelBlockEntity barrel) {
        if (!source.owned) return 0;
        ItemStack from = source.peek();
        ItemStack to = destination.peek();
        if (from.getCount() <= 1 || from.immutableComponents() != from.getPrototype()) return 0;
        if (to == ItemStack.EMPTY) {
            if (barrel.getMaxStackSize() < 1) return 0;
        } else if (!destination.owned || to.isEmpty() || from.typeHolder() != to.typeHolder()
                || from.getPrototype() != to.immutableComponents()) {
            return 0;
        }
        int maxStack = Math.min(barrel.getMaxStackSize(), from.getMaxStackSize());
        return Math.max(0, Math.min(from.getCount() - 1, maxStack - to.getCount()));
    }

    private boolean merge(int i) {
        if (barrels[i].getLootTable() != null) return false;
        ItemStack from = sources[i];
        ItemStack to = destinations[i];
        int available = from.getCount();
        int present = to.getCount();
        if (available <= 1 || present == 0 || from == to || from.typeHolder() != to.typeHolder()) return false;
        // Prototype identity proves identical components. Customized stacks fall back.
        DataComponentMap components = to.immutableComponents();
        if (components != from.immutableComponents()) return false;
        if (components != previousComponents) {
            previousComponents = components;
            stackLimit = components.getOrDefault(DataComponents.MAX_STACK_SIZE, 1);
        }
        int maxStack = Math.min(barrels[i].getMaxStackSize(), stackLimit);
        if (present >= maxStack) return false;
        from.setCount(available - 1);
        to.setCount(present + 1);
        return true;
    }

    private void markChanged(int processed) {
        for (int i = 0; i < chunkCount && firstInChunk[i] < processed; i++) {
            chunks[i].markUnsaved();
        }
    }

    void release() {
        release(0, 0, 0);
    }

    // A partial run has two clocks. Only the completed prefix receives the new one.
    private void release(int processed, int next, long now) {
        for (int i = 0; i < hoppers.length; i++) {
            HopperBlockEntity hopper = hoppers[i];
            ((Slots) hopper.getItems()).batch = null;
            if (!idle) {
                Slots destination = (Slots) barrels[i].getItems();
                destination.batch = null;
                destination.barrelIndex = -1;
            }
            if (sharedLimit > 0) {
                int transfers = moved + (i < processed ? 1 : 0);
                if (transfers > 0) {
                    if (destinations[i] == ItemStack.EMPTY) {
                        ((Slots) barrels[i].getItems()).insertFirst(sources[i].split(transfers));
                    } else {
                        sources[i].shrink(transfers);
                        destinations[i].grow(transfers);
                    }
                }
            }
            hopper.batch = null;
            hopper.cooldownTime = i < processed ? next : cooldown;
            hopper.tickedGameTime = i < processed ? now : lastTick;
        }
    }
}
