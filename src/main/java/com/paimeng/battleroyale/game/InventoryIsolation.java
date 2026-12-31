package com.paimeng.battleroyale.game;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.util.BrText;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.HashMap;

/**
 * [BR-INVISO] 背包隔离仓：玩家进游戏维度（br join 落岛 / 开局传送）时把原背包
 * 整份存进隔离仓并清空身上，退出对局（结算 / br leave / 掉线判逃回大厅 / 关服送出）
 * 时清掉局内捡的一切、按<b>原槽位</b>原样返还。
 *
 * <p><b>数据结构</b>：{@code Map<UUID, SavedInventory>}；SavedInventory 按
 * 主背包 36 格 + 护甲 4 格 + 副手 1 格三个数组存 {@code stack.copy()} 深拷贝，
 * 与玩家当前背包完全脱钩（之后局内怎么改都不影响存档）。
 *
 * <p><b>防重复发放（刷物品）三原则</b>：
 * <ol>
 *   <li>保存只认第一次：进局时仓里已有记录（等待落岛 + 开局二次传送同一人）
 *       绝不覆盖旧档，只做"清空当前"；</li>
 *   <li>仅在服务端背包写入成功后销账；失败保留原快照，发包失败只重试同步；</li>
 *   <li>返还前先清空玩家当前背包，局内物品只清不落（随维度卸载一起消失）。</li>
 * </ol>
 *
 * <p><b>极端异常兜底</b>（对应需求 4）：
 * <ul>
 *   <li>局内掉线且没重连：记录留在仓里，游戏结束不删；他<b>下次登录落在主世界</b>
 *       （大厅）时由 {@link #onLogin} 当场返还；</li>
 *   <li>局内掉线又重连、人直接落回游戏维度（还在局内）：{@link #onLogin} 检测到
 *       落点是游戏维度或对局未结束，绝不发第二份；之后随统一结算 / leave 返还；</li>
 *   <li>关服 / 单人退出到标题：所有台账实时序列化到
 *       {@code <存档根>/battleroyale_data/inventory_isolation.dat}，下次开服
 *       {@link #load} 原样恢复——就算人没来得及回大厅服务器就关了，物品也不丢。</li>
 * </ul>
 *
 * <p>线程模型：台账由当前服务器实例持有，全部入口在服务端主线程。
 */
public final class InventoryIsolation {

    public interface Owner {
        InventoryIsolation battleroyale$getInventoryIsolation();
    }

    public static InventoryIsolation get(MinecraftServer server) {
        return ((Owner) server).battleroyale$getInventoryIsolation();
    }

    private static final int MAIN_SIZE = 36;
    private static final int ARMOR_SIZE = 4;
    private static final int OFFHAND_SIZE = 1;
    private static final String SAVE_DIR = "battleroyale_data";
    private static final String SAVE_FILE = "inventory_isolation.dat";

    /** UUID → 进局前的原背包快照。 */
    private final Map<UUID, SavedInventory> saved = new HashMap<>();
    /** 已返还，只需发包；这里不保存任何物品。 */
    private final Map<UUID, Integer> pendingSync = new HashMap<>();
    private final Map<UUID, Integer> restoreRetry = new HashMap<>();
    private final Map<String, Integer> nextWarning = new HashMap<>();

    // ==================================================================
    // 进局：保存 + 清空（传送前调用）
    // ==================================================================

