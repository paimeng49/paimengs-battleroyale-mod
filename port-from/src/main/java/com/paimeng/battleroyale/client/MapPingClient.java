package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.network.PingSync;
import com.paimeng.battleroyale.team.PingType;
import com.paimeng.battleroyale.util.BrText;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 地图点击标点入口（全屏地图 & HUD 小地图共用）。
 *
 * <p>需求写死的规则：
 * <ul>
 *   <li>类型恒为 {@link PingType#WAYPOINT}（普通标点）——点击地图永远发不出
 *       "发现敌人"，标敌人必须按 V 键双击；</li>
 *   <li>Y 轴强制取当前地形高度（{@code MOTION_BLOCKING}），点击远处区块没加载时
 *       回退海平面，绝不把 NaN / 玩家悬空高度发出去；</li>
 *   <li>包里带 {@code fromMap} 标志：服务端据此豁免 128 格距离校验（地图标点
 *       本来就要能点全图），但仍做维度、冷却和脏数据检查，并再次强制 WAYPOINT。</li>
 * </ul>
 *
 * <p>发送成功后效果与 V 键单击完全一致（队友消息 + 世界标记 + 小地图标记），
 * 因为走的本来就是同一条 {@code battleroyale:ping} 通道。
 */
@Environment(EnvType.CLIENT)
public final class MapPingClient {

    private MapPingClient() {
    }

    /**
     * 在地图上看到某个点后发起普通标点。
     *
     * @param worldX 点击换算出的世界 X（方块坐标）
     * @param worldZ 点击换算出的世界 Z（方块坐标）
     */
    public static void sendAt(Minecraft client, double worldX, double worldZ) {
        if (client == null || client.level == null || client.player == null) {
            return;
        }
        // 与 V 键同一道闸门：只有比赛维度能标点（大厅点地图不发垃圾包）。
        if (!GameWorldManager.isGameWorld(client.level.dimension())) {
            return;
        }
        if (!Double.isFinite(worldX) || !Double.isFinite(worldZ)) {
            return; // 换算异常（未就绪的元数据等）：静默忽略，不发包
        }
        if (!ClientPlayNetworking.canSend(PingSync.PING_CHANNEL_ID)) {
            showHotbarHint(client, "这个服务器没有标点功能（未安装本模组）");
            return;
        }
        int blockX = (int) Math.floor(worldX);
        int blockZ = (int) Math.floor(worldZ);
        int groundY = resolveGroundY(client, blockX, blockZ);
        try {
            ClientPlayNetworking.send(PingSync.PING_CHANNEL_ID,
                    PingSync.encodePingRequest(blockX + 0.5, groundY + 1.0, blockZ + 0.5,
                            PingType.WAYPOINT, true));
        } catch (RuntimeException e) {
            showHotbarHint(client, "标点发送失败：" + e.getMessage());
        }
    }

    /**
     * 地形高度：MOTION_BLOCKING（挡得住玩家的最高表面）。
     * 目标区块没加载时 {@code Level.getHeight} 可能拿不到 heightmap 直接抛异常，
     * 回退海平面——世界渲染标记会悬浮在该高度，队友 10 秒后消失，不影响定位。
     */
    private static int resolveGroundY(Minecraft client, int x, int z) {
        try {
            return client.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
        } catch (RuntimeException e) {
            int sea = client.level.getSeaLevel();
            // 兜底中的兜底：连海平面都拿不到就退回玩家当前高度。
            return sea > 0 ? sea : (int) Math.floor(client.player.getY());
        }
    }

    /** hotbar 上方的一行提示（与 PingClient 同款，不打扰聊天框）。 */
    private static void showHotbarHint(Minecraft client, String raw) {
        LocalPlayer player = client.player;
        if (player == null) {
            return;
        }
        MutableComponent text = BrText.mutable(raw).withStyle(ChatFormatting.AQUA);
        client.gui.setOverlayMessage(text, false);
    }
}
