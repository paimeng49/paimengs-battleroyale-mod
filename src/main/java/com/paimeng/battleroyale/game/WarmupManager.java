package com.paimeng.battleroyale.game;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.match.MapQueue;
import com.paimeng.battleroyale.util.BrText;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [BR-MATCHTEAM] 准备（PREPARING）阶段：等待玩家驻守出生岛、无敌保护、
 * 热身倒计时与航线阶段切换。
 *
 * <p>[BR-WARMUP-CFG] 倒计时时长不再是写死的 300 秒：WAITING 阶段每秒检测一次
 * 「任一等待地图的等待区总人数 ≥ 该图 requiredPlayersToStart」，达标即
 * {@code GameManager.requestStart} 进入 PREPARING，并按<b>这张达标地图</b>的
 * {@code warmupSeconds} 起倒计时；没达标时定期向等待玩家提示
 * 「当前等待人数 X/Y，还需 Z 人开启倒计时」。
 * 倒计时开启后即使人数跌破门槛也<b>不打断</b>（保留原设计，直到结束）；
 * 管理员 {@code manager start} 无视门槛强制开局，时长仍读地图的 warmupSeconds。
 */
public final class WarmupManager {
    public static WarmupManager current() { return RoomManager.service(WarmupManager.class, WarmupManager::new); }

    /** [BR-WARMUP-CFG] 兜底默认值：地图没配 / 拿不到达标地图时仍按 300 秒。 */
    public static final int COUNTDOWN_SECONDS = GameMap.DEFAULT_WARMUP_SECONDS;
    /** WAITING 阶段开局门槛的检测节流：每 20 tick（1 秒）跑一次，开销可忽略。 */
    private static final int THRESHOLD_CHECK_TICKS = GameRules.TICKS_PER_SECOND;
    /** [BR-WARMUP-CFG] 门槛未达标时给等待玩家的聊天提示节流：每 30 秒一条，不刷屏
     *（按 THRESHOLD_CHECK_TICKS 的每秒复检计数，计数单位是秒）。 */
    private static final int PROGRESS_HINT_SECONDS = 30;

    private final Set<UUID> waitingPlayers = ConcurrentHashMap.newKeySet();
    private final Set<UUID> invinciblePlayers = ConcurrentHashMap.newKeySet();
    private boolean countdownStarted;
    private int countdownTicks;
    /** [BR-WARMUP-CFG] 本次倒计时的总秒数（startCountdown 时定，读地图 warmupSeconds）。 */
    private int countdownSeconds = COUNTDOWN_SECONDS;
    /** [BR-WARMUP-CFG] 达标地图 / 强开锚点地图带来的热身秒数；0 = 没配，用兜底默认。 */
    private int pendingWarmupSeconds;
    /** 本次倒计时是否由 manager start 强制开启：强制开启时玩家退出不打断倒计时。 */
    private boolean forcedStart;
    private int thresholdCheckTicks;
    /** [BR-WARMUP-CFG] 人数进度提示的节流计数。 */
    private int progressHintTicks;

    private WarmupManager() {
    }

    public boolean isInvincible(UUID playerId) {
        return invinciblePlayers.contains(playerId);
    }

    public boolean isWaiting(UUID playerId) {
        return waitingPlayers.contains(playerId);
    }

    public int waitingCount() {
        return waitingPlayers.size();
    }

    public boolean isCountdownStarted() {
        return countdownStarted;
    }

    public void join(ServerPlayer player) {
        waitingPlayers.add(player.getUUID());
        invinciblePlayers.add(player.getUUID());
        // [BR-MATCHTEAM] 倒计时只在 PREPARING 阶段跑（主类在 MatchTeam 分配后调
        // beginPreparation）；WAITING 阶段加入等待只负责检测开局门槛。
        if (countdownStarted) {
            // 只给新到的玩家补同步，不修改现有倒计时或航线。
            FlightManager.current().sendPendingRoute(player);
            int remaining = (countdownTicks + GameRules.TICKS_PER_SECOND - 1) / GameRules.TICKS_PER_SECOND;
            player.displayClientMessage(Component.translatable("message.battleroyale.warmup.countdown", remaining), true);
        } else {
            tryAutoStart(player.getServer());
            // [BR-WARMUP-CFG] 进等待区没触发开局：当场给本人报一条人数进度。
            if (!countdownStarted && GameManager.current().getPhase() == GamePhase.WAITING) {
                sendProgressHintTo(player);
            }
        }
    }