    /**
     * 开局传送 / br join 落岛进游戏维度前调用（{@code GameWorldManager.teleportTo}
     * 的 match 分支）：第一次进局把原背包深拷贝入仓，随后无条件清空当前背包。
     * 同一个人被二次传送（等待落岛 → 开局再传）不会覆盖第一份快照。
     */
    public void onEnterMatch(ServerPlayer player) {
        UUID id = player.getUUID();
        if (!GameWorldManager.isGameWorld(player.level().dimension()) && saved.containsKey(id)) {
            recover(player, "再次入房前");
            if (saved.containsKey(id)) throw new IllegalStateException("原背包尚未恢复，暂不能进入房间");
        }
        pendingSync.remove(id);
        try {
            Inventory inv = player.getInventory();
            boolean fresh = !saved.containsKey(id);
            if (fresh && player.containerMenu != player.inventoryMenu) player.closeContainer();
            if (fresh) {
                // 光标上可能挂着正拖着的东西（原版容器界面没关）：先收进主背包再拍快照，
                // 否则这件会在下面的清空里无声消失。
                ItemStack carried = player.inventoryMenu.getCarried();
                if (!carried.isEmpty()) {
                    player.inventoryMenu.setCarried(ItemStack.EMPTY);
                    inv.add(carried);
                    // 背包已满时，剩余物品留在进房前的地面，不随局内清空消失。
                    if (!carried.isEmpty()) player.drop(carried, false);
                }
                SavedInventory snapshot = SavedInventory.capture(inv);
                snapshot.selected = inv.selected;
                saved.put(id, snapshot);
                flush(player.getServer());
                BattleRoyaleMod.LOGGER.debug("[BR-INVISO] 玩家 {} 已完成进局背包隔离",
                        player.getGameProfile().getName());
            }
            wipeCurrent(player);
        } catch (RuntimeException e) {
            warn(player, "进局隔离失败", e);
            throw e;
        }
    }

    // ==================================================================
    // 退局：清局内 + 返还（传送出游戏维度后调用）
    // ==================================================================

    public void onLeaveMatch(ServerPlayer player) {
        recover(player, "离局");
    }

    public void onLogin(ServerPlayer player) {
        recover(player, "登录");
    }

    public void onDisconnect(ServerPlayer player) {
        // 只取消旧连接的补发。未返还的物品继续保留，等玩家回到大厅。
        pendingSync.remove(player.getUUID());
        restoreRetry.remove(player.getUUID());
    }

