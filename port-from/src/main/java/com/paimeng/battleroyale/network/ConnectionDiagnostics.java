package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.mixin.ServerLoginListenerAccessor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import java.net.SocketAddress;

/**
 * [BR-NET-连接] 联机排障用的连接日志（只读诊断，不发任何包）。
 *
 * <p>{@code Connection timed out: getsockopt} 是 TCP 层的超时，发生在"对方机器
 * 一直没回应这个连接"的时候。模组本身不开任何端口、不碰 socket，所以真出这个问题时
 * 只有两种可能，靠这几行日志就能分开：
 * <ol>
 *   <li><b>日志里连"收到客户端连接请求"都没有</b> → 对方的连接根本没到这台机器：
 *       防火墙拦了（游戏换了 java.exe 路径常常要重新放行）、连错了 IP（多网卡 /
 *       ZeroTier、Hamachi、VMware 之类的虚拟网卡）、或者两台机器不在同一个网段。</li>
 *   <li><b>有连接请求，但迟迟没有"已进入服务器"</b> → 对方连上来了，是房主这边
 *       处理太慢（配合 {@link NetLagWatchdog} 的 {@code [BR-LAG]} 一起看）。</li>
 * </ol>
 *
 * <p>顺带检查客户端有没有声明本模组的自定义通道：两边模组版本不一致时，这里会显示
 * "否"，比事后猜半天快得多。
 */
public final class ConnectionDiagnostics {

    private ConnectionDiagnostics() {
    }

    public static void register() {
        // 1) TCP 连接建立、登录包刚进来：证明"对方的连接确实到了这台机器"。
        ServerLoginConnectionEvents.INIT.register((handler, server) -> {
            try {
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 收到一个客户端连接请求：远端地址 {}（{}）",
                        remoteAddress(loginConnection(handler)), localSide(server));
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 收到一个客户端连接请求（地址读取失败：{}）", t.toString());
            }
        });

        // 2) 登录阶段就断了：对方连上了，但没走完登录（多半是房主卡住、或版本不匹配被踢）。
        ServerLoginConnectionEvents.DISCONNECT.register((handler, server) -> {
            try {
                BattleRoyaleMod.LOGGER.warn("[BR-NET-连接] 一台客户端【登录没走完】就断开了：远端地址 {}；"
                                + "若同一时间有 [BR-LAG] 长卡顿，说明是房主这边太慢",
                        remoteAddress(loginConnection(handler)));
            } catch (Throwable ignored) {
            }
        });

        // 3) 成功进入服务器：把地址和"客户端是否装了本模组"记下来。
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            try {
                boolean hasChannels = ServerPlayNetworking.canSend(handler.player, MapTileSync.RESPONSE_CHANNEL);
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 玩家 {} 已进入服务器：远端地址 {}，"
                                + "客户端是否声明本模组通道：{}",
                        handler.player.getGameProfile().getName(),
                        remoteAddress(playConnection(handler.player)),
                        hasChannels ? "是" : "否（两端模组版本不一致，或对方没装）");
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 玩家进入服务器（连接信息读取失败：{}）", t.toString());
            }
        });

        // 4) 正常游戏中断线：记下地址与在线时长线索，掉线原因它是看不出来的，但能对上时间点。
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            try {
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 玩家 {} 断开连接：远端地址 {}",
                        handler.player.getGameProfile().getName(),
                        remoteAddress(playConnection(handler.player)));
            } catch (Throwable ignored) {
            }
        });

        // 5) 开服 / 进入存档时把本机可用的网卡地址列出来：局域网联机时朋友该填哪一个，
        //    这行日志直接给出候选；如果列表里出现 ZeroTier / Hamachi / VMware 这类虚拟网卡，
        //    而朋友填的是它们的地址，那"连不上"跟模组无关。
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 本机可用的局域网地址（朋友联机时填其中一个）：{}",
                        localAddresses());
                BattleRoyaleMod.LOGGER.info("[BR-NET-连接] 本游戏实例用的 Java 程序：{}；"
                                + "若朋友从另一台电脑连不进来、而日志里又【没有】出现过\"收到一个客户端连接请求\"，"
                                + "说明他的连接根本没到这台机器——请在 Windows 防火墙里放行这个 javaw.exe（专用网络），"
                                + "并注意『开放到局域网』的端口每次都会变，以聊天栏提示的新端口为准",
                        System.getProperty("java.home"));
            } catch (Throwable ignored) {
            }
        });
    }

    /** 枚举本机所有"已启用、非回环"的 IPv4 地址，带上网卡名，便于分辨物理网卡和虚拟网卡。 */
    private static String localAddresses() {
        StringBuilder sb = new StringBuilder();
        try {
            java.util.Enumeration<java.net.NetworkInterface> interfaces =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                java.net.NetworkInterface nif = interfaces.nextElement();
                if (nif == null || !nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> addresses = nif.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    java.net.InetAddress address = addresses.nextElement();
                    if (address instanceof java.net.Inet4Address && !address.isLoopbackAddress()) {
                        if (sb.length() > 0) {
                            sb.append("；");
                        }
                        sb.append(address.getHostAddress()).append("（").append(nif.getDisplayName()).append("）");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.length() == 0 ? "读不到（网络未连接？）" : sb.toString();
    }

    /** 登录阶段的连接对象：字段是包内可见，走 accessor mixin 读。 */
    private static Connection loginConnection(ServerLoginPacketListenerImpl handler) {
        try {
            return handler instanceof ServerLoginListenerAccessor accessor
                    ? accessor.battleroyale$getLoginConnection() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 游戏阶段的连接对象：{@code ServerPlayer.connection} 是公开字段，里面的 Connection 走 accessor 读。 */
    private static Connection playConnection(ServerPlayer player) {
        try {
            if (player == null || player.connection == null) {
                return null;
            }
            return player.connection instanceof com.paimeng.battleroyale.mixin.PlayerConnectionAccessor accessor
                    ? accessor.battleroyale$getConnection() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 远端地址转字符串；读不到就给中文占位，绝不因为日志抛错影响连接。 */
    private static String remoteAddress(Connection connection) {
        try {
            if (connection == null) {
                return "未知";
            }
            SocketAddress address = connection.getRemoteAddress();
            return address == null ? "未知" : address.toString();
        } catch (Throwable t) {
            return "未知（" + t.getClass().getSimpleName() + "）";
        }
    }

    /** 区分"专用服务器"和"单人存档开放到局域网"，日志一眼能看懂。 */
    private static String localSide(MinecraftServer server) {
        try {
            if (server != null && !server.isDedicatedServer()) {
                return "本机是单人存档开放到局域网，房主也在同一台机器上";
            }
            return "本机是专用服务器";
        } catch (Throwable t) {
            return FabricLoader.getInstance().isDevelopmentEnvironment() ? "开发环境" : "未知环境";
        }
    }
}
