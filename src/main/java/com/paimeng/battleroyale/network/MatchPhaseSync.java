package com.paimeng.battleroyale.network;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.GamePhase;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.resources.ResourceLocation;

/**
 * [MED-R241 模块一] 游戏阶段 S2C 通道（battleroyale:match_phase）。
 *
 * <p>GameManager 每次状态切换（transitionTo）由主类广播一次，包体只有一个
 * VarInt（{@link GamePhase} 序号）。客户端订阅方据此做本地清理——当前消费者：
 * <ul>
 *   <li>进入 WAITING（回大厅）/ ENDED（结算完毕）：{@code ClientPingState}
 *       彻底清空本局所有标点，杜绝跨局残留图标；</li>
 *   <li>进入 PREPARING（新一局开局）：同样兜底清一次，双保险。</li>
 * </ul>
 *
 * <p>包体格式：{@code phase VarInt}。越界序号解码为 null（脏包丢弃）。
 */
public final class MatchPhaseSync {

    public static final ResourceLocation CHANNEL_ID =
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "match_phase");

    private MatchPhaseSync() {
    }

    /** 广播给所有装了本模组的在线客户端（原版客户端不发包）。 */
    public static void broadcast(MinecraftServer server, GamePhase phase) {
        if (server == null || phase == null) {
            return;
        }
        FriendlyByteBuf buf = null;
        for (ServerPlayer player : RoomManager.players(server)) {
            if (!ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
                continue;
            }
            // 同一份字节各玩家独立拷贝：FriendlyByteBuf 是一次性读流。
            buf = encode(phase);
            ServerPlayNetworking.send(player, CHANNEL_ID, buf);
        }
    }

    private static FriendlyByteBuf encode(GamePhase phase) {
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(phase.ordinal());
        return buf;
    }

    /** 解码；脏包返回 null。 */
    public static GamePhase decode(FriendlyByteBuf buf) {
        try {
            int ordinal = buf.readVarInt();
            GamePhase[] values = GamePhase.values();
            if (ordinal < 0 || ordinal >= values.length) {
                return null;
            }
            return values[ordinal];
        } catch (RuntimeException e) {
            return null;
        }
    }
}
