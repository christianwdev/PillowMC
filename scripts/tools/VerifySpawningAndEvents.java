import java.security.MessageDigest;
import java.util.HexFormat;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.PotentialCalculator;

/** Differential Stock-vs-Pillow parity verifier for M10 spawning math (PotentialCalculator). */
public final class VerifySpawningAndEvents {

    private static final MessageDigest SHA = initSha();

    private static MessageDigest initSha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void mixLong(long v) {
        for (int s = 56; s >= 0; s -= 8) {
            SHA.update((byte) (v >>> s));
        }
    }

    private static void mixDouble(double v) {
        mixLong(Double.doubleToLongBits(v));
    }

    private static void check(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // 1. Empty PotentialCalculator (including IEEE-754 -0.0, NaN, Infinity parity)
        PotentialCalculator empty = new PotentialCalculator();
        check(empty.getPotentialEnergyChange(new BlockPos(10, 64, -20), 0.7D) == 0.0D, "empty potential");
        check(empty.getPotentialEnergyChange(new BlockPos(10, 64, -20), 0.0D) == 0.0D, "zero charge potential");
        mixLong(Double.doubleToRawLongBits(empty.getPotentialEnergyChange(new BlockPos(10, 64, -20), -1.0D)));
        mixLong(Double.doubleToLongBits(empty.getPotentialEnergyChange(new BlockPos(10, 64, -20), Double.POSITIVE_INFINITY)));
        mixLong(Double.doubleToLongBits(empty.getPotentialEnergyChange(new BlockPos(10, 64, -20), Double.NaN)));

        // L2: MutableBlockPos reference semantics parity
        PotentialCalculator mutCalc = new PotentialCalculator();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos(0, 64, 0);
        mutCalc.addCharge(mpos, 1.0D);
        mpos.set(10, 64, 0);
        mixDouble(mutCalc.getPotentialEnergyChange(new BlockPos(10, 64, 0), 1.0D));
        mixDouble(mutCalc.getPotentialEnergyChange(new BlockPos(0, 64, 0), 1.0D));

        // 2. Grow beyond initial capacity (0 -> 25 charges), zero-charge ignored, zero-distance +Inf
        PotentialCalculator calc = new PotentialCalculator();
        calc.addCharge(new BlockPos(0, 64, 0), 0.0D);
        check(calc.getPotentialEnergyChange(new BlockPos(0, 64, 0), 1.0D) == 0.0D, "zero charge ignored");

        for (int i = 0; i < 25; i++) {
            int x = (i * 17) - 200;
            int y = 32 + (i % 7) * 8;
            int z = -(i * 13) + 150;
            double charge = 0.5D + (i % 5) * 0.25D;
            calc.addCharge(new BlockPos(x, y, z), charge);
        }

        // Exact zero-distance hit -> POSITIVE_INFINITY
        double atCharge = calc.getPotentialEnergyChange(new BlockPos(-200, 32, 150), 0.7D);
        check(Double.isInfinite(atCharge) && atCharge > 0.0D, "zero distance positive infinity");
        mixDouble(atCharge);

        // Zero query charge even at an existing charge point -> 0.0D
        check(calc.getPotentialEnergyChange(new BlockPos(-200, 32, 150), 0.0D) == 0.0D, "zero query charge at point");

        // Sample 500 query positions including negative, large, and fractional-sqrt distances
        for (int i = 0; i < 500; i++) {
            int x = -250 + (i * 19) % 500;
            int y = 20 + (i * 7) % 100;
            int z = -250 + (i * 23) % 500;
            double q = 0.15D + (i % 11) * 0.12D;
            double e = calc.getPotentialEnergyChange(new BlockPos(x, y, z), q);
            mixDouble(e);
        }

        String hex = HexFormat.of().formatHex(SHA.digest());
        System.out.println("SPAWNING_EVENTS_OK " + hex);
    }
}
