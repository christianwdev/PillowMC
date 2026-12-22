package net.minecraft.world.level.chunk;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * PillowMC: Dense integer ID table (0..65534) for BlockState instances, enabling primitive short[4096]
 * flat ProtoChunk staging arrays with zero G1GC write barriers, zero GC pointer scanning, and O(1)
 * primitive lookup tables for lighting properties (dampening, emission, occlusion masks) and ore placement.
 */
public final class FlatBlockStateIndex {

    private static final Direction[] DIRECTIONS = Direction.values();
    // Fixed 65536-entry final tables: matches unsigned 16-bit short range [0..65535] -> zero resize races & C2 eliminates bounds checks!
    private static final int TABLE_SIZE = 65536;

    private static final BlockState[] byId = new BlockState[TABLE_SIZE];
    private static final byte[] lightDamp = new byte[TABLE_SIZE];
    private static final byte[] lightEmission = new byte[TABLE_SIZE];
    private static final boolean[] emptyShape = new boolean[TABLE_SIZE];
    private static final byte[] emptyShapeBytes = new byte[TABLE_SIZE];
    // Everything light spreading needs, in one byte per state: 1 = passes light and costs one level, 2 = costs more,
    // 4 = has an occlusion shape, 128 = not registered yet. Padded because rows are read four bytes at a time.
    private static final byte[] lightClass = new byte[TABLE_SIZE + 3];
    private static final java.lang.foreign.MemorySegment lightClassSeg = java.lang.foreign.MemorySegment.ofArray(lightClass);
    static {
        java.util.Arrays.fill(lightClass, (byte) 128);
    }
    // Bits 0..5: face occlusion shape is non-empty for Direction.values()[d]
    // Bits 6..11: face occlusion shape is full unit square (faceShapeOccludes(face, empty) == true)
    private static final short[] faceOcclusionMask = new short[TABLE_SIZE];
    // !isAir && !isRandomlyTicking && getFluidState().isEmpty()
    private static final boolean[] plainSolid = new boolean[TABLE_SIZE];
    private static final byte[] plainSolidBytes = new byte[TABLE_SIZE];
    private static final java.lang.foreign.MemorySegment plainSolidBytesSeg = java.lang.foreign.MemorySegment.ofArray(plainSolidBytes);
    private static final boolean[] air = new boolean[TABLE_SIZE];
    private static final byte[] airBytes = new byte[TABLE_SIZE];
    // PillowMC Wave 14C: dense 0..255 slot IDs for the first 256 registered block states (enables exact O(1) 256-bit membership bitsets in FlatPalette)
    private static final short[] hotSlot = new short[TABLE_SIZE];
    private static int hotSlotCount = 0;
    private static final int[] registeredIds = new int[TABLE_SIZE];
    private static volatile int registeredCount = 0;
    private static volatile int maxRegisteredId = -1;
    // Incremented atomically whenever Holder.Reference.bindTags updates tag sets (automatic reload-safe invalidation)
    private static final java.util.concurrent.atomic.AtomicInteger TAG_EPOCH = new java.util.concurrent.atomic.AtomicInteger(1);

    static {
        java.util.Arrays.fill(hotSlot, (short) -1);
        air[0] = true;
        airBytes[0] = 1;
    }

    private FlatBlockStateIndex() {}

    public static int tagEpoch() {
        return TAG_EPOCH.get();
    }

    public static void bumpTagEpoch() {
        TAG_EPOCH.incrementAndGet();
    }

    public static int idOf(BlockState state) {
        int id = state.pillowStateId;
        if (id >= 0) {
            return id;
        }
        return registerSlow(state);
    }

    public static BlockState byId(int id) {
        return byId[id];
    }

    public static BlockState[] byIdTable() {
        return byId;
    }

    public static byte[] lightDampTable() {
        return lightDamp;
    }

    public static byte[] lightEmissionTable() {
        return lightEmission;
    }

    public static boolean[] emptyShapeTable() {
        return emptyShape;
    }

    public static byte[] lightClassTable() {
        return lightClass;
    }

    public static java.lang.foreign.MemorySegment lightClassSegment() {
        return lightClassSeg;
    }

    public static byte[] emptyShapeByteTable() {
        return emptyShapeBytes;
    }

    public static short[] faceOcclusionMaskTable() {
        return faceOcclusionMask;
    }

    public static boolean[] plainSolidTable() {
        return plainSolid;
    }

    public static byte[] plainSolidByteTable() {
        return plainSolidBytes;
    }

    public static java.lang.foreign.MemorySegment plainSolidBytesSegment() {
        return plainSolidBytesSeg;
    }

    public static boolean[] airTable() {
        return air;
    }

    public static byte[] airByteTable() {
        return airBytes;
    }

    public static short[] hotSlotTable() {
        return hotSlot;
    }

    public static int registeredCount() {
        return registeredCount;
    }

    public static int[] registeredIdsTable() {
        return registeredIds;
    }

    public static int maxRegisteredId() {
        return maxRegisteredId;
    }

    private static synchronized int registerSlow(BlockState state) {
        int existing = state.pillowStateId;
        if (existing >= 0) {
            return existing;
        }
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (id < 0 || id >= 65535) {
            return -1;
        }
        byId[id] = state;
        int damp = state.getLightDampening();
        lightDamp[id] = (byte) (damp > 1 ? damp : 1);
        lightEmission[id] = (byte) state.getLightEmission();
        boolean isEmpty = !state.canOcclude() || !state.useShapeForLightOcclusion();
        emptyShape[id] = isEmpty;
        emptyShapeBytes[id] = isEmpty ? (byte) 1 : (byte) 0;
        int mask = 0;
        if (!isEmpty) {
            VoxelShape empty = Shapes.empty();
            for (int d = 0; d < 6; ++d) {
                VoxelShape face = LightEngine.getOcclusionShape(state, DIRECTIONS[d]);
                if (face != empty && !face.isEmpty()) {
                    mask |= (1 << d);
                    if (Shapes.faceShapeOccludes(face, empty)) {
                        mask |= (1 << (d + 6));
                    }
                }
            }
        }
        faceOcclusionMask[id] = (short) mask;
        int lightCost = lightDamp[id] & 0xFF;
        java.lang.invoke.VarHandle.storeStoreFence(); // whoever sees the class also sees the tables it stands for
        lightClass[id] = (byte) ((lightCost <= 1 ? 1 : lightCost < 15 ? 2 : 0) | (isEmpty ? 0 : 4));
        boolean isAir = state.isAir();
        air[id] = isAir;
        airBytes[id] = isAir ? (byte) 1 : (byte) 0;
        boolean ps = !isAir && !state.isRandomlyTicking() && state.getFluidState().isEmpty();
        plainSolid[id] = ps;
        plainSolidBytes[id] = ps ? (byte) 1 : (byte) 0;
        if (hotSlot[id] < 0 && hotSlotCount < 256) {
            hotSlot[id] = (short) (hotSlotCount++);
        }
        state.pillowStateId = id;
        if (id > maxRegisteredId) {
            maxRegisteredId = id;
        }
        int curCount = registeredCount;
        registeredIds[curCount] = id;
        registeredCount = curCount + 1;
        return id;
    }
}