    /** [BR-WARMUP-CFG] 当前准备/进行中的倒计时总时长（秒），指令回执与排查用。 */
    public int countdownSeconds() {
        return countdownSeconds;
    }

    public void leave(UUID playerId) {
        waitingPlayers.remove(playerId);
        invinciblePlayers.remove(playerId);
    }

    /**
     * br leave 等「玩家主动退出等待」的入口：先移出名单，再检查是否因人数不足要取消倒计时。
     * 必须在把玩家移出 waitingPlayers <em>之后</em>再取人数，否则会把退出者也算进去。
     */
    public void leave(ServerPlayer player) {
        leave(player.getUUID());
        afterPlayerLeft(player.getServer());
    }

    /**
     * [BR-MATCHTEAM] 管理员强制开局：无视开局人数门槛，直接让状态机进入 PREPARING。
     * [BR-WARMUP-CFG] 倒计时时长仍读地图配置：取当前等待人数最多的那张图的
     * warmupSeconds（WAITING→PREPARING 事件会清空等待队列，必须在 requestStart 前记好）。
     * 真正的 MatchTeam 分配 + 倒计时启动由主类订阅的 WAITING→PREPARING 事件负责，
     * 这里只推动状态机；{@code beginPreparation} 再兜一次底（幂等），
     * 保证即使事件链缺席也能起倒计时。
     */
    public boolean forceStart(MinecraftServer server) {
        if (countdownStarted) {
            return false;
        }
        if (waitingPlayers.isEmpty()) {
            return false;
        }
        GameMap anchor = com.paimeng.battleroyale.team.MatchTeamManager.current()
                .mostPopulatedWaitingMap();
        pendingWarmupSeconds = anchor == null ? 0 : anchor.warmupSeconds;
        if (!GameManager.current().requestStart(server, true)) {
            return false;
        }
        beginPreparation(server, true);
        return true;
    }

    /**
     * [BR-MATCHTEAM] WAITING→PREPARING 且 MatchTeam 分配完成后由主类订阅者调用：
     * 起地图配置的准备倒计时（forced = 是否管理员强制开局）。幂等：已在倒计时则原样返回。
     *
     * <p>[BR-MATCHTEAM 第三步] 分配失败时主类订阅者已把状态机退回 WAITING：
     * 强制开局路径兜底再调到这里时发现已不在 PREPARING，直接不起倒计时。
     */
    public void beginPreparation(MinecraftServer server, boolean forced) {
        if (GameManager.current().getPhase() != GamePhase.PREPARING) {
            return;
        }
        startCountdown(server, forced);
    }

    private void startCountdown(MinecraftServer server, boolean forced) {
        if (server == null || countdownStarted) {
            return;
        }
        // [BR-WARMUP-CFG] 时长来自达标（或强开锚点）地图的 warmupSeconds；
        // pending 没带上（事件链兜底路径）时退到等待人数最多地图的配置，最后才用默认值。
        if (pendingWarmupSeconds <= 0) {
            GameMap anchor = com.paimeng.battleroyale.team.MatchTeamManager.current()
                    .mostPopulatedWaitingMap();
            pendingWarmupSeconds = anchor == null ? 0 : anchor.warmupSeconds;
        }
        countdownSeconds = pendingWarmupSeconds > 0
                ? Math.min(GameMap.MAX_WARMUP_SECONDS,
                        Math.max(GameMap.MIN_WARMUP_SECONDS, pendingWarmupSeconds))
                : COUNTDOWN_SECONDS;
        pendingWarmupSeconds = 0;
        countdownStarted = true;
        forcedStart = forced;
        countdownTicks = countdownSeconds * GameRules.TICKS_PER_SECOND;
        BattleRoyaleMod.LOGGER.info("[BR-SPAWN] 准备倒计时开始：{} 秒（地图配置），等待玩家 {} 人{}",
                countdownSeconds, waitingPlayers.size(), forced ? "（管理员强制）" : "（等待人数达标）");
        // 倒计时一开始就生成并同步航线；FLIGHT 阶段只复用这份结果。
        if (!com.paimeng.battleroyale.game.mode.AssaultMode.directCombat()) FlightManager.current().publishRoutes(server);
        broadcastActionBar(server, countdownSeconds);
    }

