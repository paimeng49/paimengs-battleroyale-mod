package com.paimeng.battleroyale.game;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.game.mode.AssaultMode;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;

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
    public static BotManager current() { return RoomManager.service(BotManager.class, BotManager::new); }
    private record Slot(String name, GameMap map) {}
    private final Map<UUID,Slot> slots = new LinkedHashMap<>();
    private record TdmRespawn(Slot slot, int due) {}
    private final Map<UUID,TdmRespawn> tdmRespawns = new LinkedHashMap<>();

    public void queueTdmRespawn(ServerLevel level, BattleRoyaleBot bot, GameMap map) {
        UUID id = bot.getUUID();
        release(level, id);
        tdmRespawns.put(id, new TdmRespawn(new Slot(bot.getName().getString(), map),
                level.getServer().getTickCount() + map.tdmRespawnDelay * GameRules.TICKS_PER_SECOND));
    }

    private void tickTdm(MinecraftServer server) {
        var room = RoomManager.current();
        ServerLevel level = server.getLevel(room.dimension);
        if (level == null || (slots.isEmpty() && tdmRespawns.isEmpty())) return;
        var manager = MatchTeamManager.current();
        for (UUID id : List.copyOf(slots.keySet())) {
            BlockPos pos = com.paimeng.battleroyale.game.mode.TeamDeathmatch.botSpawn(level, manager.reservedTeamOf(id));
            if (pos != null && spawn(level, id, pos, Double.NaN)) manager.resyncStatusFor(id, server);
        }
        for (var it = tdmRespawns.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (server.getTickCount() < entry.getValue().due()) continue;
            UUID id = entry.getKey();
            BlockPos pos = com.paimeng.battleroyale.game.mode.TeamDeathmatch.botSpawn(level, manager.teamOf(id));
            if (pos == null) continue;
            var bot = spawnEntity(level, id, entry.getValue().slot(), pos, Double.NaN);
            if (bot != null) {
                track(level, bot);
                bot.faceZoneCenter();
                it.remove();
            }
        }
    }
    public void tickAssaultSpawns(ServerLevel level) {
        var manager = MatchTeamManager.current();
        for (UUID id : List.copyOf(slots.keySet())) {
            BlockPos pos = TeamDeathmatch.botSpawn(level, manager.reservedTeamOf(id));
            if (pos != null && spawn(level, id, pos, Double.NaN)) manager.resyncStatusFor(id, level.getServer());
        }
    }

    public BattleRoyaleBot respawnAssaultDefender(ServerLevel level, UUID id, String name) {
        var team = MatchTeamManager.current().teamOf(id);
        if (team == null || team.getTeamNumber() != AssaultMode.DEFEND) return null;
        var pos = TeamDeathmatch.botSpawn(level, team);
        if (pos == null) return null;
        var bot = spawnEntity(level, id, new Slot(name, RoomManager.current().map), pos, Double.NaN);
        if (bot != null) {
            track(level, bot);
            AssaultMode.onBotSpawn(bot, pos);
        }
        return bot;
    }

    private final Map<UUID,ChunkPos> tickets = new HashMap<>();
    private static final TicketType<UUID> BOT = TicketType.create("br_bot", UUID::compareTo, 80);
    /** [BR-BOT-WAVE] 每张地图自己的下一波触发时刻（tick），间隔由地图配置 botWaveIntervalSeconds 决定。 */
    private final Map<String,Integer> nextWaveByMap = new HashMap<>();
    private static final String[] NAMES = ("Alex Steve Aria Theo Iris Rin Finn Max Luna Mia Ava Kai Leon Nova " +
            "Jade Remy Leo Luca Ruby Owen Ezra Nora Milo Ella Alice Cole Ivy Felix Noah Maya Hugo Zoe").split(" ");
    public static String randomName() {
        var rng = java.util.concurrent.ThreadLocalRandom.current();
        return "Bot_" + NAMES[rng.nextInt(NAMES.length)] + "_" + NAMES[rng.nextInt(NAMES.length)];
    }
    public void reserve(UUID id,String name,GameMap map) {
        slots.put(id,new Slot(name,map));
        GameManager.current().pendingBotsToSpawn = slots.size();
    }
    private List<net.minecraft.world.item.ItemStack> tdmGuns;

    public void resetQueue() {
        tdmGuns = null;
        slots.clear();
        tdmRespawns.clear();
        nextWaveByMap.clear(); // [BR-BOT-WAVE] 跨局不带上旧排期
        GameManager.current().pendingBotsToSpawn = 0;
    }
    public void track(ServerLevel level,BattleRoyaleBot bot) {
        UUID id = bot.getUUID();
        ChunkPos pos = bot.chunkPosition(), old = tickets.put(id,pos);
        if(old!=null && !old.equals(pos)) level.getChunkSource().removeRegionTicket(BOT,old,2,id);
        level.getChunkSource().addRegionTicket(BOT,pos,2,id);
    }
    public void release(ServerLevel level,UUID id) {
        ChunkPos old = tickets.remove(id);
        if(old!=null) level.getChunkSource().removeRegionTicket(BOT,old,2,id);
        // 已入场名额不再回到重试池。
    }
    private Map<GameMap,List<UUID>> queues() {
        Map<GameMap,List<UUID>> result=new LinkedHashMap<>();
        slots.forEach((id,s)->{
            result.computeIfAbsent(s.map(),k->new ArrayList<>()).add(id);
        });
        return result;
    }
    public void startFlight(MinecraftServer server) {
        if(GameManager.current().getPhase()!=GamePhase.FLIGHT) return;
        queues().forEach((map,ids)->{
            ServerLevel world=server.getLevel(GameWorldManager.worldKey(map.mapId));
            if(world==null) return;
            var route=FlightManager.current().routeFor(world.dimension());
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
    public void startRunning(MinecraftServer server) {
        // [BR-BOT-WAVE] 进入running后清空排期：所有地图在第一个tick就打第一波，之后按各自间隔走。
        nextWaveByMap.clear();
    }
    public void tick(MinecraftServer server) {
        if(GameManager.current().getPhase()!=GamePhase.RUNNING) return;
        if (AssaultMode.selected()) return; // 攻防在判胜前集中处理本房间的生成重试。
        if (com.paimeng.battleroyale.game.mode.TeamDeathmatch.selected()) { tickTdm(server); return; }
        if(slots.isEmpty()) { GameManager.current().pendingBotsToSpawn=0; return; }
        // 池子计数以实际名额为准，防止跨局残留或对不上账。
        if(GameManager.current().pendingBotsToSpawn()!=slots.size())
            GameManager.current().pendingBotsToSpawn=slots.size();
        int now = server.getTickCount();
        queues().forEach((map,ids)->{
            // [BR-BOT-WAVE] 本图还没排期 = 开局第一波，直接触发；否则到点才触发。
            Integer due = nextWaveByMap.get(map.mapId);
            if(due!=null && now<due) return;
            // 排下一波：间隔取地图配置（秒），再随机加 0 ~ 一半的浮动，防止卡整点。
            int baseTicks = Math.max(1,map.botWaveIntervalSeconds)*20;
            int jitter = baseTicks/2;
            nextWaveByMap.put(map.mapId, now + baseTicks
                    + (jitter>0 ? java.util.concurrent.ThreadLocalRandom.current().nextInt(jitter+1) : 0));
            ServerLevel world=server.getLevel(GameWorldManager.worldKey(map.mapId));
            if(world==null) return;
            // 先尝试近场名额，避免只剩一人时被普通波次抢走。失败仍可用于普通补刷。
            int sent=0;
            var players=world.players().stream().filter(BattleRoyaleBot::canHarass).toList();
            for(int i=0;i<48 && sent==0 && !players.isEmpty();i++) {
                ServerPlayer target=players.get(world.random.nextInt(players.size()));
                BlockPos ground=spotInZone(world,map,target);
                if(ground!=null && spawn(world,ids.get(0),ground,Double.NaN,target)) sent++;
            }
            int quota=Math.min(ids.size(),sent+world.random.nextInt(2)+1);
            for(int i=0;i<96 && sent<quota;i++) {
                BlockPos ground=spotInZone(world,map,null);
                if(ground!=null && spawn(world,ids.get(sent),ground,Double.NaN)) sent++;
            }
        });
    }
    // 渐进落点：限定在当前白圈内随机取点，且距任何真实玩家至少防刷脸距离，防止凭空刷脸。
    private static BlockPos spotInZone(ServerLevel world,GameMap map,ServerPlayer target) {
        double cx,cz,radius;
        var zone=ZoneManager.current().runtimeAt(world.dimension());
        if(zone!=null && zone.liveRadius()>0) {
            cx=zone.liveCenterX(); cz=zone.liveCenterZ(); radius=zone.liveRadius();
        } else {
            cx=(Math.min(map.minX,map.maxX)+Math.max(map.minX,map.maxX))/2.0;
            cz=(Math.min(map.minZ,map.maxZ)+Math.max(map.minZ,map.maxZ))/2.0;
            radius=Math.min(Math.abs(map.maxX-map.minX),Math.abs(map.maxZ-map.minZ))/2.0;
        }
        if(zone!=null) {
            var white=zone.snapshot();
            if(white.whiteRadius()>0) {
                cx=white.whiteCenterX(); cz=white.whiteCenterZ(); radius=white.whiteRadius();
            }
        }
        int minX=Math.min(map.minX,map.maxX), maxX=Math.max(map.minX,map.maxX);
        int minZ=Math.min(map.minZ,map.maxZ), maxZ=Math.max(map.minZ,map.maxZ);
        var players=world.players();
        double angle=world.random.nextDouble()*Math.PI*2;
        double r=target==null ? radius*Math.sqrt(world.random.nextDouble()) : 15+35*world.random.nextDouble();
        int x=Mth.floor((target==null ? cx : target.getX())+Math.cos(angle)*r);
        int z=Mth.floor((target==null ? cz : target.getZ())+Math.sin(angle)*r);
        if(x<minX || x>maxX || z<minZ || z>maxZ || Math.hypot(x+.5-cx,z+.5-cz)>radius
                || (zone!=null && zone.isOutside(x+.5,z+.5))) return null;
        for(ServerPlayer p:players) {
            if(p.isSpectator() || !p.isAlive()) continue;
            double d=p.distanceToSqr(x+.5,p.getY(),z+.5);
            if(d<=25 || (p==target && d<225)) return null;
        }
        BlockPos pos=surface(world,x,z);
        if(pos!=null && target!=null && target.distanceToSqr(x+.5,pos.getY(),z+.5)>2500) return null;
        return pos;
    }
    // 强制加载区块后取 MOTION_BLOCKING 地表：头顶两格空、脚下实心、不在水/岩浆上即可。
    private static BlockPos surface(ServerLevel w,int x,int z) {
        w.getChunk(x>>4,z>>4);
        BlockPos p=w.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING,new BlockPos(x,0,z));
        if(p.getY()<=w.getMinBuildHeight() || p.getY()>=w.getMaxBuildHeight()) return null;
        if(!w.isEmptyBlock(p) || !w.isEmptyBlock(p.above())) return null;
        var floor=w.getBlockState(p.below());
        if(!floor.isFaceSturdy(w,p.below(),net.minecraft.core.Direction.UP) || !floor.getFluidState().isEmpty()
                || !w.getWorldBorder().isWithinBounds(p) || w.isOutsideBuildHeight(p.above())) return null;
        if(!w.getFluidState(p).isEmpty() || !w.getFluidState(p.above()).isEmpty()) return null;
        return p;
    }
    private boolean spawn(ServerLevel level,UUID id,BlockPos ground,double altitude) {
        return spawn(level,id,ground,altitude,null);
    }
    private boolean spawn(ServerLevel level,UUID id,BlockPos ground,double altitude,ServerPlayer target) {
        Slot slot=slots.get(id);
        if(slot==null) return false;
        BattleRoyaleBot bot = spawnEntity(level, id, slot, ground, altitude);
        if (bot == null) return false;
        slots.remove(id);
        GameManager.current().pendingBotsToSpawn--;
        MatchTeamManager.current().admitBot(id,slot.name());
        StatsManager.current().botJoined(id);
        track(level,bot);
        // 兜底防卡：落地生成的人机立刻朝向白圈中心并拿到寻路目标。
        if (AssaultMode.selected()) AssaultMode.onBotSpawn(bot, ground);
        else if(target!=null) bot.harass(target);
        else if(!Double.isFinite(altitude)) bot.faceZoneCenter();
        return true;
    }
    private BattleRoyaleBot spawnEntity(ServerLevel level, UUID id, Slot slot, BlockPos ground, double altitude) {
        BattleRoyaleBot bot=new BattleRoyaleBot(ModEntities.BATTLE_ROYALE_BOT,level);
        bot.setUUID(id);
        bot.setCustomName(Component.literal(slot.name()));
        bot.setCustomNameVisible(true);
        bot.map=slot.map();
        bot.prepareSpawn(ground,altitude);
        if(!level.noCollision(bot,bot.getBoundingBox()) || level.containsAnyLiquid(bot.getBoundingBox())) return null;
        if (TeamDeathmatch.selected()) {
            if (tdmGuns == null) {
                tdmGuns = com.paimeng.battleroyale.game.mode.TdmTerminalPool.resolve(slot.map()).groups()
                        .stream().flatMap(List::stream).filter(BotGun::usable).toList();
            }
            bot.equipGun(tdmGuns);
        }
        return level.addFreshEntity(bot) ? bot : null;
    }
    public void clear(MinecraftServer server) {
        if(server!=null) for(ServerLevel level:RoomManager.levels(server)) {
            List<BattleRoyaleBot> bots=new ArrayList<>();
            for(var e:level.getAllEntities()) if(e instanceof BattleRoyaleBot bot) bots.add(bot);
            for(var bot:bots) { release(level,bot.getUUID()); bot.discard(); }
        }
        tickets.clear();
        resetQueue();
    }
}
