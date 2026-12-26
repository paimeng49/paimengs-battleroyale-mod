package com.paimeng.battleroyale.match;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.*;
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
    public static int waiting(String id) { return rooms.values().stream().filter(r->r.mapId.equals(id)&&r.accepts(1)).mapToInt(r->r.game().getPlayerCount()).max().orElse(0); }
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
    public static String join(ServerPlayer leader, GameMap map) {
        var mode = com.paimeng.battleroyale.game.mode.BattleModeRegistry.find(map.effectiveModeId());
        if (mode == null) return "地图玩法未注册：" + map.effectiveModeId() + "。请安装对应的模式包或在地图编辑器里重新选择玩法。";
        if (!mode.playable()) return "这张地图的玩法暂不可开局：" + map.effectiveModeId();
        if (mode instanceof com.paimeng.battleroyale.game.mode.AssaultMode && (map.assaultObjective == null || !map.assaultObjective.valid())) {
            return "这张攻防地图尚未设置据点/保护区，请用据点工具圈选后保存地图。";
        }
        MinecraftServer s=leader.server;
        Team party=TeamManager.INSTANCE.teamOf(leader.getUUID());
        Set<UUID> ids=new LinkedHashSet<>(); ids.add(leader.getUUID());
        if(party!=null) for(var entry:party.membersInJoinOrder()) {
            if(s.getPlayerList().getPlayer(entry.playerId())==null) return "队员离线，请等全员上线后再加入。";
            ids.add(entry.playerId());
        }
        if(ids.size()>(map.usesRedBlueTeams() ? map.getTdmTeamSize() : map.maxTeamSize)) return "队伍超过本地图每队人数上限。";
        for(UUID id:ids) {
            var p=s.getPlayerList().getPlayer(id);
            if(GameWorldManager.isGameWorld(p.level().dimension()) || !p.isAlive()) return "请全队先返回大厅再匹配。";
            for(var r:rooms.values()) if(r.reservation.contains(id)||r.members.contains(id)) return "你或队员已有房间，请先退出。";
        }
        for(var r:rooms.values()) if(r.mapId.equals(map.mapId) && r.mode() == mode && r.map.effectiveModeId().equals(map.effectiveModeId()) && r.accepts(ids.size())) {
            if (r.map.usesRedBlueTeams() && !with(r, () -> MatchTeamManager.current().canFitTdmParty(s, r.map, ids.size()))) continue;
            return with(r,()->admit(s,r,ids));
        }
        if(count(map.mapId)>=map.maxRooms) return "没有可加入的房间，已达到并发上限。请用 /paimengmods br rooms 查看。";
        for(int i=1;i<=8;i++) {
            MatchRoom r=new MatchRoom(map.copy(),i);
            if(rooms.containsKey(r.dimension)||s.getLevel(r.dimension)!=null) continue;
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
        if(batch.isEmpty()||!r.accepts(batch.size())) return "房间无法容纳整队。";
        Team party=TeamManager.INSTANCE.teamOf(batch.get(0).getUUID());
        if((party==null && ids.size()>1) || (party!=null && (!party.isLeader(batch.get(0).getUUID()) || !ids.equals(party.membersInJoinOrder().stream().map(Team.Entry::playerId).collect(java.util.stream.Collectors.toSet()))))) return "队伍已变化，请重新匹配。";
        try {
            for(var p:batch) {
                if(MapQueue.current().join(p.getUUID(),r.mapId)!=null || !r.game().join(p.getGameProfile().getName())) throw new IllegalStateException("无法登记名单");
                r.members.add(p.getUUID());
            }
            for(var p:batch) GameWorldManager.landInRoom(p,r);
        } catch(Exception ex) {
            BattleRoyaleMod.LOGGER.error("整队入场失败 {}",r.roomId,ex);
            for(var p:batch) {
                forget(p); MapQueue.current().leave(p.getUUID()); r.game().leave(p.getGameProfile().getName());
                if(p.level().dimension()==r.dimension) GameWorldManager.leave(p);
                else InventoryIsolation.INSTANCE.onLeaveMatch(p);
            }
            return "整队入场失败，已撤销报名。";
        }
        if(party!=null) TeamSync.syncTeam(party,s);
        for(var p:batch) WarmupManager.current().join(p);
        if (r.phase() == GamePhase.WAITING && com.paimeng.battleroyale.game.mode.AssaultMode.selected()) {
            for (var p : players(s)) com.paimeng.battleroyale.game.mode.AssaultMode.prompt(p);
        }
        tell(s,ids,"已加入房间 "+r.roomId); return null;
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
            FlightManager.current().tick(s); BotManager.current().tick(s); MatchTeamManager.current().tick(s);
            VictoryFireworks.current().tick(s); TeammatePosSync.tick(s); MatchResetManager.current().tick(s);
            LootSpawner.current().tick(s); AirdropManager.current().tick(s); RedZoneManager.current().tick(s);
            RedZoneSync.tick(s); ReviveManager.current().tick(s); ZoneSync.tick(s);
        }
    }
}
