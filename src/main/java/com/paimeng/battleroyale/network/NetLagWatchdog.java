package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.GameManager;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.map.MapColorGenerator;
import net.minecraft.server.MinecraftServer;

/**
 * [BR-LAG] 服务端单 tick 卡顿探针（只读诊断，不改任何玩法逻辑）。
 *
 * <p>为什么需要它：局域网联机时房主自己也在打游戏——模组在开局瞬间要复制区块、
 * 扫全图生成底图、扫描物资点，这些活即使都在后台线程，也会把房主的磁盘和 CPU
 * 占满；房主整机卡住时，另一台机器的客户端会先"等很久"，最后报
 * {@code Connection timed out: getsockopt}（这是 TCP 层的超时，不是模组的包出错）。
 *
 * <p>所以这里只做一件事：把"卡了多久、当时在干什么"记进日志。下次再出问题时，
 * 日志里有没有 {@code [BR-LAG]} 一行，就能区分是"房主卡住了"还是"根本没连上"：
 * <ul>
 *   <li>有 {@code [BR-LAG]} 且时间点与掉线对得上 → 房主卡顿导致的断线，继续降载；</li>
 *   <li>没有任何 {@code [BR-LAG]}，但 {@code [BR-NET-连接]} 里连登录都没收到
 *       → 对方根本没连上这台机器（防火墙 / 连错 IP / 路由器隔离），与模组无关。</li>
 * </ul>
 *
 * <p>线程模型：只在服务端主线程访问，无并发。
 */
public final class NetLagWatchdog {

    /** 单 tick 超过这个时长就记一条 WARN（1 秒 ≈ 20 tick 的卡顿，客户端已经明显能感觉到）。 */
    private static final long SPIKE_MS = 1000L;

    /** 汇总窗口：1200 tick = 60 秒。 */
    private static final int WINDOW_TICKS = 1200;

    /** 本 tick 开始时的纳秒时间戳。 */
    private static long tickStartNs;

    /** 窗口内最慢的一 tick（毫秒）与超过阈值的次数。 */
    private static long worstMs;
    private static int spikes;
    private static int windowTicks;

    private NetLagWatchdog() {
    }

    /** 挂到 {@code ServerTickEvents.START_SERVER_TICK}（签名要求带 server 参数）。 */
    public static void onTickStart(MinecraftServer server) {
        tickStartNs = System.nanoTime();
    }

    /** 挂到 {@code ServerTickEvents.END_SERVER_TICK}。 */
    public static void onTickEnd(MinecraftServer server) {
        long start = tickStartNs;
        if (start == 0L || server == null) {
            return;
        }
        long ms = (System.nanoTime() - start) / 1_000_000L;
        windowTicks++;
        if (ms > worstMs) {
            worstMs = ms;
        }
        if (ms >= SPIKE_MS) {
            spikes++;
            BattleRoyaleMod.LOGGER.warn("[BR-LAG] 服务端单 tick 耗时 {} ms（正常 50 ms）：玩家 {} 人，阶段 {}，"
                            + "正在复制区块 {}，正在生成地图底图 {}。"
                            + "房主卡顿期间，另一台机器的客户端可能等不到回应而报 Connection timed out",
                    ms, server.getPlayerList().getPlayerCount(), phaseName(),
                    GameWorldManager.isPreparingAny() ? "是" : "否",
                    MapColorGenerator.isGeneratingAny() ? "是" : "否");
            // 阈值翻倍再报，避免同一次长卡顿连续刷屏。
            if (ms >= SPIKE_MS * 4) {
                BattleRoyaleMod.LOGGER.warn("[BR-LAG] 该 tick 超过 {} 秒，属于长时间冻结；"
                        + "若此刻正好有玩家掉线，基本可判定为房主整机卡住导致", ms / 1000L);
            }
        }
        if (windowTicks >= WINDOW_TICKS) {
            if (spikes > 0) {
                BattleRoyaleMod.LOGGER.info("[BR-LAG] 过去 60 秒的最慢 tick {} ms，超过 1 秒的卡顿 {} 次",
                        worstMs, spikes);
            }
            windowTicks = 0;
            worstMs = 0L;
            spikes = 0;
        }
    }

    private static String phaseName() {
        try {
            return GameManager.current().getPhase().name();
        } catch (Throwable ignored) {
            return "?";
        }
    }
}