    /** [BR-WARMUP-CFG] 等待人数达标 → 自动进入 PREPARING（主类订阅事件做分配 + 传送）。 */
    private void tryAutoStart(MinecraftServer server) {
        if (server == null || GameManager.current().getPhase() != GamePhase.WAITING) {
            return;
        }
        GameMap ready = com.paimeng.battleroyale.team.MatchTeamManager.current().startReadyMap(server);
        if (ready == null) {
            return;
        }
        // [BR-WARMUP-CFG] 先把这张达标地图的热身秒数记下来：requestStart 触发的事件链
        // 会清空等待队列，倒计时启动前必须抢先把配置带出来。
        pendingWarmupSeconds = ready.warmupSeconds;
        // requestStart 内部 transitionTo 会同步触发 WAITING→PREPARING 事件：
        // 主类订阅者完成 MatchTeam 分配 + 开局传送；随后本方法起准备倒计时（幂等兜底）。
        if (GameManager.current().requestStart(server, false)) {
            beginPreparation(server, false);
        }
    }

    /** 必须由 ServerTickEvents 驱动，不在指令线程里阻塞。 */
    public void tick(MinecraftServer server) {
        GamePhase phase = GameManager.current().getPhase();

        // WAITING：不起倒计时，只做开局人数门槛的每秒复检。
        if (phase == GamePhase.WAITING) {
            if (++thresholdCheckTicks >= THRESHOLD_CHECK_TICKS) {
                thresholdCheckTicks = 0;
                tryAutoStart(server);
                // [BR-WARMUP-CFG] 没达标没开局：每 30 秒给等待玩家报一次人数进度。
                if (GameManager.current().getPhase() == GamePhase.WAITING && !countdownStarted
                        && ++progressHintTicks >= PROGRESS_HINT_SECONDS) {
                    progressHintTicks = 0;
                    broadcastProgressHint(server);
                }
            }
            return;
        }
        thresholdCheckTicks = 0;
        progressHintTicks = 0;

        // 非 PREPARING 且倒计时还挂着（异常路径：中途被强制切走）：清航线并复位。
        if (phase != GamePhase.PREPARING) {
            if (countdownStarted) {
                FlightManager.current().clearPendingRoutes(server);
                reset();
            }
            return;
        }

        // PREPARING：倒计时未起就什么都不做（由 requestStart 的调用方显式 beginPreparation）。
        if (!countdownStarted) {
            return;
        }
        if (waitingPlayers.isEmpty()) {
            FlightManager.current().clearPendingRoutes(server);
            reset();
            return;
        }
        countdownTicks--;
        if (countdownTicks <= 0) {
            RoomManager.current().closePrepareVote(server);
            finish(server);
            return;
        }
        if (countdownTicks % GameRules.TICKS_PER_SECOND == 0) {
            broadcastActionBar(server, countdownTicks / GameRules.TICKS_PER_SECOND);
        }
    }

    private void finish(MinecraftServer server) {
        if (com.paimeng.battleroyale.game.mode.AssaultMode.selected()) {
            if (GameManager.current().preparingToFlight(server) || GameManager.current().getPhase() != GamePhase.PREPARING) reset();
            else countdownTicks = 5 * GameRules.TICKS_PER_SECOND;
            return;
        }
        if (com.paimeng.battleroyale.game.mode.AssaultMode.directCombat()) {
            reset();
            GameManager.current().preparingToFlight(server);
            return;
        }
        Set<UUID> players = Set.copyOf(waitingPlayers);
        for (UUID playerId : players) {
            ServerPlayer player = RoomManager.player(server, playerId);
            invinciblePlayers.remove(playerId);
            if (player == null) {
                continue;
            }
            teleportToSpawn(player);
            // [r-FULLRESET] 热身（等待区）结束拉回出生岛中心：再过一遍满状态重置，
            // 热身期间被误伤/摔伤的玩家进航线阶段照样满血满饱食、零效果零火。
            FullStatusReset.apply(player);
            player.displayClientMessage(BrText.of("热身结束，航线阶段开始！"), true);
        }
        waitingPlayers.clear();
        countdownStarted = false;
        forcedStart = false;
        countdownTicks = countdownSeconds * GameRules.TICKS_PER_SECOND;
        // [BR-MATCHTEAM] 准备倒计时结束：PREPARING → FLIGHT（事件自动触发 FlightManager.begin 拉人上机）
        GameManager.current().preparingToFlight(server);
        BattleRoyaleMod.LOGGER.info("[BR-SPAWN] 准备倒计时结束：无敌已取消，玩家已拉回出生岛中心，状态切换为航线阶段");
    }

