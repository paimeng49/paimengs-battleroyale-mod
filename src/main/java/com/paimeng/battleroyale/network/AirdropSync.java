package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * [BR-AIRDROP-MARK] 空投落点标记的 S2C 同步（单通道三种指令）。
 *
 * <p>载荷：{@code action} 字节 + 指令字段——
 * <ul>
 *   <li>{@link #ACTION_ADD}：{@code (varint id, double x, double z)} ——
 *       服务端吐出空投实体的瞬间广播精确落点 X/Z；</li>
 *   <li>{@link #ACTION_REMOVE}：{@code (varint id)} —— 60 秒内箱子被舔光销毁，提前撤标；</li>
 *   <li>{@link #ACTION_CLEAR}：无字段 —— 对局结束 / 重置，全量清除。</li>
 * </ul>
 *
 * <p>60 秒自毁不需要服务端计时包：客户端 {@code ClientAirdropState} 收到 ADD 时
 * 记录本地 tick，超 1200 tick 自行丢弃；服务端台账只是同步做垃圾回收。
 * id 由服务端单调自增，同一局内绝不复用（重启后重置也无妨：客户端旧 id 早已过期）。
 */
public final class AirdropSync {

    /** S2C 落点标记通道名。 */
    public static final ResourceLocation CHANNEL_ID =
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "airdrop_marker");

    public static final int ACTION_ADD = 0;
    public static final int ACTION_REMOVE = 1;
    public static final int ACTION_CLEAR = 2;

    private AirdropSync() {
    }

    /** 解码后的不可变载荷（netty 线程读，拷进 record 后回主线程发布）。 */
    public record Payload(int action, int id, double x, double z) {
    }

    /** 服务端 → 单个玩家：登记一个落点标记（重连补发用）。 */
    public static void sendAdd(ServerPlayer player, int id, double x, double z) {
        if (player == null || !ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
            return;
        }
        if (!Double.isFinite(x) || !Double.isFinite(z)) {
            return; // 非法坐标绝不进地图
        }
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeByte(ACTION_ADD);
        buf.writeVarInt(id);
        buf.writeDouble(x);
        buf.writeDouble(z);
        ServerPlayNetworking.send(player, CHANNEL_ID, buf);
    }

    /** 服务端 → 维度内全部玩家（含观战）：广播新落点标记。 */
    public static void broadcastAdd(ServerLevel world, int id, double x, double z) {
        if (world == null) {
            return;
        }
        for (ServerPlayer player : world.getPlayers(p -> true)) {
            sendAdd(player, id, x, z);
        }
    }

    /** 服务端 → 维度内全部玩家：撤掉指定标记。 */
    public static void broadcastRemove(ServerLevel world, int id) {
        if (world == null) {
            return;
        }
        for (ServerPlayer player : world.getPlayers(p -> true)) {
            if (!ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
                continue;
            }
            FriendlyByteBuf buf = PacketByteBufs.create();
            buf.writeByte(ACTION_REMOVE);
            buf.writeVarInt(id);
            ServerPlayNetworking.send(player, CHANNEL_ID, buf);
        }
    }

    /** 服务端 → 维度内全部玩家：清空所有落点标记（对局结束 / 重置）。 */
    public static void broadcastClear(ServerLevel world) {
        if (world == null) {
            return;
        }
        for (ServerPlayer player : world.getPlayers(p -> true)) {
            if (!ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
                continue;
            }
            FriendlyByteBuf buf = PacketByteBufs.create();
            buf.writeByte(ACTION_CLEAR);
            ServerPlayNetworking.send(player, CHANNEL_ID, buf);
        }
    }

    /** 客户端解码（字段顺序必须与 send 侧逐字节一致）。 */
    public static Payload decode(FriendlyByteBuf buf) {
        int action = buf.readByte();
        if (action == ACTION_ADD) {
            return new Payload(action, buf.readVarInt(), buf.readDouble(), buf.readDouble());
        }
        if (action == ACTION_REMOVE) {
            return new Payload(action, buf.readVarInt(), 0.0, 0.0);
        }
        return new Payload(ACTION_CLEAR, 0, 0.0, 0.0);
    }
}
