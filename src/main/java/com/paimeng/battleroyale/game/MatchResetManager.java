package com.paimeng.battleroyale.game;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.event.GameStateChangedEvent;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.util.BrText;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 地图重置生命周期：结算展示结束后卸载维度、异步删除旧区块并显示进度。 */
public final class MatchResetManager {

    public static MatchResetManager current() { return RoomManager.service(MatchResetManager.class, MatchResetManager::new); }
    /** 吃鸡后 8 秒结算倒计时，结束后进入地图安全重置。 */
    public static final int RESET_DELAY_TICKS = GameRules.ENDED_RESET_TICKS;
    private static final int DELETE_BATCH_SIZE = 10;
    private static final int COMPLETE_DISPLAY_TICKS = 3 * GameRules.TICKS_PER_SECOND;

    private int ticksLeft = -1;
    private int completeTicksLeft = -1;
    private boolean resetStarted;
    private ServerBossEvent bossBar;

    private MatchResetManager() {
    }

    public void onGameStateChanged(GameStateChangedEvent event) {
        if (event.to() == GamePhase.ENDED) {
            ticksLeft = RESET_DELAY_TICKS;
            resetStarted = false;
        } else if (event.to() == GamePhase.RESETTING) {
            ticksLeft = -1;
            startReset(event.server());
        } else if (event.to() == GamePhase.WAITING) {
            ticksLeft = -1;
            completeTicksLeft = -1;
            resetStarted = false;
            removeBossBar();
        } else if (event.to() == GamePhase.PREPARING || event.to() == GamePhase.FLIGHT) {
            ticksLeft = -1;
        }
    }

    public void tick(MinecraftServer server) {
        if (bossBar != null && GameManager.current().getPhase() == GamePhase.RESETTING) {
            for (ServerPlayer player : RoomManager.players(server)) {
                bossBar.addPlayer(player);
            }
        }
        if (ticksLeft >= 0) {
            if (ticksLeft > 0) {
                // 每 2 秒播报一次：8、6、4、2 秒后重置并返回大厅。
                if (ticksLeft % (2 * GameRules.TICKS_PER_SECOND) == 0) {
                    int secondsLeft = ticksLeft / GameRules.TICKS_PER_SECOND;
                    BrText.broadcast(server, "本房间将在 " + secondsLeft + " 秒后重置并返回大厅...");
                }
                ticksLeft--;
            } else {
                ticksLeft = -1;
                if (GameManager.current().getPhase() == GamePhase.ENDED) {
                    GameManager.current().beginReset(server);
                }
            }
        }
        if (completeTicksLeft >= 0) {
            if (completeTicksLeft > 0) {
                completeTicksLeft--;
            } else {
                completeTicksLeft = -1;
                removeBossBar();
                GameManager.current().finishReset(server);
                RoomManager.retire(RoomManager.current());
            }
        }
    }

    private void startReset(MinecraftServer server) {
        if (server == null || resetStarted) {
            return;
        }
        resetStarted = true;
        var room = RoomManager.current();
        room.state=com.paimeng.battleroyale.match.MatchRoom.State.RESETTING;
        BattleRoyaleMod.LOGGER.info("[BR-RESET] 开始卸载游戏维度并准备异步删除区块文件（.mca/.mcc）");

        try {
            createBossBar(server);
            List<ServerPlayer> snapshot = new ArrayList<>(RoomManager.players(server));
            for (ServerPlayer player : snapshot) {
                if (GameWorldManager.isGameWorld(player.level().dimension())) {
                    String error = GameWorldManager.leave(player);
                    if (error != null) {
                        BattleRoyaleMod.LOGGER.warn("[BR-RESET] 玩家 {} 送回主世界未完成：{}",
                                player.getGameProfile().getName(), error);
                    }
                }
            }

            WarmupManager.current().cancelCountdown(server);
            WarmupManager.current().reset();
            FlightManager.current().endMatch(server);
            DownedManager.current().reset(server);
            MatchTeamManager.current().disband(server);
            GameWorldManager.unloadMatchWorlds(server);
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.error("[BR-RESET] 卸载游戏维度失败", t);
            finishResetWithError(server);
            return;
        }
        recoverRoomPlayers(server);

        Path root=GameWorldManager.dimensionRoot(server,room.dimension);
        GameWorldManager.runWorldIo(() -> {
            try {
                List<Path> files;
                try(var walk=Files.walk(root)) { files=walk.sorted(java.util.Comparator.reverseOrder()).toList(); }
                int total=files.size();
                for(int i=0;i<total;i++) {
                    Files.deleteIfExists(files.get(i));
                    int done=i+1;
                    if(done%DELETE_BATCH_SIZE==0) server.execute(()->updateProgress(server,done,total));
                }
                server.execute(()->completeReset(server,total,total));
            } catch(Exception e) {
                BattleRoyaleMod.LOGGER.error("清理房间目录失败 {}",root,e);
                server.execute(()->RoomManager.with(room,()->{finishResetWithError(server);return null;}));
            } finally {
                // [BR-MTR] 房间重置时同步删掉本房间的 mtr/battleroyale_game/<房间>/ 数据，
                // 防止线路/列车状态残留污染下一间同图房间；失败只记日志不影响重置收尾。
                GameWorldManager.deleteRoomMtrData(server, room.dimension);
            }
        });
    }

