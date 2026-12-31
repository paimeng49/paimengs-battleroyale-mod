package com.paimeng.battleroyale.match;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.game.mode.AssaultMode;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.network.*;
import com.paimeng.battleroyale.team.*;
import com.paimeng.battleroyale.zone.*;
import com.paimeng.battleroyale.util.BrText;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import java.util.*;
import java.util.function.Supplier;
import static com.paimeng.battleroyale.match.MatchRoom.State.*;

/** 所有登记和阶段推进都在服务端主线程。异步回调必须带回原房间，不能继承线程状态。 */
public final class RoomManager {
    public static final net.minecraft.resources.ResourceLocation CHANGE = new net.minecraft.resources.ResourceLocation("battleroyale","room_change");
    private static final Map<ResourceKey<Level>, MatchRoom> rooms = new LinkedHashMap<>();
    private static final ThreadLocal<MatchRoom> scope = new ThreadLocal<>();
    private static MatchRoom lobby = new MatchRoom(null,0);
    public static MatchRoom current() { return scope.get()==null ? lobby : scope.get(); }
    public static <T> T service(Class<T> type, Supplier<T> factory) { return current().service(type,factory); }
    public static final class Scope implements AutoCloseable {
        private final MatchRoom previous = scope.get();
        private Scope(MatchRoom room) { scope.set(room); }
        public void close() { if (previous==null) scope.remove(); else scope.set(previous); }
    }
    public static Scope enter(Entity entity) { return new Scope(entity==null ? null : rooms.get(entity.level().dimension())); }
    public static void run(Entity e, Runnable work) { try(var ignored=enter(e)) { work.run(); } }
    public static <T> T call(Entity e, Supplier<T> work) { try(var ignored=enter(e)) { return work.get(); } }
    public static <T> T with(MatchRoom r, Supplier<T> work) { try(var ignored=new Scope(r)) { return work.get(); } }
    public static void beginWorld(ServerLevel w) { scope.set(rooms.get(w.dimension())); }
    public static void endWorld(ServerLevel w) { scope.remove(); }
    public static boolean includes(Level w) { return current()==lobby || current().dimension==w.dimension(); }
    public static List<ServerLevel> levels(MinecraftServer s) {
        ServerLevel w = current()==lobby ? null : s.getLevel(current().dimension);
        return w==null ? List.of() : List.of(w);
    }
    public static boolean recipient(ServerPlayer p) {
        return p!=null && (current()==lobby ? !rooms.containsKey(p.level().dimension()) : includes(p.level()));
    }
    public static List<ServerPlayer> players(MinecraftServer s) {
        return s.getPlayerList().getPlayers().stream().filter(RoomManager::recipient).toList();
    }
    public static ServerPlayer player(MinecraftServer s, UUID id) {
        ServerPlayer p=s.getPlayerList().getPlayer(id); return recipient(p)?p:null;
    }
    public static ServerPlayer named(MinecraftServer s,String name) {
        ServerPlayer p=s.getPlayerList().getPlayerByName(name); return recipient(p)?p:null;
    }
    public static void clearLedger(Map<ResourceKey<Level>,?> ledger) {
        if(current()!=lobby) ledger.remove(current().dimension); else if(rooms.isEmpty()) ledger.clear();
    }
    public static List<MatchRoom> all() { return List.copyOf(rooms.values()); }
    public static MatchRoom find(String id) { return rooms.values().stream().filter(r->r.roomId.equals(id)).findFirst().orElse(null); }
    public static MatchRoom at(ResourceKey<Level> key) { return rooms.get(key); }
    public static GameMap config(String id) {
        MatchRoom r=current();
        return r!=lobby && r.mapId.equals(id) ? r.map : MapManager.INSTANCE.getMap(id);
    }
    public static int count(String id) { return (int)rooms.values().stream().filter(r->r.mapId.equals(id)).count(); }
    public static int waiting(String id) { return rooms.values().stream().filter(r->r.mapId.equals(id)&&r.canJoin()).mapToInt(r->r.game().getPlayerCount()).max().orElse(0); }
    private static void refresh(GameMap map) {
        map.runningRooms=count(map.mapId);
        GameMap saved=MapManager.INSTANCE.getMap(map.mapId);
        if(saved!=null) saved.runningRooms=map.runningRooms;
    }
    public static void retire(MatchRoom r) { if(rooms.remove(r.dimension,r)) refresh(r.map); }
    public static void shutdown() {
        for(var r:all()) { with(r,()->{MatchResetManager.current().shutdown(); LootPointScanner.INSTANCE.cancel(r.dimension);return null;}); retire(r); }
        scope.remove(); lobby=new MatchRoom(null,0);
    }
    public static final String MATCH_CLOSED = "对局已经开始或正在结算，不能加入。";
    private static final String ROOM_FULL = "房间人数已满或剩余名额不足，无法安排全部报名玩家。";
    private static final String TEAM_FULL = "房间的红蓝阵营剩余名额无法容纳整队。";

