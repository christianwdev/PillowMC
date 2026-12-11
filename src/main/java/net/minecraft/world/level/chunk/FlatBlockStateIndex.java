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

    private static volatile BlockState[] byId = new BlockState[32768];
    private static volatile byte[] lightDamp = new byte[32768];
    private static volatile byte[] lightEmission = new byte[32768];
    private static volatile boolean[] emptyShape = new boolean[32768];
    // Bits 0..5: face occlusion shape is non-empty for Direction.values()[d]
    // Bits 6..11: face occlusion shape is full unit square (faceShapeOccludes(face, empty) == true)
    private static volatile short[] faceOcclusionMask = new short[32768];
    // !isAir && !isRandomlyTicking && getFluidState().isEmpty()
    private static volatile boolean[] plainSolid = new boolean[32768];
    private static volatile boolean[] air = new boolean[32768];

    static {
        air[0] = true;
    }

    private FlatBlockStateIndex() {}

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

    public static short[] faceOcclusionMaskTable() {
        return faceOcclusionMask;
    }

    public static boolean[] plainSolidTable() {
        return plainSolid;
    }

    public static boolean[] airTable() {
        return air;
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
        if (id >= byId.length) {
            int newLen = Math.min(65535, Math.max(id + 1, byId.length << 1));
            BlockState[] nb = new BlockState[newLen];
            byte[] nd = new byte[newLen];
            byte[] ne = new byte[newLen];
            boolean[] ns = new boolean[newLen];
            short[] nf = new short[newLen];
            boolean[] np = new boolean[newLen];
            boolean[] na = new boolean[newLen];
            System.arraycopy(byId, 0, nb, 0, byId.length);
            System.arraycopy(lightDamp, 0, nd, 0, lightDamp.length);
            System.arraycopy(lightEmission, 0, ne, 0, lightEmission.length);
            System.arraycopy(emptyShape, 0, ns, 0, emptyShape.length);
            System.arraycopy(faceOcclusionMask, 0, nf, 0, faceOcclusionMask.length);
            System.arraycopy(plainSolid, 0, np, 0, plainSolid.length);
            System.arraycopy(air, 0, na, 0, air.length);
            byId = nb;
            lightDamp = nd;
            lightEmission = ne;
            emptyShape = ns;
            faceOcclusionMask = nf;
            plainSolid = np;
            air = na;
        }
        byId[id] = state;
        int damp = state.getLightDampening();
        lightDamp[id] = (byte) (damp > 1 ? damp : 1);
        lightEmission[id] = (byte) state.getLightEmission();
        boolean isEmpty = !state.canOcclude() || !state.useShapeForLightOcclusion();
        emptyShape[id] = isEmpty;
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
        boolean isAir = state.isAir();
        air[id] = isAir;
        plainSolid[id] = !isAir && !state.isRandomlyTicking() && state.getFluidState().isEmpty();
        state.pillowStateId = id;
        return id;
    }
}
