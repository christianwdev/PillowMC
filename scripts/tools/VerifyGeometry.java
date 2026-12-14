import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SupportType;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** Compare support masks, wall geometry and template round trips with the stock JAR. */
public final class VerifyGeometry {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            int walls = 0;
            var level = EmptyBlockGetter.INSTANCE;
            for (var state : Block.BLOCK_STATE_REGISTRY) {
                for (var direction : Direction.values()) {
                    for (var type : SupportType.values()) {
                        boolean sturdy = state.isFaceSturdy(level, BlockPos.ZERO, direction, type);
                        hash.update((byte) (sturdy ? 1 : 0));
                    }
                }
                if (state.getBlock() instanceof WallBlock) {
                    walls++;
                    for (var shape : java.util.List.of(state.getShape(level, BlockPos.ZERO),
                            state.getCollisionShape(level, BlockPos.ZERO), state.getOcclusionShape())) {
                        hash.update(shape.toAabbs().toString().getBytes(StandardCharsets.UTF_8));
                        for (var face : Direction.values()) {
                            hash.update(shape.getFaceShape(face).toAabbs().toString().getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            if (walls < 3000) throw new AssertionError("Missing wall variants");
            var tag = fixture();
            try (var pool = Executors.newFixedThreadPool(6)) {
                var results = new java.util.ArrayList<java.util.concurrent.Future<CompoundTag>>();
                for (int i = 0; i < 36; i++) results.add(pool.submit(() -> roundTrip(tag.copy())));
                var first = results.getFirst().get();
                for (var result : results) if (!result.get().equals(first)) throw new AssertionError("Shared data");
                hash.update(first.toString().getBytes(StandardCharsets.UTF_8));
            }
            System.out.println("GEOMETRY_OK " + walls + " " + HexFormat.of().formatHex(hash.digest()));
        } finally {
            net.minecraft.util.Util.shutdownExecutors();
        }
    }

    private static ListTag triple(int x, int y, int z) {
        var list = new ListTag();
        for (int n : new int[]{x,y,z}) list.add(IntTag.valueOf(n));
        return list;
    }

    private static CompoundTag fixture() {
        var root = new CompoundTag();
        root.put("size", triple(40,40,40));
        var palette = new ListTag();
        for (var name : new String[]{"stone","air","chest"}) {
            var state = new CompoundTag();
            state.putString("Name", "minecraft:" + name);
            palette.add(state);
        }
        root.put("palette", palette);
        var blocks = new ListTag();
        for (int x : new int[]{Integer.MIN_VALUE,-1,0,1,15,16,31,32,Integer.MAX_VALUE}) {
            for (int y : new int[]{-1,0,15,16,31,32}) for (int z : new int[]{-1,0,15,16,31,32}) {
                var block = new CompoundTag();
                block.put("pos", triple(x,y,z));
                int index = blocks.size() % 3;
                block.putInt("state", index);
                if (index == 2) block.put("nbt", new CompoundTag());
                blocks.add(block);
            }
        }
        root.put("blocks", blocks);
        return root;
    }

    private static StructureTemplate loadStructureTemplate(CompoundTag tag) {
        try {
            var loadM = StructureTemplate.class.getMethod("load", net.minecraft.core.HolderGetter.class, CompoundTag.class);
            if (java.lang.reflect.Modifier.isStatic(loadM.getModifiers())) {
                return (StructureTemplate) loadM.invoke(null, BuiltInRegistries.BLOCK, tag);
            }
            var ctor = StructureTemplate.class.getDeclaredConstructor();
            ctor.setAccessible(true);
            var template = ctor.newInstance();
            loadM.invoke(template, BuiltInRegistries.BLOCK, tag);
            return template;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static CompoundTag roundTrip(CompoundTag tag) {
        var template = loadStructureTemplate(tag);
        var copy = loadStructureTemplate(tag.copy());
        var blocks = template.palettes.getFirst().blocks();
        if (blocks.size() != 324) throw new AssertionError("Lost blocks");
        var last = blocks.getLast();
        last.nbt().putInt("test", 123);
        if (copy.palettes.getFirst().blocks().getLast().nbt().contains("test")) throw new AssertionError("Aliased NBT");
        var saved = template.save(new CompoundTag());
        copy = loadStructureTemplate(saved.copy());
        if (!saved.equals(copy.save(new CompoundTag()))) throw new AssertionError("Round trip");
        return saved;
    }
}
