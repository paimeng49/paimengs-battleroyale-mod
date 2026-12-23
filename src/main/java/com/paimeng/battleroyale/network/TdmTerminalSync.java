package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.game.mode.TdmTerminalPool;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.match.RoomManager;
import net.fabricmc.fabric.api.networking.v1.*;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.*;

public final class TdmTerminalSync {
    public static final ResourceLocation OPEN = new ResourceLocation("battleroyale", "tdm_terminal_open");
    public static final ResourceLocation PICK = new ResourceLocation("battleroyale", "tdm_terminal_pick");
    private record Session(com.paimeng.battleroyale.match.MatchRoom room, BlockPos pos, long nonce, int expires, List<List<ItemStack>> groups) {}
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    public static void register() {
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> SESSIONS.remove(handler.player.getUUID()));
        ServerPlayNetworking.registerGlobalReceiver(PICK, (server, player, handler, buf, sender) -> {
            if (buf.readableBytes() != 12) return;
            long nonce = buf.readLong();
            int index = buf.readInt();
            server.execute(() -> pick(player, nonce, index));
        });
    }

    private static boolean allowed(ServerPlayer player, BlockPos pos) {
        var room = RoomManager.at(player.level().dimension());
        return room != null && room.phase() == GamePhase.RUNNING && room.mode() instanceof TeamDeathmatch
                && RoomManager.with(room, () -> RoomManager.owns(player))
                && room.game().isJoined(player.getGameProfile().getName()) && player.isAlive() && !player.isSpectator()
                && pos.distToCenterSqr(player.getX(), player.getY(), player.getZ()) <= 36
                && player.serverLevel().getBlockState(pos).is(ModItems.TDM_TERMINAL_BLOCK);
    }

    public static void open(ServerPlayer player, BlockPos pos) {
        if (!allowed(player, pos)) { tell(player, "终端仅供正在参加团队竞技的玩家使用"); return; }
        if (!ServerPlayNetworking.canSend(player, OPEN)) return;
        var room = RoomManager.at(player.level().dimension());
        var pool = TdmTerminalPool.resolve(room.map);
        if (pool.fallback()) tell(player, "正在使用默认武器自选池");
        long nonce = player.getRandom().nextLong();
        SESSIONS.put(player.getUUID(), new Session(room, pos.immutable(), nonce, player.server.getTickCount() + 1200, pool.groups()));
        var buf = PacketByteBufs.create();
        buf.writeLong(nonce);
        buf.writeVarInt(pool.groups().size());
        for (var group : pool.groups()) {
            String label = String.join(" + ", group.stream().map(s -> s.getHoverName().getString() + " ×" + s.getCount()).toList());
            buf.writeUtf(label.substring(0, Math.min(256, label.length())), 256);
        }
        ServerPlayNetworking.send(player, OPEN, buf);
    }

    private static void pick(ServerPlayer player, long nonce, int index) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || session.nonce != nonce || index < 0 || index >= session.groups.size()) return;
        if (player.server.getTickCount() > session.expires || !allowed(player, session.pos)
                || session.room != RoomManager.at(player.level().dimension())) {
            SESSIONS.remove(player.getUUID());
            tell(player, "已离开终端或选择超时，请重新打开");
            return;
        }
        var inv = player.getInventory();
        var copy = inv.items.stream().map(ItemStack::copy).toArray(ItemStack[]::new);
        for (ItemStack configured : session.groups.get(index)) {
            int count = configured.getCount();
            for (int slot = 0; slot < copy.length && count > 0; slot++) {
                ItemStack stack = copy[slot];
                if (!stack.isEmpty() && ItemStack.isSameItemSameTags(stack, configured)) {
                    int add = Math.min(count, Math.max(0, Math.min(stack.getMaxStackSize(), inv.getMaxStackSize()) - stack.getCount()));
                    stack.grow(add);
                    count -= add;
                }
            }
            for (int slot = 0; slot < copy.length && count > 0; slot++) if (copy[slot].isEmpty()) {
                int add = Math.min(count, Math.min(configured.getMaxStackSize(), inv.getMaxStackSize()));
                copy[slot] = configured.copy();
                copy[slot].setCount(add);
                count -= add;
            }
            if (count > 0) { tell(player, "背包空间不足，未领取任何物品"); return; }
        }
        for (int slot = 0; slot < copy.length; slot++) inv.setItem(slot, copy[slot]);
        inv.setChanged();
        player.containerMenu.broadcastChanges();
        tell(player, "已免费领取整组物资");
    }

    private static void tell(ServerPlayer player, String message) {
        player.displayClientMessage(Component.literal(message), true);
    }
}
