import com.mojang.serialization.Dynamic;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.fixes.BlockStateData;

/** Compare every flattening mapping before and after the CraftBukkit overrides. */
public final class VerifyLegacyBlocks {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        var hash = MessageDigest.getInstance("SHA-256");
        try {
            if (args[0].equals("early")) check(hash);
            Bootstrap.bootStrap();
            try (var pool = Executors.newFixedThreadPool(8)) {
                var results = new ArrayList<Future<String>>();
                for (int i = 0; i < 64; ++i) {
                    int id = i % 16 + 1008;
                    results.add(pool.submit(() -> BlockStateData.upgradeBlock(id)));
                }
                for (var result : results) {
                    if (!result.get().equals("minecraft:oak_sign")) throw new AssertionError("Sign override");
                }
            }
            if (!BlockStateData.upgradeBlock(1440).equals("minecraft:portal")) throw new AssertionError("Portal");
            int keys = check(hash);
            var unknown = BlockStateData.create("test:old");
            if (BlockStateData.upgradeBlockStateTag(unknown) != unknown) throw new AssertionError("Unknown state");
            var replacement = BlockStateData.create("test:new");
            BlockStateData.register(4095, replacement, unknown);
            if (BlockStateData.getTag(4095) != replacement || BlockStateData.upgradeBlockStateTag(unknown) != replacement)
                throw new AssertionError("Custom registration");
            System.out.println("LEGACY_OK " + keys + " " + HexFormat.of().formatHex(hash.digest()));
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static Map<?, ?> lookup(String name) throws Exception {
        var field = BlockStateData.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }

    private static int check(MessageDigest hash) throws Exception {
        var lines = new ArrayList<String>();
        for (int id = -1; id <= 4096; ++id) {
            lines.add(id + " " + BlockStateData.upgradeBlock(id) + " " + tag(BlockStateData.getTag(id)));
        }
        var old = lookup("ID_BY_OLD");
        if (old.size() < 5400) throw new AssertionError("Missing legacy keys");
        for (var entry : old.entrySet()) {
            var key = (Dynamic<?>) entry.getKey();
            lines.add(tag(key) + " " + entry.getValue() + " " + tag(BlockStateData.upgradeBlockStateTag(key)));
        }
        for (var entry : lookup("ID_BY_OLD_NAME").entrySet()) {
            var name = (String) entry.getKey();
            lines.add(name + " " + entry.getValue() + " " + BlockStateData.upgradeBlock(name));
        }
        lines.sort(null);
        for (var line : lines) hash.update((line + "\n").getBytes(StandardCharsets.UTF_8));
        return old.size();
    }

    private static String tag(Dynamic<?> value) {
        return canonical((Tag) value.getValue());
    }

    private static String canonical(Tag tag) {
        if (!(tag instanceof CompoundTag compound)) return tag.toString();
        var fields = new TreeMap<String, String>();
        for (String key : compound.keySet()) fields.put(key, canonical(compound.get(key)));
        return fields.toString();
    }
}