    private record PartyCheck(Set<UUID> ids, String error) {
        PartyCheck(String error) { this(Set.of(), error); }
    }

    public static boolean canSeePublicList(ServerPlayer player) {
        Team team = TeamManager.INSTANCE.teamOf(player.getUUID());
        return team == null || team.isLeader(player.getUUID());
    }

    public static boolean publicMap(GameMap map) {
        return map != null && map.mapId != null && map.mapId.matches("[A-Za-z0-9_-]+");
    }

    private static PartyCheck checkParty(ServerPlayer leader, GameMap map) {
        MinecraftServer s=leader.server;
        if (!s.isSameThread()) throw new IllegalStateException("加入房间必须在服务端主线程执行");
        var mode = com.paimeng.battleroyale.game.mode.BattleModeRegistry.find(map.effectiveModeId());
        if (mode == null) return new PartyCheck("地图玩法未注册：" + map.effectiveModeId() + "。请安装对应的模式包或在地图编辑器里重新选择玩法。");
        if (!mode.playable()) return new PartyCheck("这张地图的玩法暂不可开局：" + map.effectiveModeId());
        if (mode instanceof AssaultMode && (map.assaultObjective == null || !map.assaultObjective.valid())) {
            return new PartyCheck("这张攻防地图尚未设置据点/保护区，请用据点工具圈选后保存地图。");
        }
        Team party=TeamManager.INSTANCE.teamOf(leader.getUUID());
        if (!canSeePublicList(leader)) return new PartyCheck("只有队长才能带队加入房间。");
        Set<UUID> ids=new LinkedHashSet<>(); ids.add(leader.getUUID());
        if(party!=null) for(var entry:party.membersInJoinOrder()) {
            if(s.getPlayerList().getPlayer(entry.playerId())==null) return new PartyCheck("队员离线，请等全员上线后再加入。");
            ids.add(entry.playerId());
        }
        if(ids.size()>(map.usesRedBlueTeams() ? map.getTdmTeamSize() : map.maxTeamSize)) return new PartyCheck("队伍超过本地图每队人数上限。");
        for(UUID id:ids) {
            var p=s.getPlayerList().getPlayer(id);
            for (var r : rooms.values()) {
                if (r.reservation.contains(id)) return new PartyCheck("你或队员的房间正在生成或加载，请勿重复加入。");
                if (r.members.contains(id)) return new PartyCheck(r.canJoin() ? "你或队员已在房间内，无需重复加入。" : MATCH_CLOSED);
            }
            if(GameWorldManager.isGameWorld(p.level().dimension()) || !p.isAlive()) return new PartyCheck("请全队先返回大厅再匹配。");
        }
        return new PartyCheck(ids, null);
    }

    private static String checkRoom(MinecraftServer server, MatchRoom room, Set<UUID> ids) {
        if (!room.canJoin()) return MATCH_CLOSED;
        if (!room.hasSpace(ids.size())) return ROOM_FULL;
        if (with(room, () -> ids.stream().anyMatch(MatchTeamManager.current()::wasEliminatedThisMatch))) {
            return "你或队员已退出本局，不能重新加入同一房间。";
        }
        if (room.mode() instanceof TeamDeathmatch && !with(room, () -> MatchTeamManager.current().canFitTdmParty(server, room.map, ids.size()))) {
            return TEAM_FULL;
        }
        return null;
    }

    public static String roomAvailability(ServerPlayer player, MatchRoom room) {
        var party = checkParty(player, room.map);
        return party.error() != null ? party.error() : checkRoom(player.server, room, party.ids());
    }

    public static String joinRoom(ServerPlayer player, MatchRoom room) {
        var party = checkParty(player, room.map);
        if (party.error() != null) return party.error();
        String error = checkRoom(player.server, room, party.ids());
        return error != null ? error : with(room, () -> admit(player.server, room, party.ids()));
    }

    private record Matchmaking(MatchRoom room, String error) {}

    private static Matchmaking matchmake(MinecraftServer server, GameMap map, Set<UUID> ids) {
        var mode = com.paimeng.battleroyale.game.mode.BattleModeRegistry.find(map.effectiveModeId());
        String unavailable = null;
        for (var r : rooms.values()) {
            if (!r.mapId.equals(map.mapId) || r.mode() != mode || !r.map.effectiveModeId().equals(map.effectiveModeId())) continue;
            String error = checkRoom(server, r, ids);
            if (error == null) return new Matchmaking(r, null);
            if (MATCH_CLOSED.equals(error)) {
                if (unavailable == null && (r.state == READY || r.state == RESETTING)) unavailable = error;
            } else if (!ROOM_FULL.equals(error) || !TEAM_FULL.equals(unavailable)) {
                unavailable = error;
            }
        }
        if (count(map.mapId) >= map.maxRooms) return new Matchmaking(null, unavailable != null ? unavailable
                : "没有可加入的房间，已达到并发上限。请用 /paimengmods br rooms 查看。");
        return new Matchmaking(null, null);
    }

