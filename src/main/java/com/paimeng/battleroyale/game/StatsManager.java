package com.paimeng.battleroyale.game;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.network.StatsSync;
import com.paimeng.battleroyale.network.StatsSyncPayload;
import com.paimeng.battleroyale.team.MatchTeamManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 服务端权威维护本局存活人数和击杀数。 */
public final class StatsManager {
    public static StatsManager current() { return RoomManager.service(StatsManager.class, StatsManager::new); }

    private final Set<UUID> alivePlayers = new HashSet<>();
    private final Map<UUID, Integer> kills = new HashMap<>();

    private StatsManager() {
    }

    public void start(MinecraftServer server) {
        alivePlayers.clear();
        kills.clear();
        // [BR-MATCHTEAM] 存活名单以本局 MatchTeam 参赛者为准；无 MatchTeam（旧流程 / 兜底）
        // 时退回报名名单，保证开局统计不会因为分配缺失而漏人。
        java.util.Set<java.util.UUID> assigned = MatchTeamManager.current().assignedPlayerIds();
        for (ServerPlayer player : RoomManager.players(server)) {
            boolean participant = !assigned.isEmpty()
                    ? assigned.contains(player.getUUID())
                    : GameManager.current().isJoined(player.getGameProfile().getName());
            if (participant) {
                alivePlayers.add(player.getUUID());
                kills.put(player.getUUID(), 0);
            }
        }
        initialTotal = alivePlayers.size() + GameManager.current().pendingBotsToSpawn();
        eliminated = 0;
        sync(server);
    }

    private int initialTotal, eliminated;

    /** 倒计时补入玩家，不清掉此前已记录的退出和淘汰。 */
    public void addPreparingPlayers(MinecraftServer server, java.util.List<ServerPlayer> players, int previousBotCount) {
        initialTotal += GameManager.current().pendingBotsToSpawn() - previousBotCount;
        for (ServerPlayer player : players) {
            if (alivePlayers.add(player.getUUID())) {
                kills.put(player.getUUID(), 0);
                initialTotal++;
            }
        }
        sync(server);
    }

    public void botJoined(UUID id) {
        alivePlayers.add(id); // 名额转为实体，剩余人数不变。
    }

    public void assaultRespawn(UUID id, MinecraftServer server) {
        if (alivePlayers.add(id)) {
            eliminated--;
            sync(server);
        }
    }

    private int remaining() { return initialTotal - eliminated; }

    public void clear(MinecraftServer server) {
        alivePlayers.clear();
        kills.clear();
        initialTotal = eliminated = 0;
        if (TeamDeathmatch.selected()) TeamDeathmatch.clearTeamKills();
        sync(server);
    }

    public void sendTo(ServerPlayer player) {
        if (!RoomManager.recipient(player)) return;
        sendTo(player, initialTotal == 0 ? -1 : MatchTeamManager.current().aliveTeamCount());
    }

    private void sendTo(ServerPlayer player, int remainingTeams) {
        var room = RoomManager.current();
        if (room.dimension == null) {
            StatsSync.sendTo(player, StatsSyncPayload.empty());
            return;
        }
        boolean active = initialTotal > 0;
        boolean tdm = TeamDeathmatch.selected();
        StatsSync.sendTo(player, new StatsSyncPayload(active ? remaining() : -1,
                active && !tdm ? remainingTeams : -1, killsOf(player.getUUID()), initialTotal,
                room.mode().modeId(), room.dimension.location(),
                active && tdm ? TeamDeathmatch.teamKills(1) : 0,
                active && tdm ? TeamDeathmatch.teamKills(2) : 0));
    }

    /** 当前玩家本局击杀数，供结算 Title 使用。 */
    public int killsOf(UUID playerId) {
        return playerId == null ? 0 : kills.getOrDefault(playerId, 0);
    }

    /** 兼容旧入口：正式淘汰统一由 DownedManager 调用。 */
    public void die(ServerPlayer dead, DamageSource source) {
        onEliminated(dead, source);
    }

    public void onEliminated(Entity dead, DamageSource source) {
        if (!alivePlayers.remove(dead.getUUID())) return;
        eliminated++;
        Entity attacker = source == null ? null : source.getEntity();
        if (attacker == null && source != null && source.getDirectEntity() instanceof net.minecraft.world.entity.projectile.Projectile projectile) {
            attacker = projectile.getOwner();
        }
        if (attacker != null && attacker != dead && alivePlayers.contains(attacker.getUUID())) {
            kills.merge(attacker.getUUID(), 1, Integer::sum);
        }
        sync(dead.getServer());
    }

    /** 团队竞技击杀只累加个人击杀，不移除可复活的参赛者。 */
    public void onTeamDeathmatchKill(MinecraftServer server, UUID attackerId) {
        kills.merge(attackerId, 1, Integer::sum);
        sync(server);
    }

    private void sync(MinecraftServer server) {
        if (server == null) {
            return;
        }
        // [BR-MATCHTEAM 模块四] 存活队伍数基于 MatchTeam 编制 + 淘汰名单实时统计。
        int remainingTeams = MatchTeamManager.current().aliveTeamCount();
        for (ServerPlayer player : RoomManager.players(server)) {
            sendTo(player, remainingTeams);
        }
    }
}
