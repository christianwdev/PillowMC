package dev.pillowmc.verify;

import dev.pillowmc.api.PillowApi;
import dev.pillowmc.api.event.player.PlayerPickupExperienceEvent;
import dev.pillowmc.api.event.player.PlayerPostRespawnEvent;
import dev.pillowmc.api.event.server.ServerTickEndEvent;
import dev.pillowmc.api.event.server.ServerTickStartEvent;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.SimpleCommandMap;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry;
import org.bukkit.craftbukkit.persistence.DirtyCraftPersistentDataContainer;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pig;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

public final class VerifyDeveloperApi extends JavaPlugin {

    private static final class SimpleEvent extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        int hits;

        @Override
        public HandlerList getHandlers() {
            return HANDLERS;
        }

        public static HandlerList getHandlerList() {
            return HANDLERS;
        }
    }

    private static final class CancelTestEvent extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void setCancelled(boolean cancel) {
            this.cancelled = cancel;
        }

        @Override
        public HandlerList getHandlers() {
            return HANDLERS;
        }

        public static HandlerList getHandlerList() {
            return HANDLERS;
        }
    }

    private final AtomicBoolean verifiedShutdownStopping = new AtomicBoolean(false);

    private static void check(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError("VerifyDeveloperApi failed: " + msg);
        }
    }

    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                runAllChecks();
            } catch (Throwable t) {
                getLogger().severe("VerifyDeveloperApi failed: " + t);
                t.printStackTrace();
                Bukkit.shutdown();
            }
        }, 2L);
    }

    @Override
    public void onDisable() {
        if (verifiedShutdownStopping.get()) {
            check(Bukkit.isStopping(), "Bukkit.isStopping() must be true during server shutdown onDisable()");
            getLogger().info("DEVELOPER_API_STOPPING_OK");
        }
    }

    private void runAllChecks() throws Exception {
        verifyPillowApiCapabilities();
        verifyServerAndEventHelpers();
        verifyItemStackErgonomics();
        verifyItemStackBinarySerialization();
        verifyPdcBinarySerialization();
        verifyWorldAndBrandHelpers();
        verifyPillowPluginsCommand();
        verifyTickEventsAndFinish();
    }

    private void verifyPillowApiCapabilities() {
        Set<String> features = PillowApi.getSupportedFeatures();
        check(PillowApi.isFeatureSupported(PillowApi.FEATURE_DEVELOPER_API), "developer-api feature");
        check(PillowApi.isFeatureSupported(PillowApi.FEATURE_PAPER_ASYNC), "paper-async feature");
        check(PillowApi.isFeatureSupported(PillowApi.FEATURE_BINARY_SERIALIZATION), "binary-serialization feature");
        check(PillowApi.isFeatureSupported(PillowApi.FEATURE_DX_EVENTS), "dx-events feature");
        check(!PillowApi.isFeatureSupported("nonexistent-feature"), "unknown feature false");
        check(!PillowApi.registerServerFeatures(Set.of("spoofed")), "re-registration must be ignored");
        check(!PillowApi.isFeatureSupported("spoofed"), "spoofed feature must not appear");
        try {
            features.add("mutated");
            throw new AssertionError("getSupportedFeatures() must be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
        String mcVer = PillowApi.getMinecraftVersion();
        check(mcVer != null && mcVer.matches("\\d+\\.\\d+(?:\\.\\d+)?(?:\\s+\\S+)?") && mcVer.equals(Bukkit.getMinecraftVersion()), "minecraftVersion=" + mcVer);
    }

    private void verifyServerAndEventHelpers() throws Exception {
        check(!Bukkit.isStopping(), "isStopping() false while running");

        CommandMap map = Bukkit.getCommandMap();
        check(map instanceof SimpleCommandMap, "getCommandMap returns SimpleCommandMap: " + map);
        AtomicInteger dynamicCmdHits = new AtomicInteger();
        Command dynCmd = new Command("pillowdxprobe") {
            @Override
            public boolean execute(CommandSender sender, String commandLabel, String[] args) {
                dynamicCmdHits.incrementAndGet();
                return true;
            }
        };
        check(map.register("pillowdx", dynCmd), "dynamic command register");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pillowdxprobe"), "dynamic command dispatch");
        check(dynamicCmdHits.get() == 1, "dynamic command executed once");

        // Event.callEvent() with non-cancellable & cancellable events
        Listener listener = new Listener() {
            @EventHandler
            public void onSimple(SimpleEvent e) {
                e.hits++;
            }

            @EventHandler
            public void onCancel(CancelTestEvent e) {
                e.setCancelled(true);
            }
        };
        Bukkit.getPluginManager().registerEvents(listener, this);
        try {
            SimpleEvent se = new SimpleEvent();
            check(se.callEvent() && se.hits == 1, "SimpleEvent.callEvent() returns true and runs listener");
            CancelTestEvent ce = new CancelTestEvent();
            check(!ce.callEvent() && ce.isCancelled(), "cancelled Cancellable.callEvent() returns false");
        } finally {
            HandlerList.unregisterAll(listener);
        }

        // Event.callEvent() must still enforce primary-thread check even with 0 listeners
        Throwable asyncErr = CompletableFuture.supplyAsync(() -> {
            try {
                new SimpleEvent().callEvent();
                return null;
            } catch (Throwable t) {
                return t;
            }
        }).join();
        check(asyncErr instanceof IllegalStateException, "off-thread sync Event.callEvent() must throw IllegalStateException, got " + asyncErr);
    }

    private void verifyItemStackErgonomics() {
        check(new ItemStack(Material.AIR).isEmpty(), "AIR isEmpty");
        ItemStack zero = new ItemStack(Material.STONE, 1);
        zero.setAmount(0);
        check(zero.isEmpty(), "amount 0 isEmpty");

        // Test both Bukkit ItemStack and CraftItemStack
        for (ItemStack stack : List.of(
                new ItemStack(Material.LEATHER_CHESTPLATE, 1),
                CraftItemStack.asCraftCopy(new ItemStack(Material.LEATHER_CHESTPLATE, 1))
        )) {
            check(!stack.isEmpty(), "non-empty stack");
            ItemStack one = stack.asOne();
            check(one != stack && one.getAmount() == 1, "asOne returns independent clone");
            ItemStack qty3 = stack.asQuantity(3);
            check(qty3 != stack && qty3.getAmount() == 3 && stack.getAmount() == 1, "asQuantity clones");

            check(stack.editMeta(LeatherArmorMeta.class, meta -> {
                meta.setDisplayName("Pillow Tunic");
                meta.setColor(Color.AQUA);
            }), "typed editMeta LeatherArmorMeta succeeds");
            check("Pillow Tunic".equals(stack.getItemMeta().getDisplayName()), "display name persisted");
            check(!stack.editMeta(PotionMeta.class, meta -> {}), "mismatched meta class returns false");

            // Throwing consumer must not commit partial edits
            try {
                stack.editMeta(meta -> {
                    meta.setDisplayName("ShouldRollback");
                    throw new IllegalStateException("boom");
                });
                throw new AssertionError("Expected boom");
            } catch (IllegalStateException expected) {
                // expected
            }
            check("Pillow Tunic".equals(stack.getItemMeta().getDisplayName()), "throwing editMeta did not commit");

            NamespacedKey key = new NamespacedKey(this, "tag_val");
            check(stack.editPersistentDataContainer(pdc -> pdc.set(key, PersistentDataType.INTEGER, 42)),
                    "editPersistentDataContainer succeeds");
            check(Integer.valueOf(42).equals(stack.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.INTEGER)),
                    "PDC value persisted via editPersistentDataContainer");
        }

        // add / subtract clamping & overflow safety
        ItemStack diamonds = CraftItemStack.asCraftCopy(new ItemStack(Material.DIAMOND, 10));
        check(diamonds.add() == diamonds && diamonds.getAmount() == 11, "add()");
        check(diamonds.add(Integer.MAX_VALUE).getAmount() == 64, "add overflow clamped to max stack size");
        check(diamonds.subtract().getAmount() == 63, "subtract()");
        check(diamonds.subtract(100).getAmount() == 0 && diamonds.isEmpty(), "subtract floors at 0 and becomes empty");

        try {
            new ItemStack(Material.DIAMOND).add(-1);
            throw new AssertionError("negative add must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new ItemStack(Material.DIAMOND).subtract(-1);
            throw new AssertionError("negative subtract must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new ItemStack(Material.DIAMOND).asQuantity(-1);
            throw new AssertionError("negative asQuantity must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        check(!new ItemStack(Material.AIR).editMeta(m -> {}), "editMeta on AIR returns false");
    }

    private void verifyItemStackBinarySerialization() throws Exception {
        NamespacedKey key = new NamespacedKey(this, "blade_id");
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD, 1);
        sword.addUnsafeEnchantment(Enchantment.SHARPNESS, 7);
        sword.editMeta(meta -> {
            meta.setDisplayName("§bPillow Blade");
            meta.setLore(List.of("§7Forged on 26.3"));
            meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, "excalibur-26.3");
        });

        byte[] bytes = sword.serializeAsBytes();
        check(bytes != null && bytes.length > 0, "serializeAsBytes produced bytes");
        ItemStack decoded = ItemStack.deserializeBytes(bytes);
        check(decoded instanceof CraftItemStack, "deserializeBytes returns CraftItemStack");
        check(decoded.getType() == Material.DIAMOND_SWORD && decoded.getAmount() == 1, "decoded type & amount");
        check(decoded.getEnchantmentLevel(Enchantment.SHARPNESS) == 7, "decoded enchantment");
        check("§bPillow Blade".equals(decoded.getItemMeta().getDisplayName()), "decoded display name");
        check(List.of("§7Forged on 26.3").equals(decoded.getItemMeta().getLore()), "decoded lore");
        check("excalibur-26.3".equals(decoded.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING)),
                "decoded PDC tag");

        // Reject empty item serialization
        try {
            new ItemStack(Material.AIR).serializeAsBytes();
            throw new AssertionError("AIR serializeAsBytes must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        // Reject malformed, future DataVersion, non-IntTag DataVersion, trailing bytes, concatenated gzip members, and gzip bombs
        try {
            ItemStack.deserializeBytes(new byte[]{1, 2, 3});
            throw new AssertionError("corrupt item bytes must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        int currentDv = Bukkit.getUnsafe().getDataVersion();
        CompoundTag validItemTag = new CompoundTag();
        validItemTag.putInt("DataVersion", currentDv);
        validItemTag.putString("id", "minecraft:diamond");
        validItemTag.putInt("count", 1);
        // Control: validItemTag decodes cleanly
        check(ItemStack.deserializeBytes(gzipCompound(validItemTag, false)).getType() == Material.DIAMOND,
                "control validItemTag must deserialize");

        // Reject non-IntTag DataVersion (e.g. ShortTag / DoubleTag coercion must fail)
        CompoundTag doubleDvTag = new CompoundTag();
        doubleDvTag.putDouble("DataVersion", (double) currentDv);
        doubleDvTag.putString("id", "minecraft:diamond");
        doubleDvTag.putInt("count", 1);
        try {
            ItemStack.deserializeBytes(gzipCompound(doubleDvTag, false));
            throw new AssertionError("non-IntTag DataVersion must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        CompoundTag futureTag = new CompoundTag();
        futureTag.putInt("DataVersion", 999_999);
        futureTag.putString("id", "minecraft:diamond");
        futureTag.putInt("count", 1);
        try {
            ItemStack.deserializeBytes(gzipCompound(futureTag, false));
            throw new AssertionError("future DataVersion must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        // Trailing uncompressed byte inside an otherwise VALID item payload
        try {
            ItemStack.deserializeBytes(gzipCompound(validItemTag, true));
            throw new AssertionError("trailing uncompressed bytes on valid item must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        // Trailing byte after outer 8-byte GZIP trailer on an otherwise VALID item payload
        byte[] trailingOuter = Arrays.copyOf(bytes, bytes.length + 1);
        trailingOuter[bytes.length] = 0x00;
        try {
            ItemStack.deserializeBytes(trailingOuter);
            throw new AssertionError("trailing outer GZIP bytes must throw");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        // Concatenated 5,000-member GZIP stream (would StackOverflowError JDK 25 GZIPInputStream)
        ByteArrayOutputStream emptyMemberBaos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(emptyMemberBaos)) {
            gz.write(new byte[0]);
        }
        byte[] tinyMember = emptyMemberBaos.toByteArray();
        ByteArrayOutputStream multiMember = new ByteArrayOutputStream(tinyMember.length * 5000);
        for (int i = 0; i < 5000; i++) {
            multiMember.write(tinyMember);
        }
        try {
            ItemStack.deserializeBytes(multiMember.toByteArray());
            throw new AssertionError("concatenated multi-member GZIP must throw IllegalArgumentException (not StackOverflowError)");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        // GZIP bomb with valid NBT compound header (> 2 MiB uncompressed) must hit decompression limit
        CompoundTag bombTag = new CompoundTag();
        bombTag.putInt("DataVersion", currentDv);
        bombTag.putString("id", "minecraft:diamond");
        bombTag.putInt("count", 1);
        bombTag.putByteArray("pad", new byte[2 * 1024 * 1024 + 4096]);
        byte[] bombBytes = gzipCompound(bombTag, false);
        check(bombBytes.length < 16384, "gzip bomb must stay tiny when compressed: " + bombBytes.length);
        try {
            ItemStack.deserializeBytes(bombBytes);
            throw new AssertionError("gzip bomb with valid NBT must be rejected by decompression limit");
        } catch (IllegalArgumentException expected) {
            check(expected.getCause() != null && expected.getCause().getMessage().contains("safety limit"),
                    "gzip bomb must fail on decompression safety limit, got: " + expected.getCause());
        }
    }

    private static byte[] gzipCompound(CompoundTag tag, boolean appendTrailingByte) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos);
             DataOutputStream dos = new DataOutputStream(gz)) {
            NbtIo.writeUnnamedTag(tag, dos);
            if (appendTrailingByte) {
                dos.writeByte(0x7F);
            }
        }
        return baos.toByteArray();
    }

    private void verifyPdcBinarySerialization() throws Exception {
        CraftPersistentDataTypeRegistry reg = new CraftPersistentDataTypeRegistry();
        CraftPersistentDataContainer src = new CraftPersistentDataContainer(reg);
        NamespacedKey k1 = new NamespacedKey(this, "alpha");
        NamespacedKey k2 = new NamespacedKey(this, "beta");
        NamespacedKey k3 = new NamespacedKey(this, "gamma");
        src.set(k1, PersistentDataType.STRING, "hello");
        src.set(k2, PersistentDataType.INTEGER, 12345);

        byte[] raw = src.serializeToBytes();
        check(raw.length > 0, "PDC serializeToBytes non-empty");

        // clear=false merges and preserves unrelated keys
        DirtyCraftPersistentDataContainer dst = new DirtyCraftPersistentDataContainer(reg);
        dst.set(k1, PersistentDataType.STRING, "old");
        dst.set(k3, PersistentDataType.LONG, 999L);
        dst.dirty(false);
        dst.readFromBytes(raw, false);
        check(dst.dirty(), "DirtyCraftPersistentDataContainer marked dirty on merge");
        check("hello".equals(dst.get(k1, PersistentDataType.STRING)), "colliding key overwritten");
        check(Integer.valueOf(12345).equals(dst.get(k2, PersistentDataType.INTEGER)), "incoming key added");
        check(Long.valueOf(999L).equals(dst.get(k3, PersistentDataType.LONG)), "unrelated key preserved when clear=false");

        // clear=true with empty compound MUST clear and mark dirty
        byte[] emptyBytes = new CraftPersistentDataContainer(reg).serializeToBytes();
        dst.dirty(false);
        dst.readFromBytes(emptyBytes, true);
        check(dst.isEmpty(), "clear=true emptied container");
        check(dst.dirty(), "DirtyCraftPersistentDataContainer marked dirty when cleared to empty");

        // Valid nested TAG_CONTAINER round-trip
        PersistentDataContainer nestedPdc = src.getAdapterContext().newPersistentDataContainer();
        NamespacedKey nestedKey = new NamespacedKey(this, "nested_key");
        nestedPdc.set(nestedKey, PersistentDataType.STRING, "inner-val");
        NamespacedKey containerKey = new NamespacedKey(this, "sub_container");
        src.set(containerKey, PersistentDataType.TAG_CONTAINER, nestedPdc);
        byte[] rawWithNested = src.serializeToBytes();
        dst.readFromBytes(rawWithNested, true);
        PersistentDataContainer decodedNested = dst.get(containerKey, PersistentDataType.TAG_CONTAINER);
        check(decodedNested != null && "inner-val".equals(decodedNested.get(nestedKey, PersistentDataType.STRING)),
                "nested TAG_CONTAINER round-trip failed");
        check(decodedNested.getKeys().contains(nestedKey), "nested getKeys works");

        // Transactional rollback on invalid key, shorthand key, empty key, nested bad key, or trailing bytes
        dst.readFromBytes(emptyBytes, true);
        dst.set(k3, PersistentDataType.LONG, 777L);
        dst.dirty(false);

        CompoundTag badNestedParent = new CompoundTag();
        CompoundTag badNestedChild = new CompoundTag();
        badNestedChild.putString("shorthand_no_namespace", "bad");
        badNestedParent.put(containerKey.toString(), badNestedChild);

        CompoundTag shorthandRoot = new CompoundTag();
        shorthandRoot.putString("shorthand_only", "bad");

        CompoundTag emptyKeyRoot = new CompoundTag();
        emptyKeyRoot.putString("", "bad");

        CompoundTag badKeyTag = new CompoundTag();
        badKeyTag.putString("INVALID KEY WITH SPACES!!!", "bad");

        for (CompoundTag invalidTag : List.of(badKeyTag, shorthandRoot, emptyKeyRoot, badNestedParent)) {
            ByteArrayOutputStream badBaos = new ByteArrayOutputStream();
            try (DataOutputStream dos = new DataOutputStream(badBaos)) {
                NbtIo.writeUnnamedTag(invalidTag, dos);
            }
            try {
                dst.readFromBytes(badBaos.toByteArray(), true);
                throw new AssertionError("invalid PDC keys must throw IOException: " + invalidTag);
            } catch (IOException expected) {
                // expected
            }
            check(Long.valueOf(777L).equals(dst.get(k3, PersistentDataType.LONG)) && !dst.dirty(),
                    "failed readFromBytes must not mutate state or dirty flag for " + invalidTag);
        }

        byte[] trailingPdc = Arrays.copyOf(raw, raw.length + 1);
        trailingPdc[raw.length] = 42;
        try {
            dst.readFromBytes(trailingPdc, true);
            throw new AssertionError("trailing PDC bytes must throw IOException");
        } catch (IOException expected) {
            // expected
        }
        check(Long.valueOf(777L).equals(dst.get(k3, PersistentDataType.LONG)),
                "trailing bytes failure preserved existing PDC state");
    }

    private void verifyWorldAndBrandHelpers() throws Exception {
        World overworld = Bukkit.getWorlds().get(0);
        World otherWorld = null;
        for (World w : Bukkit.getWorlds()) {
            if (!w.equals(overworld)) {
                otherWorld = w;
                break;
            }
        }
        check(otherWorld != null, "need second world for cross-world getEntity isolation test");

        int beforeEntities = overworld.getEntityCount();
        Pig pig = (Pig) overworld.spawnEntity(new Location(overworld, 8.5, 65.0, 8.5), EntityType.PIG);
        try {
            check(overworld.getEntity(pig.getUniqueId()) != null
                    && overworld.getEntity(pig.getUniqueId()).getUniqueId().equals(pig.getUniqueId()),
                    "World.getEntity(UUID) finds entity in same world");
            check(otherWorld.getEntity(pig.getUniqueId()) == null,
                    "World.getEntity(UUID) must not fall back across dimensions");
            check(overworld.getEntity(UUID.randomUUID()) == null, "unknown UUID returns null");
            check(overworld.getEntityCount() >= beforeEntities + 1, "getEntityCount incremented");
            check(overworld.getPlayerCount() == overworld.getPlayers().size(), "getPlayerCount matches");
        } finally {
            pig.remove();
        }

        // Dynamic view & simulation distance setters
        int origVd = overworld.getViewDistance();
        int origSd = overworld.getSimulationDistance();
        int targetVd = origVd == 8 ? 6 : 8;
        int targetSd = origSd == 6 ? 5 : 6;
        try {
            overworld.setViewDistance(targetVd);
            overworld.setSimulationDistance(targetSd);
            check(overworld.getViewDistance() == targetVd, "viewDistance updated to " + targetVd);
            check(((CraftWorld) overworld).getHandle().spigotConfig.viewDistance == targetVd, "spigotConfig.viewDistance synced");
            check(overworld.getSimulationDistance() == targetSd, "simulationDistance updated to " + targetSd);
            check(((CraftWorld) overworld).getHandle().spigotConfig.simulationDistance == targetSd, "spigotConfig.simulationDistance synced");

            try {
                overworld.setViewDistance(1);
                throw new AssertionError("viewDistance=1 must throw");
            } catch (IllegalArgumentException expected) {
                // expected
            }
            try {
                overworld.setSimulationDistance(33);
                throw new AssertionError("simulationDistance=33 must throw");
            } catch (IllegalArgumentException expected) {
                // expected
            }
            Throwable offThreadVd = CompletableFuture.supplyAsync(() -> {
                try {
                    overworld.setViewDistance(targetVd);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            }).join();
            check(offThreadVd instanceof IllegalStateException, "off-thread setViewDistance must throw IllegalStateException");
        } finally {
            overworld.setViewDistance(origVd);
            overworld.setSimulationDistance(origSd);
        }

        // Verify ServerCommonPacketListenerImpl brand decoding preserves readerIndex & bounds length
        Method decodeBrand = ServerCommonPacketListenerImpl.class.getDeclaredMethod("pillowDecodeBrand", ByteBuf.class);
        decodeBrand.setAccessible(true);
        ByteBuf rawBuf = Unpooled.buffer();
        try {
            new FriendlyByteBuf(rawBuf).writeUtf("fabric");
            int readerBefore = rawBuf.readerIndex();
            String decoded = (String) decodeBrand.invoke(null, rawBuf);
            check("fabric".equals(decoded), "decoded brand=" + decoded);
            check(rawBuf.readerIndex() == readerBefore, "brand decode must not mutate payload readerIndex");
        } finally {
            rawBuf.release();
        }

        ByteBuf overlong = Unpooled.buffer();
        try {
            new FriendlyByteBuf(overlong).writeUtf("x".repeat(300));
            String decoded = (String) decodeBrand.invoke(null, overlong);
            check(decoded == null, "overlong brand (>256) must be safely ignored, got " + decoded);
        } finally {
            overlong.release();
        }

        // Dispatch PlayerPostRespawnEvent and PlayerPickupExperienceEvent with real Bukkit EventManager
        org.bukkit.entity.Player proxyPlayer = (org.bukkit.entity.Player) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.entity.Player.class.getClassLoader(),
                new Class<?>[]{org.bukkit.entity.Player.class},
                (proxy, method, args) -> "getName".equals(method.getName()) ? "PillowProxy" : null
        );
        org.bukkit.entity.ExperienceOrb orb = (org.bukkit.entity.ExperienceOrb) overworld.spawnEntity(
                new Location(overworld, 12.5, 65.0, 12.5), EntityType.EXPERIENCE_ORB);
        try {
            AtomicBoolean respawnSeen = new AtomicBoolean(false);
            AtomicBoolean xpSeen = new AtomicBoolean(false);
            Listener dxPlayerListener = new Listener() {
                @EventHandler
                public void onPostRespawn(PlayerPostRespawnEvent e) {
                    Location snap = e.getRespawnedLocation();
                    snap.setX(-9999.0); // mutate returned copy to verify defensive clone
                    check(e.getRespawnedLocation().getX() == 10.0, "PlayerPostRespawnEvent must return defensive location copy");
                    check(e.isBedSpawn() && !e.isAnchorSpawn() && e.getRespawnReason() == PlayerRespawnEvent.RespawnReason.DEATH,
                            "PlayerPostRespawnEvent provenance flags");
                    respawnSeen.set(true);
                }

                @EventHandler
                public void onXpPickup(PlayerPickupExperienceEvent e) {
                    check(e.getExperienceOrb().equals(orb), "PlayerPickupExperienceEvent orb reference");
                    e.setCancelled(true);
                    xpSeen.set(true);
                }
            };
            Bukkit.getPluginManager().registerEvents(dxPlayerListener, this);
            try {
                Location inputLoc = new Location(overworld, 10.0, 64.0, 20.0, 90.0f, 0.0f);
                PlayerPostRespawnEvent prEvent = new PlayerPostRespawnEvent(
                        proxyPlayer, inputLoc, PlayerRespawnEvent.RespawnReason.DEATH, true, false);
                inputLoc.setX(12345.0); // mutate input after construction
                check(prEvent.callEvent() && respawnSeen.get(), "PlayerPostRespawnEvent dispatched via callEvent()");

                PlayerPickupExperienceEvent xpEvent = new PlayerPickupExperienceEvent(proxyPlayer, orb);
                check(!xpEvent.callEvent() && xpSeen.get() && xpEvent.isCancelled(),
                        "PlayerPickupExperienceEvent cancellation via callEvent()");
            } finally {
                HandlerList.unregisterAll(dxPlayerListener);
            }
        } finally {
            orb.remove();
        }
        check(PlayerPostRespawnEvent.getHandlerList() != PlayerPickupExperienceEvent.getHandlerList(),
                "distinct HandlerLists for player DX events");
        check(ServerTickStartEvent.getHandlerList() != ServerTickEndEvent.getHandlerList(),
                "distinct HandlerLists for server tick DX events");
    }

    private void verifyPillowPluginsCommand() {
        List<String> listOut = new ArrayList<>();
        CommandSender capturing = createCapturingSender(listOut);
        check(Bukkit.dispatchCommand(capturing, "pillow plugins"), "/pillow plugins dispatched");
        String listJoined = String.join("\n", listOut);
        check(listJoined.contains("VerifyDeveloperApi") && listJoined.contains("listeners="),
                "/pillow plugins summary output: " + listJoined);

        List<String> detailOut = new ArrayList<>();
        CommandSender detailSender = createCapturingSender(detailOut);
        check(Bukkit.dispatchCommand(detailSender, "pillow plugins VerifyDeveloperApi"), "/pillow plugins <name> dispatched");
        String detailJoined = String.join("\n", detailOut);
        check(detailJoined.contains("VerifyDeveloperApi") && detailJoined.contains("Loader:") && detailJoined.contains("Listeners:"),
                "/pillow plugins <name> detail output: " + detailJoined);
    }

    private static CommandSender createCapturingSender(List<String> messages) {
        CommandSender console = Bukkit.getConsoleSender();
        return (CommandSender) java.lang.reflect.Proxy.newProxyInstance(
                CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (proxy, method, args) -> {
                    if ("sendMessage".equals(method.getName()) && args != null && args.length >= 1) {
                        if (args[0] instanceof String s) {
                            messages.add(s);
                            return null;
                        }
                        if (args[0] instanceof String[] arr) {
                            messages.addAll(Arrays.asList(arr));
                            return null;
                        }
                    }
                    if ("hasPermission".equals(method.getName()) || "isOp".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    return method.invoke(console, args);
                }
        );
    }

    private void verifyTickEventsAndFinish() {
        final int registrationTick = Bukkit.getCurrentTick();
        List<Integer> startedTicks = new ArrayList<>();
        List<Integer> endedTicks = new ArrayList<>();
        AtomicInteger orderViolations = new AtomicInteger();
        AtomicInteger lastStarted = new AtomicInteger(-1);

        Listener tickListener = new Listener() {
            @EventHandler
            public void onTickStart(ServerTickStartEvent e) {
                int t = e.getTickNumber();
                if (!startedTicks.isEmpty() && t <= startedTicks.get(startedTicks.size() - 1)) {
                    orderViolations.incrementAndGet();
                }
                startedTicks.add(t);
                lastStarted.set(t);
            }

            @EventHandler
            public void onTickEnd(ServerTickEndEvent e) {
                int t = e.getTickNumber();
                if (t == registrationTick) {
                    // Registered mid-tick inside a scheduled task, after this tick's ServerTickStartEvent already fired.
                    return;
                }
                if (lastStarted.get() != t) {
                    orderViolations.incrementAndGet();
                }
                if (!Double.isFinite(e.getTickDuration()) || e.getTickDuration() < 0.0) {
                    orderViolations.incrementAndGet();
                }
                endedTicks.add(t);
            }
        };
        Bukkit.getPluginManager().registerEvents(tickListener, this);

        Bukkit.getScheduler().runTaskLater(this, () -> {
            HandlerList.unregisterAll(tickListener);
            try {
                check(startedTicks.size() >= 3, "expected >=3 ServerTickStartEvents, got " + startedTicks.size());
                check(endedTicks.size() >= 3, "expected >=3 ServerTickEndEvents, got " + endedTicks.size());
                check(orderViolations.get() == 0, "tick start/end ordering violations: " + orderViolations.get());
                check(ServerTickStartEvent.getHandlerList().getRegisteredListeners().length == 0,
                        "tick start handler list empty after unregister");
                check(ServerTickEndEvent.getHandlerList().getRegisteredListeners().length == 0,
                        "tick end handler list empty after unregister");

                verifiedShutdownStopping.set(true);
                getLogger().info("DEVELOPER_API_OK ticks=" + startedTicks.size()
                        + " features=" + PillowApi.getSupportedFeatures().size()
                        + " mc=" + Bukkit.getMinecraftVersion());
            } catch (Throwable t) {
                getLogger().severe("VerifyDeveloperApi tick check failed: " + t);
                t.printStackTrace();
            } finally {
                Bukkit.shutdown();
            }
        }, 4L);
    }
}