    private void teleportToSpawn(ServerPlayer player) {
        if (!GameWorldManager.isGameWorld(player.level().dimension())) {
            return;
        }
        ServerLevel world = (ServerLevel) player.level();
        GameMap map = GameWorldManager.mapForWorld(world.dimension());
        if (map == null) {
            return;
        }
        BlockPos target = GameWorldManager.matchLanding(map, world);
        player.teleportTo(world, target.getX() + 0.5, target.getY(), target.getZ() + 0.5,
                player.getYRot(), player.getXRot());
    }

    private void broadcastActionBar(MinecraftServer server, int seconds) {
        Component text = Component.translatable("message.battleroyale.warmup.countdown", seconds);
        for (UUID playerId : waitingPlayers) {
            ServerPlayer player = RoomManager.player(server, playerId);
            if (player != null) {
                player.displayClientMessage(text, true);
            }
        }
    }

    /**
     * 玩家断线（ServerPlayConnectionEvents.DISCONNECT）入口：清名单后同样做人数检查，
     * 与 br leave 走同一个取消判定，保证掉线也不会让倒计时空跑。
     */
    public void handleDisconnect(ServerPlayer player, MinecraftServer server) {
        leave(player.getUUID());
        afterPlayerLeft(server);
    }

    /**
     * 有人退出等待/断线后的统一检查：[BR-MATCHTEAM] 开局门槛改造后倒计时在 PREPARING
     * 阶段跑，"人数不足"不再打断倒计时（逃跑按阵亡结算、比赛照常推进）；
     * 只有等待名单彻底清空且非强制开局才取消本局 —— 回到 WAITING 并销毁 MatchTeam
     * （roster 清空的情况由 GameManager.tick 兜底，这里处理断线竞态）。
     */
    private void afterPlayerLeft(MinecraftServer server) {
        if (!countdownStarted || forcedStart) {
            return;
        }
        if (!waitingPlayers.isEmpty()) {
            return;
        }
        cancelCountdown(server);
        GameManager.current().abortToWaiting(server);
    }

    /**
     * [BR-SKIP-COUNTDOWN] 管理员在倒计时期间再次执行 /paimengmods manager start：
     * 跳过剩余倒计时，立刻走与倒计时自然走完完全相同的收尾流程 finish()
     * （传送回出生岛、取消无敌、WAITING → FLIGHT，事件自动触发 FlightManager.begin 拉人上飞机）。
     * 指令和服务端 tick 同在主线程，直接调用是安全的。不重置队伍、不动任何其他状态。
     */
    public boolean canSkipPreparation() {
        return countdownStarted && !waitingPlayers.isEmpty()
                && GameManager.current().getPhase() == GamePhase.PREPARING;
    }

    public boolean skipPreparationByVote(MinecraftServer server) {
        if (server == null || !canSkipPreparation()) return false;
        finish(server);
        var phase = GameManager.current().getPhase();
        return phase == GamePhase.FLIGHT || phase == GamePhase.RUNNING;
    }

    public boolean skipCountdown(MinecraftServer server) {
        if (!countdownStarted || server == null) {
            return false;
        }
        for (UUID playerId : waitingPlayers) {
            ServerPlayer player = RoomManager.player(server, playerId);
            if (player != null) {
                player.displayClientMessage(BrText.of("管理员强制跳过倒计时！"), false);
            }
        }
        boolean tdm = com.paimeng.battleroyale.game.mode.AssaultMode.directCombat();
        BattleRoyaleMod.LOGGER.info("[BR-SKIP-COUNTDOWN] 管理员强制跳过倒计时：剩余 {} tick，立即结束热身{}",
                countdownTicks, tdm ? "并检查团队出生点" : "进入航线阶段");
        finish(server);
        return !tdm || GameManager.current().getPhase() == GamePhase.RUNNING;
    }

