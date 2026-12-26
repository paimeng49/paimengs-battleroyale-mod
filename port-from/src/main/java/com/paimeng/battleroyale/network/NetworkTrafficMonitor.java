package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.BattleRoyaleMod;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;

/**
 * 统计模组自定义 S2C 包，供服务端带宽排障使用。只在服务端主线程访问。
 *
 * <p><b>[BR-NET-QUIET] 降噪</b>：旧版每 100 tick（5 秒）无条件打一条 INFO，
 * 一局下来整份 latest.log 几乎被同一句「过去 5 秒内，向玩家发送了 N 个包」刷满，
 * 真正的报错反而翻不到。现在改为：
 * <ul>
 *   <li>窗口 1200 tick（60 秒）——统计粒度仍然够定位带宽热点；</li>
 *   <li>窗口内一个包都没发（比如主菜单、单人挂机）就静默清零，不写日志；</li>
 *   <li>只有确实有包时才打一条，日志里剩下的基本都是有用信息。</li>
 * </ul>
 */
public final class NetworkTrafficMonitor {
    /** 统计窗口：1200 tick = 60 秒。 */
    private static final int WINDOW_TICKS = 1200;

    private static long packets;
    private static long bytes;
    private static int ticks;

    private NetworkTrafficMonitor() {
    }

    /** 在实际发送自定义包前调用，bytes 为编码后的可写字节数。 */
    public static void record(FriendlyByteBuf buf) {
        if (buf != null) {
            packets++;
            bytes += Math.max(0, buf.readableBytes());
        }
    }

    /** 每 60 秒结算一次；窗口内没有发包就直接清零，不占日志。 */
    public static void tick(MinecraftServer server) {
        if (server == null || ++ticks < WINDOW_TICKS) {
            return;
        }
        ticks = 0;
        if (packets > 0) {
            BattleRoyaleMod.LOGGER.info("[BR-NET] 过去 60 秒内，向玩家发送了 {} 个包，总计 {} KB",
                    packets, (bytes + 1023L) / 1024L);
        }
        packets = 0;
        bytes = 0;
    }
}