    private int roomNumber;
    private void createBossBar(MinecraftServer server) {
        roomNumber=RoomManager.current().roomIndex;
        bossBar = new ServerBossEvent(Component.literal("正在重置房间 #"+roomNumber+" ... (0%)"),
                BossEvent.BossBarColor.RED, BossEvent.BossBarOverlay.PROGRESS);
        bossBar.setProgress(0.0F);
        for (ServerPlayer player : RoomManager.players(server)) {
            bossBar.addPlayer(player);
        }
    }

    private void updateProgress(MinecraftServer server, int deleted, int total) {
        if (bossBar == null) {
            return;
        }
        int percent = total <= 0 ? 100 : Math.min(100, deleted * 100 / total);
        bossBar.setProgress(Math.max(0.0F, Math.min(1.0F, deleted / (float) Math.max(1, total))));
        bossBar.setName(Component.literal("正在重置房间 #"+roomNumber+" ... (" + percent + "%)"));
    }

    private void completeReset(MinecraftServer server, int deleted, int total) {
        updateProgress(server, total, total);
        if (bossBar != null) {
            bossBar.setProgress(1.0F);
            bossBar.setName(Component.literal("地图重置完成，可以开始下一局！"));
        }
        completeTicksLeft = COMPLETE_DISPLAY_TICKS;
        BattleRoyaleMod.LOGGER.info("[BR-RESET] 地图文件清理完成：删除 {}/{} 个区块文件（.mca/.mcc）", deleted, total);
    }

    /** 清场异常时只补送本房间的滞留玩家；已落地的由玩家背包台账补查。 */
    private void recoverRoomPlayers(MinecraftServer server) {
        var room = RoomManager.current();
        boolean assault = com.paimeng.battleroyale.game.mode.AssaultMode.selected();
        InventoryIsolation isolation = InventoryIsolation.get(server);
        for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
            boolean inRoom = player.level().dimension() == room.dimension;
            if (!inRoom && !RoomManager.owns(player)) continue;
            try {
                if (inRoom) GameWorldManager.leave(player);
                if (assault) GameWorldManager.recoverReturn(player);
                else isolation.onLeaveMatch(player);
            } catch (RuntimeException | LinkageError e) {
                isolation.warn(player, "房间清场补恢复失败", e);
            }
        }
    }

    private void finishResetWithError(MinecraftServer server) {
        recoverRoomPlayers(server);
        if (bossBar != null) {
            bossBar.setName(Component.literal("地图重置失败，请查看服务器日志。"));
        }
        if(server.getLevel(RoomManager.current().dimension)!=null) { RoomManager.current().state=com.paimeng.battleroyale.match.MatchRoom.State.FAILED; removeBossBar(); }
        else completeTicksLeft = COMPLETE_DISPLAY_TICKS;
    }

    private void removeBossBar() {
        if (bossBar != null) {
            bossBar.removeAllPlayers();
            bossBar = null;
        }
    }

    /** 关服前调用，立即清理 BossBar 引用。 */
    public void shutdown() {
        removeBossBar();
        ticksLeft = -1;
        completeTicksLeft = -1;
    }
}
