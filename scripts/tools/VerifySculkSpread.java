package net.minecraft.world.level.block;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;

/** Compare generation with ordinary spread on the same evolving 3x3x3 neighbourhood. */
public final class VerifySculkSpread {
    private static final BlockPos ORIGIN = new BlockPos(-16, -32, 31);
    private static final int CASES = 10000;

    private static int index(BlockPos pos) {
        int x = pos.getX() - ORIGIN.getX(), y = pos.getY() - ORIGIN.getY(), z = pos.getZ() - ORIGIN.getZ();
        if (Math.abs(x) > 1 || Math.abs(y) > 1 || Math.abs(z) > 1) throw new AssertionError(pos);
        return 13 + x + y * 3 + z * 9;
    }

    private static final class Probe extends MultifaceSpreader {
        final BlockState[] blocks;
        final ArrayList<SpreadPos> attempts = new ArrayList<>();
        final int cancelMask;
        final LevelAccessor level;
        int reads;

        Probe(SpreadConfig config, BlockState[] initial, int cancelMask) {
            super(config);
            this.blocks = initial.clone();
            this.cancelMask = cancelMask;
            this.level = (LevelAccessor) Proxy.newProxyInstance(LevelAccessor.class.getClassLoader(),
                    new Class<?>[]{LevelAccessor.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getBlockState")) {
                            ++reads;
                            return blocks[index((BlockPos) args[0])];
                        }
                        if (method.getName().equals("getFluidState")) {
                            BlockPos p = (BlockPos) args[0];
                            if (p.getX() < -2 || p.getX() > 2 || p.getY() < -2 || p.getY() > 2 || p.getZ() < -2 || p.getZ() > 2) {
                                return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState();
                            }
                            return blocks[index(p)].getFluidState();
                        }
                        throw new AssertionError(method);
                    });
        }

        @Override
        public Optional<SpreadPos> spreadToFace(LevelAccessor level, SpreadPos pos, boolean postProcess) {
            if (pos.pos() instanceof BlockPos.MutableBlockPos || pos.source() != ORIGIN || !postProcess) {
                throw new AssertionError("Invalid placement " + pos);
            }
            boolean cancel = (cancelMask & (1 << attempts.size())) != 0;
            attempts.add(pos);
            if (cancel) return Optional.empty();
            int i = index(pos.pos());
            BlockState next = ((SculkVeinBlock) Blocks.SCULK_VEIN).getStateForPlacement(blocks[i], level, pos.pos(), pos.face());
            if (next == null) throw new AssertionError("Invalid face " + pos);
            blocks[i] = next;
            return Optional.of(pos);
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            verify();
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static void verify() throws Exception {
        SculkVeinBlock vein = (SculkVeinBlock) Blocks.SCULK_VEIN;
        var configField = MultifaceSpreader.class.getDeclaredField("config");
        configField.setAccessible(true);
        Method generate = MultifaceSpreader.class.getDeclaredMethod("spreadDuringGeneration",
                MultifaceSpreader.DirectSpreadConfig.class, BlockState.class, LevelAccessor.class, BlockPos.class, boolean.class);
        generate.setAccessible(true);
        var rng = new Random(847928L);
        Block[] choices = {Blocks.AIR, Blocks.STONE, Blocks.WATER, Blocks.AIR, Blocks.SCULK,
                Blocks.SCULK_CATALYST, Blocks.STONE_SLAB, Blocks.LAVA, Blocks.STONE, Blocks.SCULK_VEIN};
        BlockState[] initial = new BlockState[27];
        long attempts = 0, accepted = 0, ordinaryReads = 0, generationReads = 0;
        for (int trial = 0; trial < CASES; ++trial) {
            for (int i = 0; i < initial.length; ++i) {
                initial[i] = choices[rng.nextInt(choices.length)].defaultBlockState();
            }
            if ((trial & 2) != 0) {
                initial[13] = vein.defaultBlockState();
                for (Direction d : Direction.values()) {
                    initial[13] = initial[13].setValue(MultifaceBlock.getFaceProperty(d), rng.nextBoolean());
                }
            } else {
                initial[13] = (trial & 4) == 0 ? Blocks.SCULK.defaultBlockState() : Blocks.AIR.defaultBlockState();
            }
            var spreader = (trial & 1) == 0 ? vein.getSpreader() : vein.getSameSpaceSpreader();
            var config = (MultifaceSpreader.DirectSpreadConfig) configField.get(spreader);
            int cancel = trial % 5 == 0 ? -1 : trial % 5 == 1 ? 0 : rng.nextInt();
            Probe reference = new Probe(config, initial, cancel);
            Probe candidate = new Probe(config, initial, cancel);
            long expected = reference.spreadAll(initial[13], reference.level, ORIGIN, true);
            long actual = (long) generate.invoke(candidate, config, initial[13], candidate.level, ORIGIN, true);
            if (expected != actual || !reference.attempts.equals(candidate.attempts)
                    || !Arrays.equals(reference.blocks, candidate.blocks)) {
                throw new AssertionError("Spread mismatch on trial " + trial);
            }
            attempts += reference.attempts.size();
            accepted += actual;
            ordinaryReads += reference.reads;
            generationReads += candidate.reads;
        }
        if (accepted == 0 || accepted == attempts) throw new AssertionError("Missing placement or cancellation coverage");
        System.out.println(CASES + " sculk cases passed, " + attempts + " attempts, " + accepted + " accepted");
        System.out.println("Block state reads during ordinary spread " + ordinaryReads + ", generation " + generationReads);
    }
}
