package com.paimeng.battleroyale.game;

import com.paimeng.battleroyale.entity.*;
import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.zone.ZoneManager;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import java.util.*;

public final class BotManager {
    private record Slot(String name, GameMap map) {}
    private static final Map<UUID,Slot> slots = new LinkedHashMap<>();
    private static final Map<UUID,ChunkPos> tickets = new HashMap<>();
    private static final TicketType<UUID> BOT = TicketType.create("br_bot", UUID::compareTo, 80);
    private static int nextWave;
    private static final String[] NAMES = ("Alex Steve Aria Theo Iris Rin Finn Max Luna Mia Ava Kai Leon Nova " +
            "Jade Remy Leo Luca Ruby Owen Ezra Nora Milo Ella Alice Cole Ivy Felix Noah Maya Hugo Zoe").split(" ");
    public static String randomName() {
        var rng = java.util.concurrent.ThreadLocalRandom.current();
        return "Bot_" + NAMES[rng.nextInt(NAMES.length)] + "_" + NAMES[rng.nextInt(NAMES.length)];
    }
    public static void reserve(UUID id,String name,GameMap map) {
        slots.put(id,new Slot(name,map));
        GameManager.INSTANCE.pendingBotsToSpawn = slots.size();
    }
    public static void resetQueue() {
        slots.clear();
        GameManager.INSTANCE.pendingBotsToSpawn = 0;
    }
    public static void track(ServerLevel level,BattleRoyaleBot bot) {
        UUID id = bot.getUUID();
        ChunkPos pos = bot.chunkPosition(), old = tickets.put(id,pos);
        if(old!=null && !old.equals(pos)) level.getChunkSource().removeRegionTicket(BOT,old,2,id);
        level.getChunkSource().addRegionTicket(BOT,pos,2,id);
    }
    public static void release(ServerLevel level,UUID id) {
        ChunkPos old = tickets.remove(id);
        if(old!=null) level.getChunkSource().removeRegionTicket(BOT,old,2,id);
        // 已入场名额不再回到重试池。
    }
    private static Map<GameMap,List<UUID>> queues() {
        Map<GameMap,List<UUID>> result=new LinkedHashMap<>();
        slots.forEach((id,s)->{
            result.computeIfAbsent(s.map(),k->new ArrayList<>()).add(id);
        });
        return result;
    }
    public static void startFlight(MinecraftServer server) {
        if(GameManager.INSTANCE.getPhase()!=GamePhase.FLIGHT) return;
        queues().forEach((map,ids)->{
            ServerLevel world=server.getLevel(GameWorldManager.worldKey(map.mapId));
            if(world==null) return;
            var route=FlightManager.INSTANCE.routeFor(world.dimension());
            if(route==null) return;
            int quota=Math.max(1,Math.round(ids.size()*.3f));
            int sent=0;
            for(int i=0;i<quota*8 && sent<quota;i++) {
                double t=world.random.nextDouble();
                int x=Mth.floor(Mth.lerp(t,route.ax,route.bx)), z=Mth.floor(Mth.lerp(t,route.az,route.bz));
                BlockPos ground=surface(world,x,z);
                if(ground!=null && spawn(world,ids.get(sent),ground,route.flightY)) sent++;
            }
        });
    }
    public static void startRunning(MinecraftServer server) { nextWave=server.getTickCount()+20; }
    public static void tick(MinecraftServer server) {
        if(GameManager.INSTANCE.getPhase()!=GamePhase.RUNNING) return;
        if(slots.isEmpty()) { GameManager.INSTANCE.pendingBotsToSpawn=0; return; }
        // 池子计数以实际名额为准，防止跨局残留或对不上账。
        if(GameManager.INSTANCE.pendingBotsToSpawn()!=slots.size())
            GameManager.INSTANCE.pendingBotsToSpawn=slots.size();
        if(server.getTickCount()<nextWave) return;
        // 低频渐进：下一波在 120~180 秒（2400~3600 tick）后的随机时刻触发。
        nextWave=server.getTickCount()+java.util.concurrent.ThreadLocalRandom.current().nextInt(1200)+2400;
        queues().forEach((map,ids)->{
            ServerLevel world=server.getLevel(GameWorldManager.worldKey(map.mapId));
            if(world==null) return;
            // 每次触发最多只补 1~2 个人机，剩下的留在重试池等下一波。
            int quota=Math.min(ids.size(),world.random.nextInt(2)+1);
            int sent=0;
            for(int i=0;i<96 && sent<quota;i++) {
                BlockPos ground=spotInZone(world,map);
                if(ground!=null && spawn(world,ids.get(sent),ground,Double.NaN)) sent++;
            }
        });
    }
    // 渐进落点：限定在当前白圈内随机取点，且距任何真实玩家至少 40 格，防止凭空刷脸。
    private static BlockPos spotInZone(ServerLevel world,GameMap map) {
        double cx,cz,radius;
        var zone=ZoneManager.INSTANCE.runtimeAt(world.dimension());
        if(zone!=null && zone.liveRadius()>0) {
            cx=zone.liveCenterX(); cz=zone.liveCenterZ(); radius=zone.liveRadius();
        } else {
            cx=(Math.min(map.minX,map.maxX)+Math.max(map.minX,map.maxX))/2.0;
            cz=(Math.min(map.minZ,map.maxZ)+Math.max(map.minZ,map.maxZ))/2.0;
            radius=Math.min(Math.abs(map.maxX-map.minX),Math.abs(map.maxZ-map.minZ))/2.0;
        }
        radius=Math.max(8.0,radius-4.0); // 稍微内缩，避免贴着毒边刷
        int minX=Math.min(map.minX,map.maxX), maxX=Math.max(map.minX,map.maxX);
        int minZ=Math.min(map.minZ,map.maxZ), maxZ=Math.max(map.minZ,map.maxZ);
        var players=world.players();
        double angle=world.random.nextDouble()*Math.PI*2;
        double r=radius*Math.sqrt(world.random.nextDouble()); // 均匀分布在圆内
        int x=Mth.clamp(Mth.floor(cx+Math.cos(angle)*r),minX,maxX);
        int z=Mth.clamp(Mth.floor(cz+Math.sin(angle)*r),minZ,maxZ);
        for(ServerPlayer p:players) {
            if(p.distanceToSqr(x+0.5,p.getY(),z+0.5)<40.0*40.0) return null; // 距真人不足 40 格，作废重试
        }
        return surface(world,x,z);
    }
    // 强制加载区块后取 MOTION_BLOCKING 地表：头顶两格空、脚下实心、不在水/岩浆上即可。
    private static BlockPos surface(ServerLevel w,int x,int z) {
        w.getChunk(x>>4,z>>4);
        BlockPos p=w.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING,new BlockPos(x,0,z));
        if(p.getY()<=w.getMinBuildHeight() || p.getY()>=w.getMaxBuildHeight()) return null;
        if(!w.isEmptyBlock(p) || !w.isEmptyBlock(p.above())) return null;
        var floor=w.getBlockState(p.below());
        if(!floor.isSolid() || floor.liquid()) return null;
        if(!w.getFluidState(p).isEmpty() || !w.getFluidState(p.above()).isEmpty()) return null;
        return p;
    }
    private static boolean spawn(ServerLevel level,UUID id,BlockPos ground,double altitude) {
        Slot slot=slots.get(id);
        BattleRoyaleBot bot=new BattleRoyaleBot(ModEntities.BATTLE_ROYALE_BOT,level);
        bot.setUUID(id);
        bot.setCustomName(Component.literal(slot.name()));
        bot.setCustomNameVisible(true);
        bot.map=slot.map();
        bot.prepareSpawn(ground,altitude);
        boolean success=level.addFreshEntity(bot);
        if(!success) return false;
        slots.remove(id);
        GameManager.INSTANCE.pendingBotsToSpawn--;
        MatchTeamManager.INSTANCE.admitBot(id,slot.name());
        StatsManager.INSTANCE.botJoined(id);
        track(level,bot);
        // 兜底防卡：落地生成的人机立刻朝向白圈中心并拿到寻路目标。
        if(!Double.isFinite(altitude)) bot.faceZoneCenter();
        return true;
    }
    public static void clear(MinecraftServer server) {
        if(server!=null) for(ServerLevel level:server.getAllLevels()) {
            List<BattleRoyaleBot> bots=new ArrayList<>();
            for(var e:level.getAllEntities()) if(e instanceof BattleRoyaleBot bot) bots.add(bot);
            for(var bot:bots) { release(level,bot.getUUID()); bot.discard(); }
        }
        tickets.clear();
        resetQueue();
    }
}
