package com.paimeng.battleroyale.network;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.zone.RedZoneManager;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

/**
 * [BR-REDZONE 模块三] 轰炸区状态 S2C 同步（battleroyale:redzone）。
 *
 * <p>载荷只带渲染与本地过期需要的字段：
 * {@code (dimensionId, active, centerX, centerZ, radius, remainingSeconds)}。
 *
 * <p>发送节奏（{@link #tick}，挂 END_SERVER_TICK）：
 * <ul>
 *   <li>有轰炸运行时的维度：每 20 tick 广播一次当前状态（剩余秒数逐秒变化）；
 *       轰炸开始 / 结束瞬间由 RedZoneManager 当场补发 active / idle，不等兜底；</li>
 *   <li>没有运行时的维度（局末 / 主城）：<b>不发包</b>——客户端
 *       {@code ClientRedZoneState} 按剩余秒数本地过期自清 + 维度比对保险，
 *       主城永远不会残留红圈幻影。</li>
 * </ul>
 *
 * <p>只发装了本模组的客户端（{@code canSend}），原版客户端不会因缺通道被踢。
 */
public final class RedZoneSync {

    public static final ResourceLocation CHANNEL_ID =
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "redzone");

    /** 解码后的不可变载荷（netty 线程读，回主线程再发布）。 */
    public record Payload(String dimensionId, boolean active,
                          double centerX, double centerZ, double radius, int remainingSeconds) {
    }

    private RedZoneSync() {
    }

    // ------------------------------------------------------------------
    // 服务端 → 客户端
    // ------------------------------------------------------------------

    /** 挂 END_SERVER_TICK：每 20 tick 把各维度轰炸状态推给该维度玩家（剩余秒数逐秒变化即可）。 */


    public static void tick(MinecraftServer server) {
        if (server == null || !RedZoneManager.current().anyActive()) {
            RoomManager.current().throttle = 0;
            return;
        }
        if (++RoomManager.current().throttle < 20) {
            return;
        }
        RoomManager.current().throttle = 0;
        for (RedZoneManager.RedZoneRuntime runtime : RedZoneManager.current().runtimes()) {
            ServerLevel world = server.getLevel(runtime.dimensionKey());
            if (world != null) {
                sendSnapshot(world, runtime);
            }
        }
    }

    /** 轰炸开始瞬间：立刻推 active 快照（红圈与第一轮炸弹同帧出现）。 */
    public static void broadcastActive(MinecraftServer server, ResourceKey<Level> dimension) {
        if (server == null) {
            return;
        }
        RedZoneManager.RedZoneRuntime runtime = runtimeFor(dimension);
        ServerLevel world = server.getLevel(dimension);
        if (runtime != null && world != null) {
            sendSnapshot(world, runtime);
        }
    }

    /** 一轮轰炸结束：该维度补发 IDLE，客户端红圈当场消失。 */
    public static void broadcastIdle(ServerLevel world) {
        if (world == null) {
            return;
        }
        String dim = world.dimension().location().toString();
        for (ServerPlayer player : world.getPlayers(p -> true)) {
            sendIdle(player, dim);
        }
    }

    /** 对局收尾 / stop：给所有在线玩家各发一发 IDLE（不管在哪个维度）。 */
    public static void broadcastIdleAll(MinecraftServer server) {
        if (server == null) {
            return;
        }
        for (ServerPlayer player : RoomManager.players(server)) {
            sendIdle(player, player.level().dimension().location().toString());
        }
    }

    /** 进服补发：玩家所在维度正在轰炸时立刻让他看到红圈，否则一发 IDLE。 */
    public static void sendOnJoin(ServerPlayer player) {
        if (player == null) {
            return;
        }
        String dim = player.level().dimension().location().toString();
        RedZoneManager.RedZoneRuntime runtime = runtimeFor(player.level().dimension());
        if (runtime == null) {
            sendIdle(player, dim);
            return;
        }
        if (ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
            ServerPlayNetworking.send(player, CHANNEL_ID, encode(runtime, dim));
        }
    }

    private static RedZoneManager.RedZoneRuntime runtimeFor(ResourceKey<Level> dimension) {
        for (RedZoneManager.RedZoneRuntime runtime : RedZoneManager.current().runtimes()) {
            if (runtime.dimensionKey().equals(dimension)) {
                return runtime;
            }
        }
        return null;
    }

    private static void sendSnapshot(ServerLevel world, RedZoneManager.RedZoneRuntime runtime) {
        String dim = world.dimension().location().toString();
        for (ServerPlayer player : world.getPlayers(p -> true)) {
            if (!ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
                continue;
            }
            ServerPlayNetworking.send(player, CHANNEL_ID, encode(runtime, dim));
        }
    }

    private static FriendlyByteBuf encode(RedZoneManager.RedZoneRuntime runtime, String dim) {
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeUtf(dim, 192);
        buf.writeBoolean(runtime.active());
        buf.writeDouble(runtime.centerX());
        buf.writeDouble(runtime.centerZ());
        buf.writeDouble(runtime.radius());
        buf.writeVarInt(Math.max(0, Math.min(65535, runtime.remainingSeconds())));
        return buf;
    }

    private static void sendIdle(ServerPlayer player, String dim) {
        if (player == null || !ServerPlayNetworking.canSend(player, CHANNEL_ID)) {
            return;
        }
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeUtf(dim == null ? "" : dim, 192);
        buf.writeBoolean(false);
        buf.writeDouble(0.0);
        buf.writeDouble(0.0);
        buf.writeDouble(0.0);
        buf.writeVarInt(0);
        ServerPlayNetworking.send(player, CHANNEL_ID, buf);
    }

    // ------------------------------------------------------------------
    // 客户端解码（字段顺序与 encode 逐字节一致；坏包按 IDLE 处理）
    // ------------------------------------------------------------------

    public static Payload decode(FriendlyByteBuf buf) {
        try {
            String dim = buf.readUtf(192);
            boolean active = buf.readBoolean();
            double x = buf.readDouble();
            double z = buf.readDouble();
            double radius = buf.readDouble();
            int remaining = buf.readVarInt();
            if (!Double.isFinite(x) || !Double.isFinite(z) || radius <= 0.0) {
                return new Payload(dim, false, 0.0, 0.0, 0.0, 0);
            }
            return new Payload(dim, active, x, z, radius, remaining);
        } catch (Throwable t) {
            return new Payload("", false, 0.0, 0.0, 0.0, 0);
        }
    }
}