    public static String mapAvailability(ServerPlayer player, GameMap map) {
        var party = checkParty(player, map);
        if (party.error() != null) return party.error();
        var match = matchmake(player.server, map, party.ids());
        if (match.room() != null || match.error() != null) return match.error();
        for (int i = 1; i <= 8; i++) {
            var key = GameWorldManager.roomDimension(map.mapId, i);
            if (!rooms.containsKey(key) && player.server.getLevel(key) == null) {
                return party.ids().size() <= map.getMaxPlayers() ? null : ROOM_FULL;
            }
        }
        return "没有空闲的房间编号。";
    }

    public static String join(ServerPlayer leader, GameMap map) {
        MinecraftServer s = leader.server;
        var party = checkParty(leader, map);
        if (party.error() != null) return party.error();
        var ids = party.ids();
        var match = matchmake(s, map, ids);
        if (match.error() != null) return match.error();
        if (match.room() != null) return with(match.room(), () -> admit(s, match.room(), ids));
        for(int i=1;i<=8;i++) {
            MatchRoom r=new MatchRoom(map.copy(),i);
            if(rooms.containsKey(r.dimension)||s.getLevel(r.dimension)!=null) continue;
            if (!r.hasSpace(ids.size())) return ROOM_FULL;
            r.reservation.addAll(ids);
            rooms.put(r.dimension,r); refresh(map);
            try { GameWorldManager.prepareRoom(s,r,ids); }
            catch(RuntimeException ex) { GameWorldManager.cancelRoom(s,r); return "无法创建房间："+ex.getMessage(); }
            tell(s,ids,"正在生成房间 "+r.roomId+"，就绪后全队一起进入。"); return null;
        }
        return "没有空闲的房间编号。";
    }
    private static void tell(MinecraftServer s,Collection<UUID> ids,String msg) {
        for(UUID id:ids) { var p=s.getPlayerList().getPlayer(id); if(p!=null) p.sendSystemMessage(BrText.of(msg)); }
    }
    private static String admit(MinecraftServer s, MatchRoom r, Set<UUID> ids) {
        List<ServerPlayer> batch=new ArrayList<>();
        for(UUID id:ids) {
            var p=s.getPlayerList().getPlayer(id);
            if(p==null||!p.isAlive()||GameWorldManager.isGameWorld(p.level().dimension())) return "队员状态变化，取消整队入场。";
            batch.add(p);
        }
        if (batch.isEmpty()) return "已取消整队入场。";
        if (!r.canJoin()) return MATCH_CLOSED;
        if (!r.hasSpace(batch.size())) return ROOM_FULL;
        for (var p : batch) {
            if (r.members.contains(p.getUUID()) || r.game().isJoined(p.getGameProfile().getName())) {
                return "你或队员已在房间内，无需重复加入。";
            }
        }
        Team party=TeamManager.INSTANCE.teamOf(batch.get(0).getUUID());
        if((party==null && ids.size()>1) || (party!=null && (!party.isLeader(batch.get(0).getUUID()) || !ids.equals(party.membersInJoinOrder().stream().map(Team.Entry::playerId).collect(java.util.stream.Collectors.toSet()))))) return "队伍已变化，请重新匹配。";
        boolean preparing = r.phase() == GamePhase.PREPARING;
        boolean assault = AssaultMode.selected();
        var teams = MatchTeamManager.current();
        Runnable tdmPlan = null;
        if (preparing && TeamDeathmatch.selected()) {
            tdmPlan = teams.planPreparingTdm(s, r.map, batch, party);
            if (tdmPlan == null) return TEAM_FULL;
        }
        try {
            for(var p:batch) {
                if (!r.game().join(p.getGameProfile().getName())) throw new IllegalStateException("无法登记名单");
                r.members.add(p.getUUID());
                if ((!preparing || assault) && MapQueue.current().join(p.getUUID(), r.mapId) != null) {
                    throw new IllegalStateException("无法登记等待队列");
                }
            }
            for(var p:batch) GameWorldManager.landInRoom(p,r);
        } catch(Exception | LinkageError ex) {
            BattleRoyaleMod.LOGGER.error("整队入场失败 {}",r.roomId,ex);
            for(var p:batch) {
                if (!r.members.contains(p.getUUID())) continue;
                try {
                    forget(p); MapQueue.current().leave(p.getUUID()); r.game().leave(p.getGameProfile().getName());
                } catch (RuntimeException | LinkageError e) {
                    InventoryIsolation.get(s).warn(p, "入场失败后撤销报名异常", e);
                } finally {
                    if (p.level().dimension() == r.dimension) GameWorldManager.leave(p);
                    else if (assault) GameWorldManager.recoverReturn(p);
                    else InventoryIsolation.get(s).onLeaveMatch(p);
                }
            }
            return "整队入场失败，已撤销报名。";
        }
        if (preparing && !assault) {
            int previousBots = r.game().pendingBotsToSpawn();
            if (tdmPlan != null) tdmPlan.run();
            else teams.addPreparingSquad(s, r.map, batch, party);
            StatsManager.current().addPreparingPlayers(s, batch, previousBots);
        } else if (party != null) {
            TeamSync.syncTeam(party, s);
        }
        for (var p : batch) {
            if (preparing) MatchPhaseSync.sendTo(p, GamePhase.PREPARING);
            WarmupManager.current().join(p);
            if (preparing) r.sendPrepareVote(p);
        }
        if (assault && r.phase().allowsRosterChange()) {
            for (var p : players(s)) AssaultMode.prompt(p);
        }
        tell(s,ids,"已加入房间 "+r.roomId);
        String names = String.join("、", batch.stream().map(p -> p.getGameProfile().getName()).toList());
        var existing = new LinkedHashSet<>(r.members);
        existing.removeAll(ids);
        tell(s, existing, names + " 已加入房间 " + r.roomId + "（" + r.game().getPlayerCount() + "/" + r.map.getMaxPlayers() + " 人）。");
        return null;
    }
    public static void forget(ServerPlayer p) {
        if (com.paimeng.battleroyale.game.mode.AssaultMode.selected()) {
            com.paimeng.battleroyale.game.mode.AssaultMode.forgetChoice(p.getUUID());
        }
        current().members.remove(p.getUUID());
    }
    public static boolean cancelReservation(ServerPlayer p) {
        for(var r:all()) if(r.reservation.contains(p.getUUID())) {
            tell(p.server,r.reservation,"已取消整队匹配。");
            for(UUID id:r.reservation) GameWorldManager.cancelPendingEnter(id);
            r.reservation.clear(); return true;
        }
        return false;
    }
    public static void disconnect(ServerPlayer p) {
        cancelReservation(p);
        if(current().phase()==GamePhase.WAITING) { forget(p); current().game().leave(p.getGameProfile().getName()); }
    }
    public static boolean validLogin(ServerPlayer p, ResourceKey<Level> key) {
        MatchRoom room=rooms.get(key);
        return room==null || (room.state==READY && room.members.contains(p.getUUID()));
    }
    public static boolean owns(ServerPlayer p) { return current().members.contains(p.getUUID()); }
    public static void tick(MinecraftServer s) {
        for(MatchRoom r:all()) try(var ignored=new Scope(r)) {
            if(r.state==LOADING) {
                try {
                    if(!GameWorldManager.roomLoaded(s,r)) {
                        if(++r.loadingTicks<600) continue;
                        throw new IllegalStateException("落点区块加载超时");
                    }
                    r.state=READY;
                    String error=admit(s,r,r.reservation);
                    if(error!=null) { tell(s,r.reservation,error); GameWorldManager.cancelRoom(s,r); }
                    r.reservation.clear();
                } catch(Exception ex) {
                    tell(s,r.reservation,"房间加载失败："+ex.getMessage()); GameWorldManager.cancelRoom(s,r);
                }
                continue;
            }
            if(r.state==RESETTING) { MatchResetManager.current().tick(s); continue; }
            if(r.state!=READY) continue;
            if (s.getTickCount() % 10 == 0) com.paimeng.battleroyale.game.mode.AssaultObjective.refresh(s, r.members);
            if (r.phase()==GamePhase.WAITING && r.game().getPlayerCount()==0) {
                r.game().requestStop(s);
                continue;
            }
            FrozenMode.tick(s); r.game().tick(s);
            if(r.state!=READY) continue;
            ZoneManager.current().tick(s); DownedManager.current().tick(s); WarmupManager.current().tick(s);
            r.evaluatePrepareVote(s, false);
            FlightManager.current().tick(s); BotManager.current().tick(s); MatchTeamManager.current().tick(s);
            VictoryFireworks.current().tick(s); TeammatePosSync.tick(s); MatchResetManager.current().tick(s);
            LootSpawner.current().tick(s); AirdropManager.current().tick(s); RedZoneManager.current().tick(s);
            RedZoneSync.tick(s); ReviveManager.current().tick(s); ZoneSync.tick(s);
        }
    }
}
