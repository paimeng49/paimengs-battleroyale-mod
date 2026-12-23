package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.resources.ResourceLocation;

/**
 * [MED-R241 模块二] 打药状态机同步通道（服务端权威、客户端只画本地进度条）。
 *
 * <ul>
 *   <li>{@code battleroyale:med_state}（S2C，只发给打药者本人）：
 *       <pre>
 *       op VarInt = 1 开始：op | totalTicks VarInt | 物品名 Component
 *       op VarInt = 2 结束：op | reason VarInt（0 完成 / 1 打断）
 *       </pre>
 *       客户端收到 op=1 起条、op=2 收条；进度由客户端自己按 tick 走，
 *       服务端不再逐 tick 发包。</li>
 *   <li>{@code battleroyale:med_abort}（C2S）：客户端检测到<b>跳跃 / 切物品</b>
 *       后主动请求打断，包体只有一个 reason VarInt（0 跳跃 / 1 切物品）。
 *       服务端只认「该玩家当前确实在打药」，其他一律丢弃——伪造打断包
 *       只会取消自己的读条，没有作弊收益。</li>
 * </ul>
 */
public final class MedicationSync {

    /** S2C 通道名：打药开始 / 结束。 */
    public static final ResourceLocation STATE_CHANNEL =
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "med_state");

    /** C2S 通道名：客户端请求打断（跳跃 / 切物品）。 */
    public static final ResourceLocation ABORT_CHANNEL =
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "med_abort");

    /** 结束原因：进度条走满结算完成。 */
    public static final int REASON_COMPLETE = 0;
    /** 结束原因：被打断（受伤不会走到这里——受伤不打断是本设计的明确规则）。 */
    public static final int REASON_ABORT = 1;

    /** 客户端打断请求原因。 */
    public static final int ABORT_JUMP = 0;
    public static final int ABORT_SWITCH = 1;

    /**
     * [REVIVE-R246] 起条模式：同一条 med_state 通道现在也承载自救器 / 队友救援的
     * 进度条，客户端按模式决定本地拦截规则——
     * <ul>
     *   <li>{@code MODE_MED}：普通打药，跳跃 / 切物品都打断（客户端上报 + 服务端兜底）；</li>
     *   <li>{@code MODE_SELF_REVIVE}：倒地自救，规则与打药一致（跳跃 / 切物品打断）；</li>
     *   <li>{@code MODE_RESCUE_RESCUER}：救援者视角，只有切物品打断
     *       （松 Shift / 距离超限由服务端权威判定，客户端不猜）；</li>
     *   <li>{@code MODE_RESCUE_VICTIM}：被救者视角，纯展示条——被救者的跳跃 /
     *       切物品<b>不影响</b>救援进度，客户端不上报打断也不本地收条，
     *       避免误伤救援者那条读条。</li>
     * </ul>
     */
    public static final int MODE_MED = 0;
    public static final int MODE_SELF_REVIVE = 1;
    public static final int MODE_RESCUE_RESCUER = 2;
    public static final int MODE_RESCUE_VICTIM = 3;

    private MedicationSync() {
    }

    /** 解码结果：start=true 时带 totalTicks / label / mode；start=false 时带 reason。 */
    public record State(boolean start, int totalTicks, Component label, int mode, int reason) {
    }

    /** 服务端：广播「开始一条读条」给这名玩家（打药 / 自救 / 救援双方共用）。 */
    public static void sendStart(ServerPlayer player, int totalTicks, Component label, int mode) {
        if (player == null || !ServerPlayNetworking.canSend(player, STATE_CHANNEL)) {
            return;
        }
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(1);
        buf.writeVarInt(Math.max(1, totalTicks));
        buf.writeComponent(label == null ? Component.empty() : label);
        buf.writeVarInt(mode);
        ServerPlayNetworking.send(player, STATE_CHANNEL, buf);
    }

    /** 服务端：广播「打药结束（完成或打断）」给打药者本人。 */
    public static void sendStop(ServerPlayer player, int reason) {
        if (player == null || !ServerPlayNetworking.canSend(player, STATE_CHANNEL)) {
            return;
        }
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(2);
        buf.writeVarInt(reason);
        ServerPlayNetworking.send(player, STATE_CHANNEL, buf);
    }

    /** 客户端：请求打断（在主线程调用；payload 只带原因）。 */
    public static void sendAbortRequest(int reason) {
        if (!net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.canSend(ABORT_CHANNEL)) {
            return;
        }
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(reason);
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(ABORT_CHANNEL, buf);
    }

    /** 客户端收包解码；脏包返回 null。 */
    public static State decode(FriendlyByteBuf buf) {
        try {
            int op = buf.readVarInt();
            if (op == 1) {
                int totalTicks = buf.readVarInt();
                Component label = buf.readComponent();
                int mode = buf.readVarInt();
                if (totalTicks <= 0 || totalTicks > 20 * 600 || mode < 0 || mode > MODE_RESCUE_VICTIM) {
                    return null;
                }
                return new State(true, totalTicks, label, mode, 0);
            }
            if (op == 2) {
                return new State(false, 0, null, 0, buf.readVarInt());
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 服务端解码 C2S 打断原因；脏包返回 -1。 */
    public static int decodeAbortReason(FriendlyByteBuf buf) {
        try {
            int reason = buf.readVarInt();
            return (reason == ABORT_JUMP || reason == ABORT_SWITCH) ? reason : -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
