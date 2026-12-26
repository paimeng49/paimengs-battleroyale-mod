package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.entity.BattleRoyaleBot;
import com.paimeng.battleroyale.event.GameStateChangedEvent;
import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.item.MedicationManager;
import com.paimeng.battleroyale.item.SpeedBoostManager;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.match.MatchRoom;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.team.MatchTeam;
import com.paimeng.battleroyale.team.MatchTeamManager;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.stream.Collectors;

/** 处理器无状态；比分、复活队列和出生点都由当前房间持有。 */
public final class TeamDeathmatch implements GameModeHandler {
    private static final int START_PROTECTION_TICKS = 40;
    private static final int RESPAWN_PROTECTION_TICKS = GameRules.TICKS_PER_SECOND;
    private static final int SEARCH_RADIUS = 32;
    private static final Map<Integer, String> STREAK_TIERS = Map.of(2, "二连", 3, "三连", 4, "四连", 5, "五连");
    private static final int GODLIKE_STREAK = 6;
    private record StreakNotice(int count, String name) {}
    private record Spawn(BlockPos anchor, List<BlockPos> seats, boolean marked) {}
    private static final class State {
        final Map<Integer, Integer> teamKills = new TreeMap<>();
        final Map<UUID, Integer> killStreak = new HashMap<>();
        final Map<UUID, StreakNotice> streakNotices = new LinkedHashMap<>();
        int streakNoticeTick;
        final Map<Integer, Spawn> spawns = new LinkedHashMap<>();
        final Map<UUID, BlockPos> initial = new LinkedHashMap<>();
        final Map<UUID, Integer> pending = new LinkedHashMap<>();
        final Map<UUID, Integer> protectedUntil = new HashMap<>();
        String lastError;
        int lastErrorTick;
        Integer winner;
    }

    @Override public String modeId() { return BattleModeRegistry.TDM; }
    @Override public String displayName() { return "团队竞技"; }

    public static boolean selected() { return RoomManager.current().mode() instanceof TeamDeathmatch; }
    private static State state() { return RoomManager.service(State.class, State::new); }

    public static int teamKills(int teamNumber) { return state().teamKills.getOrDefault(teamNumber, 0); }
    public static void clearTeamKills() { state().teamKills.clear(); }

    public static String validateMap(GameMap map) {
        if (map.tdmKillTarget < 1 || map.tdmKillTarget > GameMap.MAX_TDM_KILL_TARGET
                || map.tdmRespawnDelay < 1 || map.tdmRespawnDelay > GameMap.MAX_TDM_RESPAWN_DELAY) {
            return "目标击杀数或复活延迟超出范围。";
        }
        return null;
    }

    public static void reportStartError(MinecraftServer server, String error, boolean forced) {
        State state = state();
        MatchRoom room = RoomManager.current();
        int now = room.game().getTotalTicks();
        if (!forced && error.equals(state.lastError) && now - state.lastErrorTick < 600) return;
        state.lastError = error;
        state.lastErrorTick = now;
        for (ServerPlayer player : RoomManager.players(server)) {
            player.sendSystemMessage(Component.literal("【团队竞技】未开局：" + error));
        }
        BattleRoyaleMod.LOGGER.warn("[BR-TDM] 房间 {} 未开局：{}", room.roomId, error);
    }