    /**
     * 取消倒计时：停 tick 任务（countdownStarted 置 false 即可，tick 由 ServerTickEvents 驱动）、
     * 剩余时间重置回 300 秒、触发标记复位，并向还在等待的玩家发提示。
     */
    public void cancelCountdown(MinecraftServer server) {
        if (!countdownStarted) {
            return;
        }
        FlightManager.current().clearPendingRoutes(server);
        countdownStarted = false;
        countdownTicks = countdownSeconds * GameRules.TICKS_PER_SECOND;
        forcedStart = false;
        if (server == null) {
            return;
        }
        // 立刻清掉 actionbar 上残留的倒计时数字（不再刷新，2 秒后自然消失，主动清更干净）。
        for (UUID playerId : waitingPlayers) {
            ServerPlayer player = RoomManager.player(server, playerId);
            if (player != null) {
                player.displayClientMessage(Component.literal(""), true);
                player.displayClientMessage(BrText.of("等待名单已清空，倒计时取消，本局取消。"), false);
            }
        }
        BattleRoyaleMod.LOGGER.info("[BR-COUNT] 等待名单清空，倒计时取消并复位到 {} 秒", countdownSeconds);
    }

    public void reset() {
        waitingPlayers.clear();
        invinciblePlayers.clear();
        countdownStarted = false;
        countdownTicks = countdownSeconds * GameRules.TICKS_PER_SECOND;
        forcedStart = false;
        // [BR-WARMUP-CFG] 没消费掉的热身秒数标记一并作废，下局重新从地图配置取。
        pendingWarmupSeconds = 0;
        progressHintTicks = 0;
    }

    // ------------------------------------------------------------------
    // [BR-WARMUP-CFG] 开局人数门槛未达标时的进度提示
    // ------------------------------------------------------------------

    /** 给单个玩家报当前等待进度（br join 当场用；取他排队的那张图，没排到就看最热闹的一张）。 */
    private void sendProgressHintTo(ServerPlayer player) {
        String mapId = MapQueue.current().waitingMapOf(player.getUUID());
        GameMap map = mapId == null ? null : RoomManager.config(mapId);
        if (map == null) {
            map = com.paimeng.battleroyale.team.MatchTeamManager.current().mostPopulatedWaitingMap();
        }
        if (map == null) {
            return;
        }
        player.displayClientMessage(BrText.of(progressHintText(map)), false);
    }

    /** 每 30 秒给所有「未达标地图」的等待玩家广播进度（同时往后台日志记一条）。 */
    private void broadcastProgressHint(MinecraftServer server) {
        if (server == null) {
            return;
        }
        for (String mapId : MapQueue.current().waitingMapIds()) {
            GameMap map = RoomManager.config(mapId);
            if (map == null) {
                continue;
            }
            int waiting = MapQueue.current().waitingCount(mapId);
            int required = map.startPlayerMinimum();
            if (waiting >= required) {
                continue; // 已达标（或正要开局），不提示
            }
            String text = progressHintText(map);
            BattleRoyaleMod.LOGGER.info("[BR-START] {}", text);
            for (UUID playerId : MapQueue.current().snapshot(mapId)) {
                ServerPlayer player = RoomManager.player(server, playerId);
                if (player != null) {
                    player.displayClientMessage(BrText.of(text), false);
                }
            }
        }
    }

    /** 提示文案：「当前等待人数 X/Y，还需 Z 人开启倒计时」，带上地图显示名。 */
    private static String progressHintText(GameMap map) {
        int waiting = MapQueue.current().waitingCount(map.mapId);
        int required = map.startPlayerMinimum();
        int need = Math.max(0, required - waiting);
        String name = map.displayName == null || map.displayName.isBlank() ? map.mapId : map.displayName;
        return "【大逃杀·" + name + "】当前等待人数 " + waiting + "/" + required
                + "，还需 " + need + " 人开启倒计时";
    }
}
