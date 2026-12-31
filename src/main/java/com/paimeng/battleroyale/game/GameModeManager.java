package com.paimeng.battleroyale.game;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.event.GameStateChangedEvent;
import com.paimeng.battleroyale.game.mode.AssaultMode;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.match.MatchRoom;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.team.MatchTeamManager;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

/** 四种玩法共用的服务端模式管理；原模式只存在于对应玩家自身。 */
public final class GameModeManager {
    public static final GameModeManager INSTANCE = new GameModeManager();

    private GameModeManager() {}

    /** 只在正式参赛者即将首次跨维度进房时记录，不从重连、阶段切换或 tick 猜测旧模式。 */
    public void beforeRoomEntry(ServerPlayer player) {
        onLeaveGameWorld(player); // 若上次已回大厅但尚有待恢复的记录，先结清。
        var saved = (MatchPlayerMode) player;
        if (saved.battleroyale$getOriginalMode() == null) {
            saved.battleroyale$setOriginalMode(player.gameMode.getGameModeForPlayer());
        }
    }

    /** 传送刚完成时立即处理；随后 tick 仍会独立核查。 */
    public void onRoomArrival(ServerPlayer player, MatchRoom room, boolean newArrival) {
        RoomManager.with(room, () -> {
            reconcileInRoom(player, room, newArrival);
            return null;
        });
    }

    public void onPhaseChanged(GameStateChangedEvent event) {
        MatchRoom room = RoomManager.current();
        if (event.server() == null || room.dimension == null || phaseMode(room.phase()) == null) return;
        for (ServerPlayer player : RoomManager.players(event.server())) {
            reconcileInRoom(player, room, false);
        }
    }

    public void onReconnect(ServerPlayer player) {
        MatchRoom room = RoomManager.current();
        reconcileInRoom(player, room, false);
    }

    /** 每个在线玩家只检查一次。只在有效房间内补切；回到大厅时另行消费原模式记录。 */
    public void tick(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            MatchRoom room = RoomManager.at(player.level().dimension());
            if (room != null) onRoomArrival(player, room, false);
            else onLeaveGameWorld(player);
        }
    }

    private void reconcileInRoom(ServerPlayer player, MatchRoom room, boolean newArrival) {
        if (!room.isParticipant(player) || room.state != MatchRoom.State.READY
                || !room.dimension.equals(player.level().dimension()) || !player.isAlive()
                || !hasConnection(player)) return;
        GameType target = phaseMode(room.phase());
        if (target == null) return; // 结算和重置期间保留现状，由离场流程恢复。
        GameType current = player.gameMode.getGameModeForPlayer();
        if (MatchTeamManager.current().wasEliminatedThisMatch(player.getUUID())
                || AssaultMode.isWaitingAsSpectator(player) || TeamDeathmatch.isWaitingForRespawn(player)) {
            target = GameType.SPECTATOR;
        } else if (!newArrival && current == GameType.SPECTATOR) {
            return; // 不打断局内手动观战。首次以参赛身份落地不受进房前模式限制。
        }
        if (!newArrival && current == target) return;
        try {
            setMode(player, target);
        } catch (RuntimeException e) {
            BattleRoyaleMod.LOGGER.warn("[BR-GAMEMODE] 房间 {} 玩家 {} 切换模式失败", room.roomId, player.getUUID(), e);
        }
    }

    private static GameType phaseMode(GamePhase phase) {
        return switch (phase) {
            case WAITING, PREPARING -> GameType.ADVENTURE;
            case FLIGHT, RUNNING -> GameType.SURVIVAL;
            case ENDED, RESETTING -> null;
        };
    }

    /** 正常离场、异常传送后以及登录兜底都走同一个恢复入口。没有记录就不改模式。 */
    public void onLeaveGameWorld(ServerPlayer player) {
        var saved = (MatchPlayerMode) player;
        GameType original = saved.battleroyale$getOriginalMode();
        if (original == null || GameWorldManager.isGameWorld(player.level().dimension()) || !hasConnection(player)) return;
        try {
            setMode(player, original);
            saved.battleroyale$setOriginalMode(null);
        } catch (RuntimeException e) {
            BattleRoyaleMod.LOGGER.warn("[BR-GAMEMODE] 玩家 {} 恢复原模式失败", player.getUUID(), e);
        }
    }

    public void onEliminated(ServerPlayer player) {
        forceSpectatorAfterRespawn(player);
    }

    public void forceSpectatorAfterRespawn(ServerPlayer player) {
        if (player != null) setMode(player, GameType.SPECTATOR);
    }

    /** 由玩法的出生/复活流程调用；该流程确认观战或复活等待已经结束。 */
    public void enterCombat(ServerPlayer player) {
        if (player.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) setMode(player, GameType.SURVIVAL);
    }

    private static boolean hasConnection(ServerPlayer player) {
        return player.connection != null && player.connection.isAcceptingMessages();
    }

    private void setMode(ServerPlayer player, GameType target) {
        if (player.gameMode.getGameModeForPlayer() != target) {
            player.setGameMode(target);
        } else {
            // 入场/恢复调用可能需要补发客户端权限；tick 对相同模式直接跳过。
            player.connection.send(new ClientboundGameEventPacket(
                    ClientboundGameEventPacket.CHANGE_GAME_MODE, (float) target.getId()));
            player.onUpdateAbilities();
        }
    }
}