    /** 根据现有分队结果，在真正进入 RUNNING 前一次性为在线参赛者找好落点。 */
    public static String prepareSpawns(MinecraftServer server) {
        MatchRoom room = RoomManager.current();
        ServerLevel level = server.getLevel(room.dimension);
        if (level == null) return "比赛维度还没加载好。";
        Map<Integer, List<ServerPlayer>> groups = new TreeMap<>();
        var manager = MatchTeamManager.current();
        for (MatchTeam team : manager.teams()) {
            groups.put(team.getTeamNumber(), new ArrayList<>());
            for (UUID id : team.memberIds()) {
                ServerPlayer player = RoomManager.player(server, id);
                if (player != null && participant(room, player) && player.isAlive()) {
                    groups.computeIfAbsent(team.getTeamNumber(), ignored -> new ArrayList<>()).add(player);
                }
            }
        }
        if (!groups.keySet().equals(Set.of(1, 2))) return "无法组成红蓝两队。";
        State state = state();
        state.initial.clear();
        state.spawns.clear();
        GameMap map = room.map;
        int minX = Math.min(map.spawnAreaSet ? map.spawnMinX : map.minX, map.spawnAreaSet ? map.spawnMaxX : map.maxX);
        int maxX = Math.max(map.spawnAreaSet ? map.spawnMinX : map.minX, map.spawnAreaSet ? map.spawnMaxX : map.maxX);
        int minZ = Math.min(map.spawnAreaSet ? map.spawnMinZ : map.minZ, map.spawnAreaSet ? map.spawnMaxZ : map.maxZ);
        int maxZ = Math.max(map.spawnAreaSet ? map.spawnMinZ : map.minZ, map.spawnAreaSet ? map.spawnMaxZ : map.maxZ);
        int cx = map.spawnSet && !map.spawnAreaSet ? Mth.floor(map.spawnX) : minX + (maxX - minX) / 2;
        int cz = map.spawnSet && !map.spawnAreaSet ? Mth.floor(map.spawnZ) : minZ + (maxZ - minZ) / 2;
        cx = Mth.clamp(cx, minX, maxX);
        cz = Mth.clamp(cz, minZ, maxZ);
        int refY = map.spawnSet ? Mth.floor(map.spawnY) : level.getHeight(Heightmap.Types.MOTION_BLOCKING, cx, cz);
        List<BlockPos> candidates = new ArrayList<>();
        for (int x = Math.max(minX, cx - SEARCH_RADIUS); x <= Math.min(maxX, cx + SEARCH_RADIUS); x += 2) {
            for (int z = Math.max(minZ, cz - SEARCH_RADIUS); z <= Math.min(maxZ, cz + SEARCH_RADIUS); z += 2) {
                BlockPos spot = column(level, x, z, refY);
                if (spot != null) candidates.add(spot);
            }
        }
        boolean assault = room.mode() instanceof AssaultMode;
        Set<BlockPos> reserved = new HashSet<>();
        double axis = maxX - minX >= maxZ - minZ ? 0 : Math.PI / 2;
        for (var group : groups.entrySet()) {
            int teamIndex = group.getKey() - 1;
            MatchTeam team = manager.teams().stream().filter(t -> t.getTeamNumber() == group.getKey()).findFirst().orElseThrow();
            int humans = group.getValue().size();
            int needed = humans + manager.reservedBotsFor(team);
            if (needed == 0) return MatchTeamManager.tdmTeamName(group.getKey()) + "没有在线参赛者或可填充的人机。";
            // 攻防人机可分批从同一出生点出发；未刷出的名额留在房间重试池。
            if (assault) needed = Math.max(1, humans);
            var marked = group.getKey() == 1 ? map.redSpawnPoints : map.blueSpawnPoints;
            double angle = axis + 2 * Math.PI * teamIndex / groups.size();
            double ax = cx + Math.cos(angle) * Math.min(24, (maxX - minX) / 2.0);
            double az = cz + Math.sin(angle) * Math.min(24, (maxZ - minZ) / 2.0);
            candidates.sort(Comparator.comparingDouble(p -> p.distToCenterSqr(ax + 0.5, refY + 0.5, az + 0.5)));
            List<BlockPos> seats = new ArrayList<>();
            List<BlockPos> teamCandidates = candidates;
            if (marked != null && !marked.isEmpty()) {
                Set<BlockPos> near = new LinkedHashSet<>();
                for (var point : marked) {
                    BlockPos pos = point.pos();
                    if (!insideMap(map, pos)) continue;
                    level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
                    if (safe(level, pos)) near.add(pos);
                }
                for (int radius = 1; radius <= 4; radius++) {
                    for (var point : marked) {
                        BlockPos pos = point.pos();
                        if (!insideMap(map, pos)) continue;
                        for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                            BlockPos offset = pos.offset(dx, 0, dz);
                            if (insideMap(map, offset) && safe(level, offset)) near.add(offset);
                        }
                    }
                }
                teamCandidates = new ArrayList<>(near);
            }
            boolean custom = !teamCandidates.isEmpty() && teamCandidates != candidates;
            var ordered = new LinkedHashSet<>(teamCandidates);
            if (!assault) ordered.addAll(candidates);
            if (assault && !custom) return MatchTeamManager.tdmTeamName(group.getKey()) + "没有可用的阵营出生点。";
            for (BlockPos spot : ordered) {
                if (!reserved.contains(spot) && vacant(level, spot, null)) {
                    reserved.add(spot);
                    seats.add(spot);
                    if (seats.size() <= humans) state.initial.put(group.getValue().get(seats.size() - 1).getUUID(), spot);
                    if (seats.size() == needed) break;
                }
            }
            if (seats.size() != needed) {
                return MatchTeamManager.tdmTeamName(group.getKey()) + "安全落点不足，请标记更多平坦出生点。";
            }
            var respawnSeats = new LinkedHashSet<>(seats);
            if (custom) for (BlockPos spot : teamCandidates) if (!reserved.contains(spot)) respawnSeats.add(spot);
            state.spawns.put(group.getKey(), new Spawn(seats.get(0), List.copyOf(respawnSeats), custom));
        }
        return null;
    }

    @Override public void onMatchStart(MatchRoom room) {
        State state = state();
        state.winner = null;
        state.pending.clear();
        state.protectedUntil.clear();
        state.teamKills.clear();
        state.killStreak.clear();
        state.streakNotices.clear();
        MatchTeamManager.current().teams().forEach(team -> state.teamKills.put(team.getTeamNumber(), 0));
    }

    public static void placeStartingPlayers(MinecraftServer server) {
        State state = state();
        for (var entry : state.initial.entrySet()) {
            ServerPlayer player = RoomManager.player(server, entry.getKey());
            if (player != null) {
                enterCombat(player, entry.getValue(), START_PROTECTION_TICKS);
                MatchTeam team = MatchTeamManager.current().teamOf(player.getUUID());
                if (team != null) player.sendSystemMessage(Component.literal("【团队竞技】你加入了"
                        + MatchTeamManager.tdmTeamName(team.getTeamNumber()) + "，先达到 "
                        + RoomManager.current().map.tdmKillTarget + " 击杀的阵营获胜。"));
            }
        }
        // 准备期间断线的参赛者重连后也要回到阵营出生点。
        var teams = MatchTeamManager.current();
        for (UUID id : teams.assignedPlayerIds()) {
            if (!state.initial.containsKey(id)) state.pending.put(id, GameManager.current().getTotalTicks());
        }
        state.initial.clear();
    }

    static Map<UUID, BlockPos> takeInitialSpawns() {
        var initial = state().initial;
        var result = Map.copyOf(initial);
        initial.clear();
        return result;
    }

    static BlockPos teamSpawn(ServerPlayer player, int number) {
        Spawn spawn = state().spawns.get(number);
        return spawn == null ? null : respawnSpot(player.serverLevel(), spawn, player);
    }

    private static boolean participant(MatchRoom room, ServerPlayer player) {
        return room.dimension == player.level().dimension() && RoomManager.owns(player)
                && room.game().isJoined(player.getGameProfile().getName());
    }

    /** true 表示接管致命伤害：使用活实体暂时旁观，不产生原版掉落或死亡箱。 */
    public static boolean interceptDeath(ServerPlayer victim, DamageSource source) {
        MatchRoom room = RoomManager.current();
        if (!selected() || !participant(room, victim)) return false;
        if (room.phase() == GamePhase.ENDED || room.phase() == GamePhase.RESETTING) {
            victim.setHealth(Math.max(1, victim.getHealth()));
            return true;
        }
        if (room.phase() != GamePhase.RUNNING) return false;
        MatchTeam victimTeam = MatchTeamManager.current().teamOf(victim.getUUID());
        if (victimTeam == null) return false;
        State state = state();
        if (state.pending.containsKey(victim.getUUID()) || protectedNow(room, victim.getUUID())) {
            victim.setHealth(Math.max(1, victim.getHealth()));
            return true;
        }
        int delay = room.map.tdmRespawnDelay;
        state.pending.put(victim.getUUID(), room.game().getTotalTicks() + delay * GameRules.TICKS_PER_SECOND);
        TdmTeleportEffects.spawnDeathTeleportEffect(victim, victimTeam);
        victim.setHealth(1);
        victim.stopRiding();
        victim.stopUsingItem();
        MedicationManager.INSTANCE.abortAllOf(victim.getUUID());
        victim.removeAllEffects();
        SpeedBoostManager.remove(victim);
        victim.clearFire();
        victim.setDeltaMovement(Vec3.ZERO);
        GameModeManager.INSTANCE.forceSpectatorAfterRespawn(victim);
        victim.displayClientMessage(Component.literal(delay + " 秒后返回队伍出生点"), true);

        scoreKill(room, victim, source, victimTeam, victim.server);
        return true;
    }

    public static boolean interceptBotDeath(BattleRoyaleBot bot, DamageSource source, ServerLevel level) {
        if (!selected()) return false;
        MatchRoom room = RoomManager.current();
        MatchTeam team = MatchTeamManager.current().teamOf(bot.getUUID());
        if (room.phase() == GamePhase.RUNNING && team != null) {
            BotManager.current().queueTdmRespawn(level, bot, room.map);
            scoreKill(room, bot, source, team, level.getServer());
        }
        bot.discard();
        return true;
    }

    public static BlockPos botSpawn(ServerLevel level, MatchTeam team) {
        Spawn spawn = team == null ? null : state().spawns.get(team.getTeamNumber());
        return spawn == null ? null : respawnSpot(level, spawn, null);
    }

    private static void scoreKill(MatchRoom room, LivingEntity victim, DamageSource source,
                                  MatchTeam victimTeam, MinecraftServer server) {
        State state = state();
        state.killStreak.remove(victim.getUUID());
        LivingEntity attacker = KillFeed.resolveKiller(victim, source);
        if (attacker == null || attacker == victim || attacker.level() != victim.level()) return;
        if (!(attacker instanceof BattleRoyaleBot) && !(attacker instanceof ServerPlayer player && participant(room, player))) return;
        MatchTeam team = MatchTeamManager.current().teamOf(attacker.getUUID());
        if (team == null || team == victimTeam) return;
        int newScore = state.teamKills.merge(team.getTeamNumber(), 1, Integer::sum);
        UUID attackerId = attacker.getUUID();
        StatsManager.current().onTeamDeathmatchKill(server, attackerId);
        KillFeed.current().announceTeamDeathmatchKill(victim, attacker, source);
        // 死后命中的弹道仍按原规则计分，但不能为下一条命积攒连杀。
        if (attacker.isAlive() && !state.pending.containsKey(attackerId)) {
            int count = state.killStreak.merge(attackerId, 1, Integer::sum);
            if (count == GODLIKE_STREAK || STREAK_TIERS.containsKey(count)) {
                queueStreakNotice(state, server, attacker, count);
            }
        }
        BattleRoyaleMod.LOGGER.info("[BR-TDM] 房间 {} {} {}/{}，{} 击杀 {}", room.roomId,
                MatchTeamManager.tdmTeamName(team.getTeamNumber()), newScore, room.map.tdmKillTarget,
                attacker.getName().getString(), victim.getName().getString());
        if (newScore >= room.map.tdmKillTarget && state.winner == null) {
            state.winner = team.getTeamNumber();
            showVictory(room, server, state.winner, scoreText(state));
            room.game().requestStop(server);
        }
    }

    private static void queueStreakNotice(State state, MinecraftServer server, LivingEntity attacker, int count) {
        int tick = server.getTickCount();
        if (state.streakNoticeTick != tick) {
            flushStreakNotices(state, server);
            state.streakNoticeTick = tick;
        }
        state.streakNotices.merge(attacker.getUUID(), new StreakNotice(count, attacker.getName().getString()),
                (old, next) -> next.count() >= old.count() ? next : old);
    }

    /** 同一服务器刻每人只保留最高档，整间房合并成一条消息和一次提示音。 */
    private static void flushStreakNotices(State state, MinecraftServer server) {
        if (state.streakNotices.isEmpty()) return;
        String message = state.streakNotices.values().stream().map(notice -> notice.count() >= GODLIKE_STREAK
                ? "[超神] " + notice.name() + " 无人能挡！"
                : "[连杀] " + notice.name() + " 达成 " + STREAK_TIERS.get(notice.count()) + "！")
                .collect(Collectors.joining("  ·  "));
        state.streakNotices.clear();
        Component text = Component.literal(message).withStyle(ChatFormatting.GOLD);
        for (ServerPlayer player : RoomManager.players(server)) {
            if (!RoomManager.owns(player)) continue;
            player.displayClientMessage(text, false);
            player.playNotifySound(SoundEvents.NOTE_BLOCK_CHIME.value(), SoundSource.MASTER, 0.8f, 1.5f);
        }
    }

    public static void onPhaseChanged(GameStateChangedEvent event) {
        if (event.from() != GamePhase.RUNNING || !selected()) return;
        State state = state();
        flushStreakNotices(state, event.server()); // 达到胜利分数的最后一杀也能播报。
        state.killStreak.clear();
    }

    public static void resetPlayerStreak(ServerPlayer player) {
        if (!selected()) return;
        State state = state();
        state.killStreak.remove(player.getUUID());
        state.streakNotices.remove(player.getUUID());
    }

    private static String scoreText(State state) {
        return state.teamKills.entrySet().stream().map(entry -> MatchTeamManager.tdmTeamName(entry.getKey()) + " " + entry.getValue())
                .collect(Collectors.joining(" ／ "));
    }

    private static void showVictory(MatchRoom room, MinecraftServer server, int winner, String score) {
        BattleRoyaleMod.LOGGER.info("[BR-TDM] 房间 {} 第 {} 队胜利，比分：{}", room.roomId, winner, score);
        for (ServerPlayer player : RoomManager.players(server)) {
            player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(score)));
            player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("团队竞技 · " + MatchTeamManager.tdmTeamName(winner) + "获胜")));
        }
    }

    private static boolean protectedNow(MatchRoom room, UUID id) {
        return state().protectedUntil.getOrDefault(id, -1) > room.game().getTotalTicks();
    }

    public static boolean blocksDamage(LivingEntity victim, DamageSource source) {
        MatchRoom room = RoomManager.current();
        if (!selected() || room.phase() != GamePhase.RUNNING) return false;
        State state = state();
        if (victim instanceof ServerPlayer player && participant(room, player)
                && (state.pending.containsKey(player.getUUID()) || protectedNow(room, player.getUUID()))) return true;
        var attacker = source.getEntity();
        if (attacker == null || attacker == victim || attacker.level() != victim.level()) return false;
        if (MatchTeamManager.current().isTeammate(attacker.getUUID(), victim.getUUID())) return true;
        // 保护期间双方都不能伤害对方，避免借无敌白打。
        return attacker instanceof ServerPlayer player && participant(room, player)
                && (state.pending.containsKey(player.getUUID()) || protectedNow(room, player.getUUID()));
    }

    @Override public void onServerTick(MatchRoom room) {
        State state = state();
        int now = room.game().getTotalTicks();
        state.protectedUntil.values().removeIf(until -> until <= now);
    }

    public static void tickRespawns(MinecraftServer server) {
        MatchRoom room = RoomManager.current();
        State state = state();
        if (state.streakNoticeTick != server.getTickCount()) flushStreakNotices(state, server);
        int now = room.game().getTotalTicks();
        for (var it = state.pending.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            ServerPlayer player = RoomManager.player(server, entry.getKey());
            if (player == null) continue; // 同房重连后继续原来的倒计时。
            if (!participant(room, player)) { it.remove(); continue; }
            if (now < entry.getValue() || !player.isAlive()) continue;
            MatchTeam team = MatchTeamManager.current().teamOf(player.getUUID());
            Spawn spawn = team == null ? null : state.spawns.get(team.getTeamNumber());
            BlockPos landing = spawn == null ? null : respawnSpot(player.serverLevel(), spawn, player);
            if (landing == null) {
                player.displayClientMessage(Component.literal("队伍出生点被占用或堵塞，正在寻找安全落点"), true);
                entry.setValue(now + GameRules.TICKS_PER_SECOND);
                continue;
            }
            it.remove();
            enterCombat(player, landing, RESPAWN_PROTECTION_TICKS);
            TdmTeleportEffects.spawnRespawnTeleportEffect(player, team);
            player.displayClientMessage(Component.literal("已复活，获得 1 秒出生保护"), true);
            BattleRoyaleMod.LOGGER.info("[BR-TDM] 房间 {} 玩家 {} 在第 {} 队出生点 {} 复活",
                    room.roomId, player.getGameProfile().getName(), team.getTeamNumber(), landing);
        }
    }

    public static boolean restorePendingRespawn(ServerPlayer player) {
        if (!selected() || !state().pending.containsKey(player.getUUID())) return false;
        GameModeManager.INSTANCE.forceSpectatorAfterRespawn(player);
        return true;
    }

    public static void removePlayer(ServerPlayer player) {
        resetPlayerStreak(player);
        state().pending.remove(player.getUUID());
        state().protectedUntil.remove(player.getUUID());
    }

    private static void enterCombat(ServerPlayer player, BlockPos landing, int protectionTicks) {
        player.stopRiding();
        player.setCamera(player);
        player.teleportTo(player.serverLevel(), landing.getX() + 0.5, landing.getY(), landing.getZ() + 0.5,
                player.getYRot(), 0);
        player.setGameMode(GameType.SURVIVAL);
        FullStatusReset.apply(player);
        player.setHealth(player.getMaxHealth());
        player.setAbsorptionAmount(0);
        player.setDeltaMovement(Vec3.ZERO);
        player.fallDistance = 0;
        player.hurtTime = player.invulnerableTime = 0;
        player.setAirSupply(player.getMaxAirSupply());
        State state = state();
        state.killStreak.remove(player.getUUID());
        state.protectedUntil.put(player.getUUID(), GameManager.current().getTotalTicks() + protectionTicks);
    }

    private static BlockPos respawnSpot(ServerLevel level, Spawn spawn, ServerPlayer player) {
        // 所有玩家都跑远时，出生区区块可能已经卸载。只加载已验证过的本队座位区块。
        int start = spawn.marked() ? level.getRandom().nextInt(spawn.seats().size()) : 0;
        for (int i = 0; i < spawn.seats().size(); i++) {
            BlockPos seat = spawn.seats().get((start + i) % spawn.seats().size());
            level.getChunk(seat.getX() >> 4, seat.getZ() >> 4);
            if (safe(level, seat) && vacant(level, seat, player)) return seat;
        }
        if (spawn.marked()) return null;
        // 坐标仍以本队出生点为中心；从近到远搜索，不把人塞进另一个玩家的碰撞箱。
        for (int radius = 0; radius <= SEARCH_RADIUS; radius++) {
            for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                int x = spawn.anchor().getX() + dx, z = spawn.anchor().getZ() + dz;
                GameMap map = RoomManager.current().map;
                if (x < Math.min(map.minX, map.maxX) || x > Math.max(map.minX, map.maxX)
                        || z < Math.min(map.minZ, map.maxZ) || z > Math.max(map.minZ, map.maxZ)) continue;
                BlockPos spot = column(level, x, z, spawn.anchor().getY());
                if (spot != null && vacant(level, spot, player)) return spot;
            }
        }
        return null;
    }

    private static BlockPos column(ServerLevel level, int x, int z, int refY) {
        if (!level.hasChunk(x >> 4, z >> 4)) return null;
        // 先找出生层（室内地图也能用），再退到这一列的地面。
        for (int dy = 0; dy <= 8; dy++) {
            BlockPos pos = new BlockPos(x, refY + dy, z);
            if (safe(level, pos)) return pos;
            if (dy > 0 && safe(level, pos = new BlockPos(x, refY - dy, z))) return pos;
        }
        BlockPos surface = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), z);
        return safe(level, surface) ? surface : null;
    }

    public static boolean insideMap(GameMap map, BlockPos pos) {
        return pos.getX() >= Math.min(map.minX, map.maxX) && pos.getX() <= Math.max(map.minX, map.maxX)
                && pos.getZ() >= Math.min(map.minZ, map.maxZ) && pos.getZ() <= Math.max(map.minZ, map.maxZ);
    }

    public static boolean safe(ServerLevel level, BlockPos pos) {
        if (pos.getY() <= level.getMinBuildHeight() || pos.getY() >= level.getMaxBuildHeight() - 1
                || !level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) || !level.getWorldBorder().isWithinBounds(pos)) return false;
        BlockPos floor = pos.below();
        var ground = level.getBlockState(floor);
        return ground.isFaceSturdy(level, floor, Direction.UP) && ground.getFluidState().isEmpty()
                && !ground.is(Blocks.MAGMA_BLOCK) && !ground.is(Blocks.CACTUS)
                && level.isEmptyBlock(pos) && level.isEmptyBlock(pos.above());
    }

    private static boolean vacant(ServerLevel level, BlockPos pos, ServerPlayer self) {
        AABB body = new AABB(pos.getX() + 0.15, pos.getY(), pos.getZ() + 0.15,
                pos.getX() + 0.85, pos.getY() + 1.9, pos.getZ() + 0.85);
        return level.getEntities(self, body, entity -> !entity.isSpectator() && entity.isAlive()
                && (entity instanceof LivingEntity || entity.canBeCollidedWith())).isEmpty();
    }

    @Override public boolean checkVictory(MatchRoom room) { return state().winner != null; }
}