    /** 不读取当前房间上下文：大厅里的玩家可能已经被移出参赛名单。 */
    public void tick(MinecraftServer server) {
        if (saved.isEmpty() && pendingSync.isEmpty()) return;
        int now = server.getTickCount();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            try {
                if (!canReturn(player)) continue;
                if (saved.containsKey(id)) recover(player, "落地兜底");
                Integer syncAt = pendingSync.get(id);
                if (syncAt != null && now - syncAt >= 0) {
                    if (sync(player, true)) {
                        pendingSync.remove(id);
                        logInventory(player, "落地补发", "服务端复读");
                    } else pendingSync.put(id, now + 20);
                }
            } catch (RuntimeException | LinkageError e) {
                warn(player, "落地检查失败", e);
            }
        }
    }

    private static boolean canReturn(ServerPlayer player) {
        return player.getServer() != null && player.isAlive() && !player.isRemoved()
                && !GameWorldManager.isGameWorld(player.level().dimension())
                && player.connection != null && player.connection.isAcceptingMessages();
    }

    private void recover(ServerPlayer player, String source) {
        UUID id = player.getUUID();
        SavedInventory snapshot = saved.get(id);
        if (snapshot == null || !canReturn(player)) return;
        int now = player.getServer().getTickCount();
        Integer retryAt = restoreRetry.get(id);
        if (retryAt != null && now - retryAt < 0) return;
        Inventory inv = player.getInventory();
        try {
            // 先把所有槽位复制完再动实时背包。失败重试使用原快照，而非已交给玩家的物品对象。
            SavedInventory replacement = snapshot.copy();
            if (retryAt == null) logInventory(player, source, "返还前");
            if (player.containerMenu != player.inventoryMenu) {
                player.containerMenu.setCarried(ItemStack.EMPTY);
                try {
                    player.closeContainer();
                } catch (RuntimeException | LinkageError e) {
                    warn(player, "关闭局内容器异常，继续返还背包", e);
                }
            }
            SavedInventory previous = SavedInventory.capture(inv);
            ItemStack previousCarried = player.inventoryMenu.getCarried().copy();
            int previousSelected = inv.selected;
            try {
                clearSlots(player);
                restore(inv, replacement);
                inv.selected = replacement.selected == null ? 0 : replacement.selected;
                inv.setChanged();
            } catch (RuntimeException | LinkageError e) {
                try {
                    restore(inv, previous);
                    inv.selected = previousSelected;
                    player.inventoryMenu.setCarried(previousCarried);
                    inv.setChanged();
                } catch (RuntimeException | LinkageError rollback) {
                    if (rollback != e) e.addSuppressed(rollback);
                }
                throw e;
            }
        } catch (RuntimeException | LinkageError e) {
            restoreRetry.put(id, now + 20);
            warn(player, "服务端返还失败，保留原快照", e);
            return;
        }

        // 提交以后同步或提示失败都不再挂回物品快照。下一 tick 用实时背包再发一遍，
        // 避免切世界或登录初始化期间的菜单刷新盖掉第一次发包。
        saved.remove(id);
        restoreRetry.remove(id);
        pendingSync.put(id, now + 1);
        flush(player.getServer());
        logInventory(player, source, "返还后");
        sync(player, false);
        try {
            player.displayClientMessage(BrText.of("背包隔离：局内物品已留下，原背包已按原槽位返还。"), false);
        } catch (RuntimeException | LinkageError e) {
            warn(player, "返还提示发送失败", e);
        }
    }

    private boolean sync(ServerPlayer player, boolean afterLanding) {
        try {
            Inventory inv = player.getInventory();
            player.inventoryMenu.broadcastFullState();
            player.connection.send(new ClientboundSetCarriedItemPacket(inv.selected));
            if (afterLanding) {
                // 不靠客户端菜单状态应用槽位。只发此刻的实时物品，绝不再从快照写入。
                for (int slot = 0; slot < inv.getContainerSize(); slot++) {
                    player.connection.send(new ClientboundContainerSetSlotPacket(
                            ClientboundContainerSetSlotPacket.PLAYER_INVENTORY, 0, slot, inv.getItem(slot)));
                }
            }
            if (player.containerMenu != player.inventoryMenu) player.containerMenu.broadcastFullState();
            BattleRoyaleMod.LOGGER.info("[BR-INVISO] 玩家 {} 已调用背包全量和手持槽同步，额外直发槽位：{}",
                    player.getGameProfile().getName(), afterLanding ? inv.getContainerSize() : 0);
            return true;
        } catch (RuntimeException | LinkageError e) {
            warn(player, "客户端同步失败，只重试发包", e);
            return false;
        }
    }

    private static void logInventory(ServerPlayer player, String source, String stage) {
        Inventory inv = player.getInventory();
        List<String> slots = new ArrayList<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) slots.add(i + "=" + BuiltInRegistries.ITEM.getKey(stack.getItem()) + "×" + stack.getCount());
        }
        BattleRoyaleMod.LOGGER.info("[BR-INVISO] 玩家 {} 在 {}（{}）{}：槽位 {}，手持槽 {}",
                player.getGameProfile().getName(), player.level().dimension().location(), source, stage, slots, inv.selected);
    }

    /** 同一故障类别每台服务器最多每十秒记录一次堆栈。 */
    public void warn(ServerPlayer player, String stage, Throwable error) {
        int now = player.getServer().getTickCount();
        Integer next = nextWarning.get(stage);
        if (next != null && now - next < 0) return;
        nextWarning.put(stage, now + 200);
        BattleRoyaleMod.LOGGER.warn("[BR-INVISO] 玩家 {} 在 {}：{}", player.getGameProfile().getName(),
                player.level().dimension().location(), stage, error);
    }

    /** 是否还压着某人的原背包（诊断 / 测试用）。 */
    public boolean hasSaved(UUID playerId) {
        return playerId != null && saved.containsKey(playerId);
    }

    /**
     * 关服 / 单人退出到标题：最终台账落盘后清空内存——账是跟着存档走的，
     * 同一 JVM 换存档再进时由 {@link #load} 按该存档目录下的文件重新恢复，
     * 绝不把 A 档的欠账带进 B 档（跨存档复制物品）。
     */
    public void onServerStopping(MinecraftServer server) {
        flush(server);
        saved.clear();
        pendingSync.clear();
        restoreRetry.clear();
        nextWarning.clear();
    }

    // ==================================================================
    // 落盘持久化（关服 / 崩溃也不丢档的最后一道保险）
    // ==================================================================

    /** 开服 createLevels 完成后调用：把上一个会话没结清的隔离仓台账读回内存。 */
    public void load(MinecraftServer server) {
        if (server == null) {
            return;
        }
        Path file = saveFile(server);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            CompoundTag root = NbtIo.readCompressed(in);
            ListTag players = root.getList("players", CompoundTag.TAG_COMPOUND);
            int loaded = 0;
            for (int i = 0; i < players.size(); i++) {
                CompoundTag entry = players.getCompound(i);
                if (!entry.hasUUID("id")) {
                    continue;
                }
                UUID id = entry.getUUID("id");
                SavedInventory snapshot = new SavedInventory();
                String selectedKey = entry.contains("selected") ? "selected" : "assaultSelected";
                if (entry.contains(selectedKey)) {
                    snapshot.selected = Math.max(0, Math.min(8, entry.getInt(selectedKey)));
                }
                readSlots(entry.getList("main", CompoundTag.TAG_COMPOUND), snapshot.main);
                readSlots(entry.getList("armor", CompoundTag.TAG_COMPOUND), snapshot.armor);
                readSlots(entry.getList("offhand", CompoundTag.TAG_COMPOUND), snapshot.offhand);
                saved.put(id, snapshot);
                loaded++;
            }
            if (loaded > 0) {
                BattleRoyaleMod.LOGGER.info("[BR-INVISO] 已从磁盘恢复 {} 份未返还的原背包（{}）",
                        loaded, file);
            }
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.error("[BR-INVISO] 读取隔离仓台账失败（按空仓继续，不影响开服）", t);
        }
    }

    /** 台账有任何增减就实时落盘；文件很小（几 KB），主线程同步写可接受。 */
    private void flush(MinecraftServer server) {
        if (server == null) {
            return; // 单人退出到标题的最后一次 flush 可能已无 server 引用：磁盘上是上一次变更的快照，可接受
        }
        try {
            Path file = saveFile(server);
            Files.createDirectories(file.getParent());
            CompoundTag root = new CompoundTag();
            ListTag players = new ListTag();
            for (Map.Entry<UUID, SavedInventory> e : saved.entrySet()) {
                CompoundTag entry = new CompoundTag();
                entry.putUUID("id", e.getKey());
                if (e.getValue().selected != null) entry.putInt("selected", e.getValue().selected);
                entry.put("main", writeSlots(e.getValue().main));
                entry.put("armor", writeSlots(e.getValue().armor));
                entry.put("offhand", writeSlots(e.getValue().offhand));
                players.add(entry);
            }
            root.put("players", players);
            try (OutputStream out = Files.newOutputStream(file)) {
                NbtIo.writeCompressed(root, out);
            }
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.error("[BR-INVISO] 隔离仓台账落盘失败（内存记录仍在，登录后仍可返还）", t);
        }
    }

    private static Path saveFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(SAVE_DIR).resolve(SAVE_FILE);
    }

    // ==================================================================
    // 内部工具
    // ==================================================================

    /** 清空玩家当前一切随身物品：主背包、护甲、副手、光标（局内物品按需求直接丢弃）。 */
    private static void wipeCurrent(ServerPlayer player) {
        clearSlots(player);
        player.inventoryMenu.broadcastChanges();
    }

    private static void clearSlots(ServerPlayer player) {
        Inventory inv = player.getInventory();
        inv.clearContent();
        player.inventoryMenu.setCarried(ItemStack.EMPTY);
        inv.selected = 0;
    }

    /** 把快照按原槽位写回玩家背包（列表长度不定时先补齐 EMPTY，防原版按定长下标访问越界）。 */
    private static void restore(Inventory inv, SavedInventory snapshot) {
        restoreList(inv.items, snapshot.main);
        restoreList(inv.armor, snapshot.armor);
        restoreList(inv.offhand, snapshot.offhand);
    }

    private static void restoreList(List<ItemStack> target, ItemStack[] source) {
        while (target.size() < source.length) {
            target.add(ItemStack.EMPTY);
        }
        for (int i = 0; i < source.length; i++) {
            target.set(i, source[i]);
        }
    }

    // ------------------------------------------------------------------
    // NBT 序列化（只用最稳定的 API：Registry 键名 + Count + tag，
    // 不依赖 ItemStack#save 这类跨小版本会漂移的方法）
    // ------------------------------------------------------------------

    private static ListTag writeSlots(ItemStack[] stacks) {
        ListTag list = new ListTag();
        for (int i = 0; i < stacks.length; i++) {
            ItemStack stack = stacks[i];
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            CompoundTag t = new CompoundTag();
            t.putByte("Slot", (byte) i);
            t.putString("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
            t.putByte("Count", (byte) Math.min(127, stack.getCount()));
            CompoundTag data = stack.getTag();
            if (data != null) {
                t.put("tag", data.copy());
            }
            list.add(t);
        }
        return list;
    }

    private static void readSlots(ListTag list, ItemStack[] into) {
        for (int i = 0; i < into.length; i++) {
            into[i] = ItemStack.EMPTY;
        }
        for (int i = 0; i < list.size(); i++) {
            CompoundTag t = list.getCompound(i);
            int slot = t.getByte("Slot") & 0xFF;
            if (slot >= into.length) {
                continue;
            }
            into[slot] = readStack(t);
        }
    }

    private static ItemStack readStack(CompoundTag t) {
        ResourceLocation id = ResourceLocation.tryParse(t.getString("id"));
        if (id == null) {
            return ItemStack.EMPTY;
        }
        Optional<Item> item = BuiltInRegistries.ITEM.getOptional(id);
        if (item.isEmpty()) {
            BattleRoyaleMod.LOGGER.warn("[BR-INVISO] 隔离仓里的物品 {} 在当前模组列表里不存在，返还时跳过", id);
            return ItemStack.EMPTY;
        }
        ItemStack stack = new ItemStack(item.get(), Math.max(0, t.getByte("Count")));
        if (t.contains("tag", CompoundTag.TAG_COMPOUND)) {
            stack.setTag(t.getCompound("tag"));
        }
        return stack;
    }

    // ------------------------------------------------------------------

    /** 一名玩家的进局前背包快照：三段定长数组，全部是深拷贝。 */
    private static final class SavedInventory {
        // 老版本的非攻防快照没有记录手持槽。
        Integer selected;
        final ItemStack[] main = new ItemStack[MAIN_SIZE];
        final ItemStack[] armor = new ItemStack[ARMOR_SIZE];
        final ItemStack[] offhand = new ItemStack[OFFHAND_SIZE];

        SavedInventory() {
            fillEmpty(main);
            fillEmpty(armor);
            fillEmpty(offhand);
        }

        static SavedInventory capture(Inventory inv) {
            SavedInventory snapshot = new SavedInventory();
            copyInto(inv.items, snapshot.main);
            copyInto(inv.armor, snapshot.armor);
            copyInto(inv.offhand, snapshot.offhand);
            return snapshot;
        }

        SavedInventory copy() {
            SavedInventory copy = new SavedInventory();
            copy.selected = selected;
            copyInto(List.of(main), copy.main);
            copyInto(List.of(armor), copy.armor);
            copyInto(List.of(offhand), copy.offhand);
            return copy;
        }

        private static void fillEmpty(ItemStack[] stacks) {
            for (int i = 0; i < stacks.length; i++) {
                stacks[i] = ItemStack.EMPTY;
            }
        }

        private static void copyInto(List<ItemStack> source, ItemStack[] target) {
            int n = Math.min(source.size(), target.length);
            for (int i = 0; i < n; i++) {
                ItemStack stack = source.get(i);
                target[i] = stack == null ? ItemStack.EMPTY : stack.copy();
            }
        }
    }
}
